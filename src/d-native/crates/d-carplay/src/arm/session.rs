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
    panel::{self, Negotiation, Part},
    session_order::SessionOrder,
    policy::{DiagProfile, Mode, Policy, SessionLatch, ORDER_SETUP_FIRST},
    policy_mailbox::{session_policy, ReadError},
};
use core::{
    ffi::c_void,
    ptr,
    sync::atomic::{AtomicBool, AtomicPtr, AtomicU32, Ordering},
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
    panel: Negotiation,
    vehicle_demo: Option<bool>,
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
    // One developer map step pending on this generation. No replay or HID fallback.
    zoom: Option<(u32, u8)>,
    age: u8,
    dropped: u8,
}

const EMPTY: Session = Session {
    key: 0,
    generation: 0,
    latch: SessionLatch::new(),
    panel: Negotiation::EMPTY,
    vehicle_demo: None,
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
    zoom: None,
    age: 0,
    dropped: 0,
};
/// OEM 큐가 45 s(180 틱) 동안 작업을 실행하지 않으면 예약을 버린다. 장애 한 번에 최대 3회.
const JOB_EXPIRY_TICKS: u8 = 180;
const JOB_DROPS: u8 = 3;

struct Table {
    slots: [Session; SLOTS],
    bench: BenchState,
    order: SessionOrder,
    serial: u32,
}
static SESSIONS: Spin<Table> = Spin::new(Table {
    slots: [EMPTY, EMPTY],
    bench: BenchState::Unseen,
    order: SessionOrder::new(),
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
        self.order.select(&mut self.slots, key, |s| s.key)
    }
    fn enter(&mut self, key: usize) -> (&mut Session, Retired) {
        let slot = self.slot(key);
        let evicted = if slot.key == key { Retired::default() } else { slot.reset(key) };
        (slot, evicted)
    }
    fn fresh(&mut self, key: usize) -> Retired {
        self.slot(key).reset(key)
    }
    fn clear(&mut self, key: usize) -> Retired {
        self.find(key).map(|s| s.reset(0)).unwrap_or_default()
    }
}

/// A policy update can only downgrade a live S2 session. Publish an edge
/// after releasing SESSIONS, never while a policy update owns its spin lock.
fn update_policy<R>(update: impl FnOnce(&mut Table, &mut bool) -> R) -> R {
    let mut revoked = false;
    let value = SESSIONS.with(|t| update(t, &mut revoked));
    if revoked { panel::notify(panel::CHANGE); }
    value
}

#[derive(Default)]
struct Retired {
    refs: [usize; 2],
    panel: bool,
}

impl Session {
    fn restrict(&mut self) -> bool {
        let was_s2 = self.latch.mode() == Mode::S2;
        self.latch.restrict(self.policy.as_ref());
        let downgraded = was_s2 && self.latch.mode() != Mode::S2;
        if downgraded { crate::nav_audio::guidance::LEVEL.retire(self.generation); }
        downgraded && self.panel.ready()
    }

    fn reset(&mut self, key: usize) -> Retired {
        if self.generation != 0 {
            crate::nav_audio::guidance::LEVEL.retire(self.generation);
            KEYS.clear_session(self.generation);
            // 끝난 세션의 센터 DDP 목표·프로필과 7135 재시도를 즉시 취소한다. 세대 번호는 게시소에 남아 이 세션의
            // 늦은 게시를 막고, 새 세대만 다시 게시한다.
            crate::ddp::BOARD.publish(self.generation, None, None);
        }
        let refs = Retired {
            refs: [self.held, self.main_uuid],
            panel: self.panel.ready() && self.latch.mode() == Mode::S2,
        };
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
            crate::nav_audio::guidance::LEVEL.start(self.generation);
        }
        refs
    }
}

unsafe fn release_held(held: usize) {
    if held != 0 {
        let c = DISPATCH_CTX.load(Ordering::Acquire);
        // SAFETY: the publishing callback stores the process-lifetime context.
        // The caller has taken exclusive ownership of this retained CF value.
        if let Some(c) = unsafe { c.as_ref() } {
            // SAFETY: one outstanding retain is transferred by the caller.
            unsafe { (c.api.release)(held as Cf) };
        }
    }
}

unsafe fn release_refs(retired: Retired) {
    if retired.panel { panel::notify(panel::CHANGE); }
    for r in retired.refs {
        // SAFETY: reset removed both owned references before leaving the lock.
        unsafe { release_held(r) };
    }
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
/// 잠금을 푼 뒤 필요한 경우 볼륨 표시 권한 철회만 알린다. 티켓 송신은 RECORD 타이머가 맡는다.
pub(super) fn policy_published() {
    let published = cached_appearance(false);
    update_policy(|t, revoked| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        for s in t.slots.iter_mut().filter(|s| s.key != 0 && s.latch.mode() == Mode::S2) {
            s.policy = session_policy(latest, s.policy);
            *revoked |= s.restrict();
            s.published = published;
            update_appearance(s, bench_released);
        }
    });
}

