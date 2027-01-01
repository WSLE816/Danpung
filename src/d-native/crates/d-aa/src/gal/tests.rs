use super::{energy, paths};
use energy::{Sample, FUEL, VEM};
use std::vec::Vec;

const SENSOR: &[u8] = &[
    10, 31, 8, 3, 18, 27, 10, 2, 8, 1, 10, 2, 8, 3, 10, 2, 8, 10, 10, 2, 8, 13, 10, 2, 8, 21, 16,
    128, 1, 24, 0, 32, 0,
];
fn packet(data: &[u8]) -> Vec<u8> {
    [
        b"\x00\x06\x0a\x05\x08\x16\x92\x01\x00".as_slice(),
        data,
        b"\x0a\x04\x08\x0d\x7a\x00\x10\x00",
    ]
    .concat()
}

#[test]
fn sensor_discovery_fits_the_released_space_and_only_replaces_the_stock_descriptor() {
    let original = packet(SENSOR);
    for flag in [FUEL, FUEL | VEM] {
        let extra = if flag == FUEL { 6 } else { 10 };
        let n = original.len();
        let mut msg = original.clone();
        msg.resize(n + 12, 0xfe);
        for limit in n..n + extra {
            assert_eq!(energy::advertise(&mut msg[..limit], n, flag), None);
            assert_eq!(&msg[..n], &original);
        }
        assert_eq!(energy::advertise(&mut msg, n, flag), Some(n + extra));
        let mut expected = SENSOR.to_vec();
        expected[1] += extra as u8;
        expected[5] += extra as u8;
        expected.truncate(expected.len() - 4);
        expected.extend_from_slice(&[10, 2, 8, 6]);
        if flag & VEM != 0 {
            expected.extend_from_slice(&[10, 2, 8, 23]);
        }
        expected.extend_from_slice(&[24, 10, 32, 4, 32, 1]);
        assert_eq!(&msg[..n + extra], packet(&expected));
        assert!(msg[n + extra..].iter().all(|b| *b == 0xfe));
        assert_eq!(energy::advertise(&mut msg, n + extra, flag), None);
    }
    for part in [
        SENSOR[..32].to_vec(),
        [SENSOR, SENSOR].concat(),
        [SENSOR, &[0x0a, 2, 8, 13]].concat(),
        [SENSOR, &[0x0a, 4, 8, 5, 18, 0]].concat(),
        [SENSOR, &[0]].concat(),
    ] {
        let mut msg = packet(&part);
        let n = msg.len();
        msg.resize(n + 40, 1);
        let old = msg.clone();
        assert_eq!(energy::advertise(&mut msg, n, 3), None);
        assert_eq!(msg, old);
    }
}

#[test]
fn fuel_and_energy_use_the_actual_sensor_batch_fields_and_units() {
    let ev = Sample::read(75.5f32.to_bits() as i32, 321, 38700, 400).unwrap();
    assert_eq!(ev.summary(401, 38700), [75500, 321000, 77400, 58437, 50]);
    assert_eq!(ev.mask(399), 0);
    assert_eq!(ev.mask(6400), 3);
    assert_eq!(ev.mask(6401), 0);
    let mut buf = [0u8; 72];
    let batch = ev.batch(410, 3, &mut buf).unwrap();
    assert_eq!(
        batch,
        &[
            0x80, 3, 0x32, 6, 8, 76, 16, 0xe8, 0xcb, 0x13, 0xba, 1, 14, 10, 12, 26, 4, 8, 0xc5,
            0xc8, 3, 34, 4, 8, 0xd8, 0xdc, 4
        ]
    );
    assert!(ev.batch(410, 3, &mut [0u8; 20]).is_none());
    for f in [f32::NAN, f32::INFINITY, -0.1, 100.1] {
        assert!(Sample::read(f.to_bits() as i32, 321, 38700, 0).is_none());
    }
    for raw in [0, 499, 100_001, i32::MAX] {
        let bad = Sample::read(100.0f32.to_bits() as i32, -1, raw, 0).unwrap();
        assert_eq!(bad.mask(0), 1);
        assert_eq!(
            bad.batch(1, 1, &mut buf),
            Some(&[0x80, 3, 50, 2, 8, 100][..])
        );
        assert!(bad.batch(1, 2, &mut buf).is_none());
    }
    for cap in [500, 38700, 42000, 100000] {
        for i in 0..=1000 {
            let x = Sample::read((i as f32 / 10.0).to_bits() as i32, 0, cap, 0).unwrap();
            assert_eq!(x.summary(1, -1)[3], (i * cap * 2 + 500) / 1000);
        }
    }
    for raw in [&[8, 23, 16, 0][..], &[16, 3, 8, 23]] {
        assert_eq!(energy::request(raw), Some(VEM))
    }
    for raw in [
        &[8, 3, 16, 3][..],
        &[8, 10, 16, 0],
        &[8, 6, 8, 23],
        &[8, 23, 16, 128],
        &[0],
        &[],
    ] {
        assert_eq!(energy::request(raw), None);
    }
}

