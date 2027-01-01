// SPDX-License-Identifier: GPL-3.0-or-later
//! AA display filter. A GPM receiver owns one frame under its existing monitor.
//! No clock, route data, receiver pointers or mutable globals cross sessions.
use super::route::native_route_delta;
use core::{ffi::c_void, mem::MaybeUninit, ptr::null_mut};
use d_kitkat_rt::jni::{JniEnv, JniLocalFrameGuard};

const PASS: i32 = 0;
const NAME: i32 = 1;
const LOW: i32 = 2;
const PAIR: i32 = 3;
const RISE: i32 = 4;
const FAR: i32 = 5;
const KEEP: i32 = 6;
const TURN: i32 = 1;
const RENAME: i32 = 2;
const MOVE: i32 = 10;
const QUIET: i64 = 5000;
const CONFIRM: i64 = 2000;
// Maximum observed consecutive camera samples without a real distance.
const ALERTS: i32 = 3;
const WORDS: usize = 160;

use d_kitkat_rt::{record, words::Record};

// The VM reports equality against each live state. Rust assigns one of
// eight slots, retaining at most seven between calls. Route text stays local.
record!(Sample {
    at: i64,
    speed: i32,
    epoch: i64,
    step: i64,
    seconds: i64,
    kind: i32,
    code: i32,
    meters: i32,
    id: i32,
    position: bool,
    bare: bool
});
record!(Policy {
    paired: bool,
    confirm: bool,
    margin: i32,
    base: i32,
    long_from: i32,
    extra: i32,
    pair_ms: i32,
    hold_ms: i32,
    gap: i32,
    gap_seconds: i32,
    enabled: bool
});
record!(Filter {
    epoch: i64,
    step: i64,
    measured: i64,
    previous: i64,
    travel: i64,
    heard: i64,
    stood: i64,
    still: bool,
    id: i32,
    kind: i32,
    code: i32,
    meters: i32,
    candidate: i32,
    first: i64,
    renamed: i64,
    waiting: i32,
    deadline: i64,
    released: i64,
    crossed: bool,
    risen: bool,
    late: bool,
    real: Sample,
    before: Sample,
    steady: bool,
    row: i32,
    last: Sample,
    alert: Sample,
    beyond: Sample,
    alert_id: i32,
    alerted: bool,
    queue_step: i64,
    queue_seconds: i64,
    total: i32,
    moved: bool,
    foreign: bool,
    alert_ended: bool
});

impl Sample {
    fn present(self) -> bool {
        self.id != 0
    }
    // Silence with unchanged ETA accounts for at most one heartbeat.
    fn since(self, i: Self) -> i64 {
        if i.seconds == self.seconds {
            self.at.max(i.at.saturating_sub(QUIET))
        } else {
            self.at
        }
    }
}
impl Policy {
    fn change(self, from: i32, at: i64, i: Sample) -> i32 {
        self.delta(from, i.meters, i.at.saturating_sub(at), i.speed, false)
    }
    fn delta(self, from: i32, to: i32, ms: i64, speed: i32, road: bool) -> i32 {
        let (base, extra, margin) = if road {
            (10, 0, 0)
        } else {
            (self.base, self.extra, self.margin)
        };
        native_route_delta(
            null_mut(),
            null_mut(),
            from,
            to,
            ms.clamp(-1, 600000) as i32,
            speed,
            base,
            self.long_from,
            extra,
            margin,
        )
    }
}

