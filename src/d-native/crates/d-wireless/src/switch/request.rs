// SPDX-License-Identifier: GPL-3.0-or-later
//! PP queue reservations. Apply the owner decision and its deadline together.
//! Only the Handler can retire an actual message. Android supplies object
//! equality and the unmodified service observations.
use super::{delay, foreground, reservation, HAD_SCHEDULE, REARMED};
use d_kitkat_rt::{record, words::Record};

record!(Times {
    deadline: i64,
    asked: i64,
    ended: i64,
    handover: i64,
    spp: i64,
    other_reason: i32,
});

fn grant(
    t: &mut Times,
    event: i32,
    state: i32,
    matched: bool,
    now: i64,
    prior: i64,
) -> Option<i32> {
    let next = match event {
        13 if matched => state, // hold for delayed handover
        14 => {
            *t = Times {
                other_reason: -1,
                ..Times::default()
            };
            return Some(0);
        }
        _ => reservation(event, state, matched),
    };
    if next < 0 {
        return None;
    }
    match event {
        1 | 12 if state & HAD_SCHEDULE == 0 => {
            t.deadline = now.saturating_add(i64::from(delay(2, 0, 0)))
        }
        3 => t.handover = 0,
        6 => t.spp = now,
        7 => {
            t.ended = now;
            if state & REARMED == 0 && next & REARMED != 0 {
                t.deadline = t
                    .deadline
                    .max(now.saturating_add(i64::from(delay(2, 0, 0))));
            }
        }
        8 => {
            t.ended = 0;
            t.handover = 0;
        }
        10 => {
            t.asked = now;
            t.deadline = t
                .deadline
                .max(now.saturating_add(i64::from(delay(3, 0, 0))));
        }
        11 => {
            t.asked = 0;
            t.deadline = prior;
            t.other_reason = -1;
        }
        13 => {
            let ms = delay(5, 0, prior);
            if ms < 0 {
                return None;
            }
            let end = now.saturating_add(i64::from(ms));
            t.handover = t.handover.max(end);
            t.deadline = t.deadline.max(end);
        }
        _ => {}
    }
    Some(next)
}

// EE / GPM status, both holders and both masks are independent evidence.
// Never infer a live second protocol from a device table alone.
fn observed(row: &[i32], kind: i32, pending: i32, same: i32) -> Option<i32> {
    let &[status, why, mask, oem, gpm, other_type, other_status, other_why, other_mask, other_oem, other_gpm] =
        row
    else {
        return None;
    };
    let dual = same & 32 != 0;
    let mate = other_why == 0
        && other_status == 3
        && other_oem == 3
        && (other_type != 2 || other_gpm == 6)
        && other_type != kind;
    let masks = if dual {
        mask == 3 && other_mask == 3
    } else {
        mask == kind
    };
    let facts = (same & 1)
        | (i32::from(status == 3 && oem == 3) << 1)
        | (i32::from(kind != 2 || gpm == 6) << 2)
        | (i32::from(mate) << 3)
        | (i32::from(masks) << 4)
        | (i32::from(same & 6 != 0) << 5)
        | ((same & 24) << 3);
    Some(foreground(facts, why, pending, dual))
}

// One release, reactivation or cancellation changes flags and deadlines as
// one transaction. Keep the low 15 bits for flags, then action and delay.
// Action 6 denotes END with a new handover deadline starting at that END.
fn report(t: &mut Times, state: i32, facts: i32, now: i64, status: i64) -> Option<i32> {
    use super::*;
    if !(0..32768).contains(&state) || !(0..64).contains(&facts) || state & COUNT > RETRIES {
        return None;
    }
    let relation = i32::from(facts & 8 != 0)
        | (i32::from(state & END_FIRST != 0) << 1)
        | (i32::from(state & OTHER_ASKED != 0) << 2)
        | (i32::from(state & OTHER_ENDED != 0) << 3)
        | (i32::from(state & HAD_SCHEDULE != 0) << 4);
    let mut action = transition(i32::try_from(status).ok()?, relation, facts & 7);
    let mut wait = 0;
    let mut next = state;
    match action {
        3 => {
            next = grant(t, 7, state, true, now, 0)?;
            if state & END_FIRST != 0 {
                action = 6;
                wait = delay(1, if facts & 32 == 0 { 1 } else { 2 }, 0);
                next = grant(t, 13, next, true, now, i64::from(wait))?;
            } else {
                wait = delay(0, 0, 0);
            }
        }
        4 => {
            next = grant(t, 8, state, true, now, 0)?;
            if facts & 16 != 0 {
                wait = delay(0, 0, 0);
            }
        }
        7 | 8 => next = grant(t, 14, state, true, now, 0)?,
        _ => {}
    }
    Some(next | (action << 15) | (wait << 19))
}

