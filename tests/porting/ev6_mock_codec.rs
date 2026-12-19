// SPDX-License-Identifier: GPL-3.0-or-later
//! ARM ABI 시험 전용. 한 번에 스테레오 4프레임을 내보내 분할 복사를 검사한다.
#![no_std]
#![allow(non_snake_case)]

use core::ffi::c_void;

type Handle = *mut c_void;
static INFO: [i32; 3] = [48_000, 4, 2];

#[no_mangle]
pub extern "C" fn aacDecoder_Open(kind: i32, layers: u32) -> Handle {
    if kind != 0 || layers != 1 {
        return core::ptr::null_mut();
    }
    INFO.as_ptr().cast_mut().cast()
}

#[no_mangle]
pub unsafe extern "C" fn aacDecoder_ConfigRaw(
    _: Handle,
    raw: *mut *mut u8,
    len: *const u32,
) -> i32 {
    i32::from(*len != 2 || **raw != 0x11 || *(*raw).add(1) != 0x90)
}

#[no_mangle]
pub unsafe extern "C" fn aacDecoder_Fill(
    _: Handle,
    _: *mut *mut u8,
    size: *const u32,
    valid: *mut u32,
) -> i32 {
    i32::from(*size == 0 || *size != *valid)
}

#[no_mangle]
pub unsafe extern "C" fn aacDecoder_DecodeFrame(_: Handle, pcm: *mut i16, n: i32, _: u32) -> i32 {
    if n < 8 {
        return 1;
    }
    for i in 0..8 {
        pcm.add(i).write(41 + i as i16);
    }
    0
}

#[no_mangle]
pub extern "C" fn aacDecoder_GetStreamInfo(_: Handle) -> *const i32 {
    INFO.as_ptr()
}

#[no_mangle]
pub extern "C" fn aacDecoder_Close(_: Handle) {}

#[no_mangle]
pub unsafe extern "C" fn opus_decoder_create(rate: i32, channels: i32, err: *mut i32) -> Handle {
    *err = i32::from(rate != 48000 || channels != 2);
    INFO.as_ptr().cast_mut().cast()
}

#[no_mangle]
pub unsafe extern "C" fn opus_encoder_create(
    rate: i32,
    channels: i32,
    mode: i32,
    err: *mut i32,
) -> Handle {
    if mode != 2048 {
        return core::ptr::null_mut();
    }
    opus_decoder_create(rate, channels, err)
}

#[no_mangle]
pub unsafe extern "C" fn opus_decode(
    _: Handle,
    _: *const u8,
    _: i32,
    pcm: *mut i16,
    n: i32,
    _: i32,
) -> i32 {
    if n < 4 {
        return -1;
    }
    for i in 0..8 {
        pcm.add(i).write(21 + i as i16);
    }
    4
}

#[no_mangle]
pub unsafe extern "C" fn opus_encode(
    _: Handle,
    pcm: *const i16,
    n: i32,
    out: *mut u8,
    cap: i32,
) -> i32 {
    if n != 960 || *pcm != 0 || cap < 3 {
        return -1;
    }
    out.write(0x5a);
    out.add(1).write(1);
    out.add(2).write(2);
    3
}

#[no_mangle]
pub extern "C" fn opus_decoder_destroy(_: Handle) {}

#[no_mangle]
pub extern "C" fn opus_encoder_destroy(_: Handle) {}
