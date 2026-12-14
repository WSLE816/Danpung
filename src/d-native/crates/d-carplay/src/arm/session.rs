// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! /info·SETUP·스트림·외관. 세션 입구 승인 래치(DPL4)는 기능 SETUP과 /info 중 먼저 온 요청에서 한 번
//! 정하고 이후 낮추기만 한다. 실차(s000051)·LIVI·CPUL의 실제 순서는 SETUP(offer) → GET /info이다.
//! 정책은 Java가 nativeSyncCarPlayPolicy로 게시한 DCP2 스냅숏을 비차단으로 읽는다.
use super::{cf::Cf, core, sys, CoreCtx, Spin, KEYS};
use crate::{
    admit::{presession_identity, Admit, Hook, Stage},
    appearance::{Appearance, BenchState, CarNightTracker, Published, WireSource},
    display,
    policy::{DiagProfile, Mode, Policy, SessionLatch, ORDER_SETUP_FIRST},
    policy_mailbox::{session_policy, ReadError},
};
use core::{
    ffi::c_void,
    ptr,
    sync::atomic::{compiler_fence, AtomicBool, AtomicU32, Ordering},
};
use d_kitkat_rt::{abi_generated::DCarPlayCtxV2, FallibleVec};
use d_danpung_cp::Catalog;
use dcp_geometry::Pixels;

const SLOTS: usize = 2;
const VSP: u8 = 1;
const ALT_SCREEN: u8 = 1 << 1;
const VIEW_AREAS: u8 = 1 << 2;
const UI_SYNC: u8 = 1 << 3;

struct Session {
    key: usize,
    generation: u32,
    latch: SessionLatch,
    wireless: bool,
    policy: Option<Policy>,
    appearance: Appearance,
    main_uuid: usize,
    uuid_loan: u32,
    /// True once an S2 `/info` published `"Center_Display"` to the phone in this session.
    /// Kept across S2 -> S0 downgrade so appearance release commands target `"Center_Display"`.
    published_center: bool,
    streams: [u32; 10],
    car_night: CarNightTracker,
    published: Option<Published>,
    wire_source: WireSource,
    /// 예약된 외관 작업: 작업 번호, 그 작업이 소유한 CFRetain 세션 참조, 보낼 티켓, 대기 틱 수.
    job: u32,
    held: usize,
    queued: [u32; 4],
    age: u8,
    dropped: u8,
}

const EMPTY: Session = Session {
    key: 0,
    generation: 0,
    latch: SessionLatch::new(),
    wireless: false,
    policy: None,
    appearance: Appearance::new(),
    main_uuid: 0,
    uuid_loan: 0,
    published_center: false,
    streams: [2, 0, 0, 0, 0, 0, 0, 0, 0, 0],
    car_night: CarNightTracker::new(),
    published: None,
    wire_source: WireSource::new(),
    job: 0,
    held: 0,
    queued: [0; 4],
    age: 0,
    dropped: 0,
};
/// OEM 큐가 45 s(180 틱) 동안 작업을 실행하지 않으면 예약을 버린다. 장애 한 번에 최대 3회.
const JOB_EXPIRY_TICKS: u8 = 180;
const JOB_DROPS: u8 = 3;

struct Table {
    slots: [Session; SLOTS],
    bench: BenchState,
    next: usize,
    serial: u32,
}
static SESSIONS: Spin<Table> = Spin::new(Table {
    slots: [EMPTY, EMPTY],
    bench: BenchState::Unseen,
    next: 0,
    serial: 0,
});
static GENERATION: AtomicU32 = AtomicU32::new(0);

impl Table {
    fn policy_snapshot(&mut self) -> Result<Policy, ReadError> {
        // Read inside SESSIONS so a delayed callback cannot re-observe a pre-release snapshot.
        let latest = snapshot();
        if let Ok(policy) = latest {
            self.bench.observe(&policy);
        }
        latest
    }

    fn find(&mut self, key: usize) -> Option<&mut Session> {
        self.slots.iter_mut().find(|s| key != 0 && s.key == key)
    }
    fn slot(&mut self, key: usize) -> &mut Session {
        let index = self.slots.iter().position(|s| s.key == key).unwrap_or_else(|| {
            let i = self.next % SLOTS;
            self.next = self.next.wrapping_add(1);
            i
        });
        let [first, second] = &mut self.slots;
        if index == 0 { first } else { second }
    }
    fn enter(&mut self, key: usize) -> (&mut Session, [usize; 2]) {
        let slot = self.slot(key);
        let evicted = if slot.key == key { [0; 2] } else { slot.reset(key) };
        (slot, evicted)
    }
    fn fresh(&mut self, key: usize) -> [usize; 2] {
        self.slot(key).reset(key)
    }
    fn clear(&mut self, key: usize) -> [usize; 2] {
        self.find(key).map_or([0; 2], |s| s.reset(0))
    }
}

