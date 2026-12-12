// SPDX-License-Identifier: GPL-3.0-or-later

// android.jar). Unset keys read as "", as on the unit. Only the host tests compile it; the product never ships it.
package android.os;

import java.util.HashMap;
import java.util.Map;

public class SystemProperties {
    public static final Map<String, String> VALUES = new HashMap<String, String>();

    public static String get(String key) {
        String v = VALUES.get(key);
        return v == null ? "" : v;
    }
    public static String get(String key, String fallback) {
        String value = get(key);
        return value.length() == 0 ? fallback : value;
    }
    public static int getInt(String key,int fallback) {
        try { return Integer.parseInt(get(key)); } catch (NumberFormatException absent) { return fallback; }
    }
    public static void set(String key, String value) {
        if (value == null || value.length() == 0) VALUES.remove(key);
        else VALUES.put(key, value);
    }
}
