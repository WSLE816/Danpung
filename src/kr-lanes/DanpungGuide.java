package kr.danpung;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;

import kr.danpung.dnative.DLanesBridge;

public final class DanpungGuide {
    private static final int[] EMPTY = new int[0];
    static final String KEY_AA = "sys.danpung.aa";
    static final String KEY_CP = "sys.danpung.cp";
    static final long STALE_MS = 15000L;
    static final long HEART_MS = 5000L;
    static final int[] OFF = {0xFFFF, 15, 15, 0};

    /** Label owner state of one process role. */
    static final class Label {
        final int[] state=new int[16];
        boolean on, pendingClear, pendingSet;
        int[] last, writing;
        long at;
        Object cluster, lastCluster;

        int step(int event) {
            int result=DLanesBridge.guidance(202,state,now(),event);
            on=(state[0]&1)!=0;
            pendingClear=(state[0]&2)!=0;
            pendingSet=(state[0]&4)!=0;
            at=time(state,3);
            return result;
        }
    }

    /** Writer state of one phone role (aa = GPM, cp = DiPO). */
    // Exposed values are the receipt read by the other OEM callbacks. The
    // record and the cluster identity are protected by DanpungLane.class.
    static final class Pub {
        final String role, key;
        final Label label = new Label();
        final int[] wire = new int[37], writes = new int[128];
        Object cluster;
        boolean pending;

        // Read the Rust receipt directly. No mirrored state to replay over a
        // newer callback. Only the Android Auto hold bit is supplied by GPM.
        int live() { return wire[0]; }
        int lanes() { return wire[1]; }
        boolean shown() { return wire[2]!=0; }
        boolean ended() { return wire[5]!=0; }
        boolean superseded() { return wire[6]!=0; }
        long claimAt() { return time(wire,10); }

        Pub(String role, String key) {
            this.role = role;
            this.key = key;
            reset();
        }

        void reset() {
            java.util.Arrays.fill(wire, 0);
            java.util.Arrays.fill(writes, 0);
            wire[3] = wire[4] = wire[14] = wire[15] = wire[16] = wire[22] = wire[23] = wire[35] = -1;
            cluster = null;
            pending = false;
            releaseLabel(label);
        }
    }

    static void holdAa(boolean hold) { AA.wire[7]=hold?1:0; }

    static long time(int[] w, int i) {
        return ((long)w[i + 1] << 32) | (w[i] & 0xffffffffL);
    }

    static final Pub AA = new Pub("aa", KEY_AA);
    static final Pub CP = new Pub("cp", KEY_CP);
    interface CpDistance {
        int meters(Object route);
    }
    static volatile CpDistance cpDistance;
    /** Host/DEX tests: set to run timers by hand (no Looper). */
    static Handler handler;
    static boolean noHandler;
    private static boolean heartOn;
    private static long remainBroken;
    private static Object remainBrokenCluster;

    private DanpungGuide() {
    }

    static long now() {
        return SystemClock.elapsedRealtime();
    }

    // ------------------------------------------------------------------ phone side (GPM / DiPO)

    /** GPM updateTBTInfo, right before the OEM call: big arrow displayType, display distance, unit. */
    public static void aaTbt(Object cluster, int type, float dist, int unit) {
        tbt(AA, cluster, type, dist, unit);
    }

    /** Production CP tap shares the active maneuver distance with the main arrow. */
    public static void cpTbtRaw(Object cluster, int type, Object route) {
        CpDistance source = cpDistance;
        tbt(CP, cluster, type, source == null ? -1 : source.meters(route), 0);
    }

    static void tbt(Pub p, Object cluster, int type, float dist, int unit) {
        synchronized (DanpungLane.class) {
            tbt0(p, cluster, type, dist, unit);
        }
    }

