// SPDX-License-Identifier: GPL-3.0-or-later
//! AA main/lane state. An Android receiver owns the array. All changes to
//! its flags, 200 ms distance wait, and quiet-motion history occur here.
//! The low bits use exactly the same layout as guidance::paired and open.

use super::{age, awaiting, BLOCKED, FIRST, READY, SLOT, WAITING};
use d_kitkat_rt::words::Record;

const OWNED: i32 = 4096;
const PENDING: i32 = 8192;
const PASSED: i32 = 16384;
const HOLDING: i32 = 32768;
const RICH: i32 = 65536;
const LEGACY: i32 = 131072;
const RETIRED: i32 = 262144;

// The last ten slots belong to the current call only. The route may change
// during Binder callbacks. Never cache scratch, a receiver, or a Java pointer.
pub(super) fn inspect(bits: i32, now: i64, basis: i64, legacy: i64) -> i32 {
    let stale = |at| !(0..=super::super::envelope::FRESH).contains(&age(now, at));
    if bits & RICH != 0 && stale(basis) {
        1
    } else if bits & LEGACY != 0 && stale(legacy) {
        2
    } else {
        0
    }
}

#[inline(never)]
pub(super) fn pulse(words: &mut [i32], now: i64, at: i64) -> Option<i32> {
    let (control, clocks) = words.split_first_chunk_mut::<7>()?;
    let [state, _, _, moving, last, speed, _] = control;
    let (args, stamps) = clocks.split_first_chunk_mut::<4>()?;
    let [gap, same, meters, emitted] = *args;
    let mut it = stamps.iter();
    let distance = i64::get(&mut it)?;
    let ready = i64::get(&mut it)?;
    let legacy = i64::get(&mut it)?;
    let basis = if gap == 0 || distance < 0 {
        at
    } else if same != 0 && meters == emitted {
        distance.max(ready)
    } else {
        distance
    };
    basis.put(&mut args.iter_mut())?;
    let mut action = inspect(*state, now, basis, legacy);
    if *state & RICH != 0 && *speed != i32::MIN {
        super::motion(moving, last, *speed, now, basis);
        if *state & (FIRST | READY) == READY {
            action |= 4;
        }
    }
    Some(action)
}

/// A full POSITION can beat the regular heartbeat by up to one cycle.
/// A current vehicle stop permits extending an existing hold (bit 0).
/// Only a quiet, still-displayed message can create one (bit 1), subject
/// to the tunnel/route filter and the live assembly checks in the bridge.
pub(super) fn commit(f: &[i32], now: i64, at: i64) -> Option<i32> {
    let (&[state, _, _, _, _, _, _, lo, hi, s0, s1, attached], _) = f.split_first_chunk::<12>()?;
    let last = i64::get(&mut [lo, hi].iter())?;
    let extra = i64::get(&mut [s0, s1].iter())?;
    match super::held_age(age(now, at), extra) {
        1 => (),
        2 if attached == 1 => (),
        _ => return Some(0),
    }
    let quiet = state & RICH != 0 && age(now, last.min(at)) > super::super::envelope::FRESH;
    Some(i32::from(extra > 0) | (i32::from(quiet) << 1))
}

// Resolve only after Java has sampled the current Android receiver, speed,
// and stationary extension. Guarded messages must never lose an open chunk.
pub(super) fn silence(words: &[i32], now: i64, at: i64) -> Option<i32> {
    let &[state, _, _, moving, _, _, _, lo, hi, s0, s1, guard, keep, attached, tunnel, beat, _] =
        words
    else {
        return None;
    };
    super::idle(
        &[
            state & HOLDING,
            guard,
            keep,
            attached,
            tunnel,
            beat,
            moving,
            lo,
            hi,
            s0,
            s1,
        ],
        now,
        at,
    )
}

pub(super) fn retain(words: &[i32], allowed: i64, superseded: i64) -> Option<i32> {
    Some(i32::from(
        *words.first()? & (OWNED | BLOCKED) == OWNED && allowed == 1 && superseded == 0,
    ))
}

