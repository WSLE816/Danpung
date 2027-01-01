// SPDX-License-Identifier: GPL-3.0-or-later
//! One journal belongs to a successful DiPO write. Java retains only
//! the weak references and passes this journal under the receiver lock.
//! A replacement write has its own journal, even on the same cluster.
use super::{expiry, update, written, DISTANCE, DISTANCE_END, MAIN, OUTPUTS, TRIP};
use crate::{tbt_late, tbt_receipt, tbt_turn};

const PASSED: i32 = 32;
const GIVE_UP: i32 = 64;
const ONLY: i32 = 128;
const PENDING: i32 = 256;
const RESET: i32 = 512;
const REUSE: i32 = 1024;
const SEMANTIC: i32 = 2048;
const EXPIRED: i32 = 4096;
const HELD: i32 = 8192;
const MASK: i32 = 16383;

// Retry history addresses four slots. Lane has its own revocation
// path and the application owns the temporary blanking transaction.
pub(crate) fn clear_view(flags: i32, blanking: bool) -> i32 {
    (flags & 15)
        | ((flags & (PASSED | GIVE_UP | ONLY)) >> 1)
        | (if blanking { super::BLANKING } else { 0 })
        | (flags & PENDING)
}

fn inherited(old: i32, same: bool, reused: bool) -> i32 {
    i32::from(old & super::HUD != 0)
        | (i32::from(old & super::LANE != 0) << 1)
        | (i32::from(old & DISTANCE != 0) << 2)
        | (old & TRIP)
        | (i32::from(old & ONLY != 0) << 4)
        | (i32::from(same) << 5)
        | (i32::from(old & SEMANTIC != 0) << 6)
        | (i32::from(reused) << 7)
}

fn clear(
    flags: &mut i32,
    history: &mut [i32],
    event: i32,
    slot: i32,
    blanking: i32,
    now: i64,
) -> Option<i64> {
    if !(0..=1).contains(&blanking) {
        return None;
    }
    let view = clear_view(*flags, blanking != 0);
    let effects = update(event, slot, view, history, now)?;
    if event == 4 {
        if effects & 1 != 0 {
            *flags &= !ONLY;
        }
        // A normal release doesn't own the retry queue.
        if slot == 1 && effects >> 8 == 0 {
            *flags &= !PENDING;
        }
    } else if (1..=3).contains(&event) && effects != 0 {
        *flags &= !(effects as i32 & 15);
        if effects & super::STOP_MAIN != 0 {
            *flags |= GIVE_UP;
        }
        if effects & super::INVALIDATE != 0 {
            *flags &= !REUSE;
        }
    }
    Some(effects)
}

fn semantics(
    flags: &mut i32,
    image: &mut [i32],
    raw: &[i32],
    icon: i32,
    witness: i32,
) -> Option<()> {
    let &[kind, driving, junction, angle, presence, state] = raw else {
        return None;
    };
    let inferred = kind == 0 && icon != 0 && witness & 2 != 0;
    let conditions = (witness & 13) | (i32::from(inferred) << 1);
    *flags &= !REUSE;
    if tbt_late::decide(586, icon, state, conditions, presence, angle.into(), 0) == 1 {
        *flags |= REUSE;
    }
    if witness & 4 == 0 {
        let turn = tbt_turn::decide(
            73,
            kind,
            driving,
            junction,
            angle,
            state.into(),
            i64::from(presence == 1),
        );
        if turn >= 0 {
            let [_, shape, direction, ..] = image else {
                return None;
            };
            *flags |= SEMANTIC;
            *shape = turn >> 16;
            *direction = turn & 65535;
        }
    }
    Some(())
}

// Input events 0 through 5 use the existing per-slot clear contract.
const SENT: i32 = 6;
const FACTS: i32 = 7;
const RETURNED: i32 = 8;
const BEGIN_DISTANCE: i32 = 9;
const END_DISTANCE: i32 = 10;
const PASSAGE: i32 = 11;
const BEGIN_CLEAR: i32 = 12;
const RELEASE: i32 = 13;
const EXPIRE_SLOT: i32 = 14;
const EXPIRE_ALL: i32 = 15;
const RETIRE: i32 = 16;
const INVALIDATE: i32 = 17;
const HOLD: i32 = 18;
const HANDOVER: i32 = 19;

