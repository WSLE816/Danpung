// SPDX-License-Identifier: GPL-3.0-or-later
//! PhoneProjection switch decisions. The adapter owns Handler, Message,
//! binder and peer identities. Native input is equality/availability only.
const DEFER: i32 = 0x5000_0000;
const SERIAL: i32 = 0x0fff_ffff;
const MAX_PENDING: i32 = 8;
const ADDRESS: i32 = 0x1ffff;
const SEPARATORS: i32 = (1 << 2) | (1 << 5) | (1 << 8) | (1 << 11) | (1 << 14);

// Address-present on both sides, equality, then the same two bits for
// serials. A conflicting identifier vetoes an otherwise valid match.
fn identity(flags: i32) -> bool {
    let address = flags & 3;
    let serial = (flags >> 2) & 3;
    address != 1 && serial != 1 && (address == 3 || serial == 3)
}

fn message(flags: i32, ticket: i32, current: i32) -> bool {
    // Cancelled, same service, same selection, owns current ticket,
    // same Java payload object and original arg1.
    flags & 55 == 54 && (ticket == 0 || flags & 8 != 0 && ticket == current)
}

// A plain message may be copied or recycled by the OEM Handler. Stamp
// every deferred copy, and accept a stamp only against one live record.
// A removed/evicted record is never equivalent to unmarked stock traffic.
fn issued(id: i32, last: i32) -> bool {
    id & !SERIAL == DEFER && id & SERIAL != 0 && id <= last
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        510 if (0..16).contains(&a) => i32::from(identity(a)),
        511 => i32::from(a == 17 && b == SEPARATORS && c == ADDRESS & !SEPARATORS),
        // The GPM reconnect key accepts compact digits or six colon
        // pairs. PP diagnostics additionally allow '-' but require pairs.
        // All inputs are character classes and placeholder comparisons.
        797 => {
            let paired = a == 17 && b | c == SEPARATORS && b & c == 0 && d == ADDRESS & !SEPARATORS;
            i32::from(match y {
                1 => x == 0 && c == 0 && (paired || a == 12 && b == 0 && d == 0xfff),
                2 => paired,
                _ => false,
            })
        }
        512 => DEFER | ((a & SERIAL).wrapping_add(1) & SERIAL).max(1),
        513 => i32::from(issued(a, b)),
        514 if (0..64).contains(&a) => i32::from(message(a, b, c)),
        515 if a >= 0 => a.saturating_add(1).saturating_sub(MAX_PENDING).max(0),
        516 => {
            if a == 0 {
                1
            } else {
                0
            }
        }
        517 => i32::from(a & 1 != 0 || a & 2 != 0 && b == 1 && c == 0),
        518 => match (a, b) {
            (1, _) => 0,
            (2, _) => 1,
            (3, 1) => 2,
            (3, 2) => 3,
            (4, _) => 4,
            _ => -1,
        },
        519 => i32::from(x == y && (a == 0 || b == 1 && a == c)),
        // Branches describe the next OEM observation, not permission to
        // end a session. 1 other live, 2 holder table, 3 wired CP.
        520 => match (a, b, c, d, x, y) {
            (13, 1 | 2, _, _, _, _) => 1,
            (8, 1 | 2, 0, _, 1, _) => 2,
            (9, 2, 1, 0, 1, 2 | 3) => 3,
            _ => 0,
        },
        521 => match (a, b, c) {
            (2, 0, _) => 18,
            (1, 0, 1) => 20,
            (1, 0, _) => -13,
            (1, _, _) if d == 0 => -24,
            _ => 8,
        },
        522 => i32::from(a == 1 && b == 1),
        523 => match (a, b, c, d) {
            (13, 1 | 2, 3, _) => 1,
            (0 | 17, 1 | 2, 3, 1) | (0 | 17, 2, 3, 0) => 3,
            (0 | 17, 1 | 2, 3, _) => 2,
            _ => 0,
        },
        // Reason after cancelling the OEM retry timer.
        524 => match (a, b) {
            (1, 0) => 19,
            (2, 0) => 21,
            (1, 1) => 22,
            (2, 1) => 23,
            _ => -1,
        },
        // Tap evidence: matching holder, self/dual active, exact mask,
        // pending request, and foreground ownership must all agree.
        525 => i32::from(a == 0 && b == 2 && c == 1 && d == 1),
        // Never query another phone for an SPP retry. Unknown
        // observations request deferral, a definite mismatch cancels.
        526 => {
            if a & 7 != 7 {
                0
            } else if b < 0 || c < 0 {
                2
            } else if c == 2 {
                0
            } else if a & 8 != 0 && b & d != 0 {
                3
            } else if a & 8 != 0 || b & 3 != 0 {
                2
            } else {
                1
            }
        }
        527 => i32::from(a >= 0 && (a < 2 || b == 1 || matches!(c, 2 | 3))),
        // A self-tap can drop *its* timeout and then reveal the active projection.
        // Across each OEM call require this owner/core, same generation, power,
        // same queue object, live holder, peer identity and selected profile.
        528 => i32::from(a == 127 && b >= 0 && b == c && d == 3 && x == y),
        // Timeout ownership on the timer side is independent of holder liveness.
        529 => i32::from(a == 1 && b == 1 && (c < 0 || c == d) && x == y),
        _ => -1,
    }
}

