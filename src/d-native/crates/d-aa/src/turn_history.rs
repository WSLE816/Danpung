// SPDX-License-Identifier: GPL-3.0-or-later
//! Legacy and rich AA callbacks may describe two different turns. Keep
//! four alternatives per Java owner. Only Java knows the road strings and
//! the receiver, and acknowledges a replay after the OEM method returns.
use d_kitkat_rt::{record, words::Record};

const TURN: i32 = 60;
const DISTANCE: i32 = 61;
const OWNER: i32 = 62;
const RICH: i32 = 63;
const RICH_END: i32 = 64;
const COMMIT: i32 = 65;
const REPLAYED: i32 = 66;
const FAILURE: i32 = 67;
const RESET: i32 = 68;
const REPORT: i32 = 69;

const DUMP: i32 = 0x21;
const LANES: i32 = 0x22;
const LEGACY: i32 = b'L' as i32;
const NATIVE: i32 = b'N' as i32;
const STATE: i32 = b'S' as i32;
const POSITION: i32 = b'P' as i32;
const FRESH: i64 = 3000;
const FLIP_WINDOW: i64 = 10_000;
const PAIR: i64 = 200;
const ATTR: i64 = 5000;
const HEADER: usize = 24;
type Effect = [i32; HEADER];

fn signature(event: i32, side: i32) -> i32 {
    0x7e00_0000 | ((event & 0xff) << 8) | (side & 0xff)
}
record!(Entry {
    signature: i32,
    event: i32,
    side: i32,
    angle: i32,
    number: i32,
    source: i32,
    seen: i64,
    meters: i32,
    fraction: i32,
    unit: i32,
    measured: bool,
    distance_at: i64
});
impl Entry {
    fn fresh(&self, now: i64) -> bool {
        self.signature != 0 && now.saturating_sub(self.seen) <= FRESH
    }
    fn range(&self) -> i32 {
        if self.meters < 0 {
            i32::MAX
        } else {
            self.meters
        }
    }
    fn minor(&self) -> bool {
        matches!(self.event, 0 | 2 | 14)
    }
    fn arrow(&self) -> i32 {
        let (l, r) = match self.event {
            4 | 11..=13 => (7, 3),
            3 | 7..=10 => (8, 2),
            5 => (6, 4),
            6 => return 5,
            14 => return 1,
            _ => return 0,
        };
        match self.side {
            1 => l,
            2 => r,
            _ => 0,
        }
    }
    fn replay(&self, slot: usize, out: &mut Effect) {
        out[11] = (slot as i32).wrapping_add(1);
        out[12] = i32::from(self.measured);
        out[13] = self.side;
        out[14] = self.event;
        out[15] = self.angle;
        out[16] = self.number;
        out[17] = self.meters;
        out[18] = self.fraction;
        out[19] = self.unit;
        out[20] = self.signature;
    }
}
record!(Counts {
    native: i32,
    legacy: i32,
    flips: i32,
    drops: i32,
    replays: i32,
    paired: i32,
    continued: i32,
    alone: i32,
    armed_ms: i64
});
record!(History {
    table: [Entry; 4],
    counters: Counts,
    armed: bool,
    armed_at: i64,
    slot: i32,
    flipped: bool,
    last_flip: i64,
    last_pass: i64,
    burst: i32,
    burst_at: i64,
    turn_left: bool,
    distance_left: bool,
    latest_native: i32,
    lane_owner: i32,
    last_turn: i32,
    turn_at: i64,
    sequence: i32
});

