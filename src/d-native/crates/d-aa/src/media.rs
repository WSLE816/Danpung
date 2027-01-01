// SPDX-License-Identifier: GPL-3.0-or-later
#![cfg_attr(not(any(target_os = "android", test)), allow(dead_code))]
//! AA playback follows a phone opt-in and a fresh, independent OEM parked
//! sample. The media threads never call Binder, log, allocate, or wait on
//! another thread. Contention discards measurements, not a control decision.
use clock::{Counters, Sync};
use core::{
    cell::UnsafeCell,
    sync::atomic::{AtomicBool, AtomicU32, AtomicU8, Ordering},
};
use d_kitkat_rt::containers::StaticSlot;
use wire::{Options, FOCUS, OPTIONS, START};
#[cfg(target_os = "android")]
pub(crate) mod arm;
mod clock;
#[cfg(test)]
mod tests;
#[cfg(any(target_os = "android", test))]
mod timing;
mod wire;
mod voice;

const VIDEO: u8 = 1;
const PCM: u8 = 4;
const AAC: u8 = 20;
const STOP: u16 = 0x8002;
const SETUP: u16 = 0x8000;

#[derive(Default)]
struct Stream {
    id: Option<u32>,
    service: u8,
    invalid: bool,
    options: Options,
}
struct State {
    generation: u32,
    media: Stream,
    video: Stream,
    sync: Sync,
    track: usize,
    count: Counters,
    invalid: i32,
    options: i32,
    starts: i32,
    focused: u8,
    important_at: i64,
    status: i32,
    guard: i64,
    requested: i64,
    focus_seq: i32,
    so: bool,
    high: bool,
    focus_pending: bool,
    focus_bad: bool,
    report_at: i64,
    old_active: bool,
}
impl State {
    fn acquire(slot: &mut StaticSlot<Self>, generation: u32) -> Option<&mut Self> {
        if slot.as_ref().is_none_or(|s| s.generation != generation) {
            slot.initialize(|| {
                let mut state = Self::new();
                state.generation = generation;
                state
            });
        }
        slot.as_mut()
    }

    const fn new() -> Self {
        const EMPTY: Stream = Stream {
            id: None,
            service: 0,
            invalid: false,
            options: Options {
                limit: 0,
                sync: false,
                tolerance: 0,
                period: 0,
                audio_max: 0,
                video_max: 0,
                weight: 0,
                offset: 0,
                stats: false,
                stats_period: 0,
                timing: None,
                min: 0,
                max: 0,
            },
        };
        Self {
            generation: 0,
            media: EMPTY,
            video: EMPTY,
            sync: Sync::new(),
            track: 0,
            count: Counters::new(),
            invalid: 0,
            options: 0,
            starts: 0,
            focused: 0,
            important_at: -1,
            status: -1,
            guard: -1,
            requested: -1,
            focus_seq: 0,
            so: false,
            high: false,
            focus_pending: false,
            focus_bad: false,
            report_at: -1,
            old_active: false,
        }
    }
    fn active(&self, now: i64) -> bool {
        self.high
            && self.so
            && self.guard >= 0
            && (0..=1250).contains(&now.saturating_sub(self.guard))
            && self.media.options.sync
            && self.media.id.is_some()
            && self.video.id.is_some()
            && !self.video.invalid
            && self.video.options.timing != Some(false)
            && !self.focus_bad
            && self.focused != 2
            && (self.important_at < 0 || now.saturating_sub(self.important_at) > 1500)
    }
    fn event(&mut self, service: u8, kind: u16, buf: &[u8], now: i64) {
        if kind == FOCUS && service == VIDEO {
            let Some(focus) = wire::focus(buf).filter(|_| now >= 0) else {
                self.invalid = self.invalid.saturating_add(1);
                self.focus_pending = false;
                self.focus_bad = true;
                self.sync.clear();
                return;
            };
            self.focus_seq = self.focus_seq.saturating_add(1);
            // Phones repeat PROJECTED about once a second. Restarting the
            // 1.5 s transition hold each time would permanently block pacing
            // and wake unrelated requests. NATIVE can veto a new request.
            if !self.focus_bad && self.important_at >= 0 && self.focused == focus && focus != 2 {
                return;
            }
            self.focus_bad = false;
            self.focus_pending = true;
            self.focused = focus;
            self.important_at = now;
            self.sync.clear();
            return;
        }
        if !matches!(service, VIDEO | PCM | AAC) || !matches!(kind, SETUP | START | STOP | OPTIONS)
        {
            return;
        }
        let selected = if service == VIDEO {
            &mut self.video
        } else {
            &mut self.media
        };
        if matches!(kind, STOP | SETUP) {
            if selected.service == service {
                *selected = Stream::default();
                self.sync.clear();
            }
            return;
        }
        if kind == OPTIONS && selected.id.is_some() && selected.service != service {
            return;
        }
        let Some((session, options)) = wire::parse(kind, buf) else {
            self.sync.clear();
            self.invalid = self.invalid.saturating_add(1);
            if kind == START {
                selected.id = None;
            }
            selected.invalid = true;
            selected.options = Options::default();
            return;
        };
        if kind == START {
            self.starts = self.starts.saturating_add(1);
            selected.id = session;
        } else {
            self.options = self.options.saturating_add(1);
            // A duplicate control message is not a new playback timeline.
            if !selected.invalid && selected.service == service && selected.options == options {
                return;
            }
        }
        self.sync.clear();
        selected.invalid = false;
        selected.options = options;
        selected.service = service;
    }

