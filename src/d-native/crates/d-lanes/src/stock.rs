// SPDX-License-Identifier: GPL-3.0-or-later
//! The single OEM lane strip belongs to the Navi process, not an AA route.
//! No Java reference survives a call. Only unmodified F1 is eligible for reuse.
pub(super) mod screen;
use core::cell::UnsafeCell;
use core::sync::atomic::{AtomicBool, Ordering};

pub(super) const MAX: usize = 81;
const F1_BYTES: usize = 67;
const MAX_AGE_MS: i64 = 600_000;
const REJOIN_MS: i64 = 10_000;

// Private protocol with DanpungStockLanes. A missing JNI result is negative,
// a successful call which has nothing to display is zero.
const CLEAR: i32 = 0;
const FRAME: i32 = 1;
const DISTANCE: i32 = 2;
pub(super) const REJOIN: i32 = 3;
const CHANGED: i32 = 4;
const SENT: i32 = 5;
const RELEASE: i32 = 6;
const LABEL_SENT: i32 = 7;
const PHONE: i32 = 8;

pub(super) struct Strip {
    len: usize,
    raw: [u8; MAX],
}

impl Strip {
    const EMPTY: Self = Self {
        len: 0,
        raw: [0; MAX],
    };

    pub(super) fn changed(&self, bytes: &[u8]) -> bool {
        // Keep the KitKat DSO independent of libc memcmp. All 81 bytes,
        // including OEM extensions, are part of the delivered frame.
        self.len == 0
            || self.len != bytes.len()
            || self
                .raw
                .iter()
                .zip(bytes)
                .fold(0u8, |diff, (left, right)| diff | (left ^ right))
                != 0
    }

    pub(super) fn copy(bytes: &[u8]) -> Option<Self> {
        if !(F1_BYTES..=MAX).contains(&bytes.len()) || !matches!(bytes, [0xf1, 1..=16, ..]) {
            return None;
        }
        let mut strip = Self::EMPTY;
        strip.len = bytes.len();
        for (dst, src) in strip.raw.iter_mut().zip(bytes) {
            *dst = *src;
        }
        Some(strip)
    }
}

struct Stock {
    screen: screen::Screen,
    receipt: screen::Receipt,
    input: Strip,
    input_at: i64,
    meters: i32,
    measured_at: i64,
    delivered: Strip,
}

impl Stock {
    const EMPTY: Self = Self {
        screen: screen::Screen::EMPTY,
        receipt: screen::Receipt::EMPTY,
        input: Strip::EMPTY,
        input_at: 0,
        meters: -1,
        measured_at: 0,
        delivered: Strip::EMPTY,
    };

    fn update(&mut self, op: i32, data: &mut [u8], meters: i32, now: i64) -> i32 {
        match op {
            CLEAR => *self = Self::EMPTY,
            FRAME => {
                let Some(frame) = Strip::copy(data) else {
                    *self = Self::EMPTY;
                    return -1;
                };
                self.input = frame;
                self.input_at = now;
                // A recurring picture never renews the distance timer.
                if self.meters != meters {
                    self.meters = -1;
                }
            }
            DISTANCE => {
                if !(0..=65_534_900).contains(&meters) {
                    *self = Self::EMPTY;
                    return -1;
                }
                self.meters = meters;
                self.measured_at = now;
            }
            REJOIN => {
                // A new AA route must not revive stale geometry or re-use
                // the old recommendation. Compare to the actual OEM countdown.
                if self.input.len == 0
                    || self.input.len != data.len()
                    || meters <= 0
                    || self.meters != meters
                    || !(0..=MAX_AGE_MS).contains(&now.saturating_sub(self.input_at))
                    || !(0..=REJOIN_MS).contains(&now.saturating_sub(self.measured_at))
                {
                    return 0;
                }
                for (dst, src) in data.iter_mut().zip(&self.input.raw) {
                    *dst = *src;
                }
            }
            CHANGED if self.delivered.changed(data) => return 1,
            CHANGED => {
                return if self.receipt.after_frame && self.screen.visible() {
                    2
                } else {
                    0
                }
            }
            SENT => {
                let Some(next) = Strip::copy(data) else {
                    return -1;
                };
                self.delivered = next;
                self.screen.accepted(self.receipt.phone_at);
                if self.receipt.after_frame {
                    return 2;
                }
            }
            LABEL_SENT => self.screen.labelled(),
            RELEASE => self.delivered = Strip::EMPTY,
            _ => return -1,
        }
        1
    }
}

