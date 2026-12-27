// SPDX-License-Identifier: GPL-3.0-or-later
//! AA control IDs are stable bit positions in the manager layout and in
//! DanpungCarControl. The three read-only properties are never actuator slots.

use Pair::*;

pub(super) const GLOBAL: i32 = 0;
const WINDOW: i32 = 2;
pub(super) const SEAT: i32 = 3;
pub(super) use d_climate_wire::aa_layout::WORDS as SPEC_WORDS;
use d_climate_wire::aa_layout::{COMPACT_FAN, MIGRATED_EMPTY, SMART_WHEEL};

#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Pair {
    DriverTemp,
    PassengerTemp,
    Fan,
    Direction,
    Ac,
    Auto,
    Recirculation,
    Dual,
    FrontDefrost,
    RearDefrost,
    DriverHeat,
    PassengerHeat,
    LeftRearHeat,
    RightRearHeat,
    Power,
    DriverVent,
    PassengerVent,
    SteeringHeat,
    Units,
    Ignition,
    Directions,
    MaxAc, // after the three read-only IDs, preserving every existing slot
}

pub(super) const SLOTS: usize = MaxAc as usize + 1;
pub(super) const CELSIUS: i32 = 48;
pub(super) const IGNITION_ON: i32 = 4;
pub(super) const FAN_DIRECTIONS: &[u8] = &[1, 2, 3];

/// Session-only resolution of SMART_WHEEL. Never persisted in a user layout.
pub(super) const MAX_AC_SELECTED: i32 = 8;
pub(super) const MAX_AC_SESSION: i32 = 1 << 16;
pub(super) fn available() -> impl DoubleEndedIterator<Item = Pair> {
    ACTUATORS.into_iter().chain([MaxAc])
}

pub(super) const ACTUATORS: [Pair; 18] = [
    DriverTemp,
    PassengerTemp,
    Fan,
    Direction,
    Ac,
    Auto,
    Recirculation,
    Dual,
    FrontDefrost,
    RearDefrost,
    DriverHeat,
    PassengerHeat,
    LeftRearHeat,
    RightRearHeat,
    Power,
    DriverVent,
    PassengerVent,
    SteeringHeat,
];

impl Pair {
    pub(super) fn from_slot(slot: i32) -> Option<Self> {
        match slot {
            18 => Some(Units),
            19 => Some(Ignition),
            20 => Some(Directions),
            21 => Some(MaxAc),
            _ => ACTUATORS.get(slot as usize).copied(),
        }
    }

    pub(super) const fn mask(self) -> i32 {
        1 << self as u8
    }

    pub(super) fn id(self) -> i32 {
        match self {
            DriverTemp | PassengerTemp => 358614275,
            Fan => 356517120,
            Direction => 356517121,
            Ac => 354419973,
            MaxAc => 354419974,
            Auto => 354419978,
            Recirculation => 354419976,
            Dual => 354419977,
            FrontDefrost | RearDefrost => 320865540,
            // The phone addresses heat and cooling via signed values on one property.
            DriverHeat | PassengerHeat | LeftRearHeat | RightRearHeat | DriverVent
            | PassengerVent => 356517131,
            Power => 354419984,
            SteeringHeat => 289408269,
            Units => 289408270,
            Ignition => 289408009,
            Directions => 356582673,
        }
    }

    pub(super) fn area(self) -> i32 {
        match self {
            FrontDefrost | RearDefrost => WINDOW,
            SteeringHeat | Units | Ignition => GLOBAL,
            _ => SEAT,
        }
    }

    pub(super) fn bits(self) -> i32 {
        match self {
            DriverTemp | DriverHeat | DriverVent | FrontDefrost => 1,
            PassengerTemp | PassengerHeat | PassengerVent => 4,
            RearDefrost => 2,
            LeftRearHeat => 16,
            RightRearHeat => 64,
            SteeringHeat | Units | Ignition => 0,
            _ => 5,
        }
    }

    pub(super) fn seat(self) -> Option<u8> {
        match self {
            DriverHeat | DriverVent => Some(0),
            PassengerHeat | PassengerVent => Some(1),
            LeftRearHeat => Some(2),
            RightRearHeat => Some(3),
            _ => None,
        }
    }

    pub(super) fn fixed_cooling(self) -> bool {
        matches!(self, DriverVent | PassengerVent)
    }

    // CarPropertyValue oneof case. This is NOT the config type enum.
    pub(super) fn value_kind(self) -> i32 {
        match self {
            DriverTemp | PassengerTemp => 2,
            Ac | MaxAc | Auto | Recirculation | Dual | FrontDefrost | RearDefrost | Power => 3,
            Directions => 6,
            _ => 1,
        }
    }

    pub(super) fn group_mask(self) -> i32 {
        match self {
            DriverTemp | PassengerTemp => DriverTemp.mask() | PassengerTemp.mask(),
            FrontDefrost | RearDefrost => FrontDefrost.mask() | RearDefrost.mask(),
            DriverHeat | PassengerHeat | LeftRearHeat | RightRearHeat | DriverVent
            | PassengerVent => {
                DriverHeat.mask()
                    | PassengerHeat.mask()
                    | LeftRearHeat.mask()
                    | RightRearHeat.mask()
                    | DriverVent.mask()
                    | PassengerVent.mask()
            }
            _ => self.mask(),
        }
    }
}

#[derive(Clone, Copy)]
pub(super) struct Limits {
    pub(super) vent: i32,
    pub(super) steps: i32,
}