#[test]
fn forecast_wrapped_distances_auth_and_future_route_are_separate() {
    let body = &[
        10, 6, 8, 120, 16, 88, 32, 23, 18, 2, 8, 45, 24, 2, 34, 4, 8, 70, 16, 50, 42, 4, 18, 2, 24,
        30, 50, 5, 10, 3, 65, 66, 67,
    ];
    let packet = [&[10, body.len() as u8][..], body].concat();
    let f = paths::forecast(&packet).unwrap();
    assert_eq!(f.next, [120, 88, 23]);
    assert_eq!(f.empty, [45, -1, -1]);
    assert_eq!(f.charge, [70, 50, -1]);
    assert_eq!([f.quality, f.stops, f.chargers], [2, 1, 1]);
    for end in 0..packet.len() {
        assert_eq!(paths::forecast(&packet[..end]), None);
    }
    for invalid in [
        &[10, 2, 24, 3][..],
        &[10, 4, 24, 1, 24, 0],
        &[10, 4, 50, 2, 10, 0],
        &[10, 2, 8, 4],
        &[10, 4, 10, 2, 32, 128],
    ] {
        assert_eq!(paths::forecast(invalid), None);
    }
    let route = &[
        10, 1, 88, 16, 7, 26, 22, 34, 11, 34, 2, 8, 6, 34, 2, 8, 7, 50, 1, 0, 34, 7, 34, 5, 8, 8,
        18, 1, 80,
    ];
    assert_eq!(paths::route(route), None);
    let route = &[
        10, 1, 88, 16, 7, 26, 23, 34, 12, 34, 2, 8, 6, 34, 2, 8, 7, 50, 2, 16, 1, 34, 7, 34, 5, 8,
        8, 18, 1, 80,
    ];
    let info = paths::route(route).unwrap();
    assert_eq!([info.legs, info.steps, info.destinations], [2, 3, 1]);
    for end in 0..route.len() {
        assert_eq!(paths::route(&route[..end]), None);
    }
    assert_eq!(paths::route(&[26, 3, 34, 1, 0]), None);
    assert_eq!(paths::route(&[26, 2, 34, 0, 26, 0]), None);
}

