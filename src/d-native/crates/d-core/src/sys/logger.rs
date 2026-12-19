// SPDX-License-Identifier: GPL-3.0-or-later
//! KitKat logger_entry v1/v2. 한 커널 레코드에 대한 쓰기는 한 번의 writev로 끝낸다.
use super::tz::Zone;
use std::fs::{self, File, OpenOptions};
use std::io::{self, IoSlice, Read, Write};
use std::os::fd::{AsRawFd, OwnedFd};
use std::os::unix::{
    fs::{FileTypeExt, OpenOptionsExt},
    net::{UnixDatagram, UnixStream},
};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const NONBLOCK: i32 = 0o4000;
const CLOEXEC: i32 = 0o2000000;
const MAX_PAYLOAD: usize = 4076;
const RINGS: [&str; 2] = ["main", "system"];

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RingId {
    Main,
    System,
}

const IDS: [RingId; 2] = [RingId::Main, RingId::System];
const WATERMARK: Duration = Duration::from_millis(10);

#[cfg(test)]
pub use crate::logd::{BASIC_TAG_SPEC as BASIC_TAGS, DETAIL_TAG_SPEC as DETAIL_TAGS};

fn path(ring: &str) -> PathBuf {
    std::env::var_os("DANPUNG_DEV_LOG_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| crate::path("/dev/log"))
        .join(ring)
}

fn marker(ring: &str, tag: &str, message: &str, binary_replay: bool) -> io::Result<()> {
    let payload_len = 3 + tag.len() + message.len();
    if payload_len > MAX_PAYLOAD || message.as_bytes().contains(&0) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let path = path(ring);
    let kind = fs::metadata(&path)?.file_type();
    // A regular recording may end halfway through its last v1/v2 frame.
    // Appending an epoch there would supply bytes for that old frame and
    // corrupt the following boundary. Kernel devices publish whole frames.
    if binary_replay && kind.is_file() {
        let mut replay = Ring::new(File::open(&path)?);
        loop {
            replay.fill_head()?;
            let Some((frame, _)) = replay.frame()? else {
                break;
            };
            replay.cursor += frame.len();
        }
        if replay.cursor != replay.data.len() {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
    }
    let mut file = if kind.is_socket() {
        let socket = UnixDatagram::unbound()?;
        let fd: OwnedFd = if socket.connect(&path).is_ok() {
            socket.set_nonblocking(true)?;
            socket.into()
        } else {
            let stream = UnixStream::connect(&path)?;
            stream.set_nonblocking(true)?;
            stream.into()
        };
        File::from(fd)
    } else {
        OpenOptions::new()
            .write(true)
            .append(kind.is_file())
            .custom_flags(CLOEXEC | NONBLOCK)
            .open(path)?
    };
    // 일반 파일/FIFO로 직접 읽기를 재생할 때만 커널이 붙이는 logger_entry를 모사한다.
    // 소켓 에뮬레이터는 장치와 같은 payload를 받아 자체적으로 기록 시각을 지정한다.
    let mut header = [0; 20];
    let mock = binary_replay
        && std::env::var_os("DANPUNG_DEV_LOG_DIR").is_some()
        && (kind.is_file() || kind.is_fifo());
    if mock {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_err(io::Error::other)?;
        header[..2].copy_from_slice(&(payload_len as u16).to_le_bytes());
        header[4..8].copy_from_slice(&std::process::id().to_le_bytes());
        header[8..12].copy_from_slice(&std::process::id().to_le_bytes());
        header[12..16].copy_from_slice(&(now.as_secs() as i32).to_le_bytes());
        header[16..20].copy_from_slice(&now.subsec_nanos().to_le_bytes());
    }
    let slices = [
        IoSlice::new(&header),
        IoSlice::new(&[4]),
        IoSlice::new(tag.as_bytes()),
        IoSlice::new(&[0]),
        IoSlice::new(message.as_bytes()),
        IoSlice::new(&[0]),
    ];
    loop {
        match file.write_vectored(&slices[usize::from(!mock)..]) {
            Ok(n) if n == payload_len + if mock { 20 } else { 0 } => return Ok(()),
            Ok(_) => return Err(io::ErrorKind::WriteZero.into()),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
}

pub fn epoch(args: &[String]) -> i32 {
    let [token] = args else { return 64 };
    if token.is_empty() {
        return 64;
    }
    let writes = RINGS.map(|name| marker(name, "DanpungLogEpoch", token, false));
    i32::from(writes.iter().any(Result::is_err))
}

pub fn native_epoch(message: &str, binary_replay: bool) -> io::Result<()> {
    marker("main", "DanpungNativeEpoch", message, binary_replay)
}

pub fn incident_epoch(message: &str) -> io::Result<()> {
    marker("system", "DanpungErrorEpoch", message, true)
}

pub fn log_epoch(main_token: &str, system_token: &str) -> io::Result<()> {
    let main = marker("main", "DanpungLogEpoch", main_token, true);
    let system = marker("system", "DanpungLogEpoch", system_token, true);
    main.and(system)
}

#[repr(C)]
struct PollFd {
    fd: i32,
    events: i16,
    revents: i16,
}
fn wait_readable(fds: &mut [PollFd; 2], timeout: i32) -> io::Result<()> {
    // SAFETY: poll receives both writable repr(C) descriptors for this wait.
    if unsafe { poll(fds.as_mut_ptr(), fds.len(), timeout) } < 0 {
        let err = io::Error::last_os_error();
        if err.kind() != io::ErrorKind::Interrupted {
            return Err(err);
        }
    }
    Ok(())
}
extern "C" {
    fn poll(fds: *mut PollFd, n: usize, ms: i32) -> i32;
    fn fcntl(fd: i32, cmd: i32, ...) -> i32;
    fn ioctl(fd: i32, request: std::ffi::c_ulong, ...) -> i32;
}

struct Ring {
    file: File,
    data: Vec<u8>,
    cursor: usize,
    eof: bool,
}

#[derive(Clone, Copy)]
pub struct Entry<'a> {
    pub ring: RingId,
    pub sec: i32,
    pub nsec: u32,
    pub pid: i32,
    pub tid: i32,
    pub priority: u8,
    pub tag: &'a [u8],
    pub message: &'a [u8],
}

impl Entry<'_> {
    #[cfg(test)]
    pub fn allowed(&self, tags: &[(&str, u8)]) -> bool {
        if self.tag == b"DanpungLogEpoch" {
            return self.priority >= 4;
        }

        tags.iter()
            .any(|&(tag, level)| self.priority >= level && self.tag == tag.as_bytes())
    }

    pub fn threadtime(&self, zone: &Zone) -> Vec<u8> {
        let (date, clock) = zone.stamp(self.sec, self.nsec);
        let level = b"??VDIWEFS"
            .get(self.priority as usize)
            .copied()
            .unwrap_or(b'?');
        let mut prefix = format!(
            "{date} {clock} {:5} {:5} {} ",
            self.pid, self.tid, level as char
        )
        .into_bytes();
        prefix.extend_from_slice(self.tag);
        prefix.resize(prefix.len() + 8usize.saturating_sub(self.tag.len()), b' ');
        prefix.extend_from_slice(b": ");
        let mut out = Vec::new();
        for part in self.message.split_inclusive(|&b| b == b'\n') {
            out.extend_from_slice(&prefix);
            out.extend_from_slice(part.strip_suffix(b"\n").unwrap_or(part));
            out.push(b'\n');
        }
        out
    }
}

impl Ring {
    fn open(name: &str) -> io::Result<Self> {
        let path = path(name);
        let file = if fs::metadata(&path)?.file_type().is_socket() {
            let stream = UnixStream::connect(path)?;
            stream.set_nonblocking(true)?;
            File::from(OwnedFd::from(stream))
        } else {
            OpenOptions::new()
                .read(true)
                .custom_flags(CLOEXEC | NONBLOCK)
                .open(path)?
        };
        Ok(Self::new(file))
    }

    fn new(file: File) -> Self {
        Self {
            file,
            data: Vec::with_capacity(8192),
            cursor: 0,
            eof: false,
        }
    }

    fn frame(&self) -> io::Result<Option<(&[u8], usize)>> {
        let rest = self
            .data
            .get(self.cursor..)
            .ok_or(io::ErrorKind::InvalidData)?;
        let Some(&[lo, hi, h0, h1]) = rest.first_chunk() else {
            return Ok(None);
        };
        let n = usize::from(u16::from_le_bytes([lo, hi]));
        let header = match u16::from_le_bytes([h0, h1]) {
            0 | 20 => 20,
            24 => 24,
            _ => return Err(io::ErrorKind::InvalidData.into()),
        };
        if n > MAX_PAYLOAD {
            return Err(io::ErrorKind::InvalidData.into());
        }
        Ok(rest.get(..header + n).map(|frame| (frame, header)))
    }

    // 프레임 조각을 주는 logcat 파이프와 레코드 단위 장치 양쪽에서 한 머리만 확보한다.
    fn fill_head(&mut self) -> io::Result<()> {
        let mut budget = usize::MAX;
        self.fill_head_limited(&mut budget)
    }

    fn fill_head_limited(&mut self, budget: &mut usize) -> io::Result<()> {
        if self.eof || self.frame()?.is_some() {
            return Ok(());
        }
        self.data.drain(..self.cursor);
        self.cursor = 0;
        let mut buf = [0; 8192];
        while *budget > 0 && self.frame()?.is_none() {
            let want = buf.len().min(*budget);
            match self.file.read(&mut buf[..want]) {
                Ok(0) => {
                    self.eof = true;
                    break;
                }
                Ok(n) => {
                    *budget -= n;
                    self.data.extend_from_slice(&buf[..n]);
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => break,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }
}

fn int(bytes: &[u8], pos: usize) -> Option<i32> {
    Some(i32::from_le_bytes(*bytes.get(pos..)?.first_chunk()?))
}

pub struct Readers([Ring; 2]);

fn decode(frame: &[u8], header: usize, ring: RingId) -> Option<Entry<'_>> {
    if !matches!(header, 20 | 24) {
        return None;
    }
    let (&priority, body) = frame.get(header..)?.split_first()?;
    let end = body.iter().position(|&b| b == 0)?;
    let (tag, rest) = body.split_at_checked(end)?;
    let msg = rest.strip_prefix(&[0])?;
    // KitKat liblog는 커널에서 잘린 문자열의 마지막 바이트를 NUL로 덮는다.
    let msg_end = msg
        .iter()
        .position(|&b| b == 0)
        .or_else(|| msg.len().checked_sub(1))?;
    let nsec = int(frame, 16)?;
    if !(0..1_000_000_000).contains(&nsec) || !(2..=8).contains(&priority) {
        return None;
    }
    Some(Entry {
        ring,
        sec: int(frame, 12)?,
        nsec: nsec as u32,
        pid: int(frame, 4)?,
        tid: int(frame, 8)?,
        priority,
        tag,
        message: msg.get(..msg_end)?,
    })
}

fn watermark_wait(sec: i32, ns: i32, now: SystemTime) -> Duration {
    let now_ns = match now.duration_since(UNIX_EPOCH) {
        Ok(d) => d.as_nanos() as i128,
        Err(e) => -(e.duration().as_nanos() as i128),
    };
    let stamp = i128::from(sec) * 1_000_000_000 + i128::from(ns);
    let width = WATERMARK.as_nanos() as i128;
    Duration::from_nanos((stamp + width - now_ns).clamp(0, width) as u64)
}

fn probe_records(mut readers: Readers) -> io::Result<()> {
    for (ring, id) in readers.0.iter_mut().zip(IDS) {
        ring.fill_head()?;
        let entry = ring.frame()?.and_then(|(f, h)| decode(f, h, id));
        if entry.is_none() {
            return Err(io::ErrorKind::InvalidData.into());
        }
    }
    Ok(())
}

pub fn probe() -> i32 {
    match Readers::open().and_then(probe_records) {
        Ok(()) => 0,
        Err(_) => 2,
    }
}

impl Readers {
    pub fn open() -> io::Result<Self> {
        Ok(Self([Ring::open("main")?, Ring::open("system")?]))
    }

    pub fn from_files(main: File, system: File) -> io::Result<Self> {
        for file in [&main, &system] {
            let fd = file.as_raw_fd();
            // SAFETY: both files own live descriptors. F_GETFL takes no extra
            // argument, while F_SETFL accepts the existing flags plus O_NONBLOCK.
            let failed = unsafe {
                let flags = fcntl(fd, 3);
                flags == -1 || fcntl(fd, 4, flags | NONBLOCK) == -1
            };
            if failed {
                return Err(io::Error::last_os_error());
            }
        }
        Ok(Self([Ring::new(main), Ring::new(system)]))
    }

    pub fn run(&mut self, consume: impl FnMut(Entry<'_>)) -> io::Result<()> {
        // The standalone health process exits on a signal. With no stop
        // flag to inspect it can sleep until a real event arrives.
        self.merge(None, false, consume, |_| {}, wait_readable)
    }

    pub fn run_until(
        &mut self,
        stop: &AtomicBool,
        consume: impl FnMut(Entry<'_>),
        health: impl FnMut(Entry<'_>),
    ) -> io::Result<()> {
        self.merge(Some(stop), false, consume, health, wait_readable)
    }

    pub fn run_pipe_until(
        &mut self,
        stop: &AtomicBool,
        consume: impl FnMut(Entry<'_>),
        health: impl FnMut(Entry<'_>),
    ) -> io::Result<()> {
        self.merge(Some(stop), true, consume, health, wait_readable)
    }

    fn merge(
        &mut self,
        stop: Option<&AtomicBool>,
        pipe: bool,
        mut consume: impl FnMut(Entry<'_>),
        mut health: impl FnMut(Entry<'_>),
        mut wait_readable: impl FnMut(&mut [PollFd; 2], i32) -> io::Result<()>,
    ) -> io::Result<()> {
        let mut deadline = None;
        let mut pipe_bytes = None;
        loop {
            let stopping = stop.is_some_and(|stop| stop.load(Ordering::Acquire));
            // logcat 파이프에 이미 쓰인 바이트 수를 한 번만 고정한다. 계속 쓰는
            // 자식이 있어도 이 경계를 넘겨 읽지 않으며 두 링의 헤드는 끝까지 합친다.
            if stopping && pipe && pipe_bytes.is_none() {
                let mut counts = [0; 2];
                for (ring, count) in self.0.iter().zip(&mut counts) {
                    let mut available = 0i32;
                    // SAFETY: FIONREAD writes one int into the local buffer for this open fd.
                    if unsafe { ioctl(ring.file.as_raw_fd(), 0x541b, &mut available) } < 0 {
                        return Err(io::Error::last_os_error());
                    }
                    *count = available.max(0) as usize;
                }
                pipe_bytes = Some(counts);
            }
            let mut heads = [None; 2];
            let mut fds = self.0.each_ref().map(|_| PollFd {
                fd: -1,
                events: 1,
                revents: 0,
            });
            for (index, ((ring, head), fd)) in
                self.0.iter_mut().zip(&mut heads).zip(&mut fds).enumerate()
            {
                if let Some(counts) = &mut pipe_bytes {
                    let budget = counts.get_mut(index).ok_or(io::ErrorKind::InvalidData)?;
                    ring.fill_head_limited(budget)?;
                } else if !stopping {
                    ring.fill_head()?;
                }
                if let Some((f, _)) = ring.frame()? {
                    let sec = int(f, 12).ok_or(io::ErrorKind::InvalidData)?;
                    let ns = int(f, 16).ok_or(io::ErrorKind::InvalidData)?;
                    *head = Some((sec, ns, index));
                } else if !ring.eof && !stopping {
                    fd.fd = ring.file.as_raw_fd();
                }
            }
            // Only a supervised log pump needs timed stop checks. A queued
            // record below still has its bounded two-ring ordering deadline.
            let mut timeout = if stop.is_some() { 50 } else { -1 };
            if let Some((sec, ns, index)) = heads.into_iter().flatten().min() {
                let mut wait = Duration::ZERO;
                // A ready ring has no fd to poll. Only the other ring can still
                // need a wait. The original (sec, ns, ring) tie-break is unchanged.
                if fds.iter().any(|fd| fd.fd >= 0) {
                    let remaining = watermark_wait(sec, ns, SystemTime::now());
                    // 실시간 시계가 역행하거나 미래 시각을 받아도 동일 머리는 최대 10 ms만 보류한다.
                    let limit = deadline.get_or_insert_with(|| Instant::now() + remaining);
                    wait = remaining.min(limit.saturating_duration_since(Instant::now()));
                }
                if wait.is_zero() {
                    let ring = self.0.get_mut(index).ok_or(io::ErrorKind::InvalidData)?;
                    let id = *IDS.get(index).ok_or(io::ErrorKind::InvalidData)?;
                    if let Some((frame, header)) = ring.frame()? {
                        if let Some(entry) = decode(frame, header, id) {
                            if matches!(
                                entry.tag,
                                b"linker"
                                    | b"AndroidRuntime"
                                    | b"libc"
                                    | b"dalvikvm"
                                    | b"DanpungNative"
                                    | b"DanpungNativeEpoch"
                                    | b"EV6AAC"
                            ) {
                                health(entry);
                            }
                            consume(entry);
                        }
                        ring.cursor += frame.len();
                    }
                    deadline = None;
                    continue;
                }
                timeout = wait.as_nanos().div_ceil(1_000_000) as i32;
            } else if fds.iter().all(|fd| fd.fd < 0) {
                return Ok(());
            }
            wait_readable(&mut fds, timeout)?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Shutdown;
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(prefix: &str) -> Self {
            static SEQ: AtomicUsize = AtomicUsize::new(0);
            let dir = std::env::temp_dir().join(format!(
                "danpung-{prefix}-{}-{}",
                std::process::id(),
                SEQ.fetch_add(1, Ordering::Relaxed)
            ));
            fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn record(header: u16, sec: i32, tag: &str, message: &str) -> Vec<u8> {
        let mut payload = Vec::with_capacity(3 + tag.len() + message.len());
        payload.push(6);
        payload.extend_from_slice(tag.as_bytes());
        payload.push(0);
        payload.extend_from_slice(message.as_bytes());
        payload.push(0);
        let mut out =
            Vec::with_capacity(usize::from(if header == 24 { 24u16 } else { 20 }) + payload.len());
        out.extend_from_slice(&(payload.len() as u16).to_le_bytes());
        out.extend_from_slice(&header.to_le_bytes());
        out.extend_from_slice(&22i32.to_le_bytes());
        out.extend_from_slice(&33i32.to_le_bytes());
        out.extend_from_slice(&sec.to_le_bytes());
        out.extend_from_slice(&123_000_000i32.to_le_bytes());
        if header == 24 {
            out.extend_from_slice(&1000u32.to_le_bytes());
        }
        out.extend_from_slice(&payload);
        out
    }

    fn ring_from_file(path: &std::path::Path) -> Ring {
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(CLOEXEC | NONBLOCK)
            .open(path)
            .unwrap();
        Ring {
            file,
            data: Vec::with_capacity(8192),
            cursor: 0,
            eof: false,
        }
    }

    fn streams() -> (Readers, UnixStream, UnixStream) {
        let (main, main_writer) = UnixStream::pair().unwrap();
        let (system, system_writer) = UnixStream::pair().unwrap();
        (
            Readers::from_files(
                File::from(OwnedFd::from(main)),
                File::from(OwnedFd::from(system)),
            )
            .unwrap(),
            main_writer,
            system_writer,
        )
    }

    #[test]
    fn corrupt_header_or_missing_bytes_cannot_create_an_entry() {
        let frame = record(20, 123, "linker", "message");
        for header in [0, 1, 4, 19, 21, usize::MAX] {
            assert!(decode(&frame, header, RingId::Main).is_none());
        }
        for n in 0..=20 {
            assert!(decode(&frame[..n], 20, RingId::System).is_none());
        }
        let entry = decode(&frame, 20, RingId::Main).unwrap();
        assert_eq!((entry.sec, entry.message), (123, b"message".as_slice()));
    }

    #[test]
    fn watermark_boundaries_across_seconds_and_future_clock() {
        let now = UNIX_EPOCH + Duration::new(80, 5_000_000);
        assert_eq!(watermark_wait(79, 995_000_000, now), Duration::ZERO);
        assert_eq!(
            watermark_wait(79, 996_500_000, now),
            Duration::from_micros(1500)
        );
        assert_eq!(watermark_wait(80, 5_000_000, now), WATERMARK);
        assert_eq!(watermark_wait(81, 0, now), WATERMARK);
    }

    #[test]
    fn sorted_merge_survives_read_boundaries_and_ties_without_loss() {
        let dir = TempDir::new("logger-merge");
        let mut expected = Vec::new();
        for (i, name) in RINGS.iter().enumerate() {
            let mut out = File::create(dir.0.join(name)).unwrap();
            for n in 0..1200u32 {
                let sec = 100 + n as i32 / 100;
                let ns = (n % 100) * 10_000_000 + if n % 2 == 0 { 0 } else { i as u32 };
                let mut frame = record(if i == 0 { 0 } else { 24 }, sec, "linker", "message");
                frame[16..20].copy_from_slice(&ns.to_le_bytes());
                out.write_all(&frame).unwrap();
                expected.push((sec, ns, i));
            }
        }
        expected.sort_unstable();
        let mut readers = Readers(RINGS.map(|name| ring_from_file(&dir.0.join(name))));
        let mut seen = Vec::new();
        readers
            .run(|e| seen.push((e.sec, e.nsec, usize::from(e.ring == RingId::System))))
            .unwrap();
        assert_eq!(seen, expected);
    }

    #[test]
    fn idle_health_waits_without_a_timer_but_log_pump_checks_stop() {
        for supervised in [false, true] {
            let (mut readers, main, system) = streams();
            // A concurrent child can hold another reference until exec.
            // Keep such a reference alive to exercise the same boundary.
            let _other = main.try_clone().unwrap();
            let stop = AtomicBool::new(false);
            let mut calls = 0;
            readers
                .merge(
                    supervised.then_some(&stop),
                    false,
                    |_| panic!("unexpected row"),
                    |_| {},
                    |fds, ms| {
                        assert_eq!(ms, if supervised { 50 } else { -1 });
                        calls += 1;
                        assert_eq!(calls, 1);
                        main.shutdown(std::net::Shutdown::Write)?;
                        system.shutdown(std::net::Shutdown::Write)?;
                        wait_readable(fds, ms)
                    },
                )
                .unwrap();
            assert_eq!(calls, 1);
        }
    }

    #[test]
    fn live_eagain_waits_for_older_peer_then_flushes_without_peer_eof() {
        let (mut readers, mut main, mut system) = streams();
        // 첫 EAGAIN 바로 뒤에 피어를 깨워 운영체제의 시험 스레드 스케줄링과 독립적으로 재현한다.
        let main_frame = record(0, i32::MAX, "linker", "main");
        let mut peer_frame = record(24, i32::MAX, "AndroidRuntime", "system");
        peer_frame[16..20].copy_from_slice(&122_999_999i32.to_le_bytes());
        main.write_all(&main_frame).unwrap();
        let mut injected = false;
        let stop = AtomicBool::new(false);
        let mut seen = Vec::new();
        let mut notices = Vec::new();
        readers
            .merge(
                Some(&stop),
                false,
                |e| {
                    seen.push(e.ring);
                    if seen.len() == 2 {
                        stop.store(true, Ordering::Release);
                    }
                },
                |e| notices.push(e.ring),
                |fds, ms| {
                    assert!((1..=10).contains(&ms));
                    if !injected {
                        assert_eq!(fds[0].fd, -1);
                        assert!(fds[1].fd >= 0);
                        system.write_all(&peer_frame)?;
                        injected = true;
                    }
                    wait_readable(fds, ms)
                },
            )
            .unwrap();
        assert_eq!(seen, [RingId::System, RingId::Main]);
        assert_eq!(seen, notices);
        assert!(injected);
    }

    #[test]
    fn stopped_reader_drains_only_buffered_frames_in_order() {
        let (mut readers, mut main, system) = streams();
        for (index, ring) in readers.0.iter_mut().enumerate() {
            ring.data = record(0, 42, "DanpungLogEpoch", "first");
            ring.data
                .extend(record(24, 43 + index as i32, "EV6AAC", "next"));
        }
        main.write_all(&record(24, 100, "linker", "still in kernel"))
            .unwrap();
        let mut order = Vec::new();
        readers
            .run_until(
                &AtomicBool::new(true),
                |e| order.push((e.sec, e.ring)),
                |_| {},
            )
            .unwrap();
        assert_eq!(
            order,
            [
                (42, RingId::Main),
                (42, RingId::System),
                (43, RingId::Main),
                (44, RingId::System)
            ]
        );
        drop(system);
    }

    #[test]
    fn pipe_stop_keeps_queued_bytes_and_excludes_later_writes() {
        let (mut readers, mut main, mut system) = streams();
        main.write_all(&record(0, 2, "linker", "first")).unwrap();
        system.write_all(&record(24, 3, "libc", "second")).unwrap();
        let mut seen = Vec::new();
        readers
            .run_pipe_until(
                &AtomicBool::new(true),
                |e| {
                    seen.push(e.sec);
                    main.write_all(&record(0, 4, "linker", "after stop"))
                        .unwrap();
                },
                |_| {},
            )
            .unwrap();
        assert_eq!(seen, [2, 3]);
    }

    #[test]
    fn probe_requires_complete_valid_records_in_each_ring() {
        let dir = TempDir::new("logger-probe");
        let main = dir.0.join("main");
        let system = dir.0.join("system");
        let check = || probe_records(Readers([ring_from_file(&main), ring_from_file(&system)]));
        let v1 = record(0, 10, "DanpungLogEpoch", "test");
        fs::write(&main, &v1).unwrap();
        for header in [0, 20, 24] {
            fs::write(&system, record(header, 11, "libc", "message")).unwrap();
            assert!(check().is_ok());
        }
        let mut bad_nsec = v1.clone();
        bad_nsec[16..20].copy_from_slice(&1_000_000_000u32.to_le_bytes());
        let mut bad_abi = v1.clone();
        bad_abi[2..4].copy_from_slice(&28u16.to_le_bytes());
        let mut missing_tag_end = v1.clone();
        missing_tag_end[21..].fill(b'x');
        for invalid in [
            &[][..],
            &v1[..19],
            &v1[..v1.len() - 1],
            &bad_nsec,
            &bad_abi,
            &missing_tag_end,
        ] {
            fs::write(&system, invalid).unwrap();
            assert!(check().is_err());
            fs::write(&main, invalid).unwrap();
            fs::write(&system, &v1).unwrap();
            assert!(check().is_err());
            fs::write(&main, &v1).unwrap();
        }
    }

    #[test]
    fn threadtime_is_byte_compatible_with_both_shell_filters() {
        let zone = Zone::load(&TempDir::new("logger-zone").0.join("missing"), "Asia/Seoul");
        let entry = Entry {
            ring: RingId::Main,
            sec: 0,
            nsec: 123_999_999,
            pid: 22,
            tid: 33,
            priority: 3,
            tag: b"iAP2",
            message: b"a\nb\xff\n",
        };
        assert!(entry.allowed(BASIC_TAGS));
        assert!(!Entry {
            priority: 2,
            ..entry
        }
        .allowed(BASIC_TAGS));
        assert!(Entry {
            priority: 2,
            ..entry
        }
        .allowed(DETAIL_TAGS));
        for table in [BASIC_TAGS, DETAIL_TAGS] {
            assert!(Entry {
                tag: b"DanpungLogEpoch",
                priority: 4,
                ..entry
            }
            .allowed(table));
            assert!(!Entry {
                tag: b"DanpungLogEpoch",
                priority: 3,
                ..entry
            }
            .allowed(table));
            assert!(!Entry {
                tag: b"unknown",
                priority: 7,
                ..entry
            }
            .allowed(table));
        }
        let output = entry.threadtime(&zone);
        assert_eq!(output, b"01-01 09:00:00.123    22    33 D iAP2    : a\n01-01 09:00:00.123    22    33 D iAP2    : b\xff\n");
        assert_eq!(&output[..18], b"01-01 09:00:00.123");
        assert!(output[19..].starts_with(b"   22    33 D"));
    }

    #[test]
    fn truncated_main_tail_at_eof_preserves_sibling_records() {
        let dir = TempDir::new("logger-trunc");
        let main_path = dir.0.join("main");
        let system_path = dir.0.join("system");

        let main_full = record(24, 80, "linker", "dlopen failed libautoreceiver_infobank");
        let sys_first = record(24, 90, "linker", "dlopen failed libbluetooth_jni");
        let sys_second = record(0, 100, "linker", "cannot locate symbol libCarPlayCore");
        let mut system_bytes = Vec::new();
        system_bytes.extend_from_slice(&sys_first);
        system_bytes.extend_from_slice(&sys_second);
        fs::write(&system_path, &system_bytes).unwrap();

        let mut complete_plus_tail = record(20, 70, "linker", "dlopen failed libiap2");
        complete_plus_tail.extend_from_slice(&main_full[..main_full.len() - 1]);

        let cases: &[(&str, &[u8], &[&str])] = &[
            (
                "empty_0b",
                &[],
                &[
                    "dlopen failed libbluetooth_jni",
                    "cannot locate symbol libCarPlayCore",
                ],
            ),
            (
                "trunc_3b",
                &main_full[..3],
                &[
                    "dlopen failed libbluetooth_jni",
                    "cannot locate symbol libCarPlayCore",
                ],
            ),
            (
                "trunc_19b",
                &main_full[..19],
                &[
                    "dlopen failed libbluetooth_jni",
                    "cannot locate symbol libCarPlayCore",
                ],
            ),
            (
                "trunc_n_minus_1",
                &main_full[..main_full.len() - 1],
                &[
                    "dlopen failed libbluetooth_jni",
                    "cannot locate symbol libCarPlayCore",
                ],
            ),
            (
                "complete_plus_trunc",
                &complete_plus_tail,
                &[
                    "dlopen failed libiap2",
                    "dlopen failed libbluetooth_jni",
                    "cannot locate symbol libCarPlayCore",
                ],
            ),
        ];

        for &(label, main_bytes, expected) in cases {
            fs::write(&main_path, main_bytes).unwrap();
            let mut readers = Readers([ring_from_file(&main_path), ring_from_file(&system_path)]);
            let mut seen = Vec::new();
            readers
                .run(|entry| {
                    seen.push(String::from_utf8_lossy(entry.message).into_owned());
                })
                .unwrap_or_else(|e| panic!("{label}: unexpected error {e}"));
            assert_eq!(seen, expected, "case {label}");
        }
    }

    #[test]
    fn truncated_stream_eof_preserves_sibling_records() {
        let (main_r, mut main_w) = UnixStream::pair().unwrap();
        let (sys_r, mut sys_w) = UnixStream::pair().unwrap();
        main_r.set_nonblocking(true).unwrap();
        sys_r.set_nonblocking(true).unwrap();

        let main_full = record(24, 80, "linker", "dlopen failed libautoreceiver_infobank");
        main_w.write_all(&main_full[..19]).unwrap();
        main_w.shutdown(Shutdown::Write).unwrap();

        sys_w
            .write_all(&record(24, 90, "linker", "dlopen failed libbluetooth_jni"))
            .unwrap();
        sys_w
            .write_all(&record(
                0,
                100,
                "linker",
                "cannot locate symbol libCarPlayCore",
            ))
            .unwrap();
        sys_w.shutdown(Shutdown::Write).unwrap();

        let mut readers = Readers([
            Ring {
                file: File::from(OwnedFd::from(main_r)),
                data: Vec::with_capacity(8192),
                cursor: 0,
                eof: false,
            },
            Ring {
                file: File::from(OwnedFd::from(sys_r)),
                data: Vec::with_capacity(8192),
                cursor: 0,
                eof: false,
            },
        ]);
        let mut seen = Vec::new();
        readers
            .run(|entry| seen.push(String::from_utf8_lossy(entry.message).into_owned()))
            .unwrap();
        assert_eq!(
            seen,
            [
                "dlopen failed libbluetooth_jni",
                "cannot locate symbol libCarPlayCore"
            ]
        );
    }

    #[test]
    fn invalid_header_or_oversized_payload_still_fails() {
        let dir = TempDir::new("logger-invalid");
        let main_path = dir.0.join("main");
        let system_path = dir.0.join("system");
        fs::write(&system_path, []).unwrap();

        // Invalid header size (99)
        let mut bad_hdr = record(20, 10, "linker", "msg");
        bad_hdr[2..4].copy_from_slice(&99u16.to_le_bytes());
        fs::write(&main_path, &bad_hdr).unwrap();
        let mut readers = Readers([ring_from_file(&main_path), ring_from_file(&system_path)]);
        let err = readers.run(|_| {}).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::InvalidData);

        // Oversized payload (> MAX_PAYLOAD)
        let mut big_len = record(20, 10, "linker", "msg");
        big_len[0..2].copy_from_slice(&((MAX_PAYLOAD as u16) + 1).to_le_bytes());
        fs::write(&main_path, &big_len).unwrap();
        let mut readers = Readers([ring_from_file(&main_path), ring_from_file(&system_path)]);
        let err = readers.run(|_| {}).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::InvalidData);
    }
}