impl Session {
    fn reset(&mut self, key: usize) -> [usize; 2] {
        if self.generation != 0 {
            KEYS.clear_session(self.generation);
            // 끝난 세션의 센터 DDP 목표·프로필과 7135 재시도를 즉시 취소한다. 세대 번호는 게시소에 남아 이 세션의
            // 늦은 게시를 막고, 새 세대만 다시 게시한다.
            crate::ddp::BOARD.publish(self.generation, None, None);
        }
        let refs = [self.held, self.main_uuid];
        let appearance = self.appearance.next_session();
        // DCP2 벤치 오버라이드가 켜져 있던 사실은 다음 세션에도 넘겨, 해제 직후 처음 읽는 벤치 행을 격리한다.
        let wire_source = self.wire_source.next_session();
        *self = EMPTY;
        self.appearance = appearance;
        self.wire_source = wire_source;
        self.key = key;
        if key != 0 {
            self.generation = GENERATION.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
                .map_or(0, |prior| prior.wrapping_add(1));
        }
        refs
    }
}

unsafe fn release_held(held: usize) {
    if held != 0 {
        let c = DISPATCH_CTX.with(|v| *v);
        if c != 0 { ((*(c as *const CoreCtx)).api.release)(held as Cf); }
    }
}

unsafe fn release_refs(refs: [usize; 2]) {
    for r in refs { release_held(r); }
}

/// 한 해석기가 `/info`(root nightMode·displays), 네 대상 티켓, 센터 DDP 목표를 함께 정한다.
fn update_appearance(s: &mut Session, bench_released: bool) -> (i8, u8) {
    let display = s.policy.map(|p| s.latch.display_policy(p));
    s.car_night.on_policy(display);
    let (night, setting) = display.map_or((-1, 1), |p| {
        s.wire_source.resolve_with_bench_release(&p, s.car_night.current(), s.published, bench_released)
    });
    let mode = s.latch.mode();
    s.appearance.configure_policy_targets(
        display.as_ref(),
        mode,
        s.wireless,
        night,
        setting,
        s.latch.center_map_setting(),
    );
    // 7135 연결은 DCP2 최신값이 아니라 이 세션이 입구에서 고정한 프로필을 따른다. 프로필과 센터 목표는 같은
    // 세대로 한 번에 게시한다.
    crate::ddp::BOARD.publish(
        s.generation,
        (mode == Mode::S2 && s.wireless).then(|| s.latch.diag_profile().code()),
        crate::ddp::decide(mode, s.latch.accepts_port(7135), s.wireless, night, s.latch.diag_profile()),
    );
    (night, setting)
}

/// DiPO가 새 DCP2를 게시했다(강제 라이트·다크 등): S2 세션의 외관을 즉시 다시 해석해 센터 DDP 목표를 갱신한다.
/// 메모리 상태만 바꾸며(CF·시스템 호출 없음) 티켓 송신 예약은 RECORD 타이머가 그대로 맡는다.
pub(super) fn policy_published() {
    let published = cached_appearance(false);
    SESSIONS.with(|t| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        for s in t.slots.iter_mut().filter(|s| s.key != 0 && s.latch.mode() == Mode::S2) {
            s.policy = session_policy(latest, s.policy);
            s.latch.restrict(s.policy.as_ref());
            s.published = published;
            update_appearance(s, bench_released);
        }
    });
}

#[allow(clippy::let_and_return)]
pub(super) unsafe fn session_wireless(key: usize) -> bool {
    let wireless = ptr::read_unaligned(key.wrapping_add(0x3e4) as *const usize) != 0;
    wireless
}

fn read_appearance(dir: &[u8]) -> Option<Published> {
    let path = sys::Path::join(dir, b"danpung-theme.appearance")?;
    let mut row = [0; 32];
    let bytes = sys::read_small(path.as_ptr(), &mut row)?;
    crate::appearance::published(row.get(..bytes)?, unsafe { sys::getpid() } as u32)
}

// 0은 아직 읽기 전, 1은 유효한 행이 없음, 2 이상은 (주야간, 설정) 한 쌍이다.
static APPEARANCE: AtomicU32 = AtomicU32::new(0);
static READING: AtomicBool = AtomicBool::new(false);

/// A stopped link worker no longer polls the published row. A later /info must
/// warm it again so changes between two connections are observed at startup.
pub(super) fn cool_appearance() {
    APPEARANCE.store(0, Ordering::Release);
}

pub(super) fn refresh_appearance() {
    if READING.compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed).is_err() { return; }
    if let Some(snap) = super::mailbox().and_then(|m| m.latest().ok()) {
        if let Ok((_, path)) = snap.policy() {
            let dir = if path.starts_with('/') { path.as_bytes() } else { super::DIPO_FILES };
            let value = read_appearance(dir).map_or(1, |r| r.packed().wrapping_add(2));
            APPEARANCE.store(value, Ordering::Release);
        }
    }
    READING.store(false, Ordering::Release);
}

fn cached_appearance(warm: bool) -> Option<Published> {
    let mut value = APPEARANCE.load(Ordering::Acquire);
    if warm && value == 0 {
        refresh_appearance();
        value = APPEARANCE.load(Ordering::Acquire);
    }
    value.checked_sub(2).map(Published::unpack)
}

