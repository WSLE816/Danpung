// SPDX-License-Identifier: GPL-3.0-or-later
mod split_seats;
use super::*;
use d_climate_wire::CallerRole::{Aa, Cp};

fn scalar(core: &mut ClimateStateCore, m: M, value: i32) {
    core.read(&Call::new(m, &[]), value);
}
fn bits(f: f32) -> i32 {
    f.to_bits() as i32
}
fn status(core: &mut ClimateStateCore, key: i32, value: f32) {
    core.read(&Call::status(key), bits(value));
}
fn ready() -> ClimateStateCore {
    let mut core = ClimateStateCore::new(DetectedCache::default());
    core.bridge(u64::MAX, 255);
    scalar(&mut core, M::IsSetAllDatcResp, 1);
    scalar(&mut core, M::GetTemperatureUnit, 1);
    scalar(&mut core, M::IsNewTempRange, 1);
    scalar(&mut core, M::GetDriverOnlyValue, 0);
    scalar(&mut core, M::SupportARearLockSettings, 0);
    for (key, v) in [
        (ON, 1),
        (FAN, 4),
        (AUTO, 0),
        (AC, 1),
        (DEFROST, 0),
        (INTAKE, 2),
        (VENT, 1),
        (TEMP, 22),
        (PASS_TEMP, 16),
        (SYNC, 0),
    ] {
        status(&mut core, key, v as f32);
    }
    for i in 0..4 {
        scalar(&mut core, OPTIONS[i], 6);
        scalar(&mut core, STATES[i], 2);
    }
    scalar(&mut core, M::GetStrgWhlHeatingOpt, 2);
    core.listener(E::BcmRemoteTeleHeating, [0; 8]);
    core
}

#[test]
fn all_dcc4_writes_match_oem_arguments_and_reject_stale_requests() {
    let core = ready();
    let cases: Vec<(u8, i32, Call)> = vec![
        (1, 44, Call::new(M::SetFrontClimateControl, &[28, 15])),
        (2, 44, Call::new(M::SetFrontClimateControl, &[28, 17])),
        (3, 3, Call::new(M::SetVrClimateStatus, &[5, 3, 0])),
        (4, 3, Call::new(M::SetVrClimateStatus, &[5, 5, 0])),
        (5, 0, Call::new(SETTERS[0], &[6])),
        (6, 0, Call::new(SETTERS[1], &[6])),
        (7, 0, Call::new(SETTERS[2], &[6])),
        (8, 0, Call::new(SETTERS[3], &[6])),
        (9, 44, Call::new(M::SetFrontClimateControl, &[29, 15])),
        (10, 44, Call::new(M::SetFrontClimateControl, &[29, 17])),
        (11, 1, Call::new(M::SetVrClimateStatus, &[9, 0, 0])),
        (13, 0, Call::new(M::SetVrClimateStatus, &[10, 1, 0])),
        (14, 0, Call::new(M::SetVrClimateStatus, &[11, 1, 0])),
        (15, 1, Call::new(M::SetVrClimateStatus, &[6, 2, 0])),
        (16, 0, Call::new(M::SetVrClimateStatus, &[22, 2, 0])),
        (17, 0, Call::new(M::SetFrontClimateControl, &[24, 1])),
        (18, 0, Call::new(M::SetRrDefoggerCmdAvn, &[1])),
        (19, 3, Call::new(M::SetVrClimateStatus, &[5, 0, 0])),
        (
            20,
            44 * 256 + 55,
            Call::new(M::SetFrontClimateControl, &[28, 254]),
        ),
        (
            21,
            44 * 256 + 33,
            Call::new(M::SetFrontClimateControl, &[29, 1]),
        ),
        (
            22,
            3 * 256 + 8,
            Call::new(M::SetVrClimateStatus, &[5, 9, 0]),
        ),
        (23, 2, Call::new(SETTERS[0], &[7])),
        (24, 2, Call::new(SETTERS[1], &[7])),
        (25, 2, Call::new(SETTERS[2], &[7])),
        (26, 2, Call::new(SETTERS[3], &[7])),
        (27, 256 + 3, Call::new(M::SetVrClimateStatus, &[6, 3, 0])),
        (28, 2, Call::new(SETTERS[0], &[4])),
        (29, 2, Call::new(SETTERS[1], &[4])),
        (30, 2, Call::new(SETTERS[2], &[4])),
        (31, 2, Call::new(SETTERS[3], &[4])),
        (32, 2, Call::new(M::SetStrgWhlHeatedCmdAvn, &[2])),
    ];
    for (op, expected, call) in cases {
        for mode in [1, 2] {
            assert_eq!(
                core.plan(Aa, op, expected, mode).unwrap().call,
                call,
                "op {op}"
            );
        }
        assert!(core.plan(Aa, op, expected, 0).is_err());
        assert!(core
            .plan(
                Aa,
                op,
                if op >= 20 {
                    65536 + expected
                } else {
                    expected + 1
                },
                1
            )
            .is_err());
        assert!(core.preflight(op).iter().all(|c| !c.method.is_write()));
    }
    assert!(core
        .probes()
        .iter()
        .all(|c| !c.method.is_write() && core.supports(c.method)));
}

