package kr.danpung;

import android.os.SystemProperties;
import java.lang.reflect.Method;

public final class DanpungResend implements Runnable {
    static final long TICK_MS = 1000L;
    static final long RESEND_MS = 2000L;
    static final long FAIL_MS = 60000L;
    static final int AA = 0, CP = 1;
    static final int K_F2 = 1, K_LANE = 2, K_BOX = 3;
    static final int EV_START = 1, EV_STOP = 2, EV_FAIL = 3;
    /** why: 1 blank/clear, 2 guidance not live, 3 no TBT for 60 s, 4 other phone process, 5 newer main writer, 6 cluster gone or changed, 7 failed call, 8 cp_lanes off, 9 AA session stop. */
    static final int WHY_BLANK = 1, WHY_END = 2, WHY_SILENT = 3, WHY_PEER = 4, WHY_OWNER = 5, WHY_CLUSTER = 6,
            WHY_FAIL = 7, WHY_OFF = 8, WHY_SESSION = 9;
    private static final int MAX = 99999999;
    private static final DanpungResend TICK = new DanpungResend();

    private static final byte[][] F2 = new byte[2][];
    private static final Object[] F2_CLUSTER = new Object[2];
    private static final long[] F2_AT = new long[2];
    // Shared helper in GPM and DiPO. Only the AA slot is tied to an AA policy.
    private static String aaPolicy;
    private static final byte[][] LANE = new byte[2][];
    private static final Object[] LANE_CLUSTER = new Object[2];
    private static final long[] LANE_AT = new long[2];
    private static final long[] BOX_AT = new long[2];
    /** [role][kind - 1]: resends in the current run, its start, a failure time (0 none). */
    private static final int[][] RUN = new int[2][3];
    private static final long[][] RUN_AT = new long[2][3];
    private static final long[][] BROKEN = new long[2][3];
    /** Host tests: resends since the last reset, [role][kind - 1]. */
    static final int[][] TOTAL = new int[2][3];
    private static boolean armed;
    private static int sequence;
    private static Method f2Method, laneMethod, boxMethod;
    private static Class<?> f2Class, laneClass, boxClass;

    private DanpungResend() { }

    private static int role(DanpungGuide.Pub p) {
        return p == DanpungGuide.CP ? CP : AA;
    }

    private static DanpungGuide.Pub pub(int r) {
        return r == CP ? DanpungGuide.CP : DanpungGuide.AA;
    }

    // ------------------------------------------------------------------ records (before the real call)

    /** DiPO u.sendHud, right before updateTPTurnListNew (DanpungStandard.hudTurnCp). */
    static void f2Cp(byte[] frame) {
        f2(DanpungGuide.CP, frame);
    }

    /** GPM sendHudList, after updateTPTurnListNew returns successfully. */
    static void f2Aa(byte[] frame) {
        f2(DanpungGuide.AA, frame);
    }

    static void f2(DanpungGuide.Pub p, byte[] frame) {
        try {
            synchronized (DanpungLane.class) {
                int r = role(p);
                long now = DanpungGuide.now();
                if (frame == null || frame.length <= 2 || (frame[0] & 255) != 0xf2) {
                    dropF2(r, WHY_BLANK, now);
                    return;
                }
                if (r == AA) aaPolicy = SystemProperties.get("sys.danpung.nav", "");
                F2[r] = frame.clone();
                F2_CLUSTER[r] = p.cluster;
                F2_AT[r] = now;
                arm();
            }
        } catch (Throwable ignored) {
            // The OEM call goes on with a list we did not record: never repeat the older one over it.
            try { F2[role(p)] = null; } catch (Throwable alsoIgnored) { }
        }
    }

    /** DanpungLane.phoneGate, inside its monitor, when it lets a frame out (before the cluster call). */
    static void lane(DanpungGuide.Pub p, Object cluster, byte[] out) {
        try {
            int r = role(p);
            long now = DanpungGuide.now();
            if (out == null || DanpungLane.lanes(out) == 0) {
                dropLane(r, WHY_BLANK, now);
                return;
            }
            if (LANE[r] != null && LANE_CLUSTER[r] != cluster) dropLane(r, WHY_CLUSTER, now);
            // The same bytes again keep the quiet time: the AA bridge does not send a frame equal to its last one.
            if (LANE[r] == null || !java.util.Arrays.equals(LANE[r], out)) {
                LANE[r] = out.clone();
                LANE_CLUSTER[r] = cluster;
                LANE_AT[r] = now;
            }
            arm();
        } catch (Throwable ignored) {
            // The gate result stands but is not recorded: never repeat the older set over it.
            try { LANE[role(p)] = null; } catch (Throwable alsoIgnored) { }
        }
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
        F2[r] = null; F2_CLUSTER[r] = null; F2_AT[r] = 0;
        end(r, K_F2, why, now);
    }

