// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;

/**
 * The complete immutable display policy is a single KitKat property, published by
 * DCore after validation. No filesystem or TOML access in the callback path.
 * Reading a missing, truncated or future schema always means unfiltered guidance.
 */
final class DanpungRoutePolicy {
    static final String KEY = "sys.danpung.nav";
    static final int ORIGINAL = 0, BOUNDED = 1, UNTIL_PASSED = 2;
    private static final int[] MIN = {0,0,0,500,0,100,100,0,1,0,-250,0,0};
    private static final int[] MAX = {1,20,200,5000,300,3000,15000,2,600,1,0,250,1};
    static final DanpungRoutePolicy OFF = new DanpungRoutePolicy("", new int[]{
        0,8,40,1000,100,1500,12000,0,30,0,-120,80,0
    });
    private static String last = "";
    private static DanpungRoutePolicy policy = OFF;

    final String revision;
    final boolean paired, confirm, alternateFork;
    final int margin, base, longFrom, extra, pairMs, holdMs, gap, gapSeconds;
    final int minDelta, maxDelta;

    private DanpungRoutePolicy(String rev, int[] v) {
        revision = rev;
        paired = v[0] == 1;
        margin = v[1]; base = v[2]; longFrom = v[3]; extra = v[4];
        pairMs = v[5]; holdMs = v[6]; gap = v[7]; gapSeconds = v[8]; confirm = v[9] == 1;
        minDelta = v[10]; maxDelta = v[11]; alternateFork = v[12] == 1;
    }

    static synchronized DanpungRoutePolicy current() {
        String value;
        try { value = SystemProperties.get(KEY, ""); }
        catch (Throwable denied) { value = ""; }
        if (!last.equals(value)) {
            policy = decode(value);
            last = value;
        }
        return policy;
    }

    static DanpungRoutePolicy decode(String value) {
        try {
            if (value == null || value.length() > 91 || !value.startsWith("1.") || value.length() <= 19
                    || value.charAt(18) != '.') return OFF;
            for (int i = 2; i < 18; i++) {
                char c = value.charAt(i);
                if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return OFF;
            }
            String[] fields = value.substring(19).split(",", -1);
            if (fields.length != MIN.length) return OFF;
            int[] v = new int[fields.length];
            for (int i = 0; i < v.length; i++) {
                v[i] = Integer.parseInt(fields[i]);
                if (v[i] < MIN[i] || v[i] > MAX[i] || !Integer.toString(v[i]).equals(fields[i])) return OFF;
            }
            if (v[5] > v[6] || v[7] == BOUNDED && v[8] > 60)
                return OFF;
            return new DanpungRoutePolicy(value.substring(2, 18), v);
        } catch (NumberFormatException malformed) { return OFF; }
    }
}
