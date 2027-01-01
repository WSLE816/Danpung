// SPDX-License-Identifier: GPL-3.0-or-later
//! The AutoProjection entry gate and the AA video worker consume exactly
//! the same seven OEM observations. A phone hint never supplies a flag.
pub const ACTIVE: i32 = 1;
pub const CONFIRMED: i32 = 64;

// Missing knowledge never proves activation, confirmation, silence, or
// absence of an inhibitor. Popup observations intentionally have only
// three inputs. Entry does not depend on audio-settings focus.
pub fn guards(kind: i32, row: &[i32]) -> Option<i64> {
    let [active, off, dark, rear, call, sos, confirmed, settings] = row else {
        return None;
    };
    let veto = |v: &i32| i64::from(*v != 0);
    let common = i64::from(*active == 1) | (veto(off) << 1) | (veto(call) << 4);
    let screen = common
        | (veto(dark) << 2)
        | (veto(rear) << 3)
        | (veto(sos) << 5)
        | (i64::from(*confirmed == 1) << 6);
    match kind {
        0 => Some(common),
        1 => Some(screen),
        2 => Some(screen | (veto(settings) << 7)),
        _ => None,
    }
}

// A platform getter can synchronously publish a new inhibitor. A positive
// flag (active/confirmed) must hold on both reads. Any veto takes precedence.
pub fn combine(first: i32, last: i32) -> i32 {
    if !(0..256).contains(&first) || !(0..256).contains(&last) {
        return -1;
    }
    let positive = ACTIVE | CONFIRMED;
    (first & last & positive) | ((first | last) & !positive)
}

/// A playout sample never requests the separate sound-settings query.
pub fn display_pair(pair: &[i32]) -> Option<i32> {
    let (before, after) = pair.split_first_chunk::<7>()?;
    let bits = |&[active, off, dark, rear, call, sos, confirmed]: &[i32; 7]| {
        guards(1, &[active, off, dark, rear, call, sos, confirmed, 0]).map(|value| value as i32)
    };
    Some(combine(bits(before)?, bits(after.try_into().ok()?)?))
}
