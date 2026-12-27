// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay media slider. The Android worker reads the stock manager and
//! performs one operation at a time. Each write needs its own permission.
//! State belongs to one drag and is never retained across sessions.
const OK: i32 = 0;
const GONE: i32 = 1;
const LATE: i32 = 2;
const BUSY: i32 = 3;
const MUTED: i32 = 4;
const QUIET: i32 = 5;
const UNREADABLE: i32 = 6;
const IGNORED: i32 = 7;
const UNKNOWN_RANGE: i32 = 9;
const READ: i32 = 100;
const SET: i32 = 101;
const UNMUTE: i32 = 102;
use super::HOLD;
const CONFIRMED: i64 = 200;

// Drag flags. A mute pressed during the drag vetoes it to the end.
const START_MUTED: i32 = 1;
const LIFTED: i32 = 2;
const SILENCED: i32 = 4;

// Facts from a fresh stock observation.
const MUTED_NOW: i32 = 1;
const AV_OFF: i32 = 2;
const REAR: i32 = 4;
const SAME_STREAM: i32 = 8;
const SAME_RANGE: i32 = 16;
const ACTIVE: i32 = 32;

// Only 40% of the two verified stock ranges may be controlled.
fn cap(steps: i32) -> i32 {
    match steps {
        45 => 18,
        75 => 30,
        _ => 0,
    }
}

fn step(percent: i32, limit: i32) -> Option<i32> {
    if !(0..=100).contains(&percent) || !matches!(limit, 18 | 30) {
        return None;
    }
    Some(percent.wrapping_mul(limit).wrapping_add(50) / 100)
}

fn percent(level: i32, steps: i32, finger: i32) -> Option<i32> {
    if level < 0 || steps <= 0 {
        return None;
    }
    let limit = cap(steps);
    if limit > 0 && level > 0 && step(finger, limit) == Some(level) {
        return Some(finger);
    }
    // Unregistered devices can still report their actual unscaled level.
    unscaled(level, if limit != 0 { limit } else { steps })
}

pub(super) fn unscaled(level: i32, top: i32) -> Option<i32> {
    if level < 0 || top <= 0 {
        return None;
    }
    // Keep the KitKat DSO free of ARM EHABI 64-bit division helpers.
    let scaled = (level.min(top) as u32).checked_mul(100)?;
    Some(
        scaled
            .checked_add(top as u32 / 2)?
            .checked_div(top as u32)? as i32,
    )
}

fn allowed_stream(kind: i32, flags: i32) -> bool {
    matches!(kind, 21 | 22) || matches!(kind, 51..=53 | 60) && flags & AV_OFF == 0
}

fn same(level: i32, minimum: i32, steps: i32, percent: i32) -> bool {
    let limit = cap(steps);
    step(percent, limit).is_some_and(|goal| {
        (0..=limit).contains(&minimum)
            && (0..=steps).contains(&level)
            && (level == minimum.max(goal) || (percent == 100 && level >= limit))
    })
}

