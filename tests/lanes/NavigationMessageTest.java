package kr.danpung;

import kr.danpung.test.RuntimeFixture;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * Independent wire fixtures for DanpungNav. These are deliberately AA 8006/8007 messages,
 * not android.car.navigation.NavigationState. The encoder here only writes protobuf fields;
 * all expected indices, values, epochs and fallback outcomes are specified by each scenario.
 * No real route names or captured phone data are used. No filesystem writes or Android runtime.
 */
public final class NavigationMessageTest {
    private static int cases, failures;
    private static long now = 100000L;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static void check(String name, boolean ok) {
        cases++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }
    private static void eq(String name, long expected, long actual) { check(name, expected == actual); }
    private static void eq(String name, String expected, String actual) { check(name, expected.equals(actual)); }

    static final class Wire {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        Wire var(long value) {
            do {
                int b = (int) (value & 127L);
                value >>>= 7;
                out.write(b | (value != 0 ? 128 : 0));
            } while (value != 0);
            return this;
        }
        Wire integer(int field, long value) { return var(((long) field << 3)).var(value); }
        Wire message(int field, byte[] bytes) {
            var(((long) field << 3) | 2).var(bytes.length);
            out.write(bytes, 0, bytes.length);
            return this;
        }
        Wire text(int field, String text) { return message(field, text.getBytes(UTF8)); }
        Wire fixed(int field, int wire, int bytes) {
            var(((long) field << 3) | wire);
            for (int i = 0; i < bytes; i++) out.write(i + 1);
            return this;
        }
        Wire raw(byte[] bytes) { out.write(bytes, 0, bytes.length); return this; }
        byte[] bytes() { return out.toByteArray(); }
    }

    private static byte[] direction(int shape, boolean recommended) {
        return new Wire().integer(1, shape).integer(2, recommended ? 1 : 0).bytes();
    }
    private static byte[] lane(byte[]... directions) {
        Wire w = new Wire();
        for (byte[] direction : directions) w.message(1, direction);
        return w.bytes();
    }
    static byte[] step(int type, String name, byte[]... lanes) {
        Wire w = new Wire().message(1, new Wire().integer(1, type).bytes());
        w.message(2, new Wire().text(1, name).bytes());
        for (byte[] lane : lanes) w.message(3, lane);
        w.message(4, new Wire().text(1, name + "-road").bytes());
        return w.bytes();
    }
    static byte[] state(byte[]... steps) {
        Wire w = new Wire();
        for (byte[] step : steps) w.message(1, step);
        return w.bytes();
    }
    private static byte[] distance(int meters) {
        return new Wire().integer(1, meters).text(2, Integer.toString(meters)).integer(3, 1).bytes();
    }
    /** The time to go moves with the distance, as on a phone. A speed camera alert is the exception. */
    static byte[] position(int meters, int destinationMeters) {
        return new Wire().message(1, new Wire().message(1, distance(meters)).integer(2, 10 + meters).bytes())
                .message(2, new Wire().message(1, distance(destinationMeters)).text(2, "12:34")
                        .integer(3, 345).bytes())
                .message(3, new Wire().text(1, "fixture-current-road").bytes()).bytes();
    }
    private static byte[] posDistance(byte[] d) { return new Wire().message(1, new Wire().message(1, d).bytes()).bytes(); }
    static int crc(byte[] b) { CRC32 c = new CRC32(); c.update(b); return (int) c.getValue(); }
    private static String hex(byte[] b, int off, int count) {
        StringBuilder s = new StringBuilder(count * 2);
        for (int i = off; i < off + count; i++) {
            int v = b[i] & 255;
            s.append(Character.forDigit(v >>> 4, 16)).append(Character.forDigit(v & 15, 16));
        }
        return s.toString();
    }
    private static int event(Object receiver, String text, int kind, int ev, int angle, int number) {
        return DanpungNav.accept(receiver, text, kind, ev, angle, number, now, false, DanpungNavBridge.SHAPE_COUNTER);
    }
    private static int begin(Object receiver, int kind, byte[] bytes) {
        return event(receiver, "", kind, DanpungNav.BEGIN, bytes.length, crc(bytes));
    }
    private static int chunks(Object receiver, int kind, byte[] bytes) {
        int result = DanpungNav.CONTROL;
        for (int i = 0; i < bytes.length; i += DanpungNav.CHUNK_BYTES) {
            result = event(receiver, hex(bytes, i, Math.min(DanpungNav.CHUNK_BYTES, bytes.length - i)),
                    kind, DanpungNav.CHUNK, i, crc(bytes));
            if (result < 0) return result;
        }
        return result;
    }
    private static int commit(Object receiver, int kind, byte[] bytes) {
        return event(receiver, "", kind, DanpungNav.COMMIT, bytes.length, crc(bytes));
    }
    private static int end(Object receiver, int kind, byte[] bytes) {
        return event(receiver, "", kind, DanpungNav.END, bytes.length, crc(bytes));
    }
    static int deliver(Object receiver, int kind, byte[] bytes) {
        int r = begin(receiver, kind, bytes);
        if (r < 0) return r;
        r = chunks(receiver, kind, bytes);
        if (r < 0) return r;
        r = commit(receiver, kind, bytes);
        if (r > 0 && end(receiver, kind, bytes) != DanpungNav.CONTROL) return -999;
        return r;
    }
    private static int unsupported(DanpungNav.Snapshot snap) {
        int[] trace=new int[6*snap.stepCount];
        snap.trace(trace,0);
        return trace[5];
    }
    private static DanpungNav.Snapshot snapshot(Object receiver) { return DanpungNav.snapshot(receiver, now); }
    private static Object reset() { DanpungNav.endAll(); now += 100000; return new Object(); }

    static DanpungNav.Snapshot laneStep(int type, byte[][] lanes) {
        Object receiver = reset();
        byte[] message = state(step(type, "lane", lanes));
        if (deliver(receiver, DanpungNav.STATE_KIND, message) != DanpungNav.STATE)
            throw new AssertionError("lane fixture");
        return snapshot(receiver);
    }

    private static final class ClusterReceiver {
        private Object mClusterService = new HostCpStandardTest.FakeCluster();
    }

    // A native maneuver/distance callback occurs after COMMIT and before END.
    static void bridgeCommit(Object receiver, int kind, byte[] message) {
        int sum = crc(message);
        DanpungNavBridge.in(receiver, "", kind, DanpungNav.BEGIN, message.length, sum);
        DanpungNavBridge.in(receiver, hex(message, 0, message.length), kind, DanpungNav.CHUNK, 0, sum);
        DanpungNavBridge.in(receiver, "", kind, DanpungNav.COMMIT, message.length, sum);
    }

