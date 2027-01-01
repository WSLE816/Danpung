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

mod arrival;
mod cp_sets;
mod cp_message;
mod cp_observation;
mod estimate;
mod guide;
mod lane_io;
use lane_io::{cp_angles, cp_compose, lane_data};
use log_fence::native_capture;
mod lanes;
mod motion;
mod night;
mod property;
mod resend;
mod standard;
mod stock;
mod stock_restore;
#[cfg(test)]
mod tests;
mod trap;
mod trap_trace;
mod tunnel;
mod tunnel_output;
mod tunnel_relay;
mod turn_trace;
mod cadence;
mod log_fence;
mod warning;
use tunnel::native_tunnel_motion;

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

// DAA appends little-endian lane tokens between the fixed step directory
// and stop offsets. Copy only the selected span. No label or digest follows
// it into this renderer, even for a truncated last word.
unsafe fn native_encode_aa_frame(
    env: JniEnv,
    words: *mut c_void,
    output: *mut c_void,
    [kind, pool, end, span]: [i32; 4],
) -> u8 {
    if pool < 0 || span < 0 {
        return 0;
    }
    let length = (span & 511) as usize;
    if !(1..=lanes::AA_INPUT_BYTES).contains(&length) {
        return 0;
    }
    let Some(offset) = pool.checked_add(span >> 9) else {
        return 0;
    };
    let count = length.div_ceil(4);
    // SAFETY: words is the live int[] argument of this frame command.
    let Ok(input) = (unsafe { IntArray::open(&env, words) }) else {
        return 0;
    };
    if end > input.length() || end.checked_sub(offset).is_none_or(|n| n < count as i32) {
        return 0;
    }
    let mut buf = [MaybeUninit::uninit(); lanes::AA_INPUT_BYTES / 4];
    let Some(region) = buf.get_mut(..count) else {
        return 0;
    };
    let Ok(packed) = input.read(offset, region) else {
        return 0;
    };
    #[cfg(target_endian = "big")]
    for word in packed.iter_mut() {
        *word = word.to_le();
    }
    // SAFETY: the successful read initialized ceil(length / 4) i32s.
    // Integers have no padding, and the byte view stays inside this borrow.
    let tokens = unsafe { core::slice::from_raw_parts(packed.as_ptr().cast::<u8>(), length) };
    let Some(frame) = lanes::aa_frame(tokens, kind, 3) else {
        return 0;
    };
    // SAFETY: output is a byte[] argument of the live lane call.
    let Ok(out) = (unsafe { ByteArray::open(&env, output) }) else {
        return 0;
    };
    u8::from(out.length() == 81 && out.write(0, &frame).is_ok())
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

unsafe extern "system" fn native_lane_info(
    env: JniEnv,
    _: *mut c_void,
    layout: *mut c_void,
    displayed: *mut c_void,
    rows: *mut c_void,
) -> i32 {
    let mut before = [MaybeUninit::uninit(); lanes::junction::HEAD];
    let mut after = [MaybeUninit::uninit(); lanes::junction::HEAD];
    // SAFETY: the registered JNI signature supplies two byte arrays for this call.
    let Ok(source) = (unsafe { ByteArray::open(&env, layout) }) else {
        return -1;
    };
    // SAFETY: displayed is the second byte array, retained only during this call.
    let Ok(target) = (unsafe { ByteArray::open(&env, displayed) }) else {
        return -1;
    };
    let Ok(input) = source.read(0, &mut before) else {
        return -1;
    };
    let Ok(output) = target.read(0, &mut after) else {
        return -1;
    };
    let mut info = [0; 16];
    let Some(selected) = lanes::junction::inspect(input, output, &mut info) else {
        return -1;
    };
    if !rows.is_null() {
        // SAFETY: optional int[] output supplied by the same JNI call.
        let Ok(array) = (unsafe { IntArray::open(&env, rows) }) else {
            return -1;
        };
        if array.length() != 16 || array.write(0, &info).is_err() {
            return -1;
        }
    }
    selected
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
#[inline(never)]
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
    let whole_item = out.length() == cp_message::ITEM_WORDS as i32;
    if !whole_item && out.length() != lanes::cp_blob::WORDS as i32 {
        return -1;
    }
    let mut buffer = [MaybeUninit::uninit(); lanes::cp_blob::MAX_BYTES];
    let Some(space) = buffer.get_mut(..input.length() as usize) else {
        return if whole_item { 3 } else { -1 };
    };
    let Ok(bytes) = input.read(0, space) else {
        return -1;
    };
    if whole_item {
        let mut header = [MaybeUninit::uninit(); cp_message::ITEM_WORDS];
        let Ok(fields) = out.read_all(&mut header) else { return -1 };
        let Some(code) = cp_message::consume(fields, bytes) else {return -1};
        return if out.write(0, fields).is_ok() {code} else {-1};
    }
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

// The entire event is copied before entering the nonblocking estimate slot.
// Only a completed render is copied back, to a private clone of the OEM F1.
unsafe extern "system" fn native_lane_estimate(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    frame: *mut c_void,
    sample: *mut c_void,
    now: i64,
    stock_at: i64,
) -> i32 {
    if matches!(
        op & !estimate::RESET,
        stock::screen::FRAME..=stock::screen::RESET
    ) {
        let invoke = || {
            // SAFETY: VM regions are copied before the exclusive state update.
            let array = unsafe { IntArray::open(&env, sample) }.ok()?;
            let mut packet = [MaybeUninit::uninit(); 13];
            let data = array.read_all(&mut packet).ok()?;
            let mut buffer = [MaybeUninit::uninit(); stock::MAX];
            let bytes: &[u8] = if frame.is_null() {
                &[]
            } else {
                // SAFETY: this is the original read-only F1 callback.
                unsafe { ByteArray::open(&env, frame) }
                    .ok()?
                    .read_all(&mut buffer)
                    .ok()?
            };
            let result = stock::screen::dispatch(op, bytes, data, now, stock_at);
            if result >= 0 {
                array.write(0, data).ok()?;
            }
            Some(result)
        };
        return invoke().unwrap_or(-1);
    }
    let mut words = [MaybeUninit::uninit(); estimate::WORDS];
    let input: &[i32] = if sample.is_null() {
        &[]
    } else {
        // SAFETY: the registered signature supplies a VM-owned int[] on this thread.
        let Ok(array) = (unsafe { IntArray::open(&env, sample) }) else {
            return -1;
        };
        let Some(region) = words.get_mut(..array.length() as usize) else {
            return -1;
        };
        let Ok(values) = array.read(0, region) else {
            return -1;
        };
        values
    };
    if frame.is_null() {
        return estimate::update(op, &mut [], input, now, stock_at);
    }
    // SAFETY: the registered signature supplies a VM-owned byte[] on this thread.
    let Ok(array) = (unsafe { ByteArray::open(&env, frame) }) else {
        return -1;
    };
    let mut buffer = [MaybeUninit::uninit(); stock::MAX];
    let Some(region) = buffer.get_mut(..array.length() as usize) else {
        return -1;
    };
    let Ok(bytes) = array.read(0, region) else {
        return -1;
    };
    let result = estimate::update(op, bytes, input, now, stock_at);
    if matches!(result, 0 | estimate::HELD) && array.write(0, bytes).is_err() {
        return -1;
    }
    result
}

unsafe extern "system" fn native_cp_junction(
    env: JniEnv,
    _: *mut c_void,
    request: *mut c_void,
    set: *mut c_void,
) -> i32 {
    // SAFETY: the registered method takes two VM-local int[] references.
    let Ok(frame) = (unsafe { IntArray::open(&env, request) }) else {
        return -1;
    };
    let mut input = [MaybeUninit::uninit(); lanes::cp_exits::REQUEST];
    if frame.length() != input.len() as i32 {
        return -1;
    }
    let Ok(args) = frame.read(0, &mut input) else {
        return -1;
    };
    let mut buf = [MaybeUninit::uninit(); lanes::cp_exits::MAX_WORDS];
    let lanes: Option<&[i32]> = if set.is_null() {
        None
    } else {
        // SAFETY: the non-null int[] is read only on the calling JNI thread.
        let Ok(rows) = (unsafe { IntArray::open(&env, set) }) else {
            return -1;
        };
        let len = (rows.length() as usize).min(buf.len());
        let Some(region) = buf.get_mut(..len) else {
            return -1;
        };
        let Ok(words) = rows.read(0, region) else {
            return -1;
        };
        Some(words)
    };
    let Some(plan) = lanes::cp_exits::junction(args, lanes) else {
        return -1;
    };
    let write = match args.first() {
        Some(0) => frame.write(0, &plan),
        _ => match lanes::cp_exits::receipt(args, lanes, plan) {
            Some(row) => frame.write(0, &row),
            None => return -1,
        },
    };
    if write.is_ok() {
        1
    } else {
        -1
    }
}

// Bounded numeric decisions. The caller owns the monitor and the persistent
// words. No Java pointer, clock or Android service enters the policy modules.
unsafe extern "system" fn native_guidance(
    env: JniEnv,
    _: *mut c_void,
    operation: i32,
    input: *mut c_void,
    now: i64,
    aux: i64,
) -> i32 {
    // SAFETY: the registered parameter is the int[] of this live invocation.
    let Ok(array) = (unsafe { IntArray::open(&env, input) }) else {
        return -1;
    };
    if operation == 214 || matches!(operation, 91 | 126) && array.length() > 128 {
        return trap_trace::journal(operation, &array, now as i32, aux).unwrap_or(-1);
    }
    if matches!(operation, 73..=77 | 118 | 195) && array.length() > 96 {
        return cp_sets::exchange(operation, &array, now, aux).unwrap_or(-1);
    }
    if matches!(operation, 51 | 52 | 187 | 218) {
        return property::properties(operation, &array, now, aux).unwrap_or(-1);
    }
    if operation == 120 {
        return cp_message::route(&array, now, aux).unwrap_or(-1);
    }
    let mut buffer = [MaybeUninit::uninit(); 128];
    let Ok(data) = array.read_all(&mut buffer) else {
        return -1;
    };
    // Keep the large handlers out of this JNI frame. ARMv7 shares its
    // argument checks and return path across all guidance operations.
    let answer = match operation {
        1..=9 => standard::dispatch(operation, data, now, aux),
        10..=16 => motion::dispatch(operation, data, now, aux),
        20..=26 => warning::dispatch(operation, data, now),
        27..=39 | 206..=207 => trap::dispatch(operation, data, now, aux),
        175..=181 => cadence::dispatch(operation, data, now, aux),
        165..=173 => log_fence::dispatch(operation,data,now,aux),
        163..=164 => turn_trace::dispatch(operation,data,now,aux),
        161..=162 => stock_restore::dispatch(operation,data,now,aux),
        158..=160 => cp_observation::dispatch(operation,data,now,aux),
        156..=157 => arrival::held(operation,data,now,aux),
        40..=49 => arrival::dispatch(operation, data, now, aux),
        50 | 53..=65 | 188 => property::dispatch(operation, data, now, aux),
        70..=71 | 125 | 197..=199 | 215 => standard::dispatch(operation, data, now, aux),
        66 => lanes::junction::trace(data, aux),
        216 if now == 0 && aux == 0 => {
            let Ok([stock_m, phone_m, stock_age, phone_age, kmh, min_m, max_m, flags]) =
                <[i32; 8]>::try_from(&*data) else { return -1 };
            return lanes::junction::Sample {
                stock_m, phone_m, stock_age, phone_age, kmh, min_m, max_m, flags,
            }.assess() as i32;
        }
        67 => tunnel_relay::report(data, now, aux),
        72 => Some(stock::screen::meters(data)),
        203 => Some(stock::screen::permits(data,now,aux)),
        217 => stock::screen::trace(data, now, aux),
        73..=78 | 118 | 194..=195 => cp_sets::dispatch(operation, data, now, aux),
        119 => cp_sets::frame(data),
        121..=124 | 186 => cp_message::dispatch(operation,data,now,aux),
        80..=84 | 146..=147 | 182..=185 | 212..=213 | 219 => night::dispatch(operation, data, now, aux),
        85..=92 | 126 => trap_trace::dispatch(operation, data, now as i32, aux),
        94..=111 | 189 | 202 => guide::dispatch(operation, data, now, aux),
        112..=117 | 200..=201 => resend::dispatch(operation, data, now, aux),
        155 => lane_io::blank(data, now),
        190 => lane_io::gate(operation, data, now),
        191 | 204 => lane_io::navi(operation,data,now,aux),
        196 if data.is_empty() => trap_trace::hud_input(now,aux),
        193 | 205 | 216 => log_fence::dispatch(operation, data, now, aux),
        148..=154 => tunnel_relay::dispatch(operation, data, now, aux),
        130..=145 | 208..=211 => tunnel_output::dispatch(operation, data, now, aux),
        _ => None,
    };
    let Some(code) = answer else {
        return -1;
    };
    if !matches!(
        operation,
        7 | 11 | 25 | 29 | 30 | 35 | 36 | 39 | 42 | 45 | 49 | 53 | 54 | 57 | 59 | 64 | 72 | 80..=82 | 112 | 146 | 219 | 169..=173 | 176..=178 | 180..=184 | 186 | 190 | 194 | 196 | 200 | 203 | 205 | 207
    ) && array.write(0, data).is_err()
    {
        return -1;
    }
    code
}

// The three array positions never change type. This lets Dalvik use one
// typed registration per family without boxing, casting a JNI reference or
// allocating a parameter array. A failed command never tries another codec.
#[inline(never)]
unsafe extern "system" fn native_frames(
    env: JniEnv,
    class: *mut c_void,
    op: i32,
    src: *mut c_void,
    dst: *mut c_void,
    words: *mut c_void,
    a: i32,
    b: i32,
    c: i32,
    d: i32,
) -> i32 {
    // SAFETY: src and dst are byte[], words is int[], local to this native
    // call. The selected operation validates all lengths before committing.
    unsafe {
        match op {
            1 => i32::from(native_encode_lane(env, class, src, a, b, c, d)),
            2 if matches!(c, 0 | 1) => native_recolour_frame(env, class, src, a, b, c as u8, dst),
            3 => native_aa_step_hint(env, class, a, b, c),
            4 if src.is_null() => i32::from(native_encode_aa_frame(env, words, dst, [a, b, c, d])),
            5 => native_stock_directions(env, class, src),
            6 => i32::from(native_render_junction(env, class, src, a)),
            7 => native_cp_exits(env, class, words),
            8 => native_cp_lane(env, class, src, words),
            9 => native_lane_info(env, class, src, dst, words),
            10 => lane_data(env, class, a, b, src, dst),
            11 => native_capture(env, class, src, dst, words),
            _ => -1,
        }
    }
}

#[inline(never)]
unsafe extern "system" fn native_timing(
    env: JniEnv,
    class: *mut c_void,
    kind: i32,
    op: i32,
    src: *mut c_void,
    words: *mut c_void,
    value: i32,
    at: i64,
    other: i64,
) -> i32 {
    // SAFETY: each operation borrows only the declared byte[] and int[].
    // The clocks are separate jlong values, including across the ARM stack.
    unsafe {
        match kind {
            1 => native_stock_state(env, class, op, src, value, at),
            2 => native_lane_estimate(env, class, op, src, words, at, other),
            3 => native_tunnel_motion(env, class, words, op, value, at, other),
            _ => -1,
        }
    }
}

d_kitkat_rt::jni_registry! {
    "kr/danpung/dnative/DLanesBridge", methods, METHOD_COUNT => [
        (native_abi_version, "nativeAbiVersion", "()I"),
        (native_frames, "nativeFrames", "(I[B[B[IIIII)I"),
        (native_timing, "nativeTiming", "(II[B[IIJJ)I"),
        (cp_compose, "nativeEncodeCpFrame", "([B[I[I[I[I)I"),
        (native_cp_junction, "nativeCpJunction", "([I[I)I"),
        (cp_angles, "nativeCpAngles", "(II[I[I[I)Z"),
        (native_guidance, "nativeGuidance", "(I[IJJ)I"),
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
