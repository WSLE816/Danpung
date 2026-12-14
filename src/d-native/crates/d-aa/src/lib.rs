// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use core::{
    ffi::c_void,
    sync::atomic::{AtomicUsize, Ordering},
};
use d_kitkat_rt::jni::{
    find_class, get_env, register_natives, ByteArray, JavaVm, JniEnv, JniError, JniLocalFrameGuard,
    NativeMethod, JNI_VERSION_1_6,
};
use d_projection_ipc::tbt::aa as native_primary_tbt;

mod climate;
mod turn;
#[cfg(any(target_os = "android", test))]
mod nav;
#[cfg(any(target_os = "android", test))]
mod nav_shadow;
#[cfg(any(target_os = "android", test))]
mod tbt_tap;
#[cfg(target_os = "android")]
mod receiver;

#[cfg(target_os = "android")]
const BUILD: u64 = u64::from_le_bytes(*b"DAA097r3");
static VM: AtomicUsize = AtomicUsize::new(0);

extern "system" fn native_abi_version(_: JniEnv, _: *mut c_void) -> i32 {
    d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION as i32
}

extern "system" fn native_turn_correction(
    _: JniEnv,
    _: *mut c_void,
    icon: i32,
    direction: i32,
) -> i32 {
    turn::correction(icon, direction)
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
    let Ok(_frame) = JniLocalFrameGuard::push(env) else {
        return 0;
    };
    const SIZE: usize = 4 * d_climate_wire::dcc4::REPLY_WORDS;
    let Ok(array) = ByteArray::open(env, reply) else {
        return 0;
    };
    if array.length() != SIZE as i32 {
        return 0;
    }
    let words = climate::exchange(op, expected, timeout_ms, d_climate_wire::BUILD_HASH);
    let mut bytes = [0u8; SIZE];
    for (dst, word) in bytes.as_chunks_mut::<4>().0.iter_mut().zip(words) {
        *dst = word.to_le_bytes();
    }
    u8::from(array.write(0, &bytes).is_ok())
}

const CLASS: &[u8; b"Lkr/danpung/dnative/DAaBridge;\0".len()] = b"Lkr/danpung/dnative/DAaBridge;\0";

// 서명표에 직접 들어 있는 문자열을 RegisterNatives에도 넘긴다.
// 포인터가 없는 행 사이에는 정렬 패딩이 없고 테이블 시작만 4바이트 정렬이다.
#[repr(C)]
struct Row<const NAME: usize, const PROTO: usize> {
    class: [u8; CLASS.len()],
    name: [u8; NAME],
    proto: [u8; PROTO],
}

macro_rules! native_methods {
    ($(($function:ident, $name:literal, $proto:literal)),+ $(,)?) => {
        const COUNT: usize = [$($name.as_slice()),+].len();
        #[repr(C, align(4))]
        struct Table {
            magic: [u8; 8],
            count: u32,
            size: u32,
            $($function: Row<{ $name.len() }, { $proto.len() }>,)+
        }
        static TABLE: Table = Table {
            magic: *b"DPJNI01\0",
            count: COUNT as u32,
            size: (0usize $(+ CLASS.len() + $name.len() + $proto.len())+) as u32,
            $($function: Row { class: *CLASS, name: *$name, proto: *$proto },)+
        };
        fn methods() -> [NativeMethod; COUNT] {
            [$(NativeMethod {
                name: TABLE.$function.name.as_ptr().cast(),
                signature: TABLE.$function.proto.as_ptr().cast(),
                function: $function as *mut c_void,
            }),+]
        }
    };
}

native_methods!(
    (native_abi_version, b"nativeAbiVersion\0", b"()I\0"),
    (
        native_bind_auto_receiver,
        b"nativeBindAutoReceiver\0",
        b"()I\0"
    ),
    (
        native_climate_exchange,
        b"nativeClimateExchange\0",
        b"(III[B)Z\0"
    ),
    (native_primary_tbt, b"nativePrimaryTbt\0", b"(IIIIIIIII)I\0"),
    (native_turn_correction, b"nativeTurnCorrection\0", b"(II)I\0"),
);

unsafe fn bind(vm: JavaVm) -> Result<(), JniError> {
    let env = get_env(vm)?;
    let _frame = JniLocalFrameGuard::push(env)?;
    for name in [
        c"kr/danpung/dnative/DAaBridge",
        c"kr/danpung/dnative/DAaBridge$nms1",
        c"kr/danpung/dnative/DAaBridge$nms2",
        c"kr/danpung/dnative/DAaBridge$nms3",
        c"kr/danpung/dnative/DAaBridge$nms4",
        c"kr/danpung/dnative/DAaBridge$nms5",
        c"kr/danpung/dnative/DAaBridge$nms6",
        c"kr/danpung/dnative/DAaBridge$nms7",
        c"kr/danpung/dnative/DAaBridge$nms8",
    ] {
        if let Some(class) = find_class(env, name)? {
            if register_natives(env, class, &methods()).is_ok() {
                VM.store(vm as usize, Ordering::Release);
                return Ok(());
            }
        }
    }
    Err(JniError)
}

/// # Safety
/// Dalvik이 호출하며 vm은 이 스레드의 JavaVM이어야 한다.
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(vm: JavaVm, _: *mut c_void) -> i32 {
    if bind(vm).is_ok() {
        JNI_VERSION_1_6
    } else {
        -1
    }
}