impl Filter {
    fn cancel(&mut self) {
        self.waiting = PASS;
        self.alerted = false;
        self.queue_step = 0;
        self.queue_seconds = 0;
        self.first = 0;
        self.deadline = 0;
        self.candidate = -1;
    }
    // A missing main receipt only invalidates what was on screen.
    fn reset(&mut self) {
        self.cancel();
        self.released = 0;
        self.measured = -1;
        self.total = -1;
        self.moved = false;
        self.previous = -1;
        self.travel = 0;
        self.meters = -1;
        self.renamed = 0;
        self.crossed = false;
        self.risen = false;
        self.foreign = false;
        self.id = 0;
    }
    fn forget(&mut self) {
        self.released = 0;
        self.stood = 0;
        self.still = false;
        self.real = Sample::default();
        self.before = Sample::default();
        self.alert_ended = false;
        self.alert = Sample::default();
        self.beyond = Sample::default();
        self.last = Sample::default();
        self.alert_id = 0;
        self.steady = false;
        self.row = 0;
    }
    fn retained(&self) -> Option<i32> {
        let mut mask = 0;
        for id in [
            self.id,
            self.real.id,
            self.before.id,
            self.alert.id,
            self.beyond.id,
            self.last.id,
            self.alert_id,
        ] {
            if !(0..=8).contains(&id) {
                return None;
            }
            if id != 0 {
                mask |= 1_i32.checked_shl(id as u32)?;
            }
        }
        Some(mask)
    }
    fn advance(&mut self, now: i64, speed: i32) {
        if self.previous < 0 || now < self.previous {
            return;
        }
        let dt = now.saturating_sub(self.previous);
        if self.still && speed == 0 && dt <= 10000 {
            self.stood = self.stood.saturating_add(dt);
        }
        self.still = speed == 0;
        if (1..511).contains(&speed) {
            self.travel = self
                .travel
                .saturating_add(dt.min(QUIET).saturating_mul(i64::from(speed)));
        }
        self.previous = now;
        self.crossed |=
            self.meters > 0 && self.travel >= i64::from(self.meters).saturating_mul(3600);
    }
    fn passed(&mut self, i: Sample) -> bool {
        self.advance(i.at, i.speed);
        self.crossed || self.measured < 0 || i.at < self.measured
    }
    fn confirm(&mut self, i: Sample, p: Policy) -> bool {
        if !i.position || i.meters < 0 {
            return self.foreign;
        }
        self.advance(i.at, i.speed);
        let other = self.is_alert(i, p);
        self.foreign = other && !self.passes(i, p);
        if other {
            self.mark(i, p)
        } else {
            self.trust(i, p);
            self.stood = 0;
        }
        // A rounded repeat can carry a new ETA, but cannot renew motion.
        if !(self.measured >= 0
            && i.at >= self.measured
            && self.epoch == i.epoch
            && self.step == i.step
            && self.code == i.code
            && self.meters == i.meters)
        {
            self.epoch = i.epoch;
            self.step = i.step;
            self.code = i.code;
            self.kind = i.kind;
            self.id = i.id;
            self.meters = i.meters;
            self.measured = i.at;
            self.previous = i.at;
            self.travel = 0;
            self.crossed = false;
            self.risen = false;
        }
        self.heard = i.at;
        self.released = 0;
        self.foreign
    }
    fn trust(&mut self, mut i: Sample, p: Policy) {
        let known = self.real.present() && self.real.epoch == i.epoch;
        if known && self.resumes(i, p) {
            self.alert_id = self.real.id;
            self.real = self.before;
        }
        let r = self.real;
        let same = known && i.id == r.id;
        let jumped = known && self.off(i, p) != 0;
        let fits = !jumped
            && (same
                || known
                    && (i.id == self.alert_id
                        || i.kind == RENAME
                            && r.kind != TURN
                            && i.seconds > 0
                            && i.seconds == r.seconds));
        if fits && !same {
            // The step's own distance can arrive under a camera name.
            i = Sample {
                step: r.step,
                kind: r.kind,
                code: r.code,
                bare: r.bare,
                id: r.id,
                ..i
            };
        } else if !same {
            self.alert_id = if jumped && r.seconds == i.seconds {
                r.id
            } else {
                0
            };
        }
        let mut proved = i.kind == TURN
            || jumped && r.seconds == i.seconds && self.row <= -ALERTS && self.follows(i, p);
        if !fits || self.row < 0 {
            self.row = 0;
        }
        if self.row == 0 || i.at > self.last.at {
            self.row = self.row.saturating_add(1);
        }
        self.last = i;
        proved |= fits && (self.steady || self.row > ALERTS || r.seconds != i.seconds);
        self.before = if !proved && jumped && self.steady {
            r
        } else if !proved && fits {
            self.before
        } else {
            Sample::default()
        };
        self.steady = proved;
        self.alert_ended = false;
        self.alert = Sample::default();
        // A camera can be the very first distance. Keep the farther candidate's
        // own deadline while two unproven road distances alternate at rest.
        if !known || jumped || r.seconds != i.seconds || proved {
            self.beyond = Sample::default();
        }
        self.real = i;
    }
    fn resumes(&self, i: Sample, p: Policy) -> bool {
        self.before.present()
            && i.id == self.before.id
            && i.id != self.real.id
            && p.change(self.before.meters, self.before.at, i) == 0
    }
    fn offset(&self, from: Sample, i: Sample, p: Policy) -> i32 {
        let at = from.since(i);
        if self.real.kind == TURN || i.seconds != self.real.seconds {
            return p.change(from.meters, at, i);
        }
        let kmh = i.speed.max(from.speed.clamp(0, MOVE));
        if kmh > 0
            && from.meters >= 1000
            && from.meters % 100 == 0
            && from.meters.saturating_sub(i.meters) == 100
        {
            return 0;
        }
        p.delta(from.meters, i.meters, i.at.saturating_sub(at), kmh, true)
    }
    fn off(&self, i: Sample, p: Policy) -> i32 {
        let delta = self.offset(self.real, i, p);
        if delta == 0 && self.real.kind == TURN && i.bare {
            self.driven(i, p)
        } else {
            delta
        }
    }
    fn driven(&self, i: Sample, p: Policy) -> i32 {
        let r = self.real;
        if i.meters > r.meters && i.seconds > r.seconds {
            return p.change(self.meters, self.measured, i);
        }
        let way = (self.travel.clamp(0, 0x40000000) as i32) / 3600;
        let adjusted = i.meters.max(r.meters.min(i.meters.saturating_add(way)));
        let moving = i.at.saturating_sub(r.at).saturating_sub(self.stood).max(0);
        p.delta(r.meters, adjusted, moving, i.speed, false)
    }
    fn passes(&self, i: Sample, p: Policy) -> bool {
        (i.id == self.real.id || !self.steady && i.meters > self.real.meters)
            && p.change(self.real.meters, self.real.since(i), i) == 0
    }
    fn follows(&self, i: Sample, p: Policy) -> bool {
        self.last.present() && i.id == self.last.id && self.offset(self.last, i, p) == 0
    }
    fn mark(&mut self, i: Sample, p: Policy) {
        if self.alert_ended || !self.alert.present() || self.passes(i, p) {
            self.alert = i;
            self.alert_ended = false;
        }
        if !self.beyond.present() && self.off(i, p) > 0 {
            self.beyond = i;
        }
        if self.row > 0 || !self.follows(i, p) {
            self.row = 0;
        }
        if self.row == 0 || i.at > self.last.at {
            self.row = self.row.saturating_sub(1);
        }
        self.last = i;
        if i.id != self.real.id && (self.steady || self.off(i, p) < 0) {
            self.alert_id = i.id;
        }
    }
    fn is_alert(&self, i: Sample, p: Policy) -> bool {
        let r = self.real;
        if !r.present()
            || !i.position
            || i.meters < 0
            || i.epoch != r.epoch
            || i.at < r.at
            || i.seconds <= 0
            || r.seconds <= 0
        {
            return false;
        }
        let turn = r.kind == TURN;
        let own = i.id == r.id;
        if (own && turn) || (!own && i.kind != RENAME) {
            return false;
        }
        let time = if self.alert.present() {
            self.alert.seconds
        } else {
            r.seconds
        };
        if !self.steady
            && self.row <= -ALERTS
            && i.at > self.last.at
            && (0..MOVE).contains(&i.speed)
            && self.follows(i, p)
        {
            return false;
        }
        if i.seconds == time {
            if !own
                && turn
                && (if i.id == self.alert_id {
                    i.meters != r.meters
                } else {
                    i.bare
                })
            {
                return true;
            }
        } else if !turn
            || self.crossed
            || self.alert.present() && (!i.bare || self.driven(i, p) == 0)
            || i.seconds > time
            || time
                .saturating_sub(i.seconds)
                .saturating_sub(3)
                .saturating_mul(1000)
                > i.at.saturating_sub(r.at)
        {
            return false;
        }
        self.off(i, p) != 0 && !self.resumes(i, p)
    }
    fn hides(&self, i: Sample, p: Policy) -> bool {
        if !p.paired || !self.is_alert(i, p) || self.passes(i, p) {
            return false;
        }
        let farther = self.off(i, p) > 0;
        if farther && !p.confirm {
            return false;
        }
        let from = if farther && self.beyond.present() {
            self.beyond
        } else {
            self.alert
        };
        let clears = self.foreign || i.speed >= MOVE && (self.real.kind != TURN || self.crossed);
        let since = if clears {
            self.real.at.min(from.at)
        } else {
            from.at
        };
        self.alert_ended || !from.present() || i.at.saturating_sub(since) < i64::from(p.hold_ms)
    }
    fn wait_for(&mut self, action: i32, i: Sample, ms: i64) -> i32 {
        if self.waiting == PASS {
            self.first = i.at;
        }
        self.waiting = action;
        self.candidate = i.meters;
        self.deadline = self.first.saturating_add(ms);
        action
    }
    // A passed turn gets one chance to confirm an increase. Do not hold the
    // next position when tunnel integration has already taken over.
    fn recheck(&self, i: Sample, p: Policy, tunnel: bool) -> bool {
        (!tunnel || !i.position)
            && p.confirm
            && i.step == self.step
            && i.code == self.code
            && (if self.waiting == RISE {
                i.at < self.deadline
            } else {
                self.waiting == PASS && !self.risen && i.at.saturating_sub(self.heard) <= QUIET
            })
    }
    // Compare the length *after* the turn. Phones round totals from 1 km
    // to hundreds. A nearby second turn can then have the same road name.
    fn same_way(&self, meters: i32, total: i32) -> bool {
        let allowance = if self.total.max(total) < 1000 {
            20
        } else {
            120
        };
        self.total >= self.meters
            && total >= meters
            && meters >= 0
            && self.meters >= 0
            && self
                .total
                .saturating_sub(self.meters)
                .abs_diff(total.saturating_sub(meters))
                <= allowance
    }

