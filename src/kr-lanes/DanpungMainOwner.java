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
    private static boolean nextInterval;
    private static final String[] OWN = new String[3];
    private static final String[] BEFORE = new String[3];
    private static final boolean[] UNPUBLISHED = new boolean[3];
    private static final boolean[] RETIRED = new boolean[3];

    private static final ThreadLocal<int[]> WORK = new ThreadLocal<int[]>();

    private DanpungMainOwner() { }

    private static int[] buffer() {
        int[] row = WORK.get();
        return row != null ? row : new int[182];
    }

    // Admission may report a health change through Android properties. An
    // immediate callback needs a different row until this command returns.
    private static int call(int op, int[] row, long now, long aux) {
        WORK.set(null);
        try { return DLanesBridge.guidance(op, row, now, aux); }
        finally { WORK.set(row); }
    }

    /** Call only after updateTBTInfo returned successfully, never on formatting. */
    public static synchronized void sent(int role) {
        if (role == CP && !ownsActive(CP)) newCpSession();
        write(role, 1);
    }

    /** A session or receiver can change without a successful main clear. Only the next write publishes it. */
    static synchronized void newCpSession() {
        nextInterval = true;
    }

    /** Call only after an authorized main clear returned successfully. */
    public static synchronized void cleared(int role) {
        write(role, 0);
    }

    private static void write(int role, int active) {
        if (role != AA && role != CP) return;
        try {
            long now = SystemClock.elapsedRealtime();
            int[] row = buffer();
            row[0] = role;
            row[1] = Process.myPid();
            row[2] = active;
            row[3] = nextInterval ? 1 : 0;
            String token = DLanesBridge.packedText(row, 30, call(187, row, now, serial));
            if (token == null) {
                OWN[role] = null;
                return;
            }
            serial = ((long)row[0] << 32) | (row[1] & 0xffffffffL);
            nextInterval = false;
            OWN[role] = token;
            RETIRED[role] = false;
            UNPUBLISHED[role] = true;
            BEFORE[role] = SystemProperties.get(KEY, "");
            SystemProperties.set(KEY, token);
            // A nested write can finish first. Only acknowledge this exact attempt.
            if (token.equals(SystemProperties.get(KEY, "")) && token == OWN[role]) UNPUBLISHED[role] = false;
        } catch (Throwable ignored) { }
    }

    private static final int ACTIVE = 0, CLEARED = 1, ARRIVAL_OWNER = 2, PEER = 3, CLEAR_VETO = 4,
            FOCUS = 7, WRITER = 8, HELD = 9;
    private static final int RECEIPT = 51, CONTINUES = 52, FINISH = 53, PUBLISH = 54;

    // No caller may hold the returned scratch across another service call.
    private static int[] query(int mode, int role, int flags, String token, long now) {
        int[] row = buffer();
        row[0] = mode;
        row[1] = role;
        row[2] = flags;
        if (mode == HELD) {
            long stopped = DanpungStandard.stood;
            row[3] = (int)(stopped >>> 32);
            row[4] = (int)stopped;
        }
        int n = DLanesBridge.copyProperty(token, row, 8);
        int result = call(RECEIPT, row, now, n + 8);
        if (mode == CLEAR_VETO && result == 2) RETIRED[role] = true;
        return result == 1 ? row : null;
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
            return query(CLEAR_VETO, role, flags(role, token), token, SystemClock.elapsedRealtime()) != null;
        } catch (Throwable ignored) { return !RETIRED[role]; }
    }

    // Only local Binder writes manufacture OWN. Verify their write/readback
    // identity without parsing a peer token or coupling GPM to Navi's lifetime.
    private static String owned(int role, int kind) {
        if (role != AA && role != CP) return null;
        try {
            String token = OWN[role];
            if (token == null || !token.equals(SystemProperties.get(KEY, ""))) return null;
            return query(kind, role, flags(role, token), token, SystemClock.elapsedRealtime()) == null ? null : token;
        } catch (Throwable ignored) { return null; }
    }

    // Compare local writes by identity even when SystemProperties denied publication.
    static synchronized String aaWrite() { return OWN[AA]; }

    static synchronized boolean ownsActive(int role) { return owned(role, ACTIVE) != null; }
    static synchronized String activeToken(int role) { return owned(role, ACTIVE); }
    static synchronized boolean ownsClear(int role) { return owned(role, CLEARED) != null; }
    static synchronized String clearedToken(int role) { return owned(role, CLEARED); }

    static String peer(int role) {
        try {
            String token = SystemProperties.get(KEY, "");
            return query(PEER, role, 0, token, SystemClock.elapsedRealtime()) != null ? token : "";
        } catch (Throwable ignored) { return ""; }
    }

    // Borrowed until the next property operation. Only the two-phone
    // snapshot escapes the callback and takes its own copy in DanpungGuide.
    static int[] pair(int op, String first, String second, long now) {
        int[] row = buffer();
        int a = DLanesBridge.copyProperty(first, row, 0);
        int used = a + DLanesBridge.copyProperty(second, row, a);
        if (used == 0 || call(op, row, now, (used << 8) | a) != 1) return null;
        return row;
    }

    static boolean continuedCp(String before, String after) {
        return pair(CONTINUES, before, after, SystemClock.elapsedRealtime()) != null;
    }

    private static int[] current(int mode, int role, String token, long now) {
        try {
            return token != null && token.equals(SystemProperties.get(KEY, "")) ? query(mode, role, 0, token, now) : null;
        } catch (Throwable ignored) { return null; }
    }

    static boolean current(int role, String token, long now) { return current(ACTIVE, role, token, now) != null; }
    static boolean held(int role, String token, long now) { return current(HELD, role, token, now) != null; }
    static void sample(String token, long now, int[] data) {
        int[] owner = current(ACTIVE, AA, token, now);
        if (owner != null) System.arraycopy(owner, 0, data, 3, 6);
    }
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

    static boolean explicitArrival() {
        try { return "1".equals(SystemProperties.get("persist.danpung.arrival", "")); }
        catch (Throwable unavailable) { return false; }
    }

    private static boolean allowed(int[] values,int role,String token,long at) {
        values[0]=DanpungMapTheme.generation();
        values[5]=explicitArrival()?1:0;
        long now=SystemClock.elapsedRealtime();
        values[6]=arrivalOwner(role,token,now)?1:0;
        return DLanesBridge.guidance(PUBLISH,values,now,at)==1;
    }

    static boolean publishArrival(int role, int cycle, int meters, int display, int symbol,
                                  int speed, String token) {
        try {
            long now = SystemClock.elapsedRealtime();
            Context app=DanpungTrapBar.application();
            int[] values={0,cycle,meters,display,symbol,0,0};
            if(app==null||!allowed(values,role,token,now))return false;
            SystemProperties.set(ARRIVAL,token);
            if(!token.equals(SystemProperties.get(ARRIVAL,"")))return false;
            if(!allowed(values,role,token,now)){cancelArrival(token);return false;}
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
}
