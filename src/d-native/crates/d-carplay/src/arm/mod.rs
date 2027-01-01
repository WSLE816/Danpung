// SPDX-License-Identifier: GPL-3.0-or-later
//! ARMv7 KitKat 런타임. 트램펄린이 게시된 DAnchorV2.ctx로 부르는 DCarPlayOpsV2/DIap2OpsV2와
//! 두 프로세스의 역등록 바인더. 모든 콜백은 패닉·realloc 없이 실패하면 순정 동작을 남긴다.
#![deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks)]

pub(crate) mod cf;
mod diag;
mod iap2;
pub(crate) mod link;
mod screen;
mod session;
pub(super) use session::{demo_tag, map_zoom, panel_ready};
pub(crate) mod sys;

pub use crate::{mailbox, Spin, KEYS};
use core::{
    cell::UnsafeCell,
    ffi::{c_void, CStr},
    mem::MaybeUninit,
    ptr,
};
use d_kitkat_rt::{
    abi_generated::{
        DCarPlayCtxV2, DCarPlayHostV2, DCarPlayOpsV2, DIap2CtxV2, DIap2HostV2, DIap2OpsV2,
        D_TARGET_CARPLAY_CORE, D_TARGET_IAP2_SESSION,
    },
    binding::{BindConflict, BindStatus, Binding, BoundModule},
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
// SAFETY: the callbacks and CF keys retained at bind time are immutable
// and the callback provider stays pinned for the lifetime of the process.
unsafe impl Sync for CoreCtx {}

struct Slot<T>(UnsafeCell<MaybeUninit<T>>);
// SAFETY: only the winning CORE_STATE.bind closure writes this storage.
// Publication makes it permanently read-only, even if unbound later.
unsafe impl Sync for Slot<CoreCtx> {}
// SAFETY: IAP2_STATE serializes the separate iAP2 context in the same way.
unsafe impl Sync for Slot<DIap2CtxV2> {}
static CORE: Slot<CoreCtx> = Slot(UnsafeCell::new(MaybeUninit::uninit()));
static IAP2: Slot<DIap2CtxV2> = Slot(UnsafeCell::new(MaybeUninit::uninit()));
static CORE_STATE: Binding = Binding::new();
static IAP2_STATE: Binding = Binding::new();

/// # Safety
/// ctx는 이 모듈이 게시한 CoreCtx의 base 주소다.
pub unsafe fn core<'a>(ctx: *const DCarPlayCtxV2) -> &'a CoreCtx {
    // SAFETY: the base is the first field of the published repr(C) context.
    unsafe { &*ctx.cast::<CoreCtx>() }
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

fn result(status: Result<BindStatus, BindConflict>) -> i32 {
    match status {
        Ok(BindStatus::Bound) | Err(BindConflict::AlreadyBound) => 0,
        Ok(BindStatus::Deferred) => 1,
        Ok(BindStatus::Rejected) => -1,
        Err(BindConflict::Fused) => -2,
        Err(BindConflict::Busy) => -3,
    }
}

fn symbol(module: &BoundModule<'_>, name: &CStr) -> Option<*const c_void> {
    let p = module.symbol(name);
    (!p.is_null()).then_some(p)
}

/// Validate every relative pointer before reading the GOT or constructing
/// function pointers. The header magic and the retired latch are not addresses.
fn table<const N: usize>(
    module: &BoundModule<'_>,
    magic_at: usize,
    magic: u32,
) -> Option<*const i32> {
    let words = module.table_words::<N>()?;
    let base = words.as_ptr();
    if *words.get(magic_at)? as u32 != magic {
        return None;
    }
    for (i, rel) in words.iter().copied().enumerate() {
        let dest = base.addr().wrapping_add_signed(rel as isize);
        let valid = match (magic, i) {
            (_, n) if n == magic_at => true,
            (CP_ENTRY, 31) => true, // T_RW_LATCH is retired
            (CP_ENTRY, cf::row::LOG_CATEGORY..=cf::row::GOT_ARR) => {
                dest.is_multiple_of(4) && module.local_data(dest, 4)
            }
            (IAP2_ENTRY, iap2::T_WIRELESS_ROWS) => module.local_data(dest, iap2::WIRELESS_BYTES),
            _ => rel != 0 && module.local_code(dest),
        };
        if !valid {
            return None;
        }
    }
    Some(base)
}

// KitKat PROP_VALUE_MAX includes the terminator.
fn value<'a>(name: &CStr, buf: &'a mut [u8; 92]) -> Option<&'a [u8]> {
    // SAFETY: name is terminated and buf includes all PROP_VALUE_MAX bytes.
    let n = unsafe { link::__system_property_get(name.as_ptr(), buf.as_mut_ptr().cast()) };
    let n = usize::try_from(n).ok()?;
    if buf.get(n) != Some(&0) {
        return None;
    }
    buf.get(..n)
}

