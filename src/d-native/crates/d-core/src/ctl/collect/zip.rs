// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::{collections::BTreeSet, ffi::CString};

const BLOCK: usize = 1024 * 1024;
const MAX_SIZE: u64 = u32::MAX as u64 - 1;

fn member_name(path: &Path) -> io::Result<&str> {
    let name = path.to_str().ok_or_else(bad)?;
    let valid = match name.split('/').next().unwrap_or("") {
        "incidents" => incidents::safe_label(path),
        "seg" | "spool" | "nemesis" => name.contains('/'),
        "sysinfo.txt" | "REPORT.txt" | "collect-trace.txt" | "storage-tree.tsv"
        | "audio-timeline.txt" => !name.contains('/'),
        _ => false,
    };
    if !valid || name.len() > u16::MAX as usize || name.split('/').any(|part| {
        part.is_empty() || part.starts_with('.') || part.ends_with('.')
            || !part.bytes().all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
    }) {
        return Err(bad());
    }
    Ok(name)
}

struct Layout {
    offsets: Vec<u32>,
    central: u32,
    size: u32,
    total: u64,
}
impl Layout {
    fn new(members: &[Member]) -> io::Result<Self> {
        if members.len() >= u16::MAX as usize { return Err(bad()); }
        let mut names = BTreeSet::new();
        let mut offsets = Vec::with_capacity(members.len());
        let (mut total, mut size) = (0u64, 0u64);
        for m in members {
            let name = member_name(&m.relative)?;
            if !names.insert(name.to_ascii_lowercase()) || m.len > MAX_SIZE || total > MAX_SIZE {
                return Err(bad());
            }
            offsets.push(total as u32);
            total += 30 + name.len() as u64 + m.len;
            size += 46 + name.len() as u64;
        }
        let central = total;
        total += size + 22;
        if total > MAX_SIZE { return Err(bad()); }
        Ok(Self { offsets, central: central as u32, size: size as u32, total })
    }
}

fn put16(buf: &mut [u8], i: usize, n: u16) {
    buf[i..i + 2].copy_from_slice(&n.to_le_bytes());
}
fn put32(buf: &mut [u8], i: usize, n: u32) {
    buf[i..i + 4].copy_from_slice(&n.to_le_bytes());
}
fn entry(buf: &mut [u8], i: usize, m: &Member, name: &str) {
    put16(buf, i, 20);
    put16(buf, i + 8, 0x0021); // DOS date 1980-01-01.
    put32(buf, i + 10, m.crc);
    put32(buf, i + 14, m.len as u32);
    put32(buf, i + 18, m.len as u32);
    put16(buf, i + 22, name.len() as u16);
}
fn emit(members: &[Member], layout: &Layout, stage: &mut impl Read, incidents: &[incidents::Slot], out: &mut impl Write) -> io::Result<()> {
    let mut buf = vec![0; BLOCK];
    for m in members {
        interrupted()?;
        let name = member_name(&m.relative)?;
        let mut header = [0; 30];
        put32(&mut header, 0, 0x0403_4b50);
        entry(&mut header, 4, m, name);
        out.write_all(&header)?;
        out.write_all(name.as_bytes())?;
        if let Some(range) = &m.incident {
            range.write_to(incidents, m, &mut buf, out)?;
            continue;
        }
        let mut left = m.len;
        let mut crc = u32::MAX;
        while left != 0 {
            interrupted()?;
            let take = left.min(buf.len() as u64) as usize;
            stage.read_exact(&mut buf[..take])?;
            crc = update_crc(crc, &buf[..take]);
            out.write_all(&buf[..take])?;
            left -= take as u64;
        }
        if !crc != m.crc { return Err(bad()); }
    }
    for (m, &off) in members.iter().zip(&layout.offsets) {
        interrupted()?;
        let name = member_name(&m.relative)?;
        let mut header = [0; 46];
        put32(&mut header, 0, 0x0201_4b50);
        put16(&mut header, 4, 20);
        entry(&mut header, 6, m, name);
        put32(&mut header, 42, off);
        out.write_all(&header)?;
        out.write_all(name.as_bytes())?;
    }
    let mut end = [0; 22];
    put32(&mut end, 0, 0x0605_4b50);
    put16(&mut end, 8, members.len() as u16);
    put16(&mut end, 10, members.len() as u16);
    put32(&mut end, 12, layout.size);
    put32(&mut end, 16, layout.central);
    out.write_all(&end)
}

