package kr.danpung.clupat2;

import android.content.Context;
import kr.danpung.usbexisting.WirelessPolicy;
import android.os.IBinder;

import com.hkmc.cluster.NavigationCluster;

import java.io.File;
import java.io.PrintStream;

public final class Main {
    static final String CLUSTER_SERVICE = "com.hkmc.micom.cluster";
    private static int interval(int which) {
        int ms=WirelessPolicy.decide(702,which,0,0,0,0,0);
        if(ms<=0)throw new IllegalStateException("pattern timing");
        return ms;
    }

    static final int LANE = 1;
    static final int TBT = 2;
    static final int CLUNEW = 3;
    static final int CLUNEW_OR_14 = 4;
    static final int REMAIN = 5;
    static final int SUB2C = 6;
    static final int TRAP = 7;

    static final class Call {
        final int kind;
        final byte[] lane;
        final int[] ints;
        final float direction;
        final float distance;

        Call(int kind, byte[] lane, int[] ints, float direction, float distance) {
            this.kind = kind;
            this.lane = lane;
            this.ints = ints;
            this.direction = direction;
            this.distance = distance;
        }
    }

    static final class Stats {
        int calls;
        int ok;
        int fail;
        int sends;
        Gate refused;
    }

    private Main() {
    }

    public static void main(String[] args) {
        int rc;
        try {
            rc = run(args, System.out);
        } catch (Throwable t) {
            System.out.println("FAIL internal " + t.getClass().getName());
            rc = 3;
        }
        System.out.flush();
        System.exit(rc);
    }

    static long now() {
        return System.nanoTime() / 1000000L;
    }