    private static final int PREFLIGHT=512, TBT=94, CLAIM=95, DETAILED=96, INVALID=97, DISTANCE_OFF=98,
            SENT=99, SKIP=100, END=101, CHECK=102, CLEAR=103, TICK=104;
    private static final int PUBLISH=8, FORCE=16, HEART=32, LOST=64, RETIRED=128, CLEAR_PREVIOUS=256, RESET=512, EXPIRE_RICH=1024;

    private static int step(Pub p, int event, Object cluster, long aux, int extra,
                            int a, int b, int c, int d) {
        int[] w = p.wire;
        int flags = extra | (p == CP ? 1 : 0)
                | (cluster != null && p.cluster != null && cluster != p.cluster ? 2 : 0)
                | (p.label.on ? 4 : 0) | (p.label.pendingClear ? 8 : 0) | (p.label.pendingSet ? 16 : 0);
        if (p == AA && w[17] == 0 && (event == TBT && w[18] == 0 || event == SENT && a > 0 && w[18] != 0)
                && DanpungTurn.copyOwner(w,32)) flags |= 64;
        w[27] = flags; w[28] = a; w[29] = b; w[30] = c; w[31] = d;
        return DLanesBridge.guidance(event, w, now(), aux);
    }

    static void renewAa(long now) { DLanesBridge.guidance(109,AA.wire,now,0); }

    private static boolean output(Pub p, Object cluster, int plan) {
        if (plan <= 0) return plan==0;
        int ticket=p.wire[36];
        Label box = p.label;
        boolean before = box.on;
        int meters = p.wire[35];
        if ((plan & CLEAR_PREVIOUS) != 0) labelOff(box, cluster, p.role, true);
        if (ticket!=p.wire[36]) return false;
        if ((plan & EXPIRE_RICH) != 0) {
            labelOff(box, cluster, p.role);
            if (ticket!=p.wire[36]) return false;
            publish(p, true);
        }
        switch (plan & 7) {
            case 1: label(box, cluster, meters, p.role); break;
            case 2: labelOff(box, cluster, p.role); break;
            case 3: labelOff(box, cluster, p.role, true); break;
            case 4: flushLabel(box, cluster, p.role); break;
            case 5: releaseLabel(box); break;
        }
        if (ticket!=p.wire[36]) return false;
        if ((plan & (PUBLISH | FORCE)) != 0) publish(p, (plan & FORCE) != 0 || box.on != before);
        if ((plan & HEART) != 0) heart();
        return ticket==p.wire[36];
    }

    static long peerTime(Pub p) {
        try {
            String raw = SystemProperties.get(p == AA ? KEY_CP : KEY_AA, "");
            // Place the one sampled peer in the first slot for the checked claim clock.
            int[] h = DanpungMainOwner.pair(218, raw, null, now());
            return h == null || (h[8] & 2) == 0 ? -1 : time(h,4);
        } catch (Throwable ignored) { return -1; }
    }

    // The first genuine turn after the peer has ended can start a new
    // session. A property heartbeat alone cannot reclaim a lane strip.
    private static void update(Pub p, Object cluster, int kind, int a, int b, int c, int d) {
        long peer = peerTime(p);
        int action = step(p, kind, cluster, peer, PREFLIGHT, a, b, c, d);
        if (action < 0) return;
        if ((action & RESET) != 0) releaseLabel(p.label);
        if ((action & RETIRED) != 0) {
            // Retiring the old strip can publish a property before this event.
            // Never finish an interrupted write over a reentrant replacement.
            int ticket = p.wire[36];
            try { output(p, null, action); } catch (Throwable ignored) { }
            if (ticket != p.wire[36]) return;
            action = step(p, kind, cluster, peer, 0, a, b, c, d);
            if (action < 0) return;
        }
        p.cluster = cluster;
        output(p, cluster, action);
    }

    static void tbt0(Pub p, Object cluster, int type, float dist, int unit) {
        try {
            update(p, cluster, TBT, type, meters(dist, unit), 0, 0);
            DanpungResend.poke();
        } catch (Throwable ignored) { }
    }

