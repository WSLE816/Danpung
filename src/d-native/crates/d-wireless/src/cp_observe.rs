// SPDX-License-Identifier: GPL-3.0-or-later
//! CP structural diagnostics. No paths, labels or raw frame bytes cross JNI.
//! The VM owns one session vector per reader and resets it on route teardown.
use crate::tbt_packet;

const MAX: i32 = 99_999_999;
const IDLE: i64 = 60_000;

fn elapsed(state: &[i32], now: i64) -> i64 {
    let [_, hi, lo, ..] = state else {
        return -1;
    };
    now.saturating_sub((i64::from(*hi) << 32) | i64::from(*lo as u32))
}
fn mark(state: &mut [i32], now: i64) {
    if let [_, hi, lo, ..] = state {
        *hi = (now >> 32) as i32;
        *lo = now as i32;
    }
}

fn increment(n: i32) -> i32 {
    n.saturating_add(1).min(MAX)
}

/// Header 0..9 is the last committed observation. 10..17 holds this
/// message across chunks, followed by packed (id, optional integer).
fn sample(kind: i32, n: i32, done: i32, data: &mut [i32], now: i64) -> Option<i64> {
    if !matches!(kind, 7 | 8) || !matches!(done, 0 | 1) {
        return None;
    }
    let (s, rows) = data.split_first_chunk_mut::<18>()?;
    for &field in rows.get(..usize::try_from(n).ok()?)? {
        let id = field >> 17;
        let value = (field & 0x1ffff).wrapping_sub(1);
        if kind == 7 {
            let index = match id {
                1 => 0,
                2 => {
                    s[17] = 1;
                    continue;
                }
                15..=18 => id.wrapping_sub(14),
                _ => continue,
            };
            let bit = 1 << index;
            s[10] |= bit;
            if value < 0 {
                s[11] |= bit;
            } else {
                *s.get_mut(12usize.checked_add(index as usize)?)? = value;
            }
        } else {
            match id {
                1 if value < 0 => s[11] |= 1,
                1 => s[12] = value,
                12 => {
                    s[13] = s[13].saturating_add(1);
                    if value < 0 {
                        s[11] |= 2;
                    } else if s[14] < 0 {
                        s[14] = value;
                    }
                }
                _ => {}
            }
        }
    }
    if done == 0 {
        return Some(0);
    }
    s[0] = increment(s[0]);
    let first = s[0] == 1;
    let due = first || elapsed(s, now) >= IDLE;
    let mut result = 0;
    if kind == 7 {
        if first {
            s[3..8].fill(-1);
        }
        let mut changed = false;
        let (prior, input) = s.split_at_mut_checked(12)?;
        for (before, &value) in prior.get_mut(3..8)?.iter_mut().zip(input.iter()) {
            if value >= 0 {
                changed |= *before != value;
                *before = value;
            }
        }
        // A cached route state cannot prove the presence of item 2.
        if s[10] & 1 != 0 && s[11] == 0 {
            if s[3] == 0 {
                s[9] = 0;
            }
            if s[3] == 1 && s[17] != 0 && s[9] == 0 {
                s[9] = 1;
                result = 2;
            }
        }
        if due || changed || s[11] != s[8] {
            s[8] = s[11];
            result |= 1;
        }
    } else if due
        || (s[13] > 0
            && s[3..6]
                .iter()
                .zip(&s[12..15])
                .fold(0, |d, (a, b)| d | (a ^ b))
                != 0)
    {
        s.copy_within(12..15, 3);
        result = 1;
    }
    if result & 1 != 0 {
        mark(s, now);
    }
    Some(result)
}

