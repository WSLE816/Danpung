// SPDX-License-Identifier: GPL-3.0-or-later
//! 연결 진단(danpung-cpc.link v=2)과 화면 수명 공유 페이지(DPS1 danpung-screen.state).
//!
//! 트램펄린 지점은 숫자 사건만 넘긴다. 상태 전이는 짧은 스핀 임계 구역 안의 메모리 연산이고,
//! 파일 교체는 별도 pthread 워커가 변경분을 모아 처리한다. 단건 스트림 TEARDOWN은 세션 종료를
//! 래치하지 않고(bg_td_cnt), 실제 종료 원인(real_end)은 덮어쓰이지 않는다(link_v2).
use d_kitkat_rt::containers::StaticSlot;
use super::{session, sys, CoreCtx, Spin};
use crate::link_v2::{history::{self, Recent}, EndCause, LinkDiagnostics, LinkInput, RequestFamily};
use core::{
    ffi::{c_char, c_int, c_long, c_void},
    ptr,
    sync::atomic::{AtomicU32, AtomicU64, Ordering},
};
use d_kitkat_rt::abi_generated::*;

const SCREEN_BOUND: u32 = 1;
const SCREEN_FRAME: u32 = 2;
const SCREEN_RETURN: u32 = 4;
const SCREEN_TIMEOUT: u32 = 8;
const SCREEN_RETIRED: u32 = 16;
use d_common::screen::{DPS1, PAGE_BYTES, SCREEN_CLOSED};

extern "C" {
    fn mmap(addr: *mut c_void, len: usize, prot: c_int, flags: c_int, fd: c_int, off: c_long) -> *mut c_void;
    fn munmap(addr: *mut c_void, len: usize) -> c_int;
    fn lstat(path: *const c_char, buf: *mut Stat) -> c_int;
    fn fstat(fd: c_int, buf: *mut Stat) -> c_int;
    pub(super) fn __system_property_get(name: *const c_char, out: *mut c_char) -> c_int;
}

fn boot_ms() -> u64 {
    let mut t = sys::Timespec { sec: 0, nsec: 0 };
    // SAFETY: the initialized timespec matches KitKat Bionic.
    if unsafe { sys::clock_gettime(7, &mut t) } != 0 {
        // Keep the monotonic value but exclude cross-clock selection matching.
        return (1u64 << 63) | u64::from(sys::now_ms());
    }
    u64::from(t.sec as u32).saturating_mul(1000).saturating_add(u64::from(t.nsec as u32) / 1_000_000)
}

fn selection() -> Option<(i32, u64, i32)> {
    let mut buf = [0u8; 96]; // PROP_VALUE_MAX=92
    // SAFETY: the property key is terminated, and the buffer exceeds PROP_VALUE_MAX.
    let n = unsafe { __system_property_get(c"sys.danpung.ppswitch".as_ptr(), buf.as_mut_ptr().cast()) };
    history::selection(buf.get(..usize::try_from(n).ok()?)?)
}

// Android ARM EABI struct stat (KitKat bionic). st_ino는 끝의 64비트 필드다.
#[repr(C)]
#[derive(Default)]
struct Stat {
    dev: u64,
    pad0: u32,
    old_ino: u32,
    mode: u32,
    nlink: u32,
    uid: u32,
    gid: u32,
    rdev: u64,
    pad3: u32,
    size: i64,
    blksize: u32,
    blocks: u64,
    times: [u32; 6],
    ino: u64,
}
impl Stat {
    fn regular(&self) -> bool { self.mode & 0o170000 == 0o100000 }
    fn page_id(&self) -> Option<(u64, u64)> {
        (self.regular() && self.size == PAGE_BYTES as i64).then_some((self.dev, self.ino))
    }
}

/// lstat 기준 일반 파일(비심볼릭 링크)이면 `Some(true)`, 부재(ENOENT)면 `None`, 그 외는 `Some(false)`.
pub(super) fn regular_or_absent(path: &sys::Path) -> Option<bool> {
    match regular_identity(path) {
        Ok(None) => None,
        Ok(Some(_)) => Some(true),
        Err(()) => Some(false),
    }
}

pub(super) fn regular_identity(path: &sys::Path) -> Result<Option<(u64, u64)>, ()> {
    let mut stat = Stat::default();
    // SAFETY: path owns a terminated name. stat is writable and uses the pinned Bionic ABI.
    if unsafe { lstat(path.as_ptr(), &mut stat) } == 0 {
        stat.regular().then_some(Some((stat.dev, stat.ino))).ok_or(())
    } else if sys::last_errno() == 2 {
        Ok(None)
    } else {
        Err(())
    }
}