fn snapshot() -> Result<Policy, ReadError> {
    super::mailbox().ok_or(ReadError::Empty)?.policy()
}

// ------------------------------------------------------------------ /info
unsafe fn pixels(c: &CoreCtx, info: Cf) -> Option<(i32, i32)> {
    let api = &c.api;
    let displays = (api.get)(info, c.keys.displays);
    if !api.is_array(displays) || (api.array_count)(displays) < 1 {
        return None;
    }
    let first = (api.array_at)(displays, 0);
    if !api.is_dict(first) {
        return None;
    }
    let mut err = 0;
    let w = (api.get_int)(first, c.keys.width_pixels, &mut err);
    let h = (api.get_int)(first, c.keys.height_pixels, &mut err);
    (err == 0).then_some((i32::try_from(w).ok()?, i32::try_from(h).ok()?))
}

/// patch의 각 키를 dst에 병합한다. 지정 배열은 같은 인덱스 사전끼리 병합하고 끝의 새 항목은
/// 추가한다. extendedFeatures는 중복 없이 추가한다. 모든 새 값은 완성된 뒤 한 번에 설정한다.
unsafe fn merge(c: &CoreCtx, dst: Cf, patch: Cf) -> bool {
    struct Walk<'a> {
        c: &'a CoreCtx,
        dst: Cf,
        ok: bool,
    }
    unsafe extern "C" fn each(key: Cf, value: Cf, into: *mut c_void) {
        let w = &mut *into.cast::<Walk<'_>>();
        if !w.ok {
            return;
        }
        let (api, k) = (&w.c.api, &w.c.keys);
        let indexed = [k.displays, k.display_panels, k.hid_devices, k.initial_video_streams];
        if indexed.iter().any(|x| (api.equal)(key, *x) != 0) && api.is_array(value) {
            let old = (api.get)(w.dst, key);
            let out = api.new_array();
            if out.is_null() {
                w.ok = false;
                return;
            }
            let old_n = if api.is_array(old) { (api.array_count)(old) } else { 0 };
            let new_n = (api.array_count)(value);
            for i in 0..old_n.max(new_n) {
                let base = if i < old_n { (api.array_at)(old, i) } else { ptr::null() };
                let add = if i < new_n { (api.array_at)(value, i) } else { ptr::null() };
                if add.is_null() || !api.is_dict(add) {
                    if !base.is_null() { (api.append)(out, base); }
                    continue;
                }
                let copy = api.dict_copy(base);
                if copy.is_null() || !merge(w.c, copy, add) {
                    if !copy.is_null() {
                        (api.release)(copy);
                    }
                    (api.release)(out);
                    w.ok = false;
                    return;
                }
                (api.append)(out, copy);
                (api.release)(copy);
            }
            api.put(w.dst, key, out);
        } else if (api.equal)(key, k.extended_features) != 0 && api.is_array(value) {
            let old = (api.get)(w.dst, key);
            let out = api.array_copy(old);
            if out.is_null() {
                w.ok = false;
                return;
            }
            for i in 0..(api.array_count)(value) {
                let v = (api.array_at)(value, i);
                let present = (0..(api.array_count)(out)).any(|j| (api.equal)((api.array_at)(out, j), v) != 0);
                if !present {
                    (api.append)(out, v);
                }
            }
            api.put(w.dst, key, out);
        } else {
            (api.set)(w.dst, key, value);
        }
    }
    let mut walk = Walk { c, dst, ok: true };
    (c.api.apply)(patch, each, (&mut walk as *mut Walk<'_>).cast());
    walk.ok
}

/// 실패하면 그 단계(`danpung-cpc.admit` publish_stage)를 돌려준다.
unsafe fn publish_info(
    c: &CoreCtx,
    info: Cf,
    mode: Mode,
    policy: &Policy,
    features: u8,
    published: Option<(i8, u8)>,
    profile: DiagProfile,
) -> Result<(), Stage> {
    let api = &c.api;
    let Some((w, h)) = pixels(c, info) else { return Err(Stage::Pixels) };
    let catalog = if mode == Mode::S2 { Catalog::Ultra } else { Catalog::Standard };
    let Ok(mut vspi) = FallibleVec::<u8>::try_with_capacity(catalog.bytes().len()) else {
        return Err(Stage::VspiCf);
    };
    if vspi.try_extend_from_slice(catalog.bytes()).is_err() {
        return Err(Stage::VspiCf);
    }
    let Ok(n) = catalog.write_filtered(policy.caps_mask, vspi.as_mut_slice()) else {
        return Err(Stage::VspiCf);
    };
    let mut err = 0;
    let vspi_cf = (api.plist)(vspi.as_ptr(), n as u32, &mut err);
    if vspi_cf.is_null() {
        return Err(Stage::VspiCf);
    }
    let mut len = 0u32;
    let stock = (api.plist_create)(info, &mut len, &mut err);
    if stock.is_null() {
        (api.release)(vspi_cf);
        return Err(Stage::PlistCreate);
    }
    let maximum = Pixels {
        width: w.max(i32::from(policy.screen_width_px)),
        height: h,
    };
    let overlay = display::overlay_with_profile(
        mode,
        policy,
        core::slice::from_raw_parts(stock, len as usize),
        maximum,
        features,
        published,
        profile,
    );
    sys::free(stock.cast());
    let Ok(Some(bytes)) = overlay else {
        (api.release)(vspi_cf);
        return Err(Stage::Overlay);
    };
    let patch = (api.plist)(bytes.as_ptr(), bytes.len() as u32, &mut err);
    if patch.is_null() || !api.is_dict(patch) {
        if !patch.is_null() {
            (api.release)(patch);
        }
        (api.release)(vspi_cf);
        return Err(Stage::Patch);
    }
    let ok = merge(c, info, patch);
    (api.release)(patch);
    if ok {
        api.put(info, c.keys.vspi, vspi_cf);
        Ok(())
    } else {
        (api.release)(vspi_cf);
        Err(Stage::Merge)
    }
}

unsafe fn publish_lightweight_s0(c: &CoreCtx, info: Cf, policy: &Policy, published: (i8, u8)) -> Result<(), Stage> {
    let api = &c.api;
    let Some((w, h)) = pixels(c, info) else {
        return Err(Stage::Pixels);
    };
    let mut err = 0;
    let mut len = 0u32;
    let stock = (api.plist_create)(info, &mut len, &mut err);
    if stock.is_null() {
        return Err(Stage::PlistCreate);
    }
    let maximum = Pixels {
        width: w.max(i32::from(policy.screen_width_px)),
        height: h,
    };
    let overlay = display::overlay_lightweight_s0_with_appearance(
        policy,
        core::slice::from_raw_parts(stock, len as usize),
        maximum,
        Some(published),
    );
    sys::free(stock.cast());
    let Ok(Some(bytes)) = overlay else {
        return Err(Stage::Overlay);
    };
    let patch = (api.plist)(bytes.as_ptr(), bytes.len() as u32, &mut err);
    if patch.is_null() || !api.is_dict(patch) {
        if !patch.is_null() {
            (api.release)(patch);
        }
        return Err(Stage::Patch);
    }
    let ok = merge(c, info, patch);
    (api.release)(patch);
    if ok {
        Ok(())
    } else {
        Err(Stage::Merge)
    }
}

pub unsafe extern "C" fn info(ctx: *const DCarPlayCtxV2, info: *const c_void, session: *const c_void) {
    if info.is_null() {
        return;
    }
    let c = core(ctx);
    if session.is_null() {
        // 세션 생성 전 GET /info: 래치는 만들지 않고 식별 부트스트랩과 진단만 남긴다.
        let latest = snapshot();
        let save = presession_identity(&latest);
        if save {
            super::diag::save_identity(c, info);
        }
        let row = Admit::new(Hook::PreSessionInfo, None, &latest, latest.as_ref().ok(), None);
        super::diag::admit(
            c,
            0,
            &row.with_stage(if save { Stage::Identity } else { Stage::None }),
        );
        return;
    }
    let key = session as usize;
    let wireless = session_wireless(key);
    DISPATCH_CTX.with(|v| *v = c as *const CoreCtx as usize);
    let uuid = super::diag::main_uuid(c, info);
    let published = cached_appearance(true);
    let (generation, policy, mode, features, caps, evicted, replaced, appearance, row, profile) = SESSIONS.with(|t| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        let (s, evicted) = t.enter(key);
        let generation = s.generation;
        s.wireless = wireless;
        s.published = published;
        let policy = session_policy(latest, s.policy);
        s.policy = policy;
        match policy {
            // SETUP에서 이미 승인한 세션은 그 모드를 유지하고 낮추기만 한다.
            Some(p) => {
                s.latch.on_info(&p, wireless, true);
            }
            // 입구에서 준비되지 않은 세션은 나중에 설정이 도착해도 중간 승격하지 않는다.
            None if latest != Err(ReadError::Busy) => s.latch.revoke_at_info(),
            None => {}
        }
        let appearance = update_appearance(s, bench_released);
        s.uuid_loan = 0;
        let replaced = core::mem::replace(&mut s.main_uuid, uuid as usize);
        let row = Admit::new(Hook::Info, Some(&s.latch), &latest, policy.as_ref(), Some(wireless));
        let policy = policy.map(|p| s.latch.display_policy(p));
        (generation, policy, s.latch.mode(), s.latch.features(), s.latch.caps(), evicted, replaced, appearance,
         (row, u32::from(s.latch.order() != ORDER_SETUP_FIRST)), s.latch.diag_profile())
    });
    let (row, info_first) = row;
    release_refs(evicted);
    release_held(replaced);
    super::diag::begin_session(generation);
    if policy.is_some_and(|p| p.session_identity_requested(wireless)) {
        super::diag::save_identity(c, info);
    }
    let Some(mut p) = policy else {
        super::diag::admit(c, generation, &row);
        return;
    };
    let stock = super::diag::stock_appearance(c, info);
    let Some(caps) = caps else {
        SESSIONS.with(|t| {
            if let Some(s) = t.find(key) {
                s.published_center = false;
            }
        });
        if matches!(profile, DiagProfile::SignalOnly | DiagProfile::CenterAppearance) {
            p.car_night = appearance.0;
        }
        if p.lightweight_s0_active(wireless) {
            match publish_lightweight_s0(c, info, &p, appearance) {
                Ok(()) => {
                    super::diag::diplay(c, info, Mode::S0, &p);
                    super::diag::log_info_appear_v2(c, info, generation, Mode::S0, stock, 1, profile);
                    super::diag::admit(c, generation, &row.with_stage(Stage::Published));
                }
                Err(stage) => {
                    super::diag::diplay(c, info, Mode::S0, &p);
                    super::diag::log_info_appear_v2(c, info, generation, Mode::S0, stock, 0, profile);
                    super::diag::admit(c, generation, &row.with_stage(stage));
                }
            }
        } else {
            super::diag::diplay(c, info, Mode::S0, &p);
            super::diag::log_info_appear_v2(c, info, generation, Mode::S0, stock, 0, profile);
            super::diag::admit(c, generation, &row);
        }
        return;
    };
    p.caps_mask = caps;
    match publish_info(c, info, mode, &p, features, Some(appearance), profile) {
        Ok(()) => {
            SESSIONS.with(|t| {
                if let Some(s) = t.find(key) {
                    s.published_center = mode == Mode::S2;
                }
            });
            super::diag::info(c, info, mode, &p, info_first);
            super::diag::diplay(c, info, mode, &p);
            super::diag::log_info(c, appearance, stock);
            super::diag::log_info_appear_v2(c, info, generation, mode, stock, 1, profile);
            super::diag::admit(c, generation, &row.with_stage(Stage::Published));
        }
        Err(stage) => {
            // 표시 병합을 할 수 없으면 이 세션은 순정(S0)으로 남는다.
            SESSIONS.with(|t| {
                let bench_released = t.bench.released();
                if let Some(s) = t.find(key) {
                    s.published_center = false;
                    s.latch.revoke();
                    update_appearance(s, bench_released);
                }
            });
            super::diag::diplay(c, info, Mode::S0, &p);
            super::diag::admit(c, generation, &row.with_stage(stage));
        }
    }
}

