package kr.danpung;

import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.DLanesCodec;

import android.os.Process;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.TimeZone;

public final class DanpungLane {
    static final String TAG = "DanpungLane";
    static final String MODE_KEY = "persist.danpung.lane.mode";
    static final String LOG_KEY = "persist.danpung.lane.log";
    static final String SRC_KEY = "persist.danpung.lane.src";
    static final String HL_KEY = "persist.danpung.lane.hl";
    static final int SRC_BOTH = 0;
    static final int SRC_AUTO = 1;
    static final int SRC_STOCK = 2;
    static final int SRC_PHONE = 3;
    static final String[] SRC_NAMES = {"both", "auto", "stock", "phone"};
    /** auto: phone lanes count as recent this long after the last non-empty phone frame. */
    static final long RECENT_MS = 120000L;
    static final String DIM_KEY = "persist.danpung.lane.dim";
    static final String GATE_KEY = "persist.danpung.lane.gate";
    /** lane_dim: off = no grey (cyan only), on = lanes without a matching arrow grey, arrow = also other arrows. */
    static final int DIM_OFF = 0;
    static final int DIM_ON = 1;
    static final int DIM_ARROW = 2;
    /** lane_gate_m default (m): stock strips are coloured/labelled only while the phone manoeuvre is this near. */
    static final int GATE_DEF_M = 300;
    /** A strip that appears while the manoeuvre is nearer than this belongs to the junction being driven through. */
    static final int GATE_MIN_M = 30;
    /** A manoeuvre change this soon after a strip appeared may re-anchor the strip. */
    static final long REANCHOR_MS = 10000L;
    /** Distance increase that counts as a new manoeuvre (jitter seen: +8 m; next manoeuvre: +67 m and more). */
    static final int EPOCH_JUMP_M = 50;
    /** A manoeuvre change must persist this long before it counts (A/B flips, owner/OEM-slot switches). */
    static final long EPOCH_HOLD_MS = 1500L;
     
    static final long JUMP_HOLD_MS = 5000L;
    /** Arrow families (fam(), mfam()). */
    static final int FAM_S = 1;
    static final int FAM_R = 2;
    static final int FAM_L = 3;
    static final int FAM_U = 4;
    /** Session header label; keep in step with the release label. */
    static final String BUILD = "danpung-1.0.0-r4 lanes-v35";
    static final int MAX_LANES = 8;
    static final int ARROW_HIGHLIGHT = 0x100;
     
    static final int CP_INFO = 0x10000;
     
    static final int CP_INVALID = 0x20000;
    private static final int CP_REASON_SHIFT = 18;
    /** Bounded work for each already-decoded CP angle list; not a wire-size claim. */
    static final int CP_MAX_ANGLES = 64;
    static final int SIDE_LEFT = 1;
    static final int SIDE_RIGHT = 2;
    static final long GENERATION_BYTES = 512L * 1024L;
    private static final long ROTATION_FALLBACK_BYTES = 2 * GENERATION_BYTES;
    static final int REPEAT_FLUSH = 200;
    /** Package data root; only the host file test changes it. */
    static String root = "/data/data/";

    private static final int PREFERRED = 2;
    private static final int USABLE = 1;
    private static final int OFF_ROUTE = 0;

    private static final HashMap<String, String> LAST = new HashMap<String, String>();
    private static final HashMap<String, Integer> REPEATS = new HashMap<String, Integer>();
    /** Sources with a session header in the current log generation; a listed file that vanished was collected. */
    private static final HashSet<String> HEADER_WRITTEN = new HashSet<String>();
    private static int logGeneration;
    private static boolean fileWarned;

    private DanpungLane() {
    }

    public static int mode() {
        return 6;
    }

    /** The old source and direction inference controls stay retired. */
    static int src() {
        return SRC_PHONE;
    }

    /** Received recommendations are always shown. */
    static boolean hl() {
        return true;
    }

    /** Explicit negative directions may be grey; unknown directions remain neutral. */
    static int dim() {
        return DIM_ON;
    }

    /** Historical pure-helper window; runtime phone policy never consumes stock inference. */
    static int gateM() {
        return GATE_DEF_M;
    }

    public static void aa(byte[] frame) {
        aa(frame, 0, null, null);
    }

    /**
     * Android Auto: GpmNaviTBTManager.sendLanes, frame complete, before updateLaneInfo.
     * turnSide = mTurnSide (AA TurnSide: 1 left, 2 right, 3 unspecified) of the current
     * manoeuvre; aheadSide/aheadOk = mAheadSide/mAheadOk (the turns after it).
     */
    public static void aa(byte[] frame, int turnSide, int[] aheadSide, int[] aheadOk) {
        int mode = 0;
        byte[] before = null;
        byte[] after = null;
        int ahead = -1;
        try {
            if (aheadSide != null && aheadSide.length > 0 && aheadOk != null && aheadOk.length > 0 && aheadOk[0] != 0) {
                ahead = aheadSide[0];
            }
            mode = mode();
            int owner = DanpungTurn.ownerSide();
            if (owner >= 0) {
                turnSide = owner;
                ahead = -1;
            }
            if (frame != null && (mode != 0 || !hl())) {
                before = copy(frame);
                byte[] enc = mode != 0 ? encode(before, mode, null, null, null, null, aaSide(turnSide, ahead)) : null;
                after = unlit(enc != null ? enc : before, before);
                if (after != null) {
                    apply(frame, after);
                }
            }
        } catch (Throwable t) {
            after = null;
            if (before != null) {
                apply(frame, before);
            }
        }
        capture("aa", "GpmNaviTBTManager.sendLanes", mode, after == null ? frame : before, after,
                " ts=" + turnSide + " ah=" + ahead);
    }

    /** Side hint for AA: the current manoeuvre if it has a side, else the next one (if fresh). */
    static int aaSide(int turnSide, int ahead) {
        if (turnSide == SIDE_LEFT || turnSide == SIDE_RIGHT) {
            return turnSide;
        }
        if (ahead == SIDE_LEFT || ahead == SIDE_RIGHT) {
            return ahead;
        }
        return 0;
    }

    /** Android Auto: GpmNaviTBTManager.clearHudExtras empty lane frame. Capture only. */
    public static void aaClear(byte[] frame) {
        cleared("aa", "GpmNaviTBTManager.clearHudExtras", frame);
    }

    /** CarPlay: u.clearHudExtras empty lane frame. Capture only. */
    public static void cpClear(byte[] frame) {
        cleared("cp", "u.clearHudExtras", frame);
    }

    public static void aaClear(Object cluster, byte[] frame) {
        DanpungAaLink.endAll();
        aaClear(frame);
        endPhone(DanpungGuide.AA, cluster);
    }

    public static void cpClear(Object cluster, byte[] frame) {
        cpClear(frame);
        endPhone(DanpungGuide.CP, cluster);
    }

    /** Outer DiPO blank authorization only; an allowed check never clears or ends guidance. */
    public static boolean cpCanClear(Object cluster) {
        try {
            synchronized (DanpungLane.class) {
                if (DanpungGuide.clearSuperseded(DanpungGuide.CP)) {
                    endPhone(DanpungGuide.CP, cluster);
                    return false;
                }
                return true;
            }
        } catch (Throwable ignored) { return true; }
    }

    /** DiPO clearHudExtras: authorize again, then run the existing inner cleanup once. */
    public static boolean cpClearBegin(Object cluster) {
        try {
            synchronized (DanpungLane.class) {
                if (!cpCanClear(cluster)) return false;
                cpClear(cluster, clearFrame(null));
                return true;
            }
        } catch (Throwable ignored) { return true; }
    }

