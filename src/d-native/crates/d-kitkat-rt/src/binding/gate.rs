// SPDX-License-Identifier: GPL-3.0-or-later
//! Serialize *publication* with a permanent disconnect. Preparing the context
//! can call the loader or foreign code, so it must remain cancellable and never
//! hold a lock that an unbind callback would have to acquire.

use super::{publish_state, DAnchorV2, Publish};
use core::{
    ptr,
    sync::atomic::{AtomicPtr, AtomicU32, Ordering},
};

const IDLE: u32 = 0;
const PREPARING: u32 = 1;
const LIVE: u32 = 2;
const FUSED: u32 = 3;
const UPDATING: u32 = 4;

pub struct Binding {
    state: AtomicU32,
    anchor: AtomicPtr<DAnchorV2>,
}

#[derive(Debug, PartialEq, Eq)]
pub enum BindConflict {
    Busy,
    AlreadyBound,
    Fused,
}

impl Default for Binding {
    fn default() -> Self {
        Self::new()
    }
}

impl Binding {
    pub const fn new() -> Self {
        Self {
            state: AtomicU32::new(IDLE),
            anchor: AtomicPtr::new(ptr::null_mut()),
        }
    }

    pub fn is_bound(&self) -> bool {
        self.state.load(Ordering::Acquire) == LIVE
    }

    fn claim(&self) -> Result<Attempt<'_>, BindConflict> {
        match self
            .state
            .compare_exchange(IDLE, PREPARING, Ordering::Acquire, Ordering::Acquire)
        {
            Ok(_) => Ok(Attempt(self)),
            Err(LIVE) => Err(BindConflict::AlreadyBound),
            Err(FUSED) => Err(BindConflict::Fused),
            Err(_) => Err(BindConflict::Busy),
        }
    }

    /// # Safety
    /// Same loader, owner, table, alignment and process-lifetime requirements
    /// as bind_with_table. The caller must use one Binding per anchor, and only
    /// initialize its context from the supplied prepare closure.
    #[cfg(target_os = "android")]
    pub unsafe fn bind(
        &self,
        name: &core::ffi::CStr,
        symbol: &core::ffi::CStr,
        target: u32,
        build: u64,
        prepare: impl FnOnce(&super::BoundModule<'_>) -> Option<u32>,
    ) -> Result<super::BindStatus, BindConflict> {
        let attempt = self.claim()?;
        // SAFETY: the owner preserves the module and its context. This attempt
        // serializes both initialization and the publication into that module.
        let status =
            unsafe { super::bind_inner(name, symbol, target, build, prepare, Some(&attempt)) };
        if self.state.load(Ordering::Acquire) == FUSED {
            Err(BindConflict::Fused)
        } else {
            Ok(status)
        }
    }

    /// Disable the trampoline permanently. True means this call retired a live
    /// context. Never touch the candidate pointer of a rejected or deferred bind.
    pub fn fuse(&self) -> bool {
        loop {
            let state = self.state.load(Ordering::Acquire);
            let next = match state {
                FUSED => return false,
                UPDATING => {
                    // Both writers only do bounded local loads/stores here.
                    core::hint::spin_loop();
                    continue;
                }
                LIVE => UPDATING,
                _ => FUSED,
            };
            if self
                .state
                .compare_exchange(state, next, Ordering::AcqRel, Ordering::Acquire)
                .is_err()
            {
                continue;
            }
            if state != LIVE {
                return false;
            }
            // LIVE is only set after a successful, process-lifetime publication.
            let anchor = self.anchor.swap(ptr::null_mut(), Ordering::Relaxed);
            // SAFETY: the sole publisher has finished writing the aligned ABI
            // anchor. The module is pinned, and these slots use atomic accesses.
            unsafe {
                AtomicU32::from_ptr(ptr::addr_of_mut!((*anchor).flags))
                    .fetch_or(2, Ordering::AcqRel);
                AtomicU32::from_ptr(ptr::addr_of_mut!((*anchor).ctx)).store(0, Ordering::Release);
            }
            self.state.store(FUSED, Ordering::Release);
            return true;
        }
    }
}

pub(super) struct Attempt<'a>(&'a Binding);

