package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import kr.danpung.usbexisting.WirelessPolicy;

import java.io.File;
import java.util.HashSet;

/**
 * One instance per projection process. Titles are compared in memory only.
 * Touch entry points (cpTouch/cpTouchPad/aaTouch) only store the volatile touchAt and never take the CP/AA monitor,
 * so they cannot contend with the OEM touch dispatch thread. The post-mortem ring is serialized under the monitor
 * into a pending slot and written by the single daemon thread "Danpung-MediaRing" outside every monitor.
 */
public final class DanpungMediaPopup implements Runnable {
    private static final DanpungMediaPopup CP = new DanpungMediaPopup(2);
    private static final DanpungMediaPopup AA = new DanpungMediaPopup(1);
    /** Runnable identity of the ring writer thread; never records media state. */
    private static final DanpungMediaPopup WRITER = new DanpungMediaPopup(0);
    private static final int SNAPSHOT = 20, KEY = 21, LENGTH = 22, CLOCK = 23, REWIND = 24,
            CLASSIFY = 25, DECIDE = 26, DELIVERED = 27;
    private static final int BLANK = 16, SAME = 32, MANUAL = 64, ACTIVE = 128, AUTO = 256;
    private static final int HOOK_DECIDE = 1, HOOK_KEY = 2, HOOK_INGRESS = 3, HOOK_GATE = 4;
    private static final int RING_SLOTS = 16;
    private static final String OPTION = "persist.danpung.media.autopopup";
    private static final String RING_FILE = "danpung-media.ring";
    private static final String RING_TMP = ".danpung-media.ring.tmp";
    private static final String RING_PREV = "danpung-media.ring.prev";
    private static final String WRITER_NAME = "Danpung-MediaRing";
    /** Leaf lock: pending ring slots and writer start/wake only; never held across I/O or while taking CP/AA. */
    private static final Object RING_SLOT = new Object();
    /** Serializes ring file I/O (writer thread vs. flushPersistForTest); never taken under CP/AA. */
    private static final Object RING_IO = new Object();
    private static Thread ringWriter; // guarded by RING_SLOT
    /** Package data root; only host file tests override it. */
    static String dataRoot = "/data/data/";

    private final int defaultSrc;
    // JNI record. Only the 12-word I/O header is visible to the hooks.
    private final int[] mediaState = new int[56];
    private final String[] ring = new String[RING_SLOTS];
    private int ringHead, ringCount, lastLogGen = -1;
    /** Written under the monitor; read lock-free so callbacks enter maybeReplay() only when a replay is due. */
    private volatile int ringUnreplayed;
    /** Volatile slot {dataRoot, src, payload} published under the monitor; get-and-clear under RING_SLOT. */
    private volatile String[] pendingRing;
    /** dataRoot#src keys whose pre-existing ring was already rotated to .prev in this process (RING_IO only). */
    private final HashSet<String> rotatedRoots = new HashSet<String>();
    private int keyCount, titleCount, phoneTitleCount, direction;
    private String title, lastNonEmptyTitle, player;
    private volatile long touchAt;
    private boolean playing, paused;

    DanpungMediaPopup() {
        this(2);
    }

    private DanpungMediaPopup(int defaultSrc) {
        this.defaultSrc = defaultSrc;
        clear();
    }

    synchronized void clear() {
        title = lastNonEmptyTitle = player = null;
        touchAt = -1;
        keyCount = titleCount = phoneTitleCount = direction = 0;
        playing = paused = false;
        java.util.Arrays.fill(mediaState, 0);
    }

    synchronized void clearRingForTest() {
        for (int i = 0; i < RING_SLOTS; i++) ring[i] = null;
        ringHead = ringCount = ringUnreplayed = 0;
        lastLogGen = -1;
    }

    private int step(int event, int flags, long now, long value) {
        long touch = touchAt;
        mediaState[0] = (int)(touch >>> 32);
        mediaState[1] = (int)touch;
        int status = (int) WirelessPolicy.evaluate(event, flags | bit(playing) | (paused ? 2 : 0)
                | (title != null ? 4 : 0), 0, 0, mediaState, now, value);
        if (status < 0) clear();
        return status;
    }

