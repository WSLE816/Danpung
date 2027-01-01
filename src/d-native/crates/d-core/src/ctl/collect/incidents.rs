// SPDX-License-Identifier: GPL-3.0-or-later
//! Twenty root-private slots. Each is an immutable, self-contained snapshot.
//! The sequence is assigned under a directory lock (wall time can go
//! backwards). A single atomic rename replaces the oldest slot *after* the
//! new file has been written and synced. There is no mutable index to repair.

use super::{
    bad, clean, interrupted, open_file, scrub_reader_lines, stamp, stamp_for, update_crc, Export,
    FileTime, Format, Member, Sha256, Stamp,
};
use crate::{
    ctl::{private_dir, LOG, NOFOLLOW},
    incident::Cause,
};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Seek, SeekFrom, Write},
    os::unix::fs::{FileExt, MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    time::Instant,
};

pub(crate) const LIMIT: usize = 20;
const BUDGET: u64 = 4 * 1024 * 1024;
const LEGACY: &[u8; 8] = b"DPINC01\n";
const MAGIC: &[u8; 8] = b"DPINC02\n";
const NAMES: [&str; 5] = [
    "incident.meta",
    "events.txt",
    "navlog.txt",
    "detail.txt",
    "sessions.txt",
];
const TEMP: &str = ".pending";
type Parts = [Vec<u8>; 5];

fn directory(base: &Path) -> PathBuf {
    base.join("incidents")
}

fn name(index: usize) -> String {
    format!("slot-{index}.cap")
}

fn absent(p: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(p) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(true),
        Err(e) => Err(e),
        Ok(_) => Ok(false),
    }
}

fn occupied(dir: &Path) -> impl Iterator<Item = PathBuf> + '_ {
    let usable = clean(dir) && dir.is_dir();
    (0..LIMIT)
        .filter(move |_| usable)
        .map(|i| dir.join(name(i)))
        .filter(|p| fs::symlink_metadata(p).is_ok_and(|m| m.is_file() && m.nlink() == 1))
}

// No locks, payload reads or directory creation on projection startup.
pub(crate) fn pending() -> usize {
    occupied(&directory(&crate::path(LOG))).count()
}

// A transport event is evidence of a lost link, not proof of an application
// crash. Keep session setup, screen, codec and process failures as errors.
const LINK: &str = "incident_version=1\ncause=aa_ping_timeout\n";
const CP_LINK: &str = "incident_version=1\ncause=cp_transport_failed\ncomponent=carplay\nsignal=transport\n";

struct LostLink {
    carplay: bool,
    alone: bool,
}

fn link(file: &File) -> Option<LostLink> {
    let mut head = [0; 28];
    file.read_exact_at(&mut head, 0).ok()?;
    let size = u32::from_le_bytes(*head.last_chunk()?) as usize;
    if !head.starts_with(MAGIC) || size > 32 * 1024 {
        return None;
    }
    let mut meta = vec![0; size];
    file.read_exact_at(&mut meta, 28).ok()?;
    let text = std::str::from_utf8(&meta).ok()?;
    let (carplay, rest) = match text.strip_prefix(CP_LINK) {
        Some(rest) => (true, rest),
        None => (false, text.strip_prefix(LINK)?),
    };
    let error = |line: &str| {
        let name = line.strip_prefix("post.").and_then(|s| s.split_once('='));
        name.is_some_and(|(name, _)| {
            !(carplay && name == "cp_transport_failed") && Cause::names_error(name)
        })
    };
    Some(LostLink { carplay, alone: !rest.lines().any(error) })
}

#[derive(Default)]
struct Links {
    total: usize,
    carplay: usize,
}

impl Links {
    fn add(&mut self, link: &LostLink) {
        self.total += 1;
        self.carplay += usize::from(link.carplay);
    }
}

fn kinds(dir: &Path) -> (usize, usize, usize) {
    let (mut count, mut links, mut alone) = (0, Links::default(), Links::default());
    for p in occupied(dir) {
        count += 1;
        if let Some(lost) = open_file(&p).ok().and_then(|f| link(&f)) {
            links.add(&lost);
            if lost.alone {
                alone.add(&lost);
            }
        }
    }
    // In older captures the follow-up can hold the only trace of an error.
    let drops = if links.total == count { alone } else { links };
    (count, drops.total, drops.carplay)
}

/// Total pending records, lost links among them, and CarPlay's share of the
/// lost links. An unrecognized or unreadable record remains an error.
pub(crate) fn pending_kinds() -> (usize, usize, usize) {
    kinds(&directory(&crate::path(LOG)))
}

struct Locked {
    dir: PathBuf,
    fd: File,
}

impl Locked {
    fn open(base: &Path, create: bool) -> io::Result<Option<Self>> {
        let dir = directory(base);
        if !clean(&dir) {
            return Err(bad());
        }
        if create {
            private_dir(base, 0o700)?;
            private_dir(&dir, 0o700)?;
        } else if absent(&dir)? {
            return Ok(None);
        }
        if !fs::symlink_metadata(&dir)?.is_dir() {
            return Err(bad());
        }
        let fd = OpenOptions::new()
            .read(true)
            .custom_flags(NOFOLLOW)
            .open(&dir)?;
        fd.lock()?;
        let meta = fd.metadata()?;
        let check = fs::symlink_metadata(&dir)?;
        if !meta.is_dir()
            || meta.mode() & 0o077 != 0
            || !check.is_dir()
            || (meta.dev(), meta.ino()) != (check.dev(), check.ino())
        {
            return Err(bad());
        }
        Ok(Some(Self { dir, fd }))
    }

