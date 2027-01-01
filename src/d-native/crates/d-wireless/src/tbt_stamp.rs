// SPDX-License-Identifier: GPL-3.0-or-later
//! CP 0x5201 distance stamp. The VM keeps weak references and a numeric
//! snapshot per component. No state is shared between sessions in this DSO.
//! Commit only after both getters and the optional hold guard succeeded.
use crate::{tbt_display, tbt_distance};

const CONSISTENT: i32 = 1;
const COARSE: i32 = 2;
const ROUNDED: i32 = 4;
const OVER: i32 = 8;
const INVALID: i32 = 16;

// History bits. Previous displays do not refresh a trusted observation.
const GOOD: i32 = 1;
const FINE: i32 = 2;
const VERIFIED: i32 = 4;
const VALID_TEXT: i32 = 8;

// Android adapter commands. Low byte is the distance kind.
pub(super) const EFFECTS: i32 = 7 << 4;
pub(super) const VALID: i32 = 1 << 4;
pub(super) const REJECT: i32 = 2 << 4;
pub(super) const OVERRIDE: i32 = 3 << 4;
pub(super) const PRESERVE: i32 = 4 << 4;
const CLEAR: i32 = 1 << 8;
const CARRY_REF: i32 = 1 << 9;
const KEEP_TEXT: i32 = 1 << 10;
const REUSE: i32 = 1 << 11;
const CHECK_HOLD: i32 = 1 << 12;
const KEEP_REFRESH: i32 = 1 << 13;

// Select the receipt source before invoking any mutating progress getter.
// Input flags: begun, explicit arrived, approved detail, display, unit, trip.
// Low bits name the source, bits 3..5 request the platform operations. The
// high bits complete update()'s immutable observations without a second parse.
pub(super) fn prepare(
    raw: i32,
    stored: i32,
    state: i32,
    flags: i32,
    prior: i64,
    index: i64,
) -> i32 {
    if flags & !63 != 0 || !matches!(prior, 0..=2) {
        return -1;
    }
    let arrived = state == 2 && flags & 2 != 0;
    let exact = stored == raw || (stored < 0 && flags & 1 == 0);
    let evidence = i32::from(arrived) | (i32::from(exact) << 1);
    let source = tbt_distance::decide(81, raw, evidence, 0, 0, 0, 0);
    if source < 0 {
        return -1;
    }
    let mut plan = source;
    if prior == 1 && state == 1 && source == 1 {
        plan |= 8;
    }
    if source == 3 && flags & 4 != 0 {
        plan |= 16;
    }
    if (0..=65535).contains(&index) {
        plan |= 32;
    }
    let evidence = i32::from(prior == 2)
        | (i32::from(flags & 4 != 0) << 1)
        | (i32::from(stored >= 0) << 6)
        | (i32::from(flags & 24 != 0) << 7)
        | (i32::from(state == 1) << 8)
        | (i32::from(flags & 32 != 0) << 9)
        | (i32::from(raw == -1 && !arrived) << 11);
    plan | (evidence << 8)
}

// Require the same visible output, independently verified previous distance,
// a derived overrun, matching live indices, reference and intact geometry.
// The first hold disarms the bar. No later receipt can extend its lifetime.
pub(super) fn hold(
    facts: i32,
    verified: i32,
    state: i32,
    previous: i32,
    now: i64,
    since: i64,
) -> i32 {
    const MATCH: i32 = (1 << 14) - 1;
    const HELD: i32 = 1 << 14;
    if facts & !HELD != MATCH || verified < 0 || state != 1 || previous != 1 {
        return 0;
    }
    if facts & HELD == 0 {
        return 1;
    }
    match now.checked_sub(since) {
        Some(age) if (0..=tbt_distance::HOLD_MS).contains(&age) => 2,
        _ => 0,
    }
}

