// SPDX-License-Identifier: GPL-3.0-or-later
//! Scalar decisions for the last confirmed AA step. Neither function owns a
//! clock, opens a service, changes the parser or synthesizes a manoeuvre.
use core::ffi::c_void;
use d_kitkat_rt::jni::JniEnv;

#[allow(clippy::too_many_arguments)]
pub(super) extern "system" fn native_route_delta(
    _: JniEnv,
    _: *mut c_void,
    previous: i32,
    current: i32,
    elapsed: i32,
    speed: i32,
    base: i32,
    long_from: i32,
    extra: i32,
    margin: i32,
) -> i32 {
    if previous <= 0
        || current < 0
        || !(0..=600_000).contains(&elapsed)
        || !(0..=200).contains(&base)
        || !(500..=5_000).contains(&long_from)
        || !(0..=300).contains(&extra)
        || !(0..=20).contains(&margin)
    {
        return 0;
    }
    let kmh = if (0..511).contains(&speed) {
        speed
    } else {
        144
    };
    // A change of one displayed unit is not a jump when the phone
    // reports whole kilometres. Apply the same margin to either sign.
    let coarse = if previous >= 10_000 { 1_000 } else { 0 };
    let slack = base
        .saturating_add(if previous >= long_from { extra } else { 0 })
        .saturating_add(coarse);
    let delta = current.saturating_sub(previous);
    // Cross multiply instead of dividing i64 on KitKat (unavailable ARM unwind helper).
    // Even i32::MAX * 3_600_000 fits i64. Equality belongs to the normal path.
    let rate = kmh
        .saturating_mul(1000)
        .saturating_add(margin.saturating_mul(3600));
    let motion = i64::from(elapsed).saturating_mul(i64::from(rate));
    let excess = delta.saturating_abs().saturating_sub(slack);
    if i64::from(excess).saturating_mul(3_600_000) > motion {
        delta.signum()
    } else {
        0
    }
}

const CANCEL: i32 = -2;
const WAIT: i32 = -1;

// A positive result is the remaining distance to the original *turn*.
// Zero retires that arrow. Neither zero nor selecting P implies arrival.
pub(super) extern "system" fn native_near_turn(
    _: JniEnv,
    _: *mut c_void,
    original: i32,
    moved: i32,
    quiet: i32,
    speed: i32,
    gear: i32,
    limit: i32,
) -> i32 {
    if !(1..=50).contains(&original)
        || moved < 0
        || !(0..=limit).contains(&quiet)
        || !(1_000..=600_000).contains(&limit)
        || !(0..=30).contains(&speed)
        || gear != 0
    {
        return CANCEL;
    }
    // Integration stops at passage. A 1–2 m turn can never accumulate
    // another metre there. Only retire it when the *entire* turn is covered.
    if quiet < 2000 || moved < original.min(3) {
        return WAIT;
    }
    original.saturating_sub(moved).max(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use core::ptr::null_mut;
    #[test]
    fn jumps_respect_margin_motion_and_long_distance_rounding() {
        let delta = |from, to, age, speed| {
            native_route_delta(
                null_mut(),
                null_mut(),
                from,
                to,
                age,
                speed,
                40,
                1000,
                100,
                8,
            )
        };
        for from in [390_i32, 309, 234, 145] {
            assert_eq!(delta(from, from.saturating_add(285), 1000, 60), 1);
        }
        assert_eq!(delta(390, 448, 1000, 36), 0);
        assert_eq!(delta(390, 449, 1000, 36), 1);
        assert_eq!(delta(390, 331, 1000, 36), -1);
        assert_eq!(delta(1100, 1000, 0, -1), 0);
        for sign in [-1, 1] {
            assert_eq!(delta(9_999, 9_999 + sign * 141, 0, 0), sign);
            assert_eq!(delta(10_000, 10_000 + sign * 1_140, 0, 0), 0);
            assert_eq!(delta(10_000, 10_000 + sign * 1_141, 0, 0), sign);
        }
        assert_eq!(delta(1, i32::MAX, 600_000, 510), 1);
        assert_eq!(delta(1, i32::MAX, 600_001, 510), 0);
    }

    #[test]
    fn approach_needs_measured_motion_and_independent_gear_evidence() {
        let near = |distance, travel, age, speed, gear| {
            native_near_turn(
                null_mut(),
                null_mut(),
                distance,
                travel,
                age,
                speed,
                gear,
                30_000,
            )
        };
        for distance in 1..=3 {
            assert_eq!(near(distance, distance - 1, 2000, 8, 0), WAIT);
            assert_eq!(near(distance, distance, 1999, 8, 0), WAIT);
            assert_eq!(near(distance, distance, 2000, 8, 0), 0);
            assert_eq!(near(distance, distance, 2000, 8, 1), CANCEL);
        }
        assert_eq!(near(24, 4, 1000, 16, 0), WAIT);
        assert_eq!(near(24, 8, 2000, 16, 0), 16);
        assert_eq!(near(24, 8, 5000, 0, 0), 16);
        assert_eq!(near(24, 0, 30_000, 0, 0), WAIT);
        assert_eq!(near(24, 24, 6000, 16, 0), 0);
        assert_eq!(near(51, 8, 2000, 16, 0), CANCEL);
        assert_eq!(near(24, 8, 30_001, 16, 0), CANCEL);
        for speed in [-1, 31, 511] {
            assert_eq!(near(24, 8, 2000, speed, 0), CANCEL);
        }
        for gear in [-1, 1, 2] {
            assert_eq!(near(24, 8, 2000, 16, gear), CANCEL);
        }
    }
}
