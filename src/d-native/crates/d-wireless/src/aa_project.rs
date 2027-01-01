// SPDX-License-Identifier: GPL-3.0-or-later
//! Reservation and outcome rules. Runtime objects stay with the invoking
//! service; no task or phone identity survives in native static storage.
use super::wireless_aa::decide;
mod attempt;
mod session;

const ENTER: i32 = 1;
const PLAY: i32 = 2;
const RETURN: i32 = 4;
const RETURN_LAST: i32 = 5;
const ALREADY: i32 = 2;
const OFF: i32 = 3;
const NOT_RESUMED: i32 = 4;
const BLOCKED_RETRY: i32 = 7;
const BLOCKED: i32 = 8;
const REFUSED_RETRY: i32 = 9;
const REFUSED: i32 = 10;

// Only the VM can compare a service or peer. Rust owns the departure
// record and the one-shot permission to return to a previous projection.
// Record = ignition generation, flags, departure timestamp (lo, hi).
const DEPARTED: i32 = 1;
const DISMISSED: i32 = 2;
const RESUME: i32 = 4;
pub(super) const LEAVING: i32 = 8;
// Native critical UI retires screen reservations, including an entry
// the Handler just dequeued. Music and the next session are independent.
pub(super) const SCREEN_VETO: i32 = 16;

fn returning(cycle: i32, prior: i32, same: bool, now: i64, left: i64) -> bool {
    cycle >= 0
        && cycle == prior
        && same
        && left > 0
        && (0..=960_000).contains(&now.saturating_sub(left))
}

fn rejoin(event: i32, arg: i32, same: i32, data: &mut [i32], now: i64) -> Option<i64> {
    let [power, flags, lo, hi] = data.first_chunk_mut::<4>()?;
    let left = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    let mut retain = false;
    match event {
        0 => *flags = if arg == 1 { LEAVING } else { 0 },
        1 if now >= 0 => {
            // Resume-only mode, autoplay, playback, audio focus and the
            // current AA source must all have been observed on departure.
            *flags = (*flags & (DISMISSED | LEAVING)) | if arg == 31 { DEPARTED } else { 0 };
            *lo = now as i32;
            *hi = (now >> 32) as i32;
            return Some(1);
        }
        2 => {
            // enter, consume even a stale departure
            retain = returning(arg, *power, same == 1, now, left);
            *power = arg;
            *flags = if retain && *flags & DEPARTED != 0 {
                RESUME
            } else {
                0
            };
        }
        3 if arg == 1 && left > 0 => return Some(1),
        3 => *flags = 0,
        4 => {
            retain = same == 1 && *flags & DISMISSED == 0;
            if !retain {
                *flags &= !RESUME;
            }
        }
        5 => {
            // May be called while reading a platform property.
            *flags = (*flags & !RESUME) | DISMISSED;
            return Some(i64::from(matches!(arg, RETURN | RETURN_LAST)));
        }
        _ => return None,
    }
    *lo = 0;
    *hi = 0;
    Some(i64::from(retain))
}

