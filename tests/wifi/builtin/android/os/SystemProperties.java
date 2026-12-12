package android.os;

import java.util.HashMap;
import java.util.Map;

/** 호스트 시험 전용 속성 저장소(wifi.info.* 주입). */
public final class SystemProperties {
    private static final Map<String, String> VALUES = new HashMap<String, String>();

    private SystemProperties() { }

    public static synchronized String get(String key) {
        String value = VALUES.get(key);
        return value == null ? "" : value;
    }

    public static synchronized String get(String key, String def) {
        String value = VALUES.get(key);
        return value == null || value.length() == 0 ? def : value;
    }

    public static synchronized void set(String key, String value) {
        if (value == null || value.length() == 0) VALUES.remove(key);
        else VALUES.put(key, value);
    }
}
