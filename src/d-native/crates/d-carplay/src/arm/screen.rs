// SPDX-License-Identifier: GPL-3.0-or-later
//! 지터 버퍼 훅과 ProcessFrames 화면 수신 유예.
//!
//! 화면 레코드는 r1과 같이 V039 ProcessFrames 스택 [sp+248, sp+308)(명령 데이터그램 자리,
//! 프레임 처리 중에는 미사용)에 두고 헤더·본문 호출이 공유한다. 감사된 순정 평문 NetSocket
//! 판독기에서만 FD 유예를 쓰고, 그 밖의 판독기는 원래 콜백을 그대로 부른다.
use super::{cf, link, sys};
use crate::{grace::FrameGrace, nav_audio};
use core::{
    ffi::c_void,
    mem::{size_of, MaybeUninit},
    ptr,
    sync::atomic::{AtomicU32, Ordering},
};
use d_kitkat_rt::abi_generated::DCarPlayCtxV2;

// ------------------------------------------------------------------ nav
pub unsafe extern "C" fn nav_initialized(_: *const DCarPlayCtxV2, stream: *mut c_void) {
    if !stream.is_null() {
        nav_audio::initialized(stream.cast());
    }
}
pub unsafe extern "C" fn nav_begin(_: *const DCarPlayCtxV2, q: *mut c_void, bytes: u32) {
    if !q.is_null() {
        nav_audio::begin(q.cast(), bytes);
    }
}
pub unsafe extern "C" fn nav_signal(_: *const DCarPlayCtxV2, cond: *mut c_void, q: *mut c_void) -> i32 {
    if q.is_null() {
        return sys::pthread_cond_signal(cond);
    }
    nav_audio::signal(q.cast(), || sys::pthread_cond_signal(cond))
}
pub unsafe extern "C" fn nav_wait(
    _: *const DCarPlayCtxV2,
    cond: *mut c_void,
    mutex: *mut c_void,
    q: *mut c_void,
) -> i32 {
    if q.is_null() {
        return sys::pthread_cond_wait(cond, mutex);
    }
    nav_audio::wait(q.cast(), || sys::pthread_cond_wait(cond, mutex))
}
pub unsafe extern "C" fn nav_copy(
    _: *const DCarPlayCtxV2,
    out: *mut c_void,
    source: *const c_void,
    bytes: u32,
    q: *mut c_void,
) -> *mut c_void {
    let copy = || sys::memcpy(out, source, bytes as usize).cast::<u8>();
    if q.is_null() {
        return copy().cast();
    }
    let nav_db_code = super::mailbox()
        .and_then(|m| m.policy().ok())
        .map_or(0, |p| p.nav_db_code());
    nav_audio::copy_with_gain(q.cast(), bytes, nav_db_code, copy).cast()
}
pub unsafe extern "C" fn nav_short(_: *const DCarPlayCtxV2, q: *mut c_void, missing: u32, first: u32) -> i32 {
    if q.is_null() {
        return 0;
    }
    nav_audio::short(q.cast(), missing, first)
}
pub unsafe extern "C" fn nav_reset(_: *const DCarPlayCtxV2, q: *mut c_void) {
    if !q.is_null() {
        nav_audio::reset(q.cast());
    }
}
pub unsafe extern "C" fn nav_free(ctx: *const DCarPlayCtxV2, pool: *mut c_void, q: *mut c_void) {
    if !ctx.is_null() && !q.is_null() && !pool.is_null() {
        if let Some(tail) = nav_audio::Tail::of(q.cast()) {
            let c = super::core(ctx);
            let [policy, codec, hz, ch, rebuf, grace, wake, part, full, init] = tail.summary();
            let log: unsafe extern "C" fn(*const c_void, *const core::ffi::c_char, i32, *const core::ffi::c_char, ...) =
                core::mem::transmute(cf::target(c.table, cf::row::LOG_PRINT));
            log(cf::target(c.table, cf::row::LOG_CATEGORY) as *const c_void, c"danpung-climate".as_ptr(), 50,
                c"danpung-nav-audio v=3 policy=%u codec=%u hz=%u ch=%u rebuf=%u grace=%u wake=%u part=%u full=%u init_ms=%u\n".as_ptr(),
                policy, codec, hz, ch, rebuf, grace, wake, part, full, init);
        }
    }
    sys::free(pool);
}

