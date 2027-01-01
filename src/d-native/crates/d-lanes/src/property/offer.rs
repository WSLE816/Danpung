// SPDX-License-Identifier: GPL-3.0-or-later
//! Short-lived availability of an OEM lane strip. Both delivery paths
//! use the sender's original elapsed time and order within that millisecond.
//! An older broadcast must never revive a withdrawn offer.

use super::join;
use d_kitkat_rt::{numeric_fields, numeric_line::Line};
use d_kitkat_rt::digits::{canonical, unsigned};

const TTL: i64 = 2500;
const DIRECT: i32 = 1;
const RELAY: i32 = 2;

#[derive(Clone, Copy)]
struct Signal {
    generation: i32,
    time: i64,
    order: i32,
    on: i32,
}

impl Signal {
    fn unpack(v: &[i32; 5]) -> Self {
        let &[generation, hi, lo, order, on] = v;
        Self {
            generation,
            time: join(hi, lo),
            order,
            on,
        }
    }
    fn pack(self) -> [i32; 5] {
        [
            self.generation,
            (self.time >> 32) as i32,
            self.time as i32,
            self.order,
            self.on,
        ]
    }
    fn read(text: &[i32]) -> Option<Self> {
        let mut f = text.split(|&x| x == 59);
        if f.next()? != [49] {
            return None;
        }
        let generation = canonical(f.next()?)?;
        let digits = f.next()?;
        if digits.first() == Some(&48) {
            return None;
        }
        let time = unsigned(digits)?;
        let order = canonical(f.next()?)?;
        let on = canonical(f.next()?)?;
        f.next().is_none().then_some(Self {
            generation,
            time,
            order,
            on,
        })
    }
    fn valid(self, gen: i32, now: i64) -> bool {
        self.generation == gen
            && gen >= 0
            && self.time > 0
            && self.time <= now
            && self.order > 0
            && matches!(self.on, 0 | 1)
    }
    fn newer(self, older: Self) -> bool {
        self.generation != older.generation || (self.time, self.order) > (older.time, older.order)
    }
}

// 60: Android broadcast. Return the diagnostic reason, changing the
// receiver's slot only when the event was accepted.
fn receive(v: &mut [i32], now: i64) -> Option<i32> {
    let (saved, more) = v.split_first_chunk_mut::<5>()?;
    let (wire, tail) = more.split_first_chunk_mut::<5>()?;
    let &[gen] = &*tail else {
        return None;
    };
    let s = Signal::unpack(wire);
    if !s.valid(gen, now) {
        return Some(3);
    }
    if now.saturating_sub(s.time) > TTL {
        return Some(4);
    }
    if !s.newer(Signal::unpack(saved)) {
        return Some(5);
    }
    *saved = *wire;
    Some(0)
}

// 61: most recent direct value or protected broadcast, then the claim,
// real phone recommendation and live CP vetoes. No geometry changes hands.
fn select(v: &mut [i32], now: i64, claim: i64) -> Option<i32> {
    let (relay, rest) = v.split_first_chunk_mut::<5>()?;
    let (args, raw) = rest.split_first_chunk_mut::<4>()?;
    let [gen, recommended, peer, _] = *args;
    let recent = Signal::unpack(relay);
    let direct = Signal::read(raw).filter(|s| s.valid(gen, now));
    let (via, on, time) = if recent.valid(gen, now) && direct.is_none_or(|s| recent.newer(s)) {
        (RELAY, recent.on, recent.time)
    } else if let Some(s) = direct {
        (DIRECT, s.on, s.time)
    } else {
        (0, 0, 0)
    };
    let age = if via == 0 {
        -1
    } else {
        now.saturating_sub(time)
    };
    *args = [via, on, (age >> 32) as i32, age as i32];
    Some(if recommended != 0 {
        6
    } else if via == 0 {
        1
    } else if on == 0 {
        2
    } else if age > TTL {
        4
    } else if time < claim {
        7
    } else if peer < 0 {
        9
    } else if peer != 0 {
        8
    } else {
        0
    })
}

