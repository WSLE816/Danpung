// SPDX-License-Identifier: GPL-3.0-or-later
//! Wheel integration for GPM and DiPO. One frame per confirmed manoeuvre,
//! owned by the caller. No process-global clock or route state.
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{JniEnv, JniLocalFrameGuard};

pub(super) const WORDS: usize = 24;
const INVALID: i32 = -2; // -1 is a valid instruction to display the phone fix

pub(super) unsafe extern "system" fn native_tunnel_motion(
    env: JniEnv,
    _: *mut c_void,
    frame: *mut c_void,
    op: i32,
    value: i32,
    at: i64,
    now: i64,
) -> i32 {
    // SAFETY: the registered JNI signature supplies an int[] on this thread.
    let Ok((_guard, array)) = (unsafe { JniLocalFrameGuard::with_words(&env, frame) }) else {
        return INVALID;
    };
    if array.length() != WORDS as i32 {
        return INVALID;
    }
    let mut storage = [MaybeUninit::uninit(); WORDS];
    let Ok(words) = array.read(0, &mut storage) else {
        return INVALID;
    };
    let Some(result) = update(words, op, value, at, now) else {
        return INVALID;
    };
    if array.write(0, words).is_err() {
        return INVALID;
    }
    result
}

const PHONE: i32 = 0;
const DRIVE: i32 = 1;
const STOP: i32 = 2;
const EXIT: i32 = 3;
const REJOIN: i32 = 4;
const MISSING: i32 = 5;
const PASSAGE: i32 = 6;
const CLOCK: i32 = 7;
const OUTSIDE: i32 = 8;
const CANCEL: i32 = 9;
const SPEED_MS: i64 = 1_000;
const SCALE: i32 = 7_200; // (previous km/h + current km/h) * ms per metre

#[derive(Default)]
pub(super) struct Motion {
    left: i32,
    speed: i32,
    raw: i32,
    travelled: i32,
    reason: i32,
    reference: i32,
    fraction: i32,
    candidate: i32,
    candidate_travel: i32,
    paired: i32,
    estimated: bool,
    start: i64,
    sample_at: i64,
    changed_at: i64,
    exit_at: i64,
    candidate_at: i64,
    good_at: i64,
}

fn timestamp(low: i32, high: i32) -> i64 {
    i64::from(low as u32) | (i64::from(high) << 32)
}

impl Motion {
    fn new(meters: i32, at: i64) -> Self {
        Self {
            left: meters,
            raw: meters,
            reference: meters,
            speed: -1,
            start: at,
            changed_at: at,
            good_at: at,
            sample_at: -1,
            exit_at: -1,
            candidate_at: -1,
            ..Self::default()
        }
    }

    // Wire version 1. Java reads the first five integers and the sign of exit_at.
    // Do not expose struct layout, native byte order or pointers to either app.
    pub(super) fn read(words: &[i32; WORDS]) -> Option<Self> {
        let &[left, speed, raw, travelled, reason, reference, fraction, candidate, candidate_travel, paired, estimated, version, ..] =
            words;
        if version != 1
            || !(-1..511).contains(&speed)
            || !(0..SCALE).contains(&fraction)
            || !(0..=1).contains(&estimated)
            || !(PHONE..=CANCEL).contains(&reason)
            || !(1..=1_000_000).contains(&raw)
            || travelled < 0
        {
            return None;
        }
        Some(Self {
            left,
            speed,
            raw,
            travelled,
            reason,
            reference,
            fraction,
            candidate,
            candidate_travel,
            paired,
            estimated: estimated != 0,
            start: timestamp(words[12], words[13]),
            sample_at: timestamp(words[14], words[15]),
            changed_at: timestamp(words[16], words[17]),
            exit_at: timestamp(words[18], words[19]),
            candidate_at: timestamp(words[20], words[21]),
            good_at: timestamp(words[22], words[23]),
        })
    }

    pub(super) fn write(&self, words: &mut [i32; WORDS]) {
        *words = [
            self.left,
            self.speed,
            self.raw,
            self.travelled,
            self.reason,
            self.reference,
            self.fraction,
            self.candidate,
            self.candidate_travel,
            self.paired,
            i32::from(self.estimated),
            1,
            self.start as i32,
            (self.start >> 32) as i32,
            self.sample_at as i32,
            (self.sample_at >> 32) as i32,
            self.changed_at as i32,
            (self.changed_at >> 32) as i32,
            self.exit_at as i32,
            (self.exit_at >> 32) as i32,
            self.candidate_at as i32,
            (self.candidate_at >> 32) as i32,
            self.good_at as i32,
            (self.good_at >> 32) as i32,
        ];
    }

    fn inside(&self) -> bool {
        self.exit_at < 0
    }
    fn terminal(&self) -> bool {
        self.reason >= MISSING
    }

