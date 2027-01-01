// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::{vec, vec::Vec};

fn value(mut n: u64, b: &mut Vec<u8>) {
    while n >= 128 {
        b.push(n as u8 | 128);
        n >>= 7;
    }
    b.push(n as u8);
}
fn ms(b: &mut Vec<u8>, id: u8, n: i64) {
    let mut d = vec![8];
    value((n / 1000) as u64, &mut d);
    d.push(16);
    value(((n % 1000) * 1_000_000) as u64, &mut d);
    b.extend([id * 8 + 2, d.len() as u8]);
    b.extend(d);
}
fn media() -> Vec<u8> {
    let mut m = vec![16, 1, 56, 4, 72, 1];
    for (f, v) in [(1, 300), (3, 20), (4, 1000), (5, 500), (6, 500), (10, 500)] {
        ms(&mut m, f, v);
    }
    m
}
fn video() -> Vec<u8> {
    let mut m = vec![88, 1];
    ms(&mut m, 12, 40);
    ms(&mut m, 13, 70);
    m
}
fn start(id: u8, v: &[u8]) -> Vec<u8> {
    let mut m = vec![8, id, 16, 1, 24, 2, 34, v.len() as u8];
    m.extend(v);
    m
}
fn parked() -> State {
    let mut s = State::new();
    s.high = true;
    s.so = true;
    s.event(VIDEO, START, &start(7, &video()), 1);
    s.event(AAC, START, &start(11, &media()), 1);
    let mut buf = [0; 24];
    buf[1] = 1;
    buf[3] = 65;
    buf[4] = 1;
    assert_eq!(s.authority(0, &mut buf, 3), Some(1));
    assert!(s.active(3));
    s
}

#[test]
fn real_option_numbers_units_and_embedded_start() {
    let mut m = media();
    ms(&mut m, 8, -11);
    let (id, a) = wire::parse(START, &start(11, &m)).unwrap();
    assert_eq!(id, Some(11));
    assert_eq!(wire::parse(OPTIONS, &m), Some((None, a)));
    assert_eq!(
        (a.limit, a.sync, a.period, a.tolerance, a.offset, a.weight),
        (300, true, 1000, 20, -11, 4)
    );
    assert_eq!(
        (a.audio_max, a.video_max, a.stats, a.stats_period),
        (500, 500, true, 500)
    );
    let (_, v) = wire::parse(OPTIONS, &video()).unwrap();
    assert_eq!((v.timing, v.min, v.max), (Some(true), 40, 70));
    assert!(!v.sync);
    assert_eq!(wire::focus(&[8, 0]), Some(0));
    assert_eq!(wire::focus(&[8, 1]), Some(1));
    assert_eq!(wire::focus(&[8, 2]), Some(2));
    for invalid in [&[][..], &[8, 3], &[8, 1, 8, 2], &[10, 0], &[8, 0x80]] {
        assert_eq!(wire::focus(invalid), None);
    }
}
#[test]
fn partial_or_conflicting_updates_close_the_gate() {
    let mut s = parked();
    for bad in [
        &[][..],
        &[0x10, 2],
        &[16, 1, 16, 0],
        &[10, 1, 8],
        &[88, 3],
        &[16, 1, 0xff],
        &[16, 1, 10, 4, 8, 0, 8, 0],
        &[16, 1, 10, 2, 8, 99],
        &[16, 1, 56, 0xff, 0xff, 127],
        &[16, 1, 10, 6, 16, 0x80, 0x94, 0xeb, 0xdc, 3],
    ] {
        s.event(AAC, OPTIONS, bad, 5);
        assert!(!s.active(5), "{bad:?}");
        s.event(AAC, OPTIONS, &media(), 6);
        assert!(s.active(6));
    }
    for id in [0u8, 3, 5, 9, 13, 21, 22, 255] {
        s.event(id, OPTIONS, &[16, 0], 7);
        s.event(id, STOP, &[], 7);
        assert!(s.active(7));
    }
    s.event(AAC, OPTIONS, &[16, 0], 8);
    assert!(!s.active(8));
    s.event(AAC, OPTIONS, &[16, 1], 9);
    assert!(s.active(9));
    s.event(PCM, STOP, &[], 9);
    assert!(s.active(9));
    s.event(AAC, STOP, &[], 10);
    assert!(!s.active(10));
    s.event(AAC, OPTIONS, &media(), 11);
    assert!(!s.active(11));
    s.event(AAC, START, &start(2, &[]), 12);
    assert!(!s.active(12));
    s.event(AAC, OPTIONS, &media(), 13);
    assert!(s.active(13));
    for invalid in [&[88, 2][..], &[88, 0], &[10, 4, 8]] {
        s.event(VIDEO, OPTIONS, invalid, 13);
        assert!(!s.active(13));
        s.event(VIDEO, OPTIONS, &video(), 13);
        assert!(s.active(13));
    }
    s.event(VIDEO, SETUP, &[], 14);
    assert!(!s.active(14));
    for i in 0..start(11, &media()).len() {
        let buf = start(11, &media());
        assert!(wire::parse(START, &buf[..i]).is_none_or(|v| !v.1.sync));
    }
}
#[test]
fn parked_authority_expires_and_never_swallows_critical_or_moving_ui() {
    let mut s = parked();
    assert!(s.active(1253));
    assert!(!s.active(1254));
    assert!(!s.active(2));
    for speed in [-1, 0, 1, 5] {
        for park in [-1, 0, 1, 2] {
            for restriction in [-1, 0, 1, 31] {
                for safety in [-1, 0, 1, 65, 67, 69, 73, 81, 97] {
                    let mut data = [0; 24];
                    data[..5].copy_from_slice(&[speed, park, restriction, safety, 1]);
                    s.authority(0, &mut data, 1000).unwrap();
                    assert_eq!(
                        s.active(1001),
                        (speed, park, restriction, safety) == (0, 1, 0, 65)
                    );
                }
            }
        }
    }
    let mut data = [0; 24];
    for front in [-1, 0, 2] {
        data[..5].copy_from_slice(&[0, 1, 0, 65, front]);
        s.authority(0, &mut data, 1000).unwrap();
        assert!(!s.active(1001));
    }
    for gate in [-1, 1, 2, 3, 4, 5, 6] {
        data[..6].copy_from_slice(&[0, 1, 0, 65, 1, gate]);
        s.authority(0, &mut data, 1000).unwrap();
        assert!(!s.active(1001));
        assert_eq!(data[9], 5);
    }
    data[..6].copy_from_slice(&[0, 1, 0, 65, 1, 0]);
    assert_eq!(s.authority(1, &mut data, 1001), None);
    assert!(!s.active(1001));
    s.event(VIDEO, FOCUS, &[8, 2], 1002);
    s.event(VIDEO, FOCUS, &[8, 7], 1003);
    assert_eq!(s.focused, 2);
    let yes = data;
    s.authority(0, &mut data, 3400).unwrap();
    assert!(!s.active(3400));
    s.event(VIDEO, FOCUS, &[8, 1], 3500);
    data = yes;
    s.authority(0, &mut data, 4000).unwrap();
    assert!(!s.active(5000));
    assert!(s.active(5001));
    s.high = false;
    assert!(!s.active(5001));
}
fn audio(s: &mut State, base: i64, lag: i32, tick: i64, now: i64) {
    s.sync
        .audio(base + now * tick, now, lag, &s.media.options, &mut s.count);
}
fn release(s: &mut State, local: i64, t: i64) -> i32 {
    s.sync.release(
        77,
        local,
        t,
        &s.media.options,
        &s.video.options,
        &mut s.count,
    )
}

