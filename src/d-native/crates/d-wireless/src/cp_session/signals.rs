// SPDX-License-Identifier: GPL-3.0-or-later
//! Decisions at the boundary between Bridge, the session owner and
//! Bluetooth. No address, user name or service object leaves DiPO.
use super::{CLOSING, EXPLICIT, FINAL, STARTED, WIRED};

const USB: i32 = 1;
const SESSION: i32 = 2;
const CLIENT: i32 = 4;
const RADIO: i32 = 8;
const SAME: i32 = 16;
const UNNAMED: i32 = 32;

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, _d: i32, x: i64, y: i64) -> i32 {
    match op {
        // Never suppress stock USB teardown for a physical USB connection.
        820 if (0..16).contains(&a) && (0..128).contains(&b) => i32::from(
            a & USB == 0
                && (a & (SESSION | CLIENT | RADIO) != 0
                    || b & (CLOSING | WIRED) == 0 && (b & (STARTED | EXPLICIT) != 0 || c == 1)),
        ),
        // SPP loss may invalidate an in-flight attach. Re-read the bridge
        // after notifying the session owner; the transport can have changed.
        821 if (0..64).contains(&a) => match b {
            0 => i32::from(a & SAME != 0 || a & (UNNAMED | SESSION) == UNNAMED),
            1 => i32::from(a & 15 == 0 && a & (SAME | UNNAMED) != 0),
            2 => i32::from(a & (USB | CLIENT | RADIO) == 0),
            _ => 0,
        },
        // BONDING -> BONDED is the only user action that arms a takeover.
        822 => match (a, b) {
            (10, _) => 1,
            (12, 11) => 2,
            _ => 0,
        },
        823 if (0..=7).contains(&a) => {
            let arm = a & 1 != 0 && b >= 0;
            let retry = arm && a & 6 == 6 && crate::owner_steps::decide(136, 2, 0, 0, 0, x, y) == 1;
            i32::from(arm) | (a & 2) | (i32::from(retry) << 2)
        }
        // AA may have started or USB may have taken ownership during an IPC.
        824 if (0..128).contains(&a) && (0..16).contains(&b) => {
            if a & (CLOSING | WIRED | FINAL | STARTED) != STARTED || b & 7 != 0 || x != y || c != 1
            {
                0
            } else if b & 8 != 0 {
                2
            } else {
                i32::from(a & EXPLICIT == 0)
            }
        }
        // The Bluetooth adapter is de-referenced on either side of the
        // query. A positive result from a superseded adapter cannot dispatch.
        825 => i32::from(a == 27 && b >= 0 && b == c),
        826 => match a {
            0 => 100,
            1 => 3000,
            _ => -1,
        },
        827 => {
            if (0..=5).contains(&a) {
                a
            } else {
                -1
            }
        }
        // Decide rebind, pending address selection, approval and cancellation
        // from the same creation snapshot. Publication still needs the PP gate.
        828 if (0..128).contains(&a) => {
            if a & 1 != 0 {
                return 1;
            }
            if a & 2 == 0 {
                return 0;
            }
            2 | (if a & 12 == 8 { 4 } else { 0 }) | (a & 16) | (if a & 96 != 0 { 8 } else { 0 })
        }
        829 if (0..16).contains(&a) => match () {
            _ if a & 1 == 0 => 6,
            _ if b < 0 => 3,
            _ if a & 2 == 0 => 4,
            _ if a & 4 == 0 => 5,
            _ => 0,
        },
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn usb_has_priority_and_an_unrelated_spp_down_never_detaches() {
        for flags in 0..16 {
            assert_eq!(
                decide(820, flags, STARTED, 0, 0, 0, 0) == 1,
                flags & USB == 0
            );
            for addr in [0, SAME, UNNAMED] {
                assert_eq!(
                    decide(821, flags | addr, 1, 0, 0, 0, 0) == 1,
                    flags == 0 && addr != 0
                );
                assert_eq!(
                    decide(821, flags | addr, 0, 0, 0, 0, 0) == 1,
                    addr == SAME || addr == UNNAMED && flags & SESSION == 0
                );
            }
        }
        assert_eq!(decide(820, 0, WIRED, 1, 0, 0, 0), 0);
        assert_eq!(decide(820, 0, CLOSING, 1, 0, 0, 0), 0);
    }
    #[test]
    fn a_real_pair_and_an_unchanged_owner_are_required() {
        assert_eq!(decide(822, 12, 11, 0, 0, 0, 0), 2);
        assert_eq!(decide(822, 12, 12, 0, 0, 0, 0), 0);
        for age in [-1, 0, 10_000_000_000, 10_000_000_001] {
            assert_eq!(
                decide(823, 7, 1, 0, 0, age, 0) & 4 != 0,
                (0..=10_000_000_000).contains(&age)
            );
        }
        assert_eq!(decide(823, 7, -1, 0, 0, 0, 0), 2);
        assert_eq!(decide(824, STARTED, 8, 1, 0, 3, 4), 0);
        assert_eq!(decide(824, STARTED, 8, 1, 0, 3, 3), 2);
        assert_eq!(decide(824, STARTED, 0, 1, 0, 3, 3), 1);
        for facts in 0..32 {
            assert_eq!(decide(825, facts, 2, 2, 0, 0, 0) == 1, facts == 27);
        }
        assert_eq!(decide(825, 27, 2, 3, 0, 0, 0), 0);
        assert_eq!(decide(828, 126, 0, 0, 0, 0, 0), 26);
        assert_eq!(decide(828, 10, 0, 0, 0, 0, 0), 6);
    }
}
