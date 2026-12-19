// SPDX-License-Identifier: GPL-3.0-or-later
//! Optional, read-only cross-check. Only aggregate counters survive segment close.
//! No vehicle writer or route ownership in this process.
use super::atomic;
use crate::climate::{
    identity::Identities,
    platform::{self, BinderChild, PollFd, IN},
};
use d_climate_wire::CallerRole;
use d_common::{crc32, TBT_OBSERVER, TBT_SAMPLE_BYTES};
use std::io::{self, Write};
#[cfg(test)]
use std::io::Read;
use std::os::fd::AsRawFd;
use std::os::linux::net::SocketAddrExt;
use std::os::unix::net::{SocketAddr, UnixDatagram, UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use std::thread::{self, JoinHandle};
use crate::climate::tbt_wire::{header, receive};

const ALL: u32 = 63;
const BAD: io::ErrorKind = io::ErrorKind::InvalidData;

// Input from BasicFilter::tbt_line after TBTOUT field, range and source checks.
// Rounded diagnostics are NOT the original full-precision OEM arguments.
fn turn(row: &[u8]) -> Option<[u8; 37]> {
    let (_, body) = std::str::from_utf8(row)
        .ok()?
        .split_once(" tbtout v=1 seq=")?;
    let mut fields = body.split_ascii_whitespace().skip(1);
    let mut packet = [0; 37];
    packet[0] = fields.next()?.strip_prefix("path=")?.parse().ok()?;
    if !(1..=5).contains(&packet[0]) {
        return None;
    }
    for (i, dst) in packet[1..].as_chunks_mut::<4>().0.iter_mut().enumerate() {
        let x: i32 = fields.next()?.split_once('=')?.1.parse().ok()?;
        let word = match i {
            2 => (x as f32).to_le_bytes(),
            3 => (x as f32 / 10.0).to_le_bytes(),
            _ => x.to_le_bytes(),
        };
        *dst = word;
    }
    fields.next()?.strip_prefix("win=")?;
    Some(packet)
}

#[derive(Default)]
struct Stats {
    caps: u32,
    hello: bool,
    state: u64,
    position: u64,
    rejected: u64,
    denied: u64,
    turns: [u64; 5],
    replies: [u64; 3],
    failed: bool,
}
impl Stats {
    fn save(&self, path: &Path, lost: u64) {
        let [aa, cp, n3, n4, n5] = self.turns;
        let [ok, invalid, unavailable] = self.replies;
        let line = format!(
            "v=1 hello={} caps={} state={} position={} rejected={} denied={} aa={aa} cp={cp} stock3={n3} stock4={n4} stock5={n5} ok={ok} invalid={invalid} unavailable={unavailable} lost={lost} failed={} writes=0\n",
            self.hello as u8, self.caps, self.state, self.position, self.rejected,
            self.denied, self.failed as u8
        );
        let _ = atomic(path, line.as_bytes());
    }
}

pub(super) struct Shadow {
    worker: Option<(UnixDatagram, JoinHandle<Stats>)>,
    stop: Arc<AtomicBool>,
    path: PathBuf,
    lost: u64,
}
impl Shadow {
    pub(super) fn start(dir: &Path) -> Self {
        let stop = Arc::new(AtomicBool::new(false));
        let cancel = stop.clone();
        let spawn = || -> io::Result<_> {
            let (tx, rx) = UnixDatagram::pair()?;
            tx.set_nonblocking(true)?;
            rx.set_nonblocking(true)?;
            let handle = thread::Builder::new()
                .name("tbt-watch".into())
                .spawn(move || {
                    let mut stats = Stats::default();
                    stats.failed =
                        run(&rx, &cancel, &mut stats).is_err() && !cancel.load(Ordering::Acquire);
                    stats
                })?;
            Ok((tx, handle))
        };
        Self {
            worker: spawn().ok(),
            stop,
            path: dir.join("tbt-shadow.stats"),
            lost: 0,
        }
    }
    pub(super) fn offer(&mut self, row: &[u8]) {
        if let (Some((tx, _)), Some(packet)) = (&self.worker, turn(row)) {
            if tx.send(&packet).is_ok() {
                return;
            }
        }
        self.lost += 1;
    }
}
impl Drop for Shadow {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        let stats = self
            .worker
            .take()
            .and_then(|(tx, job)| {
                let _ = tx.send(&[]);
                job.join().ok()
            })
            .unwrap_or(Stats {
                failed: true,
                ..Stats::default()
            });
        stats.save(&self.path, self.lost);
    }
}

