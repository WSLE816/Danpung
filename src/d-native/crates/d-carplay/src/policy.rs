// SPDX-License-Identifier: GPL-3.0-or-later
//! DCP2 정책 프레임과 세션별 DPL4 승인 상태. 외부 I/O 없이 처리한다.

pub(super) mod producer;
use d_kitkat_rt::abi_generated::{D_CP_LATCH_MAGIC, D_CP_SESSION_VERSION};
use dcp_geometry::{AirPlayDisplaySettings as Display, Basis, GeometryError, Millimeters, Pixels};

const DCP2: u32 = 0x4443_5032;
const AX1: u16 = 1;
const CLIMATE: u16 = 1 << 1;
const THEME: u16 = 1 << 2;
const STANDARD_GUARD: u16 = 1 << 3;
const THEME_GUARD: u16 = 1 << 4;
const SPLIT: u16 = 1 << 5;
/// The OEM wide activity uses the split surface only after the LCD service
/// selected its split physical width. Missing/contradictory samples stay stock.
pub(crate) fn projection_width(panel: i32, current: i32, full: i32, split: i32) -> i32 {
    if panel == 1920 && current == split && split > 0 && split < full {
        1280
    } else {
        panel
    }
}

/// Build only the non-session DCP2 bits. Android's read-only product paths
/// may contain a bare name or a single /system/onebin/ component.
#[cfg(any(target_os = "android", test))]
pub(crate) fn display_flags(target: &[u8], onebin: &[u8], scale: &[u8], dock: &[u8], fps: &[u8], nav_db: &[u8]) -> u16 {
    fn model(raw: &[u8]) -> &[u8] {
        let mut path = raw.trim_ascii();
        while let Some(shorter) = path.strip_suffix(b"/") {
            path = shorter;
        }
        path.strip_prefix(b"/system/onebin/").unwrap_or(path)
    }
    let (left, right) = (model(target), model(onebin));
    let ax1 = if left.is_empty() { right == b"ax1_kr" } else {
        left == b"ax1_kr" && (right.is_empty() || left == right)
    };
    let scale = match scale.trim_ascii() {
        b"85" => 1, b"92" => 2, b"108" => 3, b"115" => 4, _ => 0,
    };
    let dock = match dock.trim_ascii() { b"bottom" => 1, b"left" => 2, _ => 0 };
    let fps = u16::from(fps.trim_ascii() == b"30");
    let nav = match nav_db.trim_ascii() {
        b"3" => 1, b"6" => 2, b"9" => 3, b"12" => 4, _ => 0,
    };
    u16::from(ax1) | (scale << 6) | (dock << 9) | (fps << 11) | (nav << 12)
}

pub const FLAG_SYNC_MAIN_MAP: u16 = 0x8000;
pub const APPEARANCE_POLICY_MASK: u8 = 0x03;
pub const BENCH_WIRE_SHIFT: u8 = 2;
/// DCP2 byte 6 bits 4..6: 세션별 외관 연동 방식.
pub const DIAG_PROFILE_SHIFT: u8 = 4;
pub const DIAG_PROFILE_MASK: u8 = 0x70;

/// 세션 입구에서 한 번 고정한다. 0~4는 S2 전용 지도 대조군, 5·6은 모든 모드에 적용된다.
#[repr(u8)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum DiagProfile {
    /// 기본 후보 D: 센터 7135 독립 협상 + DDP `RequestLayout` `(0,0)`/`(1,1)`, `/info`·티켓은 USER(1).
    Ddp = 0,
    /// 기준 R: r6와 같은 송신(센터 7135 무응답·무송신).
    Reference = 1,
    /// 대조 M0: R + S2 센터 지도 wire setting 0(AUTOMATIC).
    MapAutomatic = 2,
    /// 대조 M2: R + S2 센터 지도 wire setting 2(ALWAYS).
    MapAlways = 3,
    /// D 변형 DA: 폰이 activeComponents를 알리지 않으면 그 키만 생략하고 보낸다.
    DdpLoose = 4,
    /// 전체 모드: 순정 setNightMode와 /info 루트 nightMode만 사용한다.
    SignalOnly = 5,
    /// S0/S1 수동 선택은 센터 UI도 갱신한다. S2는 최초 자동 선언 후 순정 주야간 신호만 사용한다.
    CenterAppearance = 6,
}

impl DiagProfile {
    #[must_use]
    pub const fn from_code(code: u8) -> Option<Self> {
        match code {
            0 => Some(Self::Ddp),
            1 => Some(Self::Reference),
            2 => Some(Self::MapAutomatic),
            3 => Some(Self::MapAlways),
            4 => Some(Self::DdpLoose),
            5 => Some(Self::SignalOnly),
            6 => Some(Self::CenterAppearance),
            _ => None,
        }
    }

    #[must_use]
    pub const fn code(self) -> u8 {
        self as u8
    }

    /// 센터 7135 협상과 DDP `RequestLayout` 송신에 참여하는가.
    #[must_use]
    pub const fn joins_center(self) -> bool {
        matches!(self, Self::Ddp | Self::DdpLoose)
    }

    /// activeComponents 없이도 보낼 수 있는가(DA 전용).
    #[must_use]
    pub const fn active_optional(self) -> bool {
        matches!(self, Self::DdpLoose)
    }

    /// S2 센터 지도(target 1)의 wire setting 대조값. 그 밖의 대상은 항상 기준 설정을 쓴다.
    #[must_use]
    pub const fn center_map_setting(self) -> Option<u8> {
        match self {
            Self::MapAutomatic => Some(0),
            Self::MapAlways => Some(2),
            _ => None,
        }
    }
}
const CASPER_MAX_WIDTH_MM: i32 = 245;
const MIN_HEIGHT_PHYSICAL_MM: i32 = 45;
const MAX_HEIGHT_PHYSICAL_MM: i32 = 400;

/// Bind the transport decision to the same vehicle check as DCore.
#[cfg(any(test, target_os = "android"))]
pub(crate) use d_common::projection_vehicle as initial_tcp_vehicle;

/// The initial transport decision must also work before DCP2 publication.
/// Never select TCP on a wired session or an unconfirmed model.
#[cfg(any(test, target_os = "android"))]
pub(crate) fn initial_tcp(vehicle: bool, wireless: bool) -> bool {
    vehicle && wireless && d_common::CP_STABILITY
}

#[repr(u8)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Dock {
    Auto = 0,
    Bottom = 1,
    Left = 2,
}

impl Dock {
    #[must_use]
    pub const fn status_bar_edge(self) -> Option<u64> {
        match self {
            Self::Auto => None,
            Self::Bottom => Some(1),
            Self::Left => Some(2),
        }
    }
}

fn valid_flags(flags: u16) -> bool {
    ((flags >> 6) & 7) <= 4 && ((flags >> 9) & 3) <= 2 && ((flags >> 12) & 7) <= 4
}

pub(super) fn phone_pref(v: i32) -> i32 {
    if matches!(v, -1..=2 | 9) { v } else { 99 }
}

fn mul_div_round(a: i32, b: i32, d: i32) -> Result<i32, GeometryError> {
    if a <= 0 || b <= 0 || d <= 0 {
        return Err(GeometryError::NonPositiveDimension);
    }
    // 64비트 나눗셈(__udivmoddi4)이 ARM EHABI rust_eh_personality 심볼을 끌어오지 않도록 32비트로 계산한다.
    let ua = u32::try_from(a).map_err(|_| GeometryError::NonPositiveDimension)?;
    let ub = u32::try_from(b).map_err(|_| GeometryError::NonPositiveDimension)?;
    let ud = u32::try_from(d).map_err(|_| GeometryError::NonPositiveDimension)?;
    let num = ua
        .checked_mul(ub)
        .and_then(|p| p.checked_add(ud >> 1))
        .ok_or(GeometryError::UnrepresentableDimension)?;
    let q = num
        .checked_div(ud)
        .ok_or(GeometryError::NonPositiveDimension)?;
    i32::try_from(q.max(1)).map_err(|_| GeometryError::UnrepresentableDimension)
}

const VSP: u8 = 1;
const ALT_SCREEN: u8 = 1 << 1;
pub(crate) const VIEW_AREAS: u8 = 1 << 2;
pub(crate) const UI_SYNC: u8 = 1 << 3;

#[repr(u8)]
#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub enum Mode {
    S0 = 0,
    S1 = 1,
    S2 = 2,
}

impl Mode {
    fn feature_mask(self) -> u8 {
        match self {
            Self::S0 => 0,
            Self::S1 => VSP | VIEW_AREAS,
            Self::S2 => VSP | ALT_SCREEN | VIEW_AREAS | UI_SYNC,
        }
    }

