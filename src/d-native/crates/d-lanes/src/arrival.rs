// SPDX-License-Identifier: GPL-3.0-or-later
//! Hand over a *confirmed final* AA or CP step. Distance on the display
//! and evidence of physical progress are different quantities. Never use
//! the rounded display as proof of passage, or credit a gap in samples.
use super::{motion, standard};
use d_kitkat_rt::{numeric_fields, numeric_line::Line, record, words::Record};

// F2 single-step outputs from the last approach, arrival or clear.
// No resend timer or previous lane state is involved.
pub(super) fn turn_list(symbol: i32) -> Option<([u8; 5], i32)> {
    match symbol {
        0 => Some(([0xf2, 0, 0, 0, 0], 2)),
        3 | 112..=114 => Some(([0xf2, 1, symbol as u8, 0, 0], 5)),
        _ => None,
    }
}

const START: i32 = 40;
const ADVANCE: i32 = 41;
const HOLD: i32 = 42;
const PAINT: i32 = 43;
const STOCK: i32 = 45;
const CAPTURE: i32 = 46;
const PAINTED: i32 = 47;
const TRACE: i32 = 48;
const POLL: i32 = 49;
const WAIT_MS: i32 = 100;
const SAMPLE: i32 = 101;
const ABANDON: i32 = 102;
const FINAL: i32 = 256;
const M: i32 = 3600;
const ZERO_MS: i64 = 3000;
const GAP_MS: i64 = 500;
pub(super) const LATE_MS: i64 = 1500;
pub(super) const LIMIT_MS: i64 = 15_000;
pub(super) const SHOW_MS: i64 = 3000;
const CRAWL_MS: i64 = 60_000;

record!(Trip {
    begin: i64,
    last: i64,
    sent_at: i64,
    step: i32,
    moved_at: i64,
    progress: i32,
    speed: i32,
    paused: i64,
    stopped_at: i64,
    stopped_ms: i32,
    parked: bool,
    painted: bool,
    shown: i64,
    last_main: i32,
});

struct Target {
    meters: i32,
    display: i32,
    initial: i32,
    round: bool,
}
impl Target {
    fn valid(&self) -> bool {
        (0..=60).contains(&self.meters) && (0..=self.meters).contains(&self.display)
    }
    fn main(&self, raw: i32) -> Option<i32> {
        if !self.round || raw <= 0 {
            return Some(raw);
        }
        let mut fmt = [(raw as f32).to_bits() as i32, 0, 1, 0];
        Some(if standard::distance(&mut fmt)? == 1 && fmt[2] != 0 {
            fmt[2]
        } else {
            raw
        })
    }
    fn total(&self) -> i32 {
        self.meters.wrapping_mul(M)
    }
}

impl Trip {
    fn new(now: i64, step: i32) -> Self {
        Self {
            begin: now,
            last: now,
            sent_at: now,
            step,
            moved_at: -1,
            shown: -1,
            last_main: -1,
            speed: -1,
            paused: -1,
            stopped_at: -1,
            ..Self::default()
        }
    }
    fn approaching(&self, now: i64) -> bool {
        let age = now.saturating_sub(self.begin);
        if now < self.last || age > CRAWL_MS {
            return false;
        }
        // After 15 s require a metre of measured travel, a live callback
        // chain and recent motion. Re-reading the last speed is not motion.
        if age > LIMIT_MS
            && (self.progress < M
                || self.moved_at < 0
                || now.saturating_sub(self.last) > GAP_MS
                || now.saturating_sub(self.moved_at) > ZERO_MS + 2 * GAP_MS)
        {
            return false;
        }
        self.paused < 0
            || now.saturating_sub(self.paused) < ZERO_MS
            || self.stopped_at >= 0 && now.saturating_sub(self.stopped_at) <= ZERO_MS + GAP_MS
    }
    fn schedule(&self, now: i64, projecting: bool, painted: bool) -> i32 {
        let age = now.saturating_sub(self.begin);
        if now < self.last {
            3
        } else if projecting {
            if !painted && age < LATE_MS {
                2
            } else {
                0
            }
        } else {
            i32::from((painted || age <= LATE_MS) && self.approaching(now))
        }
    }

