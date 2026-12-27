// SPDX-License-Identifier: GPL-3.0-or-later
//! Navi's junction history. No VM reference survives a call. OEM and phone
//! countdowns have independent clocks; all travel is in km/h × ms.
use crate::lanes::junction::{self, Assessment, Sample};
use crate::stock::Strip;
use core::cell::UnsafeCell;
use core::sync::atomic::{AtomicBool, Ordering};
use d_common::lane_signal;

pub(super) const WORDS: usize = 26;
pub(super) const HELD: i32 = 8;
pub(super) const RESET: i32 = 256;
pub(super) const END: i32 = 0;
pub(super) const STRIP: i32 = 1;
pub(super) const FORGET: i32 = 2;
pub(super) const COUNT: i32 = 3;
const COVERED: i32 = 4;
const DISPLAY: i32 = 5;

const M: i64 = 3600;
const DRIFT: i64 = 20 * M;
const PASSED: i64 = 20 * M;
const REACHED: i64 = 50 * M;
const EARLY_M: i32 = 100;
const UNKNOWN_KMH: i64 = 144;
const HOLD_MS: i64 = 600_000;
const PAIR_MS: i64 = 1500;
const SIMULTANEOUS: i64 = 250;
const REVERSAL_MS: i64 = 3500;
const STRAIGHT: i32 = 1;
const THROUGH: i32 = 1;
const STRAIGHT_TURN: i32 = 5;

fn ticks(meters: i32) -> i64 {
    i64::from(meters).wrapping_mul(M)
}

// 3600 = 16 × 225. The accepted maximum of 10,000,000 m leaves
// 2,250,000,000 after the shift, so the quotient is exact in u32.
// Avoid the ARM 64-bit division helper and its EHABI dependency.
fn remaining_meters(left: i64) -> i32 {
    let scaled = (left.clamp(0, ticks(10_000_000)) >> 4) as u32;
    (scaled / 225) as i32
}

fn join(high: i32, low: i32) -> i64 {
    (i64::from(high) << 32) | i64::from(low as u32)
}

#[derive(Clone, Copy, PartialEq)]
struct Id {
    generation: i32,
    writer: i32,
    epoch: i64,
    step: i64,
}

impl Id {
    fn same_route(self, new: Self) -> bool {
        self.generation == new.generation && self.writer == new.writer && self.epoch == new.epoch
    }
}

#[derive(Clone, Copy, PartialEq)]
struct Limits {
    revision: Option<i64>,
    min: i32,
    max: i32,
}

#[derive(Clone, Copy)]
struct Reading {
    id: Id,
    limits: Limits,
    stock: i32,
    speed: i32,
    family: i32,
    bearing: i32,
    arrival: bool,
    phone: i32,
    measured: i64,
    serial: i64,
    stamp: i64,
    order: bool,
    near: bool,
    paired: bool,
}

impl Reading {
    // The fail stage is part of the existing stocknavi diagnostic.
    fn decode(words: &[i32], now: i64, stock_at: i64) -> Result<Self, i32> {
        if !matches!(words, [0..=65_534_900, ..]) || stock_at <= 0 || now < stock_at {
            return Err(2);
        }
        let &[stock, speed, ignition, generation, writer, sh, sl, eh, el, th, tl, signal, phone, mh, ml, min, max, marks, revision, rh, rl, same_writer, wh, wl, ah, al] =
            words
        else {
            return Err(3);
        };
        if ignition < 0
            || ignition != generation
            || !(0..=3).contains(&marks)
            || !matches!(revision, 0 | 1)
        {
            return Err(3);
        }
        let sample_serial = join(sh, sl);
        let serial = join(wh, wl);
        let stamp = join(ah, al);
        let paired = serial == sample_serial;
        // GPM may have issued the next main write just before publishing its
        // distance. Accept that order for a short interval, never another writer.
        if same_writer != 1
            || writer <= 0
            || sample_serial <= 0
            || serial < sample_serial
            || stamp < 0
            || stamp > now
            || !paired && now.wrapping_sub(stamp) > SIMULTANEOUS
        {
            return Err(4);
        }
        let id = Id {
            generation,
            writer,
            epoch: join(eh, el),
            step: join(th, tl),
        };
        let measured = join(mh, ml);
        let (family, bearing) = lane_signal::decode(signal).ok_or(5)?;
        let arrival = signal == lane_signal::ARRIVAL;
        if id.epoch <= 0
            || id.step <= 0
            || !(-1..=510).contains(&speed)
            || arrival && marks & 1 != 0
            || !(1..=10_000_000).contains(&phone)
            || !(-250..=0).contains(&min)
            || !(0..=250).contains(&max)
            || measured <= 0
            || measured > now
            || now.wrapping_sub(measured) > HOLD_MS
            || now.wrapping_sub(stock_at) > HOLD_MS
        {
            return Err(5);
        }
        Ok(Self {
            id,
            limits: Limits {
                revision: (revision == 1).then_some(join(rh, rl)),
                min,
                max,
            },
            stock,
            speed,
            family,
            bearing,
            arrival,
            phone,
            measured,
            serial,
            stamp,
            order: marks & 1 != 0,
            near: marks > 1,
            paired,
        })
    }
}

