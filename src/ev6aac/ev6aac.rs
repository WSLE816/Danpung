// SPDX-License-Identifier: GPL-3.0-or-later
//! 선택형 CarPlay AudioConverter. 기존 EV6 변환기와 같은 다섯 C ABI를 제공한다.
//! AAC-LC와 Opus 코덱은 번들하지 않고 차량에 설치된 제공자만 호출한다.
#![no_std]
#![deny(unsafe_op_in_unsafe_fn)]

mod providers;
mod stream;

use core::{
    ffi::{c_char, c_void},
    mem::size_of,
    ptr,
};
use providers::{Aac, Opus};

const MAGIC: u32 = 0x4556_3641;
const UNSUPPORTED: i32 = -6735;
const NO_MEMORY: i32 = -6728;
const PARAM: i32 = -6705;
const AAC: u32 = 0x6161_6320;
const LPCM: u32 = 0x6c70_636d;
const OPUS: u32 = 0x6f70_7573;
const MAX_FRAMES: u32 = 5760;
const AAC_SAMPLES: u32 = MAX_FRAMES * 2;
const VOIP: i32 = 2048;
const RESET_OPUS: i32 = 4028;
const CLEAR_AAC: i32 = 0x0603;

extern "C" {
    fn malloc(size: usize) -> *mut c_void;
    fn free(p: *mut c_void);
    fn __android_log_print(priority: i32, tag: *const c_char, fmt: *const c_char, ...) -> i32;
}

#[repr(C)]
pub struct Format {
    rate: u32,
    codec: u32,
    flags: u32,
    packet_bytes: u32,
    packet_frames: u32,
    frame_bytes: u32,
    channels: u32,
    bits: u32,
    reserved: u32,
}
const _: () = assert!(size_of::<Format>() == 0x24);

