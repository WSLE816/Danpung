// SPDX-License-Identifier: GPL-3.0-or-later
//! Per-message VehicleState policy. Android retains the ordered OPACK objects
//! and service handles. These functions keep no reference or cross-session data.
use super::{HEAT, VENT};
use d_kitkat_rt::{record, words::Record};

pub(super) fn seat(id: i64) -> Option<i32> {
    if id == 571 {
        return Some(12);
    }
    HEAT.iter()
        .chain(VENT.iter())
        .enumerate()
        .find_map(|(i, &base)| {
            let offset = id.checked_sub(i64::from(base))?;
            (0..=1)
                .contains(&offset)
                .then_some((i as i32).wrapping_mul(2).wrapping_add(offset as i32))
        })
}

fn registration(register: bool, count: i32, words: &mut [i32]) -> Option<i32> {
    // Counts span chunks; never narrow a 64-bit phone IID to 32 bits.
    let ([total, ac, theme, seats, mask, features], rows) = words.split_first_chunk_mut::<6>()?;
    let items = rows.get_mut(..usize::try_from(count).ok()?.checked_mul(3)?)?;
    for [lo, hi, flags] in items.as_chunks_mut::<3>().0 {
        *total = total.saturating_add(1).min(99999);
        if *flags < 0 {
            *flags = 0;
            continue;
        }
        let id = (i64::from(*hi) << 32) | i64::from(*lo as u32);
        let group = match id {
            512..=767 => Some(&mut *ac),
            768..=1023 => Some(&mut *theme),
            1024..=1279 => Some(&mut *seats),
            _ => None,
        };
        if let Some(n) = group {
            *n = n.saturating_add(1).min(99999);
        }
        *features |= match id {
            1286 => 1,
            3586 => 2,
            3086 => 4,
            _ => 0,
        };
        let visible = *flags & 2 == 0;
        let known = visible && *flags & 1 != 0;
        *flags = if known { 1 } else { 2 };
        if register && visible {
            *flags |= 4;
            if let Some(index) = seat(id) {
                if known {
                    *mask |= 1i32.wrapping_shl(index as u32);
                }
                *flags |= 8;
            }
        }
    }
    Some(0)
}

pub(super) fn legs(facts: i32, n: i32, rows: &[i32]) -> Option<[i32; 5]> {
    if facts & !7 != 0 || n < 0 { return None; }
    let shape = if facts & 4 != 0 { 3 } else if facts & 2 != 0 { 2 } else { facts & 1 };
    let mut counts = [0; 3];
    if shape != 3 || !(1..=8).contains(&n) { return Some([shape, 0, 0, 0, 0]); }
    for (i, &v) in rows.get(..n as usize)?.iter().enumerate() {
        let Some(slot) = counts.get_mut(v as usize) else {
            return Some([3, n, 0, 0, 0]);
        };
        *slot |= 1i32.wrapping_shl(i as u32);
    }
    Some([4, n, counts[0], counts[1], counts[2]])
}

fn diagnostics(outer: i32, inner: i32) -> i32 {
    let hints = ((outer >> 8) | inner | (inner >> 16)) & 255;
    let event = if hints & 135 != 0 {
        5
    } else if hints & 24 != 0 {
        6
    } else if hints != 0 {
        7
    } else if inner >> 24 == 0 {
        8
    } else {
        0
    };
    (event << 8) | hints
}

fn record(lane: i32, event: i32, kind: i32, words: &mut [i32]) -> Option<i32> {
    let [observations, hints, flags] = words else {
        return None;
    };
    if !(0..=1).contains(&lane) || !(1..=8).contains(&event) || !(0..=255).contains(flags) {
        return None;
    }
    let shift = if event == 4 {
        if !(1..=4).contains(&kind) {
            return None;
        }
        kind.wrapping_add(7)
    } else {
        event.wrapping_sub(1)
    };
    let bit = 1i32.wrapping_shl((lane.wrapping_mul(12).wrapping_add(shift)) as u32);
    let added = flags.wrapping_shl((lane as u32).wrapping_mul(8));
    let fresh = (*observations & bit) == 0 || (added & !*hints) != 0;
    *observations |= bit;
    *hints |= added;
    Some(i32::from(fresh))
}

