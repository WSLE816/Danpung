package kr.danpung;

import kr.danpung.dnative.DAaBridge;
import kr.danpung.dnative.DLanesBridge;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Connects complete AA semantic messages to the existing cluster lane API.
 * No raw packet, instruction, address or road text is logged or persisted.
 * The legacy main-turn stream remains independent: an estimate for semantic
 * step zero must never overwrite a later main turn's distance.
 */
public final class DanpungNavBridge {
    private static final WeakHashMap<Object, Output> OUTPUTS = new WeakHashMap<Object, Output>();
    /** Weak, bounded tombstones: late standalone lane callbacks cannot restart an ended owner. */
    private static final WeakHashMap<Object, Boolean> RETIRED_LEGACY = new WeakHashMap<Object, Boolean>();
    private static WeakReference<Object> activeReceiver;
    private static WeakReference<Object> activeMainReceiver;
    /** The last GpmNaviTBTManager that delivered an AA turn or distance (the stop() target before SOUND_ON). */
    private static WeakReference<Object> lastReceiver;
    private static Method inactiveNumber;
    private static Object inactiveStatus;
    
    // These are a consistency guard, not a replacement maneuver conversion.
    // Oracle SHA256: 707c822350484f69b369f6d1ca1fa894270d23e797278cd81f8f4fd45625844a.
    private static final int[] NATIVE_EVENT = {0,14,2,3,3,3,3,4,4,5,5,6,6,3,3,7,7,7,7,7,7,3,3,8,8,9,9,10,10,10,
            13,13,13,13,13,13,14,16,16,19,19,19,19,13,13,13,13,16,16,16,16};
    private static final int[] NATIVE_SIDE = {3,3,3,1,2,1,2,1,2,1,2,1,2,1,2,1,2,1,2,1,2,1,2,1,2,1,2,1,2,3,
            3,2,2,2,1,1,3,3,3,3,3,1,2,3,2,3,2,3,3,3,3};
    private static final class Output {
        // 타입은 private으로 유지하고 Java 7 대상 빌드의 생성자 접근용 합성 클래스를 피한다.
        Output() { }

        WeakReference<Object> cluster;
        byte[] sent;
        long at;
        boolean rich;
        long epoch, stepGeneration;
        boolean semanticReady, semanticSlot, firstMainPending;
        int event, side;
        boolean mainOwned, mainBlocked, pendingMain, holding;
         
        int moving, kmh = -1;
         
        long awaitAt;
        DanpungLegacyLanes.Result legacy;
        long legacyEpoch, legacyGeneration, legacyAt;
        boolean legacyOnly, legacyRetired;
    }
     
    static final long AWAIT_MS = 200L;
    private static final int MAX_COUNT = 99999999;
    private static final long SESSION_LINE_MS = 10000L;
    private static int protoMajor = -1, protoMinor = -1;
    private static boolean protoSeen, initSeen;
    private static int initChannel, initInterval, initType, initWidth, initHeight, initDepth;
    private static int protoGeneration = -1, initGeneration = -1;
    private static int sessionId, stateCount, positionCount, laneStates, maxLanes, maxSteps, maxDestinations, maxPositionDestinations;
    private static int legacyTurns, legacyDistances, statusCount, lastStatus = -1;
    private static boolean transportOpen, sessionDirty;
    private static long sessionLineAt;
    private static boolean sessionLineValid;

    private DanpungNavBridge() { }

    /** L1: GalReceiver.versionResponseCallback. The meaning of the two integers is presumed. */
    public static void version(int major, int minor) {
        try {
            synchronized (DanpungNavBridge.class) {
                protoMajor = DanpungStandard.clamp(major, -1, 65535);
                protoMinor = DanpungStandard.clamp(minor, -1, 65535);
                protoSeen = true;
            }
            if (DanpungLog.on()) {
                synchronized (DanpungNavBridge.class) { protoGeneration = DanpungLog.generation(); }
                DanpungLane.note("aa", protoLine());
            }
        } catch (Throwable ignored) { }
    }

    /** L1: NavigationStatus.init arguments as called, with the enum as its wire number. */
    public static void navInit(int channel, long handle, int interval, Object type, int width, int height, int depth) {
        DanpungLaneOffer.attachAa(null);
        try {
            int number = -1;
            try {
                number = ((Integer) type.getClass().getMethod("getNumber").invoke(type)).intValue();
            } catch (Throwable ignored) { }
            synchronized (DanpungNavBridge.class) {
                initChannel = DanpungStandard.clamp(channel, -1, 255);
                initInterval = DanpungStandard.clamp(interval, -1, 65535);
                initType = DanpungStandard.clamp(number, -1, 255);
                initWidth = DanpungStandard.clamp(width, -1, 65535);
                initHeight = DanpungStandard.clamp(height, -1, 65535);
                initDepth = DanpungStandard.clamp(depth, -1, 255);
                initSeen = true;
            }
            if (DanpungLog.on()) {
                synchronized (DanpungNavBridge.class) { initGeneration = DanpungLog.generation(); }
                DanpungLane.note("aa", initLine());
            }
        } catch (Throwable ignored) { }
    }

    /** L1: GalReceiver.startNavigationStatus. Each call is a new diagnostic session. */
    public static void navStart() {
        DLanesBridge.sessionStart();
        DanpungLaneOffer.attachAa(null);
        
        try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { }
        try {
            int id;
            boolean on = DanpungLog.on();
            long now = on ? DanpungGuide.now() : 0L;
            String[] pending = null;
            synchronized (DanpungNavBridge.class) {
                // The ended session's rate-limited counts have no later callback to carry them.
                if (on && sessionDirty) pending = takeSession(now);
                sessionId = sessionId >= MAX_COUNT ? 1 : sessionId + 1;
                id = sessionId;
                stateCount = 0; positionCount = 0; laneStates = 0; maxLanes = 0; maxSteps = 0; maxDestinations = 0; maxPositionDestinations = 0;
                legacyTurns = 0; legacyDistances = 0; statusCount = 0; lastStatus = -1;
                transportOpen = false; sessionDirty = false; sessionLineValid = false;
            }
            noteSession(pending);
            if (on) DanpungLane.note("aa", "navstart v=1 sid=" + id);
        } catch (Throwable ignored) { }
    }

    /** L2: NavigationStatus.navigationStatusCallback, the status the head unit receives. */
    public static void navStatus(int status) {
        try {
            if (status == 2) {
                DLanesBridge.sessionEnd();
                // Route end (NAVIGATION_STATUS_INACTIVE): clear remembered AA turn/distance/AR hold,
                
                // even when diagnostic logging is off. Preserve Output.mainOwned for clearMain()/stopped().
                synchronized (DanpungLane.class) {
                    DanpungTurn.reset("navstatus-2");
                    DanpungResend.session(DanpungGuide.AA);
                    DanpungNav.endAll();
                    for (Output out : OUTPUTS.values()) {
                        if (out == null) continue;
                        out.pendingMain = false;
                        out.semanticReady = false;
                        out.semanticSlot = false;
                        out.awaitAt = 0L;
                        out.holding = false;
                    }
                    DanpungGuide.AA.richHeld = false;
                }
            }
            if (!DanpungLog.on()) return;
            synchronized (DanpungNavBridge.class) {
                statusCount = count(statusCount);
                lastStatus = DanpungStandard.clamp(status, -1, 255);
                sessionDirty = true;
            }
            sessionLine(DanpungGuide.now());
        } catch (Throwable ignored) { }
    }

    private static int count(int value) { return value >= MAX_COUNT ? MAX_COUNT : value + 1; }

    private static synchronized String protoLine() {
        return "navproto v=1 major=" + protoMajor + " minor=" + protoMinor;
    }

