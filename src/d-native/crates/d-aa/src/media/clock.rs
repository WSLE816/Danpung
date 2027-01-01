// SPDX-License-Identifier: GPL-3.0-or-later
//! Correlate timestamps across two clocks. No phone or HU epoch is assumed.
//! Video input is re-stamped by the OEM; the output timestamp is only a key.
use super::wire::Options;

#[derive(Clone, Copy)]
pub(super) struct Video {
    pub(super) codec: usize,
    pub(super) local: i64,
    pub(super) remote: i64,
    pub(super) at: i64,
    waited: i32,
}
impl Video {
    pub(super) fn new(codec: usize, local: i64, remote: i64, at: i64) -> Self {
        Self {
            codec,
            local,
            remote,
            at,
            waited: 0,
        }
    }
}
const VACANT: Video = Video {
    codec: 0,
    local: 0,
    remote: 0,
    at: 0,
    waited: 0,
};

#[derive(Default)]
pub(super) struct Counters {
    pub(super) audio: i32,
    pub(super) video: i32,
    pub(super) paired: i32,
    pub(super) paced: i32,
    pub(super) missing: i32,
    pub(super) latency: i32,
    pub(super) error: i32,
    pub(super) wait: i32,
    pub(super) elapsed: i32,
    pub(super) completed: i32,
    pub(super) aborted: i32,
    pub(super) samples: i32,
    pub(super) input: i32,
    pub(super) output: i32,
    pub(super) late: i32,
    pub(super) limited: i32,
    // Extra counters are reported separately from the legacy release metrics.
    pub(super) depth: i32,
    pub(super) over: i32,
    pub(super) bad_lag: i32,
    pub(super) reset: i32,
    pub(super) gap: i32,
    pub(super) skew: i32,
    pub(super) starts: i32,
    pub(super) primed: i32,
    pub(super) cancelled: i32,
    pub(super) ahead: i32,
    pub(super) spent: i32,
    pub(super) max_hold: i32,
}
impl Counters {
    fn compare(&mut self, elapsed: i32) {
        self.samples = self.samples.saturating_add(1);
        self.input = self.input.saturating_add(self.error.saturating_abs());
        self.output = self
            .output
            .saturating_add(self.error.saturating_sub(elapsed).saturating_abs());
    }

    pub(super) const fn new() -> Self {
        Self {
            audio: 0,
            video: 0,
            paired: 0,
            paced: 0,
            missing: 0,
            latency: 0,
            error: 0,
            wait: 0,
            elapsed: 0,
            completed: 0,
            aborted: 0,
            samples: 0,
            input: 0,
            output: 0,
            late: 0,
            limited: 0,
            depth: -1,
            over: 0,
            bad_lag: 0,
            reset: 0,
            gap: 0,
            skew: 0,
            starts: 0,
            primed: 0,
            cancelled: 0,
            ahead: 0,
            spent: 0,
            max_hold: 0,
        }
    }
}

// The 48 kHz stereo PCM media service is separate from the 16 kHz
// guidance sinks. IBFramesReady() reports frames still in the local queue,
// whereas latency_ex() also includes downstream output latency.
#[derive(Clone, Copy)]
pub(super) struct Fill {
    queued: i32,
    block: i32,
}
impl Fill {
    pub(super) fn measured(service: u8, frames: i32, bytes: u32) -> Option<Self> {
        if !(1..=24_000).contains(&frames) {
            return None;
        }
        let samples = match service {
            super::PCM if (384..=19_200).contains(&bytes) && bytes & 3 == 0 => bytes / 4,
            super::AAC => 1024,
            _ => return None,
        };
        Some(Self {
            queued: frames / 48,
            block: samples.div_ceil(48) as i32,
        })
    }
}

#[derive(Default)]
struct Input {
    codec: usize,
    local: i64,
    at: i64,
    remote: i64,
    held: i32,
    backlog_us: i32,
    stable: u8,
    skew: i32,
}
impl Input {
    fn unlock(&mut self) {
        self.stable = 0;
        self.skew = 0;
        self.held = 0;
    }

