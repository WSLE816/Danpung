// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.util.Arrays;
import kr.danpung.dnative.DLanesBridge;

/**
 * GPM publishes only an actual primary receipt. Navi matches the numeric sample
 * against its own current OEM geometry. Neither process needs the other one's UID.
 */
final class DanpungLaneEstimate {
    static final String KEY = "sys.danpung.aaroute";
    // One event per JNI call. See d-lanes/src/estimate.rs for the matching wire layout.
    private static final int END = 0, FORGET = 2, COVERED = 4, DISPLAY = 5;
    private static final int HELD = 8;
    private static boolean published;
    private static int matchStage;

    private DanpungLaneEstimate() { }

    static void withdraw() {
        if (!published) return;
        try {
            SystemProperties.set(KEY, "");
            published = false;
        } catch (Throwable denied) { }
    }

    /**
     * order: a turn or a real "straight on". Without it S is only the road going on, R and L a keep, fork or ramp.
     * near: the car drove towards the instruction. Only such a one can be reached.
     */
    static void publish(long epoch, long step, int signal, boolean order, boolean near, int meters, long measured,
                        int min, int max, String rev) {
        if (DanpungStockLanes.mode() != 2 || signal < 0 || signal > 9 || meters <= 0 || measured <= 0) {
            withdraw();
            return;
        }
        try {
            int gen = DanpungMapTheme.generation();
            String token = DanpungMainOwner.activeToken(1);
            if (token == null || gen < 0) { withdraw(); return; }
            int pid = token.indexOf(';', 4);
            String writer = token.substring(4, token.indexOf(';', pid + 1));
            // PID + monotone writer serial tie it to the successful main. The
            // measurement clock is deliberately independent of retransmission.
            String value = "3;" + gen + ";" + writer + ";" + epoch + ";" + step
                    + ";" + signal + ";" + meters + ";" + measured + ";" + min + ";" + max
                    + ";" + ((order ? 1 : 0) + (near ? 2 : 0)) + ";" + rev;
            if (value.length() > 91) { withdraw(); return; }
            SystemProperties.set(KEY, value);
            published = true;
        } catch (Throwable unavailable) { withdraw(); }
    }

    static void endJunction() {
        traced = null;
        DLanesBridge.laneEstimate(END, null, null, 0, 0);
    }

    static void clearTrace() { traced = null; }
    static void forgetMatch() { DLanesBridge.laneEstimate(FORGET, null, null, 0, 0); }

    static void covered(int stock, long stockAt, long now) {
        if (DanpungStockLanes.mode() != 2) return;
        int[] sample = {stock, DanpungStandard.holdSpeed(now)};
        DLanesBridge.laneEstimate(COVERED, null, sample, now, stockAt);
    }

    private static byte[] traced;
    // The position hint for protected symbols is diagnostic only. Neither
    // an opaque symbol nor its inferred direction may authorize a turn.
    static void traceGeometry(byte[] layout) {
        if (layout == null || layout.length < 67 || Arrays.equals(traced, layout)) return;
        int count = DanpungLane.lanes(layout);
        if (count < 1 || count > 16) return;
        int[] info = new int[16];
        if (DLanesBridge.laneInfo(layout, layout, info) < 0) return;
        traced = layout.clone();
        for (int lane = 0; lane < count; lane++) {
            int at = 19 + 3 * lane, state = layout[3 + lane] & 255;
            int a = layout[at] & 255, b = layout[at + 1] & 255, c = layout[at + 2] & 255;
            int reason = info[lane] & 255, directions = info[lane] >>> 8;
            DanpungLane.metric("stocknavi", "stockrow v=1 i=" + (lane + 1) + " n=" + count
                    + " state=" + state + " a=" + a + " b=" + b + " c=" + c
                    + " why=" + reason + " dirs=" + directions);
        }
    }

    /** Direction bits (S/R/L/U = 1/2/4/8) for usable ordinary arrows. */
    static int choices(byte[] f) {
        return DLanesBridge.stockDirections(f);
    }

    static int matchStage() { return matchStage; }

    /** Diagnostic only. White through arrows count only when other directions were dimmed. */
    static int selected(byte[] layout, byte[] displayed) {
        return Math.max(0, DLanesBridge.laneInfo(layout, displayed, null));
    }

    private static int[] sample(int stock, long now) {
        try {
            int[] data = DLanesBridge.property(SystemProperties.get(KEY, ""), 29);
            if (data == null || data.length == 29) return new int[] {stock};
            String nav = SystemProperties.get(DanpungRoutePolicy.KEY, "");
            String token = SystemProperties.get(DanpungMainOwner.KEY, "");
            int[] owner = DanpungMainOwner.currentReceipt(1, token, now);
            data[0] = stock;
            data[1] = DanpungStandard.speedNow(now);
            data[2] = DanpungMapTheme.generation();
            if (owner != null) System.arraycopy(owner, 0, data, 3, 6);
            data[9] = nav.length();
            for (int i = 0; i < Math.min(19, nav.length()); i++) data[10 + i] = nav.charAt(i);
            if (DLanesBridge.guidance(55, data, now, 0) == 1) return Arrays.copyOf(data, 26);
        } catch (Throwable unavailable) { /* unknown route */ }
        return new int[] {stock};
    }

    static byte[] display(byte[] layout, int stock, long stockAt, long now) {
        // Never expose an OEM buffer to a writer. An unavailable module leaves the original intact.
        try {
            byte[] out = layout != null && layout.length >= 67 && layout.length <= 81
                    && DanpungStockLanes.mode() == 2 ? layout.clone() : null;
            int[] sample = out == null ? null : sample(stock, now);
            matchStage = DLanesBridge.laneEstimate(DISPLAY, out, sample, now, stockAt);
            if (out != null && (matchStage == 0 || matchStage == HELD)) return out;
        } catch (Throwable unavailable) { forgetMatch(); }
        return layout;
    }
}
