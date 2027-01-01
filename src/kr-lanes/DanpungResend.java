package kr.danpung;

import android.os.SystemProperties;
import kr.danpung.dnative.DLanesBridge;

public final class DanpungResend implements Runnable {
    static final long TICK_MS = 1000L;
    static final int AA = 0, CP = 1;
    static final int K_F2 = 1, K_LANE = 2, K_BOX = 3;
    static final int EV_START = 1, EV_STOP = 2, EV_FAIL = 3;
    /** why: 1 blank/clear, 2 guidance not live, 3 no TBT for 60 s, 4 other phone process, 5 newer main writer, 6 cluster gone or changed, 7 failed call, 8 cp_lanes off, 9 AA session stop. */
    static final int WHY_BLANK = 1, WHY_END = 2, WHY_SILENT = 3, WHY_PEER = 4, WHY_OWNER = 5, WHY_CLUSTER = 6,
            WHY_FAIL = 7, WHY_OFF = 8, WHY_SESSION = 9;
    private static final int HOLD = 11, YIELD = 12, SEND = 13, PAUSED = 256;
    private static final int VETO=112, STAMP=113, RESULT=114, MAIN=115, LANES=116, BOX=117;
    private static final DanpungResend TICK = new DanpungResend();

    private static final byte[][] F2 = new byte[2][];
    private static final Object[] F2_CLUSTER = new Object[2];
    // Shared helper in GPM and DiPO. Only the AA slot is tied to an AA policy.
    private static String aaPolicy;
    private static final byte[][] LANE = new byte[2][];
    private static final Object[] LANE_CLUSTER = new Object[2];
    // Per role and output. The Rust record owns interval, quiet time and counter state.
    private static final int[][][] timer = new int[2][3][11];
    static final int[][] TOTAL = new int[2][3];
    private static boolean armed;
    private static int sequence;
    private DanpungResend() { }

    private static int role(DanpungGuide.Pub p) {
        return p == DanpungGuide.CP ? CP : AA;
    }

    private static DanpungGuide.Pub pub(int r) {
        return r == CP ? DanpungGuide.CP : DanpungGuide.AA;
    }

    // Each DiPO sendHud allocates a fresh array. Do not retain the
    // packet if the stock call throws and there is no matching return.
    private static java.lang.ref.WeakReference<byte[]> proposed;

    static void f2Cp(byte[] frame) { record(CP,frame,null,0); }
    static void f2Aa(byte[] frame) { record(AA,frame,null,1); }
    static void returnedCp(Object cluster,byte[] frame) { record(CP,frame,cluster,2); }

    private static void record(int r,byte[] frame,Object cluster,int phase) {
        synchronized (DanpungLane.class) {
            try {
                int len=frame==null?0:frame.length;
                boolean same=proposed!=null && proposed.get()==frame;
                Object live=pub(r).cluster;
                int[] v={len==0?0:frame[0]&255,len,same?1:0,
                        cluster!=null && cluster==live && live==F2_CLUSTER[r]?1:0};
                int plan=DLanesBridge.guidance(200,v,0,phase);
                if(plan==0)return;
                long now=DanpungGuide.now();
                if(r==CP)proposed=null;
                if(plan==2) {
                    F2[r]=null;
                    F2_CLUSTER[r]=live;
                    proposed=new java.lang.ref.WeakReference<byte[]>(frame);
                } else if(plan==3) {
                    if (r==AA)aaPolicy=SystemProperties.get("sys.danpung.nav","");
                    F2[r]=frame.clone();
                    F2_CLUSTER[r]=live;
                    stamp(r,K_F2,now);
                    arm();
                } else dropF2(r,WHY_BLANK,now);
            } catch(Throwable ignored) {
                F2[r]=null;F2_CLUSTER[r]=null;
                if(r==CP)proposed=null;
            }
        }
    }

    /** Android owns the immutable frame copy and the cluster reference. */
    static void lane(DanpungGuide.Pub p, Object cluster, byte[] out) {
        int r=role(p);
        try {
            long now=DanpungGuide.now();
            int[] v={0,DanpungLane.lanes(out),java.util.Arrays.equals(LANE[r],out)?1:0,
                    LANE[r]==null||LANE_CLUSTER[r]==cluster?1:0};
            int plan=DLanesBridge.guidance(200,v,0,3);
            if(plan<=1){dropLane(r,WHY_BLANK,now);return;}
            if(plan==4)dropLane(r,WHY_CLUSTER,now);
            if(plan!=5) {
                LANE[r]=out.clone();
                LANE_CLUSTER[r]=cluster;
                stamp(r,K_LANE,now);
            }
            arm();
        } catch(Throwable ignored) { LANE[r]=null;LANE_CLUSTER[r]=null; }
    }