struct SessionSlot {
    serial: i32,
    session: usize,
    server: usize,
    context: usize,
    http: usize,
    screen: usize,
    closed: bool,
    diag: StaticSlot<LinkDiagnostics>,
    dirty: bool,
    snapshotted: bool,
    report: bool,
}
const EMPTY: SessionSlot = SessionSlot {
    serial: 0,
    session: 0,
    server: 0,
    context: 0,
    http: 0,
    screen: 0,
    closed: false,
    diag: StaticSlot::Empty,
    dirty: false,
    snapshotted: false,
    report: false,
};

struct State {
    now: SessionSlot,
    previous: SessionSlot,
    retired: SessionSlot,
    rotate: bool,
    archived: Recent,
    history_dirty: bool,
    pending: [(usize, i32); 4],
    pending_at: usize,
    page: usize,
    page_id: Option<(u64, u64)>,
    offered: usize,
    offer: u32,
    stream: u32,
    retiring: u32,
    sequence: u32,
    flags: u32,
}

static LINK: Spin<State> = Spin::new(State {
    now: EMPTY,
    previous: EMPTY,
    retired: EMPTY,
    rotate: false,
    archived: Recent::empty(),
    history_dirty: false,
    pending: [(0, 0); 4],
    pending_at: 0,
    page: 0,
    page_id: None,
    offered: 0,
    offer: 0,
    stream: 0,
    retiring: 0,
    sequence: 0,
    flags: 0,
});
static WORKER: AtomicU32 = AtomicU32::new(0);
static PERMIT: sys::Permit = sys::Permit::new();
const RUNNING: u32 = 0;
const PARKED: u32 = 1;
const CHANGED: u32 = 2;
static WAKE: AtomicU32 = AtomicU32::new(RUNNING);

// PARKED is set under LINK only after rechecking both session and output state.
// Producers post outside LINK. The permit survives a race with sem_wait entry.
fn wake_worker() {
    if WAKE.swap(CHANGED, Ordering::AcqRel) == PARKED {
        PERMIT.post();
    }
}
// ARMv7 포인터와 세대를 한 원자 값으로 읽어 회전 중 서로 다른 세대가 섞이지 않는다.
static SCREENS: [AtomicU64; 2] = [const { AtomicU64::new(0) }; 2];

unsafe fn field(base: usize, offset: usize) -> usize {
    // SAFETY: callers use the pointer fields of live V039/V040 callback objects.
    unsafe { ptr::read_unaligned(base.wrapping_add(offset) as *const usize) }
}
unsafe fn word(base: usize, offset: usize) -> u32 {
    // SAFETY: the caller supplies an initialized OEM word, possibly unaligned.
    unsafe { ptr::read_unaligned(base.wrapping_add(offset) as *const u32) }
}

impl SessionSlot {
    fn current(&self, key: usize) -> bool {
        key != 0
            && !self.closed
            && (key == self.session || key == self.server || key == self.context || key == self.http)
    }
    fn apply(&mut self, input: LinkInput, at: u32) {
        if let Some(d) = self.diag.as_mut() {
            let publish = input.apply(d, at);
            self.dirty |= publish;
            self.report |= publish;
        }
    }
}

impl State {
    fn active(&self) -> bool {
        [&self.now, &self.previous].iter().any(|s| !s.closed && s.diag.as_ref().is_some_and(LinkDiagnostics::ongoing))
    }
    fn pending_write(&self) -> bool {
        self.history_dirty || self.rotate || self.now.dirty || self.previous.dirty || self.retired.dirty
    }
    fn publish_screens(&self) {
        for (cache, slot) in SCREENS.iter().zip([&self.now, &self.previous]) {
            let entry = if slot.closed || slot.screen == 0 {
                0
            } else {
                ((slot.screen as u64) << 32) | (slot.serial as u64)
            };
            cache.store(entry, Ordering::Release);
        }
    }
    fn matching(&mut self, predicate: impl Fn(&SessionSlot) -> bool) -> Option<&mut SessionSlot> {
        match (predicate(&self.now), predicate(&self.previous)) {
            (true, false) => Some(&mut self.now),
            (false, true) => Some(&mut self.previous),
            _ => None,
        }
    }
    fn owner(&mut self, key: usize) -> Option<&mut SessionSlot> {
        self.matching(|s| s.current(key))
    }
    /// 호출자는 스핀 임계 구역 안에 있다. 짝수 시퀀스와 쿠키가 맞아야 독자가 수용한다.
    fn publish(&mut self, flags: u32) {
        self.flags = flags;
        let page = self.page as *mut u32;
        if page.is_null() {
            return;
        }
        let next = self.sequence.wrapping_add(2);
        // SAFETY: LINK excludes replacement while we write. The owned, page-aligned
        // DPS1 mapping contains eight words. All mutable fields use 32-bit atomics.
        unsafe {
            let at = |i: usize| AtomicU32::from_ptr(page.wrapping_add(i));
            at(3).store(next.wrapping_sub(1), Ordering::SeqCst);
            at(7).store(next.wrapping_sub(1), Ordering::SeqCst);
            at(4).store(self.offer, Ordering::Relaxed);
            at(5).store(self.stream, Ordering::Relaxed);
            at(6).store(flags, Ordering::Relaxed);
            at(7).store(next, Ordering::Release);
            at(3).store(next, Ordering::Release);
        }
        self.sequence = next;
    }
    fn finish(&mut self, session: usize) {
        if session != 0 && self.offered == session {
            self.publish(SCREEN_CLOSED);
            self.offered = 0;
            self.retiring = 0;
        }
    }
}

