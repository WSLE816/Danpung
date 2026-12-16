// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO 주 안내 형상과 HUD 아이콘. Android 객체의 수명과 항목 수신 여부는 호출자가 확인한다.

fn signed_angle(degrees: i32) -> i32 {
    let dir = degrees.rem_euclid(360);
    if dir > 180 {
        dir.wrapping_sub(360)
    } else {
        dir
    }
}

fn angle_sign(angle: i32, present: bool) -> i32 {
    if !present {
        return 0;
    }
    let signed = signed_angle(angle);
    if !(-360..=360).contains(&angle) || signed == 180 {
        2 // ANGLE_INVALID
    } else {
        signed.signum()
    }
}

fn round_projection(degrees: i32) -> i32 {
    match degrees.rem_euclid(360).wrapping_add(22) / 45 {
        1 => 97,
        2 => 99,
        3 => 100,
        4 => 102,
        5 => 104,
        6 => 105,
        7 => 107,
        _ => 96,
    }
}

struct Turn {
    shape: i32,
    degrees: i32,
    icon: i32,
}

impl Turn {
    fn new(shape: i32, degrees: i32, icon: i32) -> Self {
        Self {
            shape,
            degrees,
            icon,
        }
    }

    // A named turn supplies its own default heading. An explicit angle has to
    // agree with its side. Slight and sharp overlap in the 68..=112 sector.
    fn directional(mut self, kind: i32, dir: i32) -> Option<Self> {
        if dir != 0 {
            let signed = signed_angle(dir);
            let magnitude = signed.unsigned_abs();
            if signed.signum() != signed_angle(self.degrees).signum()
                || magnitude >= 180
                || (matches!(kind, 49 | 50) && magnitude >= 113)
                || (matches!(kind, 47 | 48) && magnitude <= 67)
            {
                return None;
            }
            self.degrees = dir;
        }
        Some(self)
    }
}

fn turn(
    kind: i32,
    driving: i32,
    junction: i32,
    exit: Option<i32>,
    state: i64,
    approved: bool,
) -> Option<Turn> {
    if state == 2 {
        return Some(Turn::new(3, 0, 3));
    }
    if !matches!(junction, 0 | 1) || exit.is_some_and(|a| !(-360..=360).contains(&a)) {
        return None;
    }
    let dir = exit.unwrap_or(0).rem_euclid(360);
    let signed = signed_angle(dir);
    let known_side = matches!(driving, 0 | 1);
    let left_hand = driving == 1;
    let t = Turn::new;
    Some(match kind {
        12 => t(112, 0, 112),
        24 => t(114, 0, 114),
        25 => t(113, 0, 113),
        _ if junction == 1 || matches!(kind, 6 | 7) => {
            if !known_side || !matches!(kind, 1 | 2 | 6 | 7 | 19 | 28..=46) {
                return None;
            }
            let angle = match exit {
                Some(_) => dir,
                None if kind == 19 => 180,
                None => return None,
            };
            t(
                if left_hand { 33 } else { 32 },
                angle,
                round_projection(angle),
            )
        }
        // No generic icon for DM=0. The current turn, its live session and its
        // distance must be approved together, and item 11 must be explicit.
        0 if state == 1
            && approved
            && known_side
            && exit.is_some()
            && (68..=120).contains(&signed.unsigned_abs()) =>
        {
            // Only the inferred type-13 display uses the nearest 45° heading.
            // Keep the original angle for approval and the ordinary far icon.
            let heading = (dir.wrapping_add(22) / 45).wrapping_mul(45);
            t(13, heading, if signed < 0 { 70 } else { 67 })
        }
        3 if dir == 0 => t(13, 0, 65),
        5 if dir == 0 => t(13, 0, 172),
        1 | 20 => t(13, 270, 70).directional(kind, dir)?,
        2 | 21 => t(13, 90, 67).directional(kind, dir)?,
        13 => t(13, 315, 174).directional(kind, dir)?,
        14 => t(13, 45, 173).directional(kind, dir)?,
        47 => t(13, 225, 69).directional(kind, dir)?,
        48 => t(13, 135, 68).directional(kind, dir)?,
        49 => t(13, 315, 71).directional(kind, dir)?,
        50 => t(13, 45, 66).directional(kind, dir)?,
        22 => t(18, 270, 82).directional(kind, dir)?,
        23 => t(17, 90, 81).directional(kind, dir)?,
        52 => t(25, 270, 174),
        53 => t(25, 90, 173),
        8 => match signed {
            0 if known_side && left_hand => t(18, 270, 82),
            0 if known_side => t(17, 90, 81),
            -179..=-1 => t(18, dir, 82),
            1..=179 => t(17, dir, 81),
            _ => return None,
        },
        // The cluster's U-turn heading depends on traffic side, not raw angle.
        4 | 18 | 26 if known_side && (dir == 0 || signed.unsigned_abs() >= 158) => {
            if left_hand {
                t(31, 90, 73)
            } else {
                t(31, 270, 72)
            }
        }
        _ => return None,
    })
}

