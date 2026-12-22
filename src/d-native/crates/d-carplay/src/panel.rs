// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO music panel. Producers only publish invalidations. The sole consumer
//! takes the current state after waking, never replays a stale command.
use core::sync::atomic::{AtomicU32, Ordering};

pub(crate) fn wide_reply(theme: bool, width: u32, height: u32) -> bool {
    theme && width == 1920 && height == 720
}

/// A persisted connection latch is required. Diagnostic files, if present,
/// are not a grant. No requirement that optional UI sync be offered.
pub(crate) fn approved_reply(offer: Option<u8>, accepted: u8, persisted: bool) -> bool {
    const BOTH: u8 = 3; // vehicleStateProtocol and altScreen
    persisted
        && accepted & BOTH == BOTH
        && offer.is_some_and(|bits| bits <= 15 && accepted & !bits == 0)
}

pub(crate) const CHANGE: u32 = 1;
pub(crate) const LAYOUT: u32 = 2;
const PARKED: u32 = 4;

/// A newer attempt supersedes earlier callbacks, while the last committed
/// reply remains usable until the replacement succeeds or is rejected.
#[derive(Clone, Copy)]
struct Reply {
    serial: u32,
    pending: bool,
    committed: bool,
}

impl Reply {
    const EMPTY: Self = Self {
        serial: 0,
        pending: false,
        committed: false,
    };

    fn begin(&mut self) -> u32 {
        self.serial = self.serial.saturating_add(1);
        self.pending = true;
        self.serial
    }

    fn accepts(&self, ticket: u32) -> bool {
        self.pending && ticket != 0 && ticket == self.serial
    }

    fn invalidate(&mut self) {
        self.pending = false;
        self.committed = false;
    }
}

/// One per AirPlay session. Feature SETUP and /info may overlap and finish
/// in either order. A failed or superseded callback cannot grant a new pair.
#[derive(Clone, Copy)]
pub(crate) struct Negotiation {
    info: Reply,
    setup: Reply,
}

#[derive(Clone, Copy)]
pub(crate) enum Part {
    Info,
    Setup,
}

impl Negotiation {
    pub(crate) const EMPTY: Self = Self {
        info: Reply::EMPTY,
        setup: Reply::EMPTY,
    };

    fn slot(&mut self, part: Part) -> &mut Reply {
        match part {
            Part::Info => &mut self.info,
            Part::Setup => &mut self.setup,
        }
    }

    pub(crate) fn begin(&mut self, part: Part) -> u32 {
        self.slot(part).begin()
    }

    pub(crate) fn pending(&self, part: Part, ticket: u32) -> bool {
        match part {
            Part::Info => self.info.accepts(ticket),
            Part::Setup => self.setup.accepts(ticket),
        }
    }

    pub(crate) fn complete(&mut self, part: Part, ticket: u32, committed: bool) -> bool {
        let reply = self.slot(part);
        if !reply.accepts(ticket) {
            return false;
        }
        reply.pending = false;
        // Never recycle a grant after exhausting the per-session serials.
        reply.committed = committed && ticket != u32::MAX;
        true
    }

    /// Preserve serials across an unbind in the same session slot.
    pub(crate) fn invalidate(&mut self) {
        self.info.invalidate();
        self.setup.invalidate();
    }

    pub(crate) fn ready(&self) -> bool {
        self.info.committed && self.setup.committed
    }
}

/// One word, one reader. Pending events survive a producer racing the first
/// wait, a Java service restart and a blocked OEM Binder operation.
#[derive(Default)]
struct Mailbox(AtomicU32);

impl Mailbox {
    fn signal(&self, bits: u32) -> bool {
        // Only the first producer after the reader armed the slot owes a post.
        // The other producers piggyback on it, even if the post is delayed.
        self.0.fetch_or(bits, Ordering::AcqRel) == PARKED
    }

    fn arm(&self) -> bool {
        self.0
            .compare_exchange(0, PARKED, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
    }

    fn drain(&self) -> i32 {
        (self.0.swap(0, Ordering::AcqRel) & (CHANGE | LAYOUT)) as i32
    }

    fn pending(&self) -> bool {
        self.0.load(Ordering::Acquire) & (CHANGE | LAYOUT) != 0
    }

    fn quiet(&self) -> bool {
        // Diagnostics alone do not invalidate an in-flight ownership check.
        self.0.load(Ordering::Acquire) & (PARKED | CHANGE) == 0
    }
}

#[cfg(target_os = "android")]
pub(crate) use device::{event, notify};

#[cfg(target_os = "android")]
mod device {
    use super::{AtomicU32, Mailbox, Ordering, CHANGE};
    use crate::arm::{self, sys};
    use core::sync::atomic::AtomicBool;

    static EVENTS: Mailbox = Mailbox(AtomicU32::new(0));
    static READING: AtomicBool = AtomicBool::new(false);
    static PERMIT: sys::Permit = sys::Permit::new();

    pub(crate) fn notify(bits: u32) {
        if EVENTS.signal(bits) {
            PERMIT.post();
        }
    }

    fn read(wait: bool) -> i32 {
        if wait {
            if !PERMIT.init() {
                return -1;
            }
            if EVENTS.arm() && !PERMIT.wait() {
                EVENTS.drain();
                return -1;
            }
        }
        EVENTS.drain()
    }

