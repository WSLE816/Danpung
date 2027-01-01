// SPDX-License-Identifier: GPL-3.0-or-later
//! AA turn/distance callbacks are separately re-entrant. The first callback
//! may replace the route or hand off the cluster before the second callback.
//! All state is owned by one Android manager under the existing lane monitor.

const OWNER: i32 = 1;
pub(super) const TURN: i32 = 2;
const DISTANCE: i32 = 4;
const WHOLE: i32 = 8;
pub(super) const DETACHED: i32 = 16;
pub(super) const KEEPING: i32 = 32;
pub(super) const DELIVERING: i32 = 64;
const PENDING: i32 = 128;
const BUFFERING: i32 = 256;

fn view(flags: i32) -> i32 {
    let mut active = flags & !(PENDING | BUFFERING);
    if active & (OWNER | KEEPING) == OWNER {
        if active & DETACHED == 0 {
            active |= PENDING;
        }
        if active & DELIVERING == 0 {
            active |= BUFFERING;
        }
    }
    active
}

#[inline(never)]
pub(crate) fn advance(words: &mut [i32], now: i64, cmd: i64) -> Option<i32> {
    let [state, version, lo, hi] = words else {
        return None;
    };
    let mut bits = *state;
    let mut reply = 0;
    let facts = (cmd >> 8) as i32;
    let next = |n: &mut i32| *n = n.wrapping_add(1).max(1);
    match cmd as u8 {
        1 => {
            // cancel
            next(version);
            bits = 0;
            *lo = 0;
            *hi = 0;
        }
        2 => bits |= DETACHED,
        3 => bits &= !DETACHED,
        4 => bits &= !KEEPING,
        5 => bits |= KEEPING,
        // A new key owns an independent deadline. Position replaces only
        // its own payload on a repeated key, not the turn.
        6 => {
            if facts & 1 != 0 {
                next(version);
                bits = OWNER;
                let deadline = now.checked_add(i64::from(facts >> 2))?;
                *lo = deadline as i32;
                *hi = (deadline >> 32) as i32;
                reply = 1;
            }
            if facts & 2 != 0 {
                bits = (bits & !DISTANCE) | WHOLE;
            }
        }
        7 => bits |= TURN,
        8 => bits |= DISTANCE,
        9 => {
            // reserve the pair
            if bits & (DELIVERING | KEEPING | OWNER) != OWNER
                || facts & 4 == 0
                || facts & 2 != 0 && bits & DETACHED != 0
            {
                return Some(-1);
            }
            bits |= DELIVERING;
            next(version);
            if bits & TURN != 0 && facts & 1 != 0 {
                reply |= 1;
            }
            if bits & DISTANCE != 0 && facts & 2 != 0 {
                reply |= 2;
            }
        }
        // The Android side compares the exact publication and receiver.
        // No token or road name leaves the VM.
        10 => reply = i32::from(bits & DELIVERING != 0 && now == i64::from(*version) && facts == 3),
        11 => reply = i32::from(bits & (PENDING | WHOLE) == PENDING && facts == 1),
        // A lane-strip Binder call runs after reservation but before the turn.
        12 => {
            reply = i32::from(
                bits & (PENDING | DELIVERING) == PENDING
                    && now == i64::from(*version)
                    && facts == 3,
            )
        }
        _ => return None,
    }
    *state = view(bits);
    Some(reply)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn step(row: &mut [i32; 4], command: i64, arg: i64, now: i64) -> i32 {
        advance(row, now, command | (arg << 8)).unwrap()
    }

    #[test]
    fn distance_is_bound_to_a_single_delivery_and_owner() {
        for flags in 0..4 {
            for interrupted in [true, false] {
                let mut row = [0; 4];
                assert_eq!(step(&mut row, 6, 1 | (2500 << 2), 1), 1);
                assert_eq!(row[2], 2501);
                assert_eq!(row[0], OWNER | PENDING | BUFFERING);
                step(&mut row, 7, 0, 0);
                assert_eq!(step(&mut row, 6, 2 | (2500 << 2), 100), 0);
                assert_eq!(row[2], 2501);
                step(&mut row, 8, 0, 0);
                assert_eq!(step(&mut row, 9, 7, 0), 3);
                let serial = i64::from(row[1]);
                assert_eq!(step(&mut row, 9, 7, 0), -1);
                if interrupted {
                    step(&mut row, 1, 0, 0);
                    step(&mut row, 6, 1 | (2500 << 2), 999);
                    step(&mut row, 9, 7, 0);
                }
                assert_eq!(
                    step(&mut row, 10, flags, serial),
                    i32::from(flags == 3 && !interrupted)
                );
            }
        }
    }

    #[test]
    fn a_changed_owner_or_a_new_callback_prohibits_the_old_turn() {
        let mut row = [0; 4];
        step(&mut row, 6, 1, 0);
        let ticket = i64::from(row[1]);
        for flags in 0..4 {
            assert_eq!(step(&mut row, 12, flags, ticket), i32::from(flags == 3));
        }
        step(&mut row, 6, 1, 1);
        assert_eq!(step(&mut row, 12, 3, ticket), 0);
        let changed = i64::from(row[1]);
        assert_eq!(step(&mut row, 12, 3, changed), 1);
        step(&mut row, 2, 0, 0);
        assert_eq!(step(&mut row, 12, 3, changed), 0);
    }

    #[test]
    fn detached_and_kept_steps_have_no_delivery_rights() {
        let mut row = [0; 4];
        step(&mut row, 6, 1 | (1500 << 2), 1);
        assert_eq!(step(&mut row, 11, 1, 0), 1);
        step(&mut row, 2, 0, 0);
        assert_eq!(row[0], OWNER | DETACHED | BUFFERING);
        step(&mut row, 3, 0, 0);
        step(&mut row, 5, 0, 0);
        assert_eq!(row[0], OWNER | KEEPING);
        step(&mut row, 4, 0, 0);
        assert_eq!(row[0], OWNER | PENDING | BUFFERING);
    }
}
