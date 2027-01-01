// SPDX-License-Identifier: GPL-3.0-or-later
//! Channel 13 is independent of navigation, despite overlapping message numbers.
//! Java owns the receiver, lock and arrays of references. No car access here.

mod catalog;
pub(super) mod channel;
mod changes;
#[cfg(not(target_os = "android"))]
mod host;
mod discovery;
pub(crate) mod encode;
pub(super) mod notice;
mod output;
mod plan;
mod request;
pub(crate) use request::{header, incoming};
pub(crate) use selection::pending;
mod refresh;
pub(super) mod receipts;
mod selection;
mod session;
mod snapshot;
mod state;
mod work;
#[cfg(test)]
mod tests;

pub(crate) use changes::native_control_changes;
pub(crate) use refresh::native_control_refresh;
pub(crate) use work::native_control_work;
pub(crate) use output::{
    native_control_description, native_control_event, native_control_info, native_control_layout,
    native_control_listen, native_control_reply, native_control_set,
};
pub(crate) use snapshot::{native_control_session, native_control_snapshot};

// Clocks belong to a single receiver's int[] and never outlive a JNI call in
// Rust. Preserve all elapsedRealtime bits. A zeroed pair denotes no deadline.
pub(super) const READ_MS: i64 = 1_000;

/// The same catalog used by the wire encoder labels the delivered event.
pub(super) fn delivered_slot(slot: i32) -> Option<(i32, i64)> {
    let pair = catalog::Pair::from_slot(slot)?;
    Some((pair.id(), i64::from(pair.bits())))
}

/// A value sampled after the caller's clock is not fresh evidence for an actuator.
pub(super) fn fresh_for_write(now: i64, sampled: i64) -> bool {
    sampled >= 0 && (0..=READ_MS).contains(&now.saturating_sub(sampled))
}

fn stamp(at: Option<i64>) -> [i32; 2] {
    let n = at.map_or(0, |t| t.saturating_add(1));
    [n as i32, (n >> 32) as i32]
}

fn time(lo: i32, hi: i32) -> Option<i64> {
    let n = i64::from(lo as u32) | (i64::from(hi) << 32);
    (n > 0).then(|| n.wrapping_sub(1))
}
