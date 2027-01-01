// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

/** One confirmed manoeuvre per owner. See d-lanes/src/tunnel.rs for the frame and events. */
final class DanpungTunnelDistance {
    static final int PHONE = 0, DRIVE = 1, STOP = 2, EXIT = 3, REJOIN = 4,
            MISSING = 5, PASSAGE = 6, CLOCK = 7, OUTSIDE = 8, CANCEL = 9;
    static final int ADVANCE_CLOCK = 1, PAINT = 2;

    private static final int START = 0, SAMPLE = 1, EDGE = 2, MODE = 3, FIX = 4, APPROACH = 5, DISPLAY = 6;
    private static final int REASON = 4, EXIT_HIGH = 19;
    private final int[] frame = new int[24];

    // A missed event invalidates this estimate even if the library comes
    // back on the next tick. Only a fresh receipt can start another one.
    private int event(int op, int value, long at, long now) {
        if (op != START && frame[REASON] == CANCEL) return -2;
        int result = DLanesBridge.tunnelMotion(frame, op, value, at, now);
        if (result == -2) frame[REASON] = CANCEL;
        return result;
    }

    void start(int meters, long at) { event(START, meters, at, at); }
    void sample(long at, int kmh) { event(SAMPLE, kmh, at, at); }
    int replay(int op, int[] ring, long start, long now) {
        if (frame[REASON] == CANCEL) return -1;
        System.arraycopy(frame, 0, ring, 32, frame.length);
        if (DLanesBridge.guidance(op, ring, now, start) != 1) {
            frame[REASON] = CANCEL;
            return -1;
        }
        System.arraycopy(ring, 32, frame, 0, frame.length);
        return ring[1];
    }
    void edge(long exit) { event(EDGE, 0, exit, exit); }
    int mode(long now) {
        int mode = event(MODE, 0, now, now);
        return mode < 0 ? CANCEL : mode;
    }
    int fix(int meters, long at, long now) { return Math.max(-1, event(FIX, meters, at, now)); }
    int approach(int target, long at, long now) {
        int mode = event(APPROACH, target, at, now);
        return mode < 0 ? CANCEL : mode;
    }
    int display(int mode, int published, long last, long now) {
        return event(DISPLAY + mode, published, last, now);
    }

    boolean inside() { return frame[EXIT_HIGH] < 0; }
    boolean terminal() { return frame[REASON] >= MISSING; }
    int left() { return frame[0]; }
    int kmh() { return frame[1]; }
    int raw() { return frame[2]; }
    int moved() { return frame[3]; }
}
