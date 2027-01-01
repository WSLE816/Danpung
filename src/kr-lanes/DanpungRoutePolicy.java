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
    // A callback can precede the first receiver bind. This marker has no
    // policy. Never cache it across a successful DAA load.
    private static final DanpungRoutePolicy UNBOUND = new DanpungRoutePolicy("", new int[15]);
    static volatile DanpungRoutePolicy OFF = UNBOUND;
    private static String last;
    private static DanpungRoutePolicy policy;

    final String revision;
    final boolean paired, confirm, alternateFork;
    final int pairMs, gap, gapSeconds, minDelta, maxDelta, trace;
    private final int[] filter;

    private DanpungRoutePolicy(String rev, int[] v) {
        revision = rev;
        filter = java.util.Arrays.copyOf(v, 11);
        paired = v[0] == 1; confirm = v[1] == 1;
        pairMs = v[6]; gap = v[8]; gapSeconds = v[9];
        minDelta = v[11]; maxDelta = v[12]; alternateFork = v[13] == 1; trace = v[14];
    }
    void fill(int[] frame) { System.arraycopy(filter, 0, frame, 17, filter.length); }

    static synchronized DanpungRoutePolicy current() {
        String value;
        try { value = SystemProperties.get(KEY, ""); }
        catch (Throwable denied) { value = ""; }
        if (value == null) value = "";
        if (!value.equals(last)) {
            policy = decode(value);
            last = policy == UNBOUND ? null : value;
        }
        return policy;
    }

    static synchronized DanpungRoutePolicy decode(String value) {
        int[] data = DLanesBridge.property(value, 0);
        if (data == null || data.length < 15) data = new int[15];
        int status = DAaBridge.projection(205, data, null, 0, 0);
        if (status < 0) return UNBOUND;
        if (status == 1) return new DanpungRoutePolicy(value.substring(2, 18), data);
        if (OFF == UNBOUND) OFF = new DanpungRoutePolicy("", data);
        return OFF;
    }
}