    fn receipt(&mut self, i: Sample, p: Policy, total: i32, same_stamp: bool) -> bool {
        self.moved = self.measured >= 0
            && self.epoch == i.epoch
            && self.step == i.step
            && (!self.same_way(i.meters, total)
                || i.meters > self.meters.saturating_add(5)
                || self.moved && same_stamp);
        self.total = total;
        self.confirm(i, p)
    }

    fn same_turn(&self, i: Sample, p: Policy, total: i32, flags: i32) -> bool {
        flags & 4 != 0
            && !self.moved
            && self.same_way(i.meters, total)
            && i.meters <= self.meters.saturating_add(p.base)
            && (self.total.max(total) < 1000
                || i.meters >= 120
                || flags & 8 != 0 && i.meters <= self.meters)
    }

    fn decide(&mut self, i: Sample, p: Policy, flags: i32, queued_eta: i64, total: i32) -> i32 {
        let tunnel = flags & 1 != 0;
        let shown = flags & 2 != 0;
        let same = i.step == self.step && i.code == self.code;
        let own = same || i.id == self.id;
        if !i.position && (i.kind != RENAME || own) {
            self.renamed = 0;
        }
        if !p.enabled
            || i.epoch != self.epoch
            || self.measured < 0
            || i.at < self.measured
            || self.meters <= 0
        {
            self.cancel();
            return PASS;
        }
        // A return to the displayed road or turn ends a cancelled camera,
        // including one whose last unpaired STATE has already timed out.
        if own && !i.position && !self.foreign && self.alert.present() && i.id != self.alert.id {
            // A state alone can end the old hold. Preserve its ETA as
            // evidence until a position confirms the turn or the next alert.
            self.alert_ended = true;
            if self.steady {
                self.beyond = Sample::default();
            }
        }
        // The timeout belongs to the entire alert sequence. New text,
        // or a turn without a measurement, cannot buy another hold while
        // the previous main write is still in the Handler queue.
        if self.released != 0 && i.step != self.released && i.position {
            // A distinct point after a return to the original instruction
            // is an independent alert. Preserve the previous deadline if
            // only the name changed on a continuous countdown.
            if i.kind != RENAME
                || self.alert_ended
                    && self.last.present()
                    && i.meters >= 0
                    && self.offset(self.last, i, p) != 0
            {
                self.released = 0;
            }
        }
        let spent =
            self.released != 0 || matches!(self.waiting, PAIR | FAR) && i.at >= self.deadline;
        let over = self.passed(i);
        let measure = i.position && i.meters >= 0;
        // A camera may carry either ETA across a Handler queue boundary.
        // Retain the first decision only for repeats of that exact excursion.
        // The queued turn itself is not confirmed until its main receipt.
        let camera = p.paired && !own && measure && i.bare && i.kind == RENAME && i.seconds > 0;
        let repeat = self.queue_step == i.step && self.queue_seconds == i.seconds;
        let hide = !spent && (self.hides(i, p) || camera && (i.seconds == queued_eta || repeat));
        if over
            && !hide
            && (measure || own || i.kind != RENAME || !p.paired)
            && !self.recheck(i, p, tunnel)
        {
            self.cancel();
            return PASS;
        }
        // Timeout and input callbacks may run in either order.
        let retry = i.at >= self.deadline && matches!(self.waiting, RISE | NAME);
        if self.waiting != PASS
            && (i.at < self.first || retry || i.at >= self.deadline && i.position)
        {
            self.cancel();
            if !retry {
                return PASS;
            }
        }
        if hide {
            self.mark(i, p);
        }
        if i.kind == RENAME && !own && p.paired {
            if self.waiting == RISE {
                self.cancel();
            }
            let hold = i64::from(p.hold_ms);
            if hide {
                let far = self.waiting == FAR || self.waiting != PAIR && self.off(i, p) > 0;
                if camera && queued_eta > 0 {
                    self.queue_step = i.step;
                    self.queue_seconds = i.seconds;
                }
                self.alerted = true;
                return self.wait_for(if far { FAR } else { PAIR }, i, hold);
            }
            if !self.alerted || !measure {
                if self.waiting == FAR {
                    return self.wait_for(FAR, i, hold);
                }
                if matches!(self.waiting, PAIR | LOW) {
                    return self.wait_for(PAIR, i, hold);
                }
                if !measure {
                    return self.wait_for(NAME, i, i64::from(p.pair_ms));
                }
            }
            self.alerted = false;
            let under = i.id == self.alert_id;
            let delta = if under && self.kind == TURN {
                self.driven(i, p)
            } else {
                p.change(self.meters, self.measured, i)
            };
            let mut keep = shown && delta == 0 && under;
            if !keep && self.kind == TURN {
                self.alerted = under;
                if delta < 0 && !spent {
                    return self.wait_for(PAIR, i, hold);
                }
                if delta > 0 && !spent && p.confirm {
                    return self.wait_for(FAR, i, hold);
                }
                keep = self.same_turn(i, p, total, flags);
            }
            let from = if self.renamed != 0 {
                self.renamed
            } else if self.waiting == NAME {
                self.first
            } else {
                i.at
            };
            self.cancel();
            if !keep || i.at.saturating_sub(from) >= hold {
                return PASS;
            }
            self.renamed = from;
            return KEEP;
        }
        if own && hide {
            if self.waiting != RISE {
                self.cancel();
            }
            self.late = false;
            self.alerted = true;
            return self.wait_for(RISE, i, CONFIRM);
        }
        if !same {
            self.cancel();
            return PASS;
        }
        if !measure {
            return self.waiting;
        }
        let delta = p.change(self.meters, self.measured, i);
        if self.kind == TURN && p.paired && delta < 0 && !self.crossed {
            if self.waiting != LOW {
                self.cancel();
            }
            return self.wait_for(LOW, i, i64::from(p.pair_ms));
        }
        if (self.kind == TURN || self.crossed) && p.confirm && delta > 0 {
            let second = self.waiting == RISE && self.candidate.abs_diff(i.meters) <= 100;
            if !second {
                self.late = self.waiting != RISE && self.crossed;
                if self.waiting != RISE {
                    self.cancel();
                }
                self.risen = true;
                return self.wait_for(RISE, i, CONFIRM);
            }
        }
        self.cancel();
        PASS
    }
}

