// SPDX-License-Identifier: GPL-3.0-or-later
//! Advance one AA autoplay attempt from observations of the preceding OEM
//! call. No focus, peer, Handler or service reference crosses this boundary.
use super::{update, BLOCKED, BLOCKED_RETRY, ENTER, REFUSED, RETURN, RETURN_LAST};
use crate::wireless_aa::task;

const PROBE: i32 = 0;
const CANCEL: i32 = 2;
const REQUEST: i32 = 3;
const FOCUS: i32 = 4;
const GAIN: i32 = 5;
const HANDOFF: i32 = 6;
const START: i32 = 7;
const FINISHED: i32 = -1;

pub(super) use d_common::aa_view::guards;

// The caller can observe a spontaneous playback change while checking
// settings. A missing first or final observation never proves inactivity.
pub(super) fn observations(
    stage: i32, event: i32, arg: i32, words: &mut [i32], x: i64, y: i64,
) -> Option<i64> {
    let (state, sample) = words.split_first_chunk_mut::<9>()?;
    let [first, last, enabled, held, history, peer, source, trace] = sample else {
        return None;
    };
    if event != PROBE {
        return advance(stage, event, arg, state, x, y);
    }
    let resume = match arg {
        0 => true,
        1 => *history & super::RESUME != 0 && *peer == 1 && *source == 1,
        _ => return None,
    };
    let active = *first == 1 || *last == 1;
    let unknown = !matches!(*first, 0 | 1) || !matches!(*last, 0 | 1);
    let flags = i32::from(*enabled == 1) | (i32::from(resume) << 1)
        | (i32::from(active) << 2) | (i32::from(*held == 1) << 3)
        | (i32::from(unknown) << 4);
    let action = advance(stage, PROBE, flags, state, x, y)?;
    *trace = 128 | state[2] | (i32::from(active) << 8) | (i32::from(*enabled == 1) << 9);
    Some(action)
}

/// The first six words are the numeric aaplay record. A delayed retry
/// always owns a new array. A partial attempt cannot schedule a retry for
/// a later veto, or turn an out-of-order callback into a command.
pub(super) fn advance(
    stage: i32,
    event: i32,
    arg: i32,
    words: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    let [result, step, guard, focus, held, playing, expected, require_hold, facts] = words else {
        return None;
    };
    if !matches!(stage, 1..=5) || event != *expected || event < 0 {
        return None;
    }
    let screen = matches!(stage, ENTER | RETURN | RETURN_LAST);
    *expected = FINISHED;
    if event == PROBE {
        *guard = task(572, x.try_into().ok()?, y.try_into().ok()?, 0, 0, 0, 0);
        if *guard < 0 || !(0..32).contains(&arg) {
            return None;
        }
        if arg & 16 != 0 {
            *playing = -1;
            *result = BLOCKED;
            return Some(0);
        }
        *playing = arg >> 2 & 1;
        let mut row = [arg & 1, arg >> 1 & 1, 0];
        let action = update(351, stage, *guard, *playing, &mut row, 0, 0)?;
        *result = row[2];
        if screen {
            // A projected hint and the ordinary deadline use the same
            // reservation, until Java has actually taken the task.
            *expected = PROBE;
            return Some(if stage == RETURN_LAST && action > 1 {
                0
            } else {
                action
            });
        }
        if action != 1 {
            if *step != 0 && *result == BLOCKED_RETRY {
                *result = BLOCKED;
                return Some(0);
            }
            return Some(action);
        }
        // A refused request can use a pre-existing grant only while it
        // is still held. A request that just succeeded stands on its own.
        if *require_hold != 0 && arg & 8 == 0 {
            *held = 0;
            *result = REFUSED;
            return Some(0);
        }
        *expected = match *step {
            0 => CANCEL,
            1 => REQUEST,
            2 => HANDOFF,
            3 => START,
            _ => return None,
        };
        return Some(i64::from(*expected));
    }
    if screen || x != 0 || y != 0 {
        return None;
    }
    *expected = match (event, *step) {
        (CANCEL, 0) | (HANDOFF, 2) if arg != 0 => {
            *step = event >> 1;
            *result = 0;
            FINISHED
        }
        (CANCEL, 0) => {
            *step = 1;
            PROBE
        }
        (REQUEST, 1) => {
            *step = 2;
            *focus = arg.clamp(-1, 9);
            FOCUS
        }
        (FOCUS, 2) if arg == 4 => {
            *playing = -1;
            *result = BLOCKED;
            return Some(0);
        }
        (FOCUS, 2) if (0..4).contains(&arg) => {
            *held = arg & 1;
            *playing = arg >> 1;
            *facts = if *focus == 1 || *held == 1 { 4 } else { 0 } | (*playing << 3);
            let mut row = [*playing, 0];
            let action = update(353, stage, *focus, *held, &mut row, 0, 0)?;
            if action != 1 {
                *result = row[1];
                return Some(action);
            }
            *require_hold = i32::from(*focus != 1);
            GAIN
        }
        (GAIN, 2) => PROBE,
        (HANDOFF, 2) => {
            *step = 3;
            PROBE
        }
        (START, 3) if matches!(arg, 0 | 1) => {
            *step = 4;
            *result = arg;
            *facts = arg << 6;
            return Some(0);
        }
        _ => return None,
    };
    Some(i64::from(*expected))
}

