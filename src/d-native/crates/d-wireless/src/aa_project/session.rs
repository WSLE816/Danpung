// SPDX-License-Identifier: GPL-3.0-or-later
//! One receiver journal, guarded by the GPM monitor. The first four words
//! remain the one-shot rejoin record. No service, peer ID or Handler crosses JNI.
use super::{decide, rejoin, DISMISSED, ENTER, PLAY, RETURN};
use crate::{hub, wireless_aa};

const ACTIVE: i32 = 1;
const TRANSPORT: i32 = 48;
const REPEAT: i64 = 1;
const OPEN: i64 = 2;
const CLOSE: i64 = 4;
const RETIRE: i64 = 8;
const FORGET: i64 = 16;
const KEEP_PEER: i64 = 32;

pub(super) fn tasks(out: &mut [i32], a: i32, b: i32, dismissed: bool, same: bool) -> Option<i64> {
    let [enter, play, stage, skipped] = out else {
        return None;
    };
    if !matches!(a, 0 | 1) || !matches!(b, 0 | 1) {
        return None;
    }
    *stage = if same { RETURN } else { ENTER };
    let delay = decide(13, ENTER, a, 0, 0, 0, 0);
    *skipped = i32::from(delay <= 0);
    *enter = if same && dismissed { 0 } else { delay };
    *play = decide(13, PLAY, b, 0, 0, 0, 0);
    Some(1)
}

fn change(
    old: &mut [i32],
    status: i32,
    owner: i32,
    disconnected: i32,
    now: i64,
    power: impl FnOnce() -> i32,
) -> Option<i64> {
    let [.., facts, _, _] = old else { return None };
    match decide(10, status, owner, 0, 0, 0, 0) {
        0 => Some(if owner == 1 && *facts != 0 { REPEAT } else { 0 }),
        1 => {
            let keep = rejoin(3, 1, 0, old, 0)?;
            Some(CLOSE | (if keep == 1 { KEEP_PEER } else { 0 }))
        }
        2 if matches!(disconnected, 0 | 1 | 3) => {
            *facts = ACTIVE;
            let keep = rejoin(2, power(), i32::from(disconnected == 3), old, now)?;
            let retire = if owner == 2 { RETIRE } else { 0 };
            let forget = if disconnected == 1 { FORGET } else { 0 };
            Some(OPEN | retire | forget | (if keep == 1 { KEEP_PEER } else { 0 }))
        }
        _ => None,
    }
}

fn publish(journal: &mut [i32], mask: i32, value: i32, generation: i64) -> Option<i64> {
    let [.., facts, lo, hi] = journal else {
        return None;
    };
    let allowed = match mask {
        0 | 127 => value == 0,
        TRANSPORT => matches!(value, 0 | 16 | 32),
        2 | 4 | 8 | 12 | 64 => value & !mask == 0,
        _ => false,
    };
    if !allowed || (mask != 127 && *facts & ACTIVE == 0) {
        return None;
    }
    let last = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    let next = (*facts & !mask) | value;
    let effect = wireless_aa::task(573, *facts, next, 0, 0, last, generation);
    if effect < 0 {
        return None;
    }
    *lo = generation as i32;
    *hi = (generation >> 32) as i32;
    *facts = next;
    Some(i64::from(effect))
}

pub(super) fn apply(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    if data.len() != 11 || y != 0 {
        return None;
    }
    let (journal, plan) = data.split_at_mut_checked(7)?;
    match op {
        925 => change(journal, a, b, c, x, hub::power_cycle),
        926 if c == 0 => publish(journal, a, b, x),
        927 if x == 0 && matches!(c, 0 | 1 | 3) => {
            let [_, flags, _, _, facts, _, _] = journal else {
                return None;
            };
            if *facts & ACTIVE == 0 {
                return None;
            }
            tasks(plan, a, b, *flags & DISMISSED != 0, c == 3)
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn observation_and_generation_are_bound_before_publication() {
        for old in 0..128 {
            for mask in [0, 2, 4, 8, 12, 48, 64, 127] {
                for value in [0, 2, 4, 8, 12, 16, 32, 64] {
                    for epoch in [17, 17 + (1i64 << 32)] {
                        let mut row = [0, 0, 0, 0, old, 17, 0, 0, 0, 0, 0];
                        let prior = row;
                        let plan = apply(926, mask, value, 0, &mut row, epoch, 0);
                        if (mask != 127 && old & ACTIVE == 0)
                            || value & !mask != 0
                            || (mask == 127 && value != 0)
                        {
                            assert!(plan.is_none());
                            assert_eq!(row, prior);
                        } else {
                            let next = (old & !mask) | value;
                            assert_eq!(row[4], next);
                            assert_eq!(
                                plan,
                                Some(i64::from(wireless_aa::task(
                                    573, old, next, 0, 0, 17, epoch
                                )))
                            );
                            assert_eq!(
                                apply(926, 0, 0, 0, &mut row, epoch, 0),
                                if next == 0 { None } else { Some(0) }
                            );
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn callback_order_cannot_replay_departure_into_another_owner() {
        for cycle in [1, 2, -2] {
            for relation in [0, 1, 2, 3] {
                for disconnected in [0, 1, 3] {
                    let mut row = [1, 1, 70, 0, 17, 4, 0];
                    let prior = row;
                    let effect = change(&mut row, 6, relation, disconnected, 90, || cycle).unwrap();
                    if matches!(relation, 1 | 3) {
                        assert_eq!(effect, if relation == 1 { REPEAT } else { 0 });
                        assert_eq!(row, prior);
                    } else {
                        assert_ne!(effect & OPEN, 0);
                        assert_eq!(effect & RETIRE != 0, relation == 2);
                        assert_eq!(effect & FORGET != 0, disconnected == 1);
                        assert_eq!(effect & KEEP_PEER != 0, disconnected == 3 && cycle == 1);
                        assert_eq!(row[4], ACTIVE);
                        assert_eq!(change(&mut row, 1, 1, 0, 91, || panic!()), Some(CLOSE));
                    }
                }
            }
        }
        assert_eq!(apply(925, 6, 1, 0, &mut [0; 10], 0, 0), None);
        assert_eq!(apply(927, 1, 1, 2, &mut [0; 11], 0, 0), None);
    }
}
