// SPDX-License-Identifier: GPL-3.0-or-later
//! Optional detail for the Java object adapter. The ordinary TBT observer
//! emits only Summary, with no heap allocation and no text in its output.
//! Strings are checked UTF-8 slices into the original Java byte array. No
//! pointer or packet storage survives the JNI call.
use super::{decode, MAX_BYTES, MAX_FIELDS};
use core::{ffi::c_void, mem::MaybeUninit, ptr};
use d_kitkat_rt::{
    jni::{ByteArray, JniEnv, JniLocalFrameGuard},
    FallibleVec,
};

// Each direction costs two words, each lane one. The fixed overhead is
// at most fourteen words per step, six per destination and two for the header.
const MAX_WORDS: usize = 2 * MAX_FIELDS + 64 * 14 + 16 * 8 + 8;

pub(super) struct Fields {
    start: usize,
    data: Option<FallibleVec<i32>>,
}

impl Fields {
    #[cfg(any(target_os = "android", test))]
    pub fn summary() -> Self {
        Self {
            start: 0,
            data: None,
        }
    }

    fn collect(body: &[u8]) -> Option<Self> {
        Some(Self {
            start: body.as_ptr() as usize,
            data: Some(FallibleVec::try_with_capacity(32).ok()?),
        })
    }
    pub fn mark(&self) -> usize {
        self.data.as_ref().map_or(0, FallibleVec::len)
    }
    pub fn push(&mut self, values: &[i32]) -> Option<()> {
        if let Some(data) = &mut self.data {
            if data.len().checked_add(values.len())? > MAX_WORDS {
                return None;
            }
            data.try_extend_from_slice(values).ok()?;
        }
        Some(())
    }
    pub fn fill(&mut self, at: usize, values: &[i32]) -> Option<()> {
        if let Some(data) = &mut self.data {
            let slots = data
                .as_mut_slice()
                .get_mut(at..at.checked_add(values.len())?)?;
            for (dst, src) in slots.iter_mut().zip(values) {
                *dst = *src;
            }
        }
        Some(())
    }
    pub fn rewind(&mut self, at: usize) {
        if let Some(data) = &mut self.data {
            while data.len() > at {
                data.pop();
            }
        }
    }
    pub fn span(&self, bytes: &[u8]) -> Option<i32> {
        if self.data.is_none() {
            return Some(-1);
        }
        let start = (bytes.as_ptr() as usize).checked_sub(self.start)?;
        if start.checked_add(bytes.len())? > MAX_BYTES {
            return None;
        }
        Some(((start as i32) << 16) | (bytes.len() as i32))
    }
}

pub(super) fn parse_words(kind: i32, body: &[u8]) -> Option<FallibleVec<i32>> {
    let mut fields = Fields::collect(body)?;
    decode(kind, body, &mut fields)?;
    fields.data
}

#[inline(never)]
fn read<const N: usize>(kind: i32, packet: ByteArray<'_>) -> Option<FallibleVec<i32>> {
    let mut scratch = [MaybeUninit::uninit(); N];
    let raw = packet.read_all(&mut scratch).ok()?;
    let mut words = parse_words(kind, raw)?;
    if kind == 0x8006 {
        super::identity::append(&mut words, raw)?;
    }
    Some(words)
}

pub(crate) unsafe extern "system" fn native_navigation(
    env: JniEnv,
    _: *mut c_void,
    kind: i32,
    body: *mut c_void,
) -> *mut c_void {
    let result = || {
        // SAFETY: the registered signature supplies a live byte[] on this thread.
        let (guard, packet) = unsafe { JniLocalFrameGuard::with_bytes(&env, body) }.ok()?;
        let fields = if packet.length() <= 1024 {
            read::<1024>(kind, packet)?
        } else {
            read::<MAX_BYTES>(kind, packet)?
        };
        guard.return_words(fields.as_slice()).ok()
    };
    result().unwrap_or(ptr::null_mut())
}