    #[cfg(test)]
    fn audio(&mut self, owner: usize, pts: i64, now: i64, lag: i32) {
        self.audio_at(owner,pts,now,lag,None);
    }

    fn audio_at(&mut self, owner: usize, pts: i64, now: i64, lag: i32, fill: Option<clock::Fill>) {
        if self.track != owner {
            self.track = owner;
            self.sync.clear();
        }
        self.sync
            .observe(pts, now, lag, fill, &self.media.options, &mut self.count);
    }

    // All six vehicle and window checks must be affirmative.
    fn reason(words: &[i32]) -> Option<i32> {
        let view = words.get(5).copied()?;
        let [speed, park, regulation, screen, front, ..] = words else {
            return None;
        };
        Some(match (*speed, *park, *regulation, *screen) {
            _ if view != 0 => 5, // paused or replaced Activity, obscured SurfaceView, camera or phone call
            (_, _, _, flags) if flags != 65 || *front != 1 => 1, // inactive, unknown, camera, call or shutdown
            (_, _, v, _) if v != 0 => 2,                         // OEM regulation active or unknown
            (v, _, _, _) if v != 0 => 3,                         // moving or unavailable
            (_, v, _, _) if v != 1 => 4,                         // P must be affirmative
            _ => 0,
        })
    }
    fn withdraw(&mut self, reason: i32) {
        self.status = reason;
        self.guard = -1;
        self.requested = -1;
        self.sync.invalidate_timing();
    }
    fn authority(&mut self, stamp: i32, words: &mut [i32], now: i64) -> Option<i32> {
        if stamp as u32 != self.generation {
            return None;
        }
        let was = self.active(now);
        self.status = Self::reason(words)?;
        self.guard = if self.status == 0 && now >= 0 {
            now
        } else {
            -1
        };
        if !was || !self.active(now) {
            // A brief veto can interrupt the same decoder queue. Invalidate
            // every wait and mapping. Keep its spent budget as a limit only.
            self.sync.invalidate_timing();
        }
        self.snapshot(words, now)
    }

    // High bits specify the next delay. Low bits request a vehicle sample,
    // deliver a one-shot focus notification, or emit an aggregate record.
    fn poll(&mut self, out: &mut [i32], now: i64) -> Option<i32> {
        self.snapshot(out, now)?;
        let mut plan = 250 << 8;
        if self.media.options.sync
            && self.media.id.is_some()
            && self.video.id.is_some()
            && self.high
        {
            plan |= 1;
        }
        // Java carries the original poll timestamp across the OEM
        // reads. It can redeem that sample only once in this session.
        self.requested = if plan & 1 != 0 { now } else { -1 };
        let edge = core::mem::take(&mut self.focus_pending);
        if edge {
            // A late Binder read must not wake a newer entry request.
            // Consume even an expired edge, so a rollback cannot revive it.
            if self.high
                && self.important_at >= 0
                && (0..=1500).contains(&now.saturating_sub(self.important_at))
            {
                plan |= i32::from(self.focused) << 1;
            }
        }
        let active = self.active(now);
        if edge
            || self.report_at < 0
            || self.old_active != active
            || now.saturating_sub(self.report_at) >= if active { 5000 } else { 30000 }
        {
            self.report_at = now;
            self.old_active = active;
            plan |= 8;
        }
        Some(plan)
    }

