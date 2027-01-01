package kr.danpung;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import android.os.SystemClock;
import kr.danpung.usbexisting.WirelessPolicy;

public final class DanpungCpStandard implements DanpungGuide.CpDistance {
    // d-wireless/tbt_session owns route transitions. Weak references, OEM
    // text identity and reflection remain on this synchronized adapter.
    private static final int RESET = 0, BEGIN = 1, TRIP = 2, STAMP = 3, DISPLAY = 4,
            BOUNDS = 5, STORE = 6, TAKE = 7, PREPARE = 8, INIT = 9, RAW = 10,
            MATCH = 11, BIND = 12, LEG = 13, VERIFIED = 14, STALE = 15;
    private static void reserve(WeakHashMap<?,?> map, Object key) {
        if (WirelessPolicy.decide(682,map.size(),map.containsKey(key) ? 1 : 0) != 0)
            map.clear();
    }
    private static Object maneuverStampOverflowScope;
    private static final WeakHashMap<Object, Integer> DISTANCE = new WeakHashMap<Object, Integer>();
    private static final WeakHashMap<Object, Integer> ANGLE = new WeakHashMap<Object, Integer>();
    private static final WeakHashMap<Object, Object> MANEUVER_STAMP = new WeakHashMap<Object, Object>();
    private static final WeakHashMap<Object, Leg> LEGS = new WeakHashMap<Object, Leg>();
    private static final WeakHashMap<Object, Progress> PROGRESS = new WeakHashMap<Object, Progress>();
    private static final WeakHashMap<Object, Boolean> ROUTE_BEGIN_SEEN = new WeakHashMap<Object, Boolean>();
    private static long nextLegSeq = 1L;

    private static final class Leg {
        // 타입은 private으로 유지하고 Java 7 대상 빌드의 생성자 접근용 합성 클래스를 피한다.
        Leg() { }

        int meters;
        long at;
        long seq;
        Object arrivalScope;
        Object arrivalToken;
        WeakReference<Object> ownerRef;
        Object boundScope;
        Object boundToken;
    }

    private static final class Progress {
        // tbt_session.rs owns the 18 route and 16 progress words.
        // Slots 34..38 are raw DK, DO, DQ, component and DM facts.
        static final int WORDS = 39;
        final int[] row = new int[WORDS];
        Progress() { apply(INIT,0,0); }
        int apply(int action, int value, int flags) {
            return (int)WirelessPolicy.evaluate(65,action,value,flags,row,0,0);
        }
        WeakReference<Object> ownerRef;
        Object scope;
        Object token;
        WeakReference<Object> handoffOwner;
        String handoffDisplay;
    }

    private DanpungCpStandard() { }

    // V039·V040 DiPO는 cpTbtRaw 직전에 prepareDistance를 호출한다. 초기화 전에는 거리 기록이 없다.
    static {
        DanpungGuide.cpDistance = new DanpungCpStandard();
    }

    @Override public int meters(Object route) {
        return exactMeters(route);
    }

    private static boolean sameToken(Object a, Object b) {
        return a == b || (a instanceof String && a.equals(b));
    }

    private static void forget(Progress p) {
        p.handoffOwner = null;
        p.handoffDisplay = null;
    }

    private static void applyAndForget(Progress p, int action, int value) {
        if (p == null) return;
        p.apply(action,value,0);
        forget(p);
    }

    private static Progress create(Object route) {
        reserve(PROGRESS,route);
        Progress p = new Progress();
        PROGRESS.put(route,p);
        return p;
    }

    private static Progress entry(Object route) {
        Progress p = PROGRESS.get(route);
        return p != null ? p : create(route);
    }

    // Only used by callers that run the detail parser after its Handler explicitly refused it.
    // Keep the approved ticket, but require the original turn fields until another detail is approved.
    private static final class GuardedManeuver {
        final Object ticket;
        final int[] fields;
        final Object display;
        private static final String[] NAMES = {"DK", "DM", "DR", "DS", "DU", "DO", "DQ"};

        GuardedManeuver(Object ticket, Object maneuver) {
            this.ticket = ticket;
            int[] values = new int[NAMES.length];
            Object label = null;
            try {
                for (int i = 0; i < NAMES.length; i++) values[i] = integer(maneuver, NAMES[i]);
                label = field(maneuver, "DP");
            } catch (Exception unreadable) { values = null; }
            fields = values;
            display = label instanceof String ? label : null;
        }

