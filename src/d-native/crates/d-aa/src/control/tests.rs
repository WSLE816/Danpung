// SPDX-License-Identifier: GPL-3.0-or-later
use super::{
    catalog::{Layout, Limits, Pair::*, ACTUATORS},
    discovery::{self, Session},
    encode::Writer,
    request,
};

#[test]
fn endpoint_envelope_ends_at_the_declared_length() {
    for (prefix, size) in [(b"0a02080d".as_slice(), 8), (b"0a8001080d", 262), (b"0aacea01080d", 60_000)] {
        assert!(discovery::valid_header(prefix, size));
        assert!(!discovery::valid_header(prefix, size + 2));
        assert!(!discovery::valid_header(prefix, size - 2));
    }
    for invalid in ["0a", "0a80", "0a8000", "0a02080e", "0b02080d", "0a82808000080d"] {
        assert!(!discovery::valid_header(invalid.as_bytes(), invalid.len()));
    }
}

#[test]
#[allow(clippy::expect_used, clippy::indexing_slicing)]
fn layout_slots_and_combined_seats() {
    for (i, pair) in ACTUATORS.into_iter().enumerate() {
        assert_eq!(i as u8, pair as u8);
        for other in ACTUATORS {
            assert_eq!(
                pair.id() == other.id(),
                pair.group_mask() & other.mask() != 0
            );
        }
    }
    let spec = [0, (1 << 15) | (1 << 11), 0, 1, 15, 16, 2, 10, 11];
    let layout = Layout::new(&spec).expect("fixed seat spec");
    assert_eq!(
        layout.controls(),
        Some(&[DriverHeat, PassengerHeat, Fan][..])
    );
    // Keep the first rail even when a later heat entry is on the opposite side.
    assert!(layout.driver(DriverHeat) && !layout.driver(PassengerHeat));
    assert!(layout.has(Auto) && layout.has(Power));
    assert!(Layout::new(&[0, 0, 0, 0, 0, 0]).is_none());
    assert!(Layout::new(&[0, 0, 0, 0, 18]).is_none());
    assert!(Layout::new(&[0, 0, 0, 2, 0]).is_none());
}

// Decode the actual field on the wire. The editor side mask cannot tell us
// whether the encoder requested a fixed passenger rail or left it unaligned.
#[test]
#[allow(clippy::expect_used, clippy::indexing_slicing, clippy::unwrap_used)]
fn fixed_rails_are_not_balanced_by_the_phone() {
    let caps = Session {
        enabled: 0x3ffff,
        limits: Limits { steps: 0x1fff, vent: 0 },
    };
    for (raw, sides) in [
        ("v2:compact:SMART_SEAT_DRV,STEER_HEAT:SMART_SEAT_PASS,DUAL,AC", &[2, 2, 3, 3, 3][..]),
        ("v2:compact:SMART_SEAT_DRV,STEER_HEAT:AC,DUAL,SMART_SEAT_PASS", &[2, 2, 3, 3, 3]),
        ("v2:stepper:-:HEAT_PASS,VENT_PASS,AC,DUAL,HEAT_RR", &[3, 3, 3, 3]),
        ("v2:compact:HEAT_DRV,VENT_DRV:VENT_PASS,HEAT_PASS", &[2, 3]),
        ("v2:compact:AC:-", &[2]),
        ("v2:stepper:-:TEMP_PASS", &[3]),
    ] {
        let spec = d_climate_wire::aa_layout::Spec::parse(raw).unwrap();
        let layout = Layout::new(spec.words()).unwrap();
        let mut buf = [0u8; discovery::MAX_ENTRY];
        let mut w = Writer::new(&mut buf);
        discovery::write(&mut w, 1, &layout, caps).unwrap();
        let group = w.finish().unwrap();
        assert_eq!(group[..2], [8, 1]);
        let mut rest = &group[2..];
        for expected in sides {
            assert_eq!(rest[0], 0x12);
            let n = usize::from(rest[1]);
            assert!((2..128).contains(&n));
            let (control, next) = rest[2..].split_at(n);
            assert_eq!(&control[n-2..], &[0x30, *expected], "{raw}");
            rest = next;
        }
        assert!(rest.is_empty());
        for op in [13, 0x8007] {
            let mut packet = [0u8; discovery::MAX_ENTRY];
            let mut w = Writer::new(&mut packet);
            discovery::write(&mut w, op, &layout, caps).unwrap();
            assert!(w.finish().unwrap().windows(group.len()).any(|v| v == group));
        }
    }
}

