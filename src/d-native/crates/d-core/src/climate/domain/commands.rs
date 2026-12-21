// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
use super::*;
use d_climate_wire::CallerRole;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Command {
    pub op: u8,
    pub call: Call,
    pub follow_up: Option<Call>,
    /// B-CAN 앞좌석: VR 단수 명령 뒤 되읽기가 목표에 닿지 않을 때 한 번만 보내는 BCM 시트 요청.
    pub fallback: Option<Call>,
    /// 시트 명령이면 좌석 번호(0 운전석, 1 동승석, 2·3 뒷좌석)와 목표 OEM 상태 코드.
    pub seat: Option<(usize, i32)>,
    pub field: usize,
    pub goal: i32,
    pub readback: Vec<Call>,
}

fn vr(flag: i32, value: i32) -> Call {
    Call::new(M::SetVrClimateStatus, &[flag, value, 0])
}
fn fan(level: i32) -> Call {
    vr(FAN, if level == 0 { 0 } else { level + 1 })
}
fn front(key: i32, value: i32) -> Call {
    Call::new(M::SetFrontClimateControl, &[key, value])
}
fn seat_index(op: u8) -> Option<usize> {
    match op {
        ops::DRIVER_HEAT_NEXT..=ops::REAR_RIGHT_HEAT_NEXT => {
            Some((op - ops::DRIVER_HEAT_NEXT) as usize)
        }
        ops::SET_DRIVER_HEAT..=ops::SET_REAR_RIGHT_HEAT => {
            Some((op - ops::SET_DRIVER_HEAT) as usize)
        }
        ops::SET_DRIVER_VENT..=ops::SET_REAR_RIGHT_VENT => {
            Some((op - ops::SET_DRIVER_VENT) as usize)
        }
        _ => None,
    }
}
fn field(op: u8) -> Option<usize> {
    Some(match op {
        ops::TEMP_DOWN | ops::TEMP_UP | ops::SET_DRIVER_TEMP => w::TEMP_HALF_C,
        ops::PASS_TEMP_DOWN | ops::PASS_TEMP_UP | ops::SET_PASS_TEMP => w::PASSENGER_TEMP_HALF_C,
        ops::FAN_DOWN | ops::FAN_UP | ops::SET_FAN | ops::POWER_TOGGLE => w::FAN,
        ops::AC_TOGGLE => w::AC,
        ops::AUTO_TOGGLE => w::AUTO,
        ops::FRONT_DEFROST_TOGGLE => w::FRONT_DEFROST,
        ops::RECIRCULATION_TOGGLE => w::RECIRCULATION,
        ops::VENT_NEXT | ops::SET_VENT_MODE => w::VENT_MODE,
        ops::SYNC_TOGGLE => w::SYNC,
        ops::DRIVER_ONLY_TOGGLE => w::DRIVER_ONLY,
        ops::REAR_DEFROST_TOGGLE => w::REAR_DEFROST,
        ops::SET_STEER_HEAT => w::STEER_HEAT,
        _ => {
            return seat_index(op).map(|i| {
                if op >= ops::SET_DRIVER_VENT {
                    w::DRIVER_VENT + i
                } else {
                    w::DRIVER_HEAT + i
                }
            })
        }
    })
}

