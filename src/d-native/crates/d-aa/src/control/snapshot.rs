// SPDX-License-Identifier: GPL-3.0-or-later
//! JNI for DCC4 value selection. All input comes from copied Java arrays on
//! this thread. The output plan is written only after all checks succeed.

use super::{
    catalog::{Limits, Pair, ACTUATORS},
    plan::{NO_POLICY, OUT_OF_RANGE},
    state::{without_reading, Sample, Words, UNKNOWN},
};
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{IntArray, JniEnv, JniLocalFrameGuard};

fn words(source: &IntArray<'_>) -> Option<Words> {
    if source.length() != d_climate_wire::dcc4::REPLY_WORDS as i32 {
        return None;
    }
    let mut buffer = [MaybeUninit::uninit(); d_climate_wire::dcc4::REPLY_WORDS];
    source.read(0, &mut buffer).ok()?.try_into().ok()
}

pub(crate) unsafe extern "system" fn native_control_session(
    env: JniEnv,
    _: *mut c_void,
    spec: *mut c_void,
    input: *mut c_void,
    threshold_c: i32,
) -> *mut c_void {
    let configure = || {
        // SAFETY: the JNI entry borrows the current thread's layout int[].
        // No Java pointer or local reference escapes the local frame.
        let (frame, source) = unsafe { JniLocalFrameGuard::with_words(&env, spec) }.ok()?;
        let layout = super::output::read_layout(&source)?;
        let seed = if input.is_null() {
            None
        } else {
            // SAFETY: the second non-null int[] is borrowed during this call.
            Some(words(&unsafe { IntArray::open(&env, input) }.ok()?)?)
        };
        let result = super::session::configure(&layout, seed.as_ref(), threshold_c.clamp(0, 35))?;
        frame.return_words(&result).ok()
    };
    configure().unwrap_or(core::ptr::null_mut())
}

pub(crate) unsafe extern "system" fn native_control_snapshot(
    env: JniEnv,
    _: *mut c_void,
    mode: i32,
    input: *mut c_void,
    vent: i32,
    steps: i32,
    previous_driver: i32,
    levels: *mut c_void,
) -> i32 {
    let evaluate = || -> Option<i32> {
        // SAFETY: this is the live JNI thread, including the no-snapshot call.
        let _guard = unsafe { JniLocalFrameGuard::push(env) }.ok()?;
        if input.is_null() && levels.is_null() {
            return Some(without_reading(mode));
        }
        // SAFETY: input is the provided DCC4 int[], borrowed until this entry returns.
        let data = words(&unsafe { IntArray::open(&env, input) }.ok()?)?;
        let s = Sample {
            words: &data,
            limits: Limits { vent, steps },
        };
        if !levels.is_null() {
            // SAFETY: levels is the optional int[] supplied for the measured levels.
            let target = unsafe { IntArray::open(&env, levels) }.ok()?;
            let mut values = [UNKNOWN; ACTUATORS.len()];
            for (value, pair) in values.iter_mut().zip(ACTUATORS) {
                *value = s.published(pair, previous_driver);
            }
            target.write(0, &values).ok()?;
            if target.length() > Pair::MaxAc as i32 {
                target.write(Pair::MaxAc as i32, &[s.level(Pair::MaxAc)]).ok()?;
            }
        }
        Some(s.allowed(mode))
    };
    evaluate().unwrap_or(-1)
}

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

pub(crate) extern "system" fn native_control_limit(
    _: JniEnv,
    _: *mut c_void,
    slot: i32,
    vent: i32,
    steps: i32,
) -> i32 {
    Pair::from_slot(slot).map_or(0, |p| Limits { vent, steps }.limit(p))
}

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
            *row = [pair.id(), pair.bits(), pair.value_kind()];
        }
        target.write(0, &table).ok()?;
        if target.length() >= (table.len() as i32).saturating_add(3) {
            let pair = Pair::MaxAc;
            target.write(table.len() as i32, &[pair.id(), pair.bits(), pair.value_kind()]).ok()?;
        }
        Some(())
    };
    u8::from(fill().is_some())
}
