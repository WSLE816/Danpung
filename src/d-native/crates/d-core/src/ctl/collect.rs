// SPDX-License-Identifier: GPL-3.0-or-later
//! USB 복사가 끝날 때까지 닫힌 원본 파일과 USB 디렉터리의 신원을 유지한다.
mod info;
use super::*;
use std::sync::atomic::{AtomicI32, Ordering};
use std::{
    borrow::Cow,
    cell::{Cell, RefCell},
    collections::BTreeMap,
    fs::File,
    io::{BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write},
    os::unix::{fs::MetadataExt, io::AsRawFd},
    rc::Rc,
    time::{Duration, Instant},
};

fn bad() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
static CANCELLED: AtomicI32 = AtomicI32::new(0);
extern "C" fn cancel(sig: i32) {
    CANCELLED.store(sig, Ordering::Relaxed);
}
fn interrupted() -> io::Result<()> {
    if CANCELLED.load(Ordering::Relaxed) == 0 {
        Ok(())
    } else {
        Err(io::ErrorKind::Interrupted.into())
    }
}
pub(super) fn clean(p: &Path) -> bool {
    !p.ancestors().any(Path::is_symlink)
}
fn safe_dir(p: &Path) -> bool {
    clean(p) && p.is_dir()
}
fn safe_text(p: &Path, max: usize) -> Option<String> {
    clean(p).then(|| read_app_record(p, max)).flatten()
}
fn open_file(p: &Path) -> io::Result<File> {
    if !clean(p) || !regular(p) {
        return Err(bad());
    }
    let f = fs::OpenOptions::new()
        .read(true)
        .custom_flags(NOFOLLOW | 0x800)
        .open(p)?;
    let opened = f.metadata()?;
    let named = fs::symlink_metadata(p)?;
    if !opened.is_file() || (opened.dev(), opened.ino()) != (named.dev(), named.ino()) {
        return Err(bad());
    }
    Ok(f)
}
fn sync_fs(file: &File) -> io::Result<()> {
    unsafe extern "C" {
        fn syncfs(fd: i32) -> i32;
    }
    if unsafe { syncfs(file.as_raw_fd()) } == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}
fn mounted(name: &str) -> bool {
    fs::read_to_string(path("/proc/mounts"))
        .unwrap_or_default()
        .lines()
        .any(|r| r.split_whitespace().nth(1) == Some(name))
}
fn block_view(name: &str) -> bool {
    let table = fs::read_to_string(path("/proc/self/mountinfo")).unwrap_or_default();
    let mut rows = table
        .lines()
        .filter(|r| r.split_whitespace().nth(4) == Some(name));
    let Some(row) = rows.next() else {
        return false;
    };
    rows.next().is_none()
        && row
            .split_whitespace()
            .nth(2)
            .and_then(|d| d.split_once(':'))
            .is_some_and(|(major, minor)| {
                major.parse::<u32>().is_ok_and(|v| v != 0) && minor.parse::<u32>().is_ok()
            })
        && row
            .split_once(" - ")
            .and_then(|(_, r)| r.split_whitespace().next())
            .is_some_and(|t| {
                !t.starts_with("fuse")
                    && !t.starts_with("overlay")
                    && !matches!(t, "tmpfs" | "rootfs" | "esdfs" | "sdcardfs")
            })
}

fn mount_summary<'a>(table: &'a str, name: &str) -> (&'a str, String) {
    let mut rows = table.lines().filter_map(|row| {
        let (mount, fs) = row.split_once(" - ")?;
        let mut fields = mount.split_ascii_whitespace();
        (fields.nth(4)? == name).then_some((fields.next()?, fs.split_ascii_whitespace().next()?))
    });
    let Some((opts, fstype)) = rows.next().filter(|_| rows.next().is_none()) else {
        return ("unknown", "unknown".into());
    };
    let fstype = match fstype {
        "vfat" | "msdos" | "exfat" | "texfat" | "ntfs" | "ntfs3" | "ext2" | "ext3" | "ext4"
        | "f2fs" | "tmpfs" | "fuse" | "fuseblk" | "sdcardfs" | "esdfs" => fstype,
        kind if kind.starts_with("fuse.") => "fuse",
        _ => "other",
    };
    // mountinfo can contain context labels, identifiers, and custom options.
    let opts = opts.split(',').filter(|opt| matches!(*opt,
        "ro" | "rw" | "nosuid" | "nodev" | "noexec" | "noatime" | "nodiratime" | "relatime"
        | "strictatime" | "lazytime" | "sync" | "async" | "dirsync" | "mand" | "nomand"
    )).collect::<Vec<_>>().join(",");
    (fstype, if opts.is_empty() { "unknown".into() } else { opts })
}

struct BlockIo {
    stat: PathBuf,
    before: [u64; 5],
    speed: Option<u32>,
}
impl BlockIo {
    fn counters(stat: &Path) -> Option<[u64; 5]> {
        let row = fs::read_to_string(stat).ok()?;
        let fields: Vec<_> = row.split_ascii_whitespace().collect();
        // Linux block stat: completed reads/writes, sectors written, busy ms, weighted ms.
        let field = |i: usize| fields.get(i)?.parse::<u64>().ok();
        Some([field(0)?, field(4)?, field(6)?, field(9)?, field(10)?])
    }
    fn sample(name: &str) -> Option<Self> {
        let table = fs::read_to_string(path("/proc/self/mountinfo")).ok()?;
        let mut matches = table.lines().filter(|r| r.split_whitespace().nth(4) == Some(name));
        let dev = matches.next()?.split_whitespace().nth(2)?;
        let (major, minor) = dev.split_once(':')?;
        if matches.next().is_some() || major.parse::<u32>().ok()? == 0 {
            return None;
        }
        let id = format!("{}:{}", major.parse::<u32>().ok()?, minor.parse::<u32>().ok()?);
        let device = fs::canonicalize(path("/sys/dev/block").join(id)).ok()?;
        let disk = if device.join("partition").exists() { device.parent()? } else { &device };
        let stat = disk.join("stat");
        let speed = disk.ancestors().find(|p| p.join("idVendor").exists())
            .and_then(|p| fs::read_to_string(p.join("speed")).ok())
            .and_then(|s| s.trim().parse::<u32>().ok());
        Some(Self { before: Self::counters(&stat)?, stat, speed })
    }
    fn report(sample: Option<&Self>) -> String {
        let delta = sample.and_then(|s| {
            let after = Self::counters(&s.stat)?;
            after.iter().zip(s.before).map(|(a,b)| a.checked_sub(b)).collect::<Option<Vec<_>>>()
        });
        let value = |i: usize| delta.as_ref().and_then(|d| d.get(i)).map_or_else(|| "na".into(), u64::to_string);
        let speed = sample.and_then(|s| s.speed).map_or_else(|| "na".into(), |s| s.to_string());
        format!("USB_BLOCK_IO ios_r={} ios_w={} sectors_w={} io_ticks_ms={} wait_ms={} speed_mbps={speed}\n",
            value(0), value(1), value(2), value(3), value(4))
    }
}
fn pick_usb(explicit: Option<&str>) -> io::Result<String> {
    let mut found = Vec::new();
    for slot in 0..3 {
        let front = format!("/storage/usb{slot}");
        let raw = format!("/mnt/media_rw/usb{slot}");
        let usable = |v: &str| mounted(v) && safe_dir(&path(v));
        if let Some(s) = explicit {
            if (s == front || s == raw) && usable(s) {
                return Ok(s.to_owned());
            }
        } else if usable(&raw) && (block_view(&raw) || !usable(&front)) {
            found.push(raw);
        } else if usable(&front) {
            found.push(front);
        }
    }
    match found.len() {
        1 => Ok(found.remove(0)),
        0 => Err(io::Error::other("기록용 USB 하나를 연결하세요.")),
        n => Err(io::Error::other(format!(
            "USB가 {n}개 연결되어 있습니다. 하나만 남겨 주세요."
        ))),
    }
}
pub(super) fn usb_root() -> io::Result<PathBuf> {
    pick_usb(None).map(|name| path(&name))
}

// USB가 분리되어도 이미 연 디렉터리 기반으로만 쓴다. /proc/self/fd는 자체 보유 FD이다.
struct Usb {
    name: String,
    dir: String,
    handle: Rc<File>,
    directories: RefCell<BTreeMap<PathBuf, Rc<File>>>,
    advise_time: Cell<Duration>,
    mkdir_time: Cell<Duration>,
    // 블록 장치를 직접 띄운 마운트인지. FUSE(/storage/usbN 대체 경로)에서는 파일 단위 캐시 해제가
    // 아래 vfat의 페이지 캐시까지 닿지 않으므로 재검증을 cold로 보고하지 않는다.
    block: bool,
    warm: std::cell::Cell<u32>,
    #[cfg(test)]
    verify_opens: std::cell::Cell<usize>,
}
impl Usb {
    fn new(name: String) -> io::Result<Self> {
        let raw = path(&name);
        let parent = File::open(&raw)?;
        let fdpath = PathBuf::from(format!("/proc/self/fd/{}", parent.as_raw_fd()));
        for i in 1..=999999 {
            let dir = format!("DANPUNG-LOG-{i}");
            let target = fdpath.join(&dir);
            match fs::create_dir(&target) {
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                r => r?,
            }
            let handle = fs::OpenOptions::new()
                .read(true)
                .custom_flags(NOFOLLOW)
                .open(&target)?;
            let block = block_view(&name);
            let usb = Self {
                name,
                dir,
                handle: Rc::new(handle),
                directories: RefCell::default(),
                advise_time: Cell::default(),
                mkdir_time: Cell::default(),
                block,
                warm: std::cell::Cell::new(0),
                #[cfg(test)]
                verify_opens: std::cell::Cell::new(0),
            };
            usb.check()?;
            return Ok(usb);
        }
        Err(bad())
    }
    fn root(&self) -> PathBuf {
        format!("/proc/self/fd/{}", self.handle.as_raw_fd()).into()
    }
    fn check(&self) -> io::Result<()> {
        interrupted()?;
        let name = path(&self.name).join(&self.dir);
        let actual = fs::symlink_metadata(&name)?;
        let fd = self.handle.metadata()?;
        if !mounted(&self.name)
            || !safe_dir(&name)
            || (actual.dev(), actual.ino()) != (fd.dev(), fd.ino())
        {
            return Err(bad());
        }
        // Cached handles must still be reachable under the published USB directory.
        for (rel, handle) in self.directories.borrow().iter() {
            let named = fs::symlink_metadata(self.root().join(rel))?;
            let opened = handle.metadata()?;
            if !named.is_dir() || (named.dev(), named.ino()) != (opened.dev(), opened.ino()) {
                return Err(bad());
            }
        }
        Ok(())
    }
    fn target(&self, relative: &Path) -> io::Result<UsbTarget> {
        interrupted()?;
        let mut parent = Rc::clone(&self.handle);
        let mut prefix = PathBuf::new();
        let mut parts = relative.components().peekable();
        while let Some(item) = parts.next() {
            let std::path::Component::Normal(part) = item else {
                return Err(bad());
            };
            let dst = PathBuf::from(format!("/proc/self/fd/{}", parent.as_raw_fd())).join(part);
            if parts.peek().is_none() {
                return Ok(UsbTarget {
                    _parent: parent,
                    path: dst,
                });
            }
            prefix.push(part);
            if let Some(opened) = self.directories.borrow().get(&prefix) {
                parent = Rc::clone(opened);
                continue;
            }
            let opened = fs::OpenOptions::new()
                .read(true)
                .custom_flags(NOFOLLOW | 0x800)
                .open(dst)?;
            if !opened.metadata()?.is_dir() {
                return Err(bad());
            }
            parent = Rc::new(opened);
            // Bound descriptors even when collecting a malformed or very old spool.
            if self.directories.borrow().len() >= 64 {
                self.check()?;
                self.directories.borrow_mut().clear();
            }
            self.directories.borrow_mut().insert(prefix.clone(), Rc::clone(&parent));
        }
        Err(bad())
    }
    fn mkdir(&self, relative: &Path) -> io::Result<()> {
        let start = Instant::now();
        self.check()?;
        fs::create_dir(self.target(relative)?)?;
        self.mkdir_time.set(self.mkdir_time.get() + start.elapsed());
        Ok(())
    }
    fn sync_entries(&self) -> io::Result<()> {
        sync_fs(&self.handle)
    }
    // The batch syncfs precedes read-back. On old kernels also ask each inode for
    // writeback errors before evicting clean pages on this fresh read descriptor.
    fn cold_open(&self, relative: &Path) -> io::Result<File> {
        #[cfg(test)]
        self.verify_opens.set(self.verify_opens.get() + 1);
        let f = fs::OpenOptions::new()
            .read(true)
            .custom_flags(NOFOLLOW | 0x800)
            .open(self.target(relative)?)?;
        if !f.metadata()?.is_file() {
            return Err(bad());
        }
        let start = Instant::now();
        f.sync_all()?;
        if !drop_cache(&f) || !self.block {
            self.warm.set(self.warm.get().saturating_add(1));
        }
        self.advise_time.set(self.advise_time.get() + start.elapsed());
        Ok(f)
    }
}
struct UsbTarget {
    _parent: Rc<File>,
    path: PathBuf,
}
impl AsRef<Path> for UsbTarget {
    fn as_ref(&self) -> &Path {
        &self.path
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Format {
    Bytes,
    Detail,
    DetailGz,
    Own,
    OwnGz,
}

const MAX_GZIP_SRC_BYTES: u64 = 16 * 1024 * 1024;
const MAX_GUNZIP_BYTES: usize = 32 * 1024 * 1024;

const LEN_TABLE: [(usize, u32); 29] = [
    (3, 0),
    (4, 0),
    (5, 0),
    (6, 0),
    (7, 0),
    (8, 0),
    (9, 0),
    (10, 0),
    (11, 1),
    (13, 1),
    (15, 1),
    (17, 1),
    (19, 2),
    (23, 2),
    (27, 2),
    (31, 2),
    (35, 3),
    (43, 3),
    (51, 3),
    (59, 3),
    (67, 4),
    (83, 4),
    (99, 4),
    (115, 4),
    (131, 5),
    (163, 5),
    (195, 5),
    (227, 5),
    (258, 0),
];

const DIST_TABLE: [(usize, u32); 30] = [
    (1, 0),
    (2, 0),
    (3, 0),
    (4, 0),
    (5, 1),
    (7, 1),
    (9, 2),
    (13, 2),
    (17, 3),
    (25, 3),
    (33, 4),
    (49, 4),
    (65, 5),
    (97, 5),
    (129, 6),
    (193, 6),
    (257, 7),
    (385, 7),
    (513, 8),
    (769, 8),
    (1025, 9),
    (1537, 9),
    (2049, 10),
    (3073, 10),
    (4097, 11),
    (6145, 11),
    (8193, 12),
    (12289, 12),
    (16385, 13),
    (24577, 13),
];

// IEEE 802.3 반사형 CRC-32의 바이트 단위 표. 비트 반복과 같은 값을 컴파일 시간에 만든다.
// 상수 표 생성기는 색인 없이 split_first_mut로 칸을 차례로 채운다.
const CRC_TABLE: [u32; 256] = {
    let mut table = [0u32; 256];
    let mut rest: &mut [u32] = &mut table;
    let mut i = 0u32;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let mut crc = i;
        let mut k = 0;
        while k < 8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xEDB8_8320
            } else {
                crc >> 1
            };
            k += 1;
        }
        *slot = crc;
        rest = tail;
        i += 1;
    }
    table
};

fn update_crc(mut crc: u32, bytes: &[u8]) -> u32 {
    for &b in bytes {
        let slot = CRC_TABLE.get(usize::from(crc as u8 ^ b)).copied().unwrap_or(0);
        crc = slot ^ (crc >> 8);
    }
    crc
}

#[cfg(test)]
fn crc32_ieee(bytes: &[u8]) -> u32 {
    !update_crc(u32::MAX, bytes)
}

struct Bits<R> {
    data: R,
    pos: usize,
    buf: u64,
    cnt: u32,
}

// InvalidData produced by a source or a local staging sink is an I/O failure.
// Reserve the decoder's InvalidData result for malformed compressed content.
fn gzip_io(error: io::Error) -> io::Error {
    if error.kind() == io::ErrorKind::InvalidData {
        io::Error::other(error)
    } else {
        error
    }
}

impl<R: BufRead> Bits<R> {
    fn new(data: R) -> Self {
        Self {
            data,
            pos: 0,
            buf: 0,
            cnt: 0,
        }
    }
    fn has_more_bytes(&mut self) -> io::Result<bool> {
        Ok(self.cnt >= 8 || !self.data.fill_buf().map_err(gzip_io)?.is_empty())
    }
    // 남은 입력을 57비트 이상까지 미리 적재한다. 소비 위치(pos*8-cnt)와 오류 판정은 바뀌지 않는다.
    fn refill(&mut self) -> io::Result<()> {
        while self.cnt <= 56 {
            let bytes = self.data.fill_buf().map_err(gzip_io)?;
            if bytes.is_empty() {
                break;
            }
            let take = bytes.len().min(((64 - self.cnt) / 8) as usize);
            for &b in &bytes[..take] {
                self.buf |= u64::from(b) << self.cnt;
                self.cnt += 8;
            }
            self.data.consume(take);
            self.pos += take;
        }
        Ok(())
    }
    // 호출자는 n <= cnt <= 64를 지킨다.
    fn consume(&mut self, n: u32) {
        self.buf >>= n;
        self.cnt = self.cnt.wrapping_sub(n);
    }
    fn read_lsb(&mut self, n: u32) -> io::Result<u32> {
        if n == 0 {
            return Ok(0);
        }
        if self.cnt < n {
            self.refill()?;
            if self.cnt < n {
                return Err(bad());
            }
        }
        let v = (self.buf & (1u64 << n).wrapping_sub(1)) as u32;
        self.consume(n);
        Ok(v)
    }
    // 바이트 정렬 뒤 저장 블록 본문을 옮긴다. 입력이 모자라면 바이트 단위 읽기와 같이 실패한다.
    fn copy_bytes(&mut self, mut out: &mut [u8]) -> io::Result<()> {
        while !out.is_empty() && self.cnt >= 8 {
            out[0] = self.buf as u8;
            self.consume(8);
            out = &mut out[1..];
        }
        if out.is_empty() {
            return Ok(());
        }
        if self.cnt != 0 {
            return Err(bad());
        }
        self.data.read_exact(out).map_err(|e| {
            if e.kind() == io::ErrorKind::UnexpectedEof { bad() } else { gzip_io(e) }
        })?;
        self.pos += out.len();
        Ok(())
    }
    fn align_byte(&mut self) {
        let drop_bits = self.cnt & 7;
        self.buf >>= drop_bits;
        self.cnt = self.cnt.wrapping_sub(drop_bits);
    }
    fn read_u8(&mut self) -> io::Result<u8> {
        Ok(self.read_lsb(8)? as u8)
    }
    fn read_u16_le(&mut self) -> io::Result<u16> {
        Ok(self.read_lsb(16)? as u16)
    }
    fn read_u32_le(&mut self) -> io::Result<u32> {
        let lo = self.read_lsb(16)?;
        let hi = self.read_lsb(16)?;
        Ok(lo | (hi << 16))
    }
}

const FAST_BITS: u32 = 9;
const FAST_SIZE: usize = 1 << FAST_BITS;
const FAST_MASK: usize = FAST_SIZE - 1;

struct HuffTable {
    count: [u16; 16],
    symbols: Vec<u16>,
    // 전송 순서 하위 9비트 → 기호 | 길이<<9. 0은 9비트보다 긴 부호나 미할당 부호이며 정규 경로로 판정한다.
    fast: [u16; FAST_SIZE],
}

