// SPDX-License-Identifier: GPL-3.0-or-later
//! AA callback consistency, projection symbol choices and clock windows.
//! The event/side table is a guard against pairing a stale OEM callback
//! with the current phone step. Oracle SHA256
//! 707c822350484f69b369f6d1ca1fa894270d23e797278cd81f8f4fd45625844a.
use d_kitkat_rt::{
    digits::{canonical, hex16},
    words::Record,
};
mod display;

const EVENT: [u8; 51] = [
    0, 14, 2, 3, 3, 3, 3, 4, 4, 5, 5, 6, 6, 3, 3, 7, 7, 7, 7, 7, 7, 3, 3, 8, 8, 9, 9, 10, 10, 10,
    13, 13, 13, 13, 13, 13, 14, 16, 16, 19, 19, 19, 19, 13, 13, 13, 13, 16, 16, 16, 16,
];
const SIDE: [u8; 51] = [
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
const OTHER_EPOCH: i32 = 1024;
const OTHER_STEP: i32 = 2048;
const ARCHIVE: i32 = 161;
const LEGACY_INPUT: i32 = 162;
const QUIET_COMMIT: i32 = 163;
const DISTANCE: i32 = 164;
const STOP: i32 = 165;
const TRACE: i32 = 166;
const CALLBACK: i32 = 181;
const ALLOCATE: i32 = 182;
const RESTORE_LIST: i32 = 183;
const CIRCLE_ICON: i32 = 184;
const RETAIN: i32 = 185;

fn paired(flags: i32) -> bool {
    let slot = CURRENT | READY | SLOT;
    flags & (slot | OTHER_EPOCH | OTHER_STEP) == slot
}

fn settings(v: &mut [i32]) -> Option<i64> {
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
    let id = hex16(revision)?;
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
    Some(id)
}

// Property order differs from the filter ABI. Publish one immutable
// receiver row so every callback, trace and lane estimate sees one revision.
fn route_settings(words: &mut [i32]) -> Option<i32> {
    let parsed = settings(words);
    let out = words.first_chunk_mut::<15>()?;
    let Some(revision) = parsed else {
        // Unfiltered main guidance still has bounded lane offsets.
        *out = [
            0, 0, 8, 40, 1000, 100, 1500, 12000, 0, 30, 0, -120, 80, 0, 0,
        ];
        return Some(0);
    };
    let [paired, margin, base, long, extra, pair, hold, gap, seconds, confirm, min, max, fork, ..] =
        *out;
    *out = [
        paired,
        confirm,
        margin,
        base,
        long,
        extra,
        pair,
        hold,
        gap,
        seconds,
        1,
        min,
        max,
        fork,
        ((revision as u64) >> 40) as i32,
    ];
    Some(1)
}

pub(super) fn known(kind: i32) -> bool {
    EVENT.get(kind as usize).is_some_and(|&x| x != 0)
}
pub(super) fn matched(kind: i32, event: i32, side: i32) -> bool {
    (1..=3).contains(&side)
        && EVENT
            .get(kind as usize)
            .is_some_and(|&value| i32::from(value) == event)
        && SIDE
            .get(kind as usize)
            .is_some_and(|&wanted| wanted == 3 || i32::from(wanted) == side)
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
    if paired(flags)
        && flags & BLOCKED == 0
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
    paired(flags) && flags & (BROKEN | WAITING | BLOCKED) == 0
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

// The receiver keeps weak Java handles. The wire and clock decisions do not
// consult the VM. A fresh sample must not trigger ownership reads or timers.
const IDLE: i32 = 28;
const ACCEPT: i32 = 29;

fn held_age(dt: i64, stopped: i64) -> i32 {
    if dt < 0 {
        0
    } else if dt <= 600_000i64.saturating_add(stopped) {
        1
    } else {
        2
    }
}

fn idle(args: &[i32], now: i64, at: i64) -> Option<i32> {
    let (flags, tail) = args.split_first_chunk::<7>()?;
    let [prev, guarded, keep, attached, tunnel, beat, moving] = *flags;
    if guarded != 0 {
        return Some(i32::from(prev != 0));
    }
    let mut it = tail.iter();
    let basis = i64::get(&mut it)?;
    let stopped = i64::get(&mut it)?;
    let within = |stamp, extension| match held_age(age(now, stamp), stopped) {
        1 => true,
        2 => extension,
        _ => false,
    };
    if keep == 0 || !within(basis, tunnel == 1) || !within(at, attached != 0 && tunnel == 1) {
        return Some(3); // expire
    }
    if beat != 0 {
        if tunnel == 2 {
            return Some(4);
        } // motion after a stale tunnel
        if tunnel == 0 && moving >= 2 {
            return Some(5);
        } // consult the route filter
    }
    Some(if prev != 0 { 1 } else { 2 }) // hold / enter hold
}

fn awaiting(now:i64,at:i64)->bool {
    at>0 && (0..=200).contains(&age(now,at))
}
fn motion(count:&mut i32,last:&mut i32,speed:i32,now:i64,at:i64) {
    if age(now,at)<=5000 {
        *count=0;
    } else {
        *last=speed;
        *count=if speed>=10 {count.saturating_add(1).min(1000)} else {0};
    }
}

fn age(now: i64, at: i64) -> i64 {
    now.saturating_sub(at)
}
#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match (op, v) {
        (207, words) => display::step(words,now,aux),
        (208, words) => display::pulse(words,now,aux),
        (ARCHIVE, [present, remembered, count]) => Some(i32::from(
            *present == 1 && (*remembered == 1 || (0..8).contains(count)),
        )),
        (LEGACY_INPUT, [present, remembered, count, active, existing, retired, rich, lane]) => {
            let allowed = *present == 1
                && *remembered == 0
                && *retired == 0
                && *active != 2
                && (*active == 1 || *existing == 1 || (0..8).contains(count))
                && (*rich == 0 || *lane < 0);
            Some(if !allowed {
                0
            } else if *rich == 0 {
                1
            } else {
                2
            })
        }
        (QUIET_COMMIT, fields) => display::commit(fields,now,aux),
        (DISTANCE, [flags, kind, meters, emitted]) => {
            let slot = READY | SLOT;
            if *flags & slot != slot {
                return Some(0);
            }
            let current = *flags & CURRENT != 0 && known(*kind);
            let matched = current && paired(*flags);
            let seen = current && meters == emitted;
            Some(
                1 | (i32::from(seen) << 1)
                    | (i32::from(seen && matched && *flags & FIRST != 0) << 2)
                    | (i32::from(matched) << 3),
            )
        }
        (STOP, [live, shown, owner, rich, legacy, sent]) => {
            let main = *owner == 1 || *rich == 1;
            let release = *live != 0 && (main || *shown == 1 || *legacy == 1 || *sent == 1);
            Some(i32::from(release) | (i32::from(main) << 1))
        }
        (TRACE, [seq, keeping, action]) => {
            *seq = if (0..99_999_999).contains(seq) {
                seq.saturating_add(1)
            } else {
                1
            };
            Some(if *keeping == 1 { 1 } else { *action })
        }
        (CALLBACK, [event, buffering, pending, suppressed, delivering]) => Some(match *event {
            // A queued OEM turn is held until its semantic packet completes.
            _ if *buffering != 0 && (*pending != 0 || *suppressed != 0) => {
                i32::from(*suppressed != 0 && *event < 32)
            }
            0x22 => 2, // lane input must never reach the side-based encoder
            _ if *suppressed == 0 && *delivering == 0 => {
                if *event < 32 {
                    7
                } else {
                    6
                }
            }
            0x21 => 3, // textual dump
            32.. => 4, // unrelated callback
            _ => 5,    // check this turn against the current phone step
        }),
        (ALLOCATE, _) => Some(i32::from((0..8).contains(&aux))),
        (RESTORE_LIST, [blanked, live, has_list, same, meters, speed]) => {
            if *blanked == 0 && (*live != 1 || *has_list != 0) {
                return Some(0);
            }
            // A returning turn under three seconds away may still be the
            // one just cleared in a tunnel. Let a different step through.
            let near = *same == 1
                && *meters >= 0
                && i64::from(*meters).saturating_mul(3600) < i64::from(*speed).saturating_mul(3000);
            Some(if near && (aux == 0 || now < aux) {
                2
            } else if near && age(now, aux) < 3000 {
                0
            } else {
                1
            })
        }
        (CIRCLE_ICON, _) => Some(i32::from(matches!(aux,0x60..=0x6a|0xc0..=0xca))),
        (RETAIN, words) => display::retain(words,now,aux),
        (MATCH, [kind, event, side]) => Some(i32::from(matched(*kind, *event, *side))),
        (KNOWN, _) => Some(i32::from(known(aux as i32))),
        (AHEAD, [event, side, alternate]) => Some(fork(*event, *side, *alternate != 0)),
        (NEXT, [flags, current, kind, alternate, blocked, keeping]) => {
            if *blocked != 0
                || *keeping != 1
                || !paired(*flags)
                || *flags & BLOCKED != 0
                || !known(*current)
            {
                return Some(-1);
            }
            match *kind {
                -1 => Some(0),
                25 | 26 => Some(fork(
                    9,
                    i32::from(*SIDE.get(*kind as usize)?),
                    *alternate != 0,
                )),
                _ => Some(-1),
            }
        }
        (NEXT, [kind, alternate]) => Some(if matches!(*kind, 25 | 26) {
            fork(9, i32::from(*SIDE.get(*kind as usize)?), *alternate != 0)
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
        (AWAIT, _) => Some(i32::from(awaiting(now,aux))),
        (MOVE, [count, last, speed]) => {
            motion(count,last,*speed,now,aux);
            Some(1)
        }
        (RECENT, _) => Some(i32::from((0..=15000).contains(&age(now, aux)))),
        (RETIRE, [_, _, _, moving, ..]) => Some(match aux {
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
        // Do not consult the cluster or disturb an open packet before the
        // filter deadline. The retry and packet assembler share one window.
        (RESUME, [changed]) => Some(i32::from(*changed == 1 || now >= aux)),
        (RESUME, []) => Some(crate::envelope::WINDOW as i32),
        (RESUME, [known, same, owner, active, changed, rise, late, whole, new_step]) => {
            if *known == 0
                || *same == 0
                || *owner == 0
                || *active == 0
                || *changed == 0 && *rise != 0 && *late == 0
            {
                Some(0)
            } else {
                Some(if *whole == 0 { 1 } else if *new_step == 0 { 2 } else { 3 })
            }
        }
        (HELD, words) => Some(held_age(age(now, aux), i64::get(&mut words.iter())?)),
        (IDLE, args) => display::silence(args,now,aux),
        (ACCEPT, [status, fresh, over, speaker, suppressed]) => {
            // 1 render, 2 trace, 4 invalidate, 8 close callback window,
            // 16 remember semantic input. The latter two precede rendering.
            let mut action = match *status {
                2 | 3 if *fresh == 1 => 1,
                2 | 3 if *over != 0 && *speaker == 0 => 2,
                2 | 3 => 2 | 4,
                -1 if aux == 0x72 => 2 | 4,
                -1 => 4,
                _ => 0,
            };
            if aux == 0x73 && *suppressed == 1 { action |= 8; }
            if *status == 2 { action |= 16; }
            Some(action)
        }
        (LANE_SIDE, _) => Some(match aux {
            2..=4 => 2,
            5..=8 => 1,
            _ => 0,
        }),
        (50, fields) => Some(i32::from(settings(fields).is_some())),
        (205, fields) => route_settings(fields),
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
    fn filter_frame_and_lane_offsets_share_one_validated_policy() {
        let mut v = text("1.fedcba9876543210.1,8,40,1000,100,1500,12000,1,30,0,-120,80,1");
        assert_eq!(dispatch(205, &mut v, 0, 0), Some(1));
        assert_eq!(
            &v[..15],
            &[1, 0, 8, 40, 1000, 100, 1500, 12000, 1, 30, 1, -120, 80, 1, 0xfedcba]
        );
        for mut row in [
            std::vec![0;15],
            text("1.0123456789abcdef.1,8,40,1000,100,1500,12000,1,61,1,-120,80,1"),
        ] {
            assert_eq!(dispatch(205, &mut row, 0, 0), Some(0));
            assert_eq!(
                &row[..15],
                &[0, 0, 8, 40, 1000, 100, 1500, 12000, 0, 30, 0, -120, 80, 0, 0]
            );
        }
        assert_eq!(dispatch(205, &mut [0; 14], 0, 0), None);
    }

    #[test]
    fn only_a_complete_compatible_display_policy_is_visible() {
        let mut valid = text("1.1234567890abcdef.1,8,40,1000,100,1500,12000,1,30,0,-120,80,1");
        assert_eq!(dispatch(50, &mut valid, 0, 0), Some(1));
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
    fn receiver_gates_and_tunnel_list_restore() {
        for event in 0..=35 {
            for b in [0, 1] {
                for p in [0, 1] {
                    for s in [0, 1] {
                        for d in [0, 1] {
                            let n = dispatch(CALLBACK, &mut [event, b, p, s, d], 0, 0).unwrap();
                            assert_eq!(n < 2, b == 1 && (p == 1 || s == 1));
                            if n >= 2 {
                                assert_eq!(n == 2, event == 34);
                            }
                            if event == 34 {
                                assert!(n == 0 || n == 2);
                            }
                            if n == 1 {
                                assert!(event < 32 && s == 1);
                            }
                        }
                    }
                }
            }
        }
        for (m, at, time, expected) in [
            (24, 0, 99, 2),
            (24, 99, 3098, 0),
            (24, 99, 3099, 1),
            (25, 0, 99, 1),
            (24, 99, 98, 2),
        ] {
            assert_eq!(
                dispatch(RESTORE_LIST, &mut [1, 0, 1, 1, m, 30], time, at),
                Some(expected)
            );
        }
        assert_eq!(
            dispatch(RESTORE_LIST, &mut [0, 1, 1, 1, 10, 100], 45, 0),
            Some(0)
        );
        assert_eq!(
            dispatch(RESTORE_LIST, &mut [1, 1, 1, 0, 10, 100], 45, 0),
            Some(1)
        );
        for n in 0..10 {
            assert_eq!(dispatch(ALLOCATE, &mut [0], 0, n), Some(i32::from(n < 8)));
        }
        assert_eq!(dispatch(NEXT, &mut [7, 3, 25, 0, 0, 1], 0, 0), Some(174));
        assert_eq!(dispatch(NEXT, &mut [7, 3, -1, 0, 0, 1], 0, 0), Some(0));
        for bit in [BLOCKED, OTHER_EPOCH, OTHER_STEP] {
            assert_eq!(
                dispatch(NEXT, &mut [7 | bit, 3, 25, 0, 0, 1], 0, 0),
                Some(-1)
            );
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
        assert_eq!(dispatch(RETIRE, &mut [0,0,0,2], 0, 1), Some(0));
        assert_eq!(dispatch(RETIRE, &mut [0,0,0,2], 0, 0), Some(2));
    }
    #[test]
    fn stale_callbacks_cannot_occupy_a_new_epoch_or_the_legacy_cache() {
        let current = CURRENT | READY | SLOT | FIRST;
        for extra in [0, OTHER_EPOCH, OTHER_STEP, OTHER_EPOCH | OTHER_STEP] {
            let f = current | extra;
            assert_eq!(
                dispatch(DISTANCE, &mut [f, 8, 30, 30], 0, 0),
                Some(if extra == 0 { 15 } else { 3 })
            );
            assert_eq!(
                dispatch(DISTANCE, &mut [f, 8, 30, 31], 0, 0),
                Some(if extra == 0 { 9 } else { 1 })
            );
            assert_eq!(ready(f), extra == 0);
        }
        for count in 0..=9 {
            assert_eq!(
                dispatch(ARCHIVE, &mut [1, 0, count], 0, 0),
                Some(i32::from(count < 8))
            );
            for (active, existing) in [(0, 0), (0, 1), (1, 0), (2, 1)] {
                let allow = active != 2 && (active == 1 || existing == 1 || count < 8);
                let mut input = [1, 0, count, active, existing, 0, 1, -1];
                assert_eq!(
                    dispatch(LEGACY_INPUT, &mut input, 0, 0),
                    Some(if allow { 2 } else { 0 })
                );
                input[7] = 0;
                assert_eq!(dispatch(LEGACY_INPUT, &mut input, 0, 0), Some(0));
                input[1] = 1;
                input[6] = 0;
                assert_eq!(dispatch(LEGACY_INPUT, &mut input, 0, 0), Some(0));
            }
        }
        for (now, want) in [(15100, 0), (15101, 2), (850, 0)] {
            assert_eq!(
                dispatch(QUIET_COMMIT, &mut [65536,0,0,0,0,0,0,100,0,0,0,0], now, 900),
                Some(want)
            );
        }
        assert_eq!(dispatch(STOP, &mut [1, 0, 0, 0, 1, 0], 0, 0), Some(1));
        assert_eq!(dispatch(STOP, &mut [0, 1, 1, 0, 0, 1], 0, 0), Some(2));
        let mut next = [99_999_999, 1, 6];
        assert_eq!(dispatch(TRACE, &mut next, 0, 0), Some(1));
        assert_eq!(next[0], 1);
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

#[cfg(test)]
mod idle_tests {
    use super::*;
    #[test]
    fn commit_and_filter_schedule_share_the_assembly_window() {
        assert_eq!(dispatch(RESUME, &mut [0], 89, 90), Some(0));
        assert_eq!(dispatch(RESUME, &mut [1], 89, 90), Some(1));
        assert_eq!(dispatch(RESUME, &mut [0], 90, 90), Some(1));
        assert_eq!(dispatch(RESUME, &mut [], 0, 0), Some(2000));
        for step in [0, 1] {
            assert_eq!(dispatch(RESUME, &mut [1,1,1,1,0,1,1,1,step],0,0), Some(2 + step));
            assert_eq!(dispatch(RESUME, &mut [1,1,1,1,0,1,0,1,step],0,0), Some(0));
        }
        assert_eq!(dispatch(ACCEPT, &mut [1,0,1,0,1],0,0x73), Some(8));
        assert_eq!(dispatch(ACCEPT, &mut [2,1,0,1,0],0,0x72), Some(16 | 1));
        assert_eq!(dispatch(ACCEPT, &mut [-1,0,0,1,1],0,0x73), Some(8 | 4));
    }

    #[test]
    fn held_frame_cannot_outlive_either_stamp_or_erase_an_open_message() {
        let mut v = [0, 0, 1, 0, 0, 1, 0, 10, 0, 200, 0];
        assert_eq!(idle(&v, 600210, 10), Some(2));
        assert_eq!(idle(&v, 600211, 10), Some(3));
        v[4] = 1;
        assert_eq!(idle(&v, 600211, 10), Some(3));
        v[3] = 1;
        assert_eq!(idle(&v, 600211, 10), Some(2));
        v[4] = 0;
        v[6] = 2;
        assert_eq!(idle(&v, 30000, 10), Some(5));
        v[4] = 2;
        assert_eq!(idle(&v, 30000, 10), Some(4));
        v[1] = 1;
        assert_eq!(idle(&v, 30000, 10), Some(0));
        v[0] = 1;
        assert_eq!(idle(&v, 30000, 10), Some(1));
        assert_eq!(display::inspect(65536,15001,1,0), 0);
        assert_eq!(display::inspect(65536,15002,1,0), 1);
        assert_eq!(display::inspect(131072,15006,0,5), 2);
        assert_eq!(dispatch(ACCEPT, &mut [3, 0, 1, 0, 0], 0, 0x72), Some(2));
        assert_eq!(dispatch(ACCEPT, &mut [3, 0, 1, 1, 0], 0, 0x72), Some(2 | 4));
        assert_eq!(dispatch(ACCEPT, &mut [-1, 0, 1, 0, 0], 0, 0x72), Some(2 | 4));
    }
}
