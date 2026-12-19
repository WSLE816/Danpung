//! Read-only metadata inventory for the USB log export. Raw user paths and file contents never leave this process.
use std::collections::{HashMap, HashSet};
use std::ffi::{CStr, CString, OsStr, OsString};
use std::fmt;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::mem::MaybeUninit;
use std::os::fd::{AsFd, AsRawFd, FromRawFd, IntoRawFd, RawFd};
use std::os::unix::ffi::{OsStrExt, OsStringExt};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};

const MOUNTS: &str = "/proc/self/mountinfo";
const KEY: &str = "/data/nemesis/danpung-storage.key";
const PUBLIC: &[&str] = &[
    "/",
    "/system",
    "/system/app",
    "/system/lib",
    "/system/bin",
    "/system/xbin",
    "/system/etc",
    "/system/framework",
    "/system/onebin",
    "/vendor",
    "/vendor/lib",
    "/data",
    "/data/app",
    "/data/data",
    "/data/system",
    "/data/dalvik-cache",
    "/data/local",
    "/data/local/tmp",
    "/data/tombstones",
    "/data/anr",
    "/data/media",
    "/data/nemesis",
    "/data/nemesis/apps",
    "/data/nemesis/apps/danpung",
    "/data/nemesis/apps/danpung/bin",
    "/data/nemesis/apps/danpung/dp-manager",
    "/data/nemesis/livepatch",
    "/data/nemesis/livepatch/out",
    "/data/nemesis/livepatch/work",
    "/data/nemesis/livepatch/cache",
    "/data/nemesis/livepatch/lower",
    "/data/nemesis/livepatch/pkg",
    "/data/nemesis/livepatch/stock",
    "/data/nemesis/livepatch/table",
    "/data/nemesis/backup",
    "/data/nemesis/logs",
    "/data/nemesis/db",
    "/data/nemesis/tmp",
    "/data/nemesis/danpung-log",
    "/data/nemesis/danpung-log/seg",
    "/data/nemesis/danpung-log/spool",
    "/data/nemesis/danpung-log/run",
    "/data/nemesis/danpung-log/before",
    "/data/nemesis/danpung-control",
    "/data/nemesis/danpung-native",
    KEY,
    "/data/data/com.daudio.app.dipo",
    "/data/data/com.tcc.iap2server",
    "/data/data/com.google.android.projection.sink",
    "/data/data/com.android.bluetooth",
    "/cache",
    "/oem_data",
    "/mnt",
    "/storage",
    "/persist",
    "/factory",
    "/system/vendor",
    "/system/lib/libCarPlayAudio.so",
    "/system/lib/libCarPlayCore.so",
    "/system/lib/libiap2session.so",
];

fn bad() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "invalid storage metadata")
}
fn c_name(s: &OsStr) -> io::Result<CString> {
    CString::new(s.as_bytes()).map_err(|_| bad())
}

fn read_key() -> io::Result<[u8; 32]> {
    let mut f = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(KEY)?;
    let m = f.metadata()?;
    // SAFETY: geteuid returns the effective uid without pointers or side effects.
    let owner = unsafe { libc::geteuid() };
    if !m.is_file()
        || m.mode() & 0o777 != 0o600
        || m.uid() != owner
        || m.nlink() != 1
        || m.len() != 32
    {
        return Err(bad());
    }
    let mut key = [0; 32];
    f.read_exact(&mut key)?;
    Ok(key)
}

fn token(key: &[u8; 32], domain: &[u8], value: &[u8]) -> String {
    let mut pad = [0x36; 64];
    for (p, k) in pad.iter_mut().zip(key) {
        *p ^= *k;
    }
    let mut inner = md5::Context::new();
    inner.consume(pad);
    inner.consume(domain);
    inner.consume([0]);
    inner.consume(value);
    for p in &mut pad {
        *p ^= 0x36 ^ 0x5c;
    }
    let mut outer = md5::Context::new();
    outer.consume(pad);
    outer.consume(inner.compute().0);
    format!("{:x}", outer.compute())
}

fn display_child(key: &[u8; 32], full: &Path, parent: &str) -> String {
    let mut result = parent.trim_end_matches('/').to_owned();
    result.push('/');
    if full.to_str().is_some_and(|s| PUBLIC.contains(&s)) {
        result.push_str(full.file_name().and_then(OsStr::to_str).unwrap_or(""));
    } else {
        result.push('~');
        result.push_str(&token(key, b"path", full.as_os_str().as_bytes()));
    }
    result
}

