// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay junction geometry, independent of the current HUD picture or route.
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

#[cfg(test)]
mod tests {
    use super::*;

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