pub(super) unsafe fn session_wireless(key: usize) -> bool {
    // SAFETY: pinned ARM session layout. The caller owns a live callback
    // reference to this session. The field may not be naturally aligned.
    unsafe { ptr::read_unaligned(key.wrapping_add(0x3e4) as *const usize) != 0 }
}

fn read_appearance(dir: &[u8]) -> Option<Published> {
    let path = sys::Path::join(dir, b"danpung-theme.appearance")?;
    let mut row = [0; 32];
    let bytes = path.read_small(&mut row)?;
    crate::appearance::published(row.get(..bytes)?, sys::pid())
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
unsafe fn pixels(c: &CoreCtx, info: Cf, policy: &Policy) -> Result<Pixels, Stage> {
    let api = &c.api;
    // SAFETY: info is borrowed from the active callback. Check the array and
    // the first display before either independent integer lookup.
    let (width, height) = unsafe {
        let displays = (api.get)(info, c.keys.displays);
        if !api.is_array(displays) || (api.array_count)(displays) < 1 {
            return Err(Stage::Pixels);
        }
        let first = (api.array_at)(displays, 0);
        if !api.is_dict(first) {
            return Err(Stage::Pixels);
        }
        (
            api.int(first, c.keys.width_pixels).ok_or(Stage::Pixels)?,
            api.int(first, c.keys.height_pixels).ok_or(Stage::Pixels)?,
        )
    };
    Ok(Pixels {
        width: i32::try_from(width).map_err(|_| Stage::Pixels)?.max(i32::from(policy.screen_width_px)),
        height: i32::try_from(height).map_err(|_| Stage::Pixels)?,
    })
}

/// Only a locally encoded overlay is walked. The top-level destination is a
/// staging dictionary. Nested edits use isolated shallow copies.
unsafe fn merge(c: &CoreCtx, src: Cf, dst: Cf, patch: Cf) -> bool {
    struct Walk<'a> {
        c: &'a CoreCtx,
        src: Cf,
        dst: Cf,
        ok: bool,
    }
    unsafe extern "C" fn each(key: Cf, value: Cf, into: *mut c_void) {
        // SAFETY: apply calls this visitor synchronously, with its own Walk on
        // each recursion level. Neither the context nor patch is retained.
        let w = unsafe { &mut *into.cast::<Walk<'_>>() };
        if w.ok {
            // SAFETY: the callback lends a key and value during this visit.
            w.ok = unsafe { visit(w, key, value) }.is_some();
        }
    }
    unsafe fn visit(w: &Walk<'_>, key: Cf, value: Cf) -> Option<()> {
        if key.is_null() || value.is_null() { return None; }
        let (api, k) = (&w.c.api, &w.c.keys);
        let indexed = [k.displays, k.display_panels, k.hid_devices, k.initial_video_streams];
        // SAFETY: keys are pinned, src and dst are live dictionaries, and
        // each borrowed array is read only after a type and index check.
        // All containers retain inserted objects independently of the guards.
        unsafe {
            if indexed.iter().any(|x| (api.equal)(key, *x) != 0) && api.is_array(value) {
                let old = (api.get)(w.src, key);
                let out = api.array()?;
                let old_n = if api.is_array(old) { (api.array_count)(old) } else { 0 };
                let new_n = (api.array_count)(value);
                for i in 0..old_n.max(new_n) {
                    let base = if i < old_n { (api.array_at)(old, i) } else { ptr::null() };
                    let add = if i < new_n { (api.array_at)(value, i) } else { ptr::null() };
                    if !api.is_dict(add) {
                        if !base.is_null() { (api.append)(out.raw(), base); }
                        continue;
                    }
                    let copy = api.dict_copy(base)?;
                    if !merge(w.c, copy.raw(), copy.raw(), add) { return None; }
                    (api.append)(out.raw(), copy.raw());
                }
                (api.set)(w.dst, key, out.raw());
            } else if (api.equal)(key, k.extended_features) != 0 && api.is_array(value) {
                let out = api.array_copy((api.get)(w.src, key))?;
                for i in 0..(api.array_count)(value) {
                    let v = (api.array_at)(value, i);
                    if v.is_null() { return None; }
                    let present = (0..(api.array_count)(out.raw()))
                        .any(|j| (api.equal)((api.array_at)(out.raw(), j), v) != 0);
                    if !present { (api.append)(out.raw(), v); }
                }
                (api.set)(w.dst, key, out.raw());
            } else {
                (api.set)(w.dst, key, value);
            }
        }
        Some(())
    }
    let mut walk = Walk { c, src, dst, ok: true };
    // SAFETY: patch is a checked dictionary distinct from the destination.
    unsafe { (c.api.apply)(patch, each, core::ptr::from_mut(&mut walk).cast()) };
    walk.ok
}

fn catalog<'a>(c: &'a CoreCtx, catalog: Catalog, policy: &Policy) -> Result<super::cf::Owned<'a>, Stage> {
    let mut vspi = FallibleVec::try_zeroed(catalog.wire_len()).map_err(|_| Stage::VspiCf)?;
    let n = {
        // Drop the expansion buffer before the OEM parser allocates its object graph.
        let mut scratch = FallibleVec::try_zeroed(catalog.scratch_len()).map_err(|_| Stage::VspiCf)?;
        catalog.write_compact(policy.caps_mask, &mut vspi, &mut scratch).map_err(|_| Stage::VspiCf)?
    };
    c.api.parse(vspi.as_slice().get(..n).ok_or(Stage::VspiCf)?).ok_or(Stage::VspiCf)
}

