// SPDX-License-Identifier: GPL-3.0-or-later
//! Cluster sampling and publication. Times are elapsed milliseconds.
//! Keep the near-approach gear probe separate from ordinary tunnel speed.
const PERIOD: i64 = 2_000;
const IDLE: i64 = 30_000;
const RAPID: i64 = 750;
fn load(lo: i32, hi: i32) -> i64 {
    (i64::from(hi) << 32) | i64::from(lo as u32)
}
fn store(lo: &mut i32, hi: &mut i32, t: i64) {
    *lo = t as i32;
    *hi = (t >> 32) as i32;
}
fn fresh(now: i64, at: i64, period: i64) -> bool {
    at >= 0 && (0..period).contains(&now.saturating_sub(at))
}

fn sampler(row: &mut [i32], now: i64, speed: i64) -> Option<i32> {
    let [op, flags, used, al, ah, hl, hh, fl, fh, gl, gh] = row else {
        return None;
    };
    if now < 0 {
        return Some(0);
    }
    let configured = *flags & 3 != 0;
    let fast = *used & 4 != 0 && fresh(now, load(*fl, *fh), RAPID);
    Some(match *op {
        0 => {
            // window queried by foreground guidance
            if configured {
                *used |= 1;
                store(al, ah, now);
            }
            i32::from(configured)
        }
        1 => i32::from(
            (configured && *used & 1 != 0 && fresh(now, load(*al, *ah), IDLE + 1))
                || (*used & 2 != 0 && fresh(now, load(*hl, *hh), IDLE + 1)),
        ),
        2..=4 => {
            *used |= 2;
            store(hl, hh, now);
            if *op == 3 {
                *used |= 8;
                store(gl, gh, now);
            }
            if *op != 4 {
                *used |= 4;
                store(fl, fh, now);
            }
            i32::from(!fast && *op != 4)
        }
        5 => i32::from(
            *used & 8 != 0 && (0..=30).contains(&speed) && fresh(now, load(*gl, *gh), RAPID),
        ),
        6 => {
            if fast {
                250
            } else {
                PERIOD as i32
            }
        }
        _ => return None,
    })
}

// The same monitor takes the timestamped speed and the timer. A diagnostic
// snapshot never starts the sampler or renews its activity. Manager reports
// describe the worker's current settings, without reading the Android cache.
fn observe(row: &mut [i32], now: i64, argument: i64) -> Option<i32> {
    let (timer, tail) = row.split_first_chunk_mut::<11>()?;
    let (cfg, sample) = tail.split_first_chunk_mut::<9>()?;
    let observation = <&mut [i32; 3]>::try_from(sample).ok()?;
    timer[1] = cfg[0] | (cfg[7] << 1);
    match timer[0] {
        1..=6 => return sampler(timer, now, argument),
        0 | 7 | 9 if !fresh(now, argument, PERIOD) => return Some(2),
        9 => return Some(0),
        0 | 7 | 8 => {}
        _ => return None,
    }
    let [speed, lo, hi] = *observation;
    *observation = super::standard::pick(cfg, speed.wrapping_sub(1), now, load(lo, hi));
    if timer[0] == 0 {
        sampler(timer, now, 0)
    } else {
        Some(0)
    }
}

// Reserve the slot under the display lock before Java calls the logger.
// A failed write can only return a slot to the same minute.
fn junction_log(row: &mut [i32], now: i64, event: i64) -> Option<i32> {
    let [blocked, count, lo, hi, epoch] = row else {
        return None;
    };
    match event {
        7 => *blocked = 1,
        8 if *blocked != 0 => *blocked = 0,
        8 => return Some(0),
        -1 if *epoch > 0 && now == i64::from(*epoch) && *count > 0 => {
            *count = count.saturating_sub(1);
            return Some(0);
        }
        _ => return None,
    }
    if *epoch == 0 || !fresh(now, load(*lo, *hi), 60_000) {
        store(lo, hi, now);
        *epoch = epoch.wrapping_add(1).max(1);
        *count = 0;
    }
    if *count >= 6 {
        return Some(0);
    }
    *count = count.wrapping_add(1);
    Some(*epoch)
}

