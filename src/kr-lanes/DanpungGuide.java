package kr.danpung;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;

import java.lang.reflect.Method;

public final class DanpungGuide {
    static final String KEY_AA = "sys.danpung.aa";
    static final String KEY_CP = "sys.danpung.cp";
    static final long STALE_MS = 15000L;
    static final long HEART_MS = 5000L;
    static final long LOST_MS = 60000L;
    static final long THROTTLE_MS = 250L;
    static final long READ_CACHE_MS = 200L;
    static final long NAVI_TICK_MS = 1000L;
    static final long NAVI_HOLD_MS = 3000L;
    static final long LABEL_MIN_MS = 250L;
    static final long REMAIN_RETRY_MS = 60000L;
    /** A denied sys.danpung.* write is tried again after this long (slow init, transient refusal). */
    static final long DENIED_RETRY_MS = 60000L;
    /** RemainDis off form sent by stock navigation at start-up. */
    static final int[] OFF = {0xFFFF, 15, 15, 0};

    /** Label owner state of one process role. */
    static final class Label {
        boolean on;
        int[] last;
        long at;
        boolean pendingClear;
        boolean pendingSet;
        int[] desired;
        int desiredMeters = -1;
        Object cluster;
        Object lastCluster;
        String role;
    }

    /** Writer state of one phone role (aa = GPM, cp = DiPO). */
    static final class Pub {
        final String role;
        final String key;
        int live;
        int n;
        long lt;
        int bt = -1;
        int bd = -1;
        int ls = -1;
        int lc = -1;
        int ld = -1;
        int seq;
        boolean shown;
        String last;
        long lastWrite;
        long lastTbt;
        boolean checked;
        boolean denied;
        long deniedAt;
        boolean pending;
        Object cluster;
        final Label label = new Label();
         
        boolean rich;
        boolean richBlocked;
        /** The bridge is holding through phone silence: rich age says nothing until the phone resumes. */
        boolean richHeld;
        int richLaneCount;
        long richAt;
        /** A later actual lane writer displaced this process; heartbeat never reclaims it. */
        boolean superseded;
        long peerLtAtClaim = -1;
        /** Keep the ownership receipt after end() resets the exported lt to zero. */
        long ownedLt;
        /** Real guidance-start claim; repeated TBT updates and heartbeats never advance it. */
        long claimAt;
        boolean ended;
         
        int laneFam;
         
        int knownBt = -1;
        int knownBd = -1;
         
        int staleBd = -1;
         
        String cpLabelLast;

        Pub(String role, String key) {
            this.role = role;
            this.key = key;
        }
    }

    /** Parsed phone hint as navi reads it. */
    static final class Hint {
        String role;
        String raw;
        int live;
        long up;
        int n;
        long lt;
        int bt;
        int bd;
        int ls;
        int lc;
        int ld;
        int sp;
    }

    static final Pub AA = new Pub("aa", KEY_AA);
    static final Pub CP = new Pub("cp", KEY_CP);
    interface CpDistance {
        int meters(Object route);
    }
    static volatile CpDistance cpDistance;
    static final Label NAVI = new Label();
    /** Host/DEX tests: set to run timers by hand (no Looper). */
    static Handler handler;
    static boolean noHandler;
    private static boolean heartOn;
    private static boolean naviTickOn;
    private static long naviLastHl;
    private static Object naviCluster;
    private static Hint cache;
    private static long cacheAt;
    private static boolean cacheValid;
    private static Method remain;
    private static Class<?> remainClass;
    private static long remainBroken;
    private static Object remainBrokenCluster;

    private DanpungGuide() {
    }

    static long now() {
        return SystemClock.elapsedRealtime();
    }

    // ------------------------------------------------------------------ phone side (GPM / DiPO)

    /** GPM updateTBTInfo, right before the OEM call: big arrow displayType, display distance, unit. */
    public static void aaTbt(Object cluster, int type, float dist, int unit) {
        tbt(AA, cluster, type, dist, unit);
    }

    /** DiPO e/u TBT call, right before the OEM call. */
    public static void cpTbt(Object cluster, int type, float dist, int unit) {
        tbt(CP, cluster, type, dist, unit);
    }

