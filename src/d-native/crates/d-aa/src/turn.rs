// SPDX-License-Identifier: GPL-3.0-or-later
//! Translate the result of the stock GPM turn selectors once, under the existing
//! owner lock. A second distance tick must never turn a fork into an on-ramp.
//! Low 16 bits are the replacement icon, high 16 bits are 1 + angle or 0 to
//! keep the full OEM direction. Zero means no writes to the manager at all.

const fn with_angle(icon: i32, angle: u16) -> i32 {
    icon | (((angle as i32).wrapping_add(1)) << 16)
}

pub(crate) const fn correction(icon: i32, direction: i32) -> i32 {
    match icon {
        0xa0 => with_angle(0xac, 0),
        0xa1 => with_angle(0xad, 30),
        0xa2 => with_angle(0xae, 330),
        0xa3 => with_angle(0x56, 0),
        0xa4 => with_angle(0x51, 30),
        0xa5 => with_angle(0x52, 330),
        // The two roundabout families share the original angle calculation.
        // Unknown, centre and unspecified exits deliberately pass through.
        0xc0 | 0xc1 | 0xc3 | 0xc4 | 0xc6 | 0xc7 | 0xc9 | 0xca => icon.wrapping_sub(0x60),
        0x42 if direction == 45 => with_angle(icon, 30),
        0x47 if direction == 315 => with_angle(icon, 330),
        _ => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn apply(icon: i32, dir: i32) -> (i32, i32) {
        match correction(icon, dir) {
            0 => (icon, dir),
            v if v >> 16 == 0 => (v & 0xffff, dir),
            v => (v & 0xffff, (v >> 16) - 1),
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