    pub fn active_mask(self) -> u8 {
        match self {
            Self::S0 => 0,
            Self::S1 => 0x01,
            Self::S2 => 0x0d,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Policy {
    pub mode: Mode,
    pub appearance_setting: u8,
    pub car_night: i8,
    pub caps_mask: i32,
    pub screen_width_px: u16,
    pub flags: u16,
    pub ax1_physical_mm_w: u16,
    pub ax1_physical_mm_h: u16,
    pub ui_sync_event: u8,
    pub phone_ui_pref: i8,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PolicyError {
    Length,
    Header,
    Field,
    Path,
}

impl Policy {
    pub fn parse(frame: &[u8]) -> Result<(Self, &str), PolicyError> {
        let (h, path) = frame.split_first_chunk::<24>().ok_or(PolicyError::Length)?;
        if path.len() > 480 || path.len() != usize::from(u16::from_le_bytes([h[22], h[23]])) {
            return Err(PolicyError::Length);
        }
        if u32::from_le_bytes([h[0], h[1], h[2], h[3]]) != DCP2 || h[4] != 2 {
            return Err(PolicyError::Header);
        }
        let mode = match h[5] {
            0 => Mode::S0,
            1 => Mode::S1,
            2 => Mode::S2,
            _ => return Err(PolicyError::Field),
        };
        let policy = Self {
            mode,
            appearance_setting: h[6],
            car_night: h[7] as i8,
            caps_mask: i32::from_le_bytes([h[8], h[9], h[10], h[11]]),
            screen_width_px: u16::from_le_bytes([h[12], h[13]]),
            flags: u16::from_le_bytes([h[14], h[15]]),
            ax1_physical_mm_w: u16::from_le_bytes([h[16], h[17]]),
            ax1_physical_mm_h: u16::from_le_bytes([h[18], h[19]]),
            ui_sync_event: h[20],
            phone_ui_pref: h[21] as i8,
        };
        if (policy.appearance_setting & APPEARANCE_POLICY_MASK) > 2
            || (policy.appearance_setting & !(0x0f | DIAG_PROFILE_MASK)) != 0
            || DiagProfile::from_code((policy.appearance_setting & DIAG_PROFILE_MASK) >> DIAG_PROFILE_SHIFT)
                .is_none()
            || !matches!(policy.car_night, -1..=1)
            || policy.caps_mask < -1
            || (policy.caps_mask > 0x1fff_ffff && policy.caps_mask & 0x18 == 0)
            || !valid_flags(policy.flags)
            || policy.ui_sync_event > 2
            || phone_pref(i32::from(policy.phone_ui_pref)) != i32::from(policy.phone_ui_pref)
        {
            return Err(PolicyError::Field);
        }
        let path = core::str::from_utf8(path).map_err(|_| PolicyError::Path)?;
        if path.as_bytes().contains(&0) {
            return Err(PolicyError::Path);
        }
        Ok((policy, path))
    }

    /// `STANDARD_GUARD`: the standard-mode fuse keeps the session stock, appearance commands included.
    pub const fn standard_guarded(&self) -> bool {
        self.flags & STANDARD_GUARD != 0
    }

    /// Policy tag encoded in DCP2 byte 6 bits 0..1: 0=auto, 1=light, 2=dark.
    pub const fn appearance_policy(&self) -> u8 {
        self.appearance_setting & APPEARANCE_POLICY_MASK
    }

    /// Optional bench wire-setting override encoded in DCP2 byte 6 bits 2..3:
    /// 0 = none (default SETTING_USER=1), 1 = AUTO(0), 2 = USER(1), 3 = ALWAYS(2).
    pub const fn bench_wire_override(&self) -> Option<u8> {
        match (self.appearance_setting >> BENCH_WIRE_SHIFT) & 0x03 {
            1 => Some(0),
            2 => Some(1),
            3 => Some(2),
            _ => None,
        }
    }

    /// DCP2 byte 6 bits 4..6의 비공개 진단 프로필. 범위 밖 값은 `parse`가 거부하므로 여기서는 기본으로 접는다.
    pub const fn diag_profile(&self) -> DiagProfile {
        match DiagProfile::from_code((self.appearance_setting & DIAG_PROFILE_MASK) >> DIAG_PROFILE_SHIFT) {
            Some(p) => p,
            None => DiagProfile::Ddp,
        }
    }

    pub const fn has_forced_appearance(&self) -> bool {
        matches!(self.appearance_policy(), 1 | 2)
    }

    /// Profile 6 uses the explicit polarity for root nightMode in all modes.
    /// Only S0/S1 use the accompanying USER setting for display updates.
    pub(crate) const fn center_request(&self) -> Option<(u8, u8)> {
        if !matches!(self.diag_profile(), DiagProfile::CenterAppearance)
            || self.flags & (STANDARD_GUARD | FLAG_SYNC_MAIN_MAP) != FLAG_SYNC_MAIN_MAP
        {
            return None;
        }
        match self.appearance_policy() {
            1 => Some((0, 1)),
            2 => Some((1, 1)),
            _ => None,
        }
    }

    /// `cp_appearance=auto` in a climate session (S1/S2): DiPO tracks the car's own day/night with
    /// `FLAG_SYNC_MAIN_MAP` under `SETTING_USER (1)`. Stock S0 never sets the flag for auto, so S0 stays untouched.
    pub const fn follows_car_appearance(&self) -> bool {
        self.appearance_policy() == 0
            && (self.flags & FLAG_SYNC_MAIN_MAP) != 0
            && !matches!(self.mode, Mode::S0)
    }

    /// Pinned light/dark in any mode, or auto that follows the car in the admitted S1/S2 `mode`.
    pub fn manages_appearance(&self, mode: Mode) -> bool {
        if self.diag_profile() == DiagProfile::CenterAppearance {
            return mode != Mode::S2 && (mode != Mode::S0 || self.mode == Mode::S0)
                && self.center_request().is_some();
        }
        self.diag_profile() != DiagProfile::SignalOnly
            && (self.has_forced_appearance() || (mode != Mode::S0 && self.follows_car_appearance()))
    }

    /// Profiles 0..5 keep the USER(1) default and any explicit bench override.
    pub const fn default_wire_setting(&self) -> u8 {
        if matches!(self.diag_profile(), DiagProfile::CenterAppearance) {
            return match self.center_request() {
                Some((_, setting)) => setting,
                None => 1,
            };
        }
        match self.bench_wire_override() {
            Some(s) => s,
            None => 1,
        }
    }

    pub fn wire_appearance(
        &self,
        car_night: i8,
        row: Option<(i8, u8)>,
        previous_setting: Option<u8>,
    ) -> (i8, u8) {
        if self.diag_profile() == DiagProfile::CenterAppearance {
            if let Some((n, setting)) = self.center_request() {
                return (n as i8, setting);
            }
            let car = if car_night >= 0 { car_night } else { self.car_night };
            return (car, 1);
        }
        let night = match self.appearance_policy() {
            1 => 0,
            2 => 1,
            _ if car_night >= 0 => car_night,
            _ => row.map_or(self.car_night, |v| v.0),
        };
        let setting = self
            .bench_wire_override()
            .or_else(|| row.map(|v| v.1))
            .or(previous_setting)
            .unwrap_or_else(|| self.default_wire_setting());
        (night, setting)
    }

    fn wide_receiver(&self) -> bool {
        self.screen_width_px == 1920 && self.flags & (AX1 | SPLIT) == 0
    }

    /// /info can carry a smaller active area than the receiver advertised
    /// before SETUP. Restrict this session without mutating the DCP2 mailbox.
    #[cfg(any(test, target_os = "android"))]
    pub(crate) fn for_display(mut self, full: bool) -> Self {
        if !full || !self.wide_receiver() {
            self.mode = Mode::S0;
            self.caps_mask = -1;
            self.flags &= !(CLIMATE | THEME);
        }
        self
    }

    pub fn session_identity_requested(&self, wireless: bool) -> bool {
        if !wireless || !self.wide_receiver() || self.flags & (CLIMATE | STANDARD_GUARD) != CLIMATE {
            return false;
        }
        // S1(무자산 VSP)은 CarPlayStartSession(0x4301)을 보내지 않으므로 차량 식별도 요청하지 않는다.
        self.mode == Mode::S2 && self.flags & (THEME | THEME_GUARD) == THEME
    }

    pub fn admission(&self, wireless: bool, ready: bool) -> Mode {
        if !wireless
            || !self.wide_receiver()
            || !ready
            || self.caps_mask < 0
            || self.flags & (CLIMATE | STANDARD_GUARD) != CLIMATE
        {
            return Mode::S0;
        }
        if self.flags & (THEME | THEME_GUARD) == THEME {
            self.mode
        } else {
            self.mode.min(Mode::S1)
        }
    }

    pub fn scale_percent(&self) -> u16 {
        match (self.flags >> 6) & 7 {
            1 => 85,
            2 => 92,
            3 => 108,
            4 => 115,
            _ => 100,
        }
    }

    pub fn dock(&self) -> Dock {
        match (self.flags >> 9) & 3 {
            1 => Dock::Bottom,
            2 => Dock::Left,
            _ => Dock::Auto,
        }
    }

    pub fn max_fps(&self) -> u8 {
        if (self.flags >> 11) & 1 != 0 {
            30
        } else {
            60
        }
    }

    pub fn nav_db_code(&self) -> u8 {
        match (self.flags >> 12) & 7 {
            c @ 0..=4 => c as u8,
            _ => 0,
        }
    }

    pub fn nav_db(&self) -> u8 {
        match self.nav_db_code() {
            1 => 3,
            2 => 6,
            3 => 9,
            4 => 12,
            _ => 0,
        }
    }

    pub(crate) fn has_custom_geometry(&self) -> bool {
        self.scale_percent() != 100 || self.dock() != Dock::Auto || self.max_fps() != 60
    }

    pub fn has_custom_display(&self) -> bool {
        self.has_custom_geometry()
            || self.has_forced_appearance()
            || (matches!(self.diag_profile(), DiagProfile::SignalOnly | DiagProfile::CenterAppearance)
                && matches!(self.car_night, 0 | 1))
    }

    pub fn lightweight_s0_active(&self, wireless: bool) -> bool {
        wireless && (self.flags & STANDARD_GUARD) == 0 && self.has_custom_display()
    }

    // A physical size alone can leave the phone drawing at 100%. Supply
    // one explicit side-dock view when a custom size was requested.
    pub(crate) fn lightweight_edge(&self) -> Option<u64> {
        match self.dock() {
            Dock::Auto if self.scale_percent() != 100 => Dock::Left.status_bar_edge(),
            dock => dock.status_bar_edge(),
        }
    }

    pub fn lightweight_s0_view_areas(&self, wireless: bool) -> bool {
        self.lightweight_s0_active(wireless) && self.lightweight_edge().is_some()
    }

    /// 와이드 S2에서는 하단 공조와 독이 겹치지 않도록 독을 운전석 쪽으로 고정한다.
    /// S2 요청이 S1으로 내려갈 수 있으므로 실제 모드로 판단하고 저장한 독 위치는 바꾸지 않는다.
    pub(crate) fn session_dock(&self, mode: Mode) -> Dock {
        if mode == Mode::S2 && self.wide_receiver() { Dock::Left } else { self.dock() }
    }

    /// S1/S2 `/info` `viewAreas`와 기능 SETUP `VIEW_AREAS`(bit 2)가 함께 따르는 판정.
    pub fn themed_view_area_edge(&self, mode: Mode) -> Option<u64> {
        match self.session_dock(mode) {
            Dock::Auto => (!self.is_ax1(Pixels { width: 0, height: 0 })).then_some(1),
            dock => dock.status_bar_edge(),
        }
    }

    /// S1/S2 입구에서 승인할 기능 비트. `themed_view_area_edge(mode)`가 없으면 `VIEW_AREAS`를 뺀다.
    pub fn themed_feature_mask(&self, mode: Mode) -> u8 {
        let mask = mode.feature_mask();
        if self.themed_view_area_edge(mode).is_some() {
            mask
        } else {
            mask & !VIEW_AREAS
        }
    }

    pub fn is_ax1(&self, maximum: Pixels) -> bool {
        self.flags & AX1 != 0
            || (1..=1280).contains(&self.screen_width_px)
            || (self.screen_width_px == 0 && (1..=1280).contains(&maximum.width))
    }

    pub fn appearance_active_mask(&self, mode: Mode) -> u8 {
        if self.diag_profile() == DiagProfile::CenterAppearance {
            return u8::from(self.manages_appearance(mode)); // S0/S1 center UI only
        }
        if self.diag_profile() == DiagProfile::SignalOnly {
            return 0;
        }
        let base = mode.active_mask();
        if mode == Mode::S0 && self.has_forced_appearance() {
            0x03
        } else if (self.flags & FLAG_SYNC_MAIN_MAP) != 0 && self.manages_appearance(mode) {
            base | 0x02
        } else {
            base
        }
    }

    pub fn allows_s0_appearance(&self, wireless: bool) -> bool {
        wireless && self.mode == Mode::S0 && self.flags & STANDARD_GUARD == 0
    }

    fn ax1_physical_base(
        &self,
        current: Pixels,
        maximum: Pixels,
        default_mm: Millimeters,
    ) -> Result<Millimeters, GeometryError> {
        // 실제 DCP2 생산자는 명시 치수 없이 전체 패널 폭을 게시한다. OEM이 높이를 유지하고
        // 표시 폭만 줄인 분할 화면에서는 그 높이의 물리 치수를 기준으로 삼는다.
        let split = self.flags & SPLIT != 0
            || (current.width > 0
                && current.width < maximum.width
                && current.height > 0
                && current.height == maximum.height);
        let (basis, configured, default) = if split {
            (Basis::Height, self.ax1_physical_mm_h, default_mm.height)
        } else {
            (Basis::Width, self.ax1_physical_mm_w, default_mm.width)
        };
        let (other_basis, other_configured) = if split {
            (Basis::Width, self.ax1_physical_mm_w)
        } else {
            (Basis::Height, self.ax1_physical_mm_h)
        };
        let reference = if configured != 0 {
            Display::sanitize_width_physical_mm(i32::from(configured))
        } else if other_configured != 0 {
            // 한 축만 지정한 경우 전체 화면 비율로 현재 기준 축의 참조값을 구한다.
            let mm = Display::resolve_physical_size_mm(
                maximum,
                maximum,
                Display::sanitize_width_physical_mm(i32::from(other_configured)),
                other_basis,
            )?;
            if split {
                mm.height
            } else {
                mm.width
            }
        } else {
            Display::sanitize_width_physical_mm(default)
        };
        let mut mm = Display::resolve_physical_size_mm(current, maximum, reference, basis)?;
        if configured != 0 && other_configured != 0 {
            let other = Display::resolve_physical_size_mm(
                current,
                maximum,
                Display::sanitize_width_physical_mm(i32::from(other_configured)),
                other_basis,
            )?;
            if split {
                mm.width = other.width;
            } else {
                mm.height = other.height;
            }
        }
        Ok(mm)
    }

    fn unscaled_height_mm(
        &self,
        ax1: bool,
        current: Pixels,
        maximum: Pixels,
        default_mm: Millimeters,
    ) -> Result<i32, GeometryError> {
        if current.width <= 0
            || current.height <= 0
            || maximum.width <= 0
            || maximum.height <= 0
        {
            return Err(GeometryError::NonPositiveDimension);
        }
        if ax1 {
            if self.ax1_physical_mm_h != 0 {
                return Ok(i32::from(self.ax1_physical_mm_h)
                    .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM));
            }
            if self.ax1_physical_mm_w != 0 {
                return Ok(Display::resolve_physical_size_mm(
                    maximum,
                    maximum,
                    Display::sanitize_width_physical_mm(i32::from(self.ax1_physical_mm_w)),
                    Basis::Width,
                )?
                .height
                .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM));
            }
            if default_mm.height > 0 {
                return Ok(default_mm
                    .height
                    .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM));
            }
            if default_mm.width > 0 {
                return Ok(
                    mul_div_round(default_mm.width.clamp(100, 400), maximum.height, maximum.width)?
                        .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM),
                );
            }
            return Ok(Display::resolve_physical_size_mm(
                maximum,
                maximum,
                Display::sanitize_width_physical_mm(0),
                Basis::Width,
            )?
            .height
            .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM));
        }
        if default_mm.height > 0 {
            Ok(default_mm
                .height
                .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM))
        } else if default_mm.width > 0 {
            Ok(mul_div_round(default_mm.width, current.height, current.width)?
                .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM))
        } else {
            Ok(110)
        }
    }

    fn scaled_physical(
        &self,
        ax1: bool,
        current: Pixels,
        maximum: Pixels,
        default_mm: Millimeters,
    ) -> Result<Millimeters, GeometryError> {
        let base_h = self.unscaled_height_mm(ax1, current, maximum, default_mm)?;
        let scale_pct = i32::from(self.scale_percent());
        let scaled_h = mul_div_round(base_h, 100, scale_pct)?
            .clamp(MIN_HEIGHT_PHYSICAL_MM, MAX_HEIGHT_PHYSICAL_MM);
        let mut mm = Display::resolve_physical_size_mm(
            current,
            maximum,
            scaled_h,
            Basis::Height,
        )?;
        if ax1 {
            let full =
                Display::resolve_physical_size_mm(maximum, maximum, mm.height, Basis::Height)?;
            if full.width > CASPER_MAX_WIDTH_MM {
                let clamped_h =
                    mul_div_round(CASPER_MAX_WIDTH_MM, maximum.height, maximum.width)?;
                let clamped_w =
                    mul_div_round(clamped_h, current.width, current.height)?.min(CASPER_MAX_WIDTH_MM);
                mm = Millimeters {
                    width: clamped_w,
                    height: clamped_h,
                };
            }
        }
        Ok(mm)
    }

    /// 반환한 한 쌍을 displays[0]과 displayPanels[0]의 물리 치수에 함께 적용한다.
    /// current는 순정 displays[0] 픽셀, maximum은 분할 전 전체 픽셀이다.
    pub fn ax1_physical(
        &self,
        admitted: Mode,
        current: Pixels,
        maximum: Pixels,
        default_mm: Millimeters,
    ) -> Result<Option<Millimeters>, GeometryError> {
        if admitted == Mode::S0 || !self.is_ax1(maximum) {
            return Ok(None);
        }
        if self.scale_percent() == 100 {
            self.ax1_physical_base(current, maximum, default_mm).map(Some)
        } else {
            self.scaled_physical(true, current, maximum, default_mm).map(Some)
        }
    }

    /// 전 차종(AX1 및 1920x720 와이드)의 가상 물리 치수 계산.
    /// `allow_s0`가 참이면 경량 S0 오버레이에서 `cp_scale != 100`일 때도 계산한다.
    pub fn display_physical(
        &self,
        admitted: Mode,
        allow_s0: bool,
        current: Pixels,
        maximum: Pixels,
        default_mm: Millimeters,
    ) -> Result<Option<Millimeters>, GeometryError> {
        if admitted == Mode::S0 && !allow_s0 {
            return Ok(None);
        }
        let ax1 = self.is_ax1(maximum);
        if self.scale_percent() != 100 {
            self.scaled_physical(ax1, current, maximum, default_mm).map(Some)
        } else if ax1 && admitted != Mode::S0 {
            self.ax1_physical_base(current, maximum, default_mm).map(Some)
        } else {
            Ok(None)
        }
    }
}

