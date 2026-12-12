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
    base: NonNull<u8>,
    size: usize,
}
// 매핑 수명은 Area에 귀속된다. init이 갱신하는 필드는 원자적으로만 읽는다.
unsafe impl Send for Area {}
unsafe impl Sync for Area {}
fn corrupt() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

impl Drop for Area {
    fn drop(&mut self) {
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
        let mapped = unsafe { mmap(std::ptr::null_mut(), size, 1, 1, file.as_raw_fd(), 0) };
        if mapped as isize == -1 {
            return Err(io::Error::last_os_error());
        }
        let area = Self {
            base: NonNull::new(mapped.cast()).ok_or_else(corrupt)?,
            size,
        };
        if area.word(8)? != 0x504f5250 || area.word(12)? != 0xfc6ed0ab {
            return Err(corrupt());
        }
        Ok(area)
    }
    fn word(&self, index: usize) -> io::Result<u32> {
        if index & 3 != 0 || index > self.size - 4 {
            return Err(corrupt());
        }
        Ok(unsafe { (*self.base.as_ptr().add(index).cast::<AtomicU32>()).load(Ordering::Acquire) })
    }
    fn byte(&self, index: usize) -> u8 {
        debug_assert!(index < self.size);
        unsafe { (*self.base.as_ptr().add(index).cast::<AtomicU8>()).load(Ordering::Relaxed) }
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
                let len = self.byte(node) as usize;
                self.object(link, 21 + len)?;
                let order = token.len().cmp(&len).then_with(|| {
                    token
                        .bytes()
                        .cmp((0..len).map(|i| self.byte(node + 20 + i)))
                });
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
        if !name
            .bytes()
            .enumerate()
            .all(|(i, b)| self.byte(info + 132 + i) == b)
            || self.byte(info + 132 + name.len()) != 0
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
                let value: Vec<_> = (0..len).map(|i| self.byte(info + 4 + i)).collect();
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
