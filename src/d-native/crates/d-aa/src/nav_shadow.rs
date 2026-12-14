// SPDX-License-Identifier: GPL-3.0-or-later
//! AA 0x8006/0x8007의 독립 비교용 요약. DanpungNav의 입력 한도와 스텝 순서를 따른다.
//! 문자열은 검증한 뒤 버린다. 위치와 경로를 합치거나 기존 발신자의 표시를 변경하지 않는다.

const MAX_BYTES: usize = 16_384;
const MAX_FIELDS: usize = 8192;
const UNKNOWN: i32 = -1;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) struct Summary {
    pub step_count: i32,
    pub primary_index: i32,
    pub turn_type: i32,
    pub lane_index: i32,
    pub lane_count: i32,
    pub meters: i32,
    pub unit: i32,
    // 각 차선의 알려진 방향 1..9는 비트 0..8, 그중 추천된 방향은 비트 9..17.
    pub lanes: [u32; 16],
}

impl Summary {
    const EMPTY: Self = Self {
        step_count: UNKNOWN,
        primary_index: UNKNOWN,
        turn_type: UNKNOWN,
        lane_index: UNKNOWN,
        lane_count: UNKNOWN,
        meters: UNKNOWN,
        unit: UNKNOWN,
        lanes: [0; 16],
    };

    pub(crate) fn encode(&self, kind: i32) -> [u8; 96] {
        let header = [
            kind,
            self.step_count,
            self.primary_index,
            self.turn_type,
            self.lane_index,
            self.lane_count,
            self.meters,
            self.unit,
        ];
        let mut out = [0u8; 96];
        let words = header.into_iter().map(|v| v as u32).chain(self.lanes);
        for (dst, word) in out.as_chunks_mut::<4>().0.iter_mut().zip(words) {
            *dst = word.to_le_bytes();
        }
        out
    }
}

// A Reader consumes exactly one length-delimited submessage. All readers of one
// packet borrow the same field budget; only statically known levels are traversed.
struct Reader<'a, 'b> {
    buf: &'a [u8],
    budget: &'b mut usize,
    seen: u32,
}

enum Wire<'a> {
    Var(u64),
    Blob(&'a [u8]),
    Fixed,
}

impl<'a> Wire<'a> {
    fn bytes(self) -> Option<&'a [u8]> {
        if let Self::Blob(b) = self {
            Some(b)
        } else {
            None
        }
    }
    fn text(self) -> Option<&'a [u8]> {
        let b = self.bytes()?;
        if b.len() > 4096 {
            return None;
        }
        core::str::from_utf8(b).ok()?;
        Some(b)
    }
    fn int(self) -> Option<i32> {
        let Self::Var(v) = self else {
            return None;
        };
        let n = v as i32;
        (v <= u64::from(u32::MAX) || n as u64 == v).then_some(n)
    }
    fn unsigned(self) -> Option<i32> {
        self.int().filter(|n| *n >= 0)
    }
    fn time(self) -> Option<()> {
        let Self::Var(v) = self else {
            return None;
        };
        (v as i64 >= -1).then_some(())
    }
}

impl<'a> Reader<'a, '_> {
    fn message(&mut self, field: Wire<'a>) -> Option<Reader<'a, '_>> {
        Some(Reader {
            buf: field.bytes()?,
            budget: self.budget,
            seen: 0,
        })
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (data, next) = self.buf.split_at_checked(n)?;
        self.buf = next;
        Some(data)
    }
    fn var(&mut self) -> Option<u64> {
        let mut v = 0u64;
        for shift in (0..=63).step_by(7) {
            let (&b, next) = self.buf.split_first()?;
            self.buf = next;
            if shift == 63 && b > 1 {
                return None;
            }
            v |= u64::from(b & 127) << shift;
            if b < 128 {
                return Some(v);
            }
        }
        None
    }
    fn next(&mut self, singular: u32) -> Option<(u32, Wire<'a>)> {
        *self.budget = self.budget.checked_sub(1)?;
        let tag = u32::try_from(self.var()?).ok()?;
        let id = tag >> 3;
        let bit = singular & 1u32.checked_shl(id).unwrap_or(0);
        if id == 0 || self.seen & bit != 0 {
            return None;
        }
        self.seen |= bit;
        let value = match tag & 7 {
            0 => Wire::Var(self.var()?),
            2 => {
                let n = usize::try_from(self.var()?).ok()?;
                Wire::Blob(self.take(n)?)
            }
            wire @ (1 | 5) => {
                self.take(if wire == 1 { 8 } else { 4 })?;
                Wire::Fixed
            }
            _ => return None,
        };
        Some((id, value))
    }
}

