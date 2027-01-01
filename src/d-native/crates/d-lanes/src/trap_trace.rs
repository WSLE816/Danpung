// SPDX-License-Identifier: GPL-3.0-or-later
//! Two numeric records guarded by the existing Binder and logging monitors.
// No callback or moving bar depends on the diagnostic record.
use d_kitkat_rt::numeric_line::Line;
const MAX: i32 = 99_999_999;
const FIELDS: [usize; 16] = [0, 1, 2, 3, 4, 5, 6, 7, 9, 10, 11, 13, 17, 18, 19, 21];

fn advance(n: &mut i32) {
    *n = if *n >= MAX { 1 } else { n.saturating_add(1) };
}

fn prepare(zone: bool, words: &mut [i32]) -> Option<i32> {
    let [yields, runs, active, calls, first, _, bar, _, snapshot, row @ ..] = words else {
        return None;
    };
    if row.len() != 22 {
        return None;
    }
    if zone {
        if !super::warning::zone(row) {
            *active = 0;
            return Some(0);
        }
        if *active == 0 {
            *active = 1;
            advance(runs);
            *calls = 0;
        }
        if *first != 0 {
            *calls = calls.saturating_add(1).min(MAX);
        }
        *first = *runs;
    } else {
        if *first != 0 {
            advance(yields);
        }
        *first = *yields;
    }
    *snapshot = *calls;
    Some(i32::from(*bar > 0))
}

fn changed<const N: usize>(old: &mut [i32; N], next: [i32; N]) -> bool {
    let diff = old.iter().zip(&next).fold(0, |acc, (a, b)| acc | (a ^ b));
    *old = next;
    diff != 0
}

fn build(
    op: i32,
    state: &mut [i32],
    v: &[i32],
    generation: i32,
    line: &mut Line<'_>,
) -> Option<bool> {
    let (r, tail) = state.split_first_chunk_mut::<6>()?;
    let (l, tail) = tail.split_first_chunk_mut::<6>()?;
    let (held, tail) = tail.split_first_chunk_mut::<4>()?;
    let (zoned, tail) = tail.split_first_chunk_mut::<4>()?;
    let [result_seq, seq] = tail else {
        return None;
    };
    let &[a, b, c, d, e, ref row @ ..] = v else {
        return None;
    };
    if op == 87 {
        let before = b.clamp(-1, 255);
        let after = c.clamp(-1, 255);
        if !changed(r, [1, a, before, after, d, e]) {
            return Some(false);
        }
        advance(result_seq);
        line.field(b"barresult v=1 seq=", *result_seq)?;
        line.field(b" path=", a)?;
        line.field(b" old=", before)?;
        line.field(b" new=", after)?;
        line.field(b" why=", d)?;
        line.field(b" tx=", e)?;
        return Some(true);
    }
    let bar = c.clamp(-1, 100);
    let (event, stock, zone) = match op {
        88 => {
            let fresh = changed(l, [generation, a, b, bar, d, e]);
            if !fresh && *seq != 0 {
                return Some(false);
            }
            (a, d, e)
        }
        89 => {
            if !changed(held, [generation, a, b, c]) {
                return Some(false);
            }
            // A held record interrupts duplicate suppression of ordinary events.
            *l = [0, -1, 0, 0, 0, 0];
            (18, 1, 1)
        }
        90 => {
            if !changed(zoned, [generation, a, b, c]) {
                return Some(false);
            }
            (19, 1, 0)
        }
        _ => return None,
    };
    advance(seq);
    line.field(b"trapbar v=1 seq=", *seq)?;
    line.field(b" ev=", event)?;
    line.field(b" path=", b)?;
    line.field(b" bar=", bar)?;
    line.field(b" stock=", stock)?;
    line.field(b" zone=", zone)?;
    if op == 90 {
        line.field(b" own=", i32::from(d != 0))?;
        line.field(b" calls=", e.clamp(0, MAX))?;
    }
    if op != 88 {
        for i in FIELDS {
            if i == 2 && op == 89 {
                continue;
            }
            line.field(b" f", i as i32)?;
            line.field(b"=", (*row.get(i)?).clamp(-MAX, MAX))?;
        }
    }
    Some(true)
}