fn display_path(key: &[u8; 32], path: &Path) -> String {
    let mut raw = PathBuf::from("/");
    let mut shown = String::from("/");
    for component in path.components() {
        if let Component::Normal(s) = component {
            raw.push(s);
            shown = display_child(key, &raw, &shown);
        }
    }
    shown
}

/// Keep a kernel reference to each directory. Lookups never follow symlinks, including ancestors.
fn open_dir_at(parent: RawFd, name: &OsStr) -> io::Result<File> {
    let name = c_name(name)?;
    // SAFETY: parent is a pinned directory or AT_FDCWD. name is terminated,
    // and the non-creating open flags do not take a mode argument.
    let fd = unsafe {
        libc::openat(
            parent,
            name.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        Err(io::Error::last_os_error())
    } else {
        // SAFETY: openat returned a fresh descriptor which is owned exactly once.
        Ok(unsafe { File::from_raw_fd(fd) })
    }
}

fn open_dir(path: &Path) -> io::Result<File> {
    if !path.is_absolute() {
        return Err(bad());
    }
    let mut f = open_dir_at(libc::AT_FDCWD, OsStr::new("/"))?;
    for c in path.components() {
        match c {
            Component::RootDir => {}
            Component::Normal(name) => f = open_dir_at(f.as_raw_fd(), name)?,
            _ => return Err(bad()),
        }
    }
    Ok(f)
}

#[derive(Copy, Clone)]
struct Info {
    dev: Dev,
    ino: u64,
    size: u64,
    blocks: u64,
    links: u64,
    kind: char,
}

// dev_t, ino_t, nlink_t and block counts differ in width between
// ARMv7 musl and host glibc. Widen only unsigned values, without truncation.
fn wide(value: impl Into<u64>) -> u64 {
    value.into()
}

impl Info {
    fn at(fd: RawFd, name: Option<&OsStr>) -> io::Result<Self> {
        let mut st = MaybeUninit::<libc::stat>::zeroed();
        let rc = if let Some(s) = name {
            let c = c_name(s)?;
            // SAFETY: both the terminated name and zeroed stat buffer live through the call.
            unsafe { libc::fstatat(fd, c.as_ptr(), st.as_mut_ptr(), libc::AT_SYMLINK_NOFOLLOW) }
        } else {
            // SAFETY: st has the target ABI and enough space for all output fields.
            unsafe { libc::fstat(fd, st.as_mut_ptr()) }
        };
        if rc != 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: a successful call populated stat. Any unused integer fields started at zero.
        let s = unsafe { st.assume_init() };
        let kind = match s.st_mode & libc::S_IFMT {
            libc::S_IFDIR => 'd',
            libc::S_IFREG => 'f',
            libc::S_IFLNK => 'l',
            _ => 'o',
        };
        Ok(Self {
            dev: Dev::decode(wide(s.st_dev)),
            ino: wide(s.st_ino),
            size: s.st_size.try_into().map_err(|_| bad())?,
            blocks: s.st_blocks.try_into().map_err(|_| bad())?,
            links: wide(s.st_nlink),
            kind,
        })
    }
}

struct Dir {
    stream: *mut libc::DIR,
    fd: RawFd,
}
impl Dir {
    fn new(file: File) -> io::Result<Self> {
        let fd = file.as_raw_fd();
        // SAFETY: transfer the live directory descriptor only if fdopendir succeeds.
        let stream = unsafe { libc::fdopendir(fd) };
        if stream.is_null() {
            return Err(io::Error::last_os_error());
        }
        let _ = file.into_raw_fd(); // closedir owns the descriptor after successful fdopendir.
        Ok(Self { stream, fd })
    }
    fn next(&mut self) -> io::Result<Option<OsString>> {
        loop {
            // SAFETY: this Dir uniquely owns the stream. Reset this thread's errno to distinguish EOF.
            let entry = unsafe {
                *libc::__errno_location() = 0;
                libc::readdir(self.stream)
            };
            if entry.is_null() {
                let err = io::Error::last_os_error();
                match err.raw_os_error() {
                    Some(0) => return Ok(None),
                    Some(libc::EINTR) => continue,
                    _ => return Err(err),
                }
            }
            // POSIX directory records have variable size. Never borrow an
            // entire libc::dirent or its nominal 256-byte d_name array.
            // SAFETY: readdir keeps the prefix and its terminated name live
            // until the next call on this stream. We copy the bytes first.
            let name = unsafe {
                let base = entry.cast::<u8>();
                let offset = std::mem::offset_of!(libc::dirent, d_name);
                CStr::from_ptr(base.add(offset).cast()).to_bytes()
            };
            if name != b"." && name != b".." {
                return Ok(Some(OsString::from_vec(name.to_vec())));
            }
        }
    }
}
impl Drop for Dir {
    fn drop(&mut self) {
        // SAFETY: Dir owns the stream and fd. No directory entry is borrowed while dropping.
        unsafe {
            libc::closedir(self.stream);
        }
    }
}

fn space(fd: RawFd) -> io::Result<(u64, u64, u64)> {
    let mut v = MaybeUninit::<libc::statvfs>::zeroed();
    // SAFETY: a live descriptor and writable target statvfs are supplied.
    if unsafe { libc::fstatvfs(fd, v.as_mut_ptr()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: fstatvfs succeeded, with any unused integral fields initialized to zero.
    let v = unsafe { v.assume_init() };
    let unit = wide(if v.f_frsize != 0 {
        v.f_frsize
    } else {
        v.f_bsize
    });
    let blocks = wide(v.f_blocks);
    if !unit.is_power_of_two() || v.f_bfree > v.f_blocks || v.f_bavail > v.f_bfree {
        return Err(bad());
    }
    Ok((
        blocks.checked_mul(unit).ok_or_else(bad)?,
        (blocks - wide(v.f_bfree)) * unit,
        wide(v.f_bavail) * unit,
    ))
}

struct Report {
    file: File,
    buffer: Vec<u8>,
    regular: bool,
    errors: usize,
    files: u64,
    volumes: usize,
}
impl Report {
    fn new() -> io::Result<Self> {
        let file = File::from(io::stdout().as_fd().try_clone_to_owned()?);
        let regular = file.metadata()?.is_file();
        Ok(Self {
            file,
            regular,
            buffer: Vec::with_capacity(32768),
            errors: 0,
            files: 0,
            volumes: 0,
        })
    }
    fn flush(&mut self) -> io::Result<()> {
        if self.buffer.is_empty() {
            return Ok(());
        }
        if self.regular && space(self.file.as_raw_fd())?.2 < 65536 + self.buffer.len() as u64 {
            return Err(io::Error::from_raw_os_error(libc::ENOSPC));
        }
        self.file.write_all(&self.buffer)?;
        self.buffer.clear();
        Ok(())
    }
    fn line(&mut self, args: fmt::Arguments<'_>) -> io::Result<()> {
        self.buffer.write_fmt(args)?;
        self.buffer.push(b'\n');
        if self.buffer.len() >= 32768 {
            self.flush()?;
        }
        Ok(())
    }
    fn error(&mut self, dev: Option<Dev>, path: &str, why: &'static str) -> io::Result<()> {
        self.errors += 1;
        self.line(format_args!(
            "E\t{}\t{path}\t{why}",
            dev.map_or_else(|| "-".into(), |d| d.to_string())
        ))
    }
    fn row(&mut self, dev: Dev, path: &str, s: Info) -> io::Result<()> {
        let Some(allocated) = s.blocks.checked_mul(512) else {
            return self.error(Some(dev), path, "block_count");
        };
        self.files += 1;
        self.line(format_args!(
            "F\t{dev}\t{path}\t{}\t{}\t{allocated}\t{}\t{}",
            s.kind, s.size, s.ino, s.links
        ))
    }
}

#[derive(Debug, Copy, Clone, Eq, PartialEq, Hash)]
struct Dev(u32, u32);
impl Dev {
    fn decode(n: u64) -> Self {
        Self(
            ((n >> 8) & 4095) as u32,
            ((n & 255) | ((n >> 12) & 0xfff00)) as u32,
        )
    }
    fn parse(b: &[u8]) -> Option<Self> {
        let (a, b) = std::str::from_utf8(b).ok()?.split_once(':')?;
        let (a, b) = (a.parse().ok()?, b.parse().ok()?);
        (a <= 4095 && b <= 1048575).then_some(Self(a, b))
    }
    fn sys(self) -> PathBuf {
        Path::new("/sys/dev/block").join(self.to_string())
    }
}
impl fmt::Display for Dev {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}:{}", self.0, self.1)
    }
}

#[derive(Clone, Copy, Eq, PartialEq)]
enum Kind {
    Internal,
    External,
    Unknown,
}
struct Mount {
    id: u64,
    parent: u64,
    dev: Dev,
    root: PathBuf,
    path: PathBuf,
    fs: Vec<u8>,
    kind: Kind,
    blocked: bool,
    primary: bool,
    scan: bool,
}

fn unescape(s: &[u8]) -> Option<PathBuf> {
    let mut bytes = Vec::with_capacity(s.len());
    let mut chars = s.iter().copied();
    while let Some(c) = chars.next() {
        if c == b'\\' {
            let (a, b, d) = (chars.next()?, chars.next()?, chars.next()?);
            if !(b'0'..=b'3').contains(&a)
                || !(b'0'..=b'7').contains(&b)
                || !(b'0'..=b'7').contains(&d)
            {
                return None;
            }
            let val = (a - b'0') * 64 + (b - b'0') * 8 + (d - b'0');
            if val == 0 || val == b'/' {
                return None;
            }
            bytes.push(val);
        } else {
            bytes.push(c);
        }
    }
    if bytes.first() != Some(&b'/')
        || bytes.contains(&0)
        || bytes.len() >= 4096
        || (bytes.len() > 1
            && bytes[1..]
                .split(|&c| c == b'/')
                .any(|s| s.is_empty() || s == b"." || s == b".."))
    {
        return None;
    }
    Some(OsString::from_vec(bytes).into())
}

fn mount_table(raw: &[u8]) -> Option<Vec<Mount>> {
    if !raw.ends_with(b"\n") {
        return None;
    }
    let mut mounts = Vec::new();
    let mut ids = HashSet::new();
    for line in raw[..raw.len() - 1].split(|&c| c == b'\n') {
        let mut w = line.split(|&c| c == b' ').filter(|v| !v.is_empty());
        let id = std::str::from_utf8(w.next()?).ok()?.parse().ok()?;
        let parent = std::str::from_utf8(w.next()?).ok()?.parse().ok()?;
        let dev = Dev::parse(w.next()?)?;
        let root = unescape(w.next()?)?;
        let path = unescape(w.next()?)?;
        w.find(|s| *s == b"-")?;
        let fs = w.next()?.to_owned();
        if !ids.insert(id) {
            return None;
        }
        mounts.push(Mount {
            id,
            parent,
            dev,
            root,
            path,
            fs,
            kind: Kind::Unknown,
            blocked: false,
            primary: false,
            scan: false,
        });
    }
    (!mounts.is_empty()).then_some(mounts)
}

fn read_metadata(path: &Path, cap: usize) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    File::open(path)?
        .take((cap + 1) as u64)
        .read_to_end(&mut bytes)?;
    if bytes.len() > cap {
        Err(bad())
    } else {
        Ok(bytes)
    }
}

