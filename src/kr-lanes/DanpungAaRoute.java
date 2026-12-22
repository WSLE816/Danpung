// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.lang.ref.WeakReference;

/** Per-GPM route, always serialized by the existing DanpungLane monitor. */
final class DanpungAaRoute implements Runnable {
    final DanpungRouteFilter filter = new DanpungRouteFilter();
    DanpungRoutePolicy policy = DanpungRoutePolicy.current();
    DanpungNav.Snapshot confirmed;
    private WeakReference<Object> receiver;
    private String road;
    private boolean turn, distance;
    private int side, event, angle, number, meters, display, unit;
    private long pendingEpoch, pendingStep;
    long readyAt;
    boolean delivering;
    private long scheduled;
    private int traceId, lastDecision;
    private static int sequence;

    static int family(int type) {
        if (type == 2) return DanpungRouteFilter.RENAME;
        if (type >= 39 && type <= 42) return DanpungRouteFilter.DESTINATION;
        if (type >= 3 && type <= 26 || type >= 30 && type <= 35 || type >= 43 && type <= 46)
            return DanpungRouteFilter.TURN;
        return DanpungRouteFilter.OTHER;
    }

    private static DanpungRouteFilter.Input input(DanpungNav.Snapshot s, long now, boolean position) {
        int type = s.steps.get(0).type();
        return new DanpungRouteFilter.Input(now, s.routeEpoch, s.stepGeneration, family(type), type,
                position ? s.currentDistance : -1, DanpungStandard.speedNow(now), position);
    }

    boolean pending() { return receiver != null; }

    boolean same(DanpungNav.Snapshot s) {
        return s != null && pendingEpoch == s.routeEpoch && pendingStep == s.stepGeneration;
    }

    boolean change() {
        DanpungRoutePolicy next = DanpungRoutePolicy.current();
        if (policy == next) return false;
        policy = next;
        DanpungLaneEstimate.withdraw();
        // The previous write remains a valid baseline. Keep its original
        // measurement clock, but discard every pending filter decision.
        filter.cancel();
        traceId = lastDecision = 0;
        DanpungResend.blank(DanpungGuide.AA);
        return true;
    }

    boolean defer(Object owner, DanpungNav.Snapshot s, int status, long now) {
        if (!DanpungNavBridge.hasCurrentMain(s)) { reset(); return false; }
        DanpungRouteFilter.Input i = input(s, now, status == DanpungNav.POSITION);
        int action = filter.decide(i, policy);
        traceId = 0;
        if (DanpungLog.developer()) {
            sequence = sequence >= 99999999 ? 1 : sequence + 1;
            traceId = sequence;
            lastDecision = action;
            trace(i, 0);
        }
        if (action == DanpungRouteFilter.PASS) return false;
        if (!pending() || !same(s)) {
            turn = distance = false;
            road = null;
            receiver = new WeakReference<Object>(owner);
            pendingEpoch = s.routeEpoch;
            pendingStep = s.stepGeneration;
        }
        if (status == DanpungNav.POSITION) distance = false;
        if (schedule(now)) return true;
        // No runnable means there is no bounded presentation delay available.
        filter.cancel();
        return false;
    }

    private boolean schedule(long now) {
        if (scheduled != 0 && scheduled <= filter.deadline) return true;
        unschedule();
        scheduled = filter.deadline;
        if (DanpungGuide.post(this, Math.max(1L, scheduled - now))) return true;
        scheduled = 0;
        return false;
    }

    private void unschedule() {
        if (scheduled == 0) return;
        scheduled = 0;
        try {
            if (DanpungGuide.handler != null) DanpungGuide.handler.removeCallbacks(this);
        } catch (Throwable unavailable) { }
    }