// Android may copy only the permitted prefix. In particular, byte 5 of
// a turn list already belongs to the road name. The input port 0 is the
// stock integer switch, distinct from the numbered send/parser hooks.
fn hud_layout(kind: i32, port: i32) -> Option<(i32, i32, usize)> {
    Some(match (port, kind) {
        (1..=6, 0) => (port, port, 22),
        (1..=3 | 8, 1) => (7i32.wrapping_add(port), port, 5),
        (3, 3) => (16, 3, 8),
        (3, 12) => (17, 3, 8),
        (8, 3) => (18, 8, 8),
        (8, 12) => (19, 8, 8),
        (1..=2, 2) => (20i32.wrapping_add(port), port, 9),
        (0, 0x17ea) => (24, 4, 9),
        (0, 0x17e6) => (25, 4, 4),
        (0, 0x17e4) => (26, 4, 10),
        (0, 0x17e5) => (27, 4, 10),
        (0, 0x17e9) => (28, 4, 10),
        (0, 0x17ec) => (29, 4, 10),
        _ => return None,
    })
}

pub(super) fn hud_input(kind: i64, port: i64) -> Option<i32> {
    let (slot, _, limit) = hud_layout(kind.try_into().ok()?, port.try_into().ok()?)?;
    Some(slot | ((limit as i32) << 5))
}

fn hud(
    state: &mut [i32],
    buf: &mut [i32],
    generation: i32,
    now: i64,
    line: &mut Line<'_>,
) -> Option<bool> {
    let [seq, gen, lo, hi, skip, count, last @ ..] = state else {
        return None;
    };
    let &[kind, port, received, proj, ref input @ ..] = &*buf else {
        return None;
    };
    let (key, path, limit) = hud_layout(kind, port)?;
    if received < 0 || !(-1..=1).contains(&proj) {
        return None;
    }
    let mut row = [-1; 24];
    let (label, offset): (&[u8], usize) = match key {
        1..=6 => {
            row[0] = received.min(22);
            (b"hudtrap", 1)
        }
        8..=15 => {
            row[0] = received.min(255);
            (b"hudturn", 1)
        }
        16..=19 => {
            row[0] = kind;
            row[1] = received.min(8);
            (b"hudpe", 2)
        }
        21..=24 => {
            row[0] = 0;
            row[1] = received.min(16);
            (b"hudsub2c", 2)
        }
        25 => (b"hudremain", 0),
        26..=29 => {
            row[0] = kind;
            row[1] = received.min(16);
            (b"hudint", 2)
        }
        _ => return None,
    };
    let copied = (received as usize).min(limit);
    let mut dest = row.get_mut(offset..)?.iter_mut();
    for &number in input.get(..copied)? {
        if (8..20).contains(&key) && !(0..=255).contains(&number) {
            return None;
        }
        *dest.next()? = number.clamp(-MAX, MAX);
    }
    let end = offset.checked_add(limit)?;
    *row.get_mut(end)? = proj;
    let values = row.get(..=end)?;
    let len = values.len() as i32;
    let dest = last.get_mut(..len as usize)?;
    let previous = *gen == generation && *count == len;
    if previous && dest.iter().zip(values).fold(0, |d, (a, b)| d | (a ^ b)) == 0 {
        return Some(false);
    }
    let at = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    if previous && (0..200).contains(&now.saturating_sub(at)) {
        *skip = skip.saturating_add(1).min(9999);
        return Some(false);
    }
    if !previous {
        *skip = 0;
    }
    *gen = generation;
    *lo = now as i32;
    *hi = (now >> 32) as i32;
    *count = len;
    dest.copy_from_slice(values);
    advance(seq);
    line.add(label)?;
    line.field(b" v=1 seq=", *seq)?;
    line.field(b" path=", path)?;
    let (proj, row) = values.split_last()?;
    let (prefix, rest) = match key {
        0..=15 => {
            let (n, data) = row.split_first()?;
            if key < 7 {
                line.field(b" n=", *n)?;
                (b'f', data)
            } else {
                line.field(b" len=", *n)?;
                (b'b', data)
            }
        }
        25 => {
            let &[dist, unit, dec, tg] = row else {
                return None;
            };
            line.field(b" dist=", dist)?;
            line.field(b" unit=", unit)?;
            line.field(b" dec=", dec)?;
            line.field(b" tg=", tg)?;
            (b'a', &[] as &[i32])
        }
        _ => {
            let ([first, second], data) = row.split_first_chunk::<2>()?;
            if key < 20 {
                line.field(b" id=", *first)?;
                line.field(b" len=", *second)?;
                (b'b', data)
            } else {
                if key >= 26 {
                    line.field(b" type=", *first)?;
                    line.field(b" n=", *second)?;
                }
                (b'a', data)
            }
        }
    };
    for (i, &value) in rest.iter().enumerate() {
        line.field(&[b' ', prefix], i as i32)?;
        line.field(b"=", value)?;
    }
    line.field(b" proj=", *proj)?;
    line.field(b" skip=", *skip)?;
    *skip = 0;
    Some(true)
}

