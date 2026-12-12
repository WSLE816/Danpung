// SPDX-License-Identifier: GPL-3.0-or-later
//! 각 Java 워커만 자신의 연결을 소유한다. 마감은 프레임의 첫 바이트부터 끝까지 공유한다.
use core::{
    ffi::{c_char, c_int, c_long, c_void},
    mem::{size_of, size_of_val},
};
use d_climate_wire::{Protocol, HEADER_BYTES};

const AF_UNIX: c_int = 1;
const SOCK_STREAM: c_int = 1;
const SOCK_NONBLOCK: c_int = 0o4000;
const SOCK_CLOEXEC: c_int = 0o2000000;
const POLLIN: i16 = 1;
const POLLOUT: i16 = 4;
const EINTR: i32 = 4;
const EAGAIN: i32 = 11;
const ECONNREFUSED: i32 = 111;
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
    unsafe { *errno_address() }
}
pub(super) fn close_fd(fd: i32) {
    if fd >= 0 {
        unsafe {
            close(fd);
        }
    }
}
struct Owned(i32);
impl Drop for Owned {
    fn drop(&mut self) {
        close_fd(self.0);
    }
}

fn now_ms() -> Result<i64, i32> {
    let mut t = Timespec { sec: 0, nsec: 0 };
    if unsafe { clock_gettime(1, &mut t) } != 0
        || t.sec < 0
        || !(0..1_000_000_000).contains(&t.nsec)
    {
        return Err(IO_ERROR);
    }
    Ok((t.sec as i64)
        .saturating_mul(1000)
        .saturating_add((t.nsec / 1_000_000) as i64))
}
#[derive(Clone, Copy)]
struct Deadline(i64);
impl Deadline {
    fn after(ms: i32) -> Result<Self, i32> {
        if !(1..=600).contains(&ms) {
            return Err(IO_ERROR);
        }
        Ok(Self(now_ms()?.saturating_add(i64::from(ms))))
    }
    fn remaining(self) -> Result<i32, i32> {
        Ok(self
            .0
            .saturating_sub(now_ms()?)
            .clamp(0, i64::from(i32::MAX)) as i32)
    }
    fn ready(self, fd: i32, events: i16) -> Result<bool, i32> {
        let mut p = PollFd {
            fd,
            events,
            revents: 0,
        };
        loop {
            let left = self.remaining()?;
            if left == 0 {
                return Ok(false);
            }
            let n = unsafe { poll(&mut p, 1, left) };
            if n < 0 && errno() == EINTR {
                continue;
            }
            if n == 0 || self.remaining()? == 0 {
                return Ok(false);
            }
            if n != 1 || p.revents & events == 0 {
                return Err(IO_ERROR);
            }
            return Ok(true);
        }
    }
}

fn option<T: Default>(fd: i32, name: i32) -> Result<T, i32> {
    let mut result = T::default();
    let mut len = size_of_val(&result) as u32;
    if unsafe { getsockopt(fd, 1, name, (&raw mut result).cast(), &mut len) } != 0
        || len as usize != size_of_val(&result)
    {
        return Err(IO_ERROR);
    }
    Ok(result)
}
fn root_server(fd: i32) -> bool {
    matches!(
        option::<Peer>(fd, 17),
        Ok(Peer {
            pid: 1..,
            uid: 0,
            gid: 0
        })
    )
}

fn connect_at(proto: Protocol, id: Option<&str>, limit: Deadline) -> Result<i32, i32> {
    let mut addr = UnixAddr {
        family: AF_UNIX as u16,
        path: [0; 108],
    };
    let path_len = proto.address(id, &mut addr.path).map_err(|_| IO_ERROR)?;
    let len = path_len.saturating_add(size_of::<u16>()) as u32;
    let fd = unsafe { socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0) };
    if fd < 0 {
        return Err(errno());
    }
    let socket = Owned(fd);
    loop {
        if limit.remaining()? == 0 {
            return Err(IO_ERROR);
        }
        if unsafe { connect(fd, &addr, len) } == 0 {
            break;
        }
        match errno() {
            // Linux AF_UNIX는 listen 큐 포화 시 미연결 EAGAIN을 반환한다.
            // 이 fd의 POLLOUT만 기다리면 바쁜 루프 또는 미연결 성공이 된다.
            EAGAIN => {
                let delay = limit.remaining()?.min(5);
                let rc = unsafe { poll(core::ptr::null_mut(), 0, delay) };
                if rc < 0 && errno() != EINTR {
                    return Err(IO_ERROR);
                }
            }
            EINPROGRESS | EINTR => {
                if !limit.ready(fd, POLLOUT)? {
                    return Err(IO_ERROR);
                }
                match option::<i32>(fd, 4)? {
                    0 => break,
                    e => return Err(e),
                }
            }
            e => return Err(e),
        }
    }
    if !root_server(fd) || limit.remaining()? == 0 {
        return Err(IO_ERROR);
    }
    core::mem::forget(socket);
    Ok(fd)
}

