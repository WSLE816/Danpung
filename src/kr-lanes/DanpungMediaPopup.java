package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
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
    private static final int KEY = 1, AUTO = 2, MID_TRACK = 3, UNKNOWN_TIMING = 4;
    private static final int KEY_MS = 5000, END_MS = 1500;
    static final long TOUCH_MS = 3500L, REWIND_CHAIN_MS = 2000L, END_EARLY_MS = 4000L,
            END_LATCH_MS = 6000L, PENDING_DUR_MS = 10000L;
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
    private final long[] keys = new long[8];
    private final boolean[] previous = new boolean[8];
    private final String[] ring = new String[RING_SLOTS];
    private int ringHead, ringCount, lastLogGen = -1;
    /** Written under the monitor; read lock-free so callbacks enter maybeReplay() only when a replay is due. */
    private volatile int ringUnreplayed;
    /** Volatile slot {dataRoot, src, payload} published under the monitor; get-and-clear under RING_SLOT. */
    private volatile String[] pendingRing;
    /** dataRoot#src keys whose pre-existing ring was already rotated to .prev in this process (RING_IO only). */
    private final HashSet<String> rotatedRoots = new HashSet<String>();
    private int head, count, keyCount, titleCount, phoneTitleCount, direction, why, rule;
    private String title, lastNonEmptyTitle, deferredKeyTitle, player;
    private long duration, pendingDuration, pendingAt, position, stamp, endResetAt;
    private long preResetPlayed, preResetAt, rewindKeyAt;
    /** Last screen/pad release, stored lock-free by the touch entry points. */
    private volatile long touchAt;
    /** touchAt value already consumed or expired under the monitor (monitor-only). */
    private long touchUsed;
    private boolean playing, paused, hasPosition, rewound;

    DanpungMediaPopup() {
        this(2);
    }

    private DanpungMediaPopup(int defaultSrc) {
        this.defaultSrc = defaultSrc;
        clear();
    }

    synchronized void clear() {
        title = lastNonEmptyTitle = deferredKeyTitle = player = null;
        duration = pendingDuration = pendingAt = endResetAt = -1;
        preResetPlayed = preResetAt = rewindKeyAt = -1;
        touchAt = -1;
        touchUsed = -1;
        position = stamp = 0;
        head = count = keyCount = titleCount = phoneTitleCount = direction = why = rule = 0;
        hasPosition = playing = paused = rewound = false;
    }

    synchronized void clearRingForTest() {
        for (int i = 0; i < RING_SLOTS; i++) ring[i] = null;
        ringHead = ringCount = ringUnreplayed = 0;
        lastLogGen = -1;
    }

    private void pop() {
        head = (head + 1) % keys.length;
        count--;
        rewound = false;
    }

    private boolean rewindChainFresh(long now) {
        return rewindKeyAt >= 0 && now >= rewindKeyAt && now - rewindKeyAt <= REWIND_CHAIN_MS;
    }

    /** The unconsumed touch stamp, or -1. Reads touchAt once; a concurrent newer touch stays unconsumed. */
    private long liveTouch() {
        long t = touchAt;
        return t >= 0 && t != touchUsed ? t : -1L;
    }

    private void consumeTouch(long t) {
        if (t >= 0) touchUsed = t;
    }

    private boolean touchFresh(long now) {
        long t = liveTouch();
        return t >= 0 && now >= t && now - t <= TOUCH_MS;
    }

    private boolean expire(long now) {
        boolean expired = false;
        while (count > 0 && (keys[head] > now || now - keys[head] > KEY_MS)) {
            pop();
            expired = true;
        }
        if (rewindKeyAt >= 0 && (now < rewindKeyAt || now - rewindKeyAt > REWIND_CHAIN_MS)) {
            rewindKeyAt = -1;
        }
        long t = liveTouch();
        // A touch stamped just after this caller read the clock is not stale; only a window-old one expires.
        if (t >= 0 && (now - t > TOUCH_MS || t - now > TOUCH_MS)) {
            consumeTouch(t);
        }
        if (count == 0 && !rewindChainFresh(now) && !touchFresh(now)) {
            deferredKeyTitle = null;
        }
        return expired;
    }

    synchronized void key(boolean prev, long now) {
        expire(now);
        if (count == keys.length) pop();
        int slot = (head + count) % keys.length;
        keys[slot] = now;
        previous[slot] = prev;
        direction = prev ? 2 : 1;
        count++;
        deferredKeyTitle = null;
        if (keyCount < 999999) keyCount++;
    }

    /** Lock-free: only publishes the volatile stamp (touch entry points never take the CP/AA monitor). */
    void touch(long now) {
        touchAt = now;
    }

    synchronized void length(long millis, long now) {
        if (millis <= 0) return;
        if (duration <= 0) {
            duration = millis;
            pendingDuration = -1;
            pendingAt = -1;
        } else {
            // Even an equal duration can be the first field of a new song.
            pendingDuration = millis;
            pendingAt = now;
        }
    }

    private static long endThreshold(long dur) {
        return dur > END_EARLY_MS ? dur - END_EARLY_MS : Math.max(1L, dur - END_MS);
    }

    private long predicted(long now) {
        return position + (playing && now >= stamp ? now - stamp : 0);
    }

    private boolean preResetFresh(long now) {
        return preResetAt >= 0 && now >= preResetAt && now - preResetAt <= END_LATCH_MS;
    }

    private boolean endResetFresh(long now) {
        return endResetAt >= 0 && now >= endResetAt && now - endResetAt <= END_LATCH_MS;
    }

    synchronized void clock(long millis, boolean running, long now) {
        if (preResetAt >= 0 && (now < preResetAt || now - preResetAt > END_LATCH_MS)) {
            preResetAt = -1;
            preResetPlayed = -1;
        }
        if (endResetAt >= 0 && (now < endResetAt || now - endResetAt > END_LATCH_MS)) {
            endResetAt = -1;
        }
        if (title != null && hasPosition && playing) {
            long old = predicted(now);
            boolean restarted = millis >= 0 && millis <= 2000 && old - millis > END_MS;
            if (count > 0 && previous[head] && restarted) rewound = true;
            if (restarted) {
                if (preResetAt < 0 || old > preResetPlayed) {
                    preResetPlayed = old;
                }
                preResetAt = now;
            } else if (millis > END_LATCH_MS && (duration <= 0 || millis < endThreshold(duration))) {
                preResetAt = -1;
                preResetPlayed = -1;
            }
            if (duration > 0) {
                if (old >= endThreshold(duration) && (restarted || !running)) {
                    endResetAt = now;
                } else if (millis > END_LATCH_MS && millis < endThreshold(duration)) {
                    endResetAt = -1;
                }
            }
        }
        if (millis >= 0) { position = millis; hasPosition = true; }
        else if (hasPosition) position = predicted(now);
        stamp = now;
        playing = running;
    }

    private boolean isSameTitle(String next) {
        return next.equals(title) || (title != null && title.length() == 0 && next.equals(lastNonEmptyTitle));
    }

    private int naturalEndRule(long now) {
        if (endResetFresh(now)) return 6;
        if (preResetFresh(now) && duration > 0 && preResetPlayed >= endThreshold(duration)) return 7;
        if (playing && hasPosition && duration > 0 && predicted(now) >= endThreshold(duration)) return 8;
        return 0;
    }

    synchronized int change(String next, long newLength, boolean confirmed, boolean active, long now) {
        boolean expired = expire(now);
        why = 0;
        rule = 0;
        if (next == null || next.length() == 0) {
            // Preserve prior track baseline, unexpired manual-skip keys, and bounded end-of-track
            // timing across transient empty titles so auto-advance is not misclassified as UNKNOWN_TIMING.
            if (title != null && title.length() > 0) lastNonEmptyTitle = title;
            if (title != null) title = "";
            rewound = false;
            why = 1;
            return 0;
        }
        if (isSameTitle(next)) {
            title = next;
            lastNonEmptyTitle = next;
            if (newLength > 0) {
                duration = newLength;
                pendingDuration = -1;
                pendingAt = -1;
            } else if (duration <= 0 && pendingDuration > 0 && pendingAt >= 0
                    && now >= pendingAt && now - pendingAt <= PENDING_DUR_MS) {
                duration = pendingDuration;
                pendingDuration = -1;
                pendingAt = -1;
            }
            if (active) {
                if (deferredKeyTitle != null && next.equals(deferredKeyTitle)
                        && (count > 0 || rewindChainFresh(now) || touchFresh(now))) {
                    if (count > 0) pop();
                    rewindKeyAt = -1;
                    consumeTouch(liveTouch());
                    deferredKeyTitle = null;
                    rule = 2;
                    return KEY;
                }
                if (count > 0 && previous[head] && (confirmed || rewound)) {
                    pop();
                    deferredKeyTitle = null;
                    rule = 3;
                    return KEY;
                }
            }
            why = 3;
            return 0;
        }
        boolean transition = title != null;
        int endRule = transition ? naturalEndRule(now) : 0;
        int kind = 0;
        if (!active) {
            why = transition ? 4 : 2;
            boolean manualPending = count > 0 || rewindChainFresh(now)
                    || (transition && endRule == 0 && touchFresh(now));
            deferredKeyTitle = manualPending ? next : null;
        } else if (count > 0) {
            pop();
            rewindKeyAt = -1;
            deferredKeyTitle = null;
            rule = 1;
            kind = KEY;
        } else if (!transition) {
            deferredKeyTitle = null;
            why = 2;
        } else if (confirmed) {
            rewindKeyAt = -1;
            deferredKeyTitle = null;
            rule = 4;
            kind = KEY;
        } else if (rewindChainFresh(now)) {
            rewindKeyAt = -1;
            deferredKeyTitle = null;
            rule = 5;
            kind = KEY;
        } else if (endRule != 0) {
            // Natural completion wins over an incidental screen/map touch near track end.
            deferredKeyTitle = null;
            rule = endRule;
            kind = AUTO;
        } else if (touchFresh(now)) {
            consumeTouch(liveTouch());
            deferredKeyTitle = null;
            rule = 9;
            kind = KEY;
        } else if (playing || paused) {
            deferredKeyTitle = null;
            if (!hasPosition || duration <= 0) {
                why = hasPosition ? 8 : 7;
                rule = 12;
                kind = UNKNOWN_TIMING;
            } else {
                rule = playing ? 10 : 11;
                kind = MID_TRACK;
            }
        } else {
            deferredKeyTitle = null;
            why = 5;
        }
        if (expired && why == 0 && kind != KEY) why = 6;

        boolean freshPending = pendingDuration > 0 && pendingAt >= 0
                && now >= pendingAt && now - pendingAt <= PENDING_DUR_MS;
        boolean keepEarlyNewPos = transition && preResetFresh(now) && hasPosition && position >= 0 && position <= END_LATCH_MS;
        long nextPos = keepEarlyNewPos ? predicted(now) : 0L;

        title = next;
        lastNonEmptyTitle = next;
        if (newLength > 0) {
            duration = newLength;
        } else if (transition) {
            duration = freshPending ? pendingDuration : -1;
        } else if (duration <= 0 && freshPending) {
            duration = pendingDuration;
        }
        pendingDuration = -1;
        pendingAt = -1;
        endResetAt = -1;
        preResetAt = -1;
        preResetPlayed = -1;
        if (transition) {
            position = nextPos;
            stamp = now;
            hasPosition = true;
        } else if (hasPosition) {
            position = predicted(now);
            stamp = now;
        } else {
            position = 0;
            stamp = now;
        }
        rewound = false;
        return kind;
    }

    static boolean enabled(int kind, boolean auto) {
        return kind == KEY || (auto && (kind == AUTO || kind == MID_TRACK || kind == UNKNOWN_TIMING));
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

    private long age(long now) {
        return count == 0 || now < keys[head] ? -1 : Math.min(99999L, now - keys[head]);
    }

    private long touchAge(long now) {
        long t = liveTouch();
        return t < 0 || now < t ? -1 : Math.min(99999L, now - t);
    }

    private long resetAge(long now) {
        long ts = preResetAt >= 0 ? preResetAt : endResetAt;
        return ts < 0 || now < ts ? -1 : clampLong(now - ts, 0L, 999999L);
    }

    private long snapshotPos(long now) {
        if (!hasPosition) return -1L;
        long raw = preResetFresh(now) && preResetPlayed >= 0 ? preResetPlayed : predicted(now);
        return clampLong(raw, 0L, 86400000L);
    }

    private long snapshotDur() {
        return duration > 0 ? clampLong(duration, 1L, 86400000L) : -1L;
    }

    private static long snapshotRem(long posMs, long durMs) {
        if (posMs < 0 || durMs <= 0) return -1L;
        return clampLong(durMs - posMs, -999999L, 86400000L);
    }

    private int evidence() { return bit(hasPosition) + (duration > 0 ? 2 : 0); }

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

    private static boolean safeRegularTarget(File dir, File f) throws IOException {
        if (!f.getCanonicalFile().equals(f.getAbsoluteFile())) return false;
        if (f.exists()) return f.isFile();
        String[] names = dir.list();
        if (names != null) {
            String want = f.getName();
            for (int i = 0; i < names.length; i++) {
                if (want.equals(names[i])) return false;
            }
        }
        return true;
    }

    private static boolean chmod0600(File f) {
        boolean cleared = f.setReadable(false, false) && f.setWritable(false, false) && f.setExecutable(false, false);
        boolean owner = f.setReadable(true, true) && f.setWritable(true, true);
        return File.separatorChar == '/' ? (cleared && owner) : owner;
    }

    private static boolean atomicReplace(File src, File dst) {
        if (File.separatorChar == '/') {
            return src.renameTo(dst);
        }
        try {
            Class<?> pathCls = Class.forName("java.nio.file.Path");
            Class<?> copyOptCls = Class.forName("java.nio.file.CopyOption");
            Class<?> stdOptCls = Class.forName("java.nio.file.StandardCopyOption");
            Method toPath = File.class.getMethod("toPath");
            Method valueOf = Enum.class.getMethod("valueOf", Class.class, String.class);
            Object opts = Array.newInstance(copyOptCls, 2);
            Array.set(opts, 0, valueOf.invoke(null, stdOptCls, "REPLACE_EXISTING"));
            Array.set(opts, 1, valueOf.invoke(null, stdOptCls, "ATOMIC_MOVE"));
            Method move = Class.forName("java.nio.file.Files").getMethod("move", pathCls, pathCls, opts.getClass());
            move.invoke(null, toPath.invoke(src), toPath.invoke(dst), opts);
            return true;
        } catch (Throwable fallback) {
            if (dst.exists() && !dst.delete()) return false;
            return src.renameTo(dst);
        }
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
        File tmp = null;
        boolean created = false;
        try {
            File appDir = new File(root + packageFor("1".equals(src) ? 1 : 2));
            if (!appDir.isDirectory() || !appDir.getCanonicalFile().equals(appDir.getAbsoluteFile())) return;
            File filesDir = new File(appDir, "files");
            if (!filesDir.exists()) {
                if (!filesDir.mkdir()) return;
                filesDir.setReadable(false, false);
                filesDir.setWritable(false, false);
                filesDir.setExecutable(false, false);
                filesDir.setReadable(true, true);
                filesDir.setWritable(true, true);
                filesDir.setExecutable(true, true);
            }
            if (!filesDir.isDirectory() || !filesDir.getCanonicalFile().equals(filesDir.getAbsoluteFile())) return;
            File target = new File(filesDir, RING_FILE);
            tmp = new File(filesDir, RING_TMP);
            if (!safeRegularTarget(filesDir, target) || !safeRegularTarget(filesDir, tmp)) return;
            String key = root + "#" + src;
            if (!rotatedRoots.contains(key)) {
                // First write of this process: keep the previous process's ring once as .prev.
                if (target.exists()) {
                    File prev = new File(filesDir, RING_PREV);
                    if (!safeRegularTarget(filesDir, prev) || !atomicReplace(target, prev)) return;
                }
                rotatedRoots.add(key);
            }
            if (tmp.exists() && !tmp.delete()) return;
            if (!tmp.createNewFile()) return;
            created = true;
            if (!chmod0600(tmp)) return;
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(payload.getBytes("US-ASCII"));
            } finally {
                out.close();
            }
            // No boolean negation store (xor-int) in Dalvik code: delete the leftover explicitly.
            boolean replaced = atomicReplace(tmp, target);
            created = false;
            if (!replaced) tmp.delete();
        } catch (Throwable ignored) {
            /* Diagnostics never affect cluster output or host tests without app files/. */
        } finally {
            if (created && tmp != null) {
                try { tmp.delete(); } catch (Throwable ignored) { }
            }
        }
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

    private synchronized boolean decide(int src, int raw, String next, long length, boolean manual,
                                        boolean active, int state, long now) {
        boolean changed = next != null && next.length() != 0 && !isSameTitle(next);
        boolean auto = option(OPTION);
        int flags = evidence();
        long keyMs = age(now);
        long touchMs = touchAge(now);
        long posMs = snapshotPos(now);
        long durMs = duration > 0 ? clampLong(duration, 1L, 86400000L)
                : (title == null && length > 0 ? clampLong(length, 1L, 86400000L) : -1L);
        long remMs = snapshotRem(posMs, durMs);
        long rstMs = resetAge(now);
        int tlen = next == null ? 0 : Math.min(512, next.length());
        int kind = change(next, length, manual, active, now);
        boolean input = enabled(kind, auto);
        trace(src, raw, HOOK_DECIDE, changed, active, state, flags, keyMs, touchMs,
                posMs, durMs, remMs, rstMs, tlen, kind, rule, why, input, auto, changed || kind != 0);
        return input;
    }

    private synchronized void observeKey(int src, boolean prev) {
        long now = SystemClock.elapsedRealtime();
        key(prev, now);
        long posMs = snapshotPos(now);
        long durMs = snapshotDur();
        int tlen = title == null ? 0 : Math.min(512, title.length());
        trace(src, src, HOOK_KEY, false, true, -1, evidence(), 0L, touchAge(now),
                posMs, durMs, snapshotRem(posMs, durMs), resetAge(now), tlen,
                0, 0, 10, false, option(OPTION), false);
    }

    synchronized boolean positionRewind(long millis, long now) {
        expire(now);
        clock(millis, playing, now);
        if (!playing || title == null || count != 1 || !previous[head] || !rewound)
            return false;
        pop();
        rewindKeyAt = now;
        return true;
    }

    public static void cpReset() { CP.clear(); }

    /** Called for each stock title entry, before power, source, display and cluster gates. */
    public static void cpIngress(int raw) {
        synchronized (CP) {
            long now = SystemClock.elapsedRealtime();
            if (raw == 2 && CP.phoneTitleCount < 999999) CP.phoneTitleCount++;
            if (CP.titleCount < 999999) CP.titleCount++;
            long posMs = CP.snapshotPos(now);
            long durMs = CP.snapshotDur();
            int tlen = CP.title == null ? 0 : Math.min(512, CP.title.length());
            CP.trace(2, raw >= 0 && raw <= 2 ? raw : -1, HOOK_INGRESS, false, false, -1, CP.evidence(),
                    CP.age(now), CP.touchAge(now), posMs, durMs, snapshotRem(posMs, durMs),
                    CP.resetAge(now), tlen, 0, 0, raw == 2 ? 11 : 12, false, option(OPTION), false);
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
            long posMs = CP.snapshotPos(now);
            long durMs = CP.snapshotDur();
            int tlen = CP.title == null ? 0 : Math.min(512, CP.title.length());
            CP.trace(2, -1, HOOK_GATE, false, false, -1, CP.evidence(), CP.age(now), CP.touchAge(now),
                    posMs, durMs, snapshotRem(posMs, durMs), CP.resetAge(now), tlen,
                    0, 0, reason, false, option(OPTION), false);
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
