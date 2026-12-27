// SPDX-License-Identifier: GPL-3.0-or-later
//! PP passes identity comparisons only. Tickets and holder references never leave their owner.
const WAIT: i64 = 10_000;
const SPP_WAIT: i64 = 130_000;
const PAIRING: i64 = 90_000;
const COOLDOWN: i64 = 8_000;
const RETRIES: i32 = 20;

fn selection(wanted: i32, previous: i32, relation: i32, status: i32, now: i64) -> i32 {
    match (wanted, previous, relation, status) {
        (1, _, _, _) => 1,
        (_, 2, _, _) => 2,
        (4..=7, _, _, _) => wanted,
        (0, 8..=11, _, _) => previous,
        (0, 0, 0, _) => 12,
        (0, 0, 1, _) => 13,
        (0, 0, 2, 2 | 3) => {
            if now < 0 {
                15
            } else {
                0
            }
        }
        (0, 0, 2, _) => 14,
        _ => -1,
    }
}

fn alive(scheduled: bool, spp: bool, handover: bool, elapsed: i64, remaining: i64) -> bool {
    if elapsed < 0 {
        return false;
    }
    if spp {
        return (0..=SPP_WAIT).contains(&remaining);
    }
    handover || (elapsed <= WAIT && (!scheduled || remaining >= 0))
}

// 0 unchanged, 1 new holder, 2 refresh, 3 clear, 4 unrelated END.
fn holder(status: i32, present: bool, same: bool) -> i32 {
    match status {
        2 | 3 if present && same => 2,
        2 | 3 => 1,
        0 | 1 | 4 if present => {
            if same {
                3
            } else {
                4
            }
        }
        _ => 0,
    }
}

const DUAL: i32 = 1;
const FIRST: i32 = 2;
const ASKED: i32 = 4;
const ENDED: i32 = 8;
const SCHEDULED: i32 = 16;
// 0 retain, 3 handover, 4 revoke handover, 5 invalidate pending observation,
// 7 competing activation, 8 current activation. END alone cannot approve a single-slot handover.
fn transition(status: i32, state: i32, peers: i32) -> i32 {
    let dual = state & DUAL != 0;
    let first = state & FIRST != 0;
    let ended = state & ENDED != 0;
    let scheduled = state & SCHEDULED != 0;
    let target = peers & 1 != 0;
    let previous = peers & 2 != 0;
    let other = peers & 4 != 0;
    match status {
        0 | 1 | 4 if dual && other && !ended && (first || state & ASKED != 0) => 3,
        2 | 3 if dual && ended && other => {
            if first {
                4
            } else {
                7
            }
        }
        2 | 3 if dual && (!scheduled || !target) => 0,
        2 | 3 if target => 8,
        2 | 3 if scheduled || !previous => 7,
        2 | 3 => 5,
        _ => 0,
    }
}

fn phase(bits: i32) -> i32 {
    match bits {
        0 => 0,
        _ if bits & 32 != 0 => 6,
        _ if bits & 16 != 0 => 5,
        _ if bits & 8 != 0 => 4,
        _ if bits & 4 != 0 => 3,
        _ if bits & 2 != 0 => 2,
        _ => 1,
    }
}

fn foreground(facts: i32, failure: i32, pending: i32, dual: bool) -> i32 {
    match () {
        _ if failure != 0 => failure,
        _ if facts & 1 == 0 => 12, // holder changed
        _ if facts & 2 == 0 => 6,  // not active in both tables
        _ if facts & 4 == 0 => 7,  // GPM not live
        _ if dual && facts & 8 == 0 => 9,
        _ if facts & 16 == 0 => 13, // live mask
        _ if dual && facts & 32 == 0 => 16,
        _ if facts & 64 != 0 => 14, // another handover
        _ if pending == 1 => 8,
        _ if pending != 0 => 11,
        _ if facts & 128 == 0 => 15,
        _ => 0,
    }
}

// PP owns the object references. The reducer grants the corresponding reservations
// and returns the complete numeric state in one word. -1 never grants a reservation.
const COUNT: i32 = 31;
const QUEUED: i32 = 32;
const ORIGINAL: i32 = 64;
const CONFIRMED: i32 = 128;
const HAD_SCHEDULE: i32 = 256;
const SPP: i32 = 512;
const OTHER_ENDED: i32 = 1024;
const REARMED: i32 = 2048;
const HELD: i32 = 4096;
const OTHER_ASKED: i32 = 8192;
const END_FIRST: i32 = 16384;

