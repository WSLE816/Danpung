// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::{
    process::Stdio,
    thread,
    time::{Duration, Instant},
};

fn safe_file(p: &Path) -> bool {
    !p.ancestors().any(Path::is_symlink)
        && match fs::symlink_metadata(p) {
            Ok(m) => m.is_file(),
            Err(e) => e.kind() == io::ErrorKind::NotFound,
        }
}

pub(super) fn reconcile() -> i32 {
    if install_settings().is_err() {
        return refuse("설정값을 다시 적용하지 못했습니다.");
    }
    if with_install_lock(state::raw_off_if_disabled).is_err() {
        return refuse("이전 원본 캡처를 정리하지 못했습니다.");
    }
    let session = path(LOG).join("session");
    let paused = runfile("paused");
    let auto = prop("persist.danpung.lane.log") == "1";
    if auto {
        if remove(&session).is_err() {
            return 1;
        }
        if first(&paused) == boot() {
            replyln!("상시 기록을 다음 부팅까지 쉽니다.");
            return 0;
        }
    } else if remove(&paused).is_err() {
        return 1;
    }
    if auto || regular(&session) {
        if !jobs::ensure_service() {
            return refuse("기록 서비스 기동을 확인하지 못했습니다.");
        }
        jobs::report_start("기록 중입니다.");
    } else {
        if jobs::stop_idle_logger().is_err() {
            return 1;
        }
        replyln!("필요할 때만 기록으로 맞췄습니다.");
    }
    0
}

pub(super) fn status() -> i32 {
    let auto = prop("persist.danpung.lane.log") == "1";
    replyln!(
        "모드: {}\n기록 구간: {}\n기록기: {}",
        if auto {
            "상시 기록"
        } else {
            "필요할 때만 기록"
        },
        if regular(&path(LOG).join("session")) {
            "진행 중"
        } else {
            "없음"
        },
        if jobs::filter_live() {
            "실행 중"
        } else {
            "멈춤"
        }
    );
    if auto && first(&runfile("paused")) == boot() {
        replyln!("상시 기록: 다음 부팅까지 쉬는 중");
    }
    match first(&runfile("state")).as_str() {
        "low_space" => replyln!("주의: 기록 공간이 부족합니다."),
        "restart_limit" => replyln!("주의: 기록기가 반복 종료되었습니다."),
        _ => (),
    }
    replyln!(
        "구간 수: {}\n미저장 기록: {}\n/data 여유: {}MiB",
        state::segments().len(),
        if unsaved() { "있음" } else { "없음" },
        state::free_mib()
    );
    i32::from(state::bookmark("bookmark", if auto { "mode=on" } else { "mode=off" }).is_err())
}

pub(super) fn erase() -> i32 {
    let root = path(LOG);
    if regular(&root.join("session")) || jobs::logger_running() || owned("job").is_some() {
        return refuse("실행 중인 기록 또는 작업을 먼저 종료하세요.");
    }
    let result = (|| -> io::Result<()> {
        for key in ["seg", "spool", "before", "faults", crate::logd::DETAIL_CACHE_DIR] {
            let p = root.join(key);
            if p.ancestors().any(Path::is_symlink) {
                return Err(io::ErrorKind::InvalidData.into());
            }
            if p.is_dir() {
                fs::remove_dir_all(p)?;
            }
        }
        for name in ["marks.txt", "marks.save", "lost", "scenario.state"] {
            remove(&root.join(name))?;
        }
        collect::incidents::erase(&root)?;
        with_install_lock(state::raw_off_if_disabled)?;
        for (p, _) in state::own_files() {
            if !safe_file(&p) {
                return Err(io::ErrorKind::InvalidData.into());
            }
            remove(&p)?;
        }
        dirs()
    })();
    if result.is_err() {
        return refuse("미저장 기록 일부를 지우지 못했습니다.");
    }
    replyln!("저장하지 않은 기록을 지웠습니다.");
    0
}