/// 세션 입구를 처음 정한 요청. 0은 아직 정하지 않음이다.
pub const ORDER_NONE: u8 = 0;
/// 실차·LIVI·CPUL 와이어 순서: 기능 SETUP(offer) → GET /info.
pub const ORDER_SETUP_FIRST: u8 = 1;
/// 구형 순서: GET /info → 기능 SETUP.
pub const ORDER_INFO_FIRST: u8 = 2;

/// 호출자는 개별 연결마다 새 래치를 보관한다. 종료된 연결의 승인값을 재사용하지 않는다.
#[derive(Debug)]
pub struct SessionLatch {
    pub magic: u32,
    pub version: u32,
    mode: Mode,
    entered: bool,
    negotiated: bool,
    revoked: bool,
    features: u8,
    caps_mask: i32,
    order: u8,
    offer: Option<u8>,
    /// 세션 입구에서 한 번 고정한 진단 프로필 코드(`DiagProfile`). 이후 정책 변경은 다음 세션부터 적용된다.
    profile: u8,
}

impl SessionLatch {
    pub const fn new() -> Self {
        Self {
            magic: D_CP_LATCH_MAGIC,
            version: D_CP_SESSION_VERSION,
            mode: Mode::S0,
            entered: false,
            negotiated: false,
            revoked: false,
            features: 0,
            caps_mask: -1,
            order: ORDER_NONE,
            offer: None,
            profile: 0,
        }
    }

    /// 지도 대조군은 S2에서만 유효하다. 신호 전용은 S0/S1 및 강등 시에도 유지한다.
    pub fn diag_profile(&self) -> DiagProfile {
        if self.mode == Mode::S2 || self.profile == DiagProfile::SignalOnly.code()
            || self.profile == DiagProfile::CenterAppearance.code() {
            DiagProfile::from_code(self.profile).unwrap_or(DiagProfile::Ddp)
        } else {
            DiagProfile::Ddp
        }
    }