fn reservation(event: i32, state: i32, matched: bool) -> i32 {
    if !(0..32768).contains(&state) || state & COUNT > RETRIES {
        return -1;
    }
    match event {
        1 if matched => state | HAD_SCHEDULE | CONFIRMED,
        2 if matched
            && state & (CONFIRMED | QUEUED | ORIGINAL | SPP) == CONFIRMED
            && state & COUNT < RETRIES =>
        {
            state.saturating_add(1) | QUEUED
        }
        3 if matched && state & (CONFIRMED | QUEUED | ORIGINAL) == CONFIRMED | QUEUED => {
            state & !QUEUED
        }
        4 if matched => (state & !QUEUED) | ORIGINAL,
        5 if matched => state & !ORIGINAL,
        6 if matched && state & SPP == 0 => (state & !QUEUED) | SPP,
        7 => {
            let mut next = (state & !COUNT) | OTHER_ENDED;
            if state & HAD_SCHEDULE != 0 {
                next |= REARMED;
            }
            if state & END_FIRST != 0 {
                next &= !QUEUED;
            }
            next
        }
        8 => state & !(OTHER_ENDED | QUEUED | HELD | COUNT),
        9 if matched && state & QUEUED != 0 => (state & !QUEUED) | HELD,
        10 if state & OTHER_ASKED == 0 => (state & !COUNT) | OTHER_ASKED,
        11 => state & !OTHER_ASKED,
        12 if matched => state | HAD_SCHEDULE | CONFIRMED | END_FIRST,
        _ => -1,
    }
}

// Each SPP reservation consumes its own budget at creation. Low byte is the new
// counter, upper bytes the next delay; zero delay on the last send seals the arm.
const SPP_DELAY: i32 = 3500;
const SPP_DEFER: i32 = 1000;
const SPP_WINDOW: i64 = 12_000;
fn spp_reservation(event: i32, count: i32, age: i64) -> i32 {
    if !(0..=SPP_WINDOW).contains(&age) {
        return -1;
    }
    match (event, count) {
        (0, 0) => SPP_DELAY << 8,
        (1, 0) => (SPP_DELAY << 8) | 1,
        (1, 1) => 2,
        (2, 0..=3) if age.saturating_add(i64::from(SPP_DEFER)) <= SPP_WINDOW => {
            (SPP_DEFER << 8) | count.saturating_add(1)
        }
        _ => -1,
    }
}

// The Java side only adds these bounded durations to elapsedRealtime timestamps.
fn delay(event: i32, protocol: i32, age: i64) -> i32 {
    match (event, protocol) {
        (0, _) => 500,
        (1, 1) => 20,
        (1, 2) => 1000,
        (2, _) => 10_000,
        (3, _) => 18_000,
        (4, _) if age >= 0 => i32::try_from(8050_i64.saturating_sub(age).max(0)).unwrap_or(-1),
        (5, _) if matches!(age, 20 | 1000) => i32::try_from(age.saturating_add(1000)).unwrap_or(-1),
        (6, _) => 250,
        _ => -1,
    }
}

// No generation token is carried by a PP status. A displaced or reused identity
// requires independent evidence. A ready callback cannot end a pending SPP on
// the strength of a leftover database row. Status 5 here denotes ready only.
// PP judges a report at the entry of the stock method, before slot and record
// are stored. There (entry) the live session decides, and the caller has ruled
// out another phone of this protocol. Elsewhere slot and record must agree too.
fn corroborated(status: i32, facts: i32, record: i32, slot: i32) -> i32 {
    let active = |value| matches!(value, 2 | 3);
    let same = facts & 1 != 0;
    let session = facts & 2 != 0;
    let gpm = facts & 4 != 0;
    let ready = facts & 8 != 0;
    let requested = facts & 16 != 0;
    let spp = facts & 32 != 0;
    let entry = facts & 64 != 0;
    i32::from(match status {
        2 | 3 => session && gpm && (entry || same && active(slot) && active(record)),
        0 | 1 | 4 => !session,
        5 => ready && ((same && active(slot) && session && gpm) || (requested && spp)),
        _ => false,
    })
}

