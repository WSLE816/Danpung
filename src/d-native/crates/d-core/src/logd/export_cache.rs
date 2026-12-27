// SPDX-License-Identifier: GPL-3.0-or-later
//! Optional cache of already closed detail streams. The source is authoritative.

use crate::ctl::{
    collect::{render_closed_detail, update_crc, Sha256},
    NOFOLLOW,
};
use std::{
    fs::{self, DirBuilder, File, Metadata, OpenOptions, Permissions},
    io::{self, BufWriter, Read, Seek, SeekFrom, Write},
    os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU32, Ordering},
        OnceLock,
    },
    time::{Duration, Instant},
};

pub(crate) const DIR: &str = "detail-export-v1";
// The magic binds the layout. The executable digest invalidates output sanitized by another DCore.
const MAGIC: &[u8; 8] = b"DPDTXT01";
const EXE_ID_OFFSET: usize = 112;
const HEADER: usize = EXE_ID_OFFSET + size_of::<u64>();
const INPUT_MAX: u64 = 2 * 1024 * 1024;
const OUTPUT_MAX: u64 = 4 * 1024 * 1024;
const MAX_ENTRIES: usize = 3;
static BUSY: AtomicBool = AtomicBool::new(false);
static PARKED: AtomicBool = AtomicBool::new(false);
static CACHE_EPOCH: AtomicU32 = AtomicU32::new(0);

unsafe extern "C" {
    fn nice(incr: i32) -> i32;
}

fn owner() -> u32 {
    crate::sys::process::uid()
}

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

fn stamp(m: &Metadata) -> [u64; 7] {
    [
        m.dev(),
        m.ino(),
        m.len(),
        m.mtime() as u64,
        m.mtime_nsec() as u64,
        m.ctime() as u64,
        m.ctime_nsec() as u64,
    ]
}

fn open(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(NOFOLLOW | 0x800)
        .open(path)?;
    if !file.metadata()?.is_file() {
        return Err(invalid());
    }
    Ok(file)
}

struct Source {
    logical: &'static str,
    generation: u32,
    path: PathBuf,
    root: PathBuf,
}

impl Source {
    fn new(path: &Path) -> Option<Self> {
        let name = path.file_name()?.to_str()?;
        let suffix = name.strip_prefix("detail.txt")?;
        let logical = match suffix {
            "" | ".1" | ".2" | ".3" | ".4" | ".5" | ".6" | ".7" => "detail.txt",
            _ => return None,
        };
        let segment = path.parent()?;
        let seg_id = segment.file_name()?.to_str()?.strip_prefix('s')?;
        if seg_id.len() != 6 || !seg_id.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        let root = super::sh::root("/data/nemesis/danpung-log");
        if segment.parent()? != root.join("seg") || path.ancestors().any(Path::is_symlink) {
            return None;
        }
        Some(Self {
            logical,
            generation: seg_id.parse().ok()?,
            path: path.to_owned(),
            root,
        })
    }

    fn key(&self, m: &Metadata) -> String {
        format!("{:016x}-{:016x}", m.dev(), m.ino())
    }

    fn matches(&self, m: &Metadata) -> bool {
        fs::symlink_metadata(&self.path)
            .is_ok_and(|named| named.is_file() && stamp(&named) == stamp(m))
    }
}

fn cache_dir(root: &Path, create: bool) -> io::Result<PathBuf> {
    let dir = root.join(DIR);
    if create {
        match DirBuilder::new().mode(0o700).create(&dir) {
            Ok(()) => (),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => (),
            Err(error) => return Err(error),
        }
    }
    let metadata = fs::symlink_metadata(&dir)?;
    if !metadata.is_dir() || metadata.uid() != owner() || metadata.mode() & 0o077 != 0
    {
        return Err(invalid());
    }
    Ok(dir)
}

// Parking invalidates only speculative work in this producer process.
// Existing sealed cache entries and the source remain available for USB export.
pub(crate) fn set_detail_cache_parked(parked: bool) {
    PARKED.store(parked, Ordering::Release);
    if parked {
        CACHE_EPOCH.fetch_add(1, Ordering::AcqRel);
    }
}

