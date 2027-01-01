// SPDX-License-Identifier: GPL-3.0-or-later
//! 0x5201 route / 0x5202 detail handoff. A generation can contain several
//! components. Every callback may replace the remaining components' data.
use super::tbt_distance::FRESH_MS;

const HOLD: i32 = -1;
const OLD_LIST: i32 = -2;
const WAIT_DISTANCE: i32 = -3;

fn fresh(now: i64, at: i64) -> bool {
    (0..=FRESH_MS).contains(&now.saturating_sub(at))
}

// Retire pending, invalidate distance, clear output, request once, mark,
// replace pending, renew latest time, mark the original pending's refresh.
fn update(kind: i32, flags: i32, pending: i32, now: i64, first: i64) -> i32 {
    if kind == OLD_LIST {
        return 0;
    }
    let mut action = if flags & 1 != 0 { 4 } else { 0 }; // active component moved
    let refresh = flags & 8 != 0;
    if kind == WAIT_DISTANCE {
        return action | 1;
    }
    if kind == HOLD || kind == 0 {
        action |= if kind == HOLD { 2 } else { 4 };
        return action | 1 | 16 | if flags & 4 == 0 && refresh { 8 } else { 0 };
    }
    if flags & 2 != 0 {
        return action | 1;
    } // has approved maneuver
    if pending & 63 != 63 {
        return action | 32;
    }
    if kind != 2 {
        action |= 64;
    }
    if !fresh(now, first) && pending & 64 == 0 {
        action |= 128;
        if refresh {
            action |= 8;
        }
    }
    action
}

// Scope and index are checked before deciding whether to reserve a
// missing map (pre), consume a waiting component (detail), or re-query.
fn detail(pre: bool, flags: i32, state: i32, index: i32, expected: i32, now: i64, at: i64) -> i32 {
    if flags & 1 == 0 {
        return 0;
    } // not ours
    if flags & 2 == 0 {
        return if pre { 0 } else { 1 };
    }
    if index != expected || !(0..=65535).contains(&index) {
        return 0;
    }
    let timely = fresh(now, at);
    if pre {
        return i32::from(timely && flags & 4 == 0);
    }
    let live = flags & 8 != 0 && state > 0;
    if !timely {
        return if live { 3 } else { 1 };
    }
    if live && flags & 48 == 48 {
        5
    } else {
        0
    }
}

// Revalidate after each lock-free OEM call, even when the route object
// itself did not change. Losing either the detail or its distance stamp
// invalidates a reservation; another component cannot renew its age.
fn commit(flags: i32, kind: i32, meters: i32, now: i64, at: i64) -> i32 {
    if flags & 7 != 7 {
        return 0;
    }
    if !fresh(now, at) {
        return 2;
    }
    if flags & 0xfff != 0xfff {
        return 0;
    }
    if meters >= 0 && (kind == 5 || flags & 4096 == 0) {
        3
    } else {
        1
    }
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        // matched, poisoned, explicit list, same index and complete list
        580 => match (a, b, c, d) {
            (1, 1, 0, _) => 0,
            (1, 0, _, 1) => 1,
            _ => 2,
        },
        // projection's early return flags: handoff, distance, owned
        // output, and the diagnostic reason in the upper byte.
        581 => match a {
            OLD_LIST => 1 << 8,
            WAIT_DISTANCE => (2 << 8) | 4,
            HOLD => (4 << 8) | 3,
            0 => (2 << 8) | 3 | if b == 1 { 4 } else { 0 },
            _ => 0,
        },
        582 if (-3..=5).contains(&a) && (0..16).contains(&b) && (0..128).contains(&c) => {
            update(a, b, c, x, y)
        }
        583 | 584 if (0..64).contains(&a) => detail(op == 583, a, b, c, d, x, y),
        585 if (0..8192).contains(&a) => commit(a, b, c, x, y),
        // Only a precise, non-inferred representation can be reused.
        586 => i32::from(
            a != 0
                && b != 0
                && c & 1 != 0
                && c & 2 == 0
                && (c & 4 == 0 || (c & 8 != 0 && d == 0 && x == 0)),
        ),
        // Resolve the route state before mutating per-component caches.
        587 => match () {
            _ if a == 0 => 3,
            _ if a == 2 && c != 0 && d != 0 => 2,
            _ if a < 0 || !(0..=65535).contains(&b) => 1,
            _ => 0,
        },
        588 => i32::from(a == 31 && b == 0 && c == 0),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn every_component_needs_a_current_receipt() {
        for t in [0, 10_000] {
            assert_eq!(commit(8191, 1, 99, t, 0), 1);
            assert_eq!(commit(8191, 5, 99, t, 0), 3);
            for bit in 0..12 {
                assert_eq!(commit(8191 ^ (1 << bit), 1, 99, t, 0), 0);
            }
        }
        assert_eq!(commit(8191, 1, 99, 10_001, 0), 2);
        assert_eq!(commit(8191, 1, 99, 0, 1), 2);
        assert_eq!(detail(false, 59, 1, 0, 0, 10000, 0), 5);
        assert_eq!(detail(false, 59, 1, 0, 0, 10001, 0), 3);
        assert_eq!(detail(false, 59, 1, 1, 0, 10001, 0), 0);
        assert_eq!(detail(true, 3, 0, 1, 1, 10000, 0), 1);
        assert_eq!(detail(true, 3, 0, 1, 1, 10001, 0), 0);
    }
    #[test]
    fn held_turn_refreshes_once_and_repeated_displays_keep_first_clock() {
        assert_eq!(update(HOLD, 8, 0, 10, 0), 27);
        assert_eq!(update(HOLD, 12, 0, 10, 0), 19);
        assert_eq!(update(OLD_LIST, 9, 0, 12, 0), 0);
        assert_eq!(update(WAIT_DISTANCE, 9, 0, 12, 0), 5);
        assert_eq!(update(1, 8, 63, 10001, 0), 64 | 8 | 128);
        assert_eq!(update(2, 8, 127, 10001, 0), 0);
        assert_eq!(update(2, 8, 0, 12, 11), 32);
        for flags in 0..=15 {
            assert_eq!(
                decide(586, 4, 1, flags, 0, 0, 0),
                i32::from(flags & 3 == 1 && (flags & 4 == 0 || flags & 8 != 0))
            );
        }
    }
}
