// SPDX-License-Identifier: GPL-3.0-or-later
//! AA diagnostics. The UI journal and disk writer never share a lock or
//! mutable record. The VM retains the actual immutable lines and file names.
use d_kitkat_rt::{record, words::Record};

const DISPLAY: i32 = 8 | 16;
const CAP: i32 = 16;
// 8 session words, validity bits and 3 serials, current sample, last display,
// last requested/selected wide video. Identity remains in the Android adapter.
pub(super) const WORDS: usize = 83;
pub(super) const INPUT: usize = 12;
const VALID_LAYOUT: i32 = 1;
const VALID_WIDE: i32 = 2;

fn next(seq: &mut i32) -> i32 {
    *seq = if (0..99_999_999).contains(seq) {
        seq.wrapping_add(1)
    } else {
        1
    };
    *seq
}
record!(Journal {
    generation: i32,
    dirty: i32,
    logged: i32,
    layout: i32,
    compact: i32,
    wide: i32,
    queued: bool,
    negotiated: bool
});

fn allow(counter: &mut i32, duplicate: bool) -> i32 {
    if duplicate || *counter >= CAP {
        return 0;
    }
    *counter = counter.wrapping_add(1);
    1
}

impl Journal {
    fn reset_limits(&mut self) {
        self.wide = 0;
        self.layout = 0;
        self.compact = 0;
    }

    fn event(&mut self, event: i64, input: i32) -> Option<i32> {
        Some(match event {
            0 => {
                // A layout may arrive before the first video declaration.
                if self.queued && self.negotiated {
                    self.generation = self.generation.wrapping_add(1);
                    self.queued = false;
                }
                self.negotiated = false;
                self.dirty &= DISPLAY;
                self.reset_limits();
                DISPLAY
            }
            1 => {
                self.negotiated = true;
                1
            }
            2 => {
                self.queued = true;
                self.generation
            }
            3 => {
                self.dirty |= input & 63;
                1
            }
            4 => core::mem::take(&mut self.dirty),
            5 => {
                self.dirty &= !DISPLAY;
                DISPLAY
            }
            6 if input != self.logged => {
                self.logged = input;
                self.reset_limits();
                1
            }
            6 => 0,
            _ => return None,
        })
    }
}

// Maintain a pending boot/session rotation until the rename succeeds. The
// writer checks for a stale file only on its first attempt in a new root.
fn writer(state: &mut [i32], flags: i32, generation: i32) -> Option<i32> {
    let [done, boot] = state.first_chunk_mut::<2>()?;
    if flags == 8 {
        *done = generation;
        *boot = 1;
        return Some(1);
    }
    if flags & 1 != 0 {
        *boot = 0;
    }
    if *boot == 0 {
        if flags & 4 == 0 {
            return Some(3);
        }
        *boot = if flags & 16 != 0 { 2 } else { 1 };
    }
    Some(if *boot == 2 || generation != *done {
        2
    } else if flags & 2 != 0 {
        0
    } else {
        1
    })
}