fn exists(p: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(p) {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}
pub(super) fn same_inode(a: &fs::Metadata, b: &fs::Metadata) -> bool {
    (a.dev(), a.ino()) == (b.dev(), b.ino())
}

pub(super) fn mount_identity(name: &str) -> Option<(u64, String)> {
    let table = fs::read_to_string(path("/proc/self/mountinfo")).ok()?;
    let mut rows = table.lines().filter_map(|row| {
        let mut fields = row.split_ascii_whitespace();
        let id = fields.next()?.parse::<u64>().ok()?;
        let device = fields.nth(1)?;
        (fields.nth(1)? == name).then_some((id, device))
    });
    let (id, device) = rows.next()?;
    rows.next().is_none().then(|| (id, device.to_owned()))
}

#[cfg(test)]
type TestHardLink = fn(&Path, &Path) -> io::Result<()>;

pub(super) struct Usb {
    pub name: String,
    handle: File,
    root_path: PathBuf,
    mount: Option<(u64, String)>,
    block: bool,
    #[cfg(test)]
    test_mount: bool,
    #[cfg(test)]
    test_hard_link: Option<TestHardLink>,
}
impl Usb {
    pub(super) fn new(name: String) -> io::Result<Self> {
        Self::open(name.clone(), path(&name), block_view(&name), false)
    }
    fn open(name: String, root_path: PathBuf, block: bool, _test_mount: bool) -> io::Result<Self> {
        let mount = mount_identity(&name);
        let handle = fs::OpenOptions::new().read(true).custom_flags(NOFOLLOW | 0x800).open(&root_path)?;
        let usb = Self {
            name, handle, root_path, block, mount,
            #[cfg(test)]
            test_mount: _test_mount,
            #[cfg(test)]
            test_hard_link: None,
        };
        usb.check()?;
        Ok(usb)
    }
    pub(super) fn root(&self) -> PathBuf {
        format!("/proc/self/fd/{}", self.handle.as_raw_fd()).into()
    }
    pub(super) fn check(&self) -> io::Result<()> {
        interrupted()?;
        let active = mounted(&self.name);
        #[cfg(test)]
        let active = active || self.test_mount;
        if !active || !safe_dir(&self.root_path)
            || self.mount != mount_identity(&self.name)
            || !same_inode(&fs::symlink_metadata(&self.root_path)?, &self.handle.metadata()?)
        {
            return Err(bad());
        }
        Ok(())
    }
    fn create(&self, started: Instant, trace: &mut String) -> io::Result<Partial<'_>> {
        self.check()?;
        let root = self.root();
        let mut reserved = BTreeSet::new();
        for item in fs::read_dir(&root)? {
            let name = item?.file_name().to_ascii_lowercase();
            let Some(name) = name.to_str() else { continue; };
            let rest = name.strip_prefix('.').unwrap_or(name).strip_prefix("danpung-log-");
            if let Some(n) = rest.and_then(|s| s.split(['.', '-']).next()?.parse::<u32>().ok()) {
                reserved.insert(n);
            }
        }
        let mut collisions = 0;
        for n in 1..=999999 {
            if reserved.contains(&n) { continue; }
            self.check()?;
            let base = format!("DANPUNG-LOG-{n}");
            let name = format!("{base}.zip");
            let tmp = format!(".{base}.partial");
            if exists(&root.join(&name))? || exists(&root.join(&base))? { continue; }
            let start = Instant::now();
            let file = match fs::OpenOptions::new().write(true).create_new(true).custom_flags(NOFOLLOW).open(root.join(&tmp)) {
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
                    collisions += 1;
                    continue;
                }
                r => r?,
            };
            let p = Partial { usb: self, tmp, name, base, file, renamed: false, published: false };
            p.check(&p.tmp)?;
            phase(trace, "first-create", started, start);
            trace.push_str(&format!("USB_CREATE success=1 create_collisions={collisions} reserved={}\n", reserved.len()));
            return Ok(p);
        }
        Err(bad())
    }
    pub(super) fn publish(&self, exp: &mut Export, started: Instant, trace: &mut String) -> io::Result<Published> {
        let layout = Layout::new(&exp.files)?;
        exp.check_sources()?;
        let mut partial = self.create(started, trace)?;
        let start = Instant::now();
        exp.stage.rewind()?;
        let mut out = BufWriter::with_capacity(BLOCK, Digest::new(&partial.file));
        let emitted = emit(&exp.files, &layout, &mut exp.stage, &exp.incidents, &mut out).and_then(|()| out.flush());
        let (digest, _) = out.into_parts();
        emitted?;
        let (_, bytes, sha) = digest.finish();
        if bytes != layout.total { return Err(bad()); }
        phase(trace, "write", started, start);
        let start = Instant::now();
        partial.file.sync_all()?;
        phase(trace, "fsync", started, start);
        let start = Instant::now();
        if !drop_cache(&partial.file) { return Err(io::Error::other("USB cache eviction failed")); }
        phase(trace, "fadvise", started, start);
        let start = Instant::now();
        let (verified, read) = partial.verify(bytes, sha)?;
        phase(trace, "readback", started, start);
        exp.check_sources()?;
        let start = Instant::now();
        if stamp_for(&partial.check(&partial.tmp)?) != verified { return Err(bad()); }
        partial.rename(trace)?;
        phase(trace, "rename", started, start);
        let start = Instant::now();
        let named = stamp_for(&partial.check(&partial.name)?);
        if (named.0, named.1, named.2, named.3, named.4)
            != (verified.0, verified.1, verified.2, verified.3, verified.4)
        {
            return Err(bad());
        }
        parent_barrier(&self.handle)?;
        if stamp_for(&partial.check(&partial.name)?) != named { return Err(bad()); }
        phase(trace, "parent-barrier", started, start);
        let result = Published { name: partial.name.clone(), bytes, sha, cold: self.block, read };
        partial.published = true;
        Ok(result)
    }
    pub(super) fn confirmed(&self, published: &Published) -> io::Result<()> {
        self.check()?;
        let opened = published.read.metadata()?;
        let named = fs::symlink_metadata(self.root().join(&published.name))?;
        if !named.is_file() || !same_inode(&named, &opened)
            || named.len() != published.bytes || opened.len() != published.bytes
        {
            return Err(bad());
        }
        Ok(())
    }
}