fn junction(state: &mut [i32], buf: &[i32], generation: i32, line: &mut Line<'_>) -> Option<bool> {
    let [seq, gen, last @ ..] = state else {
        return None;
    };
    let [ev, a, b, kind, lanes, exit, side, mode, meters, link, set, why] =
        *buf.first_chunk::<12>()?;
    let values = [
        ev,
        a.clamp(-1, 65535),
        b.clamp(-1, 65535),
        kind.clamp(-1, 255),
        lanes.clamp(0, 8),
        exit.clamp(0, 2),
        side,
        mode,
        meters.clamp(-1, MAX),
        link.clamp(-1, 65535),
        set.clamp(-1, 65535),
        why,
    ];
    if !changed(last.first_chunk_mut::<12>()?, values) && *gen == generation && *seq != 0 {
        return Some(false);
    }
    *gen = generation;
    advance(seq);
    line.field(b"hudjv v=1 seq=", *seq)?;
    let names: [&[u8]; 12] = [
        b" ev=", b" a=", b" b=", b" type=", b" lanes=", b" exit=", b" side=", b" mode=", b" m=",
        b" li=", b" si=", b" why=",
    ];
    for (label, value) in names.into_iter().zip(values) {
        line.field(label, value)?;
    }
    Some(true)
}

// Preserve the binary32 product and java.lang.Math.round tie direction.
// The signed lower bound of each field is -1, including non-finite inputs.
fn rounded(raw: i32, factor: f32, maximum: i32) -> i32 {
    let f = f32::from_bits(raw as u32);
    if !f.is_finite() {
        return -1;
    }
    let scaled = f * factor;
    if scaled < -0.5 {
        return -1;
    }
    let whole = scaled as i32;
    whole
        .saturating_add(i32::from(scaled - whole as f32 >= 0.5))
        .min(maximum)
}

fn tbt(state: &mut [i32], buf: &[i32], generation: i32, line: &mut Line<'_>) -> Option<bool> {
    let [seq, gen, last @ ..] = state else {
        return None;
    };
    let [path, kind, side, direction, distance, a5, a6, unit, bar, error] =
        *buf.first_chunk::<10>()?;
    if !(1..=5).contains(&path) {
        return None;
    }
    let values = [
        kind.clamp(-1, 65535),
        side.clamp(-1, 65535),
        rounded(direction, 1.0, 3600),
        rounded(distance, 10.0, 100_000_000),
        a5.clamp(-65536, 65536),
        a6.clamp(-65536, 65536),
        unit.clamp(-1, 255),
        bar.clamp(-1, 255),
        error.clamp(-16, 16),
    ];
    let initialized = *last.get(9)? != 0;
    if !changed(last.first_chunk_mut::<9>()?, values) && *gen == generation && initialized {
        return Some(false);
    }
    *last.get_mut(9)? = 1;
    *gen = generation;
    advance(seq);
    line.field(b"tbtout v=1 seq=", *seq)?;
    line.field(b" path=", path)?;
    let names: [&[u8]; 9] = [
        b" type=", b" side=", b" dir=", b" d10=", b" a5=", b" a6=", b" unit=", b" bar=", b" err=",
    ];
    for (name, value) in names.into_iter().zip(values) {
        line.field(name, value)?;
    }
    Some(true)
}

