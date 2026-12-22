package kr.danpung;

import android.content.res.Resources;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

public final class DanpungAaSide implements View.OnLayoutChangeListener, Runnable {
    static final String KEY_CLIMATE = "persist.danpung.aa.climate", KEY_DPI = "persist.danpung.aa.dpi",
            KEY_GUARD = "sys.danpung.cc.guard", KEY_VERSION = "persist.danpung.aa.version";
    // A faulty redraw loop can outlive an otherwise successful startup. No persistent setting or
    // failure count is involved. Only the GPM init hook calls begin().
    static final String PROP_PAUSE = "sys.danpung.cc.pause";
    static final long PAUSE_TTL_S = 180L;

    static synchronized boolean requestPause(long now) {
        if (now < 0) return false;
        try {
            String deadline = Long.toString(TimeUnit.MILLISECONDS.toSeconds(now) + PAUSE_TTL_S);
            SystemProperties.set(PROP_PAUSE, deadline);
            return deadline.equals(SystemProperties.get(PROP_PAUSE, ""));
        } catch (Throwable denied) { return false; }
    }

    /** Called once at initGalReceiver, before both screen negotiation and service discovery. */
    static synchronized boolean takePause(long now) {
        try {
            String raw = SystemProperties.get(PROP_PAUSE, "");
            if (raw == null || raw.length() == 0) return false;
            SystemProperties.set(PROP_PAUSE, "");
            if (SystemProperties.get(PROP_PAUSE, "").length() != 0) return false;
            long deadline = Long.parseLong(raw);
            long sec = TimeUnit.MILLISECONDS.toSeconds(now);
            return now >= 0 && raw.equals(Long.toString(deadline)) && deadline > sec && deadline <= sec + PAUSE_TTL_S;
        } catch (Throwable denied) { return false; }
    }

    static final int DPI_DEFAULT = 216, FULL_WIDE_HEIGHT = 722;
    /** stock's plain full-wide first call: width, height, density, fps, decoder depth (real > 0 accepts 12.3" 167 and 10.25" 200) */
    private static final int FULL_WIDE_W = 1920, FULL_WIDE_H = 720, FULL_WIDE_D = 240, FULL_WIDE_FPS = 60, FULL_WIDE_DEPTH = 3;
    // The OEM layout includes a 40px spacer next to the 640px widget.
    // Both USB and wireless register a 1280x720 touch surface for this codec.
    private static final int SPLIT_WIDE_W = 1240, SPLIT_VIDEO_W = 1280;
    static final String KEY_SPLIT_CC = "persist.danpung.aa.split";
    static final String KEY_SPLIT_DPI = "persist.danpung.split.dpi";
    private static final int WIDGET_W = FULL_WIDE_W - SPLIT_VIDEO_W;
    private static final int SPACER_W = SPLIT_VIDEO_W - SPLIT_WIDE_W;
    /**
     * Compact non-wide head unit (!bO(), Casper ax1_kr: 1280x720 panel @240dpi, GPM SurfaceView 1200x720 stock,
     * expanded to 1280x720 MATCH_PARENT in MainActivity.az()): stock declares (800, 465, 160, real, 30, 3).
     * With aa_climate=on it is supersampled 1.5x to 1920x1080 (wMargin=0, hMargin=0) across the full 16:9 SurfaceView.
     */
    static final int COMPACT_W = 800, COMPACT_H_STOCK = 465, COMPACT_H_FULL = 480, COMPACT_D_STOCK = 160, COMPACT_DEPTH = 3;
    static final int COMPACT_SUPER_W = 1920, COMPACT_SUPER_H = 1080, COMPACT_SUPER_REAL = 276;
    /** Logical Hero viewport kept at 768 dp-equivalent height: the declared density scales with 1080/768. */
    static final int COMPACT_LOGICAL_H = 768;
    // The "aaside" line's why: 1 the setting is off (or guarded) with stock density, 2 the session's first video
    // configuration is neither a known wide viewport nor compact 800x480, 3 custom aa_dpi without climate Hero height,
    // 4 climate is active and both Hero height (722 wide / 1080 compact) and the chosen density are declared.
    static final int WHY_SETTING = 1, WHY_SCREEN = 2, WHY_DPI_ONLY = 3, WHY_PHONE_DRAWN = 4;

    static final String SNAP_FILE = "danpung-aa.snap";
    static final String SNAP_PREV = "danpung-aa.snap.prev";
    static final String SNAP_TMP = ".danpung-aa.snap.tmp";
    static final long TOUCH_IDLE_MS = 5000L;

    private static final int DISP_LOG_CAP = 16;
    private static final int COMPACT_LOG_CAP = 16;
    private static final int TOUCH_SAMPLE_CAP = 5;
    private static final int TOUCH_SUMMARY_EVERY = 30;
    private static final int TOUCH_SUMMARY_CAP = 64;
    private static final int SNAP_BIT_SIDE = 1;
    private static final int SNAP_BIT_VCFG = 2;
    private static final int SNAP_BIT_COMPACT = 4;
    private static final int SNAP_BIT_DISP1 = 8;
    private static final int SNAP_BIT_DISP2 = 16;
    private static final int SNAP_BIT_TOUCH = 32;
    private static final DanpungAaSide LAYOUT_LISTENER = new DanpungAaSide();
    private static final DanpungAaSide SPLIT_REFIT = new DanpungAaSide();
    /** Runnable identity of the single "Danpung-AaSnap" daemon writer thread (never posted to a View). */
    private static final DanpungAaSide SNAP_WRITER = new DanpungAaSide();
    private static final String SNAP_WRITER_NAME = "Danpung-AaSnap";
    /** Leaf lock: pending snapshot slots and writer start/wake only; never held across I/O. */
    private static final Object SNAP_SLOT = new Object();
    /** Serializes snapshot file I/O and the writer-only state below; never taken by UI/touch callers. */
    private static final Object SNAP_IO = new Object();

    private static boolean armed, climate, guarded, version16;
    private static volatile boolean climatePaused;

    static boolean climatePaused() { return climatePaused; }
    /** Bind any wide override to the first stock configuration, never its fallbacks. */
    private static int wideWidth, wideReal, wideLogged;
    private static String lastWideVideo;
    private static boolean tall;
    /** compact session: supersampled 1920x1080 (aa_climate=on) or proportional DPI on 800x465 (aa_climate=off) */
    private static boolean compactSuper, compactDense;
    private static int compactDpi = COMPACT_D_STOCK;
    private static int compactRealDpi;
    private static int compactStockRealDpi;
    private static int compactFallbackReal;
    private static volatile boolean compactActive;
    private static volatile boolean splitSelected;
    private static final String VIEW_KEY = "sys.danpung.aaview";
    private static WeakReference<View> measured;
    private static WeakReference<Object> owner;
    private static String postedView = "";
    private static int actualW, actualH, selectedDpi;

    // Only call at connection, codec or layout boundaries. Do not publish
    // guessed panel dimensions when the selected surface is not visible yet.
    private static void publishViewLocked(View view, boolean clear) {
        String value = "";
        if (!clear && actualW > 0 && actualH > 0 && owner != null && owner.get() != null) {
            int width = view == null ? 0 : view.getWidth();
            int height = view == null ? 0 : view.getHeight();
            value = "v1;" + actualW + ";" + actualH + ";" + selectedDpi + ";"
                    + clampInt(width, 0, 9999) + ";" + clampInt(height, 0, 9999);
        }
        if (clear || !value.equals(postedView)) {
            try {
                SystemProperties.set(VIEW_KEY, value);
                postedView = value;
            } catch (Throwable denied) { /* diagnostics cannot interrupt negotiation */ }
        }
    }

    static synchronized void bindReceiver(Object receiver) {
        owner = receiver == null ? null : new WeakReference<Object>(receiver);
    }

    static synchronized void releaseReceiver(Object receiver) {
        if (owner == null || owner.get() != receiver) return;
        owner = null;
        actualW = actualH = selectedDpi = 0;
        publishViewLocked(null, true);
    }

    private static synchronized void watchSurface(View surface) {
        View old = measured == null ? null : measured.get();
        if (old != surface) {
            measured = surface == null ? null : new WeakReference<View>(surface);
        }
        publishViewLocked(surface, false);
    }

    private static void videoObservedLocked(int w, int h, int density) {
        actualW = clampInt(w, 0, 9999);
        actualH = clampInt(h, 0, 9999);
        selectedDpi = clampInt(density, 0, 999);
        publishViewLocked(measured == null ? null : measured.get(), false);
    }
    private static boolean splitOpted, splitLayout, splitHero;
    private static int splitDpi, splitFallbackReal;

