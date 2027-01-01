// SPDX-License-Identifier: GPL-3.0-or-later
//! PP publication and DiPO hand-off. Android compares local object, profile,
//! address and serial identities. No identifying string leaves the process.
//! All plans are synchronous. A blocking Binder read invalidates a permit.
const CREATED: i32 = 1;
const STARTED: i32 = 2;
const WIRED: i32 = 4;
const FINAL: i32 = 8;
const EXPLICIT: i32 = 32;
const CLOSING: i32 = 64;
const TRIES: i64 = 4;
const WATCH_MS: i64 = 10_000;
const LEARNED_MS: i64 = 5_000;
const YOUNG_NS: i64 = 15_000_000_000;
const SLOT_LIMIT: i32 = 4;

// Retire only a previously signalled wireless start. 2 is an attempted
// start without a reply, which requires consulting PP before publishing.
fn carry(flags: i32, tries: i64) -> i32 {
    if flags & (1 | 2 | 16 | 64) != (1 | 2 | 64) || flags & 32 != 0 || !(0..TRIES).contains(&tries)
    {
        return 0;
    }
    match flags & 12 {
        4 | 12 => 1,
        8 => 2,
        _ => 0,
    }
}

// The low bits are ordered as in retired after removing the claim marker. 8, 16, 32, 64 are
// active, confirmed, finalized, same profile and peer respectively.
// A late reply can coincide with a second phone. A confirmed B session
// cancels an outstanding B end, but never A's individually addressed end.
// 0 wait, 1 retire without sending, 2 probe remote, 3 eligible to submit.
fn owed(flags: i32, tries: i64) -> i32 {
    if flags & 7 != 2 {
        return 0;
    } // closing, member, submitting
    const SAME_LIVE: i32 = 8 | 16 | 64;
    const SESSION: i32 = SAME_LIVE | 32;
    if flags & SESSION == SAME_LIVE || !(0..TRIES).contains(&tries) {
        return 1;
    }
    if tries > 0 && flags & 384 == 256 {
        return 0;
    } // timer armed but not due
    if tries > 0 || flags & 512 != 0 {
        2
    } else {
        3
    }
}

// One projection selection. Peer/attempt objects stay behind the JNI boundary.
// Bits in policy: learned, BTCM, live attach, same address, fresh for another
// peer, deferred for another profile, deferred for this peer.
// The receipt travels with the old Java peer, never with the latest owner.
// Its claim covers the profile read, remote probe and submission. A call
// back into the owner during any of them cannot start a second delivery.
pub(super) fn retired(event: i32, flags: i32, proof: i32, row: &mut [i32]) -> Option<i64> {
    let [tries, uncertain, claim] = row else {
        return None;
    };
    if !(0..=TRIES as i32).contains(tries)
        || !(0..=2).contains(uncertain)
        || !matches!(*claim, 0 | 2..=4)
        || !(0..512).contains(&flags)
        || !(0..32).contains(&proof)
    {
        return None;
    }
    let prior = *claim;
    let probe = i32::from(*uncertain != 0);
    let plan = owed((flags & !4) | (probe << 9), i64::from(*tries));
    // Once another session with this profile and phone has attempted
    // status 3, a missing return is not evidence that PP rejected it.
    // Status 4 must now be reconciled by that session, even if it ends
    // before the timer fires. Never discard an unrelated phone's end.
    const SAME_NEWER: i32 = 4 | 8 | 64;
    let replaced = flags & SAME_NEWER == SAME_NEWER;
    let valid = !replaced && plan >= 2;
    Some(match event {
        0 if prior == 0 && proof == 0 => {
            if replaced {
                return Some(1);
            }
            if valid {
                *claim = plan;
            }
            i64::from(plan)
        }
        1 if matches!(prior, 2 | 3) => {
            *claim = 0;
            if !valid || plan != prior || proof & 3 != 3 {
                return Some(1);
            }
            // Empty, unavailable and another phone are all insufficient
            // evidence if the start itself was never acknowledged.
            if *uncertain == 1 && proof & 28 != 16 {
                return Some(1);
            }
            // The old service may already have cleared the phone.
            let remote = 3 | (probe << 3) | ((proof & 12) << 2);
            if super::cp_bootstrap::decide(654, remote, prior, 0, 0, 0, 0) != 2 {
                return Some(1);
            }
            *claim = 4;
            3
        }
        // Profile and IPC exceptions spend the same bounded budget.
        2 if prior != 0 && proof == 0 => {
            *claim = 0;
            *tries = tries.saturating_add(1).min(TRIES as i32);
            if !valid {
                return Some(1);
            }
            if *tries < TRIES as i32 {
                4
            } else {
                5
            }
        }
        3 if prior == 4 && proof == 0 => {
            *claim = 0;
            1
        }
        _ => 0,
    })
}

