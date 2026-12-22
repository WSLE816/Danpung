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
        // A full snapshot contains up to 34 characteristics. Size the map
        // once for the default 0.75 load factor, preserving insertion order.
        Map<Long,Object> values = new LinkedHashMap<Long,Object>(48);
        if (!valid(w[0], 2)) return values;
        int operable = w[AaClimateMap.OPERABLE];
        if (operable >= 0 && (operable & HVAC_KNOWN_BIT) != 0) {
            boolean on = (operable & HVAC_ON_BIT) != 0;
            values.put(ClimateMap.HVAC_ON, on);
            values.put(ClimateMap.DRIVER_ON, on);
            values.put(ClimateMap.DRIVER_ZONE_ON, on);
            if (valid(w[AaClimateMap.DRIVER_ONLY], 1)) {
                boolean passenger = on && w[AaClimateMap.DRIVER_ONLY] == 0;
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
        final long zone;
        final boolean mayStart;
        Goal(int op, int value) { this(op, value, 0, false); }
        Goal(int op, int value, long zone, boolean mayStart) {
            this.op = op;
            this.value = value;
            this.zone = zone;
            this.mayStart = mayStart;
        }
        boolean allowed(int[] words, int caps) {
            if (op == AaClimateMap.SET_DRIVER_TEMP || op == AaClimateMap.SET_PASS_TEMP)
                return canWrite(words, caps, op == AaClimateMap.SET_DRIVER_TEMP
                        ? ClimateMap.DRIVER_TARGET : ClimateMap.PASSENGER_TARGET, value / 2.0);
            if (zone == 0) return true;
            boolean fan = op == AaClimateMap.SET_FAN;
            boolean on = (words[AaClimateMap.OPERABLE] & HVAC_ON_BIT) != 0;
            boolean target = fan ? value > 0 : value == 0;
            if (!canWrite(words, caps, zone, target)) return false;
            if (zone == ClimateMap.DRIVER_ON || zone == ClimateMap.DRIVER_ZONE_ON) return on != target;
            if (fan) return passengerFanNeeded(words);
            // A companion fan request has already run. Do not start a second fan while waiting for ON.
            return on || mayStart;
        }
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

    // A negotiated layout can outlive a fresh equipment probe. Check the selected
    // actuator's own sample. Recheck zone power after a queue delay or BUSY.
    static boolean canWrite(int[] w, int caps, long iid, Object value) {
        if (CpClimateCatalog.temperature(iid)) {
            int profile = CpClimateCatalog.profile(w);
            if (profile == 3 || !CpClimateCatalog.inRange(CpClimateCatalog.range(profile), value)) return false;
            if (iid == ClimateMap.DRIVER_TARGET) return w[1] >= 32 && w[1] <= 65;
            return (caps & (1 << 4)) != 0 && w[8] >= 32 && w[8] <= 65;
        }
        int ops = w[AaClimateMap.OPERABLE];
        if (iid == ClimateMap.ZONES_SYNCED) return value instanceof Boolean && (caps & (1 << 10)) != 0
                && valid(w[AaClimateMap.SYNC], 1) && ops >= 0 && (ops & (1 << AaClimateMap.SYNC_TOGGLE)) != 0;
        boolean passenger = iid == ClimateMap.PASSENGER_ON || iid == ClimateMap.PASSENGER_ZONE_ON;
        if (!passenger && iid != ClimateMap.DRIVER_ON && iid != ClimateMap.DRIVER_ZONE_ON) return true;
        if (!(value instanceof Boolean) || ops < 0 || (ops & HVAC_KNOWN_BIT) == 0
                || (w[7] != 1 && w[7] != 2)) return false;
        boolean fan = valid(w[2], 8) && (ops & (1 << AaClimateMap.POWER_TOGGLE)) != 0;
        if (!passenger) return fan && (caps & (1 << (iid == ClimateMap.DRIVER_ON ? 3 : 5))) != 0;
        int bit = iid == ClimateMap.PASSENGER_ON ? 4 : 6;
        if ((caps & (1 << bit)) == 0 || !valid(w[AaClimateMap.DRIVER_ONLY], 1)) return false;
        if ((ops & HVAC_ON_BIT) != 0) return driverOnlyOperable(w);
        if (Boolean.FALSE.equals(value)) return true; // Already off.
        return fan && w[2] == 0 && (w[AaClimateMap.DRIVER_ONLY] == 1 || driverOnlyOperable(w));
    }

    private static boolean passengerFanNeeded(int[] w) {
        int ops = w[AaClimateMap.OPERABLE];
        return w[AaClimateMap.DRIVER_ONLY] == 0 && w[2] == 0 && driverOnlyOperable(w)
                && (ops & (HVAC_KNOWN_BIT | HVAC_ON_BIT)) == HVAC_KNOWN_BIT
                && (ops & (1 << AaClimateMap.POWER_TOGGLE)) != 0;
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
            int profile = CpClimateCatalog.profile(words);
            if (profile == 3 || !CpClimateCatalog.inRange(CpClimateCatalog.range(profile), target)) continue;
            long half = Math.round(c * 2);
            int goal = (int)Math.max(newRange ? 33 : 34, Math.min(newRange ? 55 : 64, half));
            goals.add(new Goal(iid == ClimateMap.DRIVER_TARGET ? AaClimateMap.SET_DRIVER_TEMP : AaClimateMap.SET_PASS_TEMP, goal));
        }
        // CarPlay 배치 우선순위, MAX A/C 조합, 좌석 단계 및 앞뒤 송풍 선택(ClimateMap.commands).
        // Driver Only=1은 DCore의 op17이 송풍과 해제를 직렬 처리한다.
        // 0이면 이미 해제된 상태라서 확인된 OFF에서만 1단 기동이 필요하다.
        for (ClimateMap.Command command : ClimateMap.commands(other, now, ClimateMap.CELSIUS, newRange, steps, false)) {
            Goal goal = convert(command, steps);
            if (goal == null) continue;
            if (goal.op == AaClimateMap.DRIVER_ONLY_TOGGLE) {
                long source = other.containsKey(ClimateMap.PASSENGER_ON)
                        ? ClimateMap.PASSENGER_ON : ClimateMap.PASSENGER_ZONE_ON;
                boolean mayStart = goal.value == 0 && !ClimateMap.hasExplicitPowerOrFan(other);
                goal = mayStart && passengerFanNeeded(words) ? new Goal(AaClimateMap.SET_FAN, 1, source, true)
                        : new Goal(goal.op, goal.value, source, mayStart);
            } else if (goal.op == AaClimateMap.SET_FAN && !other.containsKey(ClimateMap.FAN_LEVEL)
                    && !other.containsKey(ClimateMap.FAN_ON) && !Boolean.TRUE.equals(other.get(ClimateMap.MAX_AC))
                    && (other.containsKey(ClimateMap.DRIVER_ON) || other.containsKey(ClimateMap.DRIVER_ZONE_ON))) {
                long source = other.containsKey(ClimateMap.DRIVER_ON) ? ClimateMap.DRIVER_ON : ClimateMap.DRIVER_ZONE_ON;
                // Do not reuse a held fan level when the driver only requested power.
                goal = new Goal(goal.op, goal.value == 0 ? 0 : 1, source, false);
            }
            goals.add(goal);
        }
        return goals;
    }
}