#[test]
fn descriptors_fit_and_fail_closed_on_short_buffers() {
    let mut spec = std::vec![0, 0, 15, 1];
    spec.extend(0..18);
    let layout = Layout::new(&spec);
    assert!(layout.is_some());
    if let Some(layout) = layout {
        let caps = Session {
            enabled: 0x3ffff,
            limits: Limits {
                steps: 0x1fff,
                vent: 15,
            },
        };
        let mut bytes = [0; discovery::MAX_ENTRY];
        let mut w = Writer::new(&mut bytes);
        assert_eq!(discovery::write(&mut w, 13, &layout, caps), Some(()));
        let used = w.finish().map_or(0, |b| b.len());
        assert!((512..2048).contains(&used));
        let mut short = std::vec![0; used.saturating_sub(1)];
        assert_eq!(
            discovery::write(&mut Writer::new(&mut short), 13, &layout, caps),
            None
        );
    }
}

#[test]
fn wire_ranges_preserve_cooling_sign_and_step_count() {
    let mut state = Limits { vent: 1, steps: 0 };
    assert_eq!(state.range(DriverHeat), Some((-3, 3)));
    assert_eq!(state.range(PassengerVent), Some((-3, 0)));
    assert_eq!(state.range(RightRearHeat), Some((0, 2)));
    state.vent |= 16;
    state.steps = 1 | (8 << 4) | (1 << 12);
    assert_eq!(state.range(DriverHeat), Some((-2, 0)));
    assert_eq!(state.range(RightRearHeat), Some((0, 3)));
    assert_eq!(state.range(SteeringHeat), Some((0, 2)));
}

#[test]
fn panel_declaration_and_targets_share_limits_but_a_late_probe_does_not_rewrite_the_session() {
    use super::{plan::OUT_OF_RANGE, state::Sample};
    use d_climate_wire::dcc4::{temperature as temp, word as w, REPLY_WORDS};
    let limits = |profile| Limits { vent: 0, steps: profile << 13 };
    let bits = |c: f32| c.to_bits() as i32;
    let old = limits(temp::OLD);
    let new = limits(temp::NEW);
    let common = limits(temp::PENDING);
    assert_eq!(old.temperature_config(), [170, 320, 5, 620, 900, 10]);
    assert_eq!(new.temperature_config(), [165, 275, 5, 610, 830, 10]);
    assert_eq!(common.temperature_config(), [170, 270, 5, 630, 800, 10]);
    for pair in [DriverTemp, PassengerTemp] {
        assert_eq!(old.range(pair), Some((bits(17.), bits(32.))));
        assert_eq!(new.range(pair), Some((bits(16.5), bits(27.5))));
        assert_eq!(old.target(pair, 2, bits(30.)), 60);
        assert_eq!(new.target(pair, 2, bits(30.)), OUT_OF_RANGE);
        assert_eq!(common.target(pair, 2, bits(27.5)), OUT_OF_RANGE);
    }
    let mut words = [0; REPLY_WORDS];
    words[w::CAN_WRITE] = 1;
    words[w::OPERABLE] = temp::OLD << temp::SHIFT;
    words[w::TEMP_HALF_C] = 60;
    let sample = Sample { words: &words, limits: common };
    assert_eq!(sample.published(DriverTemp, -1), 54);
    assert_eq!(sample.plan(DriverTemp, 52), Ok([20, 60 * 256 + 52, 52]));
    words[w::OPERABLE] = temp::NONE << temp::SHIFT;
    let sample = Sample { words: &words, limits: common };
    assert_eq!(sample.allowed(1) & 3, 0);
}

#[test]
fn echo_bounds_and_signed_int() {
    let mut b = [0; 64];
    let mut w = Writer::new(&mut b);
    assert_eq!(w.value(1, -1), Some(()));
    assert_eq!(
        w.finish(),
        Some(&[8, 255, 255, 255, 255, 255, 255, 255, 255, 255, 1][..])
    );
    assert_eq!(
        Writer::new(&mut b).set_reply(&[], &[0, 1, 0, 0, -1, -1], -26),
        None
    );
    assert_eq!(
        Writer::new(&mut b).listen_reply(&[1], &[0, 1, 1], &[0]),
        None
    );
    assert_eq!(Writer::new(&mut b).listen_reply(&[1], &[0, 1], &[]), None);
    assert_eq!(Writer::new(&mut b).listen_reply(&[1], &[0, 2], &[0]), None);
    for p in ACTUATORS.into_iter().chain([Directions, Units, Ignition]) {
        let mut w = Writer::new(&mut b);
        assert_eq!(discovery::property(&mut w, p), Some(()));
        let prop = w.finish().unwrap_or_default();
        assert_eq!(
            request::property(prop, 0),
            Some([
                p.id(),
                p.area(),
                p.bits(),
                0,
                p.area(),
                0,
                prop.len() as i32
            ])
        );
    }
}

