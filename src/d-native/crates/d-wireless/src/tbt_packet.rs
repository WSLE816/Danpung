// SPDX-License-Identifier: GPL-3.0-or-later
//! Stateless iAP2 packet scan. The caller holds only one word of state per
//! invocation. Ask for the correct OEM getter before reading a union member.
//! A lane notification never proves a living route subscription.
const ROUTE: i32 = 10;
const LANES: i32 = 11;
const DETAIL: i32 = 12;
const SKIP: i32 = 0;
const INTS: i32 = 1;
const TEXT: i32 = 2;
const LONGS: i32 = 3;
const FIRST: i32 = 4;
const MALFORMED: i32 = 5;

const ADDRESS: i64 = 1;
const MATCH: i64 = 2;
const UPDATE: i64 = 4;
const ACTIVE: i64 = 8;

fn integer(kind: i32) -> bool {
    matches!(kind, 0..=2 | 4..=6 | 8 | 9)
}

pub(super) fn valid_type(id: i32, kind: i32, mode: i32) -> bool {
    match (mode, id) {
        (1, 1) => matches!(kind, 1 | 5 | 8), // maneuver index
        (2, _) => integer(kind),
        (0 | 1, 0) => kind == 5,
        (0 | 1, 7 | 10) => matches!(kind, 2 | 6),
        (0 | 1, 13 | 14) => matches!(kind, 1 | 5),
        (0 | 1, 15 | 20) => kind == 9,
        (0 | 1, 1 | 2 | 9 | 12) => kind == 8,
        (0 | 1, _) => integer(kind),
        _ => false,
    }
}

pub(super) fn getter(op: i32, id: i32, kind: i32) -> i32 {
    match (op, id, kind) {
        (ROUTE | LANES, 0, 5) => INTS,
        (ROUTE, 1, 8) | (ROUTE, 13 | 14, 1 | 5) | (ROUTE, 15 | 20, 9) => INTS,
        (ROUTE, 7 | 10, 2 | 6) | (ROUTE, 2 | 9 | 12, 8) => FIRST,
        (ROUTE, 3 | 4 | 8 | 11 | 19, 10) => TEXT,
        (ROUTE, 5 | 6, 3 | 7) => LONGS,
        (ROUTE, 0 | 1 | 13 | 14, _) => -1,
        (ROUTE, _, _) => SKIP,
        (LANES, 16..=18, k) if integer(k) => INTS,
        (DETAIL, 2, 10) => TEXT,
        (DETAIL, 3, 8) => INTS,
        (DETAIL, 12, k) if integer(k) => INTS,
        (DETAIL, 2 | 3 | 12, _) => MALFORMED,
        (DETAIL, _, _) => SKIP,
        _ => -1,
    }
}

// Each detail slot has its own invalid state so a bad instruction cannot
// invalidate a good lane link (or revive a previous one). A duplicate, even
// when identical, poisons just that slot for the rest of this message.
const LINK: i64 = (1 << 17) - 1;
const TYPE: i64 = 511;
const TEXT_SLOT: i64 = 3;
fn slot(state: i64, shift: u32, mask: i64, value: i64) -> i64 {
    let stored = if (state >> shift) & mask == 0 {
        value
    } else {
        mask
    };
    state | (stored << shift)
}

fn detail(state: i64, id: i32, shape: i32, words: &[i32], count: i64) -> i64 {
    match id {
        2 => slot(
            state,
            26,
            TEXT_SLOT,
            if shape == TEXT && count == 1 {
                1
            } else {
                TEXT_SLOT
            },
        ),
        3 => slot(
            state,
            17,
            TYPE,
            match words {
                [value @ 0..=255] if shape == INTS => i64::from(*value).wrapping_add(1),
                _ => TYPE,
            },
        ),
        12 => slot(
            state,
            0,
            LINK,
            match words {
                [value @ 0..=65535] if shape == INTS => i64::from(*value).wrapping_add(1),
                _ => LINK,
            },
        ),
        _ => state,
    }
}