// ------------------------------------------------------------------ screen
const HEADER: u32 = 1;
const BODY: u32 = 2;
const HEADER_BYTES: u32 = 128;
const TIMEOUT: i32 = -6722;
const CANCEL: i32 = -6723;
const INVALID: i32 = -22;

#[repr(C)]
struct Record {
    frame: FrameGrace,
    generation: u32,
    socket: usize,
    reader: usize,
    eligible: u32,
    reported: u32,
}
const _: () = assert!(size_of::<Record>() <= 60);

type ReadFn = unsafe extern "C" fn(*mut c_void, u32, u32, *mut u8, *mut u32, i32, i32) -> i32;
static READER_CACHE: AtomicU32 = AtomicU32::new(0);

unsafe fn word(base: *const u8, offset: usize) -> u32 {
    ptr::read_unaligned(base.wrapping_add(offset).cast::<u32>())
}

fn fnv(code: *const u8, size: usize) -> u32 {
    let mut hash = 2_166_136_261u32;
    for i in 0..size {
        hash = (hash ^ u32::from(unsafe { *code.wrapping_add(i) })).wrapping_mul(16_777_619);
    }
    hash
}

/// 감사된 V039 평문 판독기만 원시 FD 연속 읽기를 허용한다. 세 구간은 콜백 자신의 실행
/// 페이지 안에 있고, 제공 라이브러리는 살아 있는 Core의 DT_NEEDED로 적재돼 있다.
fn known_reader(callback: usize) -> bool {
    let address = callback as u32;
    if address & 0xfff != 0xbe1 {
        return false;
    }
    if READER_CACHE.load(Ordering::Acquire) == address {
        return true;
    }
    let p = callback.wrapping_sub(1) as *const u8;
    if fnv(p, 266) != 0xea8e_0324
        || fnv(p.wrapping_sub(0x310), 430) != 0xcd2c_667c
        || fnv(p.wrapping_sub(0x438), 26) != 0x0cd8_496a
    {
        return false;
    }
    READER_CACHE.store(address, Ordering::Release);
    true
}

/// 마지막 완료 프레임 UpTicks(sp+48)와 OEM 무활동 간격(sp+64)으로 남은 송신자 시간(ms).
unsafe fn sender_left_ms(table: *const i32, stack: *const u8) -> u32 {
    let last = ptr::read_unaligned(stack.wrapping_add(48).cast::<u64>());
    let interval = ptr::read_unaligned(stack.wrapping_add(64).cast::<u64>());
    let up_ticks: unsafe extern "C" fn() -> u64 =
        core::mem::transmute::<usize, _>(cf::target(table, cf::row::UP_TICKS));
    let now = up_ticks();
    crate::grace::sender_budget_ms(last, interval, now)
}

unsafe fn error(screen: *mut u8, record: &mut Record, phase: u32, expected: u32, got: u32, result: i32) -> i32 {
    let source = match result {
        CANCEL => 4,
        TIMEOUT => phase,
        _ => 5,
    };
    let grace = if record.frame.used != 0 && record.reported == 0 {
        if result == CANCEL { 4 } else { 3 }
    } else {
        0
    };
    if record.generation != 0 {
        link::screen(screen as usize, record.generation, source, expected, got, result, grace);
    }
    record.reported = 1;
    result
}