struct Reversal {
    reading: Reading,
    stock_at: i64,
    layout: Strip,
}

struct Choice {
    id: Id,
    limits: Limits,
    color: i32,
    arrival: bool,
}

#[derive(Default)]
struct Estimate {
    used: Option<Id>,
    used_serial: i64,
    used_stamp: i64,
    previous_family: i32,
    retired: Option<Id>,
    ended: Option<Id>,
    held: Option<Choice>,
    // A small positive correction can be a second junction. It is not
    // evidence of a turn, and must not extend a turn across an AA step.
    corrected: Option<Id>,
    late_turn: Option<Id>,
    stopped_correction: Option<i64>,
    pending: Option<Reversal>,
    stage: i32,

    // The phone instruction and travel since the last measurement. Time
    // without a speed reading is settled when the next one arrives.
    seen: Option<Id>,
    seen_at: i64,
    seen_family: i32,
    seen_meters: i32,
    seen_phone: i32,
    seen_way: i64,
    guessed: i64,
    unread: i64,
    looked_at: i64,
    looked_kmh: i32,
    approached: bool,
    reached: bool,
    turn_made: bool,
    gap: i64,

    // OEM countdown clock and travel, measured and estimated respectively.
    countdown_at: i64,
    travelled_at: i64,
    countdown_peak: i32,
    countdown_floor: i32,
    travel_kmh: i32,
    driven: i64,
    travelled: i64,
    point: i64,
}

impl Estimate {
    fn left(&self) -> i64 {
        ticks(self.seen_phone).saturating_sub(self.seen_way)
    }

    fn forget_match(&mut self) {
        self.pending = None;
        self.held = None;
    }

    fn new_strip(&mut self) {
        self.forget_match();
        self.used = None;
    }

    fn end(&mut self) {
        self.corrected = None;
        self.late_turn = None;
        self.stopped_correction = None;
        self.countdown_at = 0;
        self.countdown_peak = 0;
        if self.seen.is_some() {
            self.ended = self
                .seen
                .filter(|_| self.seen_family != 0 && self.left() <= REACHED);
        }
        if self.used.is_some() && (self.used != self.seen || self.ended.is_some()) {
            self.retired = self.used;
        }
        self.seen = None;
        self.looked_kmh = 0;
        self.reached = false;
        self.turn_made = false;
        self.new_strip();
    }