    public void run() {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            scheduled = 0;
            Object owner = receiver == null ? null : receiver.get();
            if (owner == null) { cancel(); return; }
            if (now < filter.deadline && policy == DanpungRoutePolicy.current() && schedule(now)) return;
            DanpungNavBridge.resume(owner, this, now);
        }
    }

    void rememberTurn(DanpungNav.Snapshot s, String name, int hand, int ev, int ang, int no) {
        if (same(s) && DanpungNavBridge.hasCurrentMain(s)
                && DanpungNavBridge.nativeMatches(s.steps.get(0).type(), ev, hand)) {
            turn = true;
            road = name; side = hand; event = ev; angle = ang; number = no;
        }
    }

    void rememberDistance(DanpungNav.Snapshot s, int m, int b, int u) {
        if (same(s) && s.currentDistance >= 0 && s.currentDistance == m) {
            distance = true;
            meters = m; display = b; unit = u;
        }
    }

    // Re-enter the genuine GPM callbacks with exactly the validated original arguments.
    // The short synchronous delivery scope is separate from wire transport suppression.
    void deliver(Object owner, boolean needTurn, boolean includeDistance) throws Exception {
        delivering = true;
        try {
            if (needTurn && turn) owner.getClass().getMethod("onNextTurn", String.class, Integer.TYPE,
                    Integer.TYPE, Integer.TYPE, Integer.TYPE).invoke(owner, road, side, event, angle, number);
            if (includeDistance && distance) owner.getClass().getMethod("onNextTurnDistance",
                    Integer.TYPE, Integer.TYPE, Integer.TYPE).invoke(owner, meters, display, unit);
        } finally {
            delivering = false;
            cancel();
        }
    }

    void cancel() {
        unschedule();
        filter.cancel();
        receiver = null;
        turn = distance = false;
        road = null;
    }

    void reset() {
        cancel();
        confirmed = null;
        filter.reset();
        readyAt = 0;
        traceId = lastDecision = 0;
    }

    void unconfirmed(DanpungNav.Snapshot s, long now) {
        if (traceId != 0 && DanpungLog.developer() && DanpungNavBridge.hasCurrentMain(s))
            trace(input(s, now, s.positionFresh), 2);
        reset();
    }

    void sent(DanpungNav.Snapshot s, long now) {
        // Some receivers write synchronously from the deferred distance
        // callback. Only that same step can claim a receipt inside delivery.
        if (!DanpungNavBridge.hasCurrentMain(s) || pending() && (!delivering || !same(s))) return;
        boolean valid = s.positionFresh && s.currentDistance >= 0 && readyAt == s.positionAt
                && s.currentDistance == DanpungTurn.emittedMeters;
        if (valid) {
            confirmed = s;
            filter.confirm(input(s, s.positionAt, true));
        } else if (confirmed != null && (confirmed.routeEpoch != s.routeEpoch
                || confirmed.stepGeneration != s.stepGeneration)) {
            confirmed = null;
            filter.reset();
        }
        if (traceId != 0 && DanpungLog.developer()) trace(input(s, now, valid), 1);
        traceId = 0;
    }

    void publishLane(int event, int side, long now) {
        DanpungNav.Snapshot s = confirmed;
        int type = s == null || s.steps.isEmpty() ? 0 : s.steps.get(0).type();
        // The exit angle belongs to the turn icon. Before entering the
        // roundabout the relevant approach is straight. Exit-only, unknown
        // and arrival events do not supply an approach direction.
        boolean straight = type == 36 || type >= 32 && type <= 35 || type == 43 || type == 45;
        if (s == null || s.position == null || s.position.distance == null
                || !s.position.distance.hasRawMeters || s.currentDistance <= 0 || s.routeEpoch <= 0
                || !DanpungNavBridge.nativeMatches(type, event, side)
                || (!straight && (event < 3 || event > 9 || (side != 1 && side != 2)))
                || now < filter.distanceAt() || now - filter.distanceAt() > DanpungNav.HOLD_MS) {
            DanpungLaneEstimate.withdraw();
            return;
        }
        // A second turn without an independently measured separation is ambiguous.
        if (s.steps.size() > 1 && family(s.steps.get(1).type()) == DanpungRouteFilter.TURN) {
            DanpungLaneEstimate.withdraw();
            return;
        }
        int direction = straight ? DanpungLane.FAM_S : event == 6 ? DanpungLane.FAM_U
                : side == 2 ? DanpungLane.FAM_R : DanpungLane.FAM_L;
        // Keep, ramp and fork instructions may require early lane selection.
        boolean through = straight || type >= 5 && type <= 12;
        DanpungLaneEstimate.publish(s.routeEpoch, s.stepGeneration, direction, through, s.currentDistance,
                filter.distanceAt(), policy.minDelta, policy.maxDelta, policy.revision);
    }

    private void trace(DanpungRouteFilter.Input i, int sent) {
        try {
            int revision = policy == DanpungRoutePolicy.OFF ? 0 : Integer.parseInt(policy.revision.substring(0, 6), 16);
            boolean held = sent == 0 && lastDecision != DanpungRouteFilter.PASS;
            int target = sent == 2 ? -1 : held ? filter.maneuver() : i.type;
            int distance = sent == 2 ? -1 : held ? filter.distance() : i.meters;
            long at = filter.distanceAt();
            int age = at < 0 || i.at < at ? -1 : (int)Math.min(600000L, i.at - at);
            int delay = held ? (int)Math.min(15000L, Math.max(0L, filter.deadline - i.at)) : 0;
            DanpungLane.note("aa", "navfilter v=1 seq=" + traceId + " rev=" + revision
                    + " step=" + (i.step % 100000000L) + " type=" + DanpungStandard.clamp(i.type, 0, 65535)
                    + " base=" + DanpungStandard.clamp(i.meters, -1, 10000000)
                    + " target=" + DanpungStandard.clamp(target, -1, 65535)
                    + " view=" + DanpungStandard.clamp(distance, -1, 10000000)
                    + " age=" + age + " kmh=" + DanpungStandard.clamp(i.speed, -1, 510)
                    + " wait=" + delay + " why=" + lastDecision + " tx=" + sent);
        } catch (Throwable ignored) { }
    }
}
