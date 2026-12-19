// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
//! 시트 열선·통풍과 핸들 열선. 시트는 두 백엔드 중 하나로 읽고 쓴다.
//! - USM: `IUSMService` 4좌석 사양이 하나라도 1..=6이면 기존 경로를 그대로 쓴다(아이오닉 5/6·투싼).
//! - BCM+VR: USM 사양이 모두 판독되었고 0 이하일 때 B-CAN `IBCMService` 사양·상태 또는
//!   `IVRService.get_VR_SeatDrv_Option`이 유효하면 쓴다(캐스퍼). 사양·상태 인코딩은 USM과 같다.
//!   (사양 1,2,5,6 열선 / 3..=6 통풍 / 2,6 열선 3단 / 4,6 통풍 3단, 상태 2 끔 / 3..=5 통풍 / 6..=8 열선)
use super::{dcc4, w, DetectedCache, AMBIENT_UNKNOWN, M};

pub(super) const OPTIONS: [M; 4] = [
    M::GetFrontSeatHeatDrvOption,
    M::GetFrontSeatHeatAstOption,
    M::GetRearSeatHeatLeftOption,
    M::GetRearSeatHeatRightOption,
];
pub(super) const STATES: [M; 4] = [
    M::GetFrontSeatHeatDrvState,
    M::GetFrontSeatHeatAstState,
    M::GetRearSeatHeatLeftState,
    M::GetRearSeatHeatRightState,
];
pub(super) const SETTERS: [M; 4] = [
    M::SetFrontSeatHeatDrvStep,
    M::SetFrontSeatHeatAstStep,
    M::SetRearSeatHeatLeftStep,
    M::SetRearSeatHeatRightStep,
];
pub(super) const BCM_OPTIONS: [M; 4] = [
    M::GetDrvSeatHeatOption,
    M::GetAstSeatHeatOption,
    M::GetRlSeatHeatOption,
    M::GetRrSeatHeatOption,
];
pub(super) const BCM_STATES: [M; 4] = [
    M::GetDrvSeatHeatState,
    M::GetAstSeatHeatState,
    M::GetRlSeatHeatState,
    M::GetRrSeatHeatState,
];
/// USM 사양이 유효하지 않을 때 함께 읽는 B-CAN 시트 사양·상태.
pub(super) const BCM_PROBES: [M; 9] = [
    M::GetDrvSeatHeatOption,
    M::GetAstSeatHeatOption,
    M::GetRlSeatHeatOption,
    M::GetRrSeatHeatOption,
    M::GetVrSeatDrvOption,
    M::GetDrvSeatHeatState,
    M::GetAstSeatHeatState,
    M::GetRlSeatHeatState,
    M::GetRrSeatHeatState,
];
/// 앞좌석 VR 단수 명령(운전석, 동승석).
pub(super) const VR_SETTERS: [M; 2] = [M::SetFlSeatHeatVrCmdAvn, M::SetFrSeatHeatVrCmdAvn];
/// 사양을 아직 읽지 않았다. 읽기 실패(-1)나 미지원(0)과 구분한다.
pub(super) const UNREAD: i32 = i32::MIN;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Backend {
    Usm,
    BcmVr,
}

// B-CAN 상태로 관측한 좌석 사양 증거. 브리지 세션 동안 누적한다.
const SEEN_ANY: u8 = 1;
const SEEN_HEAT: u8 = 2;
const SEEN_VENT: u8 = 4;
const SEEN_HEAT3: u8 = 8;
const SEEN_VENT3: u8 = 16;