    /// 세션 도중 DCP2가 교체되어도 프로필은 입구와 일치시킨다. 주야간 값과 수동 선택은 계속 갱신한다.
    #[cfg(any(test, target_os = "android",
              all(feature = "host-ffi", target_os = "linux", target_pointer_width = "64")))]
    pub(crate) fn display_policy(&self, mut policy: Policy) -> Policy {
        if self.entered {
            policy.appearance_setting = (policy.appearance_setting & !DIAG_PROFILE_MASK)
                | (self.diag_profile().code() << DIAG_PROFILE_SHIFT);
            if self.diag_profile() == DiagProfile::CenterAppearance
                && (self.revoked || (self.mode == Mode::S0 && policy.mode != Mode::S0))
            {
                policy.flags &= !FLAG_SYNC_MAIN_MAP;
            }
        }
        policy
    }

    /// S2 센터 지도(target 1)에 쓸 wire setting 대조값(M0/M2). 그 밖의 경우 `None`.
    pub fn center_map_setting(&self) -> Option<u8> {
        self.diag_profile().center_map_setting()
    }

    pub fn mode(&self) -> Mode {
        self.mode
    }

    /// 입구를 정한 요청 순서(ORDER_*).
    pub fn order(&self) -> u8 {
        self.order
    }

    /// 마지막 기능 SETUP이 제시한 기능 비트. 기능 SETUP 전에는 None이다.
    pub fn offer(&self) -> Option<u8> {
        self.offer
    }

    /// 기능 SETUP에서 응답에 실은 enabledFeatures 비트. 협상 전에는 None이다.
    pub fn approved(&self) -> Option<u8> {
        self.negotiated.then_some(self.features)
    }

    fn mark(&mut self, order: u8) {
        if self.order == ORDER_NONE {
            self.order = order;
        }
    }

    fn lower(&mut self, admitted: Mode) {
        self.mode = self.mode.min(admitted);
        self.features &= self.mode.feature_mask();
    }

    pub fn caps(&self) -> Option<i32> {
        (self.mode != Mode::S0 && self.caps_mask >= 0).then_some(self.caps_mask)
    }

    /// Before the first feature SETUP, /info can describe an optional view.
    /// A missing bit in an actual offer or a revoked session must win.
    #[cfg(any(test, target_os = "android"))]
    pub(crate) fn info_features(&self) -> u8 {
        if self.mode != Mode::S0 {
            return self.features;
        }
        if self.revoked { return 0; }
        self.offer.unwrap_or(VIEW_AREAS) & VIEW_AREAS
    }

    pub fn features(&self) -> u8 {
        self.features
    }

    pub fn revoke(&mut self) {
        self.entered = true;
        self.revoked = true;
        self.mode = Mode::S0;
        self.features = 0;
    }

    /// 정책 없이 /info에 도달한 세션은 순정(S0)으로 닫는다.
    pub fn revoke_at_info(&mut self) {
        self.mark(ORDER_INFO_FIRST);
        self.revoke();
    }

    /// SETUP에서 이미 승인한 세션은 그 승인을 유지하고 낮추기만 한다.
    pub fn on_info(&mut self, policy: &Policy, wireless: bool, ready: bool) -> Mode {
        let mode = policy.admission(wireless, ready);
        self.mark(ORDER_INFO_FIRST);
        if self.entered {
            let keep_s0_view_areas = !self.revoked
                && self.mode == Mode::S0
                && self.features == VIEW_AREAS
                && policy.lightweight_s0_view_areas(wireless);
            self.lower(mode);
            if keep_s0_view_areas {
                self.features = VIEW_AREAS;
            }
        } else {
            self.entered = true;
            self.mode = mode;
            self.caps_mask = policy.caps_mask;
            self.features = policy.themed_feature_mask(mode);
            self.profile = policy.diag_profile().code();
        }
        self.mode
    }

    /// 이미 광고한 기능만 유지한다. SETUP 전에 준비가 해제되면 그 세션을 다시 승격하지 않는다.
    pub fn restrict(&mut self, latest: Option<&Policy>) {
        self.lower(latest.map_or(Mode::S0, |p| p.admission(true, true)));
    }

    /// 키 생략과 잘못된 타입은 None, 명시적 빈 배열은 Some(0)이다.
    /// 기능 키가 없는 SETUP(스트림 SETUP 등)은 입구를 정하지 않고, 이미 정한 세션은 최신 정책으로
    /// 낮추기만 한다. /info보다 먼저 온 기능 SETUP(실차 순서)은 여기서 입구 승인을 정한다.
    pub fn on_setup(&mut self, policy: Option<&Policy>, wireless: bool, offer: Option<u8>) -> Option<u8> {
        let admitted = policy.map_or(Mode::S0, |p| p.admission(wireless, true));
        let Some(offered) = offer else {
            if self.entered {
                let keep_s0_view_areas = !self.revoked
                    && self.mode == Mode::S0
                    && self.features == VIEW_AREAS
                    && policy.is_some_and(|p| p.lightweight_s0_view_areas(wireless));
                self.lower(admitted);
                if keep_s0_view_areas {
                    self.features = VIEW_AREAS;
                }
            }
            return None;
        };
        self.offer = Some(offered);
        if self.entered {
            self.lower(admitted);
        } else {
            self.entered = true;
            self.mark(ORDER_SETUP_FIRST);
            self.mode = admitted;
            self.caps_mask = policy.map_or(-1, |p| p.caps_mask);
            self.features = policy.map_or(0, |p| p.themed_feature_mask(admitted));
            self.profile = policy.map_or(0, |p| p.diag_profile().code());
        }
        let s0_view_areas = !self.revoked
            && policy.is_some_and(|p| p.lightweight_s0_view_areas(wireless))
            && (offered & VIEW_AREAS) != 0;
        if self.mode == Mode::S0 {
            if s0_view_areas {
                self.negotiated = true;
                self.features = VIEW_AREAS;
                return Some(VIEW_AREAS);
            }
            return None;
        }
        self.negotiated = true;
        self.features &= offered;
        if self.features & VSP == 0 {
            self.mode = Mode::S0;
            if s0_view_areas {
                self.features = VIEW_AREAS;
                return Some(VIEW_AREAS);
            }
        } else if self.features & ALT_SCREEN == 0 {
            self.mode = self.mode.min(Mode::S1);
        }
        self.features &= self.mode.feature_mask();
        Some(self.features)
    }

    /// A requested S2 identity alone does not grant the optional vehicle page.
    #[cfg(any(test, target_os = "android"))]
    pub(crate) fn vehicle_demo_authorized(&self, requested: bool) -> bool {
        requested && self.mode == Mode::S2 && self.accepts_port(7130) && self.accepts_port(7132)
    }

    pub fn accepts_port(&self, port: u16) -> bool {
        if !self.negotiated {
            return false;
        }
        match port {
            7130 | 7131 => self.features & VSP != 0,
            7132 => self.features & ALT_SCREEN != 0,
            7135 => self.features & UI_SYNC != 0,
            _ => false,
        }
    }
}

impl Default for SessionLatch {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn policy() -> Policy {
        Policy {
            mode: Mode::S2,
            appearance_setting: 0,
            car_night: -1,
            caps_mask: 0,
            screen_width_px: 1920,
            flags: CLIMATE | THEME,
            ax1_physical_mm_w: 0,
            ax1_physical_mm_h: 0,
            ui_sync_event: 0,
            phone_ui_pref: -1,
        }
    }

    #[test]
    fn initial_tcp_requires_exact_registered_product_and_active_model() {
        for (direct, shared, active) in [
            ("NEEV", "ECOHMC", "neev_kr"),
            ("AX1", "HYUNDAI", "ax1_kr"),
            ("NX4", "HYUNDAI", "nx4_kr"),
            ("CEEV", "ECOHMCSE", "ceev_kr"),
            ("CVEV", "ECOKMC", "cvev_kr"),
        ] {
            for build in ["V039.001.260902", "V040.001.261103"] {
                let supported = match direct {
                    "CVEV" => build.starts_with("V040"),
                    _ => true,
                };
                for family in [direct, shared] {
                    for variant in ["0000", "S5W_M"] {
                        let name = std::format!("{family}.KOR.{variant}.{build}");
                        let fw = name.as_bytes();
                        let dir = std::format!("/system/onebin/{active}");
                        let slash = std::format!("{dir}/");
                        for model in [active.as_bytes(), dir.as_bytes(), slash.as_bytes()] {
                            assert_eq!(initial_tcp_vehicle(fw, model, b""), supported);
                            assert_eq!(initial_tcp_vehicle(fw, b"", model), supported);
                            assert_eq!(initial_tcp_vehicle(fw, model, active.as_bytes()), supported);
                            for bad in ["neev_kr", "ax1_kr", "ceev_kr", "nx4_kr", "cvev_kr", "/system/onebin/", "other_kr"] {
                                if active != bad {
                                    assert!(!initial_tcp_vehicle(fw, model, bad.as_bytes()));
                                    assert!(!initial_tcp_vehicle(fw, bad.as_bytes(), model));
                                }
                            }
                        }
                        assert!(!initial_tcp_vehicle(fw, b"", b""));
                    }
                }
            }
        }
        for name in ["", "NEEV.KOR.0000.V039.001.261103", "NEEV.KOR.0000.V040.001.261104",
                     "AX1.KOR.0000.V040.001.261103", "NEEV.KOR.0000.V040.001.261103x",
                     "NEEV.KOR.0000.V041.001.261103", "NEEV.KOR.ABCD.V040.001.261103",
                     "NEEV.USA.0000.V040.001.261103", "OTHER.KOR.0000.V039.001.260902"] {
            assert!(!initial_tcp_vehicle(name.as_bytes(), b"neev_kr", b""));
        }
    }

    #[test]
    fn active_tcp_must_work_without_climate_features() {
        // No session latch, policy, capability list or feature offer is required.
        for vehicle in [false, true] {
            for wireless in [false, true] {
                assert_eq!(initial_tcp(vehicle, wireless), vehicle && wireless);
            }
        }
    }

    #[test]
    fn initial_tcp_has_no_saved_override() {
        let source = include_str!("arm/link.rs");
        assert!(!source.contains(d_common::contract_generated::settings::CP_STABILITY.property));
    }

    #[test]
    fn dcp2_little_endian_and_exact_utf8_path() -> Result<(), PolicyError> {
        let mut frame = [
            0x32, 0x50, 0x43, 0x44, 2, 2, 1, 255, 0x78, 0x56, 0x34, 0x12, 0, 5, 0x27, 0, 44, 1,
            125, 0, 2, 99, 4, 0, b'/', 0xed, 0x95, 0x9c,
        ];
        let (p, path) = Policy::parse(&frame)?;
        assert_eq!(p.mode, Mode::S2);
        assert_eq!(p.caps_mask, 0x12345678);
        assert_eq!((p.screen_width_px, p.flags), (1280, 0x27));
        assert_eq!((p.ax1_physical_mm_w, p.ax1_physical_mm_h), (300, 125));
        assert_eq!((p.car_night, p.appearance_setting), (-1, 1));
        assert_eq!((p.ui_sync_event, p.phone_ui_pref), (2, 99));
        assert_eq!(path, "/한");
        for end in 0..frame.len() {
            assert_eq!(
                Policy::parse(frame.get(..end).ok_or(PolicyError::Length)?),
                Err(PolicyError::Length)
            );
        }
        for (at, bad) in [
            (0, b'D'),
            (4, 1),
            (5, 3),
            (6, 3),
            (7, 2),
            (15, 0x06),
            (15, 0x50),
            (20, 3),
            (21, 3),
            (22, 0),
            (24, 0),
            (25, 0xff),
        ] {
            let mut invalid = frame;
            *invalid.get_mut(at).ok_or(PolicyError::Length)? = bad;
            assert!(Policy::parse(&invalid).is_err(), "offset {at}");
        }
        frame[8..12].copy_from_slice(&0x1fff_ffffi32.to_le_bytes());
        assert!(Policy::parse(&frame).is_ok());
        frame[8..12].copy_from_slice(&0x6000_0018i32.to_le_bytes());
        assert!(Policy::parse(&frame).is_ok());
        frame[8..12].copy_from_slice(&0x2000_0000i32.to_le_bytes());
        assert_eq!(Policy::parse(&frame), Err(PolicyError::Field));
        frame[11] = 0x80;
        assert_eq!(Policy::parse(&frame), Err(PolicyError::Field));
        let mut boundary = [b'x'; 505];
        let (head, _) = boundary
            .split_first_chunk_mut::<24>()
            .ok_or(PolicyError::Length)?;
        head.copy_from_slice(frame.first_chunk::<24>().ok_or(PolicyError::Length)?);
        head[11] = 0;
        head[22] = 0xe0;
        head[23] = 1;
        assert_eq!(
            Policy::parse(boundary.get(..504).ok_or(PolicyError::Length)?)?
                .1
                .len(),
            480
        );
        boundary[22] = 0xe1;
        assert_eq!(Policy::parse(&boundary), Err(PolicyError::Length));
        Ok(())
    }

