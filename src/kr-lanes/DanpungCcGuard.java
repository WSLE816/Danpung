package kr.danpung;

import kr.danpung.dnative.NativeFiles;
import android.os.SystemProperties;
import kr.danpung.dnative.DAaBridge;
import java.io.File;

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
    // State 0..5, formatted length and ASCII mirror for the atomic file.
    private final int[] state = new int[39];
    private static final int FLUSH = 16, TRIP = 32, RESET = 64;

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

    private int boot() {
        String s = propGet();
        return "1".equals(s) ? 1 : "0".equals(s) ? 0 : -1;
    }

    private void read() {
        boolean present = file.isFile();
        byte[] raw = null;
        if(present)try{raw=NativeFiles.recordBytes(file,64);}
        catch(Throwable unreadable){ /* op125 distinguishes missing and damaged */ }
        int result = DAaBridge.projection(125, state, raw, boot(), present ? 1 : 0);
        if (result == RESET) propSet("0");
    }

    /** Writes the state through a second file and a rename, and syncs the per-boot sys property. */
    private boolean write() {
        File next = new File(file.getPath() + ".new");
        try {
            NativeFiles.Store.write(next,new String(state, 7, state[6]).getBytes("US-ASCII"),true);
            if (hostReplace == null ? next.renameTo(file) : hostReplace.move(next, file)) {
                propSet(blocked() ? "1" : "0");
                return true;
            }
            next.delete();
            return false;
        } catch (Throwable failed) {
            try { next.delete(); } catch (Throwable ignored) { /* nothing to do */ }
            return false;
        }
    }

    synchronized int count() { return state[0]; }
    synchronized boolean blocked() { return state[2] == 1; }

    private int step(int event, long x, long y) {
        int result = DAaBridge.projection(event, state, null, x, y);
        if (result < 0) return UNWRITABLE;
        if ((result & FLUSH) != 0 && !write()) {
            result = DAaBridge.projection(135, state, null, event, result);
            if (result < 0) return UNWRITABLE;
        }
        if ((result & TRIP) != 0) propSet("1");
        return result & 15;
    }

    synchronized boolean clear() {
        int result = step(126, boot(), 0);
        propSet("");
        try {
            file.delete();
            new File(file.getPath() + ".new").delete();
        } catch (Throwable ignored) { }
        return result == 1;
    }

    synchronized int begin() { return step(127, boot(), 0); }
    synchronized void release() { step(128, 0, 0); }
    synchronized void abandon() { step(129, 0, 0); }
    synchronized void declared() { step(130, 0, 0); }
    synchronized boolean error(long now, long declaredAt) { return step(131, now, declaredAt) == 1; }
    synchronized int stop(long now, long declaredAt) { return step(132, now, declaredAt); }

    synchronized boolean settleIfDue(long now, long startAt, long declaredAt) {
        state[7] = (int)startAt;
        state[8] = (int)(startAt >>> 32);
        return step(133, now, declaredAt) == 1;
    }

    synchronized boolean settled(boolean declared) { return step(134, declared ? 1 : 0, 0) == 1; }
}