    // The OEM may omit both OFF and the final distances. For a small
    // correction require a reached instruction and measured travel; guessed
    // motion during an unread interval must never prove passage.
    fn counted(
        &mut self,
        last: i32,
        next: i32,
        speed: i32,
        fresh: bool,
        now: i64,
        stock_at: i64,
    ) -> i32 {
        let delta = ticks(next).wrapping_sub(ticks(last));
        // The upper estimate in driven deliberately errs on the side of
        // clearing late guidance. It cannot prove passage under braking.
        // With a decreasing countdown require a full extra drift margin
        // even at the slowest observed speed. A stop or an unknown speed
        // leaves the original junction in place.
        let passed = if delta > 0 {
            self.driven > PASSED
        } else {
            let floor = self.countdown_floor.min(speed).max(0);
            let minimum = self
                .travelled_at
                .saturating_sub(stock_at)
                .saturating_mul(i64::from(floor));
            delta.saturating_add(minimum) > 2 * DRIFT
                && minimum > ticks(last).saturating_add(PASSED)
        };
        let rose = last >= 0
            && (delta > DRIFT
                || (!fresh
                    && self.reached
                    && next > 0
                    && self.countdown_at == stock_at
                    && now >= self.travelled_at
                    && passed));
        // Two adjacent stop lines can both round to 5 m. A repeated label
        // while parked is not a crossover. Only veto the old colour after
        // moving to the old point. An upward correction at the final label
        // can also arrive during a slow departure between speed samples.
        let moved = last > 0
            && !fresh
            && speed > 0
            && self.countdown_at == stock_at
            && now >= self.travelled_at
            && self.driven.saturating_add(
                now.saturating_sub(self.travelled_at)
                    .saturating_mul(i64::from(speed)),
            ) >= ticks(last);
        // At a very short second light the next speed sample can still
        // say stopped. Do not carry a finished turn through another final
        // label after a full extra rounding interval of measured travel.
        let rounded_again = last == 5
            && !fresh
            && speed == 0
            && self.countdown_at == stock_at
            && now >= self.travelled_at
            && self.driven >= ticks(10);
        let repeated_after_turn =
            delta == 0 && (moved || rounded_again) && self.reached && self.turn_made;
        // When the phone is late the original turn may still match arrows
        // on the next strip. At the final 5/10 m label another nondecreasing
        // distance after moving that far is ambiguous even before promotion.
        let last_label = speed > 0 && last == 5 && delta > 0 && self.left() <= ticks(5);
        // Navi can publish the next strip before the first nonzero speed
        // sample. A final 5 m phone instruction and an old 5 m OEM label
        // after two full rounding intervals of travel cannot prove a turn
        // at the larger distance. Withdraw colour, never infer a new turn.
        let stale_stop = rounded_again
            && delta > 0
            && (1..=5).contains(&self.seen_phone)
            && self.left() <= ticks(5);
        let late = (moved || last_label || stale_stop)
            && last <= 10
            && delta >= 0
            && self.seen_family > STRAIGHT
            && !self.reached
            && self.left() <= REACHED;
        let mut repaint = false;
        if rose {
            self.end();
        } else if late {
            self.corrected = self.seen;
            if !stale_stop || self.late_turn != self.seen {
                self.stopped_correction = stale_stop.then_some(now);
            }
            self.late_turn = self.seen;
            self.forget_match();
            repaint = true;
        } else if repeated_after_turn
            || last >= 0 && delta > 0 && (self.reached || self.left() <= REACHED)
        {
            self.corrected = if self.reached { self.used } else { self.seen };
            if self.reached
                && self
                    .held
                    .as_ref()
                    .is_some_and(|h| Some(h.id) == self.corrected && Some(h.id) != self.seen)
            {
                self.forget_match();
                repaint = true;
            }
        }
        // A changed strip can still count to the same point. Retire the
        // instruction only if it fits the old junction better.
        if let Some(ended) = self.ended.take() {
            let way = now
                .saturating_sub(self.looked_at)
                .saturating_mul(i64::from(speed.max(0)));
            let next_point = ticks(next).saturating_add(way);
            let off = self.left().abs_diff(self.point);
            if next_point <= self.point.saturating_add(DRIFT)
                || self.left().abs_diff(next_point) < off
            {
                if self.retired == Some(ended) {
                    self.retired = None;
                }
            } else if off <= REACHED as u64 {
                self.retired = Some(ended);
            }
        }
        if repaint {
            2
        } else {
            i32::from(rose)
        }
    }