// Navi serializes events under DanpungLane.class. A second entry through
// another loader must fail closed rather than wait on a callback or alias it.
struct Slot {
    busy: AtomicBool,
    state: UnsafeCell<Stock>,
}

// SAFETY: update is the only access, guarded by a nonblocking acquire/release.
// All JNI, Binder and timer calls occur outside that critical section.
unsafe impl Sync for Slot {}

static SLOT: Slot = Slot {
    busy: AtomicBool::new(false),
    state: UnsafeCell::new(Stock::EMPTY),
};

pub(super) fn update(op: i32, data: &mut [u8], meters: i32, now: i64) -> i32 {
    if op == PHONE {
        return screen::recommended(data);
    }
    locked(|store| store.update(op, data, meters, now))
}

fn locked(f: impl FnOnce(&mut Stock) -> i32) -> i32 {
    if SLOT.busy.swap(true, Ordering::Acquire) {
        return -1;
    }
    // SAFETY: this thread acquired the sole writer slot. No references escape.
    let result = f(unsafe { &mut *SLOT.state.get() });
    SLOT.busy.store(false, Ordering::Release);
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stock_survives_route_change_but_not_off_or_stale_measurement() {
        let mut state = Stock::EMPTY;
        let mut frame = [0; 81];
        frame[0] = 0xf1;
        frame[1] = 2;
        frame[3] = 1;
        frame[80] = 27;
        let source = frame;
        assert_eq!(state.update(DISTANCE, &mut [], 120, 361_000), 1);
        assert_eq!(state.update(FRAME, &mut frame, 120, 361_001), 1);
        frame[3] = 2;
        assert_eq!(state.update(SENT, &mut frame, -1, 361_002), 1);
        assert_eq!(state.update(RELEASE, &mut [], -1, 361_232), 1);
        for (i, meters) in [100, 90, 80, 70].into_iter().enumerate() {
            state.update(DISTANCE, &mut [], meters, 363_000 + 1500 * i as i64);
        }
        assert_eq!(state.update(REJOIN, &mut frame, 70, 367_999), 1);
        assert_eq!(frame, source);
        assert_eq!(state.update(CHANGED, &mut frame, -1, 368_000), 1);
        assert_eq!(state.update(REJOIN, &mut frame, 80, 368_000), 0);
        assert_eq!(state.update(REJOIN, &mut frame, 70, 367_400), 0);
        assert_eq!(state.update(REJOIN, &mut frame, 70, 377_501), 0);
        state.update(CLEAR, &mut [], -1, 368_000);
        state.update(DISTANCE, &mut [], 70, 368_001);
        assert_eq!(state.update(REJOIN, &mut frame, 70, 368_002), 0);
    }

    #[test]
    fn unchanged_picture_has_no_timer_retry_and_failed_write_is_not_committed() {
        let mut state = Stock::EMPTY;
        let mut f = [0; 67];
        f[0] = 0xf1;
        f[1] = 3;
        f[3] = 1;
        assert_eq!(state.update(FRAME, &mut f, -1, 700_000), 1);
        assert_eq!(state.update(SENT, &mut f, -1, 700_000), 1);
        for now in 0..=39 {
            assert_eq!(state.update(CHANGED, &mut f, -1, 789_489 + now * 2008), 0);
        }
        f[3] = 2;
        assert_eq!(state.update(CHANGED, &mut f, -1, 868_000), 1);
        assert_eq!(state.update(CHANGED, &mut f, -1, 869_000), 1);
        assert_eq!(state.update(SENT, &mut f, -1, 869_000), 1);
        assert_eq!(state.update(CHANGED, &mut f, -1, 869_001), 0);
        assert_eq!(state.update(FRAME, &mut f[..65], -1, 870_000), -1);
        assert_eq!(state.update(REJOIN, &mut f, 100, 870_001), 0);
    }
}
