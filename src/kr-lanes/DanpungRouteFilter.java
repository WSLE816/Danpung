// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DAaBridge;

/**
 * Optional display decisions, independent of the wire parser and Android UI.
 * Only AA supplies inputs. The base step/position pair is never rewritten.
 * Call confirm only after the owner actually sent a matching main.
 */
final class DanpungRouteFilter {
    static final int PASS = 0, RISE = 4, KEEP = 6;

    // Operation, sample, flags and policy occupy the first 32 words. DAA owns
    // the opaque tail. Each receiver has its own frame under DanpungLane.class.
    private static final int DECIDE = 1, CONFIRM = 2, PASSED = 3, BRIDGE = 4,
            EXPIRED = 5, CANCEL = 6, RESET = 7, FORGET = 8;
    private final int[] frame = new int[160];
    // Exact keys stay on the JVM. Rust sees only a slot, never text or
    // a lossy hash. Seven retained keys and one input, with zero for absent.
    private final java.nio.IntBuffer[] states = new java.nio.IntBuffer[9];
    int waiting;
    long deadline;
    boolean late;
    private long measured = -1;
    private int meters = -1, type = -1;

    private void put(int index, long value) {
        frame[index] = (int) value;
        frame[index + 1] = (int) (value >>> 32);
    }

    private long get(int index) {
        return ((long) frame[index + 1] << 32) | (frame[index] & 0xffffffffL);
    }

    private int call(int op, DanpungNav.Snapshot s, DanpungRoutePolicy policy, long now, int speed, long generation, int flags) {
        frame[0] = op;
        put(1, now);
        frame[3] = speed;
        put(6, generation);
        int matched = 0;
        if (s != null) {
            matched = s.matchingSlot(states);
            put(4, s.routeEpoch);
            put(8, s.timeForStep(0));
            frame[10] = s.measured() ? 1 : 0;
            frame[11] = s.type(0);
            frame[12] = s.currentDistance;
            frame[13] = matched;
            frame[15] = s.roadCount(0);
            frame[31] = s.rawTotal();
        }
        frame[16] = flags;
        if (policy != null) policy.fill(frame);
        int result;
        try { result = DAaBridge.nativeRouteFilter(frame); }
        catch (LinkageError unavailable) { result = -1; }
        if (result < 0) {
            // Do not retain a wait or an estimated distance on a broken native link.
            java.util.Arrays.fill(frame, 0);
            java.util.Arrays.fill(states, null);
            waiting = PASS;
            deadline = 0;
            late = false;
            measured = meters = type = -1;
            return op == PASSED ? 1 : PASS;
        }
        // Publish a new cursor only for a newly retained exact state.
        if (s != null && matched == 0 && (frame[8] & (1 << frame[9])) != 0)
            states[frame[9]] = s.stateKey();
        waiting = frame[0];
        deadline = get(1);
        late = frame[3] != 0;
        measured = get(4);
        meters = frame[6];
        type = frame[7];
        for (int slot = 1; slot < states.length; ++slot)
            if ((frame[8] & (1 << slot)) == 0) states[slot] = null;
        return result;
    }

    void expired(long step) { call(EXPIRED, null, null, 0, 0, step, 0); }
    void cancel() { call(CANCEL, null, null, 0, 0, 0, 0); }
    void reset() { call(RESET, null, null, 0, 0, 0, 0); }
    void forget() { call(FORGET, null, null, 0, 0, 0, 0); }
    boolean replaces() { return waiting == RISE && late; }
    long distanceAt() { return measured; }
    int distance() { return meters; }
    int maneuver() { return type; }

    boolean confirm(DanpungNav.Snapshot s, DanpungRoutePolicy p, boolean sameStamp) {
        frame[14] = DanpungNav.POSITION;
        return call(CONFIRM, s, p, s.positionAt, DanpungStandard.speedNow(s.positionAt),
                s.stepGeneration, sameStamp ? 16 : 0) != 0;
    }

    int decide(DanpungNav.Snapshot s, int status, long now, int speed, DanpungRoutePolicy p,
            boolean tunnel, boolean shown, boolean matchingRoad, boolean kept, DanpungNav.Snapshot queued) {
        frame[14] = status;
        put(28, queued == null ? 0 : queued.timeForStep(0));
        frame[30] = queued == null ? 0 : queued.type(0);
        return call(DECIDE, s, p, now, speed, s.stepGeneration,
                (tunnel ? 1 : 0) | (shown ? 2 : 0) | (matchingRoad ? 4 : 0) | (kept ? 8 : 0));
    }

    boolean passed(long now, int speed) {
        return call(PASSED, null, null, now, speed, 0, 0) != 0;
    }

    boolean mayBridge(DanpungRoutePolicy p, long now, int speed) {
        return call(BRIDGE, null, p, now, speed, 0, 0) != 0;
    }
}
