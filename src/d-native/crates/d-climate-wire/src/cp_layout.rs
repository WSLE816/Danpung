// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay stores 22 fixed buttons and three smart selectors. DCP2 reuses
//! the selector positions for physical level counts, so resolve them first.
//! This module only selects the advertised controls. Writes remain gated by DCore.

use crate::dcc4::{SMART_DRIVER_VENT, SMART_MAX_AC, SMART_PASSENGER_VENT, SMART_VALID};

pub const ALL: u32 = (1 << 22) - 1;
pub const EQUIPMENT: u32 = (1 << 4) | (1 << 6) | (1 << 10) | (1 << 12) | (127 << 15);
pub const MAX_RECORD_BYTES: usize = 12; // v2:33554431 plus LF
const STORAGE: u32 = (1 << 25) - 1;
const STEPS: u32 = 127 << 22;
const TEMPERATURE: u32 = (1 << 3) | (1 << 4);
const RANGE: u32 = 3 << 29;

// (storage selector, heat button, cooling button, DCC4 preference)
const PAIRS: [(u32, u32, u32, i32); 3] = [
    (1 << 22, 1 << 15, 1 << 20, SMART_DRIVER_VENT),
    (1 << 23, 1 << 16, 1 << 21, SMART_PASSENGER_VENT),
    (1 << 24, 1 << 17, 1 << 1, SMART_MAX_AC),
];

#[derive(Debug, Copy, Clone, Eq, PartialEq)]
pub struct Spec(u32);

impl Spec {
    pub const DEFAULT: Self = Self((1 << 17) - 1);

    /// Storage and backup values omit LF. A valid zero means show no buttons.
    pub fn parse(value: &[u8]) -> Option<Self> {
        let [b'v', version @ (b'1' | b'2'), b':', digits @ ..] = value else {
            return None;
        };
        if digits.is_empty() || digits.len() > 8 || (digits.len() > 1 && digits.starts_with(b"0")) {
            return None;
        }
        let mut mask = 0u32;
        for &digit in digits {
            if !digit.is_ascii_digit() {
                return None;
            }
            // At most eight decimal digits.
            mask = mask
                .checked_mul(10)?
                .checked_add(u32::from(digit.checked_sub(b'0')?))?;
        }
        if *version == b'1' {
            return (mask <= ALL).then_some(Self(mask));
        }
        if mask <= ALL || mask > STORAGE {
            return None;
        }
        let spec = Self(mask);
        (mask & spec.smart_buttons() == 0).then_some(spec)
    }

    pub fn record(row: &[u8]) -> Option<Self> {
        Self::parse(row.strip_suffix(b"\n")?)
    }

    /// Diagnostics list both possible buttons even when only one is advertised.
    pub fn smart_buttons(self) -> u32 {
        let mut bits = 0;
        for (selector, heat, cool, _) in PAIRS {
            if self.0 & selector != 0 {
                bits |= heat | cool;
            }
        }
        bits
    }

    pub fn fixed(self) -> u32 {
        self.0 & ALL
    }

    /// Resolve from one published capability row. A matching smart hint is
    /// optional. Never infer equipment or permissions from that hint.
    pub fn selected_caps(self, packed: i32, hints: i32) -> i32 {
        if packed < 0 {
            return -1;
        }
        let caps = packed as u32;
        let available = (ALL & !EQUIPMENT) | (caps & EQUIPMENT);
        let mut selected = self.fixed() & available;
        if self.0 > ALL {
            let valid = hints >= 0 && hints & SMART_VALID != 0;
            for (selector, heat, cool, prefer_cool) in PAIRS {
                if self.0 & selector == 0 {
                    continue;
                }
                let (first, second) = if valid && hints & prefer_cool != 0 {
                    (cool, heat)
                } else {
                    (heat, cool)
                };
                selected |= if available & first != 0 {
                    first
                } else {
                    available & second
                };
            }
        }
        let range = if selected & TEMPERATURE == 0 {
            0
        } else {
            caps & RANGE
        };
        (selected | (caps & STEPS) | range) as i32
    }
}

