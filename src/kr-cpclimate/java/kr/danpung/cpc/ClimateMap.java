// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/ClimateMap.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CarPlay 공조 속성 번호와, 휴대전화가 쓴 값을 차량 명령 단위로 옮기는 변환. 차량 판독과 명령 실행은 DCore가 소유하며
 * DCoreCpMap이 이 명령을 DCC4 목표로 바꾼다. 좌석 열선의 지원 단계는 좌석 사양을 따른다.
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

    /** True only when the car's temperature unit is explicitly known (1 = °C, 2 = °F). */
    static boolean knownUnit(int unit) {
        return unit == CELSIUS || unit == FAHRENHEIT_UNIT;
    }

    /** the car's vent mode as CarPlay's two vents; under AUTO they follow it */
    static void vents(Map<Long, Object> v, int mode) {
        boolean upper, lower;
        switch (mode) {
            case 0:
                v.put(UPPER_AUTO, true);
                v.put(LOWER_AUTO, true);
                return;
            case 1: upper = true; lower = false; break;
            case 2: upper = true; lower = true; break;
            case 3:
            case 4: upper = false; lower = true; break;
            case 10: upper = false; lower = false; break;
            default: return;
        }
        v.put(UPPER_ON, upper);
        v.put(LOWER_ON, lower);
        v.put(UPPER_AUTO, false);
        v.put(LOWER_AUTO, false);
    }

    static boolean seatSwitch(long iid) {
        return iid==DRIVER_SEAT_ON || iid==PASSENGER_SEAT_ON || iid==REAR_LEFT_LEVEL+1 ||
                iid==REAR_RIGHT_LEVEL+1 || iid==DRIVER_VENT_LEVEL+1 || iid==PASSENGER_VENT_LEVEL+1;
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

    /**
     * The commands for what the phone wrote (iid -> value), given the values after the write
     * (now), in the car's temperature unit (unit: 1 °C, 2 °F, anything else unknown -> temperature writes withheld).
     * Rear and front window heating, MAX A/C off and anything else the car has no command
     * for are left out: the reader puts the car's own state back on the phone.
     */
    static boolean hasExplicitPowerOrFan(Map<Long, Object> written) {
        return (written.get(HVAC_ON) instanceof Boolean)
                || (written.get(DRIVER_ZONE_ON) instanceof Boolean)
                || (written.get(FAN_ON) instanceof Boolean)
                || (written.get(FAN_LEVEL) instanceof Long)
                || Boolean.TRUE.equals(written.get(MAX_AC));
    }

    static boolean hasExplicitOff(Map<Long, Object> written) {
        if (Boolean.FALSE.equals(written.get(HVAC_ON))
                || Boolean.FALSE.equals(written.get(DRIVER_ZONE_ON))
                || Boolean.FALSE.equals(written.get(FAN_ON))) {
            return true;
        }
        Object fanLevel = written.get(FAN_LEVEL);
        return fanLevel instanceof Long && ((Long) fanLevel).longValue() <= 0L;
    }

    static boolean hasExplicitPassengerOff(Map<Long, Object> written) {
        return Boolean.FALSE.equals(written.get(PASSENGER_ON))
                || Boolean.FALSE.equals(written.get(PASSENGER_ZONE_ON));
    }

    static List<Command> commands(Map<Long, Object> written, Map<Long, Object> now, int unit,
                                  boolean newTempRange, int steps, boolean driverOnlyDetected) {
        List<Command> out = new ArrayList<Command>();
        boolean vents = false;
        boolean suppressDerivedFan = hasExplicitPowerOrFan(written);
        boolean explicitOff = hasExplicitOff(written);
        boolean explicitPassengerOff = hasExplicitPassengerOff(written);
        boolean emittedOff = false;
        boolean emittedDerivedFan = false;
        boolean emittedPassenger = false;
        for (Map.Entry<Long, Object> e : written.entrySet()) {
            long iid = e.getKey();
            Object v = e.getValue();
            if ((iid == HVAC_ON || iid == DRIVER_ZONE_ON) && v instanceof Boolean) {
                if (explicitOff) {
                    if (!emittedOff) {
                        out.add(fan(0));
                        emittedOff = true;
                    }
                    continue;
                }
                // the driver's seat power is the whole system's: the car can't run the passenger zone alone
                out.add(fan((Boolean) v ? Math.max(1, number(now.get(FAN_LEVEL), 1)) : 0));
            } else if (iid == FAN_ON && v instanceof Boolean) {
                if (explicitOff) {
                    if (!emittedOff) {
                        out.add(fan(0));
                        emittedOff = true;
                    }
                    continue;
                }
                out.add(fan((Boolean) v ? Math.max(1, number(now.get(FAN_LEVEL), 1)) : 0));
            } else if (iid == FAN_LEVEL && v instanceof Long) {
                if (explicitOff) {
                    if (!emittedOff) {
                        out.add(fan(0));
                        emittedOff = true;
                    }
                    continue;
                }
                out.add(fan((Long) v));
            } else if ((iid == AUTO_CLIMATE || iid == FAN_AUTO) && v instanceof Boolean) {
                out.add(new Command(VR, VR_AUTO, (Boolean) v ? 1 : 0, 0));
            } else if (iid == COMPRESSOR && v instanceof Boolean) {
                out.add(new Command(VR, 9, (Boolean) v ? 1 : 0, 0));
            } else if (iid == MAX_DEFROST && v instanceof Boolean) {
                out.add(new Command(VR, 10, (Boolean) v ? 1 : 0, 0));
            } else if (iid == FRONT_WINDOW_HEATING && v instanceof Long) {
                // no heated windshield on this car: the front window button is its front defrost
                out.add(new Command(VR, 10, (Long) v > 0 ? 1 : 0, 0));
            } else if (iid == REAR_WINDOW_HEATING && v instanceof Long) {
                out.add(new Command(REAR, (Long) v > 0 ? 1 : 0, 0, 0));
            } else if (iid == RECIRCULATION && v instanceof Boolean) {
                // Stock automotive.odex DATCFlag$DATCConstants: INTAKE_REC_ON=1, INTAKE_REC_OFF=0 (AUTO_FRESH=2 is a USM flag);
                // DATCService forwards set1 directly to HU_DATC_IntakeSet and stock HKMC_VoiceHandler sends setVRClimateStatus(11, 0, -1).
                out.add(new Command(VR, 11, (Boolean) v ? 1 : 0, 0));
            } else if ((iid == PASSENGER_ON || iid == PASSENGER_ZONE_ON) && v instanceof Boolean) {
                // Explicit HVAC/fan OFF in the same batch takes absolute priority over passenger-zone writes.
                if (explicitOff || emittedPassenger) continue;
                emittedPassenger = true;
                if (explicitPassengerOff) {
                    out.add(new Command(FRONT, FRONT_DRIVER_ONLY, 1, 0));
                    continue;
                }
                // the passenger zone off is the car's Driver Only; turning it on while the system is confirmed off
                // starts the system first only when no explicit power/fan command is present in the batch.
                if ((Boolean) v && driverOnlyDetected && !suppressDerivedFan && !emittedDerivedFan
                        && Boolean.FALSE.equals(now.get(HVAC_ON))
                        && Boolean.FALSE.equals(now.get(DRIVER_ZONE_ON))) {
                    out.add(fan(Math.max(1, number(now.get(FAN_LEVEL), 1))));
                    emittedDerivedFan = true;
                }
                out.add(new Command(FRONT, FRONT_DRIVER_ONLY, (Boolean) v ? 0 : 1, 0));
            } else if (iid == ZONES_SYNCED && v instanceof Boolean) {
                out.add(new Command(VR, 22, (Boolean) v ? 2 : 1, 0));
            } else if (iid == MAX_AC && Boolean.TRUE.equals(v)) {
                if (explicitOff) {
                    if (!emittedOff) {
                        out.add(fan(0));
                        emittedOff = true;
                    }
                    continue;
                }
                // the car has no MAX A/C command: A/C, recirculation and the top fan step, as LIVI's rule does
                out.add(new Command(VR, 9, 1, 0));
                out.add(new Command(VR, 11, 1, 0));
                out.add(fan(8));
            } else if ((iid == DRIVER_TARGET || iid == PASSENGER_TARGET) && v instanceof Double) {
                Command tempCmd = tempCommand(iid, ((Double) v).doubleValue(), unit, newTempRange);
                if (tempCmd != null) out.add(tempCmd);
            } else if (iid == UPPER_ON || iid == LOWER_ON) {
                vents = true;
            } else if (iid==STEERING_LEVEL && v instanceof Long && (Long)v>=0 &&
                    (Long)v<=CpClimateCatalog.levelMaximum(steps,iid)) {
                out.add(new Command(STEER,((Long)v).intValue(),0,0));
            }
        }
        for (int i=0;i<4;i++) {
            long heat=i==0?DRIVER_SEAT_LEVEL:i==1?PASSENGER_SEAT_LEVEL:i==2?REAR_LEFT_LEVEL:REAR_RIGHT_LEVEL;
            long cool=i==0?DRIVER_VENT_LEVEL:PASSENGER_VENT_LEVEL;
            int code=i==0?SET_DRIVER_SEAT:i==1?SET_PASSENGER_SEAT:i==2?SET_REAR_LEFT_SEAT:SET_REAR_RIGHT_SEAT;
            int h=seatGoal(written,now,heat,steps), v=i<2 ? seatGoal(written,now,cool,steps) : -1;
            if (h<0 && v<0 || h>0 && v>0) continue;
            if (v>0 || (h<0 && v==0)) {
                Command fan=seatVent(code,v,CpClimateCatalog.levelMaximum(steps,cool)==3);
                if(fan!=null) out.add(new Command(SEAT,code,fan.b,1));
            } else if(h>=0) {
                int raw=h==0?2:h==2 && CpClimateCatalog.levelMaximum(steps,heat)==2?8:h+5;
                out.add(new Command(SEAT,code,raw,0));
            }
        }
        if (vents) {
            boolean upper = Boolean.TRUE.equals(now.get(UPPER_ON)), lower = Boolean.TRUE.equals(now.get(LOWER_ON));
            if (upper || lower) out.add(new Command(VR, 6, upper && lower ? 2 : upper ? 1 : 3, 0));
        }
        return out;
    }

    static final long MAX_AC = 516;

    private static int seatGoal(Map<Long,Object> written, Map<Long,Object> now,long iid,int steps) {
        Object on=written.get(iid+1),level=written.get(iid);
        if (Boolean.FALSE.equals(on)) return 0;
        if (level==null && Boolean.TRUE.equals(on)) level=Long.valueOf(Math.max(1,number(now.get(iid),1)));
        if (!(level instanceof Long)) return -1;
        long goal=(Long)level;
        return goal>=0 && goal<=CpClimateCatalog.levelMaximum(steps,iid) ? (int)goal : -1;
    }

    /** Converts one raw CarPlay temperature target (°C) using the live DATC unit and newTempRange flag. */
    static Command tempCommand(long iid, double targetC, int unit, boolean newTempRange) {
        if (!knownUnit(unit) || Double.isNaN(targetC) || Double.isInfinite(targetC)) return null;
        boolean celsius = unit == CELSIUS;
        if (iid == DRIVER_TARGET) {
            return celsius ? new Command(FRONT, FRONT_DRIVER_C, celsiusRaw(targetC, newTempRange), 0)
                    : new Command(VR, 2, toFahrenheit(targetC), FAHRENHEIT);
        }
        if (iid == PASSENGER_TARGET) {
            return celsius ? new Command(FRONT, FRONT_PASSENGER_C, celsiusRaw(targetC, newTempRange), 0)
                    : new Command(FRONT, FRONT_PASSENGER_F, toFahrenheit(targetC) - 56, 0);
        }
        return null;
    }

    /** the panel's fan step 1-8 as the raw blower value (step + 1); 0 turns the climate off */
    static Command fan(long step) {
        long s = Math.max(0, Math.min(8, step));
        return new Command(VR, 5, s == 0 ? 0 : (int) s + 1, 0);
    }

    /** seat ventilation level 0-3 (3-step) or 0-2 (2-step) as USMService's state: 2 off, 3 low, 4 mid (3-step), 5 high */
    static Command seatVent(int code, int level, boolean threeStep) {
        int raw = level == 0 ? 2 : level == 1 ? 3 : level == 2 ? (threeStep ? 4 : 5) : (threeStep && level == 3 ? 5 : -1);
        return raw < 0 ? null : new Command(SEAT, code, raw, 0);
    }

    /** a CarPlay °C setpoint as the car's whole °F, inside its 62-90 range */
    static int toFahrenheit(double c) {
        return (int) Math.max(MIN_F, Math.min(MAX_F, Math.round(c * 1.8 + 32)));
    }

    /** a CarPlay °C setpoint as DATCService's raw °C ((°C - 14) * 2), 16.5-27.5 °C (newRange) or 17-32 °C */
    static int celsiusRaw(double c, boolean newRange) {
        long half = Math.round(c * 2);
        if (newRange) {
            // the stock seek bar (TemperatureSeekBar.F): LO 0x01, HI 0xfe, 17.0 .. 27.0 C as 6 .. 26
            if (half <= 33) return 0x01;
            if (half >= 55) return 0xfe;
            return (int) Math.max(6, Math.min(26, half - 28));
        }
        return (int) Math.max(6, Math.min(36, half - 28));
    }

    static long number(Object v, long otherwise) {
        return v instanceof Long ? (Long) v : otherwise;
    }
}
