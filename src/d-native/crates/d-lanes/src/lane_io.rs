// SPDX-License-Identifier: GPL-3.0-or-later
//! Phone-frame JNI. Each call copies bounded primitive data and commits
//! a finished output once. No Java object survives a call.
mod trace;
use crate::lanes::{self, cp_blob, legacy};
use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, IntArray, JniEnv};

#[inline(never)]
pub(crate) unsafe extern "system" fn lane_data(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    value: i32,
    src: *mut c_void,
    out: *mut c_void,
) -> i32 {
    match op {
        1 => return i32::from(lanes::aa_arrow(value)),
        2 => return cp_blob::direction(value).unwrap_or(0),
        3..=11 => {}
        12 if src.is_null() => {
            let Some((frame, used)) = super::arrival::turn_list(value) else { return -9 };
            // SAFETY: op 12 accepts only the fresh five-byte result supplied
            // by DLanesCodec. The VM owns it throughout the call.
            let Ok(dst) = (unsafe { ByteArray::open(&env, out) }) else { return -9 };
            return if dst.length() == 5 && dst.write(0, &frame).is_ok() { used } else { -9 };
        }
        _ => return -9,
    }
    // SAFETY: registered byte[] source, never used outside this call.
    let Ok(array) = (unsafe { ByteArray::open(&env, src) }) else {
        return -9;
    };
    if op == 8 {
        let mut buf = [MaybeUninit::uninit(); 1024];
        return array
            .read_all(&mut buf)
            .ok()
            .and_then(|raw| super::log_fence::writer(value, raw))
            .unwrap_or(-9);
    }
    if (5..=7).contains(&op) {
        let mut buf = [MaybeUninit::uninit(); 256];
        let mut result = [0; trace::CAPACITY];
        let Ok(input) = array.read_prefix(&mut buf) else {
            return -9;
        };
        let Some(row) = trace::render(op, input, array.length(), &mut result) else {
            return -9;
        };
        // SAFETY: result is a fresh byte[] belonging to this call.
        let Ok(dst) = (unsafe { ByteArray::open(&env, out) }) else {
            return -9;
        };
        return if dst.write(0, row).is_ok() {
            row.len() as i32
        } else {
            -9
        };
    }
    if (9..=11).contains(&op) {
        let mut buf = [MaybeUninit::uninit(); lanes::junction::HEAD];
        let Ok(frame) = array.read_prefix(&mut buf) else {
            return -9;
        };
        let mut bytes = [0u8; 96];
        let Some((seq, record)) = observation(frame, value, op.wrapping_sub(10), &mut bytes) else {
            return -9;
        };
        // SAFETY: the bridge supplies a separate byte[] for this one record.
        let Ok(dst) = (unsafe { ByteArray::open(&env, out) }) else {
            return -9;
        };
        return if dst.write(0, record).is_ok() {
            seq
        } else {
            -9
        };
    }
    if op == 3 {
        let mut buf = [MaybeUninit::uninit(); lanes::junction::HEAD];
        return array
            .read_prefix(&mut buf)
            .ok()
            .and_then(|frame| lanes::summary(frame))
            .unwrap_or(-9);
    }
    let mut buf = [MaybeUninit::uninit(); legacy::TEXT];
    let mut frame = [0; 81];
    let Ok(input) = array.read_all(&mut buf) else {
        return -2;
    };
    let facts = match legacy::parse(input, &mut frame) {
        Ok(f) => f,
        Err(reason) => return reason.wrapping_neg(),
    };
    // SAFETY: destination is a fresh byte[] provided by the same bridge.
    let Ok(dst) = (unsafe { ByteArray::open(&env, out) }) else {
        return -9;
    };
    if dst.write(0, &frame).is_ok() {
        facts
    } else {
        -9
    }
}

/// One bounded read for the actual output bytes, validation, counts and
/// the CP metric. A malformed frame is still a stage 3 rejection. Commit
/// the sequence only after copying the entire length-prefixed row to Java.
fn observation<'a>(
    frame: &[u8],
    prior: i32,
    gate: i32,
    out: &'a mut [u8],
) -> Option<(i32, &'a [u8])> {
    let (len, buf) = out.split_first_mut()?;
    let mut line = d_kitkat_rt::numeric_line::Line(buf, 0);
    let seq = if let Some(bits) = lanes::summary(frame).filter(|v| v & (1 << 24) == 0) {
        let seq = line.cp_header(i64::from(prior), 6)?;
        line.fields(
            b" lanes=\0 directions=\0 recommended=\0 gate=\0",
            &[
                i32::from(*frame.get(1)?),
                (bits >> 8) & 255,
                (bits >> 16) & 255,
                gate,
            ],
        )?;
        seq
    } else {
        let seq = line.cp_header(i64::from(prior), 3)?;
        line.add(b" at=8 reason=8")?;
        seq
    };
    let n = line.1;
    *len = u8::try_from(n).ok()?;
    Some((seq, out.get(..=n)?))
}

