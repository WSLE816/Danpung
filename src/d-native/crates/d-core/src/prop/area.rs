// SPDX-License-Identifier: GPL-3.0-or-later
//! V039 Bionic의 읽기 전용 공유 트라이. 모든 오프셋은 data[] 기준이다.
use std::{
    cmp::Ordering as Cmp,
    ffi::c_void,
    fs::File,
    io,
    os::fd::AsRawFd,
    ptr::NonNull,
    sync::atomic::{fence, AtomicU32, AtomicU8, Ordering},
    time::{Duration, Instant},
};

const HEADER: usize = 128;
extern "C" {
    fn mmap(
        addr: *mut c_void,
        len: usize,
        prot: i32,
        flags: i32,
        fd: i32,
        offset: i64,
    ) -> *mut c_void;
    fn munmap(addr: *mut c_void, len: usize) -> i32;
}
pub(super) struct Area {
    base: NonNull<AtomicU32>,
    size: usize,
}
// SAFETY: moving Area transfers the only munmap obligation. The property
// service owns the fixed-size backing region, independently of the reader.
unsafe impl Send for Area {}
// SAFETY: access is shared, read-only and atomic. No public method returns a
// reference into the property service's region. Drop requires exclusive access.
unsafe impl Sync for Area {}
fn corrupt() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

impl Drop for Area {
    fn drop(&mut self) {
        // SAFETY: this is exactly the address and extent returned by mmap.
        unsafe {
            munmap(self.base.as_ptr().cast(), self.size);
        }
    }
}
impl Area {
    pub(super) fn open(file: &File) -> io::Result<Self> {
        let n = file.metadata()?.len();
        if !(148..=16 * 1024 * 1024).contains(&n) {
            return Err(corrupt());
        }
        let size = n as usize;
        // SAFETY: the caller opens the fixed-size KitKat property area, which
        // init updates in place without truncation. Use PROT_READ with MAP_SHARED.
        let mapped = unsafe { mmap(std::ptr::null_mut(), size, 1, 1, file.as_raw_fd(), 0) };
        if mapped.addr() == usize::MAX {
            return Err(io::Error::last_os_error());
        }
        let Some(base) = NonNull::new(mapped.cast::<AtomicU32>()) else {
            // SAFETY: mmap succeeded at address zero. It must be unmapped even
            // though Rust cannot use a null pointer for a shared reference.
            unsafe { munmap(mapped, size) };
            return Err(corrupt());
        };
        let area = Self { base, size };
        if !base.is_aligned() || area.word(8)? != 0x504f5250 || area.word(12)? != 0xfc6ed0ab {
            return Err(corrupt());
        }
        Ok(area)
    }
    fn word(&self, index: usize) -> io::Result<u32> {
        if index & 3 != 0 || index > self.size - 4 {
            return Err(corrupt());
        }
        // SAFETY: base is aligned and the full word lies in the mapping. Rust
        // guarantees Relaxed loads of at most 4 bytes on read-only ARM memory.
        // Pair the load with a fence instead of asking LLVM for an Acquire load.
        // https://doc.rust-lang.org/core/sync/atomic/#atomic-accesses-to-read-only-memory
        let word = unsafe { self.base.add(index / 4).as_ref().load(Ordering::Relaxed) };
        fence(Ordering::Acquire);
        Ok(word)
    }

