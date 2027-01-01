package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

import android.app.ActivityManager;
import android.content.Context;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.util.List;

public final class DanpungCpLaneSet {
    static final String KEY = "persist.danpung.cp.lanes";
    private static final int[] CACHE_CLOCK = new int[0];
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
    // Java holds the Binder references and lends Rust a single backing array.
    private static final int STORE = 73, ROUTE = 74, SHOWN = 75, APPLY_CHECK = 195, FINISH = 77, HINT = 78;
    // The first state word is the initialization marker. An empty session
    // must not trigger a native load just to inspect or discard nothing.
    private static final int INITIALIZED = 10;
    private static final int BUFFER = 96, LENGTH = BUFFER + 36;
    private static final int[] sets = new int[BUFFER + 40 + MAX_SETS * 4 * MAX_LANES];
    private static DanpungCpTurn.LaneHint currentHint;
    // Rust stores the in-flight ticket and physical blank obligation with
    // the route. Only the actual Android object identities remain here.
    private static final int SETTLE = 118, ENCODE = 119, ROLES = 94, TICKET = 95;
    private static WeakReference<Object> blankOwner, shownOwner;
    // Identity only. No input, activity or packet is retained for a read.
    // Change it after each commit, even when the new route has the same index.
    private static volatile Object revision = new Object();
    private static Object scope;
    private static WeakReference<Object> lastOwner;
    private static WeakReference<int[]> pendingStatus, directStatus;
    private static Object directRevision;
    private static WeakReference<Object> pendingCluster;
    // cp_lanes cache.
    private static long enabledAt;
    private static boolean enabledValid, enabledValue;
    // Cache only the cluster field. Packet getters are shared with DanpungCpRoute.

    private DanpungCpLaneSet() { }

    private static boolean matches(WeakReference<Object> ref, Object owner) {
        return owner == null ? ref == null : ref != null && ref.get() == owner;
    }

    private static void bind(Object owner) {
        WeakReference<Object> ref = owner == null ? null : lastOwner;
        blankOwner = (sets[ROLES] & 1) != 0 ? ref : null;
        shownOwner = (sets[ROLES] & 2) != 0 ? ref : null;
    }

    private static boolean liveScope() {
        return scope != null && scope == DanpungCpTurn.laneScope();
    }

    private static void retire() {
        revision = new Object();
        boolean had = exchange(FINISH, 0, 0) == 1;
        currentHint = null;
        blankOwner = shownOwner = lastOwner = null;
        pendingStatus = directStatus = null;
        pendingCluster = null;
        directRevision = null;
        if (had) summary(RECV_NONE, -1, 0, ACT_SESSION, 0, null);
    }

    private static synchronized Object begin() {
        Object next = DanpungCpTurn.laneScope();
        if (next != scope) {
            retire();
            scope = next;
        }
        return scope == null ? null : revision;
    }

    private static synchronized boolean current(int ticket) {
        return liveScope() && ticket > 0 && sets[TICKET] == ticket;
    }

    private static void peerTime(int at,long value) {
        sets[at]=(int)value;
        sets[at+1]=(int)(value>>>32);
    }

    private static synchronized int settle(Object owner, Object target, int ticket, int outcome, long before) {
        if (!liveScope()) return 0;
        if (outcome==3) {
            long after=DanpungGuide.peerTime(DanpungGuide.CP);
            peerTime(0,before);
            peerTime(2,after);
            outcome|=cluster(owner)==target?32:48;
        }
        if (exchange(SETTLE,ticket,outcome)!=1) return 0;
        bind(owner);
        return sets[8];
    }

    /** persist.danpung.cp.lanes: 0 = off, anything else (or unset) on, cached 2 s; a failed read is on. */
    static synchronized boolean enabled() {
        try {
            long now = SystemClock.elapsedRealtime();
            if (!enabledValid || DLanesBridge.guidance(176,CACHE_CLOCK,now,enabledAt)!=0) {
                enabledValue = SystemProperties.getInt(KEY, 1) != 0;
                enabledAt = now;
                enabledValid = true;
            }
            return enabledValue;
        } catch (Throwable t) {
            return true;
        }
    }

    /** u.Ak (private NavigationCluster) read from the instance handed to route(); the Field is cached, the value never is. */
    static Object cluster(Object owner) {
        try { return DanpungCpStandard.field(owner,"Ak"); }
        catch (Throwable missing) { return null; }
    }