unsafe fn words<'a>(
    env: &JniEnv,
    arg: *mut c_void,
    buf: &'a mut [MaybeUninit<i32>],
) -> Option<&'a [i32]> {
    if arg.is_null() {
        return Some(&[]);
    }
    // SAFETY: called only with an optional int[] from the current JNI entry.
    let array = unsafe { IntArray::open(env, arg) }.ok()?;
    Some(array.read_prefix(buf).ok()?)
}

pub(crate) unsafe extern "system" fn cp_angles(
    env: JniEnv,
    _: *mut c_void,
    old: i32,
    status: i32,
    normal: *mut c_void,
    marked: *mut c_void,
    out: *mut c_void,
) -> u8 {
    // One additional word detects oversized input without allocating a Java-sized buffer.
    let mut a = [MaybeUninit::uninit(); cp_blob::MAX_ANGLES + 1];
    let mut b = [MaybeUninit::uninit(); cp_blob::MAX_ANGLES + 1];
    // SAFETY: both input arguments are int[] or null by registration.
    let Some(ordinary) = (unsafe { words(&env, normal, &mut a) }) else {
        return 0;
    };
    // SAFETY: marked is the second optional input array.
    let Some(highlights) = (unsafe { words(&env, marked, &mut b) }) else {
        return 0;
    };
    let result = cp_blob::from_callback(old, status, ordinary, highlights);
    // SAFETY: out is the VM's int[] result argument on this thread.
    let Ok(dst) = (unsafe { IntArray::open(&env, out) }) else {
        return 0;
    };
    u8::from(dst.write(0, &result).is_ok())
}

pub(crate) unsafe extern "system" fn cp_compose(
    env: JniEnv,
    _: *mut c_void,
    frame: *mut c_void,
    status: *mut c_void,
    first: *mut c_void,
    second: *mut c_void,
    third: *mut c_void,
) -> i32 {
    // SAFETY: frame is a byte[] argument, a private clone made by Java.
    let Ok(array) = (unsafe { ByteArray::open(&env, frame) }) else {
        return -1;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::CP_FRAME_BYTES];
    let Ok(head) = array.read(0, &mut buf) else {
        return -1;
    };
    let mut data = [[MaybeUninit::uninit(); 8]; 4];
    let mut parts: [&[i32]; 4] = [&[]; 4];
    for ((ptr, dst), dst_buf) in [status, first, second, third]
        .into_iter()
        .zip(&mut parts)
        .zip(&mut data)
    {
        // SAFETY: each registered int[] is optional. All slices refer to separate local storage.
        let Some(values) = (unsafe { words(&env, ptr, dst_buf) }) else {
            return -1;
        };
        *dst = values;
    }
    let [items, a, b, c] = parts;
    let result = lanes::compose(head, items, [a, b, c]);
    if result == 0 && array.write(0, head).is_err() {
        return -1;
    }
    result
}

/// Preserve an OEM buffer that covers the mandatory slots. Use the
/// complete variant for a new or truncated buffer. Java allocates a zeroed
/// array of the selected length and copies the one nonzero tag.
pub(super) fn blank(data: &mut [i32], len: i64) -> Option<i32> {
    let [tag] = data else {
        return None;
    };
    *tag = 0xf1;
    Some(if len < 43 {
        81
    } else {
        i32::try_from(len).ok()?
    })
}

/// Navi's native session and its one pending stock clear span different
/// callbacks. An old decision cannot spend a newer junction's clear.
pub(super) fn navi(op: i32, state: &mut [i32], count: i64, flags: i64) -> Option<i32> {
    let [shown, session, serial] = state else {
        return None;
    };
    if !(0..=255).contains(&count) {
        return None;
    }
    match (op, flags) {
        // Projection starts watching after the first nonempty F1.
        (204, 1) => {
            *serial = serial.wrapping_add(1);
            if *session != 0 {
                Some(2)
            } else if count > 0 {
                *session = 1;
                Some(1)
            } else {
                Some(0)
            }
        }
        // Standard display or a reset.
        (204, 0) => {
            *serial = serial.wrapping_add(1);
            *shown = i32::from(count > 0);
            let action = if *session != 0 { 3 } else { 0 };
            *session = 0;
            Some(action)
        }
        // Actual F1 returned from stock substitution or a timer.
        (204, 2) => {
            *shown = 0;
            Some(0)
        }
        (191, _) if (flags >> 32) as i32 == *serial && flags as u32 <= 3 => {
            let plan = gate(
                191,
                &[(flags as i32) & 1, *shown, ((flags as i32) >> 1) & 1],
                count,
            )?;
            if plan >= 2 {
                *shown = 0;
            }
            Some(plan)
        }
        _ => None,
    }
}