    /** phoneGate's fail-open branch: that frame goes out unrecorded, so the older record must not be resent. */
    static void forget(DanpungGuide.Pub p) {
        try {
            synchronized (DanpungLane.class) {
                dropLane(role(p), WHY_FAIL, DanpungGuide.now());
            }
        } catch (Throwable ignored) { }
    }

    static void blank(DanpungGuide.Pub p) {
        try {
            synchronized (DanpungLane.class) {
                dropF2(role(p), WHY_BLANK, DanpungGuide.now());
            }
        } catch (Throwable ignored) { }
    }

    /** GPM stop() or the AA session end: nothing of this role is resent. */
    static void session(DanpungGuide.Pub p) {
        try {
            synchronized (DanpungLane.class) {
                int r = role(p);
                long now = DanpungGuide.now();
                dropF2(r, WHY_SESSION, now);
                dropLane(r, WHY_SESSION, now);
            }
        } catch (Throwable ignored) { }
    }

    /** An AA HUD list was sent to the cluster of the current guidance and not blanked since. */
    static boolean hasList() {
        synchronized (DanpungLane.class) { return F2[AA] != null && F2_CLUSTER[AA] == DanpungGuide.AA.cluster; }
    }

    static void poke() {
        try {
            synchronized (DanpungLane.class) {
                if (F2[AA] != null || F2[CP] != null || LANE[AA] != null || LANE[CP] != null) arm();
            }
        } catch (Throwable ignored) { }
    }

    private static void dropF2(int r, int why, long now) {
        if (r==CP) proposed=null;
        F2[r] = null; F2_CLUSTER[r] = null; stamp(r, K_F2, 0);
        end(r, K_F2, why, now);
    }

    private static void dropLane(int r, int why, long now) {
        LANE[r] = null; LANE_CLUSTER[r] = null; stamp(r, K_LANE, 0); stamp(r, K_BOX, 0);
        end(r, K_LANE, why, now);
        end(r, K_BOX, why, now);
    }

    private static void arm() {
        if (!armed) armed = DanpungGuide.post(TICK, TICK_MS);
    }

    // ------------------------------------------------------------------ tick

    @Override
    public void run() {
        try {
            synchronized (DanpungLane.class) {
                armed = false;
                if (tick(DanpungGuide.now())) arm();
            }
        } catch (Throwable ignored) { }
    }

    /** One tick for both roles; true while anything is still to be resent. */
    static boolean tick(long now) {
        boolean any = false;
        for (int r = AA; r <= CP; r++) {
            try {
                byte[] strip=LANE[r];
                if (F2[r]!=null) any |= tickF2(r,veto(r,now),now);
                // A list write can synchronously deliver a newer strip, an
                // end, or the other phone's claim. Never reuse its admission.
                if (strip!=LANE[r]) any |= LANE[r]!=null;
                else if (strip!=null) any |= tickLane(r,veto(r,now),now);
            } catch (Throwable ignored) {
                dropF2(r, WHY_FAIL, now);
                dropLane(r, WHY_FAIL, now);
            }
        }
        return any;
    }

    /** 0, or why this role's output is not ours to repeat now. */
    static int veto(int r, long now) {
        DanpungGuide.Pub p = pub(r);
        boolean held = r==AA && p.wire[7]!=0 && DanpungAaLink.mainKept();
        int why = DLanesBridge.guidance(VETO,p.wire,now,held?DanpungNav.HOLD_MS+DanpungStandard.stood:-1);
        if (why != 0) return why;
        return DanpungGuide.phoneSuperseded(p) ? WHY_PEER : 0;
    }

    private static void stamp(int r, int k, long now) {
        DLanesBridge.guidance(STAMP, timer[r][k - 1], now, 0);
    }

    private static int gate(int r, int k, int flags, int why, long now, long at) {
        int[] w = timer[r][k - 1];
        w[8] = flags;
        w[9] = why;
        return DLanesBridge.guidance(k == K_F2 ? MAIN : k == K_LANE ? LANES : BOX, w, now, at);
    }

    private static boolean repeat(int r, int k, long now) {
        byte[][] frames = k == K_F2 ? F2 : LANE;
        byte[] original = frames[r];
        boolean ok = send(k == K_F2 ? F2_CLUSTER[r] : LANE_CLUSTER[r], original, k == K_F2);
        // The synchronous callback may already have replaced or blanked the list.
        if (frames[r] != original) return false;
        result(r, k, ok ? EV_START : EV_FAIL, ok ? 0 : WHY_FAIL, now);
        return true;
    }

