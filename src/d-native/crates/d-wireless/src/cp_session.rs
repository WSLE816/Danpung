// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO callbacks do not name the session they close. Resolve them against
//! one owner snapshot taken after the status Binder call. An ambiguous end
//! can arm a bounded recheck but never retire a replacement on timeout.
pub(super) mod termination;
pub(super) mod signals;

const DUPLICATE_NS: i64 = 3_000_000_000;
const INCOMPLETE_NS: i64 = 15_000_000_000;
const STARTED_NS: i64 = 20_000_000_000;
const RECHECKS: i64 = 3;
const RECHECK_DELAY_MS: i32 = 250;

const CREATED: i32 = 1;
const STARTED: i32 = 2;
const WIRED: i32 = 4;
const FINAL: i32 = 8;
const OWED: i32 = 16;
const EXPLICIT: i32 = 32;
const CLOSING: i32 = 64;

// The start edge alone may replace ownership of the wired output. Sample
// Android Auto only for an unrequested first wireless publication.
pub(super) fn start(transport: i32, facts: i32) -> i32 {
    match transport {
        1 if facts & 7 == 0 => 3,
        1 => 1,
        _ => (facts >> 1) & 12, // drop pending stop and cancel wired subscriptions
    }
}

fn failure(state: i32, retiring: i32) -> i32 {
    match () {
        _ if state & CLOSING != 0 => 1,
        _ if state & WIRED != 0 => 2,
        _ if state & (CREATED | STARTED) == 0 => match retiring {
            1 => 4, // retire just this wireless slot, then check for an owed end
            2 => 5, // old wired slot
            _ if state & (OWED | FINAL) == OWED | FINAL => 6,
            _ if state & FINAL == 0 && state & EXPLICIT != 0 => 3,
            _ => 0,
        },
        _ if state & FINAL != 0 => 0,
        _ if retiring == 1 => 7, // defer cleanup until old slots have drained
        _ => 3,
    }
}

fn ended(status: i32, attribution: i32) -> bool {
    attribution & 1 != 0 || (matches!(status, 0 | 5) && attribution & 6 == 0)
}

// The final status query may straddle creation of a newer peer. In that
// case only an older retiring slot can be consumed, even during a user stop.
fn finalized(state: i32, status: i32, attribution: i32, slot: i32, age: i64) -> i32 {
    let superseded = slot & 1 != 0;
    let present = slot & 2 != 0;
    let explicit = slot & 4 != 0;
    let old_stop = slot & 8 != 0;
    if superseded && (!present || slot & 16 != 0) {
        return 0;
    }
    // This entry handles transport 1 only. A duplicate wireless final
    // cannot take the USB session that followed it. It may drain an older
    // wireless slot even while the USB owner has an explicit stop pending.
    if state & WIRED != 0 {
        return i32::from(present);
    }
    if present && (superseded || !explicit || old_stop) {
        return 1;
    }
    if !present
        && state & (CREATED | WIRED | FINAL) == CREATED
        && (0..=DUPLICATE_NS).contains(&age)
        && !ended(status, attribution)
    {
        return if slot & 32 == 0 { 2 } else { 4 };
    }
    3
}

// A callback cannot spend a timer attempt, nor can a second callback
// extend the window. Status 4 proves a new live CP session unless the
// controller or the user already attributed the end to that session.
fn recheck(status: i32, attribution: i32, timer: bool, armed: bool, tries: i64) -> i32 {
    if ended(status, attribution) {
        return 1;
    }
    if status == 4 {
        return 2;
    }
    let count = tries.saturating_add(i64::from(timer));
    if timer && count >= RECHECKS {
        return 2;
    }
    if count >= RECHECKS || (!timer && armed) {
        return 0;
    }
    (RECHECK_DELAY_MS << 8) | count as i32 | 4
}

// Events with evidence of the specific phone (SPP down, controller
// removal) can resolve an otherwise ambiguous finalization. Never export
// the phone address or identity through this ABI.
fn evidence(state: i32, flags: i32) -> i32 {
    if state & (WIRED | FINAL | CLOSING) != 0 || flags & 3 == 0 {
        0
    } else if flags & 12 == 0 {
        1
    } else {
        2
    }
}

