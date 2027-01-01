// SPDX-License-Identifier: GPL-3.0-or-later
//! JNI for DCC4 value selection. All input comes from copied Java arrays on
//! this thread. The output plan is written only after all checks succeed.

use super::{
    catalog::{Limits, Pair, ACTUATORS},
    state::{without_reading, Sample, Words, UNKNOWN},
};
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{IntArray, JniEnv, JniLocalFrameGuard};

pub(super) fn words(source: &IntArray<'_>) -> Option<Words> {
    if source.length() != d_climate_wire::dcc4::REPLY_WORDS as i32 {
        return None;
    }
    let mut buffer = [MaybeUninit::uninit(); d_climate_wire::dcc4::REPLY_WORDS];
    source.read(0, &mut buffer).ok()?.try_into().ok()
}

const SESSION_WORDS: usize = 17;
const PREFIX: &[u8; 6] = b"dpcc1:";
const HEX_ROOM: usize = PREFIX.len() + super::discovery::MAX_ENTRY * 2;

/// The service entry, initial controls and diagnostics are one snapshot.
/// Resolve the wheel on a copy, before deriving any masks. Do not let a
/// previous declaration (or a failed second call) decide the advertised axis.
fn registration<'a>(
    spec: &mut [i32],
    seed: Option<&Words>,
    threshold: i32,
    bytes: &'a mut [u8; HEX_ROOM],
) -> Option<(&'a [u8], [i32; SESSION_WORDS])> {
    use super::{catalog::Layout, discovery, encode::Writer};
    use d_climate_wire::{
        aa_layout,
        dcc4::{self, word},
    };
    super::session::resolve_wheel(spec, seed)?;
    let layout = Layout::new(spec)?;
    let threshold = threshold.clamp(0, 35);
    let [vent, steps, enabled, shown] = super::session::configure(&layout, seed, threshold)?;
    let mut raw = [0u8; discovery::MAX_ENTRY];
    let mut writer = Writer::new(&mut raw);
    discovery::write(
        &mut writer,
        13,
        &layout,
        discovery::Session {
            enabled,
            limits: Limits { vent, steps },
        },
    )?;
    let entry = writer.finish()?;
    let digits = entry.len().checked_mul(2)?;
    let (prefix, rest) = bytes.split_first_chunk_mut::<6>()?;
    *prefix = *PREFIX;
    let name = rest.get_mut(..digits)?;
    for (dst, &byte) in name.as_chunks_mut::<2>().0.iter_mut().zip(entry) {
        *dst = crate::hex_byte(byte);
    }
    if !discovery::valid_header(name, digits) {
        return None;
    }
    let (&[id, driver, _, flags], slots) = spec.split_first_chunk::<4>()?;
    let left = slots
        .iter()
        .filter(|&&slot| driver & (1 << slot) != 0)
        .count() as i32;
    let right = (slots.len() as i32).checked_sub(left)?;
    let marked = bytes.get(..digits.checked_add(PREFIX.len())?)?;
    Some((
        marked,
        [
            vent,
            steps,
            enabled,
            shown,
            shown & enabled,
            crate::schedule::plan(87, &[shown, vent, i32::from(seed.is_none())], 0, 0)?,
            entry.len() as i32,
            discovery::config_count(&layout),
            id,
            aa_layout::fingerprint(spec)?,
            left,
            right,
            i32::from(flags & aa_layout::COMPACT_FAN != 0),
            vent >> 4,
            seed.map_or(-1, |s| s[word::SEAT_CAPS]),
            seed.map_or(dcc4::AMBIENT_UNKNOWN, |s| s[word::AMBIENT_HALF_C]),
            threshold,
        ],
    ))
}

pub(crate) unsafe extern "system" fn native_control_session(
    env: JniEnv,
    _: *mut c_void,
    spec: *mut c_void,
    input: *mut c_void,
    threshold_c: i32,
    output: *mut c_void,
) -> *mut c_void {
    let configure = || {
        // SAFETY: all three local int[] arguments are borrowed on this JNI thread.
        let (frame, source) = unsafe { JniLocalFrameGuard::with_words(&env, spec) }.ok()?;
        // SAFETY: metadata is a caller-owned destination in the same local frame.
        let target = unsafe { IntArray::open(&env, output) }.ok()?;
        if target.length() != SESSION_WORDS as i32 {
            return None;
        }
        let seed = if input.is_null() {
            None
        } else {
            // SAFETY: the non-null seed array is borrowed until this call returns.
            Some(words(&unsafe { IntArray::open(&env, input) }.ok()?)?)
        };
        let mut slots = [MaybeUninit::uninit(); super::catalog::SPEC_WORDS];
        let spec = source.read_all(&mut slots).ok()?;
        let previous = *spec.get(3)?;
        let mut bytes = [0; HEX_ROOM];
        let (name, facts) = registration(spec, seed.as_ref(), threshold_c, &mut bytes)?;
        target.write(0, &facts).ok()?;
        if let Some(&flags) = spec.get(3).filter(|&&n| n != previous) {
            source.write(3, &[flags]).ok()?;
        }
        frame.return_bytes(name).ok()
    };
    configure().unwrap_or(core::ptr::null_mut())
}

