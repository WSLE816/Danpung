// SPDX-License-Identifier: GPL-3.0-or-later
//! Ordered CarPlay requests, translated from the Danpung ClimateMap and
//! DCoreCpMap rules (CarPlay Ultra-Lite / LIVI). No device I/O occurs here.
use super::*;

#[derive(Clone, Copy)]
struct Value(i32, i64);
impl Value {
    fn read([_, kind, hi, lo]: Row) -> Self {
        Self(kind, (i64::from(hi) << 32) | i64::from(lo as u32))
    }
    fn flag(self) -> Option<bool> {
        (self.0 == BOOL && matches!(self.1, 0 | 1)).then_some(self.1 != 0)
    }
    fn number(self) -> Option<i64> {
        (self.0 == NUM).then_some(self.1)
    }
    fn temp(self) -> Option<f64> {
        let degrees = f64::from_bits(self.1 as u64);
        (self.0 == TEMP && degrees.is_finite()).then_some(degrees)
    }
}

#[derive(Clone, Copy)]
struct Fields<'a>(&'a [Row]);
impl Fields<'_> {
    fn get(self, id: i32) -> Value {
        self.0
            .iter()
            .find(|v| v[0] == id)
            .copied()
            .map_or(Value(0, 0), Value::read)
    }
    fn has(self, id: i32) -> bool {
        self.0.iter().any(|v| v[0] == id)
    }
}

// The command view retains the numeric DATC/VR vocabulary for protocol
// checks. Live sessions send only DCC4 goals, never an OEM selector.
struct Plan<'a> {
    output: &'a mut Output,
    words: &'a Words,
    changes: Fields<'a>,
    now: Fields<'a>,
    steps: i32,
    raw: bool,
    explicit: bool,
    off: bool,
    max_ac: bool,
}

