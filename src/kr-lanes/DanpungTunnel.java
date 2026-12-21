// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/** A map observation, independent of GPS reception, guidance, theme and HVAC settings.
 * Navi owns the transition time. A late GPM/DiPO subscription asks for the same
 * sample by protected broadcast, including on builds where Navi cannot write sys.*.
 * Receiver callbacks are serialized on the Navi handler or the projection main looper.
 */
final class DanpungTunnel extends BroadcastReceiver implements Runnable {
    private static final String OEM = "com.mnsoft.navi.notify.tunnel.enter_state";
    private static final String READY = "kr.danpung.action.TUNNEL_READY";
    private static final String SAMPLE = "kr.danpung.action.TUNNEL_SAMPLE";
    private static final long DELIVERY_MS = 5000L;
    private static final long EXIT_RELAY_MS = 350L;
    private static DanpungTunnel navi, projection;
    // The two readers live in separate app processes. Navi never loads
    // a projection-specific owner or takes its output lock.
    interface Listener { void changed(int side); }
    static volatile Listener listener;
    // A reader only keeps the current main while its vehicle sampler is
    // alive. This is not a deadline on an OEM entry or on a route.
    private static volatile long aaPulse, cpPulse;

    static void pulse(int role, long now) {
        if (role == 1) aaPulse = now;
        else if (role == 2) cpPulse = now;
    }

    static boolean tracking(int role, long now) {
        long sample = role == 1 ? aaPulse : cpPulse;
        return sample > 0 && now >= sample && now - sample <= 1000L && DanpungMainOwner.ownsActive(role);
    }

    private final int side;
    private final Context source;
    private final Handler sender;
    private boolean listening, scheduled;
    private int gen = -1, seq, state = -1;
    private long epoch, at = -1, exitAt = -1;
    private long requestedEpoch;
    private int requestedSeq = -1;

    private DanpungTunnel(int side, Context source, Handler sender) {
        this.side = side;
        this.source = source;
        this.sender = sender;
    }

    static synchronized void attachNavi(Context app, Handler handler) {
        if (navi != null || app == null || handler == null) return;
        DanpungTunnel receiver = new DanpungTunnel(0, app, handler);
        int generation = DanpungMapTheme.generation();
        try {
            app.registerReceiver(receiver, new IntentFilter(OEM), DanpungTrapBar.PERMISSION, handler);
            navi = receiver;
            app.registerReceiver(receiver, new IntentFilter(READY), DanpungTrapBar.PERMISSION, handler);
            log("register", 0, generation, 0, -1, -1, 0);
        } catch (Throwable unavailable) {
            // A failed READY registration still permits live edges. Never relax permission.
            log("register", 0, generation, 0, -1, -1, 1);
        }
        // Invalidate any projection copy on a navigation process restart.
        if (navi != null) handler.postDelayed(receiver, 0L);
    }

    /** No registration or IPC on the phone's session callback thread. */
    static synchronized void attachProjection(int side) {
        if (side != 1 && side != 2) return;
        try {
            if (projection == null) projection = new DanpungTunnel(side, null, null);
            if (projection.side != side || projection.scheduled) return;
            projection.scheduled = new Handler(Looper.getMainLooper()).postDelayed(projection, 0L);
            if (projection.scheduled) return;
        } catch (Throwable ignored) { }
        log("register", side, DanpungMapTheme.generation(), 0, -1, -1, 1);
    }

    @Override public void run() {
        int cycle = DanpungMapTheme.generation();
        try {
            long now = SystemClock.elapsedRealtime();
            if (side == 0) {
                if (navi != this || cycle < 0 || now <= 0) return;
                if (gen < 0) reset(cycle, now);
                else if (cycle != gen || state != 0 || seq < 2 || now < at) return;
                relay(source, 1, now);
                relay(source, 2, now);
                return;
            }
            synchronized (DanpungTunnel.class) {
                if (projection != this) return;
                scheduled = false;
            }
            Context app = DanpungTrapBar.application();
            if (!listening) {
                app.registerReceiver(this, new IntentFilter(SAMPLE), DanpungTrapBar.PERMISSION, null);
                listening = true;
                log("register", side, cycle, 0, -1, -1, 0);
            }
            if (cycle < 0 || now <= 0) return;
            app.sendBroadcast(message(READY, DanpungTrapBar.NAVI, side, cycle, now));
            log("ready", side, cycle, 0, -1, -1, 0);
        } catch (Throwable unavailable) {
            log(listening ? "ready" : "register", side, cycle, 0, -1, -1, listening ? 2 : 1);
        }
    }

    private static Intent message(String action, String pkg, int path, int cycle, long now) {
        return new Intent(action).setPackage(pkg).addFlags(DanpungTrapBar.FLAG_RECEIVER_REGISTERED_ONLY)
                .putExtra("v", 1).putExtra("side", path).putExtra("gen", cycle).putExtra("sent", now);
    }

    private void reset(int cycle, long now) {
        gen = cycle;
        epoch = now;
        seq = 0;
        state = -1;
        at = -1;
    }

    // Keep the increment in the literal form used by the KitKat porter.
    private static int increment(int n) { return n + 1; }

    private void relay(Context app, int path, long now) {
        if (gen < 0 || gen != DanpungMapTheme.generation()) return;
        int rc = 0;
        try {
            String target = DanpungLane.packageFor(path == 1 ? "aa" : "cp");
            app.sendBroadcast(message(SAMPLE, target, path, gen, now)
                    .putExtra("epoch", epoch).putExtra("seq", seq).putExtra("state", state).putExtra("at", at));
        } catch (Throwable unavailable) { rc = 2; }
        log("relay", path, gen, seq, state, at < 0 ? -1 : now - at, rc);
    }

