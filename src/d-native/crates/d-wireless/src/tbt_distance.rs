// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay turn distance. Approval tokens, object identity and formatting stay in DiPO.
//! Ages are measured on the same monotonic clock. No timer or global route state.
pub(super) const FRESH_MS: i64 = 10_000;
pub(super) const HOLD_MS: i64 = 180_000;
const JUMP_M: i32 = 15;
// 0..99,999,999 m fit below bit 27. Only a first rounded pair may seed a
// higher display bound. The verified distance itself is still capped.
const COARSE_FIRST: i32 = 1 << 27;

// A different first index and the same item 10 can belong to two different turns.
// An old index needs confirmation before it can replace a current turn. On forward
// progress, require a fresh 0x5202 leg far longer than the last short approach.
fn transition(old: i32, new: i32, prior: i32, raw: i32, age: i64, leg: i64) -> i32 {
    if old == new || raw <= 0 || raw != prior || !(0..=FRESH_MS).contains(&age) {
        return 0;
    }
    if new < old {
        return 1;
    }
    if leg >= i64::from(raw).saturating_add(100) && leg >= i64::from(raw).saturating_mul(2) {
        return 2;
    }
    0
}

// A freshly parsed display pair can be more precise than the trip total. It may
// not resurrect an earlier leg or turn a rounded overrun into a new distance.
fn display(f: i32, prior: i32, rounded: i32) -> i32 {
    let fresh = f & 1 != 0;
    let coarse_first = fresh && prior > 0 && f & 14 == 0 && f & 16 != 0;
    let rising = f & 32 != 0 || (!coarse_first && f & 64 != 0);
    let contradicted = fresh && (rising || f & 128 != 0);
    let overrun = f & 256 != 0;
    if contradicted || !(0..=99_999_999).contains(&rounded) || f & 512 != 0 {
        return -1;
    }
    let meters = if fresh && !overrun && prior >= 0 {
        prior.min(rounded)
    } else {
        rounded
    };
    if coarse_first {
        meters | COARSE_FIRST
    } else {
        meters
    }
}

// 0 reject, 1 restore the verified distance, 2 keep its consistent display.
// Reject a partial pair or the replay of an earlier rejection.
fn replay(f: i32) -> i32 {
    if f & 15 != 0 || f & 48 == 0 {
        return 0;
    }
    if f & 64 != 0 {
        2
    } else {
        i32::from(f & 128 != 0)
    }
}