// One class-loader-local journal contains a small transfer window and
// native-owned histories. Only the current history and window cross JNI.
pub(super) fn journal(
    op: i32,
    array: &d_kitkat_rt::jni::IntArray<'_>,
    generation: i32,
    arg: i64,
) -> Option<i32> {
    use core::mem::MaybeUninit;
    match (op, array.length()) {
        (214, 308) => {
            // Reset the three OEM histories, never the AA/CarPlay ones or
            // the shared line number. A projected run may suppress the
            // corresponding log line without suppressing this boundary.
            array.write(128 + 3 * 30, &[0; 90]).ok()?;
            return Some(1);
        }
        (91, 1028) | (126, 308) => {}
        _ => return None,
    }
    let mut buffer = [MaybeUninit::uninit(); 128];
    let row: &mut [i32; 128] = array.read(0, &mut buffer).ok()?.try_into().ok()?;
    let slot = if op == 126 {
        if !(1..=5).contains(&row[30]) {
            return None;
        }
        row[30]
    } else {
        hud_layout(row[30], row[31])?.0
    };
    let at = 128i32.checked_add(slot.checked_mul(30)?)?;
    let id = row[0];
    let mut previous = [MaybeUninit::uninit(); 30];
    let history = array.read(at, &mut previous).ok()?;
    row.first_chunk_mut::<30>()?
        .copy_from_slice(history.first_chunk::<30>()?);
    row[0] = id;
    let n = dispatch(op, row, generation, arg)?;
    array.write(at, row.first_chunk::<30>()?).ok()?;
    array.write(0, row).ok()?;
    Some(n)
}