    /** Production CP tap shares the active maneuver distance with the main arrow. */
    public static void cpTbtRaw(Object cluster, int type, Object route) {
        CpDistance source = cpDistance;
        tbt(CP, cluster, type, source == null ? -1 : source.meters(route), 0);
    }

    static void tbt(Pub p, Object cluster, int type, float dist, int unit) {
        synchronized (DanpungLane.class) {
            tbt0(p, cluster, type, dist, unit);
        }
    }

    static void tbt0(Pub p, Object cluster, int type, float dist, int unit) {
        try {
            if (p.ended || (p.superseded && peer(p) == null)) {
                // A real TBT after an explicit end or expired peer lanes begins a new session, including TBT-only routes.
                Hint previousPeer = peer(p);
                p.ended = false; p.superseded = false; p.ownedLt = 0;
                p.claimAt = now(); p.peerLtAtClaim = previousPeer == null ? -1 : previousPeer.lt;
                releaseLabel(p.label);
            }
            boolean displaced = phoneSuperseded(p);
            boolean wasLive = p.live == 1, labelWasOn = p.label.on;
            p.bt = type;
            p.bd = meters(dist, unit);
            if (p == CP) staleGuard(p);
            if (!displaced) claim(p, cluster);
            p.cluster = cluster;
            p.live = displaced ? 0 : 1;
            p.lastTbt = now();
            if (p == AA && p.rich && !richFresh(p)) richInvalidate0(cluster);
            if (p != AA || (!p.rich && !p.richBlocked)) legacyOwner(p);
            if (p.shown) {
                label(p.label, cluster, laneMeters(p), p.role);
            } else {
                flushLabel(p.label, cluster, p.role);
            }
            publish(p, !wasLive || labelWasOn != p.label.on);
            heart();
            try { DanpungResend.poke(); } catch (Throwable ignored) { } 
        } catch (Throwable t) {
            
        }
    }

    /** Claim the shared distance display once when guidance starts, even if we never set a label. */
    static void claim(Pub p, Object cluster) {
        if (phoneSuperseded(p)) return;
        if (p.live != 1 || (cluster != null && p.cluster != null && cluster != p.cluster)) {
            Hint peer = peer(p);
            p.peerLtAtClaim = peer == null ? -1 : peer.lt;
            p.claimAt = now();
            labelOff(p.label, cluster, p.role, true);
        }
    }

    static void legacyOwner(Pub p) {
        int[] owner = p == AA ? DanpungTurn.owner() : null;
        if (owner != null) {
            p.ls = owner[0]; p.lc = owner[1]; p.ld = owner[2];
        } else {
            p.ls = typeSide(p.bt); p.lc = typeClass(p.bt); p.ld = p.bd;
        }
    }

    static boolean richFresh(Pub p) {
        long t = now();
        return p.rich && (p.richHeld || (t >= p.richAt && t - p.richAt <= STALE_MS));
    }

    /**
     * Distance label meters for active phone detailed lanes, or -1 (label OFF).
     * CarPlay iAP2 provides no per-lane distance, so CP always returns -1: activating CP
     * lanes only clears any leftover stock/AA RemainDis label and never shows or resends one.
     */
    static int laneMeters(Pub p) {
        if (p == CP) return -1;
        if (p == AA && (p.richBlocked || (p.rich && (!richFresh(p) || p.richLaneCount == 0)))) return -1;
        return p.ld;
    }

    /**
     * Invalidate cached CP turn/lane distances (CP.bd / CP.ld) when a turn is rejected,
     * cleared, expired, or the route index advances/restarts so stale initial meters never linger.
     */
    static void cpDistanceInvalidate(Object cluster) {
        synchronized (DanpungLane.class) {
            try {
                Pub p = CP;
                boolean changed = p.bd != -1 || p.ld != -1 || p.knownBd != -1 || p.staleBd != -1;
                p.bd = -1;
                p.ld = -1;
                p.knownBt = -1;
                p.knownBd = -1;
                p.staleBd = -1;
                p.cpLabelLast = null;
                boolean hadLabel = p.label.on || p.label.pendingSet || p.label.pendingClear;
                Object target = cluster != null ? cluster : p.cluster;
                if (hadLabel && !phoneSuperseded(p) && target != null) {
                    labelOff(p.label, target, p.role);
                }
                if (changed && p.live == 1 && !p.ended && !p.superseded) {
                    publish(p, true);
                }
            } catch (Throwable ignored) { }
        }
    }

