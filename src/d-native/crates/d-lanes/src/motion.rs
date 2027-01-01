// SPDX-License-Identifier: GPL-3.0-or-later
//! Six actual OEM observations, held by the caller. A timer never counts
//! as a reading. An invalid speed breaks a stop but cannot replace the
//! last valid speed used for the AR distance curve.
use super::tunnel::{Motion, WORDS};

const HISTORY: usize = 8 + 6 * 4;
const SAMPLE: i32 = 10;
const SPEED: i32 = 11;
const TUNNEL: i32 = 14;
const APPROACH: i32 = 15;
const STAND: i32 = 16;
const FRESH: i64 = 5000;
const RAPID: i64 = 500;

fn join(lo: i32, hi: i32) -> i64 {
    (i64::from(hi) << 32) | i64::from(lo as u32)
}

fn split(n: i64, lo: &mut i32, hi: &mut i32) {
    *lo = n as i32;
    *hi = (n >> 32) as i32;
}

pub(super) struct Observation {
    pub kmh: i32,
    pub zero: i64,
    pub at: i64,
}

// Work on a copy of the five words under DanpungStandard's sample lock.
// A zero interval observed before the handover starts at the first new
// sample. Re-reading the same value never extends it.
pub(super) fn observation(
    [saved, lo, hi, zero_lo, zero_hi]: &mut [i32; 5],
    now: i64,
    request: i64,
) -> Observation {
    let at = join(*lo, *hi);
    let fresh = at >= request && (0..=RAPID).contains(&now.saturating_sub(at));
    let kmh = if fresh { saved.saturating_sub(1) } else { -1 };
    let mut zero = join(*zero_lo, *zero_hi);
    if kmh != 0 || zero < 0 {
        zero = -1
    } else if zero < request {
        zero = at;
        split(at, zero_lo, zero_hi);
    }
    Observation { kmh, zero, at }
}

fn standing(data: &mut [i32], now: i64, guidance: i64) -> Option<i32> {
    let [cycle, speed, last, from_lo, from_hi, at_lo, at_hi, sum_lo, sum_hi] = data else {
        return None;
    };
    let mut elapsed = join(*sum_lo, *sum_hi);
    let dt = now.saturating_sub(join(*at_lo, *at_hi));
    if *cycle < 0 || *cycle != *last || guidance != join(*from_lo, *from_hi) {
        elapsed = 0;
    } else if *speed == 0 && (0..=10000).contains(&dt) {
        elapsed = elapsed.saturating_add(dt);
    }
    *last = *cycle;
    split(guidance, from_lo, from_hi);
    split(if *speed == 0 { now } else { 0 }, at_lo, at_hi);
    split(elapsed, sum_lo, sum_hi);
    Some(1)
}

// Keep the motion state machine out of the shared ARM guidance entry.
#[inline(never)]
pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, requested: i64) -> Option<i32> {
    if op == STAND {
        return standing(data, now, requested);
    }
    if data.len() != HISTORY + WORDS {
        return None;
    }
    let (header, rest) = data.split_at_mut_checked(8)?;
    let [a, b, saved, lo, hi, zero_lo, zero_hi, next] = header else {
        return None;
    };
    let at = join(*lo, *hi);
    let age = now.saturating_sub(at);
    let zero = join(*zero_lo, *zero_hi);
    let (ring, output) = rest.split_at_mut_checked(24)?;
    let rows = ring.as_chunks_mut::<4>().0;
    let pos = *next as usize;
    if pos >= rows.len() {
        return None;
    }
    match op {
        SAMPLE => {
            let speed = *a;
            *rows.get_mut(pos)? = [now as i32, (now >> 32) as i32, speed, *b];
            *next = if pos == 5 { 0 } else { next.wrapping_add(1) };
            if speed != 0 || now < 0 {
                split(-1, zero_lo, zero_hi);
            } else if *saved <= 0 || zero < 0 || !(0..=RAPID).contains(&age) {
                split(now, zero_lo, zero_hi);
            }
            if (0..511).contains(&speed) {
                *saved = speed.wrapping_add(1);
                split(now, lo, hi);
            }
        }
        SPEED => {
            return Some(if (0..=FRESH).contains(&age) {
                *saved
            } else {
                0
            })
        }
        TUNNEL | APPROACH => {
            let (head, tail) = rows.split_at_checked(pos)?;
            // The projection lock owns this manoeuvre and the caller holds
            // the sampler monitor. Decode once, even for a full wrapped ring.
            let frame: &mut [i32; WORDS] = output.try_into().ok()?;
            let mut motion = Motion::read(frame)?;
            *a = 0;
            *b = -1;
            for &[l, h, v, gear] in tail.iter().chain(head) {
                let when = join(l, h);
                if when <= requested || when > now {
                    continue;
                }
                if op == APPROACH && (gear != 0 || !(0..=30).contains(&v)) {
                    // Keep preceding measured motion, refuse the approach.
                    *b = -1;
                    break;
                }
                motion.sample(when, v);
                *a = a.wrapping_add(1);
                *b = gear;
            }
            motion.write(frame);
        }
        _ => return None,
    }
    Some(1)
}

