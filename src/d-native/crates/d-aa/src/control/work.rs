// SPDX-License-Identifier: GPL-3.0-or-later
//! One worker turn for the oldest SET. The caller performs I/O and checks the
//! foreground and channel immediately before *each* requested write.

use super::{
    catalog::{Limits, Pair, ACTUATORS},
    plan::NO_POLICY,
    snapshot, stamp,
    state::{Sample, Words, MAX_AC_ON},
    time, READ_MS,
};
use core::{ffi::c_void, mem::MaybeUninit};
use d_climate_wire::dcc4::word as w;
use d_kitkat_rt::jni::{IntArray, JniEnv, JniLocalFrameGuard};

// Inputs: cached reading, result of a requested read, result of a write.
const CACHE: i32 = 0;
const READ_BACK: i32 = 1;
const ANSWER: i32 = 2;
// Lifecycle events cannot authorize writes. They retire the transient plan
// and validate the saved settings on readback, even after a channel change.
const OBSERVE: i32 = 3;
const COMPLETE: i32 = 4;
const DISCONNECT: i32 = 5;
// Negative results request one action. Nonnegative results end this SET and
// are the existing ev=9 diagnostic reasons (0 means confirmed success).
const READ: i32 = -1;
const WRITE: i32 = -2;
const WAIT: i32 = -3;
const DONE: i32 = 0;
const NO_READ: i32 = 6;
const NOT_SENT: i32 = 10;
const REFUSED: i32 = 11;
const UNCONFIRMED: i32 = 12;
const OTHER: i32 = 13;
const LIMIT: i32 = 14;

const IDLE: i32 = 0;
const CONFIRM: i32 = 1;
const FROM_CACHE: i32 = 2;
const FROM_READ: i32 = 3;
const POLL_MS: [i64; 8] = [62, 20, 23, 25, 35, 45, 120, 200];
const WRITE_GAP_MS: i64 = 100;
const SETTLE_MS: i64 = 500;
const CONFIRM_MS: i64 = 3_000;
const BUSY_MS: i64 = 2_600;
const BUSY_POLL_MS: i64 = 40;

struct Request {
    pair: Pair,
    target: i32,
    now: i64,
}

// The first eight words use the same layout as Sample::max_ac_plan.
// The last four belong to this worker, not the lifetime of one request.
const STATE_WORDS: usize = 22;
type State = [i32; STATE_WORDS];
#[derive(Default)]
struct Task {
    plan: [i32; 8],
    phase: i32,
    operations: i32,
    poll: i32,
    said: i32,
    delay: i32,
    busy: Option<i64>,
    confirm_at: Option<i64>,
    expected: i32,
    saved: i32,
    last_write: Option<i64>,
    // Acknowledged intermediate state during MAX OFF. A new explicit OFF
    // may use it only on exact readback within the confirmation window.
    restore_expected: i32,
}

impl Task {
    fn load(data: State) -> Option<Self> {
        let [op, arg, next, level, limit, before, after, slot, phase, operations, poll, _, _, b0, b1, c0, c1, expected, saved, w0, w1, restore_expected] =
            data;
        if !(IDLE..=FROM_READ).contains(&phase)
            || !(0..=3).contains(&operations)
            || !(0..=POLL_MS.len() as i32).contains(&poll)
        {
            return None;
        }
        Some(Self {
            plan: [op, arg, next, level, limit, before, after, slot],
            phase,
            operations,
            poll,
            said: 0,
            delay: 0,
            busy: time(b0, b1),
            confirm_at: time(c0, c1),
            expected,
            saved: if saved == 0 { -1 } else { saved },
            last_write: time(w0, w1),
            restore_expected,
        })
    }

    fn words(&self) -> State {
        let [op, arg, next, level, limit, before, after, slot] = self.plan;
        let [b0, b1] = stamp(self.busy);
        let [c0, c1] = stamp(self.confirm_at);
        let [w0, w1] = stamp(self.last_write);
        [
            op,
            arg,
            next,
            level,
            limit,
            before,
            after,
            slot,
            self.phase,
            self.operations,
            self.poll,
            self.said,
            self.delay,
            b0,
            b1,
            c0,
            c1,
            self.expected,
            self.saved,
            w0,
            w1,
            self.restore_expected,
        ]
    }

    fn forget_max(&mut self) {
        self.saved = -1;
        self.restore_expected = 0;
    }

    fn recent_partial(&self, now: i64) -> bool {
        self.restore_expected > 0
            && self
                .last_write
                .is_some_and(|at| (0..=CONFIRM_MS).contains(&now.saturating_sub(at)))
    }

