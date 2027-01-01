// SPDX-License-Identifier: GPL-3.0-or-later
//! Navi warning display. Android owns the latest OEM record, writer
//! receipts and Handler. All times here are elapsed-realtime milliseconds.
use super::standard::level;
use d_kitkat_rt::{record, words::Record};

const RECORD: i32 = 20;
const RANGE: i32 = 21;
const READ: i32 = 22;
const YIELD: i32 = 23;
const CANCEL: i32 = 24;
const ZONE: i32 = 25;
const TICK: i32 = 26;
const RETRY: i32 = 64;
const NO_TIMER: i32 = 128;
const POST: i32 = 256;
const OWN_RELEASE: i32 = 512;
const DISTANCE: i32 = 8;
const RELEASE: i32 = 9;

const EARLY: i64 = 1_200;
const FRESH: i64 = 2_000;
const GONE: i64 = 1_500;
const RANGE_MS: i64 = 15_000;
const PASSED: i32 = 30;
const NEXT: i32 = 0;
const CAMERA: i32 = 1;
const ALERT: i32 = 2;

// Only comparisons of the two private writer receipts cross into Rust.
const ENABLED: i32 = 1;
const PROJECTING: i32 = 2;
const OWNER: i32 = 4;
const PENDING: i32 = 8;
const HAS_RECORD: i32 = 16;
const PUBLISHED: i32 = 32;

// Output actions. A required Handler post is acknowledged separately.
const BIND: i32 = 1;
const QUEUE: i32 = 2;
const WAKE: i32 = 4;
const SCHEDULE: i32 = 8;
const RECHECK: i32 = 16;
const ACTIVE: i32 = 32;
const READABLE: i32 = 64;

struct Input {
    now: i64,
    path: i32,
    cycle: i32,
    flags: i32,
    kmh: i32,
    shown: i32,
}
impl Input {
    fn on(&self, mask: i32) -> bool {
        self.flags & mask == mask
    }
}

pub(super) fn zone(row: &[i32]) -> bool {
    const FIELDS: [usize; 13] = [0, 1, 3, 4, 5, 6, 7, 9, 10, 13, 17, 18, 21];
    FIELDS
        .iter()
        .any(|&i| row.get(i).is_some_and(|&v| v != 0 && v != -1))
        || row.get(19).is_some_and(|&v| !matches!(v, 0 | -1 | 255))
}
fn bar(row: &[i32]) -> i32 {
    row.get(11).copied().unwrap_or(0)
}
fn kind(row: &[i32]) -> i32 {
    if row.get(15) == Some(&1)
        && row.get(21).is_some_and(|&v| v > 0)
        && matches!(row.get(2), Some(0 | 1))
    {
        CAMERA
    } else if zone(row) {
        ALERT
    } else {
        NEXT
    }
}
fn camera(row: &[i32]) -> bool {
    kind(row) == CAMERA && bar(row) == 0
}

record!(Warning {
    initialized: bool,
    pending_at: i64,
    pending_m: i32,
    pending_cycle: i32,
    stock_at: i64,
    measured: i64,
    stop: i64,
    meters: i32,
    scale: i32,
    path: i32,
    cycle: i32,
    suspended: bool,
    gone_at: i64,
    resume: bool,
    counting: bool,
    near: bool,
    whose: i32,
    ended: i64,
    alerts: bool,
    last: i32,
    begun: i64
});

impl Warning {
    fn current(&self, i: &Input) -> bool {
        i.on(ENABLED | OWNER) && self.cycle == i.cycle && i.now >= self.measured
    }
    fn clear(&mut self) {
        self.meters = 0;
        self.suspended = false;
        self.gone_at = -1;
        self.resume = false;
        self.stop = -1;
    }
    fn gone(&mut self, i: &Input) {
        if self.meters <= PASSED || !self.current(i) {
            self.clear();
            return;
        }
        if self.gone_at < 0 {
            self.gone_at = i.now;
        }
        self.suspended = true;
        self.resume = true;
    }
    fn forget(&mut self, now: i64) {
        if self.gone_at >= 0 && !(0..GONE).contains(&now.saturating_sub(self.gone_at)) {
            self.clear();
        }
    }
    fn fresh(&self, now: i64) -> bool {
        self.stock_at >= 0 && (0..=FRESH).contains(&now.saturating_sub(self.stock_at))
    }
    fn waits(&self, i: &Input) -> bool {
        self.resume
            && self.meters > 0
            && self.current(i)
            && if self.gone_at >= 0 {
                (0..GONE).contains(&i.now.saturating_sub(self.gone_at))
            } else {
                self.fresh(i.now)
            }
    }

