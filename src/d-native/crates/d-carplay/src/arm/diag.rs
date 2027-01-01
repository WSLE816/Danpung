// SPDX-License-Identifier: GPL-3.0-or-later
//! CpLayoutDiag에서 읽는 숫자 기록과 DiPO 전용 부트스트랩 표식.
use super::{cf::Cf, sys, CoreCtx, Spin};
use crate::admit::{Admit, AdmitLog};
use crate::policy::{DiagProfile, Mode, Policy};
use core::ptr;
use d_danpung_cp::Catalog;

static ADMIT_LOG: Spin<AdmitLog> = Spin::new(AdmitLog::new());

const ROTATE_RECORDS: [(&[u8], &[u8]); 5] = [
    (b"danpung-cpc.admit", b"danpung-cpc.admit.prev"),
    (b"danpung-cpc.info", b"danpung-cpc.info.prev"),
    (b"danpung-cpc.setup", b"danpung-cpc.setup.prev"),
    (b"danpung-cpc.streams", b"danpung-cpc.streams.prev"),
    (b"danpung-cpc.diplay", b"danpung-cpc.diplay.prev"),
];

fn rotate_session_records() {
    let mut dir = [0u8; 480];
    let n = super::files_dir(&mut dir);
    let Some(dir) = dir.get(..n) else { return };
    for (cur, prev) in ROTATE_RECORDS {
        let (Some(src), Some(dst)) = (sys::Path::join(dir, cur), sys::Path::join(dir, prev))
        else {
            continue;
        };
        if super::link::regular_or_absent(&src) != Some(true) {
            continue;
        }
        if matches!(super::link::regular_or_absent(&dst), Some(true) | None) {
            src.rename_to(&dst);
        }
    }
}

/// 새 네이티브 세션 세대가 시작될 때 `AdmitLog`를 초기화하고 미회전 진단 파일을 `.prev`로 한 번 회전한다.
pub fn begin_session(generation: u32) {
    let rotate = ADMIT_LOG.with(|log| log.begin_session(generation));
    if rotate {
        rotate_session_records();
    }
}

struct Bytes<const N: usize> {
    data: [u8; N],
    len: usize,
}
impl<const N: usize> Bytes<N> {
    fn new() -> Self { Self { data: [0; N], len: 0 } }
    fn push(&mut self, part: &[u8]) -> Option<()> {
        let end = self.len.checked_add(part.len())?;
        for (dst, src) in self.data.get_mut(self.len..end)?.iter_mut().zip(part) { *dst = *src; }
        self.len = end;
        Some(())
    }
    fn bytes(&self) -> &[u8] { self.data.get(..self.len).unwrap_or(&[]) }
    fn number(&mut self, mut value: u32) -> Option<()> {
        let mut digits = [0u8; 10];
        let mut start = digits.len();
        loop {
            start = start.checked_sub(1)?;
            *digits.get_mut(start)? = b'0'.wrapping_add((value % 10) as u8);
            value /= 10;
            if value == 0 { break; }
        }
        self.push(digits.get(start..)?)
    }
}

fn record(name: &[u8], temp: &[u8], values: &[u32]) -> bool {
    let mut row = Bytes::<192>::new();
    for (i, v) in values.iter().enumerate() {
        if (i != 0 && row.push(b" ").is_none()) || row.number(*v).is_none() { return false; }
    }
    if row.push(b"\n").is_none() { return false; }
    let mut dir = [0; 480];
    let n = super::files_dir(&mut dir);
    dir.get(..n).is_some_and(|d| sys::replace(d, name, temp, row.bytes()))
}

unsafe fn first(c: &CoreCtx, array: Cf) -> Cf {
    // SAFETY: the borrowed value is type-checked before using the non-empty array.
    unsafe {
        if c.api.is_array(array) && (c.api.array_count)(array) > 0 {
            (c.api.array_at)(array, 0)
        } else { ptr::null() }
    }
}

