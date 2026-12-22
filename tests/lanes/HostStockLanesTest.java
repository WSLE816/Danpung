// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.Stream;
import kr.danpung.dnative.HostLaneLibrary;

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
    // A non-null result is delivered by the original OEM call site, not by the timer.
    static byte[] gate(Cluster c, byte[] frame, boolean parser) {
        byte[] out = parser ? DanpungLane.naviParserGate(c, frame, true)
                : DanpungLane.naviDataGate(c, frame, true);
        if (out != null) c.updateLaneInfo(out);
        return out;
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
        check(gate(c, f, true) == null, "wait for AA role");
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
        check(gate(c, f, true) == null, "no CP stock substitution");
        check(c.mainWrites == 0, "no primary TBT writes");
    }
    static void bounds() {
        Cluster c = reset(true);
        SystemProperties.set(AA, "1");
        phone(DanpungGuide.KEY_AA, 0, 0);
        byte[] f = lane(3);
        distance(c, 300, 0, 0, 0);
        tick(1600);
        gate(c, f, true);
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
        gate(c, lane(5), false);
        check(c.distance[0] == 190, "new layout takes next junction");
        distance(c, 65535, 15, 15, 0);
        check(c.frame[1]==0 && Arrays.equals(c.distance, DanpungGuide.OFF), "OEM OFF releases pair");
        int writes = c.lanes;
        tick(2400);
        check(c.lanes == writes, "no revival after clear");
        phone(DanpungGuide.KEY_AA, 0, 0);
        distance(c, 140, 0, 0, 1);
        int labels = c.labels;
        gate(c, f, false);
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
            check(gate(c, bad, false)==null, "invalid stock frame blocked");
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
        gate(changed, lane(2), false);
        check(changed.labels==0,"no distance across cluster replacement");
        tick(16000);
        check(changed.lanes==1,"stale AA ownership never grants replay");
        tick(1600);
        phone(DanpungGuide.KEY_AA,0,0);
        tick(500);
        check(changed.lanes==1,"late heartbeat does not resurrect old stock");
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
        gate(c, lane(5), false);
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
        gate(c, lane(5), false);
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
        check(gate(c, lane(4), false)[1] == 4 && c.distance[0] == 170, "new layout after stop");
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
        gate(c, lane(5), false);
        beat(1, 0);
        check(c.frame[1] == 5 && Arrays.equals(c.distance, DanpungGuide.OFF), "fresh F1 cannot renew stale distance");
    }

    static void retainedJunction(HostLaneLibrary library) throws Exception {
        Cluster c = reset(true);
        SystemProperties.set(AA, "1");
        phone(DanpungGuide.KEY_AA, 0, 0);
        byte[] raw = lane(3);
        raw[2] = 1;
        distance(c, 50, 0, 0, 0);
        check(gate(c, raw, false) == raw, "stock pass");
        raw[2] = 0;
        check(gate(c, c.frame, true) == null, "same picture from parser suppressed");
        beat(1216, 0);
        for (int i = 1; i < 39; i++) beat(2008, 0);
        distance(c, 50, 0, 0, 0);
        check(c.lanes == 1 && c.labels == 1 && c.frame[2] == 1,
                "39 stationary repeats and duplicate OEM label cause no extra writes");
        distance(c, 40, 0, 0, 0);
        check(c.lanes == 1 && c.labels == 2 && c.distance[0] == 40, "only distance changed");
        check(gate(c, lane(4), false) != null && c.lanes == 2 && c.labels == 2, "only geometry changed");
        check(gate(c, lane(0), false) == null && c.lanes == 3 && c.labels == 3
                && c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "explicit no lanes");
        distance(c, 30, 0, 0, 0);
        beat(500, 0);
        check(c.lanes == 3 && c.labels == 3, "no ghost after no-lane state");

        // Navigation stops at 120 m. The same OEM F1 continues counting
        // down independently while AA is between routes, then stops at 70 m.
        c = reset(true);
        SystemProperties.set(AA, "1");
        phone(DanpungGuide.KEY_AA, 0, 0);
        distance(c, 120, 0, 0, 0);
        byte[] original = lane(2);
        gate(c, original, false);
        original[3] = 2; // The caller reuses its mutable array.
        DanpungLane.projForTest = Boolean.FALSE;
        SystemProperties.set(DanpungGuide.KEY_AA, "");
        tick(236);
        if (library != null) library.enable(false);
        for (int i = 0; i < 3; ++i) {
            tick(i == 0 ? 1796 : 1345);
            distance(c, 100 - i * 10, 0, 0, 0);
        }
        if (library != null) library.enable(true);
        check(c.lanes == 1 && c.labels == 1, "passive updates never write into stock guidance");
        DanpungLane.projForTest = Boolean.TRUE;
        SystemClock.T += 2450;
        phone(DanpungGuide.KEY_AA, 0, 0);
        distance(c, 70, 0, 0, 0);
        tick(0);
        check(c.lanes == 2 && c.labels == 2 && Arrays.equals(c.frame, lane(2)) && c.distance[0] == 70,
                "new route obtains original geometry and latest distance without second F1");
        for (int i = 0; i < 120; i++) beat(1000, 0);
        check(c.lanes == 2 && c.labels == 2, "no redraw at second stationary junction");
        distance(c, 60, 0, 0, 0);
        check(c.labels == 3 && c.distance[0] == 60, "recovered distance continues decreasing");
        distance(c, 5, 0, 0, 0);
        distance(c, 170, 0, 0, 0);
        beat(50, 12);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "new distance retires old shape");
        gate(c, lane(2), false);
        check(c.frame[1] == 2 && c.distance[0] == 170 && c.mainWrites == 0, "next independent OEM junction");
    }

    static void betweenCallbacks() {
        Cluster c = reset(true);
        SystemProperties.set(AA, "1");
        phone(DanpungGuide.KEY_AA, 0, 0);
        distance(c, 340, 0, 0, 0);
        gate(c, lane(3), false);
        long displayAt = ++SystemClock.T;
        for (int i = 0; i < 3; ++i) {
            SystemProperties.set(DanpungGuide.KEY_AA, "1;" + SystemClock.T + ";1;0;" + displayAt
                    + ";13;310;1;7;310;0;1");
            distance(c, 340, 0, 0, 0);
            tick(500);
        }
        check(c.lanes == 2 && c.labels == 2, "one resync after a short AA lane takeover");
        for (int i = 1; i <= 15; i++) {
            SystemProperties.set(DanpungGuide.KEY_AA, "1;" + SystemClock.T + ";1;0;" + displayAt
                    + ";13;310;1;7;310;0;1");
            DanpungStandard.sample(8, SystemClock.T);
            tick(5000);
            distance(c, 340 - i * 10, 0, 0, 0);
        }
        check(c.distance[0] == 190 && c.lanes == 2 && c.labels == 17,
                "a continuous slow countdown keeps a single F1 and only updates the label");
    }

    static void inactiveBoundaries() {
        for (int issue = 0; issue < 6; ++issue) {
            Cluster c = reset(true);
            SystemProperties.set(AA, "1");
            phone(DanpungGuide.KEY_AA, 0, 0);
            distance(c, 120, 0, 0, 0);
            gate(c, lane(3), true);
            DanpungLane.projForTest = Boolean.FALSE;
            SystemProperties.set(DanpungGuide.KEY_AA, "");
            tick(500);
            if (issue != 0) distance(c, 110, 0, 0, 0);
            switch (issue) {
                case 1: distance(c, 65535, 15, 15, 0); break;
                case 2: tick(DanpungStockLanes.LABEL_MS + 1); break;
                case 3: SystemProperties.set("sys.danpung.accgen", "4"); break;
                case 4: phone(DanpungGuide.KEY_CP, 0, 0); tick(1);
                    SystemProperties.set(DanpungGuide.KEY_CP, ""); break;
                case 5: DanpungLane.naviParserGate(c, lane(0), false); break;
                default: break;
            }
            DanpungLane.projForTest = Boolean.TRUE;
            beat(500, 0);
            check(c.lanes == 1 && c.labels == 1, "stale route cannot reclaim " + issue);
        }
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
            check(gate(c, stock, false) == stock, "allow OEM lane payload");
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
        gate(o.c, lane(3), false);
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

    static void estimate() {
        for (String p : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            for (int mode = 0; mode <= 2; mode++) {
                for (int delta : new int[]{-121,-120,-51,-50,-49,-25,-1,0,10,24,25,26,30,35,36,49,50,51,80,81,110,300,301}) {
                    Cluster c = reset(true);
                    HostRouteFilterTest.Manager m = HostRouteFilterTest.manager(p);
                    SystemProperties.set(AA, Integer.toString(mode));
                    m.turn(8, 2, 4);
                    m.pos(310);
                    byte[] f = lane(4);
                    f[19] = 1;
                    f[25] = 3;
                    f[28] = 3;
                    byte[] raw = f.clone();
                    distance(c, 310 - delta, 0, 0, 0);
                    byte[] out = gate(c, f, false);
                    String id = "mode " + mode + " delta " + delta;
                    boolean turn = mode == 2 && delta >= -50 && delta <= 50;
                    boolean through = mode == 2 && delta > 50;
                    check(Arrays.equals(raw, f), "input untouched " + id);
                    if (mode == 0) {
                        check(out == null, "no supplement " + id);
                        continue;
                    }
                    check(out != null && (turn ? out[3] == 3 && out[4] == 3 && out[5] == 2 && out[6] == 2
                            : through ? out[3] == 1 && out[4] == 1 && out[5] == 3 && out[6] == 3
                            : Arrays.equals(f, out)), "estimate " + id);
                    check(DanpungLaneEstimate.selected(f, out) == (turn ? 2 : through ? 1 : 0),
                            "direction and unchanged stock diagnostics " + id);
                    check(c.distance[0] == 310 - delta && m.meters == 310, "independent labels " + id);
                    tick(500);
                    check(Arrays.equals(c.frame, out), "same repeat " + id);
                    if (turn || through) {
                        SystemProperties.set(AA, "1");
                        tick(500);
                        check(Arrays.equals(c.frame, raw) && c.distance[0] == 310 - delta, "2 to 1");
                        SystemProperties.set(AA, "0");
                        tick(500);
                        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "1 to off");
                    }
                }
            }
        }
        for (int issue = 0; issue <= 10; issue++) {
            Cluster c = reset(true);
            HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
            SystemProperties.set(AA, "2");
            if (issue == 0) SystemProperties.DENY.add(DanpungLaneEstimate.KEY);
            m.fail = issue == 1;
            if (issue == 2) m.input(NavigationMessageTest.state(NavigationMessageTest.step(8, "right"),
                    NavigationMessageTest.step(7, "left")), false, 2, 4, -1);
            else m.turn(8, 2, 4);
            m.pos(310);
            byte[] f = lane(3);
            f[25] = 3;
            if (issue == 3) f[3] = 2;
            if (issue == 4) { f[3] = 5; f[19] = 0x0e; f[20] = 0x12; }
            if (issue == 5) SystemProperties.S.put("sys.danpung.accgen", "9");
            if (issue == 6) SystemClock.T += 2600;
            if (issue == 8) f[2] = 0x40; // third divider is outside a three-lane strip
            if (issue == 9) f[3] = 3;
            if (issue == 10) SystemProperties.set(DanpungLaneEstimate.KEY, "1;old");
            if (issue != 7) distance(c, 300, 0, 0, 0);
            byte[] expected = f.clone();
            if (issue == 4) { expected[4] = 3; expected[5] = 2; } // isolate an opaque slot
            check(Arrays.equals(expected, gate(c, f, true)), "uncertainty protects original " + issue);
        }
        Cluster c = reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        m.turn(7, 1, 4);
        m.pos(310);
        distance(c, 300, 0, 0, 0);
        byte[] compound = lane(3);
        compound[3] = 5; compound[19] = 0x0e; compound[20] = 0x0a;
        compound[4] = 21; compound[22] = 0x2f; compound[23] = 0x31; compound[24] = 0x35;
        byte[] result = gate(c, compound, true);
        check(result[3] == 14 && result[4] == 2 && result[22] == 7 && result[23] == 0 && result[24] == 0,
                "left and U-turn retain distinct families, three-way left hides the neutral straight");
        tick(800);
        distance(c, 65535, 15, 15, 0);
        distance(c, 300, 0, 0, 0);
        check(Arrays.equals(compound, gate(c, compound, true)), "new junction does not inherit");
    }

    static byte[] estimated(byte[] raw, int type, int side, int event, int aa, int stock,
                            int elapsed, String policy) {
        Cluster c = reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager(policy);
        SystemProperties.set(AA, "2");
        m.turn(type, side, event);
        m.pos(aa);
        SystemClock.T += elapsed;
        DanpungStandard.sample(36, SystemClock.T);
        distance(c, stock, 0, 0, 0);
        byte[] saved = raw.clone();
        byte[] out = gate(c, raw, false);
        check(out != null && Arrays.equals(saved, raw) && c.distance[0] == stock && m.meters == aa,
                "display copy only, no distance rewrite " + type + "/" + aa + "/" + stock);
        return out;
    }

    static void mixedJunctions() {
        // The first three approaches have distance/slot evidence only. Use
        // synthetic opaque markers, never assign an OEM code to a BUS sign.
        for (int[] row : new int[][]{{5,1500,190}, {4,326,50}}) {
            byte[] f = lane(row[0]);
            int protectedLane = row[0] - 2;
            f[19 + 3 * protectedLane] = (byte)0xfa;
            f[19 + 3 * (row[0] - 1)] = 3;
            byte[] expected = f.clone();
            expected[3] = expected[3 + row[0] - 1] = 3;
            check(Arrays.equals(expected, estimated(f, 7, 1, 4, row[1], row[2], 0, "")),
                    "pass earlier ordinary lanes around a protected symbol " + row[0]);
        }
        byte[] six = lane(6);
        six[2] = 0x11;
        six[3] = 5; six[19] = 14; six[20] = 10;
        six[22] = 7; six[7] = (byte)0x80; six[31] = (byte)0xfa; six[34] = 3;
        byte[] expected = six.clone();
        expected[3] = 14; expected[4] = 2; expected[5] = expected[6] = expected[8] = 3;
        check(Arrays.equals(expected, estimated(six, 7, 1, 4, 254, 240, 0, "")),
                "both ordinary left lanes, mixed protected symbol unchanged");
        six[8] = (byte)0x81;
        check(Arrays.equals(six, estimated(six, 8, 2, 4, 254, 240, 0, "")),
                "far right protected slot cannot authorize a right turn");

        byte[] circle = lane(3);
        circle[2] = 1; circle[3] = 5; circle[19] = 14; circle[20] = 10; circle[25] = 3;
        for (int[] turn : new int[][]{{35,1,13},{32,2,13},{43,3,13},{45,3,13},{36,3,14}}) {
            byte[] far = estimated(circle, turn[0], turn[1], turn[2], 2800, 50, 0, "");
            check(far[2] == 1 && far[3] == 15 && far[4] == 1 && far[5] == 3
                    && DanpungLaneEstimate.selected(circle, far) == 1, "early approach " + turn[0]);
            byte[] near = estimated(circle, turn[0], turn[1], turn[2], 100, 50, 0, "");
            check(near[2] == 1 && near[3] == 15 && near[4] == 2 && near[5] == 3
                    && DanpungLaneEstimate.selected(circle, near) == 5, "straight approach " + turn[0]);
        }
        for (int[] turn : new int[][]{{44,2,13},{46,2,13},{2,3,2}}) {
            check(Arrays.equals(circle, estimated(circle, turn[0], turn[1], turn[2], 70, 50, 0, "")),
                    "exit or rename supplies no entry " + turn[0]);
        }
    }

    static void earlierJunctions() {
        Cluster c = reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        m.turn(8, 2, 4);
        byte[] f = lane(4);
        f[25] = 3;
        f[6] = 5; f[28] = 0x10; f[29] = 0x12;
        for (int step : new int[]{500, 350, 170}) {
            m.pos(step);
            distance(c, 160, 0, 0, 0);
            byte[] out = gate(c, f, true);
            if (step > 170) {
                check(out[3] == 3 && out[4] == 1 && out[5] == 3 && out[6] == 13 && out[28] == 0x10,
                        "straight through earlier junction " + step);
                distance(c, 65535, 15, 15, 0);
            } else {
                check(out[3] == 3 && out[4] == 3 && out[5] == 2 && out[6] == 2
                        && out[28] == 3 && out[29] == 0, "same AA step reaches its right turn");
                SystemProperties.set(AA, "1");
                tick(500);
                check(Arrays.equals(f, c.frame) && f[29] == 0x12, "restore exact original compound");
            }
            SystemClock.T += 100;
        }

        // Align two asynchronous distances at 36 km/h. A raw +70 m can
        // represent just +50 m two seconds later.
        byte[] aligned = estimated(f, 8, 2, 4, 170, 100, 2000, "");
        check(aligned[4] == 3 && aligned[5] == 2, "time-aligned turn");
        String narrow = HostRouteFilterTest.P2.replace("-120,80", "-5,8");
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 109, 100, 0, narrow)), "narrow user window");
        check(estimated(f, 8, 2, 4, 108, 100, 0, narrow)[5] == 2, "narrow upper boundary");
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 1000, 920, 0, "")), "coarse kilometre");
        check(estimated(f, 8, 2, 4, 1000, 290, 0, "")[6] == 13, "distant kilometre");
        // At 36 km/h the delayed through threshold after 4 s is
        // 40 m travelled + 160 m uncertainty + 50 m separation.
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 350, 100, 4000, "")), "delayed boundary");
        check(estimated(f, 8, 2, 4, 351, 100, 4000, "")[6] == 13, "distant warning gap");
        check(estimated(f, 8, 2, 4, 1300, 270, 7000, "")[6] == 13, "repeated rounded distance");
        check(estimated(f, 8, 2, 4, 1300, 270, 10000, "")[6] == 13, "upper time bound");
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 1300, 270, 10001, "")), "expired distant step");
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 140, 100, 4000, "")), "no stale aligned turn");

        for (int[] input : new int[][]{{6,2,3},{11,1,6}}) {
            check(estimated(f, input[0], input[1], input[2], 500, 160, 0, "")[6] == 13,
                    "before a slight turn or U-turn " + input[0]);
        }
        // A keep, ramp or split may require lane selection before the maneuver.
        for (int[] input : new int[][]{{3,1,3},{15,1,7},{24,2,8},{26,2,9}}) {
            check(Arrays.equals(f, estimated(f, input[0], input[1], input[2], 500, 160, 0, "")),
                    "no inferred through route " + input[0]);
        }
        byte[] onlyTurns = lane(2);
        onlyTurns[22] = 3;
        check(Arrays.equals(onlyTurns, estimated(onlyTurns, 8, 2, 4, 500, 160, 0, "")), "no straight arrow");
        byte[] onlyStraight = lane(2);
        onlyStraight[19] = 1;
        check(Arrays.equals(onlyStraight, estimated(onlyStraight, 8, 2, 4, 105, 100, 0, "")), "no right arrow");
        byte[] unchanged = estimated(onlyStraight, 8, 2, 4, 500, 160, 0, "");
        check(Arrays.equals(onlyStraight, unchanged) && DanpungLaneEstimate.selected(onlyStraight, unchanged) == 0,
                "plain all-white stock has no applied change");
        f[2] = 0x22;
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 500, 160, 0, "")), "overlapping pockets protected");
    }

    static void pocketJunctions() {
        // A right-hand bracket can surround a *straight* arrow. It is not
        // a recommendation and says nothing about the direction of the turn.
        byte[] sharp = lane(3);
        sharp[2] = 1;
        sharp[19] = 6;
        byte[] through = lane(5);
        through[2] = 1;
        through[3] = 5;
        through[19] = 0x0e;
        through[20] = 0x0a;
        through[31] = 3;
        for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
            for (byte[] f : new byte[][]{sharp, through}) {
                boolean near = f == sharp;
                int aa = near ? 74 : 1600, stock = near ? 50 : 40;
                Cluster c = reset(true);
                HostRouteFilterTest.Manager m = HostRouteFilterTest.manager(policy);
                SystemProperties.set(AA, "2");
                m.turn(near ? 9 : 7, 1, near ? 5 : 4);
                m.pos(aa);
                DanpungStandard.sample(0, SystemClock.T);
                distance(c, stock, 0, 0, 0);
                byte[] original = f.clone();
                byte[] out = gate(c, f, false);
                byte[] expected = f.clone();
                expected[3] = (byte)(near ? 2 : 15);
                if (near) expected[4] = expected[5] = 3;
                else expected[7] = 3;
                check(Arrays.equals(out, expected), "pocket and independent arrow colours " + aa);
                check(Arrays.equals(f, original), "stock layout immutable");
                check(DanpungLaneEstimate.selected(f, out) == (near ? 3 : 1), "pocket selection");
                for (int i = 0; i < 24; i++) {
                    beat(1000, 0);
                    check(Arrays.equals(c.frame, expected) && c.distance[0] == stock, "stop keeps pocket " + aa);
                }
                SystemProperties.set(AA, "1");
                tick(500);
                check(Arrays.equals(c.frame, original), "mode one restores white arrows and pocket");
            }
        }
        for (int pockets : new int[]{1, 3, 7, 0x10, 0x11, 0x13, 0x20, 0x30}) {
            through[2] = (byte)pockets;
            byte[] out = estimated(through, 8, 2, 4, 160, 150, 0, "");
            check(out[2] == pockets && out[3] == 15 && out[7] == 2, "preserve pocket bits " + pockets);
            for (int marked : new int[]{2, 3, 0}) {
                byte[] protectedLane = through.clone();
                protectedLane[5] = (byte)marked;
                check(Arrays.equals(protectedLane, estimated(protectedLane, 8, 2, 4, 160, 150, 0, "")),
                        "already marked or malformed lane protected " + pockets);
            }
        }
    }

    static void turnFamilies() {
        byte[] f = lane(8);
        for (int k = 0; k < 8; k++) f[19 + k * 3] = (byte)(k + 1);
        for (int[] input : new int[][]{{5,1,3},{6,2,3},{7,1,4},{8,2,4},{9,1,5},{10,2,5}}) {
            byte[] out = estimated(f, input[0], input[1], input[2], 118, 110, 0, "");
            int target = input[1] == 2 ? 2 : 3;
            check(DanpungLaneEstimate.choices(f) == 15 && DanpungLaneEstimate.selected(f, out) == target,
                    "direction diagnostic " + input[0]);
            for (int a = 1; a <= 8; a++) {
                boolean match = input[1] == 2 ? a >= 2 && a <= 4 : a >= 6;
                check(out[2 + a] == (match ? 2 : 3) && out[19 + 3 * (a - 1)] == a,
                        "side only " + input[0] + "/" + a);
            }
        }
        // Each known compound with straight as its stem and a side branch.
        for (int[] shape : new int[][]{{9,12,0,1},{9,13,0,1},{16,18,0,2},{16,19,0,2},
                {42,44,45,2},{37,39,56,1},{47,49,53,1},{47,49,53,2}}) {
            byte[] raw = lane(2);
            raw[3] = (byte)(shape[2] == 0 ? 5 : 21);
            for (int j = 0; j < 3; j++) raw[19 + j] = (byte)shape[j];
            int side = shape[3], type = side == 2 ? 8 : 7;
            byte[] near = estimated(raw, type, side, 4, 104, 80, 0, "");
            check(near[3] == 2 && near[4] == 3 && near[19] == (side == 2 ? 3 : 7)
                    && near[20] == 0 && near[21] == 0, "turn hides neutral stem " + Arrays.toString(shape));
            byte[] far = estimated(raw, type, side, 4, 500, 80, 0, "");
            check(far[3] == (shape[2] == 0 ? 13 : 61) && far[4] == 1 && far[19] == shape[0]
                    && far[20] == shape[1] && far[21] == shape[2] && DanpungLaneEstimate.selected(raw, far) == 1,
                    "through leaves straight white and dims every side branch " + Arrays.toString(shape));
            check(DanpungLaneEstimate.selected(raw, raw.clone()) == 0, "white original is not an estimate");
        }
    }

    // In a 40 m queue the OEM can hold the same distance for a minute.
    // AA resumes first. A 500 ms colour tick must not redraw white then cyan.
    static void estimateContinuity() {
        for (int issue = 0; issue <= 11; issue++) {
            Cluster c = reset(true);
            HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
            SystemProperties.set(AA, "2");
            m.turn(8, 2, 4);
            m.pos(issue == 1 ? 1600 : 58);
            DanpungStandard.sample(0, SystemClock.T);
            byte[] f = lane(3);
            f[25] = 3;
            byte[] expected = f.clone();
            distance(c, 40, 0, 0, 0);
            byte[] out = gate(c, f, false);
            check(out[5] == (issue == 1 ? 3 : 2), "first estimate " + issue);
            for (int i = 0; i < 12; i++) {
                phone(DanpungGuide.KEY_AA, 0, 0);
                DanpungStandard.sample(0, SystemClock.T);
                tick(1000);
            }
            check(Arrays.equals(out, c.frame), "queue keeps recommendation " + issue);
            int sent = c.lanes;
            DanpungStandard.sample(9, SystemClock.T);
            switch (issue) {
                case 2: m.turn(7, 1, 4); m.pos(55); break;
                case 3: distance(c, 65535, 15, 15, 0); break;
                case 4: distance(c, 90, 0, 0, 0); break;
                case 5: SystemProperties.set(AA, "1"); break;
                case 6: DanpungMainOwner.cleared(1); break;
                case 7: DanpungMainOwner.sent(2); break;
                case 8: SystemProperties.set("sys.danpung.aaroute", ""); break;
                case 9: SystemProperties.set("sys.danpung.accgen", "9"); break;
                case 10: distance(c, 45, 0, 0, 0); break;
                case 11: distance(c, 5, 0, 0, 0); break;
                default: break;
            }
            tick(500);
            if (issue < 2) {
                check(Arrays.equals(out, c.frame), "departure keeps the same colour " + issue);
                check(c.distance[0] == 40 && Arrays.equals(f, expected), "OEM data unchanged");
                tick(3000);
                check(Arrays.equals(out, c.frame), "colour bound inclusive, independent of departure");
                tick(1);
                check(Arrays.equals(f, c.frame), "no renewal by a repeat");
            } else if (issue == 3 || issue == 4 || issue == 10) {
                check(c.frame[1] == 0, "clear on OFF or new junction " + issue);
            } else if (issue == 9) {
                check(Arrays.equals(out, c.frame) && c.lanes == sent,
                        "never transmit a previous ACC generation into the new one");
            } else {
                check(Arrays.equals(f, c.frame), "stale colour rejected " + issue);
            }
        }
    }

    static void estimateBoundaries() {
        for (int issue = 0; issue < 10; issue++) {
            Cluster c = reset(true);
            HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
            SystemProperties.set(AA, "2");
            m.turn(7, 1, 4);
            m.pos(330);
            DanpungStandard.sample(54, SystemClock.T);
            byte[] f = lane(3);
            distance(c, 280, 0, 0, 0);
            byte[] out = gate(c, f, false);
            check(out[3] == 2, "initial 330/280 " + issue);
            long stamp = SystemClock.T;
            String key = "sys.danpung.aaroute";
            String[] value = SystemProperties.get(key, "").split(";", -1);
            int stock = 280;
            switch (issue) {
                case 0: stock = 260; value[5] = "100"; break; // refreshed step, identical distance
                case 1: stock = 259; break;
                case 2: stock = 260; value[7] = "329"; value[5] = "100"; break;
                case 3: value[4] = "100"; stock = 260; break;
                case 4: DanpungMainOwner.sent(1); break;
                case 5: DanpungMainOwner.sent(1); SystemClock.T++; break;
                case 6: stock = 260; value[10] = "25"; break;
                case 7: stock = 260; value[7] = "331"; break;
                case 8: stock = 260; value[6] = "2"; break;
                case 9: stock = 260; DanpungLaneEstimate.endJunction(); break;
                default: break;
            }
            SystemProperties.set(key, String.join(";", value));
            SystemClock.T += 250;
            byte[] next = DanpungLaneEstimate.display(f, stock, stamp, SystemClock.T);
            check(Arrays.equals(next, issue == 0 || issue == 4 ? out : f), "handoff/measurement " + issue);
            if (issue == 0 || issue == 4) check(DanpungLaneEstimate.matchStage() == 8, "diagnostic");
        }
    }

    static int recommendation(byte[] strip, int meters, long at, int speed) {
        DanpungStandard.sample(speed, SystemClock.T);
        return DanpungLaneEstimate.selected(strip,
                DanpungLaneEstimate.display(strip, meters, at, SystemClock.T));
    }

    private static byte[] turnStrip() {
        byte[] f = lane(2);
        f[3] = f[4] = 5;
        f[19] = 9; f[20] = 12;
        f[22] = 16; f[23] = 18;
        return f;
    }

    private static void publishTurn(long route, long step, int family, int phone, long at) {
        DanpungMainOwner.sent(1);
        DanpungLaneEstimate.publish(route, step, family, true, phone, at, -120, 80, "");
    }

    private static byte[] firstLeft(long route) {
        reset(true);
        DanpungLaneEstimate.endJunction();
        SystemProperties.set(AA, "2");
        byte[] f = turnStrip();
        publishTurn(route, 2, 3, 147, SystemClock.T);
        check(recommendation(f, 150, SystemClock.T, 16) == 3, "first left");
        SystemClock.T += 5000;
        return f;
    }

    /** Original OEM strip, matching directions and measurement intervals from a stopped approach. */
    static void replacedTurn() {
        long route = 8000;
        byte[] f = firstLeft(route), original = f.clone();
        long first = SystemClock.T;
        publishTurn(route, 3, 2, 121, first);
        SystemClock.T = first + 329;
        check(recommendation(f, 120, first - 356, 28) == 0, "first disagreement stays neutral");
        SystemClock.T = first + 1974;
        publishTurn(route, 3, 2, 104, SystemClock.T);
        SystemClock.T += 362;
        check(recommendation(f, 100, SystemClock.T - 130, 31) == 2, "two aligned right measurements");
        SystemClock.T += 2019;
        DanpungLaneEstimate.withdraw();
        check(recommendation(f, 80, SystemClock.T - 147, 31) == 0, "uncertain guidance stays neutral");
        long stockAt = 0;
        for (int[] tick : new int[][] {{63,60,25},{52,50,21},{46,40,16},{40,30,11},{39,30,8}}) {
            SystemClock.T += 2000;
            if (tick[0] != 39) stockAt = SystemClock.T;
            publishTurn(route, 5, 2, tick[0], SystemClock.T);
            check(recommendation(f, tick[1], stockAt, tick[2]) == 2, "confirmed approach " + tick[0]);
        }
        for (int i = 0; i < 21; i++) {
            SystemClock.T += 2000;
            DanpungStandard.sample(0, SystemClock.T);
            byte[] out = DanpungLaneEstimate.display(f, 30, stockAt, SystemClock.T);
            check(out[3] == 15 && out[4] == 2 && out[22] == 3 && out[23] == 0
                    && Arrays.equals(original, f), "39/30 stopped " + i);
        }
    }

    static void reversalBoundaries() {
        for (int issue = 0; issue < 23; ++issue) {
            long route = 8100 + issue;
            byte[] f = firstLeft(route);
            long at = SystemClock.T;
            publishTurn(route, 3, 2, 49, at);
            check(recommendation(f, 50, at, issue == 3 ? 0 : 16) == 0, "first conflicting pair " + issue);
            long dt = 1100, step = 3, measured = 0;
            int phone = 44, stock = 40, speed = 16;
            switch (issue) {
                case 0: dt = 250; break;
                case 1: dt = 3500; break;
                case 2: stock = 50; break; // same fresh OEM distance quantum, new AA distance
                case 3: break; // first reading while stopped
                case 4: speed = 0; break;
                case 5: dt = 249; break;
                case 6: dt = 3501; break;
                case 7: step = 4; break;
                case 8: route++; break;
                case 9: phone = 49; break;
                case 10: phone = 50; break;
                case 11: stock = 51; break;
                case 12: f[2] = 1; break; // changed geometry with the same available directions
                case 13: measured = at; break;
                case 14: measured = at - 1; break;
                case 15: DanpungLaneEstimate.forgetMatch(); break;
                case 16: SystemProperties.P.put("sys.danpung.accgen", 2); break;
                case 17: DanpungStandard.resetSpeed(); speed = -1; break;
                case 18: phone = 48; stock = 25; break; // incompatible countdowns
                case 19:
                    SystemClock.T += 500;
                    check(recommendation(f, 50, at, 0) == 0, "stop breaks confirmation");
                    break;
                case 20:
                    SystemClock.T += 500;
                    DanpungLaneEstimate.withdraw();
                    check(recommendation(f, 50, at, 16) == 0, "missing phone measurement");
                    break;
                case 21: dt = 4000; measured = at + 2000; break; // elapsed after first sample
                case 22:
                    SystemClock.T += 2400;
                    publishTurn(route, 3, 2, 49, SystemClock.T);
                    check(recommendation(f, 50, at, 16) == 0, "repeat never advances first clock");
                    dt = 3700;
                    break;
                default: throw new AssertionError();
            }
            SystemClock.T = at + dt;
            publishTurn(route, step, 2, phone, measured == 0 ? SystemClock.T : measured);
            int result = recommendation(f, stock, stock == 50 ? at : SystemClock.T, speed);
            // A fully paired new destination (8) starts an independent
            // comparison, even if the OEM has not repeated the same strip.
            check(result == (issue <= 2 || issue == 8 ? 2 : 0),
                    "direction conflict " + issue + " got " + result);
        }
        DanpungLaneEstimate.endJunction();
    }

    static void estimateMotion() {
        byte[] strip = lane(3);
        long epoch = 200;
        for (int[] row : new int[][] {
                // age since match, same step, OEM m, AA m, expected
                {1507,0,40,58,3}, {2000,0,40,58,3}, {2001,0,40,58,0},
                {3013,1,30,1600,1}, {3500,1,31,31,3}, {3501,1,40,58,0},
                // At 18 km/h, 3.5 s and one more tick need 20 m plus 10 m.
                {3500,1,30,40,0}, {3500,1,40,30,0}, {3500,1,40,31,3}
        }) {
            reset(true);
            DanpungLaneEstimate.endJunction();
            SystemProperties.set(AA, "2");
            long at = SystemClock.T - 16000;
            DanpungMainOwner.sent(1);
            DanpungLaneEstimate.publish(++epoch, 1, 3, true, row[3], at, -120, 80, "");
            check(recommendation(strip, row[2], at, 0) == (row[3] > 1000 ? 1 : 3), "initial pair");
            SystemClock.T += row[0];
            if (row[1] == 0) {
                DanpungMainOwner.sent(1);
                DanpungLaneEstimate.publish(epoch, 2, 3, true, row[3], SystemClock.T, -120, 80, "");
            }
            check(recommendation(strip, row[2], at, 18) == row[4], "clearance " + Arrays.toString(row));
        }
        // A dropped countdown plus braking defeats latest-speed-only checks.
        // Integrate the simulated velocity samples at 500 ms intervals.
        for (int[] speeds : new int[][] {{28,24,20,16,12}, {22,20,19,17,15,13,12,10}}) {
            reset(true);
            DanpungLaneEstimate.endJunction();
            SystemProperties.set(AA, "2");
            boolean refresh = speeds.length == 5;
            int meters = refresh ? 10 : 30;
            long at = SystemClock.T - (refresh ? 0 : 2500);
            long travel = (SystemClock.T - at) * speeds[0];
            DanpungMainOwner.sent(1);
            DanpungLaneEstimate.publish(++epoch, 1, 3, true, refresh ? 35 : 30, at, -120, 80, "");
            check(recommendation(strip, meters, at, speeds[0]) == 3, "braking start");
            for (int i = 1; i < speeds.length; ++i) {
                SystemClock.T += 500;
                if (refresh) {
                    DanpungMainOwner.sent(1);
                    DanpungLaneEstimate.publish(epoch, 2, 3, true, 35, SystemClock.T, -120, 80, "");
                }
                travel += 250L * (speeds[i-1] + speeds[i]);
                int colour = recommendation(strip, meters, at, speeds[i]);
                check(travel < meters * 3600L || colour == 0, "no stale turn after passage");
            }
            check(travel >= meters * 3600L, "test crosses the junction");
        }
        reset(true);
        DanpungLaneEstimate.endJunction();
        SystemProperties.set(AA, "2");
        long at = SystemClock.T - 16000;
        DanpungMainOwner.sent(1);
        DanpungLaneEstimate.publish(++epoch, 1, 3, true, 30, at, -120, 80, "");
        check(recommendation(strip, 30, at, 0) == 3, "stopped before peak");
        for (int speed : new int[]{18,30,27,22}) {
            SystemClock.T += 500;
            check(recommendation(strip, 30, at, speed) == (speed == 22 ? 0 : 3), "retain peak speed");
        }
    }

    static void estimateLog() throws Exception {
        String previousRoot = DanpungLane.root;
        Path folder = Files.createTempDirectory("danpung-stock-estimate-");
        try {
            DanpungLane.root = folder.toString() + java.io.File.separator;
            for (int[] input : new int[][]{{500,1}, {160,2}, {190,2}, {109,0}}) {
                Cluster c = reset(true);
                HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
                SystemProperties.set(AA, "2");
                m.turn(8, 2, 4);
                m.pos(input[0]);
                distance(c, 160, 0, 0, 0);
                SystemProperties.P.put(DanpungLog.KEY, 1);
                SystemProperties.P.put("sys.danpung.diag", 1);
                DanpungLog.reset();
                Log.LINES.clear();
                byte[] f = lane(3);
                f[2] = 0x11;
                f[25] = 3;
                gate(c, f, false);
                tick(500);
                int pass = 0, repeat = 0, rows = 0;
                for (String row : Log.LINES) {
                    if (row.contains(" stockrow v=1 ")) {
                        int a = rows == 0 ? 7 : rows == 1 ? 1 : 3;
                        int mask = rows == 0 ? 4 : rows == 1 ? 1 : 2;
                        check(row.endsWith(" src=stocknavi stockrow v=1 i=" + (++rows)
                                + " n=3 state=1 a=" + a + " b=0 c=0 why=0 dirs=" + mask),
                                "numeric stock row before highlighting " + row);
                    }
                    if (!row.contains(" stocklanes v=1 ")) continue;
                    check(row.endsWith(" pockets=17 match=" + (input[1] == 0 ? 6 : 0)
                            + " choices=7 estimate=" + input[1]), "stock diagnostic " + row);
                    if (row.contains(" action=pass ")) pass++;
                    if (row.contains(" action=repeat ")) repeat++;
                }
                check(pass == 1 && repeat == 0 && rows == 3, "no redundant follow-up after stock pass");
                Log.LINES.clear();
                f[4] = (byte)128;
                f[25] = (byte)250;
                DanpungLaneEstimate.traceGeometry(f);
                DanpungLaneEstimate.traceGeometry(f.clone());
                int flags = 0, opaque = 0;
                for (String row : Log.LINES) {
                    if (row.endsWith(" i=2 n=3 state=128 a=1 b=0 c=0 why=3 dirs=1")) flags++;
                    if (row.endsWith(" i=3 n=3 state=1 a=250 b=0 c=0 why=2 dirs=3")) opaque++;
                }
                check(flags == 1 && opaque == 1, "position hint is separate from OEM symbols");
            }
        } finally {
            SystemProperties.P.clear();
            DanpungLog.reset();
            Log.LINES.clear();
            DanpungLane.root = previousRoot;
            try (Stream<Path> entries = Files.walk(folder)) {
                for (Path path : (Iterable<Path>) entries.sorted(Comparator.reverseOrder())::iterator) Files.delete(path);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        HostLaneLibrary library = args.length == 0 ? null : new HostLaneLibrary(args[0]);
        if (library != null) library.enable(true);
        Cluster c = reset(true);
        phone(DanpungGuide.KEY_AA, 0, 0);
        byte[] f = lane(3);
        check(gate(c, f, false) == null, "disabled by default");
        SystemProperties.set(AA, "1");
        distance(c, 280, 0, 0, 0);
        SystemClock.T += 20;
        check(Arrays.equals(f, gate(c, f, false)), "AA missing lanes: preserve OEM frame");
        check(Arrays.equals(new int[]{280,0,0,0}, c.distance), "OEM 280 m, not AA 310 m");
        transitions();
        bounds();
        compass();
        fieldStop();
        holdBounds();
        retainedJunction(library);
        inactiveBoundaries();
        betweenCallbacks();
        laneOfferRelay();
        laneOfferBounds();
        laneOfferRecovery();
        estimate();
        earlierJunctions();
        mixedJunctions();
        pocketJunctions();
        turnFamilies();
        estimateContinuity();
        estimateBoundaries();
        estimateMotion();
        replacedTurn();
        reversalBoundaries();
        estimateLog();
        if (library != null) library.expect(true);
        System.out.println("HostStockLanesTest checks=" + checks + (library == null ? " Java" : " JNI"));
    }
}
