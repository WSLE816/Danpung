// SPDX-License-Identifier: GPL-3.0-or-later
//! Hand over a *confirmed final* AA or CP step. Distance on the display
//! and evidence of physical progress are different quantities. Never use
//! the rounded display as proof of passage, or credit a gap in samples.
use super::{motion, standard};
use d_kitkat_rt::{record, words::Record};

const START: i32 = 40;
const ADVANCE: i32 = 41;
const APPROACH: i32 = 42;
const NEXT: i32 = 43;
const MAIN: i32 = 44;
const STOCK: i32 = 45;
const CAPTURE: i32 = 46;
const DELAY: i32 = 47;
const SCHEDULE: i32 = 48;
const M: i32 = 3600;
const ZERO_MS: i64 = 3000;
const GAP_MS: i64 = 500;
const LATE_MS: i64 = 1500;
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

pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    if op == CAPTURE {
        return capture(v, now, aux);
    }
    if op == DELAY {
        let elapsed = now.saturating_sub(aux);
        return Some(if (0..SHOW_MS).contains(&elapsed) {
            SHOW_MS.saturating_sub(elapsed).min(100) as i32
        } else {
            0
        });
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
        START => 1,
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
        SCHEDULE => {
            let age = now.saturating_sub(s.begin);
            // 1 poll approach, 2 wait for the projection owner, 3 clock reversal, 0 retire.
            return Some(if now < s.last {
                3
            } else if aux != 0 {
                if args[5] == 0 && age < LATE_MS {
                    2
                } else {
                    0
                }
            } else {
                i32::from((args[5] != 0 || age <= LATE_MS) && s.approaching(now))
            });
        }
        ADVANCE if target.meters == 0 => return Some(1),
        ADVANCE if target.valid() => {
            let obs = motion::observation(args.first_chunk_mut::<5>()?, now, s.begin);
            let old = s.speed;
            let done = s.advance(&target, now, args[5] != 0, obs);
            args[11] = i32::from(args[5] != 0 && (s.speed <= 0 || old <= 0) && s.speed != old);
            i32::from(done)
        }
        APPROACH => return Some(i32::from(target.valid() && s.approaching(now))),
        NEXT if target.valid() => s.next(&target, now).unwrap_or(-1).wrapping_add(1),
        MAIN => {
            let raw = aux as i32;
            if !target.round || raw <= 0 {
                return Some(raw);
            }
            let mut fmt = [(raw as f32).to_bits() as i32, 0, 1, 0];
            return Some(if standard::distance(&mut fmt)? == 1 && fmt[2] != 0 {
                fmt[2]
            } else {
                raw
            });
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
