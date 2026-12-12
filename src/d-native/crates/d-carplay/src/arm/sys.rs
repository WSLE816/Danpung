// SPDX-License-Identifier: GPL-3.0-or-later
//! KitKat Bionic 호출. kitkat19_symbols.json 허용 집합만 쓴다.
use core::ffi::{c_char, c_int, c_long, c_void};

#[repr(C)]
pub struct Timespec {
    pub sec: c_long,
    pub nsec: c_long,
}

extern "C" {
    pub fn getpid() -> c_int;
    pub fn open(path: *const c_char, flags: c_int, ...) -> c_int;
    pub fn read(fd: c_int, data: *mut u8, len: usize) -> isize;
    pub fn write(fd: c_int, data: *const u8, len: usize) -> isize;
    pub fn close(fd: c_int) -> c_int;
    pub fn unlink(path: *const c_char) -> c_int;
    pub fn rename(from: *const c_char, to: *const c_char) -> c_int;
    pub fn flock(fd: c_int, operation: c_int) -> c_int;
    pub fn fchmod(fd: c_int, mode: u32) -> c_int;
    pub fn clock_gettime(clock: c_int, time: *mut Timespec) -> c_int;
    pub fn nanosleep(req: *const Timespec, rem: *mut Timespec) -> c_int;
    pub fn pthread_create(
        thread: *mut c_long,
        attr: *const c_void,
        start: extern "C" fn(*mut c_void) -> *mut c_void,
        arg: *mut c_void,
    ) -> c_int;
    pub fn pthread_detach(thread: c_long) -> c_int;
    pub fn pthread_cond_signal(cond: *mut c_void) -> c_int;
    pub fn pthread_cond_wait(cond: *mut c_void, mutex: *mut c_void) -> c_int;
    pub fn memcpy(dst: *mut c_void, src: *const c_void, len: usize) -> *mut c_void;
    pub fn free(ptr: *mut c_void);
}

pub const O_RDONLY: c_int = 0;
pub const O_WRONLY: c_int = 1;
pub const O_CREAT: c_int = 0o100;
pub const O_EXCL: c_int = 0o200;
pub const O_NONBLOCK: c_int = 0o4000;
pub const O_NOFOLLOW: c_int = 0o100000;
pub const O_CLOEXEC: c_int = 0o2000000;

/// CLOCK_MONOTONIC 밀리초(2^32 순환).
pub fn now_ms() -> u32 {
    let mut t = Timespec { sec: 0, nsec: 0 };
    if unsafe { clock_gettime(1, &mut t) } != 0 {
        return 0;
    }
    (t.sec as u32)
        .wrapping_mul(1000)
        .wrapping_add((t.nsec as u32) / 1_000_000)
}

pub fn sleep_ms(ms: u32) {
    let t = Timespec {
        sec: (ms / 1000) as c_long,
        nsec: ((ms % 1000) as c_long).wrapping_mul(1_000_000),
    };
    unsafe { nanosleep(&t, core::ptr::null_mut()) };
}

/// NUL 종료 경로 버퍼. 디렉터리 + 이름이 넘치면 None.
pub struct Path {
    bytes: [u8; 512],
}

impl Path {
    pub fn join(dir: &[u8], name: &[u8]) -> Option<Self> {
        let mut bytes = [0u8; 512];
        let total = dir.len().checked_add(name.len())?.checked_add(2)?;
        if total > bytes.len() || dir.is_empty() || dir.contains(&0) || name.contains(&0) {
            return None;
        }
        let mut at = 0usize;
        for &b in dir.iter().chain(if dir.ends_with(b"/") { &b""[..] } else { &b"/"[..] }).chain(name) {
            *bytes.get_mut(at)? = b;
            at = at.checked_add(1)?;
        }
        Some(Self { bytes })
    }
    pub fn as_ptr(&self) -> *const c_char {
        self.bytes.as_ptr().cast()
    }
}

/// 한 번에 들어가는 작은 파일만 읽는다(초과·오류는 None). EINTR은 네 번까지 다시 읽는다.
pub fn read_small(path: *const c_char, out: &mut [u8]) -> Option<usize> {
    let fd = unsafe { open(path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC) };
    if fd < 0 {
        return None;
    }
    let mut count = 0usize;
    let mut interrupts = 0u32;
    let result = loop {
        let Some(rest) = out.get_mut(count..) else {
            break None;
        };
        if rest.is_empty() {
            // 남는 바이트가 있으면 크기 초과
            let mut spare = 0u8;
            break (unsafe { read(fd, &mut spare, 1) } == 0).then_some(count);
        }
        let n = unsafe { read(fd, rest.as_mut_ptr(), rest.len()) };
        if n == 0 {
            break Some(count);
        }
        if n < 0 {
            if unsafe { *errno() } == 4 && interrupts < 4 {
                interrupts = interrupts.saturating_add(1);
                continue;
            }
            break None;
        }
        count = count.saturating_add(n as usize);
    };
    unsafe { close(fd) };
    result
}

extern "C" {
    #[link_name = "__errno"]
    fn errno() -> *mut c_int;
}

pub fn last_errno() -> c_int { unsafe { *errno() } }

pub fn exists(path: *const c_char) -> bool {
    let fd = unsafe { open(path, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC) };
    if fd < 0 {
        return false;
    }
    unsafe { close(fd) };
    true
}

/// 같은 디렉터리의 임시 파일에 쓰고 rename으로 교체한다(0600).
pub fn replace(dir: &[u8], name: &[u8], tmp: &[u8], data: &[u8]) -> bool {
    let (Some(dest), Some(temp)) = (Path::join(dir, name), Path::join(dir, tmp)) else {
        return false;
    };
    unsafe {
        unlink(temp.as_ptr());
        let fd = open(
            temp.as_ptr(),
            O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
            0o600,
        );
        if fd < 0 {
            return false;
        }
        let ok = fchmod(fd, 0o600) == 0 && write(fd, data.as_ptr(), data.len()) == data.len() as isize;
        close(fd);
        if ok && rename(temp.as_ptr(), dest.as_ptr()) == 0 {
            return true;
        }
        unlink(temp.as_ptr());
        false
    }
}
