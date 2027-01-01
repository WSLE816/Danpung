// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay media slider. The Android worker reads the stock manager and
//! performs one operation at a time. Each write needs its own permission.
//! State belongs to one drag and is never retained across sessions.
const OK: i32 = 0;
const GONE: i32 = 1;
const LATE: i32 = 2;
const BUSY: i32 = 3;
const MUTED: i32 = 4;
const QUIET: i32 = 5;
const UNREADABLE: i32 = 6;
const IGNORED: i32 = 7;
const UNKNOWN_RANGE: i32 = 9;
const READ: i32 = 100;
const SET: i32 = 101;
const UNMUTE: i32 = 102;
const REPLACED: i32 = 103;
use super::HOLD;
const CONFIRMED: i64 = 200;

// Drag flags. A mute pressed during the drag vetoes it to the end.
const START_MUTED: i32 = 1;
const LIFTED: i32 = 2;
const SILENCED: i32 = 4;

// Facts from a fresh stock observation.
const MUTED_NOW: i32 = 1;
const AV_OFF: i32 = 2;
const REAR: i32 = 4;
const SAME_STREAM: i32 = 8;
const SAME_RANGE: i32 = 16;
const ACTIVE: i32 = 32;
const NEWER: i32 = 64;

// Only 40% of the two verified stock ranges may be controlled.
fn cap(steps: i32) -> i32 {
    match steps {
        45 => 18,
        75 => 30,
        _ => 0,
    }
}

fn step(percent: i32, limit: i32) -> Option<i32> {
    if !(0..=100).contains(&percent) || !matches!(limit, 18 | 30) {
        return None;
    }
    Some(percent.wrapping_mul(limit).wrapping_add(50) / 100)
}

pub(super) fn percent(level: i32, steps: i32, finger: i32) -> Option<i32> {
    if level < 0 || steps <= 0 {
        return None;
    }
    let limit = cap(steps);
    if limit > 0 && level > 0 && step(finger, limit) == Some(level) {
        return Some(finger);
    }
    // Unregistered devices can still report their actual unscaled level.
    unscaled(level, if limit != 0 { limit } else { steps })
}

pub(super) fn unscaled(level: i32, top: i32) -> Option<i32> {
    if level < 0 || top <= 0 {
        return None;
    }
    // Keep the KitKat DSO free of ARM EHABI 64-bit division helpers.
    let scaled = (level.min(top) as u32).checked_mul(100)?;
    Some(
        scaled
            .checked_add(top as u32 / 2)?
            .checked_div(top as u32)? as i32,
    )
}

fn allowed_stream(kind: i32, flags: i32) -> bool {
    matches!(kind, 21 | 22) || matches!(kind, 51..=53 | 60) && flags & AV_OFF == 0
}

fn same(level: i32, minimum: i32, steps: i32, percent: i32) -> bool {
    let limit = cap(steps);
    step(percent, limit).is_some_and(|goal| {
        (0..=limit).contains(&minimum)
            && (0..=steps).contains(&level)
            && (level == minimum.max(goal) || (percent == 100 && level >= limit))
    })
}

// The caller supplies the sampled maximum, minimum, level, stream type,
// drag flags and the pending goal. Only this module writes the latter two.
fn action(
    op: i32,
    value: i32,
    flags: i32,
    gate: i32,
    state: &mut [i32; 6],
    age: i64,
    since: i64,
) -> Option<i32> {
    let [steps, minimum, level, kind, mut drag, goal] = *state;
    if !matches!(op, 24..=27) || drag & !7 != 0 {
        return None;
    }
    if op == 27 {
        if level < 0 {
            return Some(UNREADABLE);
        }
        if level != goal {
            return Some(IGNORED);
        }
        return Some(if goal > 0 && drag == START_MUTED {
            UNMUTE
        } else {
            OK
        });
    }
    if op == 26 && flags & ACTIVE == 0 {
        return Some(GONE);
    }
    if !(0..HOLD).contains(&age) {
        return Some(LATE);
    }
    if op == 24 {
        return Some(
            if (0..CONFIRMED).contains(&since) && same(level, minimum, steps, value) {
                OK
            } else {
                READ
            },
        );
    }
    if level < 0 || steps <= 0 {
        return Some(UNREADABLE);
    }
    let limit = cap(steps);
    if limit == 0 || !(0..=limit).contains(&minimum) || level > steps {
        return Some(UNKNOWN_RANGE);
    }
    if !allowed_stream(kind, flags) {
        return Some(BUSY);
    }
    if flags & MUTED_NOW == 0 {
        drag &= !START_MUTED;
    } else if drag & START_MUTED == 0 || drag & LIFTED != 0 {
        drag |= SILENCED;
    }
    state[4] = drag;
    if drag & SILENCED != 0 {
        return Some(MUTED);
    }
    if op == 25 {
        state[5] = minimum.max(step(value, limit)?);
        return Some(if same(level, minimum, steps, value) {
            OK
        } else {
            SET
        });
    }
    // Recheck both the screen and the audio owner after the intervening
    // service calls. Permission for setVolume never implies permission to unmute.
    if flags & SAME_RANGE == 0 || !(minimum..=limit).contains(&goal) {
        return Some(UNKNOWN_RANGE);
    }
    if flags & SAME_STREAM == 0 {
        return Some(BUSY);
    }
    if flags & REAR != 0 {
        return Some(QUIET);
    }
    if gate != 0 {
        return (10..=99).contains(&gate).then_some(gate);
    }
    // A later drag sample may arrive during any blocking stock read.
    // Neither increasing the level nor restoring sound belongs to us then.
    // Do not consume the mute transition of the pending sample.
    if flags & NEWER != 0 {
        return Some(REPLACED);
    }
    match value {
        SET => Some(SET),
        UNMUTE if level == goal && goal > 0 && drag == START_MUTED => {
            state[4] |= LIFTED;
            Some(UNMUTE)
        }
        UNMUTE => Some(OK),
        _ => None,
    }
}

