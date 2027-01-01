// SPDX-License-Identifier: GPL-3.0-or-later
//! AA 0x8006/0x8007 semantic reader. The independent shape counter keeps
//! its own field budget. The observer emits no text or addresses, while
//! the application receives a short-lived list of validated byte spans.
mod detail;
mod identity;
pub(crate) use detail::native_navigation;
use detail::Fields;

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

    #[cfg(any(target_os = "android", test))]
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

use crate::protobuf::{Reader, Wire};

impl<'a> Wire<'a> {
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
    fn time(self) -> Option<i64> {
        let Self::Var(v) = self else {
            return None;
        };
        (v as i64 >= -1).then_some(v as i64)
    }
}

fn text_list(mut r: Reader<'_, '_>, slots: &mut [i32], fields: &Fields) -> Option<usize> {
    let mut count = 0;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0)?;
        if id == 1 {
            *slots.get_mut(count)? = fields.span(val.text()?)?;
            count = count.checked_add(1)?;
        }
    }
    Some(count)
}

// A STATE begins with its two indices. Tag 2 records one destination in
// exactly six words. A present, empty charging message is still present.
fn destination(mut r: Reader<'_, '_>, fields: &mut Fields) -> Option<()> {
    let (mut address, mut present) = (-1, 0);
    let mut values = [-1; 3];
    let mut usable = true;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b110)?;
        match id {
            1 => address = fields.span(val.text()?)?,
            2 => {
                present = 1;
                let mut charging = r.message(val)?;
                while !charging.buf.is_empty() {
                    let (n, v) = charging.next(0b1110)?;
                    // Maps uses Wh, watts and seconds (-1 when no charge time
                    // is planned). Other providers need not use those units.
                    // Keep the wire values without inferring a connector count.
                    // Unusable optional values cannot cancel ordinary guidance.
                    if (1..=3).contains(&n) {
                        match v.int() {
                            Some(x) if x >= 0 || (n == 3 && x == -1) => {
                                *values.get_mut(n.wrapping_sub(1) as usize)? = x;
                            }
                            _ => usable = false,
                        }
                    }
                }
            }
            _ => {}
        }
    }
    let [a, b, c] = values;
    fields.push(&[2, address, if usable { present } else { 0 }, a, b, c])
}

fn maneuver(mut r: Reader<'_, '_>) -> Option<[i32; 4]> {
    let (mut seen, mut kind, mut exit, mut angle) = (1, 0, -1, -1);
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1110)?;
        match id {
            1 => kind = val.unsigned()?,
            2 => exit = val.int()?,
            3 => angle = val.int()?,
            _ => continue,
        }
        seen |= 1 << id;
    }
    Some([seen, kind, exit, angle])
}

#[derive(Default)]
struct LaneFacts {
    // Parsed counts, preserving the difference between a missing and an
    // explicit "not recommended" field. The wire counter remains independent.
    recommended: i32,
    unsupported: i32,
    shapes: i32,
    directions: i32,
    hints: u32,
    reason: i32,
    current: u32,
}

impl LaneFacts {
    fn record(&mut self, shape: i32, seen: i32, recommended: bool) -> i32 {
        self.directions = self.directions.saturating_add(1);
        self.shapes |= 1 << shape.min(10);
        let arrow = d_common::lane_signal::aa_arrow(shape);
        if arrow == 0 {
            self.reason = self.reason.max(1);
            if recommended {
                self.unsupported = self.unsupported.saturating_add(1);
            }
            return 0;
        }
        let bit = 1 << arrow;
        self.current |= bit;
        if recommended {
            self.recommended = self.recommended.saturating_add(1);
            self.hints |= bit;
        }
        shape
            | if recommended {
                0x20
            } else if seen & 4 != 0 {
                0x10
            } else {
                0
            }
    }
    fn words(&self) -> [i32; 6] {
        let hint = if self.hints.is_power_of_two() {
            self.hints.trailing_zeros() as i32
        } else {
            0
        };
        [
            self.recommended,
            self.unsupported,
            self.shapes,
            self.directions,
            self.reason,
            hint,
        ]
    }
}

