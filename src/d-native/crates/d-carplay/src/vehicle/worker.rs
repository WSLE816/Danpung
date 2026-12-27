// SPDX-License-Identifier: GPL-3.0-or-later
//! One record per CP connection. Acknowledgment is distinct from observation.
//! DCore alone owns OEM writes. Only explicit pre-write refusals can retry.
use super::{allowed, expected, Words, HOLD};
use d_climate_wire::dcc4::{command_field, reply_status, ANSWERED, WHY_BUSY, WHY_REQUEST};

const DONE: i32 = 0;
const SEND: i32 = 1;
const REFRESH: i32 = 1;
const UNSEEN_MS: i32 = 100;
const FIRST_BUSY_MS: i32 = 20;
const STOP: i32 = -1;

// pending = [field + 1, requested, low time, high time]; zero means empty.
// Each new goal has a fresh retry counter, even if its predecessor was skipped.
pub(super) fn dispatch(
    operation: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &mut [i32],
    now: i64,
    aux: i64,
) -> Option<i32> {
    if operation == 52 {
        return Some(reply_status(data));
    }
    if operation == 53 {
        return Some(command_field(u8::try_from(a).ok()?)? as i32);
    }
    let (header, words) = data.split_first_chunk_mut::<10>()?;
    let words: &Words = (&*words).try_into().ok()?;
    let [pending, target, lo, hi, retried, delay, cursor, wire, zone, start] = header;
    match operation {
        54 => {
            if *pending > 0 && words.get(pending.wrapping_sub(1) as usize)? == target {
                *pending = 0;
            }
            Some(DONE)
        }
        55 => {
            let op = u8::try_from(a).ok()?;
            let index = i32::try_from(aux).ok()?;
            if *cursor != index {
                *cursor = index;
                *retried = 0;
                *delay = FIRST_BUSY_MS;
            }
            if c < 0 || reply_status(words) != ANSWERED {
                return Some(STOP);
            }
            if !allowed(words, c, op, b, *zone, *start == 1) {
                return Some(DONE);
            }
            let field = command_field(op)?;
            let current = *words.get(field)?;
            if current == b {
                let at = (i64::from(*hi) << 32) | i64::from(*lo as u32);
                if *pending == (field as i32).wrapping_add(1) && now.saturating_sub(at) < HOLD {
                    return Some(UNSEEN_MS);
                }
                return Some(DONE);
            }
            *wire = expected(op, b, current);
            Some(if *wire < 0 { STOP } else { SEND })
        }
        56 => {
            // BUSY is reported before dispatch. Preserve the pending value
            // until a readback arrives, with the original bounded backoff.
            if a == WHY_BUSY {
                let pause = (*delay).clamp(FIRST_BUSY_MS, 80);
                *delay = pause.saturating_mul(2).min(80);
                return Some(pause);
            }
            *pending = 0;
            match a {
                ANSWERED => {
                    let field = command_field(u8::try_from(b).ok()?)?;
                    if aux == 1 && *words.get(field)? != c {
                        *pending = (field as i32).wrapping_add(1);
                        *target = c;
                        *lo = now as i32;
                        *hi = (now >> 32) as i32;
                    }
                    Some(DONE)
                }
                WHY_REQUEST if *retried == 0 => {
                    *retried = 1;
                    Some(REFRESH)
                }
                _ => Some(STOP),
            }
        }
        57 => {
            *delay = FIRST_BUSY_MS;
            Some(DONE)
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use d_climate_wire::dcc4::{ops::SET_FAN, REPLY_WORDS, WHY_OTHER, WHY_TIMEOUT};
    #[test]
    fn observation_ends_hold_and_stale_expected_can_retry_only_once_per_goal() {
        let mut w = [0; REPLY_WORDS + 10];
        let op = i32::from(SET_FAN);
        w[12] = 3;
        let at = 0x1_ffff_ffff;
        assert_eq!(dispatch(55, op, 4, 0, &mut w, at, 1), Some(SEND));
        assert_eq!(w[7], 0x0304);
        assert_eq!(dispatch(56, ANSWERED, op, 4, &mut w, at, 1), Some(DONE));
        assert_eq!(dispatch(55, op, 3, 0, &mut w, at + 2499, 2), Some(100));
        assert_eq!(dispatch(55, op, 3, 0, &mut w, at + 2500, 2), Some(DONE));
        w[12] = 4;
        assert_eq!(dispatch(54, 0, 0, 0, &mut w, at + 2501, 0), Some(DONE));
        assert_eq!(w[0], 0);
        for (index, goal) in [(3, 5), (4, 6)] {
            assert_eq!(
                dispatch(55, op, goal, 0, &mut w, at + 3000, index),
                Some(SEND)
            );
            assert_eq!(
                dispatch(56, WHY_REQUEST, op, goal, &mut w, at + 3001, 1),
                Some(REFRESH)
            );
            assert_eq!(
                dispatch(56, WHY_REQUEST, op, goal, &mut w, at + 3002, 1),
                Some(STOP)
            );
        }
        assert_eq!(
            dispatch(56, WHY_TIMEOUT, op, 6, &mut w, at + 3003, 1),
            Some(STOP)
        );
    }
    #[test]
    fn no_repeat_after_timeout_and_busy_is_not_a_receipt() {
        let mut w = [0; REPLY_WORDS + 10];
        w[0] = 3;
        for pause in [20, 40, 80, 80] {
            assert_eq!(dispatch(56, WHY_BUSY, 22, 2, &mut w, 9, 1), Some(pause));
            assert_eq!(w[0], 3);
        }
        assert_eq!(dispatch(57, 0, 0, 0, &mut w, 12, 0), Some(0));
        assert_eq!(dispatch(56, WHY_BUSY, 22, 2, &mut w, 13, 1), Some(20));
        assert_eq!(dispatch(56, WHY_TIMEOUT, 22, 2, &mut w, 14, 1), Some(STOP));
        w[10] = 9;
        w[11] = WHY_REQUEST;
        assert_eq!(dispatch(52, 0, 0, 0, &mut w[10..], 16, 0), Some(WHY_OTHER));
        assert_eq!(dispatch(55, 22, 2, 0, &mut w, 16, 1), Some(STOP));
    }
}
