package kr.danpung;

import android.graphics.Rect;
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
import kr.danpung.dnative.DAaBridge;
import kr.danpung.dnative.DLanesBridge;

public final class DanpungAaSide implements View.OnLayoutChangeListener, Runnable, DanpungSnapshot.Sink {
    static final String KEY_CLIMATE = "persist.danpung.aa.climate", KEY_DPI = "persist.danpung.aa.dpi",
            KEY_GUARD = "sys.danpung.cc.guard", KEY_VERSION = "persist.danpung.aa.version";
    // A faulty redraw loop can outlive an otherwise successful startup. No persistent setting or
    // failure count is involved. Only the GPM init hook calls begin().
    static final String PROP_PAUSE = "sys.danpung.cc.pause";
    private static final int BEGIN = 30, PAUSE = 31, SELECT = 32, WIDTH = 33, HEIGHT = 34,
            DENSITY = 35, REAL = 36, BACKUP_COMPACT = 37, BACKUP_SPLIT = 38, TOUCH_WIDTH = 39,
            TOUCH_HEIGHT = 40, VIDEO = 41, VALID_DPI = 42, SCALED = 43, HERO = 44,
            ARM_PAUSE = 46, TAKE_PAUSE = 47, ROW = 48, PARAMS = 49, BUFFER = 51, CLOSE = 52, MAP_VIEW = 53;
    private static final int CLIMATE = 1, ENABLED = 2, OPTED = 4, LAYOUT = 8, SPLIT_HERO = 16,
            READ_GUARD = 32, COMPACT = 64, PAUSED = 128, SELECTED = 256, RETIRED = 1024;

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

    private static final int TOUCH_RESET = 80, TOUCH_GENERATION = 81, TOUCH_REPLAY = 82,
            TOUCH_FLUSH = 83, TOUCH_EVENT = 84;
    private static final int PRIOR = 1, SNAP = 2, SAMPLE = 4, SUMMARY = 8, SAVE = 16;
    private static final int SIDE=0, CFG=1, SMALL=2, DISP1=3, DISP2=4, SUMMARY_LINE=5;
    private static final int NEXT_SESSION=0, NEGOTIATED=1, QUEUED=2, DIRTY=3, REPLAY=4,
            CLEAR_DISPLAY=5, GENERATION=6, ADMIT_LAYOUT=7, ADMIT_COMPACT=8, ADMIT_WIDE=9, SIDE_SEQUENCE=10,
            TOUCH_ONLY=11, TOUCH_LOGGED=12;
    private static final DanpungAaSide LAYOUT_LISTENER = new DanpungAaSide();
    private static final Object SNAP_IO = new Object();
    private static final DanpungSnapshot snapshots =
            new DanpungSnapshot("Danpung-AaSnap", SNAP_IO, LAYOUT_LISTENER, LAYOUT_LISTENER);

    // Changes once per resume, surface replacement or video geometry.
    // A gesture must never keep an Activity or a View alive.
    static volatile Object window = new Object();
    private static volatile boolean climatePaused;