// One cleanup plan for a confirmed loss (1), an active failure (2),
// a failure waiting for old slots (3) and a stock wireless final (4).
fn release(mode: i32, state: i32, facts: i32) -> i32 {
    const INTENTIONAL: i32 = 1;
    const UNLOCK: i32 = 2;
    const PROMOTE: i32 = 4;
    const NO_RETURN: i32 = 8;
    const THEME: i32 = 16;
    const FAILED: i32 = 32;
    const DEFER: i32 = 64;
    if !(1..=4).contains(&mode) || state & (WIRED | CLOSING) != 0 {
        return -1;
    }
    let final_notice = mode == 4;
    let explicit = facts & 7 != 0 && !(final_notice && state & FINAL != 0);
    let unpublished = facts & 8 == 0 && (!final_notice || state & CREATED != 0);
    let owed = final_notice && state & OWED != 0;
    let mut plan = 0;
    if explicit {
        plan |= INTENTIONAL;
    }
    if explicit || (final_notice && facts & 64 != 0) {
        plan |= NO_RETURN;
    }
    if unpublished && facts & 16 != 0 {
        plan |= UNLOCK;
    }
    if mode != 3 && (owed || unpublished) && facts & 32 != 0 {
        plan |= PROMOTE;
    }
    if mode == 3 {
        plan |= DEFER;
    } else if !final_notice || state & FINAL == 0 || owed {
        plan |= THEME;
    }
    if mode == 2 || owed {
        plan |= FAILED;
    }
    plan
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        778 => release(a, b, c),
        779 => i32::from(a & (OWED | FINAL) == OWED | FINAL && b == 0),
        780 => i32::from(a == 5 && x == y),
        120 if (0..128).contains(&a) && (0..=2).contains(&b) => failure(a, b),
        // A late wired final must leave the wireless owner and its theme intact.
        123 => match (a & WIRED != 0, b != 0, c != 0) {
            (true, true, false) => 3,
            (_, true, _) => 1,
            (true, false, _) => 2,
            _ if a & (CREATED | EXPLICIT) == 0 && d == 0 => 4,
            _ => 0,
        },
        124 => i32::from(
            !(0..=if a == 1 { STARTED_NS } else { INCOMPLETE_NS }).contains(&x.saturating_sub(y)),
        ),
        125 => i32::from(
            a & FINAL == 0
                && a & (CREATED | STARTED | WIRED) != 0
                && (a & STARTED != 0
                    || b != 0
                    || c != 0
                    || y <= 0
                    || (0..=INCOMPLETE_NS).contains(&x.saturating_sub(y))),
        ),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn attribution_and_release_apply_only_to_the_named_epoch() {
        for flags in 0..16 {
            for veto in [WIRED, FINAL, CLOSING] {
                assert_eq!(evidence(veto, flags), 0);
            }
            let confirm = if flags & 3 == 0 {
                0
            } else if flags & 12 == 0 {
                1
            } else {
                2
            };
            assert_eq!(evidence(STARTED, flags), confirm);
        }
        assert_eq!(release(4, WIRED, 7), -1);
        assert_eq!(release(3, CREATED, 16 | 32), 64 | 2);
        assert_eq!(release(4, FINAL, 7 | 16 | 32), 0);
        assert_eq!(release(4, FINAL | OWED, 8 | 32), 4 | 16 | 32);
        assert_eq!(release(2, STARTED, 1 | 8 | 16 | 32), 1 | 8 | 16 | 32);
        for bits in 0..8 {
            assert_eq!(decide(780, bits, 0, 0, 0, 9, 9), i32::from(bits == 5));
            assert_eq!(decide(780, bits, 0, 0, 0, 9, 10), 0);
        }
    }
    #[test]
    fn deferred_failure_drains_before_replacement() {
        assert_eq!(failure(STARTED | CREATED, 1), 7);
        assert_eq!(failure(FINAL | OWED, 1), 4);
        assert_eq!(failure(FINAL | OWED, 0), 6);
        assert_eq!(failure(CREATED | FINAL, 1), 0);
        assert_eq!(failure(EXPLICIT, 0), 3);
        assert_eq!(decide(123, CREATED, 1, 1, 1, 0, 0), 1);
    }
    #[test]
    fn stale_wireless_end_does_not_retire_usb() {
        for slot in 0..64 {
            let drain = slot & 2 != 0 && !(slot & 1 != 0 && slot & 16 != 0);
            for status in -1..=5 {
                assert_eq!(
                    finalized(CREATED | WIRED, status, 1, slot, 1),
                    i32::from(drain)
                );
            }
        }
    }

    #[test]
    fn duplicate_end_requires_attribution_and_bounded_retry() {
        assert_eq!(finalized(CREATED, 0, 0, 1, 0), 0);
        assert_eq!(finalized(CREATED, 0, 0, 3, 0), 1);
        assert_eq!(finalized(CREATED, 0, 0, 19, 0), 0);
        assert_eq!(finalized(CREATED, 0, 2, 0, DUPLICATE_NS), 2);
        assert_eq!(finalized(CREATED, 0, 4, 32, DUPLICATE_NS), 4);
        assert_eq!(finalized(CREATED, 0, 0, 0, DUPLICATE_NS), 3);
        assert_eq!(finalized(CREATED, 0, 4, 0, DUPLICATE_NS + 1), 3);
        assert_eq!(recheck(0, 2, true, true, 0), 250 << 8 | 5);
        assert_eq!(recheck(-1, 0, true, true, 2), 2);
        assert_eq!(recheck(4, 1, false, false, 0), 1);
        assert_eq!(recheck(4, 0, false, false, 0), 2);
    }
}

