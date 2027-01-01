// SPDX-License-Identifier: GPL-3.0-or-later
//! USB 복사가 끝날 때까지 닫힌 원본 파일과 USB 디렉터리의 신원을 유지한다.
mod audio;
mod gzip;
mod info;
pub(crate) mod incidents;
pub(super) mod filter_usb;
mod timing;
mod zip;
use gzip::{gzip_decode_to, gzip_encode_to, MAX_GUNZIP_BYTES, MAX_GZIP_SRC_BYTES};
pub(crate) use gzip::update_crc;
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
pub(super) fn safe_text(p: &Path, max: usize) -> Option<String> {
    clean(p).then(|| read_app_record(p, max)).flatten()
}
pub(super) fn open_file(p: &Path) -> io::Result<File> {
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

fn render_reader(f: impl Read, name: &str, format: Format, out: &mut (impl Write + ?Sized)) -> io::Result<()> {
    render_tapped(f, name, format, out, None)
}

fn render_tapped(mut f: impl Read, name: &str, format: Format, out: &mut (impl Write + ?Sized),
                 timeline: Option<&mut audio::Timeline>) -> io::Result<()> {
    interrupted()?;
    if format == Format::Bytes {
        let mut out = audio::Tap::new(out, timeline);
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
                    let mut writer = BufWriter::with_capacity(COPY_BLOCK, audio::Tap::new(&mut scrubbed, timeline));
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
    scrub_reader_lines(BufReader::with_capacity(COPY_BLOCK, f), name, format, &mut audio::Tap::new(out, timeline))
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
pub(super) fn digest_read(mut f: impl Read, block_size: usize) -> io::Result<(u64, [u8; 32])> {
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
    timeline: audio::Timeline,
    files: Vec<Member>,
    incidents: Vec<incidents::Slot>,
    failed_times: Vec<(PathBuf, FileTime)>,
    unsafe_files: u32,
    // Aggregate only. A rejected entry's name may itself contain private data.
    excluded: [u32; 4],
    failed: bool,
    source_dirs: Vec<PathBuf>,
}
enum Excluded {
    Path,
    Binary,
    Unknown,
    Capsule,
}

impl Export {
    fn exclude(&mut self, reason: Excluded) {
        self.unsafe_files = self.unsafe_files.saturating_add(1);
        let bucket = &mut self.excluded[reason as usize];
        *bucket = bucket.saturating_add(1);
    }

    fn new() -> io::Result<Self> {
        Ok(Self {
            stage: Prepared::spill_file()?,
            timeline: audio::Timeline::default(),
            files: Vec::new(),
            incidents: Vec::new(),
            failed_times: Vec::new(),
            unsafe_files: 0,
            excluded: [0; 4],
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
        // Only the eight slowest files are printed. Inserting after
        // equal durations preserves export order even on a full tie.
        let mut slow: Vec<(usize, &PathBuf, &FileTime)> = Vec::with_capacity(8);
        for (i, (rel, time, ok)) in files.chain(failed).enumerate() {
            trace.push_str(if ok { "FILE " } else { "FILE_FAILED " });
            trace.push_str(&timed_row(rel, time, i));
            let at = slow.partition_point(|(_, _, other)| other.total >= time.total);
            if at < 8 {
                if slow.len() == 8 {
                    slow.pop();
                }
                slow.insert(at, (i, rel, time));
            }
        }
        trace.push_str("TOP_SLOW_FILES\n");
        for (i, rel, time) in slow {
            trace.push_str("SLOW ");
            trace.push_str(&timed_row(rel, time, i));
        }
    }
    fn copy(&mut self, src: PathBuf, relative: PathBuf, fmt: Format) {
        let start = Instant::now();
        if !clean(&src) || fs::symlink_metadata(&src).is_ok_and(|m| !m.is_file()) {
            self.exclude(Excluded::Path);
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
            let timeline = audio::include(name).then_some(&mut self.timeline);
            let member = Member::prepare(&mut self.stage, relative.clone(), Some((src.clone(), identity)), &mut time, |out, time| {
                if let Some(c) = cache {
                    time.input = c.input_len;
                    io::copy(&mut c.file.take(c.output_len), &mut audio::Tap::new(out, timeline))?;
                    Ok(())
                } else if let Some(len) = raw_len {
                    // Exact binary bytes, bounded even if the slot is extended.
                    // A changed identity fails the whole snapshot in check_source.
                    render_reader(TimedReader(time, file).take(len), name, fmt, out)
                } else {
                    render_tapped(TimedReader(time, file), name, fmt, out, timeline)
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
            self.exclude(Excluded::Path);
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
                self.exclude(Excluded::Binary);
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
                self.exclude(Excluded::Unknown);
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
// Keep USB I/O and recovery out of the already large ARM archive path.
#[inline(never)]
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
    if relative == Path::new("audio-timeline.txt") || incidents::safe_label(relative) {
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
                | "filter.stats" | "detail.stats" | "filter.done" | "detail.done" | "pcm.stats" | "pcm-long.stats" | "tbt-shadow.stats"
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
            exp.exclude(Excluded::Path);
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
    if let Some(text) = exp.timeline.render() {
        exp.generated("audio-timeline.txt", text.as_bytes())?;
    }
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

pub(super) fn hex_sha(sha: &[u8; 32]) -> String {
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

#[inline(never)]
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
    if partial {
        let mut reasons = Vec::new();
        if stats.unclean > 0 { reasons.push("unclean"); }
        if stats.gaps > 0 { reasons.push("ring_gap"); }
        if exp.unsafe_files > 0 {
            reasons.push("excluded");
            let [path, binary, unknown, capsule] = exp.excluded;
            report.push_str(&format!("EXCLUDED path={path} binary={binary} unknown={unknown} capsule={capsule}\n"));
        }
        report.push_str(&format!("partial_reason={}\n", reasons.join(",")));
    }
    if !exp.incidents.is_empty() {
        report.push_str(&format!("INCIDENTS included={} window_ms=60000 limit={}\n", exp.incidents.len(), incidents::LIMIT));
    }
    report.push_str(&render_stats);
    use std::fmt::Write as _;
    for (i, m) in exp.files.iter().enumerate() {
        let _ = writeln!(report, "MEMBER rel={} bytes={} crc32={:08x} sha256={}",
            trace_name(&m.relative, i), m.len, m.crc, hex_sha(&m.sha));
    }
    exp.generated("collect-trace.txt", trace.as_bytes())?;
    exp.generated("REPORT.txt", report.as_bytes())?;
    // Preserve a numeric breadcrumb for a later sysinfo-only retry as well.
    let audio = exp.files.iter().any(|m| m.relative == Path::new("audio-timeline.txt"));
    trace.push_str(&format!("PAYLOAD incidents={} audio={} unsafe={}\n",
        exp.incidents.len(), u8::from(audio), exp.unsafe_files));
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
mod oracle;
#[cfg(test)]
mod samples;
#[cfg(test)]
mod tests;
