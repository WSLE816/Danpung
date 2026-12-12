// SPDX-License-Identifier: GPL-3.0-or-later
//! AA 생산자와 공유하는 ARM32 C ABI. 호스트의 C++ 객체는 Rust에서 역참조하지 않는다.
use super::{nav, BUILD, VM};
use core::{
    cell::UnsafeCell,
    ffi::c_void,
    mem::MaybeUninit,
    ptr,
    sync::atomic::{AtomicU32, Ordering},
};
use d_kitkat_rt::{
    binding::{bind_with_table, BindStatus},
    jni::{JavaVm, JniEnv, JNI_VERSION_1_6},
};

#[repr(C)]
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
    vm: usize,
    emit: nav::Emit,
    original: nav::Original,
}

const _: () = {
    assert!(core::mem::size_of::<Packet>() == 48);
    assert!(core::mem::offset_of!(Packet, receiver) == 44);
    assert!(core::mem::size_of::<DEngineCtxV2>() == 20);
};

struct ThreadEnv {
    vm: JavaVm,
    env: JniEnv,
    detach: Option<unsafe extern "system" fn(JavaVm) -> i32>,
}

impl ThreadEnv {
    // GetEnv가 JNI_EDETACHED를 돌려준 스레드만 소유한다. Dalvik이 이미 붙인
    // 스레드에는 DetachCurrentThread를 호출하지 않는다.
    unsafe fn current(vm: JavaVm) -> Option<Self> {
        type Get = unsafe extern "system" fn(JavaVm, *mut JniEnv, i32) -> i32;
        type Attach = unsafe extern "system" fn(JavaVm, *mut JniEnv, *mut c_void) -> i32;
        type Detach = unsafe extern "system" fn(JavaVm) -> i32;
        if vm.is_null() || (*vm).is_null() {
            return None;
        }
        let get = (*vm).add(6).read();
        if get.is_null() {
            return None;
        }
        let mut env = ptr::null_mut();
        let status = core::mem::transmute::<*const c_void, Get>(get)(vm, &mut env, JNI_VERSION_1_6);
        let detach = match status {
            0 => None,
            -2 => {
                let attach = (*vm).add(4).read();
                let detach = (*vm).add(5).read();
                if attach.is_null()
                    || detach.is_null()
                    || core::mem::transmute::<*const c_void, Attach>(attach)(vm, &mut env, ptr::null_mut()) != 0
                {
                    return None;
                }
                Some(core::mem::transmute::<*const c_void, Detach>(detach))
            }
            _ => return None,
        };
        Some(Self { vm, env, detach })
    }
}
impl Drop for ThreadEnv {
    fn drop(&mut self) {
        if let Some(detach) = self.detach {
            unsafe {
                detach(self.vm);
            }
        }
    }
}

unsafe extern "C" fn dispatch(ctx: &DEngineCtxV2, packet: *mut Packet) -> i32 {
    let p = &*packet;
    let emit =
        (p.receiver != 0 && p.turn != 0 && p.assign != 0 && p.destroy != 0).then_some(ctx.emit);
    let thread = ThreadEnv::current(ctx.vm as JavaVm);
    let env = thread.as_ref().map_or(ptr::null_mut(), |t| t.env);
    let result = nav::dispatch(
        env,
        p.kind,
        p.data,
        p.length,
        i32::from(p.distance != 0),
        packet.cast(),
        emit,
        ctx.original,
    );
    let high = if p.kind == 0x8008 && result == -253 && !p.high.is_null() {
        (*p.high).load(Ordering::Relaxed) as i32
    } else {
        0
    };
    nav::nav_result(p.kind, result, high)
}

struct ContextSlot(UnsafeCell<MaybeUninit<DEngineCtxV2>>);
// 한 초기화자만 쓰고, ready Release 이후에는 프로세스 종료까지 읽기 전용이다.
unsafe impl Sync for ContextSlot {}
static CONTEXT: ContextSlot = ContextSlot(UnsafeCell::new(MaybeUninit::uninit()));
static STATE: AtomicU32 = AtomicU32::new(0);

pub(super) fn bind() -> i32 {
    let vm = VM.load(Ordering::Acquire);
    if vm == 0 {
        return -1;
    }
    // Java 훅도 직렬화한다. JNI 재진입 또는 다른 로더 호출은 부분 초기화를 볼 수 없다.
    match STATE.compare_exchange(0, 1, Ordering::Acquire, Ordering::Acquire) {
        Ok(_) => (),
        Err(2) => return 1,
        Err(_) => return 0,
    }
    let status = unsafe {
        bind_with_table(
            c"libautoreceiver_infobank.so",
            c"_ZN24NavigationStatusEndpoint12routeMessageEhtRK10shared_ptrI8IoBufferE",
            3,
            BUILD,
            |module| {
                let address = module.table() as usize;
                // 4바이트 호스트 표는 두 개의 Thumb B.n 명령이다. 두 진입점은
                // 각각 original(packet) 및 emit(packet, event, angle, number, hex, size)이다.
                let branches = module.table().cast::<[u16; 2]>().read();
                if !branches.into_iter().all(|insn| insn & 0xf800 == 0xe000) {
                    return None;
                }
                let ctx = (*CONTEXT.0.get()).write(DEngineCtxV2 {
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
    STATE.store(
        if status == BindStatus::Bound { 2 } else { 0 },
        Ordering::Release,
    );
    match status {
        BindStatus::Bound => 1,
        BindStatus::Deferred => 0,
        BindStatus::Rejected => -1,
    }
}