// STAGE_RETURN is permitted only for the previous wireless owner, on the same
// ignition cycle and inside the bounded reconnect window.
pub(super) fn update(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    words: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    match (op, words) {
        (874, [large, text @ ..]) if x == 0 && y == 0 => {
            *large = i32::from(matches!(text, [49] | [108, 97, 114, 103, 101]));
            Some(i64::from(decide(15, a, b, c, *large, 0, 0)))
        }
        (925..=927, record) => session::apply(op, a, b, c, record, x, y),
        (579, [_, flags, _, _] | [_, flags, _, _, _, _, _, _, _, _, _]) => {
            let veto = *flags & SCREEN_VETO != 0;
            let effect = super::wireless_aa::task(579,a,b,c,*flags & DISMISSED,x,y);
            if effect == 1 {
                *flags |= SCREEN_VETO;
            }
            Some(i64::from(if effect == 2 && veto { 0 } else { effect }))
        }
        (872, v) => attempt::observations(a, b, c, v, x, y),
        (873, v) if b == 0 && c == 0 && x == 0 && y == 0 => attempt::guards(a, v),
        (350, plan) => session::tasks(plan, a, b, c != 0, x != 0 && x == y),
        (351, [setting, resume, result]) if matches!(c, 0 | 1) && matches!(*setting, 0 | 1) => {
            let stage = if a == RETURN_LAST { RETURN } else { a };
            let outcome = if c == 1 {
                ALREADY
            } else if *setting == 0 {
                OFF
            } else {
                0
            };
            if *resume != 1 {
                *result = if outcome == 0 { NOT_RESUMED } else { outcome };
                return Some(0);
            }
            let action = decide(12, stage, b, c, *setting, 0, 0);
            *result = if outcome != 0 || action == 1 {
                outcome
            } else if action > 1 {
                BLOCKED_RETRY
            } else {
                BLOCKED
            };
            Some(i64::from(action))
        }
        (352, []) => Some(i64::from(returning(a, b, c == 1, x, y))),
        (354, record) if y == 0 => rejoin(a, b, c, record, x),
        (353, [playing, result]) if matches!(c, 0 | 1) && matches!(*playing, 0 | 1) => {
            let action = decide(14, a, b, c, *playing, 0, 0);
            *result = if *playing == 1 {
                ALREADY
            } else if action > 1 {
                REFUSED_RETRY
            } else {
                REFUSED
            };
            Some(i64::from(action))
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_hint_retains_only_a_per_session_screen_veto() {
        let mut r = [1, RESUME, 0, 0];
        assert_eq!(update(579,2,1,19,&mut r,0,350),Some(2));
        assert_eq!(update(579,4,0,19,&mut r,0,0),Some(1));
        assert_eq!(r[1], RESUME | SCREEN_VETO);
        for stage in 1..=5 {
            assert_eq!(decide(18,6,r[1],1,stage,0,0),i32::from(matches!(stage,2|3)));
            assert_eq!(update(579,2,stage,19,&mut r,0,350),Some(0));
        }
        rejoin(2,1,0,&mut r,500).unwrap();
        assert_eq!(update(579,2,1,19,&mut r,501,550),Some(2));
    }

    #[test]
    fn departure_needs_all_five_audio_facts() {
        for facts in -1..=32 {
            let mut r = [5,0,0,0];
            rejoin(1,facts,0,&mut r,100).unwrap();
            assert_eq!(rejoin(2,5,1,&mut r,201),Some(1));
            assert_eq!(r[1] == RESUME,facts==31);
        }
    }

    #[test]
    fn return_requires_the_same_device_and_a_fresh_departure() {
        let mut row = [0; 4];
        let now = (1_i64 << 32) - 1;
        for (same, cycle, gap, expected) in [
            (1, 4, 1, 1),
            (0, 4, 1, 0),
            (1, 5, 1, 0),
            (1, 4, -1, 0),
            (1, 4, 960000, 1),
            (1, 4, 960001, 0),
        ] {
            rejoin(2, 4, 0, &mut row, now).unwrap();
            rejoin(5, RETURN, 0, &mut row, now).unwrap();
            rejoin(1, 31, 0, &mut row, now).unwrap();
            assert_eq!(rejoin(3, 1, 0, &mut row, now), Some(1));
            assert_eq!(rejoin(2, cycle, same, &mut row, now + gap), Some(expected));
            assert_eq!(row[1], if expected == 1 { RESUME } else { 0 });
            assert_eq!(rejoin(4, 0, 0, &mut row, now), Some(0));
            assert_eq!(row[1], 0);
            assert_eq!(rejoin(2, cycle, 1, &mut row, now + gap), Some(0));
        }
        rejoin(1, 31, 0, &mut row, now).unwrap();
        rejoin(2, 4, 1, &mut row, now).unwrap();
        rejoin(5, RETURN, 0, &mut row, now).unwrap();
        assert_eq!(rejoin(4, 0, 1, &mut row, now), Some(0));
        assert_eq!(row[1], DISMISSED);
    }

    #[test]
    fn replay_and_reconnect_do_not_override_screen_dismissal() {
        let mut out = [0; 4];
        assert_eq!(update(350, 1, 1, 1, &mut out, 9, 9), Some(1));
        assert_eq!(out, [0, 1600, RETURN, 0]);
        assert_eq!(update(350, 1, 0, 1, &mut out, 9, 10), Some(1));
        assert_eq!(out, [350, 0, ENTER, 0]);
        assert_eq!(update(352, 4, 4, 1, &mut [], 960001, 1), Some(1));
        assert_eq!(update(352, 4, 4, 1, &mut [], 960002, 1), Some(0));
        assert_eq!(update(352, 5, 4, 1, &mut [], 20, 1), Some(0));
        let mut state = [1, 0, 0];
        assert_eq!(update(351, PLAY, 65, 0, &mut state, 0, 0), Some(0));
        assert_eq!(state, [1, 0, NOT_RESUMED]);
        let mut state = [1, 1, 0];
        assert_eq!(update(351, PLAY, 65, 0, &mut state, 0, 0), Some(1));
        for blocker in [2, 4, 8, 16, 32, 128] {
            assert_eq!(
                update(351, PLAY, 65 | blocker, 0, &mut state, 0, 0),
                Some(1500)
            );
            assert_eq!(state, [1, 1, BLOCKED_RETRY]);
        }
        let mut state = [0, 0];
        assert_eq!(update(353, PLAY, 0, 0, &mut state, 0, 0), Some(1500));
        assert_eq!(state, [0, REFUSED_RETRY]);
    }
}
