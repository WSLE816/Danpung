package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;

import java.lang.reflect.Method;

public final class DanpungTurn {
    static final String SPLIT_KEY = "persist.danpung.turn.split";
    static final String TAG = "DanpungTurn";
    static final int EV_DUMP = 0x21;
    static final int EV_LANES = 0x22;
    static final long FRESH_MS = 3000L;
    static final long FLIP_WINDOW_MS = 10000L;
    static final long DISARM_MS = 30000L;
    static final long STARVE_MS = 5000L;
    static final long BURST_MS = 1000L;
    static final long STAT_MS = 60000L;
    static final int SLOTS = 4;
    /** A distance this soon after a turn call is that turn's own. */
    static final long PAIR_MS = 200L;
    /** Continuity candidates: entries seen this recently. */
    static final long ATTR_MS = 5000L;

    /** One manoeuvre signature with its last raw turn and distance arguments. */
    static final class Entry {
        int sig;
        String road;
        int side;
        int ev;
        int ang;
        int num;
        int meters = -1;
        int b;
        int unit;
        boolean hasDist;
        long seen;
        /** Time of the last distance attributed to this entry. */
        long distAt;
        char src;
    }

    static final Entry[] TABLE = new Entry[SLOTS];
    private static int z0;
    static boolean broken;
    static boolean armed;
    static int slot;
    static boolean slotValid;
    static long[] flips = new long[2];
    static int flipCount;
    static long lastFlip;
    static long lastPass;
    static char burst = '-';
    static int burstTurns;
    static int burstDists;
    static long burstAt;
    static int lastN;
    static boolean lastNValid;
    static int lastL;
    static boolean lastLValid;
    static int lastTurnSig;
    static long lastTurnAt;
    static boolean lastTurnValid;
    // The semantic event of the main-display slot. Never reconstruct NAME_CHANGE
    // from its OEM straight icon: that would create a false lane recommendation.
    static int emittedEvent = -1;
    static int emittedSide;
    static int emittedMeters = -1;
    static int tunnelMeters = -1;
    
    static int emittedType;
    static boolean arrivalOnEnd;
    static int nPair, nCont, nNone;
    static final String[] ROADS = new String[16];
    static int roadNext;
    static int laneOwner;
    static boolean laneOwnerValid;
    static int seq;
    static long statAt;
    static int nN, nL, nFlips, nDrops, nReplays;
    static long armedSince, armedTotal;
    private static final ThreadLocal<Boolean> REPLAY = new ThreadLocal<Boolean>();
    private static Method turnM, distM;

    private DanpungTurn() {
    }

    static long now() {
        return SystemClock.elapsedRealtime();
    }

    static boolean splitOn() {
        return true;
    }