#[test]
fn aa_and_cp_auto_uses_known_matching_state_and_reads_back() {
    let mut core = ready();
    let op = ops::AUTO_TOGGLE;
    for role in [Aa, Cp] {
        for current in [0, 1] {
            status(&mut core, AUTO, current as f32);
            assert_eq!(core.words(1)[w::AUTO], current);
            let cmd = core.plan(role, op, current, 1).unwrap();
            assert_eq!(
                cmd.call,
                Call::new(M::SetVrClimateStatus, &[AUTO, 1 - current, 0])
            );
            assert_eq!(cmd.field, w::AUTO);
            assert_eq!(cmd.goal, 1 - current);
            assert_eq!(cmd.readback, vec![Call::status(AUTO)]);
            assert!(core.plan(role, op, 1 - current, 1).is_err());
            assert!(core.plan(role, op, current, 0).is_err());
            assert!(core.plan(role, op, -1, 1).is_err());
        }
        status(&mut core, AUTO, 2.0);
        assert_eq!(core.words(1)[w::AUTO], -1);
        assert!(core.plan(role, op, 0, 1).is_err());
        assert!(core.plan(role, op, 1, 1).is_err());
    }
}

#[test]
fn single_zone_revokes_seed_and_rejects_false_sync_zero() {
    let mut core = ready();
    status(&mut core, SYNC, 1.0);
    assert!(core.cache.detected & (1 << 10) != 0);
    scalar(&mut core, M::IsSetAllDatcResp, 1);
    core.settings(18, Some(0x2a), Some(1));
    assert_eq!(core.cache.detected & ((1 << 4) | (1 << 10)), 0);
    assert_eq!(core.words(1)[w::SYNC], -1);
    assert!(core.plan(Cp, ops::SYNC_TOGGLE, 1, 1).is_err());
    assert_eq!(core.words(1)[w::PASSENGER_TEMP_HALF_C], -1);
    core.settings(18, Some(6), Some(1));
    scalar(&mut core, M::GetClimateType, 2);
    scalar(&mut core, M::SupportFrontClimateControl, 1);
    scalar(&mut core, M::IsFrontMtcType, 0);
    assert!(core.cache.detected & (1 << 4) != 0);
    scalar(&mut core, M::GetDriverOnlyValue, 3);
    assert!(core.plan(Cp, ops::DRIVER_ONLY_TOGGLE, 1, 1).is_err());
}

#[test]
fn second_zone_advertisement_tracks_spec_without_hiding_passenger_seats() {
    let mut c = ready();
    let full = c.caps();
    let passenger = (1 << 4) | (1 << 6) | (1 << 10);
    assert_eq!(full & passenger, passenger);
    scalar(&mut c, M::IsSetAllDatcResp, 0);
    c.settings(18, Some(0x2a), Some(1));
    status(&mut c, ON, 2.);
    status(&mut c, PASS_TEMP, 100000.);
    c.read(&Call::new(M::GetClimateInfo, &[6]), 1);
    scalar(&mut c, M::GetDriverOnlyValue, 1);
    assert_eq!(c.caps(), full);
    assert_ne!(c.cache.detected & (1 << 6), 0);
    scalar(&mut c, M::IsSetAllDatcResp, 1);
    for variant in [0, 0x2a] {
        c.settings(18, Some(variant), Some(1));
        status(&mut c, SYNC, 1.);
        assert_eq!(c.caps(), full & !passenger);
        assert_eq!(c.cache.detected & passenger as u32, 0);
        assert_eq!(c.words(1)[w::PASSENGER_HEAT], 0);
        for role in [Aa, Cp] {
            for (op, expected) in [(16, 1), (17, 1), (21, (44 << 8) | 45)] {
                assert!(c.plan(role, op, expected, 1).is_err());
            }
        }
    }
    c.settings(18, Some(6), Some(1));
    scalar(&mut c, M::GetClimateType, 2);
    scalar(&mut c, M::SupportFrontClimateControl, 1);
    scalar(&mut c, M::IsFrontMtcType, 0);
    assert_eq!(c.caps(), full);
    assert_eq!(c.words(1)[w::PASSENGER_TEMP_HALF_C], -1);
    assert_eq!(c.words(1)[w::DRIVER_ONLY], 1);
}

