// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DAaBridge;

/**
 * Optional display decisions, independent of the wire parser and Android UI.
 * Only AA supplies inputs. The base step/position pair is never rewritten.
 * Call confirm only after the owner actually sent a matching main.
 */
final class DanpungRouteFilter {
    static final int PASS = 0, NAME = 1, LOW = 2, PAIR = 3, RISE = 4, FAR_NAME = 5, KEEP = 6;
    static final int OTHER = 0, TURN = 1, RENAME = 2, DESTINATION = 3;

    static final class Input {
        /** seconds: the time to go to the step, or -1. */
        final long at, epoch, step, seconds;
        final int kind, type, meters, speed;
        /** bare: the step has no road list. */
        final boolean position, bare;
        /** The phone's complete state. Compared only, never logged. */
        final DanpungNav.Snapshot state;

        Input(long now, long route, long generation, int family, int code, int distance, int kmh, boolean sample,
                long time, boolean noRoads, DanpungNav.Snapshot complete) {
            at = now; epoch = route; step = generation; kind = family; type = code;
            meters = distance; speed = kmh; position = sample;
            seconds = time; bare = noRoads; state = complete;
        }
    }

    // Operation, sample, flags and policy occupy the first 32 words. DAA owns
    // the opaque tail. Each receiver has its own frame under DanpungLane.class.
    private static final int DECIDE = 1, CONFIRM = 2, PASSED = 3, BRIDGE = 4,
            EXPIRED = 5, CANCEL = 6, RESET = 7, FORGET = 8;
    private final int[] frame = new int[160];
    private final DanpungNav.Snapshot[] states = new DanpungNav.Snapshot[9];
    int waiting;
    long deadline;
    boolean late;
    private long measured = -1;
    private int meters = -1, type = -1;

    // Match the complete phone state, without sending text or a lossy hash.
    // Seven live slots at most, plus one incoming state. Zero means absent.
    private int intern(DanpungNav.Snapshot state) {
        int free = 0;
        for (int i = 1; i < states.length; ++i) {
            if (states[i] == null) free = i;
            else if (state.sameState(states[i])) return i;
        }
        if (free != 0) states[free] = state;
        return free;
    }

    private void put(int index, long value) {
        frame[index] = (int) value;
        frame[index + 1] = (int) (value >>> 32);
    }

    private long get(int index) {
        return ((long) frame[index + 1] << 32) | (frame[index] & 0xffffffffL);
    }

    private int call(int op, Input i, DanpungRoutePolicy policy, long now, int speed, long generation, int flags) {
        frame[0] = op;
        put(1, now);
        frame[3] = speed;
        put(6, generation);
        if (i != null) {
            put(4, i.epoch);
            put(8, i.seconds);
            frame[10] = i.kind;
            frame[11] = i.type;
            frame[12] = i.meters;
            frame[13] = intern(i.state);
            frame[14] = i.position ? 1 : 0;
            frame[15] = i.bare ? 1 : 0;
        }
        frame[16] = flags;
        if (policy != null) {
            frame[17] = policy.paired ? 1 : 0;
            frame[18] = policy.confirm ? 1 : 0;
            frame[19] = policy.margin;
            frame[20] = policy.base;
            frame[21] = policy.longFrom;
            frame[22] = policy.extra;
            frame[23] = policy.pairMs;
            frame[24] = policy.holdMs;
            frame[25] = policy.gap;
            frame[26] = policy.gapSeconds;
            frame[27] = policy != DanpungRoutePolicy.OFF ? 1 : 0;
        }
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

    boolean confirm(Input i, DanpungRoutePolicy p, int total, boolean sameStamp) {
        frame[31] = total;
        return call(CONFIRM, i, p, i.at, i.speed, i.step, sameStamp ? 16 : 0) != 0;
    }

    int decide(Input i, DanpungRoutePolicy p, boolean tunnel, boolean shown, boolean matchingRoad,
            boolean kept, int total, DanpungNav.Snapshot queued) {
        put(28, queued == null ? 0 : queued.timeForStep(0));
        frame[30] = queued == null ? OTHER : DanpungAaRoute.family(queued.steps.get(0).type());
        frame[31] = total;
        return call(DECIDE, i, p, i.at, i.speed, i.step,
                (tunnel ? 1 : 0) | (shown ? 2 : 0) | (matchingRoad ? 4 : 0) | (kept ? 8 : 0));
    }

    boolean passed(long now, int speed) {
        return call(PASSED, null, null, now, speed, 0, 0) != 0;
    }

    boolean mayBridge(DanpungRoutePolicy p, long now, int speed) {
        return call(BRIDGE, null, p, now, speed, 0, 0) != 0;
    }
}