fn count(value: &mut i32) {
    *value = value.wrapping_add(1)
}
impl History {
    fn find(&self, id: i32) -> Option<usize> {
        if id == 0 {
            None
        } else {
            self.table.iter().position(|e| e.signature == id)
        }
    }
    fn select(&self) -> usize {
        self.table
            .iter()
            .position(|e| e.signature == 0)
            .or_else(|| {
                self.table
                    .iter()
                    .enumerate()
                    .min_by_key(|(_, e)| e.seen)
                    .map(|(i, _)| i)
            })
            .unwrap_or(0)
    }
    fn lookup(&self, sig: i32) -> Option<&Entry> {
        self.table.get(self.find(sig)?)
    }
    fn choose(&self, now: i64) -> Option<(usize, &Entry)> {
        let mut latest = None::<(usize, &Entry)>;
        let mut second = None::<(usize, &Entry)>;
        for item in self.table.iter().enumerate().filter(|(_, e)| e.fresh(now)) {
            if latest.is_none_or(|(_, e)| item.1.seen > e.seen) {
                second = latest;
                latest = Some(item)
            } else if second.is_none_or(|(_, e)| item.1.seen > e.seen) {
                second = Some(item)
            }
        }
        let a = latest?;
        let Some(b) = second else { return Some(a) };
        let (near, far) = if a.1.range() <= b.1.range() {
            (a, b)
        } else {
            (b, a)
        };
        Some(if far.1.minor() && !near.1.minor() {
            near
        } else {
            far
        })
    }
    fn owner(&self, now: i64) -> Option<&Entry> {
        if !self.armed {
            return self.lookup(self.slot).filter(|e| e.fresh(now));
        }
        self.lookup(self.lane_owner)
            .filter(|e| e.fresh(now))
            .or_else(|| {
                self.table
                    .iter()
                    .filter(|e| e.fresh(now))
                    .min_by_key(|e| (e.arrow() == 0, e.range()))
            })
    }
    fn burst(&mut self, tag: i32, now: i64) {
        self.burst = tag;
        self.burst_at = now;
        self.turn_left = tag == STATE;
        self.distance_left = tag != 0;
    }
    fn elapsed(&self, now: i64) -> i64 {
        if self.armed {
            self.counters
                .armed_ms
                .wrapping_add(now.saturating_sub(self.armed_at))
        } else {
            self.counters.armed_ms
        }
    }
    fn disarm(&mut self, now: i64) {
        self.counters.armed_ms = self.elapsed(now);
        self.armed = false;
        self.flipped = false;
    }
    fn flip(&mut self, to: Entry, now: i64, out: &mut Effect) {
        count(&mut self.counters.flips);
        out[5] = self.slot;
        if let Some(prev) = self.lookup(self.slot) {
            out[6] = prev.source;
            out[7] = prev.range().min(to.range());
            out[8] = prev.meters.max(to.meters);
        } else {
            out[6] = b'?' as i32;
            out[7] = -1;
            out[8] = -1;
        }
        if !self.armed && self.flipped && now.saturating_sub(self.last_flip) <= FLIP_WINDOW {
            self.armed = true;
            self.armed_at = now;
            out[10] = 1;
        }
        self.flipped = true;
        self.last_flip = now;
    }
    fn decide(&mut self, id: i32, now: i64, current: bool, out: &mut Effect) {
        let mut pass = true;
        if !current && self.armed && id != 0 {
            let note = if now.saturating_sub(self.last_flip) > 30_000 {
                2
            } else if self.last_pass != 0 && now.saturating_sub(self.last_pass) > 5000 {
                3
            } else if let Some((index, e)) = self.choose(now) {
                if e.signature != id {
                    pass = false;
                    if self.slot != e.signature {
                        e.replay(index, out)
                    }
                    count(&mut self.counters.drops);
                }
                0
            } else {
                4
            };
            if note != 0 {
                out[10] = note;
                self.disarm(now)
            }
        }
        out[0] = i32::from(pass);
        out[1] = id;
        out[9] = i32::from(self.armed);
    }
    fn turn(&mut self, input: &[i32; 6], now: i64, out: &mut Effect) -> Option<()> {
        let [ev, side, angle, number, current, tag] = *input;
        if ev >= 0x20 {
            if ev == DUMP && matches!(tag, STATE | POSITION) {
                self.burst(tag, now)
            }
            if ev == LANES {
                if self.burst != 0 && self.latest_native != 0 {
                    self.lane_owner = self.latest_native
                }
                self.burst(0, now);
            }
            out[0] = if ev == DUMP { 2 } else { 3 };
            return Some(());
        }
        let source = if self.burst != 0 && self.turn_left {
            self.turn_left = false;
            NATIVE
        } else {
            LEGACY
        };
        let id = signature(ev, side);
        self.last_turn = id;
        self.turn_at = now;
        let existing = self.find(id);
        let index = existing.unwrap_or_else(|| self.select());
        let target = self.table.get_mut(index)?;
        let flip = self.slot != 0
            && id != self.slot
            && existing.is_some()
            && now.saturating_sub(target.seen) <= FLIP_WINDOW;
        if existing.is_none() {
            *target = Entry {
                signature: id,
                meters: -1,
                ..Entry::default()
            }
        }
        target.event = ev;
        target.side = side;
        target.angle = angle;
        target.number = number;
        target.seen = now;
        target.source = source;
        let entry = *target;
        if source == NATIVE {
            self.latest_native = id;
            count(&mut self.counters.native)
        } else {
            count(&mut self.counters.legacy)
        }
        if flip {
            self.flip(entry, now, out)
        }
        out[2] = (index as i32).wrapping_add(1);
        out[4] = source;
        self.decide(id, now, current != 0, out);
        Some(())
    }

