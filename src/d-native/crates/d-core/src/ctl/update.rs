// SPDX-License-Identifier: GPL-3.0-or-later
//! 관리 앱이 받아 둔 단풍 패키지를 NEMESIS 설치 대기열에 넣는다.
//! 앱은 버전과 지문만 보낸다. 앱은 자기 파일을 언제든 바꿀 수 있으므로
//! 루트만 읽을 수 있는 사본을 만들고, 그 사본만 확인해 그대로 넘긴다.
use super::*;
use crate::{hooks, startup::parked, sys::child};
use std::{io::{Read, Write}, sync::atomic::AtomicBool, time::Duration};

const SOURCE: &str = "/data/data/kr.danpung.manager/files/update/danpung.zip";
const NETWORK: &str = "/data/data/com.nemesis.manager/shared_prefs/network.xml";
/// 루트만 읽는 사본. 완전 제거 절차에도 같은 이름이 있다.
const COPY: &str = "update.zip";
const LIMIT: u64 = 16 << 20;
/// 앱의 UpdateStore.MARGIN과 같은 값. 64 MiB 아래에서는 주행 기록이, 68 MiB 아래에서는 오류 기록이 멈춘다.
const MARGIN_MIB: i64 = 72;
/// NEMESIS 1.17.4는 이 폴더를 /oem_data로 옮기고 링크를 남긴다. 옮기지 못했으면 폴더가 그대로 있다.
const OUTPUTS: &str = "/data/nemesis/livepatch/out";
/// 그때 설치에 남아 있어야 하는 공간. NEMESIS가 100 MiB에 패치할 파일의 크기를 더해 확인한다.
/// 이전 버전을 내린 다음에야 확인하므로 모자란 채로 맡기면 매번 되돌리고 끝난다.
const OUTPUTS_MIB: i64 = 112;

pub(super) fn valid(version: &str, sum: &str) -> bool {
    version.split('.').count() == 4
        && version.split('.').all(|part| number(part, 0, 999))
        && sum.len() == 64
        && sum.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// 앱이 결과를 적어 두는 폴더. NEMESIS는 업데이트할 때 앱 자료를 지우므로 설치 요청의 답은 DCore도 따로 남긴다.
const RESULTS: &str = "/data/data/kr.danpung.manager/files";
/// 거절 번호. 저장된 로그에 숫자로 남으므로 순서를 바꾸지 않고 뒤에만 더한다. 0은 대기열에 넣었다는 뜻이다.
const REFUSED: [&str; 13] = [
    "compat", "busy", "nemesis", "settings", "park", "missing", "damaged", "space", "package", "depends", "queue",
    "restart", "refused",
];

/// 마지막 결과 한 줄. 시각은 초이고 by는 0 자동, 1 버튼이다.
pub(super) fn note(name: &str, by: u8, rc: usize) {
    let at = std::time::UNIX_EPOCH.elapsed().map_or(0, |t| t.as_secs());
    let _ = atomic(&path(CONF).join(name), format!("v=1 at={at} by={by} rc={rc}\n").as_bytes(), 0o600);
}

/// 업데이트의 마지막 확인, 받기, 설치와 기록 비우기. 정해진 숫자 말고는 옮기지 않는다.
pub(super) fn report(out: &mut String) {
    use std::fmt::Write as _;
    for (dir, names) in [(RESULTS, &["update.check", "update.get", "update.install"][..]),
                         (CONF, &["update.request", "update.erase"][..])] {
        for name in names {
            let mut text = String::new();
            let shown = match hooks::open_app_file(&path(dir).join(name)) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => "none",
                Ok(file) if (&file).take(65).read_to_string(&mut text).is_ok() => result(&text).unwrap_or("invalid"),
                _ => "invalid",
            };
            let _ = writeln!(out, "{name}={shown}");
        }
    }
}

fn result(text: &str) -> Option<&str> {
    let line = text.strip_suffix('\n')?;
    let (at, rest) = line.strip_prefix("v=1 at=")?.split_once(" by=")?;
    let (by, rc) = rest.split_once(" rc=")?;
    (number(at, 0, 9_999_999_999) && number(by, 0, 1) && number(rc, 0, 99)).then_some(line)
}

