// SPDX-License-Identifier: GPL-3.0-or-later
//! Shared outer framing for the Vehicle and UI Sync streams. Java owns the
//! socket, generation lock and received bytes. Header operations read only
//! headers. Catalog and numeric report operations have their own bounded buffers.
//! Adapted from the LIVI-compatible Danpung VsChannel and ThemeChannels.
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{IntArray, JniEnv, JniLocalFrameGuard};

const MAX: i32 = 4 * 1024 * 1024;
const FRAME: i32 = 0x4000;
const HEADER: i32 = 32;
const SYNC: i32 = 0x73796e63;
const REPLY: i32 = 0x72706c79;

fn inspect(header: &[u8], available: i32) -> Option<(i32, [i32; 5])> {
    let f: &[u8; 32] = header.try_into().ok()?;
    let n = i32::from_be_bytes(f[..4].try_into().ok()?);
    if !(HEADER..=MAX).contains(&n) {
        return None;
    }
    if n > available {
        return Some((0, [0; 5]));
    }
    let kind = i32::from_be_bytes(f[4..8].try_into().ok()?);
    let typ = i32::from_be_bytes(f[16..20].try_into().ok()?);
    let hi = i32::from_be_bytes(f[20..24].try_into().ok()?);
    let lo = i32::from_be_bytes(f[24..28].try_into().ok()?);
    let flags = i32::from(kind == SYNC) | (i32::from(kind != REPLY) << 1)
        | (i32::from(kind != REPLY && n > HEADER) << 2);
    Some((n, [kind, typ, hi, lo, flags]))
}

fn header(n: i32, kind: i32, typ: i32, token: i64) -> Option<[u8; 32]> {
    if !(HEADER..=MAX).contains(&n) {
        return None;
    }
    let mut f = [0; 32];
    f[..4].copy_from_slice(&n.to_be_bytes());
    f[4..8].copy_from_slice(&kind.to_be_bytes());
    f[16..20].copy_from_slice(&typ.to_be_bytes());
    f[20..28].copy_from_slice(&token.to_be_bytes());
    Some(f)
}

fn ranges(size: i32, pairs: &mut [i32], mut length: impl FnMut(i32) -> Option<u32>) -> Option<i32> {
    if !(8..=FRAME).contains(&size) || pairs.len() > 510 || pairs.len() & 1 != 0 {
        return None;
    }
    let mut at = 8i32;
    for [start, end] in pairs.as_chunks_mut::<2>().0 {
        *start = at.checked_add(4)?;
        if *start > size {
            return None;
        }
        let n = i32::try_from(length(at)?).ok()?;
        *end = start.checked_add(n)?;
        if *end > size {
            return None;
        }
        at = *end;
    }
    (size == at).then_some(at)
}

// No preference, readiness or reset event is published until the entire
// answer list passes validation. The UI and map codes are signed bytes.
fn sync_step(header: [u8;8], emitted: i64, fields: &mut [i32]) -> Option<()> {
    let [pref,ready,resets,command,ui,map,n,_] = header;
    if !matches!(emitted,0|1) || ready>1 || command>1 || resets>99
        || fields.len() != usize::from(n).checked_mul(2)?.checked_add(7)? {
        return None;
    }
    let pref=i32::from(pref as i8);
    let flags=i32::from(pref != -2) | (i32::from(ready)<<1)
        | (i32::from(command)<<2) | (i32::from(emitted==0 && ready==1)<<3);
    fields.first_chunk_mut::<7>()?.copy_from_slice(&[
        flags,pref,i32::from(resets),i32::from(ui as i8),i32::from(map as i8),
        i32::from(n),pref.max(-1),
    ]);
    Some(())
}

