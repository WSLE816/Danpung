// SPDX-License-Identifier: GPL-3.0-or-later
//! The OEM item reader is a mutable cursor. Never retain Java item references or
//! reuse the previous message. Distinguish omitted, malformed and present selectors.
use super::tbt_packet::valid_type;

const TRIP: i32 = 1;
const DISPLAY: i32 = 2;
const INVALID_TEXT: i32 = 4;
const ABSENT: i32 = -1;
const BAD: i32 = -2;

// -1 rejects the envelope, 0 selects the explicit component array, 1 selects
// the index or route list. A missing address is represented by no invocation.
pub(super) fn selector(
    id: i32,
    kind: i32,
    target: i32,
    items: &[i32],
    seen: i64,
    available: i64,
) -> i64 {
    if available != 1
        || !(0..=3).contains(&seen)
        || !valid_type(id, kind, 1)
        || !matches!(target, 0 | 1 | 13)
        || items.len() > 256
        || items.iter().any(|&i| !(0..=65535).contains(&i))
    {
        return -1;
    }
    match id {
        0 if seen & 1 == 0 && !items.is_empty() => {
            for (i, n) in items.iter().enumerate() {
                if items.iter().take(i).any(|v| v == n) {
                    return -1;
                }
            }
            0
        }
        1 if seen & 2 == 0 && target == 1 && items.len() == 1 => 1,
        13 if seen & 2 == 0 && target == 13 => 1,
        _ => -1,
    }
}

// Mode 0 reads a single specified scalar, 1 a final-distance pair,
// 2 a normal distance and its text/unit, 3 only the display value,
// 4 cancels a truncated traversal, 5 reads just the paired display.
// Read-only union access contract. Each row is keyed by ID; the final
// column also covers IDs not named in this schema. No session data.
// Rows 0..5: zero skips an entry, -1 checks presence without reading
// even its tag. Positive bits are legal tags; bit 11 selects String[].
// Rows 6/7: selector and generic integer tags. Rows 8/9/10: route,
// maneuver and dispatch; bits 12..15 select the reader, the signed high
// half is the action when the tag is wrong or unknown.
pub(super) fn readers(out: &mut [i32]) -> Option<i64> {
    const WIDTH: usize = 22;
    const TEXT: i32 = (1 << 11) | (1 << 10);
    let table: &mut [i32; 11 * WIDTH] = out.try_into().ok()?;
    table.fill(0);
    for (row, items) in table.as_chunks_mut::<WIDTH>().0.iter_mut().enumerate() {
        for (id, slot) in items.iter_mut().enumerate() {
            let id = id as i32;
            let op = match row {
                0 | 6 | 7 => {
                    *slot = super::tbt_packet::type_mask(id, row.saturating_sub(5) as i32);
                    continue;
                }
                8 => 10,
                9 => 12,
                10 => 16,
                _ => break,
            };
            // The remaining rows also carry a reader for invalid tags. Keep the
            // independent Rust validation at consumption time (including lanes).
            let bad = super::tbt_packet::getter(op, id, -1);
            let mut word = bad << 16;
            let mut action = None;
            for tag in 0..=10 {
                let read = super::tbt_packet::getter(op, id, tag);
                if read != bad {
                    if action.is_some_and(|a| a != read) {
                        return None;
                    }
                    action = Some(read);
                    word |= (read << 12) | (1 << tag);
                }
            }
            *slot = word;
        }
    }
    table[WIDTH + 7] = table[7];
    table[WIDTH + 10] = table[10];
    table[2 * WIDTH + 7] = -1;
    table[2 * WIDTH + 10] = table[10];
    table[2 * WIDTH + 11] = TEXT;
    table[2 * WIDTH + 12] = table[12];
    table[3 * WIDTH + 11] = TEXT;
    table[5 * WIDTH + 11] = TEXT;
    table[5 * WIDTH + 12] = table[12];
    Some(1)
}

fn scalar(slot: &mut i32, id: i32, kind: i32, value: i64, count: i64, limit: i64) {
    *slot =
        if *slot == ABSENT && valid_type(id, kind, 0) && count == 1 && (0..=limit).contains(&value)
        {
            value as i32
        } else {
            BAD
        };
}

pub(super) fn consume(
    mode: i32,
    id: i32,
    kind: i32,
    fields: &mut [i32],
    value: i64,
    count: i64,
) -> Option<i64> {
    let [step, trip, unit, flags, param] = fields else {
        return None;
    };
    match (mode, id) {
        (4, _) => {
            for slot in [step, trip, unit] {
                if *slot >= 0 {
                    *slot = BAD;
                }
            }
            *flags |= INVALID_TEXT;
        }
        (0, _) => scalar(step, id, kind, value, count, i64::from(*param)),
        (1, 7) => {
            *flags |= TRIP;
            scalar(trip, id, kind, value, count, 60);
        }
        (1, 10) => scalar(step, id, kind, value, count, 60),
        (2, 7) => *flags |= TRIP,
        (2, 10) => scalar(step, id, kind, value, count, 99_999_999),
        (2 | 5, 12) => scalar(unit, id, kind, value, count, 4),
        (2 | 3 | 5, 11) => {
            if *flags & DISPLAY != 0 || kind != 10 || count != 1 {
                *flags |= INVALID_TEXT;
            }
            *flags |= DISPLAY;
        }
        _ => return None,
    }
    Some(1)
}