unsafe fn wireless(session: usize) -> bool {
    // SAFETY: the live receiver session has a transport word at this ABI offset.
    matches!(unsafe { word(session, 128) }, 2 | 32 | 64)
}

/// 경로 검사 후 파일이 바뀔 수 있어 실제로 연 FD에서 식별자와 크기를 다시 읽는다.
fn open_page(path: &sys::Path) -> Option<(usize, (u64, u64))> {
    let fd = path.open_rw().ok()?;
    let mut stat = Stat::default();
    // SAFETY: Bionic's ARM stat buffer is initialized and writable for fstat.
    if unsafe { fstat(fd.raw(), &mut stat) } != 0 {
        return None;
    }
    let id = stat.page_id()?;
    // SAFETY: the fd has been checked for type and size. This page is mapped
    // read/write and remains owned here until handed off under LINK below.
    let address = unsafe { mmap(ptr::null_mut(), PAGE_BYTES, 3, 1, fd.raw(), 0) };
    if address.is_null() || address as usize >= usize::MAX - 4095 {
        return None;
    }
    // SAFETY: mmap is page aligned. The three immutable header words fit in
    // PAGE_BYTES, and a rejected mapping is unmapped exactly here.
    unsafe {
        let page = address.cast::<u32>();
        if page.read() != DPS1 || (page.wrapping_add(1).read() | page.wrapping_add(2).read()) == 0 {
            munmap(address, PAGE_BYTES);
            return None;
        }
    }
    Some((address as usize, id))
}

impl State {
    fn offered_session(&mut self, session: usize, wireless: bool) {
        // 겹친 생성 콜백은 OEM 식별 인자가 없다. 다른 폰과 섞지 않도록 증거를 보류한다.
        let overlap = self.offered != 0 && self.offered != session;
        self.offer = self.offer.wrapping_add(1);
        self.stream = 0;
        self.retiring = 0;
        self.offered = if !overlap && wireless { session } else { 0 };
        self.publish(if self.offered != 0 { 0 } else { SCREEN_CLOSED });
    }
}

impl State {
    /// A key for equality only. Never dereferenced, retained or exported to Java.
    fn ready_screen(&self) -> usize {
        if self.page != 0 && self.flags == (SCREEN_BOUND | SCREEN_FRAME)
            && self.stream != 0 && self.now.screen != 0 && !self.now.closed
            && self.now.session == self.offered
        {
            self.offered
        } else {
            0
        }
    }
}

pub(super) fn ready_screen() -> usize {
    LINK.with(|t| t.ready_screen())
}

/// A changed mapping, receiver or stream can revoke a valid picture even
/// without a matching END. Post only after committing and releasing LINK.
fn update_screen<R>(update: impl FnOnce(&mut State) -> R) -> R {
    let (result, changed) = LINK.with(|t| {
        let before = t.ready_screen();
        let result = update(t);
        (result, before != t.ready_screen())
    });
    if changed { crate::panel::notify(crate::panel::CHANGE); }
    result
}

fn offer(session: usize, wireless: bool) {
    if session == 0 {
        return;
    }
    let mut dir = [0u8; 480];
    let n = super::files_dir(&mut dir);
    let path = dir.get(..n).and_then(|d| sys::Path::join(d, b"danpung-screen.state"));
    let mut stat = Stat::default();
    let id = path.as_ref()
        // SAFETY: lstat borrows a live path and the writable stat buffer.
        .filter(|path| unsafe { lstat(path.as_ptr(), &mut stat) } == 0)
        .and_then(|_| stat.page_id());
    if id.is_some() && update_screen(|t| {
        if t.page_id != id { return false; }
        t.offered_session(session, wireless);
        true
    }) { return; }
    let mapped = id.and_then(|_| path.as_ref().and_then(open_page));
    let old = update_screen(|t| {
        let old = t.page;
        if old != 0 && id.is_some() {
            t.publish(SCREEN_CLOSED);
        }
        t.page = mapped.map_or(0, |(address, _)| address);
        t.page_id = mapped.map(|(_, id)| id);
        t.offered_session(session, wireless);
        old
    });
    if old != 0 {
        // SAFETY: ownership of the displaced mapping was taken under LINK.
        // No operations on it can survive release of that lock.
        unsafe { munmap(old as *mut c_void, PAGE_BYTES) };
    }
}

