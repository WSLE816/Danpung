// SPDX-License-Identifier: GPL-3.0-or-later
//! The DiPO owner and the pre-SETUP worker share one policy, including
//! temporary day/night tests. Raw vehicle readings never replace the user's
//! saved preference and a stale poll cannot commit a newer callback.
use super::wire::{Fields, Output};

// VideoSetup returns the day signal (not the headlamp bit). Do not ask
// the service for illumination in the two forced modes or on a malformed
// reading. The owner and the pre-SETUP worker use the same convention.
pub(super) fn video(probe: i32, data: &mut [i32]) -> Option<i64> {
    let [night, dim, day] = data else { return None };
    if probe == 1 {
        if !matches!(*night, 0 | 1) {
            *night = -1;
        }
        *dim = (*dim).clamp(-1, 255);
        *day = (*day).clamp(-1, 1);
        return Some(1);
    }
    if probe != 0 {
        return None;
    }
    if !(0..=255).contains(dim) {
        *dim = -1;
    }
    *night = match (*dim, *day) {
        (1, _) => 0,
        (2, _) => 1,
        (0 | 3, -1) => return Some(2),
        (0 | 3, 0) => 1,
        (0 | 3, 1) => 0,
        _ => -1,
    };
    Some(1)
}

fn signal(profile: i32) -> bool {
    matches!(profile, 5 | 6)
}
fn automatic(mode: i32) -> bool {
    matches!(mode, 1 | 2)
}
fn phase(profile: i32, reading: i32) -> i32 {
    match (profile, reading) {
        (6, 0) => 1,
        (6, _) => 2,
        _ => 0,
    }
}
fn effective(reading: i32, policy: i32) -> i32 {
    match (policy, reading) {
        (1, _) => 0,
        (2, _) => 1,
        (_, 0 | 1) => reading,
        _ => -1,
    }
}

fn watch(flags: i32, phase: i32, last: i32, resolved: i32) -> i32 {
    let test_changed = phase != last;
    if flags & 1 != 0
        || test_changed
        || (phase < 0
            && (flags & 2 != 0 || flags & 12 == 12 && matches!(resolved, 0 | 1) && flags & 16 != 0))
    {
        1
    } else {
        0
    }
}

fn delivery(flags: i32, pass: i32, posted: i32, current: i32) -> i32 {
    if flags & 1 == 0 || !(0..=2).contains(&pass) {
        return 0;
    }
    if flags & 2 != 0 || current < 0 || posted < 0 || crate::hub::interrupted(posted, current) {
        return 4;
    }
    if flags & 4 == 0 {
        return 1;
    }
    if pass == 2 {
        3
    } else {
        2
    }
}

// The caller serializes this state with the Android Handler registration.
// Resolve and publish happen outside its lock. Do not advance the committed
// edge when the queue rejects a message, or when a newer callback won.
pub(super) fn receipt(
    event: i32,
    flags: i32,
    phase: i32,
    state: &mut [i32],
    sample: i64,
) -> Option<i64> {
    let [last, seen, needed] = state else {
        return None;
    };
    if !(-2..=1).contains(&sample) || !(-1..=1).contains(&phase) || !(0..=31).contains(&flags) {
        return None;
    }
    let value = sample as i32;
    let current = flags & 4 != 0;
    let action = match event {
        0 => {
            *last = phase;
            if current {
                *seen = value;
            }
            *needed = i32::from(!current || matches!(value, 0 | 1) && flags & 3 != 0);
            *needed
        }
        // Poll: selection changed, same sample, automatic choice.
        1 => {
            let facts = *needed | (flags & 14) | (i32::from(*seen != value) << 4);
            if watch(facts, phase, *last, value) == 1 {
                return Some(1);
            }
            if current && value >= -1 {
                *seen = value;
            }
            0
        }
        2 => {
            *last = phase;
            if current && value >= -1 {
                *seen = value;
            }
            *needed = 0;
            0
        }
        // Completion cannot acknowledge a newer Handler post.
        3 if flags & 1 == 0 => {
            *last = phase;
            if current {
                *seen = value;
            }
            if phase >= 0 && flags & 2 == 0 {
                *needed = 1;
            }
            0
        }
        3 => 0,
        4 => {
            *needed = 0;
            0
        }
        5 => {
            *needed = 1;
            0
        }
        _ => return None,
    };
    Some(i64::from(action))
}