// 62/63: prepare publication, then commit the actual property result.
// Result bits distinguish direct write, relay only, and no transmission.
fn publication(v: &mut [i32], now: i64, gen: i64, written: bool) -> Option<i32> {
    let (prev, tail) = v.split_first_chunk_mut::<5>()?;
    let [rhi, rlo, relayed, input] = tail else {
        return None;
    };
    let mut last = Signal::unpack(prev);
    let mut retry_at = join(*rhi, *rlo);
    let mut relay = *relayed != 0;
    let generation = i32::try_from(gen).ok()?;
    if generation < 0 || now <= 0 || !matches!(*input, 0 | 1) {
        return Some(0);
    }
    let code = if written {
        let direct = *input == 1;
        if now >= retry_at {
            retry_at = if direct { 0 } else { now.saturating_add(30000) };
        }
        let send = !direct || relay && last.on == 0;
        relay = !direct && last.on == 1;
        i32::from(send)
    } else {
        if *input == 0 && last.on == 0 {
            return Some(0);
        }
        if generation != last.generation || now < last.time {
            last = Signal {
                generation,
                time: 0,
                order: 0,
                on: 0,
            };
            retry_at = 0;
            relay = false;
        }
        if *input == 1 && last.on == 1 && now.saturating_sub(last.time) < 1000 {
            return Some(0);
        }
        let order = if now == last.time {
            last.order.checked_add(1)?
        } else {
            1
        };
        *prev = Signal {
            generation,
            time: now,
            order,
            on: *input,
        }
        .pack();
        if now >= retry_at {
            1
        } else {
            2
        }
    };
    *rhi = (retry_at >> 32) as i32;
    *rlo = retry_at as i32;
    *relayed = i32::from(relay);
    Some(code)
}

// A normal property write and a relayed Intent must carry exactly the
// same observation, including its original monotonic time and order.
fn prepare(v: &mut [i32], now: i64, generation: i64) -> Option<i32> {
    let (head, out) = v.split_first_chunk_mut::<30>()?;
    head[9] = publication(head.get_mut(..9)?, now, generation, false)?;
    if head[9] == 0 {
        return Some(0);
    }
    let mut buf = [0; 90];
    let mut line = Line(&mut buf, 0);
    line.field(b"1;", head[0])?;
    line.add(b";")?;
    line.long(now)?;
    numeric_fields!(line, ";" => head[3], ";" => head[4]);
    line.pack(out)
}

// One history per JVM lane monitor. The log collection and ignition
// epochs are independent. Age must not defeat duplicate suppression.
fn report(v: &mut [i32], age: i64, index: i64) -> Option<i32> {
    let (a, dst) = v.split_first_chunk_mut::<30>()?;
    let (label, side): (&[u8], _) = match index {
        0 => (b"register", 1),
        1 => (b"write", 0),
        2 => (b"relay", 0),
        3 => (b"receive", 1),
        4 => (b"gate", 1),
        _ => return None,
    };
    let (generation, log, on, via, rc) = (a[7], a[8], a[9], a[10], a[11]);
    if a[5] != generation || a[6] != log {
        a.get_mut(..5)?.fill(0);
        a[5] = generation;
        a[6] = log;
    }
    let slot = a.get_mut(index as usize)?;
    let change = 1 | rc.wrapping_shl(1) | via.wrapping_shl(10) | on.wrapping_shl(15);
    if *slot == change {
        return Some(0);
    }
    let mut bytes = [0; 144];
    let mut line = Line(&mut bytes, 0);
    line.add(b"laneoffer v=1 ev=")?;
    line.add(label)?;
    numeric_fields!(line, " side=" => side, " gen=" => generation, " on=" => on, " via=" => via);
    line.add(b" age=")?;
    line.long(age)?;
    line.field(b" rc=", rc)?;
    let n = line.pack(dst)?;
    *slot = change;
    a[12] = side;
    Some(n)
}

pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        60 => {
            let result = receive(data, now)?;
            let head = data.first_chunk_mut::<11>()?;
            let age = if result == 3 {
                head[9] = 0;
                -1
            } else {
                now.saturating_sub(join(head[6], head[7]))
            };
            head[6] = (age >> 32) as i32;
            head[7] = age as i32;
            Some(result)
        }
        61 => select(data, now, aux),
        62 => prepare(data, now, aux),
        63 => publication(data.get_mut(..9)?, now, aux, true),
        65 => report(data, now, aux),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{vec, vec::Vec};
    fn sample(text: &str) -> Vec<i32> {
        text.bytes().map(i32::from).collect()
    }

    #[test]
    fn reject_noncanonical_or_incomplete_direct_writes() {
        for raw in [
            "1;77;02500;1;1",
            "01;77;2500;1;1",
            "1;77;2500;+1;1",
            "1;77;2500;1;1;0",
            "1;77;2500;1",
            "1;77;2500;0;1",
            "1;77;9223372036854775808;1;1",
        ] {
            assert!(!Signal::read(&sample(raw)).is_some_and(|s| s.valid(77, 5000)));
        }
        assert!(Signal::read(&sample("1;77;2500;1;1")).is_some_and(|s| s.valid(77, 5000)));
    }

    #[test]
    fn exact_time_on_both_paths_and_one_record_per_transition() {
        let mut v = [0; 128];
        let t = 0x1_0000_0023;
        v[8] = 1;
        let n = dispatch(62, &mut v, t, 7).unwrap();
        let raw: Vec<i32> = v[30..].iter().flat_map(|n| n.to_le_bytes()).take(n as usize)
            .map(i32::from).collect();
        assert_eq!(Signal::read(&raw).unwrap().pack(), v[..5]);
        let mut relay = [0; 11];
        relay[5..10].copy_from_slice(&v[..5]);
        relay[10] = 7;
        assert_eq!(dispatch(60, &mut relay, t + 100, 0), Some(0));
        assert_eq!(&relay[..5], &v[..5]);
        assert_eq!(&relay[6..8], &[0, 100]);
        let mut events = [0; 128];
        events[7..12].copy_from_slice(&[7, 3, 1, 2, 0]);
        assert!(dispatch(65, &mut events, 100, 3).unwrap() > 0);
        assert_eq!(dispatch(65, &mut events, 200, 3), Some(0));
        for i in [7, 8, 9, 10, 11] {
            events[i] ^= 1;
            assert!(dispatch(65, &mut events, 300, 3).unwrap() > 0);
        }
        assert_eq!(dispatch(65, &mut events, 200, 5), None);
    }

    #[test]
    fn direct_recovery_withdraws_an_earlier_broadcast() {
        let mut v = [0; 9];
        v[8] = 1;
        assert_eq!(publication(&mut v, 10, 7, false), Some(1));
        v[8] = 0;
        assert_eq!(publication(&mut v, 10, 7, true), Some(1));
        v[8] = 1;
        assert_eq!(publication(&mut v, 1009, 7, false), Some(0));
        assert_eq!(publication(&mut v, 1010, 7, false), Some(2));
        v[8] = 0;
        assert_eq!(publication(&mut v, 1010, 7, true), Some(1));
        assert_eq!(publication(&mut v, 30010, 7, false), Some(1));
        v[8] = 1;
        assert_eq!(publication(&mut v, 30010, 7, true), Some(1));
        assert_eq!(v[7], 0);
    }

    #[test]
    fn expired_or_reordered_phone_message_cannot_claim_a_new_slot() {
        let mut v = [0, 0, 0, 0, 0, 7, 0, 2500, 1, 1, 7];
        assert_eq!(receive(&mut v, 5001), Some(4));
        assert_eq!(receive(&mut v, 5000), Some(0));
        assert_eq!(receive(&mut v, 5000), Some(5));
        let mut r = vec![7, 0, 2500, 1, 1, 7, 0, 0, 0];
        r.extend(sample("1;7;2500;2;0"));
        assert_eq!(select(&mut r, 5000, 2499), Some(2));
        assert_eq!(r[5], DIRECT);
    }
}