    // Distinguish a camera distance from a neighboring warning that can
    // arrive ahead of or after the matching record. A negative value means
    // the previous owner is gone, with a short rejoin interval.
    fn assign(&mut self, event: i32, previous: &[i32], now: i64) {
        let age = now.saturating_sub(self.ended);
        if self.whose <= NEXT && age >= GONE {
            self.alerts = false;
        }
        if self.alerts && event != NEXT {
            self.whose = if event == CAMERA && self.whose.unsigned_abs() == 1 {
                CAMERA
            } else {
                ALERT
            };
        } else if self.whose < NEXT {
            if event == CAMERA && age < GONE && self.last > PASSED {
                self.whose = CAMERA;
            }
        } else if self.whose == NEXT {
            if event != CAMERA {
                self.whose = event;
            }
        } else if event != self.whose {
            self.ended = now;
            self.whose = if now.saturating_sub(self.begun) <= EARLY
                || event == ALERT && bar(previous) != 0
            {
                event
            } else {
                self.whose.wrapping_neg()
            };
        }
        self.alerts |= self.whose == ALERT;
    }

    // New owner, timer reversal and increased range all need independent
    // stock evidence. Repeated metres do not refresh the countdown.
    fn sample(&mut self, value: i32, measured: i64, i: &Input) -> i32 {
        if self.meters > 0 && (self.cycle != i.cycle || !i.on(OWNER) || measured < self.measured) {
            self.clear();
        }
        let start = self.counting || self.fresh(i.now) || (1..=PASSED).contains(&self.meters);
        self.counting = false;
        self.stock_at = -1;
        if self.meters > 0 && value <= self.meters {
            if value != self.meters || self.resume {
                self.meters = value;
                self.measured = measured;
                self.suspended = false;
                self.gone_at = -1;
                self.resume = false;
            }
            return 0;
        }
        self.clear();
        if !start {
            return 0;
        }
        self.path = i.path;
        self.cycle = i.cycle;
        self.measured = measured;
        self.meters = value;
        self.scale = value.max(200);
        BIND
    }
    fn record(&mut self, raw: &[i32], old: &[i32], i: &Input) -> i32 {
        let mut actions = 0;
        self.forget(i.now);
        let watched = camera(raw);
        let active = i.on(PROJECTING) && watched;
        if !watched {
            self.counting = false;
        } else if !camera(old) {
            self.counting = true;
        }
        if active {
            self.gone_at = -1;
        } else {
            if i.on(PROJECTING) {
                self.gone(i);
            } else {
                self.clear();
            }
            if i.on(PUBLISHED) {
                actions |= WAKE;
            }
        }
        self.stock_at = if active { i.now } else { -1 };
        self.assign(kind(raw), old, i.now);
        if self.pending_m != 0
            && active
            && (0..=EARLY).contains(&i.now.saturating_sub(self.pending_at))
            && i.on(ENABLED | PENDING)
            && self.pending_cycle == i.cycle
            && i.path != 0
        {
            actions |= self.sample(self.pending_m, self.pending_at, i) | SCHEDULE;
            if !self.alerts {
                self.whose = CAMERA;
            }
        }
        self.pending_m = 0;
        actions
    }

