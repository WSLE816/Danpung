// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.io.File;

/** Shared PP, GPM, DiPO and iAP2 JNI boundary. No objects, addresses or Java callbacks cross it. */
public final class WirelessPolicy {
    private WirelessPolicy() {}
    private static final String CONTROL = "/data/nemesis/danpung-control/";
    private static final int ABI = 0x445702;
    private static volatile boolean ready;
    private static volatile long checkedAt;
    private static boolean loaded, broken;

    // A complete role snapshot is sent on change. Repeated callbacks can resynchronize after loss.
    // No app ever waits for the coordinator to consume an event or receives an OEM command from it.
    private static final long[] generation = new long[15];
    private static final int[] bits = new int[15], sequence = new int[15];
    private static final int[] delivered = new int[15];
    // Each process owns at most one climate role. Check the hub epoch on
    // unchanged callbacks at most once a second. There is no polling task.
    private static long nextButtonCheck;

    public static synchronized boolean needsResync(int source) {
        if (source < 1 || source == 9 || source >= delivered.length || !available()) return false;
        int epoch = nativeDecide(62, 0, 0, 0, 0, 0L, 0L);
        return epoch != 0 && delivered[source] != epoch;
    }

    public static synchronized void publish(int source, long gen, int flags) {
        if (source < 1 || source == 9 || source >= delivered.length || !available()) return;
        if (delivered[source] != 0 && generation[source] == gen && bits[source] == flags
                && !needsResync(source)) return;
        // A new SPP exchange must be observable even if the previous
        // session did not attempt an automatic screen change.
        if ((source == 2 || source == 3) && ((flags & 1) == 0
                || (bits[source] & 1) != 0 && generation[source] != gen)) {
            delivered[source + 9] = delivered[source + 11] = 0;
            nextButtonCheck = 0L;
        }
        int epoch = nativeDecide(60, source, flags, ++sequence[source], 0, gen, 0L);
        if (epoch != 0) {
            delivered[source] = epoch;
            generation[source] = gen;
            bits[source] = flags;
        } else {
            delivered[source] = 0;
        }
    }

    /** Selection and two availability masks only. Never send temperatures or seat levels. */
    public static synchronized void buttons(int source, int flags, int first, int latest) {
        if (source != 13 && source != 14) return;
        try {
            long value = ((long)first << 22) | latest;
            long now = System.nanoTime();
            if (nextButtonCheck != 0 && now - nextButtonCheck < 0
                    && generation[source] == value && bits[source] == flags) return;
            nextButtonCheck = now + 1000000000L;
            publish(source, value, flags);
        } catch (Throwable unavailable) { }
    }

    // Diagnostic roles 11/12. 1 SPP, 2 same phone, 3 disabled, 4 call, 5 rear
    // camera, 6 power/display, 7 voice, 8 hold, 9 request, 10 foreground,
    // 11 explicit stop, 12 request failed, 13 waiting. No command comes back.
    public static void trace(int source, long gen, int flags) {
        try { if (source == 11 || source == 12) publish(source, gen, flags); }
        catch (Throwable unavailable) { /* Observation cannot block projection. */ }
    }

    /** A veto only. Existing owner checks still govern every Android action. */
    public static boolean permitsAuto(int protocol) {
        return available() && nativeDecide(61, protocol, 0, 0, 0, 0L, 0L) == 1;
    }

    public static boolean permitsAuto(int protocol, int cycle) {
        return decide(61, protocol, cycle, 1, 0, 0L, 0L) == 1;
    }

    /** Opaque across processes. A negative cycle forbids new deferred work. */
    public static int powerCycle() {
        int cycle = decide(63, 0, 0, 0, 0, 0L, 0L);
        return cycle == -1 ? 0 : cycle;
    }

    /** Missing observations never exempt a real connection failure. */
    public static boolean powerInterrupted(int cycle) {
        return decide(64, cycle, 0, 0, 0, 0L, 0L) == 1;
    }

    private static native int nativeDecide(int op, int a, int b, int c, int d, long x, long y);

    private static native long nativeEvaluate(int op, int a, int b, int c, int[] words, long x, long y);

    public static long evaluate(int op, int a, int b, int c, int[] words, long x, long y) {
        return available() ? nativeEvaluate(op, a, b, c, words, x, y) : -1;
    }

    // 40: session reply, 41: gate, 42: counters, 43: setup, 44: publisher PID.
    // Both processes pass a bounded snapshot. Rust validates the complete
    // record using the same parser as the CarPlay sender.
    public static long themeRecord(int op, byte[] bytes, int mode, long seconds) {
        if (op < 40 || op > 44 || bytes == null || bytes.length == 0 || bytes.length > 512) return -1;
        int[] words = new int[(bytes.length + 3) >>> 2];
        try {
            for (int i = 0; i < bytes.length; i++)
                words[i >>> 2] |= (bytes[i] & 255) << ((i & 3) << 3);
            return evaluate(op, bytes.length, mode, 0, words, seconds, 0);
        } finally {
            java.util.Arrays.fill(words, 0);
        }
    }

    private static synchronized boolean refresh(long now) {
        if (broken) return false;
        try {
            boolean device = "Dalvik".equals(System.getProperty("java.vm.name"));
            if (device && (new File(CONTROL + "D.off").isFile()
                    || new File(CONTROL + "D.off.safemode").isFile())) {
                ready = false;
            } else {
                if (!loaded) {
                    if (device) System.load("/system/lib/libDWireless.so");
                    else System.loadLibrary("DWireless");
                    if (nativeDecide(0, 0, 0, 0, 0, 0L, 0L) != ABI) throw new UnsatisfiedLinkError();
                    loaded = true;
                }
                ready = true;
            }
        } catch (LinkageError unavailable) {
            ready = false;
            broken = true;
        } catch (SecurityException denied) {
            ready = false;
        }
        checkedAt = now;
        return ready;
    }

    public static boolean available() {
        long now = System.nanoTime();
        long checked = checkedAt;
        if (checked != 0 && now >= checked && now - checked < 1000000000L) return ready;
        return refresh(now);
    }

    /** -1 means no action has been authorized. A missing library cannot initiate a new connection. */
    public static int decide(int op, int a, int b, int c, int d, long x, long y) {
        if (!available()) return -1;
        return nativeDecide(op, a, b, c, d, x, y);
    }
}