    // 0 clears via the current owner's normal release. ABANDON leaves a
    // newer projection alone. A delay is never authority to paint a frame.
    fn poll(&self, now: i64, shown: i64, flags: i32) -> i32 {
        let stock = flags & 2 != 0;
        let projection = flags & 4 != 0;
        let valid = flags & 8 != 0;
        let ticket = self.schedule(now, projection, flags & 1 != 0);
        let sample = if stock {
            ticket == 1
        } else {
            self.approaching(now)
        };
        if stock && ticket == 3 {
            ABANDON
        } else if projection {
            if stock && ticket == 2 && valid {
                WAIT_MS
            } else {
                ABANDON
            }
        } else if !valid {
            0
        } else if shown >= 0 {
            delay(now, shown)
        } else if sample {
            SAMPLE
        } else {
            0
        }
    }

    fn advance(
        &mut self,
        target: &Target,
        now: i64,
        painted: bool,
        obs: motion::Observation,
    ) -> bool {
        if target.meters == 0 {
            return true;
        }
        let motion::Observation { kmh, zero, at } = obs;
        if kmh <= 0 {
            if self.paused < 0 {
                self.paused = now
            }
            if target.total().saturating_sub(self.progress) <= 10 * M
                && self.stopped_at == -1
                && zero >= 0
                && zero.saturating_sub(self.paused) <= GAP_MS
            {
                self.stopped_at = zero
            }
            if self.stopped_at >= 0 && zero != self.stopped_at {
                // Broken continuity cannot buy another grace interval.
                self.stopped_at = -2;
                self.stopped_ms = 0;
            }
            if self.stopped_at >= 0 {
                let elapsed = at.saturating_sub(self.stopped_at);
                self.stopped_ms = elapsed as i32;
                self.parked = elapsed >= ZERO_MS;
            }
        } else if self.paused >= 0 {
            self.stopped_at = -1;
            self.stopped_ms = 0;
            if now.saturating_sub(self.paused) < ZERO_MS {
                self.paused = -1
            }
        } else {
            let dt = now.saturating_sub(self.last);
            let prev = if painted { self.speed } else { target.initial };
            if (1..=GAP_MS).contains(&dt) && prev > 0 {
                self.progress = self
                    .progress
                    .saturating_add((dt as i32).saturating_mul(prev.min(kmh)));
                self.moved_at = at;
            }
        }
        self.speed = kmh;
        self.last = now;
        self.parked || self.progress >= target.total()
    }
    // The AA owner has already shown its icon. Its main-channel commit
    // still depends on the actual Binder receipt (held, events 2..5).
    // Stock writes are terminal on failure, so a failed plan is discarded
    // with this trip. A plan alone never starts the three-second hold.
    fn paint(&mut self, t: &Target, now: i64, kind: i64, args: &mut [i32; 16]) -> Option<i32> {
        let raw = match kind {
            0 if !self.painted => return Some(0),
            0 | 3 => 0,
            112..=114 if !self.painted => t.display,
            -1 | 112..=114 => match self.next(t, now) {
                Some(distance) => distance,
                None => return Some(0),
            },
            _ => return None,
        };
        let main = t.main(raw)?;
        args[0] = raw;
        args[1] = main;
        let transition = !self.painted || matches!(kind, 0 | 3);
        let write_main = transition || self.last_main != main;
        self.last_main = main;
        // HUD, main display, list. The VM rechecks ownership before every call.
        Some(1 | (i32::from(write_main) << 1) | (i32::from(transition) << 2))
    }

    fn next(&mut self, target: &Target, now: i64) -> Option<i32> {
        let total = target.total();
        if self.speed <= 0
            || self.progress <= 0
            || now.saturating_sub(self.sent_at) < 250
            || self.progress >= total
        {
            return None;
        }
        // 60 m * 60 m * 3600 fits i32. Round up so a live step cannot
        // display zero. A second distance field may still be catching up.
        let left = target
            .display
            .wrapping_mul(total.wrapping_sub(self.progress))
            .wrapping_add(total)
            .wrapping_sub(1)
            .checked_div(total)?;
        if left >= self.step {
            return None;
        }
        self.sent_at = now;
        self.step = left;
        Some(left)
    }
}

