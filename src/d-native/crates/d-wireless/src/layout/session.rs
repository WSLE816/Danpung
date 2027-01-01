// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO owns the monitor, files and callbacks. All counters and lifecycle
//! decisions live in this per-loader row. No heap, global state or JNI refs.
use super::{health, setup};
use crate::hub;

type State = [i32; 48];
const LIVE: usize = 0;
const KIND: usize = 1;
const NUMBER: usize = 2;
const START: usize = 3;
const CREATE: usize = 4;
const POWER: usize = 5;
const ROTATE: usize = 6;
const ERROR: usize = 7;
const CLEAN: usize = 8;
const BLOCK: usize = 9;
const STRIKES: usize = 10;
const OK: usize = 11;
const FIRST: usize = 12;
const PREV_TX: usize = 13;
const TX: usize = 14;
const ATTACH: usize = 15;
const THEME: usize = 16;
const WHY: usize = 17;
const CHANGED: usize = 18;
const READY: usize = 19;
const COUNT: usize = 20;
const RX: usize = 21;
const SENT: usize = 22;
const LAST: usize = 23;
const HI: usize = 24;
const LO: usize = 25;
const DURATION: usize = 26;
const RESULT: usize = 27;
const LENGTH: usize = 28;
const SYNC: usize = 29;
const OWNER: usize = 30;
const SWITCH: usize = 31;
const MAX: i64 = 99_999_999;

fn reset(s: &mut State, now: i64, blocked: bool, attach: bool) {
    // A service re-attach must not discard the process total or last
    // connection error. Reset them only at process initialization.
    let (ok, err, kind) = (s[OK], s[ERROR], s[KIND]);
    *s = [0; 48];
    if attach {
        s[OK] = ok;
        s[ERROR] = err;
        s[KIND] = kind;
    }
    s[ATTACH] = now.clamp(-1, MAX) as i32;
    s[BLOCK] = i32::from(blocked);
    s[STRIKES] = if blocked { 2 } else { 0 };
    s[POWER] = -1;
    s[CREATE] = -1;
    s[START] = -1;
    s[PREV_TX] = -1;
    s[TX] = -1;
    s[THEME] = -1;
    s[CHANGED] = -1;
    s[READY] = -1;
    s[RX] = -2;
    s[SENT] = -2;
    s[LAST] = -2;
    s[HI] = -1;
    s[LO] = -1;
    s[47] = 1;
}

fn begin(s: &mut State, now: i64) -> i32 {
    // Property fields only admit eight digits. Never time a session with
    // that projection, even after 27h on an uninterrupted Android boot.
    s[HI] = (now >> 32) as i32;
    s[LO] = now as i32;
    now.clamp(0, MAX) as i32
}

fn seconds(start: i64, end: i64) -> i32 {
    if start < 0 || end < start {
        return -1;
    }
    // Clamp before division to stay within the ARMv7 runtime's 32-bit
    // divide. The timer comparison above still uses the full width.
    end.saturating_sub(start).min(99_999_000) as i32 / 1000
}

fn guard(
    s: &mut State,
    duration: i32,
    sync: i32,
    themed: i32,
    ow: i32,
    sw: i32,
    live: i32,
) -> Option<i32> {
    let d = health(
        duration,
        sync,
        themed,
        &[s[KIND], ow, sw, live, s[BLOCK], s[STRIKES]],
    )? as i32;
    s[STRIKES] = d >> 8;
    if d & 255 == 5 {
        s[BLOCK] = 1;
    }
    Some(d & 255)
}

fn finish(s: &mut State, depth: i64, now: i64) -> Option<()> {
    let sy = s[SYNC].clamp(-1, 1);
    let ow = s[OWNER].clamp(-1, 1);
    let sw = s[SWITCH].clamp(-1, 1);
    let live = s[LIVE];
    let flags = live | (i32::from(depth == 1) << 1) | (i32::from(ow == 1) << 2) | (s[ERROR] << 3);
    let data = s.get(32..)?.get(..s[LENGTH] as usize)?;
    let result = setup(flags, s[KIND], sy, data).unwrap_or(-1);
    let themed = if result < 0 { -1 } else { (result & 1) as i32 };
    s[CLEAN] = i32::from(result >= 0 && result & 2 != 0);
    let start = (i64::from(s[HI]) << 32) | i64::from(s[LO] as u32);
    let dur = seconds(start, now);
    s[DURATION] = dur;
    s[SYNC] = sy;
    s[OWNER] = ow;
    s[SWITCH] = sw;
    s[RESULT] = if s[KIND] == 1
        && themed == 1
        && start >= 0
        && hub::interrupted(s[POWER], hub::power_cycle())
    {
        -1
    } else {
        guard(s, dur, sy, themed, ow, sw, live)?
    };
    if themed == 1 {
        s[OK] = s[OK].saturating_add(1).min(9999);
    }
    Some(())
}