impl Plan<'_> {
    fn emit(&mut self, command: Row, op: u8, target: i32, zone: i32, start: bool) -> Option<()> {
        let row = if self.raw {
            command
        } else {
            [i32::from(op), target, zone, i32::from(start)]
        };
        self.output.push(row)
    }

    fn vr(&mut self, code: i32, op: u8, value: i32) -> Option<()> {
        let wire = if op == SYNC_TOGGLE {
            value.wrapping_add(1)
        } else {
            value
        };
        self.emit([0, code, wire, 0], op, value, 0, false)
    }

    fn fan(&mut self, requested: i64) -> Option<()> {
        let speed = requested.clamp(0, 8) as i32;
        let wire = if speed == 0 { 0 } else { speed.wrapping_add(1) };
        let zone = if self.changes.has(FAN) || self.changes.has(FAN_ON) || self.max_ac {
            0
        } else if self.changes.has(DRIVER) {
            DRIVER
        } else if self.changes.has(DRIVER_ZONE) {
            DRIVER_ZONE
        } else {
            0
        };
        self.emit(
            [0, 5, wire, 0],
            SET_FAN,
            if zone == 0 { speed } else { speed.min(1) },
            zone,
            false,
        )
    }

    fn passenger(&mut self, off: bool, detected: bool) -> Option<()> {
        if self.raw
            && !off
            && detected
            && !self.explicit
            && self.now.get(HVAC).flag() == Some(false)
            && self.now.get(DRIVER_ZONE).flag() == Some(false)
        {
            self.fan(self.now.get(FAN).number().unwrap_or(1).max(1))?;
        }
        let zone = if self.changes.has(PASSENGER) {
            PASSENGER
        } else {
            PASSENGER_ZONE
        };
        let start = !off && !self.explicit;
        let (op, value) = if start && passenger_fan(self.words) {
            (SET_FAN, 1)
        } else {
            (DRIVER_ONLY_TOGGLE, i32::from(off))
        };
        self.emit([1, 24, i32::from(off), 0], op, value, zone, start)
    }

    fn seat_level(&self, iid: i32) -> Option<i32> {
        let on = self.changes.get(iid.wrapping_add(1)).flag();
        if on == Some(false) {
            return Some(0);
        }
        let level = self.changes.get(iid);
        let requested = if level.0 == 0 && on == Some(true) {
            self.now.get(iid).number().unwrap_or(1).max(1)
        } else {
            level.number()?
        };
        let n = i32::try_from(requested).ok()?;
        (0..=maximum(self.steps, iid)).contains(&n).then_some(n)
    }

    fn seats(&mut self) -> Option<()> {
        for (index, heat) in HEAT.into_iter().enumerate() {
            let h = self.seat_level(heat);
            let v = VENT.get(index).and_then(|&id| self.seat_level(id));
            let seat = match index {
                0 => 0xd5,
                1 => 0xd6,
                2 => -2,
                _ => -3,
            };
            match (h, v) {
                (Some(1..), Some(1..)) | (None, None) => continue,
                (_, Some(level @ 1..)) | (None, Some(level)) => {
                    let high = level == 2 && maximum(self.steps, *VENT.get(index)?) == 2;
                    let wire = if high { 5 } else { level.wrapping_add(2) };
                    self.emit(
                        [2, seat, wire, 1],
                        SET_DRIVER_VENT.wrapping_add(index as u8),
                        level,
                        0,
                        false,
                    )?;
                }
                (Some(level), _) => {
                    let raw = if level == 2 && maximum(self.steps, heat) == 2 {
                        3
                    } else {
                        level
                    };
                    let wire = if raw == 0 { 2 } else { raw.wrapping_add(5) };
                    self.emit(
                        [2, seat, wire, 0],
                        SET_DRIVER_HEAT.wrapping_add(index as u8),
                        raw,
                        0,
                        false,
                    )?;
                }
            }
        }
        Some(())
    }

    fn temperatures(&mut self) -> Option<()> {
        let p = profile(self.words);
        if p == 3 {
            return Some(());
        }
        let modern = self.words[17] & NEW_RANGE != 0;
        for (iid, op) in [(DRIVER_TEMP, SET_DRIVER_TEMP), (PASS_TEMP, SET_PASS_TEMP)] {
            let v = self.changes.get(iid);
            if let Some(c) = v.temp().filter(|_| in_range(p.min(3), v.0, v.1)) {
                let goal = if modern {
                    half(c).clamp(33, 55)
                } else {
                    half(c).clamp(34, 64)
                };
                self.output.push([i32::from(op), goal, 0, 0])?;
            }
        }
        Some(())
    }

    fn run(&mut self, mode: i32) -> Option<()> {
        if !self.raw {
            self.temperatures()?;
        }
        let mut fan_sent = false;
        let mut passenger = false;
        let mut vents = false;
        for &entry in self.changes.0 {
            let id = entry[0];
            let value = Value::read(entry);
            let flag = value.flag();
            let on = i32::from(flag == Some(true));
            match id {
                HVAC | DRIVER | DRIVER_ZONE | FAN_ON | FAN
                    if (id == FAN && value.number().is_some()) || (id != FAN && flag.is_some()) =>
                {
                    if fan_sent || (!self.off && self.max_ac) {
                        continue;
                    }
                    let current = self.now.get(FAN).number().unwrap_or(1).max(1);
                    let target = self.changes.get(FAN).number().unwrap_or(current);
                    self.fan(if self.off { 0 } else { target })?;
                    fan_sent = true;
                }
                AUTO | FAN_AUTO if flag.is_some() => self.vr(8, AUTO_TOGGLE, on)?,
                AC if flag.is_some() => self.vr(9, AC_TOGGLE, on)?,
                MAX_DEFROST if flag.is_some() => self.vr(10, FRONT_DEFROST_TOGGLE, on)?,
                FRONT if value.0 == NUM => {
                    self.vr(10, FRONT_DEFROST_TOGGLE, i32::from(value.1 > 0))?
                }
                REAR if value.0 == NUM => {
                    let heat = i32::from(value.1 > 0);
                    self.emit([3, heat, 0, 0], REAR_DEFROST_TOGGLE, heat, 0, false)?;
                }
                INTAKE if flag.is_some() => self.vr(11, RECIRCULATION_TOGGLE, on)?,
                PASSENGER | PASSENGER_ZONE if flag.is_some() => passenger = true,
                SYNC if flag.is_some() => self.vr(22, SYNC_TOGGLE, on)?,
                MAX_AC if self.max_ac => {
                    if self.off {
                        if !fan_sent {
                            self.fan(0)?;
                            fan_sent = true;
                        }
                    } else {
                        self.vr(9, AC_TOGGLE, 1)?;
                        self.vr(11, RECIRCULATION_TOGGLE, 1)?;
                        self.fan(8)?;
                    }
                }
                DRIVER_TEMP | PASS_TEMP if self.raw => {
                    if let Some(t) = value.temp() {
                        if let Some(cmd) = raw_temperature(id, t, mode) {
                            self.output.push(cmd)?;
                        }
                    }
                }
                UPPER | LOWER => vents = true,
                STEER
                    if value.0 == NUM
                        && (0..=i64::from(maximum(self.steps, STEER))).contains(&value.1) =>
                {
                    let level = value.1 as i32;
                    self.emit([4, level, 0, 0], SET_STEER_HEAT, level, 0, false)?;
                }
                _ => {}
            }
        }
        if passenger && !self.off {
            let off = [PASSENGER, PASSENGER_ZONE]
                .into_iter()
                .any(|i| self.changes.get(i).flag() == Some(false));
            self.passenger(off, mode & 8 != 0)?;
        }
        self.seats()?;
        if vents {
            let upper = self.now.get(UPPER).flag() == Some(true);
            let lower = self.now.get(LOWER).flag() == Some(true);
            if upper || lower {
                self.vr(
                    6,
                    SET_VENT_MODE,
                    if upper && lower {
                        2
                    } else if upper {
                        1
                    } else {
                        3
                    },
                )?;
            }
        }
        Some(())
    }
}