/// JNI reserves -1 for invalid or unavailable. Bias both signed results.
/// 73/74 use DM, DR, DS, DU, route state and flags (bit 0 item 11, bit 1 approval).
/// 74 only fills a missing OEM icon. 73 returns shape:degrees in two 16-bit fields.
pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match (op, b, c, d, x, y) {
        (70, 0, 0, 0, 0, 0) => signed_angle(a).wrapping_add(180),
        (71, 0 | 1, 0, 0, 0, 0) => angle_sign(a, b == 1).wrapping_add(1),
        (72, 0, 0, 0, 0, 0) => round_projection(a),
        (73 | 74, _, _, _, _, 0..=3) if i32::try_from(x).is_ok() => {
            let exit = (y & 1 != 0).then_some(d);
            let native = turn(a, b, c, exit, x, y & 2 != 0);
            if op == 73 {
                return native.map_or(-1, |t| (t.shape << 16) | t.degrees);
            }
            if x == 0 {
                return 0;
            }
            match native {
                Some(t) => t.icon,
                // No exit angle: allow the existing neutral roundabout symbol
                // without synthesizing a heading for the main display.
                None if matches!(a, 6 | 7) && matches!(c, 0 | 1) && exit.is_none() => 65,
                None => 0,
            }
        }
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn outputs(dm: i32, dr: i32, ds: i32, du: i32, state: i64, flags: i64) -> (i32, i32) {
        (
            decide(73, dm, dr, ds, du, state, flags),
            decide(74, dm, dr, ds, du, state, flags),
        )
    }

    #[test]
    fn observed_unspecified_turn_requires_current_authorized_distance_and_exit() {
        // Single intersection, item 11 = -120. Never infer the next leg's icon.
        let left = ((13 << 16) | 225, 70);
        let right = ((13 << 16) | 135, 67);
        for side in [0, 1] {
            for (angle, expected) in [(-120, left), (240, left), (120, right), (-240, right)] {
                assert_eq!(outputs(0, side, 0, angle, 1, 3), expected);
                for flags in 0..=2 {
                    assert_eq!(outputs(0, side, 0, angle, 1, flags), (-1, 0));
                }
            }
            for angle in -361i32..=361 {
                let signed = signed_angle(angle);
                let expected = match signed {
                    -120..=-113 => left,
                    -112..=-68 => ((13 << 16) | 270, 70),
                    68..=112 => ((13 << 16) | 90, 67),
                    113..=120 => right,
                    _ => (-1, 0),
                };
                assert_eq!(outputs(0, side, 0, angle, 1, 3), expected);
            }
        }
        for angle in [-480, 480, i32::MIN, i32::MAX] {
            assert_eq!(outputs(0, 0, 0, angle, 1, 3), (-1, 0));
        }
        assert_eq!(outputs(0, 0, 1, -120, 1, 3), (-1, 0));
        assert_eq!(outputs(0, 2, 0, -120, 1, 3), (-1, 0));
        assert_eq!(outputs(0, 0, 0, -120, 0, 3), (-1, 0));
        assert_eq!(outputs(0, 0, 0, -120, 3, 3), (-1, 0));
        assert_eq!(outputs(0, 0, 0, -120, 2, 3), (3 << 16, 3));
        for unknown in [9, 10, 11, 15, 16, 17, 27, 51, 99] {
            assert_eq!(outputs(unknown, 0, 0, -120, 1, 3), (-1, 0));
        }
    }

    #[test]
    fn named_turns_preserve_icons_and_reject_contradictions() {
        for (kind, degree, shape, icon) in [
            (1, 270, 13, 70),
            (2, 90, 13, 67),
            (3, 0, 13, 65),
            (5, 0, 13, 172),
            (8, 90, 17, 81),
            (12, 0, 112, 112),
            (13, 315, 13, 174),
            (14, 45, 13, 173),
            (22, 270, 18, 82),
            (23, 90, 17, 81),
            (24, 0, 114, 114),
            (25, 0, 113, 113),
            (47, 225, 13, 69),
            (48, 135, 13, 68),
            (49, 315, 13, 71),
            (50, 45, 13, 66),
            (52, 270, 25, 174),
            (53, 90, 25, 173),
        ] {
            assert_eq!(outputs(kind, 0, 0, 0, 1, 0), ((shape << 16) | degree, icon));
            assert_eq!(outputs(kind, 0, 0, 0, 1, 1), ((shape << 16) | degree, icon));
        }
        for (kind, du) in [
            (1, 90),
            (2, -90),
            (20, 180),
            (5, 30),
            (8, -180),
            (47, -67),
            (50, 113),
        ] {
            assert_eq!(outputs(kind, 0, 0, du, 1, 3), (-1, 0));
        }
        // The same explicit angle on a named maneuver retains its raw geometry.
        assert_eq!(outputs(1, 0, 0, -120, 1, 1), ((13 << 16) | 240, 70));
        assert_eq!(outputs(48, 0, 0, 120, 1, 1), ((13 << 16) | 120, 68));
        assert_eq!(outputs(47, 0, 0, -68, 1, 1), ((13 << 16) | 292, 69));
        assert_eq!(outputs(50, 0, 0, 112, 1, 1), ((13 << 16) | 112, 66));
        assert_eq!(outputs(8, 1, 0, 0, 1, 0), ((18 << 16) | 270, 82));
        for kind in [4, 18, 26] {
            assert_eq!(outputs(kind, 0, 0, 157, 1, 1), (-1, 0));
            assert_eq!(outputs(kind, 0, 0, 158, 1, 1), ((31 << 16) | 270, 72));
            assert_eq!(outputs(kind, 1, 0, -180, 1, 1), ((31 << 16) | 90, 73));
        }
    }

    #[test]
    fn roundabout_and_signed_angles_keep_presence_distinct() {
        assert_eq!(outputs(6, 0, 0, 0, 1, 0), (-1, 65));
        assert_eq!(outputs(7, 1, 1, 0, 1, 1), (33 << 16, 96));
        assert_eq!(outputs(19, 0, 1, 0, 1, 0), ((32 << 16) | 180, 102));
        for (degrees, icon) in [
            (22, 96),
            (23, 97),
            (68, 99),
            (-90, 105),
            (-45, 107),
            (-22, 96),
        ] {
            assert_eq!(decide(72, degrees, 0, 0, 0, 0, 0), icon);
        }
        for (angle, signed, sign) in [(-315, 45, 1), (315, -45, -1), (-180, 180, 2), (361, 1, 2)] {
            assert_eq!(decide(70, angle, 0, 0, 0, 0, 0), signed + 180);
            assert_eq!(decide(71, angle, 1, 0, 0, 0, 0), sign + 1);
            assert_eq!(decide(71, angle, 0, 0, 0, 0, 0), 1);
        }
        assert_eq!(decide(71, 0, -1, 0, 0, 0, 0), -1);
        assert_eq!(outputs(0, 0, 0, -120, 1, 7), (-1, -1));
        assert_eq!(outputs(0, 0, 0, -120, i64::MAX, 3), (-1, -1));
    }
}