    // The sampler replays a short ring. Never bridge an invalid sample or
    // extrapolate wheel speed across an interruption longer than a second.
    pub(super) fn sample(&mut self, at: i64, kmh: i32) {
        if at < self.start || at <= self.sample_at || self.terminal() {
            return;
        }
        let previous = self.sample_at;
        let before = self.speed;
        self.sample_at = at;
        self.speed = if (0..511).contains(&kmh) { kmh } else { -1 };
        if at.saturating_sub(self.good_at) > SPEED_MS {
            self.reason = MISSING;
            return;
        }
        if self.speed < 0 {
            return;
        }
        self.good_at = at;
        if previous < 0 || before < 0 {
            return;
        }
        let dt = at.saturating_sub(previous).min(SPEED_MS) as i32;
        let sum = before
            .saturating_add(self.speed)
            .saturating_mul(dt)
            .saturating_add(self.fraction);
        let advance = sum / SCALE;
        self.fraction = sum % SCALE;
        self.travelled = self.travelled.saturating_add(advance);
        self.reference = self.reference.saturating_sub(advance);
        self.left = self.left.saturating_sub(advance);
        // Remove a small earlier phone offset only while the car moves.
        if self.estimated && self.inside() && advance > 0 {
            self.left = self
                .left
                .saturating_add(self.reference.saturating_sub(self.left).signum());
        }
        if self.left <= 0 {
            self.reason = if self.inside() { PASSAGE } else { OUTSIDE };
        }
    }

    fn edge(&mut self, exit: i64) {
        if self.exit_at == exit || self.terminal() {
            return;
        }
        if self.paired > 0 {
            self.reference = self.left;
        }
        self.paired = 0;
        self.candidate_at = -1;
        self.exit_at = exit;
    }

    fn mode(&mut self, now: i64) -> i32 {
        if self.terminal() {
            return self.reason;
        }
        if now < self.start || now < self.sample_at || now < self.changed_at {
            self.reason = CLOCK;
            return CLOCK;
        }
        if now.saturating_sub(self.good_at) > SPEED_MS {
            self.reason = MISSING;
            return MISSING;
        }
        if self.speed < 0 {
            return MISSING;
        }
        if !self.inside() {
            return if self.paired > 0 { REJOIN } else { EXIT };
        }
        let allowance = if self.speed == 0 {
            0
        } else {
            3.max(self.speed / 3)
        };
        if self.raw.saturating_sub(self.left) > allowance {
            self.estimated = true;
        }
        if !self.estimated {
            PHONE
        } else if self.speed == 0 {
            STOP
        } else {
            DRIVE
        }
    }

    fn fix(&mut self, meters: i32, at: i64, now: i64) -> i32 {
        if meters <= 0 || self.terminal() || at < self.start || at > now {
            return -1;
        }
        if self.speed < 0 || now.saturating_sub(self.good_at) > SPEED_MS {
            self.reason = MISSING;
            return -1;
        }
        if meters == self.raw || at <= self.changed_at {
            return if self.estimated || !self.inside() {
                self.left
            } else {
                -1
            };
        }
        self.raw = meters;
        self.changed_at = at;
        if !self.inside() {
            return self.recover(meters, at);
        }
        let tolerance = 18.min(4u32.saturating_add(self.speed as u32 / 6));
        if meters.abs_diff(self.reference) > tolerance
            || meters.abs_diff(self.left) > tolerance
            || self.speed == 0 && meters != self.left
            || self.estimated && meters.abs_diff(self.left) > 3
        {
            self.estimated = true;
            return self.left;
        }
        self.left = meters;
        self.estimated = false;
        -1
    }

    // After the OEM exit, compare displacements of independent fixes. A
    // solitary jump must not rejoin the phone or count wheel travel twice.
    fn recover(&mut self, meters: i32, at: i64) -> i32 {
        if at < self.exit_at {
            return self.left;
        }
        if meters.abs_diff(self.left) > 3 || self.speed == 0 && meters != self.left {
            let error = self
                .candidate
                .saturating_sub(meters)
                .saturating_sub(self.travelled.saturating_sub(self.candidate_travel));
            let same = self.candidate_at >= 0
                && at > self.candidate_at
                && error.saturating_abs() <= 8i32.saturating_add(12.min(self.speed / 6));
            self.candidate_at = at;
            self.candidate = meters;
            self.candidate_travel = self.travelled;
            self.paired = if same && self.speed > 0 {
                self.paired.saturating_add(1)
            } else {
                0
            };
            if self.paired < 2 {
                return self.left;
            }
            if self.paired == 2 {
                self.left = self
                    .left
                    .saturating_add(meters.saturating_sub(self.left) / 2);
                return self.left;
            }
        }
        self.left = meters;
        self.reason = OUTSIDE;
        -1
    }

    // DAA decides the AA-only target. The owner can defer it while a
    // successor waits for a position. Do not retire the turn on that wait.
    fn approach(&mut self, target: i32, measured: i64, now: i64) -> i32 {
        let elapsed = now.saturating_sub(measured);
        if self.reason == CANCEL {
            return CANCEL;
        }
        if (0..SPEED_MS).contains(&elapsed) && self.speed < 0 {
            return PHONE;
        }
        if !(0..=600_000).contains(&elapsed) || self.mode(now) == MISSING {
            return CANCEL;
        }
        match target {
            -1 => PHONE,
            0 => PASSAGE,
            d if d > 0 && d == self.left => {
                if self.speed == 0 {
                    STOP
                } else {
                    DRIVE
                }
            }
            _ => CANCEL,
        }
    }

