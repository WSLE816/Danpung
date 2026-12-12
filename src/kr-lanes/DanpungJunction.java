package kr.danpung;

import android.os.SystemClock;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

public final class DanpungJunction {
    static final int NONE = 65535;
    /** 계기판 PE14 메시지 형식 식별자. */
    static final int MSG_CLU14 = 0x17e4;
    /** Danpung's own guard (C): no new picture below this distance, where the phone may link the next lanes already. */
    static final int MIN_START_M = 30;
    /** At most this many src=stocknavi hudjv lines per STOCK_WINDOW_MS (the line budget of the navigation side). */
    static final int STOCK_LINES_PER_MIN = 6;
    static final long STOCK_WINDOW_MS = 60000L;
    /** hudjv ev: DiPO 1..6 (src=cp), navigation 7..8 (src=stocknavi). */
    static final int EV_SEND = 1, EV_CLEAR = 2, EV_SESSION = 3, EV_KEEP = 4, EV_FAIL = 5, EV_NONE = 6,
            EV_STOCK_BLOCK = 7, EV_STOCK_CLEAR = 8;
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
    // ---- hudjv line state, leaf lock LINE
    private static final Object LINE = new Object();
    private static int lineSequence, lineGeneration;
    private static String lastLine;
    /** Navigation side, under LINE: a blocked stock picture since the last logged stock clear; the line budget. */
    private static boolean stockBlocked;
    private static long stockWindowStart = Long.MIN_VALUE;
    private static int stockWindowCount;
    private static Class<?> clusterClass;
    private static Method clusterCall;

    /** Test hooks: the next binder call throws; a lane set instead of DanpungCpLaneSet.shownSet. */
    static volatile boolean failForTest;
    static volatile int[] setForTest;
    static volatile boolean useSetForTest;

    private DanpungJunction() { }

    // ================================================================ selection (pure)

    /** Lane classes. */
    private static final int C_OTHER = 0, C_THROUGH = 1, C_RIGHT = 2, C_LEFT = 3;

    /**
     * One lane's class from its arrow codes (DanpungLane.icon: 1 straight, 2 slight right, 3 right, 4 sharp right,
     * 5 U-turn, 6 sharp left, 7 left, 8 slight left): straight only, right only (2, 3), left only (7, 8), or other
     * (a mixed lane, a sharp or U-turn arrow, no arrow, an invalid lane). The stored codes are 45-degree steps, so a
     * sharp arrow (113-157 degrees) is refused rather than judged against a finer threshold.
     */
    static int laneClass(int w0, int a0, int a1, int a2) {
        if ((w0 & DanpungLane.CP_INFO) == 0 || (w0 & DanpungLane.CP_INVALID) != 0) return C_OTHER;
        int[] codes = {a0 & 255, a1 & 255, a2 & 255};
        int cls = -1;
        for (int j = 0; j < 3; j++) {
            int c = codes[j];
            if (c == 0) continue;
            int k = c == 1 ? C_THROUGH : c == 2 || c == 3 ? C_RIGHT : c == 7 || c == 8 ? C_LEFT : C_OTHER;
            if (k == C_OTHER) return C_OTHER;
            if (cls >= 0 && cls != k) return C_OTHER;
            cls = k;
        }
        return cls < 0 ? C_OTHER : cls;
    }

    /** The phone's recommendation as the lane strip shows it (cyan): iAP2 status 2 and at least one highlight angle. */
    static boolean recommended(int w0, int a0, int a1, int a2) {
        int raw = (w0 & DanpungLane.CP_INFO) != 0 ? ((w0 >>> 8) & 255) - 1 : -1;
        return raw == 2 && ((a0 | a1 | a2) & DanpungLane.ARROW_HIGHLIGHT) != 0;
    }

