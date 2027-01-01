package kr.danpung;

import static kr.danpung.DanpungCpStandard.field;
import static kr.danpung.DanpungCpStandard.integer;
import static kr.danpung.DanpungCpStandard.safeIntField;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Map;
import kr.danpung.dnative.DLanesBridge;

public final class DanpungJunction {
    static final int NONE = 65535;
    private static final int EV_SEND = 1, EV_CLEAR = 2, EV_SESSION = 3, EV_KEEP = 4, EV_FAIL = 5, EV_NONE = 6;
    private static final int W_MOVED = 1, W_BLANK = 3, W_RESET = 4, W_SESSION = 5;
    private static final int SIDE_NONE = 0, MODE_NONE = 0;
    // d-lanes returns the command and the immutable picture receipt together.
    private static final int R_A = 0, R_B = 1, R_SIDE = 2, R_MODE = 3, R_EXIT = 4,
            R_ACTION = 7, R_CLEAR = 8, R_LOG = 9, R_LANES = 10, R_INDEX = 11;
    private static final int WAIT = 0, SEND = 1, KEEP = 2, CLEAR = 3;
    private static long revision;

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
    private static volatile Method clusterCall;

    private DanpungJunction() { }

    /** DanpungCpTurn.sent, after a successful CP updateTBTInfo: remember the route; one clear at a session's first. */
    static void context(Object value, Object comp, Object route) {
        try {
            if (value == null || route == null) return;
            boolean clear;
            synchronized (STATE) {
                ++revision;
                if (owner != null && owner.get() != value) {
                    shown = shownSetSnap = null;
                    shownCluster = null;
                    fresh = true;
                }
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
        long receipt = begin(value);
        if (receipt != 0) route(value, receipt, DanpungCpLaneSet.shownSet(value));
    }

    static long begin(Object value) {
        synchronized (STATE) {
            return owner != null && value != null && owner.get() == value ? ++revision : 0L;
        }
    }

    static void route(Object value, long receipt, int[] set) {
        try {
            Object route, comp;
            synchronized (STATE) {
                if (receipt == 0 || receipt != revision) return;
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
            int turnDir = maneuver == null ? -1 : safeIntField(maneuver, "DR", -1);
            int junction = maneuver == null ? -1 : safeIntField(maneuver, "DS", -1);
            int link = laneGuidanceIndex(maneuver);
            int nextType = after == null ? -1 : integer(after, "DM");
            int nextAngleSign = DanpungCpStandard.maneuverAngleSign(after);
            int meters = DanpungCpStandard.exactMeters(route);
            int key = comp instanceof Integer && maneuver != null
                    ? DanpungStandard.cpStep(((Integer) comp).intValue(), index) : 0;
            decide(receipt, value, cluster, state, key, type, curAngleSign, nextType, nextAngleSign, turnDir, junction, link, meters, set);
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
    private static void decide(long receipt, Object value, Object cluster, int state, int key, int type, int curAngleSign,
                               int nextType, int nextAngleSign, int turnDir, int junction, int link, int meters, int[] set) {
        int[] before, snapshot;
        synchronized (STATE) {
            if (revision != receipt) return;
            // A latched picture belongs to one physical target. The Rust
            // geometry and distance gates must run afresh on its replacement.
            if (cluster!=null && shownCluster!=null && shownCluster.get()!=cluster) {
                shown=shownSetSnap=null;
                shownCluster=null;
            }
            before = shown;
            snapshot = shownSetSnap;
        }
        // Never perform JNI, native loading, property access or Binder calls under STATE.
        int[] plan = {1, type, curAngleSign, nextType, nextAngleSign, state, key, turnDir, junction, link,
                meters, DanpungStandard.window(false), before == null ? 0 : 1,
                0, 0, 0, 0, 0, 0, 0, 0, 0, java.util.Arrays.equals(set, snapshot) ? 1 : 0};
        if (before != null) System.arraycopy(before, 13, plan, 13, 9);
        if (!DLanesBridge.cpJunction(plan, set)) {
            // A missing module must not leave an earlier synthetic exit on the HUD.
            if (before == null) return;
            plan[R_ACTION] = CLEAR;
            plan[R_CLEAR] = W_MOVED;
            plan[R_LOG] = plan[R_LANES] = 0;
            plan[R_INDEX] = -1;
        }
        int action = plan[R_ACTION], clearWhy = plan[R_CLEAR], noneWhy = plan[R_LOG];
        if (action == WAIT) return;
        int lanes = plan[R_LANES], setIndex = plan[R_INDEX];
        synchronized (STATE) {
            if (revision != receipt || shown != before) return;
            if (action == KEEP) {
                shown = plan;
                shownSetSnap = set == null ? null : set.clone();
            } else if (clearWhy != 0) {
                shown = shownSetSnap = null;
                shownCluster = null;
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
            // An OEM blank may synchronously end or replace this observation.
            // Reserve the picture only after that call has returned.
            int epoch;
            if (cluster==null || DanpungCpLaneSet.cluster(value)!=cluster) return;
            synchronized (STATE) {
                if (revision != receipt) return;
                epoch = clearEpoch;
                shown = plan;
                shownSetSnap = set == null ? null : set.clone();
                shownCluster = new WeakReference<Object>(cluster);
            }
            boolean ok = call(cluster, plan[R_A], plan[R_B]) && DanpungCpLaneSet.cluster(value)==cluster;
            int raced = 0;
            synchronized (STATE) {
                if (!ok) { // not on the HUD: the next update may try again
                    if (shown==plan) { shown=shownSetSnap=null; shownCluster=null; }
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
            Object cluster;
            synchronized (STATE) {
                if (why != W_SESSION && (value == null || owner == null || owner.get() != value)) return;
                ++revision;
                ++clearEpoch;
                clearEpochWhy = why;
                owner = routeRef = null;
                component = null;
                if (why == W_SESSION) fresh = true;
                cluster = shown == null || shownCluster == null ? null : shownCluster.get();
                shown = shownSetSnap = null;
                shownCluster = null;
            }
            if (cluster == null) return;
            boolean ok = call(cluster, NONE, NONE);
            note(ok ? EV_CLEAR : EV_FAIL, NONE, NONE, -1, 0, 0, SIDE_NONE, MODE_NONE, -1, -1, -1, why);
        } catch (Throwable ignored) {
            // the picture only
        }
    }

    /** A source change also requests one blank on the next session. */
    static void sessionEnd() {
        clearOwn(null, W_SESSION);
    }

    /** updateCluDataNew_14(a, b, 65535, 0, 0) through the stock NavigationCluster; false on any failure. */
    private static boolean call(Object cluster, int a, int b) {
        try {
            if (cluster == null) return false;
            Method m=clusterCall;
            if (m==null || !m.getDeclaringClass().isInstance(cluster)) {
                Class<?> n=Integer.TYPE;
                clusterCall=m=cluster.getClass().getMethod("updateCluDataNew_14",n,n,n,n,n);
            }
            m.invoke(cluster,a,b,NONE,0,0);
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
}
