// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemProperties;

/** Navi publishes availability only. GPM never receives OEM geometry or a distance here.
 * Both paths carry the original elapsed time, including on withdrawal. The order within
 * a millisecond distinguishes a junction ending and the next one starting on the same tick.
 * Mutable state is guarded by DanpungLane.class, separately in each application.
 */
final class DanpungLaneOffer extends BroadcastReceiver {
    private static final String KEY = "sys.danpung.lane.stock";
    private static final String ACTION = "kr.danpung.action.LANE_OFFER";
    private static final String GPM = "com.google.android.projection.sink";
    private static final long TTL = 2500;
    private static final int DIRECT = 1, RELAY = 2;

    private static Context navi;
    private static DanpungLaneOffer receiver;
    private static long lastWrite, retryAt;
    private static int cycle = -1, order;
    private static boolean advertised, relayed;
    private static Signal received;
    private static final int[] events = new int[5];
    private static int logGeneration, logCycle = -1;

    private static final class Signal {
        final int gen, seq, on;
        final long time;
        Signal(int gen, long time, int seq, int on) {
            this.gen = gen; this.time = time; this.seq = seq; this.on = on;
        }
        String encode() { return "1;" + gen + ";" + time + ";" + seq + ";" + on; }
        boolean valid(int current, long now) {
            return gen >= 0 && gen == current && time > 0 && time <= now
                    && seq > 0 && (on == 0 || on == 1);
        }
        boolean newer(Signal previous) {
            return previous == null || gen != previous.gen || time > previous.time
                    || time == previous.time && seq > previous.seq;
        }
    }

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

    /** Avoid hammering init on a restricted application UID. Reprobe on ACC or after 30 s. */
    static void publish(boolean available) {
        if (!available && !advertised) return;
        // Binding a new cluster may just have published a withdrawal. Stamp after that step.
        long now = DanpungGuide.now();
        int gen = DanpungMapTheme.generation();
        if (gen < 0 || now <= 0) return;
        if (gen != cycle || now < lastWrite) {
            advertised = relayed = false;
            retryAt = lastWrite = 0;
            cycle = gen;
        }
        if (available && advertised && now - lastWrite < 1000) return;
        if (now != lastWrite) order = 0;
        Signal s = new Signal(gen, now, ++order, available ? 1 : 0);
        lastWrite = now;
        advertised = available;
        boolean direct = false;
        if (now >= retryAt) {
            int failure = 1;
            try {
                String value = s.encode();
                SystemProperties.set(KEY, value);
                direct = value.equals(SystemProperties.get(KEY, ""));
            } catch (Throwable denied) { failure = 2; }
            if (direct) {
                retryAt = 0;
                event(1, "write", 0, gen, s.on, DIRECT, 0, 0);
            } else {
                retryAt = now + 30000;
                event(1, "write", 0, gen, s.on, DIRECT, 0, failure);
            }
        }
        // A successful clear on the direct path must also retire a prior memory offer.
        if (!direct || relayed && !available) {
            int rc = 0;
            try {
                Intent value = new Intent(ACTION).setPackage(GPM).addFlags(0x40000000);
                value.putExtra("v", 1).putExtra("gen", gen).putExtra("seq", s.seq).putExtra("on", s.on);
                value.putExtra("hi", (int)(now >>> 32)).putExtra("lo", (int)now);
                navi.sendBroadcast(value);
            } catch (Throwable unavailable) { rc = 1; }
            event(2, "relay", 0, gen, s.on, RELAY, 0, rc);
        }
        relayed = !direct && available;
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
                    long stamp = ((long)value.getIntExtra("hi", -1) << 32) | (lo & 0xffffffffL);
                    Signal s = new Signal(value.getIntExtra("gen", -1), stamp,
                            value.getIntExtra("seq", 0), value.getIntExtra("on", -1));
                    long now = DanpungGuide.now();
                    if (s.valid(gen, now)) {
                        age = now - stamp;
                        on = s.on;
                        if (age > TTL) rc = 4;
                        else if (!s.newer(received)) rc = 5;
                        else {
                            received = s;
                            rc = 0;
                        }
                    }
                }
            } catch (Throwable malformed) { rc = 3; }
            event(3, "receive", 1, gen, on, RELAY, age, rc);
        }
    }

    private static Signal read(int gen, long now) {
        try {
            String raw = SystemProperties.get(KEY, "");
            if (raw.isEmpty() || raw.length() > 91) return null;
            String[] f = raw.split(";", -1);
            if (f.length != 5) return null;
            Signal s = new Signal(Integer.parseInt(f[1]), Long.parseLong(f[2]),
                    Integer.parseInt(f[3]), Integer.parseInt(f[4]));
            if (s.valid(gen, now) && raw.equals(s.encode())) return s;
        } catch (Throwable unavailable) { /* the in-memory path remains usable */ }
        return null;
    }

    static boolean yieldSlot(boolean recommended) {
        long now = DanpungGuide.now();
        int gen = DanpungMapTheme.generation();
        Signal s = read(gen, now);
        int via = s == null ? 0 : DIRECT;
        if (received != null && received.valid(gen, now) && received.newer(s)) {
            s = received;
            via = RELAY;
        }
        long age = s == null ? -1 : now - s.time;
        int rc;
        if (recommended) rc = 6;
        else if (s == null) rc = 1;
        else if (s.on == 0) rc = 2;
        else if (age > TTL) rc = 4;
        else if (s.time < DanpungGuide.AA.claimAt) rc = 7;
        else {
            try {
                String peer = SystemProperties.get(DanpungGuide.KEY_CP, "");
                rc = DanpungGuide.parse(peer, now) == null ? 0 : 8;
            } catch (Throwable unavailable) { rc = 9; }
        }
        event(4, "gate", 1, gen, s == null ? 0 : s.on, via, age, rc);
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
        navi = null; receiver = null; received = null;
        lastWrite = retryAt = 0;
        cycle = -1; order = 0;
        advertised = relayed = false;
        java.util.Arrays.fill(events, 0);
    }
}
