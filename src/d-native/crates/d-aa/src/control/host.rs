// SPDX-License-Identifier: GPL-3.0-or-later
//! JVM probes call the same parser, layout, sample and command planner
//! as the batch endpoints. No probe entry points are linked on Android.
use super::{
    catalog::{Limits, Pair, ACTUATORS},
    changes, discovery,
    output::read_layout,
    plan::{NO_POLICY, OUT_OF_RANGE},
    request::{self, MAX_LISTENERS, MAX_MESSAGE},
    snapshot::words,
    state::{Sample, UNKNOWN},
};
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, IntArray, JniEnv, JniLocalFrameGuard};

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

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeReadControl"]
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
        if kind == 14 && from == 0 && to == input.length() && output.is_null() && max == 0 {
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

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeControlMatch"]
pub(crate) unsafe extern "system" fn native_control_match(
    env: JniEnv,
    _: *mut c_void,
    spec: *mut c_void,
    id: i32,
    area: i32,
    bits: i32,
    mixed: i32,
    write: u8,
) -> i32 {
    // SAFETY: spec is the incoming layout int[] for this JNI entry.
    let Ok((_guard, input)) = (unsafe { JniLocalFrameGuard::with_words(&env, spec) }) else {
        return 0;
    };
    read_layout(&input).map_or(0, |l| l.match_mask(id, area, bits, mixed, write != 0))
}

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeControlRaw"]
pub(crate) extern "system" fn native_control_raw(
    _: JniEnv,
    _: *mut c_void,
    slot: i32,
    level: i32,
) -> i32 {
    Pair::from_slot(slot).map_or(0, |pair| changes::raw(pair, level))
}

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeControlLevel"]
pub(crate) unsafe extern "system" fn native_control_level(
    env: JniEnv,
    _: *mut c_void,
    slot: i32,
    input: *mut c_void,
    previous: i32,
    vent: i32,
    steps: i32,
    display: u8,
) -> i32 {
    let read = || -> Option<i32> {
        let pair = Pair::from_slot(slot)?;
        match pair {
            Pair::Units => return Some(super::catalog::CELSIUS),
            Pair::Ignition => return Some(super::catalog::IGNITION_ON),
            _ => {}
        }
        // SAFETY: input is the current DCC4 int[] argument.
        let (_guard, source) = unsafe { JniLocalFrameGuard::with_words(&env, input) }.ok()?;
        let data = words(&source)?;
        let s = Sample {
            words: &data,
            limits: Limits { vent, steps },
        };
        Some(if display != 0 {
            s.display(pair, previous)
        } else {
            s.level(pair)
        })
    };
    read().unwrap_or(UNKNOWN)
}

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeControlPlan"]
pub(crate) unsafe extern "system" fn native_control_plan(
    env: JniEnv,
    _: *mut c_void,
    slot: i32,
    target: i32,
    input: *mut c_void,
    vent: i32,
    steps: i32,
    output: *mut c_void,
) -> i32 {
    let plan = || -> Option<i32> {
        let pair = Pair::from_slot(slot)?;
        // SAFETY: input is the current DCC4 int[] argument.
        let (_guard, source) = unsafe { JniLocalFrameGuard::with_words(&env, input) }.ok()?;
        let data = words(&source)?;
        let s = Sample {
            words: &data,
            limits: Limits { vent, steps },
        };
        // SAFETY: the output command plan is a live int[] argument.
        let dst = unsafe { IntArray::open(&env, output) }.ok()?;
        if pair == Pair::MaxAc && dst.length() == 8 {
            let mut previous = [MaybeUninit::uninit(); 2];
            let [before, expected]: [i32; 2] = dst.read(5, &mut previous).ok()?.try_into().ok()?;
            let (reason, plan) = match s.max_ac_plan(target, before, expected) {
                Ok(plan) => (0, plan),
                Err(reason) => (reason, [0; 8]),
            };
            dst.write(0, &plan).ok()?;
            return Some(reason);
        }
        if dst.length() == 5 {
            let (reason, result) = s.inspection(pair, target);
            dst.write(0, &result).ok()?;
            return Some(reason);
        }
        if dst.length() != 3 {
            return None;
        }
        match s.plan(pair, target) {
            Err(why) => Some(why),
            Ok(commands) => {
                dst.write(0, &commands).ok()?;
                Some(0)
            }
        }
    };
    plan().unwrap_or(NO_POLICY)
}

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeControlTarget"]
pub(crate) extern "system" fn native_control_target(
    _: JniEnv,
    _: *mut c_void,
    slot: i32,
    kind: i32,
    raw: i32,
    vent: i32,
    steps: i32,
) -> i32 {
    Pair::from_slot(slot).map_or(OUT_OF_RANGE, |p| {
        Limits { vent, steps }.target(p, kind, raw)
    })
}

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeControlLimit"]
pub(crate) extern "system" fn native_control_limit(
    _: JniEnv,
    _: *mut c_void,
    slot: i32,
    vent: i32,
    steps: i32,
) -> i32 {
    Pair::from_slot(slot).map_or(0, |p| Limits { vent, steps }.limit(p))
}

#[export_name = "Java_kr_danpung_AaCodecProbe_nativeControlCatalog"]
pub(crate) unsafe extern "system" fn native_control_catalog(
    env: JniEnv,
    _: *mut c_void,
    output: *mut c_void,
) -> u8 {
    let fill = || {
        // SAFETY: output is the catalog int[] for this entry.
        let (_guard, target) = unsafe { JniLocalFrameGuard::with_words(&env, output) }.ok()?;
        let mut table = [0; 3 * (ACTUATORS.len() + 3)];
        for (slot, row) in table.as_chunks_mut::<3>().0.iter_mut().enumerate() {
            let pair = Pair::from_slot(slot as i32)?;
            // The directions vector uses its own encoder. The public scalar
            // catalog represents it as VALUE_NONE.
            let kind = if pair == Pair::Directions {
                0
            } else {
                pair.value_kind()
            };
            *row = [pair.id(), pair.bits(), kind];
        }
        target.write(0, &table).ok()?;
        if target.length() >= (table.len() as i32).saturating_add(3) {
            let pair = Pair::MaxAc;
            target
                .write(
                    table.len() as i32,
                    &[pair.id(), pair.bits(), pair.value_kind()],
                )
                .ok()?;
        }
        Some(())
    };
    u8::from(fill().is_some())
}
