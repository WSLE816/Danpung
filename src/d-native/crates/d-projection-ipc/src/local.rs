// SPDX-License-Identifier: GPL-3.0-or-later
//! Linux / API 19 abstract sockets. Absolute monotonic deadlines cover the entire
//! exchange. A socket must authenticate its peer before any application write.
use core::{
    ffi::{c_char, c_int, c_long, c_void, CStr},
    mem::{offset_of, size_of_val},
};
use d_climate_wire::Protocol;

const AF_UNIX: c_int = 1;
const SOCK_STREAM: c_int = 1;
const SOCK_NONBLOCK: c_int = 0o4000;
const SOCK_CLOEXEC: c_int = 0o2000000;
const POLLIN: i16 = 1;
const POLLOUT: i16 = 4;
const EINTR: i32 = 4;
const EAGAIN: i32 = 11;
const ECONNREFUSED: i32 = 111;
const EALREADY: i32 = 114;
const EISCONN: i32 = 106;
const MSG_NOSIGNAL: c_int = 0x4000;
const MSG_DONTWAIT: c_int = 0x40;
const EINPROGRESS: i32 = 115;
const IO_ERROR: i32 = -1;

#[repr(C)]
struct UnixAddr {
    family: u16,
    path: [u8; 108],
}
#[repr(C)]
struct PollFd {
    fd: c_int,
    events: i16,
    revents: i16,
}
#[repr(C)]
struct Timespec {
    sec: c_long,
    nsec: c_long,
}
#[repr(C)]
#[derive(Default)]
struct Peer {
    pid: i32,
    uid: u32,
    gid: u32,
}

extern "C" {
    fn socket(family: c_int, typ: c_int, proto: c_int) -> c_int;
    fn connect(fd: c_int, addr: *const UnixAddr, len: u32) -> c_int;
    fn getsockopt(fd: c_int, level: c_int, opt: c_int, out: *mut c_void, len: *mut u32) -> c_int;
    fn poll(fds: *mut PollFd, count: usize, timeout_ms: c_int) -> c_int;
    fn clock_gettime(clock: c_int, time: *mut Timespec) -> c_int;
    fn send(fd: c_int, data: *const u8, len: usize, flags: c_int) -> isize;
    fn recv(fd: c_int, data: *mut u8, len: usize, flags: c_int) -> isize;
    fn close(fd: c_int) -> c_int;
    fn access(path: *const c_char, mode: c_int) -> c_int;
    #[link_name = "open"]
    fn file_open(path: *const c_char, flags: c_int, ...) -> c_int;
    fn read(fd: c_int, out: *mut u8, len: usize) -> isize;
    #[cfg_attr(target_os = "android", link_name = "__errno")]
    #[cfg_attr(target_os = "linux", link_name = "__errno_location")]
    fn errno_address() -> *mut c_int;
}

fn errno() -> i32 {
    // SAFETY: both supported C libraries return a pointer to this thread's errno.
    unsafe { *errno_address() }
}

/// These flags are owned by DCore. A positive marker can be private (0600).
/// The receiver only tests its presence. DCore validates the build token and ACC.
pub fn present(path: &CStr) -> bool {
    // SAFETY: access borrows the live terminated path.
    unsafe { access(path.as_ptr(), 0) == 0 }
}

const ENOENT: i32 = 2;
pub(crate) fn absent(path: &CStr) -> bool {
    // A permission or IO error must never clear an off switch.
    // SAFETY: same CStr contract, and errno is read before another syscall.
    unsafe { access(path.as_ptr(), 0) != 0 && errno() == ENOENT }
}

/// # Safety
/// A non-negative fd must be owned by the caller and never used after this call.
pub unsafe fn close_fd(fd: i32) {
    if fd >= 0 {
        // SAFETY: the caller transfers ownership. Do not retry close after EINTR.
        unsafe {
            close(fd);
        }
    }
}

pub struct Fd(i32);
impl Drop for Fd {
    fn drop(&mut self) {
        // SAFETY: Fd owns the descriptor and Drop consumes that ownership.
        unsafe { close_fd(self.0) };
    }
}

