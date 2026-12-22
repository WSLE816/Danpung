// SPDX-License-Identifier: GPL-3.0-or-later
//! KitKat Bionic 호출. kitkat19_symbols.json 허용 집합만 쓴다.
use core::ffi::{c_char, c_int, c_long, c_void};
use core::sync::atomic::AtomicU32;
use d_projection_ipc::local::Fd;

use crate::cell::Once;

#[repr(C)]
pub struct Timespec {
    pub sec: c_long,
    pub nsec: c_long,
}

extern "C" {
    fn getpid() -> c_int;
    fn open(path: *const c_char, flags: c_int, ...) -> c_int;
    fn read(fd: c_int, data: *mut u8, len: usize) -> isize;
    fn write(fd: c_int, data: *const u8, len: usize) -> isize;
    pub fn unlink(path: *const c_char) -> c_int;
    fn rename(from: *const c_char, to: *const c_char) -> c_int;
    fn flock(fd: c_int, operation: c_int) -> c_int;
    fn fchmod(fd: c_int, mode: u32) -> c_int;
    pub fn clock_gettime(clock: c_int, time: *mut Timespec) -> c_int;
    pub fn nanosleep(req: *const Timespec, rem: *mut Timespec) -> c_int;
    pub fn pthread_create(
        thread: *mut c_long,
        attr: *const c_void,
        start: extern "C" fn(*mut c_void) -> *mut c_void,
        arg: *mut c_void,
    ) -> c_int;
    pub fn pthread_detach(thread: c_long) -> c_int;
    fn sem_init(sem: *mut u32, shared: c_int, count: u32) -> c_int;
    fn sem_wait(sem: *mut u32) -> c_int;
    fn sem_post(sem: *mut u32) -> c_int;
    pub fn pthread_cond_signal(cond: *mut c_void) -> c_int;
    pub fn pthread_cond_wait(cond: *mut c_void, mutex: *mut c_void) -> c_int;
    pub fn memcpy(dst: *mut c_void, src: *const c_void, len: usize) -> *mut c_void;
    pub fn free(ptr: *mut c_void);
}

const O_RDONLY: c_int = 0;
const O_WRONLY: c_int = 1;
const O_CREAT: c_int = 0o100;
const O_EXCL: c_int = 0o200;
const O_NONBLOCK: c_int = 0o4000;
const O_NOFOLLOW: c_int = 0o100000;
const O_CLOEXEC: c_int = 0o2000000;

/// Process-lifetime permit for one reader. KitKat ARM Bionic sem_t has
/// size and alignment 4. The semaphore never moves after initialization.
pub struct Permit {
    word: AtomicU32,
    initialized: Once<bool>,
}

impl Permit {
    pub const fn new() -> Self {
        Self { word: AtomicU32::new(0), initialized: Once::new() }
    }

    pub fn init(&'static self) -> bool {
        if let Some(done) = self.initialized.get() {
            return *done;
        }
        self.initialized.init(|| {
            // SAFETY: Once serializes the only write to this aligned word
            // before the initialized state can be observed by post or wait.
            unsafe { sem_init(self.word.as_ptr(), 0, 0) == 0 }
        });
        self.initialized.get() == Some(&true)
    }

    /// Only the first signal to an armed reader needs to post.
    pub fn post(&self) {
        if self.initialized.get() == Some(&true) {
            // SAFETY: initialized, process-local, never destroyed. The
            // caller's atomic handshake limits capacity to one permit.
            unsafe { sem_post(self.word.as_ptr()); }
        }
    }

    /// Always wait outside application locks. Interrupted waits keep their
    /// original arming, including a permit arriving during the signal.
    pub fn wait(&self) -> bool {
        if self.initialized.get() != Some(&true) {
            return false;
        }
        // SAFETY: word is initialized and its storage lives for this process.
        while unsafe { sem_wait(self.word.as_ptr()) } != 0 {
            if last_errno() != 4 {
                return false;
            }
        }
        true
    }
}

pub fn pid() -> u32 {
    // SAFETY: no arguments. Bionic returns the current process ID.
    unsafe { getpid() as u32 }
}