const TURN: i64 = 1316;
const NEXT: i64 = 1324;
const RESET: i64 = 1332;
const VIEW: i64 = 1356;
fn button(id: i64) -> i32 {
    match id {
        TURN => 1,
        NEXT => 2,
        RESET => 3,
        _ => 0,
    }
}

// Keep a mixed VIEW transaction away from the actuator and media paths.
// The phone may read a missing property, but it cannot grant write authority.
fn route(flags: i32, count: i32, id: i64) -> i32 {
    if flags & 1 != 0 {
        if flags & 2 != 0 && count != 1 {
            return 0;
        }
        if id == VIEW {
            return 1;
        }
        let key = button(id);
        if key > 0 {
            return if count == 1 { key.wrapping_add(1) } else { 0 };
        }
    }
    if flags & 4 != 0 && super::volume::item(id) != 0 {
        return 5;
    }
    6
}

// A demo image request is neither a generic button nor a climate write.
// 1 = regular action, 2 = image access, 3 = explicit NO_VALUE.
pub(super) fn control(flags: i32, count: i32, iid: i64) -> i32 {
    if flags & 1 != 0 && iid == 778 {
        return if count == 1 && flags & 6 == 6 { 2 } else { 3 };
    }
    i32::from(flags & 8 != 0 && flags & 48 != 16)
}

// One decision for each ordered write. A rejected seat write can still be
// counted by the local diagnostic; it never acquires the actuator bit.
// Low nibble = UI (1..4), music (5), climate (6), or reject (0).
const LOG_SEAT: i32 = 16;
const CHECK_OEM: i32 = 32;
const OBSERVE: i32 = 64;
const NOTE_VIEW: i32 = 128;
const PAIR: i32 = 256;

pub(super) fn write(flags: i32, count: i32, steps: i32, id: i64, raw: i64) -> i32 {
    let kind = flags >> 8;
    let path = route(flags, count, id);
    if path == 5 && id == 2311 { return 7; } // navigation gain uses its own subscription
    if path == 1 && kind == super::NUM && raw == 1 {
        return path | NOTE_VIEW;
    }
    if path != 6 {
        return path;
    }
    let Ok(iid) = i32::try_from(id) else { return 0 };
    let mut result = if seat(id).is_some() { LOG_SEAT } else { 0 };
    if flags & 24 != 24 || !super::state::acceptable(steps, iid, kind, raw) {
        return result;
    }
    if flags & 4 != 0 {
        if flags & 32 != 0 {
            result |= CHECK_OEM;
        }
        if let Some(index) = super::state::pair(iid) {
            result |= PAIR | ((index as i32) << 9);
        }
    }
    if iid == 260 {
        result |= OBSERVE;
    }
    result | 6
}

// Empty LIVI history. Each group must be sent in one separate notification.
// Kinds index [empty string, numeric zero, true] in the OPACK bridge.
pub(super) fn history(data: &mut [i32]) -> Option<i32> {
    const FIELDS: [i32; 7] = [0, 0, 1, 0, 1, 2, 2];
    let groups = data.get_mut(..140)?.as_chunks_mut::<14>().0;
    for (n, block) in groups.iter_mut().enumerate() {
        let mut id = 3586i32.wrapping_add((n as i32) << 3);
        for (cell, kind) in block.as_chunks_mut::<2>().0.iter_mut().zip(FIELDS) {
            *cell = [id, kind];
            id = id.wrapping_add(1);
        }
    }
    Some(groups.len() as i32)
}

// Stored with the VehicleState monitor. No daemon state, phone ID, or
// mutable global survives a reconnect. Only the Android thread and channel
// references stay in CpDemoPage.
record!(Demo {
    frame: i32,
    remaining: i32,
    archive: bool,
    running: bool,
    missing: i32,
    action: i32,
    seen: i32,
    token: i64,
    last_view: i64,
    started: i64,
    fetch: i64,
});

const FETCH: i32 = 1;
const TOKEN: i32 = 2;
const CLICK: i32 = 4;
const RECEIPT: i32 = 8;
const PERIOD: i64 = 250;

fn accept_view(flags: i32, now: i64, last: i64) -> i32 {
    if flags & 15 != 15 {
        0
    } else if flags & 16 != 0 || now < 0 || (last >= 0 && now.saturating_sub(last) < 5000) {
        1
    } else {
        2
    }
}

