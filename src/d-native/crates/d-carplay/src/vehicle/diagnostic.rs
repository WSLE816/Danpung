// SPDX-License-Identifier: GPL-3.0-or-later
//! Numeric VehicleState records. Uses two caller-owned snapshots per session
//! (current seat state and one sampled VS report), never a process singleton.
//! Adapted from Danpung SeatSnapshot and the LIVI-derived VsChannel.
use super::{maximum, request, HEAT, STEER, VENT};
use d_kitkat_rt::numeric_line::Line;
const COUNTER: i32 = 999_999;
pub(super) const BYTES: usize = 384;

pub(super) fn reading(kind: i32, raw: i64) -> i32 {
    match kind {
        super::BOOL if matches!(raw, 0 | 1) => raw as i32,
        super::NUM if (0..=3).contains(&raw) => raw as i32,
        _ => -1,
    }
}

// Input is an ordered subset of at most 13 numeric seat and steering fields.
// Output keeps the order for diagnostics, the canonical order for the snapshot,
// and a separate retry mask for level/switch pairs. Never truncate a Long.
pub(super) fn notification(row: &mut [i32], out: &mut [u8]) -> Option<usize> {
    let mut line = Line(out, 0);
    let mut numbers = [-1; 13];
    let mut pairs = 0;
    let mut seen = 0u32;
    if row.len() != 52 { return None; }
    let records: &[[i32; 4]; 13] = row.as_chunks::<4>().0.try_into().ok()?;
    for &[id, kind, hi, lo] in records {
        if id == 0 || !matches!(kind, super::BOOL | super::NUM) { continue; }
        let index = request::seat(i64::from(id))? as u32;
        let bit = 1u32.checked_shl(index)?;
        if seen & bit != 0 { return None; }
        let raw = (i64::from(hi) << 32) | i64::from(lo as u32);
        if seen != 0 { line.add(b" ")?; }
        line.num(id)?;
        line.add(b"=")?;
        if kind == super::BOOL {
            line.add(match raw { 0 => b"false", 1 => b"true", _ => return None })?;
        } else {
            line.long(raw)?;
        }
        *numbers.get_mut(index as usize)? = reading(kind, raw);
        if index < 12 { pairs |= 1i32.checked_shl(index >> 1)?; }
        seen |= bit;
    }
    let (dst, rest) = row.split_first_chunk_mut::<13>()?;
    *dst = numbers;
    *rest.first_mut()? = pairs;
    Some(line.1)
}

fn seat_value(v: i32) -> i32 {
    if (0..=3).contains(&v) {
        v
    } else {
        -1
    }
}

pub(super) fn update(kind: i32, lane: i32, value: i32, v: &mut [i32], id: i64) -> Option<i32> {
    // [gen, mask, steps, sub0, sub1, last_id, last_val, writes, lane, ok, sends,
    // sent x 13, incoming x 13]. Only the first 24 words persist across events.
    let (state, rest) = v.split_first_chunk_mut::<11>()?;
    let (sent, input) = rest.split_first_chunk_mut::<13>()?;
    let incoming: &[i32; 13] = (&*input).try_into().ok()?;
    match kind {
        0 => {
            if lane != 0 {
                state[1] = 0;
            }
            state[3..].copy_from_slice(&[0, 0, -1, -1, 0, -1, -1, 0]);
            sent.fill(-1);
        }
        1 if matches!(lane, 0 | 1) && (0..=0x1fff).contains(&value) => {
            if lane == 0 {
                state[3] |= value;
            } else {
                state[4] |= value;
            }
        }
        2 => {
            request::seat(id)?;
            state[5] = id as i32;
            state[6] = seat_value(value);
            state[7] = state[7].saturating_add(1).min(COUNTER);
        }
        3 if (-1..=1).contains(&lane) => {
            state[8] = lane;
            state[9] = i32::from(lane >= 0);
            state[10] = state[10].saturating_add(1).min(COUNTER);
            for (out, &v) in sent.iter_mut().zip(incoming) {
                *out = seat_value(v);
            }
        }
        _ => return None,
    }
    Some(1)
}