    // bit 0 advances the display clock, bit 1 requests an actual write.
    fn paint(&self, mode: i32, published: i32, last: i64, now: i64) -> i32 {
        let due = now.saturating_sub(last) >= 500;
        if mode == PHONE {
            return i32::from(due);
        }
        if !matches!(mode, DRIVE | STOP) || self.left <= 0 {
            return 0;
        }
        let paint = self.left != published && (due || self.speed == 0);
        i32::from(due) | (i32::from(paint) << 1)
    }
}

#[inline(never)]
pub(super) fn update(words: &mut [i32], op: i32, value: i32, at: i64, now: i64) -> Option<i32> {
    let words: &mut [i32; WORDS] = words.try_into().ok()?;
    if op == 0 {
        if !(1..=1_000_000).contains(&value) || at < 0 {
            return None;
        }
        Motion::new(value, at).write(words);
        return Some(PHONE);
    }
    let mut motion = Motion::read(words)?;
    let result = match op {
        1 => {
            motion.sample(at, value);
            0
        }
        2 => {
            motion.edge(at);
            0
        }
        3 => motion.mode(now),
        4 if value <= 1_000_000 => motion.fix(value, at, now),
        5 => motion.approach(value, at, now),
        // MISSING can also be temporary while waiting for the next speed
        // sample. Suppress this paint but leave that sampling window open.
        6..=11 => return Some(motion.paint(op.saturating_sub(6), value, at, now)),
        _ => return None,
    };
    motion.write(words);
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fresh_frames_and_elapsed_clock() {
        let mut words = [0; WORDS];
        let t = 0xffff_ff00;
        assert_eq!(update(&mut words, 3, 0, t, t), None);
        assert_eq!(update(&mut words, 0, 100, t, t), Some(PHONE));
        assert_eq!(update(&mut words, 1, 72, t, t), Some(0));
        assert_eq!(update(&mut words, 1, 72, 0x1_0000_02e8, 0), Some(0));
        assert_eq!(update(&mut words, 3, 0, 0, 0x1_0000_02e8), Some(PHONE));
        assert_eq!(words[0], 80);
        assert_eq!(words[3], 20);
        assert_eq!(update(&mut words, 3, 0, 0, t), Some(CLOCK));
        assert_eq!(update(&mut words, 3, 0, 0, i64::MAX), Some(CLOCK));
        assert_eq!(update(&mut words, 0, 12, 1, 1), Some(PHONE));
        assert_eq!(words[3], 0);
        assert_eq!(update(&mut words, 1, 72, 1, 1), Some(0));
        assert_eq!(update(&mut words, 1, 72, 1_001, 1_001), Some(0));
        assert_eq!(update(&mut words, 3, 0, 0, 1_001), Some(PASSAGE));
    }

    #[test]
    fn speed_gap_and_display_cadence() {
        let mut motion = Motion::new(100, 0);
        motion.sample(0, 36);
        motion.sample(1_000, 36);
        assert_eq!(motion.mode(1_000), PHONE);
        assert_eq!(motion.paint(PHONE, 100, 0, 500), 1);
        motion.sample(1_500, 36);
        assert_eq!(motion.mode(1_500), DRIVE);
        assert_eq!(motion.paint(DRIVE, 100, 1_001, 1_500), 0);
        assert_eq!(motion.paint(DRIVE, 100, 1_000, 1_500), 3);
        motion.sample(1_750, -1);
        assert_eq!(motion.mode(1_750), MISSING);
        assert!(!motion.terminal());
        let mut words = [0; WORDS];
        motion.write(&mut words);
        assert_eq!(update(&mut words, 11, 85, 1_500, 1_750), Some(0));
        motion.sample(2_000, 0);
        assert_eq!(motion.mode(2_000), STOP);
        assert_eq!(motion.paint(STOP, 100, 1_750, 2_000), 2);
        assert_eq!(motion.paint(STOP, 85, 1_750, 2_000), 0);
        assert_eq!(motion.mode(3_001), MISSING);
        assert!(motion.terminal());
    }

    #[test]
    fn approaching_passage_waits_for_the_phone() {
        let mut motion = Motion::new(2, 0);
        assert_eq!(motion.approach(-2, 0, 999), PHONE);
        motion.sample(250, 18);
        motion.sample(750, 18);
        assert_eq!(motion.approach(-1, 0, 750), PHONE);
        assert_eq!(motion.approach(-1, 0, 1_750), PHONE);
        assert_eq!(motion.approach(0, 0, 2_000), PASSAGE);
        assert_eq!(motion.approach(-2, 0, 2_000), CANCEL);
    }
}
