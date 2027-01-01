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
    private static int[] active;
    private static byte[] expected, offered;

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

    // Binder can re-enter on this thread under the same monitor. Compare
    // the exact VM packet on both sides of a call, even for an identical F1.
    private static boolean free(int[] io) {
        if (active != io) return false;
        try {
            boolean projection = DanpungStandard.projection();
            long now = DanpungGuide.now();
            int[] h = DanpungGuide.phones(SystemProperties.get(DanpungGuide.KEY_AA, ""),
                    SystemProperties.get(DanpungGuide.KEY_CP, ""), now);
            if (h == null || h[8] == 0) return false;
            int[] state = {DanpungMapTheme.generation(), mode(), projection ? 1 : 0, h[0], h[2], h[3]};
            return active == io && DLanesBridge.guidance(203, state,
                    DanpungGuide.time(h,4), DanpungGuide.time(h,6)) == 1;
        } catch (Throwable unavailable) { return false; }
    }

    private static void trace(int event, byte[] shown, int[] receipt) {
        if (!DanpungLog.metrics()) return;
        int[] row = receipt == null ? new int[128] : java.util.Arrays.copyOf(receipt, 128);
        if (shown != null && layout != null && DanpungLog.developer() && mode() == 2) {
            DanpungLaneEstimate.traceGeometry(layout);
            row[13] = 1;
            row[14] = layout[2] & 255;
            row[15] = DanpungLaneEstimate.choices(layout);
            row[16] = DanpungLaneEstimate.selected(layout, shown);
        }
        String text = DLanesBridge.line(217, row, event, DanpungLane.lanes(layout));
        if (text != null) DanpungLane.metric("stocknavi", text);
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
        io[8] = -1; // No estimate was made for a raw frame.
        return (io[9] & RAW) != 0 ? layout
                : DanpungLaneEstimate.matchStockLayout(layout, io[4] < 0 ? -1 : io[1], measured(io), now, io);
    }

    static void returned(Object target, byte[] frame) {
        if (frame == null || frame != expected || target != cluster) return;
        int[] io = active;
        byte[] image = offered;
        expected = offered = null;
        if (!free(io)) return;
        int plan = DLanesBridge.stockState(SENT, image, -1, 0);
        if (plan <= 0) { reset(); return; }
        DanpungLane.projectedStockShown();
        trace(0, image, io);
        if (plan == 2 && free(io)) label(io);
    }

    private static void label(int[] io) {
        int[] value = io[4] < 0 ? DanpungGuide.OFF : new int[]{io[4], io[5], io[6], io[7]};
        if (DanpungGuide.call(cluster, value, "stocknavi") && free(io))
            DLanesBridge.stockState(LABEL_SENT, null, 0, 0);
    }

    private static void forget() {
        layout = null;
        active = null;
        cluster = null;
        expected = offered = null;
    }

    private static boolean event(int op, Object target, boolean projection, byte[] frame, int[] distance) {
        int[] prior = active;
        int[] io = active = new int[13];
        expected = offered = null;
        try {
            if (op != FRAME) projection = DanpungStandard.projection();
            long now = DanpungGuide.now();
            String cp = SystemProperties.get(DanpungGuide.KEY_CP, "");
            int[] h = DanpungGuide.phones(SystemProperties.get(DanpungGuide.KEY_AA, ""), cp, now);
            long lt = h == null ? -1 : DanpungGuide.time(h,4);
            io[0] = target == null ? -1 : target == cluster ? 1 : 0;
            io[1] = DanpungMapTheme.generation();
            io[2] = projection ? 1 : 0;
            io[3] = mode();
            if (h != null) System.arraycopy(h, 0, io, 4, 4);
            io[8] = DanpungStandard.speedNow(now);
            if (distance != null && distance.length >= 4) System.arraycopy(distance, 0, io, 9, 4);
            else io[9] = -1;
            if (active != io) return false;
            int flags = DLanesBridge.laneEstimate(op, frame != null && frame.length <= 81 ? frame : null, io, now, lt);
            if (flags < 0) { reset(); return false; }
            if ((flags & END) != 0) trace(END, null, prior);
            if ((flags & NEW_JUNCTION) != 0) DanpungLaneEstimate.clearTrace();
            if ((flags & CLEAR_FRAME) != 0 && free(io)) DanpungLane.sendLane(cluster, DanpungLane.clearFrame(layout), false);
            if ((flags & CLEAR_LABEL) != 0 && free(io)) DanpungGuide.call(cluster, DanpungGuide.OFF, "stocknavi");
            if (active != io) return false;
            if ((flags & WITHDRAW) != 0) DanpungLaneOffer.publish(false);
            if (active != io) return false;
            if ((flags & KEEP) == 0) { forget(); return false; }
            cluster = target;
            if ((flags & HAS_FRAME) == 0) layout = null;
            else if (op == FRAME) layout = frame.clone();
            io[9] = flags;
            if ((flags & SAMPLE) != 0) DanpungStandard.holdSpeed(now);
            if ((flags & HELD) != 0) trace(HELD, null, io);
            if ((flags & RESUMED) != 0) trace(RESUMED, null, io);
            if ((flags & SCHEDULE) != 0) schedule();
            if ((flags & OFFER) != 0) DanpungLaneOffer.publish(true);
            if (active != io) return false;
            if (op == DISTANCE && io[8] == 1) trace(DISTANCE, null, io);
            if ((flags & REPAINT) != 0) {
                byte[] out = present(null);
                if (out != null && DanpungLane.sendLane(target, out, false)) returned(target, out);
            }
            if ((flags & LABEL) != 0 && free(io)) label(io);
            if (active != io) return false;
            if ((flags & COVERED) != 0) DanpungLaneEstimate.covered(io[1], measured(io), now);
            return (flags & PASS) != 0;
        } catch (Throwable unavailable) { if (active == io) reset(); return false; }
    }

    static boolean frame(Object target, byte[] frame, boolean projection) {
        return event(FRAME, target, projection, frame, null);
    }

    /** Match the receiver and the actual VM buffer at the OEM return.
     * Preserve a separate copy for the strip history if OEM mutates it. */
    static byte[] present(byte[] frame) {
        int[] io = active;
        if (io == null || layout == null) return null;
        byte[] out = picture(io, DanpungGuide.now());
        int plan = DLanesBridge.stockState(CHANGED, out, 0, 0);
        if (!free(io)) return null;
        if (plan == 2) label(io);
        if (plan != 1) return null;
        offered = out;
        expected = out == layout && frame != null ? frame : out.clone();
        return expected;
    }

    static void remain(Object target, int[] values) {
        synchronized (DanpungLane.class) {
            event(DISTANCE, target, false, null, values);
        }
    }

    static void reset() {
        synchronized (DanpungLane.class) {
            if (cluster == null && active == null) return;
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
