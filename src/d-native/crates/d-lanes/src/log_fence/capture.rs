// SPDX-License-Identifier: GPL-3.0-or-later
//! Replace per-frame hex strings with the same bounded binary comparisons.
//! No bytes or pointers are held by Rust after a call. The app owns one
//! journal per source and caller and clears it with the log generation.
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, IntArray, JniEnv};

const PREFIX: usize = 256;
const SLOT: usize = 1 + PREFIX / 4;
const WORDS: usize = 7 + SLOT * 2;

// Length -1 means null, 257 means the old ellipsis. The prefix is exact,
// including trailing zeroes. Shrinking a frame erases unused words.
fn update(slot: &mut [i32; SLOT], frame: Option<&[u8]>) -> Option<bool> {
    let len = frame.map_or(-1, |b| b.len().min(PREFIX + 1) as i32);
    let (old, tail) = slot.split_first_mut()?;
    let mut same = *old == len;
    *old = len;
    let mut bytes = frame
        .unwrap_or_default()
        .iter()
        .copied()
        .chain(core::iter::repeat(0));
    for word in tail {
        let next = i32::from_le_bytes([bytes.next()?, bytes.next()?, bytes.next()?, bytes.next()?]);
        same &= *word == next;
        *word = next;
    }
    Some(same)
}

unsafe fn observe(env: &JniEnv, frame: *mut c_void, slot: &mut [i32; SLOT]) -> Option<bool> {
    if frame.is_null() {
        return update(slot, None);
    }
    let mut scratch = [MaybeUninit::uninit(); PREFIX + 1];
    // SAFETY: the registered parameter is the current call's byte[].
    let frame = unsafe { ByteArray::open(env, frame) }.ok()?;
    update(slot, Some(frame.read_prefix(&mut scratch).ok()?))
}

pub(crate) unsafe extern "system" fn native_capture(
    env: JniEnv,
    _: *mut c_void,
    first: *mut c_void,
    second: *mut c_void,
    words: *mut c_void,
) -> i32 {
    let run = || {
        let mut scratch = [MaybeUninit::uninit(); WORDS];
        // SAFETY: the same bridge registers an int[] after two optional byte arrays.
        let array = unsafe { IntArray::open(&env, words) }.ok()?;
        let data = array.read_all(&mut scratch).ok()?;
        let (counts, keys) = data.split_first_chunk_mut::<7>()?;
        let (a, b) = keys.split_first_chunk_mut::<SLOT>()?;
        let b = b.first_chunk_mut::<SLOT>()?;
        let (mode, extra) = (counts[5], counts[6]);
        if !matches!(extra, 0 | 1) {
            return None;
        }
        // SAFETY: both arrays are read-only. Do not publish a partial key.
        let same = unsafe { observe(&env, first, a)? & observe(&env, second, b)? };
        let verdict = super::repeat(
            counts.get_mut(..5)?,
            i64::from(mode),
            i64::from(same && extra == 1),
        )?;
        let changed = if same { data.get(..5)? } else { data };
        array.write(0, changed).ok()?;
        Some(verdict)
    };
    run().unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_prefix_and_ellipsis_do_not_retain_old_tails() {
        let mut slot = [0; SLOT];
        assert_eq!(update(&mut slot, None), Some(false));
        assert_eq!(update(&mut slot, None), Some(true));
        let mut frame = [255; 513];
        for len in 0..=frame.len() {
            assert_eq!(update(&mut slot, Some(&frame[..len])), Some(len > 257));
            assert_eq!(update(&mut slot, Some(&frame[..len])), Some(true));
        }
        for i in 0..frame.len() {
            frame[i] ^= 1;
            assert_eq!(update(&mut slot, Some(&frame)), Some(i >= 256));
        }
        assert_eq!(update(&mut slot, Some(&[1, 2, 3])), Some(false));
        assert_eq!(slot[1], 0x030201);
        assert!(slot[2..].iter().all(|v| *v == 0));
        assert_eq!(update(&mut slot, None), Some(false));
        assert!(slot[1..].iter().all(|v| *v == 0));
    }
}
