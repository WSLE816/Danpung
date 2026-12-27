// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

/** Each GPM or Navi handover owns one native arrival record under its existing monitor. */
class DanpungApproach {
    static final long SHOW_MS = 3000, LIMIT_MS = 15000, LATE_MS = 1500;
    private static final int START = 40, APPROACH = 42, NEXT = 43, MAIN = 44, STOCK = 45,
            DELAY = 47, SCHEDULE = 48;
    private final int[] state = new int[34];
    final long requested;
    final int meters, display, initialSpeed;
    private final String source;
    long shown = -1;
    boolean painted;

    DanpungApproach(String source, long at, int target, int step, int speed) {
        this.source = source;
        requested = at;
        meters = state[12] = target;
        display = state[13] = step;
        initialSpeed = state[14] = speed;
        state[15] = DanpungStandard.rounding() ? 1 : 0;
        DLanesBridge.guidance(START, state, at, 0);
    }

    final boolean acceptStock(long now, long stockAt, int icon) {
        state[5] = icon;
        return DLanesBridge.guidance(STOCK, state, now, stockAt) == 1;
    }

    final int schedule(long now, boolean projecting) {
        state[5] = painted ? 1 : 0;
        return DLanesBridge.guidance(SCHEDULE, state, now, projecting ? 1 : 0);
    }

    final int shownDelay(long now) {
        return DLanesBridge.guidance(DELAY, state, now, shown);
    }

    final int nextDistance(long now) {
        return Math.max(0, DLanesBridge.guidance(NEXT, state, now, 0)) - 1;
    }

    final int mainDistance(int raw) { return DLanesBridge.guidance(MAIN, state, 0, raw); }

    final boolean approaching(long now) {
        return DLanesBridge.guidance(APPROACH, state, now, 0) == 1;
    }

    final boolean advance(long now) {
        state[5] = painted ? 1 : 0;
        int done = DanpungStandard.advanceArrival(state, now, meters != 0);
        if (state[11] != 0 && DanpungLog.developer())
            DanpungLane.note(source, "arrival v=1 kmh=" + observedSpeed() + " elapsed=" + (now - requested)
                    + " travelled=" + travelled() + " target=" + meters);
        return done == 1;
    }

    final int travelled() { return state[6]; }
    final int observedSpeed() { return state[7]; }
    final int stoppedMs() { return state[8]; }
    final int parked() { return state[9]; }
    final int pauseMs() { return state[10]; }

    final boolean hudDistance(Object cluster, int raw) {
        try {
            Class<?> n = Integer.TYPE;
            cluster.getClass().getMethod("updateTBTSubInfo2C", n, n, n, n, n, n, n, n, n)
                    .invoke(cluster, 0, 0, raw, 0, 0, 0, 0, 0, 0);
            return true;
        } catch (Throwable unavailable) { return false; }
    }

}
