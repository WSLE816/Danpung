package kr.danpung;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import kr.danpung.dnative.DLanesBridge;

public final class DanpungJunction {
    static final int NONE = 65535;
    private static final int EV_SEND = 1, EV_CLEAR = 2, EV_SESSION = 3, EV_KEEP = 4, EV_FAIL = 5, EV_NONE = 6;
    private static final int W_MOVED = 1, W_BLANK = 3, W_RESET = 4, W_SESSION = 5, W_DISTANCE = 11;
    static final int W_NOLANES = 12;
    private static final int SIDE_NONE = 0, MODE_NONE = 0;
    // d-lanes cp_exits::junction writes the first ten words of the request.
    private static final int R_A = 0, R_B = 1, R_SIDE = 2, R_MODE = 3, R_EXIT = 4,
            R_NEXT_RIGHT = 6, R_ACTION = 7, R_CLEAR = 8, R_LOG = 9;
    private static final int WAIT = 0, SEND = 1, KEEP = 2, CLEAR = 3;
    private static final int WORDS = 23;

    // ---- DiPO state, leaf lock STATE (never held around a binder call or another lock)
    private static final Object STATE = new Object();
    private static WeakReference<Object> owner, routeRef;
    private static Object component;
    private static boolean fresh = true;
    // Last published picture, maneuver identity and immutable row snapshot.
    private static int[] shown, shownSetSnap;
    private static WeakReference<Object> shownCluster;
    /** Bumped by every clear outside decide() (blank, reset, sessionEnd), with its why: a send racing it is undone. */
    private static int clearEpoch, clearEpochWhy;
    private static final Object CLUSTER_METHOD = new Object();
    private static Class<?> clusterClass;
    private static Method clusterCall;

    /** Host fixture for the lane set exposed by DanpungCpLaneSet.shownSet. */
    static volatile int[] setForTest;
    static volatile boolean useSetForTest;

    private DanpungJunction() { }

    // ================================================================ selection (pure)

    static boolean rightExit(int type, int sign) {
        int[] request = new int[WORDS];
        request[3] = type;
        request[4] = sign;
        return DLanesBridge.cpJunction(request, null) && request[R_NEXT_RIGHT] == 1;
    }

    static int[] select(int type, int nextType, int[] set) {
        return select(type, 0, nextType, 0, set);
    }

    static int[] select(int type, int nextType, int nextAngleSign, int[] set) {
        return select(type, 0, nextType, nextAngleSign, set);
    }

    static int[] select(int type, int angle, int nextType, int nextAngle, int[] set) {
        int[] request = new int[WORDS];
        request[1] = type; request[2] = angle; request[3] = nextType; request[4] = nextAngle;
        return DLanesBridge.cpJunction(request, set) ? java.util.Arrays.copyOf(request, 6)
                : new int[] {-1, -1, 0, 0, 0, W_NOLANES};
    }

    // ================================================================ DiPO side

    /** DanpungCpTurn.sent, after a successful CP updateTBTInfo: remember the route; one clear at a session's first. */
    static void context(Object value, Object comp, Object route) {
        try {
            if (value == null || route == null) return;
            boolean clear;
            synchronized (STATE) {
                owner = new WeakReference<Object>(value);
                routeRef = new WeakReference<Object>(route);
                component = comp;
                clear = fresh;
                fresh = false;
            }
            if (clear) {
                Object cluster = field(value, "Ak");
                boolean ok = call(cluster, NONE, NONE);
                note(ok ? EV_SESSION : EV_FAIL, NONE, NONE, -1, 0, 0, SIDE_NONE, MODE_NONE, -1, -1, -1, W_SESSION);
            }
        } catch (Throwable ignored) {
            // never in the way of the main output
        }
    }

    /**
     * DanpungCpLaneSet.route, at the end (after that 0x5201's lane decision): owner is the e/u of the update. The
     * decision runs on the route remembered from the last successful CP main output of the same owner.
     */
    static void route(Object value) {
        try {
            Object route, comp;
            synchronized (STATE) {
                Object o = owner == null ? null : owner.get();
                if (o == null || o != value) return;
                route = routeRef == null ? null : routeRef.get();
                comp = component;
            }
            if (route == null) return;
            Object cluster = field(value, "Ak");
            int state = integer(route, "aR");
            int[] list = (int[]) field(route, "bd");
            int index = list != null && list.length > 0 ? list[0] : -1;
            Object maneuver = null, after = null;
            Object all = field(value, "Am");
            Object maneuvers = all instanceof Map ? ((Map<?, ?>) all).get(comp) : null;
            if (maneuvers instanceof Map && index >= 0) {
                maneuver = ((Map<?, ?>) maneuvers).get(Integer.valueOf(index));
                after = ((Map<?, ?>) maneuvers).get(Integer.valueOf(index + 1));
            }
            int type = maneuver == null ? -1 : integer(maneuver, "DM");
            int curAngleSign = DanpungCpStandard.maneuverAngleSign(maneuver);
            int turnDir = maneuver == null ? -1 : integerOpt(maneuver, "DR", -1);
            int junction = maneuver == null ? -1 : integerOpt(maneuver, "DS", -1);
            int link = laneGuidanceIndex(maneuver);
            int nextType = after == null ? -1 : integer(after, "DM");
            int nextAngleSign = DanpungCpStandard.maneuverAngleSign(after);
            int meters = DanpungCpStandard.exactMeters(route);
            int key = comp instanceof Integer && maneuver != null
                    ? DanpungStandard.cpStep(((Integer) comp).intValue(), index) : 0;
            int[] set = useSetForTest ? setForTest : DanpungCpLaneSet.shownSet();
            decide(cluster, state, key, type, curAngleSign, nextType, nextAngleSign, turnDir, junction, link, meters, set);
        } catch (Throwable ignored) {
            // diagnostics and the picture only; never in the way of the lane strip
        }
    }

