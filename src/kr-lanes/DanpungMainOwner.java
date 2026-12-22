package kr.danpung;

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
    private static int z0;
    private static final String[] OWN = new String[3];
    private static final String[] BEFORE = new String[3];
    private static final boolean[] UNPUBLISHED = new boolean[3];
    private static final boolean[] RETIRED = new boolean[3];
    // Only the decoded numeric token is reusable. The property and time are checked on every call.
    private static volatile Receipt decoded;

    private DanpungMainOwner() { }

    /** Call only after updateTBTInfo returned successfully, never on formatting. */
    public static synchronized void sent(int role) {
        write(role, 1);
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
            RETIRED[role] = false;
            UNPUBLISHED[role] = true;
            BEFORE[role] = SystemProperties.get(KEY, "");
            SystemProperties.set(KEY, token);
            UNPUBLISHED[role] = !token.equals(SystemProperties.get(KEY, ""));
        } catch (Throwable ignored) { }
    }

    /**
     * This is an additional veto, not proof that the caller owns a display slot.
     * The caller must separately remember its own successful main/trip write.
     * Unknown/denied/malformed properties preserve the established fail-open
     * behavior unless a well-formed newer peer already retired this local owner.
     */
    public static synchronized boolean canClear(int role) {
        if (role != AA && role != CP) return false;
        if (RETIRED[role]) return false;
        try {
            String token = SystemProperties.get(KEY, "");
            Receipt receipt = parse(token, SystemClock.elapsedRealtime());
            if (receipt == null) return true;
            if (token.equals(OWN[role])) return true;
            // A denied set must not make an unchanged, already-observed older
            // receipt look like an intervening peer write. A different valid
            // token still vetoes cleanup, including one written in the same ms.
            if (UNPUBLISHED[role] && token.equals(BEFORE[role])) return true;
            // The single property names the last observed actual writer, including
            // a successful clear. Equal clocks do not make different writes equal.
            RETIRED[role] = true;
            return false;
        } catch (Throwable ignored) { return !RETIRED[role]; }
    }

    /** A delayed clear requires positive evidence of our last active write. */
    static synchronized boolean ownsActive(int role) {
        if ((role != AA && role != CP) || RETIRED[role] || UNPUBLISHED[role]) return false;
        try {
            String token = OWN[role];
            return token != null && token.endsWith(";1") && token.equals(SystemProperties.get(KEY, ""))
                    && parse(token, SystemClock.elapsedRealtime()) != null;
        } catch (Throwable ignored) { return false; }
    }

    static synchronized String activeToken(int role) {
        return ownsActive(role) ? OWN[role] : null;
    }

    /** Peer processes can verify a receipt without claiming the writer's local ownership. */
    static boolean current(int role, String token, long now) {
        return currentReceipt(role, token, now) != null;
    }

    static Receipt currentReceipt(int role, String token, long now) {
        try {
            if (token == null || !token.equals(SystemProperties.get(KEY, ""))) return null;
            Receipt receipt = parse(token, now);
            return receipt != null && receipt.role == role && receipt.active ? receipt : null;
        } catch (Throwable ignored) { return null; }
    }

    /** A distance-only HUD write may follow our own successful main clear.
     * It cannot establish main ownership or override a newer peer. */
    static synchronized boolean ownsClear(int role) {
        if ((role != AA && role != CP) || RETIRED[role] || UNPUBLISHED[role]) return false;
        try {
            String token = OWN[role];
            return token != null && token.endsWith(";0") && token.equals(SystemProperties.get(KEY, ""))
                    && parse(token, SystemClock.elapsedRealtime()) != null;
        } catch (Throwable ignored) { return false; }
    }

    static synchronized String clearedToken(int role) {
        return ownsClear(role) ? OWN[role] : null;
    }

    // AA hands over with its successful main receipt. DiPO clears its own
    // main first, so only its specific successful clear can authorize Navi.
    static boolean arrivalOwner(int role, String token, long now) {
        if (role == AA) return current(AA, token, now);
        if (role != CP || token == null) return false;
        try {
            Receipt receipt = parse(token, now);
            return receipt != null && receipt.role == CP && !receipt.active
                    && token.equals(SystemProperties.get(KEY, ""));
        } catch (Throwable ignored) { return false; }
    }

    /** GPM retained the main, trip and HUD. Only block an idle compass, never a new route. */
    static boolean aaFinishing() {
        try {
            String key = SystemProperties.get(ARRIVAL, "");
            if (!key.startsWith("H")) return false;
            int a = key.indexOf(';'), b = key.indexOf(';', a + 1);
            if (a <= 1 || b <= a + 1) return false;
            int gen = Integer.parseInt(key.substring(1, a));
            long began = Long.parseLong(key.substring(a + 1, b)), now = SystemClock.elapsedRealtime();
            return gen >= 0 && gen == DanpungMapTheme.generation() && began >= 0 && now >= began
                    && now - began <= DanpungApproach.LIMIT_MS + DanpungApproach.SHOW_MS + 500L
                    && current(AA, key.substring(b + 1), now);
        } catch (Throwable unavailable) { return false; }
    }

    static boolean arrivalFocus(int role, long now) {
        if (role == AA && aaFinishing()) return true;
        String token = SystemProperties.get(ARRIVAL, "");
        Receipt owner = parse(token, now);
        return owner != null && owner.role == role && arrivalOwner(role, token, now)
                && now - owner.stamp <= DanpungApproach.LIMIT_MS + DanpungApproach.SHOW_MS + 500L;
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
            if (display < 0 || display > meters || meters > 60 || symbol < 112 || symbol > 114
                    || cycle < 0 || cycle != DanpungMapTheme.generation()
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

    static final class Receipt {
        final String token;
        final int role, pidStart, pidEnd;
        final long serial, stamp;
        final boolean active;

        Receipt(String token, int role, int pidStart, int pidEnd, long serial, long stamp, boolean active) {
            this.token = token;
            this.role = role;
            this.pidStart = pidStart;
            this.pidEnd = pidEnd;
            this.serial = serial;
            this.stamp = stamp;
            this.active = active;
        }

        boolean sameWriter(String pid) {
            return pid.length() == pidEnd - pidStart && token.regionMatches(pidStart, pid, 0, pid.length());
        }
    }

    // Same unsigned decimal grammar as the writer. No substring arrays or division in Dalvik.
    private static long decimal(String token, int start, int end) {
        if (end <= start || end - start > 19) return -1;
        long value = 0;
        for (int p = start; p < end; p++) {
            int digit = token.charAt(p) - '0';
            if (digit < 0 || digit > 9 || value > 922337203685477580L
                    || value == 922337203685477580L && digit > 7) return -1;
            value = value * 10 + digit;
        }
        return value;
    }

    private static Receipt parse(String token, long now) {
        if (token == null || token.length() == 0 || token.length() > 90 || now < 0) return null;
        Receipt last = decoded;
        if (last != null && token.equals(last.token)) return last.stamp <= now ? last : null;
        int versionEnd = token.indexOf(';');
        int roleEnd = token.indexOf(';', versionEnd + 1);
        int pidEnd = token.indexOf(';', roleEnd + 1);
        int serialEnd = token.indexOf(';', pidEnd + 1);
        int stampEnd = token.indexOf(';', serialEnd + 1);
        if (versionEnd < 1 || roleEnd < 0 || pidEnd < 0 || serialEnd < 0 || stampEnd < 0) return null;
        if (decimal(token, 0, versionEnd) != 1) return null;
        long role = decimal(token, versionEnd + 1, roleEnd);
        long pid = decimal(token, roleEnd + 1, pidEnd);
        long serial = decimal(token, pidEnd + 1, serialEnd);
        long stamp = decimal(token, serialEnd + 1, stampEnd);
        long active = decimal(token, stampEnd + 1, token.length());
        if ((role != AA && role != CP) || pid <= 0 || pid > ((z0 - 1) >>> 1) || serial <= 0
                || stamp < 0 || stamp > now || active < 0 || active > 1) return null;
        Receipt result = new Receipt(token, (int) role, roleEnd + 1, pidEnd, serial, stamp, active == 1);
        decoded = result;
        return result;
    }

    static synchronized void resetForTest() {
        serial = 0;
        decoded = null;
        cpArrival = null;
        for (int role = AA; role <= CP; role++) {
            OWN[role] = null; BEFORE[role] = null;
            RETIRED[role] = false; UNPUBLISHED[role] = false;
        }
    }
}