    private static synchronized String initLine() {
        return "navinit v=1 channel=" + initChannel + " interval=" + initInterval + " type=" + initType
                + " width=" + initWidth + " height=" + initHeight + " depth=" + initDepth;
    }

    /** L2 observation on every transport control event; never reaches a routing decision. */
    private static void sessionEvent(Object receiver, int event, long now) {
        try {
            if (!DanpungLog.on()) return;
            if (event == DanpungNav.COMMIT) sessionCommit(DanpungNav.diagnostics(receiver));
            synchronized (DanpungNavBridge.class) {
                if (event == DanpungNav.BEGIN || event == DanpungNav.INVALID) transportOpen = true;
                else if (event == DanpungNav.END) transportOpen = false;
                else return;
            }
            if (event == DanpungNav.END) sessionLine(now);
        } catch (Throwable ignored) { }
    }

    private static synchronized void sessionCommit(DanpungNav.Diagnostics d) {
        if (d == null) return;
        sessionDirty = true;
        if (d.kind != DanpungNav.STATE_KIND) {
            positionCount = count(positionCount);
            maxPositionDestinations = Math.max(maxPositionDestinations, Math.min(d.destinationFields, 65535));
            return;
        }
        stateCount = count(stateCount);
        int lanes = 0;
        for (DanpungNav.StepShape step : d.steps) lanes = Math.max(lanes, step.laneFields);
        if (lanes > 0) laneStates = count(laneStates);
        maxLanes = Math.max(maxLanes, Math.min(lanes, 65535));
        maxSteps = Math.max(maxSteps, Math.min(d.stepFields, 65535));
        maxDestinations = Math.max(maxDestinations, Math.min(d.destinationFields, 65535));
    }

    /** L2: an OEM turn or distance callback outside BEGIN..END did not come from 0x8006/7. */
    private static void legacyCallback(boolean distance, long now) {
        try {
            if (!DanpungLog.on()) return;
            synchronized (DanpungNavBridge.class) {
                if (transportOpen) return;
                if (distance) legacyDistances = count(legacyDistances); else legacyTurns = count(legacyTurns);
                sessionDirty = true;
            }
            sessionLine(now); // a phone sending only legacy kinds never reaches END
        } catch (Throwable ignored) { }
    }

    /** At most one line per 10 s, only after a change. Remembered L1 values are replayed once per log start. */
    private static void sessionLine(long now) {
        String[] lines;
        synchronized (DanpungNavBridge.class) {
            if (!sessionDirty) return;
            if (sessionLineValid && now >= sessionLineAt && now - sessionLineAt < SESSION_LINE_MS) return;
            lines = takeSession(now);
        }
        noteSession(lines);
    }

    /** Caller holds the class lock: the pending L1 replay and counters in emission order, built exactly once. */
    private static String[] takeSession(long now) {
        String proto = null, init = null;
        int generation = DanpungLog.generation();
        if (protoSeen && protoGeneration != generation) { protoGeneration = generation; proto = protoLine(); }
        if (initSeen && initGeneration != generation) { initGeneration = generation; init = initLine(); }
        sessionDirty = false; sessionLineValid = true; sessionLineAt = now;
        return new String[] {proto, init, "navsession v=1 sid=" + sessionId + " state=" + stateCount
                + " position=" + positionCount + " lanestate=" + laneStates + " maxlanes=" + maxLanes
                + " maxsteps=" + maxSteps + " maxdest=" + maxDestinations + " maxposdest=" + maxPositionDestinations + " lturn=" + legacyTurns
                + " ldist=" + legacyDistances + " status=" + statusCount + " last=" + lastStatus};
    }

    /** Outside the class lock, as every other note here. */
    private static void noteSession(String[] lines) {
        if (lines == null) return;
        for (String line : lines) if (line != null) DanpungLane.note("aa", line);
    }

    /** First hook in GPM.onNextTurn. False means the OEM method must return. */
    public static boolean in(Object receiver, String text, int side, int event, int angle, int number) {
        synchronized (DanpungLane.class) {
            noteReceiver(receiver);
            long now = DanpungGuide.now();
            boolean consumedLegacy = false;
            try {
                if (DanpungNav.isEvent(event)) {
                    boolean wasSuppressed = DanpungNav.suppressLegacy(receiver, now);
                    int status = DanpungNav.accept(receiver, text, side, event, angle, number, now);
                    sessionEvent(receiver, event, now);
                    if (event == DanpungNav.END && wasSuppressed) {
                        DanpungTurn.richEnd();
                        Output output = OUTPUTS.get(receiver);
                        if (output != null && output.pendingMain) {
                            if (!output.semanticReady) blockMain(receiver, output);
                            output.pendingMain = false;
                        }
                    }
                    if (status == DanpungNav.STATE || status == DanpungNav.POSITION) {
                        DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
                        if (snapshot != null && snapshot.fresh && render(receiver, snapshot, now)) {
                            Output output = OUTPUTS.get(receiver);
                            if (status == DanpungNav.STATE) {
                                output.semanticReady = false; output.semanticSlot = false;
                                if (output.epoch != snapshot.routeEpoch || output.stepGeneration != snapshot.stepGeneration)
                                    output.firstMainPending = true;
                                
                                // the same step resumes after FRESH_MS of silence before the hold beat; a real session
                                // end releases through clearMain, stopped() and end0, a new step through identity/rise.
                                output.epoch = snapshot.routeEpoch; output.stepGeneration = snapshot.stepGeneration;
                                // The OEM main slot always shows step 0 (the phone's native callback describes it),
                                // even when a later fork is the semantic primary: [STRAIGHT, SLIGHT_RIGHT] keeps the
                                // straight arrow and its distance instead of the previous turn's arrow.
                                output.pendingMain = hasCurrentMain(snapshot);
                                // The native callback must confirm this current slot before a queued
                                // OEM refresh can expose old fields as if they belonged to the new step.
                                if (output.pendingMain) output.mainBlocked = true;
                                // No native main for step 0 (empty, UNKNOWN or unsupported): blank the previous
                                // turn now, even if a later step carries a valid maneuver.
                                else blockMain(receiver, output);
                            }
                            DanpungNav.armSuppression(receiver, now);
                        } else {
                            if (snapshot == null || !snapshot.fresh) trace(receiver, now, 0, 0, 0);
                            invalidate(receiver);
                        }
                    } else if (status == DanpungNav.REJECTED) {
                        if (event == DanpungNav.COMMIT) trace(receiver, now, 0, 0, 0);
                        invalidate(receiver);
                    }
                    return false; // transport control is never an OEM maneuver
                }
                legacyCallback(false, now);
                if (event == DanpungTurn.EV_LANES) {
                    consumedLegacy = true;
                    legacy(receiver, text, now);
                    return false; // Never reopen the original side-based lane encoder.
                }
                if (DanpungNav.suppressLegacy(receiver, now)) {
                    if (event == DanpungTurn.EV_DUMP) {
                        DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
                        if (hasCurrentMain(snapshot)) {
                            // Preserve the existing estimator's source tag, without
                            // forwarding or persisting the raw NAVDUMP contents.
                            DanpungTurn.in(receiver, text != null && text.startsWith("P ") ? "P " : "S ",
                                    side, event, angle, number);
                        }
                        return false;
                    }
                    // Ahead-turn/HUD records keep their original route through OEM code.
                    if (event >= 0x20) return true;
                    DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
                    boolean pass = snapshot == null || hasCurrentMain(snapshot)
                            && nativeMatches(snapshot.steps.get(0).type(), event, side);
                    traceMain(receiver, snapshot, event, side, pass ? 1 : 2, now);
                    return pass;
                }
                expire(now);
                return true;
            } catch (Throwable failure) {
                trace(receiver, now, 4, 0, 3);
                invalidate(receiver);
                return !DanpungNav.isEvent(event) && !consumedLegacy;
            }
        }
    }