/// A complete signature is compared with *both* the previous input and
/// the previous published signature. Only the latter drives rate limiting.
fn signature(n: i32, done: i32, data: &mut [i32], now: i64) -> Option<i64> {
    let (s, rows) = data.split_first_chunk_mut::<30>()?;
    for &field in rows.get(..usize::try_from(n).ok()?)? {
        if field == -1 {
            continue;
        }
        let id = (field >> 8).wrapping_sub(1);
        let ty = field & 255;
        if (0..=30).contains(&id) {
            let bit = 1 << id;
            s[22] |= bit;
            let slot = match ty {
                255 => continue, // 0x5204 component and text: count IDs only
                10 => 24,
                11 => 25,
                t if tbt_packet::valid_type(0, t, 2) => 23,
                _ => 26,
            };
            *s.get_mut(slot)? |= bit;
        } else {
            if s[27] == 0 {
                s[28] = id;
            }
            s[27] = s[27].saturating_add(1);
        }
    }
    if done == 0 {
        return Some(0);
    }
    let first = s[0] == 0;
    if !first
        && s[5..13]
            .iter()
            .zip(&s[21..29])
            .fold(0, |d, (a, b)| d | (a ^ b))
            != 0
    {
        s[4] = s[4].saturating_add(1).min(65535);
    }
    s.copy_within(21..29, 5);
    s[3] = increment(s[3]);
    let age = elapsed(s, now);
    let gap = if s[13..21]
        .iter()
        .zip(&s[21..29])
        .fold(0, |d, (a, b)| d | (a ^ b))
        == 0
    {
        300_000
    } else {
        30_000
    };
    if !first && (0..gap).contains(&age) {
        return Some(0);
    }
    s[0] = 1;
    s.copy_within(21..29, 13);
    mark(s, now);
    let count = i64::from(s[3]) | (i64::from(s[4]) << 32);
    s[3] = 0;
    s[4] = 0;
    Some(count)
}

fn unknown(kind: i32, id: i32, value: i32, data: &mut [i32]) -> Option<i64> {
    let row = <&mut [i32; 50]>::try_from(data).ok()?;
    if !(0..=2).contains(&kind) || !(0..16).contains(&row[0]) || !(0..=16).contains(&row[1]) {
        return None;
    }
    let [lines, kept, rows @ ..] = row;
    let count = *kept as usize;
    let slots = rows.as_chunks_mut::<3>().0;
    let found = slots
        .get(..count)?
        .iter()
        .position(|[m, i, _]| *m == kind && *i == id)
        .unwrap_or(count);
    let slot = slots.get_mut(found)?;
    if found == count {
        *kept = kept.saturating_add(1);
    } else if slot[2] == value {
        return Some(0);
    }
    *slot = [kind, id, value];
    *lines = lines.saturating_add(1);
    Some(1)
}

fn opt(x: i32) -> i32 {
    x.clamp(-1, 65535)
}
fn flag(x: i32) -> i32 {
    if matches!(x, 0 | 1) {
        x
    } else {
        -1
    }
}
fn member(x: i32, max: i32) -> i32 {
    if x == 0 || x == max {
        x
    } else {
        -1
    }
}

// Fixed field order. Invalid enum values are normalized before formatting.
fn schema(stage: i32, fields: &mut [i32]) -> Option<&'static [u8]> {
    Some(match (stage, fields) {
        (1, [event, v, ids, limit, slots, result]) if matches!(*event, 1 | 2) => {
            *v = flag(*v);
            *ids = member(*ids, 3);
            *limit = member(*limit, 64);
            *slots = flag(*slots);
            *result = flag(*result);
            b"event value ids limit slots result"
        }
        (2, [bound, 122, obj, ready]) if (1..=3).contains(bound) => {
            if !(0..=3).contains(obj) {
                *obj = 3;
            }
            if !(-1..=15).contains(ready) {
                *ready = -1;
            }
            b"boundary code object ready"
        }
        (4, [items, matches, lanes]) => {
            *items = (*items).clamp(0, 65535);
            *matches = (*matches).clamp(0, 65535);
            *lanes = opt(*lanes);
            b"items matches lanes"
        }
        (5, [idx, st, na, nh]) if (0..16).contains(idx) => {
            if !(-1..=2).contains(st) {
                *st = 3;
            }
            *na = opt(*na);
            *nh = opt(*nh);
            b"index status angles highlights"
        }
        (7, [_, _, _, _, _, _, _, _, _]) => {
            b"msgs items fresh failed state visible index total shown"
        }
        (8, [_, _, _, _, _]) => b"msgs item1 linked failed first",
        (9, [_, _, _, _]) => b"idx of kind id",
        (10, [_, _, _, _, _, _, _, unk, _, _, _]) => {
            *unk = (*unk).min(65535);
            b"recv bound cur stored lanes act why unk uid ulen wid"
        }
        (11, [idx, st, pos, na, _, _, _, nh, _, _, _, _]) if (0..16).contains(idx) => {
            *st = opt(*st);
            *pos = opt(*pos);
            *na = (*na).clamp(0, 3);
            *nh = (*nh).clamp(0, 3);
            b"index st pos na a0 a1 a2 nh h0 h1 h2 ok"
        }
        (12, [_, _, _, _, _, _, _, _, _, _, _]) => b"msg n ids tint tstr tbyt toth hi hid rep chg",
        (13, [_, id, ty, _, _, val, _]) => {
            *id = opt(*id);
            *ty = (*ty).clamp(-1, 255);
            *val = (*val).clamp(-MAX, MAX);
            b"msg id type cnt len v0 vok"
        }
        (14, [_, _, _, _, _, _, _]) => b"comp index count state rem m derived",
        (15, [comp, idx, kind, input, out, why]) => {
            *comp = opt(*comp);
            *idx = opt(*idx);
            *kind = (*kind).clamp(0, 5);
            *input = opt(*input);
            *out = (*out).clamp(0, 65535);
            *why = (*why).clamp(0, 4);
            b"comp index kind in out why"
        }
        (18, [1, 1]) => b"active item2",
        _ => return None,
    })
}

