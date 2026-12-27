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
    /** The receiver of the last turn the phone sent since it last ended or replaced its guidance; null before one. */
    private static WeakReference<Object> speaker;
    /** over: the phone ended or replaced a guidance. states: the phone of this session sends STATE messages. */
    private static boolean over, states;
    /** The other projection's main when this speaker last sent a turn or a distance, or "". */
    private static String rival = "";
    private static Method inactiveNumber;
    private static Object inactiveStatus;
    
    // The bridge supplies Android object identities and the raw callbacks.
    // libDAA validates the main, chooses symbols and advances the timers.
    private static final int MATCH = 1, KNOWN = 2, AHEAD = 3, NEXT = 4, CIRCLE = 5,
            APPROACH = 6, OPEN = 7, INITIAL = 8, AWAIT = 9, MOVE = 10, RECENT = 11,
            RETIRE = 12, LEGACY = 13, BASIS = 14, PREPARE = 15, RESUME = 16, HELD = 17, LANE_SIDE = 18;
    private static final int[] NO_DATA = new int[1];

    private static int decide(int op, int[] args, long now, long at) {
        return DAaBridge.projection(op, args, null, now, at);
    }

    private static final class Output {
        // 타입은 private으로 유지하고 Java 7 대상 빌드의 생성자 접근용 합성 클래스를 피한다.
        Output() { }
        final DanpungAaRoute route = new DanpungAaRoute();

        WeakReference<Object> cluster;
        byte[] sent;
        long at;
        boolean rich;
        long epoch, stepGeneration;
        boolean semanticReady, semanticSlot, firstMainPending, passed;
        int event, side;
        boolean mainOwned, mainBlocked, pendingMain, holding;
         
        int moving, kmh = -1;
         
        long awaitAt;
        DanpungLegacyLanes.Result legacy;
        long legacyEpoch, legacyGeneration, legacyAt;
        boolean legacyOnly, legacyRetired;
    }
     
    private static int facts(Output out, DanpungNav.Snapshot s) {
        return (s != null && s.fresh && !s.steps.isEmpty() && out.epoch == s.routeEpoch
                && out.stepGeneration == s.stepGeneration ? 1 : 0)
                | (out.semanticSlot ? 2 : 0) | (out.semanticReady ? 4 : 0)
                | (out.mainBlocked ? 8 : 0) | (out.awaitAt != 0 ? 16 : 0)
                | (out.firstMainPending ? 32 : 0) | (DanpungTurn.broken ? 64 : 0);
    }

    private static final int VERSION = 20, INIT = 21, START = 22, STATUS = 23, PACKET = 24, LEGACY_EVENT = 25;
    private static final int[] SESSION = new int[128];

    private DanpungNavBridge() { }

    static final DanpungNav.ShapeCounter SHAPE_COUNTER = new DanpungNav.ShapeCounter() {
        @Override public int[] scan(int kind, byte[] bytes) {
            return DAaBridge.navShape(kind, bytes);
        }
    };

    /** L1: GalReceiver.versionResponseCallback. The meaning of the two integers is presumed. */
    public static void version(int major, int minor) {
        try {
            session(VERSION, 0, major, new int[] {minor}, null);
        } catch (Throwable ignored) { }
    }

    /** L1: NavigationStatus.init arguments as called, with the enum as its wire number. */
    public static void navInit(int channel, long handle, int interval, Object type, int width, int height, int depth) {
        DanpungLaneOffer.attachAa(null);
        DanpungTunnel.attachProjection(1);
        try {
            int number = -1;
            try {
                number = ((Integer) type.getClass().getMethod("getNumber").invoke(type)).intValue();
            } catch (Throwable ignored) { }
            session(INIT, 0, channel, new int[] {interval, number, width, height, depth}, null);
        } catch (Throwable ignored) { }
    }

    /** L1: GalReceiver.startNavigationStatus. Each call is a new diagnostic session. */
    public static void navStart() {
        synchronized (DanpungLane.class) {
            TUNNEL.cancel();
            DanpungArrival.state(1);
            for (Output out : OUTPUTS.values()) if (out != null) out.route.reset();
            states = false;
        }
        DLanesBridge.sessionStart();
        DanpungLaneOffer.attachAa(null);
        DanpungTunnel.attachProjection(1);
        
        try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { }
        try {
            session(START, DanpungGuide.now(), 0, null, null);
        } catch (Throwable ignored) { }
    }

    /** L2: NavigationStatus.navigationStatusCallback, the status the head unit receives. */
    public static void navStatus(int status) {
        try {
            synchronized (DanpungLane.class) {
                if (status == 2 || status == 3) TUNNEL.cancel();
                DanpungArrival.state(status);
                if (status == 2) {
                    Object owner = activeMainReceiver == null ? null : activeMainReceiver.get();
                    Output current = owner == null ? null : OUTPUTS.get(owner);
                    if (current != null && current.event == 19 && mayKeep(owner, current)) {
                        long now = DanpungGuide.now();
                        DanpungArrival.prepare(owner, current.route, DanpungNav.snapshot(owner, now), current.side, now);
                    }
                }
            }
            if (status == 2 || status == 3) {
                if (status == 2) DLanesBridge.sessionEnd();
                // Both an end and a reroute end the old authority over AA positions.
                // Keep the stock lane feed and main receipt through a reroute.
                synchronized (DanpungLane.class) {
                    discard();
                    DanpungLaneEstimate.withdraw();
                    DanpungTurn.reset(status == 2 ? "navstatus-2" : "navstatus-3");
                    DanpungResend.session(DanpungGuide.AA);
                    DanpungNav.endAll();
                    for (Output out : OUTPUTS.values()) {
                        if (out == null) continue;
                        out.route.reset();
                        out.pendingMain = false;
                        out.semanticReady = false;
                        out.semanticSlot = false;
                        out.awaitAt = 0L;
                        out.holding = false;
                    }
                    DanpungGuide.AA.richHeld = false;
                }
            }
            if (DanpungLog.metrics()) session(STATUS, DanpungGuide.now(), status, null, null);
        } catch (Throwable ignored) { }
    }

    /** The phone took its guidance back or the session is over: what it sent so far may not be drawn any more. */
    private static void discard() {
        speaker = null;
        rival = "";
        over = true;
    }

    /**
     * A turn or a distance of the phone was let through. A turn makes its guidance current. A phone with STATE messages
     * repeats its turn every two seconds, so a distance alone belongs to the guidance before. An older phone may send
     * nothing else after it found a new route.
     */
    private static void heard(Object receiver, boolean turn) {
        if (turn || speaker == null && !states) speaker = new WeakReference<Object>(receiver);
        if (speaker != null && speaker.get() == receiver) {
            rival = DanpungMainOwner.peer(DanpungMainOwner.AA);
        }
    }

    /**
     * May this receiver still draw? Asked right before anything goes to the car: main, HUD list, HUD distance, names.
     * Yes for the guidance the phone stands by, unless the other projection has put up a main since the phone's last
     * word. GPM draws from its own message queue, so a drawing can come after an end, a reroute or a change of the
     * phone. Then nothing is sent and nothing is recorded, and what is on display keeps its own limits.
     */
    public static boolean mayDraw(Object receiver) {
        synchronized (DanpungLane.class) {
            if (replaced(receiver)) return false;
            Output out = OUTPUTS.get(receiver);
            if (out != null && (out.passed || out.route.blocksDrawing(DanpungGuide.now()))) return false;
            Object current = speaker == null ? null : speaker.get();
            if (current == null ? over : current != receiver) return false;
            String peer = DanpungMainOwner.peer(DanpungMainOwner.AA);
            return peer.length() == 0 || peer.equals(rival) || DanpungMainOwner.continuedCp(rival, peer);
        }
    }

    public static boolean deferRelease(Object receiver) {
        synchronized (DanpungLane.class) {
            try {
                return !staleReceiver(receiver) && DanpungMainOwner.canClear(1)
                        && !DanpungGuide.clearSuperseded(DanpungGuide.AA)
                        && DanpungArrival.defer(receiver, cluster(receiver));
            } catch (Throwable unavailable) { return false; }
        }
    }

    public static void released(Object receiver) {
        synchronized (DanpungLane.class) { DanpungArrival.released(receiver); }
    }

    /** libDAA owns the counters, status bounds, generation and rate limit.
     * The monitor covers only its fixed-size record and outgoing snapshot. */
    private static void session(int op, long now, int arg, int[] init, DanpungNav.Diagnostics d) {
        boolean enabled = DanpungLog.metrics();
        String[] lines;
        synchronized (DanpungNavBridge.class) {
            int[] v = SESSION;
            v[0] = arg;
            if (init != null) System.arraycopy(init, 0, v, 1, init.length);
            if (op == PACKET) {
                v[1] = d == null ? 0 : d.kind;
                if (d != null) {
                    v[2] = d.stepFields;
                    v[3] = d.destinationFields;
                    v[4] = d.stepCount;
                    for (int i = 0; i < d.stepCount; i++) v[64 + i] = d.laneFields(i);
                }
            }
            v[7] = enabled ? 1 : 0;
            int result = decide(op, v, now, DanpungLog.generation());
            if (result <= 0) return;
            lines = new String[4];
            if ((result & 1) != 0) lines[0] = "navproto v=1 major=" + v[8] + " minor=" + v[9];
            if ((result & 2) != 0) lines[1] = "navinit v=1 channel=" + v[10] + " interval=" + v[11]
                    + " type=" + v[12] + " width=" + v[13] + " height=" + v[14] + " depth=" + v[15];
            if ((result & 4) != 0) lines[2] = "navsession v=1 sid=" + v[16] + " state=" + v[17]
                    + " position=" + v[18] + " lanestate=" + v[19] + " maxlanes=" + v[20]
                    + " maxsteps=" + v[21] + " maxdest=" + v[22] + " maxposdest=" + v[23]
                    + " lturn=" + v[24] + " ldist=" + v[25] + " status=" + v[26] + " last=" + v[27];
            if ((result & 8) != 0) lines[3] = "navstart v=1 sid=" + v[28];
        }
        for (String line : lines) if (line != null) DanpungLane.metric("aa", line);
    }

    private static void sessionEvent(Object receiver, int event, long now) {
        try {
            if (event != DanpungNav.CHUNK && DanpungLog.metrics())
                session(PACKET, now, event, null, event == DanpungNav.COMMIT ? DanpungNav.diagnostics(receiver) : null);
        } catch (Throwable ignored) { }
    }

    private static void legacyCallback(boolean distance, long now) {
        try { if (DanpungLog.metrics()) session(LEGACY_EVENT, now, distance ? 1 : 0, null, null); }
        catch (Throwable ignored) { }
    }

    /** First hook in GPM.onNextTurn. False means the OEM method must return. */
    public static boolean in(Object receiver, String text, int side, int event, int angle, int number) {
        synchronized (DanpungLane.class) {
            if (!acceptReceiver(receiver)) return false;
            long now = DanpungGuide.now();
            boolean consumedLegacy = false;
            try {
                if (DanpungNav.isEvent(event)) {
                    // A new route can start without a preceding ACTIVE. Clean up
                    // before BEGIN so the old release cannot drop its assembly.
                    if (event == DanpungNav.BEGIN) DanpungArrival.beforeBegin(receiver);
                    boolean wasSuppressed = DanpungNav.suppressLegacy(receiver, now);
                    boolean kept = event == DanpungNav.COMMIT && TUNNEL.matches(receiver) && TUNNEL.holding(now);
                    // A valid position can beat the first 5 s heartbeat after FRESH_MS.
                    // Extend only the same receiver's displayed step. hold() preserves a live
                    // assembly, and accept() still checks its length, CRC and message age.
                    if (event == DanpungNav.COMMIT) {
                        Output prior = OUTPUTS.get(receiver);
                        kept |= prior != null && DanpungStandard.stood > 0 && canHold(receiver, prior, now);
                        if (prior != null && prior.rich && now >= prior.at
                                && now - heardAt(prior) > DanpungNav.FRESH_MS
                                && canHold(receiver, prior, now)
                                && !shouldRetire(prior, now, guidanceAt(prior))
                                && DanpungNav.assembling(receiver, now)) DanpungNav.hold(receiver, now);
                    }
                    int status = DanpungNav.accept(receiver, text, side, event, angle, number, now, kept, SHAPE_COUNTER);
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
                        if (status == DanpungNav.STATE) states = true;
                        DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
                        if (snapshot == null || !snapshot.fresh) {
                            trace(receiver, now, 0, 0, 0);
                            // The last distance of a guidance that is over says nothing about what is still on display.
                            if (!over || speaker != null) invalidate(receiver);
                        } else acceptDisplay(receiver, snapshot, status, now);
                    } else if (status == DanpungNav.REJECTED) {
                        if (event == DanpungNav.COMMIT) trace(receiver, now, 0, 0, 0);
                        invalidate(receiver);
                    }
                    return false; // transport control is never an OEM maneuver
                }
                Output active = OUTPUTS.get(receiver);
                if (active != null && active.route.buffering()
                        && (active.route.pending() || DanpungNav.suppressLegacy(receiver, now))) {
                    if (DanpungNav.suppressLegacy(receiver, now) && event < 0x20)
                        active.route.rememberTurn(DanpungNav.snapshot(receiver, now), text, side, event, angle, number);
                    return false;
                }
                legacyCallback(false, now);
                if (event == DanpungTurn.EV_LANES) {
                    consumedLegacy = true;
                    legacy(receiver, text, now);
                    return false; // Never reopen the original side-based lane encoder.
                }
                if (semanticScope(receiver, now)) {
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
                    if (pass) heard(receiver, true);
                    return pass;
                }
                expire(now);
                if (event < 0x20) heard(receiver, true);
                return true;
            } catch (Throwable failure) {
                trace(receiver, now, 4, 0, 3);
                invalidate(receiver);
                return !DanpungNav.isEvent(event) && !consumedLegacy;
            }
        }
    }

    private static boolean semanticScope(Object receiver, long now) {
        Output out = OUTPUTS.get(receiver);
        return (out != null && out.route.delivering) || DanpungNav.suppressLegacy(receiver, now);
    }

    private static void prepareMain(Object receiver, Output output, DanpungNav.Snapshot snapshot) {
        output.semanticReady = false;
        output.semanticSlot = false;
        if (output.epoch != snapshot.routeEpoch || output.stepGeneration != snapshot.stepGeneration) {
            if (TUNNEL.matches(receiver)) TUNNEL.cancel();
            output.firstMainPending = true;
            output.route.ready(null, false);
            DanpungTurn.emittedMeters = -1;
            // The step on screen under a new number has the same arrow and road. Its distance may still wait.
            if (!snapshot.sameState(output.route.confirmed)) DanpungResend.blank(DanpungGuide.AA);
        }
        output.epoch = snapshot.routeEpoch;
        output.stepGeneration = snapshot.stepGeneration;
        // Only step zero owns the OEM main. A later fork may own the lane strip.
        output.pendingMain = hasCurrentMain(snapshot);
        if (output.pendingMain) output.mainBlocked = true;
        else blockMain(receiver, output);
    }

    private static void acceptDisplay(Object receiver, DanpungNav.Snapshot snapshot, int status, long now)
            throws Exception {
        DanpungArrival.cancel();
        Output out = OUTPUTS.get(receiver);
        if (out != null) {
            out.route.keeping = false;
            if (out.epoch != 0 && out.epoch != snapshot.routeEpoch) {
                out.route.reset();
                DanpungLaneEstimate.withdraw();
                DanpungStandard.releaseHold();
                DanpungResend.blank(DanpungGuide.AA);
            }
            boolean flush = out.route.change() && out.route.pending();
            if (!flush && mayKeep(receiver, out) && DanpungMainOwner.ownsActive(1)
                    && out.route.defer(receiver, snapshot, status, now,
                            TUNNEL.matches(receiver) && TUNNEL.holding(now),
                            out.semanticReady ? out.stepGeneration : 0)) {
                // Complete the transport scope normally. No mutation of the last
                // confirmed turn, HUD list, lanes, gauge or resend cache.
                DanpungNav.armSuppression(receiver, now);
                return;
            }
            if (out.route.keeping) snapshot = DanpungNav.snapshot(receiver, now);
        }
        if (!render(receiver, snapshot, now)) { invalidate(receiver); return; }
        out = OUTPUTS.get(receiver);
        // Passage clears AA ownership while the next road may still be waiting
        // for its position. Recover only its own callback, never over a CP main.
        boolean buffering = out.passed && out.route.buffering();
        int[] receipt = {status, out.route.same(snapshot) ? 1 : 0, out.route.pending() ? 1 : 0,
                out.passed ? 1 : 0, buffering ? 1 : 0,
                buffering && DanpungMainOwner.peer(1).length() != 0 ? 1 : 0,
                out.epoch != snapshot.routeEpoch || out.stepGeneration != snapshot.stepGeneration ? 1 : 0,
                out.route.keeping ? 1 : 0};
        int plan = decide(PREPARE, receipt, now, 0);
        if (plan < 0) { invalidate(receiver); return; }
        if ((plan & 1) != 0) prepareMain(receiver, out, snapshot);
        DanpungNav.armSuppression(receiver, now);
        if ((plan & 2) != 0) {
            out.route.deliver(receiver, true, false);
            if (out.pendingMain) { out.pendingMain = false; blockMain(receiver, out); }
        } else if ((plan & 4) != 0) out.route.cancel();
    }

    /** Resolve a bounded candidate even when the phone sends no more packets. */
    static void resume(Object receiver, DanpungAaRoute route, long now) {
        Output out = OUTPUTS.get(receiver);
        if (out == null || out.route != route || !route.pending()) return;
        boolean changed = route.change();
        if (!changed && now < route.filter.deadline) return;
        if (DanpungNav.assembling(receiver, now)) {
            // A newer COMMIT will replace or re-evaluate this candidate. Never call
            // back into GPM while chunks of a different message are still arriving.
            if (!DanpungGuide.post(route, DanpungNav.ASSEMBLY_MS)) route.cancel();
            return;
        }
        DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, now);
        boolean current = hasCurrentMain(s), same = current && route.same(s);
        int[] receipt = {current ? 1 : 0, same ? 1 : 0, same && mayKeep(receiver, out) ? 1 : 0,
                DanpungMainOwner.ownsActive(1) ? 1 : 0, changed ? 1 : 0,
                route.filter.waiting == DanpungRouteFilter.RISE ? 1 : 0, route.filter.late ? 1 : 0, route.whole ? 1 : 0};
        int plan = decide(RESUME, receipt, now, 0);
        if (plan <= 0) { route.cancel(); return; }
        if (plan == 1) {
            route.filter.expired(s.stepGeneration);
            route.detach();
            return;
        }
        try {
            boolean needTurn = out.epoch != s.routeEpoch || out.stepGeneration != s.stepGeneration;
            if (!render(receiver, s, now)) { route.cancel(); return; }
            if (needTurn) prepareMain(receiver, out, s);
            route.filter.expired(s.stepGeneration);
            route.deliver(receiver, needTurn, true);
            if (out.pendingMain) { out.pendingMain = false; blockMain(receiver, out); }
        } catch (Throwable unavailable) {
            route.cancel();
            if (out.pendingMain) { out.pendingMain = false; blockMain(receiver, out); }
        }
    }

    /** Capture the exact OEM display unit and precision for a delayed sample. */
    public static boolean distance(Object receiver, int meters, int display, int unit) {
        synchronized (DanpungLane.class) {
            Output out = OUTPUTS.get(receiver);
            if (out != null && out.route.pending() && !out.route.delivering) {
                long now = DanpungGuide.now();
                if (DanpungNav.suppressLegacy(receiver, now))
                    out.route.rememberDistance(DanpungNav.snapshot(receiver, now), meters, display, unit);
                return false;
            }
            return distance(receiver);
        }
    }

    /** First hook in GPM.onNextTurnDistance, before the legacy A/B estimator. */
    public static boolean distance(Object receiver) {
        synchronized (DanpungLane.class) {
            if (!acceptReceiver(receiver)) return false;
            try {
                long now = DanpungGuide.now();
                legacyCallback(true, now);
                Output active = OUTPUTS.get(receiver);
                if (active != null && active.route.pending() && !active.route.delivering) return false;
                if (!semanticScope(receiver, now)) {
                    heard(receiver, false);
                    return true;
                }
                DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
                if (hasCurrentMain(snapshot)) {
                    Output output = OUTPUTS.get(receiver);
                    boolean pass = output != null && output.semanticReady && output.semanticSlot
                            && output.epoch == snapshot.routeEpoch && output.stepGeneration == snapshot.stepGeneration
                            && DanpungTurn.richDistance(output.event, output.side);
                    traceMain(receiver, snapshot, output == null ? -1 : output.event,
                            output == null ? 0 : output.side, pass ? 5 : 6, now);
                    if (pass) heard(receiver, false);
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
        int[] prior = {index, output.legacy != null && output.legacy.present ? 1 : 0,
                output.legacyEpoch == snapshot.routeEpoch && output.legacyGeneration == snapshot.stepGeneration ? 1 : 0};
        int legacy = decide(LEGACY, prior, now, output.legacyAt);
        boolean useLegacy = legacy == 1;
        if (useLegacy) frame = output.legacy.frame();
        else if (legacy != 0) output.legacy = null;
        boolean ownerChanged = activeReceiver == null || activeReceiver.get() != receiver
                || output.cluster == null || output.cluster.get() != cluster
                || DanpungGuide.phoneSuperseded(DanpungGuide.AA);
        Object previous = activeReceiver == null ? null : activeReceiver.get();
        if (previous != null && previous != receiver) {
            retireReceiver(previous);
            DanpungResend.session(DanpungGuide.AA);
        }
        RETIRED_LEGACY.remove(receiver); // A complete validated semantic update is a fresh owner boundary.
        output.legacyOnly = false; output.legacyRetired = false;
        output.cluster = new WeakReference<Object>(cluster);
        activeReceiver = new WeakReference<Object>(receiver);
        output.rich = true; // failure cleanup must release an ownership claim made below
        if (ownerChanged) DanpungGuide.richClaim(cluster);
        int meters = useLegacy || unrepresentable ? -1 : snapshot.distanceForStep(index);
        int arrow = index < 0 || unrepresentable ? 0 : snapshot.steps.get(index).hint;
        int side = Math.max(0, decide(LANE_SIDE, NO_DATA, now, arrow));
        DanpungGuide.rich(cluster, frame[1] & 255, side, arrow, meters);
        byte[] send = DanpungLane.aaGate(cluster, frame);
        int diagnosticOutput = send == null ? 0 : 2;
        if (send != null && (ownerChanged || output.sent == null || !same(output.sent, send))) {
            send(cluster, send);
            output.sent = send.clone();
            diagnosticOutput = 1;
        }
        output.rich = true;
        output.at = now;
        if (output.route.filter.distanceAt() < 0 || snapshot.positionAt == now
                && snapshot.currentDistance != output.route.filter.distance()) {
            output.moving = 0;
            output.kmh = -1;
        }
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

    /** Format once on the live trace path. Keep the ordinary file fence and timestamp in note(). */
    private static void logMetric(StringBuilder message) {
        try {
            if (DanpungLog.on()) {
                DanpungLane.note("aa", message.toString());
            } else if (DanpungLog.metrics()) {
                android.util.Log.i(DanpungLane.TAG, message.insert(0, "dp src=aa ").toString());
            }
        } catch (Throwable ignored) { /* Keep subsequent diagnostics independent. */ }
    }

    /** Diagnostics are observations only; failure must never alter navigation or suppression. */
    private static void trace(Object receiver, long now, int frame, int gate, int output) {
        try {
            if (!DanpungLog.metrics()) return;
            DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            logMetric(diagnosticLine(d, snapshot, frame, gate, output));
            StringBuilder lane = laneLine(d, snapshot);
            if (lane != null) logMetric(lane);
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
            if (!DanpungLog.metrics()) return;
            DanpungLane.metric("aa", "navlegacy v=2 seq=" + diagnosticSequence(DanpungNav.diagnostics(receiver))
                    + " status=" + r.status + " reason=" + r.reason + " lanes=" + r.laneCount
                    + " dirs=" + r.directionCount + " preferred=" + r.preferredLanes
                    + " recommended=" + r.recommendedDirections + " ambiguous=" + r.ambiguousLanes
                    + " selected=" + (selected ? 1 : 0) + " output=" + output);
        } catch (Throwable ignored) { }
    }

    /** Numeric/enum/count grammar only: no packet, instruction, address, road, CRC or content hash. */
    private static StringBuilder diagnosticLine(DanpungNav.Diagnostics d, DanpungNav.Snapshot snapshot,
                                                int frame, int gate, int output) {
        StringBuilder b = new StringBuilder(320).append("navdiag v=1 seq=");
        b.append(diagnosticSequence(d));
        b.append(" kind=").append(d == null ? 0 : d.kind);
        b.append(" bytes=").append(d == null ? 0 : d.length);
        b.append(" scan=").append(d == null ? DanpungNav.DIAG_UNAVAILABLE : d.scanStatus);
        b.append(" parse=").append(d == null ? 0 : d.parseStatus);
        b.append(" level=").append(d == null ? -1 : d.failureLevel);
        b.append(" fields=").append(d == null ? 0 : d.wireFields);
        b.append(" steps=").append(d == null ? 0 : d.stepFields);
        b.append(" lanes=");
        if (d == null || d.stepCount == 0) b.append('-');
        else for (int i = 0; i < d.stepCount; i++) {
            if (i != 0) b.append(',');
            b.append(d.laneFields(i));
        }
        b.append(" dirs=").append(d == null ? 0 : d.directions);
        b.append(" shapes=").append(d == null ? 0 : d.shapes);
        b.append(" recfields=").append(d == null ? 0 : d.recommendations);
        b.append(" unknown=").append(d == null ? 0 : d.unknownFields);
        b.append(" overflow=").append(d != null && d.unknownOverflow ? 1 : 0);
        int tagCapped = 0;
        if (d != null) for (int i = 0; i < d.tagCount; i++) {
            if (d.tagNumber(i) > 65535) tagCapped = 1;
        }
        // Larger unknown field IDs share an explicit sentinel; no long digit strings in logs.
        b.append(" tagcap=").append(tagCapped);
        b.append(" tags=");
        if (d == null || d.tagCount == 0) b.append('-');
        else for (int i = 0; i < d.tagCount; i++) {
            if (i != 0) b.append(',');
            b.append(d.tagLevel(i)).append('.').append(Math.min(d.tagNumber(i), 65536)).append('.')
                    .append(d.tagWire(i)).append('.').append(d.tagRepeats(i));
        }
        b.append(" psteps=").append(snapshot == null ? 0 : snapshot.steps.size());
        b.append(" planes=");
        int parsedDirections = 0, parsedRecommendations = 0;
        if (snapshot == null || snapshot.steps.isEmpty()) b.append('-');
        else for (int i = 0; i < snapshot.steps.size(); i++) {
            if (i != 0) b.append(',');
            DanpungNav.Step step = snapshot.steps.get(i);
            b.append(step.lanes.size());
            parsedDirections += step.directions;
            parsedRecommendations += step.marked + step.unsupported;
        }
        b.append(" pdirs=").append(parsedDirections).append(" prec=").append(parsedRecommendations);
        b.append(" selected=").append(snapshot == null ? -1 : snapshot.laneIndex());
        b.append(" frame=").append(frame).append(" gate=").append(gate).append(" output=").append(output);
        return b;
    }

    private static long diagnosticSequence(DanpungNav.Diagnostics d) {
        return d == null || d.sequence <= 0 ? 0 : (d.sequence - 1) % 99999999L + 1;
    }

    static byte[] frame(DanpungNav.Step step) {
        if (step.reason != 0) return null;
        return step.lanes.isEmpty() ? DanpungLane.clearFrame(null)
                : DLanesBridge.aaFrame(step.rows(), step.type(), true, true);
    }

    private static StringBuilder laneLine(DanpungNav.Diagnostics d, DanpungNav.Snapshot snapshot) {
        int index = snapshot == null ? -1 : snapshot.laneIndex();
        if (index < 0) return null;
        DanpungNav.Step step = snapshot.steps.get(index);
        return new StringBuilder(110).append("navlane v=1 seq=").append(diagnosticSequence(d))
                .append(" step=").append(index).append(" lanes=").append(step.lanes.size())
                .append(" dirs=").append(step.directions).append(" unrep=").append(step.reason)
                .append(" pshape=").append(step.shapes).append(" rec=").append(step.marked)
                .append(" unkrec=").append(step.unsupported);
    }

    static boolean same(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    static void send(Object cluster, byte[] frame) throws Exception {
        try {
            Method method = cluster.getClass().getMethod("updateLaneInfo", byte[].class);
            method.invoke(cluster, new Object[] {frame});
        } catch (Exception failed) {
            DanpungResend.forget(DanpungGuide.AA);
            throw failed;
        }
    }

    static void invalidate(Object receiver) {
        if (TUNNEL.matches(receiver)) TUNNEL.cancel();
        Output output = OUTPUTS.get(receiver);
        if (output != null && output.legacyOnly) {
            try { clearIndependentLegacy(receiver, output, true); }
            catch (Throwable ignored) { /* retain its actual output for a later bounded cleanup retry */ }
        }
        if (output != null) output.route.reset();
        boolean wasRich = output != null && output.rich, held = output != null && output.holding;
        if (held) { output.holding = false; DanpungGuide.AA.richHeld = false; }
        if (wasRich) retireLegacy(receiver);
        if (output != null && (output.semanticSlot || output.mainBlocked || held)) blockMain(receiver, output);
        // A main that stays up needs its owner here, or nothing could end it.
        if (output == null || (!output.mainBlocked && !output.legacyOnly && !output.mainOwned)) OUTPUTS.remove(receiver);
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
        DanpungLaneEstimate.withdraw();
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
            if (!semanticScope(receiver, DanpungGuide.now())) {
                output.route.reset();
                output.passed = false;
                output.mainBlocked = false; output.pendingMain = false;
                output.semanticSlot = false;
                output.awaitAt = 0L; 
                return;
            }
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, DanpungGuide.now());
            if (!hasCurrentMain(snapshot)) return;
            if (!nativeMatches(snapshot.steps.get(0).type(), event, side)) return;
            output.passed = false;
            output.mainBlocked = false; output.pendingMain = false;
            output.semanticReady = true; output.semanticSlot = true;
            output.event = event; output.side = side;
            output.epoch = snapshot.routeEpoch; output.stepGeneration = snapshot.stepGeneration;
            
            // The first turn of a wait sets the bound; a repeated turn inside it never extends it.
            // An expired wait (no distance, or a failed one) is re-armed by the next turn (C3 review).
            long now = DanpungGuide.now();
            long at = output.awaitAt;
            if (decide(AWAIT, NO_DATA, now, at) != 1) output.awaitAt = Math.max(1L, now);
        }
    }

    static int turnType(Object receiver, int event, int side) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            if (event >= 0x20 || !semanticScope(receiver, now)) return 0;
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            if (!hasCurrentMain(snapshot)) return 0;
            int type = snapshot.steps.get(0).type();
            return nativeMatches(type, event, side) ? type : 0;
        }
    }

    /** Only the GPM ahead list calls this. Zero leaves its original selector in charge. */
    public static int aheadFork(int event, int side) {
        return Math.max(0, decide(AHEAD, new int[]{event, side,
                DanpungRoutePolicy.current().alternateFork ? 1 : 0}, 0, 0));
    }

    /** Correct the cached HUD next icon only for an unambiguous current list. */
    public static int nextIcon(Object receiver, int fallback) {
        synchronized (DanpungLane.class) {
            Output out = OUTPUTS.get(receiver);
            if (out == null || !out.semanticSlot || !out.semanticReady || out.mainBlocked
                    || out.route.blocksDrawing(DanpungGuide.now()) || !mayKeep(receiver, out)) return fallback;
            DanpungNav.Snapshot s = out.route.drawing(receiver, DanpungGuide.now());
            if (!hasCurrentMain(s) || s.routeEpoch != out.epoch || s.stepGeneration != out.stepGeneration)
                return fallback;
            if (s.steps.size() < 2) return 0;
            int next = s.steps.get(1).type();
            int icon = decide(NEXT, new int[]{next, DanpungRoutePolicy.current().alternateFork ? 1 : 0}, 0, 0);
            return icon > 0 ? icon : fallback;
        }
    }

    // Only loaded for a roundabout. The regional flag is constant for a given firmware.
    private static final class Region {
        static final boolean AU = australian();
        private static boolean australian() {
            try {
                Class<?> info = Class.forName("com.google.android.projection.sink.d.d");
                return Boolean.TRUE.equals(info.getMethod("isAU").invoke(null));
            } catch (Throwable unknown) { return false; }
        }
    }

    /** Pass facts to libDAA in one integer. All direction and angle selection stays native. */
    public static int circleInput(Object receiver, int icon) {
        if (!(icon >= 0x60 && icon <= 0x6a || icon >= 0xc0 && icon <= 0xca)) return 0;
        int facts = Region.AU ? 4 : 0;
        try {
            String setting = android.os.SystemProperties.get("persist.danpung.aa.circle", "auto");
            if ("cw".equals(setting)) facts |= 1;
            if ("ccw".equals(setting)) facts |= 2;
            synchronized (DanpungLane.class) {
                Output out = OUTPUTS.get(receiver);
                if (out == null || activeReceiver == null || activeReceiver.get() != receiver) return facts;
                DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, DanpungGuide.now());
                if (s == null || s.steps.isEmpty()) return facts;
                DanpungNav.Maneuver turn = s.steps.get(0).maneuver;
                if (turn == null) return facts;
                int mode = decide(CIRCLE, new int[]{facts, turn.type, out.event, out.side,
                        turn.hasAngle ? turn.angle : -1, facts(out, s)}, 0, 0);
                if (mode >= 0) facts = mode;
            }
        } catch (Throwable unavailable) { }
        return facts;
    }

    static boolean nativeMatches(int type, int event, int side) {
        return decide(MATCH, new int[]{type, event, side}, 0, 0) == 1;
    }

    /** A maneuver type the OEM main slot can draw: its native event is known (1..50; UNKNOWN 0 has none). */
    static boolean hasNativeMain(int type) {
        return decide(KNOWN, NO_DATA, 0, type) == 1;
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
            if (!semanticScope(receiver, now)) return false;
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            return hasCurrentMain(snapshot) && nativeMatches(snapshot.steps.get(0).type(), event, side);
        }
    }

    static boolean currentDistance(Object receiver) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            Output out = OUTPUTS.get(receiver);
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            return semanticScope(receiver, now) && hasCurrentMain(snapshot) && out != null
                    && out.semanticReady && out.semanticSlot && out.epoch == snapshot.routeEpoch
                    && out.stepGeneration == snapshot.stepGeneration;
        }
    }

    /** Publish the accepted raw distance before unblocking the cluster handler. */
    static void distancePassed(Object receiver, int meters) {
        synchronized (DanpungLane.class) {
            DanpungTurn.emittedMeters = meters;
            Output out = OUTPUTS.get(receiver);
            if (out != null && out.semanticReady && out.semanticSlot) {
                out.awaitAt = 0L;
                DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, DanpungGuide.now());
                if (hasCurrentMain(s) && s.currentDistance == meters) {
                    out.passed = false;
                    out.route.ready(s, out.firstMainPending && s.routeEpoch == out.epoch && s.stepGeneration == out.stepGeneration);
                }
            }
        }
    }

    private static final AaTunnel TUNNEL = new AaTunnel();

    /** Only a genuine AA metric POSITION for the selected semantic step
     * can seed a countdown. The phone owns all route and recommendation data. */
    private static final class AaTunnel extends DanpungTunnelDrive {
        private Output output;
        private long epoch, generation;
        private int event, side, projection, angle, type;
        private long clearedEpoch, clearedStep;
        /** The estimate blanked the HUD list, and GPM does not know it yet. back: the main that returned without it, or 0. */
        private boolean blanked;
        private long back;

        AaTunnel() { super(1, DanpungLane.class); }
        void forget() { output = null; }

        boolean allowApproach(int meters, long now) {
            if (output == null) return false;
            DanpungAaRoute route = output.route;
            DanpungNav.Snapshot step = route.confirmed;
            if (step == null || step.position == null || step.position.destinationEstimates.isEmpty()) return false;
            DanpungNav.Distance total = step.position.destinationEstimates.get(0).distance;
            int[] data = {event, meters, step.steps.size(), step.destinations.size(), step.position.destinationEstimates.size(),
                    total != null && total.hasRawMeters ? total.meters : -1, DanpungStandard.speedNow(now),
                    route.policy.gap, route.policy == DanpungRoutePolicy.current() ? 1 : 0, route.pending() ? 1 : 0, route.whole ? 1 : 0};
            return decide(APPROACH, data, now, 0) == 1;
        }

        boolean replaced() { return output.route.filter.replaces(); }

        int nearTarget(int meters, int moved, int elapsed, int speed, int gear) {
            try {
                int target = DAaBridge.nativeNearTurn(meters, moved, elapsed, speed, gear,
                        output.route.policy.gapSeconds * 1000);
                // Keep sampling motion while only a state is pending. A real
                // cancellation (gear, stale sample, speed or time) still wins.
                return target >= 0 && output.route.pending() && !output.route.whole ? -1 : target;
            } catch (LinkageError unavailable) { return -2; }
        }

        boolean owns(Object receiver, Object service) throws Exception {
            return output != null && output == OUTPUTS.get(receiver) && output.semanticSlot
                    && output.semanticReady && !output.mainBlocked && output.mainOwned
                    && output.epoch == epoch && output.stepGeneration == generation
                    && activeMainReceiver != null && activeMainReceiver.get() == receiver
                    && output.event == event && output.side == side && !DanpungTurn.broken
                    && !DanpungArrival.ending(receiver) && cluster(receiver) == service
                    && DanpungMainOwner.ownsActive(1) && !DanpungGuide.clearSuperseded(DanpungGuide.AA);
        }

        int open(Object receiver, int icon, float degrees, int unit, int code) throws Exception {
            long now = DanpungGuide.now();
            Output out = OUTPUTS.get(receiver);
            DanpungNav.Snapshot s = out == null ? null : out.route.drawing(receiver, now);
            if (out == null || s == null || s.steps.isEmpty()) { cancel(); return -1; }
            int flags = facts(out, s) | (s.positionFresh ? 128 : 0) | (out.route.readyAt == s.positionAt ? 256 : 0)
                    | (s.position != null && s.position.distance != null && s.position.distance.hasRawMeters ? 512 : 0);
            int[] data = {flags, icon, unit, s.steps.get(0).type(), out.event, out.side,
                    s.currentDistance, DanpungTurn.emittedMeters, DanpungTurn.emittedEvent, DanpungTurn.emittedSide};
            if (decide(OPEN, data, now, 0) != 1) { cancel(); return -1; }
            boolean same = output == out && epoch == out.epoch && generation == out.stepGeneration
                    && event == out.event && side == out.side;
            int corrected = preview(receiver, same, s.currentDistance, s.positionAt, code, now);
            output = out;
            epoch = out.epoch;
            generation = out.stepGeneration;
            event = out.event; side = out.side;
            projection = icon; angle = (int) degrees; type = DanpungTurn.emittedType;
            return corrected;
        }

        void received(Object receiver, Output out, long now) {
            try {
                DanpungNav.Snapshot s = out.route.confirmed;
                if (out != output || !out.semanticSlot || !hasCurrentMain(s)
                        || epoch != s.routeEpoch || generation != s.stepGeneration
                        || out.route.readyAt != s.positionAt || s.currentDistance != DanpungTurn.emittedMeters) {
                    cancel();
                    return;
                }
                sent(receiver, cluster(receiver), s.currentDistance, s.positionAt, now);
            } catch (Throwable unavailable) { cancel(); }
        }

        int[] format(int meters) {
            return DanpungStandard.formatHeld(event, side, projection, angle, meters, type);
        }

        int submit(Object service, int[] a, float d, int unit, int code) {
            return DAaBridge.submitTbt(service, a[0], a[3], a[1], d, 0, 0, unit, a[2], code);
        }

        @Override long[] phone(Object receiver, long now) {
            DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, now);
            // Not currentDistance: that is -1 once the phone has been silent for 15 s.
            return s == null || s.position == null || s.position.distance == null ? super.phone(receiver, now)
                    : new long[]{s.position.distance.meters, s.positionAt};
        }

        void passage(Object receiver, Object service, int[] done) throws Exception {
            // Do not destroy the parser: an accurate POSITION for this same
            // STATE may still arrive inside the normal AA freshness window.
            if (!owns(receiver, service)) return;
            clearedEpoch = epoch;
            clearedStep = generation;
            blanked = true;
            back = 0;
            DanpungResend.blank(DanpungGuide.AA);
            done[0] = DanpungResend.arrivalList(service, 0) ? 1 : -1;
            if (!owns(receiver, service)) return;
            Class<?> n = Integer.TYPE;
            try {
                service.getClass().getMethod("updateTBTSubInfo2C", n, n, n, n, n, n, n, n, n)
                        .invoke(service, 0, 0, 0, 0, 0, 0, 0, 0, 0);
                done[1] = 1;
            } catch (Throwable unavailable) { done[1] = -1; }
            if (!owns(receiver, service)) return;
            DanpungLaneEstimate.withdraw();
            // clearMain can release this tunnel. Keep the receipt on the
            // receiver until another accepted turn or distance reaches GPM.
            Output cleared = output;
            done[2] = clearMain(receiver, cleared);
            if (done[2] == 1) cleared.passed = true;
        }

        /**
         * After each confirmed main of GPM, which sends the HUD list right after it, but only when the list differs from
         * the last one it sent. Not before the main: without an answer no list follows, and the order would wait for a
         * later drawing, even of a discarded turn. GPM does not know of the blank above: without this the arrow stays
         * away until another arrow or road name comes. sendHudBlank() resets the same field, which our GPM rules add for
         * both firmware generations. After a failure the arrow stays away. If the cleared turn comes back with less than
         * three seconds to go, the next estimate is about to clear it again: the arrow waits for three seconds, or it
         * would blink every two seconds with a phone that keeps repeating a small distance.
         * The same reset brings back the 2 s repeat whenever we have no list to repeat for this cluster while the guidance
         * goes on: a new step number with the same arrow and road, an unconfirmed main, a silent phone. The list that GPM
         * then sends is stored at once, so this happens once per loss and not with every main. Not for a phone without
         * STATE messages.
         */
        void listAgain(Object receiver) {
            Output out = OUTPUTS.get(receiver);
            if (out == null || !out.semanticReady
                    || !blanked && (DanpungGuide.AA.live != 1 || DanpungResend.hasList())) return;
            try {
                long now = DanpungGuide.now();
                DanpungNav.Snapshot s = out.route.drawing(receiver, now);
                if (s != null && out.epoch == clearedEpoch && out.stepGeneration == clearedStep
                        && s.currentDistance >= 0
                        && s.currentDistance * 3600L < DanpungStandard.speedNow(now) * 3000L) {
                    if (back == 0) back = now;
                    if (now - back < 3000L) return;
                }
                blanked = false;
                Field sent = receiver.getClass().getDeclaredField("mHudType");
                sent.setAccessible(true);
                sent.setInt(receiver, -1);
            } catch (Throwable unavailable) { }
        }

        /** Called right after the main and, for a changed arrow, the HUD list were sent. Records only. */
        void note(Object receiver, float distance, int unit, int[] hud) {
            try {
                Output out = OUTPUTS.get(receiver);
                shownAgain(receiver, out != null && out.epoch == clearedEpoch && out.stepGeneration == clearedStep,
                        DanpungResend.hasList(), hud == null ? (int) DanpungStandard.meters(distance, unit) : metres(hud),
                        DanpungGuide.now());
            } catch (Throwable ignored) { }
        }
    }

    public static int tunnelDistance(Object receiver, int icon, float degrees, int unit, int error) {
        synchronized (DanpungLane.class) {
            try {
                DanpungTurn.tunnelMeters = -1;
                if (DanpungTunnelDrive.enabled()
                        || DanpungRoutePolicy.current().gap != DanpungRoutePolicy.ORIGINAL) {
                    DanpungTurn.tunnelMeters = TUNNEL.open(receiver, icon, degrees, unit, error);
                    return DanpungTurn.tunnelMeters;
                }
            } catch (Throwable unavailable) { }
            TUNNEL.cancel();
            return -1;
        }
    }

    public static int[] hudDistance(Object receiver, float distance, int unit) {
        synchronized (DanpungLane.class) {
            int[] hud = DanpungStandard.hud(distance, unit);
            if (TUNNEL.matches(receiver) && (unit == 0 || unit == 1)) {
                int corrected = TUNNEL.override(DanpungGuide.now());
                if (corrected > 0) hud = DanpungTunnelDrive.hud(corrected);
            }
            TUNNEL.note(receiver, distance, unit, hud);
            return hud;
        }
    }

    /** Only the first send of the selected step can replace an uninitialized metric display. */
    public static float mainDistance(Object receiver, float display, int unit) {
        if (display != 0f || unit != DanpungStandard.UNIT_M) return display;
        synchronized (DanpungLane.class) {
            Output out = OUTPUTS.get(receiver);
            if (out == null) return display;
            DanpungNav.Snapshot snapshot = out.route.drawing(receiver, DanpungGuide.now());
            if (!hasCurrentMain(snapshot)) return display;
            int meters = decide(INITIAL, new int[]{facts(out, snapshot),
                    snapshot.distanceForStep(0), DanpungTurn.emittedMeters}, 0, 0);
            return meters > 0 ? meters : display;
        }
    }

    /** Guard the OEM handler as well as callbacks, so queued refreshes cannot resurrect an invalid slot. */
    public static boolean allowMain(Object receiver) {
        synchronized (DanpungLane.class) {
            if (DanpungArrival.ending(receiver)) return false;
            Output out = OUTPUTS.get(receiver);
            // A blocked main still goes on to its clear below.
            if ((out == null || !out.mainBlocked) && !mayDraw(receiver)) return false;
            if (out == null) return true;
            if (out.mainBlocked && out.route.pending() && !out.route.delivering) return false;
            DanpungTurn.arrivalOnEnd = out.semanticSlot && out.event == 19
                    && DanpungArrival.enabled();
            if (DanpungTurn.arrivalOnEnd) DanpungStandard.holdSpeed(DanpungGuide.now());
            if (!out.mainBlocked) {
                if (out.awaitAt == 0L) return true;
                long now = DanpungGuide.now();
                if (decide(AWAIT, NO_DATA, now, out.awaitAt) == 1) {
                    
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

    /** A negative native result is neither a success nor permission to send the same call locally. */
    public static void unconfirmed(Object receiver) {
        synchronized (DanpungLane.class) {
            if (staleReceiver(receiver)) return;
            if (TUNNEL.matches(receiver) || TUNNEL.output == OUTPUTS.get(receiver)) TUNNEL.cancel();
            DanpungArrival.uncertain(receiver);
            Output out = OUTPUTS.get(receiver);
            if (out != null) {
                long now = DanpungGuide.now();
                out.route.unconfirmed(DanpungNav.snapshot(receiver, now), now);
            }
            DanpungArrival.cancel();
            DanpungLaneEstimate.withdraw();
            DanpungResend.blank(DanpungGuide.AA);
        }
    }

    /** Exact hook after the successful OEM main API call; attempted callbacks do not claim output. */
    public static void mainSent(Object receiver) {
        synchronized (DanpungLane.class) {
            if (replaced(receiver)) return;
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
            rival = "";
            long now = DanpungGuide.now();
            if (out.semanticSlot) {
                out.route.sent(DanpungNav.snapshot(receiver, now), now);
                out.route.publishLane(out.event, out.side, now);
            } else DanpungLaneEstimate.withdraw();
            TUNNEL.received(receiver, out, now);
            TUNNEL.listAgain(receiver);
        }
    }

    private static void blockMain(Object receiver, Output out) {
        out.mainBlocked = true;
        out.semanticReady = false; out.semanticSlot = false;
        out.awaitAt = 0L;
        clearMain(receiver, out);
    }

    /**
     * Main-only stock blank. Do not touch the trip, phone lane strip, connection or other owner.
     * The result is for records only: 1 sent, 0 not ours or no cluster, -1 failed or unconfirmed.
     */
    private static int clearMain(Object receiver, Output out) {
        if (TUNNEL.matches(receiver)) TUNNEL.cancel();
        if (!out.mainOwned || activeMainReceiver == null || activeMainReceiver.get() != receiver) return 0;
        if (!DanpungMainOwner.canClear(1) || DanpungGuide.clearSuperseded(DanpungGuide.AA)) {
            out.mainOwned = false; return 0;
        }
        try {
            Object cluster = cluster(receiver);
            if (cluster == null) return 0;
            int status = DAaBridge.clearTbt(cluster);
            if (status < 0) {
                // Retire this receipt without claiming success or submitting the same blank twice.
                out.mainOwned = false;
                return -1;
            }
            Method local = status > 0 ? DanpungStandard.localClearTarget(cluster) : null;
            if (!DanpungMainOwner.canClear(1) || DanpungGuide.clearSuperseded(DanpungGuide.AA)) {
                out.mainOwned = false;
                return status == 0 ? 1 : 0;
            }
            if (local != null) DanpungStandard.clearLocally(local, cluster);
            DanpungStandard.tbtAa(0, 0, 0f, 0f, -1, 0, 0, 0, -1);
            DanpungStandard.releaseHold(); 
            out.mainOwned = false;
            DanpungMainOwner.cleared(1);
            traceMain(receiver, DanpungNav.snapshot(receiver, DanpungGuide.now()), -1, 0, 3, DanpungGuide.now());
            return 1;
        } catch (Throwable ignored) {
            traceMain(receiver, DanpungNav.snapshot(receiver, DanpungGuide.now()), -1, 0, 4, DanpungGuide.now());
            return -1;
        }
    }

    private static void traceMain(Object receiver, DanpungNav.Snapshot snapshot, int event, int side,
                                  int decision, long now) {
        try {
            if (!DanpungLog.metrics()) return;
            DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
            int type = snapshot == null || snapshot.steps.isEmpty() ? 0 : snapshot.steps.get(0).type();
            logMetric(new StringBuilder(128).append("navmain v=1 seq=").append(diagnosticSequence(d))
                    .append(" kind=").append(d == null ? 0 : d.kind).append(" type=").append(Math.max(0, Math.min(65536, type)))
                    .append(" primary=").append(snapshot == null ? -1 : snapshot.primaryIndex())
                    .append(" event=").append(Math.max(-1, Math.min(255, event))).append(" side=").append(Math.max(0, Math.min(255, side)))
                    .append(" scope=").append(DanpungNav.suppressLegacy(receiver, now) ? 1 : 0).append(" decision=").append(decision)
                    .append(" meters=").append(snapshot == null ? -1 : Math.min(10000000, snapshot.currentDistance)));
        } catch (Throwable ignored) { }
    }

    /** Never touch the shared publication, session or retransmit buffers for an old GPM object. */
    private static void retireReceiver(Object receiver) {
        retireLegacy(receiver);
        Output retired = OUTPUTS.remove(receiver);
        if (retired != null) retired.route.reset();
        DanpungNav.end(receiver);
        if (activeMainReceiver != null && activeMainReceiver.get() == receiver) activeMainReceiver = null;
    }

    static boolean retired(Object receiver) { return RETIRED_LEGACY.containsKey(receiver); }

    public static void destroying(Object receiver) {
        synchronized (DanpungLane.class) {
            if (DanpungArrival.retaining(receiver)) DanpungArrival.cancel();
            // A CP takeover can deny the preceding stock clear. A closed
            // manager must never retire its successor on an early stop().
            // Drop only this instance, without ending the shared session.
            if (activeReceiver != null && activeReceiver.get() == receiver) activeReceiver = null;
            if (activeMainReceiver != null && activeMainReceiver.get() == receiver) activeMainReceiver = null;
            if (lastReceiver != null && lastReceiver.get() == receiver) lastReceiver = null;
        }
    }

    private static boolean anotherReceiver(Object receiver) {
        Object active = activeReceiver == null ? null : activeReceiver.get();
        if (active == null && activeMainReceiver != null) active = activeMainReceiver.get();
        return active != null && active != receiver;
    }

    /** A new manager may take over. A retired one cannot take the current manager's place. */
    private static boolean replaced(Object receiver) {
        return retired(receiver) && anotherReceiver(receiver);
    }

    private static boolean staleReceiver(Object receiver) {
        if (!anotherReceiver(receiver)) return false;
        retireReceiver(receiver);
        return true;
    }

    public static boolean canClear(Object receiver) {
        synchronized (DanpungLane.class) {
            if (staleReceiver(receiver) || !DanpungMainOwner.canClear(1)) return false;
            DanpungResend.blank(DanpungGuide.AA);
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

    /** Reject a late callback before it can change the stop target, the route or the speaker's peer receipt. */
    private static boolean acceptReceiver(Object receiver) {
        if (replaced(receiver)) return false;
        if (receiver != null && (lastReceiver == null || lastReceiver.get() != receiver)) {
            lastReceiver = new WeakReference<Object>(receiver);
        }
        return true;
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
        boolean release = false;
        synchronized (DanpungLane.class) {
            if (staleReceiver(receiver)) return false;
            if (navLive == 0 && DanpungArrival.retaining(receiver)) return false;
            if (TUNNEL.matches(receiver)) TUNNEL.cancel();
            if (speaker == null || speaker.get() == receiver) discard();
            DanpungArrival.stopped(receiver, navLive);
            DLanesBridge.sessionEnd();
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
        if (release && DanpungLog.metrics()) DanpungLane.metric("aa", "navstop v=1 live=" + (navLive != 0 ? 1 : 0) + " release=1");
        return release;
    }

    /** Caller holds the DanpungLane monitor: the same remembered-state reset as NAVIGATION_STATUS_INACTIVE. */
    private static void endGuidance() {
        DanpungLaneEstimate.withdraw();
        DanpungTurn.reset("navstop");
        try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { }
        DanpungNav.endAll();
        for (Output out : OUTPUTS.values()) {
            if (out == null) continue;
            out.route.reset();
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
                DanpungArrival.cancel();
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
        if (DanpungLog.metrics()) DanpungLane.metric("aa", "oemsound v=1 stop=" + stopped + " status=" + status);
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

    private static boolean recent(long now, long at) {
        return decide(RECENT, NO_DATA, now, at) == 1;
    }

    private static int ageWindow(long now, long at) {
        long stopped = DanpungStandard.stood;
        return decide(HELD, new int[] {(int) stopped, (int) (stopped >>> 32)}, now, at);
    }

    private static boolean canHold(Object receiver, Output out, long now) {
        int age = ageWindow(now, out.at);
        return (age == 1 || age == 2 && out == TUNNEL.output && TUNNEL.matches(receiver) && TUNNEL.holding(now))
                && mayKeep(receiver, out);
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
            boolean held = false, main = false;
            for (Object receiver : OUTPUTS.keySet()) {
                Output out = OUTPUTS.get(receiver);
                if (DanpungArrival.retaining(receiver)) continue;
                if (beat && out != null && out.rich) {
                    if (out.route.pending()) resume(receiver, out.route, now);
                    else if (out.route.change() && mayKeep(receiver, out))
                        out.route.publishLane(out.event, out.side, now);
                    moving(out, now);
                    // Only for the step the phone still has: not after a reroute or an end, nor while the display
                    // still shows the step before.
                    if (mayKeep(receiver, out) && out.semanticReady && !out.firstMainPending) {
                        DanpungStandard.stand(guidanceAt(out), now);
                        main = true;
                    }
                }
                long basis = out != null ? guidanceAt(out) : 0L;
                if (out != null && out.rich && !recent(now, basis)) {
                    // Never dismantle the phone transaction from a nested lane
                    // callback or a heartbeat. END or SCOPE_MS bounds this guard.
                    if (DanpungNav.suppressLegacy(receiver, now)) {
                        held |= out.holding;
                        continue;
                    }
                    int age = ageWindow(now, basis);
                    if ((age == 1 || age == 2 && out == TUNNEL.output && TUNNEL.holding(now)) && canHold(receiver, out, now)) {
                        // Never truncate the 15 s AA window: the next valid
                        // packet can contain only a distance for this step.
                        if (beat && !DanpungNav.assembling(receiver, now) && shouldRetire(out, now, basis)) {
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
                        && !recent(now, out.legacyAt)) legacyExpired.add(receiver);
            }
            if (beat && !main) DanpungStandard.stood = 0;
            DanpungGuide.AA.richHeld = held;
            for (Object receiver : expired) invalidate(receiver);
            for (Object receiver : moved) takeDown(receiver, now);
            for (Object receiver : legacyExpired) {
                try { clearIndependentLegacy(receiver, OUTPUTS.get(receiver), true); }
                catch (Throwable ignored) { /* retain only the failed actual output receipt for cleanup retry */ }
            }
        }
    }

    private static boolean shouldRetire(Output out, long now, long basis) {
        int speed = DanpungStandard.speedNow(now);
        int tunnel = out != TUNNEL.output ? 0 : TUNNEL.holding(now) ? 1 : TUNNEL.overdue(now, speed) ? 2 : 0;
        int plan = decide(RETIRE, new int[]{out.moving, tunnel}, now, basis);
        return plan == 1 || plan == 2 && !out.route.filter.mayBridge(out.route.policy, now, speed);
    }

    /** When the message on screen came. The filter can draw it 12 s later, but the phone was silent since then. */
    private static long heardAt(Output out) {
        DanpungNav.Snapshot last = out.route.confirmed;
        return last == null ? out.at : Math.min(out.at, last.positionAt);
    }

    private static long guidanceAt(Output out) {
        DanpungRouteFilter f = out.route.filter;
        DanpungNav.Snapshot last = out.route.confirmed;
        long distanceAt = f.distanceAt();
        int[] clocks = {out.route.policy.gap, last != null && last.routeEpoch == out.epoch
                && last.stepGeneration == out.stepGeneration ? 1 : 0, f.distance(), DanpungTurn.emittedMeters,
                (int)distanceAt, (int)(distanceAt >> 32)};
        if (decide(BASIS, clocks, out.at, out.route.readyAt) != 1) return out.at;
        return (clocks[0] & 0xffffffffL) | ((long)clocks[1] << 32);
    }

    private static void moving(Output out, long now) {
        int kmh = DanpungStandard.holdSpeed(now);
        out.route.filter.passed(now, kmh);
        long basis = guidanceAt(out);
        int[] motion = {out.moving, out.kmh, kmh};
        if (decide(MOVE, motion, now, basis) == 1) { out.moving = motion[0]; out.kmh = motion[1]; }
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
            if (!DanpungLog.metrics()) return;
            long quiet = now < out.at ? 0L : (now - out.at) / 1000L;
            DanpungLane.metric("aa", "navhold v=1 act=" + act + " kmh=" + Math.max(-1, Math.min(510, out.kmh))
                    + " quiet=" + Math.min(600L, quiet));
        } catch (Throwable ignored) { }
    }

    /** OEM guidance end already sends its clear frame; drop state without a second lane send. */
    static void endAll() {
        DLanesBridge.sessionEnd();
        synchronized (DanpungLane.class) {
            try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { } 
            for (Object receiver : OUTPUTS.keySet()) {
                OUTPUTS.get(receiver).route.reset();
                retireLegacy(receiver);
            }
            if (activeReceiver != null) retireLegacy(activeReceiver.get());
            DanpungLaneEstimate.withdraw();
            DanpungStandard.stood = 0;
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

    /**
     * The cluster of a displayed main whose own step is being repeated right now: between a STATE and its turn
     * callback, before END. Null for a new step, a blocked main and a finished state.
     */
    static Object pendingMainCluster() {
        synchronized (DanpungLane.class) {
            try {
                Object receiver = activeMainReceiver == null ? null : activeMainReceiver.get();
                Output out = receiver == null ? null : OUTPUTS.get(receiver);
                if (out == null || !out.mainOwned || !out.pendingMain || out.firstMainPending) return null;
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
            speaker = null;
            over = states = false;
            rival = "";
        }
    }

    /** DanpungAaLink resolves this by name, so the shared lane classes carry no static edge to this parser. */
    static DanpungAaLink.Port link() {
        return new Link();
    }

    private static final class Link implements DanpungAaLink.Port {
        @Override public int turn(int op, int[] state, long now, long aux) {
            return DAaBridge.projection(op, state, null, now, aux);
        }
        Link() { }
        @Override public void beat(long now) { DanpungNavBridge.beat(now); }
        @Override public boolean mainKept() { return DanpungNavBridge.mainKept(); }
        @Override public void dropMain() { DanpungNavBridge.dropMain(); }
        @Override public Object liveMainCluster() { return DanpungNavBridge.liveMainCluster(); }
        @Override public Object pendingMainCluster() { return DanpungNavBridge.pendingMainCluster(); }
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
