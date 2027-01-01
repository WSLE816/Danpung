// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay Ultra-Lite 1.0.0 VehicleState rules, based on LIVI by Lasse Heitgres
//! (https://github.com/f-io/LIVI). Only for the unbound non-live preview.
//! An attached car publishes its own readings and never runs this planner.
use super::{
    AC, AUTO, DRIVER_TEMP, FAN, FAN_AUTO, FAN_ON, HEAT, INTAKE, LOWER, LOWER_AUTO, MAX_AC,
    PASS_TEMP, SYNC, UPPER, UPPER_AUTO, VENT,
};

const VOLUME: i32 = 2306;
const MUTE: i32 = 2309;
const IDS: [i32; 26] = [
    SYNC,
    DRIVER_TEMP,
    PASS_TEMP,
    AUTO,
    MAX_AC,
    VOLUME,
    MUTE,
    FAN,
    FAN_ON,
    FAN_AUTO,
    AC,
    INTAKE,
    UPPER,
    LOWER,
    1026,
    1027,
    1030,
    1031,
    1034,
    1035,
    1038,
    1039,
    1042,
    1043,
    1046,
    1047,
];
const BOOL: i32 = 1;
const NUMBER: i32 = 2;
const TEMPERATURE: i32 = 3;
const COPY: i32 = 4;
const HOLD: i32 = 5;
const RESUME: i32 = 6;
const BEGIN_MAX: i32 = 7;
const SAVE_MAX: i32 = 8;
const RESTORE_MAX: i32 = 9;
const CANCEL_MAX: i32 = 10;
const MAXIMUM: [(i32, i32, i32); 8] = [
    (TEMPERATURE, DRIVER_TEMP, 16),
    (TEMPERATURE, PASS_TEMP, 16),
    (BOOL, AC, 1),
    (BOOL, INTAKE, 1),
    (NUMBER, FAN, 7),
    (BOOL, FAN_ON, 1),
    (BOOL, FAN_AUTO, 0),
    (BOOL, AUTO, 0),
];

pub(super) fn keys(row: &mut [i32]) -> Option<i32> {
    row.get_mut(..IDS.len())?.copy_from_slice(&IDS);
    Some(IDS.len() as i32)
}

// A bridge slot is (Java type, high word, low word). Only VOLUME accepts
// the platform integer form. Unknown or null values cannot act as false.
fn classify(id:i32, cell:&[i32]) -> Option<i32> {
    let &[kind,hi,lo] = cell else { return None };
    let value = (i64::from(hi) << 32) | i64::from(lo as u32);
    Some(match kind {
        0 => 0, // absent
        super::BOOL if matches!(value, 0 | 1) => (value as i32).wrapping_add(1),
        super::NUM | 5 if kind == super::NUM || id == VOLUME => {
            if value == 0 { 3 } else if value > 0 { 4 } else { 5 }
        }
        _ => 6, // present null, wrong type or invalid representation
    })
}
pub(super) fn convert(data:&mut [i32], saved:bool) -> Option<i32> {
    let (tags, values) = data.split_at_mut_checked(IDS.len())?;
    for (i, (&id, slot)) in IDS.iter().zip(tags).enumerate() {
        if *slot != id {return None;}
        let at = i.checked_mul(6)?;
        let [w1,w2,w3,c1,c2,c3,..] = values.get(at..)? else {return None};
        *slot = classify(id, &[*w1,*w2,*w3])? | (classify(id, &[*c1,*c2,*c3])? << 4);
    }
    plan(data, saved)
}