fn usb_bus(path: &Path) -> bool {
    path.components().any(|c| {
        [b"usb".as_slice(), b"xhci", b"ehci", b"ohci"]
            .iter()
            .any(|p| c.as_os_str().as_bytes().starts_with(p))
    })
}

fn backing(
    dev: Dev,
    mounts: &[Mount],
    visited: &mut HashSet<Dev>,
    devices: &mut HashSet<Dev>,
) -> Kind {
    if dev.0 == 0 {
        return Kind::External;
    }
    if !visited.insert(dev) {
        return Kind::Unknown;
    }
    let result = backing_info(dev, mounts, visited, devices);
    visited.remove(&dev);
    result
}

fn backing_info(
    dev: Dev,
    mounts: &[Mount],
    visited: &mut HashSet<Dev>,
    devices: &mut HashSet<Dev>,
) -> Kind {
    let sys = dev.sys();
    let Ok(link) = fs::read_link(&sys) else {
        return Kind::Unknown;
    };
    if usb_bus(&link)
        || link
            .components()
            .any(|s| s.as_os_str().as_bytes().starts_with(b"firewire"))
    {
        return Kind::External;
    }
    let components: Vec<&[u8]> = link
        .components()
        .map(|s| s.as_os_str().as_bytes())
        .collect();
    if let Some(nodes) = components
        .windows(3)
        .find(|w| w[0] == b"virtual" && w[1] == b"block")
    {
        let name = nodes[2];
        if name.starts_with(b"dm-") || name.starts_with(b"md") {
            let Ok(entries) = fs::read_dir(sys.join("slaves")) else {
                return Kind::Unknown;
            };
            let mut count = 0;
            for entry in entries {
                let Some(dep) = entry
                    .ok()
                    .and_then(|f| read_metadata(&f.path().join("dev"), 64).ok())
                    .and_then(|s| Dev::parse(s.trim_ascii()))
                else {
                    return Kind::Unknown;
                };
                let disposition = backing(dep, mounts, visited, devices);
                if disposition != Kind::Internal {
                    return disposition;
                }
                count += 1;
            }
            return if count > 0 {
                Kind::Internal
            } else {
                Kind::Unknown
            };
        }
        if name.starts_with(b"loop") {
            let Ok(b) = read_metadata(&sys.join("loop/backing_file"), 4096) else {
                return Kind::Unknown;
            };
            let Some(s) = b.strip_suffix(b"\n") else {
                return Kind::Unknown;
            };
            let p = Path::new(OsStr::from_bytes(s));
            let Some(parent) = mounts
                .iter()
                .filter(|m| p.starts_with(&m.path))
                .max_by_key(|m| m.path.as_os_str().len())
            else {
                return Kind::Unknown;
            };
            return backing(parent.dev, mounts, visited, devices);
        }
        return if name.starts_with(b"ram") || name.starts_with(b"zram") {
            Kind::External
        } else {
            Kind::Unknown
        };
    }
    for suffix in ["removable", "../removable"] {
        match read_metadata(&sys.join(suffix), 8).as_deref() {
            Ok(b"0\n") => {
                devices.insert(dev);
                return Kind::Internal;
            }
            Ok(b"1\n") => return Kind::External,
            _ => {}
        }
    }
    Kind::Unknown
}

