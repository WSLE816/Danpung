// SPDX-License-Identifier: GPL-3.0-or-later
// danpung_contract.toml 자동 생성
pub const D_MICRO_ABI_VERSION: u32 = 2;

pub const D_TRAMPOLINE_FOOTER_MAGIC: u64 = 0x3230504d52545044;
#[repr(C, align(8))]
#[derive(Clone, Copy)]
pub struct DTrampolineFooter {
    pub magic: u64,
    pub abi_ver: u32,
    pub target_id: u32,
    pub build_hash: u64,
    pub table_rel_off: i32,
    pub anchor_rel_off: i32,
}
const _: [(); 0] = [(); core::mem::offset_of!(DTrampolineFooter, magic)];
const _: [(); 8] = [(); core::mem::offset_of!(DTrampolineFooter, abi_ver)];
const _: [(); 12] = [(); core::mem::offset_of!(DTrampolineFooter, target_id)];
const _: [(); 16] = [(); core::mem::offset_of!(DTrampolineFooter, build_hash)];
const _: [(); 24] = [(); core::mem::offset_of!(DTrampolineFooter, table_rel_off)];
const _: [(); 28] = [(); core::mem::offset_of!(DTrampolineFooter, anchor_rel_off)];
const _: [(); 32] = [(); core::mem::size_of::<DTrampolineFooter>()];
const _: [(); 8] = [(); core::mem::align_of::<DTrampolineFooter>()];

pub const D_ANCHOR_V2_MAGIC: u64 = 0x323048434e415044;
#[repr(C, align(8))]
#[derive(Clone, Copy)]
pub struct DAnchorV2 {
    pub bound_magic: u64,
    pub abi_ver: u32,
    pub flags: u32,
    pub ctx: u32,
    pub bind_epoch: u32,
    pub diag_drops: u32,
    pub reserved: u32,
}
const _: [(); 0] = [(); core::mem::offset_of!(DAnchorV2, bound_magic)];
const _: [(); 8] = [(); core::mem::offset_of!(DAnchorV2, abi_ver)];
const _: [(); 12] = [(); core::mem::offset_of!(DAnchorV2, flags)];
const _: [(); 16] = [(); core::mem::offset_of!(DAnchorV2, ctx)];
const _: [(); 20] = [(); core::mem::offset_of!(DAnchorV2, bind_epoch)];
const _: [(); 24] = [(); core::mem::offset_of!(DAnchorV2, diag_drops)];
const _: [(); 28] = [(); core::mem::offset_of!(DAnchorV2, reserved)];
const _: [(); 32] = [(); core::mem::size_of::<DAnchorV2>()];
const _: [(); 8] = [(); core::mem::align_of::<DAnchorV2>()];
pub const D_TARGET_CARPLAY_CORE: u32 = 1;
pub const D_TARGET_IAP2_SESSION: u32 = 2;
pub const D_CP_REL_WORDS: u32 = 43;
pub const D_IAP2_REL_WORDS: u32 = 10;
pub const D_CP_DNAV_MAGIC: u32 = 0x444e4156;
pub const D_CP_NAV_TAIL_BYTES: u32 = 72;
pub const D_CP_NAV_MAGIC_OFFSET: u32 = 0;
pub const D_CP_LATCH_MAGIC: u32 = 0x44504c34;
pub const D_CP_SESSION_VERSION: u32 = 4;
pub const D_CP_MODE_S0: u32 = 0;
pub const D_CP_MODE_S1: u32 = 1;
pub const D_CP_MODE_S2: u32 = 2;
pub const D_CP_LINK_OFFER: u32 = 1;
pub const D_CP_LINK_RESULT: u32 = 2;
pub const D_CP_LINK_TIMER_END: u32 = 3;
pub const D_CP_LINK_BEGIN: u32 = 4;
pub const D_CP_LINK_BIND: u32 = 5;
pub const D_CP_LINK_FINAL: u32 = 6;
pub const D_CP_LINK_KA_INIT: u32 = 7;
pub const D_CP_LINK_KA_ACTIVE: u32 = 8;
pub const D_CP_LINK_KA_IDLE: u32 = 9;
pub const D_CP_LINK_LP: u32 = 10;
pub const D_CP_LINK_DISCONNECT: u32 = 11;
pub const D_CP_LINK_DIED: u32 = 12;
pub const D_CP_LINK_TEARDOWN_IN: u32 = 13;
pub const D_CP_LINK_TEARDOWN_OUT: u32 = 14;
pub const D_CP_LINK_RTSP: u32 = 15;
pub const D_CP_LINK_AUDIO: u32 = 16;
pub const D_CP_LINK_FRAME: u32 = 17;
pub const D_CP_LINK_INACTIVE: u32 = 18;

