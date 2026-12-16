// SPDX-License-Identifier: GPL-3.0-or-later

// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import kr.danpung.usbexisting.WirelessPolicy;

import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** 화면 배치 및 테마의 선언값과 세션 결정을 숫자로 정리한다. 휴대전화가 최종 표시를 결정하며 이 함수의 오류가 DiPO로 전파되지 않도록 한다. */
final class CpLayoutDiag {
    static final String TAG = "DanpungPPOwner";
    static final String PROP_THEME = "sys.danpung.cptheme";
    static final String PROP_SESSION = "sys.danpung.cpsess";
    static final String PROP_LAYOUT = "sys.danpung.cplayout";
    static final String PROP_REQUEST = "sys.danpung.cpreq";
    static final String REC_INFO = "danpung-cpc.info", REC_SETUP = "danpung-cpc.setup", REC_STREAMS = "danpung-cpc.streams",
            REC_ADMIT = "danpung-cpc.admit", REC_DIPLAY = "danpung-cpc.diplay", REC_VS = "danpung-cpc.vs";
    private static final String[] LEGACY_SESSION_RECORDS = {
        REC_ADMIT, REC_INFO, REC_SETUP, REC_STREAMS, REC_DIPLAY
    };
    /** written by the iAP2 process (theme.c): format 1, 0x4300 received, 0x4301 sent, result of the newest request */
    static final String REC_REQUEST = "danpung-theme.req";
    static final int MAX = 99999999, PROP_MAX = 91;
    static volatile long holdDepth;
    private static int previousSetupTx = -1, sessionSetupTx = -1;
    private static int guardStrikes;
    private static boolean guardTripped;
    /** cpsessx okn: themed sessions that reached SETUP in this DiPO process (this boot); never reset by attached(). */
    private static int okSessions;
    /** cpsessx ce: stock reported a connection failure (CarPlayService.onSessionFailed) since the last start or end. */
    private static boolean connectionError;
    private static boolean cleanSetupEnd;

    static synchronized boolean cleanSetupEnded() {
        return cleanSetupEnd && !live && !connectionError && !guardTripped;
    }
    /** Health guard evaluation on cpsess ev=3 (-1 on ev=1..2 or a power interruption). */
    static final int GE_NONE = -1, GE_STRIKE = 0, GE_NOT_THEMED = 1, GE_DURATION = 2,
        GE_OWNER_DISC = 3, GE_PP_SWITCH = 4, GE_TRIPPED = 5, GE_HEALTHY_RESET = 6,
        GE_UNKNOWN_INPUT = 7, GE_ALREADY_GUARDED = 8;
    /** how long after a session start its records are read again; host tests make it long */
    static volatile long recheckMs = 3000L;
    /** the events of a cpsess and a cplayout line */
    static final int START = 1, RECHECK = 2, END = 3;
    /** the event of a cpreq line that no session event wrote: the theme worker's pass found the record changed */
    static final int PASS = 0;
    /** the events of a cptheme line */
    static final int ATTACH = 1, STATE = 2, WAKE = 3;
    /** the thirteen numbers of the /info record after its format number, and the largest value each may show */
    static final String[] INFO_NAMES = { "vspi", "panels", "area", "edge", "w", "h", "wmm", "hmm", "disp", "tgate", "treply", "theme", "only" };
    static final int[] INFO_MAX = { 999999, 99, 1, 9, 9999, 9999, 9999, 9999, 9, 1, 1, 1, 1 };
    /**
     * The four numbers of the SETUP record after its format version:
     * [1] offered feature bits (offer), [2] enabled feature bits (en),
     * [3] Rust diag::setup enabled (mode != S0: S1 or S2 admitted; wire key "sg"),
     * [4] Rust diag::setup theme (mode == S2: Ultra/theme admitted; wire key "sp").
     * Wire keys "sg" and "sp" are kept unchanged for strict CPLAYOUT/CPLAYOUT2 parser
     * compatibility (dp-logd basic.rs and logfilter.sh).
     */
    static final String[] SETUP_NAMES = { "offer", "en", "sg", "sp" };
    static final int[] SETUP_MAX = { 15, 15, 1, 1 };

    /** host tests read lines and properties here; null on the car */
    interface Sink {
        void line(String text);

        void prop(String key, String value);
    }

    static volatile Sink sink;
    /** dedicated unit-test sink for proactive cpdisp v=1 lines so existing CpLayoutDiag.sink assertions stay untouched */
    static volatile Sink dispSink;
    /** host tests: a fixed uptime in ms, or -1 for the clock */
    static volatile long testNow = -1;
    /** host tests: 1 or 0 instead of reading the two settings, -1 on the car */
    static volatile int testWanted = -1;
    /** host tests: true sends the sink's properties through the writer thread, as on the car */
    static volatile boolean testAsync;
    /** properties waiting for the writer thread, oldest first; a full queue drops its oldest entry */
    private static final LinkedBlockingQueue<String[]> QUEUE = new LinkedBlockingQueue<String[]>(64);
    /** handed over and not yet written (host tests wait for 0) */
    static final AtomicInteger pending = new AtomicInteger();
    private static Thread writer;