pub(super) fn item(id: i64) -> i32 {
    match id {
        2306 | 2317 => 1,
        2309 | 2311 | 2314 | 2321 => 2,
        _ => 0,
    }
}

// A firmware-wide music Parcel contract, independent of the active
// vehicle selector. The two registered Korean generations permit two SKUs.
fn supported(row: &[i32]) -> Option<i32> {
    let mut text = [0u8; 91];
    let out = text.get_mut(..row.len())?;
    for (dst, ch) in out.iter_mut().zip(row) {
        *dst = u8::try_from(*ch).ok()?;
    }
    let name = out.iter().position(|&b| b == b'.')?;
    let (product, suffix) = out.split_at_checked(name)?;
    let ok = !product.is_empty()
        && product
            .iter()
            .all(|b| b.is_ascii_uppercase() || b.is_ascii_digit() || matches!(b, b'_' | b'-'))
        && matches!(
            suffix,
            b".KOR.0000.V039.001.260902"
                | b".KOR.S5W_M.V039.001.260902"
                | b".KOR.0000.V040.001.261103"
                | b".KOR.S5W_M.V040.001.261103"
        );
    Some(i32::from(ok))
}

// A popup may swallow a foreground event. Bound subsequent checks to
// seven and start a new sequence on each real event or clock rollback.
fn retry(behind: i32, row: &mut [i32], now: i64) -> Option<i32> {
    let [event, count, lo, hi] = row else {
        return None;
    };
    let start = (i64::from(*hi) << 32) | i64::from(*lo as u32);
    if *event != 0 || behind != 1 || now < start {
        *event = 0;
        *count = 0;
        *lo = now as i32;
        *hi = (now >> 32) as i32;
    } else if (0..7).contains(count) && now.saturating_sub(start) >= 200i64 << *count {
        *count = count.wrapping_add(1);
        return Some(1);
    }
    Some(0)
}

// Per-worker state only. A disabled overlay can still own a mark left by the
// previous process. Restoring it takes precedence over a new hide request.
const RELEASE: i32 = 1;
const INSPECT: i32 = 2;
const SHOW: i32 = 3;
const WAIT: i32 = 4;
const HIDE: i32 = 5;
const ROLLBACK: i32 = 6;
const ATTEMPTS: i32 = 3;
const FAILED: i32 = 4;

