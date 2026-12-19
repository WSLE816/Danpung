// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
//! DiPO DCB1 브리지로 받은 OEM 판독을 DCC4 상태로 바꾸고 명령을 계획한다(D-네이티브 단일 경로).
mod cache;
mod commands;
mod seats;
#[cfg(test)]
mod tests;
pub use cache::DetectedCache;
use cache::ALL;
#[cfg(target_os = "linux")]
pub use commands::Command;
use d_climate_wire::{
    dcc4::{self, ops, temperature as temp, word as w},
    ListenerEventKind as E, MethodId as M,
};
use seats::{
    raw_goal, valid_option, valid_state, Backend, SeatAndSteerPolicy, BCM_OPTIONS, BCM_PROBES,
    BCM_STATES, OPTIONS, SETTERS, STATES, UNREAD, VR_SETTERS,
};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Call {
    pub method: M,
    pub args: [i32; 8],
}
impl Call {
    pub fn new<const N: usize>(method: M, args: &[i32; N]) -> Self {
        // All calls are assembled locally. A future method cannot exceed the
        // wire buffer even in a release build without debug assertions.
        const { assert!(N <= 8) }
        debug_assert_eq!(N, usize::from(method.argc()));
        let mut words = [0; 8];
        words[..N].copy_from_slice(args);
        Self {
            method,
            args: words,
        }
    }
    fn status(flag: i32) -> Self {
        Self::new(M::GetVrClimateStatus, &[flag])
    }
}

const AMBIENT_UNKNOWN: i32 = -9999;
const TEMP_NORMAL: i32 = 0xffff;
const TEMP_DISP: i32 = 1;
const TEMP: i32 = 2;
pub(super) const FAN: i32 = 5;
pub(super) const VENT: i32 = 6;
const AUTO: i32 = 8;
const AC: i32 = 9;
const DEFROST: i32 = 10;
const INTAKE: i32 = 11;
pub(super) const ON: i32 = 12;
const SYNC: i32 = 22;
const PASS_TEMP: i32 = 29;
// CarPlay groups 532 (passenger climate), 566 (passenger power) and
// 537 (SYNC). A single-zone cabin can still have a passenger seat heater.
const SECOND_ZONE: u32 = (1 << 4) | (1 << 6) | (1 << 10);

#[derive(Clone)]
struct Reading {
    unit: i32,
    new_range: i32,
    old_samples: u8,
    has_range_options: bool,
    extended: i32,
    ev_lo_hi: i32,
    driver_only: i32,
    status: [f32; 30],
    temps: [i32; 8],
    ambient: [i32; 4],
    last_pass: [f32; 2],
    rear_lock: i32,
    all_datc: i32,
    climate_type: i32,
    front_mtc: i32,
    support_front: i32,
    info6: i32,
    rear: i32,
    seats: SeatAndSteerPolicy,
}

impl Default for Reading {
    fn default() -> Self {
        Self {
            unit: -1,
            new_range: -1,
            old_samples: 0,
            has_range_options: false,
            extended: -1,
            ev_lo_hi: -1,
            driver_only: -1,
            status: [f32::NAN; 30],
            temps: [-1; 8],
            ambient: [-1; 4],
            last_pass: [f32::NAN; 2],
            rear_lock: -1,
            all_datc: -1,
            climate_type: -1,
            front_mtc: -1,
            support_front: -1,
            info6: -1,
            rear: -1,
            seats: SeatAndSteerPolicy::default(),
        }
    }
}

fn f32_word(v: i32) -> f32 {
    f32::from_bits(v as u32)
}
fn known(f: f32) -> bool {
    (0.0..1000.0).contains(&f)
}
fn binary(v: i32) -> i32 {
    if matches!(v, 0 | 1) {
        v
    } else {
        -1
    }
}
fn from_f(f: f32) -> i32 {
    if f.is_finite() && f.fract() == 0.0 && (0.0..1000.0).contains(&f) {
        f as i32
    } else {
        -1
    }
}
fn half(c: f32) -> i32 {
    (f64::from(c) * 2.0 + 0.5).floor() as i32
}
fn fahrenheit_half(f: f32) -> i32 {
    (((f64::from(f) - 32.0) / 1.8 * 2.0 + 0.5).floor() as i32).clamp(32, 65)
}

