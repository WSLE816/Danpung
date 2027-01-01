// SPDX-License-Identifier: GPL-3.0-or-later
//! Per-receiver AA statistics. Only numeric observations cross JNI. The
//! caller serializes the record, then writes log lines outside its lock.
use d_kitkat_rt::{record, words::Record};

const VERSION: i32 = 20;
const INIT: i32 = 21;
const START: i32 = 22;
const STATUS: i32 = 23;
const PACKET: i32 = 24;
const LEGACY: i32 = 25;
const PROTO_LINE: i32 = 1;
const INIT_LINE: i32 = 2;
const SUMMARY: i32 = 4;
const START_LINE: i32 = 8;
const MAX: i32 = 99_999_999;

record!(Counts {
    sid: i32,
    states: i32,
    positions: i32,
    lane_states: i32,
    lanes: i32,
    steps: i32,
    destinations: i32,
    positions_to: i32,
    turns: i32,
    distances: i32,
    statuses: i32,
    last: i32
});
record!(Session {
    proto: [i32; 2],
    init: [i32; 6],
    version_seen: bool,
    init_seen: bool,
    version_logged: bool,
    init_logged: bool,
    version_generation: i32,
    init_generation: i32,
    counts: Counts,
    open: bool,
    dirty: bool,
    logged: bool,
    at: i64
});

fn inc(field: &mut i32) {
    *field = field.saturating_add(1).min(MAX);
}
fn small(v: i32) -> i32 {
    v.clamp(-1, 255)
}
fn wide(v: i32) -> i32 {
    v.clamp(-1, 65535)
}

impl Session {
    fn packet(&mut self, args: &[i32; 8], lanes: &[i32]) -> Option<bool> {
        let [event, kind, steps, destinations, len, ..] = *args;
        match event {
            0x70 | 0x74 => self.open = true,
            0x73 => {
                self.open = false;
                return Some(true);
            }
            0x72 if kind != 0 => {
                self.dirty = true;
                let c = &mut self.counts;
                if kind == 0x8006 {
                    inc(&mut c.states);
                    let most = lanes
                        .get(..len as usize)?
                        .iter()
                        .copied()
                        .max()
                        .unwrap_or(0);
                    if most > 0 {
                        inc(&mut c.lane_states);
                    }
                    c.lanes = c.lanes.max(wide(most));
                    c.steps = c.steps.max(wide(steps));
                    c.destinations = c.destinations.max(wide(destinations));
                } else {
                    inc(&mut c.positions);
                    c.positions_to = c.positions_to.max(wide(destinations));
                }
            }
            _ => {}
        }
        Some(false)
    }

    fn headers(&mut self, generation: i32, mut lines: i32) -> i32 {
        if self.version_seen
            && (lines & PROTO_LINE != 0
                || lines & SUMMARY != 0
                    && (!self.version_logged || self.version_generation != generation))
        {
            self.version_generation = generation;
            self.version_logged = true;
            lines |= PROTO_LINE;
        }
        if self.init_seen
            && (lines & INIT_LINE != 0
                || lines & SUMMARY != 0
                    && (!self.init_logged || self.init_generation != generation))
        {
            self.init_generation = generation;
            self.init_logged = true;
            lines |= INIT_LINE;
        }
        lines
    }

    fn event(
        &mut self,
        op: i32,
        args: &[i32; 8],
        lanes: &[i32],
        now: i64,
        enabled: bool,
    ) -> Option<i32> {
        match op {
            VERSION => {
                self.proto = [wide(args[0]), wide(args[1])];
                self.version_seen = true;
                return Some(if enabled { PROTO_LINE } else { 0 });
            }
            INIT => {
                self.init = [
                    small(args[0]),
                    wide(args[1]),
                    small(args[2]),
                    wide(args[3]),
                    wide(args[4]),
                    small(args[5]),
                ];
                self.init_seen = true;
                return Some(if enabled { INIT_LINE } else { 0 });
            }
            START => {
                return Some(if !enabled {
                    0
                } else if self.dirty {
                    SUMMARY | START_LINE
                } else {
                    START_LINE
                })
            }
            _ if !enabled => return Some(0),
            STATUS => {
                inc(&mut self.counts.statuses);
                self.counts.last = small(args[0]);
                self.dirty = true;
            }
            PACKET => {
                if !self.packet(args, lanes)? {
                    return Some(0);
                }
            }
            LEGACY => {
                if self.open {
                    return Some(0);
                }
                if args[0] != 0 {
                    inc(&mut self.counts.distances)
                } else {
                    inc(&mut self.counts.turns)
                }
                self.dirty = true;
            }
            _ => return None,
        }
        if !self.dirty || self.logged && (0..10_000).contains(&now.saturating_sub(self.at)) {
            return Some(0);
        }
        self.dirty = false;
        self.logged = true;
        self.at = now;
        Some(SUMMARY)
    }
    fn start(&mut self) {
        let sid = if self.counts.sid >= MAX {
            1
        } else {
            self.counts.sid.saturating_add(1)
        };
        self.counts = Counts {
            sid,
            last: -1,
            ..Counts::default()
        };
        self.open = false;
        self.dirty = false;
        self.logged = false;
    }
}

