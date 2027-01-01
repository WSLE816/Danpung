// SPDX-License-Identifier: GPL-3.0-or-later
//! Validate a 0x5201 keepalive against the last successful cluster write.
//! 1 accepts an exact distance. 2 may only renew the same held maneuver.
//! An absent component field means broadcast, never another component's reply.
use super::tbt_distance::HOLD_MS;

fn component(id: i32) -> bool {
    (0..=65535).contains(&id)
}
pub(super) fn admit(id: i32, flags: i32, step: i32, ids: &[i32], age: i64) -> i64 {
    if !component(id) || flags & 15 != 1 || !(ids.is_empty() || ids.contains(&id)) {
        return 0;
    }
    match step {
        0..=99_999_999 => 1,
        -1 if flags & 16 != 0 && (0..=HOLD_MS).contains(&age) => 2,
        _ => 0,
    }
}

pub(super) fn accept(plan: i32, index: i32, kind: i32, values: &[i32]) -> i64 {
    let &[bits, list, stamp, stored, signal, route, trip, live] = values else {
        return 0;
    };
    if !matches!(plan, 1 | 2) || !component(index) || bits & 32 == 0 {
        return 0;
    }
    // An explicit item 13 controls this packet. With no list, consult
    // the saved stamp and require a real table entry for a held reply.
    if bits & 1 != 0 {
        if list != index {
            return 0;
        }
    } else if (bits & 2 != 0 && stamp != index)
        || (bits & 4 != 0 && stored != index)
        || (plan == 2 && bits & 4 == 0)
    {
        return 0;
    }
    if plan == 2 && !(signal == 1 || (signal == -1 && route == 1 && trip >= 0)) {
        return 0;
    }
    if bits & 8 == 0 {
        return i64::from(plan == 1);
    }
    i64::from(bits & 16 != 0 && live == kind)
}

