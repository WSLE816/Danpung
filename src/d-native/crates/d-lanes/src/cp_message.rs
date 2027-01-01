// SPDX-License-Identifier: GPL-3.0-or-later
//! 0x5201 and 0x5204 envelope validation. The SDK owns the reflections
//! and type-specific getters. Reject the whole lane group on one bad row.
const ABSENT: i32 = -1;
const BAD: i32 = 65536;
const INVALID: i32 = i32::MIN;
const READ_BLOB: i32 = 16;

fn item(words: &mut [i32], id: i32, meta: i64) -> Option<i32> {
    let [index, _, unknown, first, width, _, _, _] = words else {
        return None;
    };
    let n = (meta >> 32) as i32;
    let value = meta as i32;
    Some(match id {
        0 | 3 => 0,
        1 | 2 if n > 4096 => 3, // overlong blob
        1 if *index != ABSENT => 15,
        1 => {
            *index = if matches!(n, 1 | 2 | 4) && (0..BAD).contains(&value) {
                value
            } else {
                BAD
            };
            0
        }
        2 => match n {
            -2 => 10, // not a byte-array item
            ..=-1 => 11,
            _ if !(0..8).contains(&value) => 1,
            _ => READ_BLOB,
        },
        _ => {
            if *unknown == 0 {
                *first = if (0..BAD).contains(&id) { id } else { 65535 };
                *width = -1;
            }
            *unknown = unknown.saturating_add(1);
            0
        }
    })
}

// Working header (8 diagnostics, id, presence and lane ordinal) followed
// by the original 18-word lane record. Raw values are never retained.
// Bit 5 requests a stage-11 observation. Bit 6 commits a complete row.
pub(super) const ITEM_WORDS: usize = 11 + super::lanes::cp_blob::WORDS;
pub(super) fn consume(data: &mut [i32], bytes: &[u8]) -> Option<i32> {
    let (info, work) = data.split_first_chunk_mut::<8>()?;
    let ([id, presence, lane], row) = work.split_first_chunk_mut::<3>()?;
    if row.len() != super::lanes::cp_blob::WORDS || !(0..=8).contains(lane) {
        return None;
    }
    let len = match *presence {
        -2 | -1 if bytes.is_empty() => *presence,
        0 => i32::try_from(bytes.len()).ok()?,
        _ => return None,
    };
    let raw = if *id == 1 {
        match bytes {
            [a] => i32::from(*a),
            [a, b] => i32::from(u16::from_be_bytes([*a, *b])),
            [a, b, c, d] => i32::from_be_bytes([*a, *b, *c, *d]),
            _ => BAD,
        }
    } else {
        *lane
    };
    let command = item(info, *id, (i64::from(len) << 32) | i64::from(raw as u32))?;
    if command != READ_BLOB {
        return Some(command);
    }
    let (why, scratch) = super::lanes::cp_blob::parse(bytes);
    if scratch[14] > 0 {
        if info[2] == 0 {
            info[3] = scratch[15];
            info[4] = scratch[16];
        }
        info[2] = info[2].saturating_add(scratch[14]);
    }
    info[5] |= scratch[17];
    row.copy_from_slice(&scratch);
    Some(match why {
        0 => {
            *lane = lane.checked_add(1)?;
            32 | 64
        }
        8 | 12 => why | 32,
        _ => why,
    })
}

// The route header carries state, visible lane facts, maneuver and seen bits.
// The last 256 words hold exactly one OEM integer array. Do not copy the
// unused tail back to Java or trust Java to summarize the extrema.
pub(super) const ROUTE_WORDS: usize = 6 + 256;
const ROUTE_FIELDS: i32 = (1 << 1) | (1 << 13) | (7 << 16);

// Keep the larger route buffer out of the common guidance stack frame.
#[inline(never)]
pub(super) fn route(array: &d_kitkat_rt::jni::IntArray<'_>, id: i64, count: i64) -> Option<i32> {
    use core::mem::MaybeUninit;
    if array.length() != ROUTE_WORDS as i32 {
        return None;
    }
    let mut scratch = [MaybeUninit::uninit(); ROUTE_WORDS];
    let row = array.read_all(&mut scratch).ok()?;
    field(row, i32::try_from(id).ok()?, i32::try_from(count).ok()?)?;
    array.write(0, row.get(..6)?).ok()?;
    Some(1)
}

fn field(words: &mut [i32], id: i32, count: i32) -> Option<i32> {
    let ([state, cur, total, shown, step, seen], scratch) = words.split_first_chunk_mut::<6>()?;
    let (bit, group, limit, items) = match id {
        1 => (1, 1, 3, 1),
        16 => (2, 14, 65535, 1),
        17 => (4, 14, 65535, 1),
        18 => (8, 14, 1, 1),
        13 => (16, 16, 65535, 256),
        _ => return None,
    };
    let values = (1..=items)
        .contains(&count)
        .then(|| scratch.get(..count as usize))
        .flatten();
    let first = values
        .filter(|v| *seen & bit == 0 && v.iter().all(|n| (0..=limit).contains(n)))
        .and_then(|v| v.first());
    // Route state, lane group and maneuver list fail independently. A later
    // duplicate cannot repair a partially observed group.
    if let Some(&value) = first {
        *seen |= bit;
        *match id {
            1 => state,
            16 => cur,
            17 => total,
            18 => shown,
            _ => step,
        } = value;
    } else {
        match group {
            1 => *state = INVALID,
            16 => *step = INVALID,
            _ => {
                *cur = INVALID;
                *total = INVALID;
                *shown = INVALID;
            }
        }
        *seen |= group;
    }
    Some(1)
}