    /** G4: every onNextTurn call. false = drop it (the OEM method returns at once). */
    public static boolean in(Object mgr, String road, int side, int ev, int ang, int num) {
        if (broken) {
            DanpungAaLink.turnPassed(mgr, side, ev);
            return true;
        }
        try {
            if (Boolean.TRUE.equals(REPLAY.get())) {
                noteEmitted(ev, side, DanpungAaLink.turnType(mgr, ev, side));
                DanpungAaLink.turnPassed(mgr, side, ev);
                Entry e = find(sig(ev, side));
                if (e != null) {
                    slot = e.sig;
                    slotValid = true;
                }
                lastPass = now();
                return true;
            }
            long t = now();
            if (burst != '-' && t - burstAt > BURST_MS) burst = '-';
            if (ev == EV_DUMP) {
                if (road != null && road.startsWith("S ")) {
                    burst = 'S'; burstTurns = 1; burstDists = 1; burstAt = t;
                } else if (road != null && road.startsWith("P ")) {
                    burst = 'P'; burstTurns = 0; burstDists = 1; burstAt = t;
                }
                return DanpungLog.on();
            }
            if (ev == EV_LANES) {
                if (burst != '-' && lastNValid) {
                    laneOwner = lastN;
                    laneOwnerValid = true;
                }
                burst = '-';
                return true;
            }
            if (ev >= 0x20) return true;
            char src = 'L';
            char b = burst;
            if (burst != '-' && burstTurns > 0) {
                burstTurns--;
                src = 'N';
            }
            int s = sig(ev, side);
            lastTurnSig = s;
            lastTurnAt = t;
            lastTurnValid = true;
            Entry old = find(s);
            boolean flip = slotValid && s != slot && old != null && t - old.seen <= FLIP_WINDOW_MS;
            Entry e = old != null ? old : take(s);
            e.road = road; e.side = side; e.ev = ev; e.ang = ang; e.num = num; e.seen = t; e.src = src;
            if (src == 'N') {
                lastN = s;
                lastNValid = true;
            } else {
                lastL = s;
                lastLValid = true;
            }
            if (src == 'N') nN++; else nL++;
            if (flip) flip(t, slot, s);
            boolean pass = DanpungAaLink.currentMain(mgr, ev, side) || decide(mgr, s, t);
            if (pass) {
                noteEmitted(ev, side, DanpungAaLink.turnType(mgr, ev, side));
                DanpungAaLink.turnPassed(mgr, side, ev);
                slot = s;
                slotValid = true;
                lastPass = t;
            }
            log("turn ts=" + t + " seq=" + (++seq) + " b=" + b + " src=" + src + " ev=" + ev + " side=" + side
                    + " road=" + road(road) + " ang=" + ang + " num=" + num + " act=" + (pass ? "pass" : "drop")
                    + " arm=" + (armed ? 1 : 0) + " sig=" + hex(s));
            return pass;
        } catch (Throwable e) {
            fail(e);
            DanpungAaLink.turnPassed(mgr, side, ev);
            return true;
        }
    }

    /** G5: every onNextTurnDistance call. false = drop it. */
    public static boolean dist(Object mgr, int meters, int b, int unit) {
        if (broken) return true;
        try {
            long t = now();
            if (Boolean.TRUE.equals(REPLAY.get())) {
                lastPass = t;
                DanpungAaLink.distancePassed(mgr, meters);
                return true;
            }
            if (burst != '-' && t - burstAt > BURST_MS) burst = '-';
            char src = 'L';
            char tag = burst;
            if (burst != '-' && burstDists > 0) {
                burstDists--;
                src = 'N';
            }
            Entry e = null;
            String how = "none";
            int d = 0;
            boolean cont = false;
            if (lastTurnValid && t >= lastTurnAt && t - lastTurnAt <= PAIR_MS) {
                e = find(lastTurnSig);
                how = "pair";
                if (e != null && e.hasDist && meters > e.meters + 50) how = "pair-new";
            } else {
                Entry best = null;
                int bestAbs = 0;
                for (int i = 0; i < SLOTS; i++) {
                    Entry c = TABLE[i];
                    if (c == null || !c.hasDist || t - c.seen > ATTR_MS) continue;
                    int diff = c.meters - meters;
                    long allow = 30L + 50L * (t - c.distAt) / 1000L;
                    if (diff < -30 || diff > allow) continue;
                    int abs = diff < 0 ? -diff : diff;
                    if (best == null || abs < bestAbs || (abs == bestAbs && c.seen > best.seen)) {
                        best = c;
                        bestAbs = abs;
                        d = diff;
                    }
                }
                if (best != null) {
                    e = best;
                    how = "cont";
                    cont = true;
                }
            }
            lastTurnValid = false;
            if (e == null) {
                how = "none";
                nNone++;
            } else if (cont) {
                nCont++;
            } else {
                nPair++;
            }
            if (e != null) {
                e.meters = meters; e.b = b; e.unit = unit; e.hasDist = true; e.seen = t; e.distAt = t;
            }
            boolean pass = DanpungAaLink.currentDistance(mgr) || !armed || e == null || decide(mgr, e.sig, t);
            if (pass) {
                lastPass = t;
                DanpungAaLink.distancePassed(mgr, meters);
            }
            log("dist ts=" + t + " seq=" + (++seq) + " b=" + tag + " src=" + src + " m=" + meters + " unit=" + unit
                    + " sig=" + (e == null ? "-" : hex(e.sig)) + " act=" + (pass ? "pass" : "drop")
                    + " attr=" + how + " d=" + (cont ? String.valueOf(d) : "-"));
            return pass;
        } catch (Throwable e) {
            fail(e);
            return true;
        }
    }