    const EMPTY: Self = Self {
        codec: 0,
        local: 0,
        at: 0,
        remote: 0,
        held: 0,
        backlog_us: 0,
        stable: 0,
        skew: 0,
    };
}

// At most 500 ms of scheduling at 60 fps, plus one frame per worker.
const VIDEO_SLOTS: usize = 32;
const _: () = assert!(VIDEO_SLOTS.is_power_of_two() && VIDEO_SLOTS <= 256);
const VIDEO_MASK: u8 = (VIDEO_SLOTS - 1) as u8;

pub(super) struct Sync {
    input: Input,
    map: [Video; VIDEO_SLOTS],
    write: u8,
    decoder: usize,
    audio_end: i64,
    last: i64,
    submitted: i64,
    sound: i64,
    phase_us: i32,
    scale: i8,
    stable: u8,
    picture: i64,
    shown: i64,
    held: i32,
}
impl Sync {
    pub(super) const fn new() -> Self {
        Self {
            input: Input::EMPTY,
            map: [VACANT; VIDEO_SLOTS],
            write: 0,
            decoder: 0,
            audio_end: 0,
            last: 0,
            submitted: 0,
            sound: 0,
            phase_us: 0,
            scale: 0,
            stable: 0,
            picture: 0,
            shown: 0,
            held: 0,
        }
    }

    pub(super) fn clear(&mut self) {
        self.input = Input::EMPTY;
        self.invalidate_timing();
    }

    // Drop the phase, wait and decoder keys on a lost clock or veto.
    // A continuous video stream can still be backed up. Keep only the
    // timing that restricts future waits, never authority for a new wait.
    pub(super) fn invalidate_timing(&mut self) {
        self.phase_us = 0;
        self.last = 0;
        self.audio_end = 0;
        self.stable = 0;
        self.clear_pictures();
    }

    fn clear_pictures(&mut self) {
        #[cfg(target_os = "android")]
        super::arm::interrupt();
        self.input.unlock();
        self.decoder = 0;
        self.picture = 0;
        self.held = 0;
        for frame in &mut self.map {
            frame.codec = 0;
        }
    }

    pub(super) fn enqueue(&mut self, codec: usize, local: i64, remote: i64, now: i64) {
        if codec == 0 || local <= 0 || remote <= 0 {
            return;
        }
        if codec != self.decoder {
            if self.decoder != 0 {
                self.input = Input::EMPTY;
                self.clear_pictures();
            }
            self.decoder = codec;
        }
        // A coarse or repeated decoder timestamp cannot safely identify either frame.
        for frame in &mut self.map {
            if frame.codec == codec && frame.local == local {
                frame.remote = 0;
                return;
            }
        }
        if let Some(slot) = self.map.get_mut(self.write as usize) {
            *slot = Video {
                codec,
                local,
                remote,
                at: now,
                waited: if self.input.codec == codec
                    && self.input.local == local
                    && self.input.remote == remote
                {
                    self.input.held
                } else {
                    0
                },
            };
        }
        self.write = self.write.wrapping_add(1) & VIDEO_MASK;
    }

    // The two streams must advance in the same units. Reject discontinuities
    // instead of ever interpreting a seek as a reason to hold up the display.
    fn micros(&self, delta: i64) -> i32 {
        // Saturation is outside the accepted window even in nanoseconds.
        // Use only 32-bit divisions on KitKat.
        let delta = delta.clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32;
        match self.scale {
            1 => delta,
            2 => delta / 1000,
            _ => delta.saturating_mul(1000),
        }
    }

    fn ms(&self, delta: i64) -> i32 {
        self.micros(delta).saturating_add(500) / 1000
    }

    #[cfg(test)]
    pub(super) fn audio(
        &mut self,
        pts: i64,
        at: i64,
        latency: i32,
        opt: &Options,
        c: &mut Counters,
    ) {
        self.observe(pts, at, latency, None, opt, c);
    }

