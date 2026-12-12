// SPDX-License-Identifier: GPL-3.0-or-later
//! 세션 하나의 외관 명령 확인·재시도. 호출자가 단일 소비자에서 진행한다.

use crate::policy::{Mode, Policy};

pub const WHY_POLICY: u8 = 1;
pub const WHY_NIGHT: u8 = 2;
pub const WHY_RESYNC: u8 = 3;
pub const WHY_RELEASE_OR_RETRY: u8 = 4;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Published {
    policy: Option<u8>,
    night: i8,
    setting: u8,
}

impl Published {
    pub fn packed(self) -> u32 {
        (u32::from(self.policy.unwrap_or(3)) << 3) | ((self.night as u32) << 2) | u32::from(self.setting)
    }

    pub fn unpack(packed: u32) -> Self {
        let tag = (packed >> 3) as u8;
        Self { policy: (tag < 3).then_some(tag), night: ((packed >> 2) & 1) as i8, setting: (packed & 3) as u8 }
    }
}

fn code(word: &[u8]) -> Option<u8> {
    match word { b"0" => Some(0), b"1" => Some(1), b"2" => Some(2), _ => None }
}

/// DiPO가 같은 프로세스에서 게시한 최종 주야간과 폰에 보낼 설정이다.
pub fn published(row: &[u8], pid: u32) -> Option<Published> {
    let mut words = row.strip_suffix(b"\n")?.split(|&b| b == b' ');
    let version = words.next()?;
    let owner = words.next()?;
    if owner.is_empty() || owner.len() > 7 || owner.starts_with(b"0") { return None; }
    let owner = owner.iter().try_fold(0u32, |n, b| {
        b.is_ascii_digit().then(|| n.wrapping_mul(10).wrapping_add(u32::from(b.wrapping_sub(b'0'))))
    })?;
    if owner != pid { return None; }
    let night = match words.next()? { b"0" => 0, b"1" => 1, _ => return None };
    let (setting, policy) = match version {
        b"1" => (1, None),
        b"2" => (code(words.next()?)?, None),
        b"3" => (code(words.next()?)?, Some(code(words.next()?)?)),
        _ => return None,
    };
    if matches!((policy, night), (Some(1), 1) | (Some(2), 0)) { return None; }
    words.next().is_none().then_some(Published { policy, night, setting })
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct CarNightTracker {
    raw: i8,
    raced: i8,
    last_policy: u8,
}

impl Default for CarNightTracker {
    fn default() -> Self {
        Self::new()
    }
}

impl CarNightTracker {
    pub const fn new() -> Self {
        Self { raw: -1, raced: -1, last_policy: 0 }
    }

    pub const fn current(&self) -> i8 {
        self.raw
    }

    /// Updates cached car night on policy transitions.
    /// Leaving forced light/dark for auto invalidates any pre-forced `raw_car_night` cache,
    /// adopting an opposite-polarity `SetNightMode` callback if it raced ahead of DCP2.
    pub fn on_policy(&mut self, policy: Option<Policy>) {
        let next = policy.map_or(0, |p| p.appearance_policy());
        if next == self.last_policy {
            return;
        }
        if matches!(self.last_policy, 1 | 2) && next == 0 {
            self.raw = self.raced;
            self.raced = -1;
        } else if matches!(next, 1 | 2) {
            self.raced = -1;
        }
        self.last_policy = next;
    }

    /// Records a `SetNightMode` callback. While forced light(0)/dark(1) is active in DCP2,
    /// matching values are forced replacements and do not clobber `raw_car_night`; an opposite
    /// polarity proves Java already left forced mode ahead of DCP2, so stash it in `raced`.
    pub fn on_night_callback(&mut self, policy: Option<Policy>, night: i8) {
        if !(night == 0 || night == 1) {
            return;
        }
        self.on_policy(policy);
        match policy.map(|p| p.appearance_policy()) {
            Some(1) => self.raced = if night == 1 { night } else { -1 },
            Some(2) => self.raced = if night == 0 { night } else { -1 },
            _ => {
                self.raw = night;
                self.raced = -1;
            }
        }
    }
}

#[derive(Clone, Copy, Default)]
pub struct WireSource {
    last: Option<Published>,
    legacy_policy: u8,
    /// `last` was adopted while auto followed the car (S1/S2 with `FLAG_SYNC_MAIN_MAP`).
    followed: bool,
    /// Last explicit DCP2 bench override (`None` when unset).
    bench_override: Option<u8>,
    /// Stale file row invalidated when DCP2 cleared a previously active bench override.
    cleared_bench_row: Option<Published>,
}

impl WireSource {
    pub const fn new() -> Self {
        Self {
            last: None,
            legacy_policy: 0,
            followed: false,
            bench_override: None,
            cleared_bench_row: None,
        }
    }

    pub fn resolve(&mut self, policy: &Policy, car_night: i8, row: Option<Published>) -> (i8, u8) {
        let pol = policy.appearance_policy();
        let bench = policy.bench_wire_override();
        let default_setting = policy.default_wire_setting();
        if self.bench_override.is_some()
            && bench.is_none()
            && self.last.is_some_and(|r| r.setting != default_setting)
        {
            self.cleared_bench_row = self.last;
            self.last = None;
        }
        self.bench_override = bench;

        if self.cleared_bench_row.is_some() && row != self.cleared_bench_row {
            self.cleared_bench_row = None;
        }
        let effective_row = row.filter(|r| Some(*r) != self.cleared_bench_row);

        if let Some(r) = effective_row {
            // Once a policy-tagged writer has published, a delayed legacy record cannot displace it.
            if self.last != effective_row
                && (r.policy.is_some() || !self.last.is_some_and(|v| v.policy.is_some()))
            {
                self.last = effective_row;
                self.legacy_policy = pol;
                self.followed = policy.follows_car_appearance();
            }
        }
        // S1/S2 -> S0 with auto: the Automatic row of the climate session is stale until DiPO republishes USER
        // (or removes the row). The tag alone still matches, so drop its setting and hand the phone back to USER.
        let stale_auto = self.followed
            && pol == 0
            && !policy.follows_car_appearance()
            && self.last.is_some_and(|r| r.policy == Some(0) && r.setting == 0);
        if stale_auto {
            let night = self.last.map(|r| (r.night, default_setting));
            if effective_row.is_none() {
                self.last = None;
            }
            return policy.wire_appearance(car_night, night, None);
        }
        // Policy-tagged (v3) appearance files are removed by DiPO when the vehicle sensor is unknown after
        // clearing a bench override. Drop any cached non-default v3 setting once the file is gone and DCP2
        // carries no bench override so stale bench=0 never leaks into /info or uiSync resync tickets.
        if effective_row.is_none()
            && bench.is_none()
            && self.last.is_some_and(|r| r.policy.is_some() && r.setting != default_setting)
        {
            self.last = None;
        }
        let matched = self.last.filter(|r| match r.policy {
            Some(tag) => tag == pol,
            // Preserve a legacy bench override (setting != USER(1)) across a missing row. An unchanged legacy
            // default belongs to the policy under which it was first observed.
            None if pol == 0 => self.legacy_policy == 0,
            None => self.legacy_policy == pol || r.setting != 1,
        });
        let live = matched
            .filter(|r| Some(*r) == effective_row)
            .map(|r| (r.night, bench.unwrap_or(r.setting)));
        let previous = bench.or_else(|| matched.map(|r| r.setting));
        policy.wire_appearance(car_night, live, previous)
    }
}

#[derive(Clone, Copy, Default)]
struct Target {
    ticket: u32,
    wait: u8,
    attempts: u8,
    why: u8,
    confirmed: bool,
    unsupported: bool,
}

/// 한 세션에서 발급한 티켓은 해당 세션의 응답에만 사용한다.
#[derive(Default)]
pub struct Appearance {
    targets: [Target; 4],
    desired: Option<(u8, u8)>,
    active: u8,
    forced: bool,
    release_targets: u8,
    release_night: Option<u8>,
    serial: u32,
    first_serial: u32,
    resynced: bool,
    pending_why: u8,
}

impl Target {
    const NEW: Self = Self {
        ticket: 0,
        wait: 0,
        attempts: 0,
        why: 0,
        confirmed: false,
        unsupported: false,
    };
}

impl Appearance {
    /// 정적 세션 표의 빈 항목. Default와 같다.
    pub const fn new() -> Self {
        Self {
            targets: [Target::NEW; 4],
            desired: None,
            active: 0,
            forced: false,
            release_targets: 0,
            release_night: None,
            serial: 0,
            first_serial: 0,
            resynced: false,
            pending_why: 0,
        }
    }

    pub fn next_session(&self) -> Self {
        Self { first_serial: self.serial, serial: self.serial, ..Self::new() }
    }

    /// 강제를 푼 주 화면은 USER 설정의 응답을 받은 뒤 순정 제어로 돌려준다.
    pub fn configure_policy(&mut self, policy: Option<&Policy>, mode: Mode, wireless: bool, night: i8, setting: u8) {
        let allowed = policy.filter(|p| mode != Mode::S0 || p.allows_s0_appearance(wireless));
        let active = allowed.map_or(0, |p| p.appearance_active_mask(mode));
        let prev_release = self.release_targets;
        let previous = if self.forced { self.active } else { prev_release };
        // Pinned light/dark and auto following the car in S1/S2 manage targets; releasing hands the main screens back.
        let forced = allowed.is_some_and(|p| p.manages_appearance(mode));
        self.release_targets = match (policy, allowed) {
            (_, Some(_)) if !forced => previous & 0x03 & !active,
            // A latch lowered below the policy mode (revoke) admits nothing, but the main screens a managed S1/S2
            // left active still go back to USER once. STANDARD_GUARD stays silent as before.
            (Some(p), None) if !p.standard_guarded() => previous & 0x03,
            _ => 0,
        };
        let newly_released = self.release_targets & !prev_release;
        if (allowed.is_none() && self.release_targets == 0) || night >= 0 || forced {
            self.release_night = None;
        } else if self.forced {
            // USER can be restored before the first car sensor event. Keep the current display
            // mode on that command; a later vehicle reading supplies its own mode.
            self.release_night = self.desired.map(|(n, _)| n);
        }
        self.forced = forced;
        let resolved_mode = self.release_night.map_or(night, |n| n as i8);
        // A release completes only on a USER(1) answer: never send it with a stale Automatic(0) or Always(2).
        let resolved_setting = if self.release_targets != 0 { 1 } else { setting };
        let why = if self.release_targets != 0 {
            WHY_RELEASE_OR_RETRY
        } else if let Some((prev_night, prev_setting)) = self.desired {
            if resolved_mode >= 0 && resolved_mode as u8 != prev_night && resolved_setting == prev_setting {
                WHY_NIGHT
            } else {
                WHY_POLICY
            }
        } else {
            WHY_POLICY
        };
        self.pending_why = why;
        self.configure_inner(active | self.release_targets, resolved_mode, resolved_setting, newly_released);
    }

    /// night는 0·1, setting은 폰에 전송할 appearanceSetting 0..2이다.
    pub fn configure(&mut self, active_mask: u8, night: i8, setting: u8) {
        self.configure_inner(active_mask, night, setting, 0);
    }

    fn configure_inner(&mut self, active_mask: u8, night: i8, setting: u8, force_reset_mask: u8) {
        let active = active_mask & 0x0f;
        let desired = match (night, setting) {
            (0..=1, 0..=2) => Some((night as u8, setting)),
            _ => None,
        };
        let why = if self.pending_why != 0 {
            let w = self.pending_why;
            self.pending_why = 0;
            w
        } else if let (Some((pn, ps)), Some((nn, ns))) = (self.desired, desired) {
            if pn != nn && ps == ns { WHY_NIGHT } else { WHY_POLICY }
        } else {
            WHY_POLICY
        };
        for (i, target) in self.targets.iter_mut().enumerate() {
            // Every target newly entering S0 release gets a fresh ticket and retry budget (attempts=0)
            // even if S1/S2 previously exhausted 3 retries, isolating delayed pre-release replies.
            let forced_reset = force_reset_mask & (1 << i) != 0;
            if desired != self.desired
                || (active ^ self.active) & (1 << i) != 0
                || forced_reset
            {
                *target = Target {
                    unsupported: target.unsupported,
                    why,
                    ..Target::default()
                };
            }
        }
        self.active = active;
        self.desired = desired;
    }

    /// 협상된 uiSync가 없으면 일반 데이터 스트림의 첫 개통을 사용한다.
    pub fn stream_opened(&mut self, lane: u8, negotiated_ui_sync: bool) {
        if self.active == 0 || self.resynced || lane != if negotiated_ui_sync { 3 } else { 0 } {
            return;
        }
        self.resynced = true;
        for (i, target) in self.targets.iter_mut().enumerate() {
            if self.active & (1 << i) != 0 && !target.unsupported {
                *target = Target {
                    wait: target.wait.max(2),
                    why: WHY_RESYNC,
                    ..Target::default()
                };
            }
        }
    }

    fn issue_target(serial: &mut u32, index: usize, target: &mut Target, night: u8, setting: u8) -> u32 {
        if *serial >= u32::MAX >> 6 {
            return 0;
        }
        if target.attempts >= 1 {
            target.why = WHY_RELEASE_OR_RETRY;
        } else if target.why == 0 {
            target.why = WHY_POLICY;
        }
        *serial = serial.wrapping_add(1);
        let ticket = (*serial << 5) | (u32::from(setting) << 3) | (u32::from(night) << 2) | index as u32;
        target.ticket = ticket;
        target.attempts = target.attempts.saturating_add(1);
        target.wait = 4;
        ticket
    }

    /// 0인 항목은 송신할 명령이 없다. 비활성 화면에서는 재시도 예산도 소모하지 않는다.
    pub fn tick(&mut self, main_screen_active: bool) -> [u32; 4] {
        let mut tickets = [0; 4];
        let Some((night, setting)) = self.desired else {
            return tickets;
        };
        if !main_screen_active {
            return tickets;
        }
        for (i, (ticket, target)) in tickets.iter_mut().zip(&mut self.targets).enumerate() {
            if self.active & (1 << i) == 0
                || target.confirmed
                || target.unsupported
                || target.attempts >= 3
            {
                continue;
            }
            target.wait = target.wait.saturating_sub(1);
            if target.wait != 0 {
                continue;
            }
            *ticket = Self::issue_target(&mut self.serial, i, target, night, setting);
        }
        tickets
    }

    /// 큐에 들어간 뒤 바뀐 설정·타깃·수명을 실제 실행 직전에 다시 확인한다.
    pub fn dispatch(&mut self, queued: [u32; 4], foreground: bool) -> [u32; 4] {
        if !foreground || self.desired.is_none() {
            for (target, ticket) in self.targets.iter_mut().zip(queued) {
                if ticket != 0 && ticket == target.ticket {
                    target.attempts = target.attempts.saturating_sub(1);
                    target.ticket = 0;
                    target.wait = 0;
                }
            }
            return [0; 4];
        }
        let Some((night, setting)) = self.desired else {
            return [0; 4];
        };
        if queued.iter().any(|&ticket| ticket != 0 &&
            self.desired != Some((((ticket >> 2) & 1) as u8, ((ticket >> 3) & 3) as u8))) {
            return self.tick(true);
        }
        let mut out = queued;
        for (i, (ticket, target)) in out.iter_mut().zip(&mut self.targets).enumerate() {
            if self.active & (1 << i) == 0 || target.confirmed || target.unsupported {
                *ticket = 0;
            } else if *ticket != 0 && target.ticket == 0 && self.release_targets & (1 << i) != 0 && target.wait == 0 {
                // Target newly entered S0 release with the same (night, setting) while queued: issue a fresh
                // release ticket immediately so pre-release replies cannot satisfy the release.
                *ticket = Self::issue_target(&mut self.serial, i, target, night, setting);
            } else if *ticket != target.ticket {
                *ticket = 0;
            }
        }
        out
    }

    pub fn complete(&mut self, ticket: u32, status: i32, http: u32) -> Option<i32> {
        self.complete_with_why(ticket, status, http).map(|(st, _)| st)
    }

    pub fn complete_with_why(&mut self, ticket: u32, status: i32, http: u32) -> Option<(i32, u8)> {
        let serial = ticket >> 5;
        let index = (ticket & 3) as usize;
        if serial <= self.first_serial || serial > self.serial || self.active & (1 << index) == 0 {
            return None;
        }
        let target = self.targets.get_mut(index)?;
        let permanent = status == -6735
            || http == 501
            || ((400..500).contains(&http) && !matches!(http, 408 | 409 | 421 | 425 | 429));
        let success = status == 0 && (200..300).contains(&http);
        let current = target.ticket == ticket;
        let why = target.why.clamp(WHY_POLICY, WHY_RELEASE_OR_RETRY);
        if permanent {
            target.unsupported = true;
        } else if target.ticket == ticket {
            target.confirmed = success;
            target.wait = 0;
            if success && self.release_targets & (1 << index) != 0 && (ticket >> 3) & 3 == 1 {
                self.active &= !(1 << index);
                self.release_targets &= !(1 << index);
            }
        } else if success {
            let applied = (((ticket >> 2) & 1) as u8, ((ticket >> 3) & 3) as u8);
            if self.desired != Some(applied) {
                target.confirmed = false;
            }
        }
        current.then_some((
            if permanent { -6735 } else if status == 0 && !success { -6709 } else { status },
            why,
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queued_work_uses_latest_mode_and_abandoned_ticks_preserve_budget() {
        let mut a = Appearance::new();
        a.configure(13, 1, 1);
        let dark = a.tick(true);
        a.configure(13, 0, 1);
        let light = a.dispatch(dark, true);
        for target in [0, 2, 3] {
            assert!(light[target] != 0 && light[target] != dark[target]);
            assert_eq!((light[target] >> 2) & 1, 0);
        }
        a.configure(1, 1, 2);
        for _ in 0..8 {
            let pending = a.tick(true);
            assert_ne!(pending[0], 0);
            assert_eq!(a.dispatch(pending, false), [0; 4]);
        }
        let pending = a.tick(true);
        a.configure(0, 1, 2);
        assert_eq!(a.dispatch(pending, true), [0; 4]);
    }

    #[test]
    fn retired_ticket_and_foreign_owner_cannot_change_the_new_session() {
        assert_eq!(published(b"2 123 1 0\n", 123), Some(Published { policy: None, night: 1, setting: 0 }));
        assert_eq!(published(b"1 123 0\n", 123), Some(Published { policy: None, night: 0, setting: 1 }));
        let tagged = published(b"3 123 1 2 2\n", 123).unwrap();
        assert_eq!(Published::unpack(tagged.packed()), tagged);
        assert_eq!(published(b"3 123 0 2 2\n", 123), None);
        assert_eq!(published(b"2 123 0 2\n", 122), None);
        let mut old = Appearance::new();
        old.configure(1, 1, 1);
        let [old_id, ..] = old.tick(true);
        let mut new = old.next_session();
        new.configure(1, 1, 1);
        let [new_id, ..] = new.tick(true);
        assert!(new_id > old_id && old_id != 0);
        new.complete(old_id, -6735, 501);
        assert!(!new.targets[0].unsupported);
    }

    #[test]
    fn quiet_background_and_one_resync_with_permanent_target_isolation() {
        let mut engine = Appearance::default();
        engine.configure(13, 0, 1);
        let [center, stock, cluster, map] = engine.tick(true);
        assert_eq!(stock, 0);
        assert!(center != 0 && cluster != 0 && map != 0);
        for (ticket, http) in [(center, 200), (cluster, 405), (map, 204)] {
            engine.complete(ticket, 0, http);
        }
        engine.stream_opened(0, true);
        assert_eq!(engine.tick(true), [0; 4]);
        engine.stream_opened(3, true);
        for _ in 0..240 {
            assert_eq!(engine.tick(false), [0; 4]);
            engine.stream_opened(3, true);
        }
        assert_eq!(engine.tick(true), [0; 4]);
        let [a, b, c, d] = engine.tick(true);
        assert!(a != 0 && d != 0);
        assert_eq!((b, c), (0, 0));
        engine.complete(a, 0, 200);
        engine.complete(d, 0, 200);
        for _ in 0..20 {
            engine.stream_opened(3, true);
            assert_eq!(engine.tick(true), [0; 4]);
        }
    }

    #[test]
    fn transient_failures_bounded_and_late_permanent_result_quarantines() {
        for status in [0, 408, 429, 500] {
            let mut engine = Appearance::default();
            engine.configure(1, 1, 1);
            for _ in 0..3 {
                let [a, b, c, d] = engine.tick(true);
                assert!(a != 0);
                assert_eq!((b, c, d), (0, 0, 0));
                engine.complete(a, 0, status);
            }
            assert_eq!(engine.tick(true), [0; 4]);
        }
        for (status, http) in [(-6735, 200), (0, 403), (0, 405), (0, 501)] {
            let mut engine = Appearance::default();
            engine.configure(1, 0, 1);
            let [old, ..] = engine.tick(true);
            engine.stream_opened(0, false);
            engine.configure(1, 1, 1);
            engine.complete(old, status, http);
            assert_eq!(engine.tick(true), [0; 4]);
        }
    }

    #[test]
    fn manual_light_and_dark_sync_main_map_in_s1_and_s2() {
        // S1 with MainMap sync (0x03): issues tickets for target 0 (Main UI) and target 1 (MainMap).
        let mut s1 = Appearance::new();
        s1.configure(0x03, 1, 2);
        let [main_ui, main_map, cluster_ui, cluster_map] = s1.tick(true);
        assert!(main_ui != 0 && main_map != 0);
        assert_eq!((cluster_ui, cluster_map), (0, 0));
        assert_eq!(main_ui & 3, 0);
        assert_eq!(main_map & 3, 1);
        assert_eq!((main_map >> 2) & 1, 1);
        assert_eq!((main_map >> 3) & 3, 2);
        s1.complete(main_ui, 0, 200);
        s1.complete(main_map, 0, 200);
        assert_eq!(s1.tick(true), [0; 4]);

        // S2 with MainMap sync (0x0f): issues tickets for all 4 targets; 501 on MainMap isolates only target 1.
        let mut s2 = Appearance::new();
        s2.configure(0x0f, 0, 1);
        let [t0, t1, t2, t3] = s2.tick(true);
        assert!(t0 != 0 && t1 != 0 && t2 != 0 && t3 != 0);
        s2.complete(t0, 0, 200);
        s2.complete(t1, 0, 501);
        s2.complete(t2, 0, 200);
        s2.complete(t3, 0, 204);
        s2.stream_opened(3, true);
        assert_eq!(s2.tick(true), [0; 4]);
        let [r0, r1, r2, r3] = s2.tick(true);
        assert!(r0 != 0 && r2 != 0 && r3 != 0);
        assert_eq!(r1, 0);
    }

    #[test]
    fn auto_follows_car_day_night_on_all_s2_targets_and_releases_to_user_in_s0() {
        use crate::policy::FLAG_SYNC_MAIN_MAP;
        let policy = Policy {
            mode: Mode::S2,
            appearance_setting: 0,
            car_night: -1,
            caps_mask: 0,
            screen_width_px: 1920,
            flags: (1 << 1) | (1 << 2) | FLAG_SYNC_MAIN_MAP,
            ax1_physical_mm_w: 0,
            ax1_physical_mm_h: 0,
            ui_sync_event: 0,
            phone_ui_pref: -1,
        };
        let mut source = WireSource::new();
        let mut a = Appearance::new();
        // 0.9.7-r6 Day: the theme worker's row "3 pid 0 1 0" (auto, light, SETTING_USER=1).
        let day = published(b"3 77 0 1 0\n", 77);
        let (night, setting) = source.resolve(&policy, -1, day);
        assert_eq!((night, setting), (0, 1));
        a.configure_policy(Some(&policy), Mode::S2, true, night, setting);
        let tickets = a.tick(true);
        for (i, t) in tickets.iter().enumerate() {
            assert_ne!(*t, 0, "target {i}");
            assert_eq!((*t >> 2) & 1, 0);
            assert_eq!((*t >> 3) & 3, 1);
            assert_eq!(a.complete_with_why(*t, 0, 200), Some((0, WHY_POLICY)));
        }
        assert_eq!(a.tick(true), [0; 4]);
        // onDimChanged night: the republished row turns every target dark, still SETTING_USER (1), why=WHY_NIGHT.
        let dusk = published(b"3 77 1 1 0\n", 77);
        let (night, setting) = source.resolve(&policy, -1, dusk);
        assert_eq!((night, setting), (1, 1));
        a.configure_policy(Some(&policy), Mode::S2, true, night, setting);
        let tickets = a.tick(true);
        for t in tickets {
            assert_ne!(t, 0);
            assert_eq!(((t >> 2) & 1, (t >> 3) & 3), (1, 1));
            assert_eq!(a.complete_with_why(t, 0, 200), Some((0, WHY_NIGHT)));
        }
        // uiSync stream opened triggers resync with why=WHY_RESYNC.
        a.stream_opened(3, true);
        assert_eq!(a.tick(true), [0; 4]);
        let resync = a.tick(true);
        for t in resync {
            assert_ne!(t, 0);
            assert_eq!(a.complete_with_why(t, 0, 200), Some((0, WHY_RESYNC)));
        }
        // The climate session ends (stock S0 frame, no flag): the main screens go back to USER once (why=4).
        let mut stock = policy;
        stock.mode = Mode::S0;
        stock.flags = 0;
        let row = published(b"3 77 1 1 0\n", 77);
        let (night, setting) = source.resolve(&stock, -1, row);
        assert_eq!(setting, 1);
        a.configure_policy(Some(&stock), Mode::S0, true, night, setting);
        let [main_ui, main_map, cluster_ui, cluster_map] = a.tick(true);
        assert!(main_ui != 0 && main_map != 0);
        assert_eq!((cluster_ui, cluster_map), (0, 0));
        assert_eq!((main_ui >> 3) & 3, 1);
        assert_eq!(a.complete_with_why(main_ui, 0, 200), Some((0, WHY_RELEASE_OR_RETRY)));
        // A fresh stock S0 session with auto never sends an appearance command.
        let mut fresh = Appearance::new();
        fresh.configure_policy(Some(&stock), Mode::S0, true, 1, 1);
        assert_eq!(fresh.tick(true), [0; 4]);
    }

    #[test]
    fn retry_reports_why_release_or_retry() {
        let mut a = Appearance::new();
        a.configure(1, 1, 1);
        let [t1, ..] = a.tick(true);
        assert_eq!(a.complete_with_why(t1, 0, 500), Some((-6709, WHY_POLICY)));
        let [t2, ..] = a.tick(true);
        assert_eq!(a.complete_with_why(t2, 0, 200), Some((0, WHY_RELEASE_OR_RETRY)));
    }

    fn auto_s2_policy() -> Policy {
        Policy {
            mode: Mode::S2,
            appearance_setting: 0,
            car_night: -1,
            caps_mask: 0,
            screen_width_px: 1920,
            flags: (1 << 1) | (1 << 2) | crate::policy::FLAG_SYNC_MAIN_MAP,
            ax1_physical_mm_w: 0,
            ax1_physical_mm_h: 0,
            ui_sync_event: 0,
            phone_ui_pref: -1,
        }
    }

    /// S2 auto confirmed Automatic on all four targets; returns the engine and wire source in that state.
    fn auto_s2_confirmed(policy: &Policy) -> (WireSource, Appearance) {
        let mut source = WireSource::new();
        let mut a = Appearance::new();
        let (night, setting) = source.resolve(policy, -1, published(b"3 77 1 0 0\n", 77));
        assert_eq!((night, setting), (1, 0));
        a.configure_policy(Some(policy), Mode::S2, true, night, setting);
        for t in a.tick(true) {
            assert_ne!(t, 0);
            assert_eq!((t >> 3) & 3, 0);
            a.complete(t, 0, 200);
        }
        assert_eq!(a.tick(true), [0; 4]);
        (source, a)
    }

    #[test]
    fn auto_s2_to_s0_releases_with_user_whether_the_automatic_row_remains_or_disappears() {
        let policy = auto_s2_policy();
        let mut stock = policy;
        stock.mode = Mode::S0;
        stock.flags = 0;
        for row in [published(b"3 77 1 0 0\n", 77), None] {
            let (mut source, mut a) = auto_s2_confirmed(&policy);
            // The stale Automatic row (or none at all) must not keep setting 0 for the S0 frame.
            let (night, setting) = source.resolve(&stock, -1, row);
            assert_eq!((night, setting), (1, 1));
            a.configure_policy(Some(&stock), Mode::S0, true, night, setting);
            let [main_ui, main_map, cluster_ui, cluster_map] = a.tick(true);
            assert!(main_ui != 0 && main_map != 0, "row {row:?}");
            assert_eq!((cluster_ui, cluster_map), (0, 0));
            assert_eq!(((main_ui >> 3) & 3, (main_map >> 3) & 3), (1, 1));
            assert_eq!((main_ui >> 2) & 1, 1);
            a.complete(main_ui, 0, 200);
            a.complete(main_map, 0, 200);
            // USER answered: the release is done and nothing is resent.
            for _ in 0..12 {
                assert_eq!(a.tick(true), [0; 4]);
            }
            // DiPO's republished USER row changes nothing; a new S2 session follows the car again.
            let (night, setting) = source.resolve(&stock, -1, published(b"3 77 1 1 0\n", 77));
            assert_eq!(setting, 1);
            a.configure_policy(Some(&stock), Mode::S0, true, night, setting);
            assert_eq!(a.tick(true), [0; 4]);
            let (night, setting) = source.resolve(&policy, -1, published(b"3 77 0 0 0\n", 77));
            assert_eq!((night, setting), (0, 0));
        }
    }

    #[test]
    fn revoked_latch_releases_the_main_screens_to_user_and_standard_guard_stays_silent() {
        let policy = auto_s2_policy();
        // Policy still S2 (with its flag) but the latch was revoked to S0: nothing is admitted.
        let (mut source, mut a) = auto_s2_confirmed(&policy);
        // No night from the frame: the release keeps the display mode it last sent.
        let (_, setting) = source.resolve(&policy, -1, None);
        a.configure_policy(Some(&policy), Mode::S0, true, -1, setting);
        let [main_ui, main_map, cluster_ui, cluster_map] = a.tick(true);
        assert!(main_ui != 0 && main_map != 0);
        assert_eq!((cluster_ui, cluster_map), (0, 0));
        assert_eq!(((main_ui >> 3) & 3, (main_map >> 3) & 3), (1, 1));
        assert_eq!((main_ui >> 2) & 1, 1);
        a.configure_policy(Some(&policy), Mode::S0, true, -1, setting);
        a.complete(main_ui, 0, 200);
        a.complete(main_map, 0, 200);
        for _ in 0..12 {
            a.configure_policy(Some(&policy), Mode::S0, true, -1, setting);
            assert_eq!(a.tick(true), [0; 4]);
        }
        // STANDARD_GUARD keeps the stock session: no appearance command, as before 0.9.7-r5.
        let mut guarded = policy;
        guarded.mode = Mode::S0;
        guarded.flags = 1 << 3; // STANDARD_GUARD
        assert!(guarded.standard_guarded() && !policy.standard_guarded());
        let (mut source, mut g) = auto_s2_confirmed(&policy);
        let (night, setting) = source.resolve(&guarded, -1, None);
        g.configure_policy(Some(&guarded), Mode::S0, true, night, setting);
        assert_eq!(g.tick(true), [0; 4]);
        // A session that never managed the appearance sends nothing under the revoked latch either.
        let mut fresh = Appearance::new();
        fresh.configure_policy(Some(&policy), Mode::S0, true, 1, 0);
        assert_eq!(fresh.tick(true), [0; 4]);
    }

    #[test]
    fn release_ignores_a_caller_supplied_automatic_setting() {
        let policy = auto_s2_policy();
        let (_, mut a) = auto_s2_confirmed(&policy);
        let mut stock = policy;
        stock.mode = Mode::S0;
        stock.flags = 0;
        // Even a stale Automatic(0) from the caller is sent as USER(1), so complete() can retire the release.
        a.configure_policy(Some(&stock), Mode::S0, true, 1, 0);
        let [main_ui, main_map, ..] = a.tick(true);
        assert_eq!(((main_ui >> 3) & 3, (main_map >> 3) & 3), (1, 1));
        a.complete(main_ui, 0, 200);
        a.complete(main_map, 0, 200);
        assert_eq!(a.tick(true), [0; 4]);
        // S1 -> S0 releases the same two main targets.
        let mut s1 = policy;
        s1.mode = Mode::S1;
        let mut source = WireSource::new();
        let mut b = Appearance::new();
        let (night, setting) = source.resolve(&s1, -1, published(b"3 77 0 0 0\n", 77));
        b.configure_policy(Some(&s1), Mode::S1, true, night, setting);
        for t in b.tick(true) {
            if t != 0 { b.complete(t, 0, 200); }
        }
        let (night, setting) = source.resolve(&stock, -1, None);
        assert_eq!((night, setting), (0, 1));
        b.configure_policy(Some(&stock), Mode::S0, true, night, setting);
        let [m0, m1, c0, c1] = b.tick(true);
        assert!(m0 != 0 && m1 != 0);
        assert_eq!((c0, c1), (0, 0));
        assert_eq!(((m0 >> 3) & 3, (m1 >> 3) & 3), (1, 1));
    }

    #[test]
    fn p0_bench_zero_cleared_and_deleted_reverts_info_and_uisync_resync_to_user() {
        use crate::policy::BENCH_WIRE_SHIFT;
        // Test both with DCP2 carrying bench override (0->cleared) and raw v3 file removal without bench bits.
        for use_dcp2_bench_bits in [true, false] {
            let mut bench_policy = auto_s2_policy();
            bench_policy.car_night = 1;
            if use_dcp2_bench_bits {
                bench_policy.appearance_setting = 1 << BENCH_WIRE_SHIFT; // auto + bench=0
            }
            let mut cleared_policy = auto_s2_policy();
            cleared_policy.car_night = 1; // auto + no bench override (default USER=1)

            let mut source = WireSource::new();
            let mut engine = Appearance::new();
            let bench_row = published(b"3 77 1 0 0\n", 77);
            let (night, setting) = source.resolve(&bench_policy, 1, bench_row);
            assert_eq!((night, setting), (1, 0), "bench=0 active");
            engine.configure_policy(Some(&bench_policy), Mode::S2, true, night, setting);
            for t in engine.tick(true) {
                assert_ne!(t, 0);
                assert_eq!((t >> 3) & 3, 0);
                engine.complete(t, 0, 200);
            }

            // Bench override cleared and appearance file deleted (vehicle sensor unknown in worker).
            let (info_night, info_setting) = source.resolve(&cleared_policy, 1, None);
            assert_eq!(
                (info_night, info_setting),
                (1, 1),
                "use_dcp2_bench_bits={use_dcp2_bench_bits}: /info must revert to USER(1)"
            );
            engine.configure_policy(Some(&cleared_policy), Mode::S2, true, info_night, info_setting);
            for t in engine.tick(true) {
                assert_ne!(t, 0);
                assert_eq!(((t >> 2) & 1, (t >> 3) & 3), (1, 1));
                engine.complete(t, 0, 200);
            }
            // uiSync stream opens -> resync tickets must also carry setting=1, never stale setting=0.
            engine.stream_opened(3, true);
            assert_eq!(engine.tick(true), [0; 4]);
            let resync = engine.tick(true);
            for t in resync {
                assert_ne!(t, 0);
                assert_eq!(((t >> 2) & 1, (t >> 3) & 3), (1, 1));
                assert_eq!(engine.complete_with_why(t, 0, 200), Some((0, WHY_RESYNC)));
            }
        }

        // Also verify DCP2 bench clear overrides a lingering stale v3 bench=0 file immediately.
        let mut bench_policy = auto_s2_policy();
        bench_policy.car_night = 1;
        bench_policy.appearance_setting = 1 << BENCH_WIRE_SHIFT;
        let mut cleared_policy = auto_s2_policy();
        cleared_policy.car_night = 1;
        let mut source = WireSource::new();
        let stale_row = published(b"3 77 1 0 0\n", 77);
        assert_eq!(source.resolve(&bench_policy, 1, stale_row), (1, 0));
        assert_eq!(source.resolve(&cleared_policy, 1, stale_row), (1, 1));
    }

    #[test]
    fn p1_1_light_to_auto_callback_before_policy_converges_to_night() {
        let mut tracker = CarNightTracker::new();
        let mut source = WireSource::new();
        let mut auto_day = auto_s2_policy();
        auto_day.car_night = 0;
        let mut light = auto_s2_policy();
        light.appearance_setting = 1;
        light.car_night = 0;
        let mut auto_night = auto_s2_policy();
        auto_night.car_night = 1;

        // 1. Start in auto (day): raw_car_night=0.
        tracker.on_policy(Some(auto_day));
        tracker.on_night_callback(Some(auto_day), 0);
        assert_eq!(tracker.current(), 0);
        assert_eq!(source.resolve(&auto_day, tracker.current(), None), (0, 1));

        // 2. Switch to light; car turns night while forced light still sends 0.
        tracker.on_policy(Some(light));
        tracker.on_night_callback(Some(light), 0);
        assert_eq!(tracker.current(), 0);

        // 3. Switch light -> auto: SetNightMode(1) arrives BEFORE DCP2(auto, car_night=1).
        tracker.on_night_callback(Some(light), 1);
        // Repeated light policy tick before DCP2 arrives must not clear the raced night callback.
        tracker.on_policy(Some(light));
        // Now DCP2(auto, car_night=1) arrives: no further sensor event occurs.
        tracker.on_policy(Some(auto_night));
        assert_eq!(tracker.current(), 1);
        assert_eq!(source.resolve(&auto_night, tracker.current(), None), (1, 1));

        // Also test without early SetNightMode(1): leaving light invalidates old raw=0, so policy.car_night=1 wins.
        let mut tracker2 = CarNightTracker::new();
        tracker2.on_policy(Some(auto_day));
        tracker2.on_night_callback(Some(auto_day), 0);
        tracker2.on_policy(Some(light));
        tracker2.on_policy(Some(auto_night));
        assert_eq!(tracker2.current(), -1);
        assert_eq!(source.resolve(&auto_night, tracker2.current(), None), (1, 1));

        // light -> dark (SetNightMode(1) raced before DCP2(dark)) -> auto(car_night=0) must NOT leak night=1.
        let mut dark = auto_s2_policy();
        dark.appearance_setting = 2;
        dark.car_night = 0;
        let mut tracker3 = CarNightTracker::new();
        tracker3.on_policy(Some(light));
        tracker3.on_night_callback(Some(light), 1);
        tracker3.on_policy(Some(dark));
        tracker3.on_policy(Some(auto_day));
        assert_eq!(tracker3.current(), -1);
        assert_eq!(source.resolve(&auto_day, tracker3.current(), None), (0, 1));
    }

    #[test]
    fn matching_forced_callback_cancels_earlier_opposite_callback() {
        let auto = auto_s2_policy();
        for (mode, matching) in [(1, 0), (2, 1)] {
            let mut forced = auto;
            forced.appearance_setting = mode;
            let mut tracker = CarNightTracker::new();
            tracker.on_night_callback(Some(forced), 1 - matching);
            tracker.on_night_callback(Some(forced), matching);
            tracker.on_policy(Some(auto));
            assert_eq!(tracker.current(), -1);
        }
    }

    #[test]
    fn p1_3_exhausted_s2_targets_get_fresh_release_ticket_and_ignore_late_old_reply() {
        let policy = auto_s2_policy();
        let mut stock = policy;
        stock.mode = Mode::S0;
        stock.flags = 0;

        let mut engine = Appearance::new();
        engine.configure_policy(Some(&policy), Mode::S2, true, 1, 1);
        let mut last_s2 = [0u32; 4];
        for _ in 0..3 {
            let t = engine.tick(true);
            assert!(t[0] != 0 && t[1] != 0 && t[2] != 0 && t[3] != 0);
            last_s2 = t;
            for ticket in t {
                assert!(engine.complete(ticket, 0, 500).is_some());
            }
        }
        // Budget exhausted (attempts == 3) on all targets: no more S2 commands issued.
        assert_eq!(engine.tick(true), [0; 4]);

        // Transition S2 -> S0 with the exact same (night=1, setting=1): newly_released main targets
        // must receive a fresh ticket & retry budget even though attempts was 3.
        engine.configure_policy(Some(&stock), Mode::S0, true, 1, 1);
        let [r0, r1, c0, c1] = engine.tick(true);
        assert!(r0 != 0 && r1 != 0, "exhausted targets must still send S0 release");
        assert_eq!((c0, c1), (0, 0));
        assert_ne!(r0, last_s2[0]);
        assert_ne!(r1, last_s2[1]);
        assert_eq!(((r0 >> 2) & 1, (r0 >> 3) & 3), (1, 1));
        assert_eq!(((r1 >> 2) & 1, (r1 >> 3) & 3), (1, 1));

        // Delayed 200 OK for the old S2 ticket MUST NOT retire the S0 release!
        assert_eq!(engine.complete_with_why(last_s2[0], 0, 200), None);
        assert_eq!(engine.complete_with_why(last_s2[1], 0, 200), None);
        // Repeated S0 configure_policy while release is pending must NOT reset the release budget.
        engine.configure_policy(Some(&stock), Mode::S0, true, 1, 1);

        // Only the new release tickets retire release_targets.
        assert_eq!(engine.complete_with_why(r0, 0, 200), Some((0, WHY_RELEASE_OR_RETRY)));
        assert_eq!(engine.complete_with_why(r1, 0, 200), Some((0, WHY_RELEASE_OR_RETRY)));
        for _ in 0..12 {
            assert_eq!(engine.tick(true), [0; 4]);
        }
    }
}