/// S0 and S1/S2 use the same ownership, serialization and commit boundaries.
unsafe fn publish_info(
    c: &CoreCtx,
    info: Cf,
    accessory: Option<Catalog>,
    policy: &Policy,
    features: u8,
    published: (i8, u8),
    profile: DiagProfile,
) -> Result<(), Stage> {
    let api = &c.api;
    // SAFETY: info is a live dictionary borrowed for this callback.
    let maximum = unsafe { pixels(c, info, policy) }?;
    let mode = match accessory {
        None => Mode::S0,
        Some(Catalog::Standard) => Mode::S1,
        Some(Catalog::Ultra | Catalog::UltraDemo) => Mode::S2,
    };
    let vspi = accessory.map(|kind| catalog(c, kind, policy)).transpose()?;
    // SAFETY: the encoder reads the borrowed source before any edits.
    let stock = unsafe { api.encode(info) }.ok_or(Stage::PlistCreate)?;
    let overlay = if mode == Mode::S0 {
        display::overlay_s0_features(policy, stock.bytes(), maximum, Some(published), features)
    } else {
        display::overlay_with_profile(mode, policy, stock.bytes(), maximum, features, Some(published), profile)
    };
    drop(stock);
    let Ok(Some(bytes)) = overlay else { return Err(Stage::Overlay) };
    let patch = api.parse(bytes.as_slice()).ok_or(Stage::Patch)?;
    // SAFETY: patch and optional vspi guards own their live CF values.
    // The OEM dictionary is changed only after the full overlay is staged.
    unsafe {
        if !api.is_dict(patch.raw()) { return Err(Stage::Patch); }
        let staged = api.dictionary().ok_or(Stage::Merge)?;
        if !merge(c, info, staged.raw(), patch.raw()) { return Err(Stage::Merge); }
        if let Some(catalog) = vspi.as_ref() {
            (api.set)(staged.raw(), c.keys.vspi, catalog.raw());
        }
        api.copy_into(staged.raw(), info);
    }
    Ok(())
}

fn wants_demo() -> bool {
    super::value(c"persist.danpung.cp.demo", &mut [0; 92]) == Some(&b"1"[..])
}

/// Match the live video, the two completed replies and the VS delivery.
pub(crate) fn panel_ready(generation: u32) -> bool {
    let screen = super::link::ready_screen();
    screen != 0 && SESSIONS.with(|t| t.find(screen).is_some_and(|s| {
        s.generation == generation && s.wireless && s.panel.ready()
            && s.published_center && s.latch.mode() == Mode::S2
            && s.latch.approved().is_some_and(|bits| bits & (VSP | ALT_SCREEN) == (VSP | ALT_SCREEN))
    }))
}

fn complete(key: usize, generation: u32, part: Part, ticket: u32, committed: bool) {
    let event = SESSIONS.with(|t| {
        let s = t.find(key).filter(|s| s.generation == generation)?;
        let before = s.panel.ready();
        if !s.panel.complete(part, ticket, committed) {
            return None;
        }
        // A repeated offer can update diagnostics without changing authority.
        let bits = if before == s.panel.ready() { panel::LAYOUT } else { panel::LAYOUT | panel::CHANGE };
        Some((bits, !before && s.panel.ready() && s.wireless && s.latch.mode() == Mode::S2))
    });
    if let Some((bits, restore)) = event {
        if restore {
            crate::nav_audio::guidance::bring_back(generation);
        }
        panel::notify(bits);
    }
}

/// Match the generation consumed from the VS slot, never a process-wide "latest" flag.
pub(crate) fn demo_tag(generation: u32) -> u32 {
    if generation == 0 {
        return 0;
    }
    SESSIONS.with(|t| {
        if t.slots.iter().any(|s| {
            s.key != 0 && s.generation == generation && s.wireless && s.published_center
                && s.latch.vehicle_demo_authorized(s.vehicle_demo == Some(true))
        }) {
            generation
        } else {
            0
        }
    })
}

