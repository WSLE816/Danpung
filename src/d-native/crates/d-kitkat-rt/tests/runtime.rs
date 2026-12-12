// SPDX-License-Identifier: GPL-3.0-or-later
use d_kitkat_rt::{AllocErr, FallibleBox, FallibleVec, FixedVec, SeqLock, SpscRing};

#[test]
fn heap_capacity_alignment_and_failure() -> Result<(), AllocErr> {
    #[repr(align(4096))]
    #[derive(Clone, Copy, Debug, Eq, PartialEq)]
    struct Page(u8);
    let mut v = FallibleVec::try_with_capacity(1)?;
    v.try_push(Page(17))?;
    let first = v.as_ptr();
    v.try_extend_from_slice(&[Page(23), Page(33)])?;
    assert_ne!(v.as_ptr(), first);
    assert_eq!(v.as_ptr() as usize & 4095, 0);
    assert_eq!(v.pop(), Some(Page(33)));
    v.try_shrink_to_fit()?;
    let saved = v.as_ptr();
    assert_eq!(v.try_set_capacity(usize::MAX), Err(AllocErr));
    assert_eq!(v.try_set_capacity(1), Err(AllocErr));
    assert_eq!(v.as_ptr(), saved);
    assert_eq!(v.capacity(), 2);
    assert_eq!(v.as_slice(), &[Page(17), Page(23)]);
    assert_eq!(*FallibleBox::try_new(Page(91))?, Page(91));
    Ok(())
}
#[test]
fn fixed_capacity_failure_is_atomic() -> Result<(), AllocErr> {
    let mut v = FixedVec::<_, 3>::try_new()?;
    v.try_push(1)?;
    v.try_push(2)?;
    assert_eq!(v.try_extend_from_slice(&[3, 4]), Err(AllocErr));
    assert_eq!(v.as_slice(), &[1, 2]);
    v.try_push(3)?;
    assert_eq!(v.try_push(4), Err(AllocErr));
    assert_eq!(v.pop(), Some(3));
    let mut empty = FixedVec::<u8, 0>::try_new()?;
    assert_eq!(empty.try_push(1), Err(AllocErr));
    Ok(())
}
#[test]
fn owned_and_zero_size_drops() -> Result<(), AllocErr> {
    use std::sync::atomic::{AtomicUsize, Ordering};
    static DROPS: AtomicUsize = AtomicUsize::new(0);
    struct Count;
    impl Drop for Count {
        fn drop(&mut self) {
            DROPS.fetch_add(1, Ordering::SeqCst);
        }
    }
    {
        let mut v = FallibleVec::try_new()?;
        for _ in 0..12 {
            v.try_push(Count)?;
        }
        let _box = FallibleBox::try_new(Count)?;
        let mut fixed = FixedVec::<_, 2>::new();
        fixed.try_push(Count)?;
        let mut ring = SpscRing::<_, 2>::new();
        assert!(ring.split().0.try_push(Count).is_ok());
        assert_eq!(DROPS.load(Ordering::SeqCst), 0);
    }
    assert_eq!(DROPS.load(Ordering::SeqCst), 15);
    Ok(())
}
#[test]
fn sequence_snapshots_under_contention() {
    let s = SeqLock::new([0, 0]);
    std::thread::scope(|scope| {
        scope.spawn(|| {
            for n in 1..20000 {
                assert!(s.try_publish([n, n]));
            }
        });
        for _ in 0..20000 {
            if let Some([a, b]) = s.try_read() {
                assert_eq!(a, b);
            }
        }
    });
    assert_eq!(s.try_read(), Some([19999, 19999]));
}
#[test]
fn ring_wraps_at_non_power_of_two_capacity() {
    let mut ring = SpscRing::<u32, 3>::new();
    let (mut tx, mut rx) = ring.split();
    assert_eq!(rx.pop(), None);
    for n in 0..3 {
        assert!(tx.try_push(n).is_ok());
    }
    assert_eq!(tx.try_push(4), Err(4));
    for n in 0..3 {
        assert_eq!(rx.pop(), Some(n));
    }
    std::thread::scope(|scope| {
        scope.spawn(move || {
            for n in 0..2048 {
                while tx.try_push(n).is_err() {
                    std::thread::yield_now();
                }
            }
        });
        for n in 0..2048 {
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
