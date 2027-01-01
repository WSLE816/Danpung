// SPDX-License-Identifier: GPL-3.0-or-later
//! The existing projection owner is the only caller. One synchronous turn, no queue,
//! no replay and no vehicle output from the diagnostic tap. Stock navigation never enters.
use super::{
    identity::Identities,
    platform::{self, BinderChild, PollFd, IN},
    storage,
    tbt_wire::{header, receive, receive_counted},
};
use d_climate_wire::CallerRole;
use std::{
    fs,
    io::{self, Read, Write},
    os::{
        fd::AsRawFd,
        linux::net::SocketAddrExt,
        unix::net::{SocketAddr, UnixListener, UnixStream},
    },
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

const CONTROL: &str = "/data/nemesis/danpung-control";
const SOCKET: &str = d_common::TBT_PRIMARY;
const CAPS: u32 = 0x100 | 63;
const IDLE: Duration = Duration::from_secs(45);
const RETRY: Duration = Duration::from_secs(10);
const UNKNOWN: u8 = 3;
// Type/side, direction/distance, error=-1, side/unit/bar, bar error=-1.
const CLEAR: [u8; 36] = [
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 255, 255, 255, 255, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    0, 0, 0, 255, 255, 255, 255,
];

fn enabled() -> bool {
    platform::climate_switches_on()
        && matches!(fs::symlink_metadata(crate::path(CONTROL).join("DTbt.off")),
            Err(e) if e.kind()==io::ErrorKind::NotFound)
        && crate::ctl::tier() == "verified"
}

// Checked on the existing wrapper supervision tick. Do not start a VM at boot,
// join a stalled Binder on the climate thread, or add any recurring wake-up.
#[derive(Default)]
pub(super) struct Supervisor {
    worker: Option<Worker>,
    retry: Option<Instant>,
}
impl Supervisor {
    pub(super) fn update(&mut self, allowed: bool, now: Instant) {
        let allow = allowed && enabled();
        if let Some(worker) = &self.worker {
            if !allow {
                worker.stop();
            }
            if !worker.task.is_finished() {
                return;
            }
            let Some(old) = self.worker.take() else {
                return;
            };
            if !old.stopped.load(Ordering::Acquire) {
                self.retry = Some(now + RETRY);
            }
            let _ = old.task.join();
        }
        if allow && self.retry.is_none_or(|t| now >= t) {
            self.worker = Worker::start().ok();
            self.retry = self.worker.is_none().then_some(now + RETRY);
        }
    }
}
impl Drop for Supervisor {
    fn drop(&mut self) {
        if let Some(worker) = self.worker.take() {
            worker.stop();
            let _ = worker.task.join();
        }
    }
}
struct Worker {
    stopped: Arc<AtomicBool>,
    wake: UnixStream,
    task: JoinHandle<()>,
}
impl Worker {
    fn start() -> io::Result<Self> {
        let mut name = SOCKET.to_owned();
        if crate::path("/") != std::path::Path::new("/") {
            if let Ok(suffix) = std::env::var("DANPUNG_CLIMATE_SOCKET_SUFFIX") {
                name.push('.');
                name.push_str(&suffix);
            }
        }
        let listener = UnixListener::bind_addr(&SocketAddr::from_abstract_name(name)?)?;
        listener.set_nonblocking(true)?;
        let (wake, rx) = UnixStream::pair()?;
        let stopped = Arc::new(AtomicBool::new(false));
        let stop = stopped.clone();
        let task = thread::Builder::new()
            .name("tbt-primary".into())
            .spawn(move || {
                let _ = serve(listener, rx, &stop);
            })?;
        Ok(Self {
            stopped,
            wake,
            task,
        })
    }
    fn stop(&self) {
        self.stopped.store(true, Ordering::Release);
        let _ = self.wake.shutdown(std::net::Shutdown::Both);
    }
}

// Numeric per-recording snapshot. Neither
// coordinates nor vehicle payloads nor the boot marker enter the exported text.
const KEYS: [&str; 10] = [
    "started",
    "cold",
    "denied",
    "aa_ok",
    "cp_ok",
    "invalid",
    "unavailable",
    "unknown",
    "link_error",
    "closed",
];
// Last post-submit ambiguity only. The sequence is scoped to one child.
// ack_bytes counts bytes seen, not a validated receipt. client_write means
// the status byte was written to the socket, not that the client consumed it.
const LAST_KEYS: [&str; 8] = [
    "unknown_src",
    "unknown_clear",
    "unknown_stage",
    "unknown_up_cs",
    "unknown_elapsed_ms",
    "unknown_seq",
    "unknown_ack_bytes",
    "unknown_client_write",
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
enum Failure {
    Write = 1,
    Timeout = 2,
    Read = 3,
    Cancelled = 4,
    Header = 5,
    Checksum = 6,
    Binder = 7,
}
fn uptime_cs(s: &str) -> u64 {
    let Some((seconds, fraction)) = s.split_once('.') else {
        return 0;
    };
    let (Ok(sec), Ok(cs)) = (seconds.parse::<u64>(), fraction.parse::<u64>()) else {
        return 0;
    };
    if fraction.len() != 2 || cs > 99 {
        return 0;
    }
    sec.saturating_mul(100).saturating_add(cs)
}

#[derive(Default)]
struct Counts {
    session: Option<String>,
    values: [u64; KEYS.len()],
    // Prior releases stored only the first five fields. Keep the original
    // length until another uncertain request supplies a complete receipt.
    last: Vec<u64>,
    earlier: Vec<[u64; LAST_KEYS.len()]>,
    saved: Option<Instant>,
    dirty: bool,
}
fn session_key() -> Option<String> {
    let path = crate::path("/data/nemesis/danpung-log/session");
    let meta = path.symlink_metadata().ok()?;
    if !meta.is_file() || meta.len() > 1024 {
        return None;
    }
    let boot = crate::ctl::boot();
    if boot.is_empty() {
        return None;
    }
    let key = d_common::crc32(&fs::read(path).ok()?);
    Some(format!("{boot}-{key:08x}"))
}

fn previous() -> Option<String> {
    crate::ctl::read_app_record(&crate::path(CONTROL).join("d_tbt.primary"), 4096)
}

impl Counts {
    fn record(&mut self, session: String, index: usize) {
        if self.session.as_ref() != Some(&session) {
            // ACC can retire this worker without ending the manual recording.
            // Restore only validated numbers, never a child, turn or retry.
            *self = previous()
                .and_then(|text| Self::parse(&text, &session))
                .unwrap_or_default();
            self.session = Some(session);
        }
        self.values[index] = self.values[index].saturating_add(1);
        self.dirty = true;
    }
    fn numbers(&self) -> impl Iterator<Item = u64> + '_ {
        self.values.into_iter().chain(self.last.iter().copied())
    }
    fn uncertain(
        &mut self,
        source: usize,
        clear: bool,
        why: Failure,
        elapsed: Duration,
        (seq, ack, delivered): (u32, usize, bool),
    ) {
        let Some(key) = session_key() else { return };
        self.record(key, 7);
        if let Ok(prior) = self.last.as_slice().try_into() {
            if self.earlier.len() == 31 { self.earlier.remove(0); }
            self.earlier.push(prior);
        }
        self.last = vec![
            if source == 3 { 1 } else { 2 },
            u64::from(clear),
            why as u64,
            uptime_cs(&crate::ctl::up_raw()),
            elapsed.as_millis().min(u64::MAX as u128) as u64,
            u64::from(seq),
            ack as u64,
            u64::from(delivered),
        ];
        self.flush();
    }
    fn bump(&mut self, index: usize) {
        let Some(key) = session_key() else {
            return;
        };
        self.record(key, index);
        let first = self.values[index] == 1;
        if first
            || self
                .saved
                .is_none_or(|at| at.elapsed() >= Duration::from_secs(5))
        {
            self.flush();
        }
    }
    fn flush(&mut self) {
        if !self.dirty {
            return;
        }
        self.saved = Some(Instant::now());
        let Some(mut text) = session_key() else {
            return;
        };
        if self.session.as_ref() != Some(&text) {
            return;
        }
        for v in self.numbers() {
            text.push_str(&format!(" {v}"));
        }
        for event in &self.earlier {
            text.push_str(" U");
            for v in event { text.push_str(&format!(" {v}")); }
        }
        self.dirty = storage::atomic(
            &crate::path(CONTROL).join("d_tbt.primary"),
            text.as_bytes(),
            0o600,
        )
        .is_err();
    }

    fn parse(text: &str, session: &str) -> Option<Self> {
        let mut rows = text.split(" U ");
        let mut fields = rows.next()?.split_ascii_whitespace();
        if session.is_empty() || fields.next()? != session {
            return None;
        }
        let mut counts = Self::default();
        for v in &mut counts.values {
            *v = fields.next()?.parse().ok()?;
        }
        let detail = fields.clone().count();
        if detail == 0 && rows.clone().next().is_none() {
            return Some(counts);
        }
        if counts.values[7] == 0 || (detail != 5 && detail != LAST_KEYS.len()) {
            return None;
        }
        let bounds = [
            1..=2,
            0..=1,
            1..=7,
            0..=u64::MAX,
            0..=u64::MAX,
            1..=u64::from(u32::MAX),
            0..=20,
            0..=1,
        ];
        for (field, range) in fields.zip(bounds.clone()) {
            let v = field.parse().ok()?;
            if !range.contains(&v) {
                return None;
            }
            counts.last.push(v);
        }
        for row in rows {
            if detail != LAST_KEYS.len() || counts.earlier.len() >= 31 ||
                counts.earlier.len() as u64 + 1 >= counts.values[7] { return None; }
            let mut event = [0; LAST_KEYS.len()];
            let mut values = row.split_ascii_whitespace();
            for (v, range) in event.iter_mut().zip(bounds.clone()) {
                *v = values.next()?.parse().ok()?;
                if !range.contains(v) { return None; }
            }
            if values.next().is_some() { return None; }
            counts.earlier.push(event);
        }
        Some(counts)
    }
}

pub(crate) fn summary(out: &mut String) {
    if let Some(key) = session_key() {
        if let Some(text) = previous() {
            snapshot(&text, &key, out);
        }
    }
}
fn snapshot(text: &str, session: &str, out: &mut String) {
    let Some(counts) = Counts::parse(text, session) else {
        return;
    };
    out.push_str("tbt_primary.v=1\n");
    for (key, value) in KEYS.into_iter().chain(LAST_KEYS).zip(counts.numbers()) {
        out.push_str(&format!("tbt_primary.{key}={value}\n"));
    }
    // The latest event retains the original keys. Older entries use the same
    // ordered columns and contain no message contents or device identifiers.
    for (i, [src, clear, stage, at, ms, seq, ack, write]) in counts.earlier.iter().rev().enumerate() {
        out.push_str(&format!("tbt_primary.previous_{}={src},{clear},{stage},{at},{ms},{seq},{ack},{write}\n", i+1));
    }
}

struct Writer {
    fd: UnixStream,
    _child: BinderChild,
    seq: u32,
    expires: Instant,
    hello: [u8; 16],
    received: usize,
}

impl Writer {
    fn start() -> io::Result<Self> {
        let (child, fd) = BinderChild::spawn_primary()?;
        Ok(Self {
            fd,
            _child: child,
            seq: 0,
            expires: Instant::now() + Duration::from_secs(5),
            hello: [0; 16],
            received: 0,
        })
    }
    fn ready(&self) -> bool {
        self.received == self.hello.len()
    }
    // The same worker polls both the listener and the child. Never queue a
    // projection call behind VM startup, including a partial HELLO.
    fn read_hello(&mut self) -> io::Result<()> {
        match self.fd.read(&mut self.hello[self.received..]) {
            Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
            Ok(n) => self.received += n,
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                ) =>
            {
                return Ok(())
            }
            Err(e) => return Err(e),
        }
        if self.ready() {
            if Instant::now() >= self.expires || self.hello != header(0, 0, 0, 0, CAPS) {
                return Err(io::ErrorKind::InvalidData.into());
            }
            self.expires = Instant::now() + IDLE;
        }
        Ok(())
    }
    fn issue(
        &mut self,
        body: &[u8; 36],
        stop: &AtomicBool,
        ack: &mut usize,
    ) -> Result<u8, Failure> {
        self.seq = self.seq.wrapping_add(1).max(1);
        self.expires = Instant::now() + IDLE;
        issue(&self.fd, self.seq, body, stop, ack)
    }
}
fn issue(
    mut fd: &UnixStream,
    seq: u32,
    body: &[u8; 36],
    stop: &AtomicBool,
    ack: &mut usize,
) -> Result<u8, Failure> {
    let mut req = [0; 52];
    req[..16].copy_from_slice(&header(1, 0, 36, seq, 0));
    req[16..].copy_from_slice(body);
    // A short write, timeout, corrupt response or child death is indeterminate.
    // Never replay it on the OEM path.
    fd.write_all(&req).map_err(|_| Failure::Write)?;
    let mut resp = [0; 20];
    receive_counted(fd, &mut resp, 35, stop, ack).map_err(|e| match e.kind() {
        io::ErrorKind::TimedOut => Failure::Timeout,
        io::ErrorKind::Interrupted => Failure::Cancelled,
        _ => Failure::Read,
    })?;
    let status = resp[5];
    if status > UNKNOWN || resp[..16] != header(129, status, 4, seq, CAPS) {
        return Err(Failure::Header);
    }
    if resp[16..] != d_common::crc32(body).to_le_bytes() {
        return Err(Failure::Checksum);
    }
    Ok(status)
}