    fn slot(&self, index: usize) -> io::Result<Option<Slot>> {
        let path = self.dir.join(name(index));
        if absent(&path)? {
            return Ok(None);
        }
        let mut file = open_file(&path)?;
        let meta = file.metadata()?;
        if meta.nlink() != 1 || meta.uid() != self.fd.metadata()?.uid() || meta.mode() & 0o077 != 0
        {
            return Err(bad());
        }
        let mut header = [0u8; 24];
        let read = file.read_exact(&mut header);
        let seq = match read {
            Ok(()) => sequence(&header),
            Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => 0,
            Err(e) => return Err(e),
        };
        Ok(Some(Slot {
            index,
            seq,
            file,
            identity: stamp_for(&meta),
            header,
        }))
    }

    fn list(&self) -> io::Result<Vec<Slot>> {
        let mut files = Vec::with_capacity(LIMIT);
        for index in 0..LIMIT {
            if let Some(slot) = self.slot(index)? {
                files.push(slot);
            }
        }
        files.sort_unstable_by_key(|s| s.seq);
        Ok(files)
    }

    fn clear_temp(&self) -> io::Result<()> {
        let p = self.dir.join(TEMP);
        if !absent(&p)? {
            let m = fs::symlink_metadata(&p)?;
            if !m.is_file() || m.nlink() != 1 {
                return Err(bad());
            }
            fs::remove_file(p)?;
        }
        Ok(())
    }

    fn publish(&self, parts: &Parts) -> io::Result<Ticket> {
        let slots = self.list()?;
        let next = slots
            .last()
            .map_or(0, |slot| slot.seq)
            .checked_add(1)
            .ok_or_else(bad)?;
        let dest = (0..LIMIT)
            .find(|&index| slots.iter().all(|s| s.index != index))
            .or_else(|| {
                // A lost link makes room before any error, a damaged header before both.
                let spare = |s: &&Slot| s.seq == 0 || link(&s.file).is_some_and(|lost| lost.alone);
                let old = slots.iter().find(spare).or(slots.first());
                old.map(|s| s.index)
            })
            .ok_or_else(bad)?;
        let old = slots.iter().find(|s| s.index == dest).map(|s| &s.identity);
        let (identity, body) = self.replace(dest, old, |out| write_image(out, next, parts))?;
        Ok(Ticket {
            index: dest,
            seq: next,
            identity,
            meta: parts[0].clone(),
            body,
        })
    }

    fn replace<T>(
        &self,
        dest: usize,
        old: Option<&Stamp>,
        write: impl FnOnce(&mut File) -> io::Result<T>,
    ) -> io::Result<(Stamp, T)> {
        let target = self.dir.join(name(dest));
        let tmp = self.dir.join(TEMP);
        self.clear_temp()?;
        let mut out = OpenOptions::new()
            .write(true)
            .mode(0o600)
            .create_new(true)
            .custom_flags(NOFOLLOW)
            .open(&tmp)?;
        let result = (|| {
            let value = write(&mut out)?;
            out.sync_all()?;
            // Do not replace an entry changed by a writer outside our lock.
            if let Some(old) = old {
                if &stamp(&target)? != old {
                    return Err(bad());
                }
            } else if !absent(&target)? {
                return Err(bad());
            }
            fs::rename(&tmp, target)?;
            self.fd.sync_all()?;
            Ok((stamp_for(&out.metadata()?), value))
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
        }
        result
    }
}

// Sequence plus complement allows a short, bounded header check during
// rotation. The actual export verifies the whole image, including lengths.
fn sequence(header: &[u8; 24]) -> u64 {
    let [magic, seq, inv] = header.as_chunks::<8>().0 else {
        return 0;
    };
    let value = u64::from_le_bytes(*seq);
    if (magic != MAGIC && magic != LEGACY) || value != !u64::from_le_bytes(*inv) {
        return 0;
    }
    value
}

// Version 2 seals the header followed by the five (length, SHA-256)
// pairs in their fixed order. USB already computes each member digest,
// so verifying the envelope no longer hashes all payload bytes twice.
fn write_image(out: &mut impl Write, seq: u64, parts: &Parts) -> io::Result<Vec<u8>> {
    let size = parts.iter().fold(24 + 4 * NAMES.len() + 32, |sum, data| {
        sum.saturating_add(data.len())
    });
    if size as u64 > BUDGET {
        return Err(bad());
    }
    let mut seal = Sha256::new();
    for field in [MAGIC, &seq.to_le_bytes(), &(!seq).to_le_bytes()] {
        out.write_all(field)?;
        seal.update(field);
    }
    let mut body_seal = Vec::with_capacity(36 * (NAMES.len() - 1));
    for (i, data) in parts.iter().enumerate() {
        let len = u32::try_from(data.len()).map_err(|_| bad())?.to_le_bytes();
        out.write_all(&len)?;
        out.write_all(data)?;
        let mut body = Sha256::new();
        body.update(data);
        let hash = body.finish();
        if i == 0 {
            seal.update(&len);
            seal.update(&hash);
        } else {
            body_seal.extend(len);
            body_seal.extend(hash);
        }
    }
    seal.update(&body_seal);
    out.write_all(&seal.finish())?;
    Ok(body_seal)
}

/// Hold only short metadata and the four (length, SHA-256) pairs. No raw
/// frames or large Vecs survive the first commit. Sequence alone is unsafe:
/// after export the next incident can use the very same slot and sequence.
pub(crate) struct Ticket {
    index: usize,
    seq: u64,
    identity: Stamp,
    meta: Vec<u8>,
    body: Vec<u8>,
}

impl Ticket {
    pub(crate) fn complete(self, revision: u32, summary: &str) -> io::Result<()> {
        if (0..68).contains(&crate::supervisor::free_mib()) {
            return Err(io::ErrorKind::StorageFull.into());
        }
        let Some(guard) = Locked::open(&crate::path(LOG), false)? else {
            return Ok(());
        };
        if crate::incident::revision()? != revision {
            return Ok(());
        }
        self.update(&guard, summary)
    }