// The bridge serialises this window with Message ownership. A reset
// expires the burst counter, never the identity of an outstanding copy.
#[inline(never)]
pub(super) fn defer(active:i32, held:i32, row:&mut [i32]) -> Option<i64> {
    let [count,last,evict] = row else { return None };
    if !(0..=1).contains(&active) || !(0..=MAX_PENDING).contains(&held)
        || !(0..=3).contains(count) || (*last != 0 && !issued(*last,*last)) {
        return None;
    }
    *evict=0;
    *count=if active==0 {0} else {super::switch::decide(52,*count,0,0,0,0,0)};
    if *count==0 { return Some(0); }
    *last=decide(512,*last,0,0,0,0,0);
    *evict=decide(515,held,0,0,0,0,0);
    Some(i64::from(super::switch::decide(51,6,0,0,0,0,0)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_delay_and_one_id_per_accepted_defer() {
        let mut row = [0;3];
        for stored in 0..=MAX_PENDING {
            let last=row[1];
            for step in 1..=3 {
                assert_eq!(defer(1,stored,&mut row),Some(250));
                assert_eq!(row[0],step);
                assert_eq!(row[2],i32::from(stored==MAX_PENDING));
                assert!(issued(row[1],row[1]));
                assert!(row[1]>last);
            }
            let live=row[1];
            assert_eq!(defer(1,stored,&mut row),Some(0));
            assert_eq!(row,[0,live,0]);
        }
        assert_eq!(defer(1,1,&mut row),Some(250));
        let last=row[1];
        assert_eq!(defer(0,1,&mut row),Some(0));
        assert_eq!(row,[0,last,0]);
        assert_eq!(defer(1,9,&mut row),None);
        assert_eq!(defer(1,1,&mut [0,25,0]),None);
        assert_eq!(defer(1,1,&mut [0;2]),None);
    }
    #[test]
    fn stale_tap_cannot_present_a_projection_or_clear_its_replacement_timer() {
        for flags in 0..256 {
            assert_eq!(decide(528, flags, 0, 0, 3, 10, 10), i32::from(flags == 127));
            assert_eq!(decide(528, flags, 0, 1, 3, 10, 10), 0);
            assert_eq!(decide(528, flags, 0, 0, 3, 10, 11), 0);
            assert_eq!(decide(528, flags, 0, 0, 4, 10, 10), 0);
        }
        assert_eq!(decide(529, 1, 1, 0, 0, 8, 8), 1);
        assert_eq!(decide(529, 1, 1, 0, 0, 8, 9), 0);
        assert_eq!(decide(529, 1, 1, 0, 1, 8, 8), 0);
    }
    #[test]
    fn diagnostic_addresses_and_reconnect_placeholders_have_different_rules() {
        let hex = ADDRESS & !SEPARATORS;
        for role in [1, 2] {
            assert_eq!(decide(797, 17, SEPARATORS, 0, hex, 0, role), 1);
            assert_eq!(
                decide(797, 17, 0, SEPARATORS, hex, 0, role),
                i32::from(role == 2)
            );
            assert_eq!(decide(797, 12, 0, 0, 0xfff, 0, role), i32::from(role == 1));
            for placeholder in [1, 2, 4] {
                assert_eq!(
                    decide(797, 17, SEPARATORS, 0, hex, placeholder, role),
                    i32::from(role == 2)
                );
                assert_eq!(decide(797, 12, 0, 0, 0xfff, placeholder, role), 0);
            }
            for i in 0..17 {
                assert_eq!(decide(797, 17, SEPARATORS, 0, hex ^ (1 << i), 0, role), 0);
            }
        }
    }
    #[test]
    fn conflicts_veto_equality() {
        for f in 0..16 {
            let a = f & 1 != 0;
            let s = f & 4 != 0;
            let valid = (a || s) && (!a || f & 2 != 0) && (!s || f & 8 != 0);
            assert_eq!(identity(f), valid);
        }
        assert_eq!(
            decide(511, 17, SEPARATORS, ADDRESS ^ SEPARATORS, 0, 0, 0),
            1
        );
        assert_eq!(decide(511, 17, SEPARATORS, ADDRESS, 0, 0, 0), 0);
    }
    #[test]
    fn copied_stamps_require_live_ticket() {
        let id = decide(512, 0, 0, 0, 0, 0, 0);
        assert!(issued(id, id));
        assert!(!issued(0, id));
        assert!(!issued(id + 1, id));
        assert!(issued(id, decide(512, id, 0, 0, 0, 0, 0)));
        assert_eq!(decide(512, DEFER | SERIAL, 0, 0, 0, 0, 0), id);
        assert!(message(62, 1, 1));
        for lost in [2, 4, 8, 16, 32] {
            assert!(!message(62 - lost, 1, 1));
        }
        assert!(!message(63, 1, 1));
        assert!(!message(62, 1, 2));
        assert!(message(54, 0, 2));
        assert_eq!(decide(515, 8, 0, 0, 0, 0, 0), 1);
    }
    #[test]
    fn unavailable_holder_never_retries() {
        assert_eq!(decide(526, 7, -1, 1, 2, 0, 0), 2);
        assert_eq!(decide(526, 7, 0, -1, 2, 0, 0), 2);
        assert_eq!(decide(526, 7, 0, 1, 2, 0, 0), 1);
        assert_eq!(decide(526, 15, 2, 1, 2, 0, 0), 3);
        assert_eq!(decide(526, 7, 3, 1, 2, 0, 0), 2);
        assert_eq!(decide(526, 15, 3, 2, 2, 0, 0), 0);
    }
}