impl Attempt<'_> {
    /// Only called by the verified publisher, with the same requirements as publish_state.
    pub(super) unsafe fn publish(&self, anchor: *mut DAnchorV2, ctx: u32) -> Publish {
        let gate = self.0;
        if gate
            .state
            .compare_exchange(PREPARING, UPDATING, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            return Publish::Fail;
        }
        // SAFETY: the caller pins the validated writable anchor. In UPDATING
        // no disconnect can operate on its fields or race the initial writes.
        let result = unsafe { publish_state(anchor, ctx) };
        let next = if result != Publish::Fail {
            gate.anchor.store(anchor, Ordering::Relaxed);
            LIVE
        } else {
            PREPARING
        };
        gate.state.store(next, Ordering::Release);
        result
    }
}

impl Drop for Attempt<'_> {
    fn drop(&mut self) {
        // Restore a retryable state only if no concurrent unbind won.
        let _ =
            self.0
                .state
                .compare_exchange(PREPARING, IDLE, Ordering::Release, Ordering::Relaxed);
    }
}

#[cfg(test)]
#[allow(clippy::expect_used)]
mod tests {
    use super::*;

    fn blank() -> DAnchorV2 {
        DAnchorV2 {
            bound_magic: 0,
            abi_ver: 0,
            flags: 0,
            ctx: 0,
            bind_epoch: 0,
            diag_drops: 0,
            reserved: 0,
        }
    }

    #[test]
    fn an_unbind_during_prepare_cannot_be_undone_by_a_late_result() {
        for publish in [false, true] {
            let mut anchor = blank();
            let gate = Binding::new();
            let ongoing = gate.claim().expect("idle binding");
            assert!(matches!(gate.claim(), Err(BindConflict::Busy)));
            assert!(!gate.fuse());
            if publish {
                // SAFETY: local anchor stays alive and aligned. The fused context is never published.
                assert!(unsafe { ongoing.publish(&mut anchor, 0x4000) } == Publish::Fail);
            }
            drop(ongoing);
            assert_eq!((anchor.flags, anchor.bind_epoch, anchor.ctx), (0, 0, 0));
            assert!(!gate.is_bound());
            assert!(matches!(gate.claim(), Err(BindConflict::Fused)));
        }
    }

    #[test]
    fn reject_and_retry_then_disconnect_only_the_published_anchor() {
        let mut stale = blank();
        let mut live = blank();
        let gate = Binding::new();
        drop(gate.claim()); // deferred
        let first = gate.claim().expect("idle binding");
        stale.reserved = 1;
        // SAFETY: both test anchors live through fuse. No one dereferences the synthetic context.
        assert!(unsafe { first.publish(&mut stale, 0x4000) } == Publish::Fail);
        drop(first);
        let second = gate.claim().expect("idle binding");
        // SAFETY: aligned zeroed anchor and a single live publication.
        assert!(unsafe { second.publish(&mut live, 0x4000) } == Publish::New);
        drop(second);
        assert!(gate.is_bound());
        assert!(matches!(gate.claim(), Err(BindConflict::AlreadyBound)));
        assert!(gate.fuse());
        assert!(!gate.fuse());
        assert!(!gate.is_bound());
        assert_eq!((live.flags, live.bind_epoch, live.ctx), (3, 1, 0));
        assert_eq!((stale.flags, stale.bind_epoch, stale.ctx), (0, 0, 0));
        assert!(matches!(gate.claim(), Err(BindConflict::Fused)));
    }

    #[test]
    fn concurrent_disconnect_and_completion_never_resurrect_a_context() {
        use std::{sync::Barrier, thread};
        for _ in 0..16 {
            let mut anchor = blank();
            let gate = Binding::new();
            let ready = Barrier::new(2);
            let ongoing = gate.claim().expect("idle binding");
            thread::scope(|scope| {
                scope.spawn(|| {
                    ready.wait();
                    gate.fuse();
                });
                ready.wait();
                // SAFETY: the scoped thread is joined before the anchor is read
                // or dropped. All concurrent updates use the same gate.
                unsafe { ongoing.publish(&mut anchor, 0x4000) };
            });
            drop(ongoing);
            assert_eq!(anchor.ctx, 0);
            assert!(matches!((anchor.flags, anchor.bind_epoch), (0, 0) | (3, 1)));
            assert!(matches!(gate.claim(), Err(BindConflict::Fused)));
        }
    }
}
