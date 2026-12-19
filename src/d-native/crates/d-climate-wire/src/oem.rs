// SPDX-License-Identifier: GPL-3.0-or-later
//! DCB1의 서비스·메서드·리스너 식별자. 수치는 펌웨어와 독립적인 고정 와이어 값이다.

macro_rules! wire_enum {
    ($(#[$attr:meta])* pub enum $name:ident : $repr:ty {
        $($(#[$entry_attr:meta])* $entry:ident = $id:literal),+ $(,)?
    }) => {
        $(#[$attr])*
        #[derive(Debug, Clone, Copy, PartialEq, Eq)]
        #[repr($repr)]
        pub enum $name {
            $($(#[$entry_attr])* $entry = $id),+
        }

        impl TryFrom<$repr> for $name {
            type Error = ();

            fn try_from(value: $repr) -> Result<Self, Self::Error> {
                match value {
                    $($id => Ok(Self::$entry),)+
                    _ => Err(()),
                }
            }
        }
    };
}

wire_enum! {
    pub enum OemService: u8 {
        Datc = 1,
        Bcm = 2,
        Usm = 3,
        System = 4,
        Mode = 5,
        Pgs = 6,
        Regulation = 7,
        Vr = 8,
    }
}

macro_rules! method_table {
    ($($svc:ident {
        $($entry:ident = $id:literal, $write:literal, $argc:literal, $name:literal, $sig:literal;)+
    })+) => {
        wire_enum! {
            /// DCore가 DiPO의 OEM Binder로 실행하는 공조 입출력과 주행 상태 조회.
            /// DATC·BCM 리스너 등록 및 Binder 토큰은 DiPO의 서비스별 생명주기에서 관리한다.
            pub enum MethodId: u16 {
                $($(#[doc = concat!($name, " ", $sig)] $entry = $id,)+)+
            }
        }

        impl MethodId {
            /// 와이어 ID 오름차순 전체 표. HELLO.abi_ok_mask의 비트 i가 ALL[i]이며
            /// DiPO `DcbProtocol.METHODS`와 같은 순서다.
            pub const ALL: &'static [Self] = &[$($(Self::$entry,)+)+];

            pub const fn service(self) -> OemService {
                match self {
                    $($(Self::$entry)|+ => OemService::$svc,)+
                }
            }

            pub const fn is_write(self) -> bool {
                match self { $($(Self::$entry => $write,)+)+ }
            }

            pub const fn argc(self) -> u8 {
                match self { $($(Self::$entry => $argc,)+)+ }
            }

            /// DiPO에서 CarApi.code로 현재 펌웨어의 트랜잭션을 찾을 때 사용하는 이름과 JVM 서명.
            pub const fn oem_binding(self) -> (&'static str, &'static str) {
                match self { $($(Self::$entry => ($name, $sig),)+)+ }
            }

            /// HELLO.abi_ok_mask에서 이 메서드의 비트(ALL의 순번). 64개를 넘는 표는 컴파일되지 않는다.
            pub const fn abi_bit(self) -> u32 {
                match self { $($(Self::$entry => Ordinal::$entry as u32,)+)+ }
            }

            /// 이 메서드가 DiPO의 현재 펌웨어에 결속되었는가.
            pub fn in_mask(self, abi_ok_mask: u64) -> bool {
                abi_ok_mask
                    .checked_shr(self.abi_bit())
                    .is_some_and(|bits| bits & 1 == 1)
            }
        }

        /// 선언 순서 그대로의 순번(0부터). 표가 오름차순임은 시험이 고정한다.
        #[allow(non_camel_case_types, dead_code)]
        enum Ordinal { $($($entry,)+)+ }

        const _: () = assert!(MethodId::ALL.len() <= 64);
    };
}

method_table! {
    Datc {
        GetTemperatureUnit = 0x0101, false, 0, "getTemperatureUnit", "()I";
        GetDriverOnlyValue = 0x0102, false, 0, "getDriverOnlyValue", "()I";
        GetVrClimateStatus = 0x0103, false, 1, "getVRClimateStatus", "(I)F";
        SetVrClimateStatus = 0x0104, true, 3, "setVRClimateStatus", "(III)V";
        SetFrontClimateControl = 0x0105, true, 2, "setFrontClimateControl", "(II)V";
        SupportARearLockSettings = 0x0106, false, 0, "supportARearLockSettings", "()Z";
        IsNewTempRange = 0x0107, false, 0, "isNewTempRange", "()Z";
        IsSetAllDatcResp = 0x0108, false, 0, "isSetAllDatcResp", "()Z";
        GetClimateInfo = 0x0109, false, 1, "getClimateInfo", "(I)I";
        GetClimateType = 0x010a, false, 0, "getClimateType", "()I";
        IsFrontMtcType = 0x010b, false, 0, "isFrontMTCType", "()Z";
        SupportFrontClimateControl = 0x010c, false, 0, "supportFrontClimateControl", "()Z";
    }
    Bcm {
        GetStrgWhlHeatingOpt = 0x0201, false, 0, "getStrgWhlHeatingOpt", "()I";
        // B-CAN 시트(캐스퍼 등 IUSMService 시트 미장착 차종). 사양·상태 인코딩은 USM과 같다.
        GetDrvSeatHeatOption = 0x0202, false, 0, "getDrvSeatHeatOption", "()I";
        GetAstSeatHeatOption = 0x0203, false, 0, "getAstSeatHeatOption", "()I";
        GetRlSeatHeatOption = 0x0204, false, 0, "getRLSeatHeatOption", "()I";
        GetRrSeatHeatOption = 0x0205, false, 0, "getRRSeatHeatOption", "()I";
        GetDrvSeatHeatState = 0x0206, false, 0, "getDrvSeatHeatState", "()I";
        GetAstSeatHeatState = 0x0207, false, 0, "getAstSeatHeatState", "()I";
        GetRlSeatHeatState = 0x0208, false, 0, "getRLSeatHeatState", "()I";
        GetRrSeatHeatState = 0x0209, false, 0, "getRRSeatHeatState", "()I";
        // (운전석, 동승석, 뒷좌석 왼쪽, 오른쪽). -1은 그 좌석을 바꾸지 않는다.
        RequestSeatHeaterVentInfo = 0x020a, true, 4, "requestSeatHeaterVentInfo", "(IIII)V";
        // 순정 8인자 B-CAN 시트 프로필 명령(500 ms 0xF 자동 복귀 타이머 내장; 미변경 좌석은 0xF=15).
        RequestHeatingSeatProfileCmd = 0x020b, true, 8, "requestHeatingSeatProfileCmd", "(IIIIIIII)V";
    }
    Usm {
        GetFrontSeatHeatDrvState = 0x0301, false, 0, "getFrontSeatHeat_DrvState", "()I";
        GetFrontSeatHeatAstState = 0x0302, false, 0, "getFrontSeatHeat_AstState", "()I";
        GetRearSeatHeatLeftState = 0x0303, false, 0, "getRearSeatHeat_LeftState", "()I";
        GetRearSeatHeatRightState = 0x0304, false, 0, "getRearSeatHeat_RightState", "()I";
        GetFrontSeatHeatDrvOption = 0x0305, false, 0, "getFrontSeatHeat_DrvOption", "()I";
        GetFrontSeatHeatAstOption = 0x0306, false, 0, "getFrontSeatHeat_AstOption", "()I";
        GetRearSeatHeatLeftOption = 0x0307, false, 0, "getRearSeatHeat_LeftOption", "()I";
        GetRearSeatHeatRightOption = 0x0308, false, 0, "getRearSeatHeat_RightOption", "()I";
        SetFrontSeatHeatDrvStep = 0x0309, true, 1, "setFrontSeatHeatDrvStep", "(I)V";
        SetFrontSeatHeatAstStep = 0x030a, true, 1, "setFrontSeatHeatAstStep", "(I)V";
        SetRearSeatHeatLeftStep = 0x030b, true, 1, "setRearSeatHeatLeftStep", "(I)V";
        SetRearSeatHeatRightStep = 0x030c, true, 1, "setRearSeatHeatRightStep", "(I)V";
    }
    System {
        GetGearPStatus = 0x0401, false, 0, "getGearPStatus", "()I";
        GetVehicleSpeed = 0x0402, false, 0, "getVehicleSpeed", "()I";
    }
    Mode {
        IsRearViewOn = 0x0501, false, 0, "isRearViewOn", "()Z";
    }
    Pgs {
        IsReverseStatus = 0x0601, false, 0, "isReverseStatus", "()Z";
    }
    Regulation {
        GetStatus = 0x0701, false, 0, "getStatus", "()I";
    }
    Vr {
        SetRrDefoggerCmdAvn = 0x0801, true, 1, "set_RrDefogger_Cmd_AVN", "(I)V";
        SetStrgWhlHeatedCmdAvn = 0x0802, true, 1, "set_StrgWhlHeated_Cmd_AVN", "(I)V";
        // 앞좌석 단수 명령: 2 끔, 3..5 통풍 1..3단, 6..8 열선 1..3단(USM 상태 인코딩과 같다).
        SetFlSeatHeatVrCmdAvn = 0x0803, true, 1, "set_FLSeatHeatVRcmd_Cmd_AVN", "(I)V";
        SetFrSeatHeatVrCmdAvn = 0x0804, true, 1, "set_FRSeatHeatVRcmd_Cmd_AVN", "(I)V";
        GetVrSeatDrvOption = 0x0805, false, 0, "get_VR_SeatDrv_Option", "()I";
        // 0x52: 동승석 통풍/열선 사양(0..6).
        GetVrStatus = 0x0806, false, 1, "getVRStatus", "(I)I";
    }
}

macro_rules! event_table {
    ($($svc:ident {
        $($(#[$attr:meta])* $entry:ident = $id:literal, $valc:literal;)+
    })+) => {
        wire_enum! {
            /// DiPO가 OEM 리스너로부터 해석해 전달하는 정수 이벤트.
            /// 온도 실수는 IEEE 754 binary32 원시 비트를 i32 한 워드에 보존한다.
            pub enum ListenerEventKind: u16 {
                $($($(#[$attr])* $entry = $id,)+)+
            }
        }

        impl ListenerEventKind {
            pub const fn service(self) -> OemService {
                match self { $($(Self::$entry)|+ => OemService::$svc,)+ }
            }

            pub const fn valc(self) -> u8 {
                match self { $($(Self::$entry => $valc,)+)+ }
            }
        }
    };
}

event_table! {
    Datc {
        /// onTemperatureInformation의 앞 8워드. 운전석 °C, °F, 동승석 °C, °F 순서로 각 (온도, 상태).
        DatcTemperatures = 0x0101, 8;
        /// onTemperatureInformation의 외기 (°C, 상태, °F, 상태). 외기 필드를 수신한 경우에만 전송.
        DatcAmbientTemperatures = 0x0102, 4;
        /// onDatcStatus의 mMainBlowerLevel.
        DatcFan = 0x0103, 1;
        /// onDatcStatus의 getModeDrive() 운전석 풍향. getVentMode()는 별도 사양 비트다.
        DatcMode = 0x0104, 1;
        /// onDatcStatus의 mOpStatus, mAuto, mAcOnOff, mIntake, mSyncDisp, mDriverOnly.
        DatcClimate = 0x0105, 6;
    }
    Bcm {
        /// onRemoteTeleHeatingStatusChanged의 (핸들 열선, 뒷유리 열선).
        BcmRemoteTeleHeating = 0x0201, 2;
        /// onSeatHeaterStatusChanged의 네 인자를 OEM 순서대로 전달.
        BcmSeatHeat = 0x0202, 4;
        /// onSeatVentilationStatusChanged의 네 인자를 OEM 순서대로 전달.
        BcmSeatVentilation = 0x0203, 4;
        /// onDrvSeatHeaterStatusChanged의 운전석 상태.
        BcmDriverSeatHeat = 0x0204, 1;
        /// onAstSeatHeaterStatusChanged의 동승석 상태.
        BcmPassengerSeatHeat = 0x0205, 1;
        /// onRLSeatHeaterStatusChanged의 뒷좌석 왼쪽 상태.
        BcmRearLeftSeatHeat = 0x0206, 1;
        /// onRRSeatHeaterStatusChanged의 뒷좌석 오른쪽 상태.
        BcmRearRightSeatHeat = 0x0207, 1;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn method_ids_pin_services_and_signatures() -> Result<(), ()> {
        for (service_id, last) in [
            (1, 12),
            (2, 11),
            (3, 12),
            (4, 2),
            (5, 1),
            (6, 1),
            (7, 1),
            (8, 6),
        ] {
            let service = OemService::try_from(service_id).ok();
            assert!(service.is_some());
            for slot in 1..=last {
                let id = (u16::from(service_id) << 8) | slot;
                let method = MethodId::try_from(id)?;
                assert_eq!(method as u16, id);
                assert_eq!(Some(method.service()), service);
                let (name, signature) = method.oem_binding();
                assert!(!name.is_empty());
                assert_eq!(method.is_write(), signature.ends_with(")V"));
                assert_eq!(
                    usize::from(method.argc()),
                    signature.bytes().skip(1).take_while(|b| *b == b'I').count()
                );
            }
        }
        assert!(OemService::try_from(0).is_err());
        assert!(OemService::try_from(9).is_err());
        for id in [0, 0x0100, 0x010d, 0x020c, 0x030d, 0x0807, u16::MAX] {
            assert!(MethodId::try_from(id).is_err());
        }
        Ok(())
    }

    #[test]
    fn abi_bits_follow_ascending_wire_order_beyond_32() {
        assert_eq!(MethodId::ALL.len(), 46);
        assert!(MethodId::ALL
            .windows(2)
            .all(|w| matches!(w, [a, b] if (*a as u16) < (*b as u16))));
        for (i, method) in MethodId::ALL.iter().enumerate() {
            assert_eq!(usize::try_from(method.abi_bit()).ok(), Some(i));
            assert!(method.in_mask(u64::MAX));
            assert!(!method.in_mask(u64::MAX ^ (1 << i)));
        }
        // 기존 32개 다음의 B-CAN·VR 시트 메서드도 u64 마스크에서 잘리지 않는다.
        assert_eq!(MethodId::GetStrgWhlHeatingOpt.abi_bit(), 12);
        assert_eq!(MethodId::RequestSeatHeaterVentInfo.abi_bit(), 21);
        assert_eq!(MethodId::RequestHeatingSeatProfileCmd.abi_bit(), 22);
        assert_eq!(MethodId::GetVrSeatDrvOption.abi_bit(), 44);
        assert_eq!(MethodId::GetVrStatus.abi_bit(), 45);
        assert!(MethodId::GetVrSeatDrvOption.in_mask(1 << 44));
        assert!(MethodId::GetVrStatus.in_mask(1 << 45));
        assert!(!MethodId::GetVrSeatDrvOption.in_mask(u64::from(u32::MAX)));
        assert_eq!(
            MethodId::RequestSeatHeaterVentInfo.oem_binding(),
            ("requestSeatHeaterVentInfo", "(IIII)V")
        );
        assert_eq!(MethodId::RequestSeatHeaterVentInfo.argc(), 4);
        assert_eq!(
            MethodId::RequestHeatingSeatProfileCmd.oem_binding(),
            ("requestHeatingSeatProfileCmd", "(IIIIIIII)V")
        );
        assert_eq!(MethodId::RequestHeatingSeatProfileCmd.argc(), 8);
        assert_eq!(MethodId::GetVrStatus.oem_binding(), ("getVRStatus", "(I)I"));
        assert_eq!(MethodId::GetVrStatus.argc(), 1);
    }

    #[test]
    fn listener_ids_pin_value_counts_and_service() {
        let groups: [(OemService, u16, &[u8]); 2] = [
            (OemService::Datc, 0x0101, &[8, 4, 1, 1, 6]),
            (OemService::Bcm, 0x0201, &[2, 4, 4, 1, 1, 1, 1]),
        ];
        for (service, start, counts) in groups {
            for (id, count) in (start..).zip(counts) {
                let event = ListenerEventKind::try_from(id);
                assert_eq!(
                    event.map(|kind| (kind as u16, kind.service(), kind.valc())),
                    Ok((id, service, *count))
                );
            }
        }
        for id in [0, 0x0106, 0x0208, u16::MAX] {
            assert!(ListenerEventKind::try_from(id).is_err());
        }
    }
}