#[cfg(test)]
fn ids(out: &mut [i32]) -> Option<i32> {
    let row: &mut [i32; 13] = out.try_into().ok()?;
    for (pair, id) in row
        .as_chunks_mut::<2>()
        .0
        .iter_mut()
        .zip(HEAT.iter().chain(VENT.iter()))
    {
        *pair = [*id, id.wrapping_add(1)];
    }
    row[12] = STEER;
    Some(1)
}

fn seat(line: &mut Line<'_>, v: &[i32]) -> Option<()> {
    let (s, rest) = v.split_first_chunk::<11>()?;
    let (sent, input) = rest.split_first_chunk::<13>()?;
    if input.len() != 13 {
        return None;
    }
    line.field(b"v=1\ngen=", s[0])?;
    line.field(b"\nmask=", s[1])?;
    line.field(b"\nsteps=", s[2])?;
    line.add(b"\nmax=")?;
    for (i, (&bit, &id)) in [15, 16, 18, 19, 20, 21, 17]
        .iter()
        .zip(HEAT.iter().chain(VENT.iter()).chain([&STEER]))
        .enumerate()
    {
        line.sep(i)?;
        line.num(if s[1] & 1i32.wrapping_shl(bit) != 0 {
            maximum(s[2], id)
        } else {
            -1
        })?;
    }
    line.field(b"\nsub0=", s[3])?;
    line.field(b"\nsub1=", s[4])?;
    line.field(b"\nwrite=", s[5])?;
    line.field(b",", s[6])?;
    line.field(b",", s[7])?;
    // The OEM reads live exclusively in DCore. Preserve v1 unknowns.
    line.add(b"\nraw=-1,-1,-1,-1,-1\nlevel=-1,-1,-1,-1,-1,-1,-1\non=-1,-1,-1,-1,-1,-1,-1")?;
    line.field(b"\ntx=", s[8])?;
    line.field(b",", s[9])?;
    line.field(b",", s[10])?;
    line.add(b"\nsent=")?;
    for (i, &n) in sent.iter().enumerate() {
        line.sep(i)?;
        line.num(seat_value(n))?;
    }
    Some(())
}

fn report(line: &mut Line<'_>, v: &[i32]) -> Option<()> {
    let (base, extra) = v.split_first_chunk::<8>()?;
    match extra {
        [] => line.add(b"1")?,
        [0..=0xffffff, 0..=65535, 0..=3] => line.add(b"2")?,
        _ => return None,
    }
    for (i, &n) in base.iter().chain(extra).enumerate() {
        line.field(
            b" ",
            if i == 1 {
                n & 3
            } else {
                n.clamp(0, 99_999_999)
            },
        )?;
    }
    Some(())
}

pub(super) fn render(op: i32, v: &[i32], out: &mut [u8]) -> Option<usize> {
    let mut line = Line(out, 0);
    match op {
        11 => {
            let &[_, _, _, _, _, _, gap, read, tx, lane] = v else { return None; };
            d_kitkat_rt::numeric_fields!(line, "cpvoltx v=1 gap=" => gap,
                " read=" => read, " tx=" => tx, " lane=" => lane);
            return Some(line.1);
        }
        10 => {
            let &[seq @ 1..=LIMIT, facts, count, ref rows @ ..] = v else { return None; };
            if rows.len() != 8 { return None; }
            let [shape, n, off, good, preferred] = request::legs(facts, count, rows)?;
            d_kitkat_rt::numeric_fields!(line,
                "cpdiag v=1 seq=" => seq, " stage=17 shape=" => shape, " lanes=" => n,
                " off=" => off, " good=" => good, " pref=" => preferred);
            return Some(line.1);
        }
        5 => seat(&mut line, v)?,
        6 => report(&mut line, v)?,
        7 => {
            let &[id @ (2306 | 2317), phone, set, ms, pass, why, steps, stream, shared, lane] = v
            else {
                return None;
            };
            d_kitkat_rt::numeric_fields!(line, "cpvolset v=1 iid=" => id,
                " n=" => phone.clamp(0,99_999), " set=" => set.clamp(0,99_999),
                " ms=" => ms.clamp(0,99_999), " pass=" => pass.clamp(0,99_999),
                " why=" => why, " step=" => steps.clamp(0,255),
                " cur=" => stream.clamp(-1,255), " shared=" => shared, " lane=" => lane);
            return Some(line.1);
        }
        8 => {
            let &[total, c512, c768, c1024] = v else {
                return None;
            };
            d_kitkat_rt::numeric_fields!(line, "vsfollow v=1 total=" => total, " c512=" => c512,
                " c1024=" => c1024, " c768=" => c768);
            return Some(line.1);
        }
        _ => return None,
    }
    line.add(b"\n")?;
    Some(line.1)
}

