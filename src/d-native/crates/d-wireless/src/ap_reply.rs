// SPDX-License-Identifier: GPL-3.0-or-later
//! GPM hands us comparison bits, never peer addresses or credentials.
//! Check both before and after reading the explorer, outside of Binder.
const WAIT: i32 = 0;
const DROP: i32 = 1;
const DISPATCH: i32 = 2;
const RETRY_MS: i64 = 10_000;

pub(super) fn plan(op: i32, a: i32, b: i32, c: i32, now: i64, end: i64) -> i32 {
    match op {
        // A replay nested in a stock callback may shorten its wait but
        // must never renew even a single millisecond of the first window.
        720 if now >= 0 && now <= end => end.saturating_sub(now).min(RETRY_MS) as i32,
        721 if (0..=8).contains(&a) => {
            let choice = if b == 1 {
                2
            } else if a < 8 {
                1
            } else {
                4
            };
            choice | if c == 4 { choice << 8 } else { 0 }
        }
        // A different selected device can only be stale if it was already
        // selected at the first observation. Ask for idle proof separately.
        722 if a & 3 != 1 => 1,
        722 if a & 4 == 0 || a & 8 != 0 => 2,
        722 => 0,
        // Both service reads, peer selection, link table and both map entries
        // must still agree on the same stale selection.
        723 => i32::from(a == 63),
        // Only a known pre-connection status and the captured live link allow
        // a retry or cleanup. Unknown service status cannot authorize either.
        871 => i32::from((0..6).contains(&a) && b == 7),
        724 => match (a, b) {
            (31, 0 | 1) if now >= 0 && now <= end => DISPATCH,
            (31, 2 | 3) if now >= 0 && now <= end => WAIT,
            _ => DROP,
        },
        // A defined primary switch wins over the legacy lane switch.
        864 => i32::from(matches!(a, 2 | 5)),
        // Selection queries may synchronously reattach, cancel, or reach
        // the inherited deadline. Do not enqueue using a replacement token.
        867 => i32::from(a == 31 && (0..=end).contains(&now)),
        // A busy, credential-free response is independent of the network.
        // After external use, untagged data requires positive stock state.
        868 => i32::from(matches!(a, 0 | 1 | 3) || a == 2 && b == 0),
        // Stale saved mode while vendor information is present: the
        // ordinary DiPO configuration path owns this case unless overridden.
        869 => i32::from(a & 17 != 17 || b == 2 || a & 2 != 0 || a & 12 == 12),
        725 => i32::from(b == 1 || (a != 1 && c == 0)),
        726 => i32::from(a < 3000),
        727 => match (a, b) {
            (1, _) => 1,
            (_, 0) => 2,
            (_, 1000) => 3,
            (_, 0..10000) => 4,
            (_, 10000..) => 5,
            _ => 0,
        },
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stale_peer_and_final_version_link_need_positive_evidence() {
        for flags in 0..128 {
            assert_eq!(plan(723, flags, 0, 0, 0, 0), i32::from(flags == 63));
            for status in -2..=9 {
                assert_eq!(
                    plan(871, status, flags, 0, 0, 0),
                    i32::from((0..6).contains(&status) && flags == 7)
                );
            }
        }
    }

    #[test]
    fn active_projection_and_idle_permission_have_independent_jni_contracts() {
        // Exercise the JNI dispatcher too. A direct plan() test would not
        // detect accidental reuse of the caller in a different application.
        use core::ptr::null_mut;
        let query = |op, status, proof| {
            super::super::decide(null_mut(), null_mut(), op, status, proof, 0, 0, 0, 0)
        };
        for status in [-1, 0, 1, 5, 6, 7, 10, 255] {
            assert_eq!(query(767, status, 0), i32::from(status >= 6));
            assert_eq!(query(767, status, 7), -1);
            for proof in 0..=7 {
                let idle = (0..6).contains(&status) && proof == 7;
                assert_eq!(query(871, status, proof), i32::from(idle));
            }
        }
    }

    #[test]
    fn renewals_are_bounded_and_a_slow_lookup_cannot_authorize_dispatch() {
        assert_eq!(plan(720, 0, 0, 0, 1000, i64::MAX), 10000);
        assert_eq!(plan(720, 0, 0, 0, 1000, 1750), 750);
        assert_eq!(plan(720, 0, 0, 0, 1000, 999), -1);
        assert_eq!(plan(720, 0, 0, 0, i64::MAX - 1, i64::MAX), 1);
        for flags in 0..32 {
            for transport in 0..=3 {
                for age in [9999, 10000, 10001] {
                    let r = plan(724, flags, transport, 0, 1000 + age, 11000);
                    assert_eq!(r == DISPATCH, flags == 31 && transport <= 1 && age <= 10000);
                    assert_eq!(r == WAIT, flags == 31 && transport > 1 && age <= 10000);
                }
            }
        }
    }
    #[test]
    fn callbacks_cannot_revive_cancelled_work_or_bypass_the_new_route() {
        for flags in 0..32 {
            for elapsed in [9999, 10000, 10001] {
                assert_eq!(plan(867, flags, 0, 0, elapsed, 10000) == 1, flags == 31 && elapsed <= 10000);
            }
            for live in -1..=3 {
                let stale = flags & 1 != 0 && live != 2;
                let vendor = flags & 16 != 0;
                let overridden = flags & 2 != 0 || flags & 4 != 0 && flags & 8 != 0;
                assert_eq!(plan(869, flags, live, 0, 0, 0) == 0, stale && !overridden && vendor);
                if flags < 4 {
                    assert_eq!(plan(868, flags, live, 0, 0, 0) == 1, flags != 2 || live == 0);
                }
            }
        }
    }

    #[test]
    fn queue_replacement_and_prior_selection() {
        for n in 0..=8 {
            assert_eq!(plan(721, n, 1, 4, 0, 0), 514);
            assert_eq!(plan(721, n, 0, 1, 0, 0), if n == 8 { 4 } else { 1 });
        }
        assert_eq!(plan(722, 1 | 4, 0, 0, 0, 0), 0);
        assert_eq!(plan(722, 1 | 4 | 8, 0, 0, 0, 0), 2);
        assert_eq!(plan(722, 1 | 2 | 4, 0, 0, 0, 0), 1);
        assert_eq!(plan(725, 1, 0, 0, 0, 0), 0);
        assert_eq!(plan(725, 2, 0, 0, 0, 0), 1);
        assert_eq!(plan(725, 2, 0, 1, 0, 0), 0);
    }
}