// The GPM bridge supplies a raw STATE / POSITION sample in the existing
// receiver frame. Normalize it once. In particular a renamed step can have
// a route total, but it cannot acquire the last turn's distance or ETA.
fn from_phone(words: &mut [i32]) -> Option<i32> {
    let header = words.first_chunk_mut::<32>()?;
    if matches!(header[0], 1 | 2) {
        let (measured, code, distance) = (header[10], header[11], header[12]);
        let (status, roads) = (header[14], header[15]);
        if !matches!(measured, 0 | 1)
            || !matches!(status, 2 | 3)
            || roads < 0
            || (header[0] == 2 && status != 3)
        {
            return None;
        }
        header[10] = super::guidance::family(code);
        header[14] = i32::from(status == 3);
        header[15] = i32::from(roads == 0);
        header[30] = super::guidance::family(header[30]);
        header[31] = super::route_queue::verified_total(measured, distance, header[31]);
        if status != 3 {
            header[8] = -1;
            header[9] = -1;
            header[12] = -1;
        }
    }
    update(words)
}

// Request prefix: operation, Sample, flags, Policy. Only the prefix is public.
// Reply prefix: waiting, deadline, late, measured, meters, maneuver, live slots.
// The rest of the frame always stays with its receiver, even during re-entry.
fn slot(retained: i32, matched: i32) -> Option<i32> {
    if matched != 0 {
        return ((1..=8).contains(&matched) && retained & 1i32.checked_shl(matched as u32)? != 0)
            .then_some(matched);
    }
    // Preserve the historical highest-free order, without ever evicting a
    // receipt referenced by the active, previous or pending alert.
    let vacant = !retained & 0x1fe;
    (vacant != 0).then_some(31i32.wrapping_sub(vacant.leading_zeros() as i32))
}
#[inline(never)]
fn update(words: &mut [i32]) -> Option<i32> {
    let (header, storage) = words.split_at_mut_checked(32)?;
    let mut args = header.iter();
    let op = i32::get(&mut args)?;
    let mut i = Sample::get(&mut args)?;
    let flags = i32::get(&mut args)?;
    let p = Policy::get(&mut args)?;
    let eta = i64::get(&mut args)?;
    let queued_eta = if i32::get(&mut args)? == TURN { eta } else { 0 };
    let total = i32::get(&mut args)?;
    let mut saved = storage.iter();
    let mut f = if bool::get(&mut saved)? {
        Filter::get(&mut saved)?
    } else {
        let mut empty = Filter::default();
        empty.reset();
        empty
    };
    if matches!(op, 1 | 2) {
        i.id = slot(f.retained()?, i.id)?;
    }
    let result = match op {
        1 => f.decide(i, p, flags, queued_eta, total),
        2 => i32::from(f.receipt(i, p, total, flags & 16 != 0)),
        3 => i32::from(f.passed(i)),
        4 => i32::from(
            p.gap != 0
                && i.speed >= 0
                && f.kind == TURN
                && f.meters > 0
                && !f.passed(i)
                && i.at.saturating_sub(f.measured) <= i64::from(p.gap_seconds).saturating_mul(1000),
        ),
        5 => {
            if matches!(f.waiting, PAIR | FAR) {
                f.released = i.step;
            }
            PASS
        }
        6 => {
            f.cancel();
            PASS
        }
        7 => {
            f.reset();
            PASS
        }
        8 => {
            f.forget();
            PASS
        }
        _ => return None,
    };
    let mask = f.retained()?;
    let mut out = header.iter_mut();
    f.waiting.put(&mut out)?;
    f.deadline.put(&mut out)?;
    f.late.put(&mut out)?;
    f.measured.put(&mut out)?;
    f.meters.put(&mut out)?;
    (if f.measured < 0 { -1 } else { f.code }).put(&mut out)?;
    mask.put(&mut out)?;
    i.id.put(&mut out)?;
    let mut save = storage.iter_mut();
    true.put(&mut save)?;
    f.put(&mut save)?;
    Some(result)
}