    #[test]
    fn modes_require_wireless_ready_caps_and_guards_for_every_screen() {
        for width in [0, 800, 960, 1200, 1280, 1920] {
            for (flags, mode) in [
                (0, Mode::S0),
                (THEME, Mode::S0),
                (CLIMATE, Mode::S1),
                (CLIMATE | THEME, Mode::S2),
                (CLIMATE | THEME | THEME_GUARD, Mode::S1),
                (CLIMATE | THEME | STANDARD_GUARD, Mode::S0),
            ] {
                let mut p = policy();
                p.screen_width_px = width;
                p.flags = flags;
                assert_eq!(p.admission(false, true), Mode::S0);
                assert_eq!(p.admission(true, false), Mode::S0);
                assert_eq!(p.admission(true, true), if width == 1920 { mode } else { Mode::S0 });
                if width != 1920 {
                    assert!(!p.session_identity_requested(true));
                }
                p.caps_mask = -1;
                assert_eq!(p.admission(true, true), Mode::S0);
            }
        }
    }

    #[test]
    fn split_or_compact_never_promotes_before_or_after_info() {
        for flag in [AX1, SPLIT, AX1 | SPLIT] {
            let full = policy();
            let mut limited = full;
            limited.flags |= flag;
            assert!(!limited.session_identity_requested(true));
            for setup_first in [false, true] {
                let mut latch = SessionLatch::new();
                if setup_first {
                    assert_eq!(latch.on_setup(Some(&limited), true, Some(15)), None);
                }
                assert_eq!(latch.on_info(&limited, true, true), Mode::S0);
                assert_eq!(latch.on_setup(Some(&limited), true, Some(15)), None);
                assert!(latch.caps().is_none());
                assert_eq!(latch.on_info(&full, true, true), Mode::S0);
                assert_eq!(SessionLatch::new().on_info(&full, true, true), Mode::S2);
            }
        }
        let p = policy();
        let mut first = SessionLatch::new();
        assert_eq!(first.on_setup(Some(&p), true, Some(15)), Some(15));
        let restricted = p.for_display(false);
        assert_eq!(first.on_info(&restricted, true, true), Mode::S0);
        assert_eq!(first.features(), 0);
        assert!(!restricted.session_identity_requested(true));
        assert_eq!(first.on_setup(Some(&p), true, Some(15)), None);
        assert_eq!(p.for_display(true), p);
    }

    #[test]
    fn session_keeps_first_admitted_layout_after_live_selection_changes() {
        let mut p=policy();
        p.caps_mask=0x1234;
        let mut c=SessionLatch::new();
        assert_eq!(c.on_info(&p,true,true),Mode::S2);
        assert_eq!(c.on_setup(Some(&p),true,Some(15)),Some(15));
        p.caps_mask=0;
        assert_eq!(c.on_info(&p,true,true),Mode::S2);
        c.restrict(Some(&p));
        assert_eq!(c.on_setup(Some(&p),true,Some(15)),Some(15));
        assert_eq!(c.caps(),Some(0x1234));
        let mut d=SessionLatch::new();
        assert_eq!(d.on_info(&p,true,true),Mode::S2);
        assert_eq!(d.caps(),Some(0));
        p.caps_mask = -1;
        c.restrict(Some(&p));
        assert_eq!(c.caps(),None);
        assert_eq!(c.on_setup(Some(&p),true,Some(15)),None);
    }

    #[test]
    fn dpl4_entry_and_setup_approval_only_decrease() {
        let p = policy();
        // 기능 키가 없는 SETUP은 입구를 오염시키지 않는다.
        let mut plain = SessionLatch::new();
        assert_eq!(plain.on_setup(Some(&p), true, None), None);
        assert_eq!((plain.mode(), plain.order(), plain.offer()), (Mode::S0, ORDER_NONE, None));
        assert_eq!(plain.on_info(&p, true, true), Mode::S2);
        assert_eq!(plain.order(), ORDER_INFO_FIRST);
        // 기능 SETUP이 먼저 오면 그 자리에서 입구를 정하고 뒤의 /info는 낮추기만 한다.
        for (offer, approved, mode) in [(0, Some(0), Mode::S0), (1, Some(1), Mode::S1), (5, Some(5), Mode::S1),
                                        (7, Some(7), Mode::S2), (15, Some(15), Mode::S2)] {
            let mut early = SessionLatch::new();
            assert_eq!(early.on_setup(Some(&p), true, Some(offer)), approved, "offer {offer}");
            assert_eq!(early.order(), ORDER_SETUP_FIRST);
            assert_eq!(early.on_info(&p, true, true), mode, "offer {offer}");
            assert_eq!(early.order(), ORDER_SETUP_FIRST);
        }
        // 정책이 없거나 유선이면 SETUP-first도 순정에 머문다. 이후 /info가 승격하지 않는다.
        for (policy, wireless) in [(None, true), (Some(&p), false)] {
            let mut stock = SessionLatch::new();
            assert_eq!(stock.on_setup(policy, wireless, Some(15)), None);
            assert_eq!(stock.on_info(&p, true, true), Mode::S0);
            assert_eq!(stock.approved(), None);
        }
        let mut lost = SessionLatch::new();
        assert_eq!(lost.on_info(&p, true, true), Mode::S2);
        let mut unready = p;
        unready.caps_mask = -1;
        lost.restrict(Some(&unready));
        assert_eq!(lost.on_setup(Some(&p), true, Some(15)), None);
        assert_eq!(lost.on_info(&p, true, true), Mode::S0);
        let mut waiting = SessionLatch::new();
        assert_eq!(waiting.on_info(&p, true, false), Mode::S0);
        assert_eq!(waiting.on_info(&p, true, true), Mode::S0);
        let mut session = SessionLatch::new();
        assert_eq!((session.magic, session.version), (0x4450_4c34, 4));
        assert_eq!(session.on_info(&p, true, true), Mode::S2);
        assert!(!session.accepts_port(7130));
        assert!(!session.vehicle_demo_authorized(true), "requested S2 before negotiation");
        assert_eq!(session.on_setup(Some(&p), true, Some(15)), Some(15));
        assert!(!session.vehicle_demo_authorized(false));
        assert!(session.vehicle_demo_authorized(true));
        assert_eq!(session.mode().active_mask(), 0x0d);
        for port in [7130, 7131, 7132, 7135] {
            assert!(session.accepts_port(port));
        }
        assert_eq!(session.on_setup(Some(&p), true, None), None);
        assert_eq!(session.mode(), Mode::S2);
        assert_eq!(session.on_setup(Some(&p), true, Some(7)), Some(7));
        assert!(!session.accepts_port(7135));
        assert_eq!(session.on_setup(Some(&p), true, Some(13)), Some(5));
        assert_eq!(session.mode().active_mask(), 1);
        assert!(session.accepts_port(7130) && session.accepts_port(7131));
        assert!(!session.vehicle_demo_authorized(true), "S1 still has VS but lost ALT_SCREEN");
        assert!(!session.accepts_port(7132) && !session.accepts_port(7135));
        assert_eq!(session.on_info(&p, true, true), Mode::S1);
        assert_eq!(session.on_setup(Some(&p), true, Some(15)), Some(5));
        assert_eq!(session.on_setup(Some(&p), true, Some(0)), Some(0));
        assert_eq!(session.mode(), Mode::S0);
        assert!(!session.accepts_port(7130));
        assert_eq!(session.on_setup(Some(&p), true, Some(15)), None);
    }

    /// 실차 s000051·LIVI(stack/tests.rs vehicle_state 시험)·CPUL의 실제 순서 SETUP(offer=15) → GET /info.
    #[test]
    fn setup_first_offer_15_admits_ultra_and_standard_and_info_keeps_it() {
        for (flags, mode, en) in [(CLIMATE | THEME, Mode::S2, 15), (CLIMATE, Mode::S1, 5),
                                  (CLIMATE | THEME | THEME_GUARD, Mode::S1, 5)] {
            let mut p = policy();
            p.flags = flags;
            p.caps_mask = 0x0123;
            let mut latch = SessionLatch::new();
            assert_eq!(latch.on_setup(Some(&p), true, Some(15)), Some(en));
            assert_eq!((latch.mode(), latch.approved(), latch.offer()), (mode, Some(en), Some(15)));
            assert!(latch.accepts_port(7130) && latch.accepts_port(7131));
            assert_eq!(latch.accepts_port(7132), mode == Mode::S2);
            assert_eq!(latch.accepts_port(7135), mode == Mode::S2);
            // 스트림 SETUP(기능 키 없음)은 승인을 바꾸지 않는다.
            assert_eq!(latch.on_setup(Some(&p), true, None), None);
            assert_eq!(latch.on_info(&p, true, true), mode);
            assert_eq!((latch.features(), latch.caps()), (en, Some(0x0123)));
            assert_eq!(latch.order(), ORDER_SETUP_FIRST);
        }
        // /info → SETUP 구형 순서도 같은 결과다.
        let p = policy();
        let mut legacy = SessionLatch::new();
        assert_eq!(legacy.on_info(&p, true, true), Mode::S2);
        assert_eq!(legacy.on_setup(Some(&p), true, Some(15)), Some(15));
        assert_eq!((legacy.order(), legacy.approved()), (ORDER_INFO_FIRST, Some(15)));
        // SETUP 도중 정책이 사라지면 이미 승인한 세션도 낮춘다.
        let mut revoked = SessionLatch::new();
        assert_eq!(revoked.on_setup(Some(&p), true, Some(15)), Some(15));
        assert_eq!(revoked.on_setup(None, true, None), None);
        assert_eq!(revoked.mode(), Mode::S0);
        let mut closed = SessionLatch::new();
        closed.revoke_at_info();
        assert_eq!((closed.order(), closed.on_setup(Some(&p), true, Some(15))), (ORDER_INFO_FIRST, None));
    }

