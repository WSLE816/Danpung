// SPDX-License-Identifier: GPL-3.0-or-later
//! 공조 요청 번호는 계약 스키마, 응답 인덱스와 사유는 AaClimateMap·DanpungAaClimateClient 기준.
pub use d_common::contract_generated::dcc4::{ops, MAGIC, OP_COUNT, REPLY_WORDS};
pub const MOVING_OPS: u64 = 0x1_ffff_fffe_u64;
pub const HVAC_KNOWN: i32 = 1 << 28;
pub const HVAC_ON: i32 = 1 << 29;
pub const AMBIENT_UNKNOWN: i32 = -9999;

/// One policy for AA discovery and DCore's smart-seat command selection.
/// An active physical setting takes priority over the ambient threshold.
pub fn prefers_vent(s: &[i32; REPLY_WORDS], seat: usize, threshold_c: i32) -> bool {
    if seat >= 4 || s[word::SEAT_CAPS] <= 0 || s[word::SEAT_CAPS] & (1 << seat) == 0 {
        return false;
    }
    let Some(&vent) = s.get(word::DRIVER_VENT.saturating_add(seat)) else { return false };
    let Some(&heat) = s.get(word::DRIVER_HEAT.saturating_add(seat)) else { return false };
    vent > 0
        || heat <= 0
            && s[word::AMBIENT_HALF_C] != AMBIENT_UNKNOWN
            && threshold_c.checked_mul(2).is_some_and(|v| s[word::AMBIENT_HALF_C] >= v)
}

/// Session presentation only. OPERABLE bits 23..26 are not operation permissions.
/// Bit 27 remains SET_VENT_MODE. Bits 20..22 hold the temperature profile.
pub const SMART_DRIVER_VENT: i32 = 1 << 23;
pub const SMART_PASSENGER_VENT: i32 = 1 << 24;
pub const SMART_MAX_AC: i32 = 1 << 25;
pub const SMART_VALID: i32 = 1 << 26;

/// DCore supplies the choice in the same snapshot as the controls. AA and CP
/// freeze it when advertising a session. Physical settings win over weather.
pub fn smart_flags(s: &[i32; REPLY_WORDS], threshold_c: i32) -> i32 {
    if s[word::STATUS] != ANSWERED || !(0..=35).contains(&threshold_c) {
        return 0;
    }
    let caps = s[word::SEAT_CAPS].max(0);
    let mut flags = SMART_VALID;
    for (seat, flag) in [SMART_DRIVER_VENT, SMART_PASSENGER_VENT].into_iter().enumerate() {
        let bit = 1 << seat;
        if caps & bit != 0 && (caps & (bit << 8) == 0 || prefers_vent(s, seat, threshold_c)) {
            flags |= flag;
        }
    }
    let warm = s[word::AMBIENT_HALF_C] != AMBIENT_UNKNOWN
        && threshold_c.checked_mul(2).is_some_and(|v| s[word::AMBIENT_HALF_C] >= v);
    if s[word::STEER_MAX] == 0 || (s[word::STEER_HEAT] <= 0 && warm) {
        flags |= SMART_MAX_AC;
    }
    flags
}

/// OPERABLE bits 20..22 used to be reserved. A zero tag is an older peer,
/// not a statement that a panel has the original temperature range.
pub mod temperature {
    pub const SHIFT: u32 = 20;
    pub const NEW: i32 = 1;
    pub const OLD: i32 = 2;
    pub const NONE: i32 = 3;
    pub const EXTENDED: i32 = 4;
    pub const PENDING: i32 = 5;

    pub const fn tag(operable: i32) -> i32 {
        (operable >> SHIFT) & 7
    }

    /// Half degrees Celsius. Ambiguous hardware gets only ordinary numeric
    /// setpoints shared by both mappings. No inferred LO or HI command.
    pub const fn bounds(profile: i32) -> (i32, i32) {
        match profile {
            NEW => (33, 55),
            OLD => (34, 64),
            _ => (34, 54),
        }
    }
}

