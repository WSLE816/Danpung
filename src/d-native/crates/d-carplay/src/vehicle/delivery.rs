// SPDX-License-Identifier: GPL-3.0-or-later
//! DCore observations belong to one VehicleState. Each Java object carries
//! its own seat journal. There is no cross-session timer or confirmation.
use super::{
    maximum, state, AC, AUTO, DRIVER, DRIVER_TEMP, DRIVER_ZONE, FAN, FAN_AUTO, FAN_ON, FRONT, HVAC,
    INTAKE, LOWER, LOWER_AUTO, MAX_DEFROST, PASSENGER, PASSENGER_ZONE, PASS_TEMP, REAR, STEER,
    SYNC, UPPER, UPPER_AUTO,
};

// First 22 entries follow the menu groups. The rest expire with the same
// OEM snapshot but never add a button. MAX AC needs both fan and compressor.
const OBSERVED: [i32; 34] = [
    AC,
    FAN_ON,
    MAX_DEFROST,
    DRIVER_TEMP,
    PASS_TEMP,
    DRIVER_ZONE,
    PASSENGER_ZONE,
    FAN,
    INTAKE,
    AUTO,
    SYNC,
    FRONT,
    REAR,
    UPPER,
    LOWER,
    1026,
    1030,
    STEER,
    1034,
    1038,
    1042,
    1046,
    HVAC,
    FAN_AUTO,
    DRIVER,
    PASSENGER,
    UPPER_AUTO,
    LOWER_AUTO,
    1027,
    1031,
    1035,
    1039,
    1043,
    1047,
];

// Do not modify a shared DCore reading or round an in-bounds set point.
fn adjustment(steps: i32, raw: i64) -> i32 {
    let range = (steps >> 7) & 3;
    if range == 0 {
        return 0;
    }
    let (lo, hi) = state::bounds(range);
    let half = f64::from_bits(raw as u64) * 2.0;
    if half < f64::from(lo) {
        lo
    } else if half > f64::from(hi) {
        hi
    } else {
        0
    }
}

fn snapshot(mask: i32, steps: i32, n: i32, data: &mut [i32], x: i64, y: i64) -> Option<i32> {
    let ids = data.get(..usize::try_from(n).ok()?)?;
    let mut seen = 0_u64;
    for (index, id) in OBSERVED.iter().enumerate() {
        if ids.contains(id) {
            seen |= 1_u64.wrapping_shl(index as u32);
        }
    }
    let [left, right, count, expired @ ..] = data else {
        return None;
    };
    if expired.len() < OBSERVED.len() {
        return None;
    }
    *left = adjustment(steps, x);
    *right = adjustment(steps, y);
    let mut missing = 0_usize;
    for (index, id) in OBSERVED.iter().enumerate() {
        if (seen.wrapping_shr(index as u32) & 1) == 0 {
            *expired.get_mut(missing)? = *id;
            missing = missing.wrapping_add(1);
        }
    }
    *count = missing as i32;
    if seen & 1 == 0 {
        seen &= !2;
    }
    Some(seen as i32 & mask & 0x3f_ffff)
}

const PAIRS: i32 = 0x3f;
const CONFIRM_MS: i64 = 1000;

// A specific level beats the accompanying switch regardless of map order.
// A positive tag 1..4 is a level+1, 5/6 the requested Boolean, 0 is idle.
fn pending(
    op: i32,
    steps: i32,
    id: i32,
    facts: i32,
    data: &mut [i32],
    value: i64,
    now: i64,
) -> Option<i32> {
    let [dirty, rest @ ..] = data else {
        return None;
    };
    if rest.len() != 18 {
        return None;
    }
    if op == 110 {
        *dirty |= facts & PAIRS;
        return Some(0);
    }
    let idx = state::pair(id)?;
    let bit = 1_i32.wrapping_shl(idx as u32);
    let [wanted, lo, hi] = rest.as_chunks_mut::<3>().0.get_mut(idx)?;
    if op == 108 {
        let level = id & 1 == 0;
        if level {
            if !(0..=i64::from(maximum(steps, id))).contains(&value) {
                return None;
            }
        } else if !matches!(value, 0 | 1) {
            return None;
        }
        *dirty |= bit;
        if level || facts & 1 == 0 {
            *wanted = (value as i32).wrapping_add(if level { 1 } else { 5 });
            *lo = now as i32;
            *hi = (now >> 32) as i32;
        }
        return Some(0);
    }
    let since = i64::from(*lo as u32) | (i64::from(*hi) << 32);
    let differs = match *wanted {
        0 => false,
        1..=4 => value != i64::from(wanted.wrapping_sub(1)),
        5 | 6 => facts & 1 != wanted.wrapping_sub(5),
        _ => return None,
    };
    let flags = (facts & 21) | (i32::from(differs) << 1) | (i32::from(*dirty & bit != 0) << 3);
    let waiting = (0..CONFIRM_MS).contains(&now.saturating_sub(since));
    let next = state::seat(steps, id, flags, value, i64::from(waiting));
    if next & 1 != 0 {
        *wanted = 0;
    }
    if next & 2 != 0 {
        *dirty &= !bit;
    }
    Some(i32::from(next & 2 != 0))
}