pub(crate) fn step(action: i32, a: i32, b: i32, data: &mut [i32], x: i64, y: i64) -> Option<i64> {
    let s: &mut State = data.try_into().ok()?;
    if s[47] != 1 {
        reset(s, -1, false, false);
    }
    match action {
        0 | 1 => reset(s, x, a == 1, action == 1),
        2 => {
            // plan one rotation across preparation and creation
            if s[LIVE] != 0 || s[CREATE] >= 0 || s[ROTATE] != 0 {
                return Some(0);
            }
            s[ROTATE] = 1;
            return Some(1);
        }
        3 => s[ROTATE] = 0,
        4 => {
            s[CLEAN] = 0;
            if s[LIVE] == 0 && s[CREATE] < 0 {
                s[CREATE] = begin(s, x);
                s[POWER] = hub::power_cycle();
            }
        }
        5 => {
            if s[LIVE] == 0 {
                s[CREATE] = -1;
                s[ROTATE] = 0;
                s[HI] = -1;
                s[LO] = -1;
            }
        }
        6 | 7 => {
            // started, or a finalize with or without a preceding start
            s[CLEAN] = 0;
            if action == 6 || s[LIVE] == 0 {
                s[NUMBER] = s[NUMBER].saturating_add(1).min(9999);
                s[PREV_TX] = s[TX];
                s[TX] = -1;
                s[KIND] = a.clamp(-1, 9);
                s[START] = -1;
            }
            if action == 6 {
                if s[CREATE] < 0 || s[LIVE] != 0 {
                    s[POWER] = hub::power_cycle();
                }
                s[START] = begin(s, x);
                s[ROTATE] = 0;
                s[LIVE] = 1;
                s[ERROR] = 0;
            }
        }
        8 => {
            s[LIVE] = 0;
            s[CREATE] = -1;
            s[ROTATE] = 0;
            s[HI] = -1;
            s[LO] = -1;
        }
        9 => {
            s[CLEAN] = 0;
            s[ERROR] = 1;
        }
        10 => {
            let err = s[ERROR];
            s[ERROR] = 0;
            return Some(i64::from(err));
        }
        11 => {
            s[BLOCK] = i32::from(a != 0);
            s[STRIKES] = if a != 0 { 2 } else { 0 };
        }
        12 => {
            return Some(i64::from(
                s[CLEAN] == 1 && s[LIVE] == 0 && s[ERROR] == 0 && s[BLOCK] == 0,
            ))
        }
        13 => {
            return Some(i64::from(
                s[LIVE] == 1 && s[KIND] == 1 && s[ERROR] == 0 && s[BLOCK] == 0,
            ))
        }
        14 => {
            s[THEME] = a.clamp(0, 5);
            s[WHY] = b.clamp(0, 99);
            s[CHANGED] = x.clamp(0, MAX) as i32;
            if matches!(s[THEME], 3 | 4) && s[READY] < 0 {
                s[READY] = s[CHANGED];
            }
            s[COUNT] = s[COUNT].saturating_add(1).min(9999);
        }
        15 => {
            // bootstrap timeout before SETUP, same strike counter
            s[ROTATE] = 0;
            if s[BLOCK] != 0 {
                return Some(0);
            }
            s[NUMBER] = s[NUMBER].saturating_add(1).min(9999);
            s[KIND] = 1;
            s[DURATION] = seconds(x, y).max(0);
            s[RESULT] = guard(s, 0, 0, 1, 0, 0, 0)?;
        }
        16 => finish(s, x, y)?,
        17 => {
            // only the first reported session owns the initial properties
            if a == 0 {
                return Some(0);
            }
            if s[FIRST] == 0 {
                s[FIRST] = s[NUMBER];
            }
            return Some(i64::from(s[NUMBER] == s[FIRST]));
        }
        18 => {
            // count snapshot. A poll never consumes an unpublished change.
            let (rx, tx, last) = if a == 0 {
                (-1, -1, -1)
            } else {
                (
                    s[33].clamp(0, 9999),
                    s[34].clamp(0, 9999),
                    s[35].clamp(0, 9),
                )
            };
            if b == 0 {
                return Some(i64::from((s[RX], s[SENT], s[LAST]) != (rx, tx, last)));
            }
            s[RX] = rx;
            s[SENT] = tx;
            s[LAST] = last;
            return Some(i64::from(tx > 0 && last == 1));
        }
        _ => return None,
    }
    Some(1)
}