fn round_positive(x: f64) -> i32 {
    let n = x as i32;
    n.saturating_add(i32::from(x - f64::from(n) >= 0.5))
}
fn half(c: f64) -> i32 {
    round_positive(c * 2.)
}

fn raw_temperature(iid: i32, c: f64, mode: i32) -> Option<Row> {
    let driver = iid == DRIVER_TEMP;
    match mode & 3 {
        1 => {
            let h = half(c);
            let raw = if mode & 4 != 0 {
                match h {
                    ..=33 => 1,
                    55.. => 254,
                    _ => h.saturating_sub(28).clamp(6, 26),
                }
            } else {
                h.saturating_sub(28).clamp(6, 36)
            };
            Some([1, if driver { 28 } else { 29 }, raw, 0])
        }
        2 => {
            let f = round_positive(c * 1.8 + 32.).clamp(62, 90);
            Some(if driver {
                [0, 2, f, 2]
            } else {
                [1, 31, f.saturating_sub(56), 0]
            })
        }
        _ => None,
    }
}

#[allow(clippy::too_many_arguments)]
pub(super) fn build(
    op: i32,
    w: &Words,
    values: &[i32],
    steps: i32,
    mode: i32,
    changed: i32,
    present: i64,
    out: &mut Output,
) -> Option<()> {
    let (rows, tail) = values.as_chunks::<4>();
    if !tail.is_empty() || !(0..=80).contains(&changed) || !(0..=80).contains(&present) {
        return None;
    }
    let (changes, rest) = rows.split_at_checked(changed as usize)?;
    let now = Fields(rest.get(..present as usize)?);
    let changes = Fields(changes);
    let power = [HVAC, DRIVER, DRIVER_ZONE, FAN_ON].map(|id| changes.get(id).flag());
    let level = changes.get(FAN).number();
    let max_ac = changes.get(MAX_AC).flag() == Some(true);
    let explicit = power.iter().any(Option::is_some) || level.is_some() || max_ac;
    let off = power.contains(&Some(false)) || level.is_some_and(|n| n <= 0);
    Plan {
        output: out,
        words: w,
        changes,
        now,
        steps,
        raw: op == 3,
        explicit,
        off,
        max_ac,
    }
    .run(mode)
}

