// SPDX-License-Identifier: GPL-3.0-or-later
//! The decoder thread owns the wait; neither audio nor GAL transport sleeps.
//! Account for *elapsed* time including an interrupted or late final slice.
//! These are software playout estimates, not screen or speaker measurements.

pub(super) fn pace(
    start: i64,
    wait: i32,
    mut clock: impl FnMut() -> Option<i64>,
    mut current: impl FnMut() -> bool,
    mut sleep: impl FnMut(u32) -> bool,
) -> (i32, bool) {
    if !(1..=100).contains(&wait) {
        return (0, false);
    }
    let mut successful = true;
    let mut previous = 0;
    for attempt in 0..=20 {
        let Some(now) = clock() else {
            return (-1, false);
        };
        let delta = now.saturating_sub(start);
        if !(previous..=500).contains(&delta) {
            return (-1, false);
        }
        previous = delta;
        let elapsed = delta as i32;
        if !successful || !current() {
            return (elapsed, false);
        }
        if elapsed >= wait {
            return (elapsed, true);
        }
        if attempt == 20 {
            return (elapsed, false);
        }
        let slice = wait.saturating_sub(elapsed).min(5);
        successful = sleep((slice as u32).saturating_mul(1000));
    }
    (-1, false)
}

#[cfg(test)]
mod tests {
    use super::*;
    use core::cell::Cell;

    #[test]
    fn full_last_slice_and_scheduler_overrun_are_measured() {
        for duration in 1..=100 {
            for late in [0, 1, 3, 15] {
                let now = Cell::new(4294967292i64);
                let mut slices = 0;
                let (elapsed, ok) = pace(
                    now.get(),
                    duration,
                    || Some(now.get()),
                    || true,
                    |us| {
                        assert!(us > 0 && us <= 5000 && us % 1000 == 0);
                        now.set(now.get() + i64::from(us / 1000) + i64::from(late));
                        slices += 1;
                        true
                    },
                );
                assert!(ok && (duration..=duration + late).contains(&elapsed));
                assert_eq!(elapsed as i64, now.get() - 4294967292);
                assert!(slices <= 20);
                if duration == 100 && late == 0 {
                    assert_eq!(slices, 20);
                }
            }
        }
    }

    #[test]
    fn no_wait_after_cancellation_error_stalled_or_missing_clock() {
        for cancel in 0..=20 {
            let time = Cell::new(0);
            let result = pace(
                0,
                100,
                || Some(time.get()),
                || time.get() < cancel * 5,
                |_| {
                    time.set(time.get() + 5);
                    true
                },
            );
            assert_eq!(result, ((cancel * 5) as i32, false));
        }
        let mut ticks = 0;
        assert_eq!(
            pace(
                20,
                15,
                || Some(20),
                || true,
                |_| {
                    ticks += 1;
                    true
                }
            ),
            (0, false)
        );
        assert_eq!(ticks, 20);
        for times in [[Some(4), None], [Some(4), Some(3)], [Some(4), Some(1000)]] {
            let mut iter = times.into_iter();
            assert_eq!(
                pace(0, 75, || iter.next().unwrap(), || true, |_| true),
                (-1, false)
            );
        }
        let mut iter = [10, 13].into_iter();
        assert_eq!(pace(10, 60, || iter.next(), || true, |_| false), (3, false));
        assert_eq!(
            pace(10, 0, || panic!(), || panic!(), |_| panic!()),
            (0, false)
        );
    }
}