fn text_list(mut r: Reader<'_, '_>, max: usize) -> Option<()> {
    let mut left = max;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0)?;
        if id == 1 {
            left = left.checked_sub(1)?;
            val.text()?;
        }
    }
    Some(())
}

fn destination(mut r: Reader<'_, '_>) -> Option<()> {
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b110)?;
        match id {
            1 => {
                val.text()?;
            }
            2 => {
                let mut charging = r.message(val)?;
                while !charging.buf.is_empty() {
                    let (n, v) = charging.next(0b1110)?;
                    if n <= 3 {
                        v.unsigned()?;
                    }
                }
            }
            _ => {}
        }
    }
    Some(())
}

fn maneuver(mut r: Reader<'_, '_>) -> Option<i32> {
    let mut kind = 0;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1110)?;
        match id {
            1 => kind = val.unsigned()?,
            2 | 3 => {
                val.int()?;
            }
            _ => {}
        }
    }
    Some(kind)
}

fn direction(mut r: Reader<'_, '_>) -> Option<u32> {
    let (mut shape, mut recommended) = (0, false);
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b110)?;
        match id {
            1 => shape = val.unsigned()?,
            2 => recommended = val.unsigned().filter(|v| *v <= 1)? == 1,
            _ => {}
        }
    }
    if !(1..=9).contains(&shape) {
        return Some(0);
    }
    let arrow = 1u32 << shape.wrapping_sub(1);
    Some(if recommended {
        arrow | (arrow << 9)
    } else {
        arrow
    })
}

fn lane(mut r: Reader<'_, '_>) -> Option<Option<u32>> {
    let mut bits = 0;
    let mut count = 0usize;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0)?;
        if id == 1 {
            let child = r.message(val)?;
            if count < 16 {
                bits |= direction(child)?;
            }
            count = count.saturating_add(1);
        }
    }
    Some((count <= 16).then_some(bits))
}

fn step(mut r: Reader<'_, '_>, out: &mut Summary) -> Option<()> {
    let mut count = 0i32;
    let mut lanes = [0u32; 16];
    let mut kind = 0;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1_0110)?;
        match id {
            1 => kind = maneuver(r.message(val)?)?,
            2 => text_list(r.message(val)?, 1)?,
            3 => {
                // On overflow keep the maneuver, drop the entire lane group,
                // and continue checking the outer wire of any remaining lanes.
                let child = r.message(val)?;
                if let Some(slot) = lanes.get_mut(count as usize) {
                    if let Some(bits) = lane(child)? {
                        *slot = bits;
                        count = count.saturating_add(1);
                        continue;
                    }
                }
                count = UNKNOWN;
            }
            4 => text_list(r.message(val)?, 16)?,
            _ => {}
        }
    }
    if out.lane_index == UNKNOWN && count != 0 {
        out.lane_index = out.step_count;
        out.lane_count = count;
        if count > 0 {
            out.lanes = lanes;
        }
    }
    // The first meaningful turn supersedes a straight-ahead fallback.
    if matches!(kind, 3..=29 | 32..=50)
        && (out.primary_index == UNKNOWN || (out.turn_type == 36 && kind != 36))
    {
        out.primary_index = out.step_count;
        out.turn_type = kind;
    }
    out.step_count = out.step_count.checked_add(1)?;
    Some(())
}

fn state(mut r: Reader<'_, '_>) -> Option<Summary> {
    let mut out = Summary {
        step_count: 0,
        lane_count: 0,
        ..Summary::EMPTY
    };
    let mut known = r.buf.is_empty(); // Empty STATE explicitly clears guidance.
    let mut dest_left = 16u8;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0)?;
        match id {
            1 => {
                if out.step_count >= 64 {
                    return None;
                }
                step(r.message(val)?, &mut out)?;
            }
            2 => {
                dest_left = dest_left.checked_sub(1)?;
                destination(r.message(val)?)?;
            }
            _ => continue,
        }
        known = true;
    }
    known.then_some(out)
}

