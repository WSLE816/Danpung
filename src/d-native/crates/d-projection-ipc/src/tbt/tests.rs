// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use crate::local::{now_ms, Fd};
use core::sync::atomic::Ordering;
use std::{
    io::{Read, Write},
    net::Shutdown,
    os::{fd::IntoRawFd, unix::net::UnixStream},
    thread,
    time::{Duration, Instant},
};

const WORDS: [i32; 9] = [13, 65535, 0x4392_4000, i32::MIN, -3, 15, 1, 40, -1];
const WIRE: [u8; 40] = [
    68, 84, 80, 49, 13, 0, 0, 0, 255, 255, 0, 0, 0, 64, 146, 67, 0, 0, 0, 128, 253, 255, 255, 255,
    15, 0, 0, 0, 1, 0, 0, 0, 40, 0, 0, 0, 255, 255, 255, 255,
];

fn pair() -> (Fd, UnixStream) {
    let (client, peer) = UnixStream::pair().unwrap();
    client.set_nonblocking(true).unwrap();
    peer.set_read_timeout(Some(Duration::from_secs(1))).unwrap();
    (unsafe { Fd::from_raw(client.into_raw_fd()) }, peer)
}
fn observed(mut peer: UnixStream) -> std::vec::Vec<u8> {
    let mut bytes = std::vec::Vec::new();
    peer.read_to_end(&mut bytes).unwrap();
    bytes
}
fn no_dial(state: &Sender) {
    assert_eq!(
        state.exchange(
            WORDS,
            || true,
            |_| panic!("unexpected second dial"),
            || true
        ),
        LOCAL
    );
}

#[test]
fn preserves_original_numeric_frame_and_clear_sentinels() {
    assert_eq!(encode(WORDS).as_flattened(), WIRE);
    let wipe = encode([0, 0, 0, 0, -1, 0, 0, 0, -1]);
    assert_eq!(&wipe.as_flattened()[20..24], &[255; 4]);
    assert_eq!(&wipe.as_flattened()[36..40], &[255; 4]);
    for (angle, dist) in [
        (0x8000_0000u32, 1u32),
        (0x7fc0_1234, 0xffc0_abcd),
        (0, 0x7f80_0000),
    ] {
        let mut fields = WORDS;
        fields[2] = angle as i32;
        fields[3] = dist as i32;
        let msg = encode(fields);
        assert_eq!(msg[3], angle.to_le_bytes());
        assert_eq!(msg[4], dist.to_le_bytes());
    }
}

#[test]
fn one_frame_per_call_only_receipt_zero_succeeds() {
    for ack in 0..=255u8 {
        let state = Sender::new();
        let (fd, mut peer) = pair();
        peer.write_all(b"DTR1").unwrap();
        peer.write_all(&[ack]).unwrap();
        let result = state.exchange(WORDS, || true, |_| Some(fd), || true);
        assert_eq!(observed(peer), WIRE);
        assert_eq!(
            result,
            match ack {
                0 => SENT,
                1 | 2 => LOCAL,
                4 => SUPERSEDED,
                _ => UNKNOWN,
            }
        );
        if ack > 2 && ack != 4 {
            no_dial(&state);
            let later = state.retry.load(Ordering::Acquire);
            assert!(later.saturating_sub(now_ms().unwrap()) > 4_000);
        } else {
            assert_eq!(state.retry.load(Ordering::Acquire), 0);
        }
    }
}

#[test]
fn declined_stale_transfer_never_sends_locally_or_blocks_the_next_event() {
    let state = Sender::new();
    for (ack, expected) in [(4, SUPERSEDED), (0, SENT)] {
        let (fd, mut peer) = pair();
        peer.write_all(b"DTR1").unwrap();
        peer.write_all(&[ack]).unwrap();
        let actual = state.exchange(WORDS, || true, |_| Some(fd), || true);
        assert_eq!(actual, expected);
        if ack == 4 {
            assert!(actual < 0);
        }
        assert_eq!(observed(peer), WIRE);
        assert_eq!(state.retry.load(Ordering::Acquire), 0);
    }
}

#[test]
fn first_cold_output_wrong_or_truncated_ready_stays_local() {
    let state = Sender::new();
    assert_eq!(state.exchange(WORDS, || true, |_| None, || true), LOCAL);
    for ready in [b"".as_slice(), b"D", b"DT", b"DTR", b"DTR2", b"DTP1"] {
        let (fd, mut peer) = pair();
        peer.write_all(ready).unwrap();
        peer.shutdown(Shutdown::Write).unwrap();
        assert_eq!(
            state.exchange(WORDS, || true, |_| Some(fd), || panic!("not ready")),
            LOCAL
        );
        assert!(observed(peer).is_empty());
        assert_eq!(state.retry.load(Ordering::Acquire), 0);
    }
}

#[test]
fn disabled_cooldown_withdrawal_interruption_and_reentrant_calls_never_send() {
    let state = Sender::new();
    assert_eq!(
        state.exchange(WORDS, || false, |_| panic!("disabled"), || true),
        LOCAL
    );
    no_dial(&state);
    assert!(
        state
            .retry
            .load(Ordering::Acquire)
            .saturating_sub(now_ms().unwrap())
            <= 1_000
    );
    state.retry.store(now_ms().unwrap() - 1, Ordering::Release);
    for cancelled in [true, false] {
        let (fd, mut peer) = pair();
        peer.write_all(b"DTR1").unwrap();
        let mut checks = 0;
        let result = state.exchange(
            WORDS,
            || {
                checks += 1;
                checks == 1 || cancelled
            },
            |_| {
                no_dial(&state);
                Some(fd)
            },
            || !cancelled,
        );
        assert_eq!(result, LOCAL);
        assert!(observed(peer).is_empty());
        assert_eq!(state.retry.load(Ordering::Acquire), 0);
    }
}