#[test]
fn leased_subscriptions_expire_and_are_not_inherited() {
    let mut state = super::Link::new(10, true);
    let mut msg = packet(SENSOR);
    let n = msg.len();
    msg.resize(n + 13, 0);
    assert_eq!(state.offer(&mut msg, n, 100), n);
    assert_eq!(state.schedule(101, true) & 1, 1);
    state.sample = Sample::read(78f32.to_bits() as i32, 420, 38700, 101).unwrap();
    let mut buf = [0u8; 64];
    assert!(state.send(101, Some(VEM), &mut buf).is_none());
    assert_eq!(state.offer(&mut msg, n, 102), n + 10);
    assert!(state.send(103, None, &mut buf).is_none());
    assert!(state
        .send(104, Some(FUEL), &mut buf)
        .unwrap()
        .starts_with(&[128, 3, 50]));
    state.complete(super::QUEUED);
    assert!(state
        .send(104, Some(VEM), &mut buf)
        .unwrap()
        .starts_with(&[128, 3, 186, 1]));
    state.complete(super::QUEUED);
    assert_eq!(state.wanted, 3);
    assert!(state.send(2104, None, &mut buf).is_none());
    state.sample = Sample::read(77f32.to_bits() as i32, 417, 38700, 2105).unwrap();
    assert!(state.send(2105, None, &mut buf).is_some());
    assert!(state.send(8106, Some(VEM), &mut buf).is_none());
    assert_eq!(state.schedule(9000, false) & 1, 0);
    assert_eq!(state.offered | state.wanted, 0);
    assert!(!state.sample.fresh(9000));
    let mut inp = [0; 35];
    super::reset(false);
    inp[..4].copy_from_slice(&[1, 1, 1, 0]);
    assert_eq!(super::bridge(219, &mut inp, 0, 17), Some(1));
    inp[..3].copy_from_slice(&[55f32.to_bits() as i32, 317, 38700]);
    assert_eq!(super::bridge(220, &mut inp, 17, 18), Some(1));
    inp[0] = 5f32.to_bits() as i32;
    assert_eq!(
        super::bridge(220, &mut inp, 17, 18),
        Some(0),
        "read receipt used twice"
    );
    super::reset(true);
    super::navigation(0x8008, &[10, 6, 10, 4, 16, 88, 32, 55], 1);
    assert_eq!(super::bridge(221, &mut inp, 0, 19), Some(1));
    assert_eq!(inp[4..8], [55000, 317000, 77400, 42570]);
    assert_eq!(inp[8], 1);
    assert_eq!(inp[12..15], [88, 55, 0]);
    super::reset(true);
    super::navigation(0x8008, &[10, 2, 24, 1], 0);
    assert_eq!(super::bridge(221, &mut inp, 0, 22), Some(0));
    assert_eq!(super::bridge(220, &mut inp, 17, 23), Some(0));
    super::navigation(0x8009, &[26, 2, 34, 0], 0);
    assert_eq!(super::bridge(221, &mut inp, 0, 23), Some(1));
    assert_eq!(inp[4..8], [-1; 4]);
    assert_eq!(inp[8], 0);
    assert_eq!(inp[24], 1);
    assert_eq!(super::bridge(223, &mut inp, 0, 24), Some(1));
    super::navigation(0x8009, &[26, 2, 34, 0], 0);
    assert_eq!(super::bridge(221, &mut inp, 0, 25), Some(0));
    // A read begun during initial setup may legitimately finish just
    // after the same receiver upgrades. A replacement, even with the same
    // permission and timestamp, cannot consume that read.
    let start = |at| {
        let mut row = [0; 38];
        row[..3].fill(1);
        assert_eq!(super::bridge(219, &mut row, 0, at).map(|v| v & 1), Some(1));
        row[..3].copy_from_slice(&[54f32.to_bits() as i32, 196, 36300]);
        row
    };
    super::reset(false);
    let mut previous = start(200);
    super::reset(true);
    assert_eq!(super::bridge(220, &mut previous, 200, 1200), Some(1));
    assert_eq!(super::bridge(221, &mut previous, 0, 1200), Some(1));
    assert_eq!(&previous[4..8], &[54000, 196000, 72600, 39204]);
    let mut old = start(2200);
    super::reset(true);
    let mut fresh = start(2200);
    assert_ne!(old[27], fresh[27]);
    assert_eq!(super::bridge(220, &mut old, 2200, 2201), Some(0));
    assert_eq!(super::bridge(220, &mut fresh, 2200, 3201), None);
    assert_eq!(super::with(|l| l.sample), Some(Sample::NONE));
    let mut current = start(4200);
    current[1] = -1;
    assert_eq!(super::bridge(220, &mut current, 4200, 4222), Some(1));
    assert_eq!(super::bridge(221, &mut current, 0, 4222), Some(1));
    assert_eq!(&current[4..8], &[54000, -1, 72600, 39204]);
    let mut changed = start(6250);
    changed[0] = 53f32.to_bits() as i32;
    assert_eq!(super::bridge(220, &mut changed, 6250, 6251), Some(1));
    assert_eq!(super::bridge(221, &mut changed, 0, 6251), Some(1));
    assert_eq!((changed[3], changed[4], changed[37]), (0, 53000, -1));
    let mut invalid = start(8260);
    invalid[0] = (-1f32).to_bits() as i32;
    assert_eq!(super::bridge(220, &mut invalid, 8260, 8262), Some(1));
    assert_eq!(super::with(|l| l.sample), Some(Sample::NONE));
    // Same global receiver fixture. A queue reentry must not send a second batch.
    super::reset(true);
    let report = || super::with(|l| (l.sent_n, l.wanted, l.refused, l.missed)).unwrap();
    super::with(|l| {
        assert!(l.authorize(44));
        l.offered = FUEL | VEM;
        l.sample = Sample::read(55f32.to_bits() as i32, 317, 38700, 33).unwrap();
    })
    .unwrap();
    let mut count = 0;
    let active = |stamp| stamp == 44;
    assert_eq!(
        super::transmit(33, Some(VEM), active, |b| {
            assert_eq!(b, &[128, 2, 8, 0]);
            count += 1;
            -5
        }),
        0
    );
    assert_eq!(count, 1);
    assert_eq!(report(), (0, 0, 1, 0));
    assert_eq!(
        super::transmit(34, Some(VEM), active, |b| {
            assert_eq!(report(), (0, 0, 1, 0));
            assert_eq!(super::transmit(34, None, active, |_| panic!()), 0);
            if b[1] == 2 {
                0
            } else {
                -5
            }
        }),
        1
    );
    assert_eq!(report(), (0, VEM, 1, 1));
    assert_eq!(super::transmit(2033, None, active, |_| panic!()), 0);
    assert_eq!(
        super::transmit(2034, None, active, |b| {
            assert_eq!(&b[..4], &[128, 3, 186, 1]);
            0
        }),
        0
    );
    assert_eq!(report(), (1, VEM, 1, 1));
    assert_eq!(super::transmit(4035, None, active, |_| panic!()), 0);
    super::with(|l| assert!(l.authorize(46))).unwrap();
    assert_eq!(report(), (0, 0, 0, 0));
    assert_eq!(super::transmit(4036, Some(VEM), |_| true, |_| panic!()), 0);
    super::with(|l| {
        l.offered = FUEL;
        l.sample = Sample::read(55f32.to_bits() as i32, 317, 38700, 4036).unwrap();
    })
    .unwrap();
    assert_eq!(
        super::transmit(
            4037,
            Some(FUEL),
            |_| true,
            |b| {
                assert_eq!(b[1], 2);
                super::reset(true);
                0
            }
        ),
        1
    );
    assert_eq!(report(), (0, 0, 0, 0));

    // Use this single global fixture for callbacks that re-enter discovery.
    let announce = || {
        let mut sdp = packet(SENSOR);
        let n = sdp.len();
        sdp.resize(n.saturating_add(10), 0);
        assert_eq!(super::discover(74, &mut sdp, n, 80), n.saturating_add(10));
    };
    let fresh = || {
        super::reset(true);
        super::with(|l| {
            l.authorize(74);
            l.sample = Sample::read(54f32.to_bits() as i32, 196, 36300, 80).unwrap_or(Sample::NONE);
        });
        announce();
    };
    // If a reader already owns the link, discovery has to forward the
    // unmodified OEM declaration. The old extension must stay retired.
    fresh();
    let mut sdp = packet(SENSOR);
    let n = sdp.len();
    sdp.resize(n.saturating_add(10), 0);
    let original = sdp.clone();
    assert_eq!(
        super::with(|_| super::discover(74, &mut sdp, n, 80)),
        Some(n)
    );
    assert_eq!(sdp, original);
    let mut stale = false;
    super::transmit(
        81,
        None,
        |_| true,
        |_| {
            stale = true;
            0
        },
    );
    assert!(!stale, "sent an old offer after the OEM-only declaration");
    assert_eq!(
        super::with(|l| (l.offered, l.wanted, l.legacy)),
        Some((0, 0, 0))
    );
    announce();
    assert_eq!(super::with(|l| l.offered), Some(FUEL | VEM));
    fresh();
    let mut writes = 0u32;
    for at in [80, 81, 2080, 5000] {
        assert_eq!(
            super::transmit(
                at,
                None,
                |_| true,
                |_| {
                    writes = writes.saturating_add(1);
                    if writes == 1 {
                        announce();
                    }
                    0
                }
            ),
            0
        );
    }
    assert_eq!(
        writes, 1,
        "duplicate initial batch after repeated discovery"
    );
    assert_eq!(report(), (1, 0, 0, 0));
    assert_eq!(
        super::with(|l| (l.seed, l.published, l.last.sent_level())),
        Some((FUEL | VEM, 0, 54_000))
    );
    fresh();
    let mut packets = 0u32;
    assert_eq!(
        super::transmit(
            80,
            Some(VEM),
            |_| true,
            |_| {
                packets = packets.saturating_add(1);
                if packets == 1 {
                    announce();
                }
                0
            }
        ),
        1
    );
    assert_eq!(packets, 1, "old batch followed an ACK into another offer");
    assert_eq!(report(), (0, 0, 0, 1));
    fresh();
    let mut count = 0u32;
    assert_eq!(
        super::transmit(
            80,
            Some(FUEL),
            |_| true,
            |_| {
                count = count.saturating_add(1);
                if count == 2 {
                    announce();
                }
                0
            }
        ),
        1
    );
    assert_eq!(count, 2);
    assert_eq!(report(), (1, 0, 0, 0));
    assert_eq!(super::with(|l| (l.seed, l.published)), Some((0, 0)));
    // A fresh request after rediscovery can establish a new subscription.
    assert_eq!(super::transmit(81, Some(VEM), |_| true, |_| 0), 1);
    assert_eq!(report(), (2, VEM, 0, 0));
    fresh();
    // A refused local enqueue is still retryable just once after 2 s.
    assert_eq!(
        super::transmit(
            80,
            None,
            |_| true,
            |_| {
                announce();
                -5
            }
        ),
        0
    );
    assert_eq!(report(), (0, 0, 0, 1));
    let mut retries = 0u32;
    for at in [81, 2079, 2080, 2081, 4080] {
        super::transmit(
            at,
            None,
            |_| true,
            |_| {
                assert_eq!(at, 2080);
                retries = retries.saturating_add(1);
                announce();
                0
            },
        );
    }
    assert_eq!(retries, 1);
    assert_eq!(report(), (1, 0, 0, 1));
    fresh();
    assert_eq!(
        super::transmit(
            80,
            None,
            |_| true,
            |_| {
                super::with(|l| l.authorize(0));
                0
            }
        ),
        0
    );
    assert_eq!(report(), (0, 0, 0, 0));
    super::reset(false);
}