    fn travel(&mut self, stock: i32, stock_at: i64, now: i64, speed: i32) {
        let same = stock_at == self.countdown_at && now >= self.travelled_at;
        if !same {
            self.driven = 0;
            self.travel_kmh = 0;
            self.travelled_at = stock_at;
            self.countdown_floor = speed;
        }
        self.countdown_floor = self.countdown_floor.min(speed);
        if speed >= 0 {
            let kmh = i64::from(speed.max(self.travel_kmh));
            self.driven = self
                .driven
                .saturating_add(now.saturating_sub(self.travelled_at).saturating_mul(kmh));
            self.travelled_at = now;
            self.travel_kmh = speed;
        }
        self.travelled = self.driven.saturating_add(
            now.saturating_sub(self.travelled_at)
                .saturating_mul(UNKNOWN_KMH),
        );
        if !same || speed == 0 {
            self.countdown_peak = 0;
        }
        self.countdown_at = stock_at;
        self.countdown_peak = self.countdown_peak.max(speed);
        self.point = ticks(stock).saturating_sub(self.travelled);

        let elapsed = now.saturating_sub(self.looked_at);
        if speed < 0 {
            self.unread = self.unread.saturating_add(elapsed);
        } else {
            let guess = self
                .unread
                .saturating_mul(i64::from(speed.max(self.looked_kmh)));
            self.seen_way = self
                .seen_way
                .saturating_add(elapsed.saturating_mul(i64::from(speed)))
                .saturating_add(guess);
            self.guessed = self.guessed.saturating_add(guess);
            self.unread = 0;
            self.looked_kmh = speed;
        }
        self.looked_at = now;
    }

    // Require an actual approach and a farther instruction. The phone can
    // correct its initial position without the car having reached a turn.
    fn look(&mut self, r: Reading, now: i64) -> bool {
        let kmh = i64::from(r.speed.max(0));
        let age = now.wrapping_sub(r.measured);
        if self.seen != Some(r.id) {
            let left = self.left();
            let here = if r.speed < 0 {
                ticks(r.stock).saturating_sub(self.driven)
            } else {
                self.point
            };
            let allowance = if r.speed < 0 { UNKNOWN_KMH } else { kmh };
            if self.seen.is_some()
                && self.seen_family != 0
                && self.approached
                && r.phone > self.seen_phone
                && left <= (15 * M).wrapping_add(1000i64.wrapping_mul(allowance))
                && (self.seen_meters >= EARLY_M
                    || self.seen == self.used
                    || here.abs_diff(left) <= REACHED as u64)
            {
                if r.speed < 0 {
                    return false;
                }
                self.reached = true;
                let gap = ticks(r.phone)
                    .wrapping_sub(age.wrapping_mul(kmh))
                    .saturating_sub(left);
                self.gap = gap.saturating_sub(self.guessed).max(gap.min(DRIFT + 1));
                self.turn_made |= self.seen_family > STRAIGHT;
            }
            self.seen = Some(r.id);
            self.seen_at = now;
            self.seen_meters = r.phone;
            self.seen_family = if r.order || r.family > STRAIGHT {
                r.family
            } else {
                0
            };
            self.seen_phone = 0;
        }
        self.approached = r.near;
        if r.phone != self.seen_phone {
            self.seen_way = age.wrapping_mul(kmh);
            self.guessed = 0;
            self.unread = if r.speed < 0 { age } else { 0 };
        }
        self.seen_phone = r.phone;
        true
    }

    // Keep the original measurement clock across a render tick or a repeated
    // main receipt. Only two distinct, moving pairs can reverse direction.
    fn reversal(
        &mut self,
        first: Option<Reversal>,
        r: Reading,
        layout: &[u8],
        stock_at: i64,
        now: i64,
    ) -> bool {
        if let Some(old) = first {
            let f = old.reading;
            if now.saturating_sub(f.measured) <= REVERSAL_MS
                && f.id == r.id
                && f.family == r.family
                && f.bearing == r.bearing
                && f.order == r.order
                && f.limits == r.limits
                && !old.layout.changed(layout)
                && r.stock <= f.stock
                && stock_at >= old.stock_at
                && (r.stock == f.stock || stock_at > old.stock_at)
            {
                let dt = r.measured.wrapping_sub(f.measured);
                if r.phone == f.phone && dt >= 0 && r.serial >= f.serial {
                    self.pending = Some(old);
                    return false;
                }
                if (SIMULTANEOUS..=REVERSAL_MS).contains(&dt)
                    && r.serial > f.serial
                    && r.phone < f.phone
                    && ticks(f.phone.wrapping_sub(r.phone))
                        .abs_diff(ticks(f.stock.wrapping_sub(r.stock)))
                        <= DRIFT as u64
                {
                    return true;
                }
            }
        }
        self.pending = Strip::copy(layout).map(|layout| Reversal {
            reading: r,
            stock_at,
            layout,
        });
        false
    }