pub unsafe extern "C" fn info(ctx: *const DCarPlayCtxV2, info: *const c_void, session: *const c_void) {
    if ctx.is_null() || info.is_null() {
        return;
    }
    // SAFETY: this callback is invoked with the published CoreCtx base.
    let c = unsafe { core(ctx) };
    if session.is_null() {
        // 세션 생성 전 GET /info: 래치는 만들지 않고 식별 부트스트랩과 진단만 남긴다.
        let latest = snapshot();
        let save = presession_identity(&latest);
        if save {
            // SAFETY: the callback lends the original dictionary for this synchronous read.
            unsafe { super::diag::save_identity(c, info) };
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
    // SAFETY: key is the session currently borrowed from the OEM callback.
    let wireless = unsafe { session_wireless(key) };
    DISPATCH_CTX.store(ptr::from_ref(c).cast_mut(), Ordering::Release);
    // SAFETY: main_display borrows the live dictionary and retains only its identifier.
    let (uuid, full) = unsafe { super::diag::main_display(c, info) };
    let published = cached_appearance(true);
    // Never read system properties under the session spin lock. Repeated /info
    // requests must see the same resources until the next connection.
    let requested = wants_demo();
    let (generation, ticket, policy, mode, features, caps, evicted, replaced, appearance, row, profile, demo) = SESSIONS.with(|t| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        let (s, evicted) = t.enter(key);
        let generation = s.generation;
        s.wireless = wireless;
        s.published = published;
        let policy = session_policy(latest, s.policy).map(|p| p.for_display(full));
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
        // A first /info without an approved SETUP keeps the standard catalogue for this connection.
        let demo = s.latch.vehicle_demo_authorized(*s.vehicle_demo.get_or_insert(requested));
        s.vehicle_demo = Some(demo);
        (generation, s.panel.begin(Part::Info), policy, s.latch.mode(), s.latch.info_features(), s.latch.caps(), evicted, replaced, appearance,
         (row, u32::from(s.latch.order() != ORDER_SETUP_FIRST)), s.latch.diag_profile(), demo)
    });
    let (row, info_first) = row;
    // SAFETY: the evicted generation no longer holds the two references.
    unsafe { release_refs(evicted) };
    // SAFETY: this is the previous retained display identifier.
    unsafe { release_held(replaced) };
    super::diag::begin_session(generation);
    if policy.is_some_and(|p| p.session_identity_requested(wireless)) {
        // SAFETY: the callback lends the original dictionary for this synchronous read.
        unsafe { super::diag::save_identity(c, info) };
    }
    let Some(mut p) = policy else {
        super::diag::admit(c, generation, &row);
        complete(key, generation, Part::Info, ticket, false);
        return;
    };
    // SAFETY: read the live OEM dictionary before editing it.
    let stock = unsafe { super::diag::stock_appearance(c, info) };
    let Some(caps) = caps else {
        SESSIONS.with(|t| {
            if let Some(s) = t.find(key).filter(|s| {
                s.generation == generation && s.panel.pending(Part::Info, ticket)
            }) {
                s.published_center = false;
            }
        });
        if matches!(profile, DiagProfile::SignalOnly | DiagProfile::CenterAppearance) {
            p.car_night = appearance.0;
        }
        let result = if p.lightweight_s0_active(wireless) {
            // SAFETY: the OEM lends exclusive access to the live info dictionary.
            Some(unsafe { publish_info(c, info, None, &p, features, appearance, profile) })
        } else {
            None
        };
        let source = u32::from(matches!(result, Some(Ok(()))));
        // SAFETY: both readers borrow the final dictionary in this callback.
        unsafe {
            super::diag::diplay(c, info, Mode::S0, &p);
            super::diag::log_info_appear_v2(c, info, generation, Mode::S0, stock, source, profile);
        }
        let row = match result {
            Some(Ok(())) => row.with_stage(Stage::Published),
            Some(Err(stage)) => row.with_stage(stage),
            None => row,
        };
        super::diag::admit(c, generation, &row);
        complete(key, generation, Part::Info, ticket, false);
        return;
    };
    p.caps_mask = caps;
    let selected = match mode {
        Mode::S2 if demo => Catalog::UltraDemo,
        Mode::S2 => Catalog::Ultra,
        Mode::S1 => Catalog::Standard,
        Mode::S0 => return,
    };
    // SAFETY: the OEM lends exclusive access to the live info dictionary.
    match unsafe { publish_info(c, info, Some(selected), &p, features, appearance, profile) } {
        Ok(()) => {
            SESSIONS.with(|t| {
                if let Some(s) = t.find(key).filter(|s| {
                    s.generation == generation && s.panel.pending(Part::Info, ticket)
                }) {
                    s.published_center = mode == Mode::S2;
                }
            });
            // SAFETY: the callback still owns the newly published info.
            let wide = unsafe {
                let wide = super::diag::info(c, info, selected, &p, info_first);
                super::diag::diplay(c, info, mode, &p);
                super::diag::log_info_appear_v2(c, info, generation, mode, stock, 1, profile);
                wide
            };
            super::diag::log_info(c, appearance, stock);
            super::diag::admit(c, generation, &row.with_stage(Stage::Published));
            complete(key, generation, Part::Info, ticket, full && wide && mode == Mode::S2);
        }
        Err(stage) => {
            // 표시 병합을 할 수 없으면 이 세션은 순정(S0)으로 남는다.
            SESSIONS.with(|t| {
                let bench_released = t.bench.released();
                if let Some(s) = t.find(key).filter(|s| {
                    s.generation == generation && s.panel.pending(Part::Info, ticket)
                }) {
                    s.published_center = false;
                    s.latch.revoke();
                    update_appearance(s, bench_released);
                }
            });
            // SAFETY: the callback still owns the live info dictionary.
            unsafe { super::diag::diplay(c, info, Mode::S0, &p) };
            super::diag::admit(c, generation, &row.with_stage(stage));
            complete(key, generation, Part::Info, ticket, false);
        }
    }
}

// ------------------------------------------------------------------ SETUP
unsafe fn feature_offer(c: &CoreCtx, request: *const c_void) -> Option<u8> {
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: request is a live setup dictionary, all names are pinned.
    // Borrow only elements within the verified array count.
    unsafe {
        let offered = (api.get)(request, k.features);
        if !api.is_array(offered) { return None; }
        let mut bits = 0u8;
        for i in 0..(api.array_count)(offered) {
            let f = (api.array_at)(offered, i);
            if f.is_null() { continue; }
            for (bit, name) in [(VSP, k.vsp), (ALT_SCREEN, k.alt_screen), (VIEW_AREAS, k.view_areas), (UI_SYNC, k.ui_sync)] {
                if (api.equal)(f, name) != 0 { bits |= bit; }
            }
        }
        Some(bits)
    }
}

pub unsafe extern "C" fn setup(
    ctx: *const DCarPlayCtxV2,
    request: *const c_void,
    reply: *mut c_void,
    session: *const c_void,
) {
    if ctx.is_null() || request.is_null() || reply.is_null() || session.is_null() {
        return;
    }
    super::link::setup_reply(session as usize);
    // SAFETY: this callback is invoked with the published CoreCtx base.
    let c = unsafe { core(ctx) };
    let (api, k) = (&c.api, &c.keys);
    // SAFETY: request is the original SETUP dictionary, borrowed until return.
    let offer = unsafe { feature_offer(c, request) };
    let key = session as usize;
    // SAFETY: key is the session currently borrowed from the OEM callback.
    let wireless = unsafe { session_wireless(key) };
    DISPATCH_CTX.store(ptr::from_ref(c).cast_mut(), Ordering::Release);
    let published = cached_appearance(true);
    let requested = offer.map(|_| wants_demo());
    let (generation, ticket, approved, mode, prev_mode, prior_approved, evicted, row) = SESSIONS.with(|t| {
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
        if let Some(enabled) = requested {
            s.vehicle_demo.get_or_insert(enabled);
        }
        update_appearance(s, bench_released);
        let row = Admit::new(Hook::Setup, Some(&s.latch), &latest, s.policy.as_ref(), Some(wireless));
        // A subsequent stream SETUP without an offer preserves the completed reply.
        let ticket = if offer.is_some() || prev_mode != s.latch.mode() {
            s.panel.begin(Part::Setup)
        } else { 0 };
        (generation, ticket, approved, s.latch.mode(), prev_mode, prior_approved, evicted, row)
    });
    // SAFETY: the evicted generation no longer holds the two references.
    unsafe { release_refs(evicted) };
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
        if ticket != 0 { complete(key, generation, Part::Setup, ticket, false); }
        return;
    };
    let Some(features) = api.array() else {
        SESSIONS.with(|t| {
            let bench_released = t.bench.released();
            if let Some(s) = t.find(key).filter(|s| {
                s.generation == generation && s.panel.pending(Part::Setup, ticket)
            }) {
                s.latch.revoke();
                update_appearance(s, bench_released);
            }
        });
        super::diag::setup(offer, None, Mode::S0);
        super::diag::admit(c, generation, &row.with_stage(Stage::ReplyAlloc));
        complete(key, generation, Part::Setup, ticket, false);
        return;
    };
    for (bit, name) in [(VSP, k.vsp), (ALT_SCREEN, k.alt_screen), (VIEW_AREAS, k.view_areas), (UI_SYNC, k.ui_sync)] {
        if approved & bit != 0 {
            // SAFETY: features is owned and name is a process-lifetime key.
            unsafe { (api.append)(features.raw(), name) };
        }
    }
    // SAFETY: the callback owns mutable reply. set retains the array.
    unsafe { (api.set)(reply, k.enabled_features, features.raw()) };
    let persisted = super::diag::setup(offer, Some(approved), mode);
    super::diag::admit(c, generation, &row.with_stage(Stage::Reply));
    let committed = mode == Mode::S2 && panel::approved_reply(offer, approved, persisted);
    complete(key, generation, Part::Setup, ticket, committed);
}

