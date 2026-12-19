// SPDX-License-Identifier: GPL-3.0-or-later
//! Translate the result of the stock GPM turn selectors once, under the existing
//! owner lock. A second distance tick must never turn a fork into an on-ramp.
//! Low 16 bits are the replacement icon, high 16 bits are 1 + angle or 0 to
//! keep the full OEM direction. Zero means no writes to the manager at all.

const fn with_angle(icon: i32, angle: u16) -> i32 {
    icon | (((angle as i32).wrapping_add(1)) << 16)
}

// circle input: bits 0..1 manual (0 auto, 1 CW, 2 CCW), bit 2 AU,
// bits 3..8 verified first AA type, bits 9..17 original angle+1 (0 missing).
// Recompute from the raw angle every time. A distance tick may carry an
// already corrected icon and direction from the previous turn callback.
const fn clockwise(input: i32) -> bool {
    match input & 3 {
        1 => true,
        2 => false,
        _ => match (input >> 3) & 63 {
            32 | 33 | 43 | 44 => true,
            34 | 35 | 45 | 46 => false,
            _ => input & 4 != 0,
        },
    }
}

const fn circle(icon: i32, direction: i32, input: i32) -> i32 {
    let cw = clockwise(input);
    let family = if cw { 0xc0 } else { 0x60 };
    let angle = ((input >> 9) & 511).wrapping_sub(1);
    if angle < 0 || angle > 360 {
        // Missing angle is not the same as an explicit 0. Keep the OEM exit.
        let shape = family | (icon & 15);
        return if shape == icon { 0 } else { shape };
    }
    // Endpoints follow the Gen5W selector, including its asymmetric 180° bin.
    let (offset, degrees) = match if cw { 360_i32.wrapping_sub(angle) } else { angle } {
        180 => (0, 0),
        135..=179 => (1, 45),
        90..=134 => (3, 90),
        45..=89 => (4, 135),
        0..=44 | 316..=360 => (6, 180),
        271..=315 => (7, 225),
        226..=270 => (9, 270),
        _ => (10, 315),
    };
    let shape = family | offset;
    if shape == icon && direction == degrees {
        0
    } else {
        with_angle(shape, degrees as u16)
    }
}

pub(crate) const fn for_step(icon: i32, direction: i32, input: i32) -> i32 {
    match icon {
        0x60 | 0x61 | 0x63 | 0x64 | 0x66 | 0x67 | 0x69 | 0x6a | 0xc0 | 0xc1 | 0xc3 | 0xc4
        | 0xc6 | 0xc7 | 0xc9 | 0xca => circle(icon, direction, input),
        0xa0 => with_angle(0xac, 0),
        0xa1 => with_angle(0xad, 30),
        0xa2 => with_angle(0xae, 330),
        0xa3 => with_angle(0x56, 0),
        0xa4 => with_angle(0x51, 30),
        0xa5 => with_angle(0x52, 330),
        0x42 if direction == 45 => with_angle(icon, 30),
        0x47 if direction == 315 => with_angle(icon, 330),
        _ => 0,
    }
}

#[cfg(test)]
const fn correction(icon: i32, direction: i32) -> i32 {
    for_step(icon, direction, 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn apply(icon: i32, dir: i32) -> (i32, i32) {
        match correction(icon, dir) {
            0 => (icon, dir),
            v if v >> 16 == 0 => (v & 0xffff, dir),
            v => (v & 0xffff, (v >> 16).wrapping_sub(1)),
        }
    }

    #[test]
    fn raw_roundabout_direction_then_region_with_manual_override() {
        for manual in 0..=2 {
            for au in [0, 4] {
                for kind in [0, 3, 9, 30, 31, 32, 33, 34, 35, 43, 44, 45, 46] {
                    let auto = match kind {
                        32 | 33 | 43 | 44 => true,
                        34 | 35 | 45 | 46 => false,
                        _ => au != 0,
                    };
                    let cw = manual == 1 || (manual == 0 && auto);
                    let flags = manual | au | (kind << 3);
                    assert_eq!(clockwise(flags), cw);
                    // All 361 explicit angles, missing, and a malformed value.
                    for raw in -1..=361 {
                        let policy = flags | ((raw + 1) << 9);
                        let change = for_step(0x63, 90, policy);
                        let shape = if change == 0 { 0x63 } else { change & 65535 };
                        let angle = if change >> 16 == 0 {
                            90
                        } else {
                            (change >> 16) - 1
                        };
                        assert_eq!(shape >= 0xc0, cw);
                        assert_eq!(for_step(shape, angle, policy), 0);
                        if raw == -1 || raw == 361 {
                            assert_eq!(angle, 90);
                        }
                        if raw == 0 {
                            assert_eq!(angle, 180);
                        }
                        if raw == 90 {
                            assert_eq!(angle, if cw { 270 } else { 90 });
                        }
                        assert_eq!(for_step(32, 90, policy), 0);
                        assert_eq!(for_step(64, 0, policy), 0);
                    }
                }
            }
        }
    }

    #[test]
    fn matches_prior_ramps_and_preserves_forks_and_destination() {
        for (stock, mapped, dir) in [
            (161, 173, 30),
            (162, 174, 330),
            (160, 172, 0),
            (164, 81, 30),
            (165, 82, 330),
            (163, 86, 0),
        ] {
            for old in [i32::MIN, -1, 0, 30, 315, i32::MAX] {
                assert_eq!(apply(stock, old), (mapped, dir));
            }
        }
        for unchanged in [3, 64, 65, 112, 117, 172, 173, 174, 176, 65535, -1] {
            assert_eq!(correction(unchanged, 0), 0);
        }
        assert_eq!(apply(66, 45), (66, 30));
        assert_eq!(apply(71, 315), (71, 330));
        assert_eq!(apply(66, 315), (66, 315));
    }

    #[test]
    fn preserves_unmapped_codes_and_is_idempotent_for_every_tick() {
        for icon in 0..=65535 {
            for old in [
                i32::MIN,
                -1,
                0,
                30,
                45,
                90,
                135,
                180,
                225,
                270,
                315,
                330,
                360,
                i32::MAX,
            ] {
                let (code, angle) = apply(icon, old);
                assert_eq!(correction(code, angle), 0);
                if [192, 193, 195, 196, 198, 199, 201, 202].contains(&icon) {
                    assert_eq!((code, angle), (icon - 96, old));
                } else if !(160..=165).contains(&icon)
                    && !matches!((icon, old), (66, 45) | (71, 315))
                {
                    assert_eq!((code, angle), (icon, old));
                }
            }
        }
    }
}
