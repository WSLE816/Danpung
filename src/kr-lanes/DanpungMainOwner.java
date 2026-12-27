package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

import android.content.Context;
import android.content.Intent;
import android.os.Process;
import android.os.SystemClock;
import android.os.SystemProperties;

/**
 * Receipt for an actual successful shared main-TBT write. It is independent of
 * lane counts and guidance heartbeats. A newer peer receipt vetoes stale cleanup;
 * that veto remains local even if the property later becomes unavailable.
 */
public final class DanpungMainOwner {
    public static final int AA = 1;
    public static final int CP = 2;
    static final String KEY = "sys.danpung.main";
    static final String ARRIVAL = "sys.danpung.arrive";
    private static String cpArrival;
    private static long serial;
    // Keep the six-field receipt. Consecutive CP writes use the low 32 bits within one ownership interval.
    private static final long CP_WRITES = 0xffffffffL;
    private static final String[] OWN = new String[3];
    private static final long[] WRITTEN = new long[3];
    private static final String[] BEFORE = new String[3];
    private static final boolean[] UNPUBLISHED = new boolean[3];
    private static final boolean[] RETIRED = new boolean[3];

    private DanpungMainOwner() { }

    /** Call only after updateTBTInfo returned successfully, never on formatting. */
    public static synchronized void sent(int role) {
        if (role == CP && !ownsActive(CP)) newCpSession();
        write(role, 1);
    }

    /** A session or receiver can change without a successful main clear. Only the next write publishes it. */
    static synchronized void newCpSession() {
        serial |= CP_WRITES;
    }

    /** Call only after an authorized main clear returned successfully. */
    public static synchronized void cleared(int role) {
        write(role, 0);
    }

    private static void write(int role, int active) {
        if (role != AA && role != CP) return;
        try {
            long now = SystemClock.elapsedRealtime();
            int pid = Process.myPid();
            if (now < 0 || pid <= 0) return;
            serial = serial == Long.MAX_VALUE ? 1 : serial + 1;
            String token = "1;" + role + ";" + pid + ";" + serial + ";" + now + ";" + active;
            // Six bounded decimal fields fit Android's 91-byte property value.
            if (token.length() > 90) return;
            OWN[role] = token;
            WRITTEN[role] = now;
            RETIRED[role] = false;
            UNPUBLISHED[role] = true;
            BEFORE[role] = SystemProperties.get(KEY, "");
            SystemProperties.set(KEY, token);
            UNPUBLISHED[role] = !token.equals(SystemProperties.get(KEY, ""));
        } catch (Throwable ignored) { }
    }

    private static final int ACTIVE = 0, ARRIVAL_OWNER = 2, PEER = 3, CLEAR_VETO = 4,
            FOCUS = 7, WRITER = 8;
    private static final int RECEIPT = 51, CONTINUES = 52, FINISH = 53, PUBLISH = 54;

    // The system service and string identities stay on this side. Rust
    // returns PID, decimal width, serial, timestamp, writer end and role.
    private static int[] query(int mode, int role, int flags, String token, long now) {
        int[] data = DLanesBridge.property(token, 8);
        if (data == null) return null;
        data[0] = mode;
        data[1] = role;
        data[2] = flags;
        return DLanesBridge.guidance(RECEIPT, data, now, 0) == 1 ? data : null;
    }

    private static int flags(int role, String token) {
        return (RETIRED[role] ? 1 : 0) | (UNPUBLISHED[role] ? 2 : 0)
                | (token.equals(OWN[role]) ? 4 : 0) | (token.equals(BEFORE[role]) ? 8 : 0);
    }

    /** Veto only. The caller tracks its own successful main write. */
    public static synchronized boolean canClear(int role) {
        if (role != AA && role != CP) return false;
        try {
            String token = SystemProperties.get(KEY, "");
            int[] data = DLanesBridge.property(token, 8);
            if (data == null) return !RETIRED[role];
            data[0] = CLEAR_VETO;
            data[1] = role;
            data[2] = flags(role, token);
            int decision = DLanesBridge.guidance(RECEIPT, data, SystemClock.elapsedRealtime(), 0);
            if (decision == 2) RETIRED[role] = true;
            return decision == 1;
        } catch (Throwable ignored) { return !RETIRED[role]; }
    }

    // Only local Binder writes manufacture OWN. Verify their write/readback
    // identity without parsing a peer token or coupling GPM to Navi's lifetime.
    private static String owned(int role, String suffix) {
        if (role != AA && role != CP || RETIRED[role] || UNPUBLISHED[role]) return null;
        try {
            String token = OWN[role];
            return token != null && token.endsWith(suffix) && token.equals(SystemProperties.get(KEY, ""))
                    && SystemClock.elapsedRealtime() >= WRITTEN[role] ? token : null;
        } catch (Throwable ignored) { return null; }
    }