#[test]
fn delayed_panel_range_is_common_until_confirmed_and_is_not_cached_across_bridges() {
    let mut c = ready();
    scalar(&mut c, M::IsSetAllDatcResp, 0);
    status(&mut c, TEMP_DISP, 0.);
    for full in [0, 0, 1] {
        scalar(&mut c, M::IsSetAllDatcResp, full);
        scalar(&mut c, M::IsNewTempRange, 0);
        assert_eq!(temp::tag(c.words(1)[w::OPERABLE]), temp::PENDING);
        if full == 0 {
            assert!(c.confirm_old_panel().is_empty());
        } else {
            assert_eq!(c.confirm_old_panel(), [
                Call::new(M::IsSetAllDatcResp, &[]),
                Call::status(TEMP_DISP),
                Call::new(M::IsNewTempRange, &[]),
            ]);
        }
        assert!(c.plan(Aa, 20, 44 * 256 + 60, 1).is_err());
        assert!(c.plan(Cp, 21, 44 * 256 + 33, 1).is_err());
        assert!(c.plan(Aa, 20, 44 * 256 + 45, 1).is_ok());
    }
    let prev = c.step_option(20);
    scalar(&mut c, M::IsNewTempRange, 0);
    assert!(c.confirm_old_panel().is_empty());
    assert_ne!(prev, c.step_option(20));
    assert_eq!(c.range_diagnostic(), [1, 1, 0, 0, -1, -1, temp::OLD]);
    for (role, op, driver) in [(Aa, 20, 28), (Cp, 21, 29)] {
        assert_eq!(c.plan(role, op, 44 * 256 + 60, 1).unwrap().call,
            Call::new(M::SetFrontClimateControl, &[driver, 32]));
        assert!(c.plan(role, op, 44 * 256 + 64, 1).is_ok());
        assert!(c.plan(role, op, 44 * 256 + 65, 1).is_err());
    }
    status(&mut c, TEMP_DISP, 1.);
    assert!(c.state_reads().contains(&Call::new(M::IsNewTempRange, &[])));
    scalar(&mut c, M::IsNewTempRange, 1);
    assert!(c.range_features(1, [1; 8]));
    assert!(!c.range_features(2, [1; 8]));
    assert!(!c.range_features(3, [1, 2, 1, 0, 0, 0, 0, 0]));
    assert!(!c.range_features(3, [1, 0, 2, 0, 0, 0, 0, 0]));
    assert!(c.range_features(3, [1, -1, 1, 0, 0, 0, 0, 0]));
    assert_eq!(temp::tag(c.words(1)[w::OPERABLE]), temp::PENDING);
    assert!(c.range_features(3, [1, 0, 1, 0, 0, 0, 0, 0]));
    assert_eq!(c.range_diagnostic(), [1, 1, 1, 1, 0, 1, temp::NEW]);
    assert_eq!(c.plan(Aa, 20, 44 * 256 + 55, 1).unwrap().call,
        Call::new(M::SetFrontClimateControl, &[28, 254]));
    assert!(c.range_features(3, [1; 8]));
    assert_eq!(temp::tag(c.words(1)[w::OPERABLE]), temp::EXTENDED);
    assert!(c.plan(Cp, 21, 44 * 256 + 55, 1).is_err());
    status(&mut c, TEMP, 141.);
    assert_eq!(c.words(1)[w::TEMP_HALF_C], -1);
    status(&mut c, TEMP_DISP, 2.);
    assert_eq!(temp::tag(c.words(1)[w::OPERABLE]), temp::NONE);
    assert!(c.plan(Cp, 21, 44 * 256 + 45, 1).is_err());
    c.bridge(0, 0);
    assert_eq!(c.range_diagnostic(), [-1, -1, -1, -1, -1, -1, 0]);
}

#[test]
fn temp_range_units_passenger_memory_and_ambient_sentinels() {
    let mut c = ready();
    scalar(&mut c, M::IsNewTempRange, -1);
    assert!(c.plan(Cp, 20, 44 * 256 + 45, 1).is_err());
    scalar(&mut c, M::IsNewTempRange, 1);
    status(&mut c, TEMP, 141.0);
    status(&mut c, PASS_TEMP, -2.0);
    assert_eq!(c.words(1)[w::TEMP_HALF_C], 55);
    assert_eq!(c.words(1)[w::PASSENGER_TEMP_HALF_C], 55);
    status(&mut c, TEMP, 14.5);
    assert_eq!(c.words(1)[w::TEMP_HALF_C], 33);
    status(&mut c, PASS_TEMP, 100000.0);
    c.listener(
        E::DatcTemperatures,
        [
            bits(25.),
            TEMP_NORMAL,
            0,
            0,
            bits(26.5),
            TEMP_NORMAL,
            bits(80.),
            TEMP_NORMAL,
        ],
    );
    status(&mut c, ON, 2.0);
    c.listener(E::DatcTemperatures, [-1; 8]);
    assert_eq!(c.words(1)[w::PASSENGER_TEMP_HALF_C], 53);
    scalar(&mut c, M::GetTemperatureUnit, 2);
    status(&mut c, TEMP, 68.0);
    assert_eq!(c.words(1)[w::TEMP_HALF_C], 40);
    assert_eq!(
        c.plan(Cp, 20, 40 * 256 + 44, 1).unwrap().call,
        Call::new(M::SetVrClimateStatus, &[2, 72, 2])
    );
    c.listener(
        E::DatcAmbientTemperatures,
        [bits(120.0), TEMP_NORMAL, bits(23.), TEMP_NORMAL, 0, 0, 0, 0],
    );
    assert_eq!(c.words(1)[w::AMBIENT_HALF_C], -10);
    c.listener(
        E::DatcAmbientTemperatures,
        [bits(20.), -1, bits(100000.), TEMP_NORMAL, 0, 0, 0, 0],
    );
    assert_eq!(c.words(1)[w::AMBIENT_HALF_C], AMBIENT_UNKNOWN);
}

#[test]
fn cold_unknown_warm_and_active_seats_retain_explicit_write_direction() {
    let mut c = ready();
    assert_eq!(c.step_option(5), Some(6));
    scalar(&mut c, OPTIONS[0], 5);
    assert_eq!(c.step_option(5), Some(5));
    assert_eq!(c.plan(Aa, 5, 0, 1).unwrap().call.args[0], 6);
    c.listener(
        E::DatcAmbientTemperatures,
        [bits(18.), TEMP_NORMAL, 0, 0, 0, 0, 0, 0],
    );
    assert_eq!(c.plan(Aa, 5, 0, 1).unwrap().call.args[0], 3);
    assert_eq!(c.plan(Aa, 23, 3, 1).unwrap().call.args[0], 8);
    assert_eq!(c.plan(Aa, 28, 2, 1).unwrap().call.args[0], 5);
    assert!(c.plan(Aa, 23, 2, 1).is_err());
    scalar(&mut c, STATES[0], 6);
    assert_eq!(c.plan(Aa, 5, 1, 1).unwrap().call.args[0], 8);
    scalar(&mut c, STATES[0], 8);
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 3);
    assert_eq!(c.plan(Aa, 5, 3, 1).unwrap().call.args[0], 2);
    scalar(&mut c, M::SupportARearLockSettings, 1);
    assert!(c.plan(Aa, 25, 1, 1).is_err());
    assert_eq!(c.event_reads(E::BcmSeatVentilation).len(), 2);
    assert!(c
        .event_reads(E::DatcTemperatures)
        .contains(&Call::status(TEMP)));
    assert!(c
        .event_reads(E::DatcClimate)
        .contains(&Call::status(DEFROST)));
    scalar(&mut c, M::GetStrgWhlHeatingOpt, 1);
    assert!(c.plan(Aa, 32, 2, 1).is_err());
}