// ------------------------------------------------------------------ streams
type Derive = unsafe extern "C" fn(*const c_void, i32, u64, u32, *mut u8, *mut u8) -> i32;
type AddReply = unsafe extern "C" fn(*mut c_void, Cf) -> i32;

pub unsafe extern "C" fn stream(
    ctx: *const DCarPlayCtxV2,
    session: *mut c_void,
    stream: *const c_void,
    reply: *mut c_void,
    kind: i32,
) -> i32 {
    if ctx.is_null() || stream.is_null() || reply.is_null() || session.is_null() || !(kind == 111 || kind == 130) {
        return 0;
    }
    // SAFETY: this callback is invoked with the published CoreCtx base.
    let c = unsafe { core(ctx) };
    let (api, k) = (&c.api, &c.keys);
    let key = session as usize;
    let lane = if kind == 111 {
        2
    } else {
        // SAFETY: stream is the live setup dictionary. Comparisons only
        // borrow the client object and pinned keys during this callback.
        unsafe {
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
        }
    };
    let port: u16 = match lane {
        0 => 7130,
        1 => 7131,
        2 => 7132,
        _ => 7135,
    };
    let (caps, generation) = SESSIONS.with(|t| {
        let Some(s) = t.find(key) else { return (None, 0) };
        (s.latch.caps().filter(|_| s.latch.accepts_port(port)), s.generation)
    });
    let Some(caps) = caps else {
        stream_record(key, generation, lane, match lane { 2 => 16, 3 => 32, _ => 64 });
        return 0;
    };
    let Some(dictionary) = api.dictionary() else { return 0 };
    let d = dictionary.raw();
    let pending = if lane != 2 {
        let (mut read, mut write) = ([0u8; 32], [0u8; 32]);
        // SAFETY: the stream dictionary and session live for this synchronous
        // callback. The verified derivation function writes two 32-byte buffers.
        let derived = unsafe {
            api.int(stream, k.seed).is_some_and(|seed| {
                let derive: Derive = core::mem::transmute::<usize, Derive>(
                    super::cf::target(c.table, super::cf::row::DERIVE_STREAM_KEYS),
                );
                derive(session, 0, seed as u64, 32, write.as_mut_ptr(), read.as_mut_ptr()) == 0
            })
        };
        // Reserve but do not expose data during an OEM call. The lock is
        // never held across add(), including on a reentrant session end.
        let pending = if derived {
            SESSIONS.with(|t| {
                if !super::CORE_STATE.is_bound() || generation == 0 { return None; }
                t.find(key).filter(|s| s.generation == generation && s.latch.accepts_port(port))?;
                KEYS.prepare_session(generation, lane, &read, &write, caps)
            })
        } else { None };
        d_common::zeroize(&mut read);
        d_common::zeroize(&mut write);
        let Some(pending) = pending else {
            stream_record(key, generation, lane, 64);
            return 0;
        };
        Some(pending)
    } else { None };

    // SAFETY: dictionary owns the new mutable CF object. The validated
    // synchronous adapter borrows d, and the session owns reply.
    let accepted = unsafe {
        if lane != 2 {
            (api.set_int)(d, k.kind, 130);
            (api.set_int)(d, k.stream_id, 130i64.wrapping_add(i64::from(lane)));
        } else {
            (api.set_int)(d, k.kind, 111);
        }
        (api.set_int)(d, k.data_port, i64::from(port));
        let add: AddReply = core::mem::transmute::<usize, AddReply>(
            super::cf::target(c.table, super::cf::row::ADD_STREAM_REPLY),
        );
        add(reply, d) == 0
    };
    let published = accepted && SESSIONS.with(|t| {
        let Some(s) = t.find(key).filter(|s| s.generation == generation) else { return false };
        if !super::CORE_STATE.is_bound() || !s.latch.accepts_port(port) { return false; }
        if let Some(pending) = pending {
            if pending.commit().is_none() { return false; }
            s.appearance.stream_opened(lane as u8, s.latch.accepts_port(7135));
        }
        true
    });
    let bit = if !published { 64 } else { match lane { 0 => 1, 1 => 2, 2 => 8, _ => 4 } };
    stream_record(key, generation, lane, bit);
    // The OEM response was already edited on a successful add. Do not ask
    // the trampoline to edit it a second time if this session has since ended.
    i32::from(accepted)
}

