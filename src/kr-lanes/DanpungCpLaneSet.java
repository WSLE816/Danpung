package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

import android.app.ActivityManager;
import android.content.Context;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.List;

public final class DanpungCpLaneSet {
    static final String KEY = "persist.danpung.cp.lanes";
    static final long CACHE_MS = 2000L;
    static final int MAX_LANES = 8, MAX_ANGLES = 3, MAX_BLOB = 4096, MAX_ITEMS = 64, MAX_SETS = 8;
    static final int TYPE_BYTES = 11;
     
    /** Stage 10 act=. */
    static final int ACT_HOLD = 0, ACT_APPLY = 1, ACT_SEND = 2, ACT_CLEAR = 3, ACT_END = 4, ACT_SESSION = 5,
            ACT_REJECT = 6, ACT_OFF = 7, ACT_LATE = 8, ACT_SKIP = 9, ACT_NOCLUSTER = 10;
    /** Stage 10 why= (whole-message rejects; 0 = none). */
    static final int WHY_LANES = 1, WHY_ANGLES = 2, WHY_BLOB = 3, WHY_ITEMS = 4, WHY_SHORT = 5, WHY_OVERRUN = 6,
            WHY_TRAILING = 7, WHY_NOARROW = 8, WHY_POSITION = 9, WHY_TYPE = 10, WHY_READ = 11, WHY_INVALID = 12,
            WHY_FULL = 13, WHY_WIDTH = 14, WHY_DUPLICATE = 15;
    /** Parse info slots. */
    private static final int I_RECV = 0, I_WHY = 1, I_UNK = 2, I_UID = 3, I_ULEN = 4, I_WID = 5, I_LANES = 6, I_ITEMS = 7, I_SIZE = 8;
    /** recv= values besides an index: no id 1 item, or an id 1 item that is not a 1/2/4-byte unsigned value. */
    static final int RECV_NONE = -1, RECV_BAD = 65536;
    private static final int FAILED = Integer.MIN_VALUE;

    // The first ten words carry one request and its result. Rust owns
    // index binding, step deadlines and the eight sets' generations.
    // Raw arrow rows and Android object identities remain under this lock.
    private static final int STORE = 73, ROUTE = 74, SHOWN = 75, RECEIPT = 76, FINISH = 77, HINT = 78;
    // The first state word is the initialization marker. An empty session
    // must not trigger a native load just to inspect or discard nothing.
    private static final int INITIALIZED = 10;
    private static final int[] sets = new int[96];
    private static final int[][] rows = new int[MAX_SETS][4 * MAX_LANES];
    private static DanpungCpTurn.LaneHint currentHint;
    private static int routeEpoch;
    // Pending physical blank frame (ACT_CLEAR / ACT_END) scoped to owner and routeEpoch until sendLane confirms delivery.
    private static int pendingBlankAct, pendingBlankBound = -1, pendingBlankGen;
    private static boolean pendingBlankLogicalCleared;
    private static WeakReference<Object> pendingBlankOwner;
    // Confirmed physical cluster occupancy: true only after a non-empty lane frame reached the cluster.
    private static boolean clusterHasLanes;
    private static WeakReference<Object> clusterHasLanesOwner;
    // Tracks whether DanpungGuide.CP logical lane state was already cleared while a physical blank remains owed.
    private static boolean guideLogicalCleared;
    // Last observed route owner u so collect() can check u.Ak != null before taking ACT_APPLY.
    private static boolean hasOwner;
    private static WeakReference<Object> lastOwner;
    // cp_lanes cache.
    private static long enabledAt;
    private static boolean enabledValid, enabledValue;
    // Cache only the cluster field. Packet getters are shared with DanpungCpRoute.
    private static Class<?> ownerClass;
    private static Field ownerCluster;

    private DanpungCpLaneSet() { }

    private static void clearPendingBlank() {
        pendingBlankAct = 0;
        pendingBlankBound = -1;
        pendingBlankGen = 0;
        pendingBlankLogicalCleared = false;
        pendingBlankOwner = null;
    }