#[test]
fn focus_hints_are_scoped_and_one_shot() {
    let mut s = parked();
    let mut row = [0; 24];
    s.event(4, FOCUS, &[8, 2], 200);
    assert_eq!(s.poll(&mut row, 200).unwrap() & 6, 0);
    s.event(1, FOCUS, &[8, 2], 201);
    assert_eq!(s.poll(&mut row, 201).unwrap() & 6, 4);
    assert_eq!(s.poll(&mut row, 300).unwrap() & 6, 0);
    assert!(!s.active(301));
    s.event(1, FOCUS, &[8, 1], 500);
    assert_eq!(s.poll(&mut row, 600).unwrap() & 6, 2);
    assert_eq!(s.poll(&mut row, 700).unwrap() & 6, 0);
    assert_eq!((row[21], row[22]), (1, 2));
    assert_eq!(s.poll(&mut row[..23], 900), None);
    s.so = false;
    assert!(!s.active(1000));
}

#[test]
fn projected_heartbeats_are_not_new_critical_ui() {
    let mut s = parked();
    let mut row = [0; 32];
    let mut wakes = 0;
    let mut active = 0;
    for t in (100..=60_100).step_by(250) {
        // The phone repeats its current display approximately once a second.
        if (t - 100) % 1000 == 0 {
            s.event(VIDEO, FOCUS, &[8, 1], t);
        }
        if s.poll(&mut row, t).unwrap() & 6 == 2 {
            wakes += 1;
        }
        row[..6].copy_from_slice(&[0, 1, 0, 65, 1, 0]);
        s.authority(0, &mut row, t).unwrap();
        active += i32::from(s.active(t));
        if t <= 1600 {
            assert!(!s.active(t));
        }
    }
    assert_eq!((wakes, active), (1, 234));
    // A real change still immediately cancels playback. Each native hint
    // may also cancel a newly created, outstanding automatic entry.
    for t in [60_101, 61_102] {
        s.event(VIDEO, FOCUS, &[8, 2], t);
        assert_eq!(s.poll(&mut row, t).unwrap() & 6, 4);
        assert!(!s.active(t));
    }
    s.event(VIDEO, FOCUS, &[8, 1], 62_102);
    assert_eq!(s.poll(&mut row, 62_102).unwrap() & 6, 2);
    s.event(VIDEO, FOCUS, &[8, 1], 63_101);
    row[..6].copy_from_slice(&[0, 1, 0, 65, 1, 0]);
    s.authority(0, &mut row, 63_601).unwrap();
    assert!(!s.active(63_602));
    assert!(s.active(63_603));
}