#[cfg(test)]
mod receipt_tests {
    use super::receipt;

    #[test]
    fn a_failed_post_cannot_consume_an_edge_and_a_newer_post_owns_the_ack() {
        let mut state = [-1, -1, 0];
        assert_eq!(receipt(0, 5, -1, &mut state, 1), Some(1));
        assert_eq!(receipt(1, 12, -1, &mut state, 1), Some(1));
        assert_eq!(receipt(2, 12, -1, &mut state, 1), Some(0));
        assert_eq!(receipt(1, 12, -1, &mut state, 1), Some(0));
        assert_eq!(receipt(1, 12, -1, &mut state, 0), Some(1));
        assert_eq!(receipt(3, 7, 0, &mut state, 0), Some(0));
        assert_eq!(state, [-1, 1, 0]);
        assert_eq!(receipt(3, 2, 0, &mut state, 0), Some(0));
        assert_eq!(state, [0, 1, 0]);
        assert_eq!(receipt(3, 4, 1, &mut state, 0), Some(0));
        assert_eq!(state, [1, 0, 1]);
        assert_eq!(receipt(5, 0, -1, &mut state, 2), None);
    }
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64) -> i32 {
    match op {
        450 => b.wrapping_shl(4) | if automatic(a) { a } else { 0 },
        451 => i32::from(signal(a)),
        452 => phase(a, b),
        453 => i32::from(automatic(a) || signal(b)),
        454 => effective(a, b),
        455 => i32::from(b == 0 && (d == 1 || automatic(c)) && (-1..=1).contains(&a)),
        // Resolve a numeric reading in the same session and test phase.
        456 => {
            let (policy, night) = if matches!(d, 0 | 1) {
                (phase(a, d), d)
            } else {
                (b, effective(c, b))
            };
            (policy << 8) | (night & 255)
        }
        457 => {
            if !matches!(a, 0 | 1) || !(0..=2).contains(&d) || c >= 0 && c != a
                || effective(a, b) != a || i64::from(d) != x {
                -1
            } else {
                b
            }
        }
        458 => watch(a, b, c, d),
        459 => i32::from(a != b || (a < 0 && c != 0)),
        // A pre-armed listener may report before activation. A late callback
        // from a non-owner can still map its local value but cannot publish it.
        460 if d == 1 => 0,
        460 if (0..=7).contains(&d) && (0..=15).contains(&a) => {
            // The SDK may be echoed by an older setNightMode call on the
            // same service. Preserve a newer OEM dim reading in that race.
            let (owned, known, echo, old) = (a & 1 != 0, a & 2 != 0, a & 4 != 0, a & 8 != 0);
            if echo && owned && known {
                if old {
                    1
                } else {
                    0
                }
            } else {
                2 | if owned && known && b != c { 4 } else { 0 }
            }
        }
        // A newer OEM callback always wins over a blocked VideoSetup read.
        786 => {
            if a & 1 == 0 || (a & 2 != 0 && b >= 0) {
                0
            } else if matches!(c, 0 | 1) {
                2
            } else {
                1
            }
        }
        // First delivery requires an actual mapped value and either an
        // explicit selection, an override, or a managed automatic mode.
        787 => i32::from(matches!(a, 0 | 1) && (b != 0 || c != 0)),
        // One handler post owns its original power cycle. A changed value
        // can be re-read on this turn twice. After that yield to the main
        // loop. ACC-off must never start a self-posting retry loop.
        788 => delivery(a, b, c, d),
        789 => {
            if a & 1 != 0 {
                return 0;
            } // a newer post owns the latch
            1 | (a & 2) | if b >= 0 && a & 4 == 0 { 4 } else { 0 }
        }
        461 if a == 0 && b == 0 => 2,
        461 => i32::from(a == 1 && b == 0 && c < 0 && d == 1),
        464 => 1000,
        _ => -1,
    }
}