// Only the available prefix of each OEM array was copied. A missing angle
// is distinct from a real 32767, which saturates to 32766.
fn raw_angles(row: &mut [i32]) -> Option<&mut [i32]> {
    let (fields, available) = row.split_first_chunk_mut::<12>()?;
    let &[a, h] = &*available else {
        return None;
    };
    for (pos, n) in [(3, a), (7, h)] {
        let slots = fields.get_mut(pos..)?.first_chunk_mut::<4>()?;
        let [count, values @ ..] = slots;
        if !(0..=3).contains(&n) {
            return None;
        }
        for (k, x) in values.iter_mut().enumerate() {
            *x = if (k as i32) < n.min(*count) {
                (*x).clamp(-32768, 32766)
            } else {
                32767
            };
        }
    }
    Some(fields)
}

// Keep the first sixteen rejected parameters. Extra integer values count
// towards the total but are never copied, iterated or sent to diagnostics.
fn rejected(id: i32, size: i32, data: &mut [i32]) -> Option<i64> {
    let [total, rest @ ..] = data else {
        return None;
    };
    if !(0..=65535).contains(total) || size < 0 || rest.len() != 48 {
        return None;
    }
    let (entries, values) = rest.split_at_mut_checked(32)?;
    let kind = if matches!(id, 0 | 1) { id } else { -1 };
    for (i, [k, v]) in entries
        .as_chunks_mut::<2>()
        .0
        .iter_mut()
        .skip(*total as usize)
        .take(size.max(1) as usize)
        .enumerate()
    {
        *k = kind;
        let raw = *values.get(i)?;
        *v = if size > 0 && (0..=65535).contains(&raw) {
            raw
        } else {
            -1
        };
    }
    *total = total.saturating_add(size.max(1)).min(65535);
    Some(i64::from((*total).min(16)))
}

// Getter choice is based on the observed message kind before Java asks
// the OEM for a value. Item 2 in a route is presence-only.
pub(super) fn getter(stage: i32, id: i32) -> i32 {
    match (stage, id) {
        (7, 2) => 0,
        (7, 1) => 255,
        (7, 15 | 18) => 1,
        (7, 16 | 17) | (8, 1 | 12) => 65535,
        _ => -1,
    }
}

// Select only the getter needed by the OEM entry. A 0x5204 component or
// text field is presence-only: a parameter type probe is not even safe.
pub(super) fn request(stage: i32, id: i32, unknown_count: i32) -> i32 {
    let known = match stage {
        20 => 20,
        21 => 12,
        22 if matches!(id, 0 | 3) => return 0,
        22 => 3,
        _ => return -1,
    };
    if !(0..=known).contains(&id) && unknown_count < 16 {
        3
    } else if getter(stage.wrapping_sub(13), id) > 0 {
        2
    } else {
        1
    }
}