// The caller supplies the sampled maximum, minimum, level, stream type,
// drag flags and the pending goal. Only this module writes the latter two.
fn action(
    op: i32,
    value: i32,
    flags: i32,
    gate: i32,
    state: &mut [i32; 6],
    age: i64,
    since: i64,
) -> Option<i32> {
    let [steps, minimum, level, kind, mut drag, goal] = *state;
    if !matches!(op, 24..=27) || drag & !7 != 0 {
        return None;
    }
    if op == 27 {
        if level < 0 {
            return Some(UNREADABLE);
        }
        if level != goal {
            return Some(IGNORED);
        }
        return Some(if goal > 0 && drag == START_MUTED {
            UNMUTE
        } else {
            OK
        });
    }
    if op == 26 && flags & ACTIVE == 0 {
        return Some(GONE);
    }
    if !(0..HOLD).contains(&age) {
        return Some(LATE);
    }
    if op == 24 {
        return Some(
            if (0..CONFIRMED).contains(&since) && same(level, minimum, steps, value) {
                OK
            } else {
                READ
            },
        );
    }
    if level < 0 || steps <= 0 {
        return Some(UNREADABLE);
    }
    let limit = cap(steps);
    if limit == 0 || !(0..=limit).contains(&minimum) || level > steps {
        return Some(UNKNOWN_RANGE);
    }
    if !allowed_stream(kind, flags) {
        return Some(BUSY);
    }
    if flags & MUTED_NOW == 0 {
        drag &= !START_MUTED;
    } else if drag & START_MUTED == 0 || drag & LIFTED != 0 {
        drag |= SILENCED;
    }
    state[4] = drag;
    if drag & SILENCED != 0 {
        return Some(MUTED);
    }
    if op == 25 {
        state[5] = minimum.max(step(value, limit)?);
        return Some(if same(level, minimum, steps, value) {
            OK
        } else {
            SET
        });
    }
    // Recheck both the screen and the audio owner after the intervening
    // service calls. Permission for setVolume never implies permission to unmute.
    if flags & SAME_RANGE == 0 || !(minimum..=limit).contains(&goal) {
        return Some(UNKNOWN_RANGE);
    }
    if flags & SAME_STREAM == 0 {
        return Some(BUSY);
    }
    if flags & REAR != 0 {
        return Some(QUIET);
    }
    if gate != 0 {
        return (10..=99).contains(&gate).then_some(gate);
    }
    match value {
        SET => Some(SET),
        UNMUTE if level == goal && goal > 0 && drag == START_MUTED => {
            state[4] |= LIFTED;
            Some(UNMUTE)
        }
        UNMUTE => Some(OK),
        _ => None,
    }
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
        20 => Some(cap(a)),
        21 => step(a, b),
        22 => percent(a, b, c),
        23 => Some(match x {
            2306 | 2317 => 1,
            2309 | 2311 | 2314 | 2321 => 2,
            _ => 0,
        }),
        24..=27 => action(op, a, b, c, data.try_into().ok()?, x, y),
        28 => Some(i32::from(a > 0 && b != 14 && matches!(c, 21 | 22))),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_step_and_the_physical_upper_limit() {
        for steps in [45, 75] {
            let limit = cap(steps);
            for finger in 0..=100 {
                let level = step(finger, limit).unwrap_or(-1);
                assert!((0..=limit).contains(&level));
                assert_eq!(
                    percent(level, steps, finger),
                    Some(if level == 0 { 0 } else { finger })
                );
            }
            for level in 0..=steps {
                assert_eq!(
                    step(percent(level, steps, -1).unwrap_or(-1), limit),
                    Some(level.min(limit))
                );
            }
        }
        assert_eq!(step(101, 30), None);
        assert_eq!(percent(1, 0, -1), None);
    }

    #[test]
    fn both_writes_require_an_active_owner_and_a_stable_range() {
        let ready = ACTIVE | SAME_STREAM | SAME_RANGE | MUTED_NOW;
        let mut s = [45, 0, 10, 22, START_MUTED, -1];
        assert_eq!(action(25, 80, MUTED_NOW, 0, &mut s, 0, 0), Some(SET));
        assert_eq!(s[5], 14);
        for request in [SET, UNMUTE] {
            for (missing, why) in [
                (ACTIVE, GONE),
                (SAME_STREAM, BUSY),
                (SAME_RANGE, UNKNOWN_RANGE),
            ] {
                assert_eq!(
                    action(26, request, ready & !missing, 0, &mut s, 10, 0),
                    Some(why)
                );
            }
            assert_eq!(action(26, request, ready, 15, &mut s, 10, 0), Some(15));
            assert_eq!(action(26, request, ready, 0, &mut s, 2500, 0), Some(LATE));
            assert_eq!(
                action(26, request, ready | REAR, 0, &mut s, 20, 0),
                Some(QUIET)
            );
            assert_eq!(
                action(26, request, ready, 0, &mut s, 2499, 0),
                Some(request)
            );
            s[2] = 14;
        }
        assert_eq!(action(25, 90, MUTED_NOW, 0, &mut s, 1, 0), Some(MUTED));
    }
}