struct Bridge<'a> {
    fd: &'a UnixStream,
    stop: &'a AtomicBool,
    seq: u32,
    caps: u32,
}
impl<'a> Bridge<'a> {
    fn hello(fd: &'a UnixStream, stop: &'a AtomicBool) -> io::Result<Self> {
        let mut msg = [0; 16];
        receive(fd, &mut msg, 5000, stop)?;
        let caps = u32::from_le_bytes(*msg.last_chunk().ok_or(BAD)?);
        if caps > ALL || msg != header(0, if caps == ALL { 0 } else { 2 }, 0, 0, caps) {
            return Err(BAD.into());
        }
        Ok(Self {
            fd,
            stop,
            seq: 0,
            caps,
        })
    }
    fn check(&mut self, kind: u8, payload: &[u8], stats: &mut Stats) -> io::Result<()> {
        self.seq = self.seq.wrapping_add(1).max(1);
        let mut fd = self.fd;
        fd.write_all(&header(kind, 0, payload.len(), self.seq, 0))?;
        fd.write_all(payload)?;
        let mut reply = [0; 20];
        receive(fd, &mut reply, 350, self.stop)?;
        let status = reply[5];
        let needed = if kind == 7 { ALL } else { 1 };
        if status > 2
            || reply[..16] != header(kind | 128, status, 4, self.seq, self.caps)
            || reply[16..] != crc32(payload).to_le_bytes()
            || (status == 0 && self.caps & needed != needed)
        {
            return Err(BAD.into());
        }
        stats.replies[status as usize] += 1;
        Ok(())
    }
}

fn sample(msg: &[u8; TBT_SAMPLE_BYTES], stats: &mut Stats) -> bool {
    let read = |at: usize| Some(u32::from_le_bytes(*msg.get(at..)?.first_chunk()?));
    if msg.starts_with(b"DTN1") && read(4).is_some_and(|len| len <= 16384) {
        match read(8) {
            Some(0x8006) => {
                stats.state += 1;
                return true;
            }
            Some(0x8007) => {
                stats.position += 1;
                return true;
            }
            _ => {}
        }
    }
    stats.rejected += 1;
    false
}

