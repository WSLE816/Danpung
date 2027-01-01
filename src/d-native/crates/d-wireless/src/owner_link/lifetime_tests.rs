// SPDX-License-Identifier: GPL-3.0-or-later
use super::advance;
use crate::{cp_bootstrap, cp_peer, cp_session};

fn state(flags: i32) -> [i32; 17] {
    let mut v = [0; 17];
    v[..4].fill(-1);
    v[12] = flags;
    v
}

#[test]
fn attachment_spans_the_selection_and_late_wire_closure_keeps_wireless() {
    let mut v = state(2047);
    let now = (3i64 << 32) + 7;
    let pulse =
        |v: &mut [i32], event, flags, profile| advance(event, flags, profile, v, now, 77).unwrap();
    assert_eq!(pulse(&mut v, 4, 1, 3), 0);
    assert_eq!(&v[12..], &[255, 0, 0, 7, 3]);
    assert_eq!(pulse(&mut v, 1, 2, 3), 1);
    assert_eq!(&v[12..], &[37, 7, 3, 7, 3]);
    assert_eq!(pulse(&mut v, 24, 0, 0), 1);
    assert_eq!(v[12], 37);
    pulse(&mut v, 2, 0, 4);
    assert_eq!(v[12], 0);
    pulse(&mut v, 1, 1, 4);
    assert_eq!(pulse(&mut v, 24, 0, 0), 0);
    assert_eq!(v[12], 257);
    assert_eq!(pulse(&mut v, 25, 0, 1), 3);
    assert_eq!(v[12], 259);
    assert_eq!(pulse(&mut v, 26, 1, 0), 1);
    assert_eq!(v[12], 259);
    assert_eq!(pulse(&mut v, 32, 0, 0), 1);
    pulse(&mut v, 27, 64, 0);
    assert_eq!(v[12], 920);
    assert_eq!(pulse(&mut v, 28, 1, 0), 0);
    assert_eq!(v[12], 920);
    assert_eq!(pulse(&mut v, 28, 0, 0), 1);
    assert_eq!(v[12], 904);
    pulse(&mut v, 33, 0, 0);
    assert_eq!(v[12], 776);
    assert_eq!(pulse(&mut v, 28, 0, 0), 0);
    assert_eq!(advance(24, 0, 0, &mut v[..16], 0, 0), None);
    assert_eq!(advance(30, 0, 0, &mut v[..12], 0, 0), None);
    assert_eq!(advance(24, 0, 0, &mut state(2048), 0, 0), None);
}

#[test]
fn phase_uses_the_same_epoch_for_publish_end_and_selection() {
    // Compare the old complete input (12 publication words, flags from
    // Java) with an owner retaining the same facts in its 17-word record.
    for low in 0..256 {
        for bind in [-1, 5] {
            let mut fresh = state(low);
            fresh[2] = bind as i32;
            fresh[3] = (bind >> 32) as i32;
            fresh[4..7].fill(i32::from(bind >= 0));
            let bit = |mask| i32::from(low & mask != 0);
            let end = bit(8);
            let posted = bit(64);
            let stopping = bit(128);
            let compare = |event, flags, profile, all, full| {
                let mut a = fresh;
                let mut b = fresh;
                let prior = advance(event, all, full, &mut a[..12], 5, bind);
                let current = advance(event, flags, profile, &mut b, 5, bind);
                assert_eq!(
                    (prior, &a[..12]),
                    (current, &b[..12]),
                    "state {low}: phase {event}/{flags}"
                );
                assert_eq!(
                    b[12],
                    if event == 10 && current == Some(1) {
                        (low | 64) & !2
                    } else {
                        low
                    }
                );
            };
            for f in 0..32 {
                for refresh in 0..2 {
                    compare(
                        6,
                        refresh,
                        f,
                        end + 2 * refresh,
                        f % 8 + posted * 8 + end * 16 + refresh * 32 + stopping * 64 + f / 8 * 128,
                    );
                }
                for e in [10, 11, 17] {
                    compare(e, f, 0, f % 4 + end * 4 + posted * 8 + f / 4 * 16, 0);
                }
                compare(18, f, 0, f % 8 + end * 8 + f / 8 * 16, 0);
                for reason in 1..=4 {
                    let sample = stopping
                        + f % 4 * 2
                        + i32::from(bind >= 0) * 8
                        + (f / 4 % 4) * 16
                        + bit(32) * 64;
                    let before =
                        cp_session::decide(778, reason, low % 32 + f / 16 * 64, sample, 0, 0, 0);
                    assert_eq!(
                        advance(40, f, reason, &mut fresh.clone(), 0, bind),
                        Some(i64::from(before))
                    );
                }
            }
            for other in 0..4 {
                for stage in 0..3 {
                    for flags in [63, 127, 128, 1023] {
                        let sample = bit(1)
                            + stopping * 2
                            + other % 2 * 4
                            + bit(4) * 8
                            + end * 16
                            + other / 2 * 32;
                        let expected = cp_bootstrap::decide(650, stage, flags, sample, 0, 5, bind);
                        assert_eq!(
                            advance(37 + stage, flags, other, &mut fresh.clone(), 5, bind),
                            Some(i64::from(expected))
                        );
                    }
                }
            }
            compare(12, 0, 0, end + posted * 2, 0);
            compare(12, 1, 0, end + posted * 2 + 4, 0);
        }
    }
}

#[test]
fn compare_each_legacy_transition_from_all_2048_states() {
    let mut checked = 0;
    for before in 0..2048 {
        let bit = |mask| i32::from(before & mask != 0);
        let mut check = |e, f, p, result, expected| {
            let mut v = state(before);
            assert_eq!(advance(e, f, p, &mut v, 100, 42), Some(i64::from(result)));
            assert_eq!(v[12], expected, "{before} {e} {f} {p}");
            checked += 1;
        };
        for f in 0..64 {
            let r = cp_session::signals::decide(828, f * 2 + bit(4), 0, 0, 0, 0, 0);
            check(
                24,
                f,
                0,
                r,
                if r & 1 == 0 {
                    before & 511 | 256
                } else {
                    before
                },
            );
        }
        for f in 0..16 {
            let r = cp_session::decide(
                123,
                (before & 31) | ((f & 8) << 2),
                f & 1,
                f >> 1 & 1,
                f >> 2 & 1,
                0,
                0,
            );
            check(
                26,
                f,
                0,
                r,
                if r == 2 || r == 3 {
                    before & !37
                } else {
                    before
                },
            );
        }
        for f in 0..8 {
            let r = cp_peer::decide(487, f * 4 + bit(1024) + 2 * bit(256), 0, 0, 0, 0, 0);
            check(30, f, 0, r, if r == 1 { before | 1024 } else { before });
            for transport in [0, 1] {
                let r = cp_session::start(transport, f % 2 + (bit(128) << 2) + (f / 2) * 8);
                check(
                    25,
                    f,
                    transport,
                    r,
                    if transport == 1 {
                        (before & !44) | 2
                    } else {
                        (before & !2) | 36
                    },
                );
            }
            for p in 0..16 {
                let r = cp_bootstrap::start(f * 8 + bit(512) + 2 * bit(1) + 4 * bit(2), p, 100, 0);
                check(
                    31,
                    f,
                    p,
                    r,
                    if r > 0 && r & 16 != 0 {
                        before | 512
                    } else {
                        before
                    },
                );
            }
        }
    }
    assert_eq!(checked, 475136);
}