fn selection(flags: i32, session: i32, policy: i32, proof: i32) -> i32 {
    if !(0..32).contains(&flags) || !(0..128).contains(&policy)
        || !matches!(proof, 0 | 1 | 3) || policy & 3 == 0 && proof == 0 {
        return -1;
    }
    let replace = flags & 1 == 0 && flags & 14 != 0;
    if !replace && flags & 17 == 0 && session & (FINAL | CREATED | WIRED) == CREATED {
        return 1;
    }
    // Clear an obsolete deferred request and foreign fresh bond. Do not
    // redirect another phone's live BT attachment to the selected peer.
    let forget = policy & 64 != 0 || replace && policy & 32 != 0;
    let bridge = match policy & 13 {
        1 => 8,
        5 => 32,
        _ => 0,
    };
    bridge | (i32::from(forget) << 1) | (i32::from(policy & 16 != 0) << 2)
        | (i32::from(replace || session & (EXPLICIT | FINAL) == EXPLICIT) << 4)
}

fn publish(flags: i32) -> i32 {
    if flags & 1 == 0 {
        1
    } else if flags & 2 != 0 {
        24
    } else if flags & 4 == 0 {
        2
    } else if flags & 8 != 0 {
        3
    } else if flags & 48 == 32 && flags & 448 != 0 {
        4
    } else {
        0
    }
}

// 0 add, 1 replace a stale cached entry, 15 stale owner, 16/17 refuse.
fn missing(flags: i32) -> i32 {
    if flags & 1 == 0 {
        15
    } else if flags & 2 != 0 {
        16
    } else if flags & 4 == 0 {
        0
    } else if flags & 24 == 0 {
        1
    } else {
        17
    }
}

// Every attribution is made against the session sampled AFTER a blocking
// platform read. No string, BT address or user identifier enters this table.
// Returns 0 accept, 1/2 close late/blocked, 3 query AA, 4 accept new bond,
// 5 suppress, 6..13 old diagnostic codes, 14/15 foreign, 16 wired, 17 stale.
fn details(epoch: i32, gate: i32, peer: i32, aa: i32) -> i32 {
    if !(0..=7).contains(&aa) || !(0..=255).contains(&gate) || !(0..=4095).contains(&peer) {
        return -1;
    }
    let selected = peer & 1 != 0;
    let cancelled = peer & 2 != 0;
    let late = cancelled && peer & 12 == 12 && (peer & 16 == 0 || peer & 32 != 0);
    match () {
        _ if gate & 1 != 0 => 16, // switched to USB
        _ if epoch != 0 => epoch,
        _ if gate & 6 != 6 => 17,   // final count or handshake changed
        _ if gate & 24 != 24 => 13, // profile changed while reading, or mismatched session origin
        _ if gate & 32 != 0 => 9,
        _ if gate & 64 != 0 => 10, // one identity per epoch
        _ if !selected && late => 1,
        _ if !selected && peer & 64 != 0 => 2,
        _ if peer & 128 != 0 => 14,
        _ if selected && peer & 256 == 0 => 13,
        _ if selected && (peer & 512 == 0 || peer & 1024 != 0 && peer & 2048 == 0) => 11,
        _ if selected => 0,
        _ if gate & 128 != 0 => 15,
        _ if aa & 1 == 0 => 3,
        _ if aa & 2 == 0 => 0,
        _ if aa & 4 != 0 => 4,
        _ => 5,
    }
}

