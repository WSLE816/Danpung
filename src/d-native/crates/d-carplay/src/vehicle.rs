// SPDX-License-Identifier: GPL-3.0-or-later
//! Typed CarPlay climate mapping. Ported from Danpung DCoreCpMap.java and
//! ClimateMap.java, derived from CarPlay Ultra-Lite 1.0.0 (cp-climate
//! contributors) and LIVI by Lasse Heitgres. The DCore server owns writes.
//! Both the plan and the last read before sending are independently checked.
use d_common::contract_generated::dcc4::{ops::*, REPLY_WORDS};
use d_danpung_cp::version::{accessory_revision, accessory_version_code};

mod commands;
mod catalog;
pub(super) use catalog::images;
mod diagnostic;
mod delivery;
mod level;
mod worker;
pub(crate) mod client;
pub(super) mod frame;
mod peer;
mod preview;
mod request;
mod state;
mod telemetry;
mod volume;

const SLOTS: usize = 40;
const HOLD: i64 = 2500;
pub(super) const MAX_WORDS: usize = REPLY_WORDS + 2 * 80 * 4;
type Words = [i32; REPLY_WORDS];
// Snapshot: iid, type, value, reserved. Goal: op, target, zone, may_start.
// Input properties: iid, type, high word, low word. Type 3 uses IEEE bits.
type Row = [i32; 4];
const BOOL: i32 = 1;
const NUM: i32 = 2;
const TEMP: i32 = 3;
const KNOWN: i32 = 1 << 28;
const ON: i32 = 1 << 29;
const NEW_RANGE: i32 = 1 << 30;
const DRIVER: i32 = 519;
const DRIVER_ZONE: i32 = 564;
const PASSENGER: i32 = 533;
const PASSENGER_ZONE: i32 = 567;
const DRIVER_TEMP: i32 = 520;
const PASS_TEMP: i32 = 534;
const HVAC: i32 = 514;
const AC: i32 = 515;
const MAX_AC: i32 = 516;
const MAX_DEFROST: i32 = 517;
const FAN_ON: i32 = 524;
const FAN: i32 = 525;
const FAN_AUTO: i32 = 526;
const INTAKE: i32 = 528;
const AUTO: i32 = 530;
const SYNC: i32 = 538;
const FRONT: i32 = 541;
const REAR: i32 = 545;
const UPPER: i32 = 549;
const UPPER_AUTO: i32 = 550;
const LOWER: i32 = 559;
const LOWER_AUTO: i32 = 560;
const STEER: i32 = 571;
const HEAT: [i32; 4] = [1026, 1030, 1034, 1038];
const VENT: [i32; 2] = [1042, 1046];

struct Output {
    values: [Row; SLOTS],
    count: usize,
}

impl Output {
    fn new() -> Self {
        Self {
            values: [[0; 4]; SLOTS],
            count: 0,
        }
    }

    fn push(&mut self, row: Row) -> Option<()> {
        *self.values.get_mut(self.count)? = row;
        self.count = self.count.wrapping_add(1);
        Some(())
    }

    fn publish(self, target: &mut [i32]) -> Option<i32> {
        let (rows, _) = target.as_chunks_mut::<4>();
        if self.count > rows.len() {
            return None;
        }
        for (dest, src) in rows.iter_mut().zip(self.values.iter()).take(self.count) {
            *dest = *src;
        }
        Some(self.count as i32)
    }

    fn flag(&mut self, iid: i32, value: bool) -> Option<()> {
        self.push([iid, BOOL, i32::from(value), 0])
    }

    fn number(&mut self, iid: i32, value: i32) -> Option<()> {
        self.push([iid, NUM, value, 0])
    }

    fn seat(&mut self, iid: i32, level: i32, steps: i32) -> Option<()> {
        let limit = maximum(steps, iid);
        if (0..=limit).contains(&level) {
            self.number(iid, level)?;
            self.flag(iid.wrapping_add(1), level != 0)?;
        }
        Some(())
    }
}

fn maximum(steps: i32, iid: i32) -> i32 {
    let bit = match iid {
        1026 => 0,
        1030 => 1,
        STEER => 2,
        1034 => 3,
        1038 => 4,
        1042 => 5,
        1046 => 6,
        _ => return -1,
    };
    (if iid == STEER { 1i32 } else { 2i32 }).wrapping_add((steps >> bit) & 1)
}

fn permits(w: &Words, op: u8) -> bool {
    w[17] >= 0 && w[17] & 1i32.wrapping_shl(u32::from(op)) != 0
}

fn driver_only(w: &Words) -> bool {
    matches!(w[0], 0..=2) && matches!(w[15], 0 | 1) && permits(w, DRIVER_ONLY_TOGGLE)
}