    private static boolean tickF2(int r, int why, long now) {
        boolean policy = r == CP || aaPolicy != null && aaPolicy.equals(SystemProperties.get("sys.danpung.nav", ""));
        boolean owner = why == 0 && policy && DanpungMainOwner.canClear(r == CP ? DanpungMainOwner.CP : DanpungMainOwner.AA);
        Object live = !owner ? null : r == CP ? DanpungGuide.CP.cluster : DanpungAaLink.liveMainCluster();
        Object waiting = owner && live == null && r == AA ? DanpungAaLink.pendingMainCluster() : null;
        int action = gate(r, K_F2, (policy ? 1 : 0) | (owner ? 2 : 0)
                | (live != null && live == F2_CLUSTER[r] ? 4 : 0)
                | (waiting != null && waiting == F2_CLUSTER[r] ? 8 : 0), why, now, 0);
        if (action == HOLD) return true;
        if (action == SEND) return repeat(r, K_F2, now) || F2[r] != null;
        if (action > 0 && (action & PAUSED) != 0) end(r, K_F2, action & 255, now);
        else dropF2(r, action < 0 ? WHY_FAIL : action, now);
        return false;
    }

    private static boolean tickLane(int r, int why, long now) {
        DanpungGuide.Pub p = pub(r);
        Object live = why != 0 ? null : r == CP ? p.cluster : DanpungAaLink.liveLaneCluster();
        int flags = (p.shown() ? 1 : 0) | (p.lanes() > 0 ? 2 : 0) | (p.lanes() == DanpungLane.lanes(LANE[r]) ? 4 : 0)
                | (r == AA || cpLanes() ? 8 : 0) | (live != null && live == LANE_CLUSTER[r] ? 16 : 0);
        if (r == AA && why == 0 && flags == 31 && DanpungStockLanes.yieldToStock(LANE[r])) flags |= 32;
        int action = gate(r, K_LANE, flags, why, now, 0);
        if (action == YIELD) {
            DanpungGuide.recordLaneOutput(p, LANE_CLUSTER[r], 0);
            action = WHY_BLANK;
        }
        if (action != SEND && action != HOLD) {
            dropLane(r, action < 0 ? WHY_FAIL : action, now);
            return false;
        }
        if (action == SEND && !repeat(r, K_LANE, now)) return LANE[r] != null;
        DanpungGuide.Label l = p.label;
        int label = (r == AA && l.on ? 1 : 0) | (l.last != null && !DanpungGuide.same(l.last, DanpungGuide.OFF) ? 2 : 0)
                | (l.lastCluster == LANE_CLUSTER[r] ? 4 : 0) | (l.pendingClear || l.pendingSet ? 0 : 8);
        if (gate(r, K_BOX, label, 0, now, l.at) == SEND && veto(r,now)==0) {
            int[] value = l.last;
            boolean ok = box(l.lastCluster, value);
            if (l.last == value) result(r, K_BOX, ok ? EV_START : EV_FAIL, ok ? 0 : WHY_FAIL, now);
        }
        return true;
    }

    /** persist.danpung.cp.lanes read directly (not under the DanpungCpLaneSet monitor): 0 off, else on. */
    private static boolean cpLanes() {
        try {
            return SystemProperties.getInt(DanpungCpLaneSet.KEY, 1) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean box(Object cluster, int[] v) {
        try {
            DanpungStandard.remain(cluster,v);
            return true;
        } catch (Throwable failed) { return false; }
    }

    /** updateTPTurnListNew or updateLaneInfo with a copy of the recorded bytes. */
    private static boolean send(Object cluster, byte[] frame, boolean f2) {
        try {
            DanpungStandard.writeList(cluster,frame.clone(),f2);
            return true;
        } catch (Throwable failed) { return false; }
    }

    private static void end(int r, int k, int why, long now) {
        result(r, k, EV_STOP, why, now);
    }

    private static void result(int r, int k, int event, int why, long now) {
        int[] w = timer[r][k - 1];
        w[10] = sequence;
        int ev = DLanesBridge.guidance(RESULT, w, now, event);
        TOTAL[r][k - 1] = w[0];
        if (ev <= 0) return;
        try {
            if (!DanpungLog.metrics()) return;
            int[] row=new int[128];
            row[0]=sequence=w[10];
            row[1]=k; row[2]=ev; row[3]=w[8]; row[4]=w[9]; row[5]=why;
            String line=DLanesBridge.line(201,row,0,0);
            if(line!=null)DanpungLane.metric(r==CP?"cp":"aa",line);
        } catch (Throwable ignored) { }
    }
}