// One VehicleState is shared by the two reader lanes. The event that
// crosses a checkpoint owns the write even if its peer is already reading.
const LIMIT: i32 = 99_999_999;
pub(super) fn traffic(
    event: i32,
    arg: i32,
    flags: i32,
    counters: &mut [i32],
    plugin: i64,
) -> Option<i32> {
    let row: &mut [i32; 7] = counters.try_into().ok()?;
    let bump = |v: &mut i32| *v = v.saturating_add(1).clamp(0, LIMIT);
    match event {
        0 => {
            bump(&mut row[0]);
            Some(checkpoint(row[0], arg) | (i32::from((0..200).contains(&flags)) << 1))
        }
        1 => {
            bump(&mut row[1]);
            Some(0)
        }
        2 if plugin == 0 && flags & 1 != 0 => {
            // The OPACK parser has already classified the command. A
            // foreign 64-bit plugin never contributes to this session.
            let kind = arg as u32 >> 24;
            if (2..=5).contains(&kind) {
                bump(row.get_mut(kind as usize)?);
            }
            let refresh = matches!(kind, 2 | 3) && flags & 6 == 2;
            Some(kind as i32 | (i32::from(refresh) << 8))
        }
        3 => {
            if !(0..LIMIT).contains(&row[6]) {
                row[6] = 0;
            }
            bump(&mut row[6]);
            Some(row[6])
        }
        _ => None,
    }
}

pub(super) fn checkpoint(rx: i32, kind: i32) -> i32 {
    i32::from(rx <= 64 || rx & 31 == 0 || kind == 0x636d6e64)
}

