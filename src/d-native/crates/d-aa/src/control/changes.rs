// SPDX-License-Identifier: GPL-3.0-or-later
//! Plan one 0x8005 batch. Only the Java sender knows which prefix reached
//! the receiver, so no successful delivery is assumed across JNI calls.

use super::{
    catalog::{
        Pair::{self, *},
        CELSIUS, FAN_DIRECTIONS, IGNITION_ON, SLOTS,
    },
    state::{MAX_HEAT, UNKNOWN},
};
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{IntArray, JniEnv, JniLocalFrameGuard};

const ROW: usize = 5;
const UNSEEN: i32 = -2;
const PARTIAL: i32 = 0;
const LIVE: i32 = 1;
const EXPIRED: i32 = 2;

fn raw(pair: Pair, level: i32) -> i32 {
    match pair {
        DriverTemp | PassengerTemp => ((level as f32) * 0.5).to_bits() as i32,
        Directions => 0,
        // Queue levels 4..6 encode cooling levels -1..-3 on the wire.
        _ if pair.seat().is_some() && level > MAX_HEAT => MAX_HEAT.wrapping_sub(level),
        _ => level,
    }
}

pub(crate) extern "system" fn native_control_raw(
    _: JniEnv,
    _: *mut c_void,
    slot: i32,
    level: i32,
) -> i32 {
    Pair::from_slot(slot).map_or(0, |pair| raw(pair, level))
}

struct Batch {
    mode: i32,
    heard: i32,
    pending: i32,
    force: i32,
}

impl Batch {
    fn plan(&self, levels: &[i32], last: &[i32], out: &mut [i32; SLOTS * ROW]) -> Option<i32> {
        if !(PARTIAL..=EXPIRED).contains(&self.mode)
            || (self.heard | self.pending | self.force) >> SLOTS != 0
        {
            return None;
        }
        let mut send = 0;
        for (slot, row) in out.as_chunks_mut::<ROW>().0.iter_mut().enumerate() {
            let pair = Pair::from_slot(slot as i32)?;
            let bit = pair.mask();
            if self.heard & bit == 0 || (self.mode == LIVE && self.pending & bit != 0) {
                continue;
            }
            let previous = *last.get(slot)?;
            // A transient read failure answers new listeners only. Read-only
            // capabilities survive even an expired vehicle snapshot.
            let level = match pair {
                Units => CELSIUS,
                Ignition => IGNITION_ON,
                Directions => FAN_DIRECTIONS.len() as i32,
                _ if self.mode == PARTIAL && previous != UNSEEN => continue,
                _ if self.mode == LIVE => (*levels.get(slot)?).max(UNKNOWN),
                _ => UNKNOWN,
            };
            if self.force & bit == 0 && level == previous {
                continue;
            }
            *row = if level == UNKNOWN {
                [0, 0, 2, UNKNOWN, 0]
            } else {
                let value = raw(pair, level);
                let logged = if pair.seat().is_some() { value } else { level };
                [pair.value_kind(), value, 1, level, logged]
            };
            send |= bit;
        }
        Some(send)
    }
}

pub(crate) unsafe extern "system" fn native_control_changes(
    env: JniEnv,
    _: *mut c_void,
    levels: *mut c_void,
    last: *mut c_void,
    mode: i32,
    heard: i32,
    pending: i32,
    force: i32,
    out: *mut c_void,
) -> i32 {
    let evaluate = || {
        // SAFETY: all three int[] arguments belong to this live JNI frame.
        // The plan uses private copies and writes only after validation.
        let (_frame, source, previous, target) = unsafe {
            let (frame, source) = JniLocalFrameGuard::with_words(&env, levels).ok()?;
            (
                frame,
                source,
                IntArray::open(&env, last).ok()?,
                IntArray::open(&env, out).ok()?,
            )
        };
        if ![SLOTS, SLOTS + 2, SLOTS + 5].contains(&(source.length() as usize))
            || previous.length() as usize != SLOTS
            || target.length() as usize != SLOTS * ROW
        {
            return None;
        }
        let mut available = [MaybeUninit::uninit(); SLOTS];
        let mut delivered = [MaybeUninit::uninit(); SLOTS];
        let mut plan = [0; SLOTS * ROW];
        let batch = Batch {
            mode,
            heard,
            pending,
            force,
        };
        let send = batch.plan(
            source.read(0, &mut available).ok()?,
            previous.read(0, &mut delivered).ok()?,
            &mut plan,
        )?;
        if send != 0 {
            target.write(0, &plan).ok()?;
        }
        Some(send)
    };
    evaluate().unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_delivered_prefix_is_quiet_on_retry() -> Result<(), &'static str> {
        let batch = Batch {
            mode: LIVE,
            heard: DriverTemp.mask() | DriverHeat.mask() | MaxAc.mask(),
            pending: MaxAc.mask(),
            force: 0,
        };
        let mut out = [0; SLOTS * ROW];
        let levels = [4; SLOTS];
        let mut last = [UNSEEN; SLOTS];
        assert_eq!(
            batch.plan(&levels, &last, &mut out),
            Some(DriverTemp.mask() | DriverHeat.mask())
        );
        *last
            .get_mut(DriverTemp as usize)
            .ok_or("temperature slot")? = 4;
        assert_eq!(
            batch.plan(&levels, &last, &mut out),
            Some(DriverHeat.mask())
        );
        *last.get_mut(DriverHeat as usize).ok_or("seat slot")? = 4;
        assert_eq!(batch.plan(&levels, &last, &mut out), Some(0));
        let cleared = Batch {
            pending: 0,
            ..batch
        };
        assert_eq!(cleared.plan(&levels, &last, &mut out), Some(MaxAc.mask()));
        Ok(())
    }

    #[test]
    fn late_or_duplicate_subscriptions_keep_the_first_zone_echo() {
        let heat = DriverHeat.mask() | PassengerHeat.mask();
        let words = [
            3,
            3,
            PassengerHeat.id(),
            PassengerHeat.area(),
            PassengerHeat.bits(),
            PassengerHeat.mask(),
            2,
            12,
            DriverHeat.id(),
            DriverHeat.area(),
            0,
            heat,
            14,
            20,
            DriverHeat.id(),
            DriverHeat.area(),
            DriverHeat.bits(),
            DriverHeat.mask(),
            22,
            32,
        ];
        let plan = super::super::selection::listeners(&words);
        assert_eq!(
            plan.as_ref().and_then(|p| p.first_chunk::<7>()),
            Some(&[heat, PassengerHeat as i32, 2, 12, DriverHeat as i32, -1, 20])
        );
    }
}
