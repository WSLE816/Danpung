// SPDX-License-Identifier: GPL-3.0-or-later
//! Compute service discovery and the receiver's initial view from the same
//! DCC4 reply. Frozen presentation ranges never authorize a vehicle command.

use super::{
    catalog::{Layout, Limits, Pair::*, MAX_AC_SELECTED, MAX_AC_SESSION},
    state::{Sample, Words},
};
use d_climate_wire::dcc4::{self, temperature, word as w};

const FRONT: i32 = 3;
const ALL_SEATS: i32 = 15;
const DEFAULT_ENABLED: i32 = DriverTemp.mask()
    | Fan.mask()
    | Direction.mask()
    | Ac.mask()
    | Recirculation.mask()
    | FrontDefrost.mask();

fn seat_mode(layout: &Layout, words: &Words, caps: i32, threshold_c: i32) -> i32 {
    let cooling = caps & ALL_SEATS;
    if cooling == 0 {
        return 0;
    }
    let heating = (caps >> 8) & ALL_SEATS;
    let flags = words[w::OPERABLE];
    let mut selected = 0;
    for (seat, pair) in [DriverHeat, PassengerHeat, LeftRearHeat, RightRearHeat]
        .into_iter()
        .enumerate()
    {
        let bit = 1 << seat;
        let prefer_vent = if seat < 2 && flags >= 0 && flags & dcc4::SMART_VALID != 0 {
            flags & (dcc4::SMART_DRIVER_VENT << seat) != 0
        } else {
            dcc4::prefers_vent(words, seat, threshold_c)
        };
        if cooling & bit != 0 && layout.smart(pair) && (heating & bit == 0 || prefer_vent) {
            selected |= bit;
        }
    }
    // A fixed heat + vent pair shares one signed property. On cars with
    // ventilation only, never announce a positive heat range as a fallback.
    let combined = layout.combined & cooling;
    selected |= combined & !heating;
    selected | combined | (selected << 4)
}

fn step_mask(caps: i32, wheel: i32) -> i32 {
    // The four nibbles are vent present, vent 3, heat present, heat 3.
    // Unknown front axes reserve two steps. Subsequent live readings and
    // permissions still decide whether a button can be used.
    let vent = caps & ALL_SEATS;
    let heat = (caps >> 8) & ALL_SEATS;
    let vent_two = (vent & !(caps >> 4)) | (FRONT & !vent);
    let heat_known = heat | FRONT;
    let heat_two = (heat & !(caps >> 12)) | (FRONT & !heat);
    vent_two | (heat_known << 4) | (heat_two << 8) | (i32::from(wheel == 2) << 12)
}

/// Freeze the preference on this session's private layout only. A fixed
/// steering heater or a missing, refused or untagged seed cannot switch it.
pub(super) fn resolve_wheel(spec: &mut [i32], seed: Option<&Words>) -> Option<()> {
    let flags = spec.get_mut(3)?;
    if *flags & d_climate_wire::aa_layout::SMART_WHEEL != 0 {
        *flags &= !MAX_AC_SELECTED;
        let mask = dcc4::SMART_MAX_AC | dcc4::SMART_VALID;
        if seed.is_some_and(|words| {
            let bits = words[w::OPERABLE];
            words[w::STATUS] == 0 && bits >= 0 && bits & mask == mask
        }) {
            *flags |= MAX_AC_SELECTED;
        }
    }
    Some(())
}

pub(super) fn panel_range(words: &Words) -> i32 {
    let flags = words[w::OPERABLE];
    let tag = temperature::tag(flags);
    if flags < 0 || tag > temperature::PENDING || !(0..=2).contains(&words[w::STATUS]) {
        temperature::PENDING
    } else {
        tag
    }
}

