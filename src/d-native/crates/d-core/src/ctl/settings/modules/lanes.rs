// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use crate::ctl::NOFOLLOW;
use std::os::fd::AsRawFd;
use std::os::unix::fs::MetadataExt;
use std::path::Component;

const NONBLOCK: i32 = 0x800;
const F_WRLCK: i16 = 1;
const F_UNLCK: i16 = 2;
const SEEK_SET: i16 = 0;
// 32-bit Linux(ARM musl)의 fcntl은 64-bit off_t와 F_SETLK64(13),
// 64-bit Linux(x86_64/aarch64)는 F_SETLK(6)를 사용한다.
const F_SETLK: i32 = if cfg!(target_pointer_width = "32") {
    13
} else {
    6
};
const LOCK_SPIN_ATTEMPTS: usize = 120;
const LOCK_SPIN_MS: u64 = 10;

#[repr(C)]
struct Flock {
    l_type: i16,
    l_whence: i16,
    l_start: i64,
    l_len: i64,
    l_pid: i32,
}

unsafe extern "C" {
    fn fcntl(fd: i32, cmd: i32, ...) -> i32;
}

#[cfg_attr(test, derive(Debug))]
enum AppLock {
    Unlocked,
    Acquired(fs::File),
    Busy,
}

pub(super) struct AppGuard {
    _lock: Option<fs::File>,
    _dir: fs::File,
}

fn is_contended(err: &io::Error) -> bool {
    matches!(
        err.kind(),
        io::ErrorKind::WouldBlock | io::ErrorKind::PermissionDenied
    ) || matches!(err.raw_os_error(), Some(11 | 13))
}

fn try_lock_exclusive(file: &fs::File) -> io::Result<bool> {
    let fd = file.as_raw_fd();
    let lock = Flock {
        l_type: F_WRLCK,
        l_whence: SEEK_SET,
        l_start: 0,
        l_len: 0,
        l_pid: 0,
    };
    loop {
        // SAFETY: F_SETLK reads the matching repr(C) flock for this ABI.
        // This POSIX lock must also serialize against Java FileChannel.lock().
        if unsafe { fcntl(fd, F_SETLK, &lock) } == 0 {
            break;
        }
        let err = io::Error::last_os_error();
        if err.kind() == io::ErrorKind::Interrupted {
            continue;
        }
        if is_contended(&err) {
            return Ok(false);
        }
        return Err(err);
    }
    loop {
        let Err(err) = file.try_lock().map_err(io::Error::from) else {
            return Ok(true);
        };
        if err.kind() == io::ErrorKind::Interrupted {
            continue;
        }
        if is_contended(&err) {
            let unlock = Flock {
                l_type: F_UNLCK,
                ..lock
            };
            // SAFETY: same live file and ABI as above, releasing our POSIX lock.
            let _ = unsafe { fcntl(fd, F_SETLK, &unlock) };
            return Ok(false);
        }
        return Err(err);
    }
}

fn lock_exclusive_bounded(file: &fs::File) -> io::Result<bool> {
    for attempt in 0..LOCK_SPIN_ATTEMPTS {
        if try_lock_exclusive(file)? {
            return Ok(true);
        }
        if attempt + 1 < LOCK_SPIN_ATTEMPTS {
            std::thread::sleep(std::time::Duration::from_millis(LOCK_SPIN_MS));
        }
    }
    Ok(false)
}

// root 실행 중 O_CREAT로 d_lanes.lock을 만들면 앱 UID가 rw 열기에서 EACCES로
// 실패하므로 기존 정규 파일만 O_CREAT 없이 열어 시간 상한 배타 잠금을 잡는다.
// 앱 프로세스가 멈춘 채 잠금을 쥐고 있어도 ctl이 영구 교착되지 않도록 상한 초과 시 Busy를 반환한다.
fn open_app_lock(dir_path: &Path, prefix: &str) -> io::Result<AppLock> {
    let lock_path = dir_path.join(format!("{prefix}.lock"));
    for _ in 0..4 {
        match fs::symlink_metadata(&lock_path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(AppLock::Unlocked),
            Err(e) => return Err(e),
            Ok(meta) if !meta.is_file() => return Err(invalid()),
            Ok(_) => (),
        }
        let file = match fs::OpenOptions::new()
            .read(true)
            .write(true)
            .custom_flags(NOFOLLOW | NONBLOCK)
            .open(&lock_path)
        {
            Ok(file) => file,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(AppLock::Unlocked),
            Err(e) => return Err(e),
        };
        let opened = file.metadata()?;
        if !opened.is_file() {
            return Err(invalid());
        }
        if !lock_exclusive_bounded(&file)? {
            return Ok(AppLock::Busy);
        }
        match fs::symlink_metadata(&lock_path) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
            Ok(now) if !now.is_file() => return Err(invalid()),
            Ok(now) if now.ino() == opened.ino() && now.dev() == opened.dev() => {
                return Ok(AppLock::Acquired(file));
            }
            Ok(_) => continue,
        }
    }
    Err(invalid())
}