// ------------------------------------------------------------------ SETUP
unsafe fn feature_offer(c: &CoreCtx, request: *const c_void) -> Option<u8> {
    let (api, k) = (&c.api, &c.keys);
    let offered = (api.get)(request, k.features);
    if api.is_array(offered) {
        let mut bits = 0u8;
        for i in 0..(api.array_count)(offered) {
            let f = (api.array_at)(offered, i);
            for (bit, name) in [(VSP, k.vsp), (ALT_SCREEN, k.alt_screen), (VIEW_AREAS, k.view_areas), (UI_SYNC, k.ui_sync)] {
                if (api.equal)(f, name) != 0 { bits |= bit; }
            }
        }
        Some(bits)
    } else { None }
}

pub unsafe extern "C" fn setup(
    ctx: *const DCarPlayCtxV2,
    request: *const c_void,
    reply: *mut c_void,
    session: *const c_void,
) {
    if request.is_null() || reply.is_null() || session.is_null() {
        return;
    }
    super::link::setup_reply(session as usize);
    let c = core(ctx);
    let (api, k) = (&c.api, &c.keys);
    let offer = feature_offer(c, request);
    let key = session as usize;
    let wireless = session_wireless(key);
    DISPATCH_CTX.with(|v| *v = c as *const CoreCtx as usize);
    let published = cached_appearance(true);
    let (generation, approved, mode, prev_mode, prior_approved, evicted, row) = SESSIONS.with(|t| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        let (s, evicted) = t.enter(key);
        let generation = s.generation;
        let prev_mode = s.latch.mode();
        let prior_approved = s.latch.approved();
        s.wireless = wireless;
        s.published = published;
        s.policy = session_policy(latest, s.policy);
        // 최신 정책을 래치 안에서 반영한다. /info보다 먼저 온 기능 SETUP은 여기서 입구 승인한다.
        let approved = s.latch.on_setup(s.policy.as_ref(), wireless, offer);
        update_appearance(s, bench_released);
        let row = Admit::new(Hook::Setup, Some(&s.latch), &latest, s.policy.as_ref(), Some(wireless));
        (generation, approved, s.latch.mode(), prev_mode, prior_approved, evicted, row)
    });
    release_refs(evicted);
    super::diag::begin_session(generation);
    let Some(approved) =
        approved.filter(|&a| (a & VSP != 0) || (mode == Mode::S0 && a == VIEW_AREAS))
    else {
        // 이미 기능 SETUP을 협상한 세션에서 기능 키가 없는 후속 SETUP(스트림 SETUP 등)이
        // 모드 변화 없이 지나가면 기존 danpung-cpc.setup·danpung-cpc.admit 기록을 덮어쓰지 않는다.
        if offer.is_some() || prior_approved.is_none() || mode != prev_mode {
            super::diag::setup(offer, approved, mode);
        }
        if offer.is_some() {
            super::diag::admit(c, generation, &row);
        }
        return;
    };
    let features = api.new_array();
    if features.is_null() {
        SESSIONS.with(|t| {
            let bench_released = t.bench.released();
            if let Some(s) = t.find(key) { s.latch.revoke(); update_appearance(s, bench_released); }
        });
        super::diag::setup(offer, None, Mode::S0);
        super::diag::admit(c, generation, &row.with_stage(Stage::ReplyAlloc));
        return;
    }
    for (bit, name) in [(VSP, k.vsp), (ALT_SCREEN, k.alt_screen), (VIEW_AREAS, k.view_areas), (UI_SYNC, k.ui_sync)] {
        if approved & bit != 0 {
            (api.append)(features, name);
        }
    }
    api.put(reply, k.enabled_features, features);
    super::diag::setup(offer, Some(approved), mode);
    super::diag::admit(c, generation, &row.with_stage(Stage::Reply));
}

