package kr.danpung;

import android.os.SystemProperties;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

final class DanpungCcGuard {
    static final String FILE = "danpung-cc-guard";
    static final String PROP_GUARD = "sys.danpung.cc.guard";
    static final int LIMIT = 2;
    static final long SETTLE_MS = 20000L;
    /** results of begin(): go on, blocked, state not writable; plus CARRIED when the last session was found marked and counted now */
    static final int GO = 0, CARRIED = 1, BLOCKED = 2, UNWRITABLE = 4;
    /** results of stop(): nothing to say, or the count went back to 0 */
    static final int QUIET = 0, CLEARED = 3;
    /** why a session was counted, for the line */
    static final int WHY_ERROR = 2, WHY_MARK = 3;

    private final File file;
    private int count;
    private boolean mark, blocked;
    /** this session was counted once already */
    private boolean counted;
    /** the session ended: this object writes nothing more (the next session has its own) */
    private boolean closed;
    /** this session already settled its 20 s mark */
    private boolean settledDone;

    interface AtomicReplace { boolean move(File source, File destination) throws java.io.IOException; }
    // The Windows JVM fixture supplies an atomic replace with Android's rename semantics.
    static AtomicReplace hostReplace;

    private DanpungCcGuard(File path) {
        file = path;
    }

    /** Reads the state in dir. Null when there is no directory. A fresh boot or missing file is the empty state. */
    static DanpungCcGuard open(File dir) {
        if (dir == null) return null;
        DanpungCcGuard guard = new DanpungCcGuard(new File(dir, FILE));
        guard.read();
        return guard;
    }

    private static String propGet() {
        try {
            String v = SystemProperties.get(PROP_GUARD, "");
            return v == null ? "" : v;
        } catch (Throwable unavailable) {
            return "";
        }
    }

    private static void propSet(String value) {
        try {
            SystemProperties.set(PROP_GUARD, value);
        } catch (Throwable unavailable) {
            /* host or restricted process: file state still works within open() */
        }
    }

    private void read() {
        count = 0;
        mark = blocked = false;
        String bootProp = propGet();
        if (!"0".equals(bootProp) && !"1".equals(bootProp)) {
            // Fresh boot (tmpfs sys.* empty) or explicit property reset: never carry b=1 or m=1 from a prior boot.
            return;
        }
        FileInputStream in = null;
        try {
            if (!file.isFile()) {
                // Deleted by control.sh (set aa_climate / defaults): clear any in-boot block too.
                if ("1".equals(bootProp)) propSet("0");
                return;
            }
            if (file.length() > 64) return;
            byte[] raw = new byte[64];
            in = new FileInputStream(file);
            int n = in.read(raw);
            String[] part = new String(raw, 0, n < 0 ? 0 : n, "US-ASCII").trim().split(" ");
            if (part.length != 4 || !part[0].equals("v=1")) return;
            int c = number(part[1], "n="), m = number(part[2], "m="), b = number(part[3], "b=");
            if (c < 0 || c > 99 || m < 0 || m > 1 || b < 0 || b > 1) return;
            count = c;
            mark = m == 1;
            blocked = b == 1 || "1".equals(bootProp);
        } catch (Throwable unreadable) {
            count = 0;
            mark = blocked = false;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { /* nothing to do */ }
        }
    }

    private static int number(String text, String key) {
        if (!text.startsWith(key) || text.length() > key.length() + 2) return -1;
        return Integer.parseInt(text.substring(key.length()));
    }