    /** First hook in GPM.onNextTurnDistance, before the legacy A/B estimator. */
    public static boolean distance(Object receiver) {
        synchronized (DanpungLane.class) {
            noteReceiver(receiver);
            try {
                long now = DanpungGuide.now();
                legacyCallback(true, now);
                if (!DanpungNav.suppressLegacy(receiver, now)) return true;
                DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
                if (hasCurrentMain(snapshot)) {
                    Output output = OUTPUTS.get(receiver);
                    boolean pass = output != null && output.semanticReady && output.semanticSlot
                            && output.epoch == snapshot.routeEpoch && output.stepGeneration == snapshot.stepGeneration
                            && DanpungTurn.richDistance(output.event, output.side);
                    traceMain(receiver, snapshot, output == null ? -1 : output.event,
                            output == null ? 0 : output.side, pass ? 5 : 6, now);
                    return pass;
                }
                traceMain(receiver, snapshot, -1, 0, 6, now);
                return snapshot == null;
            } catch (Throwable ignored) { return true; }
        }
    }

    static Object cluster(Object receiver) throws Exception {
        Field field = receiver.getClass().getDeclaredField("mClusterService");
        field.setAccessible(true);
        return field.get(receiver);
    }

    static boolean render(Object receiver, DanpungNav.Snapshot snapshot, long now) throws Exception {
        DLanesBridge.sessionStart();
        DLanesBridge.sessionHealthy();
        Object cluster = cluster(receiver);
        if (cluster == null) { trace(receiver, now, 0, 0, 0); return false; }
        int index = snapshot.laneIndex();
        byte[] frame = index < 0 ? DanpungLane.clearFrame(null) : frame(snapshot.steps.get(index));
        boolean unrepresentable = frame == null;
        if (unrepresentable) frame = DanpungLane.clearFrame(null);
        Output output = OUTPUTS.get(receiver);
        if (output == null) {
            if (OUTPUTS.size() >= DanpungNav.MAX_RECEIVERS) {
                trace(receiver, now, frame[1] == 0 ? 1 : 2, 0, 0);
                return false;
            }
            output = new Output(); OUTPUTS.put(receiver, output);
        }
        boolean useLegacy = index < 0 && output.legacy != null && output.legacy.present
                && output.legacyEpoch == snapshot.routeEpoch && output.legacyGeneration == snapshot.stepGeneration
                && now >= output.legacyAt && now - output.legacyAt <= DanpungNav.FRESH_MS;
        if (useLegacy) frame = output.legacy.frame();
        else if (index >= 0 || output.legacyEpoch != snapshot.routeEpoch
                || output.legacyGeneration != snapshot.stepGeneration || now < output.legacyAt
                || now - output.legacyAt > DanpungNav.FRESH_MS) output.legacy = null;
        boolean ownerChanged = activeReceiver == null || activeReceiver.get() != receiver
                || output.cluster == null || output.cluster.get() != cluster
                || DanpungGuide.phoneSuperseded(DanpungGuide.AA);
        Object previous = activeReceiver == null ? null : activeReceiver.get();
        if (previous != null && previous != receiver) retireLegacy(previous);
        RETIRED_LEGACY.remove(receiver); // A complete validated semantic update is a fresh owner boundary.
        output.legacyOnly = false; output.legacyRetired = false;
        output.cluster = new WeakReference<Object>(cluster);
        activeReceiver = new WeakReference<Object>(receiver);
        output.rich = true; // failure cleanup must release an ownership claim made below
        if (ownerChanged) DanpungGuide.richClaim(cluster);
        int meters = useLegacy || unrepresentable ? -1 : snapshot.distanceForStep(index);
        int arrow = index < 0 || unrepresentable ? 0 : recommendedArrow(snapshot.steps.get(index));
        int side = arrow == 2 || arrow == 3 || arrow == 4 ? 2 : arrow >= 5 && arrow <= 8 ? 1 : 0;
        DanpungGuide.rich(cluster, frame[1] & 255, side, arrow, meters);
        byte[] send = DanpungLane.aaGate(cluster, frame);
        int diagnosticOutput = send == null ? 0 : 2;
        if (send != null && (ownerChanged || output.sent == null || !same(output.sent, send))) {
            send(cluster, send);
            output.sent = send.clone();
            diagnosticOutput = 1;
        }
        output.rich = true; output.at = now; output.moving = 0; output.kmh = -1;
        if (output.holding) {
            output.holding = false;
            traceMain(receiver, snapshot, -1, 0, 9, now);
        }
        DanpungLane.decision("aa", "rich lanes=" + (frame[1] & 255) + " step=" + index
                + " primary=" + snapshot.primaryIndex() + " lane_m=" + meters,
                " epoch=" + snapshot.routeEpoch + " generation=" + snapshot.stateGeneration);
        trace(receiver, now, unrepresentable ? 3 : frame[1] == 0 ? 1 : 2,
                send == null ? 2 : 1, diagnosticOutput);
        return true;
    }

    /** Diagnostics are observations only; failure must never alter navigation or suppression. */
    private static void trace(Object receiver, long now, int frame, int gate, int output) {
        try {
            if (!DanpungLog.on()) return;
            DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            DanpungLane.note("aa", diagnosticLine(d, snapshot, frame, gate, output));
            String lane = laneLine(d, snapshot);
            if (lane != null) DanpungLane.note("aa", lane);
        } catch (Throwable ignored) { }
    }

    /** Strictly consume every phone legacy lane callback, inside and outside a rich callback scope. */
    private static void legacy(Object receiver, String text, long now) throws Exception {
        expire(now);
        DanpungLegacyLanes.Result result = DanpungLegacyLanes.parse(text);
        DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
        Output out = OUTPUTS.get(receiver);
        boolean rich = snapshot != null && snapshot.fresh;
        boolean selected = legacyAllowed(receiver, out) && (!rich || snapshot.laneIndex() < 0);
        int sent = 0;
        if (selected) {
            try {
                if (rich && out != null) {
                    out.legacy = result.valid ? result : null;
                    out.legacyEpoch = snapshot.routeEpoch; out.legacyGeneration = snapshot.stepGeneration;
                    out.legacyAt = now;
                    sent = render(receiver, snapshot, now) ? 1 : 2;
                } else if (!rich) {
                    sent = result.present ? independentLegacy(receiver, result, now)
                            : clearIndependentLegacy(receiver, out, false);
                }
            } catch (Exception failure) {
                sent = 3; traceLegacy(receiver, result, true, sent); throw failure;
            }
        }
        traceLegacy(receiver, result, selected, sent);
    }

    private static void retireLegacy(Object receiver) {
        Output out = OUTPUTS.get(receiver);
        if (out != null) { out.legacyRetired = true; out.legacy = null; }
        if (receiver != null && (RETIRED_LEGACY.containsKey(receiver)
                || RETIRED_LEGACY.size() < DanpungNav.MAX_RECEIVERS)) RETIRED_LEGACY.put(receiver, Boolean.TRUE);
    }

    private static boolean legacyAllowed(Object receiver, Output out) {
        if (receiver == null || (out != null && out.legacyRetired) || RETIRED_LEGACY.containsKey(receiver)) return false;
        Object active = activeReceiver == null ? null : activeReceiver.get();
        if (active != null && active != receiver) return false;
        // Do not evict a tombstone to admit an unproven late callback. A validated
        // semantic update may still establish a new receiver via render().
        return active == receiver || out != null || RETIRED_LEGACY.size() < DanpungNav.MAX_RECEIVERS;
    }