pub(crate) unsafe extern "system" fn native_vehicle_frame(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    data: *mut c_void,
    pos: i32,
    n: i32,
    io: *mut c_void,
    token: i64,
) -> i32 {
    let run = || {
        // SAFETY: the registered signature pins both argument types for this
        // call. No VM references are shared with workers or kept past return.
        let (_frame, bytes) = unsafe { JniLocalFrameGuard::with_bytes(&env, data) }.ok()?;
        // SAFETY: the caller's int[] is live on this thread.
        let fields = unsafe { IntArray::open(&env, io) }.ok()?;
        if pos < 0 || n < 0 || pos.checked_add(n)? > bytes.length() {
            return None;
        }
        match op {
            9 if fields.length() == 52 && pos == 0 && token == 0 && n == bytes.length() => {
                let mut out = [0; super::diagnostic::BYTES];
                let mut values = [MaybeUninit::uninit(); 52];
                let row = fields.read_all(&mut values).ok()?;
                let used = super::diagnostic::notification(row, &mut out)?;
                if used > n as usize { return None; }
                fields.write(0, row.get(..14)?).ok()?;
                bytes.write(0, out.get(..used)?).ok()?;
                Some(used as i32)
            }
            5..=8 | 10..=11 if pos == 0 && token == 0 && n == bytes.length() => {
                let mut out = [0; super::diagnostic::BYTES];
                let mut values = [MaybeUninit::uninit(); 37];
                let row = fields.read_all(&mut values).ok()?;
                let used = super::diagnostic::render(op, row, &mut out)?;
                if used > n as usize {
                    return None;
                }
                bytes.write(0, out.get(..used)?).ok()?;
                Some(used as i32)
            }
            12 if pos == 0 && n == bytes.length() => super::catalog::compose::publish(&bytes,&fields,token),
            4 if pos == 0 && fields.length() == 0 && bytes.length() == n => {
                super::catalog::transfer(token, &bytes)
            }
            1 if fields.length() == 5 && n >= HEADER => {
                let mut buf = [MaybeUninit::uninit(); 32];
                let (size, row) = inspect(bytes.read(pos, &mut buf).ok()?, n)?;
                if size > 0 {
                    fields.write(0, &row).ok()?;
                }
                Some(size)
            }
            2 if fields.length() == 2 && pos == 0 && bytes.length() == n => {
                let mut buf = [MaybeUninit::uninit(); 2];
                let &[kind, typ] = &*fields.read_all(&mut buf).ok()? else {
                    return None;
                };
                bytes.write(0, &header(n, kind, typ, token)?).ok()?;
                Some(HEADER)
            }
            3 if pos == 0 && n >= 8 => {
                let mut buf = [0; 517];
                let row = buf.get_mut(..fields.length() as usize)?;
                let mut head = [MaybeUninit::uninit(); 8];
                sync_step(*bytes.read(0,&mut head).ok()?.first_chunk()?, token, row)?;
                let spans = row.get_mut(7..)?;
                let used = ranges(n, spans, |k| {
                    let mut size = [MaybeUninit::uninit(); 4];
                    Some(u32::from_le_bytes(
                        *bytes.read(k, &mut size).ok()?.first_chunk()?,
                    ))
                })?;
                fields.write(0, row).ok()?;
                Some(used)
            }
            _ => None,
        }
    };
    run().unwrap_or(-1)
}

const OVERHEAD: i32 = 18;
const LAYOUT: i32 = (1 << 22) - 1;

fn valid_layout(packed: i32) -> bool {
    packed >= 0 && (packed & (3 << 29) == 0 || packed & ((1 << 3) | (1 << 4)) != 0)
}

// The JNI selector returns a packed unsigned layout plus one. A legacy
// native selector lacks the optional session trailer and can never enable
// demo actions. Empty (0) is terminal, not an invitation to take it again.
// The actual stream bytes never enter this policy record.
pub(super) fn grant(stage: i32, result: i32, requested: i32, row: &mut [i32]) -> Option<i32> {
    let [layout, demo, session] = row else { return None };
    if !matches!(requested,0 | 1) || !(0..=2).contains(&stage) { return None; }
    *layout = -1;
    if stage != 0 { *session = 0; }
    if stage != 0 || requested == 0 || (*session != 0 && *session != *demo) {
        *demo = 0;
    }
    let packed = match (stage,result) {
        (0,-1) => return Some(2),
        (1,-1) => return Some(3),
        (0 | 1, 1.. | i32::MIN) => result.wrapping_sub(1),
        (2, 0..) => result,
        _ => return Some(0),
    };
    if !valid_layout(packed) { return Some(0); }
    *layout=packed;
    Some(1)
}

// A second connection can join one state only with the exact negotiated
// layout, generation, demo permission and native session. A reconnect on
// the same lane always opens a new state. 0 rejects a peer layout change.
pub(super) fn next_generation(last: i32) -> i32 {
    last.checked_add(1).unwrap_or(1).max(1)
}

pub(super) fn bind(lane: i32, packed: i32, generation: i32, row: &mut [i32]) -> Option<i32> {
    let action = session(lane, packed, generation, row)?;
    if action != 0 {
        let [next, lanes, mask, steps, bound, ..] = row else { return None };
        *next = if action == 2 { generation } else { next_generation(generation) };
        *lanes = (1 << lane) | if action == 2 { *bound } else { 0 };
        *mask = packed & LAYOUT;
        *steps = packed >> 22;
    }
    Some(action)
}