pub(super) fn dispatch(op: i32, words: &mut [i32], generation: i32, now: i64) -> Option<i32> {
    if matches!(op, 85 | 86) {
        return prepare(op == 86, words);
    }
    if words.len() != 128 {
        return None;
    }
    let (state, buf) = words.split_at_mut_checked(if op >= 91 { 30 } else { 22 })?;
    let mut text = [0u8; 400];
    let mut line = Line(&mut text, 0);
    let wrote = match op {
        126 => tbt(state, buf, generation, &mut line)?,
        91 => hud(state, buf, generation, now, &mut line)?,
        92 => junction(state, buf, generation, &mut line)?,
        _ => build(op, state, buf, generation, &mut line)?,
    };
    if !wrote {
        return Some(0);
    }
    if op == 126 {
        line.field(b" win=", now.clamp(0, 1000) as i32)?;
    }
    line.pack(buf)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn tbt_uses_ties_towards_positive_infinity_and_filters_duplicate_rows() {
        for (value, expect) in [
            (-0.5f32, 0),
            (-0.6, -1),
            (0.5, 1),
            (29.5, 30),
            (f32::NAN, -1),
            (f32::INFINITY, -1),
        ] {
            assert_eq!(rounded(value.to_bits() as i32, 1.0, 3600), expect);
        }
        let mut words = [0; 128];
        for (generation, expected) in [(0, 1), (0, 0), (1, 2)] {
            words[30..40].copy_from_slice(&[
                2,
                13,
                0,
                0,
                942.55f32.to_bits() as i32,
                0,
                0,
                1,
                90,
                0,
            ]);
            assert_eq!(
                dispatch(126, &mut words, generation, 350).unwrap() > 0,
                expected > 0
            );
            if expected != 0 {
                assert_eq!(words[0], expected);
            }
        }
    }
    #[test]
    fn only_oem_events_may_name_a_hud_record() {
        for id in 0..=65535 {
            let allowed = matches!(id, 0x17e4..=0x17e6 | 0x17e9 | 0x17ea | 0x17ec);
            assert_eq!(hud_input(id, 0).is_some(), allowed);
        }
        for path in [1, 2, 3, 8] {
            assert_eq!(hud_input(1, path).unwrap() >> 5, 5);
        }
        assert_eq!(hud_input(0x17e9, 2), None);
        assert_eq!(hud_input(12, 3).unwrap() >> 5, 8);
        let mut row = [0; 128];
        row[30..34].copy_from_slice(&[0, 1, 22, -1]);
        row[34..56].fill(i32::MIN);
        row[0] = 99_999_998;
        let n = dispatch(91, &mut row, 0, 20).unwrap();
        assert!((1..=392).contains(&n));
        let mut v = [0; 128];
        v[30..34].copy_from_slice(&[1, 3, 50, 0]);
        v[34..39].copy_from_slice(&[1, 2, 3, 4, 5]);
        let bytes = dispatch(91, &mut v, 0, 22).unwrap() as usize;
        let wire = v[30..]
            .iter()
            .flat_map(|n| n.to_le_bytes())
            .take(bytes)
            .collect::<std::vec::Vec<_>>();
        assert_eq!(
            wire,
            b"hudturn v=1 seq=1 path=3 len=50 b0=1 b1=2 b2=3 b3=4 b4=5 proj=0 skip=0"
        );
    }

    #[test]
    fn hud_suppression_does_not_publish_skipped_samples() {
        let mut v = [0; 128];
        let mut emit = |g, now, metres| {
            v[30..38].copy_from_slice(&[0x17e6, 0, 4, 1, metres, 0, 0, 0]);
            let n = dispatch(91, &mut v, g, now).unwrap();
            v[30..]
                .iter()
                .flat_map(|v| v.to_le_bytes())
                .take(n as usize)
                .collect::<std::vec::Vec<u8>>()
        };
        assert!(emit(1, 100, 140).ends_with(b"proj=1 skip=0"));
        assert!(emit(1, 200, 140).is_empty());
        assert!(emit(1, 299, 130).is_empty());
        assert!(emit(1, 300, 120).ends_with(b"dist=120 unit=0 dec=0 tg=0 proj=1 skip=1"));
        assert!(!emit(2, 301, 120).is_empty());
        assert!(!emit(2, 298, 100).is_empty());
    }

    #[test]
    fn events_belong_to_their_record_and_generation() {
        let mut v = [0; 128];
        let mut emit = |op, g, values: [i32; 5]| {
            v[22..].fill(0);
            v[22..27].copy_from_slice(&values);
            let n = dispatch(op, &mut v, g, 0).unwrap();
            v[22..]
                .iter()
                .flat_map(|v| v.to_le_bytes())
                .take(n as usize)
                .collect::<std::vec::Vec<u8>>()
        };
        let a = [4, 1, 120, 1, 0];
        assert_eq!(
            emit(88, 0, a),
            b"trapbar v=1 seq=1 ev=4 path=1 bar=100 stock=1 zone=0"
        );
        assert!(emit(88, 0, a).is_empty());
        assert!(emit(90, 0, a).starts_with(b"trapbar v=1 seq=2 ev=19"));
        assert!(emit(88, 0, a).is_empty());
        assert!(emit(89, 0, a).ends_with(b" f21=0"));
        assert!(!emit(88, 0, a).is_empty());
        assert!(!emit(88, 1, a).is_empty());
        assert_eq!(
            emit(87, 1, a),
            b"barresult v=1 seq=1 path=4 old=1 new=120 why=1 tx=0"
        );
        assert!(emit(87, 2, a).is_empty());
        assert!(dispatch(88, &mut [], 0, 0).is_none());
    }
}