    /** Writes the state through a second file and a rename, and syncs the per-boot sys property. */
    private boolean write() {
        File next = new File(file.getPath() + ".new");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(next);
            out.write(("v=1 n=" + count + " m=" + (mark ? 1 : 0) + " b=" + (blocked ? 1 : 0) + "\n").getBytes("US-ASCII"));
            out.getFD().sync();
            out.close();
            out = null;
            if (hostReplace == null ? next.renameTo(file) : hostReplace.move(next, file)) {
                propSet(blocked ? "1" : "0");
                return true;
            }
            next.delete();
            return false;
        } catch (Throwable failed) {
            try { if (out != null) out.close(); } catch (Throwable ignored) { /* nothing to do */ }
            try { next.delete(); } catch (Throwable ignored) { /* nothing to do */ }
            return false;
        }
    }

    synchronized int count() {
        return count;
    }

    synchronized boolean blocked() {
        return blocked;
    }

    /** aa_climate is off at a session start: forget everything. True when a count, a mark or a block was there. */
    synchronized boolean clear() {
        boolean had = count > 0 || mark || blocked || "1".equals(propGet());
        count = 0;
        mark = blocked = false;
        propSet("");
        try {
            file.delete();
            new File(file.getPath() + ".new").delete();
        } catch (Throwable ignored) { /* the next start tries again */ }
        return had;
    }

    /** A session is about to register the endpoint. The mark is on disk before GO (with or without CARRIED) is returned. */
    synchronized int begin() {
        boolean carried = mark && !blocked;
        if (carried) {
            count++;
            if (count >= LIMIT) blocked = true;
        }
        counted = false;
        settledDone = false;
        if (blocked) {
            boolean dirty = mark || !"1".equals(propGet());
            mark = false;
            if (dirty) write();
            propSet("1");
            return BLOCKED | (carried ? CARRIED : 0);
        }
        mark = true;
        if (!write()) {
            mark = false;
            return UNWRITABLE | (carried ? CARRIED : 0);
        }
        return carried ? CARRIED : GO;
    }

    private void failed() {
        counted = true;
        mark = false;
        count++;
        if (count >= LIMIT) blocked = true;
        write();
    }

    /** The endpoint was not registered after all, or the declaration could not be built: no mark, the count as it was. */
    synchronized void release() {
        mark = false;
        closed = true;
        write();
    }

    /** Replaced without stop(): close this instance in memory without overwriting the successor's file or property. */
    synchronized void abandon() {
        closed = true;
    }

    /** The declaration was handed over (now). Puts the mark back if the 20 s without a declaration had taken it. */
    synchronized void declared() {
        settledDone = false;
        if (closed || counted || mark) return;
        mark = true;
        write();
    }

    /** The unrecoverable-error callback, before the stop hook. declaredAt below 0: nothing was declared. True when counted. */
    synchronized boolean error(long now, long declaredAt) {
        if (closed || counted || declaredAt < 0 || now - declaredAt > SETTLE_MS) return false;
        failed();
        return true;
    }

    /** Normal GalReceiver.stop(): never counts as a failure, always clears m=0, and clears count if >= SETTLE_MS. */
    synchronized int stop(long now, long declaredAt) {
        if (closed) return QUIET;
        closed = true;
        if (counted) return QUIET;
        boolean longEnough = declaredAt >= 0 && now - declaredAt >= SETTLE_MS;
        boolean had = longEnough && count > 0;
        boolean dirty = mark || had;
        mark = false;
        if (longEnough) count = 0;
        if (dirty) write();
        return had ? CLEARED : QUIET;
    }

    /**
     * Checks whether the 20 s settle window since declaration (or since session start when undeclared) has elapsed,
     * and if so clears m=0 and resets count=0 (called both on the 20 s timer and on MainActivity.onResume / resumed()).
     */
    synchronized boolean settleIfDue(long now, long startAt, long declaredAt) {
        if (closed || counted || settledDone) return false;
        long base = declaredAt >= 0 ? declaredAt : startAt;
        if (base < 0 || now - base < SETTLE_MS) return false;
        return settled(declaredAt >= 0);
    }

    /**
     * 20 s after the declaration (declared true) or after the start with nothing declared: the mark goes. A declared
     * session that got this far is a good one and the count goes back to 0; true when it was above 0.
     */
    synchronized boolean settled(boolean declared) {
        if (closed || counted) return false;
        settledDone = true;
        boolean had = declared && count > 0;
        boolean dirty = mark || had;
        mark = false;
        if (declared) count = 0;
        if (dirty) write();
        return had;
    }
}
