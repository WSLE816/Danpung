// SPDX-License-Identifier: GPL-3.0-or-later
//! Phone-frame JNI. Each call copies bounded primitive data and commits
//! a finished output once. No Java object survives a call.
use crate::lanes::{self, cp_blob, legacy};
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, IntArray, JniEnv};

pub(crate) unsafe extern "system" fn lane_data(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    value: i32,
    src: *mut c_void,
    out: *mut c_void,
) -> i32 {
    match op {
        1 => return i32::from(lanes::aa_arrow(value)),
        2 => return cp_blob::direction(value).unwrap_or(0),
        3 | 4 => {}
        _ => return -9,
    }
    // SAFETY: registered byte[] source, never used outside this call.
    let Ok(array) = (unsafe { ByteArray::open(&env, src) }) else {
        return -9;
    };
    if op == 3 {
        let mut buf = [MaybeUninit::uninit(); lanes::junction::HEAD];
        return array
            .read_prefix(&mut buf)
            .ok()
            .and_then(|frame| lanes::summary(frame))
            .unwrap_or(-9);
    }
    let mut buf = [MaybeUninit::uninit(); legacy::TEXT];
    let mut frame = [0; 81];
    let Ok(input) = array.read_all(&mut buf) else {
        return -2;
    };
    let facts = match legacy::parse(input, &mut frame) {
        Ok(f) => f,
        Err(reason) => return reason.wrapping_neg(),
    };
    // SAFETY: destination is a fresh byte[] provided by the same bridge.
    let Ok(dst) = (unsafe { ByteArray::open(&env, out) }) else {
        return -9;
    };
    if dst.write(0, &frame).is_ok() {
        facts
    } else {
        -9
    }
}

unsafe fn words<'a>(
    env: &JniEnv,
    arg: *mut c_void,
    buf: &'a mut [MaybeUninit<i32>],
) -> Option<&'a [i32]> {
    if arg.is_null() {
        return Some(&[]);
    }
    // SAFETY: called only with an optional int[] from the current JNI entry.
    let array = unsafe { IntArray::open(env, arg) }.ok()?;
    Some(array.read_prefix(buf).ok()?)
}

pub(crate) unsafe extern "system" fn cp_angles(
    env: JniEnv,
    _: *mut c_void,
    old: i32,
    status: i32,
    normal: *mut c_void,
    marked: *mut c_void,
    out: *mut c_void,
) -> u8 {
    // One additional word detects oversized input without allocating a Java-sized buffer.
    let mut a = [MaybeUninit::uninit(); cp_blob::MAX_ANGLES + 1];
    let mut b = [MaybeUninit::uninit(); cp_blob::MAX_ANGLES + 1];
    // SAFETY: both input arguments are int[] or null by registration.
    let Some(ordinary) = (unsafe { words(&env, normal, &mut a) }) else {
        return 0;
    };
    // SAFETY: marked is the second optional input array.
    let Some(highlights) = (unsafe { words(&env, marked, &mut b) }) else {
        return 0;
    };
    let result = cp_blob::from_callback(old, status, ordinary, highlights);
    // SAFETY: out is the VM's int[] result argument on this thread.
    let Ok(dst) = (unsafe { IntArray::open(&env, out) }) else {
        return 0;
    };
    u8::from(dst.write(0, &result).is_ok())
}

pub(crate) unsafe extern "system" fn cp_compose(
    env: JniEnv,
    _: *mut c_void,
    frame: *mut c_void,
    status: *mut c_void,
    first: *mut c_void,
    second: *mut c_void,
    third: *mut c_void,
) -> i32 {
    // SAFETY: frame is a byte[] argument, a private clone made by Java.
    let Ok(array) = (unsafe { ByteArray::open(&env, frame) }) else {
        return -1;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::CP_FRAME_BYTES];
    let Ok(head) = array.read(0, &mut buf) else {
        return -1;
    };
    let mut data = [[MaybeUninit::uninit(); 8]; 4];
    let mut parts: [&[i32]; 4] = [&[]; 4];
    for ((ptr, dst), dst_buf) in [status, first, second, third]
        .into_iter()
        .zip(&mut parts)
        .zip(&mut data)
    {
        // SAFETY: each registered int[] is optional. All slices refer to separate local storage.
        let Some(values) = (unsafe { words(&env, ptr, dst_buf) }) else {
            return -1;
        };
        *dst = values;
    }
    let [items, a, b, c] = parts;
    let result = lanes::compose(head, items, [a, b, c]);
    if result == 0 && array.write(0, head).is_err() {
        return -1;
    }
    result
}
