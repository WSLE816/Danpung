// SPDX-License-Identifier: GPL-3.0-or-later
//! A PhoneProjection tap is a sequence of observations, then exactly one
//! commit. Never perform Binder I/O or copy private identities into the plan.
//! The Java caller checks that the ticket is still current at each mutation.
use crate::handover;

const START: i32 = 0;
const SLOTS: i32 = 1;
const OTHER: i32 = 2;
const WIRED: i32 = 3;
const KEEP: i32 = 4;
const SOLE: i32 = 5;
const SELF: i32 = 6;
const DUAL: i32 = 7;

const CLEAR_OTHER: i32 = 1;
const MARK_BUSY: i32 = 2;
const WATCH: i32 = 4;
const RESUME_AA: i32 = 8;
const EMPTY: i32 = 16;
const FIRST: i32 = 32;

// Header = reason, other protocol, effects, route, sole reason. The
// remaining words bind the surrounding observations to one transaction.
#[inline(never)]
pub(crate) fn probe(event: i32, a: i32, b: i32, w: &mut [i32], x: i64, _y: i64) -> Option<i64> {
    let [reason, other, flags, route, sole, kind, slot, link, status, path, holders, pending] = w
    else {
        return None;
    };
    // Before the probe chain, require both service records to belong to the
    // user observed by this tap. A missing record has its own trace reason.
    if event == 8 && *pending == 0 {
        match a {
            15 => return Some(1),
            _ if a & 1 == 0 => *reason = 1,
            _ if a & 2 == 0 => *reason = 2,
            _ => *reason = 3,
        }
        return Some(0);
    }
    // Only a committed ticket can cancel a timer. A sole live holder is
    // checked before select(), self/dual holders after select().
    if event == 9 && *pending == -1 {
        return Some(i64::from(match (a, b, x) {
            (SOLE, 0, -1) => *sole,
            (SELF, 0, 0) | (DUAL, 0, 0 | 1) =>
                handover::decide(524, *kind, i32::from(a == DUAL), 0, 0, 0, 0),
            _ => 0,
        }));
    }
    if event != *pending {
        return None;
    }
    *pending = -1;
    let mut next = 0;
    match event {
        START => {
            *other = if matches!(*kind, 1 | 2) {
                3i32.wrapping_sub(*kind)
            } else {
                0
            };
            *path = handover::decide(520, *reason, *kind, *slot, *link, x, i64::from(*status));
            if handover::decide(525, *reason, *kind, *slot, a, 0, 0) == 1 {
                *flags |= RESUME_AA;
            }
            next = match *path {
                1 => OTHER,
                2 | 3 => SLOTS,
                _ => 0,
            };
        }
        SLOTS if (0..=3).contains(&a) => {
            *holders = a;
            if *path == 3 {
                if a == 0 {
                    next = WIRED;
                }
            } else {
                *sole = super::decide(106, *kind, a, 0, 0, 0, 0);
                next = match *sole {
                    0 => OTHER,
                    n if n > 0 => SOLE,
                    _ => 0,
                };
            }
        }
        OTHER => {
            if *path == 1 {
                if a == 0 {
                    *reason = 17;
                }
            } else {
                match handover::decide(521, *other, a, b, *holders & 1, 0, 0) {
                    -13 => *flags |= MARK_BUSY,
                    -24 => next = WIRED,
                    n if n > 0 => *reason = n,
                    _ => return None,
                }
            }
            if super::decide(109, *reason, b, x as i32, 0, 0, 0) == 1 {
                *flags |= FIRST | WATCH;
            }
        }
        WIRED => {
            if a == 1 {
                *reason = 24;
                *flags |= CLEAR_OTHER | WATCH;
            }
        }
        KEEP => {
            *pending = -1;
            return Some(
                if handover::decide(523, *reason, *kind, *status, a, 0, 0) == 3 {
                    DUAL as i64
                } else {
                    0
                },
            );
        }
        _ => return None,
    }
    if next != 0 && next != SOLE {
        *pending = next;
        return Some(i64::from(next));
    }
    *route = super::request::decide(699, *reason, 0, 0, 0, 0, 0);
    if matches!(*route, 2 | 3) {
        *flags |= EMPTY;
    }
    if next == 0 {
        next = match handover::decide(523, *reason, *kind, *status, -2, 0, 0) {
            1 => SELF,
            2 => KEEP,
            _ => 0,
        };
    }
    if next == KEEP {
        *pending = KEEP;
    }
    Some(i64::from(next))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn run(v: &mut [i32; 12], event: i32, a: i32, b: i32, x: i64) -> i32 {
        probe(event, a, b, v, x, 0).unwrap() as i32
    }
    #[test]
    fn selection_uses_its_own_slot_and_timer() {
        for facts in 0..16 {
            let mut v = [0; 12];
            assert_eq!(run(&mut v, 8, facts, 0, 0), i32::from(facts == 15));
            let reason = if facts & 1 == 0 { 1 } else if facts & 2 == 0 { 2 }
                else if facts != 15 { 3 } else { 0 };
            assert_eq!(v[0], reason);
        }
        for kind in [1, 2] {
            let mut v = [8, 0, 0, 0, 0, kind, 0, 0, 0, 0, 0, 0];
            assert_eq!(run(&mut v, START, 0, 0, 1), SLOTS);
            assert_eq!(run(&mut v, SLOTS, kind, 0, 0), SOLE);
            assert_eq!(run(&mut v, 9, SOLE, 0, -1), if kind == 1 {25} else {21});
            assert_eq!(run(&mut v, 9, SOLE, 0, 1), 0);
            assert_eq!(run(&mut v, 9, SELF, 0, 1), 0);
            assert_eq!(run(&mut v, 9, SELF, 0, 0), if kind == 1 {19} else {21});
            assert_eq!(run(&mut v, 9, DUAL, 0, 1), if kind == 1 {22} else {23});
            for why in 1..=15 {
                for kind in [SOLE, SELF, DUAL] {
                    assert_eq!(run(&mut v, 9, kind, why, 0), 0);
                }
            }
        }
    }
    #[test]
    fn no_probe_can_convert_a_bare_slot_into_a_live_holder() {
        for kind in [1, 2] {
            for mask in 0..4 {
                let mut v = [8, 0, 0, 0, 0, kind, 0, 0, 0, 0, 0, 0];
                assert_eq!(run(&mut v, START, 0, 0, 1), SLOTS);
                assert_eq!(probe(WIRED, 1, 0, &mut v, 0, 0), None);
                let step = run(&mut v, SLOTS, mask, 0, 0);
                if mask == kind {
                    assert_eq!(step, SOLE);
                    assert_eq!(v[4], if kind == 1 { 25 } else { 21 });
                } else if mask & kind == 0 {
                    assert_eq!(step, OTHER);
                    assert_eq!(run(&mut v, OTHER, 0, 3 - kind, 6), 0);
                    assert_eq!(v[3], 2);
                    assert_eq!(v[2], EMPTY | FIRST | WATCH);
                } else {
                    assert_eq!(step, 0);
                    assert_eq!(v[3], 0);
                }
            }
        }
    }
    #[test]
    fn only_a_verified_wired_link_gets_wired_dispatch() {
        for live in [0, 1] {
            let mut v = [9, 0, 0, 0, 0, 2, 1, 0, 2, 0, 0, 0];
            assert_eq!(run(&mut v, START, 1, 0, 1), SLOTS);
            assert_eq!(run(&mut v, SLOTS, 0, 0, 0), WIRED);
            assert_eq!(run(&mut v, WIRED, live, 0, 0), 0);
            assert_eq!(v[3], 3 * live);
            assert_eq!(v[2], (EMPTY | WATCH | CLEAR_OTHER) * live);
        }
    }
    #[test]
    fn dual_and_self_reselection_still_require_a_live_verdict() {
        let mut v = [13, 0, 0, 0, 0, 1, 1, 1, 3, 0, 0, 0];
        assert_eq!(run(&mut v, START, 0, 0, 1), OTHER);
        assert_eq!(run(&mut v, OTHER, 0, 3, 6), KEEP);
        assert_eq!(run(&mut v, KEEP, 1, 0, 0), DUAL);
        assert_eq!(v[3], 1);
        assert_eq!(probe(KEEP, 1, 0, &mut v, 0, 0), None);
        let mut v = [13, 0, 0, 0, 0, 1, 1, 1, 3, 0, 0, 0];
        assert_eq!(run(&mut v, START, 0, 0, 1), OTHER);
        assert_eq!(run(&mut v, OTHER, 4, 1, 6), SELF);
        assert_eq!(v[3], 0);
    }
}