    static void cpDistanceInvalidate(Object cluster) {
        synchronized (DanpungLane.class) {
            try {
                Object target = cluster == null ? CP.cluster : cluster;
                int plan = step(CP, DISTANCE_OFF, target, 0, 0, 0, 0, 0, 0);
                if (plan < 0 || (plan & 7) != 0 && phoneSuperseded(CP)) return;
                output(CP, target, target == null ? plan & ~7 : plan);
            } catch (Throwable ignored) { }
        }
    }

    public static void richClaim(Object cluster) {
        synchronized (DanpungLane.class) {
            try { update(AA, cluster, CLAIM, 0, 0, 0, 0); }
            catch (Throwable ignored) { richInvalidate0(cluster); }
        }
    }

    static void cpDeferredLabelOff(Object cluster) {
        synchronized (DanpungLane.class) {
            try {
                if (cluster == null || CP.shown() || clearSuperseded(CP)) return;
                labelOff(CP.label, cluster, CP.role, true);
            } catch (Throwable ignored) { }
        }
    }

    /**
     * Exact rich lane-owner metadata. laneCount describes the candidate frame, while n/shown are
     * changed only by recordLaneOutput() after the lane gate actually sends bytes. bt/bd remain the actual main
     * arrow's type/distance. A future lane step with no estimate must pass laneMeters=-1.
     */
    public static void rich(Object cluster, int laneCount, int side, int arrowClass, int laneMeters) {
        synchronized (DanpungLane.class) {
            try { update(AA, cluster, DETAILED, laneCount, side, arrowClass, laneMeters); }
            catch (Throwable ignored) { richInvalidate0(cluster); }
        }
    }

    public static void richInvalidate(Object cluster) {
        synchronized (DanpungLane.class) { richInvalidate0(cluster); }
    }

    static void richInvalidate0(Object cluster) {
        try {
            phoneSuperseded(AA);
            output(AA, cluster == null ? AA.cluster : cluster, step(AA, INVALID, cluster, 0, 0, 0, 0, 0, 0));
        } catch (Throwable ignored) { }
    }

    /** Meters from the cluster display distance: unit 0 m, 1 km; other units (miles, feet) unknown. */
    static int meters(float dist, int unit) {
        return DLanesBridge.guidance(59, EMPTY, Float.floatToRawIntBits(dist), unit);
    }

    /** The receipt starts only after the OEM output call has completed. */
    static void recordLaneOutput(Pub p, Object cluster, int n) {
        try {
            int flags = p == AA && n > 0 && !p.shown() && DanpungStockLanes.enabled() ? 32 : 0;
            int action = step(p, SENT, cluster, n > 0 ? peerTime(p) : -1, flags, n, 0, 0, 0);
            if (action < 0) return;
            p.cluster = cluster;
            output(p, cluster, action);
        } catch (Throwable ignored) { }
    }

    static void skipped(Pub p, Object cluster) {
        try { output(p, cluster, step(p, SKIP, cluster, 0, 0, 0, 0, 0, 0)); }
        catch (Throwable ignored) { }
    }

    static void endPhoneOutput(Pub p, Object cluster) {
        synchronized (DanpungLane.class) {
            try {
                phoneSuperseded(p);
                if (!output(p, cluster==null?p.cluster:cluster, step(p,END,cluster,0,0,0,0,0,0))) return;
                DanpungStandard.releaseHold();
                if (p == AA) DanpungTurn.reset("end");
            } catch (Throwable ignored) { }
        }
    }

    /**
     * Retire stale local output when the other phone process has actually claimed the shared
     * display. A heartbeat can make a hint fresh, but cannot advance its lane timestamp. Keep the
     * release latched when that hint later ages out, including failed-clear/set retries. An actual
     * nonempty lane send, or the first real TBT after an explicit end, can start a new claim. A peer
     * timestamp already observed at our next explicit recordLaneOutput() cannot undo that reclaim. Repeated
     * lane writes by both processes within the same clock millisecond cannot be totally ordered
     * by the existing property format; an unobserved equal timestamp conservatively wins cleanup.
     * Unknown/denied/malformed IPC retains the existing fail-open behaviour.
     */
    private static boolean retire(Pub p, int op, long peer) {
        int action = step(p, op, null, peer, 0, 0, 0, 0, 0);
        if (action < 0) return true;
        try { output(p, null, action); } catch (Throwable ignored) { }
        return (action & RETIRED) != 0;
    }