pub(super) fn run(version: &str, sum: &str) -> i32 {
    let answer = enqueue(version, sum);
    note("update.request", 1, answer.as_ref().err().map_or(0, |word| {
        REFUSED.iter().position(|w| w == word).map_or(99, |n| n + 1)
    }));
    match answer {
        Ok(seq) => {
            replyln!("update=queued\nseq={seq}");
            0
        }
        Err(word) => {
            replyln!("update_error={word}");
            1
        }
    }
}

struct RootCopy(PathBuf);
impl Drop for RootCopy {
    // queue add는 끝나기 전에 자기 폴더로 복사한다. 성공해도 이 사본은 필요 없다.
    fn drop(&mut self) {
        let _ = remove(&self.0);
    }
}

/// 전원이 끊기거나 강제로 끝나 남은 사본을 지운다. 부팅마다 시작하는 기록 서비스가 부른다.
/// 잠금을 쥔 작업이 살아 있으면 그 작업이 쓰는 사본일 수 있어 그대로 둔다.
pub(crate) fn remove_left() {
    if jobs::live(&first(&runfile("lock/owner"))).is_none() {
        let _ = remove(&runfile(COPY));
    }
}

fn enqueue(version: &str, sum: &str) -> Result<u32, &'static str> {
    if tier() != "verified" {
        return Err("compat");
    }
    let _lock = jobs::Lock::take().map_err(|_| "busy")?;
    if owned("job").is_some() {
        return Err("busy");
    }
    // 1.17.4부터 설치에 실패하면 이전 버전을 되돌린다.
    let exe = livepatch::nemesis_exe()
        .filter(|_| hooks::nemesis_supported())
        .ok_or("nemesis")?;
    idle()?;
    if settings::unfinished() {
        return Err("settings");
    }
    if !parked() {
        return Err("park");
    }
    let copy = RootCopy(runfile(COPY));
    fill(&copy.0, sum)?;
    let nemesis = |args: &[&str], file: &std::ffi::OsStr, seconds| {
        child::capture(
            Command::new(&exe).args(args).arg(file),
            &AtomicBool::new(false),
            65536,
            Duration::from_secs(seconds),
        )
    };
    let info = nemesis(&["pkg-info"], copy.0.as_ref(), 15);
    if !info.complete {
        return Err("package");
    }
    let info = String::from_utf8_lossy(&info.bytes);
    if unmet(&info) {
        return Err("depends");
    }
    if older(&info, version).ok_or("package")? {
        settings::keep_before_downgrade().map_err(|_| "settings")?;
    }
    idle()?;
    if !parked() {
        return Err("park");
    }
    let known = livepatch::job_files().len();
    let added = nemesis(&["queue", "add"], copy.0.as_ref(), 45);
    // 시간 안에 답이 없거나 실패로 끝났어도 작업은 이미 들어갔을 수 있다.
    // 직전에 대기열이 비어 있었으므로 지금 있는 단풍 설치가 이 요청이다.
    let seq = number_of(&added.bytes).or_else(|| livepatch::waiting_job(true).ok()?);
    if seq.is_none() {
        // 복사하다 멈추면 빈 작업과 쓰다 만 ZIP이 남는다. NEMESIS는 번호로 지울 때만 이것을 치운다.
        // 새 작업의 번호는 있던 것보다 늘 크다.
        let empty = |job: &&PathBuf| fs::metadata(job).is_ok_and(|m| m.len() == 0);
        if let Some(job) = livepatch::job_files().get(known).filter(empty) {
            nemesis(&["queue", "delete"], job.file_stem().unwrap_or_default(), 5);
        }
    }
    seq.ok_or("refused")
}

fn idle() -> Result<(), &'static str> {
    if livepatch::waiting_job(false) != Ok(None) || livepatch::working() {
        return Err("queue");
    }
    if hooks::reboot_pending() != "0" || livepatch::restart_requested() {
        return Err("restart");
    }
    Ok(())
}