    fn confirm(&mut self, r: Reading, color: i32) -> i32 {
        self.held = Some(Choice {
            id: r.id,
            limits: r.limits,
            color,
            arrival: r.arrival,
        });
        color
    }

    fn hold(&mut self, id: Option<Id>, limits: Limits) -> i32 {
        let Some(held) = &self.held else {
            return 0;
        };
        if held.limits != limits
            || (id != Some(held.id)
                && (self.used.is_none() || !self.reached || self.corrected == Some(held.id)))
        {
            return 0;
        }
        self.stage = HELD;
        held.color
    }

    // A distance update on either clock can move the difference across
    // 50 m twice every second. Only an already proven through on this strip
    // can use the normal 20 m drift allowance. Keep the full 100 m reserve
    // per coarse reading. A new strip, missing speed or a changed policy
    // must establish the full margin again.
    fn still_before_arrival(&self, r: Reading, now: i64) -> bool {
        if !r.paired
            || r.stock == 0
            || r.speed < 0
            || self.used.is_some()
            || !self.held.as_ref().is_some_and(|h| {
                h.arrival && h.id == r.id && h.limits == r.limits && h.color == THROUGH
            })
        {
            return false;
        }
        let age = now.wrapping_sub(r.measured);
        let mut reserve = REACHED - DRIFT;
        if r.phone >= 1000 {
            reserve = reserve.wrapping_add(100 * M);
        }
        if r.stock >= 1000 {
            reserve = reserve.wrapping_add(100 * M);
        }
        if r.speed > 0 && age > 2500 {
            reserve = reserve.saturating_add(age.wrapping_mul(UNKNOWN_KMH));
        }
        let left = ticks(r.phone).wrapping_sub(age.wrapping_mul(i64::from(r.speed)));
        self.left().min(left).saturating_sub(self.point.max(0)) > reserve
    }

    // Movement confirms the veto. A true stationary map correction can
    // recover only after a full pairing interval and a confirmed main
    // write for that exact step. The measurement clock may stand still
    // while parked. Neither a timer nor an unpaired write suffices.
    fn recheck_stop(&mut self, id: Id, speed: i32, paired: bool, stamp: i64, now: i64) {
        let Some(at) = self.stopped_correction else {
            return;
        };
        if self.late_turn != Some(id) || speed > 0 {
            self.stopped_correction = None;
        } else if speed == 0
            && paired
            && stamp > at
            && now.saturating_sub(at) >= PAIR_MS
            && (0..=PAIR_MS).contains(&now.saturating_sub(stamp))
        {
            self.late_turn = None;
            self.stopped_correction = None;
        }
    }