    static void flip(long t, int from, int to) {
        nFlips++;
        lastFlip = t;
        flips[flipCount % 2] = t;
        flipCount++;
        Entry a = find(from), c = find(to);
        log("flip ts=" + t + " from=" + hex(from) + " to=" + hex(to) + " src=" + (a == null ? '?' : a.src) + "->"
                + (c == null ? '?' : c.src) + " dnear=" + near(a, c) + " dfar=" + far(a, c));
        if (!armed && flipCount >= 2 && t - Math.min(flips[0], flips[1]) <= FLIP_WINDOW_MS && splitOn()) {
            armed = true;
            armedSince = t;
            log("arm ts=" + t);
        }
    }

    static int near(Entry a, Entry c) {
        if (a == null || c == null) return -1;
        return Math.min(m(a), m(c));
    }

    static int far(Entry a, Entry c) {
        if (a == null || c == null) return -1;
        return Math.max(a.meters, c.meters);
    }

    static int m(Entry e) {
        return e.meters < 0 ? ((z0 - 1) >>> 1) : e.meters;
    }

    /** true = the callback for sig may reach the OEM slot. Replays the chosen manoeuvre when needed. */
    static boolean decide(Object mgr, int s, long t) {
        if (!armed) return true;
        if (!splitOn()) {
            disarm(t, "off");
            return true;
        }
        if (t - lastFlip > DISARM_MS) {
            disarm(t, "noflip");
            return true;
        }
        if (lastPass != 0 && t - lastPass > STARVE_MS) {
            disarm(t, "starve");
            return true;
        }
        Entry c = choose(t);
        if (c == null) {
            disarm(t, "nofresh");
            return true;
        }
        if (c.sig == s) return true;
        nDrops++;
        if (!slotValid || slot != c.sig) replay(mgr, c);
        return false;
    }

    /** The far fresh entry (B), unless exactly one of the two fresh entries is a minor step. */
    static Entry choose(long t) {
        Entry x = null, y = null;
        for (int i = 0; i < SLOTS; i++) {
            Entry e = TABLE[i];
            if (e == null || t - e.seen > FRESH_MS) continue;
            if (x == null || e.seen > x.seen) {
                y = x;
                x = e;
            } else if (y == null || e.seen > y.seen) {
                y = e;
            }
        }
        if (x == null) return null;
        if (y == null) return x;
        Entry nearE = m(x) <= m(y) ? x : y;
        Entry farE = nearE == x ? y : x;
        boolean mn = minor(nearE.ev), mf = minor(farE.ev);
        if (mn && !mf) return farE;
        if (mf && !mn) return nearE;
        return farE;
    }

    /** AA NextTurnEnum UNKNOWN 0, NAME_CHANGE 2, STRAIGHT 14. */
    static boolean minor(int ev) {
        return ev == 0 || ev == 2 || ev == 14;
    }

    static void replay(Object mgr, Entry c) {
        try {
            if (turnM == null) {
                turnM = mgr.getClass().getMethod("onNextTurn", String.class, int.class, int.class, int.class, int.class);
                distM = mgr.getClass().getMethod("onNextTurnDistance", int.class, int.class, int.class);
            }
            REPLAY.set(Boolean.TRUE);
            try {
                turnM.invoke(mgr, c.road, Integer.valueOf(c.side), Integer.valueOf(c.ev), Integer.valueOf(c.ang),
                        Integer.valueOf(c.num));
                if (c.hasDist) {
                    distM.invoke(mgr, Integer.valueOf(c.meters), Integer.valueOf(c.b), Integer.valueOf(c.unit));
                }
            } finally {
                REPLAY.set(Boolean.FALSE);
            }
            slot = c.sig;
            slotValid = true;
            nReplays++;
            log("replay sig=" + hex(c.sig) + " m=" + c.meters);
        } catch (Throwable e) {
            disarm(now(), "replay " + e);
        }
    }