/// 업데이트가 끝나면 이전 버전의 일반 기록과 오류 기록을 비운다. 실패해도 설치 결과는 바꾸지 않는다.
/// USB 저장이 진행 중이면 그대로 둔다. 저장이 성공하면 그 작업이 저장한 기록을 직접 지운다.
/// 결과는 0 비움, 1 다른 작업이 잠금을 쥠, 2 USB 저장 중, 3 기록기를 멈추지 못함, 4 비우지 못했거나 일부만 비움이다.
pub(crate) fn erase_after_update() {
    let mut rc = 1;
    if let Ok(_lock) = jobs::Lock::take() {
        rc = 2;
        if owned("job").is_none() {
            rc = 3;
            across_update(&mut || {
                if uninstall() == 0 {
                    rc = if erase() == 0 { 0 } else { 4 };
                }
            });
        }
    }
    update::note("update.erase", 0, rc);
}

/// 업데이트하느라 기록기를 멈춰도 사용자가 직접 시작한 기록은 끝내지 않는다.
/// NEMESIS가 설치 끝에 기록 서비스를 다시 시작하면 이 표식을 보고 이어서 기록한다.
pub(crate) fn across_update(stop: &mut dyn FnMut()) {
    let session = path(LOG).join("session");
    let kept = fs::read(&session);
    stop();
    if kept.is_ok_and(|kept| atomic(&session, &kept, 0o600).is_ok()) {
        let _ = jobs::capture_requested(true);
    }
}

pub(super) fn uninstall() -> i32 {
    if pattern::stop(true) != 0 {
        return 1;
    }
    if jobs::ready_stop().is_err() || jobs::drain_writers() != 0 {
        return refuse("기록기 종료를 확인하지 못했습니다.");
    }
    if remove(&runfile("paused"))
        .and_then(|_| jobs::end_session())
        .is_err()
    {
        return 1;
    }
    replyln!("기록기를 멈췄습니다.");
    0
}

pub(super) fn scenario(args: &[&str]) -> i32 {
    let path_state = path(LOG).join("scenario.state");
    if args == ["scenario-arm"] {
        let rc = jobs::start();
        if rc != 0 {
            return rc;
        }
        let start = Instant::now();
        while start.elapsed() < Duration::from_secs(8) {
            if regular(&path(CONF).join("aaraw.on")) && jobs::detail_live() {
                return 0;
            }
            thread::sleep(Duration::from_millis(100));
        }
        return refuse("기록기 준비를 확인하지 못했습니다.");
    }
    let previous = first(&path_state);
    let (n, step, result, age) = match args {
        ["scenario", n, step, result] => (*n, *step, *result, "0"),
        ["scenario", n, step, result, age] => (*n, *step, *result, *age),
        [action @ ("scenario-end" | "scenario-cancel")] => {
            let mut saved = previous.split_ascii_whitespace();
            let (Some(n), Some(step), Some(_), None) =
                (saved.next(), saved.next(), saved.next(), saved.next())
            else {
                return refuse("진행 중인 시나리오가 없습니다.");
            };
            if !number(n, 1, 40) || !number(step, 1, 12) {
                return 1;
            }
            (n, step, if *action == "scenario-end" { "1" } else { "2" }, "0")
        }
        _ => return 1,
    };
    let recording = jobs::filter_live();
    if result == "0" && !recording {
        replyln!("scenario_need=1");
        return 0;
    }
    let dir = state::segments().pop().filter(|_| recording);
    let seg = dir
        .as_ref()
        .and_then(|p| {
            p.file_name()?
                .to_str()?
                .strip_prefix('s')?
                .parse::<u32>()
                .ok()
        })
        .unwrap_or(0);
    let snap = dir.is_some()
        && result != "3"
        && jobs::detail_live()
        && regular(&path(CONF).join("aaraw.on"));
    let info = format!(
        "n={n} step={step} result={result} age={age} seg={seg} snap={}",
        u8::from(snap)
    );
    if state::bookmark("scenario", &info).is_err() {
        return 1;
    }
    let line = format!(
        "scendiag v=1 n={n} step={step} result={result} age={age} up={} seg={seg} snap={}",
        uptime(),
        u8::from(snap)
    );
    let _ = Command::new(path("/system/bin/log"))
        .args(["-p", "i", "-t", "DanpungPattern", &line])
        .status();
    if atomic(
        &path_state,
        format!("{n} {step} {result}\n").as_bytes(),
        0o600,
    )
    .is_err()
    {
        return 1;
    }
    if let Some(dir) = dir.filter(|_| snap) {
        if crate::supervisor::scenario_snap(&dir, n, step, result).is_err() {
            return 1;
        }
    }
    replyln!("시나리오 {n}, 단계 {step}, 가동 시간 {}초", uptime());
    0
}