    private static void dropLane(int r, int why, long now) {
        LANE[r] = null; LANE_CLUSTER[r] = null; LANE_AT[r] = 0; BOX_AT[r] = 0;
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
                if (F2[r] == null && LANE[r] == null) continue;
                int common = veto(r, now);
                if (F2[r] != null) any |= tickF2(r, common, now);
                if (LANE[r] != null) any |= tickLane(r, common, now);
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
        if (p.ended || p.live != 1) return WHY_END;
        long limit = r == AA && p.richHeld && DanpungAaLink.mainKept()
                ? DanpungNav.HOLD_MS + DanpungStandard.stood : DanpungGuide.LOST_MS;
        if (now < p.lastTbt || now - p.lastTbt > limit) return WHY_SILENT;
        if (DanpungGuide.phoneSuperseded(p)) return WHY_PEER;
        return 0;
    }

    private static boolean tickF2(int r, int why, long now) {
        // A 1 s repeat can precede the normal 5 s policy refresh.
        if (r == AA && (aaPolicy == null || !aaPolicy.equals(SystemProperties.get("sys.danpung.nav", "")))) {
            dropF2(r, WHY_SESSION, now);
            return false;
        }

        // the owner check never runs before this role wrote a main. Lanes have their own owner rule (phoneSuperseded).
        if (why == 0 && !DanpungMainOwner.canClear(r == CP ? DanpungMainOwner.CP : DanpungMainOwner.AA)) why = WHY_OWNER;
        if (why == 0) {
            Object live = r == CP ? DanpungGuide.CP.cluster : DanpungAaLink.liveMainCluster();
            if (live == null || live != F2_CLUSTER[r]) {
                // Half-way through a STATE of the displayed step nothing is confirmed: send nothing, keep the list.
                Object pending = live == null && r == AA ? DanpungAaLink.pendingMainCluster() : null;
                if (pending != null && pending == F2_CLUSTER[r]) return true;
                dropF2(r, WHY_CLUSTER, now);
                return false;
            }
        } else {
            // The OEM state still holds this list (no blank came): pause, the next real TBT pokes the tick again.
            end(r, K_F2, why, now);
            return false;
        }
        if (broken(r, K_F2, now)) return true;
        if (now >= F2_AT[r] && now - F2_AT[r] < RESEND_MS) return true;
        byte[] f = F2[r];
        boolean ok = send(F2_CLUSTER[r], f, true);
        if (F2[r] != f) return F2[r] != null; // a real write or blank ran inside the call (same thread): it stands
        if (ok) {
            F2_AT[r] = now;
            count(r, K_F2, now);
        } else fail(r, K_F2, now);
        return true;
    }

