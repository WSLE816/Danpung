package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

public final class DanpungLog {
    static final String KEY = "persist.danpung.log";
    static final String ALIAS = "persist.danpung.lane.log";
    static final long CACHE_MS = 2000L;
    private static long at;
    private static boolean cached;
    private static boolean valid;
    private static volatile int generation;

    private DanpungLog() {
    }

    /** True when Danpung diagnostics are on. Any error: false. Each off to on change is a new generation. */
    public static boolean on() {
        try {
            long now = SystemClock.elapsedRealtime();
            if (!valid || now < at || now - at >= CACHE_MS) {
                int value = SystemProperties.getInt(KEY, -1);
                if (value < 0) {
                    value = SystemProperties.getInt(ALIAS, 0);
                }
                boolean next = value == 1;
                if (next && !cached) {
                    generation++;
                }
                cached = next;
                at = now;
                valid = true;
            }
            return cached;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Count of off to on changes seen by {@link #on()}; DanpungLane drops its change-only log state on a new value. */
    static int generation() {
        return generation;
    }

    /** Test hook: forget the cached value. */
    static void reset() {
        valid = false;
    }

    /** logcat info line, only when logging is on. */
    public static void i(String tag, String message) {
        try {
            if (on()) {
                Log.i(tag, message);
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }
}