#[repr(C)]
pub struct DCarPlayLinkEventV2 {
    pub kind: u32,
    pub args: [u32; 15],
}
const _: [(); 64] = [(); core::mem::size_of::<DCarPlayLinkEventV2>()];
#[repr(C, align(8))]
pub struct DCarPlayNavTailV2 {
    pub magic: u32,
    pub state: [u32; 17],
}
const _: [(); D_CP_NAV_TAIL_BYTES as usize] = [(); core::mem::size_of::<DCarPlayNavTailV2>()];
const _: [(); D_CP_NAV_MAGIC_OFFSET as usize] = [(); core::mem::offset_of!(DCarPlayNavTailV2, magic)];

#[repr(C)]
pub struct DCarPlayOpsV2 {
    pub info: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, info: *const core::ffi::c_void, session: *const core::ffi::c_void),
    pub setup: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, request: *const core::ffi::c_void, reply: *mut core::ffi::c_void, session: *const core::ffi::c_void),
    pub stream: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, session: *mut core::ffi::c_void, stream: *const core::ffi::c_void, reply: *mut core::ffi::c_void, kind: i32) -> i32,
    pub appearance_changed: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, session: *const core::ffi::c_void, night: i32),
    pub appearance_tick: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, session: *const core::ffi::c_void),
    pub display_complete: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, status: i32, response: *const core::ffi::c_void, context: *mut core::ffi::c_void, http_status: u32),
    pub nav_initialized: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, stream: *mut core::ffi::c_void),
    pub nav_begin: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, queue: *mut core::ffi::c_void, bytes: u32),
    pub nav_signal: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, cond: *mut core::ffi::c_void, queue: *mut core::ffi::c_void) -> i32,
    pub nav_wait: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, cond: *mut core::ffi::c_void, mutex: *mut core::ffi::c_void, queue: *mut core::ffi::c_void) -> i32,
    pub nav_copy: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, out: *mut core::ffi::c_void, source: *const core::ffi::c_void, bytes: u32, queue: *mut core::ffi::c_void) -> *mut core::ffi::c_void,
    pub nav_short: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, queue: *mut core::ffi::c_void, missing: u32, first_missing: u32) -> i32,
    pub nav_reset: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, queue: *mut core::ffi::c_void),
    pub nav_free: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, pool: *mut core::ffi::c_void, queue: *mut core::ffi::c_void),
    pub screen_header: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, screen: *mut core::ffi::c_void, connected: *const core::ffi::c_void, sock_fd: *mut i32, hdr_buf: *mut u8) -> i32,
    pub screen_body: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, screen: *mut core::ffi::c_void, connected: *const core::ffi::c_void, sock_fd: *mut i32, body_buf: *mut u8) -> i32,
    pub link_event: unsafe extern "C" fn(ctx: *const DCarPlayCtxV2, event: *const DCarPlayLinkEventV2),
}
#[cfg(target_pointer_width = "32")]
const _: () = {
    assert!(core::mem::offset_of!(DCarPlayOpsV2, info) == 0);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, setup) == 4);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, stream) == 8);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, appearance_changed) == 12);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, appearance_tick) == 16);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, display_complete) == 20);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_initialized) == 24);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_begin) == 28);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_signal) == 32);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_wait) == 36);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_copy) == 40);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_short) == 44);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_reset) == 48);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, nav_free) == 52);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, screen_header) == 56);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, screen_body) == 60);
    assert!(core::mem::offset_of!(DCarPlayOpsV2, link_event) == 64);
    assert!(core::mem::size_of::<DCarPlayOpsV2>() == 68);
};

