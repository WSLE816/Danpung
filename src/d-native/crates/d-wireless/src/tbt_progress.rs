// SPDX-License-Identifier: GPL-3.0-or-later
//! Per-route CP maneuver state. DiPO supplies object identity and a storage
//! slot per route. Never infer travel from a change in precision.
const JOIN_MS: i64 = 5_000;
const JITTER: i64 = 2;

fn slack(trip: i32) -> i64 {
    if trip >= 1000 && trip % 1000 == 0 {
        999
    } else if trip >= 1000 && trip % 100 == 0 {
        99
    } else {
        0
    }
}

fn coarse(prior: i32, trip: i32) -> bool {
    let window = slack(trip);
    window > 0 && i64::from(prior).saturating_sub(i64::from(trip)).abs() <= window
}

fn passed(anchor: i32, leg: i32, trip: i32) -> bool {
    trip >= 0
        && leg > 0
        && slack(trip) == 0
        && i64::from(anchor)
            .saturating_sub(slack(anchor))
            .saturating_sub(i64::from(trip))
            >= i64::from(leg)
}

// Return the remaining metres or a negative state. Never synthesize arrival.
// -2: crossed the anchor, -3: discontinuity, -1: no trustworthy measurement.
fn remaining(anchor: i32, leg: i32, prior: i32, trip: i32) -> i32 {
    if i64::from(trip).saturating_sub(i64::from(prior)) > JITTER {
        return -3;
    }
    let traveled = i64::from(anchor).saturating_sub(i64::from(prior.min(trip)));
    if traveled < 0 || traveled >= i64::from(leg) {
        return -2;
    }
    leg.saturating_sub(traveled as i32)
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        75 => i32::from(coarse(a, b)),
        76 => i32::from(passed(a, b, c)),
        77 => remaining(a, b, c, d),
        78 => i32::from((0..=JOIN_MS).contains(&x) && a > 0 && a <= b),
        // Require the same approved, bound detail and an independently
        // verified distance from the current 0x5201, never an old HUD receipt.
        79 => i32::from(matches!(a, 1 | 3) && b > 0 && b <= 99_999_999 && b == c && d == 1),
        // The current index is the start of this list or a witnessed advance.
        90 => i32::from(a == 0 || (b >= 0 && c <= d && (x & 1 != 0 || (x & 2 != 0 && a > b)))),
        // A delayed companion detail can join only an unpassed leg.
        91 => i32::from(
            a > 0 && c <= a && b <= a && (0..=JOIN_MS).contains(&x) && remaining(a, b, d, c) > 0,
        ),
        // Age for replacing a changed detail, never wall-clock time.
        92 => i32::from(a == b && c & !63 == 0 && c & 1 != 0 && c & 6 != 0
            && (c & 8 != 0 || c & 48 == 48)
            && (0..=JOIN_MS).contains(&x.saturating_sub(y))),
        // Expire a rounded hold only on an unambiguous later sample.
        93 => i32::from((if x != 0 { y != 0 } else { coarse(c, d) }) && !passed(a, b, d)),
        _ => -1,
    }
}

// The route owns one array. No process-global map, no object handle across JNI.
// Layout 0..11: flags, component, index, type, leg, sequence (lo,hi),
// initial trip/leg, last trip, entry trip and result. 12..15 are inputs.
const BLOCKED: i32 = 1;
const ANCHOR: i32 = 2;
const UNANCHORED: i32 = 4;
const ENTRY: i32 = 8;
const OVERRUN: i32 = 16;
const ROUNDED: i32 = 32;

pub(super) fn bounds(s: &[i32; 16], component: i32, index: i32) -> i64 {
    if s[0] & OVERRUN == 0 {
        0
    } else if index >= 0 && s[1] == component && s[2] == index && s[0] & ROUNDED != 0 {
        3
    } else {
        1
    }
}

fn forget_entry(state: &mut [i32; 16]) {
    state[0] &= !ENTRY;
    state[10] = -1;
}

fn invalidate(state: &mut [i32; 16]) {
    state[0] = (state[0] | BLOCKED) & !(ANCHOR | UNANCHORED);
    forget_entry(state);
}

fn anchor(state: &mut [i32; 16], trip: i32, leg: i32) {
    state[0] = (state[0] | ANCHOR) & !(OVERRUN | BLOCKED | UNANCHORED);
    state[7] = trip;
    state[8] = leg;
}

