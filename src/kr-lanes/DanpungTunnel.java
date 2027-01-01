// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import kr.danpung.dnative.DLanesBridge;

/** A map observation, independent of GPS reception, guidance, theme and HVAC settings.
 * Navi owns the transition time. A late GPM/DiPO subscription asks for the same
 * sample by protected broadcast, including on builds where Navi cannot write sys.*.
 * Receiver callbacks are serialized on the Navi handler or the projection main looper.
 */
final class DanpungTunnel extends BroadcastReceiver implements Runnable {
    private static final String OEM = "com.mnsoft.navi.notify.tunnel.enter_state";
    private static final String READY = "kr.danpung.action.TUNNEL_READY";
    private static final String SAMPLE = "kr.danpung.action.TUNNEL_SAMPLE";
    private static DanpungTunnel navi, projection;
    // The two readers live in separate app processes. Navi never loads
    // a projection-specific owner or takes its output lock.
    interface Listener { void changed(int side); }
    static volatile Listener listener;
    // A reader only keeps the current main while its vehicle sampler is
    // alive. This is not a deadline on an OEM entry or on a route.
    private static final int[] pulses = new int[4];

    static void pulse(int role, long now) {
        synchronized (pulses) { DLanesBridge.guidance(148,pulses,now,role); }
    }

    static boolean tracking(int role, long now) {
        synchronized (pulses) {
            if (DLanesBridge.guidance(148,pulses,now,-(long)role) != 1) return false;
        }
        return DanpungMainOwner.ownsActive(role);
    }

    private final int side;
    private final Context source;
    private final Handler sender;
    private boolean listening, scheduled;
    // tunnel_relay.rs owns words 0..11. Only unpack intent fields into
    // words 12..22. Navi's Handler and the projection monitor serialize them.
    private final int[] sample = new int[23];

    private long time(int i) { return ((long)sample[i+1] << 32) | (sample[i] & 0xffffffffL); }
    private void time(int i, long t) { sample[i] = (int)t; sample[i+1] = (int)(t >>> 32); }

    private int update(int op, int cycle, long now, long sent) {
        sample[12] = cycle;
        sample[13] = side;
        return DLanesBridge.guidance(op,sample,now,sent);
    }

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
            DanpungMapTheme.event(0, 0, generation, 0, -1, -1, 0);
        } catch (Throwable unavailable) {
            // A failed READY registration still permits live edges. Never relax permission.
            DanpungMapTheme.event(0, 0, generation, 0, -1, -1, 1);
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
        DanpungMapTheme.event(0, side, DanpungMapTheme.generation(), 0, -1, -1, 1);
    }

    @Override public void run() {
        int cycle = DanpungMapTheme.generation();
        try {
            long now = SystemClock.elapsedRealtime();
            if (side == 0) {
                if (navi != this || update(150, cycle, now, 0) != 1) return;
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
                DanpungMapTheme.event(0, side, cycle, 0, -1, -1, 0);
            }
            if (cycle < 0 || now <= 0) return;
            app.sendBroadcast(message(READY, DanpungTrapBar.NAVI, side, cycle, now));
            DanpungMapTheme.event(2, side, cycle, 0, -1, -1, 0);
        } catch (Throwable unavailable) {
            DanpungMapTheme.event(listening ? 2 : 0, side, cycle, 0, -1, -1, listening ? 2 : 1);
        }
    }

    private static Intent message(String action, String pkg, int path, int cycle, long now) {
        return new Intent(action).setPackage(pkg).addFlags(DanpungTrapBar.FLAG_RECEIVER_REGISTERED_ONLY)
                .putExtra("v", 1).putExtra("side", path).putExtra("gen", cycle).putExtra("sent", now);
    }

    private void relay(Context app, int path, long now) {
        int gen = sample[0], seq = sample[1], state = sample[2];
        long epoch = time(3), at = time(5);
        if (gen < 0 || gen != DanpungMapTheme.generation()) return;
        int rc = 0;
        try {
            String target = DanpungLane.packageFor(path == 1 ? "aa" : "cp");
            app.sendBroadcast(message(SAMPLE, target, path, gen, now)
                    .putExtra("epoch", epoch).putExtra("seq", seq).putExtra("state", state).putExtra("at", at));
        } catch (Throwable unavailable) { rc = 2; }
        DanpungMapTheme.event(3, path, gen, seq, state, at < 0 ? -1 : now - at, rc);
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
                    DanpungMapTheme.event(1, 0, cycle, 0, -1, -1, 3);
                    return;
                }
                if (cycle != DanpungMapTheme.generation()) return;
                sample[18] = inside ? 1 : 0;
                int result = update(151, cycle, now, 0);
                if (result <= 0) return;
                DanpungMapTheme.event(1, 0, sample[0], sample[1], sample[2], 0, 0);
                relay(app, 1, now);
                relay(app, 2, now);
                sender.removeCallbacks(this);
                if (result > 1) sender.postDelayed(this, result);
                return;
            }
            if (!(side == 0 ? READY : SAMPLE).equals(action)) return;
            int path = intent.getIntExtra("side", -1);
            long sent = intent.getLongExtra("sent", -1L);
            int rc;
            synchronized (DanpungTunnel.class) {
                if (side != 0 && (projection != this || cycle != DanpungMapTheme.generation())) return;
                sample[14] = path;
                sample[15] = intent.getIntExtra("v", 0);
                sample[16] = intent.getIntExtra("gen", -1);
                sample[17] = intent.getIntExtra("seq", -1);
                sample[18] = intent.getIntExtra("state", -2);
                time(19, intent.getLongExtra("epoch", -1L));
                time(21, intent.getLongExtra("at", -2L));
                rc = update(152, cycle, now, sent);
                if (rc < 0 || rc == 1) return;
                if (rc == 6) attachProjection(side);
                if (side != 0 || rc != 0) {
                    DanpungMapTheme.event(1, side, cycle, sample[17], sample[18], time(21), sample[15]);
                }
            }
            if (rc != 0) return;
            if (side == 0) relay(app, path, now);
            else {
                Listener active = listener;
                if (active != null) active.changed(side);
            }
        } catch (Throwable malformed) {
            DanpungMapTheme.event(1, side, cycle, 0, -1, -1, 3);
        }
    }

    static synchronized long sourceEpoch() {
        return projection == null ? -1 : projection.time(3);
    }
    static synchronized int projectionState(long now) {
        return changedAt(now) < 0 ? -1 : projection.sample[2];
    }
    static synchronized long changedAt(long now) {
        if (projection == null || projection.update(153,DanpungMapTheme.generation(),now,0) != 1) return -1;
        return projection.time(5);
    }
    static synchronized long exitedAt(long now) {
        return changedAt(now) < 0 ? -1 : projection.time(7);
    }
}