#[test]
fn a_steady_focus_preserves_pending_video_but_not_a_bad_signal_or_stale_grant() {
    for focus in [0, 1] {
        let mut s = parked();
        s.event(VIDEO, FOCUS, &[8, focus], 100);
        let mut row = [0; 32];
        row[..6].copy_from_slice(&[0, 1, 0, 65, 1, 0]);
        s.authority(0, &mut row, 1700).unwrap();
        assert!(s.active(1800));
        for t in [1980, 2000, 2020, 2040, 2060, 2080] {
            audio(&mut s, 2_000_000, 70, 1000, t);
        }
        s.sync.enqueue(77, 1, 4_060_000, 2071);
        assert_eq!(release(&mut s, 1, 2080), 0);
        s.sync.enqueue(77, 2, 4_080_000, 2084);
        s.event(VIDEO, FOCUS, &[8, focus], 2095);
        assert!(s.active(2100));
        assert!(release(&mut s, 2, 2100) > 0);
        assert_eq!(s.count.missing, 0);
        s.event(VIDEO, FOCUS, &[8, focus], 3080);
        assert!(!s.active(3080)); // No vehicle sample since 1700.
        row[..6].copy_from_slice(&[0, 1, 0, 65, 1, 0]);
        s.authority(0, &mut row, 3100).unwrap();
        assert!(s.active(3100));
        s.event(VIDEO, FOCUS, &[8, 7], 3110);
        assert!(!s.active(3110));
        assert_eq!(s.poll(&mut row, 3110).unwrap() & 6, 0);
        row[..6].copy_from_slice(&[0, 1, 0, 65, 1, 0]);
        s.authority(0, &mut row, 5110).unwrap();
        assert!(!s.active(5110));
        s.event(VIDEO, FOCUS, &[8, focus], 5115);
        assert!(!s.active(5116));
    }
}

#[test]
fn seek_duplicate_delay_and_codec_replacement_do_not_reuse_a_frame() {
    let mut s = parked();
    let base = 7_200_000_000;
    for i in 0..15 {
        audio(&mut s, base, 100, 1000, 20 * i);
    }
    s.sync.enqueue(77, 257, base + 250_000, 270);
    assert_eq!(release(&mut s, 257, 285), 0);
    s.sync.enqueue(77, 258, base + 280_000, 285);
    assert_eq!(release(&mut s, 258, 300), 23);
    assert_eq!(release(&mut s, 258, 301), 0);
    s.sync.enqueue(78, 259, base + 310_000, 320);
    assert_eq!(release(&mut s, 259, 333), 0);
    for _ in 0..2 {
        s.sync.enqueue(77, 260, base + 340_000, 350);
    }
    assert_eq!(release(&mut s, 260, 354), 0);
    s.sync.enqueue(77, 261, base + 9_000_000, 355);
    assert_eq!(release(&mut s, 261, 362), 0);
    s.sync.enqueue(77, 262, base + 370_000, 375);
    assert_eq!(release(&mut s, 262, 1024), 0);
    for lag in [-1, 301, 50000] {
        audio(&mut s, base, lag, 1000, 1050);
        s.sync.enqueue(77, 16, base + 1050000, 1050);
        assert_eq!(release(&mut s, 16, 1052), 0);
    }
}

#[test]
fn realistic_two_clocks_converge_without_a_fixed_sleep_or_audio_delay() {
    // 30 fps pictures and packetized audio. Feed measured completion time
    // back into the next release, including jitter and occasional holes.
    for unit in [1, 1000, 1_000_000] {
        for latency in [10, 50, 90, 150] {
            let mut s = parked();
            let base = 5_000_000_000i64;
            let (mut ia, mut elapsed, mut worst, mut error_sum, mut paced) = (0, 0, 0, 0, 0);
            for i in 0..1800 {
                let pts = i * 1000 / 30;
                let jitter = (i * 7) % 9;
                let t = (pts + 21 + jitter).max(elapsed + 1);
                while ia <= t {
                    audio(&mut s, base, latency, unit, ia);
                    ia += 20;
                }
                let codec_time = 1_000_000_000_000 + pts * 1000;
                s.sync.enqueue(77, codec_time, base + pts * unit, t - 8);
                let delay = release(&mut s, codec_time, t);
                assert!((0..=62).contains(&delay));
                elapsed = t + i64::from(delay);
                if delay > 0 {
                    paced += 1;
                }
                let residual = pts + latency as i64 - elapsed;
                if i > 20 {
                    worst = worst.max(residual);
                    error_sum += residual.abs();
                }
            }
            std::println!(
                "ticks/ms={unit} input={latency} corrected={paced} mae={} max_late_audio={worst}",
                error_sum / 1779
            );
            if latency == 10 {
                assert_eq!(paced, 0);
            } else {
                assert!(paced > 0);
                assert!(worst <= if latency > 90 { 70 } else { 20 }, "{worst}");
            }
        }
    }
}