// ------------------------------------------------------------------ streams
type Derive = unsafe extern "C" fn(*const c_void, i32, u64, u32, *mut u8, *mut u8) -> i32;
type AddReply = unsafe extern "C" fn(*mut c_void, Cf) -> i32;

fn wipe(buf: &mut [u8; 32]) {
    for b in buf.iter_mut() {
        unsafe { ptr::write_volatile(b, 0) };
    }
    compiler_fence(Ordering::SeqCst);
}

pub unsafe extern "C" fn stream(
    ctx: *const DCarPlayCtxV2,
    session: *mut c_void,
    stream: *const c_void,
    reply: *mut c_void,
    kind: i32,
) -> i32 {
    if stream.is_null() || reply.is_null() || session.is_null() || !(kind == 111 || kind == 130) {
        return 0;
    }
    let c = core(ctx);
    let (api, k) = (&c.api, &c.keys);
    let key = session as usize;
    let lane = if kind == 111 {
        2
    } else {
        let client = (api.get)(stream, k.client_type);
        if client.is_null() {
            return 0;
        } else if (api.equal)(client, k.vs_normal) != 0 {
            0
        } else if (api.equal)(client, k.vs_high) != 0 {
            1
        } else if (api.equal)(client, k.sync_stream) != 0 {
            3
        } else {
            return 0;
        }
    };
    let port: u16 = match lane {
        0 => 7130,
        1 => 7131,
        2 => 7132,
        _ => 7135,
    };
    let (caps, ui_sync, generation) = SESSIONS.with(|t| {
        let Some(s) = t.find(key) else { return (None,false,0) };
        (s.latch.caps().filter(|_| s.latch.accepts_port(port)), s.latch.accepts_port(7135), s.generation)
    });
    let Some(caps) = caps else {
        stream_record(key, lane, match lane { 2 => 16, 3 => 32, _ => 64 });
        return 0;
    };
    let add: AddReply = core::mem::transmute::<usize, AddReply>(super::cf::target(c.table, super::cf::row::ADD_STREAM_REPLY));
    let d = api.new_dict();
    if d.is_null() {
        return 0;
    }
    if lane != 2 {
        let mut err = 0;
        let seed = (api.get_int)(stream, k.seed, &mut err) as u64;
        let (mut read, mut write) = ([0u8; 32], [0u8; 32]);
        let derive: Derive =
            core::mem::transmute::<usize, Derive>(super::cf::target(c.table, super::cf::row::DERIVE_STREAM_KEYS));
        let st = if err != 0 { err } else { derive(session, 0, seed, 32, write.as_mut_ptr(), read.as_mut_ptr()) };
        let published = st == 0 && SESSIONS.with(|t| {
            super::CORE_STATE.load(Ordering::Acquire) == 2 && generation != 0 &&
                t.find(key).is_some_and(|s| s.generation == generation && s.latch.accepts_port(port)) &&
                KEYS.publish_session(generation, lane, &read, &write, caps).is_some()
        });
        wipe(&mut read);
        wipe(&mut write);
        if !published {
            stream_record(key, lane, 64);
            (api.release)(d);
            return 0;
        }
        (api.set_int)(d, k.kind, 130);
        (api.set_int)(d, k.stream_id, 130i64.wrapping_add(i64::from(lane)));
    } else {
        (api.set_int)(d, k.kind, 111);
    }
    (api.set_int)(d, k.data_port, i64::from(port));
    let st = add(reply, d);
    (api.release)(d);
    if st == 0 && lane != 2 {
        SESSIONS.with(|t| {
            if let Some(s) = t.find(key) {
                s.appearance.stream_opened(lane as u8, ui_sync);
            }
        });
    }
    let bit = if st != 0 { 64 } else { match lane { 0 => 1, 1 => 2, 2 => 8, _ => 4 } };
    stream_record(key, lane, bit);
    i32::from(st == 0)
}