pub(super) fn parent_barrier(dir: &File) -> io::Result<()> {
    match dir.sync_all() {
        Err(e) if matches!(e.raw_os_error(), Some(22 | 38 | 95)) => sync_fs(dir),
        other => other,
    }
}
pub(super) struct Published {
    pub name: String,
    pub bytes: u64,
    pub sha: [u8; 32],
    pub cold: bool,
    // Retain the verified inode while the local commit receipt is written.
    read: File,
}
struct Partial<'a> {
    usb: &'a Usb,
    tmp: String,
    name: String,
    base: String,
    file: File,
    renamed: bool,
    published: bool,
}
impl Partial<'_> {
    fn check(&self, name: &str) -> io::Result<fs::Metadata> {
        self.usb.check()?;
        let named = fs::symlink_metadata(self.usb.root().join(name))?;
        if !named.is_file() || !same_inode(&named, &self.file.metadata()?) { return Err(bad()); }
        Ok(named)
    }
    fn verify(&self, bytes: u64, sha: [u8; 32]) -> io::Result<(Stamp, File)> {
        let pre = self.check(&self.tmp)?;
        let read = fs::OpenOptions::new().read(true).custom_flags(NOFOLLOW | 0x800)
            .open(self.usb.root().join(&self.tmp))?;
        if !same_inode(&read.metadata()?, &pre) || pre.len() != bytes
            || digest_read(&read, BLOCK)? != (bytes, sha)
            || stamp_for(&pre) != stamp_for(&self.check(&self.tmp)?)
        {
            return Err(bad());
        }
        Ok((stamp_for(&pre), read))
    }
    fn check_destination(&self, root: &Path) -> io::Result<()> {
        if exists(&root.join(&self.base))? || exists(&root.join(&self.name))? {
            return Err(io::ErrorKind::AlreadyExists.into());
        }
        Ok(())
    }
    fn noreplace(&self, fd: i32, from: &CString, to: &CString) -> io::Result<()> {
        #[cfg(test)]
        if self.usb.test_hard_link.is_some() {
            return Err(io::Error::from_raw_os_error(22));
        }
        rename_noreplace(fd, from, to)
    }
    fn link(&self, from: &Path, to: &Path) -> io::Result<()> {
        #[cfg(test)]
        if let Some(hook) = self.usb.test_hard_link {
            return hook(from, to);
        }
        fs::hard_link(from, to)
    }
    fn rename(&mut self, trace: &mut String) -> io::Result<()> {
        self.check(&self.tmp)?;
        let root = self.usb.root();
        self.check_destination(&root)?;
        let fd = self.usb.handle.as_raw_fd();
        let from = CString::new(self.tmp.as_str()).map_err(|_| bad())?;
        let to = CString::new(self.name.as_str()).map_err(|_| bad())?;
        let from_path = root.join(&self.tmp);
        let to_path = root.join(&self.name);
        let noreplace_errno = match self.noreplace(fd, &from, &to) {
            Ok(()) => {
                self.renamed = true;
                trace.push_str("USB_PUBLISH mode=noreplace errno=0\n");
                return Ok(());
            }
            Err(e) => match e.raw_os_error() {
                Some(errno @ (22 | 38 | 95)) => errno,
                _ => return Err(e),
            },
        };
        let link_errno = match self.link(&from_path, &to_path) {
            Ok(()) => {
                self.renamed = true;
                trace.push_str(&format!("USB_PUBLISH mode=link errno={noreplace_errno}\n"));
                return fs::remove_file(from_path);
            }
            Err(e) => match e.raw_os_error() {
                Some(errno @ (1 | 18 | 22 | 31 | 38 | 95)) => errno,
                _ => return Err(e),
            },
        };

        unsafe extern "C" {
            fn renameat(
                oldfd: i32,
                old: *const std::ffi::c_char,
                newfd: i32,
                new: *const std::ffi::c_char,
            ) -> i32;
        }
        // FAT implementations without no-replace or hard links rely on the
        // collector's lifecycle lock and both names being free at this check.
        self.check(&self.tmp)?;
        self.check_destination(&root)?;
        // SAFETY: both C strings and the pinned USB directory live through renameat.
        let result = if unsafe { renameat(fd, from.as_ptr(), fd, to.as_ptr()) } == 0 {
            self.renamed = true;
            Ok(())
        } else {
            Err(io::Error::last_os_error())
        };
        trace.push_str(&format!(
            "USB_PUBLISH mode=checked_rename errno={link_errno} rename_noreplace_errno={noreplace_errno}\n"
        ));
        result
    }
}
impl Drop for Partial<'_> {
    fn drop(&mut self) {
        if self.published { return; }
        let root = self.usb.root();
        if let Ok(file) = self.file.metadata() {
            for name in std::iter::once(&self.tmp).chain(self.renamed.then_some(&self.name)) {
                let p = root.join(name);
                if fs::symlink_metadata(&p).is_ok_and(|named| same_inode(&file, &named)) {
                    let _ = fs::remove_file(p);
                }
            }
        }
    }
}
fn rename_noreplace(fd: i32, from: &CString, to: &CString) -> io::Result<()> {
    use std::os::raw::c_long;
    #[cfg(target_arch = "arm")]
    const NR: c_long = 382;
    #[cfg(target_arch = "x86_64")]
    const NR: c_long = 316;
    #[cfg(target_arch = "x86")]
    const NR: c_long = 353;
    #[cfg(any(target_arch = "aarch64", target_arch = "riscv64"))]
    const NR: c_long = 276;
    unsafe extern "C" { fn syscall(number: c_long, ...) -> c_long; }
    loop {
        // SAFETY: Linux renameat2 number selected above. Both terminated names and
        // our directory fd are live, with the single RENAME_NOREPLACE flag.
        if unsafe { syscall(NR, fd, from.as_ptr(), fd, to.as_ptr(), 1u32) } == 0 { return Ok(()); }
        let e = io::Error::last_os_error();
        if e.kind() != io::ErrorKind::Interrupted { return Err(e); }
        interrupted()?;
    }
}


