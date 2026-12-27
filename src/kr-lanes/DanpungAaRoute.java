// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DAaBridge;

import java.lang.ref.WeakReference;

/** Per-GPM route, always serialized by the existing DanpungLane monitor. */
final class DanpungAaRoute implements Runnable {
    final DanpungRouteFilter filter = new DanpungRouteFilter();
    DanpungRoutePolicy policy = DanpungRoutePolicy.current();
    DanpungNav.Snapshot confirmed;
    private WeakReference<Object> receiver;
    private String road;
    private boolean turn, distance;
    /** The waiting state has its position. Before that there is nothing to show. */
    boolean whole;
    // A late position may still need the matching turn callback. It must not
    // block the confirmed main or its approach once its timer has run out.
    private boolean detached;
    private int side, event, angle, number, meters, display, unit;
    private long pendingEpoch, pendingStep, pairUntil;
    /** First accepted position of a new GPM turn, before its Handler has drawn it. */
    private DanpungNav.Snapshot queued;
    long readyAt;
    boolean delivering;
    /** The turn on screen stands in for a NAME_CHANGE of its road. The callback below still belongs to that step. */
    boolean keeping;
    /** The NAME_CHANGE of the last kept message, or null. */
    private DanpungNav.Snapshot kept;
    /** The last confirmed distance belongs to a safety alert, not to its step. It is never a lane sample. */
    boolean foreign;
    private long scheduled;
    private int traceId, lastDecision;
    private static int sequence;

    private static final int[] FAMILY_INPUT = new int[1];
    static int family(int type) {
        return Math.max(0, DAaBridge.projection(56, FAMILY_INPUT, null, 0, type));
    }

    private static DanpungRouteFilter.Input input(DanpungNav.Snapshot s, long now, boolean position) {
        DanpungNav.Step step = s.steps.get(0);
        int type = step.type();
        return new DanpungRouteFilter.Input(now, s.routeEpoch, s.stepGeneration, family(type), type,
                position ? s.currentDistance : -1, DanpungStandard.speedNow(now), position,
                position ? s.timeForStep(0) : -1, step.roadNames.isEmpty(), s);
    }

    boolean pending() { return receiver != null && !keeping && !detached; }

    boolean buffering() { return receiver != null && !keeping && !delivering; }

    void ready(DanpungNav.Snapshot s, boolean first) {
        readyAt = s == null ? 0 : s.positionAt;
        queued = first ? s : null;
    }

    private boolean queuedTurn(long now) {
        return buffering() && queued != null && queued.routeEpoch == pendingEpoch
                && queued.stepGeneration < pendingStep && queued.positionAt == readyAt
                && queued.currentDistance == DanpungTurn.emittedMeters
                && now >= readyAt && now - readyAt <= DanpungNav.FRESH_MS;
    }

    boolean blocksDrawing(long now) {
        return pending() && !delivering && !queuedTurn(now);
    }

    void detach() {
        unschedule();
        detached = true;
    }

    /** A queued redraw still represents the last complete step. Never extend the position's lifetime. */
    DanpungNav.Snapshot drawing(Object owner, long now) {
        DanpungNav.Snapshot wire = DanpungNav.snapshot(owner, now);
        if (same(wire) && queuedTurn(now)) return queued;
        return detached && same(wire) && confirmed != null && pendingEpoch == confirmed.routeEpoch
                && now >= confirmed.positionAt && now - confirmed.positionAt <= DanpungNav.FRESH_MS
                ? confirmed : wire;
    }

    boolean same(DanpungNav.Snapshot s) {
        return s != null && pendingEpoch == s.routeEpoch && pendingStep == s.stepGeneration;
    }

