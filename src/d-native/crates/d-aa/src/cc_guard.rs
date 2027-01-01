// SPDX-License-Identifier: GPL-3.0-or-later
//! AA service-13 startup fuse. The Android side provides only the
//! per-boot marker and file bytes, and atomically replaces the state
//! before registration. Superseded sessions may not clear a newer mark.
use core::mem::MaybeUninit;
use d_kitkat_rt::jni::ByteArray;
use d_kitkat_rt::numeric_line::Line;
const LIMIT: i32 = 2;
pub(super) const SETTLE: i64 = 20_000;
const FLUSH: i32 = 16;
const TRIP: i32 = 32;
const RESET: i32 = 64;
const CARRIED: i32 = 1;
const UNWRITABLE: i32 = 4;
const BLOCKED: i32 = 2;

fn parse(v: &[u8]) -> Option<(i32, bool, bool)> {
    let mut fields = v.trim_ascii().strip_prefix(b"v=1 ")?.split(|&x| x == 32);
    let n = match fields.next()?.strip_prefix(b"n=")? {
        [a @ b'0'..=b'9'] => i32::from(a.wrapping_sub(48)),
        [a @ b'0'..=b'9', b @ b'0'..=b'9'] => i32::from(a.wrapping_sub(48))
            .wrapping_mul(10)
            .wrapping_add(i32::from(b.wrapping_sub(48))),
        _ => return None,
    };
    let m = match fields.next()? {
        b"m=1" => true,
        b"m=0" => false,
        _ => return None,
    };
    let b = match fields.next()? {
        b"b=1" => true,
        b"b=0" => false,
        _ => return None,
    };
    fields.next().is_none().then_some((n, m, b))
}

fn decide(op: i32, words: &mut [i32], file: Option<&[u8]>, x: i64, y: i64) -> Option<i32> {
    let ([count, mark, blocked, counted, closed, settled, n], out) =
        words.split_first_chunk_mut::<7>()?;
    *n = 0;
    let had = *count != 0;
    let marked = *mark != 0;
    let result = match op {
        125 => {
            *count = 0;
            *mark = 0;
            *blocked = 0;
            *counted = 0;
            *closed = 0;
            *settled = 0;
            if !matches!(x, 0 | 1) {
                return Some(0);
            }
            if y == 0 {
                return Some(if x == 1 { RESET } else { 0 });
            }
            if let Some((c, m, b)) = file.and_then(parse) {
                *count = c;
                *mark = i32::from(m);
                *blocked = i32::from(b || x == 1);
            } else if x == 1 {
                // A malformed file cannot untrip an explicit per-boot fuse.
                *blocked = 1;
            }
            0
        }
        126 => {
            let dirty = had || marked || *blocked == 1 || x == 1;
            *count = 0;
            *mark = 0;
            *blocked = 0;
            i32::from(dirty)
        }
        // Android could not persist the armed marker.
        // A failed Android rename is not a durable start mark. Admit no new
        // control channel and retain an already tripped boot property even
        // if the second failure itself could not be written to the file.
        135 if (127..=134).contains(&x) && y & i64::from(FLUSH) != 0 => {
            let action = i32::try_from(y).ok()?;
            if x == 127 && action & BLOCKED == 0 {
                *mark = 0;
                return Some(UNWRITABLE | (action & CARRIED));
            }
            return Some((action & 15) | if *blocked != 0 { TRIP } else { 0 });
        }
        _ if *closed != 0 => 0,
        127 => {
            let carried = marked && *blocked == 0;
            if carried {
                *count = count.saturating_add(1).min(99);
            }
            if *count >= LIMIT {
                *blocked = 1;
            }
            *counted = 0;
            *settled = 0;
            let carry = if carried { CARRIED } else { 0 };
            if *blocked == 1 {
                *mark = 0;
                TRIP | BLOCKED | carry | if marked || x != 1 { FLUSH } else { 0 }
            } else {
                *mark = 1;
                FLUSH | carry
            }
        }
        128 => {
            *mark = 0;
            *closed = 1;
            FLUSH
        }
        129 => {
            *closed = 1;
            0
        }
        130 => {
            *settled = 0;
            if *counted == 1 || marked {
                0
            } else {
                *mark = 1;
                FLUSH
            }
        }
        131 if *counted == 0 && y >= 0 && (0..=SETTLE).contains(&x.saturating_sub(y)) => {
            *counted = 1;
            *mark = 0;
            *count = count.saturating_add(1).min(99);
            if *count >= LIMIT {
                *blocked = 1;
            }
            FLUSH | 1
        }
        131 => 0,
        132..=134 => {
            if op == 132 {
                *closed = 1;
            }
            if *counted != 0 {
                return Some(0);
            }
            let since = if op == 133 && y < 0 {
                let &[lo, hi] = out.first_chunk::<2>()?;
                i64::from(lo as u32) | (i64::from(hi) << 32)
            } else {
                y
            };
            let elapsed = since >= 0 && x.saturating_sub(since) >= SETTLE;
            // 133 uses the caller's start time if not declared. 134 settles immediately.
            let declared = match op {
                132 => elapsed,
                133 => {
                    if *settled != 0 || !elapsed {
                        return Some(0);
                    }
                    y >= 0
                }
                _ => x == 1,
            };
            *settled = 1;
            *mark = 0;
            if declared {
                *count = 0;
            }
            if had && declared {
                FLUSH | if op == 132 { 3 } else { 1 }
            } else if marked {
                FLUSH
            } else {
                0
            }
        }
        _ => return None,
    };
    if result & FLUSH != 0 {
        let mut buf = [0; 32];
        let mut record = Line(&mut buf, 0);
        record.field(b"v=1 n=", *count)?;
        record.field(b" m=", *mark)?;
        record.field(b" b=", *blocked)?;
        record.add(b"\n")?;
        let size = record.1;
        for (dst, &byte) in out.get_mut(..size)?.iter_mut().zip(buf.iter()) {
            *dst = i32::from(byte);
        }
        *n = size as i32;
    }
    Some(result)
}

