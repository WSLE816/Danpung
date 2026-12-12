// SPDX-License-Identifier: GPL-3.0-or-later
// Danpung shared climate adapter. Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

/**
 * DCC4 응답 워드·요청 번호와 사유 표. DCore(dp-climate)가 공조 상태와 명령 변환을 소유하며, DiPO는 DCL1로
 * 받은 워드를 CarPlay 값으로 옮길 때 이 번호만 쓴다(DanpungAaClimateClient와 1:1).
 */
final class AaClimateMap {
    private AaClimateMap() {}
    // Words 11..16: front defrost 0/1, recirculation 1 / fresh air 0, the car's vent mode 0/1/2/3/4/10, SYNC 0/1,
    // driver only 0/1, rear window defrost 0/1; -1 not read. Word OPERABLE has one bit per operation DCore would
    // send for the state just read. The numbers are DanpungAaClimateClient's (lanes DEX); AaClimateRailTest holds
    // the two sides together.
    static final int REPLY_WORDS=26, LAST_OP=32;
    static final int FRONT_DEFROST=11, RECIRCULATION=12, VENT_MODE=13, SYNC=14, DRIVER_ONLY=15, REAR_DEFROST=16, OPERABLE=17;
    static final int DRIVER_VENT=18, PASSENGER_VENT=19, REAR_LEFT_VENT=20, REAR_RIGHT_VENT=21;
    static final int AMBIENT_HALF_C=22, SEAT_CAPS=23, STEER_HEAT=24, STEER_MAX=25;
    static final int AMBIENT_UNKNOWN=-9999;
    static final int FRONT_DEFROST_TOGGLE=13, RECIRCULATION_TOGGLE=14, VENT_NEXT=15, SYNC_TOGGLE=16,
            DRIVER_ONLY_TOGGLE=17, REAR_DEFROST_TOGGLE=18, POWER_TOGGLE=19,
            SET_DRIVER_TEMP=20, SET_PASS_TEMP=21, SET_FAN=22,
            SET_DRIVER_HEAT=23, SET_PASS_HEAT=24, SET_REAR_LEFT_HEAT=25, SET_REAR_RIGHT_HEAT=26,
            SET_VENT_MODE=27,
            SET_DRIVER_VENT=28, SET_PASS_VENT=29, SET_REAR_LEFT_VENT=30, SET_REAR_RIGHT_VENT=31,
            SET_STEER_HEAT=32;
    static final int NEW_TEMP_BIT=1<<30;
    static final int[] FIELD={-1,1,1,2,2,3,4,5,6,8,8,9,10,
            FRONT_DEFROST,RECIRCULATION,VENT_MODE,SYNC,DRIVER_ONLY,REAR_DEFROST,2,1,8,2,
            3,4,5,6,VENT_MODE,
            DRIVER_VENT,PASSENGER_VENT,REAR_LEFT_VENT,REAR_RIGHT_VENT,
            STEER_HEAT};

    static final long MOVING_OPS=0x1fffffffeL;

    // on a status 3 reply, word WHY (the rail hides on status 3 and reads no other word, so the word is free).
    static final int WHY=1;
    static final int ANSWERED=0, WHY_SETTING=1, WHY_PEER=2, WHY_REQUEST=3, WHY_BUSY=4, WHY_TIMEOUT=5,
            WHY_SETTING_LATE=6, WHY_FOREGROUND=7, WHY_EXPIRED=8, WHY_CAR=9, WHY_CAR_THREW=10, WHY_OTHER=11;
    /** the step a result stands for: 0 for a status 0..2 answer, else the reason word (WHY_OTHER when it has none) */
    static int step(int[] result) {
        if (result==null || result.length!=REPLY_WORDS) return WHY_OTHER;
        if (result[0]>=0 && result[0]<=2) return ANSWERED;
        return result[WHY]>=WHY_SETTING && result[WHY]<=WHY_OTHER ? result[WHY] : WHY_OTHER;
    }
}