        boolean intact(Object maneuver) {
            if (fields == null) return false;
            try {
                for (int i = 0; i < NAMES.length; i++) if (fields[i] != integer(maneuver, NAMES[i])) return false;
                Object label = field(maneuver, "DP");
                return display == null ? label == null : display.equals(label);
            } catch (Exception unreadable) { return false; }
        }
    }

    static synchronized void guardRejectedManeuver(Object maneuver) {
        Object ticket = MANEUVER_STAMP.get(maneuver);
        if (ticket != null && !(ticket instanceof GuardedManeuver) && !DanpungCpTurn.isRejectedSubscriptionStamp(ticket)) {
            MANEUVER_STAMP.put(maneuver, new GuardedManeuver(ticket, maneuver));
        }
    }

    // One weak-map read under the same monitor as field snapshots and eviction.
    static synchronized int stampEvidence(Object maneuver, Object token) {
        Object stored = MANEUVER_STAMP.get(maneuver);
        Object stamp = ticketOf(stored);
        boolean intact = !(stored instanceof GuardedManeuver) || ((GuardedManeuver)stored).intact(maneuver);
        return WirelessPolicy.bits(stamp!=null, DanpungCpTurn.isRejectedSubscriptionStamp(stamp),
                stamp!=null && intact, stamp!=null && sameToken(stamp,token),
                stamp==null && maneuverStampOverflowScope!=null
                        && isManeuverStampOverflowed(DanpungCpTurn.currentGuidanceScope()));
    }

    private static Object ticketOf(Object stored) {
        return stored instanceof GuardedManeuver ? ((GuardedManeuver) stored).ticket : stored;
    }

    static synchronized void recordManeuverStamp(Object maneuver, Object stamp) {
        if (maneuver == null || stamp == null) return;
        Object existing = MANEUVER_STAMP.get(maneuver);
        if (existing == stamp) return;
        int flags = WirelessPolicy.bits(existing != null, DanpungCpTurn.isRejectedSubscriptionStamp(stamp),
                existing != null && DanpungCpTurn.isRejectedSubscriptionStamp(ticketOf(existing)));
        long plan = WirelessPolicy.evaluate(893,1,flags,0,null,MANEUVER_STAMP.size(),0);
        if (plan <= 0) return;
        if (plan == 2) {
            guardRejectedManeuver(maneuver);
            return;
        }
        if (plan == 3) {
            Object live = DanpungCpTurn.captureLiveSubscriptionStamp();
            boolean rejectedLive = DanpungCpTurn.isRejectedSubscriptionStamp(live);
            Object evict = null;
            for (Map.Entry<Object, Object> entry : MANEUVER_STAMP.entrySet()) {
                Object key = entry.getKey();
                if (key == null) continue;
                if (evict == null) evict = key;
                if (ticketOf(entry.getValue()) != live || rejectedLive) {
                    evict = key;
                    break;
                }
            }
            // A stale key can still be held by OEM Am. Its missing stamp must also fail closed.
            if (evict != null) {
                maneuverStampOverflowScope = DanpungCpTurn.currentGuidanceScope();
                MANEUVER_STAMP.remove(evict);
            }
        }
        MANEUVER_STAMP.put(maneuver, stamp);
    }

    static synchronized boolean isManeuverStampOverflowed(Object scope) {
        int flags = WirelessPolicy.bits(maneuverStampOverflowScope != null, maneuverStampOverflowScope == scope,
                maneuverStampOverflowScope != null && scope == DanpungCpTurn.currentGuidanceScope());
        return WirelessPolicy.evaluate(893,2,flags,0,null,0,0) == 1;
    }

    static synchronized Object maneuverStamp(Object maneuver) {
        return ticketOf(MANEUVER_STAMP.get(maneuver));
    }

    private static Object stampParsedManeuver(Object maneuver) {
        Object stamp = DanpungCpTurn.captureManeuverDispatchStamp();
        if (stamp != null) recordManeuverStamp(maneuver, stamp);
        return stamp;
    }

    static synchronized boolean isStampIncompatibleWithProgress(Object route, int stampMeters,
                                                               String savedBb, int savedBc) {
        Progress p = route == null ? null : PROGRESS.get(route);
        if (p == null) return false;
        int unit = savedBb == null ? -1 : savedBc;
        long digits = stampMeters < 0 && unit >= 0 ? DanpungCpRoute.decimal(savedBb) : -1;
        return WirelessPolicy.evaluate(65, STALE, stampMeters, unit, p.row, digits, 0) != 0;
    }