#[inline(never)]
pub(super) fn dispatch(op: i32, row: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match (op, row) {
        (175, v) => observe(v, now, aux),
        (176, []) => Some(i32::from(!fresh(now, aux, PERIOD))),
        (178, [kind, n, a, b]) => Some(match *kind {
            0x17e9 => 0, // no stock distance hook for the directional list
            0x17e4 if *n >= 3 => {
                if *a == 65535 || (*a == 0 && *b == 65535) {
                    2
                } else {
                    3
                }
            }
            _ => 1,
        }),
        (179, v) => junction_log(v, now, aux),
        (180, [force, same]) => Some(if *same == 0 {
            2
        } else {
            i32::from(*force == 1 || aux == 0 || !fresh(now, aux, 60_000))
        }),
        // Warning bar retry, periodic publication and observer registration.
        (181, [1, applied, readable]) => Some(i32::from(
            *applied == 0 && *readable == 0 && fresh(now, aux, 1_000),
        )),
        (181, [2, bar, prior]) => Some(i32::from(
            bar != prior || (*bar != 0 && !fresh(now, aux, 1_000)),
        )),
        (181, [3]) => Some(if now < aux { 0 } else { 5_000 }),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn one_speed_observation_selects_the_range_and_records_only_active_guidance() {
        let t = 4_294_967_296i64;
        let mut r = [0; 23];
        let settings = [1, 350, 30, 300, 80, 1000, 1, 0, 0];
        r[11..20].copy_from_slice(&settings);
        r[20..].copy_from_slice(&[56, -1, 0]);
        for event in [0, 7, 9] {
            r[0] = event;
            for at in [-1, t - 2000, t + 1] {
                assert_eq!(dispatch(175, &mut r, t, at), Some(2));
                assert_eq!(r[2], 0);
                assert_eq!(&r[20..], &[56, -1, 0]);
            }
        }
        for event in [7, 8, 0] {
            r[0] = event;
            r[20..].copy_from_slice(&[56, -1, 0]);
            assert_eq!(
                dispatch(175, &mut r, t, if event == 8 { -1 } else { t - 1999 }),
                Some(i32::from(event == 0))
            );
            assert_eq!(&r[11..20], &settings);
            assert_eq!(&r[20..], &[1, 650, 55]);
            assert_eq!(r[2], i32::from(event == 0));
        }
        r[0] = 1;
        assert_eq!(dispatch(175, &mut r, t + 30_000, 0), Some(1));
        assert_eq!(dispatch(175, &mut r, t + 30_001, 0), Some(0));
        r[0] = 8;
        for (age, tuple) in [
            (5000, [1, 650, 55]),
            (5001, [2, 650, -1]),
            (-1, [2, 650, -1]),
        ] {
            r[20..].copy_from_slice(&[56, -1, 0]);
            assert_eq!(dispatch(175, &mut r, (t - 1).saturating_add(age), -1), Some(0));
            assert_eq!(r[20..], tuple);
        }
        assert_eq!(dispatch(175, &mut r[..22], t, 0), None);
        assert_eq!(dispatch(175, &mut [0; 24], t, 0), None);
    }

    #[test]
    fn one_shot_gear_and_session_ages_are_independent() {
        let t = (1i64 << 33) - 126;
        let mut r = [0; 11];
        let mut step = |event, at, v| {
            r[0] = event;
            sampler(&mut r, t + at, v).unwrap()
        };
        assert_eq!(step(1, 0, 0), 0);
        assert_eq!(step(3, 0, 0), 1);
        assert_eq!(step(5, 0, 31), 0);
        assert_eq!(step(5, 0, 30), 1);
        assert_eq!(step(2, 749, 0), 0);
        assert_eq!(step(5, 749, 0), 1);
        assert_eq!(step(5, 750, 0), 0);
        assert_eq!(step(6, 750, 0), 250);
        assert_eq!(step(6, 1499, 0), 2000);
        assert_eq!(step(1, 30749, 0), 1);
        assert_eq!(step(1, 30750, 0), 0);
        assert_eq!(step(1, -1, 0), 0);
        assert_eq!(step(6, 0, 0), 2000);
    }
    #[test]
    fn burst_limit_reserves_before_call_and_stale_failures_never_return_new_slots() {
        let mut w = [0; 5];
        assert_eq!(junction_log(&mut w, 0, 8), Some(0));
        for _ in 0..6 {
            assert_eq!(junction_log(&mut w, 0, 7), Some(1));
        }
        assert_eq!(junction_log(&mut w, 59999, 7), Some(0));
        assert_eq!(junction_log(&mut w, 1, -1), Some(0));
        assert_eq!(junction_log(&mut w, 59999, 8), Some(1));
        assert_eq!(junction_log(&mut w, 60000, 7), Some(2));
        assert_eq!(junction_log(&mut w, 1, -1), None);
        assert_eq!(w[1], 1);
    }
    #[test]
    fn stock_clear_ownership_and_retry_boundaries() {
        for (kind, words, expected) in [(0x17e9, 3, 0), (0x17e4, 2, 1), (0x17e6, 4, 1), (0x17e4, 3, 3)] {
            assert_eq!(dispatch(178, &mut [kind,words,42,1],0,0),Some(expected));
        }
        for (x, y, z) in [(0, 65535, 2), (65535, 3, 2), (0, 0, 3), (1, 65535, 3)] {
            assert_eq!(dispatch(178, &mut [0x17e4, 3, x, y], 0, 0), Some(z));
        }
        for age in [-1, 0, 999, 1000, 1999, 2000, 59999, 60000] {
            let now = 500 + age;
            assert_eq!(
                dispatch(176, &mut [], now, 500),
                Some(i32::from(!(0..2000).contains(&age)))
            );
            assert_eq!(
                dispatch(180, &mut [0, 1], now, 500),
                Some(i32::from(!(0..60000).contains(&age)))
            );
            assert_eq!(
                dispatch(181, &mut [1, 0, 0], now, 500),
                Some(i32::from((0..1000).contains(&age)))
            );
            assert_eq!(
                dispatch(181, &mut [2, 4, 4], now, 500),
                Some(i32::from(!(0..1000).contains(&age)))
            );
        }
    }
}