    pub(crate) fn event(op: i32, generation: u32) -> i32 {
        match op {
            0 | 1 => {
                if READING.swap(true, Ordering::Acquire) {
                    return -1;
                }
                let result = read(op == 1);
                READING.store(false, Ordering::Release);
                result
            }
            2 => {
                notify(CHANGE);
                0
            }
            3 => i32::from(generation != 0 && arm::panel_ready(generation)),
            4 => i32::from((generation == 0 || arm::panel_ready(generation)) && EVENTS.quiet()),
            // One-shot handoff after a failed wait. Leave both bits for the new reader.
            5 => i32::from(!READING.load(Ordering::Acquire) && EVENTS.pending()),
            _ => -1,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Barrier};
    use std::thread;

    #[test]
    fn only_full_theme_and_committed_features_enable_feedback() {
        assert!(wide_reply(true, 1920, 720));
        assert!(!wide_reply(false, 1920, 720));
        for (width, height) in [(0, 720), (1280, 720), (1920, 0), (1920, 1080)] {
            assert!(!wide_reply(true, width, height));
        }
        for accepted in 0..=u8::MAX {
            assert!(!approved_reply(None, accepted, true));
            for offer in 0..=u8::MAX {
                let valid = matches!(accepted, 3 | 7 | 11 | 15)
                    && offer < 16
                    && (accepted | offer) == offer;
                assert_eq!(approved_reply(Some(offer), accepted, true), valid);
                assert!(!approved_reply(Some(offer), accepted, false));
            }
        }
    }

    #[test]
    fn both_orders_and_retries_are_scoped_to_one_connection() {
        use Part::{Info, Setup};
        for (first, last) in [(Info, Setup), (Setup, Info)] {
            let mut n = Negotiation::EMPTY;
            let a = n.begin(first);
            let b = n.begin(last);
            assert!(n.complete(first, a, true));
            assert!(!n.ready());
            let mut other = Negotiation::EMPTY;
            let stale = other.begin(last);
            assert!(other.complete(last, stale, true));
            assert!(!other.ready() && !n.ready());
            assert!(n.complete(last, b, true));
            assert!(n.ready());
            let old = n.begin(first);
            let new = n.begin(first);
            assert!(!n.pending(first, old) && n.pending(first, new));
            assert!(n.complete(first, new, false));
            assert!(!n.pending(first, new));
            assert!(!n.complete(first, new, true));
            assert!(!n.complete(first, old, true));
            assert!(!n.ready());
            assert!(!n.complete(first, 0, true));
        }
    }

    #[test]
    fn unbind_rejects_prior_tickets_and_exhaustion_cannot_reauthorize() {
        use Part::{Info, Setup};
        let mut n = Negotiation::EMPTY;
        let a = n.begin(Info);
        let b = n.begin(Setup);
        assert!(n.complete(Info, a, true));
        assert!(n.complete(Setup, b, true));
        let old = n.begin(Info);
        n.invalidate();
        assert!(!n.ready() && !n.pending(Info, old));
        assert!(!n.complete(Info, old, true));
        let c = n.begin(Info);
        let d = n.begin(Setup);
        assert!(!n.complete(Info, a, true) && !n.complete(Setup, b, true));
        assert!(n.complete(Info, c, true) && n.complete(Setup, d, true));
        assert!(n.ready());
        n.info.serial = u32::MAX - 1;
        for _ in 0..2 {
            let exhausted = n.begin(Info);
            assert_eq!(exhausted, u32::MAX);
            assert!(n.complete(Info, exhausted, true));
            assert!(!n.ready());
        }
    }

    #[test]
    fn prestart_and_between_checks_do_not_lose_changes() {
        let events = Mailbox::default();
        assert!(events.quiet());
        assert!(!events.pending());
        assert!(!events.signal(LAYOUT));
        assert!(events.pending());
        assert!(events.quiet());
        assert!(!events.arm());
        assert!(!events.signal(CHANGE));
        assert!(events.pending());
        assert_eq!(events.drain(), 3);
        assert!(!events.pending());
        assert!(events.arm());
        assert!(events.signal(CHANGE));
        for _ in 0..10000 {
            assert!(!events.signal(CHANGE));
            assert!(!events.signal(LAYOUT));
        }
        assert_eq!(events.drain(), 3);
        assert!(events.quiet());
    }

    #[test]
    fn exactly_one_post_per_blocked_reader() {
        let events = Arc::new(Mailbox::default());
        let barrier = Arc::new(Barrier::new(5));
        let mut senders = std::vec::Vec::new();
        for i in 0..4 {
            let start = barrier.clone();
            let mailbox = events.clone();
            senders.push(thread::spawn(move || {
                let mut posts = 0;
                for _ in 0..512 {
                    start.wait();
                    posts += usize::from(mailbox.signal(if i & 1 == 0 { CHANGE } else { LAYOUT }));
                    start.wait();
                }
                posts
            }));
        }
        for _ in 0..512 {
            assert!(events.arm());
            barrier.wait();
            barrier.wait();
            assert_eq!(events.drain(), 3);
        }
        let posts: std::thread::Result<usize> = senders.into_iter().map(|s| s.join()).sum();
        assert!(matches!(posts, Ok(512)));
    }
}