unsafe fn begin(session: usize) {
    // SAFETY: BEGIN supplies a live session at this callback, never a saved address.
    if session == 0 || !unsafe { wireless(session) } {
        return;
    }
    let at = sys::now_ms();
    let start = boot_ms();
    update_screen(|t| {
        if t.owner(session).is_some() {
            return;
        }
        // SAFETY: BEGIN holds a session with initialized server and context fields.
        let (server, context) = unsafe { (field(session, 12), field(session, 16)) };
        let http = if context != 0 {
            // SAFETY: the session owns its non-null context during BEGIN.
            unsafe { field(context, 4) }
        } else { 0 };
        let serial = if t.now.serial == i32::MAX { 1 } else { t.now.serial.saturating_add(1) };
        let prev = core::mem::replace(&mut t.now, SessionSlot {
            serial, session, server, context, http, diag: LinkDiagnostics::new(serial).into(), ..EMPTY
        });
        let evicted = core::mem::replace(&mut t.previous, prev);
        // Save evicted generations in memory even if the output lock has not yet been available.
        if let Some(d) = evicted.diag.as_ref() {
            t.archived.push(d, evicted.closed, at);
        }
        if let Some(d) = t.now.diag.as_mut() {
            d.begin_history(start);
        }
        t.history_dirty = true;
        // 잠금 경합 중 여러 유휴 세션이 연달아 시작해도 마지막 유효 .prev를 잃지 않는다.
        if t.previous.dirty || t.previous.snapshotted {
            t.retired = EMPTY;
        } else if evicted.dirty || evicted.snapshotted {
            t.retired = evicted;
        }
        for p in t.pending.iter_mut() {
            if http != 0 && p.0 == http {
                if let Some(d) = t.now.diag.as_mut() {
                    d.keepalive(1, p.1, at);
                }
                *p = (0, 0);
            }
        }
        t.rotate = true;
        t.publish_screens();
    });
    wake_worker();
}

fn bind(session: usize, screen: usize) {
    update_screen(|t| {
        if let Some(s) = t.owner(session) {
            s.screen = screen;
            if screen != 0 && session == t.offered {
                t.stream = t.stream.wrapping_add(1);
                t.retiring = 0;
                t.publish(SCREEN_BOUND);
            }
            t.publish_screens();
        }
    });
}

/// 화면 스레드가 프레임마다 확인하는 현재 세대(무선 세션의 결속된 화면만, 아니면 0).
pub fn screen_generation(screen: usize) -> u32 {
    if screen == 0 {
        return 0;
    }
    SCREENS.iter().map(|slot| slot.load(Ordering::Acquire))
        .find(|entry| (entry >> 32) as usize == screen).map_or(0, |entry| entry as u32)
}

/// 화면 읽기 결과. grace는 1 시도, 2 성공, 3 실패, 4 취소.
pub fn screen(screen: usize, generation: u32, phase: u32, expected: u32, got: u32, error: i32, grace: u32) {
    if screen == 0 || generation == 0 {
        return;
    }
    let at = sys::now_ms();
    LINK.with(|t| {
        let Some(t) = t.matching(|s| s.screen == screen && s.serial as u32 == generation && !s.closed) else { return };
        if (1..=4).contains(&grace) {
            t.apply(LinkInput::Grace(grace as u8), at);
        }
        if (1..=5).contains(&phase) {
            t.apply(LinkInput::Screen {
                phase: phase as u8,
                expected,
                received: got,
                error,
            }, at);
        }
    });
    wake_worker();
}

fn keepalive(key: usize, profile: u8, result: i32) {
    let at = sys::now_ms();
    LINK.with(|t| {
        if profile == 1 {
            let slot = t.pending.iter().position(|p| p.0 == key).unwrap_or(t.pending_at & 3);
            if let Some(p) = t.pending.get_mut(slot) {
                *p = (key, result);
            }
            t.pending_at = t.pending_at.wrapping_add(1);
        } else if let Some(s) = t.owner(key) {
            s.apply(LinkInput::Keepalive { profile, error: result }, at);
            t.history_dirty = true;
        }
    });
    wake_worker();
}

// The optional LP proposal precedes the SETUP reply. Close its one-shot window
// even if that proposal was absent and the phone advertised no extra features.
pub(super) fn setup_reply(key: usize) {
    LINK.with(|t| {
        if t.now.session == key && !t.now.closed {
            if let Some(d) = t.now.diag.as_mut() { d.setup_replied(); }
        }
    });
}

unsafe fn prefer_initial_tcp(c: &CoreCtx, key: usize) -> bool {
    if !c.initial_tcp_vehicle || key == 0 { return false; }
    // SAFETY: the LP selector lends a live ARM session for both reads.
    let is_wireless = unsafe { wireless(key) && session::session_wireless(key) };
    crate::policy::initial_tcp(c.initial_tcp_vehicle, is_wireless)
}