pub unsafe fn main_display(c: &CoreCtx, info: Cf) -> (Cf, bool) {
    // SAFETY: info stays live through lookup. Check the type before reading
    // nested keys. Only a valid UUID string is retained for the caller.
    unsafe {
        let display = first(c, (c.api.get)(info, c.keys.displays));
        if !c.api.is_dict(display) { return (ptr::null(), false); }
        // viewAreas can list several alternatives. Only viewArea describes
        // the selected rectangle, and a safe-area inset is not a split.
        let active = (c.api.get)(display, c.keys.view_area);
        let matches = |key, expected| {
            (c.api.get)(active, key).is_null() || c.api.int(active, key) == Some(expected)
        };
        let full = c.api.int(display, c.keys.width_pixels) == Some(1920)
            && c.api.int(display, c.keys.height_pixels) == Some(720)
            && (active.is_null() || (c.api.is_dict(active)
                && matches(c.keys.width_pixels, 1920) && matches(c.keys.height_pixels, 720)
                && matches(c.keys.origin_x, 0) && matches(c.keys.origin_y, 0)));
        let uuid = (c.api.get)(display, c.keys.uuid);
        if !uuid.is_null() && (c.api.type_of)(uuid) == (c.api.string_type)() {
            ((c.api.retain)(uuid), full)
        } else { (ptr::null(), full) }
    }
}

unsafe fn main_area(c: &CoreCtx, display: Cf) -> Cf {
    // SAFETY: the caller checked display and owns its tree for the duration of this read.
    unsafe {
        let area = first(c, (c.api.get)(display, c.keys.view_areas));
        if c.api.is_dict(area) { area } else { (c.api.get)(display, c.keys.view_area) }
    }
}

/// `info_first`: 0 기능 SETUP이 먼저 입구를 정한 세션(실차 순서), 1 /info가 먼저 정한 세션(ifst).
pub unsafe fn info(c: &CoreCtx, info: Cf, kind: Catalog, policy: &Policy, info_first: u32) -> bool {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: info is a live dictionary. Count and read only checked arrays.
    let (d, area, panels, display_count) = unsafe {
        let displays = (api.get)(info, k.displays);
        let d = first(c, displays);
        if !api.is_dict(d) { return false; }
        let count = |a| if api.is_array(a) { (api.array_count)(a).max(0) as u32 } else { 0 };
        let area = main_area(c, d);
        (d, api.is_dict(area).then_some(area), count((api.get)(info, k.display_panels)), count(displays))
    };
    // SAFETY: number is only used for checked display or area dictionaries.
    let number = |o, key| unsafe { api.int(o, key).unwrap_or(0).clamp(0, 99_999_999) as u32 };
    let theme = u32::from(kind != Catalog::Standard);
    let bytes = kind.wire_len();
    let width = number(d, k.width_pixels);
    let height = number(d, k.height_pixels);
    record(b"danpung-cpc.info", b".danpung-cpc.info.tmp", &[
        2, bytes as u32, panels, u32::from(area.is_some()),
        area.map_or(9, |a| number(a, k.status_bar_edge)),
        width, height, number(d, k.width_mm), number(d, k.height_mm),
        display_count, u32::from(policy.mode == Mode::S2), theme, theme, 0, 2, theme, 0, info_first.min(1),
    ]);
    crate::panel::wide_reply(theme == 1, width, height)
}

/// `danpung-cpc.diplay` v1: `1 <mode> <wpx> <hpx> <wmm> <hmm> <scale_pct> <edge> <fps> <nav_db>\n`.
pub unsafe fn diplay(c: &CoreCtx, info: Cf, mode: Mode, policy: &Policy) {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: the callback owns info. Check the display and area before
    // passing their borrowed values to numeric lookups.
    let (d, area) = unsafe {
        let d = first(c, (api.get)(info, k.displays));
        if !api.is_dict(d) { return; }
        let area = main_area(c, d);
        (d, api.is_dict(area).then_some(area))
    };
    // SAFETY: number is only used for checked display or area dictionaries.
    let number = |o, key| unsafe { api.int(o, key).unwrap_or(0).clamp(0, 99_999_999) as u32 };
    let edge = area.map_or(0, |a| number(a, k.status_bar_edge));
    let raw_fps = number(d, k.max_fps);
    let fps = if raw_fps > 0 {
        raw_fps
    } else {
        u32::from(policy.max_fps())
    };
    record(
        b"danpung-cpc.diplay",
        b".danpung-cpc.diplay.tmp",
        &[
            1,
            mode as u32,
            number(d, k.width_pixels),
            number(d, k.height_pixels),
            number(d, k.width_mm),
            number(d, k.height_mm),
            u32::from(policy.scale_percent()),
            edge,
            fps,
            u32::from(policy.nav_db()),
        ],
    );
}