    pub(super) fn observe(
        &mut self,
        pts: i64,
        at: i64,
        latency: i32,
        fill: Option<Fill>,
        opt: &Options,
        c: &mut Counters,
    ) {
        c.audio = c.audio.saturating_add(1);
        c.depth = fill.map_or(-1, |v| v.queued);
        // A limit for queued media is not an upper bound on the entire
        // audio path. Accept an over-limit total only with independent
        // proof of a plausible queue and one in-flight block, never from
        // a constant lag or an absent / drained / malformed track.
        let over = opt.limit > 0 && latency > opt.limit;
        if pts <= 0
            || !(0..=500).contains(&latency)
            || over
                && !fill.is_some_and(|v| {
                    v.queued > 0
                        && v.queued <= opt.limit.saturating_add(v.block)
                        && (-8..=200).contains(&latency.saturating_sub(v.queued))
                        && latency <= opt.limit.saturating_add(200)
                })
            || opt.audio_max > 0 && latency > opt.audio_max
        {
            c.bad_lag = c.bad_lag.saturating_add(1);
            self.invalidate_timing();
            return;
        }
        if over {
            c.over = c.over.saturating_add(1);
        }
        c.latency = latency;
        let estimate = at.saturating_add(i64::from(latency));
        let delta = pts.saturating_sub(self.last);
        let gap = at.saturating_sub(self.submitted);
        // Typical PCM and AAC frame spacings are 5..50 ms. Classify
        // independently of how long either phone has been running.
        let scale = match delta {
            2..=100 => 0,
            2_000..=100_000 => 1,
            2_000_000..=100_000_000 => 2,
            _ => -1,
        };
        if self.last == 0 || !(0..=180).contains(&gap) || scale < 0 || scale != self.scale {
            // A queued image may belong to the old track or a pre-seek
            // timeline. Re-lock from fresh observations on both streams.
            if self.last != 0 {
                c.reset = c.reset.saturating_add(1);
                self.invalidate_timing();
            }
            self.scale = scale;
            self.sound = estimate;
            self.phase_us = 0;
        } else {
            // AAC clocks advance by 1024 samples. Carry the fraction of a
            // millisecond across writes instead of losing it on every packet.
            let step = self.micros(delta).saturating_add(self.phase_us);
            let delta_ms = estimate.saturating_sub(self.sound).clamp(-4096, 4096) as i32;
            let error = delta_ms.saturating_mul(1000).saturating_sub(step);
            if error.unsigned_abs() > 45_000 {
                c.reset = c.reset.saturating_add(1);
                self.invalidate_timing();
                self.sound = estimate;
            } else {
                self.stable = self.stable.saturating_add(1);
                let weight = opt.weight.clamp(1, 8) as i32;
                let correction = error.checked_div(weight).unwrap_or(0);
                let step = step.saturating_add(correction);
                self.sound = self.sound.saturating_add(i64::from(step / 1000));
                self.phase_us = step % 1000;
            }
        }
        // latency_ex describes the queued samples just before this
        // write. The next block may be late, e.g. after pausing or seeking.
        // Never extend the estimated clock over an empty output queue.
        let frame = self.ms(delta).clamp(2, 100);
        let frame = fill.map_or(frame, |v| frame.min(v.block));
        self.audio_end = estimate.saturating_add(i64::from(frame)).saturating_add(5);
        self.last = pts;
        self.submitted = at;
    }

    // The phone's sync offset and media timestamps refer to one source
    // clock. Larger errors can be measured without issuing a large sleep.
    fn error_at(&self, remote: i64, at: i64, opt: &Options) -> Option<i32> {
        let diff = self.micros(remote.saturating_sub(self.last));
        if diff.unsigned_abs() > 1_250_000 {
            return None;
        }
        let dt = self.sound.saturating_sub(at).clamp(-4096, 4096) as i32;
        let us = dt
            .saturating_add(opt.offset)
            .saturating_mul(1000)
            .saturating_add(self.phase_us)
            .saturating_add(diff);
        let skew = us.saturating_add(if us >= 0 { 500 } else { -500 }) / 1000;
        (skew.unsigned_abs() <= 1500).then_some(skew)
    }