#[cfg(test)]
mod tests {
    use super::*;

    struct Temp(PathBuf);
    impl Temp {
        fn new(tag: &str) -> Self {
            let p = std::env::temp_dir().join(format!("dcore-zip-{}-{tag}", std::process::id()));
            fs::create_dir(&p).unwrap();
            Self(p)
        }
        fn usb(&self, block: bool) -> Usb {
            Usb::open("test-usb".into(), self.0.clone(), block, true).unwrap()
        }
    }
    impl Drop for Temp {
        fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
    }

    struct Short(Vec<u8>, bool);
    impl Write for Short {
        fn write(&mut self, mut data: &[u8]) -> io::Result<usize> {
            self.1 = !self.1;
            if self.1 { return Err(io::ErrorKind::Interrupted.into()); }
            data = &data[..data.len().min(3)];
            self.0.extend_from_slice(data);
            Ok(data.len())
        }
        fn flush(&mut self) -> io::Result<()> { Ok(()) }
    }

    #[test]
    fn stored_zip_emits_known_crc_and_eocd_even_with_short_writes() {
        let mut exp = Export::new().unwrap();
        exp.generated("seg/s000001/events.txt", b"123456789").unwrap();
        exp.generated("sysinfo.txt", b"").unwrap();
        exp.stage.rewind().unwrap();
        let layout = Layout::new(&exp.files).unwrap();
        let mut out = Short(Vec::new(), false);
        emit(&exp.files, &layout, &mut exp.stage, &exp.incidents, &mut out).unwrap();
        let bytes = &out.0;
        assert_eq!(bytes.len() as u64, layout.total);
        assert_eq!(&bytes[..4], b"PK\x03\x04");
        assert_eq!(&bytes[6..10], &[0, 0, 0, 0]); // no flags, STORED
        assert_eq!(&bytes[14..18], &0xcbf4_3926u32.to_le_bytes());
        assert_eq!(&bytes[18..26], &[9, 0, 0, 0, 9, 0, 0, 0]);
        let name = exp.files[0].relative.as_os_str().len();
        assert_eq!(&bytes[30 + name..39 + name], b"123456789");
        let central = layout.central as usize;
        assert_eq!(&bytes[central..central + 4], b"PK\x01\x02");
        assert_eq!(&bytes[central + 16..central + 20], &0xcbf4_3926u32.to_le_bytes());
        let eocd = &bytes[bytes.len() - 22..];
        assert_eq!(&eocd[..4], b"PK\x05\x06");
        assert_eq!(&eocd[8..12], &[2, 0, 2, 0]);
        assert_eq!(&eocd[16..20], &layout.central.to_le_bytes());
    }