    #[test]
    fn ax1_reduced_width_uses_stock_height_with_production_policy() -> Result<(), GeometryError> {
        let mut p = policy();
        p.flags = AX1 | CLIMATE;
        p.screen_width_px = 1280;
        let panel = Pixels { width: 1280, height: 720 };
        let split = Pixels { width: 960, height: 720 };
        let stock = Millimeters { width: 213, height: 119 };
        assert_eq!(p.ax1_physical(Mode::S1, split, panel, stock)?,
                   Some(Millimeters { width: 160, height: 120 }));
        assert_eq!(p.ax1_physical(Mode::S1, panel, panel, stock)?,
                   Some(Millimeters { width: 215, height: 121 }));
        let full = Pixels { width: 1200, height: 720 };
        let split = Pixels { width: 800, height: 720 };
        assert!(p.ax1_physical(Mode::S1, full, full, stock)?.is_some());
        assert!(p.ax1_physical(Mode::S1, split, full, stock)?.is_some());
        Ok(())
    }

    #[test]
    fn ax1_only_updates_physical_dimensions_for_main_and_panel() -> Result<(), GeometryError> {
        let mut p = policy();
        let full = Pixels {
            width: 1280,
            height: 720,
        };
        let half = Pixels {
            width: 640,
            height: 720,
        };
        let default = Millimeters {
            width: 217,
            height: 122,
        };
        assert_eq!(p.ax1_physical(Mode::S0, full, full, default)?, None);
        let large = Pixels {
            width: 1920,
            height: 720,
        };
        assert_eq!(p.ax1_physical(Mode::S1, large, large, default)?, None);
        assert_eq!(p.ax1_physical(Mode::S1, full, large, default)?, None);
        p.screen_width_px = 0;
        assert_eq!(p.ax1_physical(Mode::S1, full, large, default)?, None);
        assert_eq!(
            p.ax1_physical(Mode::S1, full, full, default)?,
            Some(Millimeters {
                width: 215,
                height: 121
            })
        );
        p.flags |= AX1 | SPLIT;
        p.ax1_physical_mm_h = 123;
        assert_eq!(
            p.ax1_physical(Mode::S2, half, full, default)?,
            Some(Millimeters {
                width: 111,
                height: 125
            })
        );
        p.ax1_physical_mm_w = 600;
        p.ax1_physical_mm_h = 20;
        assert_eq!(
            p.ax1_physical(Mode::S2, full, full, default)?,
            Some(Millimeters {
                width: 400,
                height: 100
            })
        );
        assert_eq!(
            p.ax1_physical(Mode::S2, half, full, default)?,
            Some(Millimeters {
                width: 200,
                height: 100
            })
        );
        let invalid = Pixels {
            width: 0,
            height: 720,
        };
        assert_eq!(
            p.ax1_physical(Mode::S1, invalid, full, default),
            Err(GeometryError::NonPositiveDimension)
        );
        Ok(())
    }

    #[test]
    fn diplay_flags_decode_and_reject_out_of_range_codes() {
        let mut base = [
            0x32, 0x50, 0x43, 0x44, 2, 1, 1, 0, 0, 0, 0, 0, 0x80, 0x07, 0, 0, 0, 0, 0, 0, 0, 255,
            0, 0,
        ];
        for (code, pct) in [(0u16, 100u16), (1, 85), (2, 92), (3, 108), (4, 115)] {
            let flags = CLIMATE | (code << 6) | (2 << 9) | (1 << 11) | (3 << 12) | FLAG_SYNC_MAIN_MAP;
            base[14..16].copy_from_slice(&flags.to_le_bytes());
            let Ok((p, _)) = Policy::parse(&base) else {
                unreachable!();
            };
            assert_eq!(p.scale_percent(), pct);
            assert_eq!(p.dock(), Dock::Left);
            assert_eq!(p.dock().status_bar_edge(), Some(2));
            assert_eq!(p.max_fps(), 30);
            assert_eq!(p.nav_db_code(), 3);
            assert_eq!(p.nav_db(), 9);
            assert!(p.has_custom_display());
            assert!(p.lightweight_s0_active(true));
            assert!(!p.lightweight_s0_active(false));
            assert_eq!(p.appearance_active_mask(Mode::S0), 0x03);
            assert_eq!(p.appearance_active_mask(Mode::S1), 0x03);
            assert_eq!(p.appearance_active_mask(Mode::S2), 0x0f);
        }
        for bad_flags in [5u16 << 6, 7u16 << 6, 3u16 << 9, 5u16 << 12, 7u16 << 12] {
            base[14..16].copy_from_slice(&bad_flags.to_le_bytes());
            assert_eq!(Policy::parse(&base), Err(PolicyError::Field));
        }
        // STANDARD_GUARD disables lightweight S0. Auto with FLAG_SYNC_MAIN_MAP in S1/S2 follows the car on the
        // main map too (0.9.7-r5), exactly like the pinned masks; admitted S0 stays untouched.
        let mut p = policy();
        p.flags = STANDARD_GUARD | (1 << 11) | FLAG_SYNC_MAIN_MAP;
        p.appearance_setting = 0;
        assert!(!p.lightweight_s0_active(true));
        assert_eq!(p.appearance_active_mask(Mode::S0), 0x00);
        assert_eq!(p.appearance_active_mask(Mode::S1), 0x03);
        assert_eq!(p.appearance_active_mask(Mode::S2), 0x0f);
        // Without the flag (an older DiPO frame) auto keeps the previous masks.
        p.flags = STANDARD_GUARD | (1 << 11);
        assert_eq!(p.appearance_active_mask(Mode::S1), 0x01);
        assert_eq!(p.appearance_active_mask(Mode::S2), 0x0d);
    }

    #[test]
    fn auto_appearance_follows_car_night_in_climate_sessions_only() {
        let mut p = policy();
        p.appearance_setting = 0;
        p.flags = CLIMATE | THEME | FLAG_SYNC_MAIN_MAP;
        for (mode, mask) in [(Mode::S1, 0x03u8), (Mode::S2, 0x0fu8)] {
            p.mode = mode;
            assert!(p.follows_car_appearance());
            assert!(p.manages_appearance(mode));
            assert!(!p.manages_appearance(Mode::S0));
            assert_eq!(p.default_wire_setting(), 1);
            assert_eq!(p.appearance_active_mask(mode), mask);
            // Day 0 -> light, night 1 -> dark, under unified SETTING_USER (1); bench override still applies.
            assert_eq!(p.wire_appearance(0, None, None), (0, 1));
            assert_eq!(p.wire_appearance(1, None, None), (1, 1));
            assert_eq!(p.wire_appearance(-1, Some((1, 1)), None), (1, 1));
            assert_eq!(p.wire_appearance(-1, Some((0, 0)), None), (0, 0));
        }
        // Light/dark pins also default to SETTING_USER (1) with their fixed mode on all four S2 targets.
        for (pinned, night) in [(1u8, 0i8), (2u8, 1i8)] {
            let mut q = p;
            q.mode = Mode::S2;
            q.appearance_setting = pinned;
            assert_eq!(q.default_wire_setting(), 1);
            assert_eq!(q.appearance_active_mask(Mode::S2), 0x0f);
            assert_eq!(q.wire_appearance(1 - night, None, None), (night, 1));
            assert_eq!(q.wire_appearance(1 - night, Some((night, 0)), None), (night, 0));
        }
        // Stock S0: DiPO never sets the flag for auto, and an admitted S0 sends nothing even if it did.
        p.mode = Mode::S0;
        assert!(!p.follows_car_appearance());
        assert_eq!(p.default_wire_setting(), 1);
        assert_eq!(p.appearance_active_mask(Mode::S0), 0);
        assert!(!p.has_custom_display());
        p.mode = Mode::S2;
        assert_eq!(p.appearance_active_mask(Mode::S0), 0);
        p.flags = CLIMATE | THEME;
        assert!(!p.follows_car_appearance());
        assert_eq!(p.default_wire_setting(), 1);
    }

    #[test]
    fn dcp2_bench_wire_override_decodes_and_rejects_reserved_bits() -> Result<(), PolicyError> {
        let mut frame = [
            0x32, 0x50, 0x43, 0x44, 2, 2, 0, 1, 0, 0, 0, 0, 0x80, 0x07, 0x06, 0x80, 0, 0, 0, 0, 0,
            255, 0, 0,
        ];
        for pol in 0u8..=2 {
            frame[6] = pol;
            let (p, _) = Policy::parse(&frame)?;
            assert_eq!(p.appearance_policy(), pol);
            assert_eq!(p.bench_wire_override(), None);
            assert_eq!(p.default_wire_setting(), 1);
            for (code, expected) in [(1u8, 0u8), (2, 1), (3, 2)] {
                frame[6] = pol | (code << BENCH_WIRE_SHIFT);
                let (bp, _) = Policy::parse(&frame)?;
                assert_eq!(bp.appearance_policy(), pol);
                assert_eq!(bp.bench_wire_override(), Some(expected));
                assert_eq!(bp.default_wire_setting(), expected);
                assert_eq!(bp.wire_appearance(1, None, None).1, expected);
            }
        }
        // Bits 4..6 carry the private profile 0..6; code 7 and bit 7 stay reserved.
        for bad in [3u8, 3 | (1 << BENCH_WIRE_SHIFT), 0x53, 0x63, 0x70, 0x80, 0x90] {
            frame[6] = bad;
            assert_eq!(Policy::parse(&frame), Err(PolicyError::Field), "bad byte 6: {bad:#x}");
        }
        Ok(())
    }

