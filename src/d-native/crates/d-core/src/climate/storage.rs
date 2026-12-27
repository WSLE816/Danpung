// SPDX-License-Identifier: GPL-3.0-or-later
use super::domain::{ClimateStateCore, DetectedCache};
use d_climate_wire::Protocol;
use std::{
    collections::VecDeque,
    env, fs,
    io::{self, IoSlice, Read, Write},
    os::unix::net::UnixListener,
    os::{
        fd::{AsRawFd, FromRawFd},
        unix::fs::{FileTypeExt, OpenOptionsExt, PermissionsExt},
    },
    path::{Component, Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Condvar, Mutex, MutexGuard, PoisonError,
    },
    thread,
};

const CONTROL: &str = "/data/nemesis/danpung-control";
const PROBE: &str = "d_climate.probe";
const TXRING: &str = "d_climate.txring";
const SEED: &str = "/data/data/com.daudio.app.dipo/files/danpung-cpc.detected";

pub fn atomic(path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
    replace(path, bytes, mode, true)
}
fn replace(path: &Path, bytes: &[u8], mode: u32, sync: bool) -> io::Result<()> {
    let tmp = path.with_extension(format!(
        "{}.tmp",
        path.extension().unwrap_or_default().to_string_lossy()
    ));
    // 디렉터리는 root 소유다. 중단된 이전 실행의 임시 파일은 링크를 따라가지 않고 제거한다.
    match fs::remove_file(&tmp) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
        _ => (),
    }
    let mut f = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(mode)
        .open(&tmp)?;
    let result = (|| {
        f.set_permissions(fs::Permissions::from_mode(mode))?;
        f.write_all(bytes)?;
        if sync {
            f.sync_data()?;
        }
        fs::rename(&tmp, path)
    })();
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}

/// 원자 교체로 남기는 파일 하나.
struct Target {
    path: PathBuf,
    sync: bool,
    /// 마지막으로 맡긴 내용을 쓰지 못했다.
    failed: AtomicBool,
}
impl Target {
    fn new(path: PathBuf, sync: bool) -> Arc<Self> {
        Arc::new(Self { path, sync, failed: AtomicBool::new(false) })
    }
    fn write(&self, bytes: &[u8]) {
        let result = replace(&self.path, bytes, 0o600, self.sync);
        self.failed.store(result.is_err(), Ordering::Relaxed);
    }
    fn failed(&self) -> bool {
        self.failed.load(Ordering::Relaxed)
    }
}

/// 상태와 기록 파일을 쓰는 스레드의 일감. fdatasync 한 번이 저장 장치 부하에 따라 1초를 넘기도 한다.
/// 앱 요청에 답하고 도우미의 응답 기한을 재는 스레드가 그동안 멈추지 않게 쓰기만 떼어 냈다.
/// 파일마다 아직 쓰지 않은 가장 새 내용 하나만 둔다. 한 스레드가 차례로 쓰므로 옛 내용이 새 내용을 덮지 않는다.
struct Disk {
    queue: Mutex<Queue>,
    wake: Condvar,
}
struct Queue {
    jobs: VecDeque<(Arc<Target>, Vec<u8>)>,
    writer: bool,
    busy: bool,
}
static DISK: Disk = Disk::new();
impl Disk {
    const fn new() -> Self {
        Self {
            queue: Mutex::new(Queue { jobs: VecDeque::new(), writer: false, busy: false }),
            wake: Condvar::new(),
        }
    }
    fn lock(&self) -> MutexGuard<'_, Queue> {
        self.queue.lock().unwrap_or_else(PoisonError::into_inner)
    }
    fn wait<'a>(&self, queue: MutexGuard<'a, Queue>) -> MutexGuard<'a, Queue> {
        self.wake.wait(queue).unwrap_or_else(PoisonError::into_inner)
    }
    fn put(&self, target: &Arc<Target>, bytes: Vec<u8>) {
        let mut queue = self.lock();
        if !queue.writer {
            // 스레드를 만들지 못했으면 그 자리에서 쓴다.
            drop(queue);
            target.write(&bytes);
            return;
        }
        target.failed.store(false, Ordering::Relaxed);
        match queue.jobs.iter_mut().find(|(t, _)| Arc::ptr_eq(t, target)) {
            Some((_, waiting)) => *waiting = bytes,
            None => queue.jobs.push_back((target.clone(), bytes)),
        }
        self.wake.notify_all();
    }
    fn run(&self) {
        let mut queue = self.lock();
        loop {
            if let Some((target, bytes)) = queue.jobs.pop_front() {
                queue.busy = true;
                drop(queue);
                target.write(&bytes);
                queue = self.lock();
                queue.busy = false;
                self.wake.notify_all();
            } else {
                queue = self.wait(queue);
            }
        }
    }
    fn flush(&self) {
        let mut queue = self.lock();
        while queue.busy || !queue.jobs.is_empty() {
            queue = self.wait(queue);
        }
    }
}
/// 서버가 요청을 받기 전에 한 번 부른다.
pub fn start() {
    let mut queue = DISK.lock();
    queue.writer = thread::Builder::new()
        .name("climate-disk".into())
        .spawn(|| DISK.run())
        .is_ok();
}
/// 맡긴 내용을 모두 쓸 때까지 기다린다. 끝낼 때만 부른다. 그 전에 강제로 끝나도 파일은 앞 내용 그대로다.
pub fn flush() {
    DISK.flush();
}

