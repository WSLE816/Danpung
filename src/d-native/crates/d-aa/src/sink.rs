// SPDX-License-Identifier: GPL-3.0-or-later
//! Process totals for the return value selected by the Rust AA sink.
//! No Android calls, allocations or writes to the session owner on this path.
use core::sync::atomic::{AtomicU32, Ordering::Relaxed};

#[derive(Default)]
struct Totals {
    ok: AtomicU32,
    failed: AtomicU32,
}

impl Totals {
    #[cfg(any(target_os = "android", test))]
    fn record(&self, kind: i32, result: i32) {
        if kind == 0x8015 {
            let count = if result == 0 { &self.ok } else { &self.failed };
            let _ = count.fetch_update(Relaxed, Relaxed, |n| n.checked_add(1).filter(|v| *v <= i32::MAX as u32));
        }
    }

    fn packed(&self) -> i64 {
        (i64::from(self.ok.load(Relaxed)) << 32) | i64::from(self.failed.load(Relaxed))
    }
}

static SINK: Totals = Totals { ok: AtomicU32::new(0), failed: AtomicU32::new(0) };

#[cfg(any(target_os = "android", test))]
pub extern "C" fn sink_result(kind: i32, high: i32) -> i32 {
    let result = if kind == 0x8015 || (kind == 0x8014 && high != 0) { 0 } else { -253 };
    SINK.record(kind, result);
    result
}

pub(super) fn counts() -> i64 {
    SINK.packed()
}

pub extern "system" fn native_sink_counts(
    _: d_kitkat_rt::jni::JniEnv,
    _: *mut core::ffi::c_void,
) -> i64 {
    counts()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn result_counts_exclude_other_kinds_and_never_wrap() {
        let totals = Totals::default();
        for _ in 0..45 {
            totals.record(0x8015, 0);
        }
        totals.record(0x8015, -253);
        totals.record(0x8014, 0);
        totals.record(0x8006, -253);
        assert_eq!(totals.packed(), (45i64 << 32) | 1);
        totals.ok.store(i32::MAX as u32, Relaxed);
        totals.record(0x8015, 0);
        assert_eq!(totals.packed(), (i64::from(i32::MAX) << 32) | 1);
    }
}
