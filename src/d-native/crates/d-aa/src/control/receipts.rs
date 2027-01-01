// SPDX-License-Identifier: GPL-3.0-or-later
//! Service 13 receipts shared by the live UI and the phone listener.
//! The controller has one worker. JNI only updates its own object arrays.
//! Values are acknowledged after the OEM sender returns, never at plan time.
use super::catalog::SLOTS;
const UNSEEN: i32 = -2;
const MAX: i32 = 99_999_999;

fn diagnostics(op: i32, w: &mut [i32], x: i64, y: i64) -> Option<i32> {
    let [_, _, peak, ok, refused, tx, rx, owner, layout, fp, left, right, compact] = w else {
        return None;
    };
    let a = i32::try_from(x).ok()?;
    let b = i32::try_from(y).ok()?;
    let add = |v: i32, n: i32, max| v.saturating_add(n).clamp(0, max);
    match op {
        136 | 137 => {
            if op == 136 {
                *peak = 0;
                *layout = 1;
                *fp = -1;
                *left = 0;
                *right = 0;
                *compact = 0;
            }
            *ok = 0;
            *refused = 0;
            *tx = 0;
            *rx = 0;
            *owner = 0;
        }
        138 => {
            *ok = 0;
            *refused = 0;
        }
        139 if (1..=3).contains(&a) => {
            *peak = if b == 1 { a } else { (*peak).max(a) };
        }
        140 => {
            *ok = a.clamp(0, 99);
            *refused = add(*refused, b, 99);
            *peak = (*peak).max(if *ok > 0 { 3 } else { 2 });
        }
        141 => *rx = add(*rx, 1, 999),
        142 => *tx = add(*tx, a, 999),
        143 => {
            if a != 0 {
                *owner = 1;
            } else if (10..=16).contains(&b) {
                *owner = b;
            } else {
                return Some(0);
            }
        }
        _ => return None,
    }
    Some(1)
}

fn listener(op: i32, w: &mut [i32], x: i64) -> Option<i32> {
    let (header, slots) = w.split_first_chunk_mut::<5>()?;
    let [count, heard, forced, sent, driver] = header;
    let (arrays, tail) = slots.as_chunks_mut::<SLOTS>();
    let [order, levels, observed] = arrays else {
        return None;
    };
    if !tail.is_empty() {
        return None;
    }
    let mask = i32::try_from(x).ok()?;
    if mask < 0 || mask >> SLOTS != 0 || *heard >> SLOTS != 0 || heard.count_ones() as i32 != *count
    {
        return None;
    }
    match op {
        144 => {
            *count = 0;
            *heard = 0;
            *forced = 0;
            *sent = 0;
            *driver = -1;
            levels.fill(UNSEEN);
        }
        145 => {
            let mut seen = 0;
            for &p in observed.iter().take(mask.count_ones() as usize) {
                let pair = usize::try_from(p).ok()?;
                let bit = 1i32.checked_shl(u32::try_from(pair).ok()?)?;
                if bit & mask == 0 || bit & seen != 0 {
                    return None;
                }
                seen |= bit;
                if *heard & bit == 0 {
                    *order.get_mut(usize::try_from(*count).ok()?)? = p;
                    *count = count.checked_add(1)?;
                    *heard |= bit;
                    *levels.get_mut(pair)? = UNSEEN;
                }
            }
        }
        146 => {
            if mask & !*heard != 0 {
                return None;
            }
            for (p, (level, &new)) in levels.iter_mut().zip(observed.iter()).enumerate() {
                let bit = 1i32.wrapping_shl(p as u32);
                if mask & bit == 0 {
                    continue;
                }
                if *forced & bit == 0 && *level != UNSEEN {
                    *sent |= bit;
                }
                *level = new;
                if p == 0 {
                    *driver = new;
                }
            }
            *forced &= !mask;
        }
        147 => {
            *forced |= mask & *heard;
        }
        148 => *sent = 0,
        _ => return None,
    }
    Some(1)
}

