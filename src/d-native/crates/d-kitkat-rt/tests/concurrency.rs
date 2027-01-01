// SPDX-License-Identifier: GPL-3.0-or-later
// 시험 코드는 출고 --lib 린트(-F) 대상이 아니다. 단언 실패는 패닉이 의도다.
#![allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]
use d_kitkat_rt::{DiagRing, MultiChannelRing, SeqLock, SpscRing};
use std::sync::atomic::{AtomicBool, Ordering};

#[test]
fn seqlock_many_readers_never_observe_torn_snapshots() {
    let s = SeqLock::new([0u32; 8]);
    let done = AtomicBool::new(false);
    // Let each reader observe a non-zero publication even when WSL runs
    // the writer's whole loop in a single time slice.
    let published = std::sync::Barrier::new(4);
    let sampled = std::sync::Barrier::new(4);
    std::thread::scope(|scope| {
        scope.spawn(|| {
            let first = s.try_publish([1; 8]);
            published.wait();
            sampled.wait();
            assert!(first);
            for n in 2..50_000u32 {
                assert!(s.try_publish([n; 8]));
            }
            done.store(true, Ordering::Release);
        });
        for _ in 0..3 {
            scope.spawn(|| {
                published.wait();
                let first = s.read_bounded(64);
                sampled.wait();
                assert_eq!(first, Some([1; 8]));
                let mut last = 1;
                while !done.load(Ordering::Acquire) {
                    if let Some(v) = s.read_bounded(64) {
                        assert!(v.iter().all(|x| *x == v[0]), "찢어진 스냅숏 {v:?}");
                        assert!(v[0] >= last, "시대 역행 {} < {last}", v[0]);
                        last = v[0];
                    }
                }
                assert_eq!(s.read_bounded(0), Some([49_999; 8]));
            });
        }
    });
    assert_eq!(s.read_bounded(0), Some([49_999; 8]));
}

#[test]
fn concurrent_publishers_never_interleave() {
    let s = SeqLock::new([0u32; 4]);
    std::thread::scope(|scope| {
        for t in 1..=4u32 {
            let s = &s;
            scope.spawn(move || {
                for _ in 0..20_000 {
                    // 경쟁에서 진 게시자는 기다리지 않고 false를 받는다.
                    let _ = s.try_publish([t; 4]);
                }
            });
        }
        scope.spawn(|| {
            for _ in 0..40_000 {
                if let Some(v) = s.try_read() {
                    assert!(v.iter().all(|x| *x == v[0]), "{v:?}");
                }
            }
        });
    });
}

static SHARED: SpscRing<u32, 5> = SpscRing::new();

#[test]
fn static_ring_one_shot_split_across_threads() {
    let (mut tx, mut rx) = SHARED.try_split().expect("첫 분리");
    assert!(SHARED.try_split().is_none());
    assert!(SHARED.try_producer().is_none());
    assert!(SHARED.try_consumer().is_none());
    std::thread::scope(|scope| {
        scope.spawn(move || {
            for n in 0..10_000 {
                while tx.try_push(n).is_err() {
                    std::thread::yield_now();
                }
            }
        });
        for n in 0..10_000 {
            let v = loop {
                if let Some(v) = rx.pop() {
                    break v;
                }
                std::thread::yield_now();
            };
            assert_eq!(v, n);
        }
    });
}

/// 불변 'static 컨텍스트에 놓인 진단 링에 OEM 스레드 4개(Rtsp/Screen/Audio/KeepAlive)가
/// 동시에 기록하고 단일 소비자가 채널별 순서를 보존해 비운다.
static DIAG: DiagRing<(u32, u32), 16> = MultiChannelRing::new();

#[test]
fn four_channel_diag_ring_stress() {
    const PER: u32 = 30_000;
    let mut reader = DIAG.try_reader().expect("소비자");
    assert!(DIAG.try_reader().is_none(), "소비자는 하나");
    assert_eq!(DIAG.channels(), 4);
    let before = DIAG.drops();
    assert!(DIAG.try_push(4, (9, 9)).is_err(), "범위 밖 채널");
    assert_eq!(DIAG.drops(), before + 1, "거절 계수");
    std::thread::scope(|scope| {
        for ch in 0..4u32 {
            scope.spawn(move || {
                for n in 0..PER {
                    while DIAG.try_push(ch as usize, (ch, n)).is_err() {
                        std::thread::yield_now();
                    }
                }
            });
        }
        let mut next = [0u32; 4];
        let mut total = 0;
        while total < 4 * PER {
            match reader.pop() {
                Some((ch, (tag, n))) => {
                    assert_eq!(ch as u32, tag);
                    assert_eq!(n, next[ch], "채널 {ch} 순서");
                    next[ch] += 1;
                    total += 1;
                }
                None => std::thread::yield_now(),
            }
        }
        assert_eq!(next, [PER; 4]);
    });
    assert!(reader.pop().is_none());
    drop(reader);
    assert!(DIAG.try_reader().is_some(), "소비자 가드 반납 뒤 재청구");
}

/// 같은 채널 동시 기록은 UB가 아니라 거절이다. 보존 법칙(성공 수 == 꺼낸 수,
/// 성공 + 거절 == 시도)으로 두 생산자가 한 슬롯을 덮어쓰고 둘 다 성공하는 기록 유실을 잡는다.
#[test]
fn same_channel_contention_drops_instead_of_racing() {
    const THREADS: u64 = 4;
    const PER: u64 = 20_000;
    for _ in 0..5 {
        let ring = MultiChannelRing::<u64, 64, 2>::new();
        let mut reader = ring.try_reader().unwrap();
        let mut last = [None::<u64>; THREADS as usize];
        let mut popped = 0u64;
        let mut check = |(ch, v): (usize, u64)| {
            assert_eq!(ch, 0);
            let t = (v >> 32) as usize;
            let n = v & 0xffff_ffff;
            assert!(last[t].is_none_or(|p| n > p), "스레드 {t} 역순");
            last[t] = Some(n);
            popped += 1;
        };
        let pushed: u64 = std::thread::scope(|scope| {
            let workers: Vec<_> = (0..THREADS)
                .map(|t| {
                    let ring = &ring;
                    scope.spawn(move || {
                        (0..PER)
                            .filter(|n| ring.try_push(0, (t << 32) | n).is_ok())
                            .count() as u64
                    })
                })
                .collect();
            while !workers.iter().all(|w| w.is_finished()) {
                if let Some(item) = reader.pop() {
                    check(item);
                }
            }
            workers.into_iter().map(|w| w.join().unwrap()).sum()
        });
        while let Some(item) = reader.pop() {
            check(item);
        }
        assert_eq!(pushed, popped, "성공한 기록은 모두 꺼내져야 한다");
        assert_eq!(
            pushed + u64::from(ring.drops()),
            THREADS * PER,
            "성공 + 거절 == 시도"
        );
    }
}