    synchronized void key(boolean prev, long now) {
        if (step(KEY, prev ? 8 : 0, now, 0) < 0) return;
        direction = prev ? 2 : 1;
        if (keyCount < 999999) keyCount++;
    }

    void touch(long now) { touchAt = now; }

    synchronized void length(long millis, long now) { step(LENGTH, 0, now, millis); }

    synchronized void clock(long millis, boolean running, long now) {
        if (step(CLOCK, running ? 8 : 0, now, millis) >= 0) playing = running;
    }

    private boolean isSameTitle(String next) {
        return next.equals(title) || (title != null && title.length() == 0 && next.equals(lastNonEmptyTitle));
    }

    private int flags(String next, boolean confirmed, boolean active) {
        int text = next == null || next.length() == 0 ? BLANK : isSameTitle(next) ? SAME : 0;
        return text | (confirmed ? MANUAL : 0) | (active ? ACTIVE : 0);
    }

    private int onTitle(int op, String next, int flags, long length, long now) {
        int result = step(op, flags, now, length);
        if (result < 0) return 0;
        if ((flags & BLANK) == 0) title = lastNonEmptyTitle = next;
        else if (title != null) title = "";
        return result;
    }

    synchronized int change(String next, long newLength, boolean confirmed, boolean active, long now) {
        return onTitle(CLASSIFY, next, flags(next, confirmed, active), newLength, now);
    }

    static boolean enabled(int kind, boolean auto) {
        return WirelessPolicy.decide(97, kind, bit(auto), 0, 0, 0, 0) == 1;
    }

    private static boolean option(String name) {
        try { return SystemProperties.getInt(name, 0) == 1; }
        catch (RuntimeException unavailable) { return false; }
    }

    private static int bit(boolean yes) { return yes ? 1 : 0; }

