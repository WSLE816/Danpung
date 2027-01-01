// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.util.Arrays;
import static kr.danpung.dclimate.BinderCompatibilityTest.require;

/** Join the standalone Binder tests to the actual DiPO climate map. */
public final class DipoBinderPortTest {
    static int[] unknown() {
        // DCC4 status 3 프레임(AaClimateMap.unknown이 제거되어 시험이 같은 값을 만든다).
        int[] s = new int[AaClimateMap.REPLY_WORDS];
        Arrays.fill(s, -1);
        s[0] = 3;
        s[7] = 0;
        s[AaClimateMap.OPERABLE] = 0;
        s[AaClimateMap.AMBIENT_HALF_C] = AaClimateMap.AMBIENT_UNKNOWN;
        s[AaClimateMap.SEAT_CAPS] = 0;
        s[AaClimateMap.STEER_MAX] = 0;
        return s;
    }

    static void cpOffFiveCharacteristics() {
        require(DCoreCpMap.HVAC_KNOWN_BIT == (1 << 28) && DCoreCpMap.HVAC_ON_BIT == (1 << 29), "OPERABLE 상위 비트 계약");
        // ON=2, DRIVER_ONLY=0, fan=0 -> 5개 전원 특성(514, 519, 564, 533, 567) 모두 FALSE
        int[] off = unknown();
        off[0] = 0;
        off[2] = 0;
        off[AaClimateMap.DRIVER_ONLY] = 0;
        off[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT;
        java.util.Map<Long, Object> offMap = DCoreCpMap.readings(off, 0);
        for (long iid : new long[] {ClimateMap.HVAC_ON, ClimateMap.DRIVER_ON, ClimateMap.DRIVER_ZONE_ON,
                ClimateMap.PASSENGER_ON, ClimateMap.PASSENGER_ZONE_ON}) {
            require(Boolean.FALSE.equals(offMap.get(iid)), "HVAC OFF 5특성 false: " + iid);
        }
        require(Boolean.FALSE.equals(offMap.get(ClimateMap.FAN_ON))
                && Long.valueOf(0L).equals(offMap.get(ClimateMap.FAN_LEVEL)), "HVAC OFF 송풍 0");

        // ON=2, fan=-1(송풍 미판독)에서도 5개 전원 특성 모두 FALSE
        off[2] = -1;
        java.util.Map<Long, Object> offNoFan = DCoreCpMap.readings(off, 0);
        for (long iid : new long[] {ClimateMap.HVAC_ON, ClimateMap.DRIVER_ON, ClimateMap.DRIVER_ZONE_ON,
                ClimateMap.PASSENGER_ON, ClimateMap.PASSENGER_ZONE_ON}) {
            require(Boolean.FALSE.equals(offNoFan.get(iid)), "HVAC OFF(fan=-1) 5특성 false: " + iid);
        }
        require(!offNoFan.containsKey(ClimateMap.FAN_ON) && !offNoFan.containsKey(ClimateMap.FAN_LEVEL), "fan=-1 송풍 생략");

        // ON=1, DRIVER_ONLY=0 -> 5개 모두 TRUE
        int[] onDual = unknown();
        onDual[0] = 0;
        onDual[2] = 4;
        onDual[AaClimateMap.DRIVER_ONLY] = 0;
        onDual[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT | DCoreCpMap.HVAC_ON_BIT;
        java.util.Map<Long, Object> onDualMap = DCoreCpMap.readings(onDual, 0);
        for (long iid : new long[] {ClimateMap.HVAC_ON, ClimateMap.DRIVER_ON, ClimateMap.DRIVER_ZONE_ON,
                ClimateMap.PASSENGER_ON, ClimateMap.PASSENGER_ZONE_ON}) {
            require(Boolean.TRUE.equals(onDualMap.get(iid)), "HVAC ON(dual) 5특성 true: " + iid);
        }

        // ON=1, DRIVER_ONLY=1, fan=0 -> 운전석 TRUE, 조수석 FALSE
        int[] onDriverOnly = unknown();
        onDriverOnly[0] = 0;
        onDriverOnly[2] = 0;
        onDriverOnly[AaClimateMap.DRIVER_ONLY] = 1;
        onDriverOnly[AaClimateMap.OPERABLE] = DCoreCpMap.HVAC_KNOWN_BIT | DCoreCpMap.HVAC_ON_BIT;
        java.util.Map<Long, Object> doMap = DCoreCpMap.readings(onDriverOnly, 0);
        require(Boolean.TRUE.equals(doMap.get(ClimateMap.HVAC_ON))
                && Boolean.TRUE.equals(doMap.get(ClimateMap.DRIVER_ON))
                && Boolean.TRUE.equals(doMap.get(ClimateMap.DRIVER_ZONE_ON))
                && Boolean.FALSE.equals(doMap.get(ClimateMap.PASSENGER_ON))
                && Boolean.FALSE.equals(doMap.get(ClimateMap.PASSENGER_ZONE_ON)), "HVAC ON + DRIVER_ONLY=1");

        // ON=1, 싱글존(DRIVER_ONLY=-1) -> 운전석 TRUE, 조수석 미기록
        onDriverOnly[AaClimateMap.DRIVER_ONLY] = -1;
        java.util.Map<Long, Object> singleMap = DCoreCpMap.readings(onDriverOnly, 0);
        require(Boolean.TRUE.equals(singleMap.get(ClimateMap.HVAC_ON))
                && !singleMap.containsKey(ClimateMap.PASSENGER_ON)
                && !singleMap.containsKey(ClimateMap.PASSENGER_ZONE_ON), "HVAC ON 싱글존");

        // HVAC_KNOWN_BIT 미설정 / 음수 OPERABLE(-1) -> 기존 폴백 유지
        int[] legacy = unknown();
        legacy[0] = 0;
        legacy[2] = 0;
        legacy[AaClimateMap.DRIVER_ONLY] = 0;
        legacy[AaClimateMap.OPERABLE] = -1;
        java.util.Map<Long, Object> legacyMap = DCoreCpMap.readings(legacy, 0);
        require(!legacyMap.containsKey(ClimateMap.HVAC_ON) && !legacyMap.containsKey(ClimateMap.PASSENGER_ON),
                "음수 OPERABLE(-1) 폴백 유지");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) System.load(args[0]);
        kr.danpung.dclimate.BinderCompatibilityTest.verify(AaClimateMap.MOVING_OPS);
        cpOffFiveCharacteristics();
        System.out.println("DCB1 46 methods, 24-byte HELLO, role gates, 10 fresh reads plus 2 final vetoes, listener lifecycle/unregister, self-detaching revocation, CP OFF 5-char, synchronous out arrays passed");
    }
}
