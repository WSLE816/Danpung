// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(
    not(test),
    deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks)
)]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use core::ffi::c_void;
use core::mem::MaybeUninit;
use d_kitkat_rt::jni::{IntArray, JavaVm, JniEnv};

mod ap_lease;
mod hub;
mod layout;
mod media;
mod switch;
mod tbt_display;
mod tbt_distance;
mod tbt_packet;
mod theme;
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
        0 => 0x445702,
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
        95 => i32::from(tbt_packet::valid_type(a, b, c)),
        96 => tbt_packet::getter(a, b, c),
        97 => i32::from(media::enabled(a, b == 1)),
        1..=9 | 40..=59 => switch::decide(op, a, b, c, d, x, y),
        10..=19 => wireless_aa::decide(op, a, b, c, d, x, y),
        20..=29 => wireless_cp::decide(op, a, b, c, d, x, y),
        30..=39 => wireless_ap::decide(op, a, b, c, d, x, y),
        _ => -1,
    }
}

// Array inputs are a single OEM getter or an invocation-local state vector.
// Keep the VM's array unpinned and do not retain any Android references.
unsafe extern "system" fn evaluate(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    words: *mut c_void,
    x: i64,
    y: i64,
) -> i64 {
    let mut buffer = [MaybeUninit::uninit(); 256];
    let array = if words.is_null() {
        None
    } else {
        // SAFETY: the registered argument is a live int[] for this call.
        let Ok(array) = (unsafe { IntArray::open(&env, words) }) else {
            return -1;
        };
        Some(array)
    };
    let data = match &array {
        Some(view) => match view.read_all(&mut buffer) {
            Ok(data) => data,
            Err(_) => return -1,
        },
        None => &mut [][..],
    };
    match op {
        1..=5 => tbt_display::evaluate(op, a, b, data, x),
        10..=12 => tbt_packet::step(op, a, b, c, data, x, y),
        13 => tbt_packet::finish(a, b, x),
        40..=44 => theme::read(op, a, b, data, x),
        31 => i64::from(ap_lease::endpoint(data, a, b, c, x, y)),
        32 => i64::from(ap_lease::lifetime(x, y)),
        47 => layout::switched(a, b, data, x, y).unwrap_or(-1),
        48 => layout::health(a, b, c, data).unwrap_or(-1),
        49 => layout::setup(a, b, c, data).unwrap_or(-1),
        14 | 15 | 20..=27 | 30 | 45 | 46 => {
            let result = match op {
                14 | 15 => tbt_progress::update(op, a, b, c, data, x, y),
                30 => ap_lease::discovery(data, x),
                45 => layout::record(data, a, b, c, x, y == 1),
                46 => layout::gate(data, a),
                _ => media::apply(op, a, data, x, y),
            };
            let Some(answer) = result else { return -1 };
            if array.is_some_and(|view| view.write(0, data).is_ok()) {
                answer
            } else {
                -1
            }
        }
        _ => -1,
    }
}

d_kitkat_rt::jni_registry! {
    "kr/danpung/usbexisting/WirelessPolicy", methods, METHOD_COUNT => [
        (decide, "nativeDecide", "(IIIIIJJ)I"),
        (evaluate, "nativeEvaluate", "(IIII[IJJ)J"),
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