#[test]
fn encoding_request_does_not_confirm_queue_admission() {
    let mut link = super::Link::new(7, true);
    link.offered = VEM | FUEL;
    link.sample = Sample::read(42f32.to_bits() as i32, 212, 38700, 52).unwrap();
    let mut buf = [0u8; 64];
    // No owner has accepted either packet. A missing channel returns -5.
    assert!(link.send(53, Some(VEM), &mut buf).is_some());
    assert_eq!((link.sent_n, link.sent, link.wanted), (0, -1, 0));
}

#[test]
fn a_separate_request_does_not_mask_changes_to_another_subscription() {
    let mut link = super::Link::new(1, true);
    link.offered = FUEL | VEM;
    let mut bytes = [0; 64];
    for (at, kind) in [(1000, VEM), (1000, FUEL), (1001, FUEL)] {
        link.sample = Sample::read(55f32.to_bits() as i32, 317, 38700 + at as i32, at).unwrap();
        link.send(at, Some(kind), &mut bytes).unwrap();
        link.complete(super::QUEUED);
    }
    assert!(link.send(3000, None, &mut bytes).is_none());
    let both = link.send(3001, None, &mut bytes).unwrap();
    assert_eq!(&both[..7], &[128, 3, 50, 6, 8, 55, 16]);
    assert_eq!(&both[10..12], &[186, 1]);
    link.complete(super::QUEUED);
    assert!(link.send(5001, None, &mut bytes).is_none());
    // A changed permission after the ACK blocks the actual sensor values.
    let mut calls = 0;
    let mut ok = true;
    assert_eq!(
        super::enqueue(
            true,
            &mut bytes,
            || core::mem::replace(&mut ok, false),
            |b| {
                assert_eq!(b[1], 2);
                calls += 1;
                0
            }
        ),
        (1, super::RETRY)
    );
    assert_eq!(calls, 1);
}

