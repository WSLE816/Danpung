// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! CFLite 호출. 표(cpc_table) 행과 바인딩 때 DT_NEEDED 폐포에서 해석한 기호만 쓴다.
//! r1의 사설 CFString 정적 구조체 대신 CFStringCreateWithCString으로 만든 키를 보관한다.
use core::ffi::{c_char, c_void, CStr};

pub type Cf = *const c_void;
const UTF8: u32 = 0x0800_0100;

/// cpc.h 행 번호.
pub mod row {
    pub const LOG_CATEGORY: usize = 3;
    pub const LOG_PRINT: usize = 20;
    pub const GOT_DKEY: usize = 4;
    pub const GOT_DVAL: usize = 5;
    pub const GOT_ARR: usize = 6;
    pub const GET_VALUE: usize = 7;
    pub const SET_VALUE: usize = 8;
    pub const RELEASE: usize = 9;
    pub const PLIST_WITH_DATA: usize = 10;
    pub const ARRAY_COUNT: usize = 11;
    pub const ARRAY_AT: usize = 12;
    pub const EQUAL: usize = 13;
    pub const ARRAY_CREATE: usize = 14;
    pub const ARRAY_APPEND: usize = 15;
    pub const DICT_CREATE: usize = 16;
    pub const SET_INT64: usize = 17;
    pub const STRING_PTR: usize = 18;
    pub const STRING_TYPE: usize = 23;
    pub const STRING_C: usize = 19;
    pub const TYPE_ID: usize = 21;
    pub const ARRAY_TYPE: usize = 22;
    pub const DICT_TYPE: usize = 24;
    pub const DICT_APPLY: usize = 25;
    pub const DERIVE_STREAM_KEYS: usize = 28;
    pub const ADD_STREAM_REPLY: usize = 29;
    pub const GET_INT64: usize = 30;
    pub const UP_TICKS: usize = 37;
    pub const ASYNC: usize = 40;
    pub const RETAIN: usize = 41;
    pub const COMMAND_ON_QUEUE: usize = 42;
    pub const COUNT: usize = 43;
}

/// # Safety
/// table은 포터가 채운 cpc_table/theme_table이고 i는 행 수 미만이다.
pub unsafe fn target(table: *const i32, i: usize) -> usize {
    // SAFETY: the caller validated the complete table and supplies a row within it.
    let rel = unsafe { table.add(i).read() };
    (table as usize).wrapping_add(rel as isize as usize)
}

macro_rules! cf_fns {
    ($($name:ident: $ty:ty = $row:expr;)+) => {
        #[derive(Clone, Copy)]
        pub struct Api {
            $(pub $name: $ty,)+
            pub key_cb: Cf,
            pub value_cb: Cf,
            pub array_cb: Cf,
            pub plist_create: unsafe extern "C" fn(Cf, *mut u32, *mut i32) -> *mut u8,
        }
        impl Api {
            /// # Safety
            /// table은 검증된 푸터가 가리킨 cpc_table이다.
            pub unsafe fn from_table(table: *const i32, plist_create: *const c_void) -> Option<Self> {
                if plist_create.is_null() {
                    return None;
                }
                // SAFETY: binding validated the table length, the three GOT
                // pointers as readable words, and each function as executable.
                // This list fixes the C ABI for every row. A collection without
                // retain/release callbacks must never receive temporary values.
                unsafe {
                    let got = |i| (target(table, i) as *const Cf).read_unaligned();
                    let key_cb = got(row::GOT_DKEY);
                    let value_cb = got(row::GOT_DVAL);
                    let array_cb = got(row::GOT_ARR);
                    if key_cb.is_null() || value_cb.is_null() || array_cb.is_null() {
                        return None;
                    }
                    Some(Self {
                        $($name: core::mem::transmute::<usize, $ty>(target(table, $row)),)+
                        key_cb, value_cb, array_cb,
                        plist_create: core::mem::transmute::<*const c_void, unsafe extern "C" fn(Cf, *mut u32, *mut i32) -> *mut u8>(plist_create),
                    })
                }
            }
        }
    };
}

