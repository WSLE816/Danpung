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
    private long measured, source, lastRun, lastPaint, lastTrace;
    private boolean scheduled, running, preparing, spent, approach;
    int pending = -1;
    int error;

    DanpungTunnelDrive(int path, Object gate) { role = path; lock = gate; }

    // Implemented in the app holding the actual successful output receipt.
    abstract boolean owns(Object receiver, Object cluster) throws Exception;
    abstract int[] format(int meters);
    abstract int submit(Object cluster, int[] turn, float distance, int unit, int error);
    abstract void passage(Object receiver, Object cluster) throws Exception;
    abstract void forget();
    void hudPainted(Object cluster) { }

    // AA alone can reuse this output path for the final ordinary turn.
    // This never sets a tunnel pulse, holds a lease or extends parser age.
    boolean allowApproach(int meters, long now) { return false; }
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
        }
        uncertainMeters = -1;
        published = pending > 0 ? pending : meters;
        lastPaint = now;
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
                if (!running) { arm(now); return; }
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
        running = true;
        lastMode = -1;
        int mode = advance(now);
        if (!running) return;
        trace(mode, now);
        pulse(now);
    }

    private int advanceApproach(long now) {
        long elapsed = now - measured;
        int gear = DanpungStandard.nearSamples(motion, measured, now);
        // Allow the normal background sampler to acquire its first sample.
        if (elapsed >= 0 && elapsed < DanpungTunnelDistance.SPEED_MS && motion.kmh() < 0)
            return DanpungTunnelDistance.PHONE;
        int target = elapsed < 0 || elapsed > 600000L || !allowApproach(raw, now)
                || motion.mode(now) == DanpungTunnelDistance.MISSING ? -2
                : nearTarget(raw, motion.moved(), (int)elapsed, motion.kmh(), gear);
        if (target == -1) return DanpungTunnelDistance.PHONE;
        if (target > 0 && target == motion.left())
            return motion.kmh() == 0 ? DanpungTunnelDistance.STOP : DanpungTunnelDistance.DRIVE;
        int why = target == 0 ? DanpungTunnelDistance.PASSAGE : DanpungTunnelDistance.CANCEL;
        finish(why, now);
        return why;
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
                if (!running || preparing || manager == null) { cancel(); return; }
                long now = DanpungGuide.now();
                Object receiver = manager.get(), cluster = service.get();
                if (!approach && !enabled() || !valid(receiver, cluster, now)) { cancel(); return; }
                int mode = advance(now);
                if (!running) { completed(receiver, cluster, mode, now); return; }
                trace(mode, now);
                // Keep a regular display cadence even when the phone owns a
                // frame. Do not generate writes to advance that cadence.
                if (mode == DanpungTunnelDistance.PHONE && now - lastPaint >= 500L) lastPaint = now;
                int d = motion.left();
                if ((mode == DanpungTunnelDistance.DRIVE || mode == DanpungTunnelDistance.STOP)
                        && d > 0 && (now - lastPaint >= 500L || motion.kmh() == 0 && d != published)) {
                    if (d != published && !paint(receiver, cluster, d, now)) { cancel(); return; }
                    if (now - lastPaint >= 500L) lastPaint = now;
                    if (uncertainMeters < 0) published = d;
                }
                pulse(now);
            } catch (Throwable unavailable) { cancel(); }
        }
    }

    private void completed(Object receiver, Object cluster, int mode, long now) throws Exception {
        if (mode == DanpungTunnelDistance.PASSAGE && valid(receiver, cluster, now))
            passage(receiver, cluster);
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
        cluster.getClass().getMethod("updateTBTSubInfo2C", n, n, n, n, n, n, n, n, n)
                .invoke(cluster, hud[0], hud[1], hud[2], 0, 0, 0, 0, 0, 0);
        if (valid(receiver, cluster, DanpungGuide.now())) hudPainted(cluster);
        return true;
    }

    final int override(long now) {
        return live(now) && published > 0 ? published : -1;
    }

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
        uncertainMeters = -1;
        measured = 0;
        manager = service = null;
        owner = null;
        forget();
    }
}