    fn bytes(&self, index: usize, length: usize) -> io::Result<impl Iterator<Item = u8> + '_> {
        if index.checked_add(length).is_none_or(|end| end > self.size) {
            return Err(corrupt());
        }
        // SAFETY: the full range is bounded above and borrowed only for the
        // lifetime of this mapping. The iterator exposes read-only atomic loads.
        let cells = unsafe {
            std::slice::from_raw_parts(self.base.cast::<AtomicU8>().as_ptr().add(index), length)
        };
        Ok(cells.iter().map(|cell| cell.load(Ordering::Relaxed)))
    }
    fn object(&self, offset: u32, bytes: usize) -> io::Result<usize> {
        let used = self.word(0)? as usize;
        let offset = offset as usize;
        if used > self.size - HEADER
            || offset & 3 != 0
            || offset.checked_add(bytes).is_none_or(|end| end > used)
        {
            return Err(corrupt());
        }
        Ok(HEADER + offset)
    }
    pub(super) fn get(&self, name: &str) -> io::Result<String> {
        let mut node = self.object(0, 20)?;
        for token in name.split('.') {
            let mut link = self.word(node + 16)?;
            // 정상 트라이는 순환하지 않는다. 손상된 이미지가 무한 대기하게 하지 않는다.
            let mut remaining = self.size / 20;
            loop {
                if link == 0 {
                    return Ok(String::new());
                }
                if remaining == 0 {
                    return Err(corrupt());
                }
                remaining -= 1;
                node = self.object(link, 20)?;
                let len = self.bytes(node, 1)?.next().ok_or_else(corrupt)? as usize;
                self.object(link, 21 + len)?;
                let name_bytes = self.bytes(node + 20, len)?;
                let order = token
                    .len()
                    .cmp(&len)
                    .then_with(|| token.bytes().cmp(name_bytes));
                match order {
                    Cmp::Equal => break,
                    Cmp::Less => link = self.word(node + 8)?,
                    Cmp::Greater => link = self.word(node + 12)?,
                }
            }
        }
        let link = self.word(node + 4)?;
        if link == 0 {
            return Ok(String::new());
        }
        let info = self.object(link, 133 + name.len())?;
        if !self
            .bytes(info + 132, name.len() + 1)?
            .eq(name.bytes().chain([0]))
        {
            return Err(corrupt());
        }
        let deadline = Instant::now() + Duration::from_millis(20);
        loop {
            let before = self.word(info)?;
            if before & 1 == 0 {
                let len = (before >> 24) as usize;
                if len >= 128 {
                    return Err(corrupt());
                }
                let value: Vec<_> = self.bytes(info + 4, len)?.collect();
                fence(Ordering::Acquire);
                if self.word(info)? == before {
                    return String::from_utf8(value).map_err(|_| corrupt());
                }
            }
            if Instant::now() >= deadline {
                return Err(io::ErrorKind::TimedOut.into());
            }
            std::thread::yield_now();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{fs, io::Write, os::unix::fs::FileExt};

    #[test]
    fn read_only_area_boundaries_and_service_updates() -> io::Result<()> {
        let file = std::env::temp_dir().join(format!("dp-test-area-{}", std::process::id()));
        let mut service = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&file)?;
        let reader = File::open(&file)?;
        fs::remove_file(file)?;
        let mut raw = [0; HEADER + 192];
        raw[..4].copy_from_slice(&192u32.to_le_bytes());
        raw[8..12].copy_from_slice(&0x504f5250u32.to_le_bytes());
        raw[12..16].copy_from_slice(&0xfc6ed0abu32.to_le_bytes());
        raw[HEADER + 16..HEADER + 20].copy_from_slice(&20u32.to_le_bytes());
        let node = HEADER + 20;
        raw[node] = 3;
        raw[node + 4..node + 8].copy_from_slice(&44u32.to_le_bytes());
        raw[node + 20..node + 23].copy_from_slice(b"abc");
        let info = HEADER + 44;
        raw[info + 3] = 3;
        raw[info + 4..info + 7].copy_from_slice(b"old");
        raw[info + 132..info + 135].copy_from_slice(b"abc");
        service.write_all(&raw)?;
        let area = Area::open(&reader)?;
        assert_eq!(area.get("abc")?, "old");
        assert_eq!(area.get("xyz")?, "");
        assert_eq!(area.word(raw.len() - 4)?, 0);
        assert!(area.word(1).is_err() && area.word(raw.len()).is_err());
        assert!(area.bytes(usize::MAX, 1).is_err());
        assert!(area.bytes(raw.len(), 1).is_err());
        assert_eq!(area.bytes(raw.len(), 0)?.count(), 0);

        // The writer is a second descriptor. The reader never requests write permissions.
        service.write_all_at(b"new", (info + 4) as u64)?;
        service.write_all_at(&[2, 0, 0, 3], info as u64)?;
        assert_eq!(area.get("abc")?, "new");
        service.write_all_at(&[2, 0, 0, 128], info as u64)?;
        assert_eq!(
            area.get("abc").unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
        service.write_all_at(&[1, 0, 0, 3], info as u64)?;
        assert_eq!(area.get("abc").unwrap_err().kind(), io::ErrorKind::TimedOut);
        for invalid in [1u32, 20, 188, u32::MAX] {
            service.write_all_at(&invalid.to_le_bytes(), (node + 4) as u64)?;
            assert!(area.get("abc").is_err());
        }
        Ok(())
    }
}
