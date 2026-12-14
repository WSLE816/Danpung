// SPDX-License-Identifier: GPL-3.0-or-later
//! Shared framing only. The two DTB1 roles never share a connection or sequence.
use super::platform::{self, PollFd, IN};
use std::io::{self, Read};
use std::os::fd::AsRawFd;
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

// Nonblocking sockets and one deadline for all fragments. Stop also cancels a hung HELLO.
pub(crate) fn receive(
    mut fd: &UnixStream,
    mut buf: &mut [u8],
    ms: u64,
    stop: &AtomicBool,
) -> io::Result<()> {
    let end = Instant::now() + Duration::from_millis(ms);
    while !buf.is_empty() {
        if stop.load(Ordering::Acquire) {
            return Err(io::ErrorKind::Interrupted.into());
        }
        if Instant::now() >= end {
            return Err(io::ErrorKind::TimedOut.into());
        }
        match fd.read(buf) {
            Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
            Ok(n) => buf = &mut buf[n..],
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                let remaining = end.saturating_duration_since(Instant::now());
                platform::wait(
                    &mut [PollFd::new(fd.as_raw_fd(), IN)],
                    remaining.as_millis().clamp(1, 20) as i32,
                )?
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
    Ok(())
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