// The OEM calls projection() and routeUpdated() for the same packet.
// Keep the four scope checks together. Reusing a dispatch result may
// never cross the owner, guidance scope, route object or approval token.
pub(super) fn previous(flags: i32, old: i32, new: i32, words: &[i32]) -> Option<i64> {
    let [pending, action, ..] = words.get(25..)? else {
        return None;
    };
    if words.len() != 29 {
        return None;
    }
    Some(if flags & 15 != 15 {
        0
    } else if flags & 16 != 0 && *pending == new && matches!(action, 1 | 2) {
        if *action == 1 {
            3
        } else {
            4
        }
    } else if old != new {
        1
    } else if flags & 96 == 32 {
        5
    } else {
        2
    })
}

// Called only for a different active index with an exact item 10.
// A rejected/repeated packet may not change the saved trusted distance.
pub(super) fn changed(
    raw: i32,
    old: i32,
    new: i32,
    words: &mut [i32],
    now: i64,
    leg: i64,
) -> Option<i64> {
    let (stamp, tail) = words.split_first_chunk_mut::<25>()?;
    let [pending, action, hi, lo] = tail else {
        return None;
    };
    let at = pair(stamp[1], stamp[2]);
    if stamp[0] & VERIFIED == 0 || at == i64::MIN {
        return Some(0);
    }
    let kind = super::tbt_distance::decide(
        83,
        old,
        new,
        stamp[3],
        raw,
        now.saturating_sub(at),
        i64::from(leg as i32),
    );
    if kind <= 0 {
        return Some(0);
    }
    let same = *pending == new && *action == kind;
    let plan = super::tbt_receipt::decide(
        716,
        kind,
        i32::from(same),
        (leg >> 32) as i32,
        0,
        now.saturating_sub(pair(*hi, *lo)),
        0,
    );
    if plan <= 0 {
        return Some(0);
    }
    if plan & 4 != 0 {
        *pending = new;
        *action = kind;
        *hi = (now >> 32) as i32;
        *lo = now as i32;
    }
    Some(i64::from(kind))
}

fn pair(hi: i32, lo: i32) -> i64 {
    (i64::from(hi) << 32) | i64::from(lo as u32)
}

fn number(digits: i64, unit: i32, op: i32) -> f64 {
    let bits = tbt_display::evaluate(op, unit, 0, &[], digits);
    if bits < 0 {
        -1.0
    } else {
        f64::from_bits(bits as u64)
    }
}

fn facts(exact: i32, unit: i32, digits: i64) -> i32 {
    match tbt_display::evaluate(5, exact, unit, &[], digits) {
        f @ 0..=15 => f as i32,
        _ => INVALID | OVER,
    }
}

pub(super) fn incompatible(trip: i32, meters: i32, unit: i32, digits: i64) -> i64 {
    i64::from(
        trip >= 0
            && (meters > trip || meters < 0 && unit >= 0 && facts(trip, unit, digits) & OVER != 0),
    )
}