// The at-most-24-digit grammar below keeps both operands below 2^80. Produce
// Java's nearest-even binary64 using long division without a general-purpose
// decimal parser (which would pull panic paths into the Android receiver).
fn decimal(mut n: u128, mut d: u128) -> f64 {
    if n == 0 {
        return 0.0;
    }
    let mut exp = (d.leading_zeros() as i32).wrapping_sub(n.leading_zeros() as i32);
    if exp > 0 {
        d <<= exp;
    } else {
        n <<= exp.wrapping_neg();
    }
    if n < d {
        n <<= 1;
        exp = exp.wrapping_sub(1);
    }
    // 1 <= n/d < 2. The leading 1 is implicit.
    let mut bits = (exp.wrapping_add(1023) as u64) << 52;
    n = n.wrapping_sub(d);
    for k in (0..52).rev() {
        n <<= 1;
        if n >= d {
            n = n.wrapping_sub(d);
            bits |= 1 << k;
        }
    }
    n <<= 1;
    if n > d || (n == d && bits & 1 != 0) {
        bits = bits.wrapping_add(1);
    }
    f64::from_bits(bits)
}

fn display_meters(b: &[u8], unit: i32) -> Option<i32> {
    if b.is_empty() || b.len() > 24 {
        return None;
    }
    let factor = match unit {
        1 => 1.0,
        2 | 3 => 1000.0,
        4 | 5 => 1609.344,
        6 => 0.3048,
        7 => 0.9144,
        _ => return None,
    };
    let (mut dot, mut digit) = (false, false);
    let (mut value, mut scale) = (0u128, 1u128);
    for &c in b {
        match c {
            b'.' if !dot => dot = true,
            b'0'..=b'9' => {
                digit = true;
                value = value
                    .wrapping_mul(10)
                    .wrapping_add(u128::from(c.wrapping_sub(b'0')));
                if dot {
                    scale = scale.wrapping_mul(10);
                }
            }
            _ => return None,
        }
    }
    // Match Double.parseDouble, unit multiplication and Math.round in that
    // order. For example 0.5005 km is just below 500.5 in binary64.
    let meters = decimal(value, scale) * factor;
    if !digit || meters > f64::from(i32::MAX) {
        return None;
    }
    let whole = meters as i32;
    Some(whole.wrapping_add((meters - f64::from(whole) >= 0.5) as i32))
}

fn distance(mut r: Reader<'_, '_>) -> Option<(i32, i32)> {
    let (mut raw, mut display, mut unit) = (None, None, UNKNOWN);
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1110)?;
        match id {
            1 => raw = Some(val.int().filter(|v| *v >= UNKNOWN)?),
            2 => display = Some(val.text()?),
            3 => unit = val.unsigned()?,
            _ => {}
        }
    }
    // Explicit raw -1 means unknown even if a display string is present.
    Some((
        raw.or_else(|| display_meters(display?, unit))
            .unwrap_or(UNKNOWN),
        unit,
    ))
}

fn estimate(mut r: Reader<'_, '_>, current: bool, out: &mut Summary) -> Option<()> {
    while !r.buf.is_empty() {
        let (id, val) = r.next(if current { 0b110 } else { 0b1110 })?;
        match (id, current) {
            (1, _) => {
                let pair = distance(r.message(val)?)?;
                if current {
                    (out.meters, out.unit) = pair;
                }
            }
            (2, false) => {
                val.text()?;
            }
            (2, true) | (3, false) => val.time()?,
            _ => {}
        }
    }
    Some(())
}

fn position(mut r: Reader<'_, '_>) -> Option<Summary> {
    let mut out = Summary::EMPTY;
    let mut known = false;
    let mut dest_left = 16u8;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1010)?;
        match id {
            1 => estimate(r.message(val)?, true, &mut out)?,
            2 => {
                dest_left = dest_left.checked_sub(1)?;
                estimate(r.message(val)?, false, &mut out)?;
            }
            3 => text_list(r.message(val)?, 1)?,
            _ => continue,
        }
        known = true;
    }
    known.then_some(out)
}

