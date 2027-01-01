// SPDX-License-Identifier: GPL-3.0-or-later
//! 지터 버퍼 훅과 ProcessFrames 화면 수신 유예.
//!
//! 헤더와 본문은 독립적으로 바인딩된다. 헤더에서 만들지 않은 Rust 상태를 순정 스택에서
//! 읽지 않는다. 감사된 순정 평문 NetSocket 판독기에만 FD 유예를 적용한다.
#![deny(unsafe_op_in_unsafe_fn)]

use super::{cf, link, sys};
use crate::{
    frame_handoff::{Handoff, Record},
    nav_audio, Spin,
};
use core::{
    ffi::c_void,
    mem::MaybeUninit,
    ptr,
    sync::atomic::{AtomicU32, Ordering},
};
use d_kitkat_rt::abi_generated::DCarPlayCtxV2;

// ------------------------------------------------------------------ nav
pub unsafe extern "C" fn nav_initialized(_: *const DCarPlayCtxV2, stream: *mut c_void) {
    if !stream.is_null() {
        // SAFETY: the initializer hook precedes publication of the live stream and its zeroed pool.
        unsafe { nav_audio::initialized(stream.cast()) };
    }
}
pub unsafe extern "C" fn nav_begin(ctx: *const DCarPlayCtxV2, q: *mut c_void, bytes: u32) {
    if q.is_null() {
        return;
    }
    let clock = || {
        if ctx.is_null() {
            return None;
        }
        // SAFETY: published cpc_table, same u64(void) PLT entry as the OEM
        // jitter-buffer reader. Read only on the first eligible refill.
        let now = unsafe {
            let address = cf::target(super::core(ctx).table, cf::row::UP_TICKS);
            if address == 0 {
                return None;
            }
            core::mem::transmute::<usize, unsafe extern "C" fn() -> u64>(address)()
        };
        Some(now)
    };
    // SAFETY: the playout hook holds the live jitter queue semaphore.
    unsafe { nav_audio::begin_at(q.cast(), bytes, clock) };
}
pub unsafe extern "C" fn nav_signal(
    _: *const DCarPlayCtxV2,
    cond: *mut c_void,
    q: *mut c_void,
) -> i32 {
    // SAFETY: preserve the OEM condition argument during its signal call.
    let signal = || unsafe { sys::pthread_cond_signal(cond) };
    if q.is_null() {
        return signal();
    }
    // SAFETY: the producer holds a live queue through signal.
    unsafe { nav_audio::signal(q.cast(), signal) }
}
pub unsafe extern "C" fn nav_wait(
    _: *const DCarPlayCtxV2,
    cond: *mut c_void,
    mutex: *mut c_void,
    q: *mut c_void,
) -> i32 {
    // SAFETY: the OEM waiter holds this mutex and owns the condition during wait.
    let wait = || unsafe { sys::pthread_cond_wait(cond, mutex) };
    if q.is_null() {
        return wait();
    }
    // SAFETY: the queue survives the wait and the OEM mutex is reacquired on return.
    unsafe { nav_audio::wait(q.cast(), wait) }
}
pub unsafe extern "C" fn nav_copy(
    _: *const DCarPlayCtxV2,
    out: *mut c_void,
    source: *const c_void,
    bytes: u32,
    q: *mut c_void,
) -> *mut c_void {
    // SAFETY: the original memcpy call owns a writable destination and a disjoint source of this size.
    let copy = || unsafe { sys::memcpy(out, source, bytes as usize).cast::<u8>() };
    if q.is_null() {
        return copy().cast();
    }
    let nav_db_code = super::mailbox()
        .and_then(|m| m.policy().ok())
        .map_or(0, |p| p.nav_db_code());
    // SAFETY: the playout lock pins q and the copied PCM destination until return.
    unsafe { nav_audio::copy_with_gain(q.cast(), bytes, nav_db_code, copy).cast() }
}
pub unsafe extern "C" fn nav_short(
    _: *const DCarPlayCtxV2,
    q: *mut c_void,
    missing: u32,
    first: u32,
) -> i32 {
    if q.is_null() {
        return 0;
    }
    // SAFETY: the caller owns the queue lock and its pending node on shortage.
    unsafe { nav_audio::short(q.cast(), missing, first) }
}
pub unsafe extern "C" fn nav_reset(_: *const DCarPlayCtxV2, q: *mut c_void) {
    if !q.is_null() {
        // SAFETY: the OEM reset hook runs on a live locked queue.
        unsafe { nav_audio::reset(q.cast()) };
    }
}
pub unsafe extern "C" fn nav_free(ctx: *const DCarPlayCtxV2, pool: *mut c_void, q: *mut c_void) {
    if !ctx.is_null() && !q.is_null() && !pool.is_null() {
        // SAFETY: the destructor still owns q and its pool until the free below.
        if let Some(tail) = unsafe { nav_audio::Tail::of(q.cast()) } {
            let [policy, codec, hz, ch, rebuf, grace, wake, part, full, init] = tail.summary();
            let [lead_ms,primed] = tail.leads();
            // SAFETY: the published context carries cpc_table, including LogPrintF
            // and its category. Each variadic %u receives an unsigned 32-bit value.
            unsafe {
                let c = super::core(ctx);
                let entry = cf::target(c.table, cf::row::LOG_PRINT);
                if entry != 0 {
                    let log: unsafe extern "C" fn(
                        *const c_void,
                        *const core::ffi::c_char,
                        i32,
                        *const core::ffi::c_char,
                        ...
                    ) = core::mem::transmute(entry);
                    log(cf::target(c.table, cf::row::LOG_CATEGORY) as *const c_void, c"danpung-climate".as_ptr(), 50,
                        c"danpung-nav-audio v=4 policy=%u codec=%u hz=%u ch=%u rebuf=%u grace=%u wake=%u part=%u full=%u init_ms=%u lead_ms=%u primed=%u\n".as_ptr(),
                        policy, codec, hz, ch, rebuf, grace, wake, part, full, init, lead_ms, primed);
                }
            }
        }
    }
    // SAFETY: this replaces the one OEM free of this pool. No tail borrow survives it.
    unsafe { sys::free(pool) };
}

