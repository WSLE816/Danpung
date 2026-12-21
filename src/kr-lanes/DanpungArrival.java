// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import kr.danpung.dnative.DAaBridge;

/** GPM only. Capture the last confirmed step before INACTIVE resets the route. */
final class DanpungArrival {
    private static WeakReference<Object> owner, releasedBy;
    private static String receipt;
    private static long at;
    private static int cycle;
    private static int remaining, displayed, symbol, speed;
    private static boolean published, rerouting;
    private static Held held;

    private DanpungArrival() { }

    static boolean enabled() {
        try { return "1".equals(SystemProperties.get("persist.danpung.arrival", "")); }
        catch (Throwable unavailable) { return false; }
    }

    // Only an actual final step can be continued. The total often trails the
    // step by a sample, so use the larger raw distance as the crossing target.
    private static int distance(DanpungNav.Snapshot s, long now) {
        if (s == null || !s.fresh || !s.positionFresh || s.position == null || s.steps.size() != 1
                || s.destinations.size() > 1 || s.position.destinationEstimates.size() > 1
                || s.position.distance == null || !s.position.distance.hasRawMeters
                || now < s.positionAt || now - s.positionAt > 2500L
                || s.currentDistance < 0 || s.currentDistance > 60
                || DanpungAaRoute.family(s.steps.get(0).type()) != DanpungRouteFilter.DESTINATION) return -1;
        if (s.position.destinationEstimates.isEmpty()) return s.currentDistance;
        DanpungNav.Distance total = s.position.destinationEstimates.get(0).distance;
        if (total == null) return s.currentDistance;
        if (!total.hasRawMeters || total.meters < 0 || total.meters > 60) return -1;
        return Math.max(s.currentDistance, total.meters);
    }

    static void state(int status) {
        if (status != 2) {
            cancel();
            rerouting = status != 1;
        }
    }

    static void prepare(Object receiver, DanpungAaRoute route, DanpungNav.Snapshot current, int side, long now) {
        if (rerouting || owner != null || held != null || published || route == null || route.pending()) return;
        if (!enabled()) return;
        int meters = distance(current, now);
        DanpungNav.Snapshot last = route.confirmed;
        if (meters < 0 || last == null
                || current.routeEpoch != last.routeEpoch || current.stepGeneration != last.stepGeneration
                || current.positionAt < last.positionAt) return;
        // INACTIVE can beat the UI thread by one position callback. Retain
        // only a recently confirmed destination, with a newer accepted raw
        // distance on that same step. An uncertain Binder write resets last.
        if (current.positionAt != last.positionAt || current.currentDistance != last.currentDistance) {
            if (route.readyAt != current.positionAt || current.positionAt == last.positionAt
                    || current.currentDistance != DanpungTurn.emittedMeters
                    || last.currentDistance < current.currentDistance || last.currentDistance > 60
                    || now - last.positionAt > 2500L) return;
        }
        int gen = DanpungMapTheme.generation();
        String token = DanpungMainOwner.activeToken(1);
        if (gen < 0 || token == null) return;
        owner = new WeakReference<Object>(receiver);
        at = now;
        cycle = gen;
        remaining = meters;
        displayed = current.currentDistance;
        symbol = side == 2 ? 113 : side == 1 ? 114 : 112;
        speed = DanpungStandard.speedNow(now);
        receipt = token;
    }