fn low_power_selected(key: usize, offered: bool, prefer_tcp: bool) -> bool {
    let selected = LINK.with(|t| {
        if key == 0 || key != t.now.session || t.now.closed || t.previous.current(key) { return false; }
        let Some(d) = t.now.diag.as_mut() else { return false };
        if d.lp_observed() || !d.ongoing() { return false; }
        t.history_dirty = true;
        d.low_power_selected(offered, prefer_tcp)
    });
    wake_worker();
    selected
}

fn end(key: usize, cause: EndCause, error: i32) {
    let at = sys::now_ms();
    let end_time = boot_ms();
    let ending = update_screen(|t| {
        let slot = if cause == EndCause::SessionDied {
            t.matching(|s| key != 0 && key == s.server && s.session != 0 && !s.closed)
        } else {
            t.owner(key)
        };
        if let Some(s) = slot {
            let session = s.session;
            s.apply(LinkInput::End { cause, error }, at);
            if let Some(d) = s.diag.as_mut() { d.finish_history(end_time); }
            s.report = true;
            t.finish(session);
            session
        } else {
            if cause == EndCause::SessionDied && key != 0 && t.offered != 0 {
                let offered = t.offered;
                t.finish(offered);
                return offered;
            }
            0
        }
    });
    wake_worker();
    if ending != 0 {
        session::appearance_end(ending);
    }
}

unsafe fn teardown_entry(session: usize) {
    let at = sys::now_ms();
    LINK.with(|t| {
        if let Some(s) = t.owner(session) {
            if let Some(d) = s.diag.as_mut() { d.teardown_begin(at); }
            // SAFETY: TEARDOWN_IN supplies the live session. The active mapping
            // identifies the configured-screen byte in that session.
            if t.offered == session && t.stream != 0 && unsafe { *((session as *const u8).wrapping_add(5828)) } != 0 {
                t.retiring = t.stream;
            }
        }
    });
}

unsafe fn teardown_done(context: usize, whole: bool) {
    let end_time = boot_ms();
    let ending = update_screen(|t| {
        let Some(s) = t.matching(|s| context != 0 && context == s.context && !s.closed) else { return 0 };
        let session = s.session;
        if let Some(d) = s.diag.as_mut() {
            let recorded = d.teardown_finished(whole);
            if whole && recorded { d.finish_history(end_time); }
            s.dirty |= recorded;
            s.report |= recorded;
        }
        let mut ending = 0;
        if whole {
            ending = session;
            t.finish(session);
        } else if t.offered == session && t.retiring != 0 {
            // SAFETY: a partial teardown keeps the owner alive until this callback
            // returns. Check the active context and screen retirement under LINK.
            let configured = unsafe { *((session as *const u8).wrapping_add(5828)) } != 0;
            if t.retiring == t.stream && !configured {
                let flags = t.flags | SCREEN_RETIRED;
                t.publish(flags);
            }
            t.retiring = 0;
        }
        ending
    });
    wake_worker();
    if ending != 0 {
        session::appearance_end(ending);
    }
}

/// # Safety
/// The OEM frame callback owns a live screen with the two header fields
/// at offsets 56 and 60 for the duration of this synchronous call.
unsafe fn delivered(screen: usize, status: i32) {
    if screen == 0 { return; }
    let at = sys::now_ms();
    // Count every completion, including config and error callbacks. Borrow
    // the link once so the sample and first picture refer to the same stream.
    let first = LINK.try_with(|t| {
        if let Some(s) = t.matching(|s| s.screen == screen && !s.closed) {
            s.apply(LinkInput::Frame, at);
        }
        if status != 0 || t.flags != SCREEN_BOUND || t.now.screen != screen
            || t.now.session != t.offered || t.offered == 0 || t.now.closed
        {
            return false;
        }
        // Only while awaiting a first picture. No payload pointer survives
        // the callback, and the normal frame path reads no OEM data here.
        // SAFETY: the caller owns this screen through the two metadata reads.
        if unsafe { *(screen as *const u8).add(60) != 0 || word(screen, 56) == 0 } {
            return false;
        }
        t.publish(SCREEN_BOUND | SCREEN_FRAME);
        t.ready_screen() != 0
    });
    if first == Some(true) { crate::panel::notify(crate::panel::CHANGE); }
}

fn result(session: usize, status: i32) {
    update_screen(|t| {
        if t.offered != 0 && t.offered == session && t.stream != 0 && t.flags & (SCREEN_RETIRED | SCREEN_CLOSED) == 0 {
            let flags = t.flags | SCREEN_RETURN | if status == -6722 { SCREEN_TIMEOUT } else { 0 };
            t.publish(flags);
        }
    });
}

fn finalize(session: usize) {
    session::appearance_end(session);
    let end_time = boot_ms();
    update_screen(|t| {
        t.finish(session);
        if let Some(s) = t.owner(session) {
            s.closed = true;
            if let Some(d) = s.diag.as_mut() { d.finish_history(end_time); }
            let observed = s.diag.as_ref().is_some_and(LinkDiagnostics::final_evidence);
            s.dirty |= observed;
            s.report |= observed;
            t.history_dirty = true;
            t.publish_screens();
        }
    });
    wake_worker();
}