// Latest service-13 declaration. It records no property names, areas or
// values. A response proves only a local reply, never physical movement.
fn responses(w: &mut [i32], event: i64, reason: i64) -> Option<i32> {
    let [since, valid, done, failed, replaced, malformed, last, operations] = w else {
        return None;
    };
    let increment = |v: &mut i32| *v = v.saturating_add(1).min(999);
    match event {
        0 => {
            *since = reason.clamp(0, i64::from(MAX)) as i32;
            *valid = 0;
            *done = 0;
            *failed = 0;
            *replaced = 0;
            *malformed = 0;
            *last = -1;
            *operations = 0;
        }
        8 => increment(valid),
        9 => {
            *last = (reason & 255).clamp(0, 26) as i32;
            *operations = (reason >> 8).clamp(0, 99) as i32;
            match *last {
                0 => increment(done),
                16 => increment(replaced),
                _ => increment(failed),
            }
        }
        12 => increment(malformed),
        _ => return None,
    }
    Some(1)
}

// Header queries are read-only, including the raw, uncombined controls
// used by the settings view. Never infer availability from layout membership.
fn layout_query(w: &[i32], key: i64, pair: i64) -> Option<i32> {
    use d_climate_wire::aa_layout::{Spec, COMPACT_FAN, MIGRATED_EMPTY};
    let (&[id, _, smart, flags], slots) =
        w.split_first_chunk::<4>().unwrap_or((&[1, 0, 15, 0], &[]));
    Some(match key {
        0 => id,
        1 => smart,
        2 => i32::from(flags & COMPACT_FAN != 0),
        3 => i32::from(flags & MIGRATED_EMPTY != 0),
        4 => i32::from(slots.contains(&i32::try_from(pair).ok()?)),
        5 => i32::from(slots.iter().any(|&s| s == 0 || s == 1)),
        6 => i32::from(u8::try_from(pair).ok().and_then(Spec::preset).is_some()),
        7 => super::state::mode_mask(i32::try_from(pair).ok()?),
        _ => return None,
    })
}

// Values are snapshots of Android getters, in priority order. 0 denies,
// 1 confirms, -1 means the stock service did not yield an answer.
// A camera query can block. The same screen can lose eligibility without
// a lifecycle callback, so require both observations of the window and call.
pub(crate) fn gate(facts: &[i32]) -> Option<i32> {
    // Same registration, first window, call, camera, second window and call.
    const REASONS: [i32; 12] = [1, 1, 2, 3, 3, 4, 5, 1, 2, 3, 3, 4];
    if facts.len() != REASONS.len() {
        return None;
    }
    for (&observed, reason) in facts.iter().zip(REASONS) {
        if observed != 1 {
            return Some(if observed == 0 { reason } else { 6 });
        }
    }
    Some(0)
}

// The AA worker is the only writer. Session handshakes may be replayed
// once for a new log generation. A previous channel never contributes a
// LISTEN to a new registration, even on an immediate close and open.
fn journal(row: &mut [i32], event: i64, value: i64) -> Option<i32> {
    const DECLARATION: i32 = 1;
    const OPEN: i32 = 2;
    const LISTEN: i32 = 4;
    let [seen, lo, hi, generation, reading, range, reason] = row else {
        return None;
    };
    let mut actions = 0;
    match event {
        1 => {
            *seen = (*seen | DECLARATION) & !LISTEN;
        }
        2 => {
            *seen |= OPEN;
            *lo = value as i32;
            *hi = (value >> 32) as i32;
        }
        3 | 5 => {
            *seen &= DECLARATION;
            if event == 5 {
                *reading = -1;
            }
        }
        4 => *seen |= LISTEN,
        6 => *generation = i32::try_from(value).ok()?,
        7 => {
            let next = i32::try_from(value).ok()?;
            if *generation != next {
                *generation = next;
                *reading = -1;
                *range = -1;
                *reason = -1;
                actions = *seen;
            }
        }
        8 => {
            let next = i32::try_from(value).ok()?;
            if next >= 0 && next != *reading {
                *reading = next;
                actions = 1;
            }
        }
        9 => {
            let profile = value as i32;
            let source = ((value >> 32) & 0xffff) as i32;
            let enabled = value >> 48 != 0;
            if profile != *range {
                *range = profile;
                actions = 1;
            }
            if enabled && *reason != source {
                *reason = source;
                actions |= 2;
            }
        }
        _ => return None,
    }
    Some(actions)
}