/// First 18 words are committed history. The tail is overwritten for each
/// callback before entering the reducer. A timeout never renews a stamp.
pub(super) fn update(
    source: i32,
    unit: i32,
    input: i32,
    data: &mut [i32],
    now: i64,
    digits: i64,
) -> Option<i64> {
    if !matches!(data.len(), 25 | 29) {
        return None;
    }
    let [flags, hi, lo, verified, max_verified, saved_unit, valid_unit, dh, dl, ph, pl, vh, vl, old_type, old_leg, lh, ll, last_kind, new_type, new_leg, nh, nl, candidate, trip, bounds] =
        *data.first_chunk::<25>()?;
    if !matches!(source, 0 | 1 | 3 | 5)
        || !(0..4096).contains(&input)
        || !(0..16).contains(&flags)
        || !(0..8).contains(&bounds)
    {
        return None;
    }
    let same = input & 1 != 0;
    let approved = input & 2 != 0;
    let had_ref = input & 4 != 0;
    let leg_seq = pair(nh, nl);
    let old_seq = pair(lh, ll);
    let changed = approved
        && had_ref
        && (input & 8 != 0
            || leg_seq >= 0 && old_seq != leg_seq
            || old_leg >= 0 && new_leg != old_leg);
    let at = pair(hi, lo);
    let largest = verified.max(max_verified);
    let replaced = old_type >= 0 && new_type >= 0 && old_type != new_type;
    let invalidate = i32::from(replaced) | (i32::from(changed) << 1);
    let fresh = same
        && at != i64::MIN
        && tbt_distance::decide(80, 0, 0, 0, 0, now.wrapping_sub(at), 0) == 1
        && (!approved
            || tbt_distance::decide(82, invalidate, largest.max(old_leg), new_leg, 0, 0, 0) == 0);

    let display_min = f64::from_bits(pair(dh, dl) as u64);
    let pair_min = f64::from_bits(pair(ph, pl) as u64);
    let old_digits = pair(vh, vl);
    let good = flags & GOOD != 0;
    let fine = flags & FINE != 0;
    let trusted = flags & VERIFIED != 0;
    let has_valid = flags & VALID_TEXT != 0;
    let same_text = input & 16 != 0 && saved_unit == unit;
    let has_text = input & 32 != 0;
    let pair_m = number(digits, unit, 3);
    let have_pair = pair_m >= 0.0;
    // A sibling item may be a valid pair while the cached OEM field is absent.
    // In that case it may prevent replay, but cannot prove a distance.
    let raw = if has_text { digits } else { -1 };
    let prior = if fresh { verified } else { -1 };
    let mut kind = 0;
    let mut meters = -1;
    let mut command = 0;
    let mut consistent = false;
    let mut quality = 0;
    let mut minimum = -1.0;
    match source {
        0 => command = CLEAR,
        1 | 5 => {
            kind = source;
            meters = if kind == 5 { 0 } else { candidate };
            if have_pair {
                quality = facts(meters, unit, raw);
            }
            consistent = quality & CONSISTENT != 0;
            if kind == 5 {
                command = CLEAR;
            }
            command |= if consistent {
                VALID
            } else if kind == 1 && input & 64 != 0 {
                REJECT
            } else {
                OVERRIDE
            };
        }
        _ if candidate >= 0 => {
            kind = 3;
            meters = candidate;
            if have_pair {
                quality = facts(meters, unit, raw);
            }
            consistent = quality & CONSISTENT != 0;
            if consistent {
                command = PRESERVE;
            }
        }
        _ if have_pair => {
            let current = if has_text { pair_m } else { -1.0 };
            let prev = if fresh && has_valid && unit == valid_unit {
                number(old_digits, unit, 2)
            } else {
                -1.0
            };
            quality = facts(prior, unit, raw);
            let overrun = bounds & 2 != 0;
            let blocked = quality & INVALID != 0
                || overrun && quality & COARSE != 0
                || bounds & 1 != 0 && !overrun
                || trip >= 0 && facts(trip, unit, raw) & OVER != 0;
            let exceeds = fresh
                && ((!good && same_text && (prior < 0 || quality & CONSISTENT == 0))
                    || prior >= 0 && quality & OVER != 0);
            let f = i32::from(fresh)
                | (i32::from(fresh && fine) << 1)
                | (i32::from(fresh && has_valid) << 2)
                | (i32::from(fresh && pair_min >= 0.0 && current > pair_min + 0.0001) << 3)
                | (i32::from(quality & ROUNDED != 0) << 4)
                | (i32::from(prev >= 0.0 && number(raw, unit, 2) > prev + 0.0001) << 5)
                | (i32::from(fresh && display_min >= 0.0 && current > display_min + 0.0001) << 6)
                | (i32::from(exceeds) << 7)
                | (i32::from(overrun) << 8)
                | (i32::from(blocked) << 9);
            // Match Math.round for nonnegative bounded metres even just below 0.5.
            let rounded = if current < 0.0 {
                -1
            } else {
                let whole = current as i32;
                whole.wrapping_add(i32::from(current - f64::from(whole) >= 0.5))
            };
            let result = tbt_distance::decide(84, f, prior, rounded, 0, 0, 0);
            if result >= 0 {
                kind = 4;
                consistent = true;
                meters = result & 0x07ff_ffff;
                minimum = if result & 0x0800_0000 == 0 && fresh && display_min >= 0.0 {
                    display_min.min(current)
                } else {
                    current
                };
                command = VALID;
            }
        }
        _ if fresh => {
            let incompatible = bounds & 4 != 0;
            let f = i32::from(input & 128 != 0)
                | (i32::from(last_kind == 0) << 1)
                | (i32::from(input & 256 == 0) << 2)
                | (i32::from(incompatible) << 3)
                | (i32::from(trusted) << 4)
                | (i32::from(input & 512 == 0) << 5)
                | (i32::from(good && same_text) << 6)
                | (i32::from(verified >= 0) << 7);
            match tbt_distance::decide(85, f, 0, 0, 0, 0, 0) {
                1 => {
                    kind = 2;
                    command = OVERRIDE;
                }
                2 => {
                    kind = 2;
                    command = VALID;
                }
                _ => {}
            }
        }
        _ => {}
    }
    if kind == 0 && input & 2048 != 0 && !have_pair {
        command |= CHECK_HOLD;
    }

    // Retain an upper bound on an untrusted update without renewing its age.
    let bound =
        fresh && (verified >= 0 || display_min >= 0.0 || has_valid || pair_min >= 0.0 || fine);
    let f = i32::from(fresh)
        | (i32::from(bound) << 1)
        | (i32::from(fresh && fine) << 2)
        | (i32::from(changed) << 3)
        | (i32::from(approved) << 4)
        | (i32::from(fresh && had_ref) << 5)
        | (i32::from(fresh && old_type < 0 && old_leg < 0) << 6)
        | (i32::from(fresh && trusted) << 7);
    let history = tbt_distance::decide(87, kind, f, meters, prior, 0, 0);
    let retain = history & 1 != 0;
    let carry = history & 2 != 0;
    let bind = history & 4 != 0;
    let keep = kind == 2 || retain;
    let observed = if keep {
        at
    } else if kind != 0 {
        now
    } else {
        i64::MIN
    };
    let new_pair = if consistent { pair_m } else { -1.0 };
    if matches!(kind, 1 | 3 | 5) {
        minimum = f64::from(meters).max(new_pair);
    } else if keep {
        meters = verified;
        minimum = display_min;
    }
    let lower = if carry && pair_min >= 0.0 {
        if new_pair >= 0.0 {
            pair_min.min(new_pair)
        } else {
            pair_min
        }
    } else {
        new_pair
    };
    let keep_text = kind == 2 || retain && !have_pair;
    let bind_leg = bind && (!had_ref || changed);
    if carry {
        command |= CARRY_REF;
    }
    if keep_text {
        command |= KEEP_TEXT;
    }
    if kind == 2 && !bind_leg {
        command |= REUSE;
    }
    if kind == 2 || (kind == 0 && same) {
        command |= KEEP_REFRESH;
    }

    let seq = if leg_seq >= 0 {
        leg_seq
    } else if carry {
        old_seq
    } else {
        -1
    };
    let leg = if carry && (old_leg > 0 || !bind_leg) {
        old_leg
    } else if bind {
        new_leg
    } else {
        -1
    };
    let typ = if bind && new_type >= 0 {
        new_type
    } else if carry {
        old_type
    } else {
        -1
    };
    let current_good = if keep_text { good } else { consistent };
    let fine = carry && fine || consistent && quality & (COARSE | INVALID) == 0;
    let valid = if consistent {
        raw
    } else if keep {
        old_digits
    } else {
        -1
    };
    let next_flags = i32::from(current_good)
        | (i32::from(fine) << 1)
        | (i32::from(history & 8 != 0) << 2)
        | (i32::from(consistent && has_text || keep && has_valid) << 3);
    let minimum = minimum.to_bits();
    let lower = lower.to_bits();
    data.get_mut(..18)?.copy_from_slice(&[
        next_flags,
        (observed >> 32) as i32,
        observed as i32,
        meters,
        if carry { largest.max(meters) } else { meters },
        if keep_text { saved_unit } else { unit },
        if consistent {
            unit
        } else if keep {
            valid_unit
        } else {
            -1
        },
        (minimum >> 32) as i32,
        minimum as i32,
        (lower >> 32) as i32,
        lower as i32,
        (valid >> 32) as i32,
        valid as i32,
        typ,
        leg,
        (seq >> 32) as i32,
        seq as i32,
        kind,
    ]);
    // update works on a private candidate. A newly admitted stamp must
    // not inherit the prior index's deferred-message timestamp.
    data.get_mut(25..)?.fill(0);
    Some(i64::from(kind | command))
}

