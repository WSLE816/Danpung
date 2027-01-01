package kr.danpung;

import static kr.danpung.DanpungCpStandard.field;
import static kr.danpung.DanpungCpStandard.integer;
import static kr.danpung.DanpungCpStandard.safeIntField;

import android.os.SystemClock;
import kr.danpung.DanpungCpStandard.Facts;
import static kr.danpung.DanpungCpStandard.facts;
import kr.danpung.usbexisting.WirelessPolicy;
import static kr.danpung.usbexisting.WirelessPolicy.bits;
import kr.danpung.dnative.DCarPlayBridge;
import kr.danpung.dnative.DLanesBridge;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import com.ev6.cpwl.DanpungProjectionOwner;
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

    private static WeakReference<Object> owner;
    private static State current;
    private static volatile boolean guidanceDisabled;
    private static volatile Object guidanceScope = new Object();

    private static final Object UNAVAILABLE = new Object();

    // Lane callbacks may already hold their own monitor. Read the
    // subscription identity without acquiring the turn monitor.
    static Object laneScope() {
        return guidanceDisabled ? null : guidanceScope;
    }

    static Object currentGuidanceScope() {
        return guidanceScope;
    }

    static Object standaloneToken() {
        return NO_OWNER_CLASS;
    }

    static Object captureLiveSubscriptionStamp() {
        try { return DanpungProjectionOwner.currentWirelessRouteStamp(true); }
        catch (Throwable unavailable) { return UNAVAILABLE; }
    }

    static Object captureManeuverDispatchStamp() {
        try { return DanpungProjectionOwner.currentManeuverScope(); }
        catch (Throwable unavailable) { return UNAVAILABLE; }
    }

    private static boolean isManeuverApprovedForToken(Object maneuver, Object token) {
        return approved(maneuver,token,false);
    }

    // Check the preview on both sides of the OEM field reads.
    private static boolean approved(Object maneuver, Object token, boolean preview) {
        if (maneuver == null) return false;
        int context = bits(token!=null,token==NO_OWNER_CLASS,token instanceof Long,
                preview,Boolean.FALSE.equals(token));
        return WirelessPolicy.decide(924,DanpungCpStandard.stampEvidence(maneuver,token),context)==1;
    }

    private static Object routeTable(Object u) throws Exception {
        return field(u, "Al");
    }

    private static Object get(Object rows, Object key) {
        return rows instanceof Map ? ((Map<?,?>)rows).get(key) : null;
    }

    private static Object lookupManeuver(Object value, Object component, int index) {
        try {
            return get(get(field(value, "Am"),component),index);
        } catch (Exception unavailable) {
            return null;
        }
    }

    static boolean isRejectedSubscriptionStamp(Object stamp) {
        if (stamp == null) return false;
        try { return stamp == UNAVAILABLE || DanpungProjectionOwner.isRejectedRouteStamp(stamp); }
        catch (Throwable unavailable) { return true; }
    }

    private static boolean isManeuverApproved(Object u, Object msg) {
        try { return DanpungProjectionOwner.maneuverApproved(u,msg); }
        catch (Throwable unavailable) { return false; }
    }

    private static void clearManeuverMessageToken(Object u, Object msg) {
        try { DanpungProjectionOwner.clearManeuverMessageToken(u,msg); }
        catch (Throwable ignored) { }
    }

    private static class Binding {
        final WeakReference<Object> owner, route;
        final Object scope, token;
        final int index;
        boolean refreshSent;

        Binding(Object owner, Object scope, Object route, Object token, int index) {
            this.owner = new WeakReference<Object>(owner);
            this.route = new WeakReference<Object>(route);
            this.scope = scope;
            this.token = token;
            this.index = index;
        }
    }

    private static final class PendingManeuver extends Binding {
        final int dist;
        final long firstAtMs;
        long latestAtMs;

        PendingManeuver(Object owner, Object scope, Object route, Object token, int index, int dist, long atMs) {
            super(owner, scope, route, token, index);
            this.dist = dist;
            firstAtMs = latestAtMs = atMs;
        }
    }

    private static final class RouteDistanceStamp extends Binding {
        final long atMs;
        WeakReference<Object> projectedMessage;
        WeakReference<Object> deferredMessage;
        int projectedKind;
        // A synthetic angle and HUD icon are valid only for this dispatch.
        int inferredIcon, inferredAngle;
        // Numeric stamp and scratch layout is defined by d-wireless/tbt_stamp.rs.
        final int[] history;
        final int verifiedMeters, maneuverType;
        final boolean displayConsistent, independentlyVerified;
        final String savedBb;
        final WeakReference<Object> maneuverRef;

        RouteDistanceStamp(Object owner, Object scope, Object route, Object token, int index, int[] history,
                           boolean refreshSent, String savedBb, WeakReference<Object> maneuverRef) {
            super(owner, scope, route, token, index);
            this.history = history;
            this.atMs = ((long) history[1] << 32) | (history[2] & 0xffffffffL);
            this.refreshSent = refreshSent;
            this.verifiedMeters = history[3];
            this.maneuverType = history[13];
            this.displayConsistent = (history[0] & 1) != 0;
            this.independentlyVerified = (history[0] & 4) != 0;
            this.savedBb = savedBb;
            this.maneuverRef = maneuverRef;
        }
    }

    private static int routeHead(Object route) {
        try { return head(field(route, "bd")); }
        catch (Throwable unavailable) { return -1; }
    }

    private static int head(Object input) {
        return input instanceof int[] && ((int[])input).length != 0 ? ((int[])input)[0] : -1;
    }

    private static List<Integer> components(int[] ids, Map<?,?> fallback) {
        // selectors() already rejected invalid and duplicate addresses in Rust.
        ArrayList<Integer> selected = new ArrayList<Integer>();
        if (ids != null && ids.length != 0) {
            for (int id : ids) selected.add(id);
        } else {
            for (Object key : fallback.keySet()) if (key instanceof Integer
                    && WirelessPolicy.decide(711,(Integer)key)==1) selected.add((Integer)key);
        }
        return selected;
    }

    private static boolean sameToken(Object a, Object b) {
        return a == b || (a instanceof String && a.equals(b));
    }

    private static Object captureRouteToken(Object u, Object msg) {
        try { return DanpungProjectionOwner.routeMessageToken(u,msg); }
        catch (Throwable unavailable) { return Boolean.FALSE; }
    }

    public static boolean isCurrentDispatchLaneOnly() {
        try { return DanpungProjectionOwner.isLaneOnlyDispatch(); }
        catch (Throwable unavailable) { return true; }
    }

    public static boolean isRejectedRouteDispatch(Object u, Object msg) {
        try { return DanpungProjectionOwner.isRejectedRouteDispatch(u,msg); }
        catch (Throwable unavailable) { return true; }
    }

    private static Object currentDispatchMessage(Object u) {
        try { return DanpungProjectionOwner.routeDispatchMessage(u); }
        catch (Throwable unavailable) { return null; }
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
                int[] facts = {1, junctions.containsKey(maneuver) ? 1 : 0};
                int action = DLanesBridge.guidance(158, facts, junctions.size(), 0);
                if (action < 0) { junctions.remove(maneuver); return; }
                if ((action & 1) != 0) junctions.clear();
                if ((action & 2) != 0) junctions.put(maneuver, name);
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

    private static synchronized void noteLaneLink(Object maneuver, int link) {
        if (maneuver == null) return;
        int[] facts = {linksScope == guidanceScope ? 1 : 0, laneLinks.containsKey(maneuver) ? 1 : 0};
        int action = DLanesBridge.guidance(158,facts,laneLinks.size(),link);
        if (action < 0) { laneLinks.clear(); linksScope = null; return; }
        if ((action & 1) != 0) laneLinks.clear();
        linksScope = guidanceScope;
        if ((action & 2) != 0) laneLinks.put(maneuver, Integer.valueOf(link));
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
                return f != null && WirelessPolicy.decide(802,2,bits(f.routeState==1, f.maneuver==m,
                        DanpungJunction.laneGuidanceIndex(m)==linked, verifiedLink(m,linked),
                        isManeuverApprovedForToken(m,token), scope==guidanceScope), f.index,step)==1;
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
            int source = WirelessPolicy.decide(803, ids==null ? -1 : ids.length,
                    ids!=null && ids.length==1 || DanpungCpRoute.hasItem(message, 0) ? 1 : 0, routes.size());
            if (source == 1) component = Integer.valueOf(ids[0]);
            else if (source == 2)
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
            int arrow = DLanesBridge.guidance(186, new int[0], turn[0], turn[1]);
            if (arrow <= 0) return null;
            return new LaneHint(u, route, f, token, linked, arrow);
        } catch (Throwable ignored) { return null; }
    }

    private static void clearRouteMessageToken(Object u, Object msg) {
        try { DanpungProjectionOwner.clearRouteMessageToken(u,msg); }
        catch (Throwable ignored) { }
    }

    private static boolean isRouteTokenValid(Object u, Object token) {
        if (token == null || Boolean.FALSE.equals(token)) return false;
        try { return DanpungProjectionOwner.routeTokenValid(u,token); }
        catch (Throwable unavailable) { return false; }
    }

    private static void requestRouteRefresh(Object u) {
        try { DanpungProjectionOwner.routeRefresh(u); }
        catch (Throwable ignored) { }
    }

    private static final LinkedHashMap<Integer, PendingManeuver> WAITING =
            new LinkedHashMap<Integer, PendingManeuver>();
    private static final LinkedHashMap<Integer, RouteDistanceStamp> LAST_DIST =
            new LinkedHashMap<Integer, RouteDistanceStamp>();

    private static final class ApprovedIndex extends Binding {
        final int[] list;
        final boolean unapprovedWrite;

        ApprovedIndex(Object u, Object r, int i, int[] bd, boolean unapproved) {
            super(u, guidanceScope, r, null, i);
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
        int[] bd = null;
        try {
            Object value = field(route, "bd");
            if (value instanceof int[]) bd = (int[]) value;
        } catch (Exception unavailable) { }
        int action = WirelessPolicy.decide(580, ai != null && ai.matches(u, route) ? 1 : 0,
                ai != null && ai.unapprovedWrite ? 1 : 0, explicitList ? 1 : 0,
                ai != null && ai.index == index && java.util.Arrays.equals(ai.list,bd) ? 1 : 0);
        if (action <= 1) return action == 1;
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

    private static void clearTables() {
        WAITING.clear();
        LAST_DIST.clear();
        APPROVED_INDEX.clear();
    }

    private static void forget(Map<Integer, ? extends Binding> rows, Object value) {
        if (value == null) {
            rows.clear();
            return;
        }
        for (Iterator<? extends Binding> it = rows.values().iterator(); it.hasNext();) {
            Binding row = it.next();
            if (row == null || DanpungCpStandard.retire(row.owner,value,true)) it.remove();
        }
    }

    private static void clearWaitingOwner(Object value) {
        forget(APPROVED_INDEX, value);
        forget(WAITING, value);
        forget(LAST_DIST, value);
        stepLast = decisionLast = null;
        DanpungCpStandard.clearOwnerProgress(value);
    }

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
                    d.disabledAt = SystemClock.elapsedRealtime();
                }
            }
            guidanceDisabled = true;
            clearTables();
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
        clearTables();
        stepLast = decisionLast = null;
        DanpungCpStandard.clearAllProgress();
    }
    public static synchronized boolean guidanceAllowed() {
        return !guidanceDisabled && !isCurrentDispatchLaneOnly();
    }


    private static final int PROJECTION=0,SHAPE=1,DIRECTION=2,SIDE=3,ACTUAL=4;
    private static final int DISTANCE = 1, HUD = 2, MAIN = 4, TRIP = 8, LANE = 16;
    // tbt_clear/journal.rs owns the numeric receipt. The VM ties it to
    // actual Android objects and receives the next side effect.
    private static final int RECEIPT=8, DM=21, DR=22, DS=23, DU=24, PRESENT=25, ROUTE=26;
    private static final int GIVE_UP=64, ONLY=128, PENDING=256, RESET=512,
            REUSE=1024, SEMANTIC=2048, EXPIRED=4096, HELD=8192;
    private static final int SENT=6, FACTS=7, RETURNED=8, BEGIN_DISTANCE=9, END_DISTANCE=10,
            PASSAGE=11, BEGIN_CLEAR=12, RELEASE=13, EXPIRE_SLOT=14, EXPIRE_ALL=15,
            RETIRE=16, INVALIDATE=17, HOLD=18, HANDOVER=19;

    private static final class State {
        State() { }
        final Object scope=guidanceScope;
        final int[] turn=new int[27];
        long holdSinceMs;
        int component, index;
        boolean has(int mask) { return (turn[RECEIPT] & mask) != 0; }
        int event(int action,int slot,int argument,long at,long extra) {
            return (int)WirelessPolicy.evaluate(919,action,slot,argument,turn,at,extra);
        }
        int query(int policy,int proof,int value,long first,long second) {
            return WirelessPolicy.decide(920,policy,turn[RECEIPT],proof,value,first,second);
        }
        int apply(int action) { return event(action,0,0,0,0); }
        void written(int code,int value) { event(RETURNED,code,value,0,0); }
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
        return s != null && s.scope == guidanceScope && !s.has(RESET) && s.component == comp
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
            if (current != written || !written.has(MAIN) || !sameArrival(output, written.component, token)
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
        if (written.turn[ROUTE] != 2 || !DanpungMainOwner.explicitArrival()
                || written != routeReceipt(value)) return;
        Object msg = currentDispatchMessage(value);
        if (!arrived(msg, written.component)) return;
        int cycle = DanpungMapTheme.generation();
        Object token = captureRouteToken(value, msg);
        if (cycle < 0 || !isRouteTokenValid(value, token)) return;
        Arrival task = new Arrival(value, token, written, cycle);
        Object guard = DanpungProjectionOwner.scheduleArrival(value,task);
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
            meters = total;
            symbol = type;
            generation = cycle;
            subscription = new WeakReference<Object>(token);
            message = new WeakReference<Object>(source);
            active = writer;
            measured = SystemClock.elapsedRealtime();
        }

        public void run() {
            revoked = true;
            DanpungMainOwner.cancelArrival(receipt);
        }
    }

    private static void rememberDestination(Object value, Object route, State written, Facts f,
                                            RouteDistanceStamp stamp) throws Exception {
        int flags=bits(f.lastStep,stamp!=null && stamp.projectedKind==1,stamp!=null && stamp.index==f.index);
        int icon=written.turn[ACTUAL];
        if (WirelessPolicy.decide(712,f.routeState,flags,f.type,icon)!=1
                || !DanpungMainOwner.explicitArrival() || routeReceipt(value)!=written) return;
        Object message = currentDispatchMessage(value);
        Object token = captureRouteToken(value, message);
        int proof=bits(message!=null,token!=null,token!=NO_OWNER_CLASS,!Boolean.FALSE.equals(token),
                stamp.projectedMessage!=null,stamp.projectedMessage!=null&&stamp.projectedMessage.get()==message,
                stamp.route.get()==route,stamp.owner.get()==value,stamp.scope==guidanceScope,sameToken(stamp.token,token));
        if (WirelessPolicy.decide(771,proof)!=1 || !isManeuverApprovedForToken(f.maneuver,token))return;
        DistanceItems arrival = new DistanceItems(message, true);
        int step = arrival.step, total = arrival.total;
        int distance=WirelessPolicy.decide(713,step,DanpungCpStandard.exactMeters(route),total,
                total>=0 && DanpungCpStandard.tripMatches(route,total) ? 1 : 0);
        if (distance<0) return;
        String active = DanpungMainOwner.activeToken(DanpungMainOwner.CP);
        int cycle = DanpungMapTheme.generation();
        Object scope = token instanceof Long ? DanpungProjectionOwner.wiredDestinationScope(value) : token;
        if (cycle >= 0 && active != null && scope != null) {
            written.destination = new Destination(step, distance, icon, scope, message, active, cycle);
            destinationNote(1, written.destination);
        }
    }

    private static void destinationNote(int stage, Destination d) {
        if (!DanpungLog.on()) return;
        long age=SystemClock.elapsedRealtime()-d.measured;
        String note=WirelessPolicy.line(40,stage,d.display,d.meters,(int)(age>>>32),(int)age,
                bits(d.disabledScope!=null,d.cleared));
        if(note!=null)DanpungLane.note("cp",note);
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
        if (s==null || s.destination==null || message==null || s.cluster==null) return null;
        Object cluster=s.cluster.get();
        int owner=bits(sameOwner(value),DanpungMainOwner.explicitArrival(),cluster!=null && cluster==clusterOf(value),
                message==currentDispatchMessage(value),DanpungCpRoute.routeSignal(message,s.component)==0);
        if (s.query(715,owner,s.component,DanpungCpRoute.uniqueItemInt(message,0,65535),0)!=1
                || current!=s) return null;
        Destination d = s.destination;
        if (d.ending || token == null || d.subscription.get() != token || !eligible(s, d)) return null;
        if (d.receipt == null ? !s.has(MAIN) || !d.active.equals(DanpungMainOwner.activeToken(DanpungMainOwner.CP))
                : !d.receipt.equals(DanpungMainOwner.clearedToken(DanpungMainOwner.CP))) return null;
        DistanceItems arrival = new DistanceItems(message, true);
        int step = arrival.step, total = arrival.total;
        int distance=WirelessPolicy.decide(714,d.meters,step,total);
        if (distance<0) return null;
        d.meters=distance;
        d.ending = true;
        destinationNote(2, d);
        if (d.receipt != null) handover(s, d);
        return d;
    }

    private static boolean eligible(State s, Destination d) {
        long now = SystemClock.elapsedRealtime();
        int facts=bits(!d.revoked,current==s,d.generation==DanpungMapTheme.generation(),
                s.scope==guidanceScope,d.disabledScope==guidanceScope,d.clearedAt>=0);
        long age=now-d.clearedAt;
        return WirelessPolicy.decide(602,facts,age==(int)age?(int)age:-1,0,0,
                now-d.measured,now-d.disabledAt)==1;
    }

    private static void handover(State s, Destination d) {
        if (!d.revoked && DanpungMainOwner.publishCp(d.meters, d.display, d.symbol, d.receipt)) {
            s.apply(HANDOVER);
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
        d.clearedAt = SystemClock.elapsedRealtime();
        d.receipt = DanpungMainOwner.clearedToken(DanpungMainOwner.CP);
        destinationNote(3, d);
        if (d.ending && d.receipt != null) handover(s, d);
    }

    /** Read distance siblings in one scan. A later decision always rereads the live message. */
    static final class DistanceItems {
        int step = -1, total = -1, unit = -1;
        boolean hasDisplay, hasTrip;
        private String display;

        DistanceItems(Object message, boolean arrival) {
            int[] out={-1,-1,-1,0,0};
            display=DanpungCpRoute.fields(message,arrival?1:2,0,out);
            step=out[0]; total=out[1]; unit=out[2];
            hasDisplay=(out[3]&2)!=0; hasTrip=(out[3]&1)!=0;
        }

        long digits(String expected, int expectedUnit) {
            if (unit < 0 || expectedUnit != unit || display == null
                    || (expected != null && !expected.equals(display))) return -1;
            return DanpungCpRoute.decimal(display);
        }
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
        return state != null && facts != null && WirelessPolicy.decide(805,
                bits(state.has(REUSE), state.maneuver != null && state.maneuver.get()==facts.maneuver,
                        state.component==facts.component, state.index==facts.index, state.turn[DM]==facts.type,
                        state.turn[DR]==facts.driving, state.turn[DS]==facts.junction, state.turn[ROUTE]==facts.routeState))==1;
    }

    private static boolean mayReuse(Object value, Facts facts) {
        if (facts == null || current == null) return false;
        int flags = bits(sameOwner(value), current.has(MAIN), current.has(REUSE),
                current.maneuver != null, same(current, facts));
        return WirelessPolicy.decide(588, flags, facts.presence, facts.angle) == 1
                && DanpungMainOwner.canClear(DanpungMainOwner.CP);
    }

    private static int[] decisionLast, stepLast;

    private static void recordDecision(int comp, int index, int kind, int inIcon, int outIcon, int why) {
        if (!DanpungLog.metrics()) return;
        if (decisionLast == null) decisionLast = new int[14];
        int[] v = decisionLast;
        v[7] = comp; v[8] = index; v[9] = kind; v[10] = inIcon; v[11] = outIcon; v[12] = why;
        if (DLanesBridge.guidance(159,v,DanpungLog.generation(),0) == 1)
            DanpungCpInput.turnDecision(v[7],v[8],v[9],v[10],v[11],v[12]);
    }

    // Numeric comparison and the deferred observation window live in tbt_stamp.
    private static final int STAMP_WORDS = 29;

    // The OEM calls projection inside u.c, then routeUpdated after u.c. Consume the
    // first decision once so the second hook cannot reinterpret an already corrected display.
    private static int distanceKind(Object value, Integer component, Object route, Object token, int index,
                                    Object message, boolean explicitList, boolean projected,
                                    Object approvedManeuver) {
        long now = SystemClock.elapsedRealtime();
        RouteDistanceStamp prev = LAST_DIST.get(component);
        int prior = prev == null ? 0 : (int)WirelessPolicy.evaluate(357,
                bits(prev.owner.get()==value,prev.scope==guidanceScope,prev.route.get()==route,
                        sameToken(prev.token,token),
                        prev.deferredMessage!=null && prev.deferredMessage.get()==message,
                        prev.projectedMessage!=null && prev.projectedMessage.get()==message,projected),
                prev.index,index,prev.history,0,0);
        if (prior < 0) return 0;
        if (prior == 3) return KIND_OLD_LIST;
        if (prior == 4) return KIND_WAIT_DISTANCE;
        if (prior == 5) {
            prev.projectedMessage = null;
            return prev.projectedKind;
        }
        boolean matches = prior == 2;
        Object oldManeuver = prev != null && prev.maneuverRef != null ? prev.maneuverRef.get() : null;
        int type = approvedManeuver == null ? -1 : safeIntField(approvedManeuver, "DM", -1);
        int legMeters = approvedManeuver == null ? -1 : safeIntField(approvedManeuver, "DO", -1);
        long legSeq = DanpungCpStandard.legSeq(approvedManeuver);
        DistanceItems items = new DistanceItems(message, false);
        int u10 = items.step;
        int exact = DanpungCpStandard.exactMeters(route);
        int state = safeIntField(route, "aR", -1);
        int plan = WirelessPolicy.decide(793,u10,exact,state,
                bits(exact < 0 && DanpungCpStandard.hasRouteBegin(route),
                        state == 2 && DanpungCpRoute.hasExplicitArrivedState(message),
                        approvedManeuver!=null,items.hasDisplay,items.unit!=-1,items.hasTrip),prior,index);
        if (plan < 0) return 0;
        int source = plan & 7;
        if ((plan & 8) != 0) {
            int leg = approvedManeuver != null ? DanpungCpStandard.freshLegMeters(value, approvedManeuver, guidanceScope, token, legMeters) : -1;
            int action = (int) WirelessPolicy.evaluate(358,u10,prev.index,index,prev.history,now,
                    (leg & 0xffffffffL) | (explicitList ? 1L << 32 : 0));
            if (action < 0) return 0;
            if (action > 0) {
                prev.deferredMessage = new WeakReference<Object>(message);
                DanpungCpStandard.clearExactDistance(route);
                DanpungCpStandard.clearTurnHandoff(route);
                return action == 1 ? KIND_OLD_LIST : KIND_WAIT_DISTANCE;
            }
        }
        String display = safeStringField(route, "bb");
        int unit = safeIntField(route, "bc", -1);
        long digits = items.digits(display, unit);
        // The previous stamp is immutable during evaluation. In particular a hold
        // or rejected JNI call must not consume the old refresh budget.
        int[] next = prev == null ? new int[STAMP_WORDS] : prev.history.clone();
        next[17] = prev == null ? 0 : prev.projectedKind;
        next[18] = type;
        next[19] = legMeters;
        next[20] = (int)(legSeq >>> 32);
        next[21] = (int)legSeq;
        next[22] = (plan & 16) != 0 ? DanpungCpStandard.resolveDistanceForTurn(
                value, component, route, guidanceScope, token, explicitList) : u10;
        next[23] = -1;
        next[24] = 0;
        if (source == 3 && next[22] < 0) {
            DanpungCpStandard.distanceBounds(route, component.intValue(), index, next);
            if (matches && DanpungCpStandard.isStampIncompatibleWithProgress(
                    route, prev.verifiedMeters, prev.savedBb, prev.history[5])) next[24] |= 4;
        }
        int flags = (plan >>> 8) | (bits(prev != null && prev.maneuverRef != null,oldManeuver != approvedManeuver,
                prev != null && sameToken(prev.savedBb,display),display != null) << 2);
        int result = (int) WirelessPolicy.evaluate(50, source, unit, flags, next, now, digits);
        if (result < 0) return 0;
        DanpungCpStandard.commitDisplay(route, result, next[3]);
        if ((result & 4096) != 0 && holdTurn(value, component, route, index, prev, matches, approvedManeuver, now)) {
            prev.projectedMessage = projected ? new WeakReference<Object>(message) : null;
            prev.projectedKind = KIND_HOLD;
            return KIND_HOLD;
        }
        int kind = result & 15;
        if ((plan & 32) != 0) {
            WeakReference<Object> maneuver = approvedManeuver != null ? new WeakReference<Object>(approvedManeuver)
                    : (result & 512) != 0 ? prev.maneuverRef : null;
            RouteDistanceStamp stamp = (result & 2048) != 0 ? prev : new RouteDistanceStamp(
                    value, guidanceScope, route, token, index, next, (result & 8192) != 0 && prev.refreshSent,
                    (result & 1024) != 0 ? prev.savedBb : display, maneuver);
            stamp.projectedMessage = projected ? new WeakReference<Object>(message) : null;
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
    private static boolean holdTurn(Object value, Integer component, Object route, int index,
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
        int evidence = bits(prev.independentlyVerified,sameOwner(value),s.has(MAIN),s.scope==guidanceScope,
                !s.has(PENDING),!s.has(EXPIRED),DanpungCpStandard.isDerivedTripOverrun(route,component.intValue(),index),
                f.index==index,s.index==f.index,s.component==f.component,f.maneuver==approvedManeuver,
                s.maneuver.get()==f.maneuver,s.turn[DM]==f.type && s.turn[DR]==f.driving && s.turn[DS]==f.junction,
                s.turn[DU]==f.angle && s.turn[PRESENT]==f.presence,s.has(HELD));
        int action = WirelessPolicy.decide(794,evidence,prev.verifiedMeters,f.routeState,s.turn[ROUTE],now,s.holdSinceMs);
        if (action != 1) return action == 2;
        if (s.apply(HOLD)<0) return false;
        s.holdSinceMs = now;
        DanpungTrapBar.ours(DanpungTrapBar.PATH_CP, 0, 0);
        return true;
    }


    /** Recheck the binding after measuring. A replacement element must
     * never borrow the first maneuver's approval, even for the same slot. */
    private static int distancePermit(Object owner, Object route, Object token,
                                      Object message, Facts f, RouteDistanceStamp stamp) {
        if (f == null || stamp == null || token == null || token == NO_OWNER_CLASS || message == null
                || stamp.maneuverRef == null || stamp.projectedMessage == null) return 0;
        int proof = bits(!guidanceDisabled,stamp.scope==guidanceScope,stamp.owner.get()==owner,
                stamp.route.get()==route,sameToken(stamp.token,token),stamp.projectedMessage.get()==message,
                stamp.index==f.index,stamp.maneuverType==f.type,stamp.maneuverRef.get()==f.maneuver);
        if (WirelessPolicy.decide(802,0,proof)!=1 || !isManeuverApprovedForToken(f.maneuver,token)
                || !isRouteTokenValid(owner,token) || (!(token instanceof Long)
                && !sameToken(DanpungCpStandard.maneuverStamp(f.maneuver),token))) return 0;
        int meters = DanpungCpStandard.guidanceMeters(route);
        try {
            int live = bits(lookupManeuver(owner,Integer.valueOf(f.component),f.index)==f.maneuver,
                    integer(f.maneuver,"DU")==f.angle, integer(f.maneuver,"DM")==f.type,
                    integer(f.maneuver,"DR")==f.driving, integer(f.maneuver,"DS")==f.junction,
                    integer(route,"aR")==f.routeState, stamp.scope==guidanceScope, !guidanceDisabled);
            if (WirelessPolicy.decide(802,1,live,head(field(route,"bd")),f.index)!=1) return 0;
        } catch (Throwable unavailable) { return 0; }
        return WirelessPolicy.decide(790,stamp.projectedKind,meters,stamp.verifiedMeters,
                bits(stamp.independentlyVerified,f.presence==1),f.routeState,f.type);
    }

    private static void hudMeters(Object value, Facts f, RouteDistanceStamp stamp) {
        State s = current;
        if (s == null || s.query(792,bits(sameOwner(value),s.scope==guidanceScope),s.component,f.component,0)!=1
                || !DanpungMainOwner.ownsClear(DanpungMainOwner.CP) || verifiedOwnedCluster(value) == null) return;
        try {
            Method send = value.getClass().getDeclaredMethod("sendHudDist", Float.TYPE, Integer.TYPE);
            send.setAccessible(true);
            if (!isRouteTokenValid(value, stamp.token) || !DanpungMainOwner.ownsClear(DanpungMainOwner.CP)) return;
            if (s.apply(BEGIN_DISTANCE)<0) return;
            s.index = f.index;
            s.maneuver = new WeakReference<Object>(f.maneuver);
            send.invoke(value, Float.valueOf(stamp.verifiedMeters), Integer.valueOf(0));
            if (current == s && s.has(DISTANCE)) {
                DanpungProjectionOwner.routeWritten(value);
            }
        } catch (Exception unavailable) {
            // Never grant permission to clear an unacknowledged write.
        } finally {
            s.apply(END_DISTANCE);
        }
    }

    private static int reject(Object value, Object route, Object msg, int comp, int index,
                              int kind, int original, int effects) {
        if (effects <= 0) return 0;
        if ((effects & 16) != 0) restoreOrMarkUnapprovedBd(value, comp, route, msg);
        if ((effects & 1) != 0) DanpungCpStandard.clearTurnHandoff(route);
        if ((effects & 8) != 0) DanpungCpStandard.clearExactDistance(route);
        if ((effects & 4) != 0) clearOwnedTurnOutputs(value, comp, msg);
        if ((effects & 2) != 0) DanpungGuide.cpDistanceInvalidate(clusterOf(value));
        recordDecision(comp, index, kind, original, 0, effects >>> 8);
        return 0;
    }

    private static int rejected(int stage, Object route) {
        return WirelessPolicy.decide(800, stage, route == null ? 0 : 1);
    }

    public static synchronized int projection(Object value, Object component, Object route, int original) {
        int comp = component instanceof Integer ? ((Integer)component).intValue() : -1;
        int index = routeHead(route);
        Object msg = currentDispatchMessage(value);
        Object tok = captureRouteToken(value, msg);
        int envelope = bits(LANE_ONLY_TOKEN.equals(tok) || isCurrentDispatchLaneOnly(),
                Boolean.FALSE.equals(tok), msg != null, component instanceof Integer, route != null);
        int path = WirelessPolicy.decide(807,envelope);
        if (path == 0) return 0;
        // A module fuse can change while an OEM icon is already on screen.
        // Discard the overlay lease. Only a plain stock call may pass through.
        if (path < 0 || !DanpungCpStandard.policyReady()) {
            DanpungCpStandard.clearTurnHandoff(route);
            LAST_DIST.remove(component);
            if (sameOwner(value) && current != null) {
                current.maneuver = null;
                current.reusedFormat = null;
            }
            return (envelope & 7) == 0 ? original : 0;
        }
        if (path == 1) return reject(value,route,msg,comp,index,0,original,rejected(0,route));
        boolean bound = path == 3, explicit = false;
        if (bound) {
            int[][] fields = DanpungCpRoute.selectors(msg,13);
            int bind = WirelessPolicy.decide(806, fields == null ? 0 : 1, index,
                    fields == null ? -1 : head(fields[1]), tok == null ? 0 : 1);
            explicit = (bind & 2) != 0;
            if (bind <= 0 || ((bind & 4) != 0 && !approveIndex(value,(Integer)component,route,index,explicit)))
                return reject(value,route,msg,comp,index,0,original,rejected(1,route));
            DanpungCpStandard.bindRouteContext(value,route,guidanceScope,tok,explicit,index);
        }
        Object target = lookupManeuver(value, component, index);
        if (tok != null && target != null && !isManeuverApprovedForToken(target,tok))
            return reject(value,route,msg,comp,index,0,original,rejected(2,route));
        int state = storedRouteState(route);
        if (state == 2 && DanpungMainOwner.explicitArrival()) {
            boolean prior = sameArrival(value,comp,tok);
            if (WirelessPolicy.decide(804,state,bits(true,prior,!prior && arrived(msg,comp)))!=0) return 0;
        }
        int kind = 0;
        if (bound) {
            kind = distanceKind(value,(Integer)component,route,tok,index,msg,explicit,true,target);
            int plan = WirelessPolicy.decide(581,kind,tok != null ? 1 : 0);
            if (plan != 0) return reject(value,route,msg,comp,index,0,original,plan);
        } else if (msg == null && route != null) {
            int exact = DanpungCpStandard.exactMeters(route);
            String text = exact < 0 ? null : safeStringField(route, "bb");
            if (text != null && !text.isEmpty()) DanpungCpStandard.noteCurrentDisplayValidity(route,
                    DanpungCpRoute.isConsistentValueAndUnit(exact,text,safeIntField(route,"bc",-1)));
        }
        Facts f = null;
        try { f = facts(value,component,route); } catch (Throwable ignored) { }
        RouteDistanceStamp stamp = bound ? LAST_DIST.get(component) : null;
        if (stamp != null) stamp.inferredIcon = 0;
        if (tok != null && f != null && (f.maneuver != target || f.index != index))
            return reject(value,route,msg,comp,index,kind,original,rejected(3,route));
        int permit = original == 0 ? distancePermit(value,route,tok,msg,f,stamp) : 0;
        int icon = DanpungCpStandard.projection(f,original,permit == 3);
        if (permit == 3 && icon > 0) {
            stamp.inferredIcon = icon;
            stamp.inferredAngle = f.angle;
        }
        try {
            if (current != null) current.reusedFormat = null;
            State s = current;
            boolean reuse = original == 0 && mayReuse(value, f) && laneClearAllowed(value);
            if (s != current) return 0;
            int flags = bits(reuse, s!=null && sameOwner(value), s!=null && s.has(ONLY),
                    s!=null && s.component==comp, s!=null && s.index==index, s!=null && s.maneuver!=null && s.maneuver.get()==target);
            int plan = WirelessPolicy.decide(801,icon,permit,kind,flags);
            if (plan > 0 && s != null) {
                if ((plan & 1) != 0) icon = s.turn[PROJECTION];
                if ((plan & 2) != 0) s.apply(INVALIDATE);
                if ((plan & 4) != 0) clearOwnedTurnOutputs(value,comp,msg);
                if ((plan & 8) != 0) hudMeters(value,f,stamp);
            }
        } catch (Throwable ignored) { }
        if (icon == 0) return reject(value,route,msg,comp,index,kind,original,rejected(4,route));
        recordDecision(comp,index,kind,original,icon,0);
        return icon;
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
            if (s==null||s!=current||s.scope!=guidanceScope
                    || s.query(769,guidanceDisabled?0:1,s.turn[ROUTE],0,0)!=1
                    || !sameOwner(receiver) || s.cluster == null || s.cluster.get() != service
                    || s.maneuver == null || s.maneuver.get() == null || s != routeReceipt(receiver)
                    || !laneClearAllowed(receiver) || sample == null) return false;
            Integer key = Integer.valueOf(s.component);
            RouteDistanceStamp latest = LAST_DIST.get(key);
            return latest!=null&&WirelessPolicy.decide(772,bits(latest.scope==guidanceScope,latest.index==s.index,
                    latest.owner.get()==receiver,latest.maneuverRef!=null,
                    latest.maneuverRef!=null&&latest.maneuverRef.get()==s.maneuver.get(),
                    sameToken(latest.token,sample.token),!WAITING.containsKey(key)))==1
                    && isRouteTokenValid(receiver,sample.token);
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
            if (f==null || WirelessPolicy.decide(773,unit,f.routeState,f.type)!=1
                    || !guidanceAllowed() || !repeated && distancePermit(value,route,token,message,f,stamp)<=0) {
                cancel();
                return -1;
            }
            int corrected = preview(value, previous, stamp.verifiedMeters, stamp.atMs, code, SystemClock.elapsedRealtime());
            sample = stamp;
            return corrected;
        }

        void received(Object receiver, State next) {
            try {
                if (next==null || next!=current || sample==null
                        || next.query(768,bits(sample.index==next.index,sample.scope==next.scope),
                                next.turn[ROUTE],next.turn[SHAPE],next.turn[PROJECTION])!=1
                        || sample != LAST_DIST.get(Integer.valueOf(next.component))
                        || sample.maneuverRef == null || sample.maneuverRef.get() != next.maneuver.get()) {
                    cancel();
                    return;
                }
                output = next;
                sent(receiver, next.cluster.get(), sample.verifiedMeters, sample.atMs, SystemClock.elapsedRealtime());
            } catch (Throwable unavailable) { cancel(); }
        }

        int[] format(int meters) {
            State s = output;
            return DanpungCpStandard.display(DanpungStandard.cpStep(s.component, s.index),
                    s.turn[SHAPE], s.turn[DIRECTION], s.turn[PROJECTION], 0, meters);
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
            boolean list = s.has(HUD), distance = s.has(DISTANCE);
            int before = retired;
            if (s.apply(PASSAGE)<0) return;
            clearOwnedTurnOutputs(receiver, s.component, null);
            if (before!=retired || current!=s) return;
            done[0]=list?clearPlan(s,5,1,0):0;
            done[1]=distance?clearPlan(s,5,0,0):0;
            done[2]=clearPlan(s,5,2,0);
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
    static int turnMeters(int raw) { return DLanesBridge.guidance(154,new int[1],TUNNEL.pending,raw); }

    public static synchronized boolean tunnelHolding(Object value, Object receipt) {
        try {
            return receipt != null && receipt == current && receipt == TUNNEL.output
                    && TUNNEL.matches(value) && TUNNEL.holding(SystemClock.elapsedRealtime())
                    && TUNNEL.owns(value, current.cluster.get());
        } catch (Throwable ignored) { return false; }
    }

    public static synchronized int[] format(Object value, Object component, Object route, int projection) {
        try {
            if (current != null) current.reusedFormat = null;
            if (!DanpungCpStandard.policyReady()) return null;
            Facts facts = facts(value, component, route);
            RouteDistanceStamp stamp = LAST_DIST.get(component);
            if (stamp != null && projection != 0 && stamp.inferredIcon == projection) {
                if (facts == null || WirelessPolicy.decide(791,facts.type,facts.presence,
                        stamp.inferredAngle,facts.angle,facts.routeState,0)!=1) return null;
                Object message = currentDispatchMessage(value);
                if (distancePermit(value,route,captureRouteToken(value,message),message,facts,stamp)!=3) return null;
                return DanpungCpStandard.format(facts,route,projection,true);
            }
            if (projection != 0 && mayReuse(value, facts) && (current.has(SEMANTIC) || projection == current.turn[PROJECTION])
                    && laneClearAllowed(value)) {
                int meters = turnMeters(DanpungCpStandard.guidanceMeters(route));
                int step = DanpungStandard.cpStep(current.component, current.index);
                int[] result;
                if (current.has(SEMANTIC)) {
                    // A nonzero OEM fallback icon can differ when this update omits
                    // its angle. Keep the proven main geometry, including its far
                    // projection; the caller independently restores the current HUD icon.
                    result = DanpungCpStandard.display(step, current.turn[SHAPE], current.turn[DIRECTION], current.turn[PROJECTION], 0, meters);
                } else {
                    // Unproven OEM geometry is reusable only for the same icon.
                    result = DanpungStandard.gaugeHeld(step, current.turn[SHAPE], current.turn[DIRECTION], current.turn[PROJECTION],
                            current.turn[SIDE], meters);
                }
                // sent receives this exact array only after the actual API succeeds.
                // Identity alone must never claim that an earlier geometry was sent.
                current.reusedFormat = result;
                return result;
            }
            return DanpungCpStandard.format(facts,route,projection,false);
        } catch (Throwable unavailable) { return null; }
    }

    /** Immediately after the original updateTBTInfo returns, before any later HUD/trip work. */
    public static synchronized void sent(Object value, Object component, Object route,
                                          int projection, int[] formatted) {
        if (component instanceof Integer) WAITING.remove((Integer) component);
        DanpungMainOwner.cancelCp();
        boolean sameMain=DanpungMainOwner.ownsActive(DanpungMainOwner.CP);
        if (sameMain && (!sameOwner(value) || current == null || current.has(RESET))) DanpungMainOwner.newCpSession();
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
            next.turn[RECEIPT] = MAIN;
            next.component=component instanceof Integer?((Integer)component).intValue():-1;
            if(previous!=null)System.arraycopy(previous.turn,0,next.turn,0,4);
            if(formatted!=null&&formatted.length>=4)System.arraycopy(formatted,0,next.turn,4,4);
            int plan=next.event(SENT,projection,previous==null?0:previous.turn[RECEIPT],
                    formatted==null?-1:formatted.length,bits(sameMain,reused));
            // Keep the successful output receipt even if optional fact reflection
            // fails below. It must remain clearable, but never reusable.
            current = next;
            owner = new WeakReference<Object>(value);
            next.cluster = new WeakReference<Object>(cluster);
            if(plan<0)return;
            Facts facts = facts(value, component, route);
            if (facts != null) {
                next.component = facts.component; next.index = facts.index;
                next.turn[DM]=facts.type; next.turn[DR]=facts.driving; next.turn[DS]=facts.junction;
                next.turn[DU]=facts.angle; next.turn[PRESENT]=facts.presence; next.turn[ROUTE]=facts.routeState;
                next.maneuver = new WeakReference<Object>(facts.maneuver);
                RouteDistanceStamp stamp = LAST_DIST.get(component);
                try { rememberDestination(value, route, next, facts, stamp); }
                catch (Exception unavailable) { /* preserve the existing shape and explicit arrival path */ }
                next.event(FACTS,projection,bits(DanpungCpStandard.policyReady(),
                        stamp!=null && stamp.inferredIcon==projection,reused,reused && same(previous,facts)),0,0);
            }
            TUNNEL.received(value, next);
            if ((plan&32)!=0) {
                next.turn[ROUTE] = storedRouteState(route);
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

    private static void step(Object component, Object route) {
        if (route == null || !DanpungLog.metrics()) return;
        if (stepLast == null) stepLast = new int[14];
        int[] v = stepLast;
        v[7] = component instanceof Integer ? ((Integer)component).intValue() : -1;
        v[8] = routeHead(route);
        v[9] = number(route,"be"); v[10] = number(route,"aR"); v[11] = number(route,"aX");
        v[12] = DanpungCpStandard.exactMeters(route);
        v[13] = v[12] >= 0 ? -1 : DanpungCpStandard.guidanceMeters(route);
        if (DLanesBridge.guidance(160,v,DanpungLog.generation(),0) == 1)
            DanpungCpInput.record(14,v[7],v[8],v[9],v[10],v[11],v[12],v[13]);
    }

    private static int number(Object object, String name) {
        try { return integer(object, name); }
        catch (Throwable unavailable) { return -1; }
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
            current.written(1, 0);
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
                current.written(0, 0);
                current.reusedFormat = null;
            }
        }
        catch (Throwable ignored) { }
    }

    /** Opaque handle to the most recent successful OEM main write. */
    public static synchronized Object routeReceipt(Object value) {
        try {
            State s=current;
            if(s==null || !sameOwner(value) || s.cluster==null) return null;
            Object cluster=s.cluster.get();
            int facts=bits(!s.has(RESET),s.scope==guidanceScope,!guidanceDisabled,cluster!=null,
                    cluster==field(value,"Ak"),current==s);
            if(facts!=63) return null;
            int evidence=bits(s.has(ONLY)&&DanpungMainOwner.ownsClear(DanpungMainOwner.CP),
                    s.turn[PROJECTION]!=0,!s.has(ONLY)&&DanpungMainOwner.ownsActive(DanpungMainOwner.CP),s.has(EXPIRED));
            return current==s && s.query(601,facts,evidence,0,0)==1?s:null;
        } catch (Throwable ignored) { return null; }
    }

    public static synchronized int dispatchSignal(Object value,Object message) {
        if (value==null || message==null) return -1;
        State before=current;
        Object scope=laneScope();
        int component=routeReceipt(value)==null?-1:current.component;
        boolean live=false;
        try { live=liveRoutes(field(value,"Al"),component,null); }
        catch (Exception unavailable) { }
        int[][] targets={new int[0]};
        int signal=DanpungCpRoute.dispatchSignal(message,component,live,targets);
        if (signal==3) {
            try { if (!liveRoutes(field(value,"Al"),component,targets[0])) return -1; }
            catch (Exception unavailable) { return -1; }
        }
        return current==before && scope==laneScope() ? signal : -1;
    }

    public static int routeSignal(Object value,Object message) {
        int signal=dispatchSignal(value,message);
        return signal==3 ? -1 : signal;
    }

    public static boolean isLaneOnlyRouteSignal(Object value, Object message) {
        return dispatchSignal(value,message)==3;
    }

    private static int storedRouteState(Object route) {
        return safeIntField(route, "aR", 0);
    }

    private static boolean liveRoutes(Object table, int component, int[] targets) {
        if (!(table instanceof Map)) return false;
        Map<?,?> routes=(Map<?,?>)table;
        int status=0;
        if (targets!=null && targets.length!=0) {
            for (int id:targets) {
                status=WirelessPolicy.decide(589,2,component,id,storedRouteState(routes.get(id)),status,0);
                if (status<0) return false;
            }
        } else {
            int mode=targets==null ? 0 : 1;
            for (Map.Entry<?,?> entry:routes.entrySet()) {
                Object key=entry.getKey();
                int id=key instanceof Integer ? (Integer)key : -1;
                status=WirelessPolicy.decide(589,mode,component,id,storedRouteState(entry.getValue()),status,0);
                if (status<0 || (mode==0 && status==1)) break;
            }
        }
        return status==1;
    }

    /** A same-turn distance or an active reply during its bounded hold confirms the route watchdog. */
    public static synchronized boolean routeKeepalive(Object value, Object message) {
        State s=current;
        if (message==null || s==null || routeReceipt(value)!=s) return false;
        Integer key=s.component;
        int[][] selection=DanpungCpRoute.selectors(message,13);
        if (selection==null) return false;
        int flags=bits(s.has(MAIN),s.has(PENDING),s.has(GIVE_UP),WAITING.containsKey(key),s.has(HELD));
        int plan=(int)WirelessPolicy.evaluate(711,s.component,flags,
                DanpungCpRoute.uniqueItemInt(message,10,99999999),selection[0],SystemClock.elapsedRealtime()-s.holdSinceMs,0);
        if (plan<=0) return false;
        try {
            int first=head(selection[1]), signal=-1, trip=-1;
            RouteDistanceStamp stamp=LAST_DIST.get(key);
            Object route=null;
            boolean hasTable=false;
            if (plan==2) signal=DanpungCpRoute.uniqueItemInt(message,1,3);
            if (first<0 || (plan==2 && signal== -1)) {
                Object table=field(value,"Al");
                if (table instanceof Map && !((Map<?,?>)table).isEmpty()) {
                    hasTable=true;
                    route=((Map<?,?>)table).get(key);
                }
            }
            if (plan==2 && signal== -1) trip=DanpungCpRoute.uniqueItemInt(message,7,99999999);
            Object turns=field(value,"Am");
            Object live=get(get(turns,key),s.index);
            int[] view={bits(first>=0,stamp!=null,hasTable,live!=null,
                    s.maneuver!=null && s.maneuver.get()==live,current==s),
                    first,stamp==null?-1:stamp.index,first<0 && route!=null?head(field(route,"bd")):-1,
                    signal,route==null?-1:storedRouteState(route),trip,live==null?-1:safeIntField(live,"DM",-1)};
            return current==s && WirelessPolicy.evaluate(712,plan,s.index,s.turn[DM],view,0,0)==1;
        } catch (Throwable unreadable) { return false; }
    }

    // The same e/v instance is used by the HUD and the next-turn list.
    // Read its approved fields without mutating the stock maneuver cache.
    public static int aheadIcon(Object owner, Object maneuver, int original) {
        try {
            Object token = captureRouteToken(owner, currentDispatchMessage(owner));
            Object scope = laneScope();
            if (scope == null || !isRouteTokenValid(owner,token) || isCurrentDispatchLaneOnly()
                    || !approved(maneuver,token,true)) return original;
            Facts f = DanpungCpStandard.maneuverFacts(maneuver);
            int next = WirelessPolicy.decide(894,f.type,f.driving,f.junction,f.angle,f.presence,original);
            return next >= 0 && scope == laneScope() && isRouteTokenValid(owner,token)
                    && approved(maneuver,token,true) ? next : original;
        } catch (Throwable ignored) { return original; }
    }

    public static synchronized int hudCurrent(Object value, int icon, Object component, Object route) {
        State s=current;
        if (!DanpungStandard.simpleFork() || s==null
                || s.query(770,bits(s.scope==guidanceScope,!guidanceDisabled,sameOwner(value)),
                        s.turn[PROJECTION],icon,0)!=1
                || !DanpungMainOwner.ownsActive(DanpungMainOwner.CP))return icon;
        try {
            if (s.cluster==null || s.cluster.get()==null || s.cluster.get()!=clusterOf(value)
                    || !same(s,facts(value,component,route))) return icon;
            int[] row={icon,s.turn[DM],s.turn[SHAPE],s.turn[DIRECTION],0};
            return DLanesBridge.guidance(70,row,0,2)==1 ? row[0] : icon;
        } catch (Throwable unavailable) { return icon; }
    }

    /** Only the OEM return is evidence of delivery. Take the lane and
     * turn monitors separately. A newer session can retire either record. */
    public static void extraSent(Object cluster,byte[] frame) {
        if(frame==null || frame.length==0)return;
        int code=frame[0]&255;
        if(code==0xf2)DanpungResend.returnedCp(cluster,frame);
        synchronized(DanpungCpTurn.class) {
            State s=current;
            if(s==null || s.has(RESET) || s.cluster==null || s.cluster.get()!=cluster)return;
            if(code==0xf1 || code==0xf2)
                s.written(code,code==0xf1?DanpungLane.lanes(frame):frame.length);
        }
    }

    public static synchronized void distanceSent(Object cluster) {
        State s=current;
        if (s!=null && !s.has(RESET) && s.cluster!=null && s.cluster.get()==cluster)
            s.written(2, 0);
    }
    private static boolean mayExpire(Object v,State s,java.util.concurrent.Callable<Boolean> guard)throws Exception {
        return s!=null && s==routeReceipt(v) && Boolean.TRUE.equals(guard.call())
                && s==current && laneClearAllowed(v) && s==routeReceipt(v);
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
            State s=current;
            if (guard==null || receipt!=s || !mayExpire(value,s,guard)) return true;
            clearTables();
            stepLast = decisionLast = null;
            DanpungCpStandard.clearOwnerProgress(value);
            if (s!=current) return true;
            Object cluster = s.cluster.get();
            DanpungResend.session(DanpungGuide.CP);
            // In distance-only mode the HUD distance is the final proof of
            // ownership. Retire acknowledged lanes before dropping that proof.
            // Rust orders only the outputs held by this receipt. An OEM
            // callback can replace the owner even on this same Java thread.
            for (int remaining = 5; remaining > 0; remaining--) {
                if (!mayExpire(value,s,guard)) return true;
                int plan = s.query(604,0,0,0,0);
                if (plan < 0) return true;
                if (plan == 0) break;
                int slot = plan & 31;
                if (slot == LANE) {
                    byte[] neutral = new byte[81];
                    neutral[0] = (byte)241;
                    DanpungStandard.writeList(cluster,neutral,false);
                    if (s != current) return true;
                    if (s.event(EXPIRE_SLOT,plan,0,0,0)<0) return true;
                    if ((plan & 32) != 0) {
                        if (!mayExpire(value,s,guard)) return true;
                        DanpungLane.cpClear(cluster, neutral);
                    }
                } else if (slot == MAIN) {
                    int status = DCarPlayBridge.clearTbt(cluster);
                    if (s != current) return true;
                    if (status < 0) {
                        s.event(EXPIRE_SLOT,plan,status,0,0);
                        return true;
                    }
                    if (status > 0) {
                        Method call = DanpungStandard.localClearTarget(cluster);
                        if (!mayExpire(value,s,guard)) return true;
                        DanpungStandard.clearLocally(call, cluster);
                    }
                    if (!mayExpire(value,s,guard)) return true;
                    if (s.event(EXPIRE_SLOT,plan,status,0,0)<0) return true;
                    if (s.destination != null) s.destination.cleared = true;
                    break;
                } else {
                    blankAuxiliary(Integer.numberOfTrailingZeros(slot),value,cluster);
                    if (s != current) return true;
                    if (s.event(EXPIRE_SLOT,plan,0,0,0)<0 || (plan&64)!=0) return true;
                }
                if (s != current) return true;
            }
            if (s.apply(EXPIRE_ALL)<0) return true;
            if (!s.has(GIVE_UP)) mainCleared(s);
            if (current!=s) return true;
            DanpungJunction.blank(value);
            if (current!=s) return true;
            DanpungGuide.cpDistanceInvalidate(cluster);
            DanpungLane.cpClear(cluster,null);
            if (current!=s) return true;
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
        // A route may stop while still waiting for its first visible maneuver.
        // Purge only its pending work even if another owner has the display.
        clearWaitingOwner(value);
        State original=current;
        if (original != null && original.query(605,
                bits(owner != null && owner.get() != null, sameOwner(value),
                    original.destination != null && original.destination.receipt != null),0,0,0)!=1) return false;
        try { 
            DanpungJunction.blank(value);
        } catch (Throwable ignored) { }
        try { 
            if (current!=original) return false;
            DanpungResend.blank(DanpungGuide.CP);
        } catch (Throwable ignored) { }
        try {
            if (current!=original) return false;
            boolean mainOk = DanpungMainOwner.canClear(DanpungMainOwner.CP);
            boolean laneOk = laneClearAllowed(value);
            if (!mainOk || !laneOk) {
                retire(value);
                return false;
            }
            if (sameOwner(value) && current != null) {
                if (current.apply(RELEASE)<0) return false;
                // This precedes the OEM sendHudBlank body which clears F1,
                // F2 and the HUD distance itself. The main and trip must still
                // have both been successfully cleared by this point.
                Destination d = current.destination;
                if (d != null) d.blanking = true;
                try { clearSlots(value,original,SystemClock.elapsedRealtime(),false); }
                finally { if (d != null) d.blanking = false; }
            }
            if (current!=original) return false;
            DanpungStandard.releaseHold(); 
            return true;
        } catch (Throwable ignored) { return true; }
    }

    private static int retired; // outputs given up without a clear, for the tunnelhud record only

    private static void retire(Object value) {
        retired++;
        if (TUNNEL.matches(value)) TUNNEL.cancel();
        if (sameOwner(value) && current != null) {
            current.reusedFormat = null;
            current.apply(RETIRE);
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

    private static int clearPlan(State s,int event,int slot,long now) {
        return s.event(event,slot,s.destination!=null && s.destination.blanking?1:0,now,0);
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
        if (!sameOwner(value) || current == null || current.scope != guidanceScope || !current.has(PENDING)) return;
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

    private static void clearOwnedTurnOutputs(Object value,int comp,Object activeMsg) {
        State s=current;
        if (!sameOwner(value) || s==null || s.scope!=guidanceScope || !s.has(DISTANCE|HUD|MAIN|TRIP)) return;
        if (comp>=0 && s.component>=0 && s.component!=comp) return;
        if (alreadyClearedForMsg(s,activeMsg) || !retryGuardAllows() || s!=current) return;
        if (TUNNEL.matches(value)) TUNNEL.cancel();
        s.reusedFormat=null;
        Object cluster=verifiedOwnedCluster(value);
        if (cluster==null || current!=s) return;
        if (s.event(BEGIN_CLEAR,activeMsg!=null?1:0,0,0,0)<0) return;
        long now=SystemClock.elapsedRealtime();
        blankTurnCache();
        DanpungGuide.cpDistanceInvalidate(cluster);
        try { DanpungJunction.blank(value); } catch (Throwable ignored) { }
        if (current==s) clearSlots(value,s,now,true);
    }

    // The OEM method names and argument types stay at the reflection boundary.
    private static void blankAuxiliary(int slot,Object value,Object cluster) throws Exception {
        Class<?> c=cluster.getClass();
        if (slot==0) {
            DanpungStandard.hudRange(cluster, 0, 0, 0);
        } else if (slot==1) {
            resetHudCache(value);
            DanpungStandard.writeList(cluster,new byte[]{(byte)242,0},true);
        } else if (slot==3) {
            c.getMethod("updateTBTSubInfo",Float.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE,
                    Integer.TYPE,Integer.TYPE,Float.TYPE,Integer.TYPE,Integer.TYPE)
                    .invoke(cluster,0f,-1,0,0,0,0,0,0f,-1,0);
        } else throw new IllegalArgumentException();
    }

    private static boolean clearing(State s) {
        return s==current && retryGuardAllows() && s==current;
    }

    private static void clearSlots(Object value,State s,long now,boolean includeHud) {
        if (!sameOwner(value) || s==null || !clearing(s)) return;
        s.reusedFormat=null;
        DanpungGuide.cpDistanceInvalidate(clusterOf(value));
        for (int slot=includeHud?0:2;slot<4;slot++) {
            if (!clearing(s)) return;
            if (clearPlan(s,0,slot,now)!=1) continue;
            Object cluster=verifiedOwnedCluster(value);
            if (cluster==null || !clearing(s)) return;
            int event=1;
            try {
                if (slot==2) {
                    int status=DCarPlayBridge.clearTbt(cluster);
                    if (status>0) {
                        Method call=DanpungStandard.localClearTarget(cluster);
                        if (!clearing(s) || verifiedOwnedCluster(value)!=cluster || !clearing(s)) return;
                        DanpungStandard.clearLocally(call,cluster);
                    } else if (status<0) event=3;
                } else blankAuxiliary(slot,value,cluster);
            } catch (Throwable failed) {
                if (slot>=2) DanpungCpInput.stop(7,2);
                event=2;
            }
            // An uncertain write is terminal even if the guard expires in transit.
            // It can retire this receipt, never the replacement or its timers.
            if (s!=current) return;
            if (event!=3) {
                if (!clearing(s)) return;
                if (slot==2 && !DanpungMainOwner.canClear(DanpungMainOwner.CP)) {
                    if (s==current) retire(value);
                    return;
                }
            }
            int action=clearPlan(s,event,slot,now);
            if (action<0) { if (s==current) retire(value); return; }
            if ((action&16)!=0) blankTurnCache();
            if ((action&32)!=0) {
                if (s.destination!=null) s.destination.cleared=true;
                DanpungStandard.tbtCp(0,0,0f,0f,-1,0,0,0,-1);
                if (s!=current) return;
                DanpungStandard.releaseHold();
            }
        }
        if (!clearing(s)) return;
        int plan=clearPlan(s,4,includeHud?1:0,now);
        if (plan<0) return;
        if ((plan&2)!=0 && DanpungMainOwner.canClear(DanpungMainOwner.CP) && s==current) mainCleared(s);
        if (!includeHud || !clearing(s)) return;
        int delay=plan>>>8;
        if (delay!=0) try {
            DanpungProjectionOwner.scheduleClearRetry(value,delay);
        } catch (Exception unavailable) { }
    }

    private static String safeStringField(Object object, String name) {
        try {
            Object value = field(object, name);
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static synchronized boolean renewal(int[] key) {
        State s = current;
        if (s == null) return false;
        int plan=s.query(606,bits(owner!=null&&owner.get()!=null,s.maneuver!=null),s.turn[ROUTE],0,0);
        if (plan <= 0) return false;
        boolean known = plan == 2;
        key[0] = known ? 1 : 0;
        key[1] = known ? s.component : 0;
        key[2] = known ? s.index : 0;
        key[3] = known ? s.turn[DM] : 0;
        key[4] = 0;
        return true;
    }

    private static int admitComponent(Object u, Integer id, Object route, Object msg, Object token, int selected) {
        boolean reject = Boolean.FALSE.equals(token);
        int state = -1, index = -1;
        boolean readable = false;
        if (!reject && route != null) {
            DanpungCpStandard.clearTurnHandoff(route);
            try {
                state = integer(route, "aR");
                index = head(field(route, "bd"));
                readable = true;
            } catch (Throwable ignored) { }
        }
        boolean prior = readable && sameArrival(u,id,token);
        int plan = WirelessPolicy.decide(808,bits(route != null,reject,readable,prior,
                prior && DanpungMainOwner.explicitArrival()),state,index,selected);
        if (plan <= 0) return -1;
        if ((plan & 64) != 0) restoreOrMarkUnapprovedBd(u,id,route,msg);
        if ((plan & 8) != 0) {
            current.arrivalTicket = null;
            current.wiredArrival = null;
        }
        if ((plan & 1) != 0) forgetStep(id);
        if ((plan & 2) != 0) APPROVED_INDEX.remove(id);
        if ((plan & 4) != 0) DanpungCpStandard.clearRouteProgress(route);
        if ((plan & 16) == 0) return -1;
        boolean explicit = (plan & 32) != 0;
        if (!approveIndex(u,id,route,index,explicit)) {
            forgetStep(id);
            DanpungCpStandard.clearExactDistance(route);
            ApprovedIndex active = APPROVED_INDEX.get(id);
            if (active == null) return -1;
            boolean refresh = !active.refreshSent && token != NO_OWNER_CLASS;
            active.refreshSent = true;
            return refresh ? -2 : -1;
        }
        DanpungCpStandard.bindRouteContext(u,route,guidanceScope,token,explicit,index);
        return index;
    }

    private static void forgetStep(Integer id) {
        WAITING.remove(id);
        LAST_DIST.remove(id);
    }

    /** Match 0x5201 to the first following 0x5202 for every active component. */
    public static void routeUpdated(Object u, Object msg) {
        boolean needRefresh = false;
        try {
            Object token = u == null ? null : captureRouteToken(u, msg);
            if (u != null && (isCurrentDispatchLaneOnly() || LANE_ONLY_TOKEN.equals(token))) return;
            synchronized (DanpungCpTurn.class) {
                if (u == null) {
                    clearTables();
                    DanpungCpStandard.clearAllProgress();
                    return;
                }
                if (token == null) {
                    clearWaitingOwner(u);
                    return;
                }
                if (!Boolean.FALSE.equals(token) && sameOwner(u) && current != null && current.destination != null
                        && current.destination.message.get() != msg) {
                    current.destination = null;
                    DanpungMainOwner.cancelCp();
                }
                if (!guidanceAllowed() || !DanpungCpStandard.policyReady()) {
                    clearTables();
                    DanpungCpStandard.clearProgressAndLegs();
                    return;
                }
                Object table = routeTable(u);
                if (!(table instanceof Map)) return;
                Map<?,?> routes = (Map<?,?>)table;
                Object maneuvers = null;
                try { maneuvers = field(u,"Am"); } catch (Throwable ignored) { }
                int[][] selection = DanpungCpRoute.selectors(msg,13);
                if (selection == null && !Boolean.FALSE.equals(token)) return;
                int selected = selection == null ? -1 : head(selection[1]);
                long now = SystemClock.elapsedRealtime();
                for (Integer compId : components(selection == null ? null : selection[0], routes)) {
                    Object route = routes.get(compId);
                    int targetIndex = admitComponent(u,compId,route,msg,token,selected);
                    if (targetIndex == -2) needRefresh = true;
                    if (targetIndex < 0) continue;
                    Object maneuver = get(get(maneuvers,compId),targetIndex);
                    boolean hasManeuver = isManeuverApprovedForToken(maneuver, token);
                    int kind = distanceKind(u, compId, route, token, targetIndex, msg, selected == targetIndex, false,
                            hasManeuver ? maneuver : null);
                    DanpungCpStandard.clearTurnHandoff(route);
                    RouteDistanceStamp stamp = LAST_DIST.get(compId);
                    PendingManeuver p = WAITING.get(compId);
                    int pending = p == null || stamp == null ? 0 : bits(p.owner.get()==u, p.scope==guidanceScope,
                            p.route.get()==route, sameToken(p.token,token), p.index==targetIndex,
                            p.dist==stamp.verifiedMeters, p.refreshSent);
                    boolean moved = sameOwner(u) && current != null && current.scope == guidanceScope
                            && current.component == compId.intValue() && current.index != targetIndex;
                    int plan = WirelessPolicy.decide(582,kind,bits(moved,hasManeuver,
                            stamp==null || stamp.refreshSent,token!=NO_OWNER_CLASS), pending,0,
                            now,p==null?0:p.firstAtMs);
                    if (plan < 0) continue;
                    if ((plan & 4) != 0) clearOwnedTurnOutputs(u, compId.intValue(), msg);
                    if ((plan & 1) != 0) WAITING.remove(compId);
                    if ((plan & 2) != 0) DanpungGuide.cpDistanceInvalidate(clusterOf(u));
                    if ((plan & 8) != 0) needRefresh = true;
                    if (stamp == null) continue;
                    if ((plan & 16) != 0) stamp.refreshSent = true;
                    if ((plan & 32) != 0) WAITING.put(compId, new PendingManeuver(u, guidanceScope, route,
                            token, targetIndex, stamp.verifiedMeters, stamp.atMs));
                    if ((plan & 64) != 0 && p != null) p.latestAtMs = stamp.atMs;
                    if ((plan & 128) != 0 && p != null) p.refreshSent = true;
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
            int[][] selection=DanpungCpRoute.selectors(msg,1);
            if (selection==null || selection[1]==null) return;
            int msgIndex=selection[1][0];
            int[] ids=selection[0];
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
            long now = SystemClock.elapsedRealtime();
            for (Map.Entry<Integer, PendingManeuver> entry : WAITING.entrySet()) {
                Integer compId = entry.getKey();
                PendingManeuver p = entry.getValue();
                if (p != null && WirelessPolicy.decide(583,
                        bits(p.owner.get() == u, p.scope == guidanceScope, am.get(compId) != null),
                        0, msgIndex, p.index, now, p.latestAtMs) == 1) {
                    am.put(compId, new LinkedHashMap<Object, Object>());
                }
            }
        } catch (Throwable ignored) { }
    }

    // Local to one dispatch. The OEM call for component A can invalidate B
    // without changing B's integer index or its route object.
    private static final class Ready {
        final Integer id;
        final Object route, detail;
        final PendingManeuver pending;
        final RouteDistanceStamp distance;

        Ready(Integer id, Object route, Object detail, PendingManeuver pending) {
            this.id = id;
            this.route = route;
            this.detail = detail;
            this.pending = pending;
            this.distance = LAST_DIST.get(id);
        }
    }

    private static int checkReady(Ready item,Object u) throws Exception {
        PendingManeuver p = item.pending;
        Integer id=item.id;
        Object route=item.route, detail=item.detail;
        Object routes = routeTable(u);
        RouteDistanceStamp s = LAST_DIST.get(id);
        Object liveOwner = owner == null ? null : owner.get();
        int flags = bits(guidanceAllowed(), p.scope == guidanceScope,
                current == null || current.scope != guidanceScope || liveOwner == null || liveOwner == u,
                routes instanceof Map && ((Map<?,?>)routes).get(id) == route,
                integer(route,"aR") > 0, head(field(route,"bd")) == p.index,
                detail != null && lookupManeuver(u,id,p.index) == detail, s != null && s == item.distance,
                s != null && s.owner.get() == u, s != null && s.route.get() == route,
                s != null && s.scope == p.scope,
                s != null && s.index == p.index && sameToken(s.token,p.token),
                s != null && s.displayConsistent);
        int plan = WirelessPolicy.decide(585,flags,s==null?0:s.projectedKind,
                s==null?-1:s.verifiedMeters,0,SystemClock.elapsedRealtime(),p.latestAtMs);
        if (plan == 3 && s != null) DanpungCpStandard.noteStampDisplayOverride(route,s.verifiedMeters);
        return plan;
    }

    /** After u.d(msg) on 0x5202: release lock before invoking u.a(compId, route) for one-shot waiting matches. */
    public static void afterManeuver(Object u, Object msg) {
        List<Ready> ready = null;
        boolean needRefresh = false;
        try {
            if (u == null || !isManeuverApproved(u, msg)) return;
            int[][] selection=DanpungCpRoute.selectors(msg,1);
            if (selection==null || selection[1]==null) return;
            int msgIndex=selection[1][0];
            int[] ids=selection[0];

            synchronized (DanpungCpTurn.class) {
                if (!guidanceAllowed()) return;
                Object alObj = field(u, "Al");
                Object amObj = field(u, "Am");
                if (!(alObj instanceof Map) || !(amObj instanceof Map)) return;
                Map<?, ?> al = (Map<?, ?>) alObj;
                Map<?, ?> am = (Map<?, ?>) amObj;

                List<Integer> candidates = components(ids, am);
                String[] instruction = new String[1];
                int items = DanpungCpRoute.maneuverItems(msg, instruction);
                // 0 is an absent field. The low 17 bits carry item 12 plus one.
                int linked = items < 0 ? -1 : (items & 0x1ffff) - 1;
                Junction name = junction((items >> 17) - 1, instruction[0]);
                Object stamp = captureManeuverDispatchStamp();
                long now = SystemClock.elapsedRealtime();
                for (int i = 0; i < candidates.size(); i++) {
                    Integer compId = candidates.get(i);
                    Object parsed = get(am.get(compId),msgIndex);
                    bindJunction(parsed, name);
                    noteLaneLink(parsed, linked);
                    if (stamp != null) DanpungCpStandard.recordManeuverStamp(parsed, stamp);
                    PendingManeuver p = WAITING.get(compId);
                    if (p == null) continue;
                    Object route = al.get(compId);
                    int state = safeIntField(route,"aR",-1);
                    int index = route == null ? -1 : routeHead(route);
                    int facts = bits(p.owner.get()==u, p.scope==guidanceScope && !guidanceDisabled,
                            false, route!=null && route==p.route.get(), index==msgIndex, parsed!=null);
                    int plan = WirelessPolicy.decide(584, facts, state, msgIndex, p.index, now, p.latestAtMs);
                    if (plan <= 0) continue;
                    WAITING.remove(compId);
                    if ((plan & 2) != 0) needRefresh = true;
                    if ((plan & 4) != 0) {
                        if (ready == null) ready = new ArrayList<Ready>();
                        ready.add(new Ready(compId,route,parsed,p));
                    }
                }
            }
            if (needRefresh) requestRouteRefresh(u);
            if (ready == null) return;
            Method m = u.getClass().getDeclaredMethod("a", Integer.class, Object.class);
            m.setAccessible(true);
            for (Ready item : ready) {
                if (!isRouteTokenValid(u,item.pending.token)) continue;
                try {
                    int plan;
                    synchronized (DanpungCpTurn.class) { plan = checkReady(item,u); }
                    if (plan == 2) requestRouteRefresh(u);
                    else if (plan == 1 || plan == 3) m.invoke(u,item.id,item.route);
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) {
        } finally {
            clearManeuverMessageToken(u, msg);
        }
    }
}