pub struct Bound {
    pub sockets: Vec<(Protocol, UnixListener)>,
    marker: Option<PathBuf>,
}
impl Bound {
    pub fn new(external_fixture: bool) -> io::Result<Self> {
        let dir = crate::path(CONTROL);
        if dir.ancestors().any(Path::is_symlink) || !dir.is_dir() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let path = dir.join("d_climate.addr");
        let suffix = env::var("DANPUNG_CLIMATE_SOCKET_SUFFIX").ok();
        let pair = |id: Option<&str>| -> io::Result<Vec<(Protocol, UnixListener)>> {
            let mut sockets = Vec::new();
            for proto in [Protocol::Dcl1, Protocol::Dcb1] {
                if proto == Protocol::Dcl1 || external_fixture {
                    sockets.push((
                        proto,
                        super::platform::listener(proto, id, suffix.as_deref())?,
                    ));
                }
            }
            Ok(sockets)
        };
        match pair(None) {
            Ok(sockets) => {
                match fs::remove_file(path) {
                    Err(e) if e.kind() != io::ErrorKind::NotFound => return Err(e),
                    _ => (),
                }
                Ok(Self {
                    sockets,
                    marker: None,
                })
            }
            Err(e) if e.kind() == io::ErrorKind::AddrInUse => {
                let boot = fs::read_to_string(crate::path("/proc/sys/kernel/random/boot_id"))?;
                let boot = boot.trim_end();
                let sockets = pair(Some(boot))?;
                atomic(
                    &path,
                    format!("v=1 boot={boot} mode=boot_id\n").as_bytes(),
                    0o644,
                )?;
                Ok(Self {
                    sockets,
                    marker: Some(path),
                })
            }
            Err(e) => Err(e),
        }
    }
}
impl Drop for Bound {
    fn drop(&mut self) {
        if let Some(path) = &self.marker {
            let _ = fs::remove_file(path);
        }
    }
}

// 앱이 소유한 files 경로를 uid=0으로 읽는다. 모든 구성 요소에 openat(O_NOFOLLOW)를
// 적용하여 검사 직후 링크로 바뀌어도 다른 파일이나 장치/FIFO를 시드로 받아들이지 않는다.
fn read_cache(path: &Path) -> Option<String> {
    const DIRECTORY: i32 = if cfg!(target_arch = "arm") {
        0o40000
    } else {
        0o200000
    };
    extern "C" {
        fn openat(fd: i32, path: *const std::ffi::c_char, flags: i32, ...) -> i32;
    }
    use std::os::unix::ffi::OsStrExt;
    let mut parent = fs::File::open("/").ok()?;
    let mut parts = path.components().peekable();
    if parts.next()? != Component::RootDir {
        return None;
    }
    while let Some(Component::Normal(name)) = parts.next() {
        let leaf = parts.peek().is_none();
        let flags = crate::ctl::NOFOLLOW | 0o2000000 | if leaf { 0o4000 } else { DIRECTORY };
        let name = std::ffi::CString::new(name.as_bytes()).ok()?;
        // SAFETY: name is a live NUL-terminated single component. No O_CREAT, so no mode.
        let fd = unsafe { openat(parent.as_raw_fd(), name.as_ptr(), flags) };
        if fd < 0 {
            return None;
        }
        // SAFETY: successful openat returns one newly owned descriptor.
        parent = unsafe { fs::File::from_raw_fd(fd) };
        if leaf {
            if !parent.metadata().ok()?.is_file() {
                return None;
            }
            let mut data = String::new();
            parent.take(513).read_to_string(&mut data).ok()?;
            return (data.len() <= 512).then_some(data);
        }
    }
    None
}

