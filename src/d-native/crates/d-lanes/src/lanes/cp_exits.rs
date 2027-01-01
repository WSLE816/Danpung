// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay exit geometry and HUD picture selection for DiPO.
//! Each row is an iAP2 status plus three angle slots from DanpungCpLaneSet.

const MAX_LANES: usize = 8;
pub(crate) const MAX_WORDS: usize = 2 + MAX_LANES * 4;
const CP_INFO: i32 = 0x1_0000;
const CP_INVALID: i32 = 0x2_0000;
const HIGHLIGHT: i32 = 0x100;

// Signed bytes in the existing hudjv diagnostic vocabulary.
const SHAPE: i8 = -14;
const RECOMMENDATION: i8 = -15;

#[derive(Clone, Copy, Eq, PartialEq)]
enum Direction {
    Unknown,
    Straight,
    Left,
    Right,
}

fn classify([status, a, b, c]: [i32; 4]) -> Direction {
    use Direction::*;
    if status & (CP_INFO | CP_INVALID) != CP_INFO {
        return Unknown;
    }
    let mut direction = Unknown;
    for code in [a, b, c] {
        let next = match code & 255 {
            0 => continue,
            1 => Straight,
            2 | 3 => Right,
            7 | 8 => Left,
            _ => return Unknown,
        };
        if direction != Unknown && direction != next {
            return Unknown;
        }
        direction = next;
    }
    direction
}

fn recommended([status, a, b, c]: [i32; 4]) -> bool {
    status & CP_INFO != 0 && (status >> 8) & 255 == 3 && (a | b | c) & HIGHLIGHT != 0
}

#[derive(Clone, Copy)]
struct Lane {
    direction: Direction,
    recommended: bool,
}

/// Evaluate taking an exit and continuing past it together. If a recommendation
/// contradicts an earlier lane, a later bad shape must not change its reason.
fn edge(lanes: &[Lane], side: Direction) -> [u8; 2] {
    let right = side == Direction::Right;
    let count = if right {
        lanes
            .iter()
            .rev()
            .take_while(|l| l.direction == side)
            .count()
    } else {
        lanes.iter().take_while(|l| l.direction == side).count()
    };
    if !(1..=2).contains(&count) || count >= lanes.len() {
        return [SHAPE as u8; 2];
    }
    let mut take = count as i8;
    let mut pass = take;
    let mut any = false;
    for (i, lane) in lanes.iter().enumerate() {
        let on_edge = if right {
            i >= lanes.len().wrapping_sub(count)
        } else {
            i < count
        };
        if !on_edge && lane.direction != Direction::Straight {
            return [take.min(SHAPE) as u8, pass.min(SHAPE) as u8];
        }
        if lane.recommended {
            any = true;
            if on_edge {
                pass = RECOMMENDATION;
            } else {
                take = RECOMMENDATION;
            }
        }
    }
    if !any {
        return [RECOMMENDATION as u8; 2];
    }
    [take as u8, pass as u8]
}

/// Little-endian signed scores in order left exit, past left, right exit,
/// past right. Zero means there is no complete lane set.
pub(crate) fn scores(words: &[i32]) -> i32 {
    let &[count @ 1..=8, _, ref words @ ..] = words else {
        return 0;
    };
    let n = count as usize;
    let Some(rows) = words.as_chunks::<4>().0.get(..n) else {
        return 0;
    };
    let mut lanes = [Lane {
        direction: Direction::Unknown,
        recommended: false,
    }; MAX_LANES];
    let Some(active) = lanes.get_mut(..n) else {
        return 0;
    };
    for (lane, &row) in active.iter_mut().zip(rows) {
        lane.direction = classify(row);
        lane.recommended = recommended(row);
    }
    let [left, past_left] = edge(active, Direction::Left);
    let [right, past_right] = edge(active, Direction::Right);
    i32::from_le_bytes([left, past_left, right, past_right])
}

// See DanpungJunction. The VM retains object identity, the delivered
// picture and its lane snapshot. One call compares a private observation
// with that snapshot and decides the complete clear / keep / send plan.
pub(crate) const REQUEST: usize = 23;
const LEFT: i32 = 1;
const RIGHT: i32 = 2;
const EXIT: i32 = 1;
const PAST: i32 = 2;
const W_TYPE: i32 = 10;
const W_DISTANCE: i32 = 11;
const W_NOLANES: i32 = 12;
const W_LINK: i32 = 13;
const W_SHAPE: i32 = 14;
const W_TEMPLATE: i32 = 16;
const W_BOTH: i32 = 17;
const MIN_START_M: i32 = 30;

#[derive(Clone, Copy)]
struct Picture {
    a: i32,
    b: i32,
    side: i32,
    mode: i32,
    exits: i32,
    why: i32,
}

impl Picture {
    fn none(why: i32) -> Self {
        Self {
            a: -1,
            b: -1,
            side: 0,
            mode: 0,
            exits: 0,
            why,
        }
    }