impl Reading {
    fn get(&self, flag: i32) -> f32 {
        self.status[flag as usize]
    }
    fn integer(&self, flag: i32) -> i32 {
        from_f(self.get(flag))
    }
    fn temperature_profile(&self) -> i32 {
        let display = self.integer(TEMP_DISP);
        if display == 2 {
            return temp::NONE;
        }
        if !matches!(self.unit, 1 | 2) || !matches!(self.new_range, 0 | 1) {
            return temp::PENDING;
        }
        if self.extended == 1 {
            return temp::EXTENDED;
        }
        if self.has_range_options && self.extended < 0 {
            return temp::PENDING;
        }
        // The existing Fahrenheit actuator accepts 62..90 F and has no
        // Celsius LO/HI sentinels. Never pass the Celsius encoding to it.
        if self.unit == 2 {
            return temp::OLD;
        }
        match (self.new_range, display) {
            (1, 1 | -1) => temp::NEW,
            (0, 0) if self.all_datc == 1 && self.old_samples >= 2 => temp::OLD,
            _ => temp::PENDING,
        }
    }
    fn kr(&self) -> bool {
        self.temperature_profile() == temp::NEW
    }

    fn celsius(&self, v: f32) -> i32 {
        let profile = self.temperature_profile();
        let (lo, hi) = temp::bounds(profile);
        let h = half(v);
        if profile == temp::NONE || (!matches!(profile, temp::NEW | temp::OLD) && !(lo..=hi).contains(&h)) {
            // An uncertain endpoint cannot serve as a compare-before-write sample.
            return -1;
        }
        h.clamp(lo, hi)
    }
    fn driver_half(&self) -> i32 {
        let f = self.get(TEMP);
        let c = f32_word(self.temps[0]);
        match self.unit {
            1 if known(f)
                && (self.kr() || (15.5..=32.5).contains(&f) || f == 14.5 || f == 141.0) =>
            {
                self.celsius(f)
            }
            1 if self.temps[1] == TEMP_NORMAL && known(c) => self.celsius(c),
            2 if (60.0..=91.0).contains(&f) => fahrenheit_half(f),
            _ => -1,
        }
    }
    fn passenger_cb(&self) -> Option<[f32; 2]> {
        let c = f32_word(self.temps[4]);
        let f = f32_word(self.temps[6]);
        (self.temps[5] == TEMP_NORMAL && (known(c) || known(f))).then_some([c, f])
    }
    fn remember_passenger(&mut self) {
        if self.driver_only == 1 {
            self.last_pass = [f32::NAN; 2];
        }
        if self.driver_only == 0 && self.integer(ON) == 1 {
            if let Some(temps) = self.passenger_cb() {
                self.last_pass = temps;
            }
        }
    }
    fn passenger_half(&self) -> i32 {
        if !matches!(self.unit, 1 | 2) {
            return -1;
        }
        let [c, f] = self.passenger_cb().unwrap_or_else(|| {
            if self.integer(ON) == 2 && self.integer(SYNC) == 0 && self.driver_only == 0 {
                self.last_pass
            } else {
                [f32::NAN; 2]
            }
        });
        if self.unit == 1 && known(c) {
            return self.celsius(c);
        }
        if self.unit == 2 && known(f) {
            return fahrenheit_half(f);
        }
        let raw = self.get(PASS_TEMP);
        let raw = if self.unit == 1 && raw == -2.0 {
            254.0
        } else {
            raw
        };
        if !((4.0..=37.0).contains(&raw) || self.unit == 1 && (raw == 1.0 || raw == 254.0)) {
            return -1;
        }
        if self.unit == 1 {
            self.celsius(raw / 2.0 + 14.0)
        } else {
            half(raw / 2.0 + 14.0).clamp(32, 65)
        }
    }
    fn ambient_half(&self) -> i32 {
        let [c, cs, f, fs] = self.ambient;
        let c = f32_word(c);
        let f = (f32_word(f) - 32.0) / 1.8;
        let good_c = cs == TEMP_NORMAL && (-50.0..=70.0).contains(&c);
        let good_f = fs == TEMP_NORMAL && (-50.0..=70.0).contains(&f);
        if good_f && (self.unit == 2 || !good_c) {
            half(f)
        } else if good_c {
            half(c)
        } else {
            AMBIENT_UNKNOWN
        }
    }
}

pub struct ClimateStateCore {
    pub cache: DetectedCache,
    r: Reading,
    abi: u64,
    services: u64,
    threshold: i32,
    variant: Option<i8>,
    option4: Option<i8>,
}

