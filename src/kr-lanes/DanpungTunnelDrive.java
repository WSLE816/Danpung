// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;

/**
 * Small output-only adapter shared by GPM and DiPO. One instance per process,
 * serialized on that app's own primary output lock. No synthetic navigation
 * messages, step changes, trip updates, lane recommendations or new leases.
 */
abstract class DanpungTunnelDrive implements DanpungTunnel.Listener, Runnable {
    private final int role;
    private final Object lock;
    private final DanpungTunnelDistance motion = new DanpungTunnelDistance();
    private WeakReference<Object> manager, service;
    private String owner;
    private int cycle, raw, published, lastMode = -1, uncertainMeters = -1;
    private long measured, source, lastRun, lastPaint, lastTrace, lastHud, cleared;
    /** The last tick at which the successor of the passed turn was still coming, or 0. ended: how its estimate ended. */
    private long waited;
    private int ended;
    private boolean scheduled, running, preparing, spent, approach, clearedNear;
    int pending = -1;
    int error;

    DanpungTunnelDrive(int path, Object gate) { role = path; lock = gate; }

    // Implemented in the app holding the actual successful output receipt.
    abstract boolean owns(Object receiver, Object cluster) throws Exception;
    abstract int[] format(int meters);
    abstract int submit(Object cluster, int[] turn, float distance, int unit, int error);
    /** Clears the passed turn. done: HUD list, HUD distance, main; -1 failed or unconfirmed, 0 not sent, 1 sent. */
    abstract void passage(Object receiver, Object cluster, int[] done) throws Exception;
    abstract void forget();
    void hudPainted(Object cluster) { }
    /** {metres, arrival time} of the phone's newest distance, even when the display does not follow it. */
    long[] phone(Object receiver, long now) { return new long[]{raw, measured}; }

    // AA alone can reuse this output path for the final ordinary turn.
    // This never sets a tunnel pulse, holds a lease or extends parser age.
    boolean allowApproach(int meters, long now) { return false; }
    /** The phone's next distance waits and replaces the passed turn within two seconds. Do not blank it before. */
    boolean replaced() { return false; }
    int nearTarget(int meters, int moved, int elapsed, int speed, int gear) { return -2; }

    static boolean enabled() {
        try { return SystemProperties.getInt("persist.danpung.tunnel", 0) == 1; }
        catch (Throwable denied) { return false; }
    }

    final boolean matches(Object receiver) {
        return receiver != null && manager != null && manager.get() == receiver;
    }

    private boolean valid(Object receiver, Object cluster, long now) throws Exception {
        return receiver != null && cluster != null && cycle >= 0 && cycle == DanpungMapTheme.generation()
                && DanpungMainOwner.current(role, owner, now) && owns(receiver, cluster);
    }

    final boolean overdue(long now, int speed) {
        // A stale or lost sample cannot justify another extension at a
        // crawl. Leave the ordinary fresh-packet and stopped windows intact.
        return spent && speed != 0 && now >= measured && now - measured > 30000L;
    }

    final boolean holding(long now) {
        return !approach && motion.inside() && live(now);
    }

    private boolean live(long now) {
        return running && !preparing && now >= lastRun && now - lastRun <= 1000L
                && cycle == DanpungMapTheme.generation() && DanpungMainOwner.current(role, owner, now);
    }

    /** The formatter can override a distance, but the timer stays disarmed
     * until the following real main write succeeds. */
    final int preview(Object receiver, boolean same, int meters, long at, int code, long now) throws Exception {
        if (meters <= 0 || meters > 1000000 || at <= 0 || at > now || (!enabled() && role != 1)) {
            cancel();
            return -1;
        }
        // A queued redraw of the same AA fix carries the original timestamp.
        // Keep the measured displacement and its timer, even past SEED_MS.
        if (approach && same && meters == raw && at == measured && matches(receiver) && live(now)
                && valid(receiver, service.get(), now) && allowApproach(meters, now)) {
            preparing = true;
            error = code;
            pending = published;
            return pending;
        }
        // An actual position always supersedes the short-turn projection.
        if (approach || preparing || !same || !matches(receiver) || !valid(receiver, service.get(), now)) cancel();
        preparing = true;
        error = code;
        pending = -1;
        if (running) {
            advance(now);
            if (running) {
                pending = motion.fix(meters, at, now);
                int mode = motion.mode(now);
                if (motion.terminal()) finish(mode, now);
                else trace(mode, now);
            }
        }
        return pending;
    }