#[test]
fn display_fallback_is_never_a_writable_reading() {
    use super::{
        plan::{NO_POLICY, NO_VALUE},
        state::Sample,
    };
    use d_climate_wire::dcc4::{ops, word as w, REPLY_WORDS};
    let mut words = [0; REPLY_WORDS];
    words[w::CAN_WRITE] = 2;
    words[w::SYNC] = 1;
    words[w::TEMP_HALF_C] = 45;
    words[w::PASSENGER_TEMP_HALF_C] = -1;
    words[w::VENT_MODE] = 4;
    words[w::OPERABLE] = 1 << ops::SET_VENT_MODE;
    let caps = Limits { vent: 0, steps: 0 };
    let s = Sample {
        words: &words,
        limits: caps,
    };
    assert_eq!(s.published(PassengerTemp, -1), 45);
    assert_eq!(s.plan(PassengerTemp, 44), Err(NO_VALUE));
    assert_eq!(s.published(Direction, -1), 6);
    assert_eq!(s.plan(Direction, 2), Err(NO_POLICY));
    words[w::TEMP_HALF_C] = -1;
    words[w::VENT_MODE] = -1;
    let s = Sample {
        words: &words,
        limits: caps,
    };
    assert_eq!(s.published(DriverTemp, 42), 42);
    assert_eq!(s.published(PassengerTemp, 42), -1);
    assert_eq!(s.published(Direction, 1), -1);
    assert_eq!(s.plan(DriverTemp, 44), Err(NO_VALUE));
}

#[test]
fn smart_and_fixed_front_heat_use_the_live_mixed_snapshot() {
    use super::state::Sample;
    use d_climate_wire::dcc4::{ops, word as w, REPLY_WORDS};
    let mut words = [-1; REPLY_WORDS];
    words[w::CAN_WRITE] = 1;
    words[w::SEAT_CAPS] = 0x3f33;
    words[w::DRIVER_HEAT] = 2;
    words[w::PASSENGER_HEAT] = 0;
    words[w::DRIVER_VENT] = 0;
    words[w::PASSENGER_VENT] = 0;
    for vent in [0, 3] {
        let limits = Limits { vent, steps: 0 };
        let sample = Sample { words: &words, limits };
        let both = DriverHeat.mask() | PassengerHeat.mask();
        assert_eq!(sample.allowed(1) & both, both);
        assert_eq!(sample.level(DriverHeat), 2);
        assert_eq!(sample.level(PassengerHeat), 0);
        assert_eq!(sample.plan(DriverHeat, 0), Ok([i32::from(ops::SET_DRIVER_HEAT), 2 << 8, 0]));
        assert_eq!(sample.plan(PassengerHeat, 2), Ok([i32::from(ops::SET_PASS_HEAT), 2, 2]));
        let mut missing = words;
        missing[w::DRIVER_HEAT] = -1;
        let no_driver = Sample { words: &missing, limits };
        assert_eq!(no_driver.allowed(1) & both, PassengerHeat.mask());
    }
}

#[test]
fn seat_targets_require_a_supported_direction_and_live_source() {
    use super::{
        plan::{NO_VALUE, OUT_OF_RANGE},
        state::Sample,
    };
    use d_climate_wire::dcc4::{ops, word as w, REPLY_WORDS};
    let mut words = [0; REPLY_WORDS];
    words[w::CAN_WRITE] = 1;
    let caps = Limits { vent: 1, steps: 1 };
    assert_eq!(caps.target(DriverHeat, 1, -2), 5);
    assert_eq!(caps.target(DriverHeat, 1, -3), OUT_OF_RANGE);
    assert_eq!(caps.target(PassengerHeat, 1, -1), OUT_OF_RANGE);
    let s = Sample {
        words: &words,
        limits: caps,
    };
    assert_eq!(
        s.plan(DriverHeat, 5),
        Ok([i32::from(ops::SET_DRIVER_VENT), 2, 5])
    );
    assert_eq!(
        s.plan(LeftRearHeat, 2),
        Ok([i32::from(ops::SET_REAR_LEFT_HEAT), 3, 2])
    );
    words[w::DRIVER_VENT] = 1;
    words[w::DRIVER_HEAT] = 1;
    let s = Sample {
        words: &words,
        limits: caps,
    };
    assert_eq!(s.level(DriverHeat), -1);
    assert_eq!(s.plan(DriverHeat, 0), Err(NO_VALUE));
}