fn session(lane: i32, packed: i32, generation: i32, row: &[i32]) -> Option<i32> {
    let &[demo, native, present, current, bound, previous_demo, previous_native, mask, steps] = row
    else {
        return None;
    };
    if !matches!(lane, 0 | 1) || !valid_layout(packed) || !matches!(present, 0 | 1) {
        return None;
    }
    if present == 0
        || current != generation
        || bound & (1 << lane) != 0
        || demo != previous_demo
        || native != previous_native
    {
        return Some(1);
    }
    Some(if mask == packed & LAYOUT && steps == packed >> 22 {
        2
    } else {
        0
    })
}

pub(super) fn stream(op: i32, a: i32, b: i32, c: i32, row: &[i32]) -> Option<i32> {
    match op {
        118 if row.is_empty() => {
            let size = i32::from(u16::from_le_bytes([
                u8::try_from(a).ok()?,
                u8::try_from(b).ok()?,
            ]));
            let n = size.checked_add(OVERHEAD)?;
            (size <= FRAME && n <= c).then_some(n)
        }
        119 if row.is_empty() && (0..=MAX).contains(&a) => {
            let frames = a.max(1).checked_add(FRAME - 1)? / FRAME;
            a.checked_add(frames.checked_mul(OVERHEAD)?)
        }
        121 if row.is_empty() => Some(i32::from(valid_layout(a))),
        _ => None,
    }
}

pub(super) fn capacity(have: i32, add: i32, size: i32) -> Option<i32> {
    const LIMIT: i32 = MAX + FRAME;
    if !(0..=MAX).contains(&have)
        || !(0..=FRAME).contains(&add)
        || !(1..=LIMIT).contains(&size)
        || have > size
    {
        return None;
    }
    let needed = have.checked_add(add)?;
    let mut next = size;
    while next < needed {
        next = next.saturating_mul(2).min(LIMIT);
    }
    Some(next)
}

