// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounded stdout capture for short-lived, non-interactive system tools.
use std::{
    io::{self, Read},
    os::unix::process::CommandExt,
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

/// Do not leave short-lived tools or Binder bridges behind after a forced stop.
pub(crate) fn guard_parent(cmd: &mut Command) {
    let parent = std::process::id() as i32;
    // climate/ 아래에 두면 빌드 번호가 바뀌어 다시 시작하기 전의 이전 앱을 거절하므로 여기서 확인한다.
    let mixed = cmd.get_program().as_encoded_bytes().ends_with(b"/app_process")
        && crate::service::replaced(cmd.get_args().any(|a| a == "--nice-name=DClimateBinder"));
    // SAFETY: the child only makes the two Linux calls needed to register
    // SIGKILL and recheck its parent. It never allocates, logs or takes locks.
    unsafe {
        cmd.pre_exec(move || {
            if mixed {
                return Err(io::ErrorKind::NotFound.into());
            }
            super::process::die_with_parent(parent)
        })
    };
}

pub(crate) fn capture(
    cmd: &mut Command,
    stop: &AtomicBool,
    limit: usize,
    timeout: Duration,
) -> Capture {
    let mut out = Capture::default();
    if stop.load(Ordering::Acquire) || timeout.is_zero() {
        return out;
    }
    let Some(deadline) = Instant::now().checked_add(timeout) else {
        return out;
    };
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    guard_parent(cmd);
    let Ok(mut child) = cmd.spawn() else {
        return out;
    };
    let Some(mut pipe) = child.stdout.take() else {
        // Do not let a missing pipe leave a system helper alive or unreaped.
        let _ = child.kill();
        let _ = child.wait();
        return out;
    };
    if super::process::nonblocking_pipe(&pipe).is_ok() {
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
    fn unrepresentable_deadline_never_starts_a_child() {
        let result = capture(
            &mut Command::new("true"),
            &AtomicBool::new(false),
            16,
            Duration::MAX,
        );
        assert!(!result.complete && result.bytes.is_empty());
    }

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