pub(crate) fn settle_detail_cache() {
    // The reader and samplers are already stopped. Allow an in-flight
    // renderer to discard its private file without waiting on a hung disk.
    let deadline = Instant::now() + Duration::from_millis(200);
    while BUSY.load(Ordering::Acquire) && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn check_epoch(epoch: u32) -> io::Result<()> {
    if PARKED.load(Ordering::Acquire) || CACHE_EPOCH.load(Ordering::Acquire) != epoch {
        return Err(io::ErrorKind::WouldBlock.into());
    }
    Ok(())
}

struct HashReader<'a> {
    background: Option<u32>,
    file: &'a mut File,
    sha: Sha256,
    len: u64,
    limit: u64,
}

impl<'a> HashReader<'a> {
    fn new(file: &'a mut File, limit: u64) -> Self {
        Self {
            background: None,
            file,
            sha: Sha256::new(),
            len: 0,
            limit,
        }
    }
}

impl Read for HashReader<'_> {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        if let Some(epoch) = self.background {
            check_epoch(epoch)?;
        }
        let count = self.file.read(data)?;
        self.len = self.len.checked_add(count as u64).ok_or_else(invalid)?;
        if self.len > self.limit {
            return Err(invalid());
        }
        self.sha.update(data.get(..count).ok_or_else(invalid)?);
        Ok(count)
    }
}

fn hash(file: &mut File, limit: u64, background: Option<u32>) -> io::Result<(u64, [u8; 32])> {
    let mut input = HashReader::new(file, limit);
    input.background = background;
    io::copy(&mut input, &mut io::sink())?;
    Ok((input.len, input.sha.finish()))
}

/// The literal kernel path: an update in this boot must not change what a running process is.
const EXE: &str = "/proc/self/exe";

/// First 8 bytes of the SHA-256 of the running DCore. An unreadable executable
/// gives None: such a process neither writes a cache nor accepts one.
fn exe_id() -> Option<u64> {
    static ID: OnceLock<Option<u64>> = OnceLock::new();
    *ID.get_or_init(|| file_id(EXE))
}

fn file_id(path: &str) -> Option<u64> {
    let (_, sha) = hash(&mut File::open(path).ok()?, u64::MAX, None).ok()?;
    sha.first_chunk().map(|id| u64::from_le_bytes(*id))
}

fn hash_payload(file: &mut File, limit: u64) -> io::Result<(u64, [u8; 32], u32)> {
    let mut input = HashReader::new(file, limit);
    let mut crc = !0;
    let mut block = [0; 64 * 1024];
    loop {
        let n = match input.read(&mut block) {
            Ok(0) => break,
            Ok(n) => n,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        };
        crc = update_crc(crc, block.get(..n).ok_or_else(invalid)?);
    }
    Ok((input.len, input.sha.finish(), !crc))
}
struct Output {
    epoch: u32,
    file: BufWriter<File>,
    sha: Sha256,
    crc: u32,
    len: u64,
}

impl Write for Output {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        check_epoch(self.epoch)?;
        if data.len() as u64 > OUTPUT_MAX.saturating_sub(self.len) {
            return Err(invalid());
        }
        self.file.write_all(data)?;
        self.sha.update(data);
        self.crc = update_crc(self.crc, data);
        self.len += data.len() as u64;
        Ok(data.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        self.file.flush()
    }
}

#[derive(Debug, PartialEq)]
struct Seal {
    generation: u32,
    dev: u64,
    ino: u64,
    raw_len: u64,
    raw_sha: [u8; 32],
    clean_len: u64,
    clean_sha: [u8; 32],
    clean_crc: u32,
    exe_id: u64,
}