pub(super) fn repair() -> (i32, Option<livepatch::RepairCheck>) {
    let Some(exe) = livepatch::nemesis_exe() else {
        return (refuse("NEMESIS 실행 파일을 찾을 수 없습니다."), None);
    };
    let before = livepatch::before_repair();
    // This is the user's full rebuild. Keep --all after the ID: 1.17.2
    // reads only the ID and always rebuilds, 1.18 otherwise reuses outputs.
    let rc = Command::new(exe)
        .args(["livepatch", "repair", "danpung", "--all"])
        .stdin(Stdio::null())
        .status()
        .ok()
        .and_then(|s| s.code())
        .unwrap_or(1);
    let _ = state::bookmark(
        "livepatch_repair",
        &format!("v=1 ok={} rc={rc} before={before}", u8::from(rc == 0)),
    );
    if rc != 0 {
        return (refuse("패치를 다시 빌드하지 못했습니다."), None);
    }
    replyln!("패치 다시 빌드를 마쳤습니다.");
    (0, Some(livepatch::postcheck()))
}

pub(super) fn safe(value: &str) -> i32 {
    let Some(exe) = livepatch::nemesis_exe() else {
        return 1;
    };
    let reboot = path("/system/bin/reboot");
    if owned("job").is_some()
        || !reboot
            .metadata()
            .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
    {
        return refuse("작업 상태 또는 재부팅 도구를 확인하세요.");
    }
    let dir = path(CONF);
    let flag = dir.join("D.off.safemode");
    if !safe_file(&flag) || private_dir(&dir, 0o755).is_err() {
        return 1;
    }
    if !Command::new(exe)
        .args(["livepatch", "safe", value])
        .status()
        .is_ok_and(|s| s.success())
    {
        return 1;
    }
    let marked = if value == "on" {
        atomic(
            &flag,
            format!("v=1 boot={} reason=safemode\n", boot()).as_bytes(),
            0o644,
        )
    } else {
        remove(&flag)
    };
    if marked.is_err() {
        return refuse("안전 모드 표식을 저장하지 못했습니다.");
    }
    let _ = state::bookmark(
        "livepatch_safe",
        &format!("v=1 on={}", u8::from(value == "on")),
    );
    crate::sys::process::sync_files();
    replyln!("안전 모드를 변경했습니다. 헤드유닛을 재부팅합니다.");
    // 지연 재부팅 프로세스가 관리 앱의 출력 파이프를 물려받지 않게 한다.
    unsafe extern "C" {
        fn fork() -> i32;
        fn setsid() -> i32;
        fn _exit(rc: i32) -> !;
    }
    // SAFETY: DCtl dispatches this action before starting any threads. Only the child
    // uses the copied command and exits via exec or _exit without running parent destructors.
    let pid = unsafe { fork() };
    if pid == 0 {
        // SAFETY: called in the just-forked child, with no arguments.
        unsafe {
            setsid();
        }
        thread::sleep(Duration::from_secs(1));
        use std::os::unix::process::CommandExt;
        let _ = Command::new(reboot)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .exec();
        // SAFETY: failed exec must never fall through into the parent action.
        unsafe { _exit(1) }
    }
    i32::from(pid < 0)
}

