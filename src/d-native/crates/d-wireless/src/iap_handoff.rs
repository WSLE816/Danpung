// SPDX-License-Identifier: GPL-3.0-or-later
//! iAP2 handoff journal and final disposition. This module never receives
//! network settings, a Parcel, a Binder pointer or a filesystem path.

use super::wire::Output;

// Launch first writer, clear last marker, or keep the outstanding record.
// An unmatched end must never delete a record made by an earlier process.
pub(super) fn marker(event: i32, values: &mut [i32]) -> Option<i64> {
    let [active, interrupted] = values else {
        return None;
    };
    match event {
        1 => {
            *active = active.checked_add(1)?;
            if *active == 1 {
                *interrupted = 0;
                return Some(1);
            }
        }
        2 | 3 if *active > 0 => {
            *active = active.saturating_sub(1);
            if event == 3 {
                *interrupted = 1;
            }
            if *active == 0 && *interrupted == 0 {
                return Some(2);
            }
        }
        4 if *active > 0 => *interrupted = 1,
        _ => return None,
    }
    Some(0)
}

// 0 defer to stock, 1 perform the OEM call, 2 request a new sample after
// releasing the OEM lock, 3 consume obsolete work without delivering it.
pub(super) fn action(builtin: i32, current: i32, bound: i32, handle: i32) -> i32 {
    match (builtin, current, bound, handle) {
        (_, _, 0, _) => 3,
        (_, 0, 1, _) => 2,
        (_, 1, 1, 1) => 1,
        (1, 1, 1, 0) => 0,
        _ => 3,
    }
}

pub(super) fn record(code: i32, generation: &[u8], out: &mut Output) -> Option<()> {
    if !(1..=3).contains(&code) {
        return None;
    }
    let valid = generation.len() == 36
        && generation.iter().enumerate().all(|(i, b)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                *b == b'-'
            } else {
                matches!(b, b'0'..=b'9' | b'a'..=b'f')
            }
        });
    out.bytes(b"v2 ")?;
    out.bytes(if valid { generation } else { b"unknown" })?;
    out.bytes(&[b' ', b'0'.checked_add(code as u8)?, b'\n'])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nested_success_and_unresolved_interruption_are_distinct() {
        let mut values = [0, 0];
        for (events, results) in [
            ([1, 1, 2, 2], [1, 0, 0, 2]),
            ([1, 1, 3, 2], [1, 0, 0, 0]),
            ([1, 4, 1, 2], [1, 0, 0, 0]),
        ] {
            assert_eq!(events.map(|op| marker(op, &mut values).unwrap()), results);
        }
        assert_eq!(marker(2, &mut values), Some(0));
        assert_eq!(marker(2, &mut values), None);
        assert_eq!(marker(1, &mut values), Some(1));
        assert_eq!(marker(2, &mut values), Some(2));
    }

    #[test]
    fn only_a_verified_live_route_can_be_sent() {
        for flags in 0..16 {
            let r = action(flags & 1, (flags >> 1) & 1, (flags >> 2) & 1, flags >> 3);
            assert_eq!(r == 1, flags & 14 == 14);
            assert_eq!(r == 2, flags & 6 == 4);
            assert_eq!(r == 0, flags == 7);
        }
    }

    #[test]
    fn generation_and_reason_are_bounded() {
        let mut bytes = [0; 48];
        let mut out = Output::new(&mut bytes);
        let id = b"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        record(3, id, &mut out).unwrap();
        assert_eq!(out.slice(), b"v2 aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa 3\n");
        for i in 0..36 {
            let mut bad = *id;
            bad[i] = b'X';
            let mut out = Output::new(&mut bytes);
            record(2, &bad, &mut out).unwrap();
            assert_eq!(out.slice(), b"v2 unknown 2\n");
            assert_eq!(record(4, id, &mut out), None);
        }
    }
}