fn fallback(proto: Protocol, limit: Deadline) -> Result<i32, i32> {
    let fd = unsafe {
        file_open(
            c"/proc/sys/kernel/random/boot_id".as_ptr(),
            SOCK_CLOEXEC | SOCK_NONBLOCK,
        )
    };
    if fd < 0 {
        return Err(IO_ERROR);
    }
    let _file = Owned(fd);
    let mut buf = [0; 64];
    let n = unsafe { read(fd, buf.as_mut_ptr(), buf.len()) };
    if n <= 0 || n as usize >= buf.len() {
        return Err(IO_ERROR);
    }
    let raw = buf.get(..n as usize).ok_or(IO_ERROR)?;
    let id = core::str::from_utf8(raw.strip_suffix(b"\n").unwrap_or(raw)).map_err(|_| IO_ERROR)?;
    connect_at(proto, Some(id), limit)
}

pub(super) fn open(proto: Protocol) -> i32 {
    let Ok(limit) = Deadline::after(350) else {
        return IO_ERROR;
    };
    if unsafe { access(c"/data/nemesis/danpung-control/d_climate.addr".as_ptr(), 0) } == 0 {
        if let Ok(fd) = fallback(proto, limit) {
            return fd;
        }
        return connect_at(proto, None, limit).unwrap_or(IO_ERROR);
    }
    match connect_at(proto, None, limit) {
        Err(ECONNREFUSED) => fallback(proto, limit).unwrap_or(IO_ERROR),
        result => result.unwrap_or(IO_ERROR),
    }
}

pub(super) fn send_frame(fd: i32, frame: &[u8], ms: i32) -> i32 {
    let Ok(limit) = Deadline::after(ms) else {
        return IO_ERROR;
    };
    let mut rest = frame;
    while !rest.is_empty() {
        if fd < 0 || limit.ready(fd, POLLOUT) != Ok(true) {
            return IO_ERROR;
        }
        let n = unsafe {
            send(
                fd,
                rest.as_ptr(),
                rest.len(),
                0x4000, /* MSG_NOSIGNAL */
            )
        };
        if n < 0 && matches!(errno(), EINTR | EAGAIN) {
            continue;
        }
        if n <= 0 {
            return IO_ERROR;
        }
        let Some(next) = rest.get(n as usize..) else {
            return IO_ERROR;
        };
        rest = next;
    }
    frame.len() as i32
}

fn fill(fd: i32, mut rest: &mut [u8], limit: Deadline, mut idle: bool) -> Result<bool, i32> {
    while !rest.is_empty() {
        if !limit.ready(fd, POLLIN)? {
            return if idle { Ok(false) } else { Err(IO_ERROR) };
        }
        let n = unsafe { recv(fd, rest.as_mut_ptr(), rest.len(), 0) };
        if n < 0 && matches!(errno(), EINTR | EAGAIN) {
            continue;
        }
        if n <= 0 {
            return Err(IO_ERROR);
        }
        rest = rest.get_mut(n as usize..).ok_or(IO_ERROR)?;
        idle = false;
    }
    Ok(true)
}

pub(super) fn recv_frame(proto: Protocol, fd: i32, dst: &mut [u8], ms: i32) -> i32 {
    if fd < 0 {
        return IO_ERROR;
    }
    let Ok(limit) = Deadline::after(ms) else {
        return IO_ERROR;
    };
    let Some((head, rest)) = dst.split_at_mut_checked(HEADER_BYTES) else {
        return IO_ERROR;
    };
    match fill(fd, head, limit, true) {
        Ok(false) => return 0,
        Err(_) => return IO_ERROR,
        Ok(true) => (),
    }
    let Ok(header) = proto.decode_header(head) else {
        return IO_ERROR;
    };
    let Some(body) = rest.get_mut(..usize::from(header.len)) else {
        return IO_ERROR;
    };
    if fill(fd, body, limit, false) != Ok(true) {
        return IO_ERROR;
    }
    HEADER_BYTES.saturating_add(body.len()) as i32
}
