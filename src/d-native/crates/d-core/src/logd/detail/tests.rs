// SPDX-License-Identifier: GPL-3.0-or-later
use super::super::glob::replace_all;
use super::*;

#[test]
fn ev_selection_is_not_copied_to_driving_logs() {
    use crate::logd::BasicFilter;
    let dir = std::env::temp_dir().join(format!("dcore-ev-private-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
    let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
    for body in [
        "NaviConfig: sendNearChargingStation name: evcanary",
        "NaviConfig: NearGasStation addr = evcanary",
        "CarPlayService: [ CarPlayService ] requestUI() : maps:?q=evcanary",
        "CarPlayService: [ CarPlayService ] requestUI() : maps://?q=evcanary",
        "TccCarPlay: requestUI maps:?q=evcanary",
        "TccCarPlay: [TccCarPlay] TccCarPlay_RequestUI() : url(https://maps.apple.com/directions?destination=evcanary&mode=driving)",
        "CarPlayService: [ CarPlayService ] requestUI() : HTTPS://MAPS.APPLE.COM/directions?destination=evcanary",
        "TccCarPlay: /directions?destination=evcanary",
        "CarPlayService: requestUI nmap://search?query=evcanary&appname=kr.danpung.manager",
        "TccCarPlay: [TccCarPlay] TccCarPlay_RequestUI() : url(KAKAOMAP://search?q=evcanary)",
        "TccCarPlay: requestUI comgooglemaps://?daddr=evcanary&directionsmode=driving",
        "TccCarPlay: /search?query=evcanary",
        "TccCarPlay: /search?q=evcanary",
        "TccCarPlay: ?daddr=evcanary",
        "AAProjection: geo:0,0?q=evcanary",
        "DanpungClimate: lab_station=657663616e617279",
    ] {
        let row = format!("01-31 12:34:56.001 19 22 I {body}");
        basic.feed_line(row.as_bytes()).unwrap();
        detail.feed_line(row.as_bytes()).unwrap();
        for file in ["events.txt", "navlog.txt", "detail.txt"] {
            let exported = export_line(file, row.as_bytes());
            assert!(!has(&exported, b"evcanary") && !has(&exported, b"657663616e617279"));
        }
    }
    assert_eq!(basic.finish(None), 0);
    assert_eq!(detail.finish(None), 0);
    for entry in fs::read_dir(&dir).unwrap() {
        let file = entry.unwrap().path();
        if file.is_file() {
            let data = fs::read(&file).unwrap();
            let rows = String::from_utf8_lossy(&data);
            assert!(!rows.contains("evcanary") && !rows.contains("657663616e617279"), "{file:?}");
        }
    }
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn full_row_scans_match_the_original_at_every_boundary() {
    let verify = |s: &[u8]| {
        assert_eq!(contains_hex_pairs(s, 6), any_at(s, d6_at));
        assert_eq!(contains_hex_pairs(s, 8), any_at(s, d8_at));
        assert_eq!(contains_dump(s), any_at(s, dump_at));
        assert_eq!(contains_long_token(s), any_at(s, b64_at));
    };
    let samples: &[&[u8]] = &[
        b"aa BB 1C 2d ee F0 00 ff ",
        b" 0EFA:  AB ",
        b"K7/3+I2a0ZK7/3+I2a0ZK7/3+I2a0ZK7/3+I2a0Z",
    ];
    for &sample in samples {
        for left in [b"".as_slice(), b"X", b"1a", b"\x80\n", &[b'-'; 509]] {
            for cut in 0..=sample.len() {
                let mut row = cat(&[left, &sample[..cut], b"\xff"]);
                verify(&row);
                for index in left.len()..row.len() {
                    let old = row[index];
                    for byte in [b'*', b' ', b'0', b'f', b'Z', b'+', 0, 255] {
                        row[index] = byte;
                        verify(&row);
                    }
                    row[index] = old;
                }
            }
        }
    }
}

#[test]
fn pattern_shortcuts_have_a_required_literal_in_every_rule() {
    assert!(NAVK.iter().all(|pat| has(pat, b"CarPlay")));
    // The prefilter must occur within a literal token. A match spanning
    // a glob or a character class provides no proof for a real line.
    assert!(ALT.iter().all(|pat| pat
        .split(|c| matches!(c, b'*' | b'[' | b']'))
        .any(|part| ALT_LITERALS_INDEX.occurs_in(part))));
    assert_eq!(SECRET_KEYS.len(), SECRET_P.len());
    for (lead, pat) in SECRET_KEYS.iter().zip(SECRET_P.iter()) {
        assert_eq!(
            pat.strip_prefix(b"*")
                .and_then(|s| s.strip_prefix(*lead))
                .and_then(|s| s.first()),
            Some(&b'[')
        );
    }
}

#[test]
fn name_prefilter_preserves_all_legacy_groups_including_secondary_leads() {
    let verify = |raw: &[u8]| {
        let mut full = raw.to_vec();
        let mut masker = Masker::default();
        let accepted = masker.mask_names(&mut full);
        if !accepted || full != raw || masker.nhits != 0 {
            assert!(possible_name_cut(raw), "{raw:?}");
        }
    };
    for (pat, group) in NAME_TAGS {
        let tag = pat.strip_prefix(b"*").unwrap().strip_suffix(b"*").unwrap();
        assert!(tag.iter().all(|c| !b"[]*?\\(".contains(c)));
        assert!(NAMEK_INDEX.occurs_in(tag));
        let head = [b"12-01 10:00:00.000 1 2 I".as_slice(), tag].concat();
        verify(&head);
        for &(g, _, _, lead, tail) in &NAME_T {
            if group == g {
                let row = [&head[..], lead, b"sample", tail].concat();
                assert!(possible_name_cut(&row));
                verify(&row);
                verify(&[&head[..], b"connecting to sample.local. ", &row[..]].concat());
            }
        }
    }
    for row in [
        b" I BTCMService: removeFactoryDevice : device name is sample".as_slice(),
        b" I BTCMService: unexpected device name",
        b" I PhoneProjection: getConnectingDeviceName[sample]",
        b" I CarPlay_: AirPlay session started: From=sample D=0",
        b" I TccCarPlay: resolved to: sample.local.",
        b" I AAProjection: onBTCMSpp, device: sample status: 3",
        b" I dnsmasq: DHCPACK(x) 1 2 sample",
        b" I BTCMStateMachine: to (sample, 01:23)",
    ] {
        verify(row);
    }
}

#[test]
fn bounded_secret_gate_matches_unconditional_matcher() {
    let verify = |s: &[u8]| {
        let before = SECRET_INDEX.occurs_in(s)
            || any_at(s, d6_at)
            || first_gm(s, &SECRET_P).is_some()
            || any_at(s, b64_at);
        assert_eq!(secret_payload(s), before, "{s:?}");
    };
    for lead in SECRET_KEYS.iter().chain(SECRET.iter()) {
        for separator in [b"=".as_slice(), b":", b" ", b"/", b"_", b"\0", b""] {
            let row = [
                b"12-01 13:09:04.237 I Tag: ".as_slice(),
                *lead,
                separator,
                b"1: 17153...",
            ]
            .concat();
            for end in 0..=row.len() {
                verify(&row[..end]);
            }
            for offset in [490, 508, 511, 512, 530] {
                verify(&[vec![b' '; offset], row.clone()].concat());
            }
        }
    }
}

#[test]
fn identifier_candidates_match_every_detector_on_partial_and_mixed_rows() {
    let check = |s: &[u8]| assert_eq!(has_identifier(s), any_id(s, &IDS), "{s:?}");
    for key in [
        b"00:11:22:33:44:55".as_slice(),
        b"aa_bb_cc_dd_ee_ff",
        b"aa-0*",
        b"**:33:",
        b"x***",
        b"012345678",
        b"abcdef012345abcd",
        b"0x012345abcdef",
        b"Fe80:",
        b"SERIal",
        b"abc\x00",
        b"\0\xff",
    ] {
        for start in 0..=key.len() {
            for end in start..=key.len() {
                let token = &key[start..end];
                check(token);
                check(
                    &[
                        b"11-15 07:15:00.000 48 72 I test: ".as_slice(),
                        token,
                        b" x=",
                    ]
                    .concat(),
                );
                check(&[token, token].concat());
            }
        }
    }
    let mut state = 0x0012_3456u32;
    for len in 0..=127 {
        let mut row = [0; 128];
        for _ in 0..32 {
            let alphabet = b"0123456789*:_-xyzFfEeABCd\t\n ";
            for c in &mut row[..len] {
                state = state.wrapping_mul(1664525).wrapping_add(1013904223);
                *c = alphabet[(state >> 24) as usize % alphabet.len()];
            }
            check(&row[..len]);
        }
    }
}

#[test]
fn export_rechecks_the_full_line_after_a_known_header() {
    let mut workspace = DetailExport::default();
    let typed = b"12-20 10:10:10.100 42 88 I DanpungClimate: cpvol v=1 ev=1 stream=14";
    let text = b"12-20 10:10:10.100 42 88 I TccCarPlay: standby v=1";
    for start in [&typed[..], &text[..]] {
        for tail in [
            b" SSID=SHOULD_NOT_SURVIVE".as_slice(),
            b" secret=SHOULD_NOT_SURVIVE",
            b" authenticated=1 serial=SHOULD_NOT_SURVIVE",
            b" cpvol v=1 ev=2 stream=14\x01",
            b" 010 5555 0100",
            b" Aa:Bb:cC:dD:eE:Ff",
            b" fe80::1111",
        ] {
            for length in [0, 63, 511, 512, 1024] {
                let row = [start, &vec![b' '; length], tail].concat();
                let expected = export_line_oracle("detail.txt", &row);
                assert_eq!(workspace.line("detail.txt", &row), expected);
                assert!(!has(&expected, b"SHOULD_NOT_SURVIVE"));
                assert!(!has(&expected, b"010 5555 0100"));
                assert!(!has(&expected, b"Aa:Bb:cC:dD:eE:Ff"));
                assert_eq!(workspace.line("detail.txt", typed).as_ref(), typed);
            }
        }
    }
    // A legacy-triggering keyword can occur in an unrelated, unedited line.
    // When no censoring was needed the caller may still borrow the original.
    let benign = b"12-20 10:10:10.100 42 88 I TccCarPlay: phone transition";
    let row = workspace.line("detail.txt", benign);
    assert_eq!(row.as_ref(), benign);
    assert!(matches!(row, Cow::Borrowed(_)));
}

#[test]
fn export_byte_scan_matches_legacy_oracle() {
    let prefixes: &[&[u8]] = &[
        b"",
        b"02-03 12:34:56.237 111 222 I TccCarPlay: ",
        b"02-03 12:34:56.000 1234 5678 I Other: ",
        b"02-03 12:34:56.988 111 222 D DanpungPPOwner: ",
        b"02-03 12:34:56.005 111 222 D PhoneProjection: ",
        b"02-03 12:34:56.000 111 222 I BTCMService: ",
    ];
    let bodies: &[&[u8]] = &[
        b"",
        b"ordinary state ready",
        b"status=2 action=render done count=8",
        b"frame queued to surface",
        b"cp fresh bond attach allowed during aa",
        b"AA BB CC DD EE FF",
        b"aaB CC DD EE FF A9",
        b"0XABCDEF123456",
        b"ABCDEF123456",
        b"ABCD5FGH6JKLMN7RS",
        b"333333333",
        b"010 5555 0100",
        b"202.555.0100",
        b"(202) 555 0100",
        b"02-555-0100",
        b"fe80: ",
        b"example@invalid.example",
        b"192.0.2.1",
        b"123e4567-e89b-12d3-a456-426614174000",
        b"ab:cd:ef:12:34:56",
        b"ab:cd:**",
        b"a***",
        b"pi value",
        b"peer ab_cd_ef_fa_ce_bd",
        b"peer AB_CD_EF_AB_CD_EF",
        b"SrC ok imEi:TEST",
        b"serial TEST_CANARY",
        b"DeviceID=TEST_CANARY",
        b"WLX00 stuff",
        b"SaE_key value",
        b"road=2:TEST_CANARY direction=3",
        b"dEsTiNaTiOn_NaMe TEST_CANARY",
        b"maneuver TEST_CANARY description",
        b"requestWLDeviceConnectStatusUpdate [TEST_CANARY], connectStatus (2)",
        b"AirPlay session started: From=TEST_CANARY D=2",
        b"; (TEST_CANARY)",
        b"device name is TEST_CANARY",
        b"SSID=TEST_CANARY",
        b"media v=2 keep=false",
        b"avwidget filename",
        b"btdump v=1",
        b"utf8 \xed\x95\x9c\xea\xb8\x80",
        b"bad \xff\0",
        b"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAB",
        b"foo <WITHHELD>",
    ];
    for prefix in prefixes {
        for body in bodies {
            let row = cat(&[prefix, body]);
            for name in ["detail.txt", "conn.txt.1", "events.txt", "sysinfo.txt"] {
                assert_eq!(
                    export_line(name, &row),
                    export_line_oracle(name, &row),
                    "{name}: {row:?}"
                );
            }
        }
    }
    for row in [b"peer ab_cd_ef_fa_ce_bd", b"peer AB_CD_EF_AB_CD_EF"] {
        assert_eq!(export_line("detail.txt", row).as_ref(), b"peer <MAC>");
    }

    // All byte values at each position, including malformed UTF-8 and control bytes.
    for seed in [
        b"ordinary state ready".as_slice(),
        b"02-03 12:34:56.008 1234 5678 I TccCarPlay: frame ready",
        b"02-03 12:34:56.209 12 34 I Other: AA BB CC DD EE FG",
    ] {
        let mut row = seed.to_vec();
        for i in 0..seed.len() {
            for byte in 0..=u8::MAX {
                row[i] = byte;
                assert_eq!(
                    export_line("detail.txt", &row),
                    export_line_oracle("detail.txt", &row),
                    "{i} {byte}"
                );
            }
            row[i] = seed[i];
        }
    }
    assert!(matches!(
        export_line(
            "detail.txt",
            b"02-03 12:34:56.237 111 222 I TccCarPlay: ordinary state ready"
        ),
        Cow::Borrowed(_)
    ));
}

#[test]
fn export_workspace_matches_oracle_across_overlapping_patterns() {
    let mut scratch = DetailExport::default();
    let mut random = 0x9be2a020u32;
    let tokens: &[&[u8]] = &[
        b" {x:y}",
        b"/a/b/c",
        b"1.2.3.4",
        b"10e-2",
        b"200 234 6789",
        b"010 4444 8888",
        b"1-212-555-0123",
        b"(+82) 10 5555 0100",
        b"ab:c0:dE:01:23:45",
        b"a1-b2-c3-d4-e5-f6",
        b"a0_**_**",
        b"ab-ad:7a*4",
        b"123456789",
        b"foo=333333333",
        b"1234567890123456",
        b"c123456789abc",
        b"a***b****",
        b"0x123456abcdef;9",
        b"fe80::cd20:324e",
        b"xx00112233aa",
        b"serial = TEST_CANARY",
        b"phone=TEST_CANARY",
        b"secret=TEST_CANARY",
        b"WiFiMACAddress <TEST_CANARY>",
        b"road=99:TEST_CANARY turn=3",
        b"payload abcdefghijklmnopqrstuvwxyz1234567890abcd",
        b"device name is TEST_CANARY",
        b"firmware.ok",
        b"\xe1\x80\x80 tainted \0",
        b"\xf0\x9f\x8e\xb5",
        b"word",
        b"cpdim v=no",
        b"  cpuisync v=0",
        b"plain",
        b": ",
        b"cpdim",
    ];
    for i in 0..6000 {
        let mut row = if i % 2 == 0 {
            b"12-01 13:15:18.147   123 456 I BTCMService: ".to_vec()
        } else {
            B::new()
        };
        for _ in 0..(i % 7 + 1) {
            random = random.wrapping_mul(1664525).wrapping_add(1013904223);
            row.extend_from_slice(tokens[(random >> 12) as usize % tokens.len()]);
            row.extend_from_slice(if random & 1 == 0 { b"\t  " } else { b" " });
        }
        let expected = export_line_oracle("detail.txt", &row);
        assert_eq!(
            scratch.line("detail.txt", &row),
            expected,
            "case={i}, row={row:?}"
        );
    }
    for raw in [
        b"     ordinary\t foo=333333333  more  ".as_slice(),
        b"     ordinary\t foo=333333333  more  secret=CANARY",
        b"abc:def 011 5555 0100 <WITHHELD>",
    ] {
        assert_eq!(
            scratch.line("detail.txt", raw),
            export_line_oracle("detail.txt", raw)
        );
    }
    assert!(scratch.report().contains("scratch_growths="));
}
#[test]
#[ignore = "run explicitly in release mode to measure the sanitizer"]
fn bench_export_line_against_legacy_oracle() {
    use std::{hint::black_box, time::Instant};
    let data = if let Some(dir) = std::env::var_os("DP_DETAIL_BENCH_DIR") {
        ["detail.txt", "detail.txt.1", "detail.txt.2"]
            .map(|name| {
                fs::read(PathBuf::from(&dir).join(name)).expect("read benchmark detail stream")
            })
            .concat()
    } else {
        let bodies = [
            "ordinary state ready",
            "status=2 action=render done count=8",
            "frame queued to surface",
            "buffer state ready input level=7",
            "cp fresh bond attach allowed during aa",
            "projection state resumed",
        ];
        let mut data = B::new();
        for i in 0..120_000 {
            writeln!(
                &mut data,
                "02-03 12:34:56.{:03} 111 222 I TccCarPlay: {}",
                i % 1000,
                bodies[i % bodies.len()],
            )
            .unwrap();
        }
        data
    };
    let rows: Vec<_> = data
        .strip_suffix(b"\n")
        .unwrap_or(&data)
        .split(|&b| b == b'\n')
        .collect();
    let mut stats = DetailExport::default();
    let mut modified = 0usize;
    for (i, row) in rows.iter().enumerate() {
        let fast = stats.line("detail.txt", row);
        let oracle = export_line_oracle("detail.txt", row);
        assert!(fast == oracle, "sanitizer mismatch at benchmark row {i}");
        modified += usize::from(fast.as_ref() != *row);
    }
    let benchmark = |fast: bool| {
        let mut scratch = DetailExport::default();
        let start = Instant::now();
        for row in &rows {
            if fast {
                black_box(scratch.line("detail.txt", black_box(row)));
            } else {
                black_box(export_line_oracle("detail.txt", black_box(row)));
            }
        }
        start.elapsed()
    };
    let mut fast = Vec::new();
    let mut oracle = Vec::new();
    let mut sha_only = Vec::new();
    for i in 0..5 {
        if i % 2 == 0 {
            fast.push(benchmark(true));
            oracle.push(benchmark(false));
        } else {
            oracle.push(benchmark(false));
            fast.push(benchmark(true));
        }
        let start = Instant::now();
        let mut sha = crate::ctl::collect::Sha256::new();
        for block in data.chunks(64 * 1024) {
            sha.update(black_box(block));
        }
        black_box(sha.finish());
        sha_only.push(start.elapsed());
    }
    fast.sort_unstable();
    oracle.sort_unstable();
    sha_only.sort_unstable();
    replyln!("rows={} bytes={} parity=ok changed_rows={modified} fast_ms={:.3} fast_min_ms={:.3} fast_max_ms={:.3} oracle_ms={:.3} oracle_min_ms={:.3} oracle_max_ms={:.3} sha_ms={:.3} speedup={:.2}x\n{}",
        rows.len(), data.len(),
        fast[2].as_secs_f64() * 1000.0, fast[0].as_secs_f64() * 1000.0, fast[4].as_secs_f64() * 1000.0,
        oracle[2].as_secs_f64() * 1000.0, oracle[0].as_secs_f64() * 1000.0, oracle[4].as_secs_f64() * 1000.0,
        sha_only[2].as_secs_f64() * 1000.0, oracle[2].as_secs_f64() / fast[2].as_secs_f64(),
        stats.report(),
    );
}
#[test]
fn redacts_identity_that_straddles_the_detail_output_limit() {
    let dir = std::env::temp_dir().join(format!("dcore-detail-boundary-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut filter = DetailFilter::open(&dir, &Start::default()).unwrap();
    for (secret, fragment) in [
        ("A2:B3:C4:D5:E6:F7", "A2:B3:C4"),
        ("9327146802", "93271468"),
    ] {
        let mut line = "01-31 12:34:56.001 19 22 I TccCarPlay: AC : Send <- ".to_owned();
        let boundary = 512 - fragment.len();
        while line.len() + 2 <= boundary {
            line.push_str("x ");
        }
        if line.len() < boundary {
            line.push(' ');
        }
        line.push_str(secret);
        filter.feed_line(line.as_bytes()).unwrap();
        let bytes = fs::read(dir.join("detail.txt")).unwrap();
        assert!(!bytes
            .windows(fragment.len())
            .any(|w| w == fragment.as_bytes()));
        assert!(bytes.split(|b| *b == b'\n').all(|l| l.len() <= 512));
    }
    assert_eq!(filter.c[STORED].v, 2);
    drop(filter);
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn saturated_buckets_preserve_diagnostics_and_privacy() {
    let dir = std::env::temp_dir().join(format!("dcore-detail-budget-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut f = DetailFilter::open(&dir, &Start::default()).unwrap();
    let row = |tag: &str, msg: &str| format!("01-31 12:34:56.001 19 22 I {tag}: {msg}");
    for _ in 0..64 {
        f.feed_line(row("HfDeviceBTCMSppApi", "connectedAddress 01:02:03:04:05:06").as_bytes())
            .unwrap();
        f.feed_line(row("iAP2", "iAP2LinkActionHandleData AA BB CC DD EE FF").as_bytes())
            .unwrap();
    }
    assert_eq!(f.tokens, BURST);
    assert_eq!(f.iap, IAP_BURST);
    for _ in 0..=BURST {
        f.feed_line(row("Iap2Service", "state ordinary").as_bytes())
            .unwrap();
    }
    for _ in 0..=IAP_BURST {
        f.feed_line(row("iAP2", "state ordinary").as_bytes())
            .unwrap();
    }
    assert_eq!(f.c[RATE_DROPPED].v, 2);
    for (tag, msg) in [
        ("iAP2", "AC : Recv -> state=1"),
        ("iAP2", "AC : Send <- state=2"),
        ("TccCarPlay", "diagnostic marker"),
        ("CarPlayService", "transition=2"),
        ("DanpungExistingAp", "status=1"),
        ("DanpungPPOwner", "status=2"),
        ("DanpungPPSwitch", "status=3"),
        ("DanpungLane", "aaside status=4"),
        ("DanpungCpLanes", "status=5"),
        ("DanpungClimate", "phase=1"),
        ("Iap2Service", "danpung-event step=1"),
    ] {
        f.feed_line(row(tag, msg).as_bytes()).unwrap();
        assert!(
            fs::read_to_string(dir.join("detail.txt"))
                .unwrap()
                .contains(msg),
            "{tag} {msg}"
        );
    }
    for secret in [
        "ssid=PRIVATE_CANARY",
        "psk=PRIVATE_CANARY",
        "pairingId=PRIVATE_CANARY",
        "vehicle KMHZZZ12ZAB123456",
        "net 192.0.2.33",
        "call 010-3456-9876",
        "peer 0a:1b:2c:3d:4e:5f",
        "road=PRIVATE_CANARY",
    ] {
        f.feed_line(row("TccCarPlay", secret).as_bytes()).unwrap();
    }
    assert_eq!(f.c[RATE_DROPPED].v, 2);
    assert_eq!(f.finish(None), 0);
    let out = fs::read_to_string(dir.join("detail.txt")).unwrap();
    for private in [
        "PRIVATE_CANARY",
        "KMHZZZ12ZAB123456",
        "192.0.2.33",
        "010-3456-9876",
        "0a:1b:2c:3d:4e:5f",
    ] {
        assert!(!out.contains(private), "{private}");
    }
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn r6_wireless_budget_and_ring_admission() {
    let dir = std::env::temp_dir().join(format!("dcore-r6-wireless-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
    let row = |level, tag, msg| format!("12-01 09:00:00.001 101 202 {level} {tag}: {msg}");
    for _ in 0..12 {
        for tag in ["hostapd", "wpa_supplicant"] {
            detail
                .feed_line(row("I", tag, "ordinary").as_bytes())
                .unwrap();
        }
    }
    detail
        .feed_line(row("E", "hostapd", "failed").as_bytes())
        .unwrap();
    detail
        .feed_line(row("I", "wpa_supplicant", "CTRL-EVENT-CONNECTED").as_bytes())
        .unwrap();
    assert_eq!(detail.tokens, BURST);
    assert_eq!(detail.c[STORED].v, 12);
    assert_eq!(detail.c[RATE_DROPPED].v, 14);
    detail.tokens = 0;
    detail.iap = 0;
    detail.tier0_counts.fill(64);
    for (tag, body) in [
        ("TccCarPlay", "[AirPlay] ### cpdim v=1 seq=3"),
        ("OEMRenderer", "cpinfo_appear v=2 mode=auto"),
        ("cpnight_tx", "v=1 seq=1"),
        ("DanpungTheme", "cpappear v=2 state=dark"),
        ("DanpungTheme", "cpuisync v=2 pref=2"),
        ("DanpungLane", "src=cp cptheme_neg v=1 state=ok"),
        (
            "DanpungClimate",
            "climbridge v=1 side=dcore stage=hello rc=0 n=1",
        ),
    ] {
        assert!(high_signal(tag.as_bytes(), body.as_bytes()));
        let canonical = sh::numeric_diagnostic(tag.as_bytes(), body.as_bytes()).unwrap();
        assert!(sh::mirrored_diagnostic(&canonical));
        detail.feed_line(row("I", tag, body).as_bytes()).unwrap();
    }
    assert!(high_signal(
        b"dalvikvm",
        b"VFY: rejecting Lkr/danpung/cpc/Foo;"
    ));
    assert!(!high_signal(b"dalvikvm", b"VFY: rejecting other.Class"));
    for invalid in [
        b"DanpungTheme: cpdim stage=privatecanary".as_slice(),
        b"DanpungClimate: climbridge v=2 state=ready",
        b"DanpungClimate: climbridge v=1 backend=bcm_vr",
        b"TccCarPlay: [AirPlay] ### cpdim v=1 src=cp stage=privatecanary",
    ] {
        assert_eq!(export_line("detail.txt", invalid).as_ref(), b"<WITHHELD>");
        assert_eq!(
            export_line_oracle("detail.txt", invalid).as_ref(),
            b"<WITHHELD>"
        );
    }
    assert_eq!(detail.c[STORED].v, 19);
    assert_eq!(detail.c[RATE_DROPPED].v, 14);
    assert_eq!(detail.finish(None), 0);
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn helper_exit_rows_need_exact_fields_and_never_look_like_a_restart() {
    let row = "climbridge v=1 side=dcore stage=exit why=2 code=-1 sig=15 killed=1 life=182340 up=209 n=2";
    let kept = |text: &str| {
        let line = format!("DanpungClimate: {text}");
        let clean = export_line("detail.txt", line.as_bytes()).as_ref() == line.as_bytes();
        let fields = text.strip_prefix("climbridge ").unwrap();
        assert_eq!(crate::logd::record_producer(b"climbridge", fields.as_bytes()) == Some(true), clean, "{text}");
        assert_eq!(export_line_oracle("detail.txt", line.as_bytes()).as_ref() == line.as_bytes(), clean, "{text}");
        clean
    };
    assert!(kept(row));
    assert!(high_signal(b"DanpungClimate", row.as_bytes()));
    assert!(kept("climbridge v=1 side=dcore stage=exit why=7 code=255 sig=0 killed=0 life=4294967295 up=4294967 n=4294967295"));
    for (from, to) in [
        ("why=2", "why=0"), ("why=2", "why=8"), ("code=-1", "code=256"), ("code=-1", "code=-2"),
        ("sig=15", "sig=128"), ("killed=1", "killed=2"), ("life=182340", "life=-1"), ("n=2", "n=0"),
        ("n=2", "n=2 who=privatecanary"), ("up=209 ", ""), ("stage=exit why=2", "stage=exit rc=0 why=2"),
        ("why=2", "why=privatecanary"),
    ] {
        assert!(!kept(&row.replacen(from, to, 1)), "{from} -> {to}");
    }
}

#[test]
fn music_panel_edges_survive_a_burst_but_never_admit_an_actual_volume_or_payload() {
    use crate::logd::BasicFilter;
    let dir = std::env::temp_dir().join(format!("dcore-cpvol-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
    let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
    let stamp = "01-31 12:34:56.001 19 22 I DanpungClimate: cpvol ";
    detail.tokens = 0;
    for event in 0..=8 {
        let row = format!("{stamp}v=1 ev={event} stream=14");
        basic.feed_line(row.as_bytes()).unwrap();
        detail.feed_line(row.as_bytes()).unwrap();
    }
    for fields in [
        "v=2 ev=1 stream=14",
        "v=1 ev=-1 stream=14",
        "v=1 ev=9 stream=14",
        "v=1 ev=01 stream=14",
        "v=1 ev=1 stream=15",
        "v=1 ev=1 stream=014",
        "v=1 ev=2 stream=14 extra=3",
        "v=1 stream=14 ev=2",
        "v=1 ev=3 stream=14 volume=9",
        "v=1 ev=1 stream=14 name=privatecanary",
    ] {
        let row = format!("{stamp}{fields}");
        basic.feed_line(row.as_bytes()).unwrap();
        detail.feed_line(row.as_bytes()).unwrap();
        for file in ["events.txt", "navlog.txt", "detail.txt"] {
            assert_eq!(
                export_line(file, row.as_bytes()).as_ref(),
                b"<WITHHELD>",
                "{file} {fields}"
            );
        }
    }
    assert_eq!(basic.finish(None), 0);
    assert_eq!(detail.finish(None), 0);
    for file in ["events.txt", "navlog.txt", "detail.txt"] {
        let rows = fs::read_to_string(dir.join(file)).unwrap();
        assert_eq!(rows.matches("cpvol").count(), 9, "{file} {rows}");
        for event in 0..=8 {
            let suffix = format!("DanpungClimate: cpvol v=1 ev={event} stream=14");
            let line = rows.lines().find(|s| s.ends_with(&suffix)).unwrap();
            assert_eq!(
                export_line(file, line.as_bytes()).as_ref(),
                line.as_bytes(),
                "{file}"
            );
        }
    }
    fs::remove_dir_all(dir).unwrap();
}

/// TD-069. 게이지를 빨리 따라가지 않는 이유는 기록이 몰려도 남고 정해진 숫자만 통과한다.
#[test]
fn volume_gate_edges_survive_a_burst_with_known_reasons_only() {
    volume_rows("cpvolgate", &["why=0", "why=5", "why=6", "why=10", "why=11", "why=14", "why=19"], &[
        "why=1", "why=7", "why=9", "why=20", "why=-1", "why=00", "why=0 level=9", "why=0 name=privatecanary", "why=", "",
    ]);
}

#[test]
fn only_typed_session_guidance_outcomes_reach_usb() {
    volume_rows("cpnavgain", &[
        "ev=0 level=-1", "ev=1 level=100", "ev=2 level=-1", "ev=3 level=25", "ev=3 level=50",
        "ev=1 level=100 store=0", "ev=1 level=25 store=1", "ev=3 level=50 store=2",
        "ev=3 level=50 store=3", "ev=2 level=-1 store=0",
    ], &[
        "ev=0 level=-1 store=1", "ev=1 level=25 store=4", "ev=3 level=50 store=2 name=privatecanary",
        "ev=3 level=50 store=", "ev=3 level=50 store=-1", "ev=3 level=50 store=0 store=0",
        "ev=0 level=25", "ev=3 level=24", "ev=2 level=100", "ev=1 level=101", "ev=4 level=-1",
        "ev=3 level=50 name=privatecanary", "ev=3 level=", "ev=1", "",
    ]);
}

/// TD-067. 음악 막대를 끌 때마다 한 줄이 남고 범위를 벗어난 값, 빠지거나 덧붙은 항목은 통과하지 않는다.
#[test]
fn volume_slider_rows_survive_a_burst_within_their_ranges() {
    let row = "iid=2317 n=55 set=23 ms=4 pass=9 why=0 step=75 cur=38 shared=1 lane=1";
    let mut bad = vec![row.replace(" lane=1", ""), format!("{row} level=30"), format!("{row} name=privatecanary")];
    for (from, to) in [
        ("iid=2317", "iid=2309"), ("n=55", "n=0"), ("set=23", "set=-1"), ("set=23", "set=100000"), ("ms=4", "ms=100000"),
        ("pass=9", "pass=-1"), ("why=0", "why=20"), ("step=75", "step=256"), ("cur=38", "cur=-2"),
        ("shared=1", "shared=2"), ("lane=1", "lane=2"),
    ] {
        bad.push(row.replace(from, to));
    }
    let bad: Vec<_> = bad.iter().map(String::as_str).collect();
    volume_rows("cpvolset", &[
        row,
        "iid=2306 n=1 set=0 ms=0 pass=2 why=19 step=0 cur=-1 shared=-1 lane=-1",
        "iid=2317 n=99999 set=99999 ms=99999 pass=99999 why=5 step=255 cur=255 shared=0 lane=0",
    ], &bad);
}

/// 세 파일에 `good`만 모두 남고 `bad`는 기록에도 USB 저장본에도 없다.
fn volume_rows(name: &str, good: &[&str], bad: &[&str]) {
    use crate::logd::BasicFilter;
    let dir = std::env::temp_dir().join(format!("dcore-{name}-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
    let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
    detail.tokens = 0;
    let row = |fields: &str| format!("01-31 12:34:56.001 19 22 I DanpungClimate: {name} v=1 {fields}");
    for _ in 0..40 {
        for fields in good.iter().chain(bad) {
            basic.feed_line(row(fields).as_bytes()).unwrap();
            detail.feed_line(row(fields).as_bytes()).unwrap();
        }
    }
    assert_eq!((basic.finish(None), detail.finish(None)), (0, 0));
    for file in ["events.txt", "navlog.txt", "detail.txt"] {
        let rows = fs::read_to_string(dir.join(file)).unwrap();
        assert_eq!(rows.matches(name).count(), 40 * good.len(), "{file} {rows}");
        for fields in good {
            let kept: Vec<_> = rows.lines().filter(|s| s.ends_with(&format!("{name} v=1 {fields}"))).collect();
            assert_eq!(kept.len(), 40, "{file} {fields}");
            assert_eq!(export_line(file, kept[0].as_bytes()).as_ref(), kept[0].as_bytes(), "{file}");
        }
        for fields in bad {
            assert_eq!(export_line(file, row(fields).as_bytes()).as_ref(), b"<WITHHELD>", "{file} {fields}");
        }
    }
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn vehicle_app_observations_only_export_the_bounded_numeric_row() {
    use crate::logd::BasicFilter;
    let dir = std::env::temp_dir().join(format!("dcore-vehicle-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
    let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
    let stamp = "01-31 12:34:56.001 19 22 I DanpungClimate: cpvehicle ";
    let good = [
        "v=1 ev=1 lane=0 kind=0 flags=0",
        "v=1 ev=8 lane=1 kind=7 flags=255",
    ];
    for fields in good {
        let row = format!("{stamp}{fields}");
        basic.feed_line(row.as_bytes()).unwrap();
        detail.feed_line(row.as_bytes()).unwrap();
    }
    for fields in [
        "v=2 ev=1 lane=0 kind=0 flags=0",
        "v=1 ev=0 lane=0 kind=0 flags=0",
        "v=1 ev=9 lane=0 kind=0 flags=0",
        "v=1 ev=1 lane=2 kind=0 flags=0",
        "v=1 ev=1 lane=0 kind=8 flags=0",
        "v=1 ev=1 lane=0 kind=0 flags=256",
        "v=1 ev=1 lane=0 kind=0 flags=-1",
        "v=1 ev=01 lane=0 kind=0 flags=0",
        "v=1 lane=0 ev=1 kind=0 flags=0",
        "v=1 ev=1 lane=0 kind=0",
        "v=1 ev=1 lane=0 kind=0 flags=0 extra=1",
        "v=1 ev=1 lane=0 kind=0 flags=0 flags=1",
        "v=1 ev=1 lane=0 kind=0 flags=0 name=privatecanary",
        "v=1 ev=1 lane=0 kind=0 flags=01012345678",
    ] {
        let row = format!("{stamp}{fields}");
        basic.feed_line(row.as_bytes()).unwrap();
        detail.feed_line(row.as_bytes()).unwrap();
        for file in ["events.txt", "navlog.txt", "detail.txt"] {
            assert_eq!(
                export_line(file, row.as_bytes()).as_ref(),
                b"<WITHHELD>",
                "{file} {fields}"
            );
        }
    }
    assert_eq!(basic.finish(None), 0);
    assert_eq!(detail.finish(None), 0);
    for file in ["events.txt", "navlog.txt", "detail.txt"] {
        let rows = fs::read_to_string(dir.join(file)).unwrap();
        assert_eq!(
            rows.matches("cpvehicle").count(),
            good.len(),
            "{file} {rows}"
        );
        for fields in good {
            let suffix = format!("DanpungClimate: cpvehicle {fields}");
            let line = rows.lines().find(|s| s.ends_with(&suffix)).unwrap();
            assert_eq!(
                export_line(file, line.as_bytes()).as_ref(),
                line.as_bytes(),
                "{file}"
            );
        }
        assert!(!rows.contains("privatecanary") && !rows.contains("01012345678"));
    }
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn numeric_diagnostics_reach_both_basic_files_and_detail() {
    use crate::logd::BasicFilter;
    let dir = std::env::temp_dir().join(format!("dcore-detail-schema-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut f = DetailFilter::open(&dir, &Start::default()).unwrap();
    let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
    for key in [
        "climprobe",
        "aadisp",
        "aavcfg",
        "aatouch",
        "aacompact",
        "aasnap",
        "ccbind",
        "cpdisp",
    ] {
        let row = format!("01-31 12:34:56.001 19 22 I {key}: v=1 seq=8");
        basic.feed_line(row.as_bytes()).unwrap();
        f.feed_line(row.as_bytes()).unwrap();
    }
    assert_eq!(basic.finish(None), 0);
    assert_eq!(f.finish(None), 0);
    for file in ["events.txt", "navlog.txt", "detail.txt"] {
        let rows = fs::read_to_string(dir.join(file)).unwrap();
        for key in [
            "climprobe",
            "aadisp",
            "aavcfg",
            "aatouch",
            "aacompact",
            "aasnap",
            "ccbind",
            "cpdisp",
        ] {
            assert_eq!(
                rows.matches(&format!("{key}: {key} v=1 seq=8")).count(),
                1,
                "{file} {rows}"
            );
        }
    }
    let stats = fs::read_to_string(dir.join("filter.stats")).unwrap();
    assert!(stats.lines().any(|s| s == "accepted_lines=8"));
    assert!(stats.lines().any(|s| s == "last_stamp_lines=8"));
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn r3_producer_records_survive_saturated_detail_and_usb_export() {
    use crate::logd::BasicFilter;
    let dir = std::env::temp_dir().join(format!("dcore-r3-producers-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut basic = BasicFilter::open(&dir, &Start::default()).unwrap();
    let mut detail = DetailFilter::open(&dir, &Start::default()).unwrap();
    let stamp = "01-31 12:34:56.001";
    let aa = "2026-12-01 12:34:56.001 t=1500000000000 up=123 src=aa ";
    let stock = "2026-12-01 12:34:56.001 t=1500000000000 up=123 src=stocknavi ";
    let probe = "climprobe v=1 abi=0xffffffffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=2,2,2,2 bcm_opt=2,2,0,0 bcm_st=8,2,0,0 vr_opt=2 caps=0x3fffff last_wr=0,8,0x020a,0,8,20 fb=1";
    let admit = "danpung-cpc-admit v=1 ord=1 hook=2 ps=0 cs=1 wl=1 ad=2 la=2 of=15 ap=15 st=9";
    let rows = [
        ("DanpungClimate", "", probe),
        ("TccCarPlay", "[AirPlay] ### ", admit),
        ("TccCarPlay", "", admit),
        ("DanpungLane", aa, "aadisp v=1 seq=1 dm=1280x720@240 sv=1280x720@0,-1 parent=1280x720 lp=-1,-1 wide=0 fix=null"),
        ("DanpungLane", aa, "aacompact v=2 seq=2 vid=1920x1080 margin=0x0 reg=1920x1080 surf=1280x720 den=1280x720 dpi=240 real=160"),
        ("DanpungLane", aa, "aatouch v=1 seq=3 kind=ev act=0 raw=-1,80 out=0,120 den=1280x720 off=0,-1"),
        ("DanpungLane", aa, "aatouch v=1 seq=4 kind=sum n=30 raw_min=0,0 raw_max=1279,719 out_min=0,0 out_max=1919,1079 den=1280x720 clamp=2"),
        ("DanpungLane", aa, "aatouch v=1 seq=5 kind=sum count=37 min_x=150 max_x=1905 min_y=300 max_y=1050 rail_hits=1"),
        ("DanpungLane", stock, "stockrestore v=1 seq=1 why=1 tbt=2 type=8 head=90 n=4 age=12"),
        ("DanpungLane", "src=stocknavi ", "stockrestore v=1 seq=2 why=2 tbt=3 type=-1 head=0 n=0 age=-1"),
    ];
    detail.sec = Some(arr(stamp.as_bytes()));
    detail.tokens = 0;
    detail.iap = 0;
    for (tag, envelope, message) in rows {
        let raw = format!("{stamp} 19 22 I {tag}: {envelope}{message}");
        basic.feed_line(raw.as_bytes()).unwrap();
        detail.feed_line(raw.as_bytes()).unwrap();
    }
    for tainted in [
        format!("{stamp} 19 22 I TccCarPlay: ### {admit} peer=CANARY"),
        format!("{stamp} 19 22 I DanpungLane: {stock}stockrestore v=1 seq=3 road=CANARY"),
    ] {
        basic.feed_line(tainted.as_bytes()).unwrap();
        detail.feed_line(tainted.as_bytes()).unwrap();
    }
    assert_eq!(detail.c[RATE_DROPPED].v, 0);
    assert_eq!(basic.finish(None), 0);
    assert_eq!(detail.finish(None), 0);
    for file in ["events.txt", "navlog.txt", "detail.txt"] {
        let contents = fs::read_to_string(dir.join(file)).unwrap();
        assert!(!contents.contains("CANARY"));
        for (_, _, message) in rows {
            let expected = rows.iter().filter(|(_, _, m)| *m == message).count();
            let saved: Vec<_> = contents.lines().filter(|l| l.ends_with(message)).collect();
            assert_eq!(saved.len(), expected, "{file}: {message}\n{contents}");
            for line in saved {
                assert_eq!(
                    export_line(file, line.as_bytes()),
                    line.as_bytes(),
                    "{file}: {message}"
                );
            }
        }
    }
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn scanners_match_glob() {
    const P: [(S, S); 6] = [
        (b"[0-9A-Fa-f][0-9A-Fa-f][:_-]*([0-9A-Fa-f:_-])[*]*([0-9A-Fa-f*:_-])", b"<MAC>"),
        (b"*([0-9A-Fa-f*:_-])[*][*][:_-][0-9A-Fa-f*][0-9A-Fa-f*][:_-]*([0-9A-Fa-f*:_-])", b"<MAC>"),
        (b"[0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]*([0-9A-Fa-f])", b"<HEX>"),
        (b"0[xX][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f][0-9A-Fa-f]*([0-9A-Fa-f])", b"0x<ID>"),
        (b"[fF][eE]80:*([0-9A-Fa-f:.])", b"<IPV6LL>"),
        (b"[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*([0-9])", b"<NUM>"),
    ];
    let ms: [M; 6] = [m_pmac, m_pmac2, m_hex16, m_x12, m_ll6, m_d9];
    let cases: [&[u8]; 12] = [
        b"aa:bb:cc:dd:ee:ff",
        b"x=AB:C*:**:**",
        b"AB:12:**:**:**:9F,",
        b"**:A*:**:**",
        b"q**:a*:*",
        b"0x1234567890ABCDEFz",
        b"fe80::1%wlan0:5000",
        b"1234567890123abc",
        b"0123456789abcdef0123",
        b"ab-cd_ef:01:23:45",
        b"*ab:*",
        b"z:**:ab:x",
    ];
    for c in cases {
        for (m, (p, r)) in ms.iter().zip(P) {
            assert_eq!(
                rep(c, r, *m),
                replace_all(c, p, r),
                "{:?} {:?}",
                String::from_utf8_lossy(c),
                String::from_utf8_lossy(p)
            );
        }
    }
}

#[test]
fn values() {
    assert_eq!(
        mask_value(b"\"ABC123\",").as_deref(),
        Some(&b"\"<SERIAL>\","[..])
    );
    assert_eq!(mask_value(b"true,"), None);
    assert_eq!(mask_value(b"trueX"), Some(b"<SERIAL>".to_vec()));
    assert_eq!(mask_value(b"<x>"), None);
    assert_eq!(star_name(b"(Gala***)").as_deref(), Some(&b"(<NAME>)"[..]));
    assert_eq!(star_name(b"***x"), None);
    assert_eq!(sess_number(b" 007"), b"007");
    assert_eq!(sess_number(b"-123456"), b"-1");
    assert!(display_uint(b"65535", b"65535"));
    assert!(!display_uint(b"65536", b"65535"));
    assert!(!display_uint(b"01", b"65535"));
    assert_eq!(serial_key(b"x.serial_no=ab:serial=c", true), Some(21));
    assert_eq!(serial_key(b"serial=a\"serial=", false), Some(6));
    assert_eq!(nb(-2147483648).s(), b"-2147483648");
    assert_eq!(
        tri(b"false) or av off(true)", b") or av off("),
        Some((0, 1))
    );
    assert_eq!(tri(b"false) or av off(false)", b") or av off("), None);
}

#[test]
fn diag_rows() {
    assert_eq!(
        diag(
            b"TccCarPlay",
            b"I",
            b" [AirPlay] ### danpung-appearance target=2 mode=1 setting=0 serial=5 status=-6735 "
        )
        .as_deref(),
        Some(&b"### danpung-appearance target=2 mode=1 setting=0 serial=5 status=-6735"[..])
    );
    assert_eq!(
        diag(
            b"TccCarPlay",
            b"I",
            b"### danpung-appearance target=1 mode=0 setting=2 serial=7 status=0"
        )
        .as_deref(),
        Some(&b"### danpung-appearance target=1 mode=0 setting=2 serial=7 status=0"[..])
    );
    assert!(diag(
        b"TccCarPlay",
        b"I",
        b"### danpung-appearance target=4 mode=0 setting=2 serial=7 status=0"
    )
    .is_none());
    assert_eq!(
        diag(
            b"DanpungTheme",
            b"I",
            b"cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2"
        )
        .as_deref(),
        Some(&b"cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2"[..])
    );
    assert_eq!(
        diag(
            b"DanpungTheme",
            b"I",
            b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 pref=0"
        )
        .as_deref(),
        Some(&b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 pref=0"[..])
    );
    assert!(diag(
        b"DanpungTheme",
        b"I",
        b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 pref=3"
    )
    .is_none());
    assert!(diag(
        b"DanpungTheme",
        b"I",
        b"cpuisync v=1 seq=5 cmd=19 ui=0 map=0 x=1"
    )
    .is_none());
    assert!(diag(
        b"DanpungTheme",
        b"I",
        b"cpuisync v=1 seq=0 cmd=19 ui=1 map=99"
    )
    .is_none());
    assert!(diag(
        b"DanpungLane",
        b"I",
        b"aacompact v=1 seq=3 vid=800x480 reg=800x480 surf=1x2 dpi=160"
    )
    .is_some());
}

#[test]
fn only_an_exact_checked_record_can_reuse_the_envelope() {
    let head = b"DanpungTheme";
    let canonical = b"DanpungTheme: maptheme v=1 seq=7";
    let fields: [&[u8]; 3] = [b"maptheme", b" ", b"v=1 seq=7"];
    let unchanged = probe_line(canonical, head, fields);
    assert!(matches!(unchanged, Cow::Borrowed(_)));
    for raw in [
        b"Phone: maptheme v=1 seq=7".as_slice(),
        b"DanpungTheme:  maptheme v=1 seq=7",
        b"DanpungTheme: maptheme v=1 seq=71",
        b"DanpungTheme: maptheme v=1 seq=7 private=canary",
        b"DanpungTheme: maptheme v=1 seq=",
    ] {
        let cleaned = probe_line(raw, head, fields);
        assert!(matches!(cleaned, Cow::Owned(_)));
        assert_eq!(cleaned.as_ref(), canonical);
    }
}

#[test]
fn tainted_prefix_structured_probes_scrub_tag_and_preserve_body() {
    let probe = "climprobe v=1 abi=0x3fffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=-9,-9,-9,-9 bcm_opt=2,0,1,1 bcm_st=6,0,0,0 vr_opt=2,2 caps=0x1f last_wr=0,6,0x020b,0,6,180 fb=1";
    let dir = std::env::temp_dir().join(format!("dcore-detail-prefix-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let mut f = DetailFilter::open(&dir, &Start::default()).unwrap();
    for line in [
        format!("01-31 12:34:56.001 19 22 I Call010-8877-6655: {probe}"),
        format!("01-31 12:34:56.002 19 22 I Tag(202) 555-0144: {probe}"),
    ] {
        f.feed_line(line.as_bytes()).unwrap();
    }
    assert_eq!(f.finish(None), 0);
    let stored = fs::read_to_string(dir.join("detail.txt")).unwrap();
    assert!(stored.contains("Call<PHONE>: "));
    assert!(stored.contains("Tag<PHONE>: "));
    assert_eq!(stored.matches(probe).count(), 2);
    assert!(!stored.contains("010-8877-6655"));
    assert!(!stored.contains("555-0144"));
    fs::remove_dir_all(dir).unwrap();

    for (raw, want_prefix, forbidden) in [
        (
            format!("010-7391-8462: {probe}"),
            "<PHONE>: ",
            "010-7391-8462",
        ),
        (
            format!("Call(202) 555-0100: {probe}"),
            "Call<PHONE>: ",
            "555-0100",
        ),
    ] {
        let out =
            String::from_utf8(export_line("events.txt", raw.as_bytes()).into_owned()).unwrap();
        assert_eq!(out, format!("{want_prefix}{probe}"));
        assert!(!out.contains(forbidden));
    }
}

#[test]
fn recorder_clock_never_reads_as_a_phone_number() {
    let body: &[u8] = b" I DanpungLane: dp src=stocknavi stocklanes v=1 source=1 action=pass n=3 meters=120";
    for ms in 0..1000 {
        for ids in ["1234 5678", "234 5678", "9999 1000", "12345 5678"] {
            let row = cat(&[format!("12-22 20:09:07.{ms:03} {ids}").as_bytes(), body]);
            for name in ["navlog.txt", "events.txt.1", "detail.txt.3.gz", "sessions.txt"] {
                assert_eq!(export_line(name, &row), row.as_slice(), "{ms} {ids}");
                assert_eq!(export_line_oracle(name, &row), row.as_slice(), "{ms} {ids}");
            }
        }
    }
}

#[test]
fn recorder_clock_exemption_ends_before_pid_tag_and_message() {
    let check = |row: &[u8], secret: &[u8]| {
        for name in ["navlog.txt", "detail.txt", "conn.txt", "aa.log"] {
            let out = export_line(name, row);
            assert_eq!(out, export_line_oracle(name, row));
            assert!(!has(&out, secret), "{name}: {}", String::from_utf8_lossy(&out));
        }
    };
    for clock in ["12-22 20:09:07.040", "12-22 20:09:07.010", "12-22 20:09:07.240"] {
        for (value, secret) in [
            ("010 5555 0100", "5555"),
            ("010.5555.0100", "5555"),
            ("02 555 0100", "555 0100"),
            ("010-5555-0100", "5555"),
            ("KMHTEST00AB123456", "KMHTEST00"),
            ("AABBCCDDEE09", "AABBCC"),
            ("123e4567-e89b-12d3-a456-426614174000", "123e4567"),
        ] {
            let secret = secret.as_bytes();
            // 본문, 태그, PID 자리와 헤더가 없는 줄은 모두 이전과 같이 검사한다.
            check(format!("{clock} 1234 5678 I Other: state {value} end").as_bytes(), secret);
            check(format!("{clock} 1234 5678 I {value}: state").as_bytes(), secret);
            check(format!("{clock} {value} I Other: state").as_bytes(), secret);
            check(format!("{clock} {value}").as_bytes(), secret);
        }
    }
    // 시각 뒤가 기록기 헤더와 정확히 같지 않으면 줄 전체를 검사한다.
    for row in [
        "12-22 20:09:07.010 5555 0100 state",
        "12-22 20:09:07.010 5555 0100 I Other: state",
        "12-22 20:09:07.010 5555 1234 X Other: state",
        "12-22 20:09:07.010 5555 1234 I",
        "12-22 20:09:67.010 5555 1234 I Other: state",
        "2026-12-22 20:09:07.010 5555 1234 I Other: state",
        " 12-22 20:09:07.010 5555 1234 I Other: state",
        "state 12-22 20:09:07.010 5555 1234 I Other: state",
    ] {
        check(row.as_bytes(), b"5555");
    }
}