#[test]
fn derived_passenger_fan_only_when_confirmed_off_and_cp_role() {
    let mut c = ready();
    scalar(&mut c, M::GetDriverOnlyValue, 1);
    status(&mut c, ON, 2.0);
    let action = c.plan(Cp, 17, 1, 1).unwrap();
    assert_eq!(action.call, Call::new(M::SetVrClimateStatus, &[FAN, 2, 0]));
    assert_eq!(
        action.follow_up,
        Some(Call::new(M::SetFrontClimateControl, &[24, 0]))
    );
    assert!(c.plan(Aa, 17, 1, 1).is_err());
    status(&mut c, ON, 1.0);
    assert!(c.plan(Aa, 17, 1, 1).unwrap().follow_up.is_none());
}

#[test]
fn scoped_seed_masks_v1_bits_and_keeps_known_steps() {
    let c = ready();
    let scope = "neev|neev_kr|V039";
    let text = c.cache.serialize(scope);
    assert_eq!(DetectedCache::parse(&text, scope), Some(c.cache.clone()));
    assert!(DetectedCache::parse(&text, "neev|neev_kr|V040").is_none());
    assert!(DetectedCache::parse(&text.replace("steps=", "steps=0"), scope).is_none());
    assert!(DetectedCache::parse(&text.replace("v=2", "v=2\nv=2"), scope).is_none());
    let old = DetectedCache::parse(&text.replace("v=2", "v=1"), scope).unwrap();
    assert_eq!(old.detected & ((1 << 4) | (1 << 10)), 0);
}

#[test]
fn cp_seat_directions_and_steering_sna_obey_live_write_guards() {
    let mut core = ready();
    for (index, &state) in STATES.iter().enumerate() {
        let vent = ops::SET_DRIVER_VENT + index as u8;
        let heat = ops::SET_DRIVER_HEAT + index as u8;
        assert_eq!(core.plan(Cp, vent, 1, 1).is_ok(), index < 2);
        assert!(core.plan(Aa, vent, 1, 1).is_ok());
        scalar(&mut core, state, 3);
        assert!(core.plan(Cp, heat, 0, 1).is_err()); // 열선 OFF로 켜진 통풍을 끄지 않는다.
        assert!(core.plan(Cp, heat, 1, 1).is_ok());
        scalar(&mut core, state, 6);
        assert!(core.plan(Cp, vent, 0, 1).is_err());
    }
    for opt in [0, 3, -1] {
        scalar(&mut core, M::GetStrgWhlHeatingOpt, opt);
        assert_eq!(core.words(1)[w::STEER_MAX], 2);
        assert_eq!(core.words(1)[w::STEER_HEAT], 0);
        assert!(core.plan(Aa, ops::SET_STEER_HEAT, 1, 1).is_err());
        assert!(core.plan(Cp, ops::SET_STEER_HEAT, 1, 1).is_err());
    }
    scalar(&mut core, M::GetStrgWhlHeatingOpt, 2);
    assert!(core.plan(Aa, ops::SET_STEER_HEAT, 1, 1).is_ok());
}

#[test]
fn service_and_method_masks_separate_capabilities_from_observations() {
    let mut c = ready();
    assert!(c
        .state_reads()
        .iter()
        .all(|call| !OPTIONS.contains(&call.method)));
    assert!(c.state_reads().contains(&Call::status(ON)));
    assert_eq!(c.caps() as u32 & ALL, ALL);
    // 0x0802는 32번째 이후 메서드다. VR 서비스 존재만으로 메서드를 가정하면 안 된다.
    c.bridge(!(1 << M::SetStrgWhlHeatedCmdAvn.abi_bit()), 255);
    assert!(c.supports(M::SetRrDefoggerCmdAvn));
    assert!(!c.supports(M::SetStrgWhlHeatedCmdAvn));
    assert_eq!(c.caps() & (1 << 17), 0);
    assert_eq!(c.words(1)[w::STEER_MAX], 0);
    c.bridge(u64::MAX, 254);
    assert!(!c.supports(M::GetTemperatureUnit));
    assert_eq!(c.words(1)[w::CAN_WRITE], 0);
    assert_eq!(c.words(1)[w::AMBIENT_HALF_C], AMBIENT_UNKNOWN);
}

