package kr.danpung;

import android.content.res.Resources;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import kr.danpung.dnative.DAaBridge;
import kr.danpung.dnative.DLanesBridge;

public final class DanpungAaSide implements View.OnLayoutChangeListener, Runnable {
    static final String KEY_CLIMATE = "persist.danpung.aa.climate", KEY_DPI = "persist.danpung.aa.dpi",
            KEY_GUARD = "sys.danpung.cc.guard", KEY_VERSION = "persist.danpung.aa.version";
    // A faulty redraw loop can outlive an otherwise successful startup. No persistent setting or
    // failure count is involved. Only the GPM init hook calls begin().
    static final String PROP_PAUSE = "sys.danpung.cc.pause";
    private static final int BEGIN = 30, PAUSE = 31, SELECT = 32, WIDTH = 33, HEIGHT = 34,
            DENSITY = 35, REAL = 36, BACKUP_COMPACT = 37, BACKUP_SPLIT = 38, TOUCH_WIDTH = 39,
            TOUCH_HEIGHT = 40, VIDEO = 41, VALID_DPI = 42, SCALED = 43, HERO = 44, MAP = 45,
            ARM_PAUSE = 46, TAKE_PAUSE = 47, ROW = 48, PARAMS = 49, BUFFER = 51;
    private static final int CLIMATE = 1, ENABLED = 2, OPTED = 4, LAYOUT = 8, SPLIT_HERO = 16,
            READ_GUARD = 32, COMPACT = 64, PAUSED = 128, SELECTED = 256;

    // Protected by DanpungAaSide.class. Request arguments occupy the first eight words.
    // libDAA returns the negotiated view in 8..19 and keeps its own state in the tail.
    private static final int[] PANEL = new int[48];

    private static boolean flag(int mask) { return (PANEL[8] & mask) != 0; }

    private static boolean panel(int op, int... args) {
        System.arraycopy(args, 0, PANEL, 0, args.length);
        return DAaBridge.projection(op, PANEL, null, 0, 0) == 1;
    }

    static synchronized boolean requestPause(long now) {
        try {
            int[] t = new int[2];
            if (DAaBridge.projection(ARM_PAUSE, t, null, now, 0) != 1) return false;
            String deadline = Long.toString(((long) t[1] << 32) | (t[0] & 0xffffffffL));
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
            int[] t = DLanesBridge.property(raw, 0);
            return t != null && DAaBridge.projection(TAKE_PAUSE, t, null, now, 0) == 1;
        } catch (Throwable denied) { return false; }
    }

    static final String KEY_SPLIT_CC = "persist.danpung.aa.split";
    static final String KEY_SPLIT_DPI = "persist.danpung.split.dpi";
    /**
     * Compact non-wide head unit (!bO(), Casper ax1_kr: 1280x720 panel @240dpi, GPM SurfaceView 1200x720 stock,
     * expanded to 1280x720 MATCH_PARENT in MainActivity.az()): stock declares (800, 465, 160, real, 30, 3).
     * With aa_climate=on it is supersampled 1.5x to 1920x1080 (wMargin=0, hMargin=0) across the full 16:9 SurfaceView.
     */
    private static final int DEFAULT_DPI = 216;

    static final String SNAP_FILE = "danpung-aa.snap";
    static final String SNAP_PREV = "danpung-aa.snap.prev";
    static final String SNAP_TMP = ".danpung-aa.snap.tmp";

    private static final int DISP_LOG_CAP = 16;
    private static final int COMPACT_LOG_CAP = 16;
    private static final int TOUCH_RESET = 80, TOUCH_GENERATION = 81, TOUCH_REPLAY = 82,
            TOUCH_FLUSH = 83, TOUCH_EVENT = 84;
    private static final int PRIOR = 1, SNAP = 2, SAMPLE = 4, SUMMARY = 8, SAVE = 16;
    private static final int SNAP_BIT_SIDE = 1;
    private static final int SNAP_BIT_VCFG = 2;
    private static final int SNAP_BIT_COMPACT = 4;
    private static final int SNAP_BIT_DISP1 = 8;
    private static final int SNAP_BIT_DISP2 = 16;
    private static final int SNAP_BIT_TOUCH = 32;
    private static final DanpungAaSide LAYOUT_LISTENER = new DanpungAaSide();
    /** Runnable identity of the single "Danpung-AaSnap" daemon writer thread (never posted to a View). */
    private static final DanpungAaSide SNAP_WRITER = new DanpungAaSide();
    private static final String SNAP_WRITER_NAME = "Danpung-AaSnap";
    /** Leaf lock: pending snapshot slots and writer start/wake only; never held across I/O. */
    private static final Object SNAP_SLOT = new Object();
    /** Serializes snapshot file I/O and the writer-only state below; never taken by UI/touch callers. */
    private static final Object SNAP_IO = new Object();