fn stream_record(key: usize, generation: u32, lane: i32, bit: u32) {
    let row = SESSIONS.with(|t| {
        let s = t.find(key).filter(|s| s.generation == generation)?;
        s.streams[1] |= bit;
        let at = 2usize.checked_add(usize::try_from(lane).ok()?.checked_mul(2)?)?;
        *s.streams.get_mut(at)? = u32::from(s.latch.mode() == Mode::S2);
        *s.streams.get_mut(at.checked_add(1)?)? = 1;
        Some((s.generation, s.streams))
    });
    if let Some((generation, row)) = row {
        super::diag::begin_session(generation);
        super::diag::streams(&row);
        panel::notify(panel::LAYOUT);
    }
}

// ------------------------------------------------------------------ appearance
pub fn appearance_begin(session: usize) {
    if session == 0 {
        return;
    }
    let held = SESSIONS.with(|t| t.fresh(session));
    // SAFETY: the previous generation transferred both owned references.
    unsafe { release_refs(held) };
}

pub fn appearance_end(session: usize) {
    if session == 0 {
        return;
    }
    let held = SESSIONS.with(|t| t.clear(session));
    // SAFETY: the previous generation transferred both owned references.
    unsafe { release_refs(held) };
}

pub(super) fn unbind_keys() {
    SESSIONS.with(|t| {
        KEYS.clear();
        for s in &mut t.slots {
            crate::nav_audio::guidance::LEVEL.retire(s.generation);
            s.panel.invalidate();
        }
    });
    panel::notify(panel::CHANGE);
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
        super::diag::log_night_tx(generation, sess, night, rc, mode, pol);
    }
}

const ZOOM_TTL_MS: u32 = 480;

fn zoom_enabled() -> bool {
    let mut buf = [0; 92];
    super::value(c"sys.danpung.diag", &mut buf) == Some(&b"1"[..])
        && super::value(c"sys.danpung.lab", &mut buf) == Some(&b"10"[..])
}