// ------------------------------------------------------------------ screen
const HEADER: u32 = 1;
const BODY: u32 = 2;
const HEADER_BYTES: u32 = 128;
const TIMEOUT: i32 = -6722;
const CANCEL: i32 = -6723;
const INVALID: i32 = -22;
static FRAMES: Spin<Handoff> = Spin::new(Handoff::new());

type ReadFn = unsafe extern "C" fn(*mut c_void, u32, u32, *mut u8, *mut u32, i32, i32) -> i32;
static READER_CACHE: AtomicU32 = AtomicU32::new(0);

/// The caller supplies a live object containing the selected initialized u32 field.
unsafe fn word(base: *const u8, offset: usize) -> u32 {
    // SAFETY: the OEM ABI defines byte offsets, not a Rust object alignment.
    unsafe { ptr::read_unaligned(base.wrapping_add(offset).cast::<u32>()) }
}

/// The caller supplies the live NetSocket callback in a readable executable mapping.
/// Thumb entry and all three ranges must fit in that same KitKat 4KiB page.
unsafe fn known_reader(callback: *const c_void) -> bool {
    let address = callback.addr() as u32;
    if address & 0xfff != 0xbe1 {
        return false;
    }
    if READER_CACHE.load(Ordering::Acquire) == address {
        return true;
    }
    let p = callback.cast::<u8>().wrapping_sub(1);
    // The offset gate above places every byte in [page+0x7a8, page+0xcea).
    // The callback provider is a DT_NEEDED dependency of the live Core.
    let fingerprint = |back: usize, size: usize| {
        let mut hash = 2_166_136_261u32;
        for i in 0..size {
            // SAFETY: the three constants below keep the read in the mapped code page.
            let byte = unsafe { *p.wrapping_sub(back).wrapping_add(i) };
            hash = (hash ^ u32::from(byte)).wrapping_mul(16_777_619);
        }
        hash
    };
    if fingerprint(0, 266) != 0xea8e_0324
        || fingerprint(0x310, 430) != 0xcd2c_667c
        || fingerprint(0x438, 26) != 0x0cd8_496a
    {
        return false;
    }
    READER_CACHE.store(address, Ordering::Release);
    true
}