// Results 0..4 match the Port receipt. Higher values request one Android
// operation. Both directions refresh the entire OEM parameter after touching
// the ownership marker. Never replay the earlier volume or knob snapshot.
fn popup(stage: i32, hide: i32, result: i32) -> Option<i32> {
    const IDLE: i32 = 0;
    const HIDDEN: i32 = 1;
    const RESTORED: i32 = 2;
    const EXISTING: i32 = 3;
    const INITIAL: i32 = 5;
    const OWNER: i32 = 6;
    const READY: i32 = 7;
    const CONFIRM: i32 = 8;
    const CLAIM: i32 = 9;
    const FRESH: i32 = 10;
    const WRITE: i32 = 11;
    const CLEAR: i32 = 12;
    const CANCEL: i32 = 13;
    const FOREIGN: i32 = 14;
    if !matches!(hide, 0 | 1) || !(0..=7).contains(&result) {
        return None;
    }
    Some(match (stage, hide, result) {
        (0, 0, 0) => IDLE,
        (0, _, 0 | 1) => INITIAL,
        (INITIAL, 0, 0) => CLEAR,
        (INITIAL, 1, 1) => EXISTING,
        (INITIAL, _, 0 | 1) => OWNER,
        (OWNER, 0, 0) => IDLE,
        (OWNER, 0, 1) => FRESH,
        (OWNER, 1, 0) => READY,
        (READY, 1, 1) => CONFIRM,
        (CONFIRM, 1, 0) => IDLE,
        (CONFIRM, 1, 1 | 3) => EXISTING,
        (CONFIRM, 1, 2) => CLAIM,
        (CLAIM, 1, 1) => FRESH,
        // Bit 0: current visibility flag. Bit 1: live request. Bit 2: our marker.
        (FRESH, 0, 5) | (FRESH, 1, 6) => WRITE,
        (FRESH, 0, 4) => CLEAR,
        (FRESH, 1, 4) => CANCEL,
        (FRESH, 1, 5 | 7) => FOREIGN,
        (FRESH, _, 0..=3) => IDLE,
        (WRITE, 1, 1) => HIDDEN,
        (WRITE, 0, 0) => CLEAR,
        (CLEAR, _, 1) => RESTORED,
        (CANCEL, 1, 1) => IDLE,
        (FOREIGN, 1, 1) => EXISTING,
        (0..=FOREIGN, _, _) => FAILED,
        _ => return None,
    })
}

fn panel(event: i32, value: i32, hide: i32, state: &mut [i32], next: i64, media: i64) -> Option<i32> {
    let [ticket, generation, showing, count] = state else { return None };
    let ticket_in = i32::try_from(next).ok()?;
    let media_in = i32::try_from(media).ok()?;
    if !matches!(hide, 0 | 1) {
        return None;
    }
    Some(match event {
        0 if *ticket != ticket_in || *generation != media_in => RELEASE,
        0 => INSPECT,
        1 if value == 1 || hide == 0 => {
            *ticket = ticket_in;
            *generation = media_in;
            *showing = 0;
            INSPECT
        }
        1 => 0,
        2 if value == 0 || hide == 0 => {
            *showing = 0;
            if value == 0 { WAIT } else { SHOW }
        }
        2 if value == 1 && *showing == 0 => {
            *count = 0;
            HIDE
        }
        2 => 0,
        3 if hide == 1 => {
            *showing = i32::from(matches!(value, 1 | 3));
            *count = count.saturating_add(1);
            if value == FAILED { ROLLBACK } else { 0 }
        }
        4 => if value == 1 && hide == 1 && (1..ATTEMPTS).contains(count) { HIDE } else { 0 },
        5 => i32::from((0..ATTEMPTS).contains(&value)),
        _ => return None,
    })
}