    fn choose(
        &mut self,
        r: Reading,
        layout: &[u8],
        geometry: &junction::Geometry,
        now: i64,
        stock_at: i64,
        mut first: Option<Reversal>,
    ) -> i32 {
        self.stage = 5;
        if self.retired == Some(r.id) {
            return 0;
        }
        if let Some(used) = self.used {
            if !used.same_route(r.id) {
                if !r.paired
                    || r.stamp < r.measured
                    || used.generation != r.id.generation
                    || (used.writer == r.id.writer
                        && self.used_serial == r.serial
                        && self.used_stamp == r.stamp)
                {
                    return 0;
                }
                self.retired = self.used;
                self.new_strip();
                first = None;
            }
        }
        self.travel(r.stock, stock_at, now, r.speed);
        let told = self.look(r, now);
        self.recheck_stop(r.id, r.speed, r.paired && told, r.stamp, now);
        // Speed may be refreshed just after a small correction. Preserve
        // the stopped turn until the car starts, then apply the same veto.
        if r.speed > 0
            && r.stock <= 25
            && self.corrected == Some(r.id)
            && self.left() <= ticks(5)
            && self.seen_family > STRAIGHT
            && !self.reached
        {
            self.late_turn = Some(r.id);
        }
        if self.late_turn == Some(r.id) || self.travelled > ticks(r.stock).wrapping_add(PASSED) {
            return 0;
        }
        if self.held.as_ref().is_some_and(|c| c.arrival) && !r.arrival {
            self.held = None;
        }
        if !told || r.family == 0 && !r.arrival {
            return self.hold(self.seen, r.limits);
        }
        // An arrival proves neither a turn nor a straight instruction. It
        // may prove an intervening junction, subject to the same clocks,
        // distance rounding and approach history as any other instruction.
        if r.arrival && self.reached && self.used.is_some() {
            return self.hold(self.seen, r.limits);
        }
        let mask = geometry.families;
        let angular = matches!(r.family, 2 | 3)
            && mask & (1 << r.family.wrapping_sub(1)) == 0
            && geometry.unambiguous(r.bearing);
        if self
            .held
            .as_ref()
            .is_some_and(|c| c.id == r.id && c.color >= 45 && (!angular || c.color != r.bearing))
        {
            self.held = None;
        }
        // On a fork with no arrow for the requested side, the through
        // branch can represent that side. A true turn must be drawn.
        let goes_on = r.family == STRAIGHT && !r.order;
        let family = if !angular && !r.order && matches!((r.family, mask & 7), (2, 5) | (3, 3)) {
            STRAIGHT
        } else {
            r.family
        };
        let straight = !self.turn_made && mask & 1 != 0;
        let allowed = if r.arrival {
            false
        } else if family == STRAIGHT {
            straight && (self.used.is_none() || !goes_on)
        } else {
            angular || mask & (1 << family.wrapping_sub(1)) != 0
        };
        let mut flags = junction::ALLOW_THROUGH | (self.countdown_peak << 8);
        if r.paired {
            flags |= junction::PAIRED;
        }
        if allowed {
            flags |= junction::ALLOW_TURN;
        }
        if self.seen_meters >= EARLY_M && now.wrapping_sub(self.seen_at) >= 1000 {
            flags |= junction::EARLY;
        }
        // A stopped car travelled before the stop. Align the measurement
        // to what remains while preserving kilometre-rounded readings.
        let phone_m = if r.speed != 0 || self.held.as_ref().is_some_and(|c| c.color == THROUGH) {
            r.phone
        } else {
            remaining_meters(self.left()).max(if r.phone < 1000 { 1 } else { 1000 })
        };
        let decision = Sample {
            stock_m: r.stock,
            phone_m,
            stock_age: now.wrapping_sub(stock_at) as i32,
            phone_age: now.wrapping_sub(r.measured) as i32,
            kmh: r.speed,
            min_m: r.limits.min,
            max_m: r.limits.max,
            flags,
        }
        .assess();
        if decision != Assessment::Unreliable {
            self.stage = 6;
        }
        if r.arrival && decision != Assessment::Through {
            if straight && self.still_before_arrival(r, now) {
                return self.hold(Some(r.id), r.limits);
            }
            return 0;
        }
        if decision == Assessment::Through {
            let made = if self.reached {
                self.hold(Some(r.id), r.limits)
            } else {
                0
            };
            if made != 0 || self.turn_made {
                return made;
            }
            if self.used.is_some() && self.point <= REACHED {
                return 0;
            }
            self.used = None;
            return if straight {
                self.confirm(r, THROUGH)
            } else {
                0
            };
        }
        if goes_on && decision == Assessment::Turn {
            return self.confirm(r, THROUGH);
        }
        if decision == Assessment::NoMatch
            && self.held.as_ref().is_some_and(|c| c.id == r.id)
            && now.wrapping_sub(r.measured) <= PAIR_MS
            && self.point.saturating_sub(self.left()) > 170 * M
        {
            return 0;
        }
        if decision != Assessment::Turn
            || self.reached
                && self.gap > DRIFT
                && self.left().saturating_sub(self.point).saturating_mul(2) > self.gap
        {
            return self.hold(Some(r.id), r.limits);
        }
        if let Some(used) = self.used {
            if family != self.previous_family
                && (r.speed <= 0
                    || r.stamp < r.measured
                    || r.id.step <= used.step
                    || !self.reversal(first, r, layout, stock_at, now))
            {
                return self.hold(Some(r.id), r.limits);
            }
        }
        self.used = Some(r.id);
        self.used_serial = r.serial;
        self.used_stamp = r.stamp;
        self.previous_family = family;
        self.reached = false;
        self.turn_made = false;
        self.confirm(
            r,
            if angular {
                r.bearing
            } else if family == STRAIGHT {
                STRAIGHT_TURN
            } else {
                family
            },
        )
    }

