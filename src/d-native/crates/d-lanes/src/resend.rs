// SPDX-License-Identifier: GPL-3.0-or-later
//! Repeat only the last accepted main/list/label. The Java monitor owns
//! immutable payload copies, the OEM cluster reference and the dispatch.
//! A reentrant real update wins over the result of an older send.
use d_kitkat_rt::words::Record;
const BLANK: i32 = 1;
const END: i32 = 2;
const SILENT: i32 = 3;
const OWNER: i32 = 5;
const CLUSTER: i32 = 6;
const OFF: i32 = 8;
const SESSION: i32 = 9;
const MAX: i32 = 99_999_999;
const PAUSE: i32 = 10;
const HOLD: i32 = 11;
const YIELD: i32 = 12;
const SEND: i32 = 13;

d_kitkat_rt::record!(Timer {
    total: i32,
    run: i32,
    first: i64,
    failed: i64,
    last: i64
});

impl Timer {
    fn due(&mut self, now: i64, at: i64) -> bool {
        if self.failed != 0 {
            if (0..60_000).contains(&now.saturating_sub(self.failed)) {
                return false;
            }
            self.failed = 0;
        }
        !(0..2000).contains(&now.saturating_sub(at.max(self.last)))
    }
    fn finish(&mut self, now: i64, event: i32, out: &mut [i32; 3]) -> Option<i32> {
        let (n, sec) = if self.run == 0 {
            (0, 0)
        } else {
            (
                self.run,
                now.saturating_sub(self.first).clamp(0, 99_999_000) as i32 / 1000,
            )
        };
        match event {
            1 => {
                self.last = now;
                self.total = self.total.saturating_add(1).min(MAX);
                self.run = self.run.saturating_add(1).min(MAX);
                if n != 0 {
                    return Some(0);
                }
                self.first = now;
                out[0] = 1;
                out[1] = 0;
            }
            2 | 3 => {
                if event == 3 {
                    self.failed = now.max(1);
                } else if n == 0 {
                    return Some(0);
                }
                out[0] = n;
                out[1] = sec;
                self.run = 0;
            }
            _ => return None,
        }
        out[2] = if out[2] >= MAX {
            1
        } else {
            out[2].wrapping_add(1)
        };
        Some(event)
    }
}

fn main(flags: i32, why: i32) -> i32 {
    if flags & 1 == 0 {
        SESSION
    } else if why != 0 || flags & 2 == 0 {
        PAUSE
    } else if flags & 4 != 0 {
        SEND
    } else if flags & 8 != 0 {
        HOLD
    } else {
        CLUSTER
    }
}

fn lane(flags: i32, why: i32) -> i32 {
    if why != 0 {
        why
    } else if flags & 7 != 7 {
        BLANK
    } else if flags & 8 == 0 {
        OFF
    } else if flags & 16 == 0 {
        CLUSTER
    } else if flags & 32 != 0 {
        YIELD
    } else {
        SEND
    }
}

pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    if op == 200 {
        // 0 CP proposed F2, 1 AA confirmed F2, 2 CP returned F2,
        // 3 confirmed lane. The VM alone can compare reference identity.
        let [tag, len, same, linked] = data else {
            return None;
        };
        if !matches!(*same, 0 | 1) || !matches!(*linked, 0 | 1) {
            return None;
        }
        return Some(match aux {
            2 if *same == 0 => 0, // the later list owns the slot
            2 if *linked == 0 => 1,
            0..=2 if *tag != 0xf2 || *len <= 2 => 1,
            0 => 2, // awaiting the stock Binder return, no replay
            1..=2 => 3,
            3 if *len <= 0 => 1,
            3 if *linked == 0 => 4, // replace a foreign cluster
            3 if *same == 1 => 5,   // preserve quiet time
            3 => 3,
            _ => return None,
        });
    }
    if op == 201 {
        let (head, out) = data.split_at_mut_checked(30)?;
        let [seq @ 1..=MAX, k @ 1..=3, event @ 1..=3, n @ 0..=MAX, s @ 0..=99_999, why @ 0..=9, ..] =
            head
        else {
            return None;
        };
        let mut line = [0u8; 96];
        let mut row = d_kitkat_rt::numeric_line::Line(&mut line, 0);
        row.fields(
            b"refresh v=1 seq=\0 k=\0 ev=\0 n=\0 s=\0 why=\0",
            &[*seq, *k, *event, *n, *s, *why],
        )?;
        return row.pack(out);
    }
    if op == 112 {
        let &[live, _, _, _, _, ended, _, held, lo, hi, ..] = &*data else { return None; };
        let last = (i64::from(hi) << 32) | i64::from(lo as u32);
        let limit = if held == 1 && aux >= 0 { aux } else { 60_000 };
        return Some(if ended != 0 || live != 1 { END }
            else if (0..=limit).contains(&now.saturating_sub(last)) { 0 }
            else { SILENT });
    }
    let (wire, parameters) = data.split_first_chunk_mut::<8>()?;
    let head = parameters.first_chunk_mut::<3>()?;
    let mut timer = Timer::get(&mut wire.iter())?;
    let result = match op {
        113 => {
            timer.last = now;
            1
        }
        114 => timer.finish(now, i32::try_from(aux).ok()?, head)?,
        115..=117 => {
            let flags = head[0];
            let why = head[1];
            if !(0..=9).contains(&why) {
                return None;
            }
            let gate = match op {
                115 => main(flags, why),
                116 => lane(flags, why),
                _ if flags == 15 => SEND,
                _ => HOLD,
            };
            if gate == SEND && !timer.due(now, aux) {
                HOLD
            } else if gate == PAUSE {
                (if why == 0 { OWNER } else { why }) | 256
            } else {
                gate
            }
        }
        _ => return None,
    };
    timer.put(&mut wire.iter_mut())?;
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn the_guide_receipt_dates_replays_across_clock_wraps_and_holds() {
        let mut v=[0;37];
        v[0]=1;
        v[8]=-1;
        let last=i64::from(u32::MAX);
        for (held,limit) in [(0,60_000),(1,91_000)] {
            v[7]=held;
            for (now,want) in [(last-1,SILENT),(last,0),(last+limit,0),(last+limit+1,SILENT)] {
                assert_eq!(dispatch(112,&mut v,now,91_000),Some(want));
            }
        }
        assert_eq!(dispatch(112,&mut v,last+60_001,-1),Some(SILENT));
        v[5]=1;
        assert_eq!(dispatch(112,&mut v,last,-1),Some(END));
        assert_eq!(dispatch(112,&mut v[..9],last,-1),None);
    }
    #[test]
    fn only_a_confirmed_same_cluster_receipt_can_start_hud_replay() {
        for length in 0..=83 {
            for same in 0..=1 {
                for linked in 0..=1 {
                    let mut args = [242, length, same, linked];
                    assert_eq!(
                        dispatch(200, &mut args, 0, 0),
                        Some(if length <= 2 { 1 } else { 2 })
                    );
                    assert_eq!(
                        dispatch(200, &mut args, 0, 1),
                        Some(if length <= 2 { 1 } else { 3 })
                    );
                    let expected = if same == 0 {
                        0
                    } else if linked == 0 || length <= 2 {
                        1
                    } else {
                        3
                    };
                    assert_eq!(dispatch(200, &mut args, 0, 2), Some(expected));
                }
            }
        }
        assert_eq!(dispatch(200, &mut [241, 5, 1, 1], 0, 2), Some(1));
        let mut row = [0; 128];
        row[..6].copy_from_slice(&[1, 2, 3, 4, 99, 7]);
        let n = dispatch(201, &mut row, 0, 0).unwrap() as usize;
        let bytes = row[30..]
            .iter()
            .flat_map(|v| v.to_le_bytes())
            .take(n)
            .collect::<std::vec::Vec<u8>>();
        assert_eq!(bytes, b"refresh v=1 seq=1 k=2 ev=3 n=4 s=99 why=7");
    }
    #[test]
    fn saturate_elapsed_before_division_on_arm() {
        for (t, expected) in [
            (9, 0),
            (1010, 1),
            (99_999_009, 99_998),
            (99_999_010, 99_999),
            (i64::MAX, 99_999),
        ] {
            let mut clock = Timer {
                run: 1,
                first: 10,
                ..Timer::default()
            };
            let mut row = [0; 3];
            assert_eq!(clock.finish(t, 2, &mut row), Some(2));
            assert_eq!(row[1], expected);
        }
    }
    #[test]
    fn distance_repeats_are_independent_and_bounded() {
        let mut v = [0; 11];
        assert_eq!(dispatch(113, &mut v, 100, 0), Some(1));
        v[8] = 15;
        assert_eq!(dispatch(117, &mut v, 2100, 101), Some(HOLD));
        assert_eq!(dispatch(117, &mut v, 2101, 101), Some(SEND));
        assert_eq!(dispatch(114, &mut v, 2101, 1), Some(1));
        assert_eq!(dispatch(114, &mut v, 4101, 1), Some(0));
        assert_eq!(dispatch(114, &mut v, 7101, 3), Some(3));
        assert_eq!(v[0], 2);
        assert_eq!(&v[8..], &[2, 5, 2]);
        v[8] = 15;
        v[9] = 0;
        assert_eq!(dispatch(117, &mut v, 67100, 0), Some(HOLD));
        assert_eq!(dispatch(117, &mut v, 67101, 0), Some(SEND));
        assert_eq!(dispatch(117, &mut v[..10], 67101, 0), None);
    }
    #[test]
    fn paused_turns_survive_but_a_foreign_lane_or_policy_does_not() {
        assert_eq!(main(15, 0), SEND);
        assert_eq!(main(11, 0), HOLD);
        assert_eq!(main(1, 0), PAUSE);
        assert_eq!(main(0, 0), SESSION);
        assert_eq!(lane(31, 0), SEND);
        assert_eq!(lane(63, 0), YIELD);
        assert_eq!(lane(63, 4), 4);
        assert_eq!(lane(7, 0), OFF);
        assert_eq!(lane(15, 0), CLUSTER);
        assert_eq!(lane(29, 0), BLANK);
    }
}
