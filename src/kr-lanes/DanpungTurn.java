// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemClock;
import java.lang.reflect.Method;
import java.util.Arrays;
import kr.danpung.dnative.DLanesBridge;

/** GPM hooks and the OEM replay transaction. turn_history.rs selects the turn and
 * pairs distances. Only the four string references remain here. */
public final class DanpungTurn {
    static final int EV_DUMP = 0x21, EV_LANES = 0x22;
    private static final int TURN = 60, DISTANCE = 61, OWNER = 62, RICH = 63,
            RICH_END = 64, COMMIT = 65, REPLAYED = 66, FAILURE = 67,
            RESET = 68, REPORT = 69, HUD = 70, EXIT = 71;
    private static final int[] state = new int[112];
    private static final String[] roads = new String[4];
    private static final ThreadLocal<Boolean> REPLAY = new ThreadLocal<Boolean>();
    private static Method turnM, distM;
    private static int seq;
    private static long statAt;
    static boolean broken, arrivalOnEnd;
    static int emittedEvent = -1, emittedSide, emittedMeters = -1, emittedType, tunnelMeters = -1;
    // A delayed list draw can follow a reroute. Keep its side until the next symbol.
    private static int exitSide;

    private DanpungTurn() { }
    private static long now() { return SystemClock.elapsedRealtime(); }

    private static final class Callback {
        final int[] action;
        final String road;

        Callback(int op, long time, int a, int b, int c, int d, boolean current, String text) {
            synchronized (state) {
                state[0] = a; state[1] = b; state[2] = c; state[3] = d;
                state[4] = current ? 1 : 0;
                state[5] = text != null && text.length() >= 2 && text.charAt(1) == ' ' ? text.charAt(0) : 0;
                if (DanpungAaLink.turn(op, state, time, 0) != 1) {
                    Arrays.fill(state, 0);
                    Arrays.fill(roads, null);
                    action = null;
                    road = null;
                    return;
                }
                if (state[2] > 0) roads[state[2] - 1] = text;
                road = state[11] > 0 ? roads[state[11] - 1] : null;
                // A replay synchronously re-enters both hooks.
                action = Arrays.copyOf(state, 24);
            }
        }

        void transition(long time) {
            int[] v = action;
            if (v[5] != 0) log("flip ts=" + time + " from=" + hex(v[5]) + " to=" + hex(v[1])
                    + " src=" + (char)v[6] + "->" + (char)v[4] + " dnear=" + v[7] + " dfar=" + v[8]);
            if (v[10] == 1) log("arm ts=" + time);
            if (v[10] > 1) log("disarm ts=" + time + " why=" + (v[10] == 2 ? "noflip" : v[10] == 3 ? "starve" : "nofresh"));
        }

        void replay(Object manager) {
            int[] v = action;
            if (v[11] == 0) return;
            try {
                if (turnM == null) {
                    turnM = manager.getClass().getMethod("onNextTurn", String.class, int.class, int.class, int.class, int.class);
                    distM = manager.getClass().getMethod("onNextTurnDistance", int.class, int.class, int.class);
                }
                REPLAY.set(Boolean.TRUE);
                try {
                    turnM.invoke(manager, road, v[13], v[14], v[15], v[16]);
                    if (v[12] != 0) distM.invoke(manager, v[17], v[18], v[19]);
                } finally { REPLAY.set(Boolean.FALSE); }
                synchronized (state) { DanpungAaLink.turn(REPLAYED, state, now(), v[20]); }
                log("replay sig=" + hex(v[20]) + " m=" + v[17]);
            } catch (Throwable e) {
                long t = now();
                int result;
                synchronized (state) { result = DanpungAaLink.turn(FAILURE, state, t, 0); }
                if (result == 1) log("disarm ts=" + t + " why=replay " + e);
            }
        }
    }

    // The monitor only protects local words and the references indexed by
    // them. Never call the receiver, the Guide lock or Binder under it.
    private static void commit(long t, int event, int side, int kind) {
        synchronized (state) {
            state[0] = event;
            state[1] = side;
            DanpungAaLink.turn(COMMIT, state, t, kind);
        }
    }

    public static boolean in(Object mgr, String road, int side, int ev, int ang, int num) {
        if (broken) { DanpungAaLink.turnPassed(mgr, side, ev); return true; }
        try {
            if (Boolean.TRUE.equals(REPLAY.get())) {
                noteEmitted(ev, side, DanpungAaLink.turnType(mgr, ev, side));
                DanpungAaLink.turnPassed(mgr, side, ev);
                commit(now(), ev, side, 2);
                return true;
            }
            long t = now();
            Callback callback = new Callback(TURN, t, ev, side, ang, num,
                    ev < 0x20 && DanpungAaLink.currentMain(mgr, ev, side), road);
            int[] v = callback.action;
            if (v == null) {
                if (ev < 0x20) {
                    noteEmitted(ev, side, DanpungAaLink.turnType(mgr, ev, side));
                    DanpungAaLink.turnPassed(mgr, side, ev);
                }
                return ev != EV_DUMP || DanpungLog.on();
            }
            if (v[0] == 2) return DanpungLog.on();
            if (v[0] == 3) return true;
            callback.transition(t);
            boolean pass = v[0] == 1;
            if (pass) {
                noteEmitted(ev, side, DanpungAaLink.turnType(mgr, ev, side));
                DanpungAaLink.turnPassed(mgr, side, ev);
                commit(t, ev, side, 1);
            } else callback.replay(mgr);
            log("turn ts=" + t + " seq=" + (++seq) + " b=" + (char)v[3] + " src=" + (char)v[4] + " ev=" + ev + " side=" + side
                    + " ang=" + ang + " num=" + num + " act=" + (pass ? "pass" : "drop")
                    + " arm=" + v[9] + " sig=" + hex(v[1]));
            return pass;
        } catch (Throwable e) {
            fail(e);
            DanpungAaLink.turnPassed(mgr, side, ev);
            return true;
        }
    }