// 사본을 만들면서 지문을 함께 계산한다. 사본을 만드는 동안 원본이 바뀌면 지문이 달라진다.
fn fill(copy: &Path, sum: &str) -> Result<(), &'static str> {
    let mut source = hooks::open_app_file(&path(SOURCE)).map_err(|_| "missing")?;
    let mut left = source.metadata().map_err(|_| "missing")?.len();
    if !(1..=LIMIT).contains(&left) {
        return Err("missing");
    }
    // 이 사본과 NEMESIS가 요구하는 세 배를 모두 쓴 뒤에도 기록할 공간이 남아야 한다.
    let kept = fs::symlink_metadata(path(OUTPUTS)).is_ok_and(|m| m.is_dir());
    let more = if kept { OUTPUTS_MIB - MARGIN_MIB } else { 0 };
    if state::free_mib() < MARGIN_MIB + ((left as i64 * 4) >> 20) + 1 + more {
        return Err("space");
    }
    let mut out = remove(copy)
        .and_then(|_| {
            fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(copy)
        })
        .map_err(|_| "space")?;
    let mut sha = collect::Sha256::new();
    let mut block = vec![0; 65536];
    while left > 0 {
        let most = left.min(block.len() as u64) as usize;
        let n = source.read(&mut block[..most]).map_err(|_| "damaged")?;
        if n == 0 {
            break;
        }
        sha.update(&block[..n]);
        out.write_all(&block[..n]).map_err(|_| "space")?;
        left -= n as u64;
    }
    if collect::hex_sha(&sha.finish()) != sum {
        return Err("damaged");
    }
    Ok(())
}

// NEMESIS가 사본에서 읽은 값이 요청과 같아야 한다. 이름에 줄바꿈을 넣어 만든 가짜 줄이
// 있으면 같은 항목이 두 번 나오므로 받지 않는다. 지금 설치를 막는 다른 패키지가 있으면 끝에
// dependent나 conflict 줄이 나오고, 맡겨도 바로 실패한다. 답은 지금보다 이전 버전인지 여부다.
fn older(info: &str, version: &str) -> Option<bool> {
    let one = |key: &str| {
        let mut rows = info.lines().filter_map(|row| row.strip_prefix(key));
        let row = rows.next().unwrap_or_default();
        rows.next().is_none().then_some(row)
    };
    if one("id=")? != "danpung"
        || one("package-version=")? != version
        || one("locked=")? != "0"
        || !matches!(one("compat=")?, "full" | "partial")
        || !one("dependent ")?.is_empty()
        || !one("conflict ")?.is_empty()
    {
        return None;
    }
    // 설치된 버전을 읽지 못하면 이전 버전으로 보고 설정을 남긴다.
    let parts = |v| str::split(v, '.').map(|n| n.parse().unwrap_or(u32::MAX));
    Some(parts(version).lt(parts(one("installed-version=")?)))
}

// 새 버전이 더 높은 NEMESIS를 요구하면 compat=full과 함께 이 줄이 나온다. 맡겨도 설치는 바로 실패한다.
fn unmet(info: &str) -> bool {
    info.lines().any(|row| row.starts_with("dep-missing ") || row.starts_with("dep-version "))
}

fn number_of(reply: &[u8]) -> Option<u32> {
    std::str::from_utf8(reply)
        .ok()?
        .lines()
        .find_map(|row| row.strip_prefix("queued ")?.strip_suffix(" danpung")?.parse().ok())
}

/// NEMESIS 설정의 `Use built-in modem for network services`. 확실히 켜져 있을 때만 `1`이다.
pub(super) fn net_modem() -> &'static str {
    let file = path(NETWORK);
    // Android는 저장하는 동안 원래 파일을 .bak으로 옮겨 둔다.
    if fs::symlink_metadata(file.with_extension("xml.bak")).is_ok() {
        return "unknown";
    }
    let mut xml = String::new();
    match hooks::open_app_file(&file) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => "0",
        Ok(f) if (&f).take(4097).read_to_string(&mut xml).is_ok() && xml.len() <= 4096 => modem(&xml),
        _ => "unknown",
    }
}