    private static boolean clusterHasLanesFor(Object owner) {
        if (!clusterHasLanes) return false;
        if (owner == null) return clusterHasLanesOwner == null;
        Object co = clusterHasLanesOwner == null ? null : clusterHasLanesOwner.get();
        return co != null && co == owner;
    }

    private static void markClusterLanes(Object owner) {
        clusterHasLanes = true;
        clusterHasLanesOwner = owner == null ? null : new WeakReference<Object>(owner);
    }

    private static void clearClusterLanes() {
        clusterHasLanes = false;
        clusterHasLanesOwner = null;
    }

    private static boolean applyClusterReady() {
        boolean owned;
        Object o;
        synchronized (DanpungCpLaneSet.class) {
            owned = hasOwner;
            o = lastOwner == null ? null : lastOwner.get();
        }
        if (!owned) return true;
        return o != null && cluster(o) != null;
    }

    /** persist.danpung.cp.lanes: 0 = off, anything else (or unset) on, cached 2 s; a failed read is on. */
    static synchronized boolean enabled() {
        try {
            long now = SystemClock.elapsedRealtime();
            if (!enabledValid || now < enabledAt || now - enabledAt >= CACHE_MS) {
                enabledValue = SystemProperties.getInt(KEY, 1) != 0;
                enabledAt = now;
                enabledValid = true;
            }
            return enabledValue;
        } catch (Throwable t) {
            return true;
        }
    }

    /** Host and DEX tests: forget everything. */
    static synchronized void resetForTest() {
        java.util.Arrays.fill(sets, 0);
        currentHint = null;
        clearPendingBlank();
        clearClusterLanes();
        guideLogicalCleared = false;
        hasOwner = false;
        lastOwner = null;
        routeEpoch = 0;
        enabledValid = false;
        ownerClass = null; ownerCluster = null;
    }

    /** u.Ak (private NavigationCluster) read from the instance handed to route(); the Field is cached, the value never is. */
    private static Object cluster(Object owner) {
        try {
            if (owner == null) return null;
            Field field;
            synchronized (DanpungCpLaneSet.class) {
                if (ownerClass != owner.getClass()) {
                    Field f = owner.getClass().getDeclaredField("Ak");
                    f.setAccessible(true);
                    ownerCluster = f;
                    ownerClass = owner.getClass();
                }
                field = ownerCluster;
            }
            return field.get(owner);
        } catch (Throwable t) {
            return null;
        }
    }

    // Top-level LaneGuidanceIndex. The inner TLV rows are decoded only by DLanes.
    private static int guidanceIndex(byte[] bytes) {
        if (bytes == null || bytes.length != 1 && bytes.length != 2 && bytes.length != 4) return RECV_BAD;
        int value = 0;
        for (byte b : bytes) value = (value << 8) | (b & 255);
        return value >= 0 && value <= 65535 ? value : RECV_BAD;
    }

    private static void unknown(int[] info, int itemId, int length) {
        if (info[I_UNK]++ == 0) {
            info[I_UID] = itemId < 0 || itemId > 65535 ? 65535 : itemId;
            info[I_ULEN] = length;
        }
    }

    // Rust returns a full row, stage-11 values and per-blob observations.
    // Only a completed row enters the private frame. A rejected message is
    // never stored, even if an earlier lane was valid.
    private static int readLane(byte[] blob, int[] data, int lane, int[] info, int[] scratch) {
        if (scratch == null) return WHY_READ;
        int why = DLanesBridge.cpLaneRecord(blob, scratch);
        if (why < 0) return WHY_READ;
        if (scratch[14] > 0) {
            if (info[I_UNK] == 0) {
                info[I_UID] = scratch[15];
                info[I_ULEN] = scratch[16];
            }
            info[I_UNK] += scratch[14];
        }
        info[I_WID] |= scratch[17];
        if (why == 0 || why == WHY_NOARROW || why == WHY_INVALID)
            DanpungCpInput.laneRaw(lane, scratch[4], scratch[5], scratch, 8, scratch[6],
                    scratch, 11, scratch[7], why == 0);
        if (why == 0) {
            System.arraycopy(scratch, 0, data, 4 * lane, 4);
            DanpungCpInput.lane(lane, scratch[4], scratch[6], scratch[7]);
        }
        return why;
    }