const PACKAGES: [&str; 4] = [
    "com.google.android.projection.sink",
    "com.daudio.app.dipo",
    "com.tcc.iap2server",
    "com.mnsoft.navi",
];
const RECORDS: [&str; 3] = ["loading", "starts", "sess_guard"];

fn app_files(module: &str) -> (&'static str, &'static [&'static str]) {
    match module {
        "DLanes" => ("d_lanes", &PACKAGES),
        "DCarPlay" => ("d_carplay", &["com.daudio.app.dipo", "com.tcc.iap2server"]),
        "DAA" => ("d_aa", &["com.google.android.projection.sink"]),
        _ => ("", &[]),
    }
}

fn root(key: &str, default: &str) -> PathBuf {
    std::env::var_os(key)
        .filter(|p| !p.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| path(default))
}

pub(super) fn system_library(module: &str) -> PathBuf {
    root("DANPUNG_SYSTEM_ROOT", "/system").join(format!("lib/lib{module}.so"))
}

fn pinned(dir: &fs::File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd()))
}

// 앱이 files 디렉터리를 교체해도 이미 검사한 디렉터리 안에서만 읽고 지운다.
fn app_dir(data: &Path, pkg: &str) -> io::Result<fs::File> {
    if !data.is_absolute()
        || data == Path::new("/")
        || data.starts_with("/system")
        || data
            .as_os_str()
            .as_encoded_bytes()
            .windows(2)
            .any(|b| b == b"..")
    {
        return Err(invalid());
    }
    let directory_flag = if cfg!(target_arch = "arm") {
        0x4000
    } else {
        0x10000
    };
    let mut dir = fs::File::open("/")?;
    let mut files = data.join(pkg);
    files.push("files");
    for component in files.components() {
        if let Component::Normal(name) = component {
            dir = fs::OpenOptions::new()
                .read(true)
                .custom_flags(NOFOLLOW | directory_flag)
                .open(pinned(&dir).join(name))?;
        }
    }
    Ok(dir)
}

fn record_fused(dir: &Path, prefix: &str, record: &str, boot: &str) -> bool {
    let Some(data) = crate::ctl::read_app_record(&dir.join(format!("{prefix}.{record}")), 128)
    else {
        return false;
    };
    let line = data.strip_suffix('\n').unwrap_or(&data);
    if record == "loading" {
        return line.strip_prefix("v=1 boot=") == Some(boot);
    }
    let Some((a, b)) = line
        .strip_prefix(boot)
        .and_then(|s| s.strip_prefix(' '))
        .and_then(|s| s.split_once(' '))
    else {
        return false;
    };
    if ![a, b]
        .iter()
        .all(|s| !s.is_empty() && s.bytes().all(|c| c.is_ascii_digit()))
    {
        return false;
    }
    if record == "starts" {
        !matches!(b.trim_start_matches('0'), "" | "1" | "2")
    } else {
        // 양수 시각은 아직 정상 종료할 수 있는 세션이다. Java가 부팅 래치를 걸면 0을 기록한다.
        b == "0" && !matches!(a.trim_start_matches('0'), "" | "1")
    }
}

pub(super) fn fused(module: &str, boot: &str) -> bool {
    if boot.is_empty() {
        return false;
    }
    let data = root("DANPUNG_DATA_ROOT", "/data/data");
    let (prefix, packages) = app_files(module);
    for pkg in packages {
        let Ok(dir) = app_dir(&data, pkg) else {
            continue;
        };
        let p = pinned(&dir);
        if RECORDS
            .iter()
            .any(|record| record_fused(&p, prefix, record, boot))
        {
            return true;
        }
    }
    false
}

pub(super) fn data_root() -> PathBuf {
    root("DANPUNG_DATA_ROOT", "/data/data")
}

