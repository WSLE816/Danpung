// SPDX-License-Identifier: GPL-3.0-or-later
//! Pure conversion of a requested value to a compare-before-write plan. No
//! Binder or socket access. DCore independently checks the live car state.

use super::{
    catalog::{
        Limits,
        Pair::{self, *},
        ACTUATORS,
    },
    state::{cooling, Sample, MAX_AC_ON, MAX_HEAT},
};
use d_climate_wire::dcc4::{ops, word as w};

pub(super) const NO_VALUE: i32 = 7;
pub(super) const NO_POLICY: i32 = 8;
const OTHER_CHANGE: i32 = 13; // DanpungCarControl.R_OTHER
pub(super) const WRONG_KIND: i32 = -1;
pub(super) const OUT_OF_RANGE: i32 = -2;

impl Limits {
    pub(super) fn target(self, pair: Pair, kind: i32, raw: i32) -> i32 {
        if pair == MaxAc && self.steps & super::catalog::MAX_AC_SESSION != 0 {
            return match (kind, raw) {
                (3, 0 | 1) => raw,
                (3, _) => OUT_OF_RANGE,
                _ => WRONG_KIND,
            };
        }
        if (pair as usize) >= ACTUATORS.len() {
            return OUT_OF_RANGE;
        }
        if pair.value_kind() != kind {
            return WRONG_KIND;
        }
        match pair {
            Auto | Power if !matches!(raw, 0 | 1) => OUT_OF_RANGE,
            _ if kind == 3 => i32::from(raw != 0),
            DriverTemp | PassengerTemp => {
                // Accept the phone's conversion of the advertised Fahrenheit
                // endpoints, rounding to a half degree before bounding.
                let c = f32::from_bits(raw as u32);
                let (low, high, min, max) = match self.temperature_profile() {
                    0 | 1 => (16.0, 28.5, 33, 55),
                    2 => (16.5, 32.5, 34, 64),
                    _ => (17.0, 27.0, 34, 54),
                };
                if !(low..=high).contains(&c) {
                    return OUT_OF_RANGE;
                }
                ((c * 2.0 + 0.5) as i32).max(min).min(max)
            }
            Direction => {
                if (1..=3).contains(&raw) {
                    raw
                } else {
                    OUT_OF_RANGE
                }
            }
            _ => match self.range(pair) {
                Some((min, max)) if (min..=max).contains(&raw) => {
                    if raw < 0 {
                        cooling(raw.wrapping_neg())
                    } else {
                        raw
                    }
                }
                _ => OUT_OF_RANGE,
            },
        }
    }

    pub(super) fn limit(self, pair: Pair) -> i32 {
        if pair as usize >= ACTUATORS.len() {
            return 0;
        }
        if pair == SteeringHeat
            || (pair.seat().is_some() && self.range(pair).is_some_and(|(_, max)| max == 2))
        {
            2
        } else {
            3
        }
    }
}

