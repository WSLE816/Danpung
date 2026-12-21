// SPDX-License-Identifier: GPL-3.0-or-later
//! AP policy. Android retains object references, the lease and all credentials.

#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
enum Route {
    Stock = 0,
    Ready = 1,
    Pending = 2,
    Unavailable = 3,
}

impl Route {
    fn classify(status: i32, announced: bool, live: bool, used: bool) -> Self {
        match status {
            0 if live => Self::Ready,
            0 | 6 | 8 if announced => Self::Pending,
            1 => Self::Stock,
            2 if used => Self::Pending,
            _ if used => Self::Unavailable,
            _ => Self::Stock,
        }
    }
}

#[repr(i32)]
enum Wake {
    Wait = 0,
    Drop = 1,
    Dispatch = 2,
}

fn wake(bound: bool, pending: bool, posted: bool, now: i64, deadline: i64) -> Wake {
    if !pending {
        Wake::Wait
    } else if !bound || now > deadline {
        Wake::Drop
    } else if posted {
        Wake::Wait
    } else {
        Wake::Dispatch
    }
}

// Discovery is a hint. Even a renewal with the same transport requires a provider reply.
fn reuse(epoch: bool, generation: bool, expiry: bool, fresh: bool) -> bool {
    epoch && generation && expiry && fresh
}

pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    if !matches!(c, 0 | 1) || !matches!(d, 0 | 1) {
        return -1;
    }
    match op {
        // Provider status (-1 unknown), valid announcement, locally valid lease, previously external.
        30 if (-1..=10).contains(&a)
            && matches!(b, 0 | 1)
            && (b == 0 || matches!(a, 0 | 6 | 8))
            && (c == 0 || (a == 0 && b == 1))
            && x == 0
            && y == 0 =>
        {
            Route::classify(a, b != 0, c != 0, d != 0) as i32
        }
        31 if matches!(a, 0 | 1) && matches!(b, 0 | 1) && x == 0 && y == 0 => {
            i32::from(reuse(a != 0, b != 0, c != 0, d != 0))
        }
        32 if matches!(a, 0 | 1) && matches!(b, 0 | 1) && d == 0 && x >= 0 && y >= 0 => {
            wake(a != 0, b != 0, c != 0, x, y) as i32
        }
        // Transition effects: bit 0 invalidates old transport objects, bit 1 wakes requests.
        33 if (0..=3).contains(&a) && (0..=3).contains(&b) && x == 0 && y == 0 => {
            let lost = c != 0 && d != 0;
            let resume = (a != b || d != 0) && matches!(b, 0 | 1);
            i32::from(lost) | (i32::from(resume) << 1)
        }
        // One early poll per newly announced provider generation. A changing
        // property cannot force an unbounded stream of credential requests.
        34 if matches!(a, 0 | 1) && matches!(b, 0 | 1) && d == 0 && x >= 0 && y >= -1 => {
            i32::from(a == 0 && b == 0 && c == 0 && (y == -1 || x.saturating_sub(y) >= 200))
        }
        // PhoneProjection AP ready, after validating the captured wait and
        // checking SPP. Leave the other branch to the stock retry handler.
        35 if matches!(b, 0 | 1) && c == 0 && d == 0 && x == 0 && y == 0 => {
            i32::from(b == 0 && !matches!(a, 2 | 3))
        }
        // GPM supplies mode separately from connection status. A negative
        // service result is not a disconnect. Unknown never authorizes a
        // retry against an earlier selected phone.
        36 if c == 0 && d == 0 && x == 0 && y == 0 => match (a, b) {
            (0, 0) => 0,
            (1.., 0..=2) => 0,
            (1.., 3..) => 1,
            _ => -1,
        },
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::decide;

    #[test]
    fn gpm_idle_requires_a_valid_pair() {
        for (mode, status, result) in [
            (0, 0, 0), (0, 1, -1), (-1, 0, -1), (1, -1, -1), (2, 2, 0), (1, 3, 1),
            (1, i32::MIN, -1), (2, i32::MAX, 1),
        ] {
            assert_eq!(decide(36, mode, status, 0, 0, 0, 0), result);
        }
        for (c, d, x, y) in [(1, 0, 0, 0), (0, 1, 0, 0), (0, 0, 1, 0), (0, 0, 0, -1)] {
            assert_eq!(decide(36, 0, 0, c, d, x, y), -1);
        }
    }

    #[test]
    fn ap_ready_keeps_stock_retry_priority() {
        for status in [i32::MIN, -1, 0, 1, 2, 3, 4, i32::MAX] {
            assert_eq!(decide(35, status, 1, 0, 0, 0, 0), 0);
            let free = i32::from(status != 2 && status != 3);
            assert_eq!(decide(35, status, 0, 0, 0, 0, 0), free);
        }
        for args in [[2, 0, 0], [0, 1, 0], [0, 0, 1], [-1, 0, 0]] {
            let [busy, c, d] = args;
            assert_eq!(decide(35, 0, busy, c, d, 0, 0), -1);
        }
        assert_eq!(decide(35, 0, 0, 0, 0, 1, 0), -1);
        assert_eq!(decide(35, 0, 0, 0, 0, 0, 1), -1);
    }

    #[test]
    fn poll_hints_are_bounded() {
        assert_eq!(decide(34, 0, 0, 0, 0, 0, -1), 1);
        assert_eq!(decide(34, 0, 0, 0, 0, 400, 200), 1);
        for (sampled, requested, queued, now, last) in [
            (1, 0, 0, 400, 200),
            (0, 1, 0, 400, 200),
            (0, 0, 1, 400, 200),
            (0, 0, 0, 399, 200),
            (0, 0, 0, 100, 200),
        ] {
            assert_eq!(decide(34, sampled, requested, queued, 0, now, last), 0);
        }
        assert_eq!(decide(34, 0, 0, 0, 0, -1, -1), -1);
        assert_eq!(decide(34, 0, 0, 0, 0, 1, -2), -1);
    }

    #[test]
    fn stock_and_provider_restart() {
        for used in [0, 1] {
            assert_eq!(decide(30, 1, 0, 0, used, 0, 0), 0);
            assert_eq!(decide(30, 0, 1, 1, used, 0, 0), 1);
            for state in [0, 6, 8] {
                assert_eq!(decide(30, state, 1, 0, used, 0, 0), 2);
            }
        }
        assert_eq!(decide(30, 2, 0, 0, 1, 0, 0), 2);
        for state in [-1, 0, 3, 4, 5, 6, 7, 8, 9, 10] {
            assert_eq!(decide(30, state, 0, 0, 1, 0, 0), 3);
            assert_eq!(decide(30, state, 0, 0, 0, 0, 0), 0);
        }
    }

    #[test]
    fn reuse_and_transition() {
        for bits in 0..16 {
            let action = decide(31, bits & 1, bits >> 1 & 1, bits >> 2 & 1, bits >> 3, 0, 0);
            assert_eq!(action, i32::from(bits == 15));
        }
        assert_eq!(decide(33, 1, 1, 1, 0, 0, 0), 0);
        assert_eq!(decide(33, 1, 1, 1, 1, 0, 0), 3);
        assert_eq!(decide(33, 1, 2, 1, 1, 0, 0), 1);
        assert_eq!(decide(33, 2, 0, 0, 0, 0, 0), 2);
        assert_eq!(decide(33, 3, 1, 0, 1, 0, 0), 2);
    }

    #[test]
    fn deadline_and_invalid_input() {
        assert_eq!(decide(32, 1, 1, 0, 0, 10_000, 10_000), 2);
        assert_eq!(decide(32, 1, 1, 0, 0, 10_001, 10_000), 1);
        assert_eq!(decide(32, 1, 1, 1, 0, 100, 1000), 0);
        assert_eq!(decide(32, 0, 1, 0, 0, 100, 1000), 1);
        assert_eq!(decide(32, 1, 0, 0, 0, 100, 1000), 0);
        assert_eq!(decide(32, 1, 1, 0, 0, -1, 1000), -1);
        assert_eq!(decide(30, 1, 1, 1, 1, 0, 0), -1);
        assert_eq!(decide(30, 0, 0, 1, 1, 0, 0), -1);
        assert_eq!(decide(31, 1, 1, 1, 2, 0, 0), -1);
        assert_eq!(decide(33, 4, 1, 1, 1, 0, 0), -1);
        assert_eq!(decide(39, 0, 0, 0, 0, 0, 0), -1);
    }
}