    static void endPhone(DanpungGuide.Pub p, Object cluster) {
        try {
            DanpungGuide.end(p, cluster);
            synchronized (DanpungLane.class) {
                GATE_LAST.remove(p.role);
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /**
     * Frame to send instead of before, or null = send before unchanged. after is the mode 5/6 encoding,
     * or before itself (mode 0, or nothing to encode). lane_highlight=off: every state 2 becomes 1 in
     * any lane frame (mode 0 and frames encode() leaves alone included).
     */
    static byte[] unlit(byte[] after, byte[] before) {
        if (after == null) return null;
        if (hl() || after.length < 19 || (after[0] & 0xff) != 0xf1) {
            if (after == before) return null;
            return after;
        }
        byte[] w = copy(after);
        int n = Math.min(w[1] & 0xff, 16);
        for (int k = 0; k < n; k++) {
            int state = w[3 + k] & 255;
            for (int slot = 0; slot < 3; slot++) {
                int shift = slot * 2;
                if (((state >>> shift) & 3) == 2) state -= 1 << shift;
            }
            w[3 + k] = (byte) state;
        }
        if (same(w, before)) return null;
        return w;
    }

    static int lanes(byte[] f) {
        return f == null || f.length < 2 ? 0 : f[1] & 0xff;
    }

    /** Empty lane frame (stock clear form: [0]=0xF1, rest 0) of the same length. */
    static byte[] clearFrame(byte[] f) {
        byte[] w = new byte[f == null || f.length < 43 ? 81 : f.length];
        w[0] = (byte) 0xf1;
        return w;
    }

    private static final HashMap<String, String> GATE_LAST = new HashMap<String, String>();

    public static byte[] aaGate(Object cluster, byte[] frame) {
        return phoneGate(DanpungGuide.AA, cluster, frame);
    }

    public static byte[] cpGate(Object cluster, byte[] frame) {
        return phoneGate(DanpungGuide.CP, cluster, frame);
    }

    /**
     * src both/phone: send. stock: skip, except one empty frame when this process still shows phone
     * lanes. auto: send lane sets; an empty frame only when this process shows phone lanes (so the
     * phone's "no lanes" never erases a stock strip).
     */
    static synchronized byte[] phoneGate(DanpungGuide.Pub p, Object cluster, byte[] frame) {
        byte[] out = frame;
        String act = "send";
        int s = SRC_BOTH;
        try {
            s = src();
            int n = lanes(frame);
            if (n == 0 && DanpungGuide.phoneSuperseded(p)) {
                out = null;
                act = "skip-superseded";
            } else if (p == DanpungGuide.AA && DanpungStockLanes.yieldToStock(frame)) {
                // A first blank retires our resend/label ownership. Do not keep erasing the OEM strip.
                out = p.shown ? clearFrame(frame) : null;
                act = "stock-slot";
            } else if (s == SRC_STOCK) {
                if (n > 0 && p.shown) {
                    out = clearFrame(frame);
                    act = "clear";
                } else if (n > 0 || !p.shown) {
                    out = null;
                    act = "skip";
                }
            } else if (s == SRC_AUTO && n == 0 && !p.shown) {
                out = null;
                act = "skip";
            }
            if (out == null) {
                DanpungGuide.skipped(p, cluster);
            } else {
                DanpungGuide.sent(p, cluster, lanes(out), p == DanpungGuide.CP ? cpFam(out) : 0);
                try { DanpungResend.lane(p, cluster, out); } 
                catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            out = frame;
            act = "error";
            
            try { DanpungResend.forget(p); } catch (Throwable ignored) { }
        }
        decision(p.role, "gate=" + act + " src=" + SRC_NAMES[s] + " n=" + lanes(frame), "");
        return out;
    }

    public static byte[] naviDataGate(Object cluster, byte[] frame, boolean proj) {
        return naviGate("e.a.sendClusterData/0x17ef", cluster, frame, proj);
    }

    public static byte[] naviParserGate(Object cluster, byte[] frame, boolean proj) {
        return naviGate("NativeCall.sendClusterParser/0x17ef", cluster, frame, proj);
    }

    /** Last 0x17ef bytes navi delivered had lanes (stock strip up as far as navi knows). */
    private static boolean naviShown;
    /** Last genuine stock frame, retained briefly across guidance boundaries in explicit auto/stock only. */
    private static byte[] naviCur;
    /** Bytes navi last delivered for naviCur (null = blocked / nothing). */
    private static byte[] naviSent;
    private static Object naviClu;
    /** Real OEM callback time; our timer/replay never refreshes it. */
    private static long naviAt;
    static final long STOCK_FRESH_MS = 30000L;
    private static String naviRole;
    private static long naviHintUp;
    private static boolean naviEnded;
    private static boolean naviOffline;
    private static boolean naviSession;
    private static long naviStoppedAt;
    private static long naviStoppedUp;
    private static boolean naviTickOn;
    private static java.lang.reflect.Method laneM;
    private static Class<?> laneClass;
    private static java.lang.reflect.Method projM;
    /** Host/DEX tests: projectionRoute() answer (null = reflection). */
    static Boolean projForTest;
    private static long laneBroken;
    private static java.lang.ref.WeakReference<Object> laneBrokenCluster;
    static final long NAVI_TICK_MS = 1000L;
    static final long LANE_RETRY_MS = 60000L;

    /** A manoeuvre is tracked (first hint seen). A missing hint does not clear it. */
    static boolean hValid;
    /** Tracked manoeuvre: family, side, last continuous distance (m). */
    static int hM;
    static int hLs;
    static int hLd = -1;
    /** Time the first differing hint was read (0 = none pending). */
    static long hPend;
    /** Manoeuvre epoch, +1 on every accepted manoeuvre change. */
    static int ep;
    /** Time the kept strip appeared or changed (0 = no strip). */
    static long stripAt;
    /** Manoeuvre distance the strip was anchored at (-1 = not anchored). */
    static int stripD = -1;
    /** Epoch the strip was anchored in. */
    static int stripEp = -1;
    /** The strip appeared while a manoeuvre change was pending: anchor deferred (settle or re-anchor). */
    static boolean stripDefer;
     
    static int stripM;
    static int stripLs;
    /** The anchor before the last re-anchor (stripD2 -1 = none): reattach accepts it too. */
    static int stripD2 = -1;
    static int stripM2;
    static int stripLs2;
    /** The anchored manoeuvre was driven through (nearer than GATE_MIN_M in the strip's epoch): no reattach. */
    static boolean stripPassed;

    /** One navi gate decision: f = bytes to deliver (null = block), act/why/k for the log. */
    static final class NaviOut {
        byte[] f;
        String act = "pass";
        String why = "both";
        int k = -1;
         
        boolean gated;
        boolean phoneOwns;
        int fam;
        int ld = -1;
    }

    static NaviOut want(byte[] frame, int s, DanpungGuide.Hint h, boolean shown) {
        NaviOut o = new NaviOut();
        o.f = frame;
        int n = lanes(frame);
        if (s == SRC_BOTH) return o;
        boolean phoneShows = h != null && h.n > 0;
        boolean recent = phoneShows;
        if (!recent && h != null && h.lt > 0 && DanpungGuide.now() - h.lt <= RECENT_MS) recent = true;
        if (s == SRC_PHONE || (s == SRC_AUTO && recent)) {
            o.why = s == SRC_PHONE ? "phone" : "recent";
            o.phoneOwns = phoneShows;
            if (shown && !phoneShows) {
                o.f = n == 0 ? frame : clearFrame(frame);
                o.act = "clear";
            } else {
                o.f = null;
                o.act = "block";
            }
            return o;
        }
        if (n == 0) {
            o.why = "empty";
            return o;
        }
        o.why = gateWhy(h);
        if (!"ok".equals(o.why)) return o;
        o.fam = hM;
        o.ld = hLd;
        byte[] w = new byte[frame.length];
        int matched = colour(frame, hM, dim(), hl(), w);
        if (matched <= 0) {
            o.why = "nomatch";
            return o;
        }
        int changed = 0;
        for (int k = 0; k < n && k < 16; k++) {
            if (w[3 + k] != frame[3 + k]) changed++;
        }
        o.f = changed == 0 ? frame : w;
        o.k = changed;
        o.act = "lane";
        o.why = "gated";
        o.gated = true;
        return o;
    }

    static String gateWhy(DanpungGuide.Hint h) {
        int g = gateM();
        if (g == 0) return "gate-off";
        if (h == null || !hValid) return "nohint";
        // A debounce is never permission to display the previous direction. NAME_CHANGE's class 0
        // also reaches this path immediately instead of borrowing the previous turn's cyan arrows.
        if (mfam(h.lc) != hM || h.ls != hLs) return "pending-direction";
        if (hM == 0) return "noclass";
        if (h.ld < 0 || hLd < 0 || hLd > g) return "far";
        if (stripD < 0) return "early";
        if (stripD > g) return "old";
        if (stripEp != ep) return "epoch";
        return "ok";
    }

    /**
     * Follows the phone manoeuvre across hint reads. Same manoeuvre = same family and side and the
     * distance not up by more than EPOCH_JUMP_M. A different reading starts a pending change; it becomes
     * a new epoch only when still different EPOCH_HOLD_MS later (short A/B flips and owner/OEM-slot
     * switches do not count; any same reading cancels it). A null hint changes nothing. On a new epoch,
     * a strip that appeared at most REANCHOR_MS ago is re-anchored to the new manoeuvre when that is
     * GATE_MIN_M..lane_gate_m away and the strip was never anchored or the old manoeuvre was replaced
     * (still >= GATE_MIN_M away), not driven through. A strip whose anchor was deferred (it appeared
     * during a pending change) is anchored to the old manoeuvre when the change is cancelled (settle).
     */
    static void track(DanpungGuide.Hint h) {
        if (h == null) return;
        long t = DanpungGuide.now();
        int m = mfam(h.lc);
        if (hValid && m == hM && h.ls == hLs) {
            if (h.ld < 0) {
                if (hPend != 0) settle(t);
                hPend = 0;
                return;
            }
            if (hLd < 0 || h.ld <= hLd + EPOCH_JUMP_M) {
                hLd = h.ld;
                if (hPend != 0) settle(t);
                hPend = 0;
                if (stripD >= 0 && stripEp == ep && hM == stripM && hLs == stripLs && hLd < GATE_MIN_M) stripPassed = true;
                reattach("same");
                enterWindow();
                return;
            }
        }
        if (hValid) {
            if (hPend == 0) {
                hPend = t == 0 ? 1 : t;
                return;
            }
            boolean jump = m == hM && h.ls == hLs && hLd >= GATE_MIN_M;
            if (t - hPend < (jump ? JUMP_HOLD_MS : EPOCH_HOLD_MS)) return;
        }
        boolean replaced = hValid && hLd >= GATE_MIN_M;
        String why = "jump";
        if (!hValid) {
            why = "first";
        } else if (m != hM || h.ls != hLs) {
            why = "class";
        }
        ep++;
        hValid = true;
        hPend = 0;
        hM = m;
        hLs = h.ls;
        hLd = h.ld;
        stripDefer = false;
        note("stocknavi", "epoch ep=" + ep + " why=" + why + " ls=" + h.ls + " lc=" + h.lc + " ld=" + h.ld);
        int g = gateM();
        if (naviCur != null && stripAt != 0 && t - stripAt <= REANCHOR_MS && h.ld >= GATE_MIN_M && h.ld <= g) {
            if (stripD < 0 || replaced) {
                stripD2 = stripD;
                stripM2 = stripM;
                stripLs2 = stripLs;
                stripD = h.ld;
                stripEp = ep;
                stripM = hM;
                stripLs = hLs;
                note("stocknavi", "anchor why=reanchor ld=" + h.ld + " ep=" + ep);
                return;
            }
        }
        reattach("epoch");
    }

    /** A fresh strip at 308/312 m is not permanently excluded by a 300 m gate.
     * Only continuous readings of its already-bound manoeuvre may move the anchor into the window.
     * This changes eligibility, never the reported distance or the configured gate.
     */
    static void enterWindow() {
        int g = gateM();
        if (g == 0 || stripD <= g || stripEp != ep || stripPassed || hPend != 0
                || stripM != hM || stripLs != hLs || hM == 0 || hLd < GATE_MIN_M || hLd > g
                || !stockFresh()) return;
        stripD = hLd;
        note("stocknavi", "anchor why=enter-window ld=" + hLd + " ep=" + ep);
    }

    static void reattach(String why) {
        if (stripD < 0 || stripEp == ep || naviCur == null || hM == 0 || hLd < 0 || stripPassed) return;
        if (hM != stripM || hLs != stripLs || hLd > stripD + EPOCH_JUMP_M) {
            // the anchor before a re-anchor (owner/OEM-slot switch inside the first 10 s)
            if (stripD2 < 0 || hM != stripM2 || hLs != stripLs2 || hLd > stripD2 + EPOCH_JUMP_M) return;
            int d = stripD, m = stripM, ls = stripLs;
            stripD = stripD2;
            stripM = stripM2;
            stripLs = stripLs2;
            stripD2 = d;
            stripM2 = m;
            stripLs2 = ls;
        }
        stripEp = ep;
        note("stocknavi", "anchor why=reattach-" + why + " ld=" + hLd + " ad=" + stripD + " ep=" + ep);
    }

    /** A pending change was cancelled: a deferred strip anchor goes to the (unchanged) tracked manoeuvre. */
    static void settle(long t) {
        if (!stripDefer) return;
        stripDefer = false;
        if (naviCur == null || stripAt == 0 || t - stripAt > REANCHOR_MS) return;
        if (hLd < GATE_MIN_M || hLd > gateM()) return;
        stripD = hLd;
        stripEp = ep;
        stripM = hM;
        stripLs = hLs;
        note("stocknavi", "anchor why=settle ld=" + hLd + " ep=" + ep);
    }

    /**
     * A new or changed strip (lane bytes 1..66 differ from the kept one): anchor it to the tracked
     * manoeuvre. While a manoeuvre change is pending the anchor is deferred (stripD -1, see track()).
     */
    static void appear(byte[] frame, DanpungGuide.Hint h) {
        if (stripAt != 0 && naviCur != null && sameLanes(frame, naviCur)) return;
        long t = DanpungGuide.now();
        int d = -1;
        if (h != null && hValid) d = hLd;
        if (naviCur != null && stripD >= 0 && stripEp == ep && d >= 0 && d < GATE_MIN_M && hPend == 0
                && lanes(frame) == lanes(naviCur)) {
            
            // anchored manoeuvre: same junction, the anchor stays.
            note("stocknavi", "anchor why=keep ld=" + d + " ad=" + stripD + " ep=" + ep + " n=" + lanes(frame));
            return;
        }
        stripAt = t == 0 ? 1 : t;
        stripEp = ep;
        stripD2 = -1;
        stripPassed = false;
        stripM = hM;
        stripLs = hLs;
        stripDefer = hPend != 0;
        stripD = d >= GATE_MIN_M && !stripDefer ? d : -1;
        note("stocknavi", "anchor why=" + (stripDefer ? "deferred" : "new") + " ld=" + d + " ep=" + ep + " n=" + lanes(frame));
    }

    static boolean sameLanes(byte[] a, byte[] b) {
        if (a == null || b == null) return false;
        int end = Math.min(67, Math.min(a.length, b.length));
        for (int i = 1; i < end; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    static void forgetStrip() {
        stripAt = 0;
        stripD = -1;
        stripEp = -1;
        stripDefer = false;
        stripM = 0;
        stripLs = 0;
        stripD2 = -1;
        stripM2 = 0;
        stripLs2 = 0;
        stripPassed = false;
    }

    static boolean stockSource(int s) {
        return s == SRC_AUTO || s == SRC_STOCK;
    }

    static boolean stockFrame(byte[] f) {
        int n = lanes(f);
        return f != null && f.length >= 67 && (f[0] & 255) == 0xf1 && n > 0 && n <= 16;
    }

    static boolean stockFresh() {
        long t = DanpungGuide.now();
        return naviCur != null && t >= naviAt && t - naviAt <= STOCK_FRESH_MS;
    }

    static void resetTrackedHint() {
        hValid = false;
        hM = 0;
        hLs = 0;
        hLd = -1;
        hPend = 0;
    }

    private static void endNaviSession() {
        if (!naviSession) return;
        naviSession = false;
        DLanesBridge.sessionEnd();
    }

    private static void clearStockState() {
        naviCur = null;
        naviSent = null;
        naviClu = null;
        naviAt = 0;
        naviRole = null;
        naviHintUp = 0;
        naviEnded = false;
        naviOffline = false;
        naviStoppedAt = 0;
        naviStoppedUp = 0;
        forgetStrip();
        resetTrackedHint();
    }

    /** Forget the replay authority, not the fact that a real stock strip may still be visible. */
    static void forgetStock() {
        clearStockState();
        endNaviSession();
    }

    static void rememberHint(DanpungGuide.Hint h) {
        if (h == null) return;
        naviRole = h.role;
        naviHintUp = h.up;
    }

    static boolean sourceChanged(DanpungGuide.Hint h) {
        return h != null && naviRole != null && !naviRole.equals(h.role);
    }

    static void stockBoundary(DanpungGuide.Hint h) {
        // Every observed stopped interval advances the watermark. A late heartbeat while projection
        // is still off must not later masquerade as the first update of a restarted route.
        naviEnded = true;
        naviStoppedAt = DanpungGuide.now();
        naviStoppedUp = h == null ? naviHintUp : Math.max(naviHintUp, h.up);
    }

    /**
     * Restart reuse is deliberately narrower than a new genuine OEM callback. Hint v1 has a role,
     * not an app/route id: role + direction + continuous distance is a guard, never proof of the same
     * junction. The raw snapshot also expires in 30 s and a passed manoeuvre is never reused.
     * 0 = wait for a post-boundary hint, -1 = require a new OEM snapshot, 1 = guarded short reuse.
     */
    static int stockResume(DanpungGuide.Hint h) {
        if (h == null || h.up <= naviStoppedUp || h.up <= naviStoppedAt) return 0;
        if (!stockFresh() || stripPassed || h.ld < GATE_MIN_M || mfam(h.lc) == 0) return -1;
        if (!naviOffline && (sourceChanged(h) || !hValid || hM != mfam(h.lc) || hLs != h.ls
                || hLd < GATE_MIN_M || h.ld > hLd + EPOCH_JUMP_M)) return -1;
        if (!"aa".equals(h.role) && !"cp".equals(h.role)) return -1;
        naviEnded = false;
        naviOffline = false;
        resetTrackedHint();
        forgetStrip();
        track(h);
        appear(naviCur, h);
        rememberHint(h);
        note("stocknavi", "snapshot short-reuse role=" + h.role + " age=" + (DanpungGuide.now() - naviAt));
        return 1;
    }

    /**
     * Outside projection guidance: pass (stock navigation unchanged). In explicit auto/stock, retain a
     * timestamped raw snapshot even outside guidance, because the OEM may send only changes. Replays
     * expire, never refresh their own age, and never cross a source/old-junction boundary unchecked.
     */
    static synchronized byte[] naviGate(String caller, Object cluster, byte[] frame, boolean proj) {
        byte[] out = frame;
        String act = "pass";
        String why = "noproj";
        String raw = "-";
        int s = SRC_BOTH;
        int k = -1;
        int fam = 0;
        try {
            int n = lanes(frame);
            s = src();
            boolean keep = stockSource(s) && stockFrame(frame);
            boolean freshBinding = (naviClu != null && naviClu != cluster) || naviEnded
                    || (naviCur != null && !stockFresh());
            if (!proj) {
                DanpungStockLanes.reset();
                DanpungGuide.naviOff(cluster);
                naviShown = n > 0;
                forgetStock();
                if (keep) {
                    naviCur = copy(frame);
                    naviSent = copy(frame);
                    naviClu = cluster;
                    naviAt = DanpungGuide.now();
                    naviOffline = true;
                    stockBoundary(null);
                    naviTick();
                }
            } else {
                try { DanpungStockCluster.projectionSeen(); } catch (Throwable ignored) { }
                if (n > 0 && !naviSession) {
                    naviSession = true;
                    DLanesBridge.sessionStart();
                }
                if (naviSession) DLanesBridge.sessionHealthy();
                DanpungGuide.Hint h = s == SRC_BOTH ? null : DanpungGuide.phone();
                raw = h == null ? "-" : h.raw;
                if (freshBinding || sourceChanged(h)) {
                    resetTrackedHint();
                    forgetStrip();
                }
                if (stockSource(s)) track(h);
                if (keep) {
                    // Only this genuine OEM callback grants a new age/cluster/source binding.
                    naviClu = cluster;
                    naviAt = DanpungGuide.now();
                    naviEnded = false;
                    naviOffline = h == null;
                    appear(frame, h);
                    naviCur = copy(frame);
                    rememberHint(h);
                } else if (stockSource(s) && frame != null && frame.length >= 67
                        && (frame[0] & 255) == 0xf1 && n == 0) {
                    // A real empty snapshot removes every replay byte but does not invent a new phone turn.
                    naviCur = null;
                    naviSent = null;
                    naviClu = cluster;
                    naviAt = DanpungGuide.now();
                    naviEnded = false;
                    naviOffline = false;
                    forgetStrip();
                    rememberHint(h);
                } else {
                    clearStockState();
                }
                NaviOut o = want(frame, s, h, naviShown);
                boolean stockSlot = DanpungStockLanes.frame(cluster, frame);
                if (stockSlot) {
                    o.f = frame;
                    o.act = "pass";
                    o.why = "aa-stock";
                }
                out = o.f;
                act = o.act;
                why = o.why;
                k = o.k;
                fam = o.fam;
                naviEffects(cluster, o, h);
                if (stockSlot) naviShown = false; // lifecycle belongs to DanpungStockLanes
                if (keep) {
                    naviSent = out == null ? null : copy(out);
                    naviTick();
                }
            }
        } catch (Throwable t) {
            out = frame;
            act = "pass";
            why = "error";
            forgetStock();
            if (frame != null) naviShown = lanes(frame) > 0;
            DanpungGuide.naviOff(cluster);
        }
        capture("stocknavi", caller, -1, frame, out != null && out != frame ? out : null, out == null ? " gate=block" : "");
        decision("stocknavi", "src=" + SRC_NAMES[s] + " act=" + act + " k=" + k + " why=" + why + gateTag(fam), " P=" + raw);
        return out;
    }

    /** " M=<S|R|L|U|-> ad=<anchor m> ep=<strip epoch>/<epoch>" for the decision line. */
    static String gateTag(int fam) {
        String m = "-";
        if (fam == FAM_S) m = "S";
        if (fam == FAM_R) m = "R";
        if (fam == FAM_L) m = "L";
        if (fam == FAM_U) m = "U";
        return " M=" + m + " ad=" + stripD + " ep=" + stripEp + "/" + ep;
    }

    /** naviShown and the stocknavi label after a decision. */
    static void naviEffects(Object cluster, NaviOut o, DanpungGuide.Hint h) {
        if (o.f != null) {
            naviShown = lanes(o.f) > 0;
        } else if (o.phoneOwns) {
            naviShown = false;
        }
        if (o.gated) {
            DanpungGuide.naviGated(cluster, h, o.ld);
        } else {
            DanpungGuide.naviOff(cluster);
        }
    }

    static void naviTick() {
        if (naviTickOn) return;
        naviTickOn = DanpungGuide.post(new Runnable() {
            public void run() {
                naviTickOn = false;
                naviReconcile();
            }
        }, NAVI_TICK_MS);
    }

    /** Bounded watcher for genuine raw stock snapshots. End/stale hints remove derived colour at once,
     * while a fresh snapshot may be reused after a guarded short restart without another OEM callback.
     */
    static synchronized void naviReconcile() {
        try {
            if (naviCur == null || naviClu == null) return;
            int s = src();
            if (!stockFresh()) {
                // Neutralize a coloured strip already visible; never revive a blocked/cleared stale one.
                restoreStock();
                forgetStock();
                return;
            }
            boolean projection = proj();
            DanpungGuide.Hint h = DanpungGuide.phone();
            if (!stockSource(s)) {
                if (s == SRC_PHONE && projection) {
                    NaviOut o = want(naviCur, s, h, naviShown);
                    if (o.f != null) sendLane(naviClu, o.f, false);
                    naviEffects(naviClu, o, h);
                } else restoreStock();
                forgetStock();
                return;
            }
            if (!projection || h == null) {
                stockBoundary(h);
                if (stripPassed) {
                    // A coloured copy of a junction already passed is cleared, never resurrected as raw.
                    if (naviShown && naviSent != null && !same(naviSent, naviCur)) {
                        sendLane(naviClu, clearFrame(naviCur), true);
                        naviShown = false;
                    }
                    DanpungGuide.naviOff(naviClu);
                    forgetStock();
                    return;
                }
                if (projection) restoreStock();
                else restoreStock(true);
                naviTick();
                return;
            }
            if (sourceChanged(h)) {
                restoreStock();
                forgetStock();
                return;
            }
            if (naviEnded) {
                int resume = stockResume(h);
                if (resume <= 0) {
                    if (resume < 0) {
                        restoreStock();
                        forgetStock();
                    } else naviTick();
                    return;
                }
            }
            track(h);
            rememberHint(h);
            NaviOut o = want(naviCur, s, h, naviShown);
            boolean changed = o.f != null && (naviSent == null || !same(o.f, naviSent));
            if (changed) {
                if (!sendLane(naviClu, o.f, false)) {
                    restoreStock();
                    forgetStock();
                    return;
                }
                capture("stocknavi", "tick/0x17ef", -1, naviCur, o.f == naviCur ? null : o.f, " tick=resend");
                naviSent = copy(o.f);
            }
            naviEffects(naviClu, o, h);
            if (o.phoneOwns) naviSent = null;
            decision("stocknavi", "tick src=" + SRC_NAMES[s] + " act=" + o.act + " k=" + o.k + " why=" + o.why
                    + gateTag(o.fam) + (changed ? " resend" : ""), " P=" + (h == null ? "-" : h.raw));
            naviTick();
        } catch (Throwable t) {
            restoreStock();
            forgetStock();
        }
    }

    static void restoreStock() {
        restoreStock(false);
    }

    static void restoreStock(boolean allowHidden) {
        try {
            if (naviClu != null && naviCur != null && (naviShown || allowHidden)
                    && (naviSent == null || !same(naviSent, naviCur))
                    && sendLane(naviClu, naviCur, true)) {
                naviSent = copy(naviCur);
                naviShown = lanes(naviCur) > 0;
                capture("stocknavi", "tick/0x17ef", -1, naviCur, null, " tick=restore");
            }
        } catch (Throwable t) {
            // fail-open: nothing more to do
        }
        try {
            if (naviClu != null) DanpungGuide.naviOff(naviClu);
        } catch (Throwable t) {
            // diagnostics only
        }
        endNaviSession();
    }

    /** V039 stock navigation owner of the patched projectionRoute(), and its V040 home (NaviConfig). */
    static final String NAVI_ROUTE_V039 = "com.mnsoft.navi.b.i", NAVI_ROUTE_V040 = "com.mnsoft.navi.util.NaviConfig";

    /**
     * The public static projectionRoute() of the running navigation build. V039 keeps it in b.i; only when that class
     * does not exist at all (V040) is NaviConfig asked. A present b.i without the method stays an error, never a fallback.
     */
    static java.lang.reflect.Method naviProjectionRoute() throws Exception {
        Class<?> owner;
        try {
            owner = Class.forName(NAVI_ROUTE_V039);
        } catch (ClassNotFoundException v040) {
            owner = Class.forName(NAVI_ROUTE_V040);
        }
        return owner.getMethod("projectionRoute");
    }

    /** projectionRoute() by reflection (navi process only; b.i on V039, NaviConfig on V040); any error: false. */
    static boolean proj() {
        try {
            if (projForTest != null) return projForTest.booleanValue();
            if (projM == null) projM = naviProjectionRoute();
            Object v = projM.invoke(null);
            return Boolean.TRUE.equals(v);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * NavigationCluster.updateLaneInfo([B) by cached reflection; disabled 60 s after a failure, except for a
     * forced stock restore (restoreStock()).
     */
    static boolean sendLane(Object cluster, byte[] f, boolean force) {
        if (cluster == null) return false;
        long t = DanpungGuide.now();
        Object broken = laneBrokenCluster == null ? null : laneBrokenCluster.get();
        if (broken != cluster) {
            laneBroken = 0;
            laneBrokenCluster = null;
        } else if (!force && laneBroken != 0 && t >= laneBroken && t - laneBroken < LANE_RETRY_MS) {
            return false;
        }
        try {
            if (laneM == null || laneClass != cluster.getClass()) {
                laneM = cluster.getClass().getMethod("updateLaneInfo", byte[].class);
                laneClass = cluster.getClass();
            }
            laneM.invoke(cluster, new Object[] {f});
            laneBroken = 0;
            laneBrokenCluster = null;
            return true;
        } catch (Throwable e) {
            laneBroken = t == 0 ? 1 : t;
            laneBrokenCluster = new java.lang.ref.WeakReference<Object>(cluster);
            laneM = null;
            note("stocknavi", "lane resend disabled 60 s: " + e);
            return false;
        }
    }

    /** Host tests: navi gate state back to the start. */
    static synchronized void resetNaviForTest() {
        DanpungStockLanes.reset();
        naviShown = false;
        naviCur = null;
        naviSent = null;
        naviClu = null;
        naviAt = 0;
        naviRole = null;
        naviHintUp = 0;
        naviEnded = false;
        naviOffline = false;
        endNaviSession();
        naviStoppedAt = 0;
        naviStoppedUp = 0;
        naviTickOn = false;
        laneM = null;
        laneClass = null;
        projM = null;
        laneBroken = 0;
        laneBrokenCluster = null;
        hValid = false;
        hM = 0;
        hLs = 0;
        hLd = -1;
        hPend = 0;
        ep = 0;
        forgetStrip();
    }

    static int fam(int a) {
        return DLanesCodec.family(a);
    }

    static int cpFam(byte[] f) {
        if (f == null || f.length < 19 || (f[0] & 255) != 0xf1) return 0;
        int n = f[1] & 255;
        if (n > 16 || f.length < 19 + n * 3) return 0;
        int m = 0;
        for (int k = 0; k < n; k++) {
            int st = f[3 + k] & 255;
            for (int j = 0; j < 3; j++) {
                int code = f[19 + k * 3 + j] & 255;
                if (code == 0) continue;
                int color = (st >>> (2 * j)) & 3;
                int fm = color == 2 ? fam(code) : 0;
                if (fm != 0) m |= 1 << fm;
            }
        }
        return m;
    }

    /** Manoeuvre family of a hint arrow class lc: 1 S, 2..4 R, 5 U, 6..8 L, else 0 (no colouring). */
    static int mfam(int lc) {
        if (lc == 1) return FAM_S;
        if (lc >= 2 && lc <= 4) return FAM_R;
        if (lc == 5) return FAM_U;
        if (lc >= 6 && lc <= 8) return FAM_L;
        return 0;
    }

    static int colour(byte[] f, int m, int dim, boolean hl, byte[] w) {
        return DLanesBridge.recolourFrame(f, m, dim, hl, w);
    }

    static synchronized void decision(String source, String line, String extra) {
        try {
            if (!DanpungLog.on()) return;
            syncLogState(source);
            if (line.equals(GATE_LAST.get(source))) return;
            GATE_LAST.put(source, line);
            note(source, line + extra);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static void note(String source, String line) {
        try {
            if (!DanpungLog.on()) return;
            syncLogState(source);
            String text = stamp() + " src=" + source + " " + line;
            Log.i(TAG, text);
            write(source, text);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /**
     * Logs a clear frame, then forgets the last frame of every other caller of the same source,
     * so a lane set that comes back after the clear is logged again instead of counted as a repeat.
     */
    static synchronized void cleared(String source, String caller, byte[] frame) {
        capture(source, caller, -1, frame);
        try {
            String own = source + "|" + caller;
            String prefix = source + "|";
            Object[] keys = LAST.keySet().toArray();
            for (int i = 0; i < keys.length; i++) {
                String key = (String) keys[i];
                if (!key.startsWith(prefix) || key.equals(own)) {
                    continue;
                }
                Integer repeats = REPEATS.remove(key);
                if (repeats != null && repeats.intValue() > 0) {
                    write(source, stamp() + " src=" + source + " caller=" + key.substring(prefix.length())
                            + " repeat=" + repeats + " same-frame");
                }
                LAST.remove(key);
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** Stock navigation: com.mnsoft.navi.e.a.sendClusterData type 0x17ef. Capture only. */
    public static void naviData(byte[] frame) {
        capture("stocknavi", "e.a.sendClusterData/0x17ef", -1, frame);
    }

    /** Stock navigation: NativeCall.sendClusterParser type 0x17ef. Capture only. */
    public static void naviParser(byte[] frame) {
        capture("stocknavi", "NativeCall.sendClusterParser/0x17ef", -1, frame);
    }

    public static int[] cpLane(int[] result, int[] angles, int[] highlights) {
        return cpLane(result, angles, highlights, -1);
    }

    /**
     * CarPlay, end of u.laneOne: preserve the union of its separately supplied normal
     * and highlight angles. A highlight need not occur in the normal-angle list.
     * Result carries the legacy status byte; CP_INFO carries the factual item-1 status
     * and ARROW_HIGHLIGHT carries only explicit directional recommendations. The
     * original frame writer strips these metadata bits; cp() consumes the full arrays.
     * A fourth distinct arrow, invalid angle, empty lane or excessive input list gets
     * CP_INVALID, so no truncated lane is presented as a complete phone lane.
     */
    public static int[] cpLane(int[] result, int[] angles, int[] highlights, int status) {
        try {
            if (result == null || result.length < 4 || mode() == 0) {
                return result;
            }
            int[] lane = new int[4];
            int raw = status >= 0 && status <= 254 ? status + 1 : 0;
            lane[0] = (result[0] & 0xff) | CP_INFO | (raw << 8);
            if ((angles != null && angles.length > CP_MAX_ANGLES)
                    || (highlights != null && highlights.length > CP_MAX_ANGLES)) {
                return cpInvalid(lane[0], 4);
            }
            int size = 0;
            for (int pass = 0; pass < 2; pass++) {
                int[] values = pass == 0 ? angles : highlights;
                if (values == null) continue;
                for (int i = 0; i < values.length; i++) {
                    int angle = values[i];
                    // Apple lane angles use -180..180. Keep the existing adapter's
                    // common 0..360 wrapped form as a bounded compatibility input.
                    if (angle < -180 || angle > 360) return cpInvalid(lane[0], 1);
                    int code = icon(angle);
                    int at = 1;
                    while (at <= size && (lane[at] & 0xff) != code) at++;
                    if (at > size) {
                        if (size == 3) return cpInvalid(lane[0], 2);
                        lane[++size] = code;
                    }
                    if (pass == 1) lane[at] |= ARROW_HIGHLIGHT;
                }
            }
            return size == 0 ? cpInvalid(lane[0], 3) : lane;
        } catch (Throwable t) {
            return result;
        }
    }

    private static int[] cpInvalid(int status, int reason) {
        return new int[] {status | CP_INVALID | (reason << CP_REASON_SHIFT), 0, 0, 0};
    }

    /** CarPlay: u.applyLanes, frame complete, before updateLaneInfo. */
    public static void cp(byte[] frame, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
        int mode = 0;
        byte[] before = null;
        byte[] after = null;
        try {
            mode = mode();
            if (frame != null && (mode != 0 || !hl())) {
                before = copy(frame);
                byte[] enc = encodeCp(before, status, arrow0, arrow1, arrow2);
                after = unlit(enc != null ? enc : before, before);
                if (after != null) {
                    apply(frame, after);
                }
            }
        } catch (Throwable t) {
            after = null;
            if (before != null) {
                apply(frame, before);
            }
        }
        capture("cp", "u.applyLanes", mode, after == null ? frame : before, after, "");
    }

    static final int CP_HINT_SHIFT = 24;

    static byte[] encodeCp(byte[] frame, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
        if (frame == null || frame.length < 43 || (frame[0] & 255) != 0xf1) return null;
        int n = frame[1] & 255;
        if (n < 1 || n > MAX_LANES) return null;
        for (int k = 0; k < n; k++) {
            if (status != null && k < status.length
                    && (status[k] & (CP_INFO | CP_INVALID)) == (CP_INFO | CP_INVALID)) {
                int reason = (status[k] >>> CP_REASON_SHIFT) & 7;
                try {
                    DanpungLog.cpStop(8, reason >= 1 && reason <= 4 ? reason : 8);
                } catch (Throwable ignored) { } // A diagnostic failure must not prevent clearing.
                return clearFrame(frame);
            }
        }
        int hint = status == null || status.length == 0 ? 0 : (status[0] >>> CP_HINT_SHIFT) & 15;
        byte[] out = copy(frame);
        out[2] = 0; // Neither raw lane angles nor their order establish a pocket.
        for (int k = 0; k < n; k++) {
            int raw = status != null && k < status.length && (status[k] & CP_INFO) != 0
                    ? ((status[k] >>> 8) & 255) - 1 : -1;
            int marks = mark(arrow0, k, 1) | mark(arrow1, k, 2) | mark(arrow2, k, 4);
            int[] arrows = new int[3], colors = new int[3];
            int size = 0;
            int validMarks = 0;
            for (int j = 0; j < 3; j++) {
                int code = frame[19 + k * 3 + j] & 255;
                if (code == 0) continue;
                if (code > 8) return clearFrame(frame);
                arrows[size] = code;
                if ((marks & (1 << j)) != 0) validMarks |= 1 << size;
                size++;
            }
            for (int j = 0; j < size; j++) {
                boolean marked = (validMarks & (1 << j)) != 0;
                if (raw == 0 || ((raw == 1 || raw == 2) && validMarks != 0 && !marked)) colors[j] = 3;
                else if (raw == 2 && marked) colors[j] = 2;
                else colors[j] = 1;
            }
            if (!DanpungPhoneFrame.lane(out, k, n, arrows, colors, size, hint, false)) return clearFrame(frame);
        }
        return same(frame, out) ? null : out;
    }

    /**
     * Returns the encoded copy of frame f for mode 5..7, or null when f is left as it is
     * (not a lane frame, n = 0 clear, n > 8, too short, or the encoding equals the input).
     * status/arrow0..2 are the CarPlay per-lane arrays (null for AA); side is a side hint.
     */
    static byte[] encode(byte[] f, int mode, int[] status, int[] arrow0, int[] arrow1, int[] arrow2, int side) {
        if (f == null || f.length < 43 || (f[0] & 0xff) != 0xf1 || mode < 5 || mode > 7) {
            return null;
        }
        int n = f[1] & 0xff;
        if (n < 1 || n > MAX_LANES) {
            return null;
        }
        int[] kind = new int[n];
        int[] arrows = new int[3 * n];
        int[] marks = new int[n];
        int[] raws = new int[n];
        boolean anyPreferredRaw = false;
        boolean onRoute = false;
        for (int k = 0; k < n; k++) {
            int raw = -1;
            if (status != null && k < status.length && (status[k] & CP_INFO) != 0) {
                raw = ((status[k] >> 8) & 0xff) - 1;
            }
            raws[k] = raw;
            if (raw == 2) {
                anyPreferredRaw = true;
            }
            for (int j = 0; j < 3; j++) {
                int code = f[19 + 3 * k + j] & 0xff;
                arrows[3 * k + j] = code >= 1 && code <= 8 ? code : 0;
            }
            marks[k] = mark(arrow0, k, 1) | mark(arrow1, k, 2) | mark(arrow2, k, 4);
        }
        for (int k = 0; k < n; k++) {
            int raw = raws[k];
            if (raw == 2) {
                kind[k] = PREFERRED;
            } else if (raw == 1) {
                // iAP2 "good" lane with a highlight angle: preferred when no lane is iAP2 "preferred"
                
                kind[k] = !anyPreferredRaw && marks[k] != 0 ? PREFERRED : USABLE;
            } else if (raw == 0) {
                kind[k] = OFF_ROUTE;
            } else {
                kind[k] = (f[3 + k] & 0xff) == 2 ? PREFERRED : OFF_ROUTE;
            }
            if (kind[k] != OFF_ROUTE) {
                onRoute = true;
            }
        }
        int best = best(n, kind, arrows, marks, side);
        if (best < 0) {
            best = synth(n, kind, arrows, side);
        }
        byte[] w = copy(f);
        for (int k = 0; k < n; k++) {
            int state;
            if (k == best) {
                state = 2;
            } else if (kind[k] != OFF_ROUTE) {
                state = 1;
            } else {
                state = onRoute ? 3 : 1;
            }
            w[3 + k] = (byte) state;
        }
        int pockets = 0;
        if (mode >= 6) {
            pockets = pockets(n, arrows);
        }
        if (mode == 7 && pockets == 0 && n >= 2) {
            // forced, never 0 with two or more lanes: an edge lane's own direction, else the side hint, else both
            if (edge(arrows, n - 1) == SIDE_RIGHT) {
                pockets = 0x01;
            } else if (edge(arrows, 0) == SIDE_LEFT) {
                pockets = 0x10;
            } else if (side == SIDE_RIGHT) {
                pockets = 0x01;
            } else if (side == SIDE_LEFT) {
                pockets = 0x10;
            } else {
                pockets = 0x11;
            }
        }
        w[2] = (byte) pockets;
        for (int k = 0; k < n; k++) {
            int keep = -1;
            if (mode == 7) {
                // 1. CarPlay highlighted arrow; 2. recommended/highlighted lane with a side hint: an arrow of
                // that side; 3. straight; 4. the first arrow
                for (int j = 0; j < 3 && keep < 0; j++) {
                    if (arrows[3 * k + j] != 0 && (marks[k] & (1 << j)) != 0) keep = j;
                }
                if (keep < 0 && (k == best || kind[k] == PREFERRED)) {
                    for (int j = 0; j < 3 && keep < 0; j++) {
                        if (sideArrow(arrows[3 * k + j], side)) keep = j;
                    }
                }
                for (int j = 0; j < 3 && keep < 0; j++) {
                    if (arrows[3 * k + j] == 1) keep = j;
                }
                for (int j = 0; j < 3 && keep < 0; j++) {
                    if (arrows[3 * k + j] != 0) keep = j;
                }
            }
            for (int j = 0; j < 3; j++) {
                int code = arrows[3 * k + j];
                if (mode == 7 && j != 0) {
                    code = 0;
                } else if (mode == 7) {
                    code = keep < 0 ? 0 : arrows[3 * k + keep];
                }
                w[19 + 3 * k + j] = (byte) code;
            }
        }
        return same(f, w) ? null : w;
    }

    private static int mark(int[] arrow, int k, int bit) {
        return arrow != null && k < arrow.length && (arrow[k] & ARROW_HIGHLIGHT) != 0 ? bit : 0;
    }

    /** 추천 차로 중 강조할 한 차로를 선택한다. 휴대전화가 제공한 방향과 차로 화살표를 이용하고, 선택 가능한 차로가 없으면 -1을 반환한다. */
    static int best(int n, int[] kind, int[] arrows, int[] marks, int side) {
        int count = 0;
        int first = -1;
        int last = -1;
        for (int k = 0; k < n; k++) {
            if (kind[k] == PREFERRED) {
                if (first < 0) first = k;
                last = k;
                count++;
            }
        }
        if (count <= 1) {
            return first;
        }
        if (side == SIDE_LEFT) return first;
        if (side == SIDE_RIGHT) return last;
        int turns = 0;
        int turnFirst = -1;
        int turnLast = -1;
        boolean left = false;
        boolean right = false;
        for (int k = 0; k < n; k++) {
            if (kind[k] != PREFERRED) continue;
            boolean laneRight = false;
            boolean laneLeft = false;
            boolean straight = false;
            for (int j = 0; j < 3; j++) {
                int code = arrows[3 * k + j];
                if (code == 0 || (marks[k] != 0 && (marks[k] & (1 << j)) == 0)) continue;
                if (code == 1) {
                    straight = true;
                } else if (code <= 4) {
                    laneRight = true;
                } else {
                    laneLeft = true;
                }
            }
            boolean turn = (laneRight || laneLeft) && !straight;
            if (turn) {
                right |= laneRight;
                left |= laneLeft;
                if (turnFirst < 0) turnFirst = k;
                turnLast = k;
                turns++;
            }
        }
        if (turns == 1) return turnFirst;
        if (turns > 1 && left && !right) return turnFirst;
        if (turns > 1 && right && !left) return turnLast;
        return first;
    }

    /** 차로가 둘 이상일 때 양 끝의 화살표를 확인한다. 좌측의 5·7 및 우측의 2·3·4 조합만 포켓 차로로 표시한다. */
    static int pockets(int n, int[] arrows) {
        if (n < 2) {
            return 0;
        }
        int left = 1;
        int right = 1;
        int leftArrows = 0;
        int rightArrows = 0;
        for (int j = 0; j < 3; j++) {
            int a = arrows[j];
            if (a != 0) {
                leftArrows++;
                if (a != 5 && a != 7) left = 0;
            }
            int b = arrows[3 * (n - 1) + j];
            if (b != 0) {
                rightArrows++;
                if (b < 2 || b > 4) right = 0;
            }
        }
        if (leftArrows == 0) left = 0;
        if (rightArrows == 0) right = 0;
        return (left << 4) | right;
    }

    /**
     * Direction of edge lane k for the mode-7 forced pocket: SIDE_RIGHT when it has arrows and all
     * are right-type (2..4), SIDE_LEFT when all are left-type (5..8; wider than pockets(), which
     * counts only 5 and 7), else 0 (no arrow, a straight arrow, or both directions).
     */
    static int edge(int[] arrows, int k) {
        int right = 0;
        int left = 0;
        for (int j = 0; j < 3; j++) {
            int a = arrows[3 * k + j];
            if (a == 1) return 0;
            if (a >= 2 && a <= 4) right++;
            if (a >= 5 && a <= 8) left++;
        }
        if (right > 0 && left == 0) return SIDE_RIGHT;
        if (left > 0 && right == 0) return SIDE_LEFT;
        return 0;
    }

    /** Arrow code points to the side: right 2..4, left 5..8; false for side 0. */
    static boolean sideArrow(int code, int side) {
        if (side == SIDE_RIGHT) return code >= 2 && code <= 4;
        if (side == SIDE_LEFT) return code >= 5 && code <= 8;
        return false;
    }

    static int synth(int n, int[] kind, int[] arrows, int side) {
        if (side != SIDE_LEFT && side != SIDE_RIGHT) {
            return -1;
        }
        boolean usable = false;
        for (int k = 0; k < n; k++) {
            if (kind[k] == USABLE) usable = true;
        }
        for (int i = 0; i < n; i++) {
            int k = side == SIDE_RIGHT ? n - 1 - i : i;
            if (usable && kind[k] != USABLE) continue;
            for (int j = 0; j < 3; j++) {
                if (sideArrow(arrows[3 * k + j], side)) return k;
            }
        }
        return -1;
    }

    static byte[] copy(byte[] f) {
        byte[] out = new byte[f.length];
        for (int i = 0; i < f.length; i++) {
            out[i] = f[i];
        }
        return out;
    }

    private static void apply(byte[] frame, byte[] bytes) {
        for (int i = 0; i < frame.length && i < bytes.length; i++) {
            frame[i] = bytes[i];
        }
    }

    private static boolean same(byte[] a, byte[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) return false;
        }
        return true;
    }

    static int icon(int angle) {
        if (angle > 180) {
            angle -= 360;
        } else if (angle < -180) {
            angle += 360;
        }
        if (angle >= 0) {
            if (angle <= 22) return 1;
            if (angle <= 67) return 2;
            if (angle <= 112) return 3;
            if (angle <= 157) return 4;
            return 5;
        }
        angle = -angle;
        if (angle <= 22) return 1;
        if (angle <= 67) return 8;
        if (angle <= 112) return 7;
        if (angle <= 157) return 6;
        return 5;
    }

    /** Hex-logs a frame to logcat and the rolling file. Identical frames are counted, not repeated. */
    public static void capture(String source, String caller, int mode, byte[] frame) {
        capture(source, caller, mode, frame, null, "");
    }

    public static synchronized void capture(String source, String caller, int mode, byte[] frame, byte[] after,
                                            String extra) {
        try {
            if (!DanpungLog.on()) {
                return;
            }
            syncLogState(source);
            String hex = hex(frame);
            String key = source + "|" + caller;
            String value = after == null ? hex : hex + "/" + hex(after);
            String last = LAST.get(key);
            if (value.equals(last)) {
                Integer repeats = REPEATS.get(key);
                int count = repeats == null ? 1 : repeats.intValue() + 1;
                if (count >= REPEAT_FLUSH) {
                    write(source, stamp() + " src=" + source + " caller=" + caller + " repeat=" + count + " same-frame");
                    count = 0;
                }
                REPEATS.put(key, Integer.valueOf(count));
                return;
            }
            Integer repeats = REPEATS.get(key);
            if (repeats != null && repeats.intValue() > 0) {
                write(source, stamp() + " src=" + source + " caller=" + caller + " repeat=" + repeats + " same-frame");
            }
            REPEATS.put(key, Integer.valueOf(0));
            LAST.put(key, value);
            StringBuilder line = new StringBuilder();
            line.append(stamp()).append(" src=").append(source).append(" caller=").append(caller)
                    .append(" mode=").append(mode).append(' ').append(decode(frame)).append(" hex=").append(hex);
            if (after != null) {
                line.append(" after=").append(hex(after)).append(' ').append(decodeOut(after));
            }
            if (extra != null) {
                line.append(extra);
            }
            String text = line.toString();
            Log.i(TAG, text);
            write(source, text);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    // SimpleDateFormat is mutable. Each logging thread owns its instance and
    // still observes changes to the vehicle's time zone on the very next line.
    private static final ThreadLocal<SimpleDateFormat> WALL_CLOCK = new ThreadLocal<SimpleDateFormat>();

    static String stamp() {
        long now = System.currentTimeMillis();
        SimpleDateFormat format = WALL_CLOCK.get();
        if (format == null) {
            format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
            WALL_CLOCK.set(format);
        } else {
            format.setTimeZone(TimeZone.getDefault());
        }
        String wall = format.format(new Date(now));
        return wall + " t=" + now + " up=" + SystemClock.elapsedRealtime();
    }

    static String hex(byte[] f) {
        if (f == null) {
            return "null";
        }
        int length = Math.min(f.length, 256);
        StringBuilder out = new StringBuilder(length * 2);
        for (int i = 0; i < length; i++) {
            int b = f[i] & 0xff;
            out.append(Character.forDigit(b >> 4, 16)).append(Character.forDigit(b & 15, 16));
        }
        if (length < f.length) {
            out.append("...");
        }
        return out.toString();
    }

    static String decode(byte[] f) {
        if (f == null) {
            return "len=0";
        }
        StringBuilder out = new StringBuilder();
        out.append("len=").append(f.length);
        if (f.length < 2) {
            return out.toString();
        }
        out.append(" b0=").append(Integer.toHexString(f[0] & 0xff));
        int n = f[1] & 0xff;
        out.append(" n=").append(n);
        int lanes = Math.min(n, MAX_LANES);
        if (f.length >= 43) {
            out.append(" st=");
            for (int k = 0; k < lanes; k++) {
                if (k > 0) out.append(',');
                out.append(Integer.toHexString(f[3 + k] & 0xff));
            }
            out.append(" ar=");
            for (int k = 0; k < lanes; k++) {
                if (k > 0) out.append(',');
                for (int j = 0; j < 3; j++) {
                    if (j > 0) out.append('.');
                    out.append(Integer.toHexString(f[19 + 3 * k + j] & 0xff));
                }
            }
        }
        out.append(" other=");
        boolean any = false;
        for (int i = 2; i < f.length && i < 256; i++) {
            boolean known = (i >= 3 && i < 3 + lanes) || (i >= 19 && i < 19 + 3 * lanes);
            if (!known && f[i] != 0) {
                if (any) out.append(',');
                out.append(i).append(':').append(Integer.toHexString(f[i] & 0xff));
                any = true;
            }
        }
        if (!any) out.append('-');
        return out.toString();
    }

    /** Short decode of a sent frame: out.st, out.b2 (pocket byte, hex), out.ar. */
    static String decodeOut(byte[] f) {
        StringBuilder out = new StringBuilder();
        int lanes = Math.min(f[1] & 0xff, MAX_LANES);
        out.append("out.st=");
        for (int k = 0; k < lanes; k++) {
            if (k > 0) out.append(',');
            out.append(Integer.toHexString(f[3 + k] & 0xff));
        }
        out.append(" out.b2=").append(Integer.toHexString(f[2] & 0xff)).append(" out.ar=");
        for (int k = 0; k < lanes; k++) {
            if (k > 0) out.append(',');
            for (int j = 0; j < 3; j++) {
                if (j > 0) out.append('.');
                out.append(Integer.toHexString(f[19 + 3 * k + j] & 0xff));
            }
        }
        return out.toString();
    }

    static String packageFor(String source) {
        if ("aa".equals(source)) return "com.google.android.projection.sink";
        if ("cp".equals(source)) return "com.daudio.app.dipo";
        return "com.mnsoft.navi";
    }

    private static File logFile(String source) {
        return new File(root + packageFor(source) + "/files/" + DanpungLog.fileName());
    }

    /**
     * Drops the change-only log state when logging came back on or a collect moved the own file away,
     * so the current state is logged again in the new file. Call only after DanpungLog.on() returned
     * true. This state is read by log lines alone, never by a guidance decision.
     */
    private static synchronized void syncLogState(String source) {
        int current = DanpungLog.generation();
        if (current == logGeneration && (!HEADER_WRITTEN.contains(source) || logFile(source).exists())) {
            return;
        }
        logGeneration = current;
        GATE_LAST.clear();
        LAST.clear();
        REPEATS.clear();
        HEADER_WRITTEN.clear();
    }

    /** Short boot id: wall time can be wrong after boot, so it ties a file to one boot. Empty if unreadable. */
    private static String bootField() {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/sys/kernel/random/boot_id");
            byte[] id = new byte[8];
            int count = in.read(id);
            return count == 8 ? " boot=" + new String(id, "US-ASCII") : "";
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                    // nothing else to do
                }
            }
        }
    }

    private static byte[] sessionHeader(String source) throws java.io.IOException {
        return (stamp() + " session pid=" + Process.myPid() + " uid=" + Process.myUid()
                + " src=" + source + " build=" + BUILD + bootField() + "\n").getBytes("UTF-8");
    }

    private static synchronized void write(String source, String line) {
        if (!DanpungLog.on()) return;
        synchronized (DanpungLog.WRITER) {
            append(source, line);
        }
    }

    /** All handles in this method are closed before the generation watcher can ACK. */
    private static void append(String source, String line) {
        try {
            DanpungLog.prepareFile();
            if (!DanpungLog.on()) {
                return;
            }
            File dir = new File(root + packageFor(source) + "/files");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                DanpungLog.fileClosed(false);
                warn("cannot create " + dir);
                return;
            }
            File file = logFile(source);
            boolean known = HEADER_WRITTEN.contains(source);
            // Every new file starts with a header: first write of a process or generation, rotation, collect.
            byte[] head = !known || !file.exists() ? sessionHeader(source) : new byte[0];
            byte[] body = (line + "\n").getBytes("UTF-8");
            long required = file.length() + head.length + body.length;
            if (required > GENERATION_BYTES && file.exists()) {
                File old = new File(dir, file.getName() + ".1");
                if ((!old.exists() || old.isFile()) && file.renameTo(old)) {
                    if (head.length == 0) head = sessionHeader(source);
                } else {
                    warn("cannot rotate " + file);
                    // Keep appending within a fixed budget and retry rotation on
                    // the next write. Detailed logcat continues even at this cap.
                    if (required > ROTATION_FALLBACK_BYTES) return;
                }
            }
            byte[] text = new byte[head.length + body.length];
            System.arraycopy(head, 0, text, 0, head.length);
            System.arraycopy(body, 0, text, head.length, body.length);
            FileOutputStream out = new FileOutputStream(file, true);
            try {
                out.write(text);
            } finally {
                out.close();
            }
            DanpungLog.fileClosed(true);
            HEADER_WRITTEN.add(source);
        } catch (Throwable t) {
            DanpungLog.fileClosed(false);
            warn(String.valueOf(t));
        }
    }

    private static void warn(String message) {
        if (!fileWarned) {
            fileWarned = true;
            try {
                Log.w(TAG, "lane file log: " + message);
            } catch (Throwable ignored) {
                // nothing else to do
            }
        }
    }
}