// One bounded pass for both sticky values and type signatures. Batches
// contain only (id,type,first integer); text and payload bytes stay on DiPO.
#[inline(never)]
pub(super) fn batch(
    kind: i32,
    n: i32,
    flags: i32,
    data: &mut [i32],
    items: i64,
    now: i64,
) -> Option<i64> {
    if data.len() != 248 || !(0..=2).contains(&kind) || !(0..=40).contains(&n) {
        return None;
    }
    let (samples, rest) = data.split_at_mut_checked(58)?;
    let (sig, raw) = rest.split_at_mut_checked(70)?;
    let stage = kind.wrapping_add(7);
    let done = i32::from(flags & 2 != 0);
    if flags & 1 != 0 {
        samples.get_mut(10..18)?.copy_from_slice(&[
            0,
            0,
            -1,
            if kind == 1 { 0 } else { -1 },
            -1,
            -1,
            -1,
            0,
        ]);
        sig.get_mut(21..30)?.fill(0);
        *sig.get_mut(21)? = items.clamp(0, 256) as i32;
        *sig.get_mut(28)? = -1;
    }
    let mut used = 0;
    for (i, &[id, ty, value]) in raw.as_chunks::<3>().0.iter().take(n as usize).enumerate() {
        let code = if kind == 2 && matches!(id, 0 | 3) {
            255
        } else if (0..=254).contains(&ty) {
            ty
        } else {
            254
        };
        *sig.get_mut(30usize.checked_add(i)?)? =
            ((id.clamp(-1, 65535).wrapping_add(1)) << 8) | code;
        let max = getter(stage, id);
        if max < 0 {
            continue;
        }
        let read = if max == 0 {
            1
        } else if tbt_packet::valid_type(id, ty, 2) && (0..=max).contains(&value) {
            value.wrapping_add(1)
        } else {
            0
        };
        *samples.get_mut(18usize.checked_add(used)?)? = (id << 17) | read;
        used = used.checked_add(1)?;
    }
    let mut actions = 0;
    if flags & 4 == 0 {
        let counts = signature(n, done, sig, now)?;
        if counts > 0 {
            *sig.get_mut(30)? = counts as i32;
            *sig.get_mut(31)? = (counts >> 32) as i32;
            actions = 4;
        }
    } else {
        *samples.get_mut(11)? = if kind == 0 { 31 } else { 3 };
    }
    if kind != 2 {
        actions |= sample(stage, used as i32, done, samples, now)?;
    }
    if done != 0 {
        // This region only contained the already-consumed item chunk.
        *raw.first_chunk_mut::<3>()? = [kind, items.clamp(0, 65535) as i32, actions as i32];
    }
    Some(actions)
}

// The VM clones the numeric snapshot. Only these fields may be published.
// Neither the item buffer nor caller-supplied text is formatted directly.
fn compact(stage: i32, n: usize, data: &mut [i32]) -> Option<usize> {
    if stage == 1 && n < 6 {
        let fields = match data.get(..n)? {
            [2] => [2, -1, -1, -1, -1, -1],
            [1, 0] => [1, 0, 0, 0, 0, 1],
            [1, _] => [1, 1, 3, 64, 1, 1],
            _ => return None,
        };
        *data.first_chunk_mut::<6>()? = fields;
        return Some(6);
    }
    if n != 248 {
        return Some(n);
    }
    let f = data.first_chunk_mut::<131>()?;
    match (stage, f[128], f[130]) {
        (7, 0, events) if events & 1 != 0 => {
            let fields = [f[0], f[129], f[10], f[11], f[3], f[4], f[5], f[6], f[7]];
            *f.first_chunk_mut::<9>()? = fields;
            Some(9)
        }
        (8, 1, events) if events & 1 != 0 => {
            let fields = [f[0], f[3], f[4], f[11], f[5]];
            *f.first_chunk_mut::<5>()? = fields;
            Some(5)
        }
        (12, kind @ 0..=2, events) if events & 4 != 0 => {
            let tag = if kind == 2 { 4 } else { kind.wrapping_add(1) };
            let fields = [
                tag, f[79], f[80], f[81], f[82], f[83], f[84], f[85], f[86], f[88], f[89],
            ];
            *f.first_chunk_mut::<11>()? = fields;
            Some(11)
        }
        _ => None,
    }
}

