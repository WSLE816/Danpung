// SPDX-License-Identifier: GPL-3.0-or-later
//! NEMESIS owns the parent PID across a worker retry and climate's parked state.
use crate::{hooks, path, prop};
use std::{
    fs,
    io::{self, Read},
    os::{
        fd::AsRawFd,
        unix::{
            fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt},
            net::UnixStream,
        },
    },
    path::Path,
    process::{Child, Command, Stdio},
    sync::{
        atomic::{AtomicBool, AtomicI32, Ordering},
        OnceLock,
    },
    thread,
    time::{Duration, Instant},
};
const STOP_SIGNALS: &[i32] = &[1, 2, 15];
const CHILD_EXIT: i32 = 17;
static STOP: AtomicBool = AtomicBool::new(false);
static WAKE: AtomicI32 = AtomicI32::new(-1);
unsafe extern "C" {
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    fn send(fd: i32, ptr: *const std::ffi::c_void, len: usize, flags: i32) -> isize;
    fn kill(pid: i32, sig: i32) -> i32;
}
extern "C" fn notify(sig: i32) {
    if sig != CHILD_EXIT {
        STOP.store(true, Ordering::Relaxed);
    }
    let fd = WAKE.load(Ordering::Relaxed);
    if fd >= 0 {
        crate::sys::process::preserve_errno(|| {
            // SAFETY: the supervisor keeps this nonblocking socket open during
            // notification. send does not retain the one-byte static payload.
            unsafe { send(fd, b"x".as_ptr().cast(), 1, 0x4000) }; // MSG_NOSIGNAL
        });
    }
}
struct Signals {
    read: UnixStream,
    _write: UnixStream,
}
impl Signals {
    fn install() -> io::Result<Self> {
        let (read, writer) = UnixStream::pair()?;
        writer.set_nonblocking(true)?;
        WAKE.store(writer.as_raw_fd(), Ordering::Relaxed);
        let signals = Self {
            read,
            _write: writer,
        };
        for sig in STOP_SIGNALS.iter().copied().chain([CHILD_EXIT]) {
            // SAFETY: notify only updates atomics and sends one nonblocking wakeup.
            if unsafe { signal(sig, notify) } == usize::MAX {
                return Err(io::Error::last_os_error());
            }
        }
        Ok(signals)
    }
    fn wait(&mut self) -> io::Result<()> {
        match self.read.read(&mut [0u8; 64]) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => Ok(()),
            Ok(n) if n > 0 => Ok(()),
            Ok(_) => Err(io::ErrorKind::UnexpectedEof.into()),
            Err(e) => Err(e),
        }
    }
    fn park(&mut self) -> io::Result<()> {
        while !stopped() {
            self.wait()?;
        }
        Ok(())
    }
}
impl Drop for Signals {
    fn drop(&mut self) {
        WAKE.store(-1, Ordering::Relaxed);
    }
}
pub(crate) fn stopped() -> bool {
    STOP.load(Ordering::Relaxed)
}

/// 공조 서버가 시작할 때의 설치. 업데이트는 실행 중인 서버를 두고 파일만 바꾼다.
static PACKAGE: OnceLock<Option<(u64, u64)>> = OnceLock::new();
fn package() -> Option<(u64, u64)> {
    let core = fs::metadata(path("/data/nemesis/apps/danpung/bin/DCore")).ok()?;
    Some((core.dev(), core.ino()))
}
pub(crate) fn remember_package() {
    let _ = PACKAGE.set(package());
}
/// 서버가 시작한 뒤에 파일이 바뀌었는지 답한다. 이전 서버와 새 도우미는 서로 다른 버전이라 함께 쓰지 않는다.
/// 공조 도우미를 다시 띄워야 하는 때라면 이 서버를 끝낸다. 감독자가 새 버전의 서버를 시작한다.
pub(crate) fn replaced(climate: bool) -> bool {
    let replaced = PACKAGE.get().is_some_and(|first| *first != package());
    if replaced && climate {
        // SAFETY: the signal goes to this process, whose handler only wakes its loop.
        unsafe { kill(std::process::id() as i32, 15) };
    }
    replaced
}