    static boolean climatePaused() { return climatePaused; }
    /** Bind any wide override to the first stock configuration, never its fallbacks. */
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
        if (!clear && owner != null && owner.get() != null) {
            String line = DAaBridge.record(110, actualW, actualH, selectedDpi,
                    view == null ? 0 : view.getWidth(), view == null ? 0 : view.getHeight());
            if (line != null) value = line;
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

    static void releaseReceiver(Object receiver) {
        String summary;
        synchronized (DanpungAaSide.class) {
            if (owner == null || owner.get() != receiver) return;
            summary = flushSessionTouchEndLocked(DanpungLog.on());
            owner = null;
            panel(CLOSE);
            compactActive = splitSelected = false;
            actualW = actualH = selectedDpi = 0;
            window = new Object();
            scheduleBuffer();
            publishViewLocked(null, true);
        }
        if (summary != null) DanpungLane.note("aa", summary);
    }

    private static synchronized void watchSurface(View surface) {
        View old = measured == null ? null : measured.get();
        if (old != surface) {
            window = new Object();
            measured = surface == null ? null : new WeakReference<View>(surface);
        }
        publishViewLocked(surface, false);
    }

    private static void videoObservedLocked(int w, int h, int density) {
        if (actualW != w || actualH != h || selectedDpi != density) window = new Object();
        actualW = w;
        actualH = h;
        selectedDpi = density;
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
    // Laid-out size, origin and panel metrics. libDAA owns normalization.
    private static final int[] geometry = new int[7];
    // Protected by DanpungAaSide.class. Rust owns the counters and timestamps.
    private static final int[] TOUCH = new int[48];

    private static final String[] lines = new String[6];
    // Rust keeps the admission counters, sequence and exact previous samples.
    private static final int INPUT = 12;
    private static final int[] journal = new int[83];
    private static int snapshot(int event, int value) {
        return DAaBridge.projection(198, journal, null, event, value);
    }
    private static String remember(int slot, String line, boolean logOn) {
        lines[slot] = line;
        if (!logOn) snapshot(DIRTY, 1 << slot);
        return line;
    }

    // Writer-only state, guarded by SNAP_IO.
    private static String ioRoot, ioLast;
    private static final int[] DISK = new int[2];

    private DanpungAaSide() {
    }

    /** Hook 1, first instruction of initGalReceiver(): a new session decides again. Properties are read here, once. */
    public static void begin() {
        String pendingEndTouch = null;
        String[] replay = null;
        synchronized (DanpungAaSide.class) {
            boolean logOn = DanpungLog.on();
            if (logOn) replay = takeReplayLocked();
            pendingEndTouch = flushSessionTouchEndLocked(logOn);
            int keep = snapshot(NEXT_SESSION, 0);
            for (int i = 0; i < lines.length; i++) if ((keep & (1 << i)) == 0) lines[i] = null;
            java.util.Arrays.fill(PANEL, 0);
            // Keep the actual view. A previous receiver cannot supply
            // the denominator before the new session has measured it.
            java.util.Arrays.fill(geometry, 0, 2, 0);
            scheduleBuffer();
            splitSelected = false;
            actualW = actualH = selectedDpi = 0;
            window = new Object();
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
                        SystemProperties.getInt(KEY_SPLIT_DPI, DEFAULT_DPI),
                        1 | ("1".equals(SystemProperties.get("sys.danpung.diag", "")) ? 2 : 0)
                          | ("1".equals(SystemProperties.get("sys.danpung.aa240", "")) ? 4 : 0));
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
        if (DAaBridge.projection(TOUCH_RESET, TOUCH, null, 0, 0) < 0) java.util.Arrays.fill(TOUCH, 0);
    }

    private static void syncLogGenerationLocked() {
        if (snapshot(GENERATION, DanpungLog.generation()) == 1) {
            DAaBridge.projection(TOUCH_GENERATION, TOUCH, null, 0, 0);
        }
    }

    private static final int[] REPLAY_ORDER = { SIDE, DISP1, DISP2, CFG, SMALL, SUMMARY_LINE };
    private static String[] takeReplayLocked() {
        syncLogGenerationLocked();
        return replayLocked(snapshot(REPLAY, 0));
    }

    private static String[] replayLocked(int mask) {
        if (mask <= 0) return null;
        if ((mask & (1 << SUMMARY_LINE)) != 0) DAaBridge.projection(TOUCH_REPLAY, TOUCH, null, 0, 0);
        String[] out = new String[lines.length];
        for (int i = 0; i < out.length; i++) {
            int slot = REPLAY_ORDER[i];
            if ((mask & (1 << slot)) != 0) out[i] = lines[slot];
        }
        return out;
    }

    private static void emitLines(String[] lines) {
        if (lines == null) return;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i] != null) DanpungLane.metric("aa", lines[i]);
        }
    }

    private static String flushSessionTouchEndLocked(boolean logOn) {
        if (!compactActive || DAaBridge.projection(TOUCH_FLUSH, TOUCH, null, 0, 1) != 1) return null;
        String line = remember(SUMMARY_LINE, DAaBridge.record(90, TOUCH), logOn);
        persistSnapLocked();
        return logOn ? line : null;
    }

    @Override
    public void run() {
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
                        String line = remember(SUMMARY_LINE, DAaBridge.record(90, TOUCH), logOn);
                        persistSnapLocked();
                        if (logOn) summary = line;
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
            sv.removeCallbacks(LAYOUT_LISTENER);
            sv.postDelayed(LAYOUT_LISTENER, delayMs);
        } catch (RuntimeException ignored) { }
    }

    private static void cancelIdleCallback(View sv) {
        try { if (sv != null) sv.removeCallbacks(LAYOUT_LISTENER); }
        catch (RuntimeException ignored) { }
    }

    private static void unbindCompact(View old) {
        if (old == null) return;
        cancelIdleCallback(old);
        try { old.removeOnLayoutChangeListener(LAYOUT_LISTENER); }
        catch (RuntimeException detached) { }
    }

    private static void clearCompactSurface() {
        bindBuffer(null);
        View old = surfaceView();
        unbindCompact(old);
        synchronized (DanpungAaSide.class) {
            compactSurface = null;
            java.util.Arrays.fill(geometry, 0, 4, 0);
            lines[DISP1] = lines[DISP2] = null;
            snapshot(CLEAR_DISPLAY, 0);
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
                if (flag(COMPACT)) { compactActive = true; snapshot(NEGOTIATED, 0); }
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
            captureGeometry(null,-1,-1,-1);
            return;
        }
        View old = surfaceView();
        if (old != surfaceView) unbindCompact(old);
        synchronized (DanpungAaSide.class) {
            if (old != surfaceView) {
                java.util.Arrays.fill(geometry, 0, 4, 0);
                compactSurface = new WeakReference<View>(surfaceView);
            }
            compactActive = (PANEL[8] & RETIRED) == 0;
        }
        boolean fixed = false;
        try {
            ViewGroup.LayoutParams lp = surfaceView.getLayoutParams();
            ViewParent rawParent = surfaceView.getParent();
            ViewGroup parent = rawParent instanceof ViewGroup ? (ViewGroup) rawParent : null;
            ViewGroup.LayoutParams outer = parent == null ? null : parent.getLayoutParams();
            int plan = DAaBridge.projection(213, new int[]{lp != null ? 1 : 0, lp == null ? 0 : lp.width,
                    lp == null ? 0 : lp.height, outer == null ? 0 : outer.width},null,0,0);
            if (plan > 0 && (plan & 1) != 0) {
                if (lp == null) lp = new ViewGroup.LayoutParams(-1,-1);
                lp.width = lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                surfaceView.setLayoutParams(lp);
                fixed = true;
            }
            if (plan > 0 && (plan & 2) != 0) {
                outer.width = ViewGroup.LayoutParams.MATCH_PARENT;
                parent.setLayoutParams(outer);
                fixed = true;
            }
        } catch (RuntimeException ignored) { }
        try {
            surfaceView.removeOnLayoutChangeListener(LAYOUT_LISTENER);
            surfaceView.addOnLayoutChangeListener(LAYOUT_LISTENER);
        } catch (RuntimeException ignored) { }
        captureGeometry(surfaceView, Math.max(0, surfaceView.getWidth()), Math.max(0, surfaceView.getHeight()),
                fixed ? 1 : 0);
    }

    @Override
    public void onLayoutChange(View v, int left, int top, int right, int bottom,
                               int oldLeft, int oldTop, int oldRight, int oldBottom) {
        try {
            if (v == null) return;
            synchronized (DanpungAaSide.class) {
                if (measured != null && measured.get() == v) {
                    if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom)
                        window = new Object();
                    publishViewLocked(v, false);
                }
            }
            if (v != surfaceView()) return;
            int w = right - left;
            int h = bottom - top;
            if (w <= 0 || h <= 0) {
                w = v.getWidth();
                h = v.getHeight();
            }
            if (w <= 0 || h <= 0) return;
            captureGeometry(v, w, h, 0);
            scheduleBuffer();
        } catch (Throwable ignored) { /* diagnostics and layout capture only */ }
    }

    private static void captureGeometry(View v, int width, int height, int fix) {
        int[] m = new int[38];
        m[7] = width; m[8] = height; m[21] = fix;
        java.util.Arrays.fill(m,22,38,-1);
        if (v != null) {
            try {
                int[] loc = new int[2];
                v.getLocationOnScreen(loc);
                m[9] = loc[0]; m[10] = loc[1];
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp != null) { m[11] = lp.width; m[12] = lp.height; }
            } catch (RuntimeException ignored) { }
            if (v instanceof SurfaceView) try {
                Rect frame = ((SurfaceView)v).getHolder().getSurfaceFrame();
                if (frame != null) {
                    m[13] = frame.left; m[14] = frame.top;
                    m[15] = frame.right; m[16] = frame.bottom; m[17] = 1;
                }
            } catch (RuntimeException ignored) { }
            try {
                DisplayMetrics dm = v.getResources().getDisplayMetrics();
                m[18] = dm.widthPixels; m[19] = dm.heightPixels; m[20] = dm.densityDpi;
            } catch (RuntimeException ignored) { }
            try {
                ViewParent parent = v.getParent();
                for (int i = 22; i < m.length && parent instanceof ViewGroup; i += 4) {
                    ViewGroup group = (ViewGroup)parent;
                    m[i] = group.getWidth(); m[i+1] = group.getHeight();
                    ViewGroup.LayoutParams lp = group.getLayoutParams();
                    if (lp != null) { m[i+2] = lp.width; m[i+3] = lp.height; }
                    parent = group.getParent();
                }
            } catch (RuntimeException ignored) { }
        }
        synchronized (DanpungAaSide.class) {
            if (v != surfaceView()) return;
            System.arraycopy(geometry,0,m,0,geometry.length);
            if (DAaBridge.projection(212,m,null,0,0) != 1) return;
            System.arraycopy(m,0,geometry,0,geometry.length);
        }
        noteDisp(v, m);
    }

    /** initGalReceiver(): touchscreen width matching the primary video of a compact or 1080p split session. */
    public static synchronized int compactTouchWidth(int defaultW, boolean isWide) {
        if (!panel(TOUCH_WIDTH, defaultW, isWide ? 1 : 0)) return defaultW;
        if (!isWide) compactActive = true;
        return PANEL[0];
    }

    public static synchronized int compactTouchHeight(int defaultH, boolean isWide) {
        if (!panel(TOUCH_HEIGHT, defaultH, isWide ? 1 : 0)) return defaultH;
        if (!isWide) compactActive = true;
        return PANEL[0];
    }

    // The callback supplies the selected codec and total margins. It can
    // select a different entry from the primary one advertised at startup.
    // Only the primary's density is known here. Avoid inferring fallback DPI.
    private static String wideVideoLocked() {
        if (!DanpungLog.metrics()) return null;
        syncLogGenerationLocked();
        System.arraycopy(PANEL, 0, journal, INPUT, 13);
        return snapshot(ADMIT_WIDE, 0) == 1 ? DAaBridge.record(91, journal) : null;
    }

    public static void onCompactVideoConfig(int codecW, int codecH, int wMargin, int hMargin, boolean isWide) {
        if (isWide) {
            String pendingEndTouch = null;
            String selected;
            synchronized (DanpungAaSide.class) {
                if (flag(RETIRED)) return;
                boolean logOn = DanpungLog.on();
                pendingEndTouch = flushSessionTouchEndLocked(logOn);
                compactActive = false;
                boolean valid = panel(VIDEO, codecW, codecH, wMargin, hMargin, 1);
                splitSelected = valid && flag(SELECTED);
                videoObservedLocked(codecW, codecH, valid ? PANEL[6] : 0);
                selected = valid ? wideVideoLocked() : null;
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
            if (flag(RETIRED)) return;
            splitSelected = false;
            compactActive = true;
            snapshot(NEGOTIATED, 0);
            boolean logOn = DanpungLog.on();
            if (logOn) replay = takeReplayLocked();
            if (!panel(VIDEO, codecW, codecH, wMargin, hMargin, 0)) return;
            videoObservedLocked(codecW, codecH, PANEL[6]);
            String vcfg = remember(CFG, DAaBridge.record(92, PANEL), logOn);
            if (logOn || DanpungLog.metrics()) vcfgLine = vcfg;
            compactLine = prepareCompactLineLocked(logOn);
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
    private static void noteDisp(View source, int[] m) {
        try {
            String[] replay;
            String first = null, second = null;
            synchronized (DanpungAaSide.class) {
                if (source != surfaceView()) return;
                boolean logOn = DanpungLog.on();
                replay = logOn ? takeReplayLocked() : null;
                if (!logOn) syncLogGenerationLocked();
                System.arraycopy(m, 7, journal, INPUT, 31);
                if (snapshot(ADMIT_LAYOUT, 0) == 1) {
                    String v1 = remember(DISP1, DAaBridge.record(93, journal), logOn);
                    String v2 = remember(DISP2, DAaBridge.record(94, journal), logOn);
                    persistSnapLocked();
                    if (logOn || DanpungLog.metrics()) {
                        first = v1;
                        second = v2;
                    }
                }
            }
            emitLines(replay);
            if (first != null) DanpungLane.metric("aa", first);
            if (second != null) DanpungLane.metric("aa", second);
        } catch (Throwable diagnosticsOnly) { /* never into UI init */ }
    }

    /**
     * One "aacompact v=2" line per negotiated compact video configuration (session-capped): active video pixels,
     * margins, SDP touchscreen size, SurfaceView size, active touch denominator, declared dpi & realDensity.
     */
    private static String prepareCompactLineLocked(boolean logOn) {
        syncLogGenerationLocked();
        View sv = surfaceView();
        System.arraycopy(PANEL, 0, journal, INPUT, 15);
        journal[INPUT + 15] = sv == null ? 0 : sv.getWidth();
        journal[INPUT + 16] = sv == null ? 0 : sv.getHeight();
        journal[INPUT + 17] = geometry[0];
        journal[INPUT + 18] = geometry[1];
        if (snapshot(ADMIT_COMPACT, 0) != 1) return null;
        String line = remember(SMALL, DAaBridge.record(95, journal), logOn);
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
        int count = ev.getPointerCount();
        if (count <= 0 || count > 72) return null;
        int[] v = new int[16 + 2 * count];
        View sv;
        WeakReference<Object> session;
        Object layout;
        WeakReference<View> ref;
        boolean split;
        synchronized (DanpungAaSide.class) {
            if (flag(RETIRED) || !needsTouchMapping()) return null;
            session = owner;
            layout = window;
            split = splitSelected;
            ref = split ? measured : compactSurface;
            sv = ref == null ? null : ref.get();
            if (sv == null) return null;
            v[0] = actualW; v[1] = actualH;
            v[2] = PANEL[15]; v[3] = PANEL[16];
            v[6] = geometry[0]; v[7] = geometry[1];
            v[8] = split ? 2 : 1;
        }
        v[4] = sv.getWidth(); v[5] = sv.getHeight();
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
        for (int i = 0; i < count; i++) {
            props[i] = new MotionEvent.PointerProperties();
            ev.getPointerProperties(i, props[i]);
            coords[i] = new MotionEvent.PointerCoords();
            ev.getPointerCoords(i, coords[i]);
            v[16 + 2 * i] = Float.floatToRawIntBits(coords[i].x);
            v[17 + 2 * i] = Float.floatToRawIntBits(coords[i].y);
        }
        v[9] = sv.getWidth(); v[10] = sv.getHeight();
        int flags = DAaBridge.projection(MAP_VIEW, v, null, 0, 0);
        if (flags < 0) return null;
        synchronized (DanpungAaSide.class) {
            if (session != owner || layout != window || flag(RETIRED) || split != splitSelected
                    || ref != (split ? measured : compactSurface)
                    || v[0] != (split ? actualW : PANEL[15])
                    || v[1] != (split ? actualH : PANEL[16])) return null;
            if (!split) { geometry[0] = v[2]; geometry[1] = v[3]; }
        }
        for (int i = 0; i < count; i++) {
            coords[i].x = Float.intBitsToFloat(v[16 + 2 * i]);
            coords[i].y = Float.intBitsToFloat(v[17 + 2 * i]);
        }
        int action = shouldRelease ? MotionEvent.ACTION_UP : ev.getAction();
        if (!split) recordTouchDiag(action & 0xff, v, flags, sv);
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
                boolean logOn = DanpungLog.on();
                int state = snapshot(logOn ? TOUCH_LOGGED : TOUCH_ONLY, DanpungLog.generation());
                if (state < 0) return;
                if ((state & 64) != 0) DAaBridge.projection(TOUCH_GENERATION, TOUCH, null, 0, 0);
                replay = replayLocked(state & 63);
                TOUCH[0] = action;
                TOUCH[1] = flags;
                TOUCH[2] = logOn ? 1 : 0;
                System.arraycopy(frame, 8, TOUCH, 3, 8);
                int plan = DAaBridge.projection(TOUCH_EVENT, TOUCH, null, SystemClock.elapsedRealtime(), 0);
                if (plan < 0) return;
                if ((plan & PRIOR) != 0) {
                    String line = remember(SUMMARY_LINE, DAaBridge.record(90, TOUCH), logOn);
                    if (logOn) prior = line;
                }
                if ((plan & SNAP) != 0) remember(SUMMARY_LINE, DAaBridge.record(231, TOUCH), logOn);
                if ((plan & SAVE) != 0) persistSnapLocked();
                delay = (plan & SNAP) == 0 ? 0 : TOUCH[26];
                if ((plan & (SAMPLE | SUMMARY)) != 0) {
                    // Idle receipts above consumed the temporary prefix.
                    TOUCH[0] = action;
                    System.arraycopy(frame, 2, TOUCH, 1, 6);
                    System.arraycopy(geometry, 2, TOUCH, 7, 2);
                    if ((plan & SAMPLE) != 0) sample = DAaBridge.record(96, TOUCH);
                    if ((plan & SUMMARY) != 0) summary = DAaBridge.record(97, TOUCH);
                }
            }
            if (delay > 0) scheduleIdleCallback(sv, delay);
            emitLines(replay);
            if (prior != null) DanpungLane.note("aa", prior);
            if (sample != null) DanpungLane.note("aa", sample);
            if (summary != null) DanpungLane.note("aa", summary);
        } catch (Throwable diagnosticsOnly) { /* never into touch dispatch */ }
    }

    /**
     * One line per AA session, at its first video configuration: why 1, 2, 3 or 4 (above), clim the setting as read at
     * the session start, dpi the density declared for that configuration. Numbers only; emitted after lock release.
     */
    private static String[] prepareSideNoteLocked(int why, int declared, boolean isCompact) {
        try {
            int seq = snapshot(SIDE_SEQUENCE, 0);
            String line = DAaBridge.record(98, seq, why, flag(CLIMATE) ? 1 : 0, declared);
            if (line == null) return null;
            boolean logOn = DanpungLog.on();
            String[] replay = isCompact && logOn ? takeReplayLocked() : null;
            if (isCompact) {
                remember(SIDE, line, logOn);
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

    private static void persistSnapLocked() {
        snapshots.submit(LAYOUT_LISTENER, DanpungLane.root, snapshot(QUEUED,0), lines, 0);
    }

    @Override public void persist(String curRoot, int gen, String payload) {
        int flags = 0;
        if (!curRoot.equals(ioRoot)) { ioRoot = curRoot; ioLast = null; flags = 1; }
        if (payload.equals(ioLast)) flags |= 2;
        int action = DAaBridge.projection(199, DISK, null, flags, gen);
        if (action <= 0) return;
        try {
            File dir = DanpungLog.privateFolder(curRoot + DanpungLane.packageFor("aa"));
            if (dir == null) return;
            if (action == 3) {
                flags = (flags & 2) | 4 | (new File(dir, SNAP_FILE).exists() ? 16 : 0);
                action = DAaBridge.projection(199, DISK, null, flags, gen);
            }
            if ((action == 1 || action == 2) && DanpungLog.snapshot(dir, SNAP_FILE,
                    SNAP_TMP, action == 2 ? SNAP_PREV : null, payload, true)) {
                DAaBridge.projection(199, DISK, null, 8, gen);
                ioLast = payload;
            }
        } catch (Throwable unavailable) { /* Background diagnostics only. */ }
    }
}