/// [vent selection, frozen bounds, enabled at discovery, visible actuators].
pub(super) fn configure(
    layout: &Layout,
    seed: Option<&Words>,
    threshold_c: i32,
) -> Option<[i32; 4]> {
    let shown = layout
        .controls()?
        .iter()
        .fold(0, |bits, pair| bits | pair.mask());
    let max_ac = if layout.has(MaxAc) { MAX_AC_SESSION } else { 0 };
    let Some(words) = seed else {
        return Some([
            0,
            step_mask(0, 0) | (temperature::PENDING << 13) | max_ac,
            DEFAULT_ENABLED,
            shown,
        ]);
    };
    if !(0..=2).contains(&words[w::STATUS]) {
        return None;
    }
    let profile = panel_range(words);
    let caps = words[w::SEAT_CAPS].max(0);
    let vent = seat_mode(layout, words, caps, threshold_c);
    let steps = step_mask(caps, words[w::STEER_MAX]) | (profile << 13) | max_ac;
    // Keep this identical to the first live controlSnapshot. In particular,
    // a panel without temperature control must not set either temperature bit.
    let sample = Sample {
        words,
        limits: Limits { vent, steps },
    };
    Some([vent, steps, sample.allowed(words[w::CAN_WRITE]), shown])
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::control::catalog::ACTUATORS;

    #[test]
    fn all_equipment_masks_reserve_two_steps_only_where_needed() {
        for caps in 0..=0xffff {
            let mut expected = 0;
            for seat in 0..4 {
                let bit = 1 << seat;
                let vent = caps & bit != 0;
                let heat = caps & (bit << 8) != 0;
                if (vent && caps & (bit << 4) == 0) || (!vent && seat < 2) {
                    expected |= bit;
                }
                if heat || seat < 2 {
                    expected |= bit << 4;
                }
                if (heat && caps & (bit << 12) == 0) || (!heat && seat < 2) {
                    expected |= bit << 8;
                }
            }
            assert_eq!(step_mask(caps, 1), expected);
            assert_eq!(step_mask(caps, 2), expected | (1 << 12));
        }
    }

    #[test]
    fn cold_and_invalid_replies_are_different() -> Result<(), &'static str> {
        let layout = Layout::new(&[0, 0, 3, 0, 10, 11, 2, 0, 1]).ok_or("layout")?;
        let [vent, steps, enabled, shown] = configure(&layout, None, 18).ok_or("cold")?;
        assert_eq!((vent, steps, shown), (0, 0xa333, 0xc07));
        assert_eq!(enabled, 0x15d);
        let mut words = [0; dcc4::REPLY_WORDS];
        for status in [-1, 3, i32::MIN, i32::MAX] {
            words[w::STATUS] = status;
            assert_eq!(configure(&layout, Some(&words), 18), None);
        }
        assert_eq!(enabled >> ACTUATORS.len(), 0);
        Ok(())
    }

    #[test]
    fn physical_ventilation_and_heat_override_the_ambient_threshold() -> Result<(), &'static str> {
        let layout = Layout::new(&[0, 0, 3, 0, 10, 11, 2]).ok_or("layout")?;
        let mut words = [0; dcc4::REPLY_WORDS];
        words[w::SEAT_CAPS] = 0x3333;
        words[w::CAN_WRITE] = 1;
        for (ambient, heat, vent, mask) in [
            (-9999, 0, 0, 0),
            (-9999, 0, 2, 17),
            (35, 0, 0, 0),
            (36, 0, 0, 51),
            (38, 2, 0, 34),
            (i32::MIN, 0, 1, 17),
        ] {
            words[w::AMBIENT_HALF_C] = ambient;
            words[w::DRIVER_HEAT] = heat;
            words[w::DRIVER_VENT] = vent;
            let session = configure(&layout, Some(&words), 18).ok_or("mask")?;
            assert_eq!(session[0], mask);
        }
        assert!(!dcc4::prefers_vent(&words, usize::MAX, 0));
        Ok(())
    }

    #[test]
    fn compact_and_expanded_axes_have_distinct_control_masks() -> Result<(), &'static str> {
        let layout = Layout::new(&[0, 0, 0, 0, 15, 2, 10, 11, 16]).ok_or("layout")?;
        let mut words = [0; dcc4::REPLY_WORDS];
        words[w::SEAT_CAPS] = 0x0103;
        let [vent, _, enabled, shown] = configure(&layout, Some(&words), 18).ok_or("limits")?;
        assert_eq!((vent, enabled, shown), (0x23, 0, 0xc04));
        Ok(())
    }

    #[test]
    fn first_declaration_uses_the_same_limits_as_the_live_snapshot() -> Result<(), &'static str> {
        let layout = Layout::new(&[0, 0, 0, 0, 0, 1, 10, 15]).ok_or("layout")?;
        let mut words = [0; dcc4::REPLY_WORDS];
        words[w::SEAT_CAPS] = 0x0101;
        words[w::DRIVER_VENT] = 1;
        for flags in [-1, 0, 1, 2, 3, 4, 5, 6, 7] {
            for temp in 31..=65 {
                words[w::TEMP_HALF_C] = temp;
                words[w::PASSENGER_TEMP_HALF_C] = temp;
                words[w::OPERABLE] = flags << temperature::SHIFT;
                for mode in 0..=3 {
                    words[w::CAN_WRITE] = mode;
                    let [vent, steps, enabled, _] =
                        configure(&layout, Some(&words), 18).ok_or("temperature")?;
                    let live = Sample {
                        words: &words,
                        limits: Limits { vent, steps },
                    };
                    assert_eq!(enabled, live.allowed(mode));
                    if flags == temperature::NONE || !matches!(mode, 1 | 2) {
                        assert_eq!(enabled & 3, 0);
                    }
                }
            }
        }
        Ok(())
    }
}