impl ClimateStateCore {
    pub fn new(cache: DetectedCache) -> Self {
        Self {
            cache,
            r: Reading::default(),
            abi: 0,
            services: 0,
            threshold: 18,
            variant: None,
            option4: None,
        }
    }
    pub fn bridge(&mut self, abi: u64, services: u64) {
        self.r = Reading::default();
        self.abi = abi;
        self.services = services;
    }
    pub fn service_available(&self, svc: d_climate_wire::OemService) -> bool {
        self.services & (1 << (svc as u8 - 1)) != 0
    }
    /// 서비스가 살아 있고 현재 펌웨어에서 메서드가 결속되었다(abi_ok_mask 비트 = MethodId::ALL 순번).
    /// 호출 지점이 많아 한 벌만 둔다(DCore 정적 ELF 크기 상한).
    #[inline(never)]
    pub fn supports(&self, method: M) -> bool {
        self.service_available(method.service()) && method.in_mask(self.abi)
    }

    /// 시트 백엔드. USM 사양이 하나라도 유효하거나 아직 미판독이면 USM(기존 경로 그대로)이고,
    /// USM 사양이 모두 판독되어 0 이하일 때만 B-CAN 증거(BCM 사양·VR 사양·BCM 상태)로 BCM+VR을 고른다.
    /// 둘 다 아니면 기존 USM 상태 기반 판정을 유지한다.
    #[inline(never)]
    pub fn seat_backend(&self) -> Backend {
        let s = &self.r.seats;
        let mut bcan = self.supports(M::GetVrSeatDrvOption) && valid_option(s.vr_option)
            || self.supports(M::GetVrStatus) && valid_option(s.vr_ast_option);
        for i in 0..4 {
            let usm = s.options[i];
            if self.supports(OPTIONS[i]) && (valid_option(usm) || usm == UNREAD) {
                return Backend::Usm;
            }
            bcan |= self.supports(BCM_OPTIONS[i]) && valid_option(s.bcm_options[i])
                || self.supports(BCM_STATES[i]) && valid_state(s.bcm_raw[i]);
        }
        if bcan {
            Backend::BcmVr
        } else {
            Backend::Usm
        }
    }
    /// 수집기 표기: 실제로 근거가 있는 백엔드만 usm/bcm_vr, 나머지는 none.
    pub fn seat_backend_label(&self) -> &'static str {
        let s = &self.r.seats;
        match self.seat_backend() {
            Backend::BcmVr => "bcm_vr",
            Backend::Usm
                if (0..4).any(|i| {
                    self.supports(OPTIONS[i])
                        && (valid_option(s.options[i]) || valid_state(s.raw[i]))
                }) =>
            {
                "usm"
            }
            Backend::Usm => "none",
        }
    }
    fn seat_view(&self, backend: Backend) -> ([i32; 4], [i32; 4]) {
        self.r.seats.view(backend)
    }
    fn seat_states(backend: Backend) -> [M; 4] {
        match backend {
            Backend::Usm => STATES,
            Backend::BcmVr => BCM_STATES,
        }
    }
    /// 이 좌석에 쓸 수 있는 OEM 세터가 있는가.
    fn seat_writer(&self, backend: Backend, i: usize) -> bool {
        match backend {
            Backend::Usm => SETTERS.get(i).is_some_and(|m| self.supports(*m)),
            Backend::BcmVr => {
                VR_SETTERS.get(i).is_some_and(|m| self.supports(*m))
                    || self.supports(M::RequestHeatingSeatProfileCmd)
                    || self.supports(M::RequestSeatHeaterVentInfo)
            }
        }
    }
    fn seat_writers(&self, backend: Backend) -> [bool; 4] {
        [0, 1, 2, 3].map(|i| self.seat_writer(backend, i))
    }
    /// 현재 백엔드의 좌석 상태 원시값(쓰기 직후 되읽기 기록용).
    pub fn seat_raw(&self, i: usize) -> i32 {
        self.seat_view(self.seat_backend())
            .1
            .get(i)
            .copied()
            .unwrap_or(-1)
    }
    /// 핸들 열선 원시값(트랜잭션 링 되읽기 기록용).
    pub fn steer_raw(&self) -> i32 {
        self.r.seats.steer
    }
    /// `climprobe v=1` 한 줄(개인정보 없음, 숫자·식별 토큰만). 미판독 사양은 -9로 적는다.
    pub fn probe_fields(&self) -> String {
        let s = &self.r.seats;
        let n = |v: i32| if v == UNREAD { -9 } else { v };
        let four = |a: [i32; 4]| format!("{},{},{},{}", n(a[0]), n(a[1]), n(a[2]), n(a[3]));
        format!(
            "abi=0x{:x} backend={} usm_opt={} usm_st={} bcm_opt={} bcm_st={} vr_opt={},{} caps=0x{:x}",
            self.abi,
            self.seat_backend_label(),
            four(s.options),
            four(s.raw),
            four(s.bcm_options),
            four(s.bcm_raw),
            n(s.vr_option),
            n(s.vr_ast_option),
            self.caps()
        )
    }
    pub fn settings(&mut self, seat_threshold: i32, variant: Option<i8>, option4: Option<i8>) {
        self.threshold = seat_threshold.clamp(0, 35);
        self.variant = variant.filter(|v| *v != -1);
        self.option4 = option4.filter(|v| *v != -1);
        self.observe();
    }
    fn readings(&self, include_rear: bool) -> Vec<Call> {
        let mut calls = [
            M::GetTemperatureUnit,
            M::GetDriverOnlyValue,
            M::SupportARearLockSettings,
        ]
        .map(|m| Call::new(m, &[]))
        .to_vec();
        for flag in [
            ON, FAN, AUTO, AC, DEFROST, INTAKE, VENT, TEMP, PASS_TEMP, SYNC,
        ] {
            calls.push(Call::status(flag));
        }
        calls.extend(
            Self::seat_states(self.seat_backend())[..if include_rear { 4 } else { 2 }]
                .iter()
                .map(|m| Call::new(*m, &[])),
        );
        calls.retain(|c| self.supports(c.method));
        calls
    }
    pub fn state_reads(&self) -> Vec<Call> {
        let mut calls = self.readings(self.r.rear_lock == 0);
        // The OEM getter returns false during both startup and normal OLD
        // operation. Confirm two complete readings before declaring OLD.
        if self.r.temperature_profile() == temp::PENDING
            && (self.r.new_range != 1 || matches!(self.r.unit, 1 | 2))
        {
            self.range_reads(&mut calls);
        }
        calls
    }
    fn range_reads(&self, calls: &mut Vec<Call>) {
        for c in [
            Call::new(M::IsSetAllDatcResp, &[]),
            Call::status(TEMP_DISP),
            Call::new(M::IsNewTempRange, &[]),
        ] {
            if self.supports(c.method) {
                calls.push(c);
            }
        }
    }
    /// A subscribed CP client can be idle until the first VS session.
    /// Confirm a complete OLD sample once, without periodic polling or
    /// adding another pass to the pre-write checks.
    pub(super) fn confirm_old_panel(&self) -> Vec<Call> {
        let mut calls = Vec::new();
        // GetTemperatureUnit can still be queued behind the initial probe.
        if self.r.old_samples == 1 && self.r.extended != 1 && self.r.unit != 2 {
            self.range_reads(&mut calls);
        }
        calls
    }
    // V039 (one result) and V040 (three results) share the same method ID.
    // A V040 option read failure is not proof that extended mode is off.
    pub(super) fn range_features(&mut self, count: u8, values: [i32; 8]) -> bool {
        let [new, ext, ev, ..] = values;
        if !matches!(new, 0 | 1) {
            return false;
        }
        let (extended, ev_lo_hi) = match count {
            1 => (-1, -1),
            3 if (-1..=1).contains(&ext) && (-1..=1).contains(&ev) => (ext, ev),
            _ => return false,
        };
        self.r.has_range_options = count == 3;
        self.r.extended = extended;
        self.r.ev_lo_hi = ev_lo_hi;
        true
    }
    pub(super) fn range_diagnostic(&self) -> [i32; 7] {
        let r = &self.r;
        let measured = |v: i32| if (0..=2).contains(&v) { v } else { -1 };
        let tag = r.temperature_profile();
        [measured(r.unit), binary(r.all_datc), measured(r.integer(TEMP_DISP)),
            binary(r.new_range), r.extended, r.ev_lo_hi, if tag == temp::PENDING { 0 } else { tag }]
    }
    pub fn probes(&self) -> Vec<Call> {
        let mut calls = Vec::new();
        self.range_reads(&mut calls);
        calls.extend([
            M::GetClimateType,
            M::IsFrontMtcType,
            M::SupportFrontClimateControl,
            M::GetStrgWhlHeatingOpt,
        ]
        .into_iter()
        .chain(OPTIONS)
        .map(|m| Call::new(m, &[])));
        calls.push(Call::new(M::GetClimateInfo, &[6]));
        // USM 사양이 유효하지 않거나 아직 모르면 B-CAN 시트 사양·상태도 함께 읽어 백엔드를 정한다.
        let usm_valid =
            (0..4).any(|i| self.supports(OPTIONS[i]) && valid_option(self.r.seats.options[i]));
        if !usm_valid {
            calls.extend(BCM_PROBES.map(|m| Call::new(m, &[])));
            calls.push(Call::new(M::GetVrStatus, &[0x52]));
        }
        calls.retain(|c| self.supports(c.method));
        calls.extend(self.readings(true));
        calls
    }
    pub fn read(&mut self, call: &Call, value: i32) {
        let r = &mut self.r;
        match call.method {
            M::GetTemperatureUnit => r.unit = value,
            M::IsNewTempRange => {
                r.new_range = value;
                r.old_samples = if value == 0 && r.all_datc == 1 && r.integer(TEMP_DISP) == 0 {
                    r.old_samples.saturating_add(1).min(2)
                } else { 0 };
            }
            M::GetDriverOnlyValue => r.driver_only = value,
            M::GetVrClimateStatus => {
                if let Some(v) = r.status.get_mut(call.args[0] as usize) {
                    *v = f32_word(value);
                }
            }
            M::SupportARearLockSettings => r.rear_lock = value,
            M::IsSetAllDatcResp => {
                r.all_datc = value;
                if value != 1 { r.old_samples = 0; }
            }
            M::GetClimateInfo if call.args[0] == 6 => r.info6 = value,
            M::GetClimateType => r.climate_type = value,
            M::IsFrontMtcType => r.front_mtc = value,
            M::SupportFrontClimateControl => r.support_front = value,
            M::GetStrgWhlHeatingOpt => r.seats.steer_opt = value,
            M::GetVrSeatDrvOption => r.seats.vr_option = value,
            M::GetVrStatus if call.args[0] == 0x52 => r.seats.vr_ast_option = value,
            m => {
                if let Some(i) = OPTIONS.iter().position(|o| *o == m) {
                    r.seats.options[i] = value;
                } else if let Some(i) = STATES.iter().position(|s| *s == m) {
                    r.seats.raw[i] = value;
                } else if let Some(i) = BCM_OPTIONS.iter().position(|o| *o == m) {
                    r.seats.bcm_options[i] = value;
                } else if let Some(i) = BCM_STATES.iter().position(|s| *s == m) {
                    r.seats.bcm_state(i, value);
                }
            }
        }
        self.observe();
    }

    pub fn listener(&mut self, kind: E, vals: [i32; 8]) {
        if !self.service_available(kind.service()) {
            return;
        }
        let r = &mut self.r;
        match kind {
            E::DatcTemperatures => r.temps = vals,
            E::DatcAmbientTemperatures => r.ambient.copy_from_slice(&vals[..4]),
            E::DatcFan => r.status[FAN as usize] = vals[0] as f32,
            E::DatcMode => r.status[VENT as usize] = vals[0] as f32,
            E::DatcClimate => {
                // DATC listener order is fixed, unlike the OEM status indices.
                let [on, auto, ac, intake, sync, driver, _, _] = vals;
                r.status[ON as usize] = on as f32;
                r.status[AUTO as usize] = auto as f32;
                r.status[AC as usize] = ac as f32;
                r.status[INTAKE as usize] = intake as f32;
                r.status[SYNC as usize] = sync as f32;
                r.driver_only = driver;
            }
            E::BcmRemoteTeleHeating => {
                r.seats.steer = vals[0];
                r.rear = vals[1];
            }
            // 시트 상태는 현재 백엔드의 게터가 기준이다. BCM 이벤트는 그 좌석의 되읽기를 깨운다.
            E::BcmSeatHeat
            | E::BcmSeatVentilation
            | E::BcmDriverSeatHeat
            | E::BcmPassengerSeatHeat
            | E::BcmRearLeftSeatHeat
            | E::BcmRearRightSeatHeat => {}
        }
        self.observe();
    }

    pub fn event_reads(&self, kind: E) -> Vec<Call> {
        if matches!(
            kind,
            E::DatcTemperatures | E::DatcFan | E::DatcMode | E::DatcClimate
        ) {
            // F_DRIVER_F가 콜백 온도보다 우선한다. 새 단위·설정값·제상 상태를 같은 알림에서 다시 읽는다.
            let mut calls = match kind {
                E::DatcTemperatures => vec![
                    Call::new(M::GetTemperatureUnit, &[]),
                    Call::status(TEMP),
                    Call::status(PASS_TEMP),
                ],
                // Panel callbacks and the OEM display getters use separate caches.
                // Reconcile a panel change with the same readings used before a write.
                E::DatcFan => vec![Call::status(FAN)],
                E::DatcMode => vec![Call::status(VENT)],
                _ => vec![
                    Call::status(DEFROST),
                    Call::new(M::GetDriverOnlyValue, &[]),
                    Call::status(ON),
                    Call::status(AUTO),
                    Call::status(AC),
                    Call::status(INTAKE),
                    Call::status(SYNC),
                ],
            };
            calls.retain(|c| self.supports(c.method));
            return calls;
        }
        let indices: &[usize] = match kind {
            E::BcmSeatHeat | E::BcmSeatVentilation => &[0, 1, 2, 3],
            E::BcmDriverSeatHeat => &[0],
            E::BcmPassengerSeatHeat => &[1],
            E::BcmRearLeftSeatHeat => &[2],
            E::BcmRearRightSeatHeat => &[3],
            _ => &[],
        };
        let states = Self::seat_states(self.seat_backend());
        indices
            .iter()
            .copied()
            .filter(|&i| i < 2 || self.r.rear_lock == 0)
            .filter_map(|i| states.get(i).copied())
            .filter(|&method| self.supports(method))
            .map(|method| Call::new(method, &[]))
            .collect()
    }

    /// Some(false)는 단일존, Some(true)는 전방 듀얼존에 대한 현재 브리지의 사양 응답이다.
    fn dual_zone_spec(&self) -> Option<bool> {
        let r = &self.r;
        let variant = self.variant? as u8;
        if r.all_datc != 1 {
            return None;
        }
        if variant == 0x2a
            || variant & 6 == 0
            || matches!(r.climate_type, 0 | 5)
            || r.front_mtc == 1
            || r.support_front == 0
        {
            return Some(false);
        }
        (r.climate_type > 0 && r.front_mtc == 0 && r.support_front == 1).then_some(true)
    }
    fn single_zone(&self) -> bool {
        self.dual_zone_spec() == Some(false)
    }

    pub fn capability_probe_pending(&self) -> bool {
        if self.r.all_datc != 1 {
            return true;
        }
        if !self.supports(M::SetFrontClimateControl) {
            return false;
        }
        let driver = self.r.driver_only;
        let complete_option4 = self.option4.is_some()
            && driver >= 0
            && (!matches!(driver, 0 | 1) || self.r.info6 >= 0);
        self.dual_zone_spec().is_none() || !complete_option4
    }

    fn sync_write_allowed(&self) -> bool {
        if let Some(dual) = self.dual_zone_spec() {
            return dual;
        }
        if self.supports(M::IsSetAllDatcResp) && self.r.all_datc != 1 {
            return false;
        }
        // 캐시만 남고 실시간 조수석 자료가 없는 차량의 SYNC=0은 장착 증거가 아니다.
        // 사양 조회 미구현 차종에서는 조수석 독립값이나 직접 판독한 ON 상태를 인정한다.
        self.r.driver_only == 1
            || self.r.integer(SYNC) == 1
            || self.r.driver_only == 0 && self.r.integer(SYNC) == 0 && self.r.passenger_half() >= 0
    }
    fn observe(&mut self) {
        self.r.remember_passenger();
        let r = &self.r;
        if self.single_zone() {
            self.cache.detected &= !SECOND_ZONE;
        } else {
            let dual_spec = self.dual_zone_spec() == Some(true);
            if self.supports(M::SetFrontClimateControl)
                && (dual_spec
                    || r.driver_only == 0 && r.integer(SYNC) == 0 && r.passenger_half() >= 0)
            {
                self.cache.detected |= 1 << 4;
            }
            if self.supports(M::SetVrClimateStatus) && r.integer(SYNC) == 1 {
                self.cache.detected |= 1 << 10;
            }
            if self.supports(M::SetFrontClimateControl)
                && (r.driver_only == 1
                    || r.all_datc == 1
                        && self.option4.is_some()
                        && matches!(r.driver_only, 0 | 1)
                        && matches!(r.info6, 1 | 2))
            {
                self.cache.detected |= 1 << 6;
            }
        }
        if self.supports(M::SetRrDefoggerCmdAvn) && binary(r.rear) >= 0 {
            self.cache.detected |= 1 << 12;
        }
        let backend = self.seat_backend();
        let allowed = self.seat_writers(backend);
        let view = self.seat_view(backend);
        let steer = self.supports(M::SetStrgWhlHeatedCmdAvn);
        r.seats
            .detect(view, &mut self.cache, allowed, r.rear_lock, steer);
    }
    pub fn caps(&self) -> u64 {
        let mut mask = ALL;
        // A missing initial temperature or a switched-off HVAC system is
        // not a specification. Use the same confirmed exclusion as words().
        if self.single_zone() {
            mask &= !SECOND_ZONE;
        }
        for (method, bits) in [
            (M::SetFrontClimateControl, (1 << 4) | (1 << 6)),
            (M::SetVrClimateStatus, 1 << 10),
            (M::SetRrDefoggerCmdAvn, 1 << 12),
            (M::SetStrgWhlHeatedCmdAvn, 1 << 17),
        ] {
            if !self.supports(method) {
                mask &= !bits;
            }
        }
        let writers = self.seat_writers(self.seat_backend());
        for (writer, bits) in writers.into_iter().zip([
            (1 << 15) | (1 << 20),
            (1 << 16) | (1 << 21),
            1 << 18,
            1 << 19,
        ]) {
            if !writer {
                mask &= !bits;
            }
        }
        if self.r.rear_lock == 1 {
            mask &= !((1 << 18) | (1 << 19));
        }
        u64::from(mask | ((self.cache.steps & self.cache.known) << 22))
    }
    pub fn words(&self, mode: i32) -> [i32; dcc4::REPLY_WORDS] {
        let r = &self.r;
        let mut s = [-1; dcc4::REPLY_WORDS];
        s[w::STATUS] = if self.supports(M::GetVrClimateStatus) {
            0
        } else {
            3
        };
        s[w::CAN_WRITE] = if s[w::STATUS] == 0 { mode } else { 0 };
        s[w::OPERABLE] = r.temperature_profile() << temp::SHIFT;
        if r.kr() { s[w::OPERABLE] |= 1 << 30; }
        match r.integer(ON) {
            1 => s[w::OPERABLE] |= dcc4::HVAC_KNOWN | dcc4::HVAC_ON,
            2 => s[w::OPERABLE] |= dcc4::HVAC_KNOWN,
            _ => {}
        }
        s[w::AMBIENT_HALF_C] = r.ambient_half();
        let vr = self.supports(M::SetVrClimateStatus);
        let front = self.supports(M::SetFrontClimateControl);
        let d = r.driver_half();
        if (r.unit == 1 && front) || (r.unit == 2 && vr) {
            s[w::TEMP_HALF_C] = d;
        }
        let passenger = match (r.driver_only, r.integer(SYNC)) {
            (0, 1) => d,
            (0, 0) => r.passenger_half(),
            _ => -1,
        };
        let zone = !self.single_zone()
            && r.driver_only != 3
            && (passenger >= 0
                || r.driver_only == 1
                || r.integer(SYNC) == 1
                || self.cache.detected & ((1 << 4) | (1 << 10)) != 0);
        if front && zone {
            s[w::PASSENGER_TEMP_HALF_C] = passenger;
        }
        if zone {
            s[w::SYNC] = binary(r.integer(SYNC));
            s[w::DRIVER_ONLY] = binary(r.driver_only);
        }
        if vr {
            let fan = r.integer(FAN);
            if (0..=9).contains(&fan) && matches!(r.integer(ON), 1 | 2) {
                s[w::FAN] = if r.integer(ON) == 2 || fan == 0 {
                    0
                } else {
                    (fan - 1).max(1)
                };
            }
            s[w::AC] = binary(r.integer(AC));
            s[w::AUTO] = binary(r.integer(AUTO));
        }
        s[w::FRONT_DEFROST] = binary(r.integer(DEFROST));
        s[w::RECIRCULATION] = match r.integer(INTAKE) {
            0 | 2 => 0,
            1 => 1,
            _ => -1,
        };
        s[w::VENT_MODE] = match r.integer(VENT) {
            v @ (0..=4 | 10) => v,
            _ => -1,
        };
        s[w::REAR_DEFROST] = binary(r.rear);
        let backend = self.seat_backend();
        r.seats.snapshot(
            self.seat_view(backend),
            &mut s,
            &self.cache,
            self.seat_writers(backend),
            r.rear_lock,
            self.supports(M::SetStrgWhlHeatedCmdAvn),
        );
        for (op, enabled) in [
            (ops::FRONT_DEFROST_TOGGLE, vr && s[w::FRONT_DEFROST] >= 0),
            (ops::RECIRCULATION_TOGGLE, vr && s[w::RECIRCULATION] >= 0),
            (
                ops::VENT_NEXT,
                vr && s[w::AUTO] == 0 && matches!(s[w::VENT_MODE], 1..=3),
            ),
            // AA에서 사용자가 직접 고른 풍향은 AUTO 중에도 한 번만 보낸다.
            // 미상·제상은 제외하고, 기존 순환 명령의 비트와 분리한다.
            (
                ops::SET_VENT_MODE,
                vr && matches!(s[w::AUTO], 0 | 1) && matches!(s[w::VENT_MODE], 1..=3),
            ),
            (
                ops::SYNC_TOGGLE,
                vr && s[w::SYNC] >= 0 && self.sync_write_allowed(),
            ),
            (
                ops::DRIVER_ONLY_TOGGLE,
                front && (s[w::DRIVER_ONLY] == 0 || s[w::DRIVER_ONLY] == 1 && r.integer(ON) == 1),
            ),
            (
                ops::REAR_DEFROST_TOGGLE,
                self.supports(M::SetRrDefoggerCmdAvn) && s[w::REAR_DEFROST] >= 0,
            ),
            (ops::POWER_TOGGLE, vr && s[w::FAN] >= 0),
        ] {
            if enabled {
                s[w::OPERABLE] |= 1 << op;
            }
        }
        s
    }
}