// Both peer observations use the same five bits: presence, profile,
// address, learned identity and device match. Owner references never cross JNI.
// The low five result bits select the OEM notification. Higher bits apply the
// entire attribution decision atomically under the DiPO monitor.
fn attribute(state: i32, gate: i32, peers: i32, proof: i32, generation: i64, token: i64) -> i32 {
    if !(0..4096).contains(&peers) || !(0..16).contains(&proof) { return -1; }
    let epoch = super::cp_session::access(566, state, (proof >> 3) & 1, 0, 0, generation, token);
    let combined = (peers & 1) | ((peers & 30) << 7) | (peers >> 4 & 254);
    let next = details(epoch, gate, combined, proof & 7);
    const CLAIM: i32 = 32;
    const LEARNED: i32 = 64;
    const BLOCK: i32 = 128;
    const STOP: i32 = 256;
    const FRESH: i32 = 512;
    const SUPPRESS: i32 = 1024;
    const RELEASE: i32 = 2048;
    next | match next {
        0 => CLAIM | LEARNED | RELEASE,
        1 => CLAIM | BLOCK | STOP | RELEASE | if peers & (8 << 5) != 0 { LEARNED } else { 0 },
        2 => CLAIM | LEARNED | STOP | RELEASE,
        4 => CLAIM | LEARNED | FRESH | RELEASE,
        5 => SUPPRESS | RELEASE,
        13 | 16 => RELEASE,
        _ => 0,
    }
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        470 if (0..128).contains(&a) => carry(a, x),
        471 if (0..1024).contains(&a) => owed(a, x),
        // Proof after the remote query: same profile, same owner, still final, no intervening submit.
        472 => i32::from(a == 1 && b == 1 && c == 1 && d == 0 && (0..TRIES).contains(&x)),
        473 if (0..512).contains(&a) => publish(a),
        474 if (0..32).contains(&a) => missing(a),
        // Reserve only after the live PP/profile reads. A previously uncertain
        // start needs a matching peer, a confirmed end may have lost its ACK.
        // 1 write, 2 cleared remotely. No repeated refresh escapes the bound.
        475 if a == 3 && (0..TRIES).contains(&x) => match (b, c) {
            (1, 2) if x > 0 => 2,
            (1, 0..=3) | (2, 1) => 1,
            _ => 0,
        },
        475 => 0,
        476 => i32::from((0..TRIES).contains(&x)),
        478 if a >= 0 => a.saturating_add(1).saturating_sub(SLOT_LIMIT).max(0),
        // Re-open SPP only on unintentional wireless loss. The Java monitor
        // checks token identity; all outstanding requests veto the return.
        479 => i32::from(a == 2 && b >= 0 && x == y),
        480 => i32::from(
            a & (CREATED | STARTED | WIRED | FINAL | EXPLICIT | CLOSING) == FINAL
                && b == 0
                && c == 0
                && d == 3,
        ),
        // Automatic takeover, early SPP while a selection is verifying.
        481 => i32::from(
            b >= 0
                && a & 15 == 1
                && a & 48 != 16
                && (a & 64 == 0 || c & (STARTED | FINAL) != STARTED || a & 128 != 0),
        ),
        482 => i32::from(b >= 0 && a == 25 && c == 1),
        // A disconnect with an unknown profile may match a live local slot.
        // A stored PP row always requires a positively matched profile.
        483 => i32::from(a & 1 != 0 && (b < 0 || b == c) && (a & 14 != 6)),
        484 => {
            i32::from(a & 3 == 3 && b == 1 && c == 1 && (a & 4 == 0 || a & 8 != 0 || a & 48 == 0))
        }
        // Expiry: 1 retry on first learned peer, 2 unlock, 3 end fallback.
        485 if a & 7 == 1 && x == y => {
            if a & 24 == 8 {
                1
            } else if a & 32 != 0 {
                3
            } else {
                2
            }
        }
        485 => 0,
        486 => WATCH_MS.saturating_sub(x).min(y).max(1) as i32,
        487 => i32::from(a == 6),
        // A young live attachment belongs to its own peer. 1 detach,
        // 2 wait for it, 3 restore other peer, 4 new bootstrap.
        488 => {
            if a & 1 == 0 {
                4
            } else if (0..YOUNG_NS).contains(&x.saturating_sub(y)) {
                match a & 6 {
                    6 => 1,
                    2 => 2,
                    _ => 3,
                }
            } else if x < y {
                3
            } else {
                1
            }
        }
        489 => i32::from(a & 1 == 0 && a & 14 != 0 && a & 48 == 0),
        490 => {
            if a == 1 {
                LEARNED_MS as i32
            } else {
                WATCH_MS as i32
            }
        }
        491 => i32::from(a & 3 == 3 && b & (STARTED | FINAL) == STARTED && a & 28 == 0),
        // A different profile supersedes an unconfirmed selection. Within
        // one profile, defer the latest selection until negotiation finishes.
        492 => selection(a, b, c, d),
        493 => i32::from(a & 1 != 0 || a == 0 && y != 0 && x.saturating_sub(y) >= YOUNG_NS),
        494 => i32::from(a == 5 && b & (STARTED | WIRED | FINAL) == STARTED),
        495 => i32::from(a == 7),
        496 if (0..16).contains(&a) => match () {
            _ if a & 1 != 0 => 1, // live handshake
            _ if a & 6 == 6 => 2, // matching cancelled learned device
            _ if a & 8 != 0 => 3, // peer that has just ended
            _ => 0,
        },
        497 => attribute(a,b,c,d,x,y),
        // One decision for both immediate and Handler-queued Bluetooth bootstrap.
        // a: owner, closing, same selection, paired, allowed, check AA, fresh, verifying.
        // d: AA query pending (-1), inactive (0), active (1).
        498 if (0..256).contains(&a) && (-1..=1).contains(&d) => match () {
            _ if a & 7 != 5 || b < 0 || b != c || x != y => 0, // stale, no side effects
            _ if a & 8 == 0 => 6,
            _ if a & 16 == 0 => {
                if a & 128 != 0 && d == -1 {
                    4
                } else {
                    6
                }
            }
            _ if a & 32 == 0 || d == 0 => 1,
            _ if d == -1 => 3, // ask the platform without the owner monitor
            _ if a & 64 != 0 => 2,
            _ if a & 128 != 0 => 4,
            _ => 5,
        },
        // Only retire a matching queued attach that actually lost arbitration.
        499 if c == 19 && matches!(b, 4 | 5) && (matches!(a, 5 | 6) || (a == 4 && d == 1)) => b,
        499 => 0,
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn automatic_and_queued_spp_require_the_same_selection_and_user() {
        let probe = |flags, user, aa, gen| decide(498, flags, 0, user, aa, 7, gen);
        assert_eq!(probe(61, 0, -1, 7), 3);
        assert_eq!(probe(61, 0, 0, 7), 1);
        assert_eq!(probe(61, 0, 1, 7), 5);
        assert_eq!(probe(125, 0, 1, 7), 2);
        assert_eq!(probe(189, 0, 1, 7), 4);
        for aa in [-1, 0, 1] {
            for flags in 0..256 {
                assert_eq!(probe(flags, 1, aa, 7), 0);
                assert_eq!(probe(flags, 0, aa, 8), 0);
                assert_eq!(probe(flags & !4, 0, aa, 7), 0);
            }
        }
        for flags in 0..32 {
            assert_eq!(decide(499, 0, 4, flags, 0, 0, 0), 0);
            assert_eq!(decide(499, 4, 4, flags, -1, 0, 0), 0);
            assert_eq!(
                decide(499, 5, 4, flags, 1, 0, 0),
                if flags == 19 { 4 } else { 0 }
            );
        }
    }
    #[test]
    fn attribute_preserves_epoch_and_identity_and_issues_only_complete_actions() {
        let gate = 30;
        for bits in 0..4096 {
            let peers = bits & 1 | (bits >> 7 & 30) | ((bits & 254) << 4);
            for aa in [0,1,3,7] {
                let action = attribute(CREATED,gate,peers,aa|8,2,2);
                let expected = details(0,gate,bits,aa);
                assert_eq!(action & 31, expected);
                assert_eq!(action & 32 != 0, matches!(expected,0|1|2|4));
                assert_eq!(action & 64 != 0, matches!(expected,0|2|4) || expected==1 && bits&16!=0);
                assert_eq!(action & 128 != 0, expected==1);
                assert_eq!(action & 256 != 0, matches!(expected,1|2));
                assert_eq!(action & 512 != 0, expected==4);
                assert_eq!(action & 1024 != 0, expected==5);
                assert_eq!(action & 2048 != 0, matches!(expected,0|1|2|4|5|13|16));
            }
        }
        for (proof,token) in [(1,2),(9,3)] {
            assert_eq!(attribute(CREATED,gate,0,proof,2,token),7);
        }
    }
    #[test]
    fn details_follow_only_the_sampled_user_handshake_and_transport() {
        let live = 2 | 4 | 8 | 16;
        assert_eq!(details(0, live, 0, 0), 3);
        assert_eq!(details(0, live, 0, 1), 0);
        assert_eq!(details(0, live, 0, 3), 5);
        assert_eq!(details(0, live, 0, 7), 4);
        for peer in [0, 1 | 256 | 512, 2 | 4 | 8, 64] {
            assert_eq!(details(0, live | 1, peer, 1), 16);
            for mask in [2, 4, 8, 16] {
                assert!(matches!(details(0, live ^ mask, peer, 1), 13 | 17));
            }
        }
        assert_eq!(details(0, live, 1 | 256 | 512, 3), 0);
        assert_eq!(details(0, live, 1 | 256 | 512 | 1024, 3), 11);
        assert_eq!(details(0, live, 2 | 4 | 8, 1), 1);
        assert_eq!(details(0, live, 64, 1), 2);
    }
    #[test]
    fn only_one_owner_can_spend_a_retired_end() {
        for prior_tries in 0..4 {
            for uncertain in 0..3 {
                let mut old = [prior_tries, uncertain, 0];
                let plan = if prior_tries == 0 && uncertain == 0 {
                    3
                } else {
                    2
                };
                assert_eq!(retired(0, 2, 0, &mut old), Some(plan));
                assert_eq!(retired(0, 2, 0, &mut old), Some(0));
                for proof in 0..32 {
                    for replaced in [0, 4, 4 | 8, 8 | 64, 4 | 8 | 64] {
                        let mut row = old;
                        let should_write = proof & 3 == 3
                            && replaced != 76
                            && (plan == 3
                                || (proof & 4 == 0
                                    && (uncertain == 0
                                        || (proof & 8 == 0
                                            && (uncertain == 2 || proof & 16 != 0)))));
                        assert_eq!(
                            retired(1, 2 | replaced, proof, &mut row),
                            Some(if should_write { 3 } else { 1 })
                        );
                        assert_eq!(retired(1, 2, 3, &mut row), Some(0));
                        assert_eq!(retired(3, 2, 0, &mut row), Some(i64::from(should_write)));
                    }
                }
                assert_eq!(
                    retired(2, 2, 0, &mut old),
                    Some(if prior_tries < 3 { 4 } else { 5 })
                );
                assert_eq!(retired(2, 2, 0, &mut old), Some(0));
                assert_eq!(old[0], prior_tries + 1);
                assert_eq!(retired(0, 2 | 4 | 8 | 64, 0, &mut old), Some(1));
            }
        }
        // Reentrant read changed owner, profile, service or membership.
        for flags in [1, 0, 2 | 4 | 8 | 64, 2 | 4 | 8 | 32 | 64] {
            let mut row = [1, 0, 0];
            assert_eq!(retired(0, 2, 0, &mut row), Some(2));
            assert_eq!(retired(1, flags, 3, &mut row), Some(1));
        }
        assert_eq!(retired(0, 2, 0, &mut [0; 4]), None);
        assert_eq!(retired(0, 2, 0, &mut [-1, 0, 0]), None);
    }
    #[test]
    fn bounded_acknowledgement_and_reentrant_closure() {
        for i in 0..=5 {
            for f in 0..128 {
                let result = carry(f, i);
                let owe = f & 1 != 0
                    && f & 2 != 0
                    && f & 12 != 0
                    && f & 16 == 0
                    && f & 32 == 0
                    && f & 64 != 0
                    && i < 4;
                assert_eq!(result != 0, owe);
                assert_eq!(result == 2, owe && f & 4 == 0);
            }
        }
        assert_eq!(owed(2, 0), 3);
        assert_eq!(owed(2 | 8 | 16 | 64, 0), 1);
        assert_eq!(owed(2 | 8 | 16 | 64 | 32, 0), 3);
        assert_eq!(owed(2 | 256, 1), 0);
        assert_eq!(owed(2 | 256 | 128, 1), 2);
        assert_eq!(owed(2 | 512, 0), 2);
        assert_eq!(owed(2, 4), 1);
        for f in 0..8 {
            assert_eq!(
                decide(472, f & 1, (f >> 1) & 1, (f >> 2) & 1, 0, 1, 0),
                i32::from(f == 7)
            );
        }
        assert_eq!(decide(472, 1, 1, 1, 0, 4, 0), 0);
        for tries in -1..=5 {
            for peer in 0..4 {
                let call = |plan| decide(475, 3, plan, peer, 0, tries, 0);
                let allowed = (0..4).contains(&tries);
                assert_eq!(call(1), if !allowed { 0 } else if tries > 0 && peer == 2 { 2 } else { 1 });
                assert_eq!(call(2), i32::from(allowed && peer == 1));
                assert_eq!(call(3), 0);
            }
        }
    }
    #[test]
    fn explicit_selection_never_steals_a_live_attach() {
        for state in 0..64 {
            for policy in 0..128 {
                for profile in [0, 1, 2, 4, 8, 16] {
                    let choice = selection(profile, state, policy, 3);
                    let replace = matches!(profile, 2 | 4 | 8);
                    if profile == 0 && state & 13 == CREATED {
                        assert_eq!(choice, 1);
                    } else {
                        assert_eq!(choice & 2 != 0, policy & 64 != 0 || replace && policy & 32 != 0);
                        assert_eq!(choice & 8 != 0, policy & 13 == 1);
                        assert_eq!(choice & 32 != 0, policy & 13 == 5);
                        assert_eq!(choice & 4 != 0, policy & 16 != 0);
                        assert_eq!(choice & 16 != 0, replace || state & 40 == 32);
                    }
                    assert_eq!(selection(profile, state, policy, 0) < 0, policy & 3 == 0);
                }
            }
        }
    }
    #[test]
    fn slot_and_bootstrap_boundaries() {
        for f in 0..16 {
            for user in -1..=2 {
                let serial_ok = f & 2 == 0 || f & 4 == 0 || f & 8 != 0;
                assert_eq!(
                    decide(483, f, user, 1, 0, 0, 0),
                    i32::from(f & 1 != 0 && (user < 0 || user == 1) && serial_ok)
                );
            }
        }
        assert_eq!(decide(488, 3, 0, 0, 0, 100, 101), 3);
        assert_eq!(decide(488, 3, 0, 0, 0, YOUNG_NS, 1), 2);
        assert_eq!(decide(488, 3, 0, 0, 0, YOUNG_NS, 0), 1);
        assert_eq!(decide(488, 7, 0, 0, 0, 10, 1), 1);
        assert_eq!(decide(488, 0, 0, 0, 0, 10, 1), 4);
        assert_eq!(decide(486, 0, 0, 0, 0, 5_000, 10_000), 5000);
        assert_eq!(decide(486, 0, 0, 0, 0, 15_000, 10_000), 1);
    }
}