/// `danpung-cpc.admit` v1 다중 행 기록(1행 최신 11정수 + 훅별 `key=value`)과 한 줄 로그.
pub fn admit(c: &CoreCtx, generation: u32, row: &Admit) {
    let values = row.values();
    let mut formatted = [0u8; 256];
    let (rotate, len) = ADMIT_LOG.with(|log| {
        let rotate = log.record(generation, row);
        let len = log.format(&mut formatted).unwrap_or(0);
        (rotate, len)
    });
    if rotate {
        rotate_session_records();
    }
    if len > 0 {
        let mut dir = [0u8; 480];
        let n = super::files_dir(&mut dir);
        if let (Some(d), Some(payload)) = (dir.get(..n), formatted.get(..len)) {
            sys::replace(d, b"danpung-cpc.admit", b".danpung-cpc.admit.tmp", payload);
        }
    } else {
        record(b"danpung-cpc.admit", b".danpung-cpc.admit.tmp", &values);
    }
    let [v, order, hook, policy, caps, wireless, admitted, latched, offer, approved, stage] = values;
    let (log, category) = logger(c);
    // SAFETY: eleven unsigned values match the fixed variadic format.
    unsafe {
        log(category, c"danpung-climate".as_ptr(), 50,
            c"### danpung-cpc-admit v=%u ord=%u hook=%u ps=%u cs=%u wl=%u ad=%u la=%u of=%u ap=%u st=%u\n".as_ptr(),
            v, order, hook, policy, caps, wireless, admitted, latched, offer, approved, stage);
    }
}

// 원시 값은 DiPO의 기존 0600 부트스트랩 파일 안에서만 사용한다. 실패하면 오래된 응답도 폐기한다.
pub unsafe fn save_identity(c: &CoreCtx, info: Cf) {
    let mut row = Bytes::<320>::new();
    let mut dir = [0; 480];
    let n = super::files_dir(&mut dir);
    let Some(dir) = dir.get(..n) else { return };
    let saved = (|| {
        for (prefix, key) in [(b"pi=".as_slice(), c.keys.pairing_id), (b"deviceID=".as_slice(), c.keys.device_id)] {
            row.push(prefix)?;
            // SAFETY: only a live, typed CF string is inspected. The pointer
            // returned by CFLite is borrowed, NUL-terminated and not retained.
            // Limit the read, and stop at the first NUL without creating a
            // fixed-length slice that could extend past a shorter allocation.
            unsafe {
                let value = (c.api.get)(info, key);
                if value.is_null() || (c.api.type_of)(value) != (c.api.string_type)() { return None; }
                let text = (c.api.c_string)(value, 0x0800_0100).cast::<u8>();
                if text.is_null() { return None; }
                let mut size = 0usize;
                while size < 96 {
                    let b = text.add(size).read();
                    if b == 0 { break; }
                    if !(32..127).contains(&b) { return None; }
                    row.push(&[b])?;
                    size = size.checked_add(1)?;
                }
                if size == 0 || size == 96 { return None; }
            }
            row.push(b"\n")?;
        }
        row.push(b"sourceVersion=950.7.1\n")?;
        sys::replace(dir, b"cpc-airplay", b"cpc-airplay.tmp", row.bytes()).then_some(())
    })().is_some();
    if !saved {
        for name in [b"cpc-airplay".as_slice(), b"danpung-theme.reply"] {
            if let Some(path) = sys::Path::join(dir, name) { path.remove(); }
        }
    }
    d_common::zeroize(&mut row.data);
    record(b"danpung-cpc.identity", b".danpung-cpc.identity.tmp", &[1, u32::from(saved)]);
}

