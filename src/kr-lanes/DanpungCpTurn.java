package kr.danpung;

import android.os.SystemClock;
import kr.danpung.dnative.DCarPlayBridge;
import kr.danpung.dnative.DLanesBridge;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CP main/trip validity, independent of phone lane ownership. Only successful
 * original cluster calls establish ownership. Missing-angle reuse is restricted
 * to the same observed maneuver, and never retains an old distance or gauge.
 */
public final class DanpungCpTurn implements DanpungTrapBar.CpRenewal {
    static final long PENDING_MAX_AGE_MS = 10000L;
    /**
     * Upper bound (3 min: a red light before the junction, where 30 s blanked a 54.6 s wait) of one main-turn hold
     * after a 0x5201 trip jump that invalidated only the derived leg. Counted from the first hold; never extended.
     */
    static final long TURN_HOLD_MAX_MS = 180000L;
    /** distanceKind(): keep the already displayed turn, but publish no distance, gauge or AR bar. */
    static final int KIND_HOLD = -1;
    private static final int KIND_OLD_LIST = -2, KIND_WAIT_DISTANCE = -3;
    private static final String LANE_ONLY_TOKEN = "danpung.lane_only";
    private static final Object NO_OWNER_CLASS = new Object();
    static volatile Long clockForTest;

    private static WeakReference<Object> owner;
    private static State current;
    private static boolean guidanceDisabled;
    private static volatile Object guidanceScope = new Object();

    // These non-overloaded owner methods take zero to two Object arguments.
    // Cache only successful lookups. Invoke on every event so a new owner or
    // a revoked ticket is always checked. Typed overloads stay explicit below.
    private static final ConcurrentHashMap<String, Method> OWNER_CALLS =
            new ConcurrentHashMap<String, Method>(16, 0.75f, 1);

    private static Object ownerCall(String name, Object... args) throws Exception {
        Method call = OWNER_CALLS.get(name);
        if (call == null) {
            Class<?> type = Class.forName("com.ev6.cpwl.DanpungProjectionOwner");
            if (args.length == 0) call = type.getMethod(name);
            else if (args.length == 1) call = type.getMethod(name, Object.class);
            else if (args.length == 2) call = type.getMethod(name, Object.class, Object.class);
            else throw new NoSuchMethodException(name);
            OWNER_CALLS.put(name, call);
        }
        return call.invoke(null, args);
    }

    static Object currentGuidanceScope() {
        return guidanceScope;
    }

    static Object standaloneToken() {
        return NO_OWNER_CLASS;
    }

