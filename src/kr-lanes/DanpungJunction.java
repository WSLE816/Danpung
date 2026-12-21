package kr.danpung;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import kr.danpung.dnative.DLanesBridge;

public final class DanpungJunction {
    static final int NONE = 65535;
    /** Danpung's own guard (C): no new picture below this distance, where the phone may link the next lanes already. */
    static final int MIN_START_M = 30;
    /** hudjv ev: DiPO 1..6 (src=cp). */
    static final int EV_SEND = 1, EV_CLEAR = 2, EV_SESSION = 3, EV_KEEP = 4, EV_FAIL = 5, EV_NONE = 6;
    /** hudjv why for a clear (ev 2): */
    static final int W_MOVED = 1, W_STATE = 2, W_BLANK = 3, W_RESET = 4, W_SESSION = 5, W_CHANGED = 6, W_NOMANEUVER = 7;
    /** hudjv why for no picture (ev 6, also the why of select()): */
    static final int W_TYPE = 10, W_DISTANCE = 11, W_NOLANES = 12, W_LINK = 13, W_SHAPE = 14, W_RECOMMEND = 15,
            W_TEMPLATE = 16, W_BOTH = 17;
    static final int SIDE_NONE = 0, SIDE_LEFT = 1, SIDE_RIGHT = 2;
    static final int MODE_NONE = 0, MODE_EXIT = 1, MODE_PAST = 2;
    /** select() result slots. */
    static final int R_A = 0, R_B = 1, R_SIDE = 2, R_MODE = 3, R_EXIT = 4, R_WHY = 5;

    // 차로 및 회전 형상별 계기판 표시 쌍.
    /** 우측 진출로 하나, 전체 세 차로 이상에 대응하는 표시 쌍. */
    static final int[] RIGHT_ONE = {10193, 10194};
    /** 현재와 다음 회전이 모두 우측 진출인 경우의 표시 쌍. */
    static final int[] RIGHT_ONE_NEXT = {10168, 10170};
    /** 우측 진출로 하나가 있는 두 차로 도로의 표시 쌍. */
    static final int[] RIGHT_ONE_TWO = {10046, 10047};
    /** 우측 진출로 둘과 전체 네 차로 이상에 대응하는 표시 쌍. */
    static final int[] RIGHT_TWO = {10320, 10322};
    /** 좌측 진출로 하나와 전체 세 차로 이상에 대응하는 표시 쌍. */
    static final int[] LEFT_ONE = {10016, 10018};
    /** 우측 진출로 옆을 직진하는 경우의 차로 수별 표시 쌍. */
    static final int[] PAST_RIGHT_ONE = {10193, 10195}, PAST_RIGHT_ONE_TWO = {10046, 10048}, PAST_RIGHT_TWO = {10320, 10323};
    /** 좌측 진출로 옆을 직진하는 경우의 차로 수별 표시 쌍. */
    static final int[] PAST_LEFT_ONE = {10016, 10017}, PAST_LEFT_ONE_TWO = {10001, 10002};

    // ---- DiPO state, leaf lock STATE (never held around a binder call or another lock)
    private static final Object STATE = new Object();
    private static WeakReference<Object> owner, routeRef;
    private static Object component;
    private static boolean fresh = true;
    private static boolean shown;
    private static int shownA, shownB, shownKey;
    private static int shownType = -1, shownAngleSign = 0, shownTurnDir = -1, shownJunction = -1, shownLink = -1;
    private static boolean shownNextRight;
    private static int[] shownSetSnap;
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

    private static boolean junctionType(int type) {
        return type == 8 || type == 13 || type == 14 || type == 22 || type == 23 || type == 51
                || type == 52 || type == 53;
    }

    // Module-off fallback. One nibble per lane, low two bits S/R/L, bit 2 recommended.
    // Only a single family of straight or slight/normal turns can describe an exit.
    private static int fallbackLane(int[] set, int at) {
        int status = set[at];
        if ((status & (DanpungLane.CP_INFO | DanpungLane.CP_INVALID)) != DanpungLane.CP_INFO) return 0;
        int cls = 0, highlights = 0;
        for (int i = 1; i <= 3; i++) {
            int angle = set[at + i], c = angle & 255;
            highlights |= angle;
            if (c == 0) continue;
            int k = c == 1 ? 1 : c == 2 || c == 3 ? 2 : c == 7 || c == 8 ? 3 : 0;
            if (k == 0 || cls != 0 && cls != k) return 0;
            cls = k;
        }
        return cls | (((status >>> 8) & 255) == 3 && (highlights & DanpungLane.ARROW_HIGHLIGHT) != 0 ? 4 : 0);
    }