fn request_counts() -> Option<[u32; 4]> {
    let mut dir = [0; 480];
    let n = super::files_dir(&mut dir);
    let path = sys::Path::join(dir.get(..n)?, b"danpung-theme.req")?;
    let mut buf = [0; 48];
    let size = path.read_small(&mut buf)?;
    let [1, seen, sent, result] = super::iap2::numbers::<4>(buf.get(..size)?, 4)? else { return None };
    (sent <= seen && result <= 6).then_some([1, seen, sent, result])
}

pub fn setup(offer: Option<u8>, accepted: Option<u8>, mode: Mode) -> bool {
    let bits = u32::from(accepted.unwrap_or(0));
    let enabled = u32::from(mode != Mode::S0);
    let theme = u32::from(mode == Mode::S2);
    let [known, seen, sent, result] = request_counts().unwrap_or([0; 4]);
    let persisted = record(b"danpung-theme.latch", b".danpung-theme.latch.tmp",
                           &[4, mode as u32, bits, u32::from(mode.active_mask())]);
    record(b"danpung-cpc.setup", b".danpung-cpc.setup.tmp", &[
        2, u32::from(offer.unwrap_or(0)), bits, enabled, theme,
        if enabled == 0 { 2 } else { 3 }, theme, if theme == 1 { 1 } else if enabled == 0 { 2 } else { 4 },
        u32::from(persisted), u32::from(offer.is_some()), known, seen, sent, result,
    ]);
    persisted
}

pub fn streams(values: &[u32; 10]) {
    record(b"danpung-cpc.streams", b".danpung-cpc.streams.tmp", values);
}


type Logger = unsafe extern "C" fn(*const core::ffi::c_void, *const core::ffi::c_char, i32, *const core::ffi::c_char, ...);
fn logger(c: &CoreCtx) -> (Logger, Cf) {
    // SAFETY: binding validated the logger code row and its distinct category data row.
    unsafe {
        let address = super::cf::target(c.table, super::cf::row::LOG_PRINT);
        (core::mem::transmute::<usize, Logger>(address), super::cf::target(c.table, super::cf::row::LOG_CATEGORY) as Cf)
    }
}

pub unsafe fn stock_appearance(c: &CoreCtx, info: Cf) -> [i32; 2] {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: info, its checked display and the boolean type exemplar stay live during all comparisons.
    unsafe {
        let boolean = c.base.host.cf_boolean_true;
        let main = first(c, (api.get)(info, k.displays));
        let numeric = if api.is_dict(main) { (api.get)(main, k.width_pixels) } else { ptr::null() };
        [k.stock_night,k.stock_default].map(|key| {
            let value = (api.get)(info, key);
            if value.is_null() { return -1; }
            let kind = (api.type_of)(value);
            if !boolean.is_null() && kind == (api.type_of)(boolean) {
                return i32::from((api.equal)(value, boolean) != 0);
            }
            if !numeric.is_null() && kind == (api.type_of)(numeric) {
                let mut err = 0;
                let n = (api.get_int)(info, key, &mut err);
                if err != 0 { return 99; }
                return if n < 0 { -10 } else { 10i32.saturating_add(n.min(79) as i32) };
            }
            99
        })
    }
}

pub fn log_info(c: &CoreCtx, (night, setting): (i8, u8), [stock_night, stock_default]: [i32; 2]) {
    let (log, category) = logger(c);
    // SAFETY: one signed, one unsigned and two signed words match the static format.
    unsafe {
        log(category, c"danpung-climate".as_ptr(), 50,
            c"### danpung-info-appear night=%d set=%u stock_nm=%d stock_ad=%d\n".as_ptr(),
            i32::from(night), u32::from(setting), stock_night, stock_default);
    }
}

unsafe fn read_root_night(c: &CoreCtx, info: Cf) -> i32 {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: read only live borrowed objects and a pinned type exemplar.
    unsafe {
        let value = (api.get)(info, k.stock_night);
        if value.is_null() {
            return -1;
        }
        let boolean = c.base.host.cf_boolean_true;
        if !boolean.is_null() && (api.type_of)(value) == (api.type_of)(boolean) {
            return i32::from((api.equal)(value, boolean) != 0);
        }
        let mut err = 0;
        let n = (api.get_int)(info, k.stock_night, &mut err);
        if err == 0 && (0..=1).contains(&n) { n as i32 } else { -1 }
    }
}