    static void sleep(long ms) {
        if (ms > 0) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static int pid() {
        try { return Integer.parseInt(new File("/proc/self").getCanonicalFile().getName()); }
        catch (Throwable t) { return 0; }
    }

    static int run(String[] args, PrintStream out) {
        java.nio.ByteBuffer request = WirelessPolicy.fields(705, 0, 0, 0, args);
        int verb = request == null ? 0 : request.getInt();
        if (verb == 1) {
            out.print(Cases.listText());
            return 0;
        }
        int key = request == null ? 0 : request.getInt();
        int step = request == null ? 0 : request.getInt();
        Call[] calls = verb == 3 ? Cases.step((char)key, step) : null;
        if (verb == 3 && calls == null) verb = 5;
        Stats s = new Stats();
        long elapsed = 0;
        if (verb == 2 || verb == 3) {
            Gate gate = Gate.read();
            if (verb == 2 || gate.reason() != Gate.OK) s.refused = gate;
        }
        if (s.refused == null && (verb == 3 || verb == 4)) {
            IBinder binder = binder();
            NavigationCluster nc = create();
            if (nc == null) s.fail++;
            else {
                long start = now();
                if (verb == 3) play(nc, calls, interval(0), s);
                else clear(nc, s, key);
                if (s.refused == null) confirm(binder, s);
                elapsed = now() - start;
            }
        }
        Gate g = s.refused;
        int[] record = java.util.Arrays.copyOf(new int[] {g == null ? 0 : 1,
                g == null ? 0 : g.gear, g == null ? 0 : g.gpm, g == null ? 0 : g.dipo,
                g == null ? 0 : g.cps, s.calls, s.ok, s.fail, s.sends}, 192);
        int response = (int)WirelessPolicy.evaluate(921, verb, key, step, record, pid(), elapsed);
        if (response <= 0 || (response >>> 3) > record.length) return 3;
        out.println(new String(record, 0, response >>> 3));
        return response & 7;
    }

    static NavigationCluster create() {
        try {
            return new NavigationCluster((Context) null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** ServiceManager is outside the SDK, so by reflection as in Gate. Null when the lookup gives nothing. */
    static IBinder binder() {
        try {
            return (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, CLUSTER_SERVICE);
        } catch (Throwable t) {
            return null;
        }
    }

    /** The binder held since before the sends, not a new lookup: a restarted service must not hide the one that died. */
    static void confirm(IBinder binder, Stats s) {
        s.calls++;
        try {
            if (binder != null && binder.pingBinder()) {
                s.ok++;
                return;
            }
        } catch (Throwable t) {
            // counted below
        }
        s.fail++;
    }

    /** Each native refresh instruction requires a new Binder snapshot. */
    static void play(NavigationCluster nc, Call[] calls, int hold, Stats s) {
        long end = now() + hold;
        for (;;) {
            // Service discovery and individual Binder calls can block. Re-read
            // the vehicle state even on the first call of the first batch.
            for (Call call : calls) {
                if (Thread.currentThread().isInterrupted()) { s.fail++; return; }
                Gate gate = Gate.read();
                if (gate.reason() != Gate.OK) { s.refused = gate; return; }
                send(nc, call, s);
            }
            s.sends++;
            long last = now();
            for (;;) {
                long t = now();
                int wait = WirelessPolicy.decide(701, 0, 0, 0, 0, end - t, t - last);
                if (wait == 0) return;
                if (wait == -2) break;
                if (wait < 0 || Thread.currentThread().isInterrupted()) { s.fail++; return; }
                sleep(wait);
            }
        }
    }

    /** The 22 fields in NaviTbtTrapInfo order (the case l record). */
    static NavigationCluster.NaviTbtTrapInfo trapRecord(int[] v) {
        NavigationCluster.NaviTbtTrapInfo t = new NavigationCluster.NaviTbtTrapInfo();
        t.fixedSpeed = v[0];
        t.mobileSpeed = v[1];
        t.overSpeedAlarm = v[2];
        t.redlineSpeed = v[3];
        t.nonSpeed = v[4];
        t.warningZone = v[5];
        t.curveWarning = v[6];
        t.mergeWarning = v[7];
        t.tollGateCurrency = v[8];
        t.tollGate = v[9];
        t.displayTG = v[10];
        t.barGraphLevel = v[11];
        t.speedLimit = v[12];
        t.busSpeed = v[13];
        t.speedLimitType = v[14];
        t.speedLimitUnit = v[15];
        t.speedInfoType = v[16];
        t.warningZone2 = v[17];
        t.warningZone3 = v[18];
        t.warningZone4 = v[19];
        t.displayCountry = v[20];
        t.cameraSafetyAlert = v[21];
        return t;
    }

    static void clear(NavigationCluster nc, Stats s, int mask) {
        Call[] calls = Cases.clearSequence(mask);
        for (int i = 0; i < calls.length; i++) {
            send(nc, calls[i], s);
        }
        sleep(interval(1));
        send(nc, calls[0], s);
    }

    static void send(NavigationCluster nc, Call c, Stats s) {
        s.calls++;
        try {
            int[] v = c.ints;
            switch (c.kind) {
                case LANE:
                    nc.updateLaneInfo(c.lane.clone());
                    break;
                case TBT:
                    nc.updateTBTInfo(v[0], v[1], c.direction, c.distance, v[2], v[3], v[4], v[5], v[6]);
                    break;
                case CLUNEW:
                    nc.updateCluDataNew_14(v[0], v[1], v[2], v[3], v[4]);
                    break;
                case CLUNEW_OR_14:
                    try {
                        nc.updateCluDataNew_14(v[0], v[1], v[2], v[3], v[4]);
                    } catch (NoSuchMethodError e) {
                        nc.updateCluData_14(v[0], v[1], v[2]);
                    }
                    break;
                case REMAIN:
                    nc.updateRemainDis(v[0], v[1], v[2], v[3]);
                    break;
                case SUB2C:
                    nc.updateTBTSubInfo2C(v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8]);
                    break;
                case TRAP:
                    nc.updateTBTTrapInfoNew(trapRecord(v));
                    break;
                default:
                    throw new IllegalArgumentException("kind " + c.kind);
            }
            s.ok++;
        } catch (Throwable t) {
            s.fail++;
        }
        sleep(interval(2));
    }
}