    private static int fallbackShape(int rows, int n, boolean right, boolean exit) {
        int e = 0;
        for (; e < n; e++) {
            int index = right ? n - 1 - e : e;
            if (((rows >>> (4 * index)) & 3) != (right ? 2 : 3)) break;
        }
        if (e < 1 || e > 2 || n <= e) return -W_SHAPE;
        boolean matched = false;
        for (int i = 0; i < n; i++) {
            int lane = rows >>> (4 * i);
            boolean edge = right ? i >= n - e : i < e;
            if (!edge && (lane & 3) != 1) return -W_SHAPE;
            if ((lane & 4) != 0) {
                if (edge != exit) return -W_RECOMMEND;
                matched = true;
            }
        }
        return matched ? e : -W_RECOMMEND;
    }

    // Four signed bytes, left exit, past left, right exit, past right.
    // Zero is reserved for incomplete geometry and cannot be a real score.
    static int exitScores(int[] set) {
        if (set == null || set.length < 2) return 0;
        int n = set[0];
        if (n < 1 || n > DanpungLane.MAX_LANES || set.length < 2 + 4 * n) return 0;
        int scores = DLanesBridge.cpExitScores(set);
        if (scores != 0) return scores;
        int rows = 0;
        for (int i = 0; i < n; i++) rows |= fallbackLane(set, 2 + 4 * i) << (4 * i);
        return (fallbackShape(rows, n, false, true) & 255)
                | ((fallbackShape(rows, n, false, false) & 255) << 8)
                | ((fallbackShape(rows, n, true, true) & 255) << 16)
                | (fallbackShape(rows, n, true, false) << 24);
    }

    /** 단순 진출 형상에 맞는 표시 쌍을 반환한다. 대응하는 형상이 없으면 null을 반환한다. */
    static int[] template(int mode, int side, int e, int n, boolean nextRightExit) {
        if (mode == MODE_EXIT && side == SIDE_RIGHT) {
            if (e == 1) return n == 2 ? RIGHT_ONE_TWO : nextRightExit ? RIGHT_ONE_NEXT : RIGHT_ONE;
            return n >= 4 ? RIGHT_TWO : null;
        }
        if (mode == MODE_EXIT && side == SIDE_LEFT) return e == 1 && n >= 3 ? LEFT_ONE : null;
        if (mode == MODE_PAST && side == SIDE_RIGHT) {
            if (e == 1) return n == 2 ? PAST_RIGHT_ONE_TWO : PAST_RIGHT_ONE;
            return n >= 4 ? PAST_RIGHT_TWO : null;
        }
        if (mode == MODE_PAST && side == SIDE_LEFT) return e == 1 ? (n == 2 ? PAST_LEFT_ONE_TWO : PAST_LEFT_ONE) : null;
        return null;
    }

    private static int[] result(int[] picture, int side, int mode, int e, int why) {
        return picture == null ? new int[] {-1, -1, side, mode, Math.max(e, 0), why}
                : new int[] {picture[0], picture[1], side, mode, e, 0};
    }

    private static int[] attempt(int scores, int n, int side, int mode, boolean nextRightExit) {
        int shift = (side == SIDE_RIGHT ? 16 : 0) + (mode == MODE_PAST ? 8 : 0);
        int e = (byte)(scores >>> shift);
        if (e < 0) return result(null, side, mode, 0, -e);
        int[] picture = template(mode, side, e, n, nextRightExit);
        return result(picture, side, mode, e, picture == null ? W_TEMPLATE : 0);
    }

    /** 다음 회전도 우측 진출 형상으로 분류되는지 확인한다. 일반 OffRamp(8)는 정규화된 우측 각도(+1)가 확인될 때만 인정한다. */
    static boolean rightExit(int type, int nextAngleSign) {
        if (type == 23 || type == 53) return nextAngleSign != -1 && nextAngleSign != DanpungCpStandard.ANGLE_INVALID;
        return type == 8 && nextAngleSign == 1;
    }

