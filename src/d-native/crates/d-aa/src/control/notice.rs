// SPDX-License-Identifier: GPL-3.0-or-later
//! The notice waiter and the controller share one small record under the
//! receiver monitor. There is at most one outstanding DCore wait. A close
//! retires it synchronously, even if LISTEN restarts before it returns.
const FOLLOWING: i32 = 1;
const READY: i32 = 2;
const LINKED: i32 = 4;
const RETIRED: i32 = 8;
const WAITING: i32 = 16;
const ENDED: i32 = 32;

const IDLE: i32 = 1;
const CLOSE: i32 = 2;
const POLL: i32 = 3;

pub(crate) fn step(row: &mut [i32], action: i64, at: i64) -> Option<i32> {
    let [state, lo, hi] = row else { return None };
    let old = *state;
    match action {
        0 => {
            // waiter
            if old & LINKED != 0 && old & (RETIRED | ENDED) != 0 {
                *state &= !(LINKED | RETIRED | WAITING);
                return Some(CLOSE);
            }
            if old & ENDED != 0 {
                return Some(0);
            }
            if old & (READY | WAITING | FOLLOWING) != FOLLOWING {
                return Some(IDLE);
            }
            *state |= LINKED | WAITING;
            return Some(POLL);
        }
        1 if old & ENDED == 0 => *state |= FOLLOWING,
        1 => {}
        2 | 3 => {
            *state &= !(FOLLOWING | READY);
            if old & LINKED != 0 {
                *state |= RETIRED;
            }
            if action == 3 {
                *state |= ENDED;
            }
        }
        4 => {
            // coalesce all changes until consumed
            *state &= !READY;
            return Some(i32::from(old & READY != 0));
        }
        // DCore result -2..1 is biased by 7. Never apply it across a
        // retirement, including errors and a terminal unsupported reply.
        5..=8 if old & WAITING != 0 => {
            *state &= !WAITING;
            if old & (RETIRED | ENDED | FOLLOWING) == FOLLOWING {
                match action {
                    5 => *state = ENDED,
                    6 => *state = LINKED | RETIRED,
                    8 => {
                        *lo = at as i32;
                        *hi = (at >> 32) as i32;
                        *state |= READY;
                    }
                    _ => {}
                }
            }
        }
        _ => return None,
    }
    Some(i32::from(old != *state))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn no_old_notice_or_disconnect_after_reopen() {
        for value in 5..=8 {
            let mut r = [0; 3];
            assert_eq!(step(&mut r, 0, 0), Some(IDLE));
            step(&mut r, 1, 0);
            assert_eq!(step(&mut r, 0, 0), Some(POLL));
            for _ in 0..3 {
                step(&mut r, 2, 0);
                step(&mut r, 1, 0);
            }
            step(&mut r, value, 1000);
            assert_eq!(step(&mut r, 4, 0), Some(0));
            assert_eq!(step(&mut r, 0, 0), Some(CLOSE));
            assert_eq!(step(&mut r, 0, 0), Some(POLL));
            step(&mut r, 8, (1 << 34) + 33);
            assert_eq!(step(&mut r, 0, 0), Some(IDLE));
            assert_eq!(step(&mut r, 4, 0), Some(1));
            assert_eq!(r, [FOLLOWING | LINKED, 33, 4]);
            assert_eq!(step(&mut r, 4, 0), Some(0));
            assert_eq!(step(&mut r, 0, 0), Some(POLL));
            step(&mut r, 3, 0);
            step(&mut r, value, 999);
            assert_eq!(step(&mut r, 0, 0), Some(CLOSE));
            assert_eq!(step(&mut r, 0, 0), Some(0));
        }
    }
}