// A single destination with a measured step and no pending route.
// A newer POSITION may have been suppressed by main-distance rounding.
// It is acceptable only on the same live step, with no backwards motion.
fn capture(v: &mut [i32], now: i64, at: i64) -> Option<i32> {
    let [flags, kind, steps, destinations, estimates, meters, trip, side, previous, emitted, lo, hi] =
        v
    else {
        return None;
    };
    let last = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    let current = *meters;
    if *flags & 31 != 31
        || !(39..=42).contains(kind)
        || *steps != 1
        || *destinations > 1
        || *estimates > 1
        || !(0..=2500).contains(&now.saturating_sub(at))
        || at < last
        || !(0..=60).contains(meters)
        || !(-1..=60).contains(trip)
        || (at != last || current != *previous)
            && (*flags & 32 == 0
                || at == last
                || current != *emitted
                || !(current..=60).contains(previous)
                || now.saturating_sub(last) > 2500)
    {
        return Some(0);
    }
    *meters = current.max(*trip);
    *side = standard::arrival(*side);
    Some(1)
}

/// AA final-distance transaction. All OEM calls are bracketed by fresh
/// owner tests in the bridge. A failed or ambiguous receipt does not
/// commit either slot, and an obsolete owner never schedules a release.
pub(super) fn held(op: i32, data: &mut [i32], event: i64, arg: i64) -> Option<i32> {
    if op == 157 {
        let [mode, generation, current] = data else {
            return None;
        };
        let age = event.saturating_sub(arg);
        return Some(i32::from(match *mode {
            1 => (0..=LATE_MS).contains(&age) && *generation == *current,
            2 => (0..=2000).contains(&age) && *generation == *current,
            3 => (0..=LIMIT_MS).contains(&age),
            _ => false,
        }));
    }
    let [last, uncertain, superseded, release_failed, side, error, submitted] = data else {
        return None;
    };
    let value = i32::try_from(arg).ok()?;
    Some(match event {
        0 => {
            *last = value;
            *uncertain = -1;
            *superseded = 0;
            *release_failed = 0;
            1
        }
        1 => {
            (*side, *error) = if value == 3 { (0, -1) } else { (65535, 0) };
            1
        }
        2 => {
            if value < -1 {
                *superseded = 1;
                8
            } else if value == -1 {
                *uncertain = *submitted;
                7
            } else {
                i32::from(value > 0)
            }
        }
        3 => {
            *uncertain = -1;
            1
        }
        4 => {
            if value < 0 || value == *uncertain {
                0
            } else if value != *last {
                1
            } else {
                2
            }
        }
        5 => {
            if *uncertain >= 0 {
                0
            } else {
                *last = value;
                1
            }
        }
        6 => {
            if value == 1 {
                *release_failed = 1;
            }
            1
        }
        7 => {
            if *release_failed == 1 {
                4
            } else {
                3
            }
        }
        8 => {
            if *uncertain >= 0 {
                9
            } else {
                2
            }
        }
        _ => return None,
    })
}

fn delay(now: i64, shown: i64) -> i32 {
    let elapsed = now.saturating_sub(shown);
    if (0..SHOW_MS).contains(&elapsed) {
        SHOW_MS.saturating_sub(elapsed).min(i64::from(WAIT_MS)) as i32
    } else {
        0
    }
}

