// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

/** Each GPM or Navi handover owns one native arrival record under its existing monitor. */
class DanpungApproach {
    static final int SAMPLE = 101, ABANDON = 102, FINAL = 256;
    static final int MAIN = 2, LIST = 4;
    private static final int START = 40, HOLD = 42, PAINT = 43, STOCK = 45,
            PAINTED = 47, TRACE = 48, POLL = 49;
    private final int[] state = new int[40];
    final long requested;
    private final String source;

    DanpungApproach(String source, long at, int target, int step, int speed) {
        this.source = source;
        requested = at;
        state[12] = target;
        state[13] = step;
        state[14] = speed;
        state[15] = DanpungStandard.rounding() ? 1 : 0;
        DLanesBridge.guidance(START, state, at, 0);
    }

    final boolean acceptStock(long now, long stockAt, int icon) {
        state[5] = icon;
        return DLanesBridge.guidance(STOCK, state, now, stockAt) == 1;
    }

    final int poll(long now, boolean stock, boolean projecting, boolean valid) {
        state[5] = (stock ? 2 : 0) | (projecting ? 4 : 0) | (valid ? 8 : 0);
        return DLanesBridge.guidance(POLL, state, now, 0);
    }

    final boolean holding(long now) { return DLanesBridge.guidance(HOLD, state, now, 0) == 1; }
    final int plan(long now, int kind) { return DLanesBridge.guidance(PAINT, state, now, kind); }
    final int raw() { return state[0]; }
    final int distance() { return state[1]; }
    final boolean painted(boolean done) {
        return DLanesBridge.guidance(PAINTED, state, done ? DanpungGuide.now() : 0, done ? 1 : 0) == 1;
    }

    final int advance(long now) {
        int done = DanpungStandard.advanceArrival(state, now, state[12] != 0);
        if (state[11] != 0) trace(now, -1, 0, 0);
        return done < 0 ? 0 : state[0];
    }

    final void trace(long now, int event, int hud, int role) {
        if (!DanpungLog.developer()) return;
        int[] snapshot = java.util.Arrays.copyOf(state, 128);
        snapshot[2] = hud;
        snapshot[3] = role;
        String line = DLanesBridge.line(TRACE, snapshot, now, event);
        if (line != null) DanpungLane.note(source, line);
    }

    // The caller checks the current OEM owner after building the list.
    static boolean writeArrivalList(Object cluster, byte[] frame) {
        if (frame == null) return false;
        try {
            DanpungStandard.writeList(cluster,frame,true);
            return true;
        } catch (Throwable unavailable) { return false; }
    }

    final boolean hudDistance(Object cluster, int raw) {
        try {
            DanpungStandard.hudRange(cluster, 0, 0, raw);
            return true;
        } catch (Throwable unavailable) { return false; }
    }

}