impl ClimateStateCore {
    /// USM/BCM 재조회 중 사양이나 시트 백엔드가 바뀐 좌석에는 이전 표시값으로 쓰지 않는다.
    pub fn step_option(&self, op: u8) -> Option<i32> {
        if matches!(field(op), Some(w::TEMP_HALF_C | w::PASSENGER_TEMP_HALF_C)) {
            return Some((self.r.unit << 8) | self.r.temperature_profile());
        }
        if op == ops::SET_STEER_HEAT {
            Some(self.r.seats.steer_opt)
        } else {
            let i = seat_index(op)?;
            let routes = self.seat_routes();
            let (opts, _) = self.seat_view(routes);
            let tag = if routes[i] == Backend::BcmVr { 1 << 24 } else { 0 };
            Some(opts[i] ^ tag)
        }
    }
    fn readback(&self, op: u8) -> Vec<Call> {
        let mut reads = if let Some(i) = seat_index(op) {
            vec![Call::new(Self::seat_states(self.seat_routes())[i], &[])]
        } else {
            match field(op) {
                Some(w::TEMP_HALF_C) => vec![Call::status(TEMP)],
                Some(w::PASSENGER_TEMP_HALF_C) => vec![
                    Call::status(PASS_TEMP),
                    Call::status(SYNC),
                    Call::new(M::GetDriverOnlyValue, &[]),
                ],
                Some(w::FAN) => vec![Call::status(ON), Call::status(FAN)],
                Some(w::AC) => vec![Call::status(AC)],
                Some(w::AUTO) => vec![Call::status(AUTO)],
                Some(w::FRONT_DEFROST) => vec![Call::status(DEFROST)],
                Some(w::RECIRCULATION) => vec![Call::status(INTAKE)],
                Some(w::VENT_MODE) => vec![Call::status(VENT)],
                Some(w::SYNC) => vec![Call::status(SYNC)],
                Some(w::DRIVER_ONLY) => vec![Call::new(M::GetDriverOnlyValue, &[])],
                _ => Vec::new(), // BCM 리스너가 도착해야만 뒷유리·핸들 상태가 바뀐다.
            }
        };
        reads.retain(|c| self.supports(c.method));
        reads
    }
    pub fn preflight(&self, op: u8) -> Vec<Call> {
        let mut reads = Vec::new();
        if let Some(i) = seat_index(op) {
            if i >= 2 {
                reads.push(Call::new(M::SupportARearLockSettings, &[]));
            }
            // USM 사양을 먼저 새로 읽는다. USM이 유효하지 않은 차종은 B-CAN 사양·상태도 쓰기 직전에 확인한다.
            let backend = self.seat_routes()[i];
            let usm = self.supports(OPTIONS[i]);
            if usm || backend == Backend::Usm {
                reads.push(Call::new(OPTIONS[i], &[]));
            }
            if !(usm && valid_option(self.r.seats.options[i])) && backend == Backend::BcmVr {
                if self.supports(BCM_OPTIONS[i]) {
                    reads.push(Call::new(BCM_OPTIONS[i], &[]));
                }
                if i == 0 && self.supports(M::GetVrSeatDrvOption) {
                    reads.push(Call::new(M::GetVrSeatDrvOption, &[]));
                } else if i == 1 && self.supports(M::GetVrStatus) {
                    reads.push(Call::new(M::GetVrStatus, &[0x52]));
                }
            }
        }
        match field(op) {
            Some(w::TEMP_HALF_C | w::PASSENGER_TEMP_HALF_C) => {
                reads.push(Call::new(M::GetTemperatureUnit, &[]));
                self.range_reads(&mut reads);
            }
            Some(w::DRIVER_ONLY) => reads.push(Call::status(ON)),
            Some(w::SYNC) => {
                reads.extend(
                    [
                        M::IsSetAllDatcResp,
                        M::GetClimateType,
                        M::IsFrontMtcType,
                        M::SupportFrontClimateControl,
                        M::GetDriverOnlyValue,
                    ]
                    .into_iter()
                    .filter(|m| self.supports(*m))
                    .map(|m| Call::new(m, &[])),
                );
                reads.push(Call::status(PASS_TEMP));
            }
            Some(w::STEER_HEAT) => reads.push(Call::new(M::GetStrgWhlHeatingOpt, &[])),
            Some(w::VENT_MODE) => reads.push(Call::status(AUTO)),
            _ => {}
        }
        reads.extend(self.readback(op));
        reads
    }
    fn temp_command(&self, passenger: bool, goal: i32) -> Option<Call> {
        if self.r.unit == 1
            && self.supports(M::IsNewTempRange)
            && !matches!(self.r.new_range, 0 | 1)
        {
            return None;
        }
        let profile = self.r.temperature_profile();
        if profile == temp::NONE { return None; }
        let (min, max) = temp::bounds(profile);
        if !(min..=max).contains(&goal) {
            return None;
        }
        match self.r.unit {
            1 => {
                let raw = if self.r.kr() {
                    match goal {
                        33 => 1,
                        55 => 254,
                        _ => goal - 28,
                    }
                } else {
                    goal - 28
                };
                Some(front(if passenger { 29 } else { 28 }, raw))
            }
            2 => {
                let f = ((goal as f64 * 0.9 + 32.0).round() as i32).clamp(62, 90);
                Some(if passenger {
                    front(31, f - 56)
                } else {
                    Call::new(M::SetVrClimateStatus, &[TEMP, f, 2])
                })
            }
            _ => None,
        }
    }
    pub fn plan(&self, role: CallerRole, op: u8, expected: i32, mode: i32) -> Result<Command, i32> {
        let invalid = dcc4::WHY_REQUEST;
        if !matches!(mode, 1 | 2)
            || mode == 2 && (op >= 64 || dcc4::MOVING_OPS & (1_u64 << op) == 0)
        {
            return Err(dcc4::WHY_FOREGROUND);
        }
        let mut field = field(op).ok_or(invalid)?;
        let direct = op >= ops::SET_DRIVER_TEMP;
        if expected < 0 || direct && expected >> 16 != 0 {
            return Err(invalid);
        }
        let current = if direct { expected >> 8 } else { expected };
        let s = self.words(mode);
        let seat = seat_index(op);
        let auto_vent = seat.is_some_and(|i| {
            role == CallerRole::Aa
                && op <= ops::REAR_RIGHT_HEAT_NEXT
                && dcc4::prefers_vent(&s, i, self.threshold)
        });
        if let Some(i) = seat.filter(|_| auto_vent) {
            field = w::DRIVER_VENT + i;
        }
        if s[w::STATUS] != 0 || s.get(field) != Some(&current) {
            return Err(invalid);
        }
        let derived_fan = role == CallerRole::Cp
            && op == ops::DRIVER_ONLY_TOGGLE
            && current == 1
            && self.r.integer(ON) == 2
            && s[w::FAN] == 0
            && self.supports(M::SetFrontClimateControl);
        if (ops::FRONT_DEFROST_TOGGLE..=ops::POWER_TOGGLE).contains(&op)
            && s[w::OPERABLE] & (1 << op) == 0
            && !derived_fan
        {
            return Err(invalid);
        }
        let mut follow_up = None;
        let mut fallback = None;
        let mut seat_goal = None;
        let mut goal = if direct { expected & 255 } else { 1 - current };
        let call = if let Some(i) = seat {
            let routes = self.seat_routes();
            let (seat_opts, _) = self.seat_view(routes);
            if i >= 2 && self.r.rear_lock != 0 {
                return Err(invalid);
            }
            let cool = auto_vent || op >= ops::SET_DRIVER_VENT;
            if role == CallerRole::Cp && cool && i >= 2 {
                return Err(invalid);
            }
            if !direct {
                goal = if cool {
                    let max = if s[w::SEAT_CAPS] & (1 << (4 + i)) != 0 {
                        3
                    } else {
                        2
                    };
                    (current + 1) % (max + 1)
                } else if current == 1 && matches!(seat_opts[i], 1 | 5) {
                    3
                } else {
                    (current + 1) % 4
                };
            }
            // 쓰기는 캐시에만 남은 사양을 사용하지 않는다(실시간 사양·관측 추론만).
            let raw = raw_goal(seat_opts[i], cool, goal).ok_or(invalid)?;
            seat_goal = Some((i, raw));
            let (primary, second) = self.seat_command(routes[i], i, raw).ok_or(invalid)?;
            fallback = second;
            primary
        } else {
            match field {
                w::TEMP_HALF_C | w::PASSENGER_TEMP_HALF_C => {
                    if !direct {
                        goal = current
                            + if matches!(op, ops::TEMP_DOWN | ops::PASS_TEMP_DOWN) {
                                -1
                            } else {
                                1
                            };
                    }
                    self.temp_command(field == w::PASSENGER_TEMP_HALF_C, goal)
                        .ok_or(invalid)?
                }
                w::FAN => {
                    if !direct {
                        goal = match op {
                            ops::FAN_DOWN => current - 1,
                            ops::FAN_UP => current + 1,
                            _ => i32::from(current == 0),
                        };
                    }
                    if !(0..=8).contains(&goal) {
                        return Err(invalid);
                    }
                    fan(goal)
                }
                w::AC => vr(AC, goal),
                w::AUTO => vr(AUTO, goal),
                w::FRONT_DEFROST => vr(DEFROST, goal),
                w::RECIRCULATION => vr(INTAKE, goal),
                w::VENT_MODE => {
                    let allowed = if role == CallerRole::Cp && op == ops::SET_VENT_MODE {
                        self.supports(M::SetVrClimateStatus) && s[w::VENT_MODE] >= 0
                    } else {
                        s[w::OPERABLE] & (1 << op) != 0
                    };
                    if !allowed {
                        return Err(invalid);
                    }
                    if !direct {
                        goal = current % 3 + 1;
                    }
                    if !(1..=3).contains(&goal) {
                        return Err(invalid);
                    }
                    vr(VENT, goal)
                }
                w::SYNC => vr(SYNC, goal + 1),
                w::DRIVER_ONLY => {
                    if derived_fan {
                        follow_up = Some(front(24, 0));
                        fan(1)
                    } else {
                        front(24, goal)
                    }
                }
                w::REAR_DEFROST => Call::new(M::SetRrDefoggerCmdAvn, &[goal]),
                w::STEER_HEAT => {
                    if !matches!(self.r.seats.steer_opt, 1 | 2) || goal > self.r.seats.steer_opt {
                        return Err(invalid);
                    }
                    Call::new(M::SetStrgWhlHeatedCmdAvn, &[goal])
                }
                _ => return Err(invalid),
            }
        };
        if current == goal || !self.supports(call.method) {
            return Err(invalid);
        }
        Ok(Command {
            op,
            call,
            follow_up,
            fallback,
            seat: seat_goal,
            field,
            goal,
            readback: self.readback(op),
        })
    }

