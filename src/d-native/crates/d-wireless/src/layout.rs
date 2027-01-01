// SPDX-License-Identifier: GPL-3.0-or-later
//! Numeric CarPlay session records and PhoneProjection ownership facts.
//! Parsers are bounded by the Android property and diagnostic row sizes.

mod report;
pub(super) mod session;
pub(super) use report::encode as report;
pub(super) use report::gate as theme_gate;

fn decimal(chars: &[i32], width: usize) -> Option<i64> {
    if chars.is_empty() || chars.len() > width || width > 18 {
        return None;
    }
    chars.iter().try_fold(0i64, |v, &ch| {
        (48..=57).contains(&ch).then(|| {
            v.wrapping_mul(10)
                .wrapping_add(i64::from(ch.wrapping_sub(48)))
        })
    })
}

// The manager publishes q<elapsed seconds>. Never accept a signed, padded,
// non-ASCII or future token as permission to clear a two-strike guard.
// Evaluate after the last property read under the same idle-state lock.
pub(super) fn retry(
    depth: i32,
    holds: i32,
    flags: i32,
    row: &[i32],
    now: i64,
    created: i64,
) -> i64 {
    let [113, digits @ ..] = row else { return 0 };
    if depth != 0
        || holds & 4 != 0
        || flags != 0b11_1100
        || created >= 0
        || matches!(digits, [48, _, ..])
    {
        return 0;
    }
    let Some(issued) = decimal(digits, 11) else {
        return 0;
    };
    // 11 decimal digits scaled to milliseconds fit in i64.
    i64::from((0..6000).contains(&now.saturating_sub(issued.wrapping_mul(1000))))
}

fn layout_fields(values: &[i32]) -> bool {
    match values {
        [2, _, _, _, _, _, _, _, _, _, _, _, _, _, mode, selected, role, enabled] => {
            matches!(mode, 0 | 2 | 3) && *selected <= 1 && *role <= 2 && *enabled <= 1
        }
        [2, _, _, _, _, mode, theme, why, saved, offer, known, rx, tx, result] => {
            matches!(mode, 0 | 2..=4)
                && *theme <= 1
                && matches!(why, 0..=5 | 7)
                && *saved <= 3
                && *offer <= 1
                && (*mode != 0 || *theme | *why | *saved | *offer == 0)
                && *known <= 1
                && *rx <= 9999
                && tx <= rx
                && *result <= 6
                && (*known != 0 || *rx | *tx | *result == 0)
        }
        [2, mask, pairs @ ..] if pairs.len() == 8 => {
            *mask <= 127
                && pairs
                    .as_chunks::<2>()
                    .0
                    .iter()
                    .all(|&[live, age]| live <= 1 && age <= 3 && (age != 0 || live == 0))
        }
        _ => true,
    }
}

#[inline(never)]
pub(super) fn record(
    data: &mut [i32],
    count: i32,
    version: i32,
    legacy: i32,
    n: i64,
    first: bool,
) -> Option<i64> {
    if !(1..=201).contains(&n) || !(1..=100).contains(&count) || legacy < 0 || legacy > count {
        return None;
    }
    let mut out = [0; 100];
    let bytes = data.get(..n as usize)?;
    let line = if first {
        let end = bytes.iter().position(|&b| b == 10)?;
        bytes.get(..end)?
    } else {
        let [line @ .., 10] = bytes else { return None };
        if bytes.len() > 200 {
            return None;
        }
        line
    };
    let mut at = 0usize;
    for token in line.split(|&b| b == 32) {
        if at >= count as usize {
            return None;
        }
        let (digits, negative) = match token {
            [45, tail @ ..] if first && at > 0 => (tail, true),
            _ => (token, false),
        };
        if first && digits.len() > 1 && digits.first() == Some(&48) {
            return None;
        }
        let x = decimal(digits, 8)? as i32;
        if negative && x == 0 {
            return None;
        }
        *out.get_mut(at)? = if negative { x.wrapping_neg() } else { x };
        at = at.wrapping_add(1);
    }
    let row = out.get(..at)?;
    let old = legacy != 0 && at == legacy as usize && (legacy == 1 || out[0] == 1);
    if !old
        && (at != count as usize
            || (count > 1 && out[0] != version)
            || (!first && version == 2 && !layout_fields(row)))
    {
        return None;
    }
    data.get_mut(..at)?.copy_from_slice(row);
    Some(at as i64)
}