#[test]
fn delayed_datc_cannot_authorize_cached_sync_and_reprobes_incomplete_spec() {
    let mut seeded = ready().cache;
    seeded.detected |= (1 << 4) | (1 << 10);
    let mut c = ClimateStateCore::new(seeded);
    c.bridge(u64::MAX, 255);
    c.settings(18, Some(6), None);
    scalar(&mut c, M::IsSetAllDatcResp, 0);
    scalar(&mut c, M::GetDriverOnlyValue, 0);
    status(&mut c, SYNC, 0.);
    scalar(&mut c, M::IsNewTempRange, 0);
    assert!(c.state_reads().contains(&Call::new(M::IsNewTempRange, &[])));
    assert!(c.capability_probe_pending());
    assert!(c.plan(Aa, ops::SYNC_TOGGLE, 0, 1).is_err());
    assert!(c
        .preflight(ops::SYNC_TOGGLE)
        .contains(&Call::new(M::IsSetAllDatcResp, &[])));
    scalar(&mut c, M::IsSetAllDatcResp, 1);
    // 변형값만 유효한 상태에서도 이전 부팅의 듀얼존 캐시만으로 쓸 수 없다.
    assert!(c.plan(Aa, ops::SYNC_TOGGLE, 0, 1).is_err());
    c.settings(18, Some(0), Some(0));
    assert_eq!(c.cache.detected & ((1 << 4) | (1 << 10)), 0);
    assert!(c.capability_probe_pending());
    c.read(&Call::new(M::GetClimateInfo, &[6]), 0);
    assert!(!c.capability_probe_pending());
    assert!(c.plan(Aa, ops::SYNC_TOGGLE, 0, 1).is_err());
    // 이후 신형 온도 프레임과 실제 듀얼존 사양이 도착하면 유효해진다.
    c.settings(18, Some(6), Some(0));
    scalar(&mut c, M::IsNewTempRange, 1);
    assert!(!c.state_reads().contains(&Call::new(M::IsNewTempRange, &[])));
    scalar(&mut c, M::GetClimateType, 2);
    scalar(&mut c, M::IsFrontMtcType, 0);
    scalar(&mut c, M::SupportFrontClimateControl, 1);
    assert!(!c.capability_probe_pending());
    assert!(c.plan(Aa, ops::SYNC_TOGGLE, 0, 1).is_ok());
}

/// 공조 기본 판독만 있고 시트 사양은 아직 읽지 않은 상태.
fn datc_base(abi: u64) -> ClimateStateCore {
    let mut core = ClimateStateCore::new(DetectedCache::default());
    core.bridge(abi, 255);
    scalar(&mut core, M::IsSetAllDatcResp, 1);
    scalar(&mut core, M::GetTemperatureUnit, 1);
    scalar(&mut core, M::IsNewTempRange, 1);
    scalar(&mut core, M::GetDriverOnlyValue, 0);
    scalar(&mut core, M::SupportARearLockSettings, 0);
    for (key, v) in [(ON, 1), (FAN, 4), (AUTO, 0), (AC, 1), (TEMP, 22), (SYNC, 0)] {
        status(&mut core, key, v as f32);
    }
    core
}

/// 캐스퍼(B-CAN): USM 시트 사양·상태는 0, 사양·상태는 BCM·VR에서 온다.
fn bcan(abi: u64, bcm_opts: [i32; 4], bcm_states: [i32; 4], vr: i32) -> ClimateStateCore {
    let mut c = datc_base(abi);
    for i in 0..4 {
        scalar(&mut c, OPTIONS[i], 0);
        scalar(&mut c, STATES[i], 0);
        scalar(&mut c, BCM_OPTIONS[i], bcm_opts[i]);
        scalar(&mut c, BCM_STATES[i], bcm_states[i]);
    }
    scalar(&mut c, M::GetVrSeatDrvOption, vr);
    c
}

fn without(methods: &[M]) -> u64 {
    methods
        .iter()
        .fold(u64::MAX, |mask, m| mask & !(1 << m.abi_bit()))
}

#[test]
fn usm_vehicle_keeps_usm_backend_even_when_bcm_and_vr_report_valid_seats() {
    let mut c = ready();
    for i in 0..4 {
        scalar(&mut c, BCM_OPTIONS[i], 6);
        scalar(&mut c, BCM_STATES[i], 7);
    }
    scalar(&mut c, M::GetVrSeatDrvOption, 6);
    assert_eq!(c.seat_backend(), Backend::Usm);
    assert_eq!(c.seat_backend_label(), "usm");
    let cmd = c.plan(Aa, ops::SET_DRIVER_HEAT, 1, 1).unwrap();
    assert_eq!(cmd.call, Call::new(SETTERS[0], &[6]));
    assert_eq!((cmd.fallback, cmd.seat), (None, Some((0, 6))));
    assert_eq!(cmd.readback, vec![Call::new(STATES[0], &[])]);
    let pre = c.preflight(ops::SET_DRIVER_HEAT);
    assert!(pre.contains(&Call::new(OPTIONS[0], &[])));
    assert!(pre
        .iter()
        .all(|call| !BCM_OPTIONS.contains(&call.method) && !BCM_STATES.contains(&call.method)));
    // USM 사양이 유효하면 정기 사양 조회에 B-CAN 판독을 섞지 않는다(기존 차종 트래픽 불변).
    assert!(c.probes().iter().all(|call| {
        !BCM_OPTIONS.contains(&call.method)
            && !BCM_STATES.contains(&call.method)
            && call.method != M::GetVrSeatDrvOption
            && call.method != M::GetVrStatus
    }));
    assert_eq!(
        c.event_reads(E::BcmDriverSeatHeat),
        vec![Call::new(STATES[0], &[])]
    );
    assert_eq!(c.step_option(ops::SET_DRIVER_HEAT), Some(6));
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 0);
}