    /// 좌석 쓰기의 (첫 명령, 대체 명령). B-CAN 앞좌석은 VR 단수 명령이 먼저이고 순정 500 ms 0xF 자동 복귀가
    /// 내장된 `requestHeatingSeatProfileCmd(3,3,3,drv,ast,rl,rr,3)`(0x020b, 미변경 15)가 우선 대체다.
    /// 0x020b 미지원 시에만 `requestSeatHeaterVentInfo`(0x020a, 미변경 -1)로 폴백한다.
    fn seat_command(&self, backend: Backend, i: usize, raw: i32) -> Option<(Call, Option<Call>)> {
        match backend {
            Backend::Usm => Some((Call::new(*SETTERS.get(i)?, &[raw]), None)),
            Backend::BcmVr => {
                let bcm = if self.supports(M::RequestHeatingSeatProfileCmd) {
                    let mut args = [3, 3, 3, 15, 15, 15, 15, 3];
                    if let Some(slot) = args.get_mut(3 + i) {
                        *slot = raw;
                    }
                    Some(Call::new(M::RequestHeatingSeatProfileCmd, &args))
                } else if self.supports(M::RequestSeatHeaterVentInfo) {
                    let mut args = [-1; 4];
                    if let Some(slot) = args.get_mut(i) {
                        *slot = raw;
                    }
                    Some(Call::new(M::RequestSeatHeaterVentInfo, &args))
                } else {
                    None
                };
                match VR_SETTERS.get(i).filter(|m| self.supports(**m)) {
                    Some(vr) => Some((Call::new(*vr, &[raw]), bcm)),
                    None => Some((bcm?, None)),
                }
            }
        }
    }
}