// A confirmed cluster write inherits other output channels only from
// the same owner/scope. A saved turn and the new presentation may differ
// during a held distance. Keep the actual sent shape separately for arrival.
pub(super) fn written(projection: i32, prior: i32, length: i32, data: &mut [i32]) -> Option<i64> {
    let [icon, shape, direction, side, actual, angle, _, offset] = data else {
        return None;
    };
    if !(0..=255).contains(&prior) || length < -1 {
        return None;
    }
    let keep = prior & 128 != 0;
    let mut flags = prior & 8;
    if prior & 32 != 0 {
        flags |= prior & 7;
    }
    if prior & 16 != 0 {
        flags |= prior & 4;
    }
    if length < 4 {
        *actual = -1;
    }
    if (length < 0 && projection == 3) || *actual == 3 {
        flags |= 32;
    }
    if keep {
        if length < 0 {
            return None;
        }
        if prior & 64 != 0 {
            flags |= 16;
        }
    } else {
        *icon = projection;
        if length >= 4 {
            *shape = *actual;
            *direction = *angle;
            *side = *offset;
        } else {
            *shape = projection;
            *direction = 0;
            *side = 0;
        }
    }
    // Keep the same slot layout as the expiry and retry paths.
    let outputs = 4 | (flags & 8) | ((flags & 1) << 1) | ((flags & 2) << 3) | ((flags & 4) >> 2);
    Some(i64::from(flags | (outputs << 8)))
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    match op {
        // A live exact or independently verified derived distance authorizes
        // the HUD. Inferring a missing turn additionally requires DM=0 and an
        // observed exit angle on this same, active route.
        790 => {
            if x != 1
                || !matches!(d, 1 | 3)
                || super::tbt_progress::decide(79, a, b, c, 1, 0, 0) != 1
            {
                0
            } else if y == 0 && d == 3 {
                3
            } else {
                1
            }
        }
        // Inference cannot cross an angle change between projection and format.
        791 => i32::from(a == 0 && b == 1 && c == d && x == 1),
        // Only a live, idle receipt may be promoted to distance-only.
        792 => i32::from(a == 3 && b == c),
        711 => i32::from(component(a)),
        // Require a semantic turn and a live matching receipt for a tunnel
        // estimate. Arrival, empty and end symbols never become speed samples.
        768 => i32::from(a == 15 && b == 1 && c > 0 && !matches!(c, 3 | 112..=114) && d > 0),
        769 => i32::from(a == 0x1ff && b == 1),
        770 => i32::from(a == 0x7f && b == c),
        // A destination may only be remembered against a real, approved stamp.
        771 => i32::from(a == 0x3ff),
        772 => i32::from(a == 0x7f),
        773 => i32::from(matches!(a, 0 | 1) && b == 1 && c != 0),
        // Arrival needs a final maneuver, an arrival icon and the matching
        // projected exact-distance sample. Never promote a derived stamp.
        712 => i32::from(a == 1 && b == 7 && matches!(c, 12 | 24 | 25) && (112..=114).contains(&d)),
        713 if a >= 0 && a == b && c >= -1 && (c == -1 || d == 1) => a.max(c),
        714 if a >= 0 && b >= -1 && c >= -1 => a.max(b).max(c),
        // No display when the service, cluster or the stop message was
        // replaced since approval. A release uses its own disabled scope.
        715 => i32::from(a == 0x1f && b == 0 && c == d),
        // First copy opens a window. Bursts do not reconfirm an old step.
        716 if matches!(a, 1 | 2) => {
            if b == 0 {
                a | 4
            } else if c == 1 && super::tbt_distance::decide(88, a, 0, 0, 0, x, y) == 1 {
                0
            } else {
                a
            }
        }
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn receipt_keeps_distance_only_across_a_main_switch_but_never_a_previous_turn() {
        for previous in 0..256 {
            for n in [-1, 0, 3, 4, 8] {
                let mut row = [173, 25, 90, 2, 3, 270, 0, 1];
                let result = written(66, previous, n, &mut row);
                if n < 0 && previous & 128 != 0 {
                    assert_eq!(result, None);
                    continue;
                }
                let plan = result.unwrap() as i32;
                assert_eq!(plan & 3, if previous & 32 != 0 { previous & 3 } else { 0 });
                assert_eq!(plan & 4, if previous & 48 != 0 { previous & 4 } else { 0 });
                assert_eq!(plan & 8, previous & 8);
                assert_eq!(plan & 16 != 0, previous & 192 == 192);
                assert_eq!(plan & 32 != 0, n >= 4);
                let outputs = plan >> 8;
                assert_eq!(outputs & 4, 4);
                assert_eq!(outputs & 1 != 0, plan & 4 != 0);
                assert_eq!(outputs & 2 != 0, plan & 1 != 0);
                assert_eq!(outputs & 16 != 0, plan & 2 != 0);
                assert_eq!(outputs & 8, plan & 8);
                assert_eq!(
                    &row[..4],
                    if previous & 128 != 0 {
                        &[173, 25, 90, 2]
                    } else if n >= 4 {
                        &[66, 3, 270, 1]
                    } else {
                        &[66, 66, 0, 0]
                    }
                );
            }
        }
        for shape in [-1, 0, 3, 112, 113, 114] {
            assert_eq!(decide(768, 15, 1, shape, 173, 0, 0), 0);
        }
        for (op, mask) in [(768, 15), (769, 511), (770, 127), (771, 1023), (772, 127)] {
            for facts in 0..=mask {
                assert_eq!(decide(op, facts, 1, 1, 1, 0, 0), i32::from(facts == mask));
            }
        }
    }

    #[test]
    fn fresh_distance_and_inferred_angle_have_separate_permissions() {
        for state in 0..=2 {
            for kind in -3..=5 {
                for flags in 0..=7 {
                    for typ in [0, 1, 52] {
                        let ok = state == 1 && matches!(kind, 1 | 3) && matches!(flags, 1 | 3);
                        let infer = ok && flags == 3 && typ == 0;
                        let result = decide(790, kind, 48, 48, flags, state, typ);
                        assert_eq!(result > 0, ok);
                        assert_eq!(result == 3, infer);
                        assert_eq!(decide(790, kind, 48, 49, flags, state, typ), 0);
                    }
                }
            }
        }
        assert_eq!(decide(791, 0, 1, -120, -120, 1, 0), 1);
        assert_eq!(decide(791, 0, 1, -120, 120, 1, 0), 0);
        assert_eq!(decide(791, 1, 1, -120, -120, 1, 0), 0);
        for guard in 0..256 {
            assert_eq!(decide(792, guard, 5, 5, 0, 0, 0), i32::from(guard == 3));
            assert_eq!(decide(792, guard, 5, 1, 0, 0, 0), 0);
        }
    }
    #[test]
    fn own_and_unaddressed_replies_require_a_live_receipt() {
        for bits in 0..32 {
            for ids in [&[][..], &[2][..], &[1][..], &[2, 1][..]] {
                let matches = ids.is_empty() || ids.contains(&1);
                assert_eq!(
                    admit(1, bits, 4, ids, -1),
                    i64::from(matches && bits & 15 == 1)
                );
                for age in [-1, 0, 180_000, 180_001] {
                    assert_eq!(
                        admit(1, bits, -1, ids, age),
                        2 * i64::from(matches && bits == 17 && (0..=180000).contains(&age))
                    );
                }
            }
        }
    }
    #[test]
    fn reply_never_replaces_maneuver_or_overrides_a_termination() {
        let r = [62, 0, 7, 7, -1, 1, 3000, 13];
        assert_eq!(accept(2, 7, 13, &r), 1);
        for i in 2..=7 {
            let mut m = r;
            m[i] = -2;
            assert_eq!(accept(2, 7, 13, &m), 0);
        }
        for bit in [4, 8, 16, 32] {
            let mut m = r;
            m[0] ^= bit;
            assert_eq!(accept(2, 7, 13, &m), 0);
        }
        assert_eq!(accept(1, 7, 13, &[32, 0, 0, 0, 0, 0, 0, 0]), 1);
        assert_eq!(accept(1, 7, 13, &[33, 8, 0, 0, 0, 0, 0, 0]), 0);
        assert_eq!(accept(1, 7, 13, &[41, 7, 0, 0, 0, 0, 0, 13]), 0);
    }
    #[test]
    fn exact_arrival_and_deferred_confirmation() {
        for id in 0..=32 {
            for symbol in 110..=116 {
                assert_eq!(
                    decide(712, 1, 7, id, symbol, 0, 0) == 1,
                    matches!(id, 12 | 24 | 25) && (112..=114).contains(&symbol)
                );
            }
        }
        assert_eq!(decide(713, 90, 90, 130, 1, 0, 0), 130);
        assert_eq!(decide(713, 90, 90, 130, 0, 0, 0), -1);
        assert_eq!(decide(714, 120, 80, 100, 0, 0, 0), 120);
        assert_eq!(decide(714, 120, -1, -2, 0, 0, 0), -1);
        for (kind, age) in [(1, 250), (2, 1500)] {
            assert_eq!(decide(716, kind, 0, 1, 0, age, 0), kind | 4);
            assert_eq!(decide(716, kind, 1, 1, 0, age - 1, 0), kind);
            assert_eq!(decide(716, kind, 1, 1, 0, age, 0), 0);
        }
    }
}