/// Phone callbacks have precedence over a stale blank. Only a neutral
/// AA offer can yield to the stock strip, never a CarPlay frame.
/// In Navi a pending clear is consumed by a real blank or by a visible
/// phone strip. A null input is not an acknowledgement from the cluster.
pub(super) fn gate(op: i32, facts: &[i32], lanes: i64) -> Option<i32> {
    if !(0..=255).contains(&lanes) || !facts.iter().all(|&n| matches!(n, 0 | 1)) {
        return None;
    }
    match (op, facts) {
        // AA, superseded, offered to stock, phone currently shown
        (190, [_, 1, _, _]) if lanes == 0 => Some(1),
        (190, [1, _, 1, shown]) => Some(if *shown == 1 { 3 } else { 2 }),
        // For positive CP frames only the actual OEM return establishes
        // ownership. Do not arm the retry timer at authorization time.
        (190, [0, _, _, _]) if lanes > 0 => Some(4),
        (190, [_, _, _, _]) => Some(0),
        // Stock offer, last Navi frame had lanes, phone now has lanes
        (191, [1, _, _]) => Some(1),
        (191, [0, 1, 0]) => Some(if lanes == 0 { 3 } else { 4 }),
        (191, [0, _, phone]) => Some(if *phone == 1 { 2 } else { 0 }),
        _ => None,
    }
}

#[cfg(test)]
mod gate_tests {
    use super::{gate, navi};

    #[test]
    fn numeric_frame_diagnostics_commit_the_full_message_or_nothing() {
        let mut frame = [0u8; 81];
        frame[0] = 0xf1;
        frame[1] = 16;
        frame[3..19].fill(0x2a);
        frame[19..67].fill(1);
        let mut bytes = [0u8; 96];
        for gate in [-1, 0, 1] {
            let (n, row) = super::observation(&frame, 99_999_998, gate, &mut bytes).unwrap();
            assert_eq!(n, 99_999_999);
            assert_eq!(usize::from(row[0]), row.len() - 1);
            assert_eq!(&row[1..],std::format!("cpdiag v=1 seq=99999999 stage=6 lanes=16 directions=48 recommended=48 gate={gate}").as_bytes());
        }
        assert!(super::observation(&frame, 1, -1, &mut bytes[..16]).is_none());
        frame[20] = 255;
        for len in 0..=81 {
            let (seq, row) = super::observation(&frame[..len], 99_999_999, 1, &mut bytes).unwrap();
            assert_eq!(seq, 1);
            assert_eq!(&row[1..], b"cpdiag v=1 seq=1 stage=3 at=8 reason=8");
        }
    }

    #[test]
    fn navigation_serializes_stock_clear_and_watch() {
        let mut state = [0; 3];
        assert_eq!(navi(204, &mut state, 3, 0), Some(0));
        assert_eq!(navi(204, &mut state, 0, 1), Some(0));
        assert_eq!(navi(204, &mut state, 2, 1), Some(1));
        assert_eq!(navi(204, &mut state, 2, 1), Some(2));
        assert_eq!(navi(191, &mut state, 2, 3 << 32), None);
        assert_eq!(navi(191, &mut state, 2, 4 << 32), Some(4));
        assert_eq!(navi(191, &mut state, 2, 4 << 32), Some(0));
        assert_eq!(navi(204, &mut state, 3, 0), Some(3));
        assert_eq!(navi(204, &mut state, 1, 2), Some(0));
        assert_eq!(state[0], 0);
    }

    #[test]
    fn a_clear_cannot_erase_a_live_phone_or_claim_a_stock_offer_twice() {
        for count in 0..=255 {
            for mask in 0..16 {
                let a = mask & 1;
                let b = mask >> 1 & 1;
                let c = mask >> 2 & 1;
                let d = mask >> 3 & 1;
                let phone = gate(190, &[a, b, c, d], count).unwrap();
                if b != 0 && count == 0 {
                    assert_eq!(phone, 1);
                } else if a == 0 && count > 0 {
                    assert_eq!(phone, 4);
                } else if a == 0 || c == 0 {
                    assert_eq!(phone, 0);
                } else {
                    assert_eq!(phone, if d != 0 { 3 } else { 2 });
                }
                let nav = gate(191, &[a, b, c], count).unwrap();
                assert_eq!(nav == 1, a == 1);
                assert_eq!(nav >= 3, a == 0 && b == 1 && c == 0);
                assert_eq!(nav == 2, a == 0 && c == 1);
                assert_eq!(nav == 4, nav >= 3 && count > 0);
                assert!(gate(191, &[0, 0, c], count).unwrap() < 3);
            }
        }
        assert_eq!(gate(191, &[0, 1, 2], 1), None);
        assert_eq!(gate(190, &[1, 0, 1, 1], 256), None);
        assert_eq!(gate(190, &[1, 0, 1], 1), None);
    }
}
