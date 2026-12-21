// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use d_climate_wire::CallerRole::{Aa, Cp};
use std::time::Instant;

fn split() -> ClimateStateCore {
    let mut c = datc_base(0x1fff_ffff_ffff);
    for i in 0..4 {
        scalar(&mut c, OPTIONS[i], [-1, -1, 1, 1][i]);
        scalar(&mut c, STATES[i], -1);
        scalar(&mut c, BCM_OPTIONS[i], [6, 6, 1, 1][i]);
        scalar(&mut c, BCM_STATES[i], [7, 2, 2, 2][i]);
    }
    scalar(&mut c, M::GetVrSeatDrvOption, 6);
    c
}

#[test]
fn front_bcm_and_rear_usm_are_independent_on_both_clients() {
    let mut c = split();
    let w = c.words(1);
    assert_eq!(&w[w::DRIVER_HEAT..=w::REAR_RIGHT_HEAT], &[2, 0, -1, -1]);
    assert_eq!(&w[w::DRIVER_VENT..=w::PASSENGER_VENT], &[0, 0]);
    assert_eq!(w[w::SEAT_CAPS] & 0x3333, 0x3333);
    assert_eq!(c.seat_raw(0), 7);
    assert_eq!(c.seat_raw(1), 2);
    assert_eq!(c.seat_backend_label(), "mixed");
    assert!(c
        .probe_fields()
        .contains("seat_routes=bcm_vr,bcm_vr,usm,usm"));
    let report = c.seat_report(Instant::now(), true, true);
    for expected in [
        "seat.backend=mixed",
        "seat.driver.source=bcm",
        "seat.passenger.source=bcm",
        "seat.driver.mode=heat",
        "seat.driver.level=2",
        "seat.passenger.mode=none",
        "seat.driver.reason=ready",
        "seat.passenger.cp_reason=ready",
    ] {
        assert!(report.contains(expected), "missing {expected} in {report}");
    }
    scalar(&mut c, STATES[2], 2);
    scalar(&mut c, STATES[3], 6);
    assert_eq!(&c.words(1)[w::REAR_LEFT_HEAT..=w::REAR_RIGHT_HEAT], &[0, 1]);
    for client in [Aa, Cp] {
        let driver = c.plan(client, ops::SET_DRIVER_HEAT, 2 << 8, 1).unwrap();
        assert_eq!(driver.call, Call::new(M::SetFlSeatHeatVrCmdAvn, &[2]));
        assert_eq!(driver.readback, vec![Call::new(BCM_STATES[0], &[])]);
        assert_eq!(
            driver.fallback,
            Some(Call::new(
                M::RequestHeatingSeatProfileCmd,
                &[3, 3, 3, 2, 15, 15, 15, 3]
            ))
        );
        let passenger = c.plan(client, ops::SET_PASS_HEAT, 2, 1).unwrap();
        assert_eq!(passenger.call, Call::new(M::SetFrSeatHeatVrCmdAvn, &[7]));
        assert_eq!(passenger.readback, vec![Call::new(BCM_STATES[1], &[])]);
        let vent = c.plan(client, ops::SET_PASS_VENT, 3, 1).unwrap();
        assert_eq!(vent.call, Call::new(M::SetFrSeatHeatVrCmdAvn, &[5]));
        assert!(c.plan(client, ops::SET_DRIVER_HEAT, 3, 1).is_err());
        assert!(c.plan(client, ops::SET_PASS_HEAT, 2, 0).is_err());
        let rear = c.plan(client, ops::SET_REAR_LEFT_HEAT, 1, 1).unwrap();
        assert_eq!(rear.call, Call::new(SETTERS[2], &[6]));
        assert_eq!(rear.readback, vec![Call::new(STATES[2], &[])]);
        assert_eq!(rear.fallback, None);
    }
    assert_eq!(
        c.event_reads(E::BcmDriverSeatHeat),
        vec![Call::new(BCM_STATES[0], &[])]
    );
    assert_eq!(
        c.event_reads(E::BcmPassengerSeatHeat),
        vec![Call::new(BCM_STATES[1], &[])]
    );
    assert_eq!(
        c.event_reads(E::BcmSeatHeat),
        [BCM_STATES[0], BCM_STATES[1], STATES[2], STATES[3]].map(|m| Call::new(m, &[]))
    );
    let pre = c.preflight(ops::SET_PASS_HEAT);
    for m in [OPTIONS[1], BCM_OPTIONS[1], BCM_STATES[1]] {
        assert!(pre.contains(&Call::new(m, &[])));
    }
    assert!(!pre
        .iter()
        .any(|c| c.method == STATES[1] || c.method == M::GetVrStatus));
    let reads = c.state_reads();
    assert!(!reads
        .iter()
        .any(|c| c.method == STATES[0] || c.method == STATES[1]));
    assert!([BCM_STATES[0], BCM_STATES[1], STATES[2], STATES[3]]
        .iter()
        .all(|m| reads.contains(&Call::new(*m, &[]))));
    scalar(&mut c, BCM_STATES[0], 6);
    scalar(&mut c, BCM_STATES[1], 4);
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 1);
    assert_eq!(c.words(1)[w::PASSENGER_VENT], 2);
    scalar(&mut c, M::SupportARearLockSettings, 1);
    assert!(c.plan(Aa, ops::SET_REAR_LEFT_HEAT, 1, 1).is_err());
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 1);
}

