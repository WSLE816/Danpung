// SPDX-License-Identifier: GPL-3.0-or-later

// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import kr.danpung.dnative.NativeFiles;
import kr.danpung.usbexisting.WirelessPolicy;

import android.os.SystemClock;
import android.util.Log;

import java.io.File;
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
    // Header + pending, received, optional snapshot and two outgoing rows.
    private static final int[] starts = new int[6 + 5 * STARTS_FIELDS];
    private static int startBoot = -2, startBuild = -2;

    static volatile long holdDepth;
    // layout/session.rs owns the row. Only the monitor, Android callbacks,
    // bounded record buffers and transport objects stay on this side.
    private static final int[] session = new int[48];
    private static final int LIVE=0, KIND=1, NUMBER=2, STARTED=3, CREATED=4, BLOCKED=9, STRIKES=10,
            TOTAL=11, PREVIOUS_TX=13, SETUP_TX=14, ATTACHED=15, THEME=16, WHY=17, CHANGED=18,
            READY=19, CHANGES=20, RX=21, TX=22, LAST=23, ROW=32;

    private static boolean event(int action, int value, int extra, long x, long y) {
        return WirelessPolicy.evaluate(774, action, value, extra, session, x, y) == 1;
    }

    static synchronized boolean cleanSetupEnded() { return event(12, 0, 0, 0, 0); }

    /** Health guard evaluation on cpsess ev=3 (-1 on ev=1..2 or a power interruption). */
    static final int GE_NONE = -1, GE_STRIKE = 0, GE_NOT_THEMED = 1, GE_DURATION = 2,
        GE_OWNER_DISC = 3, GE_PP_SWITCH = 4, GE_TRIPPED = 5, GE_HEALTHY_RESET = 6,
        GE_UNKNOWN_INPUT = 7, GE_ALREADY_GUARDED = 8;
    private static ThemeChannels sessionChannels;
    /** the events of a cpsess and a cplayout line */
    static final int START = 1, RECHECK = 2, END = 3, PRE_SETUP = 4;
    /** the event of a cpreq line that no session event wrote: the theme worker's pass found the record changed */
    static final int PASS = 0;
    /** the events of a cptheme line */
    static final int ATTACH = 1, STATE = 2, WAKE = 3;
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
    private static String frameSummary;

    static synchronized boolean wirelessSession() { return event(13, 0, 0, 0, 0); }

    private CpLayoutDiag() {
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
        return WirelessPolicy.bounded(clock(), 0, MAX);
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
            byte[] b=NativeFiles.prefix(file,201);
            int n=b.length;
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

    /** v2 records belong to libDCarPlay. Only migrate a verified old archive
     * on the same filesystem. A failed rename leaves both copies in place. */
    private static void rotateLegacySessionRecords() {
        try {
            if (dir==null || firstLineRecord(new File(dir,REC_INFO),14,1)==null) return;
            File setup=new File(dir,REC_SETUP);
            if (!regularOrAbsentTarget(setup) || WirelessPolicy.evaluate(882,
                    new File("/system/lib/libDCarPlay.so").isFile()?1:0,setup.exists()?1:0,
                    0,layoutRecord(setup,14,5),0,0)!=1) return;
            for (String name: LEGACY_SESSION_RECORDS) {
                File src=new File(dir,name), dst=new File(dir,name+".prev");
                if (src.isFile() && regularOrAbsentTarget(src) && regularOrAbsentTarget(dst)) src.renameTo(dst);
            }
        } catch (Throwable ignored) { }
    }

    static synchronized void prepareNextSession() {
        if (event(2, 0, 0, 0, 0)) rotateLegacySessionRecords();
    }

    /** Preserves prior session diagnostic files on disk for post-disconnect USB exports; next session rotates to .prev. */
    static synchronized void forget() { event(3, 0, 0, 0, 0); }

    static boolean wanted() {
        int fixed = testWanted;
        if (fixed >= 0) return fixed == 1;
        try {
            return WirelessPolicy.decide(884,DanpungTheme.enabled()?1:0,
                    "1".equals(DanpungClimate.prop(DanpungClimate.PROP_ON))?1:0,
                    new File(DanpungClimate.FLAG).isFile()?1:0)==1;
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
        try {
            dir = files;
            sessionChannels = null;
            holdDepth = 0;
            VsChannel.keys = new VsChannel.KeyReads();
            event(1, alreadyGuarded ? 1 : 0, 0, clock(), 0);
            rotateLegacySessionRecords();
            if (dir != null) new File(dir, REC_REQUEST).delete();
            forgetStarts();
            themeOut(ATTACH, 0);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void markGuardTripped() {
        event(11, 1, 0, 0, 0);
        DanpungClimate.panelChanged();
    }

    static synchronized int currentGuardStrikes() { return session[STRIKES]; }

    /** Called by the theme worker only for an explicit request from the manager. */
    static synchronized boolean retryGuardWhenIdle(String request, int depth, int holds,
                                                   boolean bootstrap, boolean enabled) {
        int[] text = new int[request.length()];
        for (int i = 0; i < text.length; i++) text[i] = request.charAt(i);
        int flags = WirelessPolicy.bits(session[LIVE] == 1, bootstrap, enabled, session[BLOCKED] == 1,
                "1".equals(DanpungClimate.prop(DanpungTheme.PROP_GUARD)),
                "busy".equals(DanpungClimate.prop(DanpungTheme.PROP_RETRY)));
        if (WirelessPolicy.evaluate(742, depth, holds, flags, text, clock(), session[CREATED]) != 1) return false;
        DanpungClimate.setProp(DanpungTheme.PROP_GUARD, "0");
        if (!"0".equals(DanpungClimate.prop(DanpungTheme.PROP_GUARD))) return false;
        if (!event(11, 0, 0, 0, 0)) return false;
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
            return dir != null && WirelessPolicy.evaluate(775, minTx, maxTx, 0,
                    record(new File(dir, REC_SETUP), 14, 2), 0, 0) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Records one settled pre-SETUP themed bootstrap failure (0x4301 sent without reaching SETUP/started). */
    static synchronized boolean recordPreSessionFailure(ThemeChannels channels, long startMs, long endMs) {
        try {
            return sessionOut(PRE_SETUP, channels, startMs, 0, 0, endMs);
        } catch (Throwable t) {
            return false;
        }
    }

    /** The theme worker's state or its reason changed (DanpungTheme.Worker.state; the numbers are DanpungTheme.WHY_*). */
    static synchronized void theme(int state, int why) {
        if (event(14, state, why, clock(), 0)) themeOut(STATE, 0);
    }

    static synchronized void themeWake(int wk) {
        if (WirelessPolicy.decide(886,wk)==1) themeOut(WAKE,wk);
    }

    private static void themeOut(int ev, int wk) {
        try {
            publish(PROP_THEME, report(776, next(), ev, wk, session[ATTACHED], session[THEME],
                    session[WHY], ev == WAKE ? uptime() : session[CHANGED], session[READY], session[CHANGES]),
                    ev != WAKE, false);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void sessionCreated() {
        prepareNextSession();
        event(4, 0, 0, clock(), 0);
    }

    static synchronized void clearSessionCreated() { event(5, 0, 0, 0, 0); }

    static synchronized void sessionStarted(int kind, ThemeChannels channels) {
        try {
            if (!event(6, kind, 0, clock(), 0)) return;
            sessionChannels = channels;
            sessionOut(START, channels, holdDepth, -1, -1, clock());
        } catch (Throwable t) {
            // diagnostics only
        } finally {
            DanpungClimate.panelChanged();
        }
    }

    static synchronized void recheck() {
        try {
            if (session[LIVE] == 1) sessionOut(RECHECK, sessionChannels, holdDepth, -1, -1, clock());
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static synchronized void sessionEnded(int kind, ThemeChannels channels) {
        sessionEnded(kind, channels, holdDepth, -1, -1);
    }

    static synchronized boolean sessionEnded(int kind, ThemeChannels channels, long depthAtEnd, int ownerDisconnect, int switchChanged) {
        try {
            return event(7, kind, 0, 0, 0) && sessionOut(END, channels, depthAtEnd, ownerDisconnect, switchChanged, clock());
        } catch (Throwable t) {
            return false;
        } finally {
            event(8, 0, 0, 0, 0);
            sessionChannels = null;
            DanpungClimate.panelChanged();
        }
    }

    static synchronized void noteConnectionError() {
        event(9, 0, 0, 0, 0);
        DanpungClimate.panelChanged();
    }

    private static void endExtra() {
        int ce = event(10, 0, 0, 0, 0) ? 1 : 0;
        line(WirelessPolicy.line(41,next(),session[NUMBER],session[TOTAL],ce));
    }

    // Only the returned String escapes the monitor, even on a synchronous
    // diagnostic callback. No Android or channel objects enter this buffer.
    private static final int[] REPORT = new int[193];
    private static final char[] TEXT = new char[768];

    private static synchronized String report(int op, int a, int b, int c, int... input) {
        if (input.length > REPORT.length) return "";
        System.arraycopy(input, 0, REPORT, 0, input.length);
        java.util.Arrays.fill(REPORT, input.length, REPORT.length, 0);
        int n = (int) WirelessPolicy.evaluate(op, a, b, c, REPORT, 0, 0);
        if (n <= 0 || n > TEXT.length) return "";
        if (op == 75 && REPORT[0] >= 0) session[SETUP_TX] = REPORT[0];
        if (op == 77) dispSeq = REPORT[0];
        return packed(REPORT,1,n);
    }

    private static synchronized String packed(int[] io, int offset, int n) {
        for (int i = 0; i < n; ++i)
            TEXT[i] = (char) ((io[offset + (i >>> 2)] >>> ((i & 3) << 3)) & 255);
        return new String(TEXT, 0, n);
    }

    private static void publish(String key, String result, boolean props, boolean first) {
        int boundary = result.indexOf('\n');
        if (boundary < 0) return;
        String value = result.substring(0, boundary);
        if (props) prop(key, value);
        if (first) prop(key + "0", value);
        line(result.substring(boundary + 1));
    }

    private static void display(int stage, int ev, int[] row) {
        if (row == null) return;
        row[0] = ev;
        emitCpDisp(stage, row);
    }

    private static boolean sessionOut(int event, ThemeChannels channels, long at, int owner, int changed, long now) {
        boolean props = wanted(), logging = lines(), pre = event == PRE_SETUP;
        int ev = pre ? END : event;
        int plan = WirelessPolicy.decide(883,ev,props?1:0,logging?1:0);
        if (plan<0) return false;
        int[] info = null, setup = null, streams = null;
        if (!pre && (plan&1)!=0 && dir!=null) {
            info = layoutRecord(new File(dir, REC_INFO), 18, 14);
            setup = layoutRecord(new File(dir, REC_SETUP), 14, 5);
            streams = layoutRecord(new File(dir, REC_STREAMS), 10, 1);
        }
        int[] io=java.util.Arrays.copyOf(session,241);
        ThemeChannels.Count alt = channels==null ? null : channels.cluster.count;
        ThemeChannels.Count sync = channels==null ? null : channels.sync.count;
        if ((plan&2)!=0) {
            io[48]=WirelessPolicy.bits(has(DanpungTheme.IDENTITY),has(DanpungClimate.READY),
                    has(DanpungTheme.READY),has(DanpungTheme.REPLY),alt!=null,sync!=null);
            if (alt!=null) {
                long bytes=alt.bytes;
                io[49]=alt.accepted; io[51]=(int)(bytes>>32); io[52]=(int)bytes;
            }
            if (sync!=null) {
                long bytes=sync.bytes;
                io[50]=sync.accepted; io[53]=(int)(bytes>>32); io[54]=(int)bytes;
                io[55]=sync.key; io[56]=sync.resets; io[58]=sync.messages;
            }
            VsChannel.KeyReads keys=VsChannel.keys;
            synchronized (keys) { io[59]=keys.counts[0]; io[60]=keys.counts[1]; }
        } else if (sync!=null) io[48]=32;
        if (sync!=null) io[57]=sync.ready;
        io[61]=owner; io[62]=changed;
        if (setup!=null) {
            io[63]=setup.length;
            System.arraycopy(setup,0,io,64,setup.length);
        }
        int result=(int)WirelessPolicy.evaluate(777,event,WirelessPolicy.bits(props,logging),seq,io,at,now);
        if (result<0) return false;
        System.arraycopy(io,0,session,0,session.length);
        boolean trippedNow=(result&1)!=0, first=(result&2)!=0;
        if (!pre && dir!=null) {
            display(2, ev, firstLineRecord(new File(dir, REC_ADMIT), 11, 1));
            display(3, ev, firstLineRecord(new File(dir, REC_DIPLAY), 10, 1));
        }
        int n=result>>>2;
        if (n==0 || n>768) return trippedNow;
        seq=io[48];
        publish(PROP_SESSION,packed(io,49,n),props,first);
        if ((plan&4)!=0) endExtra();
        if (!pre) layout(ev,info,setup,streams,props,first);
        requestOut(ev,dir==null?null:record(new File(dir,REC_REQUEST),4),props,first);
        return trippedNow;
    }

    private static void layout(int ev,int[] info,int[] setup,int[] streams,boolean props,boolean first) {
        int[] input = new int[46];
        input[0] = session[PREVIOUS_TX];
        int pos = 4, index = 1;
        for (int[] row : new int[][] {info, setup, streams}) {
            if (row != null) {
                input[index] = row.length;
                System.arraycopy(row, 0, input, pos, row.length);
                pos += row.length;
            }
            index++;
        }
        publish(PROP_LAYOUT, report(75, next(), ev, session[NUMBER], input), props, first);
    }

    private static boolean request(int[] req, int write) {
        if (req != null) System.arraycopy(req, 0, session, ROW, req.length);
        return event(18, req == null ? 0 : 1, write, 0, 0);
    }

    private static void requestOut(int ev, int[] req, boolean props, boolean first) {
        boolean frame = request(req, 1);
        publish(PROP_REQUEST, report(79, next(), ev, session[NUMBER], req == null ? 0 : 1,
                session[RX], session[TX], session[LAST]), props, first);
        if (frame && frameSummary != null) line("cpframe v=1 tx=" + session[TX] + frameSummary);
    }

    static synchronized void frame(int[] f, int identity) {
        String summary = report(78, identity, StartSession.DEFAULT_PORT, 1, f);
        if (summary.length() == 0 || summary.equals(frameSummary)) return;
        frameSummary = summary;
        int[] fields = java.util.Arrays.copyOf(f, 10);
        fields[9] = identity;
        line("cpframe v=1 tx=0" + summary);
        emitCpDisp(1, fields);
    }

    static synchronized void clearFrame() { frameSummary = null; }

    static synchronized void requestSeen() {
        try {
            if (dir == null) return;
            int[] req = record(new File(dir, REC_REQUEST), 4);
            if (req == null) return;
            if (!request(req, 0)) return;
            boolean props = wanted();
            if (!props && !lines()) return;
            requestOut(PASS, req, props, false);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    private static int next() {
        return seq = WirelessPolicy.nextSequence(seq, MAX);
    }

    private static synchronized void emitCpDisp(int stage, int... fields) {
        try {
            String text = report(77, stage, dispSeq, fields.length, fields);
            if (text.length() == 0) return;
            Sink s = dispSink;
            if (s != null) s.line(text);
            Log.i("DanpungTheme", text);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static void cpDispStage4(int lane, int op, int iids, int ok, int miss, int bytes) {
        emitCpDisp(4, lane, op, iids, ok, miss, bytes);
    }

    static void cpDispStage5(int ev, int ssn, int rx, int tx, int pref) {
        emitCpDisp(5, ev, ssn, rx, tx, pref);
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

    private static void prop(String key, String value) {
        try {
            if (value == null || value.length() > PROP_MAX) return;
            Sink s = sink;
            if (s != null && !testAsync) {
                s.prop(key, value);
                return;
            }
            enqueue(new String[]{key,value});
        } catch (Throwable t) {
            // a write that cannot be queued changes nothing else
        }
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
        event(0, 0, 0, -1, 0);
        dir = null;
        sessionChannels = null;
        holdDepth = 0;
        VsChannel.keys = new VsChannel.KeyReads();
        seq = dispSeq = 0;
        frameSummary = null;
        forgetStarts();
    }

    private static void forgetStarts() {
        java.util.Arrays.fill(starts, 0);
        starts[1] = -1;
        startBoot = startBuild = -2;
        SENT.set(null);
    }

    static synchronized void startsTick() {
        try {
            if (dir == null) return;
            if (startBoot == -2) {
                startBoot = bootCode(head(DanpungClimate.activeBootId));
                File control = DanpungClimate.activeControl;
                startBuild = control == null ? -1 : buildCode(head(new File(control, "d.build")));
            }
            long now = clock();
            int[] sent = SENT.getAndSet(null);
            int flags = (sent != null ? 1 : 0) | (session[LIVE] << 1);
            if (sent != null) System.arraycopy(sent, 0, starts, 31, STARTS_FIELDS);
            int action = (int) WirelessPolicy.evaluate(500, session[STARTED], session[KIND], flags, starts, now, 0);
            if (action == 4) {
                int[] context = DanpungTheme.startNow();
                if (context == null) return;
                System.arraycopy(context, 0, starts, 56, STARTS_FIELDS);
                action = (int) WirelessPolicy.evaluate(500, session[STARTED], session[KIND], flags | 4, starts, now, 0);
            }
            if (action < 0 || action > 3) return;
            if ((action & 1) != 0) writeStart(81);
            if ((action & 2) != 0) writeStart(106);
        } catch (Throwable ignored) { }
    }

    private static void writeStart(int offset) {
        int[] row = new int[29];
        System.arraycopy(starts, offset, row, 0, STARTS_FIELDS);
        long wall = System.currentTimeMillis();
        gateAnswer(row);
        int[] setup = row[23] < 0 ? null : layoutRecord(new File(dir, REC_SETUP), 14, 5);
        row[25] = DanpungClimate.guardCount(wall);
        row[26] = WirelessPolicy.bounded(wall / 60000L, -1, MAX);
        row[27] = setup == null ? -1 : setup[1];
        row[28] = setup == null ? -1 : setup[2];
        String text = report(502, startBoot, startBuild, session[ATTACHED], row);
        if (!text.isEmpty()) enqueue(new String[] {text, dir.getPath(), REC_STARTS});
    }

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
            byte[] b=NativeFiles.prefix(file,64);
            int end=0;
            while(end<b.length && b[end]!='\n')end++;
            return new String(b,0,end,"US-ASCII");
        } catch (Exception unreadable) {
            return "";
        }
    }

    private static int code(int op, String value) {
        java.nio.ByteBuffer reply = WirelessPolicy.fields(op, 0, 0, 0, value);
        return reply == null ? -1 : reply.getInt();
    }

    static int bootCode(String id) { return code(501, id); }
    static int buildCode(String id) { return code(502, id); }

    static boolean writeStarts(String row, File folder) throws Exception {
        File file = new File(folder, REC_STARTS);
        if (!regularOrAbsentTarget(file)) return false;
        byte[] old = null;
        try { old = StartSession.readBounded(file, STARTS_BYTES); }
        catch (Exception unreadable) { }
        String text = startsText(old == null ? "" : new String(old, "US-ASCII"), row);
        if (text == null || !DanpungTheme.publish(folder, REC_STARTS, text.getBytes("US-ASCII"))) return false;
        Sink s = sink;
        if (s != null) s.prop(REC_STARTS, row);
        return true;
    }

    static String startsText(String old, String row) {
        java.nio.ByteBuffer result = WirelessPolicy.fields(500, 0, 0, 0, old, row);
        return result == null ? null : new String(result.array(), java.nio.charset.Charset.forName("US-ASCII"));
    }
}
