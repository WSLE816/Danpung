// SPDX-License-Identifier: GPL-3.0-or-later
use std::{
    io,
    os::unix::process::CommandExt,
    process::{Child, Command, ExitStatus},
    thread,
    time::{Duration, Instant},
};

extern "C" {
    fn kill(pid: i32, sig: i32) -> i32;
    fn getpgid(pid: i32) -> i32;
    fn waitid(kind: i32, id: u32, info: *mut SigInfo, options: i32) -> i32;
}
#[repr(C, align(8))]
struct SigInfo([i32; 32]);

// 그룹 리더를 회수하기 전에 신호를 보낸다. 워치독, Binder 파이프 및 sleep까지
// 같은 그룹이므로 중간 셸이 사라져도 다음 세그먼트에 자식을 남기지 않는다.
pub(super) struct Group(pub Child, Option<ExitStatus>);

impl Group {
    pub fn spawn(command: &mut Command) -> io::Result<Self> {
        command
            .process_group(0)
            .spawn()
            .map(|child| Self(child, None))
    }
    pub fn signal(&self, sig: i32) {
        if self.1.is_none() {
            // SAFETY: signal our dedicated process group only while its leader is unreaped.
            unsafe { kill(-(self.0.id() as i32), sig) };
        }
    }
    fn exited(&self) -> io::Result<bool> {
        // WNOWAIT로 리더를 보존하여 최종 그룹 신호 전 PGID 재사용을 막는다.
        let mut info = SigInfo([0; 32]);
        // SAFETY: 8-aligned 128-byte storage matches Linux siginfo_t. Only the initial
        // si_signo field is inspected, and WNOWAIT preserves the group leader.
        while unsafe { waitid(1, self.0.id(), &mut info, 1 | 4 | 0x01000000) } < 0 {
            let err = io::Error::last_os_error();
            if err.kind() != io::ErrorKind::Interrupted {
                return Err(err);
            }
        }
        Ok(info.0[0] != 0)
    }
    fn stop(&mut self) -> io::Result<()> {
        self.signal(15);
        let deadline = Instant::now() + Duration::from_millis(200);
        while Instant::now() < deadline {
            if self.exited().unwrap_or(false) {
                // 리더가 먼저 끝난 경우에도 같은 그룹의 기록기가 TERM을 처리할 시간을 준다.
                let group = self.0.id() as i32;
                let has_members = std::fs::read_dir("/proc").map_or(true, |entries| {
                    entries.flatten().any(|entry| {
                        let pid = entry.file_name().to_str().and_then(|s| s.parse::<i32>().ok());
                        // SAFETY: positive PID, getpgid takes no pointer arguments.
                        pid.is_some_and(|pid| pid > 0 && pid != group && unsafe { getpgid(pid) } == group)
                    })
                });
                if has_members {
                    thread::sleep(deadline.saturating_duration_since(Instant::now()));
                }
                break;
            }
            thread::sleep(Duration::from_millis(5));
        }
        self.signal(9);
        self.1 = Some(self.0.wait()?);
        Ok(())
    }
    pub fn status(&mut self) -> io::Result<Option<ExitStatus>> {
        if self.1.is_none() && self.exited()? {
            self.stop()?;
        }
        Ok(self.1)
    }
}

impl Drop for Group {
    fn drop(&mut self) {
        if self.1.is_none() {
            let _ = self.stop();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::{BufRead, BufReader}, process::Stdio, path::Path};
    use std::os::unix::process::ExitStatusExt;

    #[test]
    fn stop_allows_final_write_and_reaps_unresponsive_leader() {
        // Observe the final write on the existing logcat pipe. A separate
        // file on a busy build volume can be truncated while its writer waits
        // for I/O, long after TERM was delivered to the group.
        for (script, graceful) in [
            (r#"trap 'exit 0' TERM; (trap 'sleep 0.03; echo saved; exit' TERM; echo ready; while :; do :; done) & wait"#, true),
            ("trap '' TERM; echo ready; exec sleep 5", false),
        ] {
            let mut child = Group::spawn(Command::new("/bin/sh").args(["-c", script, "test"])
                .stdout(Stdio::piped()).stderr(Stdio::null())).unwrap();
            let mut output = BufReader::new(child.0.stdout.take().unwrap());
            let mut ready = String::new();
            output.read_line(&mut ready).unwrap();
            assert_eq!(ready, "ready\n");
            let before = Instant::now();
            child.stop().unwrap();
            assert!(before.elapsed() < Duration::from_secs(1));
            if graceful {
                let mut last = String::new();
                output.read_line(&mut last).unwrap();
                assert_eq!(last, "saved\n");
                assert_eq!(output.read_line(&mut last).unwrap(), 0);
            } else {
                assert_eq!(child.1.unwrap().signal(), Some(9));
            }
            assert!(!Path::new("/proc").join(child.0.id().to_string()).exists());
        }
    }
}
