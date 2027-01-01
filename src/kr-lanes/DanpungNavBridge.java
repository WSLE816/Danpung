package kr.danpung;

import kr.danpung.dnative.DLanesCodec;
import kr.danpung.dnative.DAaBridge;
import kr.danpung.dnative.DLanesBridge;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
    // destroy() is terminal. Unlike a legacy lane timeout, this follows
    // each surviving Android object rather than the eight-frame archive.
    private static final WeakHashMap<Object, Boolean> CLOSED = new WeakHashMap<Object, Boolean>();
    private static WeakReference<Object> activeReceiver;
    private static Object writer;
    private static byte[] writing;
    private static void cancelWrite(Object receiver) {
        if (receiver == null || receiver == writer) {
            writer = null;
            writing = null;
        }
    }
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
            APPROACH = 6, OPEN = 7, INITIAL = 8,
            RETIRE = 12, LEGACY = 13, PREPARE = 15, RESUME = 16, LANE_SIDE = 18,
            PULSE = 208, IDLE = 28, ACCEPT = 29,
            ARCHIVE = 161, LEGACY_INPUT = 162, QUIET_COMMIT = 163, DISTANCE = 164, STOP = 165,
            CALLBACK = 181, ALLOCATE = 182, RESTORE_LIST = 183, CIRCLE_ICON = 184, RETAIN = 185;
    private static final int[] NO_DATA = new int[1];

    private static int decide(int op, int[] args, long now, long at) {
        return DAaBridge.projection(op, args, null, now, at);
    }

    private static int observe(int event,int... facts) {
        return decide(206,facts,event,0);
    }

    // Mirrors libDAA guidance/display.rs. Java reads the current observation;
    // only Rust can advance a receipt or alter its deadline.
    private static final int SLOT=2, READY=4, BLOCKED=8, OWNED=4096, PENDING=8192,
            PASSED=16384, RICH=65536, LEGACY_ONLY=131072, ARCHIVED=262144;
    private static final int RESET=1, STEP=2, FINISH=3, RAW_TURN=4, TURN=5, METERS=6, WAIT=7,
            SENT=8, BLOCK=9, CLEAR=10, PASS=11, BEGIN_RICH=12, DRAWN=13, HOLD=14, RAW_LANE=15,
            RETIRED=16, DROP_LANE=17, INVALID=18, RESTORE=19, RELEASE=20, LIVE=21, REPEATING=22,
            CLEANUP=23, STILL_CURRENT=24, RICH_DISTANCE=26;

    private static final class Output {
        // 타입은 private으로 유지하고 Java 7 대상 빌드의 생성자 접근용 합성 클래스를 피한다.
        Output() { state[4] = -1; }
        final DanpungAaRoute route = new DanpungAaRoute();

        WeakReference<Object> cluster;
        byte[] sent;
        long at;
        long epoch, stepGeneration;
        int event, side;
        // Seven receipt words, then ten call-local arguments. Fill after all Binder calls.
        final int[] state = new int[17];
        void clock(int i, long value) { state[i]=(int)value; state[i+1]=(int)(value>>>32); }
        int pulse(long now, int speed) {
            DanpungRouteFilter f = route.filter;
            DanpungNav.Snapshot s = route.confirmed;
            state[5]=speed;
            state[7]=route.policy.gap;
            state[8]=s!=null && s.routeEpoch==epoch && s.stepGeneration==stepGeneration ? 1:0;
            state[9]=f.distance();
            state[10]=DanpungTurn.emittedMeters;
            clock(11,f.distanceAt());
            clock(13,route.readyAt);
            clock(15,legacyAt);
            return decide(PULSE,state,now,at);
        }
        int revision() { return state[6]; }
        boolean sameRevision(int revision) { return update(STILL_CURRENT, 0, revision); }
        boolean has(int mask) { return (state[0]&mask)==mask; }
        boolean advance(int op) { return update(op,0,0); }
        boolean update(int op,int facts,long now) {
            return decide(207,state,now,op|(facts<<8))==1;
        }
        DanpungLegacyLanes.Result legacy;
        long legacyEpoch, legacyGeneration, legacyAt;
    }
     
    private static Output outputFor(Object receiver) {
        Output out=OUTPUTS.get(receiver);
        if (out==null && decide(ALLOCATE,NO_DATA,0,OUTPUTS.size())==1) {
            out=new Output();
            OUTPUTS.put(receiver,out);
        }
        return out;
    }

    private static int facts(Output out, DanpungNav.Snapshot s) {
        return (s != null && s.currentIndex() >= 0 ? 1 : 0)
                | (s != null && out.epoch != s.routeEpoch ? 1024 : 0)
                | (s != null && out.stepGeneration != s.stepGeneration ? 2048 : 0)
                | out.state[0] | (DanpungTurn.broken ? 64 : 0);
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
                Object owner=activeMainReceiver==null?null:activeMainReceiver.get();
                Output current=owner==null?null:OUTPUTS.get(owner);
                int plan=observe(6,status,current==null?-1:current.event);
                if(plan>0)TUNNEL.cancel();
                DanpungArrival.state(status);
                if(plan>0){
                    if((plan&4)!=0&&mayKeep(owner,current)){
                        long now=DanpungGuide.now();
                        DanpungArrival.prepare(owner,current.route,DanpungNav.snapshot(owner,now),current.side,now);
                    }
                    if((plan&2)!=0)DLanesBridge.sessionEnd();
                    discard();
                    endGuidance((plan&2)!=0?"navstatus-2":"navstatus-3");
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
        int plan=observe(2,turn?1:0,speaker!=null?1:0,states?1:0,speaker!=null&&speaker.get()==receiver?1:0);
        if(plan<0)return;
        if((plan&1)!=0)speaker=new WeakReference<Object>(receiver);
        if((plan&2)!=0)rival=DanpungMainOwner.peer(DanpungMainOwner.AA);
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
            Object current=speaker==null?null:speaker.get();
            int draw=observe(3,out!=null&&out.has(PASSED)?1:0,out!=null&&out.route.blocksDrawing(DanpungGuide.now())?1:0,
                    current!=null?1:0,current==receiver?1:0,over?1:0);
            // With no binding and no Danpung output, leave the original GPM
            // callback alone. Never approve a pending or retired custom draw.
            if (draw<0) return out==null && speaker==null && !CLOSED.containsKey(receiver)
                    && !RETIRED_LEGACY.containsKey(receiver);
            if (draw!=1) return false;
            String peer=DanpungMainOwner.peer(DanpungMainOwner.AA);
            return observe(4,peer.isEmpty()?1:0,peer.equals(rival)?1:0,
                    !peer.isEmpty()&&!peer.equals(rival)&&DanpungMainOwner.continuedCp(rival,peer)?1:0)==1;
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
        String lines;
        synchronized (DanpungNavBridge.class) {
            int[] v = SESSION;
            v[0] = arg;
            if (init != null) System.arraycopy(init, 0, v, 1, init.length);
            if (op == PACKET) {
                v[1] = d == null ? 0 : d.kind;
                if (d != null) d.copySession(v);
            }
            v[7] = enabled ? 1 : 0;
            int result = decide(op, v, now, DanpungLog.generation());
            if (result <= 0) return;
            v[0] = result;
            lines = DAaBridge.record(109, v);
        }
        if (lines != null) for (String line : lines.split("\n")) DanpungLane.metric("aa", line);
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
                    // Only END may close an active suppression window. Valid
                    // chunks are still assembling and never arm a new window.
                    boolean wasSuppressed = event == DanpungNav.END && DanpungNav.suppressLegacy(receiver, now);
                    boolean kept = event == DanpungNav.COMMIT && beforeCommit(receiver,now);
                    int status = DanpungNav.accept(receiver, text, side, event, angle, number, now, kept, SHAPE_COUNTER);
                    sessionEvent(receiver, event, now);
                    if (status == DanpungNav.CONTROL && event != DanpungNav.END) return false;
                    DanpungNav.Snapshot snapshot = status > DanpungNav.CONTROL ? DanpungNav.snapshot(receiver, now) : null;
                    int plan = decide(ACCEPT, new int[]{status, snapshot != null && snapshot.fresh ? 1 : 0,
                            over ? 1 : 0, speaker != null ? 1 : 0, wasSuppressed ? 1 : 0}, now, event);
                    if (plan < 0) { invalidate(receiver); return false; }
                    if ((plan & 8) != 0) {
                        DanpungTurn.richEnd();
                        Output output = OUTPUTS.get(receiver);
                        if (output != null && output.advance(FINISH)) blockMain(receiver, output);
                    }
                    if ((plan & 16) != 0) states = true;
                    if ((plan & 1) != 0) acceptDisplay(receiver, snapshot, status, now);
                    if ((plan & 2) != 0) trace(receiver, now, 0, 0, 0);
                    if ((plan & 4) != 0) invalidate(receiver);
                    return false; // transport control is never an OEM maneuver
                }
                Output active = OUTPUTS.get(receiver);
                int action=decide(CALLBACK,new int[]{event,active!=null && active.route.buffering()?1:0,
                        active!=null && active.route.pending()?1:0,DanpungNav.suppressLegacy(receiver,now)?1:0,
                        active!=null && active.route.delivering()?1:0},0,0);
                if (action==1) active.route.rememberTurn(DanpungNav.snapshot(receiver,now),text,side,event,angle,number);
                // A disabled hook yields to OEM events, never to the lane extension.
                if (action<0) return event!=DanpungTurn.EV_LANES;
                if (action<2) return false;
                legacyCallback(false,now);
                switch (action) {
                    case 2:
                        consumedLegacy=true;
                        legacy(receiver,text,now);
                        return false;
                    case 3:
                        if (hasCurrentMain(DanpungNav.snapshot(receiver,now)))
                            DanpungTurn.onGpmTurn(receiver,text!=null && text.startsWith("P ")?"P ":"S ",side,event,angle,number);
                        return false;
                    case 4: return true;
                    case 5:
                        DanpungNav.Snapshot snapshot=DanpungNav.snapshot(receiver,now);
                        boolean pass=snapshot==null || hasCurrentMain(snapshot)
                                && nativeMatches(snapshot.type(0),event,side);
                        traceMain(receiver,snapshot,event,side,pass?1:2,now);
                        if (pass) heard(receiver,true);
                        return pass;
                    default:
                        expire(now);
                        if (action==7) heard(receiver,true);
                        return true;
                }
            } catch (Throwable failure) {
                trace(receiver, now, 4, 0, 3);
                invalidate(receiver);
                return !DanpungNav.isEvent(event) && !consumedLegacy;
            }
        }
    }

    private static boolean semanticScope(Object receiver, long now) {
        Output out = OUTPUTS.get(receiver);
        return (out != null && out.route.delivering()) || DanpungNav.suppressLegacy(receiver, now);
    }

    private static void prepareMain(Object receiver, Output output, DanpungNav.Snapshot snapshot) {
        boolean changed=output.epoch!=snapshot.routeEpoch||output.stepGeneration!=snapshot.stepGeneration;
        boolean clear=output.update(STEP,(changed?1:0)|(hasCurrentMain(snapshot)?2:0),0);
        if (changed) {
            if (TUNNEL.matches(receiver)) TUNNEL.cancel();
            output.route.clearReady();
            DanpungTurn.emittedMeters = -1;
            // The step on screen under a new number has the same arrow and road. Its distance may still wait.
            if (!snapshot.sameState(output.route.confirmed)) DanpungResend.blank(DanpungGuide.AA);
        }
        output.epoch = snapshot.routeEpoch;
        output.stepGeneration = snapshot.stepGeneration;
        // Only step zero owns the OEM main. A later fork may own the lane strip.
        if(clear)blockMain(receiver,output);
    }

    private static void acceptDisplay(Object receiver, DanpungNav.Snapshot snapshot, int status, long now)
            throws Exception {
        DanpungArrival.cancel();
        Output out = OUTPUTS.get(receiver);
        if (out != null) {
            out.route.begin();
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
                            out.has(READY) ? out.stepGeneration : 0)) {
                // Complete the transport scope normally. No mutation of the last
                // confirmed turn, HUD list, lanes, gauge or resend cache.
                DanpungNav.armSuppression(receiver, now);
                return;
            }
            if (out.route.keeping()) snapshot = DanpungNav.snapshot(receiver, now);
        }
        int rendered = render(receiver, snapshot, now);
        if (rendered < 0) return; // nested callback changed ownership
        if (rendered == 0) { invalidate(receiver); return; }
        out = OUTPUTS.get(receiver);
        // Passage clears AA ownership while the next road may still be waiting
        // for its position. Recover only its own callback, never over a CP main.
        boolean buffering = out.has(PASSED) && out.route.buffering();
        int[] receipt = {status, out.route.same(snapshot) ? 1 : 0, out.route.pending() ? 1 : 0,
                out.has(PASSED) ? 1 : 0, buffering ? 1 : 0,
                buffering && DanpungMainOwner.peer(1).length() != 0 ? 1 : 0,
                out.epoch != snapshot.routeEpoch || out.stepGeneration != snapshot.stepGeneration ? 1 : 0,
                out.route.keeping() ? 1 : 0};
        int plan = decide(PREPARE, receipt, now, 0);
        if (plan < 0) { invalidate(receiver); return; }
        if ((plan & 1) != 0) prepareMain(receiver, out, snapshot);
        DanpungNav.armSuppression(receiver, now);
        if ((plan & 2) != 0) {
            if(!out.route.deliver(receiver,true,false))return;
            if(out.update(FINISH,1,0))blockMain(receiver,out);
        } else if ((plan & 4) != 0) out.route.cancel();
    }

    /** Resolve a bounded candidate even when the phone sends no more packets. */
    static void resume(Object receiver, DanpungAaRoute route, long now) {
        Output out = OUTPUTS.get(receiver);
        if (out == null || out.route != route || !route.pending()) return;
        boolean changed = route.change();
        if (decide(RESUME, new int[]{changed ? 1 : 0}, now, route.filter.deadline) != 1) return;
        if (DanpungNav.assembling(receiver, now)) {
            // A newer COMMIT will replace or re-evaluate this candidate. Never call
            // back into GPM while chunks of a different message are still arriving.
            int delay = decide(RESUME, NO_DATA, 0, 0);
            if (delay < 1 || !DanpungGuide.post(route, delay)) route.cancel();
            return;
        }
        DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, now);
        boolean current = hasCurrentMain(s), same = current && route.same(s);
        int ticket=route.ticket();
        String token=DanpungMainOwner.activeToken(1);
        int[] receipt = {current ? 1 : 0, same ? 1 : 0, same && mayKeep(receiver, out) ? 1 : 0,
                token!=null ? 1 : 0, changed ? 1 : 0,
                route.filter.waiting == DanpungRouteFilter.RISE ? 1 : 0, route.filter.late ? 1 : 0, route.whole() ? 1 : 0,
                current && (out.epoch != s.routeEpoch || out.stepGeneration != s.stepGeneration) ? 1 : 0};
        int plan = decide(RESUME, receipt, now, 0);
        if (plan <= 0) { route.cancel(); return; }
        if (plan == 1) {
            route.filter.expired(s.stepGeneration);
            route.detach();
            return;
        }
        boolean invoking=false;
        try {
            boolean needTurn = plan == 3;
            int rendered = render(receiver,s,now);
            if (rendered < 0) return;
            if (rendered == 0) { if(ticket==route.ticket())route.cancel(); return; }
            if(!route.rendered(ticket,receiver,token))return;
            if (needTurn) prepareMain(receiver, out, s);
            route.filter.expired(s.stepGeneration);
            invoking=true;
            if(!route.deliver(receiver,needTurn,true))return;
            if(out.update(FINISH,1,0))blockMain(receiver,out);
        } catch (Throwable unavailable) {
            if(!invoking&&ticket!=route.ticket())return;
            route.cancel();
            if(out.update(FINISH,1,0))blockMain(receiver,out);
        }
    }

    /** Capture the exact OEM display unit and precision for a delayed sample. */
    public static boolean distance(Object receiver, int meters, int display, int unit) {
        synchronized (DanpungLane.class) {
            Output out = OUTPUTS.get(receiver);
            if (out != null && out.route.pending() && !out.route.delivering()) {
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
                if (active != null && active.route.pending() && !active.route.delivering()) return false;
                if (!semanticScope(receiver, now)) {
                    heard(receiver, false);
                    return true;
                }
                DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
                if (hasCurrentMain(snapshot)) {
                    Output output = OUTPUTS.get(receiver);
                    boolean pass = output != null && output.update(RICH_DISTANCE,
                            output.epoch == snapshot.routeEpoch && output.stepGeneration == snapshot.stepGeneration ? 0 : 1, 0)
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

    static int render(Object receiver, DanpungNav.Snapshot snapshot, long now) throws Exception {
        DLanesBridge.sessionStart();
        DLanesBridge.sessionHealthy();
        Object cluster = cluster(receiver);
        if (cluster == null) { trace(receiver, now, 0, 0, 0); return 0; }
        int index = snapshot.laneIndex();
        byte[] frame = index < 0 ? DanpungLane.clearFrame(null) : frame(snapshot,index);
        boolean unrepresentable = frame == null;
        if (unrepresentable && index >= 0) frame = DanpungLane.clearFrame(null);
        Output output=outputFor(receiver);
        if (output==null) {
            trace(receiver,now,DanpungLane.lanes(frame)==0?1:2,0,0);
            return 0;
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
        output.cluster = new WeakReference<Object>(cluster);
        activeReceiver = new WeakReference<Object>(receiver);
        output.advance(BEGIN_RICH); // include failed sends in ownership cleanup
        if (ownerChanged) DanpungGuide.richClaim(cluster);
        int meters = useLegacy || unrepresentable ? -1 : snapshot.distanceForStep(index);
        int arrow = index < 0 || unrepresentable ? 0 : snapshot.hint(index);
        int side = Math.max(0, decide(LANE_SIDE, NO_DATA, now, arrow));
        // The AA primary and the lane strip have independent receipts.
        // An unavailable strip cannot authorize a clear or stop a fresh primary.
        int laneCount = DanpungLane.lanes(frame);
        if (frame != null) DanpungGuide.rich(cluster, laneCount, side, arrow, meters);
        byte[] send = frame == null ? null : DanpungLane.aaGate(cluster, frame);
        int diagnosticOutput = deliverLane(receiver, output, cluster, send, ownerChanged);
        if (diagnosticOutput < 0) return -1;
        output.at=now;
        int motion=(output.route.filter.distanceAt()<0?1:0)|(snapshot.positionAt==now?2:0)
                |(snapshot.currentDistance!=output.route.filter.distance()?4:0);
        if(output.update(DRAWN,motion,now))traceMain(receiver,snapshot,-1,0,9,now);
        DanpungLane.decision("aa",4,laneCount,index,snapshot.primaryIndex(),meters,
                snapshot.routeEpoch,snapshot.stateGeneration,null);
        trace(receiver, now, unrepresentable ? 3 : laneCount == 0 ? 1 : 2,
                send == null ? 2 : 1, diagnosticOutput);
        return 1;
    }

    private static void metric(int op, int... args) {
        String line = DAaBridge.record(op, args);
        if (line != null) DanpungLane.metric("aa", line);
    }

    /** Diagnostics are observations only; failure must never alter navigation or suppression. */
    private static void trace(Object receiver, long now, int frame, int gate, int output) {
        try {
            if (!DanpungLog.metrics()) return;
            DanpungNav.Diagnostics d = DanpungNav.diagnostics(receiver);
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            int count = snapshot == null ? 0 : snapshot.stepCount;
            int[] v = new int[8 + (d == null ? 12 : d.size()) + 6 * count];
            v[0] = diagnosticSequence(d);
            v[1] = d == null ? 0 : d.kind;
            v[2] = d == null ? 0 : d.length;
            v[3] = d == null ? 0 : d.parseStatus;
            v[4] = snapshot == null ? -1 : snapshot.laneIndex();
            v[5] = frame; v[6] = gate; v[7] = output;
            v[8] = DanpungNav.DIAG_UNAVAILABLE; v[9] = -1;
            int next = d == null ? 20 : d.copyCounts(v);
            if (snapshot != null) snapshot.trace(v,next);
            byte[] bytes = new byte[2048];
            int ev = 0;
            int power = -1;
            if (d != null && d.kind == DanpungNav.STATE_KIND && snapshot != null && snapshot.fresh) {
                ev = ("1".equals(android.os.SystemProperties.get("sys.danpung.evm","")) ? 1 : 0)
                        | ("1".equals(android.os.SystemProperties.get("sys.danpung.diag","")) ? 2 : 0)
                        | ("1".equals(android.os.SystemProperties.get("sys.danpung.aaev","")) ? 4 : 0);
                power = snapshot.charging(0, 2);
            }
            int end = DAaBridge.projection(26, v, bytes, ev, power);
            if (end <= 0) return;
            int begin = 0;
            for (int i = 0; i <= end; i++) if (i == end || bytes[i] == 10) {
                DanpungLane.metric("aa", new String(bytes, begin, i - begin, "US-ASCII"));
                begin = i + 1;
            }
        } catch (Throwable ignored) { }
    }

    /** Strictly consume every phone legacy lane callback, inside and outside a rich callback scope. */
    private static void legacy(Object receiver, String text, long now) throws Exception {
        expire(now);
        DanpungLegacyLanes.Result result = DanpungLegacyLanes.parse(text);
        DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
        Output out = OUTPUTS.get(receiver);
        int selection = legacyInput(receiver, out, snapshot);
        boolean selected = selection > 0;
        int sent = 0;
        if (selected) {
            try {
                if (selection == 2 && out != null) {
                    out.legacy = result.valid ? result : null;
                    out.legacyEpoch = snapshot.routeEpoch; out.legacyGeneration = snapshot.stepGeneration;
                    out.legacyAt = now;
                    sent = render(receiver, snapshot, now) > 0 ? 1 : 2;
                } else if (selection == 1) {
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
        if (out != null) { out.advance(RETIRED); out.legacy = null; }
        if (decide(ARCHIVE, new int[] {receiver != null ? 1 : 0, retired(receiver) ? 1 : 0,
                RETIRED_LEGACY.size()}, 0, 0) == 1) RETIRED_LEGACY.put(receiver, Boolean.TRUE);
    }

    private static int legacyInput(Object receiver, Output out, DanpungNav.Snapshot s) {
        Object active = activeReceiver == null ? null : activeReceiver.get();
        return decide(LEGACY_INPUT, new int[] {receiver != null ? 1 : 0, retired(receiver) ? 1 : 0,
                RETIRED_LEGACY.size(), active == null ? 0 : active == receiver ? 1 : 2,
                out != null ? 1 : 0, out != null && out.has(ARCHIVED) ? 1 : 0,
                s != null && s.fresh ? 1 : 0, s == null ? -1 : s.laneIndex()}, 0, 0);
    }

    /** Standalone legacy has explicit arrows but no reliable recommendation or distance provenance. */
    private static int independentLegacy(Object receiver, DanpungLegacyLanes.Result result, long now) throws Exception {
        if (DanpungGuide.clearSuperseded(DanpungGuide.AA)) { retireLegacy(receiver); return 2; }
        Object cluster = cluster(receiver);
        if (cluster == null) return 2;
        DLanesBridge.sessionStart();
        DLanesBridge.sessionHealthy();
        Output out=outputFor(receiver);
        if (out==null) return 2;
        boolean ownerChanged = activeReceiver == null || activeReceiver.get() != receiver
                || out.cluster == null || out.cluster.get() != cluster;
        if (ownerChanged) DanpungGuide.richClaim(cluster);
        DanpungGuide.rich(cluster, result.laneCount, 0, 0, -1);
        byte[] frame = DanpungLane.aaGate(cluster, result.frame());
        if (deliverLane(receiver, out, cluster, frame, ownerChanged) <= 0) return 2;
        out.cluster = new WeakReference<Object>(cluster);
        out.legacy = result; out.legacyAt = now; out.at = now;
        out.legacyEpoch = 0; out.legacyGeneration = 0;
        out.advance(RAW_LANE);
        activeReceiver = new WeakReference<Object>(receiver);
        return 1;
    }

    /** Empty/invalid/expired standalone data can clear only this receiver's successfully sent strip. */
    private static int clearIndependentLegacy(Object receiver, Output out, boolean retire) throws Exception {
        if (retire) retireLegacy(receiver);
        if (out == null || !out.has(LEGACY_ONLY)) return 0;
        out.legacy = null;
        if (activeReceiver == null || activeReceiver.get() != receiver) {
            out.advance(DROP_LANE);
            if (retire) DLanesBridge.sessionEnd();
            return 2;
        }
        if (DanpungGuide.clearSuperseded(DanpungGuide.AA)) {
            out.advance(DROP_LANE); out.sent = null; activeReceiver = null;
            retireLegacy(receiver);
            DLanesBridge.sessionEnd();
            return 2;
        }
        Object cluster = out.cluster == null ? null : out.cluster.get();
        if (cluster == null || out.sent == null || DanpungLane.lanes(out.sent) == 0) {
            out.advance(DROP_LANE);
            if (retire) DLanesBridge.sessionEnd();
            return 0;
        }
        DanpungGuide.richInvalidate(cluster);
        byte[] clear = DanpungLane.aaGate(cluster, DanpungLane.clearFrame(out.sent));
        if (clear == null) {
            if (retire) DLanesBridge.sessionEnd();
            return 2;
        }
        if (deliverLane(receiver, out, cluster, clear, true) != 1) return 2;
        boolean forget=out.advance(DROP_LANE);
        if (retire) {
            activeReceiver = null;
            if(forget)OUTPUTS.remove(receiver);
            DLanesBridge.sessionEnd();
        }
        return 1;
    }

    private static void traceLegacy(Object receiver, DanpungLegacyLanes.Result r, boolean selected, int output) {
        try {
            if (!DanpungLog.metrics()) return;
            metric(105, diagnosticSequence(DanpungNav.diagnostics(receiver)), r.status, r.reason,
                    r.laneCount, r.directionCount, r.preferredLanes, r.recommendedDirections,
                    r.ambiguousLanes, selected ? 1 : 0, output);
        } catch (Throwable ignored) { }
    }

    /** Numeric/enum/count grammar only: no packet, instruction, address, road, CRC or content hash. */
    private static int diagnosticSequence(DanpungNav.Diagnostics d) { return d == null ? 0 : d.ticket; }

    static byte[] frame(DanpungNav.Snapshot s,int i) {
        if (s.reason(i) != 0) return null;
        return s.laneCount(i) == 0 ? DanpungLane.clearFrame(null)
                : s.laneFrame(i);
    }

    static boolean same(byte[] a, byte[] b) {
        return a != null && java.util.Arrays.equals(a, b);
    }

    // Called under DanpungLane.class. Never publish an unsent or stale
    // frame, including a duplicate that only refreshed the phone metadata.
    private static int deliverLane(Object receiver, Output out, Object cluster, byte[] frame, boolean changed)
            throws Exception {
        int plan = observe(10, frame == null ? 0 : 1, changed ? 1 : 0,
                out != null && same(out.sent, frame) ? 1 : 0, DanpungGuide.AA.shown() ? 1 : 0,
                DanpungLane.lanes(frame) == 0 ? 0 : 1);
        if (plan != 1) return plan;
        long peer = DanpungGuide.peerTime(DanpungGuide.AA);
        byte[] receipt = writing = frame.clone();
        writer = receiver;
        try {
            DanpungStandard.writeList(cluster,frame,false);
            int current = observe(11, writing == receipt ? 1 : 0,
                    out == null || OUTPUTS.get(receiver) == out ? 1 : 0,
                    cluster(receiver) == cluster ? 1 : 0,
                    DanpungGuide.peerTime(DanpungGuide.AA) == peer ? 1 : 0);
            if (current != 1 || writing != receipt) return -1;
            if (out != null) out.sent = receipt;
            DanpungLane.delivered(DanpungGuide.AA,cluster,receipt);
            return writing == receipt ? 1 : -1;
        } catch (Exception failed) {
            if (writing != receipt) return -1;
            DanpungResend.forget(DanpungGuide.AA);
            throw failed;
        } finally {
            if (writing == receipt) cancelWrite(receiver);
        }
    }

    /** A Binder call can synchronously start another route on the same Java receiver. */
    private static final class Retirement {
        final Object receiver;
        final Output output;
        final int revision, phase;

        Retirement(Object target) { this(target, 3); }
        Retirement(Object target, int order) {
            phase = order;
            receiver = target;
            output = OUTPUTS.get(target);
            revision = output == null ? 0 : output.revision();
        }

        boolean current() {
            Output live = OUTPUTS.get(receiver);
            return (live == null || live == output) && (output == null || output.sameRevision(revision));
        }
    }

    static void invalidate(Object receiver) {
        invalidate(new Retirement(receiver), false);
    }

    private static boolean invalidate(Retirement job, boolean stop) {
        Object receiver = job.receiver;
        Output output = job.output;
        if (OUTPUTS.get(receiver) != output || !job.current()) return false;
        int plan = output == null ? 0 : decide(207, output.state, 0, CLEANUP | (stop ? 256 : 0));
        if (plan < 0) return false;
        cancelWrite(receiver);
        if (TUNNEL.matches(receiver)) TUNNEL.cancel();
        if ((plan & 1) != 0) {
            try { clearIndependentLegacy(receiver, output, true); }
            catch (Throwable ignored) { /* retain the actual output for cleanup retry */ }
            if (!job.current()) return false;
        }
        if (output != null) output.route.reset();
        if ((plan & 2) != 0) { output.advance(RELEASE); DanpungGuide.holdAa(false); }
        if ((plan & 4) != 0) retireLegacy(receiver);
        if ((plan & 8) != 0) {
            blockMain(receiver, output);
            if (!job.current()) return false;
        }
        if (output == null || output.advance(INVALID)) OUTPUTS.remove(receiver);
        if (output != null) output.legacy = null;
        DanpungNav.end(receiver);
        if (output != null && output.has(LEGACY_ONLY)) return true;
        if (activeReceiver == null || activeReceiver.get() != receiver) return true;
        activeReceiver = null;
        DanpungLaneEstimate.withdraw();
        DanpungTurn.richEnd();
        if ((plan & 4) == 0) return true;
        Object cluster = output.cluster == null ? null : output.cluster.get();
        try {
            if (DanpungGuide.phoneSuperseded(DanpungGuide.AA)) return true;
            DanpungGuide.richInvalidate(cluster);
            if (!job.current() || activeReceiver != null) return false;
            if (DanpungGuide.AA.shown() && cluster != null) {
                byte[] clear = DanpungLane.aaGate(cluster, DanpungLane.clearFrame(null));
                if (clear != null) deliverLane(receiver, null, cluster, clear, true);
            }
        } catch (Throwable ignored) { }
        return job.current() && activeReceiver == null;
    }

    /** Called only after DanpungTurn accepted a semantic callback for the OEM main slot. */
    static void turnPassed(Object receiver, int side, int event) {
        synchronized (DanpungLane.class) {
            if (event >= 0x20) return;
            Output output=outputFor(receiver);
            if (output==null) return;
            if (!semanticScope(receiver, DanpungGuide.now())) {
                output.route.reset();
                output.advance(RAW_TURN);
                return;
            }
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, DanpungGuide.now());
            if (!hasCurrentMain(snapshot)) return;
            if (!nativeMatches(snapshot.type(0), event, side)) return;
            output.update(TURN,0,DanpungGuide.now());
            output.event = event; output.side = side;
            output.epoch = snapshot.routeEpoch; output.stepGeneration = snapshot.stepGeneration;
            
        }
    }

    static int turnType(Object receiver, int event, int side) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            if (event >= 0x20 || !semanticScope(receiver, now)) return 0;
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            if (!hasCurrentMain(snapshot)) return 0;
            int type = snapshot.type(0);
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
            if (out==null) return fallback;
            long now=DanpungGuide.now();
            DanpungNav.Snapshot s=out.route.drawing(receiver,now);
            int current=s==null || s.stepCount == 0 ? -1 : s.type(0);
            int next=s==null || s.stepCount<2 ? -1 : s.type(1);
            int icon=decide(NEXT,new int[]{facts(out,s),current,next,
                    DanpungRoutePolicy.current().alternateFork?1:0,out.route.blocksDrawing(now)?1:0,
                    mayKeep(receiver,out)?1:0},0,0);
            return icon>=0?icon:fallback;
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
        if (decide(CIRCLE_ICON,NO_DATA,0,icon)!=1) return 0;
        int facts = Region.AU ? 4 : 0;
        try {
            String setting = android.os.SystemProperties.get("persist.danpung.aa.circle", "auto");
            if ("cw".equals(setting)) facts |= 1;
            if ("ccw".equals(setting)) facts |= 2;
            synchronized (DanpungLane.class) {
                Output out = OUTPUTS.get(receiver);
                if (out == null || activeReceiver == null || activeReceiver.get() != receiver) return facts;
                DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, DanpungGuide.now());
                if (s == null || s.stepCount == 0) return facts;
                if (s.detail(0,1) == 0) return facts;
                int mode = decide(CIRCLE, new int[]{facts, s.type(0), out.event, out.side,
                        s.detail(0,4), facts(out, s)}, 0, 0);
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
        return snapshot != null && snapshot.nativeMain;
    }

    /** A validated current callback takes precedence over the historical A/B continuity estimator. */
    static boolean currentMain(Object receiver, int event, int side) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            if (!semanticScope(receiver, now)) return false;
            DanpungNav.Snapshot snapshot = DanpungNav.snapshot(receiver, now);
            return hasCurrentMain(snapshot) && nativeMatches(snapshot.type(0), event, side);
        }
    }

    private static int distanceReceipt(Output out, DanpungNav.Snapshot s, int emitted) {
        if (out == null) return 0;
        int result = decide(DISTANCE, new int[] {facts(out, s),
                s == null || s.stepCount == 0 ? 0 : s.type(0), s == null ? -1 : s.currentDistance,
                emitted}, 0, 0);
        return result < 0 ? 0 : result;
    }

    static boolean currentDistance(Object receiver) {
        synchronized (DanpungLane.class) {
            long now = DanpungGuide.now();
            return semanticScope(receiver, now) &&
                    (distanceReceipt(OUTPUTS.get(receiver), DanpungNav.snapshot(receiver, now), -1) & 8) != 0;
        }
    }

    /** Publish the accepted raw distance before unblocking the cluster handler. */
    static void distancePassed(Object receiver, int meters) {
        synchronized (DanpungLane.class) {
            DanpungTurn.emittedMeters = meters;
            Output out = OUTPUTS.get(receiver);
            if (out == null) return;
            DanpungNav.Snapshot s = DanpungNav.snapshot(receiver, DanpungGuide.now());
            int plan = distanceReceipt(out, s, meters);
            out.update(METERS,plan,0);
            if ((plan & 2) != 0) {
                out.route.receipt(s.positionAt, (plan & 4) != 0 ? s : null);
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
            if (step == null || step.estimateCount()<=0) return false;
            int[] data = {event, meters, step.stepCount, step.destinationCount, step.estimateCount(),
                    step.rawTotal(), DanpungStandard.speedNow(now),
                    route.policy.gap, route.policy == DanpungRoutePolicy.current() ? 1 : 0, route.pending() ? 1 : 0, route.whole() ? 1 : 0};
            return decide(APPROACH, data, now, 0) == 1;
        }

        boolean replaced() { return output.route.filter.replaces(); }

        int nearTarget(int meters, int moved, int elapsed, int speed, int gear) {
            try {
                int target = DAaBridge.nativeNearTurn(meters, moved, elapsed, speed, gear,
                        output.route.policy.gapSeconds * 1000);
                // Keep sampling motion while only a state is pending. A real
                // cancellation (gear, stale sample, speed or time) still wins.
                return observe(9,target,output.route.pending()?1:0,output.route.whole()?1:0);
            } catch (LinkageError unavailable) { return -2; }
        }

        boolean owns(Object receiver, Object service) throws Exception {
            if(output==null || output!=OUTPUTS.get(receiver))return false;
            return observe(7,output.state[0],output.epoch==epoch?1:0,output.stepGeneration==generation?1:0,
                    activeMainReceiver!=null&&activeMainReceiver.get()==receiver?1:0,
                    output.event==event?1:0,output.side==side?1:0,DanpungTurn.broken?1:0,
                    DanpungArrival.ending(receiver)?1:0,cluster(receiver)==service?1:0,
                    DanpungMainOwner.ownsActive(1)?1:0,DanpungGuide.clearSuperseded(DanpungGuide.AA)?1:0)==1;
        }

        int open(Object receiver, int icon, float degrees, int unit, int code) throws Exception {
            long now = DanpungGuide.now();
            Output out = OUTPUTS.get(receiver);
            DanpungNav.Snapshot s = out == null ? null : out.route.drawing(receiver, now);
            if (out == null || s == null || s.stepCount == 0) { cancel(); return -1; }
            int flags = facts(out, s) | (s.positionFresh ? 128 : 0) | (out.route.readyAt == s.positionAt ? 256 : 0)
                    | (s.measured() ? 512 : 0);
            int[] data = {flags, icon, unit, s.type(0), out.event, out.side,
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
                if(out!=output||s==null||observe(8,out.state[0],hasCurrentMain(s)?1:0,
                        epoch==s.routeEpoch?1:0,generation==s.stepGeneration?1:0,
                        out.route.readyAt==s.positionAt?1:0,s.currentDistance==DanpungTurn.emittedMeters?1:0)!=1){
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
            return s == null || !s.hasDistance() ? super.phone(receiver, now)
                    : new long[]{s.positionMeters(), s.positionAt};
        }

        void passage(Object receiver, Object service, int[] done) throws Exception {
            // Do not destroy the parser: an accurate POSITION for this same
            // STATE may still arrive inside the normal AA freshness window.
            byte[] frame = DLanesCodec.arrivalFrame(0);
            if (!owns(receiver, service)) return;
            clearedEpoch = epoch;
            clearedStep = generation;
            blanked = true;
            back = 0;
            DanpungResend.blank(DanpungGuide.AA);
            done[0] = DanpungApproach.writeArrivalList(service,frame) ? 1 : -1;
            if (!owns(receiver, service)) return;
            try {
                DanpungStandard.hudRange(service, 0, 0, 0);
                done[1] = 1;
            } catch (Throwable unavailable) { done[1] = -1; }
            if (!owns(receiver, service)) return;
            DanpungLaneEstimate.withdraw();
            // clearMain can release this tunnel. Keep the receipt on the
            // receiver until another accepted turn or distance reaches GPM.
            Output cleared = output;
            done[2] = clearMain(receiver, cleared);
            if(done[2]==1)cleared.advance(PASS);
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
            if (out==null || !out.has(READY)) return;
            try {
                long now=DanpungGuide.now();
                DanpungNav.Snapshot s=out.route.drawing(receiver,now);
                int action=decide(RESTORE_LIST,new int[]{blanked?1:0,DanpungGuide.AA.live(),
                        DanpungResend.hasList()?1:0,out.epoch==clearedEpoch && out.stepGeneration==clearedStep?1:0,
                        s==null?-1:s.currentDistance,DanpungStandard.speedNow(now)},now,back);
                if (action==2) back=now;
                if (action!=1) return;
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
            if ((out == null || !out.has(BLOCKED)) && !mayDraw(receiver)) return false;
            if (out == null) return true;
            if (out.has(BLOCKED) && out.route.pending() && !out.route.delivering()) return false;
            DanpungTurn.arrivalOnEnd = out.has(SLOT) && out.event == 19
                    && DanpungMainOwner.explicitArrival();
            if (DanpungTurn.arrivalOnEnd) DanpungStandard.holdSpeed(DanpungGuide.now());
            if (!out.has(BLOCKED)) {
                long now=DanpungGuide.now();
                if(!out.update(WAIT,0,now))return true;
                traceMain(receiver,DanpungNav.snapshot(receiver,now),out.event,out.side,12,now);
                return false;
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
            Output out=outputFor(receiver);
            if (out==null) return;
            if(!out.advance(SENT))return;
            activeMainReceiver = new WeakReference<Object>(receiver);
            DanpungMainOwner.sent(1);
            rival = "";
            long now = DanpungGuide.now();
            if (out.has(SLOT)) {
                out.route.sent(DanpungNav.snapshot(receiver, now), now);
                out.route.publishLane(out.event, out.side, now);
            } else DanpungLaneEstimate.withdraw();
            TUNNEL.received(receiver, out, now);
            TUNNEL.listAgain(receiver);
        }
    }

    private static void blockMain(Object receiver, Output out) {
        out.advance(BLOCK);
        clearMain(receiver, out);
    }

    private static boolean clearLease(Object receiver,Output out,String stamp) {
        int effect=observe(5,OUTPUTS.get(receiver)==out?1:0,
                activeMainReceiver!=null&&activeMainReceiver.get()==receiver?1:0,
                stamp==DanpungMainOwner.aaWrite()?1:0,DanpungMainOwner.canClear(1)?1:0,
                DanpungGuide.clearSuperseded(DanpungGuide.AA)?1:0);
        if(effect==2)out.advance(CLEAR);
        return effect==1;
    }

    /**
     * Main-only stock blank. Do not touch the trip, phone lane strip, connection or other owner.
     * The result is for records only: 1 sent, 0 not ours or no cluster, -1 failed or unconfirmed.
     */
    private static int clearMain(Object receiver, Output out) {
        if (TUNNEL.matches(receiver)) TUNNEL.cancel();
        if(!out.has(OWNED))return 0;
        String stamp=DanpungMainOwner.aaWrite();
        try {
            Object cluster=cluster(receiver);
            if(cluster==null||!clearLease(receiver,out,stamp))return 0;
            int status=DAaBridge.clearTbt(cluster);
            if(status<0){
                // An uncertain write is never replayed.
                if(clearLease(receiver,out,stamp))out.advance(CLEAR);
                return -1;
            }
            if(status>0){
                Method local=DanpungStandard.localClearTarget(cluster);
                if(!clearLease(receiver,out,stamp)||cluster(receiver)!=cluster)return 0;
                DanpungStandard.clearLocally(local,cluster);
            }
            if(!clearLease(receiver,out,stamp))return 0;
            DanpungStandard.tbtAa(0, 0, 0f, 0f, -1, 0, 0, 0, -1);
            DanpungStandard.releaseHold(); 
            out.advance(CLEAR);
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
            int type = snapshot == null || snapshot.stepCount == 0 ? 0 : snapshot.type(0);
            metric(104, diagnosticSequence(d), d == null ? 0 : d.kind, type, snapshot == null ? -1 : snapshot.primaryIndex(),
                    event, side, DanpungNav.suppressLegacy(receiver, now) ? 1 : 0, decision,
                    snapshot == null ? -1 : snapshot.currentDistance);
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

    static boolean retired(Object receiver) {
        return RETIRED_LEGACY.containsKey(receiver)||CLOSED.containsKey(receiver);
    }

    public static void destroying(Object receiver) {
        synchronized (DanpungLane.class) {
            if(receiver==null||CLOSED.containsKey(receiver))return;
            cancelWrite(receiver);
            if(DanpungArrival.retaining(receiver))DanpungArrival.cancel();
            if(TUNNEL.matches(receiver))TUNNEL.cancel();
            if(speaker!=null&&speaker.get()==receiver)discard();
            retireReceiver(receiver);
            RETIRED_LEGACY.remove(receiver);
            CLOSED.put(receiver,Boolean.TRUE);
            if(activeReceiver!=null&&activeReceiver.get()==receiver)activeReceiver=null;
            if(lastReceiver!=null&&lastReceiver.get()==receiver)lastReceiver=null;
        }
    }

    private static boolean anotherReceiver(Object receiver) {
        Object active = activeReceiver == null ? null : activeReceiver.get();
        if (active == null && activeMainReceiver != null) active = activeMainReceiver.get();
        return active != null && active != receiver;
    }

    /** A new manager may take over. A retired one cannot take the current manager's place. */
    private static boolean stale(Object receiver,boolean release) {
        int plan=observe(1,CLOSED.containsKey(receiver)?1:0,RETIRED_LEGACY.containsKey(receiver)?1:0,
                anotherReceiver(receiver)?1:0,release?1:0);
        if(plan==2)retireReceiver(receiver);
        return plan>0;
    }

    private static boolean replaced(Object receiver) { return stale(receiver,false); }
    private static boolean staleReceiver(Object receiver) { return stale(receiver,true); }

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
                DanpungGuide.endPhoneOutput(DanpungGuide.AA, null);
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
            cancelWrite(receiver);
            if (navLive == 0 && DanpungArrival.retaining(receiver)) return false;
            if (TUNNEL.matches(receiver)) TUNNEL.cancel();
            if (speaker == null || speaker.get() == receiver) discard();
            DanpungArrival.stopped(receiver, navLive);
            DLanesBridge.sessionEnd();
            try { DanpungResend.session(DanpungGuide.AA); } 
            catch (Throwable ignored) { }
            try {
                Output out = OUTPUTS.get(receiver);
                int plan = decide(STOP, new int[] {navLive, DanpungGuide.AA.live(),
                        out != null && out.has(OWNED) ? 1 : 0, out != null && out.has(RICH) ? 1 : 0,
                        out != null && out.has(LEGACY_ONLY) ? 1 : 0, out != null && out.sent != null ? 1 : 0}, 0, 0);
                release = plan > 0 && (plan & 1) != 0;
                if (plan > 0 && (plan & 2) != 0) {
                    long now = DanpungGuide.now();
                    traceMain(receiver, DanpungNav.snapshot(receiver, now), -1, 0, 10, now);
                    if (!invalidate(new Retirement(receiver), true)) return false;
                }
                if (release) endGuidance("navstop");
            } catch (Throwable ignored) { /* stock stop goes on */ }
        }
        if (release && DanpungLog.metrics()) metric(108, navLive);
        return release;
    }

    /** Caller holds the DanpungLane monitor: the same remembered-state reset as NAVIGATION_STATUS_INACTIVE. */
    private static void endGuidance(String reason) {
        cancelWrite(null);
        DanpungLaneEstimate.withdraw();
        DanpungTurn.reset(reason);
        try { DanpungResend.session(DanpungGuide.AA); } catch (Throwable ignored) { }
        DanpungNav.endAll();
        for (Output out : OUTPUTS.values()) {
            if (out == null) continue;
            out.route.reset();
            out.advance(RESET);
        }
        DanpungGuide.holdAa(false);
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
        if (DanpungLog.metrics()) metric(107, stopped, status);
    }

    /**
     * Silence may leave this main on the cluster: a valid main this receiver actually sent, no
     * newer owner, and a live session. GPM destroy() drops mClusterService; stopped() ends a hold
     * before that, and the check here stays for a session that went without stop().
     */
    private static boolean mayKeep(Object receiver, Output out) {
        if (out==null || activeMainReceiver==null || activeMainReceiver.get()!=receiver) return false;
        if (decide(RETAIN, out.state, DanpungMainOwner.canClear(1)?1:0,
                DanpungGuide.clearSuperseded(DanpungGuide.AA)?1:0)!=1) return false;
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

    // The phone can deliver a valid position before the next 5 s heartbeat.
    // Preserve an open assembly. accept() still checks the clock, length and CRC.
    private static boolean beforeCommit(Object receiver, long now) {
        boolean tunnel=TUNNEL.matches(receiver) && TUNNEL.holding(now);
        Output out=OUTPUTS.get(receiver);
        if (out==null) return tunnel;
        DanpungNav.Snapshot last=out.route.confirmed;
        out.clock(7,last==null?out.at:last.positionAt);
        out.clock(9,DanpungStandard.stood);
        out.state[11]=tunnel && out==TUNNEL.output ? 1:0;
        int action=decide(QUIET_COMMIT,out.state,now,out.at);
        if (action<=0 || !mayKeep(receiver,out)) return tunnel;
        if ((action&2)!=0 && !shouldRetire(out,now) && DanpungNav.assembling(receiver,now))
            DanpungNav.hold(receiver,now);
        return tunnel || (action&1)!=0;
    }

    static void expire(long now) {
        expire(now, false);
    }

    static void beat(long now) {
        expire(now, true);
    }

    private static void expire(long now, boolean beat) {
        synchronized (DanpungLane.class) {
            boolean held = false, main = false;
            // Keep the snapshot local. GPM can synchronously enter another beat
            // or replace this receiver on a Binder callback. A completed slot
            // holds only an outstanding cleanup with its original revision.
            Object[] slots = OUTPUTS.keySet().toArray();
            for (int i=0; i<slots.length; ++i) {
                Object receiver = slots[i];
                slots[i]=null;
                Output out = OUTPUTS.get(receiver);
                if (out==null || DanpungArrival.retaining(receiver)) continue;
                int kmh = Integer.MIN_VALUE;
                if (beat && out.has(RICH)) {
                    if (out.route.pending()) resume(receiver, out.route, now);
                    else if (out.route.change() && mayKeep(receiver, out))
                        out.route.publishLane(out.event, out.side, now);
                    if (OUTPUTS.get(receiver)!=out) continue;
                    kmh = DanpungStandard.holdSpeed(now);
                    out.route.filter.passed(now, kmh);
                }
                int revision=out.revision();
                int inspect=out.pulse(now, kmh);
                if (inspect<=0) continue;
                long basis=(out.state[7]&0xffffffffL) | ((long)out.state[8]<<32);
                if ((inspect&4)!=0 && mayKeep(receiver,out)) {
                    DanpungStandard.stand(basis,now);
                    main=true;
                }
                if ((inspect&2)!=0) {
                    slots[i]=new Retirement(receiver,5);
                    continue;
                }
                if ((inspect&1)==0) continue;
                boolean guarded=DanpungNav.suppressLegacy(receiver, now);
                int speed=DanpungStandard.speedNow(now);
                int tunnel=guarded?0:tunnelState(out,now,speed);
                boolean keep=!guarded && mayKeep(receiver,out);
                boolean tick=beat && !guarded && !DanpungNav.assembling(receiver,now);
                if (OUTPUTS.get(receiver)!=out || out.revision()!=revision) continue;
                out.clock(7,basis);
                out.clock(9,DanpungStandard.stood);
                out.state[11]=guarded?1:0;
                out.state[12]=keep?1:0;
                out.state[13]=TUNNEL.matches(receiver)?1:0;
                out.state[14]=tunnel;
                out.state[15]=tick?1:0;
                int plan=decide(IDLE,out.state,now,out.at);
                if (plan==5) plan=out.route.filter.mayBridge(out.route.policy,now,speed)?2:4;
                if (plan==3 || plan==4) slots[i]=new Retirement(receiver,plan);
                else if (plan==1 || plan==2) {
                    held=true;
                    if (!out.advance(HOLD)) continue;
                    DanpungNav.hold(receiver,now);
                    traceMain(receiver, DanpungNav.snapshot(receiver, now), -1, 0, 8, now);
                    traceHold(out,1,now);
                }
            }
            if (beat && !main) DanpungStandard.stood=0;
            DanpungGuide.holdAa(held);
            // Expiry precedes motion, then independent legacy cleanup.
            for (int phase=3; phase<=5; phase++) for (Object slot : slots) {
                Retirement job=(Retirement)slot;
                if (job==null || job.phase!=phase) continue;
                if (phase==3) invalidate(job,false);
                else if (phase==4) takeDown(job,now);
                else if (job.current() && OUTPUTS.get(job.receiver)==job.output) {
                    try { clearIndependentLegacy(job.receiver,job.output,true); }
                    catch (Throwable ignored) { /* retain only failed output for retry */ }
                }
            }
        }
    }

    private static int tunnelState(Output out, long now, int speed) {
        return out!=TUNNEL.output?0:TUNNEL.holding(now)?1:TUNNEL.overdue(now,speed)?2:0;
    }

    private static boolean shouldRetire(Output out, long now) {
        int speed=DanpungStandard.speedNow(now);
        int plan=decide(RETIRE,out.state,now,tunnelState(out,now,speed));
        return plan==1 || plan==2 && !out.route.filter.mayBridge(out.route.policy,now,speed);
    }

    private static void takeDown(Retirement job, long now) {
        Object receiver = job.receiver;
        Output out = job.output;
        if (out == null || !job.current()) return;
        traceMain(receiver, DanpungNav.snapshot(receiver, now), -1, 0, 11, now);
        traceHold(out, 2, now);
        if (!invalidate(job, true)) return;
        // A take-down is a display decision, not a session end: LOST_MS counts afresh from here, so a hold
        // of 60 s or more (a long red light) does not also end the AA role in this same heartbeat.
        DanpungGuide.renewAa(now);
    }

    /** navhold v=1 act=<1 hold begins|2 moving take-down> kmh=<last reading, -1 none> quiet=<s since guidance>. */
    private static void traceHold(Output out, int act, long now) {
        try {
            if (!DanpungLog.metrics()) return;
            metric(106, act, out.state[4], (int)now, (int)(now >>> 32), (int)out.at, (int)(out.at >>> 32));
        } catch (Throwable ignored) { }
    }

    /** OEM guidance end already sends its clear frame; drop state without a second lane send. */
    static void endAll() {
        DLanesBridge.sessionEnd();
        synchronized (DanpungLane.class) {
            cancelWrite(null);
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

    private static Object activeCluster(int event) {
        synchronized(DanpungLane.class){
            try{
                WeakReference<Object> ref=event==0?activeReceiver:activeMainReceiver;
                Object receiver=ref==null?null:ref.get();
                Output out=receiver==null?null:OUTPUTS.get(receiver);
                return out!=null&&(event==0||out.advance(event))?cluster(receiver):null;
            }catch(Throwable ignored){return null;}
        }
    }

    static Object liveMainCluster(){return activeCluster(LIVE);}
    static Object pendingMainCluster(){return activeCluster(REPEATING);}
    static Object liveLaneCluster(){return activeCluster(0);}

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