// The low byte selects publication, diagnostics and the sequence advance.
// The high byte carries the new 8-bit notification counter (including zero).
fn publication(facts: i32, id: i64, count: i64) -> i32 {
    if facts & 3 != 0 {
        return 0;
    }
    let mut action = 1 | (facts & 4);
    if facts & 8 != 0 {
        if !matches!(id, 2306 | 2309 | 2311 | 2317) {
            action |= 2;
        }
        if facts & 16 != 0 {
            action |= 8 | ((count.wrapping_add(1) as u8 as i32) << 8);
            action |= (facts & 32) >> 1;
        }
    }
    action
}

// One in-order batch per observation. The receiver resolves VM object
// equality (including OPACK data by content). Never treat an iid or seat
// level truncated to 32 bits as a genuine sensor report.
const HIDDEN: i32 = 1;
const SAME: i32 = 2;
const PRESENT: i32 = 4;
const HELD: i32 = 8;
const RELEASE: i32 = 1;
const SET: i32 = 2;
const REPEAT: i32 = 4;

fn wide(low: i32, high: i32) -> i64 {
    i64::from(low as u32) | (i64::from(high) << 32)
}

// The first 19 words belong to this session's pending seat receipts.
// Read seven words per key and compact scalar actions to three words.
// A seat pair needs at most twelve of its fourteen words, emitted last.
fn observations(steps: i32, mode: i32, count: i32, data: &mut [i32], now: i64) -> Option<i32> {
    let n = usize::try_from(count).ok()?;
    let (journal, rows) = data.split_at_mut_checked(19)?;
    let rows = rows.get_mut(..n.checked_mul(7)?)?;
    if n > super::SLOTS || mode & !3 != 0 {
        return None;
    }
    let live = mode & 1 != 0;
    let sending = mode & 2 != 0;
    let mut seats = [[[0; 3]; 2]; 6];
    let mut used = 0;
    for i in 0..n {
        let [lo, hi, flags, num, num_hi, age, age_hi] = *rows.as_chunks::<7>().0.get(i)?;
        if live && hi == 0 {
            if let Some(pair) = state::pair(lo) {
                let part = seats.get_mut(pair)?.get_mut((lo & 1) as usize)?;
                if part[0] != 0 {
                    return None;
                }
                *part = [flags, num, num_hi];
                continue;
            }
        }
        let mut action = 0;
        if flags & HELD != 0 {
            if !state::release(sending, flags & SAME != 0, wide(age, age_hi)) {
                continue;
            }
            action = RELEASE;
        }
        if flags & HIDDEN == 0 && flags & (PRESENT | SAME) != (PRESENT | SAME) {
            action |= SET;
        }
        if action != 0 {
            *rows.as_chunks_mut::<3>().0.get_mut(used)? = [lo, hi, action];
            used = used.wrapping_add(1);
        }
    }
    // Deliver level then switch after scalar values, even if the switch
    // was reported first. Resend both subscribed halves after a failed send.
    for (id, [[level, lo, hi], [on, value, upper]]) in
        super::HEAT.into_iter().chain(super::VENT).zip(seats)
    {
        if level & HIDDEN != 0 || level >> 4 != super::NUM || on >> 4 != super::BOOL {
            continue;
        }
        if upper != 0 || !matches!(value, 0 | 1) {
            return None;
        }
        let unchanged = level & SAME != 0 && on & (HIDDEN | SAME) != 0;
        let flags = value | (i32::from(sending) << 2) | (i32::from(unchanged) << 4);
        if pending(109, steps, id, flags, journal, wide(lo, hi), now)? != 1 {
            continue;
        }
        // Insert changed keys before repeat-only keys in the OPACK map.
        // If only the switch changed, it must precede the level.
        for action in [SET, REPEAT] {
            for key in [id, id.wrapping_add(1)] {
                *rows.as_chunks_mut::<3>().0.get_mut(used)? = [key, 0, action];
                used = used.wrapping_add(1);
            }
        }
    }
    Some(used as i32)
}