    #[test]
    fn signal_only_latches_across_live_policy_updates_and_downgrades() {
        for mode in [Mode::S0, Mode::S1, Mode::S2] {
            let mut p = policy();
            p.mode = mode;
            p.appearance_setting = 0x50;
            for setup_first in [true, false] {
                let mut latch = SessionLatch::new();
                if setup_first {
                    latch.on_setup(Some(&p), true, Some(15));
                } else {
                    latch.on_info(&p, true, true);
                }
                let mut latest = p;
                latest.appearance_setting = 0x02;
                latest.car_night = 1;
                assert_eq!(latch.on_info(&latest, true, true), mode);
                assert_eq!(latch.diag_profile(), DiagProfile::SignalOnly);
                let effective = latch.display_policy(latest);
                assert_eq!((effective.appearance_setting, effective.car_night), (0x52, 1));
                latch.revoke();
                assert_eq!(latch.display_policy(latest).appearance_active_mask(Mode::S0), 0);
            }
        }
    }

    #[test]
    fn dcp2_diag_profile_decodes_and_latches_once_at_session_entry() -> Result<(), PolicyError> {
        let mut frame = [
            0x32, 0x50, 0x43, 0x44, 2, 2, 0, 1, 0, 0, 0, 0, 0x80, 0x07, 0x06, 0x80, 0, 0, 0, 0, 0,
            255, 0, 0,
        ];
        let expected = [
            (0u8, DiagProfile::Ddp, true, false, None),
            (1, DiagProfile::Reference, false, false, None),
            (2, DiagProfile::MapAutomatic, false, false, Some(0u8)),
            (3, DiagProfile::MapAlways, false, false, Some(2)),
            (4, DiagProfile::DdpLoose, true, true, None),
            (5, DiagProfile::SignalOnly, false, false, None),
            (6, DiagProfile::CenterAppearance, false, false, None),
        ];
        for (code, profile, joins, loose, map) in expected {
            // The profile never disturbs the policy tag or the bench override bits.
            frame[6] = 2 | (3 << BENCH_WIRE_SHIFT) | (code << DIAG_PROFILE_SHIFT);
            let (p, _) = Policy::parse(&frame)?;
            assert_eq!(p.diag_profile(), profile);
            assert_eq!(p.appearance_policy(), 2);
            assert_eq!(p.bench_wire_override(), Some(2));
            assert_eq!((profile.joins_center(), profile.active_optional()), (joins, loose));
            assert_eq!(profile.center_map_setting(), map);
            assert_eq!(DiagProfile::from_code(profile.code()), Some(profile));
        }
        assert_eq!(DiagProfile::from_code(7), None);

        // S2 entry latches M2; a later DCP2 without the profile does not change this session.
        frame[6] = 3 << DIAG_PROFILE_SHIFT;
        let (m2, _) = Policy::parse(&frame)?;
        let mut latch = SessionLatch::new();
        assert_eq!(latch.on_setup(Some(&m2), true, Some(15)), Some(15));
        assert_eq!(latch.diag_profile(), DiagProfile::MapAlways);
        assert_eq!(latch.center_map_setting(), Some(2));
        frame[6] = 0;
        let (plain, _) = Policy::parse(&frame)?;
        latch.on_info(&plain, true, true);
        assert_eq!(latch.center_map_setting(), Some(2));
        // ... and a downgrade below S2 hands every target back to the default.
        latch.revoke();
        assert_eq!(latch.diag_profile(), DiagProfile::Ddp);
        assert_eq!(latch.center_map_setting(), None);

        // S1 ignores the S2 map comparison profiles.
        frame[6] = 2 << DIAG_PROFILE_SHIFT;
        frame[15] = 0x80;
        frame[14] = 0x02;
        let (s1, _) = Policy::parse(&frame)?;
        let mut latch = SessionLatch::new();
        assert_eq!(latch.on_info(&s1, true, true), Mode::S1);
        assert_eq!(latch.center_map_setting(), None);
        Ok(())
    }

    #[test]
    fn lightweight_s0_negotiates_view_areas_for_wireless_scale_or_dock() {
        let mut base = policy();
        base.mode = Mode::S0;
        base.caps_mask = -1;
        base.appearance_setting = 0;
        base.flags = 0;
        assert!(!base.has_custom_display());
        assert!(!base.lightweight_s0_active(true));
        assert!(!base.lightweight_s0_view_areas(true));

        // Pinned light/dark activates lightweight S0 without requesting SETUP viewAreas, using SETTING_USER (1).
        for pinned in [1u8, 2u8] {
            let mut ap = base;
            ap.appearance_setting = pinned;
            assert!(ap.has_custom_display());
            assert!(ap.lightweight_s0_active(true));
            assert!(!ap.lightweight_s0_active(false));
            assert!(!ap.lightweight_s0_view_areas(true));
            assert_eq!(ap.default_wire_setting(), 1);
            assert_eq!(ap.wire_appearance(-1, None, None), (if pinned == 1 { 0 } else { 1 }, 1));
            let mut latch = SessionLatch::new();
            assert_eq!(latch.on_setup(Some(&ap), true, Some(15)), None);
        }
        assert_eq!(base.default_wire_setting(), 1);
        assert_eq!(base.wire_appearance(1, None, None), (1, 1));
        assert_eq!(base.wire_appearance(1, None, Some(0)), (1, 0));

        // Wireless S0 + explicit dock (Bottom=1, Left=2) negotiates VIEW_AREAS (4) only.
        for dock_code in [1u16, 2u16] {
            let mut dp = base;
            dp.flags = dock_code << 9;
            assert!(dp.lightweight_s0_view_areas(true));
            assert!(!dp.lightweight_s0_view_areas(false));

            // SETUP-first order: approves VIEW_AREAS (4), stays S0, refuses all VSP/theme ports.
            let mut sf = SessionLatch::new();
            assert_eq!(sf.on_setup(Some(&dp), true, Some(15)), Some(VIEW_AREAS));
            assert_eq!(sf.mode(), Mode::S0);
            assert_eq!(sf.approved(), Some(VIEW_AREAS));
            assert_eq!(sf.caps(), None);
            for port in [7130, 7131, 7132, 7135] {
                assert!(!sf.accepts_port(port));
            }
            assert_eq!(sf.on_info(&dp, true, true), Mode::S0);
            assert_eq!(sf.approved(), Some(VIEW_AREAS));
            // Subsequent stream SETUP (offer=None) preserves S0 VIEW_AREAS latch.
            assert_eq!(sf.on_setup(Some(&dp), true, None), None);
            assert_eq!(sf.approved(), Some(VIEW_AREAS));

            // Info-first order also approves VIEW_AREAS (4) in S0.
            let mut info_first = SessionLatch::new();
            assert_eq!(info_first.on_info(&dp, true, true), Mode::S0);
            assert_eq!(info_first.on_setup(Some(&dp), true, Some(VIEW_AREAS)), Some(VIEW_AREAS));
            assert_eq!(info_first.mode(), Mode::S0);

            // Missing VIEW_AREAS in phone offer, wired session, STANDARD_GUARD, or revoked info stays None.
            let mut no_va = SessionLatch::new();
            assert_eq!(no_va.on_setup(Some(&dp), true, Some(VSP | ALT_SCREEN | UI_SYNC)), None);
            let mut wired = SessionLatch::new();
            assert_eq!(wired.on_setup(Some(&dp), false, Some(15)), None);
            let mut guarded = dp;
            guarded.flags |= STANDARD_GUARD;
            let mut g_latch = SessionLatch::new();
            assert_eq!(g_latch.on_setup(Some(&guarded), true, Some(15)), None);
            let mut revoked = SessionLatch::new();
            revoked.revoke_at_info();
            assert_eq!(revoked.on_setup(Some(&dp), true, Some(15)), None);
        }

        let mut fps = base;
        fps.flags = 1 << 11;
        assert!(fps.lightweight_s0_active(true));
        assert!(!fps.lightweight_s0_view_areas(true));
        for scale in 1..=4 {
            let mut custom = fps;
            custom.flags |= scale << 6;
            assert_eq!(custom.dock(), Dock::Auto);
            assert!(!custom.lightweight_s0_view_areas(false));
            assert_eq!(custom.lightweight_edge(), Some(2));
            for bits in 0u8..=15 {
                let mut latch = SessionLatch::new();
                assert_eq!(latch.on_setup(Some(&custom), true, Some(bits)),
                    (bits & VIEW_AREAS != 0).then_some(VIEW_AREAS));
                assert_eq!(latch.on_info(&custom, true, true), Mode::S0);
                assert_eq!(latch.info_features(), bits & VIEW_AREAS);
                latch.revoke();
                assert_eq!(latch.info_features(), 0);
                assert_eq!(latch.on_setup(Some(&custom), true, Some(15)), None);
            }
            custom.flags |= STANDARD_GUARD;
            assert!(!custom.lightweight_s0_view_areas(true));
        }
    }

    #[test]
    fn casper_scale_clamps_width_to_245mm_and_preserves_split_height_invariance(
    ) -> Result<(), GeometryError> {
        // 1200x720 full / 800x720 split with stock 240x135 at 85% triggers <= 245 mm clamp (147 mm height).
        let mut p1200 = policy();
        p1200.screen_width_px = 1200;
        p1200.flags = AX1 | CLIMATE | (1 << 6); // 85%
        let full_1200 = Pixels { width: 1200, height: 720 };
        let split_800 = Pixels { width: 800, height: 720 };
        let stock_hi = Millimeters { width: 240, height: 135 };
        assert_eq!(
            p1200.ax1_physical(Mode::S1, full_1200, full_1200, stock_hi)?,
            Some(Millimeters { width: 245, height: 147 })
        );
        assert_eq!(
            p1200.ax1_physical(Mode::S1, split_800, full_1200, stock_hi)?,
            Some(Millimeters { width: 163, height: 147 })
        );

        // 1280x720 full / 960x720 split with stock 213x119 at 85% clamps to 245x138 and 184x138.
        let mut p1280 = policy();
        p1280.screen_width_px = 1280;
        let full_1280 = Pixels { width: 1280, height: 720 };
        let split_960 = Pixels { width: 960, height: 720 };
        let stock_ax1 = Millimeters { width: 213, height: 119 };
        for code in 1u16..=4 {
            p1280.flags = AX1 | CLIMATE | (code << 6);
            let Some(f_mm) = p1280.display_physical(Mode::S1, false, full_1280, full_1280, stock_ax1)? else {
                return Err(GeometryError::NonPositiveDimension);
            };
            let Some(s_mm) = p1280.display_physical(Mode::S1, false, split_960, full_1280, stock_ax1)? else {
                return Err(GeometryError::NonPositiveDimension);
            };
            assert!(f_mm.width <= 245);
            assert_eq!(f_mm.height, s_mm.height);
            if code == 1 {
                assert_eq!(f_mm, Millimeters { width: 245, height: 138 });
                assert_eq!(s_mm, Millimeters { width: 184, height: 138 });
            }
        }

        // Wide 1920x720 full / 1280x720 split scaling keeps heightPhysical invariant across S0(allow_s0)/S1/S2.
        let mut wide = policy();
        wide.screen_width_px = 1920;
        let full_wide = Pixels { width: 1920, height: 720 };
        let split_wide = Pixels { width: 1280, height: 720 };
        let stock_wide = Millimeters { width: 292, height: 110 };
        assert_eq!(wide.display_physical(Mode::S2, false, full_wide, full_wide, stock_wide)?, None);
        assert_eq!(wide.display_physical(Mode::S0, true, full_wide, full_wide, stock_wide)?, None);
        for code in 1u16..=4 {
            wide.flags = CLIMATE | THEME | (code << 6);
            let Some(wf) = wide.display_physical(Mode::S2, false, full_wide, full_wide, stock_wide)? else {
                return Err(GeometryError::NonPositiveDimension);
            };
            let Some(ws) = wide.display_physical(Mode::S2, false, split_wide, full_wide, stock_wide)? else {
                return Err(GeometryError::NonPositiveDimension);
            };
            let Some(s0) = wide.display_physical(Mode::S0, true, full_wide, full_wide, stock_wide)? else {
                return Err(GeometryError::NonPositiveDimension);
            };
            assert_eq!(wf.height, ws.height);
            assert_eq!(wf, s0);
        }
        Ok(())
    }