fn stream_record(key: usize, lane: i32, bit: u32) {
    let row = SESSIONS.with(|t| {
        let s = t.find(key)?;
        s.streams[1] |= bit;
        let at = 2usize.checked_add(usize::try_from(lane).ok()?.checked_mul(2)?)?;
        *s.streams.get_mut(at)? = u32::from(s.latch.mode() == Mode::S2);
        *s.streams.get_mut(at.checked_add(1)?)? = 1;
        Some((s.generation, s.streams))
    });
    if let Some((generation, row)) = row {
        super::diag::begin_session(generation);
        super::diag::streams(&row);
    }
}

// ------------------------------------------------------------------ appearance
pub fn appearance_begin(session: usize) {
    if session == 0 {
        return;
    }
    let held = SESSIONS.with(|t| t.fresh(session));
    unsafe { release_refs(held) };
}

pub fn appearance_end(session: usize) {
    if session == 0 {
        return;
    }
    let held = SESSIONS.with(|t| t.clear(session));
    unsafe { release_refs(held) };
}

pub(super) fn unbind_keys() {
    SESSIONS.with(|_| KEYS.clear());
}

pub unsafe extern "C" fn appearance_changed(ctx: *const DCarPlayCtxV2, session: *const c_void, night: i32) {
    if !(night == 0 || night == 1) {
        return;
    }
    let (generation, sess, rc, mode, pol) = if session.is_null() {
        (0u32, 0u32, -6709i32, Mode::S0, 0u8)
    } else {
        SESSIONS.with(|t| {
            let latest = t.policy_snapshot();
            let bench_released = t.bench.released();
            if let Some(s) = t.find(session as usize) {
                s.policy = session_policy(latest, s.policy);
                s.car_night.on_night_callback(s.policy, night as i8);
                update_appearance(s, bench_released);
                (
                    s.generation,
                    1u32,
                    // seg.S invokes appearance_changed before OEM T_SEND_COMMAND; OEM OSStatus is
                    // not yet known here, so report -1 (pre-call) instead of misleading 0 (kNoErr).
                    -1i32,
                    s.latch.mode(),
                    s.policy.map_or(0u8, |p| p.appearance_policy()),
                )
            } else {
                (0u32, 0u32, -6709i32, Mode::S0, 0u8)
            }
        })
    };
    if !ctx.is_null() {
        super::diag::log_night_tx(core(ctx), generation, sess, night, rc, mode, pol);
    }
}