// Two small type tags per IID. Native code can select an original JVM
// value by ID, but never needs an object reference or a rounded copy.
pub(super) fn plan(row: &mut [i32], saved: bool) -> Option<i32> {
    let keys = *row.first_chunk::<26>()?;
    let tag = |id: i32| {
        IDS.iter()
            .zip(keys)
            .find_map(|(&key, tag)| (key == id).then_some(tag))
            .unwrap_or(0)
    };
    let new = |id| tag(id) & 15;
    let now = |id| tag(id) >> 4;
    let mut dest = row.as_chunks_mut::<3>().0.iter_mut();
    let mut count = 0i32;
    let mut emit = |kind, key, value| {
        *dest.next()? = [kind, key, value];
        count = count.checked_add(1)?;
        Some(())
    };

    if now(SYNC) == 2 {
        if new(PASS_TEMP) != 0 && new(SYNC) == 0 {
            emit(BOOL, SYNC, 0)?;
        } else if now(DRIVER_TEMP) != 0 {
            emit(COPY, PASS_TEMP, DRIVER_TEMP)?;
        }
    }

    for level in HEAT.into_iter().chain(VENT).chain([FAN]) {
        let switch = if level == FAN {
            FAN_ON
        } else {
            level.wrapping_add(1)
        };
        if matches!(new(level), 3..=5) {
            emit(BOOL, switch, i32::from(new(level) == 4))?;
        } else if new(switch) == 1 && now(level) != 3 {
            if now(level) != 0 {
                emit(HOLD, level, 0)?;
            }
            emit(NUMBER, level, 0)?;
        } else if new(switch) == 2 && now(level) == 3 {
            emit(RESUME, level, 1)?;
        }
    }

    let auto = new(AUTO);
    let linked = matches!(auto, 1 | 2);
    let fan = new(FAN) != 0 || new(FAN_ON) != 0;
    let vents = new(UPPER) != 0 || new(LOWER) != 0;
    if linked || fan {
        emit(BOOL, FAN_AUTO, i32::from(auto == 2))?;
    }
    if linked || vents {
        for id in [UPPER_AUTO, LOWER_AUTO] {
            emit(BOOL, id, i32::from(auto == 2))?;
        }
    }
    if !linked && (fan || vents) {
        emit(BOOL, AUTO, 0)?;
    }

    // The snapshot is taken after zone/level/auto propagation. Replaying
    // the ordered operations on Android preserves the exact OPACK types.
    match new(MAX_AC) {
        2 if !saved => {
            emit(BEGIN_MAX, 0, 0)?;
            for (_, id, _) in MAXIMUM {
                emit(SAVE_MAX, id, 0)?;
            }
            for (kind, id, value) in MAXIMUM {
                emit(kind, id, value)?;
            }
        }
        1 => emit(RESTORE_MAX, 0, 0)?,
        _ if saved && MAXIMUM.iter().any(|&(_, id, _)| new(id) != 0) => {
            emit(CANCEL_MAX, 0, 0)?;
            emit(BOOL, MAX_AC, 0)?;
        }
        _ => {}
    }
    match new(MUTE) {
        2 if now(VOLUME) == 4 => {
            emit(HOLD, VOLUME, 0)?;
            emit(NUMBER, VOLUME, 0)?;
        }
        1 if !matches!(now(VOLUME), 4 | 5) => emit(RESUME, VOLUME, 50)?,
        0 if new(VOLUME) == 4 => emit(BOOL, MUTE, 0)?,
        _ => {}
    }
    Some(count)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vm_type_and_missing_are_distinct_in_preview() {
        for (tag, high, low, code) in [(0,0,0,0),(1,0,0,1),(1,0,1,2),(1,1,1,6),
            (2,0,0,3),(2,0,1,4),(2,-1,-1,5),(3,0,0,6),(4,0,1,6),(5,0,1,6),(6,0,0,6)] {
            assert_eq!(classify(FAN, &[tag,high,low]), Some(code));
        }
        assert_eq!(classify(VOLUME, &[5,0,1]), Some(4));
    }

    #[test]
    fn max_snapshots_before_overrides_and_manual_input_cancels() {
        let mut row = [0; 120];
        row[4] = 2; // MAX AC on
        assert_eq!(plan(&mut row, false), Some(17));
        assert_eq!(&row[..6], &[BEGIN_MAX, 0, 0, SAVE_MAX, DRIVER_TEMP, 0]);
        assert_eq!(&row[27..30], &[TEMPERATURE, DRIVER_TEMP, 16]);
        row.fill(0);
        row[1] = 6; // explicit driver temperature
        assert_eq!(plan(&mut row, true), Some(2));
        assert_eq!(&row[..6], &[CANCEL_MAX, 0, 0, BOOL, MAX_AC, 0]);
        row.fill(0);
        row[4] = 1;
        assert_eq!(plan(&mut row, true), Some(1));
        assert_eq!(row[0], RESTORE_MAX);
        assert_eq!(plan(&mut [0; 25], false), None);
    }

    #[test]
    fn manual_fan_precedes_auto_and_unmute_uses_saved_value() {
        let mut row = [0; 120];
        row[7] = 4; // manual positive fan level
        row[6] = 1; // mute off
        assert_eq!(plan(&mut row, false), Some(4));
        assert_eq!(
            &row[..12],
            &[BOOL, FAN_ON, 1, BOOL, FAN_AUTO, 0, BOOL, AUTO, 0, RESUME, VOLUME, 50]
        );
    }
}