fn policy(value: &str) -> i32 {
    match value.trim_matches(|c| c <= ' ') {
        "light" => 1,
        "dark" => 2,
        _ => 0,
    }
}

fn setting(text: &str) -> i32 {
    match text {
        "0" => 0,
        "2" => 2,
        _ => 1,
    }
}

// One snapshot of the two properties and test signal. Do not call vehicle
// services in the validation path, which runs under the file writer lock.
pub(super) fn sample(
    op: i32, signal_tag: i32, night: i32, arg: i32, data: &[u8], out: &mut Output,
) -> Option<()> {
    let [saved, bench] = Fields::read(data)?;
    let profile = (signal_tag as u32 >> 4) as i32;
    let test = (signal_tag & 15).wrapping_sub(1);
    if test > 1 || (test >= 0 && !signal(profile)) {
        return None;
    }
    let mode = setting(bench.unwrap_or(""));
    let selection = if test < 0 { policy(saved.unwrap_or("")) } else { phase(profile, test) };
    match op {
        454 => {
            let query = test < 0 && decide(455, night, selection, arg, i32::from(signal(profile)), 0) == 1;
            out.int(selection)?;
            out.int(if test >= 0 { test } else { effective(night, selection) })?;
            out.int(mode)?;
            out.int(if query { 1 } else { 0 })
        }
        455 => out.int(decide(457, night, selection, test, arg, i64::from(mode))),
        _ => None,
    }
}

pub(super) fn packet(
    op: i32,
    bench: i32,
    enabled: i32,
    data: &[u8],
    out: &mut Output,
) -> Option<()> {
    let [field] = Fields::read(data)?;
    let text = field.unwrap_or("");
    let value = text.trim_matches(|c| c <= ' ');
    let code = match op {
        450 => policy(text),
        451 => match text {
            "0" => 1,
            "1" => 2,
            "2" => 3,
            _ => 0,
        },
        452 => match value {
            "r" => 1,
            "m0" => 2,
            "m2" => 3,
            "da" => 4,
            "d" => 0,
            _ if bench != 0 => 0,
            _ if enabled < 0 => -1,
            _ if enabled == 0 => 0,
            "signal" => 5,
            _ => 6,
        },
        453 => setting(text),
        _ => return None,
    };
    out.int(code)
}

#[cfg(test)]
mod tests {
    #[test]
    fn queued_update_never_crosses_power_and_only_retries_twice() {
        use super::delivery;
        for (pass, expected) in [(0, 2), (1, 2), (2, 3)] {
            assert_eq!(delivery(1, pass, 7, 7), 1);
            assert_eq!(delivery(5, pass, 7, 7), expected);
            for f in [1, 5] {
                assert_eq!(delivery(f, pass, 7, 8), 4);
                assert_eq!(delivery(f | 2, pass, 7, 7), 4);
                assert_eq!(delivery(f, pass, 7, -2), 4);
                assert_eq!(delivery(f, pass, -2, 7), 4);
                assert_eq!(delivery(f - 1, pass, 7, 7), 0);
            }
        }
        assert_eq!(delivery(5, 3, 7, 7), 0);
        // A failed post during the test signal is eligible for the next poll.
        assert_eq!(super::decide(789, 2, 1, 0, 0, 0), 7);
        assert_eq!(super::decide(789, 3, 1, 0, 0, 0), 0);
    }
    #[test]
    fn video_setup_day_and_night_signals() {
        for dim in -2..=256 {
            let mut row = [-1, dim, -1];
            let status = super::video(0, &mut row);
            if dim == 0 || dim == 3 {
                assert_eq!(status, Some(2));
                for light in 0..=1 {
                    row[2] = light;
                    assert_eq!(super::video(0, &mut row), Some(1));
                    assert_eq!(row[0], 1 - light);
                }
            } else {
                assert_eq!(status, Some(1));
                assert_eq!(row[0], if (1..=2).contains(&dim) { dim - 1 } else { -1 });
            }
        }
    }