pub(crate) fn update(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    if op == 69 {
        return Some(i64::from(observed(data, a, b, c)?));
    }
    if data.len() != 11 {
        return None;
    }
    let mut t = Times::get(&mut data.iter())?;
    let reply = match a {
        15 => report(&mut t, b, c, x, y)?,
        // Confirm an observed END and reserve either the original OEM
        // message or the single not-ready AA retry. No partial confirmation
        // can survive rejection of the queue reservation.
        16 if c & 15 == 15 => {
            let stock = c & 16 != 0;
            let cross = c & 96 == 96;
            if !stock && (!cross || c & 128 != 0) {
                return None;
            }
            let start = grant(&mut t, 1, b, true, x, 0)?;
            let mut next = grant(&mut t, if stock {4} else {2}, start, true, x, 0)?;
            if cross {
                next = grant(&mut t, 13, next, true, x, i64::from(delay(1,2,0)))?;
            }
            next
        }
        16 => return None,
        _ if (0..=1).contains(&c) => grant(&mut t, a, b, c == 1, x, y)?,
        _ => return None,
    };
    t.put(&mut data.iter_mut())?;
    Some(i64::from(reply))
}

pub(crate) fn observed_phase(state: i32, present: bool) -> i32 {
    use super::*;
    let has = |mask| i32::from(state & mask != 0);
    phase(if !present { 0 } else {
        1 | (has(CONFIRMED) << 1) | (has(QUEUED) << 2) | (has(OTHER_ASKED) << 3)
            | (has(OTHER_ENDED) << 4) | (has(SPP) << 5)
    })
}

// Both the live object and an immutable ticket query the exact record
// returned by grant. Never rebuild or trust separately cached Java flags.
pub(crate) fn inspect(
    event: i32,
    state: i32,
    facts: i32,
    data: &[i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    use super::*;
    if !(0..=32767).contains(&state) || data.len() != 11 {
        return None;
    }
    let has = |mask| state & mask != 0;
    let live = || {
        let t = Times::get(&mut data.iter())?;
        let spp = has(SPP);
        Some(alive(
            has(HAD_SCHEDULE),
            spp,
            t.handover > 0 && y <= t.handover,
            y.checked_sub(x)?,
            if spp {
                y.checked_sub(t.spp)?
            } else {
                t.deadline.checked_sub(y)?
            },
        ))
    };
    Some(i64::from(match event {
        0 => i32::from(facts == 1 && live()?),
        1 => observed_phase(state, facts != 0),
        2 => transition(
            i32::try_from(x).ok()?,
            i32::from(y == 1)
                | (i32::from(has(END_FIRST)) << 1)
                | (i32::from(has(OTHER_ASKED)) << 2)
                | (i32::from(has(OTHER_ENDED)) << 3)
                | (i32::from(has(HAD_SCHEDULE)) << 4),
            facts,
        ),
        3 => i32::from(
            facts == 1
                && has(HAD_SCHEDULE)
                && has(CONFIRMED)
                && (state & COUNT) < RETRIES
                && live()?,
        ),
        _ => return None,
    }))
}

// kind: 1 sole holder, 2 same protocol, 3 both. Flags: holder
// table, CP may end, AA may end, keep. Zero is never an active epoch.
fn busy(kind: i32, phone: i32, flags: i32, epoch: i32, cp: i64, live: i64) -> bool {
    let stale_cp = cp != 0 && cp == i64::from(epoch);
    let stale_any = live != 0 && live == i64::from(epoch);
    let cp_ok = flags & 3 == 3;
    let aa_ok = flags & 5 == 5;
    match (kind, phone) {
        (1, 1) => stale_cp || stale_any || !cp_ok,
        (1, 2) => stale_any || !aa_ok,
        (2, 1) => stale_cp,
        (2, 2) => stale_any || !aa_ok,
        (3, 1 | 2) => stale_any || !aa_ok || (phone == 1 && flags & 8 != 0 && !cp_ok),
        _ => true,
    }
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        // A timeout follows the actual copy sent to the handler. The owner
        // token is unique per enqueue even if the same address object is reused.
        // Unknown OEM messages are never rejected by address value alone.
        795 if (0..32).contains(&a) => {
            let live = a & 1 != 0;
            let replaced = if a & 2 != 0 { a & 4 == 0 } else { a & 24 == 8 };
            i32::from(live && replaced)
        }
        // A final status can remove only the timer seen before the user
        // lookup. That lookup may queue another timer for the same device.
        // A failed IPC is not proof that the same user is still active.
        796 => i32::from(a == 3 && b >= 0 && b == c && x == y),
        690 => i32::from(busy(a, b, c, d, x, y)),
        // The 65s timer is owned by a service, address, user and selection.
        // Even a matching BT address may belong to another profile.
        691 => i32::from(a == 3 && b == 3 && c >= 0 && c == d && x == y),
        692 => i32::from(matches!(a, 2 | 3) && b == 1),
        693 => i32::from(a == 3 && b >= 2 && x == y),
        694 => i32::from(a == 7 && b >= 2 && x == y),
        695 => {
            if a != 0 {
                2
            } else if b == 1 {
                1
            } else {
                5
            }
        }
        696 => {
            if a == 0 {
                0
            } else {
                a.saturating_mul(100).saturating_add(b)
            }
        }
        697 => i32::from(a == 3 && (c < 0 || c == d)),
        698 => i32::from(a == 7),
        699 => match a {
            17 => 1,
            18 | 20 => 2,
            24 => 3,
            _ => 0,
        },
        _ => -1,
    }
}