unsafe fn find_cluster_display(c: &CoreCtx, displays: Cf) -> Cf {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: validate the array and each element before keyed access.
    // No mutation can occur during the synchronous enumeration.
    unsafe {
        if !api.is_array(displays) {
            return ptr::null();
        }
        let count = (api.array_count)(displays);
        let mut i = 1i32;
        while i < count {
            let item = (api.array_at)(displays, i);
            if api.is_dict(item) {
                let uuid = (api.get)(item, k.uuid);
                if !uuid.is_null() && (api.equal)(uuid, k.cluster) != 0 {
                    return item;
                }
                let mut err = 0;
                if (api.get_int)(item, k.kind, &mut err) == 111 && err == 0 {
                    return item;
                }
            }
            i = i.saturating_add(1);
        }
        ptr::null()
    }
}

unsafe fn read_appear_pair(api: &super::cf::Api, dict: Cf, mode_key: Cf, setting_key: Cf) -> (i32, i32) {
    // SAFETY: the value comes from the live info tree. Type and key checks precede both reads.
    unsafe {
        if !api.is_dict(dict) {
            return (-1, -1);
        }
        let read_bounded = |key: Cf, max_val: i64| -> i32 {
            if key.is_null() || (api.get)(dict, key).is_null() {
                return -1;
            }
            let mut err = 0;
            let v = (api.get_int)(dict, key, &mut err);
            if err == 0 && (0..=max_val).contains(&v) { v as i32 } else { -1 }
        };
        (read_bounded(mode_key, 1), read_bounded(setting_key, 2))
    }
}

unsafe extern "C" {
    fn __android_log_write(
        prio: i32,
        tag: *const core::ffi::c_char,
        text: *const core::ffi::c_char,
    ) -> i32;
}

struct LogLine<const N: usize> {
    buf: [u8; N],
    len: usize,
}

impl<const N: usize> LogLine<N> {
    fn new() -> Self {
        Self { buf: [0u8; N], len: 0 }
    }

    fn push(&mut self, part: &[u8]) {
        let cap = N.saturating_sub(1);
        for &b in part {
            if self.len >= cap {
                return;
            }
            if let Some(slot) = self.buf.get_mut(self.len) {
                *slot = b;
                self.len = self.len.saturating_add(1);
            }
        }
    }

    fn push_u32(&mut self, mut v: u32) {
        let mut digits = [0u8; 10];
        let mut at = digits.len();
        loop {
            at = at.saturating_sub(1);
            if let Some(slot) = digits.get_mut(at) {
                *slot = b'0'.wrapping_add((v % 10) as u8);
            }
            v /= 10;
            if v == 0 || at == 0 {
                break;
            }
        }
        if let Some(slice) = digits.get(at..) {
            self.push(slice);
        }
    }

    fn push_i32(&mut self, v: i32) {
        if v < 0 {
            self.push(b"-");
            self.push_u32(v.unsigned_abs());
        } else {
            self.push_u32(v as u32);
        }
    }

    fn push_pair(&mut self, a: i32, b: i32) {
        self.push_i32(a);
        self.push(b"/");
        self.push_i32(b);
    }

    fn emit_tcc_info(&mut self) {
        self.emit_info(c"TccCarPlay");
    }

    fn emit_info(&mut self, tag: &core::ffi::CStr) {
        let Some(nul) = self.buf.get_mut(self.len.min(N.saturating_sub(1))) else { return };
        *nul = 0;
        // SAFETY: tag and message are terminated, including on truncation.
        // A zero-length buffer returns above without passing a dangling byte.
        unsafe { __android_log_write(4, tag.as_ptr(), self.buf.as_ptr().cast()) };
    }
}

