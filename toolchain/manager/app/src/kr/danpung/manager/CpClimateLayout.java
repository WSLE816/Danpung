package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

/** Version 1 layout persisted by control.sh. Each bit selects a CAF service or characteristic family. */
final class CpClimateLayout {
    static final String[] LABELS = {
            "A/C", "최대 A/C", "최대 성에 제거", "운전석 온도", "동승석 온도", "운전석 구역 전원",
            "동승석 구역 전원", "풍량", "내기 순환", "자동 공조", "좌우 온도 연동", "앞유리 성에 제거",
            "뒷유리 열선", "상체 송풍", "하체 송풍", "운전석 시트 열선", "동승석 시트 열선",
            "핸들 열선", "뒷좌석 왼쪽 열선", "뒷좌석 오른쪽 열선", "운전석 시트 통풍", "동승석 시트 통풍"
    };
    static final int DEFAULT = 131071;
    static final int FULL = (1 << LABELS.length) - 1;
    static final int RECOMMENDED = FULL & ~((1 << 5) | (1 << 6));
    static final int EQUIPMENT = (1 << 4) | (1 << 6) | (1 << 10) | (1 << 12) | (1 << 15) | (1 << 16)
            | (1 << 17) | (1 << 18) | (1 << 19) | (1 << 20) | (1 << 21);

    private CpClimateLayout() {}

    static int parse(String wire) {
        if (wire == null || !wire.startsWith("v1:")) return -1;
        return decimal(wire.substring(3));
    }

    static int decimal(String value) {
        if (value == null || value.length() < 1 || value.length() > 7
                || (value.length() > 1 && value.charAt(0) == '0')) return -1;
        int mask = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return -1;
            mask = mask * 10 + c - '0';
        }
        return mask <= FULL ? mask : -1;
    }

    static String wire(int mask) {
        if (mask < 0 || mask > FULL) throw new IllegalArgumentException(t("공조 요소 범위", "Climate control range"));
        return "v1:" + mask;
    }

    static int group(int index) {
        switch (index) {
            case 3: case 5: case 15: case 17: case 20: return 1;
            case 4: case 6: case 16: case 21: return 2;
            case 18: case 19: return 3;
            default: return 0;
        }
    }

    static int detectedIn(int mask, int detected) {
        if (detected < 0) return 0;
        return mask & EQUIPMENT & detected;
    }

    static int undetectedIn(int mask, int detected) {
        int equip = mask & EQUIPMENT;
        if (detected < 0) return equip;
        return equip & ~detected;
    }

    /** Never strips undetected items from the user's chosen layout. */
    static int selectedForVehicle(int mask, int detected) {
        return mask & FULL;
    }
}
