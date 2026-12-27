// SPDX-License-Identifier: GPL-3.0-or-later
//! Receiver-owned transactions. Each Java caller holds its existing
//! monitor and passes a copy of the numeric state. No receiver is retained.
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, JniEnv, JniLocalFrameGuard};

pub(super) unsafe extern "system" fn native_projection(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    input: *mut c_void,
    bytes: *mut c_void,
    now: i64,
    aux: i64,
) -> i32 {
    // SAFETY: nativeProjection has an int[] in this position. It is only
    // accessed within the local frame of the calling VM thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_words(&env, input) }) else {
        return -1;
    };
    let mut scratch = [MaybeUninit::uninit(); 160];
    let Ok(words) = array.read_all(&mut scratch) else {
        return -1;
    };
    let body = if bytes.is_null() {
        None
    } else {
        // SAFETY: the optional third argument is a byte[] borrowed for
        // this invocation. The local frame also covers this second array.
        let Ok(body) = (unsafe { ByteArray::open(&env, bytes) }) else {
            return -1;
        };
        Some(body)
    };
    let answer = match op {
        1..=18 | 50 | 56 => super::guidance::dispatch(op, words, now, aux),
        30..=49 | 51 => super::panel::dispatch(op, words, now, aux),
        20..=25 => super::nav_session::dispatch(op, words, now, aux),
        0x70..=0x7c => super::envelope::dispatch(op, words, body.as_ref(), now, aux),
        60..=69 => super::turn_history::dispatch(op, words, now, aux),
        80..=84 => super::touch::dispatch(op, words, now, aux),
        _ => None,
    };
    let Some(result) = answer else { return -1 };
    if !matches!(op,1..=9 | 11..=13 | 15..=18 | 56 | 0x7b) && array.write(0, words).is_err() {
        return -1;
    }
    result
}