pub(super) fn demo(
    event: i32, flags: i32, views: i32, words: &mut [i32], now: i64, id: i64,
) -> Option<i32> {
    if !(1..=255).contains(&views) || words.len() != 15 { return None; }
    let mut s = Demo::get(&mut words.iter())?;
    let idle = !s.running && s.remaining == 0;
    let mut result = 1;
    match event {
        0 => {
            if now < 0 || (s.seen & FETCH != 0 && now.saturating_sub(s.fetch) < 2000) {
                return Some(0);
            }
            s.seen |= FETCH;
            s.fetch = now;
        }
        1 if s.seen & FETCH != 0 => s.archive = true,
        2 if flags & 1 != 0 && button(id) > 0 => {
            if !s.archive || flags & 2 == 0 {
                s.missing |= i32::from(!s.archive) | ((!flags) & 2);
                result = 2;
            } else if !idle {
                s.remaining = 0;
            } else {
                s.started = now;
                s.action = id as i32;
                s.remaining = if id == TURN { views } else { 1 };
            }
        }
        3 => {
            let fresh = s.seen & TOKEN == 0 || s.token != id;
            let facts = (flags & 15) | (i32::from(!idle) << 4);
            let last = if s.seen & CLICK == 0 { -1 } else { s.last_view };
            result = accept_view(if fresh { facts } else { facts & !1 }, now, last);
            if result > 0 { s.seen |= TOKEN; s.token = id; }
            if result == 2 {
                s.last_view = now;
                s.seen |= CLICK | RECEIPT;
            }
        }
        4 if s.seen & RECEIPT != 0 && now == s.last_view => {
            s.seen &= !RECEIPT;
            if idle && flags == 3 {
                s.running = true;
                s.action = VIEW as i32;
                s.started = now;
            } else {
                result = 0;
            }
        }
        5 if s.remaining > 0 && !s.running && s.action != VIEW as i32 => s.running = true,
        6 => { s.running = false; s.remaining = 0; }
        7 => {
            let limit = id.saturating_mul(PERIOD).saturating_add(750);
            return Some(i32::from(s.running && s.remaining > 0 && flags == 3
                && (0..i64::from(views)).contains(&id)
                && (0..=limit).contains(&now.saturating_sub(s.started))));
        }
        8 if s.remaining > 0 && flags & 3 == 3 => {
            if !s.archive || flags & 4 == 0 || !(0..PERIOD).contains(&now.saturating_sub(id))
                || !(0..views).contains(&s.frame)
            {
                s.remaining = 0;
            } else {
                s.frame = if i64::from(s.action) == RESET {
                    0
                } else {
                    s.frame.wrapping_add(1).checked_rem(views)?
                };
                s.remaining = s.remaining.saturating_sub(1);
                result = 2;
            }
        }
        9 if s.running => return Some(if s.action == VIEW as i32 { 1 } else { PERIOD as i32 }),
        _ => return Some(0),
    }
    s.put(&mut words.iter_mut())?;
    Some(result)
}