pub struct Cache {
    file: Arc<Target>,
    scope: String,
    last: Option<DetectedCache>,
}
impl Cache {
    #[cfg(test)]
    pub fn at(path: PathBuf) -> Self {
        Self {
            file: Target::new(path, true),
            scope: "neev|neev_kr|V039".to_owned(),
            last: None,
        }
    }
    pub fn load() -> (Self, ClimateStateCore) {
        let scope = crate::ctl::climate_scope();
        let path = crate::path(CONTROL).join("d_climate.detected");
        let last = read_cache(&path).and_then(|s| DetectedCache::parse(&s, &scope));
        let seed = last
            .clone()
            .or_else(|| {
                read_cache(&crate::path(SEED)).and_then(|s| DetectedCache::parse(&s, &scope))
            })
            .unwrap_or_default();
        (Self { file: Target::new(path, true), scope, last }, ClimateStateCore::new(seed))
    }
    pub fn save(&mut self, current: &DetectedCache) {
        if self.last.as_ref() != Some(current) || self.file.failed() {
            DISK.put(&self.file, current.serialize(&self.scope).into_bytes());
            self.last = Some(current.clone());
        }
    }
}

pub fn properties(core: &mut ClimateStateCore) {
    let byte = |key: &str| {
        let s = crate::prop::get(key).ok()?;
        let v = s.trim().parse::<i8>().ok()?;
        (v != -1 && v.to_string() == s.trim()).then_some(v)
    };
    let threshold = crate::prop::get("persist.danpung.aa.seat_c")
        .ok()
        .and_then(|s| s.trim().parse::<i32>().ok())
        .filter(|c| (0..=35).contains(c))
        .unwrap_or(18);
    core.settings(
        threshold,
        byte("persist.sys.climate.variant"),
        byte("persist.sys.climate.option4"),
    );
}

/// 원시 공조·시트 사양 수집기(`climprobe v=1`). 내용이 바뀔 때만 d_climate.probe(0600, 원자 교체)에 쓰고
/// 같은 한 줄을 DanpungClimate 로그(상세 기록 events/detail 수집 대상)에 남긴다.
/// 숫자와 식별 토큰만 담으며 개인정보는 없다.
pub struct Probe {
    file: Arc<Target>,
    last: Option<String>,
    prefix: &'static str,
    last_logged: Option<String>,
}
impl Probe {
    pub fn new() -> Self {
        Self::at(crate::path(CONTROL).join(PROBE))
    }
    pub fn at(path: PathBuf) -> Self {
        Self {
            file: Target::new(path, true),
            last: None,
            prefix: "climprobe",
            last_logged: None,
        }
    }
    pub fn bridge() -> Self {
        Self {
            prefix: "climbridge",
            ..Self::at(crate::path(CONTROL).join("d_climate.bridge"))
        }
    }
    /// 마지막 줄을 쓰지 못했다. 다시 emit하면 그 줄을 또 쓴다.
    pub fn failed(&self) -> bool {
        self.file.failed()
    }
    pub fn emit(&mut self, line: &str) {
        if self.last_logged.as_deref() != Some(line) {
            alog("DanpungClimate", &format!("{} {line}", self.prefix));
            self.last_logged = Some(line.to_owned());
        }
        if self.last.as_deref() != Some(line) || self.failed() {
            DISK.put(&self.file, format!("{line}\n").into_bytes());
            self.last = Some(line.to_owned());
        }
    }
}

/// 최근 8건 시트·핸들 쓰기 트랜잭션 링(`d_climate.txring`, 0600 원자 교체 + `ccbind v=1` 로그).
pub struct TxRing {
    limit: usize,
    prefix: &'static str,
    file: Arc<Target>,
    rows: VecDeque<String>,
}
impl TxRing {
    pub fn new() -> Self {
        Self::at(crate::path(CONTROL).join(TXRING))
    }
    pub fn at(path: PathBuf) -> Self {
        Self {
            limit: 8,
            prefix: "ccbind",
            file: Target::new(path, true),
            rows: VecDeque::with_capacity(8),
        }
    }
    /// 공조 도우미가 끝난 이유 최근 4건. 앞선 실행의 파일은 지워 이번 실행의 값만 남긴다.
    /// 새 도우미를 띄우기 전에 쓰므로 디스크에 내려쓰기를 기다리지 않는다.
    pub fn exits() -> Self {
        let path = crate::path(CONTROL).join("d_climate.exit");
        let _ = fs::remove_file(&path);
        Self { limit: 4, prefix: "climbridge", file: Target::new(path, false), rows: VecDeque::new() }
    }
    pub fn record(&mut self, line: &str) {
        if self.rows.len() >= self.limit {
            self.rows.pop_front();
        }
        self.rows.push_back(line.to_owned());
        let mut payload = String::new();
        for row in &self.rows {
            payload.push_str(row);
            payload.push('\n');
        }
        DISK.put(&self.file, payload.into_bytes());
        alog("DanpungClimate", &format!("{} {line}", self.prefix));
    }
}

