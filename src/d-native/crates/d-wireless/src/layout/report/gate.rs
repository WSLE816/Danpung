// SPDX-License-Identifier: GPL-3.0-or-later
//! The iAP2 writer and the native CarPlay reader use the same S2 rail.
//! No frame payloads or process IDs enter the two diagnostic strings.
use super::Row;

pub(crate) fn policy(op: i32, a: i32, b: i32, c: i32) -> i32 {
    match op {
        610 => {
            if a == 1 && b == 1 {
                2
            } else {
                0
            }
        }
        // Requested, iAP2 bound, DiPO rail (-1 unknown, 0 stock, 1 available).
        611 => match (a, b, c) {
            (2, 1, 1) => 2,
            (2, _, 1 | -1) => 1,
            _ => 0,
        },
        // The three bits prove DiPO ready, regular climate flag, regular theme flag.
        612 => i32::from(a == 2 && b == 2 && c == 7),
        613 => match (a, b, c) {
            (1, 1, 1) => 0,
            (1, 1, _) => 4,
            (1, _, _) => 3,
            _ => 2,
        },
        _ => -1,
    }
}

fn next(n: i32, cap: i32) -> i32 {
    if !(1..cap).contains(&n) {
        1
    } else {
        n.wrapping_add(1)
    }
}

// State = [count, note sequence, gate sequence, first uptime, first reason,
// property visible, latest uptime, initial reason]. Android serializes one
// sample, publishes the gate and commits the actual write result under a lock.
pub(crate) fn record(op: i32, a: i32, b: i32, c: i32, io: &mut [i32], now: i64) -> Option<i64> {
    let mut row = Row {
        buf: [0; 768],
        n: 0,
    };
    match op {
        82 if (0..=6).contains(&a) && (0..=1).contains(&b) => {
            let (s, _) = io.split_first_chunk_mut::<8>()?;
            let up = now.clamp(0, 99_999_999) as i32;
            if s[0] == 0 {
                s[3] = up;
                s[4] = a;
            }
            s[0] = s[0].saturating_add(1).min(9999);
            s[1] = next(s[1], 99_999_999);
            if b == 1 {
                s[2] = next(s[2], 9_999_999);
            }
            s[6] = up;
            s[7] = a;
            Some(i64::from(s[2]))
        }
        83 if matches!(a, 0 | 1) && matches!(b, 0 | 1) && matches!(c, 0 | 1) => {
            let (s, out) = io.split_first_chunk_mut::<8>()?;
            if s[0] <= 0 || !(0..=6).contains(&s[7]) {
                return None;
            }
            let ok = i32::from(a == 1 && b == 1 && s[7] == 0);
            let why = if a == 1 && b == 0 { 6 } else { s[7] };
            let visible = s[5] == 1 || why != 1 || c == 1;
            if visible {
                s[5] = 1;
                row.render(b"v1;#;#;#;#;#;#", &[s[0], s[6], ok, why, s[3], s[4]])?;
            }
            row.render(
                b"\nthemegate v=2 seq=# up=# ok=# why=# n=# up0=# why0=# wr=#",
                &[s[1], s[6], ok, why, s[0], s[3], s[4], b],
            )?;
            row.publish(out, ok)
        }
        84 if matches!(a, 0 | 1)
            && (0..=6).contains(&b)
            && (a == 1) == (b == 0)
            && (1..=9_999_999).contains(&c)
            && (0..10_000_000_000).contains(&now) =>
        {
            // The validated upper bound fits u32 after division by eight.
            // Avoid the unwinding 64-bit division helper on KitKat ARMv7.
            let seconds = ((now >> 3) as u32 / 125) as i32;
            row.render(b"1 # # # #\n", &[a, b, seconds, c])?;
            row.publish(io, 1)
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rail_and_publication() {
        for flags in 0..256 {
            assert_eq!(policy(612, 2, 2, flags), i32::from(flags == 7));
            assert_eq!(policy(612, 0, 2, flags), 0);
        }
        assert_eq!(policy(611, 2, 0, 1), 1);
        assert_eq!(policy(611, 2, 1, -1), 1);
        assert_eq!(policy(611, 2, 1, 1), 2);
        assert_eq!(policy(611, 2, 0, 0), 0);
        assert_eq!(policy(611, 0, 1, 1), 0);
        let mut r = [0; 64];
        assert_eq!(record(84, 1, 0, 9_999_999, &mut r, 9_999_999_999), Some(22));
        for ms in [0, 1, 999, 1000, 1001, 4_294_967_295, 4_294_967_296, 9_999_999_999] {
            let n = record(84, 1, 0, 1, &mut r, ms).unwrap() as usize;
            let mut bytes = [0_u8; 32];
            for (chunk, word) in bytes.chunks_exact_mut(4).zip(&r[1..]) {
                chunk.copy_from_slice(&word.to_le_bytes());
            }
            let stamp = d_common::iap2_gate::numbers::<5>(&bytes[..n], 7).unwrap();
            assert_eq!(i64::from(stamp[3]), ms / 1000);
        }
        assert_eq!(record(84, 1, 1, 1, &mut r, 0), None);
        assert_eq!(record(84, 0, 2, 1, &mut r, 10_000_000_000), None);
        assert_eq!(record(84, 1, 0, 0, &mut r, 0), None);
        assert_eq!(record(84, 1, 0, 1, &mut r, -1), None);
        assert_eq!(record(84, 1, 0, 1, &mut r[..2], 1), None);
    }

    #[test]
    fn failed_write_cannot_approve_or_lose_the_first_reason() {
        let mut d = [0; 64];
        assert_eq!(record(82, 1, 0, 0, &mut d, -1), Some(0));
        record(83, 0, 0, 0, &mut d, 0).unwrap();
        assert_eq!(d[5], 0);
        d[0] = 9999;
        d[1] = 99_999_999;
        d[2] = 9_999_999;
        assert_eq!(record(82, 0, 1, 0, &mut d, i64::MAX), Some(1));
        assert_eq!(&d[..8], &[9999, 1, 1, 0, 1, 0, 99_999_999, 0]);
        record(83, 1, 0, 0, &mut d, 0).unwrap();
        assert_eq!(d[5], 1);
        assert_eq!(d[8], 0);
        record(82, 0, 1, 0, &mut d, 10).unwrap();
        record(83, 1, 1, 0, &mut d, 0).unwrap();
        assert_eq!(d[8], 1);
    }
}
