package kr.danpung;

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
    private static long serial;
    private static int z0;
    private static final String[] OWN = new String[3];
    private static final String[] BEFORE = new String[3];
    private static final boolean[] UNPUBLISHED = new boolean[3];
    private static final boolean[] RETIRED = new boolean[3];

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
            long[] receipt = parse(token, SystemClock.elapsedRealtime());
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

    private static long[] parse(String token, long now) {
        if (token == null || token.length() == 0 || token.length() > 90 || now < 0) return null;
        String[] words = token.split(";", -1);
        if (words.length != 6) return null;
        long[] values = new long[6];
        try {
            for (int i = 0; i < words.length; i++) {
                if (words[i].length() == 0 || words[i].length() > 19) return null;
                for (int j = 0; j < words[i].length(); j++) {
                    char ch = words[i].charAt(j);
                    if (ch < '0' || ch > '9') return null;
                }
                values[i] = Long.parseLong(words[i]);
            }
        } catch (Throwable ignored) { return null; }
        if (values[0] != 1 || (values[1] != AA && values[1] != CP)
                || values[2] <= 0 || values[2] > ((z0 - 1) >>> 1) || values[3] <= 0
                || values[4] > now || values[5] > 1) return null;
        return values;
    }

    static synchronized void resetForTest() {
        serial = 0;
        for (int role = AA; role <= CP; role++) {
            OWN[role] = null; BEFORE[role] = null;
            RETIRED[role] = false; UNPUBLISHED[role] = false;
        }
    }
}
