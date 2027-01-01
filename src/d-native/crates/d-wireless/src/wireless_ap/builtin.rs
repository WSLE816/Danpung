// SPDX-License-Identifier: GPL-3.0-or-later
//! Connectivity AP repair budget, owned by the DiPO process for its lifetime.

use crate::owner_steps;

// Returned action: skip, log one suppressed repeat, store, or store and
// restart. No SSID, address, key or vendor field crosses this boundary.
pub(crate) fn plan(
    mode: i32,
    live: i32,
    flags: i32,
    words: &mut [i32],
    now: i64,
    route: i64,
) -> Option<i64> {
    let [attempts, logged, hi, lo] = words else {
        return None;
    };
    let vendor = flags & 1 != 0;
    let enabled = flags & 2 != 0;
    let idle = flags & 4 != 0;
    let restart = enabled && live == 2;
    if route != 0 || vendor && mode == 2 || now < 0 || restart && !idle {
        return Some(0);
    }
    let last = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    match owner_steps::decide(130, *attempts, *logged, 0, 0, now, last) {
        1 => {
            *logged = 1;
            Some(1)
        }
        2 => {
            *attempts = attempts.saturating_add(1);
            *logged = 0;
            *hi = (now >> 32) as i32;
            *lo = now as i32;
            Some(if restart { 3 } else { 2 })
        }
        _ => Some(0),
    }
}

#[cfg(test)]
mod tests {
    use super::plan;
    use crate::wireless_ap::decide;

    #[test]
    fn no_restart_after_losing_any_observation() {
        for s1 in -1..=7 {
            for s2 in -1..=7 {
                for mode in -1..=3 {
                    let ok = matches!(s1, 0 | 1) && matches!(s2, 0 | 1) && mode == 0;
                    assert_eq!(decide(861, 0, s1, mode, 0, s2, 0) == 1, ok);
                }
            }
        }
        for n in 0..64 {
            let bit = |i: i32| (n >> i) & 1i32;
            assert_eq!(
                decide(863, 1 + bit(0), 1 + bit(1), bit(2), bit(3),
                    i64::from(1 - bit(4)), i64::from(bit(5))),
                i32::from(n == 63)
            );
        }
    }

    #[test]
    fn no_budget_spent_on_unowned_or_active_sessions() {
        let mut state = [0; 4];
        let mut run = |flags, route, now| plan(0, 2, flags, &mut state, now, route);
        let t = 1_i64 << 34;
        assert_eq!(run(2, 0, t), Some(0));
        assert_eq!(run(6, 1, t), Some(0));
        assert_eq!(run(6, 0, t), Some(3));
        assert_eq!(run(6, 0, t + 59_999), Some(1));
        assert_eq!(run(6, 0, t + 59_999), Some(0));
        assert_eq!(run(0, 0, t + 60_000), Some(2));
        assert_eq!(run(7, 0, t + 120_000), Some(3));
        assert_eq!(run(7, 0, t + 180_000), Some(1));
        assert_eq!(run(7, 0, t + 240_000), Some(0));
    }
}
