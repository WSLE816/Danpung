// SPDX-License-Identifier: GPL-3.0-or-later
//! ARMv7 KitKat 런타임. 트램펄린이 게시된 DAnchorV2.ctx로 부르는 DCarPlayOpsV2/DIap2OpsV2와
//! 두 프로세스의 역등록 바인더. 모든 콜백은 패닉·realloc 없이 실패하면 순정 동작을 남긴다.
pub(crate) mod cf;
mod diag;
mod iap2;
pub(crate) mod link;
mod screen;
mod session;
pub(crate) mod sys;

pub use crate::{mailbox, Spin, KEYS};
use core::{
    cell::UnsafeCell,
    ffi::{c_void, CStr},
    mem::MaybeUninit,
    ptr,
    sync::atomic::{AtomicU32, AtomicUsize, Ordering},
};
use d_kitkat_rt::{
    abi_generated::{
        DAnchorV2, DCarPlayCtxV2, DCarPlayHostV2, DCarPlayOpsV2, DIap2CtxV2, DIap2HostV2,
        DIap2OpsV2, D_TARGET_CARPLAY_CORE, D_TARGET_IAP2_SESSION,
    },
    binding::{bind_with_table, BindStatus},
};

pub const BUILD_CP: u64 = u64::from_le_bytes(*b"DCP097r3");
pub const BUILD_IAP2: u64 = u64::from_le_bytes(*b"DI2097r3");
const CP_ENTRY: u32 = u32::from_le_bytes(*b"DCE1");
const IAP2_ENTRY: u32 = u32::from_le_bytes(*b"DIE1");
const IAP2_ROWS: usize = 10;
pub const DIPO_FILES: &[u8] = b"/data/data/com.daudio.app.dipo/files";

/// DiPO의 files 디렉터리(DCP2 경로, 없으면 순정 경로)를 out에 복사한다.
pub fn files_dir(out: &mut [u8; 480]) -> usize {
    let snapshot = mailbox().and_then(|m| m.latest().ok());
    let path = snapshot
        .as_ref()
        .and_then(|s| s.policy().ok().map(|(_, p)| p.as_bytes()))
        .filter(|p| p.starts_with(b"/"))
        .unwrap_or(DIPO_FILES);
    let mut n = 0usize;
    for (dst, src) in out.iter_mut().zip(path) {
        *dst = *src;
        n = n.wrapping_add(1);
    }
    n
}

// ---------------------------------------------------------------- carplay-core
#[repr(C)]
pub struct CoreCtx {
    pub base: DCarPlayCtxV2,
    pub table: *const i32,
    pub api: cf::Api,
    pub keys: cf::Keys,
    pub display_complete: usize,
    /// Immutable platform properties at bind time. Failure leaves OEM LP negotiation untouched.
    pub initial_tcp_vehicle: bool,
}
unsafe impl Sync for CoreCtx {}

struct Slot<T>(UnsafeCell<MaybeUninit<T>>);
unsafe impl<T> Sync for Slot<T> {}
static CORE: Slot<CoreCtx> = Slot(UnsafeCell::new(MaybeUninit::uninit()));
static IAP2: Slot<DIap2CtxV2> = Slot(UnsafeCell::new(MaybeUninit::uninit()));
// 0 미바인딩, 1 진행 중, 2 바인딩, 3 퓨즈(언바인드 후 재바인딩 금지)
static CORE_STATE: AtomicU32 = AtomicU32::new(0);
static IAP2_STATE: AtomicU32 = AtomicU32::new(0);
static CORE_ANCHOR: AtomicUsize = AtomicUsize::new(0);
static IAP2_ANCHOR: AtomicUsize = AtomicUsize::new(0);

/// # Safety
/// ctx는 이 모듈이 게시한 CoreCtx의 base 주소다.
pub unsafe fn core<'a>(ctx: *const DCarPlayCtxV2) -> &'a CoreCtx {
    &*ctx.cast::<CoreCtx>()
}

const OPS: DCarPlayOpsV2 = DCarPlayOpsV2 {
    info: session::info,
    setup: session::setup,
    stream: session::stream,
    appearance_changed: session::appearance_changed,
    appearance_tick: session::appearance_tick,
    display_complete: session::display_complete,
    nav_initialized: screen::nav_initialized,
    nav_begin: screen::nav_begin,
    nav_signal: screen::nav_signal,
    nav_wait: screen::nav_wait,
    nav_copy: screen::nav_copy,
    nav_short: screen::nav_short,
    nav_reset: screen::nav_reset,
    nav_free: screen::nav_free,
    screen_header: screen::header,
    screen_body: screen::body,
    link_event: link::event,
};

