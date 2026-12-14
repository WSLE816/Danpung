// SPDX-License-Identifier: GPL-3.0-or-later
//! The existing projection owner is the only caller. One synchronous turn, no queue,
//! no replay and no vehicle output from the diagnostic tap. Stock navigation never enters.
use super::{
    identity::Identities,
    platform::{self, BinderChild, PollFd, IN},
    storage,
    tbt_wire::{header, receive},
};
use d_climate_wire::CallerRole;
use std::{
    fs,
    io::{self, Write},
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
// Last post-submit ambiguity only. No turn, route, location or process ID.
const LAST_KEYS: [&str; 5] = [
    "unknown_src",
    "unknown_clear",
    "unknown_stage",
    "unknown_up_cs",
    "unknown_elapsed_ms",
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
    values: [u64; 10],
    last: Option<[u64; 5]>,
    saved: Option<Instant>,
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

impl Counts {
    fn record(&mut self, session: String, index: usize) {
        if self.session.as_ref() != Some(&session) {
            self.values.fill(0);
            self.last = None;
            self.session = Some(session);
            self.saved = None;
        }
        self.values[index] = self.values[index].saturating_add(1);
    }
    fn uncertain(&mut self, source: usize, clear: bool, why: Failure, elapsed: Duration) {
        let Some(key) = session_key() else { return };
        self.record(key, 7);
        self.last = Some([
            if source == 3 { 1 } else { 2 },
            u64::from(clear),
            why as u64,
            uptime_cs(&crate::ctl::up_raw()),
            elapsed.as_millis().min(u64::MAX as u128) as u64,
        ]);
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
        self.saved = Some(Instant::now());
        let Some(mut text) = session_key() else {
            return;
        };
        if self.session.as_ref() != Some(&text) {
            return;
        }
        for v in self
            .values
            .into_iter()
            .chain(self.last.into_iter().flatten())
        {
            text.push_str(&format!(" {v}"));
        }
        let _ = storage::atomic(
            &crate::path(CONTROL).join("d_tbt.primary"),
            text.as_bytes(),
            0o600,
        );
    }
}
pub(crate) fn summary(out: &mut String) {
    let file = crate::path(CONTROL).join("d_tbt.primary");
    if !file
        .symlink_metadata()
        .is_ok_and(|m| m.is_file() && m.len() <= 384)
    {
        return;
    }
    if let (Some(key), Ok(text)) = (session_key(), fs::read_to_string(file)) {
        snapshot(&text, &key, out);
    }
}
fn snapshot(text: &str, boot: &str, out: &mut String) {
    let mut fields = text.split_ascii_whitespace();
    if boot.is_empty() || fields.next() != Some(boot) {
        return;
    }
    // Accept a previously recorded v1 row without attributing a new failure to it.
    let has_last = match fields.clone().count() {
        n if n == KEYS.len() => false,
        n if n == KEYS.len() + LAST_KEYS.len() => true,
        _ => return,
    };
    let mut row = String::from("tbt_primary.v=1\n");
    let mut unknown = 0;
    for key in KEYS {
        let Some(value) = fields.next().and_then(|s| s.parse::<u64>().ok()) else {
            return;
        };
        if key == "unknown" {
            unknown = value;
        }
        row.push_str(&format!("tbt_primary.{key}={value}\n"));
    }
    if has_last {
        if unknown == 0 {
            return;
        }
        for (key, bounds) in
            LAST_KEYS
                .into_iter()
                .zip([1..=2, 0..=1, 1..=7, 0..=u64::MAX, 0..=u64::MAX])
        {
            let Some(value) = fields.next().and_then(|s| s.parse::<u64>().ok()) else {
                return;
            };
            if !bounds.contains(&value) {
                return;
            }
            row.push_str(&format!("tbt_primary.{key}={value}\n"));
        }
    }
    if fields.next().is_none() {
        out.push_str(&row);
    }
}

struct Writer {
    fd: UnixStream,
    _child: BinderChild,
    seq: u32,
    expires: Instant,
}
impl Writer {
    fn start(stop: &AtomicBool) -> io::Result<Self> {
        let (child, fd) = BinderChild::spawn_primary()?;
        let mut hello = [0; 16];
        receive(&fd, &mut hello, 5000, stop)?;
        // A shadow child (caps=63) can never acknowledge real delivery.
        if hello != header(0, 0, 0, 0, CAPS) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(Self {
            fd,
            _child: child,
            seq: 0,
            expires: Instant::now() + IDLE,
        })
    }
    fn issue(&mut self, body: &[u8; 36], stop: &AtomicBool) -> Result<u8, Failure> {
        self.seq = self.seq.wrapping_add(1).max(1);
        self.expires = Instant::now() + IDLE;
        issue(&self.fd, self.seq, body, stop)
    }
}
fn issue(mut fd: &UnixStream, seq: u32, body: &[u8; 36], stop: &AtomicBool) -> Result<u8, Failure> {
    let mut req = [0; 52];
    req[..16].copy_from_slice(&header(1, 0, 36, seq, 0));
    req[16..].copy_from_slice(body);
    // A short write, timeout, corrupt response or child death is indeterminate.
    // Never replay it on the OEM path.
    fd.write_all(&req).map_err(|_| Failure::Write)?;
    let mut resp = [0; 20];
    receive(fd, &mut resp, 35, stop).map_err(|e| match e.kind() {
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
                    .as_millis() as i32,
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
        if fds[2].revents != 0 || writer.as_ref().is_some_and(|w| Instant::now() >= w.expires) {
            writer.take();
            counters.bump(9);
            if fds[2].revents != 0 {
                retry = Instant::now() + RETRY;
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
        let Some(active) = writer.as_mut() else {
            // Release the first event immediately to the OEM sender. Only a later
            // request can see DTR1 once the dedicated service is actually ready.
            drop(client);
            if Instant::now() >= retry {
                writer = Writer::start(stop).ok();
                if writer.is_some() {
                    counters.bump(0);
                } else {
                    retry = Instant::now() + RETRY;
                    counters.bump(8);
                }
            }
            counters.bump(1);
            continue;
        };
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
        if !enabled() || stop.load(Ordering::Acquire) {
            let _ = client.write_all(&[2]);
            break;
        }
        let mut body = [0; 36];
        body.copy_from_slice(&frame[4..]);
        let submitted = Instant::now();
        let reply = active.issue(&body, stop);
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
    use std::io::Read;
    #[test]
    fn last_unknown_has_no_payload_and_never_leaks_across_recordings() {
        let mut c = Counts::default();
        c.record("last".into(), 7);
        c.last = Some([2, 1, 2, 12345, 35]);
        c.record("new".into(), 3);
        assert!(c.last.is_none());
        assert_eq!(uptime_cs("123.45"), 12345);
        assert_eq!(uptime_cs("1.2"), 0);
        assert_eq!(uptime_cs("bad"), 0);
        for (n, tail, valid) in [
            (1, "2 1 2 12345 35", true),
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
            let reply = issue(&a, 1, &body, &cancel);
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
            issue(&a, 1, &CLEAR, &AtomicBool::new(false)),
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
        assert_eq!(issue(&a, 1, &CLEAR, &stop), Err(Failure::Cancelled));
        stop.store(false, Ordering::Release);
        b.shutdown(std::net::Shutdown::Write).unwrap();
        assert_eq!(issue(&a, 2, &CLEAR, &stop), Err(Failure::Read));
        drop(b);
        assert_eq!(issue(&a, 3, &CLEAR, &stop), Err(Failure::Write));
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