    // releaseGuidance clears four independent slots. Repainting only the main
    // after that cleared the trip and the HUD even on a successful Binder call.
    // Keep the original owner and defer the entire release, not the AA session.
    static boolean defer(Object receiver, Object cluster) {
        if (held != null) return held.receiver == receiver && held.owns();
        if (owner == null || owner.get() != receiver || cluster == null || !enabled()) return false;
        long now = DanpungGuide.now();
        if (now < at || now - at > DanpungApproach.LATE_MS || cycle != DanpungMapTheme.generation()
                || !DanpungMainOwner.current(1, receipt, now)) return false;
        String key = "H" + cycle + ";" + now + ";" + receipt;
        try {
            Method method = receiver.getClass().getDeclaredMethod("releaseGuidance");
            method.setAccessible(true);
            Held next = new Held(receiver, cluster, method, key, now);
            if (key.length() > 90 || !DanpungGuide.post(next, 1L)) return false;
            SystemProperties.set(DanpungMainOwner.ARRIVAL, key);
            if (!key.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, ""))) return false;
            held = next;
            owner = null;
            next.trace(1, 0);
            return true;
        } catch (Throwable unavailable) {
            DanpungMainOwner.cancelArrival(key);
            return false;
        }
    }

    static boolean retaining(Object receiver) {
        return held != null && held.receiver == receiver;
    }

    static boolean ending(Object receiver) {
        return retaining(receiver) || owner != null && owner.get() == receiver;
    }

    static void beforeBegin(Object receiver) {
        if (held != null && (held.receiver == receiver || !DanpungNavBridge.retired(receiver))) cancel();
    }

    private static Held releasing;

    static void uncertain(Object receiver) {
        if (releasing != null && releasing.receiver == receiver) releasing.uncertain = true;
    }

    private static final class Held extends DanpungApproach implements Runnable {
        final Object receiver, cluster;
        final Method release;
        final String token;
        String key;
        private long leaseAt;
        final int generation, icon;
        int lastMain, uncertainDistance = -1;
        boolean uncertain, superseded;

        Held(Object manager, Object target, Method method, String value, long now) {
            super("aa", now, remaining, displayed, speed);
            icon = symbol;
            lastMain = mainDistance(display);
            receiver = manager;
            cluster = target;
            release = method;
            key = value;
            leaseAt = now;
            token = receipt;
            generation = cycle;
        }

        boolean owns() {
            if (superseded) return false;
            try {
                if (DanpungNavBridge.cluster(receiver) != cluster) return false;
            } catch (Throwable unavailable) { return false; }
            return generation == DanpungMapTheme.generation()
                    && DanpungMainOwner.current(1, token, DanpungGuide.now())
                    && !DanpungGuide.clearSuperseded(DanpungGuide.AA);
        }

        // Navi's compass veto must expire promptly if GPM dies. Only a
        // live, moving approach may renew it, using the original receipt.
        private boolean keepLease(long now) {
            if (now - leaseAt <= LIMIT_MS) return true;
            String next = "H" + generation + ";" + now + ";" + token;
            if (next.length() > 90 || !owns()
                    || !key.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, ""))) return false;
            SystemProperties.set(DanpungMainOwner.ARRIVAL, next);
            key = next;
            leaseAt = now;
            return next.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, "")) && owns();
        }

        void trace(int stage, int hud) {
            try {
                if (DanpungLog.developer()) DanpungLane.note("aa", "arrival v=2 stage=" + stage
                        + " elapsed=" + (DanpungGuide.now() - requested) + " target=" + meters
                        + " travelled=" + progress / 3600L + " kmh=" + observedSpeed
                        + " stop_ms=" + stoppedMs + " parked=" + (parked ? 1 : 0) + " hud=" + hud);
            } catch (Throwable ignored) { }
        }

        // An unacknowledged Binder write can already be on the cluster.
        // Never replay it or treat it as a confirmed receipt. A later, lower
        // distance is a new event while this same owner remains valid.
        private boolean main(int type, int distance) throws Exception {
            int side = type == 3 ? 0 : 65535;
            int error = type == 3 ? -1 : 0;
            int status = DAaBridge.submitTbt(cluster, type, side, 0f, distance, 0, 0, 0, 0, error);
            if (status < 0) {
                if (status != -1) {
                    superseded = true; // power generation changed; no stale release either
                    trace(8, status);
                    return false;
                }
                uncertainDistance = distance;
                trace(7, status);
                return owns();
            }
            if (!owns()) return false;
            if (status > 0) {
                Method api = DanpungStandard.localClearTarget(cluster);
                if (!owns()) return false;
                api.invoke(cluster, type, side, 0f, (float) distance, 0, 0, 0, 0, error);
            }
            if (!owns()) return false;
            uncertainDistance = -1;
            DanpungStandard.tbtAa(type, side, 0f, distance, 0, 0, 0, 0, error);
            return true;
        }

        private boolean countdown(long now) throws Exception {
            int raw = nextDistance(now);
            if (raw < 0) return true;
            int distance = mainDistance(raw);
            if (uncertainDistance == distance) return true; // same rounded value
            if (distance != lastMain && !main(icon, distance)) return false;
            if (uncertainDistance >= 0) return true; // keep both slots until a distinct update
            lastMain = distance;
            if (!owns()) return false;
            boolean hud = hudDistance(cluster, raw);
            if (DanpungLog.developer()) DanpungLane.note("aa", "arrival v=2 stage=6 elapsed=" + (now - requested)
                    + " target=" + meters + " travelled=" + progress / 3600L + " kmh=" + observedSpeed
                    + " step=" + display + " left=" + raw + " main=" + distance + " hud=" + (hud ? 1 : 0));
            return true;
        }

        private boolean arrived() throws Exception {
            if (!main(3, 0) || !owns()) return false;
            boolean hud = DanpungResend.arrivalList(cluster, 3);
            boolean cleared = owns() && hudDistance(cluster, 0);
            // The HUD list is independent of the main Binder write. Keep
            // the ordinary three-second lease even when its ACK was lost.
            trace(uncertainDistance < 0 ? 2 : 9, hud ? (cleared ? 2 : 1) : -1);
            return true;
        }

        public void run() {
            synchronized (DanpungLane.class) {
                if (held != this) return;
                try {
                    long now = DanpungGuide.now();
                    if (owns() && enabled() && key.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, ""))) {
                        if (shown < 0 && approaching(now) && keepLease(now)) {
                            boolean done = advance(now);
                            painted = true;
                            if (done && arrived()) shown = DanpungGuide.now();
                            else if (!done && approaching(now) && DanpungGuide.post(this, 100L) && countdown(now)) return;
                        }
                        if (shown >= 0) {
                            long elapsed = DanpungGuide.now() - shown;
                            if (elapsed >= 0 && elapsed < SHOW_MS
                                    && DanpungGuide.post(this, Math.min(100L, SHOW_MS - elapsed))) return;
                        }
                    }
                } catch (Throwable unavailable) { trace(4, 0); }
                finish();
            }
        }

        void finish() {
            if (held != this) return;
            held = null;
            try {
                if (owns()) {
                    // Re-enter only after disarming. The original owner checks
                    // and OEM cleanup run once, including the two F2 blanks.
                    releasing = this;
                    release.invoke(receiver);
                    trace(uncertain ? 4 : 3, 0);
                } else trace(5, 0);
            } catch (Throwable failure) { trace(4, 0); }
            finally {
                releasing = null;
                DanpungMainOwner.cancelArrival(key);
            }
        }
    }

    // A receiver without a usable release callback keeps the original handover.
    static void released(Object receiver) {
        if (owner == null || owner.get() != receiver) return;
        owner = null;
        long now = DanpungGuide.now();
        if (now < at || now - at > 2000L || cycle != DanpungMapTheme.generation()
                || !enabled() || !DanpungMainOwner.current(1, receipt, now)) return;
        published = DanpungMainOwner.publishArrival(DanpungMainOwner.AA, cycle, remaining,
                displayed, symbol, speed, receipt);
        if (published) releasedBy = new WeakReference<Object>(receiver);
        else cancel();
    }

    static void stopped(Object receiver, int live) {
        // GPM follows a real INACTIVE with NATIVE focus -> stop(0). The
        // arrival has already moved to Navi. A live stop cannot create one.
        if (live == 0 && published && releasedBy != null && releasedBy.get() == receiver) return;
        cancel();
    }

    static void cancel() {
        if (held != null) held.finish();
        releasedBy = null;
        owner = null;
        if (published) DanpungMainOwner.cancelArrival(receipt);
        receipt = null;
        published = false;
    }
}
