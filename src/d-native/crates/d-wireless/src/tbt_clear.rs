// SPDX-License-Identifier: GPL-3.0-or-later
//! One set of retry clocks per successful DiPO output. A replacement gets
//! a new record, even if it uses the same cluster and component.
pub(crate) mod journal;

const RETRY: i64 = 250;
const LIMIT: i32 = 8;
const DISTANCE: i32 = 1;
const HUD: i32 = 2;
const MAIN: i32 = 4;
const TRIP: i32 = 8;
const PASSED: i32 = 16;
const GIVEN_UP: i32 = 32;
const ONLY: i32 = 64;
const BLANKING: i32 = 128;
const PENDING: i32 = 256;

fn visible(flags: i32) -> i32 {
    flags & if flags & PASSED == 0 { 15 } else { 7 }
}
fn settled(flags: i32) -> i64 {
    let mut result = 0;
    if flags & ONLY != 0 {
        if flags & DISTANCE == 0 {
            result |= 1;
        }
    } else if flags & (MAIN | GIVEN_UP | TRIP) == 0
        && (flags & (HUD | DISTANCE) == 0 || flags & BLANKING != 0)
    {
        result |= 2;
    }
    if flags & PENDING != 0 && visible(flags) != 0 {
        result |= RETRY << 8;
    }
    result
}

// Return only actions for the completed slot. Java invokes platform effects
// and rechecks the owner after each call. A failed HUD clear must not erase
// the resend cache, and a failed main must never confirm arrival.
const FORGET_LIST: i64 = 16;
const RELEASE_MAIN: i64 = 32;
const STOP_MAIN: i64 = 64;
const INVALIDATE: i64 = 128;
fn completion(slot: i32, event: i32) -> Option<i64> {
    let cleared = 1i64.checked_shl(slot as u32)?;
    Some(
        cleared
            | match (slot, event) {
                (1, 1) => FORGET_LIST,
                (2, 1) => RELEASE_MAIN,
                (2, 2) => STOP_MAIN,
                (2, 3) => STOP_MAIN | INVALIDATE,
                (0..=3, 1 | 2) => 0,
                _ => return None,
            },
    )
}

// Each slot stores attempts and a split last-failure time. Failed Binder
// calls debit only that slot. Unknown main writes are never retried.
pub(super) fn update(
    event: i32,
    slot: i32,
    flags: i32,
    state: &mut [i32],
    now: i64,
) -> Option<i64> {
    if !(0..512).contains(&flags) || state.len() != 12 {
        return None;
    }
    if event == 4 {
        return Some(settled(flags));
    }
    let index = usize::try_from(slot).ok()?;
    let [attempts, lo, hi] = state.as_chunks_mut::<3>().0.get_mut(index)?;
    if !(0..=LIMIT).contains(attempts) {
        return None;
    }
    let present = visible(flags) & 1i32.checked_shl(slot as u32)? != 0;
    let last = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    Some(match event {
        0 => i64::from(
            present
                && *attempts < LIMIT
                && (*attempts == 0 || now < last || now.saturating_sub(last) >= RETRY),
        ),
        1 | 3 => completion(slot, event)?,
        2 => {
            *lo = now as i32;
            *hi = (now >> 32) as i32;
            *attempts = attempts.saturating_add(1).min(LIMIT);
            if *attempts < LIMIT {
                0
            } else {
                completion(slot, event)?
            }
        }
        // Passage report. 1 is a completed blank, -1 a failed or uncertain one.
        5 if slot == 2 && flags & GIVEN_UP != 0 => -1,
        5 if *attempts > 0 => -1,
        5 => i64::from(!present),
        _ => return None,
    })
}

// Output receipts include the CP lane separately. Bits 0..3 are also the
// slot order for guarded retries (distance, turn list, main, trip).
const LANE: i32 = 16;
const OUTPUTS: i32 = 31;
const FORGET_LANE: i32 = 32;
const DISTANCE_END: i32 = 64;

// Recompute after each Binder result. The Java monitor prevents concurrent
// delivery but not synchronous re-entry. Never act on a different receipt.
fn expiry(outputs: i32, only: bool) -> i32 {
    if only && outputs & LANE != 0 {
        return LANE | FORGET_LANE;
    }
    if outputs & DISTANCE != 0 {
        return if only {
            DISTANCE | DISTANCE_END
        } else {
            DISTANCE
        };
    }
    if outputs & LANE != 0 {
        return LANE;
    }
    if outputs & HUD != 0 {
        return HUD;
    }
    if outputs & TRIP != 0 {
        return TRIP;
    }
    outputs & MAIN
}

// Release a normal session, including when an opaque owner has gone away.
// Reject an obsolete receiver, a saved arrival or an already expired view.
fn release(outputs: i32, flags: i32) -> bool {
    let same = flags & 2 != 0;
    if !same {
        return flags & 1 == 0;
    }
    !(flags & 4 != 0 && outputs & (MAIN | TRIP) == 0 || flags & 8 != 0 && outputs == 0)
}

fn written(outputs: i32, event: i32, value: i32) -> i32 {
    let (mask, set) = match event {
        0 => return outputs & (MAIN | TRIP), // source reset, preserve clear receipts
        1 => (TRIP, true),
        2 if outputs & MAIN != 0 || value == 1 => (DISTANCE, true),
        0xf1 if outputs & MAIN != 0 => (LANE, value > 0),
        0xf2 if outputs & MAIN != 0 => (HUD, value > 2),
        _ => return outputs,
    };
    if set {
        outputs | mask
    } else {
        outputs & !mask
    }
}