    fn display(&mut self, layout: &mut [u8], words: &[i32], now: i64, stock_at: i64) -> i32 {
        // Any invalid observation breaks the reversal pair, including a disabled mode.
        let first = self.pending.take();
        let geometry = junction::geometry(layout);
        self.stage = 1;
        if geometry.has_arrows() {
            match Reading::decode(words, now, stock_at) {
                Err(stage) => self.stage = stage,
                Ok(r) => {
                    let color = self.choose(r, layout, &geometry, now, stock_at, first);
                    if color != 0 {
                        if junction::render(layout, color) {
                            return if self.stage == HELD { HELD } else { 0 };
                        }
                        self.stage = 7;
                    }
                }
            }
        }
        self.held = None;
        self.stage
    }

    fn event(&mut self, op: i32, layout: &mut [u8], words: &[i32], now: i64, stock_at: i64) -> i32 {
        if op & RESET != 0 {
            *self = Self::default();
        }
        match (op & !RESET, &*layout, words) {
            (END, [], []) => self.end(),
            (STRIP, [], []) if !self.reached => self.new_strip(),
            (STRIP, [], []) => self.pending = None,
            (FORGET, [], []) => self.forget_match(),
            (COUNT, [], &[last, next, speed, fresh])
                if (-1..=65_534_900).contains(&last)
                    && (0..=65_534_900).contains(&next)
                    && (-1..=510).contains(&speed) =>
            {
                return self.counted(last, next, speed, fresh != 0, now, stock_at);
            }
            (COVERED, [], &[stock, speed]) if (-1..=510).contains(&speed) => {
                if self.seen.is_some() && now > self.looked_at {
                    self.travel(stock, stock_at, now, speed);
                }
            }
            (DISPLAY, _, _) => return self.display(layout, words, now, stock_at),
            _ => return -1,
        }
        1
    }
}

// Navi normally serializes events under DanpungLane.class. Reject overlapping
// calls from another loader; do not hold the slot while reading or writing JNI.
struct Slot {
    busy: AtomicBool,
    state: UnsafeCell<Option<Estimate>>,
}

// SAFETY: update is the sole accessor, guarded by an acquire/release pair.
unsafe impl Sync for Slot {}

static SLOT: Slot = Slot {
    busy: AtomicBool::new(false),
    state: UnsafeCell::new(None),
};