    /**
     * The derived leg of this exact (component, index) was invalidated only by a 0x5201 trip discontinuity
     * (rounded total crossing the leg or rebounding). The turn itself is unchanged; only its distance is unknown.
     */
    static synchronized boolean isDerivedTripOverrun(Object route, int component, int index) {
        Progress p = route == null ? null : PROGRESS.get(route);
        return p != null && p.apply(BOUNDS,component,index) == 3;
    }

    static synchronized void distanceBounds(Object route, int component, int index, int[] io) {
        Progress p = route == null ? null : PROGRESS.get(route);
        if (p == null) return;
        io[23] = p.row[0];
        io[24] = p.apply(BOUNDS,component,index);
    }

    static synchronized void clearAllProgress() {
        MANEUVER_STAMP.clear();
        maneuverStampOverflowScope = null;
        clearProgressAndLegs();
    }

    static synchronized void clearProgressAndLegs() {
        PROGRESS.clear();
        LEGS.clear();
    }

    static boolean retire(WeakReference<Object> ref, Object owner, boolean unbound) {
        Object live = ref == null ? null : ref.get();
        int facts = WirelessPolicy.bits(ref != null, live != null, live == owner, unbound);
        return WirelessPolicy.evaluate(893,3,facts,0,null,0,0) == 1;
    }

    private static void purge(Map<?, ?> bindings, Object owner) {
        for (Iterator<?> it = bindings.values().iterator(); it.hasNext();) {
            Object item = it.next();
            boolean progress = item instanceof Progress;
            if (item == null || retire(progress ? ((Progress)item).ownerRef
                    : ((Leg)item).ownerRef, owner, progress)) it.remove();
        }
    }

    static synchronized void clearOwnerProgress(Object owner) {
        if (owner == null) { clearAllProgress(); return; }
        purge(PROGRESS, owner);
        purge(LEGS, owner);
        if (LEGS.isEmpty()) return;
        try {
            Object all = field(owner, "Am");
            if (!(all instanceof Map)) return;
            for (Object component : ((Map<?, ?>)all).values()) {
                if (!(component instanceof Map)) continue;
                for (Object maneuver : ((Map<?, ?>)component).values()) {
                    Leg leg = LEGS.get(maneuver);
                    if (leg != null && retire(leg.ownerRef, owner, true)) LEGS.remove(maneuver);
                }
            }
        } catch (Throwable unavailable) { }
    }

    static synchronized void clearTurnHandoff(Object route) {
        if (route == null) return;
        applyAndForget(PROGRESS.get(route),RESET,0);
    }

    static synchronized void clearRouteProgress(Object route) {
        if (route == null) return;
        PROGRESS.remove(route);
    }

    private static Progress bind(Object owner, Object route, Object scope, Object token,
                                 boolean explicitList, int index, boolean turn) {
        Progress p = PROGRESS.get(route);
        if (p == null) {
            if (turn) return null;
            p = create(route);
        }
        int flags = WirelessPolicy.bits(scope != null, p.scope != null,
                (p.ownerRef == null ? null : p.ownerRef.get()) == owner, p.scope == scope,
                sameToken(p.token,token),turn,explicitList);
        int plan = p.apply(BIND,index,flags);
        if (plan <= 0) { PROGRESS.remove(route); return null; }
        if (plan == 2) forget(p);
        if (scope != null) {
            p.ownerRef = new WeakReference<Object>(owner);
            p.scope = scope;
            p.token = token;
        }
        return p;
    }

    static synchronized void bindRouteContext(Object owner, Object route, Object scope, Object token,
                                              boolean explicitList, int routeIndex) {
        if (owner != null && route != null)
            bind(owner,route,scope,token,explicitList,routeIndex,false);
    }

    static synchronized boolean hasRouteBegin(Object route) {
        return route != null && Boolean.TRUE.equals(ROUTE_BEGIN_SEEN.get(route));
    }

    static synchronized void commitDisplay(Object route, int plan, int meters) {
        if (route == null) return;
        if ((plan & 256) != 0) DISTANCE.remove(route);
        int command = (plan >>> 4) & 7;
        if (command == 0) return;
        Progress p = command == 4 ? PROGRESS.get(route) : entry(route);
        if (p != null) p.apply(STAMP, meters, plan);
    }

