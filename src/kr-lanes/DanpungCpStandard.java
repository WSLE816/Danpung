package kr.danpung;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.Map;
import java.util.WeakHashMap;
import android.os.SystemClock;

public final class DanpungCpStandard implements DanpungGuide.CpDistance {
    private static final int MAX_TRACKED = 64;
    private static final int MAX_MANEUVER_STAMP = 4096;
    private static Object maneuverStampOverflowScope;
    private static final WeakHashMap<Object, Integer> DISTANCE = new WeakHashMap<Object, Integer>();
    private static final WeakHashMap<Object, Integer> ANGLE = new WeakHashMap<Object, Integer>();
    private static final WeakHashMap<Object, Object> MANEUVER_STAMP = new WeakHashMap<Object, Object>();
    private static final WeakHashMap<Object, Leg> LEGS = new WeakHashMap<Object, Leg>();
    private static final WeakHashMap<Object, Progress> PROGRESS = new WeakHashMap<Object, Progress>();
    private static final WeakHashMap<Object, Boolean> ROUTE_BEGIN_SEEN = new WeakHashMap<Object, Boolean>();
    private static final long LEG_JOIN_MS = 5000L;
    private static final int TRIP_JITTER_METERS = 2;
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
        Progress() { }

        int trip = -1, estimate = -1, component = -1, index = -1, type = -1, leg = -1;
        long legSeq = -1L;
        int initialTrip, initialMeters, lastTrip;
        boolean entryObserved;
        int entryTrip = -1;
        boolean consistentDisplay = true;
        int stampOverrideMeters = -1;
        boolean blocked, hasAnchor, seenUnanchored, tripOverrun;
        /** The overrun began with a whole-km or 0.1-km rounding step; a later fine total past the leg clears it. */
        boolean tripRounded;
        WeakReference<Object> ownerRef;
        Object scope;
        Object token;
        boolean listObserved;
        int listIndex = -1;
        boolean handoffPending;
        WeakReference<Object> handoffOwner;
        int handoffComp, handoffIndex, handoffState, handoffTrip, handoffRaw, handoffValue;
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
        return a == b || (a != null && a.equals(b));
    }

    private static boolean sameString(String a, String b) {
        return a == b || (a != null && a.equals(b));
    }

    private static void clearHandoff(Progress p) {
        if (p == null) return;
        p.handoffPending = false;
        p.handoffOwner = null;
        p.handoffDisplay = null;
        p.stampOverrideMeters = -1;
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

    static synchronized boolean maneuverFieldsIntact(Object maneuver) {
        Object stored = MANEUVER_STAMP.get(maneuver);
        return !(stored instanceof GuardedManeuver) || ((GuardedManeuver) stored).intact(maneuver);
    }

    private static Object ticketOf(Object stored) {
        return stored instanceof GuardedManeuver ? ((GuardedManeuver) stored).ticket : stored;
    }

    static synchronized void recordManeuverStamp(Object maneuver, Object stamp) {
        if (maneuver == null || stamp == null) return;
        Object existing = MANEUVER_STAMP.get(maneuver);
        if (existing == stamp) return;
        if (existing != null && DanpungCpTurn.isRejectedSubscriptionStamp(stamp)
                && !DanpungCpTurn.isRejectedSubscriptionStamp(ticketOf(existing))) {
            guardRejectedManeuver(maneuver);
            return;
        }
        if (existing == null && MANEUVER_STAMP.size() >= MAX_MANEUVER_STAMP) {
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
        return maneuverStampOverflowScope != null && (maneuverStampOverflowScope == scope
                || scope == DanpungCpTurn.currentGuidanceScope());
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
        if (p.tripOverrun) return true;
        if (p.trip < 0) return false;
        if (stampMeters >= 0) return stampMeters > p.trip;
        return savedBb != null && savedBc >= 0 && DanpungCpRoute.exceedsVerifiedUpperBound(p.trip, savedBb, savedBc);
    }

    /**
     * The derived leg of this exact (component, index) was invalidated only by a 0x5201 trip discontinuity
     * (rounded total crossing the leg or rebounding). The turn itself is unchanged; only its distance is unknown.
     */
    static synchronized boolean isDerivedTripOverrun(Object route, int component, int index) {
        Progress p = route == null ? null : PROGRESS.get(route);
        return p != null && p.tripOverrun && p.tripRounded && p.component == component && p.index == index
                && index >= 0;
    }

    /** Trip upper bound for an independent fresh display pair; a past derived-leg overrun does not veto it. */
    static synchronized boolean exceedsTripBound(Object route, String display, int unit) {
        Progress p = route == null ? null : PROGRESS.get(route);
        if (p == null || p.trip < 0) return false;
        return DanpungCpRoute.exceedsVerifiedUpperBound(p.trip, display, unit);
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

    static synchronized void clearOwnerProgress(Object owner) {
        if (owner == null) {
            clearAllProgress();
            return;
        }
        if (!PROGRESS.isEmpty()) {
            Iterator<Map.Entry<Object, Progress>> it = PROGRESS.entrySet().iterator();
            while (it.hasNext()) {
                Progress p = it.next().getValue();
                Object o = p == null || p.ownerRef == null ? null : p.ownerRef.get();
                if (o == null || o == owner) it.remove();
            }
        }
        if (!LEGS.isEmpty()) {
            try {
                Object all = field(owner, "Am");
                if (all instanceof Map) {
                    for (Object compVal : ((Map<?, ?>) all).values()) {
                        if (compVal instanceof Map) {
                            for (Object maneuver : ((Map<?, ?>) compVal).values()) {
                                LEGS.remove(maneuver);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) { }
            Iterator<Map.Entry<Object, Leg>> legIt = LEGS.entrySet().iterator();
            while (legIt.hasNext()) {
                Leg leg = legIt.next().getValue();
                if (leg == null) {
                    legIt.remove();
                } else if (leg.ownerRef != null) {
                    Object o = leg.ownerRef.get();
                    if (o == null || o == owner) legIt.remove();
                }
            }
        }
    }

    static synchronized void clearTurnHandoff(Object route) {
        if (route == null) return;
        clearHandoff(PROGRESS.get(route));
    }

    static synchronized void clearRouteProgress(Object route) {
        if (route == null) return;
        PROGRESS.remove(route);
    }

    private static boolean contextMismatch(Progress p, Object owner, Object scope, Object token) {
        if (p == null || scope == null) return false;
        if (p.scope != null) {
            return (p.ownerRef == null ? null : p.ownerRef.get()) != owner
                    || p.scope != scope
                    || !sameToken(p.token, token);
        }
        return p.component != -1;
    }

    /** Bind (owner, scope, token) and optional explicit item 13 index before anchoring on 0x5201. */
    static synchronized void bindRouteContext(Object owner, Object route, Object scope, Object token,
                                              boolean explicitList, int routeIndex) {
        if (owner == null || route == null) return;
        Progress p = PROGRESS.get(route);
        if (contextMismatch(p, owner, scope, token)) {
            int currentTrip = p.trip;
            PROGRESS.remove(route);
            if (currentTrip > 0) {
                if (PROGRESS.size() >= MAX_TRACKED) PROGRESS.clear();
                p = new Progress();
                p.trip = currentTrip;
                PROGRESS.put(route, p);
            } else {
                p = null;
            }
        }
        if (p == null) {
            if (PROGRESS.size() >= MAX_TRACKED) PROGRESS.clear();
            p = new Progress();
            PROGRESS.put(route, p);
        }
        if (scope != null) {
            p.ownerRef = new WeakReference<Object>(owner);
            p.scope = scope;
            p.token = token;
        }
        if (explicitList && routeIndex >= 0) {
            p.listObserved = true;
            p.listIndex = routeIndex;
        }
    }

    /** Record explicit 0x5201 item 13 maneuver-list observation under (owner, scope, token). */
    static synchronized void observeRouteList(Object owner, Object route,
                                              Object scope, Object token, int index) {
        if (owner == null || route == null || index < 0) return;
        bindRouteContext(owner, route, scope, token, true, index);
    }

    static synchronized boolean hasRouteBegin(Object route) {
        return route != null && Boolean.TRUE.equals(ROUTE_BEGIN_SEEN.get(route));
    }

    static synchronized void preserveDisplayForHandoff(Object route) {
        if (route == null) return;
        Progress p = PROGRESS.get(route);
        if (p != null) {
            p.consistentDisplay = true;
            p.stampOverrideMeters = -1;
            if (p.handoffPending) p.handoffValue = -1;
        }
    }

    static synchronized void clearExactDistance(Object route) {
        if (route != null) DISTANCE.remove(route);
    }

    static synchronized void noteCurrentDisplayValidity(Object route, boolean validDisplay) {
        if (route == null) return;
        Progress p = PROGRESS.get(route);
        if (p == null) {
            if (PROGRESS.size() >= MAX_TRACKED) PROGRESS.clear();
            p = new Progress();
            PROGRESS.put(route, p);
        }
        p.consistentDisplay = validDisplay;
        p.stampOverrideMeters = -1;
    }

    static synchronized void noteStampDisplayOverride(Object route, int verifiedMeters) {
        if (route == null) return;
        Progress p = PROGRESS.get(route);
        if (p == null) {
            if (PROGRESS.size() >= MAX_TRACKED) PROGRESS.clear();
            p = new Progress();
            PROGRESS.put(route, p);
        }
        p.consistentDisplay = false;
        p.stampOverrideMeters = verifiedMeters;
    }

    /** A new route update must carry its own exact distance to drive a threshold. */
    public static synchronized void routeBegin(Object route) {
        if (!DanpungCpTurn.isCurrentDispatchLaneOnly()) clearRouteBeginState(route);
    }

    private static void clearRouteBeginState(Object route) {
        try {
            if (route != null) {
                if (!ROUTE_BEGIN_SEEN.containsKey(route) && ROUTE_BEGIN_SEEN.size() >= MAX_TRACKED) {
                    ROUTE_BEGIN_SEEN.clear();
                }
                ROUTE_BEGIN_SEEN.put(route, Boolean.TRUE);
            }
            DISTANCE.remove(route);
            Progress p = PROGRESS.get(route);
            if (p != null) { p.trip = -1; p.estimate = -1; p.consistentDisplay = true; p.stampOverrideMeters = -1; clearHandoff(p); }
        } catch (Throwable ignored) { }
    }

    public static synchronized void routeReset(Object route) {
        clearRouteBeginState(route);
        PROGRESS.remove(route);
    }

    /** The 0x5201 trip total can measure progress within one selected leg. */
    public static synchronized void rawTrip(Object route, int meters) {
        if (route == null) return;
        Progress p = PROGRESS.get(route);
        if (p == null) {
            if (PROGRESS.size() >= MAX_TRACKED) PROGRESS.clear();
            p = new Progress();
            PROGRESS.put(route, p);
        }
        p.trip = meters;
        clearHandoff(p);
    }

    /** Raw per-maneuver distance, captured while parsing that maneuver's own 0x5202. */
    public static synchronized void rawLeg(Object maneuver, int meters) {
        if (maneuver == null) return;
        Object stamp = stampParsedManeuver(maneuver);
        Object arrivalTok = stamp != null ? stamp : DanpungCpTurn.captureLiveSubscriptionStamp();
        if (DanpungCpTurn.isRejectedSubscriptionStamp(arrivalTok)) return;
        for (Progress p : PROGRESS.values()) clearHandoff(p);
        if (meters <= 0) { LEGS.remove(maneuver); return; }
        if (!LEGS.containsKey(maneuver) && LEGS.size() >= MAX_TRACKED) LEGS.clear();
        Leg leg = new Leg();
        leg.meters = meters;
        leg.at = SystemClock.elapsedRealtime();
        leg.seq = nextLegSeq >= Long.MAX_VALUE - 1L ? 1L : ++nextLegSeq;
        leg.arrivalScope = DanpungCpTurn.currentGuidanceScope();
        leg.arrivalToken = arrivalTok;
        LEGS.put(maneuver, leg);
    }

    static synchronized long legSeq(Object maneuver) {
        if (maneuver == null) return -1L;
        Leg leg = LEGS.get(maneuver);
        return leg != null ? leg.seq : -1L;
    }

    /** Turn-gate derived-leg evaluation (direct-caller overload assuming explicit item 13). */
    static synchronized int resolveDistanceForTurn(Object owner, Object component, Object route,
                                                   Object scope, Object token) {
        return resolveDistanceForTurn(owner, component, route, scope, token, true);
    }

    /** Turn-gate derived-leg evaluation; stores a one-shot handoff consumed by prepareDistance(). */
    static synchronized int resolveDistanceForTurn(Object owner, Object component, Object route,
                                                   Object scope, Object token, boolean explicitList) {
        if (owner == null || !(component instanceof Integer) || route == null) return -1;
        if (exactMeters(route) >= 0) return -1;
        int routeIndex = -1;
        try {
            Object bdObj = field(route, "bd");
            if (bdObj instanceof int[] && ((int[]) bdObj).length > 0) routeIndex = ((int[]) bdObj)[0];
        } catch (Throwable ignored) { }
        Progress p = PROGRESS.get(route);
        if (p != null) {
            if (contextMismatch(p, owner, scope, token)) {
                int currentTrip = p.trip;
                PROGRESS.remove(route);
                if (currentTrip > 0) {
                    if (PROGRESS.size() >= MAX_TRACKED) PROGRESS.clear();
                    p = new Progress();
                    p.trip = currentTrip;
                    p.ownerRef = new WeakReference<Object>(owner);
                    p.scope = scope;
                    p.token = token;
                    PROGRESS.put(route, p);
                } else {
                    p = null;
                }
            } else {
                clearHandoff(p);
                if (scope != null) {
                    p.ownerRef = new WeakReference<Object>(owner);
                    p.scope = scope;
                    p.token = token;
                }
            }
        }
        if (p != null && explicitList && routeIndex >= 0) {
            p.listObserved = true;
            p.listIndex = routeIndex;
        }
        int result = computePrepareDistanceLocked(owner, component, route, true);
        p = PROGRESS.get(route);
        if (p != null) {
            if (scope != null) {
                p.ownerRef = new WeakReference<Object>(owner);
                p.scope = scope;
                p.token = token;
            }
            if (result >= 0) {
                storeHandoffLocked(p, owner, component, route, result);
            }
        }
        return result;
    }

    static synchronized boolean hasVerifiedDerivedDistance(Object owner, Object route,
                                                           Object scope, Object token) {
        if (route == null) return false;
        Progress p = PROGRESS.get(route);
        if (p == null || p.estimate < 0) return false;
        if (scope == null) return true;
        return p.ownerRef != null && p.ownerRef.get() == owner
                && p.scope == scope && sameToken(p.token, token);
    }

    private static void storeHandoffLocked(Progress p, Object owner, Object component,
                                           Object route, int value) {
        try {
            int comp = ((Integer) component).intValue();
            int[] bd = (int[]) field(route, "bd");
            if (bd == null || bd.length == 0) return;
            int state = integer(route, "aR");
            int trip = integer(route, "aX");
            int raw = exactMeters(route);
            Object bbObj = field(route, "bb");
            if (bbObj != null && !(bbObj instanceof String)) return;
            p.handoffOwner = new WeakReference<Object>(owner);
            p.handoffComp = comp;
            p.handoffIndex = bd[0];
            p.handoffState = state;
            p.handoffTrip = trip;
            p.handoffRaw = raw;
            p.handoffDisplay = (String) bbObj;
            p.handoffValue = value;
            p.handoffPending = true;
        } catch (Throwable ignored) {
            clearHandoff(p);
        }
    }

    private static boolean matchesHandoffLocked(Progress p, Object owner, Object component, Object route) {
        try {
            if (owner == null || !(component instanceof Integer) || route == null) return false;
            if (p.handoffOwner == null || p.handoffOwner.get() != owner) return false;
            if (p.handoffComp != ((Integer) component).intValue()) return false;
            Object bdObj = field(route, "bd");
            if (!(bdObj instanceof int[]) || ((int[]) bdObj).length == 0) return false;
            if (((int[]) bdObj)[0] != p.handoffIndex) return false;
            if (integer(route, "aR") != p.handoffState) return false;
            if (integer(route, "aX") != p.handoffTrip) return false;
            if (exactMeters(route) != p.handoffRaw) return false;
            Object bbObj = field(route, "bb");
            if (bbObj != null && !(bbObj instanceof String)) return false;
            return sameString(p.handoffDisplay, (String) bbObj);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Resolve once for the main write. A nonnegative result supplies a missing OEM display in metres. */
    public static synchronized int prepareDistance(Object owner, Object component, Object route) {
        Progress p = route == null ? null : PROGRESS.get(route);
        if (p != null && p.handoffPending) {
            boolean matched = matchesHandoffLocked(p, owner, component, route);
            int value = p.handoffValue;
            clearHandoff(p);
            if (matched) return value;
        }
        return computePrepareDistanceLocked(owner, component, route, false);
    }

    private static int computePrepareDistanceLocked(Object owner, Object component, Object route, boolean allowWithDisplay) {
        int display = -1;
        try {
            Progress p = PROGRESS.get(route);
            if (p != null) p.estimate = -1;
            int raw = exactMeters(route);
            boolean missingOrInvalidDisplay = "".equals(field(route, "bb")) || (p != null && !p.consistentDisplay);
            int fallbackMeters = raw >= 0 ? raw : (p != null ? p.stampOverrideMeters : -1);
            display = missingOrInvalidDisplay ? fallbackMeters : -1;
            if (integer(route, "aR") != 1) {
                PROGRESS.remove(route);
                return display;
            }
            if (raw < 0 && p != null && p.stampOverrideMeters >= 0) {
                return display;
            }
            if (p == null || p.trip <= 0 || p.trip != integer(route, "aX")
                    || (!allowWithDisplay && !missingOrInvalidDisplay && raw < 0))
                return display;
            int[] indexes = (int[]) field(route, "bd");
            int index = indexes[0];
            Map<?, ?> components = (Map<?, ?>) field(owner, "Am");
            Map<?, ?> maneuvers = (Map<?, ?>) components.get(component);
            Object maneuver = maneuvers.get(Integer.valueOf(index));
            Leg leg = LEGS.get(maneuver);
            if (leg == null || index < 0 || integer(maneuver, "DK") != index
                    || integer(maneuver, "DO") != leg.meters || integer(maneuver, "DQ") != 2
                    || !Integer.toString(leg.meters).equals(field(maneuver, "DP"))) return display;
            boolean legScopeOk = p.scope == null
                    || (leg.arrivalScope == p.scope
                        && (p.token == DanpungCpTurn.standaloneToken()
                            || leg.arrivalToken == null
                            || sameToken(leg.arrivalToken, p.token))
                        && (leg.boundScope == null
                            || (leg.boundScope == p.scope && sameToken(leg.boundToken, p.token))));
            if (!legScopeOk) {
                p.hasAnchor = false;
                p.seenUnanchored = false;
                p.blocked = true;
                p.entryObserved = false;
                p.entryTrip = -1;
                return display;
            }
            int comp = ((Integer) component).intValue();
            int kind = integer(maneuver, "DM");
            // A leg estimate cannot establish arrival or a destination-side maneuver.
            if (kind == 12 || kind == 24 || kind == 25) return display;
            boolean listOk = p.scope == null || (p.listObserved && p.listIndex == index);
            boolean stepChanged = p.component != comp || p.index != index;
            if (stepChanged) {
                p.tripOverrun = false;
                if (!listOk) {
                    p.hasAnchor = false;
                    p.seenUnanchored = false;
                    p.blocked = true;
                    p.entryObserved = false;
                    p.entryTrip = -1;
                    return display;
                }
                boolean observedStart = index == 0
                        || (p.component == comp && p.trip <= p.lastTrip
                            && (p.hasAnchor || (p.seenUnanchored && index > p.index)));
                p.component = comp;
                p.index = index;
                p.type = kind;
                p.leg = leg.meters;
                p.legSeq = leg.seq;
                p.entryObserved = observedStart;
                p.entryTrip = p.trip;
                p.lastTrip = p.trip;
                long age = SystemClock.elapsedRealtime() - leg.at;
                boolean freshLeg = age >= 0 && age <= LEG_JOIN_MS && leg.meters <= p.trip;
                p.blocked = !observedStart || !freshLeg;
                p.hasAnchor = !p.blocked;
                p.seenUnanchored = !p.hasAnchor && freshLeg;
                p.initialMeters = leg.meters;
                p.initialTrip = p.trip;
            } else if (p.legSeq != leg.seq || p.type != kind || p.leg != leg.meters) {
                if (!listOk) {
                    p.hasAnchor = false;
                    p.seenUnanchored = false;
                    p.blocked = true;
                    p.entryObserved = false;
                    p.entryTrip = -1;
                    return display;
                }
                int prevType = p.type;
                int prevLeg = p.leg;
                p.legSeq = leg.seq;
                p.type = kind;
                p.leg = leg.meters;
                long age = SystemClock.elapsedRealtime() - leg.at;
                boolean freshLeg = age >= 0 && age <= LEG_JOIN_MS;
                if (p.hasAnchor && !p.blocked && leg.meters == prevLeg && kind == prevType) {
                    // Duplicate 0x5202 mid-leg preserves initialTrip/initialMeters without jumping back.
                } else if (p.hasAnchor && !p.blocked) {
                    if (freshLeg && leg.meters <= p.trip) {
                        p.tripOverrun = false;
                        p.initialMeters = leg.meters;
                        p.initialTrip = p.lastTrip = p.trip;
                    } else {
                        p.blocked = true;
                        p.hasAnchor = false;
                        p.entryObserved = false;
                        p.entryTrip = -1;
                    }
                } else {
                    if (p.entryObserved && p.entryTrip > 0 && p.trip <= p.entryTrip
                            && p.trip - p.lastTrip <= TRIP_JITTER_METERS) {
                        int minTrip = Math.min(p.lastTrip, p.trip);
                        int alreadyTraveled = p.entryTrip - minTrip;
                        if (freshLeg && leg.meters <= p.entryTrip
                                && alreadyTraveled >= 0 && alreadyTraveled < leg.meters) {
                            p.initialTrip = p.entryTrip;
                            p.tripOverrun = false;
                            p.lastTrip = minTrip;
                            p.initialMeters = leg.meters;
                            p.blocked = false;
                            p.hasAnchor = true;
                            p.seenUnanchored = false;
                        }
                    } else if (!p.entryObserved) {
                        p.seenUnanchored = freshLeg && leg.meters <= p.trip;
                    }
                }
            }
            if (p.scope != null && leg.boundScope == null) {
                leg.boundScope = p.scope;
                leg.boundToken = p.token;
                leg.ownerRef = p.ownerRef;
            }
            if (raw >= 0) {
                p.tripOverrun = false;
                p.initialTrip = p.lastTrip = p.trip;
                p.initialMeters = raw;
                p.blocked = raw == 0 || raw > p.trip;
                p.hasAnchor = raw <= p.trip;
                p.seenUnanchored = false;
                p.entryObserved = false;
                p.entryTrip = -1;
                return display;
            }
            // Keep the lowest total for this leg. Small rounding rebounds must not grow the
            // estimate or accumulate across samples. A larger rise still invalidates the anchor.
            int priorTrip = p.lastTrip;
            if (p.trip - p.lastTrip > TRIP_JITTER_METERS) {
                if (p.hasAnchor) markOverrun(p, priorTrip);
                p.hasAnchor = false;
                p.seenUnanchored = false;
                p.blocked = true;
                p.entryObserved = false;
                p.entryTrip = -1;
            }
            p.lastTrip = Math.min(p.lastTrip, p.trip);
            int traveled = p.initialTrip - p.lastTrip;
            if (traveled < 0 || traveled >= p.initialMeters) {
                p.blocked = true;
                if (p.hasAnchor) {
                    markOverrun(p, priorTrip);
                    p.entryObserved = false;
                    p.entryTrip = -1;
                }
            }
            if (p.tripOverrun && p.tripRounded && finePassage(p.initialTrip, p.initialMeters, p.trip)) {
                // A later fine total past the same leg anchor (3,154 -> 3,100 -> 3,090 m) is a real passage.
                p.tripRounded = false;
            }
            if (!p.blocked) p.estimate = p.initialMeters - traveled;
            return p.estimate;
        } catch (Exception ignored) { return display; }
    }

    /**
     * iOS Maps rounds the 0x5201 trip total to whole kilometres on long routes (17,230 -> 17,000 m,
     * 16,882 -> 17,000 m) and to 0.1 km (100 m) on 1.0..9.9 km routes (5,375 -> 5,400 m). Such a step
     * says nothing about the progress on a short leg; any other overrun (a fine total crossing the leg)
     * is a real passage. The first overrun of a leg decides; only a later fine total that certainly crosses the
     * leg ({@link #finePassage}) turns a rounding hold into a passage.
     */
    private static void markOverrun(Progress p, int priorTrip) {
        if (!p.tripOverrun) p.tripRounded = isCoarseTripStep(priorTrip, p.trip);
        p.tripOverrun = true;
    }

    /**
     * True when {@code trip} is a whole-km or 0.1 km total that a fine {@code priorTrip} can reach by any
     * floor, ceiling or nearest quantization (field log: 3,154 -> 3,100 m floors by 54 m). The window is
     * open on both sides: a step of a full unit is a genuine change of the quantized value, not rounding.
     */
    static boolean isCoarseTripStep(int priorTrip, int trip) {
        int step = trip - priorTrip;
        return (trip >= 1000 && trip % 1000 == 0 && -1000 < step && step < 1000)
                || (trip >= 1000 && trip % 100 == 0 && -100 < step && step < 100);
    }

    /**
     * True when a non-quantized {@code trip} proves the leg anchored at {@code initialTrip} was passed. A
     * whole-km or 0.1 km anchor is widened by its open rounding window, so only a certain crossing counts.
     */
    static boolean finePassage(int initialTrip, int initialMeters, int trip) {
        if (trip < 0 || initialMeters <= 0 || (trip >= 1000 && trip % 100 == 0)) return false;
        int slack = initialTrip >= 1000 && initialTrip % 1000 == 0 ? 999
                : initialTrip >= 1000 && initialTrip % 100 == 0 ? 99 : 0;
        return initialTrip - slack - trip >= initialMeters;
    }

    static synchronized int guidanceMeters(Object route) {
        int raw = exactMeters(route);
        Progress p = PROGRESS.get(route);
        return raw >= 0 || p == null ? raw : p.estimate;
    }

    /** Runs only after the parser actually stores item 10, including an explicit zero. */
    public static synchronized void rawDistance(Object route, int meters) {
        try {
            if (route == null) return;
            // Never revive an old leg estimate after an explicit arrival or a new raw value.
            Progress p = PROGRESS.get(route);
            if (p != null) {
                p.tripOverrun = false;
                p.blocked = true; p.estimate = -1; p.seenUnanchored = false;
                p.entryObserved = false; p.entryTrip = -1;
                clearHandoff(p);
            }
            if (meters < 0) { DISTANCE.remove(route); return; }
            if (!DISTANCE.containsKey(route) && DISTANCE.size() >= MAX_TRACKED) DISTANCE.clear();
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
            if (!ANGLE.containsKey(maneuver) && ANGLE.size() >= MAX_TRACKED) ANGLE.clear();
            ANGLE.put(maneuver, Integer.valueOf(degrees));
        } catch (Throwable ignored) { }
    }

    /** 0=not supplied, 1=observed current DU, -1=inconsistent/unreadable metadata. */
    static synchronized int anglePresence(Object maneuver) {
        try {
            int current = integer(maneuver, "DU");
            Integer observed = ANGLE.get(maneuver);
            return observed == null ? 0 : observed.intValue() == current ? 1 : -1;
        } catch (Throwable ignored) { return -1; }
    }

    static synchronized boolean hasAngle(Object maneuver) {
        return anglePresence(maneuver) == 1;
    }

    /** Signed heading change in (-180, 180], wrapping -315 -> +45 (right) and +315 -> -45 (left). */
    static int signedAngle(int angle) {
        int direction = normalize(angle);
        return direction > 180 ? direction - 360 : direction;
    }

    /** Explicit invalid/contradictory exit angle (+-180 deg, out of range, or inconsistent DU metadata). */
    static final int ANGLE_INVALID = 2;

    /** -1 left, +1 right, 0 absent or straight (0 deg), ANGLE_INVALID (2) for explicit +-180 deg or out-of-range. */
    static int angleSign(int angle, boolean present) {
        if (!present) return 0;
        if (angle < -360 || angle > 360) return ANGLE_INVALID;
        int signed = signedAngle(angle);
        if (Math.abs(signed) >= 180) return ANGLE_INVALID;
        if (signed == 0) return 0;
        return signed < 0 ? -1 : 1;
    }

    /** Reliable exit-angle sign of a CarPlay maneuver object using ANGLE presence tracking and signed normalization. */
    static synchronized int maneuverAngleSign(Object maneuver) {
        if (maneuver == null) return 0;
        int presence = anglePresence(maneuver);
        if (presence == 0) return 0;
        if (presence < 0) return ANGLE_INVALID;
        try {
            return angleSign(integer(maneuver, "DU"), true);
        } catch (Throwable ignored) {
            return ANGLE_INVALID;
        }
    }

    /**
     * Before the OEM zero-icon guard. Keep every existing icon unchanged. A known
     * raw maneuver that the old exact-angle table omitted still needs a supported
     * projection symbol to reach the main standard formatter and the HUD list.
     * Named kinds select their established symbol family; no unknown kind is guessed.
     */
    public static synchronized int projection(Object owner, Object component, Object route, int original) {
        if (original != 0) return original;
        try {
            int[] f = facts(owner, component, route);
            if (f == null || f[5] == 0) return original;
            int[] nativeTurn = nativeTurn(f[0], f[1], f[2], f[3], f[4] != 0, f[5]);
            if (nativeTurn == null) {
                // Kakao Navi sends EnterRoundabout (6) / ExitRoundabout (7) with junction==0 and no
                // exit angle. Supply neutral proceed symbol 65 so DiPO's zero-icon guard does not
                // freeze distance/text updates, without inventing roundabout exit geometry in format().
                if ((f[0] == 6 || f[0] == 7) && f[4] == 0 && (f[2] == 0 || f[2] == 1)) return 65;
                return original;
            }
            int shape = nativeTurn[0];
            if (shape == 3 || (shape >= 112 && shape <= 114)) return shape;
            if (shape == 31) return f[1] == 0 ? 72 : 73;
            if (shape == 17) return 81;
            if (shape == 18) return 82;
            if (shape == 32 || shape == 33) return roundProjection(nativeTurn[1]);
            switch (f[0]) {
                case 3: return 65;
                case 5: return 172;
                case 1: case 20: return 70;
                case 2: case 21: return 67;
                case 13: case 52: return 174;
                case 14: case 53: return 173;
                case 47: return 69;
                case 48: return 68;
                case 49: return 71;
                case 50: return 66;
                default: return original;
            }
        } catch (Throwable ignored) { return original; }
    }

    static int roundProjection(int degrees) {
        int[] icons = {96,97,99,100,102,104,105,107};
        return icons[((normalize(degrees) + 22) / 45) % icons.length];
    }

    /** {type, direction degrees, distance bar, side-street bits}, or OEM fallback. */
    public static synchronized int[] format(Object owner, Object component, Object route, int projectionIcon) {
        try {
            int[] f = facts(owner, component, route);
            if (f == null || f[5] == 0 || projectionIcon == 0) return null;
            int[] nativeTurn = nativeTurn(f[0], f[1], f[2], f[3], f[4] != 0, f[5]);
            if (nativeTurn == null) return null;
            // The old CP main call has direction zero; do not invert a HUD icon
            // into an angle. The native direction is independent of that fallback.
            
            int step = component instanceof Integer ? DanpungStandard.cpStep(((Integer) component).intValue(), f[7]) : 0;
            return DanpungStandard.stockHeld(step, nativeTurn[0], nativeTurn[1], projectionIcon, 0, f[6]);
        } catch (Throwable ignored) { return null; }
    }

    /** Raw enum-based native shape/angle. No projection-icon inference occurs here. */
    static int[] nativeTurn(int type, int driving, int junction, int angle, boolean present, int state) {
        if (state == 2) return pair(3, 0); // authentic RouteGuidanceState.Arrived
        if (junction != 0 && junction != 1) return null;
        if (present && (angle < -360 || angle > 360)) return null;
        boolean has = present;
        int direction = normalize(angle);
        int signed = signedAngle(angle);

        if (type == 12 || type == 24 || type == 25) {
            return pair(type == 24 ? 114 : type == 25 ? 113 : 112, 0);
        }
        if (junction == 1 || type == 6 || type == 7) {
            if (driving != 0 && driving != 1) return null;
            boolean round = type == 1 || type == 2 || type == 6 || type == 7 || type == 19 || (type >= 28 && type <= 46);
            if (!round) return null;
            if (!has) {
                if (type != 19) return null;
                direction = 180; // named UseTheRoundaboutToMakeAUturn
            }
            return pair(driving == 0 ? 32 : 33, direction);
        }

        switch (type) {
            case 3: case 5: // StraightAhead / ContinueToFollowTheRoad
                return has && direction != 0 ? null : pair(13, 0);
            case 1: case 20: return directional(13, -1, 270, 0, signed, has, direction);
            case 2: case 21: return directional(13, 1, 90, 0, signed, has, direction);
            case 13: return directional(13, -1, 315, 0, signed, has, direction);
            case 14: return directional(13, 1, 45, 0, signed, has, direction);
            case 47: return directional(13, -1, 225, 2, signed, has, direction);
            case 48: return directional(13, 1, 135, 2, signed, has, direction);
            case 49: return directional(13, -1, 315, 1, signed, has, direction);
            case 50: return directional(13, 1, 45, 1, signed, has, direction);
            case 22: return directional(18, -1, 270, 0, signed, has, direction);
            case 23: return directional(17, 1, 90, 0, signed, has, direction);
            case 52: return pair(25, 270); // ChangeHighwayLeft -> FORK_2 left
            case 53: return pair(25, 90);  // ChangeHighwayRight -> FORK_2 right
            case 8: // Generic OffRamp: raw exit angle when supplied; default by driving side when absent.
                if (!has || direction == 0) {
                    if (driving == 0) return pair(17, 90);
                    if (driving == 1) return pair(18, 270);
                    return null;
                }
                if (signed == 0 || Math.abs(signed) >= 180) return null;
                return pair(signed < 0 ? 18 : 17, direction);
            case 4: case 18: case 26:
                if (driving != 0 && driving != 1) return null;
                if (!has || direction == 0) return pair(31, driving == 0 ? 270 : 90);
                // Native U_TURN has its own side-dependent display angle. A raw
                // 180-degree heading change is not the native icon's angle contract.
                return Math.abs(signed) >= 158 ? pair(31, driving == 0 ? 270 : 90) : null;
            default:
                // OnRamp, ferry, and other unknown kinds keep the existing projection output.
                return null;
        }
    }

    private static int[] directional(int shape, int side, int fallback, int family,
                                     int signed, boolean present, int direction) {
        if (!present || direction == 0) return pair(shape, fallback);
        if (signed == 0 || (signed < 0 ? -1 : 1) != side || Math.abs(signed) >= 180) return null;
        int magnitude = Math.abs(signed);
        // Trust explicit Slight/Sharp kinds across the 68..112 deg transition zone, while
        // still rejecting genuine sector contradictions (Slight >= 113 deg, Sharp <= 67 deg).
        if (family == 1 && magnitude >= 113) return null;
        if (family == 2 && magnitude <= 67) return null;
        return pair(shape, direction);
    }

    private static int[] pair(int type, int degrees) { return new int[] {type, degrees}; }
    private static int normalize(int angle) { return ((angle % 360) + 360) % 360; }

    /** {kind, driving side, junction, raw angle, angle present, state, exact meters, current maneuver index}. */
    private static int[] facts(Object owner, Object component, Object route) throws Exception {
        if (owner == null || component == null || route == null) return null;
        Object all = field(owner, "Am");
        if (!(all instanceof Map)) return null;
        Object maneuvers = ((Map<?, ?>) all).get(component);
        if (!(maneuvers instanceof Map)) return null;
        Object listValue = field(route, "bd");
        if (!(listValue instanceof int[])) return null;
        int[] list = (int[]) listValue;
        if (list.length == 0 || list[0] < 0) return null;
        Object maneuver = ((Map<?, ?>) maneuvers).get(Integer.valueOf(list[0]));
        if (maneuver == null) return null;
        int rawAngle = integer(maneuver, "DU");
        Integer a = ANGLE.get(maneuver);
        if (a != null && a.intValue() != rawAngle) return null;
        int meters = guidanceMeters(route);
        return new int[] {integer(maneuver, "DM"), integer(maneuver, "DR"), integer(maneuver, "DS"),
                rawAngle, a != null && a.intValue() == rawAngle ? 1 : 0, integer(route, "aR"), meters, list[0]};
    }

    private static Object field(Object object, String name) throws Exception {
        Field f = object.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(object);
    }

    private static int integer(Object object, String name) throws Exception {
        Object value = field(object, name);
        if (!(value instanceof Integer)) throw new IllegalArgumentException("unexpected numeric field");
        return ((Integer) value).intValue();
    }

    static synchronized void resetForTest() {
        DISTANCE.clear(); ANGLE.clear(); clearAllProgress(); ROUTE_BEGIN_SEEN.clear();
        DanpungStandard.resetHold();
    }
}
