// SPDX-License-Identifier: GPL-3.0-or-later
//! sys.danpung.aaroute v3, field 6. One decimal digit keeps the KitKat
//! property within its original size. GPM and Navi load separate DSOs.
/// AA LaneDirection shape to the eight compass slots shared by the two encoders.
pub fn aa_arrow(shape: i32) -> u8 {
    match shape {
        1 => 1,
        2 => 8,
        3 => 2,
        4 => 7,
        5 => 3,
        6 => 6,
        7 => 4,
        8 | 9 => 5,
        _ => 0,
    }
}

pub const NONE: i32 = 0;
pub const STRAIGHT: i32 = 1;
pub const RIGHT: i32 = 2;
pub const LEFT: i32 = 3;
pub const U_TURN: i32 = 4;
pub const ARRIVAL: i32 = 5;
const KEEP_RIGHT: i32 = 6;
const KEEP_LEFT: i32 = 7;
const SHARP_RIGHT: i32 = 8;
const SHARP_LEFT: i32 = 9;

/// Confirmed event and side only. A roundabout exit angle, lane position
/// or the next distance arriving before its STATE is never a bearing.
pub fn encode(family: i32, event: i32, kind: i32) -> i32 {
    match (family, event, kind) {
        (NONE, 19, 39..=42) => ARRIVAL,
        (RIGHT, 3 | 7, _) => KEEP_RIGHT,
        (LEFT, 3 | 7, _) => KEEP_LEFT,
        (RIGHT, 5, 10) => SHARP_RIGHT,
        (LEFT, 5, 9) => SHARP_LEFT,
        _ => family,
    }
}

/// Orientation of the confirmed primary symbol, clockwise from straight.
/// An arrival has no turn direction. It can only prove a junction lies ahead.
pub fn decode(signal: i32) -> Option<(i32, i32)> {
    Some(match signal {
        NONE | ARRIVAL => (NONE, -1),
        STRAIGHT => (STRAIGHT, 0),
        RIGHT => (RIGHT, 90),
        LEFT => (LEFT, 270),
        U_TURN => (U_TURN, 180),
        KEEP_RIGHT => (RIGHT, 45),
        KEEP_LEFT => (LEFT, 315),
        SHARP_RIGHT => (RIGHT, 135),
        SHARP_LEFT => (LEFT, 225),
        _ => return None,
    })
}