    public static synchronized boolean splitLayoutRequested() { return splitOpted; }
    public static synchronized void selectSplitLayout(boolean split) {
        if (armed) splitLayout = split && splitOpted;
    }
    static synchronized boolean splitLayout() { return splitLayout; }
    /** initGalReceiver() asks after its first video entry: true when this split session requested 1920x1080. */
    public static synchronized boolean splitTouch() { return splitHero; }
    private static volatile WeakReference<View> splitSurface;
    private static int compactUsableW, compactUsableH;
    /** Touchscreen size registered in the SDP by compactTouchWidth/Height (the phone's touch coordinate space). */
    private static int compactRegTouchW, compactRegTouchH;
    /**
     * The GPM SurfaceView (iS) seen by fixCompactSurfaceLayout(). MainActivity.onCreate -> az() runs once before the
     * session's initGalReceiver() -> begin(), so begin() keeps it; only a widescreen call drops it.
     */
    private static volatile WeakReference<View> compactSurface;
    private static volatile int compactSurfW, compactSurfH;
    private static volatile int compactSurfOffX, compactSurfOffY;
    private static volatile int compactParentW, compactParentH;
    private static volatile int compactPanelW, compactPanelH, compactPanelDpi;
    private static int dpi = DPI_DEFAULT;
    private static int seq, dispSeq, compactSeq, touchSeq;
    private static int diagLogGen = -1;
    private static int dispLogged, compactLogged;
    private static String lastDispBody, lastDispV2Body;
    private static int touchEvents, touchSamples, touchSummaries, touchClamps, touchRailHits;
    private static int touchFlushedEvents;
    private static boolean touchFirstUpSaved;
    private static long lastTouchMs;
    private static int touchRawMinX, touchRawMaxX, touchRawMinY, touchRawMaxY;
    private static int touchOutMinX, touchOutMaxX, touchOutMinY, touchOutMaxY;

    private static String snapSide, snapVcfg, snapCompact, snapDispV1, snapDispV2, snapTouchSum;
    private static int snapTouchEvents;
    private static int snapDirtyMask;
    private static boolean snapSessionWritten;
    private static boolean snapHasNegotiatedSession;
    /** Class lock: bumped by begin() when the ended session queued a snapshot (the next write rotates it to .prev). */
    private static int snapGen;
    /**
     * Volatile slots {root, payload, gen} published under the class lock and taken (get-and-clear) under SNAP_SLOT.
     * snapPendingOld keeps the last untaken snapshot of an older generation/root so a session's final snapshot is
     * written (and then rotated to .prev) instead of being overwritten by the next session's first snapshot.
     */
    private static volatile String[] snapPending, snapPendingOld;
    private static Thread snapThread; // guarded by SNAP_SLOT
    // Writer-only state, guarded by SNAP_IO.
    private static String ioRoot, ioLast;
    private static boolean ioBootChecked, ioBootRotate;
    private static int ioDoneGen;

    private DanpungAaSide() {
    }

    /** Test helper: simulates a head-unit process restart while preserving on-disk danpung-aa.snap files. */
    static synchronized void simulateProcessRestartForTest() {
        flushSnapForTest();
        synchronized (SNAP_IO) {
            ioRoot = null;
            ioLast = null;
            ioBootChecked = false;
            ioBootRotate = false;
            ioDoneGen = snapGen;
        }
        cancelIdleCallback(surfaceView());
        compactSurface = null;
        splitSurface = null;
        splitSelected = false;
        compactActive = false;
        snapSide = snapVcfg = snapCompact = snapDispV1 = snapDispV2 = snapTouchSum = null;
        snapTouchEvents = 0;
        snapDirtyMask = 0;
        snapSessionWritten = false;
        snapHasNegotiatedSession = false;
        resetSessionDiagLocked();
    }

    /** Host-test hook: synchronously writes pending snapshots (and waits for an in-flight background write). */
    static void flushSnapForTest() {
        drainSnap();
    }

    /** Hook 1, first instruction of initGalReceiver(): a new session decides again. Properties are read here, once. */
    public static void begin() {
        String pendingEndTouch = null;
        String[] replay = null;
        synchronized (DanpungAaSide.class) {
            boolean logOn = DanpungLog.on();
            if (logOn) replay = takeReplayLocked();
            pendingEndTouch = flushSessionTouchEndLocked(logOn);
            if (snapSessionWritten && snapHasNegotiatedSession) {
                snapGen++;
                snapSessionWritten = false;
            }
            snapHasNegotiatedSession = false;
            snapSide = null;
            snapVcfg = null;
            snapCompact = null;
            snapTouchSum = null;
            snapTouchEvents = 0;
            snapDirtyMask &= (SNAP_BIT_DISP1 | SNAP_BIT_DISP2);

            wideWidth = wideReal = 0;
            splitSelected = false;
            splitOpted = splitLayout = splitHero = false;
            splitFallbackReal = 0;
            splitDpi = -1;
            actualW = actualH = selectedDpi = 0;
            owner = null;
            publishViewLocked(null, true);
            tall = false;
            compactSuper = false;
            compactDense = false;
            compactDpi = COMPACT_D_STOCK;
            compactRealDpi = 0;
            compactStockRealDpi = 0;
            compactFallbackReal = 0;
            compactActive = false;
            compactUsableW = 0;
            compactUsableH = 0;
            compactRegTouchW = 0;
            compactRegTouchH = 0;
            resetSessionDiagLocked();
            armed = true;
            climatePaused = false;
            try {
                version16 = "1.6".equals(SystemProperties.get(KEY_VERSION, "6.1"));
                climate = SystemProperties.getInt(KEY_CLIMATE, 0) == 1 && !version16;
                guarded = SystemProperties.getInt(KEY_GUARD, 0) == 1;
                dpi = allowed(SystemProperties.getInt(KEY_DPI, DPI_DEFAULT));
                // Pin the decision for this handshake only. Custom DPI follows the normal climate-off path.
                climatePaused = climate && !guarded && takePause(SystemClock.elapsedRealtime());
                if (climatePaused) climate = false;
                splitOpted = climate && !guarded && SystemProperties.getInt(KEY_SPLIT_CC, 0) == 1;
                String split = SystemProperties.get(KEY_SPLIT_DPI, "");
                if ("auto".equals(split)) splitDpi = 0;
                else if (split.length() != 0) splitDpi = allowed(SystemProperties.getInt(KEY_SPLIT_DPI, DPI_DEFAULT));
            } catch (Throwable unreadable) {
                version16 = false;
                climate = false;
                splitOpted = false;
                guarded = false;
                dpi = FULL_WIDE_D;
            }
        }
        cancelIdleCallback(surfaceView());
        emitLines(replay);
        if (pendingEndTouch != null) DanpungLane.note("aa", pendingEndTouch);
    }

    private static void resetSessionDiagLocked() {
        dispLogged = 0;
        compactLogged = 0;
        wideLogged = 0;
        lastWideVideo = null;
        lastDispBody = null;
        lastDispV2Body = null;
        touchEvents = 0;
        touchSamples = 0;
        touchSummaries = 0;
        touchClamps = 0;
        touchRailHits = 0;
        touchFlushedEvents = 0;
        touchFirstUpSaved = false;
        lastTouchMs = 0L;
        touchRawMinX = touchRawMaxX = touchRawMinY = touchRawMaxY = 0;
        touchOutMinX = touchOutMaxX = touchOutMinY = touchOutMaxY = 0;
    }

    private static void syncLogGenerationLocked() {
        int gen = DanpungLog.generation();
        if (gen != diagLogGen) {
            diagLogGen = gen;
            dispLogged = 0;
            compactLogged = 0;
            wideLogged = 0;
            lastWideVideo = null;
            lastDispBody = null;
            lastDispV2Body = null;
            touchSamples = 0;
            touchSummaries = 0;
        }
    }

    private static String[] takeReplayLocked() {
        syncLogGenerationLocked();
        if (snapDirtyMask == 0) return null;
        int mask = snapDirtyMask;
        snapDirtyMask = 0;
        if ((mask & SNAP_BIT_TOUCH) != 0 && snapTouchEvents > touchFlushedEvents) {
            touchFlushedEvents = snapTouchEvents;
        }
        return new String[] {
            (mask & SNAP_BIT_SIDE) != 0 ? snapSide : null,
            (mask & SNAP_BIT_DISP1) != 0 ? snapDispV1 : null,
            (mask & SNAP_BIT_DISP2) != 0 ? snapDispV2 : null,
            (mask & SNAP_BIT_VCFG) != 0 ? snapVcfg : null,
            (mask & SNAP_BIT_COMPACT) != 0 ? snapCompact : null,
            (mask & SNAP_BIT_TOUCH) != 0 ? snapTouchSum : null,
        };
    }