#[cfg(test)]
mod hvac_bits_tests {
    use super::*;

    fn base_core() -> ClimateStateCore {
        let mut core = ClimateStateCore::new(DetectedCache::default());
        core.bridge(u64::MAX, 255);
        core.read(&Call::new(M::GetTemperatureUnit, &[]), 1);
        core.read(&Call::new(M::IsNewTempRange, &[]), 1);
        core
    }

    #[test]
    fn operable_carries_hvac_known_and_hvac_on_bits() {
        assert_eq!(dcc4::HVAC_KNOWN, 0x1000_0000);
        assert_eq!(dcc4::HVAC_ON, 0x2000_0000);

        let mut core = base_core();
        // ON 미확인 상태: HVAC_KNOWN=0, HVAC_ON=0 (KR 범위 비트 30만 유지).
        let op_unknown = core.words(1)[w::OPERABLE];
        assert_eq!(op_unknown & (dcc4::HVAC_KNOWN | dcc4::HVAC_ON), 0);
        assert_ne!(op_unknown & (1 << 30), 0);

        // ON=1(공조 켜짐): HVAC_KNOWN=1, HVAC_ON=1.
        core.read(&Call::status(ON), 1.0_f32.to_bits() as i32);
        let op_on = core.words(1)[w::OPERABLE];
        assert_eq!(
            op_on & (dcc4::HVAC_KNOWN | dcc4::HVAC_ON),
            dcc4::HVAC_KNOWN | dcc4::HVAC_ON
        );

        // ON=2(공조 꺼짐): HVAC_KNOWN=1, HVAC_ON=0.
        core.read(&Call::status(ON), 2.0_f32.to_bits() as i32);
        let op_off = core.words(1)[w::OPERABLE];
        assert_eq!(
            op_off & (dcc4::HVAC_KNOWN | dcc4::HVAC_ON),
            dcc4::HVAC_KNOWN
        );

        // ON=0 / 3 / NaN(비정상): 둘 다 0.
        for raw in [0.0_f32, 3.0, f32::NAN] {
            core.read(&Call::status(ON), raw.to_bits() as i32);
            let op_bad = core.words(1)[w::OPERABLE];
            assert_eq!(op_bad & (dcc4::HVAC_KNOWN | dcc4::HVAC_ON), 0);
        }

        // DatcClimate 리스너로 ON=2 / ON=1 수신 시에도 동일하게 반영된다.
        core.listener(E::DatcClimate, [2, 0, 0, 2, 0, 0, 0, 0]);
        assert_eq!(
            core.words(1)[w::OPERABLE] & (dcc4::HVAC_KNOWN | dcc4::HVAC_ON),
            dcc4::HVAC_KNOWN
        );
        core.listener(E::DatcClimate, [1, 0, 1, 2, 0, 0, 0, 0]);
        assert_eq!(
            core.words(1)[w::OPERABLE] & (dcc4::HVAC_KNOWN | dcc4::HVAC_ON),
            dcc4::HVAC_KNOWN | dcc4::HVAC_ON
        );
    }
}