// Return 1 when the Android side may bind this detail to the route.
// A returned 1 alone never certifies an estimate. Slot 11 must be positive.
pub(super) fn update(
    op: i32,
    component: i32,
    index: i32,
    kind: i32,
    data: &mut [i32],
    seq: i64,
    age: i64,
) -> Option<i64> {
    let s: &mut [i32; 16] = data.try_into().ok()?;
    if s[0] & !63 != 0 {
        return None;
    }
    s[11] = -1;
    if op == 15 {
        // The parser actually stored a new exact distance (including zero).
        s[0] = (s[0] | BLOCKED) & !(OVERRUN | UNANCHORED);
        forget_entry(s);
        return Some(0);
    }
    let (trip, raw, facts, leg) = (s[12], s[13], s[14], s[15]);
    if op != 14 || index < 0 || trip <= 0 || leg <= 0 || facts & !3 != 0 {
        return None;
    }
    if facts & 1 == 0 {
        invalidate(s);
        return Some(0);
    }
    if matches!(kind, 12 | 24 | 25) {
        return Some(0);
    }
    let step = s[1] != component || s[2] != index;
    let seq_lo = seq as i32;
    let seq_hi = (seq >> 32) as i32;
    let changed = kind != s[3] || leg != s[4];
    if step {
        s[0] &= !OVERRUN;
    }
    if step || changed || s[5] != seq_lo || s[6] != seq_hi {
        if facts & 2 == 0 {
            invalidate(s);
            return Some(0);
        }
        if step {
            let previous = if s[1] == component { s[2] } else { -1 };
            let seen = i64::from((s[0] >> 1) & 3);
            let start = decide(90, index, previous, trip, s[9], seen, 0) == 1;
            let fresh = decide(78, leg, trip, 0, 0, age, 0) == 1;
            s[1] = component;
            s[2] = index;
            s[7] = trip;
            s[8] = leg;
            s[9] = trip;
            s[10] = trip;
            s[0] = if start { ENTRY } else { 0 };
            s[0] |= if start && fresh { ANCHOR } else { BLOCKED };
            if !start && fresh {
                s[0] |= UNANCHORED;
            }
        } else if s[0] & (ANCHOR | BLOCKED) == ANCHOR {
            // A repeat of the same detail must not restart the countdown.
            if changed {
                if (0..=JOIN_MS).contains(&age) && leg <= trip {
                    anchor(s, trip, leg);
                    s[9] = trip;
                } else {
                    invalidate(s);
                }
            }
        } else if s[0] & ENTRY != 0 {
            if decide(91, s[10], leg, trip, s[9], age, 0) == 1 {
                anchor(s, s[10], leg);
                s[9] = s[9].min(trip);
            }
        } else if (0..=JOIN_MS).contains(&age) && leg <= trip {
            s[0] |= UNANCHORED;
        } else {
            s[0] &= !UNANCHORED;
        }
        s[3] = kind;
        s[4] = leg;
        s[5] = seq_lo;
        s[6] = seq_hi;
    }
    if raw >= 0 {
        anchor(s, trip, raw);
        s[9] = trip;
        if raw == 0 || raw > trip {
            s[0] |= BLOCKED;
        }
        if raw > trip {
            s[0] &= !ANCHOR;
        }
        forget_entry(s);
        return Some(1);
    }
    let prior = s[9];
    let left = remaining(s[7], s[8], prior, trip);
    s[9] = prior.min(trip);
    if left < 0 {
        s[0] |= BLOCKED;
        if s[0] & ANCHOR != 0 {
            let rounded = decide(
                93,
                s[7],
                s[8],
                prior,
                trip,
                i64::from(s[0] & OVERRUN),
                i64::from(s[0] & ROUNDED),
            ) == 1;
            s[0] = (s[0] & !ROUNDED) | OVERRUN | if rounded { ROUNDED } else { 0 };
            forget_entry(s);
        }
        if matches!(left, -3 | -1) {
            invalidate(s);
        }
    }
    if s[0] & (OVERRUN | ROUNDED) == (OVERRUN | ROUNDED) && passed(s[7], s[8], trip) {
        s[0] &= !ROUNDED;
    }
    if s[0] & BLOCKED == 0 {
        s[11] = left;
    }
    Some(1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn leg_age_cannot_override_any_scope_or_token_mismatch() {
        for flags in 0..128 {
            for age in [-1,0,5_000,5_001] {
                let valid = flags < 64 && flags & 1 == 1 && (flags & 2 != 0 || flags & 4 != 0)
                    && (flags & 8 != 0 || (flags & 16 != 0 && flags & 32 != 0));
                let t = i64::from(u32::MAX);
                assert_eq!(decide(92, 10, 10, flags, 0, t + age, t),
                    i32::from(valid && (0..=5_000).contains(&age)));
                assert_eq!(decide(92, 10, 11, flags, 0, t + age, t), 0);
            }
        }
    }

    #[test]
    fn one_leg_sequence_controls_the_floor_and_rounded_hold() {
        let mut s = [0, -1, -1, -1, -1, -1, -1, 0, 0, 0, -1, -1, 3241, -1, 3, 7];
        for (seq, trip, expected) in [(1, 3241, 7), (2, 3238, 4), (2, 3240, 4), (2, 3200, -1)] {
            s[12] = trip;
            assert_eq!(update(14, 1, 0, 1, &mut s, seq, 5), Some(1));
            assert_eq!(s[11], expected);
        }
        assert_eq!(s[0] & (OVERRUN | ROUNDED), OVERRUN | ROUNDED);
        s[12] = 3199;
        assert_eq!(update(14, 1, 0, 1, &mut s, 2, 5001), Some(1));
        assert_eq!(s[0] & (OVERRUN | ROUNDED), OVERRUN);
        assert_eq!(s[11], -1);
        assert_eq!(update(15, 0, 0, 0, &mut s, 0, 0), Some(0));
        assert_eq!(s[0] & (OVERRUN | ENTRY | BLOCKED), BLOCKED);
    }

    #[test]
    fn route_binding_and_explicit_distance_win() {
        let mut s = [0, -1, -1, -1, -1, -1, -1, 0, 0, 0, -1, -1, 3200, -1, 3, 55];
        assert_eq!(update(14, 1, 0, 1, &mut s, 1, 5001), Some(1));
        assert_eq!(s[11], -1);
        s[12] = 3190;
        assert_eq!(update(14, 1, 0, 1, &mut s, 0x1_0000_0001, 0), Some(1));
        assert_eq!(s[11], 45);
        s[13] = 0;
        assert_eq!(update(14, 1, 0, 1, &mut s, 2, 0), Some(1));
        assert_eq!(s[11], -1);
        s[13] = -1;
        assert_eq!(update(14, 1, 0, 1, &mut s, 2, 1), Some(1));
        assert_eq!(s[11], -1);
        s[14] = 1;
        assert_eq!(update(14, 1, 1, 1, &mut s, 3, 0), Some(0));
        s[14] = 2;
        assert_eq!(update(14, 1, 1, 1, &mut s, 3, 0), Some(0));
        assert_eq!(s[0] & ANCHOR, 0);
        s[14] = 3;
        for kind in [12, 24, 25] {
            assert_eq!(update(14, 1, 1, kind, &mut s, 4, 0), Some(0));
        }
        assert_eq!(update(14, 1, 1, 1, &mut [], 4, 0), None);
    }

    #[test]
    fn quantization_is_not_travel() {
        for (anchor, leg, trip) in [(3241, 7, 3200), (3154, 40, 3100), (17230, 170, 17000)] {
            assert!(coarse(anchor, trip));
            assert!(!passed(anchor, leg, trip));
            assert_eq!(remaining(anchor, leg, anchor, trip), -2);
        }
        assert!(passed(3154, 40, 3090));
        assert!(!coarse(3200, 3100));
        assert_eq!(remaining(3241, 7, 3238, 3240), 4);
        assert_eq!(remaining(3241, 7, 3238, 3241), -3);
    }

    #[test]
    fn cannot_authorize_old_distance_or_expired_detail() {
        assert_eq!(decide(79, 1, 369, 369, 1, 0, 0), 1);
        for (kind, m, verified, bound) in [
            (2, 369, 369, 1),
            (1, 29, 1500, 1),
            (1, 29, 29, 0),
            (1, 0, 0, 1),
        ] {
            assert_eq!(decide(79, kind, m, verified, bound, 0, 0), 0);
        }
        assert_eq!(decide(91, 3241, 7, 3237, 3237, 5000, 0), 1);
        assert_eq!(decide(91, 3241, 7, 3237, 3237, 5001, 0), 0);
        assert_eq!(decide(91, 3241, 7, 3234, 3234, 55, 0), 0);
    }
}
