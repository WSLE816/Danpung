// SPDX-License-Identifier: GPL-3.0-or-later
//! AA 생산자와 공유하는 ARM32 C ABI. 호스트의 C++ 객체는 Rust에서 역참조하지 않는다.
#![deny(unsafe_op_in_unsafe_fn)]
use super::{media::arm, nav, BUILD, VM};
use core::{
    cell::UnsafeCell,
    mem::MaybeUninit,
    ptr,
    sync::atomic::{AtomicU8, AtomicU32, Ordering},
};
use d_kitkat_rt::{
    binding::{BindConflict, BindStatus, Binding},
    jni::{JavaVm, ThreadEnv},
};

#[repr(C)]
#[derive(Clone, Copy)]
struct Packet {
    owner: usize,
    kind: i32,
    data: *const u8,
    length: i32,
    turn: usize,
    distance: usize,
    assign: usize,
    destroy: usize,
    high: *const AtomicU32,
    reserved: [MaybeUninit<u32>; 2],
    receiver: usize,
}

#[repr(C)]
struct DEngineCtxV2 {
    dispatch: unsafe extern "C" fn(&DEngineCtxV2, *mut Packet) -> i32,
    sink: extern "C" fn(i32, i32) -> i32,
    vm: JavaVm,
    emit: nav::Emit,
    original: nav::Original,
    packet: unsafe extern "C" fn(u32, u32, *const u8, u32),
    frame: unsafe extern "C" fn(u32, usize, *const i64, usize) -> i32,
    sensor: unsafe extern "C" fn(u32, usize, *mut u8, u32) -> u32,
    media_active: &'static AtomicU8,
}

const _: () = {
    assert!(core::mem::size_of::<Packet>() == 48);
    assert!(core::mem::offset_of!(Packet, receiver) == 44);
    assert!(core::mem::size_of::<DEngineCtxV2>() == 36);
    assert!(core::mem::size_of::<AtomicU8>() == 1);
    assert!(core::mem::offset_of!(DEngineCtxV2, media_active) == 32);
    assert!(core::mem::offset_of!(DEngineCtxV2, packet) == 20);
    assert!(core::mem::offset_of!(DEngineCtxV2, frame) == 24);
    assert!(core::mem::offset_of!(DEngineCtxV2, sensor) == 28);
};

unsafe extern "C" fn dispatch(ctx: &DEngineCtxV2, packet: *mut Packet) -> i32 {
    if packet.is_null() || !packet.is_aligned() {
        return -22;
    }
    // SAFETY: transport.S supplies a 48-byte object with two unused words
    // typed as MaybeUninit. Copy the fields before invoking either callback so
    // that no shared Rust reference to the caller's packet spans the re-entry.
    let p = unsafe { packet.read() };
    let emit =
        (p.receiver != 0 && p.turn != 0 && p.assign != 0 && p.destroy != 0).then_some(ctx.emit);
    // SAFETY: ctx holds the process JavaVM from JNI_OnLoad. The guard drops
    // on this same callback thread after all local references are released.
    let thread = unsafe { ThreadEnv::current(ctx.vm) };
    let env = thread.as_ref().map_or(ptr::null_mut(), ThreadEnv::env);
    // SAFETY: the OEM owner, input bytes and two Thumb adapters remain live
    // through the synchronous original/emit calls. The context is immutable.
    let result = unsafe {
        nav::dispatch(
            env,
            p.kind,
            p.data,
            p.length,
            i32::from(p.distance != 0),
            packet.cast(),
            emit,
            ctx.original,
        )
    };
    let high = if matches!(p.kind,0x8008|0x8009) && result == -253 && !p.high.is_null() && p.high.is_aligned() {
        // SAFETY: the transport shim supplies the session's aligned atomic
        // high-mode word. Read its current value after the OEM callback.
        unsafe { (*p.high).load(Ordering::Relaxed) as i32 }
    } else {
        0
    };
    nav::nav_result(p.kind, result, high)
}

struct ContextSlot(UnsafeCell<MaybeUninit<DEngineCtxV2>>);
// SAFETY: only the winning binding attempt writes the context. After
// publication all readers share immutable, process-lifetime callbacks.
unsafe impl Sync for ContextSlot {}
static CONTEXT: ContextSlot = ContextSlot(UnsafeCell::new(MaybeUninit::uninit()));
static STATE: Binding = Binding::new();

pub(super) fn bind() -> i32 {
    let vm = VM.load(Ordering::Acquire);
    if vm.is_null() {
        return -1;
    }
    // SAFETY: the existing receiver is pinned by its loader. The table is a
    // verified RX word with two Thumb branches. Only this preparing callback
    // may write the static context, which stays alive after publication.
    let status = unsafe {
        STATE.bind(
            c"libautoreceiver_infobank.so",
            c"_ZN24NavigationStatusEndpoint12routeMessageEhtRK10shared_ptrI8IoBufferE",
            3,
            BUILD,
            |module| {
                let word = module.table_words::<1>()?;
                let address = word.as_ptr() as usize;
                // 4바이트 호스트 표는 두 개의 Thumb B.n 명령이다. 두 진입점은
                // 각각 original(packet) 및 emit(packet, event, angle, number, hex, size)이다.
                let [pair] = *word;
                if (pair as u32 & 0xf800_f800) != 0xe000_e000 {
                    return None;
                }
                arm::install(
                    module.symbol(c"_ZN7android10AudioTrack10latency_exEv"),
                    module.symbol(c"_ZN7android10AudioTrack13IBFramesReadyEv"),
                    module.symbol(c"_ZN7android10AudioTrack5writeEPKvj"),
                    module.symbol(c"usleep"),
                );
                crate::gal::arm::install(module.symbol(c"_ZN13MessageRouter13queueOutgoingEhPvj"));
                let ctx = (*CONTEXT.0.get()).write(DEngineCtxV2 {
                    packet: arm::packet,
                    frame: arm::frame,
                    sensor: crate::gal::arm::sensor,
                    media_active: &super::media::ACTIVE.0,
                    dispatch,
                    sink: nav::sink_result,
                    vm,
                    original: core::mem::transmute::<usize, nav::Original>(address | 1),
                    emit: core::mem::transmute::<usize, nav::Emit>(address | 3),
                });
                Some(ctx as *const _ as u32)
            },
        )
    };
    match status {
        Ok(BindStatus::Bound) | Err(BindConflict::AlreadyBound) => 1,
        Ok(BindStatus::Deferred) | Err(BindConflict::Busy) => 0,
        Ok(BindStatus::Rejected) | Err(BindConflict::Fused) => -1,
    }
}
