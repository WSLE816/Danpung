// SPDX-License-Identifier: GPL-3.0-or-later
//! AA callback consistency, projection symbol choices and clock windows.
//! The event/side table is a guard against pairing a stale OEM callback
//! with the current phone step. Oracle SHA256
//! 707c822350484f69b369f6d1ca1fa894270d23e797278cd81f8f4fd45625844a.
use d_kitkat_rt::{
    digits::{canonical, hex16},
    words::Record,
};
const EVENT: [i32; 51] = [
    0, 14, 2, 3, 3, 3, 3, 4, 4, 5, 5, 6, 6, 3, 3, 7, 7, 7, 7, 7, 7, 3, 3, 8, 8, 9, 9, 10, 10, 10,
    13, 13, 13, 13, 13, 13, 14, 16, 16, 19, 19, 19, 19, 13, 13, 13, 13, 16, 16, 16, 16,
];
const SIDE: [i32; 51] = [
    3, 3, 3, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 3, 3, 2,
    2, 2, 1, 1, 3, 3, 3, 3, 3, 1, 2, 3, 2, 3, 2, 3, 3, 3, 3,
];
const MATCH: i32 = 1;
const KNOWN: i32 = 2;
const AHEAD: i32 = 3;
const NEXT: i32 = 4;
const CIRCLE: i32 = 5;
const APPROACH: i32 = 6;
const OPEN: i32 = 7;
const INITIAL: i32 = 8;
const AWAIT: i32 = 9;
const MOVE: i32 = 10;
const RECENT: i32 = 11;
const RETIRE: i32 = 12;
const LEGACY: i32 = 13;
const BASIS: i32 = 14;
const PREPARE: i32 = 15;
const RESUME: i32 = 16;
const HELD: i32 = 17;
const LANE_SIDE: i32 = 18;

const CURRENT: i32 = 1;
const SLOT: i32 = 2;
const READY: i32 = 4;
const BLOCKED: i32 = 8;
const WAITING: i32 = 16;
const FIRST: i32 = 32;
const BROKEN: i32 = 64;
const FRESH: i32 = 128;
const PAIRED: i32 = 256;
const MEASURED: i32 = 512;

fn settings(v: &mut [i32]) -> Option<i32> {
    const RANGE: [(i32, i32); 13] = [
        (0, 1),
        (0, 20),
        (0, 200),
        (500, 5000),
        (0, 300),
        (100, 3000),
        (100, 15000),
        (0, 2),
        (1, 600),
        (0, 1),
        (-250, 0),
        (0, 250),
        (0, 1),
    ];
    if v.len() > 91 {
        return None;
    }
    let (prefix, fields) = v.split_at_mut_checked(19)?;
    let [49, 46, revision @ .., 46] = prefix else {
        return None;
    };
    hex16(revision)?;
    let mut parts = fields.split(|&x| x == 44);
    let vals = prefix.first_chunk_mut::<13>()?;
    for (out, (lo, hi)) in vals.iter_mut().zip(RANGE) {
        *out = canonical(parts.next()?)?;
        if !(lo..=hi).contains(out) {
            return None;
        }
    }
    if parts.next().is_some() || vals[5] > vals[6] || vals[7] == 1 && vals[8] > 60 {
        return None;
    }
    Some(1)
}