#[test]
fn deadline_covers_ready_and_commit_guard() {
    for stall in [0, 1, 2] {
        let state = Sender::new();
        let (fd, mut peer) = pair();
        if stall != 0 {
            peer.write_all(b"DTR1").unwrap();
        }
        let started = Instant::now();
        let result = state.exchange(
            WORDS,
            || true,
            |_| {
                if stall == 1 {
                    thread::sleep(Duration::from_millis(36));
                }
                Some(fd)
            },
            || {
                if stall == 2 {
                    thread::sleep(Duration::from_millis(36));
                }
                true
            },
        );
        assert_eq!(result, LOCAL);
        assert!(started.elapsed() >= Duration::from_millis(22));
        assert!(started.elapsed() < Duration::from_millis(650));
        let mut byte = [0; 1];
        assert!(!matches!(peer.read(&mut byte), Ok(n) if n!=0));
    }
}

#[test]
fn lost_ack_timeout_and_send_error_never_replay() {
    for stall in [0, 1, 2] {
        let state = Sender::new();
        let (fd, mut peer) = pair();
        peer.write_all(b"DTR1").unwrap();
        if stall == 0 {
            peer.shutdown(Shutdown::Write).unwrap();
        }
        if stall == 2 {
            peer.shutdown(Shutdown::Read).unwrap();
        }
        let started = Instant::now();
        let result = state.exchange(WORDS, || true, |_| Some(fd), || true);
        assert_eq!(result, UNKNOWN);
        if stall == 1 {
            assert!(started.elapsed() >= Duration::from_millis(70));
            assert!(started.elapsed() < Duration::from_millis(650));
        }
        if stall != 2 {
            assert_eq!(observed(peer), WIRE);
        }
        no_dial(&state);
    }
}

#[test]
fn scripted_25_and_75_ms_boundaries_preserve_single_submission() {
    // Keep real socket I/O out of the boundary race. Both frames are already
    // buffered. Only the last pre-commit and post-ack clock reads are scripted.
    for (ready, total, ack, expected) in [
        (24, 74, 0, SENT),
        (25, 74, 0, LOCAL),
        (26, 74, 0, LOCAL),
        (24, 75, 0, UNKNOWN),
        (24, 76, 0, UNKNOWN),
        (24, 74, 1, LOCAL),
        (24, 74, 2, LOCAL),
        (24, 75, 2, UNKNOWN),
        (24, 74, 3, UNKNOWN),
        (24, 74, 4, SUPERSEDED),
        (24, 75, 4, UNKNOWN),
        (-1, 74, 0, LOCAL),
    ] {
        let (fd, mut peer) = pair();
        peer.write_all(b"DTR1").unwrap();
        if ready == 24 {
            peer.write_all(&[ack]).unwrap();
        }
        let base = now_ms().unwrap().saturating_add(5_000);
        let mut ticks = [ready, total].into_iter();
        assert_eq!(
            transfer(
                base,
                WORDS,
                |_| Some(fd),
                || true,
                || ticks.next().map(|delta| base.saturating_add(delta))
            ),
            expected
        );
        let sent = observed(peer);
        assert_eq!(
            sent.as_slice(),
            if ready == 24 { WIRE.as_slice() } else { &[] }
        );
    }
}

#[test]
fn delayed_reply_cannot_be_used_for_the_following_clear() {
    let state = Sender::new();
    let (fd, mut peer) = pair();
    peer.write_all(b"DTR1").unwrap();
    assert_eq!(
        state.exchange(WORDS, || true, |_| Some(fd), || true),
        UNKNOWN
    );
    assert!(peer.write_all(&[0]).is_err());
    let clear = [0, 0, 0, 0, -1, 0, 0, 0, -1];
    assert_eq!(
        state.exchange(clear, || true, |_| panic!("cooldown"), || true),
        LOCAL
    );
    assert_eq!(observed(peer), WIRE);
    state.retry.store(0, Ordering::Release);
    let (fd, mut peer) = pair();
    peer.write_all(b"DTR1\0").unwrap();
    assert_eq!(state.exchange(clear, || true, |_| Some(fd), || true), SENT);
    assert_eq!(observed(peer), encode(clear).as_flattened());
}

#[test]
fn full_send_buffer_is_bounded_and_never_reconnected() {
    let state = Sender::new();
    let (mut client, mut peer) = UnixStream::pair().unwrap();
    client.set_nonblocking(true).unwrap();
    while client.write(&[0; 4096]).is_ok() {}
    let fd = unsafe { Fd::from_raw(client.into_raw_fd()) };
    peer.write_all(b"DTR1").unwrap();
    let started = Instant::now();
    assert_eq!(
        state.exchange(WORDS, || true, |_| Some(fd), || true),
        UNKNOWN
    );
    assert!(started.elapsed() >= Duration::from_millis(70));
    assert!(started.elapsed() < Duration::from_millis(650));
    no_dial(&state);
}