    /**
     * The whole message, or nothing: on a WHY code no lane of it is kept. Top-level ids 0 (component) and 3
     * (text) are skipped without reading them; 1 is the LaneGuidanceIndex (1/2/4-byte unsigned, at most
     * 65535); every 2 is one lane blob. Other ids are counted.
     */
    static int parse(Object group, int[] data, int[] info) {
        info[I_RECV] = RECV_NONE;
        try {
            int n = DanpungCpRoute.number(group, "getItemCnt");
            info[I_ITEMS] = n;
            if (n < 0) return WHY_READ;
            if (n > MAX_ITEMS) return WHY_ITEMS;
            boolean indexed = false;
            int[] scratch = null;
            int lanes = 0;
            for (int i = 0; i < n; i++) {
                Object entry = DanpungCpRoute.item(group, i);
                if (entry == null) return WHY_READ;
                int top = DanpungCpRoute.number(entry, "getItemId");
                if (top == 0 || top == 3) continue;
                if (top != 1 && top != 2) { unknown(info, top, -1); continue; }
                boolean blobType = DanpungCpRoute.number(entry, "getItemParamType") == TYPE_BYTES;
                byte[] blob = blobType ? (byte[]) DanpungCpRoute.call(entry, "getItemByteArray") : null;
                if (blob != null && blob.length > MAX_BLOB) return WHY_BLOB;
                if (top == 1) {
                    if (indexed) return WHY_DUPLICATE;
                    indexed = true;
                    info[I_RECV] = guidanceIndex(blob);
                    continue;
                }
                if (!blobType) return WHY_TYPE;
                if (blob == null) return WHY_READ;
                if (lanes == MAX_LANES) return WHY_LANES;
                if (lanes == 0) scratch = DLanesBridge.cpLaneBuffer();
                int why = readLane(blob, data, lanes, info, scratch);
                if (why != 0) return why;
                lanes++;
            }
            info[I_LANES] = lanes;
            return 0;
        } catch (Throwable t) {
            return WHY_READ;
        }
    }

    private static int exchange(int op, long now, int tag) {
        if (sets[INITIALIZED] == 0 && op != STORE && op != ROUTE) return 0;
        int action = DLanesBridge.guidance(op, sets, now, tag);
        if (action < 0) {
            // No stored layout may reappear on a later re-enable.
            java.util.Arrays.fill(sets, 0);
            currentHint = null;
        }
        return action;
    }

    private static void writeHint(DanpungCpTurn.LaneHint candidate) {
        boolean valid = candidate != null && candidate == currentHint;
        sets[5] = valid ? candidate.linked : -1;
        sets[6] = valid ? candidate.arrow : 0;
    }

    private static void summary(int recv, int bound, int lanes, int act, int why, int[] info) {
        try {
            if (!DanpungLog.metrics()) return;
            DanpungCpInput.emit(10, " recv=" + recv + " bound=" + bound + " cur=" + sets[6] + " stored=" + sets[7]
                    + " lanes=" + lanes + " act=" + act + " why=" + why
                    + " unk=" + (info == null ? 0 : Math.min(info[I_UNK], 65535))
                    + " uid=" + (info == null ? -1 : info[I_UID])
                    + " ulen=" + (info == null ? -1 : info[I_ULEN])
                    + " wid=" + (info == null ? 0 : info[I_WID]));
        } catch (Throwable ignored) { }
    }