// A new exact/derived anchor may prove a reroute. Its old display history and
// unrelated companion maneuver cannot be carried to the new distance.
fn history(kind: i32, f: i32, meters: i32, prior: i32) -> i32 {
    let fresh = f & 1 != 0;
    let retain = kind == 0 && fresh && f & 2 != 0;
    let independent = matches!(kind, 1 | 3 | 5);
    let changed = f & 8 != 0;
    let jump = fresh
        && matches!(kind, 1 | 3)
        && prior >= 0
        && (meters > prior.saturating_add(JUMP_M) || (f & 4 == 0 || changed) && meters > prior);
    let carry = (kind != 0 || retain) && fresh && !jump;
    let bind = f & 16 != 0 && (changed || f & 32 == 0 || !(jump || carry && f & 64 != 0));
    let trusted = independent || fresh && (matches!(kind, 2 | 4) || retain) && f & 128 != 0;
    i32::from(retain) | (i32::from(carry) << 1) | (i32::from(bind) << 2) | (i32::from(trusted) << 3)
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        80 => i32::from((0..=FRESH_MS).contains(&x)),
        // item 10: -2 malformed, -1 absent. A confirmed arrival takes priority.
        81 if (-2..=99_999_999).contains(&a) && (0..4).contains(&b) => match () {
            _ if a == -2 => 0,
            _ if b & 1 != 0 => 5,
            _ if a < 0 => 3,
            _ => i32::from(b & 2 != 0),
        },
        // A replaced maneuver is independent of a stale display upper bound.
        82 if (0..4).contains(&a) => {
            i32::from(a & 1 != 0 || a & 2 != 0 && b >= 0 && c > b.saturating_add(JUMP_M))
        }
        83 if (0..=65535).contains(&a) && (0..=65535).contains(&b) => transition(a, b, c, d, x, y),
        84 if (0..1024).contains(&a) => display(a, b, c),
        85 if (0..256).contains(&a) => replay(a),
        // A hold requires an approved turn, the same successful output receipt,
        // intact maneuver geometry, and a rounded overrun, never bare elapsed time.
        86 if (0..64).contains(&a) => i32::from(a == 63 && (0..=HOLD_MS).contains(&x)),
        87 if (0..=5).contains(&a) && (0..256).contains(&b) => history(a, b, c, d),
        // Repeated copies in a single parser burst do not count as confirmation.
        88 if matches!(a, 1 | 2) => i32::from(x >= if a == 1 { 250 } else { 1500 }),
        89 => i32::from((0..=HOLD_MS).contains(&x)),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn turn_change_is_scoped_and_bounded() {
        assert_eq!(transition(3, 6, 29, 29, 900, 1500), 2);
        assert_eq!(transition(3, 6, 29, 1500, 901, 1500), 0);
        assert_eq!(transition(3, 6, 29, 29, 901, 49), 0);
        assert_eq!(transition(3, 6, 29, 29, 901, -1), 0);
        assert_eq!(transition(6, 0, 46, 46, 20, 7), 1);
        assert_eq!(transition(6, 0, 46, 400, 20, 7), 0);
        assert_eq!(transition(6, 0, 46, 46, 10_001, 7), 0);
        assert_eq!(transition(6, 0, 46, 46, -1, 7), 0);
        assert_eq!(transition(6, 6, 46, 46, 20, 500), 0);
        assert_eq!(transition(6, 0, 0, 0, 20, 7), 0);
        for (reason, last, first) in [(1, 249, 250), (2, 1499, 1500)] {
            assert_eq!(decide(88, reason, 0, 0, 0, last, 0), 0);
            assert_eq!(decide(88, reason, 0, 0, 0, first, 0), 1);
        }
    }

    #[test]
    fn unusable_distance_never_extends_a_hold() {
        assert_eq!(decide(81, -2, 1, 0, 0, 0, 0), 0);
        assert_eq!(decide(81, -1, 1, 0, 0, 0, 0), 5);
        assert_eq!(decide(81, 29, 0, 0, 0, 0, 0), 0);
        assert_eq!(decide(81, 29, 2, 0, 0, 0, 0), 1);
        assert_eq!(decide(81, -1, 0, 0, 0, 0, 0), 3);
        for facts in 0..64 {
            assert_eq!(
                decide(86, facts, 0, 0, 0, HOLD_MS, 0),
                i32::from(facts == 63)
            );
        }
        assert_eq!(decide(86, 63, 0, 0, 0, -1, 0), 0);
        assert_eq!(decide(86, 63, 0, 0, 0, 180_001, 0), 0);
        assert_eq!(decide(80, 0, 0, 0, 0, 10_001, 0), 0);
        assert_eq!(replay(16 | 64), 2);
        assert_eq!(replay(32 | 128), 1);
        assert_eq!(replay(16 | 64 | 1), 0);
        assert_eq!(display(1 | 16 | 64, 95, 100), COARSE_FIRST | 95);
        assert_eq!(display(0, 95, COARSE_FIRST), -1);
        assert_eq!(decide(89, 0, 0, 0, 0, HOLD_MS, 0), 1);
        assert_eq!(decide(89, 0, 0, 0, 0, 180_001, 0), 0);
        assert_eq!(display(1 | 16 | 64 | 2, 95, 100), -1);
        assert_eq!(display(1 | 256, 95, 100), 100);
        assert_eq!(history(1, 1 | 16 | 32, 200, 30), 8);
    }
}