fn passenger_fan(w: &Words) -> bool {
    w[15] == 0
        && w[2] == 0
        && driver_only(w)
        && w[17] & (KNOWN | ON) == KNOWN
        && permits(w, POWER_TOGGLE)
}

fn profile(w: &Words) -> i32 {
    if w[17] < 0 {
        5
    } else {
        (w[17] >> 20) & 7
    }
}

fn in_range(range: i32, kind: i32, raw: i64) -> bool {
    if range == 0 {
        return true;
    }
    if kind != TEMP {
        return false;
    }
    let half = f64::from_bits(raw as u64) * 2.0;
    let (low, high) = state::bounds(range);
    let (lo, hi) = (f64::from(low), f64::from(high));
    (lo..=hi).contains(&half) && half == f64::from(half as i32)
}

fn can_write(w: &Words, caps: i32, iid: i32, kind: i32, raw: i64) -> bool {
    if matches!(iid, DRIVER_TEMP | PASS_TEMP) {
        let p = profile(w);
        if p == 3 || !in_range(p.min(3), kind, raw) {
            return false;
        }
        return if iid == DRIVER_TEMP {
            (32..=65).contains(&w[1])
        } else {
            caps & 16 != 0 && (32..=65).contains(&w[8])
        };
    }
    let is_bool = kind == BOOL && matches!(raw, 0 | 1);
    if iid == SYNC {
        return is_bool
            && caps & (1 << 10) != 0
            && matches!(w[14], 0 | 1)
            && permits(w, SYNC_TOGGLE);
    }
    let bit = match iid {
        DRIVER => 3,
        PASSENGER => 4,
        DRIVER_ZONE => 5,
        PASSENGER_ZONE => 6,
        _ => return true,
    };
    if !is_bool
        || caps & (1 << bit) == 0
        || w[17] < 0
        || w[17] & KNOWN == 0
        || !matches!(w[7], 1 | 2)
    {
        return false;
    }
    let fan = (0..=8).contains(&w[2]) && permits(w, POWER_TOGGLE);
    if matches!(iid, DRIVER | DRIVER_ZONE) {
        return fan;
    }
    if !matches!(w[15], 0 | 1) {
        return false;
    }
    if w[17] & ON != 0 {
        return driver_only(w);
    }
    raw == 0 || fan && w[2] == 0 && (w[15] == 1 || driver_only(w))
}

fn allowed(w: &Words, caps: i32, op: u8, value: i32, zone: i32, may_start: bool) -> bool {
    if matches!(op, SET_DRIVER_TEMP | SET_PASS_TEMP) {
        let id = if op == SET_DRIVER_TEMP {
            DRIVER_TEMP
        } else {
            PASS_TEMP
        };
        return can_write(w, caps, id, TEMP, (f64::from(value) / 2.0).to_bits() as i64);
    }
    if zone == 0 {
        return true;
    }
    let fan = op == SET_FAN;
    let target = if fan { value > 0 } else { value == 0 };
    if !can_write(w, caps, zone, BOOL, i64::from(target)) {
        return false;
    }
    let on = w[17] & ON != 0;
    if matches!(zone, DRIVER | DRIVER_ZONE) {
        return on != target;
    }
    if fan {
        return passenger_fan(w);
    }
    on || may_start
}

fn expected(op: u8, value: i32, current: i32) -> i32 {
    let max = if op == AUTO_TOGGLE { 1 } else { 255 };
    if current == value || !(0..=max).contains(&current) || !(0..=max).contains(&value) {
        return -1;
    }
    if op < SET_DRIVER_TEMP {
        current
    } else {
        (current << 8) | value
    }
}

