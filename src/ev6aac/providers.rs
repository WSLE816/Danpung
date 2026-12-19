// SPDX-License-Identifier: GPL-3.0-or-later
//! 차량의 FDK·Opus 함수표를 한 번만 해석한다. 입력 콜백이나 오디오 처리 중에는 잠그지 않는다.

use core::{
    cell::UnsafeCell,
    ffi::{c_char, c_void, CStr},
    mem,
};

type Handle = *mut c_void;
pub type Destroy = unsafe extern "C" fn(Handle);
type Control = unsafe extern "C" fn(Handle, i32, ...) -> i32;

#[repr(C)]
pub struct StreamInfo {
    pub rate: i32,
    pub frames: i32,
    pub channels: i32,
}

pub struct Aac {
    pub open: unsafe extern "C" fn(i32, u32) -> Handle,
    pub configure: unsafe extern "C" fn(Handle, *mut *mut u8, *const u32) -> i32,
    pub fill: unsafe extern "C" fn(Handle, *mut *mut u8, *const u32, *mut u32) -> i32,
    pub decode: unsafe extern "C" fn(Handle, *mut i16, i32, u32) -> i32,
    pub info: unsafe extern "C" fn(Handle) -> *const StreamInfo,
    pub control: Option<unsafe extern "C" fn(Handle, i32, i32) -> i32>,
    pub close: Destroy,
}

pub struct Opus {
    pub new_decoder: unsafe extern "C" fn(i32, i32, *mut i32) -> Handle,
    pub decode: unsafe extern "C" fn(Handle, *const u8, i32, *mut i16, i32, i32) -> i32,
    pub free_decoder: Destroy,
    pub decoder_ctl: Option<Control>,
    pub new_encoder: unsafe extern "C" fn(i32, i32, i32, *mut i32) -> Handle,
    pub encode: unsafe extern "C" fn(Handle, *const i16, i32, *mut u8, i32) -> i32,
    pub free_encoder: Destroy,
    pub encoder_ctl: Option<Control>,
}

extern "C" {
    fn dlopen(name: *const c_char, mode: i32) -> Handle;
    fn dlsym(library: Handle, name: *const c_char) -> Handle;
    fn pthread_mutex_lock(mutex: Handle) -> i32;
    fn pthread_mutex_unlock(mutex: Handle) -> i32;
}

// KitKat Bionic의 PTHREAD_MUTEX_INITIALIZER는 0 한 워드다. Linux 호스트 시험용으로
// 같은 영 초기화와 충분한 정렬·공간을 제공한다.
#[repr(align(8))]
struct Mutex(UnsafeCell<[usize; 8]>);
// SAFETY: 이 저장소는 pthread_mutex_lock/unlock만 접근한다.
unsafe impl Sync for Mutex {}
static LOAD: Mutex = Mutex(UnsafeCell::new([0; 8]));

struct Cache<T>(UnsafeCell<Option<Option<T>>>);
// SAFETY: LOAD 안에서 최초 1회만 쓰며, 반환한 함수표와 라이브러리는 프로세스 수명 동안 유지한다.
unsafe impl<T: Sync> Sync for Cache<T> {}

impl<T> Cache<T> {
    const fn new() -> Self {
        Self(UnsafeCell::new(None))
    }

    fn get(&'static self, init: fn() -> Option<T>) -> Option<&'static T> {
        let lock = LOAD.0.get().cast();
        // SAFETY: 초기화 결과(실패 포함)는 잠금 아래 한 번만 게시한다.
        unsafe {
            if pthread_mutex_lock(lock) != 0 {
                return None;
            }
            let slot = self.0.get();
            if (*slot).is_none() {
                slot.write(Some(init()));
            }
            let result = (*slot).as_ref().and_then(Option::as_ref);
            pthread_mutex_unlock(lock);
            result
        }
    }
}

// FFI 함수의 정확한 형식은 위의 함수표에 있다. 선택 기호 누락은 None이다.
macro_rules! symbol {
    ($lib:expr, $key:expr) => {{
        let address = dlsym($lib, $key.as_ptr());
        mem::transmute::<Handle, Option<_>>(address)
    }};
}

fn aac_from(name: &CStr) -> Option<Aac> {
    // SAFETY: 이름은 정적 C 문자열이다. 열어 둔 핸들을 닫지 않아 함수 주소가 유효하다.
    unsafe {
        let lib = dlopen(name.as_ptr(), 0);
        if lib.is_null() {
            return None;
        }
        Some(Aac {
            open: symbol!(lib, c"aacDecoder_Open")?,
            configure: symbol!(lib, c"aacDecoder_ConfigRaw")?,
            fill: symbol!(lib, c"aacDecoder_Fill")?,
            decode: symbol!(lib, c"aacDecoder_DecodeFrame")?,
            info: symbol!(lib, c"aacDecoder_GetStreamInfo")?,
            control: symbol!(lib, c"aacDecoder_SetParam"),
            close: symbol!(lib, c"aacDecoder_Close")?,
        })
    }
}

pub fn aac() -> Option<&'static Aac> {
    static FDK: Cache<Aac> = Cache::new();
    FDK.get(|| {
        aac_from(c"libstagefright_soft_aacdec.so").or_else(|| aac_from(c"libbt-codec_aac_dec.so"))
    })
}

pub fn opus() -> Option<&'static Opus> {
    static OPUS: Cache<Opus> = Cache::new();
    // SAFETY: 제공자가 양방향 필수 함수를 모두 내보낼 때만 함수표를 게시한다.
    OPUS.get(|| unsafe {
        let lib = dlopen(c"libopus.so".as_ptr(), 0);
        if lib.is_null() {
            return None;
        }
        Some(Opus {
            new_decoder: symbol!(lib, c"opus_decoder_create")?,
            decode: symbol!(lib, c"opus_decode")?,
            free_decoder: symbol!(lib, c"opus_decoder_destroy")?,
            decoder_ctl: symbol!(lib, c"opus_decoder_ctl"),
            new_encoder: symbol!(lib, c"opus_encoder_create")?,
            encode: symbol!(lib, c"opus_encode")?,
            free_encoder: symbol!(lib, c"opus_encoder_destroy")?,
            encoder_ctl: symbol!(lib, c"opus_encoder_ctl"),
        })
    })
}
