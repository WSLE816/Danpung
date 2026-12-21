// SPDX-License-Identifier: GPL-3.0-or-later
//! Stock lane geometry and AA distance alignment. Android owns the receipt,
//! identity, clock and reversal history. No state crosses process boundaries.

use super::{family, known_shape, recolour_frame, LEFT, RIGHT, STRAIGHT, U_TURN};

pub(crate) const HEAD: usize = 67;

/// S/R/L/U in bits 0..3. Coloured, incomplete or unknown OEM rows take priority.
pub(crate) fn directions(frame: &[u8]) -> i32 {
    let [0xf1, n @ 1..=16, pocket, rows @ ..] = frame else {
        return 0;
    };
    // Brackets count from each outer edge and are independent of arrow colour.
    let left = u8::BITS.wrapping_sub((pocket >> 4).leading_zeros());
    let right = u8::BITS.wrapping_sub((pocket & 15).leading_zeros());
    if frame.len() < HEAD || left.wrapping_add(right) >= u32::from(*n) {
        return 0;
    }
    let Some((states, arrows)) = rows.split_at_checked(16) else {
        return 0;
    };
    let mut mask = 0i32;
    for (&state, &codes) in states
        .iter()
        .zip(arrows.as_chunks::<3>().0)
        .take(usize::from(*n))
    {
        let [_, b, c] = codes;
        let white = if c != 0 {
            21
        } else if b != 0 {
            5
        } else {
            1
        };
        if state != white || !known_shape(codes) {
            return 0;
        }
        for code in codes {
            mask |= 1 << family(code);
        }
    }
    mask >> 1
}

/// The cluster hides a cyan branch on a grey stem. A white stem suggests
/// through travel, so for a confirmed turn show only its matching branch.
pub(crate) fn render(frame: &mut [u8], choice: i32) -> bool {
    let Ok(target @ STRAIGHT..=U_TURN) = u8::try_from(choice) else {
        return false;
    };
    if directions(frame) & (1 << target.wrapping_sub(1)) == 0
        || recolour_frame(frame, choice, 2, target != STRAIGHT) <= 0
    {
        return false;
    }
    let arrow = match target {
        STRAIGHT => return true,
        RIGHT => 3,
        LEFT => 7,
        U_TURN => 5,
        _ => return false,
    };
    let [_, count, _, rows @ ..] = frame else {
        return false;
    };
    let Some((states, arrows)) = rows.split_at_mut_checked(16) else {
        return false;
    };
    for (state, codes) in states
        .iter_mut()
        .zip(arrows.as_chunks_mut::<3>().0)
        .take(usize::from(*count))
    {
        if *state & 3 == 1 && ((*state >> 2) & 3 == 2 || (*state >> 4) & 3 == 2) {
            *state = 2;
            *codes = [arrow, 0, 0];
        }
    }
    true
}

// Bit positions and result codes are part of DLanesBridge's private JNI contract.
const PAIRED: i32 = 1;
const STOPPED: i32 = 2;
const ALLOW_THROUGH: i32 = 4;
const ALLOW_TURN: i32 = 8;
const SAME_TURN: i32 = 16;
const MAX_SKEW: i32 = 2500;
const LABEL_AGE: i32 = 10000;
const SIMULTANEOUS: i32 = 250;
const TURN_M: i64 = 25;
const DRIFT_M: i64 = 20;
const THROUGH_M: i64 = TURN_M + 10;
const TICKS_PER_METER: i64 = 3600;

#[derive(Debug, Eq, PartialEq)]
#[repr(i32)]
pub(crate) enum Assessment {
    BridgeAge = -2,
    Unreliable = -1,
    NoMatch = 0,
    Through = 1,
    Turn = 2,
    BridgeDrift = 3,
}

pub(crate) struct Sample {
    pub stock_m: i32,
    pub phone_m: i32,
    pub stock_age: i32,
    pub phone_age: i32,
    pub kmh: i32,
    pub min_m: i32,
    pub max_m: i32,
    pub flags: i32,
}

impl Sample {
    /// Compare km/h × ms against metres × 3600. A bridge request still needs
    /// the caller's independently matched history and clearance checks.
    pub(crate) fn assess(&self) -> Assessment {
        use Assessment::*;
        let Self {
            stock_m,
            phone_m,
            stock_age,
            phone_age,
            kmh,
            min_m,
            max_m,
            flags,
        } = *self;
        if stock_m <= 0
            || !(1..=10_000_000).contains(&phone_m)
            || !(0..=600_000).contains(&stock_age)
            || !(0..=600_000).contains(&phone_age)
            || !(-250..=0).contains(&min_m)
            || !(0..=250).contains(&max_m)
            || flags & !(PAIRED | STOPPED | ALLOW_THROUGH | ALLOW_TURN | SAME_TURN) != 0
        {
            return Unreliable;
        }
        // 600000 × i32::MAX and i32::MAX × 3600 both fit in i64.
        let speed = i64::from(kmh.max(0));
        let ticks = |metres: i32| i64::from(metres).wrapping_mul(TICKS_PER_METER);
        let phone = ticks(phone_m);
        let stock = ticks(stock_m);
        let passed = i64::from(phone_age).wrapping_mul(speed) >= phone
            || i64::from(stock_age).wrapping_mul(speed) >= stock;
        if passed && flags & STOPPED == 0 {
            return Unreliable;
        }
        if flags & PAIRED == 0 || kmh != 0 && (phone_age > LABEL_AGE || stock_age > MAX_SKEW) {
            return BridgeAge;
        }
        let skew = phone_age.wrapping_sub(stock_age);
        if passed || kmh < 0 && (phone_age > MAX_SKEW || skew.unsigned_abs() > SIMULTANEOUS as u32)
        {
            return Unreliable;
        }
        let delta = phone
            .wrapping_sub(stock)
            .wrapping_sub(i64::from(skew).wrapping_mul(speed));
        // Either source may round to 100 m. Each rounded value adds a full
        // quantum to the through margin and rules out a turn confirmation.
        let coarse = i64::from(phone_m >= 1000).wrapping_add(i64::from(stock_m >= 1000));
        let delayed = kmh > 0 && phone_age > MAX_SKEW;
        let mut margin = THROUGH_M
            .wrapping_add(coarse.wrapping_mul(100))
            .wrapping_mul(TICKS_PER_METER);
        if delayed {
            // Allow another 40 m/s of separation while AA is quiet.
            margin = margin.wrapping_add(i64::from(phone_age).wrapping_mul(144));
        }
        if delta > margin && flags & ALLOW_THROUGH != 0 {
            return Through;
        }
        if coarse != 0 || !(ticks(min_m)..=ticks(max_m)).contains(&delta) {
            return NoMatch;
        }
        if !delayed
            && flags & ALLOW_TURN != 0
            && delta.unsigned_abs() <= (TURN_M * TICKS_PER_METER) as u64
        {
            return Turn;
        }
        if flags & SAME_TURN != 0
            && delta.unsigned_abs() <= ((TURN_M + DRIFT_M) * TICKS_PER_METER) as u64
        {
            return BridgeDrift;
        }
        NoMatch
    }
}