    @Override public void onReceive(Context app, Intent intent) {
        if (intent == null) return;
        int cycle = DanpungMapTheme.generation();
        try {
            long now = SystemClock.elapsedRealtime();
            if (cycle < 0 || now <= 0) return;
            String action = intent.getAction();
            if (side == 0 && OEM.equals(action)) {
                boolean inside = intent.getBooleanExtra("state", false);
                // KitKat returns the supplied default on both a missing key and a type mismatch.
                if (inside != intent.getBooleanExtra("state", true)) {
                    log("receive", 0, cycle, 0, -1, -1, 3);
                    return;
                }
                if (gen != cycle || now < epoch || now < at) reset(cycle, now);
                int next = inside ? 1 : 0;
                if (next == state || cycle != DanpungMapTheme.generation()) return;
                if (seq >= 99999999) reset(cycle, now);
                seq = increment(seq);
                at = now;
                state = next;
                log("receive", 0, gen, seq, state, 0, 0);
                relay(app, 1, now);
                relay(app, 2, now);
                // No periodic broadcasts. Replay only an observed exit,
                // with the same edge stamp and sequence, on Navi's own
                // handler. A new edge supersedes the pending replay.
                sender.removeCallbacks(this);
                if (!inside && seq > 1) sender.postDelayed(this, EXIT_RELAY_MS);
                return;
            }
            if (!(side == 0 ? READY : SAMPLE).equals(action)) return;
            int path = intent.getIntExtra("side", -1);
            long sent = intent.getLongExtra("sent", -1L);
            if (intent.getIntExtra("v", 0) != 1 || (path != 1 && path != 2) || (side != 0 && path != side)) return;
            if (cycle != intent.getIntExtra("gen", -1) || sent <= 0 || sent > now
                    || side == 0 && now - sent > DELIVERY_MS) {
                log("receive", side, cycle, 0, -1, -1, 4);
                return;
            }
            if (side == 0) {
                if (gen != cycle) reset(cycle, now);
                relay(app, path, now);
            } else {
                receive(intent, cycle, sent, now);
            }
        } catch (Throwable malformed) {
            log("receive", side, cycle, 0, -1, -1, 3);
        }
    }

    private void receive(Intent intent, int cycle, long sent, long now) {
        int n = intent.getIntExtra("seq", -1), value = intent.getIntExtra("state", -2);
        long start = intent.getLongExtra("epoch", -1L), stamp = intent.getLongExtra("at", -2L);
        boolean valid = n == 0 ? value == -1 && stamp == -1
                : n > 0 && n <= 99999999 && (value == 0 || value == 1) && stamp >= start && stamp <= sent;
        if (!valid || start <= 0 || start > sent) {
            log("receive", side, cycle, 0, -1, -1, 3);
            return;
        }
        synchronized (DanpungTunnel.class) {
            if (projection != this || cycle != DanpungMapTheme.generation()) return;
            boolean same = cycle == gen && start == epoch;
            if ((cycle == gen && start < epoch) || (same && (n <= seq || stamp < at))) {
                log("receive", side, cycle, n, value, stamp < 0 ? -1 : now - stamp, 5);
                return;
            }
            // A sender increments its counter only on an edge. The first sample
            // can be outside without any prior entry, including after restart.
            // A late subscriber can still recognize a genuine 1 -> 0 transition.
            if (same && seq > 0 && ((n - seq) & 1) != (value == state ? 0 : 1)) return;
            if (now - sent > DELIVERY_MS) {
                // A blocked receiver may miss both deliveries. Ask Navi
                // once for its current state. Never apply stale data or
                // keep requesting the same delayed response in a loop.
                if (requestedEpoch != start || requestedSeq != n) {
                    requestedEpoch = start;
                    requestedSeq = n;
                    attachProjection(side);
                }
                log("receive", side, cycle, n, value, stamp < 0 ? -1 : now - stamp, 4);
                return;
            }
            gen = cycle;
            epoch = start;
            seq = n;
            // A skipped pair of edges can return to the same state with
            // a newer timestamp. A replay with the same seq was rejected above.
            at = stamp;
            exitAt = value == 0 && n > 1 ? stamp : -1;
            state = value;
            log("receive", side, gen, seq, state, at < 0 ? -1 : now - at, 0);
        }
        Listener active = listener;
        if (active != null) active.changed(side);
    }

    static synchronized long sourceEpoch() {
        return projection == null ? -1 : projection.epoch;
    }

    static synchronized int state(long now) {
        return changedAt(now) < 0 ? -1 : projection.state;
    }

    static synchronized long changedAt(long now) {
        if (projection == null || projection.at < 0 || now < projection.at
                || projection.gen != DanpungMapTheme.generation()) return -1;
        return projection.at;
    }

    static synchronized long exitedAt(long now) {
        return changedAt(now) < 0 ? -1 : projection.exitAt;
    }

    private static void log(String event, int side, int gen, int seq, int state, long age, int rc) {
        try {
            Log.i("DanpungTheme", "tunnel v=1 ev=" + event + " side=" + side + " gen=" + gen
                    + " seq=" + seq + " state=" + state + " age=" + age + " rc=" + rc);
        } catch (Throwable ignored) { }
    }
}