impl Seal {
    fn encode(&self) -> [u8; HEADER] {
        let mut out = [0u8; HEADER];
        out[..8].copy_from_slice(MAGIC);
        out[8..12].copy_from_slice(&self.generation.to_le_bytes());
        out[12..20].copy_from_slice(&self.dev.to_le_bytes());
        out[20..28].copy_from_slice(&self.ino.to_le_bytes());
        out[28..36].copy_from_slice(&self.raw_len.to_le_bytes());
        out[36..68].copy_from_slice(&self.raw_sha);
        out[68..76].copy_from_slice(&self.clean_len.to_le_bytes());
        out[76..108].copy_from_slice(&self.clean_sha);
        out[108..112].copy_from_slice(&self.clean_crc.to_le_bytes());
        out[EXE_ID_OFFSET..].copy_from_slice(&self.exe_id.to_le_bytes());
        out
    }

    fn read(file: &mut File) -> io::Result<Self> {
        let mut header = [0u8; HEADER];
        file.read_exact(&mut header)?;
        if &header[..8] != MAGIC {
            return Err(invalid());
        }
        fn take<const N: usize>(data: &mut &[u8]) -> io::Result<[u8; N]> {
            let (field, rest) = data.split_first_chunk().ok_or_else(invalid)?;
            *data = rest;
            Ok(*field)
        }
        let mut fields = &header[8..];
        let seal = Self {
            generation: u32::from_le_bytes(take(&mut fields)?),
            dev: u64::from_le_bytes(take(&mut fields)?),
            ino: u64::from_le_bytes(take(&mut fields)?),
            raw_len: u64::from_le_bytes(take(&mut fields)?),
            raw_sha: take(&mut fields)?,
            clean_len: u64::from_le_bytes(take(&mut fields)?),
            clean_sha: take(&mut fields)?,
            clean_crc: u32::from_le_bytes(take(&mut fields)?),
            exe_id: u64::from_le_bytes(take(&mut fields)?),
        };
        if !fields.is_empty() { return Err(invalid()); }
        Ok(seal)
    }
}

pub(crate) struct ClosedDetailCache {
    pub file: File,
    pub output_sha: [u8; 32],
    pub output_crc: u32,
    pub output_len: u64,
    pub input_len: u64,
    pub digest_time: Duration,
}

/// The returned read-only FD starts at the first sanitized byte. An untrusted,
/// missing, stale or damaged cache always falls back to the original stream.
pub(crate) fn closed_detail_cache(path: &Path, source: &mut File) -> Option<ClosedDetailCache> {
    let spec = Source::new(path)?;
    let result = load(&spec, source, exe_id);
    // A late validation failure may have consumed the original FD. On failure
    // the caller also rewinds/reopens before attempting the ordinary renderer.
    if result.is_err() {
        let _ = source.rewind();
    }
    result.ok()
}

fn load(spec: &Source, source: &mut File, exe: fn() -> Option<u64>) -> io::Result<ClosedDetailCache> {
    let raw = source.metadata()?;
    if !raw.is_file() || raw.len() > INPUT_MAX || !spec.matches(&raw) {
        return Err(invalid());
    }
    let dir = cache_dir(&spec.root, false)?;
    let mut file = open(&dir.join(spec.key(&raw)))?;
    let before = file.metadata()?;
    if before.uid() != owner() || before.mode() & 0o277 != 0 {
        return Err(invalid());
    }
    let seal = Seal::read(&mut file)?;
    if (seal.generation, seal.dev, seal.ino, seal.raw_len)
        != (spec.generation, raw.dev(), raw.ino(), raw.len())
        || seal.clean_len > OUTPUT_MAX
        || before.len() != HEADER as u64 + seal.clean_len
        || exe() != Some(seal.exe_id)
    {
        return Err(invalid());
    }
    let start = Instant::now();
    source.rewind()?;
    if hash(source, seal.raw_len, None)? != (seal.raw_len, seal.raw_sha)
        || stamp(&source.metadata()?) != stamp(&raw)
        || !spec.matches(&raw)
        || hash_payload(&mut file, seal.clean_len)?
            != (seal.clean_len, seal.clean_sha, seal.clean_crc)
        || stamp(&file.metadata()?) != stamp(&before)
    {
        return Err(invalid());
    }
    file.seek(SeekFrom::Start(HEADER as u64))?;
    Ok(ClosedDetailCache {
        file,
        output_sha: seal.clean_sha,
        output_crc: seal.clean_crc,
        output_len: seal.clean_len,
        input_len: seal.raw_len,
        digest_time: start.elapsed(),
    })
}