fn readings(w: &Words, caps: i32, out: &mut Output) -> Option<()> {
    if !(0..=2).contains(&w[0]) {
        return Some(());
    }
    let blowing = w[2] > 0;
    let known = w[17] >= 0 && w[17] & KNOWN != 0;
    let fan_known = (0..=8).contains(&w[2]);
    let inferred = blowing || w[15] == 1 && caps & (1 << 6) != 0 && w[17] >= 0;
    let on = if known {
        w[17] & ON != 0
    } else {
        blowing || driver_only(w)
    };
    if known || fan_known && inferred {
        for id in [HVAC, DRIVER, DRIVER_ZONE] {
            out.flag(id, on)?;
        }
    }
    // Maintain the OEM snapshot order for both modern and legacy replies.
    if known && matches!(w[15], 0 | 1) {
        out.flag(PASSENGER, on && w[15] == 0)?;
        out.flag(PASSENGER_ZONE, on && w[15] == 0)?;
    }
    if fan_known {
        out.flag(FAN_ON, blowing)?;
        out.number(FAN, w[2])?;
        if !known && matches!(w[15], 0 | 1) && (blowing || w[15] == 1) {
            out.flag(PASSENGER, w[15] == 0)?;
            out.flag(PASSENGER_ZONE, w[15] == 0)?;
        }
    }
    for (id, temp) in [(DRIVER_TEMP, w[1]), (PASS_TEMP, w[8])] {
        if (32..=65).contains(&temp) {
            out.push([id, TEMP, temp, 0])?;
        }
    }
    if matches!(w[9], 0 | 1) {
        out.flag(AC, w[9] == 1)?;
    }
    if matches!(w[10], 0 | 1) {
        out.flag(AUTO, w[10] == 1)?;
        out.flag(FAN_AUTO, w[10] == 1)?;
    }
    if matches!(w[11], 0 | 1) {
        out.flag(MAX_DEFROST, w[11] == 1)?;
        out.number(FRONT, w[11])?;
    }
    if matches!(w[16], 0 | 1) {
        out.number(REAR, w[16])?;
    }
    if matches!(w[12], 0 | 1) {
        out.flag(INTAKE, w[12] == 1)?;
    }
    if matches!(w[14], 0 | 1) {
        out.flag(SYNC, w[14] == 1)?;
    }
    if matches!(w[13], 0..=4 | 10) {
        if w[13] != 0 {
            out.flag(UPPER, matches!(w[13], 1 | 2))?;
            out.flag(LOWER, matches!(w[13], 2..=4))?;
        }
        out.flag(UPPER_AUTO, w[13] == 0)?;
        out.flag(LOWER_AUTO, w[13] == 0)?;
    }
    let steps = caps >> 22;
    for (id, level) in HEAT.into_iter().zip([w[3], w[4], w[5], w[6]]) {
        let two = maximum(steps, id) == 2;
        if two && level == 2 {
            continue;
        }
        out.seat(id, if two && level == 3 { 2 } else { level }, steps)?;
    }
    for (id, level) in VENT.into_iter().zip([w[18], w[19]]) {
        out.seat(id, level, steps)?;
    }
    if matches!(w[25], 1 | 2) && (0..=w[25]).contains(&w[24]) {
        out.number(STEER, w[24])?;
    }
    Some(())
}

fn version(iid: u16, mask: u32) -> i32 {
    (i32::from(accessory_revision(iid,mask))<<16) | i32::from(accessory_version_code(iid,mask))
}

pub(super) const fn writes(op: i32) -> bool {
    matches!(op, 1..=3 | 24..=26 | 124 | 40 | 54..=57 | 61 | 63 | 64 | 66 | 69 | 146..=148 | 99 | 141 | 143 | 144 | 103 | 106..=108 | 110 | 114 | 120 | 129 | 130 | 132 | 133 | 136 | 137 | 151)
}