fn top_view(i: usize, mounts: &[Mount], ids: &HashMap<u64, usize>) -> bool {
    let Some(m) = mounts.get(i) else { return false };
    let Ok(file) = open_dir(&m.path) else {
        return false;
    };
    let fd = file.as_raw_fd();
    if !Info::at(fd, None).is_ok_and(|s| s.dev == m.dev) {
        return false;
    }
    if let Ok(content) = fs::read_to_string(format!("/proc/self/fdinfo/{fd}")) {
        if let Some(id) = content.lines().find_map(|l| l.strip_prefix("mnt_id:")) {
            return id.trim().parse::<u64>() == Ok(m.id);
        }
    }
    // Linux 3.10 may not expose mnt_id in fdinfo. A mount stacked directly above another
    // inherits it in the parent-ID tree. Sibling views with different roots remain ambiguous.
    let mut ancestors = HashSet::new();
    let mut parent = m.parent;
    while ancestors.insert(parent) {
        let Some(&index) = ids.get(&parent) else {
            break;
        };
        let Some(ancestor) = mounts.get(index) else { return false };
        parent = ancestor.parent;
    }
    mounts.iter().all(|other| {
        other.path != m.path
            || other.dev != m.dev
            || other.root == m.root
            || ancestors.contains(&other.id)
    })
}

