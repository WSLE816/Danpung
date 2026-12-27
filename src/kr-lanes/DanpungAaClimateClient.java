package kr.danpung;

import android.content.Context;
import kr.danpung.dnative.DAaBridge;

/**
 * GPM의 AA 공조 요청. libDAA.so ↔ DCore DCL1(DAaBridge) 단일 경로만 사용한다. 레일이 없거나 닫혔으면
 * 아무것도 보내지 않는다(fail-closed). 요청 번호와 응답 워드는 DCC4 번호 체계(DCL1이 그대로 운반)다.
 */
public final class DanpungAaClimateClient {
    public static final int READ=0, TEMP_DOWN=1, TEMP_UP=2, FAN_DOWN=3, FAN_UP=4;
    public static final int DRIVER_HEAT_NEXT=5, PASSENGER_HEAT_NEXT=6, REAR_LEFT_HEAT_NEXT=7, REAR_RIGHT_HEAT_NEXT=8;
    public static final int PASS_TEMP_DOWN=9, PASS_TEMP_UP=10, AC_TOGGLE=11, AUTO_TOGGLE=12;
    public static final int STATUS=0, TEMP_HALF_C=1, FAN=2, DRIVER_HEAT=3, PASSENGER_HEAT=4;
    public static final int REAR_LEFT_HEAT=5, REAR_RIGHT_HEAT=6, CAN_WRITE=7;
    public static final int PASSENGER_TEMP_HALF_C=8, AC=9, AUTO=10;

    // bits (OPERABLE: bit n set = operation n would be sent for the state just read). DiPO's AaClimateMap carries
    // the same numbers; kr-cpclimate's AaClimateRailTest compiles both sides and compares them.
    public static final int FRONT_DEFROST_TOGGLE=13, RECIRCULATION_TOGGLE=14, VENT_NEXT=15, SYNC_TOGGLE=16;
    public static final int DRIVER_ONLY_TOGGLE=17, REAR_DEFROST_TOGGLE=18, POWER_TOGGLE=19;
    public static final int SET_DRIVER_TEMP=20, SET_PASS_TEMP=21, SET_FAN=22;
    public static final int SET_DRIVER_HEAT=23, SET_PASS_HEAT=24, SET_REAR_LEFT_HEAT=25, SET_REAR_RIGHT_HEAT=26;
    public static final int SET_VENT_MODE=27;
    public static final int SET_DRIVER_VENT=28, SET_PASS_VENT=29, SET_REAR_LEFT_VENT=30, SET_REAR_RIGHT_VENT=31;
    public static final int SET_STEER_HEAT=32, LAST_OP=32;
    public static final int FRONT_DEFROST=11, RECIRCULATION=12, VENT_MODE=13, SYNC=14, DRIVER_ONLY=15, REAR_DEFROST=16;
    public static final int OPERABLE=17;
    public static final int DRIVER_VENT=18, PASSENGER_VENT=19, REAR_LEFT_VENT=20, REAR_RIGHT_VENT=21;
    public static final int AMBIENT_HALF_C=22, SEAT_CAPS=23, STEER_HEAT=24, STEER_MAX=25, REPLY_WORDS=26;
    public static final int AMBIENT_UNKNOWN=-9999;
    public static final int CAPS_VENT_SHIFT=0, CAPS_VENT3_SHIFT=4, CAPS_HEAT_SHIFT=8, CAPS_HEAT3_SHIFT=12;

    public static final long MOVING_OPS=0x1fffffffeL;

    // Why an exchange gave no reply (0 a reply was read). The Car Control endpoint adds its own codes below 10 and above 14.
    // FAIL_CONNECT: the native rail is absent or closed, so nothing was sent. FAIL_PEER and FAIL_MAGIC are no longer
    // produced (no local socket); the numbers stay reserved for the Car Control log.
    public static final int FAIL_NONE=0, FAIL_SETTING=10, FAIL_CONNECT=11, FAIL_PEER=12, FAIL_IO=13, FAIL_MAGIC=14;

    // libDAA 안에서만 쓰는 READ의 expected 값. DCL1로 나가지 않으며, 이전 libDAA는 WHY_REQUEST로 거절한다.
    private static final int WAIT_CHANGE=-2, STOP_WAIT=-3, WAIT_MS=600, WHY_REQUEST=3, WHY_TIMEOUT=5;
    /** waitChange()의 결과: 다시 읽을 때, 아직 변화 없음, 알림 연결 없음, 이 libDAA에는 알림 기능이 없음 */
    static final int CHANGED=1, QUIET=0, NO_LINK=-1, NO_NOTICES=-2;

    private DanpungAaClimateClient() {}

    public static int[] exchange(Context context, int op, int expected) {
        return exchange(context,op,expected,null);
    }

    /** why, when given, has two cells: [0] FAIL_* (0 with a reply), [1] always -1 (no peer check on the native rail). */
    public static int[] exchange(Context context, int op, int expected, int[] why) {
        return exchange(context, op, expected, why, 1200);
    }

    /** Bounded-timeout variant of exchange() (used by DanpungCarControl.start() with 350 ms). */
    public static int[] exchange(Context context, int op, int expected, int[] why, int timeoutMs) {
        if (why!=null) { why[0]=FAIL_IO; why[1]=-1; }
        if (op<READ || op>LAST_OP || (op==AUTO_TOGGLE && expected!=0 && expected!=1) || (op==READ && expected!=-1)) return null;
        if (closed()) {
            if (why!=null) why[0]=FAIL_SETTING;
            return null;
        }
        int[] reply=DAaBridge.tryClimateExchange(op, expected, timeoutMs);
        if (why!=null) why[0]=reply==null ? FAIL_CONNECT : FAIL_NONE;
        return reply;
    }

    // A confirmed MICOM power-off parks the bridge. Do not even open the AA socket or queue a write.
    private static boolean closed() {
        return android.os.SystemProperties.getInt("persist.danpung.aa.climate",0)!=1
                || android.os.SystemProperties.getInt("sys.danpung.accstop",0)==1;
    }

    /**
     * DCore의 변경 알림(SUB/EVT)을 전용 연결에서 최대 0.6초 기다린다. 알림에 실린 값은 쓰지 않는다. 값은 READ로만 읽는다.
     * 알림 연결은 차량 조회를 요청하지 않으므로 1초 READ를 대신할 수 없다.
     */
    static int waitChange() {
        if (closed()) return NO_LINK;
        int[] reply=DAaBridge.tryClimateExchange(READ, WAIT_CHANGE, WAIT_MS);
        if (reply==null) return NO_LINK;
        if (reply[STATUS]!=3) return CHANGED;
        return reply[1]==WHY_TIMEOUT ? QUIET : reply[1]==WHY_REQUEST ? NO_NOTICES : NO_LINK;
    }

    /** 전원이 꺼지는 중에도 닫을 수 있도록 설정과 전원 상태를 보지 않는다. */
    static void stopWaiting() {
        DAaBridge.tryClimateExchange(READ, STOP_WAIT, WAIT_MS);
    }
}
