// SPDX-License-Identifier: GPL-3.0-or-later
//! The owner monitor guards this record together with its Java object references.
//! The attachment can precede a selection, and a late wired end can arrive
//! after another session's creation. They do not share a reset boundary.

use super::Link;
use crate::{cp_bootstrap, cp_peer, cp_session};

const CREATED: i32 = 1;
const STARTED: i32 = 2;
const WIRED: i32 = 4;
const FINAL: i32 = 8;
const OWED: i32 = 16;
const WIRED_OWNER: i32 = 32;
const POSTED: i32 = 64;
const STOPPING: i32 = 128;
const ATTACHED: i32 = 256;
const ENDED: i32 = 512;
const DETACHED: i32 = 1024;
const ATTACHMENT: i32 = ATTACHED | ENDED | DETACHED;
const SESSION: i32 = CREATED | STARTED | WIRED | FINAL | OWED;

fn clock(lo: i32, hi: i32) -> i64 {
    i64::from(lo as u32) | (i64::from(hi) << 32)
}

pub(super) fn transition(
    s: &mut Link,
    words: &mut [i32],
    event: i32,
    flags: i32,
    profile: i32,
    now: i64,
    bind: i64,
) -> Option<i64> {
    let [bits, created_lo, created_hi, attach_lo, attach_hi] = words else {
        return None;
    };
    let old = *bits;
    if !(0..2048).contains(&old) {
        return None;
    }
    let mut next = old;
    let has = |mask| i32::from(old & mask != 0);
    let outcome = match event {
        1 | 2 => {
            // A new selection can reuse an early iAP2 attach, but never a detach request.
            next = old & ATTACHMENT;
            if event == 1 {
                next |= CREATED;
            } else {
                next &= !DETACHED;
            }
            if flags & 2 != 0 {
                next |= WIRED | WIRED_OWNER;
            }
            *created_lo = now as i32;
            *created_hi = (now >> 32) as i32;
            s.apply(event, flags, profile, now, bind)
        }
        3 | 4 => {
            if event == 4 {
                next &= !ATTACHMENT;
                *attach_lo = now as i32;
                *attach_hi = (now >> 32) as i32;
            }
            let facts = (flags & 1)
                | (has(STARTED) << 1)
                | (has(FINAL) << 2)
                | (has(CREATED) << 3)
                | (has(WIRED) << 4)
                | ((flags & 2) << 4);
            s.apply(event, facts, profile, now, bind)
        }
        10 | 11 | 17 => {
            let proof = (flags & 3) | (has(FINAL) << 2) | (has(POSTED) << 3) | ((flags & !3) << 2);
            let accepted = s.apply(event, proof, profile, now, bind);
            if event == 10 && accepted == 1 {
                next = (old | POSTED) & !STARTED;
            }
            accepted
        }
        12 => {
            let facts = has(FINAL) | (has(POSTED) << 1) | (flags << 2);
            s.apply(event, facts, profile, now, bind)
        }
        18 => {
            let facts = (flags & 7) | (has(FINAL) << 3) | ((flags & !7) << 1);
            s.apply(event, facts, profile, now, bind)
        }
        21 => {
            let facts = (flags & !has(CREATED)) | (has(ENDED) << 5);
            s.apply(event, facts, profile, now, bind)
        }
        14 => {
            *created_lo = 0;
            *created_hi = 0;
            next &= !(WIRED_OWNER | OWED);
            s.apply(event, flags, profile, now, bind)
        }
        24 => {
            let plan = cp_session::signals::decide(828, (flags << 1) | has(WIRED), 0, 0, 0, 0, 0);
            if plan >= 0 && plan & 1 == 0 {
                next = (old | ATTACHED) & !(ENDED | DETACHED);
            }
            i64::from(plan)
        }
        25 => {
            let facts = (flags & 1)
                | (i32::from(s.confirmed) << 1)
                | (has(STOPPING) << 2)
                | ((flags & 6) << 2);
            let plan = cp_session::start(profile, facts);
            next = if plan & 1 != 0 {
                (old & !(WIRED | WIRED_OWNER | FINAL)) | STARTED
            } else {
                (old | WIRED | WIRED_OWNER) & !STARTED
            };
            i64::from(plan)
        }
        26 => {
            let plan = cp_session::decide(
                123,
                (old & SESSION) | ((flags & 8) << 2),
                flags & 1,
                (flags >> 1) & 1,
                (flags >> 2) & 1,
                0,
                0,
            );
            // A late retired-slot final only consumes that slot.
            if matches!(plan, 2 | 3) {
                next &= !(WIRED | CREATED | WIRED_OWNER);
            }
            i64::from(plan)
        }
        27 => {
            next &= !SESSION;
            next |= FINAL | ((flags & 64) >> 2) | (has(ATTACHED) << 9);
            s.apply(0, 0, 0, 0, bind)
        }
        28 => {
            let drain = cp_session::decide(779, old & SESSION, flags, 0, 0, 0, 0);
            if drain == 1 {
                next &= !OWED;
            }
            i64::from(drain)
        }
        29 => {
            let facts = 1
                | ((flags & 1) << 1)
                | (has(POSTED) << 2)
                | ((flags & 2) << 2)
                | (has(FINAL) << 4);
            let plan = s.apply(23, facts, 0, s.tries, bind);
            if plan > 0 {
                next |= POSTED;
            }
            plan
        }
        30 => {
            let request = cp_peer::decide(
                487,
                has(DETACHED) | (has(ATTACHED) << 1) | (flags << 2),
                0,
                0,
                0,
                0,
                0,
            );
            if request == 1 {
                next |= DETACHED;
            }
            i64::from(request)
        }
        31 => {
            let facts = has(ENDED) | (has(CREATED) << 1) | (has(STARTED) << 2) | (flags << 3);
            let plan = cp_bootstrap::start(facts, profile, now, clock(*attach_lo, *attach_hi));
            if plan > 0 && plan & 16 != 0 {
                next |= ENDED;
            }
            i64::from(plan)
        }
        32 => {
            next |= STOPPING;
            1
        }
        33 => {
            next &= !STOPPING;
            1
        }
        34 => {
            let facts = (flags & 3)
                | (has(WIRED) << 2)
                | (has(CREATED) << 3)
                | (has(STARTED) << 4)
                | ((flags & !3) << 3);
            let answer = crate::cp_key::decide(
                740,
                facts,
                profile & 1,
                (profile >> 1) & 1,
                0,
                now,
                clock(*attach_lo, *attach_hi),
            );
            if answer == 1 {
                next |= ENDED;
            }
            i64::from(answer)
        }
        35 => i64::from(cp_session::decide(
            125,
            old & SESSION,
            i32::from(s.confirmed),
            i32::from(s.attempted),
            0,
            now,
            clock(*created_lo, *created_hi),
        )),
        36 => i64::from(cp_peer::decide(
            488,
            flags | (has(ENDED) << 2),
            0,
            0,
            0,
            now,
            clock(*attach_lo, *attach_hi),
        )),
        37..=39 => {
            let facts = has(CREATED)
                | (has(STOPPING) << 1)
                | ((profile & 1) << 2)
                | (has(WIRED) << 3)
                | (has(FINAL) << 4)
                | ((profile & 2) << 4);
            i64::from(cp_bootstrap::decide(
                650,
                event.checked_sub(37)?,
                flags,
                facts,
                0,
                now,
                bind,
            ))
        }
        // Freeze transport, start/stop state and PP end obligation together.
        // A later selection cannot supply any part of a retired session.
        41 if matches!(flags, 0 | 1) => {
            let wireless = i32::from(old & WIRED == 0);
            let facts = wireless | (flags << 1) | (has(POSTED) << 2) | 16;
            let end = s.apply(23, facts, 0, 0, bind);
            let state = wireless | (has(STARTED) << 1) | (has(STOPPING) << 2);
            i64::from(state) | (end << 3)
        }
        40 => {
            let facts = has(STOPPING)
                | ((flags & 3) << 1)
                | (i32::from(s.confirmed) << 3)
                | ((flags & 12) << 2)
                | (has(WIRED_OWNER) << 6);
            let state = (old & SESSION) | ((flags & 16) << 2);
            i64::from(cp_session::decide(778, profile, state, facts, 0, 0, 0))
        }
        _ => return None,
    };
    *bits = next;
    Some(outcome)
}