    use super::*;
    #[test]
    fn property_pair_and_test_phase_are_sampled_together() {
        for (raw, base) in [("auto", 0), (" light ", 1), ("dark", 2), ("?", 0)] {
            for (override_, setting) in [("", 1), ("0", 0), ("1", 1), ("2", 2), (" 2", 1)] {
                let mut buffer = [0; 32];
                let mut fields = Output::new(&mut buffer);
                fields.field(Some(raw)).unwrap();
                fields.field(Some(override_)).unwrap();
                let input = fields.slice();
                for profile in 0..=6 {
                    for test in -1..=1 {
                        let tag = profile * 16 + test + 1;
                        let allowed = test < 0 || profile >= 5;
                        let policy = if test < 0 { base } else if profile == 6 { test + 1 } else { 0 };
                        for night in -2..=2 {
                            for mode in 0..=2 {
                                let mut result = [0; 16];
                                let mut out = Output::new(&mut result);
                                assert_eq!(sample(454,tag,night,mode,input,&mut out).is_some(), allowed);
                                if !allowed { continue; }
                                let query = test < 0 && policy == 0 && (mode > 0 || profile >= 5)
                                    && (-1..=1).contains(&night);
                                let expected = decide(456,profile,base,night,test,0);
                                let mut got = [0; 4];
                                for (dst, word) in got.iter_mut().zip(out.slice().as_chunks::<4>().0) {
                                    *dst = i32::from_be_bytes(*word);
                                }
                                assert_eq!(got,[policy, i32::from(expected as i8), setting, i32::from(query)]);
                            }
                            for choice in -1..=3 {
                                let mut result = [0; 4];
                                let mut out = Output::new(&mut result);
                                assert_eq!(sample(455,tag,night,choice,input,&mut out).is_some(), allowed);
                                if !allowed { continue; }
                                let valid = (0..=1).contains(&night) && (test < 0 || test == night)
                                    && (policy == 0 || policy == night + 1) && choice == setting;
                                assert_eq!(i32::from_be_bytes(result), if valid { policy } else { -1 });
                            }
                        }
                    }
                }
                for prefix in 0..input.len() {
                    let mut b = [0; 16];
                    assert!(sample(454, 0, 0, 0, &input[..prefix], &mut Output::new(&mut b)).is_none());
                }
            }
        }
    }

    #[test]
    fn a_fixed_policy_never_hides_a_center_test_or_its_end() {
        for mode in 0..=2 {
            assert_eq!(decide(456, 6, mode, 0, 1, 0), 513);
            assert_eq!(decide(456, 6, mode, 1, 0, 0), 256);
            assert_eq!(decide(456, 5, mode, 0, 1, 0), 1);
        }
        assert_eq!(watch(0, -1, 1, -1), 1);
        assert_eq!(watch(2, 0, 0, 1), 0);
        assert_eq!(watch(28, -1, -1, 1), 1);
        assert_eq!(watch(12, -1, -1, 1), 0);
        assert_eq!(watch(24, -1, -1, 1), 0);
        assert_eq!(decide(460, 15, 0, 1, 0, 0), 1);
        assert_eq!(decide(460, 7, 0, 1, 0, 0), 0);
        for watch in [0, 1, 3, 4, 5, 7] {
            assert_eq!(decide(460, 3, 0, 1, watch, 0), if watch == 1 { 0 } else { 6 });
        }
        assert_eq!(decide(461, 0, 0, -1, 0, 0), 2);
        assert_eq!(decide(461, 1, 0, -1, 1, 0), 1);
        assert_eq!(decide(461, 1, 0, 0, 1, 0), 0);
        assert_eq!(decide(461, 1, 1, -1, 1, 0), 0);
    }
}