/// API 139. No pointer crosses JNI. Only the existing OEM timer can retain
/// the live session and submit the command on its own event queue.
pub(crate) fn map_zoom(step: i32) -> i32 {
    let screen = super::link::ready_screen();
    let now = sys::now_ms();
    if screen == 0 || now == 0 || !zoom_enabled() { return 0; }
    SESSIONS.with(|t| {
        let Some(s) = t.find(screen) else { return 0 };
        if !s.wireless || s.generation == 0 || s.dropped >= JOB_DROPS ||
            (!s.published_center && s.main_uuid == 0 && s.uuid_loan == 0) { return 0; }
        if s.zoom.is_some_and(|(at, _)| now.wrapping_sub(at) <= ZOOM_TTL_MS) { return 2; }
        // The protocol uses 0 for in, 1 for out. The main display is
        // experimental. This does not advertise a second display.
        s.zoom = Some((now, u8::from(step < 0)));
        1
    })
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
    let Some(command) = api.dictionary() else { return -6728 };
    let Some(params) = api.dictionary() else { return -6728 };
    let (d, params) = (command.raw(), params.raw());
    let mut job = CommandJob {
        session,
        dictionary: d,
        completion: c.display_complete,
        context: completion_token as usize,
        status: -6709,
    };
    // SAFETY: dispatch owns the session and uuid until submission returns.
    // The pinned adapter consumes job synchronously. Only the numeric token
    // and completion function can outlive this stack frame.
    unsafe {
        (api.set)(d, k.params, params);
        // Appearance tokens start at 64, reserving 2 and 3 for zoom replies.
        if matches!(completion_token, 2 | 3) {
            (api.set)(d, k.kind, k.zoom);
            (api.set)(params, k.uuid, main_uuid);
            let status = (api.set_int)(params, k.direction, i64::from(completion_token & 1));
            if status != 0 { return status; }
        } else {
            (api.set)(d, k.kind, if index & 1 != 0 { k.map_update } else { k.ui_update });
            (api.set)(params, k.uuid, if index < 2 { main_uuid } else { k.cluster });
            (api.set_int)(params, k.appearance_mode, i64::from((ticket >> 2) & 1));
            (api.set_int)(params, k.appearance_setting, i64::from((ticket >> 3) & 3));
        }
        let submit: unsafe extern "C" fn(*mut CommandJob) =
            core::mem::transmute::<usize, _>(super::cf::target(c.table, super::cf::row::COMMAND_ON_QUEUE));
        submit(&mut job);
    }
    job.status
}

static DISPATCH_CTX: AtomicPtr<CoreCtx> = AtomicPtr::new(ptr::null_mut());

/// 세션 이벤트 큐에서 실행된다. 예약 때 잡은 세션 참조를 여기서 한 번만 놓는다.
/// 만료·세션 종료로 이미 회수된 작업 번호는 아무것도 하지 않는다.
unsafe extern "C" fn dispatch(context: *mut c_void) {
    // SAFETY: only the permanently pinned context is stored before queueing.
    let Some(c) = (unsafe { DISPATCH_CTX.load(Ordering::Acquire).as_ref() }) else { return };
    let id = context as u32;
    let published = cached_appearance(true);
    let found = update_policy(|t, revoked| {
        let latest = t.policy_snapshot();
        let bench_released = t.bench.released();
        let (slot, s) = t.slots.iter_mut().enumerate().find(|(_, s)| id != 0 && s.job == id && s.held != 0)?;
        s.job = 0;
        s.age = 0;
        s.dropped = 0;
        let held = core::mem::take(&mut s.held);
        s.policy = session_policy(latest, s.policy);
        if s.latch.mode() != Mode::S0 {
            *revoked |= s.restrict();
        }
        s.published = published;
        update_appearance(s, bench_released);
        // SAFETY: the job retain is owned by this dispatch until the final release.
        let foreground = unsafe { main_active(held) };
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
        let zoom = s.zoom.take().filter(|_| foreground && s.wireless);
        Some((slot, held, tickets, target, s.uuid_loan == id, s.generation, zoom))
    });
    let Some((slot, session, tickets, target, borrowed, generation, zoom)) = found else { return };
    if let Some((at, direction)) = zoom {
        let now = sys::now_ms();
        let live = !target.is_null() && now != 0 && now.wrapping_sub(at) <= ZOOM_TTL_MS
            && zoom_enabled() && super::link::ready_screen() == session
            && SESSIONS.with(|t| t.find(session).is_some_and(|s| {
                s.generation == generation && s.wireless && (!borrowed || s.uuid_loan == id)
            }));
        let rc = if live {
            // SAFETY: the same retained session and borrowed UUID as for appearance.
            unsafe { send(c, session as *const c_void, 0, 2 | u32::from(direction), target) }
        } else { -6709 };
        super::diag::log_zoom(c, 1, u32::from(direction), rc, 0);
    }
    for ticket in tickets.into_iter().filter(|t| *t != 0 && !target.is_null()) {
        let token = (ticket << 1) | slot as u32;
        // SAFETY: dispatch holds both the live session and its display target.
        let rc = unsafe { send(c, session as *const c_void, ticket, token, target) };
        if rc != 0 { complete_token(c, token, rc, 0); }
    }
    if borrowed {
        let restored = SESSIONS.with(|t| {
            let Some(s) = t.find(session).filter(|s| s.uuid_loan == id) else { return false; };
            s.main_uuid = target as usize;
            s.uuid_loan = 0;
            true
        });
        if !restored {
            // SAFETY: the slot did not accept the borrowed retain back.
            unsafe { (c.api.release)(target) };
        }
    }
    // SAFETY: dispatch consumes the unique session retain claimed above.
    unsafe { (c.api.release)(session as Cf) };
}

