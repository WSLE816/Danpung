// SPDX-License-Identifier: GPL-3.0-or-later
//! Linux ARMv7/호스트 공통 ABI. 모든 fd는 생성 즉시 소유 객체에 넣는다.
use d_climate_wire::Protocol;
use std::io::{self, Read};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::fs::MetadataExt;
use std::os::unix::net::{UnixListener, UnixStream};
use std::os::unix::process::ExitStatusExt;
use std::path::Path;
use std::process::{Child, ChildStdout, Command, Stdio};
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::OnceLock;
use std::task::Poll;
use std::time::{Duration, Instant};

const AF_UNIX: u16 = 1;
use crate::sys::process::NONBLOCK;
const CLOEXEC: i32 = 0o2000000;
pub const IN: i16 = 1;
pub const OUT: i16 = 4;

#[repr(C)]
struct Address {
    family: u16,
    path: [u8; 108],
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub struct Cred {
    pub pid: i32,
    pub uid: u32,
    pub gid: u32,
}

#[repr(C)]
pub struct PollFd {
    pub fd: RawFd,
    pub events: i16,
    pub revents: i16,
}
impl PollFd {
    pub fn new(fd: RawFd, events: i16) -> Self {
        Self {
            fd,
            events,
            revents: 0,
        }
    }
}

extern "C" {
    fn socket(family: i32, kind: i32, protocol: i32) -> i32;
    fn connect(fd: i32, addr: *const u8, len: u32) -> i32;
    fn bind(fd: i32, addr: *const core::ffi::c_void, size: u32) -> i32;
    fn listen(fd: i32, backlog: i32) -> i32;
    fn accept4(fd: i32, addr: *mut Address, size: *mut u32, flags: i32) -> i32;
    fn getsockopt(fd: i32, level: i32, opt: i32, val: *mut Cred, len: *mut u32) -> i32;
    fn poll(fds: *mut PollFd, n: usize, ms: i32) -> i32;
    fn pipe2(pair: *mut i32, flags: i32) -> i32;
    fn write(fd: i32, buf: *const u8, size: usize) -> isize;
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    fn kill(pid: i32, sig: i32) -> i32;
}

fn checked(rc: i32) -> io::Result<i32> {
    if rc < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(rc)
    }
}

fn nonblocking(fd: &OwnedFd) -> io::Result<()> {
    let flags = crate::sys::process::flags(fd)?;
    if flags & NONBLOCK == 0 {
        return Err(io::Error::other("blocking climate socket"));
    }
    Ok(())
}

pub fn listener(
    protocol: Protocol,
    boot: Option<&str>,
    suffix: Option<&str>,
) -> io::Result<UnixListener> {
    let mut addr = Address {
        family: AF_UNIX,
        path: [0; 108],
    };
    let mut used = protocol
        .address(boot, &mut addr.path)
        .map_err(|_| io::ErrorKind::InvalidInput)?;
    if let Some(suffix) = suffix {
        if suffix.is_empty()
            || !suffix
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let Some((separator, tail)) = addr.path.get_mut(used..).and_then(<[_]>::split_first_mut) else {
            return Err(io::ErrorKind::InvalidInput.into());
        };
        let slot = tail.get_mut(..suffix.len()).ok_or(io::ErrorKind::InvalidInput)?;
        *separator = b'.';
        slot.copy_from_slice(suffix.as_bytes());
        used += 1 + suffix.len();
    }
    // SAFETY: socket returns a fresh fd. checked excludes the negative error value.
    let fd = unsafe {
        OwnedFd::from_raw_fd(checked(socket(
            i32::from(AF_UNIX),
            1 | NONBLOCK | CLOEXEC,
            0,
        ))?)
    };
    nonblocking(&fd)?;
    // SAFETY: used was bounded by addr.path. bind copies only the initialized prefix.
    checked(unsafe {
        bind(
            fd.as_raw_fd(),
            (&raw const addr).cast::<core::ffi::c_void>(),
            (std::mem::offset_of!(Address, path) + used) as u32,
        )
    })?;
    // SAFETY: the owned fd is live and the backlog is a scalar.
    checked(unsafe { listen(fd.as_raw_fd(), 16) })?;
    Ok(fd.into())
}

