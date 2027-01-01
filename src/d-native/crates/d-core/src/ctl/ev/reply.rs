// SPDX-License-Identifier: GPL-3.0-or-later
//! Single lookup. Binder dispatch and the registered application's reply
//! are independent. No Android component, name or address is exported here.
use super::*;
use crate::climate::{
    identity::Identities,
    platform::{accept, wait, PollFd, IN},
};
use std::{
    os::{
        fd::AsRawFd,
        linux::net::SocketAddrExt,
        unix::net::{SocketAddr, UnixListener},
    },
    time::Instant,
};

const MANAGER: &str = "kr.danpung.manager";
const WINDOW: u32 = 5000;
const MAX: usize = 24 + 2 * LIMIT;

pub(super) fn listen(id: &str) -> io::Result<UnixListener> {
    if !super::super::lab::valid(&["lookup", id]) {
        return Err(INVALID.into());
    }
    let addr = SocketAddr::from_abstract_name(format!("dp105.ev.{id}"))?;
    let socket = UnixListener::bind_addr(&addr)?;
    socket.set_nonblocking(true)?;
    Ok(socket)
}

// Keep one deadline for accept, rejected peers, fragmented frames and EOF.
// A client that holds the stream open cannot prolong a parked-state lease.
fn readable(fd: &impl AsRawFd, end: Instant) -> io::Result<()> {
    let mut fds = [PollFd::new(fd.as_raw_fd(), IN)];
    let left = end.saturating_duration_since(Instant::now()).as_millis() as i32;
    if left != 0 {
        wait(&mut fds, left)?;
        if fds[0].revents != 0 && Instant::now() < end {
            return Ok(());
        }
    }
    Err(io::ErrorKind::TimedOut.into())
}

fn within(start: u32, received: u32, now: u32) -> bool {
    let age = now.wrapping_sub(start);
    age < WINDOW && received.wrapping_sub(start) <= age
}

pub(super) fn receive(
    socket: UnixListener,
    start: u32,
    action: u8,
    step: &mut u8,
) -> io::Result<Option<(String, i32, i32)>> {
    *step = 12;
    let clock = || hub::clock_ms().ok_or_else(|| io::Error::from(INVALID));
    let left = WINDOW.saturating_sub(clock()?.wrapping_sub(start));
    let end = Instant::now() + Duration::from_millis(u64::from(left));
    let ids = Identities::new();
    for _ in 0..8 {
        readable(&socket, end)?;
        let (mut conn, cred) = accept(&socket)?;
        *step = 13;
        let Ok(pid_start) = ids.verify_app(cred, MANAGER) else {
            continue;
        };
        let mut buf = [0; MAX + 1];
        let mut used = 0;
        while used <= MAX {
            readable(&conn, end)?;
            match conn.read(&mut buf[used..])? {
                0 => break,
                n => used += n,
            }
        }
        if ids.verify_app(cred, MANAGER) != Ok(pid_start) {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
        *step = 7;
        if !(8..=MAX).contains(&used) {
            return Ok(None);
        }
        let mut data = &buf[..used];
        if !within(start, integer(&mut data)? as u32, clock()?) {
            *step = 12;
            continue;
        }
        if integer(&mut data)?!=i32::from(action) {
            return Ok(None);
        }
        let result=match action {
            1 => station(&mut data),
            4 => active_destination(&mut data).map(|text| (text,-1,-1)),
            _ => return Err(INVALID.into()),
        };
        return Ok(result.ok().filter(|_| data.is_empty()));
    }
    Err(io::ErrorKind::PermissionDenied.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reply_must_follow_request_even_at_clock_wrap() {
        assert!(within(u32::MAX - 20, 0, 2));
        assert!(!within(10, 9, 20));
        assert!(!within(10, 21, 20));
        assert!(!within(10, 10, 9));
        assert!(within(10, 10, 10 + WINDOW - 1));
        assert!(!within(10, 10, 10 + WINDOW));
    }

    #[test]
    fn abstract_listener_lives_for_a_single_request() {
        assert!(listen("").is_err());
        let id = format!("{:032x}", std::process::id());
        let sock = listen(&id).unwrap();
        assert!(listen(&id).is_err());
        drop(sock);
        assert!(listen(&id).is_ok());
    }
}