pub(super) fn step(
    op: i32,
    id: i32,
    kind: i32,
    component: i32,
    data: &[i32],
    state: i64,
    count: i64,
) -> i64 {
    if state < 0 || data.len() > 256 {
        return -1;
    }
    let shape = getter(op, id, kind);
    if shape < 0 {
        return -1;
    }
    if op == DETAIL {
        return detail(state, id, shape, data, count);
    }
    if shape == INTS && count != data.len() as i64 {
        return -1;
    }
    if id == 0 {
        if state & ADDRESS != 0 || data.is_empty() {
            return -1;
        }
        let mut result = state | ADDRESS;
        for (i, &target) in data.iter().enumerate() {
            if !(0..=65535).contains(&target) {
                return -1;
            }
            if op == LANES && data.iter().take(i).any(|&v| v == target) {
                return -1;
            }
            if component < 0 || target == component {
                result |= MATCH;
            } else if op == LANES {
                return -1;
            }
        }
        return result;
    }
    if op == LANES {
        // The getter accepted only 16, 17 or 18.
        let bit = 1i64 << ((id as u32).wrapping_sub(14) & 63);
        let maximum = if id == 18 { 1 } else { 65535 };
        if state & bit != 0 || !matches!(data, [v] if (0..=maximum).contains(v)) {
            return -1;
        }
        return state | bit;
    }
    if id == 1 {
        return match data {
            [v @ 0..=3] if state & ACTIVE == 0 => state | ACTIVE | (i64::from(*v) << 4),
            _ => -1,
        };
    }
    let update = match shape {
        INTS => {
            let maximum = if kind == 9 { 1 } else { 65535 };
            if data.iter().any(|&v| !(0..=maximum).contains(&v)) {
                return -1;
            }
            !data.is_empty()
        }
        FIRST => {
            let maximum = if matches!(id, 7 | 10) {
                99_999_999
            } else {
                255
            };
            data.first().is_some_and(|v| (0..=maximum).contains(v))
        }
        TEXT => count > 0,
        LONGS if (0..=256).contains(&count) => count > 0,
        LONGS => return -1,
        _ => false,
    };
    if update {
        state | UPDATE
    } else {
        state
    }
}

pub(super) fn finish(op: i32, unaddressed: i32, state: i64) -> i64 {
    if state < 0 {
        return -1;
    }
    if op == DETAIL {
        let link = state & LINK;
        let kind = (state >> 17) & TYPE;
        let present = (state >> 26) & TEXT_SLOT == 1 && (1..=256).contains(&kind);
        return (if link <= 65536 { link } else { 0 }) | (if present { kind << 17 } else { 0 });
    }
    if state & MATCH == 0 && (state & ADDRESS != 0 || unaddressed != 1) {
        return -1;
    }
    match op {
        LANES => i64::from(state & 28 != 0),
        ROUTE if state & ACTIVE != 0 => {
            if state & 48 == 0 {
                0
            } else {
                2
            }
        }
        ROUTE if state & UPDATE != 0 => 1,
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn independent_address_and_claims() {
        let address = step(ROUTE, 0, 5, 1, &[1, 2], 0, 2);
        let active = step(ROUTE, 1, 8, 1, &[1], address, 1);
        assert_eq!(finish(ROUTE, 0, active), 2);
        assert_eq!(step(ROUTE, 1, 8, 1, &[1], active, 1), -1);
        assert_eq!(step(LANES, 0, 5, 1, &[1, 2], 0, 2), -1);
        assert_eq!(step(LANES, 0, 5, -1, &[1, 1], 0, 2), -1);
        let lane = step(LANES, 18, 9, 1, &[1], 0, 1);
        assert_eq!(finish(LANES, 0, lane), -1);
        assert_eq!(finish(LANES, 1, lane), 1);
        assert_eq!(step(LANES, 18, 9, 1, &[0], lane, 1), -1);
        assert_eq!(step(ROUTE, 5, 3, 1, &[], 0, 257), -1);
        assert_eq!(step(ROUTE, 14, 1, 1, &[], 0, -1), -1);
        assert_eq!(finish(ROUTE, 1, step(ROUTE, 16, 8, 1, &[50], 0, 1)), -1);
    }

    #[test]
    fn duplicate_and_invalid_details_never_cross_authorize() {
        let t = step(DETAIL, 3, 8, 0, &[8], 0, 1);
        let s = step(DETAIL, 2, 10, 0, &[], t, 1);
        let all = step(DETAIL, 12, 8, 0, &[65535], s, 1);
        assert_eq!(finish(DETAIL, 0, all), (9 << 17) | 65536);
        assert_eq!(
            finish(DETAIL, 0, step(DETAIL, 12, 6, 0, &[65535], all, 1)),
            9 << 17
        );
        assert_eq!(
            finish(DETAIL, 0, step(DETAIL, 2, 10, 0, &[], all, 1)),
            65536
        );
        assert_eq!(finish(DETAIL, 0, step(DETAIL, 3, 5, 0, &[], all, 0)), 65536);
    }
}