pub(super) fn update(op: i32, layout: &mut [u8], words: &[i32], now: i64, stock_at: i64) -> i32 {
    if SLOT.busy.swap(true, Ordering::Acquire) {
        return -1;
    }
    // SAFETY: this thread has exclusive access. The event retains only owned data.
    let state = unsafe { &mut *SLOT.state.get() }.get_or_insert_with(Estimate::default);
    let result = state.event(op, layout, words, now, stock_at);
    SLOT.busy.store(false, Ordering::Release);
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    const PREV: Id = Id {
        generation: 1,
        writer: 1,
        epoch: 3,
        step: 5,
    };
    const NEXT: Id = Id { step: 6, ..PREV };
    const LIMITS: Limits = Limits {
        revision: None,
        min: -120,
        max: 80,
    };

    fn at_light() -> Estimate {
        Estimate {
            seen: Some(NEXT),
            used: Some(PREV),
            reached: true,
            turn_made: true,
            held: Some(Choice {
                id: PREV,
                limits: LIMITS,
                color: 3,
                arrival: false,
            }),
            countdown_at: 1000,
            travelled_at: 8000,
            ..Estimate::default()
        }
    }

    #[test]
    fn new_distance_can_precede_the_first_moving_speed_sample() {
        for (phone, distance, driven, repaint) in [
            (1, 20, 21, true),
            (5, 10, 17, true),
            (1, 10, 10, true),
            (1, 10, 9, false),
            (6, 10, 17, false),
            (5, 5, 10, false),
        ] {
            let mut e = at_light();
            e.seen = e.used;
            e.reached = false;
            e.turn_made = false;
            e.seen_family = 3;
            e.seen_phone = phone;
            e.driven = ticks(driven);
            assert_eq!(e.counted(5, distance, 0, false, 8000, 1000) == 2, repaint);
            assert_eq!(e.late_turn.is_some(), repaint);
            assert_eq!(e.held.is_none(), repaint);
        }
    }

    #[test]
    fn stationary_correction_needs_another_pair_without_departure() {
        let mut e = at_light();
        e.late_turn = Some(PREV);
        e.stopped_correction = Some(5000);
        e.recheck_stop(PREV, 0, true, 6400, 6499);
        e.recheck_stop(PREV, 0, true, 5000, 6500);
        e.recheck_stop(PREV, 0, false, 6400, 6500);
        e.recheck_stop(PREV, 0, true, 6600, 6500);
        e.recheck_stop(PREV, -1, true, 6400, 6500);
        assert!(e.late_turn.is_some());
        e.recheck_stop(PREV, 0, true, 6400, 6500);
        assert!(e.late_turn.is_none());
        e.late_turn = Some(PREV);
        e.stopped_correction = Some(7000);
        e.recheck_stop(PREV, 1, true, 7100, 7100);
        e.recheck_stop(PREV, 0, true, 9000, 9000);
        assert!(e.late_turn.is_some());
        e.stopped_correction = Some(9500);
        e.recheck_stop(PREV, 0, true, 10000, 11501);
        assert!(e.late_turn.is_some());
        e.recheck_stop(
            Id {
                step: PREV.step + 1,
                ..PREV
            },
            0,
            true,
            12000,
            12000,
        );
        assert!(e.late_turn.is_some());
        assert!(e.stopped_correction.is_none());
    }

    #[test]
    fn uncertain_boundary_drops_the_old_colour_without_granting_a_new_one() {
        for increase in [1, 5, 15, 20] {
            let mut e = at_light();
            assert_eq!(e.counted(5, 5 + increase, 14, false, 8000, 1000), 2);
            assert_eq!(e.hold(Some(NEXT), LIMITS), 0);
            assert!(e.reached && e.turn_made);
        }
        let mut e = at_light();
        e.driven = ticks(5);
        assert_eq!(e.counted(5, 5, 0, false, 8000, 1000), 0);
        assert_eq!(e.hold(Some(NEXT), LIMITS), 3);
        assert_eq!(e.counted(5, 5, 12, false, 8000, 1000), 2);
        assert_eq!(e.hold(Some(NEXT), LIMITS), 0);
        let mut e = at_light();
        e.driven = ticks(10);
        assert_eq!(e.counted(5, 5, 0, false, 8000, 1000), 2);
        assert_eq!(e.hold(Some(NEXT), LIMITS), 0);
    }

    #[test]
    fn decreasing_after_silence_needs_sustained_measured_progress() {
        for current in [-1, 0, 3, 10, 36] {
            let mut e = at_light();
            e.driven = ticks(140);
            e.countdown_floor = 72;
            assert_eq!(e.counted(60, 5, current, false, 8000, 1000), 0);
        }
        let mut e = at_light();
        e.travel(60, 9000, 9000, 36);
        e.travel(60, 9000, 19000, 36);
        assert_eq!(e.counted(60, 5, 36, false, 19000, 9000), 1);
        assert!(!e.reached);
        for slow in [-1, 0, 3] {
            let mut e = at_light();
            e.travel(60, 9000, 9000, 36);
            e.travel(60, 9000, 14000, slow);
            e.travel(60, 9000, 19000, 36);
            assert_eq!(e.counted(60, 5, 36, false, 19000, 9000), 0);
        }
    }
}