pub(super) fn dispatch(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i32> {
    let words = || <&Words>::try_from(&*data).ok();
    let result = match op {
        1..=3 | 132 => {
            let (w, values) = data.split_first_chunk::<REPLY_WORDS>()?;
            let mut out = Output::new();
            if op == 1 {
                readings(w, a, &mut out)?;
            } else {
                commands::build(op, w, values, a, b, c, x, &mut out)?;
            }
            if op == 132 {
                let (header, rows) = data.split_first_chunk_mut::<2>()?;
                let count = out.publish(rows)?;
                return commands::compact(header, rows, count, 0);
            }
            return out.publish(data);
        }
        4 => i32::from(can_write(words()?, a, b, c, x)),
        5 => i32::from(allowed(
            words()?,
            a,
            u8::try_from(b).ok()?,
            c,
            i32::try_from(x).ok()?,
            y == 1,
        )),
        6 => i32::from(driver_only(words()?)),
        7 => expected(u8::try_from(a).ok()?, b, c),
        8 => version(u16::try_from(a).ok()?, b as u32),
        126 => return catalog::selection(a,b,c,x),
        127 => return catalog::version(x,a,b),
        128 => return catalog::characteristic(a,b,c,x),
        9 => maximum(a, b),
        10 => i32::from(
            HEAT.into_iter()
                .chain(VENT)
                .any(|id| id.wrapping_add(1) == a),
        ),
        11 => i32::from(in_range(a, b, x)),
        20..=27 | 113..=117 | 122..=124 | 143 | 149 => return volume::dispatch(op, a, b, c, data, x, y),
        30..=34 => return peer::decide(op, a, b, c, data),
        40 => return telemetry::sample(data, a != 0 || b != c),
        41..=44 => return telemetry::dispatch(op, a, b, x),
        45..=49 | 51 => return state::dispatch(op, a, b, c, data, x, y),
        52..=57 => return worker::dispatch(op, a, b, c, data, x, y),
        58 => return super::policy::producer::session(a, b, c, x),
        59 => i32::from(super::policy::producer::sync_default(a, b)),
        145 => return super::policy::producer::publication(a,b,c,x,y),
        150 if data.is_empty() && (b,c,x,y)==(0,0,0,0) => match a { 0 | 1 => a, _ => -1 },
        60 => super::policy::phone_pref(a),
        61 => return telemetry::audio(a, b, c, data, x, y),
        62 => return telemetry::due(a, x, y),
        63 => return preview::keys(data),
        64 => return preview::plan(data, a == 1),
        66..=83 => return request::dispatch(op,a,b,c,data,x,y),
        84 => return frame::capacity(a,b,c),
        85 => frame::clock(a,x,y),
        86..=98 => return client::dispatch(op,a,b,c,data,x,y),
        99 if a == 2 => return diagnostic::update(a,b,diagnostic::reading(c,y),data,x),
        99 => return diagnostic::update(a,b,c,data,x),
        140 if y==0 => request::control(a,b,x),
        100 => diagnostic::checkpoint(a,b),
        129 => return diagnostic::traffic(a,b,c,data,x),
        130 => return client::pump(a,b,c,data,x),
        144 if (a,b,c,x,y) == (0,0,0,0,0) => return client::timing(data),
        131 if a >= 0 && b >= 0 => {
            let slots = a.min(80).checked_add(b.min(80))?.max(SLOTS as i32);
            (REPLY_WORDS as i32).checked_add(slots.checked_mul(4)?)?
        }
        133 => {
            let (header, rows) = data.split_first_chunk_mut::<2>()?;
            let count = header[0];
            return commands::compact(header, rows, count, a);
        }
        134 => i32::from(commands::key(a, b) & c != 0),
        135 => request::write(a, b, c, x, y),
        136 => return request::history(data),
        137 if matches!(x,0|1) && y==0 => return frame::grant(a,b,c,data),
        #[cfg(target_os = "android")]
        139 if matches!(a,-1|1) && b == 0 && c == 0 && x == 0 && y == 0 && data.is_empty() =>
            crate::arm::map_zoom(a),
        138 if data.is_empty() =>
            return crate::nav_audio::guidance::access(a as u32, level::admit(a,b,c,y)?,c,x),
        101 => diagnostic::publish(a,b,c,x),
        141 => return level::gain_sample(a,b,crate::nav_audio::guidance::LEVEL.receipt(c as u32),data,x),
        103 => return level::step(a,b,c,data,x,y),
        104 => level::reading(a,x),
        105 => return level::bytes(data),
        106 => return preview::convert(data, a == 1),
        107..=112 | 151 => return delivery::dispatch(op,a,b,c,data,x,y),
        120 => return frame::bind(a,b,c,data),
        118 | 119 | 121 => return frame::stream(op,a,b,c,data),
        148 => return telemetry::cadence(a,b,c,data,x,y),
        147 => return request::demo(a,b,c,data,x,y),
        146 => {
            let [tries, missing] = data else { return None };
            if a < 0 || !matches!(b, 0 | 1) { return None; }
            *tries = tries.saturating_add(a).clamp(0, 9999);
            *missing = missing.saturating_add(b).clamp(0, 9999);
            1
        }
        142 => frame::next_generation(a),
        _ => return None,
    };
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bad_or_short_snapshots_cannot_publish_partial_results() {
        let mut w = [0; 26];
        assert_eq!(dispatch(1, 0, 0, 0, &mut w, 0, 0), None);
        assert_eq!(w, [0; 26]);
        for stage in 0..=2 {
            assert_eq!(dispatch(137,stage,-1,0,&mut [0;3],3,0),None);
        }
        w[0] = 3;
        assert_eq!(dispatch(1, 0, 0, 0, &mut w, 0, 0), Some(0));
        assert_eq!(dispatch(5, -1, 22, 1, &mut w[..25], 533, 1), None);
        assert_eq!(dispatch(7, 12, 3, 0, &mut [], 0, 0), Some(-1));
    }

    #[test]
    fn driver_and_passenger_require_fresh_observations() {
        let mut w = [0; 26];
        let caps = (1 << 4) | (1 << 3);
        w[7] = 1;
        w[17] = KNOWN | (1 << POWER_TOGGLE) | (1 << DRIVER_ONLY_TOGGLE);
        assert!(passenger_fan(&w));
        assert!(allowed(&w, caps, SET_FAN, 1, PASSENGER, true));
        assert!(!allowed(&w, caps, DRIVER_ONLY_TOGGLE, 0, PASSENGER, false));
        w[17] |= ON;
        assert!(!allowed(&w, caps, SET_FAN, 1, PASSENGER, true));
        assert!(allowed(&w, caps, DRIVER_ONLY_TOGGLE, 0, PASSENGER, false));
        w[17] = -1;
        assert!(!can_write(&w, caps, PASSENGER, BOOL, 1));
    }
}