    static void staleGuard(Pub p) {
        int bd = p.bd;
        if (bd < 0) return;
        if (p.staleBd >= 0 && bd != p.staleBd) p.staleBd = -1;
        if (p.knownBt >= 0 && p.bt != p.knownBt && bd == p.knownBd) p.staleBd = bd;
        p.knownBt = p.bt;
        p.knownBd = bd;
    }

    /**
     * A different rich receiver or cluster takes ownership of the shared label. The bridge calls
     * this once for that transition, before rich(). Keep the actual main-turn slot and raw decoder
     * state, but resolve an OFF through the normal retry machinery before the new lane label.
     */
    public static void richClaim(Object cluster) {
        synchronized (DanpungLane.class) {
            try {
                Pub p = AA;
                if (p.ended || (p.superseded && peer(p) == null)) {
                    Hint previousPeer = peer(p);
                    p.ended = false; p.superseded = false; p.ownedLt = 0;
                    p.claimAt = now(); p.peerLtAtClaim = previousPeer == null ? -1 : previousPeer.lt;
                    releaseLabel(p.label);
                }
                boolean displaced = phoneSuperseded(p);
                boolean needOff = !displaced && p.live == 1
                        && (cluster == null || p.cluster == null || cluster == p.cluster);
                if (!displaced) claim(p, cluster);
                p.cluster = cluster;
                p.live = displaced ? 0 : 1; p.lastTbt = now();
                p.rich = false; p.richHeld = false; p.richBlocked = true; p.richLaneCount = 0; p.richAt = 0;
                p.ls = 0; p.lc = 0; p.ld = -1;
                if (needOff) labelOff(p.label, cluster, p.role, true);
                publish(p, true);
                heart();
            } catch (Throwable ignored) {
                richInvalidate0(cluster);
            }
        }
    }

    /** Flush RemainDis OFF onto a reconnected cluster after a deferred ACT_END already ran end(CP, null), without ending a newer session. */
    static void cpDeferredLabelOff(Object cluster) {
        synchronized (DanpungLane.class) {
            try {
                if (cluster == null || CP.shown || clearSuperseded(CP)) return;
                labelOff(CP.label, cluster, CP.role, true);
            } catch (Throwable ignored) { }
        }
    }

    /**
     * Exact rich lane-owner metadata. laneCount describes the candidate frame, while n/shown are
     * changed only by sent() after the lane gate actually sends bytes. bt/bd remain the actual main
     * arrow's type/distance. A future lane step with no estimate must pass laneMeters=-1.
     */
    public static void rich(Object cluster, int laneCount, int side, int arrowClass, int laneMeters) {
        synchronized (DanpungLane.class) {
            try {
                if (laneCount < 0 || laneCount > 16 || side < -1 || side > 2
                        || arrowClass < -1 || arrowClass > 8 || laneMeters < -1) {
                    richInvalidate0(cluster);
                    return;
                }
                Pub p = AA;
                boolean displaced = phoneSuperseded(p);
                boolean newOwner = p.live != 1 || !p.rich || p.richLaneCount != laneCount
                        || p.ls != side || p.lc != arrowClass || (p.ld < 0) != (laneMeters < 0);
                boolean labelWasOn = p.label.on;
                claim(p, cluster);
                p.cluster = cluster;
                p.live = displaced ? 0 : 1;
                p.lastTbt = now();
                p.rich = true; p.richHeld = false; p.richBlocked = false; p.richAt = p.lastTbt; p.richLaneCount = laneCount;
                p.ls = side; p.lc = arrowClass; p.ld = laneMeters;
                if (p.shown) label(p.label, cluster, laneMeters(p), p.role);
                else flushLabel(p.label, cluster, p.role);
                publish(p, newOwner || labelWasOn != p.label.on);
                heart();
            } catch (Throwable ignored) {
                richInvalidate0(cluster);
            }
        }
    }

    /** Bad/stale rich data relinquishes its label. A later big-arrow-only callback cannot relabel it. */
    public static void richInvalidate(Object cluster) {
        synchronized (DanpungLane.class) { richInvalidate0(cluster); }
    }