pub mod word {
    pub const STATUS: usize = 0;
    pub const TEMP_HALF_C: usize = 1;
    /// STATUS가 3일 때 1번 워드는 실패 사유다.
    pub const WHY: usize = TEMP_HALF_C;
    pub const FAN: usize = 2;
    pub const DRIVER_HEAT: usize = 3;
    pub const PASSENGER_HEAT: usize = 4;
    pub const REAR_LEFT_HEAT: usize = 5;
    pub const REAR_RIGHT_HEAT: usize = 6;
    pub const CAN_WRITE: usize = 7;
    pub const PASSENGER_TEMP_HALF_C: usize = 8;
    pub const AC: usize = 9;
    pub const AUTO: usize = 10;
    pub const FRONT_DEFROST: usize = 11;
    pub const RECIRCULATION: usize = 12;
    pub const VENT_MODE: usize = 13;
    pub const SYNC: usize = 14;
    pub const DRIVER_ONLY: usize = 15;
    pub const REAR_DEFROST: usize = 16;
    pub const OPERABLE: usize = 17;
    pub const DRIVER_VENT: usize = 18;
    pub const PASSENGER_VENT: usize = 19;
    pub const REAR_LEFT_VENT: usize = 20;
    pub const REAR_RIGHT_VENT: usize = 21;
    pub const AMBIENT_HALF_C: usize = 22;
    pub const SEAT_CAPS: usize = 23;
    pub const STEER_HEAT: usize = 24;
    pub const STEER_MAX: usize = 25;
}

/// Source: DCore climate command mapping, based on LIVI (Lasse Heitgres).
/// Both ends of DCL1 must observe the same seat and the same state word.
pub fn seat_index(op: u8) -> Option<usize> {
    match op {
        ops::DRIVER_HEAT_NEXT..=ops::REAR_RIGHT_HEAT_NEXT => {
            Some(op.wrapping_sub(ops::DRIVER_HEAT_NEXT) as usize)
        }
        ops::SET_DRIVER_HEAT..=ops::SET_REAR_RIGHT_HEAT => {
            Some(op.wrapping_sub(ops::SET_DRIVER_HEAT) as usize)
        }
        ops::SET_DRIVER_VENT..=ops::SET_REAR_RIGHT_VENT => {
            Some(op.wrapping_sub(ops::SET_DRIVER_VENT) as usize)
        }
        _ => None,
    }
}
/// DCC4 state word affected by a request, before any OEM fan/seat adaptation.
pub fn command_field(op: u8) -> Option<usize> {
    use word as w;
    Some(match op {
        ops::TEMP_DOWN | ops::TEMP_UP | ops::SET_DRIVER_TEMP => w::TEMP_HALF_C,
        ops::PASS_TEMP_DOWN | ops::PASS_TEMP_UP | ops::SET_PASS_TEMP => w::PASSENGER_TEMP_HALF_C,
        ops::FAN_DOWN | ops::FAN_UP | ops::SET_FAN | ops::POWER_TOGGLE => w::FAN,
        ops::AC_TOGGLE => w::AC,
        ops::AUTO_TOGGLE => w::AUTO,
        ops::FRONT_DEFROST_TOGGLE => w::FRONT_DEFROST,
        ops::RECIRCULATION_TOGGLE => w::RECIRCULATION,
        ops::VENT_NEXT | ops::SET_VENT_MODE => w::VENT_MODE,
        ops::SYNC_TOGGLE => w::SYNC,
        ops::DRIVER_ONLY_TOGGLE => w::DRIVER_ONLY,
        ops::REAR_DEFROST_TOGGLE => w::REAR_DEFROST,
        ops::SET_STEER_HEAT => w::STEER_HEAT,
        _ => {
            return seat_index(op).map(|i| {
                if op >= ops::SET_DRIVER_VENT {
                    w::DRIVER_VENT.wrapping_add(i)
                } else {
                    w::DRIVER_HEAT.wrapping_add(i)
                }
            })
        }
    })
}

/// Client-visible result. A failure cannot be mistaken for an observation.
pub fn reply_status(words: &[i32]) -> i32 {
    match words {
        [0..=2, ..] if words.len() == REPLY_WORDS => ANSWERED,
        [3, why @ WHY_SETTING..=WHY_OTHER, ..] if words.len() == REPLY_WORDS => *why,
        _ => WHY_OTHER,
    }
}

pub const ANSWERED: i32 = 0;
pub const WHY_SETTING: i32 = 1;
pub const WHY_PEER: i32 = 2;
pub const WHY_REQUEST: i32 = 3;
pub const WHY_BUSY: i32 = 4;
pub const WHY_TIMEOUT: i32 = 5;
pub const WHY_SETTING_LATE: i32 = 6;
pub const WHY_FOREGROUND: i32 = 7;
pub const WHY_EXPIRED: i32 = 8;
pub const WHY_CAR: i32 = 9;
pub const WHY_CAR_THREW: i32 = 10;
pub const WHY_OTHER: i32 = 11;
