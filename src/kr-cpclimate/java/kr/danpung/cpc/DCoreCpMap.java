// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** DCC4의 정규화된 관측값·연산과 CarPlay CAF의 속성 사이를 변환한다. */
final class DCoreCpMap {
    private DCoreCpMap() {}
    static final int HVAC_KNOWN_BIT = 1 << 28, HVAC_ON_BIT = 1 << 29;
    static final int AUTO_OP = 12;
    private static final int AUTO_WORD = AaClimateMap.FIELD[AUTO_OP];
    private static final long[] HEAT = { ClimateMap.DRIVER_SEAT_LEVEL, ClimateMap.PASSENGER_SEAT_LEVEL,
            ClimateMap.REAR_LEFT_LEVEL, ClimateMap.REAR_RIGHT_LEVEL };
    private static final long[] VENT = { ClimateMap.DRIVER_VENT_LEVEL, ClimateMap.PASSENGER_VENT_LEVEL };

    private static boolean valid(int n, int max) { return n >= 0 && n <= max; }

    private static void seat(Map<Long,Object> values, long iid, int level, int max) {
        if (!valid(level, max)) return;
        values.put(iid, (long)level);
        values.put(iid + 1, level > 0);
    }

    static Map<Long,Object> readings(int[] w, int caps) {
        Map<Long,Object> values = new LinkedHashMap<Long,Object>();
        if (!valid(w[0], 2)) return values;
        int operable = w[AaClimateMap.OPERABLE];
        if (operable >= 0 && (operable & HVAC_KNOWN_BIT) != 0) {
            boolean on = (operable & HVAC_ON_BIT) != 0;
            values.put(ClimateMap.HVAC_ON, on);
            values.put(ClimateMap.DRIVER_ON, on);
            values.put(ClimateMap.DRIVER_ZONE_ON, on);
            if (!on) {
                values.put(ClimateMap.PASSENGER_ON, false);
                values.put(ClimateMap.PASSENGER_ZONE_ON, false);
            } else if (valid(w[AaClimateMap.DRIVER_ONLY], 1)) {
                boolean passenger = w[AaClimateMap.DRIVER_ONLY] == 0;
                values.put(ClimateMap.PASSENGER_ON, passenger);
                values.put(ClimateMap.PASSENGER_ZONE_ON, passenger);
            }
            if (valid(w[2], 8)) {
                values.put(ClimateMap.FAN_ON, w[2] > 0);
                values.put(ClimateMap.FAN_LEVEL, (long)w[2]);
            }
        } else if (valid(w[2], 8)) {
            boolean blowing = w[2] > 0;
            // 0은 HVAC OFF와 전원 ON·송풍 0이 공유한다. Driver Only=1인 경우에는
            // 확인된 setter와 op17의 허용 조건(전원 ON)을 함께 사용해 구별할 수 있다.
            boolean powerKnown = blowing || (w[AaClimateMap.DRIVER_ONLY] == 1
                    && (caps & (1 << 6)) != 0 && operable >= 0);
            boolean on = blowing || driverOnlyOperable(w);
            if (powerKnown) {
                values.put(ClimateMap.HVAC_ON, on);
                values.put(ClimateMap.DRIVER_ON, on);
                values.put(ClimateMap.DRIVER_ZONE_ON, on);
            }
            values.put(ClimateMap.FAN_ON, blowing);
            values.put(ClimateMap.FAN_LEVEL, (long)w[2]);
            if (valid(w[AaClimateMap.DRIVER_ONLY], 1) && (blowing || w[AaClimateMap.DRIVER_ONLY] == 1)) {
                boolean passenger = w[AaClimateMap.DRIVER_ONLY] == 0;
                values.put(ClimateMap.PASSENGER_ON, passenger);
                values.put(ClimateMap.PASSENGER_ZONE_ON, passenger);
            }
        }
        if (w[1] >= 32 && w[1] <= 65) values.put(ClimateMap.DRIVER_TARGET, w[1] / 2.0);
        if (w[8] >= 32 && w[8] <= 65) values.put(ClimateMap.PASSENGER_TARGET, w[8] / 2.0);
        if (valid(w[9], 1)) values.put(ClimateMap.COMPRESSOR, w[9] == 1);
        if (valid(w[AUTO_WORD], 1)) {
            values.put(ClimateMap.AUTO_CLIMATE, w[AUTO_WORD] == 1);
            values.put(ClimateMap.FAN_AUTO, w[AUTO_WORD] == 1);
        }
        if (valid(w[AaClimateMap.FRONT_DEFROST], 1)) {
            values.put(ClimateMap.MAX_DEFROST, w[AaClimateMap.FRONT_DEFROST] == 1);
            values.put(ClimateMap.FRONT_WINDOW_HEATING, (long)w[AaClimateMap.FRONT_DEFROST]);
        }
        if (valid(w[AaClimateMap.REAR_DEFROST], 1))
            values.put(ClimateMap.REAR_WINDOW_HEATING, (long)w[AaClimateMap.REAR_DEFROST]);
        if (valid(w[AaClimateMap.RECIRCULATION], 1))
            values.put(ClimateMap.RECIRCULATION, w[AaClimateMap.RECIRCULATION] == 1);
        if (valid(w[AaClimateMap.SYNC], 1)) values.put(ClimateMap.ZONES_SYNCED, w[AaClimateMap.SYNC] == 1);
        ClimateMap.vents(values, w[AaClimateMap.VENT_MODE]);
        int steps = caps >>> 22;
        for (int i = 0; i < HEAT.length; i++) {
            int max = CpClimateCatalog.levelMaximum(steps, HEAT[i]);
            int level = w[3 + i];
            if (max == 2 && level == 2) continue; // 2단 열선의 DCC4 값은 0/1/3.
            seat(values, HEAT[i], max == 2 && level == 3 ? 2 : level, max);
        }
        for (int i = 0; i < VENT.length; i++)
            seat(values, VENT[i], w[AaClimateMap.DRIVER_VENT + i], CpClimateCatalog.levelMaximum(steps, VENT[i]));
        int steerMax = w[AaClimateMap.STEER_MAX];
        if ((steerMax == 1 || steerMax == 2) && valid(w[AaClimateMap.STEER_HEAT], steerMax))
            values.put(ClimateMap.STEERING_LEVEL, (long)w[AaClimateMap.STEER_HEAT]);
        return values;
    }