impl Fd {
    /// # Safety
    /// The caller transfers sole ownership of a live descriptor.
    pub unsafe fn from_raw(raw: i32) -> Self {
        Self(raw)
    }
    pub fn raw(&self) -> i32 {
        self.0
    }
    pub fn into_raw(self) -> i32 {
        core::mem::ManuallyDrop::new(self).0
    }
}

pub fn now_ms() -> Option<i64> {
    let mut t = Timespec { sec: 0, nsec: 0 };
    // SAFETY: CLOCK_MONOTONIC writes a native timespec into initialized storage.
    if unsafe { clock_gettime(1, &mut t) } != 0 {
        return None;
    }
    millis(t.sec, t.nsec)
}

// KitKat ARM의 c_long은 32비트, Linux x86-64는 64비트다. 곱셈 전에 폭을 맞춘다.
fn millis(sec: impl Into<i64>, nsec: impl Into<i64>) -> Option<i64> {
    let (sec, nsec) = (sec.into(), nsec.into());
    if sec < 0 || !(0..1_000_000_000).contains(&nsec) {
        return None;
    }
    Some(sec.saturating_mul(1000).saturating_add(nsec / 1_000_000))
}
#[derive(Clone, Copy)]
pub struct Deadline(pub i64);
impl Deadline {
    pub fn after(ms: i32) -> Option<Self> {
        if !(1..=600).contains(&ms) {
            return None;
        }
        Some(Self(now_ms()?.saturating_add(i64::from(ms))))
    }
    pub fn remaining(self) -> Option<i32> {
        self.left().ok().filter(|&left| left > 0)
    }
    fn left(self) -> Result<i32, i32> {
        Ok(self
            .0
            .saturating_sub(now_ms().ok_or(IO_ERROR)?)
            .clamp(0, i64::from(i32::MAX)) as i32)
    }
    fn ready(self, fd: i32, events: i16) -> Result<bool, i32> {
        let mut p = PollFd {
            fd,
            events,
            revents: 0,
        };
        loop {
            let left = self.left()?;
            if left == 0 {
                return Ok(false);
            }
            // SAFETY: one repr(C) pollfd is writable until poll returns.
            let n = unsafe { poll(&mut p, 1, left) };
            if n < 0 && errno() == EINTR {
                continue;
            }
            if n == 0 || self.left()? == 0 {
                return Ok(false);
            }
            if n != 1 || p.revents & events == 0 {
                return Err(IO_ERROR);
            }
            return Ok(true);
        }
    }
}

// SO_ERROR and SO_PEERCRED return respectively one and three native words.
// Kernel writes must never target arbitrary Default types with invalid bit patterns.
fn option<const N: usize>(fd: i32, name: i32) -> Result<[u32; N], i32> {
    const {
        assert!(N == 1 || N == 3);
    }
    let mut result = [0u32; N];
    let mut len = size_of_val(&result) as u32;
    // SAFETY: the length covers the word buffer and is validated again on return.
    if unsafe { getsockopt(fd, 1, name, (&raw mut result).cast(), &mut len) } != 0
        || len as usize != size_of_val(&result)
    {
        return Err(IO_ERROR);
    }
    Ok(result)
}
fn trusted(c: Peer) -> bool {
    c.pid > 0 && c.uid == 0 && c.gid == 0
}

impl UnixAddr {
    fn blank() -> Self {
        Self {
            family: AF_UNIX as u16,
            path: [0; 108],
        }
    }
    fn abstract_name(name: &[u8]) -> Option<(Self, usize)> {
        if name.is_empty() || name.contains(&0) {
            return None;
        }
        let mut addr = Self::blank();
        let used = name.len().checked_add(1)?;
        for (slot, byte) in addr.path.get_mut(1..used)?.iter_mut().zip(name) {
            *slot = *byte;
        }
        Some((addr, used))
    }