// The caller gives us a snapshot, never the live trip, for a trace.
fn trace(v: &mut [i32], now: i64, event: i64) -> Option<i32> {
    let (a, dst) = v.split_first_chunk_mut::<30>()?;
    let elapsed = now.saturating_sub(i64::get(&mut a.get(16..)?.iter())?);
    let [raw, main, hud, role, ..] = *a;
    let (moved, speed, step, meters) = (a[6], a[7], a[13], a[12]);
    let mut bytes = [0; 320];
    let mut l = Line(&mut bytes, 0);
    match event {
        -1 => {
            l.field(b"arrival v=1 kmh=", speed)?;
            l.add(b" elapsed=")?;
            l.long(elapsed)?;
            numeric_fields!(l, " travelled=" => moved, " target=" => meters);
            return l.pack(dst);
        }
        _ if role != 0 => {
            numeric_fields!(l, "arrival v=1 type=" => event as i32, " step=" => step, " target=" => meters);
            l.add(b" elapsed=")?;
            l.long(elapsed)?;
            numeric_fields!(l, " travelled=" => moved, " kmh=" => speed,
                " initial=" => a[14], " pause_ms=" => a[10], " role=" => role);
        }
        _ => {
            l.field(b"arrival v=2 stage=", event as i32)?;
            l.add(b" elapsed=")?;
            l.long(elapsed)?;
            numeric_fields!(l, " target=" => meters, " travelled=" => moved, " kmh=" => speed);
        }
    }
    if role != 0 || event != 6 {
        numeric_fields!(l, " stop_ms=" => a[8], " parked=" => a[9]);
    } else {
        l.field(b" step=", step)?;
    }
    if role != 0 || event == 6 {
        numeric_fields!(l, " left=" => raw, " main=" => main);
    }
    l.field(b" hud=", hud)?;
    l.pack(dst)
}

#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    if op == CAPTURE {
        return capture(v, now, aux);
    }
    if op == TRACE {
        return trace(v, now, aux);
    }
    let (args, mem) = v.split_first_chunk_mut::<16>()?;
    let target = Target {
        meters: args[12],
        display: args[13],
        initial: args[14],
        round: args[15] != 0,
    };
    let mut s = if op == START {
        Trip::new(now, target.display)
    } else {
        Trip::get(&mut mem.iter())?
    };
    let result = match op {
        START => {
            args[1] = target.main(target.display)?;
            1
        }
        STOCK => {
            return Some(i32::from(
                target.valid()
                    && (-1..=510).contains(&target.initial)
                    && (112..=114).contains(&args[5])
                    && s.begin >= 0
                    && s.begin > aux
                    && (0..=LATE_MS).contains(&now.saturating_sub(s.begin)),
            ))
        }
        PAINTED => {
            s.painted = true;
            if aux == 1 {
                s.shown = now;
            }
            s.put(&mut mem.iter_mut())?;
            return Some(1);
        }
        POLL if target.valid() && (0..16).contains(&args[5]) => {
            return Some(s.poll(now, s.shown, args[5] | i32::from(s.painted)))
        }
        ADVANCE if target.meters == 0 => {
            args[0] = FINAL | WAIT_MS;
            return Some(1);
        }
        ADVANCE if target.valid() => {
            let obs = motion::observation(args.first_chunk_mut::<5>()?, now, s.begin);
            let old = s.speed;
            let done = s.advance(&target, now, s.painted, obs);
            args[11] = i32::from(s.painted && (s.speed <= 0 || old <= 0) && s.speed != old);
            // Input word 0 held the copied speed. Only words 3/4 are
            // returned to the shared sampler. The UI owns no timer policy.
            args[0] = if done {
                FINAL | WAIT_MS
            } else if s.approaching(now) {
                WAIT_MS
            } else {
                0
            };
            i32::from(done)
        }
        HOLD => return Some(i32::from(target.valid() && if s.shown >= 0 {
            delay(now, s.shown) > 0
        } else {
            s.approaching(now)
        })),
        PAINT if target.valid() => {
            let action = s.paint(&target, now, aux, args)?;
            s.put(&mut mem.iter_mut())?;
            return Some(action);
        }
        _ => return None,
    };
    args[6] = s.progress / M;
    args[7] = s.speed;
    args[8] = s.stopped_ms;
    args[9] = i32::from(s.parked);
    args[10] = if s.paused < 0 {
        0
    } else {
        now.saturating_sub(s.paused) as i32
    };
    s.put(&mut mem.iter_mut())?;
    Some(result)
}