pub(crate) fn parse(kind: i32, body: &[u8]) -> Option<Summary> {
    if body.len() > MAX_BYTES {
        return None;
    }
    let mut budget = MAX_FIELDS;
    let r = Reader {
        buf: body,
        budget: &mut budget,
        seen: 0,
    };
    match kind {
        0x8006 => state(r),
        0x8007 => position(r),
        _ => None,
    }
}

#[cfg(test)]
#[allow(
    clippy::arithmetic_side_effects,
    clippy::indexing_slicing,
    clippy::unwrap_used
)]
mod tests {
    use super::*;
    use std::{vec, vec::Vec};

    fn var(mut value: u64) -> Vec<u8> {
        let mut bytes = Vec::new();
        while value >= 128 {
            bytes.push((value as u8) | 128);
            value >>= 7;
        }
        bytes.push(value as u8);
        bytes
    }

    fn num(field: u8, value: u64) -> Vec<u8> {
        [vec![field << 3], var(value)].concat()
    }

    fn msg(field: u8, b: &[u8]) -> Vec<u8> {
        [vec![(field << 3) | 2], var(b.len() as u64), b.to_vec()].concat()
    }

    fn turn(kind: u64) -> Vec<u8> {
        msg(1, &num(1, kind))
    }

    fn position(body: &[u8]) -> Option<Summary> {
        parse(0x8007, &msg(1, &msg(1, body)))
    }

    #[test]
    fn indices_are_distinct_and_dt_binder_wire_is_little_endian() {
        let lane = msg(
            3,
            &[
                msg(1, &[8, 1, 16, 0]),
                msg(1, &[8, 9, 16, 1]),
                msg(1, &[8, 10, 16, 1]),
            ]
            .concat(),
        );
        let first = [turn(36), lane, msg(3, &[])].concat();
        let state = [msg(1, &first), msg(1, &turn(8)), msg(1, &turn(9))].concat();
        let r = parse(0x8006, &state).unwrap();
        let lane_bits = 1 | (1 << 8) | (1 << 17);
        let mut expected = [0i32; 24];
        expected[..9].copy_from_slice(&[0x8006, 3, 1, 8, 0, 2, -1, -1, lane_bits]);
        assert_eq!(
            r.encode(0x8006).as_slice(),
            expected
                .into_iter()
                .flat_map(i32::to_le_bytes)
                .collect::<Vec<_>>()
        );
        let position = position(&[8, 120, 24, 3]).unwrap();
        assert_eq!(
            position.encode(0x8007)[..32],
            [0x8007, -1, -1, -1, -1, -1, 120, 3]
                .into_iter()
                .flat_map(i32::to_le_bytes)
                .collect::<Vec<_>>()
        );
        assert_eq!(parse(0x8006, &msg(1, &turn(36))).unwrap().turn_type, 36);
        assert_eq!(parse(0x8006, &msg(1, &turn(31))).unwrap().primary_index, -1);
    }

    #[test]
    fn only_the_step_estimate_supplies_distance() {
        let addr = msg(2, &msg(1, &[8, 30]));
        assert_eq!(parse(0x8007, &addr).unwrap().meters, -1);
        let d = [msg(2, b"1.6"), num(3, 3)].concat();
        assert_eq!(position(&d).unwrap().meters, 1600);
        for (unit, want) in [1, 1000, 1000, 1609, 1609, 0, 1].iter().enumerate() {
            assert_eq!(
                position(&[msg(2, b"1"), num(3, unit as u64 + 1)].concat())
                    .unwrap()
                    .meters,
                *want
            );
        }
        for raw in [u32::MAX as u64, u64::MAX, 888, 0] {
            let explicit = [num(1, raw), d.clone()].concat();
            assert_eq!(position(&explicit).unwrap().meters, raw as i32);
        }
        for bad in ["", "1,5", "1e3", "-1", "3.0 km", ".", "2147483648"] {
            assert_eq!(
                position(&[msg(2, bad.as_bytes()), num(3, 1)].concat())
                    .unwrap()
                    .meters,
                -1
            );
        }
        assert!(position(&num(1, u64::MAX - 1)).is_none());
        assert!(position(&num(1, 1u64 << 32)).is_none());
        assert!(parse(0x8007, &msg(1, &num(2, u64::MAX - 1))).is_none());
        assert!(parse(0x8007, &msg(1, &num(2, u64::MAX))).is_some());
    }