#[test]
fn initial_energy_is_one_current_sample_not_a_subscription() -> Result<(), &'static str> {
    let mut l = super::Link::new(3, true);
    let mut buf = [0; 64];
    let mut sdp = packet(SENSOR);
    let n = sdp.len();
    sdp.resize(n + 10, 0);
    l.authorize(41);
    l.sample =
        Sample::read(54f32.to_bits() as i32, 196, 36300, 30).ok_or("valid sensor fixture")?;
    assert!(l.send(30, None, &mut buf).is_none());
    assert_eq!(l.offer(&mut sdp, n, 31), n + 10);
    assert_eq!(
        l.send(32, None, &mut buf)
            .ok_or("open OEM sensor channel")?,
        &[
            0x80, 3, 0x32, 6, 8, 54, 16, 0xa0, 0xfb, 11, 0xba, 1, 14, 10, 12, 26, 4, 8, 0xa4, 0xb2,
            2, 34, 4, 8, 0x98, 0xb7, 4
        ]
    );
    l.complete(super::QUEUED);
    assert_eq!((l.sent_n, l.wanted), (1, 0));
    for i in [33, 6001, 31_000, 730_000] {
        l.sample =
            Sample::read(53f32.to_bits() as i32, 190, 36300, i).ok_or("valid sensor fixture")?;
        assert!(l.send(i, None, &mut buf).is_none());
    }
    // Later requests retain normal request/response and heartbeat behavior.
    assert_eq!(
        l.send(730_000, Some(FUEL), &mut buf).and_then(|p| p.get(5)),
        Some(&53)
    );
    l.complete(super::QUEUED);
    l.sample =
        Sample::read(52f32.to_bits() as i32, 190, 36300, 732_000).ok_or("valid sensor fixture")?;
    assert_eq!(l.send(732_000, None, &mut buf).map(<[u8]>::len), Some(10));
    l.complete(super::QUEUED);
    assert_eq!((l.sent_n, l.wanted), (3, FUEL));
    l.authorize(42);
    assert!(l.send(733_000, None, &mut buf).is_none());
    Ok(())
}