#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::arithmetic_side_effects)]
mod tests {
    use super::{Assessment::*, *};

    fn observed(stock_m: i32, phone_m: i32) -> Sample {
        Sample {
            stock_m,
            phone_m,
            phone_age: 0,
            stock_age: 0,
            kmh: 0,
            min_m: -120,
            max_m: 80,
            flags: PAIRED | ALLOW_TURN | ALLOW_THROUGH,
        }
    }

    #[test]
    fn stationary_39m_turn_only_marks_the_right_branch() {
        let mut sample = observed(30, 39);
        sample.phone_age = 60_000;
        assert_eq!(sample.assess(), Turn);
        let mut strip = [0xa5; 81];
        strip[..5].copy_from_slice(&[0xf1, 2, 0x01, 5, 5]);
        strip[19..25].copy_from_slice(&[9, 12, 0, 16, 18, 0]);
        assert_eq!(directions(&strip), 7);
        let mut turn = strip;
        assert!(render(&mut turn, 2));
        assert_eq!(&turn[..5], &[0xf1, 2, 1, 15, 2]);
        assert_eq!(&turn[19..25], &[9, 12, 0, 3, 0, 0]);
        assert_eq!(&turn[25..], &strip[25..]);
        assert_eq!(directions(&turn), 0);
        let original = turn;
        assert!(!render(&mut turn, 1));
        assert_eq!(turn, original);
        assert!(render(&mut strip, 1));
        assert_eq!(&strip[3..5], &[13, 13]);
    }

    #[test]
    fn rejects_corrupt_pockets_foreign_groups_and_precoloured_rows() {
        let mut frame = [0; HEAD];
        frame[..5].copy_from_slice(&[0xf1, 2, 0, 1, 5]);
        frame[19..25].copy_from_slice(&[1, 0, 0, 16, 18, 0]);
        assert_eq!(directions(&frame), 3);
        for size in 0..HEAD {
            assert_eq!(directions(&frame[..size]), 0);
        }
        for (at, value) in [
            (0, 0),
            (1, 0),
            (1, 17),
            (2, 0x11),
            (3, 2),
            (4, 21),
            (22, 9),
            (24, 1),
        ] {
            let mut bad = frame;
            bad[at] = value;
            assert_eq!(directions(&bad), 0);
            let before = bad;
            assert!(!render(&mut bad, 2));
            assert_eq!(before, bad);
        }
    }

    #[test]
    fn distance_rounding_and_bridge_are_distinct() {
        assert_eq!(observed(100, 75).assess(), Turn);
        assert_eq!(observed(100, 125).assess(), Turn);
        assert_eq!(observed(100, 126).assess(), NoMatch);
        assert_eq!(observed(100, 135).assess(), NoMatch);
        assert_eq!(observed(100, 136).assess(), Through);
        assert_eq!(observed(1000, 1000).assess(), NoMatch);
        assert_eq!(observed(1000, 1235).assess(), NoMatch);
        assert_eq!(observed(1000, 1236).assess(), Through);
        let mut sample = observed(100, 55);
        sample.flags |= SAME_TURN;
        assert_eq!(sample.assess(), BridgeDrift);
        sample.phone_m = 54;
        assert_eq!(sample.assess(), NoMatch);
        sample.flags &= !PAIRED;
        assert_eq!(sample.assess(), BridgeAge);
    }

    #[test]
    fn speed_aligns_two_clocks_and_stale_samples_never_create_a_turn() {
        let mut s = observed(30, 60);
        s.kmh = 36;
        s.phone_age = 1000;
        assert_eq!(s.assess(), Turn);
        s.stock_age = 2000;
        assert_eq!(s.assess(), Through);
        s.stock_age = 2501;
        assert_eq!(s.assess(), BridgeAge);
        s.stock_age = 3000;
        assert_eq!(s.assess(), Unreliable);
        s.flags |= STOPPED;
        assert_eq!(s.assess(), BridgeAge);
        s.kmh = -1;
        s.stock_age = 749;
        assert_eq!(s.assess(), Unreliable);
        s.stock_age = 750;
        assert_eq!(s.assess(), NoMatch);
        s.kmh = 36;
        s.phone_age = 2501;
        assert_eq!(s.assess(), NoMatch);
        s.phone_age = 600001;
        assert_eq!(s.assess(), Unreliable);
    }
}