fn rank(m: &Mount) -> (bool, usize, &Path) {
    (
        m.path.starts_with("/mnt") || m.path.starts_with("/storage"),
        m.path.as_os_str().len(),
        &m.path,
    )
}

fn choose(mounts: &mut [Mount]) -> HashSet<Dev> {
    let mut mounted = HashSet::new();
    let ids: HashMap<_, _> = mounts.iter().enumerate().map(|(i, m)| (m.id, i)).collect();
    for i in 0..mounts.len() {
        let m = &mounts[i];
        let mut physical = HashSet::new();
        let mut kind = backing(m.dev, mounts, &mut HashSet::new(), &mut physical);
        if m.dev.0 == 0
            && matches!(
                m.fs.as_slice(),
                b"ubifs"
                    | b"jffs2"
                    | b"yaffs2"
                    | b"btrfs"
                    | b"squashfs"
                    | b"ext4"
                    | b"f2fs"
                    | b"vfat"
            )
        {
            kind = Kind::Unknown;
        }
        let stacked = mounts
            .iter()
            .any(|n| n.path == m.path && (m.root != n.root || m.dev != n.dev));
        let blocked = kind == Kind::Internal && stacked && !top_view(i, mounts, &ids);
        if kind == Kind::Internal {
            mounted.extend(physical);
        }
        mounts[i].kind = kind;
        mounts[i].blocked = blocked;
    }
    for i in 0..mounts.len() {
        let m = &mounts[i];
        if m.kind != Kind::Internal {
            continue;
        }
        let same = mounts
            .iter()
            .enumerate()
            .filter(|(_, n)| n.kind == Kind::Internal && n.dev == m.dev);
        let primary = same
            .clone()
            .min_by_key(|(j, n)| (n.blocked, n.root != Path::new("/"), rank(n), *j))
            .is_some_and(|(j, _)| i == j);
        let scan = !m.blocked
            && !same.into_iter().any(|(j, n)| {
                i != j
                    && !n.blocked
                    && m.root.starts_with(&n.root)
                    && (m.root != n.root || (rank(n), j) < (rank(m), i))
            });
        mounts[i].primary = primary;
        mounts[i].scan = scan;
    }
    mounted
}