    fn observe(&mut self, sample: Option<&Sample<'_>>, now: i64) {
        if self.saved < 0 {
            return;
        }
        let Some(actual) = sample.and_then(Sample::max_ac_state) else {
            self.forget_max();
            return;
        };
        if self.recent_partial(now) && actual == self.restore_expected {
            return;
        }
        if actual != MAX_AC_ON {
            self.forget_max();
        } else if !self.recent_partial(now) {
            self.restore_expected = 0;
        }
    }

    fn finish(&mut self, req: &Request, success: bool, disconnected: bool) {
        if !disconnected {
            if self.restore_expected != 0
                || req.pair == Pair::MaxAc && (!success || req.target == 0)
            {
                self.forget_max();
            }
        } else if self.restore_expected != 0 && !self.recent_partial(req.now) {
            self.forget_max();
        }
        // Always discard queued operations. The reconnect event itself
        // can neither execute a write nor shorten the last write interval.
        *self = Self {
            saved: self.saved,
            last_write: self.last_write,
            restore_expected: self.restore_expected,
            ..Self::default()
        };
    }

    fn wait(&mut self, ms: i64) -> i32 {
        self.delay = ms.clamp(0, READ_MS) as i32;
        WAIT
    }

    fn poll(&mut self, now: i64) -> i32 {
        if let Some(at) = self.confirm_at.filter(|&at| at > now) {
            // A change notice may trigger an early read. Keep the next poll.
            return self.wait(at.saturating_sub(now));
        }
        let delay = POLL_MS.get(self.poll as usize).copied().unwrap_or(200);
        self.poll = self.poll.saturating_add(1).min(POLL_MS.len() as i32);
        self.confirm_at = Some(now.saturating_add(delay));
        self.wait(delay)
    }

    fn prepare(&mut self, req: &Request, plan: [i32; 8], phase: i32) -> i32 {
        let [op, _, _, _, limit, ..] = plan;
        if op <= 0 {
            return NO_POLICY;
        }
        if self.operations >= limit {
            return LIMIT;
        }
        if req.pair == Pair::MaxAc && req.target == 1 && self.operations == 0 {
            // Store the first valid plan before waiting for a write slot.
            // A physical MAX button can reach the goal during that wait.
            self.saved = plan[5];
            self.restore_expected = 0;
        }
        if let Some(at) = self.last_write {
            let gap = req.now.saturating_sub(at);
            if gap < WRITE_GAP_MS {
                return self.wait(WRITE_GAP_MS.saturating_sub(gap));
            }
        }
        self.plan = plan;
        self.phase = phase;
        WRITE
    }

    fn inspect(&mut self, req: &Request, sample: &Sample<'_>, source: i32) -> i32 {
        let (why, [op, arg, next, level, limit]) = sample.inspection(req.pair, req.target);
        if source == CACHE && (why != 0 || level == req.target) {
            return READ;
        }
        if level == req.target {
            return DONE;
        }
        if source == ANSWER {
            // A status-2 reply permits one retry only when a cached comparison
            // was stale. A repeated refusal never causes a second retry.
            let [old_op, old_arg, _, old_level, ..] = self.plan;
            let changed = why == 0 && (op != old_op || arg != old_arg);
            if level < 0 || (level == old_level && !changed) {
                return NOT_SENT;
            }
        }
        if why != 0 {
            return why;
        }
        self.prepare(
            req,
            [op, arg, next, level, limit, -1, -1, req.pair as i32],
            if source == CACHE {
                FROM_CACHE
            } else {
                FROM_READ
            },
        )
    }

    fn reading(&mut self, req: &Request, sample: Option<&Sample<'_>>) -> i32 {
        if self.phase == CONFIRM {
            let [_, _, next, old, _, _, _, slot] = self.plan;
            let Some(pair) = Pair::from_slot(slot) else {
                return NO_POLICY;
            };
            let Some(at) = self.last_write else {
                return NO_POLICY;
            };
            let elapsed = req.now.saturating_sub(at);
            let seen = sample.map(|s| s.level(pair));
            if seen != Some(next) {
                // Fan feedback may cross intermediate levels after a
                // single MAX command. Only wait, never send another step
                // until the target itself is confirmed.
                let ramp = req.pair == Pair::MaxAc
                    && pair == Pair::Fan
                    && seen.is_some_and(|v| (old.min(next)..=old.max(next)).contains(&v));
                if !ramp && seen.is_some_and(|v| v != old) && elapsed >= SETTLE_MS {
                    return OTHER;
                }
                if elapsed >= CONFIRM_MS {
                    return UNCONFIRMED;
                }
                return self.poll(req.now);
            }
            self.phase = IDLE;
            self.poll = 0;
        }
        let Some(sample) = sample else {
            return NO_READ;
        };
        if req.pair != Pair::MaxAc {
            return self.inspect(req, sample, READ_BACK);
        }
        let expected = if self.operations != 0 {
            self.expected
        } else if req.target == 0 && self.restore_expected > 0 {
            if !self.recent_partial(req.now) {
                self.forget_max();
                return OTHER;
            }
            self.restore_expected
        } else {
            -1
        };
        match sample.max_ac_plan(req.target, self.saved, expected) {
            Ok([0, ..]) => DONE,
            Ok(plan) => self.prepare(req, plan, FROM_READ),
            Err(why) => why,
        }
    }