    static synchronized void clearExactDistance(Object route) {
        if (route != null) DISTANCE.remove(route);
    }

    static synchronized void noteCurrentDisplayValidity(Object route, boolean validDisplay) {
        if (route != null) entry(route).apply(DISPLAY,-1,validDisplay ? 1 : 0);
    }

    static synchronized void noteStampDisplayOverride(Object route, int verifiedMeters) {
        if (route != null) entry(route).apply(DISPLAY,verifiedMeters,0);
    }

    public static synchronized void routeBegin(Object route) {
        if (!DanpungCpTurn.isCurrentDispatchLaneOnly()) clearRouteBeginState(route);
    }

    private static void clearRouteBeginState(Object route) {
        try {
            if (route != null) {
                reserve(ROUTE_BEGIN_SEEN,route);
                ROUTE_BEGIN_SEEN.put(route, Boolean.TRUE);
            }
            DISTANCE.remove(route);
            applyAndForget(PROGRESS.get(route),BEGIN,0);
        } catch (Throwable ignored) { }
    }

    public static synchronized void routeReset(Object route) {
        clearRouteBeginState(route);
        PROGRESS.remove(route);
    }

    /** The 0x5201 trip total can measure progress within one selected leg. */
    public static synchronized void rawTrip(Object route, int meters) {
        if (route == null) return;
        applyAndForget(entry(route),TRIP,meters);
    }

    // routeBegin clears this for every real update. A carried OEM field or a
    // previously derived leg cannot certify the last distance of an entire trip.
    static synchronized boolean tripMatches(Object route, int meters) {
        Progress p = PROGRESS.get(route);
        return p != null && p.apply(MATCH,meters,0) == 1;
    }

    /** Raw per-maneuver distance, captured while parsing that maneuver's own 0x5202. */
    public static synchronized void rawLeg(Object maneuver, int meters) {
        if (maneuver == null) return;
        Object stamp = stampParsedManeuver(maneuver);
        Object arrivalTok = stamp != null ? stamp : DanpungCpTurn.captureLiveSubscriptionStamp();
        if (DanpungCpTurn.isRejectedSubscriptionStamp(arrivalTok)) return;
        for (Progress p : PROGRESS.values()) applyAndForget(p,RESET,0);
        if (meters <= 0) { LEGS.remove(maneuver); return; }
        reserve(LEGS,maneuver);
        Leg leg = new Leg();
        leg.meters = meters;
        leg.at = SystemClock.elapsedRealtime();
        leg.seq = WirelessPolicy.evaluate(893,0,0,0,null,nextLegSeq,0);
        if (leg.seq <= 0) { LEGS.remove(maneuver); return; }
        nextLegSeq = leg.seq;
        leg.arrivalScope = DanpungCpTurn.currentGuidanceScope();
        leg.arrivalToken = arrivalTok;
        LEGS.put(maneuver, leg);
    }

    // 0x5202 DO is in metres even when its display uses kilometres. This
    // evidence may veto stale item 10, never synthesize a distance by itself.
    static synchronized int freshLegMeters(Object owner, Object maneuver, Object scope, Object token, int storedMeters) {
        Leg l = LEGS.get(maneuver);
        if (l == null) return -1;
        int identity = WirelessPolicy.bits(l.arrivalScope == scope, l.arrivalToken == null,
                sameToken(l.arrivalToken,token), l.boundScope == null,
                l.boundScope == scope, sameToken(l.boundToken,token),
                l.ownerRef != null && l.ownerRef.get() != owner);
        return policy(92, l.meters, storedMeters, identity, 0,
                SystemClock.elapsedRealtime(), l.at) == 1 ? l.meters : -1;
    }

    static synchronized long legSeq(Object maneuver) {
        if (maneuver == null) return -1L;
        Leg leg = LEGS.get(maneuver);
        return leg != null ? leg.seq : -1L;
    }

    /** Turn-gate derived-leg evaluation; stores a one-shot handoff consumed by prepareDistance(). */
    static synchronized int resolveDistanceForTurn(Object owner, Object component, Object route,
                                                   Object scope, Object token, boolean explicitList) {
        if (owner == null || !(component instanceof Integer) || route == null
                || exactMeters(route) >= 0) return -1;
        int routeIndex = -1;
        try {
            Object bdObj = field(route, "bd");
            if (bdObj instanceof int[] && ((int[]) bdObj).length > 0) routeIndex = ((int[]) bdObj)[0];
        } catch (Throwable ignored) { }
        Progress p = bind(owner,route,scope,token,explicitList,routeIndex,true);
        int result = computePrepareDistanceLocked(owner, component, route, true);
        if (p != null && result >= 0 && PROGRESS.get(route) == p)
            transfer(p,owner,component,route,STORE,result);
        return result;
    }