/// KitKat /dev/log/main에 한 번의 writev로 쓴다. 브리지 전이 기록은 장치 실패 시 stderr를 사용한다.
pub(crate) fn alog(tag: &str, message: &str) {
    const NONBLOCK: i32 = 0o4000;
    const CLOEXEC: i32 = 0o2000000;
    let path = crate::path("/dev/log/main");
    let fallback = || {
        if message.starts_with("climbridge ") {
            let _ = writeln!(io::stderr().lock(), "{tag}: {message}");
        }
    };
    if !fs::metadata(&path).is_ok_and(|m| m.file_type().is_char_device()) {
        fallback();
        return;
    }
    let Ok(mut file) = fs::OpenOptions::new()
        .write(true)
        .custom_flags(NONBLOCK | CLOEXEC)
        .open(&path)
    else {
        fallback();
        return;
    };
    let slices = [
        IoSlice::new(&[4]),
        IoSlice::new(tag.as_bytes()),
        IoSlice::new(&[0]),
        IoSlice::new(message.as_bytes()),
        IoSlice::new(&[0]),
    ];
    if file.write_vectored(&slices).is_err() {
        fallback();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn probe_latches_last_only_after_atomic_write_succeeds() {
        let dir = env::temp_dir().join(format!("dcore-probe-latch-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let probe_path = dir.join("missing").join(PROBE);
        let mut probe = Probe::at(probe_path.clone());
        let line = "v=1 abi=0x1 backend=none usm_opt=-9,-9,-9,-9 usm_st=-9,-9,-9,-9 bcm_opt=-9,-9,-9,-9 bcm_st=-9,-9,-9,-9 vr_opt=-9 caps=0x0 last_wr=-1,-1,0x0000,0,0,0 fb=0";
        probe.emit(line);
        assert!(probe.failed());
        assert!(!probe_path.exists());

        fs::create_dir_all(probe_path.parent().unwrap()).unwrap();
        probe.emit(line);
        assert!(!probe.failed());
        assert_eq!(
            fs::read_to_string(&probe_path).unwrap(),
            format!("{line}\n")
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn a_waiting_disk_gets_only_the_newest_state_of_each_file() {
        let dir = env::temp_dir().join(format!("dcore-climate-disk-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let disk: &'static Disk = Box::leak(Box::new(Disk::new()));
        let [a, b, lost] = ["a", "b", "missing/c"].map(|name| Target::new(dir.join(name), true));
        let text = |target: &Target| fs::read_to_string(&target.path).ok();
        // 쓰는 스레드가 없으면 전처럼 그 자리에서 쓴다.
        disk.put(&a, b"first".to_vec());
        assert_eq!(text(&a).as_deref(), Some("first"));
        // 쓰기가 밀린 동안 맡긴 내용은 기다리지 않고 받는다.
        disk.lock().writer = true;
        for n in 0..50 {
            disk.put(&b, format!("b{n}").into_bytes());
            disk.put(&a, format!("a{n}").into_bytes());
            disk.put(&lost, b"x".to_vec());
        }
        assert_eq!((text(&a).as_deref(), text(&b)), (Some("first"), None));
        assert_eq!(disk.lock().jobs.len(), 3);
        thread::spawn(|| disk.run());
        disk.flush();
        assert_eq!((text(&a).as_deref(), text(&b).as_deref()), (Some("a49"), Some("b49")));
        assert_eq!(fs::metadata(&a.path).unwrap().permissions().mode() & 0o777, 0o600);
        // 쓰지 못한 것을 알 수 있고 다시 맡기면 쓴다.
        assert!(lost.failed() && !a.failed() && !b.failed());
        fs::create_dir(dir.join("missing")).unwrap();
        disk.put(&lost, b"y".to_vec());
        disk.flush();
        assert_eq!((lost.failed(), text(&lost).as_deref()), (false, Some("y")));
        fs::remove_dir_all(&dir).unwrap();
    }
}