    fn update(mut self, guard: &Locked, summary: &str) -> io::Result<()> {
        let Some(mut slot) = guard.slot(self.index)? else {
            return Ok(());
        };
        if self.seq != slot.seq || self.identity != slot.identity {
            return Ok(());
        }
        let size = self.identity.2;
        if size.saturating_add(summary.len() as u64) > BUDGET {
            return Err(bad());
        }
        let start = 28 + self.meta.len() as u64;
        let body_len = size.checked_sub(start + 32).ok_or_else(bad)?;
        self.meta.extend_from_slice(summary.as_bytes());
        // Retain the original hashes when copying the scrubbed body. Reusing
        // the same sequence keeps rotation order, and an open USB reader sees
        // the whole first snapshot. Its reclaim cannot remove the new inode.
        guard.replace(self.index, Some(&self.identity), |out| {
            let len = (self.meta.len() as u32).to_le_bytes();
            let mut seal = Sha256::new();
            seal.update(&slot.header);
            seal.update(&len);
            let mut hash = Sha256::new();
            hash.update(&self.meta);
            seal.update(&hash.finish());
            seal.update(&self.body);
            out.write_all(&slot.header)?;
            out.write_all(&len)?;
            out.write_all(&self.meta)?;
            slot.file.seek(SeekFrom::Start(start))?;
            if io::copy(&mut slot.file.take(body_len), out)? != body_len {
                return Err(bad());
            }
            out.write_all(&seal.finish())
        })?;
        Ok(())
    }
}

pub(super) struct Slot {
    index: usize,
    seq: u64,
    file: File,
    identity: Stamp,
    header: [u8; 24],
}

// The capsule already contains the scrubbed bytes. Keep its original
// descriptor, even if rotation unlinks that name before USB publication.
pub(super) struct Range {
    slot: usize,
    offset: u64,
    prefixes: Vec<[u8; 32]>,
}

// Hash each member once per pass. A snapshot of the running SHA-256
// after each chunk lets the second pass verify before writing to USB.
// At most 32 bytes per 128 KiB plus one short tail per member.
const CHUNK: usize = 128 * 1024;

fn scan(
    file: &File,
    mut offset: u64,
    mut len: u64,
    scratch: &mut [u8],
    mut visit: impl FnMut(&[u8], [u8; 32]) -> io::Result<()>,
) -> io::Result<([u8; 32], u32)> {
    if len > BUDGET {
        return Err(bad());
    }
    let mut crc = u32::MAX;
    let mut sha = Sha256::new();
    while len != 0 {
        interrupted()?;
        let take = len.min(CHUNK as u64);
        let data = scratch.get_mut(..take as usize).ok_or_else(bad)?;
        file.read_exact_at(data, offset)?;
        sha.update(data);
        crc = update_crc(crc, data);
        visit(data, sha.clone().finish())?;
        offset += take;
        len -= take;
    }
    Ok((sha.finish(), !crc))
}

impl Range {
    pub(super) fn write_to(
        &self,
        slots: &[Slot],
        m: &Member,
        scratch: &mut [u8],
        out: &mut impl Write,
    ) -> io::Result<()> {
        let slot = slots.get(self.slot).ok_or_else(bad)?;
        let mut expected = self.prefixes.iter();
        let (sha, crc) = scan(&slot.file, self.offset, m.len, scratch, |bytes, hash| {
            if expected.next() != Some(&hash) {
                return Err(bad());
            }
            out.write_all(bytes)
        })?;
        if expected.next().is_some() || sha != m.sha || crc != m.crc {
            return Err(bad());
        }
        Ok(())
    }
}

impl Slot {
    fn members(
        &self,
        id: u64,
        index: usize,
        scratch: &mut [u8],
        timeline: &mut super::audio::Timeline,
    ) -> io::Result<Vec<Member>> {
        if self.seq == 0 || self.identity.2 > BUDGET {
            return Err(bad());
        }
        let mut sha = Sha256::new();
        sha.update(&self.header);
        let mut remaining = self
            .identity
            .2
            .checked_sub(24 + 5 * 4 + 32)
            .ok_or_else(bad)?;
        let mut offset = self.header.len() as u64;
        let mut members = Vec::with_capacity(NAMES.len());
        for name in NAMES {
            interrupted()?;
            let start = Instant::now();
            let mut size = [0; 4];
            self.file.read_exact_at(&mut size, offset)?;
            sha.update(&size);
            offset += size.len() as u64;
            let len = u64::from(u32::from_le_bytes(size));
            remaining = remaining.checked_sub(len).ok_or_else(bad)?;
            let mut prefixes = Vec::with_capacity((len as usize).div_ceil(CHUNK));
            let legacy = self.header.starts_with(LEGACY);
            let watch = super::audio::include(name);
            let mut lines = super::audio::Lines::default();
            let (member_sha, crc) = scan(&self.file, offset, len, scratch, |bytes, hash| {
                if watch {
                    lines.feed(timeline, bytes);
                }
                if legacy {
                    sha.update(bytes);
                }
                prefixes.push(hash);
                Ok(())
            })?;
            if !legacy {
                sha.update(&member_sha);
            }
            let read = start.elapsed();
            members.push(Member {
                source: None,
                incident: Some(Range {
                    slot: index,
                    offset,
                    prefixes,
                }),
                relative: format!("incidents/i{id:020}/{name}").into(),
                len,
                sha: member_sha,
                crc,
                time: FileTime {
                    input: len,
                    out_written: len,
                    read,
                    total: start.elapsed(),
                    ..FileTime::default()
                },
            });
            offset += len;
        }
        let mut hash = [0; 32];
        self.file.read_exact_at(&mut hash, offset)?;
        if remaining != 0 || self.file.metadata()?.len() != self.identity.2 || hash != sha.finish()
        {
            return Err(bad());
        }
        Ok(members)
    }
}

pub(crate) fn save(
    mut meta: String,
    rows: crate::logd::Rows,
    revision: u32,
) -> io::Result<Option<Ticket>> {
    // Keep the normal recorder's reserve even when all slots are full.
    let free = crate::supervisor::free_mib();
    if (0..68).contains(&free) {
        return Err(io::ErrorKind::StorageFull.into());
    }
    // An older incident may still be pending after a package update, and the
    // apps may still run the old version until the restart. Keep only numeric
    // release labels and parsed tier and revision fields.
    meta.push_str(&crate::hooks::release_receipt());
    meta.push_str(&crate::hooks::build_receipt());
    let parts = prepare(meta, rows)?;
    let guard = Locked::open(&crate::path(LOG), true)?.ok_or_else(bad)?;
    if crate::incident::revision()? != revision {
        return Ok(None);
    }
    guard.publish(&parts).map(Some)
}

fn prepare(meta: String, rows: crate::logd::Rows) -> io::Result<Parts> {
    let mut parts = [
        meta.into_bytes(),
        rows.events,
        rows.nav,
        rows.detail,
        rows.sessions,
    ];
    for (name, bytes) in NAMES.into_iter().zip(&mut parts).skip(1) {
        let mut safe = Vec::new();
        safe.try_reserve_exact(bytes.len())
            .map_err(io::Error::other)?;
        // Same row sanitizer as USB collection, including the road-name mask.
        // No unfiltered file, developer dump or temporary log is written.
        scrub_reader_lines(bytes.as_slice(), name, Format::Own, &mut safe)?;
        *bytes = safe;
    }
    Ok(parts)
}

pub(crate) fn recover() {
    // A power cut may leave only the sanitized, uncommitted replacement.
    // Never enumerate or remove unrelated files on startup.
    let base = crate::path(LOG);
    let dir = directory(&base);
    if clean(&dir) && fs::symlink_metadata(dir.join(TEMP)).is_ok() {
        if let Ok(Some(guard)) = Locked::open(&base, false) {
            let _ = guard.clear_temp();
        }
    }
}

pub(crate) fn erase(base: &Path) -> io::Result<()> {
    let active = crate::incident::running();
    let Some(guard) = Locked::open(base, active)? else {
        return Ok(());
    };
    let slots = guard.list()?;
    if active {
        crate::incident::invalidate()?;
    }
    guard.clear_temp()?;
    for slot in slots {
        let p = guard.dir.join(name(slot.index));
        if stamp(&p)? != slot.identity {
            return Err(bad());
        }
        fs::remove_file(p)?;
    }
    guard.fd.sync_all()
}

pub(super) fn safe_label(p: &Path) -> bool {
    let Some(text) = p.to_str() else {
        return false;
    };
    let Some((id, file)) = text
        .strip_prefix("incidents/i")
        .and_then(|s| s.split_once('/'))
    else {
        return false;
    };
    id.len() == 20 && id.bytes().all(|b| b.is_ascii_digit()) && NAMES.contains(&file)
}

// Hold open descriptors, never a directory lock, during USB I/O. A new
// incident can therefore replace any slot without changing the snapshot.
pub(super) fn stage(base: &Path, exp: &mut Export) -> io::Result<()> {
    let Some(guard) = Locked::open(base, false)? else {
        return Ok(());
    };
    let slots = guard.list()?;
    drop(guard);
    let mut last = 0u64;
    if slots.is_empty() {
        return Ok(());
    }
    let mut scratch = vec![0; CHUNK];
    for slot in slots {
        let mut observed = super::audio::Timeline::default();
        // Up to 1.0.4-r0 only the first ten slots are known. After a downgrade
        // that version numbers on from those and may repeat a sequence.
        let id = slot.seq.max(last.saturating_add(1));
        let parts = match slot.members(id, exp.incidents.len(), &mut scratch, &mut observed) {
            Ok(p) => p,
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::UnexpectedEof | io::ErrorKind::InvalidData
                ) =>
            {
                // Preserve a damaged record. It must not lock the user out of
                // exporting all healthy incidents and regular recordings.
                exp.exclude(super::Excluded::Capsule);
                continue;
            }
            Err(e) => return Err(e),
        };
        last = id;
        // Do not publish observations from a corrupt or incomplete capsule.
        exp.timeline.merge_incident(observed);
        exp.files.extend(parts);
        exp.incidents.push(slot);
    }
    Ok(())
}