#[derive(Clone)]
pub(super) struct SeatAndSteerPolicy {
    /// IUSMService 사양(UNREAD는 미판독).
    pub options: [i32; 4],
    /// IUSMService 상태.
    pub raw: [i32; 4],
    /// IBCMService 사양(UNREAD는 미판독).
    pub bcm_options: [i32; 4],
    /// IBCMService 상태.
    pub bcm_raw: [i32; 4],
    /// IVRService.get_VR_SeatDrv_Option(UNREAD는 미판독).
    pub vr_option: i32,
    /// IVRService.getVRStatus(0x52) 동승석 사양(UNREAD는 미판독).
    pub vr_ast_option: i32,
    seen: [u8; 4],
    pub steer_opt: i32,
    pub steer: i32,
}
impl Default for SeatAndSteerPolicy {
    fn default() -> Self {
        Self {
            options: [UNREAD; 4],
            raw: [-1; 4],
            bcm_options: [UNREAD; 4],
            bcm_raw: [-1; 4],
            vr_option: UNREAD,
            vr_ast_option: UNREAD,
            seen: [0; 4],
            steer_opt: -1,
            steer: -1,
        }
    }
}
pub(super) fn valid_option(opt: i32) -> bool {
    (1..=6).contains(&opt)
}
pub(super) fn valid_state(raw: i32) -> bool {
    (2..=8).contains(&raw)
}
fn heat(opt: i32) -> bool {
    matches!(opt, 1 | 2 | 5 | 6)
}
fn vent(opt: i32) -> bool {
    matches!(opt, 3..=6)
}
fn high_heat(opt: i32) -> bool {
    matches!(opt, 2 | 6)
}
fn high_vent(opt: i32) -> bool {
    matches!(opt, 4 | 6)
}

/// 목표 단계의 OEM 상태 코드(USM·BCM·VR 공통). 쓰기는 실시간 사양만 사용한다.
pub(super) fn raw_goal(opt: i32, cool: bool, goal: i32) -> Option<i32> {
    match (cool, goal) {
        (true, 0) if vent(opt) => Some(2),
        (true, 1) if vent(opt) => Some(3),
        (true, 2) if vent(opt) => Some(if high_vent(opt) { 4 } else { 5 }),
        (true, 3) if high_vent(opt) => Some(5),
        (false, 0) if heat(opt) => Some(2),
        (false, 1 | 3) if heat(opt) => Some(goal + 5),
        (false, 2) if high_heat(opt) => Some(7),
        _ => None,
    }
}

impl SeatAndSteerPolicy {
    /// B-CAN 상태 판독을 기록하고 사양 증거를 누적한다.
    pub(super) fn bcm_state(&mut self, i: usize, value: i32) {
        let (Some(raw), Some(seen)) = (self.bcm_raw.get_mut(i), self.seen.get_mut(i)) else {
            return;
        };
        *raw = value;
        *seen |= match value {
            2 => SEEN_ANY,
            3 | 5 => SEEN_ANY | SEEN_VENT,
            4 => SEEN_ANY | SEEN_VENT | SEEN_VENT3,
            6 | 8 => SEEN_ANY | SEEN_HEAT,
            7 => SEEN_ANY | SEEN_HEAT | SEEN_HEAT3,
            _ => 0,
        };
    }

    /// 사양이 0 이하인 B-CAN 좌석의 사양 추론. 앞좌석은 유효 상태만 관측돼도 열선 기본 사양(2단)이고,
    /// 뒷좌석은 열선 상태를 직접 관측했을 때만 연다. 3단은 중간 단계(7 열선, 4 통풍)를 본 경우만이다.
    fn inferred(&self, i: usize) -> i32 {
        let seen = self.seen.get(i).copied().unwrap_or(0);
        let front = i < 2;
        let has_heat = seen & SEEN_HEAT != 0 || front && seen & SEEN_ANY != 0;
        let has_vent = front && seen & SEEN_VENT != 0;
        let three = seen & (SEEN_HEAT3 | SEEN_VENT3) != 0;
        match (has_heat, has_vent) {
            (_, true) if three => 6,
            (_, true) => 5,
            (true, false) if seen & SEEN_HEAT3 != 0 => 2,
            (true, false) => 1,
            _ => -1,
        }
    }

    /// 실제 판단에 쓰는 (사양, 상태). BCM 사양 → (운전석/동승석) VR 사양 → 관측 추론 순이다.
    pub(super) fn view(&self, backend: Backend) -> ([i32; 4], [i32; 4]) {
        match backend {
            Backend::Usm => (self.options, self.raw),
            Backend::BcmVr => {
                let mut opts = [-1; 4];
                for (i, opt) in opts.iter_mut().enumerate() {
                    let bcm = self.bcm_options.get(i).copied().unwrap_or(-1);
                    *opt = if valid_option(bcm) {
                        bcm
                    } else if i == 0 && valid_option(self.vr_option) {
                        self.vr_option
                    } else if i == 1 && valid_option(self.vr_ast_option) {
                        self.vr_ast_option
                    } else {
                        self.inferred(i)
                    };
                }
                (opts, self.bcm_raw)
            }
        }
    }