    // No deadline means one non-blocking attempt (passive observation only).
    fn dial(&self, used: usize, until: Option<Deadline>) -> Result<Fd, i32> {
        if !(2..=self.path.len()).contains(&used) || self.path[0] != 0 {
            return Err(IO_ERROR);
        }
        let len = offset_of!(UnixAddr, path).checked_add(used).ok_or(IO_ERROR)? as u32;
        // SAFETY: scalar socket constants. A successful descriptor is owned exactly once below.
        let raw = unsafe { socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0) };
        if raw < 0 {
            return Err(errno());
        }
        let fd = Fd(raw);
        loop {
            if let Some(deadline) = until {
                deadline.remaining().ok_or(IO_ERROR)?;
            }
            // SAFETY: the abstract prefix lies within the initialized sockaddr_un above.
            if unsafe { connect(raw, self, len) } == 0 {
                break;
            }
            let error = errno();
            let Some(deadline) = until else {
                return Err(error);
            };
            match error {
                EISCONN => break,
                EINTR => continue,
                // A full AF_UNIX backlog is not an asynchronous connection.
                // POLLOUT alone could claim success or spin on a disconnected fd.
                EAGAIN => {
                    let delay = deadline.remaining().ok_or(IO_ERROR)?.min(5);
                    // SAFETY: nfds=0 permits a null pointer for this bounded backoff.
                    if unsafe { poll(core::ptr::null_mut(), 0, delay) } < 0 && errno() != EINTR {
                        return Err(IO_ERROR);
                    }
                }
                EINPROGRESS | EALREADY => {
                    if !deadline.ready(raw, POLLOUT)? {
                        return Err(IO_ERROR);
                    }
                    match option(raw, 4)? {
                        [0] => break,
                        [code] => return Err(code as i32),
                    }
                }
                code => return Err(code),
            }
        }
        let [pid, uid, gid] = option(raw, 17)?;
        if !trusted(Peer {
            pid: pid as i32,
            uid,
            gid,
        }) {
            return Err(IO_ERROR);
        }
        if let Some(deadline) = until {
            deadline.remaining().ok_or(IO_ERROR)?;
        }
        Ok(fd)
    }
}

fn boot_id(out: &mut [u8; 64]) -> Option<&str> {
    // SAFETY: static terminated path, no O_CREAT and no mode argument.
    let raw = unsafe {
        file_open(
            c"/proc/sys/kernel/random/boot_id".as_ptr(),
            SOCK_CLOEXEC | SOCK_NONBLOCK,
        )
    };
    if raw < 0 {
        return None;
    }
    let fd = Fd(raw);
    // SAFETY: out has exactly out.len() bytes writable during the syscall.
    let n = unsafe { read(fd.0, out.as_mut_ptr(), out.len()) };
    let bytes = out.get(..usize::try_from(n).ok()?)?;
    let text = core::str::from_utf8(bytes.strip_suffix(b"\n").unwrap_or(bytes)).ok()?;
    (text.len() == 36).then_some(text)
}

fn dial_climate(proto: Protocol, id: Option<&str>, until: Deadline) -> Result<Fd, i32> {
    let mut addr = UnixAddr::blank();
    let len = proto.address(id, &mut addr.path).map_err(|_| IO_ERROR)?;
    addr.dial(len, Some(until))
}

fn connect_server_with<F>(marker_exists: bool, until: Deadline, mut dial: F) -> Option<Fd>
where
    F: FnMut(Option<&str>, Deadline) -> Result<Fd, i32>,
{
    let mut boot = [0; 64];
    if marker_exists {
        if let Some(id) = boot_id(&mut boot) {
            if let Ok(fd) = dial(Some(id), until) {
                return Some(fd);
            }
        }
        return dial(None, until).ok();
    }
    match dial(None, until) {
        Err(ECONNREFUSED) => dial(Some(boot_id(&mut boot)?), until).ok(),
        result => result.ok(),
    }
}

pub fn connect_climate(proto: Protocol, until: Deadline) -> Option<Fd> {
    connect_server_with(
        present(c"/data/nemesis/danpung-control/d_climate.addr"),
        until,
        |id, deadline| dial_climate(proto, id, deadline),
    )
}

impl Fd {
    pub fn connect(name: &[u8], until: Deadline) -> Option<Self> {
        let (addr, used) = UnixAddr::abstract_name(name)?;
        addr.dial(used, Some(until)).ok()
    }

    /// Best effort telemetry on a dedicated connection. No retry or waiting on a
    /// receiver callback. A short packet is discarded by the listener.
    pub fn observe<const N: usize>(name: &[u8], encode: impl FnOnce() -> [u8; N]) {
        let Some((addr, used)) = UnixAddr::abstract_name(name) else {
            return;
        };
        let Ok(fd) = addr.dial(used, None) else {
            return;
        };
        let packet = encode();
        // SAFETY: the packet is initialized and borrowed only during the nonblocking send.
        unsafe {
            send(
                fd.0,
                packet.as_ptr(),
                packet.len(),
                MSG_NOSIGNAL | MSG_DONTWAIT,
            )
        };
    }