    /** Standalone legacy has explicit arrows but no reliable recommendation or distance provenance. */
    private static int independentLegacy(Object receiver, DanpungLegacyLanes.Result result, long now) throws Exception {
        if (DanpungGuide.clearSuperseded(DanpungGuide.AA)) { retireLegacy(receiver); return 2; }
        Object cluster = cluster(receiver);
        if (cluster == null) return 2;
        DLanesBridge.sessionStart();
        DLanesBridge.sessionHealthy();
        Output out = OUTPUTS.get(receiver);
        if (out == null) {
            if (OUTPUTS.size() >= DanpungNav.MAX_RECEIVERS) return 2;
            out = new Output(); OUTPUTS.put(receiver, out);
        }
        boolean ownerChanged = activeReceiver == null || activeReceiver.get() != receiver
                || out.cluster == null || out.cluster.get() != cluster;
        if (ownerChanged) DanpungGuide.richClaim(cluster);
        DanpungGuide.rich(cluster, result.laneCount, 0, 0, -1);
        byte[] frame = DanpungLane.aaGate(cluster, result.frame());
        if (frame == null) return 2;
        try {
            if (ownerChanged || out.sent == null || !same(out.sent, frame)) send(cluster, frame);
        } catch (Exception failure) {
            // aaGate updates metadata before the API call; do not leave a false
            // newly-owned frame behind, or erase a frame this receiver never sent.
            if (out.sent == null || DanpungLane.lanes(out.sent) == 0) {
                DanpungGuide.richInvalidate(cluster);
                DanpungGuide.sent(DanpungGuide.AA, cluster, 0);
            }
            throw failure;
        }
        out.sent = frame.clone(); out.cluster = new WeakReference<Object>(cluster);
        out.legacy = result; out.legacyAt = now; out.at = now;
        out.legacyEpoch = 0; out.legacyGeneration = 0;
        out.rich = false; out.legacyOnly = true; out.holding = false;
        activeReceiver = new WeakReference<Object>(receiver);
        return 1;
    }

    /** Empty/invalid/expired standalone data can clear only this receiver's successfully sent strip. */
    private static int clearIndependentLegacy(Object receiver, Output out, boolean retire) throws Exception {
        if (retire) retireLegacy(receiver);
        if (out == null || !out.legacyOnly) return 0;
        out.legacy = null;
        if (activeReceiver == null || activeReceiver.get() != receiver) {
            out.legacyOnly = false;
            if (retire) DLanesBridge.sessionEnd();
            return 2;
        }
        if (DanpungGuide.clearSuperseded(DanpungGuide.AA)) {
            out.legacyOnly = false; out.sent = null; activeReceiver = null;
            retireLegacy(receiver);
            DLanesBridge.sessionEnd();
            return 2;
        }
        Object cluster = out.cluster == null ? null : out.cluster.get();
        if (cluster == null || out.sent == null || DanpungLane.lanes(out.sent) == 0) {
            out.legacyOnly = false;
            if (retire) DLanesBridge.sessionEnd();
            return 0;
        }
        DanpungGuide.richInvalidate(cluster);
        byte[] clear = DanpungLane.aaGate(cluster, DanpungLane.clearFrame(out.sent));
        if (clear == null) {
            if (retire) DLanesBridge.sessionEnd();
            return 2;
        }
        send(cluster, clear);
        out.sent = clear.clone(); out.legacyOnly = false;
        if (retire) {
            activeReceiver = null;
            if (!out.mainOwned && !out.mainBlocked && !out.pendingMain && !out.semanticSlot) OUTPUTS.remove(receiver);
            DLanesBridge.sessionEnd();
        }
        return 1;
    }

    private static void traceLegacy(Object receiver, DanpungLegacyLanes.Result r, boolean selected, int output) {
        try {
            if (!DanpungLog.on()) return;
            DanpungLane.note("aa", "navlegacy v=2 seq=" + diagnosticSequence(DanpungNav.diagnostics(receiver))
                    + " status=" + r.status + " reason=" + r.reason + " lanes=" + r.laneCount
                    + " dirs=" + r.directionCount + " preferred=" + r.preferredLanes
                    + " recommended=" + r.recommendedDirections + " ambiguous=" + r.ambiguousLanes
                    + " selected=" + (selected ? 1 : 0) + " output=" + output);
        } catch (Throwable ignored) { }
    }

    /** Numeric/enum/count grammar only: no packet, instruction, address, road, CRC or content hash. */
    static String diagnosticLine(DanpungNav.Diagnostics d, DanpungNav.Snapshot snapshot,
                                 int frame, int gate, int output) {
        StringBuilder b = new StringBuilder("navdiag v=1 seq=");
        b.append(diagnosticSequence(d));
        b.append(" kind=").append(d == null ? 0 : d.kind);
        b.append(" bytes=").append(d == null ? 0 : d.length);
        b.append(" scan=").append(d == null ? DanpungNav.DIAG_UNAVAILABLE : d.scanStatus);
        b.append(" parse=").append(d == null ? 0 : d.parseStatus);
        b.append(" level=").append(d == null ? -1 : d.failureLevel);
        b.append(" fields=").append(d == null ? 0 : d.wireFields);
        b.append(" steps=").append(d == null ? 0 : d.stepFields);
        int directions = 0, shapeFields = 0, recommendationFields = 0;
        b.append(" lanes=");
        if (d == null || d.steps.isEmpty()) b.append('-');
        else for (int i = 0; i < d.steps.size(); i++) {
            if (i != 0) b.append(',');
            DanpungNav.StepShape step = d.steps.get(i);
            b.append(step.laneFields);
            for (DanpungNav.LaneShape lane : step.lanes) {
                directions += lane.directionFields;
                for (DanpungNav.DirectionShape direction : lane.directions) {
                    shapeFields += direction.shapeFields;
                    recommendationFields += direction.recommendationFields;
                }
            }
        }
        b.append(" dirs=").append(directions).append(" shapes=").append(shapeFields);
        b.append(" recfields=").append(recommendationFields);
        b.append(" unknown=").append(d == null ? 0 : d.unknownFields);
        b.append(" overflow=").append(d != null && d.unknownOverflow ? 1 : 0);
        int tagCapped = 0;
        if (d != null) for (DanpungNav.FieldShape field : d.unknown) {
            if (field.number > 65535) tagCapped = 1;
        }
        // Larger unknown field IDs share an explicit sentinel; no long digit strings in logs.
        b.append(" tagcap=").append(tagCapped);
        b.append(" tags=");
        if (d == null || d.unknown.isEmpty()) b.append('-');
        else for (int i = 0; i < d.unknown.size(); i++) {
            if (i != 0) b.append(',');
            DanpungNav.FieldShape field = d.unknown.get(i);
            b.append(field.level).append('.').append(Math.min(field.number, 65536)).append('.')
                    .append(field.wire).append('.').append(field.count);
        }
        b.append(" psteps=").append(snapshot == null ? 0 : snapshot.steps.size());
        b.append(" planes=");
        int parsedDirections = 0, parsedRecommendations = 0;
        if (snapshot == null || snapshot.steps.isEmpty()) b.append('-');
        else for (int i = 0; i < snapshot.steps.size(); i++) {
            if (i != 0) b.append(',');
            DanpungNav.Step step = snapshot.steps.get(i);
            b.append(step.lanes.size());
            for (DanpungNav.Lane lane : step.lanes) for (DanpungNav.Direction direction : lane.directions) {
                parsedDirections++;
                if (direction.hasRecommendation && direction.recommended) parsedRecommendations++;
            }
        }
        b.append(" pdirs=").append(parsedDirections).append(" prec=").append(parsedRecommendations);
        b.append(" selected=").append(snapshot == null ? -1 : snapshot.laneIndex());
        b.append(" frame=").append(frame).append(" gate=").append(gate).append(" output=").append(output);
        return b.toString();
    }

