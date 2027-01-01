// SPDX-License-Identifier: GPL-3.0-or-later
//! Best effort, one nonblocking send per changed snapshot. No receiver on the app thread.
#[cfg(any(target_os = "android", target_os = "linux"))]
use d_common::hub::{boot_ms, send_snapshot, Event, Grant};

#[cfg(target_os = "android")]
pub(super) fn property(key: &core::ffi::CStr, dst: &mut [u8; 128]) -> usize {
    extern "C" {
        fn __system_property_get(key: *const core::ffi::c_char, dst: *mut u8) -> i32;
    }
    // SAFETY: key is a CStr, and the destination exceeds the 92-byte property maximum.
    unsafe { __system_property_get(key.as_ptr(), dst.as_mut_ptr()).max(0) as usize }
}

// Only host tests opt into a filesystem-backed stand-in for KitKat's property area.
#[cfg(not(target_os = "android"))]
pub(super) fn property(key: &core::ffi::CStr, dst: &mut [u8; 128]) -> usize {
    let Some(root) = std::env::var_os("DANPUNG_HUB_HOST_MOCK") else {
        return 0;
    };
    let Ok(name) = key.to_str() else { return 0 };
    let Ok(data) = std::fs::read(std::path::Path::new(&root).join(name)) else {
        return 0;
    };
    let Some(slot) = dst.get_mut(..data.len()) else {
        return 0;
    };
    slot.copy_from_slice(&data);
    data.len()
}

fn stopped() -> bool {
    let mut value = [0; 128];
    property(c"sys.danpung.accstop", &mut value) == 1 && value.first() == Some(&b'1')
}

// A valid OFF is authoritative even when the coordinator is unavailable.
// A generation also distinguishes a rapid OFF/ON between two app callbacks.
// -1 is already reserved by the JNI adapter. 0 preserves pre-observation behavior.
pub fn power_cycle() -> i32 {
    if stopped() {
        return -2;
    }
    let mut value = [0; 128];
    let len = property(c"sys.danpung.accgen", &mut value);
    value
        .get(..len)
        .and_then(d_common::hub::cycle_value)
        .unwrap_or(0)
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn grant() -> Option<Grant> {
    #[cfg(target_os = "android")]
    {
        let mut dst = [0; 128];
        let len = property(c"sys.danpung.hub", &mut dst);
        Grant::parse(dst.get(..len)?)
    }
    #[cfg(target_os = "linux")]
    {
        let dir = std::env::var_os("DANPUNG_HUB_HOST_MOCK")?;
        Grant::parse(&std::fs::read(std::path::Path::new(&dir).join(d_common::hub::KEY)).ok()?)
    }
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub fn publish(source: i32, flags: i32, seq: i32, generation: i64) -> i32 {
    let Some(g) = grant() else { return 0 };
    let Some(ms) = boot_ms() else { return 0 };
    let event = Event {
        epoch: g.epoch,
        source: source as u32,
        flags: flags as u32,
        seq: seq as u32,
        ms,
        generation: generation as u64,
    };
    if !event.valid() || event.source == 9 {
        return 0;
    }
    if send_snapshot(&event.words()) {
        g.epoch as i32
    } else {
        0
    }
}
#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub fn publish(_: i32, _: i32, _: i32, _: i64) -> i32 {
    0
}

pub fn epoch() -> i32 {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    if let Some(g) = grant() {
        return g.epoch as i32;
    }
    0
}

// A short wireless session interrupted by ACC cannot prove a startup
// failure. Lost observations or an unchanged cycle alone are not evidence.
pub(crate) fn interrupted(previous: i32, current: i32) -> bool {
    matches!(previous, 0..=99_999_999)
        && (current == -2 || (matches!(current, 1..=99_999_999) && current != previous))
}

pub fn permits(protocol: i32, cycle: Option<i32>) -> i32 {
    if !matches!(protocol, 1 | 2) {
        return 0;
    }
    if cycle.map_or_else(stopped, |prior| prior < 0 || power_cycle() != prior) {
        return 0;
    }
    #[cfg(any(target_os = "android", target_os = "linux"))]
    if let Some(g) = grant() {
        if let Some(ms) = boot_ms() {
            return i32::from(g.permits(protocol as u32, ms));
        }
    }
    1
}

#[cfg(test)]
mod tests {
    use super::interrupted;

    #[test]
    fn count_only_observed_power_boundaries() {
        for (a, b) in [(0, -2), (3, -2), (0, 1), (7, 8), (99_999_999, 1)] {
            assert!(interrupted(a, b));
        }
        for (a, b) in [
            (0, 0),
            (8, 8),
            (7, 0),
            (2, -1),
            (-1, 5),
            (-2, -2),
            (-2, 0),
            (1, 100_000_000),
            (100_000_000, 1),
        ] {
            assert!(!interrupted(a, b));
        }
    }
}