#[cfg(test)]
#[allow(clippy::indexing_slicing)]
mod tests {
    use super::*;
    fn sample(v: &mut [i32], speed: i32, gear: i32, at: i64) {
        v[0] = speed;
        v[1] = gear;
        assert_eq!(dispatch(SAMPLE, v, at, 0), Some(1));
    }
    #[test]
    fn invalid_speed_does_not_prove_a_stop_or_refresh_the_last_speed() {
        let mut v = [0; 56];
        sample(&mut v, 0, 1, 800);
        sample(&mut v, 0, 0, 1000);
        fn observe(v: &mut [i32; 56], now: i64) -> Observation {
            observation(
                (&mut v[2..7]).try_into().expect("five sample words"),
                now,
                900,
            )
        }
        assert_eq!(observe(&mut v, 1050).zero, 1000);
        assert_eq!(join(v[5], v[6]), 1000);
        sample(&mut v, 511, -1, 1150);
        assert_eq!(observe(&mut v, 1200).zero, -1);
        assert_eq!(observe(&mut v, 1500).kmh, 0);
        assert_eq!(observe(&mut v, 1501).kmh, -1);
        assert_eq!(dispatch(SPEED, &mut v, 6000, 0), Some(1));
        assert_eq!(dispatch(SPEED, &mut v, 6001, 0), Some(0));
    }
    #[test]
    fn ordered_ring_never_applies_a_future_or_post_reversal_sample() {
        let mut v = [0; 56];
        for n in 1..=9 {
            sample(&mut v, n, i32::from(n == 7), i64::from(n));
        }
        // Compare all 24 words to the previous per-sample integration,
        // including the fraction, the wheel clock and the last good speed.
        let mut frame = [0; 24];
        assert_eq!(
            super::super::tunnel::update(&mut frame, 0, 300, 0, 0),
            Some(0)
        );
        v[32..].copy_from_slice(&frame);
        let fresh = v;
        assert_eq!(dispatch(APPROACH, &mut v, 9, 4), Some(1));
        assert_eq!(&v[..2], &[2, -1]);
        for n in 5..=6 {
            assert_eq!(
                super::super::tunnel::update(&mut frame, 1, n, i64::from(n), 0),
                Some(0)
            );
        }
        assert_eq!(&v[32..], &frame);
        v = fresh;
        frame.copy_from_slice(&fresh[32..]);
        assert_eq!(dispatch(TUNNEL, &mut v, 7, 0), Some(1));
        assert_eq!(&v[..2], &[4, 1]);
        for n in 4..=7 {
            assert_eq!(
                super::super::tunnel::update(&mut frame, 1, n, i64::from(n), 0),
                Some(0)
            );
        }
        assert_eq!(&v[32..], &frame);
        assert_eq!(&v[2..32], &fresh[2..32]);
    }
    #[test]
    fn malformed_ring_or_foreign_frame_is_never_published() {
        let mut v = [0; 56];
        assert_eq!(dispatch(TUNNEL, &mut v, 7, 0), None);
        assert_eq!(dispatch(TUNNEL, &mut v[..55], 7, 0), None);
        assert_eq!(dispatch(APPROACH, &mut v[..50], 7, 0), None);
        v[7] = 6;
        assert_eq!(dispatch(APPROACH, &mut v, 7, 0), None);
    }
}