fn trim(dir: &Path, keep: usize) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    let mut candidates = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        let known = path
            .file_name()
            .and_then(|s| s.to_str())
            .is_some_and(|name| {
                name.len() == 33
                    && name.as_bytes()[16] == b'-'
                    && name
                        .bytes()
                        .enumerate()
                        .all(|(i, b)| i == 16 || b.is_ascii_hexdigit())
            });
        if known {
            if let Ok(m) = entry.metadata() {
                candidates.push(((m.mtime(), m.mtime_nsec()), path));
            }
        }
    }
    candidates.sort_unstable();
    let expired = candidates.len().saturating_sub(keep);
    for (_, path) in candidates.into_iter().take(expired) {
        let _ = fs::remove_file(path);
    }
}

pub(crate) fn revoke_detail_cache(root: &Path) {
    CACHE_EPOCH.fetch_add(1, Ordering::AcqRel);
    if let Ok(dir) = cache_dir(root, false) {
        trim(&dir, 0);
    }
}
struct PublicationLock(File);

impl PublicationLock {
    fn take(dir: &Path) -> io::Result<Self> {
        let file = File::open(dir)?;
        file.try_lock()?;
        Ok(Self(file))
    }
}

impl Drop for PublicationLock {
    fn drop(&mut self) {
        // A concurrently forked sampler can still hold this open file description
        // until exec. End our critical section before closing our descriptor.
        let _ = self.0.unlock();
    }
}

fn publish(
    spec: &Source,
    mut source: File,
    raw: &Metadata,
    cache_epoch: u32,
    exe: fn() -> Option<u64>,
) -> io::Result<()> {
    check_epoch(cache_epoch)?;
    let exe_id = exe().ok_or_else(invalid)?;
    let dir = cache_dir(&spec.root, true)?;
    let _lock = PublicationLock::take(&dir)?;
    let dest = dir.join(spec.key(raw));
    let pending = dir.join(".pending");
    let _ = fs::remove_file(&pending);
    trim(&dir, MAX_ENTRIES - 1);
    let result = (|| {
        let (len, raw_sha) = hash(&mut source, raw.len(), Some(cache_epoch))?;
        if len != raw.len() || stamp(&source.metadata()?) != stamp(raw) || !spec.matches(raw) {
            return Err(invalid());
        }
        source.rewind()?;
        check_epoch(cache_epoch)?;
        let mut input = HashReader::new(&mut source, len);
        input.background = Some(cache_epoch);
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(NOFOLLOW)
            .open(&pending)?;
        file.write_all(&[0; HEADER])?;
        let mut output = Output {
            epoch: cache_epoch,
            file: BufWriter::with_capacity(64 * 1024, file),
            sha: Sha256::new(),
            crc: !0,
            len: 0,
        };
        if let Err(error) = render_closed_detail(&mut input, spec.logical, &mut output)
            .and_then(|_| check_epoch(cache_epoch))
        {
            // An interrupted BufWriter must not flush another block on drop.
            let _ = output.file.into_parts();
            return Err(error);
        }
        if input.len != len
            || input.sha.finish() != raw_sha
            || stamp(&source.metadata()?) != stamp(raw)
            || !spec.matches(raw)
        {
            return Err(invalid());
        }
        let seal = Seal {
            generation: spec.generation,
            dev: raw.dev(),
            ino: raw.ino(),
            raw_len: len,
            raw_sha,
            clean_len: output.len,
            clean_sha: output.sha.finish(),
            clean_crc: !output.crc,
            exe_id,
        };
        output.file.seek(SeekFrom::Start(0))?;
        output.file.write_all(&seal.encode())?;
        output.file.flush()?;
        output
            .file
            .get_ref()
            .set_permissions(Permissions::from_mode(0o400))?;
        check_epoch(cache_epoch)?;
        fs::rename(&pending, &dest)?;
        if CACHE_EPOCH.load(Ordering::Acquire) != cache_epoch {
            let _ = fs::remove_file(dest);
        }
        Ok(())
    })();
    if let Err(error) = &result {
        let _ = fs::remove_file(&pending);
        if matches!(error.raw_os_error(), Some(28 | 122)) {
            trim(&dir, 0);
        }
    }
    result
}