#[test]
fn fixed_input_timeline_accounts_for_decode_backlog_and_refresh_jitter() {
    // Arrival and decode timestamps are independent of our previous wait.
    // 10 min of 48 kHz AAC, 44.1 kHz AAC and 10/20 ms PCM at 24..60 fps.
    // The oracle knows when the audio will play. The playout code only
    // gets the noisy fill measurement immediately before a write.
    for (samples, rate) in [
        (1024i64, 48000i64),
        (1024, 44100),
        (960, 48000),
        (480, 48000),
    ] {
        for fps in [24i64, 30, 60] {
            let (mut orig, mut after, mut total, mut pauses) = (0i64, 0i64, 0i64, 0i64);
            let mut s = parked();
            let mut ai = 0;
            let base = 5_000_000_000i64;
            let mut done = 0i64;
            let mut max_us = 0;
            let mut worst = 0;
            let mut over_cap = 0;
            let mut n_over = 0;
            for i in 0..(600 * fps) {
                let pts = i * 1_000_000 / fps;
                let phase = (pts / 30_000_000) % 5;
                let lag = [75, 95, 64, 36, 150][phase as usize];
                let input = pts / 1000 + 26 + ((i * 17) % 11);
                let decoded = input + 4 + (i * 7) % 9;
                let t = decoded.max(done + 1);
                let mut auth = [0i32; 24];
                auth[..5].copy_from_slice(&[0, 1, 0, 65, 1]);
                if t - s.guard > 240 {
                    s.authority(0, &mut auth, t).unwrap();
                }
                assert!(s.active(t));
                loop {
                    let us = ai * samples * 1_000_000 / rate;
                    let wall = us / 1000 + 9 + (ai * 7) % 8;
                    if wall > t {
                        break;
                    }
                    let audio_lag = [75, 95, 64, 36, 150][((us / 30_000_000) % 5) as usize];
                    let measure = audio_lag + us / 1000 - wall + (ai * 3) % 7 - 3;
                    s.sync.audio(
                        base + us,
                        wall,
                        measure as i32,
                        &s.media.options,
                        &mut s.count,
                    );
                    ai += 1;
                }
                let local = 87_000_000_000 + input * 1000;
                s.sync.enqueue(77, local, base + pts, input);
                let d = i64::from(release(&mut s, local, t));
                assert!((0..=70).contains(&d));
                assert!(t + d - input <= 70 || d == 0, "age={} wait={d}", t - input);
                done = t + d;
                if d != 0 {
                    s.sync.applied(&mut s.count, d as i32, true);
                    pauses += 1
                }
                let expected = pts / 1000 + lag;
                if pts % 30_000_000 > 1_000_000 {
                    let err = (expected - done).abs();
                    if lag <= 95 {
                        total += 1;
                        orig += (expected - decoded).abs();
                        after += err;
                        worst = worst.max(err);
                        if lag == 36 {
                            max_us = max_us.max(d);
                        }
                    } else {
                        over_cap += err;
                        n_over += 1;
                    }
                }
            }
            std::println!("rate={rate} samples={samples} fps={fps} seconds=600 paced={pauses} in_budget_frames={total} before_us={} after_us={} worst_ms={worst} over_cap_frames={n_over} over_cap_after_us={}",orig*1000/total,after*1000/total,over_cap*1000/n_over);
            assert_eq!(i64::from(s.count.completed), pauses);
            assert_eq!(s.count.aborted, 0);
            assert_eq!(s.count.samples, s.count.paired);
            assert!(s.count.input > s.count.output && s.count.limited > 0);
            assert!(after * 3 < orig && worst < 24 && max_us == 0);
            assert!(
                2 * after < 3 * total,
                "average >= 1.5 ms on the fixed in-budget trace"
            );
            assert!(over_cap > n_over * 30); // the 70 ms display cap is real
        }
    }
}

#[test]
fn identical_options_do_not_erase_queued_frames_or_audio_history() {
    let mut s = parked();
    for t in [100, 120, 140, 160, 180, 200] {
        audio(&mut s, 2_000_000, 70, 1000, t);
    }
    s.sync.enqueue(77, 1, 2_180_000, 191);
    assert_eq!(release(&mut s, 1, 200), 0);
    s.sync.enqueue(77, 2, 2_200_000, 204);
    s.event(AAC, OPTIONS, &media(), 205);
    s.event(VIDEO, OPTIONS, &video(), 206);
    assert!(release(&mut s, 2, 220) > 0);
    assert_eq!(s.count.missing, 0);
    // A new option set (or a new stream) *is* a playout boundary.
    s.sync.enqueue(77, 3, 2_220_000, 221);
    s.event(AAC, OPTIONS, &[16, 0], 222);
    assert_eq!(release(&mut s, 3, 240), 0);
    assert_eq!(s.count.missing, 1);
}

#[test]
fn pending_video_cannot_reuse_an_invalidated_audio_clock() {
    for fail in [-1, 301, 501] {
        let mut s = parked();
        for k in 0..8 {
            audio(&mut s, 5_000_000, 80, 1000, 20 * k);
        }
        s.sync.enqueue(77, 1, 5_130_000, 144);
        assert_eq!(release(&mut s, 1, 150), 0);
        s.sync.enqueue(77, 2, 5_200_000, 158);
        audio(&mut s, 5_000_000, fail, 1000, 160);
        for k in 17..=21 {
            audio(&mut s, 5_000_000, 80, 1000, 10 * k);
        }
        assert_eq!(release(&mut s, 2, 216), 0);
        assert_eq!(s.count.missing, 1);
    }
}

#[test]
fn replacing_the_audio_track_or_jump_discards_the_previous_deadline() {
    for (owner, pts, lag) in [(1, 3_400_000, 60), (1, 3_220_000, 185), (2, 3_220_000, 60)] {
        let mut s = parked();
        for i in 0..11 {
            s.audio(1, 3_000_000 + i * 20_000, 20 * i, 60);
        }
        s.sync.enqueue(77, 1, 3_180_000, 194);
        assert_eq!(release(&mut s, 1, 200), 0);
        s.sync.enqueue(77, 2, 3_220_000, 208);
        s.audio(owner, pts, 220, lag);
        assert_eq!(release(&mut s, 2, 224), 0);
        assert_eq!(s.count.missing, 1);
    }
}