impl HuffTable {
    fn build(lengths: &[u8]) -> io::Result<Self> {
        let mut count = [0u16; 16];
        for &len in lengths {
            if len > 15 {
                return Err(bad());
            }
            if len > 0 {
                if let Some(c) = count.get_mut(usize::from(len)) {
                    *c = c.wrapping_add(1);
                }
            }
        }
        let mut left = 1i32;
        for &c in count.iter().skip(1) {
            left = (left << 1).wrapping_sub(i32::from(c));
            if left < 0 {
                return Err(bad());
            }
        }
        // offsets[len] = 길이가 len보다 짧은 부호 수(1..len). 길이 기호는 최대 320개라 u16에 든다.
        let mut offsets = [0u16; 16];
        let mut total = 0u16;
        for (off, &c) in offsets.iter_mut().zip(&count).skip(1) {
            *off = total;
            total = total.wrapping_add(c);
        }
        let mut symbols = vec![0u16; usize::from(total)];
        for (sym, &len) in lengths.iter().enumerate() {
            if len == 0 {
                continue;
            }
            if let Some(off) = offsets.get_mut(usize::from(len)) {
                if let Some(slot) = symbols.get_mut(usize::from(*off)) {
                    *slot = sym as u16;
                }
                *off = off.wrapping_add(1);
            }
        }
        // RFC 1951 정규 부호 배정. 위의 과다 배정 거부로 각 부호는 자기 길이 안에 들어간다.
        let mut next = [0u32; 16];
        let mut code = 0u32;
        for (first, &c) in next.iter_mut().skip(1).zip(&count) {
            code = code.wrapping_add(u32::from(c)) << 1;
            *first = code;
        }
        let mut fast = [0u16; FAST_SIZE];
        for (sym, &len) in lengths.iter().enumerate() {
            if len == 0 {
                continue;
            }
            let Some(first) = next.get_mut(usize::from(len)) else {
                continue;
            };
            let assigned = *first;
            *first = first.wrapping_add(1);
            let bits = u32::from(len);
            if bits <= FAST_BITS {
                let entry = sym as u16 | (u16::from(len) << 9);
                let mut slot = (assigned.reverse_bits() >> 32u32.wrapping_sub(bits)) as usize;
                while let Some(e) = fast.get_mut(slot) {
                    *e = entry;
                    slot = slot.wrapping_add(1usize << bits);
                }
            }
        }
        Ok(Self {
            count,
            symbols,
            fast,
        })
    }
    fn decode(&self, bits: &mut Bits<impl BufRead>) -> io::Result<u16> {
        bits.refill()?;
        let entry = self.fast.get((bits.buf as usize) & FAST_MASK).copied().unwrap_or(0);
        let len = u32::from(entry >> 9);
        // 실제로 남은 비트 안에서 끝나는 부호만 표로 확정한다. 접두 부호라 정규 경로와 같은 기호다.
        if len != 0 && len <= bits.cnt {
            bits.consume(len);
            return Ok(entry & 0x1FF);
        }
        self.decode_slow(bits)
    }
    fn decode_slow(&self, bits: &mut Bits<impl BufRead>) -> io::Result<u16> {
        let mut code = 0i32;
        let mut first = 0i32;
        let mut index = 0usize;
        // count[1..=15]: 길이 1부터 15까지 한 비트씩 늘려 정규 부호 구간을 찾는다.
        for &c in self.count.iter().skip(1) {
            code |= bits.read_lsb(1)? as i32;
            let cnt = i32::from(c);
            let rel = code.wrapping_sub(first);
            if rel < cnt {
                return self
                    .symbols
                    .get(index.wrapping_add(rel as usize))
                    .copied()
                    .ok_or_else(bad);
            }
            index = index.wrapping_add(cnt as usize);
            first = first.wrapping_add(cnt) << 1;
            code <<= 1;
        }
        Err(bad())
    }
}

const DEFLATE_WINDOW: usize = 32 * 1024;

// The last 32 KiB serve both as the distance dictionary and as buffered output.
// Flush only the new span at a member boundary so CRC and ISIZE stay per-member.
struct InflateWindow<'a> {
    writer: &'a mut dyn Write,
    bytes: Vec<u8>,
    pending: usize,
    cursor: usize,
    total: usize,
    limit: usize,
    crc: u32,
}

impl InflateWindow<'_> {
    fn flush_span(&mut self) -> io::Result<()> {
        let bytes = &self.bytes[self.pending..self.cursor];
        self.writer.write_all(bytes).map_err(gzip_io)?;
        self.crc = update_crc(self.crc, bytes);
        self.pending = self.cursor;
        Ok(())
    }

    fn append(&mut self, mut bytes: &[u8]) -> io::Result<()> {
        if bytes.len() > self.limit.saturating_sub(self.total) {
            return Err(bad());
        }
        self.total += bytes.len();
        while !bytes.is_empty() {
            let n = bytes.len().min(DEFLATE_WINDOW - self.cursor);
            self.bytes[self.cursor..self.cursor + n].copy_from_slice(&bytes[..n]);
            self.cursor += n;
            bytes = &bytes[n..];
            if self.cursor == DEFLATE_WINDOW {
                interrupted()?;
                self.flush_span()?;
                self.cursor = 0;
                self.pending = 0;
            }
        }
        Ok(())
    }

    fn copy_match(&mut self, dist: usize, len: usize) -> io::Result<()> {
        if dist == 0 || dist > self.total || dist > DEFLATE_WINDOW || len > 258 {
            return Err(bad());
        }
        let mut run = [0u8; 258];
        let start = (self.cursor + DEFLATE_WINDOW - dist) % DEFLATE_WINDOW;
        let seed = len.min(dist);
        let first = seed.min(DEFLATE_WINDOW - start);
        run[..first].copy_from_slice(&self.bytes[start..start + first]);
        run[first..seed].copy_from_slice(&self.bytes[..seed - first]);
        // Repetition can overlap the newly decoded bytes (including distance one).
        let mut copied = seed;
        while copied < len {
            let n = copied.min(len - copied);
            run.copy_within(..n, copied);
            copied += n;
        }
        self.append(&run[..len])
    }
}

fn inflate_huff(
    bits: &mut Bits<impl BufRead>,
    lit_table: &HuffTable,
    dist_table: &HuffTable,
    out: &mut InflateWindow<'_>,
) -> io::Result<()> {
    loop {
        let sym = usize::from(lit_table.decode(bits)?);
        if sym < 256 {
            out.append(&[sym as u8])?;
        } else if sym == 256 {
            return Ok(());
        } else {
            // 기호 257..=285만 표에 있다. 286·287과 그 밖의 값은 표 밖이라 거부된다.
            let &(base_len, extra_len) = LEN_TABLE.get(sym.wrapping_sub(257)).ok_or_else(bad)?;
            let len = base_len.wrapping_add(bits.read_lsb(extra_len)? as usize);
            let dist_sym = usize::from(dist_table.decode(bits)?);
            let &(base_dist, extra_dist) = DIST_TABLE.get(dist_sym).ok_or_else(bad)?;
            let dist = base_dist.wrapping_add(bits.read_lsb(extra_dist)? as usize);
            out.copy_match(dist, len)?;
        }
    }
}

fn gzip_decode_to(input: impl BufRead, max_out: usize, writer: &mut dyn Write) -> io::Result<()> {
    let mut bits = Bits::new(input);
    if !bits.has_more_bytes()? {
        return Err(bad());
    }
    let mut window = InflateWindow {
        writer,
        bytes: vec![0; DEFLATE_WINDOW],
        pending: 0,
        cursor: 0,
        total: 0,
        limit: max_out,
        crc: u32::MAX,
    };
    let mut fixed: Option<(HuffTable, HuffTable)> = None;
    while bits.has_more_bytes()? {
        let id1 = bits.read_u8()?;
        let id2 = bits.read_u8()?;
        let cm = bits.read_u8()?;
        let flg = bits.read_u8()?;
        if id1 != 0x1f || id2 != 0x8b || cm != 0x08 || (flg & 0xE0) != 0 {
            return Err(bad());
        }
        for _ in 0..6 {
            let _ = bits.read_u8()?;
        }
        if (flg & 0x04) != 0 {
            let xlen = bits.read_u16_le()?;
            for _ in 0..xlen {
                let _ = bits.read_u8()?;
            }
        }
        if (flg & 0x08) != 0 {
            while bits.read_u8()? != 0 {}
        }
        if (flg & 0x10) != 0 {
            while bits.read_u8()? != 0 {}
        }
        if (flg & 0x02) != 0 {
            let _ = bits.read_u16_le()?;
        }
        let member_start = window.total;
        window.crc = u32::MAX;
        loop {
            let bfinal = bits.read_lsb(1)?;
            match bits.read_lsb(2)? {
                0 => {
                    bits.align_byte();
                    let len = bits.read_u16_le()?;
                    let nlen = bits.read_u16_le()?;
                    if (len ^ nlen) != 0xFFFF
                        || window.total.saturating_add(usize::from(len)) > max_out
                    {
                        return Err(bad());
                    }
                    let mut block = [0u8; 4096];
                    let mut left = usize::from(len);
                    while left > 0 {
                        let n = block.len().min(left);
                        bits.copy_bytes(&mut block[..n])?;
                        window.append(&block[..n])?;
                        left -= n;
                    }
                }
                1 => {
                    if fixed.is_none() {
                        let mut lit_lens = [0u8; 288];
                        lit_lens[..144].fill(8);
                        lit_lens[144..256].fill(9);
                        lit_lens[256..280].fill(7);
                        lit_lens[280..288].fill(8);
                        let dist_lens = [5u8; 32];
                        fixed = Some((HuffTable::build(&lit_lens)?, HuffTable::build(&dist_lens)?));
                    }
                    let Some((lit_table, dist_table)) = &fixed else {
                        return Err(bad());
                    };
                    inflate_huff(&mut bits, lit_table, dist_table, &mut window)?;
                }
                2 => {
                    let hlit = (bits.read_lsb(5)? as usize).wrapping_add(257);
                    let hdist = (bits.read_lsb(5)? as usize).wrapping_add(1);
                    let hclen = (bits.read_lsb(4)? as usize).wrapping_add(4);
                    if hlit > 286 || hdist > 32 {
                        return Err(bad());
                    }
                    const ORDER: [usize; 19] = [
                        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
                    ];
                    let mut cl_lens = [0u8; 19];
                    for &slot in ORDER.iter().take(hclen) {
                        let v = bits.read_lsb(3)? as u8;
                        if let Some(l) = cl_lens.get_mut(slot) {
                            *l = v;
                        }
                    }
                    let cl_table = HuffTable::build(&cl_lens)?;
                    let total = hlit.wrapping_add(hdist);
                    let mut all_lens = vec![0u8; total];
                    let mut idx = 0usize;
                    while idx < total {
                        // 반복 기호는 남은 칸을 넘으면 거부한다. 17·18은 이미 0인 칸을 건너뛴다.
                        let (fill, rep) = match cl_table.decode(&mut bits)? {
                            sym @ 0..=15 => (Some(sym as u8), 1),
                            16 => {
                                let prev = all_lens
                                    .get(idx.wrapping_sub(1))
                                    .copied()
                                    .filter(|_| idx > 0)
                                    .ok_or_else(bad)?;
                                (Some(prev), (bits.read_lsb(2)? as usize).wrapping_add(3))
                            }
                            17 => (None, (bits.read_lsb(3)? as usize).wrapping_add(3)),
                            18 => (None, (bits.read_lsb(7)? as usize).wrapping_add(11)),
                            _ => return Err(bad()),
                        };
                        let end = idx.wrapping_add(rep);
                        let run = all_lens.get_mut(idx..end).ok_or_else(bad)?;
                        if let Some(v) = fill {
                            run.fill(v);
                        }
                        idx = end;
                    }
                    if all_lens.get(256).is_none_or(|&l| l == 0) {
                        return Err(bad());
                    }
                    let (lit_lens, dist_lens) = all_lens.split_at_checked(hlit).ok_or_else(bad)?;
                    let lit_table = HuffTable::build(lit_lens)?;
                    let dist_table = HuffTable::build(dist_lens)?;
                    inflate_huff(&mut bits, &lit_table, &dist_table, &mut window)?;
                }
                _ => return Err(bad()),
            }
            if bfinal == 1 {
                break;
            }
        }
        bits.align_byte();
        let expected_crc = bits.read_u32_le()?;
        let expected_isize = bits.read_u32_le()?;
        window.flush_span()?;
        if !window.crc != expected_crc
            || (window.total - member_start) as u32 != expected_isize
            || bits.pos as u64 > MAX_GZIP_SRC_BYTES
        {
            return Err(bad());
        }
    }
    Ok(())
}

#[cfg(test)]
fn gzip_decode(compressed: &[u8], max_out: usize) -> io::Result<Vec<u8>> {
    let mut out = Vec::new();
    gzip_decode_to(compressed, max_out, &mut out)?;
    Ok(out)
}

// 고정 허프만 부호를 전송 순서로 미리 뒤집는다: 하위 16비트 부호, 상위 16비트 길이.
const FIXED_LIT: [u32; 288] = {
    let mut table = [0u32; 288];
    let mut rest: &mut [u32] = &mut table;
    let mut s = 0u32;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let (code, len) = if s <= 143 {
            (0x30 + s, 8)
        } else if s <= 255 {
            (0x190 + (s - 144), 9)
        } else if s <= 279 {
            (s - 256, 7)
        } else {
            (0xC0 + (s - 280), 8)
        };
        *slot = (code.reverse_bits() >> (32 - len)) | (len << 16);
        rest = tail;
        s += 1;
    }
    table
};

// 일치 길이 3..=258 → LEN_TABLE 색인. 겹치면 뒤 항목이 이긴다: 258은 마지막 항목(기호 285).
const LEN_CODE: [u8; 256] = {
    let mut table = [0u8; 256];
    let mut rest: &mut [u8] = &mut table;
    let mut len = 3usize;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let mut entries: &[(usize, u32)] = &LEN_TABLE;
        let mut i = 0u8;
        while let Some((&(base, extra), more)) = entries.split_first() {
            if base <= len && len < base + (1 << extra) {
                *slot = i;
            }
            entries = more;
            i += 1;
        }
        rest = tail;
        len += 1;
    }
    table
};

// 거리 1..=32768 → DIST_TABLE 색인. d-1 < 256은 그대로, 나머지는 256 + (d-1)>>7 칸을 쓴다.
// 256·257 칸은 쓰이지 않아 0으로 남는다.
const DIST_CODE: [u8; 512] = {
    let mut table = [0u8; 512];
    let mut rest: &mut [u8] = &mut table;
    let mut at = 0usize;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let dist = if at < 256 {
            at + 1
        } else if at >= 258 {
            ((at - 256) << 7) + 1
        } else {
            0
        };
        let mut entries: &[(usize, u32)] = &DIST_TABLE;
        let mut i = 0u8;
        while let Some((&(base, extra), more)) = entries.split_first() {
            if dist != 0 && base <= dist && dist < base + (1 << extra) {
                *slot = i;
            }
            entries = more;
            i += 1;
        }
        rest = tail;
        at += 1;
    }
    table
};

// 호출자는 1 <= dist <= 32768을 지킨다. 범위 밖은 색인 0으로 떨어진다(도달하지 않음).
fn dist_code(dist: usize) -> usize {
    let d = dist.wrapping_sub(1);
    let slot = if d < 256 { d } else { 256usize.wrapping_add(d >> 7) };
    usize::from(DIST_CODE.get(slot).copied().unwrap_or(0))
}

struct BitWriter {
    out: Vec<u8>,
    buf: u64,
    cnt: u32,
}

impl BitWriter {
    fn with_header(capacity: usize) -> Self {
        let mut out = Vec::with_capacity(capacity);
        out.extend_from_slice(&[0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0x00, 0x03]);
        Self { out, buf: 0, cnt: 0 }
    }
    // 한 번에 32비트 이하를 LSB부터 잇는다. 32비트가 차면 4바이트를 한꺼번에 내보낸다.
    fn write_lsb(&mut self, val: u32, n: u32) {
        let mask = if n >= 32 {
            u32::MAX
        } else {
            (1u32 << n).wrapping_sub(1)
        };
        self.buf |= u64::from(val & mask) << self.cnt;
        self.cnt = self.cnt.wrapping_add(n);
        if self.cnt >= 32 {
            self.out.extend_from_slice(&(self.buf as u32).to_le_bytes());
            self.buf >>= 32;
            self.cnt = self.cnt.wrapping_sub(32);
        }
    }
    // 고정 부호표의 한 항목(하위 16비트 부호, 상위 16비트 길이)을 한 번에 쓴다.
    fn write_code(&mut self, code: u32) {
        self.write_lsb(code & 0xFFFF, code >> 16);
    }
    fn write_lit(&mut self, sym: usize) {
        self.write_code(FIXED_LIT.get(sym).copied().unwrap_or(0));
    }
    // 길이 부호+추가 비트, 거리 부호+추가 비트를 각각 한 번에 쓴다(최대 13·18비트).
    // 호출자는 3 <= len <= 258, 1 <= dist <= 32768을 지킨다.
    fn write_match(&mut self, len: usize, dist: usize) {
        let li = usize::from(LEN_CODE.get(len.wrapping_sub(3)).copied().unwrap_or(0));
        let (base, extra) = LEN_TABLE.get(li).copied().unwrap_or((3, 0));
        let code = FIXED_LIT.get(li.wrapping_add(257)).copied().unwrap_or(0);
        let n = code >> 16;
        let len_extra = (len.wrapping_sub(base) as u32) << n;
        self.write_lsb((code & 0xFFFF) | len_extra, n.wrapping_add(extra));
        let di = dist_code(dist);
        let (base, extra) = DIST_TABLE.get(di).copied().unwrap_or((1, 0));
        let rev = (di as u32).reverse_bits() >> 27;
        let dist_extra = (dist.wrapping_sub(base) as u32) << 5;
        self.write_lsb(rev | dist_extra, extra.wrapping_add(5));
    }
    fn finish(mut self, crc: u32, isize_val: u32) -> Vec<u8> {
        while self.cnt > 0 {
            self.out.push(self.buf as u8);
            self.buf >>= 8;
            self.cnt = self.cnt.saturating_sub(8);
        }
        self.out.extend_from_slice(&crc.to_le_bytes());
        self.out.extend_from_slice(&isize_val.to_le_bytes());
        self.out
    }
}

fn hash3(s: [u8; 3]) -> usize {
    (((usize::from(s[0]) << 8) ^ (usize::from(s[1]) << 4) ^ usize::from(s[2]))
        .wrapping_mul(2654435761))
        & 4095
}

fn gzip_encode_to(mut input: impl Read, out: &mut impl Write) -> io::Result<()> {
    let mut bw = BitWriter::with_header(COPY_BLOCK + 16);
    bw.write_lsb(1, 1); // BFINAL = 1
    bw.write_lsb(1, 2); // BTYPE = 01 (Fixed Huffman)
    let mut head = [usize::MAX; 4096];
    // A full 258-byte match also indexes the next two bytes for its final hash.
    const LOOKAHEAD: usize = 260;
    let mut plain = Vec::with_capacity(DEFLATE_WINDOW + LOOKAHEAD + COPY_BLOCK + 1);
    let (mut base, mut pos) = (0usize, 0usize);
    let mut crc = u32::MAX;
    let mut eof = false;
    loop {
        if plain.len() - pos < LOOKAHEAD && !eof {
            interrupted()?;
            let discard = pos.saturating_sub(DEFLATE_WINDOW);
            plain.drain(..discard);
            base += discard;
            pos -= discard;
            let old = plain.len();
            let n = (&mut input).take(COPY_BLOCK as u64).read_to_end(&mut plain)?;
            crc = update_crc(crc, &plain[old..]);
            eof = n < COPY_BLOCK;
        }
        let rest = &plain[pos..];
        if rest.is_empty() {
            break;
        }
        if bw.out.len() >= COPY_BLOCK {
            out.write_all(&bw.out)?;
            bw.out.clear();
        }
        let i = base + pos;
        if let Some(&key) = rest.first_chunk::<3>() {
            let prev = head
                .get_mut(hash3(key))
                .map_or(usize::MAX, |e| std::mem::replace(e, i));
            // prev < i이므로 거리는 1 이상이다. 빈 칸(usize::MAX)은 먼저 걸러낸다.
            let dist = i.wrapping_sub(prev);
            let past = prev.checked_sub(base).and_then(|p| plain.get(p..))
                .filter(|_| prev != usize::MAX && dist <= DEFLATE_WINDOW);
            if let Some(past) = past.filter(|p| p.first_chunk::<3>() == Some(&key)) {
                let max_len = rest.len().min(258);
                let mlen = past
                    .iter()
                    .zip(rest)
                    .take(max_len)
                    .skip(3)
                    .take_while(|(a, b)| a == b)
                    .count()
                    .wrapping_add(3);
                bw.write_match(mlen, dist);
                for step in 1..mlen {
                    let at = i.wrapping_add(step);
                    if let Some(&k) = rest.get(step..).and_then(<[u8]>::first_chunk::<3>) {
                        if let Some(e) = head.get_mut(hash3(k)) {
                            *e = at;
                        }
                    }
                }
                pos += mlen;
                continue;
            }
        }
        if let Some(&b) = rest.first() {
            bw.write_lit(usize::from(b));
        }
        pos += 1;
    }
    bw.write_lit(256); // EOB
    out.write_all(&bw.finish(!crc, (base + pos) as u32))
}