#[derive(Clone, Copy)]
enum Codec {
    Aac(&'static Aac),
    Decode(&'static Opus),
    Encode(&'static Opus),
}

#[repr(C)]
struct Converter {
    magic: u32,
    api: Codec,
    state: *mut c_void,
    pcm: *mut i16,
    channels: u32,
    packet_frames: u32,
    buffered: u32,
    position: u32,
    packets: u32,
    errors: u32,
    filling: bool,
}

fn aac_config(rate: u32, channels: u32) -> Option<[u8; 2]> {
    let rates = [
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    ];
    let index = rates.iter().position(|&v| v == rate)? as u8;
    Some([0x10 | index >> 1, (index << 7) | (channels as u8) << 3])
}

fn opus_frames(rate: u32, requested: u32) -> u32 {
    // 2.5, 5, 10, 20, 40, 60 ms만 허용한다. 그 외에는 20 ms를 사용한다.
    let step = rate / 400;
    for n in [1, 2, 4, 8, 16, 24] {
        if requested == step * n {
            return requested;
        }
    }
    step * 8
}

impl Codec {
    fn select(input: &Format, output: &Format) -> Option<Self> {
        if input.rate != output.rate
            || input.channels != output.channels
            || !(1..=2).contains(&input.channels)
        {
            return None;
        }
        if input.codec == AAC && output.codec == LPCM && output.bits == 16 {
            aac_config(input.rate, input.channels)?;
            return Some(Self::Aac(providers::aac()?));
        }
        if !matches!(input.rate, 8000 | 12000 | 16000 | 24000 | 48000) {
            return None;
        }
        match (input.codec, output.codec) {
            (OPUS, LPCM) if output.bits == 16 => Some(Self::Decode(providers::opus()?)),
            (LPCM, OPUS) if input.bits == 16 => Some(Self::Encode(providers::opus()?)),
            _ => None,
        }
    }

    fn capacity(self, input: &Format, output: &Format) -> (u32, u32) {
        let fallback = |default| match input.packet_frames {
            0 => default,
            n => n.min(MAX_FRAMES),
        };
        match self {
            Self::Aac(_) => (fallback(1024), AAC_SAMPLES),
            Self::Decode(_) => (fallback(input.rate / 50), MAX_FRAMES * input.channels),
            Self::Encode(_) => {
                let frames = opus_frames(output.rate, output.packet_frames);
                (frames, frames * input.channels)
            }
        }
    }

    fn create(self, input: &Format) -> Result<*mut c_void, i32> {
        let (rate, channels) = (input.rate as i32, input.channels as i32);
        let mut error = 0;
        // SAFETY: select가 채널·표본율과 함수표를 확인했다. 실패한 핸들도 정확히 한 번 해제한다.
        let state = unsafe {
            match self {
                Self::Aac(api) => {
                    let mut config = aac_config(input.rate, input.channels).ok_or(UNSUPPORTED)?;
                    let state = (api.open)(0, 1);
                    if state.is_null() {
                        return Err(NO_MEMORY);
                    }
                    error = (api.configure)(state, &mut config.as_mut_ptr(), &2);
                    state
                }
                Self::Decode(api) => (api.new_decoder)(rate, channels, &mut error),
                Self::Encode(api) => (api.new_encoder)(rate, channels, VOIP, &mut error),
            }
        };
        if state.is_null() {
            return Err(UNSUPPORTED);
        }
        if error != 0 {
            unsafe { (self.destroy())(state) };
            return Err(UNSUPPORTED);
        }
        Ok(state)
    }

    fn destroy(self) -> providers::Destroy {
        match self {
            Self::Aac(api) => api.close,
            Self::Decode(api) => api.free_decoder,
            Self::Encode(api) => api.free_encoder,
        }
    }
}

/// # Safety
/// 입력과 출력은 유효한 36바이트 형식 구조체, result는 독립적인 핸들 출력 포인터여야 한다.
#[no_mangle]
pub unsafe extern "C" fn ev6_AudioConverterNew(
    input: *const Format,
    output: *const Format,
    result: *mut *mut c_void,
) -> i32 {
    let (Some(input), Some(output), Some(result)) =
        (unsafe { (input.as_ref(), output.as_ref(), result.as_mut()) })
    else {
        return PARAM;
    };
    *result = ptr::null_mut();
    let Some(api) = Codec::select(input, output) else {
        return UNSUPPORTED;
    };
    let (packet_frames, samples) = api.capacity(input, output);
    // 한 번 할당한 헤더 바로 뒤에 방향별 최대 PCM 표본만 보관한다.
    let size = size_of::<Converter>() + samples as usize * size_of::<i16>();
    let slot = unsafe { malloc(size) }.cast::<Converter>();
    if slot.is_null() {
        return NO_MEMORY;
    }
    let state = match api.create(input) {
        Ok(p) => p,
        Err(code) => {
            unsafe { free(slot.cast()) };
            return code;
        }
    };
    // SAFETY: 포인터를 게시하기 전에 헤더를 전부 초기화한다. 미사용 PCM은 읽지 않는다.
    unsafe {
        slot.write(Converter {
            magic: MAGIC,
            api,
            state,
            pcm: slot.add(1).cast(),
            channels: input.channels,
            packet_frames,
            buffered: 0,
            position: 0,
            packets: 0,
            errors: 0,
            filling: false,
        });
        __android_log_print(
            4,
            c"EV6AAC".as_ptr(),
            c"convert %08x -> %08x, %u Hz, %u ch".as_ptr(),
            input.codec,
            output.codec,
            input.rate,
            input.channels,
        );
    }
    *result = slot.cast();
    0
}

// 변환기마다 호출 스레드는 한 개다. 외부 입력 콜백의 동기 재진입은 허용하지 않는다.
unsafe fn live(handle: *mut c_void) -> Option<*mut Converter> {
    let c = handle.cast::<Converter>();
    if c.is_null() || unsafe { (*c).magic != MAGIC || (*c).filling } {
        None
    } else {
        Some(c)
    }
}

/// # Safety
/// New로 받은 핸들을 해당 소유자가 한 번만 해제한다.
#[no_mangle]
pub unsafe extern "C" fn ev6_AudioConverterDispose(handle: *mut c_void) -> i32 {
    let Some(c) = (unsafe { live(handle) }) else {
        return PARAM;
    };
    unsafe {
        (*c).magic = 0;
        ((*c).api.destroy())((*c).state);
        __android_log_print(
            4,
            c"EV6AAC".as_ptr(),
            c"closed after %u packets (%u errors)".as_ptr(),
            (*c).packets,
            (*c).errors,
        );
        free(handle);
    }
    0
}

/// # Safety
/// New로 받은 핸들에 대해 Fill과 직렬화한다.
#[no_mangle]
pub unsafe extern "C" fn ev6_AudioConverterReset(handle: *mut c_void) -> i32 {
    let Some(c) = (unsafe { live(handle) }) else {
        return PARAM;
    };
    unsafe {
        (*c).buffered = 0;
        (*c).position = 0;
        let state = (*c).state;
        match (*c).api {
            Codec::Aac(api) => {
                if let Some(control) = api.control {
                    control(state, CLEAR_AAC, 1);
                }
            }
            Codec::Decode(api) => {
                if let Some(control) = api.decoder_ctl {
                    control(state, RESET_OPUS);
                }
            }
            Codec::Encode(api) => {
                if let Some(control) = api.encoder_ctl {
                    control(state, RESET_OPUS);
                }
            }
        }
    }
    0
}

/// # Safety
/// handle은 New에서 받은 핸들이다. 설정은 ASBD에서 결정하므로 외부 속성 버퍼는 읽지 않는다.
#[no_mangle]
pub unsafe extern "C" fn ev6_AudioConverterSetProperty(
    handle: *mut c_void,
    _id: u32,
    _size: u32,
    _data: *const c_void,
) -> i32 {
    if unsafe { live(handle) }.is_some() {
        0
    } else {
        PARAM
    }
}