#[test]
fn ax1_bcm_vr_backend_writes_front_by_vr_with_one_bcm_fallback_and_rear_by_bcm() {
    let mut c = bcan(u64::MAX, [2, 1, 1, 0], [2, 2, 2, 0], 0);
    assert_eq!(c.seat_backend(), Backend::BcmVr);
    assert_eq!(c.seat_backend_label(), "bcm_vr");
    let s = c.words(1);
    assert_eq!(
        (
            s[w::DRIVER_HEAT],
            s[w::PASSENGER_HEAT],
            s[w::REAR_LEFT_HEAT],
            s[w::REAR_RIGHT_HEAT]
        ),
        (0, 0, 0, -1)
    );
    assert_eq!(s[w::SEAT_CAPS], (1 << 8) | (1 << 9) | (1 << 10) | (1 << 12));
    // 운전석 3단 열선 2단 = 7: VR 단수 명령이 먼저, BCM 8인자 프로필 요청(다른 좌석 15)이 우선 대체.
    let cmd = c.plan(Cp, ops::SET_DRIVER_HEAT, 2, 1).unwrap();
    assert_eq!(cmd.call, Call::new(M::SetFlSeatHeatVrCmdAvn, &[7]));
    assert_eq!(
        cmd.fallback,
        Some(Call::new(
            M::RequestHeatingSeatProfileCmd,
            &[3, 3, 3, 7, 15, 15, 15, 3]
        ))
    );
    assert_eq!(cmd.seat, Some((0, 7)));
    assert_eq!(cmd.readback, vec![Call::new(BCM_STATES[0], &[])]);
    // 동승석 2단 사양: 중간 단계는 거부, 3(=최고)은 8.
    assert!(c.plan(Cp, ops::SET_PASS_HEAT, 2, 1).is_err());
    let pass = c.plan(Cp, ops::SET_PASS_HEAT, 3, 1).unwrap();
    assert_eq!(pass.call, Call::new(M::SetFrSeatHeatVrCmdAvn, &[8]));
    assert_eq!(
        pass.fallback,
        Some(Call::new(
            M::RequestHeatingSeatProfileCmd,
            &[3, 3, 3, 15, 8, 15, 15, 3]
        ))
    );
    // AA 단계 순환도 같은 백엔드로 간다.
    assert_eq!(
        c.plan(Aa, ops::DRIVER_HEAT_NEXT, 0, 1).unwrap().call,
        Call::new(M::SetFlSeatHeatVrCmdAvn, &[6])
    );
    // 뒷좌석은 BCM 8인자 프로필 명령을 우선 사용한다.
    let rear = c.plan(Aa, ops::SET_REAR_LEFT_HEAT, 1, 1).unwrap();
    assert_eq!(
        rear.call,
        Call::new(
            M::RequestHeatingSeatProfileCmd,
            &[3, 3, 3, 15, 15, 6, 15, 3]
        )
    );
    assert_eq!(rear.fallback, None);
    // 쓰기 직전 USM·BCM·VR 사양과 BCM 상태를 다시 읽는다. 모두 읽기다.
    let pre = c.preflight(ops::SET_DRIVER_HEAT);
    for m in [
        OPTIONS[0],
        BCM_OPTIONS[0],
        M::GetVrSeatDrvOption,
        BCM_STATES[0],
    ] {
        assert!(pre.contains(&Call::new(m, &[])), "{m:?}");
    }
    let pre_pass = c.preflight(ops::SET_PASS_HEAT);
    assert!(pre_pass.contains(&Call::new(M::GetVrStatus, &[0x52])));
    assert!(pre.iter().all(|call| !call.method.is_write()));
    assert_eq!(
        c.event_reads(E::BcmDriverSeatHeat),
        vec![Call::new(BCM_STATES[0], &[])]
    );
    assert_eq!(c.event_reads(E::BcmSeatHeat).len(), 4);
    assert!(c.state_reads().contains(&Call::new(BCM_STATES[1], &[])));
    assert!(!c.state_reads().contains(&Call::new(STATES[1], &[])));
    assert_ne!(
        c.step_option(ops::SET_DRIVER_HEAT),
        Some(2),
        "백엔드가 바뀌면 사양 비교값도 달라야 한다"
    );
    // 단계가 되읽히면 표시값도 B-CAN 상태를 따른다.
    scalar(&mut c, BCM_STATES[0], 7);
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 2);
    assert!(c.cache.detected & (1 << 15) != 0 && c.cache.detected & (1 << 16) != 0);

    // VR 세터가 없는 펌웨어: 0x020b가 첫 명령이고, 0x020b도 없으면 0x020a로 폴백한다.
    let mut no_vr = bcan(
        without(&[M::SetFlSeatHeatVrCmdAvn, M::SetFrSeatHeatVrCmdAvn]),
        [2, 1, 0, 0],
        [2, 2, 0, 0],
        0,
    );
    let cmd = no_vr.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).unwrap();
    assert_eq!(
        (cmd.call, cmd.fallback),
        (
            Call::new(
                M::RequestHeatingSeatProfileCmd,
                &[3, 3, 3, 6, 15, 15, 15, 3]
            ),
            None
        )
    );
    let no_profile = bcan(
        without(&[
            M::SetFlSeatHeatVrCmdAvn,
            M::SetFrSeatHeatVrCmdAvn,
            M::RequestHeatingSeatProfileCmd,
        ]),
        [2, 1, 0, 0],
        [2, 2, 0, 0],
        0,
    );
    let legacy_cmd = no_profile.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).unwrap();
    assert_eq!(
        (legacy_cmd.call, legacy_cmd.fallback),
        (
            Call::new(M::RequestSeatHeaterVentInfo, &[6, -1, -1, -1]),
            None
        )
    );
    // 쓰기 수단이 전혀 없으면 시트를 열지 않는다.
    no_vr = bcan(
        without(&[
            M::SetFlSeatHeatVrCmdAvn,
            M::SetFrSeatHeatVrCmdAvn,
            M::RequestHeatingSeatProfileCmd,
            M::RequestSeatHeaterVentInfo,
        ]),
        [2, 1, 0, 0],
        [2, 2, 0, 0],
        0,
    );
    assert!(no_vr.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).is_err());
    assert_eq!(no_vr.words(1)[w::SEAT_CAPS], 0);
    assert_eq!(no_vr.caps() & ((1 << 15) | (1 << 16)), 0);
}