// The eight image words and the six optional facts are independent. A
// missing maneuver must not lose evidence of a successful cluster write.
pub(crate) fn event(
    event: i32,
    slot: i32,
    arg: i32,
    journal: &mut [i32],
    at: i64,
    aux: i64,
) -> Option<i64> {
    let (image, rest) = journal.split_at_mut_checked(8)?;
    let (flags, tail) = rest.split_first_mut()?;
    let (history, facts) = tail.split_at_mut_checked(12)?;
    if facts.len() != 6 || !(0..=MASK).contains(flags) {
        return None;
    }
    match event {
        0..=5 if aux == 0 => return clear(flags, history, event, slot, arg, at),
        SENT if (0..=MASK).contains(&arg) && (0..=3).contains(&aux) => {
            let prior = inherited(arg, aux & 1 != 0, aux & 2 != 0);
            let result = tbt_receipt::written(slot, prior, at.try_into().ok()?, image)?;
            *flags = ((result as i32) >> 8) | if result & 16 != 0 { SEMANTIC } else { 0 };
            return Some(result & 32);
        }
        FACTS if (0..=15).contains(&arg) => semantics(flags, image, facts, slot, arg)?,
        RETURNED if slot == 0 => {
            *flags = (*flags & !(OUTPUTS | REUSE)) | written(*flags & OUTPUTS, 0, 0) | RESET
        }
        RETURNED => {
            let value = if slot == 2 {
                i32::from(*flags & ONLY != 0)
            } else {
                arg
            };
            *flags = (*flags & !OUTPUTS) | written(*flags & OUTPUTS, slot, value);
        }
        BEGIN_DISTANCE => {
            *image.first_mut()? = 0;
            *flags = (*flags | ONLY) & !REUSE;
        }
        END_DISTANCE => {
            if *flags & DISTANCE == 0 {
                *flags &= !ONLY;
            }
        }
        PASSAGE => {
            *flags &= !PASSED;
            if *flags & TRIP != 0 {
                *flags |= PASSED;
            }
        }
        BEGIN_CLEAR => {
            *flags = (*flags | PENDING) & !REUSE;
            if slot != 0 {
                *flags &= !PASSED;
            }
        }
        RELEASE => *flags &= !(PASSED | REUSE),
        EXPIRE_SLOT => {
            // Acknowledgement for the slot selected before a Binder call.
            if slot <= 0 || slot != expiry(*flags & OUTPUTS, *flags & ONLY != 0) {
                return None;
            }
            *flags &= !(slot & OUTPUTS);
            if slot & MAIN != 0 && arg < 0 {
                *flags = (*flags | GIVE_UP) & !REUSE;
            } else if slot & DISTANCE_END != 0 {
                *flags = (*flags | EXPIRED) & !ONLY;
            }
        }
        EXPIRE_ALL if *flags & OUTPUTS == 0 => *flags = (*flags | EXPIRED) & !REUSE,
        RETIRE => *flags &= !(REUSE | PENDING | OUTPUTS),
        INVALIDATE => *flags &= !REUSE,
        HOLD => *flags |= HELD,
        HANDOVER => *flags |= EXPIRED,
        _ => return None,
    }
    Some(1)
}