fn next_epoch(value: i32) -> i32 {
    match value {
        0..=99_999_998 => value.saturating_add(1),
        99_999_999 => 1,
        _ => -1,
    }
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    let bit = |v| matches!(v, 0 | 1);
    match op {
        1 => selection(a, b, c, d, x),
        2 if bit(a) && bit(b) && bit(c) => i32::from(alive(a != 0, b != 0, c != 0, x, y)),
        3 if bit(a) && bit(b) && (0..8).contains(&c) => match () {
            _ if a == 0 => 1,
            _ if b == 0 || !(0..=PAIRING).contains(&x) => 2,
            _ if c & 1 != 0 => 3,
            _ if c & 2 == 0 || d < 0 || d & 2 == 0 || y != 6 => 4,
            _ if c & 4 != 0 => 5,
            _ => 0,
        },
        4 if bit(b) && bit(c) => holder(a, b != 0, c != 0),
        5 if (0..32).contains(&b) && (0..8).contains(&c) => transition(a, b, c),
        // SPP retry: unknown or busy defers, HFP-only gets one grace interval.
        6 if (-1..=3).contains(&a) && bit(b) && (0..=4).contains(&c) && (0..=2).contains(&d) => {
            if spp_reservation(1, d, x) < 0 {
                return 0;
            }
            if !(a == 0 || a == 3 && b != 0) {
                return if spp_reservation(2, c, x) >= 0 { 2 } else { 0 };
            }
            1
        }
        7 if (0..=63).contains(&a) => phase(a),
        40 if (0..=255).contains(&a) && bit(d) => foreground(a, b, c, d != 0),
        41 => i32::from(x < 0 || a != b || y < x || y.saturating_sub(x) >= COOLDOWN),
        42 if bit(a) && bit(b) => i32::from(a == 1 && b == 1 && (-WAIT..=WAIT).contains(&x)),
        43 => i32::from(matches!(a, 0 | 3 | 5) || (a == 4 && !matches!(b, 3 | 11))),
        44 if bit(a) && bit(b) && bit(c) && bit(d) => {
            i32::from(a == 1 && b == 1 && c == 1 && d == 1)
        }
        45 if bit(a) && bit(b) && bit(c) && bit(d) => {
            i32::from(a == 1 && b == 1 && c == 1 && d == 0)
        }
        46 if (0..128).contains(&b) => i32::from(
            x >= 0
                && b & 3 == 3
                && match a {
                    1 => b & 60 == 60 && matches!(d, 2 | 3),
                    2 => b & 12 == 12 && c == 0,
                    3 => b & 64 != 0,
                    _ => false,
                },
        ),
        // Reject a timeout only with positive evidence that the same owner replaced it.
        47 if bit(a) && bit(b) && bit(c) => i32::from(a == 1 && b == 1 && c == 0),
        48 => next_epoch(a),
        49 if bit(c) => reservation(a, b, c != 0),
        50 => spp_reservation(a, b, x),
        51 => delay(a, b, x),
        52 if (0..=3).contains(&a) => {
            if a == 3 {
                0
            } else {
                a.saturating_add(1)
            }
        }
        53 if (0..128).contains(&b) => corroborated(a, b, c, d),
        // Selection history, owner SPP, and the live holder are all bounded.
        // a = peer in the current three taps, b = overlap, c = same SPP.
        54 if bit(a) && bit(b) && bit(c) && bit(d) => {
            i32::from(c != 0 || (a != 0 && b != 0 && ((0..=SPP_WAIT).contains(&x) || d != 0)))
        }
        55 => i32::from((0..=COOLDOWN).contains(&x)),
        56 => i32::from((0..=1000).contains(&x)),
        57 => i32::from((0..=SPP_WINDOW).contains(&x)),
        58 => i32::from((0..RETRIES).contains(&a)),
        // A database row may describe a previous connection. Only a corroborated
        // owner can retire the retry. Conflicting evidence never starts an SPP.
        59 if bit(a) && bit(b) && bit(c) => match () {
            _ if b == 1 => 0,           // target SPP or verified target projection
            _ if a == 1 || c == 1 => 2, // stale/busy, bounded defer
            _ => 1,                     // no conflicting evidence
        },
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bounded_reservations() {
        assert_eq!(next_epoch(99_999_999), 1);
        assert_eq!(next_epoch(0), 1);
        assert_eq!(next_epoch(-1), -1);
        let mut s = reservation(1, 0, true);
        for n in 1..=RETRIES {
            s = reservation(2, s, true);
            assert_eq!(s & COUNT, n);
            assert_eq!(reservation(2, s, true), -1);
            assert_eq!(reservation(3, s, false), -1);
            s = reservation(3, s, true);
            assert_eq!(reservation(3, s, true), -1);
        }
        assert_eq!(reservation(2, s, true), -1);
        let end = reservation(7, s | END_FIRST | QUEUED, true);
        assert_eq!(end & (QUEUED | COUNT), 0);
        assert_eq!(end & (REARMED | OTHER_ENDED), REARMED | OTHER_ENDED);
        let original = reservation(4, end, true);
        assert_eq!(reservation(2, original, true), -1);
        assert_eq!(reservation(5, original, true), end);
        assert_eq!(reservation(2, reservation(6, end, true), true), -1);
        assert_eq!(delay(4, 0, 8049), 1);
        assert_eq!(delay(4, 0, 8051), 0);
        assert_eq!(delay(5, 0, 20), 1020);
        assert_eq!(delay(5, 0, i64::MAX), -1);
        assert_eq!(spp_reservation(1, 0, 3500), (3500 << 8) | 1);
        assert_eq!(spp_reservation(1, 1, 7000), 2);
        assert_eq!(spp_reservation(1, 2, 7001), -1);
        assert_eq!(spp_reservation(2, 3, 11000), (1000 << 8) | 4);
        assert_eq!(spp_reservation(2, 3, 11001), -1);
        assert_eq!(spp_reservation(2, 4, 1), -1);
    }
    #[test]
    fn anonymous_callbacks_need_consistent_evidence() {
        for bits in 0..128 {
            // Slot and record may still describe the state before this report.
            for (record, slot) in [(0, 0), (4, 0), (3, 3)] {
                assert_eq!(
                    corroborated(4, bits, record, slot),
                    i32::from(bits & 2 == 0)
                );
                let stored = bits & 1 != 0 && slot == 3 && record == 3;
                assert_eq!(
                    corroborated(3, bits, record, slot),
                    i32::from(bits & 6 == 6 && (bits & 64 != 0 || stored))
                );
            }
        }
        assert_eq!(decide(53, 3, 128, 3, 3, 0, 0), -1);
        assert_eq!(corroborated(5, 8, 0, 0), 0);
        assert_eq!(corroborated(5, 8 | 16 | 32, 0, 0), 1);
        assert_eq!(decide(59, 1, 0, 0, 0, 0, 0), 2);
        assert_eq!(decide(59, 1, 1, 0, 0, 0, 0), 0);
        assert_eq!(decide(59, 0, 0, 0, 0, 0, 0), 1);
    }
    #[test]
    fn retry_and_timeout_authority() {
        for action in [-1, 1, 2, 3] {
            assert_eq!(decide(6, action, 0, 0, 0, 3500, 0), 2);
            assert_eq!(decide(6, action, 0, 4, 0, 7500, 0), 0);
        }
        assert_eq!(decide(6, 3, 1, 1, 0, 4500, 0), 1);
        assert_eq!(decide(6, 4, 0, 0, 0, 3500, 0), -1);
        assert_eq!(decide(6, 0, 0, 0, 2, 8000, 0), 0);
        for facts in 0..8 {
            assert_eq!(
                decide(47, facts & 1, (facts >> 1) & 1, (facts >> 2) & 1, 0, 0, 0),
                i32::from(facts == 3)
            );
        }
    }
    #[test]
    fn expiry_and_deferred_handover() {
        assert!(alive(false, false, false, 10_000, 0));
        assert!(!alive(false, false, false, 10_001, 0));
        assert!(alive(true, false, true, 12_000, -1));
        assert!(!alive(true, true, true, 1, 130_001));
        assert!(alive(true, true, false, 130_005, 130_000));
        assert!(!alive(false, true, false, -1, 0));
    }
    #[test]
    fn end_and_reactivation_are_peer_scoped() {
        for status in [0, 1, 4] {
            for peers in 0..8 {
                assert_eq!(
                    transition(status, DUAL | FIRST, peers),
                    if peers & 4 != 0 { 3 } else { 0 }
                );
                assert_eq!(transition(status, DUAL | FIRST | ENDED, peers), 0);
                assert_eq!(transition(status, 0, peers), 0);
            }
        }
        assert_eq!(transition(3, DUAL | FIRST | ENDED, 4), 4);
        assert_eq!(transition(3, SCHEDULED, 1), 8);
        assert_eq!(transition(3, 0, 2), 5);
        assert_eq!(transition(3, DUAL | SCHEDULED, 0), 0);
        assert_eq!(holder(4, true, false), 4);
        assert_eq!(holder(2, true, true), 2);
    }
}