struct Worker(Child);
impl Worker {
    fn start(cmd: &mut Command) -> io::Result<Self> {
        crate::sys::child::guard_parent(cmd);
        cmd.spawn().map(Self)
    }
    fn status(&mut self) -> io::Result<Option<i32>> {
        Ok(self.0.try_wait()?.map(|s| s.code().unwrap_or(128)))
    }
}
impl Drop for Worker {
    fn drop(&mut self) {
        if self.0.try_wait().is_ok_and(|s| s.is_some()) {
            return;
        }
        // SAFETY: this is our live, unreaped child. The PID cannot refer to a group.
        unsafe {
            kill(self.0.id() as i32, 15);
        }
        let until = Instant::now() + Duration::from_millis(75);
        while Instant::now() < until {
            if self.0.try_wait().is_ok_and(|s| s.is_some()) {
                return;
            }
            thread::sleep(Duration::from_millis(2));
        }
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}
fn count(text: &str, boot: &str) -> Option<u8> {
    let mut fields = text.lines().next()?.split_ascii_whitespace();
    let saved = fields.next()?;
    if saved != boot {
        return Some(0);
    }
    let count = match fields.next()? {
        "0" => 0,
        "1" => 1,
        _ => return None,
    };
    fields.next().is_none().then_some(count)
}
/// 이번 부팅에 충돌한 횟수. 퓨즈를 다 썼거나 읽을 수 없으면 `None`이고 감독자는 서버를 시작하지 않는다.
pub(crate) fn read_count(file: &Path, boot: &str) -> Option<u8> {
    match hooks::read_file(file, 256) {
        Ok(data) => std::str::from_utf8(&data).ok().and_then(|s| count(s, boot)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Some(0),
        Err(_) => None,
    }
}
fn write_count(file: &Path, boot: &str, n: u8) -> io::Result<()> {
    use std::io::Write;
    let tmp = file.with_extension(format!("new.{}", std::process::id()));
    let mut output = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o644)
        .open(&tmp)?;
    let result = (|| {
        writeln!(output, "{boot} {n}")?;
        output.set_permissions(fs::Permissions::from_mode(0o644))?;
        if stopped() || file.is_symlink() {
            return Err(io::ErrorKind::Interrupted.into());
        }
        fs::rename(&tmp, file)
    })();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}
fn enabled(control: &Path, name: &str) -> bool {
    let module = if name == "health" {
        "DHealth.off"
    } else {
        "DClimate.off"
    };
    ["D.off", "D.off.safemode", "DCore.off", module]
        .iter()
        .all(|f| !hooks::exists(&control.join(f)))
}
fn clear_safemode(control: &Path) -> io::Result<()> {
    let flag = control.join("D.off.safemode");
    if hooks::regular(&flag)
        && hooks::nemesis_status().is_ok_and(|s| {
            s.lines()
                .next()
                .is_some_and(|line| line.split_ascii_whitespace().any(|t| t == "safe=0"))
        })
    {
        fs::remove_file(flag)?;
        prop::set("sys.danpung.doff_cleared", "1")?;
    }
    Ok(())
}
fn incident_tags() -> Vec<String> {
    if !crate::incident::monitor_allowed() {
        return Vec::new();
    }
    let mut tags = std::collections::BTreeMap::new();
    for &(name, level) in crate::logd::BASIC_TAG_SPEC
        .iter()
        .chain(crate::logd::DETAIL_TAG_SPEC)
    {
        let entry = tags.entry(name).or_insert(level);
        *entry = (*entry).min(level);
    }
    tags.into_iter()
        .filter_map(|(name, level)| {
            let c = b"??VDIWEFS".get(usize::from(level))?;
            Some(format!("{name}:{}", *c as char))
        })
        .collect()
}

fn fallback(core: &Path, signals: &mut Signals) -> io::Result<()> {
    // 동일한 분류/보존 규칙을 사용하되 부팅 퓨즈 발생 시 구형 logcat 텍스트 경로를 사용한다.
    let mut log = Worker::start(
        Command::new(path("/system/bin/logcat"))
            .args(["-v", "threadtime", "-b", "main", "-b", "system"])
            .args(incident_tags())
            .args([
                "AndroidRuntime:E",
                "linker:W",
                "dalvikvm:W",
                "DanpungNative:W",
                "DanpungNativeEpoch:I",
                "EV6AAC:I",
                "*:S",
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::piped()),
    )?;
    let pipe = log.0.stdout.take().ok_or_else(hooks::invalid)?;
    let mut monitor = Worker::start(
        Command::new(core)
            .args(["health", "--stdin-threadtime"])
            .stdin(pipe),
    )?;
    while !stopped() && monitor.status()?.is_none() {
        signals.wait()?;
    }
    Ok(())
}
#[inline(never)]
fn supervise(name: &str, signals: &mut Signals) -> io::Result<()> {
    let core = path("/data/nemesis/apps/danpung/bin/DCore");
    if !core.parent().is_some_and(hooks::checked_dir) || !hooks::regular(&core) {
        return Err(hooks::invalid());
    }
    let control = path("/data/nemesis/danpung-control");
    if !control.parent().is_some_and(hooks::checked_dir) {
        return Err(hooks::invalid());
    }
    match fs::DirBuilder::new().mode(0o755).create(&control) {
        Err(e) if e.kind() != io::ErrorKind::AlreadyExists => return Err(e),
        _ => (),
    }
    if !hooks::checked_dir(&control) {
        return Err(hooks::invalid());
    }
    fs::set_permissions(&control, fs::Permissions::from_mode(0o755))?;
    if name == "health" {
        clear_safemode(&control)?;
        // Lifetime belongs to the one NEMESIS-managed native supervisor, across worker restarts.
        if enabled(&control, name) {
            crate::hub::start();
            if crate::ctl::restore_guidance().is_err() {
                diagnostic!("DCore: projection startup settings unavailable");
            }
        }
    }
    let boot = fs::read_to_string(path("/proc/sys/kernel/random/boot_id"))?;
    let boot = boot.trim_end();
    if boot.len() != 36 || !boot.bytes().all(|b| b == b'-' || b.is_ascii_hexdigit()) {
        return Err(hooks::invalid());
    }
    let fuse = control.join(format!("dcrash.{name}"));
    while !stopped() && enabled(&control, name) && read_count(&fuse, boot).is_some() {
        let started = package();
        let mut child = Worker::start(Command::new(&core).arg(name).stdin(Stdio::null()));
        let rc = match child.as_mut() {
            Ok(worker) => loop {
                if stopped() {
                    return Ok(());
                }
                if let Some(code) = worker.status()? {
                    break code;
                }
                signals.wait()?;
            },
            Err(e) if e.kind() == io::ErrorKind::NotFound => 127,
            Err(_) => 126,
        };
        if stopped() {
            return Ok(());
        }
        if rc == 0 && name == "health" {
            return Ok(());
        }
        // 업데이트 중에 끝난 이전 서버는 충돌로 세지 않는다. NEMESIS가 보관한 이전 폴더를 치우면 복사가 끝난 것이다.
        if name == "climate" && (package().is_none() || package() != started) {
            let kept = path("/data/nemesis/apps/.danpung.old");
            while !stopped() && (package().is_none() || hooks::exists(&kept)) {
                thread::sleep(Duration::from_millis(500));
            }
            continue;
        }
        if rc == 0 || rc == 75 {
            break;
        }
        let Some(current) = read_count(&fuse, boot) else {
            break;
        };
        if matches!(rc, 126 | 127) {
            if name == "climate" {
                write_count(&fuse, boot, 2)?;
            }
            break;
        }
        write_count(&fuse, boot, current + 1)?;
    }
    if stopped() {
        return Ok(());
    }
    if name == "health" {
        fallback(&core, signals)
    } else {
        signals.park()
    }
}
#[inline(never)]
pub(crate) fn run(name: &str) -> i32 {
    if !matches!(name, "health" | "climate") {
        return 64;
    }
    let Ok(mut signals) = Signals::install() else {
        return 1;
    };
    let result = supervise(name, &mut signals);
    if name == "health" {
        crate::incident::stop_producers();
    }
    if result.is_err() {
        if name == "climate" {
            let _ = signals.park();
        } else {
            return 1;
        }
    }
    0
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn validates_fuse_against_this_boot() {
        assert_eq!(count("A 1\n", "A"), Some(1));
        assert_eq!(count("A 2\n", "A"), None);
        assert_eq!(count("B 2\n", "A"), Some(0));
        assert_eq!(count("A +1\n", "A"), None);
        assert_eq!(count("A 0 extra\n", "A"), None);
    }

    #[test]
    fn fixture_supervisor() {
        if std::env::var_os("DANPUNG_FIXTURE_CLIMATE_SUPERVISOR").is_some() {
            assert_eq!(run("climate"), 0);
        }
    }
    #[test]
    fn parks_after_two_crashes_and_forwards_stop_without_a_crash() {
        let root = std::env::temp_dir().join(format!("dp-climate-fuse-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Temp(std::path::PathBuf);
        impl Drop for Temp {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _temp = Temp(root.clone());
        let bin = root.join("data/nemesis/apps/danpung/bin");
        let control = root.join("data/nemesis/danpung-control");
        let kernel = root.join("proc/sys/kernel/random");
        for d in [&bin, &control, &kernel] {
            fs::create_dir_all(d).unwrap();
        }
        let boot = "12345678-1234-1234-1234-123456789abc";
        fs::write(kernel.join("boot_id"), boot).unwrap();
        let worker = bin.join("DCore");
        let start = || {
            Worker::start(
                Command::new(std::env::current_exe().unwrap())
                    .args([
                        "--exact",
                        "service::tests::fixture_supervisor",
                        "--nocapture",
                    ])
                    .env("DANPUNG_FIXTURE_CLIMATE_SUPERVISOR", "1")
                    .env("DANPUNG_ROOT", &root)
                    .stdout(Stdio::null()),
            )
            .unwrap()
        };
        let await_file = |p: &Path, expected: &str| {
            let deadline = Instant::now() + Duration::from_secs(3);
            while fs::read_to_string(p).ok().as_deref() != Some(expected) {
                assert!(Instant::now() < deadline, "missing {}", p.display());
                thread::sleep(Duration::from_millis(5));
            }
        };
        let fuse = control.join("dcrash.climate");
        fs::write(&worker, b"#!/bin/sh\nexit 3\n").unwrap();
        fs::set_permissions(&worker, fs::Permissions::from_mode(0o755)).unwrap();
        let mut supervisor = start();
        await_file(&fuse, &format!("{boot} 2\n"));
        assert_eq!(fs::metadata(&fuse).unwrap().mode() & 0o777, 0o644);
        assert!(supervisor.status().unwrap().is_none());
        unsafe {
            kill(supervisor.0.id() as i32, 15);
        }
        assert!(supervisor.0.wait().unwrap().success());

        fs::remove_file(&fuse).unwrap();
        // 셸의 sleep 자식에 의존하지 않도록 준비 신호 후 exec한다.
        fs::write(
            &worker,
            b"#!/bin/sh\necho ready > \"$DANPUNG_ROOT/ready\"\nexec sleep 30\n",
        )
        .unwrap();
        let mut supervisor = start();
        await_file(&root.join("ready"), "ready\n");
        unsafe {
            kill(supervisor.0.id() as i32, 15);
        }
        assert!(supervisor.0.wait().unwrap().success());
        assert!(!fuse.exists());

        // 업데이트가 파일을 바꾼 뒤에 끝난 이전 서버. NEMESIS의 순서대로 이전 폴더를 옮기고 새 파일을 복사한 다음
        // 옮겨 둔 폴더를 치운다. 그때 새 버전으로 시작하고 충돌로 세지 않는다.
        let ready = root.join("ready");
        let kept = root.join("data/nemesis/apps/.danpung.old");
        let script = |p: &Path, text: &str, mode: u32| {
            fs::write(p, text).unwrap();
            fs::set_permissions(p, fs::Permissions::from_mode(mode)).unwrap();
        };
        let old = |end: &str| {
            script(&worker, &format!("#!/bin/sh\necho old > \"$DANPUNG_ROOT/ready\"\nwhile [ ! -f \"$DANPUNG_ROOT/end\" ]; do sleep 0.05; done\n{end}\n"), 0o755);
        };
        // 두 번 확인하는 동안 새로 시작한 것도 충돌 기록도 없어야 한다.
        let waits = |why: &str| {
            thread::sleep(Duration::from_millis(1200));
            assert!(!fuse.exists() && !ready.exists(), "{why}");
        };
        for (end, finish) in [("exit 0", true), ("exit 3", true), ("exit 3", false)] {
            old(end);
            let mut supervisor = start();
            await_file(&ready, "old\n");
            fs::create_dir(&kept).unwrap();
            fs::rename(&worker, kept.join("DCore")).unwrap();
            fs::remove_file(&ready).unwrap();
            fs::write(root.join("end"), "").unwrap();
            waits("the package is gone");
            let new = "#!/bin/sh\necho new > \"$DANPUNG_ROOT/ready\"\nexec sleep 30\n";
            script(&worker, new, 0o644);
            waits("NEMESIS still copies");
            fs::set_permissions(&worker, fs::Permissions::from_mode(0o755)).unwrap();
            waits("the installation is not finished");
            if finish {
                fs::rename(&kept, root.join("kept")).unwrap();
                await_file(&ready, "new\n");
            }
            let asked = Instant::now();
            unsafe {
                kill(supervisor.0.id() as i32, 15);
            }
            assert!(supervisor.0.wait().unwrap().success());
            assert!(asked.elapsed() < Duration::from_secs(1) && !fuse.exists());
            fs::remove_dir_all(if finish { root.join("kept") } else { kept.clone() }).unwrap();
            fs::remove_file(root.join("end")).unwrap();
            let _ = fs::remove_file(&ready);
        }

        // 전원이 끊겨 남은 폴더는 바뀌지 않은 설치의 시작을 늦추지 않고, 두 번 충돌하면 그대로 멈춘다.
        fs::create_dir(&kept).unwrap();
        script(&worker, "#!/bin/sh\necho x >> \"$DANPUNG_ROOT/ready\"\nexit 3\n", 0o755);
        let mut supervisor = start();
        await_file(&fuse, &format!("{boot} 2\n"));
        assert_eq!(fs::read_to_string(&ready).unwrap(), "x\nx\n");
        assert!(supervisor.status().unwrap().is_none());
    }

    #[test]
    fn a_replaced_package_starts_no_helper_and_ends_the_old_server() {
        const ROLE: &str = "DANPUNG_FIXTURE_REPLACED_PACKAGE";
        if std::env::var_os(ROLE).is_some() {
            let core = path("/data/nemesis/apps/danpung/bin/DCore");
            let helper = |name: &str, nice: &str| {
                let mut cmd = Command::new(path(name));
                cmd.arg(nice);
                crate::sys::child::guard_parent(&mut cmd);
                cmd.status().is_ok_and(|s| s.success())
            };
            let _signals = Signals::install().unwrap();
            let (vm, climate) = ("/system/bin/app_process", "--nice-name=DClimateBinder");
            remember_package();
            assert!(helper(vm, climate) && !stopped());
            fs::rename(&core, core.with_extension("old")).unwrap();
            fs::copy(core.with_extension("old"), &core).unwrap();
            assert!(helper("/system/xbin/nemesis", "") && !stopped(), "only helpers come from the package");
            assert!(!helper(vm, "--nice-name=DTbtPrimary") && !stopped(), "guidance alone does not end climate");
            assert!(!helper(vm, climate) && stopped());
            return;
        }
        let root = std::env::temp_dir().join(format!("dp-climate-package-{}", std::process::id()));
        for name in ["data/nemesis/apps/danpung/bin/DCore", "system/bin/app_process", "system/xbin/nemesis"] {
            let file = root.join(name);
            fs::create_dir_all(file.parent().unwrap()).unwrap();
            fs::write(&file, b"#!/bin/sh\nexit 0\n").unwrap();
            fs::set_permissions(&file, fs::Permissions::from_mode(0o755)).unwrap();
        }
        let ok = Command::new(std::env::current_exe().unwrap())
            .args(["--exact", "service::tests::a_replaced_package_starts_no_helper_and_ends_the_old_server", "--nocapture"])
            .env(ROLE, "1")
            .env("DANPUNG_ROOT", &root)
            .status();
        let _ = fs::remove_dir_all(&root);
        assert!(ok.unwrap().success());
    }
}