    private static File dir;
    private static int seq;
    private static int dispSeq;
    private static boolean rotatedForUpcoming;
    private static int attachUp = -1, themeState = -1, themeWhy, themeUp = -1, firstReadyUp = -1, themeChanges;
    private static int session, transport, startUp = -1, createdUp = -1;
    private static int sessionPower = -1;
    /** the session that owns the three "0" properties; 0 until a session wrote its properties */
    private static int firstSession;
    /** the request numbers last written out (rx, tx, last; -1 no record); -2 before anything was written */
    private static int seenRx = -2, seenTx = -2, seenLast = -2;
    private static String frameSummary;
    private static boolean live;
    private static long generation;

    private CpLayoutDiag() {
    }

    static int clamp(long v, int lo, int hi) {
        return v < lo ? lo : v > hi ? hi : (int) v;
    }

    /** ms since boot, not clamped: for differences (the theme worker's fast window), never for a line or a property */
    static long clock() {
        long fixed = testNow;
        if (fixed >= 0) return fixed;
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable t) {
            return System.nanoTime() / 1000000L;
        }
    }

    /** ms since boot, 0..99999999 (about 27 hours; the head unit boots with the car) */
    static int uptime() {
        long fixed = testNow;
        if (fixed >= 0) return clamp(fixed, 0, MAX);
        try {
            return clamp(SystemClock.elapsedRealtime(), 0, MAX);
        } catch (Throwable t) {
            return clamp(System.nanoTime() / 1000000L, 0, MAX);
        }
    }

    static int[] record(File file, int count) {
        return record(file, count, 1);
    }

    /**
     * A record file of the patched library: count numbers on one line, the first the format version (a single number has
     * no format). null when absent, longer than 200 bytes, wrong count/version, >8 digits, or out-of-contract v2 fields.
     */
    static int[] record(File file, int count, int version) {
        try {
            if (file == null || !file.isFile() || file.length() < 2 || file.length() > 200) return null;
            byte[] b = new byte[201];
            int n = 0;
            FileInputStream in = new FileInputStream(file);
            try {
                int got;
                while (n < b.length && (got = in.read(b, n, b.length - n)) > 0) n += got;
            } finally {
                in.close();
            }
            if (n < 2 || n > 200 || b[n - 1] != '\n') return null;
            int[] out = new int[count];
            int at = 0, digits = 0;
            long v = 0;
            for (int i = 0; i < n; i++) {
                int c = b[i];
                if (c >= '0' && c <= '9') {
                    if (++digits > 8) return null;
                    v = v * 10 + (c - '0');
                } else if ((c == ' ' && i < n - 1 || c == '\n' && i == n - 1) && digits > 0 && at < count) {
                    out[at++] = (int) v;
                    v = 0;
                    digits = 0;
                } else {
                    return null;
                }
            }
            if (at != count || (count > 1 && out[0] != version)) return null;
            if (version == 2 && count == 18) {
                if ((out[14] != 0 && out[14] != 2 && out[14] != 3) || out[15] > 1 || out[16] > 2 || out[17] > 1) return null;
            } else if (version == 2 && count == 14) {
                if (out[5] == 1 || out[5] > 4 || out[6] > 1 || out[7] > 7 || out[7] == 6 || out[8] > 3 || out[9] > 1
                        || (out[5] == 0 && (out[6] != 0 || out[7] != 0 || out[8] != 0 || out[9] != 0))
                        || out[10] > 1 || out[11] > 9999 || out[12] > out[11] || out[13] > 6
                        || (out[10] == 0 && (out[11] != 0 || out[12] != 0 || out[13] != 0))) return null;
            } else if (version == 2 && count == 10) {
                if (out[1] > 127) return null;
                for (int k = 0; k < 4; k++) {
                    int lv = out[2 + 2 * k], ag = out[3 + 2 * k];
                    if (lv > 1 || ag > 3 || (ag == 0 && lv != 0)) return null;
                }
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Parses the first LF-terminated line of a diagnostic record file (supporting multi-line files such as
     * danpung-cpc.admit up to 4 KiB and signed fields 1..count-1 within 8 decimal digits).
     */
    static int[] firstLineRecord(File file, int count, int version) {
        try {
            if (file == null || !file.isFile() || !regularOrAbsentTarget(file)) return null;
            long len = file.length();
            if (len < 2 || len > 4096) return null;
            byte[] b = new byte[256];
            int n = 0;
            FileInputStream in = new FileInputStream(file);
            try {
                int got;
                while (n < b.length && (got = in.read(b, n, b.length - n)) > 0) n += got;
            } finally {
                in.close();
            }
            int end = -1;
            for (int i = 0; i < n; i++) {
                if (b[i] == '\n') {
                    end = i;
                    break;
                }
            }
            if (end < 1 || end > 200) return null;
            int[] out = new int[count];
            int at = 0, digits = 0;
            boolean neg = false;
            boolean leadingZero = false;
            long v = 0;
            for (int i = 0; i <= end; i++) {
                int c = b[i];
                if (c == '-' && digits == 0 && !neg && at > 0) {
                    neg = true;
                } else if (c >= '0' && c <= '9') {
                    if (digits == 0 && c == '0') leadingZero = true;
                    else if (leadingZero) return null;
                    if (++digits > 8) return null;
                    v = v * 10 + (c - '0');
                } else if ((c == ' ' && i < end || c == '\n' && i == end) && digits > 0 && at < count) {
                    if (neg && v == 0) return null;
                    out[at++] = neg ? -(int) v : (int) v;
                    v = 0;
                    digits = 0;
                    neg = false;
                    leadingZero = false;
                } else {
                    return null;
                }
            }
            if (at != count || (count > 1 && out[0] != version)) return null;
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean regularOrAbsentTarget(File path) {
        try {
            if (path == null || path.isDirectory()) return false;
            File abs = path.getAbsoluteFile();
            File up = abs.getParentFile();
            if (up == null) return false;
            File canon = abs.getCanonicalFile();
            return canon.equals(abs) && canon.equals(new File(up.getCanonicalFile(), abs.getName()));
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean has(String name) {
        try {
            return dir != null && new File(dir, name).isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Rust rotates its own records at native generation start, even when SETUP precedes the Java callbacks.
     * Older installations with a v1 /info producer use the Java archive. VsChannel owns .vs in both cases. */
    private static void rotateLegacySessionRecords() {
        try {
            if (dir == null || new File("/system/lib/libDCarPlay.so").isFile()
                    || firstLineRecord(new File(dir, REC_INFO), 14, 1) == null) return;
            for (int i = 0; i < LEGACY_SESSION_RECORDS.length; i++) {
                String name = LEGACY_SESSION_RECORDS[i];
                File src = new File(dir, name);
                if (!src.isFile() || !regularOrAbsentTarget(src)) continue;
                File dst = new File(dir, name + ".prev");
                if (!regularOrAbsentTarget(dst)) continue;
                if (src.renameTo(dst)) continue;
                byte[] data = StartSession.readBounded(src, 4096);
                if (data == null) continue;
                File tmp = new File(dir, "." + name + ".prev.tmp");
                if (!regularOrAbsentTarget(tmp)) continue;
                try {
                    java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
                    try {
                        out.write(data);
                    } finally {
                        out.close();
                    }
                    if (dst.isFile() && !dst.delete()) continue;
                    if (tmp.renameTo(dst)) {
                        src.delete();
                    }
                } finally {
                    tmp.delete();
                }
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void prepareNextSession() {
        if (!live && createdUp < 0 && !rotatedForUpcoming) {
            rotateLegacySessionRecords();
            rotatedForUpcoming = true;
        }
    }

    /** Preserves prior session diagnostic files on disk for post-disconnect USB exports; next session rotates to .prev. */
    static synchronized void forget() {
        rotatedForUpcoming = false;
    }

    static boolean wanted() {
        int fixed = testWanted;
        if (fixed >= 0) return fixed == 1;
        try {
            return DanpungTheme.enabled() || "1".equals(DanpungClimate.prop(DanpungClimate.PROP_ON)) && new File(DanpungClimate.FLAG).isFile();
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean lines() {
        try {
            return sink != null || AaDiag.on();
        } catch (Throwable t) {
            return false;
        }
    }

    static synchronized void attached(File files) {
        attached(files, false);
    }

    /** DiPO started (CarPlayService.onCreate): where the files are, when, and no record of an earlier process. */
    static synchronized void attached(File files, boolean alreadyGuarded) {
        cleanSetupEnd = false;
        try {
            dir = files;
            generation++;
            holdDepth = 0;
            previousSetupTx = sessionSetupTx = -1;
            guardTripped = alreadyGuarded;
            guardStrikes = alreadyGuarded ? 2 : 0;
            VsChannel.keys = new VsChannel.KeyReads();
            rotatedForUpcoming = false;
            rotateLegacySessionRecords();
            // the request counts start anew with the CarPlay service, like the session numbers
            if (dir != null) {
                new File(dir, REC_REQUEST).delete();
            }
            firstSession = 0;
            seenRx = seenTx = seenLast = -2;
            attachUp = uptime();
            themeState = -1;
            themeWhy = 0;
            themeUp = firstReadyUp = -1;
            themeChanges = 0;
            session = 0;
            startUp = createdUp = -1;
            live = false;
            themeOut(ATTACH, 0, true);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void markGuardTripped() {
        guardTripped = true;
        if (guardStrikes < 2) guardStrikes = 2;
    }

    static synchronized int currentGuardStrikes() {
        return guardStrikes;
    }

    /** Called by the theme worker only for an explicit request from the manager. */
    static synchronized boolean retryGuardWhenIdle() {
        if (live || createdUp >= 0 || !guardTripped) return false;
        DanpungClimate.setProp(DanpungTheme.PROP_GUARD, "0");
        if (!"0".equals(DanpungClimate.prop(DanpungTheme.PROP_GUARD))) return false;
        guardTripped = false;
        guardStrikes = 0;
        DanpungClimate.themeGuarded = false;
        return true;
    }

    /** True when danpung-cpc.setup is a v2 record written at or after episodeStartTx. */
    static synchronized boolean hasMatchingSetup(int episodeStartTx) {
        return hasMatchingSetupInRange(episodeStartTx, 0);
    }

    /** True when danpung-cpc.setup is a v2 record written for a tx in [minTx, maxTx] (maxTx <= 0 means unbounded). */
    static synchronized boolean hasMatchingSetupInRange(int minTx, int maxTx) {
        try {
            if (dir == null || minTx <= 0 || (maxTx > 0 && maxTx < minTx)) return false;
            int[] setup = record(new File(dir, REC_SETUP), 14, 2);
            return setup != null && setup[0] == 2 && setup[10] == 1
                    && setup[12] >= minTx && (maxTx <= 0 || setup[12] <= maxTx);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Records one settled pre-SETUP themed bootstrap failure (0x4301 sent without reaching SETUP/started). */
    static synchronized boolean recordPreSessionFailure(ThemeChannels channels, long startMs, long endMs) {
        try {
            rotatedForUpcoming = false;
            if (guardTripped) return false;
            if (session < 9999) session++;
            transport = 1;
            int dur = startMs >= 0L && endMs >= startMs ? clamp((endMs - startMs) / 1000L, 0, 99999) : 0;
            if (guardStrikes < 2) guardStrikes++;
            int ge = guardStrikes >= 2 ? GE_TRIPPED : GE_STRIKE;
            boolean trippedNow = ge == GE_TRIPPED;
            if (trippedNow) guardTripped = true;
            int gd = clamp(guardStrikes, 0, 2);

            boolean props = wanted();
            if (!props && !lines()) {
                connectionError = false;
                return trippedNow;
            }
            if (props && firstSession == 0) firstSession = session;
            boolean first = props && session == firstSession;
            ThemeChannels.Count alt = channels == null ? null : channels.cluster.count;
            ThemeChannels.Count sync = channels == null ? null : channels.sync.count;
            int c32 = alt == null ? -1 : clamp(alt.accepted, 0, 99);
            int c35 = sync == null ? -1 : clamp(sync.accepted, 0, 99);
            int k32 = alt == null ? -1 : clamp(alt.bytes / 1024L, 0, 999999);
            int k35 = sync == null ? -1 : clamp(sync.bytes / 1024L, 0, 999999);
            int sk = sync == null ? -1 : clamp(sync.key, -1, 1);
            int sr = sync == null ? -1 : clamp(sync.resets, 0, 99);
            int sy = sync == null ? -1 : clamp(sync.ready, 0, 1);
            int sm = sync == null ? -1 : clamp(sync.messages, 0, 9999);
            int id = has(DanpungTheme.IDENTITY) ? 1 : 0, cr = has(DanpungClimate.READY) ? 1 : 0;
            int tr = has(DanpungTheme.READY) ? 1 : 0, rp = has(DanpungTheme.REPLY) ? 1 : 0;
            int upShown = startMs >= 0L ? clamp(startMs, 0, MAX) : -1;
            String value = "v1;" + session + ";" + END + ";" + transport + ";" + upShown + ";" + themeState + ";" + themeWhy
                    + ";" + id + ";" + cr + ";" + tr + ";" + rp + ";" + dur + ";" + c32 + ";" + c35 + ";" + k32 + ";" + k35
                    + ";" + sk + ";" + sr + ";" + sy + ";" + sm;
            if (props) prop(PROP_SESSION, value);
            if (first) prop(PROP_SESSION + "0", value);
            VsChannel.KeyReads keys = VsChannel.keys;
            int kr, ka;
            synchronized (keys) { kr = clamp(keys.retries, 0, 9999); ka = clamp(keys.unavailable, 0, 9999); }
            line("cpsess v=2 seq=" + next() + " ev=" + END + " n=" + session + " tr=" + transport + " up=" + upShown
                    + " st=" + themeState + " why=" + themeWhy + " id=" + id + " cr=" + cr + " trd=" + tr + " rp=" + rp
                    + " dur=" + dur + " c32=" + c32 + " c35=" + c35 + " k32=" + k32 + " k35=" + k35
                    + " sk=" + sk + " sr=" + sr + " sy=" + sy + " sm=" + sm
                    + " kr=" + kr + " ka=" + ka + " gd=" + gd + " ge=" + ge + " ow=0 sw=0 hd=0 gn=0");
            endExtra();
            requestOut(END, dir == null ? null : record(new File(dir, REC_REQUEST), 4), props, first);
            return trippedNow;
        } catch (Throwable t) {
            return false;
        }
    }

    /** The theme worker's state or its reason changed (DanpungTheme.Worker.state; the numbers are DanpungTheme.WHY_*). */
    static synchronized void theme(int state, int why) {
        try {
            themeState = clamp(state, 0, 5);
            themeWhy = clamp(why, 0, 99);
            themeUp = uptime();
            if ((themeState == 3 || themeState == 4) && firstReadyUp < 0) firstReadyUp = themeUp;
            if (themeChanges < 9999) themeChanges++;
            themeOut(STATE, 0, true);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** T2: network/tether broadcast woke the theme worker; log wake source 1..3 without altering state properties. */
    static synchronized void themeWake(int wk) {
        try {
            if (wk < 1 || wk > 3) return;
            int up = uptime();
            line("cptheme v=2 seq=" + next() + " ev=" + WAKE + " up=" + up + " st=" + themeState + " why=" + themeWhy
                    + " att=" + attachUp + " first=" + firstReadyUp + " n=" + themeChanges + " wk=" + wk);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    private static void themeOut(int ev, int wk, boolean writeProp) {
        int up = ev == ATTACH ? attachUp : themeUp;
        if (writeProp) {
            prop(PROP_THEME, "v1;" + attachUp + ";" + themeState + ";" + themeWhy + ";" + themeUp + ";" + firstReadyUp + ";" + themeChanges);
        }
        line("cptheme v=2 seq=" + next() + " ev=" + ev + " up=" + up + " st=" + themeState + " why=" + themeWhy + " att=" + attachUp
                + " first=" + firstReadyUp + " n=" + themeChanges + " wk=" + wk);
    }

    static synchronized void sessionCreated() {
        cleanSetupEnd = false;
        if (!live && createdUp < 0) {
            if (!rotatedForUpcoming) {
                rotateLegacySessionRecords();
            }
            rotatedForUpcoming = true;
            createdUp = uptime();
            sessionPower = WirelessPolicy.powerCycle();
        }
    }

    static synchronized void clearSessionCreated() {
        if (!live) {
            createdUp = -1;
            rotatedForUpcoming = false;
        }
    }

    /** onSessionStarted. The patched library's records are read now and once more recheckMs later. */
    static synchronized void sessionStarted(int kind, ThemeChannels channels) {
        cleanSetupEnd = false;
        try {
            rotatedForUpcoming = false;
            if (session < 9999) session++;
            final long mineGeneration = ++generation;
            previousSetupTx = sessionSetupTx;
            sessionSetupTx = -1;
            transport = clamp(kind, -1, 9);
            if (createdUp < 0 || live) sessionPower = WirelessPolicy.powerCycle();
            startUp = uptime();
            live = true;
            connectionError = false;
            sessionOut(START, channels, holdDepth, -1, -1, true);
            final int mine = session;
            final ThemeChannels held = channels;
            Thread again = new Thread("danpung-cplayout") {
                @Override
                public void run() {
                    try {
                        Thread.sleep(recheckMs);
                        synchronized (CpLayoutDiag.class) {
                            if (mineGeneration == generation) recheck(mine, held);
                        }
                    } catch (Throwable t) {
                        // diagnostics only
                    }
                }
            };
            again.setDaemon(true);
            again.start();
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void recheck(int mine, ThemeChannels channels) {
        try {
            if (live && mine == session) sessionOut(RECHECK, channels, holdDepth, -1, -1, true);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void sessionEnded(int kind, ThemeChannels channels) {
        sessionEnded(kind, channels, holdDepth, -1, -1);
    }

    /** onSessionFinalized, before the theme sockets of the session are closed. Returns true when health guard newly tripped. */
    static synchronized boolean sessionEnded(int kind, ThemeChannels channels, long depthAtEnd, int ownerDisconnect, int switchChanged) {
        cleanSetupEnd = false;
        try {
            boolean wasLive = live;
            if (!wasLive) {
                // a finalize without a start (native may deliver the two on different threads): still its own number
                if (session < 9999) session++;
                previousSetupTx = sessionSetupTx;
                sessionSetupTx = -1;
                transport = clamp(kind, -1, 9);
                startUp = -1;
            }
            boolean trippedNow = sessionOut(END, channels, depthAtEnd, ownerDisconnect, switchChanged, wasLive);
            live = false;
            createdUp = -1;
            rotatedForUpcoming = false;
            return trippedNow;
        } catch (Throwable t) {
            return false;
        }
    }

    /** One more, at most 9999. */
    private static int bumped(int value) {
        return value < 9999 ? value + 1 : value;
    }

    /** CarPlayService.onSessionFailed: stock's own connection error; reported on the next cpsessx line. */
    static synchronized void noteConnectionError() {
        cleanSetupEnd = false;
        connectionError = true;
    }

    /**
     * The auxiliary end line after a cpsess v=2 ev=3 line, which keeps its fixed 29 fields: the same session number,
     * themed sessions that reached SETUP in this process (okn) and whether stock reported a connection error (ce).
     */
    private static void endExtra() {
        int ce = connectionError ? 1 : 0;
        connectionError = false;
        line("cpsessx v=1 seq=" + next() + " n=" + session + " okn=" + clamp(okSessions, 0, 9999) + " ce=" + ce);
    }

    private static int evaluateHealthGuard(int dur, int sy, int guardThemed, int ow, int sw, boolean wasLive) {
        if (transport != 1 || guardThemed != 1) return GE_NOT_THEMED;
        if (guardTripped) return GE_ALREADY_GUARDED;
        if (sy == 1 || (wasLive && dur >= 60)) {
            guardStrikes = 0;
            return GE_HEALTHY_RESET;
        }
        if (dur < 0 || dur > 10) return GE_DURATION;
        if (ow == 1) return GE_OWNER_DISC;
        if (sw == 1) return GE_PP_SWITCH;
        if (ow < 0 || sw < 0) return GE_UNKNOWN_INPUT;
        if (guardStrikes < 2) guardStrikes++;
        if (guardStrikes >= 2) {
            guardTripped = true;
            return GE_TRIPPED;
        }
        return GE_STRIKE;
    }

    private static boolean sessionOut(int ev, ThemeChannels channels, long depthShown, int ownerDisconnect, int switchChanged, boolean wasLive) {
        boolean props = wanted();
        int refUp = wasLive ? startUp : createdUp;
        int dur = ev == END && refUp >= 0 ? clamp((uptime() - refUp) / 1000L, 0, 99999) : -1;
        ThemeChannels.Count alt = channels == null ? null : channels.cluster.count;
        ThemeChannels.Count sync = channels == null ? null : channels.sync.count;
        int sy = sync == null ? -1 : clamp(sync.ready, 0, 1);
        int ow = ev == END ? clamp(ownerDisconnect, -1, 1) : -1;
        int sw = ev == END ? clamp(switchChanged, -1, 1) : -1;

        boolean needFiles = props || lines() || ev == END;
        int[] info = null, setup = null, streams2 = null, streams1 = null;
        if (needFiles && dir != null) {
            info = record(new File(dir, REC_INFO), 18, 2);
            if (info == null) info = record(new File(dir, REC_INFO), 14);
            setup = record(new File(dir, REC_SETUP), 14, 2);
            if (setup == null) setup = record(new File(dir, REC_SETUP), 5);
            streams2 = record(new File(dir, REC_STREAMS), 10, 2);
            if (streams2 == null) streams1 = record(new File(dir, REC_STREAMS), 1);
        }
        int lt = setup == null ? -1 : setup[0] == 2 ? clamp(setup[6], 0, 1) : clamp(setup[4], 0, 1);
        int setupTheme = setup == null ? -1 : clamp(setup[4], 0, 1);
        boolean uiSyncEnabled = setup != null && (setup[2] & 8) != 0;
        int guardThemed = setup == null ? -1
                : setup[0] == 2 ? (lt == 1 && setupTheme == 1 && uiSyncEnabled ? 1 : 0)
                : (setupTheme == 1 && uiSyncEnabled ? 1 : 0);
        int ge = GE_NONE;
        boolean trippedNow = false;
        if (ev == END) {
            // Only an attributed owner disconnect after a confirmed S2 SETUP
            // and UI sync can retire a short startup at service destruction.
            cleanSetupEnd = wasLive && depthShown == 1 && transport == 1 && ow == 1
                    && !connectionError && sy == 1 && guardThemed == 1 && setup[0] == 2
                    && setup[3] == 1 && setup[10] == 1 && setup[12] > 0 && setup[12] <= setup[11];
            // Keep the actual owner and selection values. A confirmed power
            // boundary contributes neither a strike nor healthy parked time.
            if (transport != 1 || guardThemed != 1 || refUp < 0 || !WirelessPolicy.powerInterrupted(sessionPower))
                ge = evaluateHealthGuard(dur, sy, guardThemed, ow, sw, wasLive);
            trippedNow = ge == GE_TRIPPED;
            if (guardThemed == 1) okSessions = bumped(okSessions);
        }
        int gd = clamp(guardStrikes, 0, 2);

        if (dir != null) {
            int[] admit = firstLineRecord(new File(dir, REC_ADMIT), 11, 1);
            if (admit != null) {
                emitCpDisp("stage=2 ev=" + dispInt(ev)
                        + " ord=" + dispInt(admit[1])
                        + " hook=" + dispInt(admit[2])
                        + " ps=" + dispInt(admit[3])
                        + " cs=" + dispInt(admit[4])
                        + " wl=" + dispInt(admit[5])
                        + " ad=" + dispInt(admit[6])
                        + " la=" + dispInt(admit[7])
                        + " of=" + dispInt(admit[8])
                        + " ap=" + dispInt(admit[9])
                        + " st=" + dispInt(admit[10]));
            }
            int[] diplay = firstLineRecord(new File(dir, REC_DIPLAY), 10, 1);
            if (diplay != null) {
                emitCpDisp("stage=3 ev=" + dispInt(ev)
                        + " mode=" + dispInt(diplay[1])
                        + " px=" + dispInt(diplay[2]) + "x" + dispInt(diplay[3])
                        + " mm=" + dispInt(diplay[4]) + "x" + dispInt(diplay[5])
                        + " scale=" + dispInt(diplay[6])
                        + " edge=" + dispInt(diplay[7])
                        + " fps=" + dispInt(diplay[8])
                        + " navdb=" + dispInt(diplay[9]));
            }
        }

        // nothing to write and nobody to read it: health guard was already evaluated above
        if (!props && !lines()) {
            if (ev == END) connectionError = false;
            return trippedNow;
        }
        if (props && firstSession == 0) firstSession = session;
        boolean first = props && session == firstSession;
        int c32 = alt == null ? -1 : clamp(alt.accepted, 0, 99), c35 = sync == null ? -1 : clamp(sync.accepted, 0, 99);
        int k32 = alt == null ? -1 : clamp(alt.bytes / 1024L, 0, 999999), k35 = sync == null ? -1 : clamp(sync.bytes / 1024L, 0, 999999);
        int sk = sync == null ? -1 : clamp(sync.key, -1, 1), sr = sync == null ? -1 : clamp(sync.resets, 0, 99);
        int sm = sync == null ? -1 : clamp(sync.messages, 0, 9999);
        int id = has(DanpungTheme.IDENTITY) ? 1 : 0, cr = has(DanpungClimate.READY) ? 1 : 0;
        int tr = has(DanpungTheme.READY) ? 1 : 0, rp = has(DanpungTheme.REPLY) ? 1 : 0;
        String value = "v1;" + session + ";" + ev + ";" + transport + ";" + startUp + ";" + themeState + ";" + themeWhy + ";" + id + ";" + cr
                + ";" + tr + ";" + rp + ";" + dur + ";" + c32 + ";" + c35 + ";" + k32 + ";" + k35 + ";" + sk + ";" + sr + ";" + sy + ";" + sm;
        if (props) prop(PROP_SESSION, value);
        if (first) prop(PROP_SESSION + "0", value);
        VsChannel.KeyReads keys = VsChannel.keys;
        int kr, ka;
        synchronized (keys) { kr = clamp(keys.retries, 0, 9999); ka = clamp(keys.unavailable, 0, 9999); }
        int hd = depthShown > 0 ? 1 : 0;
        int gn = clamp(depthShown, 0, 9999);
        line("cpsess v=2 seq=" + next() + " ev=" + ev + " n=" + session + " tr=" + transport + " up=" + startUp + " st=" + themeState
                + " why=" + themeWhy + " id=" + id + " cr=" + cr + " trd=" + tr + " rp=" + rp + " dur=" + dur + " c32=" + c32 + " c35=" + c35
                + " k32=" + k32 + " k35=" + k35 + " sk=" + sk + " sr=" + sr + " sy=" + sy + " sm=" + sm
                + " kr=" + kr + " ka=" + ka + " gd=" + gd + " ge=" + ge + " ow=" + ow + " sw=" + sw + " hd=" + hd + " gn=" + gn);
        if (ev == END) endExtra();

        StringBuilder p = new StringBuilder("v1;").append(session).append(';').append(ev).append(';').append(info == null ? 0 : 1);
        StringBuilder l = new StringBuilder("cplayout v=2 seq=").append(next()).append(" ev=").append(ev).append(" n=").append(session)
                .append(" info=").append(info == null ? 0 : 1);
        for (int k = 0; k < INFO_NAMES.length; k++) {
            int v = info == null ? -1 : clamp(info[k + 1], 0, INFO_MAX[k]);
            p.append(';').append(v);
            l.append(' ').append(INFO_NAMES[k]).append('=').append(v);
        }
        boolean infoV2 = info != null && info.length == 18 && info[0] == 2;
        l.append(" il=").append(infoV2 ? clamp(info[14], 0, 3) : -1)
                .append(" iv=").append(infoV2 ? clamp(info[15], 0, 1) : -1)
                .append(" ia=").append(infoV2 ? clamp(info[16], 0, 2) : -1)
                .append(" ifst=").append(infoV2 ? clamp(info[17], 0, 1) : -1);

        p.append(';').append(setup == null ? 0 : 1);
        l.append(" setup=").append(setup == null ? 0 : 1);
        for (int k = 0; k < SETUP_NAMES.length; k++) {
            int v = setup == null ? -1 : clamp(setup[k + 1], 0, SETUP_MAX[k]);
            p.append(';').append(v);
            l.append(' ').append(SETUP_NAMES[k]).append('=').append(v);
        }
        boolean setupV2 = setup != null && setup.length == 14 && setup[0] == 2;
        int tx = -1;
        if (setupV2 && setup[10] == 1 && setup[12] <= setup[11] && setup[11] <= 9999 && setup[13] <= 6) {
            sessionSetupTx = setup[12];
            if (previousSetupTx >= 0 && sessionSetupTx >= previousSetupTx && sessionSetupTx < 9999) {
                tx = sessionSetupTx - previousSetupTx;
            }
        }
        l.append(" sb=").append(setupV2 ? clamp(setup[5], 0, 4) : -1)
                .append(" lt=").append(setupV2 ? clamp(setup[6], 0, 1) : -1)
                .append(" ls=").append(setupV2 ? clamp(setup[7], 0, 7) : -1)
                .append(" lg=").append(setupV2 ? clamp(setup[8], 0, 3) : -1)
                .append(" lw=").append(setupV2 ? clamp(setup[9], 0, 1) : -1)
                .append(" lo=").append(setupV2 ? clamp(setup[1], 0, 15) : -1)
                .append(" tx=").append(tx);

        int bits = streams2 != null ? clamp(streams2[1], 0, 127) : streams1 != null ? clamp(streams1[0], 0, 127) : -1;
        p.append(';').append(bits);
        l.append(" streams=").append(bits);
        for (int k = 0; k < 4; k++) {
            int sv = -1;
            if (streams2 != null) {
                int lv = clamp(streams2[2 + 2 * k], 0, 1), ag = clamp(streams2[3 + 2 * k], 0, 3);
                sv = ag == 0 ? 0 : 10 * lv + ag;
            }
            l.append(" s").append(k).append('=').append(sv);
        }
        if (props) prop(PROP_LAYOUT, p.toString());
        if (first) prop(PROP_LAYOUT + "0", p.toString());
        line(l.toString());
        // the iAP2 side's request record: counts since the CarPlay service started, not of this session alone
        requestOut(ev, dir == null ? null : record(new File(dir, REC_REQUEST), 4), props, first);
        return trippedNow;
    }

    private static void requestOut(int ev, int[] req, boolean props, boolean first) {
        int rx = req == null ? -1 : clamp(req[1], 0, 9999), tx = req == null ? -1 : clamp(req[2], 0, 9999);
        int last = req == null ? -1 : clamp(req[3], 0, 9);
        seenRx = rx;
        seenTx = tx;
        seenLast = last;
        String asked = "v1;" + session + ";" + ev + ";" + (req == null ? 0 : 1) + ";" + rx + ";" + tx + ";" + last;
        if (props) prop(PROP_REQUEST, asked);
        if (first) prop(PROP_REQUEST + "0", asked);
        line("cpreq v=1 seq=" + next() + " ev=" + ev + " n=" + session + " rec=" + (req == null ? 0 : 1) + " rx=" + rx + " tx=" + tx
                + " last=" + last);
        if (frameSummary != null && tx > 0 && last == 1)
            line("cpframe v=1 tx=" + tx + frameSummary);
    }

    static synchronized void frame(int[] f, int identity) {
        String summary = " src=" + f[0] + " mode=" + f[1] + " vendor=" + f[2] + " cfg5703=" + f[3]
            + " channel=" + f[4] + " rf=" + f[8] + " v4=" + f[5] + " v6=" + f[6] + " port=" + StartSession.DEFAULT_PORT
            + " bytes=" + f[7] + " id=" + identity;
        if (summary.equals(frameSummary)) return;
        frameSummary = summary;
        line("cpframe v=1 tx=0" + summary);
        emitCpDisp("stage=1 src=" + dispInt(f[0])
                + " mode=" + dispInt(f[1])
                + " ch=" + dispInt(f[4])
                + " rf=" + dispInt(f[8])
                + " v4=" + dispInt(f[5])
                + " v6=" + dispInt(f[6])
                + " bytes=" + dispInt(f[7])
                + " id=" + dispInt(identity));
    }

    static synchronized void clearFrame() { frameSummary = null; }

    static synchronized void requestSeen() {
        try {
            if (dir == null) return;
            int[] req = record(new File(dir, REC_REQUEST), 4);
            if (req == null) return;
            if (clamp(req[1], 0, 9999) == seenRx && clamp(req[2], 0, 9999) == seenTx && clamp(req[3], 0, 9) == seenLast) return;
            boolean props = wanted();
            if (!props && !lines()) return;
            requestOut(PASS, req, props, false);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    private static int next() {
        if (seq >= MAX) seq = 0;
        return ++seq;
    }

    private static int nextDispSeq() {
        if (dispSeq >= MAX) dispSeq = 0;
        return ++dispSeq;
    }

    private static int dispInt(int v) {
        return clamp(v, -MAX, MAX);
    }

    static synchronized void emitCpDisp(String fields) {
        try {
            if (fields == null || fields.length() == 0) return;
            String text = "cpdisp v=1 seq=" + nextDispSeq() + " " + fields;
            Sink s = dispSink;
            if (s != null) s.line(text);
            Log.i("DanpungTheme", text);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static void cpDispStage4(int lane, int op, int iids, int ok, int miss, int bytes) {
        emitCpDisp("stage=4 lane=" + dispInt(lane)
                + " op=" + dispInt(op)
                + " iids=" + dispInt(iids)
                + " ok=" + dispInt(ok)
                + " miss=" + dispInt(miss)
                + " bytes=" + dispInt(bytes));
    }

    static void cpDispStage5(int ev, int ssn, int rx, int tx, int pref) {
        emitCpDisp("stage=5 ev=" + dispInt(ev)
                + " ssn=" + dispInt(ssn)
                + " rx=" + dispInt(rx)
                + " tx=" + dispInt(tx)
                + " pref=" + dispInt(pref));
    }

    private static void line(String text) {
        try {
            Sink s = sink;
            if (s != null) s.line(text);
            else if (AaDiag.on()) Log.i(TAG, text);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static void setSystemProp(String key, String value) {
        prop(key, value);
    }

    private static void prop(String key, String value) {
        try {
            if (value == null || value.length() > PROP_MAX) return;
            Sink s = sink;
            if (s != null && !testAsync) {
                s.prop(key, value);
                return;
            }
            post(key, value);
        } catch (Throwable t) {
            // a write that cannot be queued changes nothing else
        }
    }

    private static void post(String key, String value) {
        synchronized (QUEUE) {
            if (writer == null || !writer.isAlive()) {
                writer = new Thread("danpung-cpprops") {
                    @Override
                    public void run() {
                        while (true) {
                            try {
                                String[] next = QUEUE.take();
                                try {
                                    write(next[0], next[1]);
                                } finally {
                                    pending.decrementAndGet();
                                }
                            } catch (InterruptedException e) {
                                return;
                            } catch (Throwable t) {
                                // a refused write changes nothing else
                            }
                        }
                    }
                };
                writer.setDaemon(true);
                writer.start();
            }
            String[] entry = { key, value };
            pending.incrementAndGet();
            while (!QUEUE.offer(entry)) {
                if (QUEUE.poll() != null) pending.decrementAndGet();
            }
        }
    }

    /** on the writer thread only */
    private static void write(String key, String value) throws Exception {
        Sink s = sink;
        if (s != null) {
            s.prop(key, value);
            return;
        }
        Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class).invoke(null, key, value);
    }

    /** host tests: forget everything */
    static synchronized void reset() {
        cleanSetupEnd = false;
        dir = null;
        generation++;
        holdDepth = 0;
        previousSetupTx = sessionSetupTx = -1;
        guardStrikes = 0;
        guardTripped = false;
        VsChannel.keys = new VsChannel.KeyReads();
        seq = 0;
        dispSeq = 0;
        rotatedForUpcoming = false;
        attachUp = themeUp = firstReadyUp = startUp = createdUp = -1;
        themeState = -1;
        themeWhy = themeChanges = session = transport = firstSession = 0;
        seenRx = seenTx = seenLast = -2;
        frameSummary = null;
        live = false;
        okSessions = 0;
        connectionError = false;
    }
}