#[inline(never)]
pub(super) fn dispatch(op: i32, state: &mut [i32], event: i64, input: i64) -> Option<i32> {
    if op == 199 {
        return writer(state, event as i32, input as i32);
    }
    let (meta, data) = state.split_first_chunk_mut::<INPUT>()?;
    let (header, codes) = meta.split_first_chunk_mut::<8>()?;
    let [valid, side, compact, layout] = codes.first_chunk_mut::<4>()?;
    let mut journal = Journal::get(&mut header.iter())?;
    if !(7..=9).contains(&event) {
        let status = match event {
            10 => return Some(next(side)),
            11 | 12 => {
                journal.negotiated = true;
                let changed = journal.event(6, input as i32)?;
                if changed == 1 {
                    *valid = 0;
                }
                (changed << 6) | if event == 12 { journal.event(4, 0)? } else { 0 }
            }
            _ => {
                let status = journal.event(event, input as i32)?;
                match event {
                    0 => *valid = 0,
                    6 if status == 1 => *valid = 0,
                    // An identical replacement must repopulate both lines.
                    5 => *valid &= !VALID_LAYOUT,
                    _ => {}
                }
                status
            }
        };
        journal.put(&mut header.iter_mut())?;
        return Some(status);
    }
    let data: &mut [i32; WORDS - INPUT] = data.try_into().ok()?;
    let (row, old) = data.split_first_chunk_mut::<31>()?;
    let (display, wide) = old.split_first_chunk_mut::<31>()?;
    let result = match event {
        7 => {
            if allow(
                &mut journal.layout,
                *valid & VALID_LAYOUT != 0 && row == display,
            ) == 0
            {
                return Some(0);
            }
            *display = *row;
            *valid |= VALID_LAYOUT;
            next(layout);
            1
        }
        8 => {
            if row[4] <= 0 || row[5] <= 0 || allow(&mut journal.compact, false) == 0 {
                return Some(0);
            }
            let seq = next(compact);
            // usable, margins, registered, measured, prior, density
            *row.first_chunk_mut::<13>()? = [
                seq,
                row[4],
                row[5],
                row[2],
                row[3],
                row[13],
                row[14],
                row[15].max(0),
                row[16].max(0),
                row[17],
                row[18],
                row[6],
                row[7],
            ];
            1
        }
        9 => {
            let last = wide.first_chunk_mut::<9>()?;
            let event = [
                i32::from(row[8] & 2 != 0),
                row[0],
                row[1],
                row[2],
                row[3],
                row[9],
                row[10],
                row[11],
                row[12],
            ];
            if row[9] == 0
                || allow(
                    &mut journal.wide,
                    *valid & VALID_WIDE != 0 && *last == event,
                ) == 0
            {
                return Some(0);
            }
            *last = event;
            *valid |= VALID_WIDE;
            *row.first_chunk_mut::<9>()? = event;
            1
        }
        _ => return None,
    };
    journal.put(&mut header.iter_mut())?;
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_a_negotiated_and_queued_session_advances_the_rotation() {
        let mut row = [0; WORDS];
        let mut run = |event, arg| dispatch(198, &mut row, event, arg).unwrap();
        assert_eq!(run(2, 0), 0);
        run(3, 63);
        assert_eq!(run(0, 0), DISPLAY);
        assert_eq!(run(4, 0), DISPLAY);
        assert_eq!(run(4, 0), 0);
        assert_eq!(run(2, 0), 0);
        run(1, 0);
        run(0, 0);
        assert_eq!(run(2, 0), 1);
        for i in 0..16 {
            row[INPUT] = i;
            assert_eq!(dispatch(198, &mut row, 7, 0), Some(1));
            assert_eq!(dispatch(198, &mut row, 7, 0), Some(0));
        }
        row[INPUT] = 53;
        assert_eq!(dispatch(198, &mut row, 7, 0), Some(0));
        row[INPUT + 9] = 1920;
        assert_eq!(dispatch(198, &mut row, 9, 0), Some(1));
        assert_eq!(dispatch(198, &mut row, 6, 1), Some(1));
        assert_eq!(dispatch(198, &mut row, 7, 0), Some(1));
        assert_eq!(dispatch(198, &mut row, 7, 0), Some(0));
        assert_eq!(dispatch(198, &mut row, 5, 0), Some(DISPLAY));
        assert_eq!(dispatch(198, &mut row, 7, 0), Some(1));
        assert_eq!(row[11], 18);
    }

    #[test]
    fn pointer_updates_require_only_the_header_and_replay_exactly_once() {
        let mut j = [0; INPUT];
        assert_eq!(dispatch(198, &mut j, 3, 63), Some(1));
        assert_eq!(dispatch(198, &mut j, 11, 4), Some(64));
        assert_eq!(dispatch(198, &mut j, 12, 4), Some(63));
        assert_eq!(dispatch(198, &mut j, 12, 4), Some(0));
        assert_eq!(dispatch(198, &mut j, 12, 5), Some(64));
        assert_eq!(dispatch(198, &mut j, 7, 0), None);
    }

    #[test]
    fn exact_wide_tuple_and_bounds() {
        let mut row = [0; WORDS];
        for (dpi, want) in [(0, 1), (0, 0), (197, 1), (197, 0)] {
            row[INPUT..INPUT + 13]
                .copy_from_slice(&[1280, 720, 0, 0, 1, 0, 0, 0, 2, 1920, 1080, dpi, 250]);
            assert_eq!(dispatch(198, &mut row, 9, 0), Some(want));
            if want == 1 {
                assert_eq!(
                    &row[INPUT..INPUT + 9],
                    &[1, 1280, 720, 0, 0, 1920, 1080, dpi, 250]
                );
            }
        }
        assert_eq!(dispatch(198, &mut row[..82], 7, 0), None);
        assert_eq!(dispatch(198, &mut row, 8, 0), Some(0));
    }

    #[test]
    fn failed_writes_do_not_consume_rotation() {
        let mut row = [0; 2];
        for (facts, gen, action) in [
            (1, 0, 3),
            (4 | 16, 0, 2),
            (0, 0, 2),
            (8, 0, 1),
            (2, 0, 0),
            (2, 1, 2),
            (2, 1, 2),
            (8, 1, 1),
            (2, 1, 0),
            (0, 1, 1),
            (1, 1, 3),
            (4, 1, 1),
        ] {
            assert_eq!(writer(&mut row, facts, gen), Some(action));
        }
    }
}