#[cfg(test)]
mod tests {
    extern crate std;
    use super::*;
    use std::format;

    #[test]
    fn storage_and_disk_boundaries_are_distinct() {
        for v in [0, 1, 17, ALL] {
            let record = format!("v1:{v}");
            assert_eq!(Spec::parse(record.as_bytes()), Some(Spec(v)));
            assert!(Spec::record(record.as_bytes()).is_none());
            let line = format!("{record}\n");
            assert_eq!(Spec::record(line.as_bytes()), Some(Spec(v)));
            assert!(Spec::parse(line.as_bytes()).is_none());
        }
        for bad in [
            "",
            "v1:",
            "v1:0\r",
            "v1:0\n",
            "v1:00",
            "v1:+1",
            "v1:-1",
            "v1:4194304",
            "v2:0",
            "v2:4194303",
            "v2:04194304",
            "v2:33554432",
            "v2:99999999",
            "v2:100000000",
            "v2:4294967296",
            "v2:4\0",
            "v3:4194304",
            "v1:8\nv1:9",
        ] {
            assert!(Spec::parse(bad.as_bytes()).is_none(), "{bad:?}");
            assert!(Spec::record(format!("{bad}\n").as_bytes()).is_none());
        }
        assert!(Spec::record(b"v1:\xff\n").is_none());
        assert_eq!(Spec::DEFAULT.selected_caps(-1, 0), -1);
        assert_eq!(Spec::DEFAULT.selected_caps(ALL as i32, 0), 131071);
        assert_eq!(Spec(0).selected_caps(i32::MAX, 0), 127 << 22);
    }

    #[test]
    fn selectors_conflict_only_with_their_own_controls() {
        for selectors in 0..8u32 {
            for bit in 0..22 {
                let fixed = 1 << bit;
                let raw = (selectors << 22) | fixed;
                let mut expected = 0;
                if selectors & 1 != 0 {
                    expected |= (1 << 15) | (1 << 20);
                }
                if selectors & 2 != 0 {
                    expected |= (1 << 16) | (1 << 21);
                }
                if selectors & 4 != 0 {
                    expected |= (1 << 17) | 2;
                }
                let parsed = Spec::parse(format!("v2:{raw}").as_bytes());
                assert_eq!(parsed.is_some(), selectors != 0 && fixed & expected == 0);
                if let Some(spec) = parsed {
                    assert_eq!(spec.smart_buttons(), expected);
                    assert_eq!(spec.fixed(), fixed);
                }
            }
        }
    }

    #[test]
    fn equipment_and_hints_cannot_change_steps_or_leak_range() {
        // Enumerate all 11 optional equipment bits and three independent
        // hints. The steering fallback is MAX A/C, a base control.
        for subset in 0..2048 {
            let caps = (subset & 127) << 15
                | (subset & 128) << 5
                | (subset & 256) << 2
                | (subset & 512) >> 3
                | (subset & 1024) >> 6;
            let available = (caps | (ALL & !EQUIPMENT)) as i32;
            for pref in -2..8 {
                let hints = match pref {
                    -2 => -1,
                    -1 => 7 << 23,
                    _ => (1 << 26) | (pref << 23),
                };
                let mut expected = 0;
                for (i, (hot, cold)) in [(15, 20), (16, 21), (17, 1)].into_iter().enumerate() {
                    let both = (1 << hot) | (1 << cold);
                    let present = available & both;
                    expected |= if present == both {
                        if pref > 0 && pref & (1 << i) != 0 {
                            1 << cold
                        } else {
                            1 << hot
                        }
                    } else {
                        present
                    };
                }
                for group in 0..4 {
                    let raw = (7 << 22) | (group << 3);
                    let level = ((subset & 127) << 22) as i32;
                    let range = ((subset & 3) << 29) as i32;
                    let temperatures = ((group << 3) as i32) & available;
                    let result = Spec(raw).selected_caps(caps as i32 | level | range, hints);
                    let range_bits = if temperatures == 0 { 0 } else { range };
                    assert_eq!(result, expected | level | temperatures | range_bits);
                }
            }
        }
    }
}