fn direction(mut r: Reader<'_, '_>, fields: &mut Fields, facts: &mut LaneFacts) -> Option<u32> {
    let (mut shape, mut recommended, mut seen) = (0, false, 0);
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b110)?;
        match id {
            1 => shape = val.unsigned()?,
            2 => recommended = val.unsigned().filter(|v| *v <= 1)? == 1,
            _ => continue,
        }
        seen |= 1 << id;
    }
    let token = facts.record(shape, seen, recommended);
    fields.push(&[shape, seen | i32::from(recommended) | (token << 8)])?;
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

fn lane(mut r: Reader<'_, '_>, fields: &mut Fields, facts: &mut LaneFacts) -> Option<Option<u32>> {
    facts.current = 0;
    let at = fields.mark();
    fields.push(&[0])?;
    let (mut bits, mut count) = (0, 0i32);
    while !r.buf.is_empty() {
        let (id, val) = r.next(0)?;
        if id == 1 {
            let child = r.message(val)?;
            if count < 16 {
                bits |= direction(child, fields, facts)?;
            }
            count = count.saturating_add(1);
        }
    }
    if count == 0 {
        facts.reason = facts.reason.max(3);
    }
    if facts.current.count_ones() > 3 {
        facts.reason = facts.reason.max(2);
    }
    fields.fill(at, &[count])?;
    Some((count <= 16).then_some(bits))
}

// Tag 1 has eight fixed words. Non-empty lane groups have six summary words
// and one count followed by pairs of direction words per lane. Roads come last.
#[inline(never)]
fn step(mut r: Reader<'_, '_>, out: &mut Summary, fields: &mut Fields) -> Option<()> {
    let header = fields.mark();
    fields.push(&[0; 8])?;
    let first_lane = fields.mark();
    let mut facts = LaneFacts::default();
    let mut count = 0i32;
    let mut lanes = [0u32; 16];
    let mut turn = [0, 0, -1, -1];
    let mut label = [-1];
    let mut roads = [-1; 16];
    let mut names = 0;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1_0110)?;
        match id {
            1 => turn = maneuver(r.message(val)?)?,
            2 => {
                text_list(r.message(val)?, &mut label, fields)?;
            }
            3 => {
                // Exhausted lane or direction capacity drops every lane
                // for this step. Remaining envelopes still need checking.
                let child = r.message(val)?;
                if let Some(slot) = lanes.get_mut(count as usize) {
                    if count == 0 {
                        fields.push(&[0; 6])?;
                    }
                    if let Some(bits) = lane(child, fields, &mut facts)? {
                        *slot = bits;
                        count = count.saturating_add(1);
                        continue;
                    }
                }
                fields.rewind(first_lane);
                count = UNKNOWN;
            }
            4 => names = text_list(r.message(val)?, &mut roads, fields)?,
            _ => {}
        }
    }
    let [seen, kind, exit, angle] = turn;
    let [instruction] = label;
    fields.fill(
        header,
        &[1, seen, kind, exit, angle, instruction, count, names as i32],
    )?;
    if count > 0 {
        fields.fill(first_lane, &facts.words())?;
    }
    fields.push(roads.get(..names)?)?;
    if out.lane_index == UNKNOWN && count != 0 {
        out.lane_index = out.step_count;
        out.lane_count = count;
        if count > 0 {
            out.lanes = lanes;
        }
    }
    if matches!(kind, 3..=29 | 32..=50)
        && (out.primary_index == UNKNOWN || (out.turn_type == 36 && kind != 36))
    {
        out.primary_index = out.step_count;
        out.turn_type = kind;
    }
    out.step_count = out.step_count.checked_add(1)?;
    Some(())
}

fn state(mut r: Reader<'_, '_>, fields: &mut Fields) -> Option<Summary> {
    let mut out = Summary {
        step_count: 0,
        lane_count: 0,
        ..Summary::EMPTY
    };
    let mut known = r.buf.is_empty();
    let mut dest_left = 16u8;
    fields.push(&[0, 0])?;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0)?;
        match id {
            1 => {
                if out.step_count >= 64 {
                    return None;
                }
                step(r.message(val)?, &mut out, fields)?;
            }
            2 => {
                dest_left = dest_left.checked_sub(1)?;
                destination(r.message(val)?, fields)?;
            }
            _ => continue,
        }
        known = true;
    }
    fields.fill(0, &[out.primary_index, out.lane_index])?;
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