cf_fns! {
    get: unsafe extern "C" fn(Cf, Cf) -> Cf = row::GET_VALUE;
    set: unsafe extern "C" fn(Cf, Cf, Cf) = row::SET_VALUE;
    release: unsafe extern "C" fn(Cf) = row::RELEASE;
    plist: unsafe extern "C" fn(*const u8, u32, *mut i32) -> Cf = row::PLIST_WITH_DATA;
    array_count: unsafe extern "C" fn(Cf) -> i32 = row::ARRAY_COUNT;
    array_at: unsafe extern "C" fn(Cf, i32) -> Cf = row::ARRAY_AT;
    equal: unsafe extern "C" fn(Cf, Cf) -> u8 = row::EQUAL;
    array_create: unsafe extern "C" fn(Cf, i32, Cf) -> Cf = row::ARRAY_CREATE;
    append: unsafe extern "C" fn(Cf, Cf) = row::ARRAY_APPEND;
    dict_create: unsafe extern "C" fn(Cf, i32, Cf, Cf) -> Cf = row::DICT_CREATE;
    set_int: unsafe extern "C" fn(Cf, Cf, i64) -> i32 = row::SET_INT64;
    string: unsafe extern "C" fn(Cf, *const c_char, u32) -> Cf = row::STRING_C;
    c_string: unsafe extern "C" fn(Cf, u32) -> *const c_char = row::STRING_PTR;
    string_type: unsafe extern "C" fn() -> u32 = row::STRING_TYPE;
    type_of: unsafe extern "C" fn(Cf) -> u32 = row::TYPE_ID;
    array_type: unsafe extern "C" fn() -> u32 = row::ARRAY_TYPE;
    dict_type: unsafe extern "C" fn() -> u32 = row::DICT_TYPE;
    apply: unsafe extern "C" fn(Cf, unsafe extern "C" fn(Cf, Cf, *mut c_void), *mut c_void) = row::DICT_APPLY;
    get_int: unsafe extern "C" fn(Cf, Cf, *mut i32) -> i64 = row::GET_INT64;
    retain: unsafe extern "C" fn(Cf) -> Cf = row::RETAIN;
}

/// One +1 CFLite result. Raw pointers returned by getters are borrowed and
/// must never be wrapped in this guard.
pub(super) struct Owned<'a> {
    api: &'a Api,
    value: Cf,
}

impl Owned<'_> {
    pub fn raw(&self) -> Cf { self.value }
}

impl Drop for Owned<'_> {
    fn drop(&mut self) {
        // SAFETY: creation took one non-null +1 reference from this same API.
        unsafe { (self.api.release)(self.value) };
    }
}

/// CFBinaryPlistV0Create returns malloc storage, not a CF object.
pub(super) struct Encoded {
    data: *mut u8,
    len: usize,
}

impl Encoded {
    pub fn bytes(&self) -> &[u8] {
        // SAFETY: encode checks the non-null, bounded result. The allocation
        // is exclusively owned until Drop, so this borrow cannot outlive it.
        unsafe { core::slice::from_raw_parts(self.data, self.len) }
    }
}

impl Drop for Encoded {
    fn drop(&mut self) {
        // SAFETY: the encoder transfers ownership of one malloc buffer.
        unsafe { super::sys::free(self.data.cast()) };
    }
}

impl Api {
    unsafe fn adopt(&self, value: Cf) -> Option<Owned<'_>> {
        if value.is_null() { None } else { Some(Owned { api: self, value }) }
    }

    pub(super) fn dictionary(&self) -> Option<Owned<'_>> {
        // SAFETY: a successful create returns one +1 reference, or null on failure.
        unsafe { self.adopt(self.new_dict()) }
    }

    pub(super) fn array(&self) -> Option<Owned<'_>> {
        // SAFETY: same ownership convention as dictionary creation.
        unsafe { self.adopt(self.new_array()) }
    }

    pub(super) fn parse(&self, data: &[u8]) -> Option<Owned<'_>> {
        let len = u32::try_from(data.len()).ok()?;
        let mut error = 0;
        // SAFETY: the parser borrows the full initialized slice and the status
        // word during this call only. Any non-null result is owned.
        let value = unsafe { self.adopt((self.plist)(data.as_ptr(), len, &mut error)) }?;
        (error == 0).then_some(value)
    }

    pub(super) unsafe fn encode(&self, dict: Cf) -> Option<Encoded> {
        let (mut len, mut error) = (0, 0);
        // SAFETY: the caller supplies a live dictionary. Length and status
        // are independent output words. The returned buffer is malloc-owned.
        let data = unsafe { (self.plist_create)(dict, &mut len, &mut error) };
        if data.is_null() {
            return None;
        }
        let encoded = Encoded { data, len: len as usize };
        (error == 0 && (1..=dcp_bplist::MAX_PAYLOAD_BYTES).contains(&encoded.len))
            .then_some(encoded)
    }

    pub unsafe fn is_array(&self, o: Cf) -> bool {
        // SAFETY: the caller lends a live CF object or null. Type IDs are immutable.
        unsafe { !o.is_null() && (self.type_of)(o) == (self.array_type)() }
    }

    pub unsafe fn is_dict(&self, o: Cf) -> bool {
        // SAFETY: same borrowed object contract, rejecting null before type_of.
        unsafe { !o.is_null() && (self.type_of)(o) == (self.dict_type)() }
    }

    fn new_dict(&self) -> Cf {
        // SAFETY: the callbacks are validated during binding and pinned with the module.
        unsafe { (self.dict_create)(core::ptr::null(), 0, self.key_cb, self.value_cb) }
    }

    fn new_array(&self) -> Cf {
        // SAFETY: the pinned callback table retains objects appended to this array.
        unsafe { (self.array_create)(core::ptr::null(), 0, self.array_cb) }
    }

    pub fn text(&self, s: &CStr) -> Cf {
        // SAFETY: the constructor copies a terminated UTF-8 string before returning.
        unsafe { (self.string)(core::ptr::null(), s.as_ptr(), UTF8) }
    }

    pub unsafe fn int(&self, dict: Cf, key: Cf) -> Option<i64> {
        let mut err = 0;
        // SAFETY: caller lends a checked dictionary and key, and the error word
        // remains writable until this call completes. Each lookup has its own error.
        let value = unsafe { (self.get_int)(dict, key, &mut err) };
        (err == 0).then_some(value)
    }

    /// Copy into a distinct mutable dictionary only after all staged edits succeed.
    pub unsafe fn copy_into(&self, src: Cf, dst: Cf) {
        unsafe extern "C" fn copy(key: Cf, value: Cf, into: *mut c_void) {
            // SAFETY: apply invokes copy synchronously with the stack pair below.
            // The source lends the key and value. The destination retains them.
            unsafe {
                let (api, dst) = &*into.cast::<(&Api, Cf)>();
                (api.set)(*dst, key, value);
            }
        }
        let mut pair = (self, dst);
        // SAFETY: the caller supplied distinct live dictionaries. The callback
        // only mutates dst and never retains the stack pair.
        unsafe { (self.apply)(src, copy, core::ptr::from_mut(&mut pair).cast()) };
    }

    pub(super) unsafe fn dict_copy(&self, src: Cf) -> Option<Owned<'_>> {
        let dst = self.dictionary()?;
        // SAFETY: src is borrowed for this call and cannot alias the new dst.
        unsafe {
            if self.is_dict(src) {
                self.copy_into(src, dst.raw());
            }
        }
        Some(dst)
    }

    pub(super) unsafe fn array_copy(&self, src: Cf) -> Option<Owned<'_>> {
        let dst = self.array()?;
        // SAFETY: src stays immutable across the count and indexed reads.
        // Only the new array is mutated, retaining each borrowed element.
        unsafe {
            if self.is_array(src) {
                for i in 0..(self.array_count)(src) {
                    let value = (self.array_at)(src, i);
                    if value.is_null() { return None; }
                    (self.append)(dst.raw(), value);
                }
            }
        }
        Some(dst)
    }
}

