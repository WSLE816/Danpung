// SPDX-License-Identifier: GPL-3.0-or-later
//! Pending phone selection. Android samples Binder objects and compares local
//! identities. No address, serial, user number or platform handle enters Rust.
use crate::switch;

// Ending the other session may blank the requested-connection slot. For a
// single ordinary retry it must still identify the selected phone.
fn expiry(flags: i32, now: i64, asked: i64) -> i32 {
    if flags & 1 == 0 {
        return 6;
    }
    if flags & 14 == 6 && switch::decide(55, 0, 0, 0, 0, now.saturating_sub(asked), 0) != 1 {
        return 13;
    }
    if flags & 26 == 26 {
        return 7;
    }
    0
}
fn identity(flags: i32, mode: i32, status: i32) -> i32 {
    if !(0..=3).contains(&mode) || !(0..=31).contains(&flags) {
        return 7;
    }
    let required = if mode == 0 { 15 } else { 13 };
    if flags & required != required {
        return 7;
    }
    if mode & 1 == 0 && matches!(status, 2 | 3) {
        if flags & 16 != 0 {
            8
        } else {
            7
        }
    } else {
        0
    }
}

// 1 wired CP, 2 CP before AA, 3 AA before CP, 4 ordinary switch to CP.
// A result is a request for the specified Android observations, never a stop.
fn order(wired: i32, end_first: i32, target: i32, other: i32) -> i32 {
    match (wired, end_first, target, other) {
        (1, _, 2, 1) => 1,
        (0, 1, 2, 1) => 2,
        (0, 1, 1, 2) => 3,
        (0, 0, 1, 2) => 4,
        _ => 0,
    }
}
// A stock idle pass arms SPP for an AA target. Only actual delegation
// consumes a queued request. The ticket belongs to exactly one peer.
fn dispatched(flags: i32, state: i32) -> i32 {
    let idle = flags & 1 != 0;
    if flags & 2 == 0 || !idle && flags & 28 != 28 {
        return 0;
    }
    let trace = flags & 128 != 0 || state & switch::END_FIRST != 0;
    let consume = idle || trace || state & (switch::QUEUED | switch::ORIGINAL) != 0;
    i32::from(consume) | (i32::from(trace) << 1)
        | (i32::from(idle && flags & 96 == 96) << 2) | (i32::from(!idle) << 3)
}

