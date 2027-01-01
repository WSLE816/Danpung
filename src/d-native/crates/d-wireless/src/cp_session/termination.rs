// SPDX-License-Identifier: GPL-3.0-or-later
//! Accumulate unlabelled final notices until a controller, status read or
//! user stop identifies the displaced session. One Android receipt object
//! owns one retry queue. A newer start retires that queue even on the same
//! generation. Do not equate an unlabelled status with a confirmed end.
use super::{evidence, finalized, recheck, CLOSING, FINAL, WIRED};

const RETIRED: i32 = 1;
const PENDING: i32 = 2;
const UNATTRIBUTED: i32 = 4;
const IDENTIFIED: i32 = 8;
const ARMED: i32 = 16;

const STOP: i32 = 32;
const STOPPING: i32 = 64;
const CONTROLLER: i32 = 128;
const TIMER: i32 = 256;

pub(crate) fn step(
    event: i32,
    state: i32,
    facts: i32,
    words: &mut [i32],
    status: i64,
    now: i64,
) -> Option<i64> {
    let [flags, tries, lo, hi] = words else {
        return None;
    };
    if !(0..128).contains(&state)
        || !(0..1024).contains(&facts)
        || !(0..32).contains(flags)
        || !(0..=3).contains(tries)
        || !(-1..=5).contains(&status)
    {
        return None;
    }
    let status = status as i32;
    let explicit = state & FINAL == 0 && facts & STOP != 0;
    let attributed =
        state & FINAL == 0 && (explicit || facts & STOPPING != 0 || *flags & IDENTIFIED != 0);
    let att = i32::from(attributed)
        | (i32::from(*flags & UNATTRIBUTED != 0) << 1)
        | (i32::from(facts & CONTROLLER != 0) << 2);
    let answer = match event {
        0 | 1 => {
            if event == 0 {
                *flags &= RETIRED;
            } else {
                *flags &= !ARMED;
            }
            *tries = 0;
            0
        }
        2 => {
            *flags |= RETIRED;
            *lo = now as i32;
            *hi = (now >> 32) as i32;
            0
        }
        3 => {
            let age = if *flags & RETIRED == 0 {
                -1
            } else {
                now.saturating_sub((i64::from(*hi) << 32) | i64::from(*lo as u32))
            };
            let slot =
                (facts & 27) | (i32::from(explicit) << 2) | (i32::from(*flags & ARMED != 0) << 5);
            let plan = finalized(state, status, att, slot, age);
            if matches!(plan, 2 | 4) {
                *flags |= PENDING | ARMED;
                if plan == 2 {
                    *tries = 0;
                }
            }
            plan
        }
        4 if state & (WIRED | FINAL | CLOSING) == 0 => {
            let plan = recheck(
                status,
                att,
                facts & TIMER != 0,
                *flags & ARMED != 0,
                i64::from(*tries),
            );
            match plan {
                1 => 1,
                2 => {
                    *flags &= !ARMED;
                    *tries = 0;
                    0
                }
                0 => 0,
                _ => {
                    *flags |= ARMED;
                    *tries = plan & 3;
                    plan >> 8
                }
            }
        }
        5 if state & CLOSING == 0 => {
            if status == 4 {
                *flags &= !UNATTRIBUTED;
            } else if matches!(status, 0 | 5)
                && state & (FINAL | WIRED) == 0
                && !attributed
                && *flags & (RETIRED | PENDING | ARMED) != 0
            {
                *flags |= UNATTRIBUTED;
            }
            0
        }
        6 => {
            let links = (facts & 3) | (i32::from(*flags & (PENDING | ARMED) != 0) << 2);
            let action = evidence(state, links);
            if action > 0 {
                *flags = (*flags & !UNATTRIBUTED) | IDENTIFIED;
            }
            action
        }
        _ => return None,
    };
    Some(i64::from(answer))
}

#[cfg(test)]
mod tests {
    use super::super::{CREATED, STARTED};
    use super::*;
    const ACTIVE: i32 = CREATED | STARTED;
    #[test]
    fn retirement_is_preserved_across_restarting_video_but_old_retries_are_not() {
        let mut owner = [0; 4];
        let now = 19_320_041_219i64;
        assert_eq!(step(2, ACTIVE, 0, &mut owner, 0, now), Some(0));
        assert_eq!(step(3, ACTIVE, 0, &mut owner, -1, now + 1), Some(2));
        assert_eq!(step(3, ACTIVE, 0, &mut owner, -1, now + 2), Some(4));
        assert_eq!(step(4, ACTIVE, TIMER, &mut owner, -1, 0), Some(250));
        assert_eq!(owner[1], 1);
        assert_eq!(step(0, ACTIVE, 0, &mut owner, 0, 0), Some(0));
        assert_eq!(owner[0], RETIRED);
        assert_eq!(owner[1], 0);
        assert_eq!(step(3, ACTIVE, 0, &mut owner, -1, now + 3), Some(2));
        assert_eq!(step(5, ACTIVE, 0, &mut owner, 5, 0), Some(0));
        assert_eq!(step(4, ACTIVE, TIMER, &mut owner, 5, 0), Some(250));
        assert_eq!(step(4, ACTIVE, 0, &mut owner, 5, 0), Some(0));
        assert_eq!(step(6, ACTIVE, 1, &mut owner, 0, 0), Some(2));
        assert_eq!(owner[0] & UNATTRIBUTED, 0);
    }

    #[test]
    fn a_callback_never_buys_more_rechecks() {
        let mut owner = [RETIRED, 0, 1, 0];
        assert_eq!(step(3, ACTIVE, 0, &mut owner, 4, 2), Some(2));
        for wait in [250, 250, 0] {
            assert_eq!(step(4, ACTIVE, 0, &mut owner, -1, 0), Some(0));
            assert_eq!(step(4, ACTIVE, TIMER, &mut owner, -1, 0), Some(wait));
        }
        assert_eq!(owner[0], RETIRED | PENDING);
        assert_eq!(step(3, ACTIVE, 0, &mut owner, 0, 3), Some(3));
        assert_eq!(step(3, ACTIVE, 0, &mut owner, 5, 3), Some(3));
        assert_eq!(step(3, ACTIVE, CONTROLLER, &mut owner, 5, 3), Some(2));
        assert_eq!(
            step(4, ACTIVE, STOP | CONTROLLER, &mut owner, 4, 0),
            Some(1)
        );
        assert_eq!(step(4, WIRED, TIMER, &mut owner, 0, 0), None);
    }
}