// Each POSITION record has eight words. The first describes the current
// step; all later records belong to destinations. Preserve raw -1, missing
// raw metres and rounded display metres separately.
const NO_DISTANCE: [i32; 5] = [0, -1, -1, 0, -1];

fn distance(mut r: Reader<'_, '_>, fields: &Fields) -> Option<[i32; 5]> {
    let (mut raw, mut display, mut unit) = (None, None, None);
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1110)?;
        match id {
            1 => raw = Some(val.int().filter(|v| *v >= UNKNOWN)?),
            2 => display = Some(val.text()?),
            3 => unit = Some(val.unsigned()?),
            _ => {}
        }
    }
    let flags = 1 | (i32::from(raw.is_some()) << 1) | (i32::from(unit.is_some()) << 2);
    let span = if let Some(text) = display {
        fields.span(text)?
    } else {
        -1
    };
    let meters = raw
        .or_else(|| display_meters(display?, unit?))
        .unwrap_or(UNKNOWN);
    Some([flags, raw.unwrap_or(-1), span, unit.unwrap_or(0), meters])
}

fn estimate(
    mut r: Reader<'_, '_>,
    current: bool,
    out: &mut Summary,
    fields: &Fields,
) -> Option<[i32; 8]> {
    let mut dist = NO_DISTANCE;
    let mut seconds = -1i64;
    let mut arrival = -1;
    while !r.buf.is_empty() {
        let (id, val) = r.next(if current { 0b110 } else { 0b1110 })?;
        match (id, current) {
            (1, _) => dist = distance(r.message(val)?, fields)?,
            (2, false) => arrival = fields.span(val.text()?)?,
            (2, true) | (3, false) => seconds = val.time()?,
            _ => {}
        }
    }
    let [flags, raw, span, unit, meters] = dist;
    if current {
        out.meters = meters;
        out.unit = if flags & 4 == 0 { UNKNOWN } else { unit };
    }
    Some([
        flags,
        raw,
        span,
        unit,
        meters,
        seconds as i32,
        (seconds >> 32) as i32,
        arrival,
    ])
}

fn position(mut r: Reader<'_, '_>, fields: &mut Fields) -> Option<Summary> {
    let mut out = Summary::EMPTY;
    let mut known = false;
    let mut dest_left = 16u8;
    let mut name = [-1];
    let mut here = [0, -1, -1, 0, -1, -1, -1, -1];
    fields.push(&here)?;
    while !r.buf.is_empty() {
        let (id, val) = r.next(0b1010)?;
        match id {
            1 => here = estimate(r.message(val)?, true, &mut out, fields)?,
            2 => {
                dest_left = dest_left.checked_sub(1)?;
                let dst = estimate(r.message(val)?, false, &mut out, fields)?;
                fields.push(&dst)?;
            }
            3 => {
                text_list(r.message(val)?, &mut name, fields)?;
            }
            _ => continue,
        }
        known = true;
    }
    fields.fill(0, &here)?;
    fields.fill(7, &name)?;
    known.then_some(out)
}

fn decode(kind: i32, body: &[u8], fields: &mut Fields) -> Option<Summary> {
    if body.len() > MAX_BYTES {
        return None;
    }
    let mut budget = MAX_FIELDS;
    let r = Reader::new(body, &mut budget);
    match kind {
        0x8006 => state(r, fields),
        0x8007 => position(r, fields),
        _ => None,
    }
}