    static final class Goal {
        final int op, value;
        Goal(int op, int value) { this.op = op; this.value = value; }
        // 불리언 토글도 전송 시점의 관측값과 목표가 같으면 생략한다.
        int expected(int current) {
            int max = op == AUTO_OP ? 1 : 255;
            if (!valid(current, max) || !valid(value, max) || current == value) return -1;
            return op < AaClimateMap.SET_DRIVER_TEMP ? current : (current << 8) | value;
        }
    }

    private static Goal convert(ClimateMap.Command c, int steps) {
        switch (c.kind) {
            case ClimateMap.VR:
                switch (c.a) {
                    case 5: return new Goal(AaClimateMap.SET_FAN, c.b == 0 ? 0 : c.b - 1);
                    case 6: return new Goal(AaClimateMap.SET_VENT_MODE, c.b);
                    case ClimateMap.VR_AUTO: return new Goal(AUTO_OP, c.b);
                    case 9: return new Goal(11, c.b);
                    case 10: return new Goal(AaClimateMap.FRONT_DEFROST_TOGGLE, c.b);
                    case 11: return new Goal(AaClimateMap.RECIRCULATION_TOGGLE, c.b);
                    case 22: return new Goal(AaClimateMap.SYNC_TOGGLE, c.b == 2 ? 1 : 0);
                    default: return null;
                }
            case ClimateMap.FRONT:
                return c.a == ClimateMap.FRONT_DRIVER_ONLY ? new Goal(AaClimateMap.DRIVER_ONLY_TOGGLE, c.b) : null;
            case ClimateMap.REAR: return new Goal(AaClimateMap.REAR_DEFROST_TOGGLE, c.a);
            case ClimateMap.STEER: return new Goal(AaClimateMap.SET_STEER_HEAT, c.a);
            case ClimateMap.SEAT:
                int i;
                switch (c.a) {
                    case ClimateMap.SET_DRIVER_SEAT: i = 0; break;
                    case ClimateMap.SET_PASSENGER_SEAT: i = 1; break;
                    case ClimateMap.SET_REAR_LEFT_SEAT: i = 2; break;
                    case ClimateMap.SET_REAR_RIGHT_SEAT: i = 3; break;
                    default: return null;
                }
                if (c.c == 0) return new Goal(AaClimateMap.SET_DRIVER_HEAT + i, c.b == 2 ? 0 : c.b - 5);
                if (i >= VENT.length) return null;
                return new Goal(AaClimateMap.SET_DRIVER_VENT + i, c.b == 2 ? 0
                        : c.b == 5 ? CpClimateCatalog.levelMaximum(steps, VENT[i]) : c.b - 2);
            default: return null;
        }
    }

    static boolean driverOnlyOperable(int[] words) {
        int operable = words[AaClimateMap.OPERABLE];
        return AaClimateMap.step(words) == AaClimateMap.ANSWERED && valid(words[AaClimateMap.DRIVER_ONLY], 1)
                && operable >= 0 && (operable & (1 << AaClimateMap.DRIVER_ONLY_TOGGLE)) != 0;
    }

    static List<Goal> goals(Map<Long,Object> written, Map<Long,Object> now, int steps, int[] words) {
        List<Goal> goals = new ArrayList<Goal>();
        // 온도는 DCC4의 half-C를 직접 전달한다. 실제 DATC 단위 환산은 DCore에서 수행한다.
        Map<Long,Object> other = new LinkedHashMap<Long,Object>(written);
        boolean newRange = (words[AaClimateMap.OPERABLE] & AaClimateMap.NEW_TEMP_BIT) != 0;
        for (long iid : new long[] { ClimateMap.DRIVER_TARGET, ClimateMap.PASSENGER_TARGET }) {
            Object target = other.remove(iid);
            if (!(target instanceof Double)) continue;
            double c = ((Double)target).doubleValue();
            if (Double.isNaN(c) || Double.isInfinite(c)) continue;
            long half = Math.round(c * 2);
            int goal = (int)Math.max(newRange ? 33 : 34, Math.min(newRange ? 55 : 64, half));
            goals.add(new Goal(iid == ClimateMap.DRIVER_TARGET ? AaClimateMap.SET_DRIVER_TEMP : AaClimateMap.SET_PASS_TEMP, goal));
        }
        // CarPlay 배치 우선순위, MAX A/C 조합, 좌석 단계 및 앞뒤 송풍 선택(ClimateMap.commands).
        // 조수석 기동에 필요한 파생 송풍은 DCore가 op17의 실제 전원·단독모드 확인 후 처리한다.
        for (ClimateMap.Command command : ClimateMap.commands(other, now, ClimateMap.CELSIUS, newRange, steps, false)) {
            Goal goal = convert(command, steps);
            if (goal != null) goals.add(goal);
        }
        return goals;
    }
}