// The LP stub sets bit 7 when it supplies a synchronous two-word decision slot.
// Older stubs only report LP. Older DSOs ignore the extended event and preserve OEM behavior.
const D_CP_LINK_LP_SELECT: u32 = D_CP_LINK_LP | 0x80;

/// # Safety
/// 트램펄린이 링크 지점에서 부르며 event는 호출 동안 유효하다.
/// LP_SELECT의 args[2]는 호출자가 소유한 {SETUP 요청 포인터, 거절 여부} 두 워드이며 저장하지 않는다.
pub unsafe extern "C" fn event(ctx: *const DCarPlayCtxV2, e: *const DCarPlayLinkEventV2) {
    if ctx.is_null() || e.is_null() {
        return;
    }
    // SAFETY: the trampoline passes a live, aligned event for this call.
    let e = unsafe { &*e };
    let [a0, a1, ..] = e.args;
    let (a0, a1) = (a0 as usize, a1 as usize);
    match e.kind {
        // SAFETY: OFFER lends a live session, only its numeric identity is retained.
        D_CP_LINK_OFFER => offer(a0, a0 != 0 && unsafe { wireless(a0) }),
        D_CP_LINK_RESULT => result(a0, a1 as i32),
        D_CP_LINK_TIMER_END => session::appearance_end(a0),
        D_CP_LINK_BEGIN => {
            session::appearance_begin(a0);
            // SAFETY: BEGIN is synchronous during OEM session initialization.
            unsafe { begin(a0) };
        }
        D_CP_LINK_BIND => bind(a0, a1),
        D_CP_LINK_FINAL => finalize(a0),
        D_CP_LINK_KA_INIT => keepalive(a0, 1, a1 as i32),
        D_CP_LINK_KA_ACTIVE => keepalive(a0, 2, a1 as i32),
        D_CP_LINK_KA_IDLE => keepalive(a0, 3, a1 as i32),
        D_CP_LINK_LP => {
            LINK.with(|t| {
                if let Some(d) = t.owner(a0).and_then(|s| s.diag.as_mut()) {
                    d.low_power_selected(a1 != 0, false);
                    t.history_dirty = true;
                }
            });
            wake_worker();
        }
        D_CP_LINK_LP_SELECT => {
            let [_, _, out, ..] = e.args;
            let words = out as *mut u32;
            if !words.is_null() && words.is_aligned() {
                // SAFETY: LP_SELECT supplies exactly two writable words on the
                // calling stack. No SETUP dictionary or pointer is retained.
                unsafe {
                    if words.add(1).read() != 0 { return; }
                    let offered = a1 != 0;
                    let prefer = offered && words.read() != 0 && prefer_initial_tcp(super::core(ctx), a0);
                    if low_power_selected(a0, offered, prefer) {
                        words.add(1).write(1);
                    }
                }
            }
        }
        D_CP_LINK_DISCONNECT => end(a0, EndCause::Disconnect, a1 as i32),
        D_CP_LINK_DIED => end(a0, EndCause::SessionDied, -1),
        // SAFETY: these two callbacks bracket the same synchronous OEM teardown.
        D_CP_LINK_TEARDOWN_IN => unsafe { teardown_entry(a0) },
        // SAFETY: the stub passes the original context and the OEM outDone byte.
        D_CP_LINK_TEARDOWN_OUT => unsafe { teardown_done(a0, a1 & 0xff != 0) },
        D_CP_LINK_RTSP => {
            // 파서가 분리한 프로토콜 토큰만 읽는다. URL·본문은 보지 않는다.
            if a0 != 0 && a1 != 0 {
                // SAFETY: the event lends the parsed request through this callback.
                let (size, text) = unsafe { (word(a1, 1140) as usize, field(a1, 1136) as *const u8) };
                if !text.is_null() && size == 8 {
                    // SAFETY: only the eight bytes of the live protocol token are read.
                    let token = unsafe { core::slice::from_raw_parts(text, 8) };
                    if let Some(family) = RequestFamily::parse(token) {
                        let at = sys::now_ms();
                        LINK.with(|t| {
                            if let Some(t) = t.owner(a0) {
                                t.apply(LinkInput::Request(family), at);
                            }
                        });
                    }
                }
            }
        }
        D_CP_LINK_AUDIO => {
            // SAFETY: AUDIO carries the current session, valid until return.
            if a0 != 0 && unsafe { word(a0, 1004) } == 102 {
                let at = sys::now_ms();
                LINK.try_with(|t| {
                    if let Some(t) = t.owner(a0) {
                        t.apply(LinkInput::MainAudio, at);
                    }
                });
            }
        }
        D_CP_LINK_FRAME => {
            // SAFETY: the frame completion callback still owns its screen.
            unsafe { delivered(a0, a1 as i32) };
        }
        D_CP_LINK_INACTIVE => {
            let generation = screen_generation(a0);
            screen(a0, generation, 3, 0, 0, -6722, 0);
        }
        _ => (),
    }
}

