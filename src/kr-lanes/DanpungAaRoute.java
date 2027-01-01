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
    // libDAA owns callback flags, the active reservation and its first deadline.
    private final int[] flow=new int[4];
    private static final int CANCEL=1, SUSPEND=2, REJOIN=3, BEGIN=4, KEEP_ROAD=5, RECEIVE=6,
            TURN=7, DISTANCE=8, DELIVER=9, CHECK=10, POLICY_CHANGE=11, RENDERED=12;
    private int advance(int op,int flags,long now){
        return DAaBridge.projection(209,flow,null,now,op|(flags<<8));
    }
    private boolean has(int bit){return (flow[0]&bit)!=0;}
    boolean whole(){return has(8);}
    boolean keeping(){return has(32);}
    boolean delivering(){return has(64);}
    void begin(){
        if(delivering())cancel();
        else advance(BEGIN,0,0);
    }
    private int side, event, angle, number, meters, display, unit;
    private long pendingEpoch, pendingStep;
    /** First accepted position of a new GPM turn, before its Handler has drawn it. */
    private DanpungNav.Snapshot queued;
    long readyAt;
    /** The NAME_CHANGE of the last kept message, or null. */
    private DanpungNav.Snapshot kept;
    /** The last confirmed distance belongs to a safety alert, not to its step. It is never a lane sample. */
    boolean foreign;
    private long scheduled;
    private int traceId, lastDecision;
    private static int sequence;

    boolean pending() { return has(128); }
    int ticket() { return flow[1]; }

    boolean rendered(int saved, Object owner, String token) {
        int proof=bit(receiver!=null&&receiver.get()==owner)
                |(bit(token!=null&&token.equals(DanpungMainOwner.activeToken(1)))<<1);
        if(advance(RENDERED,proof,saved)==1)return true;
        if(saved==ticket())cancel();
        return false;
    }

    boolean buffering() { return has(256); }

    void clearReady() { receipt(0, null); }
    void receipt(long at, DanpungNav.Snapshot step) { readyAt = at; queued = step; }

    private static final int DRAW_QUEUE = 2, DRAW_CONFIRMED = 4, IGNORE_SENT = 8, BLOCK = 16,
            KEEP = 32, USE_QUEUED = 64, CANCEL_FAILED = 128;
    private static int bit(boolean value) { return value ? 1 : 0; }
    private static int decide(int op, long now, long aux, int... facts) {
        return DAaBridge.projection(op, facts, null, now, aux);
    }

    // One receiver-local numeric frame, serialized by DanpungLane.class.
    private final int[] window = new int[34];

    private void capture(int at, DanpungNav.Snapshot s) {
        window[at] = s == null ? 0 : s.positionFresh ? 3 : 1;
        if (s == null) return;
        window[at+1] = s.currentDistance;
        put(window, at+2, s.routeEpoch);
        put(window, at+4, s.stepGeneration);
        put(window, at+6, s.positionAt);
    }

    private int view(DanpungNav.Snapshot s, long now, long shown) {
        window[0] = flow[0];
        window[1] = bit(receiver != null);
        window[2] = DanpungTurn.emittedMeters;
        window[3] = bit(queued == confirmed);
        put(window, 4, pendingEpoch);
        put(window, 6, pendingStep);
        put(window, 8, readyAt);
        capture(10, s);
        capture(18, queued);
        capture(26, confirmed);
        int plan = decide(152, now, shown, window);
        return plan < 0 ? IGNORE_SENT | BLOCK | CANCEL_FAILED : plan;
    }

    // An empty queue owns no callback. Only an actual pending receiver
    // can withhold a stock draw, including while a JNI call is unavailable.
    boolean blocksDrawing(long now) {
        return receiver != null && (view(null,now,0) & BLOCK) != 0;
    }

    void detach() {
        unschedule();
        advance(SUSPEND,0,0);
    }

    DanpungNav.Snapshot drawing(Object owner, long now) {
        DanpungNav.Snapshot wire = DanpungNav.snapshot(owner, now);
        int plan = view(wire, now, 0);
        return (plan & DRAW_QUEUE) != 0 ? queued : (plan & DRAW_CONFIRMED) != 0 ? confirmed : wire;
    }

    boolean same(DanpungNav.Snapshot s) {
        return s != null && pendingEpoch == s.routeEpoch && pendingStep == s.stepGeneration;
    }

    boolean change() {
        DanpungRoutePolicy next = DanpungRoutePolicy.current();
        if (policy == next) return false;
        policy = next;
        // A policy change cannot flush a late position past the new filter.
        if(advance(POLICY_CHANGE,bit(next.paired),0)==1)detach();
        DanpungLaneEstimate.withdraw();
        // The previous write remains a valid baseline. Keep its original
        // measurement clock, but discard every pending filter decision.
        filter.cancel();
        traceId = lastDecision = 0;
        DanpungResend.blank(DanpungGuide.AA);
        return true;
    }

    // Text never crosses JNI. Report only the equalities needed to compare a
    // NAME_CHANGE with the displayed receipt.
    private boolean matchingRoad(DanpungNav.Snapshot s) {
        String name = s.label(0, s.roadCount(0)==0 ? -1 : 0);
        return decide(159, 0, 0, bit(name != null && name.trim().length() != 0),
                bit(confirmed.containsRoad(name)),
                s.estimateCount(),
                confirmed.estimateCount()) == 1;
    }

    /** shown: the step the GPM manager holds, or 0. False with keeping set: the caller reads the snapshot again. */
    boolean defer(Object owner, DanpungNav.Snapshot s, int status, long now, boolean tunnel, long shown) {
        if (!DanpungNavBridge.hasCurrentMain(s)) { reset(); return false; }
        if(has(16)){
            int resume = decide(153, now, s.stateAt, bit(same(s)), status, filter.waiting,
                    policy.pairMs, flow[2], flow[3]);
            if (resume < 0 || resume == 1) cancel();
            else if (resume == 2) return true;
            else {
                advance(REJOIN,0,0);
                if ((resume & 8) != 0) return false;
            }
        }
        int speed = DanpungStandard.speedNow(now);
        int plan = view(s, now, shown);
        boolean kept = (plan & KEEP) != 0;
        int action = filter.decide(s, status, now, speed, policy, tunnel, kept, kept && matchingRoad(s),
                s.sameState(this.kept),
                (plan & USE_QUEUED) != 0 ? queued : null);
        if(action==DanpungRouteFilter.KEEP&&DanpungNav.keepTurn(owner,confirmed)){
            advance(KEEP_ROAD,0,0);
            unschedule();
            this.kept = s;
        } else if (action == DanpungRouteFilter.KEEP) action = DanpungRouteFilter.PASS;
        traceId = 0;
        if (DanpungLog.developer()) {
            int[] record = {sequence, bit(keeping()), action};
            lastDecision = decide(166, now, 0, record);
            traceId = sequence = record[0];
            trace(s, now, speed, status == DanpungNav.POSITION, 0);
        }
        if (action == DanpungRouteFilter.PASS || keeping()) return false;
        int receive = decide(156, now, 0, bit(pending()), bit(same(s)), status);
        if (receive < 0) { cancel(); return false; }
        int change=advance(RECEIVE,receive|(policy.pairMs<<2),now);
        if(change<0){cancel();return false;}
        if(change==1){
            road = null;
            receiver = new WeakReference<Object>(owner);
            pendingEpoch = s.routeEpoch;
            pendingStep = s.stepGeneration;
        }
        if (schedule(now)) return true;
        // No runnable means there is no bounded presentation delay available.
        filter.cancel();
        return false;
    }

    private boolean schedule(long now) {
        int delay = decide(158, now, filter.deadline, (int) scheduled, (int)(scheduled >>> 32));
        if (delay < 0) return false;
        if (delay == 0) return true;
        unschedule();
        scheduled = filter.deadline;
        if (DanpungGuide.post(this, delay)) return true;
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
                && DanpungNavBridge.nativeMatches(s.type(0), ev, hand)) {
            advance(TURN,0,0);
            road = name; side = hand; event = ev; angle = ang; number = no;
        }
    }

    void rememberDistance(DanpungNav.Snapshot s, int m, int b, int u) {
        if (decide(157, 0, 0, bit(same(s)), s == null ? -1 : s.currentDistance, m) == 1) {
            advance(DISTANCE,0,0);
            meters = m; display = b; unit = u;
        }
    }

    // Re-enter the genuine GPM callbacks with exactly the validated original arguments.
    // The short synchronous delivery scope is separate from wire transport suppression.
    boolean deliver(Object owner, boolean needTurn, boolean includeDistance) throws Exception {
        String token=includeDistance?DanpungMainOwner.activeToken(DanpungMainOwner.AA):null;
        int flags=bit(needTurn)|(bit(includeDistance)<<1)|(bit(receiver!=null&&receiver.get()==owner)<<2);
        int plan=advance(DELIVER,flags,0);
        if(plan<0)return false;
        int serial=flow[1];
        try {
            if((plan&1)!=0)owner.getClass().getMethod("onNextTurn",String.class,Integer.TYPE,
                    Integer.TYPE,Integer.TYPE,Integer.TYPE).invoke(owner,road,side,event,angle,number);
            if((plan&2)!=0){
                int proof=bit(receiver!=null&&receiver.get()==owner)|
                        (bit(token!=null&&token.equals(DanpungMainOwner.activeToken(DanpungMainOwner.AA)))<<1);
                if(advance(CHECK,proof,serial)!=1)return false;
                owner.getClass().getMethod("onNextTurnDistance",Integer.TYPE,Integer.TYPE,Integer.TYPE)
                        .invoke(owner,meters,display,unit);
            }
            return serial==flow[1];
        } catch(Exception error) {
            if(serial!=flow[1])return false;
            throw error;
        } finally {
            // A synchronous OEM callback can install a newer reservation.
            if(serial==flow[1])cancel();
        }
    }

    void cancel() {
        unschedule();
        filter.cancel();
        receiver = null;
        advance(CANCEL,0,0);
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
        clearReady();
        traceId = lastDecision = 0;
    }

    void unconfirmed(DanpungNav.Snapshot s, long now) {
        if (traceId != 0 && DanpungLog.developer() && DanpungNavBridge.hasCurrentMain(s))
            trace(s, now, DanpungStandard.speedNow(now), s.positionFresh, 2);
        // A queued draw can fail after the next state has been buffered.
        // Its callback belongs to that next state until it gets a position.
        if ((view(null, now, 0) & CANCEL_FAILED) != 0) cancel();
        unshown();
    }

    void sent(DanpungNav.Snapshot s, long now) {
        int view = view(s, now, 0);
        if ((view & IGNORE_SENT) != 0) return;
        if ((view & DRAW_QUEUE) != 0) s = queued;
        else queued = null;
        if (!DanpungNavBridge.hasCurrentMain(s)) return;
        int commit = (view >>> 8) & 3;
        boolean valid = commit == 1;
        if (valid) {
            foreign = filter.confirm(s, policy, confirmed != null && confirmed.stateAt == s.stateAt);
            confirmed = s;
        } else if (commit == 2) {
            confirmed = null;
            foreign = false;
            filter.reset();
        }
        if (traceId != 0 && DanpungLog.developer()) trace(s, now, DanpungStandard.speedNow(now), valid, 1);
        traceId = 0;
    }

    // GPM and Navi have different clocks. The frame belongs to this GPM
    // receiver and contains no references to a vehicle or Android service.
    private final int[] lane = new int[48];

    private static void put(int[] words, int index, long value) {
        words[index] = (int) value;
        words[index + 1] = (int) (value >>> 32);
    }

    private long getLane(int index) {
        return ((long) lane[index + 1] << 32) | (lane[index] & 0xffffffffL);
    }

    void publishLane(int event, int side, long now) {
        DanpungNav.Snapshot s = confirmed;
        int type = s == null || s.stepCount == 0 ? 0 : s.type(0);
        put(lane, 0, now);
        put(lane, 2, filter.distanceAt());
        put(lane, 4, s == null ? 0 : s.routeEpoch);
        put(lane, 6, s == null ? 0 : s.stepGeneration);
        put(lane, 8, s == null ? 0 : s.stateAt);
        lane[10] = DanpungStandard.speedNow(now);
        lane[11] = DanpungStandard.stood != 0 ? 1 : 0;
        lane[12] = type;
        lane[13] = event;
        lane[14] = side;
        lane[15] = s == null ? -1 : s.currentDistance;
        lane[16] = foreign ? 1 : 0;
        lane[17] = s == null ? 0 : s.stepCount;
        lane[18] = s != null && s.measured() ? 1 : 0;
        lane[19] = lane[17] > 1 ? s.type(1) : 0;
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


    private void trace(DanpungNav.Snapshot s, long now, int speed, boolean position, int sent) {
        try {
            int revision = policy.trace;
            long at = filter.distanceAt(), until = filter.deadline;
            String line = DAaBridge.record(103, traceId, revision, (int) (s.stepGeneration % 100000000L),
                    s.type(0), position ? s.currentDistance : -1, speed, lastDecision, sent, bit(keeping()), filter.maneuver(),
                    filter.distance(), (int) now, (int) (now >>> 32), (int) at, (int) (at >>> 32),
                    (int) until, (int) (until >>> 32));
            if (line != null) DanpungLane.note("aa", line);
        } catch (Throwable ignored) { }
    }
}