    fn range(&mut self, v: &[i32], old: &[i32], i: &Input) -> i32 {
        let mut actions = 0;
        let metric = matches!(v, [_, _, _, 15, 15, 15, 0, 65535, 15, 15]);
        let km = metric && matches!(v, [1..=i32::MAX, 0..=9, 1, ..]);
        let value = match v {
            [1, 0, 1, ..] if km => 1000,
            [m @ 1..=1000, 0, 0, ..] if metric => *m,
            _ => 0,
        };
        let far = match v {
            &[whole, tenths, unit, ..] if v.len() == 10 && whole != 65535 => {
                self.near = (whole > 0 || tenths > 0) && (unit != 1 || whole < 1 || value > 0);
                if unit == 0 {
                    whole
                } else {
                    whole
                        .wrapping_mul(1000)
                        .wrapping_add(tenths.wrapping_mul(100))
                }
            }
            _ => {
                self.near = false;
                0
            }
        };
        let event = kind(old);
        let on = far <= self.last && self.last.wrapping_sub(far) <= 100;
        if event == ALERT {
            self.alerts = true;
        } else if !on
            || self.whose == CAMERA
                && self.last > PASSED
                && far <= PASSED
                && i.now.saturating_sub(self.begun) > FRESH
        {
            self.alerts = false;
        }
        if !on || self.whose != event {
            self.begun = if far > PASSED { i.now } else { 0 };
        }
        self.whose = event;
        self.last = far;
        self.pending_m = 0;
        self.forget(i.now);
        if v.first() == Some(&65535) {
            self.gone(i);
            self.counting = camera(old);
        } else if value == 0 {
            self.clear();
            self.counting = camera(old) && (km || metric && matches!(v, [0, 0, 0, ..]));
            self.stock_at = -1;
        } else if !i.on(ENABLED | PROJECTING) || i.path == 0 || i.cycle < 0 {
            self.clear();
            self.stock_at = -1;
        } else if !camera(old) {
            if self.gone_at < 0 {
                self.clear();
            }
            if !zone(old) && bar(old) == 0 {
                self.pending_m = value;
                self.pending_at = i.now;
                self.pending_cycle = i.cycle;
                actions |= QUEUE;
            }
        } else {
            actions |= self.sample(value, i.now, i);
        }
        if self.meters > 0 || i.shown > 0 || i.on(PUBLISHED) {
            actions |= SCHEDULE | RECHECK;
        }
        actions
    }
    // A timer consumes only this ignition's range and the latest OEM
    // record. The VM can reserve a callback, but only a successful cluster
    // write may update shown. A release may schedule one fresh retry.
    fn tick(&mut self, i: &Input, shown: &mut i32) -> i32 {
        let retry = i.on(RETRY);
        if !retry && self.meters == 0 && i.shown == 0 {
            return 0;
        }
        if self.cycle != i.cycle || (!i.on(PROJECTING) && i.shown == 0) {
            self.clear();
            *shown = 0;
            return 0;
        }
        if !i.on(PROJECTING) {
            self.clear();
        }
        let next = if i.on(NO_TIMER) { 0 } else { self.level(i) };
        if next == 0 && !(self.suspended && self.current(i)) {
            self.clear();
        }
        let schedule = if next > 0 { POST } else { 0 };
        if !i.on(HAS_RECORD) || !retry && i.shown == next {
            schedule
        } else if next > 0 {
            schedule | DISTANCE
        } else if retry {
            RELEASE
        } else {
            OWN_RELEASE | RELEASE
        }
    }
    fn level(&mut self, i: &Input) -> i32 {
        if self.meters <= 0 || self.suspended || !self.current(i) {
            return 0;
        }
        if i.kmh == 0 {
            self.stop = i.now;
        }
        if i.now.saturating_sub(self.measured.max(self.stop)) >= RANGE_MS {
            self.suspended = true;
            return 0;
        }
        level(self.meters, self.scale, true)
    }
}

