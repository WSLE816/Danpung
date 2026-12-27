// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(
    not(test),
    deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks)
)]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use core::{
    ffi::c_void,
    sync::atomic::{AtomicPtr, Ordering},
};
use d_kitkat_rt::jni::{JavaVm, JniEnv, JniLocalFrameGuard, JNI_VERSION_1_6};
use d_projection_ipc::tbt::aa as native_primary_tbt;

mod climate;
mod control;
mod envelope;
mod guidance;
use control::{
    native_control_catalog, native_control_changes, native_control_description,
    native_control_event, native_control_info, native_control_layout, native_control_level,
    native_control_limit, native_control_listen, native_control_match, native_control_plan,
    native_control_raw, native_control_refresh, native_control_reply, native_control_session,
    native_control_set, native_control_snapshot, native_control_target, native_control_work,
    native_read_control,
};
#[cfg(any(target_os = "android", test))]
mod nav;
mod nav_shadow;
use nav_shadow::native_navigation;
mod nav_session;
mod nav_shape;
mod panel;
mod touch;
use nav_shape::native_nav_shape;
mod projection;
use projection::native_projection;
mod protobuf;
#[cfg(target_os = "android")]
mod receiver;
mod route;
mod route_filter;
#[cfg(any(target_os = "android", test))]
mod tbt_tap;
use route::{native_near_turn, native_route_delta};
use route_filter::{native_route_filter, native_route_lane};
mod sink;
mod turn;
mod turn_history;
use sink::native_sink_counts;

fn hex_byte(value: u8) -> [u8; 2] {
    let digit = |n: u8| {
        if n < 10 {
            b'0'.wrapping_add(n)
        } else {
            (b'a' - 10).wrapping_add(n)
        }
    };
    [digit(value >> 4), digit(value & 15)]
}

#[cfg(target_os = "android")]
const BUILD: u64 = u64::from_le_bytes(*b"DAA097r3");
static VM: AtomicPtr<*const *const c_void> = AtomicPtr::new(core::ptr::null_mut());

extern "system" fn native_abi_version(_: JniEnv, _: *mut c_void) -> i32 {
    d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION as i32
}

extern "system" fn native_turn_correction(
    _: JniEnv,
    _: *mut c_void,
    icon: i32,
    direction: i32,
    input: i32,
) -> i32 {
    turn::for_step(icon, direction, input)
}

extern "system" fn native_bind_auto_receiver(_: JniEnv, _: *mut c_void) -> i32 {
    #[cfg(target_os = "android")]
    {
        receiver::bind()
    }
    #[cfg(not(target_os = "android"))]
    {
        0
    }
}

unsafe extern "system" fn native_climate_exchange(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    expected: i32,
    timeout_ms: i32,
    reply: *mut c_void,
) -> u8 {
    // SAFETY: reply is the current int[] argument on this JNI thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_words(&env, reply) }) else {
        return 0;
    };
    if array.length() != d_climate_wire::dcc4::REPLY_WORDS as i32 {
        return 0;
    }
    let words = climate::exchange(op, expected, timeout_ms, d_climate_wire::BUILD_HASH);
    u8::from(array.write(0, &words).is_ok())
}

d_kitkat_rt::jni_registry! {
    "kr/danpung/dnative/DAaBridge", methods, METHOD_COUNT => [
        (native_abi_version, "nativeAbiVersion", "()I"),
        (native_sink_counts, "nativeSinkCounts", "()J"),
        (native_bind_auto_receiver, "nativeBindAutoReceiver", "()I"),
        (native_climate_exchange, "nativeClimateExchange", "(III[I)Z"),
        (native_primary_tbt, "nativePrimaryTbt", "(IIIIIIIII)I"),
        (native_turn_correction, "nativeTurnCorrection", "(III)I"),
        (native_read_control, "nativeReadControl", "(I[BII[II)I"),
        (native_control_description, "nativeControlDescription", "(I[IIII)[B"),
        (native_control_reply, "nativeControlReply", "(I[B[I[II)[B"),
        (native_control_event, "nativeControlEvent", "([BIIIII)[B"),
        (native_control_match, "nativeControlMatch", "([IIIIIZ)I"),
        (native_control_listen, "nativeControlListen", "([B[I[I)[B"),
        (native_control_snapshot, "nativeControlSnapshot", "(I[IIII[I)I"),
        (native_control_level, "nativeControlLevel", "(I[IIIIZ)I"),
        (native_control_plan, "nativeControlPlan", "(II[III[I)I"),
        (native_control_target, "nativeControlTarget", "(IIIII)I"),
        (native_control_limit, "nativeControlLimit", "(III)I"),
        (native_control_catalog, "nativeControlCatalog", "([I)Z"),
        (native_control_set, "nativeControlSet", "([B[III[I)Z"),
        (native_control_layout, "nativeControlLayout", "([BI)[I"),
        (native_control_info, "nativeControlInfo", "([I)[I"),
        (native_nav_shape, "nativeNavShape", "(I[B)[I"),
        (native_control_session, "nativeControlSession", "([I[II)[I"),
        (native_route_delta, "nativeRouteDelta", "(IIIIIIII)I"),
        (native_near_turn, "nativeNearTurn", "(IIIIII)I"),
        (native_control_changes, "nativeControlChanges", "([I[IIIII[I)I"),
        (native_control_raw, "nativeControlRaw", "(II)I"),
        (native_route_filter, "nativeRouteFilter", "([I)I"),
        (native_control_work, "nativeControlWork", "(IIIIIJJ[II[I)I"),
        (native_control_refresh, "nativeControlRefresh", "(IIIIJ[I)I"),
        (native_route_lane, "nativeRouteLane", "([I)I"),
        (native_navigation, "nativeNavigation", "(I[B)[I"),
        (native_projection, "nativeProjection", "(I[I[BJJ)I"),
    ],
}

/// # Safety
/// Dalvik이 호출하며 vm은 이 스레드의 JavaVM이어야 한다.
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(vm: JavaVm, _: *mut c_void) -> i32 {
    // SAFETY: the loader calls this entry on its own thread. The generated
    // registry uses this library's static names and exact signatures.
    let version = unsafe { d_kitkat_rt::jni::on_load(vm, register_bridges) };
    if version == JNI_VERSION_1_6 {
        VM.store(vm, Ordering::Release);
    }
    version
}
