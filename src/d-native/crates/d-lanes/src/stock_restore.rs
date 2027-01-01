// SPDX-License-Identifier: GPL-3.0-or-later
//! Stock cluster handoff. OEM objects and cached message payloads remain in
//! Navi. An idle message after the last cached turn permanently invalidates
//! that turn, even if the former message counter would have wrapped.
use d_kitkat_rt::{numeric_fields, numeric_line::Line, record, words::Record};

const IDLE: i32 = 8;
const WATCH: i32 = 300;
const SETTLE: i32 = 150;
const ARM_TICKS: i32 = 20;
const STALE_MS: i64 = 300_000;

record!(Watch {
    watching: bool,
    restore_at: i64,
    observed: bool,
    seen: bool,
    ticks: i32,
    compass: bool,
    why: i32,
    sequence: i32,
    heading: i32,
    cached_at: i64,
    idle_after: bool,
    ended: bool,
    newer_live: bool,
});

// Ordered OEM output slots. Only the arrays requested here are retained by ART/Dalvik.
// The JNI header contains lengths and numeric fields, never text or turn-list contents.
const INTS: i32 = 16;
const STRINGS: i32 = 32;
const BYTES: i32 = 64;
const CLEAR: i32 = 128;
const PRIMARY: i32 = 1 << 7;
const REMAIN: i32 = 1 << 5;

impl Watch {
    fn snapshot(&mut self, action: i64, now: i64, io: &mut [i32; 9]) -> i32 {
        let [kind, n, strings, bytes, symbol, heading, ..] = *io;
        let (slot, fields) = match (action, kind) {
            (12, 0x64) if strings == 1 => (0, STRINGS),
            (12, 0x65) if n >= 0 || strings == 1 => (1, INTS | STRINGS),
            (12, 2) if n >= 0 => (2, INTS),
            (12, 3) if n >= 0 => (3, INTS),
            (13, 0x17ea) if n >= 9 => (4, INTS),
            (13, 0x17e6) => (5, if n >= 4 { INTS } else { CLEAR }),
            (12, 0x66) | (14, 0xf2) if bytes == 1 => (6, BYTES),
            (12, 0) if n >= 8 => {
                self.cached_at = now;
                self.idle_after = false;
                if symbol == IDLE {
                    self.heading = heading;
                }
                io[8] = 1;
                (7, INTS)
            }
            _ => return 0,
        };
        fields | slot
    }