// mode -1 is a superseded reference, 0 a plain update, 1 rotation,
// 2 the currently bound object and 3 the just-ended generation.
pub(super) fn publish(mode: i32, sampled: i32, current: i32, expected: i64) -> i32 {
    i32::from(match mode {
        0 | 1 => sampled >= current,
        2 => sampled == current,
        3 => expected > 0 && expected == i64::from(current) && sampled.wrapping_add(1) == current,
        _ => false,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn session_counters_decide_checkpoints_before_the_other_lane_advances() {
        let mut row = [0; 7];
        for n in 1..=201 {
            let action = traffic(0, 0, n - 1, &mut row, 0).unwrap();
            assert_eq!(action & 1 != 0, n <= 64 || n % 32 == 0);
            assert_eq!(action & 2 != 0, n <= 200);
        }
        assert_eq!(traffic(0, 0x636d6e64, 201, &mut row, 0), Some(1));
        for n in [0, 1, 3, 6, 8] {
            assert!(traffic(1, 0, 0, &mut [0; 8][..n], 0).is_none());
        }
        let before = row;
        for foreign in [1, -1, 1i64 << 32, i64::MAX] {
            assert!(traffic(2, 4 << 24, 3, &mut row, foreign).is_none());
        }
        assert!(traffic(2, 4 << 24, 0, &mut row, 0).is_none());
        assert_eq!(row, before);
        for n in 0..=6 {
            for f in [1, 3, 5, 7] {
                let result = traffic(2, n << 24 | 0xffff, f, &mut row, 0).unwrap();
                assert_eq!(result & 255, n);
                assert_eq!(result >= 256, f == 3 && (2..=3).contains(&n));
            }
        }
        assert_eq!(row, [202, 0, 4, 4, 4, 4, 0]);
        row[1] = LIMIT;
        row[6] = LIMIT - 1;
        traffic(1, 0, 0, &mut row, 0).unwrap();
        assert_eq!(row[1], LIMIT);
        assert_eq!(traffic(3, 0, 0, &mut row, 0), Some(LIMIT));
        assert_eq!(traffic(3, 0, 0, &mut row, 0), Some(1));
    }
    #[test]
    fn bound_and_versioned() {
        let mut out = [0; BYTES];
        let mut fields = [i32::MAX, -1, -2, 3, 4, 5, 6, 7, 0xffffff, 0xffff, 3];
        let n = render(6, &fields, &mut out).unwrap();
        assert_eq!(&out[..n], b"2 99999999 3 0 3 4 5 6 7 16777215 65535 3\n");
        for i in 0..11 {
            assert_eq!(render(6, &fields[..i], &mut out).is_some(), i == 8);
        }
        for i in 8..=10 {
            fields[i] += 1;
            assert_eq!(render(6, &fields, &mut out), None);
            fields[i] -= 1;
        }
        assert_eq!(render(6, &fields, &mut out[..n - 1]), None);
        assert_eq!(checkpoint(64, 0), 1);
        assert_eq!(checkpoint(65, 0), 0);
        assert_eq!(checkpoint(96, 0), 1);
        assert_eq!(checkpoint(97, 0x636d6e64), 1);
        assert_eq!(publish(-1, 5, 5, 0), 0);
        assert_eq!(publish(1, 4, 5, 0), 0);
        assert_eq!(publish(3, 5, 5, 4), 0);
        assert_eq!(publish(3, 4, 5, 5), 1);
    }
    #[test]
    fn ordered_seat_notification_rejects_duplicate_and_oversized_identifiers() {
        let mut row = [0;52];
        let mut text = [0;BYTES];
        row[..16].copy_from_slice(&[1042,2,0,3,571,1,0,1,1027,1,0,0,1034,2,1,1]);
        let n = notification(&mut row,&mut text).unwrap();
        assert_eq!(&text[..n],b"1042=3 571=true 1027=false 1034=4294967297");
        assert_eq!(row[13], 0b010101);
        assert_eq!((row[1],row[4],row[8],row[12]),(0,-1,3,1));
        assert_eq!(reading(2,i64::MAX), -1);
        row.fill(0);
        row[..8].copy_from_slice(&[1026,2,0,1,1026,1,0,1]);
        assert!(notification(&mut row,&mut text).is_none());
        row[4] = 123456;
        assert!(notification(&mut row,&mut text).is_none());
    }

    #[test]
    fn seat_index_aggregation_unknowns_and_limits() {
        let mut list = [0; 13];
        assert_eq!(ids(&mut list), Some(1));
        for (i, id) in list.into_iter().enumerate() {
            assert_eq!(request::seat(i64::from(id)), Some(i as i32));
        }
        let mut v = [0; 37];
        let mut out = [0; BYTES];
        for steps in 0..=127 {
            v[1] = 0x3fffff;
            v[2] = steps;
            assert_eq!(update(0, 0, 0, &mut v, 0), Some(1));
            let n = render(5, &v, &mut out).unwrap();
            assert!(
                out[..n].ends_with(b"tx=-1,-1,0\nsent=-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1\n")
            );
        }
        assert_eq!(update(0, 1, 0, &mut v, 0), Some(1));
        assert_eq!(v[1], 0);
        assert_eq!(update(1, 1, 256, &mut v, 0), Some(1));
        assert_eq!(update(1, 1, 1024, &mut v, 0), Some(1));
        assert_eq!(v[4], 1280);
        assert_eq!(update(1, 2, 1, &mut v, 0), None);
        assert_eq!(update(1, 1, 8192, &mut v, 0), None);
        v[7] = COUNTER;
        assert_eq!(update(2, 0, 1, &mut v, 1042 + (1 << 32)), None);
        assert_eq!(update(2, 0, 4, &mut v, 1042), Some(1));
        assert_eq!(v[6..8], [-1, COUNTER]);
        v[24..27].copy_from_slice(&[-5, 3, 4]);
        assert_eq!(update(3, -1, 0, &mut v, 0), Some(1));
        assert_eq!(v[8..14], [-1, 0, 1, -1, 3, -1]);
        assert_eq!(render(5, &v[..36], &mut out), None);
    }
}