    public static boolean dist(Object mgr, int meters, int b, int unit) {
        if (broken) return true;
        try {
            long t = now();
            if (Boolean.TRUE.equals(REPLAY.get())) {
                commit(t, 0, 0, 0);
                DanpungAaLink.distancePassed(mgr, meters);
                return true;
            }
            Callback callback = new Callback(DISTANCE, t, meters, b, unit, 0, DanpungAaLink.currentDistance(mgr), null);
            int[] v = callback.action;
            if (v == null) {
                DanpungAaLink.distancePassed(mgr, meters);
                return true;
            }
            callback.transition(t);
            boolean pass = v[0] == 1;
            if (pass) {
                commit(t, 0, 0, 0);
                DanpungAaLink.distancePassed(mgr, meters);
            } else callback.replay(mgr);
            String how = v[21] == 1 ? "pair" : v[21] == 2 ? "pair-new" : v[21] == 3 ? "cont" : "none";
            log("dist ts=" + t + " seq=" + (++seq) + " b=" + (char)v[3] + " src=" + (char)v[4] + " m=" + meters + " unit=" + unit
                    + " sig=" + (v[1] == 0 ? "-" : hex(v[1])) + " act=" + (pass ? "pass" : "drop")
                    + " attr=" + how + " d=" + (v[21] == 3 ? String.valueOf(v[22]) : "-"));
            return pass;
        } catch (Throwable e) {
            fail(e);
            return true;
        }
    }

    static int[] owner() {
        if (broken) return null;
        synchronized (state) {
            return DanpungAaLink.turn(OWNER, state, now(), 0) == 1 ? Arrays.copyOf(state, 3) : null;
        }
    }

    static void richEnd() {
        synchronized (state) { DanpungAaLink.turn(RICH_END, state, now(), 0); }
    }

    static boolean richDistance(int event, int side) {
        synchronized (state) {
            state[0] = event;
            state[1] = side;
            state[2] = emittedEvent;
            state[3] = emittedSide;
            return DanpungAaLink.turn(RICH, state, now(), 0) == 1;
        }
    }

    static void noteEmitted(int event, int side, int type) {
        synchronized (DanpungLane.class) {
            if (event != emittedEvent || side != emittedSide) emittedMeters = -1;
            emittedEvent = event;
            emittedSide = side;
            emittedType = type;
            exitSide = DLanesBridge.guidance(EXIT, new int[]{event, type, 0}, 0, 0) == 1 ? side : 0;
        }
    }

    public static int hudIcon(int icon, int event, int side, int angle) {
        int[] v = {icon, event, side, angle, exitSide};
        if (DLanesBridge.guidance(HUD, v, 0, 0) != 1) return icon;
        return v[0] != v[1] && DanpungProjectionNight.registeredAx1() ? v[1] : v[0];
    }

    /** Integrated PR #75 main TBT format. Unknown semantics keep the OEM arguments. */
    public static int[] standard(int icon, float direction, float distance, int unit) {
        try {
            int visible = tunnelMeters;
            tunnelMeters = -1;
            if (broken || emittedEvent < 0) return null;
            if (!(distance >= 0f)) {
                int[] v = {emittedEvent, emittedType, icon};
                return DLanesBridge.guidance(EXIT, v, 0, 0) == 1
                        ? new int[]{v[2], (int)direction, 0xfe, 65535} : null;
            }
            return DanpungStandard.formatHeld(emittedEvent, emittedSide, icon, (int)direction,
                    visible > 0 ? visible : emittedMeters, emittedType);
        } catch (Throwable unavailable) { return null; }
    }

    static void reset(String why) {
        long t = now();
        int result;
        synchronized (state) {
            result = DanpungAaLink.turn(RESET, state, t, 0);
            if (result < 0) Arrays.fill(state, 0);
            Arrays.fill(roads, null);
        }
        if (result == 1) log("disarm ts=" + t + " why=" + why);
        emittedEvent = -1;
        emittedSide = 0;
        emittedMeters = -1;
        emittedType = 0;
        arrivalOnEnd = false;
        DanpungStandard.releaseHold();
    }

    static void resetForTest() {
        broken = false;
        exitSide = 0;
        reset("test");
        synchronized (state) { Arrays.fill(state, 0); }
        seq = 0; statAt = 0;
        turnM = null; distM = null;
    }

    private static void fail(Throwable e) {
        broken = true;
        synchronized (state) { DanpungAaLink.turn(FAILURE, state, now(), 0); }
        DanpungLane.note("aa", "turn split disabled: " + e);
    }

    private static String hex(int v) {
        String s = Integer.toHexString(v);
        while (s.length() < 8) s = "0" + s;
        return s;
    }

    private static void log(String line) {
        if (!DanpungLog.on()) return;
        DanpungLane.note("aa", line);
        long t = now();
        if (statAt == 0) statAt = t;
        if (t - statAt < 60000L) return;
        int[] v;
        synchronized (state) {
            if (DanpungAaLink.turn(REPORT, state, t, 0) != 1) return;
            v = Arrays.copyOf(state, 10);
        }
        long armed = ((long)v[9] << 32) | (v[8] & 0xffffffffL);
        DanpungLane.note("aa", "turnstat n_N=" + v[0] + " n_L=" + v[1] + " flips=" + v[2] + " armed_s=" + armed / 1000L
                + " drops=" + v[3] + " replays=" + v[4] + " attr_pair=" + v[5] + " attr_cont=" + v[6]
                + " attr_none=" + v[7]);
        statAt = t;
    }
}