#[cfg(any(target_os = "android", test))]
pub(crate) fn parse(kind: i32, body: &[u8]) -> Option<Summary> {
    decode(kind, body, &mut Fields::summary())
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
    fn optional_charge_plans_keep_the_route_and_unknown_values_do_not_cancel_guidance() {
        let state = |name: &[u8], plan: &[u8]| {
            let stop = [msg(1, name), msg(2, plan)].concat();
            [msg(1, &turn(8)), msg(2, &stop)].concat()
        };
        let mut first = None;
        for (wh, watts, secs) in [(33744, 180000, -1i32), (34999, 7000, -1), (77400, 350000, 1432),
            (61859, 240000, 600), (33744, 180000, -2)] {
            let plan = [num(1, wh), num(2, watts), num(3, secs as u64)].concat();
            let raw = state(b"station", &plan);
            let mut words = detail::parse_words(0x8006, &raw).unwrap();
            let base = words.len();
            let stop = &words.as_slice()[base - 6..];
            if secs >= -1 {
                assert_eq!(&stop[2..], &[1, wh as i32, watts as i32, secs]);
            } else {
                assert_eq!(stop[2], 0);
            }
            identity::append(&mut words, &raw).unwrap();
            let key = &words.as_slice()[*words.last().unwrap() as usize..words.len()-3];
            assert_eq!(first.get_or_insert_with(|| key.to_vec()), key);
        }
        for malformed in [vec![8, 128], vec![8, 1, 8, 2], vec![10, 7]] {
            assert!(parse(0x8006, &state(b"station", &malformed)).is_none());
        }
    }

    #[test]
    fn step_directory_preserves_both_raw_directions_and_projected_tokens() {
        let lane = msg(3, &[msg(1, &num(1, 4)), msg(1, &[num(1, 5),num(2, 1)].concat())].concat());
        let raw = [msg(1, &lane), msg(2, &[]), msg(1, &[])].concat();
        let mut words = detail::parse_words(0x8006, &raw).unwrap();
        let raw_len = words.len();
        let before = words.as_slice().to_vec();
        identity::append(&mut words, &raw).unwrap();
        assert_eq!(&words[..raw_len], &before);
        let entries = &words[raw_len..*words.last().unwrap() as usize];
        assert_eq!(&entries[4..10], &[1, 2, 0, (1<<4) | (1<<5), 1, 0]);
        assert_eq!(entries[11], 3);
        assert_eq!(words[entries[12] as usize], 1);
        assert_eq!(entries[14], entries[3]);
        assert_eq!(entries[23], 0);
        assert_eq!(entries[24].to_le_bytes(), [2,4,0x25,0]);
        assert_eq!(words[entries[25] as usize], 2);
        assert_eq!(entries.len(), 26 + 8);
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
    fn detailed_state_keeps_field_presence_and_rolls_back_incomplete_lane_groups() {
        let left = msg(1, &[8, 9]);
        let arrow = msg(3, &msg(1, &[8, 8, 16, 1]));
        let pair = msg(
            1,
            &[arrow.clone(), msg(3, &msg(1, &[8, 9, 16, 0])), left.clone()].concat(),
        );
        let words = detail::parse_words(0x8006, &pair).unwrap();
        assert_eq!(
            words.as_slice(),
            &[0, 0, 1, 3, 9, -1, -1, -1, 2, 0, 1, 0, 768, 2, 0, 5, 1, 8, 0x2807, 1, 9, 0x1906,]
        );
        let state = msg(1, &[left, arrow.repeat(17)].concat());
        assert_eq!(
            detail::parse_words(0x8006, &state).unwrap().as_slice(),
            &[0, 0, 1, 3, 9, -1, -1, -1, -1, 0]
        );
        let state = msg(
            1,
            &[msg(1, &[]), msg(3, &msg(1, &[])), msg(4, &msg(1, b""))].concat(),
        );
        let words = detail::parse_words(0x8006, &state).unwrap();
        assert_eq!(
            words.as_slice().last().copied(),
            Some((state.len() as i32) << 16)
        );
        assert_eq!(words.as_slice()[3], 1);
        assert_eq!(words.as_slice()[14], 1);
    }

    #[test]
    fn current_distance_has_a_fixed_slot_even_after_estimates() {
        let arrive = msg(2, &msg(1, &num(1, 813)));
        let raw_unknown = msg(1, &[num(1, u64::MAX), msg(2, b"1.2"), num(3, 2)].concat());
        let seconds = 0x1_8000_0000;
        let packet = [arrive, msg(1, &[num(2, seconds), raw_unknown].concat())].concat();
        let words = detail::parse_words(0x8007, &packet).unwrap();
        let w = words.as_slice();
        assert_eq!(w.len(), 16);
        assert_eq!(w[0], 7);
        assert_eq!(&w[3..8], &[2, -1, i32::MIN, 1, -1]);
        assert_eq!(w[12], 813);
        assert!(detail::parse_words(0x8007, &msg(1, &num(2, u64::MAX - 1))).is_none());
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
        assert!(parse(0x8006, &[msg(1, &[]), [0x18, 0].repeat(8191)].concat()).is_some());
        assert!(parse(0x8006, &[msg(1, &[]), [0x18, 0].repeat(8192)].concat()).is_none());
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