pub(super) fn dispatch(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    data: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i32> {
    Some(match op {
        66 => return registration(a == 1, b, data),
        68 => diagnostics(a, b),
        69 => return record(a, b, c, data),
        70 => route(a, b, x),
        71 => button(x),
        // A button press either reports its missing prerequisite, stops an
        // existing animation, or consumes one finite animation budget.
        78 => i32::from(a == 1 && x.saturating_sub(y) < super::HOLD),
        79 => i32::from(a == 1 && x.saturating_sub(y) < 1000),
        80 => i32::from(a == 15 && (0..=100).contains(&x)),
        81 => i32::from(a == 7 && matches!(b, 0 | 1) && (0..=100).contains(&x)),
        83 => return seat(x),
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn demo_tracks_one_response_and_discards_late_parking() {
        let mut row = [0; 15];
        let now = i64::from(u32::MAX);
        let id = i64::MIN;
        assert_eq!(demo(3, 15, 12, &mut row, now, id), Some(2));
        assert_eq!(demo(4, 0, 12, &mut row, now, 0), Some(0));
        assert_eq!(demo(4, 3, 12, &mut row, now, 0), Some(0));
        assert_eq!(demo(3, 15, 12, &mut row, now+5000, id), Some(0));
        assert_eq!(demo(3, 15, 12, &mut row, now+5000, -1), Some(2));
        assert_eq!(demo(4, 3, 12, &mut row, now+5000, 0), Some(1));
        assert_eq!(demo(9, 0, 12, &mut row, 0, 0), Some(1));
        assert_eq!(demo(6, 0, 12, &mut row, 0, 0), Some(1));
        assert_eq!(demo(0, 0, 12, &mut row, now, 0), Some(1));
        assert_eq!(demo(0, 0, 12, &mut row, now+1999, 0), Some(0));
        assert_eq!(demo(1, 0, 12, &mut row, 0, 0), Some(1));
        assert_eq!(demo(2, 3, 12, &mut row, now, TURN), Some(1));
        assert_eq!(demo(5, 0, 12, &mut row, 0, 0), Some(1));
        assert_eq!(demo(7, 3, 12, &mut row, now+750, 0), Some(1));
        assert_eq!(demo(7, 3, 12, &mut row, now+751, 0), Some(0));
        assert_eq!(demo(8, 7, 12, &mut row, now+249, now), Some(2));
        assert_eq!(demo(8, 7, 12, &mut row, now+250, now), Some(1));
        assert_eq!(row[0..2], [1,0]);
    }

    #[test]
    fn image_request_never_grants_a_regular_action() {
        for bits in 0..64 {
            for n in 1..=2 {
                let normal = if bits & 8 == 8 && bits & 48 != 16 { 1 } else { 0 };
                assert_eq!(control(bits, n, 778), if bits & 1 == 0 { normal }
                    else if bits & 6 == 6 && n == 1 { 2 } else { 3 });
                assert_eq!(control(bits, n, 779), normal);
            }
        }
    }

    #[test]
    fn write_plan_cannot_grant_a_stale_or_untyped_seat_write() {
        let live = 4 | 8 | 16 | 32 | (super::super::NUM << 8);
        for flags in [live & !8, live & !16, live & 255] {
            assert_eq!(write(flags, 1, 1, 1026, 2), LOG_SEAT);
        }
        assert_eq!(write(live, 1, 1, 1026, 2), LOG_SEAT | CHECK_OEM | PAIR | 6);
        assert_eq!(write(live & !4, 1, 1, 1026, 2), LOG_SEAT | 6);
        assert_eq!(write(live, 1, 1, 1026 + (1i64 << 32), 2), 0);
        assert_eq!(write(live | 3, 2, 1, 1026, 2), 0);
        assert_eq!(write(live | 3, 1, 1, VIEW, 1), NOTE_VIEW | 1);
        assert_eq!(write(live & !16, 1, 1, 2306, 2), 5);
        assert_eq!(write(live, 1, 1, 2311, 2), 7);
        assert_eq!(write(live, 1, 1, (1i64 << 32) | 2311, 2), 0);
        let mut rows = [0; 140];
        assert_eq!(history(&mut rows[..139]), None);
        assert_eq!(history(&mut rows), Some(10));
        assert_eq!(
            &rows[..14],
            &[3586, 0, 3587, 0, 3588, 1, 3589, 0, 3590, 1, 3591, 2, 3592, 2]
        );
        assert_eq!(&rows[138..], &[3664, 2]);
    }

    #[test]
    fn register_never_aliases_or_discloses_a_hidden_iid() {
        let mut v = [0; 21];
        v[6..].copy_from_slice(&[1026, 0, 1, 1030, 1, 1, 1027, 0, 3, 1286, 0, 0, 3586, 0, 1]);
        assert_eq!(registration(true, 5, &mut v), Some(0));
        assert_eq!(&v[..6], &[5, 0, 0, 2, 1, 3]);
        assert_eq!([v[8], v[11], v[14], v[17], v[20]], [13, 5, 2, 6, 5]);
        assert_eq!(registration(true, 6, &mut v), None);
    }
    #[test]
    fn hints_cannot_initiate_a_view_or_a_write() {
        assert_eq!(route(7, 2, VIEW), 0);
        assert_eq!(route(7, 2, 515), 0);
        assert_eq!(route(7, 1, VIEW), 1);
        assert_eq!(route(4, 1, 2306), 5);
        assert_eq!(route(0, 1, 2306), 6);
        assert_eq!(diagnostics(64 << 8, 8), 6 << 8 | 72);
        for bits in 0..15 {
            assert_eq!(accept_view(bits, 5000, 0), 0);
        }
        assert_eq!(accept_view(15, 4999, 0), 1);
        assert_eq!(accept_view(15, 5000, 0), 2);
    }
}
