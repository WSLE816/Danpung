package kr.danpung;

import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.DLanesCodec;

/** 공통 차선 입력을 고정 JNI 워드로 옮긴다. */
final class DanpungPhoneFrame {
    private DanpungPhoneFrame() { }

    static boolean known(int code) {
        return DLanesCodec.known(code);
    }

    static boolean lane(byte[] frame, int lane, int laneCount, int[] arrows, int[] colors,
                        int size, int maneuverHint, boolean legacyNeutral) {
        if (size < 1 || size > 3 || arrows == null || colors == null
                || arrows.length < size || colors.length < size) return false;
        int packed = size | (legacyNeutral ? 0x04000000 : 0);
        for (int i = 0; i < size; i++) {
            if (arrows[i] < 1 || arrows[i] > 8 || colors[i] < 1 || colors[i] > 3) return false;
            packed |= arrows[i] << (4 + 8 * i);
            packed |= colors[i] << (8 + 8 * i);
        }
        return DLanesBridge.encodeLane(frame, lane, laneCount, packed, maneuverHint);
    }
}