#[repr(C)]
pub struct DCarPlayHostV2 {
    pub relative_table: *const i32,
    pub cf_string_get_c_string: unsafe extern "C" fn(string: *const core::ffi::c_void, buffer: *mut u8, capacity: i32, encoding: u32) -> u8,
    pub cf_string_create_with_bytes: unsafe extern "C" fn(allocator: *const core::ffi::c_void, bytes: *const u8, length: i32, encoding: u32, external: u8) -> *const core::ffi::c_void,
    pub cf_data_create: unsafe extern "C" fn(allocator: *const core::ffi::c_void, bytes: *const u8, length: i32) -> *const core::ffi::c_void,
    pub cf_data_get_byte_ptr: unsafe extern "C" fn(data: *const core::ffi::c_void) -> *const u8,
    pub cf_data_get_length: unsafe extern "C" fn(data: *const core::ffi::c_void) -> i32,
    pub cf_binary_plist_v0_create_with_data: unsafe extern "C" fn(bytes: *const u8, length: u32, status: *mut i32) -> *const core::ffi::c_void,
    pub cf_boolean_true: *const core::ffi::c_void,
    pub cf_boolean_false: *const core::ffi::c_void,
    pub dictionary_key_callbacks: *const core::ffi::c_void,
    pub dictionary_value_callbacks: *const core::ffi::c_void,
    pub array_callbacks: *const core::ffi::c_void,
}
#[cfg(target_pointer_width = "32")]
const _: () = {
    assert!(core::mem::offset_of!(DCarPlayHostV2, relative_table) == 0);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_string_get_c_string) == 4);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_string_create_with_bytes) == 8);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_data_create) == 12);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_data_get_byte_ptr) == 16);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_data_get_length) == 20);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_binary_plist_v0_create_with_data) == 24);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_boolean_true) == 28);
    assert!(core::mem::offset_of!(DCarPlayHostV2, cf_boolean_false) == 32);
    assert!(core::mem::offset_of!(DCarPlayHostV2, dictionary_key_callbacks) == 36);
    assert!(core::mem::offset_of!(DCarPlayHostV2, dictionary_value_callbacks) == 40);
    assert!(core::mem::offset_of!(DCarPlayHostV2, array_callbacks) == 44);
    assert!(core::mem::size_of::<DCarPlayHostV2>() == 48);
};

#[repr(C)]
pub struct DCarPlayCtxV2 {
    pub ops: DCarPlayOpsV2,
    pub host: DCarPlayHostV2,
}
#[cfg(target_pointer_width = "32")]
const _: () = {
    assert!(core::mem::offset_of!(DCarPlayCtxV2, host) == 68);
    assert!(core::mem::size_of::<DCarPlayCtxV2>() == 116);
};

#[repr(C)]
pub struct DIap2OpsV2 {
    pub features: unsafe extern "C" fn(ctx: *const DIap2CtxV2, id: u16, kind: u16, key: *mut core::ffi::c_void) -> u32,
    pub group: unsafe extern "C" fn(ctx: *const DIap2CtxV2, id: u16, kind: u16, count: *mut u32, key: *mut core::ffi::c_void, more: *mut i32) -> *const core::ffi::c_void,
    pub value: unsafe extern "C" fn(ctx: *const DIap2CtxV2, id: u16, kind: u16, count: *mut u32, key: *mut core::ffi::c_void, more: *mut i32) -> *mut core::ffi::c_void,
    pub theme_notify: unsafe extern "C" fn(ctx: *const DIap2CtxV2, link: u32, session: u32, params: *const u8, length: u32) -> u32,
    pub lane_guidance: unsafe extern "C" fn(ctx: *const DIap2CtxV2, link: u32, session: u32, params: *const u8, length: i32) -> u32,
}
#[cfg(target_pointer_width = "32")]
const _: () = {
    assert!(core::mem::offset_of!(DIap2OpsV2, features) == 0);
    assert!(core::mem::offset_of!(DIap2OpsV2, group) == 4);
    assert!(core::mem::offset_of!(DIap2OpsV2, value) == 8);
    assert!(core::mem::offset_of!(DIap2OpsV2, theme_notify) == 12);
    assert!(core::mem::offset_of!(DIap2OpsV2, lane_guidance) == 16);
    assert!(core::mem::size_of::<DIap2OpsV2>() == 20);
};

#[repr(C)]
pub struct DIap2HostV2 {
    pub relative_table: *const i32,
    pub original_features: unsafe extern "C" fn(id: u16, kind: u16, key: *mut core::ffi::c_void) -> u32,
    pub original_group: unsafe extern "C" fn(id: u16, kind: u16, count: *mut u32, key: *mut core::ffi::c_void, more: *mut i32) -> *const core::ffi::c_void,
    pub original_value: unsafe extern "C" fn(id: u16, kind: u16, count: *mut u32, key: *mut core::ffi::c_void, more: *mut i32) -> *mut core::ffi::c_void,
}
#[cfg(target_pointer_width = "32")]
const _: () = {
    assert!(core::mem::offset_of!(DIap2HostV2, relative_table) == 0);
    assert!(core::mem::offset_of!(DIap2HostV2, original_features) == 4);
    assert!(core::mem::offset_of!(DIap2HostV2, original_group) == 8);
    assert!(core::mem::offset_of!(DIap2HostV2, original_value) == 12);
    assert!(core::mem::size_of::<DIap2HostV2>() == 16);
};

#[repr(C)]
pub struct DIap2CtxV2 {
    pub ops: DIap2OpsV2,
    pub host: DIap2HostV2,
}
#[cfg(target_pointer_width = "32")]
const _: () = {
    assert!(core::mem::offset_of!(DIap2CtxV2, host) == 20);
    assert!(core::mem::size_of::<DIap2CtxV2>() == 36);
};
