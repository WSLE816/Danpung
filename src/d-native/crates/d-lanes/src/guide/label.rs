// SPDX-License-Identifier: GPL-3.0-or-later
//! One remaining-distance writer per role. The OEM call may synchronously
//! ask for a newer value. Keep its actual receipt separate from the new
//! request, service a clear first, and never recurse into Binder.
const ON: i32 = 1;
const OFF: i32 = 2;
const SET: i32 = 4;
const SEND: i32 = 1;
const CLEAR: i32 = 2;
const RETRY: i32 = 3;
const AGAIN: i32 = 4;

fn same_value(a: i32, b: i32) -> Option<bool> {
    let mut first = [0; 4];
    let mut next = [0; 4];
    super::super::property::remain(&mut first, i64::from(a))?;
    super::super::property::remain(&mut next, i64::from(b))?;
    Some(first.iter().zip(next).all(|(&x, y)| x == y))
}

pub(super) fn step(io: &mut [i32], now: i64, op: i64) -> Option<i32> {
    let (state, output) = io.split_first_chunk_mut::<12>()?;
    let [flags, desired, committed, lo, hi, busy, issued, at_lo, at_hi, request, targets, attempts] =
        state;
    if !matches!(*busy, 0..=2) || *flags & !7 != 0 || output.len() != 4 {
        return None;
    }
    match op {
        1..=3 => {
            if op == 1 && (0..=99999).contains(&*request) {
                *desired = *request;
                *flags |= SET;
            } else {
                *flags &= !SET;
                if op == 3 || *flags & ON != 0 || *busy == SEND {
                    *flags |= OFF;
                }
            }
        }
        4 => {}
        5 | 6 if *busy != 0 => {
            let sent = *busy;
            *busy = 0;
            if op == 6 {
                return Some(RETRY);
            }
            if sent == CLEAR {
                *flags &= !(OFF | ON);
                *lo = 0;
                *hi = 0;
            } else {
                *flags |= ON;
                *committed = *issued;
                *lo = *at_lo;
                *hi = *at_hi;
                if *targets & 4 != 0 && *issued == *desired {
                    *flags &= !SET;
                }
            }
            return Some(if *flags & (OFF | SET) != 0 { AGAIN } else { 0 });
        }
        _ => return None,
    }
    if *busy != 0 || *flags & (SET | OFF) == 0 {
        return Some(0);
    }
    if *targets & 1 == 0 || !(0..2).contains(&*attempts) {
        return Some(RETRY);
    }
    if *flags & OFF != 0 {
        output.copy_from_slice(&[65535, 15, 15, 0]);
        *busy = CLEAR;
        return Some(CLEAR);
    }
    if *flags & ON != 0 && *targets & 2 != 0 {
        let at = (i64::from(*hi) << 32) | i64::from(*lo as u32);
        let equal = same_value(*committed, *desired)?;
        match super::output(107, &mut [3 | (i32::from(equal) << 2)], now, at)? {
            0 => {
                *flags &= !SET;
                return Some(0);
            }
            1 => {}
            _ => return Some(RETRY),
        }
    }
    if super::super::property::remain(output, i64::from(*desired))? != 1 {
        return None;
    }
    *issued = *desired;
    *at_lo = now as i32;
    *at_hi = (now >> 32) as i32;
    *busy = SEND;
    Some(SEND)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn a_nested_clear_is_not_consumed_by_the_success_of_an_older_set() {
        let mut v = [0; 16];
        v[9] = 123;
        v[10] = 1;
        assert_eq!(step(&mut v, 10, 1), Some(SEND));
        assert_eq!(&v[12..], &[120, 0, 0, 0]);
        assert_eq!(step(&mut v, 10, 2), Some(0));
        assert_eq!(step(&mut v, 11, 5), Some(AGAIN));
        assert_eq!(step(&mut v, 11, 4), Some(CLEAR));
        assert_eq!(&v[12..], &[65535, 15, 15, 0]);
        assert_eq!(step(&mut v, 12, 5), Some(0));
        assert_eq!(v[0], 0);
        assert_eq!(step(&mut v, 13, 5), None);
    }
    #[test]
    fn success_on_one_cluster_cannot_acknowledge_a_replacement() {
        let mut v = [0; 16];
        v[9] = 124;
        v[10] = 1;
        assert_eq!(step(&mut v, 0, 1), Some(SEND));
        assert_eq!(step(&mut v, 1, 1), Some(0));
        assert_eq!(step(&mut v, 2, 5), Some(AGAIN));
        assert_eq!(step(&mut v, 2, 4), Some(SEND));
        v[10] = 5;
        assert_eq!(step(&mut v, 3, 5), Some(0));
        v[10] = 7;
        v[9] = 120;
        assert_eq!(step(&mut v, 4, 1), Some(0)); // same rounded value
        v[9] = 125;
        assert_eq!(step(&mut v, 251, 1), Some(RETRY));
        assert_eq!(step(&mut v, 252, 4), Some(SEND));
        assert_eq!(step(&mut v, 260, 6), Some(RETRY));
        assert_eq!(step(&mut v, 270, 4), Some(SEND));
        assert_eq!(step(&mut v, 280, 5), Some(0));
        assert_eq!(v[2], 125);
        v[11] = 2;
        assert_eq!(step(&mut v, 290, 3), Some(RETRY));
        v[11] = 0;
        assert_eq!(step(&mut v, 300, 4), Some(CLEAR));
    }
}