#[test]
fn no_delayed_entry_on_a_late_or_low_version_focus_hint() {
    for (version, at, expected) in [
        (true, 199, 0),
        (true, 200, 2),
        (true, 1700, 2),
        (true, 1701, 0),
        (false, 201, 0),
    ] {
        let mut state = parked();
        state.high = version;
        let mut row = [0; 32];
        state.event(VIDEO, FOCUS, &[8, 1], 200);
        assert_eq!(
            state.poll(&mut row, at).unwrap() & 6,
            expected,
            "high={version} {at}"
        );
        assert_eq!(state.poll(&mut row, 201).unwrap() & 6, 0);
    }
}

#[test]
fn shutdown_forgets_unhandled_focus_and_invalidates_prior_authority_ticket() {
    let _guard = SERIAL.lock().unwrap_or_else(|p| p.into_inner());
    let mut row = [0; 32];
    let old = CELL
        .with(true, |s| {
            let stamp = s.generation;
            s.high = true;
            s.event(VIDEO, FOCUS, &[8, 1], 100);
            stamp
        })
        .unwrap();
    assert_eq!(bridge(217, &mut row, 0, 110), Some(1));
    assert_eq!(row[22], 1);
    assert_eq!(bridge(215, &mut row, 0, 120).unwrap() & 6, 0);
    assert_ne!(row[0] as u32, old);
    assert_eq!(row[22], 0);
    assert_eq!(bridge(216, &mut row, i64::from(old), 140), None);
}

// Re-enter deterministically while an OEM frame owns the short state lock.
static SERIAL: std::sync::Mutex<()> = std::sync::Mutex::new(());

fn raw_parked(row: &mut [i32; 32]) {
    row[..6].copy_from_slice(&[0, 1, 0, 1, 1, 0]);
    row[6..13].copy_from_slice(&[1, 0, 0, 0, 0, 0, 1]);
    row[13..20].copy_from_slice(&[1, 0, 0, 0, 0, 0, 1]);
    row[20..].fill(1);
}

#[test]
fn a_stalled_binder_read_cannot_rearm_a_parked_screen() {
    for (sample, expected) in [
        (None, 5),
        (Some(4999), 5),
        (Some(5000), 0),
        (Some(6250), 0),
        (Some(6251), 5),
    ] {
        let mut raw = [0; 32];
        raw_parked(&mut raw);
        assert_eq!(collect_view(&mut raw, 5000, sample), Some(expected));
        raw_parked(&mut raw);
        assert_eq!(collect_view(&mut raw[..24], 5000, sample), Some(5));
    }
}

#[test]
fn two_complete_views_and_both_gpm_observations_are_mandatory() {
    let _guard = SERIAL.lock().unwrap_or_else(|p| p.into_inner());
    for i in 0..32 {
        for bad in [-1, 0, 1, 2] {
            let mut row = [0; 32];
            let generation = ready_cell(&mut row, 70);
            raw_parked(&mut row);
            let allowed = row[i] == bad;
            row[i] = bad;
            assert_eq!(bridge(216, &mut row, generation, 70), Some(1));
            assert_eq!(row[8] != 0, allowed, "input {i} value {bad}");
            assert_eq!(ACTIVE.load(Ordering::Acquire), allowed);
        }
    }
    let mut row = [0; 32];
    let generation = ready_cell(&mut row, 80);
    raw_parked(&mut row);
    // Even the old normalized mask must not bypass a failed second check.
    row[3] = 65;
    row[13] = -1;
    assert_eq!(bridge(216, &mut row, generation, 80), Some(1));
    assert_eq!(row[8], 0);
}

fn ready_cell(row: &mut [i32; 32], now: i64) -> i64 {
    let generation = CELL
        .with(true, |s| {
            let gen = s.generation;
            *s = parked();
            s.generation = gen;
            ACTIVE.store(true, Ordering::Release);
            i64::from(gen)
        })
        .unwrap();
    assert_eq!(bridge(215, row, 0, now).unwrap() & 1, 1);
    raw_parked(row);
    generation
}

#[test]
fn a_parked_read_cannot_survive_an_intervening_pause_or_be_used_twice() {
    let _guard = SERIAL.lock().unwrap_or_else(|p| p.into_inner());
    let mut row = [0; 32];
    let generation = ready_cell(&mut row, 20);
    assert_eq!(bridge(230, &mut [], 0, 0), Some(1));
    assert_eq!(bridge(216, &mut row, generation, 20), None);
    assert!(!ACTIVE.load(Ordering::Acquire));
    assert_eq!(bridge(215, &mut row, 0, 31).unwrap() & 1, 1);
    raw_parked(&mut row);
    let mut repeated = row;
    assert_eq!(bridge(216, &mut row, generation, 31), Some(1));
    assert_eq!(bridge(216, &mut repeated, generation, 31), None);
    assert!(ACTIVE.load(Ordering::Acquire));
}

#[test]
fn a_contended_veto_revokes_current_pacing_and_keeps_the_streams() {
    let _guard = SERIAL.lock().unwrap_or_else(|p| p.into_inner());
    for at in 0..32 {
        let mut row = [0; 32];
        let generation = ready_cell(&mut row, 42);
        row[at] = -1;
        let captured = CELL.with(false, |_| {
            let answer = bridge(216, &mut row, generation, 42);
            (answer, ACTIVE.load(Ordering::Acquire))
        });
        assert_eq!(captured, Some((None, false)), "veto {at} was lost");
        let flags = bridge(215, &mut row, 0, 43).unwrap();
        assert_eq!(flags & 1, 1);
        assert_eq!(row[8], 0);
        raw_parked(&mut row);
        assert_eq!(bridge(216, &mut row, generation, 43), Some(1));
        assert_eq!(row[8], 1);
    }
}