#[test]
fn option_zero_with_live_state_infers_front_heat_conservatively() {
    let mut c = bcan(u64::MAX, [0; 4], [2, 2, 2, 0], 0);
    assert_eq!(c.seat_backend(), Backend::BcmVr);
    let s = c.words(1);
    // 앞좌석: 꺼짐(2)만 보여도 열선 기본(2단) 사양. 뒷좌석: 열선을 직접 보기 전에는 열지 않는다.
    assert_eq!(
        (
            s[w::DRIVER_HEAT],
            s[w::PASSENGER_HEAT],
            s[w::REAR_LEFT_HEAT]
        ),
        (0, 0, -1)
    );
    assert_eq!(s[w::SEAT_CAPS], (1 << 8) | (1 << 9));
    assert_eq!(
        c.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).unwrap().call,
        Call::new(M::SetFlSeatHeatVrCmdAvn, &[6])
    );
    assert!(c.plan(Cp, ops::SET_DRIVER_HEAT, 2, 1).is_err()); // 2단 사양에는 중간 단계가 없다.
    assert_eq!(
        c.plan(Cp, ops::SET_DRIVER_HEAT, 3, 1).unwrap().call,
        Call::new(M::SetFlSeatHeatVrCmdAvn, &[8])
    );
    assert!(c.plan(Cp, ops::SET_DRIVER_VENT, 1, 1).is_err());
    assert!(c.plan(Aa, ops::SET_REAR_LEFT_HEAT, 1, 1).is_err());
    // 중간 단계 7을 한 번 보면 3단으로 올리고, 꺼진 뒤에도 브리지 세션 동안 유지한다.
    scalar(&mut c, BCM_STATES[0], 7);
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 2);
    scalar(&mut c, BCM_STATES[0], 2);
    assert_eq!(
        c.plan(Cp, ops::SET_DRIVER_HEAT, 2, 1).unwrap().call,
        Call::new(M::SetFlSeatHeatVrCmdAvn, &[7])
    );
    // 동승석 통풍 상태를 보면 통풍을 연다.
    scalar(&mut c, BCM_STATES[1], 3);
    let s = c.words(1);
    assert_eq!((s[w::PASSENGER_VENT], s[w::PASSENGER_HEAT]), (1, 0));
    assert!(s[w::SEAT_CAPS] & (1 << 1) != 0);
    // 뒷좌석 열선을 직접 관측하면 BCM 요청으로 끌 수 있다.
    scalar(&mut c, BCM_STATES[3], 6);
    assert_eq!(c.words(1)[w::REAR_RIGHT_HEAT], 1);
    assert_eq!(
        c.plan(Cp, ops::SET_REAR_RIGHT_HEAT, 1 << 8, 1)
            .unwrap()
            .call,
        Call::new(
            M::RequestHeatingSeatProfileCmd,
            &[3, 3, 3, 15, 15, 15, 2, 3]
        )
    );
    // 운전석·동승석 VR 사양(0x0805, 0x0806(0x52))이 유효하면 관측 추론보다 우선한다.
    scalar(&mut c, M::GetVrSeatDrvOption, 6);
    c.read(&Call::new(M::GetVrStatus, &[0x52]), 6);
    assert!(c.plan(Cp, ops::SET_DRIVER_VENT, 1, 1).is_ok());
    assert!(c.plan(Cp, ops::SET_PASS_VENT, (1 << 8) | 3, 1).is_ok());
    let line = c.probe_fields();
    assert!(line.contains("backend=bcm_vr usm_opt=0,0,0,0 usm_st=0,0,0,0 bcm_opt=0,0,0,0"));
    assert!(line.contains("bcm_st=2,3,2,6 vr_opt=6,6"), "{line}");
}

#[test]
fn all_zero_bcm_stub_invalid_states_and_unread_usm_never_open_bcm_writes() {
    // BCMServiceV2 같은 전부 0인 응답과 INVALID(15) 상태는 근거가 아니다.
    for states in [[0; 4], [15, 15, 0, 1]] {
        let c = bcan(u64::MAX, [0; 4], states, 0);
        assert_eq!(c.seat_backend(), Backend::Usm);
        assert_eq!(c.seat_backend_label(), "none");
        assert_eq!(c.words(1)[w::SEAT_CAPS], 0);
        assert!(c.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).is_err());
        assert!(c.probe_fields().contains("backend=none"));
    }
    // USM 사양을 아직 읽지 않았으면 B-CAN이 유효해도 BCM·VR로 쓰지 않는다.
    let mut c = datc_base(u64::MAX);
    for i in 0..4 {
        scalar(&mut c, BCM_OPTIONS[i], 6);
        scalar(&mut c, BCM_STATES[i], 2);
    }
    assert_eq!(c.seat_backend(), Backend::Usm);
    assert_eq!(c.seat_backend_label(), "none");
    assert!(c.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).is_err());
    assert!(c.probes().contains(&Call::new(BCM_OPTIONS[0], &[])));
    assert!(c.probes().contains(&Call::new(M::GetVrSeatDrvOption, &[])));
    // 차량 기본 경로는 USM이다. 개별 앞좌석은 확인된 자체 사양을 따른다.
    for (i, &option) in OPTIONS.iter().enumerate() {
        scalar(&mut c, option, if i == 2 { 1 } else { 0 });
    }
    assert_eq!(c.seat_backend(), Backend::Usm);
    for &option in &OPTIONS {
        scalar(&mut c, option, -1);
    }
    assert_eq!(c.seat_backend(), Backend::BcmVr);
    // USM 서비스 자체가 없는 펌웨어도 B-CAN 근거로 연다.
    let mut c = datc_base(u64::MAX);
    c.bridge(u64::MAX, 255 & !(1 << 2));
    for i in 0..4 {
        scalar(&mut c, BCM_OPTIONS[i], [1, 1, 0, 0][i]);
        scalar(&mut c, BCM_STATES[i], [2, 2, 0, 0][i]);
    }
    assert_eq!(c.seat_backend(), Backend::BcmVr);
}