/// Request: control words, previous OEM record (22), incoming values
/// (22), then a private record. Nothing is returned for an invalid request.
#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64) -> Option<i32> {
    if op == ZONE {
        return Some(i32::from(zone(v)));
    }
    let (args, data) = v.split_at_mut_checked(10)?;
    let [role, cycle, flags, speed, shown, len, out_role, out_cycle, actions, output] = args else {
        return None;
    };
    let i = Input {
        path: *role,
        cycle: *cycle,
        flags: *flags,
        kmh: *speed,
        shown: *shown,
        now,
    };
    let (previous, data) = data.split_at_mut_checked(22)?;
    let old = if i.on(HAS_RECORD) { &*previous } else { &[] };
    let (raw, mem) = data.split_at_mut_checked(22)?;
    let input = raw.get(..*len as usize)?;
    let mut w = Warning::get(&mut mem.iter())?;
    if !w.initialized {
        w.initialized = true;
        w.stock_at = -1;
        w.gone_at = -1;
    }
    *output = 0;
    *actions = match op {
        RECORD if input.len() == 22 => w.record(input, old, &i),
        RANGE => w.range(input, old, &i),
        READ => {
            *output = w.level(&i);
            0
        }
        YIELD => {
            *output = i32::from(
                i.on(ENABLED)
                    && (zone(input) && (bar(input) != 0 || w.near && w.whose >= NEXT)
                        || w.waits(&i)),
            );
            0
        }
        CANCEL => {
            w.clear();
            0
        }
        TICK => {
            *output = w.tick(&i, shown);
            0
        }
        _ => return None,
    };
    if w.meters > 0 {
        *actions |= ACTIVE;
    }
    if !w.suspended && w.meters > 0 {
        *actions |= READABLE;
    }
    *out_role = w.path;
    *out_cycle = w.cycle;
    w.put(&mut mem.iter_mut())?;
    Some(1)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn input(now: i64) -> Input {
        Input {
            now,
            path: 1,
            cycle: 7,
            flags: ENABLED | PROJECTING | OWNER | PENDING,
            kmh: 30,
            shown: 0,
        }
    }
    fn blank() -> Warning {
        Warning {
            initialized: true,
            gone_at: -1,
            stock_at: -1,
            ..Warning::default()
        }
    }
    fn camera_record() -> [i32; 22] {
        let mut r = [0; 22];
        r[15] = 1;
        r[21] = 3;
        r
    }
    const M: [i32; 10] = [290, 0, 0, 15, 15, 15, 0, 65535, 15, 15];
    #[test]
    fn distance_before_camera_requires_same_receipt_and_cycle() {
        for (age, missing, cycle, valid) in [
            (1200, 0, 7, true),
            (1201, 0, 7, false),
            (-1, 0, 7, false),
            (20, PENDING, 7, false),
            (50, 0, 8, false),
        ] {
            let mut w = blank();
            assert_eq!(w.range(&M, &[], &input(5000)), QUEUE);
            let mut i = input(5000 + age);
            i.flags &= !missing;
            i.cycle = cycle;
            let a = w.record(&camera_record(), &[], &i);
            assert_eq!(a & BIND != 0, valid);
            assert_eq!(w.level(&i), if valid { 100 } else { 0 });
            assert_eq!(w.pending_m, 0);
        }
    }
    #[test]
    fn repeated_metres_do_not_renew_motion_and_a_stop_pauses_expiry() {
        let c = camera_record();
        let mut w = blank();
        w.record(&c, &[], &input(5000));
        assert_ne!(w.range(&M, &c, &input(5000)) & BIND, 0);
        w.range(&M, &c, &input(19000));
        let mut moving = w;
        assert_eq!(moving.level(&input(19999)), 100);
        assert_eq!(moving.level(&input(20000)), 0);
        let stopped = Input {
            kmh: 0,
            ..input(19000)
        };
        assert_eq!(w.level(&stopped), 100);
        assert_eq!(w.level(&input(33999)), 100);
        assert_eq!(w.level(&input(34000)), 0);
    }
    #[test]
    fn warning_timers_must_not_restore_a_camera_into_another_cycle() {
        let mut w = blank();
        w.cycle = 7;
        w.meters = 120;
        w.scale = 350;
        w.measured = 100;
        let mut i = input(120);
        i.flags |= HAS_RECORD;
        let mut shown = 0;
        assert_eq!(w.tick(&i, &mut shown), POST | DISTANCE);
        i.shown = w.level(&i);
        assert_eq!(w.tick(&i, &mut shown), POST);
        let mut stopped = w;
        i.flags |= NO_TIMER;
        assert_eq!(stopped.tick(&i, &mut shown), OWN_RELEASE | RELEASE);
        assert_eq!(stopped.meters, 0);
        i.flags |= RETRY;
        assert_eq!(stopped.tick(&i, &mut shown), RELEASE);
        i.cycle = 8;
        shown = i.shown;
        assert_eq!(w.tick(&i, &mut shown), 0);
        assert_eq!((shown, w.meters), (0, 0));
    }
    #[test]
    fn malformed_input_cannot_bind_and_oem_zone_flags_are_exact() {
        let mut state = [0; 86];
        assert_eq!(dispatch(RECORD, &mut state, 12000), None);
        state[5] = 22;
        assert_eq!(dispatch(RECORD, &mut state[..60], 12000), None);
        assert_eq!(dispatch(RECORD, &mut state, 12000), Some(1));
        assert_eq!(state[8] & BIND, 0);
        let mut row = [-1; 22];
        row[19] = 255;
        assert!(!zone(&row));
        row[19] = 254;
        assert!(zone(&row));
    }
}
