// SPDX-License-Identifier: GPL-3.0-or-later
//! OEM selects a mutable "current call" before applying a delta. Neither
//! the number, the caller name nor the UUID leaves DiPO.
const ID: i32 = 1;
const NAME: i32 = 2;
const STATUS: i32 = 4;
const DIR: i32 = 8;
const UUID: i32 = 16;
const DROP: i32 = 32;
const EVICT: i32 = 64;
const ACCEPT: i32 = 128;
const LIVE_MAX: i32 = 16;
const PENDING_MAX: i64 = 32;

// Fact bits: explicit UUID nonempty, explicit match, previous UUID still cached.
// With no UUID a sole live call may still be the *wrong* call after a hangup.
pub(super) fn plan(mask: i32, status: i32, facts: i32, live: i32, depth: i64) -> i32 {
    if !(1..32).contains(&mask)
        || !(0..8).contains(&facts)
        || !(0..=LIVE_MAX).contains(&live)
        || !(0..PENDING_MAX).contains(&depth)
    {
        return 0;
    }
    let named = mask & UUID != 0;
    let identified = if named {
        facts & 1 != 0
    } else {
        live == 1 && facts & 4 != 0
    };
    if !identified {
        return 0;
    }
    let end = mask & STATUS != 0 && matches!(status, 0 | 6);
    let mut action = ACCEPT | (mask & (UUID | ID | NAME | STATUS));
    if end {
        // s(0/6) selects the next held call. A following direction would be written to that call.
        action |= DROP;
    } else {
        action |= mask & DIR;
        if named && facts & 2 == 0 && live == LIVE_MAX {
            action |= EVICT;
        }
    }
    action
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn unidentified_delta_needs_an_unambiguous_unchanged_target() {
        for mask in 0..64 {
            for live in 0..=17 {
                for flags in 0..8 {
                    let p = plan(mask, 6, flags, live, 0);
                    let valid = (1..32).contains(&mask)
                        && live <= 16
                        && (if mask & UUID == 0 {
                            live == 1 && flags & 4 != 0
                        } else {
                            flags & 1 != 0
                        });
                    assert_eq!(p != 0, valid);
                    if valid {
                        assert_eq!(p & (NAME | ID | STATUS), mask & (NAME | ID | STATUS));
                        if mask & STATUS != 0 {
                            assert_eq!(p & (DROP | DIR | EVICT), DROP);
                        }
                    }
                }
            }
        }
        assert_eq!(plan(31, 4, 1, 16, 31), ACCEPT | EVICT | 31);
        assert_eq!(plan(31, 4, 3, 16, 31), ACCEPT | 31);
        assert_eq!(plan(31, 4, 3, 16, 32), 0);
        assert_eq!(plan(31, 0, 3, 16, 31), ACCEPT | DROP | 23);
    }
}