#[test]
fn probe_fields_mark_unread_values_and_carry_the_64_bit_abi() {
    let c = datc_base(u64::MAX);
    let line = c.probe_fields();
    assert!(
        line.starts_with("abi=0xffffffffffffffff backend=none "),
        "{line}"
    );
    assert!(line.contains("usm_opt=-9,-9,-9,-9 usm_st=-1,-1,-1,-1"));
    assert!(line.contains("bcm_opt=-9,-9,-9,-9 bcm_st=-1,-1,-1,-1 vr_opt=-9,-9 caps=0x"));
    assert!(line.bytes().all(|b| b.is_ascii_graphic() || b == b' '));
}

#[test]
fn seat_report_never_mixes_usm_capability_with_bcm_state() {
    use std::time::Instant;
    let mut c = ready();
    scalar(&mut c, OPTIONS[0], 2);
    scalar(&mut c, OPTIONS[1], 6);
    scalar(&mut c, STATES[0], 0);
    scalar(&mut c, STATES[1], 8);
    scalar(&mut c, BCM_STATES[0], 2);
    let text = c.seat_report(Instant::now(), true, true);
    assert!(text.contains("seat.backend=usm\n"));
    assert!(text.contains("seat.driver.heat=3\n"));
    assert!(text.contains("seat.driver.reason=no_state\n"));
    assert!(text.contains("seat.driver.age_ms=-1\n"));
    assert!(text.contains("seat.passenger.mode=heat\n"));
    assert!(text.contains("seat.passenger.reason=ready\n"));
    assert_eq!(c.seat_raw(0), 0);
    scalar(&mut c, STATES[0], 2);
    assert!(c.seat_report(Instant::now(), true, true).contains("seat.driver.reason=ready\n"));
    c.bridge(0, 0);
    assert!(c.seat_report(Instant::now(), true, true).contains("seat.driver.age_ms=-1\n"));
}

#[test]
fn diagnostic_separates_projection_limits_and_never_certifies_inferred_equipment() {
    use std::time::Instant;
    let mut c = ready();
    let text = c.seat_report(Instant::now(), false, true);
    assert!(text.contains("seat.driver.reason=read_only\n"));
    assert!(text.contains("seat.driver.cp_reason=ready\n"));
    for i in 0..4 {
        scalar(&mut c, OPTIONS[i], 0);
        scalar(&mut c, BCM_OPTIONS[i], 0);
    }
    scalar(&mut c, M::GetVrSeatDrvOption, 0);
    scalar(&mut c, BCM_STATES[0], 2);
    scalar(&mut c, BCM_OPTIONS[1], 6);
    scalar(&mut c, BCM_STATES[1], 3);
    assert_eq!(c.seat_backend(), Backend::BcmVr);
    let before = c.words(1);
    let text = c.seat_report(Instant::now(), true, false);
    assert!(text.contains("seat.driver.source=unknown\n"));
    assert!(text.contains("seat.driver.heat=-1\n"));
    assert!(text.contains("seat.driver.vent=-1\n"));
    assert!(text.contains("seat.driver.mode=none\n"));
    assert!(text.contains("seat.driver.reason=unknown\n"));
    assert!(text.contains("seat.passenger.source=bcm\n"));
    assert!(text.contains("seat.passenger.cp_reason=read_only\n"));
    assert!(text.contains("seat.passenger.reason=ready\n"));
    assert_eq!(before, c.words(1));
    scalar(&mut c, M::GetVrSeatDrvOption, 2);
    let text = c.seat_report(Instant::now(), true, true);
    assert!(text.contains("seat.driver.source=vr\n"));
    assert!(text.contains("seat.driver.heat=3\n"));
    assert!(text.len() + 9 <= crate::climate::REPORT_MAX);
}

#[test]
fn seat_card_uses_each_rear_observation_and_respects_the_rear_lock() {
    use std::time::{Duration, Instant};
    let mut c = ready();
    scalar(&mut c, M::SupportARearLockSettings, 0);
    scalar(&mut c, OPTIONS[2], 1);
    scalar(&mut c, OPTIONS[3], 2);
    scalar(&mut c, STATES[2], 8);
    scalar(&mut c, STATES[3], 2);
    let now = Instant::now();
    let s = c.seat_report(now, true, false);
    for value in ["seat.rear_left.level=2", "seat.rear_left.mode=heat", "seat.rear_right.mode=none",
        "seat.rear_left.cp_reason=read_only", "seat.rear_right.reason=ready"] {
        assert!(s.lines().any(|l| l == value), "{value} in {s}");
    }
    assert!(c.seat_report(now + Duration::from_secs(6), true, true).contains("seat.rear_left.reason=stale"));
    scalar(&mut c, M::SupportARearLockSettings, 1);
    let locked = c.seat_report(Instant::now(), true, true);
    assert!(locked.contains("seat.rear_left.reason=rear_locked"));
    assert!(locked.contains("seat.rear_right.cp_reason=rear_locked"));
    assert!(locked.contains("seat.rear_right.level=-1"));
    assert!(locked.contains("seat.rear_left.raw=-1"));
    assert!(!locked.contains("seat.driver.reason=rear_locked"));
}