    private static final byte[] NO_BYTES = new byte[0];
    // The native group record includes the cumulative header, lane ordinal
    // and a single 18-word row. Only a successful whole group can be sent.
    static int parse(Object group, int[] data, int[] info) {
        info[I_RECV] = RECV_NONE;
        int[] frame = null;
        try {
            int n = DanpungCpRoute.number(group, "getItemCnt");
            info[I_ITEMS] = n;
            int limit = DLanesBridge.guidance(122, info, n, 0);
            if (limit != 0) return limit < 0 ? WHY_READ : limit;
            frame = new int[29];
            System.arraycopy(info,0,frame,0,I_SIZE);
            for (int i = 0; i < n; i++) {
                Object entry = DanpungCpRoute.item(group,i);
                if (entry == null) return WHY_READ;
                int top = frame[8] = DanpungCpRoute.number(entry,"getItemId");
                // Do not read component or text payloads, even for diagnostics.
                boolean bytes = (top == 1 || top == 2)
                        && DanpungCpRoute.number(entry,"getItemParamType") == TYPE_BYTES;
                byte[] blob = bytes ? (byte[])DanpungCpRoute.call(entry,"getItemByteArray") : null;
                frame[9] = bytes ? (blob == null ? -1 : 0) : -2;
                int lane = frame[10];
                int result = DLanesBridge.cpLaneRecord(blob == null ? NO_BYTES : blob, frame);
                if (result < 0) return WHY_READ;
                if ((result & 32) != 0)
                    DanpungCpInput.laneRaw(lane,frame[15],frame[16],frame,19,frame[17],
                            frame,22,frame[18],(result & 64) != 0);
                if ((result & 31) != 0) return result & 31;
                if ((result & 64) != 0) {
                    System.arraycopy(frame,11,data,4*lane,4);
                    DanpungCpInput.lane(lane,frame[15],frame[17],frame[18]);
                }
            }
            frame[I_LANES] = frame[10];
            return 0;
        } catch (Throwable t) {
            return WHY_READ;
        } finally {
            if (frame != null) System.arraycopy(frame,0,info,0,I_SIZE);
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
            DanpungCpInput.record(10,recv,bound,sets[6],sets[7],lanes,act,why,
                    info==null?0:info[I_UNK],info==null?-1:info[I_UID],
                    info==null?-1:info[I_ULEN],info==null?0:info[I_WID]);
        } catch (Throwable ignored) { }
    }