#[test]
fn decoder_replacement_invalidates_both_queued_frames_and_previous_delay() {
    let mut s = parked();
    for i in 0..11 {
        audio(&mut s, 5_000_000, 80, 1000, 20 * i);
    }
    s.sync.enqueue(77, 1, 5_180_000, 194);
    assert_eq!(release(&mut s, 1, 200), 0);
    s.sync.enqueue(77, 2, 5_210_000, 208);
    s.sync.enqueue(78, 3, 5_220_000, 210);
    let delay = s
        .sync
        .release(78, 3, 224, &s.media.options, &s.video.options, &mut s.count);
    assert_eq!(delay, 0, "first image belongs to another decoder");
    assert_eq!(
        release(&mut s, 2, 225),
        0,
        "the old image must not advance the clock"
    );
    assert_eq!(s.count.missing, 1);
}

#[test]
fn a_dry_music_queue_cannot_hold_the_picture_during_a_stall() {
    for step in [10, 20] {
        let mut s = parked();
        for t in (0..=200).step_by(step) {
            audio(&mut s, 5_000_000, 60, 1000, t);
        }
        s.sync.enqueue(77, 1, 5_180_000, 194);
        assert_eq!(release(&mut s, 1, 200), 0);
        s.sync.enqueue(77, 2, 5_290_000, 298);
        assert_eq!(
            release(&mut s, 2, 307),
            0,
            "no audio since the device ran dry"
        );
        for t in (320..=460).step_by(step) {
            audio(&mut s, 5_000_000, 60, 1000, t);
        }
        s.sync.enqueue(77, 3, 5_440_000, 454);
        assert_eq!(release(&mut s, 3, 460), 0);
        s.sync.enqueue(77, 4, 5_470_000, 483);
        assert!(release(&mut s, 4, 489) > 0, "fresh audio should relock");
    }
}

#[test]
fn a_picture_can_only_wait_for_audio_already_queued() {
    // Last write at 200 ms, 60 ms of measured latency, one block and
    // the 5 ms timing allowance. No next audio callback is guaranteed.
    for step in [10, 20] {
        let end = 200 + 60 + step + 5;
        for remaining in 0..=20 {
            for unit in [1, 1000, 1_000_000] {
                let mut s = parked();
                for t in (0..=200).step_by(step as usize) {
                    audio(&mut s, 5_000_000, 60, unit, t);
                }
                s.sync.enqueue(77, 1, 5_000_000 + 180 * unit, 194);
                assert_eq!(release(&mut s, 1, 200), 0);
                let at = end - remaining;
                s.sync.enqueue(77, 2, 5_000_000 + 290 * unit, at - 1);
                let delay = release(&mut s, 2, at);
                assert!((0..=remaining).contains(&i64::from(delay)),
                    "queue left {remaining}, requested {delay}ms, block {step}ms, unit {unit}");
                if remaining > 0 {
                    assert!(delay > 0);
                }
            }
        }
    }
}

#[test]
fn guide_hints_survive_a_video_veto_and_never_activate_playout() {
    let hints = Hints(AtomicU8::new(0));
    hints.voice(5, true);
    hints.voice(4, true);
    assert!(!hints.load(Ordering::Acquire));
    assert_eq!(hints.0.load(Ordering::Acquire), 2);
    hints.store(true, Ordering::Release);
    hints.voice(21, true);
    assert_eq!(hints.0.load(Ordering::Acquire), 7);
    hints.store(false, Ordering::Release);
    hints.voice(5, false);
    assert_eq!(hints.0.load(Ordering::Acquire), 4);
    hints.reset();
    assert_eq!(hints.0.load(Ordering::Acquire), 0);
}