// The native writer owns v2 generations. A v1 /info left from an
// upgrade cannot by itself authorize renaming a live SETUP. Unknown
// or malformed files are left alone. .vs belongs to the socket bridge.
// Layout, channel counters and the first-row latch belong to one session.
// Capture session health even when neither properties nor logging is requested.
// Scratch after the 48-word state holds the observation, then the packed line.
pub(crate) fn observe(
    event: i32, sinks: i32, seq: i32, words: &mut [i32], at: i64, now: i64,
) -> Option<i64> {
    if words.len() != 241 { return None; }
    let (state, out) = words.split_first_chunk_mut::<48>()?;
    let (&mut [seen, alt, sync, ah, al, sh, sl, key, resets, ready, messages,
              retries, missed, owner, changed, n], setup) = out.split_first_chunk_mut::<16>()?;
    if !(0..=63).contains(&seen) || !(0..=3).contains(&sinks)
        || !matches!(n, 0 | 5 | 14) || !(1..=4).contains(&event) {
        return None;
    }
    let sy = if seen & 32 == 0 { -1 } else { ready.clamp(0,1) };
    let (wire_event, start, depth, duration, ge, ow, sw) = match event {
        4 => {
            if step(15, 0, 0, state, at, now)? == 0 {
                return Some(0);
            }
            (3, at.clamp(-1,MAX) as i32, 0, state[DURATION], state[RESULT], 0, 0)
        }
        3 => {
            state[LENGTH] = n;
            let data = setup.get(..n as usize)?;
            for (slot, value) in state.get_mut(32..)?.iter_mut().zip(data) {
                *slot = *value;
            }
            state[SYNC] = sy;
            state[OWNER] = owner;
            state[SWITCH] = changed;
            step(16, 0, 0, state, at, now)?;
            (3, state[START], at, state[DURATION], state[RESULT], state[OWNER], state[SWITCH])
        }
        _ => (event, state[START], at, -1, -1, -1, -1),
    };
    let tripped = i64::from(ge == 5);
    if sinks == 0 {
        if wire_event == 3 { step(10, 0, 0, state, 0, 0)?; }
        return Some(tripped);
    }
    let first = step(17, sinks & 1, 0, state, 0, 0)?;
    let bit = |k| (seen >> k) & 1;
    out.get_mut(..29)?.copy_from_slice(&[
        state[KIND],start,state[THEME],state[WHY],bit(0),bit(1),bit(2),bit(3),duration,
        alt,sync,ah,al,sh,sl,key,resets,sy,messages,retries,missed,state[STRIKES],ge,ow,sw,
        (depth >> 32) as i32,depth as i32,bit(4),bit(5),
    ]);
    let next = crate::owner_log::scalar(663, MAX as i32, 0, i64::from(seq));
    let size = super::report(76,next,wire_event,state[NUMBER],out)?;
    *out.first_mut()? = next;
    Some((size << 2) | (first << 1) | tripped)
}

pub(crate) fn archive(native_writer: i32, present: i32, setup: &[i32]) -> i64 {
    i64::from(native_writer == 0 && matches!((present, setup),
        (0, []) | (1, [1, _, _, _, _]) | (1, [2, _, _, _, _, _, _, _, _, _, 1, _, 0, _])))
}

pub(crate) fn diagnostics(op: i32,a: i32,b: i32,c: i32) -> i32 {
    match op {
        // Properties, lines and end-of-session health have different consumers.
        // Bit 0 samples files, bit 1 publishes, bit 2 closes the session.
        883 if (1..=3).contains(&a) && (0..=1).contains(&b) && (0..=1).contains(&c) => {
            let publish = b | c;
            let end = i32::from(a == 3);
            (publish | end) | (publish << 1) | (end << 2)
        }
        884 => i32::from(a==1 || (b==1 && c==1)),
        // Retry commands are consumed even when malformed. Only retry()
        // grants permission to clear the guard while the session is idle.
        885 => i32::from(a==113 && (1..=12).contains(&b)),
        886 => i32::from((1..=3).contains(&a)),
        _ => 0,
    }
}

