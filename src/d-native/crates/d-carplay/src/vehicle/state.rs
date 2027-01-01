// SPDX-License-Identifier: GPL-3.0-or-later
//! Shared catalogue, phone request and confirmation rules for one VehicleState.
use super::{in_range, maximum, profile, Words, BOOL, DRIVER_TEMP, HEAT, NUM, PASS_TEMP, VENT};

const GROUPS: [i32; 22] = [
    515, 516, 517, 518, 532, 563, 566, 523, 527, 529, 537, 540, 544, 548, 558, 1025, 1029, 570,
    1033, 1037, 1041, 1045,
];

fn selected(mask: i32, id: i32) -> bool {
    GROUPS
        .iter()
        .position(|&x| x == id)
        .is_none_or(|i| mask & 1i32.wrapping_shl(i as u32) != 0)
}

pub(super) fn pair(id: i32) -> Option<usize> {
    // Each four-IID seat block contains the level and then the switch.
    // Reject both gaps and unsigned underflow before selecting a journal slot.
    const SPAN: u32 = 4 * (HEAT.len() + VENT.len()) as u32;
    let offset = id.wrapping_sub(HEAT[0]) as u32;
    (offset < SPAN && offset & 2 == 0).then_some((offset >> 2) as usize)
}

pub(super) fn bounds(range: i32) -> (i32, i32) {
    match range {
        1 => (33, 55),
        2 => (34, 64),
        _ => (34, 54),
    }
}

pub(super) fn acceptable(steps: i32, id: i32, kind: i32, raw: i64) -> bool {
    if matches!(id, DRIVER_TEMP | PASS_TEMP) {
        return in_range((steps >> 7) & 3, kind, raw);
    }
    let max = maximum(steps, id);
    if max >= 0 {
        return kind == NUM && (0..=i64::from(max)).contains(&raw);
    }
    if pair(id).is_some() {
        return kind == BOOL;
    }
    true
}

// Another sample can arrive between writing the two parts of a seat
// request. Wait for an internally consistent pair, independent of order.
// Bit 0 retires the request. Bit 1 publishes both values atomically.
pub(super) fn seat(steps: i32, id: i32, facts: i32, value: i64, until: i64) -> i32 {
    if pair(id).is_none()
        || !(0..=i64::from(maximum(steps, id))).contains(&value)
        || (value > 0) != (facts & 1 != 0)
        || (until > 0 && facts & 2 != 0)
    {
        return 0;
    }
    i32::from(facts & 4 == 0) | (i32::from(facts & 8 != 0 || facts & 16 == 0) << 1)
}

// A coincidentally matching sample in the middle of a button burst is
// not a confirmation. A backwards clock, as before, expires the hold.
pub(super) fn release(commanding: bool, equal: bool, age: i64) -> bool {
    !(0..super::HOLD).contains(&age) || (!commanding && equal)
}

pub(super) fn dispatch(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &[i32],
    x: i64,
    y: i64,
) -> Option<i32> {
    Some(match op {
        45 => {
            if !selected(a, b) || (b == 513 && !selected(a, c)) {
                return Some(0);
            }
            1 | (i32::from(b == 570 || b >= 1033) << 1)
                | (i32::from(matches!(c, DRIVER_TEMP | PASS_TEMP)) << 2)
        }
        46 => {
            let (lo, hi) = bounds(a);
            lo | (hi << 8)
        }
        47 => (a & !(3 << 29)) | (profile(<&Words>::try_from(data).ok()?).min(3) << 29),
        48 => i32::from(acceptable(a, b, c, x)),
        49 => seat(a, b, c, x, y),
        51 => pair(i32::try_from(x).ok()?)? as i32,
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seat_blocks_match_the_catalogue_including_gaps() {
        for id in (-1024..=4096).chain([i32::MIN, i32::MAX]) {
            let expected = HEAT
                .into_iter()
                .chain(VENT)
                .position(|key| id == key || id == key + 1);
            assert_eq!(pair(id), expected);
        }
    }

    #[test]
    fn one_mask_drives_the_service_and_characteristic() {
        for (i, &id) in GROUPS.iter().enumerate() {
            let bit = 1 << i;
            assert!(selected(bit, id));
            assert!(!selected(!bit, id));
            assert_eq!(dispatch(45, !bit, 513, id, &[], 0, 0), Some(0));
        }
        assert_eq!(dispatch(45, 0, 513, DRIVER_TEMP, &[], 0, 0), Some(5));
        assert_eq!(dispatch(45, -1, 1033, 1034, &[], 0, 0), Some(3));
        assert!(!acceptable(0, 1026, BOOL, 1));
        assert!(!acceptable(0, 1026, NUM, 3));
        assert!(acceptable(1, 1026, NUM, 3));
        assert!(acceptable(0, 1027, BOOL, 1));
        assert!(!acceptable(0, 1027, NUM, 1));
    }

    #[test]
    fn never_publish_only_half_a_seat_update() {
        assert_eq!(seat(0, 1026, 1, 0, 0), 0);
        assert_eq!(seat(0, 1026, 0, 1, 0), 0);
        assert_eq!(seat(0, 1026, 1, 3, 0), 0);
        assert_eq!(seat(0, 1026, 1 | 2 | 8, 1, 1), 0);
        assert_eq!(seat(0, 1026, 1 | 2 | 8, 1, 0), 3);
        assert_eq!(seat(0, 1026, 1 | 4 | 8, 1, 0), 2);
        assert_eq!(seat(0, 1026, 1 | 16, 1, 0), 1);
        assert_eq!(seat(0, 1026, 1 | 4 | 16, 1, 0), 0);
        assert_eq!(seat(0, 1026, 1 | 8 | 16, 1, 0), 3);
    }
}