// The Android handler owns Message and service identity. The clock belongs
// to one registration. A matching tap can complete an initially unreadable
// profile or bind a stock timer queued immediately before selectionStart.
// No other event can promote, retag or reuse a previous registration.
pub(crate) fn timer(
    event: i32, facts: i32, kind: i32, state: &mut [i32], user: i64, selection: i64,
) -> Option<i64> {
    let [revision, epoch, profile, protocol] = state else { return None };
    let user = i32::try_from(user).ok()?;
    let selection = i32::try_from(selection).ok()?;
    if !(0..=31).contains(&facts) {
        return None;
    }
    let next = revision.checked_add(1).filter(|n| *n > 0).unwrap_or(1);
    if event == 0 {
        *revision = next;
        *epoch = selection;
        *profile = user;
        *protocol = kind;
        return Some(1);
    }
    // same service, same address, current registration and profile evidence,
    // absent stored address, absent incoming address. arg1 == 0 is untyped.
    let same = facts & 1 != 0;
    let addr = facts & 2 != 0;
    let verified = facts & 4 != 0;
    let typed = *protocol == 0 || *protocol == kind;
    let proof = i32::from(same) | (i32::from(addr && verified && typed) << 1);
    let saved = i64::from(*epoch);
    let observed = i64::from(selection);
    if *revision <= 0 {
        return Some(0);
    }
    let ok = match event {
        1 => {
            if user < 0 || decide(697, proof, 0, *profile, user, 0, 0) != 1 {
                return Some(0);
            }
            if selection != *epoch || user != *profile {
                *revision = next;
                *epoch = selection;
                *profile = user;
            }
            true
        }
        2 => decide(796, proof, *profile, user, 0, saved, observed) == 1,
        3 => decide(691, proof, 3, *profile, user, saved, observed) == 1,
        4 => crate::handover::decide(529, i32::from(same && verified && typed),
            i32::from(addr || facts & 8 != 0), *profile, user, saved, observed) == 1,
        5 => same && typed && (addr || facts & 24 != 0),
        6 => same && addr,
        _ => return None,
    };
    Some(i64::from(ok))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn terminal_callback_reserves_exactly_one_delivery_or_nothing() {
        use crate::switch::{CONFIRMED, QUEUED, ORIGINAL, HAD_SCHEDULE};
        for proof in 0..256 {
            let mut row = [0;11];
            let original = proof & 16 != 0;
            let cross = proof & 96 == 96;
            let expected = proof & 15 == 15 && (original || cross && proof & 128 == 0);
            let r = update(68,16,0,proof,&mut row,9000,0);
            if expected {
                assert_eq!(r, Some(i64::from(CONFIRMED|HAD_SCHEDULE|if original {ORIGINAL} else {QUEUED|1})));
            } else {
                assert_eq!(r,None);
                assert_eq!(row,[0;11]);
            }
        }
        let mut row = [0;11];
        assert_eq!(update(68,16,QUEUED,111,&mut row,9000,0),None);
        assert_eq!(row,[0;11]);
    }
    #[test]
    fn status_commits_the_original_flags_deadlines_and_one_queue_action() {
        use crate::switch::{END_FIRST, OTHER_ASKED, OTHER_ENDED, HAD_SCHEDULE, QUEUED, CONFIRMED};
        let changes = [END_FIRST, OTHER_ASKED, OTHER_ENDED, HAD_SCHEDULE, QUEUED, CONFIRMED];
        for mask in 0..64 {
            let mut flags = 0;
            for (k, flag) in changes.iter().enumerate() {
                if mask & (1 << k) != 0 { flags |= flag; }
            }
            for facts in 0..64 {
                for status in -1..=5 {
                    let mut row = [23,0,0,0,0,0,15,0,4,0,-1];
                    let mut expected = row;
                    let action = inspect(2, flags, facts & 7, &row, status, i64::from(facts & 8 != 0)).unwrap() as i32;
                    let current = update(68,15,flags,facts,&mut row,120,status).unwrap() as i32;
                    let mut next = flags;
                    let mut wait = 0;
                    match action {
                        3 => {
                            next = update(68,7,flags,1,&mut expected,120,0).unwrap() as i32;
                            wait = 500;
                            if flags & END_FIRST != 0 {
                                wait = if facts & 32 == 0 {20} else {1000};
                                next = update(68,13,next,1,&mut expected,120,i64::from(wait)).unwrap() as i32;
                            }
                        }
                        4 => {
                            next = update(68,8,flags,1,&mut expected,0,0).unwrap() as i32;
                            if facts & 16 != 0 { wait=500; }
                        }
                        7|8 => next = update(68,14,flags,1,&mut expected,0,0).unwrap() as i32,
                        _ => {}
                    }
                    assert_eq!((current & 32767, row, current >> 19), (next, expected, wait));
                    let tag = if action == 3 && flags & END_FIRST != 0 {6} else {action};
                    assert_eq!((current >> 15) & 15, tag);
                }
            }
        }
        let mut row = [0;11];
        assert_eq!(update(68,15,0,64,&mut row,0,3),None);
        assert_eq!(row,[0;11]);
    }
    #[test]
    fn a_timer_cannot_cross_an_aa_cp_switch_with_the_same_bluetooth_address() {
        for slot in [0,1,2] {
            for incoming in [1,2] {
                for user in [-1,0,1] {
                    for epoch in [9,10] {
                        for facts in 0..8 {
                            let mut timer_state = [0;4];
                            assert_eq!(timer(0,0,slot,&mut timer_state,0,9),Some(1));
                            let valid = facts == 7 && (slot == 0 || slot == incoming) && user == 0 && epoch == 9;
                            for action in 2..=4 {
                                assert_eq!(timer(action,facts,incoming,&mut timer_state,user,epoch),Some(i64::from(valid)));
                                assert_eq!(timer_state,[1,9,0,slot]);
                            }
                        }
                    }
                }
            }
        }
        let mut t = [i32::MAX,5,0,1];
        assert_eq!(timer(0,0,2,&mut t,-1,7),Some(1));
        assert_eq!(t,[1,7,-1,2]);
        assert_eq!(timer(2,7,2,&mut t,0,7),Some(0));
        assert_eq!(timer(3,7,2,&mut t,1,7),Some(0));
        assert_eq!(timer(1,7,1,&mut t,0,8),Some(0));
        assert_eq!(timer(1,3,2,&mut t,0,8),Some(0));
        assert_eq!(timer(1,7,2,&mut t,0,8),Some(1));
        assert_eq!(t,[2,8,0,2]);
        assert_eq!(timer(2,7,2,&mut t,0,8),Some(1));
        assert_eq!(timer(3,7,2,&mut t,0,8),Some(1));
        assert_eq!(timer(5,7,1,&mut t,0,8),Some(0));
        assert_eq!(timer(6,7,1,&mut t,0,8),Some(1));
        assert_eq!(timer(1,7,2,&mut t,1,8),Some(0));
        assert_eq!(timer(1,7,2,&mut t,-1,8),Some(0));
        assert_eq!(timer(1,7,2,&mut t,1,9),Some(0));
        assert_eq!(timer(1,7,2,&mut t,i64::MAX,8),None);
        assert_eq!(timer(0,7,2,&mut t[..3],1,8),None);
        assert_eq!(t,[2,8,0,2]);
    }

    #[test]
    fn handler_copy_identifies_one_timer_even_when_addresses_repeat() {
        for flags in 0..32 {
            let known = flags & 2 != 0;
            let rejected = flags & 1 != 0
                && ((known && flags & 4 == 0) || (!known && flags & 8 != 0 && flags & 16 == 0));
            assert_eq!(decide(795, flags, 0, 0, 0, 0, 0), i32::from(rejected));
        }
        for flags in 0..8 {
            assert_eq!(decide(796, flags, 1, 1, 0, 4, 4), i32::from(flags == 3));
            assert_eq!(decide(796, flags, 2, 1, 0, 4, 4), 0);
            assert_eq!(decide(796, flags, 2, -1, 0, 4, 4), 0);
            assert_eq!(decide(796, flags, -1, 1, 0, 4, 4), 0);
            assert_eq!(decide(796, flags, 1, 1, 0, 4, 5), 0);
        }
    }
    #[test]
    fn ticket_and_live_queries_use_the_same_counters_and_deadlines() {
        let mut data = [0; 11];
        let start = 1i64 << 32;
        assert_eq!(inspect(0, 0, 1, &data, start, start + 10000), Some(1));
        assert_eq!(inspect(0, 0, 1, &data, start, start + 10001), Some(0));
        assert_eq!(inspect(0, 0, 1, &data, start, start - 1), Some(0));
        let s = update(68, 1, 0, 1, &mut data, start, 0).unwrap() as i32;
        assert_eq!(inspect(1, s, 1, &data, 0, 0), Some(2));
        assert_eq!(inspect(3, s, 1, &data, start, start), Some(1));
        assert_eq!(inspect(3, s, 0, &data, start, start), Some(0));
        assert_eq!(inspect(3, s | 20, 1, &data, start, start), Some(0));
        assert_eq!(inspect(2, s, 1, &data, 3, 1), Some(8));
        assert_eq!(
            inspect(2, s | super::super::END_FIRST, 4, &data, 4, 1),
            Some(3)
        );
        assert_eq!(inspect(0, s, 1, &data[..10], start, start), None);
    }

    #[test]
    fn only_the_current_profile_can_finish_a_known_timeout() {
        for s in 0..4 {
            for status in 0..6 {
                for profile in -1..3 {
                    for current in 0..3 {
                        let ok = s == 3 && status == 3 && profile == current;
                        assert_eq!(
                            decide(691, s, status, profile, current, 7, 7),
                            i32::from(ok)
                        );
                        assert_eq!(decide(691, s, status, profile, current, 6, 7), 0);
                    }
                }
            }
        }
    }
    #[test]
    fn observed_both_protocols_require_live_holders() {
        let mut v = [3, 0, 3, 3, 6, 1, 3, 0, 3, 3, 0];
        assert_eq!(observed(&v, 2, 0, 51), Some(0));
        v[9] = 2;
        assert_eq!(observed(&v, 2, 0, 51), Some(9));
        v[9] = 3;
        v[4] = 0;
        assert_eq!(observed(&v, 2, 0, 51), Some(7));
        v[4] = 6;
        v[2] = 2;
        assert_eq!(observed(&v, 2, 0, 17), Some(0));
        assert_eq!(observed(&v, 2, 0, 25), Some(14));
    }
    #[test]
    fn only_new_reservations_extend_the_deadline_and_rollback_restores_it() {
        let mut t = Times::default();
        let s = grant(&mut t, 1, 0, true, 100, 0).unwrap();
        assert_eq!(t.deadline, 10100);
        assert_eq!(grant(&mut t, 1, s, true, 200, 0), Some(s));
        assert_eq!(t.deadline, 10100);
        let asking = grant(&mut t, 10, s, true, 300, 0).unwrap();
        assert_eq!((t.deadline, t.asked), (18300, 300));
        assert_eq!(grant(&mut t, 10, asking, true, 401, 0), None);
        assert_eq!(grant(&mut t, 11, asking, true, 0, 10100), Some(s));
        assert_eq!((t.deadline, t.asked), (10100, 0));
        assert_eq!(grant(&mut t, 13, s, true, 9000, 1000), Some(s));
        assert_eq!((t.deadline, t.handover), (11000, 11000));
        assert_eq!(grant(&mut t, 13, s, true, 9000, 2000), None);
        assert_eq!(grant(&mut t, 14, s, true, 0, 0), Some(0));
        assert_eq!((t.deadline, t.handover), (0, 0));
    }
}