#[test]
fn a_missing_or_disagreeing_measurement_cannot_borrow_another_seats_route() {
    let mut c = split();
    scalar(&mut c, BCM_OPTIONS[1], 0);
    assert_eq!(c.words(1)[w::PASSENGER_HEAT], -1);
    assert!(c.plan(Aa, ops::SET_PASS_HEAT, 1, 1).is_err());
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 2);
    for invalid in [0, 1, 15, -1] {
        scalar(&mut c, BCM_STATES[0], invalid);
        assert_eq!(c.words(1)[w::DRIVER_HEAT], -1);
        assert!(c.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).is_err());
    }
    scalar(&mut c, BCM_STATES[0], 2);
    let before = c.step_option(ops::SET_DRIVER_HEAT);
    scalar(&mut c, OPTIONS[0], 6);
    assert_ne!(c.step_option(ops::SET_DRIVER_HEAT), before);
    assert!(c.plan(Aa, ops::SET_DRIVER_HEAT, 1, 1).is_err());
    scalar(&mut c, STATES[0], 8);
    let restored = c.plan(Aa, ops::SET_DRIVER_HEAT, 3 << 8, 1).unwrap();
    assert_eq!(restored.call, Call::new(SETTERS[0], &[2]));
    assert_eq!(restored.fallback, None);
    assert_eq!(c.words(1)[w::DRIVER_HEAT], 3);
    assert_eq!(c.seat_backend_label(), "usm");
    c.bridge(u64::MAX, 255);
    assert_eq!(c.seat_backend_label(), "none");
    assert_eq!(c.words(1)[w::DRIVER_HEAT], -1);
    assert!(c.plan(Cp, ops::SET_DRIVER_HEAT, 1, 1).is_err());
}

#[test]
fn late_front_probe_recovers_without_changing_a_working_rear_or_usm_front() {
    let mut c = datc_base(u64::MAX);
    scalar(&mut c, OPTIONS[2], 1);
    scalar(&mut c, STATES[2], 6);
    scalar(&mut c, OPTIONS[0], 6);
    scalar(&mut c, STATES[0], 7);
    scalar(&mut c, OPTIONS[1], -1);
    let wake = c.event_reads(E::BcmPassengerSeatHeat);
    for m in [BCM_OPTIONS[1], BCM_STATES[1]] {
        assert!(wake.contains(&Call::new(m, &[])));
        assert!(!c
            .event_reads(E::BcmDriverSeatHeat)
            .contains(&Call::new(m, &[])));
        assert!(!c.event_reads(E::DatcFan).contains(&Call::new(m, &[])));
    }
    let probes = c.probes();
    assert!(probes.contains(&Call::new(BCM_OPTIONS[1], &[])));
    assert!(probes.contains(&Call::new(BCM_STATES[1], &[])));
    assert!(!probes.contains(&Call::new(BCM_OPTIONS[0], &[])));
    assert!(!probes.contains(&Call::new(BCM_STATES[2], &[])));
    scalar(&mut c, BCM_OPTIONS[1], 6);
    scalar(&mut c, BCM_STATES[1], 2);
    scalar(&mut c, BCM_STATES[0], 8);
    assert_eq!(&c.words(1)[w::DRIVER_HEAT..=w::REAR_LEFT_HEAT], &[2, 0, 1]);
    let report = c.seat_report(Instant::now(), true, true);
    assert!(report.contains("seat.driver.source=usm"));
    assert!(report.contains("seat.passenger.source=bcm"));
    let mut missing = split();
    missing.abi = without(&[BCM_STATES[1]]);
    assert_eq!(missing.words(1)[w::PASSENGER_HEAT], -1);
    missing.abi = without(&[
        M::SetFlSeatHeatVrCmdAvn,
        M::RequestHeatingSeatProfileCmd,
        M::RequestSeatHeaterVentInfo,
    ]);
    assert!(missing
        .plan(Aa, ops::SET_DRIVER_HEAT, (2 << 8) | 1, 1)
        .is_err());
    assert_eq!(missing.caps() & ((1 << 15) | (1 << 20)), 0);
}