// PP advances a positive, boot-local generation only for a confirmed stop.
// A missing or invalid later observation is not evidence of a power change.
fn crossed_power(before: Option<i32>, after: Option<i32>) -> bool {
    after.is_some_and(|n| n > 0 && before != Some(n))
}

fn serve(listener: UnixListener, wake: UnixStream, stop: &AtomicBool) -> io::Result<()> {
    let ids = Identities::new();
    let mut writer: Option<Writer> = None;
    let mut retry = Instant::now();
    let mut counters = Counts::default();
    while !stop.load(Ordering::Acquire) {
        let (fd, wait) = match &writer {
            Some(w) => (
                w.fd.as_raw_fd(),
                w.expires
                    .saturating_duration_since(Instant::now())
                    .as_nanos()
                    .div_ceil(1_000_000) as i32,
            ),
            None => (-1, -1),
        };
        let mut fds = [
            PollFd::new(wake.as_raw_fd(), IN),
            PollFd::new(listener.as_raw_fd(), IN),
            PollFd::new(fd, IN),
        ];
        if let Err(e) = platform::wait(&mut fds, wait) {
            if e.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(e);
        }
        if fds[0].revents != 0 || stop.load(Ordering::Acquire) {
            break;
        }
        if let Some(active) = writer.as_mut() {
            let signaled = fds[2].revents != 0;
            let expired = Instant::now() >= active.expires;
            let pending = !active.ready();
            if fds[2].revents == IN && pending && !expired && active.read_hello().is_ok() {
                if active.ready() {
                    counters.bump(0);
                }
            } else if signaled || expired {
                writer.take();
                counters.bump(if pending { 8 } else { 9 });
                if pending || signaled {
                    retry = Instant::now() + RETRY;
                }
            }
        }
        if fds[1].revents & IN == 0 {
            continue;
        }
        let (mut client, cred) = match platform::accept(&listener) {
            Ok(v) => v,
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                ) =>
            {
                continue
            }
            Err(e) => return Err(e),
        };
        let source = if ids.verify(cred, CallerRole::Aa).is_ok() {
            3
        } else if ids.verify(cred, CallerRole::Cp).is_ok() {
            4
        } else {
            drop(client);
            counters.bump(2);
            continue;
        };
        if !enabled() || stop.load(Ordering::Acquire) {
            break;
        }
        let start = writer.is_none() && Instant::now() >= retry;
        let Some(active) = writer.as_mut().filter(|w| w.ready()) else {
            // No DTR1 or request bytes until the child has proved its role.
            // Cold events stay local and never become queued writes.
            drop(client);
            if start {
                writer = Writer::start().ok();
                if writer.is_none() {
                    retry = Instant::now() + RETRY;
                    counters.bump(8);
                }
            }
            counters.bump(1);
            continue;
        };
        let cycle = crate::hub::power_cycle();
        if client.write_all(&d_common::TBT_READY).is_err() {
            continue;
        }
        let mut frame = [0; d_common::TBT_FRAME_BYTES];
        if receive(&client, &mut frame, 20, stop).is_err() {
            continue;
        }
        if !frame.starts_with(&d_common::TBT_REQUEST) {
            let _ = client.write_all(&[1]);
            counters.bump(5);
            continue;
        }
        // A full OFF and ON can fit inside the 20ms frame read and escape
        // the slower supervisor. Refuse both turns and clears from that cycle.
        // Never re-evaluate after issue(): a Binder call may already exist.
        let allowed = enabled() && !stop.load(Ordering::Acquire);
        let stale = crossed_power(cycle, crate::hub::power_cycle())
            || (!allowed && crate::hub::power_state() == Some(true));
        if stale {
            let _ = client.write_all(&[d_common::TBT_SUPERSEDED]);
            counters.bump(2);
            if allowed {
                continue;
            }
            break;
        }
        if !allowed {
            let _ = client.write_all(&[2]);
            break;
        }
        let mut body = [0; 36];
        body.copy_from_slice(&frame[4..]);
        let submitted = Instant::now();
        let mut ack = 0;
        let reply = active.issue(&body, stop, &mut ack);
        let seq = active.seq;
        let elapsed = submitted.elapsed();
        let result = reply.unwrap_or(UNKNOWN);
        let delivered = client.write_all(&[result]).is_ok();
        drop(client);
        if result >= 2 || !delivered {
            writer.take();
            retry = Instant::now() + RETRY;
        }
        match result {
            0 => counters.bump(source),
            1 => counters.bump(5),
            2 => counters.bump(6),
            _ => counters.uncertain(
                source,
                body == CLEAR,
                reply.err().unwrap_or(Failure::Binder),
                elapsed,
                (seq, ack, delivered),
            ),
        }
        if !delivered {
            counters.bump(8);
        }
    }
    drop(writer);
    counters.flush();
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_an_observed_positive_generation_can_supersede_a_turn() {
        assert!(crossed_power(None, Some(1)));
        assert!(crossed_power(Some(77), Some(78)));
        assert!(crossed_power(Some(99_999_999), Some(1)));
        for before in [None, Some(0), Some(7)] {
            assert!(!crossed_power(before, None));
            assert!(!crossed_power(before, Some(0)));
            assert!(!crossed_power(before, before));
        }
    }

    #[test]
    fn last_unknown_has_no_payload_and_never_leaks_across_recordings() {
        let mut c = Counts::default();
        c.record("last".into(), 7);
        c.last = vec![2, 1, 2, 12345, 35, 41, 0, 1];
        c.record("new".into(), 3);
        assert!(c.last.is_empty());
        assert_eq!(uptime_cs("123.45"), 12345);
        assert_eq!(uptime_cs("1.2"), 0);
        assert_eq!(uptime_cs("bad"), 0);
        for (n, tail, valid) in [
            (1, "2 1 2 12345 35", true),
            (1, "2 1 2 12345 35 41 10 1", true),
            (1, "2 1 2 12345 35 0 10 1", false),
            (1, "2 1 2 12345 35 1 21 1", false),
            (1, "2 1 2 12345 35 1 20 2", false),
            (1, "2 1 2 12345 35 1 10", false),
            (0, "2 1 2 12345 35", false),
            (2, "3 1 2 12345 35", false),
            (2, "2 2 2 12345 35", false),
            (2, "2 1 8 12345 35", false),
            (2, "2 1 2 12345", false),
            (2, "2 1 2 12345 35 trailing", false),
        ] {
            let mut out = String::new();
            snapshot(
                &format!("stamp 1 0 0 0 1 0 0 {n} 0 0 {tail}"),
                "stamp",
                &mut out,
            );
            assert_eq!(!out.is_empty(), valid);
            if valid {
                assert!(out.contains("tbt_primary.unknown_src=2\n"));
                assert!(out.contains("tbt_primary.unknown_up_cs=12345\n"));
                assert!(!out.contains("stamp"));
            }
        }
    }
    #[test]
    fn earlier_receipts_are_bounded_and_scoped() {
        let latest = "seg 1 0 0 0 1 0 0 33 0 0 2 0 2 200 35 33 0 1";
        let prior = " U 1 0 2 101 12 2 4 1";
        let mut out = String::new();
        snapshot(&format!("{latest}{prior}"), "seg", &mut out);
        assert!(out.contains("previous_1=1,0,2,101,12,2,4,1"));
        assert!(Counts::parse(&format!("{latest}{prior}"), "other").is_none());
        assert!(Counts::parse(&format!("{latest}{}", prior.repeat(31)), "seg").is_some());
        assert!(Counts::parse(&format!("{latest}{}", prior.repeat(32)), "seg").is_none());
        assert!(Counts::parse(&format!("{latest}{prior} bad"), "seg").is_none());
    }
    #[test]
    fn request_preserves_bits_and_accepts_only_matching_receipts() {
        let mut body = [0u8; 36];
        body[8..12].copy_from_slice(&(-0.0_f32).to_le_bytes());
        body[12..16].copy_from_slice(&13.125_f32.to_le_bytes());
        let cancel = AtomicBool::new(false);
        for (status, delta, caps, corrupt, ok) in [
            (0, 0, CAPS, 0, true),
            (1, 0, CAPS, 0, true),
            (2, 0, CAPS, 0, true),
            (3, 0, CAPS, 0, true),
            (4, 0, CAPS, 0, false),
            (0, 1, CAPS, 0, false),
            (0, 0, 63, 0, false),
            (0, 0, CAPS, 1, false),
        ] {
            let (a, mut b) = UnixStream::pair().unwrap();
            a.set_nonblocking(true).unwrap();
            b.write_all(&header(129, status, 4, 1 + delta, caps))
                .unwrap();
            b.write_all(&(d_common::crc32(&body) ^ corrupt).to_le_bytes())
                .unwrap();
            let reply = issue(&a, 1, &body, &cancel, &mut 0);
            assert_eq!(reply.ok(), ok.then_some(status));
            if !ok {
                assert_eq!(
                    reply.unwrap_err(),
                    if corrupt != 0 {
                        Failure::Checksum
                    } else {
                        Failure::Header
                    }
                );
            }
            let mut msg = [0; 52];
            b.read_exact(&mut msg).unwrap();
            assert_eq!(&msg[..16], &header(1, 0, 36, 1, 0));
            assert_eq!(&msg[16..], &body);
        }
    }
    #[test]
    fn missing_ack_never_replays() {
        let (a, mut b) = UnixStream::pair().unwrap();
        a.set_nonblocking(true).unwrap();
        assert_eq!(
            issue(&a, 1, &CLEAR, &AtomicBool::new(false), &mut 0),
            Err(Failure::Timeout)
        );
        drop(a);
        let mut msg = Vec::new();
        b.read_to_end(&mut msg).unwrap();
        assert_eq!(msg.len(), 52);
        assert_eq!(&msg[16..], &CLEAR);
    }
    #[test]
    fn distinguishes_cancelled_and_disconnected_from_write_failure() {
        let (a, b) = UnixStream::pair().unwrap();
        a.set_nonblocking(true).unwrap();
        let stop = AtomicBool::new(true);
        assert_eq!(issue(&a, 1, &CLEAR, &stop, &mut 0), Err(Failure::Cancelled));
        stop.store(false, Ordering::Release);
        b.shutdown(std::net::Shutdown::Write).unwrap();
        assert_eq!(issue(&a, 2, &CLEAR, &stop, &mut 0), Err(Failure::Read));
        drop(b);
        assert_eq!(issue(&a, 3, &CLEAR, &stop, &mut 0), Err(Failure::Write));
    }
    #[test]
    fn a_partial_ack_never_authorizes_a_second_send() {
        for count in [1, 10, 16, 19] {
            let (socket, mut peer) = UnixStream::pair().unwrap();
            socket.set_nonblocking(true).unwrap();
            let mut reply = header(129, 0, 4, 1, CAPS).to_vec();
            reply.extend_from_slice(&d_common::crc32(&CLEAR).to_le_bytes());
            peer.write_all(&reply[..count]).unwrap();
            peer.shutdown(std::net::Shutdown::Write).unwrap();
            let mut ack = 0;
            assert_eq!(
                issue(&socket, 1, &CLEAR, &AtomicBool::new(false), &mut ack),
                Err(Failure::Read)
            );
            assert_eq!(ack, count);
            drop(socket);
            let mut bytes = Vec::new();
            peer.read_to_end(&mut bytes).unwrap();
            assert_eq!(bytes.len(), 52);
            assert_eq!(&bytes[16..], &CLEAR);
        }
    }

    #[test]
    fn resumed_receipt_preserves_legacy_width_and_rejects_unrelated_sessions() {
        for detail in ["", " 2 0 2 217 35", " 2 0 2 217 35 7 10 1"] {
            let text = format!("start 1 0 0 2 3 0 0 1 0 0{detail}");
            let counts = Counts::parse(&text, "start").unwrap();
            assert!(!counts.dirty);
            let fields: Vec<_> = counts.numbers().map(|v| v.to_string()).collect();
            assert_eq!(format!("start {}", fields.join(" ")), text);
            assert!(Counts::parse(&text, "other").is_none());
            assert!(Counts::parse(&(text + " extra"), "start").is_none());
        }
    }

    #[test]
    fn reports_only_current_manual_session() {
        let mut c = Counts::default();
        c.record("prev".into(), 3);
        c.record("next".into(), 4);
        assert_eq!(c.values[3], 0);
        assert_eq!(c.values[4], 1);
        for s in [
            "prev 1 0 0 1 0 0 0 0 0 0",
            "next 1",
            "next 1 0 0 0 1 0 0 0 0 0 trailing",
            "next 1 0 0 raw 1 0 0 0 0 0",
        ] {
            let mut out = String::new();
            snapshot(s, "next", &mut out);
            assert!(out.is_empty());
        }
        let mut out = String::new();
        snapshot("next 1 0 0 0 1 0 0 0 0 0", "next", &mut out);
        assert!(out.contains("tbt_primary.cp_ok=1\n"));
        assert!(!out.contains("next"));
    }
}
