// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.os.SystemProperties;
import java.util.Arrays;

/** Two independent stock callbacks, with elapsed time and shared phone properties. */
public final class HostStockLanesTest {
    private static final String AA = "persist.danpung.aa.lanes";
    private static int checks;
    public static final class Cluster {
        int lanes, labels, mainWrites;
        byte[] frame;
        int[] distance;
        public void updateLaneInfo(byte[] f) { lanes++; frame = f.clone(); }
        public void updateRemainDis(int d, int u, int dec, int tg) {
            labels++; distance = new int[]{d, u, dec, tg};
        }
        public void updateTBTInfo(int a, int b, float c, float d, int e, int f, int g, int h, int i) {
            mainWrites++;
            throw new AssertionError("lane feature attempted a main write");
        }
    }
    static void check(boolean good, String what) {
        if (!good) throw new AssertionError(what);
        checks++;
    }
    static byte[] lane(int n) {
        byte[] f = DanpungLane.clearFrame(null);
        f[1] = (byte)n;
        for (int i = 0; i < n; i++) {
            f[3+i] = 1;
            f[19+i*3] = (byte)(i == 0 ? 7 : 1);
        }
        return f;
    }
    static Cluster reset(boolean projection) {
        DanpungLaneOffer.resetForTest();
        SystemProperties.S.clear(); SystemProperties.P.clear(); SystemProperties.DENY.clear();
        SystemProperties.THROW = false;
        SystemClock.T = 123456L;
        DanpungStandard.resetSpeed();
        DanpungGuide.resetForTest();
        DanpungGuide.noHandler = true;
        DanpungStockCluster.resetForTest();
        DanpungStockCluster.noScheduleForTest = true;
        DanpungLane.resetNaviForTest();
        DanpungLane.projForTest = Boolean.valueOf(projection);
        return new Cluster();
    }
    static void phone(String key, int n, int label) {
        SystemProperties.set(key, "1;" + SystemClock.T + ";1;" + n + ";" + (n == 0 ? 0 : SystemClock.T)
                + ";13;310;1;7;310;" + label + ";1");
    }
    static void distance(Cluster c, int d, int u, int dec, int tg) {
        DanpungStockJunction.keep(c, 0x17e6, new int[]{d,u,dec,tg});
    }
    static void tick(long delta) {
        SystemClock.T += delta;
        synchronized (DanpungLane.class) { DanpungStockLanes.tick(); }
    }
    static void idle() {
        DanpungStockCluster.data(HostStockLanesTest.class, false, 0,
                new int[]{8,0,27,0,0,0,15,0}, null, null, null);
    }
    static void transitions() {
        Cluster c = reset(true);
        SystemProperties.set(AA, "1");
        byte[] f = lane(4);
        check(DanpungLane.naviParserGate(c, f, true) == null, "wait for AA role");
        distance(c, 1, 1, 2, 0);
        phone(DanpungGuide.KEY_AA, 0, 0);
        tick(350);
        check(Arrays.equals(f, c.frame), "late role and parser path");
        check(Arrays.equals(new int[]{1,1,2,0}, c.distance), "OEM km decimal passthrough");
        SystemClock.T++;
        distance(c, 35, 0, 0, 0);
        check(c.distance[0] == 35, "exact stock label, no smartphone rounding");
        int writes = c.lanes, labels = c.labels;
        phone(DanpungGuide.KEY_AA, 3, 1);
        tick(2300);
        distance(c, 25, 0, 0, 0);
        check(writes == c.lanes && labels == c.labels, "phone claim wins without late off");
        phone(DanpungGuide.KEY_AA, 0, 0);
        tick(500);
        check(c.lanes == writes + 1 && c.distance[0] == 25, "AA slot free with fresh layout");
        check(DanpungLane.aaGate(c, lane(0)) == null, "empty phone callback cannot erase stock");
        check(DanpungLane.aaGate(c, lane(2)) == null, "neutral AA yields to stock offer");
        byte[] preferred = lane(2);
        preferred[3] = 9;
        preferred[20] = 1;
        check(DanpungLane.aaGate(c, preferred) == preferred, "AA secondary recommendation takes slot");
        check(Arrays.equals(c.distance, DanpungGuide.OFF), "no stock distance on AA recommendation");
        labels = c.labels; writes = c.lanes;
        phone(DanpungGuide.KEY_CP, 0, 0);
        distance(c, 15, 0, 0, 0);
        tick(2300);
        check(c.lanes == writes && c.labels == labels, "CP takeover leaves both channels alone");
        check(DanpungLane.naviParserGate(c, f, true) == null, "no CP stock substitution");
        check(c.mainWrites == 0, "no primary TBT writes");
    }
    static void bounds() {
        Cluster c = reset(true);
        SystemProperties.set(AA, "1");
        phone(DanpungGuide.KEY_AA, 0, 0);
        byte[] f = lane(3);
        distance(c, 300, 0, 0, 0);
        tick(1600);
        DanpungLane.naviParserGate(c, f, true);
        check(c.labels == 0, "unpaired older countdown discarded");
        distance(c, 10, 0, 0, 0);
        SystemClock.T += 10;
        distance(c, 5, 0, 0, 0);
        check(c.distance[0] == 5, "free drive reaches 5m while AA main stays at 310");
        tick(11000);
        check(Arrays.equals(c.distance, DanpungGuide.OFF), "no stale label");
        distance(c, 190, 0, 0, 0);
        check(Arrays.equals(c.distance, DanpungGuide.OFF) && c.frame[1]==0, "junction changed without OFF");
        SystemClock.T += 40;
        DanpungLane.naviDataGate(c, lane(5), true);
        check(c.distance[0] == 190, "new layout takes next junction");
        distance(c, 65535, 15, 15, 0);
        check(c.frame[1]==0 && Arrays.equals(c.distance, DanpungGuide.OFF), "OEM OFF releases pair");
        int writes = c.lanes;
        tick(2400);
        check(c.lanes == writes, "no revival after clear");
        phone(DanpungGuide.KEY_AA, 0, 0);
        distance(c, 140, 0, 0, 1);
        int labels = c.labels;
        DanpungLane.naviDataGate(c, f, true);
        check(labels == c.labels, "no toll graphics");
        distance(c, 99, 0, 0, 0);
        SystemProperties.set(AA, "0");
        tick(500);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "setting off clears own pair");
        writes = c.lanes;
        SystemProperties.set(AA, "1");
        tick(2000);
        check(writes == c.lanes, "setting on cannot revive previous snapshot");
        for (byte[] bad : new byte[][] {null,new byte[10],new byte[81],lane(0),lane(17)}) {
            check(DanpungLane.naviDataGate(c, bad, true)==null, "invalid stock frame blocked");
        }
        for (int[] bad : new int[][] {null,new int[3],{123,2,1,0},{70,0,0,1},{10,1,10,0},
                {65535,15,15,0},{-1,0,0,0}}) {
            check(DanpungStockLanes.meters(bad)<0, "reject malformed and non-metric labels");
        }
        c = reset(true);
        SystemProperties.set(AA,"1");
        phone(DanpungGuide.KEY_AA,0,0);
        distance(c, 56, 0, 0, 0);
        Cluster changed = new Cluster();
        DanpungLane.naviDataGate(changed, lane(2), true);
        check(changed.labels==0,"no distance across cluster replacement");
        tick(16000);
        check(changed.lanes==0,"stale AA ownership never grants replay");
        tick(1600);
        phone(DanpungGuide.KEY_AA,0,0);
        tick(500);
        check(changed.lanes==0,"late heartbeat does not resurrect old stock");
    }
    static void compass() {
        Cluster c = reset(false);
        SystemProperties.set(AA, "1");
        // A retired option left behind by an older installation must have no effect.
        SystemProperties.set("persist.danpung.lanes.always", "1");
        byte[] f = lane(3);
        idle();
        distance(c, 170, 0, 0, 0);
        check(DanpungLane.naviDataGate(c, f, false) == f, "pass original no-route layout");
        tick(500);
        DanpungStockCluster.liveTbt(8, true);
        tick(2500);
        check(c.lanes == 0 && c.labels == 0 && c.mainWrites == 0, "no compass replay");
        DanpungStockCluster.liveTbt(13, false);
        check(DanpungLane.naviParserGate(c, f, false) == f, "stock guidance passes through");
        tick(2500);
        check(c.lanes == 0 && c.labels == 0, "no repeat over stock navigation");
        DanpungLane.projForTest = Boolean.TRUE;
        phone(DanpungGuide.KEY_AA, 0, 0);
        tick(500);
        check(c.lanes == 0 && c.labels == 0, "no idle snapshot on AA entry");
    }

    static void beat(long elapsed, int kmh) {
        SystemClock.T += elapsed;
        phone(DanpungGuide.KEY_AA, 0, 0);
        DanpungStandard.sample(kmh, SystemClock.T);
        tick(0);
    }

    static Cluster stopped(int seconds) {
        Cluster c = reset(true);
        SystemProperties.set(AA, "1");
        phone(DanpungGuide.KEY_AA, 0, 0);
        distance(c, 90, 0, 0, 0);
        DanpungLane.naviDataGate(c, lane(5), true);
        beat(500, -1);
        check(DanpungStandard.samplerRunning(), "speed sampler active even with fixed AR window");
        beat(500, 0);
        for (int i = 1; i < seconds; i++) beat(1000, 0);
        check(c.frame[1] == 5 && c.distance[0] == 90, "held pair");
        return c;
    }

    static void fieldStop() {
        // AA main remains active during a 50.86 s gap in the OEM countdown.
        Cluster c = reset(true);
        SystemProperties.set(AA, "1");
        phone(DanpungGuide.KEY_AA, 0, 0);
        distance(c, 290, 0, 0, 0);
        DanpungLane.naviDataGate(c, lane(5), true);
        for (int i = 0; i < 4; i++) beat(5000, 15);
        beat(1034, 5);
        distance(c, 90, 0, 0, 0);
        beat(2000, 0);
        for (int i = 0; i < 24; i++) {
            beat(2000, 0);
            check(c.frame[1] == 5 && c.distance[0] == 90, "five lanes and 90 m while stationary");
        }
        beat(500, 3);
        check(c.frame[1] == 5 && c.distance[0] == 90, "start moving before next distance");
        SystemClock.T += 360;
        for (int value : new int[]{80,70,60,50,40,30,20,10,5}) {
            distance(c, value, 0, 0, 0);
            check(c.frame[1] == 5 && c.distance[0] == value, "same segment after restart");
            beat(1200, 15);
        }
        distance(c, 170, 0, 0, 0);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "replacement distance clears previous pair");
        SystemClock.T += 10;
        check(DanpungLane.naviDataGate(c, lane(4), true)[1] == 4 && c.distance[0] == 170, "new layout after stop");
        check(c.mainWrites == 0, "hold never changes main");
    }

    static void holdBounds() {
        Cluster c = stopped(65);
        beat(500, 1);
        beat(DanpungStockLanes.DEPART_MS, 2);
        check(c.frame[1] == 5 && c.distance[0] == 90, "bounded departure grace");
        beat(1, 5);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "no blind hold while moving");
        c = stopped(65);
        beat(500, 4);
        SystemClock.T += DanpungStockLanes.DEPART_MS + 1;
        distance(c, 80, 0, 0, 0);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "no late meter revival before timer");
        c = stopped(65);
        beat(DanpungStandard.STALE_MS + 1, 511);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "invalid sample cannot refresh zero");
        c = stopped(65);
        distance(c, 100, 0, 0, 0);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "rising distance cannot confirm held layout");
        c = stopped(65);
        distance(c, 65535, 15, 15, 0);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "explicit OFF while stopped");
        c = stopped(65);
        SystemProperties.set(AA, "0");
        tick(500);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "option disabled while stopped");
        c = stopped(65);
        int writes = c.lanes, labels = c.labels;
        phone(DanpungGuide.KEY_AA, 2, 1);
        tick(500);
        beat(1000, 0);
        check(c.lanes == writes && c.labels == labels, "no late write over AA recommendation");
        c = stopped(65);
        writes = c.lanes;
        labels = c.labels;
        phone(DanpungGuide.KEY_CP, 0, 0);
        tick(500);
        SystemProperties.set(DanpungGuide.KEY_CP, "");
        beat(1000, 0);
        check(c.lanes == writes && c.labels == labels, "no replay after CP takeover");
        c = stopped(65);
        writes = c.lanes;
        labels = c.labels;
        DanpungLane.projForTest = Boolean.FALSE;
        DanpungLane.naviDataGate(c, lane(3), false);
        tick(500);
        check(c.lanes == writes && c.labels == labels, "no held pair on return to compass");
        c = stopped(65);
        writes = c.lanes;
        labels = c.labels;
        DanpungStockCluster.invalidate();
        beat(1000, 0);
        check(c.lanes == writes && c.labels == labels, "cache reset cancels hold");
        c = stopped(65);
        writes = c.lanes;
        labels = c.labels;
        tick(DanpungGuide.STALE_MS + 1);
        beat(1000, 0);
        check(c.lanes == writes && c.labels == labels, "lost AA heartbeat");
        c = stopped(65);
        writes = c.lanes;
        labels = c.labels;
        beat(-500, 0);
        beat(1500, 0);
        check(c.lanes == writes && c.labels == labels, "elapsed clock rewind");
        c = stopped((int) (DanpungStockLanes.HOLD_MS / 1000));
        beat(1, 0);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "absolute lifetime despite zero speed");
        c = stopped((int) (DanpungStockLanes.HOLD_MS / 1000));
        DanpungLane.naviDataGate(c, lane(5), true);
        beat(1, 0);
        check(c.frame[1] == 5 && Arrays.equals(c.distance, DanpungGuide.OFF), "fresh F1 cannot renew stale distance");
    }

    private static final class LaneContext extends Context {
        public Object getSystemService(String name) { return null; }
    }

    /** Separate app contexts. Only an explicit delivery may change the GPM receiver's state. */
    private static final class Offer {
        static final String ACTION = "kr.danpung.action.LANE_OFFER";
        static final String KEY = "sys.danpung.lane.stock";
        final LaneContext navi = new LaneContext(), gpm = new LaneContext();
        final Cluster c = reset(true);
        final BroadcastReceiver receiver;

        Offer(boolean deny) {
            SystemProperties.set(AA, "1");
            SystemProperties.set("sys.danpung.accgen", "7");
            if (deny) SystemProperties.DENY.add(KEY);
            DanpungLaneOffer.attachNavi(navi);
            DanpungLaneOffer.attachAa(gpm);
            DanpungLaneOffer.attachAa(gpm);
            check(gpm.registered.size() == 1, "one GPM lane receiver");
            Object[] registration = gpm.registered.get(0);
            check(ACTION.equals(((IntentFilter) registration[1]).action)
                    && "android.permission.WRITE_SECURE_SETTINGS".equals(registration[2]),
                    "lane receiver requires privileged sender");
            receiver = (BroadcastReceiver) registration[0];
            DanpungGuide.richClaim(c);
            phone(DanpungGuide.KEY_AA, 0, 0);
            distance(c, 80, 0, 0, 0);
            byte[] stock = lane(4);
            check(DanpungLane.naviDataGate(c, stock, true) == stock, "allow OEM lane payload");
            c.updateLaneInfo(stock);
        }

        void deliver(int index) {
            Intent value = navi.broadcasts.get(index);
            check(ACTION.equals(value.action) && "com.google.android.projection.sink".equals(value.pkg)
                    && (value.flags & 0x40000000) != 0, "registered GPM only");
            receiver.onReceive(gpm, value);
        }

        boolean yields() { return DanpungStockLanes.yieldToStock(lane(2)); }
    }

    static void laneOfferRelay() {
        Offer direct = new Offer(false);
        check(direct.navi.broadcasts.isEmpty() && direct.yields(), "direct read-back needs no relay");
        Offer o = new Offer(true);
        check(o.navi.broadcasts.size() == 1 && SystemProperties.get(Offer.KEY, "").isEmpty()
                && !o.yields(), "silent property refusal triggers relay");
        o.receiver.onReceive(o.gpm, new Intent(Offer.ACTION));
        check(!o.yields(), "incomplete lane broadcast cannot claim the slot");
        SystemClock.T += 340;
        o.deliver(0);
        check(DanpungLane.aaGate(o.c, lane(0)) == null, "empty AA yields through relay");
        check(DanpungLane.aaGate(o.c, lane(2)) == null, "neutral AA yields through relay");
        check(o.c.frame[1] == 4 && o.c.distance[0] == 80 && o.c.mainWrites == 0,
                "retain the four OEM lanes and 80 m independently of main TBT");
        byte[] preferred = lane(2);
        preferred[3] = 9;
        preferred[20] = 1;
        check(DanpungLane.aaGate(o.c, preferred) == preferred && Arrays.equals(o.c.distance, DanpungGuide.OFF),
                "a real secondary recommendation still takes priority");

        o = new Offer(true);
        o.deliver(0);
        tick(500);
        check(o.navi.broadcasts.size() == 1, "no duplicate relay on every timer tick");
        tick(500);
        check(o.navi.broadcasts.size() == 2, "renew while the layout remains valid");
        o.deliver(1);
        SystemClock.T++;
        distance(o.c, 65535, 15, 15, 0);
        check(o.navi.broadcasts.size() == 3, "withdraw relayed offer even with empty property");
        o.deliver(2);
        o.deliver(1);
        o.deliver(0);
        check(!o.yields(), "out-of-order offers cannot undo withdrawal");
    }

    static void laneOfferBounds() {
        Offer o = new Offer(true);
        SystemClock.T += 2500;
        o.deliver(0);
        check(o.yields(), "relay valid at 2500 ms");
        SystemClock.T++;
        o.deliver(0);
        check(!o.yields(), "delivery cannot extend the original offer lifetime");
        o = new Offer(true);
        o.deliver(0);
        DanpungGuide.AA.claimAt = ++SystemClock.T;
        check(!o.yields(), "new AA owner rejects previous offer");
        o = new Offer(true);
        o.deliver(0);
        SystemProperties.set("sys.danpung.accgen", "8");
        o.deliver(0);
        check(!o.yields(), "previous ACC cycle rejected on lookup and delivery");
        o = new Offer(true);
        o.deliver(0);
        phone(DanpungGuide.KEY_CP, 0, 0);
        check(!o.yields(), "CP takeover prevents an AA yield");
        o = new Offer(true);
        o.deliver(0);
        SystemProperties.set(AA, "0");
        check(!o.yields(), "disabled option ignores a live relay");
    }

    static void laneOfferRecovery() {
        reset(true);
        LaneContext gpm = new LaneContext();
        gpm.failRegister = true;
        DanpungLaneOffer.attachAa(gpm);
        check(gpm.registered.isEmpty(), "registration refusal leaves no receiver");
        gpm.failRegister = false;
        DanpungLaneOffer.attachAa(gpm);
        check(gpm.registered.size() == 1
                && "android.permission.WRITE_SECURE_SETTINGS".equals(gpm.registered.get(0)[2]),
                "next AA start retries without weakening sender permission");

        Offer o = new Offer(true);
        o.deliver(0);
        distance(o.c, 65535, 15, 15, 0);
        o.deliver(1);
        check(!o.yields(), "same-ms withdrawal beats the first offer");
        distance(o.c, 200, 0, 0, 0);
        DanpungLane.naviDataGate(o.c, lane(3), true);
        o.deliver(2);
        o.deliver(1);
        check(o.yields(), "same-ms replacement beats the delayed withdrawal");

        o = new Offer(true);
        o.deliver(0);
        SystemProperties.DENY.remove(Offer.KEY);
        for (int i = 1; i < 30; ++i) beat(1000, 0);
        check(SystemProperties.get(Offer.KEY, "").isEmpty() && o.navi.broadcasts.size() == 30,
                "denied property is not retried before 30 seconds");
        o.deliver(29);
        beat(1000, 0);
        check(!SystemProperties.get(Offer.KEY, "").isEmpty() && o.navi.broadcasts.size() == 30 && o.yields(),
                "successful 30-second probe resumes direct publication");
        distance(o.c, 65535, 15, 15, 0);
        o.deliver(29);
        check(!o.yields(), "direct withdrawal supersedes the last in-memory offer");
    }

    public static void main(String[] args) {
        Cluster c = reset(true);
        phone(DanpungGuide.KEY_AA, 0, 0);
        byte[] f = lane(3);
        check(DanpungLane.naviDataGate(c, f, true) == null, "disabled by default");
        SystemProperties.set(AA, "1");
        distance(c, 280, 0, 0, 0);
        SystemClock.T += 20;
        check(Arrays.equals(f, DanpungLane.naviDataGate(c, f, true)), "AA missing lanes: preserve OEM frame");
        check(Arrays.equals(new int[]{280,0,0,0}, c.distance), "OEM 280 m, not AA 310 m");
        transitions();
        bounds();
        compass();
        fieldStop();
        holdBounds();
        laneOfferRelay();
        laneOfferBounds();
        laneOfferRecovery();
        System.out.println("HostStockLanesTest checks=" + checks);
    }
}
