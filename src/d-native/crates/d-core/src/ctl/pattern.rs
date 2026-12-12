// SPDX-License-Identifier: GPL-3.0-or-later
//! 정차 및 세션 검사는 첫 gate와 각 step에서 pattern.jar가 재확인한다.
use super::*;
use std::{
    io::Read,
    process::Stdio,
    sync::atomic::{AtomicBool, Ordering},
    thread,
    time::{Duration, Instant},
};

const MAIN: &str = "kr.danpung.clupat2.Main";
const PIN: &str = "712e45421722d4138f29c5f01894c425";
const CASES: [(&str, u8, &str); 12] = [
    ("a", 11, "lane,tbt"),
    ("b", 9, "lane,tbt"),
    ("c", 9, "lane,tbt"),
    ("d", 9, "lane,tbt,remain"),
    ("f", 5, "lane,tbt,sub"),
    ("g", 4, "lane,tbt"),
    ("h", 17, "lane,tbt"),
    ("i", 5, "lane,tbt"),
    ("j", 4, "lane,tbt"),
    ("k", 9, "lane,tbt,clunew"),
    ("l", 8, "lane,tbt,trap"),
    ("e", 7, "lane,tbt,clunew"),
];
static INTERRUPTED: AtomicBool = AtomicBool::new(false);
extern "C" fn interrupt(_: i32) {
    INTERRUPTED.store(true, Ordering::Relaxed);
}
pub(super) fn valid(case: &str) -> bool {
    matches!(case, "all" | "check") || CASES.iter().any(|c| c.0 == case)
}
fn cancelled() -> bool {
    INTERRUPTED.load(Ordering::Relaxed) || regular(&runfile("pattern.cancel"))
}
pub(super) fn stop(wait: bool) -> i32 {
    let j = jobs::job();
    if j.state != "running" || !matches!(j.kind.as_str(), "check" | "pattern") {
        println!("실행 중인 패턴 시험이 없습니다.");
        return 0;
    }
    if atomic(&runfile("pattern.cancel"), b"1\n", 0o600).is_err() {
        return 1;
    }
    if wait {
        let deadline = Instant::now() + Duration::from_secs(50);
        while owned("job").is_some() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(100));
        }
        if owned("job").is_some() {
            return refuse("패턴 복구 완료를 확인하지 못했습니다.");
        }
    }
    println!("패턴 시험 중단을 요청했습니다.");
    0
}