/// One bounded row per 0x5204. No addresses, route text, positions or packet bytes.
pub(super) unsafe fn lane_input(params: *const u8, length: i32) {
    use core::sync::atomic::{AtomicU32, Ordering};
    static SERIAL: AtomicU32 = AtomicU32::new(0);
    if params.is_null() || !(1..=65535).contains(&length) {
        return;
    }
    let mut flag = [0u8; 92];
    // SAFETY: flag has the full KitKat property capacity and the key is terminated.
    if unsafe { super::link::__system_property_get(c"persist.danpung.log".as_ptr(), flag.as_mut_ptr().cast()) } != 1
        || flag.first() != Some(&b'1')
    {
        return;
    }
    // SAFETY: the trampoline validated the complete block, still borrowed during this callback.
    let bytes = unsafe { core::slice::from_raw_parts(params, length as usize) };
    let parsed = crate::lane_input::LaneInput::parse(bytes);
    let ok = parsed.is_some();
    let group = parsed.unwrap_or_default();
    let mut line = LogLine::<192>::new();
    line.push(b"cpdiag v=1 seq=");
    line.push_u32((SERIAL.fetch_add(1, Ordering::Relaxed) & 65535).wrapping_add(1));
    line.push(b" stage=16 recv=");
    line.push_i32(group.index.map(i32::from).unwrap_or(-1));
    for (key, value) in [
        (b" lanes=".as_slice(), group.count),
        (b" off=", group.off),
        (b" good=", group.good),
        (b" pref=", group.preferred),
        (b" marked=", group.marked),
        (b" overlap=", group.overlap),
        (b" ok=", u8::from(ok)),
    ] {
        line.push(key);
        line.push_u32(u32::from(value));
    }
    line.emit_info(c"DanpungCpLanes");
}

/// 병합 후 실제 센터 패널 선언을 판독한다. 0 없음, 1 단일 센터 플러그인과 스트림 확인, 2 기타·판독 불가.
/// 이 값만으로 폰의 센터 7135 협상까지 확인할 수는 없다.
unsafe fn center_plugin(c: &CoreCtx, info: Cf) -> u32 {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: borrowed display tree. Check each collection type and count before following its members.
    unsafe {
        let panel = first(c, (api.get)(info, k.display_panels));
        if !api.is_dict(panel) {
            return 2;
        }
        let is_center = |id: Cf| !id.is_null() && (api.equal)(id, k.center) != 0;
        if !is_center((api.get)(panel, k.uid)) {
            return 2;
        }
        let plugins = (api.get)(panel, k.display_plugins);
        if plugins.is_null() || (api.is_array(plugins) && (api.array_count)(plugins) == 0) {
            return 0;
        }
        let plugin = first(c, plugins);
        if !api.is_dict(plugin) || (api.array_count)(plugins) != 1 || !is_center((api.get)(plugin, k.uid)) {
            return 2;
        }
        let video = (api.get)(plugin, k.video_streams);
        if !api.is_array(video) || (api.array_count)(video) != 1 || !is_center(first(c, video)) {
            return 2;
        }
        let initial = (api.get)(panel, k.initial_video_streams);
        if !api.is_array(initial) {
            return 2;
        }
        let matching = (0..(api.array_count)(initial)).filter(|&i| {
            let entry = (api.array_at)(initial, i);
            api.is_dict(entry) && is_center((api.get)(entry, k.uuid))
        }).count();
        if matching == 1 { 1 } else { 2 }
    }
}