unsafe fn main_active(key: usize) -> bool {
    // SAFETY: a timer or job retain keeps the bound ARM session alive.
    unsafe { *((key as *const u8).add(966)) != 0 }
}

/// RECORD 250 ms 타이머는 틱 계산과 예약만 한다. 보낼 티켓이 있을 때만, 한 번에 하나만 예약한다.
pub unsafe extern "C" fn appearance_tick(ctx: *const DCarPlayCtxV2, session: *const c_void) {
    if ctx.is_null() || session.is_null() {
        return;
    }
    // SAFETY: this callback is invoked with the published CoreCtx base.
    let c = unsafe { core(ctx) };
    let key = session as usize;
    DISPATCH_CTX.store(ptr::from_ref(c).cast_mut(), Ordering::Release);
    // SAFETY: the OEM timer callback holds the current session.
    let active = unsafe { main_active(key) };
    let (id, expired) = update_policy(|t, revoked| {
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
            s.zoom = None;
            return (None, 0);
        }
        // 설정이 바뀌어도 직전 정책에서 보낼 티켓이 없으면 dispatch는 호출되지 않는다.
        s.policy = session_policy(latest, s.policy);
        if s.latch.mode() != Mode::S0 {
            *revoked |= s.restrict();
        }
        let uses_center = s.published_center || s.latch.mode() == Mode::S2;
        if !uses_center && s.main_uuid == 0 {
            return (None, 0);
        }
        s.published = cached_appearance(false);
        update_appearance(s, bench_released);
        let tickets = s.appearance.tick(active);
        if tickets.iter().all(|t| *t == 0) && s.zoom.is_none() {
            return (None, 0);
        }
        // 예약만 표시한다. 참조는 CFRetain 뒤 같은 예약이 남아 있을 때만 작업 소유로 넘긴다.
        s.queued = tickets;
        s.job = serial;
        (Some(serial), 0)
    });
    // SAFETY: the job was cleared under the lock before returning this retain.
    unsafe { release_held(expired) };
    let Some(id) = id else { return };
    // SAFETY: read the event queue from the bound ARM layout while the timer owns session.
    let queue = unsafe { ptr::read_unaligned(key.wrapping_add(968) as *const *mut c_void) };
    let unreserve = |t: &mut Table| {
        if let Some(s) = t.find(key).filter(|s| s.job == id) {
            s.job = 0;
            s.queued = [0; 4];
            s.zoom = None;
        }
    };
    if queue.is_null() {
        SESSIONS.with(unreserve);
        return;
    }
    // SAFETY: reserve one reference to survive submission to the asynchronous queue.
    unsafe { (c.api.retain)(session) };
    let owned = SESSIONS.with(|t| match t.find(key) {
        Some(s) if s.job == id && s.held == 0 => {
            s.held = key;
            true
        }
        _ => false,
    });
    if !owned {
        // 그 사이 세션이 끝났다. 방금 잡은 참조만 놓는다.
        // SAFETY: the job rejected our retain. No queued callback owns it.
        unsafe { (c.api.release)(session) };
        return;
    }
    // SAFETY: ASYNC is verified as executable, and the retained session owns
    // the queue. The callback takes an integer ticket, never a borrowed pointer.
    unsafe {
        let run: unsafe extern "C" fn(*mut c_void, *mut c_void, unsafe extern "C" fn(*mut c_void)) =
            core::mem::transmute::<usize, _>(super::cf::target(c.table, super::cf::row::ASYNC));
        run(queue, id as usize as *mut c_void, dispatch);
    }
}

pub unsafe extern "C" fn display_complete(
    ctx: *const DCarPlayCtxV2,
    status: i32,
    _response: *const c_void,
    context: *mut c_void,
    http: u32,
) {
    if !ctx.is_null() {
        // SAFETY: the completion adapter supplies the pinned CoreCtx base.
        complete_token(unsafe { core(ctx) }, context as u32, status, http);
    }
}

fn complete_token(c: &CoreCtx, token: u32, status: i32, http: u32) {
    if matches!(token, 2 | 3) {
        super::diag::log_zoom(c, 2, token & 1, status, http);
        return;
    }
    let ticket = token >> 1;
    let logged = SESSIONS.with(|t| {
        let s = t.slots.get_mut((token & 1) as usize).filter(|s| s.key != 0)?;
        let (st, why) = s.appearance.complete_with_why(ticket, status, http)?;
        Some((s.generation, why, st))
    });
    if let Some((generation, why, status)) = logged {
        super::diag::log_appear_v2(c, generation, why, ticket, status, http);
    }
}