fn partitions(mounts: &[Mount], mounted: &HashSet<Dev>, report: &mut Report) -> io::Result<()> {
    let Ok(bytes) = read_metadata(Path::new("/proc/partitions"), 8 << 20) else {
        return report.error(None, "-", "partitions_read");
    };
    if bytes.is_empty() || !bytes.ends_with(b"\n") {
        return report.error(None, "-", "partitions_format");
    }
    for line in bytes.split(|&b| b == b'\n') {
        let mut fields = line
            .split(u8::is_ascii_whitespace)
            .filter(|s| !s.is_empty());
        let Some(major) = fields.next() else { continue };
        if major == b"major" {
            continue;
        }
        let dev = fields
            .next()
            .and_then(|minor| Dev::parse(&[major, b":", minor].concat()));
        let Some(dev) = dev else {
            report.error(None, "-", "partitions_format")?;
            continue;
        };
        if read_metadata(&dev.sys().join("partition"), 64).is_err() {
            continue;
        }
        match backing(dev, mounts, &mut HashSet::new(), &mut HashSet::new()) {
            Kind::External => continue,
            Kind::Unknown => {
                report.error(Some(dev), "-", "unknown_partition")?;
                continue;
            }
            Kind::Internal => {}
        }
        let size = read_metadata(&dev.sys().join("size"), 64)
            .ok()
            .and_then(|s| {
                std::str::from_utf8(s.trim_ascii())
                    .ok()?
                    .parse::<u64>()
                    .ok()
            })
            .and_then(|s| s.checked_mul(512));
        let Some(size) = size else {
            report.error(Some(dev), "-", "partition_size")?;
            continue;
        };
        report.line(format_args!(
            "P\t{dev}\t{size}\t{}",
            if mounted.contains(&dev) {
                "mounted"
            } else {
                "unmounted"
            }
        ))?;
    }
    Ok(())
}

fn open_volume(m: &Mount) -> io::Result<File> {
    let fd = open_dir(&m.path)?;
    if Info::at(fd.as_raw_fd(), None)?.dev != m.dev {
        return Err(bad());
    }
    Ok(fd)
}

fn volumes(mounts: &[Mount], key: &[u8; 32], out: &mut Report) -> io::Result<HashSet<Dev>> {
    let mut usable = HashSet::new();
    for m in mounts {
        if m.kind == Kind::External {
            continue;
        }
        let display = display_path(key, &m.path);
        if m.kind == Kind::Unknown {
            out.error(Some(m.dev), &display, "unknown_backing")?;
            continue;
        }
        if m.blocked
            && !mounts
                .iter()
                .any(|a| a.scan && a.dev == m.dev && m.root.starts_with(&a.root))
        {
            out.error(Some(m.dev), &display, "stacked_mount")?;
        }
        if !m.primary {
            continue;
        }
        match open_volume(m).and_then(|f| space(f.as_raw_fd())) {
            Ok((total, used, available)) => {
                usable.insert(m.dev);
                out.volumes += 1;
                out.line(format_args!(
                    "V\t{}\t{display}\t{total}\t{used}\t{available}",
                    m.dev
                ))?;
                if m.root != Path::new("/") {
                    out.error(Some(m.dev), &display, "subtree_only")?;
                }
            }
            Err(_) => out.error(Some(m.dev), &display, "volume_stat")?,
        }
    }
    for m in mounts
        .iter()
        .filter(|m| m.kind == Kind::Internal && !m.primary && !m.blocked)
    {
        out.line(format_args!("A\t{}\t{}", m.dev, display_path(key, &m.path)))?;
    }
    out.flush()?;
    Ok(usable)
}

