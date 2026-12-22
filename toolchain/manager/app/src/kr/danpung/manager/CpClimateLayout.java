package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

/** Saved CAF selections use 22 fixed bits. Smart slots are resolved only for a new session. */
final class CpClimateLayout {
    static final String[] LABELS = {
            "A/C", "최대 A/C", "최대 성에 제거", "운전석 온도", "동승석 온도", "운전석 구역 전원",
            "동승석 구역 전원", "풍량", "내기 순환", "자동 공조", "좌우 온도 연동", "앞유리 성에 제거",
            "뒷유리 열선", "상체 송풍", "하체 송풍", "운전석 시트 열선", "동승석 시트 열선",
            "핸들 열선", "뒷좌석 왼쪽 열선", "뒷좌석 오른쪽 열선", "운전석 시트 통풍", "동승석 시트 통풍",
            "운전석 스마트 시트", "동승석 스마트 시트", "스마트 핸들"
    };
    static final int DEFAULT = 131071;
    static final int FULL = (1 << 22) - 1;
    static final int SMART_DRIVER = 1 << 22, SMART_PASSENGER = 1 << 23, SMART_WHEEL = 1 << 24;
    static final int SMART = SMART_DRIVER | SMART_PASSENGER | SMART_WHEEL;
    private static final int DRIVER = (1 << 15) | (1 << 20);
    private static final int PASSENGER = (1 << 16) | (1 << 21);
    private static final int WHEEL = (1 << 17) | (1 << 1);
    static final int RECOMMENDED = FULL & ~((1 << 5) | (1 << 6));
    static final int EQUIPMENT = (1 << 4) | (1 << 6) | (1 << 10) | (1 << 12) | (1 << 15) | (1 << 16)
            | (1 << 17) | (1 << 18) | (1 << 19) | (1 << 20) | (1 << 21);

    private CpClimateLayout() {}

    private static boolean compatible(int mask) {
        return mask >= 0 && mask <= (FULL | SMART)
                && ((mask & SMART_DRIVER) == 0 || (mask & DRIVER) == 0)
                && ((mask & SMART_PASSENGER) == 0 || (mask & PASSENGER) == 0)
                && ((mask & SMART_WHEEL) == 0 || (mask & WHEEL) == 0);
    }

    static int parse(String wire) {
        if (wire == null) return -1;
        if (wire.startsWith("v1:")) return decimal(wire.substring(3));
        if (!wire.startsWith("v2:")) return -1;
        int mask = decimal(wire.substring(3), FULL | SMART);
        return compatible(mask) && (mask & SMART) != 0 ? mask : -1;
    }

    // Hardware capability words retain their original width.
    static int decimal(String value) {
        return decimal(value, FULL);
    }

    private static int decimal(String value, int max) {
        if (value == null || value.length() < 1 || value.length() > 8
                || (value.length() > 1 && value.charAt(0) == '0')) return -1;
        int mask = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return -1;
            mask = mask * 10 + c - '0';
        }
        return mask <= max ? mask : -1;
    }

    static String wire(int mask) {
        if (!compatible(mask)) throw new IllegalArgumentException(t("공조 요소 범위", "Climate control range"));
        return ((mask & SMART) == 0 ? "v1:" : "v2:") + mask;
    }

    static int toggle(int draft, int bit) {
        if ((draft & bit) != 0) return draft & ~bit;
        if ((bit & DRIVER) != 0) draft &= ~SMART_DRIVER;
        if ((bit & PASSENGER) != 0) draft &= ~SMART_PASSENGER;
        if ((bit & WHEEL) != 0) draft &= ~SMART_WHEEL;
        if (bit == SMART_DRIVER) draft &= ~DRIVER;
        if (bit == SMART_PASSENGER) draft &= ~PASSENGER;
        if (bit == SMART_WHEEL) draft &= ~WHEEL;
        return draft | bit;
    }

    static int group(int index) {
        switch (index) {
            case 3: case 5: case 15: case 17: case 20: case 22: case 24: return 1;
            case 4: case 6: case 16: case 21: case 23: return 2;
            case 18: case 19: return 3;
            default: return 0;
        }
    }

    /** Shared style order with AA. The iPhone selects positions in each group. */
    static int suggested(int style, int detected) {
        int equipment = Math.max(0, detected) & EQUIPMENT;
        int passenger = (1 << 4) | (1 << 10) | (1 << 16) | (1 << 21);
        int rear = (1 << 18) | (1 << 19);
        int driver = (1 << 15) | (1 << 17) | (1 << 20);
        int base = (1 << 3) | (1 << 7) | (1 << 8) | (1 << 9) | 1;
        if (style == 0) return base | (1 << 11) | (equipment & driver);
        if (style == 4) return (RECOMMENDED & ~EQUIPMENT) | (equipment & RECOMMENDED);
        equipment &= driver | passenger | (1 << 12) | (style == 2 ? rear : 0);
        base |= (1 << 13) | (1 << 14);
        base |= 1 << 11;
        if (style == 3) {
            if ((equipment & DRIVER) == DRIVER) equipment = toggle(equipment, SMART_DRIVER);
            if ((equipment & PASSENGER) == PASSENGER) equipment = toggle(equipment, SMART_PASSENGER);
            if ((equipment & (1 << 17)) != 0) equipment = toggle(equipment, SMART_WHEEL);
        }
        return base | equipment;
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
        return mask & (FULL | SMART);
    }
}