    fn closest(&self, meters: i32, now: i64) -> Option<(usize, i32)> {
        let mut best = None::<(usize, i32, i64)>;
        for (index, e) in self.table.iter().enumerate() {
            if !e.measured || now.saturating_sub(e.seen) > ATTR {
                continue;
            }
            let diff = e.meters.wrapping_sub(meters);
            // diff <= 30 + elapsed/20, including Java's truncation
            // toward zero on a reversed clock. No EABI 64-bit divide.
            let threshold = i64::from(diff)
                .wrapping_sub(30)
                .wrapping_mul(20)
                .wrapping_sub(if diff <= 30 { 19 } else { 0 });
            if diff < -30 || now.saturating_sub(e.distance_at) < threshold {
                continue;
            }
            if best.is_none_or(|(_, d, t)| {
                diff.unsigned_abs() < d.unsigned_abs()
                    || diff.unsigned_abs() == d.unsigned_abs() && e.seen > t
            }) {
                best = Some((index, diff, e.seen))
            }
        }
        best.map(|(i, d, _)| (i, d))
    }
    fn distance(&mut self, input: &[i32; 6], now: i64, out: &mut Effect) {
        let [meters, fraction, unit, _, current, _] = *input;
        out[4] = if self.burst != 0 && self.distance_left {
            self.distance_left = false;
            NATIVE
        } else {
            LEGACY
        };
        let pair = self.last_turn != 0 && (0..=PAIR).contains(&now.saturating_sub(self.turn_at));
        let found = if pair {
            self.find(self.last_turn).map(|index| (index, 0))
        } else {
            self.closest(meters, now)
        };
        self.last_turn = 0;
        let mut id = 0;
        if let Some((index, d)) = found {
            if let Some(e) = self.table.get_mut(index) {
                id = e.signature;
                if pair {
                    count(&mut self.counters.paired);
                    out[21] = if e.measured && meters > e.meters.wrapping_add(50) {
                        2
                    } else {
                        1
                    };
                } else {
                    count(&mut self.counters.continued);
                    out[21] = 3;
                    out[22] = d;
                }
                e.meters = meters;
                e.fraction = fraction;
                e.unit = unit;
                e.measured = true;
                e.seen = now;
                e.distance_at = now;
            }
        } else {
            count(&mut self.counters.alone)
        }
        self.decide(id, now, current != 0, out)
    }
}