/// One JNI transition, no Java reflection and no temporary Strings.
/// Re-read mutable preferences even when switching between two phones.
pub(super) fn display_flags() -> u16 {
    let mut props = [[0; 92]; 6];
    let [target, onebin, scale, dock, fps, gain] = &mut props;
    crate::policy::display_flags(
        value(c"ro.mobis.targetdir", target).unwrap_or_default(),
        value(c"ro.mobis.onebindir", onebin).unwrap_or_default(),
        value(c"persist.danpung.cp.scale", scale).unwrap_or_default(),
        value(c"persist.danpung.cp.dock", dock).unwrap_or_default(),
        value(c"persist.danpung.cp.fps", fps).unwrap_or_default(),
        value(c"persist.danpung.cp.nav.db", gain).unwrap_or_default(),
    )
}

fn initial_tcp_vehicle() -> bool {
    let (mut p, mut a, mut b) = ([0; 92], [0; 92], [0; 92]);
    match (
        value(c"ro.build.product", &mut p),
        value(c"ro.mobis.targetdir", &mut a),
        value(c"ro.mobis.onebindir", &mut b),
    ) {
        (Some(fw), Some(target), Some(onebin)) => {
            crate::policy::initial_tcp_vehicle(fw, target, onebin)
        }
        _ => false,
    }
}

/// libCarPlayCore.so가 이미 매핑돼 있을 때만 바인딩한다. 0 바인딩, 1 보류, 음수 거부.
pub fn bind_carplay_core() -> i32 {
    // SAFETY: the DiPO loader owns the Core. The sole preparing closure
    // validates the V2 table and resolves the exact C signatures declared
    // in DCarPlayHostV2. Context and dependencies remain pinned on success.
    let status = unsafe {
        CORE_STATE.bind(
            c"libCarPlayCore.so",
            c"AirPlayCopyServerInfo",
            D_TARGET_CARPLAY_CORE,
            BUILD_CP,
            |module| {
                let table = table::<{ cf::row::COUNT + 2 }>(module, cf::row::COUNT, CP_ENTRY)?;
                let complete = cf::target(table, cf::row::COUNT.wrapping_add(1)) | 1;
                let api = cf::Api::from_table(table, module.symbol(c"CFBinaryPlistV0Create"))?;
                let boolean = |name: &CStr| -> *const c_void {
                    let p = module.symbol(name).cast::<*const c_void>();
                    if p.is_null() {
                        ptr::null()
                    } else {
                        p.read_unaligned()
                    }
                };
                let host = DCarPlayHostV2 {
                    relative_table: table,
                    cf_string_get_c_string: core::mem::transmute::<
                        *const c_void,
                        unsafe extern "C" fn(cf::Cf, *mut u8, i32, u32) -> u8,
                    >(symbol(
                        module,
                        c"CFStringGetCString",
                    )?),
                    cf_string_create_with_bytes: core::mem::transmute::<
                        *const c_void,
                        unsafe extern "C" fn(cf::Cf, *const u8, i32, u32, u8) -> cf::Cf,
                    >(symbol(
                        module,
                        c"CFStringCreateWithBytes",
                    )?),
                    cf_data_create: core::mem::transmute::<
                        *const c_void,
                        unsafe extern "C" fn(cf::Cf, *const u8, i32) -> cf::Cf,
                    >(symbol(module, c"CFDataCreate")?),
                    cf_data_get_byte_ptr: core::mem::transmute::<
                        *const c_void,
                        unsafe extern "C" fn(cf::Cf) -> *const u8,
                    >(symbol(
                        module,
                        c"CFDataGetBytePtr",
                    )?),
                    cf_data_get_length: core::mem::transmute::<
                        *const c_void,
                        unsafe extern "C" fn(cf::Cf) -> i32,
                    >(symbol(module, c"CFDataGetLength")?),
                    cf_binary_plist_v0_create_with_data: api.plist,
                    cf_boolean_true: boolean(c"kCFLBooleanTrue"),
                    cf_boolean_false: boolean(c"kCFLBooleanFalse"),
                    dictionary_key_callbacks: api.key_cb,
                    dictionary_value_callbacks: api.value_cb,
                    array_callbacks: api.array_cb,
                };
                // Resolve every required symbol before retaining process-lifetime
                // CF keys. An incomplete dependency set must not leak them on retry.
                let keys = cf::Keys::create(&api)?;
                let ctx = (*CORE.0.get()).write(CoreCtx {
                    base: DCarPlayCtxV2 { ops: OPS, host },
                    table,
                    api,
                    keys,
                    display_complete: complete,
                    initial_tcp_vehicle: initial_tcp_vehicle(),
                });
                Some(ctx as *const CoreCtx as u32)
            },
        )
    };
    if matches!(status, Ok(BindStatus::Bound)) {
        remove_legacy_keys();
        // SAFETY: only the initial publication reaches this branch. The
        // context is initialized and never mutated or freed after publication.
        link::start_worker(unsafe { (*CORE.0.get()).assume_init_ref() });
    }
    result(status)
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
        // SAFETY: each fixed path is a live terminated string.
        unsafe { sys::unlink(name.as_ptr()) };
    }
}