    private static long diagnosticSequence(DanpungNav.Diagnostics d) {
        return d == null || d.sequence <= 0 ? 0 : (d.sequence - 1) % 99999999L + 1;
    }

    static final int UNREP_NONE = 0, UNREP_UNKNOWN = 1, UNREP_ARROWS = 2, UNREP_EMPTY = 3, UNREP_LANES = 4,
            UNREP_OVERFLOW = 5;
     
    static final int FRAME_LANES = 16;
    /** counts() slots. */
    static final int C_REC = 0, C_UNKREC = 1, C_PSHAPE = 2, C_DIRS = 3;

    static byte[] frame(DanpungNav.Step step) {
        if (unrepresentable(step) != UNREP_NONE) return null;
        int[] c = counts(step);
        boolean grey = c[C_REC] > 0 && c[C_UNKREC] == 0 && DanpungLane.dim() != DanpungLane.DIM_OFF;
        byte[] frame = DanpungLane.clearFrame(null);
        int count = step.lanes.size();
        frame[1] = (byte) count;
        int type = step.type();
        int side = type >= 0 && type < NATIVE_SIDE.length ? NATIVE_SIDE[type] : 0;
        int angle = step.maneuver != null && step.maneuver.hasAngle ? step.maneuver.angle : 0;
        int hint = DLanesBridge.aaStepHint(type, side, angle);
        if (hint == 0) hint = recommendedArrow(step);
        for (int lane = 0; lane < step.lanes.size(); lane++) {
            int[] arrows = new int[3], colors = new int[3];
            int size = merge(step.lanes.get(lane).directions, arrows, colors, grey);
            if (size < 1 || size > 3) return null;
            if (!DanpungPhoneFrame.lane(frame, lane, count, arrows, colors, size, hint, false)) return null;
        }
        return frame;
    }

    /** Distinct stock arrows of one lane with their colours, in first-seen order; 4 = more than three. */
    private static int merge(List<DanpungNav.Direction> directions, int[] arrows, int[] colors, boolean grey) {
        int size = 0;
        for (DanpungNav.Direction d : directions) {
            int a = arrow(d.shape);
            if (!d.hasShape || a == 0) return 0;
            int color = !d.hasRecommendation ? 1 : d.recommended ? (DanpungLane.hl() ? 2 : 1) : (grey ? 3 : 1);
            int at = -1;
            for (int i = 0; i < size; i++) if (arrows[i] == a) at = i;
            if (at >= 0) {
                // The phone marked one of the merged directions: cyan wins, then neutral, grey only if all are grey.
                int old = colors[at];
                colors[at] = old == 2 || color == 2 ? 2 : old == 1 || color == 1 ? 1 : 3;
                continue;
            }
            if (size == 3) return 4;
            arrows[size] = a; colors[size] = color; size++;
        }
        return size;
    }

    /** UNREP_* for a step, after F5 merging. The parser keeps at most 16 lanes, so UNREP_LANES is a guard. */
    static int unrepresentable(DanpungNav.Step step) {
        if (step.laneOverflow) return UNREP_OVERFLOW;
        if (step.lanes.size() > FRAME_LANES) return UNREP_LANES;
        int reason = UNREP_NONE;
        for (DanpungNav.Lane lane : step.lanes) {
            if (lane.directions.isEmpty()) { reason = Math.max(reason, UNREP_EMPTY); continue; }
            int[] distinct = new int[4];
            int n = 0;
            boolean unknown = false;
            for (DanpungNav.Direction d : lane.directions) {
                int a = arrow(d.shape);
                if (!d.hasShape || a == 0) { unknown = true; continue; }
                boolean seen = false;
                for (int i = 0; i < n; i++) if (distinct[i] == a) seen = true;
                if (!seen && n < 4) distinct[n++] = a;
            }
            if (n > 3) reason = Math.max(reason, UNREP_ARROWS);
            if (unknown) reason = Math.max(reason, UNREP_UNKNOWN);
        }
        return reason;
    }

    /**
     * {known-shape recommended directions, unknown-shape recommended directions, wire shape bitmask (bits 0..9,
     * bit 10 for 10 and above; a missing shape is wire 0), directions}.
     */
    static int[] counts(DanpungNav.Step step) {
        int[] c = new int[4];
        for (DanpungNav.Lane lane : step.lanes) for (DanpungNav.Direction d : lane.directions) {
            c[C_DIRS]++;
            int shape = d.hasShape ? d.shape : 0;
            c[C_PSHAPE] |= 1 << (shape >= 10 ? 10 : shape);
            if (!d.hasRecommendation || !d.recommended) continue;
            if (d.known()) c[C_REC]++; else c[C_UNKREC]++;
        }
        return c;
    }

    static String laneLine(DanpungNav.Diagnostics d, DanpungNav.Snapshot snapshot) {
        int index = snapshot == null ? -1 : snapshot.laneIndex();
        if (index < 0) return null;
        DanpungNav.Step step = snapshot.steps.get(index);
        int[] c = counts(step);
        return "navlane v=1 seq=" + diagnosticSequence(d) + " step=" + index + " lanes=" + step.lanes.size()
                + " dirs=" + c[C_DIRS] + " unrep=" + unrepresentable(step) + " pshape=" + c[C_PSHAPE]
                + " rec=" + c[C_REC] + " unkrec=" + c[C_UNKREC];
    }

    static int arrow(int shape) {
        switch (shape) {
            case 1: return 1;
            case 2: return 8;
            case 3: return 2;
            case 4: return 7;
            case 5: return 3;
            case 6: return 6;
            case 7: return 4;
            case 8: case 9: return 5;
            default: return 0;
        }
    }

    static int recommendedArrow(DanpungNav.Step step) {
        int result = 0;
        for (DanpungNav.Lane lane : step.lanes) for (DanpungNav.Direction d : lane.directions) {
            
            if (!d.recommended || !d.hasRecommendation || !d.known()) continue;
            int a = arrow(d.shape);
            if (result != 0 && result != a) return 0; // no single hint for mixed recommended directions
            result = a;
        }
        return result;
    }