    /**
     * u.applyLanes when no type-13 lane group was found: group is getItemGroup(), status/arrow0..2 the stock
     * v10..v13 arrays. Returns the lane count to show now (the stock frame build, DanpungLane.cp, cpGate and
     * updateLaneInfo follow), or -1: stored only, rejected, off or not for the current index. Never 0, so a
     * 0x5204 alone never clears the cluster.
     */
    public static int collect(Object group, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
        try {
            DanpungCpRoute.laneGuidance(group); 
            if (!enabled()) {
                logged(-1, 0, ACT_OFF);
                return -1;
            }
            int[] data = new int[4 * MAX_LANES], info = new int[I_SIZE];
            info[I_UID] = -1; info[I_ULEN] = -1;
            int why = group == null ? WHY_READ : parse(group, data, info);
            boolean canApply = why == 0 && applyClusterReady();
            DanpungCpTurn.LaneHint hint;
            Object routeOwner;
            synchronized (DanpungCpLaneSet.class) {
                hint = currentHint;
                routeOwner = lastOwner == null ? null : lastOwner.get();
            }
            if (hint != null && !hint.live(routeOwner)) hint = null;
            int ret = store(why, data, info, status, arrow0, arrow1, arrow2, canApply, hint);
            if (ret > 0) {
                Object owner;
                synchronized (DanpungCpLaneSet.class) {
                    owner = lastOwner == null ? null : lastOwner.get();
                }
                if (owner != null) {
                    try { DanpungJunction.route(owner); } catch (Throwable ignored) { }
                }
            }
            return ret;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Called from u.applyLanes when cpGate suppresses an ACT_APPLY frame before updateLaneInfo runs. */
    public static void applyAborted() {
        Object owner = null;
        synchronized (DanpungCpLaneSet.class) {
            if (exchange(RECEIPT, ACT_APPLY, 0) == 1) {
                clearClusterLanes();
                owner = lastOwner == null ? null : lastOwner.get();
            }
        }
        if (owner != null) {
            try { DanpungJunction.route(owner); } catch (Throwable ignored) { }
        }
    }

    private static synchronized int store(int why, int[] data, int[] info, int[] status, int[] arrow0, int[] arrow1, int[] arrow2, boolean canApply, DanpungCpTurn.LaneHint hint) {
        int recv = info[I_RECV], lanes = info[I_LANES];
        sets[0] = recv;
        sets[1] = lanes;
        sets[2] = why;
        sets[3] = canApply && lanes > 0 && status != null && arrow0 != null && arrow1 != null && arrow2 != null
                && status.length >= lanes && arrow0.length >= lanes && arrow1.length >= lanes && arrow2.length >= lanes ? 1 : 0;
        writeHint(hint);
        int action = exchange(STORE, SystemClock.elapsedRealtime(), 0);
        if (action < 0) return -1;
        if (action == ACT_REJECT || action == ACT_LATE) {
            summary(recv, -1, why == 0 ? lanes : 0, action, sets[8], info);
            return -1;
        }
        System.arraycopy(data, 0, rows[sets[0]], 0, 4 * MAX_LANES);
        if (action == ACT_APPLY) {
            for (int k = 0; k < lanes; k++) {
                status[k] = data[4 * k]; arrow0[k] = data[4 * k + 1]; arrow1[k] = data[4 * k + 2]; arrow2[k] = data[4 * k + 3];
            }
            status[0] |= sets[4] << DanpungLane.CP_HINT_SHIFT;
            clearPendingBlank();
            markClusterLanes(lastOwner == null ? null : lastOwner.get());
            guideLogicalCleared = false;
        }
        summary(recv, sets[1], lanes, action, 0, info);
        return action == ACT_APPLY ? lanes : -1;
    }

    static int boundHint(int bound, int linked, boolean hasItem10, int arrow) {
        int result = DLanesBridge.guidance(HINT, new int[] {bound, linked, hasItem10 ? arrow : 0}, 0, 0);
        return result > 0 ? result : 0;
    }

    private static boolean integerType(int t) {
        return t == 0 || t == 1 || t == 2 || t == 4 || t == 5 || t == 6 || t == 8 || t == 9;
    }

    private static int scalar(Object entry, int maximum) {
        try {
            if (!integerType(DanpungCpRoute.number(entry, "getItemParamType"))) return FAILED;
            int[] values = (int[]) DanpungCpRoute.call(entry, "getItemIntArray");
            if (values == null || values.length != 1 || values[0] < 0 || values[0] > maximum) return FAILED;
            return values[0];
        } catch (Throwable t) {
            return FAILED;
        }
    }

    private static int listHead(Object entry, int maximum) {
        try {
            if (!integerType(DanpungCpRoute.number(entry, "getItemParamType"))) return FAILED;
            int[] values = (int[]) DanpungCpRoute.call(entry, "getItemIntArray");
            if (values == null || values.length == 0 || values.length > 256) return FAILED;
            for (int value : values) if (value < 0 || value > maximum) return FAILED;
            return values[0];
        } catch (Throwable ignored) {
            return FAILED;
        }
    }

    static int[] readRoute(Object message) {
        int[] out = {FAILED, FAILED, FAILED, FAILED, FAILED};
        int seen = 0;
        boolean badState = false, badLane = false, badStep = false;
        try {
            if (message == null) return out;
            Object group = DanpungCpRoute.call(message, "getItemGroup");
            if (group == null) return out;
            int n = Math.min(DanpungCpRoute.number(group, "getItemCnt"), 256);
            for (int i = 0; i < n; i++) {
                Object entry = DanpungCpRoute.item(group, i);
                if (entry == null) continue;
                int field = DanpungCpRoute.number(entry, "getItemId");
                if (field == 1) {
                    int v = scalar(entry, 3);
                    if ((seen & 1) != 0 || v == FAILED) badState = true;
                    else { seen |= 1; out[0] = v; }
                } else if (field >= 16 && field <= 18) {
                    int idx = field - 15, bit = 1 << idx;
                    int v = scalar(entry, field == 18 ? 1 : 65535);
                    if ((seen & bit) != 0 || v == FAILED) badLane = true;
                    else { seen |= bit; out[idx] = v; }
                } else if (field == 13) {
                    int v = listHead(entry, 65535);
                    if ((seen & 16) != 0 || v == FAILED) badStep = true;
                    else { seen |= 16; out[4] = v; }
                }
            }
        } catch (Throwable ignored) { }
        if (badState) out[0] = FAILED;
        if (badLane) { out[1] = FAILED; out[2] = FAILED; out[3] = FAILED; }
        if (badStep) out[4] = FAILED;
        return out;
    }

    /**
     * e.handleMessage after the stock u.c(Object) for 0x5201: owner is that u, message the update. Acts only
     * when state, index, total or shown changed, or a set for the current index arrived since the last action,
     * or a prior physical blank frame for this owner/route generation still awaits confirmed sendLane delivery.
     */
    public static void route(Object owner, Object message) {
        if (DanpungCpTurn.isRejectedRouteDispatch(owner, message)) return;
        try {
            if (enabled()) {
                int[] fields = readRoute(message);
                if (fields[0] == 0) DLanesBridge.sessionEnd();
                else if (fields[0] == 1) DLanesBridge.sessionStart();
                DLanesBridge.sessionHealthy();
                DanpungCpTurn.LaneHint hint = DanpungCpTurn.laneHint(owner, message);
                if (hint != null && !hint.live(owner)) hint = null;
                int[] plan = decide(owner, fields, SystemClock.elapsedRealtime(), hint);
                if (plan != null) perform(owner, plan);
            }
        } catch (Throwable ignored) { }
        try { 
            DanpungJunction.route(owner);
        } catch (Throwable ignored) { }
    }

    static synchronized int[] shownSet() {
        if (!enabled()) return null;
        int action = exchange(SHOWN, 0, 0);
        if (action == 2) return new int[] {-1, sets[1]};
        if (action != 1) return null;
        int n = sets[2];
        int[] out = new int[2 + 4 * n];
        out[0] = n;
        out[1] = sets[1];
        System.arraycopy(rows[sets[0]], 0, out, 2, 4 * n);
        return out;
    }

    private static boolean pendingBlankMatches(Object owner) {
        if (pendingBlankAct == 0 || pendingBlankGen != routeEpoch) return false;
        if (owner == null) return pendingBlankOwner == null;
        Object po = pendingBlankOwner == null ? null : pendingBlankOwner.get();
        return po != null && po == owner;
    }

    private static void armPendingBlank(Object owner, int act, int bound) {
        pendingBlankAct = act;
        pendingBlankBound = bound;
        pendingBlankGen = routeEpoch;
        pendingBlankLogicalCleared = false;
        pendingBlankOwner = owner == null ? null : new WeakReference<Object>(owner);
    }

    private static int[] blankPlan(int act, int tag, int bound) {
        return new int[] {act, tag, 0, bound, (pendingBlankLogicalCleared || guideLogicalCleared) ? 1 : 0};
    }

    private static synchronized int[] decide(int[] fields, long now) {
        return decide(null, fields, now, null);
    }

    /** plan = {act, slot generation or blank epoch, lanes, bound, 4 * MAX_LANES words}; null = nothing to do. */
    private static synchronized int[] decide(Object owner, int[] fields, long now, DanpungCpTurn.LaneHint hint) {
        currentHint = hint;
        if (owner != null) {
            hasOwner = true;
            lastOwner = new WeakReference<Object>(owner);
        }
        if (pendingBlankAct != 0 && !pendingBlankMatches(owner)) clearPendingBlank();
        if (clusterHasLanes && !clusterHasLanesFor(owner)) clearClusterLanes();
        boolean pending = pendingBlankMatches(owner);
        boolean occupied = clusterHasLanesFor(owner);
        boolean wasCleared = (pending && pendingBlankLogicalCleared) || guideLogicalCleared;
        System.arraycopy(fields, 0, sets, 0, 4);
        sets[4] = fields.length > 4 ? fields[4] : FAILED;
        writeHint(hint);
        sets[7] = (pending ? 1 : 0) | (occupied ? 2 : 0);
        int action = exchange(ROUTE, now, 0);
        if (action < 0) return null;
        if ((sets[9] & 1) != 0) DanpungGuide.cpDistanceInvalidate(owner == null ? null : cluster(owner));
        if ((sets[9] & 2) != 0) {
            routeEpoch++;
            clearPendingBlank();
            if ((sets[9] & 4) != 0) currentHint = null;
            if (pending || occupied) {
                armPendingBlank(owner, ACT_CLEAR, -1);
                pendingBlankLogicalCleared = wasCleared;
            }
        }
        if (action == ACT_SEND) {
            int[] plan = new int[4 + 4 * MAX_LANES];
            plan[0] = ACT_SEND; plan[1] = sets[3]; plan[2] = sets[2]; plan[3] = sets[1];
            System.arraycopy(rows[sets[0]], 0, plan, 4, 4 * MAX_LANES);
            plan[4] |= sets[4] << DanpungLane.CP_HINT_SHIFT;
            return plan;
        }
        if (action == ACT_SKIP && pendingBlankMatches(owner))
            return blankPlan(pendingBlankAct, pendingBlankGen, pendingBlankBound);
        if (action == ACT_END || action == ACT_CLEAR) {
            int bound = action == ACT_END ? -1 : sets[1];
            armPendingBlank(owner, action, bound);
            pendingBlankLogicalCleared = action == ACT_END ? wasCleared : guideLogicalCleared;
            return blankPlan(action, routeEpoch, bound);
        }
        return null;
    }

    static byte[] frame(int lanes, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
        byte[] f = new byte[0x51];
        f[0] = (byte) 0xf1;
        f[1] = (byte) lanes;
        for (int k = 0; k < lanes; k++) {
            f[3 + k] = (byte) status[k];
            f[19 + 3 * k] = (byte) arrow0[k];
            f[20 + 3 * k] = (byte) arrow1[k];
            f[21 + 3 * k] = (byte) arrow2[k];
        }
        return f;
    }

    /** Outside the monitor: the cluster call is a binder transaction. */
    private static void perform(Object owner, int[] plan) {
        int act = plan[0], tag = plan[1], lanes = plan[2], bound = plan[3];
        boolean deferredLogicalClear = (act == ACT_CLEAR || act == ACT_END) && plan.length > 4 && plan[4] != 0;
        Object cluster = cluster(owner);
        if (cluster == null) {
            synchronized (DanpungCpLaneSet.class) {
                // Not shown: the next 0x5201 tries again even when nothing in it changed.
                if (act == ACT_SEND) exchange(RECEIPT, ACT_SEND, tag);
                if ((act == ACT_CLEAR || act == ACT_END) && pendingBlankAct == act && pendingBlankGen == tag) {
                    pendingBlankLogicalCleared = true;
                    guideLogicalCleared = true;
                }
                // For ACT_CLEAR / ACT_END, pendingBlank and clusterHasLanes stay armed until confirmed delivery or takeover.
                summary(RECV_NONE, bound, lanes, ACT_NOCLUSTER, 0, null);
            }
            if (act == ACT_CLEAR) {
                DanpungResend.forget(DanpungGuide.CP);
                DanpungGuide.sent(DanpungGuide.CP, null, 0, 0);
            } else if (act == ACT_END) {
                DanpungResend.forget(DanpungGuide.CP);
                if (!DanpungGuide.clearSuperseded(DanpungGuide.CP)) DanpungGuide.end(DanpungGuide.CP, null);
            }
            return;
        }
        if (act == ACT_END) {
            boolean sent = false;
            boolean allowed;
            if (deferredLogicalClear) {
                allowed = !DanpungGuide.clearSuperseded(DanpungGuide.CP);
                if (allowed) {
                    DanpungGuide.cpDeferredLabelOff(cluster);
                    sent = DanpungLane.sendLane(cluster, DanpungLane.clearFrame(null), false);
                }
            } else {
                allowed = DanpungLane.cpClearBegin(cluster);
                if (allowed) sent = DanpungLane.sendLane(cluster, DanpungLane.clearFrame(null), false);
            }
            synchronized (DanpungCpLaneSet.class) {
                if (sent || !allowed) {
                    if (pendingBlankAct == ACT_END && pendingBlankGen == tag) clearPendingBlank();
                    if (clusterHasLanesFor(owner)) clearClusterLanes();
                    guideLogicalCleared = false;
                } else {
                    if (pendingBlankAct == ACT_END && pendingBlankGen == tag) pendingBlankLogicalCleared = true;
                    guideLogicalCleared = true;
                }
            }
            logged(bound, 0, allowed ? (sent ? ACT_END : ACT_SKIP) : ACT_SKIP);
            return;
        }
        byte[] out;
        if (act == ACT_SEND) {
            int[] status = new int[MAX_LANES], a0 = new int[MAX_LANES], a1 = new int[MAX_LANES], a2 = new int[MAX_LANES];
            for (int k = 0; k < lanes; k++) {
                status[k] = plan[4 + 4 * k]; a0[k] = plan[5 + 4 * k]; a1[k] = plan[6 + 4 * k]; a2[k] = plan[7 + 4 * k];
            }
            out = frame(lanes, status, a0, a1, a2);
            DanpungLane.cp(out, status, a0, a1, a2);
        } else {
            out = DanpungLane.clearFrame(null);
        }
        DanpungCpInput.frameBytes(out, -1);
        boolean superseded = false;
        byte[] gated;
        if (act == ACT_CLEAR && deferredLogicalClear) {
            superseded = DanpungGuide.phoneSuperseded(DanpungGuide.CP);
            if (superseded) {
                gated = null;
            } else {
                DanpungResend.forget(DanpungGuide.CP);
                DanpungGuide.sent(DanpungGuide.CP, cluster, 0, 0);
                gated = out;
            }
        } else {
            gated = DanpungLane.cpGate(cluster, out);
        }
        DanpungCpInput.frameBytes(out, gated == null ? 0 : 1);
        boolean sent = gated != null && DanpungLane.sendLane(cluster, gated, false);
        if (act == ACT_SEND) {
            if (gated != null && !sent) {
                DanpungResend.forget(DanpungGuide.CP);
                DanpungGuide.sent(DanpungGuide.CP, cluster, 0, 0);
            }
            synchronized (DanpungCpLaneSet.class) {
                if (sent) {
                    clearPendingBlank();
                    markClusterLanes(owner);
                    guideLogicalCleared = false;
                } else {
                    if (gated != null) guideLogicalCleared = true;
                    exchange(RECEIPT, ACT_SEND, tag);
                }
            }
        } else if (act == ACT_CLEAR) {
            if (!superseded) superseded = gated == null && DanpungGuide.phoneSuperseded(DanpungGuide.CP);
            synchronized (DanpungCpLaneSet.class) {
                if (sent || superseded) {
                    if (pendingBlankAct == ACT_CLEAR && pendingBlankGen == tag) clearPendingBlank();
                    if (clusterHasLanesFor(owner)) clearClusterLanes();
                    guideLogicalCleared = false;
                } else if (gated != null) {
                    if (pendingBlankAct == ACT_CLEAR && pendingBlankGen == tag) pendingBlankLogicalCleared = true;
                    guideLogicalCleared = true;
                }
            }
        }
        logged(bound, lanes, sent ? act : ACT_SKIP);
    }

    private static synchronized void logged(int bound, int lanes, int act) {
        summary(RECV_NONE, bound, lanes, act, 0, null);
    }

    /** u.disconnected entry and a source change: forget every set and the route state. The stock code sends its own blank. */
    public static void sessionEnd() {
        DLanesBridge.sessionEnd();
        try {
            synchronized (DanpungCpLaneSet.class) {
                boolean had = exchange(FINISH, 0, 0) == 1 || pendingBlankAct != 0 || clusterHasLanes;
                currentHint = null;
                clearPendingBlank();
                clearClusterLanes();
                guideLogicalCleared = false;
                hasOwner = false;
                lastOwner = null;
                routeEpoch++;
                if (had) summary(RECV_NONE, -1, 0, ACT_SESSION, 0, null);
            }
        } catch (Throwable ignored) { }
        try { 
            DanpungJunction.sessionEnd();
        } catch (Throwable ignored) { }
    }

    // 기기 선택 팝업 바로 아래에 이미 CarPlay 화면이 있으면 중복으로 화면을 띄우지 않는다.

    /** Top activity class of the device popup that key 279 opens. */
    static final String KEY_POPUP = "com.daudio.app.phoneprojection.wireless.popup.WirelessAlertDialogActivity";
    /** The CarPlay screen, the class the stock check compares the top task with. */
    static final String CARPLAY_SCREEN = "com.daudio.app.dipo.ui.DipoActivity";
    /** ppowner 49 in the log filter (fixed text). */
    static final String POPUP_TAG = "DanpungPPOwner", POPUP_KEPT = "cp key popup kept";

    /** Hook: true = skip the stock raise (the popup sits on the CarPlay screen), false = stock. Never throws. */
    public static boolean keepPopup(Context context) {
        try {
            if (context == null) return false;
            ActivityManager am = (ActivityManager) context.getSystemService("activity");
            if (am == null) return false;
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(2);
            if (tasks == null || tasks.size() < 2) return false;
            if (!popupOverCarPlay(topClass(tasks.get(0)), topClass(tasks.get(1)))) return false;
            DanpungLog.i(POPUP_TAG, POPUP_KEPT);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String topClass(ActivityManager.RunningTaskInfo task) {
        if (task == null || task.topActivity == null) return null;
        return task.topActivity.getClassName();
    }

    /** The decision table: the popup on top and the CarPlay screen right under it. */
    static boolean popupOverCarPlay(String top, String below) {
        if (!KEY_POPUP.equals(top)) return false;
        return CARPLAY_SCREEN.equals(below);
    }
}