    private static void emitLines(String[] lines) {
        if (lines == null) return;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i] != null) DanpungLane.metric("aa", lines[i]);
        }
    }

    private static String flushSessionTouchEndLocked(boolean logOn) {
        if (!compactActive || touchEvents <= touchFlushedEvents) return null;
        touchFlushedEvents = touchEvents;
        String sum = buildIdleTouchSumLocked();
        snapTouchSum = sum;
        snapTouchEvents = touchEvents;
        persistSnapLocked();
        if (logOn) return sum;
        snapDirtyMask |= SNAP_BIT_TOUCH;
        return null;
    }

    /** Idle/session-end cumulative summary; seq= is the second token and shares the per-touch seq counter. */
    private static String buildIdleTouchSumLocked() {
        if (touchSeq >= 99999999) touchSeq = 0;
        return "aatouch v=1 seq=" + (++touchSeq)
                + " kind=sum count=" + clampInt(touchEvents, 0, 99999999)
                + " min_x=" + clampInt(touchOutMinX, -9999, 9999)
                + " max_x=" + clampInt(touchOutMaxX, -9999, 9999)
                + " min_y=" + clampInt(touchOutMinY, -9999, 9999)
                + " max_y=" + clampInt(touchOutMaxY, -9999, 9999)
                + " rail_hits=" + clampInt(touchRailHits, 0, 99999999);
    }

    @Override
    public void run() {
        if (this == SNAP_WRITER) {
            snapWriterLoop();
            return;
        }
        if (this == SPLIT_REFIT) {
            WeakReference<View> ref = splitSurface;
            View target = ref == null ? null : ref.get();
            if (target != null) {
                try { fitWideSurface(target); } catch (RuntimeException ignored) { /* activity changed */ }
            }
            return;
        }
        flushIdleTouchIfDue();
    }

    /** Flushes cumulative touch summary when >= 5s idle has elapsed since the last compact touch. */
    static void flushIdleTouchIfDue() {
        try {
            String[] replay = null;
            String summary = null;
            long rescheduleDelay = 0L;
            synchronized (DanpungAaSide.class) {
                boolean logOn = DanpungLog.on();
                if (logOn) replay = takeReplayLocked();
                long now = SystemClock.elapsedRealtime();
                if (compactActive && touchEvents > touchFlushedEvents && lastTouchMs > 0) {
                    if (now < lastTouchMs || now - lastTouchMs >= TOUCH_IDLE_MS) {
                        touchFlushedEvents = touchEvents;
                        String sum = buildIdleTouchSumLocked();
                        snapTouchSum = sum;
                        snapTouchEvents = touchEvents;
                        persistSnapLocked();
                        if (logOn) summary = sum;
                        else snapDirtyMask |= SNAP_BIT_TOUCH;
                    } else {
                        rescheduleDelay = TOUCH_IDLE_MS - (now - lastTouchMs);
                    }
                }
            }
            if (rescheduleDelay > 0L) {
                scheduleIdleCallback(surfaceView(), rescheduleDelay);
            }
            emitLines(replay);
            if (summary != null) DanpungLane.note("aa", summary);
        } catch (Throwable diagnosticsOnly) { /* never into UI loop */ }
    }

    private static void scheduleIdleCallback(View sv, long delayMs) {
        if (sv == null) return;
        long d = delayMs > 0L ? delayMs : TOUCH_IDLE_MS;
        try {
            cancelIdleCallback(sv);
            Method post;
            try {
                post = View.class.getMethod("postDelayed", Runnable.class, Long.TYPE);
            } catch (NoSuchMethodException hostStub) {
                post = sv.getClass().getMethod("postDelayed", Runnable.class, Long.TYPE);
                post.setAccessible(true);
            }
            post.invoke(sv, LAYOUT_LISTENER, Long.valueOf(d));
        } catch (Throwable ignored) { /* host stub View has no postDelayed */ }
    }

    private static void cancelIdleCallback(View sv) {
        if (sv == null) return;
        try {
            Method rem;
            try {
                rem = View.class.getMethod("removeCallbacks", Runnable.class);
            } catch (NoSuchMethodException hostStub) {
                rem = sv.getClass().getMethod("removeCallbacks", Runnable.class);
                rem.setAccessible(true);
            }
            rem.invoke(sv, LAYOUT_LISTENER);
        } catch (Throwable ignored) { }
    }

    private static void clearCompactSurface() {
        cancelIdleCallback(surfaceView());
        compactSurface = null;
        compactSurfW = 0;
        compactSurfH = 0;
        compactSurfOffX = 0;
        compactSurfOffY = 0;
        compactParentW = 0;
        compactParentH = 0;
        synchronized (DanpungAaSide.class) {
            snapDispV1 = null;
            snapDispV2 = null;
            snapDirtyMask &= ~(SNAP_BIT_DISP1 | SNAP_BIT_DISP2);
        }
    }

    static int allowed(int value) {
        return value == 240 || value == 216 || value == 200 || value == 180 || value == 160 ? value : DPI_DEFAULT;
    }

    static int compactScaledDpi(int wideDpi) {
        return Math.max(120, Math.round(wideDpi * 160f / 240f));
    }

    /**
     * Density declared on the 1920x1080 compact Hero so the phone keeps the 768 dp-equivalent logical Hero height
     * chosen by aa_dpi: 240->338, 216->304, 200->281, 180->253, 160->225.
     */
    static int compactHeroDpi(int dpi) {
        return Math.round(dpi * (float) COMPACT_SUPER_H / (float) COMPACT_LOGICAL_H);
    }

    private static boolean widePrimary(int w, int h, int d, int real, int fps, int depth) {
        return h == FULL_WIDE_H && d == FULL_WIDE_D && fps == FULL_WIDE_FPS && depth == FULL_WIDE_DEPTH
                && (w == FULL_WIDE_W && real > 0 || w == SPLIT_WIDE_W && (real == 167 || real == 200));
    }

    private static boolean compactScreen(int w, int h, int d, int real, int fps, int depth) {
        return w == COMPACT_W && (h == COMPACT_H_STOCK || h == COMPACT_H_FULL)
                && d == COMPACT_D_STOCK && real > 0 && depth == COMPACT_DEPTH;
    }

    /** Caller holds DanpungAaSide.class; returns lines to emit outside the monitor (or null). */
    private static String[] decideIfArmedLocked(int w, int h, int d, int real, int fps, int depth) {
        if (!armed) return null;
        armed = false;
        if (!guarded) {
            try { guarded = SystemProperties.getInt(KEY_GUARD, 0) == 1; } catch (Throwable unreadable) { /* keep */ }
        }
        if (widePrimary(w, h, d, real, fps, depth)) {
            wideWidth = w;
            wideReal = real;
            if (w == SPLIT_WIDE_W) {
                // Only the first known split tuple is eligible. A 1280x722
                // request would crop a 1080p frame. Supersample both axes at
                // the same ratio as Casper and leave the physical view alone.
                splitHero = splitOpted && splitLayout && climate && !guarded;
                if (splitHero) {
                    dpi = compactHeroDpi(splitDpi > 0 ? splitDpi : DPI_DEFAULT);
                    wideReal = real * 3 / 2;
                } else if (version16 || splitDpi == 0 || guarded || climatePaused) {
                    dpi = d;
                } else if (splitDpi > 0) dpi = splitDpi;
                else if (dpi == DPI_DEFAULT) dpi = d; // older settings
            }
            tall = w == FULL_WIDE_W && climate && !guarded;
            int why = tall || splitHero ? WHY_PHONE_DRAWN : dpi != d ? WHY_DPI_ONLY : WHY_SETTING;
            return prepareSideNoteLocked(why, dpi, false);
        }
        boolean compact = compactScreen(w, h, d, real, fps, depth);
        if (compact) {
            compactActive = true;
            snapHasNegotiatedSession = true;
            compactStockRealDpi = real;
            boolean climActive = climate && !guarded;
            if (climActive) {
                compactSuper = true;
                compactDense = false;
                compactDpi = compactHeroDpi(dpi);
                compactRealDpi = COMPACT_SUPER_REAL;
                compactFallbackReal = real;
                compactUsableW = COMPACT_SUPER_W;
                compactUsableH = COMPACT_SUPER_H;
                return prepareSideNoteLocked(WHY_PHONE_DRAWN, compactDpi, true);
            } else {
                compactSuper = false;
                compactFallbackReal = 0;
                compactUsableW = w;
                compactUsableH = h;
                compactDpi = version16 ? d : compactScaledDpi(dpi);
                compactRealDpi = real;
                compactDense = compactDpi != d;
                return prepareSideNoteLocked(compactDense ? WHY_DPI_ONLY : WHY_SETTING, compactDpi, true);
            }
        }
        return prepareSideNoteLocked(WHY_SCREEN, d, false);
    }

    private static int requestedWidth(int w) {
        return w == SPLIT_WIDE_W ? (splitHero ? COMPACT_SUPER_W : SPLIT_VIDEO_W) : w;
    }

    private static boolean splitBackup(int w, int h, int d, int real, int fps, int depth) {
        return splitHero && splitFallbackReal >= 0 && w == COMPACT_W && h == COMPACT_H_STOCK
                && d == COMPACT_D_STOCK && fps == FULL_WIDE_FPS && depth == FULL_WIDE_DEPTH
                && (real == 108 && wideReal == 250 || real == 129 && wideReal == 300);
    }

    /** Hook 2a. Recognize the first OEM tuple before changing its usable width. */
    public static int width(int w, int h, int d, int real, int fps, int depth) {
        String[] pending;
        int out;
        synchronized (DanpungAaSide.class) {
            pending = decideIfArmedLocked(w, h, d, real, fps, depth);
            if (w == wideWidth && widePrimary(w, h, d, real, fps, depth)) out = requestedWidth(w);
            else if (splitBackup(w, h, d, real, fps, depth)) {
                splitFallbackReal = real;
                out = SPLIT_VIDEO_W;
            }
            else out = compactSuper && compactScreen(w, h, d, real, fps, depth) ? COMPACT_SUPER_W : w;
        }
        emitLines(pending);
        return out;
    }

    /**
     * Hook 2b, head of VideoSink.nearestVideoConfiguration(IIIIII)V: the usable height to declare
     * (722 wide / 1080 compact whenever phone-drawn climate is active, else stock).
     */
    public static int height(int w, int h, int d, int real, int fps, int depth) {
        String[] pending;
        int out;
        synchronized (DanpungAaSide.class) {
            pending = decideIfArmedLocked(w, h, d, real, fps, depth);
            if (tall && w == wideWidth && widePrimary(w, h, d, real, fps, depth)) out = FULL_WIDE_HEIGHT;
            else if (splitHero && w == wideWidth && widePrimary(w, h, d, real, fps, depth)) out = COMPACT_SUPER_H;
            else if (splitBackup(w, h, d, real, fps, depth)) out = FULL_WIDE_H;
            else if (compactSuper && compactScreen(w, h, d, real, fps, depth)) out = COMPACT_SUPER_H;
            else out = h;
        }
        emitLines(pending);
        return out;
    }

    /**
     * Hook 2c, head of VideoSink.nearestVideoConfiguration(IIIIII)V: the density to declare.
     * The first call after begin() decides for the session and writes the session line; later calls only follow it.
     */
    public static int density(int w, int h, int d, int real, int fps, int depth) {
        String[] pending;
        int out;
        synchronized (DanpungAaSide.class) {
            pending = decideIfArmedLocked(w, h, d, real, fps, depth);
            if (w == wideWidth && widePrimary(w, h, d, real, fps, depth)) out = dpi;
            else if (splitBackup(w, h, d, real, fps, depth)) out = FULL_WIDE_D;
            else if ((compactSuper || compactDense) && compactScreen(w, h, d, real, fps, depth)) out = compactDpi;
            else out = d;
        }
        emitLines(pending);
        return out;
    }

    /** Hook 2d, head of VideoSink.nearestVideoConfiguration(IIIIII)V: realDensity (276 on compact 1920x1080, else stock). */
    public static int realDensity(int w, int h, int d, int real, int fps, int depth) {
        String[] pending;
        int out;
        synchronized (DanpungAaSide.class) {
            pending = decideIfArmedLocked(w, h, d, real, fps, depth);
            if (splitHero && w == wideWidth && widePrimary(w, h, d, real, fps, depth)) out = wideReal;
            else if (splitBackup(w, h, d, real, fps, depth)) out = real == 108 ? 167 : 200;
            else out = compactSuper && compactScreen(w, h, d, real, fps, depth) ? COMPACT_SUPER_REAL : real;
        }
        emitLines(pending);
        return out;
    }

    /**
     * Called once after Config 0 addSupportedConfiguration() in initGalReceiver().
     * When compact 1920x1080 supersampling was added as Config 0, returns stock realDensity (> 0) and disables compact
     * rewriting so the caller's fallback nearestVideoConfiguration(800, 465, 160, real, 30, 3) passes through untouched.
     */
    public static synchronized int consumeCompactFallbackReal() {
        int real = compactFallbackReal;
        if (real > 0) {
            compactFallbackReal = 0;
            compactSuper = false;
            compactDense = false;
        }
        return real;
    }

    public static synchronized int consumeSplitFallbackReal() {
        int real = splitFallbackReal;
        splitFallbackReal = -1;
        return Math.max(0, real);
    }

    // The same SurfaceView is reused when the widget switches between device
    // information and a separate OEM overlay. Both paths replace its parameters.
    private static void bindWideSurface(View surface) {
        WeakReference<View> old = splitSurface;
        View previous = old == null ? null : old.get();
        if (previous == surface && surface != null) {
            scheduleWideFit(surface);
            return;
        }
        splitSurface = null;
        if (previous != null) {
            previous.removeCallbacks(SPLIT_REFIT);
            previous.removeOnLayoutChangeListener(LAYOUT_LISTENER);
        }
        if (surface == null || !(surface.getParent() instanceof ViewGroup)) return;
        ViewGroup slot = (ViewGroup) surface.getParent();
        ViewGroup.LayoutParams size = slot.getLayoutParams();
        if (size == null || size.width != SPLIT_WIDE_W || !(slot.getParent() instanceof ViewGroup)) return;
        ViewGroup row = (ViewGroup) slot.getParent();
        // Verify the entire row first. Never resize a different screen or a
        // sidebar that happens to use a similar margin.
        if (row.getChildCount() != 3 || row.getChildAt(1) != slot) return;
        for (int i = 0; i <= 2; i += 2) {
            ViewGroup.LayoutParams lp = row.getChildAt(i).getLayoutParams();
            if (!(lp instanceof ViewGroup.MarginLayoutParams) || lp.width != WIDGET_W) return;
            ViewGroup.MarginLayoutParams margin = (ViewGroup.MarginLayoutParams) lp;
            if (margin.leftMargin != SPACER_W && margin.getMarginStart() != SPACER_W) return;
        }
        for (int i = 0; i <= 2; i += 2) {
            View widget = row.getChildAt(i);
            ViewGroup.MarginLayoutParams margin = (ViewGroup.MarginLayoutParams) widget.getLayoutParams();
            margin.leftMargin = 0;
            margin.setMarginStart(0);
            widget.setLayoutParams(margin);
        }
        size.width = SPLIT_VIDEO_W;
        slot.setLayoutParams(size);
        splitSurface = new WeakReference<View>(surface);
        surface.addOnLayoutChangeListener(LAYOUT_LISTENER);
        // The OEM replaces the layout parameters immediately after az().
        scheduleWideFit(surface);
    }

    // Updating LayoutParams during layout can leave the measured surface
    // at 1240 even though its requested width reads 1280. Let the UI thread
    // finish this traversal, then check the current parameters once.
    private static void scheduleWideFit(View v) {
        v.removeCallbacks(SPLIT_REFIT);
        v.post(SPLIT_REFIT);
    }

    private static void fitWideSurface(View v) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp == null || lp.width != SPLIT_WIDE_W || lp.height != FULL_WIDE_H) return;
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams margin = (ViewGroup.MarginLayoutParams) lp;
            if (margin.rightMargin == WIDGET_W + SPACER_W) margin.rightMargin = WIDGET_W;
        }
        lp.width = SPLIT_VIDEO_W;
        v.setLayoutParams(lp);
    }

    /**
     * MainActivity.az() end hook. On wide panels only the split row has a spacer.
     * On non-wide (!bO(), Casper ax1_kr 1280x720), forces SurfaceView (and any fixed-width parent container)
     * LayoutParams to MATCH_PARENT (-1, -1) so activity_main.xml's 800dp (1200px @240dpi) expands to fill
     * the full 1280x720 panel, and registers OnLayoutChangeListener to confirm laid-out size & screen offset.
     */
    public static void fixCompactSurfaceLayout(View surfaceView, boolean isWide) {
        try { watchSurface(surfaceView); } catch (RuntimeException ignore) { /* optional */ }
        if (isWide) {
            clearCompactSurface();
            try { bindWideSurface(surfaceView); } catch (RuntimeException ignored) { /* different OEM view tree */ }
            return;
        }
        splitSelected = false;
        if (splitSurface != null) bindWideSurface(null);
        if (surfaceView == null) {
            int[] missingParents = {-1, -1, -1, -1};
            noteDisp(compactPanelW, compactPanelH, compactPanelDpi, -1, -1, 0, 0, 0, 0, 0, 0,
                    -1, -1, missingParents, missingParents, false, "null");
            return;
        }
        compactActive = true;
        compactSurface = new WeakReference<View>(surfaceView);
        boolean fixed = false;
        try {
            ViewGroup.LayoutParams lp = surfaceView.getLayoutParams();
            if (lp != null) {
                if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                    surfaceView.setLayoutParams(lp);
                    fixed = true;
                }
            } else {
                surfaceView.setLayoutParams(new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                fixed = true;
            }
            ViewParent vp = surfaceView.getParent();
            if (vp instanceof ViewGroup) {
                ViewGroup parent = (ViewGroup) vp;
                ViewGroup.LayoutParams plp = parent.getLayoutParams();
                if (plp != null && plp.width > 0) {
                    plp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    parent.setLayoutParams(plp);
                    fixed = true;
                }
            }
        } catch (Throwable ignored) { /* never into UI init */ }
        try {
            surfaceView.removeOnLayoutChangeListener(LAYOUT_LISTENER);
            surfaceView.addOnLayoutChangeListener(LAYOUT_LISTENER);
        } catch (Throwable ignored) { /* never into UI init */ }
        captureGeometry(surfaceView, Math.max(0, surfaceView.getWidth()), Math.max(0, surfaceView.getHeight()),
                fixed ? "1" : "0");
    }

    @Override
    public void onLayoutChange(View v, int left, int top, int right, int bottom,
                               int oldLeft, int oldTop, int oldRight, int oldBottom) {
        try {
            if (v == null) return;
            synchronized (DanpungAaSide.class) {
                if (measured != null && measured.get() == v) publishViewLocked(v, false);
            }
            WeakReference<View> split = splitSurface;
            if (split != null && split.get() == v) {
                if (right - left == SPLIT_WIDE_W && bottom - top == FULL_WIDE_H) scheduleWideFit(v);
                return;
            }
            if (v != surfaceView()) return;
            int w = right - left;
            int h = bottom - top;
            if (w <= 0 || h <= 0) {
                w = v.getWidth();
                h = v.getHeight();
            }
            if (w <= 0 || h <= 0) return;
            captureGeometry(v, w, h, "0");
        } catch (Throwable ignored) { /* diagnostics and layout capture only */ }
    }

    private static Object invokePublicOrAccessible(Object target, String publicTypeName, String methodName)
            throws Exception {
        if (target == null) return null;
        if (publicTypeName != null) {
            try {
                Class<?> pub = Class.forName(publicTypeName);
                if (pub.isInstance(target)) {
                    return pub.getMethod(methodName).invoke(target);
                }
            } catch (ClassNotFoundException hostWithoutAndroidJar) {
                /* fall through to accessible reflection on host test double */
            }
        }
        Method m = target.getClass().getMethod(methodName);
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static void captureGeometry(View v, int svW, int svH, String fixState) {
        if (v == null) return;
        if (svW > 0 && svH > 0) {
            compactSurfW = svW;
            compactSurfH = svH;
        }
        int offX = 0, offY = 0;
        try {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            offX = loc[0];
            offY = loc[1];
        } catch (Throwable ignored) { }
        compactSurfOffX = offX;
        compactSurfOffY = offY;

        int holderW = -1, holderH = -1;
        try {
            Object holder = invokePublicOrAccessible(v, "android.view.SurfaceView", "getHolder");
            if (holder != null) {
                Object frame = invokePublicOrAccessible(holder, "android.view.SurfaceHolder", "getSurfaceFrame");
                if (frame != null) {
                    Class<?> fc = frame.getClass();
                    Field fL = fc.getField("left"), fT = fc.getField("top"),
                            fR = fc.getField("right"), fB = fc.getField("bottom");
                    fL.setAccessible(true);
                    fT.setAccessible(true);
                    fR.setAccessible(true);
                    fB.setAccessible(true);
                    holderW = Math.max(0, fR.getInt(frame) - fL.getInt(frame));
                    holderH = Math.max(0, fB.getInt(frame) - fT.getInt(frame));
                }
            }
        } catch (Throwable ignored) { }

        int parW = 0, parH = 0;
        int[] pW = {-1, -1, -1, -1};
        int[] pH = {-1, -1, -1, -1};
        try {
            ViewParent vp = v.getParent();
            for (int level = 0; level < 4 && vp instanceof ViewGroup; level++) {
                ViewGroup pv = (ViewGroup) vp;
                int w = pv.getWidth();
                int h = pv.getHeight();
                if (level == 0) {
                    parW = Math.max(0, w);
                    parH = Math.max(0, h);
                }
                ViewGroup.LayoutParams plp = pv.getLayoutParams();
                if (w <= 0 && plp != null) w = plp.width;
                if (h <= 0 && plp != null) h = plp.height;
                pW[level] = clampInt(w, -2, 9999);
                pH[level] = clampInt(h, -2, 9999);
                vp = pv.getParent();
            }
        } catch (Throwable ignored) { }
        compactParentW = parW;
        compactParentH = parH;

        int dmW = compactPanelW, dmH = compactPanelH, dmDpi = compactPanelDpi;
        try {
            Resources res = v.getResources();
            DisplayMetrics dm = res == null ? null : res.getDisplayMetrics();
            if (dm != null) {
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    dmW = dm.widthPixels;
                    dmH = dm.heightPixels;
                    compactPanelW = dmW;
                    compactPanelH = dmH;
                }
                if (dm.densityDpi > 0) {
                    dmDpi = dm.densityDpi;
                    compactPanelDpi = dmDpi;
                }
            }
        } catch (Throwable ignored) { }

        int lpW = 0, lpH = 0;
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp != null) {
                lpW = lp.width;
                lpH = lp.height;
            }
        } catch (Throwable ignored) { }
        noteDisp(dmW, dmH, dmDpi, svW, svH, offX, offY, parW, parH, lpW, lpH,
                holderW, holderH, pW, pH, false, fixState);
    }

    /** initGalReceiver(): touchscreen width matching the primary video of a compact or 1080p split session. */
    public static synchronized int compactTouchWidth(int defaultW, boolean isWide) {
        if (isWide) return splitHero ? COMPACT_SUPER_W : defaultW;
        compactActive = true;
        int rw = compactUsableW > 0 ? compactUsableW : defaultW;
        compactRegTouchW = rw;
        return rw;
    }

    /** initGalReceiver(): touchscreen height matching the primary video of a compact or 1080p split session. */
    public static synchronized int compactTouchHeight(int defaultH, boolean isWide) {
        if (isWide) return splitHero ? COMPACT_SUPER_H : defaultH;
        compactActive = true;
        int rh = compactUsableH > 0 ? compactUsableH : defaultH;
        compactRegTouchH = rh;
        return rh;
    }

    // The callback supplies the selected codec and total margins. It can
    // select a different entry from the primary one advertised at startup.
    // Only the primary's density is known here. Avoid inferring fallback DPI.
    private static String wideVideoLocked(int w, int h, int wm, int hm) {
        if (wideWidth == 0 || !DanpungLog.metrics()) return null;
        syncLogGenerationLocked();
        if (wideLogged >= DISP_LOG_CAP) return null;
        String line = "aavcfg v=1 wide=1 clim=" + (climate && !guarded ? 1 : 0)
                + " w=" + clampInt(w, 0, 9999) + " h=" + clampInt(h, 0, 9999)
                + " wm=" + clampInt(wm, 0, 9999) + " hm=" + clampInt(hm, 0, 9999)
                + " req_w=" + requestedWidth(wideWidth) + " req_h=" + (splitHero ? COMPACT_SUPER_H : tall ? FULL_WIDE_HEIGHT : FULL_WIDE_H)
                + " req_dpi=" + dpi + " req_real=" + clampInt(wideReal, 0, 999);
        if (line.equals(lastWideVideo)) return null;
        lastWideVideo = line;
        wideLogged++;
        return line;
    }

    /** Record the negotiated video dimensions. Compact panels and the wide split use them for touch scaling. */
    public static void onCompactVideoConfig(int codecW, int codecH, int wMargin, int hMargin, boolean isWide) {
        if (isWide) {
            String pendingEndTouch = null;
            String selected;
            synchronized (DanpungAaSide.class) {
                boolean logOn = DanpungLog.on();
                pendingEndTouch = flushSessionTouchEndLocked(logOn);
                compactActive = false;
                splitSelected = wideWidth == SPLIT_WIDE_W && wMargin == 0 && hMargin == 0
                        && (codecW == SPLIT_VIDEO_W && codecH == FULL_WIDE_H
                        || splitHero && codecW == COMPACT_SUPER_W && codecH == COMPACT_SUPER_H);
                int observedDpi = 0;
                if (wideWidth == FULL_WIDE_W && codecW == FULL_WIDE_W
                        || splitHero && codecW == COMPACT_SUPER_W) observedDpi = dpi;
                else if (splitSelected) observedDpi = splitHero ? FULL_WIDE_D : dpi;
                else if (codecW == COMPACT_W) observedDpi = COMPACT_D_STOCK;
                videoObservedLocked(codecW, codecH, observedDpi);
                selected = wideVideoLocked(codecW, codecH, wMargin, hMargin);
            }
            clearCompactSurface();
            if (pendingEndTouch != null) DanpungLane.note("aa", pendingEndTouch);
            if (selected != null) DanpungLane.metric("aa", selected);
            return;
        }
        int wm = wMargin > 0 ? wMargin : 0;
        int hm = hMargin > 0 ? hMargin : 0;
        String[] replay = null;
        String vcfgLine = null;
        String compactLine = null;
        synchronized (DanpungAaSide.class) {
            splitSelected = false;
            compactActive = true;
            snapHasNegotiatedSession = true;
            boolean logOn = DanpungLog.on();
            if (logOn) replay = takeReplayLocked();
            boolean climActive = climate && !guarded;
            boolean fallback800 = codecW == COMPACT_W && climActive && compactStockRealDpi > 0;
            int effDpi = fallback800 ? COMPACT_D_STOCK : compactDpi;
            int effReal = fallback800 ? compactStockRealDpi : compactRealDpi;
            videoObservedLocked(codecW, codecH, effDpi);
            String vcfg = "aavcfg v=1 wide=0 clim=" + (climActive ? 1 : 0)
                    + " w=" + clampInt(codecW, 0, 9999)
                    + " h=" + clampInt(codecH, 0, 9999)
                    + " dpi=" + clampInt(effDpi, 0, 999)
                    + " real=" + clampInt(effReal, 0, 999)
                    + " wm=" + clampInt(wm, 0, 9999)
                    + " hm=" + clampInt(hm, 0, 9999);
            snapVcfg = vcfg;
            if (!logOn) snapDirtyMask |= SNAP_BIT_VCFG;
            if (logOn || DanpungLog.metrics()) vcfgLine = vcfg;
            int uw = codecW - wm;
            int uh = codecH - hm;
            if (uw > 0 && uh > 0) {
                compactUsableW = uw;
                compactUsableH = uh;
                compactLine = prepareCompactLineLocked(uw, uh, wm, hm, effDpi, effReal, logOn);
            }
            persistSnapLocked();
        }
        emitLines(replay);
        if (vcfgLine != null) DanpungLane.metric("aa", vcfgLine);
        if (compactLine != null) DanpungLane.metric("aa", compactLine);
    }

    /**
     * Emits both "aadisp v=1" (legacy schema) and "aadisp v=2" (4-level parent ViewGroup & SurfaceHolder frame)
     * per unique layout state (session-capped), and updates danpung-aa.snap even when log=off.
     */
    private static void noteDisp(int dmW, int dmH, int dmDpi, int svW, int svH, int offX, int offY,
                                 int parW, int parH, int lpW, int lpH, int holderW, int holderH,
                                 int[] pW, int[] pH, boolean isWide, String fixState) {
        try {
            int v1SvW = svW < 0 ? 0 : svW;
            int v1SvH = svH < 0 ? 0 : svH;
            String bodyV1 = "dm=" + clampInt(dmW, 0, 9999) + "x" + clampInt(dmH, 0, 9999)
                    + "@" + clampInt(dmDpi, 0, 999)
                    + " sv=" + clampInt(v1SvW, 0, 9999) + "x" + clampInt(v1SvH, 0, 9999)
                    + "@" + clampInt(offX, -9999, 9999) + "," + clampInt(offY, -9999, 9999)
                    + " parent=" + clampInt(parW, 0, 9999) + "x" + clampInt(parH, 0, 9999)
                    + " lp=" + clampInt(lpW, -9999, 9999) + "," + clampInt(lpH, -9999, 9999)
                    + " wide=" + (isWide ? 1 : 0)
                    + " fix=" + fixState;
            String lineV2 = "aadisp v=2 wide=" + (isWide ? 1 : 0)
                    + " dm_w=" + (dmW > 0 ? clampInt(dmW, 0, 9999) : -1)
                    + " dm_h=" + (dmH > 0 ? clampInt(dmH, 0, 9999) : -1)
                    + " dm_dpi=" + (dmDpi > 0 ? clampInt(dmDpi, 0, 999) : -1)
                    + " surf_w=" + clampInt(svW, -1, 9999)
                    + " surf_h=" + clampInt(svH, -1, 9999)
                    + " loc_x=" + (svW < 0 ? -1 : clampInt(offX, -9999, 9999))
                    + " loc_y=" + (svH < 0 ? -1 : clampInt(offY, -9999, 9999))
                    + " holder_w=" + clampInt(holderW, -1, 9999)
                    + " holder_h=" + clampInt(holderH, -1, 9999)
                    + " p0_w=" + clampInt(pW[0], -2, 9999) + " p0_h=" + clampInt(pH[0], -2, 9999)
                    + " p1_w=" + clampInt(pW[1], -2, 9999) + " p1_h=" + clampInt(pH[1], -2, 9999)
                    + " p2_w=" + clampInt(pW[2], -2, 9999) + " p2_h=" + clampInt(pH[2], -2, 9999)
                    + " p3_w=" + clampInt(pW[3], -2, 9999) + " p3_h=" + clampInt(pH[3], -2, 9999);
            String[] replay = null;
            String emitV1 = null;
            String emitV2 = null;
            synchronized (DanpungAaSide.class) {
                boolean logOn = DanpungLog.on();
                if (logOn) replay = takeReplayLocked();
                syncLogGenerationLocked();
                boolean same = bodyV1.equals(lastDispBody) && lineV2.equals(lastDispV2Body);
                if (!same && dispLogged < DISP_LOG_CAP) {
                    lastDispBody = bodyV1;
                    lastDispV2Body = lineV2;
                    dispLogged++;
                    if (dispSeq >= 99999999) dispSeq = 0;
                    String lineV1 = "aadisp v=1 seq=" + (++dispSeq) + " " + bodyV1;
                    if (!isWide) {
                        snapDispV1 = lineV1;
                        snapDispV2 = lineV2;
                        persistSnapLocked();
                    }
                    if (!logOn && !isWide) snapDirtyMask |= (SNAP_BIT_DISP1 | SNAP_BIT_DISP2);
                    if (logOn || DanpungLog.metrics()) {
                        emitV1 = lineV1;
                        emitV2 = lineV2;
                    }
                }
            }
            emitLines(replay);
            if (emitV1 != null) DanpungLane.metric("aa", emitV1);
            if (emitV2 != null) DanpungLane.metric("aa", emitV2);
        } catch (Throwable diagnosticsOnly) { /* never into UI init */ }
    }

    /**
     * One "aacompact v=2" line per negotiated compact video configuration (session-capped): active video pixels,
     * margins, SDP touchscreen size, SurfaceView size, active touch denominator, declared dpi & realDensity.
     */
    private static String prepareCompactLineLocked(int uw, int uh, int wm, int hm,
                                                   int effDpi, int effReal, boolean logOn) {
        syncLogGenerationLocked();
        if (compactLogged >= COMPACT_LOG_CAP) return null;
        View sv = surfaceView();
        int liveW = sv == null ? 0 : Math.max(0, sv.getWidth());
        int liveH = sv == null ? 0 : Math.max(0, sv.getHeight());
        int surfW = liveW > 0 && liveH > 0 ? liveW : compactSurfW;
        int surfH = liveW > 0 && liveH > 0 ? liveH : compactSurfH;
        if (compactSeq >= 99999999) compactSeq = 0;
        compactLogged++;
        String line = "aacompact v=2 seq=" + (++compactSeq)
                + " vid=" + clampInt(uw, 0, 9999) + "x" + clampInt(uh, 0, 9999)
                + " margin=" + clampInt(wm, 0, 9999) + "x" + clampInt(hm, 0, 9999)
                + " reg=" + clampInt(compactRegTouchW, 0, 9999) + "x" + clampInt(compactRegTouchH, 0, 9999)
                + " surf=" + clampInt(surfW, 0, 9999) + "x" + clampInt(surfH, 0, 9999)
                + " den=" + clampInt(surfW, 0, 9999) + "x" + clampInt(surfH, 0, 9999)
                + " dpi=" + clampInt(effDpi, 0, 999)
                + " real=" + clampInt(effReal, 0, 999);
        snapCompact = line;
        if (!logOn) snapDirtyMask |= SNAP_BIT_COMPACT;
        return logOn || DanpungLog.metrics() ? line : null;
    }

    private static View surfaceView() {
        WeakReference<View> ref = compactSurface;
        return ref == null ? null : ref.get();
    }

    /** Compact-only state is separate from the wide split touch path. */
    public static boolean isCompactActive() {
        return compactActive;
    }

    public static boolean needsTouchMapping() {
        return compactActive || splitSelected;
    }

    /**
     * Non-wide (!bO()) touch coordinate scaling [0, surfaceW) x [0, surfaceH) -> [0, registeredW] x [0, registeredH].
     * Always uses the actual laid-out SurfaceView width/height (live getWidth/getHeight, else layout-confirmed cache)
     * as denominator — never falls back to DisplayMetrics (viewW, viewH), which caused right-rail unreachability when
     * the SurfaceView differed from the panel width. Returns null if no laid-out SurfaceView size is known yet.
     */
    public static MotionEvent scaleCompactMotion(MotionEvent ev, int viewW, int viewH, boolean isWide) {
        return scaleCompactMotion(ev, viewW, viewH, isWide, false);
    }

    /** Non-wide (!bO()) touch coordinate scaling with optional ACTION_UP release override matching GalReceiverService. */
    public static MotionEvent scaleCompactMotion(MotionEvent ev, int viewW, int viewH, boolean isWide, boolean shouldRelease) {
        if (isWide || ev == null) return null;
        if (splitSelected) {
            View split;
            int videoW, videoH;
            synchronized (DanpungAaSide.class) {
                split = measured == null ? null : measured.get();
                videoW = actualW;
                videoH = actualH;
            }
            int splitW = split == null ? 0 : split.getWidth(), splitH = split == null ? 0 : split.getHeight();
            if (splitW <= 0 || splitH <= 0 || videoW <= 0 || videoH <= 0) return null;
            // The phone reads a touch as a pixel of the selected video. The stock factors 0.64 and 0.667 do the same,
            // but the stock split branch knows no 1080p video and clamps every x >= 1240 to a single column.
            // A 1280x720 video on the widened surface stays 1:1, including the last 40px.
            return mapMotion(ev, shouldRelease, videoW, videoH, splitW, splitH, null);
        }
        if (!compactActive) return null;
        if (viewW > 0 && viewH > 0 && (compactPanelW <= 0 || compactPanelH <= 0)) {
            compactPanelW = viewW;
            compactPanelH = viewH;
        }
        int uw, uh;
        synchronized (DanpungAaSide.class) {
            if (compactRegTouchW > 0 && compactRegTouchH > 0) {
                uw = compactRegTouchW;
                uh = compactRegTouchH;
            } else {
                uw = compactUsableW;
                uh = compactUsableH;
            }
        }
        if (uw <= 0 || uh <= 0) return null;
        int denomW = 0, denomH = 0;
        View sv = surfaceView();
        if (sv != null) {
            int sw = sv.getWidth(), sh = sv.getHeight();
            if (sw > 0 && sh > 0) {
                denomW = sw;
                denomH = sh;
                compactSurfW = sw;
                compactSurfH = sh;
            }
        }
        if (denomW <= 0 || denomH <= 0) {
            int cw = compactSurfW, ch = compactSurfH;
            if (cw > 0 && ch > 0) {
                denomW = cw;
                denomH = ch;
            }
        }
        if (denomW <= 0 || denomH <= 0) return null;
        return mapMotion(ev, shouldRelease, uw, uh, denomW, denomH, sv);
    }

    private static MotionEvent mapMotion(MotionEvent ev, boolean shouldRelease,
            int uw, int uh, int denomW, int denomH, View sv) {
        int count = ev.getPointerCount();
        if (count <= 0) return null;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        float maxX = (float) uw;
        float maxY = (float) uh;
        float scaleX = maxX / (float) denomW;
        float scaleY = maxY / (float) denomH;
        boolean clamped = false;
        int raw0x = 0, raw0y = 0, out0x = 0, out0y = 0;
        int evRawMinX = 0, evRawMaxX = 0, evRawMinY = 0, evRawMaxY = 0;
        int evOutMinX = 0, evOutMaxX = 0, evOutMinY = 0, evOutMaxY = 0;
        int railThreshold = (uw * 7) / 8;
        boolean hitRail = false;
        for (int i = 0; i < count; i++) {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            ev.getPointerProperties(i, pp);
            props[i] = pp;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            ev.getPointerCoords(i, pc);
            float rxF = pc.x, ryF = pc.y;
            float sx = rxF * scaleX;
            float sy = ryF * scaleY;
            float cx = clampCoord(sx, maxX);
            float cy = clampCoord(sy, maxY);
            if (cx != sx || cy != sy) clamped = true;
            int rx = clampInt(Math.round(rxF), -9999, 9999);
            int ry = clampInt(Math.round(ryF), -9999, 9999);
            int ox = clampInt(Math.round(cx), 0, 9999);
            int oy = clampInt(Math.round(cy), 0, 9999);
            if (ox >= railThreshold) hitRail = true;
            pc.x = cx;
            pc.y = cy;
            if (i == 0) {
                raw0x = rx;
                raw0y = ry;
                out0x = ox;
                out0y = oy;
                evRawMinX = evRawMaxX = rx;
                evRawMinY = evRawMaxY = ry;
                evOutMinX = evOutMaxX = ox;
                evOutMinY = evOutMaxY = oy;
            } else {
                if (rx < evRawMinX) evRawMinX = rx;
                if (rx > evRawMaxX) evRawMaxX = rx;
                if (ry < evRawMinY) evRawMinY = ry;
                if (ry > evRawMaxY) evRawMaxY = ry;
                if (ox < evOutMinX) evOutMinX = ox;
                if (ox > evOutMaxX) evOutMaxX = ox;
                if (oy < evOutMinY) evOutMinY = oy;
                if (oy > evOutMaxY) evOutMaxY = oy;
            }
            coords[i] = pc;
        }
        int action = shouldRelease ? MotionEvent.ACTION_UP : ev.getAction();
        if (sv != null) recordTouchDiag(action & 0xff, raw0x, raw0y, out0x, out0y,
                evRawMinX, evRawMaxX, evRawMinY, evRawMaxY,
                evOutMinX, evOutMaxX, evOutMinY, evOutMaxY,
                denomW, denomH, clamped, hitRail, sv);
        return MotionEvent.obtain(
                ev.getDownTime(), ev.getEventTime(), action, count, props, coords,
                ev.getMetaState(), ev.getButtonState(), ev.getXPrecision(), ev.getYPrecision(),
                ev.getDeviceId(), ev.getEdgeFlags(), ev.getSource(), ev.getFlags());
    }

    /**
     * Compact touch diagnostics ("aatouch v=1"):
     * - First 5 DOWN/UP samples (zero ACTION_MOVE spam),
     * - Periodic 30-event summary (backward-compatible schema),
     * - 5s-idle and session-end cumulative summary (kind=sum count=... min_x=... max_x=... min_y=... max_y=... rail_hits=...),
     * - Updates danpung-aa.snap even when log=off (never on ACTION_MOVE frames).
     */
    private static void recordTouchDiag(int actionMasked, int rx, int ry, int ox, int oy,
                                        int evRawMinX, int evRawMaxX, int evRawMinY, int evRawMaxY,
                                        int evOutMinX, int evOutMaxX, int evOutMinY, int evOutMaxY,
                                        int denomW, int denomH, boolean clamped, boolean hitRail, View sv) {
        try {
            boolean isDownOrUp = actionMasked == MotionEvent.ACTION_DOWN || actionMasked == MotionEvent.ACTION_UP;
            boolean isPointerDownOrUp = isDownOrUp || actionMasked == 5 || actionMasked == 6;
            boolean scheduleIdle = isPointerDownOrUp || actionMasked == 3;
            String[] replay = null;
            String priorIdleSum = null;
            String sampleLine = null;
            String summaryLine = null;
            synchronized (DanpungAaSide.class) {
                snapHasNegotiatedSession = true;
                boolean logOn = DanpungLog.on();
                if (logOn) replay = takeReplayLocked();
                syncLogGenerationLocked();
                long now = SystemClock.elapsedRealtime();
                boolean idleFlushed = false;
                if (touchEvents > touchFlushedEvents && lastTouchMs > 0
                        && (now < lastTouchMs || now - lastTouchMs >= TOUCH_IDLE_MS)) {
                    touchFlushedEvents = touchEvents;
                    String idleSum = buildIdleTouchSumLocked();
                    snapTouchSum = idleSum;
                    snapTouchEvents = touchEvents;
                    idleFlushed = true;
                    if (logOn) priorIdleSum = idleSum;
                    else snapDirtyMask |= SNAP_BIT_TOUCH;
                }
                lastTouchMs = now > 0 ? now : 1L;

                if (touchEvents == 0) {
                    touchRawMinX = evRawMinX;
                    touchRawMaxX = evRawMaxX;
                    touchRawMinY = evRawMinY;
                    touchRawMaxY = evRawMaxY;
                    touchOutMinX = evOutMinX;
                    touchOutMaxX = evOutMaxX;
                    touchOutMinY = evOutMinY;
                    touchOutMaxY = evOutMaxY;
                } else {
                    if (evRawMinX < touchRawMinX) touchRawMinX = evRawMinX;
                    if (evRawMaxX > touchRawMaxX) touchRawMaxX = evRawMaxX;
                    if (evRawMinY < touchRawMinY) touchRawMinY = evRawMinY;
                    if (evRawMaxY > touchRawMaxY) touchRawMaxY = evRawMaxY;
                    if (evOutMinX < touchOutMinX) touchOutMinX = evOutMinX;
                    if (evOutMaxX > touchOutMaxX) touchOutMaxX = evOutMaxX;
                    if (evOutMinY < touchOutMinY) touchOutMinY = evOutMinY;
                    if (evOutMaxY > touchOutMaxY) touchOutMaxY = evOutMaxY;
                }
                touchEvents++;
                if (clamped) touchClamps++;
                if (hitRail && isPointerDownOrUp) touchRailHits++;

                // Never on ACTION_MOVE: only DOWN/UP/POINTER_DOWN/POINTER_UP/CANCEL may queue a snapshot write.
                boolean saveSnapNow = false;
                boolean periodic = touchEvents % TOUCH_SUMMARY_EVERY == 0;
                if (scheduleIdle) {
                    snapTouchSum = buildIdleTouchSumLocked();
                    snapTouchEvents = touchEvents;
                    if (!logOn) snapDirtyMask |= SNAP_BIT_TOUCH;
                    if (periodic) saveSnapNow = true;
                    if ((actionMasked == MotionEvent.ACTION_UP || actionMasked == 6) && !touchFirstUpSaved) {
                        touchFirstUpSaved = true;
                        saveSnapNow = true;
                    }
                    if (isDownOrUp && logOn && touchSamples < TOUCH_SAMPLE_CAP) {
                        touchSamples++;
                        if (touchSeq >= 99999999) touchSeq = 0;
                        sampleLine = "aatouch v=1 seq=" + (++touchSeq)
                                + " kind=ev act=" + actionMasked
                                + " raw=" + rx + "," + ry
                                + " out=" + ox + "," + oy
                                + " den=" + clampInt(denomW, 0, 9999) + "x" + clampInt(denomH, 0, 9999)
                                + " off=" + clampInt(compactSurfOffX, -9999, 9999) + "," + clampInt(compactSurfOffY, -9999, 9999);
                    }
                }
                if (periodic) {
                    // A MOVE-only periodic point leaves the snapshot to the 5 s idle / session-end flush.
                    if (logOn && touchSummaries < TOUCH_SUMMARY_CAP) {
                        touchSummaries++;
                        if (touchSeq >= 99999999) touchSeq = 0;
                        summaryLine = "aatouch v=1 seq=" + (++touchSeq)
                                + " kind=sum n=" + clampInt(touchEvents, 0, 99999999)
                                + " raw_min=" + touchRawMinX + "," + touchRawMinY
                                + " raw_max=" + touchRawMaxX + "," + touchRawMaxY
                                + " out_min=" + touchOutMinX + "," + touchOutMinY
                                + " out_max=" + touchOutMaxX + "," + touchOutMaxY
                                + " den=" + clampInt(denomW, 0, 9999) + "x" + clampInt(denomH, 0, 9999)
                                + " clamp=" + clampInt(touchClamps, 0, 99999999);
                    }
                }
                if (scheduleIdle && (saveSnapNow || idleFlushed)) {
                    persistSnapLocked();
                }
            }
            if (scheduleIdle) {
                scheduleIdleCallback(sv, TOUCH_IDLE_MS);
            }
            emitLines(replay);
            if (priorIdleSum != null) DanpungLane.note("aa", priorIdleSum);
            if (sampleLine != null) DanpungLane.note("aa", sampleLine);
            if (summaryLine != null) DanpungLane.note("aa", summaryLine);
        } catch (Throwable diagnosticsOnly) { /* never into touch dispatch */ }
    }

    private static float clampCoord(float value, float max) {
        if (!(value >= 0f)) return 0f;
        return value > max ? max : value;
    }

    private static int clampInt(int value, int min, int max) {
        return value < min ? min : value > max ? max : value;
    }

    /**
     * One line per AA session, at its first video configuration: why 1, 2, 3 or 4 (above), clim the setting as read at
     * the session start, dpi the density declared for that configuration. Numbers only; emitted after lock release.
     */
    private static String[] prepareSideNoteLocked(int why, int declared, boolean isCompact) {
        try {
            if (seq >= 99999999) seq = 0;
            String line = "aaside v=2 seq=" + (++seq) + " why=" + why + " clim=" + (climate ? 1 : 0)
                    + " dpi=" + (declared < 0 ? 0 : declared > 999 ? 999 : declared);
            boolean logOn = DanpungLog.on();
            String[] replay = isCompact && logOn ? takeReplayLocked() : null;
            if (isCompact) {
                snapSide = line;
                if (!logOn) snapDirtyMask |= SNAP_BIT_SIDE;
                persistSnapLocked();
            }
            if (!logOn && !DanpungLog.metrics()) return replay;
            if (replay == null) return new String[] {line};
            String[] combined = new String[replay.length + 1];
            System.arraycopy(replay, 0, combined, 0, replay.length);
            combined[replay.length] = line;
            return combined;
        } catch (Throwable diagnosticsOnly) {
            return null;
        }
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /**
     * Under the class lock only serializes the snapshot and hands it to the "Danpung-AaSnap" writer thread:
     * no file I/O and no sync() on the UI/touch thread or inside synchronized (DanpungAaSide.class).
     */
    private static void persistSnapLocked() {
        try {
            StringBuilder sb = new StringBuilder(512);
            if (snapSide != null) sb.append(snapSide).append('\n');
            if (snapVcfg != null) sb.append(snapVcfg).append('\n');
            if (snapCompact != null) sb.append(snapCompact).append('\n');
            if (snapDispV1 != null) sb.append(snapDispV1).append('\n');
            if (snapDispV2 != null) sb.append(snapDispV2).append('\n');
            if (snapTouchSum != null) sb.append(snapTouchSum).append('\n');
            if (sb.length() == 0) return;
            String[] job = new String[] {DanpungLane.root, sb.toString(), Integer.toString(snapGen)};
            snapSessionWritten = true;
            synchronized (SNAP_SLOT) {
                String[] cur = snapPending;
                if (cur != null && !(same(cur[0], job[0]) && cur[2].equals(job[2]))) {
                    snapPendingOld = cur;
                }
                snapPending = job;
                if (snapThread == null) {
                    try {
                        Thread t = new Thread(SNAP_WRITER, SNAP_WRITER_NAME);
                        t.setDaemon(true);
                        t.start();
                        snapThread = t;
                    } catch (Throwable notStarted) { /* retried on the next publish */ }
                }
                SNAP_SLOT.notifyAll();
            }
        } catch (Throwable diagnosticsOnly) { /* never into AA session */ }
    }

    private static void snapWriterLoop() {
        for (;;) {
            try {
                synchronized (SNAP_SLOT) {
                    while (snapPending == null && snapPendingOld == null) {
                        SNAP_SLOT.wait();
                    }
                }
                drainSnap();
            } catch (Throwable keepAlive) { /* Diagnostics never kill GPM. */ }
        }
    }

    private static void drainSnap() {
        synchronized (SNAP_IO) {
            String[] old;
            String[] cur;
            synchronized (SNAP_SLOT) {
                old = snapPendingOld;
                cur = snapPending;
                snapPendingOld = null;
                snapPending = null;
            }
            if (old != null) writeSnapJob(old[0], old[1], Integer.parseInt(old[2]));
            if (cur != null) writeSnapJob(cur[0], cur[1], Integer.parseInt(cur[2]));
        }
    }

    /** Writer thread (or test flush) only, under SNAP_IO and outside the class lock. */
    private static void writeSnapJob(String curRoot, String payload, int gen) {
        if (!same(ioRoot, curRoot)) {
            ioRoot = curRoot;
            ioBootChecked = false;
            ioBootRotate = false;
            ioLast = null;
        }
        boolean sessionRotate = gen != ioDoneGen;
        if (ioBootChecked && !ioBootRotate && !sessionRotate && payload.equals(ioLast)) return;

        try {
            File dir = DanpungLog.privateFolder(curRoot + DanpungLane.packageFor("aa"));
            if (dir == null) return;
            if (!ioBootChecked) {
                ioBootRotate = new File(dir, SNAP_FILE).exists();
                ioBootChecked = true;
            }
            boolean rotate = ioBootRotate || sessionRotate;
            if (!rotate && payload.equals(ioLast)) return;
            if (DanpungLog.snapshot(dir, SNAP_FILE, SNAP_TMP, rotate ? SNAP_PREV : null, payload, true)) {
                ioBootRotate = false;
                ioDoneGen = gen;
                ioLast = payload;
            }
        } catch (Throwable unavailable) { /* Background diagnostics only. */ }
    }
}