#[test]
fn permissions_distinguish_auto_direction_and_direct_mode() {
    use super::{plan::NO_POLICY, state::Sample};
    use d_climate_wire::dcc4::{ops, word as w, REPLY_WORDS};
    let mut words = [0; REPLY_WORDS];
    let caps = Limits { vent: 0, steps: 0 };
    words[w::CAN_WRITE] = 2;
    words[w::VENT_MODE] = 1;
    words[w::OPERABLE] = 1 << ops::VENT_NEXT;
    words[w::AUTO] = 1;
    let sample = Sample {
        words: &words,
        limits: caps,
    };
    assert_eq!(sample.plan(Direction, 2), Err(NO_POLICY));
    words[w::OPERABLE] |= 1 << ops::SET_VENT_MODE;
    let sample = Sample {
        words: &words,
        limits: caps,
    };
    assert_eq!(
        sample.plan(Direction, 2),
        Ok([i32::from(ops::SET_VENT_MODE), 0x103, 2])
    );
    words[w::CAN_WRITE] = 0;
    let sample = Sample {
        words: &words,
        limits: caps,
    };
    assert_eq!(sample.plan(Direction, 2), Err(NO_POLICY));
    assert_eq!(sample.allowed(0), 0);
}

#[test]
fn late_wheel_spec_preserves_the_actual_off_comparison() {
    use super::{
        plan::{NO_POLICY, NO_VALUE},
        state::Sample,
    };
    use d_climate_wire::dcc4::{ops, word as w, REPLY_WORDS};
    let mut words = [-1; REPLY_WORDS];
    words[w::CAN_WRITE] = 2;
    let limits = Limits { vent: 0, steps: 0 };
    for (max, level) in [(-1, 2), (0, 0), (1, 2), (2, -1), (2, 3)] {
        words[w::STEER_MAX] = max;
        words[w::STEER_HEAT] = level;
        let s = Sample {
            words: &words,
            limits,
        };
        assert_eq!(s.allowed(2) & SteeringHeat.mask(), 0);
        assert_eq!(s.plan(SteeringHeat, 0), Err(NO_VALUE));
    }
    words[w::STEER_MAX] = 2;
    words[w::STEER_HEAT] = 2;
    let s = Sample {
        words: &words,
        limits,
    };
    assert_eq!(s.published(SteeringHeat, -1), 1);
    assert_ne!(s.allowed(2) & SteeringHeat.mask(), 0);
    assert_eq!(
        s.plan(SteeringHeat, 0),
        Ok([i32::from(ops::SET_STEER_HEAT), 0x200, 0])
    );
    assert_eq!(s.plan(SteeringHeat, 2), Err(NO_POLICY));
    words[w::CAN_WRITE] = 0;
    let s = Sample {
        words: &words,
        limits,
    };
    assert_eq!(s.plan(SteeringHeat, 0), Err(NO_POLICY));
}