    private static boolean tickLane(int r, int why, long now) {
        DanpungGuide.Pub p = pub(r);
        if (why == 0 && (!p.shown || p.n <= 0 || p.n != DanpungLane.lanes(LANE[r]))) why = WHY_BLANK;
        if (why == 0 && r == CP && !cpLanes()) why = WHY_OFF;
        if (why == 0) {
            Object live = r == CP ? p.cluster : DanpungAaLink.liveLaneCluster();
            if (live == null || live != LANE_CLUSTER[r]) why = WHY_CLUSTER;
        }
        if (why != 0) {
            dropLane(r, why, now);
            return false;
        }
        if (r == AA && DanpungStockLanes.yieldToStock(LANE[r])) {
            // A neutral phone layout can predate the first stock frame. Yield even if
            // GPM never emits another update. Navi will replace it with the actual strip.
            DanpungGuide.sent(p, LANE_CLUSTER[r], 0);
            dropLane(r, WHY_BLANK, now);
            return false;
        }
        if (!broken(r, K_LANE, now) && !(now >= LANE_AT[r] && now - LANE_AT[r] < RESEND_MS)) {
            byte[] f = LANE[r];
            boolean ok = send(LANE_CLUSTER[r], f, false);
            if (LANE[r] != f) return LANE[r] != null; // a real write or clear ran inside the call: it stands
            if (ok) {
                LANE_AT[r] = now;
                count(r, K_LANE, now);
            } else fail(r, K_LANE, now);
        }
        DanpungGuide.Label l = p.label;
        if (r != CP && l.on && l.last != null && l.lastCluster == LANE_CLUSTER[r] && !l.pendingClear && !l.pendingSet
                && !DanpungGuide.same(l.last, DanpungGuide.OFF) && !broken(r, K_BOX, now)) {
            long at = Math.max(l.at, BOX_AT[r]);
            if (!(now >= at && now - at < RESEND_MS)) {
                if (box(l.lastCluster, l.last)) {
                    BOX_AT[r] = now;
                    count(r, K_BOX, now);
                } else fail(r, K_BOX, now);
            }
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

    private static boolean broken(int r, int k, long now) {
        long at = BROKEN[r][k - 1];
        if (at == 0) return false;
        if (now >= at && now - at < FAIL_MS) return true;
        BROKEN[r][k - 1] = 0;
        return false;
    }

    /**
     * updateRemainDis with the label's values, by our own reflection: a failed resend never sets DanpungGuide's
     * remainBroken, so the real label path (a hide included) keeps working.
     */
    private static boolean box(Object cluster, int[] v) {
        if (cluster == null || v == null || v.length != 4) return false;
        try {
            if (boxMethod == null || boxClass != cluster.getClass()) {
                boxMethod = cluster.getClass().getMethod("updateRemainDis", int.class, int.class, int.class, int.class);
                boxClass = cluster.getClass();
            }
            boxMethod.invoke(cluster, Integer.valueOf(v[0]), Integer.valueOf(v[1]), Integer.valueOf(v[2]), Integer.valueOf(v[3]));
            return true;
        } catch (Throwable e) {
            boxMethod = null; boxClass = null;
            return false;
        }
    }

    static boolean arrivalList(Object cluster, int symbol) {
        return send(cluster, symbol == 0 ? new byte[]{(byte) 242, 0}
                : new byte[]{(byte) 242, 1, (byte) symbol, 0, 0}, true);
    }

    /** updateTPTurnListNew or updateLaneInfo with a copy of the recorded bytes. */
    private static boolean send(Object cluster, byte[] frame, boolean f2) {
        if (cluster == null || frame == null) return false;
        try {
            Method m = f2 ? f2Method : laneMethod;
            Class<?> c = f2 ? f2Class : laneClass;
            if (m == null || c != cluster.getClass()) {
                m = cluster.getClass().getMethod(f2 ? "updateTPTurnListNew" : "updateLaneInfo", byte[].class);
                if (f2) { f2Method = m; f2Class = cluster.getClass(); }
                else { laneMethod = m; laneClass = cluster.getClass(); }
            }
            m.invoke(cluster, new Object[] {frame.clone()});
            return true;
        } catch (Throwable e) {
            if (f2) { f2Method = null; f2Class = null; }
            else { laneMethod = null; laneClass = null; }
            return false;
        }
    }

    // ------------------------------------------------------------------ counters and the refresh line

    private static void count(int r, int k, long now) {
        int i = k - 1;
        if (TOTAL[r][i] < MAX) TOTAL[r][i]++;
        if (RUN[r][i] == 0) {
            RUN_AT[r][i] = now;
            RUN[r][i] = 1;
            line(r, k, EV_START, 1, 0, 0);
        } else if (RUN[r][i] < MAX) RUN[r][i]++;
    }

    private static void fail(int r, int k, long now) {
        BROKEN[r][k - 1] = now == 0 ? 1 : now;
        line(r, k, EV_FAIL, RUN[r][k - 1], seconds(r, k, now), WHY_FAIL);
        RUN[r][k - 1] = 0;
    }

    private static void end(int r, int k, int why, long now) {
        int i = k - 1;
        if (RUN[r][i] == 0) return;
        line(r, k, EV_STOP, RUN[r][i], seconds(r, k, now), why);
        RUN[r][i] = 0;
    }

    private static long seconds(int r, int k, long now) {
        long at = RUN_AT[r][k - 1];
        if (RUN[r][k - 1] == 0 || now < at) return 0;
        return Math.min(99999L, (now - at) / 1000L);
    }

    private static void line(int r, int k, int ev, int n, long s, int why) {
        try {
            if (!DanpungLog.metrics()) return;
            sequence = sequence >= MAX ? 1 : sequence + 1;
            DanpungLane.metric(r == CP ? "cp" : "aa", "refresh v=1 seq=" + sequence + " k=" + k + " ev=" + ev + " n=" + n
                    + " s=" + s + " why=" + why);
        } catch (Throwable ignored) { }
    }

    /** Host tests: back to the start state (DanpungGuide.resetForTest calls this). */
    static void resetForTest() {
        for (int r = AA; r <= CP; r++) {
            F2[r] = null; F2_CLUSTER[r] = null; F2_AT[r] = 0;
            LANE[r] = null; LANE_CLUSTER[r] = null; LANE_AT[r] = 0; BOX_AT[r] = 0;
            for (int i = 0; i < 3; i++) { RUN[r][i] = 0; RUN_AT[r][i] = 0; BROKEN[r][i] = 0; TOTAL[r][i] = 0; }
        }
        armed = false; sequence = 0; aaPolicy = null;
        f2Method = null; laneMethod = null; boxMethod = null; f2Class = null; laneClass = null; boxClass = null;
    }

    /** Host tests: what is recorded now (0 none, else the frame length). */
    static int recordedForTest(int r, int k) {
        byte[] f = k == K_F2 ? F2[r] : LANE[r];
        return f == null ? 0 : f.length;
    }
}