fn dev_options(text: &str, build: &str) -> Option<Vec<(String, String)>> {
    let mut header = false;
    let mut keys = Vec::new();
    let (mut id, mut pkg, mut version) = (None, None, None);
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    if text.len() > 512 || text.lines().count() > 20 {
        return None;
    }
    for row in text.lines() {
        if !row.bytes().all(|c| (32..=126).contains(&c)) {
            return None;
        }
        let row = row.trim();
        if row.is_empty() || row.starts_with(['#', ';']) {
            continue;
        }
        if row == "[danpung-dev]" && !header {
            header = true;
            continue;
        }
        if !header {
            return None;
        }
        let (k, v) = row.split_once('=')?;
        let (k, v) = (k.trim(), v.trim());
        let duplicate = match k {
            "danpung_dev" => id.replace(v).is_some(),
            "package" => pkg.replace(v).is_some(),
            "build" => version.replace(v).is_some(),
            _ => {
                if keys.iter().any(|&(name, _)| name == k) {
                    return None;
                }
                keys.push((k, v));
                false
            }
        };
        if duplicate {
            return None;
        }
    }
    if pkg != Some("danpung") || version.is_some_and(|s| s != build) {
        return None;
    }
    match id {
        Some("danpung-dev-v1") if keys.is_empty() => (),
        Some("danpung-dev-v2") => (),
        _ => return None,
    }
    keys.into_iter()
        .map(|(k, v)| {
            let ok = match k {
                "cg.nice" => number(v, 0, 19),
                "cg.mode" => matches!(v, "on" | "off"),
                _ => TOGGLEABLE.contains(&k) && matches!(v, "on" | "off"),
            };
            ok.then(|| (k.to_owned(), v.to_owned()))
        })
        .collect()
}

// Diagnostic only. This file must never confer developer permissions.
pub(super) fn dev_origin(build: &str, source: &str) {
    let file = path(CONF).join("dev.origin");
    let _ = atomic(&file, format!("v1 {build} {source}\n").as_bytes(), 0o600);
}