#[cfg(test)]
fn gzip_encode(plain: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    gzip_encode_to(plain, &mut out).unwrap();
    out
}

fn is_scrubbed_log_name(name: &str) -> bool {
    let stem = name.strip_suffix(".gz").unwrap_or(name);
    stem == "sysinfo.txt"
        || [
            "detail.txt",
            "conn.txt",
            "events.txt",
            "events-first.txt",
            "navlog.txt",
            "nav.txt",
            "sessions.txt",
            "audio.txt",
            "cluster.txt",
            "procs.txt",
        ]
        .iter()
        .any(|p| stem.starts_with(p))
}

fn mask_roads(row: &mut Vec<u8>) {
    let mut i = 0usize;
    while let Some(rest) = row.get(i..).filter(|r| !r.is_empty()) {
        if let Some(value) = rest.strip_prefix(b"road=") {
            let n = value.iter().take_while(|v| v.is_ascii_digit()).count();
            if n > 0 && value.get(n) == Some(&b':') {
                let start = i.wrapping_add(5);
                let end = value
                    .iter()
                    .position(|b| b.is_ascii_whitespace())
                    .map_or(row.len(), |o| o.wrapping_add(start));
                row.splice(start..end, b"<masked>".iter().copied());
                i = start.wrapping_add(8);
                continue;
            }
        }
        i = i.wrapping_add(1);
    }
}

// logical은 .gz를 뗀 논리 이름이다. road= 마스킹은 해당 토큰이 있는 줄만 재사용 버퍼에서 수행한다.
fn normalized<'a>(logical: &str, line: &'a [u8], own: bool, scratch: &'a mut Vec<u8>) -> Cow<'a, [u8]> {
    if own && line.windows(5).any(|w| w == b"road=") {
        scratch.clear();
        scratch.extend_from_slice(line);
        mask_roads(scratch);
        return crate::logd::export_line(logical, scratch);
    }
    crate::logd::export_line(logical, line)
}

fn scrub_reader_lines(
    mut reader: impl BufRead,
    name: &str,
    format: Format,
    out: &mut impl Write,
) -> io::Result<()> {
    let logical = name.strip_suffix(".gz").unwrap_or(name);
    let own = matches!(format, Format::Own | Format::OwnGz);
    let mut row = Vec::new();
    let mut scratch = Vec::new();
    loop {
        interrupted()?;
        row.clear();
        if (&mut reader).take(16385).read_until(b'\n', &mut row)? == 0 {
            break;
        }
        if row.last() == Some(&b'\n') {
            row.pop();
        }
        if row.len() > 16384 {
            reader.skip_until(b'\n')?;
            out.write_all(b"<WITHHELD>")?;
        } else {
            out.write_all(&normalized(logical, &row, own, &mut scratch))?;
        }
        out.write_all(b"\n")?;
    }
    Ok(())
}

fn render_reader(mut f: impl Read, name: &str, format: Format, out: &mut impl Write) -> io::Result<()> {
    interrupted()?;
    if format == Format::Bytes {
        let mut block = vec![0u8; COPY_BLOCK];
        loop {
            interrupted()?;
            let n = f.read(&mut block)?;
            if n == 0 {
                return Ok(());
            }
            out.write_all(block.get(..n).ok_or_else(bad)?)?;
        }
    }
    if matches!(format, Format::DetailGz | Format::OwnGz) {
        let mut scrubbed = Prepared::default();
        {
            let mut plain = Prepared::default();
            let mut input = BufReader::with_capacity(COPY_BLOCK, f.take(MAX_GZIP_SRC_BYTES + 1));
            match gzip_decode_to(&mut input, MAX_GUNZIP_BYTES, &mut plain) {
                Ok(()) => {
                    let mut writer = BufWriter::with_capacity(COPY_BLOCK, &mut scrubbed);
                    scrub_reader_lines(
                        BufReader::with_capacity(COPY_BLOCK, plain.reader()?),
                        name,
                        format,
                        &mut writer,
                    )?;
                    writer.flush()?;
                }
                Err(e) if e.kind() == io::ErrorKind::InvalidData => {
                    // Even if the header is malformed, a source read failure in the
                    // remaining bounded input must prevent successful source reclaim.
                    loop {
                        interrupted()?;
                        let len = input.fill_buf()?.len();
                        if len == 0 { break; }
                        input.consume(len);
                    }
                    return gzip_encode_to(b"<WITHHELD>\n".as_slice(), out);
                }
                Err(e) => return Err(e),
            }
        }
        return gzip_encode_to(scrubbed.reader()?, out);
    }
    scrub_reader_lines(BufReader::with_capacity(COPY_BLOCK, f), name, format, out)
}

#[cfg(test)]
fn render(src: &Path, format: Format, out: &mut impl Write) -> io::Result<()> {
    let name = src.file_name().and_then(|s| s.to_str()).ok_or_else(bad)?;
    render_reader(open_file(src)?, name, format, out)
}

const COPY_BLOCK: usize = 64 * 1024;
const WRITE_BLOCK: usize = 256 * 1024;
const POSIX_FADV_DONTNEED: i32 = 4;

// 이 파일의 깨끗한 페이지 캐시만 버린다. 전역 drop_caches와 달리 다른 프로세스의 캐시는 건드리지 않는다.
fn drop_cache(f: &File) -> bool {
    #[cfg(not(all(target_env = "gnu", target_pointer_width = "32")))]
    unsafe extern "C" {
        // musl·64비트 glibc의 off_t는 64비트다. ARM EABI 인수 재배열(arm_fadvise64_64)은 libc가 맡는다.
        fn posix_fadvise(fd: i32, offset: i64, len: i64, advice: i32) -> i32;
    }
    #[cfg(all(target_env = "gnu", target_pointer_width = "32"))]
    unsafe extern "C" {
        #[link_name = "posix_fadvise64"]
        fn posix_fadvise(fd: i32, offset: i64, len: i64, advice: i32) -> i32;
    }
    unsafe { posix_fadvise(f.as_raw_fd(), 0, 0, POSIX_FADV_DONTNEED) == 0 }
}

// 스트리밍 SHA-256 (FIPS 180-4). USB에 쓴 바이트와 다시 읽은 바이트를 같은 요약으로 비교한다.
const SHA_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

struct Sha256 {
    state: [u32; 8],
    block: [u8; 64],
    fill: usize,
    total: u64,
}

impl Sha256 {
    fn new() -> Self {
        Self {
            state: [
                0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c,
                0x1f83d9ab, 0x5be0cd19,
            ],
            block: [0; 64],
            fill: 0,
            total: 0,
        }
    }
    fn compress(state: &mut [u32; 8], block: &[u8; 64]) {
        let mut w = [0u32; 64];
        for (dst, word) in w.iter_mut().zip(block.as_chunks::<4>().0) {
            *dst = u32::from_be_bytes(*word);
        }
        for t in 16..64usize {
            let at = |back: usize| w.get(t.wrapping_sub(back)).copied().unwrap_or(0);
            let (x, y, w16, w7) = (at(15), at(2), at(16), at(7));
            let s0 = x.rotate_right(7) ^ x.rotate_right(18) ^ (x >> 3);
            let s1 = y.rotate_right(17) ^ y.rotate_right(19) ^ (y >> 10);
            if let Some(dst) = w.get_mut(t) {
                *dst = w16.wrapping_add(s0).wrapping_add(w7).wrapping_add(s1);
            }
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = *state;
        for (k, wt) in SHA_K.iter().zip(w) {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let t1 = h
                .wrapping_add(s1)
                .wrapping_add((e & f) ^ (!e & g))
                .wrapping_add(*k)
                .wrapping_add(wt);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let t2 = s0.wrapping_add((a & b) ^ (a & c) ^ (b & c));
            [a, b, c, d, e, f, g, h] = [t1.wrapping_add(t2), a, b, c, d.wrapping_add(t1), e, f, g];
        }
        for (dst, v) in state.iter_mut().zip([a, b, c, d, e, f, g, h]) {
            *dst = dst.wrapping_add(v);
        }
    }
    fn update(&mut self, mut data: &[u8]) {
        self.total = self.total.wrapping_add(data.len() as u64);
        if self.fill > 0 {
            let take = 64usize.saturating_sub(self.fill).min(data.len());
            let (head, rest) = data.split_at(take);
            let end = self.fill.wrapping_add(take);
            if let Some(dst) = self.block.get_mut(self.fill..end) {
                dst.copy_from_slice(head);
            }
            self.fill = end;
            data = rest;
            if self.fill < 64 {
                return;
            }
            Self::compress(&mut self.state, &self.block);
            self.fill = 0;
        }
        let (blocks, rest) = data.as_chunks::<64>();
        for full in blocks {
            Self::compress(&mut self.state, full);
        }
        if let Some(dst) = self.block.get_mut(..rest.len()) {
            dst.copy_from_slice(rest);
        }
        self.fill = rest.len();
    }
    fn finish(mut self) -> [u8; 32] {
        let bits = self.total.wrapping_mul(8);
        let mut pad = [0u8; 64];
        pad[0] = 0x80;
        let n = if self.fill < 56 { 56usize } else { 120 }.wrapping_sub(self.fill);
        self.update(pad.get(..n).unwrap_or_default());
        self.update(&bits.to_be_bytes());
        let mut out = [0u8; 32];
        for (word, v) in out.as_chunks_mut::<4>().0.iter_mut().zip(self.state) {
            *word = v.to_be_bytes();
        }
        out
    }
}

// 최종 출력 바이트를 흘려보내며 길이와 SHA-256을 함께 센다.
struct Digest<W> {
    inner: W,
    len: u64,
    sha: Sha256,
}
impl<W: Write> Digest<W> {
    fn new(inner: W) -> Self {
        Self {
            inner,
            len: 0,
            sha: Sha256::new(),
        }
    }
    fn finish(self) -> (W, u64, [u8; 32]) {
        (self.inner, self.len, self.sha.finish())
    }
}
impl<W: Write> Write for Digest<W> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let n = self.inner.write(bytes)?;
        self.sha.update(bytes.get(..n).ok_or_else(bad)?);
        self.len = self.len.saturating_add(n as u64);
        Ok(n)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}
fn digest_file(mut f: File) -> io::Result<(u64, [u8; 32])> {
    let mut sink = Digest::new(io::sink());
    let mut block = vec![0u8; COPY_BLOCK];
    loop {
        interrupted()?;
        let n = f.read(&mut block)?;
        if n == 0 {
            let (_, len, sha) = sink.finish();
            return Ok((len, sha));
        }
        sink.write_all(block.get(..n).ok_or_else(bad)?)?;
    }
}
#[cfg(test)]
struct Compare(BufReader<File>);
#[cfg(test)]
impl Write for Compare {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let mut pos = 0;
        while let Some(want) = bytes.get(pos..).filter(|r| !r.is_empty()) {
            let read = self.0.fill_buf()?;
            let n = read.len().min(want.len());
            if n == 0 || read.get(..n) != want.get(..n) {
                return Err(bad());
            }
            self.0.consume(n);
            pos = pos.wrapping_add(n);
        }
        Ok(pos)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}
#[derive(Clone, PartialEq)]
struct Stamp(u64, u64, u64, i64, i64);
fn stamp(p: &Path) -> io::Result<Stamp> {
    let m = fs::symlink_metadata(p)?;
    if !m.is_file() {
        return Err(bad());
    }
    Ok(Stamp(m.dev(), m.ino(), m.len(), m.mtime(), m.mtime_nsec()))
}
// Keep typical members in memory. Larger members spill only to an unlinked,
// private internal inode; no raw or partially rendered staging file survives exit.
const PREPARED_MEMORY: usize = 512 * 1024;
// One export worker runs synchronously. Nested decoder, scrubber and digest
// staging files all contribute to the enclosing member's wall time.
thread_local! {
    static STAGE_IO: Cell<Duration> = const { Cell::new(Duration::ZERO) };
}

fn stage_io<T>(operation: impl FnOnce() -> T) -> T {
    let start = Instant::now();
    let result = operation();
    STAGE_IO.set(STAGE_IO.get() + start.elapsed());
    result
}

struct StageReader<'a>(&'a mut File);
impl Read for StageReader<'_> {
    fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        stage_io(|| self.0.read(bytes))
    }
}

#[derive(Default)]
struct Prepared {
    bytes: Vec<u8>,
    spill: Option<File>,
}
impl Prepared {
    fn spill_file() -> io::Result<File> {
        #[cfg(test)]
        let dir = std::env::temp_dir();
        #[cfg(not(test))]
        let dir = runfile("");
        if !safe_dir(&dir) {
            return Err(bad());
        }
        static SEQ: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        loop {
            let tmp = dir.join(format!(".collect-{}-{}", std::process::id(), SEQ.fetch_add(1, Ordering::Relaxed)));
            let file = match fs::OpenOptions::new().read(true).write(true).create_new(true)
                .mode(0o600).custom_flags(NOFOLLOW).open(&tmp) {
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                r => r?,
            };
            fs::remove_file(tmp)?;
            return Ok(file);
        }
    }
    fn reader(&mut self) -> io::Result<Box<dyn Read + '_>> {
        if let Some(f) = &mut self.spill {
            stage_io(|| f.rewind())?;
            Ok(Box::new(StageReader(f)))
        } else {
            Ok(Box::new(self.bytes.as_slice()))
        }
    }
}
impl Write for Prepared {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if self.spill.is_none() {
            if self.bytes.len().saturating_add(bytes.len()) <= PREPARED_MEMORY {
                self.bytes.extend_from_slice(bytes);
                return Ok(bytes.len());
            }
            let mut file = stage_io(Self::spill_file)?;
            stage_io(|| file.write_all(&self.bytes))?;
            self.bytes = Vec::new();
            self.spill = Some(file);
        }
        let file = self.spill.as_mut().ok_or_else(bad)?;
        stage_io(|| file.write(bytes))
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Drop for Prepared {
    fn drop(&mut self) {
        if let Some(file) = self.spill.take() {
            stage_io(|| drop(file));
        }
    }
}

#[derive(Clone, Copy, Default)]
struct FileTime {
    input: u64,
    out_written: u64,
    read: Duration,
    sanitize: Duration,
    stage_io: Duration,
    create: Duration,
    write: Duration,
    flush: Duration,
    total: Duration,
}
impl FileTime {
    fn write_block(&mut self, out: &mut impl Write, mut bytes: &[u8]) -> io::Result<()> {
        let start = Instant::now();
        let result = loop {
            if bytes.is_empty() { break Ok(()); }
            match out.write(bytes) {
                Ok(0) => break Err(io::ErrorKind::WriteZero.into()),
                Ok(n) => {
                    self.out_written += n as u64;
                    bytes = &bytes[n..];
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => break Err(e),
            }
        };
        self.write += start.elapsed();
        result
    }
}
struct TimedReader<'a>(&'a mut FileTime, File);
impl Read for TimedReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let start = Instant::now();
        let result = self.1.read(buf);
        self.0.read += start.elapsed();
        let n = result?;
        self.0.input += n as u64;
        Ok(n)
    }
}

struct Member {
    source: Option<(PathBuf, Stamp)>,
    relative: PathBuf,
    // 한 번의 render로 USB에 쓴 최종 바이트의 길이와 SHA-256.
    len: u64,
    sha: [u8; 32],
    time: FileTime,
}
impl Member {
    fn write(
        usb: &Usb,
        relative: PathBuf,
        source: Option<(PathBuf, Stamp)>,
        time: &mut FileTime,
        render: impl FnOnce(&mut BufWriter<Digest<Prepared>>, &mut FileTime) -> io::Result<()>,
    ) -> io::Result<Self> {
        let start = Instant::now();
        let stage_start = STAGE_IO.get();
        let read_before = time.read;
        let result = (|| {
            let mut staging = BufWriter::with_capacity(COPY_BLOCK, Digest::new(Prepared::default()));
            let result = render(&mut staging, time).and_then(|_| {
                staging.into_inner().map_err(io::IntoInnerError::into_error).map(Digest::finish)
            });
            let read = time.read - read_before;
            time.sanitize += start.elapsed().saturating_sub(read + (STAGE_IO.get() - stage_start));
            let (mut prepared, len, sha) = result?;
            let create = Instant::now();
            let file = usb.target(&relative).and_then(|target| fs::OpenOptions::new()
                .write(true).create_new(true).custom_flags(NOFOLLOW).open(target));
            time.create += create.elapsed();
            let mut out = BufWriter::with_capacity(WRITE_BLOCK, file?);
            let copied = (|| {
                if prepared.spill.is_some() {
                    let mut block = vec![0; WRITE_BLOCK];
                    let mut input = prepared.reader()?;
                    loop {
                        interrupted()?;
                        let n = input.read(&mut block)?;
                        if n == 0 { break; }
                        time.write_block(&mut out, &block[..n])?;
                    }
                } else {
                    for block in prepared.bytes.chunks(WRITE_BLOCK) {
                        interrupted()?;
                        time.write_block(&mut out, block)?;
                    }
                }
                Ok(())
            })();
            let flush = Instant::now();
            let flushed = copied.and_then(|_| out.flush());
            // Surface an explicit flush error and discard pending bytes on failure;
            // BufWriter::drop would otherwise issue an unmeasured second write.
            drop(out.into_parts());
            time.flush += flush.elapsed();
            flushed?;
            let member = Self { source, relative, len, sha, time: *time };
            member.check_source()?;
            Ok(member)
        })();
        time.stage_io += STAGE_IO.get() - stage_start;
        time.total += start.elapsed();
        result.map(|mut member: Self| {
            member.time = *time;
            member
        })
    }
    fn check_source(&self) -> io::Result<()> {
        if let Some((src, identity)) = &self.source {
            if !clean(src) || stamp(src)? != *identity {
                return Err(bad());
            }
        }
        Ok(())
    }
    // 원본은 다시 풀거나 정제하지 않는다. 원본 신원이 그대로이고, 매체에서 다시 읽은 USB 파일이
    // 복사 때 기록한 (길이, SHA-256)과 같아야 한다.
    fn verify(&self, usb: &Usb) -> io::Result<()> {
        let (len, sha) = digest_file(usb.cold_open(&self.relative)?)?;
        if len != self.len || sha != self.sha {
            return Err(bad());
        }
        self.check_source()
    }
}
#[derive(Default)]
struct Export {
    files: Vec<Member>,
    failed_times: Vec<(PathBuf, FileTime)>,
    reclaim_files: Vec<(PathBuf, Stamp)>,
    keep_raw: bool,
    unsafe_files: u32,
    failed: bool,
    source_dirs: Vec<PathBuf>,
}
impl Export {
    fn trace_files(&self, trace: &mut String, mkdir: Duration) -> (Duration, Duration, Duration, Duration) {
        let mut read = Duration::ZERO;
        let mut stage = Duration::ZERO;
        let mut create = mkdir;
        let mut write = Duration::ZERO;
        let mut slow = Vec::new();
        let files = self.files.iter().map(|m| (&m.relative, &m.time, true));
        let failed = self.failed_times.iter().map(|(path, time)| (path, time, false));
        for (i, (rel, time, ok)) in files.chain(failed).enumerate() {
            trace.push_str(if ok { "FILE " } else { "FILE_FAILED " });
            trace.push_str(&timed_row(rel, time, i));
            read += time.read + time.sanitize;
            stage += time.stage_io;
            create += time.create;
            write += time.write + time.flush;
            slow.push((i, rel, time));
        }
        slow.sort_by_key(|(_, _, t)| std::cmp::Reverse(t.total));
        trace.push_str("TOP_SLOW_FILES\n");
        for (i, rel, time) in slow.into_iter().take(8) {
            trace.push_str("SLOW ");
            trace.push_str(&timed_row(rel, time, i));
        }
        (read, stage, create, write)
    }
    fn copy(&mut self, usb: &Usb, src: PathBuf, relative: PathBuf, fmt: Format) {
        let start = Instant::now();
        if !clean(&src) || !regular(&src) {
            self.unsafe_files += 1;
            return;
        }
        let mut time = FileTime::default();
        let identity = stamp(&src);
        let lookup = start.elapsed();
        let result = identity.and_then(|identity| {
            Member::write(usb, relative.clone(), Some((src.clone(), identity)), &mut time, |out, time| {
                let start = Instant::now();
                let file = open_file(&src);
                time.read += start.elapsed();
                let name = src.file_name().and_then(|n| n.to_str()).ok_or_else(bad)?;
                render_reader(TimedReader(time, file?), name, fmt, out)
            })
        });
        match result {
            Ok(mut member) => {
                member.time.read += lookup;
                member.time.total += lookup;
                self.files.push(member);
            }
            Err(_) => {
                self.failed = true;
                time.read += lookup;
                time.total += lookup;
                self.failed_times.push((relative, time));
            }
        }
    }
    fn generated(&mut self, usb: &Usb, name: &str, data: &[u8]) -> io::Result<()> {
        let mut time = FileTime::default();
        let member = Member::write(usb, name.into(), None, &mut time, |out, time| {
            time.input = data.len() as u64;
            out.write_all(data)
        }).inspect_err(|_| self.failed_times.push((name.into(), time)))?;
        self.files.push(member);
        Ok(())
    }
    fn sync(&mut self, usb: &Usb) -> io::Result<()> {
        usb.check()?;
        // Write back the whole USB filesystem together, including directory entries.
        // File fsync still surfaces writeback errors on kernels with early syncfs semantics.
        usb.sync_entries()
    }
    fn verify(&mut self, usb: &Usb) -> io::Result<()> {
        for member in &self.files {
            interrupted()?;
            self.failed |= member.verify(usb).is_err();
        }
        usb.check()
    }
    fn dir(&mut self, usb: &Usb, src: &Path, relative: &Path, own: bool) -> io::Result<()> {
        if !safe_dir(src) {
            self.unsafe_files += 1;
            return Ok(());
        }
        usb.mkdir(relative)?;
        for item in fs::read_dir(src)? {
            let item = item?;
            let basename = item.file_name();
            let name = basename.to_str().unwrap_or("");
            if name.starts_with('.') {
                continue;
            }
            // Older captures may still be present in spool, before or a segment.
            let path = item.path();
            if state::raw_capture(&path) {
                if clean(&path) && regular(&path) {
                    if !self.keep_raw {
                        let identity = stamp(&path)?;
                        self.reclaim_files.push((path, identity));
                    }
                } else {
                    self.unsafe_files += 1;
                }
                continue;
            }
            if let Some(stem) = name.strip_suffix(".tmp") {
                if is_scrubbed_log_name(stem) {
                    continue;
                }
            }
            let fmt = if own && !name.ends_with(".bin") {
                if name.ends_with(".gz") {
                    Format::OwnGz
                } else {
                    Format::Own
                }
            } else if name.ends_with(".gz") || is_scrubbed_log_name(name) {
                if name.ends_with(".gz") {
                    Format::DetailGz
                } else {
                    Format::Detail
                }
            } else {
                Format::Bytes
            };
            self.copy(usb, path, relative.join(&basename), fmt);
        }
        self.source_dirs.push(src.to_owned());
        Ok(())
    }
}