// Query without copying the array on every keepalive. Only the receipt
// word and the current ownership/equality evidence cross this entry.
pub(crate) fn query(op: i32, flags: i32, proof: i32, v: i32, x: i64, y: i64) -> i32 {
    if !(0..=MASK).contains(&flags) || i32::try_from(x).is_err() || i32::try_from(y).is_err() {
        return -1;
    }
    let outputs = flags & OUTPUTS;
    let main = flags & MAIN != 0;
    let semantic = flags & SEMANTIC != 0;
    let blocked = |m| flags & m != 0;
    match op {
        601 => super::policy(601, proof, clear_view(flags, false), v, 0, 0),
        604 => expiry(outputs, blocked(ONLY)),
        605 => super::policy(
            605,
            outputs,
            proof | (i32::from(blocked(EXPIRED)) << 3),
            0,
            0,
            0,
        ),
        606 => {
            let witness = (proof & 1) | (i32::from(blocked(HELD)) << 1) | ((proof & 2) << 1);
            super::policy(606, outputs, witness, v, 0, 0)
        }
        715 => tbt_receipt::decide(
            715,
            proof,
            i32::from(blocked(RESET | GIVE_UP | PENDING | HELD)),
            v,
            x as i32,
            0,
            0,
        ),
        768 => {
            let gate = if main && semantic {
                3 | (proof << 2)
            } else {
                0
            };
            tbt_receipt::decide(768, gate, v, x as i32, y as i32, 0, 0)
        }
        769 => {
            let valid = proof == 1
                && main
                && semantic
                && !blocked(ONLY | PENDING | EXPIRED | RESET | HELD | GIVE_UP);
            tbt_receipt::decide(769, if valid { 0x1ff } else { 0 }, v, 0, 0, 0, 0)
        }
        770 => {
            let valid = proof == 7 && main && semantic && !blocked(EXPIRED | RESET);
            tbt_receipt::decide(770, if valid { 0x7f } else { 0 }, v, x as i32, 0, 0, 0)
        }
        792 => {
            let valid =
                proof == 3 && !blocked(RESET | EXPIRED | MAIN | super::HUD | PENDING | GIVE_UP);
            tbt_receipt::decide(792, if valid { 3 } else { 0 }, v, x as i32, 0, 0, 0)
        }
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn new_maneuver_reuse_requires_native_evidence() {
        for same in 0..=15 {
            for present in [0, 1] {
                for kind in [0, 1, 7, 12, 25, 43] {
                    let mut s = [0; 27];
                    s[8] = MAIN;
                    s[21..].copy_from_slice(&[kind, 0, 0, 0, present, 1]);
                    assert_eq!(event(FACTS, 67, same, &mut s, 0, 0), Some(1));
                    let inferred = kind == 0 && same & 2 != 0;
                    let expected = same & 1 != 0
                        && !inferred
                        && (same & 4 == 0 || same & 8 != 0 && present == 0);
                    assert_eq!(s[8] & REUSE != 0, expected);
                    assert_ne!(s[8] & MAIN, 0);
                    event(RETURNED, 0, 0, &mut s, 0, 0).unwrap();
                    assert_eq!(s[8] & (MAIN | REUSE | RESET), MAIN | RESET);
                }
            }
        }
    }

    #[test]
    fn state_queries_agree_with_the_existing_evidence_contract() {
        for flags in 0..=MASK {
            let has = |mask| flags & mask != 0;
            let bits = |tests: &[bool]| {
                tests
                    .iter()
                    .enumerate()
                    .fold(0, |f, (n, &v)| f | (i32::from(v) << n))
            };
            let permitted = |op, a, b, c, d| tbt_receipt::decide(op, a, b, c, d, 0, 0);
            let view = clear_view(flags, false);
            assert_eq!(
                query(601, flags, 63, 7, 0, 0),
                super::super::policy(601, 63, view, 7, 0, 0)
            );
            assert_eq!(query(604, flags, 0, 0, 0, 0), expiry(flags & 31, has(ONLY)));
            let issue = bits(&[has(RESET), has(GIVE_UP), has(PENDING), has(HELD)]);
            assert_eq!(
                query(715, flags, 31, 1, 1, 0),
                permitted(715, 31, issue, 1, 1)
            );
            let tunnel = bits(&[
                true,
                has(MAIN),
                !has(ONLY),
                !has(PENDING),
                !has(EXPIRED),
                !has(RESET),
                !has(HELD),
                !has(GIVE_UP),
                has(SEMANTIC),
            ]);
            assert_eq!(
                query(769, flags, 1, 1, 0, 0),
                permitted(769, tunnel, 1, 0, 0)
            );
            let fork = bits(&[
                has(MAIN),
                !has(EXPIRED),
                !has(RESET),
                true,
                true,
                true,
                has(SEMANTIC),
            ]);
            assert_eq!(
                query(770, flags, 7, 33, 33, 0),
                permitted(770, fork, 33, 33, 0)
            );
            let meters = bits(&[
                true,
                true,
                has(RESET),
                has(EXPIRED),
                has(MAIN),
                has(super::super::HUD),
                has(PENDING),
                has(GIVE_UP),
            ]);
            assert_eq!(
                query(792, flags, 3, 0, 0, 0),
                permitted(792, meters, 0, 0, 0)
            );
        }
    }

    #[test]
    fn inherit_only_the_channels_owned_by_this_render() {
        for raw in 0..=MASK {
            for same in [false, true] {
                for reuse in [false, true] {
                    let mut s = [0; 27];
                    s[0..4].copy_from_slice(&[55, 33, 270, 0]);
                    s[4..8].copy_from_slice(&[31, 330, 50, 0]);
                    let modes = i64::from(same) | (i64::from(reuse) << 1);
                    assert_eq!(event(6, 107, raw, &mut s, 4, modes), Some(0));
                    let base = (raw & TRIP) | MAIN | if same { raw & OUTPUTS } else { 0 };
                    let distance = if raw & ONLY != 0 { raw & DISTANCE } else { 0 };
                    let semantic = if reuse { raw & SEMANTIC } else { 0 };
                    assert_eq!(s[8], base | distance | semantic);
                    assert_eq!(s[0], if reuse { 55 } else { 107 });
                    assert_eq!(s[4], 31);
                    assert_eq!(s[1], if reuse { 33 } else { 31 });
                }
            }
        }
    }

    #[test]
    fn expiry_acknowledgements_match_the_current_slot() {
        for raw in 1..=OUTPUTS {
            for only in [0, ONLY] {
                let mut s = [0; 27];
                s[8] = raw | only;
                let action = expiry(raw, only != 0);
                let old = s;
                assert_eq!(event(14, action ^ 3, 0, &mut s, 0, 0), None);
                assert_eq!(s, old);
                if action != 0 {
                    assert_eq!(event(14, action, 0, &mut s, 0, 0), Some(1));
                    assert_eq!(s[8] & OUTPUTS, raw & !action);
                    assert_eq!(s[8] & EXPIRED != 0, action & DISTANCE_END != 0);
                }
            }
        }
    }

    #[test]
    fn clearance_is_bounded_and_retains_trip_across_passage() {
        let mut s = [0; 27];
        s[8] = MAIN | TRIP | REUSE;
        event(11, 0, 0, &mut s, 0, 0).unwrap();
        event(12, 0, 0, &mut s, 0, 0).unwrap();
        assert_eq!(event(0, 3, 0, &mut s, 5, 0), Some(0));
        for i in 0..8 {
            let now = (1_i64 << 35) + 250 * i;
            assert_eq!(event(0, 2, 0, &mut s, now, 0), Some(1));
            assert_eq!(
                event(2, 2, 0, &mut s, now, 0),
                Some(if i == 7 { 68 } else { 0 })
            );
            assert_eq!(event(0, 2, 0, &mut s, now + 249, 0), Some(0));
        }
        assert_eq!(event(4, 1, 0, &mut s, 0, 0), Some(0));
        assert_eq!(s[8], GIVE_UP | TRIP | PASSED);
        event(13, 0, 0, &mut s, 0, 0).unwrap();
        assert_eq!(event(0, 3, 0, &mut s, 5, 0), Some(1));
        assert_eq!(event(1, 3, 0, &mut s, 5, 0), Some(8));
        assert_eq!(s[8], GIVE_UP);
    }
}