/// CLOCK_MONOTONIC 밀리초(2^32 순환).
pub fn now_ms() -> u32 {
    let mut t = Timespec { sec: 0, nsec: 0 };
    // SAFETY: the stack timespec has the KitKat long-width layout.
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
    // SAFETY: the timespec is initialized and the optional remainder is null.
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
        for &b in dir
            .iter()
            .chain(if dir.ends_with(b"/") {
                &b""[..]
            } else {
                &b"/"[..]
            })
            .chain(name)
        {
            *bytes.get_mut(at)? = b;
            at = at.checked_add(1)?;
        }
        Some(Self { bytes })
    }
    pub fn as_ptr(&self) -> *const c_char {
        self.bytes.as_ptr().cast()
    }

    // All paths are created by join with a trailing NUL and no interior NUL.
    pub fn open_read(&self) -> Result<Fd, c_int> {
        self.open(O_RDONLY)
    }

    pub fn open_rw(&self) -> Result<Fd, c_int> {
        self.open(2) // O_RDWR
    }

    fn open(&self, mode: c_int) -> Result<Fd, c_int> {
        let flags = mode | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC;
        // SAFETY: a borrowed terminated path and non-creating flags. Only
        // the successful branch takes ownership of the newly returned fd.
        unsafe {
            let raw = open(self.as_ptr(), flags);
            if raw < 0 {
                Err(last_errno())
            } else {
                Ok(Fd::from_raw(raw))
            }
        }
    }

    pub fn try_lock(&self) -> Option<Fd> {
        let fd = self.open_read().ok()?;
        // SAFETY: flock borrows the open directory. The guard releases it on drop.
        (unsafe { flock(fd.raw(), 2 | 4) } == 0).then_some(fd)
    }

    pub fn remove(&self) -> bool {
        // SAFETY: self owns the terminated path throughout unlink.
        unsafe { unlink(self.as_ptr()) == 0 }
    }

    pub fn rename_to(&self, dest: &Self) -> bool {
        // SAFETY: both terminated strings are live until rename returns.
        unsafe { rename(self.as_ptr(), dest.as_ptr()) == 0 }
    }

    /// Oversized files are invalid, including a nonempty file with a zero-size limit.
    pub fn read_small(&self, out: &mut [u8]) -> Option<usize> {
        let fd = self.open_read().ok()?;
        let n = read_prefix(&fd, out)?;
        if n == out.len() && read_prefix(&fd, &mut [0u8])? != 0 {
            return None;
        }
        Some(n)
    }
}

/// Read at most one bounded prefix. A signal storm must not trap an OEM callback.
pub fn read_prefix(fd: &Fd, out: &mut [u8]) -> Option<usize> {
    let mut count = 0usize;
    let mut interrupts = 0u32;
    while count < out.len() {
        let rest = out.get_mut(count..)?;
        // SAFETY: the remaining slice is writable for the requested length.
        let n = unsafe { read(fd.raw(), rest.as_mut_ptr(), rest.len()) };
        if n == 0 {
            break;
        }
        if n < 0 {
            if last_errno() != 4 || interrupts >= 4 {
                return None;
            }
            interrupts = interrupts.saturating_add(1);
            continue;
        }
        count = count.checked_add(n as usize)?;
    }
    Some(count)
}

extern "C" {
    #[link_name = "__errno"]
    fn errno() -> *mut c_int;
}

pub fn last_errno() -> c_int {
    // SAFETY: Bionic returns a pointer to errno for the calling thread.
    unsafe { *errno() }
}

fn write_all(fd: &Fd, mut rest: &[u8]) -> bool {
    let mut interrupts = 0u32;
    while !rest.is_empty() {
        // SAFETY: write only reads the remaining slice and never retains it.
        let n = unsafe { write(fd.raw(), rest.as_ptr(), rest.len()) };
        if n < 0 && last_errno() == 4 && interrupts < 4 {
            interrupts = interrupts.saturating_add(1);
            continue;
        }
        if n <= 0 {
            return false;
        }
        let Some(after) = rest.get(n as usize..) else {
            return false;
        };
        rest = after;
    }
    true
}

/// 같은 디렉터리의 임시 파일에 쓰고 rename으로 교체한다(0600).
pub fn replace(dir: &[u8], name: &[u8], tmp: &[u8], data: &[u8]) -> bool {
    let (Some(dest), Some(temp)) = (Path::join(dir, name), Path::join(dir, tmp)) else {
        return false;
    };
    temp.remove();
    // SAFETY: the temporary path is terminated. O_EXCL creates a new file
    // with the supplied mode. Only a nonnegative result is owned here.
    let fd = unsafe {
        let raw = open(
            temp.as_ptr(),
            O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,
            0o600,
        );
        if raw < 0 {
            return false;
        }
        Fd::from_raw(raw)
    };
    // SAFETY: fchmod borrows the owned descriptor and takes a scalar mode.
    let ok = unsafe { fchmod(fd.raw(), 0o600) } == 0 && write_all(&fd, data);
    drop(fd);
    if ok && temp.rename_to(&dest) {
        return true;
    }
    temp.remove();
    false
}