    pub fn read_exact(&self, dst: &mut [u8], until: Deadline) -> Option<()> {
        (fill(self.0, dst, until) == Ok(true)).then_some(())
    }
    pub fn write_all(&self, src: &[u8], until: Deadline) -> Option<()> {
        write_all(self.0, src, until)
    }
}

/// A partial frame can never be resumed after a timeout. Ok(false) means
/// that the operation expired before the first byte. EOF is always an error.
pub fn fill(fd: i32, mut rest: &mut [u8], limit: Deadline) -> Result<bool, i32> {
    let mut idle = true;
    while !rest.is_empty() {
        if fd < 0 {
            return Err(IO_ERROR);
        }
        if limit.left()? == 0 {
            return if idle { Ok(false) } else { Err(IO_ERROR) };
        }
        // SAFETY: the mutable remainder is writable for the entire requested length.
        let n = unsafe { recv(fd, rest.as_mut_ptr(), rest.len(), MSG_DONTWAIT) };
        if n > 0 {
            rest = rest.get_mut(n as usize..).ok_or(IO_ERROR)?;
            idle = false;
        } else if n == 0 {
            return Err(IO_ERROR);
        } else {
            match errno() {
                EINTR => continue,
                EAGAIN => {
                    if !limit.ready(fd, POLLIN)? {
                        return if idle { Ok(false) } else { Err(IO_ERROR) };
                    }
                }
                _ => return Err(IO_ERROR),
            }
        }
    }
    Ok(true)
}