#[cfg(test)]
mod tests {
    #[test]
    fn exact_hud_arrival_list_alphabet() {
        for n in (-10..=511).chain([i32::MIN, i32::MAX]) {
            let actual = super::turn_list(n);
            let expected = match n {
                0 => Some(([242, 0, 0, 0, 0], 2)),
                3 | 112 | 113 | 114 => Some(([242, 1, n as u8, 0, 0], 5)),
                _ => None,
            };
            assert_eq!(actual, expected);
        }
    }

    use super::*;
    const TEN: Target = Target {
        meters: 10,
        display: 8,
        initial: 1,
        round: false,
    };
    fn sample(at: i64, kmh: i32, zero: i64) -> motion::Observation {
        motion::Observation { at, kmh, zero }
    }
    #[test]
    fn arrival_poll_respects_projector_deadlines_and_the_actual_paint() {
        let trip = Trip::new(5000, 8);
        assert_eq!(trip.poll(4999, -1, 10), ABANDON);
        assert_eq!(trip.poll(6499, -1, 14), WAIT_MS);
        assert_eq!(trip.poll(6500, -1, 14), ABANDON);
        assert_eq!(trip.poll(6500, -1, 10), SAMPLE);
        assert_eq!(trip.poll(6501, -1, 10), 0);
        assert_eq!(trip.poll(6501, -1, 8), SAMPLE);
        assert_eq!(trip.poll(6501, -1, 11), SAMPLE);
        assert_eq!(trip.poll(6501, -1, 15), ABANDON);
        for flags in [8, 9, 11] {
            assert_eq!(trip.poll(6000, 6001, flags), 0);
            assert_eq!(trip.poll(6000, 6000, flags), WAIT_MS);
            assert_eq!(trip.poll(8999, 6000, flags), 1);
            assert_eq!(trip.poll(9000, 6000, flags), 0);
            assert_eq!(trip.poll(6001, 6000, flags & 7), 0);
        }
        let mut state = [0; 40];
        assert_eq!(dispatch(START, &mut state, 0, 0), Some(1));
        assert_eq!(dispatch(ADVANCE, &mut state, 0, 0), Some(1));
        assert_eq!(state.first(), Some(&(FINAL | WAIT_MS)));
    }
    #[test]
    fn stock_and_aa_honor_paint_receipts_and_keep_hud_metres_separate() {
        let mut row = [0; 40];
        row[12..15].copy_from_slice(&[60, 30, 36]);
        assert_eq!(dispatch(START, &mut row, 6000, 0), Some(1));
        assert_eq!(row[1], 30);
        assert_eq!(dispatch(PAINT, &mut row, 6000, 0), Some(0));
        assert_eq!(dispatch(PAINT, &mut row, 6000, -1), Some(0));
        assert_eq!(dispatch(PAINT, &mut row, 6000, 114), Some(7));
        assert_eq!(&row[..2], &[30, 30]);
        assert_eq!(dispatch(PAINTED, &mut row, 0, 0), Some(1));
        assert_eq!(dispatch(PAINT, &mut row, 6100, 114), Some(0));
        let mut s = Trip::get(&mut row[16..].iter()).unwrap();
        s.speed = 36;
        s.progress = 10 * M;
        s.put(&mut row[16..].iter_mut()).unwrap();
        assert_eq!(dispatch(PAINT, &mut row, 6250, 114), Some(3));
        assert_eq!(&row[..2], &[25, 25]);
        assert_eq!(dispatch(PAINT, &mut row, 6300, 3), Some(7));
        assert_eq!(&row[..2], &[0, 0]);
        assert_eq!(dispatch(PAINTED, &mut row, 7000, 1), Some(1));
        assert_eq!(dispatch(HOLD, &mut row, 9999, 0), Some(1));
        assert_eq!(dispatch(HOLD, &mut row, 10000, 0), Some(0));
        assert_eq!(dispatch(PAINT, &mut row, 10000, 0), Some(7));
        assert_eq!(dispatch(PAINT, &mut row, 10000, 4), None);
    }