pub(super) fn paired(unit: i32, expected: i32, exact: i32, check: i32, packed: i64) -> i32 {
    if !(0..=4).contains(&unit) || (expected >= 0 && expected != unit) || packed < 0 {
        return 0;
    }
    match check {
        0 => i32::from(super::tbt_display::evaluate(3, unit, 0, &[], packed) >= 0),
        1 if exact >= 0 => {
            let facts = super::tbt_display::evaluate(5, exact, unit, &[], packed);
            i32::from(facts > 0 && facts & 1 != 0)
        }
        _ => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn compiled_union_reads_match_every_consumer() {
        let mut table = [i32::MAX; 242];
        assert_eq!(readers(&mut table[..241]), None);
        assert_eq!(readers(&mut [0; 243]), None);
        assert_eq!(readers(&mut table), Some(1));
        for id in (-2..=64).chain([i32::MIN, i32::MAX]) {
            let column = if (0..22).contains(&id) {
                id as usize
            } else {
                21
            };
            for k in (-2..=42).chain([i32::MIN, i32::MAX]) {
                let hit = |v: i32| (0..=10).contains(&k) && v & (1 << k) != 0;
                for (row, mode) in [(0, 0), (6, 1), (7, 2)] {
                    assert_eq!(hit(table[row * 22 + column]), valid_type(id, k, mode));
                }
                for (row, op) in [(8, 10), (9, 12), (10, 16)] {
                    let w = table[row * 22 + column];
                    let action = if hit(w) { (w >> 12) & 15 } else { w >> 16 };
                    assert_eq!(action, super::super::tbt_packet::getter(op, id, k));
                }
                for row in [1, 2, 3, 5] {
                    let w = table[row * 22 + column];
                    match (row, id) {
                        (1, 7 | 10) | (2, 10) | (2 | 5, 12) => {
                            assert!(w > 0 && w < 2048);
                            assert_eq!(hit(w), valid_type(id, k, 0));
                        }
                        (2 | 3 | 5, 11) => {
                            assert_eq!(hit(w), k == 10);
                            assert_ne!(w & 2048, 0);
                        }
                        (2, 7) => assert_eq!(w, -1),
                        _ => assert_eq!(w, 0),
                    }
                }
            }
        }
    }

    #[test]
    fn absent_selectors_do_not_authorize_invalid_ones() {
        assert_eq!(selector(0, 5, 1, &[0, 65535], 0, 1), 0);
        assert_eq!(selector(0, 5, 1, &[1], 1, 1), -1);
        assert_eq!(selector(1, 1, 1, &[0], 1, 1), 1);
        assert_eq!(selector(1, 5, 1, &[1], 3, 1), -1);
        assert_eq!(selector(13, 5, 13, &[], 1, 1), 1);
        for a in [&[][..], &[1, 1], &[-1, 2], &[1, 65536]] {
            assert_eq!(selector(0, 5, 1, a, 0, 1), -1);
            assert_eq!(selector(1, 5, 1, a, 0, 1), -1);
        }
    }
    #[test]
    fn display_pair_needs_live_digits_and_unit() {
        assert_eq!(paired(2, -1, 9, 1, 9), 1);
        assert_eq!(paired(2, 1, 9, 1, 9), 0);
        assert_eq!(paired(2, 2, 9, 1, -1), 0);
        assert_eq!(paired(2, 2, -1, 1, 9), 0);
        assert_eq!(paired(2, -1, -1, 0, 9), 1);
    }
    #[test]
    fn only_independently_proved_siblings_survive() {
        let mut p = [-1, -1, -1, 0, 0];
        assert_eq!(consume(1, 7, 6, &mut p, 61, 1), Some(1));
        assert_eq!(consume(1, 10, 2, &mut p, 60, 1), Some(1));
        assert_eq!(p, [60, -2, -1, 1, 0]);
        assert_eq!(consume(4, 0, 0, &mut p, 0, 0), Some(1));
        assert_eq!(p, [-2, -2, -1, 5, 0]);
        p = [-1, -1, -1, 0, 0];
        assert_eq!(consume(2, 10, 6, &mut p, 99_999_999, 1), Some(1));
        assert_eq!(consume(2, 11, 10, &mut p, 0, 2), Some(1));
        assert_eq!(p, [99_999_999, -1, -1, 6, 0]);
        assert_eq!(consume(2, 10, 6, &mut p, 99_999_999, 1), Some(1));
        assert_eq!(p, [-2, -1, -1, 6, 0]);
    }
}