    /** The bridge records the real receipt and geometry before calling this. */
    final void sent(Object receiver, Object cluster, int meters, long at, long now) throws Exception {
        if (!preparing || receiver == null || cluster == null || meters <= 0 || meters > 1000000
                || at <= 0 || at > now || !enabled() && !allowApproach(meters, now)) { cancel(); return; }
        preparing = false;
        cycle = DanpungMapTheme.generation();
        owner = DanpungMainOwner.activeToken(role);
        if (cycle < 0 || owner == null) { cancel(); return; }
        if (!matches(receiver)) manager = new WeakReference<Object>(receiver);
        if (service == null || service.get() != cluster) service = new WeakReference<Object>(cluster);
        if (raw != meters && at >= measured) {
            measured = at;
            raw = meters;
            spent = false;
            waited = 0;
        }
        uncertainMeters = -1;
        published = pending > 0 ? pending : meters;
        if (!approach || pending < 0) lastPaint = now;
        pending = -1;
        DanpungTunnel.listener = this;
        if (running) pulse(now);
        else arm(now);
    }

    /** OEM receiver calls this after releasing DanpungTunnel.class. */
    public final void changed(int side) {
        if (side != role) return;
        synchronized (lock) {
            try {
                if (manager == null || preparing) return;
                long now = DanpungGuide.now();
                if (approach) {
                    if (DanpungTunnel.state(now) != 1) return;
                    // Real OEM entry takes precedence. Preserve the wheel
                    // integral when the last phone update is already old.
                    if (!enabled()) { cancel(); return; }
                    approach = false;
                    source = DanpungTunnel.sourceEpoch();
                }
                if (!running) {
                    arm(now);
                    // No estimate from a passed turn: the next distance may still wait and will need the speed at once.
                    if (!running && waited == 0 && manager != null && enabled() && DanpungTunnel.state(now) == 1)
                        completed(manager.get(), service.get(), DanpungTunnelDistance.MISSING, now);
                    return;
                }
                Object receiver = manager.get(), cluster = service.get();
                if (!enabled() || !valid(receiver, cluster, now)) { cancel(); return; }
                int mode = advance(now);
                if (!running) completed(receiver, cluster, mode, now);
            } catch (Throwable unavailable) { cancel(); }
        }
    }

    private void arm(long now) throws Exception {
        if (spent || now < measured || now - measured > DanpungTunnelDistance.SEED_MS) return;
        synchronized (DanpungTunnel.class) {
            approach = DanpungTunnel.state(now) != 1;
            source = DanpungTunnel.sourceEpoch();
        }
        if (approach && !allowApproach(raw, now)) { approach = false; return; }
        if (!approach && !enabled() || !valid(manager.get(), service.get(), now)) { cancel(); return; }
        motion.start(raw, measured);
        if (motion.terminal()) { cancel(); return; }
        running = true;
        lastMode = -1;
        int mode = advance(now);
        if (!running) return;
        trace(mode, now);
        pulse(now);
    }

    private int advanceApproach(long now) {
        int gear = DanpungStandard.nearSamples(motion, measured, now);
        int target = allowApproach(raw, now)
                ? nearTarget(raw, motion.moved(), (int)(now - measured), motion.kmh(), gear) : -2;
        int mode = motion.approach(target, measured, now);
        if (mode >= DanpungTunnelDistance.MISSING) finish(mode, now);
        return mode;
    }

    private int advance(long now) {
        if (approach) return advanceApproach(now);
        long exit;
        synchronized (DanpungTunnel.class) {
            int status = DanpungTunnel.state(now);
            exit = status == 0 ? DanpungTunnel.exitedAt(now) : -1;
            if (status < 0 || status == 0 && exit < 0 || source != DanpungTunnel.sourceEpoch()) {
                finish(DanpungTunnelDistance.CANCEL, now);
                return DanpungTunnelDistance.CANCEL;
            }
        }
        motion.edge(exit);
        if (!motion.inside()) DanpungTunnel.pulse(role, 0);
        DanpungStandard.tunnelSamples(motion, now);
        int mode = motion.mode(now);
        if (motion.terminal()) finish(mode, now);
        return mode;
    }

    private void pulse(long now) {
        lastRun = now;
        if (!approach && motion.inside()) DanpungTunnel.pulse(role, now);
        if (!scheduled) scheduled = DanpungGuide.post(this, 250L);
        if (!scheduled) cancel();
    }

