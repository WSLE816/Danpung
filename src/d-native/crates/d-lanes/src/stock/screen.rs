// SPDX-License-Identifier: GPL-3.0-or-later
//! State of Navi's two independent OEM callbacks. A passive strip may be
//! remembered, but only a live, empty AA slot may get a recommendation.
//! No Android object or JNI reference is kept here. Successful Binder
//! deliveries are acknowledged separately from the decision to draw.

use super::{Stock, Strip, MAX_AGE_MS, REJOIN_MS};
use crate::estimate;

pub(crate) const FRAME: i32 = 16;
pub(crate) const DISTANCE: i32 = 17;
pub(crate) const TICK: i32 = 18;
pub(crate) const RESET: i32 = 19;
const NONE: i32 = 0;
const AA: i32 = 1;
const PASSIVE: i32 = 2;
const WAIT_AA: i32 = 3;
const STALE_MS: i64 = 15000;
const PAIR_MS: i64 = 1500;
const LAYOUT_MS: i64 = 60000;
const DEPART_MS: i64 = 3000;
const ANSWER_MS: i64 = 250;

// Instructions for DanpungStockLanes. The two writes are independent:
// failure to deliver one must not re-emit the other.
const KEEP: i32 = 1;
const SCHEDULE: i32 = 2;
const OFFER: i32 = 4;
const WITHDRAW: i32 = 8;
const CLEAR_FRAME: i32 = 16;
const CLEAR_LABEL: i32 = 32;
const PASS: i32 = 64;
const REPAINT: i32 = 128;
const LABEL: i32 = 256;
const RAW: i32 = 512;
const COVERED: i32 = 1024;
const SAMPLE: i32 = 2048;
const HAS_FRAME: i32 = 4096;
const END: i32 = 8192;
const HELD: i32 = 16384;
const RESUMED: i32 = 32768;
const NEW_JUNCTION: i32 = 65536;
const CHECK_LABEL: i32 = 131072;

type Label = [i32; 4];

pub(crate) fn meters(v: &[i32]) -> i32 {
    match v {
        [d @ 0..=65534, 0, 0, 0, ..] => *d,
        [d @ 0..=65534, 1, dec @ 0..=9, 0, ..] => {
            d.wrapping_mul(1000).wrapping_add(dec.wrapping_mul(100))
        }
        _ => -1,
    }
}

// A phone frame may carry the recommendation on a secondary arrow.
pub(super) fn recommended(v: &[u8]) -> i32 {
    let [0xf1, n @ 0..=16, _, ..] = v else {
        return -1;
    };
    let Some((head, arrows)) = v.split_at_checked(19) else {
        return -1;
    };
    let count = usize::from(*n);
    if arrows.len() / 3 < count {
        return -1;
    }
    for (state, arrow) in head
        .iter()
        .skip(3)
        .zip(arrows.as_chunks::<3>().0)
        .take(count)
    {
        for (j, &symbol) in arrow.iter().enumerate() {
            if symbol != 0 && state.wrapping_shr((j as u32) << 1) & 3 == 2 {
                return 1;
            }
        }
    }
    0
}

fn recent(now: i64, at: i64, limit: i64) -> bool {
    (0..=limit).contains(&now.saturating_sub(at))
}

pub(super) struct Screen {
    generation: i32,
    owner: i32,
    checked: i64,
    confirmed: i64,
    measured: i64,
    ended: i64,
    label: Option<Label>,
    delivered: Option<Label>,
    phone_at: i64,
    shown: bool,
    labelled: bool,
    paired: bool,
    rejoining: bool,
    holding: bool,
    departed: Option<i64>,
}