    // For long, consistent audio delays, regulate admission to the decoder.
    // The OEM ACKs input on its separate receiver thread before reaching this
    // worker. Let the renderer keep its own smaller timing window, accounting
    // for both in the phone's total video delay budget.
    pub(super) fn input_wait(
        &mut self,
        frame: Video,
        opt: &Options,
        display: &Options,
        c: &mut Counters,
    ) -> i32 {
        let Video {
            codec,
            local,
            remote,
            at,
            ..
        } = frame;
        let window = display.max.clamp(0, 100);
        if !opt.sync || display.timing != Some(true) || window == 0 || opt.video_max <= window {
            self.input = Input::EMPTY;
            return 0;
        }
        if codec == 0 || remote <= 0 || local <= 0 {
            self.input.unlock();
            return 0;
        }
        // An isolated duplicate or outlier must not erase the time the
        // decoder has already spent waiting. Track a continuous picture
        // stream across short audio faults, but drop the lock immediately.
        let prev = &self.input;
        let delta = remote.saturating_sub(prev.remote);
        let elapsed = at.saturating_sub(prev.at);
        let step = match delta {
            1..=200 => (delta as i32).saturating_mul(1000),
            1_000..=200_000 => delta as i32,
            1_000_000..=200_000_000 => (delta as i32) / 1000,
            _ => 0,
        };
        let adjoining = prev.codec == codec && (0..=250).contains(&elapsed);
        // A sudden forward timestamp must not synthesize a burst of
        // spare capacity at the expense of queued frames.
        if adjoining
            && (local <= prev.local
                || step == 0
                || (prev.stable >= 4
                    && step > (elapsed as i32).saturating_mul(1000).saturating_add(45_000))
                || (self.stable >= 4 && step != self.micros(delta)))
        {
            self.input.unlock();
            return 0;
        }
        let old = core::mem::replace(
            &mut self.input,
            Input {
                codec,
                local,
                remote,
                at,
                ..Input::EMPTY
            },
        );
        if !adjoining {
            return 0;
        }
        let advance = (elapsed as i32).saturating_mul(1000).saturating_sub(step);
        let added = old.backlog_us.saturating_add(advance).max(0);
        self.input.backlog_us = added;
        if self.decoder != codec
            || self.last == 0
            || self.stable < 4
            || at > self.audio_end
            || !(0..=160).contains(&at.saturating_sub(self.submitted))
        {
            return 0;
        }
        let Some(skew) = self.error_at(remote, at, opt) else {
            c.gap = c.gap.saturating_add(1);
            return 0;
        };
        c.ahead = skew;
        self.input.skew = skew;
        let drift = skew.saturating_sub(old.skew).saturating_add(advance / 1000);
        if drift.unsigned_abs() > 45 {
            return 0;
        }
        self.input.stable = old.stable.saturating_add(1);
        if self.input.stable < 4 || skew <= window || old.skew <= 0 {
            return 0;
        }
        // Increases consume the budget immediately. Confirm spare time
        // with a second sample before spending it. One plausible but
        // premature video timestamp may be followed by a correction.
        let confirmed = added.max(old.backlog_us);
        let total = opt.video_max.min(500);
        let left = total
            .saturating_sub(window)
            .saturating_sub(confirmed.saturating_add(999) / 1000);
        let steady = old.held.saturating_sub(advance / 1000).max(0);
        let queued = self.audio_end.saturating_sub(at).clamp(0, 100) as i32;
        let wait = skew
            .saturating_sub(window)
            .min(steady.saturating_add(6))
            .min(window)
            .min(left)
            .min(queued)
            .max(0);
        if wait > 0 {
            c.starts = c.starts.saturating_add(1);
        }
        wait
    }

    pub(super) fn input_applied(&mut self, c: &mut Counters, elapsed: i32, ok: bool) {
        if !ok || !(1..=500).contains(&elapsed) {
            c.cancelled = c.cancelled.saturating_add(1);
            self.input.held = 0;
            return;
        }
        c.primed = c.primed.saturating_add(1);
        c.spent = c.spent.saturating_add(elapsed);
        self.input.held = elapsed.min(100);
        c.max_hold = c
            .max_hold
            .max((self.input.backlog_us.saturating_add(999) / 1000).saturating_add(elapsed));
    }