// ---------------------------------------------------------------- 기록 워커
const RECORD: &[u8] = b"danpung-cpc.link";
const PREVIOUS: &[u8] = b"danpung-cpc.link.prev";
const HISTORY: &[u8] = b"danpung-cpc.link.history";

enum Leaf { Absent, Symlink, Record, InvalidRegular, NonRegular, Other }

fn leaf(path: &sys::Path) -> Leaf {
    let fd = match path.open_read() {
        Ok(fd) => fd,
        Err(2) => return Leaf::Absent,
        Err(40) => return Leaf::Symlink,
        Err(_) => return Leaf::Other,
    };
    let mut stat = Stat::default();
    // SAFETY: fstat writes the ARM stat layout while the descriptor is owned.
    if unsafe { fstat(fd.raw(), &mut stat) } != 0 {
        return Leaf::Other;
    }
    if !stat.regular() {
        return Leaf::NonRegular;
    }
    let mut data = [0; 769];
    let Some(len) = sys::read_prefix(&fd, &mut data) else { return Leaf::Other };
    if data.get(..len).is_some_and(crate::link_v2::valid_record) {
        Leaf::Record
    } else {
        Leaf::InvalidRegular
    }
}

fn disk(dir: &[u8]) -> Option<d_projection_ipc::local::Fd> {
    sys::Path::join(dir, b".")?.try_lock()
}

static STALE: AtomicU32 = AtomicU32::new(0);

fn rotate(dir: &[u8]) -> bool {
    let (Some(from),Some(to))=(sys::Path::join(dir,RECORD),sys::Path::join(dir,PREVIOUS)) else { return false };
    STALE.store(0,Ordering::Relaxed);
    match leaf(&from) {
        Leaf::Record => match leaf(&to) {
            Leaf::Record | Leaf::Absent => from.rename_to(&to),
            Leaf::InvalidRegular if to.remove() =>
                from.rename_to(&to),
            // .prev 교체가 불가능해도 새 세대의 현재 기록은 계속 게시한다.
            _ => true,
        },
        Leaf::Symlink => { STALE.store(1,Ordering::Relaxed); true }
        Leaf::Absent => true,
        Leaf::InvalidRegular | Leaf::NonRegular | Leaf::Other => false,
    }
}

fn write_record(dir: &[u8], name: &[u8], temp: &[u8], bytes: &[u8]) -> bool {
    let Some(path)=sys::Path::join(dir,name) else { return false };
    let current=name==RECORD;
    let allowed=match leaf(&path) {
        Leaf::Record|Leaf::Absent => true,
        // 교체하지 않는 .prev 디렉터리·링크 때문에 매 주기 불필요한 재시도를 하지 않는다.
        Leaf::NonRegular | Leaf::Symlink if !current => return true,
        Leaf::Symlink => current && STALE.load(Ordering::Relaxed)!=0,
        Leaf::InvalidRegular => !current && path.remove(),
        Leaf::NonRegular | Leaf::Other => false,
    };
    let wrote = allowed && sys::replace(dir,name,temp,bytes);
    if current && wrote { STALE.store(0,Ordering::Relaxed); }
    wrote
}

/// This writer shares the existing non-blocking directory lock, but never rotates
/// the v2 files. A failed write leaves the previous complete history available.
fn write_history(dir: &[u8], run: &mut i32, recent: &Recent) -> bool {
    let Some(path) = sys::Path::join(dir, HISTORY) else { return false };
    let mut data = [0; history::MAX_BYTES];
    let prior: &[u8] = match regular_or_absent(&path) {
        None => b"",
        Some(false) => return false,
        Some(true) => {
            let Some(bytes) = path.read_small(&mut data).and_then(|n| data.get(..n)) else { return false };
            bytes
        }
    };
    if *run == 0 {
        let Some(next) = Recent::next_run(prior) else { return false };
        *run = next;
    }
    let mut out = [0; history::MAX_BYTES];
    let Some(bytes) = recent.encode(*run, prior, &mut out).and_then(|n| out.get(..n)) else { return false };
    bytes == prior || sys::replace(dir, HISTORY, b".danpung-cpc.link.history.tmp", bytes)
}