/// merge 직후 실제 `CFDictionary`를 재독해해 root `nightMode` 및 Center/Cluster 디스플레이 외관 필드를 검증·기록한다.
pub unsafe fn log_info_appear_v2(
    c: &CoreCtx,
    info: Cf,
    generation: u32,
    mode: Mode,
    [stock_night, stock_default]: [i32; 2],
    src: u32,
    profile: DiagProfile,
) {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: read the checked panel dictionaries synchronously. The four
    // appearance keys are pinned with the ABI, not reallocated per report.
    let (root_nm, (c_ui_m, c_ui_s), (c_map_m, c_map_s), (k_ui_m, k_ui_s), (k_map_m, k_map_s)) = unsafe {
        let displays = (api.get)(info, k.displays);
        let center = first(c, displays);
        let cluster = find_cluster_display(c, displays);
        (
            read_root_night(c, info),
            read_appear_pair(api, center, k.ui_mode, k.ui_setting),
            read_appear_pair(api, center, k.map_mode, k.map_setting),
            read_appear_pair(api, cluster, k.ui_mode, k.ui_setting),
            read_appear_pair(api, cluster, k.map_mode, k.map_setting),
        )
    };
    let mut line = LogLine::<192>::new();
    line.push(b"cpinfo_appear v=2 gen=");
    line.push_u32(generation);
    line.push(b" mode=");
    line.push_u32(mode as u32);
    line.push(b" root_nm=");
    line.push_i32(root_nm);
    line.push(b" c_ui=");
    line.push_pair(c_ui_m, c_ui_s);
    line.push(b" c_map=");
    line.push_pair(c_map_m, c_map_s);
    line.push(b" k_ui=");
    line.push_pair(k_ui_m, k_ui_s);
    line.push(b" k_map=");
    line.push_pair(k_map_m, k_map_s);
    line.push(b" stock_nm=");
    line.push_i32(stock_night);
    line.push(b" stock_ad=");
    line.push_i32(stock_default);
    line.push(b" src=");
    line.push_u32(src.min(1));
    if mode == Mode::S2 || profile == DiagProfile::CenterAppearance {
        // 실제 /info를 만든 세션의 값이다. Java 시작 통지 때 읽은 설정은 달라질 수 있다.
        line.push(b" prof=");
        line.push_u32(u32::from(profile.code()));
    }
    if mode == Mode::S2 {
        line.push(b" cplug=");
        // SAFETY: the original info dictionary is still borrowed.
        line.push_u32(unsafe { center_plugin(c, info) });
    }
    line.emit_tcc_info();
}

/// Emits `cpnight_tx v=1`. Because `seg.S` calls `appearance_changed` before OEM `T_SEND_COMMAND`,
/// `rc=-1` marks pre-call entry on a matched session (`sess=1`), while `rc=-6709` marks `sess=0`.
pub fn log_night_tx(
    generation: u32,
    sess: u32,
    arg: i32,
    rc: i32,
    mode: Mode,
    pol: u8,
) {
    let mut line = LogLine::<128>::new();
    line.push(b"cpnight_tx v=1 gen=");
    line.push_u32(generation);
    line.push(b" sess=");
    line.push_u32(sess.min(1));
    line.push(b" arg=");
    line.push_i32(i32::from(arg != 0));
    line.push(b" rc=");
    line.push_i32(rc);
    line.push(b" mode=");
    line.push_u32(mode as u32);
    line.push(b" pol=");
    line.push_u32(u32::from(pol.min(2)));
    line.emit_tcc_info();
}

pub fn log_zoom(c: &CoreCtx, stage: u32, direction: u32, status: i32, http: u32) {
    let (log, category) = logger(c);
    // SAFETY: the command contains no strings from the driver or the phone.
    // The format specifies precisely these four 32-bit integer arguments.
    unsafe {
        log(category, c"danpung-climate".as_ptr(), 50,
            c"### cpmapzoom v=1 stage=%u dir=%u status=%d http=%u\n".as_ptr(),
            stage, direction, status, if (100..=599).contains(&http) { http } else { 0 });
    }
}

pub fn log_appear_v2(c: &CoreCtx, generation: u32, why: u8, ticket: u32, status: i32, http: u32) {
    let (log, category) = logger(c);
    // SAFETY: all eight arguments are 32-bit words of the signedness specified by the format.
    unsafe {
        log(
            category,
            c"danpung-climate".as_ptr(),
            50,
            c"### cpappear v=2 gen=%u why=%u target=%u mode=%u setting=%u serial=%u status=%d http=%u\n".as_ptr(),
            generation,
            u32::from(why.clamp(1, 4)),
            ticket & 3,
            (ticket >> 2) & 1,
            (ticket >> 3) & 3,
            ticket >> 5,
            status,
            // Missing HTTPMessage or local submit error. Never export raw response data.
            if (100..=599).contains(&http) { http } else { 0 },
        );
    }
}
