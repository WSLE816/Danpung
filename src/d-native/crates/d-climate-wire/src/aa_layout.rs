// SPDX-License-Identifier: GPL-3.0-or-later
//! The saved AA layout is interpreted both when DCore migrates a setting and
//! when GPM advertises a service. Neither path depends on Android or a heap.

pub const MAX_BYTES: usize = 200;
pub const HEADER: usize = 4;
pub const MAX_CONTROLS: usize = 20;
pub const WORDS: usize = HEADER + MAX_CONTROLS;
pub const COMPACT_FAN: i32 = 1;
pub const MIGRATED_EMPTY: i32 = 2;
pub const SMART_WHEEL: i32 = 4;

const AUTO: usize = 5;
const POWER: usize = 19;
const TOKENS: [&str; 22] = [
    "TEMP_DRV",
    "TEMP_PASS",
    "FAN_SPEED",
    "FAN_DIR",
    "AC",
    "AUTO",
    "RECIRC",
    "DUAL",
    "FRONT_DEF",
    "REAR_DEF",
    "SMART_SEAT_DRV",
    "SMART_SEAT_PASS",
    "HEAT_DRV",
    "HEAT_PASS",
    "VENT_DRV",
    "VENT_PASS",
    "HEAT_RL",
    "HEAT_RR",
    "STEER_HEAT",
    "POWER",
    "SMART_WHEEL",
    "MAX_AC",
];
// Stable token IDs are also used for the manager layout fingerprint. Smart and
// fixed front heaters share a slot. A fixed heater and ventilator may coexist.
const SLOTS: [i32; 22] = [
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 10, 11, 15, 16, 12, 13, 17, 14, 17, 21,
];

// (number on driver rail, smart-seat mask, controls in rail order).
const PRESETS: [(usize, i32, &[i32]); 7] = [
    (6, 15, &[0, 10, 7, 8, 9, 12, 1, 11, 2, 4, 3, 6, 13]),
    (4, 15, &[0, 2, 4, 6, 1, 10, 11, 7, 8, 9, 3, 12, 13]),
    (6, 15, &[0, 10, 17, 8, 9, 7, 1, 11, 12, 13, 4, 2, 3, 6]),
    (4, 0, &[0, 7, 8, 9, 1, 2, 4, 3, 6]),
    (1, 0, &[0, 1, 2]),
    (7, 3, &[0, 10, 17, 2, 6, 8, 9, 1, 11, 4, 3, 7]),
    (6, 3, &[10, 17, 2, 6, 8, 9, 11, 3, 4, 7, 12, 13]),
];

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Spec {
    // [preset, driver mask, smart seat mask, flags] + ordered visible slots.
    words: [i32; WORDS],
    len: usize,
    legacy: bool,
}

impl Spec {
    fn new(preset: i32, smart: i32, compact: bool) -> Self {
        let mut words = [0; WORDS];
        words[0] = preset;
        words[2] = smart;
        if compact {
            words[3] = COMPACT_FAN;
        }
        Self {
            words,
            len: HEADER,
            legacy: false,
        }
    }

    fn push(&mut self, slot: i32, driver: bool) -> Option<()> {
        *self.words.get_mut(self.len)? = slot;
        self.len = self.len.checked_add(1)?;
        if driver {
            self.words[1] |= 1i32.checked_shl(slot as u32)?;
        }
        Some(())
    }

    pub fn words(&self) -> &[i32] {
        self.words.get(..self.len).unwrap_or_default()
    }

    pub fn needs_migration(&self) -> bool {
        self.legacy
    }

    pub fn preset(number: u8) -> Option<Self> {
        let (left, smart, items) = *PRESETS.get(usize::from(number.checked_sub(1)?))?;
        let mut spec = Self::new(i32::from(number), smart, number >= 6);
        for (i, &slot) in items.iter().enumerate() {
            spec.push(slot, i < left)?;
        }
        Some(spec)
    }

    pub fn parse(value: &str) -> Option<Self> {
        Self::parse_bytes(value.as_bytes())
    }