#[test]
fn provisional_seat_ranges_accept_only_confirmed_extra_steps() -> Result<(), &'static str> {
    use super::{plan::NO_VALUE, state::Sample};
    use d_climate_wire::dcc4::{ops, word as w, REPLY_WORDS};
    let mut words = [-1; REPLY_WORDS];
    words[w::CAN_WRITE] = 1;
    for (i, pair) in [DriverHeat, PassengerHeat, LeftRearHeat, RightRearHeat]
        .into_iter()
        .enumerate()
    {
        let provisional = 0x0fff;
        let limits = Limits {
            vent: 0,
            steps: provisional,
        };
        let field = w::DRIVER_HEAT + i;
        let op = i32::from(ops::SET_DRIVER_HEAT) + i as i32;
        words[w::SEAT_CAPS] = 0x100 << i;
        *words.get_mut(field).ok_or("heat index")? = 2;
        let s = Sample {
            words: &words,
            limits,
        };
        assert_eq!(s.plan(pair, 0), Err(NO_VALUE));
        assert_eq!(s.allowed(1) & pair.mask(), 0);
        *words.get_mut(field).ok_or("heat index")? = 0;
        let s = Sample {
            words: &words,
            limits,
        };
        assert_eq!(s.plan(pair, 2), Ok([op, 3, 2]));
        words[w::SEAT_CAPS] = 0x1100 << i;
        let s = Sample {
            words: &words,
            limits,
        };
        assert_eq!(s.plan(pair, 2), Ok([op, 2, 2]));
        for raw in [2, 3] {
            *words.get_mut(field).ok_or("heat index")? = raw;
            let s = Sample {
                words: &words,
                limits,
            };
            assert_eq!(s.published(pair, -1), 2);
            assert_eq!(s.plan(pair, 0), Ok([op, raw << 8, 0]));
        }
        *words.get_mut(field).ok_or("heat index")? = -1;
        let limits = Limits {
            vent: 0x11 << i,
            steps: provisional,
        };
        *words.get_mut(w::DRIVER_VENT + i).ok_or("vent index")? = 3;
        words[w::SEAT_CAPS] = 1 << i;
        let s = Sample {
            words: &words,
            limits,
        };
        assert_eq!(s.plan(pair, 0), Err(NO_VALUE));
        words[w::SEAT_CAPS] |= 16 << i;
        let s = Sample {
            words: &words,
            limits,
        };
        assert_ne!(s.allowed(1) & pair.mask(), 0);
        assert_eq!(s.published(pair, -1), 5);
        assert_eq!(
            s.plan(pair, 0),
            Ok([i32::from(ops::SET_DRIVER_VENT) + i as i32, 0x300, 0])
        );
    }
    Ok(())
}

#[test]
fn displayed_directions_and_sync_do_not_grant_write_access() {
    use super::state::Sample;
    use d_climate_wire::dcc4::{ops, word as w, REPLY_WORDS};
    let mut words = [0; REPLY_WORDS];
    words[w::CAN_WRITE] = 1;
    words[w::VENT_MODE] = 1;
    words[w::DRIVER_ONLY] = 1;
    words[w::PASSENGER_TEMP_HALF_C] = -1;
    let limits = Limits { vent: 0, steps: 0 };
    for flags in [-1, 0] {
        words[w::OPERABLE] = flags;
        let s = Sample {
            words: &words,
            limits,
        };
        assert_eq!(
            s.allowed(1) & (PassengerTemp.mask() | Dual.mask() | Direction.mask()),
            0
        );
        assert!(s.plan(Dual, 1).is_err());
    }
    words[w::OPERABLE] = (1 << ops::SYNC_TOGGLE) | (1 << ops::SET_VENT_MODE);
    let s = Sample {
        words: &words,
        limits,
    };
    let mask = Dual.mask() | Direction.mask();
    assert_eq!(s.allowed(1) & mask, mask);
}

#[test]
fn diagnostic_layout_matches_discovery_and_start_read_policy() {
    use super::{catalog::SPEC_WORDS, output::layout_info};
    use d_climate_wire::aa_layout::Spec;
    let mut words = [0; 7 + SPEC_WORDS];
    for id in 1..=7 {
        let Some(spec) = Spec::preset(id) else {
            unreachable!()
        };
        let Some(info) = layout_info(spec.words(), &mut words) else {
            unreachable!()
        };
        let [_, left, right, declared, _, configs, seed, shown @ ..] = info else {
            unreachable!()
        };
        assert_eq!(left + right, spec.words().len() as i32 - 4);
        let mut ids = std::collections::BTreeSet::new();
        for p in ACTUATORS {
            if p.mask() & declared != 0 {
                ids.insert(p.id());
            }
        }
        assert_eq!(
            *configs,
            ids.len() as i32 + 2 + i32::from(shown.contains(&(Direction as i32)))
        );
        assert_eq!(
            *seed & 1 != 0,
            shown.iter().any(|n| matches!(n, 9..=13 | 15..=17))
        );
        assert_eq!(*seed & 2 != 0, shown.iter().any(|n| matches!(n, 0 | 1 | 7)));
    }
    let merged = [0, 1 << 15, 0, 0, 15, 10];
    let Some(info) = layout_info(&merged, &mut words) else {
        unreachable!()
    };
    assert!(matches!(info, [_, 1, 1, _, d, 4, 1, 10] if d & (1 << 10) != 0));
    for bad in [
        &[0i32, 0, 0, 0, 1, 1][..],
        &[0, 0, 0, 0, -1],
        &[0, 0, 0, 0, 18],
        &[0; SPEC_WORDS + 1],
        &[],
    ] {
        assert!(layout_info(bad, &mut words).is_none());
    }
}