    static void disarm(long t, String why) {
        if (armed) {
            armedTotal += t - armedSince;
            log("disarm ts=" + t + " why=" + why);
        }
        armed = false;
        flipCount = 0;
        flips[0] = flips[1] = 0;
    }

    static int[] owner() {
        try {
            if (broken) return null;
            long t = now();
            if (!armed) {
                Entry raw = slotValid ? find(slot) : null;
                if (raw == null || t - raw.seen > FRESH_MS) return null;
                return new int[] {raw.side == 1 || raw.side == 2 ? raw.side : 0,
                        arrowClass(raw.ev, raw.side), raw.meters};
            }
            Entry e = laneOwnerValid ? find(laneOwner) : null;
            if (e == null || t - e.seen > FRESH_MS) {
                Entry x = null;
                Entry any = null;
                for (int i = 0; i < SLOTS; i++) {
                    Entry c = TABLE[i];
                    if (c == null || t - c.seen > FRESH_MS) continue;
                    if (any == null || m(c) < m(any)) any = c;
                    if (arrowClass(c.ev, c.side) == 0) continue;
                    if (x == null || m(c) < m(x)) x = c;
                }
                e = x != null ? x : any;
            }
            if (e == null) return null;
            int side = e.side == 1 || e.side == 2 ? e.side : 0;
            return new int[] {side, arrowClass(e.ev, e.side), e.meters};
        } catch (Throwable x) {
            return null;
        }
    }

    /** Side hint for the AA lane encoder: owner side while armed, else -1 (use mTurnSide). */
    static int ownerSide() {
        int[] o = owner();
        return o == null ? -1 : o[0];
    }

    static int arrowClass(int ev, int side) {
        boolean l = side == 1, r = side == 2;
        switch (ev) {
            case 4: case 11: case 12: case 13: return l ? 7 : r ? 3 : 0;
            case 3: case 7: case 8: case 9: case 10: return l ? 8 : r ? 2 : 0;
            case 5: return l ? 6 : r ? 4 : 0;
            case 6: return 5;
            case 14: return 1;
            default: return 0;
        }
    }

    static int sig(int ev, int side) {
        return 0x7e000000 | ((ev & 0xff) << 8) | (side & 0xff);
    }

    static void noteEmitted(int event, int side, int type) {
        synchronized (DanpungLane.class) {
            if (event != emittedEvent || side != emittedSide) emittedMeters = -1;
            emittedEvent = event;
            emittedSide = side;
            emittedType = type;
        }
    }

    /** Complete rich-message scope: the next independent callback is legacy again. */
    static void richEnd() {
        burst = '-'; burstTurns = 0; burstDists = 0;
    }

    /** A validated 8007 belongs to semantic step zero, not a continuity guess. */
    static boolean richDistance(int event, int side) {
        int expected = sig(event, side);
        if (slotValid && slot == expected && emittedEvent == event && emittedSide == side
                && find(expected) != null) {
            lastTurnSig = expected; lastTurnAt = now(); lastTurnValid = true;
            burst = 'P'; burstTurns = 0; burstDists = 1; burstAt = now();
            return true;
        }
        return false;
    }

    /**
     * AX1 AA turn list only. Undo the main display's ramp remap before the
     * list cache compares its key. A real fork also uses AD/AE, with angle 0.
     * Require agreement with the manager's event, side and corrected angle.
     */
    public static int hudIcon(int icon, int event, int side, int angle) {
        int original;
        if (event == 7 && side == 2 && icon == 0xad && angle == 30) original = 0xa1;
        else if (event == 7 && side == 1 && icon == 0xae && angle == 330) original = 0xa2;
        else if (event == 8 && side == 2 && icon == 0x51 && angle == 30) original = 0xa4;
        else if (event == 8 && side == 1 && icon == 0x52 && angle == 330) original = 0xa5;
        else return icon;
        return DanpungProjectionNight.registeredAx1() ? original : icon;
    }