    pub(super) fn detect(
        &self,
        (options, raws): ([i32; 4], [i32; 4]),
        cache: &mut DetectedCache,
        setters: [bool; 4],
        rear_lock: i32,
        steer: bool,
    ) {
        for (i, &has_set) in setters.iter().enumerate() {
            let (opt, raw) = (options[i], raws[i]);
            if !has_set || i >= 2 && rear_lock != 0 {
                continue;
            }
            let hbit = if i < 2 { i } else { i + 1 };
            if heat(opt) && (i < 2 || raw >= 0) || matches!(raw, 6..=8) {
                cache.detected |= 1 << (15 + hbit);
            }
            if i < 2 && (vent(opt) || matches!(raw, 3..=5)) {
                cache.detected |= 1 << (20 + i);
            }
            if (1..=6).contains(&opt) {
                cache.seats[i] = opt;
            }
            if heat(opt) || raw == 7 {
                cache.step(hbit, if heat(opt) { high_heat(opt) } else { true });
            }
            if i < 2 && (vent(opt) || raw == 4) {
                cache.step(5 + i, if vent(opt) { high_vent(opt) } else { true });
            }
        }
        if steer {
            if matches!(self.steer_opt, 1 | 2) {
                cache.steer = self.steer_opt;
                cache.step(2, self.steer_opt == 2);
                cache.detected |= 1 << 17;
            } else if matches!(self.steer, 1 | 2) {
                if self.steer == 2 {
                    cache.step(2, true);
                    cache.steer = 2;
                } else if cache.steer == 0 {
                    cache.steer = 1;
                }
                cache.detected |= 1 << 17;
            }
        }
    }

    pub(super) fn snapshot(
        &self,
        (options, raws): ([i32; 4], [i32; 4]),
        s: &mut [i32; dcc4::REPLY_WORDS],
        cache: &DetectedCache,
        setters: [bool; 4],
        rear_lock: i32,
        steer: bool,
    ) {
        let mut caps = 0;
        for i in 0..setters.len() {
            let (has_set, option, cached, raw) = (setters[i], options[i], cache.seats[i], raws[i]);
            if !has_set || i >= 2 && rear_lock != 0 {
                continue;
            }
            let opt = match option {
                1..=6 => option,
                _ => cached,
            };
            if heat(opt) {
                caps |= 1 << (8 + i);
                if high_heat(opt) {
                    caps |= 1 << (12 + i);
                }
                s[w::DRIVER_HEAT + i] = match raw {
                    2 => 0,
                    3 | 5 if vent(opt) => 0,
                    4 if opt == 6 => 0,
                    6 | 8 => raw - 5,
                    7 if high_heat(opt) => 2,
                    _ => -1,
                };
            }
            if vent(opt) {
                caps |= 1 << i;
                if high_vent(opt) {
                    caps |= 1 << (4 + i);
                }
                s[w::DRIVER_VENT + i] = match raw {
                    2 => 0,
                    6 | 8 if heat(opt) => 0,
                    7 if opt == 6 => 0,
                    3 => 1,
                    4 if high_vent(opt) => 2,
                    5 => {
                        if high_vent(opt) {
                            3
                        } else {
                            2
                        }
                    }
                    _ => -1,
                };
            }
        }
        s[w::SEAT_CAPS] = caps;
        s[w::STEER_MAX] = if steer {
            match self.steer_opt {
                1 | 2 => self.steer_opt,
                _ => cache.steer,
            }
        } else {
            0
        };
        if s[w::STEER_MAX] > 0 && (0..=s[w::STEER_MAX]).contains(&self.steer) {
            s[w::STEER_HEAT] = self.steer;
        }
    }

    pub(super) fn cooling(s: &[i32; dcc4::REPLY_WORDS], i: usize, threshold: i32) -> bool {
        if i >= 4 || s[w::SEAT_CAPS] & (1 << i) == 0 {
            return false;
        }
        s[w::DRIVER_VENT + i] > 0
            || s[w::DRIVER_HEAT + i] <= 0
                && s[w::AMBIENT_HALF_C] != AMBIENT_UNKNOWN
                && threshold.checked_mul(2).is_some_and(|limit| s[w::AMBIENT_HALF_C] >= limit)
    }
}