/// Words 0..n contain the observation on entry. Emit a full ASCII line
/// and its sequence number in one transaction. A short reply or rejected
/// schema must not advance the caller's counter.
fn render(stage: i32, n: i32, data: &mut [i32], prior: i64) -> Option<i64> {
    let count = compact(stage, usize::try_from(n).ok()?, data)?;
    let fields = data.get_mut(..count)?;
    let fields = if stage == 11 && n == 14 {
        raw_angles(fields)?
    } else {
        fields
    };
    let names = schema(stage, fields)?;
    let mut bytes = [0u8; 255];
    let mut line = d_kitkat_rt::numeric_line::Line(&mut bytes, 0);
    let seq = line.cp_header(prior, stage)?;
    for (key, &value) in names.split(|&c| c == b' ').zip(fields.iter()) {
        line.add(b" ")?;
        line.add(key)?;
        line.field(b"=", value)?;
    }
    let (number, out) = data.split_first_mut()?;
    let n = line.1;
    for (word, &byte) in out.get_mut(..n)?.iter_mut().zip(bytes.iter()) {
        *word = i32::from(byte);
    }
    *number = seq;
    Some(n as i64)
}

pub(super) fn update(
    op: i32,
    kind: i32,
    n: i32,
    arg: i32,
    data: &mut [i32],
    now: i64,
) -> Option<i64> {
    match op {
        55 => render(kind, n, data, now),
        56 => sample(kind, n, arg, data, now),
        57 => signature(n, arg, data, now),
        58 => unknown(kind, n, arg.clamp(-MAX, MAX), data),
        59 => rejected(kind, n, data),
        _ => None,
    }
}

#[cfg(test)]
mod item_tests {
    use super::*;
    #[test]
    fn batched_observations_do_not_read_unrelated_fields_or_alias_wide_ids() {
        for i in [0, 3] {
            assert_eq!(request(22, i, 0), 0);
        }
        assert_eq!(request(20, 2, 0), 1);
        assert_eq!(request(20, 18, 0), 2);
        assert_eq!(request(21, 13, 15), 3);
        assert_eq!(request(21, 13, 16), 1);
        let mut frame = [0; 248];
        frame[128..140].copy_from_slice(&[1, 5, 1, 2, 10, -1, 15, 8, 1, 65537, 8, 3]);
        assert_eq!(batch(0, 4, 1, &mut frame, 5, 10), Some(0));
        frame[128..131].copy_from_slice(&[17, 8, 50]);
        assert_eq!(batch(0, 1, 2, &mut frame, 5, 10), Some(7));
        assert_eq!(&frame[3..8], &[1, 1, -1, 50, -1]);
        assert_eq!(frame[58 + 27], 1);
        assert_eq!(frame[58 + 28], 65535);
        assert_eq!(frame[58 + 22], (1 << 1) | (1 << 2) | (1 << 15) | (1 << 17));
        assert_eq!(batch(0, 41, 3, &mut frame, 42, 10), None);
        let mut lane = [0; 248];
        lane[128..134].copy_from_slice(&[0, 2, -1, 3, 11, -1]);
        assert_eq!(batch(2, 2, 3, &mut lane, 2, 10), Some(4));
        assert_eq!(lane[58 + 22], 9);
        assert_eq!(&lane[58 + 23..58 + 27], &[0; 4]);
    }

