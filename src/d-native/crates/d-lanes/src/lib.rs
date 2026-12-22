// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(
    not(test),
    deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks)
)]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use core::{ffi::c_void, mem::MaybeUninit};
use d_kitkat_rt::jni::{ByteArray, IntArray, JavaVm, JniEnv, JniLocalFrameGuard};

mod lanes;
mod stock;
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
    // SAFETY: frame is the current byte[] argument on this JNI thread.
    let Ok((_frame, array)) = (unsafe { JniLocalFrameGuard::with_bytes(&env, frame) }) else {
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
    // SAFETY: source and output are the two byte[] arguments of this call.
    let Ok((_frame, src, out)) = (unsafe { JniLocalFrameGuard::with_pair(&env, source, output) })
    else {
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

// 두 경로는 인자로 받은 배열을 영역 복사만 하며 새 JNI 참조를 만들지 않는다.
// ByteArray는 호출자의 보류 예외를 보존한다. 모든 차선이 유효할 때 한 번만 쓴다.
unsafe extern "system" fn native_encode_aa_frame(
    env: JniEnv,
    _: *mut c_void,
    rows: *mut c_void,
    kind: i32,
    options: i32,
    output: *mut c_void,
) -> u8 {
    // SAFETY: rows is a byte[] argument of the live lane call.
    let Ok(input) = (unsafe { ByteArray::open(&env, rows) }) else {
        return 0;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::AA_INPUT_BYTES];
    let Some(region) = buf.get_mut(..input.length() as usize) else {
        return 0;
    };
    let Ok(data) = input.read(0, region) else {
        return 0;
    };
    let Some(frame) = lanes::aa_frame(data, kind, options) else {
        return 0;
    };
    // SAFETY: output is a byte[] argument of the live lane call.
    let Ok(out) = (unsafe { ByteArray::open(&env, output) }) else {
        return 0;
    };
    u8::from(out.length() == 81 && out.write(0, &frame).is_ok())
}

unsafe extern "system" fn native_encode_cp_frame(
    env: JniEnv,
    _: *mut c_void,
    frame: *mut c_void,
    metadata: i64,
    hint: i32,
) -> u8 {
    // SAFETY: frame is a byte[] argument of the live lane call.
    let Ok(array) = (unsafe { ByteArray::open(&env, frame) }) else {
        return 0;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::CP_FRAME_BYTES];
    let Ok(head) = array.read(0, &mut buf) else {
        return 0;
    };
    if lanes::cp_frame(head, metadata as u64, hint).is_none() {
        return 0;
    }
    u8::from(array.write(0, head).is_ok())
}

// The read-only pass and the render pass touch the fixed OEM header only.
// The caller provides a private clone for rendering. Its tail is never copied
// across JNI or exposed on a failed write.
unsafe extern "system" fn native_stock_directions(
    env: JniEnv,
    _: *mut c_void,
    source: *mut c_void,
) -> i32 {
    // SAFETY: source is a byte[] argument of this live JNI call.
    let Ok(src) = (unsafe { ByteArray::open(&env, source) }) else {
        return 0;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::junction::HEAD];
    match src.read(0, &mut buf) {
        Ok(header) => lanes::junction::directions(header),
        Err(_) => 0,
    }
}

unsafe extern "system" fn native_render_junction(
    env: JniEnv,
    _: *mut c_void,
    frame: *mut c_void,
    choice: i32,
) -> u8 {
    // SAFETY: frame is the private byte[] argument of this live JNI call.
    let Ok(array) = (unsafe { ByteArray::open(&env, frame) }) else {
        return 0;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::junction::HEAD];
    let Ok(header) = array.read(0, &mut buf) else {
        return 0;
    };
    u8::from(lanes::junction::render(header, choice) && array.write(0, header).is_ok())
}

extern "system" fn native_compare_junction(
    _: JniEnv,
    _: *mut c_void,
    stock_m: i32,
    phone_m: i32,
    stock_age: i32,
    phone_age: i32,
    kmh: i32,
    min_m: i32,
    max_m: i32,
    flags: i32,
) -> i32 {
    lanes::junction::Sample {
        stock_m,
        phone_m,
        stock_age,
        phone_age,
        kmh,
        min_m,
        max_m,
        flags,
    }
    .assess() as i32
}

unsafe extern "system" fn native_cp_exits(env: JniEnv, _: *mut c_void, rows: *mut c_void) -> i32 {
    // SAFETY: rows is an int[] argument of the current JNI call, read once.
    let Ok(array) = (unsafe { IntArray::open(&env, rows) }) else {
        return 0;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::cp_exits::MAX_WORDS];
    let len = (array.length() as usize).min(buf.len());
    let Some(words) = buf.get_mut(..len) else {
        return 0;
    };
    match array.read(0, words) {
        Ok(input) => lanes::cp_exits::scores(input),
        Err(_) => 0,
    }
}

// -1 is an unavailable JNI result, not a CarPlay parse code. Nothing is
// published directly: an entire message must pass before the caller commits.
unsafe extern "system" fn native_cp_lane(
    env: JniEnv,
    _: *mut c_void,
    source: *mut c_void,
    scratch: *mut c_void,
) -> i32 {
    // SAFETY: the registered signature supplies a byte[] and int[] owned by
    // this VM on the current thread. Region calls do not retain either array.
    let (Ok(input), Ok(out)) =
        (unsafe { (ByteArray::open(&env, source), IntArray::open(&env, scratch)) })
    else {
        return -1;
    };
    if out.length() != lanes::cp_blob::WORDS as i32 {
        return -1;
    }
    let mut buffer = [MaybeUninit::uninit(); lanes::cp_blob::MAX_BYTES];
    let Some(space) = buffer.get_mut(..input.length() as usize) else {
        return -1;
    };
    let Ok(bytes) = input.read(0, space) else {
        return -1;
    };
    let (why, words) = lanes::cp_blob::parse(bytes);
    if out.write(0, &words).is_ok() {
        why
    } else {
        -1
    }
}

// Marshalling is deliberately outside the native stock slot lock. Only
// REJOIN writes to a private destination, never to an OEM callback array.
unsafe extern "system" fn native_stock_state(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    frame: *mut c_void,
    meters: i32,
    now: i64,
) -> i32 {
    if frame.is_null() {
        return stock::update(op, &mut [], meters, now);
    }
    // SAFETY: the registered signature provides a byte[] on the current JNI thread.
    let Ok(array) = (unsafe { ByteArray::open(&env, frame) }) else {
        return -1;
    };
    let mut buf = [MaybeUninit::uninit(); stock::MAX];
    let Some(region) = buf.get_mut(..array.length() as usize) else {
        return -1;
    };
    let Ok(bytes) = array.read(0, region) else {
        return -1;
    };
    let result = stock::update(op, bytes, meters, now);
    if op == stock::REJOIN && result == 1 && array.write(0, bytes).is_err() {
        return -1;
    }
    result
}

d_kitkat_rt::jni_registry! {
    "kr/danpung/dnative/DLanesBridge", methods, METHOD_COUNT => [
        (native_abi_version, "nativeAbiVersion", "()I"),
        (native_encode_lane, "nativeEncodeLane", "([BIIII)Z"),
        (native_recolour_frame, "nativeRecolourFrame", "([BIIZ[B)I"),
        (native_aa_step_hint, "nativeAaStepHint", "(III)I"),
        (native_encode_aa_frame, "nativeEncodeAaFrame", "([BII[B)Z"),
        (native_encode_cp_frame, "nativeEncodeCpFrame", "([BJI)Z"),
        (native_stock_directions, "nativeStockDirections", "([B)I"),
        (native_render_junction, "nativeRenderJunction", "([BI)Z"),
        (native_compare_junction, "nativeCompareJunction", "(IIIIIIII)I"),
        (native_cp_exits, "nativeCpExits", "([I)I"),
        (native_cp_lane, "nativeCpLane", "([B[I)I"),
        (native_stock_state, "nativeStockState", "(I[BIJ)I"),
    ],
}

/// # Safety
/// Dalvik이 호출하며 vm은 이 스레드의 JavaVM이어야 한다.
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(vm: JavaVm, _: *mut c_void) -> i32 {
    // SAFETY: the loader calls this entry on its own thread. The generated
    // registry uses this library's static names and exact signatures.
    unsafe { d_kitkat_rt::jni::on_load(vm, register_bridges) }
}