// The low byte names the callback. Its argument is the high word.
// A result of one asks the bridge to perform the documented side effect.
#[inline(never)]
pub(super) fn step(words: &mut [i32], now: i64, command: i64) -> Option<i32> {
    let [state, lo, hi, moving, kmh, _, revision] = words.first_chunk_mut::<7>()?;
    let flag = (command >> 8) as i32;
    let before = *state;
    let mut bits = before;
    let at = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    let mut effect = false;
    match command as u8 {
        1 => bits &= !(PENDING | READY | SLOT | WAITING | HOLDING), // end or reroute
        2 => {
            // prepare step: number changed, current step has a main
            bits &= !(READY | SLOT | PENDING);
            if flag & 1 != 0 {
                bits |= FIRST;
            }
            if flag & 2 != 0 {
                bits |= PENDING | BLOCKED;
            } else {
                effect = true;
            }
        }
        3 => {
            // callback window closed before a matching main arrived
            effect = bits & PENDING != 0 && (flag != 0 || bits & READY == 0);
            bits &= !PENDING;
        }
        4 => bits &= !(PASSED | BLOCKED | PENDING | SLOT | WAITING), // legacy turn
        5 => {
            bits = (bits & !(PASSED | BLOCKED | PENDING)) | READY | SLOT | WAITING;
            if !awaiting(now, at) {
                let start = now.max(1);
                *lo = start as i32;
                *hi = (start >> 32) as i32;
            }
        }
        6 => {
            // receipt from the distance encoder
            if flag & 1 != 0 {
                bits &= !WAITING;
            }
            if flag & 2 != 0 {
                bits &= !PASSED;
            }
        }
        7 => {
            // release only after the callback window expires
            effect = bits & WAITING != 0 && awaiting(now, at);
            if !effect {
                bits &= !WAITING;
            }
        }
        8 => {
            // actual successful main write
            if bits & BLOCKED == 0 {
                bits = (bits & !FIRST) | OWNED;
                effect = true;
            }
        }
        9 => bits = (bits & !(READY | SLOT | WAITING)) | BLOCKED,
        10 => bits &= !OWNED,
        11 => bits |= PASSED,
        12 => bits = (bits & !(LEGACY | RETIRED)) | RICH, // before lane IPC
        13 => {
            // after lane IPC
            bits = (bits & !HOLDING) | RICH;
            if flag & 1 != 0 || flag & 6 == 6 {
                *moving = 0;
                *kmh = -1;
            }
            effect = before & HOLDING != 0;
        }
        14 => {
            effect = bits & HOLDING == 0;
            bits |= HOLDING;
        }
        15 => bits = (bits & !(RICH | HOLDING)) | LEGACY,
        16 => bits |= RETIRED,
        17 => {
            bits &= !LEGACY;
            effect = bits & (OWNED | BLOCKED | PENDING | SLOT) == 0;
        }
        18 => {
            bits &= !(RICH | PENDING | READY | SLOT | WAITING | HOLDING);
            effect = bits & (BLOCKED | LEGACY | OWNED) == 0;
        }
        19 => bits &= !RETIRED,
        20 => bits &= !HOLDING,
        21 => effect = bits & (OWNED | BLOCKED) == OWNED,
        22 => effect = bits & (OWNED | PENDING | FIRST) == (OWNED | PENDING),
        23 => {
            // Cleanup work can outlive this sample, even within the same
            // millisecond. A nested callback can reuse both manager and cluster.
            let block = bits & (SLOT | BLOCKED | HOLDING) != 0 || flag != 0;
            return Some(
                16 | i32::from(bits & LEGACY != 0)
                    | (i32::from(bits & HOLDING != 0) << 1)
                    | (i32::from(bits & RICH != 0) << 2)
                    | (i32::from(block) << 3),
            );
        }
        24 => return Some(i32::from(i64::from(*revision) == now)),
        26 => {
            return Some(i32::from(
                bits & (READY | SLOT) == (READY | SLOT) && flag == 0,
            ))
        }

        _ => return None,
    }
    if bits & WAITING == 0 {
        *lo = 0;
        *hi = 0;
    }
    // A main write, semantic render (including equal bytes), legacy refresh
    // or new turn invalidates any earlier cleanup. Only accepted writes count.
    if matches!(command as u8, 1 | 2 | 4..=6 | 12 | 13 | 15) || command as u8 == 8 && effect {
        *revision = revision.checked_add(1).unwrap_or(1);
    }
    *state = bits;
    Some(i32::from(effect))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn apply(w: &mut [i32], op: i64, facts: i64, now: i64) -> i32 {
        step(w, now, op | (facts << 8)).unwrap()
    }
    #[test]
    fn holding_a_position_at_commit_requires_both_clocks_and_a_live_receipt() {
        let mut w = [0; 17];
        for flag in [0, RICH, LEGACY] {
            w[0] = flag;
            for stopped in [0, 1, 200000] {
                w[9] = stopped;
                for tunnel in 0..=1 {
                    w[11] = tunnel;
                    for time in [
                        0, 1, 14999, 15000, 15001, 599999, 600000, 600001, 800000, 800001,
                    ] {
                        for last in [0, 100, 2500] {
                            w[7] = last;
                            let now = i64::from(time);
                            let valid =
                                now >= 100 && (now <= 600100 + i64::from(stopped) || tunnel == 1);
                            let quiet = flag == RICH && now - i64::from(last.min(100)) > 15_000;
                            let flags = i32::from(stopped > 0) | (i32::from(quiet) << 1);
                            assert_eq!(commit(&w, now, 100), Some(if valid { flags } else { 0 }));
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn stale_verdict_uses_the_original_display_and_both_clocks() {
        for n in 0..17 {
            let mut w = [0; 17];
            assert_eq!(pulse(&mut w[..n], 1, 0), None);
            assert_eq!(silence(&w[..n], 1, 0), None);
        }
        for flags in 0..2048 {
            let b = |shift: u32| (flags >> shift) & 1;
            let mut w = [0; 17];
            w[0] = RICH | b(0) * HOLDING | b(1) * OWNED | b(2) * BLOCKED;
            w[3] = 2 * b(3);
            w[7] = 100;
            w[9] = b(4) * 200;
            w[11] = b(5);
            w[12] = b(6);
            w[13] = b(7);
            w[14] = b(8) + 2 * b(9);
            w[15] = b(10);
            let args = [b(0), b(5), b(6), b(7), w[14], b(10), w[3], 100, 0, w[9], 0];
            assert_eq!(
                retain(&w, i64::from(b(6)), i64::from(b(7))),
                Some(b(1) & (1 - b(2)) & b(6) & (1 - b(7)))
            );
            for time in [80, 30000, 600100, 600301] {
                assert_eq!(silence(&w, time, 100), super::super::idle(&args, time, 100));
            }
        }
    }

    #[test]
    fn teardown_never_consumes_a_nested_render_receipt() {
        let mut w = [0; 7];
        apply(&mut w, 12, 0, 5);
        apply(&mut w, 5, 0, 5);
        apply(&mut w, 8, 0, 5);
        assert_eq!(apply(&mut w, 23, 0, 0), 16 | 4 | 8);
        assert_eq!(apply(&mut w, 26, 0, 0), 1);
        assert_eq!(apply(&mut w, 26, 1, 0), 0);
        let first = i64::from(w[6]);
        apply(&mut w, 9, 0, 0);
        apply(&mut w, 10, 0, 0);
        assert_eq!(apply(&mut w, 24, 0, first), 1);
        for event in [1, 2, 4, 5, 6, 8, 12, 13, 15] {
            let mut new = w;
            new[0] &= !BLOCKED;
            apply(&mut new, event, 0, 5);
            assert_eq!(apply(&mut new, 24, 0, first), 0);
            new[6] = i32::MAX;
            apply(&mut new, 12, 0, 5);
            assert_eq!(new[6], 1);
        }
    }
    #[test]
    fn turn_wait_is_bounded_even_over_a_low_word_wrap() {
        for base in [1, 4_294_967_200, i64::MAX - 201] {
            for delta in [0, 1, 199, 200, 201] {
                let mut w = [0; 7];
                apply(&mut w, 2, 3, base);
                assert_eq!(w[0], FIRST | PENDING | BLOCKED);
                assert_eq!(apply(&mut w, 8, 0, base), 0);
                apply(&mut w, 5, 0, base);
                apply(&mut w, 5, 0, base + delta.min(199));
                assert_eq!(apply(&mut w, 7, 0, base + delta), i32::from(delta <= 200));
                apply(&mut w, 6, 3, base + delta);
                assert_eq!(apply(&mut w, 7, 0, base + delta), 0);
                assert_eq!(apply(&mut w, 8, 0, base + delta), 1);
                assert_eq!(w[0], READY | SLOT | OWNED);
                apply(&mut w, 2, 2, base + delta);
                assert_eq!(apply(&mut w, 22, 0, 0), 1);
                apply(&mut w, 3, 0, 0);
                assert_eq!(apply(&mut w, 22, 0, 0), 0);
                apply(&mut w, 1, 0, 0);
                assert_eq!(w[0], OWNED | BLOCKED);
            }
        }
    }
    #[test]
    fn rich_and_legacy_frames_retire_independently() {
        let mut w = [0; 7];
        apply(&mut w, 15, 0, 0);
        apply(&mut w, 16, 0, 0);
        assert_eq!(w[0], LEGACY | RETIRED);
        apply(&mut w, 12, 0, 0);
        assert_eq!(w[0], RICH);
        assert_eq!(apply(&mut w, 14, 0, 0), 1);
        assert_eq!(apply(&mut w, 14, 0, 0), 0);
        w[3] = 3;
        assert_eq!(apply(&mut w, 13, 6, 0), 1);
        assert_eq!((w[3], w[4]), (0, -1));
        apply(&mut w, 8, 0, 0);
        assert_eq!(apply(&mut w, 18, 0, 0), 0);
        assert_eq!(w[0], OWNED);
        apply(&mut w, 10, 0, 0);
        assert_eq!(apply(&mut w, 18, 0, 0), 1);
        assert_eq!(step(&mut w, 0, 0), None);
        assert_eq!(step(&mut [0; 5], 0, 1), None);
    }
}