#[test]
fn startup_needs_a_real_channel_consent_and_a_fresh_sample() -> Result<(), &'static str> {
    let mut l = super::Link::new(1, true);
    let mut out = [0; 64];
    let mut log = [0; 35];
    let mut extra = [0; 3];
    for bytes in [
        [8u8, 13].as_slice(),
        &[8, 6, 16, 0],
        &[8, 13, 16, 0, 8, 13],
        &[8, 13, 16, 255],
        &[],
    ] {
        assert!(energy::ordinary(bytes).is_none());
    }
    l.authorize(77);
    assert!(!l.legacy_ready(13));
    l.offered = FUEL | VEM;
    l.sample =
        Sample::read(54f32.to_bits() as i32, 196, 36300, 30).ok_or("valid sensor fixture")?;
    for (i, k) in [13, 13, 10, 3, 1].into_iter().enumerate() {
        let kind = energy::ordinary(&[8, k, 16, if k == 3 { 3 } else { 0 }])
            .ok_or("valid sensor fixture")?;
        assert_eq!(l.legacy_ready(kind), i >= 2);
    }
    assert!(l.send(6031, None, &mut out).is_none());
    l.sample =
        Sample::read(54f32.to_bits() as i32, 196, 36300, 6040).ok_or("valid sensor fixture")?;
    assert!(l.send(6041, None, &mut out).is_some());
    l.complete(super::RETRY);
    assert!(l.send(8040, None, &mut out).is_none());
    assert!(l.send(8041, None, &mut out).is_some());
    l.complete(super::RETRY);
    assert!(l.send(10041, None, &mut out).is_none());
    assert_eq!(l.journal(&mut log, &mut extra, 10041), Some(1));
    assert_eq!(
        (log[1], log[2], log[3], log[28], extra),
        (3, 0, 0, 2, [0, 1, -1])
    );
    l.authorize(0);
    assert!(!l.legacy_ready(10));
    assert!(l.send(10042, None, &mut out).is_none());
    assert_eq!(l.journal(&mut log, &mut extra, 10043), Some(1));
    assert_eq!((log[1], log[4], log[28], extra), (0, -1, 0, [0, 0, -1]));
    Ok(())
}