fn run(rx: &UnixDatagram, stop: &AtomicBool, stats: &mut Stats) -> io::Result<()> {
    let listener = UnixListener::bind_addr(&SocketAddr::from_abstract_name(TBT_OBSERVER)?)?;
    listener.set_nonblocking(true)?;
    let identities = Identities::new();
    let (_child, fd) = BinderChild::spawn_tbt()?;
    let mut bridge = Bridge::hello(&fd, stop)?;
    stats.caps = bridge.caps;
    stats.hello = true;
    while !stop.load(Ordering::Acquire) {
        let mut poll = [
            PollFd::new(rx.as_raw_fd(), IN),
            PollFd::new(listener.as_raw_fd(), IN),
            PollFd::new(fd.as_raw_fd(), IN),
        ];
        if let Err(e) = platform::wait(&mut poll, -1) {
            if e.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(e);
        }
        if stop.load(Ordering::Acquire) {
            break;
        }
        if poll[2].revents != 0 {
            return Err(BAD.into());
        }
        if poll[0].revents != 0 {
            let mut frame = [0; 37];
            if rx.recv(&mut frame)? == frame.len() && (1..=5).contains(&frame[0]) {
                let counter = stats.turns.get_mut(usize::from(frame[0] - 1)).ok_or(BAD)?;
                *counter = counter.saturating_add(1);
                bridge.check(1, &frame[1..], stats)?;
            }
        }
        if poll[1].revents != 0 {
            let (input, cred) = platform::accept(&listener)?;
            if identities.verify(cred, CallerRole::Aa).is_err() {
                stats.denied += 1;
                continue;
            }
            let mut msg = [0; TBT_SAMPLE_BYTES];
            if receive(&input, &mut msg, 40, stop).is_err() {
                stats.rejected += 1;
            } else if sample(&msg, stats) {
                bridge.check(7, &msg[8..], stats)?;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn socket() -> (UnixStream, UnixStream) {
        let (a, b) = UnixStream::pair().unwrap();
        a.set_nonblocking(true).unwrap();
        (a, b)
    }
    #[test]
    fn turn_field_order_and_precision() {
        let p=turn(b"stocknavi tbtout v=1 seq=7 path=5 type=3 side=2 dir=90 d10=155 a5=9 a6=-1 unit=0 bar=21 err=-1 win=50").unwrap();
        assert_eq!(p[0], 5);
        let words: Vec<_> = p[1..]
            .as_chunks::<4>()
            .0.iter().copied().map(i32::from_le_bytes)
            .collect();
        assert_eq!(
            words,
            [
                3,
                2,
                90f32.to_bits() as i32,
                15.5f32.to_bits() as i32,
                9,
                -1,
                0,
                21,
                -1
            ]
        );
        assert!(turn(b"aa tbtout v=1 seq=1 path=1 type=3").is_none());
    }
    #[test]
    fn aa_accepts_only_supported_kind_and_limit() {
        let mut msg = [0; TBT_SAMPLE_BYTES];
        let mut stats = Stats::default();
        msg[..4].copy_from_slice(b"DTN0");
        msg[8..12].copy_from_slice(&32774u32.to_le_bytes());
        assert!(!sample(&msg, &mut stats));
        msg[..4].copy_from_slice(b"DTN1");
        for kind in [32774u32, 32775, 32776] {
            msg[8..12].copy_from_slice(&kind.to_le_bytes());
            assert_eq!(sample(&msg, &mut stats), kind != 32776);
        }
        msg[8..12].copy_from_slice(&32774u32.to_le_bytes());
        msg[4..8].copy_from_slice(&16385u32.to_le_bytes());
        assert!(!sample(&msg, &mut stats));
        assert_eq!((stats.state, stats.position, stats.rejected), (1, 1, 3));
    }
    #[test]
    fn verify_hello_crc_seq_and_absent_binder() {
        let stop = AtomicBool::new(false);
        for (caps, status, corrupt, seq, expected) in [
            (63, 0, 0, 1, true),
            (0, 2, 0, 1, true),
            (0, 0, 0, 1, false),
            (63, 1, 0, 1, true),
            (63, 0, 1, 1, false),
            (63, 0, 0, 2, false),
        ] {
            let (a, mut b) = socket();
            b.write_all(&header(0, if caps == ALL { 0 } else { 2 }, 0, 0, caps))
                .unwrap();
            let mut bridge = Bridge::hello(&a, &stop).unwrap();
            let mut stats = Stats::default();
            let payload = [7; 96];
            b.write_all(&header(135, status, 4, seq, caps)).unwrap();
            b.write_all(&(crc32(&payload) ^ corrupt).to_le_bytes())
                .unwrap();
            assert_eq!(bridge.check(7, &payload, &mut stats).is_ok(), expected);
            assert_eq!(stats.replies[status as usize], u64::from(expected));
            let mut req = [0; 112];
            b.read_exact(&mut req).unwrap();
            assert_eq!(req[..16], header(7, 0, 96, 1, 0));
            assert_eq!(req[16..], payload);
        }
    }
    #[test]
    fn invalid_hello_deadline_cancel_and_eof() {
        let stop = AtomicBool::new(false);
        let (a, mut b) = socket();
        b.write_all(&header(0, 0, 0, 0, 1)).unwrap();
        assert!(Bridge::hello(&a, &stop).is_err());
        assert_eq!(
            receive(&a, &mut [0], 2, &stop).unwrap_err().kind(),
            io::ErrorKind::TimedOut
        );
        stop.store(true, Ordering::Release);
        assert_eq!(
            receive(&a, &mut [0], 5000, &stop).unwrap_err().kind(),
            io::ErrorKind::Interrupted
        );
        stop.store(false, Ordering::Release);
        drop(b);
        assert!(Bridge::hello(&a, &stop).is_err());
    }
}