impl Sample<'_> {
    fn seat_goal(&self, pair: Pair, level: i32, target: i32) -> Option<(u8, usize, i32)> {
        let seat = pair.seat()?;
        let (min, max) = self.limits.range(pair)?;
        let wire = if target > MAX_HEAT {
            MAX_HEAT.wrapping_sub(target)
        } else {
            target
        };
        if wire < 0 || (wire == 0 && (self.limits.cooling_only(pair) || level > MAX_HEAT)) {
            if min == 0 || wire < min {
                return None;
            }
            return Some((
                ops::SET_DRIVER_VENT.checked_add(seat)?,
                w::DRIVER_VENT.checked_add(seat as usize)?,
                wire.wrapping_neg(),
            ));
        }
        if target > max {
            return None;
        }
        // OEM two-step heat uses words 1 and 3. When a delayed capability
        // read reveals three steps, AA's second step remains the real 2.
        let goal = if max == 2 && target == 2 && !self.three_steps(seat, false) {
            3
        } else {
            target
        };
        Some((
            ops::SET_DRIVER_HEAT.checked_add(seat)?,
            w::DRIVER_HEAT.checked_add(seat as usize)?,
            goal,
        ))
    }

    /// Returns [DCC4 operation, expected car word or packed (current, goal), next level].
    #[cfg(any(not(target_os = "android"), test))]
    pub(super) fn plan(&self, pair: Pair, target: i32) -> Result<[i32; 3], i32> {
        self.plan_from(pair, target, self.level(pair))
    }

    /// The worker compares the measured level even when planning is refused.
    /// Return it with the retry limit so a JNI call cannot mix two snapshots.
    pub(super) fn inspection(&self, pair: Pair, target: i32) -> (i32, [i32; 5]) {
        let current = self.level(pair);
        let limit = self.limits.limit(pair);
        match self.plan_from(pair, target, current) {
            Ok([op, expected, next]) => (0, [op, expected, next, current, limit]),
            Err(reason) => (reason, [0, 0, 0, current, limit]),
        }
    }

    /// MAX A/C takes one step per confirmed sample. Words 5 and 6 carry the
    /// original and expected whole settings. Word 7 identifies the actuator
    /// to poll. An empty successful plan means the request is complete.
    pub(super) fn max_ac_plan(
        &self,
        target: i32,
        before: i32,
        expected: i32,
    ) -> Result<[i32; 8], i32> {
        if !matches!(target, 0 | 1) || !(0..=2).contains(&self.words[w::STATUS]) {
            return Err(NO_POLICY);
        }
        let state = self.max_ac_state().ok_or(NO_POLICY)?;
        if expected == -1 {
            if (target == 1) == (state == MAX_AC_ON) {
                return Ok([0; 8]);
            }
        } else if state != expected {
            return Err(OTHER_CHANGE);
        }
        let saved = if target == 1 && expected == -1 {
            state
        } else {
            before
        };
        if saved == -1 {
            return Err(OTHER_CHANGE);
        }
        if saved & !0x3f != 0 || !(1..=8).contains(&(saved & 15)) || saved == MAX_AC_ON {
            return Err(NO_POLICY);
        }
        let goal = if target == 1 { MAX_AC_ON } else { saved };
        let change = state ^ goal;
        let (pair, mask, level) = if change & 32 != 0 {
            (Ac, 32, goal >> 5)
        } else if change & 16 != 0 {
            (Recirculation, 16, (goal >> 4) & 1)
        } else if change != 0 {
            (Fan, 15, goal & 15)
        } else {
            return Ok([0; 8]);
        };
        let current = self.level(pair);
        let [op, word, next] = self.plan_from(pair, level, current)?;
        let after = (state & !mask) | (goal & mask);
        Ok([
            op,
            word,
            next,
            current,
            self.limits.limit(pair),
            saved,
            after,
            pair as i32,
        ])
    }

    fn plan_from(&self, pair: Pair, target: i32, current: i32) -> Result<[i32; 3], i32> {
        if pair as usize >= ACTUATORS.len() {
            return Err(NO_POLICY);
        }
        if current < 0 {
            return Err(NO_VALUE);
        }
        if target < 0 || (matches!(pair, Auto | Power) && target > 1) {
            return Err(NO_POLICY);
        }
        let (op, word, goal) = match pair {
            DriverTemp | PassengerTemp if self.temperature(target) < 0 => return Err(NO_POLICY),
            DriverTemp => (ops::SET_DRIVER_TEMP, w::TEMP_HALF_C, target),
            PassengerTemp => (ops::SET_PASS_TEMP, w::PASSENGER_TEMP_HALF_C, target),
            Fan if target <= 8 => (ops::SET_FAN, w::FAN, target),
            Direction if (1..=3).contains(&self.words[w::VENT_MODE]) => {
                let mode = match target {
                    1 => 1,
                    2 => 3,
                    3 => 2,
                    _ => return Err(NO_POLICY),
                };
                (ops::SET_VENT_MODE, w::VENT_MODE, mode)
            }
            SteeringHeat if target <= self.limits.steering_max().min(self.words[w::STEER_MAX]) => {
                (ops::SET_STEER_HEAT, w::STEER_HEAT, target)
            }
            Ac => (ops::AC_TOGGLE, w::AC, 0),
            Auto => (ops::AUTO_TOGGLE, w::AUTO, 0),
            Recirculation => (ops::RECIRCULATION_TOGGLE, w::RECIRCULATION, 0),
            Dual => (ops::SYNC_TOGGLE, w::SYNC, 0),
            FrontDefrost => (ops::FRONT_DEFROST_TOGGLE, w::FRONT_DEFROST, 0),
            RearDefrost => (ops::REAR_DEFROST_TOGGLE, w::REAR_DEFROST, 0),
            Power => (ops::POWER_TOGGLE, w::FAN, 0),
            _ => self.seat_goal(pair, current, target).ok_or(NO_POLICY)?,
        };
        // SYNC may provide a display value without a passenger word to compare.
        let value = *self.words.get(word).ok_or(NO_VALUE)?;
        if value < 0 {
            return Err(NO_VALUE);
        }
        if !self.permitted(op) {
            return Err(NO_POLICY);
        }
        let (expected, next) = if op >= ops::SET_DRIVER_TEMP {
            (((value & 255) << 8) | (goal & 255), target)
        } else {
            (value, 1i32.wrapping_sub(current))
        };
        Ok([i32::from(op), expected, next])
    }
}