    static boolean phoneSuperseded(Pub p) {
        synchronized (DanpungLane.class) { return retire(p, CHECK, peerTime(p)); }
    }

    static boolean clearSuperseded(Pub p) {
        synchronized (DanpungLane.class) { return retire(p, CLEAR, peerTime(p)); }
    }

    static boolean labelSuperseded(Label l) {
        return l == AA.label ? phoneSuperseded(AA) : l == CP.label && phoneSuperseded(CP);
    }

    /** Writes the property when a field changed (at most every 250 ms) or when forced (heartbeat, end). */
    static void publish(final Pub p, boolean force) {
        long t = now();
        int[] row = p.writes;
        System.arraycopy(p.wire, 0, row, 5, 5);
        System.arraycopy(p.wire, 12, row, 10, 5);
        row[7] = p.label.on ? 1 : 0;
        row[25] = 0;
        String value = DLanesBridge.line(189, row, t, (force ? 1 : 0) | (p.pending ? 4 : 0));
        int plan = row[25];
        if (plan > 2) {
            p.pending = post(new Runnable() {
                public void run() {
                    synchronized (DanpungLane.class) {
                        p.pending = false;
                        try { publish(p, false); } catch (Throwable ignored) { }
                    }
                }
            }, plan);
            return;
        }
        if (value == null) return;
        // set() and readback can dispatch another guide on this monitor.
        // Only the writer that owns the current row may acknowledge it.
        int serial = row[0], ticket = p.wire[36];
        SystemProperties.set(p.key, value);
        boolean ok = plan != 2 || value.equals(SystemProperties.get(p.key, ""));
        if (ticket != p.wire[36] || serial != row[0]) return;
        DLanesBridge.guidance(106, row, t, ok ? 1 : 0);
        if (plan == 2) DanpungLane.note(p.role, "ipc=" + (ok ? "ok" : "denied") + " key=" + p.key);
        DanpungLane.note(p.role, "pub=" + value);
    }