    /// The grammar is entirely ASCII. Compare complete byte tokens so that a file
    /// read by GPM never needs allocation or a checked UTF-8 character boundary.
    pub fn parse_bytes(value: &[u8]) -> Option<Self> {
        if value.len() > MAX_BYTES {
            return None;
        }
        if let [id @ b'1'..=b'7'] = value {
            return Self::preset(id.wrapping_sub(b'0'));
        }
        let mut fields = value.split(|v| *v == b':');
        let v3 = match fields.next()? {
            b"v2" => false,
            b"v3" => true,
            _ => return None,
        };
        let compact = match fields.next()? {
            b"stepper" => false,
            b"compact" => true,
            _ => return None,
        };
        let mut spec = Self::new(0, 0, compact);
        let mut seen = 0u32;
        for driver in [true, false] {
            let rail = fields.next()?;
            if rail == b"-" {
                continue;
            }
            for key in rail.split(|v| *v == b',') {
                let id = TOKENS.iter().position(|s| s.as_bytes() == key)?;
                let bit = 1u32.checked_shl(id as u32)?;
                if seen & bit != 0 || (v3 && id != POWER) {
                    return None;
                }
                seen |= bit;
                if matches!(id, AUTO | POWER) {
                    spec.legacy = true;
                    continue;
                }
                if id == 20 {
                    spec.words[3] |= SMART_WHEEL;
                }
                if matches!(id, 10 | 11) {
                    spec.words[2] |= 1 << id.wrapping_sub(10);
                }
                spec.push(*SLOTS.get(id)?, driver)?;
            }
        }
        if fields.next().is_some() || (!v3 && seen == 0) {
            return None;
        }
        // A smart slot is exclusive with either fixed control it can show.
        if (seen >> 10) & ((seen >> 12) | (seen >> 14)) & 3 != 0
            || (seen & (1 << 20) != 0 && seen & ((1 << 18) | (1 << 21)) != 0)
        {
            return None;
        }
        if spec.len == HEADER {
            spec.words[3] |= MIGRATED_EMPTY;
        }
        Some(spec)
    }

    /// Emit just the visible rails when retiring legacy AUTO and POWER. An
    /// empty rail stays empty, including layouts where both sides disappear.
    pub fn write_custom(&self, out: &mut impl core::fmt::Write) -> core::fmt::Result {
        if self.words[0] != 0 {
            return Err(core::fmt::Error);
        }
        out.write_str(if self.len == HEADER { "v3:" } else { "v2:" })?;
        out.write_str(if self.words[3] & COMPACT_FAN != 0 {
            "compact"
        } else {
            "stepper"
        })?;
        for driver in [true, false] {
            out.write_char(':')?;
            let mut empty = true;
            for &slot in self.words().iter().skip(HEADER) {
                if (self.words[1] & (1 << slot) != 0) != driver {
                    continue;
                }
                if !empty {
                    out.write_char(',')?;
                }
                let index = token(slot, self.words[2], self.words[3]).ok_or(core::fmt::Error)?;
                out.write_str(TOKENS.get(index).ok_or(core::fmt::Error)?)?;
                empty = false;
            }
            if empty {
                out.write_char('-')?;
            }
        }
        Ok(())
    }
}

fn token(slot: i32, smart: i32, flags: i32) -> Option<usize> {
    match slot {
        0..=4 | 6..=9 => Some(slot as usize),
        10 => Some(if smart & 1 != 0 { 10 } else { 12 }),
        11 => Some(if smart & 2 != 0 { 11 } else { 13 }),
        12 => Some(16),
        13 => Some(17),
        15 => Some(14),
        16 => Some(15),
        17 => Some(if flags & SMART_WHEEL != 0 { 20 } else { 18 }),
        21 => Some(21),
        _ => None,
    }
}