/// 바인딩 때 한 번 만들어 프로세스 수명 동안 보관하는 키 문자열.
macro_rules! keys {
    ($($name:ident = $text:literal;)+) => {
        #[derive(Clone, Copy)]
        pub struct Keys { $(pub $name: Cf,)+ }
        impl Keys {
            pub fn create(api: &Api) -> Option<Self> {
                let mut keys = Self { $($name: core::ptr::null(),)+ };
                $(
                    keys.$name = api.text($text);
                    if keys.$name.is_null() {
                        keys.release_partial(api);
                        return None;
                    }
                )+
                Some(keys)
            }
            fn release_partial(self, api: &Api) {
                $(
                    if !self.$name.is_null() {
                        // SAFETY: create owns one reference for each non-null field.
                        unsafe { (api.release)(self.$name) };
                    }
                )+
            }
        }
    };
}

keys! {
    vspi = c"vehicleStateProtocolInfo";
    features = c"features";
    enabled_features = c"enabledFeatures";
    vsp = c"vehicleStateProtocol";
    alt_screen = c"altScreen";
    view_areas = c"viewAreas";
    view_area = c"viewArea";
    ui_sync = c"uiSync";
    displays = c"displays";
    display_panels = c"displayPanels";
    display_plugins = c"displayPlugins";
    video_streams = c"videoStreams";
    uid = c"uid";
    hid_devices = c"hidDevices";
    initial_video_streams = c"initialVideoStreams";
    extended_features = c"extendedFeatures";
    width_pixels = c"widthPixels";
    height_pixels = c"heightPixels";
    origin_x = c"originXPixels";
    origin_y = c"originYPixels";
    width_mm = c"widthPhysical";
    height_mm = c"heightPhysical";
    max_fps = c"maxFPS";
    status_bar_edge = c"viewAreaStatusBarEdge";
    stock_night = c"nightMode";
    stock_default = c"appearanceDefault";
    device_id = c"deviceID";
    pairing_id = c"pi";
    seed = c"seed";
    client_type = c"clientTypeUUID";
    stream_id = c"streamID";
    data_port = c"dataPort";
    kind = c"type";
    vs_normal = c"3E2F3C61-AAD0-42CB-A8AA-BF22186DA62E";
    vs_high = c"FF4A6720-F2BE-4F56-A3E1-DB3B4E37D634";
    sync_stream = c"07D9F906-8D64-4B54-A808-A20BCA2C51C2";
    params = c"params";
    uuid = c"uuid";
    ui_update = c"uiAppearanceUpdate";
    map_update = c"mapAppearanceUpdate";
    zoom = c"changeMapZoomLevel";
    direction = c"zoomDirection";
    appearance_mode = c"appearanceMode";
    appearance_setting = c"appearanceSetting";
    ui_mode = c"uiAppearanceMode";
    ui_setting = c"uiAppearanceSetting";
    map_mode = c"mapAppearanceMode";
    map_setting = c"mapAppearanceSetting";
    center = c"Center_Display";
    cluster = c"Cluster_Display";
}