    static int laneGuidanceIndex(Object maneuver) throws Exception {
        return maneuver == null ? -1 : integer(maneuver, "DV");
    }

    /**
     * The decision for one 0x5201; state changes under STATE, binder calls and lines outside it. A maneuver change
     * whose update carries no exact distance waits for the next update (no clear, no send).
     */
    static void decide(Object cluster, int state, int key, int type, int nextType, int link, int meters, int[] set) {
        decide(cluster, state, key, type, 0, nextType, 0, -1, -1, link, meters, set);
    }

    static void decide(Object cluster, int state, int key, int type, int nextType, int nextAngleSign,
                       int turnDir, int junction, int link, int meters, int[] set) {
        decide(cluster, state, key, type, 0, nextType, nextAngleSign, turnDir, junction, link, meters, set);
    }

    static void decide(Object cluster, int state, int key, int type, int curAngleSign, int nextType, int nextAngleSign,
                       int turnDir, int junction, int link, int meters, int[] set) {
        int setIndex = set != null && set.length >= 2 ? set[1] : -1;
        int lanes = set != null && set.length >= 1 ? Math.max(0, Math.min(set[0], 8)) : 0;
        int[] before, snapshot;
        int epoch;
        synchronized (STATE) {
            before = shown;
            snapshot = shownSetSnap;
            epoch = clearEpoch;
        }
        // Never perform JNI, native loading, property access or Binder calls under STATE.
        int[] plan = {1, type, curAngleSign, nextType, nextAngleSign, state, key, turnDir, junction, link,
                meters, DanpungStandard.window(false), before == null ? 0 : 1,
                0, 0, 0, 0, 0, 0, 0, 0, 0, java.util.Arrays.equals(set, snapshot) ? 1 : 0};
        if (before != null) System.arraycopy(before, 0, plan, 13, before.length);
        if (!DLanesBridge.cpJunction(plan, set)) {
            // A missing module must not leave an earlier synthetic exit on the HUD.
            if (before == null) return;
            plan[R_ACTION] = CLEAR;
            plan[R_CLEAR] = W_MOVED;
            plan[R_LOG] = 0;
        }
        int action = plan[R_ACTION], clearWhy = plan[R_CLEAR], noneWhy = plan[R_LOG];
        if (action == WAIT) return;
        int[] published = null;
        synchronized (STATE) {
            // A concurrent blank, reset or newer observation already superseded this plan.
            if (shown != before || clearEpoch != epoch) return;
            if (action == SEND || action == KEEP) {
                published = new int[] {plan[R_A], plan[R_B], key, type, curAngleSign,
                        turnDir, junction, link, plan[R_NEXT_RIGHT]};
                shown = published;
                shownSetSnap = set == null ? null : set.clone();
                if (action == SEND) shownCluster = new WeakReference<Object>(cluster);
            } else if (action == CLEAR) {
                shown = shownSetSnap = null;
            }
        }
        if (action == KEEP) {
            note(EV_KEEP, plan[R_A], plan[R_B], type, lanes, plan[R_EXIT], plan[R_SIDE], plan[R_MODE],
                    meters, link, setIndex, 0);
            return;
        }
        if (clearWhy != 0) {
            boolean ok = call(cluster, NONE, NONE);
            note(ok ? EV_CLEAR : EV_FAIL, NONE, NONE, type, lanes, 0, SIDE_NONE, MODE_NONE, -1, link, setIndex, clearWhy);
        }
        if (action == SEND) {
            boolean ok = call(cluster, plan[R_A], plan[R_B]);
            int raced = 0;
            synchronized (STATE) {
                if (!ok) { // not on the HUD: the next update may try again
                    if (shown == published) shown = shownSetSnap = null;
                } else if (clearEpoch != epoch && shown == null) {
                    raced = clearEpochWhy; // blank/reset/sessionEnd cleared before this send landed: clear again
                }
            }
            note(ok ? EV_SEND : EV_FAIL, plan[R_A], plan[R_B], type, lanes, plan[R_EXIT], plan[R_SIDE], plan[R_MODE],
                    meters, link, setIndex, 0);
            if (raced != 0) {
                boolean cleared = call(cluster, NONE, NONE);
                note(cleared ? EV_CLEAR : EV_FAIL, NONE, NONE, type, lanes, 0, SIDE_NONE, MODE_NONE, -1, link, setIndex,
                        raced);
            }
        } else if (noneWhy == W_DISTANCE) { // decided before the lanes: no lane numbers, so the line does not flap
            note(EV_NONE, NONE, NONE, type, 0, 0, SIDE_NONE, MODE_NONE, -1, link, -1, noneWhy);
        } else if (noneWhy != 0) {
            note(EV_NONE, NONE, NONE, type, lanes, 0, SIDE_NONE, MODE_NONE, -1, link, setIndex, noneWhy);
        }
    }