#[inline(never)]
pub(crate) fn dispatch(op: i32, w: &mut [i32], x: i64, y: i64) -> Option<i32> {
    match op {
        136..=143 => diagnostics(op, w, x, y),
        151 => responses(w, x, y),
        211 => journal(w, x, y),
        167 => layout_query(w, x, y),
        168 => gate(w),
        // SDP must be published at GalReceiver.init, before a user can arm
        // a single send. Developer EV capability is not permission to send.
        169 => match (&*w, x) {
            ([1, 1, 0, _, _, _], -1) => Some(1),
            (_, -1) => Some(0),
            ([1, 1, 1, _, _, _], _) => Some(-5), // stock 1.6
            ([1, 1, 0, 1, state, opened], request) => Some(match state {
                0 => -2, // no declaration in this session
                1 => -4, // local create failed
                2 => -6, // receiver replaced
                3 if request == 0 => *opened,
                3 if request > 0 && request == i64::from(*opened) => 1,
                _ => -1,
            }),
            _ => Some(-3), // no authority
        },
        179 => Some((x as i32).wrapping_add(1).max(1)),
        180 if (0..=4).contains(&x) => Some(if y != 1 && matches!(x, 0 | 4) {
            5
        } else {
            x as i32
        }),
        144..=148 => listener(op, w, x),
        149 => Some(x.clamp(0, 35) as i32),
        150 => Some(if (0..i64::from(MAX)).contains(&x) {
            (x as i32).wrapping_add(1)
        } else {
            1
        }),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn late_log_start_replays_only_the_active_session_and_resets_suppression() {
        let mut w = [0, 0, 0, -1, -1, -1, -1];
        for (event, value, expected) in [
            (1, 0, 0),
            (2, 1_i64 << 34, 0),
            (4, 0, 0),
            (7, 9, 7),
            (7, 9, 0),
            (8, 3, 1),
            (8, 3, 0),
            (8, -1, 0),
            (9, 5, 1),
            (9, 5, 0),
            (9, (1 << 48) | 5, 2),
            (9, (1 << 48) | 5, 0),
            (7, 10, 7),
            (8, 3, 1),
            (9, (1 << 48) | 5, 3),
            (5, 0, 0),
            (7, 11, 1),
            (2, 55, 0),
            (7, 12, 3),
            (4, 0, 0),
            (6, 13, 0),
            (7, 13, 0),
            (3, 0, 0),
            (7, 14, 1),
        ] {
            assert_eq!(journal(&mut w, event, value), Some(expected));
            if value == 1_i64 << 34 {
                assert_eq!(w[2], 4)
            }
        }
        assert_eq!(journal(&mut w, 42, 0), None);
    }

    #[test]
    fn new_delivery_does_not_ack_a_failed_prefix_or_echo_initial_subscription() {
        let mut w = [0; 5 + SLOTS * 3];
        assert_eq!(dispatch(144, &mut w, 0, 0), Some(1));
        w[49..52].copy_from_slice(&[2, 0, 7]);
        assert_eq!(dispatch(145, &mut w, 133, 0), Some(1));
        assert_eq!(&w[5..8], &[2, 0, 7]);
        dispatch(147, &mut w, 133, 0).unwrap();
        w[51] = 5;
        w[49] = 42;
        dispatch(146, &mut w, 4, 0).unwrap();
        assert_eq!(&w[..5], &[3, 133, 129, 0, -1]);
        assert_eq!(w[27], UNSEEN);
        dispatch(146, &mut w, 1, 0).unwrap();
        assert_eq!(&w[..5], &[3, 133, 128, 0, 42]);
        w[49] = 44;
        dispatch(146, &mut w, 1, 0).unwrap();
        assert_eq!(&w[..5], &[3, 133, 128, 1, 44]);
        w[49] = 7;
        dispatch(145, &mut w, 128, 0).unwrap();
        assert_eq!(w[0], 3);
        let original = w;
        assert_eq!(dispatch(146, &mut w, 8, 0), None);
        assert_eq!(original, w);
    }
    #[test]
    fn response_log_never_promotes_a_replacement_or_unanswered_request() {
        let mut w = [0; 8];
        responses(&mut w, 0, 9210).unwrap();
        for _ in 0..4 {
            responses(&mut w, 8, 0).unwrap();
        }
        for answer in [256, 16, 512 + 12] {
            responses(&mut w, 9, answer).unwrap();
        }
        responses(&mut w, 12, 0).unwrap();
        assert_eq!(w, [9210, 4, 1, 1, 1, 1, 12, 2]);
    }
    #[test]
    fn destination_advertisement_never_grants_permission_to_send() {
        for mask in 0..16 {
            let mut w = [mask&1, (mask>>1)&1, (mask>>2)&1, mask>>3, 3, 7];
            assert_eq!(dispatch(169, &mut w, -1, 0), Some(i32::from(mask & 7 == 3)));
            for token in [0, 6, 7, 8] {
                assert_eq!(dispatch(169, &mut w, token, 0).unwrap() > 0, mask == 11 && matches!(token, 0 | 7));
            }
        }
        for (state, code) in [(0,-2),(1,-4),(2,-6),(3,0)] {
            let mut w=[1,1,0,1,state,0];
            assert_eq!(dispatch(169,&mut w,0,0), Some(code));
            assert!(dispatch(169,&mut w,1,0).unwrap()<0);
        }
    }

    #[test]
    fn pauses_and_unavailable_checks_veto_dispatch() {
        for mask in 0..4096 {
            let mut facts = [1; 12];
            for (i, item) in facts.iter_mut().enumerate() {
                *item = (mask >> i) & 1;
            }
            assert_eq!(gate(&facts).unwrap() == 0, mask == 4095);
        }
        for i in 0..12 {
            let mut facts = [1; 12];
            facts[i] = -1;
            assert_eq!(gate(&facts), Some(6));
        }
        assert_eq!(gate(&[1; 7]), None);
        assert_eq!(dispatch(179, &mut [], i64::from(i32::MAX), 0), Some(1));
        for r in 0..=4 {
            assert_eq!(
                dispatch(180, &mut [], r, 0),
                Some(if r == 0 || r == 4 { 5 } else { r as i32 })
            );
            assert_eq!(dispatch(180, &mut [], r, 1), Some(r as i32));
        }
    }
    #[test]
    fn custom_layout_raw_membership_and_header_queries() {
        let spec = [0, 1, 3, 1, 1, 2, 10];
        for (key, expected) in [(0, 0), (1, 3), (2, 1), (3, 0), (4, 1), (5, 1)] {
            assert_eq!(layout_query(&spec, key, 10), Some(expected));
        }
        assert_eq!(layout_query(&spec, 4, 0), Some(0));
        assert_eq!(layout_query(&[], 0, 0), Some(1));
        assert_eq!(layout_query(&[], 1, 0), Some(15));
        assert_eq!(layout_query(&[0, 0, 0, 2], 3, 0), Some(1));
        for i in -2..256 {
            assert_eq!(
                layout_query(&[], 6, i),
                Some(i32::from((1..=7).contains(&i)))
            );
        }
    }
    #[test]
    fn counts_and_receipts_remain_independent() {
        let mut w = [0; 13];
        dispatch(136, &mut w, 0, 0).unwrap();
        dispatch(139, &mut w, 1, 0).unwrap();
        dispatch(140, &mut w, 16, 0).unwrap();
        dispatch(142, &mut w, 16, 0).unwrap();
        for why in 0..=20 {
            let ok = (10..=16).contains(&why);
            let before = w[7];
            assert_eq!(dispatch(143, &mut w, 0, why), Some(i32::from(ok)));
            assert_eq!(w[7], if ok { why as i32 } else { before });
        }
        dispatch(143, &mut w, 1, 0).unwrap();
        assert_eq!(&w[2..8], &[3, 16, 0, 16, 0, 1]);
        dispatch(141, &mut w, 0, 0).unwrap();
        dispatch(142, &mut w, i64::from(i32::MAX), 0).unwrap();
        assert_eq!(&w[5..7], &[999, 1]);
        dispatch(138, &mut w, 0, 0).unwrap();
        assert_eq!(&w[2..8], &[3, 0, 0, 999, 1, 1]);
    }
}