    #[test]
    fn held_commit_and_late_completion() {
        let mut state = [0; 7];
        assert_eq!(held(156, &mut state, 0, 30), Some(1));
        assert_eq!(held(156, &mut state, 4, 20), Some(1));
        state[6] = 20;
        assert_eq!(held(156, &mut state, 2, -1), Some(7));
        assert_eq!(held(156, &mut state, 4, 20), Some(0));
        assert_eq!(held(156, &mut state, 5, 20), Some(0));
        assert_eq!(held(156, &mut state, 8, 0), Some(9));
        assert_eq!(held(156, &mut state, 4, 10), Some(1));
        state[6] = 10;
        assert_eq!(held(156, &mut state, 2, 1), Some(1));
        assert_eq!(held(156, &mut state, 3, 0), Some(1));
        assert_eq!(held(156, &mut state, 5, 10), Some(1));
        assert_eq!(held(156, &mut state, 4, 10), Some(2));
        assert_eq!(held(156, &mut state, 8, 0), Some(2));
        assert_eq!(held(156, &mut state, 6, 0), Some(1));
        assert_eq!(held(156, &mut state, 7, 0), Some(3));
        assert_eq!(held(156, &mut state, 6, 1), Some(1));
        assert_eq!(held(156, &mut state, 7, 0), Some(4));
        assert_eq!(held(156, &mut state, 2, -2), Some(8));
        assert_eq!(state[2], 1);
        assert_eq!(held(157, &mut [1, 7, 7], 1500, 0), Some(1));
        assert_eq!(held(157, &mut [1, 7, 7], 1501, 0), Some(0));
        assert_eq!(held(157, &mut [2, 7, 8], 1000, 0), Some(0));
    }
    #[test]
    fn only_continuous_stationary_samples_inside_ten_metres_count() {
        let mut s = Trip::new(1000, 8);
        assert!(!s.advance(&TEN, 1000, false, sample(1000, 0, 1000)));
        let mut broken = s;
        assert!(!broken.advance(&TEN, 1500, true, sample(1500, -1, -1)));
        assert!(!broken.advance(&TEN, 4000, true, sample(4000, 0, 1000)));
        assert!(!broken.approaching(4000));
        assert!(!s.advance(&TEN, 3999, true, sample(3999, 0, 1000)));
        assert!(s.advance(&TEN, 4000, true, sample(4000, 0, 1000)));
        let mut far = Trip::new(1000, 8);
        far.progress = M - 1;
        let eleven = Target { meters: 11, ..TEN };
        assert!(!far.advance(&eleven, 1000, false, sample(1000, 0, 1000)));
        assert!(!far.advance(&eleven, 4000, true, sample(4000, 0, 1000)));
    }
    #[test]
    fn the_display_rounds_up_and_never_determines_passage() {
        let mut s = Trip::new(1000, 8);
        s.speed = 5;
        s.progress = TEN.total() - 1;
        assert_eq!(s.next(&TEN, 1249), None);
        assert_eq!(s.next(&TEN, 1250), Some(1));
        assert_eq!(s.next(&TEN, 1750), None);
        assert!(s.advance(&TEN, 1500, true, sample(1500, 3, -1)));
        assert_eq!(s.next(&TEN, 1800), None);
    }
    #[test]
    fn a_crawl_extends_only_with_recent_real_motion() {
        let mut s = Trip::new(1000, 8);
        assert!(s.approaching(16000));
        assert!(!s.approaching(16001));
        s.progress = M;
        s.last = 16000;
        s.moved_at = 12001;
        assert!(s.approaching(16001));
        assert!(!s.approaching(16002));
        s.last = 61000;
        s.moved_at = 61000;
        assert!(s.approaching(61000));
        assert!(!s.approaching(61001));
    }
    #[test]
    fn final_capture_requires_live_position_and_same_step() {
        let mut v = [63, 39, 1, 1, 1, 12, 15, 1, 13, 12, 600, 0];
        assert_eq!(dispatch(CAPTURE, &mut v, 2000, 1000), Some(1));
        assert_eq!(v[5], 15);
        assert_eq!(v[7], 114);
        v[5] = 12;
        v[6] = 61;
        assert_eq!(dispatch(CAPTURE, &mut v, 2000, 1000), Some(0));
        v[6] = 15;
        v[0] = 31;
        assert_eq!(dispatch(CAPTURE, &mut v, 2000, 1000), Some(0));
    }
}