impl Screen {
    pub(super) const EMPTY: Self = Self {
        generation: -1,
        owner: NONE,
        checked: 0,
        confirmed: 0,
        measured: 0,
        ended: 0,
        label: None,
        delivered: None,
        phone_at: 0,
        shown: false,
        labelled: false,
        paired: false,
        rejoining: false,
        holding: false,
        departed: None,
    };
    fn stop_hold(&mut self) {
        self.holding = false;
        self.departed = None;
    }
    pub(super) fn accepted(&mut self, stamp: i64) {
        self.shown = true;
        self.phone_at = stamp;
    }
    pub(super) fn labelled(&mut self) {
        self.delivered = self.label;
        self.labelled = self.label.is_some();
    }
}

struct Event {
    kind: i32,
    now: i64,
    target: i32,
    generation: i32,
    projection: bool,
    enabled: bool,
    next: i32,
    free: bool,
    phone_at: i64,
    speed: i32,
    label: Label,
}

impl Event {
    fn read(kind: i32, data: &[i32], now: i64, phone_at: i64) -> Option<Self> {
        let &[target, generation, projection, mode, cp, aa, lanes, special, speed, a, b, c, d] =
            data
        else {
            return None;
        };
        let enabled = matches!(mode, 1 | 2);
        let projection = projection == 1;
        let next = if cp != 0 {
            NONE
        } else if !projection || !enabled {
            PASSIVE
        } else if aa == 0 {
            WAIT_AA
        } else if (0..=16).contains(&lanes) && (0..=1).contains(&special) {
            AA
        } else {
            NONE
        };
        Some(Self {
            kind,
            now,
            target,
            generation,
            projection,
            enabled,
            next,
            free: cp == 0 && aa == 1 && lanes == 0 && special == 0,
            phone_at,
            speed: if (-1..=510).contains(&speed) {
                speed
            } else {
                -1
            },
            label: [a, b, c, d],
        })
    }
}

impl Stock {
    fn release(&mut self, clear: bool) -> i32 {
        let mut out = 0;
        if clear && self.screen.owner == AA {
            if self.screen.shown {
                out |= CLEAR_FRAME;
            }
            if self.screen.labelled {
                out |= CLEAR_LABEL;
            }
        }
        self.screen.shown = false;
        self.screen.labelled = false;
        self.screen.delivered = None;
        self.delivered = Strip::EMPTY;
        self.screen.stop_hold();
        estimate::update(estimate::FORGET, &mut [], &[], 0, 0);
        out
    }

    fn end_owner(&mut self, clear: bool) -> i32 {
        let visible = self.screen.shown || self.screen.labelled;
        let mut out = self.release(clear) | WITHDRAW | NEW_JUNCTION;
        if visible {
            out |= END;
        }
        estimate::update(estimate::END, &mut [], &[], 0, 0);
        self.screen.paired = false;
        self.screen.rejoining = self.input.len != 0;
        out
    }

    fn drop_pair(&mut self, clear: bool) -> i32 {
        let out = self.end_owner(clear);
        *self = Self::EMPTY;
        out
    }

    fn bind(&mut self, e: &Event, flags: &mut i32) -> bool {
        let last = if self.input.len == 0 {
            self.measured_at
        } else {
            self.input_at
        };
        if self.screen.owner != NONE
            && (e.target != 1
                || self.screen.generation != e.generation
                || e.next == NONE
                || !recent(e.now, self.screen.checked, STALE_MS)
                || self.screen.owner == WAIT_AA && !recent(e.now, last, PAIR_MS))
        {
            *flags |= self.drop_pair(false);
        }
        if e.kind == TICK && self.screen.owner == NONE
            || e.generation < 0
            || e.target < 0
            || e.next == NONE
        {
            return false;
        }
        self.screen.generation = e.generation;
        self.screen.checked = e.now;
        // lt changes on a phone lane write. A heartbeat alone is not a handover.
        if self.screen.shown
            && e.next == AA
            && e.phone_at >= 0
            && e.phone_at != self.screen.phone_at
        {
            self.screen.phone_at = e.phone_at;
            self.screen.delivered = None;
            self.delivered = Strip::EMPTY;
        }
        if self.screen.owner == AA && e.next != AA {
            *flags |= self.end_owner(e.projection && !e.enabled && e.free);
        }
        self.screen.owner = if e.next == WAIT_AA && self.screen.rejoining {
            PASSIVE
        } else {
            e.next
        };
        true
    }