const END: i32 = Pair::MaxAc as i32 + 1;

fn diagnostics(target: &IntArray<'_>, limits: Limits, profile: i32, reason: i32) -> Option<()> {
    if target.length() == END + 2 {
        return target.write(END, &[profile, reason]).ok();
    }
    let session = limits.temperature_profile();
    let [lo, hi, ..] = limits.temperature_config();
    target
        .write(
            END,
            &[profile, reason, session, (lo as i32) / 5, (hi as i32) / 5],
        )
        .ok()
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
        let limits = Limits { vent, steps };
        if input.is_null() {
            if levels.is_null() {
                return Some(without_reading(mode));
            }
            // Diagnostics without a reading must not grant a single write
            // or replace last-known values with a synthetic reading.
            // SAFETY: levels is the caller's output array on this JNI thread.
            let target = unsafe { IntArray::open(&env, levels) }.ok()?;
            if target.length() != END + 5 {
                return None;
            }
            diagnostics(
                &target,
                limits,
                d_climate_wire::dcc4::temperature::PENDING,
                6,
            )?;
            return Some(0);
        }
        // SAFETY: input is the provided DCC4 int[], borrowed until this entry returns.
        let data = words(&unsafe { IntArray::open(&env, input) }.ok()?)?;
        let s = Sample {
            words: &data,
            limits,
        };
        let enabled = s.allowed(mode);
        if !levels.is_null() {
            // SAFETY: levels is the optional int[] supplied for the measured levels.
            let target = unsafe { IntArray::open(&env, levels) }.ok()?;
            let mut values = [UNKNOWN; ACTUATORS.len()];
            for (value, pair) in values.iter_mut().zip(ACTUATORS) {
                *value = s.published(pair, previous_driver);
            }
            target.write(0, &values).ok()?;
            if target.length() > Pair::MaxAc as i32 {
                target
                    .write(Pair::MaxAc as i32, &[s.level(Pair::MaxAc)])
                    .ok()?;
            }
            // Only the extended display buffer requests the diagnostic tail.
            if target.length() == END + 5 || target.length() == END + 2 {
                diagnostics(
                    &target,
                    limits,
                    super::session::panel_range(&data),
                    s.direction_reason(enabled),
                )?;
            }
        }
        Some(enabled)
    };
    evaluate().unwrap_or(-1)
}

#[cfg(test)]
mod declaration_tests {
    use super::*;
    use d_climate_wire::{
        aa_layout::Spec,
        dcc4::{self, word},
    };

    #[test]
    fn frozen_max_choice_tracks_this_seed_and_never_leaks_across_connections() {
        let mut spec = [0, 1 << 17, 0, d_climate_wire::aa_layout::SMART_WHEEL, 17, 4];
        let mut bytes = [0; HEX_ROOM];
        let mut reply = [0; dcc4::REPLY_WORDS];
        reply[word::OPERABLE] = dcc4::SMART_MAX_AC | dcc4::SMART_VALID;
        let mut fingerprint = None;
        for (n, ok) in [true, false, true, false].into_iter().enumerate() {
            let seed = match n {
                1 => None,
                3 => {
                    reply[word::STATUS] = 2;
                    Some(&reply)
                }
                _ => Some(&reply),
            };
            let (raw, row) = registration(&mut spec, seed, 18, &mut bytes).unwrap();
            assert_eq!(&raw[..6], PREFIX);
            assert_eq!(raw.len(), 6 + 2 * row[6] as usize);
            assert_eq!(row[3] & (1 << 21) != 0, ok);
            assert_eq!(row[3] & (1 << 17) == 0, ok);
            assert_eq!(row[5] & (1 << 26) != 0, ok);
            assert_eq!(row[4], row[2] & row[3]);
            assert_eq!(row[9], *fingerprint.get_or_insert(row[9]));
            assert_eq!(row[10..12], [1, 1]);
        }
        for id in 1..=7 {
            let mut spec = Spec::preset(id).unwrap().words().to_vec();
            let (_, row) = registration(&mut spec, None, 80, &mut bytes).unwrap();
            assert_eq!(row[8], i32::from(id));
            assert_eq!(row[10] + row[11], spec.len() as i32 - 4);
            assert_eq!(row[14..], [-1, dcc4::AMBIENT_UNKNOWN, 35]);
        }
    }
}