    static synchronized boolean ownsActive(int role) { return owned(role, ";1") != null; }
    static synchronized String activeToken(int role) { return owned(role, ";1"); }
    static synchronized boolean ownsClear(int role) { return owned(role, ";0") != null; }
    static synchronized String clearedToken(int role) { return owned(role, ";0"); }

    static String peer(int role) {
        try {
            String token = SystemProperties.get(KEY, "");
            return query(PEER, role, 0, token, SystemClock.elapsedRealtime()) != null ? token : "";
        } catch (Throwable ignored) { return ""; }
    }

    static boolean continuedCp(String before, String after) {
        long now = SystemClock.elapsedRealtime();
        int[] a = query(ACTIVE, CP, 0, before, now), b = query(ACTIVE, CP, 0, after, now);
        if (a == null || b == null) return false;
        int[] pair = new int[12];
        System.arraycopy(a, 0, pair, 0, 6);
        System.arraycopy(b, 0, pair, 6, 6);
        return DLanesBridge.guidance(CONTINUES, pair, now, 0) == 1;
    }

    private static int[] current(int mode, int role, String token, long now) {
        try {
            return token != null && token.equals(SystemProperties.get(KEY, "")) ? query(mode, role, 0, token, now) : null;
        } catch (Throwable ignored) { return null; }
    }

    static boolean current(int role, String token, long now) { return currentReceipt(role, token, now) != null; }
    static int[] currentReceipt(int role, String token, long now) { return current(ACTIVE, role, token, now); }
    static boolean arrivalOwner(int role, String token, long now) { return current(ARRIVAL_OWNER, role, token, now) != null; }

    static String writer(long now) {
        try {
            String token = SystemProperties.get(KEY, "");
            int[] fields = current(WRITER, 0, token, now);
            return fields == null ? null : token.substring(0, fields[6]);
        } catch (Throwable ignored) { return null; }
    }

    static boolean aaFinishing() {
        try {
            String key = SystemProperties.get(ARRIVAL, "");
            int[] data = DLanesBridge.property(key, 0);
            if (data == null || data.length == 0) return false;
            int start = DLanesBridge.guidance(FINISH, data, SystemClock.elapsedRealtime(), DanpungMapTheme.generation());
            return start > 0 && key.substring(start).equals(SystemProperties.get(KEY, ""));
        } catch (Throwable unavailable) { return false; }
    }

    static boolean arrivalFocus(int role, long now) {
        if (role == AA && aaFinishing()) return true;
        return current(FOCUS, role, SystemProperties.get(ARRIVAL, ""), now) != null;
    }

    static void cancelArrival(String token) {
        try {
            if (token != null && token.equals(SystemProperties.get(ARRIVAL, "")))
                SystemProperties.set(ARRIVAL, "");
        } catch (Throwable ignored) { }
    }

    static boolean publishArrival(int role, int cycle, int meters, int display, int symbol,
                                  int speed, String token) {
        try {
            long now = SystemClock.elapsedRealtime();
            int[] values = {DanpungMapTheme.generation(), cycle, meters, display, symbol};
            if (DLanesBridge.guidance(PUBLISH, values, now, 0) != 1
                    || !"1".equals(SystemProperties.get("persist.danpung.arrival", ""))
                    || !arrivalOwner(role, token, now)) return false;
            Context app = DanpungTrapBar.application();
            if (app == null) return false;
            SystemProperties.set(ARRIVAL, token);
            if (!token.equals(SystemProperties.get(ARRIVAL, ""))) return false;
            app.sendBroadcast(new Intent(DanpungStockArrival.ACTION).setPackage(DanpungTrapBar.NAVI)
                    .addFlags(DanpungTrapBar.FLAG_RECEIVER_REGISTERED_ONLY)
                    .putExtra("v", 3).putExtra("role", role).putExtra("gen", cycle).putExtra("at", now)
                    .putExtra("meters", meters).putExtra("display", display)
                    .putExtra("symbol", symbol).putExtra("kmh", speed).putExtra("receipt", token));
            return true;
        } catch (Throwable unavailable) { cancelArrival(token); return false; }
    }

    // Serialized with CP's actual write and retirement on the route queue.
    static boolean publishCp(int meters, int display, int symbol, String receipt) {
        if (receipt == null || !receipt.equals(clearedToken(CP))) return false;
        int gen = DanpungMapTheme.generation();
        if (!publishArrival(CP, gen, meters, display, symbol,
                DanpungStandard.speedNow(SystemClock.elapsedRealtime()), receipt)) return false;
        cpArrival = receipt;
        return true;
    }

    static void cancelCp() {
        cancelArrival(cpArrival);
        cpArrival = null;
    }

    static synchronized void resetForTest() {
        serial = 0;
        cpArrival = null;
        for (int role = AA; role <= CP; role++) {
            OWN[role] = null; BEFORE[role] = null; WRITTEN[role] = 0;
            RETIRED[role] = false; UNPUBLISHED[role] = false;
        }
    }
}