#[cfg(test)]
mod dispatch_tests {
    use super::*;
    #[test]
    fn explicit_item_before_derivation_and_repeated_holds_do_not_restart() {
        for raw in [-2, -1, 0, 42, 99_999_999] {
            for exact in [-1, 0, 42] {
                for state in 0..=2 {
                    for flags in 0..64 {
                        let plan = prepare(raw, exact, state, flags, 1, 65535);
                        let arrived = state == 2 && flags & 2 != 0;
                        let kind = if raw == -2 {
                            0
                        } else if arrived {
                            5
                        } else if raw < 0 {
                            3
                        } else {
                            i32::from(raw == exact || (exact < 0 && flags & 1 == 0))
                        };
                        assert_eq!(plan & 7, kind);
                        assert_eq!(plan & 8 != 0, state == 1 && kind == 1);
                        assert_eq!(plan & 16 != 0, kind == 3 && flags & 4 != 0);
                        assert_eq!(plan >> 8 & 2048 != 0, raw == -1 && !arrived);
                        assert_eq!(plan & 32, 32);
                    }
                }
            }
        }
        assert_eq!(prepare(0, 0, 1, 0, 1, 65536) & 32, 0);
        assert_eq!(prepare(100_000_000, 0, 1, 0, 1, 1), -1);
        for bits in 0..16384 {
            assert_eq!(hold(bits, 0, 1, 1, 0, 0), i32::from(bits == 16383));
        }
        assert_eq!(hold(32767, 35, 1, 1, 181_000, 1000), 2);
        assert_eq!(hold(32767, 35, 1, 1, 181_001, 1000), 0);
        assert_eq!(hold(32767, 35, 1, 1, 999, 1000), 0);
        assert_eq!(hold(32767, 35, 1, 1, i64::MIN, 1), 0);
        assert_eq!(hold(32767, -1, 1, 1, 999, 0), 0);
    }
    #[test]
    fn deferred_step_is_local_to_one_approved_stream() {
        let mut w = [0; 29];
        w[0] = VERIFIED;
        w[2] = 1000;
        w[3] = 20;
        assert_eq!(
            changed(20, 3, 2, &mut w, 1020, -1i32 as u32 as i64),
            Some(1)
        );
        assert_eq!(previous(15 | 16, 3, 2, &w), Some(3));
        for bit in [1, 2, 4, 8] {
            assert_eq!(previous((15 | 16) ^ bit, 3, 2, &w), Some(0));
        }
        let explicit = (1_i64 << 32) | 0xffffffff;
        assert_eq!(changed(20, 3, 2, &mut w, 1269, explicit), Some(1));
        assert_eq!(changed(20, 3, 2, &mut w, 1270, explicit), Some(0));
        assert_eq!(previous(15 | 32, 3, 3, &w), Some(5));
        assert_eq!(previous(15 | 96, 3, 3, &w), Some(2));
        assert_eq!(changed(20, 3, 4, &mut w, 2000, 140), Some(2));
        assert_eq!(previous(15 | 16, 3, 4, &w), Some(4));
        assert_eq!(changed(20, 3, 4, &mut w, 3500, 140), Some(2));
        assert_eq!(
            changed(20, 3, 4, &mut w, 3500, (1_i64 << 32) | 140),
            Some(0)
        );
        assert_eq!(changed(20, 3, 4, &mut w[..28], 3500, 140), None);
    }
}