    fn answer(&mut self, req: &Request, reply: Option<&Sample<'_>>, failure: i32) -> i32 {
        if !matches!(self.phase, FROM_CACHE | FROM_READ) {
            return NO_POLICY;
        }
        let cached = self.phase == FROM_CACHE;
        self.phase = IDLE;
        // Only pre-dispatch failures prove that no command left. An I/O
        // error, malformed reply or queue timeout must enter confirmation.
        let (said, sent) = classify(reply.map(|s| s.words), failure);
        let busy = !sent && said == 104;
        if !busy || self.busy.is_none() {
            self.said = said;
        }
        if busy {
            let start = *self.busy.get_or_insert(req.now);
            if req.now.saturating_sub(start) < BUSY_MS {
                return self.wait(BUSY_POLL_MS);
            }
        }
        if !sent {
            if said != 2 {
                return REFUSED;
            }
            if cached {
                if let Some(sample) = reply {
                    return self.inspect(req, sample, ANSWER);
                }
            }
            return NOT_SENT;
        }
        if req.pair == Pair::MaxAc {
            let [_, _, _, _, _, before, after, _] = self.plan;
            self.saved = before;
            self.expected = after;
            self.restore_expected = if req.target == 0 && said == 1 && after != before {
                after
            } else {
                0
            };
        } else if self.restore_expected != 0 {
            self.forget_max();
        }
        self.operations = self.operations.saturating_add(1);
        self.busy = None;
        self.last_write = Some(req.now);
        self.phase = CONFIRM;
        self.poll = 0;
        self.confirm_at = None;
        self.poll(req.now)
    }
}

fn classify(reply: Option<&Words>, failure: i32) -> (i32, bool) {
    let Some(words) = reply else {
        let reason = if (10..=15).contains(&failure) {
            failure
        } else {
            13
        };
        return (reason.saturating_neg(), matches!(reason, 13..=15));
    };
    match words[w::STATUS] {
        1 => (1, true),
        2 => (2, false),
        status => {
            let reason = if (0..=15).contains(&words[1]) {
                words[1]
            } else {
                0
            };
            (
                100i32.wrapping_add(reason),
                !(status == 3 && matches!(reason, 4 | 6..=9)),
            )
        }
    }
}