    static boolean rightExit(int type) {
        return rightExit(type, 0);
    }

    /**
     * {A, B, side, mode, exit lanes, why}; A = -1 when there is no picture (why > 0). set = {n, index, 4n words of
     * DanpungLane.cpLane rows} (DanpungCpLaneSet.shownSet) or null. nextType -1 when unknown.
     */
    static int[] select(int type, int nextType, int[] set) {
        return select(type, 0, nextType, 0, set);
    }

    static int[] select(int type, int nextType, int nextAngleSign, int[] set) {
        return select(type, 0, nextType, nextAngleSign, set);
    }

    static int[] select(int type, int curAngleSign, int nextType, int nextAngleSign, int[] set) {
        int scores = junctionType(type) && curAngleSign != DanpungCpStandard.ANGLE_INVALID ? exitScores(set) : 0;
        return select(type, curAngleSign, nextType, nextAngleSign, set, scores);
    }

    /** No file access, native loading or other locks inside STATE. */
    private static int[] select(int type, int curAngleSign, int nextType, int nextAngleSign, int[] set, int scores) {
        if (!junctionType(type)) return result(null, SIDE_NONE, MODE_NONE, 0, W_TYPE);
        if (curAngleSign == DanpungCpStandard.ANGLE_INVALID) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
        if (scores == 0) return result(null, SIDE_NONE, MODE_NONE, 0, W_NOLANES);
        int n = set[0];
        boolean next = rightExit(nextType, nextAngleSign);
        switch (type) {
            case 22: case 52: // HighwayOffRampLeft, ChangeHighwayLeft (iAP2 maneuver types)
                if (curAngleSign == 1) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
                return attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
            case 23: case 53: // HighwayOffRampRight, ChangeHighwayRight
                if (curAngleSign == -1) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
                return attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
            case 13: { // KeepLeft: a left exit, or straight on past a right exit
                int[] r = attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
                return r[R_A] >= 0 ? r : attempt(scores, n, SIDE_RIGHT, MODE_PAST, next);
            }
            case 14: { // KeepRight: a right exit, or straight on past a left exit
                int[] r = attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
                return r[R_A] >= 0 ? r : attempt(scores, n, SIDE_LEFT, MODE_PAST, next);
            }
            default: { // 8 OffRamp, 51 ChangeHighway: respect explicit exit angle sign first; else infer from lanes
                if (curAngleSign == 1) return attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
                if (curAngleSign == -1) return attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
                int[] left = attempt(scores, n, SIDE_LEFT, MODE_EXIT, next);
                int[] right = attempt(scores, n, SIDE_RIGHT, MODE_EXIT, next);
                if (left[R_A] >= 0 && right[R_A] >= 0) return result(null, SIDE_NONE, MODE_EXIT, 0, W_BOTH);
                return left[R_A] >= 0 ? left : right[R_A] >= 0 ? right : right[R_WHY] <= left[R_WHY] ? right : left;
            }
        }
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
        boolean nextRight = rightExit(nextType, nextAngleSign);
        // shownSet() provides a private copy. Do all JNI work before the leaf lock.
        int scores = state == 1 && key != 0 && meters >= MIN_START_M && junctionType(type)
                && curAngleSign != DanpungCpStandard.ANGLE_INVALID && (link <= 0 || link == setIndex)
                ? exitScores(set) : 0;
        int clearWhy = 0, noneWhy = 0;
        int[] pick = null, sel = null;
        boolean keep = false;
        int keptA = 0, keptB = 0, epoch = 0;
        synchronized (STATE) {
            if (state != 1 || key == 0) {
                if (!shown) return;
                clearWhy = state != 1 ? W_STATE : W_NOMANEUVER;
                shown = false;
                shownSetSnap = null;
            } else {
                boolean ownChanged = type != shownType || curAngleSign != shownAngleSign
                        || turnDir != shownTurnDir || junction != shownJunction || link != shownLink;
                boolean nextChanged = nextRight != shownNextRight;
                boolean near = meters < MIN_START_M;
                boolean setChanged = !near && set != null && set.length >= 1 && set[0] > 0
                        && !java.util.Arrays.equals(set, shownSetSnap);
                // Keep latched diagram while current maneuver semantics hold; <30m (or null set) protects active exit latch,
                // while >=30m lane-geometry updates re-evaluate (unchanged template keeps 0 duplicate Binder sends).
                if (shown && key == shownKey && !ownChanged && !setChanged && (!nextChanged || near)) {
                    return;
                }
                if (shown && meters < 0) return;      // the next update with a distance decides
                if (set != null && set.length >= 1 && set[0] < 0) return; // the lane set may be the last maneuver's: wait
                if (meters < MIN_START_M || meters > DanpungStandard.window(false)) {
                    sel = result(null, SIDE_NONE, MODE_NONE, 0, W_DISTANCE);
                } else if (link > 0 && link != setIndex) {
                    sel = result(null, SIDE_NONE, MODE_NONE, 0, set == null ? W_NOLANES : W_LINK);
                } else {
                    sel = select(type, curAngleSign, nextType, nextAngleSign, set, scores);
                }
                if (shown && sel[R_A] == shownA && sel[R_B] == shownB) {
                    shownKey = key; // the same picture for the updated maneuver: kept, not resent
                    shownType = type; shownAngleSign = curAngleSign; shownTurnDir = turnDir; shownJunction = junction;
                    shownLink = link; shownNextRight = nextRight;
                    shownSetSnap = set == null ? null : set.clone();
                    keep = true; keptA = shownA; keptB = shownB;
                } else {
                    if (shown) {
                        clearWhy = sel[R_A] >= 0 ? W_CHANGED : W_MOVED;
                        shown = false;
                        shownSetSnap = null;
                    }
                    if (sel[R_A] >= 0) {
                        pick = sel;
                        shown = true; shownA = sel[R_A]; shownB = sel[R_B]; shownKey = key;
                        shownType = type; shownAngleSign = curAngleSign; shownTurnDir = turnDir; shownJunction = junction;
                        shownLink = link; shownNextRight = nextRight;
                        shownSetSnap = set == null ? null : set.clone();
                        shownCluster = new WeakReference<Object>(cluster);
                        epoch = clearEpoch;
                    } else if (clearWhy == 0 && quietWhy(sel[R_WHY], type)) {
                        noneWhy = 0; // every ordinary maneuver: no line
                    } else if (clearWhy == 0) {
                        noneWhy = sel[R_WHY];
                    }
                }
            }
        }
        if (keep) {
            note(EV_KEEP, keptA, keptB, type, lanes, sel[R_EXIT], sel[R_SIDE], sel[R_MODE], meters, link, setIndex, 0);
            return;
        }
        if (clearWhy != 0) {
            boolean ok = call(cluster, NONE, NONE);
            note(ok ? EV_CLEAR : EV_FAIL, NONE, NONE, type, lanes, 0, SIDE_NONE, MODE_NONE, -1, link, setIndex, clearWhy);
        }
        if (pick != null) {
            boolean ok = call(cluster, pick[R_A], pick[R_B]);
            int raced = 0;
            synchronized (STATE) {
                if (!ok) { // not on the HUD: the next update may try again
                    if (shown && shownA == pick[R_A] && shownB == pick[R_B] && shownKey == key) {
                        shown = false;
                        shownSetSnap = null;
                    }
                } else if (clearEpoch != epoch && !shown) {
                    raced = clearEpochWhy; // blank/reset/sessionEnd cleared before this send landed: clear again
                }
            }
            note(ok ? EV_SEND : EV_FAIL, pick[R_A], pick[R_B], type, lanes, pick[R_EXIT], pick[R_SIDE], pick[R_MODE],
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

    /**
     * hudjv ev 6 only where it says something: never for a type that cannot have a picture (every ordinary maneuver),
     * and a distance outside the window only for a junction type (a few lines per exit, not one per maneuver).
     */
    static boolean quietWhy(int why, int type) {
        return why == W_TYPE || (why == W_DISTANCE && !junctionType(type));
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
                if (!shown) return;
                shown = false;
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
                had = shown;
                shown = false;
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
            owner = null; routeRef = null; component = null; fresh = true; shown = false;
            shownA = 0; shownB = 0; shownKey = 0;
            shownType = -1; shownAngleSign = 0; shownTurnDir = -1; shownJunction = -1; shownLink = -1; shownNextRight = false;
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