pub fn fingerprint(words: &[i32]) -> Option<i32> {
    let (&[_, left, smart, flags], slots) = words.split_first_chunk::<HEADER>()?;
    if words.len() > WORDS {
        return None;
    }
    let mut h = if flags & COMPACT_FAN != 0 {
        17i32
    } else {
        13i32
    };
    for driver in [true, false] {
        if !driver {
            h = h.wrapping_mul(31).wrapping_add(29) % 1_000_000;
        }
        for &slot in slots {
            if (left & 1i32.checked_shl(slot as u32)? != 0) != driver {
                continue;
            }
            if let Some(id) = token(slot, smart, flags) {
                h = h.wrapping_mul(31).wrapping_add(id as i32).wrapping_add(1) % 1_000_000;
            }
        }
    }
    Some(h)
}

#[cfg(test)]
mod tests {
    extern crate std;
    use self::std::{format, string::String};
    use super::*;

    #[test]
    #[allow(clippy::expect_used)]
    fn exact_presets_and_versioned_empty_layout() {
        for n in 1..=7 {
            let preset = Spec::preset(n).expect("preset 1..7");
            assert_eq!(Spec::parse(&format!("{n}")), Some(preset));
            assert!(!preset.needs_migration());
        }
        assert_eq!(Spec::preset(0), None);
        assert_eq!(Spec::preset(8), None);
        let empty = Spec::parse("v3:compact:-:-");
        assert_eq!(empty.as_ref().map(Spec::words), Some(&[0, 0, 0, 3][..]));
        assert_eq!(
            empty.as_ref().and_then(|s| fingerprint(s.words())),
            Some(556)
        );
    }

    #[test]
    fn custom_rails_roundtrip_after_legacy_removal() {
        let mut checked = 0usize;
        for left in TOKENS {
            for right in TOKENS {
                for mode in ["stepper", "compact"] {
                    let raw = format!("v2:{mode}:{left}:{right}");
                    let Some(spec) = Spec::parse(&raw) else {
                        continue;
                    };
                    let mut canonical = String::new();
                    assert!(spec.write_custom(&mut canonical).is_ok());
                    let again = Spec::parse(&canonical);
                    assert_eq!(
                        again.as_ref().map(Spec::words),
                        Some(spec.words()),
                        "{raw} → {canonical}"
                    );
                    assert_eq!(spec.needs_migration(), raw != canonical);
                    assert!(!again.is_some_and(|n| n.needs_migration()));
                    checked = checked.wrapping_add(1);
                }
            }
        }
        // 22 x 21 distinct tokens, minus three smart controls x two conflicts x two orders.
        assert_eq!(checked, 900);
    }

    #[test]
    fn rejects_invalid_and_preserves_first_rail_for_fixed_controls() {
        for bad in [
            "",
            "00",
            "8",
            "v2:compact:-:-",
            "v3:compact:AUTO:-",
            "v3:stepper:-:AC",
            "v2:stepper:AC:AC",
            "v2:stepper:AUTO:AUTO",
            "v2:stepper:POWER:POWER",
            "v2:stepper:SMART_SEAT_DRV:VENT_DRV",
            "v2:compact:HEAT_PASS:SMART_SEAT_PASS",
            "v2:compact:SMART_WHEEL:MAX_AC",
            "v2:compact:STEER_HEAT:SMART_WHEEL",
            "v2:stepper:SMART_WHEEL,MAX_AC:-",
            "v2:stepper:SMART_WHEEL:SMART_WHEEL",
            "v2:compact:AC,:-",
            "v2:stepper:TEMP_PASS:-\r",
            "v2:stepper:AC:-:",
            "v2:compact:AC:-\0",
        ] {
            assert!(Spec::parse(bad).is_none(), "{bad:?}");
        }
        assert!(Spec::parse(&"A".repeat(201)).is_none());
        let spec = Spec::parse("v2:compact:VENT_DRV,AUTO:POWER,HEAT_DRV");
        assert_eq!(
            spec.as_ref().map(Spec::words),
            Some(&[0, 1 << 15, 0, 1, 15, 10][..])
        );
    }
}