#[cfg(test)]
mod lifetime_tests {
    use super::*;
    #[test]
    fn expire_in_owner_order_for_every_output_set() {
        for receipts in 0..=31 {
            for only in [false, true] {
                let mut bits = receipts;
                for slot in if only {
                    [LANE, DISTANCE, 0, 0, 0]
                } else {
                    [DISTANCE, LANE, HUD, TRIP, MAIN]
                } {
                    if bits & slot == 0 {
                        continue;
                    }
                    let action = expiry(bits, only);
                    assert_eq!(action & 31, slot);
                    assert_eq!(action & 32 != 0, only && slot == LANE);
                    assert_eq!(action & 64 != 0, only && slot == DISTANCE);
                    bits &= !slot;
                }
                if !only {
                    assert_eq!(expiry(bits, false), 0);
                }
            }
            for flags in 0..16 {
                let valid = if flags & 2 == 0 {
                    flags & 1 == 0
                } else {
                    !(flags & 4 != 0 && receipts & 12 == 0 || flags & 8 != 0 && receipts == 0)
                };
                assert_eq!(release(receipts, flags), valid);
            }
            assert_eq!(written(receipts, 0, 0), receipts & 12);
            assert_eq!(written(receipts, 1, 0), receipts | 8);
        }
        assert_eq!(written(4, 0xf1, 3), 20);
        assert_eq!(written(20, 0xf1, 0), 4);
        assert_eq!(written(4, 0xf2, 2), 4);
        assert_eq!(written(4, 0xf2, 3), 6);
        assert_eq!(written(0, 2, 1), 1);
        assert_eq!(written(0, 2, 0), 0);
    }
}

pub(super) fn policy(op: i32, a: i32, b: i32, c: i32, x: i64, y: i64) -> i32 {
    match op {
        605 if (0..=OUTPUTS).contains(&a) => i32::from(release(a, b)),
        // Publication of a recurring bar needs a currently owned main
        // write. Never renew a held turn or the cleared state of a known step.
        606 if a & MAIN != 0 && b & 3 == 1 => match (b & 4 != 0, c) {
            (true, 0) => 0,
            (true, _) => 2,
            _ => 1,
        },
        606 => 0,
        // A live distance-only receipt can authorize exactly its HUD distance.
        601 if a == 63 && b & ONLY != 0 => i32::from(b & DISTANCE != 0 && c & 1 != 0),
        601 if a == 63 => i32::from(
            c & 6 == 6
                && (b & (HUD | DISTANCE) != 0
                    || b & GIVEN_UP == 0 && (b & MAIN != 0 || b & PASSED != 0 && c & 8 == 0)),
        ),
        601 => 0,
        // Scope identity and the last observation are independent. A short
        // disable or post-clear tolerance cannot renew the distance age.
        602 => i32::from(
            a & 7 == 7
                && (0..=2500).contains(&x)
                && (a & 8 != 0 || a & 16 != 0 && (0..=500).contains(&y))
                && (a & 32 == 0 || (0..=500).contains(&b)),
        ),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn independently_bounded_clear_clocks_and_terminal_unknown() {
        let mut data = [0; 12];
        for slot in 0..4 {
            assert_eq!(update(0, slot, 15, &mut data, 0), Some(1));
            for count in 1..=8 {
                let t = (1i64 << 38) + count * 250;
                let result = update(2, slot, 15, &mut data, t);
                assert_eq!(
                    result,
                    Some(if count < 8 {
                        0
                    } else {
                        match slot {
                            0 => 1,
                            1 => 2,
                            2 => 68,
                            _ => 8,
                        }
                    })
                );
                assert_eq!(update(0, slot, 15, &mut data, t + 249), Some(0));
                assert_eq!(
                    update(0, slot, 15, &mut data, t + 250),
                    Some(i64::from(count < 8))
                );
            }
        }
        assert_eq!(update(0, 3, 15 | PASSED, &mut [0; 12], 0), Some(0));
        for (slot, expected) in [(0, 1), (1, 18), (2, 36), (3, 8)] {
            assert_eq!(update(1, slot, 15, &mut [0; 12], 1), Some(expected));
            assert_eq!(
                update(3, slot, 15, &mut [0; 12], 1),
                if slot == 2 { Some(196) } else { None }
            );
        }
        assert_eq!(settled(PENDING | MAIN), 250 << 8);
        assert_eq!(settled(PENDING | TRIP | PASSED), 0);
        assert_eq!(settled(GIVEN_UP), 0);
        assert_eq!(settled(BLANKING | HUD), 2);
    }
    #[test]
    fn arrival_and_ownership_are_not_interchangeable() {
        for mask in 0..63 {
            assert_eq!(policy(601, mask, MAIN, 6, 0, 0), 0);
        }
        assert_eq!(policy(601, 63, MAIN, 6, 0, 0), 1);
        assert_eq!(policy(601, 63, MAIN | GIVEN_UP, 6, 0, 0), 0);
        assert_eq!(policy(601, 63, DISTANCE | ONLY, 6, 0, 0), 0);
        assert_eq!(policy(601, 63, DISTANCE | ONLY, 1, 0, 0), 1);
        assert_eq!(policy(602, 55, 500, 0, 2500, 500), 1);
        assert_eq!(policy(602, 55, 501, 0, 2500, 500), 0);
        assert_eq!(policy(602, 55, 500, 0, 2501, 500), 0);
        assert_eq!(policy(602, 55, 500, 0, 2500, -1), 0);
    }
}