    static synchronized boolean hasVerifiedDerivedDistance(Object owner, Object route,
                                                           Object scope, Object token) {
        if (route == null) return false;
        Progress p = PROGRESS.get(route);
        if (p == null) return false;
        int flags = WirelessPolicy.bits(scope != null, p.ownerRef != null && p.ownerRef.get() == owner,
                p.scope == scope, sameToken(p.token, token));
        return p.apply(VERIFIED, 0, flags) == 1;
    }

    private static boolean transfer(Progress p, Object owner, Object component, Object route,
                                    int action, int value) {
        try {
            int[] bd = (int[])field(route,"bd");
            if (bd == null || bd.length == 0 || owner == null || !(component instanceof Integer)) return false;
            String text = (String)field(route,"bb");
            int[] v = p.row;
            v[12] = ((Integer)component).intValue();
            v[13] = bd[0]; v[14] = integer(route,"aR"); v[15] = integer(route,"aX");
            v[16] = exactMeters(route);
            int flags = WirelessPolicy.bits(p.handoffOwner != null && p.handoffOwner.get() == owner,
                    sameToken(p.handoffDisplay,text));
            if (p.apply(action,value,flags) != 1) return false;
            if (action == STORE) {
                p.handoffOwner = new WeakReference<Object>(owner);
                p.handoffDisplay = text;
            }
            return true;
        } catch (Throwable unavailable) { return false; }
    }

    /** Only a matching write may consume this one-shot result, including a held display. */
    public static synchronized int prepareDistance(Object owner, Object component, Object route) {
        Progress p = route == null ? null : PROGRESS.get(route);
        if (p != null && p.row[5] != 0) {
            boolean matched = transfer(p,owner,component,route,TAKE,0);
            if (matched) { forget(p); return p.row[17]; }
            applyAndForget(p,RESET,0);
        }
        return computePrepareDistanceLocked(owner,component,route,false);
    }

    private static int number(Object obj, String field) {
        try { return integer(obj,field); }
        catch (Exception unreadable) { return -1; }
    }

    private static int computePrepareDistanceLocked(Object owner, Object component, Object route, boolean allowWithDisplay) {
        int display = -1;
        try {
            Progress p = PROGRESS.get(route);
            int raw = exactMeters(route);
            int state = number(route,"aR");
            int trip = number(route,"aX");
            Object label;
            try { label = field(route,"bb"); }
            catch (Exception unreadable) { PROGRESS.remove(route); return -1; }
            int flags = WirelessPolicy.bits("".equals(label),allowWithDisplay,p == null);
            int[] row = p != null ? p.row : new int[Progress.WORDS];
            int plan = (int)WirelessPolicy.evaluate(65,PREPARE,raw,flags,row,state,trip);
            if (plan < 0) { PROGRESS.remove(route); return -1; }
            display = row[17];
            if (plan == 1) PROGRESS.remove(route);
            if (p == null || plan != 2) return display;
            int[] indexes = (int[]) field(route, "bd");
            int index = indexes[0];
            Map<?, ?> components = (Map<?, ?>) field(owner, "Am");
            Map<?, ?> maneuvers = (Map<?, ?>) components.get(component);
            Object maneuver = maneuvers.get(Integer.valueOf(index));
            Leg leg = LEGS.get(maneuver);
            if (leg == null) return display;
            int identity = WirelessPolicy.bits(p.scope != null, leg.arrivalScope == p.scope,
                    p.token == DanpungCpTurn.standaloneToken(), leg.arrivalToken == null,
                    sameToken(leg.arrivalToken,p.token), leg.boundScope == null,
                    leg.boundScope == p.scope && sameToken(leg.boundToken,p.token),
                    leg.ownerRef != null && leg.ownerRef.get() != owner,
                    Integer.toString(leg.meters).equals(field(maneuver, "DP")));
            row[33] = leg.meters;
            row[34] = integer(maneuver, "DK");
            row[35] = integer(maneuver, "DO");
            row[36] = integer(maneuver, "DQ");
            row[37] = ((Integer) component).intValue();
            row[38] = integer(maneuver, "DM");
            long action = WirelessPolicy.evaluate(65,LEG,index,identity,row,leg.seq,SystemClock.elapsedRealtime()-leg.at);
            if (action < 0) { PROGRESS.remove(route); return display; }
            if (action == 2) {
                leg.boundScope = p.scope;
                leg.boundToken = p.token;
                leg.ownerRef = p.ownerRef;
            }
            return row[17];
        } catch (Exception ignored) { return display; }
    }