#[derive(Default)]
struct Stats {
    count: u64,
    unclean: u64,
    gaps: u64,
    lost: u64,
    accepted: u64,
    seconds: u64,
    boots: u64,
    detail: u64,
    dropped: u64,
    lag: u64,
    prev_boot: String,
    first: String,
    last: String,
}
impl Stats {
    fn segment(&mut self, dir: &Path) {
        self.count += 1;
        self.last = dir.file_name().unwrap().to_string_lossy().into_owned();
        if self.first.is_empty() {
            self.first = self.last.clone();
        }
        if first(&dir.join("filter.done")) != "ok" {
            self.unclean += 1;
        }
        for name in ["filter.stats", "detail.stats"] {
            for row in contents(&dir.join(name)).lines() {
                let Some((k, v)) = row.split_once('=') else {
                    continue;
                };
                let Ok(n) = v.parse::<u64>() else { continue };
                match (name, k) {
                    ("filter.stats", "nav_discarded_lines" | "event_discarded_lines") => {
                        self.lost = self.lost.saturating_add(n)
                    }
                    ("filter.stats", "accepted_lines") => {
                        self.accepted = self.accepted.saturating_add(n)
                    }
                    ("detail.stats", "stored_lines") => self.detail = self.detail.saturating_add(n),
                    ("detail.stats", "rotated_out_lines" | "rate_dropped" | "write_failed") => {
                        self.dropped = self.dropped.saturating_add(n)
                    }
                    ("detail.stats", "max_lag_s") => self.lag = self.lag.max(n),
                    _ => (),
                }
            }
        }
        let seconds = |v: &str| v.split('.').next()?.parse::<u64>().ok();
        for row in contents(&dir.join("seg.meta")).lines() {
            if row == "ring_gap=1" {
                self.gaps += 1;
            }
            if let Some(b) = row.strip_prefix("boot_id=") {
                if self.prev_boot != b {
                    self.boots += 1;
                    self.prev_boot = b.to_owned();
                }
            }
            if let Some(start) = row.strip_prefix("start_uptime=").and_then(seconds) {
                self.seconds = self.seconds.saturating_add(
                    seconds(&first(&dir.join("hb")))
                        .unwrap_or(0)
                        .saturating_sub(start),
                );
            }
        }
    }
}
const SPOOL_DIR_LIMIT: usize = 8;

fn stage_own(base: &Path, mut inputs: Vec<(PathBuf, String)>) -> io::Result<()> {
    inputs.retain(|(_, name)| !state::raw_capture(Path::new(name)));
    for p in entries(&base.join("faults")) {
        let n = p
            .file_name()
            .unwrap_or_default()
            .to_string_lossy()
            .into_owned();
        if n.starts_with("fault-") && n.contains(".txt") {
            inputs.push((p, n));
        }
    }
    let spool = base.join("spool");
    // Reserve a slot for new files while keeping failed exports within the spool budget.
    let older: Vec<_> = entries(&spool).into_iter().filter(|p| safe_dir(p)).collect();
    let keep = SPOOL_DIR_LIMIT - usize::from(!inputs.is_empty());
    let evict = older.len().saturating_sub(keep);
    if evict > 0 {
        let lost = base.join("lost");
        let saved = first(&lost);
        let mut counters = saved.split_whitespace().map(|v| v.parse::<u64>().unwrap_or(0));
        let mut total = counters.next().unwrap_or(0);
        let mut kib = counters.next().unwrap_or(0);
        let sparse = counters.next().unwrap_or(0);
        for d in older.into_iter().take(evict) {
            let mut size = 0u64;
            for item in fs::read_dir(&d)? {
                let p = item?.path();
                let m = fs::symlink_metadata(&p)?;
                if !m.is_file() {
                    return Err(bad());
                }
                size = size.saturating_add(m.len() / 1024 + 1);
            }
            fs::remove_dir_all(&d)?;
            total = total.saturating_add(1);
            kib = kib.saturating_add(size);
            atomic(&lost, format!("{total} {kib} {sparse}\n").as_bytes(), 0o600)?;
            let marks = base.join("marks.txt");
            let mut lines = contents(&marks)
                .lines()
                .map(str::to_owned)
                .collect::<Vec<_>>();
            if lines.len() >= 256 {
                lines.drain(..lines.len() - 128);
            }
            let name = d.file_name().and_then(|n| n.to_str()).unwrap_or("-");
            lines.push(format!("kind=evict up={} spool={name} kib={size}", up_raw()));
            atomic(&marks, (lines.join("\n") + "\n").as_bytes(), 0o600)?;
        }
    }
    if inputs.is_empty() {
        return Ok(());
    }
    let seq = first(&base.join("seq")).parse::<u64>().unwrap_or(0);
    for i in 0..=9999 {
        let name = if i == 0 {
            format!("c{seq:06}")
        } else {
            format!("c{seq:06}-{i}")
        };
        let dir = spool.join(name);
        match fs::create_dir(&dir) {
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            r => r?,
        }
        for (p, n) in inputs {
            if !clean(&p) || !regular(&p) {
                return Err(bad());
            }
            fs::rename(p, dir.join(n))?;
        }
        return Ok(());
    }
    Err(bad())
}
fn restore_marks(base: &Path) -> io::Result<()> {
    let marks = base.join("marks.txt");
    let old = base.join("marks.save");
    if !regular(&old) {
        return Ok(());
    }
    if regular(&marks) {
        let mut rows = fs::read(&old)?;
        rows.extend(fs::read(&marks)?);
        atomic(&marks, &rows, 0o600)?;
        remove(&old)
    } else {
        fs::rename(old, marks)
    }
}
// 기준 시각에서 secs초 뒤. Instant 범위를 넘는 일은 없으므로 넘치면 기준 시각을 그대로 쓴다.
fn after(base: Instant, secs: u64) -> Instant {
    base.checked_add(Duration::from_secs(secs)).unwrap_or(base)
}
// 취소 신호를 50 ms 이하 간격으로 확인하며 기한까지 기다린다.
fn wait_until(deadline: Instant) -> io::Result<()> {
    loop {
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Ok(());
        }
        interrupted()?;
        std::thread::sleep(left.min(Duration::from_millis(50)));
    }
}
fn usb_log(src: &Path, name: &str) -> io::Result<(Vec<u8>, FileTime)> {
    let start_time = Instant::now();
    let mut f = open_file(src)?;
    let size = f.metadata()?.len();
    let start = if size / 1024 > 1024 {
        (size / 1024 - 256) * 1024
    } else {
        0
    };
    f.seek(SeekFrom::Start(start))?;
    let mut buf = Vec::new();
    f.take(size - start).read_to_end(&mut buf)?;
    let read = start_time.elapsed();
    let mut slice = buf.as_slice();
    if start != 0 {
        slice = slice.iter().position(|b| *b == b'\n').map_or(&[][..], |i| &slice[i + 1..]);
    }
    let rows: Vec<_> = slice.strip_suffix(b"\n").unwrap_or(slice)
        .rsplit(|b| *b == b'\n').take(if slice.is_empty() { 0 } else { 512 }).collect();
    let mut out = Vec::new();
    for row in rows.into_iter().rev() {
        let scrubbed = if row.len() > 512 {
            Cow::Borrowed(b"<WITHHELD>".as_slice())
        } else {
            crate::logd::export_line(name, row)
        };
        out.extend(
            scrubbed
                .iter()
                .take(400)
                .map(|v| if (32..127).contains(v) { *v } else { b'?' }),
        );
        out.push(b'\n');
    }
    let total = start_time.elapsed();
    Ok((out, FileTime { input: buf.len() as u64, read, sanitize: total - read, total, ..FileTime::default() }))
}

// Only names from the collector's vocabulary may appear in diagnostics. Spools
// and old segments can contain arbitrary filenames; give those an opaque ordinal.
fn trace_name(relative: &Path, index: usize) -> String {
    let digits = |v: &str, min, max| (min..=max).contains(&v.len()) && v.bytes().all(|b| b.is_ascii_digit());
    let known_dir = |dir: &str| {
        if matches!(dir, "seg" | "spool" | "before" | "nemesis") { return true; }
        if let Some(n) = dir.strip_prefix('s') { return digits(n, 6, 6); }
        dir.strip_prefix('c').is_some_and(|v| {
            let (n, suffix) = v.split_once('-').map_or((v, None), |(n,s)| (n,Some(s)));
            digits(n, 6, 6) && suffix.is_none_or(|s| digits(s, 1, 4))
        })
    };
    let mut parts = relative.iter().peekable();
    while let Some(part) = parts.next() {
        let s = part.to_str().unwrap_or("");
        let allowed = if parts.peek().is_some() {
            known_dir(s)
        } else {
            let stem = s.strip_suffix(".gz").unwrap_or(s);
            let stem = stem.rsplit_once('.').filter(|(_, n)| digits(n, 1, 1)).map_or(stem, |(v,_)| v);
            matches!(stem, "detail.txt" | "events.txt" | "events-first.txt" | "conn.txt" | "audio.txt"
                | "cluster.txt" | "nav.txt" | "navlog.txt" | "sessions.txt" | "procs.txt" | "services.txt"
                | "filter.stats" | "detail.stats" | "filter.done" | "detail.done" | "pcm.stats"
                | "seg.meta" | "seg.kib" | "fault.context" | "fault-context.txt" | "hb" | "marks.txt"
                | "aa.log" | "aa.1.log" | "cp.log" | "cp.1.log" | "navi.log" | "navi.1.log"
                | "usb-handler.log" | "usb-session.log" | "sysinfo.txt" | "collect-trace.txt" | "REPORT.txt"
                | "fault-aa-end.txt" | "fault-cp-end.txt" | "fault-audio.txt" | "fault-transport.txt"
                | "fault-wifi.txt" | "fault-usb.txt" | "fault-proc.txt")
        };
        if !allowed { return format!("member-{index}"); }
    }
    relative.to_string_lossy().into_owned()
}
fn file_row(m: &Member, index: usize) -> String {
    timed_row(&m.relative, &m.time, index)
}
fn timed_row(relative: &Path, t: &FileTime, index: usize) -> String {
    format!("rel={} in_b={} out_b={} read_ms={} sanitize_ms={} stage_io_ms={} create_ms={} write_ms={} flush_ms={} total_ms={}\n",
        trace_name(relative, index), t.input, t.out_written, t.read.as_millis(), t.sanitize.as_millis(),
        t.stage_io.as_millis(), t.create.as_millis(), t.write.as_millis(), t.flush.as_millis(), t.total.as_millis())
}
fn trace_step(trace: &mut String, step: &'static str, at: Instant) {
    trace.push_str(&format!("STEP name={step} wall_ms={}\n", at.elapsed().as_millis()));
}