    #[test]
    fn limits_and_case_collision_are_rejected_before_create() {
        let root = Temp::new("limits");
        let usb = root.usb(false);
        let mut exp = Export::new().unwrap();
        exp.generated("spool/c000001/AA.log", b"one").unwrap();
        exp.generated("spool/c000001/aa.log", b"two").unwrap();
        assert!(usb.publish(&mut exp, Instant::now(), &mut String::new()).is_err());
        exp.files.pop();
        exp.files[0].len = MAX_SIZE;
        assert!(usb.publish(&mut exp, Instant::now(), &mut String::new()).is_err());
        assert!(entries(&root.0).is_empty());
        assert_eq!(member_name(Path::new("storage-tree.tsv")).unwrap(), "storage-tree.tsv");
        assert!(member_name(Path::new("incidents/i00000000000000000001/events.txt")).is_ok());
        assert!(member_name(Path::new("audio-timeline.txt")).is_ok());
        for path in ["audio-timeline.txt/other", "audio-timeline.txt.bak", "incidents/private", "incidents/i1/events.txt",
                     "incidents/i00000000000000000001/raw.bin", "seg/../REPORT.txt", "seg//event", "/seg/event", "seg/a\\b", "before/a", "sysinfo.txt/a", "storage-tree.tsv/a"] {
            assert!(member_name(Path::new(path)).is_err(), "{path}");
        }
    }

    #[test]
    fn failed_cold_hash_and_concurrent_final_name_preserve_source_and_existing_files() {
        let root = Temp::new("corrupt");
        let usb = root.usb(true);
        let source = root.0.join("source");
        fs::write(&source, b"ordinary ready\n").unwrap();
        let mut exp = Export::new().unwrap();
        exp.copy(source.clone(), "seg/s000001/events.txt".into(), Format::Detail);
        let mut trace = String::new();
        let p = usb.create(Instant::now(), &mut trace).unwrap();
        let mut writer = &p.file;
        writer.write_all(b"test zip bytes").unwrap();
        writer.sync_all().unwrap();
        let bytes = b"test zip bytes";
        assert!(p.verify(bytes.len() as u64, d_common::sha256(bytes)).is_ok());
        fs::write(root.0.join(&p.tmp), b"test zIp bytes").unwrap();
        assert!(p.verify(bytes.len() as u64, d_common::sha256(bytes)).is_err());
        drop(p);
        assert!(!root.0.join("DANPUNG-LOG-1.zip").exists());
        let mut p = usb.create(Instant::now(), &mut trace).unwrap();
        let final_path = root.0.join(&p.name);
        fs::write(&final_path, b"external writer").unwrap();
        assert_eq!(p.rename(&mut trace).unwrap_err().kind(), io::ErrorKind::AlreadyExists);
        drop(p);
        assert_eq!(fs::read(final_path).unwrap(), b"external writer");
        assert_eq!(fs::read(source).unwrap(), b"ordinary ready\n");
    }