pub(super) fn gate(data: &mut [i32], arrival: i32) -> Option<i64> {
    let [118, 49, 59, values @ ..] = &*data else {
        return None;
    };
    let mut cells = values.split(|&b| b == 59);
    let mut parsed = [0; 6];
    for value in &mut parsed {
        *value = decimal(cells.next()?, 8)? as i32;
    }
    if cells.next().is_some() || arrival < 0 {
        return None;
    }
    let [_, last, ok, why, first, first_why] = parsed;
    let row = if first >= arrival {
        [first, i32::from(first_why == 0), first_why]
    } else if last >= arrival {
        [last, ok, why]
    } else {
        return None;
    };
    *data.first_chunk_mut::<3>()? = row;
    Some(1)
}

#[derive(Clone, Copy)]
struct Selection {
    sequence: i64,
    time: i64,
    // Explicit CP or AA selection, distinct from later connection activity.
    target: Option<(i64, i64, i64)>,
}

fn selection(bytes: &[i32]) -> Option<Selection> {
    let [118, v @ (49 | 50), 59, body @ ..] = bytes else {
        return None;
    };
    let mut cols = body.split(|&c| c == 59);
    let sequence = decimal(cols.next()?, 8)?;
    let time = decimal(cols.next()?, if *v == 50 { 18 } else { 8 })?;
    let target = if *v == 50 {
        let id = decimal(cols.next()?, 8)?;
        let at = decimal(cols.next()?, 18)?;
        let protocol = decimal(cols.next()?, 8)?;
        match protocol {
            0 if id == 0 && at == 0 => (),
            1 | 2 if sequence > 0 && id > 0 => (),
            _ => return None,
        }
        Some((id, at, protocol))
    } else {
        None
    };
    cols.next().is_none().then_some(Selection {
        sequence,
        time,
        target,
    })
}

fn exempt(start: Option<Selection>, end: Option<Selection>, began: i64, ended: i64) -> bool {
    let last = ended.max(began).saturating_add(1000);
    let first = began.saturating_sub(5000).max(0);
    if let Some((id, at, protocol)) = end.and_then(|s| s.target) {
        if at > last {
            return false;
        }
        return match protocol {
            2 => at >= first,
            1 => {
                at > began
                    && !start
                        .and_then(|s| s.target)
                        .is_some_and(|(old, when, _)| id == old && at == when)
            }
            _ => false,
        };
    }
    if end.is_some_and(|b| start.map_or(b.sequence > 0, |a| a.sequence != b.sequence)) {
        return true;
    }
    [start, end]
        .into_iter()
        .flatten()
        .any(|s| s.sequence > 0 && (first..=last).contains(&s.time))
}

pub(super) fn switched(kind: i32, split: i32, data: &[i32], began: i64, ended: i64) -> Option<i64> {
    let (a, b) = data.split_at_checked(split as usize)?;
    if a.len() > 91 || b.len() > 91 {
        return None;
    }
    let start = selection(a);
    let end = selection(b);
    Some(match kind {
        0 => start?.sequence,
        1 => start.filter(|s| s.sequence > 0)?.time,
        2 => i64::from(exempt(start, end, began, ended)),
        3 => i64::from(start?.target.is_some()),
        4 => i64::from(start?.sequence != end?.sequence),
        _ => return None,
    })
}

// Low byte is the public guard event. The high byte is the strike count.
pub(super) fn health(dur: i32, sync: i32, themed: i32, data: &[i32]) -> Option<i64> {
    let &[transport, owner, switched, live, blocked, mut strikes] = data else {
        return None;
    };
    if !(0..=2).contains(&strikes) {
        return None;
    }
    let event = if transport != 1 || themed != 1 {
        1
    } else if blocked != 0 {
        8
    } else if sync == 1 || (live != 0 && dur >= 60) {
        strikes = 0;
        6
    } else if !(0..=10).contains(&dur) {
        2
    } else if owner == 1 {
        3
    } else if switched == 1 {
        4
    } else if owner < 0 || switched < 0 {
        7
    } else {
        strikes = strikes.wrapping_add(1).min(2);
        if strikes == 2 {
            5
        } else {
            0
        }
    };
    Some(i64::from((strikes << 8) | event))
}

