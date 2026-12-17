// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounded stdout capture for short-lived, non-interactive system tools.
use std::{
    io::{self, Read},
    os::{fd::AsRawFd, unix::process::CommandExt},
    process::{Command, Stdio},
    sync::atomic::{AtomicBool, Ordering},
    thread,
    time::{Duration, Instant},
};

#[derive(Default)]
pub(crate) struct Capture {
    pub bytes: Vec<u8>,
    // A partial dump can be useful in diagnostics. Never make policy decisions on one.
    pub complete: bool,
}

pub(crate) fn capture(
    cmd: &mut Command,
    stop: &AtomicBool,
    limit: usize,
    timeout: Duration,
) -> Capture {
    unsafe extern "C" {
        fn fcntl(fd: i32, cmd: i32, ...) -> i32;
        fn prctl(option: i32, ...) -> i32;
        fn getppid() -> i32;
    }
    let mut out = Capture::default();
    if stop.load(Ordering::Acquire) || timeout.is_zero() {
        return out;
    }
    let deadline = Instant::now() + timeout;
    let pid = std::process::id() as i32;
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    // SAFETY: only async-signal-safe system calls before exec. Recheck the parent
    // after PR_SET_PDEATHSIG to cover the race between fork and registration.
    unsafe {
        cmd.pre_exec(move || {
            if prctl(1, 9, 0, 0, 0) < 0 || getppid() != pid {
                return Err(io::ErrorKind::Interrupted.into());
            }
            Ok(())
        });
    }
    let Ok(mut child) = cmd.spawn() else {
        return out;
    };
    let mut pipe = child.stdout.take().expect("piped stdout");
    let fd = pipe.as_raw_fd();
    // SAFETY: the pipe owns fd until the end of this function. F_GETFL / F_SETFL.
    let flags = unsafe { fcntl(fd, 3) };
    if flags >= 0 && unsafe { fcntl(fd, 4, flags | 0o4000) } >= 0 {
        let mut buffer = [0; 4096];
        let mut eof = false;
        while !stop.load(Ordering::Acquire) && Instant::now() < deadline {
            if !eof {
                match pipe.read(&mut buffer) {
                    Ok(0) => eof = true,
                    Ok(n) => {
                        let remaining = limit - out.bytes.len();
                        out.bytes.extend_from_slice(&buffer[..n.min(remaining)]);
                        if n > remaining {
                            break;
                        }
                        continue;
                    }
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {}
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    _ => break,
                }
            }
            if eof {
                match child.try_wait() {
                    Ok(Some(status)) => {
                        out.complete = status.success();
                        return out;
                    }
                    Ok(None) => {}
                    Err(_) => break,
                }
            }
            thread::park_timeout(Duration::from_millis(5));
        }
    }
    drop(pipe);
    let _ = child.kill();
    let _ = child.wait();
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_complete_success_is_usable_for_policy() {
        let cancel = AtomicBool::new(false);
        let run = |script: &str, n| {
            capture(
                Command::new("/bin/sh").args(["-c", script]),
                &cancel,
                n,
                Duration::from_secs(1),
            )
        };
        assert!(run("printf hello", 5).complete);
        assert!(run("exit 0", 0).complete);
        let partial = run("printf false", 3);
        assert!(!partial.complete);
        assert_eq!(partial.bytes, b"fal");
        assert!(!run("printf yes; exit 2", 16).complete);
        assert!(
            !capture(
                &mut Command::new("/not/here"),
                &cancel,
                1,
                Duration::from_secs(1)
            )
            .complete
        );
        let stalled = capture(
            Command::new("/bin/sleep").arg("8"),
            &cancel,
            64,
            Duration::from_millis(50),
        );
        assert!(!stalled.complete);
        cancel.store(true, Ordering::Release);
        assert!(run("printf interrupted", 32).bytes.is_empty());
    }
}
