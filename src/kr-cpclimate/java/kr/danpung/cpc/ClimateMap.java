// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/ClimateMap.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Android에서 사용하는 CarPlay 공조 속성 번호. Rust가 읽기·목표·재확인 조건을 판정하고
 * DCore가 차량 판독과 명령을 실행한다.
 */
final class ClimateMap {
    static final long HVAC_ON = 514, COMPRESSOR = 515, MAX_DEFROST = 517, FAN_ON = 524, FAN_LEVEL = 525;
    static final long FAN_AUTO = 526, RECIRCULATION = 528, AUTO_CLIMATE = 530, ZONES_SYNCED = 538;
    static final int VR_AUTO = 8;
    static final long DRIVER_ON = 519, DRIVER_TARGET = 520, PASSENGER_ON = 533, PASSENGER_TARGET = 534;
    /** Apple's per-seat power (CAFZoneOn, added in data/vsdump-src climate.rs): the Climate app's seat power buttons */
    static final long DRIVER_ZONE_ON = 564, PASSENGER_ZONE_ON = 567;
    /** CarPlay's window heating levels (0/1); the Ioniq 6 has no heated windshield, so the front one is its defrost */
    static final long FRONT_WINDOW_HEATING = 541, REAR_WINDOW_HEATING = 545;
    static final long UPPER_ON = 549, UPPER_AUTO = 550, LOWER_ON = 559, LOWER_AUTO = 560;
    static final long DRIVER_SEAT_LEVEL = 1026, DRIVER_SEAT_ON = 1027, PASSENGER_SEAT_LEVEL = 1030, PASSENGER_SEAT_ON = 1031;
    static final long STEERING_LEVEL=571, REAR_LEFT_LEVEL=1034, REAR_RIGHT_LEVEL=1038,
            DRIVER_VENT_LEVEL=1042, PASSENGER_VENT_LEVEL=1046;
    static final int CELSIUS = 1, FAHRENHEIT_UNIT = 2;

    static final long MAX_AC = 516;

    static boolean seatSwitch(long iid) {
        return iid == (int)iid && kr.danpung.dnative.DCarPlayBridge.vehicle(10, (int)iid, 0, 0, null, 0, 0) == 1;
    }

    // ---- write side: what the phone wrote, as the car's own commands ----

    /**
     * a command: DATCService setVRClimateStatus(a, b, c), setFrontClimateControl(a, b), USMService a(b),
     * the rear defroster on (a 1) or off (a 0), or the heated steering wheel (a 0..maxStep) through VRService
     */
    static final int VR = 0, FRONT = 1, SEAT = 2, REAR = 3, STEER = 4;
    static final int SET_DRIVER_SEAT = 0xd5, SET_PASSENGER_SEAT = 0xd6;
    // Local command identifiers only; DCore resolves the actual rear seat methods for the active seat backend.
    static final int SET_REAR_LEFT_SEAT=-2, SET_REAR_RIGHT_SEAT=-3;
    static final int FRONT_DRIVER_ONLY = 24;
    static final int FAHRENHEIT = 2, FRONT_DRIVER_C = 28, FRONT_PASSENGER_C = 29, FRONT_PASSENGER_F = 31;
    static final int MIN_F = 62, MAX_F = 90;

    static final class Command {
        final int kind, a, b, c;

        Command(int kind, int a, int b, int c) {
            this.kind = kind;
            this.a = a;
            this.b = b;
            this.c = c;
        }

        @Override
        public String toString() {
            if (kind == REAR) return "rear(" + a + ")";
            if (kind == STEER) return "steer(" + a + ")";
            return (kind == VR ? "vr" : kind == FRONT ? "front" : "seat") + "(" + a + ", " + b + (kind == VR ? ", " + c : "") + ")";
        }
    }

    // Diagnostic raw command view. The bridge sends only DCC4 goals to DCore.
    static List<Command> commands(Map<Long, Object> written, Map<Long, Object> now, int unit,
                                  boolean newTempRange, int steps, boolean driverOnlyDetected) {
        int mode = (unit == CELSIUS || unit == FAHRENHEIT_UNIT ? unit : 0)
                | (newTempRange ? 4 : 0) | (driverOnlyDetected ? 8 : 0);
        int[] rows = DCoreCpMap.table(written, now);
        int count = DCoreCpMap.plan(rows, null, written, now, steps, mode);
        List<Command> result = new ArrayList<Command>();
        for (int i = 0; i < count * 4; i += 4)
            result.add(new Command(rows[i], rows[i+1], rows[i+2], rows[i+3]));
        return result;
    }
}