    fn plan(self, next_right: bool, act: i32, clear: i32, log: i32) -> [i32; 10] {
        [
            self.a,
            self.b,
            self.side,
            self.mode,
            self.exits,
            self.why,
            i32::from(next_right),
            act,
            clear,
            log,
        ]
    }
}

fn attempt(n: i32, side: i32, mode: i32, score: u8, next_right: bool) -> Picture {
    let exits = i32::from(score as i8);
    let mut choice = Picture {
        side,
        mode,
        exits: exits.max(0),
        ..Picture::none(exits.wrapping_neg())
    };
    if exits <= 0 {
        return choice;
    }
    let pair = match (mode, side, exits, n) {
        (EXIT, RIGHT, 1, 2) => (10046, 10047),
        (EXIT, RIGHT, 1, _) if next_right => (10168, 10170),
        (EXIT, RIGHT, 1, _) => (10193, 10194),
        (EXIT, RIGHT, 2, 4..) => (10320, 10322),
        (EXIT, LEFT, 1, 3..) => (10016, 10018),
        (PAST, RIGHT, 1, 2) => (10046, 10048),
        (PAST, RIGHT, 1, _) => (10193, 10195),
        (PAST, RIGHT, 2, 4..) => (10320, 10323),
        (PAST, LEFT, 1, 2) => (10001, 10002),
        (PAST, LEFT, 1, _) => (10016, 10017),
        _ => {
            choice.why = W_TEMPLATE;
            return choice;
        }
    };
    choice.a = pair.0;
    choice.b = pair.1;
    choice.why = 0;
    choice
}

fn junction_type(kind: i32) -> bool {
    matches!(kind, 8 | 13 | 14 | 22 | 23 | 51 | 52 | 53)
}

fn select(kind: i32, sign: i32, next_right: bool, rows: &[i32]) -> Picture {
    if !junction_type(kind) {
        return Picture::none(W_TYPE);
    }
    if sign == 2 {
        return Picture::none(W_SHAPE);
    }
    let scores = scores(rows);
    if scores == 0 {
        return Picture::none(W_NOLANES);
    }
    let n = rows.first().copied().unwrap_or(0);
    let [left, past_left, right, past_right] = scores.to_le_bytes();
    let take_left = || attempt(n, LEFT, EXIT, left, next_right);
    let take_right = || attempt(n, RIGHT, EXIT, right, next_right);
    match kind {
        22 | 52 if sign == 1 => Picture::none(W_SHAPE),
        23 | 53 if sign == -1 => Picture::none(W_SHAPE),
        22 | 52 => take_left(),
        23 | 53 => take_right(),
        13 => {
            let primary = take_left();
            if primary.a >= 0 {
                primary
            } else {
                attempt(n, RIGHT, PAST, past_right, next_right)
            }
        }
        14 => {
            let primary = take_right();
            if primary.a >= 0 {
                primary
            } else {
                attempt(n, LEFT, PAST, past_left, next_right)
            }
        }
        _ if sign == 1 => take_right(),
        _ if sign == -1 => take_left(),
        _ => {
            let l = take_left();
            let r = take_right();
            if l.a >= 0 && r.a >= 0 {
                Picture {
                    mode: EXIT,
                    ..Picture::none(W_BOTH)
                }
            } else if r.why <= l.why {
                r
            } else {
                l
            }
        }
    }
}

pub(crate) fn junction(args: &[i32], set: Option<&[i32]>) -> Option<[i32; 10]> {
    let &[op, kind, angle, next, after, state, key, direction, junction, link, meters, window, shown, a, b, old_key, old_type, old_angle, old_dir, old_junction, old_link, old_right, same_set] =
        args
    else {
        return None;
    };
    let rows = set.unwrap_or_default();
    let right = (matches!(next, 23 | 53) && !matches!(after, -1 | 2)) || (next == 8 && after == 1);
    if op == 0 {
        return Some(select(kind, angle, right, rows).plan(right, 0, 0, 0));
    }
    if op != 1 {
        return None;
    }
    let wait = Picture::none(0).plan(right, 0, 0, 0);
    if state != 1 || key == 0 {
        let clear = if state != 1 { 2 } else { 7 };
        return Some(if shown == 0 {
            wait
        } else {
            Picture::none(0).plan(right, 3, clear, 0)
        });
    }
    // A closer-than-30m or unlinked follow-up must not displace a latched
    // exit while the current maneuver still has the same meaning.
    let near = meters < MIN_START_M;
    let changed = !near && rows.first().is_some_and(|&n| n > 0) && same_set == 0;
    let same = key == old_key
        && kind == old_type
        && angle == old_angle
        && direction == old_dir
        && junction == old_junction
        && link == old_link;
    if shown != 0 && (meters < 0 || same && !changed && (near || right == (old_right != 0)))
        || rows.first().is_some_and(|&n| n < 0)
    {
        return Some(wait);
    }
    let picture = if near || meters > window {
        Picture::none(W_DISTANCE)
    } else if link > 0 && rows.get(1) != Some(&link) {
        Picture::none(if set.is_none() { W_NOLANES } else { W_LINK })
    } else {
        select(kind, angle, right, rows)
    };
    if shown != 0 && picture.a == a && picture.b == b {
        return Some(picture.plan(right, 2, 0, 0));
    }
    if picture.a >= 0 {
        return Some(picture.plan(right, 1, if shown != 0 { 6 } else { 0 }, 0));
    }
    if shown != 0 {
        return Some(picture.plan(right, 3, 1, 0));
    }
    let quiet = picture.why == W_TYPE || picture.why == W_DISTANCE && !junction_type(kind);
    Some(picture.plan(right, 4, 0, if quiet { 0 } else { picture.why }))
}