    private static void queuedTurnDistance() {
        Object receiver = new ClusterReceiver();
        long saved = android.os.SystemClock.T;
        boolean oldHandler = DanpungGuide.noHandler;
        DanpungGuide.noHandler = true;
        try {
            android.os.SystemClock.T = 10000;
            byte[] turn = state(step(8, "first")), position = position(181, 3000);
            bridgeCommit(receiver, DanpungNav.STATE_KIND, turn);
            check("first turn accepted", DanpungNavBridge.in(receiver, "", 2, 4, -1, -1)
                    && DanpungTurn.onGpmTurn(receiver, "", 2, 4, -1, -1));
            DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END, turn.length, crc(turn));
            bridgeCommit(receiver, DanpungNav.POSITION_KIND, position);
            check("first rich distance admitted", DanpungNavBridge.distance(receiver));
            check("queued handler still waits until raw distance is published", !DanpungNavBridge.allowMain(receiver));
            check("first raw distance accepted", DanpungTurn.dist(receiver, 181, 181, 1)
                    && DanpungNavBridge.allowMain(receiver));
            DanpungNavBridge.in(receiver, "", DanpungNav.POSITION_KIND, DanpungNav.END, position.length, crc(position));
            check("queued main write uses current 181m and matching turn bar",
                    DanpungNavBridge.mainDistance(receiver, 0f, 0) == 181f
                    && DanpungTurn.standard(67, 0, 0, 0)[2] == DanpungStandard.bar(181));
            check("nonzero OEM display and other units preserved", DanpungNavBridge.mainDistance(receiver, 180f, 0) == 180f
                    && DanpungNavBridge.mainDistance(receiver, 0f, 1) == 0f);
            check("other receiver cannot borrow distance", DanpungNavBridge.mainDistance(new ClusterReceiver(), 0f, 0) == 0f);
            DanpungNavBridge.mainSent(receiver);
            check("later OEM zero survives positive phone snapshot on same step",
                    DanpungNavBridge.mainDistance(receiver, 0f, 0) == 0f);
            bridgeCommit(receiver, DanpungNav.STATE_KIND, turn);
            DanpungTurn.onGpmTurn(receiver, "", 2, 4, -1, -1);
            DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END, turn.length, crc(turn));
            bridgeCommit(receiver, DanpungNav.POSITION_KIND, position);
            DanpungNavBridge.distance(receiver);
            DanpungTurn.dist(receiver, 181, 181, 1);
            DanpungNavBridge.in(receiver, "", DanpungNav.POSITION_KIND, DanpungNav.END, position.length, crc(position));
            check("repeated state and distance do not rearm startup", DanpungNavBridge.mainDistance(receiver, 0f, 0) == 0f);
            byte[] zero = position(0, 2819);
            bridgeCommit(receiver, DanpungNav.POSITION_KIND, zero);
            check("actual zero replaces older meters", DanpungNavBridge.mainDistance(receiver, 0f, 0) == 0f);
            DanpungNavBridge.in(receiver, "", DanpungNav.POSITION_KIND, DanpungNav.END, zero.length, crc(zero));
            bridgeCommit(receiver, DanpungNav.POSITION_KIND, position);
            DanpungNavBridge.in(receiver, "", DanpungNav.POSITION_KIND, DanpungNav.END, position.length, crc(position));
            check("positive sample restored in same step", DanpungNav.snapshot(receiver, android.os.SystemClock.T).currentDistance == 181);
            bridgeCommit(receiver, DanpungNav.STATE_KIND, state(step(8, "another-turn")));
            check("same-direction next step cannot borrow old distance", DanpungNavBridge.mainDistance(receiver, 0f, 0) == 0f);
            DanpungNavBridge.stopped(receiver);
            check("stop leaves zero", DanpungNavBridge.mainDistance(receiver, 0f, 0) == 0f);
        } finally {
            DanpungNav.endAll();
            RuntimeFixture.resetTurn();
            RuntimeFixture.resetGuide();
            RuntimeFixture.resetMain();
            DanpungGuide.noHandler = oldHandler;
            android.os.SystemClock.T = saved;
        }
    }

    private static HostCpStandardTest.FakeCluster fake(Object receiver) {
        return (HostCpStandardTest.FakeCluster) ((ClusterReceiver) receiver).mClusterService;
    }

    /** One accepted turn plus its distance, as the phone's native callbacks arrive inside a STATE/POSITION pair. */
    private static boolean showMain(Object receiver, byte[] turn, int side, int event, int meters) {
        bridgeCommit(receiver, DanpungNav.STATE_KIND, turn);
        boolean turnOk = DanpungNavBridge.in(receiver, "", side, event, -1, -1)
                && DanpungTurn.onGpmTurn(receiver, "", side, event, -1, -1);
        DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END, turn.length, crc(turn));
        byte[] position = position(meters, 3000);
        bridgeCommit(receiver, DanpungNav.POSITION_KIND, position);
        boolean distanceOk = DanpungNavBridge.distance(receiver)
                && DanpungTurn.dist(receiver, meters, meters, 1) && DanpungNavBridge.allowMain(receiver);
        DanpungNavBridge.in(receiver, "", DanpungNav.POSITION_KIND, DanpungNav.END, position.length, crc(position));
        if (turnOk && distanceOk) DanpungNavBridge.mainSent(receiver);
        return turnOk && distanceOk;
    }

    private static int clears(HostCpStandardTest.FakeCluster cluster) {
        int n = 0;
        for (float[] call : cluster.tbt) if (call[0] == 0f && call[1] == 0f && call[4] == -1f) n++;
        return n;
    }

    /**
     * 1B: a turn already on the cluster, then [STRAIGHT(36), SLIGHT_RIGHT(6) | OFF_RAMP(22)] where primaryIndex()
     * is the later fork. The old turn must not survive, step 0's native straight (event 14, side 3) and its
     * distance must reach the cluster, and the fork itself passes once it becomes step 0.
     */
    private static void forkAfterStraightMain() {
        for (int[] fork : new int[][] {{6, 2, 3}, {22, 2, 3}}) {
            String id = "fork-" + fork[0];
            Object receiver = new ClusterReceiver();
            HostCpStandardTest.FakeCluster cluster = fake(receiver);
            long saved = android.os.SystemClock.T;
            boolean oldHandler = DanpungGuide.noHandler;
            DanpungGuide.noHandler = true;
            try {
                android.os.SystemClock.T = 10000;
                check(id + "-left-turn-shown", showMain(receiver, state(step(7, "left")), 1, 4, 120));
                int before = clears(cluster);
                byte[] straight = state(step(36, "straight"), step(fork[0], "fork"));
                bridgeCommit(receiver, DanpungNav.STATE_KIND, straight);
                DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, android.os.SystemClock.T);
                check(id + "-primary-contract-kept", s.primaryIndex() == 1);
                check(id + "-queued-left-refresh-blocked", !DanpungNavBridge.allowMain(receiver)
                        && clears(cluster) == before + 1);
                check(id + "-native-straight-passes", DanpungNavBridge.in(receiver, "", 3, 14, -1, -1)
                        && DanpungTurn.onGpmTurn(receiver, "", 3, 14, -1, -1)
                        && DanpungNavBridge.turnType(receiver, 14, 3) == 36);
                check(id + "-old-left-callback-dropped", !DanpungNavBridge.in(receiver, "", 1, 4, -1, -1));
                DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END, straight.length, crc(straight));
                byte[] position = position(850, 2900);
                bridgeCommit(receiver, DanpungNav.POSITION_KIND, position);
                check(id + "-straight-distance-passes", DanpungNavBridge.distance(receiver)
                        && DanpungTurn.dist(receiver, 850, 850, 1) && DanpungNavBridge.allowMain(receiver));
                DanpungNavBridge.in(receiver, "", DanpungNav.POSITION_KIND, DanpungNav.END, position.length, crc(position));
                DanpungNavBridge.mainSent(receiver);
                check(id + "-straight-main-not-cleared", clears(cluster) == before + 1);
                check(id + "-fork-as-step-zero-passes",
                        showMain(receiver, state(step(fork[0], "fork-near")), fork[1], fork[2], 90));
                // The same straight step without its native callback: END blanks the previous main.
                int mid = clears(cluster);
                bridgeCommit(receiver, DanpungNav.STATE_KIND, straight);
                DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END, straight.length, crc(straight));
                check(id + "-unconfirmed-straight-clears-previous", clears(cluster) == mid + 1
                        && !DanpungNavBridge.allowMain(receiver));
            } finally {
                DanpungNav.endAll();
                DanpungNavBridge.endAll();
                RuntimeFixture.resetTurn();
                RuntimeFixture.resetGuide();
                RuntimeFixture.resetMain();
                DanpungGuide.noHandler = oldHandler;
                android.os.SystemClock.T = saved;
            }
        }
    }

    /** 1B: step 0 without a native main (UNKNOWN 0) blanks the previous turn at once, even with a valid step 1. */
    private static void unknownStepZeroClearsMain() {
        Object receiver = new ClusterReceiver();
        HostCpStandardTest.FakeCluster cluster = fake(receiver);
        long saved = android.os.SystemClock.T;
        boolean oldHandler = DanpungGuide.noHandler;
        DanpungGuide.noHandler = true;
        try {
            android.os.SystemClock.T = 10000;
            check("unknown-left-turn-shown", showMain(receiver, state(step(7, "left")), 1, 4, 120));
            int before = clears(cluster);
            byte[] unknown = state(step(0, "unknown"), step(8, "right"));
            bridgeCommit(receiver, DanpungNav.STATE_KIND, unknown);
            DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, android.os.SystemClock.T);
            check("unknown-step-zero-primary-is-step-one", s.primaryIndex() == 1 && s.type(0) == 0);
            check("unknown-step-zero-clears-main-at-commit", clears(cluster) == before + 1);
            check("unknown-step-zero-future-right-not-shown", !DanpungNavBridge.in(receiver, "", 2, 4, -1, -1)
                    && !DanpungNavBridge.currentMain(receiver, 4, 2) && !DanpungNavBridge.allowMain(receiver));
            DanpungNavBridge.in(receiver, "", DanpungNav.STATE_KIND, DanpungNav.END, unknown.length, crc(unknown));
            check("unknown-step-zero-no-second-clear", clears(cluster) == before + 1);
            check("native-main-types", !DanpungNavBridge.hasNativeMain(0) && DanpungNavBridge.hasNativeMain(1)
                    && DanpungNavBridge.hasNativeMain(2) && DanpungNavBridge.hasNativeMain(36)
                    && DanpungNavBridge.hasNativeMain(50) && !DanpungNavBridge.hasNativeMain(51)
                    && !DanpungNavBridge.hasNativeMain(-1));
            check("unknown-step-zero-has-no-current-main", !DanpungNavBridge.hasCurrentMain(s)
                    && !DanpungNavBridge.hasCurrentMain(null));
        } finally {
            DanpungNav.endAll();
            DanpungNavBridge.endAll();
            RuntimeFixture.resetTurn();
            RuntimeFixture.resetGuide();
            RuntimeFixture.resetMain();
            DanpungGuide.noHandler = oldHandler;
            android.os.SystemClock.T = saved;
        }
    }

    static void resetLive() {
        DanpungNavBridge.endAll();
        RuntimeFixture.resetLegacy();
        RuntimeFixture.resetTurn();
        RuntimeFixture.resetGuide();
        RuntimeFixture.resetMain();
        RuntimeFixture.resetResend();
        DanpungGuide.noHandler = true;
    }

    private static void resumeBetweenBeats() {
        long saved = android.os.SystemClock.T;
        boolean oldHandler = DanpungGuide.noHandler;
        try {
            for (int phase : new int[]{1000, 5000}) {
                for (int gap : new int[]{15000, 15001, 15999, 16001, 17000, 19999, 20001, 600000, 600001}) {
                    resetLive();
                    Object r = new ClusterReceiver();
                    long base = android.os.SystemClock.T = 10000;
                    String id = "position resume " + phase + "/" + gap;
                    int kmh = gap <= 600000 ? 0 : 5; // time in which the car stands is not part of the cap
                    check(id + " setup", showMain(r, state(step(8, "turn")), 2, 4, 650));
                    int before = clears(fake(r));
                    for (int t = phase; t < gap; t += 5000) {
                        android.os.SystemClock.T = base + t;
                        DanpungStandard.sample(kmh, base + t);
                        DanpungNavBridge.beat(base + t);
                    }
                    android.os.SystemClock.T = base + gap;
                    DanpungStandard.sample(kmh, base + gap);
                    byte[] msg = position(646, 2996);
                    bridgeCommit(r, DanpungNav.POSITION_KIND, msg);
                    boolean sent = DanpungNavBridge.distance(r)
                            && DanpungTurn.dist(r, 646, 646, 1) && DanpungNavBridge.allowMain(r);
                    DanpungNavBridge.in(r, "", DanpungNav.POSITION_KIND, DanpungNav.END, msg.length, crc(msg));
                    DanpungNav.Snapshot n = DanpungNav.snapshot(r, base + gap);
                    if (gap <= 600000) check(id, sent && n != null && n.currentDistance == 646 && clears(fake(r)) == before);
                    else check(id + " cap", n == null && clears(fake(r)) == before + 1);
                }
            }
        } finally {
            resetLive();
            DanpungGuide.noHandler = oldHandler;
            android.os.SystemClock.T = saved;
        }
    }

    private static void retiredReceiver() {
        long saved = android.os.SystemClock.T;
        boolean oldHandler = DanpungGuide.noHandler;
        try {
            for (int kind = 0; kind < 3; kind++) {
                resetLive();
                Object a = new ClusterReceiver(), b = new ClusterReceiver();
                android.os.SystemClock.T = 10000;
                check("first manager", showMain(a, state(step(8, "turn")), 2, 4, 650));
                android.os.SystemClock.T += 100;
                check("second manager", showMain(b, state(step(8, "turn")), 2, 4, 310));
                DanpungGuide.aaTbt(fake(b), 67, 310, 0);
                DanpungNavBridge.mainSent(b);
                DanpungResend.f2Aa(new byte[]{(byte) 242, 2, 67, (byte) 173, 0});
                boolean granted = kind == 0 ? DanpungNavBridge.canClear(a) : DanpungNavBridge.stopped(a, kind - 1);
                check("retired cleanup " + kind, !granted && DanpungNav.snapshot(b, android.os.SystemClock.T) != null);
                for (int i = 0; i < 5; i++) DanpungResend.tick(android.os.SystemClock.T += 2000);
                check("current manager still resends " + kind, fake(b).ahead.size() == 5);
                check("current manager may release " + kind, DanpungNavBridge.canClear(b));
                DanpungResend.tick(android.os.SystemClock.T += 2000);
                check("no resend after release " + kind, fake(b).ahead.size() == 5);
            }
        } finally {
            resetLive();
            DanpungGuide.noHandler = oldHandler;
            android.os.SystemClock.T = saved;
        }
    }

    private static void aaReceipts() {
        long saved = android.os.SystemClock.T;
        try {
            for (int path = 0; path < 2; path++) {
                for (int scenario = 0; scenario < 8; scenario++) {
                    resetLive();
                    android.os.SystemClock.T = 16000;
                    android.os.SystemProperties.S.clear();
                    android.os.SystemProperties.P.clear();
                    final ClusterReceiver receiver = new ClusterReceiver();
                    final HostCpStandardTest.FakeCluster sink = (HostCpStandardTest.FakeCluster) receiver.mClusterService;
                    final boolean[] early = new boolean[1];
                    final int action = scenario;
                    sink.failLane = action == 1;
                    sink.duringLane = new Runnable() {
                        public void run() {
                            early[0] = DanpungGuide.AA.shown() || DanpungGuide.AA.lanes() != 0;
                            if (action == 2) HostStockLanesTest.phone(DanpungGuide.KEY_CP, 3, 1);
                            if (action == 3) DanpungNavBridge.stopped(receiver);
                            if (action == 4) DanpungNavBridge.destroying(receiver);
                            if (action == 5) android.os.SystemClock.T += 30;
                            if (action == 6) DanpungNavBridge.destroying(new ClusterReceiver());
                            if (action == 7) receiver.mClusterService = new HostCpStandardTest.FakeCluster();
                        }
                    };
                    byte[] blob = state(step(8, "turn", lane(direction(4, true))));
                    if (path == 0) bridgeCommit(receiver, DanpungNav.STATE_KIND, blob);
                    else DanpungNavBridge.in(receiver,"0102010000",0,DanpungTurn.EV_LANES,0,0);
                    String name = "AA-return-" + path + "-" + scenario;
                    boolean ok = scenario == 0 || scenario == 5 || scenario == 6;
                    String stamp = android.os.SystemProperties.get(DanpungGuide.KEY_AA,"");
                    check(name+"-receipt", !early[0] && DanpungGuide.AA.shown() == ok
                            && DanpungGuide.AA.lanes() == (ok ? 1 : 0));
                    check(name+"-no-cleanup-of-undelivered", sink.laneFrames.size() == (scenario == 1 ? 0 : 1));
                    if (ok) check(name+"-stamp", stamp.split(";").length == 12
                            && Long.parseLong(stamp.split(";")[4]) == android.os.SystemClock.T);
                    if (action == 0) {
                        android.os.SystemClock.T += 400;
                        if (path == 0) {
                            DanpungNavBridge.in(receiver,"",DanpungNav.STATE_KIND,DanpungNav.END,blob.length,crc(blob));
                            bridgeCommit(receiver, DanpungNav.STATE_KIND, blob);
                        } else DanpungNavBridge.in(receiver,"0102010000",0,DanpungTurn.EV_LANES,0,0);
                        String again = android.os.SystemProperties.get(DanpungGuide.KEY_AA,"");
                        check(name+"-same-picture-is-not-a-write", sink.laneFrames.size() == 1
                                && again.split(";").length == 12 && "16000".equals(again.split(";")[4]));
                    }
                }
            }
        } finally {
            resetLive();
            android.os.SystemProperties.S.clear();
            android.os.SystemClock.T = saved;
        }
    }

    private static void lazyLabels() {
        Object r=reset();
        Wire w=new Wire();
        for (int i=0;i<64;i++) {
            Wire names=new Wire().text(1,"").text(1,"🚏"+i).text(1,"road\0"+i);
            Wire turn=new Wire().message(1,new Wire().integer(1,8).bytes());
            if (i>0) turn.message(2,new Wire().text(1,"👁;:ㅎ"+i).bytes());
            for (int j=0;j<i%4;j++) turn.message(3,lane(direction(j+1,true)));
            w.message(1,turn.message(4,names.bytes()).bytes());
            if ((i&3)==0) w.message(2,new Wire().text(1," 충전 🚗 "+i+" ").bytes());
        }
        eq("indexed steps", DanpungNav.STATE,deliver(r,DanpungNav.STATE_KIND,w.bytes()));
        DanpungNav.Snapshot v=snapshot(r);
        check("no caption",v.label(0,-1)==null);
        check("same empty and missing differ",v.containsRoad("")&&!v.containsRoad(null));
        for (int i=63;i>=0;i--) {
            if (i>0) eq("caption "+i,"👁;:ㅎ"+i,v.label(i,-1));
            eq("empty road "+i,"",v.label(i,0));
            eq("utf8 road "+i,"🚏"+i,v.label(i,1));
            eq("interior null "+i,"road\0"+i,v.label(i,2));
            eq("lane count "+i,i%4,v.laneCount(i));
            eq("token bytes "+i,2*(i%4),v.laneSpan(i) & 511);
            byte[] frame=DanpungNavBridge.frame(v,i);
            check("only selected lanes "+i,frame!=null && (frame[1]&255)==i%4);
            if ((i&3)==0) eq("stop "+i," 충전 🚗 "+i+" ",v.destination(i/4));
        }
        v.stateKey().get();
        check("cursor belongs to caller",v.sameState(snapshot(r))&&v.stateKey().position()==0);
        boolean refused=false;
        try { v.type(64); } catch (IndexOutOfBoundsException expected) { refused=true; }
        check("bad step cannot address token pool",refused);
        for (int type = 0; type <= 51; type++) {
            Object source = new Object();
            byte[] raw = state(step(type,"main"));
            check("raw main " + type, deliver(source, DanpungNav.STATE_KIND,raw) == DanpungNav.STATE);
            DanpungNav.Snapshot current = snapshot(source);
            check("same native predicate " + type, DanpungNavBridge.hasCurrentMain(current)
                    == DanpungNavBridge.hasNativeMain(type));
            check("expiry removes native eligibility " + type,
                    !DanpungNavBridge.hasCurrentMain(DanpungNav.snapshot(source,now+15001)));
            DanpungNav.end(source);
        }
    }

    public static void main(String[] args) {
        data();
        lazyLabels();
        laneStepHint();
        roles();
        distances();
        lifecycle();
        transport();
        malformed();
        bounds();
        aaReceipts();
        queuedTurnDistance();
        resumeBetweenBeats();
        retiredReceiver();
        forkAfterStraightMain();
        unknownStepZeroClearsMain();
        System.out.println("NavigationMessageTest " + (cases - failures) + "/" + cases);
        if (failures != 0) throw new AssertionError("NavigationMessageTest failures=" + failures);
    }

    private static void laneStepHint() {
        Object receiver = reset();
        byte[] both = lane(direction(4, false), direction(5, false));
        for (int type : new int[]{5, 6, 0}) {
            int firstType = type == 6 ? 5 : 6;
            deliver(receiver, DanpungNav.STATE_KIND, state(step(firstType, "current"),
                    step(type, "lane", both)));
            DanpungNav.Snapshot nav = snapshot(receiver);
            eq("AA lane geometry uses its own step " + type, 1, nav.laneIndex());
            byte[] frame = DanpungNavBridge.frame(nav,nav.laneIndex());
            if (type == 0) check("AA single lane opposite tie unresolved without bound hint", frame == null);
            else check("AA single lane uses semantic turn " + type, frame != null
                    && frame[19] == (type == 5 ? 7 : 3) && frame[20] == 0 && frame[21] == 0);
        }
    }

    private static void data() {
        Object r = reset();
        byte[] mixed = lane(direction(1, false), direction(5, true), direction(9, false));
        byte[] left = lane(direction(4, true), direction(1, false));
        byte[] first = step(2, "name-change");
        byte[] second = step(8, "right", mixed, left);
        byte[] s = state(first, second);
        eq("state-accepted", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, s));
        DanpungNav.Snapshot v = snapshot(r);
        eq("all-steps-kept", 2, v.stepCount);
        eq("later-lanes-not-lost", 2, v.laneCount(1));
        eq("first-step-has-no-lanes", 0, v.laneCount(0));
        eq("native-type-not-legacy-enum", 8, v.type(1));
        eq("lane-candidate-keeps-index", 1, v.laneIndex());
        eq("current-step-is-not-primary", 0, v.currentIndex());
        eq("name-change-skipped-for-primary", 1, v.primaryIndex());
        eq("no-distance-in-state", -1, v.currentDistance);
        java.nio.IntBuffer l = v.laneFields(1);
        check("immutable-raw-shapes", l.isReadOnly());
        eq("all-directions-kept", 3, l.get(0));
        check("recommendation-not-broadcast-to-whole-lane", (l.get(2)&1) == 0
                && (l.get(4)&1) != 0 && (l.get(6)&1) == 0);
        eq("recommended-direction-native-shape", 5, l.get(3));
        eq("nonrecommended-uturn-kept", 9, l.get(5));
        eq("road-kept-in-memory", "right-road", v.label(1,0));
        eq("cue-kept-separate-from-road", "right", v.label(1,-1));
        check("content-id-is-sha256", v.contentId().remaining()==8 && v.contentId().isReadOnly());
        check("step-signature-is-sha256", v.signature(1).remaining()==8 && v.signature(1).isReadOnly());
        boolean immutable = false;
        try { v.signature(1).put(0, 3); } catch (UnsupportedOperationException expected) { immutable = true; }
        check("steps-immutable", immutable);
        immutable = false;
        try { l.put(0, 0); } catch (UnsupportedOperationException expected) { immutable = true; }
        check("directions-immutable", immutable);

        now++;
        deliver(r, DanpungNav.POSITION_KIND, position(54, 1500));
        v = snapshot(r);
        eq("current-position-owned-by-step-zero", 54, v.distanceForStep(0));
        eq("future-lane-distance-not-borrowed", -1, v.distanceForStep(v.laneIndex()));
        eq("future-primary-distance-not-borrowed", -1, v.distanceForStep(v.primaryIndex()));
        eq("destination-distance-kept-separate", 1500, v.destinationMeters(0));
        eq("step-time-kept", 64, v.timeForStep(0));
        eq("destination-time-kept", 345, v.destinationSeconds(0));
        eq("future-step-time-unknown", -1, v.timeForStep(1));
        eq("out-of-range-distance-unknown", -1, v.distanceForStep(99));

        r = reset();
        Wire large = new Wire();
        for (int i = 0; i < 20; i++) large.message(1, step(i == 19 ? 7 : 2, "long-fixture-step-" + i,
                i == 19 ? mixed : lane(direction(1, false))));
        byte[] big = large.bytes();
        check("fixture-beyond-old-600-byte-dump", big.length > 600);
        eq("complete-frame-over-600-accepted", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, big));
        eq("step-after-byte-600-preserved", 20, snapshot(r).stepCount);
        eq("meaningful-step-after-byte-600", 19, snapshot(r).primaryIndex());
        eq("late-recommendation-retained", 5, snapshot(r).laneFields(19).get(3));

        r = reset();
        byte[] destination = new Wire().text(1, "fixture-destination")
                .message(2, new Wire().integer(1, 8).integer(2, 3).integer(3, 150).bytes()).bytes();
        byte[] withDest = new Wire().raw(state(second)).message(2, destination).bytes();
        deliver(r, DanpungNav.STATE_KIND, withDest);
        eq("destination-kept", "fixture-destination", snapshot(r).destination(0));
        eq("charging-kept", 150, snapshot(r).charging(0,3));
        int[] observation = {42,32774,40,2,-1,0,0,0,1,-1,2,0,0,1,0,0,0,0,0,0};
        for (int[] probe : new int[][]{{7,50000,1},{7,50001,2},{7,180000,2},{7,7000,1},{7,-1,0},
                {6,180000,-1},{5,180000,-1},{3,180000,-1},{0,180000,-1}}) {
            byte[] log = new byte[768];
            int length = kr.danpung.dnative.DAaBridge.projection(26,observation,log,probe[0],probe[1]);
            String line = new String(log,0,Math.max(0,length),UTF8);
            check("EV stop observation gate="+probe[0]+" band="+probe[2],
                    length>0 && !line.contains("180000") && (probe[2]<0 ? !line.contains(" evnext=")
                            : line.endsWith(" evnext="+probe[2])));
        }
        DanpungNav.Snapshot original = snapshot(r);
        for (int[] plan : new int[][] {{33744,180000,-1}, {34999,7000,-1}, {77400,350000,1432},
                {61859,240000,600}, {33744,180000,-2}}) {
            byte[] detail = new Wire().integer(1, plan[0]).integer(2, plan[1]).integer(3, plan[2]).bytes();
            byte[] stop = new Wire().text(1, "fixture-destination").message(2, detail).bytes();
            byte[] next = new Wire().raw(state(second)).message(2, stop).bytes();
            eq("ev-plan-preserves-guidance", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, next));
            DanpungNav.Snapshot updated = snapshot(r);
            check("ev-plan-same-route", updated.sameState(original));
            if (plan[2] < -1) check("invalid-plan-isolated", !updated.hasCharging(0) && updated.charging(0,2)==-1);
            else {
                eq("ev-plan-field-1", plan[0], updated.charging(0,1));
                eq("ev-plan-field-2", plan[1], updated.charging(0,2));
                eq("ev-plan-field-3", plan[2], updated.charging(0,3));
            }
        }
        byte[] dc = new Wire().integer(2,180000).bytes();
        byte[] plain = new Wire().text(1,"plain").bytes();
        for (byte[] stop : new byte[][]{
                new Wire().message(2,dc).message(2,dc).bytes(),
                new Wire().message(2,new Wire().integer(2,7000).integer(2,180000).bytes()).bytes()}) {
            // Singular fields already fail the structural check. Never weaken
            // that contract to get an EV diagnostic from an ambiguous packet.
            byte[] ambiguous = new Wire().raw(state(second)).message(2,stop).bytes();
            eq("duplicate charging block rejected",DanpungNav.REJECTED,
                    deliver(r,DanpungNav.STATE_KIND,ambiguous));
            check("no stale EV state on rejection",snapshot(r)==null);
        }
        byte[] twoStops = new Wire().raw(state(second)).message(2,plain)
                .message(2,new Wire().message(2,dc).bytes()).bytes();
        eq("two different stops",DanpungNav.STATE,deliver(r,DanpungNav.STATE_KIND,twoStops));
        check("second stop cannot attest first",!snapshot(r).hasCharging(0) && snapshot(r).charging(0,2)==-1
                && snapshot(r).charging(1,2)==180000 && snapshot(r).charging(2,2)==-1);
    }

    private static void roles() {
        int[][] nearFar = {{54, 1500}, {33, 1600}, {15, 888}};
        for (int[] distances : nearFar) {
            Object r = reset();
            deliver(r, DanpungNav.STATE_KIND, state(step(36, "near-straight", lane(direction(1, true))),
                    step(7, "far-left", lane(direction(4, true)))));
            deliver(r, DanpungNav.POSITION_KIND, position(distances[0], distances[1]));
            DanpungNav.Snapshot s = snapshot(r);
            String id = distances[0] + "-vs-" + distances[1];
            eq(id + "-lane-is-near-step", 0, s.laneIndex());
            eq(id + "-lane-distance", distances[0], s.distanceForStep(s.laneIndex()));
            eq(id + "-primary-is-other-step", 1, s.primaryIndex());
            eq(id + "-far-step-distance-not-fabricated", -1, s.distanceForStep(s.primaryIndex()));
            eq(id + "-destination-not-step-distance", distances[1], s.destinationMeters(0));
        }
        int[] types = {0, 1, 2, 36, 8, 39, 47, 999};
        int[] expected = {-1, -1, -1, 0, 0, 0, 0, -1};
        for (int i = 0; i < types.length; i++) {
            Object r = reset();
            deliver(r, DanpungNav.STATE_KIND, state(step(types[i], "single")));
            eq("single-primary-" + types[i], expected[i], snapshot(r).primaryIndex());
            eq("single-type-preserved-" + types[i], types[i], snapshot(r).type(0));
        }
        Object r = reset();
        deliver(r, DanpungNav.STATE_KIND, state(step(36, "straight-a"), step(2, "name"), step(36, "straight-b")));
        eq("straight-fallback-is-first-straight", 0, snapshot(r).primaryIndex());
        r = reset();
        deliver(r, DanpungNav.STATE_KIND, state(step(8, "single", lane(direction(5, true)))));
        deliver(r, DanpungNav.POSITION_KIND, position(300, 900));
        eq("single-step-has-own-distance", 300, snapshot(r).distanceForStep(snapshot(r).primaryIndex()));
        eq("single-step-lane-current", 0, snapshot(r).laneIndex());
        r = reset();
        deliver(r, DanpungNav.STATE_KIND, state(step(8, "unknown-shape", lane(direction(99, true)))));
        DanpungNav.Snapshot d = snapshot(r);
        check("unknown-shape-preserved-not-known", d.laneFields(0).get(1) == 99
                && (d.laneFields(0).get(2) & 1) != 0 && unsupported(d) == 1 && d.reason(0) != 0);
        r = reset();
        byte[] roundabout = new Wire().message(1, new Wire().integer(1, 35).integer(2, 3).integer(3, 270).bytes()).bytes();
        deliver(r, DanpungNav.STATE_KIND, state(roundabout));
        eq("roundabout-exit-preserved", 3, snapshot(r).detail(0,3));
        eq("roundabout-angle-preserved", 270, snapshot(r).detail(0,4));
    }

    private static void distances() {
        Object r = reset();
        deliver(r, DanpungNav.STATE_KIND, state(step(8, "distance")));
        byte[] d = new Wire().integer(1, 888).text(2, "0.9").integer(3, 3).bytes();
        deliver(r, DanpungNav.POSITION_KIND, posDistance(d));
        eq("raw-meters-beat-rounded-km-text", 888, snapshot(r).currentDistance);
        check("raw-distance-not-derived", !snapshot(r).derivedFromDisplay());
        d = new Wire().text(2, "1.6").integer(3, 3).bytes();
        deliver(r, DanpungNav.POSITION_KIND, posDistance(d));
        eq("explicit-display-km-fallback", 1600, snapshot(r).currentDistance);
        check("display-fallback-marked", snapshot(r).derivedFromDisplay());
        int[] units = {1, 2, 3, 4, 5, 6, 7};
        int[] meters = {1, 1000, 1000, 1609, 1609, 0, 1};
        for (int i = 0; i < units.length; i++) {
            deliver(r, DanpungNav.POSITION_KIND, posDistance(new Wire().text(2, "1").integer(3, units[i]).bytes()));
            eq("explicit-display-unit-" + units[i], meters[i], snapshot(r).currentDistance);
        }
        String[] invalid = {"", "x", "1,5", "888 m", "NaN", "Infinity", "-1", "1e3", ".", "99999999999999999999999"};
        for (String text : invalid) {
            deliver(r, DanpungNav.POSITION_KIND, posDistance(new Wire().text(2, text).integer(3, 1).bytes()));
            eq("unusable-display-distance-" + text, -1, snapshot(r).currentDistance);
        }
        deliver(r, DanpungNav.POSITION_KIND, posDistance(new Wire().text(2, "300").integer(3, 99).bytes()));
        eq("unknown-display-unit-does-not-invent-meters", -1, snapshot(r).currentDistance);
        deliver(r, DanpungNav.POSITION_KIND, posDistance(new Wire().integer(1, 123).integer(3, 99).bytes()));
        eq("explicit-meters-do-not-depend-on-display-unit", 123, snapshot(r).currentDistance);
        deliver(r, DanpungNav.POSITION_KIND, posDistance(new Wire().integer(1, -1).text(2, "888").integer(3, 1).bytes()));
        eq("explicit-unknown-meters-not-overridden-by-text", -1, snapshot(r).currentDistance);
        deliver(r, DanpungNav.POSITION_KIND, new Wire().message(1, new Wire().integer(2, 7).bytes()).bytes());
        eq("time-only-position-clears-previous-distance", -1, snapshot(r).currentDistance);
        eq("time-only-position-preserved", 7, snapshot(r).timeForStep(0));
        deliver(r, DanpungNav.POSITION_KIND, position(0, 400));
        eq("zero-distance-is-present", 0, snapshot(r).currentDistance);
        deliver(r, DanpungNav.POSITION_KIND, new Wire().message(2, new Wire().message(1, distance(1600)).bytes()).bytes());
        eq("destination-only-update-not-current-step", -1, snapshot(r).currentDistance);
    }

    private static void lifecycle() {
        Object r = reset();
        byte[] s = state(step(8, "stable", lane(direction(5, true))), step(7, "later"));
        deliver(r, DanpungNav.STATE_KIND, s);
        deliver(r, DanpungNav.POSITION_KIND, position(264, 1500));
        DanpungNav.Snapshot before = snapshot(r);
        now += 100;
        deliver(r, DanpungNav.STATE_KIND, s);
        DanpungNav.Snapshot after = snapshot(r);
        eq("same-state-preserves-position", 264, after.currentDistance);
        eq("same-state-keeps-generation", before.stateGeneration, after.stateGeneration);
        eq("same-state-keeps-route-epoch", before.routeEpoch, after.routeEpoch);
        byte[] reordered = new Wire().message(4, new Wire().text(1, "stable-road").bytes())
                .message(3, lane(direction(5, true)))
                .message(2, new Wire().text(1, "stable").bytes())
                .message(1, new Wire().integer(1, 8).bytes()).bytes();
        now += 100;
        deliver(r, DanpungNav.STATE_KIND, state(reordered, step(7, "later")));
        after = snapshot(r);
        eq("semantic-repeat-field-order-keeps-position", 264, after.currentDistance);
        eq("semantic-repeat-keeps-generation", before.stateGeneration, after.stateGeneration);
        check("wire-content-id-still-distinguishes-bytes", !before.contentId().equals(after.contentId()));
        now += 100;
        deliver(r, DanpungNav.STATE_KIND, state(step(8, "stable", lane(direction(5, true))), step(11, "future-changed")));
        after = snapshot(r);
        eq("future-only-change-needs-new-position", -1, after.currentDistance);
        eq("future-change-increments-state-generation", before.stateGeneration + 1, after.stateGeneration);
        eq("future-change-invalidates-ambiguous-step-context", before.stepGeneration + 1, after.stepGeneration);
        now += 100;
        deliver(r, DanpungNav.STATE_KIND, state(step(7, "new-first")));
        after = snapshot(r);
        eq("changed-first-clears-old-distance", -1, after.currentDistance);
        eq("changed-first-increments-step-generation", before.stepGeneration + 2, after.stepGeneration);
        check("changed-first-no-old-position", !after.hasPosition());
        deliver(r, DanpungNav.POSITION_KIND, position(33, 1600));
        eq("new-position-applies-to-new-first", 33, snapshot(r).currentDistance);

        Object repeated = reset();
        byte[] sameTurn = step(8, "identical-right", lane(direction(5, true)));
        deliver(repeated, DanpungNav.STATE_KIND, state(sameTurn, sameTurn));
        deliver(repeated, DanpungNav.POSITION_KIND, position(45, 900));
        long oldStep = snapshot(repeated).stepGeneration;
        deliver(repeated, DanpungNav.STATE_KIND, state(sameTurn));
        eq("identical-consecutive-step-advance-does-not-keep-old45", -1, snapshot(repeated).currentDistance);
        eq("identical-consecutive-step-advance-has-new-context", oldStep + 1, snapshot(repeated).stepGeneration);
        deliver(repeated, DanpungNav.POSITION_KIND, position(80, 800));
        eq("identical-consecutive-step-gets-own80", 80, snapshot(repeated).currentDistance);

        // Restore the independent fixture after reset() cleared all receivers above.
        r = reset();
        deliver(r, DanpungNav.STATE_KIND, state(step(7, "new-first")));
        deliver(r, DanpungNav.POSITION_KIND, position(33, 1600));

        long epoch = snapshot(r).routeEpoch;
        DanpungNav.end(r);
        check("explicit-end-drops-state", snapshot(r) == null);
        deliver(r, DanpungNav.POSITION_KIND, position(15, 888));
        check("position-without-state-does-not-resurrect-route", snapshot(r) == null);
        deliver(r, DanpungNav.STATE_KIND, state(step(7, "new-first")));
        check("same-looking-new-route-gets-new-epoch", snapshot(r).routeEpoch > epoch);
        eq("new-route-does-not-borrow-prestate-position", -1, snapshot(r).currentDistance);

        deliver(r, DanpungNav.POSITION_KIND, position(300, 900));
        now += DanpungNav.FRESH_MS - 1;
        deliver(r, DanpungNav.POSITION_KIND, position(300, 900));
        check("duplicate-position-refreshes-state", snapshot(r).fresh && snapshot(r).currentDistance == 300);
        now += DanpungNav.FRESH_MS + 1;
        after = snapshot(r);
        check("stale-state-exposed-but-ineligible", !after.fresh && after.currentIndex() == -1
                && after.primaryIndex() == -1 && after.laneIndex() == -1 && after.currentDistance == -1);
        deliver(r, DanpungNav.POSITION_KIND, position(200, 800));
        check("position-cannot-revive-expired-step-identity", snapshot(r) == null);

        r = reset();
        s = state(step(8, "fresh-state-stale-position"));
        deliver(r, DanpungNav.STATE_KIND, s);
        deliver(r, DanpungNav.POSITION_KIND, position(260, 500));
        now += 10000;
        deliver(r, DanpungNav.STATE_KIND, s);
        now += 6000;
        after = snapshot(r);
        check("fresh-repeat-state-does-not-refresh-position-age", after.fresh && !after.positionFresh && after.currentDistance == -1);
        deliver(r, DanpungNav.STATE_KIND, new byte[0]);
        check("empty-state-clears-steps", snapshot(r).stepCount == 0 && snapshot(r).currentDistance == -1);
        deliver(r, DanpungNav.POSITION_KIND, position(123, 999));
        eq("position-on-empty-state-not-a-step-distance", -1, snapshot(r).currentDistance);
        DanpungNav.endAll();
        check("end-all-clears-state", snapshot(r) == null);
    }

    private static void transport() {
        Object r = reset();
        byte[] s = state(step(8, "transport"));
        eq("ordinary-event-not-consumed", DanpungNav.NOT_EVENT, event(r, "fixture", 2, 4, 0, 0));
        eq("transport-start", DanpungNav.CONTROL, begin(r, DanpungNav.STATE_KIND, s));
        check("partial-frame-not-visible", snapshot(r) == null);
        check("partial-frame-not-suppressing", !DanpungNav.suppressLegacy(r, now));
        chunks(r, DanpungNav.STATE_KIND, s);
        eq("valid-commit", DanpungNav.STATE, commit(r, DanpungNav.STATE_KIND, s));
        check("valid-commit-does-not-auto-suppress", !DanpungNav.suppressLegacy(r, now));
        check("handled-commit-can-arm", DanpungNav.armSuppression(r, now));
        check("handled-commit-suppresses-only-until-end", DanpungNav.suppressLegacy(r, now));
        eq("scope-end", DanpungNav.CONTROL, end(r, DanpungNav.STATE_KIND, s));
        check("scope-end-restores-legacy", !DanpungNav.suppressLegacy(r, now));
        check("cannot-rearm-after-end", !DanpungNav.armSuppression(r, now));

        begin(r, DanpungNav.STATE_KIND, s); chunks(r, DanpungNav.STATE_KIND, s); commit(r, DanpungNav.STATE_KIND, s);
        DanpungNav.armSuppression(r, now);
        now += DanpungNav.SCOPE_MS + 1;
        check("scope-timeout-restores-legacy", !DanpungNav.suppressLegacy(r, now));
        end(r, DanpungNav.STATE_KIND, s);

        Object other = new Object();
        begin(r, DanpungNav.STATE_KIND, s);
        byte[] t = state(step(7, "other-receiver"));
        begin(other, DanpungNav.STATE_KIND, t);
        chunks(other, DanpungNav.STATE_KIND, t); commit(other, DanpungNav.STATE_KIND, t); end(other, DanpungNav.STATE_KIND, t);
        chunks(r, DanpungNav.STATE_KIND, s); commit(r, DanpungNav.STATE_KIND, s); end(r, DanpungNav.STATE_KIND, s);
        eq("interleaved-receivers-do-not-mix-first", 8, snapshot(r).type(0));
        eq("interleaved-receivers-do-not-mix-second", 7, snapshot(other).type(0));

        begin(r, DanpungNav.STATE_KIND, s);
        eq("duplicate-begin-rejected", DanpungNav.REJECTED, begin(r, DanpungNav.STATE_KIND, s));
        check("duplicate-begin-invalidates-old-state", snapshot(r) == null);
        begin(r, DanpungNav.STATE_KIND, s);
        eq("wrong-chunk-offset", DanpungNav.REJECTED, event(r, "00", DanpungNav.STATE_KIND, DanpungNav.CHUNK, 1, crc(s)));
        begin(r, DanpungNav.STATE_KIND, s);
        eq("wrong-chunk-kind", DanpungNav.REJECTED, event(r, "00", DanpungNav.POSITION_KIND, DanpungNav.CHUNK, 0, crc(s)));
        begin(r, DanpungNav.STATE_KIND, s);
        eq("bad-hex", DanpungNav.REJECTED, event(r, "xx", DanpungNav.STATE_KIND, DanpungNav.CHUNK, 0, crc(s)));
        begin(r, DanpungNav.STATE_KIND, s);
        eq("odd-hex", DanpungNav.REJECTED, event(r, "0", DanpungNav.STATE_KIND, DanpungNav.CHUNK, 0, crc(s)));
        begin(r, DanpungNav.STATE_KIND, s);
        event(r, hex(s, 0, 1), DanpungNav.STATE_KIND, DanpungNav.CHUNK, 0, crc(s));
        eq("duplicate-chunk", DanpungNav.REJECTED, event(r, hex(s, 0, 1), DanpungNav.STATE_KIND, DanpungNav.CHUNK, 0, crc(s)));
        begin(r, DanpungNav.STATE_KIND, s);
        eq("early-commit", DanpungNav.REJECTED, commit(r, DanpungNav.STATE_KIND, s));
        begin(r, DanpungNav.STATE_KIND, s);
        now += DanpungNav.ASSEMBLY_MS + 1;
        eq("assembly-timeout", DanpungNav.REJECTED, chunks(r, DanpungNav.STATE_KIND, s));
        begin(r, DanpungNav.STATE_KIND, s);
        byte[] corrupt = s.clone(); corrupt[corrupt.length - 1] ^= 1;
        event(r, hex(corrupt, 0, corrupt.length), DanpungNav.STATE_KIND, DanpungNav.CHUNK, 0, crc(s));
        eq("crc-mismatch", DanpungNav.REJECTED, commit(r, DanpungNav.STATE_KIND, s));
        eq("oversize-header", DanpungNav.REJECTED, event(r, "", DanpungNav.STATE_KIND, DanpungNav.BEGIN, DanpungNav.MAX_BYTES + 1, 0));
        eq("negative-header", DanpungNav.REJECTED, event(r, "", DanpungNav.STATE_KIND, DanpungNav.BEGIN, -1, 0));
        eq("unexpected-kind", DanpungNav.REJECTED, event(r, "", 0x8004, DanpungNav.BEGIN, 0, 0));
        eq("null-receiver", DanpungNav.REJECTED, event(null, "", DanpungNav.STATE_KIND, DanpungNav.BEGIN, 0, 0));
        begin(r, DanpungNav.STATE_KIND, s); chunks(r, DanpungNav.STATE_KIND, s); commit(r, DanpungNav.STATE_KIND, s);
        DanpungNav.armSuppression(r, now);
        eq("wrong-end-token-rejected", DanpungNav.REJECTED,
                event(r, "", DanpungNav.STATE_KIND, DanpungNav.END, s.length, crc(s) ^ 1));
        check("wrong-end-clears-state-and-scope", snapshot(r) == null && !DanpungNav.suppressLegacy(r, now));
        for (int reason = 1; reason <= 4; reason++) {
            deliver(r, DanpungNav.STATE_KIND, s);
            eq("native-invalid-reason-" + reason, DanpungNav.REJECTED,
                    event(r, "", DanpungNav.STATE_KIND, DanpungNav.INVALID, 999, reason));
            check("native-invalid-clears-" + reason, snapshot(r) == null);
            eq("invalid-scope-end-" + reason, DanpungNav.CONTROL,
                    event(r, "", DanpungNav.STATE_KIND, DanpungNav.END, 999, 0));
        }
        DanpungNav.endAll();
        Object[] receivers = new Object[DanpungNav.MAX_RECEIVERS + 1];
        for (int i = 0; i < receivers.length; i++) receivers[i] = new Object();
        for (int i = 0; i < DanpungNav.MAX_RECEIVERS; i++) deliver(receivers[i], DanpungNav.STATE_KIND, s);
        eq("receiver-count-bounded", DanpungNav.REJECTED, deliver(receivers[DanpungNav.MAX_RECEIVERS], DanpungNav.STATE_KIND, s));
        DanpungNav.end(receivers[0]);
        eq("receiver-slot-reusable-after-end", DanpungNav.STATE, deliver(receivers[DanpungNav.MAX_RECEIVERS], DanpungNav.STATE_KIND, s));
    }

    private static void rejects(String name, int kind, byte[] payload) {
        Object r = reset();
        deliver(r, DanpungNav.STATE_KIND, state(step(8, "previous-valid")));
        eq(name, DanpungNav.REJECTED, deliver(r, kind, payload));
        check(name + "-no-stale-rich-state", snapshot(r) == null && !DanpungNav.suppressLegacy(r, now));
    }
    private static void malformed() {
        rejects("zero-field-number", DanpungNav.STATE_KIND, new byte[] {0});
        rejects("truncated-length", DanpungNav.STATE_KIND, new byte[] {10, 5, 1});
        rejects("truncated-varint", DanpungNav.STATE_KIND, new byte[] {(byte) 128});
        byte[] overflow = new byte[11]; Arrays.fill(overflow, (byte) 128);
        rejects("overflow-varint", DanpungNav.STATE_KIND, overflow);
        byte[] overflow64 = new byte[10]; Arrays.fill(overflow64, (byte) 255); overflow64[9] = 2;
        rejects("overflow-tenth-varint-byte", DanpungNav.STATE_KIND, overflow64);
        rejects("unsupported-group-wire", DanpungNav.STATE_KIND, new byte[] {11, 12});
        rejects("unsupported-wire-seven", DanpungNav.STATE_KIND, new byte[] {15});
        rejects("wrong-root-wire", DanpungNav.STATE_KIND, new Wire().integer(1, 8).bytes());
        rejects("wrong-step-maneuver-wire", DanpungNav.STATE_KIND, state(new Wire().integer(1, 8).bytes()));
        rejects("duplicate-maneuver", DanpungNav.STATE_KIND, state(new Wire()
                .message(1, new Wire().integer(1, 8).bytes()).message(1, new Wire().integer(1, 7).bytes()).bytes()));
        rejects("duplicate-maneuver-scalar", DanpungNav.STATE_KIND, state(new Wire()
                .message(1, new Wire().integer(1, 8).integer(1, 8).bytes()).bytes()));
        rejects("nonboolean-recommendation", DanpungNav.STATE_KIND, state(step(8, "bad-bool",
                lane(new Wire().integer(1, 5).integer(2, 2).bytes()))));
        rejects("duplicate-recommendation", DanpungNav.STATE_KIND, state(step(8, "duplicate-bool",
                lane(new Wire().integer(1, 5).integer(2, 0).integer(2, 1).bytes()))));
        rejects("negative-enum", DanpungNav.STATE_KIND, state(step(-1, "bad-type")));
        rejects("invalid-utf8", DanpungNav.STATE_KIND, state(new Wire()
                .message(2, new Wire().message(1, new byte[] {(byte) 0xc3, 0x28}).bytes()).bytes()));
        rejects("unknown-only-state-not-recognized", DanpungNav.STATE_KIND, new Wire().integer(99, 1).bytes());
        rejects("empty-position-not-recognized", DanpungNav.POSITION_KIND, new byte[0]);
        rejects("unknown-only-position-not-recognized", DanpungNav.POSITION_KIND, new Wire().integer(99, 1).bytes());
        rejects("duplicate-current-estimate", DanpungNav.POSITION_KIND, new Wire()
                .message(1, new Wire().message(1, distance(54)).bytes())
                .message(1, new Wire().message(1, distance(1500)).bytes()).bytes());
        rejects("negative-distance-below-unknown", DanpungNav.POSITION_KIND, posDistance(new Wire().integer(1, -2).bytes()));
        rejects("negative-time-below-unknown", DanpungNav.POSITION_KIND,
                new Wire().message(1, new Wire().integer(2, -2).bytes()).bytes());
        // AOSP's Step.distance=1, maneuver=2 is NOT native AA Step.maneuver=1, instruction=2.
        rejects("aosp-schema-not-guessed", DanpungNav.STATE_KIND, state(new Wire()
                .message(1, new Wire().integer(1, 54).bytes())
                .message(2, new Wire().integer(1, 7).bytes()).bytes()));

        Object r = reset();
        byte[] original = state(step(8, "unknown-fields"));
        byte[] future = new Wire().raw(original).integer(99, 1234).fixed(100, 1, 8)
                .fixed(101, 5, 4).message(102, new byte[] {1, 2, 3, 4}).bytes();
        eq("bounded-unknown-fields-skipped", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, future));
        eq("known-fields-survive-unknown-fields", 8, snapshot(r).type(0));
        byte[] validUtf = state(step(7, "시험-방향"));
        eq("valid-utf8-accepted", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, validUtf));
        eq("valid-utf8-preserved", "시험-방향", snapshot(r).label(0,-1));
        byte[] signedUnknown = state(new Wire().message(1,
                new Wire().integer(1, 35).integer(2, -1).integer(3, -1).bytes()).bytes());
        eq("signed-optional-unknown-values", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, signedUnknown));
        eq("unknown-exit-kept", -1, snapshot(r).detail(0,3));
    }

    private static void bounds() {
        Wire w = new Wire();
        for (int i = 0; i < DanpungNav.MAX_STEPS + 1; i++) w.message(1, new byte[0]);
        rejects("too-many-steps-not-truncated", DanpungNav.STATE_KIND, w.bytes());
        Object r = reset();
        w = new Wire();
        for (int i = 0; i < DanpungNav.MAX_STEPS; i++) w.message(1, new Wire().message(1, new Wire().integer(1, 8).bytes()).bytes());
        eq("exact-max-steps-accepted", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, w.bytes()));
        eq("exact-max-steps-kept", DanpungNav.MAX_STEPS, snapshot(r).stepCount);
        
        w = new Wire().message(1, new Wire().integer(1, 7).bytes());
        for (int i = 0; i < DanpungNav.MAX_LANES + 1; i++) w.message(3, lane(direction(1, false)));
        r = reset();
        eq("too-many-lanes-keeps-state", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, state(w.bytes())));
        check("too-many-lanes-not-truncated", snapshot(r).detail(0,6)<0
                && snapshot(r).laneCount(0) == 0 && snapshot(r).type(0) == 7
                && snapshot(r).laneIndex() == 0 && DanpungNavBridge.frame(snapshot(r),0) == null);
        w = new Wire();
        for (int i = 0; i < DanpungNav.MAX_DIRECTIONS + 1; i++) w.message(1, direction(1, false));
        r = reset();
        eq("too-many-directions-keeps-state", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND,
                state(step(8, "many-directions", w.bytes()))));
        check("too-many-directions-not-truncated", snapshot(r).detail(0,6)<0
                && snapshot(r).laneCount(0) == 0 && snapshot(r).type(0) == 8
                && DanpungNavBridge.frame(snapshot(r),0) == null);
        w = new Wire();
        for (int i = 0; i < DanpungNav.MAX_LANES; i++) w.message(3, lane(direction(1, false)));
        r = reset();
        eq("exact-max-lanes-accepted", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, state(w.bytes())));
        check("exact-max-lanes-kept", snapshot(r).laneCount(0) == DanpungNav.MAX_LANES
                && snapshot(r).detail(0,6)>=0);
        Wire bad = new Wire();
        for (int i = 0; i < DanpungNav.MAX_LANES; i++) bad.message(3, lane(direction(1, false)));
        bad.integer(3, 1);
        rejects("overflow-lane-wire-type-still-checked", DanpungNav.STATE_KIND, state(bad.bytes()));
        w = new Wire();
        for (int i = 0; i < DanpungNav.MAX_DESTINATIONS + 1; i++) w.message(2, new byte[0]);
        rejects("too-many-destinations-not-truncated", DanpungNav.STATE_KIND, w.bytes());
        w = new Wire();
        for (int i = 0; i < DanpungNav.MAX_ROAD_NAMES + 1; i++) w.text(1, "road");
        rejects("too-many-road-segments", DanpungNav.STATE_KIND, state(new Wire().message(4, w.bytes()).bytes()));
        byte[] longString = new byte[DanpungNav.MAX_STRING_BYTES + 1]; Arrays.fill(longString, (byte) 'a');
        rejects("oversize-string-not-truncated", DanpungNav.STATE_KIND,
                state(new Wire().message(2, new Wire().message(1, longString).bytes()).bytes()));
        r = reset();
        byte[] minimal = state(new Wire().message(1, new Wire().integer(1, 8).bytes()).bytes());
        int padding = DanpungNav.MAX_BYTES - minimal.length - 3;
        byte[] exact = new Wire().raw(minimal).message(15, new byte[padding]).bytes();
        eq("fixture-exact-byte-limit", DanpungNav.MAX_BYTES, exact.length);
        eq("exact-byte-limit-complete-frame", DanpungNav.STATE, deliver(r, DanpungNav.STATE_KIND, exact));
        eq("exact-byte-limit-keeps-known-step", 8, snapshot(r).type(0));
    }
}