    private static int clampInt(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    private static long clampLong(long value, long min, long max) {
        return value < min ? min : (value > max ? max : value);
    }

    private String formatV3(int src, int hook, boolean changed, boolean active, int state,
                            int kind, int ruleCode, int reason, boolean input, boolean auto,
                            int tlen, long posMs, long durMs, long remMs, long rstMs,
                            long keyMs, long touchMs) {
        return "media v=3 src=" + clampInt(src, 1, 2)
                + " hook=" + clampInt(hook, 1, 4)
                + " changed=" + bit(changed)
                + " active=" + bit(active)
                + " state=" + clampInt(state, -1, 4)
                + " kind=" + clampInt(kind, 0, 4)
                + " rule=" + clampInt(ruleCode, 0, 15)
                + " why=" + clampInt(reason, 0, 24)
                + " input=" + bit(input)
                + " auto=" + bit(auto)
                + " tlen=" + clampInt(tlen, 0, 512)
                + " pos_ms=" + clampLong(posMs, -1L, 86400000L)
                + " dur_ms=" + clampLong(durMs, -1L, 86400000L)
                + " rem_ms=" + clampLong(remMs, -999999L, 86400000L)
                + " rst_ms=" + clampLong(rstMs, -1L, 999999L)
                + " key_ms=" + clampLong(keyMs, -1L, 99999L)
                + " touch_ms=" + clampLong(touchMs, -1L, 99999L)
                + " keys=" + clampInt(keyCount, 0, 999999)
                + " titles=" + clampInt(titleCount, 0, 999999)
                + " dir=" + clampInt(direction, 0, 2);
    }

    private void replayIfTurnedOnLocked(boolean logOn) {
        if (!logOn) return;
        int gen = DanpungLog.generation();
        if (gen == lastLogGen) return;
        lastLogGen = gen;
        if (ringUnreplayed <= 0 || ringCount <= 0) {
            ringUnreplayed = 0;
            return;
        }
        int n = Math.min(ringUnreplayed, ringCount);
        int start = (ringHead + ringCount - n) % RING_SLOTS;
        ringUnreplayed = 0;
        for (int i = 0; i < n; i++) {
            String row = ring[(start + i) % RING_SLOTS];
            if (row != null) Log.i("DanpungMedia", row);
        }
    }

    /** Lock-free gate: true only when unreplayed ring rows exist and logging is on. */
    private boolean replayDue() {
        return ringUnreplayed > 0 && DanpungLog.on();
    }

    /** Entered only after replayDue(); touch entry points never call it. */
    private void maybeReplay() {
        try {
            synchronized (this) {
                replayIfTurnedOnLocked(true);
            }
        } catch (RuntimeException unavailable) { /* Diagnostics never affect playback. */ }
    }

    private void recordRingLocked(int src, String v3Line, boolean logOn) {
        if (ringCount < RING_SLOTS) {
            ring[(ringHead + ringCount) % RING_SLOTS] = v3Line;
            ringCount++;
        } else {
            ring[ringHead] = v3Line;
            ringHead = (ringHead + 1) % RING_SLOTS;
        }
        if (!logOn && ringUnreplayed < RING_SLOTS) {
            ringUnreplayed++;
        }
        publishRingLocked(src);
    }

    private static String packageFor(int src) {
        return src == 1 ? "com.google.android.projection.sink" : "com.daudio.app.dipo";
    }

    /**
     * Under the monitor only serializes the ring and hands it to the writer thread; no file I/O, no sync().
     * A newer snapshot for the same instance replaces an untaken one (the ring is cumulative).
     */
    private void publishRingLocked(int src) {
        StringBuilder sb = new StringBuilder(ringCount * 192);
        for (int i = 0; i < ringCount; i++) {
            String row = ring[(ringHead + i) % RING_SLOTS];
            if (row != null) sb.append(row).append('\n');
        }
        String[] job = new String[] {dataRoot, Integer.toString(src), sb.toString()};
        synchronized (RING_SLOT) {
            pendingRing = job;
            if (ringWriter == null) {
                try {
                    Thread t = new Thread(WRITER, WRITER_NAME);
                    t.setDaemon(true);
                    t.start();
                    ringWriter = t;
                } catch (Throwable notStarted) { /* retried on the next publish; flush hook still drains */ }
            }
            RING_SLOT.notifyAll();
        }
    }

    /** Body of the "Danpung-MediaRing" daemon thread (WRITER instance only). */
    @Override
    public void run() {
        if (this != WRITER) return;
        for (;;) {
            try {
                synchronized (RING_SLOT) {
                    while (CP.pendingRing == null && AA.pendingRing == null) {
                        RING_SLOT.wait();
                    }
                }
                drainRings();
            } catch (Throwable keepAlive) { /* Diagnostics never kill the projection process. */ }
        }
    }

    private static void drainRings() {
        synchronized (RING_IO) {
            CP.writePendingRing();
            AA.writePendingRing();
        }
    }

    /** Host-test hook: synchronously writes any pending ring snapshot (and waits for an in-flight write). */
    static void flushPersistForTest() {
        drainRings();
    }

    private void writePendingRing() {
        String[] job;
        synchronized (RING_SLOT) {
            job = pendingRing;
            pendingRing = null;
        }
        if (job != null) writeRing(job[0], job[1], job[2]);
    }

    /** Writer thread (or test flush) only, under RING_IO and outside every CP/AA monitor. */
    private void writeRing(String root, String src, String payload) {
        try {
            File dir = DanpungLog.privateFolder(root + packageFor("1".equals(src) ? 1 : 2));
            if (dir == null) return;
            String key = root + "#" + src;
            boolean rotate = !rotatedRoots.contains(key);
            if (DanpungLog.snapshot(dir, RING_FILE, RING_TMP, rotate ? RING_PREV : null, payload, false)
                    && rotate) rotatedRoots.add(key);
        } catch (Throwable unavailable) { /* Background diagnostics only. */ }
    }

    private void trace(int src, int raw, int hook, boolean changed, boolean active, int state, int evidence,
                       long keyMs, long touchMs, long posMs, long durMs, long remMs, long rstMs,
                       int tlen, int kind, int ruleCode, int reason, boolean input, boolean auto,
                       boolean recordTransition) {
        try {
            boolean logOn = DanpungLog.on();
            replayIfTurnedOnLocked(logOn);
            String v3 = formatV3(src, hook, changed, active, state, kind, ruleCode, reason,
                    input, auto, tlen, posMs, durMs, remMs, rstMs, keyMs, touchMs);
            if (recordTransition) {
                recordRingLocked(src, v3, logOn);
            }
            if (!logOn) return;
            Log.i("DanpungMedia", "media v=2 src=" + clampInt(src, 1, 2)
                    + " raw_src=" + clampInt(raw, -1, 2)
                    + " changed=" + bit(changed)
                    + " active=" + bit(active)
                    + " state=" + clampInt(state, -1, 4)
                    + " has_pos=" + (evidence & 1)
                    + " dur_ok=" + (evidence >> 1)
                    + " key_ms=" + clampLong(keyMs, -1L, 99999L)
                    + " kind=" + clampInt(kind, 0, 4)
                    + " why=" + clampInt(reason, 0, 18)
                    + " input=" + bit(input)
                    + " auto=" + bit(auto)
                    + " keys=" + clampInt(keyCount, 0, 999999)
                    + " titles=" + clampInt(titleCount, 0, 999999)
                    + " dir=" + clampInt(direction, 0, 2)
                    + " phone_titles=" + clampInt(phoneTitleCount, 0, 999999));
            Log.i("DanpungMedia", v3);
        } catch (RuntimeException unavailable) { /* Diagnostics never affect cluster output. */ }
    }

    private void report(int src, int raw, int hook, String text, boolean changed, boolean active,
                        int state, int kind, int rule, int why, boolean input, boolean auto) {
        int[] m = mediaState;
        trace(src, raw, hook, changed, active, state, m[2], hook == HOOK_KEY ? 0L : m[3], m[4],
                m[5], m[6], m[7], m[8], text == null ? 0 : text.length(), kind, rule, why, input, auto,
                hook == HOOK_DECIDE && (changed || kind != 0));
    }

    private synchronized boolean decide(int src, int raw, String next, long length, boolean manual,
                                        boolean active, int state, long now) {
        boolean auto = option(OPTION);
        int flags = flags(next, manual, active) | (auto ? AUTO : 0);
        int action = onTitle(DECIDE, next, flags, length, now);
        boolean input = (action & 256) != 0;
        // Check the OEM focus owner only when requested by the native gate.
        if ((action & 512) != 0 && !(option("persist.danpung.nav.focus") && DanpungStandard.mediaFocus(src, now)))
            input = step(DELIVERED, 0, now, 0) == 1;
        report(src, raw, HOOK_DECIDE, next, (flags & (BLANK | SAME)) == 0, active, state,
                action & 255, mediaState[9], mediaState[10], input, auto);
        return input;
    }

    private synchronized void observeKey(int src, boolean prev) {
        key(prev, SystemClock.elapsedRealtime());
        report(src, src, HOOK_KEY, title, false, true, -1, 0, 0, 10, false, option(OPTION));
    }

    synchronized boolean positionRewind(long millis, long now) {
        return step(REWIND, 0, now, millis) == 1;
    }

    public static void cpReset() { CP.clear(); }

    /** Called for each stock title entry, before power, source, display and cluster gates. */
    public static void cpIngress(int raw) {
        synchronized (CP) {
            long now = SystemClock.elapsedRealtime();
            if (raw == 2 && CP.phoneTitleCount < 999999) CP.phoneTitleCount++;
            if (CP.titleCount < 999999) CP.titleCount++;
            CP.step(SNAPSHOT, 0, now, 0);
            CP.report(2, raw >= 0 && raw <= 2 ? raw : -1, HOOK_INGRESS, CP.title, false, false,
                    -1, 0, 0, raw == 2 ? 11 : 12, false, option(OPTION));
        }
    }

    public static void cpPhysicalKey(boolean prev) { CP.observeKey(2, prev); }

    /** OEM touch thread: one volatile store, no monitor, no replay (the next media callback replays). */
    public static void cpTouch(boolean press) {
        if (!press) CP.touch(SystemClock.elapsedRealtime());
    }

    /** OEM touch-pad thread: one volatile store, no monitor, no replay. */
    public static void cpTouchPad(int state) {
        if (state == 0) CP.touch(SystemClock.elapsedRealtime());
    }

    public static void cpGate(int reason) {
        synchronized (CP) {
            long now = SystemClock.elapsedRealtime();
            CP.step(SNAPSHOT, 0, now, 0);
            CP.report(2, -1, HOOK_GATE, CP.title, false, false, -1, 0, 0, reason, false, option(OPTION));
        }
    }

    public static void cpDuration(int millis) {
        CP.length(millis, SystemClock.elapsedRealtime());
        if (CP.replayDue()) CP.maybeReplay();
    }

    public static void cpPosition(int millis) {
        synchronized (CP) { CP.clock(millis, CP.playing, SystemClock.elapsedRealtime()); }
        if (CP.replayDue()) CP.maybeReplay();
    }

    /** A PREV must have moved the current playback clock back to the start. */
    public static boolean cpPositionRewind(int millis) {
        boolean fired;
        synchronized (CP) {
            fired = CP.positionRewind(millis, SystemClock.elapsedRealtime());
        }
        if (CP.replayDue()) CP.maybeReplay();
        return fired;
    }

    public static void cpPlaying(int state) {
        synchronized (CP) {
            CP.clock(-1, state == 1, SystemClock.elapsedRealtime());
            CP.paused = state == 2;
        }
        if (CP.replayDue()) CP.maybeReplay();
    }

    public static boolean cpTitle(String title, int source, boolean confirmed, boolean active, int state) {
        if (source != 2) return false; // cpIngress logged this cached replay or invalid source.
        synchronized (CP) {
            long now = SystemClock.elapsedRealtime();
            if (state >= 0) {
                if (CP.playing != (state == 1)) CP.clock(-1, state == 1, now);
                CP.paused = state == 2;
            }
            return CP.decide(2, source, title, -1, confirmed, active, state >= 0 && state <= 4 ? state : -1, now);
        }
    }

    public static void aaReset() { AA.clear(); }

    public static void aaKey(int keyCode, boolean down, int result) {
        if (result == 0 && down && (keyCode == 87 || keyCode == 88))
            AA.observeKey(1, keyCode == 88);
    }

    /** InputSource.sendTouchEvent thread: one volatile store on UP/POINTER_UP, no monitor, no replay. */
    public static void aaTouch(int actionMasked) {
        if (actionMasked == 1 || actionMasked == 6) AA.touch(SystemClock.elapsedRealtime());
    }

    public static void aaPosition(int seconds) {
        synchronized (AA) { AA.clock(seconds * 1000L, AA.playing, SystemClock.elapsedRealtime()); }
        if (AA.replayDue()) AA.maybeReplay();
    }

    void source(String next) {
        if (next == null || next.length() == 0) return;
        if (player != null && !player.equals(next)) clear();
        player = next;
    }

    public static void aaStatus(int state, String source, int seconds) {
        synchronized (AA) {
            AA.source(source);
            AA.clock(seconds * 1000L, state == 2, SystemClock.elapsedRealtime());
            AA.paused = state == 3;
        }
        if (AA.replayDue()) AA.maybeReplay();
    }

    public static boolean aaTitle(String title, int seconds, boolean manual, boolean active) {
        synchronized (AA) {
            if (AA.titleCount < 999999) AA.titleCount++;
            int state = AA.playing ? 2 : (AA.paused ? 3 : 0);
            return AA.decide(1, 1, title, seconds * 1000L, manual, active, state, SystemClock.elapsedRealtime());
        }
    }
}