    fn snapshot(&self, out: &mut [i32], now: i64) -> Option<i32> {
        let c = &self.count;
        let values = [
            self.generation as i32,
            i32::from(self.high),
            i32::from(self.media.service),
            i32::from(self.media.options.sync),
            self.media.options.limit,
            i32::from(self.video.options.timing == Some(true)),
            self.video.options.min,
            self.video.options.max,
            i32::from(self.active(now)),
            self.status,
            self.starts,
            self.options,
            self.invalid,
            c.audio,
            c.video,
            c.paired,
            c.paced,
            c.missing,
            // Preserve v2's range. aabuf records the wider signed error.
            c.error.clamp(-500,500),
            c.latency,
            c.wait,
            i32::from(self.focused),
            self.focus_seq,
            i32::from(self.so),
        ];
        out.get_mut(..values.len())?.copy_from_slice(&values);
        if let Some(dst) = out.get_mut(24..32) {
            dst.copy_from_slice(&[
                c.elapsed,
                c.completed,
                c.aborted,
                c.samples,
                c.input,
                c.output,
                c.late,
                c.limited,
            ]);
        }
        if let Some(dst) = out.get_mut(32..48) {
            let [lead, cold, warm, fail] = voice::STATS.values();
            dst.copy_from_slice(&[
                lead,
                cold,
                warm,
                fail,
                c.depth,
                c.over,
                c.bad_lag,
                c.reset,
                c.gap,
                c.skew,
                c.starts,
                c.primed,
                c.cancelled,
                c.ahead,
                c.spent,
                c.max_hold,
            ]);
        }
        Some(1)
    }
}

struct Cell {
    locked: AtomicBool,
    epoch: AtomicU32,
    veto: AtomicU32,
    state: UnsafeCell<StaticSlot<State>>,
}
// SAFETY: Only the successful acquire in with() grants access to state, and
// the closure cannot return a borrow. No outside function receives a reference.
unsafe impl core::marker::Sync for Cell {}
static CELL: Cell = Cell {
    locked: AtomicBool::new(false),
    epoch: AtomicU32::new(0),
    veto: AtomicU32::new(0),
    state: UnsafeCell::new(StaticSlot::Empty),
};
// The receiver fast path reads this one byte before touching any player,
// sink or buffer. A true hint never authorizes a wait on its own; frame()
// validates the live epoch, phone request and parking lease again.
pub(super) struct Hints(pub(super) AtomicU8);
pub(super) static ACTIVE: Hints = Hints(AtomicU8::new(0));

impl Hints {
    // Bit 0 is reserved for parked A/V sync. Bits 1 and 2 independently
    // select the PCM and AAC navigation adapters, even while moving.
    fn store(&self, active: bool, order: Ordering) {
        if active {
            self.0.fetch_or(1, order);
        } else {
            self.0.fetch_and(!1, order);
        }
    }
    fn load(&self, order: Ordering) -> bool {
        self.0.load(order) & 1 != 0
    }
    fn voice(&self, channel: u32, armed: bool) {
        let flag = voice::bit(channel);
        if armed {
            self.0.fetch_or(flag, Ordering::Release);
        } else {
            self.0.fetch_and(!flag, Ordering::Release);
        }
    }
    fn reset(&self) {
        self.0.store(0, Ordering::Release);
        voice::STATS.clear();
    }
}