    static boolean same(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    static void send(Object cluster, byte[] frame) throws Exception {
        Method method = cluster.getClass().getMethod("updateLaneInfo", byte[].class);
        method.invoke(cluster, new Object[] {frame});
    }

    static void invalidate(Object receiver) {
        Output output = OUTPUTS.get(receiver);
        if (output != null && output.legacyOnly) {
            try { clearIndependentLegacy(receiver, output, true); }
            catch (Throwable ignored) { /* retain its actual output for a later bounded cleanup retry */ }
        }
        boolean wasRich = output != null && output.rich, held = output != null && output.holding;
        if (held) { output.holding = false; DanpungGuide.AA.richHeld = false; }
        if (wasRich) retireLegacy(receiver);
        if (output != null && (output.semanticSlot || output.mainBlocked || held)) blockMain(receiver, output);
        if (output == null || (!output.mainBlocked && !output.legacyOnly)) OUTPUTS.remove(receiver);
        if (output != null) {
            output.rich = false;
            output.legacy = null;
            output.pendingMain = false;
            output.semanticReady = false; output.semanticSlot = false;
            output.awaitAt = 0L;
        }
        DanpungNav.end(receiver);
        if (output != null && output.legacyOnly) return;
        if (activeReceiver == null || activeReceiver.get() != receiver) return;
        activeReceiver = null;
        DanpungTurn.richEnd();
        if (output == null || !wasRich) return;
        Object cluster = output.cluster == null ? null : output.cluster.get();
        try {
            if (DanpungGuide.phoneSuperseded(DanpungGuide.AA)) return;
            DanpungGuide.richInvalidate(cluster);
            // Only clear a strip actually owned by this phone process.
            if (DanpungGuide.AA.shown && cluster != null) {
                byte[] clear = DanpungLane.aaGate(cluster, DanpungLane.clearFrame(null));
                if (clear != null) send(cluster, clear);
            }
        } catch (Throwable ignored) { }
    }

    /** Called only after DanpungTurn accepted a semantic callback for the OEM main slot. */
    static void turnPassed(Object receiver, int side, int event) {
        synchronized (DanpungLane.class) {
            if (event >= 0x20) return;
            Output output = OUTPUTS.get(receiver);
            if (output == null) {
                if (OUTPUTS.size() >= DanpungNav.MAX_RECEIVERS) return;
                output = new Output(); OUTPUTS.put(receiver, output);
            }
            if (!DanpungNav.suppressLegacy(receiver, DanpungGuide.now())) {
                output.mainBlocked = false; output.pendingMain = false;
                output.semanticSlot = false;
                output.awaitAt = 0L; 
                return;
            }
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, DanpungGuide.now());
            if (!hasCurrentMain(snapshot)) return;
            if (!nativeMatches(snapshot.steps.get(0).type(), event, side)) return;
            output.mainBlocked = false; output.pendingMain = false;
            output.semanticReady = true; output.semanticSlot = true;
            output.event = event; output.side = side;
            output.epoch = snapshot.routeEpoch; output.stepGeneration = snapshot.stepGeneration;
            
            // The first turn of a wait sets the bound; a repeated turn inside it never extends it.
            // An expired wait (no distance, or a failed one) is re-armed by the next turn (C3 review).
            long now = DanpungGuide.now();
            long at = output.awaitAt;
            if (at == 0L || now < at || now - at > AWAIT_MS) output.awaitAt = now > 0L ? now : 1L;
        }
    }

