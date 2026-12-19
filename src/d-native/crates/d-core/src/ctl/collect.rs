// SPDX-License-Identifier: GPL-3.0-or-later
//! USB 복사가 끝날 때까지 닫힌 원본 파일과 USB 디렉터리의 신원을 유지한다.
mod info;
pub(crate) mod incidents;
pub(super) mod filter_usb;
mod timing;
mod zip;
use zip::Usb;
use super::*;
use std::sync::atomic::{AtomicI32, Ordering};
use std::{
    borrow::Cow,
    cell::{Cell, RefCell},
    fs::File,
    io::{BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write},
    os::unix::{fs::MetadataExt, io::AsRawFd},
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
    p.ancestors().all(|dir| !dir.is_symlink() || crate::hooks::storage_alias(dir))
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
    // SAFETY: syncfs borrows the live mount descriptor only for this call.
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

#[derive(Clone, Copy, PartialEq)]
enum Format {
    Bytes,
    Detail,
    DetailGz,
    Own,
    OwnGz,
}

const MAX_RAW_SLOT: u64 = 8 * 1024 * 1024; // kr-aanav/transport.S RAW_FILE_CAP
fn raw_destination(relative: &Path) -> bool {
    let digits = |n: &str| n.len() == 6 && n.bytes().all(|b| b.is_ascii_digit());
    match relative.parent().and_then(Path::to_str) {
        Some("spool/before" | "spool/pending") => true,
        Some(dir) => dir.strip_prefix("seg/s").is_some_and(digits)
            || dir.strip_prefix("spool/c").is_some_and(|n| {
                let Some((seq, suffix)) = n.split_once('-') else { return digits(n); };
                digits(seq) && (1..=4).contains(&suffix.len()) && suffix.bytes().all(|b| b.is_ascii_digit())
            }),
        None => false,
    }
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

pub(crate) fn update_crc(mut crc: u32, bytes: &[u8]) -> u32 {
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
            let (initialized, tail) = run.split_at_mut_checked(copied).ok_or_else(bad)?;
            let src = initialized.get(..n).ok_or_else(bad)?;
            tail.get_mut(..n).ok_or_else(bad)?.copy_from_slice(src);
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

fn gzip_encode_to(mut input: impl Read, out: &mut (impl Write + ?Sized)) -> io::Result<()> {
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

fn mask_roads_into(row: &[u8], out: &mut Vec<u8>) {
    out.clear();
    let mut tail = row;
    while let Some(at) = tail.windows(5).position(|w| w == b"road=") {
        // The match includes the complete key. Never expose the unmasked
        // tail if a future matcher violates that contract.
        let Some((prefix, value)) = tail.split_at_checked(at + 5) else {
            out.extend_from_slice(b"<masked>");
            return;
        };
        out.extend_from_slice(prefix);
        let digits = value.iter().take_while(|v| v.is_ascii_digit()).count();
        if digits > 0 && value.get(digits) == Some(&b':') {
            out.extend_from_slice(b"<masked>");
            let end = value.iter().position(|b| b.is_ascii_whitespace()).unwrap_or(value.len());
            tail = &value[end..];
        } else {
            // A failed candidate can contain a later candidate after its '='.
            tail = value;
        }
    }
    out.extend_from_slice(tail);
}

#[cfg(test)]
fn mask_roads(row: &mut Vec<u8>) {
    let mut masked = Vec::new();
    mask_roads_into(row, &mut masked);
    *row = masked;
}

// logical은 .gz를 뗀 논리 이름이다. road= 마스킹은 해당 토큰이 있는 줄만 재사용 버퍼에서 수행한다.
#[cfg(test)]
fn normalized<'a>(logical: &str, line: &'a [u8], own: bool, scratch: &'a mut Vec<u8>) -> Cow<'a, [u8]> {
    if own && line.windows(5).any(|w| w == b"road=") {
        mask_roads_into(line, scratch);
        return crate::logd::export_line(logical, scratch);
    }
    crate::logd::export_line(logical, line)
}

#[derive(Default)]
struct RenderStats {
    privacy: crate::logd::DetailExport,
    gzip_decode: Duration,
    gzip_encode: Duration,
    gzip_invalid: u64,
    cache_hit: u64,
    cache_miss: u64,
    cache_input: u64,
    cache_output: u64,
    cache_sha: Duration,
    member_sha: Duration,
    member_crc: Duration,
}
thread_local! {
    static RENDER_STATS: RefCell<RenderStats> = RefCell::new(RenderStats::default());
}
impl RenderStats {
    fn report(&self) -> String {
        format!("{}\nPREPARE_CRYPTO member_sha_us={} member_crc_us={} cache_sha_us={} gzip_decode_us={} gzip_encode_us={} gzip_invalid={} cache_hit={} cache_miss={} cache_input_b={} cache_output_b={}\n",
            self.privacy.report(), self.member_sha.as_micros(), self.member_crc.as_micros(), self.cache_sha.as_micros(),
            self.gzip_decode.as_micros(), self.gzip_encode.as_micros(), self.gzip_invalid,
            self.cache_hit, self.cache_miss, self.cache_input, self.cache_output)
    }
}
fn scrub_reader_lines(
    mut reader: impl BufRead,
    name: &str,
    format: Format,
    out: &mut (impl Write + ?Sized),
) -> io::Result<()> {
    let logical = name.strip_suffix(".gz").unwrap_or(name);
    let own = matches!(format, Format::Own | Format::OwnGz);
    let mut row = Vec::new();
    let mut roads = Vec::new();
    RENDER_STATS.with_borrow_mut(|stats| {
        loop {
            interrupted()?;
            row.clear();
            if (&mut reader).take(16385).read_until(b'\n', &mut row)? == 0 { break; }
            if row.last() == Some(&b'\n') { row.pop(); }
            if row.len() > 16384 {
                let tail = reader.skip_until(b'\n')?;
                stats.privacy.long_line(row.len() + tail);
                out.write_all(b"<WITHHELD>")?;
            } else {
                let line = if own && row.windows(5).any(|w| w == b"road=") {
                    mask_roads_into(&row, &mut roads);
                    roads.as_slice()
                } else {
                    row.as_slice()
                };
                out.write_all(&stats.privacy.line(logical, line))?;
            }
            out.write_all(b"\n")?;
        }
        Ok(())
    })
}

fn measured_gzip_encode(input: impl Read, out: &mut (impl Write + ?Sized)) -> io::Result<()> {
    let start = Instant::now();
    let result = gzip_encode_to(input, out);
    RENDER_STATS.with_borrow_mut(|s| s.gzip_encode += start.elapsed());
    result
}

fn render_reader(mut f: impl Read, name: &str, format: Format, out: &mut (impl Write + ?Sized)) -> io::Result<()> {
    interrupted()?;
    if format == Format::Bytes {
        let mut block = vec![0u8; COPY_BLOCK];
        loop {
            interrupted()?;
            let n = read_retry(&mut f, &mut block)?;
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
            let decode = Instant::now();
            let decoded = gzip_decode_to(&mut input, MAX_GUNZIP_BYTES, &mut plain);
            RENDER_STATS.with_borrow_mut(|s| s.gzip_decode += decode.elapsed());
            match decoded {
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
                    RENDER_STATS.with_borrow_mut(|s| s.gzip_invalid += 1);
                    return measured_gzip_encode(b"<WITHHELD>\n".as_slice(), out);
                }
                Err(e) => return Err(e),
            }
        }
        return measured_gzip_encode(scrubbed.reader()?, out);
    }
    scrub_reader_lines(BufReader::with_capacity(COPY_BLOCK, f), name, format, out)
}

pub(crate) fn render_closed_detail(input: impl Read, name: &str, out: &mut impl Write) -> io::Result<()> {
    render_reader(input, name, Format::Detail, out)
}

#[cfg(test)]
fn render(src: &Path, format: Format, out: &mut (impl Write + ?Sized)) -> io::Result<()> {
    let name = src.file_name().and_then(|s| s.to_str()).ok_or_else(bad)?;
    render_reader(open_file(src)?, name, format, out)
}

const COPY_BLOCK: usize = 64 * 1024;
#[cfg(test)]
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
    // SAFETY: borrowed file, scalar offset/length and the off_t ABI selected above.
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

#[derive(Clone)]
pub(crate) struct Sha256 {
    state: [u32; 8],
    block: [u8; 64],
    fill: usize,
    total: u64,
}

impl Sha256 {
    pub(crate) fn new() -> Self {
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
    pub(crate) fn update(&mut self, mut data: &[u8]) {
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
    pub(crate) fn finish(mut self) -> [u8; 32] {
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
    sha_time: Duration,
}
impl<W: Write> Digest<W> {
    fn new(inner: W) -> Self {
        Self {
            inner,
            len: 0,
            sha: Sha256::new(),
            sha_time: Duration::ZERO,
        }
    }
    fn finish(self) -> (W, u64, [u8; 32]) {
        (self.inner, self.len, self.sha.finish())
    }
}
impl<W: Write> Write for Digest<W> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let n = self.inner.write(bytes)?;
        let start = Instant::now();
        self.sha.update(bytes.get(..n).ok_or_else(bad)?);
        self.sha_time += start.elapsed();
        self.len = self.len.saturating_add(n as u64);
        Ok(n)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}
#[cfg(test)]
fn digest_file(f: File) -> io::Result<(u64, [u8; 32])> {
    digest_read(f, COPY_BLOCK)
}
fn digest_read(mut f: impl Read, block_size: usize) -> io::Result<(u64, [u8; 32])> {
    let mut sink = Digest::new(io::sink());
    let mut block = vec![0u8; block_size];
    loop {
        interrupted()?;
        let n = read_retry(&mut f, &mut block)?;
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
struct Stamp(u64, u64, u64, i64, i64, i64, i64);
fn stamp(p: &Path) -> io::Result<Stamp> {
    let m = fs::symlink_metadata(p)?;
    if !m.is_file() {
        return Err(bad());
    }
    Ok(stamp_for(&m))
}
fn stamp_for(m: &fs::Metadata) -> Stamp {
    Stamp(m.dev(), m.ino(), m.len(), m.mtime(), m.mtime_nsec(), m.ctime(), m.ctime_nsec())
}
fn read_retry(source: &mut impl Read, buf: &mut [u8]) -> io::Result<usize> {
    loop {
        interrupted()?;
        match source.read(buf) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            result => return result,
        }
    }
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

struct Crc<W> {
    inner: W,
    crc: u32,
    crc_time: Duration,
}
impl<W: Write> Write for Crc<W> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let n = self.inner.write(bytes)?;
        let start = Instant::now();
        self.crc = update_crc(self.crc, bytes.get(..n).ok_or_else(bad)?);
        self.crc_time += start.elapsed();
        Ok(n)
    }
    fn flush(&mut self) -> io::Result<()> { self.inner.flush() }
}

struct Member {
    source: Option<(PathBuf, Stamp)>,
    // Sealed incidents can be read again through the original descriptor.
    // Other inputs need a private copy of their filtered bytes.
    incident: Option<incidents::Range>,
    relative: PathBuf,
    len: u64,
    sha: [u8; 32],
    crc: u32,
    time: FileTime,
}
impl Member {
    fn prepare(
        stage: &mut File,
        relative: PathBuf,
        source: Option<(PathBuf, Stamp)>,
        time: &mut FileTime,
        render: impl FnOnce(&mut dyn Write, &mut FileTime) -> io::Result<()>,
    ) -> io::Result<Self> {
        let start = Instant::now();
        let stage_start = STAGE_IO.get();
        let read = time.read;
        let digest = Digest::new(StageWriter(stage));
        let mut out = BufWriter::with_capacity(COPY_BLOCK, Crc { inner: digest, crc: u32::MAX, crc_time: Duration::ZERO });
        let result = render(&mut out, time).and_then(|_| out.flush());
        let (out, _) = out.into_parts();
        result?;
        let crc = !out.crc;
        let hash_update = out.inner.sha_time;
        let start_hash = Instant::now();
        let (_, len, sha) = out.inner.finish();
        RENDER_STATS.with_borrow_mut(|s| {
            s.member_sha += hash_update + start_hash.elapsed();
            s.member_crc += out.crc_time;
        });
        time.stage_io += STAGE_IO.get() - stage_start;
        time.sanitize += start.elapsed().saturating_sub((time.read - read) + (STAGE_IO.get() - stage_start));
        time.out_written = len;
        time.total += start.elapsed();
        let member = Self { source, incident: None, relative, len, sha, crc, time: *time };
        member.check_source()?;
        Ok(member)
    }
    fn check_source(&self) -> io::Result<()> {
        if let Some((src, identity)) = &self.source {
            if !clean(src) || stamp(src)? != *identity { return Err(bad()); }
        }
        Ok(())
    }
}

struct StageWriter<'a>(&'a mut File);
impl Write for StageWriter<'_> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        stage_io(|| self.0.write(bytes))
    }
    fn flush(&mut self) -> io::Result<()> { Ok(()) }
}

struct Export {
    stage: File,
    files: Vec<Member>,
    incidents: Vec<incidents::Slot>,
    failed_times: Vec<(PathBuf, FileTime)>,
    unsafe_files: u32,
    failed: bool,
    source_dirs: Vec<PathBuf>,
}
impl Export {
    fn new() -> io::Result<Self> {
        Ok(Self {
            stage: Prepared::spill_file()?,
            files: Vec::new(),
            incidents: Vec::new(),
            failed_times: Vec::new(),
            unsafe_files: 0,
            failed: false,
            source_dirs: Vec::new(),
        })
    }
    fn check_sources(&self) -> io::Result<()> {
        if self.failed { return Err(bad()); }
        for member in &self.files {
            interrupted()?;
            member.check_source()?;
        }
        Ok(())
    }
    fn trace_files(&self, trace: &mut String) {
        let files = self.files.iter().map(|m| (&m.relative, &m.time, true));
        let failed = self.failed_times.iter().map(|(path, time)| (path, time, false));
        let mut slow = Vec::new();
        for (i, (rel, time, ok)) in files.chain(failed).enumerate() {
            trace.push_str(if ok { "FILE " } else { "FILE_FAILED " });
            trace.push_str(&timed_row(rel, time, i));
            slow.push((i, rel, time));
        }
        slow.sort_by_key(|(_, _, t)| std::cmp::Reverse(t.total));
        trace.push_str("TOP_SLOW_FILES\n");
        for (i, rel, time) in slow.into_iter().take(8) {
            trace.push_str("SLOW ");
            trace.push_str(&timed_row(rel, time, i));
        }
    }
    fn copy(&mut self, src: PathBuf, relative: PathBuf, fmt: Format) {
        let start = Instant::now();
        if !clean(&src) || fs::symlink_metadata(&src).is_ok_and(|m| !m.is_file()) {
            self.unsafe_files += 1;
            return;
        }
        let mut time = FileTime::default();
        let identity = stamp(&src);
        let lookup = start.elapsed();
        let result = identity.and_then(|identity| {
            let start = Instant::now();
            let mut file = open_file(&src)?;
            let meta = file.metadata()?;
            if stamp_for(&meta) != identity { return Err(bad()); }
            let raw_len = state::raw_capture(&relative).then_some(identity.2);
            if raw_len.is_some_and(|len| len > MAX_RAW_SLOT || fmt != Format::Bytes
                || !raw_destination(&relative) || meta.nlink() != 1) {
                return Err(bad());
            }
            time.read += start.elapsed();
            let name = src.file_name().and_then(|n| n.to_str()).ok_or_else(bad)?;
            let mut cache = None;
            if fmt == Format::Detail && (name == "detail.txt" || name.starts_with("detail.txt.")) {
                cache = crate::logd::closed_detail_cache(&src, &mut file);
                if cache.is_none() { file.rewind()?; }
                RENDER_STATS.with_borrow_mut(|s| {
                    if let Some(c) = &cache {
                        s.cache_hit += 1;
                        s.cache_input += c.input_len;
                        s.cache_output += c.output_len;
                        s.cache_sha += c.digest_time;
                    } else { s.cache_miss += 1; }
                });
            }
            let start_cache = cache.as_ref().map(|c| (c.output_len, c.output_sha, c.output_crc));
            let member = Member::prepare(&mut self.stage, relative.clone(), Some((src.clone(), identity)), &mut time, |out, time| {
                if let Some(c) = cache {
                    time.input = c.input_len;
                    io::copy(&mut c.file.take(c.output_len), out)?;
                    Ok(())
                } else if let Some(len) = raw_len {
                    // Exact binary bytes, bounded even if the slot is extended.
                    // A changed identity fails the whole snapshot in check_source.
                    render_reader(TimedReader(time, file).take(len), name, fmt, out)
                } else {
                    render_reader(TimedReader(time, file), name, fmt, out)
                }
            })?;
            if raw_len.is_some_and(|len| member.len != len) { return Err(bad()); }
            if start_cache.is_some_and(|c| c != (member.len, member.sha, member.crc)) { return Err(bad()); }
            Ok(member)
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
    fn generated(&mut self, name: &str, data: &[u8]) -> io::Result<()> {
        let mut time = FileTime::default();
        let member = Member::prepare(&mut self.stage, name.into(), None, &mut time, |out, time| {
            time.input = data.len() as u64;
            out.write_all(data)
        })?;
        self.files.push(member);
        Ok(())
    }
    fn dir(&mut self, src: &Path, relative: &Path, own: bool) -> io::Result<()> {
        if !safe_dir(src) {
            self.unsafe_files += 1;
            return Ok(());
        }
        for path in listed(src)? {
            let Some(basename) = path.file_name() else { return Err(bad()); };
            let name = basename.to_str().ok_or_else(bad)?;
            if name.starts_with('.') { continue; }
            if name.strip_suffix(".tmp").is_some_and(is_scrubbed_log_name) { continue; }
            let target = relative.join(basename);
            // Unknown text remains subject to the conservative export policy.
            // Other old file types remain internal.
            let fmt = if state::raw_capture(&path) {
                Format::Bytes
            } else if path.extension().is_some_and(|ext| ext.as_encoded_bytes().eq_ignore_ascii_case(b"bin")) {
                self.unsafe_files += 1;
                continue;
            } else if name.ends_with(".gz") {
                if own { Format::OwnGz } else { Format::DetailGz }
            } else if own {
                Format::Own
            } else if is_scrubbed_log_name(name) {
                Format::Detail
            } else if trace_name(&target, 0) != "member-0" {
                Format::Bytes
            } else {
                self.unsafe_files += 1;
                continue;
            };
            self.copy(path.clone(), target, fmt);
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
    fn segment(&mut self, dir: &Path, name: &std::ffi::OsStr) {
        self.count += 1;
        self.last = name.to_string_lossy().into_owned();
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

fn listed(dir: &Path) -> io::Result<Vec<PathBuf>> {
    if !safe_dir(dir) { return Err(bad()); }
    let mut paths = fs::read_dir(dir)?.map(|e| e.map(|e| e.path()))
        .collect::<io::Result<Vec<_>>>()?;
    paths.sort_unstable();
    Ok(paths)
}

fn stage_own(base: &Path, mut inputs: Vec<(PathBuf, String)>, closed_faults: bool) -> io::Result<()> {
    let faults = if closed_faults { listed(&base.join("faults"))? } else { Vec::new() };
    for p in faults {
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
    // Every pending spool is part of this snapshot. Capacity pressure must
    // stop a move, never evict a pending export.
    if !inputs.is_empty() && listed(&spool)?.len() >= SPOOL_DIR_LIMIT {
        // The caller can export these inputs in place while their writers are closed.
        return Err(io::Error::new(io::ErrorKind::StorageFull, "pending log spool is full"));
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
    if incidents::safe_label(relative) {
        return relative.to_string_lossy().into_owned();
    }
    let digits = |v: &str, min, max| (min..=max).contains(&v.len()) && v.bytes().all(|b| b.is_ascii_digit());
    let known_dir = |dir: &str| {
        if matches!(dir, "seg" | "spool" | "before" | "nemesis" | "pending") { return true; }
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
            let generated = stem.strip_suffix(".log").and_then(|s| s.split_once(".g"))
                .is_some_and(|(app, gen)| matches!(app, "aa" | "cp" | "navi")
                    && digits(gen.strip_suffix(".1").unwrap_or(gen), 1, 20));
            state::raw_capture(Path::new(s)) || generated || matches!(stem, "detail.txt" | "events.txt" | "events-first.txt" | "conn.txt" | "audio.txt"
                | "cluster.txt" | "nav.txt" | "navlog.txt" | "sessions.txt" | "procs.txt" | "services.txt"
                | "filter.stats" | "detail.stats" | "filter.done" | "detail.done" | "pcm.stats" | "tbt-shadow.stats"
                | "seg.meta" | "seg.kib" | "fault.context" | "fault-context.txt" | "hb" | "marks.txt"
                | "live.kv" | "near" | "audiowant" | "fault.mark"
                | "aa.log" | "aa.1.log" | "cp.log" | "cp.1.log" | "navi.log" | "navi.1.log"
                | "usb-handler.log" | "usb-session.log" | "sysinfo.txt" | "collect-trace.txt" | "REPORT.txt"
                | "fault-aa-end.txt" | "fault-cp-end.txt" | "fault-audio.txt" | "fault-transport.txt"
                | "fault-wifi.txt" | "fault-usb.txt" | "fault-proc.txt")
        };
        if !allowed { return format!("member-{index}"); }
    }
    relative.to_string_lossy().into_owned()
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
fn write_payload(exp: &mut Export, base: &Path, upper: Option<u64>, trace: &mut String) -> io::Result<Payload> {
    let prepare = Instant::now();
    let segments = listed(&base.join("seg"))?.into_iter().filter(|p| {
        p.file_name().and_then(|v| v.to_str()).and_then(|v| v.strip_prefix('s'))
            .filter(|v| v.len() == 6 && v.bytes().all(|b| b.is_ascii_digit()))
            .and_then(|v| v.parse::<u64>().ok())
            .is_some_and(|n| upper.is_none_or(|max| n <= max))
    }).collect::<Vec<_>>();
    restore_marks(base)?;
    let saved = base.join("marks.save");
    if regular(&base.join("marks.txt")) {
        fs::rename(base.join("marks.txt"), &saved)?;
    }
    let mut stats = Stats::default();
    trace_step(trace, "prepare_spool", prepare);
    for d in segments {
        if !safe_dir(&d) {
            exp.unsafe_files += 1;
            continue;
        }
        if state::empty_segment(&d) && listed(&d)?.is_empty() {
            exp.source_dirs.push(d);
            continue;
        }
        let name = d.file_name().ok_or(io::ErrorKind::InvalidData)?;
        stats.segment(&d, name);
        exp.dir(&d, &Path::new("seg").join(name), false)?;
    }
    for d in listed(&base.join("spool"))? {
        let name = d.file_name().ok_or(io::ErrorKind::InvalidData)?;
        exp.dir(&d, &Path::new("spool").join(name), true)?;
    }
    exp.dir(&base.join("before"), Path::new("spool/before"), true)?;
    if regular(&saved) {
        exp.copy(saved, PathBuf::from("spool/marks.txt"), Format::Bytes);
    }
    incidents::stage(base, exp)?;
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
        let dst = format!("nemesis/{name}");
        exp.generated(&dst, &data)?;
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
    exp.generated("sysinfo.txt", info.as_bytes())?;
    Ok(Payload { stats, log_files, usb_logs, queue, sysinfo_time })
}
fn legacy_seal(always: bool, session: bool, trace: &mut String) -> io::Result<()> {
    let gate_start = Instant::now();
    // The fast path may already have cleared the property before timing out.
    // A legacy writer still needs a full cache lifetime from this fallback.
    let flushed = session || (always && first(&runfile("paused")) != boot());
    if flushed { crate::prop::set("persist.danpung.log", "0")?; }
    let gate = Instant::now();
    if flushed { wait_until(after(gate, 2))?; }
    trace_step(trace, "gate", gate_start);
    let stop = Instant::now();
    let proof = jobs::collect_stop()?;
    trace_step(trace, "ready_stop", stop);
    let drain = Instant::now();
    if jobs::drain_writers() != 0 || jobs::logger_running() || jobs::detail_live() {
        return Err(io::Error::other("기록 프로세스가 멈추지 않았습니다."));
    }
    trace_step(trace, "drain_writers", drain);
    if flushed { wait_until(after(gate, 3))?; }
    jobs::check_collect_drain(proof.as_deref())
}

fn phase(trace: &mut String, step: &str, tap: Instant, start: Instant) {
    trace.push_str(&format!("STEP name={step} wall_ms={} since_tap_ms={}\n",
        start.elapsed().as_millis(), tap.elapsed().as_millis()));
}

fn snapshot_pin() -> io::Result<File> {
    let file = fs::OpenOptions::new().write(true).create(true).truncate(false)
        .mode(0o600).custom_flags(NOFOLLOW | 0x800).open(runfile("collect.pin"))?;
    if !file.metadata()?.is_file() { return Err(bad()); }
    // 감독자가 이전 로그를 정리하기 시작한 직후의 수집 요청도 같은 잠금을
    // 획득해야 한다. 대기 중에는 원본을 옮기거나 수집 상태를 바꾸지 않는다.
    lock_snapshot(&file, Duration::from_secs(1))?;
    Ok(file)
}

fn lock_snapshot(file: &File, budget: Duration) -> io::Result<()> {
    let start = Instant::now();
    loop {
        interrupted()?;
        let Err(err) = file.try_lock().map_err(io::Error::from) else {
            return Ok(());
        };
        let left = budget.saturating_sub(start.elapsed());
        if left.is_zero() || !matches!(err.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted) {
            return Err(err);
        }
        std::thread::sleep(left.min(Duration::from_millis(20)));
    }
}

fn hex_sha(sha: &[u8; 32]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(64);
    for b in sha { let _ = write!(out, "{b:02x}"); }
    out
}

fn commit_archive(receipt: &str) -> io::Result<()> {
    let p = runfile("last-collect-commit.txt");
    if p.is_symlink() { return Err(bad()); }
    atomic(&p, receipt.as_bytes(), 0o600)?;
    open_file(&p)?.sync_all()?;
    File::open(runfile(""))?.sync_all()
}

fn reclaim(exp: Export, lost: &Path, lost_stamp: Option<Stamp>, collect: Instant, trace: &mut String) -> bool {
    let start = Instant::now();
    let mut pending = incidents::reclaim(&path(LOG), &exp.incidents);
    let mut deleted = exp.incidents.len().saturating_sub(pending);
    for (src, identity) in exp.files.into_iter().filter_map(|m| m.source)
        .chain(lost_stamp.map(|s| (lost.to_owned(), s)))
    {
        if interrupted().is_ok() && clean(&src) && stamp(&src).is_ok_and(|s| s == identity)
            && fs::remove_file(&src).is_ok()
        {
            deleted += 1;
        } else {
            pending += 1;
        }
    }
    // Directories can still contain newer or unsupported entries.
    if interrupted().is_ok() {
        let base = path(LOG);
        for d in exp.source_dirs {
            if d != base.join("before") && d != base.join("faults") && safe_dir(&d) {
                let _ = fs::remove_dir(d);
            }
        }
    }
    trace.push_str(&format!("RECLAIM deleted={deleted} pending={pending}\n"));
    phase(trace, "reclaim", collect, start);
    pending != 0
}

struct Saved {
    archive_name: String,
    partial: bool,
    cleanup_pending: bool,
}

fn archive(usb: &Usb, block_io: Option<&BlockIo>, always: bool, session: bool, started: Instant, trace: &mut String) -> io::Result<Saved> {
    let _pin = snapshot_pin()?;
    let base = path(LOG);
    atomic(&runfile("lock/collecting"), b"", 0o600)?;
    let barrier = Instant::now();
    let seal = jobs::seal_collect(always, session, started, trace)?;
    if seal.is_none() { legacy_seal(always, session, trace)?; }
    phase(trace, "barrier", started, barrier);
    let stage = Instant::now();
    let mut exp = Export::new()?;
    let (upper, apps) = match seal {
        Some(seal) => (Some(seal.last_segment.unwrap_or(0)), seal.app_files),
        None => (None, state::own_files()),
    };
    let closed_faults = !always || upper.is_none();
    let staged = stage_own(&base, apps.clone(), closed_faults);
    let moved = staged.is_ok();
    if let Err(e) = staged {
        if e.kind() != io::ErrorKind::StorageFull { return Err(e); }
        for (src, name) in apps {
            let fmt = if state::raw_capture(Path::new(&name)) { Format::Bytes } else { Format::Own };
            exp.copy(src, Path::new("spool/pending").join(name), fmt);
        }
        if closed_faults {
            exp.dir(&base.join("faults"), Path::new("spool/pending"), true)?;
        }
    }
    phase(trace, "seal", started, stage);
    let prepare = Instant::now();
    let payload = write_payload(&mut exp, &base, upper, trace);
    exp.trace_files(trace);
    let render_stats = RENDER_STATS.with_borrow(RenderStats::report);
    trace.push_str(&render_stats);
    let Payload { stats, log_files, usb_logs, queue, sysinfo_time } = payload?;
    exp.check_sources()?;
    if always && moved && upper.is_none() && first(&runfile("paused")) != boot() {
        jobs::capture_requested(true)?;
        atomic(&runfile("lock/resume"), b"", 0o600)?;
        let _ = jobs::ensure_service();
    }
    phase(trace, "prepare", started, prepare);
    let lost_path = base.join("lost");
    let lost_stamp = stamp(&lost_path).ok();
    let lost = first(&lost_path).split_whitespace()
        .map(|v| v.parse::<u64>().unwrap_or(0)).collect::<Vec<_>>();
    let partial = stats.unclean > 0 || stats.gaps > 0 || exp.unsafe_files > 0;
    let result = if partial { "PARTIAL" } else { "OK" };
    let label = |v: &str| if v.is_empty() { "none".to_owned() } else { v.to_owned() };
    let table = fs::read_to_string(path("/proc/self/mountinfo")).unwrap_or_default();
    let (fstype, opts) = mount_summary(&table, &usb.name);
    let mut report = format!(
        "RESULT={result}\nreport_version=2\narchive_format=ZIP_STORED\nverification_scope=prepared_members\nstorage_tree=disabled\nrecording_result={result}\nnemesis_queue_rows={queue}\nsegments={} first={} last={} boots={} recorded_seconds={} files={log_files} accepted={} unclean={} ring_gaps={} ring_lost_lines={} evicted_segments={} evicted_sparse={} evicted_kib={} unsafe={} usb_logs={usb_logs} detail_lines={} detail_lost={} detail_lag_s={} uptime={}\nUSB_MOUNT fstype={fstype} mount_opts={opts}\nCOLLECT_MS prepare={} sysinfo={} total={}\n",
        stats.count, label(&stats.first), label(&stats.last), stats.boots, stats.seconds,
        stats.accepted, stats.unclean, stats.gaps, stats.lost, lost.first().unwrap_or(&0),
        lost.get(2).unwrap_or(&0), lost.get(1).unwrap_or(&0), exp.unsafe_files, stats.detail,
        stats.dropped, stats.lag, up_raw(), prepare.elapsed().as_millis(),
        sysinfo_time.as_millis(), started.elapsed().as_millis(),
    );
    if !exp.incidents.is_empty() {
        report.push_str(&format!("INCIDENTS included={} window_ms=60000 limit=10\n", exp.incidents.len()));
    }
    report.push_str(&render_stats);
    use std::fmt::Write as _;
    for (i, m) in exp.files.iter().enumerate() {
        let _ = writeln!(report, "MEMBER rel={} bytes={} crc32={:08x} sha256={}",
            trace_name(&m.relative, i), m.len, m.crc, hex_sha(&m.sha));
    }
    exp.generated("collect-trace.txt", trace.as_bytes())?;
    exp.generated("REPORT.txt", report.as_bytes())?;
    let published = usb.publish(&mut exp, started, trace)?;
    let hash = hex_sha(&published.sha);
    let reverify = if published.cold { "cold" } else { "cached" };
    let receipt = format!("ARCHIVE bytes={} sha256={hash} reverify={reverify} name={}\n",
        published.bytes, published.name);
    trace.push_str(&receipt);
    let receipt = receipt + &format!("SNAPSHOT first={} last={} segments={} members={} log_files={log_files}\n",
        label(&stats.first), label(&stats.last), stats.count, exp.files.len());
    trace.push_str(&BlockIo::report(block_io));
    let start = Instant::now();
    let committed = interrupted().and_then(|_| commit_archive(&receipt)).is_ok();
    phase(trace, "receipt", started, start);
    let originals = exp.files.iter().filter(|m| m.source.is_some()).count() + exp.incidents.len() + usize::from(lost_stamp.is_some());
    let archive_name = published.name.clone();
    let confirmed = committed && published.cold && usb.confirmed(&published).is_ok();
    drop(published);
    let cleanup_pending = if confirmed && exp.check_sources().is_ok() {
        reclaim(exp, &lost_path, lost_stamp, started, trace)
    } else {
        trace.push_str(&format!("RECLAIM deleted=0 pending={originals}\n"));
        !committed || originals != 0
    };
    Ok(Saved { archive_name, partial, cleanup_pending })
}

pub(super) fn sysinfo() -> i32 {
    reply_raw!("{}", info::summary(0, &mut String::new()));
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
        // SAFETY: cancel has the signal ABI and only performs one atomic store.
        unsafe {
            signal(sig, cancel);
        }
    }
    trace.push_str("STEP name=tap wall_ms=0 since_tap_ms=0\n");
    let pick = Instant::now();
    let name = match pick_usb(explicit) {
        Ok(name) => name,
        Err(e) => return refuse(&e.to_string()),
    };
    let block_io = BlockIo::sample(&name);
    trace_step(trace, "pick_usb", pick);
    let open_root = Instant::now();
    let usb = match Usb::new(name) {
        Ok(u) => u,
        Err(e) => return refuse(&e.to_string()),
    };
    phase(trace, "usb-root", started, open_root);
    let always = prop("persist.danpung.lane.log") == "1";
    let session = regular(&path(LOG).join("session"));
    let info_only = !always && !session && !unsaved();
    let result = archive(&usb, block_io.as_ref(), always, session, started, trace);
    let _ = remove(&runfile("lock/collecting"));
    let _ = remove(&runfile("lock/resume"));
    if result.is_err() {
        let _ = restore_marks(&path(LOG));
    }
    let recording = if always {
        let _ = remove(&path(LOG).join("session"));
        first(&runfile("paused")) == boot()
            || (jobs::capture_requested(true).is_ok() && jobs::ensure_service())
    } else if session {
        if result.is_ok() {
            jobs::end_session().is_ok()
        } else {
            jobs::capture_requested(true).is_ok() && jobs::ensure_service()
        }
    } else {
        true
    };
    if !recording {
        trace.push_str("RECORDING recovery=failed\n");
        if result.is_err() { return refuse("USB 저장과 기록 재개에 실패했습니다."); }
    }
    if result.is_err() {
        if let sig @ 1..=31 = CANCELLED.load(Ordering::Relaxed) {
            return 128 + sig;
        }
    }
    match result {
        Ok(saved) => {
            if !always {
                state::trace_remaining(trace);
            }
            let message = if saved.cleanup_pending {
                "저장 성공·내부 정리 보류."
            } else if saved.partial {
                "일부 구간에 빠진 부분이 있을 수 있지만 저장을 마쳤습니다."
            } else if info_only {
                "일반 기록 없이 기기 정보를 저장했습니다."
            } else {
                "저장 완료."
            };
            phase(trace, "ui-ready", started, Instant::now());
            replyln!("{message} {}. 이제 USB를 빼도 됩니다.", saved.archive_name);
            if !recording { replyln!("기록 상태는 진단 탭에서 확인하세요."); }
            0
        }
        Err(e) => refuse(&format!("USB 저장 실패. 기록은 기기에 남아 있습니다. {e}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_pin_waits_for_a_short_prune_and_never_steals_the_lock() {
        let path = std::env::temp_dir().join(format!("dp-collect-pin-{}", std::process::id()));
        let pruning = File::create_new(&path).unwrap();
        let collecting = File::open(&path).unwrap();
        let observer = File::open(&path).unwrap();
        fs::remove_file(path).unwrap();
        lock_snapshot(&pruning, Duration::ZERO).unwrap();
        let start = Instant::now();
        let limit = Duration::from_millis(30);
        assert_eq!(lock_snapshot(&collecting, limit).unwrap_err().kind(), io::ErrorKind::WouldBlock);
        assert!(start.elapsed() >= limit);
        let release = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(60));
            drop(pruning);
        });
        lock_snapshot(&collecting, Duration::from_secs(1)).unwrap();
        release.join().unwrap();
        assert_eq!(lock_snapshot(&observer, Duration::ZERO).unwrap_err().kind(), io::ErrorKind::WouldBlock);
        // fork can keep another descriptor alive until exec. Make that
        // case deterministic and retain the immediate reacquisition check.
        let duplicate = collecting.try_clone().unwrap();
        drop(collecting);
        assert_eq!(lock_snapshot(&observer, Duration::ZERO).unwrap_err().kind(), io::ErrorKind::WouldBlock);
        duplicate.unlock().unwrap();
        lock_snapshot(&observer, Duration::ZERO).unwrap();
    }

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
        let mut out = Digest::new(TwoBytes(false));
        assert!(out.write_all(b"12345").is_err());
        let (_, n, sha) = out.finish();
        assert_eq!((n, sha), (2, d_common::sha256(b"12")));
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
    #[test]
    fn staging_limit_preserves_all_pending_spools() {
        let base = std::env::temp_dir().join(format!("dcore-spool-limit-{}", std::process::id()));
        fs::create_dir(&base).unwrap();
        let _guard = ShmDir(base.clone());
        let spool = base.join("spool");
        let faults = base.join("faults");
        fs::create_dir(&spool).unwrap();
        fs::create_dir(&faults).unwrap();
        for seq in 1..=8 {
            fs::write(base.join("seq"), format!("{seq}\n")).unwrap();
            fs::write(faults.join("fault-test.txt"), [seq as u8; 1024]).unwrap();
            stage_own(&base, Vec::new(), true).unwrap();
        }
        fs::write(faults.join("fault-test.txt"), b"pending").unwrap();
        assert_eq!(stage_own(&base, Vec::new(), true).unwrap_err().kind(), io::ErrorKind::StorageFull);
        assert_eq!(entries(&spool).len(), 8);
        assert_eq!(fs::read(faults.join("fault-test.txt")).unwrap(), b"pending");
        assert!(base.join("spool/c000001/fault-test.txt").exists());
    }

    #[test]
    fn export_prepares_legacy_member_bytes_and_detects_source_mutation() {
        let dir = std::env::temp_dir().join(format!("dcore-collect-export-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let _guard = ShmDir(dir.clone());
        let mut pii = b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766\n".to_vec();
        pii.extend_from_slice(b"12-10 09:00:00.200 100 101 I DanpungNav: road=123:Sample 45\n");
        pii.extend_from_slice(&log_fixture(300));
        let sources = [
            ("events.txt", pii.clone(), Format::Detail),
            ("events.txt.1.gz", gzip_encode(&pii), Format::DetailGz),
            ("aa.1.log", pii.clone(), Format::Own),
            ("aa.log.gz", gzip_encode(&pii), Format::OwnGz),
            ("blob.bin", Rng(0x5EED_0000_0000_0007).bytes(3 * COPY_BLOCK + 9, 0), Format::Bytes),
        ];
        let mut exp = Export::new().unwrap();
        for (name, body, fmt) in &sources {
            let src = dir.join(name);
            fs::write(&src, body).unwrap();
            exp.copy(src, Path::new("seg").join(name), *fmt);
        }
        exp.check_sources().unwrap();
        exp.stage.rewind().unwrap();
        assert_eq!(exp.files.len(), sources.len());
        for (m, (name, _, fmt)) in exp.files.iter().zip(&sources) {
            let mut expected = Vec::new();
            oracle::render(&m.source.as_ref().unwrap().0, *fmt, &mut expected).unwrap();
            let mut staged = vec![0; expected.len()];
            exp.stage.read_exact(&mut staged).unwrap();
            assert_eq!(staged, expected, "{name}");
            assert_eq!((m.len, m.sha, m.crc), (expected.len() as u64, d_common::sha256(&expected), crc32_ieee(&expected)));
        }
        fs::write(dir.join("events.txt"), b"new source").unwrap();
        assert!(exp.check_sources().is_err());
    }

    #[test]
    fn only_fixed_aa_slots_are_eligible_for_binary_export() {
        let dir = std::env::temp_dir().join(format!("dcore-collect-raw-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let _guard = ShmDir(dir.clone());
        fs::write(dir.join("aa-raw.0.bin"), b"TEST_RAW_CAPTURE").unwrap();
        fs::write(dir.join("aa-raw.2.bin"), b"UNKNOWN_SLOT").unwrap();
        fs::write(dir.join("aa-raw.other.bin"), b"UNKNOWN_MEMBER").unwrap();
        fs::write(dir.join("AA-RAW.0.BIN"), b"UNKNOWN_ALIAS").unwrap();
        fs::write(dir.join("detail.txt"), b"ordinary ready\n").unwrap();
        let mut exp = Export::new().unwrap();
        exp.dir(&dir, Path::new("seg/s000001"), false).unwrap();
        assert_eq!(exp.files.len(), 2);
        assert!(exp.files[0].relative.ends_with("aa-raw.0.bin"));
        assert!(exp.files[1].relative.ends_with("detail.txt"));
        assert_eq!(fs::read(dir.join("aa-raw.0.bin")).unwrap(), b"TEST_RAW_CAPTURE");
        assert!(raw_destination(Path::new("spool/c000013-4/aa-raw.1.bin")));
        assert!(!raw_destination(Path::new("spool/unrelated/aa-raw.0.bin")));
        assert!(!raw_destination(Path::new("seg/s000001/other/aa-raw.0.bin")));
        let too_big = dir.join("aa-raw.1.bin");
        File::create(&too_big).unwrap().set_len(MAX_RAW_SLOT + 1).unwrap();
        exp.copy(too_big.clone(), "spool/pending/aa-raw.1.bin".into(), Format::Bytes);
        assert!(exp.check_sources().is_err());
        assert_eq!(too_big.metadata().unwrap().len(), MAX_RAW_SLOT + 1);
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
            replyln!(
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
        replyln!("encode old={a:?} new={b:?} decode old={c:?} new={d:?} sha256(16MiB)={:?}", t.elapsed());
        fs::remove_dir_all(dir).unwrap();
    }
}
