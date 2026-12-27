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
import java.util.concurrent.atomic.AtomicReference;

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
    /**
     * The last connections and what decided their screen, kept without any recording. One line of 25 numbers each, newest
     * last; docs/technical/climate-theme.md names them. Never an address, a name or a key.
     */
    static final String REC_STARTS = "danpung-cpc.starts";
    static final int STARTS_FIELDS = 25, STARTS_ROWS = 12, STARTS_BYTES = 2048;
    /** handed from the Bluetooth thread, which must not wait, to the theme worker */
    static final AtomicReference<int[]> SENT = new AtomicReference<int[]>();
    /** the connection being collected; a row is written at most twice */
    private static int[] startRow;
    private static int startRows, startSeen = -1, startBoot = -2, startBuild = -2;
    private static long startSince;
    private static boolean startWritten;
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
    private static ThemeChannels sessionChannels;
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

    // Only lifecycle vetoes live here. Native S2 readiness comes from the
    // completed callbacks for the media session, never from diagnostic files.
    static synchronized boolean wirelessSession() {
        return live && transport == 1 && !connectionError && !guardTripped;
    }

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

    /** One complete unsigned line, with the declared version and field count. */
    static int[] record(File file, int count, int version) {
        return readRecord(file, count, version, 0, false);
    }

    /** Read v2 and legacy v1 from the same snapshot. A numeric stream bitmask
     * is the only legacy record without a version field. */
    static int[] layoutRecord(File file, int count, int legacy) {
        return readRecord(file, count, 2, legacy, false);
    }

    /** The first line of an admit/display log may contain signed fields.
     * The format digit is always unsigned, and decimal spelling is canonical. */
    static int[] firstLineRecord(File file, int count, int version) {
        return readRecord(file, count, version, 0, true);
    }

    private static int[] readRecord(File file, int count, int version, int legacy, boolean firstLine) {
        try {
            if (file == null || !file.isFile() || (firstLine && !regularOrAbsentTarget(file))) return null;
            long length = file.length();
            if (length < 2 || length > (firstLine ? 4096 : 200)) return null;
            // The first LF may be at byte offset 200. A complete record
            // includes the LF in its 200-byte limit, with one overflow byte.
            byte[] b = new byte[201];
            int n = 0;
            FileInputStream in = new FileInputStream(file);
            try {
                int got;
                while (n < b.length && (got = in.read(b, n, b.length - n)) > 0) n += got;
            } finally {
                in.close();
            }
            int[] io = new int[n];
            for (int i = 0; i < n; i++) io[i] = b[i];
            int size = (int) WirelessPolicy.evaluate(45, count, version, legacy, io, n, firstLine ? 1 : 0);
            return size > 0 && size <= io.length ? java.util.Arrays.copyOf(io, size) : null;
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
            sessionChannels = null;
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
            forgetStarts();
            themeOut(ATTACH, 0, true);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void markGuardTripped() {
        guardTripped = true;
        DanpungClimate.panelChanged();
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
            // The pre-session timer already established the failure window.
            int ge = evaluateHealthGuard(0, 0, 1, 0, 0, false);
            boolean trippedNow = ge == GE_TRIPPED;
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

    /** Capture early records here. Rust signals the worker for any later reply. */
    static synchronized void sessionStarted(int kind, ThemeChannels channels) {
        cleanSetupEnd = false;
        try {
            rotatedForUpcoming = false;
            if (session < 9999) session++;
            previousSetupTx = sessionSetupTx;
            sessionSetupTx = -1;
            transport = clamp(kind, -1, 9);
            if (createdUp < 0 || live) sessionPower = WirelessPolicy.powerCycle();
            startUp = uptime();
            sessionChannels = channels;
            live = true;
            connectionError = false;
            sessionOut(START, channels, holdDepth, -1, -1, true);
        } catch (Throwable t) {
            // diagnostics only
        } finally {
            DanpungClimate.panelChanged();
        }
    }

    /** Runs on the panel worker. A notification carries no reusable permission
     * and always samples the current channel object, including on reconnect. */
    static synchronized void recheck() {
        try {
            if (live) sessionOut(RECHECK, sessionChannels, holdDepth, -1, -1, true);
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
            return sessionOut(END, channels, depthAtEnd, ownerDisconnect, switchChanged, wasLive);
        } catch (Throwable t) {
            return false;
        } finally {
            live = false;
            sessionChannels = null;
            createdUp = -1;
            rotatedForUpcoming = false;
            DanpungClimate.panelChanged();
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
        DanpungClimate.panelChanged();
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
        int[] io = {transport, ow, sw, wasLive ? 1 : 0, guardTripped ? 1 : 0, guardStrikes};
        int decision = (int) WirelessPolicy.evaluate(48, dur, sy, guardThemed, io, 0, 0);
        if (decision < 0) return GE_UNKNOWN_INPUT;
        guardStrikes = decision >>> 8;
        int event = decision & 255;
        if (event == GE_TRIPPED) guardTripped = true;
        return event;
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
            info = layoutRecord(new File(dir, REC_INFO), 18, 14);
            setup = layoutRecord(new File(dir, REC_SETUP), 14, 5);
            int[] streams = layoutRecord(new File(dir, REC_STREAMS), 10, 1);
            if (streams != null && streams.length == 1) streams1 = streams;
            else streams2 = streams;
        }
        int flags = (wasLive ? 1 : 0) | (depthShown == 1 ? 2 : 0) | (ow == 1 ? 4 : 0) | (connectionError ? 8 : 0);
        int result = (int) WirelessPolicy.evaluate(49, flags, transport, sy, setup, 0, 0);
        int guardThemed = result < 0 ? -1 : result & 1;
        int ge = GE_NONE;
        boolean trippedNow = false;
        if (ev == END) {
            // Only an attributed owner disconnect after a confirmed S2 SETUP
            // and UI sync can retire a short startup at service destruction.
            cleanSetupEnd = result >= 0 && (result & 2) != 0;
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
        enqueue(new String[] { key, value });
    }

    /** two strings: a property; three: a row of the connection record, its folder and its name */
    private static void enqueue(String[] entry) {
        synchronized (QUEUE) {
            if (writer == null || !writer.isAlive()) {
                writer = new Thread("danpung-cpprops") {
                    @Override
                    public void run() {
                        while (true) {
                            try {
                                String[] next = QUEUE.take();
                                try {
                                    if (next.length == 3) writeStarts(next[0], new File(next[1]));
                                    else write(next[0], next[1]);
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
        DanpungClimate.setProp(key, value);
    }

    /** host tests: forget everything */
    static synchronized void reset() {
        cleanSetupEnd = false;
        dir = null;
        sessionChannels = null;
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
        forgetStarts();
    }

    private static void forgetStarts() {
        startRow = null;
        startRows = 0;
        startSeen = -1;
        startBoot = startBuild = -2;
        startWritten = false;
        SENT.set(null);
    }

    /** Theme worker: collect one row for each time the phone was offered or a wireless session started. */
    static synchronized void startsTick() {
        try {
            if (dir == null) return;
            if (startBoot == -2) {
                // at the start of this service: an update installed later must not name a version that is not running
                startBoot = bootCode(head(DanpungClimate.activeBootId));
                File control = DanpungClimate.activeControl;
                startBuild = control == null ? -1 : buildCode(head(new File(control, "d.build")));
            }
            long now = clock();
            int[] sent = SENT.getAndSet(null);
            if (sent != null) {
                if (startRow != null && startRow[23] < 0 && !startWritten) {
                    // the phone came again before any session: one row counts them
                    sent[7] = clamp(startRow[7] + 1L, 0, 99);
                    sent[1] = startRow[1];
                } else {
                    if (startRow != null && startRow[23] >= 0) writeStart();
                    openStart(sent, now);
                }
                startRow = sent;
            }
            if (startUp >= 0 && startUp != startSeen) {
                startSeen = startUp;
                if (transport == 1) {
                    if (startRow == null || startRow[6] > startUp) {
                        int[] row = DanpungTheme.startNow();
                        openStart(row, now);
                        startRow = row;
                    }
                    startRow[23] = startUp;
                }
            }
            if (startRow == null) return;
            if (startRow[23] >= 0) {
                // two seconds let the SETUP record appear
                if (live && now - startRow[23] < 2000) return;
                writeStart();
                startRow = null;
            } else if (!startWritten && now - startSince >= 12000) {
                writeStart();
                startWritten = true;
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    private static void openStart(int[] row, long now) {
        if (startRows < 9999) startRows++;
        row[1] = startRows;
        startSince = now;
        startWritten = false;
    }

    private static void writeStart() {
        int[] row = startRow;
        long wall = System.currentTimeMillis();
        row[2] = startBoot;
        row[3] = clamp(wall / 60000L, -1, MAX);
        row[4] = startBuild;
        row[5] = attachUp;
        row[18] = DanpungClimate.guardCount(wall);
        row[20] = row[21] = row[22] = -1;
        gateAnswer(row);
        int[] setup = row[23] < 0 ? null : layoutRecord(new File(dir, REC_SETUP), 14, 5);
        row[24] = setup == null ? -1 : setup[1] * 100 + setup[2];
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < row.length; i++) {
            if (i > 0) text.append(' ');
            text.append(clamp(row[i], -1, MAX));
        }
        enqueue(new String[] { text.toString(), dir.getPath(), REC_STARTS });
    }

    /**
     * The iAP2 process's own note (DanpungThemeGate): the first answer after this phone arrived. An older one is not ours,
     * and without the arrival nobody can tell.
     */
    private static void gateAnswer(int[] row) {
        int arrival = row[6];
        if (arrival < 0) return;
        String raw = DanpungClimate.prop("sys.danpung.themegate");
        if (raw == null || raw.length() > 91) return;
        int[] io = new int[raw.length()];
        for (int i = 0; i < io.length; i++) io[i] = raw.charAt(i);
        if (WirelessPolicy.evaluate(46, arrival, 0, 0, io, 0, 0) == 1) System.arraycopy(io, 0, row, 20, 3);
    }

    /** the first line of a small file, "" when unreadable */
    private static String head(File file) {
        if (file == null) return "";
        try {
            FileInputStream in = new FileInputStream(file);
            try {
                byte[] b = new byte[64];
                int n = in.read(b), end = 0;
                while (end < n && b[end] != '\n') end++;
                return new String(b, 0, end, "US-ASCII");
            } finally {
                in.close();
            }
        } catch (Exception unreadable) {
            return "";
        }
    }

    static int bootCode(String id) {
        return id.matches("[0-9a-f]{4}.*") ? Integer.parseInt(id.substring(0, 4), 16) : -1;
    }

    /** The first line of d.build as one number: major x 10000 + minor x 1000 + patch x 100 + r. */
    static int buildCode(String id) {
        if (!id.matches("danpung-[0-9]{1,2}[.][0-9]{1,2}[.][0-9]{1,2}-r[0-9]{1,2}([+].*)?")) return -1;
        String[] n = id.substring(8).split("[.+]|-r");
        return Integer.parseInt(n[0]) * 10000 + Integer.parseInt(n[1]) * 1000 + Integer.parseInt(n[2]) * 100
                + Integer.parseInt(n[3]);
    }

    /** on the writer thread only */
    static boolean writeStarts(String row, File folder) throws Exception {
        Sink s = sink;
        if (s != null) s.prop(REC_STARTS, row);
        File file = new File(folder, REC_STARTS);
        if (!regularOrAbsentTarget(file)) return false;
        byte[] old = null;
        try {
            old = StartSession.readBounded(file, STARTS_BYTES);
        } catch (Exception unreadable) {
            // start anew
        }
        String text = startsText(old == null ? "" : new String(old, "US-ASCII"), row);
        return DanpungTheme.publish(folder, REC_STARTS, text.getBytes("US-ASCII"));
    }

    /** the 25 numbers of one complete line, null for anything else */
    private static String[] startFields(String line) {
        String[] part = line.split(" ", -1);
        if (part.length != STARTS_FIELDS || !"1".equals(part[0])) return null;
        for (String v : part) if (!v.matches("-1|0|[1-9][0-9]{0,7}")) return null;
        return part;
    }

    /** The last rows and the new one. The second write of a row replaces the first. */
    static String startsText(String old, String row) {
        java.util.ArrayList<String> rows = new java.util.ArrayList<String>();
        for (String line : old.split("\n")) if (startFields(line) != null) rows.add(line);
        int last = rows.size() - 1;
        String[] made = startFields(row), before = last < 0 ? null : startFields(rows.get(last));
        if (made != null && before != null && before[1].equals(made[1]) && before[2].equals(made[2])
                && before[5].equals(made[5])) rows.remove(last);
        rows.add(row);
        while (true) {
            StringBuilder out = new StringBuilder();
            for (String line : rows) out.append(line).append('\n');
            if (rows.size() == 1 || rows.size() <= STARTS_ROWS && out.length() <= STARTS_BYTES) return out.toString();
            rows.remove(0);
        }
    }
}
