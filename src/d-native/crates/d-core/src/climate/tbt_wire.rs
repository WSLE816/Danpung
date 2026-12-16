// SPDX-License-Identifier: GPL-3.0-or-later
//! Shared framing only. The two DTB1 roles never share a connection or sequence.
use super::platform::{self, PollFd, IN};
use std::io::{self, Read};
use std::os::fd::AsRawFd;
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

// Finish a nonblocking frame without resetting the deadline on a short read.
// The final read can itself cross the deadline if this worker was descheduled.
// A partial or late acknowledgement never proves delivery or permits a replay.
pub(super) fn receive_counted(
    fd: &UnixStream,
    buf: &mut [u8],
    ms: u64,
    stop: &AtomicBool,
    count: &mut usize,
) -> io::Result<()> {
    let end = Instant::now() + Duration::from_millis(ms);
    receive_until(fd, buf, end, stop, count, Instant::now)
}

fn receive_until(
    mut fd: &UnixStream,
    buf: &mut [u8],
    end: Instant,
    stop: &AtomicBool,
    count: &mut usize,
    mut now: impl FnMut() -> Instant,
) -> io::Result<()> {
    *count = 0;
    loop {
        if stop.load(Ordering::Acquire) {
            return Err(io::ErrorKind::Interrupted.into());
        }
        if now() >= end {
            return Err(io::ErrorKind::TimedOut.into());
        }
        if *count == buf.len() {
            return Ok(());
        }
        match fd.read(&mut buf[*count..]) {
            Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
            Ok(n) => *count += n,
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                let remaining = end.saturating_duration_since(now());
                if remaining.is_zero() {
                    return Err(io::ErrorKind::TimedOut.into());
                }
                // Round up only the poll interval, never the acceptance deadline.
                let ms = remaining.as_nanos().div_ceil(1_000_000).min(20) as i32;
                if let Err(err) = platform::wait(&mut [PollFd::new(fd.as_raw_fd(), IN)], ms) {
                    if err.kind() != io::ErrorKind::Interrupted {
                        return Err(err);
                    }
                }
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
}

pub(crate) fn receive(
    fd: &UnixStream,
    buf: &mut [u8],
    ms: u64,
    stop: &AtomicBool,
) -> io::Result<()> {
    receive_counted(fd, buf, ms, stop, &mut 0)
}

pub(crate) fn header(kind: u8, status: u8, bytes: usize, seq: u32, caps: u32) -> [u8; 16] {
    let mut h = [0; 16];
    h[..4].copy_from_slice(b"DTB1");
    h[4] = kind;
    h[5] = status;
    h[6..8].copy_from_slice(&(bytes as u16).to_le_bytes());
    h[8..12].copy_from_slice(&seq.to_le_bytes());
    h[12..].copy_from_slice(&caps.to_le_bytes());
    h
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn scripted_binder_deadline_covers_the_final_read() {
        for ms in [34, 35, 36] {
            let (reader, mut peer) = UnixStream::pair().unwrap();
            reader.set_nonblocking(true).unwrap();
            let frame = [4; 20];
            peer.write_all(&frame).unwrap();
            let start = Instant::now();
            let mut times = [start, start + Duration::from_millis(ms)].into_iter();
            let mut received = 0;
            let mut buf = [0; 20];
            let result = receive_until(
                &reader,
                &mut buf,
                start + Duration::from_millis(35),
                &AtomicBool::new(false),
                &mut received,
                || times.next().unwrap(),
            );
            assert_eq!(received, 20);
            assert_eq!(buf, frame);
            if ms == 34 {
                assert!(result.is_ok());
            } else {
                assert_eq!(result.unwrap_err().kind(), io::ErrorKind::TimedOut);
            }
        }
    }
}
