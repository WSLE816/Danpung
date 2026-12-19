package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

import android.app.ActivityManager;
import android.content.Context;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

public final class DanpungCpLaneSet {
    static final String KEY = "persist.danpung.cp.lanes";
    static final long CACHE_MS = 2000L;
    static final int MAX_LANES = 8, MAX_ANGLES = 3, MAX_BLOB = 4096, MAX_ITEMS = 64, MAX_SETS = 8;
    static final int TYPE_BYTES = 11;
     
    static final long STEP_WAIT_MS = 1000L;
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
    private static int z0;

    // Route state from 0x5201; -1 = not read since the last session start.
    private static int state = -1, cur = -1, total = -1, shown = -1;
    private static boolean seen, dirty;
    
    private static int step = -1;
    private static long stepAt;
    private static boolean stepDue;
    // Stored sets. index >= 0 bound index, -1 waiting for the next 0x5201; temp = arrived without an index.
    // dirty: route() must act on the next 0x5201 even when nothing in it changed (a set for cur, or a set to bind).
    private static final boolean[] used = new boolean[MAX_SETS], temp = new boolean[MAX_SETS];
    private static final int[] index = new int[MAX_SETS], gens = new int[MAX_SETS], count = new int[MAX_SETS];
    
    // 슬롯 세대의 첫 표시에서 한 번 결정한다. 0 역시 래치한 결과다.
    private static final int[] hints = new int[MAX_SETS];
    private static DanpungCpTurn.LaneHint currentHint;
    private static final long[] active = new long[MAX_SETS];
    private static final int[][] rows = new int[MAX_SETS][4 * MAX_LANES];
    // generation: last stored set; displayed: generation on the cluster (0 none); routeGen: generation at the last 0x5201.
    private static int generation, displayed, routeGen, routeEpoch;
    // Pending physical blank frame (ACT_CLEAR / ACT_END) scoped to owner and routeEpoch until sendLane confirms delivery.
    private static int pendingBlankAct, pendingBlankBound = -1, pendingBlankGen;
    private static boolean pendingBlankLogicalCleared;
    private static WeakReference<Object> pendingBlankOwner;
    // Confirmed physical cluster occupancy: true only after a non-empty lane frame reached the cluster.
    private static boolean clusterHasLanes;
    private static WeakReference<Object> clusterHasLanesOwner;
    // Tracks whether DanpungGuide.CP logical lane state was already cleared while a physical blank remains owed.
    private static boolean guideLogicalCleared;
    // Generation committed by ACT_APPLY so applyAborted() rolls back only an aborted apply.
    private static int appliedGen;
    // Last observed route owner u so collect() can check u.Ak != null before taking ACT_APPLY.
    private static boolean hasOwner;
    private static WeakReference<Object> lastOwner;
    // cp_lanes cache.
    private static long enabledAt;
    private static boolean enabledValid, enabledValue;
    // Reflection caches: Method/Field objects only, never an OEM instance.
    private static Class<?> groupClass, itemClass, ownerClass;
    private static Method groupCount, groupItem, itemId, itemType, itemInts, itemBytes;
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
        clearStore();
        clearPendingBlank();
        clearClusterLanes();
        guideLogicalCleared = false;
        appliedGen = 0;
        hasOwner = false;
        lastOwner = null;
        state = -1; cur = -1; total = -1; shown = -1;
        seen = false; dirty = false; displayed = 0; generation = 0; routeGen = 0; routeEpoch = 0;
        step = -1; stepAt = 0; stepDue = false;
        enabledValid = false;
        groupClass = null; itemClass = null; ownerClass = null; ownerCluster = null;
    }

    private static int number(Object value) {
        return ((Integer) value).intValue();
    }

    private static synchronized void bindGroup(Class<?> c) throws Exception {
        if (groupClass == c) return;
        groupCount = c.getMethod("getItemCnt");
        groupItem = c.getMethod("getObjItem", int.class);
        groupClass = c;
    }

    private static synchronized void bindItem(Class<?> c) throws Exception {
        if (itemClass == c) return;
        itemId = c.getMethod("getItemId");
        itemType = c.getMethod("getItemParamType");
        itemInts = c.getMethod("getItemIntArray");
        itemBytes = c.getMethod("getItemByteArray");
        itemClass = c;
    }

    private static int items(Object group) throws Exception {
        bindGroup(group.getClass());
        return number(groupCount.invoke(group));
    }

    private static Object item(Object group, int position) throws Exception {
        bindGroup(group.getClass());
        return groupItem.invoke(group, Integer.valueOf(position));
    }

    private static int id(Object item) throws Exception {
        bindItem(item.getClass());
        return number(itemId.invoke(item));
    }

    private static int type(Object item) throws Exception {
        bindItem(item.getClass());
        return number(itemType.invoke(item));
    }

    /** Only after type(item) == 11: the OEM getter logs an error for other types. */
    private static byte[] bytes(Object item) throws Exception {
        bindItem(item.getClass());
        return (byte[]) itemBytes.invoke(item);
    }

    private static int[] ints(Object item) throws Exception {
        bindItem(item.getClass());
        return (int[]) itemInts.invoke(item);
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

    private static int u16(byte[] b, int at) {
        return ((b[at] & 255) << 8) | (b[at + 1] & 255);
    }

    /** Big-endian value of width 1, 2 or 4; signed sign-extends by the width. */
    static int value(byte[] b, int at, int width, boolean signed) {
        if (width == 1) return signed ? b[at] : b[at] & 255;
        if (width == 2) return signed ? (short) u16(b, at) : u16(b, at);
        return ((b[at] & 255) << 24) | ((b[at + 1] & 255) << 16) | ((b[at + 2] & 255) << 8) | (b[at + 3] & 255);
    }

    private static void unknown(int[] info, int itemId, int length) {
        if (info[I_UNK]++ == 0) {
            info[I_UID] = itemId < 0 || itemId > 65535 ? 65535 : itemId;
            info[I_ULEN] = length;
        }
    }

    private static int[] head(int[] values, int n) {
        if (n == 0) return null;
        int[] out = new int[n];
        System.arraycopy(values, 0, out, 0, n);
        return out;
    }

    /**
     * One lane blob: inner big-endian TLVs (u16 length including the 4-byte header, u16 id). Ids 0 position
     * (at most once, value unused), 1 status (unsigned, once), 2 angle and 3 highlight angle (signed by width,
     * each at most three). Widths 1, 2, 4; unknown ids are counted, not read. Returns a WHY code or 0 and writes
     * the four cpLane words at data[4 * lane].
     */
    static int lane(byte[] blob, int[] data, int lane, int[] info) {
        int p = 0, status = -1, positions = 0, position = -1, na = 0, nh = 0;
        int[] angles = new int[MAX_ANGLES], highlights = new int[MAX_ANGLES];
        while (p < blob.length) {
            if (blob.length - p < 4) return WHY_TRAILING;
            int length = u16(blob, p), inner = u16(blob, p + 2);
            if (length < 4) return WHY_SHORT;
            if (length > blob.length - p) return WHY_OVERRUN;
            int at = p + 4, width = length - 4;
            p += length;
            if (inner > 3) { unknown(info, inner, length); continue; }
            if (width != 1 && width != 2 && width != 4) return WHY_WIDTH;
            info[I_WID] |= width;
            switch (inner) {
                case 0:
                    if (++positions > 1) return WHY_POSITION;
                    position = value(blob, at, width, false); // stage 11 only, never a decision
                    break;
                case 1:
                    if (status != -1) return WHY_DUPLICATE;
                    status = value(blob, at, width, false);
                    if (status < 0) status = ((z0 - 1) >>> 1);
                    break;
                case 2:
                    if (na == MAX_ANGLES) return WHY_ANGLES;
                    angles[na++] = value(blob, at, width, true);
                    break;
                default:
                    if (nh == MAX_ANGLES) return WHY_ANGLES;
                    highlights[nh++] = value(blob, at, width, true);
                    break;
            }
        }
        int[] row = na + nh == 0 ? null : DanpungLane.cpLane(new int[] {1, 0, 0, 0}, head(angles, na), head(highlights, nh), status);
        boolean valid = row != null && row.length >= 4 && (row[0] & DanpungLane.CP_INFO) != 0 && (row[0] & DanpungLane.CP_INVALID) == 0;
        
        DanpungCpInput.laneRaw(lane, status, position, angles, na, highlights, nh, valid);
        if (na + nh == 0) return WHY_NOARROW;
        if (!valid) return WHY_INVALID;
        System.arraycopy(row, 0, data, 4 * lane, 4);
        DanpungCpInput.lane(lane, status, na, nh);
        return 0;
    }

    /**
     * The whole message, or nothing: on a WHY code no lane of it is kept. Top-level ids 0 (component) and 3
     * (text) are skipped without reading them; 1 is the LaneGuidanceIndex (1/2/4-byte unsigned, at most
     * 65535); every 2 is one lane blob. Other ids are counted.
     */
    static int parse(Object group, int[] data, int[] info) {
        info[I_RECV] = RECV_NONE;
        try {
            int n = items(group);
            info[I_ITEMS] = n;
            if (n < 0) return WHY_READ;
            if (n > MAX_ITEMS) return WHY_ITEMS;
            boolean indexed = false;
            int lanes = 0;
            for (int i = 0; i < n; i++) {
                Object entry = item(group, i);
                if (entry == null) return WHY_READ;
                int top = id(entry);
                if (top == 0 || top == 3) continue;
                if (top != 1 && top != 2) { unknown(info, top, -1); continue; }
                boolean blobType = type(entry) == TYPE_BYTES;
                byte[] blob = blobType ? bytes(entry) : null;
                if (blob != null && blob.length > MAX_BLOB) return WHY_BLOB;
                if (top == 1) {
                    if (indexed) return WHY_DUPLICATE;
                    indexed = true;
                    int w = blob == null ? 0 : blob.length;
                    int v = w == 1 || w == 2 || w == 4 ? value(blob, 0, w, false) : -1;
                    info[I_RECV] = v >= 0 && v <= 65535 ? v : RECV_BAD;
                    continue;
                }
                if (!blobType) return WHY_TYPE;
                if (blob == null) return WHY_READ;
                if (lanes == MAX_LANES) return WHY_LANES;
                int why = lane(blob, data, lanes, info);
                if (why != 0) return why;
                lanes++;
            }
            info[I_LANES] = lanes;
            return 0;
        } catch (Throwable t) {
            return WHY_READ;
        }
    }

    private static void clearStore() {
        currentHint = null;
        for (int k = 0; k < MAX_SETS; k++) {
            used[k] = false; temp[k] = false; index[k] = -1; count[k] = 0; gens[k] = 0; active[k] = 0;
        }
    }

    private static void drop(int k) {
        used[k] = false; temp[k] = false; index[k] = -1; count[k] = 0;
    }

    private static int stored() {
        int n = 0;
        for (int k = 0; k < MAX_SETS; k++) if (used[k]) n++;
        return n;
    }

    private static int slotFor(int wanted) {
        for (int k = 0; k < MAX_SETS; k++) if (used[k] && index[k] == wanted) return k;
        return -1;
    }

    private static int freeSlot() {
        for (int k = 0; k < MAX_SETS; k++) if (!used[k]) return k;
        return -1;
    }

    /** Numeric stage-10 line, log switch only. */
    private static void summary(int recv, int bound, int lanes, int act, int why, int[] info) {
        try {
            if (!DanpungLog.metrics()) return;
            DanpungCpInput.emit(10, " recv=" + recv + " bound=" + bound + " cur=" + cur + " stored=" + stored()
                    + " lanes=" + lanes + " act=" + act + " why=" + why
                    + " unk=" + (info == null ? 0 : Math.min(info[I_UNK], 65535))
                    + " uid=" + (info == null ? -1 : info[I_UID])
                    + " ulen=" + (info == null ? -1 : info[I_ULEN])
                    + " wid=" + (info == null ? 0 : info[I_WID]));
        } catch (Throwable ignored) { }
    }

    private static boolean displayable() {
        return seen && state != 0 && shown == 1 && cur >= 0;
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
            if (appliedGen != 0 && displayed == appliedGen) {
                displayed = 0;
                dirty = true;
                appliedGen = 0;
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
        if (why != 0) {
            summary(recv, -1, 0, ACT_REJECT, why, info);
            
            // index is stale now, whether it is shown (recv == cur) or prefetched (recv > cur): forget it. Only for
            // the current index does the next 0x5201 clear the strip (decide: ACT_CLEAR); the shown set of another
            // index stays (CP-7). Every unbound set is older than this reject and would bind to cur, so a reject
            // for cur drops those too. A reject whose index was not read (recv -1 or 65536) changes nothing.
            if (recv >= 0 && recv <= 65535) {
                int slot = slotFor(recv);
                if (slot >= 0) drop(slot);
                if (recv == cur) {
                    for (int k = 0; k < MAX_SETS; k++) if (used[k] && index[k] < 0) drop(k);
                    dirty = true;
                }
            }
            return -1;
        }
        int bound = recv >= 0 && recv <= 65535 ? recv : -1;
        // A set for an index the active route has passed is never stored (it could only be an old maneuver's).
        if (bound >= 0 && seen && state != 0 && cur >= 0 && bound < cur) {
            summary(recv, -1, lanes, ACT_LATE, 0, info);
            return -1;
        }
        int slot = slotFor(bound);
        if (slot < 0) slot = freeSlot();
        if (slot < 0) {
            summary(recv, -1, lanes, ACT_REJECT, WHY_FULL, info);
            return -1;
        }
        used[slot] = true;
        temp[slot] = bound < 0;
        index[slot] = bound;
        count[slot] = lanes;
        active[slot] = SystemClock.elapsedRealtime();
        System.arraycopy(data, 0, rows[slot], 0, 4 * MAX_LANES);
        generation = generation >= 0x3fffffff ? 1 : generation + 1;
        gens[slot] = generation;
        hints[slot] = -1;
        boolean current = bound >= 0 && bound == cur;
        if (canApply && current && displayable() && lanes > 0 && status != null && arrow0 != null && arrow1 != null && arrow2 != null
                && status.length >= lanes && arrow0.length >= lanes && arrow1.length >= lanes && arrow2.length >= lanes) {
            for (int k = 0; k < lanes; k++) {
                status[k] = data[4 * k]; arrow0[k] = data[4 * k + 1]; arrow1[k] = data[4 * k + 2]; arrow2[k] = data[4 * k + 3];
            }
            status[0] |= latchHint(slot, hint) << DanpungLane.CP_HINT_SHIFT;
            clearPendingBlank();
            markClusterLanes(lastOwner == null ? null : lastOwner.get());
            guideLogicalCleared = false;
            displayed = generation;
            appliedGen = generation;
            dirty = false;
            summary(recv, bound, lanes, ACT_APPLY, 0, info);
            return lanes;
        }
        // An unindexed set binds to the index of the very next 0x5201, also one that changes only the distance.
        if (current || bound < 0) dirty = true;
        summary(recv, bound, lanes, ACT_HOLD, 0, info);
        return -1;
    }

    static int boundHint(int bound, int linked, boolean hasItem10, int arrow) {
        return hasItem10 && bound >= 0 && bound == linked && arrow >= 1 && arrow <= 8 ? arrow : 0;
    }

    private static int latchHint(int slot, DanpungCpTurn.LaneHint hint) {
        if (hints[slot] < 0) {
            hints[slot] = hint == null || hint != currentHint ? 0
                    : boundHint(index[slot], hint.linked, true, hint.arrow);
        }
        return hints[slot];
    }

    private static boolean integerType(int t) {
        return t == 0 || t == 1 || t == 2 || t == 4 || t == 5 || t == 6 || t == 8 || t == 9;
    }

    private static int scalar(Object entry, int maximum) {
        try {
            if (!integerType(type(entry))) return FAILED;
            int[] values = ints(entry);
            if (values == null || values.length != 1 || values[0] < 0 || values[0] > maximum) return FAILED;
            return values[0];
        } catch (Throwable t) {
            return FAILED;
        }
    }

    // 순정 v.DV는 item 12 누락 시에도 0이므로 실제 수신을 독립 확인한다.
    static int maneuverLink(Object message) {
        try {
            Object group = message.getClass().getMethod("getItemGroup").invoke(message);
            int n = items(group), link = -1;
            if (n < 1 || n > 256) return -1;
            for (int i = 0; i < n; i++) {
                Object entry = item(group, i);
                if (entry == null || id(entry) != 12) continue;
                if (link >= 0) return -1;
                link = scalar(entry, 65535);
                if (link < 0) return -1;
            }
            return link;
        } catch (Throwable ignored) { return -1; }
    }

    private static int listHead(Object entry, int maximum) {
        try {
            if (!integerType(type(entry))) return FAILED;
            int[] values = ints(entry);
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
            Object group = message.getClass().getMethod("getItemGroup").invoke(message);
            if (group == null) return out;
            int n = Math.min(items(group), 256);
            for (int i = 0; i < n; i++) {
                Object entry = item(group, i);
                if (entry == null) continue;
                int field = id(entry);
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
        if (!enabled() || displayed == 0 || !displayable()) return null;
        int slot = slotFor(cur);
        if (slot < 0 || gens[slot] != displayed || count[slot] <= 0) return null;
        if (stepDue && stepAt - active[slot] > STEP_WAIT_MS) return new int[] {-1, index[slot]};
        int n = Math.min(count[slot], MAX_LANES);
        int[] out = new int[2 + 4 * n];
        out[0] = n;
        out[1] = index[slot];
        System.arraycopy(rows[slot], 0, out, 2, 4 * n);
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
        int newState = fields[0] == FAILED ? state : fields[0];
        int newCur = fields[1] == FAILED ? cur : fields[1];
        int newTotal = fields[2] == FAILED ? total : fields[2];
        int newShown = fields[3] == FAILED ? shown : fields[3];
        int newStep = fields.length > 4 && fields[4] != FAILED ? fields[4] : step;
        boolean changed = !seen || newState != state || newCur != cur || newTotal != total || newShown != shown;
        
        if (step >= 0 && newStep >= 0 && newStep != step) { stepAt = now; stepDue = true; }
        step = newStep;
        boolean due = stepDue && (now - stepAt >= STEP_WAIT_MS || now < stepAt);
        int before = routeGen;
        routeGen = generation;
        if (!changed && !dirty && !due) {
            return pendingBlankMatches(owner) ? blankPlan(pendingBlankAct, pendingBlankGen, pendingBlankBound) : null;
        }
        boolean moved = newCur != cur, shrunk = newTotal != total && newTotal >= 0;
        boolean stepMoved = seen && moved;
        // The index went back (reroute or new route): only a set received since the previous 0x5201 can belong to it.
        boolean back = seen && state != 0 && cur >= 0 && newCur >= 0 && newCur < cur;
        boolean restarted = seen && state == 0 && newState != 0;
        seen = true; dirty = false;
        state = newState; cur = newCur; total = newTotal; shown = newShown;
        if (stepMoved || back || restarted || state == 0) {
            DanpungGuide.cpDistanceInvalidate(owner == null ? null : cluster(owner));
        }
        if (state == 0) {
            boolean had = displayed != 0 || pendingBlankMatches(owner) || clusterHasLanesFor(owner);
            boolean wasCleared = (pendingBlankMatches(owner) && pendingBlankLogicalCleared) || guideLogicalCleared;
            clearStore();
            displayed = 0;
            appliedGen = 0;
            routeEpoch++;
            clearPendingBlank();
            if (!had) return null;
            armPendingBlank(owner, ACT_END, -1);
            pendingBlankLogicalCleared = wasCleared;
            return blankPlan(ACT_END, routeEpoch, -1);
        }
        if (restarted || back) {
            // Downgrade any owed ACT_END to ACT_CLEAR so a newly started Route B never runs cpClearBegin/end(),
            // and keep any owed blank re-armed across routeEpoch++ for newCur < cur reroutes.
            boolean owedBlank = pendingBlankMatches(owner) || clusterHasLanesFor(owner);
            boolean wasCleared = (pendingBlankMatches(owner) && pendingBlankLogicalCleared) || guideLogicalCleared;
            routeEpoch++;
            clearPendingBlank();
            if (owedBlank) {
                armPendingBlank(owner, ACT_CLEAR, -1);
                pendingBlankLogicalCleared = wasCleared;
            }
        }
        for (int k = 0; k < MAX_SETS; k++) {
            if (!used[k] || index[k] < 0) continue;
            if ((moved && (index[k] < cur || temp[k])) || (shrunk && index[k] >= total) || (back && gens[k] <= before)) {
                used[k] = false; temp[k] = false; index[k] = -1; count[k] = 0;
            }
        }
        if (due) {
            
            stepDue = false;
            for (int k = 0; k < MAX_SETS; k++) {
                if (used[k] && (index[k] < 0 || index[k] == cur) && stepAt - active[k] > STEP_WAIT_MS) drop(k);
            }
        }
        if (cur >= 0) {
            for (int k = 0; k < MAX_SETS; k++) {
                if (!used[k] || index[k] >= 0) continue;
                // One set per index: the newer of the bound set and an indexed set for cur stays.
                int other = slotFor(cur);
                if (other >= 0 && gens[other] > gens[k]) { used[k] = false; temp[k] = false; count[k] = 0; continue; }
                if (other >= 0) { used[other] = false; temp[other] = false; index[other] = -1; count[other] = 0; }
                index[k] = cur;
            }
        }
        int slot = displayable() ? slotFor(cur) : -1;
        if (slot >= 0 && count[slot] > 0) {
            if (gens[slot] == displayed) return null;
            // pendingBlank stays armed until perform() confirms physical delivery of ACT_SEND.
            displayed = gens[slot];
            appliedGen = 0;
            active[slot] = now;
            int[] plan = new int[4 + 4 * MAX_LANES];
            plan[0] = ACT_SEND; plan[1] = gens[slot]; plan[2] = count[slot]; plan[3] = index[slot];
            System.arraycopy(rows[slot], 0, plan, 4, 4 * MAX_LANES);
            plan[4] |= latchHint(slot, hint) << DanpungLane.CP_HINT_SHIFT;
            return plan;
        }
        if (displayed == 0) {
            if (pendingBlankMatches(owner)) {
                return blankPlan(pendingBlankAct, pendingBlankGen, pendingBlankBound);
            }
            if (clusterHasLanesFor(owner)) {
                int bound = slot >= 0 ? index[slot] : -1;
                armPendingBlank(owner, ACT_CLEAR, bound);
                pendingBlankLogicalCleared = guideLogicalCleared;
                return blankPlan(ACT_CLEAR, routeEpoch, bound);
            }
            return null;
        }
        displayed = 0;
        appliedGen = 0;
        int bound = slot >= 0 ? index[slot] : -1;
        armPendingBlank(owner, ACT_CLEAR, bound);
        pendingBlankLogicalCleared = guideLogicalCleared;
        return blankPlan(ACT_CLEAR, routeEpoch, bound);
    }

    /** The stock applyLanes frame layout: [0]=0xF1, [1]=n, [3+k]=status low byte, [19+3k+j]=arrow low byte. */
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
                if (act == ACT_SEND && displayed == tag) { displayed = 0; dirty = true; }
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
                    appliedGen = 0;
                } else {
                    if (gated != null) guideLogicalCleared = true;
                    if (displayed == tag) {
                        displayed = 0;
                        dirty = true;
                    }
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
                boolean had = displayed != 0 || stored() > 0 || seen || pendingBlankAct != 0 || clusterHasLanes;
                clearStore();
                clearPendingBlank();
                clearClusterLanes();
                guideLogicalCleared = false;
                appliedGen = 0;
                hasOwner = false;
                lastOwner = null;
                state = -1; cur = -1; total = -1; shown = -1;
                seen = false; dirty = false; displayed = 0; routeGen = generation; routeEpoch++;
                step = -1; stepDue = false;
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