pub(super) fn setup(flags: i32, transport: i32, sync: i32, data: &[i32]) -> Option<i64> {
    let themed = match data {
        [2, _, mask, _, theme, _, latch, ..] if data.len() == 14 => {
            mask & 8 != 0 && *theme > 0 && *latch == 1
        }
        [1, _, mask, _, theme] => mask & 8 != 0 && *theme > 0,
        _ => return None,
    };
    let clean = themed
        && transport == 1
        && sync == 1
        && flags == 7
        && matches!(data, [2, _, _, 1, _, _, _, _, _, _, 1, rx, tx, _] if *tx > 0 && tx <= rx);
    Some(i64::from(themed) | (i64::from(clean) << 1))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_one_canonical_idle_retry_in_its_six_second_window() {
        let text = [113, 51, 53];
        for ms in [i64::MIN, -1, 0, 34999, 35000, 40999, 41000, i64::MAX] {
            assert_eq!(
                retry(0, 0, 60, &text, ms, -1),
                i64::from((35000..41000).contains(&ms))
            );
        }
        for flags in 0..64 {
            assert_eq!(retry(0, 0, flags, &text, 35000, -1), i64::from(flags == 60));
        }
        for (depth, state, started) in [(1, 0, -1), (0, 4, -1), (0, 0, 0)] {
            assert_eq!(retry(depth, state, 60, &text, 35000, started), 0);
        }
        for s in [
            &[113, 43, 51, 53][..],
            &[113, 48, 51, 53],
            &[113, 65299, 65301],
            &[113],
            &[51, 53],
        ] {
            assert_eq!(retry(0, 0, 60, s, 35000, -1), 0);
        }
        assert_eq!(retry(0, 0, 60, &[113, 48], 0, -1), 1);
    }

    #[test]
    fn health_exemptions_and_thresholds() {
        let mut state = [1, 0, 0, 1, 0, 1];
        assert_eq!(health(10, 0, 1, &state), Some(517));
        assert_eq!(health(11, 0, 1, &state), Some(258));
        assert_eq!(health(59, 0, 1, &state), Some(258));
        assert_eq!(health(60, 0, 1, &state), Some(6));
        assert_eq!(health(3, 1, 1, &state), Some(6));
        state[1] = -1;
        assert_eq!(health(5, 0, 1, &state), Some(263));
        state[1] = 1;
        assert_eq!(health(5, 0, 1, &state), Some(259));
        let mut row = [2, 15, 15, 1, 1, 3, 1, 1, 1, 1, 1, 1, 1, 1];
        assert_eq!(setup(7, 1, 1, &row), Some(3));
        row[12] = 0;
        assert_eq!(setup(7, 1, 1, &row), Some(1));
    }

    #[test]
    fn only_distinct_selections_can_supersede_the_initiating_tap() {
        let tap = selection(&b"v2;2;6000;2;5000;1".map(i32::from));
        let repeat = selection(&b"v2;3;9000;2;5000;1".map(i32::from));
        let next = selection(&b"v2;4;9000;3;9000;1".map(i32::from));
        assert!(!exempt(tap, repeat, 4000, 9000));
        assert!(exempt(repeat, next, 4000, 9000));
        assert!(!exempt(tap, next, 1000, 7999));
        assert_eq!(switched(1, 0, &[], 0, 0), None);
    }

    #[test]
    fn signed_rows_require_the_first_newline_and_canonical_digits() {
        let mut line = b"1 -3 0\nextra".map(i32::from);
        assert_eq!(record(&mut line, 3, 1, 0, 12, true), Some(3));
        assert_eq!(line[..3], [1, -3, 0]);
        for mut bad in [b"1 -0\n".map(i32::from), b"1 02\n".map(i32::from)] {
            assert_eq!(record(&mut bad, 2, 1, 0, 5, true), None);
        }
        let mut reply = b"v1;3;22;1;0;18;4".map(i32::from);
        assert_eq!(gate(&mut reply, 19), Some(1));
        assert_eq!(reply[..3], [22, 1, 0]);
    }
}