    public final void run() {
        synchronized (lock) {
            if (!scheduled) return;
            scheduled = false;
            try {
                long now = DanpungGuide.now();
                if (!running) {
                    if (waited != 0 && enabled() && manager != null)
                        completed(manager.get(), service.get(), ended, now);
                    return;
                }
                if (preparing || manager == null) { cancel(); return; }
                Object receiver = manager.get(), cluster = service.get();
                if (!approach && !enabled() || !valid(receiver, cluster, now)) { cancel(); return; }
                int mode = advance(now);
                if (!running) { completed(receiver, cluster, mode, now); return; }
                trace(mode, now);
                int action = motion.display(mode, published, lastPaint, now);
                if (action < 0) { cancel(); return; }
                if ((action & DanpungTunnelDistance.PAINT) != 0) {
                    int d = motion.left();
                    if (!paint(receiver, cluster, d, now)) { cancel(); return; }
                    if (uncertainMeters < 0) published = d;
                }
                if ((action & DanpungTunnelDistance.ADVANCE_CLOCK) != 0) lastPaint = now;
                pulse(now);
            } catch (Throwable unavailable) { cancel(); }
        }
    }

    private void completed(Object receiver, Object cluster, int mode, long now) throws Exception {
        if (!valid(receiver, cluster, now) || waits(mode, now) || mode != DanpungTunnelDistance.PASSAGE) return;
        // finish() leaves only a tunnel estimate spent. The clear below forgets the phone's values: read them first.
        boolean near = !spent;
        String phone = phoneFields(receiver, measured, now);
        int[] done = new int[3];
        try { passage(receiver, cluster, done); }
        finally {
            cleared = done[0] == 1 ? now : 0;
            clearedNear = near;
            hudLine(2, near, 0, phone, done[0], done[1], done[2]);
        }
    }

    /**
     * The next distance may still not be shown, because the phone contradicts it or falls back to the old one. Then the
     * passed turn has to go after all. Its successor's main can be on the way when the wait ends: allow it one more tick.
     * Until then keep the quick speed readings, or no estimate could start from the next distance and it would stand still.
     */
    private boolean waits(int mode, long now) {
        if (preparing || replaced()) waited = now;
        else if (now - waited >= 500L) waited = 0;
        if (waited == 0) return false;
        ended = mode;
        DanpungStandard.tunnelSamples(motion, now);
        if (!scheduled) scheduled = DanpungGuide.post(this, 250L);
        return scheduled;
    }

    /**
     * The first main after a clear. same: still that turn. list: an arrow was sent since the clear. GPM sends it again
     * with this main unless less than three seconds are left to the turn.
     */
    final void shownAgain(Object receiver, boolean same, boolean list, int d, long now) {
        if (cleared == 0) return;
        if (same) hudLine(3, clearedNear, d, phoneFields(receiver, cleared, now), list ? 1 : 0, 0, 1);
        cleared = 0;
    }

    private static long bounded(long value, long max) { return Math.max(0L, Math.min(max, value)); }

    private String phoneFields(Object receiver, long since, long now) {
        try {
            if (!DanpungLog.metrics()) return null;
            long[] last = phone(receiver, now);
            return " raw=" + bounded(last[0], 1000000L) + " age=" + bounded(now - since, 600000L)
                    + " heard=" + bounded(now - last[1], 600000L);
        } catch (Throwable ignored) { return null; }
    }

    /**
     * ev 1: this estimate sent a HUD distance (d as the HUD got it), 2: the computed distance reached 0 and the turn was
     * cleared, 3: its main came back, d is the HUD distance that follows. raw and heard: the phone's newest distance and
     * its age. age: since the followed distance last changed, for ev 3 since the clear.
     */
    private void hudLine(int ev, boolean near, int d, String phone, int list, int dist, int main) {
        if (phone == null) return;
        try {
            android.util.Log.i("DanpungTheme", "tunnelhud v=1 role=" + role + " ev=" + ev + " near=" + (near ? 1 : 0)
                    + " d=" + bounded(d, 1000000L) + phone + " list=" + list + " dist=" + dist + " main=" + main);
        } catch (Throwable ignored) { }
    }