/// 마지막 완료 프레임 UpTicks(sp+48)와 OEM 무활동 간격(sp+64)으로 남은 송신자 시간(ms).
unsafe fn sender_left_ms(table: *const i32, stack: *const u8) -> u32 {
    // SAFETY: ProcessFrames initializes these two deadline fields before calling its reader.
    let (last, interval) = unsafe {
        (
            ptr::read_unaligned(stack.wrapping_add(48).cast::<u64>()),
            ptr::read_unaligned(stack.wrapping_add(64).cast::<u64>()),
        )
    };
    // SAFETY: the caller provides the bound cpc_table. UP_TICKS has the C u64(void) ABI.
    let now = unsafe {
        let address = cf::target(table, cf::row::UP_TICKS);
        if address == 0 {
            return 0;
        }
        let up_ticks: unsafe extern "C" fn() -> u64 = core::mem::transmute(address);
        up_ticks()
    };
    crate::grace::sender_budget_ms(last, interval, now)
}

fn error(
    screen: *mut u8,
    record: &mut Record,
    phase: u32,
    expected: u32,
    got: u32,
    result: i32,
) -> i32 {
    let source = match result {
        CANCEL => 4,
        TIMEOUT => phase,
        _ => 5,
    };
    let grace = if record.frame.used != 0 && !record.reported {
        if result == CANCEL {
            4
        } else {
            3
        }
    } else {
        0
    };
    if record.generation != 0 {
        link::screen(
            screen.addr(),
            record.generation,
            source,
            expected,
            got,
            result,
            grace,
        );
    }
    record.reported = true;
    result
}

/// # Safety
/// Both trampolines pass the current ProcessFrames stack and its live screen,
/// socket and destination. The socket owns its C reader, and the OEM allocation
/// covers the requested header or the payload length at screen+56.
unsafe fn read(
    ctx: *const DCarPlayCtxV2,
    screen: *mut u8,
    stack: *const u8,
    socket: *mut u8,
    dest: *mut u8,
    phase: u32,
) -> i32 {
    let owner = (screen.addr(), stack.addr());
    if ctx.is_null() || screen.is_null() || stack.is_null() || socket.is_null() {
        FRAMES.with(|h| h.take(owner));
        return INVALID;
    }
    let mut record = if phase == HEADER {
        Record::default()
    } else {
        FRAMES.with(|h| h.take(owner)).unwrap_or_default()
    };
    // SAFETY: the original stack and objects are live until this callback returns.
    // No lock is held during a socket, clock, or logging call.
    let result = unsafe { read_phase(ctx, screen, stack, socket, dest, phase, &mut record) };
    if phase == HEADER {
        FRAMES.with(|h| {
            h.finish(
                owner,
                (result == 0).then_some(record),
                link::screen_generation,
            )
        });
    }
    result
}