fn known(kind: i32) -> bool {
    EVENT.get(kind as usize).is_some_and(|&x| x != 0)
}
pub(super) fn matched(kind: i32, event: i32, side: i32) -> bool {
    (1..=3).contains(&side)
        && EVENT.get(kind as usize) == Some(&event)
        && SIDE
            .get(kind as usize)
            .is_some_and(|&wanted| wanted == 3 || wanted == side)
}
fn fork(event: i32, side: i32, alternate: bool) -> i32 {
    match (event, side, alternate) {
        (9, 1, true) => 71,
        (9, 2, true) => 66,
        (9, 1, false) => 174,
        (9, 2, false) => 173,
        _ => 0,
    }
}
fn circle(mut facts: i32, kind: i32, event: i32, side: i32, angle: i32, flags: i32) -> i32 {
    let valid = CURRENT | SLOT | READY;
    if flags & (valid | BLOCKED) == valid
        && known(kind)
        && event == 13
        && matched(kind, event, side)
    {
        facts |= kind << 3;
        if (0..=360).contains(&angle) {
            facts |= angle.wrapping_add(1) << 9
        }
    }
    facts
}
fn ready(flags: i32) -> bool {
    let required = CURRENT | READY | SLOT;
    flags & (required | BROKEN | WAITING | BLOCKED) == required
}
fn open(words: &[i32]) -> Option<i32> {
    let &[flags, icon, unit, kind, event, side, meters, sent, emitted, hand] = words else {
        return None;
    };
    let proof = FRESH | PAIRED | MEASURED;
    Some(i32::from(
        ready(flags)
            && flags & proof == proof
            && icon > 0
            && matches!(unit, 0 | 1)
            && meters == sent
            && event == emitted
            && side == hand
            && matched(kind, event, side)
            && family(kind) == 1,
    ))
}
pub(super) fn family(kind: i32) -> i32 {
    match kind {
        2 => 2,
        39..=42 => 3,
        3..=26 | 30..=35 | 43..=46 => 1,
        _ => 0,
    }
}
fn approach(words: &[i32]) -> Option<i32> {
    let &[event, meters, steps, destinations, estimates, total, speed, gap, policy, pending, whole] =
        words
    else {
        return None;
    };
    Some(i32::from(
        (3..=5).contains(&event)
            && (1..=50).contains(&meters)
            && steps == 1
            && destinations <= 1
            && estimates == 1
            && (meters..=100).contains(&total)
            && (0..=30).contains(&speed)
            && gap != 0
            && policy != 0
            && (pending == 0 || whole == 0),
    ))
}
fn age(now: i64, at: i64) -> i64 {
    now.saturating_sub(at)
}
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match (op, v) {
        (MATCH, [kind, event, side]) => Some(i32::from(matched(*kind, *event, *side))),
        (KNOWN, _) => Some(i32::from(known(aux as i32))),
        (AHEAD, [event, side, alternate]) => Some(fork(*event, *side, *alternate != 0)),
        (NEXT, [kind, alternate]) => Some(if matches!(*kind, 25 | 26) {
            fork(9, *SIDE.get(*kind as usize)?, *alternate != 0)
        } else {
            0
        }),
        (CIRCLE, [facts, kind, event, side, angle, flags]) => {
            Some(circle(*facts, *kind, *event, *side, *angle, *flags))
        }
        (APPROACH, row) => approach(row),
        (OPEN, row) => open(row),
        (INITIAL, [flags, distance, emitted]) => Some(
            if ready(*flags) && *flags & FIRST != 0 && *distance > 0 && *distance == *emitted {
                *distance
            } else {
                0
            },
        ),
        (AWAIT, _) => Some(i32::from(aux > 0 && (0..=200).contains(&age(now, aux)))),
        (MOVE, [count, last, speed]) => {
            if age(now, aux) <= 5000 {
                *count = 0
            } else {
                *last = *speed;
                *count = if *speed >= 10 {
                    count.saturating_add(1).min(1000)
                } else {
                    0
                }
            }
            Some(1)
        }
        (RECENT, _) => Some(i32::from((0..=15000).contains(&age(now, aux)))),
        (RETIRE, [moving, tunnel]) => Some(match *tunnel {
            1 => 0,
            2 => 1,
            _ if *moving >= 2 => 2,
            _ => 0,
        }),
        (LEGACY, [index, has, same]) => Some(
            if *index >= 0 || *same == 0 || !(0..=15000).contains(&age(now, aux)) {
                2
            } else {
                i32::from(*has != 0)
            },
        ),
        (BASIS, words) => {
            let (args, tail) = words.split_first_chunk_mut::<4>()?;
            let [gap, same, meters, emitted] = *args;
            let distance = i64::get(&mut tail.iter())?;
            let at = if gap == 0 || distance < 0 {
                now
            } else if same != 0 && meters == emitted {
                distance.max(aux)
            } else {
                distance
            };
            at.put(&mut args.iter_mut())?;
            Some(1)
        }
        (PREPARE, [status, same, pending, passed, buffering, peer, changed, keeping]) => {
            let queued =
                *same != 0 && (*pending != 0 || *passed != 0 && *buffering != 0 && *peer == 0);
            let setup = *status == 2 || *changed != 0;
            let deliver = queued && *status == 3 && *changed != 0;
            Some(
                i32::from(setup)
                    | if deliver {
                        2
                    } else if *keeping == 0 {
                        4
                    } else {
                        0
                    },
            )
        }
        (RESUME, [known, same, owner, active, changed, rise, late, whole]) => {
            if *known == 0
                || *same == 0
                || *owner == 0
                || *active == 0
                || *changed == 0 && *rise != 0 && *late == 0
            {
                Some(0)
            } else {
                Some(if *whole == 0 { 1 } else { 2 })
            }
        }
        (HELD, words) => {
            let stopped = i64::get(&mut words.iter())?;
            let dt = age(now, aux);
            Some(if dt < 0 {
                0
            } else if dt <= 600000i64.saturating_add(stopped) {
                1
            } else {
                2
            })
        }
        (LANE_SIDE, _) => Some(match aux {
            2..=4 => 2,
            5..=8 => 1,
            _ => 0,
        }),
        (50, fields) => Some(settings(fields).unwrap_or(0)),
        (56, _) => Some(family(aux as i32)),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn text(s: &str) -> std::vec::Vec<i32> {
        s.bytes().map(i32::from).collect()
    }
    #[test]
    fn only_a_complete_compatible_display_policy_is_visible() {
        let mut valid = text("1.1234567890abcdef.1,8,40,1000,100,1500,12000,1,30,0,-120,80,1");
        assert_eq!(settings(&mut valid), Some(1));
        for bad in [
            "1.1234567890abcdef.1,08,40,1000,100,1500,12000,1,30,0,-120,80,1",
            "1.1234567890abcdef.1,8,40,1000,100,1500,12000,1,61,0,-120,80,1",
            "1.1234567890abcdef.1,8,40,1000,100,1500,1200,1,30,0,-120,80,1",
            "1.1234567890abcdef.1,8,40,1000,100,1500,12000,1,30,0,-120,80,1,0",
        ] {
            assert_eq!(settings(&mut text(bad)), None);
        }
    }
    #[test]
    fn time_boundaries_and_order_rollback() {
        for (op, ms) in [(AWAIT, 200), (RECENT, 15_000)] {
            for (delta, expected) in [(-1, 0), (0, 1), (ms, 1), (ms + 1, 0)] {
                assert_eq!(dispatch(op, &mut [], 221 + delta, 221), Some(expected));
            }
        }
        assert_eq!(dispatch(AWAIT, &mut [], 1, 0), Some(0));
        for (age, expected) in [(-1, 0), (0, 1), (600_500, 1), (600_501, 2)] {
            assert_eq!(dispatch(HELD, &mut [500, 0], 19 + age, 19), Some(expected));
        }
        let mut moving = [1, 13, 10];
        assert_eq!(dispatch(MOVE, &mut moving, 5000, 0), Some(1));
        assert_eq!(moving, [0, 13, 10]);
        assert_eq!(dispatch(MOVE, &mut moving, 5001, 0), Some(1));
        assert_eq!(moving, [1, 10, 10]);
        assert_eq!(dispatch(MOVE, &mut moving, 6000, 0), Some(1));
        assert_eq!(moving[0], 2);
        assert_eq!(dispatch(RETIRE, &mut [2, 1], 0, 0), Some(0));
        assert_eq!(dispatch(RETIRE, &mut [2, 0], 0, 0), Some(2));
    }
    #[test]
    fn callback_requires_the_current_step_and_explicit_side() {
        assert!(!known(0));
        assert!(known(50));
        assert!(!known(51));
        assert!(matched(9, 5, 1));
        assert!(!matched(9, 5, 2));
        assert!(!matched(9, 4, 1));
        assert!(matched(39, 19, 3));
        assert!(!matched(39, 19, 0));
        assert_eq!(fork(9, 1, false), 174);
        assert_eq!(fork(9, 2, true), 66);
        assert_eq!(circle(4, 32, 13, 2, 0, 7), 4 | (32 << 3) | (1 << 9));
        assert_eq!(circle(4, 32, 13, 1, 30, 7), 4);
    }
    #[test]
    fn all_receipts_required_for_a_tunnel_countdown() {
        let flags = CURRENT | READY | SLOT | FRESH | PAIRED | MEASURED;
        let mut v = [flags, 71, 0, 9, 5, 1, 75, 75, 5, 1];
        assert_eq!(open(&v), Some(1));
        for bit in [
            CURRENT, READY, SLOT, WAITING, BROKEN, BLOCKED, MEASURED, PAIRED, FRESH,
        ] {
            v[0] = flags ^ bit;
            assert_eq!(open(&v), Some(0));
        }
    }
    #[test]
    fn elapsed_time_and_motion_are_not_interchangeable() {
        let mut m = [2, 4, 10];
        assert_eq!(dispatch(MOVE, &mut m, 6000, 1000), Some(1));
        assert_eq!(m, [0, 4, 10]);
        dispatch(MOVE, &mut m, 6001, 1000);
        assert_eq!(m, [1, 10, 10]);
        assert_eq!(dispatch(AWAIT, &mut [], 1200, 1000), Some(1));
        assert_eq!(dispatch(AWAIT, &mut [], 1201, 1000), Some(0));
        assert_eq!(dispatch(HELD, &mut [3000, 0], 604000, 1000), Some(1));
        assert_eq!(dispatch(HELD, &mut [3000, 0], 604001, 1000), Some(2));
    }
}