struct Runner {
    dir: PathBuf,
    jar: PathBuf,
    cache: PathBuf,
}
impl Drop for Runner {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
        if !self.cache.ancestors().any(Path::is_symlink) {
            let _ = remove(&self.cache);
        }
    }
}
fn md5(p: &Path) -> Option<String> {
    if !regular(p) {
        return None;
    }
    let out = Command::new(path("/system/bin/md5")).arg(p).output().ok()?;
    if !out.status.success() {
        return None;
    }
    String::from_utf8(out.stdout)
        .ok()?
        .split_ascii_whitespace()
        .next()
        .map(str::to_owned)
}
impl Runner {
    fn new() -> io::Result<Self> {
        let source = path(APP).join("dp-manager/pattern.jar");
        if !std::env::var("BOOTCLASSPATH")
            .unwrap_or_default()
            .split(':')
            .any(|s| s == "/system/framework/automotive.jar")
            || source.ancestors().any(Path::is_symlink)
            || md5(&source).as_deref() != Some(PIN)
        {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let out = Command::new(path("/system/bin/service"))
            .args(["check", "com.hkmc.micom.cluster"])
            .output()?;
        if !out.status.success()
            || !String::from_utf8_lossy(&out.stdout)
                .trim_end()
                .ends_with(": found")
        {
            return Err(io::ErrorKind::NotFound.into());
        }
        let dir = path("/data/local/tmp/danpung-pattern");
        if dir.ancestors().any(Path::is_symlink) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        if dir.is_dir() {
            if live(&first(&dir.join("owner"))).is_some() {
                return Err(io::ErrorKind::WouldBlock.into());
            }
            fs::remove_dir_all(&dir)?;
        }
        fs::DirBuilder::new().mode(0o700).create(&dir)?;
        let runner = Runner {
            jar: dir.join("pattern.jar"),
            dir,
            cache: path(
                "/data/dalvik-cache/data@local@tmp@danpung-pattern@pattern.jar@classes.dex",
            ),
        };
        if runner.cache.ancestors().any(Path::is_symlink) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let owner = identity(std::process::id()).ok_or(io::ErrorKind::NotFound)?;
        atomic(&runner.dir.join("owner"), owner.as_bytes(), 0o600)?;
        fs::copy(source, &runner.jar)?;
        fs::set_permissions(&runner.jar, fs::Permissions::from_mode(0o600))?;
        if md5(&runner.jar).as_deref() != Some(PIN) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        remove(&runner.cache)?;
        Ok(runner)
    }
    fn java(&self, args: &[&str], prefix: &str, seconds: u64) -> io::Result<String> {
        let capture = self.dir.join("result");
        let out = fs::OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .mode(0o600)
            .custom_flags(NOFOLLOW)
            .open(&capture)?;
        let mut child = Command::new(path("/system/bin/app_process"))
            .current_dir("/")
            .env("CLASSPATH", &self.jar)
            .args(["/system/bin", MAIN])
            .args(args)
            .stdin(Stdio::null())
            .stdout(out)
            .stderr(Stdio::null())
            .spawn()?;
        let start = Instant::now();
        loop {
            if child.try_wait()?.is_some() {
                break;
            }
            if start.elapsed() >= Duration::from_secs(seconds)
                || (args[0] != "clear" && cancelled())
            {
                let _ = child.kill();
                child.wait()?;
                return Err(io::ErrorKind::Interrupted.into());
            }
            thread::sleep(Duration::from_millis(60));
        }
        let mut result = String::new();
        fs::File::open(capture)?
            .take(8192)
            .read_to_string(&mut result)?;
        result
            .lines()
            .find(|s| s.starts_with(prefix))
            .map(str::to_owned)
            .ok_or(io::ErrorKind::InvalidData.into())
    }
    fn clear(&self, types: &str) -> bool {
        (0..2).any(|_| {
            self.java(&["clear", types], "CLEAR ", 20)
                .is_ok_and(|s| s.starts_with("CLEAR ok"))
        })
    }
}

struct PatternLog {
    run: i64,
    values: String,
}

impl PatternLog {
    fn event(&self, event: u8, case: u8, step: u8, n: u32, rc: i32, fail: i32) {
        let msg=format!("patdiag v=1 ev={event} up={} run={} case={case} step={step} n={n} rc={rc} fail={fail} {}",
            uptime(),self.run,self.values);
        let _ = Command::new(path("/system/bin/log"))
            .args(["-p", "i", "-t", "DanpungPattern", &msg])
            .status();
    }
}
fn toast(text: &str) {
    // am.jar 앱을 직접 실행한다. 서비스가 지연돼도 시험 중단과 원상 복구는 진행한다.
    if let Ok(mut child) = Command::new(path("/system/bin/app_process"))
        .env("CLASSPATH", "/system/framework/am.jar")
        .args([
            "/system/bin",
            "com.android.commands.am.Am",
            "broadcast",
            "-a",
            "com.hkmc.intent.action.TOAST",
            "-e",
            "com.hkmc.intent.extra.TOAST_MESSAGE",
            text,
            "--ez",
            "com.hkmc.intent.extra.TOAST_POPUPSHOWING",
            "true",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
    {
        thread::spawn(move || {
            let limit = Instant::now() + Duration::from_secs(5);
            loop {
                match child.try_wait() {
                    Ok(Some(_)) | Err(_) => break,
                    Ok(None) if Instant::now() >= limit => {
                        let _ = child.kill();
                        let _ = child.wait();
                        break;
                    }
                    _ => thread::sleep(Duration::from_millis(100)),
                }
            }
        });
    }
}
pub(super) fn run(case: &str) -> i32 {
    if !valid(case) || !dev_on() {
        return 1;
    }
    unsafe extern "C" {
        fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    }
    for sig in [1, 2, 15] {
        if unsafe { signal(sig, interrupt) } == usize::MAX {
            return 1;
        }
    }
    let Ok(runner) = Runner::new() else {
        return refuse("패턴 시험 환경을 확인할 수 없습니다.");
    };
    let gate = runner.java(&["gate"], "GATE ", 25).unwrap_or_default();
    let field = |key: &str| {
        gate.split_ascii_whitespace()
            .filter_map(|s| s.split_once('='))
            .find_map(|(k, v)| (k == key && number(v, -3, 99999)).then_some(v))
            .unwrap_or("-3")
    };
    let ok = gate.starts_with("GATE ok ");
    let reason = if ok {
        "0"
    } else {
        let r = field("reason");
        if number(r, 1, 4) {
            r
        } else {
            "4"
        }
    };
    let values = format!(
        "gear={} gpm={} dipo={} cps={}",
        field("gear"),
        field("gpm"),
        field("dipo"),
        field("cps")
    );
    let log = PatternLog {
        run: uptime(),
        values: values.clone(),
    };
    if case == "check" || !ok {
        log.event(
            if case == "check" { 7 } else { 6 },
            0,
            0,
            0,
            reason.parse().unwrap_or(4),
            0,
        );
        let _ = state::bookmark(
            "patgate",
            &format!(
                "check={} reason={reason} {values}",
                u8::from(case == "check")
            ),
        );
        println!("CHECK reason={reason} {values}");
        toast(&format!("패턴 시험 상태: {values}"));
        return i32::from(case != "check");
    }
    if cancelled() || jobs::start() != 0 || !jobs::filter_live() {
        return refuse("패턴 시험 기록을 시작하지 못했습니다.");
    }
    let total = CASES
        .iter()
        .filter(|c| case == "all" || case == c.0)
        .map(|c| u32::from(c.1))
        .sum();
    log.event(1, 0, 0, total, 0, 0);
    toast(&format!(
        "클러스터 패턴 시험 시작. P단 정차 중에만 실행합니다. {total}단계"
    ));
    let mut ran = 0;
    let mut failures = 0;
    let mut cause = 0;
    let mut touched = Vec::new();
    for (case_id, count, types) in CASES.iter().filter(|c| case == "all" || case == c.0) {
        for t in types.split(',') {
            if !touched.contains(&t) {
                touched.push(t);
            }
        }
        for step in 1..=*count {
            if cancelled() {
                cause = 1;
                break;
            }
            let number = case_id.as_bytes()[0] - b'a' + 1;
            log.event(2, number, step, u32::from(*count), 0, 0);
            toast(&format!("패턴 {case_id} {step}/{count}"));
            let n = step.to_string();
            let prefix = format!("STEP {case_id} {step} ");
            let line = runner
                .java(&["step", case_id, &n], &prefix, 15)
                .unwrap_or_default();
            ran += 1;
            let result = line.strip_prefix(&prefix).unwrap_or("");
            println!("{line}");
            let fail = line
                .split_ascii_whitespace()
                .find_map(|v| v.strip_prefix("fail=")?.parse::<i32>().ok())
                .unwrap_or(0);
            log.event(
                3,
                number,
                step,
                u32::from(*count),
                if result.starts_with("ok") { 0 } else { 1 },
                fail,
            );
            if cancelled() {
                cause = 1;
                break;
            }
            if result.starts_with("ok") {
                continue;
            }
            if result.starts_with("FAIL") {
                failures += 1;
                continue;
            }
            log.event(6, number, step, u32::from(*count), 4, 0);
            cause = 2;
            break;
        }
        if cause != 0 || !runner.clear(types) {
            if cause == 0 {
                cause = 3;
            }
            break;
        }
    }
    let restored = touched.is_empty() || runner.clear(&touched.join(","));
    log.event(5, 0, 0, ran, cause, failures);
    let ok = ran.saturating_sub(failures as u32 + u32::from(cause == 2));
    toast(if restored {
        "클러스터 패턴 시험 종료. 원상 복구 완료."
    } else {
        "클러스터 패턴 시험 원상 복구 실패. 정차 상태에서 헤드유닛을 다시 시작하세요."
    });
    println!(
        "PATTERN END ran={ran} ok={ok} fail={failures} cause={cause} restored={}",
        i32::from(restored)
    );
    i32::from(!restored || failures > 0 || cause != 0)
}