// The phone supplied a 300 ms audio limit, 500 ms sync allowance and
// 40..70 ms renderer timing window. Model 8 KiB PCM writes from a 48 kHz
// stereo track. The timestamps and jitter are generated, never recorded PCM.
#[test]
fn near_full_pcm_and_long_positive_skew_still_converge() {
    let mut s = parked();
    let opt = s.media.options;
    let display = s.video.options;
    let mut ai = 0i64;
    let mut next_write = 0i64;
    let mut next_input = 0i64;
    let mut next_output = 0i64;
    let base = 37_000_000i64;
    let mut orig = 0i64;
    let mut err = 0i64;
    let mut samples = 0;
    let mut pending = std::collections::VecDeque::new();
    // Drive decoder input/output as two independent workers. Source clocks
    // continue advancing when either of them is paced.
    let mut vi = 0i64;
    for now in 0..12_000i64 {
        if now >= next_write {
            let us = ai * 2048 * 1_000_000 / 48_000;
            let lag = if ai % 2 == 0 { 298 } else { 314 };
            let queued = (lag - 90) * 48;
            let observed = clock::Fill::measured(PCM, queued, 8192);
            s.sync
                .observe(base + us, now, lag, observed, &opt, &mut s.count);
            ai += 1;
            next_write = ai * 2048 * 1000 / 48000;
        }
        if now >= next_input && vi * 1000 / 30 <= now {
            let local = 1_800_000_000_000_000 + now * 1000;
            let phone = base + vi * 1_000_000 / 30 + 336_000;
            let ideal = vi * 1000 / 30 + 336 + 306;
            let delay = i64::from(s.sync.input_wait(
                clock::Video::new(77, local, phone, now),
                &opt,
                &display,
                &mut s.count,
            ));
            if delay > 0 {
                s.sync.input_applied(&mut s.count, delay as i32, true);
            }
            assert!((0..=70).contains(&delay));
            s.sync.enqueue(77, local, phone, now + delay);
            pending.push_back((local, now + delay + 14, ideal, delay));
            next_input = now + delay + 1;
            vi += 1;
        }
        if now >= next_output && pending.front().is_some_and(|p| p.1 <= now) {
            let Some((key, decoded, ideal, first)) = pending.pop_front() else {
                continue;
            };
            let wait = s.sync.release(77, key, now, &opt, &display, &mut s.count);
            assert!((0..=70).contains(&wait) && i64::from(wait) + first <= 100);
            if wait > 0 {
                s.sync.applied(&mut s.count, wait, true);
            }
            next_output = now + i64::from(wait).max(1);
            let elapsed = now + i64::from(wait);
            assert!(elapsed - decoded <= 56 || wait == 0);
            if now > 4000 {
                orig += 628;
                err += (ideal - elapsed).abs();
                samples += 1;
                assert!(elapsed <= ideal && elapsed >= ideal - 700);
            }
        }
    }
    std::println!("PCM snapshots={} output={} pairs={} missed={} completed={} steady samples={samples} raw_sum={orig} residual_sum={err}",s.count.audio,s.count.video,s.count.paired,s.count.missing,s.count.completed);
    std::println!(
        "input starts={} completed={} over={} max input age={}",
        s.count.starts,
        s.count.primed,
        s.count.over,
        s.count.max_hold
    );
    assert!(s.count.primed > 200 && s.count.over > 100 && s.count.max_hold <= 430);
    assert!(samples > 210 && s.count.paired > 300 && s.count.completed > 100 && err * 3 < orig);
}

#[test]
fn a_queue_measurement_is_not_permission_to_ignore_implausible_latency() {
    let mut s = parked();
    let opt = s.media.options;
    for (lag, frames, bytes, ok) in [
        (314, 0, 8192, false),
        (314, -1, 8192, false),
        (314, 0x7fffffff, 8192, false),
        (314, 17000, 8192, false),
        (314, 600, 8192, false),
        (314, 10000, 8191, false),
        (501, 12000, 8192, false),
        (314, 12000, 8192, true),
        (318, 14400, 8192, true),
    ] {
        let last = s.count.over;
        let fill = clock::Fill::measured(PCM, frames, bytes);
        s.sync.observe(1_000_000, 10, lag, fill, &opt, &mut s.count);
        assert_eq!(
            s.count.over != last,
            ok,
            "lag={lag} frames={frames} bytes={bytes}"
        );
    }
    assert!(clock::Fill::measured(5, 12000, 8192).is_none());
}

#[test]
fn decoder_input_hold_stops_on_stalls_clock_reversals_and_negative_or_unrelated_time() {
    for action in 0..12 {
        let mut s = parked();
        let opt = s.media.options;
        let display = s.video.options;
        for i in 0..20i64 {
            let now = i * 20;
            let remote = 5_000_000 + now * 1000;
            audio(&mut s, 5_000_000, 110, 1000, now);
            let f = clock::Video::new(77, i + 1, remote + 352000, now);
            let d = s.sync.input_wait(f, &opt, &display, &mut s.count);
            if d > 0 {
                s.sync.input_applied(&mut s.count, d, true);
            }
            s.sync.enqueue(77, i + 1, remote + 352000, now);
        }
        assert!(s.count.primed > 0);
        let mut opt = opt;
        let mut display = display;
        let mut f = clock::Video::new(77, 21, 5_752_000, 400);
        match action {
            0 => f.at = 1200,
            1 => f.remote -= 250_000,
            2 => f.remote += 3_000_000,
            3 => f.local = 20,
            4 => f.codec = 78,
            5 => opt.sync = false,
            6 => display.timing = Some(false),
            7 => opt.video_max = 55,
            8 => f.remote = 0,
            9 => s.sync.clear(),
            10 => s.audio(100, 5_410_000, 410, 110),
            _ => s.sync.audio(5_420_000, 420, -1, &opt, &mut s.count),
        }
        assert_eq!(
            s.sync.input_wait(f, &opt, &display, &mut s.count),
            0,
            "case {action}"
        );
    }
}

#[test]
fn expanded_telemetry_never_participates_in_parked_approval() {
    let _guard = SERIAL.lock().unwrap_or_else(|p| p.into_inner());
    for n in 0..=12 {
        let mut setup = [0; 32];
        let generation = ready_cell(&mut setup, 330);
        let mut words = [i32::MAX; 48];
        raw_parked(&mut setup);
        words[..32].copy_from_slice(&setup);
        if let Some(slot) = words[20..32].get_mut(n) {
            *slot = 0;
        }
        assert_eq!(bridge(216, &mut words, generation, 330), Some(1));
        assert_eq!(words[8], i32::from(n == 12), "window field {n}");
        assert_eq!(words[36], -1);
    }
}