pub(super) fn dispatch(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i32> {
    match op {
        107 => snapshot(a, b, c, data, x, y),
        151 if y == 0 => observations(a, b, c, data, x),
        108 | 110 => pending(op, a, b, c, data, x, y),
        111 => Some(publication(a, x, y)),
        // Session sources: live, controls on, OEM client, fresh, preview-only,
        // and car attached. Bit 1 is independent of stale HVAC for audio.
        112 => {
            let enabled = a & 1 == 0 || a & 2 != 0;
            let fresh = enabled && (a & 4 == 0 || a & 8 != 0);
            Some(
                i32::from(fresh)
                    | (i32::from(enabled) << 1)
                    | (i32::from(a & (1 | 16 | 32) == 0) << 2)
                    | (i32::from(fresh && a & 32 != 0) << 3),
            )
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn mask_expires_a_missing_pair_and_never_invents_max_ac() {
        let mut ids = [0; 40];
        ids[..4].copy_from_slice(&[FAN_ON, SYNC, STEER, 9999]);
        assert_eq!(
            snapshot(
                -1,
                2 << 7,
                4,
                &mut ids,
                16f64.to_bits() as i64,
                34f64.to_bits() as i64
            ),
            Some((1 << 10) | (1 << 17))
        );
        assert_eq!(ids[..3], [34, 64, 31]);
        assert!(ids[3..34].contains(&AC));
        assert!(!ids[3..34].contains(&FAN_ON));
        assert_eq!(snapshot(-1, 0, 0, &mut ids, 0, 0), Some(0));
        assert_eq!(&ids[3..37], &OBSERVED);
        assert_eq!(snapshot(-1, 0, 0, &mut [0; 36], 0, 0), None);
    }
    #[test]
    fn switches_do_not_steal_levels_or_cross_sessions() {
        for level in super::super::HEAT.into_iter().chain(super::super::VENT) {
            for order in [[level, level + 1], [level + 1, level]] {
                let mut journal = [0; 19];
                let t = 4_294_967_279;
                for key in order {
                    assert_eq!(
                        pending(
                            108,
                            127,
                            key,
                            1,
                            &mut journal,
                            if key == level { 2 } else { 1 },
                            t
                        ),
                        Some(0)
                    );
                }
                assert_eq!(
                    pending(109, 127, level, 17, &mut journal, 1, t + 999),
                    Some(0)
                );
                assert_eq!(
                    pending(109, 127, level, 16, &mut journal, 2, t + 999),
                    Some(0)
                );
                assert_eq!(
                    pending(109, 127, level, 17, &mut journal, 1, t + 1000),
                    Some(1)
                );
                assert_eq!(
                    pending(109, 127, level, 17, &mut journal, 1, t + 1001),
                    Some(0)
                );
                assert_eq!(pending(110, 0, 0, -1, &mut journal, 0, 0), Some(0));
                assert_eq!(
                    pending(109, 127, level, 17, &mut [0; 19], 1, t + 1002),
                    Some(0)
                );
                assert_eq!(
                    pending(109, 127, level, 17, &mut journal, 1, t + 1002),
                    Some(1)
                );
            }
        }
    }

    #[test]
    fn batch_commits_holds_in_order_and_repeats_only_after_both_seat_updates() {
        const BOOL: i32 = super::super::BOOL << 4;
        const NUM: i32 = super::super::NUM << 4;
        let mut rows = [0; 19 + 8 * 7];
        let at = (1i64 << 32) + 1200;
        rows[19..].as_chunks_mut::<7>().0.copy_from_slice(&[
            [1027, 0, BOOL | PRESENT, 0, 0, 0, 0],
            [DRIVER_TEMP, 0, HELD | PRESENT, 0, 0, 2499, 0],
            [AC, 0, HELD | PRESENT, 0, 0, 2500, 0],
            [DRIVER, 0, HELD | SAME | PRESENT, 0, 0, 1, 0],
            [PASS_TEMP, 0, HELD | PRESENT, 0, 0, -1, -1],
            [1026, 0, NUM | SAME | PRESENT, 0, 0, 0, 0],
            [1026, 1, NUM, 1, 0, 0, 0],
            [1043, 0, BOOL, 1, 0, 0, 0],
        ]);
        let mut sending = rows;
        assert_eq!(dispatch(151, 127, 1, 8, &mut rows, at, 0), Some(8));
        assert_eq!(
            &rows[19..43],
            &[
                AC,
                0,
                RELEASE | SET,
                DRIVER,
                0,
                RELEASE,
                PASS_TEMP,
                0,
                RELEASE | SET,
                1026,
                1,
                SET,
                1026,
                0,
                SET,
                1027,
                0,
                SET,
                1026,
                0,
                REPEAT,
                1027,
                0,
                REPEAT
            ]
        );
        assert_eq!(dispatch(151, 127, 3, 8, &mut sending, at, 0), Some(7));
        assert_eq!(
            &sending[19..25],
            &[AC, 0, RELEASE | SET, PASS_TEMP, 0, RELEASE | SET]
        );
    }

    #[test]
    fn batch_preserves_seat_retry_on_incomplete_wide_or_stale_reports() {
        let mut data = [0; 19 + 14];
        let at = (1i64 << 32) - 60;
        assert_eq!(pending(108, 127, 1046, 0, &mut data[..19], 3, at), Some(0));
        let before = data;
        for (count, level, upper, switch, age) in [
            (1, 3, 0, 1, 10),
            (2, 3, 1, 1, 30),
            (2, 3, 0, 0, 50),
            (2, 1, 0, 1, 999),
        ] {
            data[19..].copy_from_slice(&[
                1046, 0, 32, level, upper, 0, 0, 1047, 0, 16, switch, 0, 0, 0,
            ]);
            assert_eq!(observations(127, 1, count, &mut data, at + age), Some(0));
            assert_eq!(data[..19], before[..19]);
        }
        assert_eq!(observations(127, 1, 2, &mut data, at + 1000), Some(4));
        assert_eq!(data[0], 0);
        assert_eq!(data[16], 0);
        assert_eq!(observations(127, 1, 2, &mut data[..32], at), None);
        assert_eq!(observations(127, 1, -1, &mut data, at), None);
        assert_eq!(observations(127, 4, 0, &mut data, at), None);
        assert_eq!(observations(127, 1, 41, &mut [0; 19 + 41 * 7], at), None);
    }
    #[test]
    fn an_inflight_echo_cannot_retire_an_unfinished_request() {
        let mut journal = [0; 19];
        assert_eq!(pending(108, 127, 1027, 0, &mut journal, 0, 100), Some(0));
        assert_eq!(pending(109, 127, 1026, 4, &mut journal, 0, 120), Some(1));
        assert_eq!(pending(109, 127, 1026, 1, &mut journal, 1, 200), Some(0));
        assert_eq!(pending(109, 127, 1026, 0, &mut journal, 0, 250), Some(1));
        assert_eq!(pending(109, 127, 1026, 1, &mut journal, 1, 260), Some(1));
    }
    #[test]
    fn notification_wrap_and_audio_permission_do_not_allow_climate() {
        assert_eq!(publication(60, AC.into(), 255), 31);
        assert_eq!(publication(60, 2317, 0), 285);
        assert_eq!(publication(61, 2317, 0), 0);
        assert_eq!(dispatch(112, 39, 0, 0, &mut [], 0, 0), Some(2));
        assert_eq!(dispatch(112, 47, 0, 0, &mut [], 0, 0), Some(11));
        assert_eq!(dispatch(112, 45, 0, 0, &mut [], 0, 0), Some(0));
    }
}