    private boolean paint(Object receiver, Object cluster, int meters, long now) throws Exception {
        int[] turn = format(meters);
        if (turn == null || turn.length != 4 || turn[0] <= 0 || turn[0] == 3) return false;
        int[] shown = DanpungStandard.shown(meters, 0, DanpungStandard.rounding());
        int unit = shown == null ? 0 : shown[0];
        float distance = unit == 1 ? shown[1] / 10f : shown == null || shown[1] == 0 ? meters : shown[1];
        if (!valid(receiver, cluster, now)) return false;
        // A lost ACK may follow a successful Binder transaction. Do not replay
        // it, including when nearby samples quantize to the same display value.
        // Keep the original receipt and wait for the next distinct distance.
        int wireMeters = unit == 1 ? shown[1] * 100 : (int) distance;
        if (uncertainMeters == wireMeters) return true;
        int result = submit(cluster, turn, distance, unit, error);
        if (!valid(receiver, cluster, DanpungGuide.now())) return false;
        if (result < 0) {
            if (result != -1) return false;
            if (uncertainMeters < 0) lastMode = -1;
            uncertainMeters = wireMeters;
            trace(motion.mode(now), now);
            return true;
        }
        uncertainMeters = -1;
        if (result > 0) {
            Method local = DanpungStandard.localClearTarget(cluster);
            if (!valid(receiver, cluster, DanpungGuide.now())) return false;
            local.invoke(cluster, turn[0], turn[3], (float) turn[1], distance, 0, 0, unit, turn[2], error);
        }
        if (!valid(receiver, cluster, DanpungGuide.now())) return false;
        if (role == 1) {
            DanpungStandard.tbtAa(turn[0], turn[3], turn[1], distance, 0, 0, unit, turn[2], error);
            DanpungStandard.barAa(turn[0], turn[2]);
        } else {
            DanpungStandard.tbtCp(turn[0], turn[3], turn[1], distance, 0, 0, unit, turn[2], error);
            DanpungStandard.barCp(turn[0], turn[2]);
        }
        if (!valid(receiver, cluster, DanpungGuide.now())) return false;
        int[] hud = hud(meters);
        Class<?> n = Integer.TYPE;
        int sent = -1;
        try {
            cluster.getClass().getMethod("updateTBTSubInfo2C", n, n, n, n, n, n, n, n, n)
                    .invoke(cluster, hud[0], hud[1], hud[2], 0, 0, 0, 0, 0, 0);
            sent = 1;
        } finally {
            // Every failure, but at most one ordinary line per second.
            if (sent < 0 || now < lastHud || now - lastHud >= 1000L) {
                lastHud = now;
                hudLine(1, approach, metres(hud), phoneFields(receiver, measured, now), 0, sent, 1);
            }
        }
        if (valid(receiver, cluster, DanpungGuide.now())) hudPainted(cluster);
        return true;
    }

    final int override(long now) {
        return live(now) && published > 0 ? published : -1;
    }

    static int metres(int[] hud) { return hud[0] == 0 ? hud[2] : hud[2] * 1000 + hud[1] * 100; }

    static int[] hud(int meters) {
        int[] value = DanpungStandard.hud(meters, 0);
        return value == null ? new int[]{0, 0, meters} : value;
    }

    private void trace(int mode, long now) {
        if (lastMode == mode && now >= lastTrace && now - lastTrace < 5000L) return;
        lastMode = mode;
        lastTrace = now;
        try {
            if (DanpungLog.metrics())
                android.util.Log.i("DanpungTheme", (approach ? "nearturn v=1 role=" : "tunnelmotion v=1 role=")
                        + role + " mode=" + mode
                        + " kmh=" + motion.kmh() + " raw=" + motion.raw() + " left=" + Math.max(0, motion.left())
                        + " travel=" + motion.moved() + " inside=" + (!approach && motion.inside() ? 1 : 0)
                        + " unconfirmed=" + uncertainMeters);
        } catch (Throwable ignored) { }
    }

    private void finish(int reason, long now) {
        if (running) trace(reason, now);
        if (scheduled) {
            scheduled = false;
            try {
                if (DanpungGuide.handler != null) DanpungGuide.handler.removeCallbacks(this);
            } catch (Throwable ignored) { }
        }
        DanpungTunnel.pulse(role, 0);
        running = false;
        spent = !approach;
        approach = false;
        pending = -1;
    }

    final void cancel() {
        if (DanpungTunnel.listener == this) DanpungTunnel.listener = null;
        finish(DanpungTunnelDistance.CANCEL, DanpungGuide.now());
        preparing = spent = false;
        raw = 0;
        waited = 0;
        uncertainMeters = -1;
        measured = 0;
        manager = service = null;
        owner = null;
        forget();
    }
}
