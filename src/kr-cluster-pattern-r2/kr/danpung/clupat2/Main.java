package kr.danpung.clupat2;

import android.content.Context;
import android.os.IBinder;

import com.hkmc.cluster.NavigationCluster;

import java.io.File;
import java.io.PrintStream;

public final class Main {
    static final String CLUSTER_SERVICE = "com.hkmc.micom.cluster";
    static final int REFRESH_MS = 2500;
    /** The service merges same-type calls closer than 10 ms. */
    static final int GAP_MS = 25;
    /** Host tests shorten these two. */
    static int stepMs = 3000;
    static int clearSettleMs = 1000;

    static final int LANE = 1;
    static final int TBT = 2;
    static final int CLUNEW = 3;
    static final int CLUNEW_OR_14 = 4;
    static final int REMAIN = 5;
    static final int SUB2C = 6;
    static final int TRAP = 7;

    static final int T_LANE = 1;
    static final int T_TBT = 2;
    static final int T_CLU = 4;
    static final int T_REM = 8;
    static final int T_SUB = 16;
    static final int T_TRAP = 32;
    static final String[] TYPE_NAMES = {"lane", "tbt", "clunew", "remain", "sub", "trap"};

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

        String summary() {
            return "calls=" + calls + " ok=" + ok + " fail=" + fail;
        }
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

    static String pid() {
        try {
            return new File("/proc/self").getCanonicalFile().getName();
        } catch (Throwable t) {
            return "0";
        }
    }

    static int typeBit(int kind) {
        switch (kind) {
            case LANE: return T_LANE;
            case TBT: return T_TBT;
            case CLUNEW: case CLUNEW_OR_14: return T_CLU;
            case REMAIN: return T_REM;
            case SUB2C: return T_SUB;
            case TRAP: return T_TRAP;
            default: return 0;
        }
    }

    static int caseTypes(Call[][] steps) {
        int mask = 0;
        for (int i = 0; i < steps.length; i++) {
            for (int j = 0; j < steps[i].length; j++) {
                mask |= typeBit(steps[i][j].kind);
            }
        }
        return mask;
    }

    static String typeNames(int mask) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < TYPE_NAMES.length; i++) {
            if ((mask & (1 << i)) != 0) {
                b.append(b.length() == 0 ? "" : ",").append(TYPE_NAMES[i]);
            }
        }
        return b.toString();
    }

    /** csv of type names to a mask with lane set; -1 for an unknown or empty name. */
    static int parseTypes(String csv) {
        int mask = T_LANE;
        String[] parts = csv.split(",", -1);
        for (int i = 0; i < parts.length; i++) {
            int bit = 0;
            for (int j = 0; j < TYPE_NAMES.length; j++) {
                if (TYPE_NAMES[j].equals(parts[i])) {
                    bit = 1 << j;
                }
            }
            if (bit == 0) {
                return -1;
            }
            mask |= bit;
        }
        return mask;
    }

    static int run(String[] args, PrintStream out) {
        String verb = args.length > 0 ? args[0] : "";
        if ("list".equals(verb) && args.length == 1) {
            out.println("LIST " + Cases.ORDER.length());
            for (int i = 0; i < Cases.ORDER.length(); i++) {
                char c = Cases.ORDER.charAt(i);
                Call[][] steps = Cases.steps(c);
                out.println(c + " " + (c - 'a' + 1) + " " + steps.length + " " + typeNames(caseTypes(steps) | T_LANE));
            }
            return 0;
        }
        if ("gate".equals(verb) && args.length == 1) {
            Gate g = Gate.read();
            int reason = g.reason();
            out.println("GATE " + (reason == Gate.OK ? "ok" : "REFUSED") + " reason=" + reason + " " + g.values());
            return reason == Gate.OK ? 0 : 4;
        }
        if ("step".equals(verb) && args.length == 3) {
            return step(args[1], args[2], out);
        }
        if ("clear".equals(verb) && args.length == 2) {
            int mask = parseTypes(args[1]);
            if (mask < 0) {
                out.println("CLEAR FAIL bad-types");
                return 2;
            }
            IBinder binder = binder();
            NavigationCluster nc = create();
            if (nc == null) {
                out.println("CLEAR FAIL pid=" + pid() + " calls=0 ok=0 fail=1");
                return 1;
            }
            Stats s = new Stats();
            clear(nc, s, mask);
            confirm(binder, s);
            out.println("CLEAR " + (s.fail == 0 ? "ok" : "FAIL") + " pid=" + pid() + " " + s.summary());
            return s.fail == 0 ? 0 : 1;
        }
        out.println("FAIL usage: list | gate | step C I | clear TYPES");
        return 2;
    }

    static int step(String letter, String index, PrintStream out) {
        Call[][] steps = letter.length() == 1 ? Cases.steps(letter.charAt(0)) : null;
        int i = number(index);
        if (steps == null || i < 1 || i > steps.length) {
            out.println("STEP FAIL bad-arguments");
            return 2;
        }
        String head = "STEP " + letter + " " + i + " ";
        Gate g = Gate.read();
        int reason = g.reason();
        if (reason != Gate.OK) {
            out.println(head + "REFUSED reason=" + reason + " " + g.values());
            return 4;
        }
        IBinder binder = binder();
        NavigationCluster nc = create();
        if (nc == null) {
            out.println(head + "FAIL pid=" + pid() + " calls=0 ok=0 fail=1 sends=0 ms=0");
            return 1;
        }
        Stats s = new Stats();
        long start = now();
        play(nc, steps[i - 1], stepMs, s);
        confirm(binder, s);
        out.println(head + (s.fail == 0 ? "ok" : "FAIL") + " pid=" + pid() + " " + s.summary() + " sends=" + s.sends
                + " ms=" + (now() - start));
        return s.fail == 0 ? 0 : 1;
    }

    static int number(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return -1;
        }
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

    /** Sends the calls now, re-sends them every REFRESH_MS, returns after hold. */
    static void play(NavigationCluster nc, Call[] calls, int hold, Stats s) {
        long end = now() + hold;
        sendAll(nc, calls, s);
        long last = now();
        while (true) {
            long t = now();
            if (t >= end) {
                return;
            }
            if (t - last >= REFRESH_MS && end - t > 300) {
                sendAll(nc, calls, s);
                last = now();
                continue;
            }
            sleep(Math.max(1L, Math.min(end - t, last + REFRESH_MS - t)));
        }
    }

    static void sendAll(NavigationCluster nc, Call[] calls, Stats s) {
        for (int i = 0; i < calls.length; i++) {
            send(nc, calls[i], s);
        }
        s.sends++;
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
        sleep(clearSettleMs);
        send(nc, Cases.laneClear(), s);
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
        sleep(GAP_MS);
    }
}