    static void richInvalidate0(Object cluster) {
        try {
            Pub p = AA;
            phoneSuperseded(p);
            p.rich = false; p.richHeld = false; p.richBlocked = true; p.richLaneCount = 0; p.richAt = 0;
            p.ls = 0; p.lc = 0; p.ld = -1;
            labelOff(p.label, cluster == null ? p.cluster : cluster, p.role);
            publish(p, true);
        } catch (Throwable ignored) {
            // The caller still falls back to the original path.
        }
    }

    /** Meters from the cluster display distance: unit 0 m, 1 km; other units (miles, feet) unknown. */
    static int meters(float dist, int unit) {
        if (!(dist >= 0f) || dist > 1000000f) return -1;
        if (unit == 0) return Math.round(dist);
        if (unit == 1) return Math.round(dist * 1000f);
        return -1;
    }

    /**
     * Side of a cluster TBT displayType (GPM setTurnDisplayType codes, plus setRampDisplayType: off-ramp
     * 0x51 right / 0x52 left, on-ramp and fork 0xad right / 0xae left): 1 left, 2 right, 0 straight/none.
     */
    static int typeSide(int type) {
        if (type == 0x51 || type == 0xad) return 2;
        if (type == 0x52 || type == 0xae) return 1;
        if (type >= 0x42 && type <= 0x44) return 2;
        if (type == 0x49) return 2;
        if (type >= 0x45 && type <= 0x48) return 1;
        return 0;
    }

    /** Lane arrow class of a displayType: 1 straight, 2..4 right, 5 U-turn, 6..8 left, 0 unknown. */
    static int typeClass(int type) {
        switch (type) {
            case 0x41: return 1;
            case 0x42: return 2;
            case 0x43: return 3;
            case 0x44: return 4;
            case 0x45: return 6;
            case 0x46: return 7;
            case 0x47: return 8;
            case 0x48:
            case 0x49: return 5;
            case 0x51:
            case 0xad: return 2;
            case 0x52:
            case 0xae: return 8;
            default: return 0;
        }
    }

    /** A phone lane frame was sent (n lanes; 0 = clear), with no highlight families (CP: label hidden). */
    static void sent(Pub p, Object cluster, int n) {
        sent(p, cluster, n, 0);
    }

