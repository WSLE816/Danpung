// SPDX-License-Identifier: GPL-3.0-or-later
//! A single 26-word DCC4 snapshot. Raw readings, a display fallback and
//! permission to send an operation are independent decisions.

use super::catalog::{
    Limits,
    Pair::{self, *},
    ACTUATORS, CELSIUS, IGNITION_ON,
};
use d_climate_wire::dcc4::{self, ops, word as w};

pub(super) type Words = [i32; dcc4::REPLY_WORDS];
const NEW_TEMP_BIT: i32 = 1 << 30;
pub(super) const UNKNOWN: i32 = -1;
pub(super) const MAX_HEAT: i32 = 3;
pub(super) const MAX_AC_ON: i32 = 0x38;

pub(super) struct Sample<'a> {
    pub(super) words: &'a Words,
    pub(super) limits: Limits,
}

fn measured(value: i32, min: i32, max: i32) -> i32 {
    if (min..=max).contains(&value) {
        value
    } else {
        UNKNOWN
    }
}

pub(super) fn cooling(magnitude: i32) -> i32 {
    if magnitude == 0 {
        0
    } else {
        MAX_HEAT.wrapping_add(magnitude)
    }
}

pub(super) fn mode_allows(mode: i32, op: u8) -> bool {
    (1..64).contains(&op) && (mode == 1 || (mode == 2 && dcc4::MOVING_OPS & (1u64 << op) != 0))
}