#[repr(C)]
struct CommandJob {
    session: *const c_void,
    dictionary: Cf,
    completion: usize,
    context: usize,
    status: i32,
}

unsafe fn send(c: &CoreCtx, session: *const c_void, ticket: u32, completion_token: u32, main_uuid: Cf) -> i32 {
    let (api, k) = (&c.api, &c.keys);
    let index = ticket & 3;
    let d = api.new_dict();
    let params = api.new_dict();
    let mut rc = -6728;
    if !d.is_null() && !params.is_null() {
        (api.set)(d, k.kind, if index & 1 != 0 { k.map_update } else { k.ui_update });
        (api.set)(d, k.params, params);
        (api.set)(params, k.uuid, if index < 2 { main_uuid } else { k.cluster });
        (api.set_int)(params, k.appearance_mode, i64::from((ticket >> 2) & 1));
        (api.set_int)(params, k.appearance_setting, i64::from((ticket >> 3) & 3));
        let mut job = CommandJob {
            session,
            dictionary: d,
            completion: c.display_complete,
            context: completion_token as usize,
            status: -6709,
        };
        let submit: unsafe extern "C" fn(*mut CommandJob) =
            core::mem::transmute::<usize, _>(super::cf::target(c.table, super::cf::row::COMMAND_ON_QUEUE));
        submit(&mut job);
        rc = job.status;
    }
    if !params.is_null() {
        (api.release)(params);
    }
    if !d.is_null() {
        (api.release)(d);
    }
    rc
}

static DISPATCH_CTX: Spin<usize> = Spin::new(0);

/// 세션 이벤트 큐에서 실행된다. 예약 때 잡은 세션 참조를 여기서 한 번만 놓는다.
/// 만료·세션 종료로 이미 회수된 작업 번호는 아무것도 하지 않는다.
unsafe extern "C" fn dispatch(context: *mut c_void) {
    let c_addr = DISPATCH_CTX.with(|v| *v);
    if c_addr == 0 {
        return;
    }
    let c = &*(c_addr as *const CoreCtx);
    let id = context as u32;
    let published = cached_appearance(true);
    let found = SESSIONS.with(|t| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        let (slot, s) = t.slots.iter_mut().enumerate().find(|(_, s)| id != 0 && s.job == id && s.held != 0)?;
        s.job = 0;
        s.age = 0;
        s.dropped = 0;
        let held = core::mem::take(&mut s.held);
        s.policy = session_policy(latest, s.policy);
        if s.latch.mode() != Mode::S0 {
            s.latch.restrict(s.policy.as_ref());
        }
        s.published = published;
        update_appearance(s, bench_released);
        let foreground = main_active(held);
        let tickets = s.appearance.dispatch(core::mem::take(&mut s.queued), foreground);
        let uses_center = s.published_center || s.latch.mode() == Mode::S2;
        let target = if uses_center {
            c.keys.center
        } else if s.main_uuid != 0 {
            // 세션 큐의 단일 소비자가 소유 참조를 빌린다. /info·종료는 이 대여를 무효화한다.
            s.uuid_loan = id;
            core::mem::take(&mut s.main_uuid) as Cf
        } else {
            ptr::null()
        };
        Some((slot, held, tickets, target, s.uuid_loan == id))
    });
    let Some((slot, session, tickets, target, borrowed)) = found else { return };
    for ticket in tickets.into_iter().filter(|t| *t != 0 && !target.is_null()) {
        let token = (ticket << 1) | slot as u32;
        let rc = send(c, session as *const c_void, ticket, token, target);
        if rc != 0 { complete_token(c, token, rc, 0); }
    }
    if borrowed {
        let restored = SESSIONS.with(|t| {
            let Some(s) = t.find(session).filter(|s| s.uuid_loan == id) else { return false; };
            s.main_uuid = target as usize;
            s.uuid_loan = 0;
            true
        });
        if !restored { (c.api.release)(target); }
    }
    (c.api.release)(session as Cf);
}