fn claim(state: &AtomicU32) -> Result<(), i32> {
    match state.compare_exchange(0, 1, Ordering::Acquire, Ordering::Acquire) {
        Ok(_) => Ok(()),
        Err(2) => Err(0),
        Err(3) => Err(-2),
        Err(_) => Err(-3),
    }
}

fn result(state: &AtomicU32, status: BindStatus) -> i32 {
    match status {
        BindStatus::Bound => {
            state.store(2, Ordering::Release);
            0
        }
        BindStatus::Deferred => {
            state.store(0, Ordering::Release);
            1
        }
        BindStatus::Rejected => {
            state.store(0, Ordering::Release);
            -1
        }
    }
}

fn symbol<T>(module: &d_kitkat_rt::binding::BoundModule<'_>, name: &CStr) -> Option<T> {
    let p = module.symbol(name);
    (!p.is_null()).then(|| unsafe { core::mem::transmute_copy::<*const c_void, T>(&p) })
}

fn initial_tcp_vehicle() -> bool {
    // KitKat PROP_VALUE_MAX includes the terminator. Only read immutable ro.* properties.
    fn value<'a>(name: &CStr, buf: &'a mut [u8; 92]) -> Option<&'a [u8]> {
        let n = unsafe { link::__system_property_get(name.as_ptr(), buf.as_mut_ptr().cast()) };
        let n = usize::try_from(n).ok()?;
        if buf.get(n) != Some(&0) { return None; }
        buf.get(..n)
    }
    let (mut p, mut a, mut b) = ([0; 92], [0; 92], [0; 92]);
    match (value(c"ro.build.product", &mut p), value(c"ro.mobis.targetdir", &mut a),
           value(c"ro.mobis.onebindir", &mut b)) {
        (Some(fw), Some(target), Some(onebin)) => crate::policy::initial_tcp_vehicle(fw, target, onebin),
        _ => false,
    }
}

/// libCarPlayCore.so가 이미 매핑돼 있을 때만 바인딩한다. 0 바인딩, 1 보류, 음수 거부.
pub fn bind_carplay_core() -> i32 {
    if let Err(code) = claim(&CORE_STATE) {
        return code;
    }
    let status = unsafe {
        bind_with_table(
            c"libCarPlayCore.so",
            c"AirPlayCopyServerInfo",
            D_TARGET_CARPLAY_CORE,
            BUILD_CP,
            |module| {
                let table = module.table().cast::<i32>();
                if table.wrapping_add(cf::row::COUNT).cast::<u32>().read() != CP_ENTRY {
                    return None;
                }
                let complete = cf::target(table, cf::row::COUNT.wrapping_add(1)) | 1;
                let api = cf::Api::from_table(table, module.symbol(c"CFBinaryPlistV0Create"))?;
                let keys = cf::Keys::create(&api)?;
                let boolean = |name: &CStr| -> *const c_void {
                    let p = module.symbol(name).cast::<*const c_void>();
                    if p.is_null() {
                        ptr::null()
                    } else {
                        p.read()
                    }
                };
                let host = DCarPlayHostV2 {
                    relative_table: table,
                    cf_string_get_c_string: symbol(module, c"CFStringGetCString")?,
                    cf_string_create_with_bytes: symbol(module, c"CFStringCreateWithBytes")?,
                    cf_data_create: symbol(module, c"CFDataCreate")?,
                    cf_data_get_byte_ptr: symbol(module, c"CFDataGetBytePtr")?,
                    cf_data_get_length: symbol(module, c"CFDataGetLength")?,
                    cf_binary_plist_v0_create_with_data: core::mem::transmute::<
                        usize,
                        unsafe extern "C" fn(*const u8, u32, *mut i32) -> *const c_void,
                    >(cf::target(table, cf::row::PLIST_WITH_DATA)),
                    cf_boolean_true: boolean(c"kCFLBooleanTrue"),
                    cf_boolean_false: boolean(c"kCFLBooleanFalse"),
                    dictionary_key_callbacks: api.key_cb,
                    dictionary_value_callbacks: api.value_cb,
                    array_callbacks: api.array_cb,
                };
                let ctx = (*CORE.0.get()).write(CoreCtx {
                    base: DCarPlayCtxV2 { ops: OPS, host },
                    table,
                    api,
                    keys,
                    display_complete: complete,
                    initial_tcp_vehicle: initial_tcp_vehicle(),
                });
                CORE_ANCHOR.store(module.anchor() as usize, Ordering::Relaxed);
                Some(ctx as *const CoreCtx as u32)
            },
        )
    };
    let code = result(&CORE_STATE, status);
    if code == 0 {
        remove_legacy_keys();
        link::start_worker(unsafe { (*CORE.0.get()).as_mut_ptr() });
    }
    code
}

