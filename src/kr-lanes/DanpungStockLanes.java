// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import kr.danpung.dnative.DLanesBridge;

/**
 * OEM F1 (0x17ef) and distance (0x17e6) arrive independently. The caller
 * holds DanpungLane.class. Rust owns their clocks, pairing, delivery history
 * and display rights. Only the Java cluster reference and the untouched
 * source buffer for an OEM call stay on this side of JNI.
 */
final class DanpungStockLanes {
    private static final String AA_KEY = "persist.danpung.aa.lanes";
    // Wire opcodes and output bits from d-lanes/stock/screen.rs.
    private static final int FRAME = 16, DISTANCE = 17, TICK = 18, RESET = 19;
    private static final int CHANGED = 4, SENT = 5, LABEL_SENT = 7, PHONE = 8;
    private static final int KEEP = 1, SCHEDULE = 2, OFFER = 4, WITHDRAW = 8,
            CLEAR_FRAME = 16, CLEAR_LABEL = 32, PASS = 64, REPAINT = 128, LABEL = 256,
            RAW = 512, COVERED = 1024, SAMPLE = 2048, HAS_FRAME = 4096, END = 8192,
            HELD = 16384, RESUMED = 32768, NEW_JUNCTION = 65536;
    private static Object cluster;
    private static byte[] layout;
    private static boolean scheduled;
    private static int[] pass;
    private static int scope, meters = -1;

    private DanpungStockLanes() { }

    static int mode() {
        try { return SystemProperties.getInt(AA_KEY, 0); }
        catch (Throwable unavailable) { return 0; }
    }

    static boolean enabled() {
        int value = mode();
        return value == 1 || value == 2;
    }

    static boolean yieldToStock(byte[] frame) {
        if (!enabled()) return false;
        int choice = DLanesBridge.stockState(PHONE, frame, 0, 0);
        return choice >= 0 && DanpungLaneOffer.yieldSlot(choice == 1);
    }

    static int meters(int[] values) {
        return values == null ? -1 : DLanesBridge.guidance(72, values, 0, 0);
    }

    private static DanpungGuide.Hint read(String key, long now) {
        return DanpungGuide.parse(SystemProperties.get(key, ""), now);
    }

    // Recheck ownership immediately before a Binder call. No cached grant
    // can survive a phone takeover between a timer and a delivery.
    private static boolean free(long now) {
        DanpungGuide.Hint aa = read(DanpungGuide.KEY_AA, now);
        return aa != null && aa.n == 0 && aa.sp == 0 && read(DanpungGuide.KEY_CP, now) == null;
    }

    private static void trace(String action, byte[] shown) {
        if (!DanpungLog.metrics()) return;
        String detail = "";
        if (shown != null && layout != null && DanpungLog.developer() && mode() == 2) {
            DanpungLaneEstimate.traceGeometry(layout);
            detail = " pockets=" + (layout[2] & 255) + " match=" + DanpungLaneEstimate.matchStage()
                    + " choices=" + DanpungLaneEstimate.choices(layout)
                    + " estimate=" + DanpungLaneEstimate.selected(layout, shown);
        }
        DanpungLane.metric("stocknavi", "stocklanes v=1 source=" + scope + " action=" + action
                + " n=" + DanpungLane.lanes(layout) + " meters=" + meters + detail);
    }

    private static void schedule() {
        if (scheduled) return;
        scheduled = DanpungGuide.post(new Runnable() {
            public void run() {
                synchronized (DanpungLane.class) { scheduled = false; tick(); }
            }
        }, 500);
    }

    private static long measured(int[] io) {
        return ((long) io[3] << 32) | (io[2] & 0xffffffffL);
    }

    private static byte[] picture(int[] io, long now) {
        return (io[9] & RAW) != 0 ? layout
                : DanpungLaneEstimate.display(layout, io[4] < 0 ? -1 : io[1], measured(io), now);
    }

    private static void issued(int[] io, byte[] image, String action) {
        long stamp = ((long) io[11] << 32) | (io[10] & 0xffffffffL);
        if (DLanesBridge.stockState(SENT, image, -1, stamp) != 1) { reset(); return; }
        DanpungLane.projectedStockShown();
        trace(action, image);
    }

    private static void label(int[] io) {
        int[] value = io[4] < 0 ? DanpungGuide.OFF : new int[]{io[4], io[5], io[6], io[7]};
        if (DanpungGuide.call(cluster, value, "stocknavi"))
            DLanesBridge.stockState(LABEL_SENT, null, 0, 0);
    }