    static boolean post(Runnable r, long delay) {
        try {
            if (noHandler) return false;
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            return handler.postDelayed(r, delay);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 5 s heartbeat while a phone role is live; writes live=0 after 60 s without a TBT update (AA with a main still kept: HOLD_MS). */
    static void heart() {
        if (heartOn) return;
        heartOn = post(new Runnable() {
            public void run() {
                heartOn = false;
                beat();
            }
        }, HEART_MS);
    }

    static void beat() {
        synchronized (DanpungLane.class) {
            beat0();
        }
    }

    static void beat0() {
        try {
            DanpungAaLink.beat(now()); 
            boolean any = false;
            Pub[] all = {AA, CP};
            for (int i = 0; i < all.length; i++) {
                Pub p = all[i];
                if (phoneSuperseded(p)) continue;
                boolean main = p == AA && DanpungAaLink.mainKept();
                boolean tunnel = (p == CP || main) && DanpungTunnel.tracking(p == CP ? 2 : 1, now());
                int plan = step(p, TICK, p.cluster, DanpungNav.HOLD_MS + DanpungStandard.stood,
                        (main ? 128 : 0) | (tunnel ? 256 : 0), 0, 0, 0, 0);
                if (!output(p, p.cluster, plan)) continue;
                if ((plan & LOST) != 0) {
                    if (main) DanpungAaLink.dropMain();
                    DanpungLane.note(p.role, "guide lost: no TBT for 60 s");
                    endPhoneOutput(p, null);
                }
                if (p.label.pendingClear || p.label.pendingSet) {
                    flushLabel(p.label, p.cluster, p.role);
                    if ((p.label.pendingClear || p.label.pendingSet) && p.label.cluster != null) any = true;
                }
                if (p.live() != 1) continue;
                publish(p, true);
                any = true;
            }
            if (any) heart();
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    // ------------------------------------------------------------------ navi side

    // Keep each Android property read local to the callback. A newer
    // heartbeat from one phone must not erase the other phone's strip.
    // Reply [0..3] = CP and AA live, AA lane count, AA label.
    // [4..8] = AA lane and update clocks, ordered/peer-valid flags.
    // [9..10] = selected property (1 AA, 2 CP) and its lane count.
    static int[] phones(String aa, String cp, long now) {
        int[] h = DanpungMainOwner.pair(218, aa, cp, now);
        return h == null ? null : java.util.Arrays.copyOf(h, 11);
    }

    static void label(Label l,Object cluster,int meters,String role) {
        updateLabel(l,cluster,role,1,meters);
    }

    static void labelOff(Label l,Object cluster,String role) {
        labelOff(l,cluster,role,false);
    }

    static void labelOff(Label l,Object cluster,String role,boolean force) {
        updateLabel(l,cluster,role,force?3:2,0);
    }

    static void releaseLabel(Label l) {
        java.util.Arrays.fill(l.state,0);
        l.on=l.pendingClear=l.pendingSet=false;
        l.writing=l.last=null;
        l.cluster=l.lastCluster=null;
        l.at=0;
    }

    static void flushLabel(Label l,Object cluster,String role) {
        updateLabel(l,cluster,role,4,0);
    }

    // The token is the exact array passed to Binder. A release during
    // updateRemainDis invalidates the return, even for an identical value.
    private static void updateLabel(Label l,Object cluster,String role,int event,int meters) {
        if(labelSuperseded(l))return;
        if(cluster!=null)l.cluster=cluster;
        int[] state=l.state;
        state[9]=meters;
        for(int attempt=0;;attempt++) {
            Object target=l.cluster;
            state[10]=(target!=null?1:0)|(l.lastCluster==target?2:0);
            state[11]=attempt;
            int plan=l.step(event);
            if(plan<0){releaseLabel(l);return;}
            if(plan==0)return;
            if(plan==3){if(target!=null)heart();return;}
            int[] packet=l.writing=java.util.Arrays.copyOfRange(state,12,16);
            boolean ok=call(target,packet,role);
            if(l.writing!=packet)return;
            if(labelSuperseded(l)){
                if(l.writing==packet)releaseLabel(l);
                return;
            }
            if(l.writing!=packet)return;
            l.writing=null;
            state[10]=l.cluster==target?4:0;
            int next=l.step(ok?5:6);
            if(next<0){releaseLabel(l);return;}
            if(ok) {
                l.last=plan==1?packet:null;
                l.lastCluster=plan==1?target:null;
                if(DanpungLog.on())
                    DanpungLane.note(role,plan==2?"remain=off":"remain="+packet[0]+","+packet[1]+","+packet[2]+","+packet[3]+" m="+state[2]);
            }
            if(next!=4){if(next==3)heart();return;}
            event=4;
        }
    }

    static boolean same(int[] a, int[] b) {
        return a != null && java.util.Arrays.equals(a, b);
    }

    static boolean call(Object cluster, int[] v, String role) {
        if (cluster == null) return false;
        long t = now();
        if (remainBrokenCluster == cluster && DLanesBridge.guidance(108, EMPTY, t, remainBroken) != 1) return false;
        try {
            DanpungStandard.remain(cluster,v);
            remainBroken = 0;
            remainBrokenCluster = null;
            return true;
        } catch (Throwable e) {
            remainBroken = t == 0 ? 1 : t;
            remainBrokenCluster = cluster;
            DanpungLane.note(role, "remain disabled 60 s: " + e);
            return false;
        }
    }
}
