// SPDX-License-Identifier: GPL-3.0-or-later
//! Scalar decisions for a single CP maneuver. DiPO holds object references and
//! the anchor for each route. Never infer travel from a change in precision.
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
        92 => i32::from((0..=JOIN_MS).contains(&x)),
        // Expire a rounded hold only on an unambiguous later sample.
        93 => i32::from((if x != 0 { y != 0 } else { coarse(c, d) }) && !passed(a, b, d)),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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