    #[test]
    fn display_fallback_matches_java_binary64_before_rounding() {
        assert_eq!(display_meters(b"0.5005", 2), Some(500));
        assert_eq!(display_meters(b"0.5015", 3), Some(501));
        assert_eq!(display_meters(b"0.0005", 2), Some(1));
        assert_eq!(display_meters(b".49999999999999999999999", 1), Some(1));
        assert_eq!(display_meters(b".49999999999999990000000", 1), Some(0));
        assert_eq!(display_meters(b"2147483647.", 1), Some(i32::MAX));
        assert_eq!(display_meters(b"2147483647.1", 1), None);
        assert_eq!(display_meters(b"999999999999999999999999", 1), None);
        assert_eq!(display_meters(b".00000000000000000000001", 1), Some(0));
        assert_eq!(display_meters(b".499999999999999999999999", 1), None);
    }

    #[test]
    fn excessive_lanes_or_directions_keep_the_turn_and_drop_only_lanes() {
        for overflow in [msg(3, &[]).repeat(17), msg(3, &msg(1, &[8, 1]).repeat(17))] {
            let state = msg(1, &[overflow, turn(35)].concat());
            let s = parse(0x8006, &state).unwrap();
            assert_eq!(
                (s.turn_type, s.lane_index, s.lane_count, s.lanes),
                (35, 0, -1, [0; 16])
            );
        }
        let max = msg(3, &msg(1, &[8, 2, 16, 1]).repeat(16)).repeat(16);
        let s = parse(0x8006, &msg(1, &max)).unwrap();
        assert_eq!(s.lanes, [2 | (2 << 9); 16]);
        assert_eq!(s.lane_count, 16);
    }

    #[test]
    fn strict_wire_and_shared_nested_budget() {
        assert_eq!(parse(0x8006, &[]).unwrap().step_count, 0);
        assert!(parse(0x8007, &[]).is_none());
        assert!(parse(0x8008, &[]).is_none());
        let base = msg(1, &turn(5));
        for bad in [
            vec![0],
            vec![0x1b],
            vec![0x1e],
            vec![0x80; 10],
            vec![0x22, 2, 0],
            msg(1, &[8, 0]),
            msg(1, &[turn(5), turn(5)].concat()),
            msg(1, &msg(3, &msg(1, &[8, 2, 16, 2]))),
            msg(2, &msg(1, &[0xff])),
            msg(1, &msg(4, &msg(1, b"x").repeat(17))),
            msg(1, &msg(2, &msg(1, &vec![b'x'; 4097]))),
            msg(2, &[]).repeat(17),
        ] {
            assert!(parse(0x8006, &[base.clone(), bad].concat()).is_none());
        }
        assert!(parse(0x8006, &msg(1, &[]).repeat(64)).is_some());
        assert!(parse(0x8006, &msg(1, &[]).repeat(65)).is_none());
        assert!(parse(0x8006, &[msg(1, &[]), vec![0x18, 0].repeat(8191)].concat()).is_some());
        assert!(parse(0x8006, &[msg(1, &[]), vec![0x18, 0].repeat(8192)].concat()).is_none());
        // Field 1 carries a one-byte value. A 10th varint byte greater than 1 is invalid.
        let invalid = [vec![8], vec![0x80; 9], vec![2]].concat();
        assert!(parse(0x8006, &msg(1, &msg(1, &invalid))).is_none());
        assert!(parse(0x8006, &[0x18, 1]).is_none());
        assert!(parse(
            0x8006,
            &[0x0a, 0, 0x19, 1, 2, 3, 4, 5, 6, 7, 8, 0x25, 1, 2, 3, 4]
        )
        .is_some());
    }
}