pub(super) fn add_targets(module: &str, targets: &mut Vec<PathBuf>) -> io::Result<Vec<AppGuard>> {
    add_targets_in(&data_root(), module, targets)
}

pub(super) fn add_targets_in(
    data: &Path,
    module: &str,
    targets: &mut Vec<PathBuf>,
) -> io::Result<Vec<AppGuard>> {
    let mut guards = Vec::new();
    let (prefix, packages) = app_files(module);
    for pkg in packages {
        let dir = match app_dir(data, pkg) {
            Ok(dir) => dir,
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e),
        };
        let p = pinned(&dir);
        let lock = match open_app_lock(&p, prefix)? {
            AppLock::Unlocked => None,
            AppLock::Acquired(file) => Some(file),
            AppLock::Busy => return Err(io::Error::from(io::ErrorKind::WouldBlock)),
        };
        for record in RECORDS {
            targets.push(p.join(format!("{prefix}.{record}")));
            // 앱이 처음 잠금을 만드는 동안 새로 생기는 임시 파일은 그 잠금 없이는 건드리지 않는다.
            for suffix in [".tmp", ".new"] {
                let target = p.join(format!("{prefix}.{record}{suffix}"));
                if lock.is_some() {
                    targets.push(target);
                } else {
                    safe_target(&target)?;
                }
            }
        }
        guards.push(AppGuard {
            _lock: lock,
            _dir: dir,
        });
    }
    Ok(guards)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Write};
    use std::os::unix::fs::symlink;
    use std::process::{Command, Stdio};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::mpsc;
    use std::time::Duration;

    const F_SETLKW_TEST: i32 = if cfg!(target_pointer_width = "32") {
        14
    } else {
        7
    };

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(prefix: &str) -> Self {
            static SEQ: AtomicUsize = AtomicUsize::new(0);
            let dir = std::env::temp_dir().join(format!(
                "danpung-lanes-{prefix}-{}-{}",
                std::process::id(),
                SEQ.fetch_add(1, Ordering::Relaxed)
            ));
            fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn open_app_lock_no_creat_preserves_inode_and_rejects_non_regular() {
        let base = TempDir::new("lock-checks");
        assert!(matches!(
            open_app_lock(&base.0, "d_lanes").unwrap(),
            AppLock::Unlocked
        ));
        assert!(!base.0.join("d_lanes.lock").exists());

        let lock = base.0.join("d_lanes.lock");
        fs::write(&lock, b"keep").unwrap();
        let before_ino = fs::symlink_metadata(&lock).unwrap().ino();
        let held = open_app_lock(&base.0, "d_lanes").unwrap();
        assert!(matches!(held, AppLock::Acquired(_)));
        drop(held);
        assert_eq!(fs::symlink_metadata(&lock).unwrap().ino(), before_ino);
        assert_eq!(fs::read(&lock).unwrap(), b"keep");

        let other = base.0.join("other");
        fs::write(&other, b"x").unwrap();
        fs::remove_file(&lock).unwrap();
        symlink(&other, &lock).unwrap();
        assert_eq!(
            open_app_lock(&base.0, "d_lanes").unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );

        fs::remove_file(&lock).unwrap();
        fs::create_dir(&lock).unwrap();
        assert_eq!(
            open_app_lock(&base.0, "d_lanes").unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
    }

    #[test]
    fn lock_holder_helper() {
        let Some(target) = std::env::var_os("DANPUNG_TEST_LOCK_FILE") else {
            return;
        };
        let file = fs::OpenOptions::new()
            .read(true)
            .write(true)
            .open(target)
            .unwrap();
        // DLanesBridge.java의 FileChannel.lock()과 동일한 POSIX fcntl 배타 잠금만 잡는다.
        let lock = Flock {
            l_type: F_WRLCK,
            l_whence: SEEK_SET,
            l_start: 0,
            l_len: 0,
            l_pid: 0,
        };
        assert_eq!(unsafe { fcntl(file.as_raw_fd(), F_SETLKW_TEST, &lock) }, 0);
        replyln!("LOCKED");
        let _ = io::stdout().flush();
        let mut line = String::new();
        let _ = io::stdin().read_line(&mut line);
        drop(file);
    }

    #[test]
    fn open_app_lock_serializes_with_posix_fcntl_holder() {
        let base = TempDir::new("fcntl-wait");
        let lock = base.0.join("d_lanes.lock");
        fs::write(&lock, b"keep").unwrap();
        let before_ino = fs::symlink_metadata(&lock).unwrap().ino();

        let mut child = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "ctl::settings::modules::lanes::tests::lock_holder_helper",
                "--nocapture",
            ])
            .env("DANPUNG_TEST_LOCK_FILE", &lock)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();

        let mut reader = BufReader::new(child.stdout.take().unwrap());
        let mut ready = String::new();
        loop {
            ready.clear();
            let n = reader.read_line(&mut ready).unwrap();
            assert!(n > 0, "lock holder exited before signalling LOCKED");
            if ready.trim() == "LOCKED" {
                break;
            }
        }

        let dir = base.0.clone();
        let (tx, rx) = mpsc::channel();
        let waiter = std::thread::spawn(move || {
            let res =
                open_app_lock(&dir, "d_lanes").map(|state| matches!(state, AppLock::Acquired(_)));
            let _ = tx.send(res);
        });

        assert!(
            matches!(
                rx.recv_timeout(Duration::from_millis(200)),
                Err(mpsc::RecvTimeoutError::Timeout)
            ),
            "open_app_lock must block while another process holds POSIX fcntl F_WRLCK"
        );

        let mut stdin = child.stdin.take().unwrap();
        stdin.write_all(b"release\n").unwrap();
        drop(stdin);
        assert!(child.wait().unwrap().success());

        assert!(rx.recv_timeout(Duration::from_secs(5)).unwrap().unwrap());
        waiter.join().unwrap();
        assert_eq!(fs::symlink_metadata(&lock).unwrap().ino(), before_ino);
        assert_eq!(fs::read(&lock).unwrap(), b"keep");
    }

    #[test]
    fn open_app_lock_falls_back_to_busy_when_holder_stays_wedged() {
        let base = TempDir::new("fcntl-busy");
        let lock = base.0.join("d_lanes.lock");
        fs::write(&lock, b"keep").unwrap();
        let before_ino = fs::symlink_metadata(&lock).unwrap().ino();

        let mut child = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "ctl::settings::modules::lanes::tests::lock_holder_helper",
                "--nocapture",
            ])
            .env("DANPUNG_TEST_LOCK_FILE", &lock)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();

        let mut reader = BufReader::new(child.stdout.take().unwrap());
        let mut ready = String::new();
        loop {
            ready.clear();
            let n = reader.read_line(&mut ready).unwrap();
            assert!(n > 0);
            if ready.trim() == "LOCKED" {
                break;
            }
        }

        let state = open_app_lock(&base.0, "d_lanes").unwrap();
        assert!(matches!(state, AppLock::Busy));

        let mut stdin = child.stdin.take().unwrap();
        stdin.write_all(b"release\n").unwrap();
        drop(stdin);
        assert!(child.wait().unwrap().success());
        assert_eq!(fs::symlink_metadata(&lock).unwrap().ino(), before_ino);
    }

    #[test]
    fn add_targets_rejects_busy_with_would_block() {
        let base = TempDir::new("add-targets-busy");
        let files_dir = base.0.join("com.daudio.app.dipo/files");
        fs::create_dir_all(&files_dir).unwrap();
        let lock = files_dir.join("d_lanes.lock");
        fs::write(&lock, b"keep").unwrap();
        let before_ino = fs::symlink_metadata(&lock).unwrap().ino();

        let mut child = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "ctl::settings::modules::lanes::tests::lock_holder_helper",
                "--nocapture",
            ])
            .env("DANPUNG_TEST_LOCK_FILE", &lock)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();

        let mut reader = BufReader::new(child.stdout.take().unwrap());
        let mut ready = String::new();
        loop {
            ready.clear();
            let n = reader.read_line(&mut ready).unwrap();
            assert!(n > 0);
            if ready.trim() == "LOCKED" {
                break;
            }
        }

        let mut targets = Vec::new();
        let err = add_targets_in(&base.0, "DLanes", &mut targets)
            .err()
            .expect("busy app lock must return WouldBlock");
        assert_eq!(err.kind(), io::ErrorKind::WouldBlock);

        let mut stdin = child.stdin.take().unwrap();
        stdin.write_all(b"release\n").unwrap();
        drop(stdin);
        assert!(child.wait().unwrap().success());
        assert_eq!(fs::symlink_metadata(&lock).unwrap().ino(), before_ino);
    }
}
