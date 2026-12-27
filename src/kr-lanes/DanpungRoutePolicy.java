// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.DAaBridge;

import android.os.SystemProperties;

/**
 * The complete immutable display policy is a single KitKat property, published by
 * DCore after validation. No filesystem or TOML access in the callback path.
 * Reading a missing, truncated or future schema always means unfiltered guidance.
 */
final class DanpungRoutePolicy {
    static final String KEY = "sys.danpung.nav";
    static final int ORIGINAL = 0, BOUNDED = 1, UNTIL_PASSED = 2;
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
            int[] data = DLanesBridge.property(value, 0);
            int status = parse(data);
            policy = status == 1 ? new DanpungRoutePolicy(value.substring(2, 18), data) : OFF;
            // A callback can precede the first receiver bind. Do not cache
            // an unavailable native policy across that transition.
            last = status < 0 ? "" : value;
        }
        return policy;
    }

    private static int parse(int[] data) {
        return data == null || data.length == 0 ? 0 : DAaBridge.projection(50, data, null, 0, 0);
    }

    static DanpungRoutePolicy decode(String value) {
        int[] data = DLanesBridge.property(value, 0);
        return parse(data) == 1
                ? new DanpungRoutePolicy(value.substring(2, 18), data) : OFF;
    }
}