    private static void forget() {
        layout = null;
        cluster = null;
        pass = null;
        scope = 0;
        meters = -1;
    }

    private static boolean event(int op, Object target, boolean projection, byte[] frame, int[] distance) {
        try {
            if (op != FRAME) projection = DanpungStandard.projection();
            long now = DanpungGuide.now();
            DanpungGuide.Hint cp = read(DanpungGuide.KEY_CP, now);
            DanpungGuide.Hint aa = read(DanpungGuide.KEY_AA, now);
            long lt = aa != null && aa.lt <= aa.up ? aa.lt : -1;
            int[] io = new int[13];
            io[0] = target == null ? -1 : target == cluster ? 1 : 0;
            io[1] = DanpungMapTheme.generation();
            io[2] = projection ? 1 : 0;
            io[3] = mode();
            io[4] = cp == null ? 0 : 1;
            if (aa != null) { io[5] = 1; io[6] = aa.n; io[7] = aa.sp; }
            io[8] = DanpungStandard.speedNow(now);
            if (distance != null && distance.length >= 4) System.arraycopy(distance, 0, io, 9, 4);
            else io[9] = -1;
            int flags = DLanesBridge.laneEstimate(op, frame != null && frame.length <= 81 ? frame : null, io, now, lt);
            if (flags < 0) { reset(); return false; }
            if ((flags & END) != 0) trace("end", null);
            if ((flags & NEW_JUNCTION) != 0) DanpungLaneEstimate.clearTrace();
            if ((flags & CLEAR_FRAME) != 0 && free(now)) DanpungLane.sendLane(cluster, DanpungLane.clearFrame(layout), false);
            if ((flags & CLEAR_LABEL) != 0 && free(now)) DanpungGuide.call(cluster, DanpungGuide.OFF, "stocknavi");
            if ((flags & WITHDRAW) != 0) DanpungLaneOffer.publish(false);
            if ((flags & KEEP) == 0) { forget(); return false; }
            cluster = target;
            scope = io[0];
            meters = io[4] < 0 ? -1 : io[1];
            if ((flags & HAS_FRAME) == 0) layout = null;
            else if (op == FRAME) layout = frame.clone();
            io[9] = flags;
            io[10] = (int)lt;
            io[11] = (int)(lt >>> 32);
            if ((flags & SAMPLE) != 0) DanpungStandard.holdSpeed(now);
            if ((flags & HELD) != 0) trace("hold", null);
            if ((flags & RESUMED) != 0) trace("resume", null);
            if ((flags & SCHEDULE) != 0) schedule();
            if ((flags & OFFER) != 0) DanpungLaneOffer.publish(true);
            boolean shown = io[8] == 1;
            if ((flags & REPAINT) != 0) {
                byte[] out = picture(io, now);
                if (DLanesBridge.stockState(CHANGED, out, 0, 0) == 1 && free(now)
                        && DanpungLane.sendLane(cluster, out.clone(), false)) {
                    issued(io, out, "repeat");
                    shown = true;
                }
            }
            if ((flags & LABEL) != 0 && (op != TICK || shown) && free(now)) label(io);
            if ((flags & COVERED) != 0) DanpungLaneEstimate.covered(io[1], measured(io), now);
            if (op == DISTANCE && shown) trace("distance", null);
            if ((flags & PASS) == 0) return false;
            pass = io;
            return true;
        } catch (Throwable unavailable) { reset(); return false; }
    }

    static boolean frame(Object target, byte[] frame, boolean projection) {
        return event(FRAME, target, projection, frame, null);
    }

    /** GPM never receives a mutable OEM array. The stock hook itself sends this copy. */
    static byte[] present(byte[] frame) {
        int[] io = pass;
        pass = null;
        if (io == null || layout == null) return null;
        long now = DanpungGuide.now();
        byte[] out = picture(io, now);
        if (DLanesBridge.stockState(CHANGED, out, 0, 0) != 1 || !free(now)) return null;
        issued(io, out, "pass");
        return out == layout ? frame : out;
    }

    static void remain(Object target, int[] values) {
        synchronized (DanpungLane.class) {
            event(DISTANCE, target, false, null, values);
        }
    }

    static void reset() {
        synchronized (DanpungLane.class) {
            if (cluster == null) return;
            DLanesBridge.laneEstimate(RESET, null, new int[13], 0, 0);
            DanpungLaneEstimate.clearTrace();
            DanpungLaneOffer.publish(false);
            forget();
        }
    }

    static void tick() {
        if (cluster != null) event(TICK, cluster, false, null, null);
    }
}