pub fn write_all(fd: i32, mut rest: &[u8], limit: Deadline) -> Option<()> {
    while !rest.is_empty() {
        if fd < 0 {
            return None;
        }
        limit.remaining()?;
        // SAFETY: the slice is valid for rest.len() bytes for this synchronous call.
        let n = unsafe { send(fd, rest.as_ptr(), rest.len(), MSG_NOSIGNAL | MSG_DONTWAIT) };
        if n > 0 {
            rest = rest.get(n as usize..)?;
        } else if n == 0 {
            return None;
        } else {
            match errno() {
                EINTR => continue,
                EAGAIN => {
                    if limit.ready(fd, POLLOUT) != Ok(true) {
                        return None;
                    }
                }
                _ => return None,
            }
        }
    }
    Some(())
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;
    use std::{
        io,
        os::fd::{AsRawFd, IntoRawFd},
        os::linux::net::SocketAddrExt,
        os::unix::net::{SocketAddr, UnixListener, UnixStream},
    };

    fn clock() -> io::Result<i64> {
        now_ms().ok_or_else(|| io::Error::other("CLOCK_MONOTONIC unavailable"))
    }

    fn deadline(ms: i64) -> io::Result<Deadline> {
        Ok(Deadline(clock()?.saturating_add(ms)))
    }

    fn climate_address(suffix: &str) -> io::Result<SocketAddr> {
        let mut path = [0; 108];
        let n = Protocol::Dcl1
            .address(Some(suffix), &mut path)
            .map_err(|e| io::Error::other(std::format!("DCL1 address: {e:?}")))?;
        assert_eq!(path[0], 0);
        let name = path
            .get(1..n)
            .ok_or_else(|| io::Error::other("invalid DCL1 length"))?;
        SocketAddr::from_abstract_name(name)
    }

    #[test]
    fn timestamps_use_wide_arithmetic_for_both_long_widths() {
        assert_eq!(millis(1i32, 999_999), Some(1000));
        assert_eq!(millis(i32::MAX, 999_999_999), Some(2_147_483_647_999));
        assert_eq!(millis(i64::MAX, 999_999_999), Some(i64::MAX));
        assert_eq!(millis(-1, 0), None);
        assert_eq!(millis(0, -1), None);
        assert_eq!(millis(0, 1_000_000_000), None);
    }

    #[test]
    fn timeouts_and_abstract_namespace_bounds() -> io::Result<()> {
        for ms in [-1, 0, 601] {
            assert!(Deadline::after(ms).is_none());
        }
        for ms in [1, 600] {
            assert!(Deadline::after(ms).is_some());
        }
        for name in [b"".as_slice(), b"one\0two", &[1; 108]] {
            assert!(UnixAddr::abstract_name(name).is_none());
        }
        let (addr, used) = UnixAddr::abstract_name(&[1; 107])
            .ok_or_else(|| io::Error::other("107-byte abstract name rejected"))?;
        assert_eq!(addr.path[0], 0);
        assert_eq!(used, 108);
        for invalid in [0, 1, 109, usize::MAX] {
            assert!(matches!(addr.dial(invalid, None), Err(IO_ERROR)));
        }
        assert!(!trusted(Peer {
            pid: 0,
            uid: 0,
            gid: 0
        }));
        Ok(())
    }

    #[test]
    fn no_bytes_sent_after_deadline_even_on_writable_fd() -> io::Result<()> {
        use std::io::{ErrorKind, Read};
        let (client, mut server) = UnixStream::pair()?;
        server.set_nonblocking(true)?;
        assert_eq!(write_all(client.as_raw_fd(), b"x", deadline(-1)?), None);
        assert!(matches!(server.read(&mut [0; 1]), Err(e) if e.kind() == ErrorKind::WouldBlock));
        Ok(())
    }

    #[test]
    fn abstract_socket_uses_kernel_credentials_and_creation_flags() -> io::Result<()> {
        let suffix = std::format!("test-{}", std::process::id());
        let addr = climate_address(&suffix)?;
        let _listener = UnixListener::bind_addr(&addr)?;
        extern "C" {
            fn geteuid() -> u32;
            fn getegid() -> u32;
            fn fcntl(fd: i32, cmd: i32, ...) -> i32;
        }
        let result = dial_climate(Protocol::Dcl1, Some(&suffix), deadline(350)?);
        // SAFETY: these calls take no arguments and return the process credentials.
        if unsafe { geteuid() == 0 && getegid() == 0 } {
            let fd = result.map_err(io::Error::from_raw_os_error)?;
            // SAFETY: F_GETFL and F_GETFD query the live fd without a third argument.
            let (status, descriptor) = unsafe { (fcntl(fd.0, 3), fcntl(fd.0, 1)) };
            assert!(status >= 0 && descriptor >= 0);
            assert_ne!(status & SOCK_NONBLOCK, 0);
            assert_ne!(descriptor & 1, 0);
        } else {
            assert!(result.is_err());
        }
        for (uid, gid, allowed) in [(0, 0, true), (1000, 0, false), (0, 1000, false)] {
            assert_eq!(trusted(Peer { pid: 1, uid, gid }), allowed);
        }
        Ok(())
    }

    #[test]
    fn full_listen_queue_retries_only_until_connect_deadline() -> io::Result<()> {
        extern "C" {
            fn listen(fd: i32, backlog: i32) -> i32;
        }
        let suffix = std::format!("congested-{}", std::process::id());
        let addr = climate_address(&suffix)?;
        let listener = UnixListener::bind_addr(&addr)?;
        // SAFETY: the listener owns this fd throughout the backlog update.
        assert_eq!(unsafe { listen(listener.as_raw_fd(), 0) }, 0);
        let _queued = UnixStream::connect_addr(&addr)?;
        let until = deadline(35)?;
        assert!(dial_climate(Protocol::Dcl1, Some(&suffix), until).is_err());
        assert!(clock()? >= until.0);
        Ok(())
    }

    #[test]
    fn marker_falls_back_to_primary_address_when_boot_id_dial_fails() -> io::Result<()> {
        let mut attempts = std::vec::Vec::new();
        let (client, _daemon) = UnixStream::pair()?;
        let raw = client.into_raw_fd();
        let mut primary_fd = Some(Fd(raw));

        let connected = connect_server_with(true, deadline(350)?, |id, _| {
            attempts.push(id.is_some());
            if id.is_some() {
                Err(ECONNREFUSED)
            } else {
                primary_fd.take().ok_or(ECONNREFUSED)
            }
        });
        let fd = connected.ok_or_else(|| io::Error::other("primary address not reached"))?;
        assert_eq!(fd.0, raw);
        assert_eq!(attempts, std::vec![true, false]);
        Ok(())
    }
}