#[cfg(test)]
mod vent_mode_tests {
    use super::*;
    use d_climate_wire::CallerRole::{Aa, Cp};

    fn vent_core(auto: f32, vent: f32) -> ClimateStateCore {
        let mut core = ClimateStateCore::new(DetectedCache::default());
        core.bridge(u64::MAX, 255);
        core.read(&Call::status(ON), 1.0_f32.to_bits() as i32);
        core.read(&Call::status(AUTO), auto.to_bits() as i32);
        core.read(&Call::status(VENT), vent.to_bits() as i32);
        core
    }

    #[test]
    fn direct_vent_during_auto_does_not_enable_legacy_cycle_or_aa_defrost_write() {
        // AUTO에서도 명시적인 풍향 선택과 기존 순환 명령을 분리한다.
        let core = vent_core(1.0, 1.0);
        assert_eq!(core.words(1)[w::OPERABLE] & (1 << ops::VENT_NEXT), 0);
        assert_ne!(core.words(1)[w::OPERABLE] & (1 << ops::SET_VENT_MODE), 0);
        for goal in [2, 3] {
            let cmd = core
                .plan(Cp, ops::SET_VENT_MODE, (1 << 8) | goal, 1)
                .unwrap();
            assert_eq!(cmd.call, Call::new(M::SetVrClimateStatus, &[VENT, goal, 0]));
            assert_eq!(cmd.goal, goal);
            for mode in [1, 2] {
                let aa = core.plan(Aa, ops::SET_VENT_MODE, (1 << 8) | goal, mode).unwrap();
                assert_eq!(aa.call, cmd.call);
                assert_eq!(aa.goal, goal);
            }
        }
        for (expected, mode) in [(0x102, 0), (0x203, 1), (0x100, 1), (0x104, 1), (0x106, 1)] {
            assert!(core.plan(Aa, ops::SET_VENT_MODE, expected, mode).is_err());
        }
        assert!(vent_core(-1.0, 1.0).plan(Aa, ops::SET_VENT_MODE, 0x102, 1).is_err());
        assert!(core.plan(Cp, ops::VENT_NEXT, 1, 1).is_err());
        assert!(core.plan(Aa, ops::VENT_NEXT, 1, 1).is_err());

        // 제상/미지정 송풍(0, 4, 10): AUTO 여부와 무관하게 CP SET_VENT_MODE(1..=3) 허용, AA 거부.
        for auto in [0.0, 1.0] {
            for current in [0, 4, 10] {
                let core = vent_core(auto, current as f32);
                assert_eq!(core.words(1)[w::OPERABLE] & (1 << ops::VENT_NEXT), 0);
                assert_eq!(core.words(1)[w::OPERABLE] & (1 << ops::SET_VENT_MODE), 0);
                for goal in 1..=3 {
                    let cmd = core
                        .plan(Cp, ops::SET_VENT_MODE, (current << 8) | goal, 1)
                        .unwrap();
                    assert_eq!(cmd.call, Call::new(M::SetVrClimateStatus, &[VENT, goal, 0]));
                    assert!(core
                        .plan(Aa, ops::SET_VENT_MODE, (current << 8) | goal, 1)
                        .is_err());
                }
                assert!(core.plan(Cp, ops::SET_VENT_MODE, current << 8, 1).is_err());
                assert!(core
                    .plan(Cp, ops::SET_VENT_MODE, (current << 8) | 4, 1)
                    .is_err());
            }
        }

        // SetVrClimateStatus ABI 미지원 시 CP도 거부.
        let mut no_vr = vent_core(1.0, 4.0);
        no_vr.bridge(u64::MAX ^ (1 << M::SetVrClimateStatus.abi_bit()), 255);
        no_vr.read(&Call::status(VENT), 4.0_f32.to_bits() as i32);
        assert!(no_vr.plan(Cp, ops::SET_VENT_MODE, (4 << 8) | 1, 1).is_err());
        no_vr.read(&Call::status(VENT), 1.0_f32.to_bits() as i32);
        no_vr.read(&Call::status(AUTO), 1.0_f32.to_bits() as i32);
        assert!(no_vr.plan(Aa, ops::SET_VENT_MODE, 0x102, 1).is_err());

        // AUTO=0, 송풍 1..=3: 기존 AA SET_VENT_MODE 및 VENT_NEXT 정상 허용 보존.
        let normal = vent_core(0.0, 1.0);
        assert_ne!(normal.words(1)[w::OPERABLE] & (1 << ops::VENT_NEXT), 0);
        assert_eq!(
            normal.plan(Aa, ops::SET_VENT_MODE, (1 << 8) | 3, 1).unwrap().call,
            Call::new(M::SetVrClimateStatus, &[VENT, 3, 0])
        );
        assert_eq!(
            normal.plan(Aa, ops::VENT_NEXT, 1, 1).unwrap().call,
            Call::new(M::SetVrClimateStatus, &[VENT, 2, 0])
        );
    }
}