    /**
     * u.applyLanes when no type-13 lane group was found: group is getItemGroup(), status/arrow0..2 the stock
     * v10..v13 arrays. Returns the lane count to show now (the stock frame build, DanpungLane.packCarPlayLanes, cpGate and
     * updateLaneInfo follow), or -1: stored only, rejected, off or not for the current index. Never 0, so a
     * 0x5204 alone never clears the cluster.
     */
    public static int collect(Object group, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
        try {
            Object before = begin();
            if (before == null) return -1;
            DanpungCpRoute.laneGuidance(group);
            if (!enabled()) {
                logged(-1, 0, ACT_OFF);
                return -1;
            }
            int[] data = new int[4 * MAX_LANES], info = new int[I_SIZE];
            info[I_UID] = -1; info[I_ULEN] = -1;
            int why = group == null ? WHY_READ : parse(group, data, info);
            DanpungCpTurn.LaneHint hint;
            Object owner;
            synchronized (DanpungCpLaneSet.class) {
                if (revision!=before) return -1;
                hint=currentHint;
                owner=lastOwner==null?null:lastOwner.get();
            }
            if (hint!=null && !hint.live(owner)) hint=null;
            int ret=store(why,data,info,status,arrow0,arrow1,arrow2,before,owner,hint);
            if (ret>0 && owner!=null) {
                try { DanpungJunction.route(owner); } catch (Throwable ignored) { }
            }
            return ret;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int application(int phase, int facts) {
        peerTime(0,DanpungGuide.peerTime(DanpungGuide.CP));
        return exchange(APPLY_CHECK,phase,facts);
    }

    private static synchronized boolean direct(int[] status, Object target, int phase) {
        if (phase == -1 && begin() == null) return false;
        if (!liveScope()) return false;
        Object owner = lastOwner == null ? null : lastOwner.get();
        boolean match = status != null && directStatus != null && directStatus.get() == status;
        boolean current = phase == -1 ? status != null : match && directRevision == revision;
        boolean ready = target != null && cluster(owner) == target;
        int result = application(phase,4 | (current ? 1 : 0) | (ready ? 2 : 0));
        if (phase == -1 && result == 2) {
            directStatus = new WeakReference<int[]>(status);
            directRevision = revision;
        }
        if (match && (phase == 0 || phase == 2 || result != 2)) {
            directStatus = null;
            directRevision = null;
        }
        if (phase == 2 && result == 2) bind(owner);
        return result == 2;
    }

    /** v6 is the stock type-13 group. Only the byte-form path used collect.
     * Check v10 (per-call identity) and u.Ak before encoding and after cpGate.
     * The actual updateLaneInfo call remains on the stock path. */
    public static boolean allowApply(Object group,int[] status,Object target,int phase) {
        try {
            if (group != null) return direct(status, target, phase);
            Object owner;
            int action;
            synchronized(DanpungCpLaneSet.class) {
                if (!liveScope()) return false;
                owner=lastOwner==null?null:lastOwner.get();
                boolean same=status!=null && pendingStatus!=null && pendingStatus.get()==status;
                boolean ready=target!=null && (pendingCluster==null ||
                        (pendingCluster.get()==target && cluster(owner)==target));
                action=application(phase,(same?1:0)|(ready?2:0));
                if(action<=0)return false;
                if((action&4)!=0){pendingStatus=null;pendingCluster=null;}
                if((action&1)!=0)shownOwner=null;
            }
            if((action&1)!=0 && owner!=null) DanpungJunction.route(owner);
            return (action&2)!=0;
        } catch(Throwable ignored) { return false; }
    }

    /** Only the success edge of updateLaneInfo may publish or arm replay.
     * Null means the OEM threw. The hook rethrows that exact exception. */
    public static void finishApply(Object group,int[] status,Object target,byte[] frame) {
        try {
            if (!allowApply(group,status,target,frame==null?0:2) || frame==null) return;
            DanpungLane.cpDelivered(target,frame);
            DanpungCpTurn.extraSent(target,frame);
        } catch(Throwable ignored) { }
    }

    private static synchronized int store(int why, int[] data, int[] info, int[] status, int[] arrow0, int[] arrow1, int[] arrow2,
            Object before, Object owner, DanpungCpTurn.LaneHint hint) {
        Object target=why==0?cluster(owner):null;
        boolean live=target!=null;
        int plan=DLanesBridge.guidance(194,new int[]{revision==before && liveScope()?1:0,lastOwner!=null?1:0,live?1:0},STORE,why);
        if(plan<=0)return -1;
        revision=new Object();
        int recv = info[I_RECV], lanes = info[I_LANES];
        sets[0] = recv;
        sets[1] = lanes;
        sets[2] = why;
        sets[3] = (plan >> 1) & 1;
        sets[BUFFER] = status == null ? 0 : status.length;
        sets[BUFFER + 1] = arrow0 == null ? 0 : arrow0.length;
        sets[BUFFER + 2] = arrow1 == null ? 0 : arrow1.length;
        sets[BUFFER + 3] = arrow2 == null ? 0 : arrow2.length;
        System.arraycopy(data, 0, sets, BUFFER + 4, 4 * MAX_LANES);
        writeHint(hint);
        int action = exchange(STORE, SystemClock.elapsedRealtime(), 0);
        if (action < 0) return -1;
        if (action == ACT_REJECT || action == ACT_LATE) {
            summary(recv, -1, why == 0 ? lanes : 0, action, sets[8], info);
            return -1;
        }
        if (action == ACT_APPLY) {
            pendingStatus=new WeakReference<int[]>(status);
            pendingCluster=target==null?null:new WeakReference<Object>(target);
            System.arraycopy(sets, BUFFER, status, 0, lanes);
            System.arraycopy(sets, BUFFER + MAX_LANES, arrow0, 0, lanes);
            System.arraycopy(sets, BUFFER + 2 * MAX_LANES, arrow1, 0, lanes);
            System.arraycopy(sets, BUFFER + 3 * MAX_LANES, arrow2, 0, lanes);
            bind(owner);
        }
        summary(recv, sets[1], lanes, action, 0, info);
        return action == ACT_APPLY ? lanes : -1;
    }

    static int boundHint(int bound, int linked, boolean hasItem10, int arrow) {
        int result = DLanesBridge.guidance(HINT, new int[] {bound, linked, hasItem10 ? arrow : 0}, 0, 0);
        return result > 0 ? result : 0;
    }

    static int[] readRoute(Object message) {
        int[] entry = new int[6 + 256];
        java.util.Arrays.fill(entry, 0, 5, FAILED);
        try {
            Object group = DanpungCpRoute.call(message, "getItemGroup");
            int n = DanpungCpRoute.number(group, "getItemCnt");
            int selected = DLanesBridge.guidance(123, new int[0], n, 0);
            if (selected <= 0) return null;
            for (int i = 0; i < n; ++i) {
                Object item = DanpungCpRoute.item(group, i);
                if (item == null) continue;
                int field = DanpungCpRoute.number(item, "getItemId");
                if (field < 0 || field >= 32 || (selected & (1 << field)) == 0) continue;
                int[] values = null;
                try {
                    if (DanpungCpRoute.integerType(DanpungCpRoute.number(item, "getItemParamType")))
                        values = (int[]) DanpungCpRoute.call(item, "getItemIntArray");
                } catch (Throwable ignored) { }
                int count = values == null ? 0 : values.length;
                if (values != null && count <= entry.length - 6)
                    System.arraycopy(values, 0, entry, 6, count);
                if (DLanesBridge.guidance(120, entry, field, count) != 1) return null;
            }
        } catch (Throwable ignored) { return null; }
        return java.util.Arrays.copyOf(entry, 5);
    }

    /**
     * e.handleMessage after the stock u.c(Object) for 0x5201: owner is that u, message the update. Acts only
     * when state, index, total or shown changed, or a set for the current index arrived since the last action,
     * or a prior physical blank frame for this owner/route generation still awaits confirmed sendLane delivery.
     */
    public static void route(Object owner, Object message) {
        Object before = begin();
        if (before == null || DanpungCpTurn.isRejectedRouteDispatch(owner, message)) return;
        try {
            if (enabled()) {
                int[] fields = readRoute(message);
                if (fields==null || revision!=before) return;
                DanpungCpTurn.LaneHint hint = DanpungCpTurn.laneHint(owner, message);
                if (hint != null && !hint.live(owner)) hint = null;
                int[] plan;
                int effects;
                Object receipt;
                synchronized (DanpungCpLaneSet.class) {
                    int grant=DLanesBridge.guidance(194,new int[]{revision==before && liveScope()?1:0},ROUTE,fields[0]);
                    if (grant<=0) return;
                    revision=new Object();
                    if ((grant&4)!=0) DLanesBridge.sessionEnd();
                    if ((grant&2)!=0) DLanesBridge.sessionStart();
                    DLanesBridge.sessionHealthy();
                    plan=decide(owner,fields,SystemClock.elapsedRealtime(),hint);
                    receipt=revision;
                    effects=sets[9];
                }
                // Never take the lane monitor or invoke a cluster from inside
                // the set table. A nested delivery can already own this label.
                if ((effects & 9) != 0) {
                    Object target=cluster(owner);
                    synchronized (DanpungLane.class) {
                        if (revision!=receipt || !liveScope()) return;
                        if ((effects & 8) != 0) {
                            DanpungResend.forget(DanpungGuide.CP);
                            DanpungGuide.recordLaneOutput(DanpungGuide.CP, DanpungGuide.CP.cluster, 0);
                        }
                        if ((effects & 1) != 0 && revision==receipt) DanpungGuide.cpDistanceInvalidate(target);
                    }
                }
                if (plan != null) perform(owner, plan);
            }
        } catch (Throwable ignored) { }
        try { 
            DanpungJunction.route(owner);
        } catch (Throwable ignored) { }
    }

    static synchronized int[] shownSet(Object expectedOwner) {
        if (expectedOwner != null && !matches(shownOwner,expectedOwner)) return null;
        if (!enabled() || !liveScope()) return null;
        if (exchange(SHOWN, 0, 0) <= 0) return null;
        return java.util.Arrays.copyOfRange(sets, BUFFER, BUFFER + sets[LENGTH]);
    }

    /** The per-delivery ticket may be consumed once, even across re-entrant Binder calls. */
    private static int[] decide(Object owner, int[] fields, long now, DanpungCpTurn.LaneHint hint) {
        currentHint = hint;
        int replacement = 0;
        if (owner != null && !matches(lastOwner,owner)) {
            if (lastOwner != null) {
                Object target = cluster(owner);
                replacement = target != null && target == cluster(lastOwner.get()) ? 48 : 16;
            }
            lastOwner = new WeakReference<Object>(owner);
        }
        System.arraycopy(fields, 0, sets, 0, 4);
        sets[4] = fields.length > 4 ? fields[4] : FAILED;
        writeHint(hint);
        sets[7] = replacement | (matches(blankOwner, owner) ? 1 : 0) | (matches(shownOwner, owner) ? 2 : 0);
        int action = exchange(ROUTE, now, 0);
        if (action < 0) return null;
        bind(owner);
        // Copy the plan before calling the cluster. A Binder callback can
        // re-enter shownSet() and replace the same native response buffer.
        int n = sets[LENGTH];
        int[] out = n == 0 ? null : new int[action == ACT_SEND ? 81 : n];
        if (out != null) System.arraycopy(sets, BUFFER, out, 0, n);
        int effects = sets[9];
        if ((effects & 4) != 0) currentHint = null;
        if ((effects & 8) != 0) {
            pendingStatus = directStatus = null;
            pendingCluster = null;
            directRevision = null;
        }
        return out;
    }

    static byte[] compose(int[] plan) {
        int reason = DLanesBridge.guidance(ENCODE, plan, 0, 0);
        if (reason < 0) return null;
        byte[] out = new byte[81];
        byte[] before = DanpungLog.on() ? new byte[81] : null;
        for (int i = 0; i < out.length; ++i) {
            out[i] = (byte)(plan[i] >>> 8);
            if (before != null) before[i] = (byte)plan[i];
        }
        if (reason > 0 && reason != 9) DanpungLog.cpStop(8, reason);
        if (before != null) DanpungLane.capture("cp", "u.applyLanes", 6, before,
                java.util.Arrays.equals(out, before) ? null : out, "");
        return out;
    }

    /** Binder calls stay outside the table monitor. */
    private static void perform(Object owner, int[] plan) {
        int act = plan[0], ticket = plan[1], lanes = plan[2], bound = plan[3];
        boolean deferred = act != ACT_SEND && plan[4] != 0;
        Object cluster = cluster(owner);
        if (!current(ticket)) return;
        long peer=DanpungGuide.peerTime(DanpungGuide.CP);
        int outcome;
        byte[] gated = null;
        if (cluster == null) {
            outcome = 8;
        } else if (act == ACT_END) {
            boolean allowed = deferred ? !DanpungGuide.clearSuperseded(DanpungGuide.CP) : DanpungLane.cpClearBegin(cluster);
            if (allowed && deferred) DanpungGuide.cpDeferredLabelOff(cluster);
            boolean sent = allowed && current(ticket) && cluster(owner)==cluster
                    && DanpungLane.sendLane(cluster, DanpungLane.clearFrame(null), false);
            outcome = sent ? 3 : allowed ? 2 : 4;
        } else {
            byte[] out = act == ACT_SEND ? compose(plan) : DanpungLane.clearFrame(null);
            if (out == null) { settle(owner,cluster,ticket,0,peer); return; }
            DanpungCpInput.frameBytes(out, -1);
            if (deferred) {
                if (!DanpungGuide.phoneSuperseded(DanpungGuide.CP)) {
                    gated = out;
                    DanpungResend.forget(DanpungGuide.CP);
                    DanpungGuide.recordLaneOutput(DanpungGuide.CP, cluster, 0);
                }
            } else gated = DanpungLane.cpGate(cluster, out);
            DanpungCpInput.frameBytes(out, gated == null ? 0 : 1);
            boolean sent = gated != null && current(ticket) && cluster(owner)==cluster
                    && DanpungLane.sendLane(cluster, gated, false);
            outcome = sent ? 3 : gated != null ? 2 :
                    act == ACT_CLEAR && DanpungGuide.phoneSuperseded(DanpungGuide.CP) ? 4 : 0;
        }
        int effects = settle(owner,cluster,ticket,outcome,peer);
        if (effects == 0) return;
        if ((effects & 16) != 0) DanpungLane.cpDelivered(cluster,gated);
        if ((effects & 32) != 0) DanpungResend.forget(DanpungGuide.CP);
        if ((effects & 64) != 0) DanpungGuide.recordLaneOutput(DanpungGuide.CP, cluster, 0);
        if ((effects & 128) != 0 && !DanpungGuide.clearSuperseded(DanpungGuide.CP))
            DanpungGuide.endPhoneOutput(DanpungGuide.CP, null);
        logged(bound, lanes, effects & 15);
    }

    private static synchronized void logged(int bound, int lanes, int act) {
        summary(RECV_NONE, bound, lanes, act, 0, null);
    }

    /** u.disconnected entry and a source change: forget every set and the route state. The stock code sends its own blank. */
    public static void sessionEnd() {
        try {
            synchronized (DanpungCpLaneSet.class) {
                DLanesBridge.sessionEnd();
                retire();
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
        return DLanesBridge.guidance(124, new int[1], KEY_POPUP.equals(top) ? 1 : 0,
                CARPLAY_SCREEN.equals(below) ? 1 : 0) == 1;
    }
}