    /** DanpungCpTurn.release (sendHudBlank: stop, route end, disconnect, source change). */
    static void blank(Object value) {
        clearOwn(value, W_BLANK);
    }

    /** DanpungCpTurn.reset (nT: source or session data cleared). */
    static void reset(Object value) {
        clearOwn(value, W_RESET);
    }

    private static void clearOwn(Object value, int why) {
        try {
            Object cluster = value == null ? null : field(value, "Ak");
            synchronized (STATE) {
                if (shown == null) return;
                shown = null;
                shownSetSnap = null;
                clearEpoch++;
                clearEpochWhy = why;
            }
            boolean ok = call(cluster, NONE, NONE);
            note(ok ? EV_CLEAR : EV_FAIL, NONE, NONE, -1, 0, 0, SIDE_NONE, MODE_NONE, -1, -1, -1, why);
        } catch (Throwable ignored) {
            // the picture only
        }
    }

    /** DanpungCpLaneSet.sessionEnd (u.disconnected, a source change): clear a shown picture; the next session clears once. */
    static void sessionEnd() {
        try {
            Object cluster;
            boolean had;
            synchronized (STATE) {
                had = shown != null;
                shown = null;
                shownSetSnap = null;
                fresh = true;
                clearEpoch++;
                clearEpochWhy = W_SESSION;
                cluster = shownCluster == null ? null : shownCluster.get();
                owner = null; routeRef = null; component = null;
            }
            if (!had) return;
            boolean ok = call(cluster, NONE, NONE);
            note(ok ? EV_CLEAR : EV_FAIL, NONE, NONE, -1, 0, 0, SIDE_NONE, MODE_NONE, -1, -1, -1, W_SESSION);
        } catch (Throwable ignored) {
            // the picture only
        }
    }

    /** updateCluDataNew_14(a, b, 65535, 0, 0) through the stock NavigationCluster; false on any failure. */
    private static boolean call(Object cluster, int a, int b) {
        try {
            if (cluster == null) return false;
            Method m;
            synchronized (CLUSTER_METHOD) {
                if (clusterClass != cluster.getClass()) {
                    clusterCall = cluster.getClass().getMethod("updateCluDataNew_14", int.class, int.class, int.class,
                            int.class, int.class);
                    clusterClass = cluster.getClass();
                }
                m = clusterCall;
            }
            m.invoke(cluster, Integer.valueOf(a), Integer.valueOf(b), Integer.valueOf(NONE), Integer.valueOf(0),
                    Integer.valueOf(0));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ================================================================ hudjv line

    private static void note(int ev, int a, int b, int type, int lanes, int exit, int side, int mode, int meters,
                             int link, int setIndex, int why) {
        DanpungJunctionLog.line("cp", ev, a, b, type, lanes, exit, side, mode, meters, link, setIndex, why);
    }

    // ================================================================ reflection

    private static Object field(Object object, String name) throws Exception {
        if (object == null) throw new IllegalArgumentException("missing object");
        Field f = object.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(object);
    }

    private static int integer(Object object, String name) throws Exception {
        Object value = field(object, name);
        if (!(value instanceof Integer)) throw new IllegalArgumentException("unexpected field kind");
        return ((Integer) value).intValue();
    }

    private static int integerOpt(Object object, String name, int fallback) {
        try {
            return integer(object, name);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /** Host tests: forget everything. */
    static void resetForTest() {
        synchronized (STATE) {
            owner = null; routeRef = null; component = null; fresh = true; shown = null;
            shownSetSnap = null;
            shownCluster = null; clearEpoch = 0; clearEpochWhy = 0;
        }
        synchronized (CLUSTER_METHOD) {
            clusterClass = null;
            clusterCall = null;
        }
        DanpungJunctionLog.resetForTest();
        setForTest = null; useSetForTest = false;
    }
}
