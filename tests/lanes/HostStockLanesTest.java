// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.test.RuntimeFixture;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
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
        Runnable duringLane, duringLabel;
        public void updateLaneInfo(byte[] f) {
            lanes++; frame = f.clone();
            Runnable r = duringLane; duringLane = null;
            if (r != null) r.run();
        }
        public void updateRemainDis(int d, int u, int dec, int tg) {
            labels++; distance = new int[]{d, u, dec, tg};
            Runnable r = duringLabel; duringLabel = null;
            if (r != null) r.run();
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
        byte[] f = kr.danpung.dnative.LaneReference.clearFrame(null);
        f[1] = (byte)n;
        for (int i = 0; i < n; i++) {
            f[3+i] = 1;
            f[19+i*3] = (byte)(i == 0 ? 7 : 1);
        }
        return f;
    }
    static Cluster reset(boolean projection) {
        RuntimeFixture.resetOffer();
        SystemProperties.S.clear(); SystemProperties.P.clear(); SystemProperties.DENY.clear();
        SystemProperties.THROW = false;
        SystemClock.T = 123456L;
        RuntimeFixture.resetSpeed();
        RuntimeFixture.resetGuide();
        DanpungGuide.noHandler = true;
        StockPlayback.reset();
        RuntimeFixture.resetNavi();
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
        if (out != null) {
            c.updateLaneInfo(out);
            DanpungLane.naviDelivered(c, out);
        }
        return out;
    }
    static byte[] aaOutput(Cluster cluster, byte[] frame) {
        byte[] out = DanpungLane.aaGate(cluster, frame);
        if (out != null) {
            cluster.updateLaneInfo(out);
            DanpungLane.delivered(DanpungGuide.AA, cluster, out);
        }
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
    // Each Binder callback is allowed to re-enter the Navi hooks. A late
    // return never acknowledges or displays the next junction's pair.
    static void returningStock() {
        StringBuilder failure = new StringBuilder();
        for (int test = 0; test < 10; test++) {
            final Cluster old = reset(true);
            final Cluster fresh = new Cluster();
            final int which = test;
            SystemProperties.set(AA, "1");
            Runnable swap = new Runnable() {
                public void run() {
                    switch (which) {
                        case 0: case 1: case 2:
                            distance(fresh, 185, 0, 0, 0);
                            gate(fresh, lane(5), false);
                            break;
                        case 3: SystemProperties.set(AA, "0"); break;
                        case 4: SystemProperties.set("sys.danpung.accgen", "3"); break;
                        case 5: DanpungLane.projForTest = Boolean.FALSE; break;
                        case 6: phone(DanpungGuide.KEY_CP, 0, 0); break;
                        case 7: phone(DanpungGuide.KEY_AA, 3, 1); break;
                        case 8: DanpungStockLanes.reset(); break;
                        case 9: SystemClock.T++; phone(DanpungGuide.KEY_AA, 0, 0); break;
                    }
                }
            };
            if (test == 1) {
                phone(DanpungGuide.KEY_AA, 0, 0);
                distance(old, 30, 0, 0, 0);
                old.duringLabel = swap;
                gate(old, lane(3), false);
            } else {
                gate(old, lane(3), true);
                distance(old, 30, 0, 0, 0);
                phone(DanpungGuide.KEY_AA, 0, 0);
                if (test == 2) old.duringLabel = swap;
                else old.duringLane = swap;
                tick(350);
            }
            if (test <= 2) {
                tick(500);
                if (fresh.distance == null || fresh.distance[0] != 185 || fresh.labels != 1
                        || fresh.lanes != 1 || fresh.frame[1] != 5 || old.lanes != 1)
                    failure.append(" nested=").append(test).append(" writes=").append(fresh.lanes)
                            .append("/").append(fresh.labels).append(Arrays.toString(fresh.distance));
            } else if (old.lanes != 1 || old.labels != (test == 9 ? 1 : 0)) {
                failure.append(" lease=").append(test).append(" lanes=").append(old.lanes).append(" labels=").append(old.labels);
            }
            checks++;
        }
        check(failure.length() == 0, "returning stock delivery" + failure);
    }

    static void requireOemReturn() {
        for (int parser = 0; parser <= 1; parser++) {
            Cluster c = reset(true);
            SystemProperties.set(AA, "1");
            phone(DanpungGuide.KEY_AA, 0, 0);
            distance(c, 70, 0, 0, 0);
            byte[] f = lane(3);
            byte[] out = parser == 0 ? DanpungLane.naviDataGate(c, f, true)
                    : DanpungLane.naviParserGate(c, f, true);
            check(out == f, "offer is not the OEM return");
            DanpungLane.naviDelivered(new Cluster(), out);
            DanpungLane.naviDelivered(c, out.clone());
            int early = c.labels;
            tick(500); // original invocation threw, so no acknowledgement
            check(early == 0 && c.lanes == 1 && c.labels == 1 && c.distance[0] == 70,
                    "unreturned stock write " + parser + " early=" + early + " resend=" + c.lanes);
            tick(500);
            DanpungLane.naviDelivered(c, out);
            check(c.lanes == 1 && c.labels == 1, "successful retry counted once");
            c = reset(true);
            SystemProperties.set(AA, "1");
            phone(DanpungGuide.KEY_AA, 0, 0);
            distance(c, 45, 0, 0, 0);
            out = parser == 0 ? DanpungLane.naviDataGate(c, f, true)
                    : DanpungLane.naviParserGate(c, f, true);
            check(c.labels == 0, "defer distance until OEM returned");
            c.updateLaneInfo(out);
            DanpungLane.naviDelivered(c, out);
            DanpungLane.naviDelivered(c, out);
            tick(500);
            check(c.lanes == 1 && c.labels == 1 && c.distance[0] == 45, "one delivered label");
        }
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
        check(aaOutput(c, preferred) == preferred, "AA secondary recommendation takes slot");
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
        check(c.distance[0] == 190 && Arrays.equals(c.frame, f), "junction changed without OFF or another strip");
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
        check(RuntimeFixture.samplerRunning(), "speed sampler active even with fixed AR window");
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
        check(c.frame[1] == 5 && c.distance[0] == 170, "the strip stays for the next distance");
        SystemClock.T += 10;
        check(gate(c, lane(4), false)[1] == 4 && c.distance[0] == 170, "new layout after stop");
        check(c.mainWrites == 0, "hold never changes main");
    }

    static void holdBounds() {
        Cluster c = stopped(65);
        beat(500, 1);
        beat(3000L, 2);
        check(c.frame[1] == 5 && c.distance[0] == 90, "bounded departure grace");
        beat(1, 5);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "no blind hold while moving");
        c = stopped(65);
        beat(500, 4);
        SystemClock.T += 3000L + 1;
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
        c = stopped((int) (600000L / 1000));
        beat(1, 0);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "absolute lifetime despite zero speed");
        c = stopped((int) (600000L / 1000));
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
        for (int i = 0; i < 3; ++i) {
            tick(i == 0 ? 1796 : 1345);
            distance(c, 100 - i * 10, 0, 0, 0);
        }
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
        check(Arrays.equals(c.frame, lane(2)) && c.distance[0] == 170, "new distance keeps the shape");
        gate(c, lane(2), false);
        check(c.frame[1] == 2 && c.distance[0] == 170 && c.mainWrites == 0, "next independent OEM junction");

        // A disabled native module has missed part of the OEM stream. It
        // cannot prove that the geometry was never cleared during that gap.
        for (boolean off : new boolean[]{false, true}) {
            c = reset(true);
            SystemProperties.set(AA, "1");
            phone(DanpungGuide.KEY_AA, 0, 0);
            distance(c, 120, 0, 0, 0);
            gate(c, lane(2), false);
            DanpungLane.projForTest = Boolean.FALSE;
            SystemProperties.set(DanpungGuide.KEY_AA, "");
            tick(236);
            library.enable(false);
            try {
                for (int i = 0; i < 3; ++i) {
                    tick(i == 0 ? 1796 : 1345);
                    distance(c, 100 - i * 10, 0, 0, 0);
                    if (off && i == 1) distance(c, 65535, 15, 15, 0);
                }
            } finally { library.enable(true); }
            DanpungLane.projForTest = Boolean.TRUE;
            SystemClock.T += 2450;
            phone(DanpungGuide.KEY_AA, 0, 0);
            distance(c, 70, 0, 0, 0);
            tick(0);
            check(c.lanes == 1 && c.labels == 1, "no mixed pair across a missing native event");
            gate(c, lane(3), false);
            check(c.lanes == 2 && c.labels == 2 && c.frame[1] == 3 && c.distance[0] == 70,
                    "fresh pair after re-enable");
        }
    }

    /** The OEM keeps its strip and increases only the distance. */
    static void keptLayout() {
        Cluster c = reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        DanpungStandard.sample(32, SystemClock.T);
        byte[] raw = lane(4);
        raw[2] = 1; raw[6] = 0;
        raw[19] = 5; raw[28] = 0;
        m.turn(7, 1, 4);
        m.pos(518);
        distance(c, 5, 0, 0, 0);
        gate(c, raw, false);
        check(c.frame[3] == 3 && c.frame[4] == 1, "earlier junction passed straight on");
        SystemClock.T += 690;
        int lanes = c.lanes, labels = c.labels;
        distance(c, 250, 0, 0, 0);
        check(c.lanes == lanes + 1 && c.labels == labels + 1 && Arrays.equals(c.frame, raw)
                && c.distance[0] == 250, "same strip, no old colour and the new distance in one step");
        beat(390, 33);
        check(c.frame[3] == 3 && c.frame[4] == 1 && c.lanes == lanes + 2, "518/250 is another pass");
        for (int i = 0; i < 24; i++) {
            m.pos(508 - 10 * i);
            distance(c, 240 - 10 * i, 0, 0, 0);
            beat(1000, 36);
        }
        check(c.frame[1] == 4 && c.distance[0] == 10, "kept strip counts down");
        SystemClock.T += 530;
        distance(c, 250, 0, 0, 0);
        check(Arrays.equals(c.frame, raw), "plain until the OEM has answered");
        byte[] next = raw.clone();
        next[3] = 5; next[19] = 0x0e; next[20] = 0x0a;
        SystemClock.T += 20;
        check(gate(c, next, false) != null && c.frame[3] == 14, "259/250 is the left turn on the next strip");

        // A new strip arrives 620 ms after the increase. The previous selection does not apply.
        c = reset(true);
        m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        DanpungStandard.sample(80, SystemClock.T);
        byte[] before = arrows(1, 1, 3), after = arrows(7, 1, 1);
        m.turn(25, 1, 9);
        m.pos(324);
        distance(c, 5, 0, 0, 0);
        gate(c, before, false);
        beat(950, 80);
        m.pos(303);
        SystemClock.T += 50;
        distance(c, 290, 0, 0, 0);
        check(Arrays.equals(c.frame, before), "old strip without a colour");
        beat(610, 80);
        check(c.frame[3] == 2 && c.frame[5] == 3, "no left arrow on the old strip: straight on is that branch");
        SystemClock.T += 10;
        gate(c, after, false);
        check(c.frame[3] == 2 && c.frame[4] == 3 && c.frame[5] == 3, "fork left on the strip of this junction");
        for (int i = 0; i < 4; i++) {
            m.pos(290 - 22 * i);
            distance(c, 280 - 20 * i, 0, 0, 0);
            beat(1000, 80);
            check(c.frame[3] == 2 && c.frame[4] == 3, "and it stays " + i);
        }

        // The rise comes 600 ms after the old strip, the next strip 20 ms later. Nothing is chosen on the old one.
        c = reset(true);
        m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        DanpungStandard.sample(32, SystemClock.T);
        m.turn(25, 1, 9);
        m.pos(266);
        distance(c, 5, 0, 0, 0);
        SystemClock.T += 5;
        gate(c, before, false);
        SystemClock.T += 600;
        m.pos(260);
        lanes = c.lanes;
        distance(c, 250, 0, 0, 0);
        check(Arrays.equals(c.frame, before) && c.lanes == lanes + 1 && c.distance[0] == 250, "plain in the step of the rise");
        SystemClock.T += 20;
        gate(c, after, false);
        check(c.frame[3] == 2 && c.frame[4] == 3, "fork left on the next strip");

        // A driven turn is never marked at the next junction of the same strip, the next turn is.
        c = reset(true);
        m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        DanpungStandard.sample(30, SystemClock.T);
        raw = lane(3);
        raw[25] = 3;
        m.turn(8, 2, 4);
        m.pos(17);
        distance(c, 10, 0, 0, 0);
        gate(c, raw, false);
        check(c.frame[5] == 2, "right turn at 17/10");
        SystemClock.T += 900;
        distance(c, 30, 0, 0, 0);
        check(c.frame[5] == 2 && c.distance[0] == 30, "20 m more can be the same junction");
        SystemClock.T += 900;
        distance(c, 51, 0, 0, 0);
        check(Arrays.equals(c.frame, raw) && c.distance[0] == 51, "21 m more is the next one");
        for (int i = 0; i < 3; i++) {
            beat(500, 30);
            check(Arrays.equals(c.frame, raw), "the driven turn does not return");
        }
        m.turn(7, 1, 4);
        m.pos(60);
        beat(100, 30);
        check(c.frame[3] == 2 && c.frame[5] == 3, "next turn on the kept strip");
        // Nothing moves the display's own limits: a strip without a sign of life for 60 s still ends.
        SystemClock.T += 100;
        distance(c, 300, 0, 0, 0);
        for (int i = 0; i < 12; i++) beat(5000, 30);
        check(c.frame[1] == 3, "60 s after the rise");
        beat(1, 30);
        check(c.frame[1] == 0 && Arrays.equals(c.distance, DanpungGuide.OFF), "no longer without a sign of life");
        distance(c, 200, 0, 0, 0);
        beat(500, 30);
        check(c.frame[1] == 0, "a strip that ended stays away");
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
                case 2: tick(10000L + 1); break;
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
        check(aaOutput(o.c, preferred) == preferred && Arrays.equals(o.c.distance, DanpungGuide.OFF),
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
        long replacement=++SystemClock.T;
        DanpungGuide.AA.wire[10]=(int)replacement;
        DanpungGuide.AA.wire[11]=(int)(replacement>>>32);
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
        check(Arrays.equals(result, gate(c, compound, true)), "the same turn 300 m on");
        m.pos(40);
        distance(c, 30, 0, 0, 0);
        tick(500);
        check(c.frame[3] == 14, "40 m before the turn");
        distance(c, 65535, 15, 15, 0);
        distance(c, 30, 0, 0, 0);
        check(Arrays.equals(result, gate(c, compound, true)), "still the same turn after an empty distance");
        m.pos(8);
        distance(c, 5, 0, 0, 0);
        tick(500);
        check(c.frame[3] == 14, "the turn is reached");
        distance(c, 65535, 15, 15, 0);
        distance(c, 30, 0, 0, 0);
        check(Arrays.equals(compound, gate(c, compound, true)), "new junction does not inherit a reached turn");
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

    // Two pairs drawn as separate branches on the same side of each stem.
    static void angularAndArrival() {
        byte[] f = lane(2);
        f[2] = 16;
        f[3] = f[4] = 5;
        f[19] = 14; f[20] = 11;
        f[22] = 21; f[23] = 18;
        f[f.length - 1] = (byte) 0xa5;
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            for (int[] move : new int[][]{
                    {9,1,5,9,15,3}, {7,1,4,14,15,3}, {6,2,3,15,14,2}, {8,2,4,15,9,2},
                    {5,1,3,5,5,0}, {10,2,5,5,5,0}, {11,1,6,5,5,0}, {36,3,14,5,5,0}}) {
                byte[] out = estimated(f, move[0], move[1], move[2], 75, 60, 0, policy);
                byte[] expected = f.clone();
                expected[3] = (byte)move[3]; expected[4] = (byte)move[4];
                check(Arrays.equals(out, expected) && DanpungLaneEstimate.selected(f, out) == move[5],
                        "angle, stem, geometry and tail " + Arrays.toString(move) + policy);
            }
            check(Arrays.equals(estimated(f, 9, 1, 5, 1500, 60, 0, policy), f), "angular match at another point");
            for (int[] change : new int[][]{{3,9}, {4,14}, {3,69}, {2,17}, {20,12}, {21,1}}) {
                byte[] reserved = f.clone();
                reserved[change[0]] = (byte)change[1];
                check(Arrays.equals(estimated(reserved, 9, 1, 5, 75, 60, 0, policy), reserved),
                        "do not guess " + Arrays.toString(change));
            }
            byte[] ordinary = f.clone();
            ordinary[4] = 1; ordinary[22] = 7; ordinary[23] = 0;
            byte[] out = estimated(ordinary, 9, 1, 5, 75, 60, 0, policy);
            check(out[3] == 5 && out[4] == 2, "ordinary direction wins");
            ordinary[4] = 5; ordinary[22] = 14; ordinary[23] = 11;
            check(Arrays.equals(ordinary, estimated(ordinary, 9, 1, 5, 75, 60, 0, policy)), "ambiguous same angle");
            byte[] road = arrows(7, 1, 1, 3);
            for (int[] point : new int[][]{{1700,290,1}, {1200,50,1}, {1100,160,1}, {944,70,1}, {789,290,1},
                    {348,290,1}, {340,290,0}, {43,180,0}, {1000,850,0}, {1000,849,1}}) {
                for (int kind : new int[]{39,40,41,42}) {
                    out = estimated(road, kind, kind == 42 ? 2 : kind == 41 ? 1 : 3, 19,
                            point[0], point[1], 0, policy);
                    check(DanpungLaneEstimate.selected(road, out) == point[2] && out[4] == 1 && out[5] == 1,
                            "only white through before destination " + kind + Arrays.toString(point));
                }
            }
            colours("no through beyond destination", drive(policy, road, new int[][]{
                    {0,32,39,700,250}, {1000,32,39,250,220}, {2000,32,39,100,180}}), 1, 0, 0);
            colours("distance jitter only sustains a proven through on this strip", drive(policy, road, new int[][]{
                    {0,0,39,350,300}, {500,0,39,341,290}, {1000,0,39,328,280}, {1500,0,39,301,270},
                    {2000,0,39,290,260}, {2500,0,39,281,250}, {3000,0,39,279,240}}), 0, 1, 1, 1, 0, 0, 0);
            colours("a countdown rise requires a new proof", drive(policy, road, new int[][]{
                    {0,0,39,210,20}, {500,0,39,200,160}, {1100,0,39,200,160}}), 1, 0, 0);
        }
    }

    static void interveningRightBranch() {
        // A remote instruction is not permission to take the earlier side road.
        for (int[] row : new int[][]{{2,7,1,4,920,290}, {3,26,2,9,1000,270}, {3,26,2,9,840,110}}) {
            int n = row[0], start = n - 2;
            byte[] f = lane(n);
            if (start != 0) {
                f[3] = f[19] = 0;
                f[71] = 1;
            }
            f[19 + 3*start] = 1;
            f[4 + start] = 5;
            f[22 + 3*start] = 16;
            f[23 + 3*start] = 17;
            byte[] wanted = f.clone();
            wanted[4 + start] = 13;
            for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
                byte[] out = estimated(f, row[1], row[2], row[3], row[4], row[5], 0, policy);
                check(Arrays.equals(wanted, out) && DanpungLaneEstimate.selected(f, out) == 1,
                        "preserve the special first row and dim only the side branch " + n);
            }
        }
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
        for (int[] turn : new int[][]{{44,2,13},{46,2,13}}) {
            check(Arrays.equals(circle, estimated(circle, turn[0], turn[1], turn[2], 70, 50, 0, "")),
                    "exit supplies no entry " + turn[0]);
        }
        // Another road name, toll gate, rest area or merge: the road goes on. Passed, never recommended.
        for (int[] turn : new int[][]{{2,3,2},{27,1,10},{28,2,10},{29,3,10}}) for (int aa : new int[]{70, 2800}) {
            byte[] on = estimated(circle, turn[0], turn[1], turn[2], aa, 50, 0, "");
            check(on[3] == 15 && on[4] == 1 && on[5] == 3
                    && DanpungLaneEstimate.selected(circle, on) == 1, "the road goes on " + turn[0] + "/" + aa);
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
        // The distance decides, not the age: 10 s at 36 km/h leave 1200 m, far beyond 270 + 150 + 400 m.
        check(estimated(f, 8, 2, 4, 1300, 270, 10001, "")[6] == 13, "distant step");
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 800, 270, 10001, "")), "700 m left are not clear after 10 s");
        check(Arrays.equals(f, estimated(f, 8, 2, 4, 140, 100, 4000, "")), "no stale aligned turn");

        for (int[] input : new int[][]{{6,2,3},{11,1,6}}) {
            check(estimated(f, input[0], input[1], input[2], 500, 160, 0, "")[6] == 13,
                    "before a slight turn or U-turn " + input[0]);
        }
        // The kind of the next instruction makes no difference. It is 340 m behind this junction.
        for (int[] input : new int[][]{{3,1,3},{15,1,7},{24,2,8},{26,2,9},{2,3,2},{28,2,10}}) {
            check(estimated(f, input[0], input[1], input[2], 500, 160, 0, "")[6] == 13,
                    "before a keep, ramp, split, merge or name change " + input[0]);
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

    /** Type, side and OEM event of the phone's instruction. */
    private static final int[][] STEPS = {{2,3,2},{7,1,4},{8,2,4},{11,1,6},{25,1,9},{26,2,9},{35,1,13},{36,3,14},{39,1,19}};

    /**
     * One recorded stretch: rows of ms, km/h (-1 unknown, 1000 more: known to the phone side only), phone type (0 none,
     * 100 more: other words, 200 more: the same state once more) and metres, OEM metres (0 none).
     */
    static int[] drive(String policy, byte[] strip, int[][] rows) { return drive(policy, strip, strip, rows); }

    /** next: the strip after a rise. A sixth number: 1 it comes now, before the rise; 2 the OEM shows nothing first. */
    static int[] drive(String policy, byte[] strip, byte[] next, int[][] rows) {
        Cluster c = reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager(policy);
        RuntimeFixture.resetSpeed();
        SystemProperties.set(AA, "2");
        long start = SystemClock.T;
        int last = 0, metres = 0;
        boolean empty = true;
        int[] colours = new int[rows.length];
        for (int i = 0; i < rows.length; i++) {
            int[] r = rows[i];
            do {
                SystemClock.T = Math.min(SystemClock.T + 500, start + r[0]);
                phone(DanpungGuide.KEY_AA, 0, 0);
                if (r[1] >= 0 && r[1] < 1000) DanpungStandard.sample(r[1], SystemClock.T);
                tick(0);
            } while (SystemClock.T < start + r[0]);
            if (r[1] >= 1000) DanpungStandard.sample(r[1] - 1000, SystemClock.T);
            if (r[2] != 0) {
                for (int[] step : STEPS) if (step[0] == r[2] % 100 && r[2] != last) {
                    if (r[2] < 100 || r[2] >= 200) m.turn(step[0], step[1], step[2]);
                    else m.input(NavigationMessageTest.state(NavigationMessageTest.step(step[0], "next one")), false,
                            step[1], step[2], -1);
                }
                last = r[2];
                m.pos(r[3]);
            }
            if (r[1] >= 1000) RuntimeFixture.resetSpeed();
            int now = r.length > 5 ? r[5] : 0;
            if (now == 2) {
                distance(c, 65535, 15, 15, 0);
                gate(c, DanpungLane.clearFrame(null), false);
                empty = true;
            }
            if (r[4] != 0) distance(c, r[4], 0, 0, 0);
            if (now == 0 && r[4] > metres + 20 && metres > 0 && strip != next) {
                strip = next;
                gate(c, strip, false);
            } else if (now == 1 || r[4] != 0 && empty) {
                if (metres > 0) strip = next;
                gate(c, strip, false);
                empty = false;
            } else tick(0);
            if (r[4] != 0) metres = r[4];
            colours[i] = c.frame == null ? 0 : DanpungLaneEstimate.selected(strip, c.frame);
        }
        return colours;
    }

    private static byte[] arrows(int... codes) {
        byte[] f = lane(codes.length);
        for (int i = 0; i < codes.length; i++) f[19 + 3 * i] = (byte)codes[i];
        return f;
    }

    private static void colours(String what, int[] got, int... expected) {
        check(Arrays.equals(expected, got), what + " " + Arrays.toString(got));
    }

    /** Every kind of guidance is compared by its distance. The numbers are from recorded drives. */
    static void distanceOnly() {
        byte[] motorway = arrows(1, 1, 2);
        // A distant fork arrives before the first speed sample. The next distance arrives 13 s later.
        colours("far fork", drive("", motorway, new int[][]{
                {0,-1,25,20000,0}, {700,-1,0,0,300}, {1700,102,0,0,250}, {9000,102,0,0,50}, {13400,102,0,0,20}}),
                0, 1, 1, 1, 1);
        // Without a speed the distance must be clear at 40 m/s: 355 - 28 is 47 m behind, 400 - 32 is 118 m behind.
        colours("near without speed", drive("", motorway, new int[][]{
                {0,-1,7,355,0}, {700,-1,0,0,280}, {900,-1,7,400,0}, {1700,-1,0,0,250}}), 0, 0, 1, 1);
        // The phone is silent. The way driven, the rounding and its uncertainty of 40 m/s count, not 10 s.
        colours("silent phone", drive("", motorway, new int[][]{
                {0,36,25,2000,0}, {31000,36,0,0,270}, {33000,36,0,0,250}}), 0, 1, 1);
        colours("silent phone, not clear", drive("", motorway, new int[][]{
                {0,36,25,2000,0}, {34000,36,0,0,240}, {36000,36,0,0,220}}), 0, 0, 0);
        // The left branch of this fork uses the straight arrow on a straight/right strip.
        byte[] fork = arrows(1, 1, 1, 1, 2, 2);
        colours("undrawn branch", drive("", fork, new int[][]{
                {0,109,25,345,0}, {950,109,0,0,280}, {2010,109,25,283,250}}), 0, 5, 5);
        colours("undrawn branch far ahead", drive("", fork, new int[][]{{0,109,25,622,0}, {950,109,0,0,280}}), 0, 1);
        colours("undrawn turn", drive("", fork, new int[][]{
                {0,109,7,345,0}, {950,109,0,0,280}, {2010,109,7,283,250}}), 0, 0, 0);
        colours("undrawn branch without the other side", drive("", arrows(1, 1), new int[][]{
                {0,109,25,345,0}, {950,109,0,0,280}}), 0, 0);
        // The next right turn lies 210 m beyond a strip without a straight arrow.
        colours("no straight arrow", drive("", arrows(7, 3), new int[][]{{0,45,8,274,0}, {500,45,0,0,60}}), 0, 0);
    }

    /** The phone's left fork ends 105 to 119 m before the lane point. */
    private static int[] early(String policy, int kmh) {
        int[][] rows = {{0,0,25,275,0}, {1120,0,25,219,0}, {2060,0,25,219,0}, {2810,0,0,0,290}, {3340,0,25,162,0},
                {3420,0,0,0,270}, {4020,0,0,0,250}, {4050,0,25,162,0}, {4350,0,0,0,0}, {4630,0,0,0,230},
                {5110,0,25,104,0}, {5230,0,0,0,210}, {5850,0,0,0,190}, {6390,0,25,104,0}, {6440,0,0,0,180},
                {7070,0,0,0,160}, {7110,0,25,45,0}, {7670,0,0,0,140}, {8070,0,25,45,0}, {8280,0,0,0,120}};
        for (int[] r : rows) {
            r[1] = kmh;
            if (r[3] != 0) r[3] = r[3] * kmh / 102;
            if (r[4] != 0) r[4] = r[4] * kmh / 1020 * 10;
        }
        return drive(policy, arrows(8, 8, 2, 2), rows);
    }

    static void earlyInstruction() {
        for (int kmh : new int[]{60, 102, 110, 120, 125, 130}) {
            int[] got = early(HostRouteFilterTest.P2, kmh);
            check(got[3] == 0, "seen for less than 1 s at " + kmh);
            for (int i = 8; i < got.length; i++) check(got[i] == 3, "early fork at " + kmh + Arrays.toString(got));
        }
        // A stricter limit of the user stays exact.
        for (int colour : early(HostRouteFilterTest.P2.replace("-120,80", "-90,80"), 102)) check(colour == 0, "-90 m");
        // Both junctions are plausible at this separation and speed.
        int[] doubtful = drive("", arrows(7, 1, 3), new int[][]{{0,86,8,177,0}, {1040,86,8,148,0}, {1240,86,0,0,280},
                {1940,86,0,0,270}, {2030,86,8,124,0}, {2580,86,0,0,250}, {3050,81,8,101,0}, {3160,81,0,0,240},
                {3840,81,0,0,220}, {4060,81,8,78,0}, {4520,81,0,0,210}, {5050,75,8,57,0}, {5190,75,0,0,190}});
        for (int colour : doubtful) check(colour == 0, "doubtful " + Arrays.toString(doubtful));
        // The last 10 m of a completed turn belong to a junction before the next strip.
        colours("finished turn", drive("", arrows(1, 3), new int[][]{
                {0,5,8,10,0}, {400,5,0,0,120}, {1500,5,8,9,0}, {2600,5,0,0,120}}), 0, 0, 0, 0);
        // The first look must still have 100 m to go.
        colours("first seen at 99 m", drive("", arrows(1, 3), new int[][]{
                {0,18,8,99,0}, {100,18,0,0,180}, {1000,18,8,94,170}, {2000,18,8,89,170}}), 0, 0, 0, 0);
        colours("first seen at 100 m", drive("", arrows(1, 3), new int[][]{
                {0,18,8,100,0}, {100,18,0,0,180}, {1000,18,8,95,170}, {2000,18,8,90,170}}), 0, 0, 0, 2);
    }

    private static String[] sample() { return SystemProperties.get(DanpungLaneEstimate.KEY, "").split(";", -1); }

    /** What the phone's app publishes for its messages. */
    static void phoneSamples() {
        byte[] strip = arrows(1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
            // A road name change carries the right turn's distance until the turn returns.
            int[] got = drive(policy, strip, new int[][]{{0,32,8,67,0}, {830,32,0,0,50}, {1390,32,8,48,0},
                    {2100,32,8,48,0}, {3350,32,0,0,30}, {3380,32,2,30,0}, {4080,28,2,21,0}, {4630,28,0,0,20},
                    {5410,28,2,17,0}, {5910,22,0,0,10}, {6130,22,8,17,0}});
            for (int i = 1; i < got.length; i++) check(got[i] == 2, "carried turn " + i + Arrays.toString(got));
            // The right turn returns after the OEM distance has decreased twice.
            got = drive(policy, strip, new int[][]{{0,38,8,96,90}, {1990,38,8,72,70}, {2650,38,2,63,0},
                    {3160,38,0,0,60}, {3760,38,0,0,50}, {4050,33,8,61,0}, {4660,33,8,51,0}, {5050,33,0,0,40}});
            for (int colour : got) check(colour == 2, "carried turn " + Arrays.toString(got));
        }
        // A little farther than the turn it can still be the turn: no direction, never straight on.
        colours("nearby name change", drive("", arrows(1, 3), new int[][]{
                {0,23,7,17,0}, {1000,23,2,37,0}, {1100,23,0,0,20}, {1500,23,2,30,0}, {2500,23,2,22,10}}), 0, 0, 0, 0, 0);
        colours("the next name change", drive("", arrows(1, 3), new int[][]{
                {0,23,7,17,0}, {1000,23,2,68,0}, {1100,23,0,0,60}}), 0, 0, 1);

        // The clock starts with the first receipt of the metres. The same metres with a new text are not new.
        reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        m.turn(25, 1, 9);
        m.pos(219);
        String[] first = sample();
        SystemClock.T += 940;
        m.input(NavigationMessageTest.state(NavigationMessageTest.step(25, "other text")), false, 1, 9, -1);
        m.pos(219);
        String[] same = sample();
        check(same[8].equals(first[8]) && same[5].equals(first[5]) && !same[3].equals(first[3]), "same metres, first clock");
        SystemClock.T += 1280;
        m.pos(162);
        check(Long.parseLong(sample()[8]) == Long.parseLong(first[8]) + 2220 && sample()[5].equals(first[5]), "new metres");
        SystemClock.T += 1000;
        m.turn(8, 2, 4);
        m.pos(162);
        check(Long.parseLong(sample()[8]) == Long.parseLong(first[8]) + 3220 && !sample()[5].equals(first[5]),
                "another instruction starts its own clock");
    }

    /** A name change carries on a turn only as far as the car has driven. Standing time is no way. */
    static void nameChangeAfterStop() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
            for (int stand : new int[]{10000, 20000, 60000}) {
                for (int turn : new int[]{310, 130}) {
                    int go = 3000 + stand;
                    int[] got = drive(policy, strip, new int[][]{{0,30,8,turn+20,50}, {1200,30,8,turn+10,40},
                            {2400,30,8,turn,30}, {3000,0,0,0,0}, {go-1000,0,8,turn,0}, {go,12,0,0,0},
                            {go+600,12,2,28,20}, {go+1700,12,2,24,0}, {go+3600,12,8,turn-20,10}, {go+4100,12,0,0,0}});
                    String what = "turn at " + turn + " after " + stand + Arrays.toString(got);
                    // 130 m away it could still be the turn's own distance, so there is no colour. It is never the turn.
                    for (int i = 0; i < got.length; i++)
                        check(got[i] == 1 || turn == 130 && (i == 6 || i == 7) && got[i] == 0, what);
                }
            }
        }
        // The way of a real drive still belongs to the turn: 1.5 s at 50 km/h.
        colours("carried at speed", drive("", strip, new int[][]{{0,50,8,90,80}, {1000,50,8,76,66},
                {2500,50,2,55,45}, {3500,50,2,41,31}}), 2, 2, 2, 2);
        // It also carries on a real "straight on".
        colours("carried straight on", drive("", strip, new int[][]{{0,50,36,96,86}, {1000,50,36,82,72},
                {2000,50,2,68,58}, {3000,50,2,54,44}}), 5, 5, 5, 5);
    }

    /** The same wording now refers to a right turn 514 m farther away. */
    static void recalculatedTurn() {
        byte[] strip = arrows(7, 1, 3);
        int[][] rows = {{0,36,8,160,150}, {2000,36,8,140,130}, {4000,36,8,120,110}, {7000,36,8,90,80}, {8000,36,8,700,70},
                {9500,36,8,685,60}, {11000,36,8,670,40}, {14000,36,8,640,10}};
        int[] got = drive("", strip, rows);
        colours("recalculated", got, 2, 2, 2, 2, 1, 1, 1, 1);
        got = drive(HostRouteFilterTest.P2, strip, rows);
        check(got[3] == 2 && got[5] == 1 && got[7] == 1, "recalculated, filter on " + Arrays.toString(got));
        for (int i = 4; i < rows.length; i++) rows[i][3] = 140 - 10 * (rows[i][0] / 1000 - 8);
        colours("50 m more, now 70 m behind", drive("", strip, rows), 2, 2, 2, 2, 1, 1, 1, 1);

        reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        m.turn(8, 2, 4);
        m.pos(90);
        long step = Long.parseLong(sample()[5]);
        SystemClock.T += 1000;
        m.pos(140);
        check(Long.parseLong(sample()[5]) == step, "50 m more");
        SystemClock.T += 1000;
        m.pos(191);
        check(Long.parseLong(sample()[5]) > step, "51 m more begin a new instruction");

        // The next turn may have the same words. It is not the one that was just made.
        Cluster c = reset(true);
        m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        DanpungStandard.sample(20, SystemClock.T);
        m.turn(8, 2, 4);
        m.pos(12);
        distance(c, 10, 0, 0, 0);
        gate(c, strip, false);
        check(c.frame[5] == 2, "first right turn");
        beat(1000, 20);
        m.pos(395);
        distance(c, 65535, 15, 15, 0);
        gate(c, DanpungLane.clearFrame(null), false);
        beat(9000, 20);
        m.pos(345);
        distance(c, 340, 0, 0, 0);
        gate(c, strip, false);
        check(c.frame[1] == 3 && c.frame[5] == 2, "next right turn with the same words");
    }

    /**
     * The phone corrects the distance of the same turn. The colour follows the two distances, so many small steps end
     * like one large one. {type, colour}, the car drives or stands.
     */
    static void driftingDistance() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
                for (int[] way : new int[][]{{8,2}, {7,3}}) {
            int type = way[0], blue = way[1];
            colours("outside input", drive(policy, strip, new int[][]{{0,18,type,137,140}, {1000,23,type,133,130},
                    {2200,31,type,173,120}, {3300,31,type,213,110}, {4400,31,type,253,100}, {5500,31,type,293,90}}),
                    blue, blue, 1, 1, 1, 1);
            int[] got = drive(policy, strip, new int[][]{{0,18,type,137,140}, {1000,23,type,133,130}, {2200,31,type,700,120},
                    {3300,31,type,690,110}, {4400,31,type,680,100}, {5500,31,type,670,90}});
            check(got[1] == blue && got[3] == 1 && got[5] == 1, "one jump " + Arrays.toString(got));
            // {metres more each time, times}, with the same state, with it once more and with other words.
            for (int[] rise : new int[][]{{50,2}, {50,4}, {49,3}, {40,4}, {25,6}, {25,9}, {10,12}, {5,12}, {60,1},
                    {60,2}, {50,1}, {25,2}, {5,10}})
                for (int state : new int[]{0, 200, 100}) for (int kmh : new int[]{0, 36}) {
                    int[][] small = new int[rise[1] + 5][], once = new int[small.length][];
                    for (int i = 0; i < small.length; i++) {
                        // 36 km/h are 10 m a second. The phone's metres count down as well.
                        int left = 200 - (kmh == 0 ? 0 : 10 * i), more = rise[0] * Math.max(0, Math.min(i - 1, rise[1]));
                        int[] r = {1000 * i, kmh, type + (i % 2 == 1 ? state : 0), left + more, i == 0 || kmh != 0 ? left : 0};
                        small[i] = r;
                        once[i] = r.clone();
                        once[i][3] = left + (i <= rise[1] ? 0 : rise[0] * rise[1]);
                    }
                    int[] a = drive(policy, strip, small), b = drive(policy, strip, once);
                    String what = Arrays.toString(rise) + " state " + state + " at " + kmh + policy + Arrays.toString(a)
                            + Arrays.toString(b);
                    int last = small.length - 1, end = rise[0] * rise[1] <= 50 ? blue : 1;
                    check(a[1] == blue && b[1] == blue && a[last] == end && b[last] == end, "small steps " + what);
                    for (int i = 2; i <= last; i++) if (rise[0] * Math.min(i - 1, rise[1]) <= 50) check(a[i] == blue, i + what);
                }
            // The other way round. 180 m before the lane point no turn belongs to it. P1 first holds such a drop back.
            for (int kmh : new int[]{0, 36}) if (!policy.equals(HostRouteFilterTest.P1)) {
                int[][] small = new int[8][], once = new int[8][];
                for (int i = 0; i < 8; i++) {
                    int left = 270 - (kmh == 0 ? 0 : 10 * i);
                    small[i] = new int[]{1000 * i, kmh, type, left - 45 * Math.max(0, Math.min(i - 1, 4)),
                            i == 0 || kmh != 0 ? left : 0};
                    once[i] = small[i].clone();
                    once[i][3] = left - (i < 5 ? 0 : 180);
                }
                for (int[][] rows : new int[][][]{small, once}) {
                    got = drive(policy, strip, rows);
                    check(got[1] == blue && got[3] == blue && got[7] == 0, "earlier turn at " + kmh + policy
                            + Arrays.toString(got));
                }
            }
            // An error of the position goes up and down within 50 m.
            int[] error = {0, 20, -15, 45, -30, 49, 0, -45, 50, 10, 40, 0};
            int[][] rows = new int[error.length][];
            for (int kmh : new int[]{0, 36}) {
                for (int i = 0; i < rows.length; i++) {
                    int left = 180 - (kmh == 0 ? 0 : 10 * i);
                    rows[i] = new int[]{1000 * i, kmh, type, left + error[i], i == 0 || kmh != 0 ? left : 0};
                }
                for (int colour : got = drive(policy, strip, rows)) check(colour == blue, "position error " + Arrays.toString(got));
            }
            // A correction that is taken back brings the blue back at once.
            got = drive(policy, strip, new int[][]{{0,0,type,150,150}, {1000,0,type,190,0}, {2000,0,type,230,0},
                    {3000,0,type,270,0}, {9000,0,0,0,0}, {10000,0,type,230,0}, {11000,0,type,190,0}, {12000,0,type,150,0},
                    {20000,0,0,0,0}});
            check(got[0] == blue && got[4] == 1 && got[8] == blue, "taken back " + Arrays.toString(got));
            // The turn is made, and the same words follow for the next one: the colour stays until the next picture.
            got = drive(policy, strip, new int[][]{{0,20,type,29,30}, {1000,20,type,23,20}, {2000,20,type,17,0},
                    {3000,20,type,12,10}, {4000,20,type + 200,390,0}, {5000,20,type,384,5}, {6000,20,type,378,0},
                    {7000,20,type,372,370}, {8000,20,type,366,360}});
            for (int i = 0; i < got.length; i++) check(got[i] == blue || i == 7, "next turn " + i + Arrays.toString(got));
            // In the last 50 m the wheels may already turn while the phone has moved on: plain, not white.
            got = drive(policy, strip, new int[][]{{0,20,type,59,40}, {2000,20,type,48,30}, {4000,20,type,37,20},
                    {5500,20,15 - type,900,10}});
            check(got[2] == blue && got[3] == 0, "moved on early " + Arrays.toString(got));
        }
    }

    /** A nearer correction can invalidate a white through arrow just as it can a blue turn. */
    static void nearerCorrection() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (int type : new int[]{7, 8, 36}) for (int start : new int[]{300, 370, 650}) for (int gap : new int[]{169, 170, 171, 190}) {
                int[][] rows = new int[13][];
                for (int i = 0; i < rows.length; i++) {
                    int stock = 300 - 10 * i;
                    rows[i] = new int[]{i * 1000, 36, type, i < 2 ? start - 10 * i : i <= 8 ? stock - gap : stock, stock};
                }
                int[] got = drive(policy, strip, rows);
                int blue = type == 7 ? 3 : type == 8 ? 2 : 5, first = start == 300 ? blue : 1;
                check(got[1] == first && got[8] == (gap > 170 ? 0 : first) && got[12] == blue,
                        "nearer correction " + type + "/" + start + "/" + gap + policy + Arrays.toString(got));
            }
    }

    /** The lane layout changes after the turn. Only an actual rise can promote the next instruction. */
    static void latePocket() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (int next : new int[]{36, 7}) for (int delay : new int[]{1499, 1500, 1501, 1800})
                for (byte[] pocket : new byte[][]{arrows(7, 1, 1, 3), arrows(7, 3)})
                    for (int stock : new int[]{5, 10, 11, 30, 31}) {
                        int[] got = drive(policy, strip, pocket, new int[][]{
                                {0,20,8,35,0}, {1000,20,8,29,0}, {2000,20,8,23,30}, {3000,20,8,17,20},
                                {4000,15,next,50,0}, {5000,10,next,47,10}, {5000+delay,0,0,0,0,1},
                                {5030+delay,0,0,0,stock}, {7100,0,next,45,0}, {10000,0,next,45,stock},
                                {20000,0,next,45,stock}});
                        String what = "late pocket " + next + "/" + delay + "/" + stock + policy + Arrays.toString(got);
                        check(got[5] == 2 && got[6] == (delay <= 1500 ? 2 : 0), what);
                        if (stock == 31) {
                            int expected = next == 7 ? 3 : pocket[1] == 4 ? 5 : 0;
                            check(got[8] == expected, "next junction " + what);
                        } else {
                            for (int i = 7; i < got.length; i++) check(got[i] == 2 || got[i] == 0, what);
                        }
                    }
    }

    /** Never keep the completed turn at the next red light or infer passage from braking. */
    static void closeLightAndBraking() {
        byte[] before = arrows(7,7,1,1), after = arrows(7,1,1);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            for (int stop : new int[]{0,1000,4000,8000}) for (int inc : new int[]{5,10,15,20,21}) {
                int b = stop + 5000;
                int[] got = drive(policy, before, after, new int[][]{
                        {0,36,7,54,50},{1000,36,7,44,40},{2000,36,7,34,30},{3000,30,7,26,20},
                        {4000,16,7,15,10},{5000,10,7,9,5},{b,stop == 0 ? 10 : 0,7,9,0},
                        {b+500,5,8,406,0},{b+1400,12,8,403,0},{b+2250,15,8,399,5+inc},
                        {b+2260,15,0,0,0,1},{b+3450,15,8,394,5},{b+5000,0,8,390,0},{b+61000,0,8,390,0}});
                String what = "close light " + stop + "/" + inc + policy + Arrays.toString(got);
                check(got[5] == 3 && got[6] == 3, what);
                for (int i = 9; i < got.length; ++i) check(got[i] == 0 || got[i] == 1, what);
                if (inc > 20) check(got[10] == 1, what);
            }
            for (int speed : new int[]{45,55,65,85,100}) for (boolean lag : new boolean[]{false,true}) {
                int[] got = drive(policy, before, new int[][]{
                        {0,speed,7,100,100},{1000,speed,7,80,80},{2000,speed,7,60,60},
                        {3000,speed,7,42,0},{4000,speed,7,24,0},{5000,speed,8,413,0},
                        {6000,speed,8,409,0},{7000,lag ? speed : 10,8,407,0},
                        {8000,3,8,405,5},{9000,0,8,405,0},{30000,0,8,405,0}});
                check(got[2] == 3, "approach");
                for (int colour : got) check(colour == 0 || colour == 3,
                        "deceleration " + speed + "/" + lag + policy + Arrays.toString(got));
            }
        }
    }

    /** The OEM can skip OFF and the last 45 m. The next point starts only 10 m above the old reading. */
    static void nextAfterTurn() {
        byte[] before = arrows(1, 3), after = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (boolean stop : new boolean[]{false, true}) for (int gap : new int[]{4000, 18000})
                for (boolean pictureFirst : new boolean[]{true, false}) {
                    int at = 2000 + gap, speed = stop ? 0 : 36;
                    int turn = stop ? 55 : 190;
                    int start = gap == 4000 ? 330 : stop ? 200 : 330;
                    int[] got = drive(policy, before, after, new int[][]{
                            {1000,36,8,55,55}, {1500,36,8,50,50}, {2000,36,0,0,45},
                            {5500,36,7,start,0}, {at-500,36,7,gap == 4000 ? start : turn,0},
                            {at,speed,0,0,pictureFirst ? 0 : 55,pictureFirst ? 1 : 0},
                            {at+10,speed,0,0,pictureFirst ? 55 : 0,pictureFirst ? 0 : 1},
                            {at+1500,speed,0,0,stop ? 55 : 40}, {at+3000,speed,0,0,stop ? 55 : 25}});
                    String why = "new junction after " + gap + "/" + stop + "/" + pictureFirst + policy + Arrays.toString(got);
                    check(got[2] == 2, why);
                    int expected = gap == 4000 || !stop ? 1 : 3;
                    for (int i = 6; i < got.length; i++) check(got[i] == expected, why);
                }
        // Neither a matching countdown nor a stop with a small correction identifies a new junction.
        for (int speed : new int[]{0, 36}) {
            int end = speed == 0 ? 9500 : 6000;
            int[] got = drive("", before, after, new int[][]{
                    {1000,36,8,55,55}, {1500,36,8,50,50}, {2000,36,0,0,45},
                    {5500,36,7,330,speed == 0 ? 44 : 0}, {end,speed,0,0,0,1}, {end+10,speed,0,0,speed == 0 ? 55 : 5}});
            check(got[5] == 0 || got[5] == 2, "same junction " + speed + Arrays.toString(got));
        }
    }

    /**
     * Another picture of the same junction, as for a lane that begins 50 m before it. It gets its colour at once from the
     * distance that still counts, and keeps it at the red light. The picture of the next junction looks alike: only the
     * rise of the OEM distance tells.
     */
    static void pocketLane() {
        byte[] strip = arrows(1, 3), pocket = arrows(1, 1, 3), left = arrows(7, 1), more = arrows(7, 7, 1);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            for (int side = 2; side < 4; side++) for (int stock : new int[]{100, 60, 50, 40, 20, 10})
                for (int kmh : new int[]{0, 20}) for (int late : new int[]{1, 500, 1400}) {
                    int type = side == 2 ? 8 : 7, go = 3500 + late;
                    int[][] rows = {{0,20,type,stock + 20,stock + 20}, {2000,20,type,stock + 9,stock + 10},
                            {3500,20,type,stock + 1,stock}, {go,kmh,0,0,0,1}, {go + 1000,kmh,0,0,0},
                            {go + (kmh == 0 ? 30000 : 1400),kmh,0,0,0}};
                    int[] got = drive(policy, side == 2 ? strip : left, side == 2 ? pocket : more, rows);
                    for (int colour : got) check(colour == side, "pocket lane at " + stock + " m, " + kmh + " km/h, " + late + " ms"
                            + policy + Arrays.toString(got));
                }
            // The turn is already reached, then the picture changes. Without an arrow for it the lanes stay plain.
            for (byte[] next : new byte[][]{pocket, arrows(1, 1)}) {
                int[] got = drive(policy, strip, next, new int[][]{{0,20,8,29,30}, {1000,20,8,23,20}, {2000,20,8,17,0},
                        {3000,20,8,12,10}, {4000,10,2,411,0}, {4200,8,0,0,0,1}, {5000,0,2,408,0}, {30000,0,0,0,0}});
                for (int i = 0; i < got.length; i++) check(got[i] == (i < 5 || next == pocket ? 2 : 0),
                        "reached " + i + Arrays.toString(got));
            }
            // The next junction 230 m on: the rise comes first and its picture later. The turn made never marks it.
            for (int late : new int[]{1, 20, 600, 1450, 1800}) for (int[] next : new int[][]{{25,240,3}, {8,240,2}, {8,900,1}}) {
                byte[] second = arrows(7, 1, 3);
                List<int[]> rows = new ArrayList<>(Arrays.asList(new int[][]{{0,20,8,29,30}, {1000,20,8,23,20}, {2000,20,8,17,0},
                        {3000,20,8,12,10}, {4000,20,next[0] + (next[0] == 8 ? 200 : 0),next[1] + 5,0},
                        {5000,20,next[0],next[1],5}}));
                rows.add(new int[]{6000,20,0,0,230,3});
                rows.add(new int[]{6000 + late,20,0,0,0,1});
                rows.add(new int[]{8000,20,next[0],next[1] - 17,220});
                rows.add(new int[]{9000,20,0,0,0});
                int[] got = drive(policy, strip, second, rows.toArray(new int[0][]));
                check(got[9] == next[2], "next junction, picture after " + late + Arrays.toString(next) + Arrays.toString(got));
                check(next[2] == 2 || got[7] != 2 && got[8] != 2, "old turn " + late + Arrays.toString(next)
                        + Arrays.toString(got));
            }
        }
    }

    /**
     * {turn, next instruction, colour of the turn} at a speed. drops: how often the distance has fallen at the last one.
     * The picture comes "at" ms after that, or first at the same time. known: 1000 while only the phone side has a speed.
     */
    private static void reached(String policy, byte[] strip, int[] way, int kmh, int drops, int known, int at, boolean first) {
        List<int[]> rows = new ArrayList<>();
        int second = kmh * 10 / 36, last = Math.min(17, 14 + second), end = 1000 * drops;
        for (int i = drops; i >= 0; i--) rows.add(new int[]{end - 1000 * i,known + kmh,way[0],last + i * second,0});
        rows.add(first ? drops : drops + 1, new int[]{end + at,(at > 0 ? 0 : known) + kmh,0,0,20});
        for (int[] r : new int[][]{{1000,kmh * 3 / 4,33,0}, {2000,kmh / 2,33,10}, {4000,0,33,0}, {13000,0,33,0}})
            rows.add(new int[]{end + r[0],r[1],way[1],last + r[2] - second / 2,r[3]});
        int[] got = drive(policy, strip, rows.toArray(new int[0][]));
        String what = Arrays.toString(way) + " at " + kmh + ", " + drops + " drops, picture " + at + "/" + first + "/" + known
                + policy + Arrays.toString(got);
        for (int i = got.length - 4; i < got.length; i++) if (kmh > 0 && drops > 0) check(got[i] == way[2], i + what);
        // A standing car has reached nothing: the phone has changed its mind. One distance alone may be a wrong first one.
        if ((kmh == 0 || drops == 0) && way[1] % 200 != way[0]) check(got[got.length - 1] != way[2], "not reached " + what);
    }

    /**
     * The app of the picture starts to read the speed with it. The first reading comes "read" ms after the phone has moved
     * on, with "left" metres to the turn, to an instruction "gap" metres behind it. {turn, next instruction, its colour}
     */
    private static int[] unread(String policy, int[] way, int kmh, int left, int gap, int at, int read) {
        int second = kmh * 10 / 36, stock = (left + second * (1000 - at) / 1000 + 9) / 10 * 10;
        List<int[]> rows = new ArrayList<>();
        for (int i = 3; i >= 0; i--) rows.add(new int[]{3000 - 1000 * i,1000 + kmh,way[0],left + second + i * second,0});
        rows.add(at < 0 ? 3 : 4, new int[]{3000 + at,1000 + kmh,0,0,stock});
        rows.addAll(Arrays.asList(new int[][]{{4000,1000 + kmh,way[1],left + gap,0}, {3999 + read,-1,0,0,0}, {4000 + read,kmh,0,0,0},
                {6000,kmh / 2,way[1],left + gap - second,0}, {8000,0,way[1],left + gap - second,0}, {17000,0,0,0,0}}));
        return drive(policy, arrows(7, 1, 3), rows.toArray(new int[0][]));
    }

    /**
     * The first picture comes in the last second before a turn, before or after the last distance of the phone. Then the
     * phone moves on to an instruction close behind. The car makes the turn, so that one is not for this picture.
     */
    static void latePicture() {
        byte[] strip = arrows(7, 1, 3);
        int[] times = {-500, -250, -100, -50, -10, -1, 0, 1, 10, 50, 100, 250, 500, 999, 1000};
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            for (int next : new int[]{36, 7}) for (int first : new int[]{2999, 3001, 3400}) {
                int[][] rows = {{0,20,8,35,0}, {1000,20,8,29,0}, {2000,20,8,23,0}, {3000,20,8,17,0}, {first,20,0,0,20},
                        {4000,15,next,50,0}, {5000,10,next,47,10}, {7000,0,next,45,0}, {16000,0,next,45,0}};
                if (first < 3000) { int[] swap = rows[3]; rows[3] = rows[4]; rows[4] = swap; }
                colours("outside input " + first, drive(policy, strip, rows), 0, 0, 0, first < 3000 ? 2 : 0, 2, 2, 2, 2, 2);
            }
            for (int[] way : new int[][]{{8,36,2}, {8,7,2}, {7,36,3}, {7,8,3}, {8,208,2}, {7,207,3}, {8,39,2}, {8,2,2}})
                for (int kmh : policy.isEmpty() ? new int[]{0, 5, 10, 15, 20, 30, 60} : new int[]{20})
                    for (int drops : new int[]{0, 1, 2, 3, 5}) for (int known : new int[]{0, 1000}) {
                        for (int at : kmh == 20 && drops < 3 ? times : new int[]{-1, 1, 500})
                            reached(policy, strip, way, kmh, drops, known, at, at < 0);
                        reached(policy, strip, way, kmh, drops, known, 0, true);
                    }
            // Without a speed nobody knows how near the turn was. The next instruction does not take its place, also not one
            // 25 m behind it. The way driven until the first reading tells that the turn was reached.
            for (int[] way : new int[][]{{8,36,2}, {8,7,2}, {7,8,3}}) for (int kmh : new int[]{10, 20, 60})
                for (int left : new int[]{4, 12}) for (int gap : new int[]{25, 50}) for (int at : new int[]{1, 300, 500, 600, 999})
                    for (int read : new int[]{100, 600}) {
                        int[] got = unread(policy, way, kmh, left, gap, at, read);
                        for (int colour : got) check(colour == 0 || colour == way[2], "no speed yet " + Arrays.toString(way) + kmh
                                + " km/h, " + left + "+" + gap + " m, picture " + at + ", read " + read + Arrays.toString(got));
                    }
            // The way before the first reading is a guess. A stock distance that comes late does not turn it over.
            for (int[] way : new int[][]{{8,7,2}, {7,8,3}}) for (int at : new int[]{500, 998}) {
                int[] got = drive(policy, arrows(7, 1, 3), new int[][]{{0,1060,way[0],34,0}, {1000,1060,way[0],17,0},
                        {1000 + at,1060,0,0,20}, {2000,1045,way[1],42,0}, {2499,-1,0,0,0}, {2500,45,0,0,0}, {3100,45,0,0,10},
                        {3500,45,0,0,0}, {4000,30,0,0,0}, {4500,0,0,0,0}, {14000,0,0,0,0}});
                for (int colour : got) check(colour == 0 || colour == way[2], "guessed way " + at + Arrays.toString(got));
            }
            // With 40 m left the phone has only changed its mind, and its new instruction is used after the first reading.
            for (int next : new int[]{36, 7}) for (int read : new int[]{100, 600}) {
                int[] got = unread(policy, new int[]{8, next}, 20, 40, 15, 500, read);
                check(got[got.length - 1] == (next == 36 ? 5 : 3), "changed before the first reading " + next
                        + Arrays.toString(got));
            }
            // It stands in the approach, and a wrong first distance is corrected. The turn is still reached.
            for (int first : new int[]{29, 10}) for (int next : new int[]{36, 7}) for (int at : new int[]{-1, 1, 500}) {
                List<int[]> rows = new ArrayList<>(Arrays.asList(new int[][]{{0,20,8,first,0}, {1000,20,8,29,0}, {2000,0,8,23,0},
                        {3000,0,8,23,0}, {33000,0,0,0,0}, {34000,20,8,23,0}, {35000,20,8,17,0}, {36000,15,next,50,0},
                        {37000,10,next,47,10}, {39000,0,next,45,0}, {60000,0,next,45,0}}));
                rows.add(at < 0 ? 6 : 7, new int[]{35000 + at,20,0,0,20});
                int[] got = drive(policy, strip, rows.toArray(new int[0][]));
                for (int i = 8; i < got.length; i++) check(got[i] == 2, "stop, first " + first + ", " + next + "/" + at
                        + Arrays.toString(got));
            }
        }
    }

    private static NavigationMessageTest.Wire wire() { return new NavigationMessageTest.Wire(); }

    private static byte[] position(int meters, int seconds) {
        byte[] distance = wire().integer(1, meters).text(2, "" + meters).integer(3, 1).bytes();
        byte[] whole = wire().integer(1, 90000).text(2, "90").integer(3, 1).bytes();
        return wire().message(1, wire().message(1, distance).integer(2, seconds).bytes()).message(2, wire().message(1, whole)
                .text(2, "12:34").integer(3, 345).bytes()).bytes();
    }

    /** A camera lies halfway to the right turn. */
    static void foreignDistance() throws Exception {
        for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
            reset(true);
            HostRouteFilterTest.Manager m = HostRouteFilterTest.manager(policy);
            SystemProperties.set(AA, "2");
            DanpungAaRoute route = new DanpungAaRoute();
            m.turn(8, 2, 4);
            m.pos(682);
            DanpungNav.Snapshot s = DanpungNav.snapshot(m, SystemClock.T);
            route.readyAt = s.positionAt;
            route.sent(s, SystemClock.T);
            route.foreign = false;
            route.publishLane(4, 2, SystemClock.T);
            String[] turn = sample();
            check("2".equals(turn[6]) && "682".equals(turn[7]), "right turn");
            SystemClock.T += 1070;
            m.input(NavigationMessageTest.state(NavigationMessageTest.step(2, "camera")), false, 3, 2, -1);
            m.input(NavigationMessageTest.position(341, 3000), true, 0, 0, 341);
            s = DanpungNav.snapshot(m, SystemClock.T);
            route.readyAt = s.positionAt;
            DanpungTurn.emittedMeters = 341;
            route.sent(s, SystemClock.T);
            route.foreign = true;
            DanpungMainOwner.sent(1);
            route.publishLane(2, 3, SystemClock.T);
            String[] kept = sample();
            check(!kept[3].equals(turn[3]), "new receipt");
            kept[3] = turn[3];
            check(Arrays.equals(turn, kept), "the alert's distance is never a sample");
        }
        // Filter off: neither the 0 m at the camera nor the turn behind it in the same message ends the sample.
        byte[] turn = NavigationMessageTest.step(8, "turn");
        byte[] camera = wire().message(1, wire().integer(1, 2).bytes()).message(2, wire().text(1, "camera").bytes()).bytes();
        for (boolean both : new boolean[]{false, true}) {
            reset(true);
            HostGpmModel m = HostGpmModel.start("");
            SystemProperties.set(AA, "2");
            m.go(1000, 36);
            m.state(NavigationMessageTest.state(turn), "turn", 2, 4);
            m.go(1010, 36);
            m.position(position(682, 99), 682);
            String[] before = sample();
            check("682".equals(before[7]), "right turn before the alert");
            m.go(2000, 36);
            m.state(both ? NavigationMessageTest.state(camera, turn) : NavigationMessageTest.state(camera), "camera", 3, 2);
            for (int[] at : new int[][]{{2010,341}, {3010,331}, {4010,0}, {5010,0}}) {
                m.go(at[0], 36);
                m.position(position(at[1], 99), at[1]);
                String[] kept = sample();
                check(kept.length == before.length, "alert " + at[1] + " m, second step " + both);
                kept[3] = before[3];
                check(Arrays.equals(before, kept), "alert " + at[1] + " m " + Arrays.toString(kept));
            }
            // The turn goes on from its own metres.
            m.go(6000, 36);
            m.state(NavigationMessageTest.state(turn), "turn", 2, 4);
            m.go(6010, 36);
            m.position(position(632, 92), 632);
            check("632".equals(sample()[7]) && sample()[6].equals("2"), "after the alert " + Arrays.toString(sample()));
        }
    }

    /** A phone strip covers the OEM strip through a stop. Only the moving part counts towards the turn. */
    static void phoneLaneTakeover() throws Exception {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (boolean driving : new boolean[]{false, true}) for (boolean repeat : new boolean[]{false, true}) {
                Cluster c = reset(true);
                HostGpmModel m = HostGpmModel.start(policy);
                SystemProperties.set(AA, "2");
                int first = driving ? 140 : 60;
                m.go(1000, 36);
                phone(DanpungGuide.KEY_AA, 0, 0);
                m.state(NavigationMessageTest.state(NavigationMessageTest.step(8, "turn")), "turn", 2, 4);
                m.position(position(first, 10), first);
                distance(c, first, 0, 0, 0);
                gate(c, strip, false);
                check(DanpungLaneEstimate.selected(strip, c.frame) == 2, "right before phone strip");
                int writes = c.lanes, labels = c.labels;
                for (int dt = 500; dt <= 20000; dt += 500) {
                    boolean moving = driving && dt <= 8000;
                    m.go(1000 + dt, moving ? 36 : 0);
                    if (repeat && dt == 20000) m.position(position(first, 10), first);
                    phone(DanpungGuide.KEY_AA, 3, 1);
                    distance(c, moving ? first - dt / 100 : 58, 0, 0, 0);
                    tick(0);
                }
                check(c.lanes == writes && c.labels == labels, "no writes while the phone owns the slot");
                m.go(21500, 18);
                phone(DanpungGuide.KEY_AA, 0, 0);
                distance(c, 55, 0, 0, 0);
                tick(0);
                m.go(22000, 0);
                phone(DanpungGuide.KEY_AA, 0, 0);
                tick(0);
                check(c.lanes > writes && c.distance[0] == 55 && DanpungLaneEstimate.selected(strip, c.frame) == 2,
                        "right after phone strip " + first + "/" + repeat + policy + Arrays.toString(c.frame));
            }
    }

    /** The phone is silent for some seconds while the car drives on. All that time is way, but no stop is. */
    static void silentPhone() {
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (int kmh : new int[]{18, 36, 72, 108}) for (int silent : new int[]{1000, 3000, 4000, 6000, 9000}) {
                int second = kmh * 10 / 36, first = 10 + silent / 1000 * second;
                reset(true);
                HostRouteFilterTest.Manager m = HostRouteFilterTest.manager(policy);
                SystemProperties.set(AA, "2");
                m.turn(8, 2, 4);
                for (int[] at : new int[][]{{0,first + 2 * second}, {1000,first + second}, {1000,first}, {silent,10}}) {
                    SystemClock.T += at[0];
                    DanpungStandard.sample(kmh, SystemClock.T);
                    m.pos(at[1]);
                }
                String what = kmh + " km/h, silent for " + silent + " " + policy;
                check("3".equals(sample()[11]) && "10".equals(sample()[7]), what + Arrays.toString(sample()));
                // The metres of the next step come before its state: they are not the turn just reached. A filter may hold them.
                SystemClock.T += 1000;
                DanpungStandard.sample(kmh, SystemClock.T);
                m.pos(350);
                check("0".equals(sample()[6]) || !policy.isEmpty() && "10".equals(sample()[7]), "next metres, " + what
                        + Arrays.toString(sample()));
            }
        // {km/h before and after the silence, its ms and those of a stop in it, metres after it, can the car have driven that}.
        // It was 100 m before.
        for (int[] way : new int[][]{{36,36,6000,0,40,1}, {36,36,6000,0,10,0}, {36,18,6000,0,40,1}, {36,36,60000,50000,40,0},
                {36,36,60000,50000,60,1}, {0,36,60000,0,40,0}, {36,0,60000,0,40,0}, {0,36,60000,0,60,1}, {36,-1,60000,0,40,0},
                {36,-1,60000,0,60,1}, {-1,-1,60000,0,79,0}}) {
            reset(true);
            HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
            SystemProperties.set(AA, "2");
            m.turn(8, 2, 4);
            for (int metres = 120; metres >= 100; metres -= 10) {
                SystemClock.T += 1000;
                if (metres > 100 || way[0] >= 0) DanpungStandard.sample(metres > 100 ? 36 : way[0], SystemClock.T);
                else RuntimeFixture.resetSpeed();
                m.pos(metres);
            }
            SystemClock.T += way[2];
            DanpungStandard.stood = way[3];
            if (way[1] >= 0) DanpungStandard.sample(way[1], SystemClock.T);
            else RuntimeFixture.resetSpeed();
            m.pos(way[4]);
            DanpungStandard.stood = 0;
            check(sample()[11].equals("" + (1 + 2 * way[5])), "way " + Arrays.toString(way) + Arrays.toString(sample()));
        }
    }

    /**
     * The phone falls silent well before the car stops, or repeats the same distance for
     * 10 s of driving. The two distances still belong together, so the colour stays for the whole red light, also on
     * another picture and on one that comes only in the silence.
     */
    static void silentStop() {
        byte[] strip = arrows(7, 1, 3), pocket = arrows(7, 7, 1, 3, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            for (int side = 2; side < 4; side++) for (int second : new int[]{5, 10, 15})
                for (int stop : new int[]{5, 10, 20, 40, 60, 75}) for (int behind : new int[]{0, 35})
                    for (int order = 0; order < 4; order++) {
                        // 0: silent, 1: the same metres again, 2: another picture at the stop, 3: the first one after 4 s.
                        int type = side == 2 ? 8 : 7, kmh = second * 36 / 10, silent = (74 + second) / second;
                        int left = stop + silent * second, last = left + behind;
                        List<int[]> rows = new ArrayList<>();
                        for (int i = 2; i >= 0; i--) rows.add(new int[]{2000 - 1000 * i,kmh,type,last + i * second,
                                order == 3 ? 0 : left + i * second});
                        for (int i = 1; i <= silent; i++) rows.add(new int[]{2000 + 1000 * i,kmh,order == 1 ? type : 0,last,
                                order == 3 && i < 4 ? 0 : left - i * second});
                        int at = 2000 + 1000 * silent;
                        rows.add(new int[]{at + 500,0,0,0,0,order == 2 ? 1 : 0});
                        for (int more : new int[]{1500, 3000, 60000}) rows.add(new int[]{at + more,0,order == 1 ? type : 0,last,0});
                        // The phone speaks again, first with the light still red.
                        rows.add(new int[]{at + 61000,0,type,stop + behind,0});
                        rows.add(new int[]{at + 62000,0,type,stop + behind,0});
                        int[] got = drive(policy, strip, order == 2 ? pocket : strip, rows.toArray(new int[0][]));
                        for (int i = order == 3 ? 3 + silent : 0; i < got.length; i++) check(got[i] == side, "silent stop " + i
                                + " " + kmh + " km/h, " + stop + " m, " + behind + " m, order " + order + policy
                                + Arrays.toString(got));
                    }
            // The speed reading is gone for the last seconds of the way as well.
            for (int side = 2; side < 4; side++) for (int blind : new int[]{3, 12, 20}) for (int stop : new int[]{10, 40, 75}) {
                List<int[]> rows = new ArrayList<>();
                for (int i = 0; i < 24; i++) rows.add(new int[]{1000 * i,i > 23 - blind ? -1 : 36,i < 3 ? side == 2 ? 8 : 7 : 0,
                        stop + 230 - 10 * i,stop + 230 - 10 * i});
                for (int at : new int[]{23500, 25000, 60000}) rows.add(new int[]{at,0,0,0,0});
                int[] got = drive(policy, strip, rows.toArray(new int[0][]));
                for (int colour : got) check(colour == side, "no speed for " + blind + " s, " + stop + " m" + policy + Arrays.toString(got));
            }
            // Farther than 50 m behind the lane point it stays white, near that limit as well, and new metres still count.
            for (int[] way : new int[][]{{170,70}, {120,67}}) {
                int[] got = drive(policy, strip, new int[][]{{0,36,8,way[0],way[1]}, {1000,36,8,way[0]-10,way[1]-10},
                        {2000,36,0,0,0}, {2500,0,0,0,way[1]-17}, {4000,0,0,0,0}, {60000,0,0,0,0}});
                for (int colour : got) check(colour == 1, "white at the stop " + Arrays.toString(way) + Arrays.toString(got));
            }
            int[] got = drive(policy, strip, new int[][]{{0,36,8,170,170}, {1000,36,8,160,160}, {5000,36,0,0,120},
                    {9000,36,0,0,80}, {9500,0,0,0,0}, {20000,0,8,150,0}, {21000,0,8,150,0}, {40000,0,8,80,0}, {41000,0,8,80,0}});
            colours("corrected at the stop" + policy, new int[]{got[3], got[4], got[6], got[8]}, 2, 2, 1, 2);
        }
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
        for (int[] shape : new int[][]{{9,12,0,1},{9,13,0,1},{16,17,0,2},{16,18,0,2},{16,19,0,2},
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
                check(Arrays.equals(out, c.frame), "colour as long as the distance after the departure");
                tick(1);
                check(Arrays.equals(f, c.frame), "no colour without a distance");
            } else if (issue == 11) {
                check(Arrays.equals(out, c.frame), "a late countdown keeps the colour");
            } else if (issue == 3) {
                check(c.frame[1] == 0, "clear on OFF");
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
                case 0: stock = 260; break; // 70 m apart for a moment
                case 1: stock = 100; break;
                case 2: stock = 260; value[7] = "329"; value[5] = "100"; break;
                case 3: value[4] = "100"; stock = 260; break;
                case 4: DanpungMainOwner.sent(1); break;
                case 5: DanpungMainOwner.sent(1); SystemClock.T++; break;
                case 6: stock = 260; value[10] = "25"; break;
                case 7: stock = 260; value[7] = "331"; break;
                case 8: stock = 260; value[6] = "2"; value[5] = "100"; break;
                case 9: DanpungLaneEstimate.endJunction(); break;
                default: break;
            }
            SystemProperties.set(key, String.join(";", value));
            SystemClock.T += 250;
            int[] receipt = new int[13];
            byte[] next = DanpungLaneEstimate.matchStockLayout(f, stock, stamp, SystemClock.T, receipt);
            // More than 50 m apart straight on is the way, for the same instruction, a new one and after a new limit.
            // 4: the same distances, an unpaired receipt. 9: the strip ended 330 m before the turn.
            if (issue < 3 || issue >= 6 && issue <= 8) check(DanpungLaneEstimate.selected(f, next) == 1, "white " + issue);
            else check(Arrays.equals(next, issue == 4 || issue == 9 ? out : f), "handoff/measurement " + issue);
            if (issue == 4) check(receipt[8] == 8, "diagnostic");
        }
    }

    static int recommendation(byte[] strip, int meters, long at, int speed) {
        DanpungStandard.sample(speed, SystemClock.T);
        return DanpungLaneEstimate.selected(strip,
                DanpungLaneEstimate.matchStockLayout(strip, meters, at, SystemClock.T));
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
        DanpungLaneEstimate.publish(route, step, family, true, true, phone, at, -120, 80, "");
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
            byte[] out = DanpungLaneEstimate.matchStockLayout(f, 30, stockAt, SystemClock.T);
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
                case 17: RuntimeFixture.resetSpeed(); speed = -1; break;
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
        // The colour ends 20 m past the last OEM countdown value, never earlier and with every speed counted.
        for (int[] speeds : new int[][] {{28,28}, {28,24,20,16,12}, {36,18,9,0,0,9}, {-1,-1}, {108,54}}) {
            for (int meters : new int[]{40, 10}) {
                reset(true);
                DanpungLaneEstimate.endJunction();
                SystemProperties.set(AA, "2");
                long at = SystemClock.T;
                DanpungMainOwner.sent(1);
                DanpungLaneEstimate.publish(++epoch, 1, 3, true, true, meters + 15, at, -120, 80, "");
                int kmh = speeds[0] < 0 ? 144 : speeds[0];
                check(recommendation(strip, meters, at, speeds[0]) == 3, "at the lane point");
                long travel = 0;
                for (int i = 1; travel <= (meters + 20) * 3600L; i++) {
                    SystemClock.T += 100;
                    int speed = speeds[Math.min(i / 5, speeds.length - 1)];
                    if (speed < 0) RuntimeFixture.resetSpeed();
                    int next = speed < 0 ? 144 : speed;
                    travel += 100L * Math.max(kmh, next);
                    kmh = next;
                    check(recommendation(strip, meters, at, speed) == (travel <= (meters + 20) * 3600L ? 3 : 0),
                            "held " + Arrays.toString(speeds) + " " + meters + " m after " + travel / 3600);
                }
                // Without any reading 40 m/s was only a guess. The first one shows that the car stands.
                check(recommendation(strip, meters, at, 0) == (kmh == 144 ? 3 : 0), "braking does not bring it back");
            }
        }
    }

    /** One colour per picture. Each stretch is a recorded one. */
    static void heldColour() {
        byte[] strip = arrows(1, 16);
        strip[4] = 5; strip[23] = 18;
        // The right turn ends before the lane point. A new straight recommendation would be premature.
        int[] got = drive("", strip, new int[][]{{0,18,8,118,0}, {710,18,0,0,190}, {990,18,8,113,0}, {1950,18,8,107,180},
                {3010,19,8,101,0}, {5020,20,8,89,170}, {7040,22,8,76,160}, {9050,25,8,61,150}, {11090,28,8,44,130},
                {13100,27,8,27,110}, {15130,25,8,13,100}, {16140,24,8,7,90}, {17160,23,7,864,0}, {17220,23,0,0,80},
                {18500,20,7,861,70}, {20190,16,7,857,0}, {21280,0,7,856,0}, {27230,0,7,849,0}});
        for (int i = 3; i < got.length; i++) check(got[i] == 2, "right turn on one picture " + Arrays.toString(got));
        // The same transition with no previous colour and a distant roundabout.
        colours("a finished turn is not followed by straight on", drive("", arrows(7, 1, 3), new int[][]{
                {0,86,8,148,0}, {200,86,0,0,280}, {2020,81,8,101,240}, {4030,75,8,57,190}, {6060,73,8,15,150},
                {7050,73,35,4300,140}, {8050,73,35,4300,110}}), 0, 0, 0, 0, 0, 0, 0);
        // The last metres of the previous turn say nothing about the new picture.
        colours("a turn already finished", drive("", arrows(1, 3), new int[][]{
                {0,7,8,20,0}, {400,7,0,0,140}, {1600,7,8,18,130}, {2600,7,7,795,0}}), 0, 0, 0, 1);

        // The phone advances past the fork while the strip still shows 110 m.
        colours("fork driven", drive("", arrows(8, 8, 2, 2), new int[][]{{0,102,25,104,120}, {2000,104,25,45,120},
                {3740,104,0,0,110}, {4010,105,2,656,0}, {4390,105,0,0,90}, {6230,105,2,597,40}, {7430,105,0,0,5}}),
                3, 3, 3, 3, 3, 3, 3);
        // The upcoming destination has no direction of its own.
        colours("destination after the turn", drive("", arrows(7, 1, 3), new int[][]{{0,32,8,86,120}, {1000,41,8,77,110},
                {4000,32,8,39,90}, {7000,40,8,9,70}, {8000,40,39,389,60}, {11290,27,39,362,40}, {11980,27,0,0,0}}),
                2, 2, 2, 2, 2, 2, 2);
        colours("a separate junction before the destination", drive("", arrows(7, 1, 3), new int[][]{
                {0,32,39,389,60}, {1000,32,39,380,50}}), 1, 1);
        // A new direction before the turn requires two readings.
        colours("a new decision", drive("", arrows(7, 3), new int[][]{{0,18,8,137,140}, {1290,23,8,133,130},
                {3300,31,7,118,120}, {4310,31,7,107,110}, {5330,31,7,99,100}}), 2, 2, 0, 3, 3);
        // Another turn at the same point: after two readings, not before.
        colours("two turns in one picture", drive("", arrows(7, 1, 3), new int[][]{{0,20,8,60,90}, {2000,20,8,49,80},
                {6000,20,8,27,60}, {8500,20,8,13,50}, {9500,20,7,75,45}, {10500,20,7,69,40}, {12000,20,7,61,30}}),
                2, 2, 2, 2, 2, 3, 3);
        // No flicker while the phone and the OEM repeat their last metres in a queue.
        colours("queue", drive("", strip, new int[][]{{0,18,8,18,20}, {1500,12,8,16,10}, {3500,5,0,0,0},
                {6000,0,8,16,0}, {9000,4,0,0,0}, {11000,4,8,12,0}}), 2, 2, 2, 2, 2, 2);

        // The next junction has the same strip. The OEM sends it before the distance.
        Cluster c = reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        DanpungStandard.sample(9, SystemClock.T);
        byte[] raw = arrows(7, 1, 3);
        m.turn(7, 1, 4);
        m.pos(11);
        distance(c, 10, 0, 0, 0);
        gate(c, raw, false);
        check(c.frame[3] == 2, "left turn");
        beat(1560, 9);
        gate(c, raw, false);
        SystemClock.T += 460;
        m.turn(7, 1, 4);
        m.pos(499);
        beat(210, 9);
        SystemClock.T += 650;
        distance(c, 210, 0, 0, 0);
        check(Arrays.equals(c.frame, raw) && c.distance[0] == 210, "no old colour beside the new distance");
        beat(500, 9);
        check(c.frame[3] == 3 && c.frame[4] == 1, "the made turn does not mark the next junction");
    }

    /** The phone changes its instruction before the car has reached it: the old colour ends, two readings decide. */
    static void changedInstruction() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
            // Red light 40 m before the right turn. {type, metres, last colour}
            for (int[] next : new int[][]{{36,39,5}, {7,39,3}, {7,900,0}}) {
                int[] got = drive(policy, strip, new int[][]{{0,30,8,67,57}, {1200,30,8,57,47}, {2400,30,8,48,38},
                        {3600,30,8,40,30}, {4000,0,0,0,0}, {13600,0,next[0],next[1],0}, {14600,0,next[0],next[1],0},
                        {70000,0,0,0,0}, {73600,0,0,0,0}, {74600,20,next[0],next[1]-6,0}, {75600,20,next[0],next[1]-12,20},
                        {76600,20,next[0],next[1]-18,0}, {77600,20,next[0],next[1]-24,10}});
                String what = "red light, " + next[0] + " at " + next[1] + Arrays.toString(got);
                for (int i = 0; i < got.length; i++) if (i != 11)
                    check(got[i] == (i < 5 ? 2 : i < 11 ? 0 : next[2]), what);
            }
            // The same at 30 km/h, 48 m before the turn.
            int[] got = drive(policy, strip, new int[][]{{0,30,8,75,65}, {1200,30,8,66,56}, {2400,30,8,57,47},
                    {3600,30,8,48,38}, {3900,30,36,46,0}, {4950,30,36,37,28}, {5950,30,36,28,19}, {6950,30,36,19,10}});
            check(got[3] == 2 && got[4] == 0 && got[5] == 5 && got[6] == 5 && got[7] == 5,
                    "straight on after all " + Arrays.toString(got));
        }
        // Reached or not: {metres left, km/h, metres of the next instruction, 100 ms later, colour}. The car has come here.
        long route = 8300;
        for (int[] end : new int[][]{{15,0,900,3}, {16,0,900,0}, {15,0,16,3}, {15,0,15,0}, {15,0,14,0},
                {46,104,656,3}, {47,104,656,0}, {23,30,900,3}, {25,30,900,0}}) {
            reset(true);
            DanpungLaneEstimate.endJunction();
            SystemProperties.set(AA, "2");
            long at = SystemClock.T;
            publishTurn(++route, 2, 3, end[0] + 3, at);
            recommendation(strip, end[0], at, Math.max(end[1], 5));
            at = SystemClock.T += 1000;
            publishTurn(route, 2, 3, end[0], at);
            check(recommendation(strip, end[0], at, Math.max(end[1], 5)) == 3, "left turn");
            SystemClock.T += 100;
            DanpungMainOwner.sent(1);
            DanpungLaneEstimate.publish(route, 3, 0, false, false, end[2], SystemClock.T, -120, 80, "");
            check(recommendation(strip, end[0], at, end[1]) == end[3], "reached " + Arrays.toString(end));
        }
        // The way driven is summed up. After a stop the time before it does not count.
        reset(true);
        DanpungLaneEstimate.endJunction();
        SystemProperties.set(AA, "2");
        long at = SystemClock.T;
        publishTurn(++route, 2, 3, 40, at);
        check(recommendation(strip, 30, at, 0) == 3, "left turn");
        for (int i = 0; i < 120; i++) {
            SystemClock.T += 500;
            recommendation(strip, 30, at, 0);
        }
        SystemClock.T += 500;
        check(recommendation(strip, 30, at, 20) == 3, "starting");
        DanpungMainOwner.sent(1);
        DanpungLaneEstimate.publish(route, 3, 0, false, false, 900, SystemClock.T, -120, 80, "");
        check(recommendation(strip, 30, at, 20) == 0, "37 m before the turn");
    }

    /** A real "straight on" keeps its blue like a turn, but it does not bar the white of the next picture part. */
    static void reachedStraight() {
        byte[] strip = arrows(7, 1, 3);
        for (int[] next : new int[][]{{8,800}, {2,800}}) {
            int[] got = drive("", strip, new int[][]{{0,50,36,110,100}, {1000,50,36,96,86}, {2000,50,36,82,72},
                    {3000,50,36,68,58}, {4000,50,36,54,44}, {5000,50,36,40,30}, {6000,50,36,26,16},
                    {6900,50,next[0],next[1],0}, {7500,50,0,0,10}, {8000,50,next[0],next[1]-8,0}});
            for (int colour : got) check(colour == 5, "straight on, then " + next[0] + Arrays.toString(got));
        }
        colours("another decision before it", drive("", strip, new int[][]{{0,50,36,110,100}, {1000,50,36,96,86},
                {2000,50,8,900,72}, {3000,50,8,886,58}}), 5, 5, 1, 1);
        colours("straight on ends far before the lane point", drive("", strip, new int[][]{{0,40,36,130,260},
                {1000,40,36,119,250}, {11000,40,36,8,140}, {12000,40,8,900,130}}), 0, 0, 0, 1);
    }

    /**
     * A right turn across a bus lane has no arrow on this strip. The car is waiting when the phone
     * moves on. The lanes stay plain, straight on is not the way.
     */
    static void turnWithoutArrow() {
        for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
            for (byte[] strip : new byte[][]{arrows(7, 1, 1, 0), arrows(7, 1, 1)}) {
                for (int next : new int[]{25, 2, 7, 36}) {
                    int[] got = drive(policy, strip, new int[][]{{0,40,8,88,90}, {1000,40,8,78,80}, {2000,35,8,68,70},
                            {3000,30,8,59,60}, {4000,25,8,52,0}, {5000,20,8,47,50}, {6700,20,8,35,40}, {8500,20,8,27,30},
                            {10300,16,8,19,20}, {11000,16,8,14,0}, {12000,12,next,411,0}, {13500,4,next,407,10},
                            {16000,0,next,407,0}, {23000,0,next,407,0}, {25000,11,next,402,5}, {26000,15,next,398,0}});
                    for (int colour : got) check(colour == 0, "turn without an arrow, then " + next + Arrays.toString(got));
                }
            }
        }
        // The turn is 300 m behind the lane point: straight on is the way here, before and after the phone's silence.
        int[] got = drive("", arrows(7, 1, 1), new int[][]{{0,40,8,388,90}, {1000,40,8,378,80}, {5000,20,8,347,50},
                {10300,0,8,319,20}, {23000,0,8,319,0}, {25000,11,8,315,5}});
        for (int colour : got) check(colour == 1, "a later turn without an arrow " + Arrays.toString(got));
        // A new route number changes nothing in a turn that was made: {metres left, colour}.
        byte[] strip = arrows(7, 1, 3);
        long route = 8500;
        for (int[] end : new int[][]{{15,0}, {40,1}}) {
            reset(true);
            DanpungLaneEstimate.endJunction();
            SystemProperties.set(AA, "2");
            long at = SystemClock.T;
            publishTurn(++route, 2, 3, end[0] + 3, at);
            recommendation(strip, end[0], at, 5);
            at = SystemClock.T += 1000;
            publishTurn(route, 2, 3, end[0], at);
            check(recommendation(strip, end[0], at, 5) == 3, "left turn");
            SystemClock.T += 100;
            publishTurn(++route, 3, 2, 900, SystemClock.T);
            check(recommendation(strip, end[0], at, 0) == end[1], "new route " + end[0] + " m before the turn");
        }
    }

    /**
     * Two lane points close together, each 2 m behind its instruction, the third 300 m on. The car stands for 8 s, 7 m
     * before number "stop". The phone moves on 12 m before an instruction, the OEM 2 m behind a lane point.
     * order: 0 the strip after the rise, 1 half a second before it, 2 nothing for half a second before it.
     * ahead: the metres of the next instruction come one reading before its state.
     */
    private static int[][] twoPoints(int[] types, int gap, int stop, int order, boolean ahead) {
        List<int[]> rows = new ArrayList<>();
        int[] at = {60, 60 + gap, 360 + gap};
        double x = 0;
        for (int t = 0, i = types[0] == 0 ? 1 : 0, state = i, wait = 0, last = 0; x < 62 + gap; t += 500) {
            boolean stand = x >= at[stop] - 7 && wait++ < 16;
            if (t % 1000 == 0) state = i;
            while (at[i] - x <= 12) i++;
            if (!ahead) state = i;
            double left = 62 + (x < 64 ? 0 : gap) - x, step = stand ? 0 : 20 / 7.2;
            int stock = left > 7.5 ? (int)Math.ceil(left / 10) * 10 : 5, what = x < 64 && x + step >= 64 ? order : 0;
            rows.add(new int[]{t, stand ? 0 : 20, t % 1000 == 0 ? types[state] : 0, (int)Math.round(at[i] - x),
                    what == 2 || stock == last ? 0 : stock, what, x < 64 ? 0 : 1});
            last = stock;
            x += step;
        }
        return rows.toArray(new int[0][]);
    }

    /** A lane point belongs to the instruction whose way left fits it better. */
    static void twoPointsClose() {
        byte[] strip = arrows(7, 1, 3), other = arrows(1, 7, 3), bus = arrows(7, 1, 1, 0);
        // {first, second, third instruction, colour before and after the rise}
        for (int[] way : new int[][]{{8,7,8,2,3}, {7,8,25,3,2}, {36,8,7,5,2}, {8,108,7,2,2}, {8,8,2,2,2}, {0,8,7,-1,2}}) {
            for (int gap : new int[]{35, 45, 50}) for (int stop = 0; stop < 2; stop++) for (int order = 0; order < 6; order++)
                for (byte[] next : new byte[][]{strip, other}) for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
                    int[][] rows = twoPoints(way, gap, stop, order % 3, order > 2);
                    int[] got = drive(policy, strip, next, rows);
                    String what = Arrays.toString(way) + " " + gap + " m, stop " + stop + ", order " + order
                            + (next == strip ? ", same strip" : ", other strip") + Arrays.toString(got);
                    for (int i = 0; i < got.length; i++) {
                        boolean behind = rows[i][6] == 1;
                        // Plain in the step of the rise, and while the OEM shows the next strip early or nothing.
                        if (rows[i][5] != 0 || behind && rows[i - 1][6] == 0) check(got[i] == 0 || got[i] == way[3]
                                || got[i] == way[4], what);
                        else if (behind || way[3] >= 0) check(got[i] == way[behind ? 4 : 3], i + what);
                    }
                }
        }
        // Two instructions fall within the same 20 m window. The new turn wins after two readings.
        colours("15 m apart", drive("", strip, new int[][]{{0,20,8,31,30}, {1800,20,8,21,20}, {3000,20,8,14,0},
                {4000,20,7,23,10}, {5000,20,7,18,5}}), 2, 2, 2, 2, 3);
        // The first turn has no arrow here. The left turn 45 m behind it is not for this lane point.
        for (int order = 0; order < 6; order++) {
            int[][] rows = twoPoints(new int[]{8, 7, 8}, 45, 0, order % 3, order > 2);
            int[] got = drive("", bus, strip, rows);
            for (int i = 0; i < got.length; i++) if (rows[i][5] == 0 && (rows[i][6] == 0 || rows[i - 1][6] == 1))
                check(got[i] == (rows[i][6] == 0 ? 0 : 3), "turn without an arrow, order " + order + Arrays.toString(got));
        }
        // It still has 11 m to go when the OEM already counts to the next strip, which has a right arrow.
        colours("the old turn on the next strip", drive("", bus, strip, new int[][]{{0,20,8,48,40}, {2000,20,8,37,30},
                {4000,20,8,26,20}, {6000,20,8,15,5}, {6700,20,8,11,50}, {7200,10,0,0,0}, {8000,0,8,7,40}, {16000,0,8,7,0},
                {18000,15,7,407,0}, {19000,15,7,403,30}}), 0, 0, 0, 0, 0, 0, 0, 0, 0, 1);
    }

    /**
     * A right turn reaches 1 m. The distance rises to 20 m before the left turn state arrives. The metres of the next
     * step come before its state. They never show the direction of the turn just made on the next junction.
     */
    static void metresBeforeState() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P2}) {
            // The car makes the turn and stands before the next junction. {next type, its colour}
            for (int gap : new int[]{30, 40, 50, 70, 100, 150, 300}) for (int[] next : new int[][]{{2,1}, {36,5}, {7,3}, {108,2}}) {
                int[] got = drive(policy, strip, new int[][]{{0,20,8,23,30}, {1000,20,8,17,20}, {2000,20,8,12,0},
                        {3000,20,8,6,10}, {3500,20,0,0,5}, {4000,20,8,1,0}, {5000,20,8,gap-4,0}, {5100,20,0,0,gap},
                        {5600,20,0,0,0}, {6000,20,next[0],gap-10,0}, {7000,20,next[0],gap-15,gap-10},
                        {8000,0,next[0],gap-17,0}, {30000,0,next[0],gap-17,0}});
                String what = "metres first, " + next[0] + " " + gap + " m on " + Arrays.toString(got);
                // Close behind a turn a name change has no direction, as with the state first.
                for (int i = 0; i < got.length; i++)
                    if (i != 7 && i != 8) check(got[i] == (i < 7 ? 2 : next[0] == 2 && gap <= 50 ? 0 : next[1]), i + " " + what);
                    else check(got[i] != 2, i + " " + what);
            }
            // The next distance arrives one reading earlier, before the left turn is complete.
            int[] got = drive(policy, strip, arrows(7, 1, 3), new int[][]{{0,23,7,30,20}, {1000,23,7,17,10}, {1600,23,0,0,5},
                    {2000,18,7,10,0}, {3000,18,7,37,0}, {3500,18,0,0,30}, {4000,18,2,30,0}, {5000,18,2,24,20}, {6000,0,2,20,0}});
            check(got[4] == 3 && got[5] == 0 && got[6] == 0 && got[8] == 0, "early distance before left turn " + Arrays.toString(got));
            // The phone advances well before the turn. A name change cannot carry the turn forward.
            got = drive(policy, strip, new int[][]{{0,40,7,61,60}, {1000,40,7,50,50}, {2000,40,7,39,40}, {3000,40,7,77,30},
                    {4000,25,2,70,20}, {5000,20,2,62,10}, {6000,20,2,56,0}, {6500,20,0,0,5}, {7000,20,2,50,60},
                    {7500,20,0,0,0}, {8000,0,2,46,50}, {30000,0,2,46,0}});
            for (int i = 4; i < got.length; i++) check(got[i] == 0, "left before the turn " + i + Arrays.toString(got));
        }

        // The car drives up. {km/h, metres and ms of standing before the rise, metres after it, direction then, 1 s later, 2 s later}
        for (int[] rise : new int[][]{{0,15,0,45,0,0,2}, {0,16,0,45,2,2,2}, {30,30,0,60,0,0,2}, {30,33,0,60,2,2,2},
                {0,15,0,20,2,2,2}, {0,15,0,21,0,0,2}, {0,1,0,300,0,0,2}, {10,40,60000,60,2,2,2}}) {
            reset(true);
            HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
            SystemProperties.set(AA, "2");
            m.turn(8, 2, 4);
            for (int i = 2; i >= 0; i--) {
                SystemClock.T += 1000;
                DanpungStandard.sample(i == 0 ? rise[0] : 20, SystemClock.T);
                m.pos(rise[1] + 6 * i);
            }
            for (int left = rise[2]; left > 0; left -= 1000) { SystemClock.T += 1000; m.pos(rise[1]); }
            for (int i = 0; i < 3; i++) {
                SystemClock.T += 1000;
                DanpungStandard.sample(rise[0], SystemClock.T);
                m.pos(rise[3] - i);
                check(sample()[6].equals("" + rise[4 + i]) && (Integer.parseInt(sample()[11]) & 1) == (rise[4 + i] == 0 ? 0 : 1),
                        "metres first " + i + Arrays.toString(rise) + Arrays.toString(sample()));
            }
        }
        // On startup, the next turn has the same wording. Its state ends the wait immediately.
        reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        DanpungStandard.sample(20, SystemClock.T);
        m.turn(7, 1, 4);
        m.pos(12);
        SystemClock.T += 1000;
        m.pos(8);
        SystemClock.T += 1000;
        m.pos(2);
        long step = Long.parseLong(sample()[5]);
        SystemClock.T += 1000;
        m.pos(104);
        check("0".equals(sample()[6]), "the next turn is not known yet");
        SystemClock.T += 1000;
        m.turn(7, 1, 4);
        m.pos(98);
        check("3".equals(sample()[6]) && Long.parseLong(sample()[5]) > step, "the next left turn");
        // A name change close to a turn has no direction. A few metres more under the same state change nothing.
        colours("name change, metres rise", drive("", arrows(1, 3), new int[][]{{0,23,7,17,0}, {1000,23,2,34,0},
                {1100,23,0,0,30}, {2000,0,2,34,0}, {3000,0,2,40,0}, {9000,0,2,40,0}, {10000,0,2,39,0}}), 0, 0, 0, 0, 0, 0, 0);
    }

    /**
     * Guidance starts while the car is stationary. The phone
     * sends 10 m, the right distance one reading later and then nothing until the car moves. No turn was made.
     */
    static void guidanceStart() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            // {type, first and right metres, OEM metres, colour}
            for (int[] way : new int[][]{{8,10,43,40,2}, {8,10,41,40,2}, {8,10,51,50,2}, {7,8,45,40,3}, {26,10,43,40,2},
                    {36,10,43,40,5}, {8,10,120,40,1}}) {
                int type = way[0], then = way[2], stock = way[3], colour = way[4];
                String what = "start " + Arrays.toString(way) + policy;
                int[] got = drive(policy, strip, new int[][]{{0,0,type,way[1],0}, {950,0,type,then,0}, {1950,0,type,then,0},
                        {3000,0,0,0,stock}, {5000,0,0,0,0}, {28000,0,0,0,0}});
                check(got[4] == colour && got[5] == colour, what + Arrays.toString(got));
                // The strip comes before the right distance. A turn 80 m behind the lane point is not for it.
                got = drive(policy, strip, new int[][]{{0,0,type,way[1],0}, {500,0,0,0,stock}, {950,0,type,then,0},
                        {1950,0,type,then,0}, {5000,0,0,0,0}, {28000,0,0,0,0}});
                colour = colour == 1 ? 0 : colour;
                check(got[4] == colour && got[5] == colour, what + ", early strip" + Arrays.toString(got));
                // Guidance restarts on the same route without an end message.
                got = drive(policy, strip, new int[][]{{0,30,type,then+20,0}, {1000,30,type,then+12,0}, {2000,20,type,then+5,0},
                        {3000,0,type,then,0}, {4000,0,type,then,0}, {40000,0,type,way[1],0}, {41000,0,type,then,0},
                        {42000,0,type,then,0}, {43000,0,0,0,stock}, {45000,0,0,0,0}, {60000,0,0,0,0}});
                check(got[9] == way[4] && got[10] == way[4], what + ", again" + Arrays.toString(got));
            }
        }
    }

    /**
     * Guidance starts at 0 and the phone corrects its first distance one second later. {type, metres} each. The car
     * rolls with kmh and brakes to a stand 8 m before the lane point, or stands from the beginning. The strip comes
     * "strip" ms after the start, or before it. The speed reader starts with the picture and needs "delay" ms.
     * Returns the colour once a second.
     */
    private static int[] started(String policy, byte[] f, int[] first, int[] then, int kmh, int point, int strip,
                                 int delay) {
        Cluster c = reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager(policy);
        RuntimeFixture.resetSpeed();
        SystemProperties.set(AA, "2");
        long start = SystemClock.T + 1500;
        double v = kmh, left = point + v / 2.4, corrected = 0;
        int last = 0, sent = 0, read = Integer.MAX_VALUE;
        int[] colours = new int[31];
        for (int t = -1500; t <= 30000; t += 50) {
            SystemClock.T = start + t;
            if (v > 0 && left <= 8 + v * v / 86) v = Math.max(0, v - .6);
            left -= v / 72;
            if (t >= 0) phone(DanpungGuide.KEY_AA, 0, 0);
            if (t == 0) {
                m.turn(first[0], first[0] == 8 ? 2 : 1, first[0] == 11 ? 6 : 4);
                m.pos(first[1]);
            } else if (t > 0 && t % 1000 == 0) {
                if (t == 1000) {
                    corrected = left;
                    if (then[0] != first[0]) m.turn(then[0], then[0] == 36 ? 3 : 2, then[0] == 36 ? 14 : 4);
                }
                int metres = (int)Math.round(then[1] - corrected + left);
                // A standing phone sends a distance twice, then nothing.
                if (metres != sent || t == 2000) m.pos(metres);
                sent = metres;
            }
            int stock = left > 7.5 ? (int)Math.ceil(left / 10) * 10 : 5;
            if (t >= strip && stock != last) distance(c, last = stock, 0, 0, 0);
            if (t == strip) gate(c, f, false);
            if (c.frame != null && read > t + delay) read = t + delay;
            if (t >= read && (t - read) % 2000 == 0) DanpungStandard.sample((int)Math.round(v), SystemClock.T);
            if (t >= strip && t % 500 == 0) tick(0);
            if (t >= 0 && t % 1000 == 0) colours[t / 1000] = c.frame == null ? 0 : DanpungLaneEstimate.selected(f, c.frame);
        }
        return colours;
    }

    /**
     * At a red light, the initial 10 m changes to 41 m before a right turn. The first picture
     * after a pause has no speed yet. That time is not driven: the lane is blue for the whole red light.
     */
    static void firstReading() {
        byte[] strip = arrows(7, 1, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (int kmh : new int[]{0, 5, 8}) for (int point : kmh == 0 ? new int[]{10, 20, 40, 60} : new int[]{10, 14, 20})
                for (int at : new int[]{-1400, -1000, -600, -200, 0, 200, 600, 1000}) for (int delay : new int[]{300, 700, 1500}) {
                    int[] got = started(policy, strip, new int[]{8, 10}, new int[]{8, 41}, kmh, point, at, delay);
                    for (int i = 5; i < got.length; i++) check(got[i] == 2, kmh + " km/h, " + point + " m, strip " + at
                            + ", reading after " + delay + " " + i + Arrays.toString(got));
                }
        // {km/h, ms without a reading, colour after a stop}. The last speed counts for that time, not the stop.
        for (int[] end : new int[][]{{54,2500,0}, {54,500,3}, {20,3000,3}, {20,6000,0}}) {
            reset(true);
            DanpungLaneEstimate.endJunction();
            SystemProperties.set(AA, "2");
            long at = SystemClock.T;
            publishTurn(8700, end[1] + end[0], 3, 12, at);
            check(recommendation(lane(3), 10, at, end[0]) == 3, "left turn");
            RuntimeFixture.resetSpeed();
            SystemClock.T += end[1];
            byte[] f = DanpungLaneEstimate.matchStockLayout(lane(3), 10, at, SystemClock.T);
            check((DanpungLaneEstimate.selected(lane(3), f) == 3) == (end[1] == 500), "no reading " + end[1]);
            check(recommendation(lane(3), 10, at, 0) == end[2], "reading after a gap " + Arrays.toString(end));
        }
    }

    /**
     * Guidance starts with a U-turn in 26 m. One second later it changes to a right turn in
     * 845 m. The car never drove towards the first instruction, so its colour ends with it.
     */
    static void rollingStart() {
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            // {type and metres first, type and metres then, metres to the lane point}
            for (int[] way : new int[][]{{11,26,8,845,30}, {8,26,8,400,30}, {8,10,8,120,20}, {8,10,8,300,30}, {7,10,36,500,40}})
                for (int kmh : new int[]{0, 8, 15, 29}) for (int at : new int[]{-1400, -1000, -500, -100, 200, 550, 850}) {
                    int[] got = started(policy, arrows(way[0] == 11 ? 5 : 7, 1, 3), new int[]{way[0], way[1]},
                            new int[]{way[2], way[3]}, kmh, way[4], at, 300);
                    for (int i = 3; i < got.length; i++) check(got[i] < 2, kmh + " km/h, strip " + at + " " + i
                            + Arrays.toString(way) + policy + Arrays.toString(got));
                }
            int[] got = started(policy, arrows(5, 7, 1, 3), new int[]{11,26}, new int[]{8,845}, 29, 100, 300, 300);
            for (int i = 3; i < got.length; i++) check(got[i] == 1, "the road goes on " + i + Arrays.toString(got));
            // Approached once is enough, also when the strip changes in the last metres and no lower distance follows.
            byte[] strip = arrows(7, 1, 3);
            got = drive(policy, strip, arrows(1, 3), new int[][]{{0,20,8,41,40}, {2000,20,8,30,30}, {4000,20,8,19,20},
                    {5000,20,8,13,0}, {5200,20,0,0,0,1}, {5400,20,0,0,10}, {6000,20,8,400,0}, {6500,20,0,0,5},
                    {7500,0,8,396,0}, {20000,0,8,396,0}});
            for (int i = 0; i < got.length; i++) check(got[i] == 2, "strip changes " + i + Arrays.toString(got));
            // At the red light it starts again without an end. Nobody has driven from 41 to 10 m.
            got = drive(policy, strip, new int[][]{{0,20,8,60,60}, {2000,20,8,49,50}, {3500,20,8,41,40}, {4500,0,8,41,0},
                    {30000,0,8,10,0}, {31000,0,8,120,0}, {32000,0,8,120,0}, {36000,0,0,0,0}, {50000,0,0,0,0}});
            for (int i = 0; i < got.length; i++) check(i > 4 && i < 7 || got[i] == (i < 5 ? 2 : 0), "again " + i
                    + Arrays.toString(got));
        }
    }

    /**
     * The strip starts in the last metres before the turn. The phone side has seen the car drive towards it; the
     * speed reader of the picture starts with the strip and comes too late for that.
     */
    static void lateStrip() {
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2}) {
            // One distance of the turn is left, and the strip draws no right arrow. Then the car waits before the crossing.
            for (int next : new int[]{2, 25, 26, 7, 36}) for (int left : new int[]{12, 15, 18}) {
                int[] got = drive(policy, arrows(7, 1, 1), new int[][]{{0,1020,8,left+17,0}, {1000,1020,8,left+11,0},
                        {2000,1020,8,left+6,0}, {3000,1020,8,left,20}, {4000,20,next,400+left-5,0}, {5000,12,next,400+left-10,10},
                        {6000,5,next,400+left-12,0}, {7000,0,next,400+left-12,5}, {27000,0,next,400+left-12,0}});
                for (int colour : got) check(colour == 0, "one distance left, then " + next + Arrays.toString(got));
            }
            // Each row gives speed, two turn distances, the OEM distance, the next instruction
            // and its distance. The strip is present in every case.
            for (int[] way : new int[][]{{20,20,16,20,7,106}, {8,13,10,20,7,63}, {25,0,13,20,7,864}, {25,0,13,20,8,400}}) {
                int go = way[0], last = way[2];
                int[] got = drive(policy, arrows(7, 1, 3), new int[][]{{0,1000+go,8,last+3*go/4,0},
                        {1000,1000+go,8,way[1] == 0 ? last + go / 3 : way[1],way[1] == 0 ? 0 : way[3]},
                        {2000,1000+go,8,last,way[3]}, {3000,go,way[4],way[5],10}, {4000,5,way[4],way[5]-3,5},
                        {5000,0,way[4],way[5]-4,0}, {25000,0,way[4],way[5]-4,0}});
                for (int i = 2; i < got.length; i++) check(got[i] == 2, "turn of a late strip " + Arrays.toString(way)
                        + Arrays.toString(got));
            }
            // Each fork distance arrives twice at highway speed.
            int[] got = drive(policy, arrows(7, 7, 1, 1), new int[][]{{0,105,25,275,0}, {800,105,125,275,0},
                    {1900,105,25,219,0}, {2900,105,125,219,0}, {3700,105,0,0,290}, {4200,105,25,162,270}, {4900,105,125,162,250},
                    {5900,105,25,104,230}, {7200,105,125,104,190}, {7900,105,25,45,160}, {8900,105,125,45,140},
                    {9700,102,0,0,110}, {10000,102,2,656,0}, {11000,102,2,626,70}, {12000,102,2,597,50}, {13200,102,2,567,20}});
            for (int i = 6; i < got.length; i++) check(got[i] == 3, "fork, every distance twice " + i + Arrays.toString(got));
        }
        // {metres, km/h, the car drove towards it}. A jump that nobody has driven begins anew, an alert changes nothing.
        reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        m.turn(8, 2, 4);
        for (int[] at : new int[][]{{90,20,0}, {84,20,1}, {84,0,1}, {84,0,1}, {40,0,0}, {36,0,0}, {31,20,1}, {32,20,1}, {150,20,0},
                {144,20,1}}) {
            SystemClock.T += 1000;
            DanpungStandard.sample(at[1], SystemClock.T);
            m.pos(at[0]);
            check(Integer.parseInt(sample()[11]) == 1 + 2 * at[2], "driven " + Arrays.toString(at) + Arrays.toString(sample()));
        }
        for (String mark : new String[]{"3", "", "4", "-1", "11", "x"}) {
            String[] f = sample();
            f[11] = mark;
            SystemProperties.set("sys.danpung.aaroute", String.join(";", f));
            DanpungLaneEstimate.endJunction();
            check(recommendation(arrows(7, 1, 3), 144, SystemClock.T, 20) == ("3".equals(mark) ? 2 : 0), "mark " + mark);
        }
    }

    /**
     * Two right turns share the same description. The phone repeats the state first,
     * so nothing but the metres tells of the second turn. The OEM is at the next lane point first. The car waits at the
     * red light before it.
     */
    static void sameWordsClose() {
        byte[] right = arrows(7, 1, 3), second = arrows(1, 7, 3);
        for (String policy : new String[]{"", HostRouteFilterTest.P1, HostRouteFilterTest.P2})
            for (byte[] first : new byte[][]{arrows(7, 1, 1), right, arrows(1, 1, 3)}) for (int last : new int[]{1, 8, 12})
                for (int gap : new int[]{26, 35, 45}) {
                    int[] got = drive(policy, first, second, new int[][]{{0,20,8,last+17,20}, {1000,20,8,last+11,0},
                            {2000,20,8,last+6,10}, {3000,20,8,last,5}, {3900,18,0,0,gap}, {4000,18,208,last+gap-5,0},
                            {5000,18,208,last+gap-10,gap-5}, {6000,10,208,last+gap-13,0}, {7000,0,208,last+gap-14,gap-10},
                            {8000,0,208,last+gap-14,0}, {37000,0,0,0,0}});
                    String what = "same words, " + last + " and " + (last + gap - 5) + " m" + Arrays.toString(got);
                    for (int i = 0; i < 4; i++) check(got[i] == (first[25] == 3 ? 2 : 0), i + what);
                    for (int i = 6; i < got.length; i++) check(got[i] == 2, i + what);
                }
        // {metres, 1 for the next turn}. With more left than 15 m and the way of one second it is still the same turn.
        reset(true);
        HostRouteFilterTest.Manager m = HostRouteFilterTest.manager("");
        SystemProperties.set(AA, "2");
        long step = 0;
        for (int[] at : new int[][]{{70,0}, {64,0}, {58,0}, {88,0}, {30,1}, {24,0}, {18,0}, {15,0}, {36,1}, {31,0}}) {
            SystemClock.T += 1000;
            DanpungStandard.sample(20, SystemClock.T);
            m.turn(8, 2, 4);
            m.pos(at[0]);
            long now = Long.parseLong(sample()[5]);
            if (step != 0 && at[0] != 30) check((now > step) == (at[1] == 1), "own number " + Arrays.toString(at));
            step = now;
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
                    check(row.contains(" seq=") && row.contains(" raw=0 "), "frame receipt " + row);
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

    static void unavailableEstimator(HostLaneLibrary library) throws Exception {
        byte[] layout = firstLeft(97_500), saved = layout.clone();
        // GPM's process and Navi's process can have different module states.
        library.enable(false);
        try {
            publishTurn(97_500, 3, 2, 121, SystemClock.T);
            check(android.os.SystemProperties.get(DanpungLaneEstimate.KEY, "").isEmpty(),
                    "a disabled writer cannot publish an unverified generation");
        } finally { library.enable(true); }
        publishTurn(97_500, 3, 2, 121, SystemClock.T);
        library.enable(false);
        try {
            check(DanpungLaneEstimate.matchStockLayout(layout, 120, SystemClock.T, SystemClock.T) == layout
                    && Arrays.equals(layout, saved), "DLanes off preserves the original OEM frame");
        } finally {
            library.enable(true);
        }
        check(recommendation(layout, 120, SystemClock.T, 28) == 2 && Arrays.equals(layout, saved),
                "re-enable starts with the current pair and no earlier direction");
    }

    private static void sharedDistanceReceipts() {
        Cluster c = reset(true);
        DanpungGuide.rich(c, 1, 1, 2, 310);
        int writes = c.labels;
        SystemClock.T += 60001;
        DanpungGuide.aaTbt(c, 70, 311, 0);
        check(c.labels == writes && DanpungGuide.AA.wire[4] == -1, "stale rich turn did not clear an inactive label twice");
        reset(true);
        DanpungGuide.tbt(DanpungGuide.CP,null, 69, 50, 0);
        check(DanpungGuide.CP.label.pendingClear, "awaiting cluster");
        ++SystemClock.T;
        phone(DanpungGuide.KEY_AA, 4, 1);
        DanpungGuide.cpDistanceInvalidate(c);
        check(DanpungGuide.CP.superseded() && SystemProperties.get(DanpungGuide.KEY_CP, "").endsWith(";2"),
                "peer takes over during distance invalidation exactly once");
    }

    public static void main(String[] args) throws Exception {
        HostLaneLibrary library = args.length == 0 ? HostNativeRunner.lanes() : new HostLaneLibrary(args[0]);
        library.enable(true);
        sharedDistanceReceipts();
        Cluster c = reset(true);
        phone(DanpungGuide.KEY_AA, 0, 0);
        byte[] f = lane(3);
        check(gate(c, f, false) == null, "disabled by default");
        SystemProperties.set(AA, "1");
        distance(c, 280, 0, 0, 0);
        SystemClock.T += 20;
        check(Arrays.equals(f, gate(c, f, false)), "AA missing lanes: preserve OEM frame");
        check(Arrays.equals(new int[]{280,0,0,0}, c.distance), "OEM 280 m, not AA 310 m");
        requireOemReturn();
        returningStock();
        transitions();
        bounds();
        compass();
        fieldStop();
        holdBounds();
        retainedJunction(library);
        inactiveBoundaries();
        keptLayout();
        betweenCallbacks();
        laneOfferRelay();
        laneOfferBounds();
        laneOfferRecovery();
        estimate();
        earlierJunctions();
        interveningRightBranch();
        mixedJunctions();
        angularAndArrival();
        distanceOnly();
        earlyInstruction();
        phoneSamples();
        nameChangeAfterStop();
        recalculatedTurn();
        driftingDistance();
        nearerCorrection();
        latePocket();
        nextAfterTurn();
        closeLightAndBraking();
        pocketLane();
        latePicture();
        foreignDistance();
        phoneLaneTakeover();
        silentPhone();
        silentStop();
        pocketJunctions();
        turnFamilies();
        estimateContinuity();
        estimateBoundaries();
        estimateMotion();
        heldColour();
        changedInstruction();
        reachedStraight();
        turnWithoutArrow();
        twoPointsClose();
        metresBeforeState();
        guidanceStart();
        firstReading();
        rollingStart();
        lateStrip();
        sameWordsClose();
        replacedTurn();
        reversalBoundaries();
        unavailableEstimator(library);
        estimateLog();
        library.expect(true);
        System.out.println("HostStockLanesTest checks=" + checks + " JNI");
    }
}