impl Sample<'_> {
    pub(super) fn temperature(&self, half: i32) -> i32 {
        let flags = self.words[w::OPERABLE];
        let tag = dcc4::temperature::tag(flags);
        if self.limits.temperature_profile() != 0 && (1..=5).contains(&tag) {
            let (min, max) = dcc4::temperature::bounds(tag);
            measured(half, min, max)
        } else if flags & NEW_TEMP_BIT != 0 {
            measured(half, 33, 55)
        } else {
            measured(half, 34, 64)
        }
    }

    // Presence and three-step flags travel in separate nibbles of SEAT_CAPS.
    // During a late probe a provisional two-step AA slot can see three real
    // steps. Keep the unmodified DCC4 word for the comparison before a write.
    pub(super) fn three_steps(&self, seat: u8, vent: bool) -> bool {
        let caps = self.words[w::SEAT_CAPS];
        if seat >= 4 || caps < 0 {
            return false;
        }
        let both = (if vent { 0x11 } else { 0x1100 }) << seat;
        caps & both == both
    }

    fn seat_level(&self, pair: Pair) -> Option<i32> {
        let index = pair.seat()? as usize;
        let heat = *self.words.get(w::DRIVER_HEAT.checked_add(index)?)?;
        let vent = *self.words.get(w::DRIVER_VENT.checked_add(index)?)?;
        let (low, high) = self.limits.range(pair)?;
        if low < 0 {
            let max = low.wrapping_neg();
            if vent > max && !(vent == 3 && self.three_steps(index as u8, true)) {
                return None;
            }
            if !pair.fixed_cooling() && vent > 0 && heat > 0 {
                return None;
            }
            let vent = vent.min(max);
            if self.limits.cooling_only(pair) {
                return (vent >= 0).then(|| cooling(vent));
            }
            if vent > 0 {
                return Some(cooling(vent));
            }
            if vent < 0 && heat <= 0 {
                return None;
            }
        }
        if high == 3 {
            return Some(measured(heat, 0, 3));
        }
        // Two-step heaters report 0, 1 and 3. Only a live three-step
        // specification can justify a middle reading of 2.
        match heat {
            0 | 1 => Some(heat),
            2 if self.three_steps(index as u8, false) => Some(2),
            3 => Some(2),
            _ => None,
        }
    }

    /// Compressor, recirculation, fan. A stopped fan is readable but not restorable.
    fn max_ac_bits(&self) -> Option<i32> {
        let s = self.words;
        let (ac, intake, fan) = (s[w::AC], s[w::RECIRCULATION], s[w::FAN]);
        (self.limits.steps & super::catalog::MAX_AC_SESSION != 0
            && matches!(ac, 0 | 1)
            && matches!(intake, 0 | 1)
            && (0..=8).contains(&fan))
        .then_some((ac << 5) | (intake << 4) | fan)
    }

    /// Enabling MAX and planning a step require all three writes to be permitted.
    pub(super) fn max_ac_state(&self) -> Option<i32> {
        let state = self.max_ac_bits()?;
        (self.words[w::FRONT_DEFROST] == 0
            && self.words[w::FAN] > 0
            && self.permitted(ops::AC_TOGGLE)
            && self.permitted(ops::SET_FAN)
            && self.permitted(ops::RECIRCULATION_TOGGLE))
        .then_some(state)
    }

    pub(super) fn level(&self, pair: Pair) -> i32 {
        let s = self.words;
        match pair {
            DriverTemp => self.temperature(s[w::TEMP_HALF_C]),
            PassengerTemp if s[w::PASSENGER_TEMP_HALF_C] >= 0 => {
                self.temperature(s[w::PASSENGER_TEMP_HALF_C])
            }
            PassengerTemp if s[w::SYNC] == 1 && s[w::DRIVER_ONLY] == 0 => {
                self.temperature(s[w::TEMP_HALF_C])
            }
            PassengerTemp | Directions => UNKNOWN,
            Fan => measured(s[w::FAN], 0, 8),
            Direction => match s[w::VENT_MODE] {
                1 => 1,
                2 => 3,
                3 => 2,
                4 => 6,
                10 => 4,
                _ => UNKNOWN,
            },
            Ac => measured(s[w::AC], 0, 1),
            MaxAc => self
                .max_ac_bits()
                .map_or(UNKNOWN, |bits| i32::from(bits == MAX_AC_ON)),
            Auto => measured(s[w::AUTO], 0, 1),
            Recirculation => measured(s[w::RECIRCULATION], 0, 1),
            Dual => measured(s[w::SYNC], 0, 1),
            FrontDefrost => measured(s[w::FRONT_DEFROST], 0, 1),
            RearDefrost => measured(s[w::REAR_DEFROST], 0, 1),
            Power => match s[w::FAN] {
                0 => 0,
                1..=8 => 1,
                _ => UNKNOWN,
            },
            SteeringHeat if (1..=2).contains(&s[w::STEER_MAX]) => {
                measured(s[w::STEER_HEAT], 0, s[w::STEER_MAX]).min(self.limits.steering_max())
            }
            SteeringHeat => UNKNOWN,
            Units => CELSIUS,
            Ignition => IGNITION_ON,
            _ => self.seat_level(pair).unwrap_or(UNKNOWN),
        }
    }

    pub(super) fn display(&self, pair: Pair, previous: i32) -> i32 {
        let value = self.level(pair);
        if value >= 0 {
            return value;
        }
        match pair {
            PassengerTemp if self.level(DriverTemp) >= 0 => self.level(DriverTemp),
            DriverTemp | PassengerTemp => {
                if self.temperature(previous) >= 0 {
                    previous
                } else {
                    44
                }
            }
            Direction | Directions => UNKNOWN,
            _ => 0,
        }
    }

    /// Only controls with a defined safe display fallback may substitute a missing value.
    pub(super) fn published(&self, pair: Pair, previous_driver: i32) -> i32 {
        let value = match pair {
            DriverTemp | Fan | Ac | Recirculation | FrontDefrost => {
                self.display(pair, previous_driver)
            }
            _ => self.level(pair),
        };
        let range = self.limits.temperature_profile();
        if range != 0 && matches!(pair, DriverTemp | PassengerTemp) && value >= 0 {
            let (lo, hi) = dcc4::temperature::bounds(range);
            // Dynamic bounds must not pull a panicking Ord::clamp into the ARM DSO.
            return value.max(lo).min(hi);
        }
        value
    }

    pub(super) fn permitted(&self, op: u8) -> bool {
        if !mode_allows(self.words[w::CAN_WRITE], op) {
            return false;
        }
        let bits = self.words[w::OPERABLE];
        match op {
            ops::SET_DRIVER_TEMP | ops::SET_PASS_TEMP => {
                self.limits.temperature_profile() == 0 || (bits >= 0
                    && dcc4::temperature::tag(bits) != dcc4::temperature::NONE)
            }
            // Older snapshots mark only manual cycling. AUTO requires direct permission.
            ops::SET_VENT_MODE => {
                bits >= 0
                    && (bits & (1 << op) != 0
                        || (self.words[w::AUTO] == 0 && bits & (1 << ops::VENT_NEXT) != 0))
            }
            ops::FRONT_DEFROST_TOGGLE..=ops::POWER_TOGGLE => bits >= 0 && bits & (1 << op) != 0,
            _ => true,
        }
    }

    /// Diagnostic code for the very same mask published to the phone.
    pub(super) fn direction_reason(&self, enabled: i32) -> i32 {
        let s = self.words;
        if enabled & Direction.mask() != 0 {
            return 0;
        }
        if !matches!(s[w::CAN_WRITE], 1 | 2) {
            return 1;
        }
        match s[w::VENT_MODE] {
            4 | 10 => 2,
            1..=3 if !matches!(s[w::AUTO], 0 | 1) => 4,
            1..=3 => 5,
            _ => 3,
        }
    }

    pub(super) fn allowed(&self, mode: i32) -> i32 {
        let mut mask = mode_mask(mode);
        if mask == 0 {
            return 0;
        }
        let s = self.words;
        // An enabled group can still contain read-only display values (e.g.
        // the last known driver temperature). Never authorize from a fallback.
        for pair in [DriverTemp, Fan, Ac, Auto, SteeringHeat] {
            if self.level(pair) < 0 {
                mask &= !pair.mask();
            }
        }
        for (pair, op) in [
            (Power, ops::POWER_TOGGLE),
            (FrontDefrost, ops::FRONT_DEFROST_TOGGLE),
            (RearDefrost, ops::REAR_DEFROST_TOGGLE),
            (Recirculation, ops::RECIRCULATION_TOGGLE),
            (Dual, ops::SYNC_TOGGLE),
        ] {
            if self.level(pair) < 0 || !self.permitted(op) {
                mask &= !pair.mask();
            }
        }
        if !matches!(s[w::VENT_MODE], 1..=3) || !self.permitted(ops::SET_VENT_MODE) {
            mask &= !Direction.mask();
        }
        if self.temperature(s[w::PASSENGER_TEMP_HALF_C]) < 0 {
            mask &= !PassengerTemp.mask();
        }
        if !self.permitted(ops::SET_DRIVER_TEMP) && self.limits.temperature_profile() != 0 {
            mask &= !(DriverTemp.mask() | PassengerTemp.mask());
        }
        // Smart rear ventilation occupies a heat slot but depends on the
        // ventilation bit. A known capability alone is not a current level.
        let caps = s[w::SEAT_CAPS];
        for pair in [
            DriverHeat,
            PassengerHeat,
            LeftRearHeat,
            RightRearHeat,
            DriverVent,
            PassengerVent,
        ] {
            let missing_cooling = caps >= 0
                && self.limits.cooling_only(pair)
                && pair.seat().is_some_and(|seat| caps & (1 << seat) == 0);
            if missing_cooling || self.level(pair) < 0 {
                mask &= !pair.mask();
            }
        }
        // The optional MAX A/C button composes three existing writes. Never
        // enable it when any input or the state of front defrost is unknown.
        if self.max_ac_state().is_some() {
            mask |= MaxAc.mask();
        }
        mask
    }
}

pub(super) fn mode_mask(mode: i32) -> i32 {
    // All existing 32 operations are in the Korean moving mask. Revisit this fast
    // path whenever the wire contract adds an operation or narrows that policy.
    const {
        assert!(
            dcc4::MOVING_OPS == 0x1_ffff_fffe && dcc4::OP_COUNT == 33 && ops::SET_STEER_HEAT == 32
        );
    }
    if matches!(mode, 1 | 2) {
        const { (1 << ACTUATORS.len()) - 1 }
    } else {
        0
    }
}

pub(super) fn without_reading(mode: i32) -> i32 {
    mode_mask(mode) & !(Auto.mask() | Power.mask() | SteeringHeat.mask() | RearDefrost.mask())
}