    /// A request is not proof of a completed wait. Ignore interrupted
    /// observations when comparing release errors and forget their phase.
    pub(super) fn applied(&mut self, c: &mut Counters, elapsed: i32, ok: bool) {
        c.elapsed = elapsed;
        if ok && elapsed >= c.wait && c.wait > 0 {
            self.held = elapsed.min(100);
            c.completed = c.completed.saturating_add(1);
            c.compare(elapsed);
        } else {
            self.held = 0;
            c.aborted = c.aborted.saturating_add(1);
        }
    }

    pub(super) fn release(
        &mut self,
        codec: usize,
        local: i64,
        at: i64,
        opt: &Options,
        display: &Options,
        c: &mut Counters,
    ) -> i32 {
        c.video = c.video.saturating_add(1);
        let held = core::mem::take(&mut self.held);
        c.wait = 0;
        c.elapsed = 0;
        let Some(found) = self
            .map
            .iter_mut()
            .find(|v| v.codec == codec && v.local == local && codec != 0)
        else {
            c.missing = c.missing.saturating_add(1);
            return 0;
        };
        let frame = core::mem::replace(found, VACANT);
        let age = at.saturating_sub(frame.at);
        let audio_age = at.saturating_sub(self.submitted);
        if frame.remote <= 0
            || !(0..=500).contains(&age)
            || !(0..=160).contains(&audio_age)
            || self.last == 0
            || self.stable < 3
            || !opt.sync
        {
            return 0;
        }
        if at > self.audio_end {
            self.invalidate_timing();
            return 0;
        }
        let prev = self.picture;
        let previous_time = self.shown;
        self.picture = frame.remote;
        self.shown = at;
        if prev == 0
            || !(1..=200).contains(&self.ms(frame.remote.saturating_sub(prev)))
            || !(0..=250).contains(&at.saturating_sub(previous_time))
        {
            return 0;
        }
        let Some(skew) = self.error_at(frame.remote, at, opt) else {
            c.gap = c.gap.saturating_add(1);
            return 0;
        };
        c.paired = c.paired.saturating_add(1);
        c.error = skew;
        c.skew = skew;
        // Only a picture ahead of sound can be helped by holding a frame.
        // Late pictures go straight to the stock renderer. Never drop audio,
        // delay navigation, or write a synthesized timestamp into the codec.
        let tolerance = opt.tolerance.clamp(5, 100);
        if c.error <= 0 || (held == 0 && c.error <= tolerance) {
            if c.error < tolerance.saturating_neg() {
                c.late = c.late.saturating_add(1);
            }
            c.compare(0);
            return 0;
        }
        let mut cap = 100;
        if opt.video_max > 0 {
            cap = cap.min(opt.video_max);
        }
        if opt.limit > 0 {
            cap = cap.min(opt.limit);
        }
        if display.timing == Some(true) && display.max > 0 {
            cap = cap.min(display.max);
        }
        // A fixed sleep per picture can never remove a skew larger than
        // a whole frame. Track the previous presentation deadline instead.
        // Allow up to 8 ms of additional drift correction per frame and
        // avoid alternating waits at frame rates above 50 fps.
        let spacing = self.ms(frame.remote.saturating_sub(prev));
        let elapsed = at.saturating_sub(previous_time) as i32;
        let steady = held.saturating_add(spacing).saturating_sub(elapsed).max(0);
        // The player can pause without a STOP packet between two writes.
        // A future block cannot justify holding the current picture.
        let queued = self.audio_end.saturating_sub(at).clamp(0, 100) as i32;
        // Upstream queueing and rendering share a per-frame sleep ceiling.
        let remaining = 100i32.saturating_sub(frame.waited).max(0);
        let budget = cap
            .saturating_sub(age as i32)
            .clamp(0, queued)
            .min(remaining);
        if c.error > budget {
            c.limited = c.limited.saturating_add(1);
        }
        c.wait = c.error.min(steady.saturating_add(8)).min(budget);
        self.held = c.wait;
        if c.wait > 0 {
            c.paced = c.paced.saturating_add(1);
            c.elapsed = -1;
        } else {
            c.compare(0);
        }
        c.wait
    }
}