impl Limits {
    // Bits 0..12 are unchanged. A zero tag is the original discovery
    // layout, including its Fahrenheit rounding envelope.
    pub(super) const fn temperature_profile(self) -> i32 {
        (self.steps >> 13) & 7
    }
    pub(super) const fn temperature_config(self) -> [u64; 6] {
        match self.temperature_profile() {
            0 | 1 => [165, 275, 5, 610, 830, 10],
            2 => [170, 320, 5, 620, 900, 10],
            _ => [170, 270, 5, 630, 800, 10],
        }
    }
    pub(super) fn steering_max(self) -> i32 {
        if self.steps & (1 << 12) == 0 {
            1
        } else {
            2
        }
    }

    pub(super) fn cooling_only(self, pair: Pair) -> bool {
        pair.fixed_cooling() || pair.seat().is_some_and(|s| self.vent & (16 << s) != 0)
    }

    /// Bounds as sent over the wire (IEEE 754 temperature bits, signed seat levels).
    pub(super) fn range(self, pair: Pair) -> Option<(i32, i32)> {
        match pair {
            DriverTemp | PassengerTemp => Some(match self.temperature_profile() {
                0 | 1 => (16.5f32.to_bits() as i32, 27.5f32.to_bits() as i32),
                2 => (17.0f32.to_bits() as i32, 32.0f32.to_bits() as i32),
                _ => (17.0f32.to_bits() as i32, 27.0f32.to_bits() as i32),
            }),
            Fan => Some((0, 8)),
            SteeringHeat => Some((0, self.steering_max())),
            Units => Some((CELSIUS, 49)),
            Ignition => Some((0, 5)),
            _ => {
                let seat = pair.seat()?;
                let cooling = pair.fixed_cooling() || self.vent & (1 << seat) != 0;
                let cooling_only = self.cooling_only(pair);
                let min = if !cooling {
                    0
                } else if self.steps & (1 << seat) != 0 {
                    -2
                } else {
                    -3
                };
                let max = if cooling_only {
                    0
                } else if self.steps & (16 << seat) != 0 {
                    if self.steps & (256 << seat) != 0 {
                        2
                    } else {
                        3
                    }
                } else if seat >= 2 {
                    2
                } else {
                    3
                };
                Some((min, max))
            }
        }
    }
}

/// One compiled layout, retaining the user's rail order and a separate mask for
/// all properties announced in discovery. A companion is never a visible button.
pub(super) struct Layout {
    shown: [Pair; ACTUATORS.len()],
    count: usize,
    driver: i32,
    smart: i32,
    pub(super) combined: i32,
    pub(super) declared: i32,
}

fn actuator(slot: i32) -> Option<Pair> {
    if slot == MaxAc as i32 {
        Some(MaxAc)
    } else {
        ACTUATORS.get(slot as usize).copied()
    }
}

impl Layout {
    pub(super) fn new(spec: &[i32]) -> Option<Self> {
        let (&[_, driver, smart, flags], controls) = spec.split_first_chunk::<4>()?;
        if spec.len() > SPEC_WORDS || controls.is_empty() || flags & MIGRATED_EMPTY != 0 {
            return None;
        }
        let mut visible = 0;
        for &slot in controls {
            let bit = actuator(slot)?.mask();
            if visible & bit != 0 {
                return None;
            }
            visible |= bit;
        }
        let smart_wheel = flags & SMART_WHEEL != 0;
        if (smart_wheel && (visible & SteeringHeat.mask() == 0 || visible & MaxAc.mask() != 0))
            || (!smart_wheel && flags & MAX_AC_SELECTED != 0)
        {
            return None;
        }
        let mut result = Self {
            shown: [Fan; ACTUATORS.len()],
            count: 0,
            driver: 0,
            smart,
            combined: i32::from(visible & DriverHeat.mask() != 0 && visible & DriverVent.mask() != 0)
                | (i32::from(visible & PassengerHeat.mask() != 0 && visible & PassengerVent.mask() != 0) << 1),
            declared: 0,
        };
        for &slot in controls {
            let raw = actuator(slot)?;
            let pair = match raw {
                SteeringHeat if flags & MAX_AC_SELECTED != 0 => MaxAc,
                DriverVent if visible & DriverHeat.mask() != 0 => DriverHeat,
                PassengerVent if visible & PassengerHeat.mask() != 0 => PassengerHeat,
                _ => raw,
            };
            if result.has(pair) {
                continue;
            }
            if driver & raw.mask() != 0 {
                result.driver |= pair.mask();
            }
            result.declared |= pair.mask();
            *result.shown.get_mut(result.count)? = pair;
            result.count = result.count.checked_add(1)?;
        }
        result.declared |= Power.mask();
        if flags & COMPACT_FAN != 0 && result.has(Fan) {
            result.declared |= Auto.mask();
        }
        Some(result)
    }

    pub(super) fn controls(&self) -> Option<&[Pair]> {
        self.shown.get(..self.count)
    }

    pub(super) fn has(&self, pair: Pair) -> bool {
        self.declared & pair.mask() != 0
    }

    pub(super) fn driver(&self, pair: Pair) -> bool {
        self.driver & pair.mask() != 0
    }

    pub(super) fn smart(&self, pair: Pair) -> bool {
        !pair.fixed_cooling() && pair.seat().is_some_and(|n| self.smart & (1 << n) != 0)
    }
}