struct Payload {
    stats: Stats,
    log_files: usize,
    usb_logs: usize,
    queue: String,
    sysinfo_time: Duration,
}
fn write_payload(usb: &Usb, exp: &mut Export, base: &Path, always: bool, trace: &mut String) -> io::Result<Payload> {
    let prepare = Instant::now();
    let segments = entries(&base.join("seg"))
        .into_iter()
        .filter(|p| {
            p.file_name()
                .is_some_and(|n| n.as_encoded_bytes().starts_with(b"s"))
        })
        .collect::<Vec<_>>();
    restore_marks(base)?;
    let saved = base.join("marks.save");
    if regular(&base.join("marks.txt")) {
        fs::rename(base.join("marks.txt"), &saved)?;
    }
    if always && !exp.failed && first(&runfile("paused")) != boot() {
        atomic(&runfile("lock/resume"), b"", 0o600)?;
        let _ = jobs::ensure_service();
    }
    let mut stats = Stats::default();
    trace_step(trace, "prepare_spool", prepare);
    usb.mkdir(Path::new("seg"))?;
    for d in segments {
        if !safe_dir(&d) {
            exp.unsafe_files += 1;
            continue;
        }
        if state::empty_segment(&d) && entries(&d).is_empty() {
            exp.source_dirs.push(d);
            continue;
        }
        stats.segment(&d);
        exp.dir(
            usb,
            &d,
            &Path::new("seg").join(d.file_name().unwrap()),
            false,
        )?;
    }
    if !entries(&base.join("spool")).is_empty() {
        usb.mkdir(Path::new("spool"))?;
        for d in entries(&base.join("spool")) {
            exp.dir(
                usb,
                &d,
                &Path::new("spool").join(d.file_name().unwrap()),
                true,
            )?;
        }
    }
    if !entries(&base.join("before")).is_empty() {
        exp.dir(usb, &base.join("before"), Path::new("before"), true)?;
    }
    if regular(&saved) {
        exp.copy(usb, saved, PathBuf::from("marks.txt"), Format::Bytes);
    }
    let log_files = exp.files.len();
    let mut usb_logs = 0;
    for (src, name) in [
        (
            "/data/nemesis/logs/usb-handler/usb-handler.log",
            "usb-handler.log",
        ),
        ("/data/nemesis/logs/usb-session.log", "usb-session.log"),
    ] {
        let Ok((data, t)) = usb_log(&path(src), name) else {
            continue;
        };
        if data.is_empty() {
            continue;
        }
        if usb_logs == 0 {
            usb.mkdir(Path::new("nemesis"))?;
        }
        let dst = format!("nemesis/{name}");
        exp.generated(usb, &dst, &data)?;
        let time = &mut exp.files.last_mut().ok_or_else(bad)?.time;
        time.input = t.input;
        time.read += t.read;
        time.sanitize += t.sanitize;
        time.total += t.total;
        usb_logs += 1;
    }
    let sysinfo_start = Instant::now();
    let info = info::summary(usb_logs, trace);
    let sysinfo_time = sysinfo_start.elapsed();
    let queue = info
        .lines()
        .find_map(|r| r.strip_prefix("nemesis_queue_rows="))
        .unwrap_or("0")
        .to_owned();
    exp.generated(usb, "sysinfo.txt", info.as_bytes())?;
    Ok(Payload { stats, log_files, usb_logs, queue, sysinfo_time })
}
fn archive(usb: &Usb, block_io: Option<&BlockIo>, always: bool, session: bool, started: Instant, trace: &mut String) -> io::Result<bool> {
    let gate_start = Instant::now();
    let base = path(LOG);
    atomic(&runfile("lock/collecting"), b"", 0o600)?;
    let flushed = session && !always;
    if flushed {
        crate::prop::set("persist.danpung.log", "0")?;
    }
    // 앱의 DanpungLog는 속성을 2초 캐시한다. 닫힌 게이트를 볼 때까지 쓴 줄이 필터에 닿도록
    // 정지 요청 전에 게이트부터 2초를 그대로 기다린다(외부 프로세스라 관측으로 단축하지 않는다).
    let gate = Instant::now();
    if flushed {
        wait_until(after(gate, 2))?;
    }
    trace_step(trace, "gate", gate_start);
    let stop = Instant::now();
    jobs::ready_stop()?;
    trace_step(trace, "ready_stop", stop);
    let drain = Instant::now();
    if jobs::drain_writers() != 0 || jobs::logger_running() || jobs::detail_live() {
        return Err(io::Error::other("기록 프로세스가 멈추지 않았습니다."));
    }
    trace_step(trace, "drain_writers", drain);
    let settle = Instant::now();
    // 세션 저장은 게이트에서 앱 파일 이동까지 최소 3초를 보장한다.
    // 원시 캡처는 내보내거나 이동하지 않으므로 별도 쓰기 주기를 기다리지 않는다.
    if flushed {
        wait_until(after(gate, 3))?;
    }
    trace_step(trace, "settle", settle);
    let write_start = Instant::now();
    let mut exp = Export {
        failed: stage_own(&base, state::own_files()).is_err(),
        keep_raw: dev_on(),
        ..Export::default()
    };
    let stage_time = write_start.elapsed();
    trace_step(trace, "stage_own", write_start);
    let payload = write_payload(usb, &mut exp, &base, always, trace);
    let (cpu_read, stage_io_time, create, write) = exp.trace_files(trace, usb.mkdir_time.get());
    let Payload { stats, log_files, usb_logs, queue, sysinfo_time } = payload?;
    let sync_start = Instant::now();
    exp.sync(usb)?;
    let verify_start = Instant::now();
    exp.verify(usb)?;
    let verified = Instant::now();
    let advice = usb.advise_time.get();
    let verify_time = verified.duration_since(verify_start).saturating_sub(advice);
    let phase = |report_tail: Duration| {
        let gate = write_start.duration_since(gate_start);
        let sync = verify_start.duration_since(sync_start);
        let measured = gate + stage_time + cpu_read + stage_io_time + create + write + sysinfo_time + sync + advice + verify_time + report_tail;
        let other = verified.duration_since(started) + report_tail;
        format!("COLLECT_PHASE_MS gate_drain={} stage_own={} read_sanitize={} stage_io={} usb_open_create={} usb_write_flush={} sysinfo={} syncfs={} fsync_fadvise={} cold_verify={} report_tail={} other={}\n",
            gate.as_millis(), stage_time.as_millis(), cpu_read.as_millis(), stage_io_time.as_millis(), create.as_millis(), write.as_millis(),
            sysinfo_time.as_millis(), sync.as_millis(), advice.as_millis(), verify_time.as_millis(), report_tail.as_millis(),
            other.saturating_sub(measured).as_millis())
    };
    let io_row = BlockIo::report(block_io);
    trace.push_str(&phase(verified.elapsed()));
    trace.push_str(&io_row);
    // The trace itself has a digest and a separate sync/read-back before REPORT can claim success.
    exp.generated(usb, "collect-trace.txt", trace.as_bytes())?;
    exp.sync(usb)?;
    let trace_member = exp.files.last().ok_or_else(bad)?;
    trace_member.verify(usb)?;
    trace.push_str("FILE ");
    trace.push_str(&file_row(trace_member, exp.files.len() - 1));
    let verify = if usb.warm.get() == 0 {
        "cold"
    } else {
        "cached"
    };
    usb.check()?;
    let lost_path = base.join("lost");
    let lost_before = first(&lost_path);
    let lost = lost_before
        .split_whitespace()
        .map(|v| v.parse::<u64>().unwrap_or(0))
        .collect::<Vec<_>>();
    let partial = stats.unclean > 0 || stats.gaps > 0 || exp.unsafe_files > 0;
    let result = if exp.failed {
        "FAILED"
    } else if partial {
        "PARTIAL"
    } else {
        "OK"
    };
    let label = |s: &str| {
        if s.is_empty() { "none".to_owned() }
        else if s.strip_prefix('s').is_some_and(|n| n.len() == 6 && n.bytes().all(|b| b.is_ascii_digit())) {
            s.to_owned()
        } else { "unknown".to_owned() }
    };
    let table = fs::read_to_string(path("/proc/self/mountinfo")).unwrap_or_default();
    let (fstype, opts) = mount_summary(&table, &usb.name);
    let report=format!("RESULT={result}\nstorage_tree=disabled\nrecording_result={result}\nnemesis_queue_rows={queue}\nsegments={} first={} last={} boots={} recorded_seconds={} files={log_files} accepted={} unclean={} ring_gaps={} ring_lost_lines={} evicted_segments={} evicted_sparse={} evicted_kib={} unsafe={} reverify={verify} usb_logs={usb_logs} detail_lines={} detail_lost={} detail_lag_s={} uptime={}\nUSB_MOUNT fstype={fstype} mount_opts={opts}\nCOLLECT_MS sanitize_write={} sync={} verify={} total={}\n",
        stats.count,label(&stats.first),label(&stats.last),stats.boots,stats.seconds,stats.accepted,stats.unclean,stats.gaps,stats.lost,lost.first().unwrap_or(&0),lost.get(2).unwrap_or(&0),lost.get(1).unwrap_or(&0),exp.unsafe_files,stats.detail,stats.dropped,stats.lag,up_raw(),
        sync_start.duration_since(write_start).as_millis(), verify_start.duration_since(sync_start).as_millis(), verified.duration_since(verify_start).as_millis(), verified.duration_since(started).as_millis());
    let report = report + &phase(verified.elapsed()) + &io_row;
    let final_report = (|| -> io::Result<()> {
        let member = Member::write(usb, "REPORT.txt".into(), None, &mut FileTime::default(), |out, t| {
            t.input = report.len() as u64;
            out.write_all(report.as_bytes())
        })?;
        usb.sync_entries()?;
        member.verify(usb)?;
        if verify == "cold" && usb.warm.get() != 0 {
            return Err(bad());
        }
        trace.push_str("FILE ");
        trace.push_str(&file_row(&member, exp.files.len()));
        if !exp.failed {
            for member in &exp.files {
                member.check_source()?;
            }
        }
        usb.check()
    })();
    if let Err(e) = final_report {
        let _ = remove(&usb.root().join("REPORT.txt"));
        return Err(e);
    }
    let report_tail = verified.elapsed();
    if exp.failed {
        trace.push_str(&format!("TAIL report_tail_ms={} reclaim_unlink_ms=0 internal_sync_ms=0\n", report_tail.as_millis()));
        return Err(bad());
    }
    let reclaim = Instant::now();
    for (src, identity) in exp
        .files
        .into_iter()
        .filter_map(|m| m.source)
        .chain(exp.reclaim_files)
    {
        if clean(&src) && stamp(&src).is_ok_and(|s| s == identity) {
            remove(&src)?;
        }
    }
    for d in exp.source_dirs {
        if d != base.join("before") && safe_dir(&d) {
            let _ = fs::remove_dir(d);
        }
    }
    if first(&lost_path) == lost_before {
        remove(&lost_path)?;
    }
    let reclaim_time = reclaim.elapsed();
    let internal = Instant::now();
    let sync = File::open(&base).and_then(|f| sync_fs(&f));
    let internal_time = internal.elapsed();
    let sync_rc = sync.map_or_else(|e| e.raw_os_error().unwrap_or(-1), |_| 0);
    trace.push_str(&format!("INTERNAL sync_rc={sync_rc}\n"));
    trace.push_str(&format!("TAIL report_tail_ms={} reclaim_unlink_ms={} internal_sync_ms={}\n",
        report_tail.as_millis(), reclaim_time.as_millis(), internal_time.as_millis()));
    Ok(partial)
}
pub(super) fn sysinfo() -> i32 {
    print!("{}", info::summary(0, &mut String::new()));
    0
}
pub(super) use info::health;
pub(super) fn run(explicit: Option<&str>, started: Instant, trace: &mut String) -> i32 {
    // 이 엔트리의 호출자는 전용 작업 자식이다. 부모가 상태 파일을 읽는 동안에도
    // TERM은 원본 보존과 기록 재개를 거쳐 표준 종료값 143으로 게시된다.
    unsafe extern "C" {
        fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    }
    for sig in [1, 2, 15] {
        unsafe {
            signal(sig, cancel);
        }
    }
    let pick = Instant::now();
    let name = match pick_usb(explicit) {
        Ok(name) => name,
        Err(e) => return refuse(&e.to_string()),
    };
    let block_io = BlockIo::sample(&name);
    trace_step(trace, "pick_usb", pick);
    let new_dir = Instant::now();
    let usb = match Usb::new(name) {
        Ok(u) => u,
        Err(e) => return refuse(&e.to_string()),
    };
    trace_step(trace, "create_root", new_dir);
    let always = prop("persist.danpung.lane.log") == "1";
    let session = regular(&path(LOG).join("session"));
    let info_only = !always && !session && !unsaved();
    let result = archive(&usb, block_io.as_ref(), always, session, started, trace);
    let _ = remove(&runfile("lock/collecting"));
    let _ = remove(&runfile("lock/resume"));
    if result.is_err() {
        let _ = restore_marks(&path(LOG));
    }
    if always {
        let _ = remove(&path(LOG).join("session"));
        if first(&runfile("paused")) != boot() && !jobs::ensure_service() {
            return refuse("상시 기록을 다시 시작하지 못했습니다. 진단 탭의 상태를 확인하세요.");
        }
    } else if session {
        if result.is_ok() {
            if jobs::end_session().is_err() {
                return refuse("저장 후 기록을 종료하지 못했습니다.");
            }
        } else if crate::prop::set("persist.danpung.log", "1").is_err() || !jobs::ensure_service() {
            return refuse("USB 저장과 기록 재개에 실패했습니다. 진단 탭의 상태를 확인하세요.");
        }
    }
    if result.is_err() {
        if let sig @ 1..=31 = CANCELLED.load(Ordering::Relaxed) {
            return 128 + sig;
        }
    }
    match result {
        Ok(partial) => {
            let message = if partial {
                "일부 구간에 빠진 부분이 있을 수 있지만 저장을 마쳤습니다."
            } else if info_only {
                "일반 기록 없이 기기 정보를 저장했습니다."
            } else {
                "저장 완료."
            };
            println!("{message} {}. 이제 USB를 빼도 됩니다.", usb.dir);
            0
        }
        Err(e) => refuse(&format!("USB 저장 실패. 기록은 기기에 남아 있습니다. {e}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // 0.9.7-r3 이전 구현(비트 반복 CRC·비트 단위 허프만·줄 복사 정제)을 그대로 보존한 차분 기준.
    mod oracle {
        #![allow(dead_code)]
        use super::super::*;

        pub(super) fn crc32_ieee(bytes: &[u8]) -> u32 {
            let mut crc = 0xFFFF_FFFFu32;
            for &b in bytes {
                crc ^= u32::from(b);
                for _ in 0..8 {
                    crc = if crc & 1 != 0 {
                        (crc >> 1) ^ 0xEDB8_8320
                    } else {
                        crc >> 1
                    };
                }
            }
            !crc
        }

        pub(super) struct Bits<'a> {
            pub(super) data: &'a [u8],
            pub(super) pos: usize,
            pub(super) buf: u64,
            pub(super) cnt: u32,
        }

        impl<'a> Bits<'a> {
            pub(super) fn new(data: &'a [u8]) -> Self {
                Self {
                    data,
                    pos: 0,
                    buf: 0,
                    cnt: 0,
                }
            }
            pub(super) fn has_more_bytes(&self) -> bool {
                self.cnt >= 8 || self.pos < self.data.len()
            }
            pub(super) fn read_lsb(&mut self, n: u32) -> io::Result<u32> {
                if n == 0 {
                    return Ok(0);
                }
                while self.cnt < n && self.pos < self.data.len() {
                    self.buf |= u64::from(self.data[self.pos]) << self.cnt;
                    self.pos += 1;
                    self.cnt += 8;
                }
                if self.cnt < n {
                    return Err(bad());
                }
                let v = (self.buf & ((1u64 << n) - 1)) as u32;
                self.buf >>= n;
                self.cnt -= n;
                Ok(v)
            }
            pub(super) fn align_byte(&mut self) {
                let drop_bits = self.cnt & 7;
                self.buf >>= drop_bits;
                self.cnt -= drop_bits;
            }
            pub(super) fn read_u8(&mut self) -> io::Result<u8> {
                Ok(self.read_lsb(8)? as u8)
            }
            pub(super) fn read_u16_le(&mut self) -> io::Result<u16> {
                Ok(self.read_lsb(16)? as u16)
            }
            pub(super) fn read_u32_le(&mut self) -> io::Result<u32> {
                let lo = self.read_lsb(16)?;
                let hi = self.read_lsb(16)?;
                Ok(lo | (hi << 16))
            }
        }

        pub(super) struct HuffTable {
            pub(super) count: [u16; 16],
            pub(super) symbols: Vec<u16>,
        }

        impl HuffTable {
            pub(super) fn build(lengths: &[u8]) -> io::Result<Self> {
                let mut count = [0u16; 16];
                for &len in lengths {
                    if len > 15 {
                        return Err(bad());
                    }
                    if len > 0 {
                        count[usize::from(len)] += 1;
                    }
                }
                let mut left = 1i32;
                for &c in &count[1..=15] {
                    left = (left << 1) - i32::from(c);
                    if left < 0 {
                        return Err(bad());
                    }
                }
                let mut offsets = [0u16; 16];
                for len in 1..15 {
                    offsets[len + 1] = offsets[len] + count[len];
                }
                let total = usize::from(offsets[15] + count[15]);
                let mut symbols = vec![0u16; total];
                for (sym, &len) in lengths.iter().enumerate() {
                    if len > 0 {
                        let slot = usize::from(offsets[usize::from(len)]);
                        symbols[slot] = sym as u16;
                        offsets[usize::from(len)] += 1;
                    }
                }
                Ok(Self { count, symbols })
            }
            pub(super) fn decode(&self, bits: &mut Bits<'_>) -> io::Result<u16> {
                let mut code = 0i32;
                let mut first = 0i32;
                let mut index = 0usize;
                for len in 1..=15 {
                    code |= bits.read_lsb(1)? as i32;
                    let cnt = i32::from(self.count[len]);
                    if code - first < cnt {
                        return Ok(self.symbols[index + (code - first) as usize]);
                    }
                    index += cnt as usize;
                    first = (first + cnt) << 1;
                    code <<= 1;
                }
                Err(bad())
            }
        }

        pub(super) fn inflate_huff(
            bits: &mut Bits<'_>,
            lit_table: &HuffTable,
            dist_table: &HuffTable,
            out: &mut Vec<u8>,
            max_out: usize,
        ) -> io::Result<()> {
            loop {
                let sym = usize::from(lit_table.decode(bits)?);
                if sym < 256 {
                    if out.len() >= max_out {
                        return Err(bad());
                    }
                    out.push(sym as u8);
                } else if sym == 256 {
                    return Ok(());
                } else if sym <= 285 {
                    let (base_len, extra_len) = LEN_TABLE[sym - 257];
                    let len = base_len + bits.read_lsb(extra_len)? as usize;
                    let dist_sym = usize::from(dist_table.decode(bits)?);
                    if dist_sym >= DIST_TABLE.len() {
                        return Err(bad());
                    }
                    let (base_dist, extra_dist) = DIST_TABLE[dist_sym];
                    let dist = base_dist + bits.read_lsb(extra_dist)? as usize;
                    if dist == 0 || dist > out.len() || out.len() + len > max_out {
                        return Err(bad());
                    }
                    for _ in 0..len {
                        let b = out[out.len() - dist];
                        out.push(b);
                    }
                } else {
                    return Err(bad());
                }
            }
        }

        pub(super) fn gzip_decode(compressed: &[u8], max_out: usize) -> io::Result<Vec<u8>> {
            if compressed.is_empty() {
                return Err(bad());
            }
            let mut bits = Bits::new(compressed);
            let mut total_out = Vec::new();
            while bits.has_more_bytes() {
                let id1 = bits.read_u8()?;
                let id2 = bits.read_u8()?;
                let cm = bits.read_u8()?;
                let flg = bits.read_u8()?;
                if id1 != 0x1f || id2 != 0x8b || cm != 0x08 || (flg & 0xE0) != 0 {
                    return Err(bad());
                }
                for _ in 0..6 {
                    let _ = bits.read_u8()?;
                }
                if (flg & 0x04) != 0 {
                    let xlen = bits.read_u16_le()?;
                    for _ in 0..xlen {
                        let _ = bits.read_u8()?;
                    }
                }
                if (flg & 0x08) != 0 {
                    while bits.read_u8()? != 0 {}
                }
                if (flg & 0x10) != 0 {
                    while bits.read_u8()? != 0 {}
                }
                if (flg & 0x02) != 0 {
                    let _ = bits.read_u16_le()?;
                }
                let member_start = total_out.len();
                loop {
                    let bfinal = bits.read_lsb(1)?;
                    match bits.read_lsb(2)? {
                        0 => {
                            bits.align_byte();
                            let len = bits.read_u16_le()?;
                            let nlen = bits.read_u16_le()?;
                            if (len ^ nlen) != 0xFFFF || total_out.len() + usize::from(len) > max_out {
                                return Err(bad());
                            }
                            for _ in 0..len {
                                total_out.push(bits.read_u8()?);
                            }
                        }
                        1 => {
                            let mut lit_lens = [0u8; 288];
                            lit_lens[..144].fill(8);
                            lit_lens[144..256].fill(9);
                            lit_lens[256..280].fill(7);
                            lit_lens[280..288].fill(8);
                            let dist_lens = [5u8; 32];
                            let lit_table = HuffTable::build(&lit_lens)?;
                            let dist_table = HuffTable::build(&dist_lens)?;
                            inflate_huff(&mut bits, &lit_table, &dist_table, &mut total_out, max_out)?;
                        }
                        2 => {
                            let hlit = bits.read_lsb(5)? as usize + 257;
                            let hdist = bits.read_lsb(5)? as usize + 1;
                            let hclen = bits.read_lsb(4)? as usize + 4;
                            if hlit > 286 || hdist > 32 {
                                return Err(bad());
                            }
                            const ORDER: [usize; 19] = [
                                16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
                            ];
                            let mut cl_lens = [0u8; 19];
                            for &slot in &ORDER[..hclen] {
                                cl_lens[slot] = bits.read_lsb(3)? as u8;
                            }
                            let cl_table = HuffTable::build(&cl_lens)?;
                            let mut all_lens = vec![0u8; hlit + hdist];
                            let mut idx = 0usize;
                            while idx < all_lens.len() {
                                match cl_table.decode(&mut bits)? {
                                    sym @ 0..=15 => {
                                        all_lens[idx] = sym as u8;
                                        idx += 1;
                                    }
                                    16 => {
                                        if idx == 0 {
                                            return Err(bad());
                                        }
                                        let prev = all_lens[idx - 1];
                                        let rep = 3 + bits.read_lsb(2)? as usize;
                                        if idx + rep > all_lens.len() {
                                            return Err(bad());
                                        }
                                        all_lens[idx..idx + rep].fill(prev);
                                        idx += rep;
                                    }
                                    17 => {
                                        let rep = 3 + bits.read_lsb(3)? as usize;
                                        if idx + rep > all_lens.len() {
                                            return Err(bad());
                                        }
                                        idx += rep;
                                    }
                                    18 => {
                                        let rep = 11 + bits.read_lsb(7)? as usize;
                                        if idx + rep > all_lens.len() {
                                            return Err(bad());
                                        }
                                        idx += rep;
                                    }
                                    _ => return Err(bad()),
                                }
                            }
                            if all_lens[256] == 0 {
                                return Err(bad());
                            }
                            let lit_table = HuffTable::build(&all_lens[..hlit])?;
                            let dist_table = HuffTable::build(&all_lens[hlit..])?;
                            inflate_huff(&mut bits, &lit_table, &dist_table, &mut total_out, max_out)?;
                        }
                        _ => return Err(bad()),
                    }
                    if bfinal == 1 {
                        break;
                    }
                }
                bits.align_byte();
                let expected_crc = bits.read_u32_le()?;
                let expected_isize = bits.read_u32_le()?;
                let member_slice = &total_out[member_start..];
                if crc32_ieee(member_slice) != expected_crc
                    || (member_slice.len() as u32) != expected_isize
                {
                    return Err(bad());
                }
            }
            Ok(total_out)
        }

        pub(super) struct BitWriter {
            pub(super) out: Vec<u8>,
            pub(super) buf: u32,
            pub(super) cnt: u32,
        }

        impl BitWriter {
            pub(super) fn with_header() -> Self {
                Self {
                    out: vec![0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0x00, 0x03],
                    buf: 0,
                    cnt: 0,
                }
            }
            pub(super) fn write_lsb(&mut self, val: u32, n: u32) {
                if n == 0 {
                    return;
                }
                let mask = if n == 32 { u32::MAX } else { (1u32 << n) - 1 };
                self.buf |= (val & mask) << self.cnt;
                self.cnt += n;
                while self.cnt >= 8 {
                    self.out.push(self.buf as u8);
                    self.buf >>= 8;
                    self.cnt -= 8;
                }
            }
            pub(super) fn write_huff_msb(&mut self, code: u32, n: u32) {
                for shift in (0..n).rev() {
                    self.write_lsb((code >> shift) & 1, 1);
                }
            }
            pub(super) fn write_fixed_sym(&mut self, sym: usize) {
                match sym {
                    0..=143 => self.write_huff_msb(0x30 + sym as u32, 8),
                    144..=255 => self.write_huff_msb(0x190 + (sym - 144) as u32, 9),
                    256..=279 => self.write_huff_msb((sym - 256) as u32, 7),
                    _ => self.write_huff_msb(0xC0 + (sym - 280) as u32, 8),
                }
            }
            pub(super) fn finish(mut self, crc: u32, isize_val: u32) -> Vec<u8> {
                if self.cnt > 0 {
                    self.out.push(self.buf as u8);
                    self.buf = 0;
                    self.cnt = 0;
                }
                self.out.extend_from_slice(&crc.to_le_bytes());
                self.out.extend_from_slice(&isize_val.to_le_bytes());
                self.out
            }
        }

        pub(super) fn encode_len_code(len: usize) -> (usize, u32, u32) {
            if len == 258 {
                return (285, 0, 0);
            }
            for (i, &(base, extra)) in LEN_TABLE[..28].iter().enumerate().rev() {
                if len >= base {
                    return (257 + i, (len - base) as u32, extra);
                }
            }
            (257, 0, 0)
        }

        pub(super) fn encode_dist_code(dist: usize) -> (u32, u32, u32) {
            for (i, &(base, extra)) in DIST_TABLE.iter().enumerate().rev() {
                if dist >= base {
                    return (i as u32, (dist - base) as u32, extra);
                }
            }
            (0, 0, 0)
        }

        pub(super) fn gzip_encode(plain: &[u8]) -> Vec<u8> {
            let mut bw = BitWriter::with_header();
            bw.write_lsb(1, 1); // BFINAL = 1
            bw.write_lsb(1, 2); // BTYPE = 01 (Fixed Huffman)
            let mut head = [usize::MAX; 4096];
            let hash3 = |s: &[u8]| -> usize {
                (((usize::from(s[0]) << 8) ^ (usize::from(s[1]) << 4) ^ usize::from(s[2]))
                    .wrapping_mul(2654435761))
                    & 4095
            };
            let mut i = 0usize;
            while i < plain.len() {
                if i + 3 <= plain.len() {
                    let h = hash3(&plain[i..i + 3]);
                    let prev = head[h];
                    head[h] = i;
                    if prev != usize::MAX && i - prev <= 32768 && plain[prev..prev + 3] == plain[i..i + 3]
                    {
                        let max_len = (plain.len() - i).min(258);
                        let mut mlen = 3usize;
                        while mlen < max_len && plain[prev + mlen] == plain[i + mlen] {
                            mlen += 1;
                        }
                        let dist = i - prev;
                        let (lsym, lextra_val, lextra_bits) = encode_len_code(mlen);
                        bw.write_fixed_sym(lsym);
                        bw.write_lsb(lextra_val, lextra_bits);
                        let (dsym, dextra_val, dextra_bits) = encode_dist_code(dist);
                        bw.write_huff_msb(dsym, 5);
                        bw.write_lsb(dextra_val, dextra_bits);
                        for step in 1..mlen {
                            if i + step + 3 <= plain.len() {
                                head[hash3(&plain[i + step..i + step + 3])] = i + step;
                            }
                        }
                        i += mlen;
                        continue;
                    }
                }
                bw.write_fixed_sym(usize::from(plain[i]));
                i += 1;
            }
            bw.write_fixed_sym(256); // EOB
            bw.finish(crc32_ieee(plain), plain.len() as u32)
        }

        pub(super) fn normalized(name: &str, line: &[u8], format: Format) -> Vec<u8> {
            let mut row = line.to_vec();
            if matches!(format, Format::Own | Format::OwnGz) {
                let mut i = 0;
                while i < row.len() {
                    if row[i..].starts_with(b"road=") {
                        let start = i + 5;
                        let n = row[start..]
                            .iter()
                            .take_while(|v| v.is_ascii_digit())
                            .count();
                        if n > 0 && row.get(start + n) == Some(&b':') {
                            let end = row[start..]
                                .iter()
                                .position(|b| b.is_ascii_whitespace())
                                .map_or(row.len(), |o| o + start);
                            row.splice(start..end, b"<masked>".iter().copied());
                            i = start + 8;
                            continue;
                        }
                    }
                    i += 1;
                }
            }
            let logical = name.strip_suffix(".gz").unwrap_or(name);
            crate::logd::export_line_oracle(logical, &row).into_owned()
        }

        pub(super) fn scrub_reader_lines(
            mut reader: impl BufRead,
            name: &str,
            format: Format,
            out: &mut impl Write,
        ) -> io::Result<()> {
            let mut row = Vec::new();
            loop {
                interrupted()?;
                row.clear();
                if (&mut reader).take(16385).read_until(b'\n', &mut row)? == 0 {
                    break;
                }
                if row.last() == Some(&b'\n') {
                    row.pop();
                }
                if row.len() > 16384 {
                    reader.skip_until(b'\n')?;
                    out.write_all(b"<WITHHELD>")?;
                } else {
                    out.write_all(&normalized(name, &row, format))?;
                }
                out.write_all(b"\n")?;
            }
            Ok(())
        }

        pub(super) fn render(src: &Path, format: Format, out: &mut impl Write) -> io::Result<()> {
            interrupted()?;
            let mut f = open_file(src)?;
            if format == Format::Bytes {
                let mut block = [0u8; 32768];
                loop {
                    interrupted()?;
                    let n = f.read(&mut block)?;
                    if n == 0 {
                        return Ok(());
                    }
                    out.write_all(&block[..n])?;
                }
            }
            let name = src.file_name().and_then(|s| s.to_str()).ok_or_else(bad)?;
            if matches!(format, Format::DetailGz | Format::OwnGz) {
                let mut compressed = Vec::new();
                (&mut f)
                    .take(MAX_GZIP_SRC_BYTES + 1)
                    .read_to_end(&mut compressed)?;
                let scrubbed_plain = if compressed.len() as u64 <= MAX_GZIP_SRC_BYTES {
                    if let Ok(plain) = gzip_decode(&compressed, MAX_GUNZIP_BYTES) {
                        let mut buf = Vec::with_capacity(plain.len());
                        scrub_reader_lines(BufReader::new(plain.as_slice()), name, format, &mut buf)?;
                        buf
                    } else {
                        b"<WITHHELD>\n".to_vec()
                    }
                } else {
                    b"<WITHHELD>\n".to_vec()
                };
                out.write_all(&gzip_encode(&scrubbed_plain))?;
                return Ok(());
            }
            scrub_reader_lines(BufReader::new(f), name, format, out)
        }
    }

    const ZLIB_DYNAMIC: &[u8] = &[
        0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x0a, 0x8d, 0x97, 0x4d, 0x8a, 0x1b, 0x41,
        0x0c, 0x85, 0xf7, 0x39, 0x45, 0x5f, 0xc0, 0x85, 0xf4, 0x54, 0xbf, 0x03, 0xde, 0x05, 0x42, 0x36,
        0xb9, 0x43, 0x83, 0x1d, 0x67, 0xc0, 0xe9, 0x09, 0x66, 0x9c, 0xf3, 0x47, 0x89, 0x37, 0xe3, 0xb4,
        0x84, 0x0a, 0x3c, 0xde, 0x18, 0xe6, 0x83, 0xf7, 0x8a, 0x8f, 0x27, 0xc6, 0x81, 0x69, 0xa1, 0xf1,
        0x42, 0xa4, 0x9f, 0x44, 0x44, 0x0b, 0xff, 0xfb, 0xe3, 0xe5, 0xeb, 0xf2, 0x79, 0xdd, 0x7e, 0xdd,
        0xb7, 0xcb, 0xb7, 0xf5, 0xf7, 0xcb, 0x72, 0x7b, 0x5b, 0x4f, 0x47, 0xfd, 0x89, 0x5e, 0xbe, 0xac,
        0xdb, 0x65, 0x5b, 0x7f, 0x1e, 0x4e, 0xeb, 0xf9, 0xf6, 0x46, 0xcb, 0x75, 0xdd, 0xce, 0x47, 0x5a,
        0x4e, 0xaf, 0xeb, 0x75, 0x21, 0xa6, 0xc3, 0x18, 0xbd, 0x1f, 0x5a, 0xd3, 0x7f, 0xf2, 0x7e, 0xbf,
        0x6d, 0xc7, 0xeb, 0xf9, 0xfb, 0xfb, 0x27, 0xfe, 0x48, 0x61, 0xa5, 0xb4, 0x80, 0xc2, 0xcf, 0x14,
        0x7e, 0x50, 0x78, 0x4f, 0xe1, 0x07, 0xe5, 0xf6, 0x7a, 0xf9, 0xf1, 0x1f, 0x06, 0x89, 0x38, 0x07,
        0x18, 0x3c, 0x63, 0xf0, 0xc0, 0x60, 0x8f, 0xc1, 0x03, 0x73, 0xff, 0xfb, 0xfd, 0x8c, 0x91, 0x44,
        0xe0, 0x00, 0x23, 0xcf, 0x18, 0x79, 0x60, 0x64, 0x8f, 0x11, 0x2f, 0xb3, 0xac, 0x94, 0x1e, 0x50,
        0xf2, 0x33, 0x25, 0xbb, 0xcd, 0x64, 0x37, 0xb3, 0x92, 0x48, 0x4a, 0x80, 0x29, 0xe6, 0x03, 0x30,
        0xaa, 0x29, 0x6e, 0x66, 0x35, 0x51, 0x46, 0x80, 0xa9, 0xe6, 0x0b, 0x30, 0xaa, 0xa9, 0x5e, 0x66,
        0x4d, 0x29, 0x23, 0xa0, 0x34, 0xf3, 0x01, 0x18, 0xcd, 0x34, 0x37, 0xb3, 0x9e, 0xa8, 0xd4, 0x00,
        0xd3, 0xcd, 0x07, 0x60, 0x54, 0xd3, 0xdd, 0xcc, 0x46, 0xa2, 0x2a, 0x01, 0x66, 0x98, 0x2f, 0xc0,
        0xa8, 0x66, 0x38, 0x99, 0xb1, 0x1a, 0xa0, 0x05, 0x06, 0x60, 0xdb, 0x00, 0xfb, 0x66, 0x98, 0xbc,
        0xcc, 0x58, 0x15, 0xd0, 0x02, 0x05, 0xb0, 0xad, 0x80, 0x7d, 0x35, 0xcc, 0x5e, 0x66, 0xac, 0x0a,
        0xe8, 0x81, 0x02, 0xd8, 0x56, 0xc0, 0xbe, 0x1a, 0x86, 0x97, 0x99, 0x1a, 0x60, 0x04, 0x06, 0x60,
        0xdb, 0x00, 0xfb, 0x66, 0x58, 0xdc, 0xcc, 0x54, 0x01, 0x23, 0x50, 0x00, 0xdb, 0x0a, 0x30, 0xaa,
        0xc9, 0x6e, 0x66, 0x25, 0x31, 0x05, 0x0a, 0x60, 0x5b, 0x01, 0x46, 0x35, 0xc5, 0xcb, 0xac, 0x26,
        0xe6, 0xc0, 0x00, 0x6c, 0x1b, 0xc0, 0x68, 0xa6, 0xba, 0x99, 0x35, 0xc5, 0x04, 0x0a, 0x60, 0x5b,
        0x01, 0x46, 0x35, 0xcd, 0xcd, 0xac, 0x27, 0x46, 0xa0, 0x00, 0xb6, 0x15, 0x60, 0x54, 0xd3, 0xbd,
        0xcc, 0x46, 0x62, 0x09, 0x0c, 0xc0, 0xb6, 0x01, 0x8c, 0x66, 0x86, 0x97, 0x19, 0x28, 0x71, 0x0e,
        0x14, 0x80, 0xd9, 0x11, 0x00, 0xf2, 0x32, 0x03, 0x2b, 0x26, 0x50, 0x00, 0x66, 0x57, 0x00, 0xd8,
        0xc9, 0x0c, 0x48, 0x5c, 0x02, 0x03, 0x60, 0x76, 0x04, 0x00, 0x6e, 0x66, 0x92, 0xb8, 0x06, 0x0a,
        0xc0, 0xec, 0x08, 0x80, 0xb8, 0x99, 0x65, 0xc5, 0x04, 0x0a, 0xc0, 0xec, 0x0a, 0x40, 0xf6, 0x32,
        0x53, 0x03, 0xb4, 0xc0, 0x00, 0x98, 0x1d, 0x01, 0x28, 0x6e, 0x66, 0xaa, 0x80, 0x1e, 0x28, 0x00,
        0xb3, 0x23, 0x00, 0xd5, 0xcd, 0x4c, 0x15, 0xd0, 0x03, 0x05, 0x60, 0x76, 0x05, 0xa0, 0x79, 0x99,
        0xa9, 0x01, 0x46, 0x60, 0x00, 0xcc, 0x8e, 0x00, 0x74, 0x37, 0xb3, 0x91, 0x40, 0x81, 0x02, 0x30,
        0x3b, 0x02, 0x30, 0xbc, 0xcc, 0x84, 0x12, 0x38, 0x50, 0x80, 0xcc, 0xae, 0x00, 0xf1, 0xee, 0x00,
        0x61, 0xa5, 0x04, 0x06, 0x90, 0xd9, 0x11, 0x20, 0xee, 0x1d, 0x20, 0x48, 0x40, 0xa0, 0x00, 0x99,
        0x1d, 0x01, 0xe2, 0xde, 0x01, 0x22, 0x09, 0x12, 0x28, 0x40, 0x66, 0x57, 0x80, 0x78, 0x77, 0x80,
        0x64, 0xa5, 0x04, 0x06, 0x90, 0xd9, 0x11, 0x20, 0xee, 0x1d, 0x20, 0x25, 0x21, 0x07, 0x0a, 0x90,
        0xd9, 0x11, 0x20, 0xee, 0x1d, 0x20, 0x35, 0xa1, 0x04, 0x0a, 0x90, 0xd9, 0x15, 0x20, 0xde, 0x1d,
        0x20, 0x4d, 0x29, 0x81, 0x01, 0x64, 0x76, 0x04, 0x88, 0x7b, 0x07, 0x48, 0x4f, 0xa8, 0x81, 0x02,
        0x64, 0x76, 0x04, 0x88, 0x7b, 0x07, 0x88, 0x2a, 0xa0, 0x05, 0x0a, 0x90, 0xd9, 0x15, 0x20, 0x1f,
        0xef, 0x80, 0x3f, 0x30, 0x78, 0x17, 0x7a, 0x0a, 0x10, 0x00, 0x00,
    ];
    const ZLIB_STORED: &[u8] = &[
        0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0x0a, 0x01, 0x2c, 0x01, 0xd3, 0xfe, 0x31,
        0x32, 0x2d, 0x31, 0x30, 0x20, 0x30, 0x39, 0x3a, 0x30, 0x30, 0x3a, 0x30, 0x30, 0x2e, 0x30, 0x30,
        0x30, 0x20, 0x31, 0x30, 0x30, 0x20, 0x31, 0x30, 0x31, 0x20, 0x49, 0x20, 0x44, 0x61, 0x6e, 0x70,
        0x75, 0x6e, 0x67, 0x4e, 0x61, 0x76, 0x3a, 0x20, 0x72, 0x6f, 0x61, 0x64, 0x3d, 0x31, 0x30, 0x30,
        0x30, 0x3a, 0x47, 0x61, 0x6e, 0x67, 0x6e, 0x61, 0x6d, 0x2d, 0x64, 0x61, 0x65, 0x72, 0x6f, 0x30,
        0x20, 0x6c, 0x61, 0x6e, 0x65, 0x3d, 0x30, 0x20, 0x64, 0x69, 0x61, 0x6c, 0x20, 0x30, 0x31, 0x30,
        0x2d, 0x39, 0x39, 0x38, 0x38, 0x2d, 0x37, 0x37, 0x30, 0x30, 0x20, 0x74, 0x75, 0x72, 0x6e, 0x3d,
        0x6c, 0x65, 0x66, 0x74, 0x0a, 0x31, 0x32, 0x2d, 0x31, 0x30, 0x20, 0x30, 0x39, 0x3a, 0x30, 0x30,
        0x3a, 0x30, 0x31, 0x2e, 0x30, 0x30, 0x37, 0x20, 0x31, 0x30, 0x30, 0x20, 0x31, 0x30, 0x31, 0x20,
        0x49, 0x20, 0x44, 0x61, 0x6e, 0x70, 0x75, 0x6e, 0x67, 0x4e, 0x61, 0x76, 0x3a, 0x20, 0x72, 0x6f,
        0x61, 0x64, 0x3d, 0x31, 0x30, 0x30, 0x31, 0x3a, 0x47, 0x61, 0x6e, 0x67, 0x6e, 0x61, 0x6d, 0x2d,
        0x64, 0x61, 0x65, 0x72, 0x6f, 0x31, 0x20, 0x6c, 0x61, 0x6e, 0x65, 0x3d, 0x31, 0x20, 0x64, 0x69,
        0x61, 0x6c, 0x20, 0x30, 0x31, 0x30, 0x2d, 0x39, 0x39, 0x38, 0x38, 0x2d, 0x37, 0x37, 0x30, 0x31,
        0x20, 0x74, 0x75, 0x72, 0x6e, 0x3d, 0x72, 0x69, 0x67, 0x68, 0x74, 0x0a, 0x31, 0x32, 0x2d, 0x31,
        0x30, 0x20, 0x30, 0x39, 0x3a, 0x30, 0x30, 0x3a, 0x30, 0x32, 0x2e, 0x30, 0x31, 0x34, 0x20, 0x31,
        0x30, 0x30, 0x20, 0x31, 0x30, 0x31, 0x20, 0x49, 0x20, 0x44, 0x61, 0x6e, 0x70, 0x75, 0x6e, 0x67,
        0x4e, 0x61, 0x76, 0x3a, 0x20, 0x72, 0x6f, 0x61, 0x64, 0x3d, 0x31, 0x30, 0x30, 0x32, 0x3a, 0x47,
        0x61, 0x6e, 0x67, 0x6e, 0x61, 0x6d, 0x2d, 0x64, 0x61, 0x65, 0x72, 0x6f, 0x32, 0x20, 0x6c, 0x61,
        0x6e, 0x65, 0x3d, 0x32, 0x20, 0x64, 0x69, 0x61, 0x6c, 0x20, 0x30, 0x31, 0x30, 0x2d, 0x39, 0x39,
        0x38, 0x38, 0x2d, 0x37, 0x37, 0x30, 0x32, 0x20, 0x74, 0x75, 0x72, 0x54, 0x96, 0xe5, 0xfd, 0x2c,
        0x01, 0x00, 0x00,
    ];
    const ZLIB_HUFFMAN_ONLY: &[u8] = &[
        0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02, 0x0a, 0x05, 0xc1, 0x4d, 0xca, 0x2b, 0x21,
        0x10, 0x05, 0xd0, 0x79, 0x56, 0x71, 0x37, 0x60, 0xb8, 0x65, 0x02, 0xfe, 0x80, 0xb3, 0x40, 0xe8,
        0x49, 0xf6, 0x50, 0xa0, 0x9f, 0xaf, 0xc1, 0x54, 0x07, 0x69, 0x7b, 0xfd, 0xef, 0x1c, 0xf1, 0x4e,
        0x08, 0xa6, 0x4c, 0x66, 0xf2, 0x4e, 0x12, 0x42, 0x42, 0x28, 0xd8, 0xf0, 0x52, 0xfb, 0x2d, 0xeb,
        0x1f, 0xbd, 0x32, 0xe6, 0xa1, 0xb5, 0x08, 0xc9, 0xfc, 0x56, 0xeb, 0xa6, 0x5f, 0x57, 0xb5, 0xcd,
        0x83, 0x18, 0x6a, 0xad, 0x10, 0x75, 0xd7, 0x01, 0x0a, 0x5d, 0x4a, 0x31, 0xba, 0x10, 0x48, 0x9c,
        0x6b, 0x5a, 0x19, 0xed, 0xef, 0xbc, 0x89, 0x77, 0x42, 0x30, 0x65, 0x32, 0x53, 0xee, 0x64, 0x80,
        0x90, 0x10, 0x0a, 0x36, 0xbc, 0xd4, 0x7e, 0xcb, 0xfa, 0x47, 0xaf, 0x8c, 0x79, 0x68, 0x2d, 0x42,
        0x4a, 0x7e, 0xab, 0x75, 0xd3, 0xaf, 0xab, 0xda, 0xe6, 0x21, 0x18, 0x6a, 0xad, 0x08, 0xea, 0xae,
        0x03, 0x14, 0xba, 0x94, 0x62, 0x74, 0x21, 0x50, 0x70, 0xae, 0x69, 0x65, 0xee, 0xfd, 0xdf, 0x79,
        0x13, 0xef, 0x84, 0x60, 0xca, 0x64, 0xa6, 0xbf, 0x53, 0x9e, 0x10, 0x12, 0x42, 0xc1, 0x86, 0x97,
        0xda, 0x6f, 0x59, 0xff, 0xe8, 0x95, 0x31, 0x0f, 0xad, 0x45, 0x48, 0x9f, 0xdf, 0x6a, 0xdd, 0xf4,
        0xeb, 0xaa, 0xb6, 0x79, 0x78, 0x0c, 0xb5, 0x56, 0x3c, 0xea, 0xae, 0x03, 0x14, 0xba, 0x94, 0x62,
        0x74, 0x21, 0xd0, 0xe3, 0x5c, 0xd3, 0xca, 0x3a, 0xd7, 0xb4, 0x9b, 0x78, 0x27, 0x04, 0x53, 0x26,
        0x33, 0x1f, 0x77, 0x7a, 0x81, 0x90, 0x10, 0x0a, 0x36, 0xbc, 0xd4, 0x7e, 0xcb, 0xfa, 0x47, 0xaf,
        0x8c, 0x79, 0x68, 0x2d, 0x42, 0x3e, 0xf2, 0x5b, 0xad, 0x9b, 0x7e, 0x5d, 0xd5, 0x36, 0x8f, 0x07,
        0x86, 0x5a, 0x2b, 0x0f, 0xd4, 0x5d, 0x07, 0x28, 0x74, 0x29, 0xc5, 0xe8, 0x42, 0xe0, 0x03, 0xe7,
        0x9a, 0x56, 0x46, 0xfb, 0x3b, 0x6f, 0xe2, 0x9d, 0x10, 0x4c, 0x99, 0xcc, 0x7c, 0xde, 0xe9, 0x23,
        0x84, 0x84, 0x50, 0xb0, 0xe1, 0xa5, 0xf6, 0x5b, 0xd6, 0x3f, 0x7a, 0x65, 0xcc, 0x43, 0x6b, 0x11,
        0xf2, 0x99, 0xdf, 0x6a, 0xdd, 0xf4, 0xeb, 0xaa, 0xb6, 0x79, 0x3c, 0x31, 0xd4, 0x5a, 0x21, 0xea,
        0xae, 0x03, 0x14, 0xba, 0x94, 0x62, 0x74, 0x21, 0xf0, 0x3f, 0xec, 0x34, 0xe3, 0xd0, 0xf4, 0x01,
        0x00, 0x00,
    ];

    #[test]
    fn gzip_codec_round_trips_all_lengths_distances_and_scrubs_events_pii() {
        assert_eq!(crc32_ieee(b"123456789"), 0xCBF4_3926);

        // Exercise every match length 3..=258 and wide distance buckets up to 32768.
        let mut synthetic = Vec::with_capacity(80_000);
        for len in 3..=258 {
            synthetic.extend((0..len).map(|k| b'a' + (k % 23) as u8));
            synthetic.push(b'|');
            synthetic.extend((0..len).map(|k| b'a' + (k % 23) as u8));
            synthetic.push(b'\n');
        }
        let filler: Vec<u8> = (0..30_000).map(|i| ((i * 73 + 19) & 0x7f) as u8).collect();
        synthetic.extend_from_slice(&filler);
        synthetic.extend_from_slice(&filler[..258]);
        let gz = gzip_encode(&synthetic);
        let round = gzip_decode(&gz, MAX_GUNZIP_BYTES).expect("decode own encode");
        assert_eq!(round, synthetic);

        assert!(is_scrubbed_log_name("events.txt"));
        assert!(is_scrubbed_log_name("events.txt.1"));
        assert!(is_scrubbed_log_name("events.txt.1.gz"));
        assert!(is_scrubbed_log_name("navlog.txt.2"));
        assert!(!is_scrubbed_log_name("filter.stats"));
        assert!(!is_scrubbed_log_name("live.kv"));

        let dir = std::env::temp_dir().join(format!("dcore-collect-gz-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let plain_events = dir.join("events.txt");
        let gz_events = dir.join("events.txt.1.gz");
        let raw_payload = b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766 or (202) 555-0199\n";
        fs::write(&plain_events, raw_payload).unwrap();
        fs::write(&gz_events, gzip_encode(raw_payload)).unwrap();

        let mut out_plain = Vec::new();
        render(&plain_events, Format::Detail, &mut out_plain).unwrap();
        let text_plain = String::from_utf8(out_plain).unwrap();
        assert_eq!(
            text_plain,
            "12-10 09:00:00.100 100 101 I Foo: dial <PHONE> or <PHONE>\n"
        );

        let mut out_gz = Vec::new();
        render(&gz_events, Format::DetailGz, &mut out_gz).unwrap();
        let mut out_gz_second = Vec::new();
        render(&gz_events, Format::DetailGz, &mut out_gz_second).unwrap();
        assert_eq!(out_gz, out_gz_second, "DetailGz must be deterministic for verify()");
        let text_gz = String::from_utf8(gzip_decode(&out_gz, MAX_GUNZIP_BYTES).unwrap()).unwrap();
        assert_eq!(
            text_gz,
            "12-10 09:00:00.100 100 101 I Foo: dial <PHONE> or <PHONE>\n"
        );
        assert!(!text_gz.contains("010-9988-7766"));
        assert!(!text_gz.contains("555-0199"));

        let corrupt_gz = dir.join("events.txt.2.gz");
        fs::write(&corrupt_gz, b"not-a-valid-gzip").unwrap();
        let mut out_corrupt = Vec::new();
        render(&corrupt_gz, Format::DetailGz, &mut out_corrupt).unwrap();
        assert_eq!(
            gzip_decode(&out_corrupt, MAX_GUNZIP_BYTES).unwrap(),
            b"<WITHHELD>\n"
        );
        fs::remove_dir_all(dir).unwrap();
    }

    struct Rng(u64);
    impl Rng {
        fn next(&mut self) -> u64 {
            self.0 ^= self.0 << 13;
            self.0 ^= self.0 >> 7;
            self.0 ^= self.0 << 17;
            self.0
        }
        fn bytes(&mut self, n: usize, alphabet: u8) -> Vec<u8> {
            (0..n)
                .map(|_| {
                    let v = self.next() as u8;
                    if alphabet == 0 {
                        v
                    } else {
                        b'a' + v % alphabet
                    }
                })
                .collect()
        }
    }

    fn log_fixture(rows: usize) -> Vec<u8> {
        let mut out = Vec::new();
        for i in 0..rows {
            out.extend_from_slice(
                format!(
                    "12-10 09:{:02}:{:02}.{:03} {} {} I DanpungNav: road={}:Gangnam-daero{} lane={} dial 010-9988-77{:02} turn={}\n",
                    i / 60 % 60,
                    i % 60,
                    i * 7 % 1000,
                    100 + i % 3,
                    101 + i % 5,
                    1000 + i,
                    i % 5,
                    i % 4,
                    i % 100,
                    ["left", "right", "uturn"][i % 3]
                )
                .as_bytes(),
            );
        }
        out
    }

    fn plain_fixtures() -> Vec<Vec<u8>> {
        let mut rng = Rng(0x9E37_79B9_7F4A_7C15);
        let mut synthetic = Vec::new();
        for len in 3..=258 {
            synthetic.extend((0..len).map(|k| b'a' + (k % 23) as u8));
            synthetic.push(b'|');
            synthetic.extend((0..len).map(|k| b'a' + (k % 23) as u8));
            synthetic.push(b'\n');
        }
        let filler: Vec<u8> = (0..30_000).map(|i| ((i * 73 + 19) & 0x7f) as u8).collect();
        synthetic.extend_from_slice(&filler);
        synthetic.extend_from_slice(&filler[..258]);
        vec![
            Vec::new(),
            b"x".to_vec(),
            b"ab".to_vec(),
            b"abcabcabc".to_vec(),
            vec![b'a'; 100_000],
            rng.bytes(50_000, 0),
            rng.bytes(200_000, 4),
            rng.bytes(70_000, 26),
            (0..=255u8).cycle().take(70_000).collect(),
            log_fixture(3000),
            synthetic,
        ]
    }

    const PLAIN_ROWS: usize = 40;
    fn zlib_plain() -> Vec<u8> {
        let mut out = Vec::new();
        for i in 0..PLAIN_ROWS {
            out.extend_from_slice(
                format!(
                    "12-10 09:00:{:02}.{:03} 100 101 I DanpungNav: road={}:Gangnam-daero{} lane={} dial 010-9988-77{:02} turn={}\n",
                    i % 60,
                    i * 7 % 1000,
                    1000 + i,
                    i % 5,
                    i % 4,
                    i,
                    ["left", "right", "uturn"][i % 3]
                )
                .as_bytes(),
            );
        }
        out
    }

    fn same_decode(stream: &[u8], max_out: usize) {
        let new = gzip_decode(stream, max_out).ok();
        let old = oracle::gzip_decode(stream, max_out).ok();
        assert_eq!(new, old, "decoder diverged on {} byte stream", stream.len());
    }

    #[test]
    fn crc_table_matches_bitwise_oracle_and_common() {
        let mut rng = Rng(0x1234_5678_9ABC_DEF1);
        for len in [0usize, 1, 2, 3, 7, 8, 63, 64, 65, 255, 256, 1000, 4109, 65_537] {
            let data = rng.bytes(len, 0);
            let lut = crc32_ieee(&data);
            assert_eq!(lut, oracle::crc32_ieee(&data), "len {len}");
            assert_eq!(lut, d_common::crc32(&data), "len {len}");
        }
        assert_eq!(crc32_ieee(b"123456789"), 0xCBF4_3926);
    }

    // 색인 없이 만든 상수 표가 이전의 색인 기반 생성기와 칸 단위로 같은지 확인한다.
    #[test]
    fn const_tables_equal_indexing_builders() {
        let mut crc = [0u32; 256];
        for (i, slot) in crc.iter_mut().enumerate() {
            let mut c = i as u32;
            for _ in 0..8 {
                c = if c & 1 != 0 { (c >> 1) ^ 0xEDB8_8320 } else { c >> 1 };
            }
            *slot = c;
        }
        assert_eq!(crc, CRC_TABLE);
        let mut lit = [0u32; 288];
        for (sym, slot) in lit.iter_mut().enumerate() {
            let s = sym as u32;
            let (code, len) = match sym {
                0..=143 => (0x30 + s, 8),
                144..=255 => (0x190 + (s - 144), 9),
                256..=279 => (s - 256, 7),
                _ => (0xC0 + (s - 280), 8),
            };
            *slot = (code.reverse_bits() >> (32 - len)) | (len << 16);
        }
        assert_eq!(lit, FIXED_LIT);
        let mut len_code = [0u8; 256];
        for (i, &(base, extra)) in LEN_TABLE.iter().enumerate() {
            for len in base..(base + (1 << extra)).min(259) {
                len_code[len - 3] = i as u8;
            }
        }
        assert_eq!(len_code, LEN_CODE);
        let mut dist_code_table = [0u8; 512];
        for (i, &(base, extra)) in DIST_TABLE.iter().enumerate() {
            for dist in base..base + (1 << extra) {
                let d = dist - 1;
                dist_code_table[if d < 256 { d } else { 256 + (d >> 7) }] = i as u8;
            }
        }
        assert_eq!(dist_code_table, DIST_CODE);
    }

    #[test]
    fn length_and_distance_tables_match_linear_search() {
        for len in 3..=258usize {
            let li = usize::from(LEN_CODE[len - 3]);
            let (base, extra) = LEN_TABLE[li];
            assert_eq!(
                (257 + li, (len - base) as u32, extra),
                oracle::encode_len_code(len),
                "len {len}"
            );
        }
        for dist in 1..=32768usize {
            let di = dist_code(dist);
            let (base, extra) = DIST_TABLE[di];
            assert_eq!(
                (di as u32, (dist - base) as u32, extra),
                oracle::encode_dist_code(dist),
                "dist {dist}"
            );
        }
    }

    #[test]
    fn encoder_is_byte_identical_to_bitwise_oracle() {
        for plain in plain_fixtures() {
            let new = gzip_encode(&plain);
            assert_eq!(new, oracle::gzip_encode(&plain), "plain {} bytes", plain.len());
            assert_eq!(gzip_decode(&new, MAX_GUNZIP_BYTES).unwrap(), plain);
        }
    }

    #[test]
    fn gzip_large_spilled_member_validates_before_releasing_scrubbed_bytes() {
        let row = [b"ordinary ready ".repeat(80), vec![b'\n']].concat();
        let plain = row.repeat(900);
        let mut compressed = oracle::gzip_encode(&plain);
        let mut out = Vec::new();
        render_reader(compressed.as_slice(), "events.txt.gz", Format::DetailGz, &mut out).unwrap();
        assert!(compressed == out, "spilled input must keep identical encoded bytes");

        let crc = compressed.len() - 8;
        compressed[crc] ^= 1;
        out.clear();
        render_reader(compressed.as_slice(), "events.txt.gz", Format::DetailGz, &mut out).unwrap();
        assert_eq!(out, oracle::gzip_encode(b"<WITHHELD>\n"));
    }

    #[test]
    fn gzip_staging_errors_fail_collection() {
        struct FailedSink;
        impl Write for FailedSink {
            fn write(&mut self, _: &[u8]) -> io::Result<usize> { Err(bad()) }
            fn flush(&mut self) -> io::Result<()> { Ok(()) }
        }
        let gzip = gzip_encode(b"ordinary ready\n");
        let err = gzip_decode_to(gzip.as_slice(), MAX_GUNZIP_BYTES, &mut FailedSink).unwrap_err();
        assert_ne!(err.kind(), io::ErrorKind::InvalidData);

        struct LateReadError(bool);
        impl Read for LateReadError {
            fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
                if self.0 { return Err(io::ErrorKind::BrokenPipe.into()); }
                self.0 = true;
                bytes[..16].fill(0);
                Ok(16)
            }
        }
        let err = render_reader(LateReadError(false), "events.txt.gz", Format::DetailGz,
                                &mut Vec::new()).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::BrokenPipe);
    }

    #[test]
    fn staging_io_counts_only_real_local_file_work() {
        let before = STAGE_IO.get();
        let mut prepared = Prepared::default();
        prepared.write_all(b"x").unwrap();
        let mut byte = [0];
        prepared.reader().unwrap().read_exact(&mut byte).unwrap();
        assert_eq!(&byte, b"x");
        assert_eq!(STAGE_IO.get(), before);
        prepared.write_all(&vec![b'y'; PREPARED_MEMORY]).unwrap();
        let written = STAGE_IO.get();
        assert!(written > before);
        prepared.reader().unwrap().read_exact(&mut byte).unwrap();
        assert_eq!(&byte, b"x");
        assert!(STAGE_IO.get() > written);
    }

    #[test]
    fn failed_usb_writer_counts_only_bytes_accepted_before_error() {
        struct TwoBytes(bool);
        impl Write for TwoBytes {
            fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
                if self.0 { return Err(io::ErrorKind::BrokenPipe.into()); }
                self.0 = true;
                Ok(bytes.len().min(2))
            }
            fn flush(&mut self) -> io::Result<()> { Ok(()) }
        }
        let mut t = FileTime::default();
        assert!(t.write_block(&mut TwoBytes(false), b"12345").is_err());
        assert_eq!(t.out_written, 2);
    }

    #[test]
    fn decoder_matches_oracle_on_fixed_dynamic_stored_and_corrupt_streams() {
        let plain = zlib_plain();
        assert_eq!((ZLIB_DYNAMIC[10] >> 1) & 3, 2, "fixture must start with a dynamic block");
        assert_eq!((ZLIB_HUFFMAN_ONLY[10] >> 1) & 3, 2);
        assert_eq!(ZLIB_STORED[10] & 6, 0, "fixture must start with a stored block");
        assert_eq!(gzip_decode(ZLIB_DYNAMIC, MAX_GUNZIP_BYTES).unwrap(), plain);
        assert_eq!(gzip_decode(ZLIB_STORED, MAX_GUNZIP_BYTES).unwrap(), &plain[..300]);
        assert_eq!(gzip_decode(ZLIB_HUFFMAN_ONLY, MAX_GUNZIP_BYTES).unwrap(), &plain[..500]);
        let mut streams: Vec<Vec<u8>> = vec![
            ZLIB_DYNAMIC.to_vec(),
            ZLIB_STORED.to_vec(),
            ZLIB_HUFFMAN_ONLY.to_vec(),
            [ZLIB_DYNAMIC, ZLIB_STORED, &gzip_encode(b"tail\n")].concat(),
        ];
        streams.extend(plain_fixtures().iter().map(|p| gzip_encode(p)));
        for stream in &streams {
            for max_out in [MAX_GUNZIP_BYTES, 0, 1, 299, 300, 4096] {
                same_decode(stream, max_out);
            }
        }
        // 잘림과 비트 반전: 표 기반 해독기는 기존 해독기와 같은 입력만 받아들여야 한다.
        let mut rng = Rng(0xD1CE_5EED_0BAD_F00D);
        let small: Vec<Vec<u8>> = vec![
            ZLIB_DYNAMIC.to_vec(),
            ZLIB_STORED.to_vec(),
            ZLIB_HUFFMAN_ONLY.to_vec(),
            gzip_encode(&zlib_plain()),
        ];
        for stream in &small {
            for cut in 0..stream.len() {
                same_decode(&stream[..cut], MAX_GUNZIP_BYTES);
            }
            for pos in 0..stream.len() {
                for bit in 0..8 {
                    let mut bad = stream.clone();
                    bad[pos] ^= 1 << bit;
                    same_decode(&bad, MAX_GUNZIP_BYTES);
                }
            }
            for _ in 0..2000 {
                let mut bad = stream.clone();
                for _ in 0..3 {
                    let pos = (rng.next() % stream.len() as u64) as usize;
                    bad[pos] = rng.next() as u8;
                }
                same_decode(&bad, MAX_GUNZIP_BYTES);
            }
        }
        for _ in 0..3000 {
            let mut noisy = ZLIB_DYNAMIC.to_vec();
            let len = noisy.len();
            let start = 10 + (rng.next() % 40) as usize;
            for b in &mut noisy[start..(start + 4).min(len)] {
                *b = rng.next() as u8;
            }
            same_decode(&noisy, MAX_GUNZIP_BYTES);
        }
    }

    #[test]
    fn huffman_fast_table_agrees_with_canonical_decoder_on_incomplete_codes() {
        let mut rng = Rng(0x0DDB_A11C_AFE5_1234);
        for round in 0..400 {
            let n = 2 + (rng.next() % 287) as usize;
            let lengths: Vec<u8> = (0..n)
                .map(|_| match rng.next() % 4 {
                    0 => 0,
                    _ => (1 + rng.next() % 15) as u8,
                })
                .collect();
            let (Ok(table), Ok(old)) = (HuffTable::build(&lengths), oracle::HuffTable::build(&lengths)) else {
                assert!(HuffTable::build(&lengths).is_err() && oracle::HuffTable::build(&lengths).is_err());
                continue;
            };
            let data = rng.bytes(64 + round % 7, 0);
            for start in 0..16 {
                let mut a = Bits::new(data.as_slice());
                let mut b = oracle::Bits::new(&data);
                for _ in 0..start {
                    let _ = a.read_lsb(1);
                    let _ = b.read_lsb(1);
                }
                for _ in 0..200 {
                    let x = table.decode(&mut a).ok();
                    let y = old.decode(&mut b).ok();
                    assert_eq!(x, y, "round {round} start {start}");
                    if x.is_none() {
                        break;
                    }
                    assert_eq!(a.pos * 8 - a.cnt as usize, b.pos * 8 - b.cnt as usize);
                }
            }
        }
    }

    #[test]
    fn sha256_streaming_matches_common_for_random_splits() {
        let mut rng = Rng(0x5EED_CAFE_F00D_0001);
        for len in [0usize, 1, 55, 56, 57, 63, 64, 65, 119, 120, 128, 1000, 70_001] {
            let data = rng.bytes(len, 0);
            let mut sink = Digest::new(Vec::new());
            let mut rest = data.as_slice();
            while !rest.is_empty() {
                let take = 1 + (rng.next() % 150) as usize;
                let (head, tail) = rest.split_at(take.min(rest.len()));
                sink.write_all(head).unwrap();
                rest = tail;
            }
            let (copy, n, sha) = sink.finish();
            assert_eq!(copy, data);
            assert_eq!(n, len as u64);
            assert_eq!(sha, d_common::sha256(&data), "len {len}");
        }
    }

    #[test]
    fn render_and_member_digest_are_byte_identical_to_oracle_for_every_format() {
        let dir = std::env::temp_dir().join(format!("dcore-collect-render-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let mut rng = Rng(0xFACE_B00C_1234_5678);
        let mut pii = Vec::new();
        pii.extend_from_slice(b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766 or (202) 555-0199\n");
        pii.extend_from_slice(b"12-10 09:00:00.200 100 101 I DanpungNav: road=123:Teheran-ro 45 road=x:1 road=77: road=8:a\troad=9:b\n");
        pii.extend_from_slice(b"road=1:\nroad=:2 road=12 road=12:\n");
        pii.extend_from_slice(b"12-10 09:00:00.300 100 101 I Wifi: ssid=\"HomeNet\" psk=secret bssid 00:11:22:33:44:55 ip 192.168.0.7\n");
        pii.extend(std::iter::repeat_n(b'z', 16_384));
        pii.push(b'\n');
        pii.extend(std::iter::repeat_n(b'y', 16_385));
        pii.extend_from_slice(b"\nafter-long road=5:x\n");
        pii.extend(std::iter::repeat_n(b'w', 40_000));
        pii.extend_from_slice(b"\r\n\x01\x02 bin\xff\xfe\n");
        pii.extend_from_slice(&log_fixture(2000));
        pii.extend_from_slice(b"no trailing newline road=6:tail");
        let mut sources: Vec<(String, Vec<u8>)> = vec![
            ("events.txt".into(), pii.clone()),
            ("detail.txt.3".into(), log_fixture(500)),
            ("nav.txt".into(), pii.clone()),
            ("aa.1.log".into(), pii.clone()),
            ("blob.bin".into(), rng.bytes(100_000, 0)),
            ("events.txt.1.gz".into(), gzip_encode(&pii)),
            ("events.txt.2.gz".into(), ZLIB_DYNAMIC.to_vec()),
            ("events.txt.3.gz".into(), [ZLIB_STORED, ZLIB_HUFFMAN_ONLY].concat()),
            ("events.txt.4.gz".into(), b"not-a-valid-gzip".to_vec()),
            ("events.txt.5.gz".into(), Vec::new()),
            ("aa.log.gz".into(), gzip_encode(&pii)),
            ("empty.txt".into(), Vec::new()),
        ];
        let mut truncated = gzip_encode(&pii);
        truncated.truncate(truncated.len() / 2);
        sources.push(("events.txt.6.gz".into(), truncated));
        for (name, body) in &sources {
            let src = dir.join(name);
            fs::write(&src, body).unwrap();
            for fmt in [Format::Bytes, Format::Detail, Format::DetailGz, Format::Own, Format::OwnGz] {
                let mut old = Vec::new();
                oracle::render(&src, fmt, &mut old).unwrap();
                let mut new = Digest::new(Vec::new());
                render(&src, fmt, &mut new).unwrap();
                let (new, len, sha) = new.finish();
                assert!(new == old, "{name} {:?} diverged", fmt as u8);
                assert_eq!(len, old.len() as u64);
                assert_eq!(sha, d_common::sha256(&old));
            }
        }
        // Own 형식 출력에는 도로 원문과 전화번호가 남지 않는다.
        let mut own = Vec::new();
        render(&dir.join("aa.1.log"), Format::Own, &mut own).unwrap();
        let own = String::from_utf8_lossy(&own);
        assert!(!own.contains("123:Teheran-ro"));
        assert!(!own.contains("010-9988-7766"));
        assert!(!own.contains("Gangnam-daero"));
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn road_masking_reuses_scratch_and_matches_oracle_line_by_line() {
        let mut row = b"road=123:Teheran-ro 45 road=x:1 road=77: road=8:a\troad=9:b road=".to_vec();
        mask_roads(&mut row);
        assert_eq!(
            row,
            b"road=<masked> 45 road=x:1 road=<masked> road=<masked>\troad=<masked> road=".to_vec()
        );
        let lines: [&[u8]; 9] = [
            b"",
            b"road=",
            b"road=1:",
            b"xroad=12:ab cd road=3:z",
            b"road=:2 road=12 road=12:",
            b"12-10 09:00:00.200 100 101 I DanpungNav: road=123:Teheran-ro 45",
            b"12-10 09:00:00.300 100 101 I Foo: lane=2 road=55:x dial 010-9988-7766",
            b"road=99999999999999999999:very-long-name-without-space",
            b"\xffroad=1:\xfe tail",
        ];
        let mut scratch = Vec::new();
        for name in ["aa.1.log", "cp.log", "navi.1.log", "fault-1.txt", "events.txt", "nav.txt.gz"] {
            let logical = name.strip_suffix(".gz").unwrap_or(name);
            for line in lines {
                for (own, fmt) in [(true, Format::Own), (true, Format::OwnGz), (false, Format::Detail), (false, Format::DetailGz)] {
                    assert_eq!(
                        normalized(logical, line, own, &mut scratch),
                        oracle::normalized(name, line, fmt),
                        "{name} {}",
                        String::from_utf8_lossy(line)
                    );
                }
            }
        }
    }

    #[test]
    fn usb_read_back_digest_drops_file_cache_and_detects_a_flipped_byte() {
        let dir = std::env::temp_dir().join(format!("dcore-collect-readback-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let file = dir.join("member.bin");
        let body = Rng(0x0BAD_CAFE_0000_0001).bytes(3 * COPY_BLOCK + 17, 0);
        let mut out = Digest::new(BufWriter::with_capacity(COPY_BLOCK, File::create(&file).unwrap()));
        out.write_all(&body).unwrap();
        let (out, len, sha) = out.finish();
        let f = out.into_inner().map_err(io::IntoInnerError::into_error).unwrap();
        f.sync_all().unwrap();
        assert!(drop_cache(&f), "posix_fadvise(DONTNEED) must succeed on a regular file");
        drop(f);
        let reopened = File::open(&file).unwrap();
        assert!(drop_cache(&reopened));
        assert_eq!(digest_file(reopened).unwrap(), (len, sha));
        assert_eq!((len, sha), (body.len() as u64, d_common::sha256(&body)));
        let mut flipped = body.clone();
        flipped[COPY_BLOCK + 5] ^= 0x01;
        fs::write(&file, &flipped).unwrap();
        assert_ne!(digest_file(File::open(&file).unwrap()).unwrap(), (len, sha));
        fs::write(&file, &body[..body.len() - 1]).unwrap();
        assert_ne!(digest_file(File::open(&file).unwrap()).unwrap().0, len);
        fs::remove_dir_all(dir).unwrap();
    }

    // 실제 마운트 위 Usb로 copy → verify 전 과정을 확인한다. 환경 변수를 바꾸지 않도록
    // DANPUNG_ROOT가 없고 /dev/shm이 마운트되어 있을 때만 수행한다.
    struct ShmDir(PathBuf);
    impl Drop for ShmDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    fn shm_usb(tag: &str, block: bool) -> Option<(Usb, ShmDir)> {
        if std::env::var_os("DANPUNG_ROOT").is_some() || !mounted("/dev/shm") {
            return None;
        }
        let dir = format!("DANPUNG-LOG-test-{}-{tag}", std::process::id());
        let full = Path::new("/dev/shm").join(&dir);
        let _ = fs::remove_dir_all(&full);
        fs::create_dir(&full).ok()?;
        let guard = ShmDir(full.clone());
        let handle = fs::OpenOptions::new()
            .read(true)
            .custom_flags(NOFOLLOW)
            .open(&full)
            .ok()?;
        let usb = Usb {
            name: "/dev/shm".into(),
            dir,
            handle: Rc::new(handle),
            directories: RefCell::default(),
            advise_time: Cell::default(),
            mkdir_time: Cell::default(),
            block,
            warm: std::cell::Cell::new(0),
            verify_opens: std::cell::Cell::new(0),
        };
        usb.check().ok()?;
        Some((usb, guard))
    }

    #[test]
    fn export_flushes_write_batches_before_the_single_read_back_pass() {
        let (usb, guard) = shm_usb("write-limit", false).expect("WSL /dev/shm must be mounted");
        let mut exp = Export::default();
        let count = 257;
        for i in 1..=count {
            exp.generated(&usb, &format!("member-{i}"), b"export bytes").unwrap();
            assert!(!fs::read_dir("/proc/self/fd").unwrap().flatten()
                .filter_map(|fd| fs::read_link(fd.path()).ok())
                .any(|p| p.parent() == Some(guard.0.as_path())), "USB write FD retained");
        }
        assert_eq!(usb.warm.get(), 0);
        assert_eq!(usb.verify_opens.get(), 0);
        exp.sync(&usb).unwrap();
        assert_eq!(usb.verify_opens.get(), 0);
        exp.verify(&usb).unwrap();
        assert_eq!(usb.verify_opens.get(), count);
        assert_eq!(usb.warm.get() as usize, count);
        assert!(!exp.failed);
    }

    #[test]
    fn repeated_staging_bounds_spool_and_accounts_for_evictions() {
        let base = std::env::temp_dir().join(format!("dcore-spool-limit-{}", std::process::id()));
        fs::create_dir(&base).unwrap();
        let _guard = ShmDir(base.clone());
        let spool = base.join("spool");
        let faults = base.join("faults");
        fs::create_dir(&spool).unwrap();
        fs::create_dir(&faults).unwrap();
        fs::write(base.join("lost"), b"2 10 3\n").unwrap();
        let old_marks: String = (0..256).map(|i| format!("old={i}\n")).collect();
        fs::write(base.join("marks.txt"), old_marks).unwrap();

        for seq in 1..=11 {
            fs::write(base.join("seq"), format!("{seq}\n")).unwrap();
            fs::write(faults.join("fault-test.txt"), [seq as u8; 1024]).unwrap();
            stage_own(&base, Vec::new()).unwrap();
            assert_eq!(entries(&spool).len(), seq.min(8));
        }
        stage_own(&base, Vec::new()).unwrap();
        assert_eq!(entries(&spool).len(), 8);
        for seq in 4..=11 {
            let dir = spool.join(format!("c{seq:06}"));
            assert_eq!(fs::read(dir.join("fault-test.txt")).unwrap(), [seq as u8; 1024]);
        }
        assert_eq!(first(&base.join("lost")), "5 16 3");
        let marks = contents(&base.join("marks.txt"));
        assert_eq!(marks.lines().count(), 131);
        assert_eq!(marks.lines().next(), Some("old=128"));
        for (seq, mark) in (1..=3).zip(marks.lines().skip(128)) {
            assert!(mark.starts_with("kind=evict up="));
            assert!(mark.ends_with(&format!(" spool=c{seq:06} kib=2")));
        }
    }

    #[test]
    fn export_copy_records_digest_and_verify_detects_usb_and_source_changes() {
        let Some((usb, _guard)) = shm_usb("copy", true) else {
            eprintln!("skip: /dev/shm 마운트가 없거나 DANPUNG_ROOT가 설정됨");
            return;
        };
        let dir = std::env::temp_dir().join(format!("dcore-collect-export-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let mut pii = b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766\n".to_vec();
        pii.extend_from_slice(b"12-10 09:00:00.200 100 101 I DanpungNav: road=123:Teheran-ro 45\n");
        pii.extend_from_slice(&log_fixture(300));
        let sources = [
            ("events.txt", pii.clone(), Format::Detail),
            ("events.txt.1.gz", gzip_encode(&pii), Format::DetailGz),
            ("aa.1.log", pii.clone(), Format::Own),
            ("aa.log.gz", gzip_encode(&pii), Format::OwnGz),
            ("blob.bin", Rng(0x5EED_0000_0000_0007).bytes(3 * COPY_BLOCK + 9, 0), Format::Bytes),
        ];
        fs::create_dir(usb.target(Path::new("seg")).unwrap()).unwrap();
        let mut exp = Export::default();
        for (name, body, fmt) in &sources {
            let src = dir.join(name);
            fs::write(&src, body).unwrap();
            exp.copy(&usb, src, Path::new("seg").join(name), *fmt);
        }
        assert!(!exp.failed);
        assert_eq!(exp.files.len(), sources.len());
        assert_eq!(usb.warm.get(), 0, "copy must defer cache eviction and re-open");
        assert_eq!(usb.verify_opens.get(), 0);
        exp.sync(&usb).unwrap();
        assert_eq!(usb.verify_opens.get(), 0);
        exp.verify(&usb).unwrap();
        assert_eq!(usb.verify_opens.get(), sources.len());
        assert!(!exp.failed);
        let probe = File::open(usb.root().join("seg/blob.bin")).unwrap();
        assert_eq!(usb.warm.get() == 0, drop_cache(&probe), "블록 직결이면 fadvise 결과만 반영");
        for (m, (name, _, fmt)) in exp.files.iter().zip(&sources) {
            let mut expected = Vec::new();
            oracle::render(&m.source.as_ref().unwrap().0, *fmt, &mut expected).unwrap();
            let written = fs::read(usb.root().join(&m.relative)).unwrap();
            assert!(written == expected, "{name}: USB 파일이 단일 render 결과와 다름");
            assert_eq!((m.len, m.sha), (expected.len() as u64, d_common::sha256(&expected)));
            m.verify(&usb).unwrap();
        }
        let usb_file = |m: &Member| usb.root().join(&m.relative);
        // USB 파일의 한 바이트 변조와 잘림은 원본을 다시 정제하지 않고도 검출된다.
        let first = exp.files.first().unwrap();
        let good = fs::read(usb_file(first)).unwrap();
        let mut bad_bytes = good.clone();
        bad_bytes[good.len() / 2] ^= 0x20;
        fs::write(usb_file(first), &bad_bytes).unwrap();
        assert!(first.verify(&usb).is_err());
        fs::write(usb_file(first), &good[..good.len() - 1]).unwrap();
        assert!(first.verify(&usb).is_err());
        fs::write(usb_file(first), &good).unwrap();
        first.verify(&usb).unwrap();
        // 원본 신원(stamp)이 바뀌면 USB 내용이 같아도 실패한다.
        let last = exp.files.last().unwrap();
        let mut f = fs::OpenOptions::new().append(true).open(&last.source.as_ref().unwrap().0).unwrap();
        f.write_all(b"x").unwrap();
        drop(f);
        assert!(last.verify(&usb).is_err());
        // 같은 대상에 다시 쓰지 않는다(create_new). 심볼릭 원본은 unsafe로 센다.
        let before = exp.files.len();
        exp.copy(&usb, dir.join("events.txt"), PathBuf::from("seg/events.txt"), Format::Detail);
        assert!(exp.failed);
        assert_eq!(exp.files.len(), before);
        std::os::unix::fs::symlink(dir.join("events.txt"), dir.join("link.txt")).unwrap();
        exp.copy(&usb, dir.join("link.txt"), PathBuf::from("seg/link.txt"), Format::Detail);
        assert_eq!(exp.unsafe_files, 1);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn non_block_usb_view_reports_cached_reverification() {
        let Some((usb, _guard)) = shm_usb("fuse", false) else {
            eprintln!("skip: /dev/shm 마운트가 없거나 DANPUNG_ROOT가 설정됨");
            return;
        };
        let dir = std::env::temp_dir().join(format!("dcore-collect-fuse-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("events.txt"), log_fixture(20)).unwrap();
        let mut exp = Export::default();
        exp.copy(&usb, dir.join("events.txt"), PathBuf::from("events.txt"), Format::Detail);
        assert!(!exp.failed);
        exp.sync(&usb).unwrap();
        // FUSE 대체 경로에서는 파일 단위 fadvise가 아래 매체 캐시까지 닿지 않으므로 cold로 세지 않는다.
        assert_eq!(usb.warm.get(), 0, "fadvise occurs after syncfs on the fresh read FD");
        exp.verify(&usb).unwrap();
        assert!(!exp.failed);
        assert_eq!(usb.warm.get(), 1);
        assert_eq!(usb.verify_opens.get(), 1);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn raw_capture_stays_off_usb_and_batch_rejects_corruption() {
        let (usb, _guard) = shm_usb("raw", false).expect("WSL /dev/shm must be mounted");
        let dir = std::env::temp_dir().join(format!("dcore-collect-raw-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let _source = ShmDir(dir.clone());
        let raw = dir.join("aa-raw.0.bin");
        let detail = dir.join("detail.txt");
        fs::write(&raw, b"TEST_RAW_CAPTURE").unwrap();
        fs::write(&detail, b"ordinary ready\n").unwrap();
        for keep_raw in [true, false] {
            let path = if keep_raw { Path::new("dev") } else { Path::new("release") };
            let mut exp = Export { keep_raw, ..Export::default() };
            exp.dir(&usb, &dir, path, false).unwrap();
            assert!(!usb.root().join(path).join("aa-raw.0.bin").exists());
            assert_eq!(exp.reclaim_files.len(), usize::from(!keep_raw));
            exp.generated(&usb, &format!("{}/sysinfo.txt", path.display()), b"storage_tree=disabled\n").unwrap();
            exp.sync(&usb).unwrap();
            fs::write(usb.root().join(path).join("detail.txt"), b"ordinary error\n").unwrap();
            let opens = usb.verify_opens.get();
            exp.verify(&usb).unwrap();
            assert!(exp.failed);
            assert_eq!(usb.verify_opens.get() - opens, 2);
            assert_eq!(fs::read(&detail).unwrap(), b"ordinary ready\n");
            assert_eq!(fs::read(&raw).unwrap(), b"TEST_RAW_CAPTURE");
        }
    }

    #[test]
    fn cached_parent_must_still_be_published_at_verification() {
        let (usb, guard) = shm_usb("swapped-dir", true).expect("WSL /dev/shm must be mounted");
        usb.mkdir(Path::new("seg")).unwrap();
        usb.mkdir(Path::new("seg/s000004")).unwrap();
        let mut exp = Export::default();
        exp.generated(&usb, "seg/s000004/events.txt", b"first").unwrap();
        exp.generated(&usb, "seg/s000004/conn.txt", b"second").unwrap();
        assert_eq!(usb.directories.borrow().len(), 2);
        exp.sync(&usb).unwrap();
        fs::rename(guard.0.join("seg/s000004"), guard.0.join("moved")).unwrap();
        fs::create_dir(guard.0.join("seg/s000004")).unwrap();
        assert!(exp.verify(&usb).is_err());
    }

    #[test]
    fn trace_labels_never_export_unrecognized_path_components() {
        for rel in ["spool/c000004-1/cp.1.log", "seg/s000004/detail.txt.1.gz", "nemesis/usb-handler.log"] {
            assert_eq!(trace_name(Path::new(rel), 3), rel);
        }
        for rel in ["spool/c000004/fault-private.txt", "seg/sVIN/events.txt", "/events.txt", "../aa.log"] {
            assert_eq!(trace_name(Path::new(rel), 3), "member-3");
        }
    }

    #[test]
    fn mount_summary_only_exposes_filesystem_and_safe_mount_options() {
        let row = "80 30 8:1 /private /mnt/media_rw/usb0 rw,noatime,context=test,uid=42 shared:45 - vfat /dev/private rw,iocharset=utf8";
        assert_eq!(mount_summary(row, "/mnt/media_rw/usb0"), ("vfat", "rw,noatime".into()));
        let fuse = "81 30 0:1 / /storage/usb0 rw,relatime - fuse.private test rw";
        assert_eq!(mount_summary(fuse, "/storage/usb0"), ("fuse", "rw,relatime".into()));
        assert_eq!(mount_summary(row, "/storage/usb0"), ("unknown", "unknown".into()));
        assert_eq!(mount_summary(&format!("{row}\n{row}"), "/mnt/media_rw/usb0"), ("unknown", "unknown".into()));
    }

    #[test]
    #[ignore = "수동 성능 측정: cargo test --release -- --ignored --nocapture"]
    fn bench_render_old_vs_new() {
        let dir = std::env::temp_dir().join(format!("dcore-collect-bench-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let plain = log_fixture(40_000);
        let gz = dir.join("events.txt.1.gz");
        let txt = dir.join("events.txt");
        fs::write(&gz, gzip_encode(&plain)).unwrap();
        fs::write(&txt, &plain).unwrap();
        for (src, fmt) in [(&txt, Format::Detail), (&gz, Format::DetailGz)] {
            // 이전 경로: render로 쓰고, 복사 직후 검증과 마지막 재검증에서 render를 두 번 더 돌려 비교.
            let out = dir.join("old.out");
            let _ = fs::remove_file(&out);
            let t = Instant::now();
            let mut w = BufWriter::with_capacity(COPY_BLOCK, File::create(&out).unwrap());
            oracle::render(src, fmt, &mut w).unwrap();
            w.into_inner().unwrap().sync_all().unwrap();
            for _ in 0..2 {
                let mut cmp = Compare(BufReader::new(File::open(&out).unwrap()));
                oracle::render(src, fmt, &mut cmp).unwrap();
                assert!(cmp.0.fill_buf().unwrap().is_empty());
            }
            let old_t = t.elapsed();
            let old = fs::read(&out).unwrap();
            // 새 경로: render 한 번 + 쓰기 중 SHA-256, fsync·fadvise, 매체 재읽기 SHA-256 한 번.
            let out = dir.join("new.out");
            let _ = fs::remove_file(&out);
            let t = Instant::now();
            let mut w = Digest::new(BufWriter::with_capacity(WRITE_BLOCK, File::create(&out).unwrap()));
            render(src, fmt, &mut w).unwrap();
            let (w, len, sha) = w.finish();
            let f = w.into_inner().unwrap();
            f.sync_all().unwrap();
            drop_cache(&f);
            drop(f);
            assert_eq!(digest_file(File::open(&out).unwrap()).unwrap(), (len, sha));
            let new_t = t.elapsed();
            assert_eq!(fs::read(&out).unwrap(), old);
            println!(
                "{} plain={} out={} old(write+2 re-render)={:?} new(write+sha+fsync+1 readback)={:?}",
                src.file_name().unwrap().to_string_lossy(),
                plain.len(),
                old.len(),
                old_t,
                new_t
            );
        }
        let t = Instant::now();
        let enc_old = oracle::gzip_encode(&plain);
        let a = t.elapsed();
        let t = Instant::now();
        let enc_new = gzip_encode(&plain);
        let b = t.elapsed();
        assert_eq!(enc_old, enc_new);
        let t = Instant::now();
        let d_old = oracle::gzip_decode(&enc_old, MAX_GUNZIP_BYTES).unwrap();
        let c = t.elapsed();
        let t = Instant::now();
        let d_new = gzip_decode(&enc_new, MAX_GUNZIP_BYTES).unwrap();
        let d = t.elapsed();
        assert_eq!(d_old, d_new);
        let big = Rng(1).bytes(16 << 20, 0);
        let t = Instant::now();
        let mut s = Sha256::new();
        s.update(&big);
        let _ = s.finish();
        println!("encode old={a:?} new={b:?} decode old={c:?} new={d:?} sha256(16MiB)={:?}", t.elapsed());
        fs::remove_dir_all(dir).unwrap();
    }
}