fn translate(path: &Path, from: &Path, to: &Path) -> Option<PathBuf> {
    let relative = path.strip_prefix(from).ok()?;
    Some(if relative.as_os_str().is_empty() {
        to.to_path_buf()
    } else {
        to.join(relative)
    })
}

/// Find the original directory entry through a proven alternate view of the same backing filesystem.
/// Never follow a path crossing a different overmount while looking for the lower object.
fn lower_parent(
    mounts: &[Mount],
    volume: &Mount,
    backing: &Path,
    active: &Path,
) -> Option<(File, OsString, usize)> {
    for (i, a) in mounts.iter().enumerate() {
        if a.kind != Kind::Internal || a.blocked || a.dev != volume.dev {
            continue;
        }
        let Some(alt) = translate(backing, &a.root, &a.path) else {
            continue;
        };
        if alt == active || alt == Path::new("/") {
            continue;
        }
        let covered = mounts.iter().enumerate().any(|(j, b)| {
            i != j
                && b.path.starts_with(&a.path)
                && alt.starts_with(&b.path)
                && !(a.path == b.path && a.root == b.root && a.dev == b.dev)
        });
        if covered {
            continue;
        }
        let Some(leaf) = alt.file_name() else {
            continue;
        };
        let Some(parent) = alt.parent().and_then(|p| open_dir(p).ok()) else {
            continue;
        };
        if Info::at(parent.as_raw_fd(), Some(leaf)).is_ok_and(|s| s.dev == volume.dev) {
            return Some((parent, leaf.to_owned(), i));
        }
    }
    None
}

struct Frame {
    dir: Dir,
    ino: u64,
    view: usize,
    parent_display_len: usize,
}

fn walk(mounts: &[Mount], index: usize, key: &[u8; 32], out: &mut Report) -> io::Result<()> {
    let volume = mounts.get(index).ok_or_else(bad)?;
    let mut raw = volume.path.clone();
    let mut display = display_path(key, &raw);
    let open = open_volume(volume)
        .and_then(|file| Ok((Info::at(file.as_raw_fd(), None)?, Dir::new(file)?)));
    let Ok((first, dir)) = open else {
        return out.error(Some(volume.dev), &display, "open_root");
    };
    out.row(volume.dev, &display, first)?;
    let mut stack = vec![Frame {
        dir,
        ino: first.ino,
        view: index,
        parent_display_len: 0,
    }];
    while let Some(top) = stack.last_mut() {
        let name = match top.dir.next() {
            Ok(Some(name)) => name,
            entry => {
                if entry.is_err() {
                    out.error(Some(volume.dev), &display, "readdir")?;
                }
                let len = top.parent_display_len;
                stack.pop();
                raw.pop();
                display.truncate(len);
                continue;
            }
        };
        let child_path = raw.join(&name);
        if child_path.as_os_str().len() >= 4096 {
            out.error(Some(volume.dev), &display, "path_length")?;
            continue;
        }
        let shown = display_child(key, &child_path, &display);
        let Some(backing) = translate(&child_path, &volume.path, &volume.root) else {
            out.error(Some(volume.dev), &shown, "view_path")?;
            continue;
        };
        let view = mounts.get(top.view).ok_or_else(bad)?;
        let Some(active) = translate(&backing, &view.root, &view.path) else {
            out.error(Some(volume.dev), &shown, "view_path")?;
            continue;
        };
        let covered = mounts
            .iter()
            .any(|m| m.path == active && (m.dev != volume.dev || m.root != backing));
        let lower = if covered {
            let Some(found) = lower_parent(mounts, volume, &backing, &active) else {
                out.error(Some(volume.dev), &shown, "covered_mount")?;
                continue;
            };
            Some(found)
        } else {
            None
        };
        let (parent, leaf, view_index) = match &lower {
            Some((fd, leaf, i)) => (fd.as_raw_fd(), leaf.as_os_str(), *i),
            None => (top.dir.fd, name.as_os_str(), top.view),
        };
        let Ok(s) = Info::at(parent, Some(leaf)) else {
            out.error(Some(volume.dev), &shown, "stat")?;
            continue;
        };
        if s.dev != volume.dev {
            out.error(Some(volume.dev), &shown, "mount_changed")?;
            continue;
        }
        out.row(volume.dev, &shown, s)?;
        if s.kind != 'd' {
            continue;
        }
        let open = open_dir_at(parent, leaf).and_then(|file| {
            let check = Info::at(file.as_raw_fd(), None)?;
            if s.dev != check.dev || s.ino != check.ino {
                return Err(bad());
            }
            Dir::new(file)
        });
        let Ok(dir) = open else {
            out.error(Some(volume.dev), &shown, "open_child")?;
            continue;
        };
        if stack.iter().any(|f| f.ino == s.ino) {
            out.error(Some(volume.dev), &shown, "dir_cycle")?;
            continue;
        }
        stack.push(Frame {
            dir,
            ino: s.ino,
            view: view_index,
            parent_display_len: display.len(),
        });
        raw = child_path;
        display = shown;
    }
    Ok(())
}