pub(crate) unsafe extern "system" fn native_control_work(
    env: JniEnv,
    _: *mut c_void,
    stage: i32,
    pair: i32,
    target: i32,
    vent: i32,
    steps: i32,
    now: i64,
    sampled: i64,
    reply: *mut c_void,
    failure: i32,
    state: *mut c_void,
) -> i32 {
    let run = || {
        let pair = Pair::from_slot(pair)?;
        if (pair as usize >= ACTUATORS.len() && pair != Pair::MaxAc) || target < 0 || now < 0 {
            return None;
        }
        // SAFETY: both int[] references are borrowed only on this JNI thread.
        let (_frame, buffer) = unsafe { JniLocalFrameGuard::with_words(&env, state) }.ok()?;
        let mut scratch = [MaybeUninit::uninit(); STATE_WORDS];
        if buffer.length() as usize != scratch.len() {
            return None;
        }
        let mut task = Task::load(buffer.read(0, &mut scratch).ok()?.try_into().ok()?)?;
        let req = Request { pair, target, now };
        if stage == CACHE
            && (task.phase == CONFIRM
                || pair == Pair::MaxAc
                || now.saturating_sub(sampled) > READ_MS
                || reply.is_null())
        {
            return Some(READ);
        }
        let mut failure = failure;
        let data = if reply.is_null() {
            None
        } else {
            // SAFETY: this is the non-null DCC4 int[] from the same frame.
            let input = unsafe { IntArray::open(&env, reply) }.ok()?;
            if input.length() != d_climate_wire::dcc4::REPLY_WORDS as i32 {
                failure = 15;
                None
            } else {
                Some(snapshot::words(&input)?)
            }
        };
        let sample = data.as_ref().map(|words| Sample {
            words,
            limits: Limits { vent, steps },
        });
        let usable = sample
            .as_ref()
            .filter(|s| (0..=2).contains(&s.words[w::STATUS]));
        let result = match stage {
            CACHE => usable.map_or(READ, |s| task.inspect(&req, s, CACHE)),
            READ_BACK => task.reading(&req, usable),
            ANSWER => task.answer(&req, sample.as_ref(), failure),
            OBSERVE => {
                if failure & (1 << Pair::MaxAc as i32) == 0 {
                    task.observe(usable, now);
                }
                DONE
            }
            COMPLETE | DISCONNECT => {
                task.finish(&req, failure == 0, stage == DISCONNECT);
                DONE
            }
            _ => return None,
        };
        buffer.write(0, &task.words()).ok()?;
        Some(result)
    };
    run().unwrap_or(NO_POLICY)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_definite_pre_dispatch_errors_skip_confirmation() {
        let mut reply = [0; d_climate_wire::dcc4::REPLY_WORDS];
        reply[w::STATUS] = 3;
        for reason in 0..=15 {
            reply[1] = reason;
            let (log, confirm) = classify(Some(&reply), 0);
            assert_eq!(log, 100i32.wrapping_add(reason));
            assert_eq!(confirm, ![4, 6, 7, 8, 9].contains(&reason));
        }
        reply[1] = 104;
        assert_eq!(classify(Some(&reply), 0), (100, true));
        assert_eq!(classify(None, 0), (-13, true));
        assert_eq!(classify(None, 11), (-11, false));
        assert_eq!(classify(None, 15), (-15, true));
    }

    #[test]
    fn max_fan_progress_is_wait_only_and_bounded() {
        let req = |now| Request {
            pair: Pair::MaxAc,
            target: 1,
            now,
        };
        let mut task = Task {
            plan: [22, 0x308, 8, 3, 3, 3, 56, Pair::Fan as i32],
            last_write: Some(5000),
            phase: CONFIRM,
            operations: 3,
            ..Task::default()
        };
        let mut data = [0; d_climate_wire::dcc4::REPLY_WORDS];
        for (now, fan, expected) in [
            (5500, 4, WAIT),
            (6000, 5, WAIT),
            (6400, 6, WAIT),
            (7000, 7, WAIT),
            (8000, 7, UNCONFIRMED),
            (8010, 2, OTHER),
        ] {
            data[w::FAN] = fan;
            let s = Sample {
                words: &data,
                limits: Limits { vent: 0, steps: 0 },
            };
            assert_eq!(task.reading(&req(now), Some(&s)), expected);
            assert_eq!(task.operations, 3);
        }
    }

    #[test]
    fn close_discards_work_even_when_the_restore_context_survives() {
        let req = Request {
            pair: Pair::MaxAc,
            target: 0,
            now: 2000,
        };
        let mut task = Task {
            phase: CONFIRM,
            operations: 1,
            expected: 24,
            saved: 3,
            last_write: Some(1900),
            restore_expected: 24,
            ..Task::default()
        };
        task.finish(&req, false, true);
        assert_eq!(task.plan, [0; 8]);
        assert_eq!((task.phase, task.operations, task.saved), (IDLE, 0, 3));
        assert!(!task.recent_partial(1899));
        assert!(task.recent_partial(4900));
        assert!(!task.recent_partial(4901));
        task.observe(None, 2200);
        assert_eq!((task.saved, task.restore_expected), (-1, 0));
        assert_eq!(task.last_write, Some(1900));
    }

    #[test]
    fn written_command_must_not_be_resent_on_read_failure() -> Result<(), &'static str> {
        let mut task = Task::load([0; STATE_WORDS]).ok_or("initial state")?;
        let mut req = Request {
            pair: Pair::Fan,
            target: 4,
            now: 4_294_967_270,
        };
        let plan = [22, 0x304, 4, 3, 3, -1, -1, Pair::Fan as i32];
        assert_eq!(task.prepare(&req, plan, FROM_READ), WRITE);
        assert_eq!(task.answer(&req, None, 13), WAIT);
        assert_eq!((task.operations, task.delay), (1, 62));
        let mut task = Task::load(task.words()).ok_or("confirming")?;
        req.now = 4_294_967_310;
        assert_eq!(task.reading(&req, None), WAIT);
        assert_eq!(task.delay, 22);
        req.now = 4_294_967_332;
        assert_eq!(task.reading(&req, None), WAIT);
        assert_eq!(task.delay, 20);
        req.now = 4_294_970_270;
        assert_eq!(task.reading(&req, None), UNCONFIRMED);
        assert_eq!(task.operations, 1);
        Ok(())
    }
}