#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    let (out, mem) = v.split_first_chunk_mut::<HEADER>()?;
    let mut state = History::get(&mut mem.iter())?;
    let result = match op {
        TURN | DISTANCE => {
            let input = *out.first_chunk::<6>()?;
            *out = [0; HEADER];
            if now.saturating_sub(state.burst_at) > 1000 {
                state.burst(0, now)
            }
            out[3] = if state.burst != 0 {
                state.burst
            } else {
                b'-' as i32
            };
            if op == TURN {
                state.turn(&input, now, out)?
            } else {
                state.distance(&input, now, out)
            }
            // Index the primary callback under the same lock as source
            // selection, before a replay can synchronously enter Java again.
            if out[0] <= 1 {
                count(&mut state.sequence);
                out[23] = state.sequence;
            }
            1
        }
        OWNER => {
            let Some(e) = state.owner(now) else {
                return Some(0);
            };
            out[0] = if matches!(e.side, 1 | 2) { e.side } else { 0 };
            out[1] = e.arrow();
            out[2] = e.meters;
            return Some(1);
        }
        RICH => {
            let id = signature(out[0], out[1]);
            if state.slot != id || out[0] != out[2] || out[1] != out[3] || state.find(id).is_none()
            {
                return Some(0);
            }
            state.last_turn = id;
            state.turn_at = now;
            state.burst(POSITION, now);
            1
        }
        RICH_END => {
            state.burst(0, now);
            1
        }
        COMMIT => {
            state.last_pass = now;
            if aux != 0 {
                let id = signature(out[0], out[1]);
                if aux == 1 || state.find(id).is_some() {
                    state.slot = id
                }
            }
            1
        }
        REPLAYED => {
            state.slot = aux as i32;
            count(&mut state.counters.replays);
            1
        }
        FAILURE | RESET => {
            let was = state.armed;
            state.disarm(now);
            if op == RESET {
                state = History {
                    counters: state.counters,
                    sequence: state.sequence,
                    ..History::default()
                }
            }
            i32::from(was)
        }
        REPORT => {
            let counts = Counts {
                armed_ms: state.elapsed(now),
                ..state.counters
            };
            counts.put(&mut out.iter_mut())?;
            out[10] = i32::from(state.armed);
            return Some(1);
        }
        _ => return None,
    };
    state.put(&mut mem.iter_mut())?;
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn turn(s: &mut History, ev: i32, side: i32, now: i64) -> Effect {
        let mut out = [0; HEADER];
        assert!(s.turn(&[ev, side, 0, 0, 0, 0], now, &mut out).is_some());
        out
    }
    fn dist(s: &mut History, m: i32, t: i64) -> Effect {
        let mut out = [0; HEADER];
        s.distance(&[m, 0, 0, 0, 0, 0], t, &mut out);
        out
    }
    #[test]
    fn distance_pair_and_continuity_use_independent_windows() {
        let mut s = History::default();
        turn(&mut s, 4, 1, 1000);
        assert_eq!(dist(&mut s, 200, 1200)[21], 1);
        assert_eq!(dist(&mut s, 159, 1419)[21], 0);
        assert_eq!(dist(&mut s, 159, 1420)[21], 3);
        turn(&mut s, 4, 1, 1600);
        assert_eq!(dist(&mut s, 210, 1800)[21], 2);
        assert_eq!(dist(&mut s, 240, 2001)[21], 3);
        assert_eq!(dist(&mut s, 271, 2002)[21], 0);
    }
    #[test]
    fn the_near_minor_turn_does_not_replace_the_main() {
        let mut s = History::default();
        for (event, meters, at) in [(4, 400, 1000), (14, 40, 1200), (4, 390, 1400)] {
            s.slot = turn(&mut s, event, 1, at)[1];
            dist(&mut s, meters, at);
        }
        let a = turn(&mut s, 14, 1, 1600);
        assert!(s.armed);
        assert_eq!(a[0], 0);
        assert_eq!(a[11], 0);
        assert_eq!(s.counters.flips, 2);
        let mut now = [0; HEADER];
        s.decide(signature(14, 1), 1600, true, &mut now);
        assert_eq!(now[0], 1);
    }
    #[test]
    fn state_is_per_receiver_and_a_reset_releases_the_legacy_slot() {
        let mut v = [0; 112];
        v[0] = 4;
        v[1] = 2;
        assert_eq!(dispatch(TURN, &mut v, 1000, 0), Some(1));
        v[0] = 4;
        v[1] = 2;
        assert_eq!(dispatch(COMMIT, &mut v, 1000, 1), Some(1));
        assert_eq!(dispatch(OWNER, &mut v, 4000, 0), Some(1));
        assert_eq!(v[0], 2);
        assert_eq!(v[1], 3);
        assert_eq!(dispatch(OWNER, &mut [0; 112], 1000, 0), Some(0));
        assert_eq!(dispatch(RESET, &mut v, 2000, 0), Some(0));
        assert_eq!(dispatch(OWNER, &mut v, 2000, 0), Some(0));
    }
}
