// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(not(test), deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks))]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use core::ffi::c_void;
use d_kitkat_rt::jni::{JavaVm, JniEnv};

mod hub;
mod switch;
mod tbt_display;
mod tbt_distance;
mod tbt_progress;
mod tbt_turn;
mod wireless_aa;
mod wireless_ap;
mod wireless_cp;

// No heap, blocking, Java callbacks, or shared mutable state in the policy engine.
extern "system" fn decide(
    _: JniEnv,
    _: *mut c_void,
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    d: i32,
    x: i64,
    y: i64,
) -> i32 {
    match op {
        0 => 0x445701,
        60 => hub::publish(a, b, c, x),
        61 if c == 0 && b == 0 => hub::permits(a, None),
        61 if c == 1 => hub::permits(a, Some(b)),
        62 => hub::epoch(),
        63 => hub::power_cycle(),
        64 if b == 0 && c == 0 && d == 0 && x == 0 && y == 0 => {
            i32::from(hub::interrupted(a, hub::power_cycle()))
        }
        70..=74 => tbt_turn::decide(op, a, b, c, d, x, y),
        75..=79 | 90..=93 => tbt_progress::decide(op, a, b, c, d, x, y),
        80..=89 => tbt_distance::decide(op, a, b, c, d, x, y),
        94 if d == 0 && y == 0 => tbt_display::facts(a, b, c, x),
        1..=9 | 40..=59 => switch::decide(op, a, b, c, d, x, y),
        10..=19 => wireless_aa::decide(op, a, b, c, d, x, y),
        20..=29 => wireless_cp::decide(op, a, b, c, d, x, y),
        30..=39 => wireless_ap::decide(op, a, b, c, d, x, y),
        _ => -1,
    }
}

d_kitkat_rt::jni_registry! {
    "kr/danpung/usbexisting/WirelessPolicy", methods, METHOD_COUNT => [
        (decide, "nativeDecide", "(IIIIIJJ)I"),
    ],
}

/// # Safety
/// Called by the VM with a valid JavaVM on the library loading thread.
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(vm: JavaVm, _: *mut c_void) -> i32 {
    // SAFETY: the loader calls this entry on its own thread. The generated
    // registry uses this library's static names and exact signatures.
    unsafe { d_kitkat_rt::jni::on_load(vm, register_bridges) }
}