    static synchronized int guidanceMeters(Object route) {
        int raw = exactMeters(route);
        Progress p = PROGRESS.get(route);
        return raw >= 0 || p == null ? raw : p.row[1];
    }

    /** Runs only after the parser actually stores item 10, including an explicit zero. */
    public static synchronized void rawDistance(Object route, int meters) {
        try {
            if (route == null) return;
            // Never revive an old leg estimate after an explicit arrival or a new raw value.
            Progress p = PROGRESS.get(route);
            if (p != null) {
                if (p.apply(RAW,0,0) != 1) PROGRESS.remove(route);
                forget(p);
            }
            if (meters < 0) { DISTANCE.remove(route); return; }
            reserve(DISTANCE,route);
            DISTANCE.put(route, Integer.valueOf(meters));
        } catch (Throwable ignored) { }
    }

    /** Exact current-update distance for the separate lane-distance label. */
    public static synchronized int exactMeters(Object route) {
        try {
            Integer meters = DISTANCE.get(route);
            return meters != null && meters.intValue() == integer(route, "ba") ? meters.intValue() : -1;
        } catch (Throwable ignored) { return -1; }
    }

    /** e/v resets DU for every maneuver update; mirror that presence boundary. */
    public static synchronized void angleReset(Object maneuver) {
        try {
            if (!DanpungCpTurn.isRejectedSubscriptionStamp(stampParsedManeuver(maneuver))) ANGLE.remove(maneuver);
        } catch (Throwable ignored) { }
    }

    /** Runs only after the parser actually stores item 11, including a straight exit. */
    public static synchronized void rawAngle(Object maneuver, int degrees) {
        try {
            if (maneuver == null) return;
            if (DanpungCpTurn.isRejectedSubscriptionStamp(stampParsedManeuver(maneuver))) return;
            reserve(ANGLE,maneuver);
            ANGLE.put(maneuver, Integer.valueOf(degrees));
        } catch (Throwable ignored) { }
    }

    /** 0=not supplied, 1=observed current DU, -1=inconsistent metadata. */
    private static synchronized int observed(Object maneuver, int current) {
        Integer value = ANGLE.get(maneuver);
        return value == null ? 0 : value.intValue() == current ? 1 : -1;
    }

    static int policy(int op, int a, int b, int c, int d, long x, long y) {
        return WirelessPolicy.decide(op, a, b, c, d, x, y);
    }

    static boolean policyReady() {
        return policy(70, 0, 0, 0, 0, 0, 0) == 180;
    }

    static final int ANGLE_INVALID = 2;
    /** Reliable exit-angle sign of a CarPlay maneuver object using ANGLE presence tracking and signed normalization. */
    static synchronized int maneuverAngleSign(Object maneuver) {
        if (maneuver == null) return 0;
        try {
            int angle = integer(maneuver, "DU");
            int result = policy(71, angle, observed(maneuver, angle), 1, 0, 0, 0);
            return result < 0 ? ANGLE_INVALID : result - 1;
        } catch (Throwable ignored) { return ANGLE_INVALID; }
    }

    public static synchronized int projection(Object owner, Object component, Object route, int original) {
        if (original != 0) return original;
        try { return projection(facts(owner,component,route),original,false); }
        catch (Throwable ignored) { return original; }
    }

    static int projection(Facts f, int original, boolean approved) {
        if (original != 0 || f == null) return original;
        int icon = policy(74, f.type, f.driving, f.junction, f.angle, f.routeState, f.presence | (approved ? 2 : 0));
        return icon > 0 ? icon : original;
    }

    // Both the direct callback and the DiPO distance repair use this last
    // display step. The raw maneuver and HUD remain available unchanged.
    static int[] display(int step, int shape, int heading, int icon, int degrees, int meters) {
        if (shape == 32 && projectRound(shape, heading, icon)) {
            shape = icon;
            heading = 0;
        }
        return DanpungStandard.stockHeld(step, shape, heading, icon, degrees, meters);
    }