    private static volatile boolean climatePaused;

    static boolean climatePaused() { return climatePaused; }
    /** Bind any wide override to the first stock configuration, never its fallbacks. */
    private static int wideLogged;
    private static String lastWideVideo;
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
        scheduleBuffer();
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
        scheduleBuffer();
        publishViewLocked(measured == null ? null : measured.get(), false);
    }

    // Only the UI thread can resize a SurfaceHolder. Read the current video
    // and view at execution, since reconnect can overtake a queued callback.
    // A detached view may reappear before the queued restore runs. Keep
    // one request per view so an old callback observes its latest owner.
    private static final java.util.WeakHashMap<SurfaceView, BufferRequest> BUFFERS =
            new java.util.WeakHashMap<SurfaceView, BufferRequest>();
    private static BufferRequest buffer;
    private static final class BufferRequest implements Runnable {
        final WeakReference<SurfaceView> ref;
        boolean fixed;
        BufferRequest(SurfaceView v) { ref = new WeakReference<SurfaceView>(v); }
        void post() {
            SurfaceView v = ref.get();
            if (v == null) return;
            try {
                v.removeCallbacks(this);
                v.post(this);
            } catch (RuntimeException detached) { /* the next layout can retry */ }
        }
        @Override public void run() {
            SurfaceView v = ref.get();
            if (v == null) return;
            try {
                synchronized (DanpungAaSide.class) {
                    int[] data = null;
                    if (this == buffer && v == surfaceView()) {
                        DisplayMetrics dm = v.getResources().getDisplayMetrics();
                        int[] xy = new int[2];
                        v.getLocationOnScreen(xy);
                        data = DLanesBridge.property(SystemProperties.get("ro.mobis.targetdir", "") + '\0'
                                + SystemProperties.get("ro.mobis.onebindir", "") + '\0'
                                + SystemProperties.get("ro.build.product", ""), 9);
                        if (data != null) {
                            data[0] = PANEL[8]; data[1] = actualW; data[2] = actualH;
                            data[3] = v.getWidth(); data[4] = v.getHeight();
                            data[5] = dm.widthPixels; data[6] = dm.heightPixels;
                            data[7] = xy[0]; data[8] = xy[1];
                        }
                    }
                    boolean fit = data != null && DAaBridge.projection(BUFFER, data, null, 0, 0) == 1;
                    if (fit == fixed) return;
                    if (fit) v.getHolder().setFixedSize(data[0], data[1]);
                    else v.getHolder().setSizeFromLayout();
                    fixed = fit;
                }
            } catch (RuntimeException detached) { /* retry only on a new measurement or video */ }
        }
    }

    private static synchronized void bindBuffer(View view) {
        if (buffer != null && buffer.ref.get() != view) {
            BufferRequest old = buffer;
            buffer = null;
            old.post();
        }
        if (buffer == null && view instanceof SurfaceView) {
            SurfaceView surface = (SurfaceView) view;
            buffer = BUFFERS.get(surface);
            if (buffer == null) {
                buffer = new BufferRequest(surface);
                BUFFERS.put(surface, buffer);
            }
        }
        scheduleBuffer();
    }

    private static synchronized void scheduleBuffer() {
        if (buffer != null) buffer.post();
    }
    public static synchronized boolean splitLayoutRequested() { return flag(OPTED); }
    public static synchronized void selectSplitLayout(boolean split) { panel(SELECT, split ? 1 : 0); }
    static synchronized boolean splitLayout() { return flag(LAYOUT); }
    public static synchronized boolean splitTouch() { return flag(SPLIT_HERO); }
    private static volatile WeakReference<View> splitSurface;
    // Only Android views and measurements remain on the Java side.
    private static volatile WeakReference<View> compactSurface;
    private static volatile int compactSurfW, compactSurfH;
    private static volatile int compactSurfOffX, compactSurfOffY;
    private static volatile int compactParentW, compactParentH;
    private static volatile int compactPanelW, compactPanelH, compactPanelDpi;
    private static int seq, dispSeq, compactSeq;
    private static int diagLogGen = -1;
    private static int dispLogged, compactLogged;
    private static String lastDispBody, lastDispV2Body;
    // Protected by DanpungAaSide.class. Rust owns the counters and timestamps.
    private static final int[] TOUCH = new int[48];

    private static String snapSide, snapVcfg, snapCompact, snapDispV1, snapDispV2, snapTouchSum;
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
        bindBuffer(null);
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
            snapDirtyMask &= (SNAP_BIT_DISP1 | SNAP_BIT_DISP2);

            java.util.Arrays.fill(PANEL, 0);
            scheduleBuffer();
            splitSelected = false;
            actualW = actualH = selectedDpi = 0;
            owner = null;
            publishViewLocked(null, true);
            compactActive = false;
            resetSessionDiagLocked();
            climatePaused = false;
            try {
                String split = SystemProperties.get(KEY_SPLIT_DPI, "");
                panel(BEGIN, "1.6".equals(SystemProperties.get(KEY_VERSION, "6.1")) ? 1 : 0,
                        SystemProperties.getInt(KEY_CLIMATE, 0), SystemProperties.getInt(KEY_GUARD, 0),
                        SystemProperties.getInt(KEY_DPI, DEFAULT_DPI), SystemProperties.getInt(KEY_SPLIT_CC, 0),
                        split.length() == 0 ? 0 : "auto".equals(split) ? 1 : 2,
                        SystemProperties.getInt(KEY_SPLIT_DPI, DEFAULT_DPI), 1);
                if (flag(ENABLED) && takePause(SystemClock.elapsedRealtime())) panel(PAUSE);
                climatePaused = flag(PAUSED);
            } catch (Throwable unreadable) {
                panel(BEGIN, 0, 0, 0, 0, 0, 0, 0, 0);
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
        if (DAaBridge.projection(TOUCH_RESET, TOUCH, null, 0, 0) < 0) java.util.Arrays.fill(TOUCH, 0);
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
            DAaBridge.projection(TOUCH_GENERATION, TOUCH, null, 0, 0);
        }
    }

    private static String[] takeReplayLocked() {
        syncLogGenerationLocked();
        if (snapDirtyMask == 0) return null;
        int mask = snapDirtyMask;
        snapDirtyMask = 0;
        if ((mask & SNAP_BIT_TOUCH) != 0) DAaBridge.projection(TOUCH_REPLAY, TOUCH, null, 0, 0);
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
        if (!compactActive || DAaBridge.projection(TOUCH_FLUSH, TOUCH, null, 0, 1) != 1) return null;
        snapTouchSum = idleSummary(0);
        persistSnapLocked();
        if (logOn) return snapTouchSum;
        snapDirtyMask |= SNAP_BIT_TOUCH;
        return null;
    }

    private static String idleSummary(int at) {
        return "aatouch v=1 seq=" + TOUCH[at] + " kind=sum count=" + TOUCH[at + 1]
                + " min_x=" + clampInt(TOUCH[at + 2], -9999, 9999)
                + " max_x=" + clampInt(TOUCH[at + 3], -9999, 9999)
                + " min_y=" + clampInt(TOUCH[at + 4], -9999, 9999)
                + " max_y=" + clampInt(TOUCH[at + 5], -9999, 9999)
                + " rail_hits=" + TOUCH[at + 6];
    }

    @Override
    public void run() {
        if (this == SNAP_WRITER) {
            snapWriterLoop();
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
                if (compactActive) {
                    int action = DAaBridge.projection(TOUCH_FLUSH, TOUCH, null, now, 0);
                    if (action == 1) {
                        snapTouchSum = idleSummary(0);
                        persistSnapLocked();
                        if (logOn) summary = snapTouchSum;
                        else snapDirtyMask |= SNAP_BIT_TOUCH;
                    } else if (action == 2) rescheduleDelay = TOUCH[26];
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
        if (sv == null || delayMs <= 0L) return;
        try {
            cancelIdleCallback(sv);
            Method post;
            try {
                post = View.class.getMethod("postDelayed", Runnable.class, Long.TYPE);
            } catch (NoSuchMethodException hostStub) {
                post = sv.getClass().getMethod("postDelayed", Runnable.class, Long.TYPE);
                post.setAccessible(true);
            }
            post.invoke(sv, LAYOUT_LISTENER, Long.valueOf(delayMs));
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
        bindBuffer(null);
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

    static int allowed(int value) { return DAaBridge.projection(VALID_DPI, new int[1], null, 0, value); }
    static int compactScaledDpi(int value) { return DAaBridge.projection(SCALED, new int[1], null, 0, value); }
    static int compactHeroDpi(int value) { return DAaBridge.projection(HERO, new int[1], null, 0, value); }

    private static int configure(int field, int w, int h, int d, int real, int fps, int depth) {
        String[] pending = null;
        int out;
        synchronized (DanpungAaSide.class) {
            int guard = 0;
            if (flag(READ_GUARD)) {
                try { guard = SystemProperties.getInt(KEY_GUARD, 0); }
                catch (Throwable denied) { /* use session value */ }
            }
            if (panel(field, w, h, d, real, fps, depth, guard) && PANEL[17] != 0) {
                if (flag(COMPACT)) compactActive = snapHasNegotiatedSession = true;
                pending = prepareSideNoteLocked(PANEL[17], PANEL[18], flag(COMPACT));
            }
            out = PANEL[field - WIDTH];
        }
        emitLines(pending);
        return out;
    }

    public static int width(int w, int h, int d, int real, int fps, int depth) {
        return configure(WIDTH, w, h, d, real, fps, depth);
    }

    public static int height(int w, int h, int d, int real, int fps, int depth) {
        return configure(HEIGHT, w, h, d, real, fps, depth);
    }

    public static int density(int w, int h, int d, int real, int fps, int depth) {
        return configure(DENSITY, w, h, d, real, fps, depth);
    }

    public static int realDensity(int w, int h, int d, int real, int fps, int depth) {
        return configure(REAL, w, h, d, real, fps, depth);
    }

    public static synchronized int consumeCompactFallbackReal() {
        return panel(BACKUP_COMPACT) ? PANEL[0] : 0;
    }

    public static synchronized int consumeSplitFallbackReal() {
        return panel(BACKUP_SPLIT) ? PANEL[0] : 0;
    }

    // The same SurfaceView is reused when the widget switches between device
    // information and a separate OEM overlay. Both paths build new parameters,
    // which fitSplitParams() corrects before the view receives them.
    private static void bindWideSurface(View surface) {
        WeakReference<View> old = splitSurface;
        View previous = old == null ? null : old.get();
        if (previous == surface && surface != null) return;
        splitSurface = null;
        if (previous != null) previous.removeOnLayoutChangeListener(LAYOUT_LISTENER);
        if (surface == null || !(surface.getParent() instanceof ViewGroup)) return;
        ViewGroup slot = (ViewGroup) surface.getParent();
        ViewGroup.LayoutParams size = slot.getLayoutParams();
        if (size == null || !(slot.getParent() instanceof ViewGroup)) return;
        ViewGroup row = (ViewGroup) slot.getParent();
        // Verify the entire row first. Never resize a different screen or a
        // sidebar that happens to use a similar margin.
        if (row.getChildCount() != 3 || row.getChildAt(1) != slot) return;
        int[] data = {size.width, 0, 0, 0, 0, 0, 0};
        for (int i = 0, pos = 1; i <= 2; i += 2) {
            ViewGroup.LayoutParams lp = row.getChildAt(i).getLayoutParams();
            if (!(lp instanceof ViewGroup.MarginLayoutParams)) return;
            ViewGroup.MarginLayoutParams margin = (ViewGroup.MarginLayoutParams) lp;
            data[pos++] = margin.width;
            data[pos++] = margin.leftMargin;
            data[pos++] = margin.getMarginStart();
        }
        int width = DAaBridge.projection(ROW, data, null, 0, 0);
        if (width <= 0) return;
        for (int i = 0; i <= 2; i += 2) {
            View widget = row.getChildAt(i);
            ViewGroup.MarginLayoutParams margin = (ViewGroup.MarginLayoutParams) widget.getLayoutParams();
            margin.leftMargin = 0;
            margin.setMarginStart(0);
            widget.setLayoutParams(margin);
        }
        size.width = width;
        slot.setLayoutParams(size);
        splitSurface = new WeakReference<View>(surface);
        surface.addOnLayoutChangeListener(LAYOUT_LISTENER);
    }

    /**
     * MainActivity.aF()/aG(), right before setLayoutParams(). Each call builds a new 1240x720, while the row checked in
     * az() holds 1280. Correcting it any later draws one narrow frame first. An unchecked row keeps the stock size.
     */
    public static void fitSplitParams(View surface, ViewGroup.LayoutParams lp) {
        WeakReference<View> split = splitSurface;
        if (surface == null || split == null || split.get() != surface || lp == null) return;
        ViewGroup.MarginLayoutParams margin = lp instanceof ViewGroup.MarginLayoutParams
                ? (ViewGroup.MarginLayoutParams) lp : null;
        int[] row = {lp.width, lp.height, margin == null ? 0 : margin.rightMargin};
        if (DAaBridge.projection(PARAMS, row, null, 0, 0) != 1) return;
        lp.width = row[0];
        if (margin != null) margin.rightMargin = row[2];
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
        bindBuffer(surfaceView);
        if (surfaceView == null) {
            clearCompactSurface();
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
            if (v != surfaceView()) return;
            int w = right - left;
            int h = bottom - top;
            if (w <= 0 || h <= 0) {
                w = v.getWidth();
                h = v.getHeight();
            }
            if (w <= 0 || h <= 0) return;
            captureGeometry(v, w, h, "0");
            scheduleBuffer();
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
        if (!isWide) compactActive = true;
        return panel(TOUCH_WIDTH, defaultW, isWide ? 1 : 0) ? PANEL[0] : defaultW;
    }

    public static synchronized int compactTouchHeight(int defaultH, boolean isWide) {
        if (!isWide) compactActive = true;
        return panel(TOUCH_HEIGHT, defaultH, isWide ? 1 : 0) ? PANEL[0] : defaultH;
    }

    // The callback supplies the selected codec and total margins. It can
    // select a different entry from the primary one advertised at startup.
    // Only the primary's density is known here. Avoid inferring fallback DPI.
    private static String wideVideoLocked(int w, int h, int wm, int hm) {
        if (PANEL[9] == 0 || !DanpungLog.metrics()) return null;
        syncLogGenerationLocked();
        if (wideLogged >= DISP_LOG_CAP) return null;
        String line = "aavcfg v=1 wide=1 clim=" + (flag(ENABLED) ? 1 : 0)
                + " w=" + clampInt(w, 0, 9999) + " h=" + clampInt(h, 0, 9999)
                + " wm=" + clampInt(wm, 0, 9999) + " hm=" + clampInt(hm, 0, 9999)
                + " req_w=" + PANEL[9] + " req_h=" + PANEL[10]
                + " req_dpi=" + PANEL[11] + " req_real=" + clampInt(PANEL[12], 0, 999);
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
                boolean valid = panel(VIDEO, codecW, codecH, wMargin, hMargin, 1);
                splitSelected = valid && flag(SELECTED);
                videoObservedLocked(codecW, codecH, valid ? PANEL[6] : 0);
                selected = wideVideoLocked(codecW, codecH, wMargin, hMargin);
            }
            clearCompactSurface();
            if (pendingEndTouch != null) DanpungLane.note("aa", pendingEndTouch);
            if (selected != null) DanpungLane.metric("aa", selected);
            return;
        }
        String[] replay = null;
        String vcfgLine = null;
        String compactLine = null;
        synchronized (DanpungAaSide.class) {
            splitSelected = false;
            compactActive = true;
            snapHasNegotiatedSession = true;
            boolean logOn = DanpungLog.on();
            if (logOn) replay = takeReplayLocked();
            if (!panel(VIDEO, codecW, codecH, wMargin, hMargin, 0)) return;
            boolean climActive = flag(ENABLED);
            int wm = PANEL[2], hm = PANEL[3], uw = PANEL[4], uh = PANEL[5];
            int effDpi = PANEL[6], effReal = PANEL[7];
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
            if (uw > 0 && uh > 0) {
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
                + " reg=" + clampInt(PANEL[13], 0, 9999) + "x" + clampInt(PANEL[14], 0, 9999)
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
            uw = PANEL[15];
            uh = PANEL[16];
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
        // The native frame has space for 72 coordinate pairs.
        if (count <= 0 || count > 72) return null;
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        int[] v = new int[16 + 2 * count];
        v[0] = uw; v[1] = uh; v[2] = denomW; v[3] = denomH;
        for (int i = 0; i < count; i++) {
            props[i] = new MotionEvent.PointerProperties();
            ev.getPointerProperties(i, props[i]);
            coords[i] = new MotionEvent.PointerCoords();
            ev.getPointerCoords(i, coords[i]);
            v[16 + 2 * i] = Float.floatToRawIntBits(coords[i].x);
            v[17 + 2 * i] = Float.floatToRawIntBits(coords[i].y);
        }
        int flags = DAaBridge.projection(MAP, v, null, 0, 0);
        if (flags < 0) return null;
        for (int i = 0; i < count; i++) {
            coords[i].x = Float.intBitsToFloat(v[16 + 2 * i]);
            coords[i].y = Float.intBitsToFloat(v[17 + 2 * i]);
        }
        int action = shouldRelease ? MotionEvent.ACTION_UP : ev.getAction();
        if (sv != null) recordTouchDiag(action & 0xff, v, flags, sv);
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
    private static void recordTouchDiag(int action, int[] frame, int flags, View sv) {
        try {
            String[] replay;
            String prior = null, sample = null, summary = null;
            int delay;
            synchronized (DanpungAaSide.class) {
                snapHasNegotiatedSession = true;
                boolean logOn = DanpungLog.on();
                syncLogGenerationLocked();
                replay = logOn ? takeReplayLocked() : null;
                TOUCH[0] = action;
                TOUCH[1] = flags;
                TOUCH[2] = logOn ? 1 : 0;
                System.arraycopy(frame, 8, TOUCH, 3, 8);
                int plan = DAaBridge.projection(TOUCH_EVENT, TOUCH, null, SystemClock.elapsedRealtime(), 0);
                if (plan < 0) return;
                if ((plan & PRIOR) != 0) {
                    snapTouchSum = idleSummary(0);
                    if (logOn) prior = snapTouchSum;
                }
                if ((plan & SNAP) != 0) snapTouchSum = idleSummary(7);
                if (!logOn && (plan & (PRIOR | SNAP)) != 0) snapDirtyMask |= SNAP_BIT_TOUCH;
                if ((plan & SAVE) != 0) persistSnapLocked();
                delay = (plan & SNAP) == 0 ? 0 : TOUCH[26];
                if ((plan & SAMPLE) != 0) {
                    sample = "aatouch v=1 seq=" + TOUCH[14] + " kind=ev act=" + action
                            + " raw=" + frame[4] + "," + frame[5] + " out=" + frame[6] + "," + frame[7]
                            + " den=" + clampInt(frame[2], 0, 9999) + "x" + clampInt(frame[3], 0, 9999)
                            + " off=" + clampInt(compactSurfOffX, -9999, 9999) + "," + clampInt(compactSurfOffY, -9999, 9999);
                }
                if ((plan & SUMMARY) != 0) {
                    summary = "aatouch v=1 seq=" + TOUCH[15] + " kind=sum n=" + TOUCH[16]
                            + " raw_min=" + TOUCH[17] + "," + TOUCH[19] + " raw_max=" + TOUCH[18] + "," + TOUCH[20]
                            + " out_min=" + TOUCH[21] + "," + TOUCH[23] + " out_max=" + TOUCH[22] + "," + TOUCH[24]
                            + " den=" + clampInt(frame[2], 0, 9999) + "x" + clampInt(frame[3], 0, 9999)
                            + " clamp=" + TOUCH[25];
                }
            }
            if (delay > 0) scheduleIdleCallback(sv, delay);
            emitLines(replay);
            if (prior != null) DanpungLane.note("aa", prior);
            if (sample != null) DanpungLane.note("aa", sample);
            if (summary != null) DanpungLane.note("aa", summary);
        } catch (Throwable diagnosticsOnly) { /* never into touch dispatch */ }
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
            String line = "aaside v=2 seq=" + (++seq) + " why=" + why + " clim=" + (flag(CLIMATE) ? 1 : 0)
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