// Only called after read-back, receipt commit and final USB identity check.
// A newer file in the same slot is outside the export and remains pending.
pub(super) fn reclaim(base: &Path, slots: &[Slot]) -> usize {
    if slots.is_empty() {
        return 0;
    }
    let Ok(Some(guard)) = Locked::open(base, false) else {
        return slots.len();
    };
    let mut pending = 0;
    for slot in slots {
        let p = guard.dir.join(name(slot.index));
        if interrupted().is_err()
            || !stamp(&p).is_ok_and(|s| s == slot.identity)
            || fs::remove_file(&p).is_err()
        {
            pending += 1;
        }
    }
    if guard.fd.sync_all().is_err() {
        return slots.len();
    }
    pending
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
    use std::sync::atomic::{AtomicU32, Ordering};
    struct Base(PathBuf);
    impl Base {
        fn new() -> Self {
            static ID: AtomicU32 = AtomicU32::new(0);
            let p = std::env::temp_dir().join(format!(
                "dp-slot-{}-{}",
                std::process::id(),
                ID.fetch_add(1, Ordering::Relaxed)
            ));
            fs::create_dir(&p).unwrap();
            Self(p)
        }
        fn open(&self) -> Locked {
            Locked::open(&self.0, true).unwrap().unwrap()
        }
        fn seq(&self) -> Vec<u64> {
            self.open()
                .list()
                .unwrap()
                .into_iter()
                .map(|s| s.seq)
                .collect()
        }
    }
    impl Drop for Base {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    fn local_data(n: u32) -> Parts {
        [
            format!("v=1 event={n}\n").into_bytes(),
            b"evt\n".to_vec(),
            b"nav\n".to_vec(),
            b"detail\n".to_vec(),
            b"session\n".to_vec(),
        ]
    }

    fn read_member(m: &Member, slots: &[Slot], scratch: &mut [u8]) -> io::Result<Vec<u8>> {
        let mut data = Vec::new();
        m.incident
            .as_ref()
            .unwrap()
            .write_to(slots, m, scratch, &mut data)?;
        Ok(data)
    }

    #[test]
    fn audio_timeline_only_includes_verified_incidents() {
        let base = Base::new();
        let mut data = local_data(1);
        data[4] = b"06-02 10:00:00.100 sess v=1 proto=cp ev=audio why=wait_status a=-6709 b=102 c=1 w=-\n".to_vec();
        base.open().publish(&data).unwrap();
        let mut exp = Export::new().unwrap();
        stage(&base.0, &mut exp).unwrap();
        assert!(exp.timeline.render().unwrap().contains("! cp_wait_6709"));
        let slot = base.open().slot(0).unwrap().unwrap();
        let mut content = fs::read(base.open().dir.join(name(0))).unwrap();
        let last = content.last_mut().unwrap();
        *last ^= 1;
        drop(slot);
        fs::write(base.open().dir.join(name(0)), content).unwrap();
        let mut exp = Export::new().unwrap();
        stage(&base.0, &mut exp).unwrap();
        assert!(exp.timeline.render().is_none());
        assert_eq!(exp.unsafe_files, 1);
    }

    #[test]
    fn twenty_committed_slots_rotate_across_reopens_and_reject_incomplete_replacements() {
        let base = Base::new();
        for i in 1..=47 {
            base.open().publish(&local_data(i)).unwrap();
            let list = base.seq();
            assert_eq!(
                list,
                ((i.saturating_sub(19).max(1) as u64)..=u64::from(i)).collect::<Vec<_>>()
            );
        }
        let d = directory(&base.0);
        assert_eq!(fs::read_dir(&d).unwrap().count(), 20);
        assert_eq!(fs::metadata(&d).unwrap().mode() & 0o777, 0o700);
        assert_eq!(fs::metadata(d.join(name(0))).unwrap().mode() & 0o777, 0o600);
        let mut oversized = local_data(48);
        oversized[3] = vec![0; BUDGET as usize];
        assert!(base.open().publish(&oversized).is_err());
        assert_eq!(base.seq(), (28..=47).collect::<Vec<_>>());
        assert!(!d.join(TEMP).exists());
        fs::write(d.join(TEMP), b"interrupted").unwrap();
        base.open().publish(&local_data(48)).unwrap();
        assert_eq!(base.seq(), (29..=48).collect::<Vec<_>>());
        assert!(!d.join(TEMP).exists());
        for s in base.open().list().unwrap() {
            let mut buf = vec![0; CHUNK];
            let members = s
                .members(s.seq, 0, &mut buf, &mut super::super::audio::Timeline::default())
                .unwrap();
            for (m, want) in members.iter().zip(local_data(s.seq as u32)) {
                assert_eq!(
                    read_member(m, std::slice::from_ref(&s), &mut buf).unwrap(),
                    want
                );
            }
        }
    }

    #[test]
    fn followup_keeps_old_usb_snapshot_consistent_and_uses_no_extra_slot() {
        let base = Base::new();
        let mut data = local_data(7);
        data[2] = vec![b'x'; CHUNK * 3 + 17];
        data[3].clear();
        let first = base.open().publish(&data).unwrap();
        let mut before = Export::new().unwrap();
        stage(&base.0, &mut before).unwrap();
        let tail = "post_complete=1\npost.aa_connected=1,22,22,0\n";
        first.update(&base.open(), tail).unwrap();
        assert_eq!(base.seq(), [1]);
        let mut after = Export::new().unwrap();
        stage(&base.0, &mut after).unwrap();
        let mut buf = vec![0; CHUNK];
        for (i, expected) in data.iter_mut().enumerate() {
            assert_eq!(
                read_member(&before.files[i], &before.incidents, &mut buf).unwrap(),
                *expected
            );
            if i == 0 {
                expected.extend_from_slice(tail.as_bytes());
            }
            assert_eq!(
                read_member(&after.files[i], &after.incidents, &mut buf).unwrap(),
                *expected
            );
        }
        assert_eq!(reclaim(&base.0, &before.incidents), 1);
        assert_eq!(base.seq(), [1]);
        assert_eq!(reclaim(&base.0, &after.incidents), 0);
        assert!(base.seq().is_empty());
    }

    #[test]
    fn late_or_oversize_summary_never_resurrects_or_replaces_another_incident() {
        let base = Base::new();
        let first = base.open().publish(&local_data(1)).unwrap();
        let snapshot = base.open().list().unwrap();
        assert_eq!(reclaim(&base.0, &snapshot), 0);
        let second = base.open().publish(&local_data(2)).unwrap();
        assert_eq!(first.seq, second.seq);
        assert_eq!(first.index, second.index);
        let path = base.open().dir.join(name(second.index));
        let original = fs::read(&path).unwrap();
        first.update(&base.open(), "post_complete=1\n").unwrap();
        assert_eq!(fs::read(&path).unwrap(), original);
        assert!(second
            .update(&base.open(), &"x".repeat(BUDGET as usize))
            .is_err());
        assert_eq!(fs::read(&path).unwrap(), original);
        let third = base.open().publish(&local_data(3)).unwrap();
        let snapshot = base.open().list().unwrap();
        assert_eq!(reclaim(&base.0, &snapshot), 0);
        third.update(&base.open(), "post_complete=1\n").unwrap();
        assert!(base.seq().is_empty());
    }

    #[test]
    fn immutable_export_reclaims_only_snapshotted_files_even_with_slot_reuse() {
        let base = Base::new();
        for i in 1..=20 {
            base.open().publish(&local_data(i)).unwrap();
        }
        let mut exp = Export::new().unwrap();
        stage(&base.0, &mut exp).unwrap();
        assert_eq!(exp.files.len(), 100);
        assert_eq!(exp.stage.metadata().unwrap().len(), 0);
        assert!(exp
            .files
            .iter()
            .all(|m| safe_label(&m.relative) && m.source.is_none()));
        assert!(!safe_label(Path::new(
            "incidents/i00000000000000000004/private.txt"
        )));
        assert!(!safe_label(Path::new(
            "incidents/i00000000000000000004/../sessions.txt"
        )));
        assert_eq!(base.seq(), (1..=20).collect::<Vec<_>>());
        base.open().publish(&local_data(21)).unwrap();
        let mut buf = vec![0; CHUNK];
        for (index, m) in exp.files.iter().enumerate() {
            let expected = local_data((index / NAMES.len()) as u32 + 1);
            assert_eq!(
                read_member(m, &exp.incidents, &mut buf).unwrap(),
                expected[index % NAMES.len()]
            );
        }
        // A failed USB write never calls reclaim. A retry sees the newer file.
        assert_eq!(base.seq(), (2..=21).collect::<Vec<_>>());
        exp.check_sources().unwrap();
        assert_eq!(reclaim(&base.0, &exp.incidents), 1);
        assert_eq!(base.seq(), [21]);
        let mut next = Export::new().unwrap();
        stage(&base.0, &mut next).unwrap();
        assert_eq!(next.incidents.len(), 1);
        assert_eq!(reclaim(&base.0, &next.incidents), 0);
        assert!(base.seq().is_empty());
    }

    #[test]
    fn a_downgrade_that_repeats_a_sequence_keeps_every_record_exportable() {
        let base = Base::new();
        for i in 1..=12 {
            base.open().publish(&local_data(i)).unwrap();
        }
        // A version with ten slots replaces slot 0 and numbers on from slot 9.
        let dir = directory(&base.0);
        fs::copy(dir.join(name(10)), dir.join(name(0))).unwrap();
        assert_eq!(base.seq(), [2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 11, 12]);
        let mut exp = Export::new().unwrap();
        stage(&base.0, &mut exp).unwrap();
        assert_eq!((exp.incidents.len(), exp.unsafe_files), (12, 0));
        let names: Vec<_> = exp.files.iter().step_by(NAMES.len()).map(|m| m.relative.clone()).collect();
        let want = |n| PathBuf::from(format!("incidents/i{n:020}/incident.meta"));
        assert_eq!(names, (2..=13).map(want).collect::<Vec<_>>());
        assert_eq!(reclaim(&base.0, &exp.incidents), 0);
        assert!(base.seq().is_empty());
    }

    #[test]
    fn old_and_new_capsules_share_rotation_and_verify_in_their_own_format() {
        let base = Base::new();
        let mut old = LEGACY.to_vec();
        old.extend(7u64.to_le_bytes());
        old.extend((!7u64).to_le_bytes());
        for part in local_data(7) {
            old.extend((part.len() as u32).to_le_bytes());
            old.extend(part);
        }
        let mut sum = Sha256::new();
        sum.update(&old);
        old.extend(sum.finish());
        let file = base.open().dir.join(name(0));
        OpenOptions::new()
            .create_new(true)
            .mode(0o600)
            .write(true)
            .open(&file)
            .unwrap()
            .write_all(&old)
            .unwrap();
        base.open().publish(&local_data(8)).unwrap();
        let mut export = Export::new().unwrap();
        stage(&base.0, &mut export).unwrap();
        assert_eq!(export.files.len(), 10);
        assert_eq!(base.seq(), [7, 8]);
        let mut buf = vec![0; CHUNK];
        for (i, m) in export.files.iter().enumerate() {
            assert_eq!(
                read_member(m, &export.incidents, &mut buf).unwrap(),
                local_data(7 + (i / 5) as u32)[i % 5]
            );
        }
        // Changing a format marker cannot select a different checksum.
        old[..8].copy_from_slice(MAGIC);
        fs::write(file, old).unwrap();
        let mut retry = Export::new().unwrap();
        stage(&base.0, &mut retry).unwrap();
        assert_eq!(retry.unsafe_files, 1);
        assert_eq!(retry.incidents.len(), 1);
        assert_eq!(retry.incidents[0].seq, 8);
    }

    #[test]
    fn only_an_intact_current_header_counts_as_a_lost_link() {
        let base = Base::new();
        let dir = directory(&base.0);
        assert_eq!(kinds(&dir), (0, 0, 0));
        let mut link = local_data(1);
        link[0] = [LINK, "component=aa\nsignal=ping\n"].concat().into_bytes();
        base.open().publish(&link).unwrap();
        assert_eq!(kinds(&dir), (1, 1, 0));
        let image = fs::read(dir.join(name(0))).unwrap();
        // The summary added 15 s later does not change the kind.
        let slot = base.open().publish(&link).unwrap();
        slot.update(&base.open(), "post_complete=1\npost.wifi_peer_up=1,2771,2771,0\n").unwrap();
        assert_eq!(kinds(&dir), (2, 2, 0));
        let put = |i: usize, data: &[u8]| fs::write(dir.join(name(i)), data).unwrap();
        put(2, &[LEGACY.as_slice(), &image[8..]].concat());
        put(3, &image[..60]);
        put(4, b"");
        let at = image.windows(4).position(|w| w == b"ping").unwrap();
        put(5, &[&image[..at], b"pong", &image[at + 4..]].concat());
        assert_eq!(kinds(&dir), (6, 2, 0));
        symlink(dir.join(name(0)), dir.join(name(6))).unwrap();
        assert_eq!(kinds(&dir), (6, 2, 0));
    }

    #[test]
    fn a_lost_link_with_the_only_trace_of_an_error_is_an_error() {
        let base = Base::new();
        let dir = directory(&base.0);
        let add = |meta: &[u8], tail: &str| {
            let mut parts = local_data(1);
            parts[0] = meta.to_vec();
            let slot = base.open().publish(&parts).unwrap();
            slot.update(&base.open(), tail).unwrap();
        };
        // 1.0.3-r4 kept a codec error inside the record of the lost link.
        add(LINK.as_bytes(), "post_complete=1\npost.aa_ping_timeout=1,9,9,0\npost.aa_codec_failure=1,2000,2000,0\n");
        assert_eq!(kinds(&dir), (1, 0, 0));
        // Ordinary signals, also those of an earlier minute, are no error.
        add(LINK.as_bytes(), "pre.codec_stop=1,9,9,0\npost.codec_stop=1,9,9,0\npost.tcp_listen=1,9,9,0\n");
        assert_eq!(kinds(&dir), (2, 1, 0));
        // With a record of its own, the error is not counted twice.
        add(b"incident_version=1\ncause=aa_codec_failure\n", "post_complete=1\n");
        assert_eq!(kinds(&dir), (3, 2, 0));
    }

    #[test]
    fn transport_failures_are_distinct_from_screen_and_session_errors() {
        let base = Base::new();
        let dir = directory(&base.0);
        let add = |header: &str, tail: &str| {
            let mut parts = local_data(1);
            parts[0] = header.as_bytes().to_vec();
            let ticket = base.open().publish(&parts).unwrap();
            ticket.update(&base.open(), tail).unwrap();
        };
        for _ in 0..6 {
            add(CP_LINK, "post_complete=1\npost.cp_screen_start=1,1200,1200,0\n");
        }
        assert_eq!(kinds(&dir), (6, 6, 6));
        add(LINK, "post_complete=1\n");
        assert_eq!(kinds(&dir), (7, 7, 6));
        add(CP_LINK, "post_complete=1\npost.cp_screen_timeout=1,100,100,0\n");
        assert_eq!(kinds(&dir), (8, 7, 6));
        add("incident_version=1\ncause=cp_session_failed\n", "post_complete=1\n");
        add("incident_version=1\ncause=cp_transport_failed\n", "post_complete=1\n");
        assert_eq!(kinds(&dir), (10, 8, 7));
    }

    #[test]
    fn a_full_store_gives_up_a_lost_link_before_any_error() {
        let base = Base::new();
        let add = |link: bool| {
            let mut parts = local_data(1);
            if link {
                parts[0] = LINK.into();
            }
            base.open().publish(&parts).unwrap();
        };
        for i in 1..=20 {
            add(i == 2 || i == 3);
        }
        for (link, gone) in [(true, 2), (false, 3), (false, 21), (false, 1), (true, 4)] {
            add(link);
            assert!(!base.seq().contains(&gone), "{gone}");
            assert_eq!(base.seq().len(), 20);
        }
        assert_eq!(base.seq(), (5..=20).chain(22..=25).collect::<Vec<_>>());
        // A slot without a readable header still goes first.
        let slot = base.open().list().unwrap().remove(4).index;
        fs::write(directory(&base.0).join(name(slot)), b"cut").unwrap();
        add(false);
        assert_eq!(base.seq(), (5..=8).chain(10..=20).chain(22..=26).collect::<Vec<_>>());
    }

    #[test]
    fn checksum_change_between_collection_and_write_is_rejected() {
        let base = Base::new();
        let mut parts = local_data(7);
        parts[1].clear();
        parts[2] = vec![b'x'; 1024 * 1024 + 17];
        base.open().publish(&parts).unwrap();
        let mut exp = Export::new().unwrap();
        stage(&base.0, &mut exp).unwrap();
        let mut scratch = vec![1; CHUNK];
        for (m, raw) in exp.files.iter().zip(&parts) {
            assert_eq!(&read_member(m, &exp.incidents, &mut scratch).unwrap(), raw);
        }
        let m = &exp.files[2];
        let span = m.incident.as_ref().unwrap();
        let f = OpenOptions::new()
            .write(true)
            .open(directory(&base.0).join(name(0)))
            .unwrap();
        f.write_all_at(b"y", span.offset + m.len - 1).unwrap();
        assert_eq!(
            read_member(m, &exp.incidents, &mut scratch)
                .unwrap_err()
                .kind(),
            io::ErrorKind::InvalidData
        );
        f.set_len(span.offset).unwrap();
        assert_eq!(
            read_member(m, &exp.incidents, &mut scratch)
                .unwrap_err()
                .kind(),
            io::ErrorKind::UnexpectedEof
        );
        assert_eq!(base.seq(), [1]);
    }

    #[test]
    fn symlinks_and_extra_links_do_not_admit_unrelated_content_or_deletion() {
        let base = Base::new();
        let other = Base::new();
        let dir = directory(&base.0);
        symlink(&other.0, &dir).unwrap();
        assert!(Locked::open(&base.0, true).is_err());
        assert!(erase(&base.0).is_err());
        fs::remove_file(&dir).unwrap();
        base.open().publish(&local_data(1)).unwrap();
        let src = other.0.join("private");
        fs::write(&src, b"not an incident").unwrap();
        let dest = dir.join(name(1));
        symlink(&src, &dest).unwrap();
        assert!(erase(&base.0).is_err());
        assert!(stage(&base.0, &mut Export::new().unwrap()).is_err());
        fs::remove_file(&dest).unwrap();
        fs::hard_link(&src, &dest).unwrap();
        assert!(base.open().publish(&local_data(2)).is_err());
        assert!(erase(&base.0).is_err());
        fs::remove_file(&dest).unwrap();
        symlink(&src, dir.join(TEMP)).unwrap();
        assert!(base.open().publish(&local_data(2)).is_err());
        fs::remove_file(dir.join(TEMP)).unwrap();
        erase(&base.0).unwrap();
        assert_eq!(fs::read(src).unwrap(), b"not an incident");
        assert!(base.seq().is_empty());
    }

    #[test]
    fn corrupted_image_never_reaches_usb_and_valid_siblings_survive() {
        let base = Base::new();
        for i in 1..=3 {
            base.open().publish(&local_data(i)).unwrap();
        }
        let path = directory(&base.0).join(name(1));
        let mut data = fs::read(&path).unwrap();
        data[33] ^= 1;
        fs::write(&path, data).unwrap();
        let mut exp = Export::new().unwrap();
        stage(&base.0, &mut exp).unwrap();
        assert_eq!(exp.unsafe_files, 1);
        assert_eq!(
            exp.incidents.iter().map(|s| s.seq).collect::<Vec<_>>(),
            [1, 3]
        );
        assert_eq!(reclaim(&base.0, &exp.incidents), 0);
        assert_eq!(base.seq(), [2]);
        erase(&base.0).unwrap();
        assert!(base.seq().is_empty());
    }

    #[test]
    fn no_raw_private_row_in_the_internal_container_or_usb_members() {
        let b = Base::new();
        let raw=b"12-10 09:00:00.100 100 101 I Foo: dial 010-9988-7766\n12-10 09:00:00.200 100 101 I DanpungNav: road=123:Sample 45\n12-10 09:00:00.400 1 2 I Foo: 13:24:59:A4:B3:C2\n";
        let parts = prepare(
            "v=1 event=4\n".to_owned(),
            crate::logd::Rows {
                events: raw.to_vec(),
                nav: raw.to_vec(),
                detail: raw.to_vec(),
                sessions: raw.to_vec(),
                dropped: 0,
                rate_dropped: 0,
            },
        )
        .unwrap();
        b.open().publish(&parts).unwrap();
        let bytes = fs::read(directory(&b.0).join(name(0))).unwrap();
        for private in ["010-9988-7766", "13:24:59:A4:B3:C2", "Sample"] {
            assert!(
                !bytes
                    .windows(private.len())
                    .any(|w| w == private.as_bytes()),
                "{private}"
            );
        }
        let mut exp = Export::new().unwrap();
        stage(&b.0, &mut exp).unwrap();
        assert_eq!(exp.files.len(), 5);
        assert_eq!(exp.unsafe_files, 0);
    }
}