impl Cell {
    // A negative vehicle sample or a hidden Activity cannot be dropped
    // on contention. Interrupt an ongoing release first. Whoever next
    // holds the lock erases the clock, preserving the negotiated streams.
    fn revoke(&self, reason: i32) {
        self.veto.store(reason as u32, Ordering::Release);
        ACTIVE.store(false, Ordering::Release);
        #[cfg(target_os = "android")]
        arm::interrupt();
    }
    fn consume_veto(&self, state: &mut State) {
        if self.veto.load(Ordering::Acquire) != 0 {
            state.withdraw(self.veto.swap(0, Ordering::AcqRel) as i32);
            ACTIVE.store(false, Ordering::Release);
        }
    }
    fn with<T>(&self, control: bool, f: impl FnOnce(&mut State) -> T) -> Option<T> {
        // Only control edges may retry this very short critical section.
        // No sleeping or OEM calls under this lock, no retry on the frame path.
        let claim = || {
            self.locked
                .compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed)
                .is_ok()
        };
        if !claim()
            && (!control
                || !(0..32).any(|_| {
                    core::hint::spin_loop();
                    claim()
                }))
        {
            if control {
                self.epoch.fetch_add(1, Ordering::AcqRel);
                ACTIVE.store(false, Ordering::Release);
            }
            return None;
        }
        // SAFETY: This is the sole successful accessor until the release below.
        let slot = unsafe { &mut *self.state.get() };
        let generation = self.epoch.load(Ordering::Acquire);
        let Some(state) = State::acquire(slot, generation) else {
            self.locked.store(false, Ordering::Release);
            return None;
        };
        self.consume_veto(state);
        let result = f(state);
        self.consume_veto(state);
        self.locked.store(false, Ordering::Release);
        (generation == self.epoch.load(Ordering::Acquire)).then_some(result)
    }
}

// The poll ticket is stamped before the first Binder read. Long or
// interrupted calls must never renew the grant retroactively.
fn collect_view(words: &mut [i32], requested: i64, sampled: Option<i64>) -> Option<i32> {
    let [_, _, _, live, _, view, raw @ ..] = words else { return None };
    let flags = raw.get(..14).and_then(d_common::aa_view::display_pair);
    *live = if *live == 1 { flags.unwrap_or(-1) } else { -1 };
    if *view == 0 {
        *view = raw.get(14..26).and_then(crate::control::receipts::gate).unwrap_or(6);
    }
    if !sampled.is_some_and(|t| (0..=1250).contains(&t.saturating_sub(requested))) {
        *view = 6;
    }
    State::reason(words)
}

pub(crate) fn bridge(op: i32, words: &mut [i32], stamp: i64, now: i64) -> Option<i32> {
    if op == 230 {
        CELL.revoke(1);
        return CELL.with(false, |_| 1);
    }
    if op == 217 {
        ACTIVE.store(false, Ordering::Release);
        #[cfg(target_os = "android")]
        arm::interrupt();
    }
    if !matches!(op, 215..=217) || !matches!(words.len(), 24 | 32 | 48) || now < 0 {
        return None;
    }
    if op == 217 {
        // A skipped OEM stop can be followed by a replacement GalReceiver
        // without an intervening Activity pause. Retire the whole ticket
        // (including unobserved focus changes) after its final snapshot.
        let before = CELL.epoch.load(Ordering::Acquire);
        let last = CELL.with(true, |s| {
            if s.generation != before {
                return None;
            }
            s.snapshot(words, now)
        });
        let _ = CELL.epoch.compare_exchange(
            before,
            before.wrapping_add(1),
            Ordering::AcqRel,
            Ordering::Acquire,
        );
        ACTIVE.reset();
        return last?;
    }
    if op == 216 && stamp == i64::from(CELL.epoch.load(Ordering::Acquire)) {
        // One receipt contains the whole vehicle/window sample. Never trust a
        // mask left by an earlier poll or accept a partially filled record.
        #[cfg(target_os="android")]
        let sampled = d_projection_ipc::local::now_ms();
        #[cfg(not(target_os="android"))]
        let sampled = Some(now);
        let reason = collect_view(words, now, sampled)?;
        if reason > 0 {
            CELL.revoke(reason);
            return CELL.with(false, |s| {
                if i64::from(s.generation) != stamp {
                    return None;
                }
                s.snapshot(words, now)
            })?;
        }
    }
    CELL.with(false, |state| match op {
        215 => state.poll(words, now),
        216 if stamp >= 0 && stamp <= i64::from(i32::MAX) && state.requested == now => {
            if i64::from(state.generation) != stamp {
                return None;
            }
            state.requested = -1;
            let result = state.authority(stamp as i32, words, now)?;
            ACTIVE.store(state.active(now), Ordering::Release);
            Some(result)
        }
        _ => None,
    })?
}