// [0..8) raw arguments, [8..29) emitted numeric fields, [29..64)
// opaque state and up to 64 per-step lane counts at the end.
#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, gen: i64) -> Option<i32> {
    let (header, lanes) = v.split_at_mut_checked(64)?;
    let (args, rest) = header.split_first_chunk_mut::<8>()?;
    let (out, state) = rest.split_at_mut_checked(21)?;
    let mut session = Session::get(&mut state.iter())?;
    if session.counts.sid == 0 && session.counts.statuses == 0 {
        session.counts.last = -1;
    }
    let plan = session.event(op, args, lanes, now, args[7] != 0)?;
    let lines = session.headers(gen as i32, plan);
    if lines != 0 {
        let mut dump = out.iter_mut();
        session.proto.put(&mut dump)?;
        session.init.put(&mut dump)?;
        session.counts.put(&mut dump)?;
    }
    if op == START {
        session.start();
        *out.last_mut()? = session.counts.sid;
    }
    session.put(&mut state.iter_mut())?;
    Some(lines)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_collect_raw_counts_and_flush_a_previous_dirty_session_before_start() {
        let mut s = [0; 128];
        s[0] = 90000;
        s[1] = -6;
        assert_eq!(dispatch(VERSION, &mut s, 0, 0), Some(0));
        assert_eq!(dispatch(INIT, &mut s, 0, 0), Some(0));
        s[7] = 1;
        assert_eq!(dispatch(START, &mut s, 1, 0), Some(8));
        assert_eq!(s[28], 1);
        s[0] = 0x70;
        assert_eq!(dispatch(PACKET, &mut s, 2, 0), Some(0));
        s[0] = 0;
        assert_eq!(dispatch(LEGACY, &mut s, 3, 0), Some(0));
        s[..5].copy_from_slice(&[0x72, 0x8006, 3, 4, 3]);
        s[64..67].copy_from_slice(&[0, 7, 1]);
        assert_eq!(dispatch(PACKET, &mut s, 4, 0), Some(0));
        s[0] = 0x73;
        assert_eq!(dispatch(PACKET, &mut s, 5, 0), Some(7));
        assert_eq!(&s[8..12], &[65535, -1, 255, -1]);
        assert_eq!(&s[16..28], &[1, 1, 0, 1, 7, 3, 4, 0, 0, 0, 0, -1]);
        s[0] = 1;
        assert_eq!(dispatch(LEGACY, &mut s, 10004, 0), Some(0));
        assert_eq!(dispatch(STATUS, &mut s, 10005, 0), Some(4));
        assert_eq!(&s[25..28], &[1, 1, 1]);
        assert_eq!(dispatch(STATUS, &mut s, 10006, 1), Some(0));
        assert_eq!(dispatch(START, &mut s, 10006, 1), Some(15));
        assert_eq!(&s[26..29], &[2, 1, 2]);
        assert_eq!(dispatch(LEGACY, &mut s, 10007, 1), Some(4));
        assert_eq!(&s[16..28], &[2, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, -1]);
        assert_eq!(dispatch(STATUS, &mut s, 1, 1), Some(4));
    }
    #[test]
    fn reject_short_or_inconsistent_frame_without_mutating_counters() {
        let mut s = [0; 128];
        s[7] = 1;
        assert_eq!(dispatch(START, &mut s[..58], 1, 0), None);
        s[..5].copy_from_slice(&[0x72, 0x8006, 3, 4, 65]);
        let before = s;
        assert_eq!(dispatch(PACKET, &mut s, 4, 0), None);
        assert_eq!(s, before);
    }
}