    fn hold(&mut self, e: &Event, flags: &mut i32) -> bool {
        let s = &mut self.screen;
        if s.owner == AA
            && e.free
            && s.shown
            && self.input.len != 0
            && self.meters > 0
            && s.label.is_some()
            && recent(e.now, self.input_at, MAX_AGE_MS)
            && recent(e.now, self.measured_at, MAX_AGE_MS)
        {
            *flags |= SAMPLE;
            if !s.holding
                && e.speed == 0
                && recent(e.now, self.measured_at, REJOIN_MS)
                && recent(e.now, s.confirmed, LAYOUT_MS)
            {
                s.holding = true;
                *flags |= HELD;
            }
            if s.holding && e.speed >= 0 {
                if e.speed > 0 && s.departed.is_none() {
                    s.departed = Some(e.now);
                }
                if s.departed.is_none_or(|at| recent(e.now, at, DEPART_MS)) {
                    return true;
                }
            }
        }
        s.stop_hold();
        false
    }

    fn valid(&self, now: i64, held: bool) -> bool {
        recent(now, self.input_at, MAX_AGE_MS)
            && (held || recent(now, self.screen.confirmed, LAYOUT_MS))
    }

    fn picture(&mut self, e: &Event, frame: &[u8], flags: &mut i32) {
        let Some(next) = Strip::copy(frame) else {
            *flags |= self.drop_pair(e.projection && e.free);
            return;
        };
        if self.input.changed(frame) {
            self.screen.stop_hold();
            estimate::update(estimate::STRIP, &mut [], &[], 0, 0);
            if !recent(e.now, self.measured_at, PAIR_MS) {
                self.screen.label = None;
            }
            if self.screen.owner == PASSIVE {
                self.screen.paired = false;
            }
        }
        self.input = next;
        self.input_at = e.now;
        self.screen.confirmed = e.now;
        self.screen.rejoining = self.screen.owner == PASSIVE;
        if self.screen.owner == AA {
            *flags |= OFFER;
            if e.free {
                *flags |= PASS | CHECK_LABEL;
            } else {
                *flags |= self.release(false);
            }
        }
    }

    fn distance(&mut self, e: &Event, flags: &mut i32) {
        let next = meters(&e.label);
        if next < 0 {
            *flags |= self.drop_pair(e.projection && e.free);
            return;
        }
        let mut held = self.hold(e, flags);
        if self.input.len != 0 && !self.valid(e.now, held && next <= self.meters) {
            *flags |= self.drop_pair(e.projection && e.free);
            if !self.bind(e, flags) {
                return;
            }
            held = false;
        }
        let label_fresh = recent(e.now, self.measured_at, REJOIN_MS);
        let last = if self.input.len == 0 { -1 } else { self.meters };
        let sample = [
            last,
            next,
            e.speed,
            i32::from(recent(e.now, self.measured_at, PAIR_MS)),
        ];
        let movement = estimate::update(
            estimate::COUNT,
            &mut [],
            &sample,
            e.now,
            self.screen.measured,
        );
        if movement < 0 {
            *flags |= self.drop_pair(false);
            return;
        }
        if movement == 1 {
            self.screen.stop_hold();
            *flags |= NEW_JUNCTION;
            let recent_picture =
                self.input_at > self.measured_at && recent(e.now, self.input_at, PAIR_MS);
            if !recent_picture {
                self.screen.confirmed = e.now;
            }
            self.screen.ended = if recent_picture && self.screen.label.is_none() {
                0
            } else {
                e.now
            };
        } else if held && next > last && !label_fresh {
            self.screen.stop_hold();
            estimate::update(estimate::FORGET, &mut [], &[], 0, 0);
        } else if self.input.len != 0 && next < last && (held || label_fresh) {
            self.screen.confirmed = e.now;
            if held {
                self.screen.stop_hold();
                *flags |= RESUMED;
            }
        }
        if next != self.meters || self.screen.label.is_none() {
            self.screen.measured = e.now;
        }
        self.screen.label = Some(e.label);
        self.meters = next;
        self.measured_at = e.now;
        self.screen.paired = next > 0 && e.enabled;
        if self.screen.owner == AA && self.input.len != 0 {
            if !e.free {
                *flags |= self.release(false);
            } else if self.screen.shown {
                if movement != 0 {
                    *flags |= REPAINT;
                }
                *flags |= CHECK_LABEL;
            }
        }
    }

