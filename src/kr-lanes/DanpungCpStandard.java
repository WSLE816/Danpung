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
    private static final int MAX_TRACKED = 64;
    private static final int MAX_MANEUVER_STAMP = 4096;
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

    /** Only a verified rounded overrun permits a fresh pair to replace the derived leg. */
    static synchronized boolean exceedsTripBound(Object route, long digits, int unit, boolean roundedOverrun) {
        Progress p = route == null ? null : PROGRESS.get(route);
        if (p == null) return false;
        if (p.tripOverrun && !roundedOverrun) return true;
        return p.trip >= 0 && (DanpungCpRoute.displayFacts(p.trip, digits, unit) & DanpungCpRoute.OVER) != 0;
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

    // routeBegin clears this for every real update. A carried OEM field or a
    // previously derived leg cannot certify the last distance of an entire trip.
    static synchronized boolean tripMatches(Object route, int meters) {
        Progress p = PROGRESS.get(route);
        return meters >= 0 && p != null && p.trip == meters;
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

    // 0x5202 DO is in metres even when its display uses kilometres. This
    // evidence may veto stale item 10, never synthesize a distance by itself.
    static synchronized int freshLegMeters(Object maneuver, Object scope, Object token, int storedMeters) {
        Leg l = LEGS.get(maneuver);
        if (l == null || l.meters != storedMeters || l.arrivalScope != scope
                || (l.arrivalToken != null && !sameToken(l.arrivalToken, token))
                || (l.boundScope != null && (l.boundScope != scope || !sameToken(l.boundToken, token)))) return -1;
        return policy(92, 0, 0, 0, 0, SystemClock.elapsedRealtime() - l.at, 0) == 1 ? l.meters : -1;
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
                boolean observedStart = policy(90, index, p.component == comp ? p.index : -1,
                        p.trip, p.lastTrip, (p.hasAnchor ? 1 : 0) | (p.seenUnanchored ? 2 : 0), 0) == 1;
                p.component = comp;
                p.index = index;
                p.type = kind;
                p.leg = leg.meters;
                p.legSeq = leg.seq;
                p.entryObserved = observedStart;
                p.entryTrip = p.trip;
                p.lastTrip = p.trip;
                long age = SystemClock.elapsedRealtime() - leg.at;
                boolean freshLeg = policy(78, leg.meters, p.trip, 0, 0, age, 0) == 1;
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
                boolean freshLeg = policy(92, 0, 0, 0, 0, age, 0) == 1;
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
                    if (p.entryObserved && policy(91, p.entryTrip, leg.meters, p.trip, p.lastTrip, age, 0) == 1) {
                        p.initialTrip = p.entryTrip;
                        p.tripOverrun = false;
                        p.lastTrip = Math.min(p.lastTrip, p.trip);
                        p.initialMeters = leg.meters;
                        p.blocked = false;
                        p.hasAnchor = true;
                        p.seenUnanchored = false;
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
            int prior = p.lastTrip;
            int remaining = policy(77, p.initialTrip, p.initialMeters, prior, p.trip, 0, 0);
            p.lastTrip = Math.min(prior, p.trip);
            if (remaining < 0) {
                p.blocked = true;
                if (p.hasAnchor) {
                    p.tripRounded = policy(93, p.initialTrip, p.initialMeters, prior, p.trip,
                            p.tripOverrun ? 1 : 0, p.tripRounded ? 1 : 0) == 1;
                    p.tripOverrun = true;
                    p.entryObserved = false;
                    p.entryTrip = -1;
                }
                if (remaining == -3 || remaining == -1) {
                    p.hasAnchor = false;
                    p.seenUnanchored = false;
                    p.entryObserved = false;
                    p.entryTrip = -1;
                }
            }
            if (p.tripOverrun && p.tripRounded && finePassage(p.initialTrip, p.initialMeters, p.trip)) {
                p.tripRounded = false;
            }
            if (!p.blocked) p.estimate = remaining;
            return p.estimate;
        } catch (Exception ignored) { return display; }
    }

    static boolean isCoarseTripStep(int priorTrip, int trip) {
        return policy(75, priorTrip, trip, 0, 0, 0, 0) == 1;
    }

    static boolean finePassage(int initialTrip, int initialMeters, int trip) {
        return policy(76, initialTrip, initialMeters, trip, 0, 0, 0) == 1;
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

    // Shared in-process JNI entry. No binder or hub call on the TBT path.
    static int policy(int op, int a, int b, int c, int d, long x, long y) {
        return WirelessPolicy.decide(op, a, b, c, d, x, y);
    }

    static boolean policyReady() {
        return policy(70, 0, 0, 0, 0, 0, 0) == 180;
    }

    static int signedAngle(int angle) {
        int result = policy(70, angle, 0, 0, 0, 0, 0);
        return result < 0 ? 0 : result - 180;
    }

    static final int ANGLE_INVALID = 2;
    static int angleSign(int angle, boolean present) {
        int result = policy(71, angle, present ? 1 : 0, 0, 0, 0, 0);
        return result < 0 ? ANGLE_INVALID : result - 1;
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

    public static synchronized int projection(Object owner, Object component, Object route, int original) {
        return projection(owner, component, route, original, false);
    }

    // Only DanpungCpTurn can authorize a missing icon on an unclassified turn.
    static synchronized int projection(Object owner, Object component, Object route, int original, boolean approved) {
        if (original != 0) return original;
        try {
            int[] f = facts(owner, component, route);
            if (f == null) return original;
            int icon = policy(74, f[0], f[1], f[2], f[3], f[5], f[4] | (approved ? 2 : 0));
            return icon > 0 ? icon : original;
        } catch (Throwable ignored) { return original; }
    }

    static int roundProjection(int degrees) {
        return Math.max(0, policy(72, degrees, 0, 0, 0, 0, 0));
    }

    public static synchronized int[] format(Object owner, Object component, Object route, int projectionIcon) {
        return format(owner, component, route, projectionIcon, false);
    }

    static synchronized int[] format(Object owner, Object component, Object route, int projectionIcon, boolean approved) {
        try {
            int[] f = facts(owner, component, route);
            if (f == null || f[5] == 0 || projectionIcon == 0) return null;
            int packed = policy(73, f[0], f[1], f[2], f[3], f[5], f[4] | (approved ? 2 : 0));
            if (packed < 0) return null;
            int step = component instanceof Integer ? DanpungStandard.cpStep(((Integer) component).intValue(), f[7]) : 0;
            return stockTurn(step, packed >>> 16, packed & 65535, projectionIcon, DanpungCpTurn.turnMeters(f[6]));
        } catch (Throwable ignored) { return null; }
    }

    static boolean explicitArrival() {
        try { return "1".equals(android.os.SystemProperties.get("persist.danpung.arrival", "")); }
        catch (Throwable unavailable) { return false; }
    }

    // With the shared option enabled, a near destination is still a destination.
    // Only the phone's Arrived state produces type 3. Keep this true on angle reuse too.
    static int[] stockTurn(int step, int shape, int direction, int icon, int meters) {
        if (shape >= 112 && shape <= 114 && explicitArrival()) {
            DanpungStandard.releaseHold();
            return new int[] {shape, 0, 0, 65535};
        }
        return DanpungStandard.stockHeld(step, shape, direction, icon, 0, meters);
    }

    static int[] nativeTurn(int type, int driving, int junction, int angle, boolean present, int state) {
        int packed = policy(73, type, driving, junction, angle, state, present ? 1 : 0);
        return packed < 0 ? null : new int[] { packed >>> 16, packed & 65535 };
    }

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
        return declared(object.getClass(), name).get(object);
    }

    static int integer(Object object, String name) throws Exception {
        Field f = declared(object.getClass(), name);
        if (f.getType() == Integer.TYPE) return f.getInt(object);
        Object value = f.get(object);
        if (!(value instanceof Integer)) throw new IllegalArgumentException("unexpected numeric field");
        return ((Integer) value).intValue();
    }

    static synchronized void resetForTest() {
        DISTANCE.clear(); ANGLE.clear(); clearAllProgress(); ROUTE_BEGIN_SEEN.clear();
        DanpungStandard.resetHold();
    }
}