    /** Integrated PR #75 main TBT format; unknown semantics keep the OEM arguments. */
    public static int[] standard(int icon, float direction, float distance, int unit) {
        try {
            int visible = tunnelMeters;
            tunnelMeters = -1;
            if (broken || emittedEvent < 0 || !(distance >= 0f)) return null;
            // PR #75 uses the raw meter callback, not its rounded km/mi/ft/yd
            // display value; AR window and 20 m boundaries must not move with units.
            
            return DanpungStandard.formatHeld(emittedEvent, emittedSide, icon, (int) direction,
                    visible > 0 ? visible : emittedMeters, emittedType);
        } catch (Throwable t) {
            return null;
        }
    }

    static Entry find(int s) {
        for (int i = 0; i < SLOTS; i++) {
            if (TABLE[i] != null && TABLE[i].sig == s) return TABLE[i];
        }
        return null;
    }

    static Entry take(int s) {
        int pick = 0;
        for (int i = 0; i < SLOTS; i++) {
            if (TABLE[i] == null) {
                pick = i;
                break;
            }
            if (TABLE[i].seen < TABLE[pick].seen) pick = i;
        }
        Entry e = new Entry();
        e.sig = s;
        TABLE[pick] = e;
        return e;
    }

    /** Guidance end (GPM clearHudExtras) or test start. */
    static void reset(String why) {
        try {
            disarm(now(), why);
            for (int i = 0; i < SLOTS; i++) TABLE[i] = null;
            java.util.Arrays.fill(ROADS, null);
            roadNext = 0;
            slotValid = false;
            lastNValid = false;
            lastLValid = false;
            laneOwnerValid = false;
            lastTurnValid = false;
            emittedEvent = -1;
            emittedSide = 0;
            emittedMeters = -1;
            emittedType = 0;
            arrivalOnEnd = false;
            DanpungStandard.releaseHold(); 
            burst = '-';
            lastPass = 0;
            lastFlip = 0;
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** Host tests: full reset including the broken flag and counters. */
    static void resetForTest() {
        broken = false;
        reset("test");
        seq = 0; statAt = 0; nN = 0; nL = 0; nFlips = 0; nDrops = 0; nReplays = 0; armedTotal = 0;
        nPair = 0; nCont = 0; nNone = 0;
        turnM = null; distM = null;
    }

    static void fail(Throwable e) {
        broken = true;
        armed = false;
        DanpungLane.note("aa", "turn split disabled: " + e);
    }

    /**
     * The log needs only "same road or another": a slot 1..16 among the recent names of this session.
     * Nothing derived from the name itself is written, a length plus String.hashCode could be looked up.
     */
    static String road(String road) {
        if (road == null) return "null";
        for (int i = 0; i < ROADS.length; i++) {
            if (road.equals(ROADS[i])) return String.valueOf(i + 1);
        }
        int at = roadNext;
        ROADS[at] = road;
        roadNext = (at + 1) % ROADS.length;
        return String.valueOf(at + 1);
    }

    static String hex(int v) {
        String s = Integer.toHexString(v);
        while (s.length() < 8) s = "0" + s;
        return s;
    }

    static void log(String line) {
        if (!DanpungLog.on()) return;
        DanpungLane.note("aa", line);
        long t = now();
        if (statAt == 0) statAt = t;
        if (t - statAt >= STAT_MS) {
            long armedNow = armedTotal + (armed ? t - armedSince : 0);
            DanpungLane.note("aa", "turnstat n_N=" + nN + " n_L=" + nL + " flips=" + nFlips + " armed_s=" + armedNow / 1000
                    + " drops=" + nDrops + " replays=" + nReplays + " attr_pair=" + nPair + " attr_cont=" + nCont
                    + " attr_none=" + nNone);
            statAt = t;
        }
    }
}