    boolean change() {
        DanpungRoutePolicy next = DanpungRoutePolicy.current();
        if (policy == next) return false;
        policy = next;
        // A policy change cannot flush a late position past the new filter.
        if (pending() && !whole && next.paired) detach();
        DanpungLaneEstimate.withdraw();
        // The previous write remains a valid baseline. Keep its original
        // measurement clock, but discard every pending filter decision.
        filter.cancel();
        traceId = lastDecision = 0;
        DanpungResend.blank(DanpungGuide.AA);
        return true;
    }

    /** Raw metres to the destination, or -1. */
    private static int total(DanpungNav.Snapshot s) {
        if (s.position == null || s.position.distance == null || !s.position.distance.hasRawMeters
                || s.currentDistance < 0 || s.position.destinationEstimates.isEmpty()) return -1;
        DanpungNav.Distance d = s.position.destinationEstimates.get(0).distance;
        return d == null || !d.hasRawMeters || d.meters < s.currentDistance ? -1 : d.meters;
    }

    // Text never crosses JNI. Report only the equalities needed to compare a
    // NAME_CHANGE with the displayed receipt.
    private boolean matchingRoad(DanpungNav.Snapshot s) {
        DanpungNav.Step step = s.steps.get(0);
        String name = step.roadNames.isEmpty() ? step.instruction : step.roadNames.get(0);
        return name != null && name.trim().length() != 0 && confirmed.steps.get(0).roadNames.contains(name)
                && s.position != null && confirmed.position != null
                && s.position.destinationEstimates.size() == confirmed.position.destinationEstimates.size();
    }

    /** shown: the step the GPM manager holds, or 0. False with keeping set: the caller reads the snapshot again. */
    boolean defer(Object owner, DanpungNav.Snapshot s, int status, long now, boolean tunnel, long shown) {
        if (!DanpungNavBridge.hasCurrentMain(s)) { reset(); return false; }
        if (detached) {
            if (!same(s)) cancel();
            else if (status == DanpungNav.STATE) return true;
            else {
                detached = false;
                // Preserve a pair already in flight at a settings change only
                // within both pairing windows. Later fixes use the current policy.
                if (filter.waiting == DanpungRouteFilter.PASS && now < pairUntil
                        && now - s.stateAt < policy.pairMs) return false;
            }
        }
        DanpungRouteFilter.Input i = input(s, now, status == DanpungNav.POSITION);
        boolean kept = pending() && same(s) && turn && confirmed != null && confirmed.stepGeneration == shown;
        int action = filter.decide(i, policy, tunnel, kept, kept && matchingRoad(s),
                s.sameState(this.kept), total(s),
                queued != confirmed && queuedTurn(now) ? queued : null);
        keeping = action == DanpungRouteFilter.KEEP && DanpungNav.keepTurn(owner, confirmed);
        if (keeping) {
            unschedule();
            this.kept = s;
        } else if (action == DanpungRouteFilter.KEEP) action = DanpungRouteFilter.PASS;
        traceId = 0;
        if (DanpungLog.developer()) {
            sequence = sequence >= 99999999 ? 1 : sequence + 1;
            traceId = sequence;
            lastDecision = keeping ? DanpungRouteFilter.NAME : action;
            trace(i, 0);
        }
        if (action == DanpungRouteFilter.PASS || keeping) return false;
        if (!pending() || !same(s)) {
            turn = distance = whole = false;
            road = null;
            receiver = new WeakReference<Object>(owner);
            pendingEpoch = s.routeEpoch;
            pendingStep = s.stepGeneration;
            pairUntil = now + policy.pairMs;
        }
        if (status == DanpungNav.POSITION) { distance = false; whole = true; }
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
        keeping = turn = distance = whole = detached = false;
        road = null;
        kept = null;
    }

    void reset() {
        cancel();
        unshown();
        filter.forget();
    }

    private void unshown() {
        confirmed = null;
        foreign = false;
        filter.reset();
        ready(null, false);
        traceId = lastDecision = 0;
    }

