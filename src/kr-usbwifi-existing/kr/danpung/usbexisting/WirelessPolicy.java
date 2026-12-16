// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.io.File;

/** Shared PP, GPM, DiPO and iAP2 JNI boundary. No objects, addresses or Java callbacks cross it. */
public final class WirelessPolicy {
    private WirelessPolicy() {}
    private static final String CONTROL = "/data/nemesis/danpung-control/";
    private static final int ABI = 0x445701;
    private static volatile boolean ready;
    private static volatile long checkedAt;
    private static boolean loaded, broken;

    // A complete role snapshot is sent on change. Repeated callbacks can resynchronize after loss.
    // No app ever waits for the coordinator to consume an event or receives an OEM command from it.
    private static final long[] generation = new long[9];
    private static final int[] bits = new int[9], sequence = new int[9];
    private static final int[] delivered = new int[9];

    public static synchronized boolean needsResync(int source) {
        if (source < 1 || source > 8 || !available()) return false;
        int epoch = nativeDecide(62, 0, 0, 0, 0, 0L, 0L);
        return epoch != 0 && delivered[source] != epoch;
    }

    public static synchronized void publish(int source, long gen, int flags) {
        if (source < 1 || source > 8 || !available()) return;
        if (delivered[source] != 0 && generation[source] == gen && bits[source] == flags
                && !needsResync(source)) return;
        int epoch = nativeDecide(60, source, flags, ++sequence[source], 0, gen, 0L);
        if (epoch != 0) {
            delivered[source] = epoch;
            generation[source] = gen;
            bits[source] = flags;
        } else {
            delivered[source] = 0;
        }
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