pub(super) fn clock(kick: i32, now: i64, deadline: i64) -> i32 {
    const PERIOD: i64 = 250;
    let left = deadline.saturating_sub(now);
    if kick < 0 {
        return left.clamp(0, i64::from(i32::MAX)) as i32;
    }
    if left > 0 {
        return i32::from(kick == 1);
    }
    let next = if left <= -PERIOD {
        PERIOD
    } else {
        left.saturating_add(PERIOD)
    };
    2 | ((next as i32) << 8)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn all_frame_lengths_and_partial_buffers() {
        for size in 0..=65535 {
            let args = |cap| stream(118, size & 255, size >> 8, cap, &[]);
            assert_eq!(args(FRAME + 18), (size <= FRAME).then_some(size + 18));
            assert_eq!(args(size + 17), None);
        }
        for size in [0, 1, FRAME - 1, FRAME, FRAME + 1, MAX] {
            assert_eq!(
                stream(119, size, 0, 0, &[]),
                Some(size + 18 * (1 + (size - 1).max(0) / FRAME))
            );
        }
        assert_eq!(stream(119, MAX + 1, 0, 0, &[]), None);
        assert_eq!(stream(118, 0, 256, i32::MAX, &[]), None);
    }

    #[test]
    fn unsigned_layout_and_session_trailer_cannot_cross_connections() {
        for req in 0..=1 {
            for session in [0,7,8,-7] {
                for stage in 0..=2 {
                    let mut row=[0,7,session];
                    assert_eq!(grant(stage,if stage==2{i32::MAX}else{i32::MIN},req,&mut row),Some(1));
                    let allowed = stage == 0 && req == 1 && matches!(session,0|7);
                    assert_eq!(row,[i32::MAX,if allowed{7}else{0},if stage==0{session}else{0}]);
                }
            }
        }
        for n in [0,-2,i32::MIN.wrapping_add(1),0x20000001] {
            assert_eq!(grant(0,n,1,&mut [0;3]),Some(0));
        }
        for (stage,next) in [(0,2),(1,3),(2,0)] {
            assert_eq!(grant(stage,-1,1,&mut [0;3]),Some(next));
        }
        assert_eq!(grant(0,1,1,&mut [0;2]),None);
    }
    #[test]
    fn bind_returns_one_consistent_snapshot_and_a_positive_generation() {
        let packed = (19<<22) | 73;
        let mut first = [0;9];
        assert_eq!(bind(1,packed,i32::MAX,&mut first), Some(1));
        assert_eq!(&first[..4], &[1,2,73,19]);
        let mut second = [0,0,1,1,2,0,0,73,19];
        assert_eq!(bind(0,packed,1,&mut second), Some(2));
        assert_eq!(&second[..4], &[1,3,73,19]);
        let mut changed = [0,0,1,1,2,0,0,73,19];
        let copy = changed;
        assert_eq!(bind(0,packed+1,1,&mut changed), Some(0));
        assert_eq!(changed,copy);
        assert_eq!(next_generation(i32::MIN),1);
    }

    #[test]
    fn ensure_one_state_per_physical_session() {
        let packed = (127 << 22) | 9;
        let row = [5, -4, 1, 7, 1, 5, -4, 9, 127];
        assert_eq!(session(1, packed, 7, &row), Some(2));
        assert_eq!(session(1, packed + 1, 7, &row), Some(0));
        assert_eq!(session(1, packed, 8, &row), Some(1));
        assert_eq!(session(0, packed, 7, &row), Some(1));
        assert_eq!(session(2, packed, 7, &row), None);
        assert_eq!(session(0, 1 << 29, 7, &row), None);
        assert_eq!(session(0, -1, 7, &row), None);
        assert_eq!(session(1, packed, 7, &row[..8]), None);
        for i in [0, 1, 2, 3, 5, 6, 7, 8] {
            let mut changed = row;
            changed[i] ^= 1;
            assert_eq!(
                session(1, packed, 7, &changed),
                Some(if i >= 7 { 0 } else { 1 })
            );
        }
    }

    #[test]
    fn ui_step_requires_a_consistent_reply_count_before_publishing() {
        let mut result=[0;9];
        let meta=[254,1,99,1,255,254,1,0];
        sync_step(meta,0,&mut result).unwrap();
        assert_eq!(result,[14,-2,99,-1,-2,1,-1,0,0]);
        sync_step(meta,1,&mut result).unwrap();
        assert_eq!(result[0],6);
        assert!(sync_step(meta,0,&mut result[..7]).is_none());
        for (at,value) in [(1,2),(2,100),(3,2),(6,0)] {
            let mut invalid=meta;
            invalid[at]=value;
            assert!(sync_step(invalid,0,&mut result).is_none());
        }
        let mut reply=[0;7];
        sync_step([1,0,0,1,2,9,0,19],0,&mut reply).unwrap();
        assert_eq!(reply,[5,1,0,2,9,0,1]);
    }
    #[test]
    fn split_headers_and_trailing_frame_reject_whole_list() {
        let packet = header(126, SYNC, 0x636d6e64, i64::MIN + 7).unwrap();
        for n in 32..126 {
            assert_eq!(inspect(&packet, n), Some((0, [0; 5])));
        }
        assert_eq!(
            inspect(&packet, 200),
            Some((126, [SYNC, 0x636d6e64, i32::MIN, 7, 7]))
        );
        let empty = header(32, SYNC, 0, 1).unwrap();
        assert_eq!(inspect(&empty, 32).unwrap().1[4], 3);
        let reply = header(33, REPLY, 0, 1).unwrap();
        assert_eq!(inspect(&reply, 33).unwrap().1[4], 0);
        assert_eq!(header(MAX + 1, 0, 0, 0), None);
        assert_eq!(header(31, 0, 0, 0), None);
        let mut data = [0; 4];
        assert_eq!(
            ranges(21, &mut data, |p| Some(if p == 8 { 3 } else { 2 })),
            Some(21)
        );
        assert_eq!(data, [12, 15, 19, 21]);
        assert_eq!(
            ranges(22, &mut data, |p| Some(if p == 8 { 3 } else { 2 })),
            None
        );
        assert_eq!(ranges(21, &mut data, |_| Some(u32::MAX)), None);
        assert_eq!(ranges(8, &mut [], |_| None), Some(8));
    }
    #[test]
    fn no_unbounded_buffers_or_poll_starvation() {
        assert_eq!(capacity(500, FRAME, 500), Some(32000));
        assert_eq!(capacity(MAX, FRAME, MAX), Some(MAX + FRAME));
        assert_eq!(capacity(MAX + 1, 1, MAX + FRAME), None);
        assert_eq!(clock(1, 249, 250), 1);
        assert_eq!(clock(1, 250, 250), 250 << 8 | 2);
        assert_eq!(clock(0, 251, 250), 249 << 8 | 2);
        assert_eq!(clock(0, 5000, 250), 250 << 8 | 2);
    }
}