    /** 차로 0은 가장 왼쪽이다. 단순 진출 형상에서 추천 방향과 진출로 방향이 맞으면 가장자리의 진출 차로 수를 반환한다. */
    static int shape(int[] cls, boolean[] rec, int side, boolean exit) {
        int n = cls.length, want = side == SIDE_RIGHT ? C_RIGHT : C_LEFT, e = 0;
        for (int i = 0; i < n; i++) {
            int k = side == SIDE_RIGHT ? n - 1 - i : i;
            if (cls[k] != want) break;
            e++;
        }
        if (e < 1 || e > 2 || n - e < 1) return -W_SHAPE;
        int recs = 0;
        for (int i = 0; i < n; i++) {
            boolean edge = side == SIDE_RIGHT ? i >= n - e : i < e;
            if (!edge && cls[i] != C_THROUGH) return -W_SHAPE;
            if (rec[i]) {
                if (edge != exit) return -W_RECOMMEND;
                recs++;
            }
        }
        return recs == 0 ? -W_RECOMMEND : e;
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

    private static int[] attempt(int[] cls, boolean[] rec, int side, int mode, boolean nextRightExit) {
        int e = shape(cls, rec, side, mode == MODE_EXIT);
        if (e < 0) return result(null, side, mode, 0, -e);
        int[] picture = template(mode, side, e, cls.length, nextRightExit);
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
        boolean junction = type == 8 || type == 13 || type == 14 || type == 22 || type == 23 || type == 51
                || type == 52 || type == 53;
        if (!junction) return result(null, SIDE_NONE, MODE_NONE, 0, W_TYPE);
        if (curAngleSign == DanpungCpStandard.ANGLE_INVALID) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
        if (set == null || set.length < 2 || set[0] < 1 || set.length < 2 + 4 * set[0]) {
            return result(null, SIDE_NONE, MODE_NONE, 0, W_NOLANES);
        }
        int n = set[0];
        int[] cls = new int[n];
        boolean[] rec = new boolean[n];
        for (int k = 0; k < n; k++) {
            int at = 2 + 4 * k;
            cls[k] = laneClass(set[at], set[at + 1], set[at + 2], set[at + 3]);
            rec[k] = recommended(set[at], set[at + 1], set[at + 2], set[at + 3]);
        }
        boolean next = rightExit(nextType, nextAngleSign);
        switch (type) {
            case 22: case 52: // HighwayOffRampLeft, ChangeHighwayLeft (iAP2 maneuver types)
                if (curAngleSign == 1) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
                return attempt(cls, rec, SIDE_LEFT, MODE_EXIT, next);
            case 23: case 53: // HighwayOffRampRight, ChangeHighwayRight
                if (curAngleSign == -1) return result(null, SIDE_NONE, MODE_NONE, 0, W_SHAPE);
                return attempt(cls, rec, SIDE_RIGHT, MODE_EXIT, next);
            case 13: { // KeepLeft: a left exit, or straight on past a right exit
                int[] r = attempt(cls, rec, SIDE_LEFT, MODE_EXIT, next);
                return r[R_A] >= 0 ? r : attempt(cls, rec, SIDE_RIGHT, MODE_PAST, next);
            }
            case 14: { // KeepRight: a right exit, or straight on past a left exit
                int[] r = attempt(cls, rec, SIDE_RIGHT, MODE_EXIT, next);
                return r[R_A] >= 0 ? r : attempt(cls, rec, SIDE_LEFT, MODE_PAST, next);
            }
            default: { // 8 OffRamp, 51 ChangeHighway: respect explicit exit angle sign first; else infer from lanes
                if (curAngleSign == 1) return attempt(cls, rec, SIDE_RIGHT, MODE_EXIT, next);
                if (curAngleSign == -1) return attempt(cls, rec, SIDE_LEFT, MODE_EXIT, next);
                int[] left = attempt(cls, rec, SIDE_LEFT, MODE_EXIT, next);
                int[] right = attempt(cls, rec, SIDE_RIGHT, MODE_EXIT, next);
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
                    sel = select(type, curAngleSign, nextType, nextAngleSign, set);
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
        return why == W_TYPE || (why == W_DISTANCE && select(type, -1, null)[R_WHY] == W_TYPE);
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
            if (failForTest) throw new IllegalStateException("test fault");
            Method m;
            synchronized (LINE) {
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

    // ================================================================ navigation side

    /**
     * Stock message/a.b(I[I[D[String) entry, right after DanpungStandard.hudMsgStock: false = do not send this stock PE14
     * picture (the hook returns). Only type 0x17e4 with a picture while stock's projection gate is on; everything else,
     * and any doubt, is stock (true).
     */
    public static boolean stockKeep(int type, int[] values) {
        try {
            if (type != MSG_CLU14 || values == null || values.length < 3) return true;
            int a = values[0], b = values[1];
            if (a == NONE || (a == 0 && b == NONE)) {
                stockClearNote(a, b);
                return true;
            }
            boolean projecting;
            try {
                projecting = DanpungStandard.projection();
            } catch (Throwable t) {
                return true;
            }
            if (!projecting) return true;
            stockNote(EV_STOCK_BLOCK, a, b);
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /** ev 8 only for the first stock clear after a blocked picture, and only while the gate is on. */
    private static void stockClearNote(int a, int b) {
        try {
            if (!DanpungLog.on()) return;
            synchronized (LINE) {
                if (!stockBlocked) return;
            }
            if (!DanpungStandard.projection()) return;
            synchronized (LINE) {
                stockBlocked = false;
            }
            stockNote(EV_STOCK_CLEAR, a, b);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static void stockNote(int ev, int a, int b) {
        try {
            if (!DanpungLog.on()) return;
            long now = SystemClock.elapsedRealtime();
            synchronized (LINE) {
                if (ev == EV_STOCK_BLOCK) stockBlocked = true;
                if (stockWindowStart == Long.MIN_VALUE || now - stockWindowStart >= STOCK_WINDOW_MS || now < stockWindowStart) {
                    stockWindowStart = now;
                    stockWindowCount = 0;
                }
                if (stockWindowCount >= STOCK_LINES_PER_MIN) return;
            }
            if (line("stocknavi", ev, a, b, -1, 0, 0, SIDE_NONE, MODE_NONE, -1, -1, -1, 0)) {
                synchronized (LINE) {
                    stockWindowCount++;
                }
            }
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    // ================================================================ hudjv line

    private static void note(int ev, int a, int b, int type, int lanes, int exit, int side, int mode, int meters,
                             int link, int setIndex, int why) {
        line("cp", ev, a, b, type, lanes, exit, side, mode, meters, link, setIndex, why);
    }

    /** One numeric hudjv line, on change only (seq aside), while the log switch is on; true when it was written. */
    static boolean line(String source, int ev, int a, int b, int type, int lanes, int exit, int side, int mode, int meters,
                     int link, int setIndex, int why) {
        try {
            if (!DanpungLog.on()) return false;
            String body = "ev=" + ev + " a=" + DanpungStandard.clamp(a, -1, 65535) + " b=" + DanpungStandard.clamp(b, -1, 65535)
                    + " type=" + DanpungStandard.clamp(type, -1, 255) + " lanes=" + DanpungStandard.clamp(lanes, 0, 8)
                    + " exit=" + DanpungStandard.clamp(exit, 0, 2) + " side=" + side + " mode=" + mode
                    + " m=" + DanpungStandard.clamp(meters, -1, 99999999) + " li=" + DanpungStandard.clamp(link, -1, 65535)
                    + " si=" + DanpungStandard.clamp(setIndex, -1, 65535) + " why=" + why;
            int sequence;
            synchronized (LINE) {
                int generation = DanpungLog.generation();
                if (generation != lineGeneration) {
                    lineGeneration = generation;
                    lastLine = null;
                }
                if (body.equals(lastLine)) return false;
                lastLine = body;
                lineSequence = lineSequence >= 99999999 ? 1 : lineSequence + 1;
                sequence = lineSequence;
            }
            String text = "hudjv v=1 seq=" + sequence + " " + body;
            if ("cp".equals(source)) DanpungLane.note(source, text);
            else Log.i(DanpungLane.TAG, DanpungLane.stamp() + " src=" + source + " " + text);
            return true;
        } catch (Throwable ignored) {
            return false; // diagnostics only
        }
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
        synchronized (LINE) {
            lineSequence = 0; lineGeneration = 0; lastLine = null; clusterClass = null; clusterCall = null;
            stockBlocked = false; stockWindowStart = Long.MIN_VALUE; stockWindowCount = 0;
        }
        failForTest = false; setForTest = null; useSetForTest = false;
    }
}
