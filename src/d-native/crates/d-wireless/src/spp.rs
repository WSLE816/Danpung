// SPDX-License-Identifier: GPL-3.0-or-later
//! PhoneProjection SPP retry reservations. Each Java Handler token has one
//! budget. A second lookup after a Binder call may revoke the retry, never
//! transfer it to another user, selection or phone.
use super::switch::decide;
const CANCEL: i64 = -1;
const SEAL: i64 = 0;
const REQUEST: i64 = 1;
const DEFER: i64 = 2;

pub(super) fn arm(flags: i32, user: i32, attempt: i32, elapsed: i64) -> i32 {
    if flags & 7 != 7 || user < 0 {
        return 0;
    }
    if flags & 56 == 56 && attempt > 0 && decide(56, 0, 0, 0, 0, elapsed, 0) == 1 {
        return 1;
    }
    if flags & 0xfc0 == 0xfc0 {
        2
    } else {
        0
    }
}

// A missing observation can defer. A positive mismatch cancels. A sealed
// arm retains the token's identity and cannot be started again by a duplicate.
pub(super) fn reserve(
    ownership: i32,
    action: i32,
    proof: i32,
    state: &mut [i32],
    now: i64,
    start: i64,
) -> Option<i64> {
    let [requests, deferrals, grace] = state else {
        return None;
    };
    if !(0..=2).contains(requests) || !(0..=4).contains(deferrals) || !(0..=1).contains(grace) {
        return None;
    }
    let age = now.saturating_sub(start);
    if decide(57, 0, 0, 0, 0, age, 0) != 1 {
        return Some(SEAL);
    }
    let decision = match (ownership, proof) {
        (2, _) => 2,
        (1, 11 | 13) => decide(6, action, *grace, *deferrals, *requests, age, 0),
        _ => return Some(CANCEL),
    };
    let (kind, count) = match decision {
        1 => (REQUEST, *requests),
        2 => (DEFER, *deferrals),
        _ => return Some(CANCEL),
    };
    let reservation = decide(50, kind as i32, count, 0, 0, age, 0);
    if reservation < 0 {
        return Some(SEAL);
    }
    if kind == REQUEST {
        *requests = reservation & 255;
        *grace = 0;
    } else {
        *deferrals = reservation & 255;
        if ownership == 1 && action == 3 {
            *grace = 1;
        }
    }
    Some(i64::from(reservation & !255) | kind)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn arm_needs_either_selected_or_recently_delegated_phone() {
        assert_eq!(arm(63, 0, 4, 1000), 1);
        assert_eq!(arm(63, 0, 4, 1001), 0);
        assert_eq!(arm(0xfc7, 0, 0, 1001), 2);
        for bit in 0..3 {
            assert_eq!(arm(0xfff ^ (1 << bit), 0, 1, 1), 0);
        }
        assert_eq!(arm(0xfff, -1, 1, 1), 0);
    }
    #[test]
    fn retry_cannot_spend_a_replaced_phone_or_repeat_a_sealed_arm() {
        let mut s = [0; 3];
        for proof in (0..=15).filter(|p| !matches!(p, 11 | 13)) {
            assert_eq!(reserve(1, 0, proof, &mut s, 3500, 0), Some(CANCEL));
        }
        assert_eq!(s, [0; 3]);
        assert_eq!(
            reserve(2, -1, 0, &mut s, 3500, 0),
            Some((1000 << 8) | DEFER)
        );
        assert_eq!(
            reserve(1, 3, 11, &mut s, 4500, 0),
            Some((1000 << 8) | DEFER)
        );
        assert_eq!(
            reserve(1, 3, 11, &mut s, 5500, 0),
            Some((3500 << 8) | REQUEST)
        );
        assert_eq!(reserve(1, 0, 13, &mut s, 9000, 0), Some(REQUEST));
        assert_eq!(s, [2, 2, 0]);
        assert_eq!(reserve(1, 0, 13, &mut s, 9000, 0), Some(CANCEL));
        for at in [-1, 12001] {
            assert_eq!(reserve(1, 0, 13, &mut [0; 3], at, 0), Some(SEAL));
        }
    }
}