fn flush(context: &CoreCtx, run: &mut i32) {
    if !LINK.with(|t| t.pending_write()) { return; }
    let mut directory = [0u8; 480];
    let len = super::files_dir(&mut directory);
    let Some(dir) = directory.get(..len) else { return };
    let Some(_lock) = disk(dir) else { return };
    let mut rows = [[0u8; 768]; 2];
    let at = sys::now_ms();
    let pick = selection();
    let (records, rotation, recent) = LINK.with(|t| {
        let mut recent = t.archived;
        for s in [&mut t.previous, &mut t.now] {
            if let Some(d) = s.diag.as_mut() {
                if let Some(value) = pick { d.selection_at_start(value); }
                recent.push(d, s.closed, at);
            }
        }
        t.history_dirty = false;
        let rotation = core::mem::take(&mut t.rotate);
        let mut records = [(0, 0usize, false); 2];
        let previous = if t.previous.dirty || t.previous.snapshotted {
            t.retired = EMPTY;
            &mut t.previous
        } else {
            &mut t.retired
        };
        for ((s, row), record) in [previous, &mut t.now].into_iter().zip(rows.iter_mut()).zip(records.iter_mut()) {
            if s.dirty {
                if let Some(n) = s.diag.as_ref().and_then(|d| d.encode(at, row)) {
                    *record = (s.serial, n, core::mem::take(&mut s.report));
                    s.dirty = false;
                    s.snapshotted = true;
                }
            }
        }
        (records, rotation, recent)
    });
    if !write_history(dir, run, &recent) {
        LINK.with(|t| t.history_dirty = true);
    }
    let disk_ready = !rotation || rotate(dir);
    if !disk_ready { LINK.with(|t| t.rotate=true); }
    for (((generation, n, report), row), (name, temp)) in records.into_iter().zip(rows.iter_mut()).zip([
        (PREVIOUS, b".danpung-cpc.link.prev.tmp".as_slice()), (RECORD, b".danpung-cpc.link.tmp".as_slice())
    ]) {
        if n==0 { continue; }
        if !disk_ready || row.get(..n).is_none_or(|bytes| !write_record(dir,name,temp,bytes)) {
            LINK.with(|t| {
                for s in [&mut t.retired, &mut t.previous, &mut t.now] {
                    if s.serial == generation { s.dirty = true; }
                }
            });
        }
        if report {
            if let Some(bytes) = row.get_mut(..n) {
                for b in bytes.iter_mut() { if *b == b'\n' { *b = b' '; } }
                if let Some(last) = bytes.last_mut() { *last = 0; }
                // SAFETY: the pinned table supplies the validated variadic logger.
                // The nonempty row was explicitly terminated for the single %s argument.
                unsafe {
                    let log: unsafe extern "C" fn(*const c_void, *const core::ffi::c_char, i32, *const core::ffi::c_char, ...) =
                        core::mem::transmute(super::cf::target(context.table, super::cf::row::LOG_PRINT));
                    log(super::cf::target(context.table, super::cf::row::LOG_CATEGORY) as *const c_void,
                        c"danpung-climate".as_ptr(), 50, c"danpung-cp-link %s\n".as_ptr(), bytes.as_ptr());
                }
            }
        }
    }
}

extern "C" fn worker(context: *mut c_void) -> *mut c_void {
    let mut run = 0;
    let mut can_park = PERMIT.init();
    let mut idle_retries = 0u32;
    loop {
        let (active, park) = LINK.with(|t| {
            let active = t.active();
            if WAKE.swap(RUNNING, Ordering::AcqRel) == CHANGED { idle_retries = 0; }
            // A broken disk must not keep an idle receiver polling. Pending data stays in
            // memory. Any later link event starts a fresh retry budget, even during a flush.
            let park = can_park && !active && (!t.pending_write() || idle_retries >= 5)
                && WAKE.compare_exchange(RUNNING, PARKED, Ordering::AcqRel, Ordering::Acquire).is_ok();
            if !active { session::cool_appearance(); }
            (active, park)
        });
        if park {
            idle_retries = 0;
            if !PERMIT.wait() {
                WAKE.store(RUNNING, Ordering::Release);
                can_park = false;
            }
            continue;
        }
        if active {
            idle_retries = 0;
            session::refresh_appearance();
        } else {
            idle_retries = idle_retries.saturating_add(1);
        }
        // SAFETY: start_worker only submits the pinned, immutable CoreCtx.
        flush(unsafe { &*context.cast::<CoreCtx>() }, &mut run);
        // Retry a failed final publication without repeatedly reading the appearance file.
        sys::sleep_ms(if idle_retries > 5 { 1_000 } else { 100 });
    }
}

/// 첫 바인딩 성공 뒤 한 번만 비분리(detached) 워커를 띄운다.
pub fn start_worker(context: &'static CoreCtx) {
    if WORKER.compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire).is_err() {
        return;
    }
    let mut thread: c_long = 0;
    // SAFETY: the worker only reads this immutable process-lifetime context.
    unsafe {
        if sys::pthread_create(&mut thread, ptr::null(), worker, ptr::from_ref(context).cast_mut().cast()) == 0 {
            sys::pthread_detach(thread);
        } else {
            WORKER.store(0, Ordering::Release);
        }
    }
}
