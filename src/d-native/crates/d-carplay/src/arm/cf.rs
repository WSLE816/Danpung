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
    let rel = table.wrapping_add(i).read();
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
                let got = |i| (target(table, i) as *const Cf).read();
                Some(Self {
                    $($name: core::mem::transmute::<usize, $ty>(target(table, $row)),)+
                    key_cb: got(row::GOT_DKEY),
                    value_cb: got(row::GOT_DVAL),
                    array_cb: got(row::GOT_ARR),
                    plist_create: core::mem::transmute::<*const c_void, unsafe extern "C" fn(Cf, *mut u32, *mut i32) -> *mut u8>(plist_create),
                })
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

impl Api {
    pub unsafe fn is_array(&self, o: Cf) -> bool {
        !o.is_null() && (self.type_of)(o) == (self.array_type)()
    }
    pub unsafe fn is_dict(&self, o: Cf) -> bool {
        !o.is_null() && (self.type_of)(o) == (self.dict_type)()
    }
    pub unsafe fn new_dict(&self) -> Cf {
        (self.dict_create)(core::ptr::null(), 0, self.key_cb, self.value_cb)
    }
    pub unsafe fn new_array(&self) -> Cf {
        (self.array_create)(core::ptr::null(), 0, self.array_cb)
    }
    pub unsafe fn text(&self, s: &CStr) -> Cf {
        (self.string)(core::ptr::null(), s.as_ptr(), UTF8)
    }
    /// set 후 소유권을 놓는다(값이 null이면 아무것도 하지 않음).
    pub unsafe fn put(&self, d: Cf, k: Cf, v: Cf) {
        if !v.is_null() {
            (self.set)(d, k, v);
            (self.release)(v);
        }
    }
    /// 가변 사본(얕은). 키·값은 원본과 공유한다.
    pub unsafe fn dict_copy(&self, src: Cf) -> Cf {
        unsafe extern "C" fn copy(key: Cf, value: Cf, into: *mut c_void) {
            let (api, dst) = *(into as *const (*const Api, Cf));
            ((*api).set)(dst, key, value);
        }
        let dst = self.new_dict();
        if dst.is_null() {
            return dst;
        }
        if self.is_dict(src) {
            let mut pair = (self as *const Api, dst);
            (self.apply)(src, copy, (&mut pair as *mut (*const Api, Cf)).cast());
        }
        dst
    }
    pub unsafe fn array_copy(&self, src: Cf) -> Cf {
        let dst = self.new_array();
        if !dst.is_null() && self.is_array(src) {
            for i in 0..(self.array_count)(src) {
                (self.append)(dst, (self.array_at)(src, i));
            }
        }
        dst
    }
}

/// 바인딩 때 한 번 만들어 프로세스 수명 동안 보관하는 키 문자열.
macro_rules! keys {
    ($($name:ident = $text:literal;)+) => {
        #[derive(Clone, Copy)]
        pub struct Keys { $(pub $name: Cf,)+ }
        impl Keys {
            pub unsafe fn create(api: &Api) -> Option<Self> {
                let mut keys = Self { $($name: core::ptr::null(),)+ };
                $(keys.$name = api.text($text);
                  if keys.$name.is_null() { keys.release_partial(api); return None; })+
                Some(keys)
            }
            unsafe fn release_partial(self, api: &Api) {
                $(if !self.$name.is_null() { (api.release)(self.$name); })+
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
    appearance_mode = c"appearanceMode";
    appearance_setting = c"appearanceSetting";
    center = c"Center_Display";
    cluster = c"Cluster_Display";
}