mod lane;

pub(super) unsafe extern "system" fn native_route_lane(
    env: JniEnv,
    _: *mut c_void,
    data: *mut c_void,
) -> i32 {
    // SAFETY: nativeRouteLane borrows a private int[] on this JNI thread.
    unsafe { apply::<48>(env, data, lane::update) }
}

pub(super) unsafe extern "system" fn native_route_filter(
    env: JniEnv,
    _: *mut c_void,
    data: *mut c_void,
) -> i32 {
    // SAFETY: nativeRouteFilter borrows a private int[] on this JNI thread.
    unsafe { apply::<WORDS>(env, data, from_phone) }
}

unsafe fn apply<const N: usize>(
    env: JniEnv,
    data: *mut c_void,
    handle: fn(&mut [i32]) -> Option<i32>,
) -> i32 {
    // SAFETY: caller supplies the live int[] argument and its owning thread.
    let Ok((_frame, words)) = (unsafe { JniLocalFrameGuard::with_words(&env, data) }) else {
        return -1;
    };
    if words.length() != N as i32 {
        return -1;
    }
    let mut buf = [MaybeUninit::uninit(); N];
    let Ok(words_in) = words.read(0, &mut buf) else {
        return -1;
    };
    let Some(result) = handle(words_in) else {
        return -1;
    };
    if words.write(0, words_in).is_err() {
        return -1;
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    fn turn() -> Sample {
        Sample {
            at: 1010,
            epoch: 1,
            step: 1,
            id: 1,
            kind: TURN,
            code: 8,
            meters: 682,
            position: true,
            seconds: 99,
            ..Sample::default()
        }
    }
    fn policy() -> Policy {
        Policy {
            enabled: true,
            paired: true,
            confirm: true,
            base: 40,
            long_from: 1000,
            margin: 8,
            extra: 100,
            pair_ms: 1500,
            hold_ms: 12000,
            ..Policy::default()
        }
    }
    #[test]
    fn renamed_turn_compares_the_remaining_route_and_rounded_totals() {
        let mut f = Filter::default();
        f.reset();
        let p = policy();
        let t = Sample {
            meters: 50,
            ..turn()
        };
        assert!(!f.receipt(t, p, 900, false));
        // Equal road text is insufficient when the route after the turn changes.
        assert!(f.same_turn(t, p, 920, 4));
        assert!(!f.same_turn(t, p, 921, 4));
        assert!(!f.same_turn(t, p, -1, 4));
        assert!(!f.same_turn(t, p, 900, 0));
        // With rounded totals a new close-by turn is ambiguous.
        f.reset();
        assert!(!f.receipt(t, p, 1000, false));
        assert!(!f.same_turn(t, p, 1000, 4));
        assert!(f.same_turn(t, p, 1000, 12));
        assert!(!f.same_turn(Sample { meters: 51, ..t }, p, 1000, 12));
        let rise = Sample { meters: 56, ..t };
        assert!(!f.receipt(rise, p, 1000, false));
        assert!(!f.same_turn(rise, p, 1000, 12));
        assert!(!f.receipt(rise, p, 1000, true));
        assert!(!f.same_turn(rise, p, 1000, 12));
        assert!(!f.receipt(rise, p, 1000, false));
        assert!(f.same_turn(rise, p, 1000, 12));
    }
    #[test]
    fn detached_alert_does_not_spend_next_deadline() {
        let mut f = Filter::default();
        let p = policy();
        f.reset();
        let t = turn();
        assert!(!f.confirm(t, p));
        let camera = Sample {
            at: 2010,
            step: 2,
            id: 2,
            kind: RENAME,
            code: 2,
            bare: true,
            meters: 341,
            ..t
        };
        assert_eq!(f.decide(camera, p, 0, 0, 5000), PAIR);
        f.cancel();
        assert_eq!(
            f.decide(
                Sample {
                    at: 14500,
                    step: 4,
                    position: false,
                    meters: -1,
                    ..t
                },
                p,
                0,
                0,
                -1
            ),
            PASS
        );
        assert_eq!(
            f.decide(
                Sample {
                    at: 16010,
                    step: 5,
                    id: 3,
                    meters: 650,
                    ..camera
                },
                p,
                0,
                0,
                5000
            ),
            PAIR
        );
        assert_eq!(f.deadline, 28010);
    }
    #[test]
    fn never_recycles_a_retained_identity() {
        for mask in (0..=510).step_by(2) {
            let expected = (1..=8).rev().find(|&id| mask & (1 << id) == 0);
            assert_eq!(slot(mask, 0), expected);
            for id in 1..=8 {
                assert_eq!(slot(mask, id), (mask & (1 << id) != 0).then_some(id));
            }
            assert_eq!(slot(mask, -1), None);
            assert_eq!(slot(mask, 9), None);
        }
    }
    #[test]
    fn raw_observations_match_the_normalized_filter_including_stale_state() {
        for status in [2, 3] {
            for code in 0..=55 {
                for (measured, meters, total, roads) in [
                    (0, 30, 200, 0),
                    (1, 30, 29, 1),
                    (1, 30, 30, 1),
                    (1, -1, 5, 0),
                    (1, 35, 9020, 2),
                ] {
                    let mut frame = [0; WORDS];
                    let mut out = frame.iter_mut();
                    assert_eq!(1.put(&mut out), Some(()));
                    let sample = Sample {
                        kind: measured,
                        code,
                        meters,
                        id: 0,
                        ..turn()
                    };
                    assert_eq!(sample.put(&mut out), Some(()));
                    assert_eq!(0.put(&mut out), Some(()));
                    assert_eq!(policy().put(&mut out), Some(()));
                    frame[14] = status;
                    frame[15] = roads;
                    frame[28] = 5;
                    frame[30] = code;
                    frame[31] = total;
                    let mut reference = frame;
                    reference[10] = super::super::guidance::family(code);
                    reference[14] = i32::from(status == 3);
                    reference[15] = i32::from(roads == 0);
                    reference[30] = reference[10];
                    if measured != 1 || meters < 0 || total < meters {
                        reference[31] = -1;
                    }
                    if status != 3 {
                        reference[8..10].fill(-1);
                        reference[12] = -1;
                    }
                    let expected = update(&mut reference);
                    assert!(expected.is_some());
                    assert_eq!(from_phone(&mut frame), expected);
                    assert_eq!(frame, reference);
                }
            }
        }
        for (op, measured, status, roads) in
            [(1, -1, 3, 1), (1, 1, 1, 0), (1, 1, 3, -1), (2, 1, 2, 1)]
        {
            let mut frame = [0; WORDS];
            frame[0] = op;
            frame[10] = measured;
            frame[14] = status;
            frame[15] = roads;
            assert_eq!(from_phone(&mut frame), None);
        }
    }

    #[test]
    fn one_frame_per_receiver_and_full_width_times() {
        let mut a = [0; WORDS];
        let mut b = [0; WORDS];
        let t = Sample {
            at: (1_i64 << 34) | 1010,
            step: (1_i64 << 32) | 1,
            ..turn()
        };
        for (op, s) in [
            (2, t),
            (
                1,
                Sample {
                    at: t.at.saturating_add(1000),
                    kind: RENAME,
                    step: 2,
                    id: 2,
                    bare: true,
                    meters: 341,
                    ..t
                },
            ),
        ] {
            let mut w = a.iter_mut();
            assert_eq!(op.put(&mut w), Some(()));
            assert_eq!(Sample { id: 0, ..s }.put(&mut w), Some(()));
            assert_eq!(0.put(&mut w), Some(()));
            assert_eq!(policy().put(&mut w), Some(()));
            assert_eq!(update(&mut a), Some(if op == 2 { PASS } else { PAIR }));
        }
        let mut out = a.iter();
        assert_eq!(i32::get(&mut out), Some(PAIR));
        assert_eq!(i64::get(&mut out), Some(t.at.saturating_add(13000)));
        assert_eq!(update(&mut b), None);
        assert_eq!(update(&mut []), None);
    }
}