    private static boolean projectRound(int shape, int degrees, int icon) {
        try {
            java.nio.ByteBuffer result = WirelessPolicy.fields(711, shape, degrees, icon,
                    android.os.SystemProperties.get("ro.build.product", ""),
                    android.os.SystemProperties.get("ro.mobis.targetdir", ""),
                    android.os.SystemProperties.get("ro.mobis.onebindir", ""));
            return result != null && result.remaining() == 4 && result.getInt() == 1;
        } catch (RuntimeException unavailable) { return false; }
    }

    public static synchronized int[] format(Object owner, Object component, Object route, int projectionIcon) {
        try { return format(facts(owner,component,route),route,projectionIcon,false); }
        catch (Throwable ignored) { return null; }
    }

    static int[] format(Facts f, Object route, int icon, boolean approved) {
        if (f == null || f.routeState == 0 || icon == 0) return null;
        int packed = policy(73, f.type, f.driving, f.junction, f.angle, f.routeState, f.presence | (approved ? 2 : 0));
        if (packed < 0) return null;
        int step = DanpungStandard.cpStep(f.component, f.index);
        return display(step, packed >>> 16, packed & 65535, icon, 0,
                DanpungCpTurn.turnMeters(guidanceMeters(route)));
    }

    static int[] nativeTurn(int type, int driving, int junction, int angle, boolean present, int state) {
        int packed = policy(73, type, driving, junction, angle, state, present ? 1 : 0);
        return packed < 0 ? null : new int[] { packed >>> 16, packed & 65535 };
    }

    // One raw sample per decision. An approval belongs to that maneuver
    // and its observed angle, never to a second lookup in the same table.
    static final class Facts {
        Facts() { }

        Object maneuver;
        boolean lastStep;
        int component, index, type, driving, junction, routeState, angle, presence;
    }

    static Facts facts(Object value, Object component, Object route) throws Exception {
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
        if (list.length == 0) return null;
        int index = list[0];
        if (index < 0) return null;
        Object maneuver = ((Map<?, ?>) maneuvers).get(Integer.valueOf(index));
        if (maneuver == null) return null;
        Facts facts = maneuverFacts(maneuver);
        facts.component = componentId; facts.index = index;
        facts.lastStep = list.length == 1;
        facts.routeState = integer(route, "aR");
        return facts.presence < 0 ? null : facts;
    }

    // Current turn and both previews read the same four generation-specific fields.
    static Facts maneuverFacts(Object maneuver) throws Exception {
        Facts facts = new Facts();
        facts.maneuver = maneuver;
        facts.type = integer(maneuver, "DM"); facts.driving = integer(maneuver, "DR");
        facts.junction = integer(maneuver, "DS"); facts.angle = integer(maneuver, "DU");
        facts.presence = observed(maneuver, facts.angle);
        return facts;
    }

    // Only declarations are shared. Always read the current OEM object's value.
    // The V039 and V040 short names can collide. Match the full name and the
    // actual class before reuse, without taking either route owner's monitor.
    private static final AtomicReferenceArray<Field> READ_FIELDS = new AtomicReferenceArray<Field>(128);

    private static Field declared(Class<?> type, String name) throws Exception {
        int hash = name.hashCode();
        int slot = (hash ^ (hash >>> 5)) & (READ_FIELDS.length() - 1);
        Field f = READ_FIELDS.get(slot);
        if (f == null || f.getDeclaringClass() != type || !name.equals(f.getName())) {
            f = type.getDeclaredField(name);
            f.setAccessible(true);
            READ_FIELDS.set(slot, f);
        }
        return f;
    }

    static Object field(Object object, String name) throws Exception {
        if (object == null) throw new IllegalArgumentException("missing object");
        return declared(object.getClass(), name).get(object);
    }

    static int safeIntField(Object object, String name, int fallback) {
        try { return integer(object,name); }
        catch (Throwable ignored) { return fallback; }
    }

    static int integer(Object object, String name) throws Exception {
        if (object == null) throw new IllegalArgumentException("missing object");
        Field f = declared(object.getClass(), name);
        if (f.getType() == Integer.TYPE) return f.getInt(object);
        Object value = f.get(object);
        if (!(value instanceof Integer)) throw new IllegalArgumentException("unexpected numeric field");
        return ((Integer) value).intValue();
    }
}