fn inventory() -> io::Result<i32> {
    let key = read_key()?;
    let mut out = Report::new()?;
    let data = read_metadata(Path::new(MOUNTS), 8 << 20)?;
    let id = token(&key, b"key-id", b"storage-tree-v1");
    let Some(mut mounts) = mount_table(&data) else {
        if !out.regular {
            out.line(format_args!("H\t1\t{id}"))?;
            out.error(None, "-", "mountinfo_format")?;
            out.flush()?;
        }
        return Ok(4);
    };
    if out.regular {
        let dev = Dev::decode(out.file.metadata()?.dev());
        if dev.0 == 0
            || !mounts.iter().any(|m| m.dev == dev)
            || !fs::read_link(dev.sys()).is_ok_and(|p| usb_bus(&p))
        {
            return Ok(4);
        }
    }
    out.line(format_args!("H\t1\t{id}"))?;
    let physical = choose(&mut mounts);
    partitions(&mounts, &physical, &mut out)?;
    let usable = volumes(&mounts, &key, &mut out)?;
    if usable.is_empty() {
        out.error(None, "-", "no_volume")?;
        out.flush()?;
        return Ok(4);
    }
    for (i, m) in mounts.iter().enumerate() {
        if m.scan && usable.contains(&m.dev) {
            walk(&mounts, i, &key, &mut out)?;
        }
    }
    match read_metadata(Path::new(MOUNTS), 8 << 20) {
        Ok(end) if end == data => {}
        Ok(_) => out.error(None, "-", "mountinfo_changed")?,
        Err(_) => out.error(None, "-", "mountinfo_recheck")?,
    }
    let (files, errors, volumes) = (out.files, out.errors, out.volumes);
    let state = if errors == 0 { "complete" } else { "partial" };
    out.line(format_args!("Z\t{state}\t{volumes}\t{files}\t{errors}"))?;
    out.flush()?;
    if out.regular {
        out.file.sync_all()?;
    }
    Ok(if errors == 0 { 0 } else { 3 })
}

pub fn run() -> i32 {
    inventory().unwrap_or(4)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn variable_length_names_and_pinned_directory_handles() {
        let tmp = std::env::temp_dir().join(format!("dp-records-{}", std::process::id()));
        fs::create_dir(&tmp).unwrap();
        let names: HashSet<_> = [vec![b'x'], vec![0xff, b'!'], vec![b'z'; 255]]
            .into_iter().map(OsString::from_vec).collect();
        for name in &names {
            File::create_new(tmp.join(name)).unwrap();
        }
        let mut dir = Dir::new(File::open(&tmp).unwrap()).unwrap();
        let mut found = HashSet::new();
        while let Some(name) = dir.next().unwrap() {
            assert_eq!(Info::at(dir.fd, Some(&name)).unwrap().kind, 'f');
            assert!(found.insert(name));
        }
        assert_eq!(found, names);
        assert_eq!(dir.next().unwrap(), None);
        drop(dir);
        for name in names { fs::remove_file(tmp.join(name)).unwrap(); }
        fs::remove_dir(tmp).unwrap();
    }
}