unsafe fn read(
    ctx: *const DCarPlayCtxV2,
    screen: *mut u8,
    stack: *const u8,
    socket: *mut u8,
    dest: *mut u8,
    phase: u32,
) -> i32 {
    let record = &mut *(stack.wrapping_add(248) as *mut Record);
    let expected = if phase == HEADER { HEADER_BYTES } else { word(screen, 56) };
    let reader = ptr::read_unaligned(socket.wrapping_add(20).cast::<usize>());
    let read_fn: ReadFn = core::mem::transmute::<usize, ReadFn>(reader);
    if phase == HEADER {
        record.frame = FrameGrace::default();
        record.socket = socket as usize;
        record.reader = reader;
        record.reported = 0;
        record.generation = link::screen_generation(screen as usize);
        record.eligible = u32::from(
            record.generation != 0 && word(socket, 0) == 0x6e73_6f63 && known_reader(reader),
        );
    }
    if record.eligible == 0 {
        let status = read_fn(socket.cast(), expected, expected, dest, ptr::null_mut(), 0, 0xffff_0000u32 as i32);
        return if status != 0 { error(screen, record, phase, 0, 0, status) } else { 0 };
    }
    if phase == BODY
        && (socket as usize != record.socket
            || reader != record.reader
            || link::screen_generation(screen as usize) != record.generation)
    {
        let (e, g) = (record.frame.expected, record.frame.got);
        return error(screen, record, phase, e, g, CANCEL);
    }
    if expected > 0x7fff_ffff - HEADER_BYTES || (expected != 0 && dest.is_null()) {
        return error(screen, record, phase, 0, 0, INVALID);
    }
    let used = record.frame.used;
    let mut count = 0u32;
    let initial = if used != 0 {
        if expected != 0 { TIMEOUT } else { 0 }
    } else {
        read_fn(socket.cast(), expected, expected, dest, &mut count, 0, 0xffff_0000u32 as i32)
    };
    let prefix = if phase == BODY { HEADER_BYTES } else { 0 };
    // 하위 콜백은 소켓 대기 전에 자기 선읽기 버퍼를 비운다. 다른 생산자 바이트를 건너뛰지 않는다.
    if initial == TIMEOUT && word(socket, 36) != word(socket, 40) {
        return error(screen, record, phase, prefix.wrapping_add(expected), prefix.wrapping_add(count), initial);
    }
    let data = word(socket, 4) as i32;
    let cancel = word(socket, 16) as i32;
    let command = word(screen, 748) as i32;
    let live = record.generation == link::screen_generation(screen as usize)
        && word(socket, 8) == 0
        && data == word(socket, 4) as i32;
    if initial == 0 && !live {
        return error(screen, record, phase, prefix.wrapping_add(expected), prefix.wrapping_add(count), CANCEL);
    }
    let table = (*ctx).host.relative_table;
    let left = sender_left_ms(table, stack);
    let dst = if expected == 0 {
        &mut [][..]
    } else {
        core::slice::from_raw_parts_mut(dest.cast::<MaybeUninit<u8>>(), expected as usize)
    };
    let result = record.frame.read_fds(
        data,
        cancel,
        command,
        phase,
        dst,
        count,
        initial,
        left,
        crate::grace::DEFAULT_CAP_MS,
    );
    let (e, g) = (record.frame.expected, record.frame.got);
    if used == 0 && record.frame.used != 0 {
        link::screen(screen as usize, record.generation, 0, e, g, 0, 1);
    }
    if result != 0 {
        return error(screen, record, phase, e, g, result);
    }
    if record.frame.used != 0 && record.reported == 0 && (phase == BODY || word(screen, 56) == 0) {
        link::screen(screen as usize, record.generation, 0, e, g, 0, 2);
        record.reported = 1;
    }
    0
}

pub unsafe extern "C" fn header(
    ctx: *const DCarPlayCtxV2,
    screen: *mut c_void,
    stack: *const c_void,
    socket: *mut i32,
    buf: *mut u8,
) -> i32 {
    read(ctx, screen.cast(), stack.cast(), socket.cast(), buf, HEADER)
}

pub unsafe extern "C" fn body(
    ctx: *const DCarPlayCtxV2,
    screen: *mut c_void,
    stack: *const c_void,
    socket: *mut i32,
    buf: *mut u8,
) -> i32 {
    read(ctx, screen.cast(), stack.cast(), socket.cast(), buf, BODY)
}