// The owner takes one snapshot under its monitor. Attach, HUD, status,
// screen and navigation do not acquire interchangeable permissions.
// State is shared with failure/finalization processing above.
const OWNER: i32 = 1;
const USB: i32 = 2;
const PEER: i32 = 4;
const STOP: i32 = 8;
const END: i32 = 16;
const POSTED: i32 = 32;
const CLIENT: i32 = 64;
const SESSION: i32 = 128;

pub(super) fn access(
    op: i32,
    state: i32,
    f: i32,
    detail: i32,
    extra: i32,
    gen: i64,
    wanted: i64,
) -> i32 {
    if !(0..128).contains(&state) || !(0..256).contains(&f) {
        return -1;
    }
    let valid = gen == wanted && f & OWNER != 0 && state & CLOSING == 0;
    let running = state & (STARTED | FINAL) == STARTED;
    let usb = f & USB != 0;
    let wired = state & WIRED != 0;
    let wireless = valid && f & (USB | STOP | END) == 0 && state & FINAL == 0;
    let route = wireless && running && !wired;
    let published = wireless
        && running
        && f & (PEER | POSTED) == (PEER | POSTED)
        && (f & CLIENT != 0 || f & SESSION != 0 && detail == 1);
    i32::from(match op {
        // Explicitly selected or already active sessions need no AA arbitration.
        560 => !(detail == 7 || usb || wired || f & PEER != 0 && running),
        561 => valid && running && wired == usb && f & STOP == 0,
        562 => route,
        563 => route && detail == 15 && extra > 0, // matching screen, no pending detach
        564 => published,
        565 => wireless && (published || f & CLIENT != 0) && extra == 3,
        566 => {
            return if !valid {
                7
            } else if state & CREATED == 0 {
                6
            } else if state & FINAL != 0 {
                8
            } else {
                0
            }
        }
        567 => valid && state & FINAL == 0 && f & STOP != 0 && detail == 7,
        // Pending owner supersession is keyed by address AND user profile.
        568 => detail & 1 != 0 || detail == 6 && gen == wanted,
        569 => detail & 6 == 6,
        // A wired generation is never interchangeable with a wireless
        // RouteTicket. A queued Long also expires as soon as a ticket takes over.
        571 => {
            valid && (wired || usb) && state & FINAL == 0 && f & (STOP | END) == 0 && detail == 0
        }
        _ => return -1,
    })
}

// One observation decides whether a connection can arm the two phone
// channels. An identification is a separate edge: verify that the original
// service is still current even if the caller has been descheduled.
pub(super) fn subscribe(state: i32, access_bits: i32, sample: i32, generation: i64, token: i64) -> i32 {
    if state & !127 != 0 || access_bits & !255 != 0 || sample & !63 != 0 || access_bits & OWNER == 0 {
        return 0;
    }
    let identified = token < 0;
    let client = access_bits & CLIENT != 0;
    let ready = if identified {
        client && state & (CLOSING | FINAL) == 0 && sample & 1 != 0 && access_bits & (USB | STOP | END) == 0
    } else {
        access(564, state, access_bits, (sample >> 1) & 1, 0, generation, token) == 1
    };
    if !ready { return 0; }
    let phase = i32::from(client) | (i32::from(identified)<<1);
    let tasks = super::owner_steps::decide(134,3,(sample>>2)&3,sample>>4,phase,0,0);
    tasks | (i32::from(client) << 2)
}