// A slow output worker can stall a four-slot decoder. A single bad audio or
// video sample cannot give the input a second budget on the same timeline.
#[test]
fn a_short_clock_fault_cannot_spend_the_video_budget_twice() {
    #[derive(Debug, Clone, Copy)]
    enum Fault {
        AudioLag,
        DryQueue,
        Duplicate,
        ZeroTime,
        Jump,
        Early,
        Veto,
        Local,
    }
    use Fault::*;
    for fault in [AudioLag, DryQueue, Duplicate, ZeroTime, Jump, Early, Veto, Local] {
        let mut s = parked();
        let opt = s.media.options;
        let display = s.video.options;
        let base = 9_733_552_000_000i64;
        let (mut ai, mut vi) = (0i64, 0i64);
        let (mut input, mut output, mut peak) = (0, 0, 0);
        let mut pending = std::collections::VecDeque::new();
        for t in 0..35_000i64 {
            let time = 4_294_966_296 + t;
            let phase = t % 11_000;
            let veto = matches!(fault, Veto) && (3000..3025).contains(&phase);
            if t % 250 == 0 || phase == 3025 {
                let mut row = [0; 48];
                if veto {
                    s.withdraw(3);
                }
                row[..6].copy_from_slice(&[i32::from(veto), i32::from(!veto), 0, 65, 1, 0]);
                assert_eq!(s.authority(0, &mut row, time), Some(1));
            }
            assert_ne!(s.active(time), veto);
            let audio = ai * 1024 * 1000 / 48_000;
            if t >= audio + ai * 7 % 9 {
                let mut lag = (if ai % 2 == 0 { 298 } else { 314 }) - (t - audio) as i32;
                if matches!(fault, AudioLag) && ai % 280 == 130 {
                    lag = 701;
                }
                let depth = if matches!(fault, DryQueue) && ai % 400 == 55 {
                    0
                } else {
                    (lag - 90) * 48
                };
                let fill = clock::Fill::measured(AAC, depth, 337);
                if !veto {
                    s.audio_at(77, base + ai * 1024 * 1_000_000 / 48_000, time, lag, fill);
                }
                ai += 1;
            }
            let source = vi * 1000 / 60;
            if t >= input && t >= source + vi * 11 % 10 && pending.len() < 4 {
                let mut pts = base + vi * 1_000_000 / 60 + 336_000;
                let mut key = 7_602_744_122_000_000 + vi * 1027;
                if vi % 173 == 113 {
                    match fault {
                        Duplicate => pts = base + (vi - 1) * 1_000_000 / 60 + 336_000,
                        ZeroTime => pts = 0,
                        Jump => pts += 114_000,
                        Early => pts += 35_000,
                        Local => key -= 1027,
                        _ => {}
                    }
                }
                let first = if veto {
                    0
                } else {
                    s.sync.input_wait(
                        clock::Video::new(134, key, pts, time),
                        &opt,
                        &display,
                        &mut s.count,
                    )
                };
                if first > 0 {
                    s.sync.input_applied(&mut s.count, first, true);
                }
                let admit = t + i64::from(first);
                if !veto {
                    s.sync.enqueue(134, key, pts, time + i64::from(first));
                }
                pending.push_back((key, source, admit + 11 + vi * 17 % 9, first));
                input = admit + 1;
                vi += 1;
            }
            if t >= output && pending.front().is_some_and(|entry| entry.2 <= t) {
                let Some((key, source, _, first)) = pending.pop_front() else {
                    continue;
                };
                let wait = if veto {
                    0
                } else {
                    s.sync.release(134, key, time, &opt, &display, &mut s.count)
                };
                assert!(wait + first <= 100);
                if wait > 0 {
                    s.sync.applied(&mut s.count, wait, true);
                }
                output = t + i64::from(wait).max(1);
                peak = peak.max(t + i64::from(wait) - source);
            }
        }
        if matches!(fault, AudioLag | DryQueue) {
            assert!(s.count.bad_lag >= 4);
        }
        assert!(s.count.primed > 1000 && s.count.completed > 1000);
        assert!((480..=500).contains(&peak), "{fault:?} peak={peak}");
        assert!(s.count.max_hold <= opt.video_max - display.max);
    }
}

#[test]
fn queued_video_keys_cover_half_a_second_at_sixty_hz() {
    let mut s = parked();
    for frame in 1..=30 {
        s.sync.enqueue(77, frame, 5_000_000 + frame * 16_667, 100 + frame);
    }
    for frame in 1..=30 {
        assert_eq!(release(&mut s, frame, 140 + frame), 0);
    }
    assert_eq!(s.count.missing, 0);
    assert_eq!(release(&mut s, 1, 180), 0);
    assert_eq!(s.count.missing, 1);
}

#[test]
fn rollover_drops_parked_authority_and_pending_frames() -> Result<(), &'static str> {
    let mut slot = StaticSlot::Empty;
    let first = State::acquire(&mut slot, u32::MAX).ok_or("first session")?;
    *first = parked();
    first.generation = u32::MAX;
    first.sync.enqueue(77, 1, 5_000_000, 8);
    first.count.audio = 19;
    let same = State::acquire(&mut slot, u32::MAX).ok_or("same session")?;
    assert!(same.active(30));
    assert_eq!(same.count.audio, 19);
    let next = State::acquire(&mut slot, 0).ok_or("wrapped session")?;
    assert_eq!(next.generation, 0);
    assert!(!next.active(30));
    assert!(next.media.id.is_none() && next.video.id.is_none());
    assert_eq!((next.count.audio, next.count.depth, next.guard), (0, -1, -1));
    assert_eq!(release(next, 1, 31), 0);
    assert_eq!(next.count.missing, 1);
    Ok(())
}