pub(crate) fn matches(min: i32, max: i32, row: &[i32]) -> i64 {
    i64::from(
        min > 0 && matches!(row,[2,_,_,_,_,_,_,_,_,_,1,_,tx,_] if *tx>=min && (max<=0 || *tx<=max)),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn one_rotation_and_one_session_per_callback_pair() {
        let mut s = [0; 48];
        let call = |s: &mut State, action, now| step(action, 1, 0, s, now, 0).unwrap();
        call(&mut s, 0, -1);
        assert_eq!(call(&mut s, 2, 10), 1);
        assert_eq!(call(&mut s, 2, 20), 0);
        call(&mut s, 4, 21);
        call(&mut s, 6, 22);
        call(&mut s, 7, 23);
        assert_eq!(s[NUMBER], 1);
        call(&mut s, 8, 24);
        call(&mut s, 7, 25);
        assert_eq!(s[NUMBER], 2);
        call(&mut s, 16, 1);
        assert_eq!(s[DURATION], -1);
        s[OK] = 120;
        call(&mut s, 1, 26);
        assert_eq!((s[OK], s[STRIKES], s[PREV_TX], s[TX]), (120, 2, -1, -1));
        assert_eq!(call(&mut s, 13, 26), 0);
        assert_eq!(step(0, 0, 0, &mut [0; 47], 0, 0), None);
    }

    #[test]
    fn session_observations_reject_unknown_shapes_and_only_number_published_rows() {
        let mut io = [0; 241];
        for n in [0, 47, 48, 64, 193, 240] {
            assert_eq!(observe(1,1,0,&mut io[..n],0,0),None);
        }
        assert_eq!(step(1,0,0,&mut io[..48],42,0),Some(1));
        assert_eq!(step(6,1,0,&mut io[..48],72,0),Some(1));
        assert_eq!(observe(1,0,10,&mut io,0,80),Some(0));
        for (pos, value) in [(48,64), (63, 13), (63, -1)] {
            io[pos]=value;
            assert_eq!(observe(1,1,0,&mut io,0,0),None);
            io[pos]=0;
        }
        for (seq, props, next) in [(0,0,1), (3,1,4), (99_999_999,1,1)] {
            io[48..].fill(0);
            let status = observe(2,2|props,seq,&mut io,0,81).unwrap();
            assert_eq!(io[48], next);
            assert_eq!(status & 3, i64::from(props) << 1);
            assert!(status >> 2 > 0);
        }
    }

    #[test]
    fn native_writer_and_diagnostic_consumers() {
        for writer in [0,1] {
            let mut v2=[0;14];
            v2[0]=2;
            v2[10]=1;
            v2[11]=3;
            assert_eq!(archive(writer,0,&[]),i64::from(writer==0));
            assert_eq!(archive(writer,1,&[]),0);
            assert_eq!(archive(writer,1,&[1,1,1,1,1]),i64::from(writer==0));
            assert_eq!(archive(writer,1,&v2),i64::from(writer==0));
            v2[12]=2;
            assert_eq!(archive(writer,1,&v2),0);
        }
        for a in 0..=4 {
            for b in 0..=1 {
                for c in 0..=1 {
                    let plan=diagnostics(883,a,b,c);
                    if !(1..=3).contains(&a) { assert_eq!(plan,0); continue; }
                    assert_eq!(plan&1!=0,b+c>0 || a==3);
                    assert_eq!(plan&2!=0,b+c>0);
                    assert_eq!(plan&4!=0,a==3);
                    assert_eq!(diagnostics(884,a,b,c)==1,a==1 || b+c==2);
                }
            }
        }
        for n in -1..15 {
            assert_eq!(diagnostics(885,113,n,0)==1,(1..=12).contains(&n));
            assert_eq!(diagnostics(886,n,0,0)==1,(1..=3).contains(&n));
        }
    }

    #[test]
    fn stamp_rollover_does_not_mask_a_real_short_connection() {
        for start in [0, 99_999_999, i64::from(u32::MAX) - 3, 1_i64 << 40] {
            let mut s = [0; 48];
            step(6, 1, 0, &mut s, start, 0).unwrap();
            s[LENGTH] = 5;
            s[32..37].copy_from_slice(&[1, 1, 8, 1, 1]);
            for (ms, ev) in [
                (60_000, 6),
                (59_999, 2),
                (11_000, 2),
                (10_999, 0),
                (3000, 5),
            ] {
                finish(&mut s, 1, start + ms).unwrap();
                assert_eq!(s[RESULT], ev);
                assert_eq!(s[DURATION], (ms / 1000) as i32);
            }
        }
        assert_eq!(seconds(50, 49), -1);
        assert_eq!(seconds(0, i64::MAX), 99999);
    }

    #[test]
    fn setup_range_and_first_ownership_are_bounded() {
        let mut setup = [0; 14];
        setup[0] = 2;
        setup[10] = 1;
        setup[12] = 22;
        for (lo, hi, ok) in [
            (22, 22, 1),
            (22, 0, 1),
            (0, 30, 0),
            (21, 20, 0),
            (23, 0, 0),
            (1, 21, 0),
        ] {
            assert_eq!(matches(lo, hi, &setup), ok);
        }
        let mut s = [0; 48];
        for (event, flag, expected) in [
            (6, 1, 1),
            (17, 0, 0),
            (17, 1, 1),
            (17, 1, 1),
            (6, 1, 1),
            (17, 1, 0),
        ] {
            assert_eq!(step(event, flag, 0, &mut s, 100, 0), Some(expected));
        }
        s[33] = 12000;
        s[34] = 11000;
        s[35] = 1;
        for (record, write, action) in [(1, 0, 1), (1, 0, 1), (1, 1, 1), (1, 0, 0), (0, 1, 0)] {
            assert_eq!(step(18, record, write, &mut s, 0, 0), Some(action));
        }
    }
}