unsafe fn main_active(key: usize) -> bool {
    *((key as *const u8).wrapping_add(966)) != 0
}

/// RECORD 250 ms 타이머는 틱 계산과 예약만 한다. 보낼 티켓이 있을 때만, 한 번에 하나만 예약한다.
pub unsafe extern "C" fn appearance_tick(ctx: *const DCarPlayCtxV2, session: *const c_void) {
    if session.is_null() {
        return;
    }
    let c = core(ctx);
    let key = session as usize;
    DISPATCH_CTX.with(|v| *v = c as *const CoreCtx as usize);
    let active = main_active(key);
    let (id, expired) = SESSIONS.with(|t| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        t.serial = t.serial.wrapping_add(1).max(1);
        let serial = t.serial;
        let Some(s) = t.find(key) else { return (None, 0) };
        if s.job != 0 {
            s.age = s.age.saturating_add(1);
            if s.age < JOB_EXPIRY_TICKS {
                return (None, 0);
            }
            // 큐가 작업을 버렸다. 참조를 회수하고 같은 장애에서 세 번까지만 다시 예약한다.
            s.job = 0;
            s.age = 0;
            s.dropped = s.dropped.saturating_add(1);
            return (None, core::mem::take(&mut s.held));
        }
        if s.dropped >= JOB_DROPS || !active {
            return (None, 0);
        }
        // 설정이 바뀌어도 직전 정책에서 보낼 티켓이 없으면 dispatch는 호출되지 않는다.
        s.policy = session_policy(latest, s.policy);
        if s.latch.mode() != Mode::S0 {
            s.latch.restrict(s.policy.as_ref());
        }
        let uses_center = s.published_center || s.latch.mode() == Mode::S2;
        if !uses_center && s.main_uuid == 0 {
            return (None, 0);
        }
        s.published = cached_appearance(false);
        update_appearance(s, bench_released);
        let tickets = s.appearance.tick(active);
        if tickets.iter().all(|t| *t == 0) {
            return (None, 0);
        }
        // 예약만 표시한다. 참조는 CFRetain 뒤 같은 예약이 남아 있을 때만 작업 소유로 넘긴다.
        s.queued = tickets;
        s.job = serial;
        (Some(serial), 0)
    });
    release_held(expired);
    let Some(id) = id else { return };
    let queue = ptr::read_unaligned(key.wrapping_add(968) as *const *mut c_void);
    let unreserve = |t: &mut Table| {
        if let Some(s) = t.find(key).filter(|s| s.job == id) {
            s.job = 0;
            s.queued = [0; 4];
        }
    };
    if queue.is_null() {
        SESSIONS.with(unreserve);
        return;
    }
    (c.api.retain)(session);
    let owned = SESSIONS.with(|t| match t.find(key) {
        Some(s) if s.job == id && s.held == 0 => {
            s.held = key;
            true
        }
        _ => false,
    });
    if !owned {
        // 그 사이 세션이 끝났다. 방금 잡은 참조만 놓는다.
        (c.api.release)(session);
        return;
    }
    let run: unsafe extern "C" fn(*mut c_void, *mut c_void, unsafe extern "C" fn(*mut c_void)) =
        core::mem::transmute::<usize, _>(super::cf::target(c.table, super::cf::row::ASYNC));
    run(queue, id as usize as *mut c_void, dispatch);
}

pub unsafe extern "C" fn display_complete(
    ctx: *const DCarPlayCtxV2,
    status: i32,
    _response: *const c_void,
    context: *mut c_void,
    http: u32,
) {
    complete_token(core(ctx), context as u32, status, http);
}

fn complete_token(c: &CoreCtx, token: u32, status: i32, http: u32) {
    let ticket = token >> 1;
    let logged = SESSIONS.with(|t| {
        let s = t.slots.get_mut((token & 1) as usize).filter(|s| s.key != 0)?;
        let (st, why) = s.appearance.complete_with_why(ticket, status, http)?;
        Some((s.generation, why, st))
    });
    if let Some((generation, why, status)) = logged {
        unsafe {
            super::diag::log_appear_v2(c, generation, why, ticket, status, http);
        }
    }
}
