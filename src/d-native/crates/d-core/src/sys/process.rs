// SPDX-License-Identifier: GPL-3.0-or-later
//! Linux process and descriptor operations shared by the DCore applets.
//! Keep the variadic C ABI here. Callers pass borrowed handles and C strings.
use std::{
    ffi::CStr,
    io,
    os::fd::{AsFd, AsRawFd},
};

unsafe extern "C" {
    fn geteuid() -> u32;
    fn getppid() -> i32;
    fn gettid() -> i32;
    fn umask(mask: u32) -> u32;
    fn setpriority(which: i32, who: u32, nice: i32) -> i32;
    fn sync();
    fn prctl(option: i32, ...) -> i32;
    fn fcntl(fd: i32, cmd: i32, ...) -> i32;
    fn __errno_location() -> *mut i32;
}

pub(crate) fn uid() -> u32 {
    // SAFETY: no arguments, returns the caller's effective uid.
    unsafe { geteuid() }
}

pub(crate) fn parent() -> i32 {
    // SAFETY: no arguments, no allocation. Used after fork as well.
    unsafe { getppid() }
}

pub(crate) fn tid() -> i32 {
    // SAFETY: no arguments, returns the calling thread's kernel ID.
    unsafe { gettid() }
}

pub(crate) fn priority(tid: u32, nice: u8) -> bool {
    // SAFETY: PRIO_PROCESS takes scalar values. Zero selects the current thread.
    unsafe { setpriority(0, tid, i32::from(nice)) == 0 }
}

/// Leave idle policy to the isolated snapshot writer. A denied or unsupported
/// request keeps the low nice priority inherited from DHealth. Never change
/// the logger reader, application threads, affinity or real-time priority.
pub(crate) fn idle_writer(worker: &std::thread::JoinHandle<()>) -> bool {
    use std::os::unix::thread::{JoinHandleExt, RawPthread};

    // musl's sched_setscheduler is an ENOSYS stub. Its per-thread API uses
    // the kernel scheduler. Linux reads sched_priority as the first int.
    // An aligned 64-byte zero span covers glibc and musl's reserved fields.
    const SCHED_IDLE: i32 = 5;
    unsafe extern "C" {
        fn pthread_setschedparam(
            thread: RawPthread,
            policy: i32,
            param: *const std::ffi::c_void,
        ) -> i32;
    }
    let zero = [0_u64; 8];
    // SAFETY: the owner holds the worker and the only sender. The worker
    // waits for its first job, so the pthread ID is live. The synchronous
    // call only reads the zeroed, aligned sched_param during this call.
    unsafe { pthread_setschedparam(worker.as_pthread_t(), SCHED_IDLE, zero.as_ptr().cast()) == 0 }
}

pub(crate) fn private_files() {
    // SAFETY: process-wide permission mask, narrowed once at applet startup.
    unsafe { umask(0o077) };
}

pub(crate) fn sync_files() {
    // SAFETY: Linux sync takes no arguments and has no return value.
    unsafe { sync() }
}

pub(crate) fn set_comm(name: &CStr) -> bool {
    // SAFETY: PR_SET_NAME copies the terminated string during the call. Unused
    // variadic slots have unsigned long width on both ARM and the host.
    unsafe { prctl(15, name.as_ptr(), 0usize, 0usize, 0usize) == 0 }
}

pub(super) fn die_with_parent(expected: i32) -> io::Result<()> {
    // SAFETY: PR_SET_PDEATHSIG with SIGKILL takes scalars of unsigned long
    // width. These Linux calls and the error paths are allocation-free.
    if unsafe { prctl(1, 9usize, 0usize, 0usize, 0usize) } < 0 {
        return Err(io::Error::last_os_error());
    }
    if parent() != expected {
        return Err(io::ErrorKind::Interrupted.into());
    }
    Ok(())
}

pub(crate) const NONBLOCK: i32 = 0o4000;

pub(crate) fn flags(file: &impl AsFd) -> io::Result<i32> {
    // SAFETY: F_GETFL takes no argument after the command. A borrowed
    // descriptor is valid for the full call.
    let rc = unsafe { fcntl(file.as_fd().as_raw_fd(), 3) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(rc)
}

pub(crate) fn nonblocking_pipe(file: &impl AsFd) -> io::Result<()> {
    let old = flags(file)?;
    // SAFETY: F_SETFL takes an int and does not retain the borrowed fd.
    if old & NONBLOCK == 0 && unsafe { fcntl(file.as_fd().as_raw_fd(), 4, old | NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

#[inline]
pub(crate) fn preserve_errno(action: impl FnOnce()) {
    // SAFETY: glibc and musl expose this thread's errno slot. Never borrow it
    // across the signal handler. Restore its value before resuming the caller.
    unsafe {
        let slot = __errno_location();
        let saved = slot.read();
        action();
        slot.write(saved);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_signal_write_does_not_change_pending_error() {
        unsafe extern "C" {
            fn write(fd: i32, ptr: *const u8, len: usize) -> isize;
        }
        // SAFETY: assign only the current thread's errno, restored on exit.
        unsafe {
            let slot = __errno_location();
            let saved = slot.read();
            slot.write(4);
            preserve_errno(|| {
                write(-1, b"x".as_ptr(), 1);
            });
            let observed = slot.read();
            slot.write(saved);
            assert_eq!(observed, 4);
        }
    }

    #[test]
    fn nonblocking_keeps_other_flags() {
        let (read, _write) = std::io::pipe().unwrap();
        let initial = flags(&read).unwrap();
        for _ in 0..2 {
            nonblocking_pipe(&read).unwrap();
            assert_eq!(flags(&read).unwrap(), initial | NONBLOCK);
        }
    }
}