/// r1이 남긴 평문 키 파일 6종을 지운다.
fn remove_legacy_keys() {
    for name in [
        c"/data/data/com.daudio.app.dipo/files/cpc-vs-0.key",
        c"/data/data/com.daudio.app.dipo/files/cpc-vs-0.key.tmp",
        c"/data/data/com.daudio.app.dipo/files/cpc-vs-1.key",
        c"/data/data/com.daudio.app.dipo/files/cpc-vs-1.key.tmp",
        c"/data/data/com.daudio.app.dipo/files/cpc-vs-3.key",
        c"/data/data/com.daudio.app.dipo/files/cpc-vs-3.key.tmp",
    ] {
        unsafe { sys::unlink(name.as_ptr()) };
    }
}

fn fuse(anchor: &AtomicUsize, state: &AtomicU32) {
    let a = anchor.load(Ordering::Acquire) as *mut DAnchorV2;
    if !a.is_null() {
        unsafe {
            AtomicU32::from_ptr(ptr::addr_of_mut!((*a).flags)).fetch_or(2, Ordering::AcqRel);
            AtomicU32::from_ptr(ptr::addr_of_mut!((*a).ctx).cast::<u32>()).store(0, Ordering::Release);
        }
    }
    if state.swap(3, Ordering::AcqRel) == 2 && ptr::eq(state, &CORE_STATE) {
        session::unbind_keys();
    }
}

/// DCP2 게시 직후: S2 세션의 센터 DDP 목표를 다시 해석한다(7135 킥이 새 값을 보게 한다).
pub fn policy_published() {
    session::policy_published();
}

pub fn unbind_carplay_core() {
    crate::clear_streams_and_ui_sync();
    fuse(&CORE_ANCHOR, &CORE_STATE);
}

// ---------------------------------------------------------------- iap2-session
const IAP2_OPS: DIap2OpsV2 = DIap2OpsV2 {
    features: iap2::features,
    group: iap2::group,
    value: iap2::value,
    theme_notify: iap2::theme_notify,
    lane_guidance: iap2::lane_guidance,
};

/// Iap2ServerApp 전용. libCarPlayCore.so는 참조하지 않는다.
pub fn bind_iap2_session() -> i32 {
    if let Err(code) = claim(&IAP2_STATE) {
        return code;
    }
    let status = unsafe {
        bind_with_table(
            c"libiap2session.so",
            c"iAP2SessionPacketCreate",
            D_TARGET_IAP2_SESSION,
            BUILD_IAP2,
            |module| {
                let table = module.table().cast::<i32>();
                let entry = table.wrapping_add(IAP2_ROWS);
                if entry.cast::<u32>().read() != IAP2_ENTRY {
                    return None;
                }
                let at = |i: usize| cf::target(table, IAP2_ROWS.wrapping_add(1).wrapping_add(i)) | 1;
                let host = DIap2HostV2 {
                    relative_table: table,
                    original_features: core::mem::transmute::<usize, unsafe extern "C" fn(u16, u16, *mut c_void) -> u32>(at(0)),
                    original_group: core::mem::transmute::<usize, unsafe extern "C" fn(u16, u16, *mut u32, *mut c_void, *mut i32) -> *const c_void>(at(1)),
                    original_value: core::mem::transmute::<usize, unsafe extern "C" fn(u16, u16, *mut u32, *mut c_void, *mut i32) -> *mut c_void>(at(2)),
                };
                let ctx = (*IAP2.0.get()).write(DIap2CtxV2 {
                    ops: IAP2_OPS,
                    host,
                });
                IAP2_ANCHOR.store(module.anchor() as usize, Ordering::Relaxed);
                Some(ctx as *const DIap2CtxV2 as u32)
            },
        )
    };
    result(&IAP2_STATE, status)
}

pub fn unbind_iap2_session() {
    fuse(&IAP2_ANCHOR, &IAP2_STATE);
}
