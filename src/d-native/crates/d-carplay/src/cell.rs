// SPDX-License-Identifier: GPL-3.0-or-later
//! Short, in-memory critical sections. Do not call CoreFoundation, OEM
//! callbacks or blocking operations while borrowing the protected value.

use core::{
    cell::UnsafeCell,
    hint,
    mem::MaybeUninit,
    sync::atomic::{AtomicU32, Ordering},
};

struct Release<'a> {
    state: &'a AtomicU32,
    next: u32,
}

impl Drop for Release<'_> {
    fn drop(&mut self) {
        self.state.store(self.next, Ordering::Release);
    }
}

pub struct Spin<T> {
    lock: AtomicU32,
    value: UnsafeCell<T>,
}

// SAFETY: exactly one owner enters access at a time. The Acquire/Release pair
// transfers that exclusive borrow across threads, hence T must be Send.
unsafe impl<T: Send> Sync for Spin<T> {}

impl<T> Spin<T> {
    pub const fn new(value: T) -> Self {
        Self {
            lock: AtomicU32::new(0),
            value: UnsafeCell::new(value),
        }
    }

    pub fn with<R>(&self, f: impl FnOnce(&mut T) -> R) -> R {
        while self
            .lock
            .compare_exchange_weak(0, 1, Ordering::Acquire, Ordering::Relaxed)
            .is_err()
        {
            while self.lock.load(Ordering::Relaxed) != 0 {
                hint::spin_loop();
            }
        }
        self.access(f)
    }

    pub fn try_with<R>(&self, f: impl FnOnce(&mut T) -> R) -> Option<R> {
        self.lock
            .compare_exchange(0, 1, Ordering::Acquire, Ordering::Relaxed)
            .ok()?;
        Some(self.access(f))
    }

    fn access<R>(&self, f: impl FnOnce(&mut T) -> R) -> R {
        let _unlock = Release {
            state: &self.lock,
            next: 0,
        };
        // SAFETY: both private call sites have acquired the lock. The borrow
        // ends before release, including when a host callback unwinds.
        f(unsafe { &mut *self.value.get() })
    }
}

/// One successful publication, then immutable access for the life of the process.
pub(crate) struct Once<T> {
    state: AtomicU32,
    value: UnsafeCell<MaybeUninit<T>>,
}

// SAFETY: the initializing thread never publishes a partial value. After the
// release store, the only access allowed to any thread is a shared borrow of T.
unsafe impl<T: Send + Sync> Sync for Once<T> {}

impl<T> Once<T> {
    pub(crate) const fn new() -> Self {
        Self {
            state: AtomicU32::new(0),
            value: UnsafeCell::new(MaybeUninit::uninit()),
        }
    }

    pub(crate) fn init(&self, make: impl FnOnce() -> T) {
        if self
            .state
            .compare_exchange(0, 1, Ordering::Acquire, Ordering::Relaxed)
            .is_err()
        {
            return;
        }
        // A failed host initializer leaves the slot empty, allowing a later retry.
        let mut release = Release {
            state: &self.state,
            next: 0,
        };
        let complete = make();
        // SAFETY: only the winner of the empty -> initializing CAS writes the
        // slot. No reference can be obtained until state 2 is published.
        unsafe { (*self.value.get()).write(complete) };
        release.next = 2;
    }

    pub(crate) fn get(&self) -> Option<&T> {
        if self.state.load(Ordering::Acquire) != 2 {
            return None;
        }
        // SAFETY: state 2 is terminal and synchronizes with the completed write.
        Some(unsafe { (*self.value.get()).assume_init_ref() })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exclusion_and_one_way_publication() {
        let slot = Spin::new(3);
        assert_eq!(slot.with(|_| slot.try_with(|_| true)), None);
        assert_eq!(slot.try_with(|n| *n), Some(3));
        let value = Once::new();
        value.init(|| {
            assert!(value.get().is_none());
            value.init(|| 4);
            7
        });
        value.init(|| 8);
        assert_eq!(value.get(), Some(&7));
    }

    #[cfg(panic = "unwind")]
    #[test]
    #[allow(clippy::panic)]
    fn unwind_neither_locks_the_cell_nor_publishes_a_partial_value() {
        use std::panic::{catch_unwind, AssertUnwindSafe};
        let slot = Spin::new(5);
        assert!(catch_unwind(AssertUnwindSafe(|| slot.with(|_| panic!("test exit")))).is_err());
        assert_eq!(slot.try_with(|n| *n), Some(5));
        let value = Once::new();
        assert!(catch_unwind(AssertUnwindSafe(|| value.init(|| panic!("test exit")))).is_err());
        assert!(value.get().is_none());
        value.init(|| 9);
        assert_eq!(value.get(), Some(&9));
    }
}