    static int turnType(Object receiver, int event, int side) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            if (event >= 0x20 || !DanpungNav.suppressLegacy(receiver, now)) return 0;
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            if (!hasCurrentMain(snapshot)) return 0;
            int type = snapshot.steps.get(0).type();
            return nativeMatches(type, event, side) ? type : 0;
        }
    }

    static boolean nativeMatches(int type, int event, int side) {
        return type >= 0 && type < NATIVE_EVENT.length && event == NATIVE_EVENT[type]
                && side >= 1 && side <= 3 && (NATIVE_SIDE[type] == 3 || side == NATIVE_SIDE[type]);
    }

    /** A maneuver type the OEM main slot can draw: its native event is known (1..50; UNKNOWN 0 has none). */
    static boolean hasNativeMain(int type) {
        return type > 0 && type < NATIVE_EVENT.length && NATIVE_EVENT[type] != 0;
    }

    /**
     * The OEM main slot follows step 0, the step the phone's native turn/distance callbacks describe. This is kept
     * separate from Snapshot.primaryIndex() (lane/diagnostic role): a STRAIGHT, DEPART or NAME_CHANGE step 0 still
     * owns the main slot when a later fork is the primary, and an empty/UNKNOWN step 0 owns none.
     */
    static boolean hasCurrentMain(DanpungNav.Snapshot snapshot) {
        return snapshot != null && snapshot.fresh && !snapshot.steps.isEmpty()
                && hasNativeMain(snapshot.steps.get(0).type());
    }

    /** A validated current callback takes precedence over the historical A/B continuity estimator. */
    static boolean currentMain(Object receiver, int event, int side) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            if (!DanpungNav.suppressLegacy(receiver, now)) return false;
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            return hasCurrentMain(snapshot) && nativeMatches(snapshot.steps.get(0).type(), event, side);
        }
    }

    static boolean currentDistance(Object receiver) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            Output out = OUTPUTS.get(receiver);
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            return DanpungNav.suppressLegacy(receiver, now) && hasCurrentMain(snapshot) && out != null
                    && out.semanticReady && out.semanticSlot && out.epoch == snapshot.routeEpoch
                    && out.stepGeneration == snapshot.stepGeneration;
        }
    }

    /** Publish the accepted raw distance before unblocking the cluster handler. */
    static void distancePassed(Object receiver, int meters) {
        synchronized (DanpungLane.class) {
            DanpungTurn.emittedMeters = meters;
            Output out = OUTPUTS.get(receiver);
            if (out != null && out.semanticReady && out.semanticSlot) out.awaitAt = 0L;
        }
    }

    /** Only the first send of the selected step can replace an uninitialized metric display. */
    public static float mainDistance(Object receiver, float display, int unit) {
        if (display != 0f || unit != DanpungStandard.UNIT_M) return display;
        synchronized (DanpungLane.class) {
            Output out = OUTPUTS.get(receiver);
            if (out == null || !out.firstMainPending || out.awaitAt != 0L || !out.semanticReady
                    || !out.semanticSlot || out.mainBlocked || DanpungTurn.broken) return display;
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, DanpungGuide.now());
            if (!hasCurrentMain(snapshot) || out.epoch != snapshot.routeEpoch
                    || out.stepGeneration != snapshot.stepGeneration) return display;
            int meters = snapshot.distanceForStep(0);
            return meters > 0 && meters == DanpungTurn.emittedMeters ? meters : display;
        }
    }

    /** Guard the OEM handler as well as callbacks, so queued refreshes cannot resurrect an invalid slot. */
    public static boolean allowMain(Object receiver) {
        synchronized (DanpungLane.class) {
            Output out = OUTPUTS.get(receiver);
            if (out == null) return true;
            if (!out.mainBlocked) {
                if (out.awaitAt == 0L) return true;
                long now = DanpungGuide.now();
                if (now >= out.awaitAt && now - out.awaitAt <= AWAIT_MS) {
                    
                    traceMain(receiver, DanpungNav.snapshot(receiver, now), out.event, out.side, 12, now);
                    return false;
                }
                out.awaitAt = 0L; 
                return true;
            }
            clearMain(receiver, out);
            traceMain(receiver, DanpungNav.snapshot(receiver, DanpungGuide.now()), -1, 0, 7, DanpungGuide.now());
            return false;
        }
    }

    /** Exact hook after the successful OEM main API call; attempted callbacks do not claim output. */
    public static void mainSent(Object receiver) {
        synchronized (DanpungLane.class) {
            Output out = OUTPUTS.get(receiver);
            if (out == null) {
                if (OUTPUTS.size() >= DanpungNav.MAX_RECEIVERS) return;
                out = new Output(); OUTPUTS.put(receiver, out);
            }
            if (out.mainBlocked) return;
            out.firstMainPending = false;
            out.mainOwned = true;
            activeMainReceiver = new WeakReference<Object>(receiver);
            DanpungMainOwner.sent(1);
        }
    }

    private static void blockMain(Object receiver, Output out) {
        out.mainBlocked = true;
        out.semanticReady = false; out.semanticSlot = false;
        out.awaitAt = 0L;
        clearMain(receiver, out);
    }

    /** Main-only stock blank. Do not touch the trip, phone lane strip, connection or other owner. */
    private static void clearMain(Object receiver, Output out) {
        if (!out.mainOwned || activeMainReceiver == null || activeMainReceiver.get() != receiver) return;
        if (!DanpungMainOwner.canClear(1) || DanpungGuide.clearSuperseded(DanpungGuide.AA)) {
            out.mainOwned = false; return;
        }
        try {
            Object cluster = cluster(receiver);
            if (cluster == null) return;
            int status = DAaBridge.clearTbt(cluster);
            if (status < 0) {
                // Retire this receipt without claiming success or submitting the same blank twice.
                out.mainOwned = false;
                return;
            }
            Method local = status > 0 ? DanpungStandard.localClearTarget(cluster) : null;
            if (!DanpungMainOwner.canClear(1) || DanpungGuide.clearSuperseded(DanpungGuide.AA)) {
                out.mainOwned = false;
                return;
            }
            if (local != null) DanpungStandard.clearLocally(local, cluster);
            DanpungStandard.tbtAa(0, 0, 0f, 0f, -1, 0, 0, 0, -1);
            DanpungStandard.releaseHold(); 
            out.mainOwned = false;
            DanpungMainOwner.cleared(1);
            traceMain(receiver, DanpungNav.snapshot(receiver, DanpungGuide.now()), -1, 0, 3, DanpungGuide.now());
        } catch (Throwable ignored) {
            traceMain(receiver, DanpungNav.snapshot(receiver, DanpungGuide.now()), -1, 0, 4, DanpungGuide.now());
        }
    }

    private static void traceMain(Object receiver, DanpungNav.Snapshot snapshot, int event, int side,
                                  int decision, long now) {
        try {
            if (!DanpungLog.on()) return;
            DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
            int type = snapshot == null || snapshot.steps.isEmpty() ? 0 : snapshot.steps.get(0).type();
            DanpungLane.note("aa", "navmain v=1 seq=" + diagnosticSequence(d)
                    + " kind=" + (d == null ? 0 : d.kind) + " type=" + Math.max(0, Math.min(65536, type))
                    + " primary=" + (snapshot == null ? -1 : snapshot.primaryIndex())
                    + " event=" + Math.max(-1, Math.min(255, event)) + " side=" + Math.max(0, Math.min(255, side))
                    + " scope=" + (DanpungNav.suppressLegacy(receiver, now) ? 1 : 0) + " decision=" + decision
                    + " meters=" + (snapshot == null ? -1 : Math.min(10000000, snapshot.currentDistance)));
        } catch (Throwable ignored) { }
    }

    public static boolean canClear(Object receiver) {
        synchronized (DanpungLane.class) {
            try { DanpungResend.blank(DanpungGuide.AA); } 
            catch (Throwable ignored) { }
            if (!DanpungMainOwner.canClear(1)) return false;
            Object active = activeReceiver == null ? null : activeReceiver.get();
            if (active != null && active != receiver) {
                OUTPUTS.remove(receiver); DanpungNav.end(receiver);
                return false;
            }
            if (DanpungGuide.clearSuperseded(DanpungGuide.AA)) {
                endAll();
                DanpungLane.endPhone(DanpungGuide.AA, null);
                return false;
            }
            return true;
        }
    }

    /** Inner clear: same authorization as outer release, then the existing local cleanup. */
    public static boolean clear(Object receiver) {
        synchronized (DanpungLane.class) {
            if (!canClear(receiver)) return false;
            try {
                DanpungLane.aaClear(cluster(receiver), DanpungLane.clearFrame(null));
            } catch (Throwable ignored) {
                endAll();
                DanpungGuide.end(DanpungGuide.AA, null);
            }
            return true;
        }
    }

    /** Caller holds the DanpungLane monitor. */
    private static void noteReceiver(Object receiver) {
        if (receiver != null && (lastReceiver == null || lastReceiver.get() != receiver)) {
            lastReceiver = new WeakReference<Object>(receiver);
        }
    }

    /** Legacy single-argument entry (host tests and older hooks): a stop that never asks for the stock release. */
    public static void stopped(Object receiver) {
        stopped(receiver, 0);
    }

    /**
     * Entry of GPM stop() with its mNavLive. Stock gets here when the session dies, on a phone NATIVE focus request
     * and on stock route guidance, with no onStatus(2) and no main write, and clearSession runs destroy() next,
     * which drops mClusterService: this is the last call that can reach the cluster. An owned main is blanked
     * through clearMain's owner gate and a hold ends. True asks the hook to run the stock onStatus(2) (field reset,
     * releaseGuidance: DestName, SubInfo, HUD, lanes and the AA guide end) because this receiver still had live
     * guidance it actually showed. After a real onStatus(2) mNavLive is 0, so a later stop() sends no second blank.
     */
    public static boolean stopped(Object receiver, int navLive) {
        DLanesBridge.sessionEnd();
        boolean release = false;
        synchronized (DanpungLane.class) {
            try { DanpungResend.session(DanpungGuide.AA); } 
            catch (Throwable ignored) { }
            try {
                Output out = OUTPUTS.get(receiver);
                boolean shown = out != null && (out.mainOwned || out.rich || out.legacyOnly || out.sent != null);
                release = navLive != 0 && (shown || DanpungGuide.AA.live == 1);
                if (out != null && (out.mainOwned || out.rich)) {
                    long now = DanpungGuide.now();
                    traceMain(receiver, DanpungNav.snapshot(receiver, now), -1, 0, 10, now);
                    if (!out.mainBlocked) blockMain(receiver, out);
                    invalidate(receiver);
                }
                if (release) endGuidance();
            } catch (Throwable ignored) { /* stock stop goes on */ }
        }
        if (release && DanpungLog.on()) DanpungLane.note("aa", "navstop v=1 live=" + (navLive != 0 ? 1 : 0) + " release=1");
        return release;
    }

    /** Caller holds the DanpungLane monitor: the same remembered-state reset as NAVIGATION_STATUS_INACTIVE. */
    private static void endGuidance() {
        DanpungTurn.reset("navstop");
        try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { }
        DanpungNav.endAll();
        for (Output out : OUTPUTS.values()) {
            if (out == null) continue;
            out.pendingMain = false;
            out.semanticReady = false;
            out.semanticSlot = false;
            out.awaitAt = 0L;
            out.holding = false;
        }
        DanpungGuide.AA.richHeld = false;
    }

    /**
     * GalReceiverService$8 (OEM route guide start) and $ConnectionHandler (disconnect), right before their
     * setOemNaviSound(true): first the AA TBT manager stop (the hooked stop() above, with its onStatus(2) release),
     * then NavigationStatus INACTIVE, so HKMC_Navi_ExSL receives SOUND_ON with isGpmNaviGuidance() already false
     * (0xfa5 goes out) and no later AA blank lands on the restored stock TBT. Stock repeats its own INACTIVE after.
     */
    public static void oemSoundOn(Object service, boolean on) {
        if (!on) return;
        int stopped = 0, status = -1;
        try {
            Object receiver;
            synchronized (DanpungLane.class) {
                receiver = lastReceiver == null ? null : lastReceiver.get();
            }
            if (receiver != null) {
                receiver.getClass().getMethod("stop").invoke(receiver);
                stopped = 1;
            }
        } catch (Throwable ignored) { }
        try {
            if (service != null) {
                if (inactiveNumber == null) {
                    Class<?> e = Class.forName("com.google.android.projection.proto.Protos$NavigationStatus$NavigationStatusEnum");
                    inactiveStatus = e.getField("INACTIVE").get(null);
                    inactiveNumber = e.getMethod("getNumber");
                }
                status = ((Integer) inactiveNumber.invoke(inactiveStatus)).intValue();
                service.getClass().getMethod("setGpmNaviStatus", Integer.TYPE).invoke(service, Integer.valueOf(status));
            }
        } catch (Throwable ignored) { status = -1; }
        if (DanpungLog.on()) DanpungLane.note("aa", "oemsound v=1 stop=" + stopped + " status=" + status);
    }

    /**
     * Silence may leave this main on the cluster: a valid main this receiver actually sent, no
     * newer owner, and a live session. GPM destroy() drops mClusterService; stopped() ends a hold
     * before that, and the check here stays for a session that went without stop().
     */
    private static boolean mayKeep(Object receiver, Output out) {
        if (out == null || !out.mainOwned || out.mainBlocked) return false;
        if (activeMainReceiver == null || activeMainReceiver.get() != receiver) return false;
        if (!DanpungMainOwner.canClear(1) || DanpungGuide.clearSuperseded(DanpungGuide.AA)) return false;
        try { return cluster(receiver) != null; }
        catch (Throwable ignored) { return false; }
    }

    /** Heartbeat: does the AA role still answer for a main that silence must not end? */
    static boolean mainKept() {
        synchronized (DanpungLane.class) {
            Object receiver = activeMainReceiver == null ? null : activeMainReceiver.get();
            return receiver != null && mayKeep(receiver, OUTPUTS.get(receiver));
        }
    }

    /** Heartbeat: past the cap with no rich hold to expire, blank the main before the role ends. */
    static void dropMain() {
        synchronized (DanpungLane.class) {
            Object receiver = activeMainReceiver == null ? null : activeMainReceiver.get();
            Output out = receiver == null ? null : OUTPUTS.get(receiver);
            if (out != null) blockMain(receiver, out);
        }
    }

    static void expire(long now) {
        expire(now, false);
    }

    static void beat(long now) {
        expire(now, true);
    }

    private static void expire(long now, boolean beat) {
        synchronized (DanpungLane.class) {
            List<Object> expired = new ArrayList<Object>();
            List<Object> legacyExpired = new ArrayList<Object>();
            List<Object> moved = new ArrayList<Object>();
            boolean held = false;
            for (Object receiver : OUTPUTS.keySet()) {
                Output out = OUTPUTS.get(receiver);
                if (beat && out != null && out.rich) moving(out, now);
                if (out != null && out.rich && (now < out.at || now - out.at > DanpungNav.FRESH_MS)) {
                    if (now >= out.at && now - out.at <= DanpungNav.HOLD_MS && mayKeep(receiver, out)) {
                        if (beat && out.moving >= DanpungNav.MOVE_BEATS && !DanpungNav.assembling(receiver, now)) {
                            moved.add(receiver);
                            continue;
                        }
                        held = true;
                        if (out.holding) continue;
                        out.holding = true;
                        DanpungNav.hold(receiver, now);
                        traceMain(receiver, DanpungNav.snapshot(receiver, now), -1, 0, 8, now);
                        traceHold(out, 1, now);
                    } else expired.add(receiver);
                } else if (out != null && out.legacyOnly
                        && (now < out.legacyAt || now - out.legacyAt > DanpungNav.FRESH_MS)) legacyExpired.add(receiver);
            }
            DanpungGuide.AA.richHeld = held;
            for (Object receiver : expired) invalidate(receiver);
            for (Object receiver : moved) takeDown(receiver, now);
            for (Object receiver : legacyExpired) {
                try { clearIndependentLegacy(receiver, OUTPUTS.get(receiver), true); }
                catch (Throwable ignored) { /* retain only the failed actual output receipt for cleanup retry */ }
            }
        }
    }

    private static void moving(Output out, long now) {
        if (now < out.at || now - out.at <= DanpungNav.QUIET_MS) { out.moving = 0; return; }
        int kmh = DanpungStandard.holdSpeed(now);
        out.kmh = kmh;
        out.moving = kmh >= DanpungNav.MOVE_KMH ? Math.min(out.moving + 1, 1000) : 0;
    }

    private static void takeDown(Object receiver, long now) {
        Output out = OUTPUTS.get(receiver);
        if (out == null) return;
        traceMain(receiver, DanpungNav.snapshot(receiver, now), -1, 0, 11, now);
        traceHold(out, 2, now);
        if (!out.mainBlocked) blockMain(receiver, out);
        invalidate(receiver);
        // A take-down is a display decision, not a session end: LOST_MS counts afresh from here, so a hold
        // of 60 s or more (a long red light) does not also end the AA role in this same heartbeat.
        if (DanpungGuide.AA.live == 1 && now >= DanpungGuide.AA.lastTbt) DanpungGuide.AA.lastTbt = now;
    }

    /** navhold v=1 act=<1 hold begins|2 moving take-down> kmh=<last reading, -1 none> quiet=<s since guidance>. */
    private static void traceHold(Output out, int act, long now) {
        try {
            if (!DanpungLog.on()) return;
            long quiet = now < out.at ? 0L : (now - out.at) / 1000L;
            DanpungLane.note("aa", "navhold v=1 act=" + act + " kmh=" + Math.max(-1, Math.min(510, out.kmh))
                    + " quiet=" + Math.min(600L, quiet));
        } catch (Throwable ignored) { }
    }

    /** OEM guidance end already sends its clear frame; drop state without a second lane send. */
    static void endAll() {
        DLanesBridge.sessionEnd();
        synchronized (DanpungLane.class) {
            try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { } 
            for (Object receiver : OUTPUTS.keySet()) retireLegacy(receiver);
            if (activeReceiver != null) retireLegacy(activeReceiver.get());
            OUTPUTS.clear(); activeReceiver = null; activeMainReceiver = null; DanpungNav.endAll();
        }
    }

    static Object liveMainCluster() {
        synchronized (DanpungLane.class) {
            try {
                Object receiver = activeMainReceiver == null ? null : activeMainReceiver.get();
                Output out = receiver == null ? null : OUTPUTS.get(receiver);
                if (out == null || !out.mainOwned || out.mainBlocked) return null;
                return cluster(receiver);
            } catch (Throwable ignored) { return null; }
        }
    }

    static Object liveLaneCluster() {
        synchronized (DanpungLane.class) {
            try {
                Object receiver = activeReceiver == null ? null : activeReceiver.get();
                if (receiver == null || OUTPUTS.get(receiver) == null) return null;
                return cluster(receiver);
            } catch (Throwable ignored) { return null; }
        }
    }

    /** Host reset only. A real guidance end deliberately retains weak legacy tombstones. */
    static void resetLegacyForTest() {
        synchronized (DanpungLane.class) {
            RETIRED_LEGACY.clear();
            for (Output out : OUTPUTS.values()) if (out != null) out.legacyRetired = false;
        }
    }

    /** DanpungAaLink resolves this by name, so the shared lane classes carry no static edge to this parser. */
    static DanpungAaLink.Port link() {
        return new Link();
    }

    private static final class Link implements DanpungAaLink.Port {
        Link() { }
        @Override public void beat(long now) { DanpungNavBridge.beat(now); }
        @Override public boolean mainKept() { return DanpungNavBridge.mainKept(); }
        @Override public void dropMain() { DanpungNavBridge.dropMain(); }
        @Override public Object liveMainCluster() { return DanpungNavBridge.liveMainCluster(); }
        @Override public Object liveLaneCluster() { return DanpungNavBridge.liveLaneCluster(); }
        @Override public void endAll() { DanpungNavBridge.endAll(); }
        @Override public void turnPassed(Object receiver, int side, int event) {
            DanpungNavBridge.turnPassed(receiver, side, event);
        }
        @Override public int turnType(Object receiver, int event, int side) {
            return DanpungNavBridge.turnType(receiver, event, side);
        }
        @Override public boolean currentMain(Object receiver, int event, int side) {
            return DanpungNavBridge.currentMain(receiver, event, side);
        }
        @Override public boolean currentDistance(Object receiver) { return DanpungNavBridge.currentDistance(receiver); }
        @Override public void distancePassed(Object receiver, int meters) {
            DanpungNavBridge.distancePassed(receiver, meters);
        }
    }
}