/// DCP2 게시 직후: S2 세션의 센터 DDP 목표를 다시 해석한다(7135 킥이 새 값을 보게 한다).
pub fn policy_published() {
    session::policy_published();
}

pub fn unbind_carplay_core() {
    crate::clear_streams_and_ui_sync();
    if CORE_STATE.fuse() {
        session::unbind_keys();
    }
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
    // SAFETY: Iap2ServerApp owns the module. The three entry adapters in
    // seg.S use the DIap2HostV2 ABI. This is the only initializer of the
    // static slot and the table is checked before constructing function pointers.
    let status = unsafe {
        IAP2_STATE.bind(
            c"libiap2session.so",
            c"iAP2SessionPacketCreate",
            D_TARGET_IAP2_SESSION,
            BUILD_IAP2,
            |module| {
                let table = table::<{ IAP2_ROWS + 4 }>(module, IAP2_ROWS, IAP2_ENTRY)?;
                let at =
                    |i: usize| cf::target(table, IAP2_ROWS.wrapping_add(1).wrapping_add(i)) | 1;
                let host = DIap2HostV2 {
                    relative_table: table,
                    original_features: core::mem::transmute::<
                        usize,
                        unsafe extern "C" fn(u16, u16, *mut c_void) -> u32,
                    >(at(0)),
                    original_group: core::mem::transmute::<
                        usize,
                        unsafe extern "C" fn(
                            u16,
                            u16,
                            *mut u32,
                            *mut c_void,
                            *mut i32,
                        ) -> *const c_void,
                    >(at(1)),
                    original_value: core::mem::transmute::<
                        usize,
                        unsafe extern "C" fn(
                            u16,
                            u16,
                            *mut u32,
                            *mut c_void,
                            *mut i32,
                        ) -> *mut c_void,
                    >(at(2)),
                };
                let ctx = (*IAP2.0.get()).write(DIap2CtxV2 {
                    ops: IAP2_OPS,
                    host,
                });
                Some(ctx as *const DIap2CtxV2 as u32)
            },
        )
    };
    result(status)
}

pub fn unbind_iap2_session() {
    IAP2_STATE.fuse();
}