#[inline(never)]
pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    use switch::{QUEUED, ORIGINAL, CONFIRMED, HAD_SCHEDULE, SPP, END_FIRST, OTHER_ENDED, HELD};
    match op {
        // Handler callbacks. Android owns object identity, Message recycling
        // and timestamps, while selection, SPP and timer priority live here.
        896 => match a {
            0 => match (b, c) {
                (0, 0x4c53_5704) => 1, // deferred copy
                (0, 0x4c53_5705) => 2, // SPP retry
                (0, _) => 3,           // OEM request
                (1..=3, _) => 4,       // stop or cancel
                (4, _) => 5,           // connection timeout
                _ => 0,
            },
            1 => i32::from(c == 3 && b & ORIGINAL != 0),
            2 if b & QUEUED != 0 && c == 1 && x == y => {
                if b & (END_FIRST | OTHER_ENDED | HELD) == END_FIRST { 2 } else { 1 }
            }
            2 => 0,
            3 => i32::from(b & OTHER_ENDED == 0 && c == 1 && x >= 0),
            // Enqueue of an original stock message. No peer string is copied.
            4 => match (b, c) {
                (_, 1) => 2, // other peer replaces both retry and selection
                (1, 3) => 5, // cancel stale SPP, keep original delay
                (_, 3) => 4,
                (1, _) => 1, // cancel stale SPP only
                _ => 0,
            },
            _ => -1,
        },
        845 => dispatched(a,b),
        // The caller retains both peer objects. A timeout revokes only the
        // selected peer. A deletion may revoke its predecessor too.
        846 => i32::from(a & 1 != 0 || a & 6 == 6),
        // Busy / active-AA resume. Preserve the already running service.
        847 => i32::from(a == 3 && b & (CONFIRMED | HAD_SCHEDULE) == (CONFIRMED | HAD_SCHEDULE) && x > 0),
        848 => i32::from(a == 0 && b == 2 && c == 6 && d == 3 && x > 0 && x == y),
        849 => i32::from(a & (QUEUED | ORIGINAL | CONFIRMED | SPP) == CONFIRMED && b == 1 && x >= 0),
        // A holder ending before the stock callback is held once.
        850 => i32::from(a & (END_FIRST | OTHER_ENDED | HELD) == END_FIRST && b >= 0 && b & (if c == 2 {2} else {1}) == 0),
        // The last Android stop check. Order is significant: owner ready,
        // record, active slot if any, protocol mask, then the active profile.
        851 => match a {
            0 if b != 1 => 0,
            0 if (c,d) == (2,1) => 2,
            0 if (c,d) == (1,0) || (c,d) == (1,1) => 1,
            1 if matches!(b,2|3) => if matches!(c,2|3) {2} else {1},
            2 => i32::from((b != 2 || c == 1) && d >= 0 && d & 2 != 0),
            3 => i32::from(b == 3 && x == y),
            _ => 0,
        },
        852 => switch::decide(51, if a == 3 {4} else {0},0,0,0,x.saturating_sub(y),0),
        853 => i32::from(a != 4 || b >= 2 && c == 1),
        854 => i32::from(a == 3 && b & (CONFIRMED | HAD_SCHEDULE) == (CONFIRMED | HAD_SCHEDULE)),
        // The owner, tap, user and both fields of this exact reservation
        // must still agree after writing diagnostics or reading the profile.
        855 => i32::from(a == 31),
        856 => i32::from(a & 3 != 0 && a & 28 != 0),
        640 => expiry(a, x, y),
        641 => identity(a, b, c),
        642 => order(a, b, c, d),
        643 => match (a, b) {
            (mask, _) if mask < 0 => 3,
            (mask, _) if mask & 1 == 0 => -2, // already gone
            (1, 1) => 0,
            _ => 13,
        },
        644 => match () {
            _ if a != 0 => a,     // live holder read failed
            _ if b & 1 == 0 => 8, // no longer that holder
            _ if c == 3 && (d != 2 || x != 6) => 13,
            _ if c == 4 && b & 2 == 0 => 9, // target not ready
            _ => 0,
        },
        645 => match () {
            _ if a != 0 => a,
            _ if b & 1 == 0 => 6,
            _ if b & 2 == 0 => 7,
            _ if b & 4 == 0 => 8,
            _ => 0,
        },
        _ => -1,
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_original_messages_can_replace_the_selection() {
        use crate::switch::{END_FIRST, QUEUED, HELD, OTHER_ENDED};
        for what in -1..=5 {
            for (marker, direct) in [(0,3),(0x4c53_5704,1),(0x4c53_5705,2)] {
                let role = match what { 0 => direct, 1..=3 => 4, 4 => 5, _ => 0 };
                assert_eq!(decide(896, 0, what, marker, 0, 0, 0), role);
            }
        }
        for flags in [0, QUEUED, QUEUED | END_FIRST, QUEUED | END_FIRST | HELD, QUEUED | OTHER_ENDED] {
            let accept = |same, seq| decide(896,2,flags,same,0,seq,87);
            assert_eq!(accept(0,87),0);
            assert_eq!(accept(1,86),0);
            assert_eq!(accept(1,87),if flags == 0 { 0 } else if flags == (QUEUED | END_FIRST) { 2 } else { 1 });
        }
        assert_eq!(decide(896,4,1,1,0,0,0), 2);
        assert_eq!(decide(896,4,1,3,0,0,0), 5);
        assert_eq!(decide(896,4,0,3,0,0,0), 4);
    }
    #[test]
    fn deadline_and_replacement_are_independent_checks() {
        assert_eq!(expiry(7, 9_000, 1_000), 0);
        assert_eq!(expiry(7, 9_001, 1_000), 13);
        assert_eq!(expiry(7, 999, 1_000), 13);
        assert_eq!(expiry(27, 1_000, 0), 7);
        assert_eq!(expiry(0, 1_000, 0), 6);
        for proof in 0..32 {
            for role in 0..4 {
                let ok = proof & 13 == 13 && (role != 0 || proof & 2 != 0);
                assert_eq!(identity(proof, role, 0) == 0, ok);
                assert_eq!(identity(proof, role, 3) == 0, ok && role & 1 != 0);
            }
        }
        assert_eq!(identity(31, 0, 2), 8);
        assert_eq!(identity(15, 0, 2), 7);
    }
    #[test]
    fn reactivation_and_dispatch_keep_the_original_binding() {
        for flags in 0..256 {
            for state in [0,32,64,16384] {
                let idle = flags & 1 != 0;
                let ok = flags & 2 != 0 && (idle || flags & 28 == 28);
                let result = dispatched(flags,state);
                let trace = flags & 128 != 0 || state == 16384;
                assert_eq!(result & 1 != 0, ok && (idle || trace || state != 0));
                assert_eq!(result & 2 != 0, ok && trace);
                assert_eq!(result & 4 != 0, ok && idle && flags & 96 == 96);
                assert_eq!(result & 8 != 0, ok && !idle);
            }
        }
        for facts in 0..64 {
            assert_eq!(decide(855,facts,0,0,0,0,0),i32::from(facts==31));
            let spp = facts & 1 != 0 || facts & 2 != 0;
            let scope = facts & 4 != 0 || facts & 24 != 0;
            assert_eq!(decide(856,facts,0,0,0,0,0),i32::from(spp && scope));
        }
        for mask in -1..=15 {
            let live = mask >= 0 && mask & 2 != 0;
            assert_eq!(decide(851,2,2,1,mask,0,0),i32::from(live));
            assert_eq!(decide(851,2,2,0,mask,0,0),0);
        }
        assert_eq!(decide(851,3,3,0,0,10,10),1);
        assert_eq!(decide(851,3,3,0,0,10,11),0);
        assert_eq!(decide(849,128,1,0,0,0,0),1);
        assert_eq!(decide(849,160,1,0,0,0,0),0);
        assert_eq!(decide(853,4,1,1,0,0,0),0);
        assert_eq!(decide(850,16384,1,2,0,0,0),1);
        assert_eq!(decide(850,16384,2,2,0,0,0),0);
    }
    #[test]
    fn same_channel_cannot_end_another_phone() {
        for p in [1, 2] {
            for wired in 0..=1 {
                for first in 0..=1 {
                    assert_eq!(order(wired, first, p, p), 0);
                }
            }
        }
        assert_eq!(order(1, 1, 2, 1), 1);
        assert_eq!(order(0, 1, 2, 1), 2);
        assert_eq!(order(0, 1, 1, 2), 3);
        assert_eq!(order(0, 0, 1, 2), 4);
        assert_eq!(decide(645, 0, 5, 0, 0, 0, 0), 7);
        assert_eq!(decide(644, 0, 1, 3, 2, 5, 0), 13);
        assert_eq!(decide(644, 0, 1, 4, 2, 6, 0), 9);
    }
}
