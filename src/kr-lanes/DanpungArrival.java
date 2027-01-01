// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesCodec;
import android.os.SystemProperties;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import kr.danpung.dnative.DAaBridge;
import kr.danpung.dnative.DLanesBridge;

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

    // Only an actual final step can be continued. The total often trails the
    // step by a sample, so use the larger raw distance as the crossing target.
    private static int[] capture(DanpungAaRoute route, DanpungNav.Snapshot s, int side, long now) {
        DanpungNav.Snapshot last = route.confirmed;
        if (s == null || last == null || !s.hasPosition() || s.stepCount == 0) return null;
        int flags = (s.fresh ? 1 : 0) | (s.positionFresh ? 2 : 0)
                | (s.measured() ? 4 : 0)
                | (s.routeEpoch == last.routeEpoch ? 8 : 0) | (s.stepGeneration == last.stepGeneration ? 16 : 0)
                | (route.readyAt == s.positionAt ? 32 : 0);
        int[] input = {flags, s.type(0), s.stepCount, s.destinationCount, s.estimateCount(),
                s.currentDistance, s.arrivalTotal(),
                side, last.currentDistance, DanpungTurn.emittedMeters, (int)last.positionAt, (int)(last.positionAt >> 32)};
        return DLanesBridge.guidance(46, input, now, s.positionAt) == 1 ? input : null;
    }

    static void state(int status) {
        if (status != 2) {
            cancel();
            rerouting = status != 1;
        }
    }

    static void prepare(Object receiver, DanpungAaRoute route, DanpungNav.Snapshot current, int side, long now) {
        if (rerouting || owner != null || held != null || published || route == null || route.pending()) return;
        if (!DanpungMainOwner.explicitArrival()) return;
        int[] decision = capture(route, current, side, now);
        if (decision == null) return;
        int gen = DanpungMapTheme.generation();
        String token = DanpungMainOwner.activeToken(1);
        if (gen < 0 || token == null) return;
        owner = new WeakReference<Object>(receiver);
        at = now;
        cycle = gen;
        remaining = decision[5];
        displayed = current.currentDistance;
        symbol = decision[7];
        speed = DanpungStandard.speedNow(now);
        receipt = token;
    }

    // releaseGuidance clears four independent slots. Repainting only the main
    // after that cleared the trip and the HUD even on a successful Binder call.
    // Keep the original owner and defer the entire release, not the AA session.
    private static String lease(String receipt, int gen, long now) {
        int[] row = DLanesBridge.property(receipt, 1);
        if (row == null) return null;
        row[0] = receipt.length();
        return DLanesBridge.line(50, java.util.Arrays.copyOf(row, 128), now, gen);
    }

    static boolean defer(Object receiver, Object cluster) {
        if (held != null) return held.receiver == receiver && held.owns();
        if (owner == null || owner.get() != receiver || cluster == null || !DanpungMainOwner.explicitArrival()) return false;
        long now = DanpungGuide.now();
        if (DLanesBridge.guidance(157,new int[]{1,cycle,DanpungMapTheme.generation()},now,at) != 1
                || !DanpungMainOwner.current(1, receipt, now)) return false;
        String key = lease(receipt, cycle, now);
        if (key == null) return false;
        try {
            Method method = receiver.getClass().getDeclaredMethod("releaseGuidance");
            method.setAccessible(true);
            Held next = new Held(receiver, cluster, method, key, now);
            if (!DanpungGuide.post(next, 1L)) return false;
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
        if (releasing != null) releasing.output(Held.UNCERTAIN, releasing.receiver == receiver ? 1 : 0);
    }

    private static final class Held extends DanpungApproach implements Runnable {
        final Object receiver, cluster;
        final Method release;
        final String token;
        String key;
        private long leaseAt;
        final int generation, icon;
        private static final int START = 0, PREPARE = 1, RESULT = 2, SENT = 3, NEXT = 4,
                COMMIT = 5, UNCERTAIN = 6, RELEASED = 7, ARRIVED = 8;
        private final int[] delivery = new int[7];

        private int output(int event, int value) {
            return DLanesBridge.guidance(156,delivery,event,value);
        }

        Held(Object manager, Object target, Method method, String value, long now) {
            super("aa", now, remaining, displayed, speed);
            icon = symbol;
            if (output(START,distance()) != 1) throw new IllegalStateException();
            receiver = manager;
            cluster = target;
            release = method;
            key = value;
            leaseAt = now;
            token = receipt;
            generation = cycle;
        }

        boolean owns() {
            if (delivery[2] != 0) return false;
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
            if (DLanesBridge.guidance(157,new int[]{3,0,0},now,leaseAt) == 1) return true;
            String next = lease(token, generation, now);
            if (next == null || !owns()
                    || !key.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, ""))) return false;
            SystemProperties.set(DanpungMainOwner.ARRIVAL, next);
            key = next;
            leaseAt = now;
            return next.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, "")) && owns();
        }

        void trace(int stage, int hud) {
            try {
                trace(DanpungGuide.now(), stage, hud, 0);
            } catch (Throwable ignored) { }
        }

        // An unacknowledged Binder write can already be on the cluster.
        // Never replay it or treat it as a confirmed receipt. A later, lower
        // distance is a new event while this same owner remains valid.
        private boolean main(int type, int distance) throws Exception {
            delivery[6] = distance;
            if (output(PREPARE,type) != 1) return false;
            int side = delivery[4], error = delivery[5];
            int status = DAaBridge.submitTbt(cluster, type, side, 0f, distance, 0, 0, 0, 0, error);
            int action = output(RESULT,status);
            if (action < 0) return false;
            if (action >= 7) {
                trace(action, status);
                return action == 7 && owns();
            }
            if (!owns()) return false;
            if (action == 1) {
                Method api = DanpungStandard.localClearTarget(cluster);
                if (!owns()) return false;
                DanpungStandard.writeTurn(api, cluster, type, side, 0f, distance, 0, 0, error);
            }
            if (!owns()) return false;
            if (output(SENT,0) != 1) return false;
            DanpungStandard.tbtAa(type, side, 0f, distance, 0, 0, 0, 0, error);
            return true;
        }

        private boolean countdown(long now) throws Exception {
            int plan = plan(now, -1);
            if (plan <= 0) return plan == 0;
            int distance = distance();
            int action = output(NEXT,distance);
            if (action <= 0) return action == 0;
            if (action == 1 && !main(icon,distance)) return false;
            int commit = output(COMMIT,distance);
            if (commit != 1) return commit == 0;
            if (!owns()) return false;
            boolean hud = hudDistance(cluster, raw());
            trace(now, 6, hud ? 1 : 0, 0);
            return true;
        }

        private boolean arrived() throws Exception {
            if (!main(3, 0)) return false;
            byte[] frame = DLanesCodec.arrivalFrame(3);
            if (!owns()) return false;
            boolean hud = writeArrivalList(cluster,frame);
            boolean cleared = owns() && hudDistance(cluster, 0);
            // The HUD list is independent of the main Binder write. Keep
            // the ordinary three-second lease even when its ACK was lost.
            trace(output(ARRIVED,0), hud ? (cleared ? 2 : 1) : -1);
            return true;
        }

        public void run() {
            synchronized (DanpungLane.class) {
                if (held != this) return;
                try {
                    long now = DanpungGuide.now();
                    if (owns() && DanpungMainOwner.explicitArrival() && key.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, ""))) {
                        int action = poll(now, false, false, true);
                        if (action == SAMPLE && keepLease(now)) {
                            int frame = advance(now);
                            if ((frame & FINAL) != 0) {
                                if (arrived() && painted(true) && DanpungGuide.post(this, frame & 255)) return;
                            } else if (frame > 0 && frame < SAMPLE && painted(false)
                                    && DanpungGuide.post(this, frame) && countdown(now)) return;
                        } else if (action > 0 && action < SAMPLE && DanpungGuide.post(this, action)) return;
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
                    trace(output(RELEASED,0), 0);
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
        if (DLanesBridge.guidance(157,new int[]{2,cycle,DanpungMapTheme.generation()},now,at) != 1
                || !DanpungMainOwner.explicitArrival() || !DanpungMainOwner.current(1, receipt, now)) return;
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
