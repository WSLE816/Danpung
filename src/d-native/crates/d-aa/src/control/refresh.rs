// SPDX-License-Identifier: GPL-3.0-or-later
//! Channel 13 LISTEN pacing and the 0x8007 enable mask. A full-subscription
//! loop is observed across channel reopens on this receiver. Other timers
//! are reset on close. No receiver, clock or timer is held globally.

use super::{stamp, time, READ_MS};
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{JniEnv, JniLocalFrameGuard};

const SAME: i32 = 1;
const ACCEPTED: i32 = 2;
const DUE: i32 = 4;
const ENABLE_ONLY: i32 = 5;
const PERIODIC: i32 = 6;

const DEFER: i32 = 1;
const FIRST_DEFER: i32 = 2;
const PAUSE: i32 = 4;
const HOLD: i32 = -1;
const OBSERVE: i32 = -2;

// Words 0..12 are channel-local. The last four timestamps belong to the
// receiver (three previous complete batches and the last pause request).
const STATE_WORDS: usize = 21;
type State = [i32; STATE_WORDS];

fn refresh(kind: i32, mask: i32, shown: i32, enabled: i32, now: i64, state: &mut State) -> i32 {
    let [deferred, count, last, gap, span, lock0, lock1, b0, b1, due0, due1, limit0, limit1, x0, x1, y0, y1, z0, z1, p0, p1] =
        state;
    if kind == DUE {
        return if *deferred != 0 && time(*due0, *due1).is_some_and(|at| now >= at) {
            core::mem::take(deferred)
        } else {
            0
        };
    }
    if matches!(kind, ENABLE_ONLY | PERIODIC) {
        let mut allowed = mask & shown;
        if kind == ENABLE_ONLY {
            // Intermediate samples may give controls back but never take them away.
            if allowed != 0 {
                [*lock0, *lock1] = [0, 0];
            }
            allowed |= enabled;
            if allowed == enabled {
                return HOLD;
            }
        }
        if allowed == 0 && enabled != 0 {
            let start = time(*lock0, *lock1).unwrap_or(now);
            [*lock0, *lock1] = stamp(Some(start));
            if now.saturating_sub(start) < READ_MS {
                return HOLD;
            }
        } else {
            [*lock0, *lock1] = [0, 0];
        }
        return if allowed == enabled { OBSERVE } else { allowed };
    }

    let mut action = 0;
    if kind & ACCEPTED != 0 && shown.count_ones() >= 3 && mask & shown == shown {
        let oldest = time(*x0, *x1);
        [*x0, *x1, *y0, *y1] = [*y0, *y1, *z0, *z1];
        [*z0, *z1] = stamp(Some(now));
        if let Some(start) = oldest {
            let elapsed = now.saturating_sub(start);
            if (0..=10_000).contains(&elapsed)
                && time(*p0, *p1).is_none_or(|t| now.saturating_sub(t) >= 60_000)
            {
                [*p0, *p1] = stamp(Some(now));
                *span = elapsed as i32;
                action |= PAUSE;
            }
        }
    }
    if (mask & shown).count_ones() >= 3 {
        let elapsed = now.saturating_sub(time(*b0, *b1).unwrap_or(0));
        if kind & SAME == 0 || mask != *last || !(0..=4_000).contains(&elapsed) {
            *count = 0;
        }
        *count = count.saturating_add(1).min(9_999);
        *last = mask;
        [*b0, *b1] = stamp(Some(now));
        if *count >= 3 {
            let limit = if *deferred == 0 {
                now.saturating_add(8_000)
            } else {
                time(*limit0, *limit1).unwrap_or(now)
            };
            [*limit0, *limit1] = stamp(Some(limit));
            [*due0, *due1] = stamp(Some(now.saturating_add(3_000).min(limit)));
            *deferred |= mask;
            if *count == 3 {
                *gap = elapsed as i32;
                action |= FIRST_DEFER;
            }
            return action | DEFER;
        }
    }
    *deferred &= !mask;
    action
}

pub(crate) unsafe extern "system" fn native_control_refresh(
    env: JniEnv,
    _: *mut c_void,
    kind: i32,
    mask: i32,
    shown: i32,
    enabled: i32,
    now: i64,
    state: *mut c_void,
) -> i32 {
    let run = || {
        if !(0..=PERIODIC).contains(&kind) || mask < 0 || shown < 0 || enabled < -1 || now < 0 {
            return None;
        }
        // SAFETY: this receiver's timer int[] lives on the current JNI thread.
        let (_frame, buffer) = unsafe { JniLocalFrameGuard::with_words(&env, state) }.ok()?;
        let mut scratch = [MaybeUninit::uninit(); STATE_WORDS];
        if buffer.length() as usize != scratch.len() {
            return None;
        }
        let mut data: State = buffer.read(0, &mut scratch).ok()?.try_into().ok()?;
        let action = refresh(kind, mask, shown, enabled, now, &mut data);
        buffer.write(0, &data).ok()?;
        Some(action)
    };
    run().unwrap_or(HOLD)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn partial_requests_cannot_postpone_a_refresh_indefinitely() {
        let mut state = [0; STATE_WORDS];
        for now in [0, 2_000, 4_000, 6_000, 8_000, 10_000, 11_999] {
            let flags = refresh(SAME | ACCEPTED, 7, 15, 15, now, &mut state);
            assert_eq!(flags & PAUSE, 0);
            assert_eq!(flags & DEFER != 0, now >= 4_000);
            assert_eq!(refresh(DUE, 0, 15, 15, now, &mut state), 0);
        }
        assert_eq!(refresh(DUE, 0, 15, 15, 12_000, &mut state), 7);
        assert_eq!(refresh(DUE, 0, 15, 15, 12_001, &mut state), 0);
    }

    #[test]
    fn disable_requires_a_second_periodic_sample_one_second_later() {
        let mut state = [0; STATE_WORDS];
        assert_eq!(refresh(PERIODIC, 0, 7, 7, 0, &mut state), HOLD);
        assert_eq!(refresh(PERIODIC, 0, 7, 7, 999, &mut state), HOLD);
        assert_eq!(refresh(ENABLE_ONLY, 0, 7, 7, 1_000, &mut state), HOLD);
        assert_eq!(refresh(PERIODIC, 0, 7, 7, 1_000, &mut state), 0);
        assert_eq!(refresh(ENABLE_ONLY, 4, 7, 1, 1_001, &mut state), 5);
        assert_eq!(refresh(PERIODIC, 5, 7, 5, 1_002, &mut state), OBSERVE);
    }
}
