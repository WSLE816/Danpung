// SPDX-License-Identifier: GPL-3.0-or-later
//! Each app keeps one opaque numeric receipt under the Java publisher monitor.
//! A grant change only makes a new observation eligible for publication. There
//! is no background sender and the last snapshot is never replayed on its own.
use super::hub;

const WORDS: usize = 7; // sequence, ACK epoch, flags, generation lo/hi, last check lo/hi
const SOURCES: usize = 14;
const BUTTON_MASK: i64 = (1 << 22) - 1;

fn join(lo: i32, hi: i32) -> i64 {
    i64::from(hi) << 32 | i64::from(lo as u32)
}

fn slot(words: &mut [i32], source: i32) -> Option<&mut [i32; WORDS]> {
    if words.len() != WORDS * SOURCES || source == 9 || !(1..=14).contains(&source) {
        return None;
    }
    words
        .as_chunks_mut::<WORDS>()
        .0
        .get_mut(source.wrapping_sub(1) as usize)
}

fn submit(
    words: &mut [i32],
    source: i32,
    flags: i32,
    generation: i64,
    now: Option<i64>,
    epoch: impl FnOnce() -> i32,
    publish: impl FnOnce(i32) -> i32,
) -> Option<i64> {
    let [_, ack, prior, lo, hi, last_l, last_h] = *slot(words, source)?;
    let previous = join(lo, hi);
    let same = previous == generation && prior == flags;
    let mut checked = join(last_l, last_h);
    if let Some(at) = now {
        if same && ack != 0 && (0..1_000_000_000).contains(&at.wrapping_sub(checked)) {
            return Some(0);
        }
        checked = at;
    }
    if same && ack != 0 {
        let current = epoch();
        if current == 0 || current == ack {
            let [_, _, _, _, _, last_l, last_h] = slot(words, source)?;
            *last_l = checked as i32;
            *last_h = (checked >> 32) as i32;
            return Some(0);
        }
    }
    // A new connection, including a missed END, invalidates the matching
    // transport trace and climate observations only.
    if matches!(source, 2 | 3) && (flags & 1 == 0 || prior & 1 != 0 && previous != generation) {
        for id in [source.wrapping_add(9), source.wrapping_add(11)] {
            let [_, delivered, ..] = slot(words, id)?;
            *delivered = 0;
        }
    }
    let [seq, delivered, old_flags, old_l, old_h, last_l, last_h] = slot(words, source)?;
    *seq = seq.wrapping_add(1);
    *delivered = publish(*seq);
    if *delivered != 0 {
        *old_flags = flags;
        *old_l = generation as i32;
        *old_h = (generation >> 32) as i32;
        *last_l = checked as i32;
        *last_h = (checked >> 32) as i32;
    }
    Some(i64::from(*delivered != 0))
}

fn pack(first: i32, latest: i64) -> Option<i64> {
    let valid = 0..=BUTTON_MASK;
    if valid.contains(&i64::from(first)) && valid.contains(&latest) {
        Some(i64::from(first) << 22 | latest)
    } else {
        None
    }
}

pub(super) fn update(
    op: i32,
    source: i32,
    flags: i32,
    first: i32,
    words: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    let (generation, now) = match op {
        540 => {
            let [_, delivered, ..] = *slot(words, source)?;
            let current = hub::epoch();
            return Some(i64::from(current != 0 && current != delivered));
        }
        541 => (x, None),
        542 if matches!(source, 13 | 14) => (pack(first, x)?, Some(y)),
        543 if matches!(source, 11 | 12) => (x, None),
        _ => return None,
    };
    submit(words, source, flags, generation, now, hub::epoch, |seq| {
        hub::publish(source, flags, seq, generation)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn masks_do_not_cross_between_fields() {
        for bad in [-1, 1 << 22, i32::MAX] {
            assert_eq!(pack(bad, 0), None);
            assert_eq!(pack(0, i64::from(bad)), None);
        }
        assert_eq!(pack(3, 1), Some(12582913));
        assert_eq!(pack(0x3fffff, 0x3fffff), Some((1 << 44) - 1));
    }
    #[test]
    fn observed_changes_failure_and_retry_after_a_new_grant() {
        let mut data = [0; WORDS * SOURCES];
        let generation = (1 << 36) + 3;
        for (at, grant, result, seq, ack) in [
            (100, 1, 1, 1, 1),
            (101, 2, 0, 1, 1),
            (1_000_000_100, 2, 1, 2, 2),
            (1_000_000_101, 2, 0, 2, 2),
            (20, 3, 1, 3, 3),
            (1_000_000_020, 4, 0, 4, 0),
            (1_000_000_021, 4, 1, 5, 4),
        ] {
            let ok = submit(
                &mut data,
                13,
                1,
                generation,
                Some(at),
                || grant,
                |n| {
                    assert_eq!(n, seq);
                    ack
                },
            );
            assert_eq!(ok, Some(result));
            assert_eq!(slot(&mut data, 13).map(|s| (s[0], s[1])), Some((seq, ack)));
        }
        assert_eq!(slot(&mut data, 9), None);
        assert_eq!(slot(&mut data[..10], 1), None);
    }
    #[test]
    fn replacement_invalidates_own_receipts_only() {
        let mut data = [0; WORDS * SOURCES];
        for source in [2, 3, 11, 12, 13, 14] {
            assert_eq!(submit(&mut data, source, 1, 8, None, || 5, |_| 5), Some(1));
        }
        assert_eq!(submit(&mut data, 2, 1, 9, None, || 5, |_| 5), Some(1));
        for (src, ack) in [(11, 0), (12, 5), (13, 0), (14, 5)] {
            assert_eq!(slot(&mut data, src).map(|s| s[1]), Some(ack));
        }
        assert_eq!(submit(&mut data, 3, 0, 8, None, || 5, |_| 5), Some(1));
        assert_eq!(slot(&mut data, 14).map(|s| s[1]), Some(0));
    }
}