    void unconfirmed(DanpungNav.Snapshot s, long now) {
        if (traceId != 0 && DanpungLog.developer() && DanpungNavBridge.hasCurrentMain(s))
            trace(input(s, now, s.positionFresh), 2);
        // A queued draw can fail after the next state has been buffered.
        // Its callback belongs to that next state until it gets a position.
        if (!keeping && !queuedTurn(now)) cancel();
        unshown();
    }

    void sent(DanpungNav.Snapshot s, long now) {
        if (same(s) && queuedTurn(now)) {
            // The same Handler draw can still ask for the name and the second arrow.
            if (confirmed == queued) return;
            s = queued;
        } else {
            if (detached || pending() && (!delivering || !same(s))) return;
            queued = null;
        }
        if (!DanpungNavBridge.hasCurrentMain(s)) return;
        boolean valid = s.positionFresh && s.currentDistance >= 0 && readyAt == s.positionAt
                && s.currentDistance == DanpungTurn.emittedMeters;
        if (valid) {
            foreign = filter.confirm(input(s, s.positionAt, true), policy, total(s),
                    confirmed != null && confirmed.stateAt == s.stateAt);
            confirmed = s;
        } else if (confirmed != null && (confirmed.routeEpoch != s.routeEpoch
                || confirmed.stepGeneration != s.stepGeneration)) {
            confirmed = null;
            foreign = false;
            filter.reset();
        }
        if (traceId != 0 && DanpungLog.developer()) trace(input(s, now, valid), 1);
        traceId = 0;
    }

    // GPM and Navi have different clocks. The frame belongs to this GPM
    // receiver and contains no references to a vehicle or Android service.
    private final int[] lane = new int[48];

    private void putLane(int index, long value) {
        lane[index] = (int) value;
        lane[index + 1] = (int) (value >>> 32);
    }

    private long getLane(int index) {
        return ((long) lane[index + 1] << 32) | (lane[index] & 0xffffffffL);
    }

    void publishLane(int event, int side, long now) {
        DanpungNav.Snapshot s = confirmed;
        int type = s == null || s.steps.isEmpty() ? 0 : s.steps.get(0).type();
        putLane(0, now);
        putLane(2, filter.distanceAt());
        putLane(4, s == null ? 0 : s.routeEpoch);
        putLane(6, s == null ? 0 : s.stepGeneration);
        putLane(8, s == null ? 0 : s.stateAt);
        lane[10] = DanpungStandard.speedNow(now);
        lane[11] = DanpungStandard.stood != 0 ? 1 : 0;
        lane[12] = type;
        lane[13] = event;
        lane[14] = side;
        lane[15] = s == null ? -1 : s.currentDistance;
        lane[16] = foreign ? 1 : 0;
        lane[17] = s == null ? 0 : s.steps.size();
        lane[18] = s != null && s.position != null && s.position.distance != null
                && s.position.distance.hasRawMeters ? 1 : 0;
        lane[19] = lane[17] > 1 ? s.steps.get(1).type() : 0;
        int result;
        try { result = kr.danpung.dnative.DAaBridge.nativeRouteLane(lane); }
        catch (LinkageError unavailable) { result = -1; }
        if (result != 1 || s == null) {
            if (result < 0) java.util.Arrays.fill(lane, 0);
            DanpungLaneEstimate.withdraw();
            return;
        }
        DanpungLaneEstimate.publish(s.routeEpoch, getLane(0), lane[4], lane[5] != 0, lane[6] != 0,
                lane[7], getLane(2), policy.minDelta, policy.maxDelta, policy.revision);
    }


    private void trace(DanpungRouteFilter.Input i, int sent) {
        try {
            int revision = policy == DanpungRoutePolicy.OFF ? 0 : Integer.parseInt(policy.revision.substring(0, 6), 16);
            boolean held = sent == 0 && lastDecision != DanpungRouteFilter.PASS;
            int target = sent == 2 ? -1 : held ? filter.maneuver() : i.type;
            int distance = sent == 2 ? -1 : held && !keeping ? filter.distance() : i.meters;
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
