// SPDX-License-Identifier: GPL-3.0-or-later
//! Channel 13 is independent of navigation, despite overlapping message numbers.
//! Java owns the receiver and queue. These calls have no access to the car.

mod catalog;
mod changes;
mod discovery;
mod encode;
mod output;
mod plan;
mod request;
mod refresh;
mod selection;
mod session;
mod snapshot;
mod state;
mod work;
#[cfg(test)]
mod tests;

pub(crate) use changes::{native_control_changes, native_control_raw};
pub(crate) use refresh::native_control_refresh;
pub(crate) use work::native_control_work;
pub(crate) use output::{
    native_control_description, native_control_event, native_control_info, native_control_layout,
    native_control_listen, native_control_match, native_control_reply, native_control_set,
};
pub(crate) use snapshot::{
    native_control_catalog, native_control_level, native_control_limit, native_control_plan,
    native_control_session, native_control_snapshot, native_control_target,
};

use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, IntArray, JniEnv, JniLocalFrameGuard};
use request::{MAX_LISTENERS, MAX_MESSAGE};

// Clocks belong to a single receiver's int[] and never outlive a JNI call in
// Rust. Preserve all elapsedRealtime bits. A zeroed pair denotes no deadline.
const READ_MS: i64 = 1_000;

fn stamp(at: Option<i64>) -> [i32; 2] {
    let n = at.map_or(0, |t| t.saturating_add(1));
    [n as i32, (n >> 32) as i32]
}

fn time(lo: i32, hi: i32) -> Option<i64> {
    let n = i64::from(lo as u32) | (i64::from(hi) << 32);
    (n > 0).then(|| n.wrapping_sub(1))
}

fn valid_endpoint(input: &ByteArray<'_>) -> Option<i32> {
    let digits = usize::try_from(input.length()).ok()?;
    if !(8..=60_000).contains(&digits) {
        return None;
    }
    let mut buffer = [MaybeUninit::uninit(); 1024];
    for start in (0..digits).step_by(buffer.len()) {
        let n = digits.saturating_sub(start).min(buffer.len());
        let part = input.read(start as i32, buffer.get_mut(..n)?).ok()?;
        if !part.iter().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
            || start == 0 && !discovery::valid_header(part, digits)
        {
            return None;
        }
    }
    Some(1)
}

pub(crate) unsafe extern "system" fn native_read_control(
    env: JniEnv,
    _: *mut c_void,
    kind: i32,
    packet: *mut c_void,
    from: i32,
    to: i32,
    output: *mut c_void,
    max: i32,
) -> i32 {
    let read = || -> Option<i32> {
        // SAFETY: packet is the channel 13 byte[] argument on this JNI thread.
        let (_frame, input) = unsafe { JniLocalFrameGuard::with_bytes(&env, packet) }.ok()?;
        if kind == discovery::ENDPOINT
            && from == 0
            && to == input.length()
            && output.is_null()
            && max == 0
        {
            return valid_endpoint(&input);
        }
        if input.length() > MAX_MESSAGE as i32 || from < 0 || from > to || to > input.length() {
            return None;
        }
        let mut storage = [MaybeUninit::uninit(); MAX_MESSAGE];
        let payload = input
            .read(from, storage.get_mut(..to.wrapping_sub(from) as usize)?)
            .ok()?;
        let array = if output.is_null() {
            None
        } else {
            // SAFETY: the optional int[] is owned by this same Java call.
            Some(unsafe { IntArray::open(&env, output) }.ok()?)
        };
        let capacity = array.as_ref().map_or(0, IntArray::length) as usize;
        let mut out = [0; 2 * MAX_LISTENERS];
        let capacity = capacity.min(out.len());
        let (value, count) = request::read(
            kind,
            payload,
            from as usize,
            max.try_into().ok()?,
            out.get_mut(..capacity)?,
        )?;
        if count > 0 {
            array?.write(0, out.get(..count)?).ok()?;
        }
        Some(value)
    };
    read().unwrap_or(-1)
}