pub(super) fn dispatch(
    op: i32,
    words: &mut [i32],
    body: Option<&ByteArray>,
    x: i64,
    y: i64,
) -> Option<i32> {
    let mut buf = [MaybeUninit::uninit(); 64];
    let data = if op == 125 {
        body.and_then(|b| b.read_all(&mut buf).ok()).map(|b| &*b)
    } else {
        None
    };
    decide(op, words, data, x, y)
}

// Only a complete nonempty layout with a writable guard may register.
// Return the aactl ev=2 reason, or EMPTY for an intentionally blank layout.
// A mixed or stale stage fails closed without prematurely marking startup.
pub(super) fn startup(v: &[i32], stage: i64, marker: i64) -> Option<i32> {
    const DISABLED: i32 = 1;
    const GUARDED: i32 = 2;
    const UNWRITABLE: i32 = 5;
    const BAD_LAYOUT: i32 = 6;
    const NO_RECEIVER: i32 = 7;
    const PAUSED: i32 = 9;
    const EMPTY: i32 = 10;
    Some(match (stage, v) {
        (0, [0, _, _, _]) => DISABLED,
        (0, [1, 1, 1, paused]) => {
            if *paused == 1 {
                PAUSED
            } else {
                0
            }
        }
        (0, [1, ..]) => NO_RECEIVER,
        (1, [n, empty, guard]) => {
            if *n < 7 {
                BAD_LAYOUT
            } else if *empty == 1 {
                EMPTY
            } else if *guard != 1 {
                UNWRITABLE
            } else {
                0
            }
        }
        (2, []) if marker & i64::from(BLOCKED) != 0 => GUARDED,
        (2, []) if marker == 0 || marker == i64::from(CARRIED) => 0,
        (2, []) => UNWRITABLE,
        // Android supplies raw guard facts. These results select effects,
        // not another startup result: paused, clear, empty, log and publish.
        (4, [reason, present, blocked]) => match *reason {
            PAUSED => 1 | 16,
            DISABLED => 2 | 8 | 16,
            EMPTY => 4 | 8,
            2..=8 => 16 | if *present == 0 || *blocked == 0 { 8 } else { 0 },
            _ => return None,
        },
        (5, [seed @ 0..=3]) => if *seed == 0 { 0 } else { d_climate_wire::MAX_INITIAL_MS },
        // Return the final diagnostic as state in the low byte and failure
        // count in the high byte. Another registration inherits neither.
        (3, [0, ..]) => return None,
        (3, [1, 0, _, _]) => 0,
        (3, [1, 1, blocked, count @ 0..=99]) => (*count << 8) | if *blocked == 1 { 4 } else { 0 },
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn declaration_requires_the_live_receiver_layout_and_writable_mark_in_order() {
        for (v, reason) in [
            ([0, 0, 0, 1], 1),
            ([1, 0, 1, 1], 7),
            ([1, 1, 0, 0], 7),
            ([1, 1, 1, 1], 9),
            ([1, 1, 1, 0], 0),
        ] {
            assert_eq!(startup(&v, 0, 0), Some(reason));
        }
        for (v, reason) in [
            ([6, 1, 1], 6),
            ([7, 1, 0], 10),
            ([7, 0, 0], 5),
            ([7, 0, 1], 0),
        ] {
            assert_eq!(startup(&v, 1, 0), Some(reason));
        }
        for (marker, reason) in [(0, 0), (1, 0), (2, 2), (3, 2), (4, 5), (5, 5), (8, 5)] {
            assert_eq!(startup(&[], 2, marker), Some(reason));
        }
    }

    #[test]
    fn only_the_owner_of_the_marker_can_publish_shutdown() {
        assert_eq!(startup(&[9, 1, 1], 4, 0), Some(17));
        assert_eq!(startup(&[1, 1, 1], 4, 0), Some(26));
        assert_eq!(startup(&[10, 1, 1], 4, 0), Some(12));
        assert_eq!(startup(&[7, 1, 1], 4, 0), Some(16));
        assert_eq!(startup(&[7, 1, 0], 4, 0), Some(24));
        for seed in 1..=3 {
            assert_eq!(startup(&[seed], 5, 0), Some(350));
        }
        assert_eq!(startup(&[0], 5, 0), Some(0));
        assert_eq!(startup(&[-1], 5, 0), None);
        assert_eq!(startup(&[4], 5, 0), None);
        assert_eq!(startup(&[0, 1, 1, 2], 3, 0), None);
        assert_eq!(startup(&[1, 1, 1, 2], 3, 0), Some(516));
        assert_eq!(startup(&[1, 1, 0, 1], 3, 0), Some(256));
        assert_eq!(startup(&[1, 0, 1, 2], 3, 0), Some(0));
    }

    #[test]
    fn interrupted_sessions_trip_then_clear_only_on_reset() {
        let mut w = [0; 39];
        assert_eq!(
            decide(125, &mut w, Some(b"v=1 n=1 m=1 b=0\n"), 0, 1),
            Some(0)
        );
        assert_eq!(
            decide(127, &mut w, None, 0, 0),
            Some(TRIP | BLOCKED | CARRIED | FLUSH)
        );
        let row: std::vec::Vec<u8> = w[7..(7 + w[6] as usize)].iter().map(|&n| n as u8).collect();
        assert_eq!(row, b"v=1 n=2 m=0 b=1\n");
        assert_eq!(decide(125, &mut w, Some(b"v=1 n=x"), 1, 1), Some(0));
        assert_eq!(w[2], 1);
        assert_eq!(decide(126, &mut w, None, 1, 0), Some(1));
        assert_eq!(decide(127, &mut w, None, 0, 0), Some(FLUSH));
        assert_eq!(w[2], 0);
    }
    #[test]
    fn late_receipts_and_clock_reversal_do_not_incidentally_arm_or_count() {
        for (now, first) in [(99, 0), (100, 1), (20099, 1), (20100, 1), (20101, 0)] {
            let mut w = [0; 39];
            decide(127, &mut w, None, 0, 0).unwrap();
            assert_eq!(decide(131, &mut w, None, now, 100).unwrap() & 1, first);
            assert_eq!(w[0], first);
            decide(129, &mut w, None, 0, 0).unwrap();
            assert_eq!(decide(128, &mut w, None, 0, 0), Some(0));
            assert_eq!(decide(131, &mut w, None, 100, 100), Some(0));
            assert_eq!(decide(132, &mut w, None, 40000, 100), Some(0));
            assert_eq!(w[0], first);
        }
    }
    #[test]
    fn failed_marks_and_settle_boundaries_keep_the_last_guard() {
        for start in [1, 4294967200i64, i64::MAX - 22000] {
            for declared in [-1, start + 123] {
                let origin = if declared < 0 { start } else { declared };
                let mut w = [0; 39];
                w[..2].copy_from_slice(&[1, 1]);
                w[7] = start as i32;
                w[8] = (start >> 32) as i32;
                for tick in [origin - 1, origin + 19999] {
                    assert_eq!(decide(133, &mut w, None, tick, declared), Some(0));
                    assert_eq!(&w[..2], &[1, 1]);
                }
                assert_eq!(
                    decide(133, &mut w, None, origin + 20000, declared),
                    Some(FLUSH | i32::from(declared >= 0))
                );
                assert_eq!(&w[..2], &[i32::from(declared < 0), 0]);
            }
        }
        let mut w = [0; 39];
        for marked in [0, 1] {
            w[0] = 0;
            w[1] = marked;
            let start = decide(127, &mut w, None, 0, 0).unwrap();
            assert_eq!(
                decide(135, &mut w, None, 127, i64::from(start)),
                Some(UNWRITABLE | marked)
            );
            assert_eq!(w[1], 0);
        }
        let failure = decide(131, &mut w, None, 100, 100).unwrap();
        assert_eq!(
            decide(135, &mut w, None, 131, i64::from(failure)),
            Some(TRIP | 1)
        );
        assert_eq!(w[2], 1);
        assert_eq!(decide(135, &mut w, None, 127, 0), None);
    }

    #[test]
    fn early_end_preserves_count_and_undeclared_timeout_unmarks() {
        let mut w = [0; 39];
        decide(125, &mut w, Some(b"v=1 n=1 m=0 b=0\n"), 0, 1).unwrap();
        decide(127, &mut w, None, 0, 0).unwrap();
        w[7] = 100;
        w[8] = 0;
        assert_eq!(decide(133, &mut w, None, 20100, -1), Some(FLUSH));
        assert_eq!(&w[0..2], &[1, 0]);
        assert_eq!(decide(130, &mut w, None, 0, 0), Some(FLUSH));
        assert_eq!(decide(132, &mut w, None, 40100, 20100), Some(FLUSH | 3));
        assert_eq!(&w[0..2], &[0, 0]);
    }
}