    #[test]
    fn fat_without_noreplace_or_links_publishes_and_confirms_with_open_readback_fd() {
        let root = Temp::new("fat-fallback");
        let mut usb = root.usb(true);
        usb.test_hard_link = Some(|_, _| Err(io::Error::from_raw_os_error(1)));
        let mut exp = Export::new().unwrap();
        exp.generated("REPORT.txt", b"RESULT=OK\n").unwrap();
        let mut trace = String::new();
        let published = usb.publish(&mut exp, Instant::now(), &mut trace).unwrap();
        let name = root.0.join(&published.name);
        assert_eq!(entries(&root.0), vec![name.clone()]);
        assert!(trace.lines().any(|row|
            row == "USB_PUBLISH mode=checked_rename errno=1 rename_noreplace_errno=22"));
        assert!(usb.confirmed(&published).is_ok());

        let writer = fs::OpenOptions::new().write(true).open(&name).unwrap();
        writer.set_modified(std::time::SystemTime::UNIX_EPOCH + Duration::from_secs(315532800)).unwrap();
        assert!(usb.confirmed(&published).is_ok());
        writer.set_len(published.bytes - 1).unwrap();
        assert!(usb.confirmed(&published).is_err());
        drop(writer);

        let replacement = root.0.join("replacement");
        File::create(&replacement).unwrap().set_len(published.bytes).unwrap();
        fs::rename(replacement, &name).unwrap();
        assert!(usb.confirmed(&published).is_err());
    }

    #[test]
    fn checked_rename_refuses_names_claimed_during_failed_link() {
        let root = Temp::new("fat-collision");
        let mut usb = root.usb(true);
        let mut trace = String::new();
        for hook in [
            (|_: &Path, to: &Path| {
                fs::write(to, b"external writer")?;
                Err(io::Error::from_raw_os_error(1))
            }) as TestHardLink,
            (|_: &Path, to: &Path| {
                fs::create_dir(to.with_extension(""))?;
                Err(io::Error::from_raw_os_error(1))
            }) as TestHardLink,
        ] {
            usb.test_hard_link = Some(hook);
            let mut exp = Export::new().unwrap();
            exp.generated("REPORT.txt", b"RESULT=OK\n").unwrap();
            let Err(err) = usb.publish(&mut exp, Instant::now(), &mut trace) else {
                panic!("publication accepted a claimed name");
            };
            assert_eq!(err.kind(), io::ErrorKind::AlreadyExists);
        }
        assert_eq!(fs::read(root.0.join("DANPUNG-LOG-1.zip")).unwrap(), b"external writer");
        assert!(root.0.join("DANPUNG-LOG-2").is_dir());
        assert!(!root.0.join("DANPUNG-LOG-2.zip").exists());
        assert_eq!(entries(&root.0).len(), 2);
        assert!(!trace.contains("USB_PUBLISH"));
    }

    #[test]
    fn publication_skips_legacy_and_partial_names_and_validates_usb_root() {
        let root = Temp::new("publish");
        let usb = root.usb(false);
        fs::create_dir(root.0.join("danpung-log-1")).unwrap();
        fs::write(root.0.join(".DANPUNG-LOG-2.partial"), b"old").unwrap();
        let mut exp = Export::new().unwrap();
        exp.generated("REPORT.txt", b"RESULT=OK\n").unwrap();
        let mut trace = String::new();
        let published = usb.publish(&mut exp, Instant::now(), &mut trace).unwrap();
        assert!(!published.cold);
        assert_eq!(published.name, "DANPUNG-LOG-3.zip");
        assert_eq!(fs::read(root.0.join(".DANPUNG-LOG-2.partial")).unwrap(), b"old");
        let bytes = fs::read(root.0.join(&published.name)).unwrap();
        assert_eq!((published.bytes, published.sha), (bytes.len() as u64, d_common::sha256(&bytes)));
        let moved = root.0.with_extension("old");
        fs::rename(&root.0, &moved).unwrap();
        fs::create_dir(&root.0).unwrap();
        let _moved = Temp(moved);
        assert!(usb.check().is_err());
    }
}