// Only an absolute, unzoned goal supersedes another command. Rows keep
// execution order (including MAX A/C) and the same op may occur twice.
pub(super) fn key(op: i32, zone: i32) -> i32 {
    if (1..=32).contains(&op) && zone == 0 {
        1_i32.wrapping_shl(op.wrapping_sub(1) as u32)
    } else {
        0
    }
}

// The JVM owns session/socket identities and its queue monitor. No Java
// command graph or per-pair JNI calls. The header is [row count, op mask].
pub(super) fn compact(
    header: &mut [i32; 2],
    data: &mut [i32],
    count: i32,
    newer: i32,
) -> Option<i32> {
    let (rows, _) = data.as_chunks_mut::<4>();
    if !(0..=SLOTS as i32).contains(&count) {
        return None;
    }
    let changes = rows.get_mut(..count as usize)?;
    let mut mask = 0;
    let mut kept = 0usize;
    for index in 0..changes.len() {
        let row = *changes.get(index)?;
        let bit = key(row[0], row[2]);
        if bit & newer == 0 {
            mask |= bit;
            *changes.get_mut(kept)? = row;
            kept = kept.wrapping_add(1);
        }
    }
    changes.get_mut(kept..)?.fill([0; 4]);
    *header = [kept as i32, mask];
    Some(kept as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pending_prunes_only_absolute_operations_while_preserving_order_and_zones() {
        let mut h = [0; 2];
        let mut rows = [
            11, 1, 0, 0, 14, 2, 0, 1, 14, 3, 2, 1, 22, 4, 0, 0, 32, 0, 0, 0,
        ];
        let original = rows;
        assert_eq!(compact(&mut h, &mut rows, 6, -1), None);
        assert_eq!(rows, original);
        assert_eq!(compact(&mut h, &mut rows, 5, 0), Some(5));
        assert_eq!(h, [5, (1 << 10) | (1 << 13) | (1 << 21) | i32::MIN]);
        assert_eq!(
            compact(&mut h, &mut rows, 5, key(14, 0) | key(32, 0)),
            Some(3)
        );
        assert_eq!(h, [3, (1 << 10) | (1 << 21)]);
        assert_eq!(
            rows,
            [11, 1, 0, 0, 14, 3, 2, 1, 22, 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]
        );
        assert_eq!(compact(&mut h, &mut rows, 3, -1), Some(1));
        assert_eq!(h, [1, 0]);
        assert_eq!(key(0, 0) | key(33, 0) | key(22, 1), 0);
    }

    fn goals(rows: &[Row]) -> Vec<Row> {
        let mut w = [0; 26];
        w[17] = KNOWN | (1 << POWER_TOGGLE) | (1 << DRIVER_ONLY_TOGGLE);
        let mut out = Output::new();
        assert!(build(
            2,
            &w,
            rows.as_flattened(),
            0,
            0,
            rows.len() as i32,
            0,
            &mut out
        )
        .is_some());
        out.values[..out.count].to_vec()
    }
    use std::{vec, vec::Vec};
    #[test]
    fn explicit_off_wins_before_passenger_and_maximum() {
        let mut rows = [
            [DRIVER_ZONE, BOOL, 0, 0],
            [MAX_AC, BOOL, 0, 1],
            [PASSENGER, BOOL, 0, 1],
        ];
        for _ in 0..3 {
            assert_eq!(goals(&rows), vec![[22, 0, 0, 0]]);
            rows.rotate_left(1);
        }
        assert_eq!(
            goals(&[[PASSENGER, BOOL, 0, 1]]),
            vec![[22, 1, PASSENGER, 1]]
        );
    }
    #[test]
    fn conflicting_seat_levels_do_not_generate_a_command() {
        assert!(goals(&[[1026, NUM, 0, 2], [1042, NUM, 0, 1]]).is_empty());
        assert_eq!(goals(&[[1026, NUM, 0, 2]]), vec![[23, 3, 0, 0]]);
        assert_eq!(goals(&[[1042, NUM, 0, 2]]), vec![[28, 2, 0, 0]]);
    }
}
