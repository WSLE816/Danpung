// SPDX-License-Identifier: GPL-3.0-or-later
//! OEM tunnel edges, replay after a late subscription and the heartbeat of
//! the two independent readers. Times are monotonic milliseconds. An old
//! broadcast cannot create another exit interval.
use d_kitkat_rt::{record, words::Record};

const MAX_SEQ: i32 = 99_999_999;
const DELIVERY_MS: i64 = 5000;
const EXIT_RELAY_MS: i32 = 350;

record!(Source {
    generation: i32,
    seq: i32,
    value: i32,
    epoch: i64,
    at: i64,
    exit: i64,
    requested_epoch: i64,
    requested_seq: i32,
});
record!(Input {
    cycle: i32,
    side: i32,
    path: i32,
    version: i32,
    gen: i32,
    seq: i32,
    value: i32,
    epoch: i64,
    at: i64,
});

impl Source {
    fn reset(&mut self, generation: i32, now: i64) {
        *self = Self {
            generation,
            epoch: now,
            value: -1,
            at: -1,
            exit: -1,
            requested_seq: -1,
            ..Self::default()
        };
    }
    fn source(&mut self, op: i32, i: Input, now: i64) -> i32 {
        if i.side != 0 {
            return 0;
        }
        if op == 150 {
            if self.epoch <= 0 {
                self.reset(i.cycle, now);
            } else if self.generation != i.cycle || self.value != 0 || self.seq < 2 || now < self.at
            {
                return 0;
            }
            return 1;
        }
        if !matches!(i.value, 0 | 1) {
            return 0;
        }
        if self.epoch <= 0 || self.generation != i.cycle || now < self.epoch || now < self.at {
            self.reset(i.cycle, now);
        }
        if i.value == self.value {
            return 0;
        }
        if self.seq >= MAX_SEQ {
            self.reset(i.cycle, now);
        }
        self.seq = self.seq.saturating_add(1);
        self.at = now;
        self.value = i.value;
        if i.value == 0 && self.seq > 1 {
            EXIT_RELAY_MS
        } else {
            1
        }
    }
    // 0 accepted, 1 ignore, 3 malformed, 4 late, 5 replayed, 6 late + request.
    fn receive(&mut self, i: Input, now: i64, sent: i64) -> i32 {
        if i.version != 1 || !matches!(i.path, 1 | 2) || (i.side != 0 && i.path != i.side) {
            return 1;
        }
        if i.gen != i.cycle || sent <= 0 || sent > now {
            return 4;
        }
        let late = now.saturating_sub(sent) > DELIVERY_MS;
        if i.side == 0 {
            if late {
                return 4;
            }
            if self.epoch <= 0 || self.generation != i.cycle {
                self.reset(i.cycle, now);
            }
            return 0;
        }
        let valid = match i.seq {
            0 => i.value == -1 && i.at == -1,
            1..=MAX_SEQ => matches!(i.value, 0 | 1) && (i.epoch..=sent).contains(&i.at),
            _ => false,
        };
        if !valid || i.epoch <= 0 || i.epoch > sent {
            return 3;
        }
        if self.generation == i.cycle {
            if i.epoch < self.epoch {
                return 5;
            }
            if i.epoch == self.epoch {
                if i.seq <= self.seq || i.at < self.at {
                    return 5;
                }
                if self.seq > 0 && (i.seq ^ self.seq) & 1 != i32::from(i.value != self.value) {
                    return 1;
                }
            }
        }
        if late {
            if self.requested_epoch == i.epoch && self.requested_seq == i.seq {
                return 4;
            }
            self.requested_epoch = i.epoch;
            self.requested_seq = i.seq;
            return 6;
        }
        self.generation = i.cycle;
        self.seq = i.seq;
        self.value = i.value;
        self.epoch = i.epoch;
        self.at = i.at;
        self.exit = if i.value == 0 && i.seq > 1 { i.at } else { -1 };
        0
    }
}

// Map and tunnel broadcasts share the same envelope, but a mode is
// not a tunnel bit. Emit only the fixed field names accepted by logd.
pub(super) fn report(data: &mut [i32], age: i64, kind: i64) -> Option<i32> {
    use d_kitkat_rt::{numeric_fields, numeric_line::Line};
    let [side, cycle, seq, state, result, ..] = *data.first_chunk::<5>()?;
    let tag: &[u8] = match kind {
        0 | 4 => b"register",
        1 | 5 => b"receive",
        2 => b"ready",
        3 => b"relay",
        6 => b"initial",
        _ => return None,
    };
    let mut buf = [0; 144];
    let mut line = Line(&mut buf, 0);
    line.add(if kind < 4 { b"tunnel v=1 ev=" } else { b"maptheme v=1 ev=" })?;
    line.add(tag)?;
    numeric_fields!(line, " side=" => side, " gen=" => cycle, " seq=" => seq);
    line.field(if kind < 4 { b" state=" } else { b" mode=" }, state)?;
    line.add(b" age=")?;
    line.long(age)?;
    line.field(b" rc=", result)?;
    line.pack(data.get_mut(30..)?)
}

pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        148 => {
            let (aa, cp) = data.split_at_mut_checked(2)?;
            if cp.len() != 2 {
                return None;
            }
            let clock = match aux {
                1 | -1 => aa,
                2 | -2 => cp,
                _ => return None,
            };
            if aux > 0 {
                now.put(&mut clock.iter_mut())?;
                return Some(1);
            }
            let at = i64::get(&mut clock.iter())?;
            Some(i32::from(
                at > 0 && at <= now && now.saturating_sub(at) <= 1000,
            ))
        }
        149 => {
            let &[unit, d, whole, ..] = &*data else {
                return None;
            };
            Some(if unit == 0 {
                whole
            } else {
                whole.wrapping_mul(1000).wrapping_add(d.wrapping_mul(100))
            })
        }
        150..=153 => {
            let (src, raw) = data.split_at_mut_checked(12)?;
            let mut s = Source::get(&mut src.iter())?;
            let input = Input::get(&mut raw.iter())?;
            if now <= 0 || input.cycle < 0 {
                return None;
            }
            let result = match op {
                150 | 151 => s.source(op, input, now),
                152 => s.receive(input, now, aux),
                _ => {
                    return Some(i32::from(
                        s.epoch > 0 && s.at >= 0 && s.at <= now && s.generation == input.cycle,
                    ))
                }
            };
            if op == 152 {
                // The original sample remains in Source. Only the transient
                // envelope is reused for the log, never for a future lease.
                let reply = raw.first_chunk_mut::<11>()?;
                let usable = result != 3 && (result != 4
                    || input.gen == input.cycle && aux > 0 && aux <= now);
                reply[3] = if result == 6 { 4 } else { result };
                if !usable {
                    reply[5] = 0;
                    reply[6] = -1;
                }
                let age = if usable && input.at >= 0 { now.saturating_sub(input.at) } else { -1 };
                reply[9] = age as i32;
                reply[10] = (age >> 32) as i32;
            }
            s.put(&mut src.iter_mut())?;
            Some(result)
        }
        154 => Some(if now > 0 {
            i32::try_from(now).ok()?
        } else {
            i32::try_from(aux).ok()?
        }),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn heartbeat_is_per_role_and_keeps_64_bit_time() {
        let mut clock = [0; 4];
        let t = 4294967295;
        for (role, dt, expected) in [
            (1, 0, 1),
            (-2, 1, 0),
            (-1, -1, 0),
            (-1, 1000, 1),
            (-1, 1001, 0),
            (3, 0, -1),
        ] {
            assert_eq!(
                dispatch(148, &mut clock, t + dt, role).unwrap_or(-1),
                expected
            );
        }
        assert_eq!(dispatch(149, &mut [1, 3, 4], 0, 0), Some(4300));
        assert_eq!(dispatch(149, &mut [0, 9, 4], 0, 0), Some(4));
        assert_eq!(dispatch(149, &mut [], 0, 0), None);
        for (len, blank) in [(0, 81), (42, 81), (43, 43), (120, 120)] {
            let mut tag = [0];
            assert_eq!(super::super::lane_io::blank(&mut tag, len), Some(blank));
            assert_eq!(tag, [241]);
        }
    }
    #[test]
    fn replays_keep_edge_time_and_do_not_repeat_requests() {
        let mut s = Source::default();
        let mut i = Input {
            cycle: 0,
            side: 1,
            path: 1,
            version: 1,
            seq: 1,
            value: 1,
            epoch: 1,
            at: 7,
            ..Input::default()
        };
        assert_eq!(s.receive(i, 5008, 7), 6);
        assert_eq!(s.receive(i, 5009, 7), 4);
        assert_eq!(s.receive(i, 5010, 10), 0);
        i.seq = 2;
        i.at = 8;
        assert_eq!(s.receive(i, 5011, 5010), 1);
        i.value = 0;
        assert_eq!(s.receive(i, 5011, 5010), 0);
        assert_eq!(s.exit, 8);
        i.at = 9;
        assert_eq!(s.receive(i, 5012, 5011), 5);
        assert_eq!(s.exit, 8);
        i.cycle = 1;
        assert_eq!(s.receive(i, 5012, 5011), 4);
        i.side = 0;
        assert_eq!(s.source(151, i, 5012), 1);
        assert_eq!((s.seq, s.epoch, s.exit), (1, 5012, -1));
        s.seq = MAX_SEQ;
        i.value = 1;
        assert_eq!(s.source(151, i, 5013), 1);
        i.value = 0;
        assert_eq!(s.source(151, i, 5014), 350);
        assert_eq!(s.source(151, i, 5015), 0);
    }
}