    /**
     * A phone lane frame was sent (n lanes; 0 = clear). fam = highlight families of the frame actually sent
     * (DanpungLane.cpFam, CP only; AA ignores it).
     */
    static void sent(Pub p, Object cluster, int n, int fam) {
        try {
            boolean labelWasOn = p.label.on, wasShown = p.shown, wasSuperseded = p.superseded;
            Object prevCluster = p.cluster;
            long prevOwnedLt = p.ownedLt;
            int wasN = p.n;
            boolean reclaimedFromPeer = false;
            p.cluster = cluster;
            p.n = n;
            p.laneFam = n > 0 && p == CP ? fam & 30 : 0;
            if (n <= 0) p.cpLabelLast = null;
            if (n > 0) {
                // A real new lane set is the only reclaim authority. A TBT or heartbeat is not.
                Hint peer = peer(p);
                reclaimedFromPeer = wasSuperseded || (peer != null && peer.lt >= prevOwnedLt && (prevOwnedLt > 0 || wasShown));
                p.peerLtAtClaim = peer == null ? -1 : peer.lt;
                p.superseded = false;
                p.ended = false;
                p.live = 1;
                p.lastTbt = now();
                if (p == AA && !p.rich && p.richBlocked) {
                    // A fresh legacy lane frame may claim its own legacy owner again.
                    p.richBlocked = false;
                    legacyOwner(p);
                }
                p.lt = now();
                p.ownedLt = p.lt;
                p.shown = true;
                if (p == CP) {
                    boolean needClear = !wasShown || reclaimedFromPeer
                            || (cluster != null && prevCluster != null && cluster != prevCluster);
                    labelOff(p.label, cluster, p.role, needClear);
                } else if (!wasShown && laneMeters(p) < 0 && DanpungStockLanes.enabled()) {
                    // The previous label may belong to Navi, even with no local label state.
                    labelOff(p.label, cluster, p.role, true);
                } else {
                    label(p.label, cluster, laneMeters(p), p.role);
                }
            } else {
                p.shown = false;
                labelOff(p.label, cluster, p.role);
            }
            // The navi process and peer projection must see a new phone owner/reclaim without throttling.
            publish(p, reclaimedFromPeer || labelWasOn != p.label.on || wasShown != p.shown || wasN != p.n);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** A phone lane frame was skipped (stock lanes shown instead): the phone does not own the label. */
    static void skipped(Pub p, Object cluster) {
        try {
            boolean labelWasOn = p.label.on;
            if (!p.shown) {
                labelOff(p.label, cluster, p.role);
            }
            publish(p, labelWasOn != p.label.on);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** Guidance ended (clearHudExtras): label off, live=0 written once. */
    static void end(Pub p, Object cluster) {
        synchronized (DanpungLane.class) {
            end0(p, cluster);
        }
    }

    static void end0(Pub p, Object cluster) {
        try {
            boolean displaced = phoneSuperseded(p);
            boolean owned = p.live == 1 || p.label.on || p.label.pendingClear;
            p.shown = false;
            p.n = 0;
            p.live = 0;
            p.lt = 0; p.bt = -1; p.bd = -1; p.ls = -1; p.lc = -1; p.ld = -1;
            p.rich = false; p.richHeld = false; p.richBlocked = false; p.richLaneCount = 0; p.richAt = 0;
            p.laneFam = 0; p.knownBt = -1; p.knownBd = -1; p.staleBd = -1; p.cpLabelLast = null;
            p.ended = true;
            if (displaced) releaseLabel(p.label);
            else labelOff(p.label, cluster == null ? p.cluster : cluster, p.role, owned);
            publish(p, true);
            DanpungStandard.releaseHold(); 
            if (p == AA) {
                DanpungTurn.reset("end");
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static String body(Pub p) {
        return p.live + ";" + p.n + ";" + p.lt + ";" + p.bt + ";" + p.bd + ";" + p.ls + ";" + p.lc + ";" + p.ld + ";"
                + (p.label.on ? 1 : 0);
    }

    /** Fresh cross-process evidence of a nonempty lane frame; up is only a liveness clock. */
    static Hint peer(Pub p) {
        try {
            Hint h = parse(SystemProperties.get(p == AA ? KEY_CP : KEY_AA, ""), now());
            return h != null && h.n > 0 && h.n <= 16 && h.lt > 0 && h.lt <= h.up ? h : null;
        } catch (Throwable ignored) { return null; }
    }

    /**
     * Retire stale local output when the other phone process has actually claimed the shared
     * display. A heartbeat can make a hint fresh, but cannot advance its lane timestamp. Keep the
     * release latched when that hint later ages out, including failed-clear/set retries. An actual
     * nonempty lane send, or the first real TBT after an explicit end, can start a new claim. A peer
     * timestamp already observed at our next explicit sent() cannot undo that reclaim. Repeated
     * lane writes by both processes within the same clock millisecond cannot be totally ordered
     * by the existing property format; an unobserved equal timestamp conservatively wins cleanup.
     * Unknown/denied/malformed IPC retains the existing fail-open behaviour.
     */
    static boolean phoneSuperseded(Pub p) {
        synchronized (DanpungLane.class) {
            if (p.superseded) { releaseLabel(p.label); return true; }
            boolean hadState = p.live == 1 || p.n > 0 || p.shown || p.lt > 0 || p.rich
                    || p.label.on || p.label.pendingClear || p.label.pendingSet;
            if (!hadState) return false; // A never-owned TBT-only session must still start normally.
            return clearSuperseded(p);
        }
    }

    /**
     * Destructive cleanup has no authority merely because local guidance has already ended.
     * Keep the retained claim receipt when checking a late/duplicate clear against a newer
     * verified peer lane writer. A TBT-only peer or heartbeat is not a lane ownership claim.
     * This does not change the ordinary new-session/start rule in phoneSuperseded().
     */
    static boolean clearSuperseded(Pub p) {
        synchronized (DanpungLane.class) {
            if (p.superseded) { releaseLabel(p.label); return true; }
            Hint h = peer(p);
            long ownAt = Math.max(p.ownedLt, p.claimAt);
            if (h == null || h.lt < ownAt || (h.lt == ownAt && h.lt == p.peerLtAtClaim)) return false;
            p.superseded = true;
            p.live = 0; p.n = 0; p.shown = false; p.laneFam = 0; p.cpLabelLast = null;
            p.rich = false; p.richHeld = false; p.richBlocked = true; p.richLaneCount = 0; p.richAt = 0;
            p.ls = 0; p.lc = 0; p.ld = -1;
            releaseLabel(p.label);
            try { publish(p, true); } catch (Throwable ignored) { }
            return true;
        }
    }

    static boolean labelSuperseded(Label l) {
        return l == AA.label ? phoneSuperseded(AA) : l == CP.label && phoneSuperseded(CP);
    }

    /** Writes the property when a field changed (at most every 250 ms) or when forced (heartbeat, end). */
    static void publish(final Pub p, boolean force) {
        String b = body(p);
        long t = now();
        if (p.denied) {
            if (t >= p.deniedAt && t - p.deniedAt < DENIED_RETRY_MS) return;
            p.denied = false;
            p.checked = false;
        }
        if (!force && b.equals(p.last)) return;
        if (!force && p.lastWrite != 0 && t - p.lastWrite < THROTTLE_MS && t >= p.lastWrite) {
            if (!p.pending && post(new Runnable() {
                public void run() {
                    synchronized (DanpungLane.class) {
                        p.pending = false;
                        try {
                            publish(p, false);
                        } catch (Throwable e) {
                            // diagnostics only
                        }
                    }
                }
            }, THROTTLE_MS)) {
                p.pending = true;
            }
            return;
        }
        p.seq = (p.seq + 1) % 10000;
        String value = "1;" + t + ";" + b + ";" + p.seq;
        SystemProperties.set(p.key, value);
        p.last = b;
        p.lastWrite = t;
        if (!p.checked) {
            p.checked = true;
            boolean ok = value.equals(SystemProperties.get(p.key, ""));
            if (!ok) {
                p.denied = true;
                p.deniedAt = t;
            }
            DanpungLane.note(p.role, "ipc=" + (ok ? "ok" : "denied") + " key=" + p.key);
        }
        DanpungLane.note(p.role, "pub=" + value);
    }

    static boolean post(Runnable r, long delay) {
        try {
            if (noHandler) return false;
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            return handler.postDelayed(r, delay);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 5 s heartbeat while a phone role is live; writes live=0 after 60 s without a TBT update (AA with a main still kept: HOLD_MS). */
    static void heart() {
        if (heartOn) return;
        heartOn = post(new Runnable() {
            public void run() {
                heartOn = false;
                beat();
            }
        }, HEART_MS);
    }

    static void beat() {
        synchronized (DanpungLane.class) {
            beat0();
        }
    }

    static void beat0() {
        try {
            DanpungAaLink.beat(now()); 
            boolean any = false;
            Pub[] all = {AA, CP};
            for (int i = 0; i < all.length; i++) {
                Pub p = all[i];
                if (phoneSuperseded(p)) continue;
                if (p == AA && p.rich && !richFresh(p)) richInvalidate0(p.cluster);
                // The stock gate must not open under a main the AA role still answers for. A held rich
                // main ends in beat() above; a main with no rich stream behind it is blanked here.
                boolean main = p == AA && DanpungAaLink.mainKept();
                if (p.live == 1 && (now() < p.lastTbt || now() - p.lastTbt > (main ? DanpungNav.HOLD_MS : LOST_MS))) {
                    if (main) DanpungAaLink.dropMain();
                    DanpungLane.note(p.role, "guide lost: no TBT for 60 s");
                    end(p, null);
                }
                if (p.label.pendingClear || p.label.pendingSet) {
                    flushLabel(p.label, p.cluster, p.role);
                    if ((p.label.pendingClear || p.label.pendingSet) && p.label.cluster != null) any = true;
                }
                if (p.live != 1) continue;
                publish(p, true);
                any = true;
            }
            if (any) heart();
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    // ------------------------------------------------------------------ navi side

    /** Newest live, fresh phone hint (aa or cp), or null. Cached 200 ms. */
    static Hint phone() {
        try {
            long t = now();
            if (cacheValid && t >= cacheAt && t - cacheAt < READ_CACHE_MS) return cache;
            Hint a = parse(SystemProperties.get(KEY_AA, ""), t);
            Hint c = parse(SystemProperties.get(KEY_CP, ""), t);
            if (a != null) a.role = "aa";
            if (c != null) c.role = "cp";
            cache = a == null ? c : c == null ? a : a.up >= c.up ? a : c;
            cacheAt = t;
            cacheValid = true;
            return cache;
        } catch (Throwable e) {
            return null;
        }
    }

    static void forget() {
        cacheValid = false;
    }

    /** Parses one value; null for anything not format 1, not live or older than 15 s. */
    static Hint parse(String s, long t) {
        try {
            if (s == null || s.length() == 0 || s.length() > 91) return null;
            String[] v = s.split(";", -1);
            if (v.length != 12 || !"1".equals(v[0])) return null;
            Hint h = new Hint();
            h.raw = s;
            h.up = Long.parseLong(v[1]);
            h.live = Integer.parseInt(v[2]);
            h.n = Integer.parseInt(v[3]);
            h.lt = Long.parseLong(v[4]);
            h.bt = Integer.parseInt(v[5]);
            h.bd = Integer.parseInt(v[6]);
            h.ls = Integer.parseInt(v[7]);
            h.lc = Integer.parseInt(v[8]);
            h.ld = Integer.parseInt(v[9]);
            h.sp = Integer.parseInt(v[10]);
            Integer.parseInt(v[11]);
            if (h.live != 1 || t < h.up || t - h.up > STALE_MS) return null;
            return h;
        } catch (Throwable e) {
            return null;
        }
    }

    static void naviGated(Object cluster, Hint h, int ld) {
        try {
            naviCluster = cluster;
            naviLastHl = now();
            if (h != null && h.sp == 1) {
                // The phone already claimed the display. A late navi OFF would erase its new label.
                releaseLabel(NAVI);
            } else if (h == null) {
                labelOff(NAVI, cluster, "stocknavi");
            } else {
                label(NAVI, cluster, ld, "stocknavi");
            }
            naviTick();
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** Navi passed or blocked a frame without the gate: drop its label (and the hold). */
    static void naviOff(Object cluster) {
        try {
            naviLastHl = 0;
            Hint h = phone();
            if (h != null && h.sp == 1) releaseLabel(NAVI);
            else labelOff(NAVI, cluster, "stocknavi");
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static void naviTick() {
        if (naviTickOn) return;
        naviTickOn = post(new Runnable() {
            public void run() {
                naviTickOn = false;
                naviBeat();
            }
        }, NAVI_TICK_MS);
    }

    static void naviBeat() {
        synchronized (DanpungLane.class) {
            naviBeat0();
        }
    }

    /** Safety net: label off when no gated decision came for NAVI_HOLD_MS or the hint is gone. */
    static void naviBeat0() {
        try {
            Hint h = phone();
            if (h != null && h.sp == 1) {
                releaseLabel(NAVI);
                return;
            }
            if (h == null || now() - naviLastHl > NAVI_HOLD_MS) {
                labelOff(NAVI, naviCluster, "stocknavi");
                if (NAVI.pendingClear) naviTick();
                return;
            }
            if (NAVI.pendingClear || NAVI.pendingSet) flushLabel(NAVI, naviCluster, "stocknavi");
            naviTick();
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    // ------------------------------------------------------------------ RemainDis label

    /** updateRemainDis arguments for a distance in meters, or null (no label). TG is always 0. */
    static int[] remain(int m) {
        if (m < 0) return null;
        if (m < 100) return new int[] {m, 0, 0, 0};
        if (m < 1000) {
            int r = (m + 5) / 10 * 10;
            if (r < 1000) return new int[] {r, 0, 0, 0};
            m = r;
        }
        if (m < 100000) return new int[] {m / 1000, 1, (m % 1000) / 100, 0};
        return null;
    }

    static void label(Label l, Object cluster, int meters, String role) {
        int[] want = remain(meters);
        if (want == null) {
            labelOff(l, cluster, role);
            return;
        }
        l.desired = want; l.desiredMeters = meters; l.pendingSet = true;
        flushLabel(l, cluster, role);
    }

    static void labelOff(Label l, Object cluster, String role) {
        labelOff(l, cluster, role, false);
    }

    static void labelOff(Label l, Object cluster, String role, boolean force) {
        if (labelSuperseded(l)) return;
        l.desired = null; l.desiredMeters = -1; l.pendingSet = false;
        if (!force && !l.on && !l.pendingClear) return;
        l.pendingClear = true;
        flushLabel(l, cluster, role);
    }

    /** Forget a previous writer after another writer has already claimed the physical display. */
    static void releaseLabel(Label l) {
        l.on = false; l.last = null; l.at = 0; l.pendingClear = false; l.pendingSet = false;
        l.desired = null; l.desiredMeters = -1; l.cluster = null; l.lastCluster = null; l.role = null;
    }

    /** Pending clear is resolved before the same-value fast path or any replacement label. */
    static void flushLabel(Label l, Object cluster, String role) {
        if (labelSuperseded(l)) return;
        if (cluster != null) l.cluster = cluster;
        l.role = role;
        if (l.pendingClear) {
            if (!call(l.cluster, OFF, role)) { retryLabel(l); return; }
            l.on = false; l.last = null; l.lastCluster = null; l.at = 0; l.pendingClear = false;
            DanpungLane.note(role, "remain=off");
        }
        if (!l.pendingSet || l.desired == null) return;
        if (l.on && l.lastCluster == l.cluster && same(l.last, l.desired)) { l.pendingSet = false; return; }
        long t = now();
        if (l.on && l.lastCluster == l.cluster && t >= l.at && t - l.at < LABEL_MIN_MS) { retryLabel(l); return; }
        if (!call(l.cluster, l.desired, role)) { retryLabel(l); return; }
        int[] want = l.desired;
        l.on = true; l.last = want; l.lastCluster = l.cluster; l.at = t; l.pendingSet = false;
        DanpungLane.note(role, "remain=" + want[0] + "," + want[1] + "," + want[2] + "," + want[3] + " m=" + l.desiredMeters);
    }

    static void retryLabel(Label l) {
        if (l.cluster == null) return;
        if ("stocknavi".equals(l.role)) naviTick();
        else heart();
    }

    static boolean same(int[] a, int[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    /** NavigationCluster.updateRemainDis(IIII) by cached reflection; disabled 60 s after a failure. */
    static boolean call(Object cluster, int[] v, String role) {
        if (cluster == null) return false;
        long t = now();
        if (remainBroken != 0 && remainBrokenCluster == cluster && t >= remainBroken
                && t - remainBroken < REMAIN_RETRY_MS) return false;
        try {
            if (remain == null || remainClass != cluster.getClass()) {
                remain = cluster.getClass().getMethod("updateRemainDis", int.class, int.class, int.class, int.class);
                remainClass = cluster.getClass();
            }
            remain.invoke(cluster, Integer.valueOf(v[0]), Integer.valueOf(v[1]), Integer.valueOf(v[2]),
                    Integer.valueOf(v[3]));
            remainBroken = 0;
            remainBrokenCluster = null;
            return true;
        } catch (Throwable e) {
            remainBroken = t == 0 ? 1 : t;
            remainBrokenCluster = cluster;
            remain = null;
            DanpungLane.note(role, "remain disabled 60 s: " + e);
            return false;
        }
    }

    /** Host tests: back to the start state. */
    static void resetForTest() {
        Pub[] all = {AA, CP};
        for (int i = 0; i < all.length; i++) {
            Pub p = all[i];
            p.live = 0; p.n = 0; p.lt = 0; p.bt = -1; p.bd = -1; p.ls = -1; p.lc = -1; p.ld = -1; p.seq = 0;
            p.shown = false; p.last = null; p.lastWrite = 0; p.lastTbt = 0; p.checked = false; p.denied = false; p.deniedAt = 0;
            p.pending = false; p.cluster = null; releaseLabel(p.label);
            p.rich = false; p.richHeld = false; p.richBlocked = false; p.richLaneCount = 0; p.richAt = 0;
            p.superseded = false; p.peerLtAtClaim = -1; p.ownedLt = 0; p.claimAt = 0; p.ended = false;
            p.laneFam = 0; p.knownBt = -1; p.knownBd = -1; p.staleBd = -1; p.cpLabelLast = null;
        }
        releaseLabel(NAVI);
        heartOn = false; naviTickOn = false; naviLastHl = 0; naviCluster = null;
        DanpungResend.resetForTest();
        cacheValid = false; remain = null; remainClass = null; remainBroken = 0; remainBrokenCluster = null;
    }
}