    #[test]
    fn hook_and_bucket_records_match_their_scalar_forms() {
        let encode = |stage: i32, src: &[i32]| {
            let mut data = [0; 256];
            data[..src.len()].copy_from_slice(src);
            let count = render(stage, src.len() as i32, &mut data, 7)? as usize;
            Some(data[..=count].to_vec())
        };
        for enabled in [-1, 0, 1] {
            let expected = if enabled == 0 {
                [1, 0, 0, 0, 0, 1]
            } else {
                [1, 1, 3, 64, 1, 1]
            };
            assert!(encode(1, &expected).is_some());
            assert_eq!(encode(1, &[1, enabled]), encode(1, &expected));
        }
        assert_eq!(encode(1, &[2]), encode(1, &[2, -1, -1, -1, -1, -1]));
        assert_eq!(encode(1, &[0]), None);
        for kind in 0..=2 {
            let mut frame = [0; 248];
            frame[128..134].copy_from_slice(&[17, 8, 30, 3, 11, 777]);
            let actions = batch(kind, 2, 3, &mut frame, 2, 100).unwrap();
            assert_ne!(actions & 4, 0);
            let f = &frame;
            let ty = if kind == 2 { 4 } else { kind + 1 };
            assert_eq!(
                encode(12, f),
                encode(
                    12,
                    &[ty, f[79], f[80], f[81], f[82], f[83], f[84], f[85], f[86], f[88], f[89]]
                )
            );
            if actions & 1 != 0 {
                let direct = if kind == 0 {
                    encode(7, &[f[0], 2, f[10], f[11], f[3], f[4], f[5], f[6], f[7]])
                } else {
                    encode(8, &[f[0], f[3], f[4], f[11], f[5]])
                };
                assert!(direct.is_some());
                assert_eq!(encode(7 + kind, f), direct);
            }
            assert_eq!(encode(11, f), None);
            assert_eq!(encode(7 + (kind + 1) % 3, f), None);
        }
    }

    #[test]
    fn diagnostic_commits_only_the_complete_typed_line() {
        let mut data = [0i32; 256];
        data[..11].copy_from_slice(&[5, 0, 1, 2, 3, 4, 5, 65536, -1, -1, 0]);
        let n = render(10, 11, &mut data, 99_999_999).unwrap() as usize;
        assert_eq!(data[0], 1);
        let wire: std::vec::Vec<_> = data[1..=n].iter().map(|n| *n as u8).collect();
        assert_eq!(wire,b"cpdiag v=1 seq=1 stage=10 recv=5 bound=0 cur=1 stored=2 lanes=3 act=4 why=5 unk=65535 uid=-1 ulen=-1 wid=0");
        assert_eq!(render(10, 10, &mut data, 1), None);
        assert_eq!(render(10, 11, &mut data[..11], 2), None);
        assert_eq!(render(100, 0, &mut data, 1), None);
        for (k, n) in [(7, 9), (10, 11), (12, 11), (13, 7)] {
            data.fill(i32::MIN);
            assert!(render(k, n, &mut data, 99_999_998).is_some());
            assert_eq!(data[0], 99_999_999);
        }
    }

    #[test]
    fn missing_short_wide_and_unrepresentable_angles_are_distinct() {
        let mut s = [0, 1, 0, 3, 32767, -40000, 5, 2, 100, 200, 300, 1, 2, 3];
        assert_eq!(
            raw_angles(&mut s).unwrap(),
            [0, 1, 0, 3, 32766, -32768, 32767, 2, 100, 200, 32767, 1]
        );
        s[3] = -1;
        s[12] = 3;
        assert_eq!(raw_angles(&mut s).unwrap()[4..7], [32767; 3]);
        s[13] = 4;
        assert!(raw_angles(&mut s).is_none());
    }
    #[test]
    fn bounded_rejection_records_do_not_walk_past_sixteen_items() {
        let mut frame = [0; 49];
        frame[33..36].copy_from_slice(&[1, -5, 65536]);
        assert_eq!(rejected(1, 3, &mut frame), Some(3));
        assert_eq!(rejected(9, 0, &mut frame), Some(4));
        assert_eq!(&frame[..9], &[4, 1, 1, 1, -1, 1, -1, -1, -1]);
        assert_eq!(rejected(0, i32::MAX, &mut frame), Some(16));
        assert_eq!(frame[0], 65535);
        let before = frame;
        assert_eq!(rejected(1, 99, &mut frame), Some(16));
        assert_eq!(frame, before);
    }
    #[test]
    fn route_item_two_is_never_requested_as_an_integer() {
        for i in -1..=40 {
            assert_eq!(getter(7, i) >= 0, matches!(i, 1 | 2 | 15..=18));
            assert_eq!(getter(8, i) >= 0, matches!(i, 1 | 12));
        }
        assert_eq!(getter(7, 2), 0);
    }
}