fn enable_dev(roots: &[PathBuf], install: bool) -> io::Result<()> {
    let dir = path(CONF);
    let marker = dir.join("dev.mode");
    let build = livepatch::build();
    if matches!(build.as_str(), "unknown" | "unreadable") {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let options = roots
        .iter()
        .filter(|root| !root.ancestors().any(Path::is_symlink))
        .filter_map(|root| read_app_record(&root.join("DANPUNG-DEV.ini"), 512))
        .find_map(|s| dev_options(&s, &build));
    with_install_lock(|| {
        if !safe_file(&marker) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        if let Some(options) = options {
            settings::dev_options(&options)?;
            atomic(&marker, format!("v=1 build={build}\n").as_bytes(), 0o600)?;
            dev_origin(&build, if install { "usb-install" } else { "usb-manual" });
            Ok(())
        } else if install {
            remove(&marker)?;
            dev_origin(&build, "default");
            Ok(())
        } else {
            Err(io::ErrorKind::InvalidData.into())
        }
    })
}
pub(crate) fn install_dev() -> io::Result<()> {
    let roots = ["/storage", "/mnt/media_rw"]
        .iter()
        .flat_map(|p| (0..3).map(move |i| path(&format!("{p}/usb{i}"))))
        .collect::<Vec<_>>();
    enable_dev(&roots, true)
}
// Both projection processes compare this boot-relative timestamp with elapsedRealtime().
// A volatile property leaves the user's auto/light/dark setting intact across a test.
pub(super) const LIGHT_TEST: &str = "sys.danpung.lighttest";

fn confirmed_projection() -> bool {
    let read = crate::prop::get;
    match (read("ro.build.product"), read("ro.mobis.targetdir"), read("ro.mobis.onebindir")) {
        (Ok(product), Ok(target), Ok(onebin)) =>
            d_common::projection_vehicle(product.as_bytes(), target.as_bytes(), onebin.as_bytes()),
        _ => false,
    }
}

pub(super) fn cp_stability_state() -> Option<bool> {
    confirmed_projection().then_some(d_common::CP_STABILITY)
}

pub(crate) fn clear_light_test() -> io::Result<()> {
    if !prop(LIGHT_TEST).is_empty() {
        crate::prop::set(LIGHT_TEST, "")?;
    }
    Ok(())
}

fn light_epoch_ms(raw: &str) -> Option<u64> {
    // /proc/uptime includes suspend and exposes hundredths of a second.
    let (sec, cs) = raw.split_once('.')?;
    if cs.len() != 2 || !cs.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let ms = sec.parse::<u64>().ok()?.checked_mul(1000)?
        .checked_add(cs.parse::<u64>().ok()? * 10)?;
    (ms > 0 && ms <= i64::MAX as u64).then_some(ms)
}

pub(super) fn light_test(on: bool) -> i32 {
    if !on {
        if clear_light_test().is_err() {
            return refuse("주야간 신호 시험을 종료하지 못했습니다.");
        }
        replyln!("주야간 신호 시험을 끄고 기존 설정으로 돌아갑니다.");
        return 0;
    }
    if !dev_on() {
        return refuse("개발 모드에서만 쓸 수 있습니다.");
    }
    if prop("sys.danpung.accstop") == "1" {
        return refuse("차량 전원 종료 중에는 주야간 시험을 시작할 수 없습니다.");
    }
    if tier() != "verified" || !confirmed_projection() {
        return refuse("주야간 시험을 지원하는 차량과 펌웨어인지 확인할 수 없습니다.");
    }
    let Some(now) = light_epoch_ms(&up_raw()) else {
        return refuse("차량 기동 시간을 확인하지 못했습니다.");
    };
    if !prop(LIGHT_TEST).parse::<u64>().is_ok_and(|t| t > 0 && t <= now)
        && crate::prop::set(LIGHT_TEST, &now.to_string()).is_err()
    {
        return refuse("주야간 신호 시험을 시작하지 못했습니다.");
    }
    replyln!("주간부터 10초마다 주야간 신호를 바꿉니다.");
    0
}

pub(super) fn dev(action: &str) -> i32 {
    let on = action == "dev-from-usb";
    let result = if on {
        collect::usb_root().and_then(|p| enable_dev(&[p], false))
    } else {
        if pattern::stop(true) != 0 {
            return refuse("패턴 시험을 종료하지 못했습니다.");
        }
        with_install_lock(|| {
            remove(&path(CONF).join("dev.mode"))?;
            dev_origin(&livepatch::build(), "manual-off");
            state::raw_off_if_disabled()
        })
        // 비개발 정규화(S1 → S2, 실험 키 기본값)를 설정 파일·속성·관문에 즉시 반영한다.
        .and_then(|_| install_settings())
    };
    if result.is_err() {
        return refuse("USB와 개발 모드 설정 파일을 확인하세요.");
    }
    let _ = state::bookmark(
        "devmode",
        if on {
            "v=1 on=1 why=1"
        } else {
            "v=1 on=0 why=9"
        },
    );
    replyln!("개발 모드를 {}.", if on { "켰습니다" } else { "껐습니다" });
    0
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn projection_test_epoch_uses_boot_time() {
        assert_eq!(light_epoch_ms("123.45"), Some(123450));
        assert_eq!(light_epoch_ms("0.01"), Some(10));
        for value in ["", "0", "0.00", "1.1", ".12", "1.2x", "18446744073709552.00"] {
            assert_eq!(light_epoch_ms(value), None);
        }
    }
    #[test]
    fn keyed_dev_options_preserve_order_and_validate_the_entire_file_before_apply() {
        let header =
            "[danpung-dev]\npackage=danpung\ndanpung_dev=danpung-dev-v2\nbuild=danpung-test\n";
        assert_eq!(
            dev_options(&format!("{header}DLogd=off\nD=on\n"), "danpung-test").unwrap(),
            [
                ("DLogd".to_string(), "off".to_string()),
                ("D".to_string(), "on".to_string())
            ]
        );
        assert!(dev_options(header, "wrong-build").is_none());
        for invalid in [
            "DLogd=yes",
            "DLogd=off\nDLogd=on",
            "cg.nice=20",
            "package=other",
            "unknown=on",
        ] {
            assert!(dev_options(&format!("{header}{invalid}"), "danpung-test").is_none());
        }
    }
}