    fn arm(&mut self, seen: bool) {
        self.observed = true;
        if !self.watching {
            self.watching = true;
            self.ticks = ARM_TICKS;
            self.seen = false;
        }
        self.seen |= seen;
    }
    fn finish(&mut self, now: i64, why: i32) {
        self.ended = true;
        self.newer_live = false;
        self.restore_at = now.saturating_add(i64::from(SETTLE));
        self.why = why;
    }
    fn delay(&self, now: i64) -> i32 {
        if self.restore_at == 0 {
            return -1;
        }
        self.restore_at
            .saturating_sub(now)
            .clamp(0, i64::from(i32::MAX)) as i32
    }
    // All events except DUE and PLAN return a delay, -1 for no schedule.
    fn event(&mut self, event: i64, now: i64, io: &mut [i32; 9]) -> i32 {
        // Invalidate a pending writer even if this callback races a blocking OEM call.
        io[8] = i32::from(matches!(event, 2..=6 | 9..=10) || (event == 8 && io[0] != 0));
        match event {
            12..=14 => return self.snapshot(event, now, io),
            15 => {
                *io = [IDLE, 0, self.heading, 0, 0, 0, 15, 0, 0];
                return 1;
            }
            2 => {
                // LIVE
                self.newer_live = self.ended;
                self.idle_after |= matches!(io[0], IDLE | 0);
            }
            3 => {
                // INVALIDATE
                self.heading = 0;
                self.compass = false;
                self.restore_at = 0;
                self.newer_live = self.ended;
            }
            4 => {
                // SOUND_OFF
                self.compass = false;
                self.arm(false);
                self.restore_at = 0;
                return WATCH;
            }
            5 if self.observed || self.watching => {
                // SOUND_ON
                self.finish(now, 1);
                return SETTLE;
            }
            6 => {
                // SEEN
                let ongoing = self.watching;
                self.arm(true);
                if !ongoing {
                    return WATCH;
                }
            }
            7 => {
                // DUE
                if self.restore_at != 0 && now >= self.restore_at {
                    self.restore_at = 0;
                    return 1;
                }
                return 0;
            }
            8 if self.watching => {
                // WATCH_SAMPLE
                if io[0] != 0 {
                    self.seen = true;
                    return WATCH;
                }
                if self.seen {
                    self.watching = false;
                    self.seen = false;
                    if self.restore_at == 0 {
                        self.finish(now, 2);
                    }
                } else {
                    self.ticks = self.ticks.saturating_sub(1);
                    if self.ticks > 0 {
                        return WATCH;
                    }
                    self.watching = false;
                }
                return self.delay(now);
            }
            8 if io[1] == 0 => return self.delay(now),
            9 => {
                // FINISHING
                self.compass = true;
                self.restore_at = now.saturating_add(i64::from(SETTLE));
                return SETTLE;
            }
            10 => {
                self.arm(true);
                return WATCH;
            }
            11 => {
                // PLAN. Decide while holding the same lock as the cache snapshot.
                let compass = self.compass || io[1] != 0;
                let age = if io[2] == 0 {
                    -1
                } else {
                    now.saturating_sub(self.cached_at)
                };
                let fresh = !compass && !self.idle_after && (0..=STALE_MS).contains(&age);
                let mode = if self.newer_live {
                    0
                } else if io[2] != 0 && (io[0] == IDLE || fresh) {
                    1
                } else {
                    2
                };
                self.sequence = if self.sequence >= 99_999_999 {
                    1
                } else {
                    self.sequence.saturating_add(1)
                };
                // A settled restore consumes the end edge. Otherwise a due
                // SOUND_ON followed by SAMPLE(false) in this same tick arms
                // another write, possibly over a newer screen.
                self.compass = false;
                self.observed = false;
                self.watching = false;
                self.seen = false;
                self.restore_at = 0;
                self.ticks = 0;
                let mut mask = if compass { PRIMARY | 1 } else { 0xff };
                if mode == 0 {
                    mask &= !PRIMARY;
                }
                if io[3] == 0 && io[4] != 0 {
                    mask &= !REMAIN;
                }
                *io = [
                    mode,
                    i32::from(compass),
                    self.heading,
                    self.sequence,
                    self.why,
                    if age < 0 {
                        -1
                    } else {
                        (age.min(86_400_000) as i32) / 1000
                    },
                    if compass && mode != 1 { -1 } else { io[0] },
                    mask,
                    0,
                ];
                return 1;
            }
            _ => {}
        }
        -1
    }
}

pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, event: i64) -> Option<i32> {
    if op == 162 {
        let (header, out) = data.split_at_mut_checked(30)?;
        let &[seq, why, tbt, kind, heading, frames, age, ..] = &*header else {
            return None;
        };
        let mut bytes = [0u8; 180];
        let mut line = Line(&mut bytes, 0);
        numeric_fields!(line,"stockrestore v=1 seq="=>seq," why="=>why," tbt="=>tbt,
          " type="=>kind.clamp(-1,255)," head="=>(heading.saturating_mul(15)/2).clamp(0,359),
          " n="=>frames," age="=>age);
        return line.pack(out);
    }
    let (mem, io) = data.split_at_mut_checked(15)?;
    let mut state = Watch::get(&mut mem.iter())?;
    let result = state.event(event, now, io.try_into().ok()?);
    state.put(&mut mem.iter_mut())?;
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn settle_once_and_respect_later_live_primary() {
        let mut w = Watch::default();
        let mut io = [0; 9];
        assert_eq!(w.event(5, 1, &mut io), -1);
        w.event(12, 1, &mut [0, 8, 0, 0, 23, 0, 0, 0, 0]);
        assert_eq!(w.event(4, 2, &mut io), 300);
        assert_eq!(w.event(6, 3, &mut io), -1);
        assert_eq!(w.event(5, 4, &mut io), 150);
        assert_eq!(w.event(7, 153, &mut io), 0);
        assert_eq!(w.event(7, 154, &mut io), 1);
        assert_eq!(w.event(7, 155, &mut io), 0);
        io[0] = 23;
        io[2] = 1;
        w.event(2, 155, &mut io);
        w.event(11, 156, &mut io);
        assert_eq!(io[0], 0);
    }
    #[test]
    fn settled_sound_on_and_projection_edge_share_one_restore() {
        let mut w = Watch::default();
        let mut io = [0; 9];
        w.event(4, 10, &mut io);
        w.event(6, 11, &mut io);
        assert_eq!(w.event(5, 12, &mut io), 150);
        assert_eq!(w.event(7, 162, &mut io), 1);
        assert_eq!(w.event(11, 162, &mut io), 1);
        io.fill(0);
        assert_eq!(w.event(8, 162, &mut io), -1);
        assert_eq!(w.event(7, 312, &mut io), 0);
        assert_eq!(w.event(5, 350, &mut io), -1);
        assert_eq!(w.event(6, 400, &mut io), 300);
        assert_eq!(w.event(8, 700, &mut io), 150);
    }

    #[test]
    fn restore_slots_validate_input_channels_and_abort_stale_primary() {
        let mut w = Watch::default();
        for (op, kind, n, s, b, expected) in [
            (12, 0x64, -1, 1, 0, STRINGS),
            (12, 0x65, -1, 1, 0, 1 | INTS | STRINGS),
            (12, 0x65, -1, 0, 0, 0),
            (12, 2, -1, 0, 0, 0),
            (12, 2, 0, 0, 0, 2 | INTS),
            (12, 3, 1, 0, 0, 3 | INTS),
            (12, 0x17ea, 9, 0, 0, 0),
            (13, 0x17ea, 8, 0, 0, 0),
            (13, 0x17ea, 9, 0, 0, 4 | INTS),
            (13, 0x17e6, 3, 0, 0, 5 | CLEAR),
            (13, 0x17e6, 4, 0, 0, 5 | INTS),
            (12, 0x66, -1, 0, 1, 6 | BYTES),
            (14, 0xf2, -1, 0, 1, 6 | BYTES),
            (12, 0xf2, -1, 0, 1, 0),
            (12, 0, 7, 0, 0, 0),
            (12, 0, 8, 0, 0, 7 | INTS),
        ] {
            let mut io = [kind, n, s, b, IDLE, 19, 0, 0, 1];
            assert_eq!(w.event(op, 10, &mut io), expected);
            assert_eq!(io[8], i32::from(expected == (7 | INTS)));
        }
        let mut io = [23, 0, 1, 0, 1, 0, 0, 0, 0];
        w.event(11, 11, &mut io);
        assert_eq!(io[7], 0xff & !REMAIN);
        io[1] = 1;
        w.event(11, 12, &mut io);
        assert_eq!((io[0], io[7]), (2, PRIMARY | 1));
        w.event(15, 12, &mut io);
        assert_eq!(io, [IDLE, 0, 19, 0, 0, 0, 15, 0, 0]);
    }
    #[test]
    fn reset_watch_after_six_seconds_and_reject_aged_turns() {
        for (at, kind, expect) in [
            (1, 7, 2),
            (2, 7, 1),
            (300002, 7, 1),
            (300003, 7, 2),
            (300003, 8, 1),
        ] {
            let mut w = Watch::default();
            let mut io = [0; 9];
            w.event(4, 1, &mut io);
            for t in 1..20 {
                assert_eq!(w.event(8, t * 300, &mut io), 300);
            }
            assert_eq!(w.event(8, 6000, &mut io), -1);
            assert!(!w.watching);
            io[0] = kind;
            io[2] = 1;
            w.event(12, 2, &mut [0, 8, 0, 0, kind, 0, 0, 0, 0]);
            w.event(11, at, &mut io);
            assert_eq!(io[0], expect);
        }
    }
}
