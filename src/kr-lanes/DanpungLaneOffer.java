// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemProperties;
import kr.danpung.dnative.DLanesBridge;

/** Navi publishes availability only. GPM never receives OEM geometry or a distance here.
 * Both paths carry the original elapsed time, including on withdrawal. The order within
 * a millisecond distinguishes a junction ending and the next one starting on the same tick.
 * Mutable state is guarded by DanpungLane.class, separately in each application.
 */
final class DanpungLaneOffer extends BroadcastReceiver {
    private static final String KEY = "sys.danpung.lane.stock";
    private static final String ACTION = "kr.danpung.action.LANE_OFFER";
    private static final String GPM = "com.google.android.projection.sink";
    private static final int RECEIVE = 60, SELECT = 61, PREPARE = 62, WRITTEN = 63;
    private static final int DIRECT = 1, RELAY = 2;

    private static Context navi;
    private static DanpungLaneOffer receiver;
    // Rust tracks the two paths independently. These arrays carry only a
    // generation, timestamp, sequence, presence bit and publication clocks.
    private static final int[] publication = new int[9], received = new int[11];
    private static final int[] events = new int[5];
    private static int logGeneration, logCycle = -1;

    static void attachNavi(Context app) {
        synchronized (DanpungLane.class) { navi = app; }
    }

    static void attachAa(Context app) {
        synchronized (DanpungLane.class) {
            if (receiver != null) return;
            try {
                if (app == null) app = DanpungTrapBar.application();
                if (app == null) throw new IllegalStateException("no GPM application");
                DanpungLaneOffer listener = new DanpungLaneOffer();
                app.registerReceiver(listener, new IntentFilter(ACTION),
                        "android.permission.WRITE_SECURE_SETTINGS", null);
                receiver = listener;
            } catch (Throwable unavailable) { /* retry at the next AA start, never unprotected */ }
            event(0, "register", 1, DanpungMapTheme.generation(), 0, 0, -1, receiver == null ? 1 : 0);
        }
    }

    static void publish(boolean available) {
        long now = DanpungGuide.now();
        int gen = DanpungMapTheme.generation(), on = available ? 1 : 0;
        publication[8] = on;
        int action = DLanesBridge.guidance(PREPARE, publication, now, gen);
        if (action <= 0) return;
        int seq = publication[3], rc = 1;
        if (action == 1) {
            try {
                String value = "1;" + gen + ";" + now + ";" + seq + ";" + on;
                SystemProperties.set(KEY, value);
                // Keep the read-back as an integer comparison. D8 otherwise emits
                // xor-int/2addr for the inverted boolean in this API 18 helper.
                if (value.compareTo(SystemProperties.get(KEY, "")) == 0) rc = 0;
            } catch (Throwable denied) { rc = 2; }
            event(1, "write", 0, gen, on, DIRECT, 0, rc);
        }
        publication[8] = rc == 0 ? 1 : 0;
        if (DLanesBridge.guidance(WRITTEN, publication, now, gen) != 1) return;
        try {
            Intent value = new Intent(ACTION).setPackage(GPM).addFlags(0x40000000);
            value.putExtra("v", 1).putExtra("gen", gen).putExtra("seq", seq).putExtra("on", on);
            value.putExtra("hi", (int)(now >>> 32)).putExtra("lo", (int)now);
            navi.sendBroadcast(value);
            rc = 0;
        } catch (Throwable unavailable) { rc = 1; }
        event(2, "relay", 0, gen, on, RELAY, 0, rc);
    }

    @Override public void onReceive(Context context, Intent value) {
        synchronized (DanpungLane.class) {
            if (receiver != this || value == null) return;
            int gen = DanpungMapTheme.generation(), rc = 3, on = 0;
            long age = -1;
            try {
                if (!ACTION.equals(value.getAction())) return;
                int lo = value.getIntExtra("lo", 0);
                if (value.getIntExtra("v", 0) == 1 && lo == value.getIntExtra("lo", 1)) {
                    received[5] = value.getIntExtra("gen", -1);
                    received[6] = value.getIntExtra("hi", -1);
                    received[7] = lo;
                    received[8] = value.getIntExtra("seq", 0);
                    received[9] = value.getIntExtra("on", -1);
                    received[10] = gen;
                    long now = DanpungGuide.now();
                    rc = DLanesBridge.guidance(RECEIVE, received, now, 0);
                    if (rc >= 0 && rc != 3) {
                        age = now - (((long)received[6] << 32) | (lo & 0xffffffffL));
                        on = received[9];
                    }
                }
            } catch (Throwable malformed) { rc = 3; }
            event(3, "receive", 1, gen, on, RELAY, age, rc);
        }
    }

    static boolean yieldSlot(boolean recommended) {
        long now = DanpungGuide.now();
        int gen = DanpungMapTheme.generation();
        String raw = "";
        try { raw = SystemProperties.get(KEY, ""); } catch (Throwable unavailable) { }
        int[] io = DLanesBridge.property(raw, 9);
        if (io == null) io = new int[9];
        System.arraycopy(received, 0, io, 0, 5);
        io[5] = gen;
        io[6] = recommended ? 1 : 0;
        try {
            io[7] = DanpungGuide.parse(SystemProperties.get(DanpungGuide.KEY_CP, ""), now) == null ? 0 : 1;
        } catch (Throwable unavailable) { io[7] = -1; }
        int rc = DLanesBridge.guidance(SELECT, io, now, DanpungGuide.AA.claimAt);
        if (rc < 0) return false;
        event(4, "gate", 1, gen, io[6], io[5], ((long)io[7] << 32) | (io[8] & 0xffffffffL), rc);
        return rc == 0;
    }

    /** Report changes, not every renewal or frame. The normal lane log also includes the process UID. */
    private static void event(int index, String ev, int side, int gen, int on, int via, long age, int rc) {
        try {
            if (!DanpungLog.metrics()) return;
            if (logGeneration != DanpungLog.generation() || logCycle != gen) {
                java.util.Arrays.fill(events, 0);
                logGeneration = DanpungLog.generation();
                logCycle = gen;
            }
            int state = 1 + rc + 10 * via + 30 * on;
            if (events[index] == state) return;
            events[index] = state;
            DanpungLane.metric(side == 0 ? "stocknavi" : "aa", "laneoffer v=1 ev=" + ev
                    + " side=" + side + " gen=" + gen + " on=" + on + " via=" + via
                    + " age=" + age + " rc=" + rc);
        } catch (Throwable ignored) { }
    }

    static void resetForTest() {
        navi = null; receiver = null;
        java.util.Arrays.fill(publication, 0);
        java.util.Arrays.fill(received, 0);
        java.util.Arrays.fill(events, 0);
    }
}