pub(super) fn watch(channel: i32, event: i32, sample: i32, row: &mut [i32], value: i64) -> Option<i64> {
    let state = sample >> 14;
    let flags = (sample >> 6) & 255;
    let active = access(565,state,flags,sample & 1,(sample >> 4) & 3,0,0);
    if active < 0 { return None; }
    let facts = active | (sample & 14) | (i32::from(flags & CLIENT != 0) << 4);
    super::owner_steps::phone::update(channel,event,facts,row,value)
}

#[cfg(test)]
mod access_tests {
    use super::*;

    #[test]
    fn wired_and_wireless_start_have_disjoint_effects() {
        for facts in 0..32 {
            let result = start(1, facts);
            assert_eq!(result & 1, 1);
            assert_eq!(result & 2 != 0, facts & 7 == 0);
            assert_eq!(result & 12, 0);
            for wired in [-1,0,2,3] {
                let result = start(wired, facts);
                assert_eq!(result & 3, 0);
                assert_eq!(result & 4 != 0, facts & 8 != 0);
                assert_eq!(result & 8 != 0, facts & 16 != 0);
            }
        }
    }
    #[test]
    fn phone_service_sample_expires_on_replacement_or_disconnect() {
        let cp = OWNER | CLIENT;
        assert_eq!(subscribe(0, cp, 1, 10, -1), (500 << 8) | 7);
        for edge in [CLIENT, OWNER, cp|USB, cp|END, cp|STOP] {
            assert_eq!(subscribe(0, edge, 1, 10, -1), 0);
        }
        let active = OWNER | PEER | SESSION | POSTED;
        assert_eq!(subscribe(STARTED,active,3,10,10),(500 << 8)|3);
        assert_eq!(subscribe(STARTED,active,3,10,9),0);
        for flags in 0..256 {
            for live in 0..=3 {
                let sample = (STARTED << 14) | (flags << 6) | (live<<4) | 3;
                let mut row = [1,0,-1,-1,0];
                let valid = access(565,STARTED,flags,1,live,0,0) == 1;
                assert_eq!(watch(1,0,sample,&mut row,0),Some(if valid {8} else {5}));
            }
        }
    }
    #[test]
    fn independent_hud_projection_link_and_phone_receipts() {
        let base = OWNER | PEER | POSTED | SESSION;
        for bits in 0..256 {
            for state in 0..128 {
                let run = state & (STARTED | FINAL) == STARTED;
                let live = bits & OWNER != 0 && state & CLOSING == 0;
                let phone = live && bits & (STOP | USB | END) == 0 && state & FINAL == 0;
                let published = phone
                    && run
                    && bits & (PEER | POSTED) == PEER | POSTED
                    && bits & (CLIENT | SESSION) != 0;
                assert_eq!(access(564, state, bits, 1, 3, 4, 4), i32::from(published));
                assert_eq!(
                    access(565, state, bits, 1, 3, 4, 4),
                    i32::from(published || phone && bits & CLIENT != 0)
                );
                assert_eq!(
                    access(561, state, bits, 0, 0, 4, 4),
                    i32::from(
                        live && run
                            && bits & STOP == 0
                            && ((bits & USB != 0) == (state & WIRED != 0))
                    )
                );
                assert_eq!(
                    access(562, state, bits, 0, 0, 4, 4),
                    i32::from(phone && run && state & WIRED == 0)
                );
            }
        }
        for op in [561, 562, 563, 564, 565, 567] {
            assert_eq!(access(op, STARTED, base, 1, 3, 4, 5), 0);
        }
        assert_eq!(access(565, STARTED, base, 1, 2, 4, 4), 0);
        assert_eq!(access(565, STARTED, base, 0, 3, 4, 4), 0);
        assert_eq!(access(563, STARTED, base, 15, 1, 4, 4), 1);
        assert_eq!(access(563, STARTED, base, 15, 0, 4, 4), 0);
        assert_eq!(access(560, 0, OWNER, 7, 0, 4, 4), 0);
        assert_eq!(access(560, 0, OWNER, 1, 0, 4, 4), 1);
    }
}

