// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use core::ffi::c_void;
use d_kitkat_rt::jni::{
    find_class, get_env, register_natives, JavaVm, JniEnv, JniError, JniLocalFrameGuard,
    NativeMethod, JNI_VERSION_1_6,
};

mod hub;
mod switch;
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
        1..=9 | 40..=59 => switch::decide(op, a, b, c, d, x, y),
        10..=19 => wireless_aa::decide(op, a, b, c, d, x, y),
        20..=29 => wireless_cp::decide(op, a, b, c, d, x, y),
        30..=39 => wireless_ap::decide(op, a, b, c, d, x, y),
        _ => -1,
    }
}

const CLASS: &[u8; b"Lkr/danpung/usbexisting/WirelessPolicy;\0".len()] =
    b"Lkr/danpung/usbexisting/WirelessPolicy;\0";
const NAME: &[u8; 13] = b"nativeDecide\0";
const PROTO: &[u8; 11] = b"(IIIIIJJ)I\0";
#[repr(C, align(4))]
struct Table {
    magic: [u8; 8],
    count: u32,
    size: u32,
    class: [u8; CLASS.len()],
    name: [u8; NAME.len()],
    proto: [u8; PROTO.len()],
}
static TABLE: Table = Table {
    magic: *b"DPJNI01\0",
    count: 1,
    size: (CLASS.len() + NAME.len() + PROTO.len()) as u32,
    class: *CLASS,
    name: *NAME,
    proto: *PROTO,
};

unsafe fn bind(vm: JavaVm) -> Result<(), JniError> {
    let env = get_env(vm)?;
    let _frame = JniLocalFrameGuard::push(env)?;
    let methods = [NativeMethod {
        name: TABLE.name.as_ptr().cast(),
        signature: TABLE.proto.as_ptr().cast(),
        function: decide as *mut c_void,
    }];
    for name in [
        c"kr/danpung/usbexisting/WirelessPolicy",
        c"kr/danpung/usbexisting/WirelessPolicy$nms1",
        c"kr/danpung/usbexisting/WirelessPolicy$nms2",
        c"kr/danpung/usbexisting/WirelessPolicy$nms3",
        c"kr/danpung/usbexisting/WirelessPolicy$nms4",
        c"kr/danpung/usbexisting/WirelessPolicy$nms5",
        c"kr/danpung/usbexisting/WirelessPolicy$nms6",
        c"kr/danpung/usbexisting/WirelessPolicy$nms7",
        c"kr/danpung/usbexisting/WirelessPolicy$nms8",
    ] {
        if let Some(class) = find_class(env, name)? {
            if register_natives(env, class, &methods).is_ok() {
                return Ok(());
            }
        }
    }
    Err(JniError)
}

/// # Safety
/// Called by the VM with a valid JavaVM on the library loading thread.
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(vm: JavaVm, _: *mut c_void) -> i32 {
    if bind(vm).is_ok() {
        JNI_VERSION_1_6
    } else {
        -1
    }
}