#[cfg(test)]
mod tests {
    use super::super::PLAY;
    use super::*;
    fn go(row: &mut [i32], event: i32, arg: i32) -> i64 {
        let flags = if event == PROBE { 65 } else { 0 };
        advance(PLAY, event, arg, row, flags, flags).unwrap()
    }
    #[test]
    fn playback_is_authorized_only_with_two_idle_reads_and_the_same_source() {
        for first in -1..=2 {
            for last in -1..=2 {
                for mask in 0..16 {
                    let mut state=[0;17];
                    state[9..16].copy_from_slice(&[first,last,1,0,mask&4,mask&1,mask>>1&1]);
                    let decision=observations(2,0,1,&mut state,65,65);
                    assert_eq!(decision == Some(2), first==0 && last==0 && mask&7==7);
                }
            }
        }
        assert_eq!(observations(2,0,0,&mut [0;16],65,65),None);
    }

    #[test]
    fn unknown_reads_never_open_or_start_playback() {
        let good = [1, 0, 0, 0, 0, 0, 1, 0];
        assert_eq!(guards(0, &good), Some(1));
        assert_eq!(guards(1, &good), Some(65));
        assert_eq!(guards(2, &good), Some(65));
        for i in 0..8 {
            for value in [-1, 2, i32::MIN] {
                let mut sample = good;
                sample[i] = value;
                assert_ne!(guards(2, &sample), Some(65));
                assert_eq!(guards(1, &sample) == Some(65), i == 7);
                assert_eq!(guards(0, &sample) == Some(1), !matches!(i, 0 | 1 | 4));
            }
        }
        for stage in 1..=5 {
            let mut row = [0; 9];
            assert_eq!(advance(stage, 0, 19, &mut row, 65, 65), Some(0));
            assert_eq!(row[0], BLOCKED);
        }
    }
    #[test]
    fn play_needs_every_observation_in_order() {
        for grant in [0, 1] {
            for lost in 0..3 {
                let mut data = [0; 9];
                assert_eq!(go(&mut data, PROBE, 3), 2);
                assert_eq!(advance(PLAY, REQUEST, 0, &mut data, 0, 0), None);
                assert_eq!(go(&mut data, CANCEL, 0), 0);
                assert_eq!(go(&mut data, PROBE, 3), 3);
                assert_eq!(go(&mut data, REQUEST, grant), 4);
                assert_eq!(go(&mut data, FOCUS, 1), 5);
                assert_eq!(go(&mut data, GAIN, 0), 0);
                let hand = go(&mut data, PROBE, if lost == 1 { 3 } else { 11 });
                if lost == 1 && grant == 0 {
                    assert_eq!((hand, data[0]), (0, REFUSED));
                    continue;
                }
                assert_eq!(hand, 6);
                assert_eq!(go(&mut data, HANDOFF, 0), 0);
                let start = go(&mut data, PROBE, if lost == 2 { 3 } else { 11 });
                if lost == 2 && grant == 0 {
                    assert_eq!((start, data[0]), (0, REFUSED));
                    continue;
                }
                assert_eq!(start, 7);
                assert_eq!(go(&mut data, START, 1), 0);
                assert_eq!(advance(PLAY, START, 1, &mut data, 0, 0), None);
                assert_eq!(&data[..2], &[1, 4]);
            }
        }
    }
    #[test]
    fn failed_focus_calls_cannot_authorize_play() {
        for (cmd, step) in [(CANCEL, 0), (HANDOFF, 2)] {
            let mut row = [0; 9];
            row[1] = step;
            row[6] = cmd;
            assert_eq!(go(&mut row, cmd, -1), -1);
            assert_eq!(row[1], step + 1);
            assert_eq!(advance(PLAY, 0, 3, &mut row, 65, 65), None);
        }
    }
    #[test]
    fn first_veto_may_retry_but_a_late_veto_is_terminal() {
        let mut data = [0; 9];
        assert_eq!(advance(PLAY, 0, 3, &mut data, 65, 73), Some(1500));
        assert_eq!(advance(PLAY, 0, 3, &mut data, 65, 65), None);
        let mut next = [0; 9];
        go(&mut next, 0, 3);
        go(&mut next, CANCEL, 0);
        assert_eq!(advance(PLAY, 0, 3, &mut next, 73, 65), Some(0));
        assert_eq!(next[0], BLOCKED);
        assert_eq!(advance(PLAY, 0, 3, &mut next, 65, 65), None);
    }
}