    static Object captureLiveSubscriptionStamp() {
        try {
            Class<?> c = Class.forName("com.ev6.cpwl.DanpungProjectionOwner");
            try {
                return c.getMethod("currentWirelessRouteStamp", Boolean.TYPE).invoke(null, Boolean.TRUE);
            } catch (NoSuchMethodException legacy) {
                return c.getMethod("currentWirelessRouteStamp").invoke(null);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Object captureManeuverDispatchStamp() {
        try {
            return ownerCall("currentManeuverStamp");
        } catch (Exception unavailable) {
            return null;
        }
    }

    private static boolean isManeuverApprovedForToken(Object maneuver, Object token) {
        if (maneuver == null) return false;
        Object stamp = DanpungCpStandard.maneuverStamp(maneuver);
        if (stamp == null) {
            boolean wireless = token != null && token != NO_OWNER_CLASS && !(token instanceof Long);
            return !(wireless && DanpungCpStandard.isManeuverStampOverflowed(guidanceScope));
        }
        if (isRejectedSubscriptionStamp(stamp) || !DanpungCpStandard.maneuverFieldsIntact(maneuver)) return false;
        return token == null || token == NO_OWNER_CLASS || token instanceof Long || sameToken(stamp, token);
    }

    private static Object routeTable(Object u) throws Exception {
        return field(u, "Al");
    }

    private static Object lookupManeuver(Object value, Object component, int index) {
        try {
            Object group = ((Map<?, ?>) field(value, "Am")).get(component);
            return group instanceof Map ? ((Map<?, ?>) group).get(Integer.valueOf(index)) : null;
        } catch (Exception unavailable) {
            return null;
        }
    }

    static boolean isRejectedSubscriptionStamp(Object stamp) {
        if (stamp == null) return false;
        try {
            return Boolean.TRUE.equals(ownerCall("isRejectedRouteStamp", stamp));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isManeuverApproved(Object u, Object msg) {
        try {
            return Boolean.TRUE.equals(ownerCall("maneuverApproved", u, msg));
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static void clearManeuverMessageToken(Object u, Object msg) {
        try {
            ownerCall("clearManeuverMessageToken", u, msg);
        } catch (Throwable ignored) { }
    }

    private static final class PendingManeuver {
        final WeakReference<Object> owner;
        final Object scope;
        final WeakReference<Object> route;
        final Object routeToken;
        final int index;
        final int dist;
        final long firstAtMs;
        long latestAtMs;
        boolean refreshSent;

        PendingManeuver(Object owner, Object scope, Object route, Object routeToken, int index, int dist, long atMs) {
            this.owner = new WeakReference<Object>(owner);
            this.scope = scope;
            this.route = new WeakReference<Object>(route);
            this.routeToken = routeToken;
            this.index = index;
            this.dist = dist;
            firstAtMs = atMs;
            latestAtMs = atMs;
        }
    }

    private static final class RouteDistanceStamp {
        final WeakReference<Object> owner;
        final Object scope;
        final WeakReference<Object> route;
        final Object token;
        final int index;
        final long atMs;
        boolean refreshSent;
        WeakReference<Object> projectedMessage;
        WeakReference<Object> deferredMessage;
        int deferredIndex = -1, deferredAction;
        long deferredAt;
        int projectedKind;
        boolean independentlyVerified;
        // A synthetic angle and HUD icon are valid only for this dispatch.
        int inferredIcon, inferredAngle;
        final int verifiedMeters;
        final int maxVerifiedMeters;
        final boolean displayConsistent;
        final String savedBb;
        final int savedBc;
        final String lastValidBb;
        final int lastValidBc;
        final double minDisplayMeters;
        final double minPairMeters;
        final boolean finePairSeen;
        final WeakReference<Object> maneuverRef;
        final int maneuverType;
        final int maneuverMeters;
        final long maneuverLegSeq;

        RouteDistanceStamp(Object owner, Object scope, Object route, Object token,
                           int index, long atMs, boolean refreshSent,
                           int verifiedMeters, int maxVerifiedMeters, boolean displayConsistent, String savedBb, int savedBc,
                           String lastValidBb, int lastValidBc, double minDisplayMeters,
                           double minPairMeters, boolean finePairSeen, WeakReference<Object> maneuverRef,
                           int maneuverType, int maneuverMeters, long maneuverLegSeq) {
            this.owner = new WeakReference<Object>(owner);
            this.scope = scope;
            this.route = new WeakReference<Object>(route);
            this.token = token;
            this.index = index;
            this.atMs = atMs;
            this.refreshSent = refreshSent;
            this.verifiedMeters = verifiedMeters;
            this.maxVerifiedMeters = maxVerifiedMeters;
            this.displayConsistent = displayConsistent;
            this.savedBb = savedBb;
            this.savedBc = savedBc;
            this.lastValidBb = lastValidBb;
            this.lastValidBc = lastValidBc;
            this.minDisplayMeters = minDisplayMeters;
            this.minPairMeters = minPairMeters;
            this.finePairSeen = finePairSeen;
            this.maneuverRef = maneuverRef;
            this.maneuverType = maneuverType;
            this.maneuverMeters = maneuverMeters;
            this.maneuverLegSeq = maneuverLegSeq;
        }
    }

    private static boolean sameString(String a, String b) {
        return a == b || (a != null && a.equals(b));
    }

    private static long nowMs() {
        Long test = clockForTest;
        return test != null ? test.longValue() : SystemClock.elapsedRealtime();
    }

    private static boolean isPendingExpired(long now, long atMs) {
        return DanpungCpStandard.policy(80, 0, 0, 0, 0, now - atMs, 0) != 1;
    }

    private static boolean sameToken(Object a, Object b) {
        return a == b || (a != null && a.equals(b));
    }

    private static Object captureRouteToken(Object u, Object msg) {
        try {
            return ownerCall("routeMessageToken", u, msg);
        } catch (ClassNotFoundException standalone) {
            return NO_OWNER_CLASS;
        } catch (NoSuchMethodException legacy) {
            try {
                return ownerCall("routeToken", u);
            } catch (ClassNotFoundException standalone) {
                return NO_OWNER_CLASS;
            } catch (Throwable ignored) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isCurrentDispatchLaneOnly() {
        try {
            return Boolean.TRUE.equals(ownerCall("isLaneOnlyDispatch"));
        } catch (Throwable unavailable) { return false; }
    }

    public static boolean isRejectedRouteDispatch(Object u, Object msg) {
        try {
            return Boolean.TRUE.equals(ownerCall("isRejectedRouteDispatch", u, msg));
        } catch (Throwable unavailable) { return false; }
    }

    private static Object currentDispatchMessage(Object u) {
        try {
            return ownerCall("routeDispatchMessage", u);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean hasItem10(Object msg) {
        return DanpungCpRoute.uniqueItemInt(msg, 10, 99999999) >= 0;
    }

    private static final java.util.WeakHashMap<Object, Integer> laneLinks = new java.util.WeakHashMap<Object, Integer>();
    private static Object linksScope;

    // A stock e/v instance survives partial 0x5202 updates. Bind the string
    // and type observed together on an approved message to that instance.
    private static final class Junction {
        final Object scope = guidanceScope;
        final String instruction, shown;
        final int kind;
        Junction(int kind, String text, int slice) {
            this.kind = kind;
            instruction = text;
            shown = text.substring(slice >>> 8, slice & 255);
        }
    }
    private static final java.util.WeakHashMap<Object, Junction> junctions =
            new java.util.WeakHashMap<Object, Junction>();

    private static Junction junction(int type, String text) {
        if (type < 0) return null;
        try {
            int[] units = DLanesBridge.property(text, 0);
            int slice = units == null ? 0 : DLanesBridge.guidance(64, units, 0, type);
            return slice > 0 ? new Junction(type, text, slice) : null;
        } catch (Throwable unavailable) { return null; }
    }

    private static void bindJunction(Object maneuver, Junction name) {
        if (maneuver == null) return;
        synchronized (junctions) {
            if (name == null) junctions.remove(maneuver);
            else {
                if (junctions.size() >= 256) junctions.clear();
                junctions.put(maneuver, name);
            }
        }
    }

    public static String junctionName(Object maneuver, int type, String text, String road) {
        synchronized (junctions) {
            Junction name = junctions.get(maneuver);
            return name != null && name.scope == guidanceScope && name.kind == type
                    && name.instruction.equals(text) ? name.shown : road;
        }
    }

    private static void noteLaneLink(Object maneuver, int link) {
        if (maneuver == null) return;
        if (linksScope != guidanceScope || laneLinks.size() >= 256) laneLinks.clear();
        linksScope = guidanceScope;
        if (link >= 0) laneLinks.put(maneuver, Integer.valueOf(link));
        else laneLinks.remove(maneuver);
    }

    private static synchronized boolean verifiedLink(Object maneuver, int link) {
        return linksScope == guidanceScope && Integer.valueOf(link).equals(laneLinks.get(maneuver));
    }

    /** 직접 거리와 승인된 회전이 함께 관측된 경로의 차선 바인딩. */
    static final class LaneHint {
        final WeakReference<Object> owner, route, maneuver;
        final Object scope, token;
        final Integer component;
        final int step, linked, arrow;

        LaneHint(Object u, Object r, Facts f, Object stamp, int laneIndex, int direction) {
            owner = new WeakReference<Object>(u);
            route = new WeakReference<Object>(r);
            maneuver = new WeakReference<Object>(f.maneuver);
            scope = guidanceScope;
            token = stamp;
            component = Integer.valueOf(f.component);
            step = f.index;
            linked = laneIndex;
            arrow = direction;
        }

        boolean live(Object u) {
            if (u == null || owner.get() != u || scope != guidanceScope || !isRouteTokenValid(u, token)) return false;
            try {
                Object r = route.get(), m = maneuver.get();
                if (r == null || m == null || ((Map<?, ?>) routeTable(u)).get(component) != r) return false;
                Facts f = facts(u, component, r);
                return f != null && f.index == step && f.routeState == 1 && f.maneuver == m
                        && DanpungJunction.laneGuidanceIndex(m) == linked && verifiedLink(m, linked)
                        && isManeuverApprovedForToken(m, token);
            } catch (Throwable ignored) { return false; }
        }
    }

    static synchronized LaneHint laneHint(Object u, Object message) {
        if (u == null || !hasItem10(message) || !guidanceAllowed()) return null;
        Object token = captureRouteToken(u, message);
        if (token == null || Boolean.FALSE.equals(token) || LANE_ONLY_TOKEN.equals(token)) return null;
        try {
            Map<?, ?> routes = (Map<?, ?>) routeTable(u);
            int[] ids = DanpungCpRoute.itemInts(message, 0);
            Integer component;
            if (ids != null && ids.length == 1) component = Integer.valueOf(ids[0]);
            else if (!DanpungCpRoute.hasItem(message, 0) && routes.size() == 1)
                component = (Integer) routes.keySet().iterator().next();
            else return null;
            Object route = routes.get(component);
            RouteDistanceStamp distance = LAST_DIST.get(component);
            if (distance != null && distance.deferredMessage != null && distance.deferredMessage.get() == message) return null;
            Facts f = facts(u, component, route);
            if (f == null || f.routeState != 1 || !isManeuverApprovedForToken(f.maneuver, token)) return null;
            ApprovedIndex approved = APPROVED_INDEX.get(component);
            if (approved != null && approved.matches(u, route) && approved.unapprovedWrite) return null;
            int linked = DanpungJunction.laneGuidanceIndex(f.maneuver); // 0x5202 item 12. Item 11 is the exit angle (DU).
            int[] turn = DanpungCpStandard.nativeTurn(f.type, f.driving, f.junction, f.angle, f.presence == 1, f.routeState);
            if (turn == null || !verifiedLink(f.maneuver, linked)) return null;
            int shape = turn[0];
            if (shape != 13 && shape != 17 && shape != 18 && shape != 25 && shape != 31
                    && shape != 32 && shape != 33) return null;
            int arrow = shape == 31 ? 5 : DanpungLane.icon(turn[1]);
            return new LaneHint(u, route, f, token, linked, arrow);
        } catch (Throwable ignored) { return null; }
    }

    private static void clearRouteMessageToken(Object u, Object msg) {
        try {
            ownerCall("clearRouteMessageToken", u, msg);
        } catch (Throwable ignored) { }
    }

    private static boolean isRouteTokenValid(Object u, Object token) {
        if (token == NO_OWNER_CLASS) return true;
        if (token == null || Boolean.FALSE.equals(token)) return false;
        try {
            return Boolean.TRUE.equals(ownerCall("routeTokenValid", u, token));
        } catch (ClassNotFoundException standalone) {
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void requestRouteRefresh(Object u) {
        try {
            ownerCall("routeRefresh", u);
        } catch (Throwable ignored) { }
    }

    private static final LinkedHashMap<Integer, PendingManeuver> WAITING =
            new LinkedHashMap<Integer, PendingManeuver>();
    private static final LinkedHashMap<Integer, RouteDistanceStamp> LAST_DIST =
            new LinkedHashMap<Integer, RouteDistanceStamp>();

    private static final class ApprovedIndex {
        final WeakReference<Object> owner, route;
        final Object scope = guidanceScope;
        final int index;
        final int[] list;
        final boolean unapprovedWrite;
        boolean refreshSent;

        ApprovedIndex(Object u, Object r, int i, int[] bd, boolean unapproved) {
            owner = new WeakReference<Object>(u);
            route = new WeakReference<Object>(r);
            index = i;
            list = bd != null ? bd.clone() : new int[]{i};
            unapprovedWrite = unapproved;
        }

        boolean matches(Object u, Object r) {
            return owner.get() == u && scope == guidanceScope && route.get() == r;
        }
    }

    private static final LinkedHashMap<Integer, ApprovedIndex> APPROVED_INDEX = new LinkedHashMap<Integer, ApprovedIndex>();

    private static boolean approveIndex(Object u, Integer comp, Object route, int index, boolean explicitList) {
        ApprovedIndex ai = APPROVED_INDEX.get(comp);
        if (ai != null && ai.matches(u, route) && ai.unapprovedWrite && !explicitList) return false;
        int[] bd = null;
        try {
            Object value = field(route, "bd");
            if (value instanceof int[]) bd = (int[]) value;
        } catch (Exception unavailable) { }
        if (ai != null && ai.matches(u, route) && !ai.unapprovedWrite && ai.index == index
                && java.util.Arrays.equals(ai.list, bd)) return true;
        APPROVED_INDEX.put(comp, new ApprovedIndex(u, route, index, bd, false));
        return true;
    }

    // Fallback for callers running the OEM parser directly, without the Handler fence.
    private static void restoreOrMarkUnapprovedBd(Object u, Integer comp, Object route, Object msg) {
        DanpungCpStandard.clearTurnHandoff(route);
        DanpungCpStandard.clearExactDistance(route);
        if (route == null || !DanpungCpRoute.hasItem(msg, 13)) return;
        ApprovedIndex ai = APPROVED_INDEX.get(comp);
        if (ai != null && ai.matches(u, route)) {
            if (ai.unapprovedWrite) return;
            try {
                Field bd = route.getClass().getDeclaredField("bd");
                bd.setAccessible(true);
                bd.set(route, ai.list.clone());
                return;
            } catch (Exception unavailable) { }
        }
        APPROVED_INDEX.put(comp, new ApprovedIndex(u, route, -1, null, true));
    }

    private static void clearWaitingOwner(Object value) {
        Iterator<ApprovedIndex> indices = APPROVED_INDEX.values().iterator();
        while (indices.hasNext()) {
            Object u = indices.next().owner.get();
            if (value == null || u == null || u == value) indices.remove();
        }
        if (!WAITING.isEmpty()) {
            if (value == null) {
                WAITING.clear();
            } else {
                Iterator<Map.Entry<Integer, PendingManeuver>> it = WAITING.entrySet().iterator();
                while (it.hasNext()) {
                    PendingManeuver p = it.next().getValue();
                    Object o = p == null ? null : p.owner.get();
                    if (o == null || o == value) it.remove();
                }
            }
        }
        if (!LAST_DIST.isEmpty()) {
            if (value == null) {
                LAST_DIST.clear();
            } else {
                Iterator<Map.Entry<Integer, RouteDistanceStamp>> it = LAST_DIST.entrySet().iterator();
                while (it.hasNext()) {
                    RouteDistanceStamp s = it.next().getValue();
                    Object o = s == null ? null : s.owner.get();
                    if (o == null || o == value) it.remove();
                }
            }
        }
        stepLast = null;
        decisionLast = null;
        DanpungCpStandard.clearOwnerProgress(value);
    }

    // The output wrappers hold this same class monitor across the OEM cluster calls.
    public static synchronized void guidanceMode(Enum<?> mode) {
        clearRouteMessageToken(null, null);
        if (mode == null) return;
        if ("DISABLE".equals(mode.name())) {
            TUNNEL.cancel();
            if (!guidanceDisabled) {
                Destination d = current != null && current.scope == guidanceScope ? current.destination : null;
                guidanceScope = new Object();
                DanpungMainOwner.newCpSession();
                if (d != null) {
                    d.disabledScope = guidanceScope;
                    d.disabledAt = nowMs();
                }
            }
            guidanceDisabled = true;
            WAITING.clear();
            LAST_DIST.clear();
            APPROVED_INDEX.clear();
            stepLast = decisionLast = null;
            DanpungCpStandard.clearProgressAndLegs();
        }
        else if ("ENABLE".equals(mode.name())) {
            if (guidanceDisabled) {
                DanpungMainOwner.cancelCp();
                if (current != null) current.destination = null;
            }
            guidanceDisabled = false;
        }
    }

    public static synchronized void sessionCreated() {
        TUNNEL.cancel();
        DanpungTunnel.attachProjection(2);
        DanpungMainOwner.newCpSession();
        DanpungMainOwner.cancelCp();
        if (current != null) current.destination = null;
        clearRouteMessageToken(null, null);
        guidanceScope = new Object();
        guidanceDisabled = false;
        WAITING.clear();
        LAST_DIST.clear();
        APPROVED_INDEX.clear();
        stepLast = decisionLast = null;
        DanpungCpStandard.clearAllProgress();
    }
    public static synchronized boolean guidanceAllowed() {
        return !guidanceDisabled && !isCurrentDispatchLaneOnly();
    }


    private static final class State {
        // 타입은 private으로 유지하고 Java 7 대상 빌드의 생성자 접근용 합성 클래스를 피한다.
        State() { }

        static final long CLEAR_RETRY_MIN_MS = 250L;
        final Object scope=guidanceScope;
        boolean clearPending, mainGiveUp;
        // A speed-based passage retires only this turn. Keep the existing
        // trip receipt available for a genuine release or route timeout.
        boolean passedTurn;
        long lastMainFailMs = Long.MIN_VALUE, lastTripFailMs = Long.MIN_VALUE;
        long lastHudFailMs = Long.MIN_VALUE, lastHudDistFailMs = Long.MIN_VALUE;
        boolean main, trip, reusable, semantic, hud, lane, hudDistance, expired, resetSeen;
        /** The displayed turn is held while its derived distance is invalid (no AR renewal). */
        boolean distanceHeld, distanceOnly;
        long holdSinceMs;
        int component, index, type, driving, junction, routeState, angle, presence;
        int mainFailures, tripFailures, hudFailures, hudDistFailures;
        int projection, shape, direction, side;
        int[] reusedFormat;
        WeakReference<Object> maneuver;
        WeakReference<Object> cluster;
        WeakReference<Object> lastClearMsg;
        WeakReference<Object> arrivalTicket;
        Long wiredArrival;
        Destination destination;
    }

    // Repeated 0x5201 Arrived packets must neither extend nor restart a completed
    // window. A new ordinary write replaces State and a new session changes scope.
    private static boolean sameArrival(Object value, int comp, Object token) {
        State s = current;
        return s != null && s.scope == guidanceScope && !s.resetSeen && s.component == comp
                && token != null && sameOwner(value)
                && (s.wiredArrival != null ? s.wiredArrival.equals(token)
                        : s.arrivalTicket != null && s.arrivalTicket.get() == token);
    }

    private static boolean arrived(Object message, int component) {
        return DanpungCpRoute.hasExplicitArrivedState(message)
                && DanpungCpRoute.routeSignal(message, component, true) == 2;
    }

    private static final class Arrival implements Runnable, java.util.concurrent.Callable<Boolean> {
        final Object output, token;
        final State written;
        final int cycle;
        java.util.concurrent.Callable<?> live;

        Arrival(Object output, Object token, State written, int cycle) {
            this.output = output;
            this.token = token;
            this.written = written;
            this.cycle = cycle;
        }

        public Boolean call() throws Exception {
            if (current != written || !written.main || !sameArrival(output, written.component, token)
                    || cycle != DanpungMapTheme.generation()
                    || !Boolean.TRUE.equals(live.call()) || !isRouteTokenValid(output, token)) return Boolean.FALSE;
            Object route = ((Map<?, ?>)routeTable(output)).get(Integer.valueOf(written.component));
            return Boolean.valueOf(storedRouteState(route) == 2);
        }

        public void run() {
            synchronized (DanpungCpTurn.class) {
                // The watchdog checks receipt, cluster, lane and peer ownership
                // before each write. Never clear a replacement or a new phone.
                expireRoute(output, written, this);
            }
        }
    }

    private static void startArrival(Object value, State written) throws Exception {
        if (written.routeState != 2 || !DanpungCpStandard.explicitArrival()
                || written != routeReceipt(value)) return;
        Object msg = currentDispatchMessage(value);
        if (!arrived(msg, written.component)) return;
        int cycle = DanpungMapTheme.generation();
        Object token = captureRouteToken(value, msg);
        if (cycle < 0 || !isRouteTokenValid(value, token)) return;
        Arrival task = new Arrival(value, token, written, cycle);
        Object guard = ownerCall("scheduleArrival", value, task);
        if (!(guard instanceof java.util.concurrent.Callable)) return;
        task.live = (java.util.concurrent.Callable<?>)guard;
        if (token instanceof Long) written.wiredArrival = (Long)token;
        else written.arrivalTicket = new WeakReference<Object>(token);
    }

    // Only a successful, exact final-destination write can be inherited by
    // Navi. The owner revokes it on transport loss without taking our lock.
    private static final class Destination implements Runnable {
        final int display, symbol, generation;
        final long measured;
        final WeakReference<Object> subscription, message;
        final String active;
        int meters;
        boolean ending, cleared, blanking;
        long disabledAt = -1, clearedAt = -1;
        Object disabledScope;
        volatile boolean revoked;
        volatile String receipt;

        Destination(int step, int total, int type, Object token, Object source, String writer, int cycle) {
            display = step;
            meters = Math.max(step, total);
            symbol = type;
            generation = cycle;
            subscription = new WeakReference<Object>(token);
            message = new WeakReference<Object>(source);
            active = writer;
            measured = nowMs();
        }

        public void run() {
            revoked = true;
            DanpungMainOwner.cancelArrival(receipt);
        }
    }

    private static void rememberDestination(Object value, Object route, State written, Facts f,
                                            RouteDistanceStamp stamp, int[] formatted) throws Exception {
        if (f.routeState != 1 || !f.lastStep || (f.type != 12 && f.type != 24 && f.type != 25)
                || formatted == null || formatted.length < 4 || formatted[0] < 112 || formatted[0] > 114
                || stamp == null || stamp.projectedKind != 1 || stamp.index != f.index
                || !DanpungCpStandard.explicitArrival() || routeReceipt(value) != written) return;
        Object message = currentDispatchMessage(value);
        Object token = captureRouteToken(value, message);
        if (message == null || token == null || token == NO_OWNER_CLASS || Boolean.FALSE.equals(token)
                || stamp.projectedMessage == null || stamp.projectedMessage.get() != message
                || stamp.route.get() != route || stamp.owner.get() != value || stamp.scope != guidanceScope
                || !sameToken(stamp.token, token) || !isManeuverApprovedForToken(f.maneuver, token)) return;
        DistanceItems arrival = new DistanceItems(message, true);
        int step = arrival.step, total = arrival.total;
        if (step < 0 || step != DanpungCpStandard.exactMeters(route)
                || total < -1 || total >= 0 && !DanpungCpStandard.tripMatches(route, total)) return;
        String active = DanpungMainOwner.activeToken(DanpungMainOwner.CP);
        int cycle = DanpungMapTheme.generation();
        Object scope = token instanceof Long ? ownerCall("wiredDestinationScope", value) : token;
        if (cycle >= 0 && active != null && scope != null) {
            written.destination = new Destination(step, total, formatted[0], scope, message, active, cycle);
            destinationNote(1, written.destination);
        }
    }

    private static void destinationNote(int stage, Destination d) {
        if (DanpungLog.on()) DanpungLane.note("cp", "cparrival v=1 stage=" + stage
                + " step=" + d.display + " target=" + d.meters + " age=" + (nowMs() - d.measured)
                + " disabled=" + (d.disabledScope == null ? 0 : 1) + " cleared=" + (d.cleared ? 1 : 0));
    }

    /** NA is observational only. Require both the OEM mode transition and
     * a strictly addressed Inactive on the same retiring subscription. */
    public static synchronized Object releasedDestinationEnd(Object value, Object message, Object token) {
        Destination d = current == null ? null : current.destination;
        if (!guidanceDisabled || d == null || d.disabledScope != guidanceScope) return null;
        return destinationEnd(value, message, token);
    }

    /** Called before OEM parsing, exclusively for accepted 0x5201 Inactive.
     * A transport Stop, a timeout and a stale dispatch do not take this path. */
    public static synchronized Object destinationEnd(Object value, Object message, Object token) {
        State s = current;
        if (s == null || s.destination == null || !sameOwner(value) || s.resetSeen || s.mainGiveUp
                || s.clearPending || s.distanceHeld || !DanpungCpStandard.explicitArrival()
                || s.cluster == null || s.cluster.get() == null || s.cluster.get() != clusterOf(value)
                || message != currentDispatchMessage(value)
                || DanpungCpRoute.uniqueItemInt(message, 0, 65535) != s.component
                || DanpungCpRoute.routeSignal(message, s.component) != 0) return null;
        Destination d = s.destination;
        if (d.ending || token == null || d.subscription.get() != token || !eligible(s, d)) return null;
        if (d.receipt == null ? !s.main || !d.active.equals(DanpungMainOwner.activeToken(DanpungMainOwner.CP))
                : !d.receipt.equals(DanpungMainOwner.clearedToken(DanpungMainOwner.CP))) return null;
        DistanceItems arrival = new DistanceItems(message, true);
        int step = arrival.step, total = arrival.total;
        if (step < -1 || total < -1) return null;
        d.meters = Math.max(d.meters, Math.max(step, total));
        d.ending = true;
        destinationNote(2, d);
        if (d.receipt != null) handover(s, d);
        return d;
    }

    private static boolean eligible(State s, Destination d) {
        long now = nowMs();
        return !d.revoked && current == s && d.generation == DanpungMapTheme.generation()
                && now >= d.measured && now - d.measured <= 2500L
                && (s.scope == guidanceScope || d.disabledScope == guidanceScope
                        && now >= d.disabledAt && now - d.disabledAt <= 500L)
                && (d.clearedAt < 0 || now >= d.clearedAt && now - d.clearedAt <= 500L);
    }

    private static void handover(State s, Destination d) {
        if (!d.revoked && DanpungMainOwner.publishCp(d.meters, d.display, d.symbol, d.receipt)) {
            s.expired = true;
            if (d.revoked) DanpungMainOwner.cancelCp();
            destinationNote(d.revoked ? 5 : 4, d);
        } else destinationNote(5, d);
    }

    private static void mainCleared(State s) {
        Destination d = s.destination;
        boolean accepted = d != null && (d.ending || d.blanking) && d.cleared && eligible(s, d)
                && d.active.equals(DanpungMainOwner.activeToken(DanpungMainOwner.CP));
        DanpungMainOwner.cleared(DanpungMainOwner.CP);
        if (!accepted) return;
        // Some phones send the Inactive packet just after DISABLE and nS.
        // Saving this clear receipt does not grant permission to infer arrival.
        d.clearedAt = nowMs();
        d.receipt = DanpungMainOwner.clearedToken(DanpungMainOwner.CP);
        destinationNote(3, d);
        if (d.ending && d.receipt != null) handover(s, d);
    }

    /** Read distance siblings in one scan. A later decision always rereads the live message. */
    static final class DistanceItems {
        int step = -1, total = -1, unit = -1;
        boolean hasDisplay;
        private String display;

        DistanceItems(Object message, boolean arrival) {
            if (message == null) return;
            try {
                Object group = DanpungCpRoute.call(message, "getItemGroup");
                if (group == null) return;
                int count = DanpungCpRoute.number(group, "getItemCnt");
                if (count <= 0 || count > DanpungCpRoute.MAX_ITEMS) return;
                for (int i = 0; i < count; i++) {
                    Object entry = DanpungCpRoute.item(group, i);
                    if (entry == null) continue;
                    int id = DanpungCpRoute.number(entry, "getItemId");
                    if (id == 10) {
                        step = step == -1 ? DanpungCpRoute.scalar(entry, id, arrival ? 60 : 99999999) : -2;
                    } else if (arrival) {
                        if (id == 7) total = total == -1 ? DanpungCpRoute.scalar(entry, id, 60) : -2;
                    } else if (id == 12) {
                        unit = unit == -1 ? DanpungCpRoute.scalar(entry, id, 4) : -2;
                    } else if (id == 11) {
                        display = hasDisplay ? null : DanpungCpRoute.displayText(entry);
                        hasDisplay = true;
                    }
                }
            } catch (Throwable unreadable) {
                // An incomplete traversal proves no uniqueness. Distinguish
                // unseen (-1) from invalid or possibly repeated (-2).
                if (step >= 0) step = -2;
                if (total >= 0) total = -2;
                if (unit >= 0) unit = -2;
                display = null;
            }
        }

        long digits(String expected, int expectedUnit) {
            if (unit < 0 || expectedUnit != unit || display == null
                    || (expected != null && !expected.equals(display))) return -1;
            return DanpungCpRoute.decimal(display);
        }
    }

    private static final class Facts {
        Facts() { }

        Object maneuver;
        boolean lastStep;
        int component, index, type, driving, junction, routeState, angle, presence;
    }

    private DanpungCpTurn() { }

    // DiPO에서 주 안내 소유자가 생기기 전에 등록한다. 미등록 프로세스에는 갱신할 CP 안내가 없다.
    static {
        DanpungTrapBar.cpRenewal = new DanpungCpTurn();
    }

    @Override public boolean active(int[] key) {
        return renewal(key);
    }

    private static boolean sameOwner(Object value) {
        return value != null && owner != null && owner.get() == value;
    }

    private static boolean same(State state, Facts facts) {
        return state != null && facts != null && state.reusable && state.maneuver != null
                && state.maneuver.get() == facts.maneuver
                && state.component == facts.component && state.index == facts.index
                && state.type == facts.type && state.driving == facts.driving
                && state.junction == facts.junction && state.routeState == facts.routeState;
    }

    private static boolean mayReuse(Object value, Facts facts) {
        return sameOwner(value) && current != null && current.main && same(current, facts)
                && facts.presence == 0 && facts.angle == 0
                && DanpungMainOwner.canClear(DanpungMainOwner.CP);
    }

    private static int[] decisionLast;
    private static int decisionGeneration;

    private static void recordDecision(int comp, int index, int kind, int inIcon, int outIcon, int why) {
        if (!DanpungLog.metrics()) return;
        int c = DanpungStandard.clamp(comp, -1, 65535);
        int idx = DanpungStandard.clamp(index, -1, 65535);
        int k = DanpungStandard.clamp(kind, 0, 5);
        int in = DanpungStandard.clamp(inIcon, -1, 65535);
        int out = DanpungStandard.clamp(outIcon, 0, 65535);
        int w = DanpungStandard.clamp(why, 0, 4);
        int generation = DanpungLog.generation();
        if (generation == decisionGeneration && duplicate(decisionLast, c, idx, k, out, w)) return;
        decisionGeneration = generation;
        decisionLast = new int[]{c, idx, k, out, w};
        DanpungCpInput.turnDecision(c, idx, k, in, out, w);
    }

    // A message may visit projection() and routeUpdated(). Keep the prior trusted
    // stamp until a different distance or a later explicit list confirms the step.
    private static int changedStep(RouteDistanceStamp prev, Object message, int index,
                                   int raw, int leg, long now, boolean explicitList) {
        int action = DanpungCpStandard.policy(83, prev.index, index, prev.verifiedMeters, raw,
                now - prev.atMs, leg);
        if (action <= 0) return 0;
        if (prev.deferredIndex == index && prev.deferredAction == action) {
            if (explicitList && DanpungCpStandard.policy(88, action, 0, 0, 0, now - prev.deferredAt, 0) == 1)
                return 0;
        } else {
            prev.deferredIndex = index;
            prev.deferredAction = action;
            prev.deferredAt = now;
        }
        prev.deferredMessage = new WeakReference<Object>(message);
        return action == 1 ? KIND_OLD_LIST : KIND_WAIT_DISTANCE;
    }

    // The OEM calls projection inside u.c, then routeUpdated after u.c. Consume the
    // first decision once so the second hook cannot reinterpret an already corrected display.
    private static int distanceKind(Object value, Integer component, Object route, Object token, int index,
                                    Object message, boolean explicitList, boolean projected,
                                    Object approvedManeuver, boolean hasManeuver) {
        long now = nowMs();
        RouteDistanceStamp prev = LAST_DIST.get(component);
        boolean stream = prev != null && prev.owner.get() == value && prev.scope == guidanceScope
                && prev.route.get() == route && sameToken(prev.token, token);
        boolean matches = stream && prev.index == index;
        if (stream && prev.deferredIndex == index && prev.deferredMessage != null && prev.deferredMessage.get() == message)
            return prev.deferredAction == 1 ? KIND_OLD_LIST : KIND_WAIT_DISTANCE;
        if (!projected && matches && prev.projectedMessage != null && prev.projectedMessage.get() == message) {
            prev.projectedMessage = null;
            return prev.projectedKind;
        }
        boolean fresh = matches && prev.atMs != Long.MIN_VALUE && !isPendingExpired(now, prev.atMs);
        Object prevManeuver = prev != null && prev.maneuverRef != null ? prev.maneuverRef.get() : null;
        int curManeuverType = approvedManeuver != null ? safeIntField(approvedManeuver, "DM", -1) : -1;
        int curManeuverMeters = approvedManeuver != null ? safeIntField(approvedManeuver, "DO", -1) : -1;
        long curManeuverLegSeq = DanpungCpStandard.legSeq(approvedManeuver);
        boolean typeChanged = fresh && prev.maneuverType >= 0 && curManeuverType >= 0
                && prev.maneuverType != curManeuverType;
        boolean maneuverChanged = approvedManeuver != null && prev != null && prev.maneuverRef != null
                && ((prevManeuver != approvedManeuver)
                || (curManeuverLegSeq >= 0L && prev.maneuverLegSeq != curManeuverLegSeq)
                || (prev.maneuverMeters >= 0 && curManeuverMeters != prev.maneuverMeters));
        boolean legUpdated = fresh && maneuverChanged;
        int prevMaxVerified = prev != null ? Math.max(prev.maxVerifiedMeters, prev.verifiedMeters) : -1;
        int maneuverBound = prev != null ? Math.max(prevMaxVerified, prev.maneuverMeters) : -1;
        if (fresh && approvedManeuver != null && (typeChanged || legUpdated)
                && DanpungCpStandard.policy(82, (typeChanged ? 1 : 0) | (legUpdated ? 2 : 0),
                        maneuverBound, curManeuverMeters, 0, 0, 0) != 0) fresh = false;
        DistanceItems items = new DistanceItems(message, false);
        int u10 = items.step;
        int exact = DanpungCpStandard.exactMeters(route);
        boolean exactStored = exact == u10 || (exact < 0 && !DanpungCpStandard.hasRouteBegin(route));
        int state = safeIntField(route, "aR", -1);
        boolean arrived = state == 2 && DanpungCpRoute.hasExplicitArrivedState(message);
        int source = DanpungCpStandard.policy(81, u10, (arrived ? 1 : 0) | (exactStored ? 2 : 0), 0, 0, 0, 0);
        if (stream && !matches && state == 1 && source == 1 && prev.independentlyVerified && prev.atMs != Long.MIN_VALUE) {
            int leg = hasManeuver ? DanpungCpStandard.freshLegMeters(approvedManeuver, guidanceScope, token, curManeuverMeters) : -1;
            int action = changedStep(prev, message, index, u10, leg, now, explicitList);
            if (action < 0) {
                DanpungCpStandard.clearExactDistance(route);
                DanpungCpStandard.clearTurnHandoff(route);
                return action;
            }
        }
        String display = safeStringField(route, "bb");
        int unit = safeIntField(route, "bc", -1);
        // A missing field can prove the pair was present, never its distance.
        long item11 = items.digits(display, unit);
        double pairMeters = DanpungCpRoute.displayMeters(item11, unit);
        boolean pair = pairMeters >= 0.0;
        long digits = display == null ? -1 : item11;
        int quality = 0;
        boolean partial = !pair && (items.hasDisplay || items.unit != -1);
        int kind = 0;
        int meters = -1;
        boolean consistent = false;
        double minDisplayMeters = -1.0;
        if (source == 5) {
            kind = 5;
            meters = 0;
            DanpungCpStandard.clearExactDistance(route);
            if (pair) quality = DanpungCpRoute.displayFacts(meters, digits, unit);
            consistent = (quality & DanpungCpRoute.CONSISTENT) != 0;
            if (consistent) DanpungCpStandard.noteCurrentDisplayValidity(route, true);
            else DanpungCpStandard.noteStampDisplayOverride(route, 0);
        } else if (source <= 0) {
            DanpungCpStandard.clearExactDistance(route);
        } else if (source == 1) {
            kind = 1;
            meters = u10;
            if (pair) quality = DanpungCpRoute.displayFacts(meters, digits, unit);
            consistent = (quality & DanpungCpRoute.CONSISTENT) != 0;
            if (exact >= 0 || consistent) DanpungCpStandard.noteCurrentDisplayValidity(route, consistent);
            else DanpungCpStandard.noteStampDisplayOverride(route, u10);
        } else {
            meters = hasManeuver ? DanpungCpStandard.resolveDistanceForTurn(
                    value, component, route, guidanceScope, token, explicitList) : -1;
            if (meters >= 0) {
                kind = 3;
                if (pair) quality = DanpungCpRoute.displayFacts(meters, digits, unit);
                consistent = (quality & DanpungCpRoute.CONSISTENT) != 0;
                if (consistent) DanpungCpStandard.preserveDisplayForHandoff(route);
            } else if (pair) {
                double curMeters = digits >= 0 ? pairMeters : -1.0;
                double val = DanpungCpRoute.displayValue(digits);
                double prevVal = fresh && prev.lastValidBb != null && prev.lastValidBc == unit
                        ? DanpungCpRoute.parseNonNegativeDouble(prev.lastValidBb) : -1.0;
                int prior = fresh ? prev.verifiedMeters : -1;
                quality = DanpungCpRoute.displayFacts(prior, digits, unit);
                boolean overrun = DanpungCpStandard.isDerivedTripOverrun(route, component.intValue(), index);
                boolean blocked = (quality & DanpungCpRoute.INVALID) != 0
                        || overrun && (quality & DanpungCpRoute.COARSE) != 0
                        || DanpungCpStandard.exceedsTripBound(route, digits, unit, overrun);
                boolean exceeds = fresh && ((!prev.displayConsistent && sameString(prev.savedBb, display)
                        && prev.savedBc == unit && (prior < 0 || (quality & DanpungCpRoute.CONSISTENT) == 0))
                        || (prior >= 0 && (quality & DanpungCpRoute.OVER) != 0));
                int facts = (fresh ? 1 : 0) | (fresh && prev.finePairSeen ? 2 : 0)
                        | (fresh && prev.lastValidBb != null ? 4 : 0)
                        | (fresh && prev.minPairMeters >= 0.0 && curMeters > prev.minPairMeters + 0.0001 ? 8 : 0)
                        | ((quality & DanpungCpRoute.ROUNDED) != 0 ? 16 : 0)
                        | (prevVal >= 0.0 && val > prevVal + 0.0001 ? 32 : 0)
                        | (fresh && prev.minDisplayMeters >= 0.0 && curMeters > prev.minDisplayMeters + 0.0001 ? 64 : 0)
                        | (exceeds ? 128 : 0) | (overrun ? 256 : 0) | (blocked ? 512 : 0);
                int displayResult = DanpungCpStandard.policy(84, facts, prior,
                        curMeters >= 0.0 ? (int) Math.round(curMeters) : -1, 0, 0, 0);
                if (displayResult >= 0) {
                    kind = 4;
                    consistent = true;
                    meters = displayResult & 0x07ffffff;
                    boolean coarseFirst = (displayResult & 0x08000000) != 0;
                    minDisplayMeters = !coarseFirst && fresh && prev.minDisplayMeters >= 0.0
                            ? Math.min(prev.minDisplayMeters, curMeters) : curMeters;
                    DanpungCpStandard.noteCurrentDisplayValidity(route, true);
                }
            } else if (fresh) {
                int facts = (partial ? 1 : 0) | (prev.projectedKind == 0 ? 2 : 0)
                        | (safeIntField(route, "aR", -1) != 1 ? 4 : 0)
                        | (DanpungCpStandard.isStampIncompatibleWithProgress(
                                route, prev.verifiedMeters, prev.savedBb, prev.savedBc) ? 8 : 0)
                        | (prev.independentlyVerified ? 16 : 0) | (!DanpungCpRoute.hasItem(message, 7) ? 32 : 0)
                        | (prev.displayConsistent && sameString(prev.savedBb, display) && prev.savedBc == unit ? 64 : 0)
                        | (prev.verifiedMeters >= 0 ? 128 : 0);
                int reuse = DanpungCpStandard.policy(85, facts, 0, 0, 0, 0, 0);
                if (reuse > 0) {
                    kind = 2;
                    if (reuse == 2) DanpungCpStandard.noteCurrentDisplayValidity(route, true);
                    else DanpungCpStandard.noteStampDisplayOverride(route, prev.verifiedMeters);
                }
            }
        }
        if (kind == 0 && u10 == -1 && !arrived && !pair
                && holdTurn(value, component, route, token, index, prev, matches, approvedManeuver, now)) {
            // Keep the last verified stamp, time and refresh budget: a hold is not a new distance.
            prev.projectedMessage = projected ? new WeakReference<Object>(message) : null;
            prev.projectedKind = KIND_HOLD;
            return KIND_HOLD;
        }
        if (index >= 0 && index <= 65535) {
            // An untrusted pair may preserve an upper bound but never renew it.
            boolean priorBound = fresh && (prev.verifiedMeters >= 0 || prev.minDisplayMeters >= 0.0
                    || prev.lastValidBb != null || prev.minPairMeters >= 0.0 || prev.finePairSeen);
            int facts = (fresh ? 1 : 0) | (priorBound ? 2 : 0) | (fresh && prev.finePairSeen ? 4 : 0)
                    | (maneuverChanged ? 8 : 0) | (approvedManeuver != null ? 16 : 0)
                    | (fresh && prev.maneuverRef != null ? 32 : 0)
                    | (fresh && prev.maneuverType < 0 && prev.maneuverMeters < 0 ? 64 : 0)
                    | (fresh && prev.independentlyVerified ? 128 : 0);
            int history = DanpungCpStandard.policy(87, kind, facts, meters, fresh ? prev.verifiedMeters : -1, 0, 0);
            if (history < 0) history = 0;
            boolean retainBound = (history & 1) != 0;
            boolean carryTurnPairHistory = (history & 2) != 0;
            boolean bindCurrentManeuver = (history & 4) != 0;
            long observed = kind == 2 ? prev.atMs : kind != 0 ? now : retainBound ? prev.atMs : Long.MIN_VALUE;
            // A reused stamp refers to the saved route field even when
            // this message has no item 11. Do not refresh its age.
            if (consistent && kind == 2) {
                digits = DanpungCpRoute.decimal(display);
                quality = DanpungCpRoute.displayFacts(-1, digits, unit);
                pairMeters = DanpungCpRoute.displayMeters(digits, unit);
            }
            double currentPairMeters = consistent ? pairMeters : -1.0;
            if (kind == 1 || kind == 3 || kind == 5) {
                minDisplayMeters = Math.max((double) meters, currentPairMeters);
            } else if (kind == 2 || (retainBound && fresh)) {
                meters = prev.verifiedMeters;
                minDisplayMeters = prev.minDisplayMeters;
            }
            int nextMaxVerified = carryTurnPairHistory ? Math.max(prevMaxVerified, meters) : meters;
            double prevMinPair = carryTurnPairHistory ? prev.minPairMeters : -1.0;
            double nextMinPair = currentPairMeters >= 0.0
                    ? (prevMinPair >= 0.0 ? Math.min(prevMinPair, currentPairMeters) : currentPairMeters)
                    : prevMinPair;
            boolean nextFineSeen = (carryTurnPairHistory && prev.finePairSeen)
                    || (consistent && (quality & (DanpungCpRoute.COARSE | DanpungCpRoute.INVALID)) == 0);
            WeakReference<Object> nextManeuverRef = approvedManeuver != null
                    ? new WeakReference<Object>(approvedManeuver)
                    : (carryTurnPairHistory ? prev.maneuverRef : null);
            int nextManeuverType = bindCurrentManeuver && curManeuverType >= 0
                    ? curManeuverType
                    : (carryTurnPairHistory ? prev.maneuverType : -1);
            int nextManeuverMeters;
            if (carryTurnPairHistory) {
                if (prev.maneuverMeters > 0) {
                    nextManeuverMeters = prev.maneuverMeters;
                } else if (bindCurrentManeuver && (prev.maneuverRef == null || maneuverChanged)) {
                    nextManeuverMeters = curManeuverMeters;
                } else {
                    nextManeuverMeters = prev.maneuverMeters;
                }
            } else {
                nextManeuverMeters = bindCurrentManeuver ? curManeuverMeters : -1;
            }
            long nextManeuverLegSeq = curManeuverLegSeq >= 0L
                    ? curManeuverLegSeq
                    : (carryTurnPairHistory ? prev.maneuverLegSeq : -1L);
            boolean keepSavedDisplay = kind == 2 || (kind == 0 && !pair && retainBound && fresh);
            boolean stampConsistent = keepSavedDisplay ? prev.displayConsistent : consistent;
            String stampBb = keepSavedDisplay ? prev.savedBb : display;
            int stampBc = keepSavedDisplay ? prev.savedBc : unit;
            String validBb = consistent ? display : (kind == 2 || (retainBound && fresh)) ? prev.lastValidBb : null;
            int validBc = consistent ? unit : (kind == 2 || (retainBound && fresh)) ? prev.lastValidBc : -1;
            boolean bindOnKind2 = kind == 2 && bindCurrentManeuver && (prev.maneuverRef == null || maneuverChanged);
            // Binding a companion detail on a replay preserves the original time and refresh budget.
            RouteDistanceStamp stamp = (kind == 2 && !bindOnKind2) ? prev : new RouteDistanceStamp(value, guidanceScope, route,
                    token, index, observed, (kind == 2 || (kind == 0 && matches)) && prev.refreshSent,
                    meters, nextMaxVerified, stampConsistent, stampBb, stampBc, validBb, validBc, minDisplayMeters,
                    nextMinPair, nextFineSeen, nextManeuverRef, nextManeuverType, nextManeuverMeters, nextManeuverLegSeq);
            stamp.projectedMessage = projected ? new WeakReference<Object>(message) : null;
            stamp.independentlyVerified = (history & 8) != 0;
            stamp.projectedKind = kind;
            LAST_DIST.put(component, stamp);
        }
        return kind;
    }

    /**
     * True only when the main turn this owner already sent stays exactly the current approved maneuver
     * (same scope, token, component, index, kind, side, junction, angle, active state) and the only
     * failure is a 0x5201 trip discontinuity of its derived leg. Starts the bounded hold and drops the
     * AR bar at once; every other kind-0 cause, an expired hold, or a changed turn still clears.
     */
    private static boolean holdTurn(Object value, Integer component, Object route, Object token, int index,
                                    RouteDistanceStamp prev, boolean matches, Object approvedManeuver, long now) {
        if (!matches || prev == null || approvedManeuver == null || component == null || index < 0) return false;
        State s = current;
        if (s == null || s.maneuver == null) return false;
        Facts f;
        try {
            f = facts(value, component, route);
        } catch (Throwable unreadable) {
            return false;
        }
        if (f == null) return false;
        int evidence = (prev.verifiedMeters >= 0 && prev.independentlyVerified ? 1 : 0)
                | (sameOwner(value) && s.main && s.scope == guidanceScope && !s.clearPending && !s.expired ? 2 : 0)
                | (DanpungCpStandard.isDerivedTripOverrun(route, component.intValue(), index) ? 4 : 0)
                | (f.routeState == 1 && s.routeState == 1 && f.index == index && s.index == f.index
                        && s.component == f.component ? 8 : 0)
                | (f.maneuver == approvedManeuver && s.maneuver.get() == f.maneuver ? 16 : 0)
                | (s.type == f.type && s.driving == f.driving && s.junction == f.junction
                        && s.angle == f.angle && s.presence == f.presence ? 32 : 0);
        if (DanpungCpStandard.policy(86, evidence, 0, 0, 0, s.distanceHeld ? now - s.holdSinceMs : 0, 0) != 1)
            return false;
        if (s.distanceHeld) return true;
        s.distanceHeld = true;
        s.holdSinceMs = now;
        DanpungTrapBar.ours(DanpungTrapBar.PATH_CP, 0, 0);
        return true;
    }

    private static boolean holdWithinLimit(State s, long now) {
        return DanpungCpStandard.policy(89, 0, 0, 0, 0, now - s.holdSinceMs, 0) == 1;
    }

    /** A current parser snapshot must describe the same maneuver as its verified distance. */
    private static boolean currentDistance(Object owner, Object route, Object token,
            Object message, Facts f, RouteDistanceStamp stamp) {
        if (f == null || f.routeState != 1 || token == null || token == NO_OWNER_CLASS
                || message == null || guidanceDisabled || stamp == null || stamp.scope != guidanceScope
                || stamp.owner.get() != owner || stamp.route.get() != route || !sameToken(stamp.token, token)
                || stamp.projectedMessage == null || stamp.projectedMessage.get() != message
                || stamp.index != f.index || stamp.maneuverType != f.type || stamp.maneuverRef == null
                || stamp.maneuverRef.get() != f.maneuver || !isManeuverApprovedForToken(f.maneuver, token)
                || !isRouteTokenValid(owner, token)) return false;
        if (!(token instanceof Long) && !sameToken(DanpungCpStandard.maneuverStamp(f.maneuver), token)) return false;
        return DanpungCpStandard.policy(79, stamp.projectedKind, DanpungCpStandard.guidanceMeters(route),
                stamp.verifiedMeters, stamp.independentlyVerified ? 1 : 0, 0, 0) == 1;
    }

    /** No main icon exists. Use the upstream HUD distance method only after
     * our previous main was cleared, and only for an exact, authorized sample.
     * distanceSent is called after the actual cluster call, never on its entry. */
    private static void hudMeters(Object value, Facts f, RouteDistanceStamp stamp) {
        State s = current;
        if (s == null || !sameOwner(value) || s.scope != guidanceScope || s.component != f.component
                || s.resetSeen || s.expired || s.main || s.hud || s.clearPending || s.mainGiveUp
                || !DanpungMainOwner.ownsClear(DanpungMainOwner.CP) || verifiedOwnedCluster(value) == null) return;
        try {
            Method send = value.getClass().getDeclaredMethod("sendHudDist", Float.TYPE, Integer.TYPE);
            send.setAccessible(true);
            if (!isRouteTokenValid(value, stamp.token) || !DanpungMainOwner.ownsClear(DanpungMainOwner.CP)) return;
            s.distanceOnly = true;
            s.index = f.index;
            s.projection = 0;
            s.reusable = false;
            s.maneuver = new WeakReference<Object>(f.maneuver);
            send.invoke(value, Float.valueOf(stamp.verifiedMeters), Integer.valueOf(0));
            if (current == s && s.hudDistance) {
                ownerCall("routeWritten", value);
            }
        } catch (Exception unavailable) {
            // Never grant permission to clear an unacknowledged write.
        } finally {
            if (!s.hudDistance) s.distanceOnly = false;
        }
    }

    public static synchronized int projection(Object value, Object component, Object route, int original) {
        int comp = component instanceof Integer ? ((Integer) component).intValue() : -1;
        int targetIndex = -1;
        if (route != null) {
            try {
                Object bdObj = field(route, "bd");
                if (bdObj instanceof int[] && ((int[]) bdObj).length > 0) targetIndex = ((int[]) bdObj)[0];
            } catch (Throwable ignored) { }
        }
        Object dispatchMsg = currentDispatchMessage(value);
        Object tok = captureRouteToken(value, dispatchMsg);
        if (LANE_ONLY_TOKEN.equals(tok) || isCurrentDispatchLaneOnly()) return 0;
        if (Boolean.FALSE.equals(tok)) {
            restoreOrMarkUnapprovedBd(value, Integer.valueOf(comp), route, dispatchMsg);
            DanpungGuide.cpDistanceInvalidate(clusterOf(value));
            recordDecision(comp, targetIndex, 0, original, 0, 1);
            return 0;
        }
        int distKind = 0;
        boolean routeDispatch = dispatchMsg != null && component instanceof Integer && route != null;
        boolean explicitList = false;
        if (routeDispatch) {
            int[] msgList = DanpungCpRoute.itemInts(dispatchMsg, 13);
            explicitList = targetIndex >= 0 && msgList != null && msgList.length > 0 && msgList[0] == targetIndex;
            if (tok != null && targetIndex >= 0 && !approveIndex(value, (Integer) component, route, targetIndex, explicitList)) {
                DanpungCpStandard.clearTurnHandoff(route);
                DanpungCpStandard.clearExactDistance(route);
                DanpungGuide.cpDistanceInvalidate(clusterOf(value));
                recordDecision(comp, targetIndex, 0, original, 0, 1);
                return 0;
            }
            DanpungCpStandard.bindRouteContext(value, route, guidanceScope, tok, explicitList, targetIndex);
        }
        Object target = lookupManeuver(value, component, targetIndex);
        if (tok != null && target != null && !isManeuverApprovedForToken(target, tok)) {
            DanpungCpStandard.clearTurnHandoff(route);
            clearOwnedTurnOutputs(value, comp, dispatchMsg);
            DanpungGuide.cpDistanceInvalidate(clusterOf(value));
            recordDecision(comp, targetIndex, 0, original, 0, 1);
            return 0;
        }
        // An unavailable native policy must not erase a valid OEM icon.
        if (!DanpungCpStandard.policyReady()) {
            DanpungCpStandard.clearTurnHandoff(route);
            LAST_DIST.remove(component);
            if (sameOwner(value) && current != null) {
                current.reusable = false;
                current.reusedFormat = null;
            }
            return original;
        }
        // A cached OEM aR=2 with a fresh distance alone is not another arrival.
        if (storedRouteState(route) == 2 && DanpungCpStandard.explicitArrival()
                && (sameArrival(value, comp, tok) || !arrived(dispatchMsg, comp))) return 0;
        if (routeDispatch) {
            Integer compId = (Integer) component;
            distKind = distanceKind(value, compId, route, tok, targetIndex, dispatchMsg, explicitList, true, target, target != null);
            if (distKind == KIND_OLD_LIST || distKind == KIND_WAIT_DISTANCE) {
                if (distKind == KIND_WAIT_DISTANCE) clearOwnedTurnOutputs(value, comp, dispatchMsg);
                recordDecision(comp, targetIndex, 0, original, 0, distKind == KIND_OLD_LIST ? 1 : 2);
                return 0;
            }
            if (distKind == KIND_HOLD) {
                // Zero skips the OEM main/HUD write: the displayed turn stays, without a stale distance.
                DanpungCpStandard.clearTurnHandoff(route);
                DanpungGuide.cpDistanceInvalidate(clusterOf(value));
                recordDecision(comp, targetIndex, 0, original, 0, 4);
                return 0;
            }
            if (distKind == 0) {
                DanpungCpStandard.clearTurnHandoff(route);
                if (tok != null) clearOwnedTurnOutputs(value, comp, dispatchMsg);
                DanpungGuide.cpDistanceInvalidate(clusterOf(value));
                recordDecision(comp, targetIndex, 0, original, 0, 2);
                return 0;
            }
        } else if (dispatchMsg == null && route != null) {
            int exact = DanpungCpStandard.exactMeters(route);
            if (exact >= 0) {
                String curBb = safeStringField(route, "bb");
                if (curBb != null && curBb.length() > 0) {
                    DanpungCpStandard.noteCurrentDisplayValidity(route,
                            DanpungCpRoute.isConsistentValueAndUnit(exact, curBb, safeIntField(route, "bc", -1)));
                }
            }
        }
        Facts facts = null;
        try { facts = facts(value, component, route); } catch (Throwable ignored) { }
        RouteDistanceStamp stamp = routeDispatch ? LAST_DIST.get(component) : null;
        if (stamp != null) stamp.inferredIcon = 0;
        boolean distanceReady = original == 0 && currentDistance(value, route, tok, dispatchMsg, facts, stamp);
        boolean approved = distanceReady && facts.type == 0 && facts.presence == 1;
        int selected = DanpungCpStandard.projection(value, component, route, original, approved);
        if (approved && selected > 0) {
            stamp.inferredIcon = selected;
            stamp.inferredAngle = facts.angle;
        }
        int result = selected;
        try {
            if (current != null) current.reusedFormat = null;
            if (original == 0 && mayReuse(value, facts) && laneClearAllowed(value)) {
                result = current.projection;
            } else if (selected == 0) {
                if (sameOwner(value) && current != null) {
                    current.reusable = false;
                    boolean sameHud = distanceReady && distKind == 1 && current.distanceOnly
                            && current.component == comp && current.index == targetIndex
                            && current.maneuver != null && current.maneuver.get() == target;
                    if (!sameHud) clearOwnedTurnOutputs(value, comp, dispatchMsg);
                    if (distanceReady && distKind == 1) hudMeters(value, facts, stamp);
                }
            }
        } catch (Throwable ignored) { }
        if (result == 0) {
            if (route != null) DanpungCpStandard.clearTurnHandoff(route);
            DanpungGuide.cpDistanceInvalidate(clusterOf(value));
            recordDecision(comp, targetIndex, distKind, original, 0, 3);
        } else {
            recordDecision(comp, targetIndex, distKind, original, result, 0);
        }
        return result;
    }

    /** Recompute the current distance gauge from current exact meters, retaining only geometry. */
    private static final CpTunnel TUNNEL = new CpTunnel();

    /** Scope follows the original subscription, component and approved
     * manoeuvre. A distance-only HUD receipt cannot grant a main write. */
    private static final class CpTunnel extends DanpungTunnelDrive {
        private State output;
        private RouteDistanceStamp sample;

        CpTunnel() { super(2, DanpungCpTurn.class); }

        void forget() { output = null; sample = null; }

        boolean owns(Object receiver, Object service) throws Exception {
            State s = output;
            if (s == null || s != current || s.scope != guidanceScope || guidanceDisabled
                    || !s.main || s.distanceOnly || s.clearPending || s.expired || s.resetSeen
                    || s.distanceHeld || s.mainGiveUp || !s.semantic || s.routeState != 1
                    || !sameOwner(receiver) || s.cluster == null || s.cluster.get() != service
                    || s.maneuver == null || s.maneuver.get() == null || s != routeReceipt(receiver)
                    || !laneClearAllowed(receiver) || sample == null) return false;
            Integer key = Integer.valueOf(s.component);
            RouteDistanceStamp latest = LAST_DIST.get(key);
            return latest != null && latest.scope == guidanceScope && latest.index == s.index
                    && latest.owner.get() == receiver && latest.maneuverRef != null
                    && latest.maneuverRef.get() == s.maneuver.get()
                    && sameToken(latest.token, sample.token) && !WAITING.containsKey(key)
                    && isRouteTokenValid(receiver, sample.token);
        }

        int open(Object value, Object comp, Object route, int unit, int code) throws Exception {
            Facts f = facts(value, comp, route);
            RouteDistanceStamp stamp = LAST_DIST.get(comp);
            Object message = currentDispatchMessage(value);
            Object token = captureRouteToken(value, message);
            boolean previous = f != null && output != null && same(output, f) && output.scope == guidanceScope
                    && sample != null && sameToken(sample.token, token);
            // A projected replay may reuse the running estimate. It cannot
            // start a new one or advance its last verified position time.
            boolean repeated = previous && stamp == sample && stamp.projectedKind == 2
                    && stamp.projectedMessage != null && stamp.projectedMessage.get() == message
                    && message != null && stamp.route.get() == route && stamp.verifiedMeters > 0
                    && stamp.verifiedMeters == DanpungCpStandard.guidanceMeters(route);
            if (unit != 0 && unit != 1 || f == null || f.routeState != 1 || f.type == 0
                    || !guidanceAllowed() || !repeated && !currentDistance(value, route, token, message, f, stamp)) {
                cancel();
                return -1;
            }
            int corrected = preview(value, previous, stamp.verifiedMeters, stamp.atMs, code, nowMs());
            sample = stamp;
            return corrected;
        }

        void received(Object receiver, State next) {
            try {
                if (next == null || next != current || !next.main || next.routeState != 1
                        || !next.semantic || next.shape <= 0 || next.shape == 3
                        || next.shape >= 112 && next.shape <= 114 || next.projection <= 0
                        || sample == null || sample.index != next.index || sample.scope != next.scope
                        || sample != LAST_DIST.get(Integer.valueOf(next.component))
                        || sample.maneuverRef == null || sample.maneuverRef.get() != next.maneuver.get()) {
                    cancel();
                    return;
                }
                output = next;
                sent(receiver, next.cluster.get(), sample.verifiedMeters, sample.atMs, nowMs());
            } catch (Throwable unavailable) { cancel(); }
        }

        int[] format(int meters) {
            State s = output;
            return DanpungCpStandard.stockTurn(DanpungStandard.cpStep(s.component, s.index),
                    s.shape, s.direction, s.projection, meters);
        }

        int submit(Object service, int[] a, float d, int unit, int code) {
            return DCarPlayBridge.submitTbt(service, a[0], a[3], a[1], d, 0, 0, unit, a[2], code);
        }

        @Override void hudPainted(Object service) { distanceSent(service); }

        @Override long[] phone(Object receiver, long now) {
            RouteDistanceStamp s = output == null ? null : LAST_DIST.get(Integer.valueOf(output.component));
            return s == null ? super.phone(receiver, now) : new long[]{s.verifiedMeters, s.atMs};
        }

        void passage(Object receiver, Object service, int[] done) throws Exception {
            if (!owns(receiver, service)) return;
            State s = output;
            boolean list = s.hud, distance = s.hudDistance;
            int before = retired;
            s.passedTurn = s.trip;
            clearOwnedTurnOutputs(receiver, s.component, null);
            if (before != retired) return; // another owner took over half-way: claim nothing
            done[0] = cleared(list, s.hud, s.hudFailures);
            done[1] = cleared(distance, s.hudDistance, s.hudDistFailures);
            done[2] = s.mainGiveUp ? -1 : cleared(true, s.main, s.mainFailures);
        }

        private int cleared(boolean shown, boolean still, int failures) {
            return !shown ? 0 : failures > 0 ? -1 : still ? 0 : 1;
        }
    }

    public static synchronized int tunnelDistance(Object value, Object component, Object route, int unit, int error) {
        try {
            if (DanpungTunnelDrive.enabled()) return TUNNEL.open(value, component, route, unit, error);
        } catch (Throwable ignored) { }
        TUNNEL.cancel();
        return -1;
    }

    // Called from the synchronized DiPO main formatter. No reverse lock
    // acquisition from DanpungCpStandard to DanpungCpTurn.
    static int turnMeters(int raw) { return TUNNEL.pending > 0 ? TUNNEL.pending : raw; }

    public static synchronized boolean tunnelHolding(Object value, Object receipt) {
        try {
            return receipt != null && receipt == current && receipt == TUNNEL.output
                    && TUNNEL.matches(value) && TUNNEL.holding(nowMs())
                    && TUNNEL.owns(value, current.cluster.get());
        } catch (Throwable ignored) { return false; }
    }

    public static synchronized int[] format(Object value, Object component, Object route, int projection) {
        try {
            if (current != null) current.reusedFormat = null;
            if (!DanpungCpStandard.policyReady()) return null;
            Facts facts = facts(value, component, route);
            if (projection != 0 && facts != null && facts.type == 0 && facts.routeState == 1) {
                RouteDistanceStamp stamp = LAST_DIST.get(component);
                if (stamp != null && stamp.inferredIcon == projection && facts.presence == 1
                        && stamp.inferredAngle == facts.angle) {
                    Object message = currentDispatchMessage(value);
                    if (currentDistance(value, route, captureRouteToken(value, message), message, facts, stamp)) {
                        return DanpungCpStandard.format(value, component, route, projection, true);
                    }
                }
            }
            if (projection != 0 && mayReuse(value, facts) && (current.semantic || projection == current.projection)
                    && laneClearAllowed(value)) {
                int meters = turnMeters(DanpungCpStandard.guidanceMeters(route));
                int step = DanpungStandard.cpStep(current.component, current.index);
                int[] result;
                if (current.semantic) {
                    // A nonzero OEM fallback icon can differ when this update omits
                    // its angle. Keep the proven main geometry, including its far
                    // projection; the caller independently restores the current HUD icon.
                    result = DanpungCpStandard.stockTurn(step, current.shape, current.direction, current.projection, meters);
                } else {
                    // Unproven OEM geometry is reusable only for the same icon.
                    result = DanpungStandard.gaugeHeld(step, current.shape, current.direction, current.projection,
                            current.side, meters);
                }
                // sent receives this exact array only after the actual API succeeds.
                // Identity alone must never claim that an earlier geometry was sent.
                current.reusedFormat = result;
                return result;
            }
        } catch (Throwable ignored) { }
        return DanpungCpStandard.format(value, component, route, projection);
    }

    /** Immediately after the original updateTBTInfo returns, before any later HUD/trip work. */
    public static synchronized void sent(Object value, Object component, Object route,
                                          int projection, int[] formatted) {
        if (component instanceof Integer) WAITING.remove((Integer) component);
        DanpungMainOwner.cancelCp();
        boolean sameMain=DanpungMainOwner.ownsActive(DanpungMainOwner.CP);
        if (sameMain && (!sameOwner(value) || current == null || current.resetSeen)) DanpungMainOwner.newCpSession();
        DanpungMainOwner.sent(DanpungMainOwner.CP);
        try {
            if (value == null) return;
            boolean sameOwner = sameOwner(value);
            State previous = sameOwner ? current : null;
            Object cluster = field(value, "Ak");
            if (previous != null && (previous.scope!=guidanceScope ||
                    previous.cluster != null && previous.cluster.get()!=cluster)) previous=null;
            boolean reused = previous != null && formatted != null && previous.reusedFormat == formatted;
            if (previous != null) previous.reusedFormat = null;
            State next = new State();
            next.main = true;
            next.component=component instanceof Integer?((Integer)component).intValue():-1;
            next.hud = sameMain && previous!=null && previous.hud;
            next.lane = sameMain && previous!=null && previous.lane;
            next.hudDistance = previous != null && previous.hudDistance && (sameMain || previous.distanceOnly);
            next.trip = previous != null && previous.trip;
            next.projection = reused ? previous.projection : projection;
            next.shape = reused ? previous.shape : formatted != null && formatted.length >= 4 ? formatted[0] : projection;
            next.direction = reused ? previous.direction : formatted != null && formatted.length >= 4 ? formatted[1] : 0;
            next.side = reused ? previous.side : formatted != null && formatted.length >= 4 ? formatted[3] : 0;
            next.semantic = reused && previous.semantic;
            // Keep the successful output receipt even if optional fact reflection
            // fails below. It must remain clearable, but never reusable.
            current = next;
            owner = new WeakReference<Object>(value);
            next.cluster = new WeakReference<Object>(cluster);
            Facts facts = facts(value, component, route);
            if (facts != null) {
                next.component = facts.component; next.index = facts.index; next.type = facts.type;
                next.driving = facts.driving; next.junction = facts.junction; next.routeState = facts.routeState;
                next.angle = facts.angle; next.presence = facts.presence;
                next.maneuver = new WeakReference<Object>(facts.maneuver);
                RouteDistanceStamp stamp = LAST_DIST.get(component);
                try { rememberDestination(value, route, next, facts, stamp, formatted); }
                catch (Exception unavailable) { /* preserve the existing shape and explicit arrival path */ }
                boolean inferred = facts.type == 0 && stamp != null && stamp.inferredIcon == projection && projection != 0;
                next.reusable = !inferred && DanpungCpStandard.policyReady() && projection != 0 && facts.routeState != 0
                        && (!reused || (same(previous, facts) && facts.presence == 0 && facts.angle == 0));
                int[] nativeTurn = DanpungCpStandard.nativeTurn(facts.type, facts.driving, facts.junction,
                        facts.angle, facts.presence == 1, facts.routeState);
                if (!reused && nativeTurn != null) {
                    next.semantic = true; next.shape = nativeTurn[0]; next.direction = nativeTurn[1];
                }
            }
            TUNNEL.received(value, next);
            if (formatted == null ? projection == 3 : formatted.length >= 4 && formatted[0] == 3) {
                next.routeState = storedRouteState(route);
                startArrival(value, next);
            }
        } catch (Throwable ignored) { }
        try { 
            DanpungJunction.context(value, component, route);
        } catch (Throwable ignored) { }
        try { 
            step(component, route);
        } catch (Throwable ignored) { }
    }

    private static boolean duplicate(int[] previous, int a, int b, int c, int d, int e) {
        return previous != null && previous[0] == a && previous[1] == b && previous[2] == c
                && previous[3] == d && previous[4] == e;
    }

    private static int[] stepLast;
    private static int stepGeneration;

    private static void step(Object component, Object route) {
        if (route == null || !DanpungLog.metrics()) return;
        int comp = component instanceof Integer ? DanpungStandard.clamp(((Integer) component).intValue(), -1, 65535) : -1;
        int index = -1;
        try {
            Object list = field(route, "bd");
            if (list instanceof int[] && ((int[]) list).length > 0) index = DanpungStandard.clamp(((int[]) list)[0], -1, 65535);
        } catch (Throwable ignored) { }
        // Per-write distances are already on the TBT output. Capture the source transition once.
        int count = number(route, "be", 65535), state = number(route, "aR", 255);
        int exact = DanpungCpStandard.exactMeters(route);
        int meters = DanpungStandard.clamp(exact >= 0 ? exact : DanpungCpStandard.guidanceMeters(route), -1, 99999999);
        int source = exact >= 0 ? 1 : meters >= 0 ? 2 : 0;
        int generation = DanpungLog.generation();
        if (generation == stepGeneration && duplicate(stepLast, comp, index, count, state, source)) return;
        stepGeneration = generation;
        stepLast = new int[]{comp, index, count, state, source};
        int rem = number(route, "aX", 99999999);
        DanpungCpInput.emit(14, " comp=" + comp + " index=" + index + " count=" + count + " state=" + state
                + " rem=" + rem + " m=" + meters + " derived=" + (source == 2 ? 1 : 0));
    }

    /** An int field of a DiPO object for a log line: -1 when it is missing, no int or negative; capped at maximum. */
    private static int number(Object object, String name, int maximum) {
        try {
            int value = integer(object, name);
            return value < 0 ? -1 : value > maximum ? maximum : value;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Immediately after the original updateTBTSubInfo returns successfully. */
    public static synchronized void tripSent(Object value) {
        try {
            if (value == null) return;
            if (!sameOwner(value) || current == null) {
                current = new State(); owner = new WeakReference<Object>(value);
            }
            if (current.cluster == null) {
                Object cluster = field(value, "Ak");
                if (cluster != null) current.cluster = new WeakReference<Object>(cluster);
            }
            current.trip = true;
        } catch (Throwable ignored) { }
    }

    /** nT clears source/session data before its caller blanks output; retain output receipts until blank. */
    public static synchronized void reset(Object value) {
        if (TUNNEL.matches(value)) TUNNEL.cancel();
        clearWaitingOwner(value);
        try { 
            DanpungJunction.reset(value);
        } catch (Throwable ignored) { }
        stepLast = null; 
        decisionLast = null;
        try {
            if (sameOwner(value)) DanpungStandard.releaseHold(); 
            if (sameOwner(value) && current != null) {
                DanpungMainOwner.cancelCp();
                current.destination = null;
                current.lane=false;current.hud=false;current.hudDistance=false;
                current.resetSeen = true;
                current.reusable = false;
                current.reusedFormat = null;
            }
        }
        catch (Throwable ignored) { }
    }

    /** Opaque handle to the most recent successful OEM main write. */
    public static synchronized Object routeReceipt(Object value) {
        try {
            return sameOwner(value) && current != null && !current.resetSeen
                    && current.scope==guidanceScope && !guidanceDisabled
                    && current.cluster != null && current.cluster.get() != null
                    && current.cluster.get() == field(value, "Ak")
                    && (current.distanceOnly
                        ? current.hudDistance && DanpungMainOwner.ownsClear(DanpungMainOwner.CP)
                        : ((current.main && !current.mainGiveUp) || current.hud || current.hudDistance
                                || current.passedTurn && !current.expired && !current.mainGiveUp)
                            && current.projection != 0 && DanpungMainOwner.ownsActive(DanpungMainOwner.CP))
                    ? current : null;
        } catch (Throwable ignored) { return null; }
    }

    public static synchronized int routeSignal(Object value,Object message) {
        int component=routeReceipt(value)==null?-1:current.component;
        return DanpungCpRoute.routeSignal(message, component, hasActiveRoute(value, component));
    }

    public static synchronized boolean isLaneOnlyRouteSignal(Object value, Object message) {
        if (value == null || message == null) return false;
        int component = routeReceipt(value) == null ? -1 : current.component;
        if (!DanpungCpRoute.isLaneOnlyUpdate(message, component, true)) return false;
        try {
            Object routes = field(value, "Al");
            if (!(routes instanceof Map)) return false;
            Map<?, ?> al = (Map<?, ?>) routes;
            if (al.isEmpty()) return false;
            int[] ids = DanpungCpRoute.itemInts(message, 0);
            if (ids != null && ids.length > 0) {
                for (int id : ids) {
                    if ((component >= 0 && id != component) || !activeRoute(al.get(Integer.valueOf(id)))) return false;
                }
                return true;
            }
            for (Map.Entry<?, ?> entry : al.entrySet()) {
                Object key = entry.getKey();
                if (!(key instanceof Integer) || ((Integer) key).intValue() < 0 || !activeRoute(entry.getValue())) return false;
            }
            return component < 0 || al.containsKey(Integer.valueOf(component));
        } catch (Exception unavailable) { return false; }
    }

    private static int storedRouteState(Object route) {
        return safeIntField(route, "aR", 0);
    }

    private static boolean activeRoute(Object route) {
        int state = storedRouteState(route);
        return state >= 1 && state <= 3;
    }

    private static boolean hasActiveRoute(Object value, int component) {
        try {
            Object al = field(value, "Al");
            if (al instanceof Map) {
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) al).entrySet()) {
                    if (!(entry.getKey() instanceof Integer)) continue;
                    int id = ((Integer) entry.getKey()).intValue();
                    if (id < 0 || (component >= 0 && id != component)) continue;
                    if (activeRoute(entry.getValue())) return true;
                }
            }
        } catch (Exception unavailable) { }
        return false;
    }

    /** A same-turn distance or an active reply during its bounded hold confirms the route watchdog. */
    public static synchronized boolean routeKeepalive(Object value, Object message) {
        if (message == null || routeReceipt(value) == null || current == null || !current.main
                || current.clearPending || current.mainGiveUp) return false;
        Integer compKey = Integer.valueOf(current.component);
        if (WAITING.containsKey(compKey)) return false;
        int u10 = DanpungCpRoute.uniqueItemInt(message, 10, 99999999);
        boolean heldReply = u10 == -1;
        if (u10 < -1 || (heldReply && (!current.distanceHeld || !holdWithinLimit(current, nowMs())))) {
            return false;
        }
        int[] list = DanpungCpRoute.itemInts(message, 13);
        if (list != null && list.length > 0) {
            if (list[0] != current.index) return false;
        } else {
            RouteDistanceStamp stamp = LAST_DIST.get(compKey);
            if (stamp != null && stamp.index != current.index) return false;
            try {
                Object alObj = field(value, "Al");
                if (alObj instanceof Map) {
                    Map<?, ?> al = (Map<?, ?>) alObj;
                    if (!al.isEmpty()) {
                        Object route = al.get(compKey);
                        if (route == null) return false;
                        Object bdObj = field(route, "bd");
                        if (!(bdObj instanceof int[]) || ((int[]) bdObj).length == 0
                                || ((int[]) bdObj)[0] != current.index) {
                            return false;
                        }
                    } else if (heldReply) return false;
                } else if (heldReply) return false;
            } catch (Throwable ignored) {
                return false;
            }
        }
        try {
            if (heldReply) {
                int state = DanpungCpRoute.uniqueItemInt(message, 1, 3);
                if (state == -1) {
                    Object route = ((Map<?, ?>) routeTable(value)).get(compKey);
                    if (storedRouteState(route) != 1
                            || DanpungCpRoute.uniqueItemInt(message, 7, 99999999) < 0) return false;
                } else if (state != 1) return false;
            }
            Object amObj = field(value, "Am");
            if (amObj instanceof Map) {
                Object compAmObj = ((Map<?, ?>) amObj).get(compKey);
                if (compAmObj instanceof Map) {
                    Object liveManeuver = ((Map<?, ?>) compAmObj).get(Integer.valueOf(current.index));
                    if (liveManeuver != null) {
                        return current.maneuver != null && current.maneuver.get() == liveManeuver
                                && safeIntField(liveManeuver, "DM", -1) == current.type;
                    }
                }
            }
        } catch (Throwable ignored) {
            return false;
        }
        return !heldReply;
    }

    /** Post-call only. The resend cache is filled before the OEM Binder call
     * and cannot authorize cleanup after an exception or cluster replacement. */
    public static synchronized void extraSent(Object cluster,byte[] frame) {
        State s=current;
        if(s==null || s.resetSeen || !s.main || s.cluster==null || s.cluster.get()!=cluster ||
                frame==null || frame.length==0)return;
        int code=frame[0]&255;
        if(code==0xf2)s.hud=frame.length>2;
        if(code==0xf1)s.lane=DanpungLane.lanes(frame)>0;
    }
    public static synchronized void distanceSent(Object cluster) {
        State s=current;
        if(s!=null && !s.resetSeen && (s.main || s.distanceOnly) && s.cluster!=null && s.cluster.get()==cluster)s.hudDistance=true;
    }
    private static boolean mayExpire(Object v,State s,java.util.concurrent.Callable<Boolean> guard)throws Exception {
        return s==routeReceipt(v) && guard.call().booleanValue() && laneClearAllowed(v);
    }
    private static void resetHudCache(Object v) throws Exception {
        Class<?> c=v.getClass();
        Field type=c.getDeclaredField("mHudType"),next=c.getDeclaredField("mHudNext"),road=c.getDeclaredField("mHudRoad");
        type.setAccessible(true);next.setAccessible(true);road.setAccessible(true);
        type.setInt(v,-1);next.setInt(v,0);road.set(v,null);
    }

    /** Called on the OEM route handler. A failed Binder write retains its receipt. */
    public static synchronized boolean expireRoute(Object value, Object receipt,
                                                    java.util.concurrent.Callable<Boolean> guard) {
        try {
            if (receipt == null || guard == null || receipt != routeReceipt(value) ||
                    !guard.call().booleanValue() || !laneClearAllowed(value)) return true;
            WAITING.clear();
            LAST_DIST.clear();
            APPROVED_INDEX.clear();
            stepLast = decisionLast = null;
            DanpungCpStandard.clearOwnerProgress(value);
            State s = current;
            Object cluster = s.cluster.get();
            DanpungResend.session(DanpungGuide.CP);
            // In distance-only mode the HUD distance is the final proof of
            // ownership. Retire acknowledged lanes before dropping that proof.
            if (s.distanceOnly && s.lane) {
                if (!mayExpire(value, s, guard)) return true;
                byte[] neutral = new byte[81];
                neutral[0] = (byte)241;
                cluster.getClass().getMethod("updateLaneInfo", byte[].class).invoke(cluster, (Object) neutral);
                s.lane = false;
                if (!mayExpire(value, s, guard)) return true;
                DanpungLane.cpClear(cluster, neutral);
            }
            if (s.hudDistance) {
                if(!mayExpire(value,s,guard))return true;
                cluster.getClass().getMethod("updateTBTSubInfo2C",Integer.TYPE,Integer.TYPE,Integer.TYPE,
                        Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE)
                        .invoke(cluster,0,0,0,0,0,0,0,0,0);
                s.hudDistance=false;
                if (s.distanceOnly) {
                    s.distanceOnly=false;
                    s.expired=true;
                    return true;
                }
            }
            if(s.lane) {
                if(!mayExpire(value,s,guard))return true;
                byte[] neutral=new byte[81];neutral[0]=(byte)241;
                cluster.getClass().getMethod("updateLaneInfo",byte[].class).invoke(cluster,(Object)neutral);
                s.lane=false;
            }
            if(s.hud) {
                if(!mayExpire(value,s,guard))return true;
                resetHudCache(value);
                cluster.getClass().getMethod("updateTPTurnListNew",byte[].class)
                        .invoke(cluster,(Object)new byte[]{(byte)242,0});
                s.hud=false;
            }
            if(!mayExpire(value,s,guard))return true;
            if (s.trip) {
                cluster.getClass().getMethod("updateTBTSubInfo", Float.TYPE, Integer.TYPE, Integer.TYPE,
                        Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Float.TYPE,
                        Integer.TYPE, Integer.TYPE).invoke(cluster, 0f,-1,0,0,0,0,0,0f,-1,0);
                s.trip = false;
            }
            if(!mayExpire(value,s,guard))return true;
            if (s.main) {
                int status = DCarPlayBridge.clearTbt(cluster);
                if (status < 0) {
                    s.main = false;
                    s.mainGiveUp = true;
                    s.reusable = false;
                    return true;
                }
                if (status > 0) {
                    Method call = DanpungStandard.localClearTarget(cluster);
                    if (!mayExpire(value, s, guard)) return true;
                    DanpungStandard.clearLocally(call, cluster);
                }
                if(!mayExpire(value,s,guard))return true;
                s.main = false;
                if (s.destination != null) s.destination.cleared = true;
            }
            s.reusable = false; s.expired=true;
            if (!s.mainGiveUp) mainCleared(s);
            DanpungJunction.blank(value);
            DanpungGuide.cpDistanceInvalidate(cluster);
            DanpungLane.cpClear(cluster,null);
            DanpungStandard.releaseHold();
            DanpungStandard.tbtCp(0, 0, 0f, 0f, -1, 0, 0, 0, -1);
            return true;
        } catch (Throwable failed) { return false; }
    }

    /**
     * Runs before the complete existing sendHudBlank body. False protects a newer
     * main owner even when that owner has no phone lanes. Existing lane vetoes
     * remain an additional check. A never-emitted main/trip is never cleared here.
     */
    public static synchronized boolean release(Object value) {
        clearWaitingOwner(value);
        if (sameOwner(value) && current != null && current.destination != null
                && current.destination.receipt != null && !current.main && !current.trip) return false;
        if(sameOwner(value) && current!=null && current.expired && !current.main && !current.trip
                && !current.hud && !current.hudDistance && !current.lane)return false;
        try { 
            DanpungJunction.blank(value);
        } catch (Throwable ignored) { }
        try { 
            DanpungResend.blank(DanpungGuide.CP);
        } catch (Throwable ignored) { }
        try {
            if (current != null && owner != null && owner.get() != null && !sameOwner(value)) return false;
            boolean mainOk = DanpungMainOwner.canClear(DanpungMainOwner.CP);
            boolean laneOk = laneClearAllowed(value);
            if (!mainOk || !laneOk) {
                retire(value);
                return false;
            }
            if (sameOwner(value) && current != null) {
                current.reusable = false;
                // This precedes the OEM sendHudBlank body which clears F1,
                // F2 and the HUD distance itself. The main and trip must still
                // have both been successfully cleared by this point.
                Destination d = current.destination;
                if (d != null) d.blanking = true;
                current.passedTurn = false;
                try { clearSlots(value, nowMs()); }
                finally { if (d != null) d.blanking = false; }
            }
            DanpungStandard.releaseHold(); 
            return true;
        } catch (Throwable ignored) { return true; }
    }

    private static int retired; // outputs given up without a clear, for the tunnelhud record only

    private static void retire(Object value) {
        retired++;
        if (TUNNEL.matches(value)) TUNNEL.cancel();
        if (sameOwner(value) && current != null) {
            current.reusable = false;
            current.reusedFormat = null;
            current.clearPending = false;
            current.main = false;
            current.trip = false;
            current.hud = false;
            current.hudDistance = false;
            current.lane = false;
        }
    }

    private static boolean laneClearAllowed(Object value) {
        try { return DanpungLane.cpCanClear(field(value, "Ak")); }
        catch (Throwable ignored) { return true; }
    }

    private static Object verifiedOwnedCluster(Object value) {
        if (!sameOwner(value) || current == null || current.cluster == null) return null;
        Object expected = current.cluster.get();
        if (expected == null) {
            retire(value);
            return null;
        }
        Object actual;
        try {
            actual = field(value, "Ak");
        } catch (Throwable ignored) {
            retire(value);
            return null;
        }
        if (actual != expected) {
            retire(value);
            return null;
        }
        boolean mainOk = DanpungMainOwner.canClear(DanpungMainOwner.CP);
        boolean laneOk = laneClearAllowed(value);
        if (!mainOk || !laneOk) {
            retire(value);
            return null;
        }
        if (!retryGuardAllows()) return null;
        return expected;
    }

    private static boolean alreadyClearedForMsg(State s, Object activeMsg) {
        if (s == null || activeMsg == null) return false;
        if (s.lastClearMsg != null && s.lastClearMsg.get() == activeMsg) return true;
        s.lastClearMsg = new WeakReference<Object>(activeMsg);
        return false;
    }

    private static boolean retryDue(long now, long lastFailure) {
        return lastFailure == Long.MIN_VALUE || now < lastFailure || now - lastFailure >= State.CLEAR_RETRY_MIN_MS;
    }

    private static void blankTurnCache() {
        DanpungResend.blank(DanpungGuide.CP);
        DanpungStandard.hudTurnCp(new byte[]{(byte) 242, 0});
    }

    private static java.util.concurrent.Callable<Boolean> activeRetryGuard;

    private static boolean retryGuardAllows() {
        if (activeRetryGuard == null) return true;
        try {
            return Boolean.TRUE.equals(activeRetryGuard.call());
        } catch (Throwable unavailable) {
            return false;
        }
    }

    public static synchronized void retryPendingClear(Object value) {
        retryPendingClear(value, null);
    }

    public static synchronized void retryPendingClear(Object value, java.util.concurrent.Callable<Boolean> liveGuard) {
        if (!sameOwner(value) || current == null || current.scope != guidanceScope || !current.clearPending) return;
        java.util.concurrent.Callable<Boolean> previous = activeRetryGuard;
        activeRetryGuard = liveGuard;
        try {
            clearOwnedTurnOutputs(value, current.component, null);
        } finally {
            activeRetryGuard = previous;
        }
    }

    private static Object clusterOf(Object value) {
        try {
            return value == null ? null : field(value, "Ak");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void clearOwnedTurnOutputs(Object value, int comp, Object activeMsg) {
        if (!sameOwner(value) || current == null || current.scope != guidanceScope) return;
        if (!current.main && !current.trip && !current.hud && !current.hudDistance) return;
        if (comp >= 0 && current.component >= 0 && current.component != comp) return;
        if (alreadyClearedForMsg(current, activeMsg)) return;
        if (!retryGuardAllows()) return;
        if (activeMsg != null) current.passedTurn = false;
        if (TUNNEL.matches(value)) TUNNEL.cancel();
        State clearing = current;
        current.reusable = false;
        current.reusedFormat = null;
        Object ownedCluster = verifiedOwnedCluster(value);
        if (ownedCluster == null) return;
        current.clearPending = true;
        long now = nowMs();
        blankTurnCache();
        DanpungGuide.cpDistanceInvalidate(ownedCluster);
        try {
            DanpungJunction.blank(value);
        } catch (Throwable ignored) { }
        if (current.hudDistance && retryDue(now, current.lastHudDistFailMs)) {
            Object cluster = verifiedOwnedCluster(value);
            if (cluster == null) return;
            try {
                Method call = cluster.getClass().getMethod("updateTBTSubInfo2C",
                        Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
                        Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE);
                if (!DanpungMainOwner.canClear(DanpungMainOwner.CP) || !laneClearAllowed(value)) {
                    retire(value);
                    return;
                }
                if (!retryGuardAllows()) return;
                call.invoke(cluster, Integer.valueOf(0), Integer.valueOf(0), Integer.valueOf(0),
                                Integer.valueOf(0), Integer.valueOf(0), Integer.valueOf(0),
                                Integer.valueOf(0), Integer.valueOf(0), Integer.valueOf(0));
                if (current != clearing || !retryGuardAllows()) return;
                current.hudDistance = false;
                current.lastHudDistFailMs = Long.MIN_VALUE;
            } catch (Throwable ignored) {
                current.lastHudDistFailMs = now;
                if (++current.hudDistFailures >= 8) current.hudDistance = false;
            }
        }
        if (current.hud && retryDue(now, current.lastHudFailMs)) {
            Object cluster = verifiedOwnedCluster(value);
            if (cluster == null) return;
            try {
                resetHudCache(value);
                Method call = cluster.getClass().getMethod("updateTPTurnListNew", byte[].class);
                if (!DanpungMainOwner.canClear(DanpungMainOwner.CP) || !laneClearAllowed(value)) {
                    retire(value);
                    return;
                }
                if (!retryGuardAllows()) return;
                call.invoke(cluster, (Object) new byte[]{(byte) 242, 0});
                if (current != clearing || !retryGuardAllows()) return;
                current.hud = false;
                current.lastHudFailMs = Long.MIN_VALUE;
                blankTurnCache();
            } catch (Throwable ignored) {
                current.lastHudFailMs = now;
                if (++current.hudFailures >= 8) current.hud = false;
            }
        }
        clearSlots(value, now);
        if (current != clearing || !retryGuardAllows()) return;
        if (current.clearPending && (current.main || current.trip && !current.passedTurn
                || current.hud || current.hudDistance)) {
            try {
                Class.forName("com.ev6.cpwl.DanpungProjectionOwner").getMethod("scheduleClearRetry", Object.class, Long.TYPE)
                        .invoke(null, value, Long.valueOf(State.CLEAR_RETRY_MIN_MS));
            } catch (Exception unavailable) { }
        } else {
            current.clearPending = false;
        }
    }

    private static void clearSlots(Object value, long now) {
        if (!sameOwner(value) || current == null) return;
        current.reusedFormat = null;
        DanpungGuide.cpDistanceInvalidate(clusterOf(value));
        State clearing = current;
        if (current.main && retryDue(now, current.lastMainFailMs)) {
            Object cluster = verifiedOwnedCluster(value);
            if (cluster == null) return;
            try {
                if (!DanpungMainOwner.canClear(DanpungMainOwner.CP) || !laneClearAllowed(value)) {
                    retire(value);
                    return;
                }
                if (!retryGuardAllows()) return;
                int status = DCarPlayBridge.clearTbt(cluster);
                if (status > 0) {
                    Method call = DanpungStandard.localClearTarget(cluster);
                    if (current != clearing || !retryGuardAllows()) return;
                    if (!DanpungMainOwner.canClear(DanpungMainOwner.CP) || !laneClearAllowed(value)) {
                        retire(value);
                        return;
                    }
                    DanpungStandard.clearLocally(call, cluster);
                }
                if (status < 0) {
                    // A timed-out clear may already have run. Do not put it on the local retry path.
                    clearing.main = false;
                    clearing.mainGiveUp = true;
                }
                if (current != clearing || !retryGuardAllows()) return;
                if (!DanpungMainOwner.canClear(DanpungMainOwner.CP)) {
                    retire(value);
                    return;
                }
                if (status >= 0) {
                    DanpungStandard.tbtCp(0, 0, 0f, 0f, -1, 0, 0, 0, -1);
                    DanpungStandard.releaseHold();
                    current.main = false;
                    if (current.destination != null) current.destination.cleared = true;
                    current.lastMainFailMs = Long.MIN_VALUE;
                }
            } catch (Throwable ignored) {
                DanpungCpInput.stop(7, 2);
                current.lastMainFailMs = now;
                if (++current.mainFailures >= 8) {
                    current.main = false;
                    current.mainGiveUp = true;
                }
            }
        }
        if (current.trip && !current.passedTurn && retryDue(now, current.lastTripFailMs)) {
            Object cluster = verifiedOwnedCluster(value);
            if (cluster == null) return;
            try {
                Method call = cluster.getClass().getMethod("updateTBTSubInfo", Float.TYPE, Integer.TYPE,
                        Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
                        Float.TYPE, Integer.TYPE, Integer.TYPE);
                if (!DanpungMainOwner.canClear(DanpungMainOwner.CP) || !laneClearAllowed(value)) {
                    retire(value);
                    return;
                }
                if (!retryGuardAllows()) return;
                call.invoke(cluster, Float.valueOf(0), Integer.valueOf(-1), Integer.valueOf(0), Integer.valueOf(0),
                        Integer.valueOf(0), Integer.valueOf(0), Integer.valueOf(0), Float.valueOf(0),
                        Integer.valueOf(-1), Integer.valueOf(0));
                if (current != clearing || !retryGuardAllows()) return;
                current.trip = false;
                current.lastTripFailMs = Long.MIN_VALUE;
            } catch (Throwable ignored) {
                DanpungCpInput.stop(7, 2);
                current.lastTripFailMs = now;
                if (++current.tripFailures >= 8) current.trip = false;
            }
        }
        if (current.distanceOnly) {
            if (!current.hudDistance) current.distanceOnly = false;
            return;
        }
        if (!current.main && !current.mainGiveUp && !current.trip
                && (!current.hud && !current.hudDistance || current.destination != null && current.destination.blanking)
                && retryGuardAllows() && DanpungMainOwner.canClear(DanpungMainOwner.CP)) {
            mainCleared(clearing);
        }
    }

    private static Facts facts(Object value, Object component, Object route) throws Exception {
        if (value == null || !(component instanceof Integer) || route == null) return null;
        int componentId = ((Integer) component).intValue();
        if (componentId < 0) return null;
        Object all = field(value, "Am");
        if (!(all instanceof Map)) return null;
        Object maneuvers = ((Map<?, ?>) all).get(component);
        if (!(maneuvers instanceof Map)) return null;
        Object listObject = field(route, "bd");
        if (!(listObject instanceof int[])) return null;
        int[] list = (int[]) listObject;
        if (list.length == 0 || list[0] < 0) return null;
        Object maneuver = ((Map<?, ?>) maneuvers).get(Integer.valueOf(list[0]));
        if (maneuver == null) return null;
        Facts facts = new Facts();
        facts.component = componentId; facts.index = list[0]; facts.maneuver = maneuver;
        facts.lastStep = list.length == 1;
        facts.type = integer(maneuver, "DM"); facts.driving = integer(maneuver, "DR");
        facts.junction = integer(maneuver, "DS"); facts.angle = integer(maneuver, "DU");
        facts.routeState = integer(route, "aR");
        facts.presence = DanpungCpStandard.anglePresence(maneuver);
        return facts.presence < 0 ? null : facts;
    }

    private static Object field(Object object, String name) throws Exception {
        if (object == null) throw new IllegalArgumentException("missing object");
        return DanpungCpStandard.field(object, name);
    }

    private static int integer(Object object, String name) throws Exception {
        if (object == null) throw new IllegalArgumentException("missing object");
        return DanpungCpStandard.integer(object, name);
    }

    private static String safeStringField(Object object, String name) {
        try {
            Object value = field(object, name);
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int safeIntField(Object object, String name, int fallback) {
        try {
            return integer(object, name);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    static synchronized boolean renewal(int[] key) {
        State s = current;
        if (s == null || !s.main || s.distanceHeld || owner == null || owner.get() == null) return false;
        boolean known = s.maneuver != null;
        if (known && s.routeState == 0) return false;
        key[0] = known ? 1 : 0;
        key[1] = known ? s.component : 0;
        key[2] = known ? s.index : 0;
        key[3] = known ? s.type : 0;
        key[4] = 0;
        return true;
    }

    /** After u.c(msg) on 0x5201: track active components waiting for their first 0x5202 maneuver detail. */
    public static void routeUpdated(Object u, Object msg) {
        boolean needRefresh = false;
        try {
            if (u == null) {
                synchronized (DanpungCpTurn.class) {
                    WAITING.clear();
                    LAST_DIST.clear();
                    APPROVED_INDEX.clear();
                    DanpungCpStandard.clearAllProgress();
                }
                return;
            }
            Object token = captureRouteToken(u, msg);
            if (isCurrentDispatchLaneOnly() || LANE_ONLY_TOKEN.equals(token)) return;
            boolean rejected = Boolean.FALSE.equals(token);
            if (token != null && !rejected) {
                synchronized (DanpungCpTurn.class) {
                    // A reroute or failed replacement may produce no new TBT
                    // write. Never carry a destination through such an update.
                    if (sameOwner(u) && current != null && current.destination != null
                            && current.destination.message.get() != msg) {
                        current.destination = null;
                        DanpungMainOwner.cancelCp();
                    }
                }
            }
            if (token == null) {
                synchronized (DanpungCpTurn.class) { clearWaitingOwner(u); }
                return;
            }
            synchronized (DanpungCpTurn.class) {
                if (!guidanceAllowed() || !DanpungCpStandard.policyReady()) {
                    WAITING.clear();
                    LAST_DIST.clear();
                    APPROVED_INDEX.clear();
                    DanpungCpStandard.clearProgressAndLegs();
                    return;
                }
                Object alObj = routeTable(u);
                if (!(alObj instanceof Map)) return;
                Map<?, ?> al = (Map<?, ?>) alObj;
                Object amObj = null;
                try { amObj = field(u, "Am"); } catch (Throwable ignored) { }
                Map<?, ?> am = (amObj instanceof Map) ? (Map<?, ?>) amObj : null;

                int[] ids = DanpungCpRoute.itemInts(msg, 0);
                List<Integer> targets = new ArrayList<Integer>();
                if (ids != null && ids.length > 0) {
                    for (int i = 0; i < ids.length; i++) {
                        int id = ids[i];
                        if (id >= 0 && id <= 65535) targets.add(Integer.valueOf(id));
                    }
                } else {
                    for (Object k : al.keySet()) {
                        if (k instanceof Integer && ((Integer) k).intValue() >= 0) {
                            targets.add((Integer) k);
                        }
                    }
                }

                int[] msgList = DanpungCpRoute.itemInts(msg, 13);
                long now = nowMs();
                for (int i = 0; i < targets.size(); i++) {
                    Integer compId = targets.get(i);
                    Object route = al.get(compId);
                    if (route == null) {
                        if (!rejected) {
                            WAITING.remove(compId);
                            LAST_DIST.remove(compId);
                            APPROVED_INDEX.remove(compId);
                        }
                        continue;
                    }
                    if (rejected) {
                        restoreOrMarkUnapprovedBd(u, compId, route, msg);
                        continue;
                    }
                    DanpungCpStandard.clearTurnHandoff(route);
                    int routeState;
                    Object bdObj;
                    try {
                        routeState = integer(route, "aR");
                        bdObj = field(route, "bd");
                    } catch (Throwable ignored) {
                        WAITING.remove(compId);
                        LAST_DIST.remove(compId);
                        continue;
                    }
                    if (sameArrival(u, compId.intValue(), token)) {
                        if (routeState == 2 && DanpungCpStandard.explicitArrival()) continue;
                        // A replacement may start before the first new main is written.
                        current.arrivalTicket = null;
                        current.wiredArrival = null;
                    }
                    if (routeState == 0 || !(bdObj instanceof int[])) {
                        WAITING.remove(compId);
                        LAST_DIST.remove(compId);
                        if (routeState == 0) {
                            APPROVED_INDEX.remove(compId);
                            DanpungCpStandard.clearRouteProgress(route);
                        }
                        continue;
                    }
                    int[] bd = (int[]) bdObj;
                    if (bd.length == 0 || bd[0] < 0 || bd[0] > 65535) {
                        WAITING.remove(compId);
                        LAST_DIST.remove(compId);
                        continue;
                    }
                    int targetIndex = bd[0];
                    boolean explicitList = msgList != null && msgList.length > 0 && msgList[0] == targetIndex;
                    if (!approveIndex(u, compId, route, targetIndex, explicitList)) {
                        WAITING.remove(compId);
                        LAST_DIST.remove(compId);
                        DanpungCpStandard.clearExactDistance(route);
                        ApprovedIndex ai = APPROVED_INDEX.get(compId);
                        if (!ai.refreshSent && token != NO_OWNER_CLASS) needRefresh = true;
                        ai.refreshSent = true;
                        continue;
                    }
                    DanpungCpStandard.bindRouteContext(u, route, guidanceScope, token, explicitList, targetIndex);
                    Object group = am == null ? null : am.get(compId);
                    Object maneuver = group instanceof Map ? ((Map<?, ?>) group).get(Integer.valueOf(targetIndex)) : null;
                    boolean hasManeuver = isManeuverApprovedForToken(maneuver, token);
                    int kind = distanceKind(u, compId, route, token, targetIndex, msg, explicitList, false,
                            hasManeuver ? maneuver : null, hasManeuver);
                    DanpungCpStandard.clearTurnHandoff(route);
                    if (kind == KIND_OLD_LIST) continue;
                    if (sameOwner(u) && current != null && current.scope == guidanceScope
                            && current.component == compId.intValue() && current.index != targetIndex) {
                        clearOwnedTurnOutputs(u, compId.intValue(), msg);
                    }
                    if (kind == KIND_WAIT_DISTANCE) {
                        WAITING.remove(compId);
                        continue;
                    }
                    RouteDistanceStamp stamp = LAST_DIST.get(compId);
                    if (kind == KIND_HOLD) {
                        // Never blank a held turn here; at most ask the phone once for a fresh distance.
                        WAITING.remove(compId);
                        DanpungGuide.cpDistanceInvalidate(clusterOf(u));
                        if (!stamp.refreshSent && token != NO_OWNER_CLASS) needRefresh = true;
                        stamp.refreshSent = true;
                    } else if (kind == 0) {
                        WAITING.remove(compId);
                        if (!stamp.refreshSent && token != NO_OWNER_CLASS) needRefresh = true;
                        stamp.refreshSent = true;
                        clearOwnedTurnOutputs(u, compId.intValue(), msg);
                    } else if (hasManeuver) {
                        WAITING.remove(compId);
                    } else {
                        PendingManeuver existing = WAITING.get(compId);
                        boolean samePending = existing != null && existing.owner.get() == u
                                && existing.scope == guidanceScope && existing.route.get() == route
                                && sameToken(existing.routeToken, token) && existing.index == targetIndex
                                && existing.dist == stamp.verifiedMeters;
                        if (!samePending) {
                            WAITING.put(compId, new PendingManeuver(u, guidanceScope, route, token,
                                    targetIndex, stamp.verifiedMeters, stamp.atMs));
                        } else {
                            if (kind != 2) existing.latestAtMs = stamp.atMs;
                            if (isPendingExpired(now, existing.firstAtMs) && !existing.refreshSent) {
                                existing.refreshSent = true;
                                if (token != NO_OWNER_CLASS) needRefresh = true;
                            }
                        }
                    }
                }
            }
            if (needRefresh) requestRouteRefresh(u);
        } catch (Throwable ignored) {
        } finally {
            clearRouteMessageToken(u, msg);
        }
    }

    private static void guardRejectedDetail(Object group, int index) {
        if (group instanceof Map) {
            Object detail = ((Map<?, ?>) group).get(Integer.valueOf(index));
            bindJunction(detail, null);
            DanpungCpStandard.guardRejectedManeuver(detail);
        }
    }

    /** Before u.d(msg) on 0x5202: pre-seed Am[compId] when item 0 is omitted and a waiting route expects idx[0]. */
    @SuppressWarnings("unchecked")
    public static synchronized void beforeManeuver(Object u, Object msg) {
        try {
            if (u != null) clearRouteMessageToken(u, null);
            if (u == null) return;
            boolean approved = isManeuverApproved(u, msg);
            if (approved && (!guidanceAllowed() || WAITING.isEmpty())) return;
            int[] idx = DanpungCpRoute.itemInts(msg, 1);
            if (idx == null || idx.length == 0 || idx[0] < 0 || idx[0] > 65535) return;
            int msgIndex = idx[0];
            int[] ids = DanpungCpRoute.itemInts(msg, 0);
            if (!approved) {
                Object all = field(u, "Am");
                if (!(all instanceof Map)) return;
                Map<?, ?> groups = (Map<?, ?>) all;
                if (ids != null && ids.length > 0) {
                    for (int id : ids) guardRejectedDetail(groups.get(Integer.valueOf(id)), msgIndex);
                } else {
                    for (Object group : groups.values()) guardRejectedDetail(group, msgIndex);
                }
                return;
            }
            if (ids != null && ids.length > 0) return;

            Object amObj = field(u, "Am");
            if (!(amObj instanceof Map)) return;
            Map<Object, Object> am = (Map<Object, Object>) amObj;
            long now = nowMs();
            for (Map.Entry<Integer, PendingManeuver> entry : WAITING.entrySet()) {
                Integer compId = entry.getKey();
                PendingManeuver p = entry.getValue();
                if (p != null && p.owner.get() == u && p.scope == guidanceScope
                        && p.index == msgIndex && !isPendingExpired(now, p.latestAtMs)
                        && am.get(compId) == null) {
                    am.put(compId, new LinkedHashMap<Object, Object>());
                }
            }
        } catch (Throwable ignored) { }
    }

    /** After u.d(msg) on 0x5202: release lock before invoking u.a(compId, route) for one-shot waiting matches. */
    public static void afterManeuver(Object u, Object msg) {
        List<Object[]> ready = null;
        boolean needRefresh = false;
        try {
            if (u == null || !isManeuverApproved(u, msg)) return;
            int[] idx = DanpungCpRoute.itemInts(msg, 1);
            if (idx == null || idx.length == 0 || idx[0] < 0 || idx[0] > 65535) return;
            int msgIndex = idx[0];
            int[] ids = DanpungCpRoute.itemInts(msg, 0);

            synchronized (DanpungCpTurn.class) {
                if (!guidanceAllowed()) return;
                Object alObj = field(u, "Al");
                Object amObj = field(u, "Am");
                if (!(alObj instanceof Map) || !(amObj instanceof Map)) return;
                Map<?, ?> al = (Map<?, ?>) alObj;
                Map<?, ?> am = (Map<?, ?>) amObj;

                List<Integer> candidates = new ArrayList<Integer>();
                if (ids != null && ids.length > 0) {
                    for (int i = 0; i < ids.length; i++) {
                        int id = ids[i];
                        if (id >= 0 && id <= 65535) candidates.add(Integer.valueOf(id));
                    }
                } else {
                    for (Object key : am.keySet()) {
                        if (key instanceof Integer) candidates.add((Integer) key);
                    }
                }

                String[] instruction = new String[1];
                int items = DanpungCpRoute.maneuverItems(msg, instruction);
                // 0 is an absent field. The low 17 bits carry item 12 plus one.
                int linked = items < 0 ? -1 : (items & 0x1ffff) - 1;
                Junction name = junction((items >> 17) - 1, instruction[0]);
                Object stamp = captureManeuverDispatchStamp();
                long now = nowMs();
                for (int i = 0; i < candidates.size(); i++) {
                    Integer compId = candidates.get(i);
                    Object group = am.get(compId);
                    Object parsed = group instanceof Map ? ((Map<?, ?>) group).get(Integer.valueOf(msgIndex)) : null;
                    bindJunction(parsed, name);
                    noteLaneLink(parsed, linked);
                    if (stamp != null) DanpungCpStandard.recordManeuverStamp(parsed, stamp);
                    PendingManeuver p = WAITING.get(compId);
                    if (p == null || p.owner.get() != u) continue;
                    if (p.scope != guidanceScope || guidanceDisabled) {
                        WAITING.remove(compId);
                        continue;
                    }
                    // Non-matching maneuver index must never consume or delete the active waiting entry.
                    if (p.index != msgIndex) continue;
                    if (isPendingExpired(now, p.latestAtMs)) {
                        WAITING.remove(compId);
                        Object liveRoute = al.get(compId);
                        if (liveRoute != null && liveRoute == p.route.get()) {
                            try {
                                if (integer(liveRoute, "aR") != 0) needRefresh = true;
                            } catch (Throwable ignored) { }
                        }
                        continue;
                    }
                    Object liveRoute = al.get(compId);
                    if (liveRoute == null || liveRoute != p.route.get()) continue;
                    int routeState;
                    Object bdObj;
                    try {
                        routeState = integer(liveRoute, "aR");
                        bdObj = field(liveRoute, "bd");
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (routeState == 0 || !(bdObj instanceof int[])) continue;
                    int[] bd = (int[]) bdObj;
                    if (bd.length == 0 || bd[0] != msgIndex) continue;
                    Object compAmObj = am.get(compId);
                    if (!(compAmObj instanceof Map)) continue;
                    if (((Map<?, ?>) compAmObj).get(Integer.valueOf(msgIndex)) == null) continue;

                    WAITING.remove(compId);
                    if (ready == null) ready = new ArrayList<Object[]>();
                    ready.add(new Object[]{
                            compId, liveRoute, p.scope, p.routeToken,
                            Long.valueOf(p.latestAtMs), Integer.valueOf(msgIndex)
                    });
                }
            }
            if (needRefresh) requestRouteRefresh(u);
            if (ready == null) return;
            for (int i = 0; i < ready.size(); i++) {
                Object[] item = ready.get(i);
                Integer compId = (Integer) item[0];
                Object liveRoute = item[1];
                Object itemScope = item[2];
                Object itemToken = item[3];
                long itemAtMs = ((Long) item[4]).longValue();
                int itemIndex = ((Integer) item[5]).intValue();
                if (!isRouteTokenValid(u, itemToken)) continue;
                boolean ok = false;
                boolean lateExpired = false;
                synchronized (DanpungCpTurn.class) {
                    if (guidanceAllowed() && itemScope == guidanceScope
                            && (current == null || current.scope != guidanceScope
                                    || owner == null || owner.get() == null || owner.get() == u)) {
                        if (isPendingExpired(nowMs(), itemAtMs)) {
                            lateExpired = true;
                        } else {
                            try {
                                Object alObj = field(u, "Al");
                                if (alObj instanceof Map && ((Map<?, ?>) alObj).get(compId) == liveRoute
                                        && integer(liveRoute, "aR") != 0) {
                                    Object bdObj = field(liveRoute, "bd");
                                    if (bdObj instanceof int[] && ((int[]) bdObj).length > 0
                                            && ((int[]) bdObj)[0] == itemIndex) {
                                        RouteDistanceStamp stamp = LAST_DIST.get(compId);
                                        if (stamp != null && stamp.owner.get() == u && stamp.route.get() == liveRoute
                                                && stamp.scope == itemScope && sameToken(stamp.token, itemToken)
                                                && stamp.index == itemIndex && stamp.verifiedMeters >= 0
                                                && (stamp.projectedKind == 5 || !stamp.displayConsistent)) {
                                            DanpungCpStandard.noteStampDisplayOverride(liveRoute, stamp.verifiedMeters);
                                        }
                                        ok = true;
                                    }
                                }
                            } catch (Throwable ignored) { }
                        }
                    }
                }
                if (lateExpired) {
                    requestRouteRefresh(u);
                    continue;
                }
                if (!ok) continue;
                try {
                    Method m = u.getClass().getDeclaredMethod("a", Integer.class, Object.class);
                    m.setAccessible(true);
                    m.invoke(u, compId, liveRoute);
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) {
        } finally {
            clearManeuverMessageToken(u, msg);
        }
    }

    static synchronized void resetForTest() {
        TUNNEL.cancel();
        clearRouteMessageToken(null, null);
        owner = null; current = null; stepLast = null; decisionLast = null;
        guidanceDisabled = false; guidanceScope = new Object();
        clockForTest = null;
        WAITING.clear();
        LAST_DIST.clear();
        APPROVED_INDEX.clear();
        DanpungCpStandard.clearAllProgress();
        DanpungStandard.resetHold();
    }
}