pub fn accept(listener: &UnixListener) -> io::Result<(UnixStream, Cred)> {
    // SAFETY: null peer arguments are paired. Only own the fresh fd on success.
    let fd = unsafe {
        OwnedFd::from_raw_fd(checked(accept4(
            listener.as_raw_fd(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            NONBLOCK | CLOEXEC,
        ))?)
    };
    nonblocking(&fd)?;
    let cred = credentials(fd.as_raw_fd())?;
    Ok((fd.into(), cred))
}

fn credentials(fd: RawFd) -> io::Result<Cred> {
    let mut cred = Cred::default();
    let size = std::mem::size_of::<Cred>() as u32;
    let mut len = size;
    // SAFETY: SO_PEERCRED writes at most size_of::<Cred>() bytes. Length is checked below.
    checked(unsafe { getsockopt(fd, 1, 17, &mut cred, &mut len) })?;
    if len != size || cred.pid <= 0 {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    Ok(cred)
}

/// Nonblocking connection to a known, fixed abstract socket in this boot.
pub fn local_reader(name: &[u8]) -> io::Result<UnixStream> {
    if name.is_empty() || name.len() > 107 || name.contains(&0) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    // A full backlog must not hold up an on-demand USB export.
    // SAFETY: AF_UNIX with nonblocking stream and close-on-exec flags.
    let fd = unsafe { socket(1, 1 | 0o4000 | 0o2000000, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: this newly created nonnegative descriptor has no other owner.
    let stream = UnixStream::from(unsafe { OwnedFd::from_raw_fd(fd) });
    let mut addr = AF_UNIX.to_ne_bytes().to_vec();
    addr.push(0);
    addr.extend_from_slice(name);
    // SAFETY: addr holds an initialized AF_UNIX abstract address for the whole syscall.
    if unsafe { connect(fd, addr.as_ptr(), addr.len() as u32) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(stream)
}

pub(crate) fn root_peer(stream: &UnixStream) -> bool {
    credentials(stream.as_raw_fd()).is_ok_and(|c| c.uid == 0 && c.gid == 0)
}

pub fn wait(fds: &mut [PollFd], ms: i32) -> io::Result<()> {
    // SAFETY: the mutable slice contains exactly fds.len() Linux pollfd records.
    checked(unsafe { poll(fds.as_mut_ptr(), fds.len(), ms) }).map(|_| ())
}

const APP_PROCESS: &str = "/system/bin/app_process";
const MANAGER: &str = "/data/nemesis/apps/danpung/dp-manager";
// Gen5W 순정 부트 클래스 순서. init 환경을 물려받지 못한 NEMESIS 서비스에서도
// automotive.jar의 OEM AIDL 클래스를 같은 부트 로더로 해석해야 한다.
const STOCK_BOOTCLASSPATH: &str = concat!(
    "/system/framework/core.jar:/system/framework/conscrypt.jar:/system/framework/okhttp.jar:",
    "/system/framework/core-junit.jar:/system/framework/bouncycastle.jar:/system/framework/ext.jar:",
    "/system/framework/framework.jar:/system/framework/framework2.jar:/system/framework/telephony-common.jar:",
    "/system/framework/voip-common.jar:/system/framework/mms-common.jar:/system/framework/android.policy.jar:",
    "/system/framework/services.jar:/system/framework/apache-xml.jar:/system/framework/webviewchromium.jar:",
    "/system/framework/automotive.jar"
);

fn host_fixture() -> bool {
    let root = crate::path("/");
    root.is_absolute()
        && root != Path::new("/")
        && std::env::var_os("DANPUNG_CLIMATE_SOCKET_SUFFIX").is_some()
}

pub fn external_bridge_fixture() -> bool {
    // 외부 DCB1 리스너는 별도 네임스페이스와 가짜 루트를 가진 호스트 픽스처 전용이다.
    host_fixture() && !crate::path(APP_PROCESS).exists()
}

pub fn climate_switches_on() -> bool {
    // PhoneProjection publishes 1 only after a confirmed OEM shutdown state.
    // A missing observation must never be interpreted as a power transition.
    if crate::prop::get("sys.danpung.accstop").is_ok_and(|s| s == "1") {
        return false;
    }
    let control = crate::path("/data/nemesis/danpung-control");
    ["D.off", "D.off.safemode", "DCore.off", "DClimate.off"]
        .iter()
        .all(|name| {
            matches!(std::fs::symlink_metadata(control.join(name)),
            Err(e) if e.kind() == io::ErrorKind::NotFound)
        })
}

// TERM/KILL로 DCore가 사라져도 진행 중인 자식과 OEM 리스너를 남기지 않는다.
fn owned_child(cmd: &mut Command) -> io::Result<BinderChild> {
    crate::sys::child::guard_parent(cmd);
    cmd.spawn().map(BinderChild)
}

struct StatusRead {
    child: BinderChild,
    stdout: ChildStdout,
    data: Vec<u8>,
    eof: bool,
    deadline: Instant,
    canceled: bool,
}

fn wrapper_status(data: &[u8]) -> Option<bool> {
    let mut lines = std::str::from_utf8(data).ok()?.lines();
    let fields = lines.next()?.split_ascii_whitespace();
    for field in fields.clone() {
        let (value, required) = match field.split_once('=') {
            Some(("wrapper", value)) => (value, 1),
            Some(("safe", value)) => (value, 0),
            _ => continue,
        };
        if value.parse::<i32>().is_ok_and(|n| n != required) {
            return Some(false);
        }
    }
    // 정식 양성 헤더만 허가한다. 불완전한 출력은 직전 판정을 바꾸지 않는다.
    (fields.eq(["wrapper=1", "safe=0"]) && !lines.any(|line| line.starts_with("wrapper=")))
        .then_some(true)
}

impl StatusRead {
    fn start(now: Instant) -> io::Result<Self> {
        let exe = crate::path("/system/xbin/nemesis");
        if !crate::hooks::regular(&exe) {
            return Err(io::ErrorKind::NotFound.into());
        }
        let mut child = owned_child(
            Command::new(exe)
                .args(["livepatch", "status"])
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null()),
        )?;
        let stdout = child.0.stdout.take().ok_or_else(crate::hooks::invalid)?;
        crate::sys::process::nonblocking_pipe(&stdout)?;
        Ok(Self {
            child,
            stdout,
            data: Vec::new(),
            eof: false,
            deadline: now + Duration::from_secs(1),
            canceled: false,
        })
    }
    fn sample(&mut self, now: Instant) -> Poll<Option<bool>> {
        if !self.canceled && now < self.deadline {
            let mut chunk = [0; 4096];
            // 한 poll 회차에서 무한 스트림을 따라가지 않는다.
            for _ in 0..8 {
                match self.stdout.read(&mut chunk) {
                    Ok(0) => {
                        self.eof = true;
                        break;
                    }
                    Ok(n) if self.data.len() + n <= 131072 => {
                        self.data.extend_from_slice(&chunk[..n])
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                        ) =>
                    {
                        break
                    }
                    _ => {
                        self.canceled = true;
                        break;
                    }
                }
            }
        } else {
            self.canceled = true;
        }
        if self.canceled {
            let _ = self.child.0.kill();
        }
        let exit = match self.child.0.try_wait() {
            Ok(Some(exit)) => exit,
            Ok(None) => return Poll::Pending,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => return Poll::Pending,
            Err(_) => return Poll::Ready(None),
        };
        if self.canceled || !exit.success() {
            return Poll::Ready(None);
        }
        if !self.eof {
            return Poll::Pending;
        }
        Poll::Ready(wrapper_status(&self.data))
    }
}

pub struct WrapperMonitor {
    read: Option<StatusRead>,
    next: Instant,
    pub enabled: Option<bool>,
}
impl WrapperMonitor {
    pub fn cancel(&mut self) {
        if let Some(read) = &mut self.read {
            read.child.kill();
        }
    }
    pub fn new(now: Instant) -> Self {
        Self {
            read: None,
            next: now,
            enabled: None,
        }
    }
    pub fn step(&mut self, now: Instant) -> Instant {
        if now >= self.next {
            if self.read.is_none() {
                self.read = StatusRead::start(now).ok();
            }
            self.next = now + Duration::from_secs(2);
            if let Some(read) = &mut self.read {
                match read.sample(now) {
                    Poll::Ready(result) => {
                        self.enabled = result.or(self.enabled);
                        self.read.take();
                    }
                    Poll::Pending => self.next = now + Duration::from_millis(20),
                }
            }
        }
        self.next
    }
}

pub struct BinderChild(Child);
impl BinderChild {
    pub fn spawn() -> io::Result<(Self, UnixStream)> {
        Self::spawn_component("DClimateBinder.jar", "--nice-name=DClimateBinder",
            "kr.danpung.dclimate.DClimateBinderMain", &[])
    }
    pub(crate) fn spawn_tbt() -> io::Result<(Self, UnixStream)> {
        Self::spawn_component("DTbtBinder.jar", "--nice-name=DTbtBinder",
            "kr.danpung.dtbt.DTbtBinderMain", &[])
    }
    pub(crate) fn spawn_ev() -> io::Result<(Self, UnixStream)> {
        Self::spawn_component(crate::ctl::ev::JAR, "--nice-name=DEvBinder",
            "kr.danpung.dclimate.DEvBinderMain", &[])
    }
    pub(super) fn spawn_primary() -> io::Result<(Self, UnixStream)> {
        Self::spawn_component("DTbtBinder.jar", "--nice-name=DTbtPrimary",
            "kr.danpung.dtbt.DTbtBinderMain", &["primary"])
    }
    pub(crate) fn ev_available() -> bool {
        Self::classpath(crate::ctl::ev::JAR).is_ok()
    }

    fn classpath(jar_name: &str) -> io::Result<std::ffi::OsString> {
        let dir = crate::path(MANAGER);
        let owner = if host_fixture() {
            crate::sys::process::uid()
        } else {
            0
        };
        let trusted = |m: &std::fs::Metadata| m.uid() == owner && m.mode() & 0o022 == 0;
        let parent = std::fs::symlink_metadata(&dir)?;
        if !crate::hooks::checked_dir(&dir)
            || !parent.is_dir()
            || !trusted(&parent)
        {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
        let checked = |name: &str| -> io::Result<_> {
            let jar = dir.join(name);
            let file = std::fs::symlink_metadata(&jar)?;
            if !file.is_file() || !trusted(&file)
                || (jar_name == crate::ctl::ev::JAR && (file.nlink() != 1 || file.len() == 0))
            {
                return Err(io::ErrorKind::PermissionDenied.into());
            }
            Ok(jar)
        };
        let jar = checked(jar_name)?;
        if jar_name == crate::ctl::ev::JAR {
            let common = checked("DClimateBinder.jar")?;
            return std::env::join_paths([jar, common]).map_err(|_| io::ErrorKind::InvalidData.into());
        }
        Ok(jar.into_os_string())
    }
    fn spawn_component(jar_name: &str, nice: &str, class: &str, args: &[&str]) -> io::Result<(Self, UnixStream)> {
        let dir = crate::path(MANAGER);
        let jar = Self::classpath(jar_name)?;
        // Linux의 UnixStream::pair는 SOCK_CLOEXEC로 생성한다. 자식의 0/1만 exec를 통과하고
        // 부모 쪽만 비차단이다. Java FileInputStream/FileOutputStream은 블로킹 FD를 사용한다.
        let (parent, child) = UnixStream::pair()?;
        parent.set_nonblocking(true)?;
        let mut cmd = Command::new(crate::path(APP_PROCESS));
        if std::env::var_os("BOOTCLASSPATH").is_none_or(|value| value.is_empty()) {
            cmd.env("BOOTCLASSPATH", STOCK_BOOTCLASSPATH);
        }
        cmd.env("CLASSPATH", jar)
            .arg(dir)
            .args([nice, class])
            .args(args)
            .stdin(OwnedFd::from(child.try_clone()?))
            .stdout(OwnedFd::from(child));
        Ok((owned_child(&mut cmd)?, parent))
    }
    pub fn exited(&mut self) -> bool {
        self.0.try_wait().is_ok_and(|s| s.is_some())
    }
    /// 끝났으면 (종료 코드, 신호)다. 신호로 끝나면 코드는 -1이고 스스로 끝나면 신호는 0이다.
    pub fn status(&mut self) -> Option<(i32, i32)> {
        let end = self.0.try_wait().ok()??;
        Some((end.code().unwrap_or(-1), end.signal().unwrap_or(0)))
    }
    pub fn terminate(&mut self) {
        // SAFETY: the Binder child is still owned and has not been reaped.
        unsafe { kill(self.0.id() as i32, 15) };
    }
    pub fn kill(&mut self) {
        let _ = self.0.kill();
    }
}
impl Drop for BinderChild {
    fn drop(&mut self) {
        if self.exited() {
            return;
        }
        self.terminate();
        let deadline = Instant::now() + Duration::from_millis(75);
        while Instant::now() < deadline {
            if self.exited() {
                return;
            }
            std::thread::sleep(Duration::from_millis(2));
        }
        self.kill();
        let _ = self.0.wait();
    }
}

// poll 진입 직전 신호도 파이프에 남는다. 핸들러는 비차단 write 한 번만 한다.
static SIGNAL_FDS: OnceLock<[OwnedFd; 2]> = OnceLock::new();
static SIGNAL_WRITER: AtomicI32 = AtomicI32::new(-1);
extern "C" fn terminate(_: i32) {
    crate::sys::process::preserve_errno(|| {
        // SAFETY: SIGNAL_FDS owns the nonblocking pipe for the process lifetime.
        // The source is valid for this one-byte write.
        unsafe { write(SIGNAL_WRITER.load(Ordering::Relaxed), [1u8].as_ptr(), 1) };
    });
}
pub(crate) fn install_signals() -> bool {
    let mut pair = [-1; 2];
    // SAFETY: pipe2 can write exactly two descriptors into pair.
    if unsafe { pipe2(pair.as_mut_ptr(), CLOEXEC | NONBLOCK) } < 0 {
        return false;
    }
    // SAFETY: the successful pipe2 returned two fresh, distinct descriptors.
    let owned = pair.map(|fd| unsafe { OwnedFd::from_raw_fd(fd) });
    if SIGNAL_FDS.set(owned).is_err() {
        return false;
    }
    SIGNAL_WRITER.store(pair[1], Ordering::Relaxed);
    // SAFETY: the handler performs a nonblocking write with errno preservation.
    [2, 15]
        .into_iter()
        .all(|sig| unsafe { signal(sig, terminate) } != usize::MAX)
}
pub fn signal_fd() -> io::Result<RawFd> {
    SIGNAL_FDS
        .get()
        .map(|p| p[0].as_raw_fd())
        .ok_or_else(|| io::Error::other("signal pipe"))
}

#[cfg(test)]
mod tests {
    use super::wrapper_status;

    #[test]
    fn wrapper_verdict_requires_a_positive_header_or_an_explicit_negative_field() {
        for (data, expected) in [
            ("wrapper=1 safe=0\n/system/app/A.odex mounted\n", Some(true)),
            ("wrapper=0", Some(false)),
            ("safe=1", Some(false)),
            ("extra=0 safe=2 wrapper=1", Some(false)),
            ("wrapper=? safe=1", Some(false)),
            ("safe=0", None),
            ("wrapper=1", None),
            ("wrapper=1 safe=?", None),
            ("wrapper=1 safe=0\nwrapper=0 safe=1", None),
            ("", None),
        ] {
            assert_eq!(wrapper_status(data.as_bytes()), expected, "{data:?}");
        }
    }
}
