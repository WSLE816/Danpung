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
        try {
            int mode = DanpungStockLanes.mode();
            int generation = DanpungMapTheme.generation();
            String main = DanpungMainOwner.activeToken(DanpungMainOwner.AA);
            int[] row = new int[128];
            if (main == null || rev == null || main.length() > row.length - 11
                    || rev.length() > row.length - 11 - main.length()) { withdraw(); return; }
            row[0] = mode;
            row[1] = generation;
            row[2] = signal;
            row[3] = (order ? 1 : 0) | (near ? 2 : 0);
            row[4] = meters;
            row[5] = (int)(measured >>> 32);
            row[6] = (int)measured;
            row[7] = min;
            row[8] = max;
            row[9] = main.length();
            row[10] = rev.length();
            int at = 11;
            for (int i = 0; i < main.length(); i++) row[at++] = main.charAt(i);
            for (int i = 0; i < rev.length(); i++) row[at++] = rev.charAt(i);
            String value = DLanesBridge.line(188, row, epoch, step);
            if (value == null) { withdraw(); return; }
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
        int[] row = new int[128];
        for (int i = 0; i < 67; i++) row[61 + i] = layout[i] & 255;
        for (int lane = 0; lane < 16; lane++) {
            String line = DLanesBridge.line(66, row, 0, lane);
            if (line == null) break;
            if (lane == 0) traced = layout.clone();
            DanpungLane.metric("stocknavi", line);
        }
    }

    /** Direction bits (S/R/L/U = 1/2/4/8) for usable ordinary arrows. */
    static int choices(byte[] f) {
        return DLanesBridge.stockDirections(f);
    }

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
            DanpungMainOwner.sample(token, now, data);
            data[0] = stock;
            data[1] = DanpungStandard.speedNow(now);
            data[2] = DanpungMapTheme.generation();
            data[9] = nav.length();
            for (int i = 0; i < Math.min(19, nav.length()); i++) data[10 + i] = nav.charAt(i);
            if (DLanesBridge.guidance(55, data, now, 0) == 1) return Arrays.copyOf(data, 26);
        } catch (Throwable unavailable) { /* unknown route */ }
        return new int[] {stock};
    }

    static byte[] matchStockLayout(byte[] layout, int stock, long stockAt, long now) {
        return matchStockLayout(layout, stock, stockAt, now, null);
    }

    static byte[] matchStockLayout(byte[] layout, int stock, long stockAt, long now, int[] receipt) {
        if (receipt != null) receipt[8] = -1;
        // Never expose an OEM buffer to a writer. An unavailable module leaves the original intact.
        try {
            byte[] out = layout != null && layout.length >= 67 && layout.length <= 81
                    && DanpungStockLanes.mode() == 2 ? layout.clone() : null;
            int[] sample = out == null ? null : sample(stock, now);
            int matchStage = DLanesBridge.laneEstimate(DISPLAY, out, sample, now, stockAt);
            if (receipt != null) receipt[8] = matchStage;
            if (out != null && (matchStage == 0 || matchStage == HELD)) return out;
        } catch (Throwable unavailable) { forgetMatch(); }
        return layout;
    }
}