    fn tick(&mut self, e: &Event, flags: &mut i32) {
        if self.screen.owner == WAIT_AA {
            return;
        }
        let held = self.hold(e, flags);
        let valid = if self.input.len == 0 {
            recent(e.now, self.measured_at, PAIR_MS)
        } else {
            self.valid(e.now, held)
        };
        if !valid {
            *flags |= self.drop_pair(e.projection && e.free);
            return;
        }
        if !held && !recent(e.now, self.measured_at, REJOIN_MS) {
            self.screen.label = None;
        }
        if self.input.len == 0 || self.screen.owner != AA {
            return;
        }
        if self.screen.rejoining {
            if !self.screen.paired
                || self.screen.label.is_none()
                || self.meters <= 0
                || !recent(e.now, self.measured_at, REJOIN_MS)
            {
                return;
            }
            self.screen.rejoining = false;
        }
        *flags |= OFFER | COVERED;
        if e.free {
            *flags |= REPAINT | CHECK_LABEL;
        } else if self.screen.shown || self.screen.labelled {
            *flags |= self.release(false);
        }
    }

    fn event(&mut self, e: &Event, input: &[u8], data: &mut [i32]) -> i32 {
        if e.kind == RESET {
            return self.drop_pair(false);
        }
        let mut flags = 0;
        if self.bind(e, &mut flags) {
            match e.kind {
                FRAME => self.picture(e, input, &mut flags),
                DISTANCE => self.distance(e, &mut flags),
                TICK => self.tick(e, &mut flags),
                _ => return -1,
            }
        }
        if self.screen.owner == NONE {
            return flags;
        }
        flags |= KEEP;
        if self.screen.owner != PASSIVE || e.enabled {
            flags |= SCHEDULE;
        }
        if self.input.len > 0 {
            flags |= HAS_FRAME;
        }
        // Fixed words keep this freestanding DSO independent of libc memcmp.
        let changed = match (self.screen.label, self.screen.delivered) {
            (Some([a, b, c, d]), Some([w, x, y, z])) => (a ^ w) | (b ^ x) | (c ^ y) | (d ^ z) != 0,
            (None, None) => false,
            _ => true,
        };
        if flags & CHECK_LABEL != 0 && changed {
            flags |= LABEL;
        }
        if self.screen.ended != 0
            && self.input_at < self.screen.ended
            && recent(e.now, self.screen.ended, ANSWER_MS)
        {
            flags |= RAW;
        }
        let Some(out) = data.first_chunk_mut::<9>() else {
            return -1;
        };
        let [a, b, c, d] = self.screen.label.unwrap_or([-1, 0, 0, 0]);
        *out = [
            self.screen.owner,
            self.meters,
            self.screen.measured as i32,
            (self.screen.measured >> 32) as i32,
            a,
            b,
            c,
            d,
            i32::from(self.screen.shown),
        ];
        flags
    }
}

pub(crate) fn dispatch(op: i32, input: &[u8], data: &mut [i32], now: i64, lt: i64) -> i32 {
    let Some(event) = Event::read(op & !estimate::RESET, data, now, lt) else {
        return -1;
    };
    super::locked(|store| {
        if op & estimate::RESET != 0 {
            *store = Stock::EMPTY;
            estimate::update(estimate::RESET | estimate::END, &mut [], &[], 0, 0);
        }
        store.event(&event, input, data)
    })
}