// A preview (op 0) retains the original ten-word ABI. A live decision
// also carries the next latch, and the two values allowed in diagnostics.
// Latch bytes come from the exact same sample used to select the picture.
pub(crate) fn receipt(
    args: &[i32],
    set: Option<&[i32]>,
    [a, b, side, mode, exits, why, right, action, clear, log]: [i32; 10],
) -> Option<[i32; REQUEST]> {
    let &[1, kind, angle, _, _, _, key, direction, junction, link, ..] = args else {
        return None;
    };
    let rows = set.unwrap_or_default();
    let (lanes, index) = if log == W_DISTANCE {
        (0, -1)
    } else {
        (
            rows.first().copied().unwrap_or(0).clamp(0, MAX_LANES as i32),
            rows.get(1).copied().unwrap_or(-1),
        )
    };
    Some([
        a, b, side, mode, exits, why, right, action, clear, log, lanes, index, 0,
        a, b, key, kind, angle, direction, junction, link, right, 0,
    ])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn replacement_receipt_binds_the_same_turn_and_suppresses_unseen_lanes() {
        let lanes = [2, 5, CP_INFO, 1, 0, 0, CP_INFO | 0x300, 0x103, 0, 0];
        let mut request = [1, 23, 1, 8, 1, 1, 779, 1, 0, 5, 31, 300, 1,
            10016, 10018, 667, 22, -1, 1, 0, 2, 0, 0];
        let frame = |input: &[i32]| {
            let plan = junction(input, Some(&lanes)).unwrap();
            receipt(input, Some(&lanes), plan).unwrap()
        };
        let sent = frame(&request);
        assert_eq!(&sent[7..12], &[1, 6, 0, 2, 5]);
        assert_eq!(&sent[13..22], &[10046, 10047, 779, 23, 1, 1, 0, 5, 1]);
        request[12] = 0;
        request[10] = 29;
        assert_eq!(&frame(&request)[7..12], &[4, 0, W_DISTANCE, 0, -1]);
        assert!(receipt(&[], None, [0; 10]).is_none());
    }

    fn inspect(words: &[i32]) -> [i8; 4] {
        scores(words).to_le_bytes().map(|v| v as i8)
    }

    #[test]
    fn separates_recommendation_from_overall_direction_and_preserves_unknowns() {
        const REC: i32 = CP_INFO | 0x300;
        assert_eq!(
            inspect(&[2, 0, CP_INFO, 1, 0, 0, REC, 0x103, 0, 0]),
            [SHAPE, SHAPE, 1, RECOMMENDATION]
        );
        assert_eq!(
            inspect(&[2, 0, CP_INFO, 7, 0, 0, REC, 0x101, 0, 0]),
            [RECOMMENDATION, 1, SHAPE, SHAPE]
        );
        assert_eq!(
            inspect(&[3, 0, REC, 0x107, 8, 0, CP_INFO, 7, 0, 0, CP_INFO, 1, 0, 0]),
            [2, RECOMMENDATION, SHAPE, SHAPE]
        );
        for bad in [0, 4, 5, 6, 9, 255] {
            assert_eq!(
                inspect(&[2, 0, CP_INFO, 1, 0, 0, REC, bad | HIGHLIGHT, 0, 0]),
                [SHAPE; 4]
            );
        }
        assert_eq!(
            inspect(&[2, 0, CP_INFO, 1, 0, 0, REC, 0x103, 1, 0]),
            [SHAPE; 4]
        );
        assert_eq!(
            inspect(&[2, 0, CP_INFO, 1, 0, 0, REC | CP_INVALID, 0x103, 0, 0]),
            [SHAPE; 4]
        );
        assert_eq!(
            inspect(&[2, 0, CP_INFO, 1, 0, 0, REC, 3, 0, 0]),
            [SHAPE, SHAPE, RECOMMENDATION, RECOMMENDATION]
        );
    }

    #[test]
    fn rejects_incomplete_and_overflowing_counts() {
        for n in [-1, 0, 1, 2, 8, 9, i32::MAX] {
            assert_eq!(scores(&[n, 0, CP_INFO, 1, 0]), 0);
        }
        assert_eq!(scores(&[]), 0);
        assert_eq!(scores(&[9; MAX_WORDS + 4]), 0);
    }
}
