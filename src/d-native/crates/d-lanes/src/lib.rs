// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{
    find_class, get_env, register_natives, ByteArray, JavaVm, JniEnv, JniError, JniLocalFrameGuard,
    NativeMethod, JNI_VERSION_1_6,
};

mod lanes;
#[cfg(test)]
mod tests;

extern "system" fn native_abi_version(_: JniEnv, _: *mut c_void) -> i32 {
    d_kitkat_rt::abi_generated::D_MICRO_ABI_VERSION as i32
}

unsafe extern "system" fn native_encode_lane(
    env: JniEnv,
    _: *mut c_void,
    frame: *mut c_void,
    index: i32,
    count: i32,
    packed: i32,
    hint: i32,
) -> u8 {
    let Ok(_frame) = JniLocalFrameGuard::push(env) else {
        return 0;
    };
    let Ok(array) = ByteArray::open(env, frame) else {
        return 0;
    };
    if !(1..=16).contains(&count)
        || !(0..count).contains(&index)
        || array.length() < 19i32.wrapping_add(count.wrapping_mul(3))
    {
        return 0;
    }
    let mut header = [MaybeUninit::uninit(); 1];
    if !matches!(array.read(0, &mut header), Ok([0xf1])) {
        return 0;
    }
    let Some((status, codes)) = lanes::encode_lane(index, count, packed, hint) else {
        return 0;
    };
    // 0 <= index < count <= 16, 길이 >= 19 + count * 3. 두 영역 모두 확정된 배열 경계 안에 있다.
    let status_offset = 3i32.wrapping_add(index);
    let codes_offset = 19i32.wrapping_add(index.wrapping_mul(3));
    u8::from(
        array.write(status_offset, &[status]).is_ok() && array.write(codes_offset, &codes).is_ok(),
    )
}

unsafe extern "system" fn native_recolour_frame(
    env: JniEnv,
    _: *mut c_void,
    source: *mut c_void,
    family: i32,
    dim: i32,
    highlight: u8,
    output: *mut c_void,
) -> i32 {
    let Ok(_frame) = JniLocalFrameGuard::push(env) else {
        return -1;
    };
    let Ok(src) = ByteArray::open(env, source) else {
        return -1;
    };
    let Ok(out) = ByteArray::open(env, output) else {
        return -1;
    };
    let total = src.length();
    if total != out.length() || total < 67 || !(1..=4).contains(&family) {
        return -1;
    }
    let mut head_buf = [MaybeUninit::uninit(); 67];
    let Ok(head) = src.read(0, &mut head_buf) else {
        return -1;
    };
    let matches = lanes::recolour_frame(head, family, dim, highlight != 0);
    if matches < 0 {
        return -1;
    }
    if total > 67 {
        let mut tail_buf = [MaybeUninit::uninit(); 256];
        let mut offset = 67i32;
        while offset < total {
            let remaining = total.wrapping_sub(offset) as usize;
            let chunk_len = remaining.min(tail_buf.len());
            let Some(chunk_dst) = tail_buf.get_mut(..chunk_len) else {
                return -1;
            };
            let Ok(chunk) = src.read(offset, chunk_dst) else {
                return -1;
            };
            if out.write(offset, chunk).is_err() {
                return -1;
            }
            offset = offset.wrapping_add(chunk_len as i32);
        }
    }
    if out.write(0, head).is_err() {
        return -1;
    }
    matches
}

extern "system" fn native_aa_step_hint(
    _: JniEnv,
    _: *mut c_void,
    maneuver_type: i32,
    side: i32,
    angle: i32,
) -> i32 {
    lanes::aa_step_hint(maneuver_type, side, angle)
}

const CLASS: &[u8; b"Lkr/danpung/dnative/DLanesBridge;\0".len()] =
    b"Lkr/danpung/dnative/DLanesBridge;\0";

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
    (native_encode_lane, b"nativeEncodeLane\0", b"([BIIII)Z\0"),
    (
        native_recolour_frame,
        b"nativeRecolourFrame\0",
        b"([BIIZ[B)I\0"
    ),
    (native_aa_step_hint, b"nativeAaStepHint\0", b"(III)I\0"),
);

unsafe fn bind(vm: JavaVm) -> Result<(), JniError> {
    let env = get_env(vm)?;
    let _frame = JniLocalFrameGuard::push(env)?;
    for name in [
        c"kr/danpung/dnative/DLanesBridge",
        c"kr/danpung/dnative/DLanesBridge$nms1",
        c"kr/danpung/dnative/DLanesBridge$nms2",
        c"kr/danpung/dnative/DLanesBridge$nms3",
        c"kr/danpung/dnative/DLanesBridge$nms4",
        c"kr/danpung/dnative/DLanesBridge$nms5",
        c"kr/danpung/dnative/DLanesBridge$nms6",
        c"kr/danpung/dnative/DLanesBridge$nms7",
        c"kr/danpung/dnative/DLanesBridge$nms8",
    ] {
        if let Some(class) = find_class(env, name)? {
            if register_natives(env, class, &methods()).is_ok() {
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