    #[test]
    fn scale_physical_dimensions_decrease_monotonically_across_wide_and_casper(
    ) -> Result<(), GeometryError> {
        // Scale codes in ascending UI scale order (descending virtual physical mm order):
        // (1, 85%), (2, 92%), (0, 100%), (3, 108%), (4, 115%).
        let ordered_codes = [1u16, 2, 0, 3, 4];

        // 1. Wide 1920x720 (stock 292x110 and 0x0): strict 85% > 92% > 100% > 108% > 115%.
        let full_wide = Pixels { width: 1920, height: 720 };
        let split_wide = Pixels { width: 1280, height: 720 };
        for stock in [
            Millimeters { width: 292, height: 110 },
            Millimeters { width: 0, height: 0 },
        ] {
            let effective_100 = if stock.width > 0 && stock.height > 0 {
                stock
            } else {
                Millimeters { width: 292, height: 110 }
            };
            let mut prev = Millimeters { width: i32::MAX, height: i32::MAX };
            for code in ordered_codes {
                let mut p = policy();
                p.screen_width_px = 1920;
                p.flags = CLIMATE | THEME | (code << 6);
                let s2 = p
                    .display_physical(Mode::S2, false, full_wide, full_wide, stock)?
                    .unwrap_or(effective_100);
                let s1 = p
                    .display_physical(Mode::S1, false, full_wide, full_wide, stock)?
                    .unwrap_or(effective_100);
                let s0 = p
                    .display_physical(Mode::S0, true, full_wide, full_wide, stock)?
                    .unwrap_or(effective_100);
                assert_eq!(s2, s1);
                assert_eq!(s2, s0);
                assert!(
                    s2.width < prev.width && s2.height < prev.height,
                    "wide {stock:?} code {code}: {s2:?} not < {prev:?}"
                );
                if code != 0 {
                    let Some(sp) =
                        p.display_physical(Mode::S2, false, split_wide, full_wide, stock)?
                    else {
                        return Err(GeometryError::NonPositiveDimension);
                    };
                    assert_eq!(sp.height, s2.height);
                }
                prev = s2;
            }
        }

        // 2. Casper 1280x720 & 1200x720 with stock 175x98 and 0x0: strict 85% > 92% > 100% > 108% > 115%.
        for (full_px, split_px) in [
            (Pixels { width: 1280, height: 720 }, Pixels { width: 960, height: 720 }),
            (Pixels { width: 1200, height: 720 }, Pixels { width: 800, height: 720 }),
        ] {
            for stock in [
                Millimeters { width: 175, height: 98 },
                Millimeters { width: 0, height: 0 },
            ] {
                let mut prev_s1 = Millimeters { width: i32::MAX, height: i32::MAX };
                let mut prev_s0 = Millimeters { width: i32::MAX, height: i32::MAX };
                for code in ordered_codes {
                    let mut p = policy();
                    p.screen_width_px = full_px.width as u16;
                    p.flags = AX1 | CLIMATE | THEME | (code << 6);

                    let Some(ax1_s1) = p.ax1_physical(Mode::S1, full_px, full_px, stock)? else {
                        return Err(GeometryError::NonPositiveDimension);
                    };
                    let Some(ax1_s2) = p.ax1_physical(Mode::S2, full_px, full_px, stock)? else {
                        return Err(GeometryError::NonPositiveDimension);
                    };
                    let Some(disp_s1) =
                        p.display_physical(Mode::S1, false, full_px, full_px, stock)?
                    else {
                        return Err(GeometryError::NonPositiveDimension);
                    };
                    let Some(disp_s2) =
                        p.display_physical(Mode::S2, false, full_px, full_px, stock)?
                    else {
                        return Err(GeometryError::NonPositiveDimension);
                    };
                    assert_eq!(ax1_s1, ax1_s2);
                    assert_eq!(ax1_s1, disp_s1);
                    assert_eq!(ax1_s1, disp_s2);
                    assert!(ax1_s1.width <= CASPER_MAX_WIDTH_MM);
                    assert!(
                        ax1_s1.width < prev_s1.width && ax1_s1.height < prev_s1.height,
                        "casper S1/S2 {full_px:?} {stock:?} code {code}: {ax1_s1:?} not < {prev_s1:?}"
                    );
                    prev_s1 = ax1_s1;

                    let s0_base = if stock.width > 0 && stock.height > 0 {
                        stock
                    } else {
                        ax1_s1
                    };
                    let disp_s0 = p
                        .display_physical(Mode::S0, true, full_px, full_px, stock)?
                        .unwrap_or(s0_base);
                    assert!(
                        disp_s0.width < prev_s0.width && disp_s0.height < prev_s0.height,
                        "casper S0 {full_px:?} {stock:?} code {code}: {disp_s0:?} not < {prev_s0:?}"
                    );
                    prev_s0 = disp_s0;

                    if code != 0 {
                        let Some(sp) =
                            p.display_physical(Mode::S1, false, split_px, full_px, stock)?
                        else {
                            return Err(GeometryError::NonPositiveDimension);
                        };
                        assert_eq!(sp.height, ax1_s1.height);
                    }
                }
            }

            // Larger aspect-matched stock bases (16:9 213x119 & 240x135 on 1280x720; 5:3 200x120 & 240x144 on 1200x720)
            // may hit CASPER_MAX_WIDTH_MM=245 at 85%: 85% >= 92%, and 92% > 100% > 108% > 115% strictly.
            let large_stocks = if full_px.width == 1280 {
                [
                    Millimeters { width: 213, height: 119 },
                    Millimeters { width: 240, height: 135 },
                ]
            } else {
                [
                    Millimeters { width: 200, height: 120 },
                    Millimeters { width: 240, height: 144 },
                ]
            };
            for stock in large_stocks {
                let mut sizes = [Millimeters { width: 0, height: 0 }; 5];
                for (idx, code) in ordered_codes.into_iter().enumerate() {
                    let mut p = policy();
                    p.screen_width_px = full_px.width as u16;
                    p.flags = AX1 | CLIMATE | (code << 6);
                    let Some(mm) = p.ax1_physical(Mode::S1, full_px, full_px, stock)? else {
                        return Err(GeometryError::NonPositiveDimension);
                    };
                    assert!(mm.width <= CASPER_MAX_WIDTH_MM);
                    if let Some(slot) = sizes.get_mut(idx) {
                        *slot = mm;
                    }
                }
                let [m85, m92, m100, m108, m115] = sizes;
                assert!(m85.width >= m92.width && m85.height >= m92.height);
                assert!(m92.width > m100.width && m92.height > m100.height);
                assert!(m100.width > m108.width && m100.height > m108.height);
                assert!(m108.width > m115.width && m108.height > m115.height);
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod panel_tests {
    use super::*;

    #[test]
    fn original_metrics_decide_wide_split_only() {
        for panel in [0, 800, 960, 1200, 1240, 1280, 1920, 2560] {
            for (full, split) in [(292, 195), (295, 197), (310, 207)] {
                assert_eq!(projection_width(panel, split, full, split), if panel == 1920 {1280} else {panel});
                for current in [0, -1, 1, split-1, full, full+1, i32::MAX] {
                    assert_eq!(projection_width(panel, current, full, split), panel);
                }
            }
            for (now, max, small) in [(0,0,0), (0,292,0), (186,0,186), (195,195,195), (292,195,292)] {
                assert_eq!(projection_width(panel, now, max, small), panel);
            }
        }
    }

    #[test]
    fn settings_flags_match_legacy_dcp2_layout() {
        for (model, backup, ax1) in [
            ("ax1_kr", "/system/onebin/ax1_kr/", 1), ("", "ax1_kr", 1),
            (" /system/onebin/ax1_kr// ", "", 1), ("neev_kr", "", 0),
            ("nx4_kr", "", 0), ("ceev_kr", "", 0), ("cvev_kr", "", 0),
            ("ax1_kr", "nx4_kr", 0), ("ax1_kr", "/vendor/ax1_kr", 0),
            ("../ax1_kr", "", 0), ("car_region","ax1_kr",0), ("", "", 0),
        ] {
            for (s, sc) in [("",0), ("100",0), ("70",0), ("85",1), (" 92 ",2), ("108",3), ("115",4)] {
                for (d, dc) in [("",0), ("auto",0), ("bottom",1), ("left",2), (" left ",2), ("right",0)] {
                    for (f, fc) in [("",0), ("60",0), ("30",1), (" 30 ",1), ("120",0)] {
                        for (n, nc) in [("",0), ("0",0), ("3",1), ("6",2), (" 6 ",2), ("9",3), ("12",4), ("15",0)] {
                            let flags = display_flags(model.as_bytes(), backup.as_bytes(), s.as_bytes(), d.as_bytes(), f.as_bytes(), n.as_bytes());
                            assert_eq!(flags, ax1 | (sc<<6) | (dc<<9) | (fc<<11) | (nc<<12));
                            assert!(valid_flags(flags));
                        }
                    }
                }
            }
        }
    }
}
