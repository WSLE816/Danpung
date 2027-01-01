// SPDX-License-Identifier: GPL-3.0-or-later
//! Lane bindings and diagnostics from the DiPO hook. Suppression keys
//! contain only normalized values, independent of pointer identity.

fn link(words: &[i32], size: i64, index: i64) -> Option<i32> {
    let &[current, known] = words else {
        return None;
    };
    // Only a new key uses capacity. Updating or removing an existing
    // manoeuvre must not evict the other links of the same guidance.
    let insert = index >= 0;
    let clear = current == 0 || (insert && known == 0 && size >= 256);
    Some(i32::from(clear) | (i32::from(insert) << 1))
}

pub(super) fn dispatch(op: i32, data: &mut [i32], generation: i64, aux: i64) -> Option<i32> {
    if op == 158 {
        return link(data, generation, aux);
    }
    let (state, row) = data.split_first_chunk_mut::<7>()?;
    let row: &mut [i32; 7] = row.try_into().ok()?;
    let comp = row[0].clamp(-1, 65535);
    let index = row[1].clamp(-1, 65535);
    let (a, b, c) = if op == 159 {
        let kind = row[2].clamp(0, 5);
        let out = row[4].clamp(0, 65535);
        let reason = row[5].clamp(0, 4);
        *row = [comp, index, kind, row[3].clamp(-1, 65535), out, reason, 0];
        (kind, out, reason)
    } else if op == 160 {
        let count = row[2].clamp(-1, 65535);
        let status = row[3].clamp(-1, 255);
        let remaining = row[4].clamp(-1, 99_999_999);
        let (meters, source) = if row[5] >= 0 {
            (row[5], 1)
        } else if row[6] >= 0 {
            (row[6], 2)
        } else {
            (-1, 0)
        };
        *row = [
            comp,
            index,
            count,
            status,
            remaining,
            meters.min(99_999_999),
            i32::from(source == 2),
        ];
        (count, status, source)
    } else {
        return None;
    };
    // Log a distance-source transition once. Input icon, distance and
    // remaining count changes already have dedicated per-write records.
    let next = [1, generation as i32, comp, index, a, b, c];
    let changed = state
        .iter()
        .zip(next)
        .fold(0, |diff, (&x, y)| diff | (x ^ y))
        != 0;
    *state = next;
    Some(i32::from(changed))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn capacity_and_guidance_scope() {
        for (same, known, size, index, action) in [
            (0, 1, 2, 7, 3),
            (1, 1, 256, 7, 2),
            (1, 0, 256, 8, 3),
            (1, 0, 255, 1, 2),
            (1, 1, 256, -1, 0),
            (0, 1, 256, -1, 1),
        ] {
            assert_eq!(link(&[same, known], size, index), Some(action));
        }
    }
    #[test]
    fn no_distance_chatter_or_hidden_source_transition() {
        let mut s = [0; 14];
        let mut update = |op, gen, row: [i32; 7]| {
            s[7..].copy_from_slice(&row);
            let reply = dispatch(op, &mut s, gen, 0).unwrap();
            (reply, s)
        };
        let (first, v) = update(160, 0, [-3, 77118, 77777, 513, -3, -1, i32::MAX]);
        assert_eq!(first, 1);
        assert_eq!(&v[7..], &[-1, 65535, 65535, 255, -1, 99_999_999, 1]);
        assert_eq!(update(160, 0, [-1, 65535, 65535, 255, 7, -1, 12]).0, 0);
        assert_eq!(update(160, 0, [-1, 65535, 65535, 255, 7, 12, -1]).0, 1);
        assert_eq!(update(159, 1, [1, 2, 3, 4, 5, 6, 0]).0, 1);
        assert_eq!(update(159, 1, [1, 2, 3, 9, 5, 4, 0]).0, 0);
        assert_eq!(update(159, 2, [1, 2, 3, 9, 5, 4, 0]).0, 1);
    }
}