// Remote title acknowledgement is local to one dispatch. Strings, object
// identities and worker threads stay in DiPO. A phone title may race the
// return of the sender after both workers have already succeeded.
pub(super) fn hud(op: i32, flags: i32, a: i32, b: i32, words: &mut [i32], now: i64, generation: i64) -> Option<i64> {
    const CLEAR: i32 = 8;
    let [key, ack, lo, hi, at_lo, at_hi] = words else { return None };
    let live = flags & 32 != 0;
    let join = |low: i32, high: i32| (i64::from(high) << 32) | i64::from(low as u32);
    let valid = live && flags & 64 != 0 && join(*lo, *hi) == generation
        && (0..=2_000_000_000).contains(&now.saturating_sub(join(*at_lo, *at_hi)));
    let facts = flags & 31;
    let action = match op {
        781 => {
            let old = if valid { facts & 4 } else { 0 };
            let plan = title(781, i32::from(live) | (((facts & 3) | old) << 1), 0, 0, 0);
            *key = a;
            *ack = 0;
            *lo = generation as i32;
            *hi = (generation >> 32) as i32;
            *at_lo = now as i32;
            *at_hi = (now >> 32) as i32;
            if plan == 0 { CLEAR } else { plan }
        }
        785 => {
            let mut source = (facts & 1) | (i32::from(live) << 1);
            if valid { source |= (facts & 6) << 1; }
            let plan = title(785, a, source, *ack, 0);
            if !valid || plan & 2 != 0 { plan | CLEAR } else { plan }
        }
        _ if !valid => CLEAR,
        782 => match title(782, a, *key, b, facts) { 0 => CLEAR, other => other },
        783 => {
            *ack = title(783, facts, *ack, a, 0);
            if *ack < 0 { CLEAR } else { 0 }
        }
        784 => match title(784, facts, 0, 0, 0) { 2 => CLEAR, other => other },
        _ => return None,
    };
    Some(i64::from(action))
}

fn title(op: i32, a: i32, b: i32, c: i32, d: i32) -> i32 {
    match op {
        781 if a & 3 == 3 => {
            if a & 4 != 0 {
                1
            } else if a & 8 != 0 {
                2
            } else {
                0
            }
        }
        782 => {
            let expected = if b < 0 { c } else { b };
            match (a == expected, d) {
                (true, 7) => 1,  // dispatch, worker, down
                (true, 11) => 2, // dispatch, worker, existing press
                _ => 0,
            }
        }
        783 if a == 0 || a == 3 => b, // no distinct worker match
        783 if c == 0 && matches!(a, 1 | 2) => a | b,
        783 => -1,
        784 if a & 3 != 3 => 0,
        784 if a == 31 => 1,
        784 => 2,
        // Mark phone source, consume a non-empty title, confirm change.
        785 if a == 2 && b & 1 != 0 => {
            let mut plan = i32::from(b & 2 != 0);
            if b & 4 != 0 {
                plan |= 2;
                if b & 8 == 0 && c == 3 {
                    plan |= 4;
                }
            }
            plan
        }
        _ => 0,
    }
}

#[cfg(test)]
mod title_tests {
    use super::title;
    #[test]
    fn key_pair_and_title_are_scoped_to_generation_and_inclusive_deadline() {
        let start = 17_000_000_000;
        let owner = 1_i64 << 39;
        for (age, gen, expected) in [(0, owner, 15), (2_000_000_000, owner, 15),
            (-1, owner, 9), (2_000_000_001, owner, 9), (20, owner + 1, 9)] {
            let mut row = [0; 6];
            assert_eq!(super::hud(781,35,5,0,&mut row,start,owner), Some(1));
            assert_eq!(super::hud(782,96|7,5,3,&mut row,start,owner), Some(1));
            assert_eq!(super::hud(782,96|11,5,3,&mut row,start,owner), Some(2));
            for bit in [2,1] { assert_eq!(super::hud(783,96|bit,0,0,&mut row,start,owner),Some(0)); }
            assert_eq!(super::hud(785,96|3,2,0,&mut row,start+age,gen),Some(expected));
        }
    }
    #[test]
    fn only_two_completed_halves_confirm_a_changed_nonempty_phone_title() {
        assert_eq!(title(782, 3, -1, 3, 7), 1);
        assert_eq!(title(782, 3, 4, 3, 7), 0);
        assert_eq!(title(782, 4, 4, 3, 11), 2);
        assert_eq!(title(782, 4, 4, 3, 15), 0);
        assert_eq!(title(783, 2, 1, 4, 0), -1);
        assert_eq!(title(783, 0, 1, 4, 0), 1);
        for bits in 0..16 {
            for ack in 0..4 {
                for src in 0..4 {
                    let result = title(785, src, bits, ack, 0);
                    let phone = src == 2 && bits & 1 != 0;
                    assert_eq!(result & 1 != 0, phone && bits & 2 != 0);
                    assert_eq!(result & 2 != 0, phone && bits & 4 != 0);
                    assert_eq!(result & 4 != 0, phone && bits & 12 == 4 && ack == 3);
                }
            }
        }
    }
}