/// Queues only an already closed, exact source FD. No sanitizer runs on the
/// recording path. There is at most one worker in each producer process.
pub(super) fn enqueue(path: &Path) {
    let cache_epoch = CACHE_EPOCH.load(Ordering::Acquire);
    if PARKED.load(Ordering::Acquire) {
        return;
    }
    let Some(spec) = Source::new(path) else {
        return;
    };
    if BUSY.swap(true, Ordering::AcqRel) {
        return;
    }
    let result = (|| {
        let source = open(path)?;
        let raw = source.metadata()?;
        if raw.len() == 0 || raw.len() > INPUT_MAX || !spec.matches(&raw) {
            return Err(invalid());
        }
        std::thread::Builder::new()
            .name("dp-log-cache".into())
            .spawn(move || {
                struct Done;
                impl Drop for Done {
                    fn drop(&mut self) {
                        BUSY.store(false, Ordering::Release);
                    }
                }
                let _done = Done;
                // SAFETY: nice takes a scalar increment and affects this background task.
                unsafe {
                    nice(10);
                }
                if check_epoch(cache_epoch).is_err() {
                    return;
                }
                if (0..64).contains(&crate::supervisor::free_mib()) {
                    revoke_detail_cache(&spec.root);
                    return;
                }
                let _ = publish(&spec, source, &raw, cache_epoch, exe_id);
            })?;
        Ok::<(), io::Error>(())
    })();
    if result.is_err() {
        BUSY.store(false, Ordering::Release);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const OWN: u64 = 0x1122_3344_5566_7788;

    fn own() -> Option<u64> {
        Some(OWN)
    }

    #[test]
    fn the_cache_id_is_the_running_file() {
        let running = fs::metadata(std::env::current_exe().unwrap()).unwrap();
        let opened = File::open(EXE).unwrap().metadata().unwrap();
        assert_eq!((opened.dev(), opened.ino()), (running.dev(), running.ino()));
        let path = std::env::temp_dir().join(format!("dp-exe-id-{}", std::process::id()));
        fs::write(&path, b"one build").unwrap();
        let id = d_common::sha256(b"one build");
        assert_eq!(file_id(path.to_str().unwrap()), Some(u64::from_le_bytes(id[..8].try_into().unwrap())));
        fs::remove_file(&path).unwrap();
        assert_eq!(file_id(path.to_str().unwrap()), None);
    }

    #[test]
    fn closed_cache_survives_rotation_and_rejects_policy_crc_and_source_changes() {
        let dir = std::env::temp_dir().join(format!("dp-detail-cache-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _cleanup = Cleanup(dir.clone());
        let mut spec = Source {
            logical: "detail.txt",
            generation: 3,
            path: dir.join("detail.txt.1"),
            root: dir,
        };
        let raw = b"ordinary 123456789\nroad=123:example direction=2\n";
        fs::write(&spec.path, raw).unwrap();
        let source = open(&spec.path).unwrap();
        let meta = source.metadata().unwrap();
        let name = spec.key(&meta);
        let cache_dir = cache_dir(&spec.root, true).unwrap();
        let owner = PublicationLock::take(&cache_dir).unwrap();
        let inherited = owner.0.try_clone().unwrap();
        assert!(matches!(
            PublicationLock::take(&cache_dir),
            Err(e) if e.kind() == io::ErrorKind::WouldBlock
        ));
        drop(owner);
        // The child may still have a duplicate until exec closes its descriptors.
        let next = PublicationLock::take(&cache_dir).unwrap();
        drop(inherited);
        assert!(matches!(
            PublicationLock::take(&cache_dir),
            Err(e) if e.kind() == io::ErrorKind::WouldBlock
        ));
        drop(next);

        let old_epoch = CACHE_EPOCH.load(Ordering::Acquire);
        // An executable that cannot be read leaves no file behind.
        let blind = open(&spec.path).unwrap();
        assert!(publish(&spec, blind, &meta, old_epoch, || None).is_err());
        assert_eq!(fs::read_dir(&cache_dir).unwrap().count(), 0);
        publish(&spec, source, &meta, old_epoch, own).unwrap();

        // USB can read a previously completed cache during standby. A
        // renderer from before the boundary cannot publish into the new epoch.
        let mut reader = open(&spec.path).unwrap();
        set_detail_cache_parked(true);
        assert_eq!(
            hash(&mut reader, meta.len(), Some(old_epoch))
                .unwrap_err()
                .kind(),
            io::ErrorKind::WouldBlock
        );
        assert!(load(&spec, &mut reader, own).is_ok());
        set_detail_cache_parked(false);
        let old = publish(&spec, open(&spec.path).unwrap(), &meta, old_epoch, own);
        assert_eq!(old.unwrap_err().kind(), io::ErrorKind::WouldBlock);
        assert!(load(&spec, &mut reader, own).is_ok());
        assert!(!spec.root.join(DIR).join(".pending").exists());
        publish(
            &spec,
            open(&spec.path).unwrap(),
            &meta,
            CACHE_EPOCH.load(Ordering::Acquire),
            own,
        )
        .unwrap();

        let prev = spec.path.clone();
        spec.path.set_extension("2");
        fs::rename(&prev, &spec.path).unwrap();
        let mut source = open(&spec.path).unwrap();
        let mut cache = load(&spec, &mut source, own).unwrap();
        let mut actual = Vec::new();
        cache.file.read_to_end(&mut actual).unwrap();
        let mut expected = Vec::new();
        render_closed_detail(raw.as_slice(), spec.logical, &mut expected).unwrap();
        assert_eq!(actual, expected);
        assert_eq!(cache.input_len, raw.len() as u64);
        assert_eq!(cache.output_sha, d_common::sha256(&expected));

        let path = spec.root.join(DIR).join(name);
        fs::set_permissions(&path, Permissions::from_mode(0o600)).unwrap();
        let mut corrupt = OpenOptions::new()
            .read(true)
            .write(true)
            .open(&path)
            .unwrap();
        corrupt.seek(SeekFrom::Start(108)).unwrap();
        corrupt
            .write_all(&(cache.output_crc ^ 1).to_le_bytes())
            .unwrap();
        fs::set_permissions(&path, Permissions::from_mode(0o400)).unwrap();
        assert!(load(&spec, &mut source, own).is_err());
        corrupt.seek(SeekFrom::Start(108)).unwrap();
        corrupt.write_all(&cache.output_crc.to_le_bytes()).unwrap();
        assert!(load(&spec, &mut source, own).is_ok());

        // The cache belongs to the bytes of the executable, not to a version constant.
        for (written, ok) in [(OWN ^ 1, false), (OWN, true)] {
            corrupt.seek(SeekFrom::Start(EXE_ID_OFFSET as u64)).unwrap();
            corrupt.write_all(&written.to_le_bytes()).unwrap();
            assert_eq!(load(&spec, &mut source, own).is_ok(), ok);
        }
        assert!(load(&spec, &mut source, || None).is_err());
        assert!(load(&spec, &mut source, || Some(1)).is_err());

        corrupt.rewind().unwrap();
        corrupt.write_all(b"DPDTXT00").unwrap();
        assert!(load(&spec, &mut source, own).is_err());
        corrupt.rewind().unwrap();
        corrupt.write_all(MAGIC).unwrap();
        fs::write(&spec.path, b"other").unwrap();
        assert!(load(&spec, &mut source, own).is_err());
    }
}