/// Same live OEM inputs as read. The record is private to this invocation.
unsafe fn read_phase(
    ctx: *const DCarPlayCtxV2,
    screen: *mut u8,
    stack: *const u8,
    socket: *mut u8,
    dest: *mut u8,
    phase: u32,
    record: &mut Record,
) -> i32 {
    let expected = if phase == HEADER {
        HEADER_BYTES
    } else {
        // SAFETY: ProcessFrames decoded the payload size before calling the body reader.
        unsafe { word(screen, 56) }
    };
    // SAFETY: offset +20 holds the original NetSocket C callback, including its Thumb bit.
    let reader = unsafe { ptr::read_unaligned(socket.wrapping_add(20).cast::<*const c_void>()) };
    if reader.is_null()
        || expected > 0x7fff_ffff - HEADER_BYTES
        || (expected != 0 && dest.is_null())
    {
        return error(screen, record, phase, 0, 0, INVALID);
    }
    // SAFETY: the hook replaces this exact non-null C reader and its seven arguments.
    let read_fn: ReadFn = unsafe { core::mem::transmute(reader) };
    if phase == HEADER {
        record.socket = socket.addr();
        record.reader = reader.addr();
        record.generation = link::screen_generation(screen.addr());
        // SAFETY: offset zero is the NetSocket tag. Its reader is in a live KitKat code mapping.
        record.eligible = record.generation != 0
            && unsafe { word(socket, 0) == 0x6e73_6f63 && known_reader(reader) };
    }
    let receive = |count: Option<&mut u32>| {
        let out = count.map_or(ptr::null_mut(), ptr::from_mut);
        // SAFETY: the original destination has room for expected bytes. The reader
        // writes the optional local count synchronously and retains neither pointer.
        unsafe {
            read_fn(
                socket.cast(),
                expected,
                expected,
                dest,
                out,
                0,
                0xffff_0000u32 as i32,
            )
        }
    };
    if !record.eligible {
        let status = receive(None);
        return if status != 0 {
            error(screen, record, phase, 0, 0, status)
        } else {
            0
        };
    }
    if phase == BODY
        && !record.matches(
            socket.addr(),
            reader.addr(),
            link::screen_generation(screen.addr()),
        )
    {
        let (e, g) = (record.frame.expected, record.frame.got);
        return error(screen, record, phase, e, g, CANCEL);
    }
    let used = record.frame.used;
    let mut count = 0u32;
    let initial = if used != 0 {
        if expected != 0 {
            TIMEOUT
        } else {
            0
        }
    } else {
        receive(Some(&mut count))
    };
    let prefix = if phase == BODY { HEADER_BYTES } else { 0 };
    // SAFETY: the audited NetSocket keeps the buffered-read pointers at +36/+40.
    if initial == TIMEOUT && unsafe { word(socket, 36) != word(socket, 40) } {
        return error(
            screen,
            record,
            phase,
            prefix.wrapping_add(expected),
            prefix.wrapping_add(count),
            initial,
        );
    }
    // SAFETY: the bound socket fields and command FD remain readable during ProcessFrames.
    let (data, cancel, command) = unsafe {
        (
            word(socket, 4) as i32,
            word(socket, 16) as i32,
            word(screen, 748) as i32,
        )
    };
    // SAFETY: repeat the socket state check before entering the continuation reader.
    let live = record.generation == link::screen_generation(screen.addr())
        && unsafe { word(socket, 8) == 0 && data == word(socket, 4) as i32 };
    if initial == 0 && !live {
        return error(
            screen,
            record,
            phase,
            prefix.wrapping_add(expected),
            prefix.wrapping_add(count),
            CANCEL,
        );
    }
    // SAFETY: the trampoline holds its published context and the original stack deadlines.
    let left = unsafe { sender_left_ms((*ctx).host.relative_table, stack) };
    let dst = if expected == 0 {
        &mut [][..]
    } else {
        // SAFETY: the validated non-null OEM buffer is exclusively held, spans
        // expected <= isize::MAX bytes, and may contain an uninitialized suffix.
        unsafe {
            core::slice::from_raw_parts_mut(dest.cast::<MaybeUninit<u8>>(), expected as usize)
        }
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
        link::screen(screen.addr(), record.generation, 0, e, g, 0, 1);
    }
    if result != 0 {
        return error(screen, record, phase, e, g, result);
    }
    if record.frame.used != 0
        && !record.reported
        // SAFETY: a successful header read initialized the payload length.
        && (phase == BODY || unsafe { word(screen, 56) == 0 })
    {
        link::screen(screen.addr(), record.generation, 0, e, g, 0, 2);
        record.reported = true;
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
    // SAFETY: cpc_stub_screen_header forwards the OEM header buffer and original sp.
    unsafe { read(ctx, screen.cast(), stack.cast(), socket.cast(), buf, HEADER) }
}

pub unsafe extern "C" fn body(
    ctx: *const DCarPlayCtxV2,
    screen: *mut c_void,
    stack: *const c_void,
    socket: *mut i32,
    buf: *mut u8,
) -> i32 {
    // SAFETY: cpc_stub_screen_body forwards the OEM payload allocation and original sp.
    unsafe { read(ctx, screen.cast(), stack.cast(), socket.cast(), buf, BODY) }
}