fn modem(xml: &str) -> &'static str {
    const KEY: &str = "use_telematics";
    let whole = xml.trim_end();
    if !whole.ends_with("</map>") && !whole.ends_with("<map />") {
        return "unknown";
    }
    let Some((head, tail)) = xml.split_once(KEY) else {
        return "0";
    };
    if tail.contains(KEY) || !head.ends_with("<boolean name=\"") {
        "unknown"
    } else if tail.starts_with("\" value=\"true\"") {
        "1"
    } else if tail.starts_with("\" value=\"false\"") {
        "0"
    } else {
        "unknown"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_version_and_a_digest_are_accepted() {
        let sum = "0123456789abcdef".repeat(4);
        assert!(valid("1.0.4.1", &sum) && valid("0.9.10.100", &sum));
        for version in ["", "1.0.4", "1.0.4.1.2", "1.0.4.", "1.0.4.1000", "1.0.4.01", "1.0.4.-1", "1.0.4.a", "1.0.4 1"] {
            assert!(!valid(version, &sum), "{version}");
        }
        for bad in ["", &sum[1..], &sum.to_uppercase(), &format!("{sum}0"), &sum.replace('0', "/")] {
            assert!(!valid("1.0.4.1", bad), "{bad}");
        }
    }

    #[test]
    fn package_info_must_name_this_version_exactly_once() {
        let info = "id=danpung\nname=x\npackage-version=1.0.4.1\nshort-desc=\ninstalled=1\n\
                    installed-version=1.0.4.0\nlocked=0\ncompat=full\n";
        assert_eq!(older(info, "1.0.4.1"), Some(false));
        assert_eq!(older(&info.replace("full", "partial"), "1.0.4.1"), Some(false));
        for installed in ["1.0.4.2", "1.0.10.0", "1.1", "", "bad"] {
            let text = info.replace("version=1.0.4.0", &format!("version={installed}"));
            assert_eq!(older(&text, "1.0.4.1"), Some(true), "{installed}");
        }
        for (from, to) in [
            ("id=danpung", "id=danpung2"),
            ("package-version=1.0.4.1", "package-version=1.0.4.10"),
            ("locked=0", "locked=1"),
            ("compat=full", "compat=incompatible"),
            ("compat=full", "compat=other"),
            ("compat=full\n", ""),
            ("name=x", "name=x\ncompat=full"),
            ("name=x", "name=x\nlocked=0"),
            ("name=x", "name=x\nid=danpung"),
            ("name=x", "name=x\npackage-version=1.0.4.1"),
            ("compat=full", "compat=full\ndependent addon|Addon"),
            ("compat=full", "compat=full\nconflict other|Other"),
            ("compat=full", "compat=full\nconflict other|Other\nconflict third|Third"),
            ("compat=full", "compat=full\ninstalled-version=1.0.4.0"),
        ] {
            assert_eq!(older(&info.replace(from, to), "1.0.4.1"), None, "{to}");
        }
    }

    #[test]
    fn an_unmet_requirement_is_told_apart_from_a_compatible_package() {
        assert!(!unmet("id=danpung\ndepends=usb-handler@>=1.17.4\ncompat=full\nconflict other|Other\n"));
        for row in ["dep-missing usb-handler", "dep-version usb-handler have 1.17.4 need >=1.18"] {
            assert!(unmet(&format!("id=danpung\ncompat=full\n{row}\n")), "{row}");
        }
    }

    #[test]
    fn queue_number_is_read_only_from_our_line() {
        assert_eq!(number_of(b"queued 12 danpung\n"), Some(12));
        for other in ["", "queued 12 other\n", "queued x danpung\n", "not queued 12 danpung\n"] {
            assert_eq!(number_of(other.as_bytes()), None, "{other}");
        }
    }

    #[test]
    fn modem_is_allowed_only_when_the_switch_is_clearly_on() {
        let file = |rows: &str| format!("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n{rows}</map>\n");
        let row = |value: &str| format!("    <boolean name=\"use_telematics\" value=\"{value}\" />\n");
        assert_eq!(modem(&file(&row("true"))), "1");
        assert_eq!(modem(&file(&row("false"))), "0");
        assert_eq!(modem(&file("    <boolean name=\"other\" value=\"true\" />\n")), "0");
        assert_eq!(modem("<?xml version='1.0' ?>\n<map />\n"), "0");
        for odd in [
            String::new(),
            file(&row("true")).replace("</map>", ""),
            file(&(row("true") + &row("true"))),
            file(&(row("true") + &row("false"))),
            file(&row("1")),
            file(&row("true").replace("boolean", "string")),
        ] {
            assert_eq!(modem(&odd), "unknown", "{odd}");
        }
    }
}