// One drag has a single worker. Observation flags and an older refusal
// outlive an individual write, even when a newer value replaces that write.
fn receipt(event: i32, why: i32, stream: i32, row: &mut [i32], now: i64, since: i64) -> Option<i32> {
    let [_, _, _, kind, _, _, unread, writes, longest, pass, failure] = row else { return None };
    let elapsed = now.saturating_sub(since).clamp(0, 99_999) as i32;
    match event {
        0 => {
            *writes = writes.saturating_add(1);
            *longest = elapsed.max(*longest);
            Some(1)
        }
        1 => {
            *pass = elapsed.max(*pass);
            if why == REPLACED { return Some(0); }
            if why != OK { *failure = why; }
            Some(1 | (i32::from(why == GONE) << 1) | (i32::from(why >= BUSY) << 2))
        }
        2 => {
            let shared = *writes > 0 && stream != 14 && matches!(*kind, 21 | 22);
            Some(i32::from(*failure != OK || *unread != 0)
                | (i32::from(*failure != OK) << 1) | (i32::from(shared) << 2))
        }
        _ => None,
    }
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
    match op {
        20 => Some(cap(a)),
        21 => step(a, b),
        22 => percent(a, b, c),
        23 => Some(item(x)),
        24..=27 => {
            let (state, rest) = data.split_first_chunk_mut::<6>()?;
            if !matches!(rest.len(), 0 | 5) { return None; }
            let plan = action(op, a, b, c, state, x, y)?;
            if let Some(unread) = rest.first_mut() {
                if op == 24 && plan == OK { *unread = 1; }
                if op == 25 { *unread = 0; }
            }
            Some(plan)
        }
        143 => panel(a, b, c, data, x, y),
        149 if data.is_empty() && x==0 && y==0 => popup(a,b,c),
        122 => supported(data),
        123 => Some(i32::from(matches!(data, [1, 21, 20, 1, 4]))),
        124 => receipt(a, b, c, data, x, y),
        114 => retry(a, data, x),
        // 5=Java session/subscription gone, 6=no live device, 7=ask owner.
        115 => Some(if a == 0 || a != b || a != c || x == 0 || x != y {
            5
        } else {
            7
        }),
        116 => Some(match a {
            0 => 0,
            1..=9 => a.wrapping_add(10),
            _ => 10,
        }),
        117 => Some(if a == 0 || a != b || a != c {
            0
        } else {
            match x {
                0 => 1,
                12 => 2,
                _ => 0,
            }
        }),
        // A reversed clock must also close the previous drag.
        113 => Some(match x.saturating_sub(y) {
            ms @ 0..=499 => 500i32.wrapping_sub(ms as i32),
            _ => 0,
        }),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drag_keeps_older_refusals_but_not_superseded_writes() {
        let mut row = [0; 11];
        row[3] = 21;
        assert_eq!(receipt(1, REPLACED, 0, &mut row, 1, 2), Some(0));
        assert_eq!(receipt(2, 0, 14, &mut row, 0, 0), Some(0));
        assert_eq!(receipt(0, 0, 0, &mut row, 300, 200), Some(1));
        assert_eq!(receipt(1, GONE, 0, &mut row, 400, 100), Some(3));
        assert_eq!(receipt(1, BUSY, 0, &mut row, 500, 0), Some(5));
        assert_eq!(receipt(1, OK, 0, &mut row, 5, 2), Some(1));
        assert_eq!(receipt(2, 0, 14, &mut row, 0, 0), Some(3));
        assert_eq!(receipt(2, 0, 17, &mut row, 0, 0), Some(7));
        assert_eq!(row[7..], [1,100,500,BUSY]);
    }

    #[test]
    fn popup_write_requires_a_fresh_owned_parameter() {
        for stage in -1..=15 {
            for hide in -1..=2 {
                for value in -1..=8 {
                    let write = popup(stage,hide,value)==Some(11);
                    assert_eq!(write, stage==10 && matches!((hide,value),(0,5)|(1,6)));
                }
            }
        }
        assert_eq!(popup(0,0,0),Some(0));
        assert_eq!(popup(8,1,0),Some(0));
        assert_eq!(popup(9,1,0),Some(FAILED));
        assert_eq!(popup(10,1,4),Some(13));
        assert_eq!(popup(10,1,7),Some(14));
        assert_eq!(popup(11,0,1),Some(FAILED));
        assert_eq!(popup(12,0,1),Some(2));
    }

    #[test]
    fn panel_cleanup_is_independent_of_hiding_and_has_a_hard_limit() {
        for hide in 0..=1 {
            let mut state = [1, 4, 1, 0];
            let mut step = |event, value| dispatch(143, event, value, hide, &mut state, 2, 3);
            assert_eq!(step(0, 0), Some(RELEASE));
            assert_eq!(step(1, 0), Some(if hide == 1 { 0 } else { INSPECT }));
            assert_eq!(step(1, 1), Some(INSPECT));
            assert_eq!(step(0, 0), Some(INSPECT));
            assert_eq!(step(2, 0), Some(WAIT));
            assert_eq!(step(2, 1), Some(if hide == 1 { HIDE } else { SHOW }));
            if hide == 1 {
                for n in 1..=3 {
                    assert_eq!(step(3, FAILED), Some(ROLLBACK));
                    assert_eq!(step(4, 1), Some(if n < 3 { HIDE } else { 0 }));
                }
                assert_eq!(step(2, 1), Some(HIDE));
                assert_eq!(step(3, 3), Some(0));
                assert_eq!(step(2, 1), Some(0));
            } else {
                assert_eq!(step(3, FAILED), None);
            }
            assert_eq!(step(5, 2), Some(1));
            assert_eq!(step(5, 3), Some(0));
        }
    }

    #[test]
    fn exact_music_build_not_an_embedded_market_or_suffix() {
        let accepts = |s: &str| {
            let mut buf = [0; 91];
            for (v, b) in buf.iter_mut().zip(s.bytes()) {
                *v = i32::from(b);
            }
            supported(&buf[..s.len()]) == Some(1)
        };
        assert!(accepts("NEEV.KOR.0000.V040.001.261103"));
        assert!(accepts("ECOHMCSE.KOR.S5W_M.V039.001.260902"));
        assert!(accepts("QX23.KOR.S5W_M.V039.001.260902"));
        for bad in [
            "ABC.KOR.ABCD.V040.001.261103",
            ".KOR.0000.V040.001.261103",
            "KOR.USA.0000.V040.001.261103",
            "AX1.KOR.0000.V039.001.261103",
            "AX1.KOR.0000.KOR.0000.V039.001.260902",
            "NEEV.KOR.0000.V040.001.261103\n",
        ] {
            assert!(!accepts(bad));
        }
        assert_eq!(supported(&[0; 92]), None);
    }

    #[test]
    fn popup_sequence_needs_a_live_ticket_and_is_bounded() {
        let mut state = [1, 0, 0, 0];
        let at = i64::from(u32::MAX) - 50;
        assert_eq!(retry(1, &mut state, at), Some(0));
        for i in 0..7 {
            let end = at + (200 << i);
            assert_eq!(retry(1, &mut state, end - 1), Some(0));
            assert_eq!(retry(1, &mut state, end), Some(1));
            assert_eq!(retry(1, &mut state, end), Some(0));
        }
        assert_eq!(retry(1, &mut state, at + 50000), Some(0));
        assert_eq!(retry(1, &mut state, at - 1), Some(0));
        assert_eq!(retry(1, &mut state, at + 199), Some(1));
        for (requested, healthy, delivery, reason) in
            [(1, 1, 6, 7), (1, 2, 6, 5), (2, 1, 6, 5), (1, 1, 7, 5)]
        {
            assert_eq!(
                dispatch(115, 1, requested, healthy, &mut [], delivery, 6),
                Some(reason)
            );
        }
        assert_eq!(dispatch(117, 1, 1, 1, &mut [], 12, 0), Some(2));
        assert_eq!(dispatch(117, 1, 1, 2, &mut [], 0, 0), Some(0));
        assert_eq!(dispatch(116, i32::MIN, 0, 0, &mut [], 0, 0), Some(10));
    }

    #[test]
    fn drag_ends_on_rollback_or_after_half_a_second() {
        let at = i64::from(u32::MAX) - 50;
        for (delta, left) in [(-1, 0), (0, 500), (499, 1), (500, 0), (501, 0)] {
            assert_eq!(dispatch(113, 0, 0, 0, &mut [], at + delta, at), Some(left));
        }
    }

    #[test]
    fn every_step_and_the_physical_upper_limit() {
        for steps in [45, 75] {
            let limit = cap(steps);
            for finger in 0..=100 {
                let level = step(finger, limit).unwrap_or(-1);
                assert!((0..=limit).contains(&level));
                assert_eq!(
                    percent(level, steps, finger),
                    Some(if level == 0 { 0 } else { finger })
                );
            }
            for level in 0..=steps {
                assert_eq!(
                    step(percent(level, steps, -1).unwrap_or(-1), limit),
                    Some(level.min(limit))
                );
            }
        }
        assert_eq!(step(101, 30), None);
        assert_eq!(percent(1, 0, -1), None);
    }

    #[test]
    fn both_writes_require_an_active_owner_and_a_stable_range() {
        let ready = ACTIVE | SAME_STREAM | SAME_RANGE | MUTED_NOW;
        let mut s = [45, 0, 10, 22, START_MUTED, -1];
        assert_eq!(action(25, 80, MUTED_NOW, 0, &mut s, 0, 0), Some(SET));
        assert_eq!(s[5], 14);
        for request in [SET, UNMUTE] {
            for (missing, why) in [
                (ACTIVE, GONE),
                (SAME_STREAM, BUSY),
                (SAME_RANGE, UNKNOWN_RANGE),
            ] {
                assert_eq!(
                    action(26, request, ready & !missing, 0, &mut s, 10, 0),
                    Some(why)
                );
            }
            let prior = s;
            assert_eq!(
                action(26, request, ready | NEWER, 0, &mut s, 10, 0),
                Some(REPLACED)
            );
            assert_eq!(prior, s);
            assert_eq!(action(26, request, ready, 15, &mut s, 10, 0), Some(15));
            assert_eq!(action(26, request, ready, 0, &mut s, 2500, 0), Some(LATE));
            assert_eq!(
                action(26, request, ready | REAR, 0, &mut s, 20, 0),
                Some(QUIET)
            );
            assert_eq!(
                action(26, request, ready, 0, &mut s, 2499, 0),
                Some(request)
            );
            s[2] = 14;
        }
        assert_eq!(action(25, 90, MUTED_NOW, 0, &mut s, 1, 0), Some(MUTED));
    }
}