// Only an approved turn linked to this lane group can supply a hint.
// Shape 31 is a U-turn, even when its reported exit angle is zero.
fn lane_arrow(shape: i64, angle: i64) -> Option<i32> {
    match shape {
        31 => Some(5),
        13 | 17 | 18 | 25 | 32 | 33 => super::lanes::cp_blob::direction(angle.try_into().ok()?),
        _ => None,
    }
}

#[inline(never)]
pub(super) fn dispatch(op: i32, words: &mut [i32], x: i64, y: i64) -> Option<i32> {
    match op {
        186 => lane_arrow(x, y),
        121 => item(words, i32::try_from(x).ok()?, y),
        122 => Some(if x < 0 {
            11
        } else if x > 64 {
            4
        } else {
            0
        }),
        123 => (0..=256).contains(&x).then_some(ROUTE_FIELDS),
        124 => Some(i32::from(x == 1 && y == 1)),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn item_truncation_and_damaged_lane_group_are_never_accepted() {
        let mut v = [INVALID, INVALID, INVALID, INVALID, INVALID, 0, 1, 1, 1];
        for id in [1, 16, 17, 18, 13] {
            assert_eq!(field(&mut v, id, 1), Some(1));
        }
        assert_eq!(&v[..5], &[1; 5]);
        for id in [16, 17, 18] {
            assert_eq!(field(&mut v, id, 1), Some(1));
        }
        assert_eq!(&v[..5], &[1, INVALID, INVALID, INVALID, 1]);
        assert_eq!(dispatch(123, &mut v, 256, 0), Some(ROUTE_FIELDS));
        assert_eq!(dispatch(123, &mut v, 257, 0), None);
        assert_eq!(dispatch(122, &mut v, 65, 0), Some(4));
        assert_eq!(dispatch(122, &mut v, -1, 0), Some(11));
    }
    #[test]
    fn route_list_is_bounded_and_the_last_exit_also_matters() {
        for (size, bad, want) in [
            (0, 0, INVALID),
            (1, 0, 7),
            (256, 0, 7),
            (256, 65536, INVALID),
            (256, -1, INVALID),
            (257, 0, INVALID),
            (i32::MAX, 0, INVALID),
        ] {
            let mut values = [0; ROUTE_WORDS];
            values[6] = 7;
            values[ROUTE_WORDS - 1] = bad;
            assert_eq!(field(&mut values, 13, size), Some(1));
            assert_eq!(values[4], want);
        }
        assert_eq!(lane_arrow(31, 0), Some(5));
        assert_eq!(lane_arrow(32, 270), Some(7));
        assert_eq!(lane_arrow(13, 361), None);
        assert_eq!(lane_arrow(14, 90), None);
    }

    #[test]
    fn only_one_unsigned_guidance_index() {
        for (size, raw, want) in [
            (0, 0, BAD),
            (1, 255, 255),
            (2, 65535, 65535),
            (3, 0, BAD),
            (4, 65536, BAD),
            (4, 12, 12),
            (4, -1, BAD),
        ] {
            let mut info = [-1, 0, 0, -1, -1, 0, 0, 0];
            assert_eq!(
                item(&mut info, 1, (size << 32) | i64::from(raw as u32)),
                Some(0)
            );
            assert_eq!(info[0], want);
            assert_eq!(item(&mut info, 1, 0), Some(15));
        }
    }
}

#[cfg(test)]
mod group_tests {
    use super::*;
    #[test]
    fn only_big_endian_lane_indices_fit_and_duplicates_cannot_fix_bad_indices() {
        for (bytes, want) in [
            (&[1][..], 1),
            (&[0xff, 0xfe], 65534),
            (&[0, 0, 2, 1], 513),
            (&[0, 0, 1], BAD),
            (&[0, 1, 0, 0], BAD),
            (&[255; 4], BAD),
        ] {
            let mut v = [0; ITEM_WORDS];
            v[0] = ABSENT;
            v[8] = 1;
            assert_eq!(consume(&mut v, bytes), Some(0));
            assert_eq!(v[0], want);
            assert_eq!(consume(&mut v, &[1]), Some(15));
            assert_eq!(v[0], want);
        }
        let mut v = [0; ITEM_WORDS];
        v[8] = 2;
        v[9] = -1;
        assert_eq!(consume(&mut v, &[]), Some(11));
        v[9] = 0;
        assert_eq!(consume(&mut v, &[]), Some(8 | 32));
        assert_eq!(v[10], 0);
        assert_eq!(consume(&mut v, &[0, 5, 0, 2, 0]), Some(32 | 64));
        assert_eq!(v[10], 1);
        v[10] = 8;
        assert_eq!(consume(&mut v, &[0, 5, 0, 2, 0]), Some(1));
        assert_eq!(consume(&mut v[..ITEM_WORDS - 1], &[]), None);
    }
}
