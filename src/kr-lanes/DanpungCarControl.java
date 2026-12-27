package kr.danpung;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.view.View;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Method;
import kr.danpung.dnative.DAaBridge;
import kr.danpung.usbexisting.WirelessPolicy;

public final class DanpungCarControl extends VendorExtensionBase implements Runnable {
    static final String KEY = "persist.danpung.aa.climate", PROP_DIAG = "sys.danpung.aaclimate",
            KEY_VERSION = "persist.danpung.aa.version", KEY_SEAT_C = "persist.danpung.aa.seat_c";
    static final int SEAT_C_DEFAULT = 18, SEAT_C_MIN = 0, SEAT_C_MAX = 35, START_READ_TIMEOUT_MS = 350;
    static final int DIAG_OFF = 0, DIAG_DECLARED = 1, DIAG_OPEN = 2, DIAG_ACTIVE = 3, DIAG_GUARDED = 4;
    static final int QUEUE = 16, MAX_MESSAGE = 8192, MAX_LISTENERS = DanpungCcProto.MAX_LISTENERS, NO_CHANNEL_S = 20;
    // why nothing was declared ("aactl ev=2"): 1 setting off, 2 the session guard, 3 the service id was taken,
    // 4 unused (kept for the design's number), 5 the guard state could not be written, 6 the declaration failed its own
    // check, 7 no native receiver, 8 the start hook threw, 9 one connection without climate after a LISTEN loop
    static final int WHY_PAUSED = 9;
    static final int WHY_SETTING = 1, WHY_GUARD = 2, WHY_REGISTER = 3, WHY_STATE = 5, WHY_NAME = 6, WHY_RECEIVER = 7, WHY_THREW = 8;
    // "aactl ev=12" c: 1 not decodable, 2 a message type this side does not take, 3 dropped (queue full or too long),
    // 4 more listeners than MAX_LISTENERS, 9 our own code threw
    static final int BAD_BODY = 1, BAD_KIND = 2, BAD_DROPPED = 3, BAD_COUNT = 4, BAD_THREW = 9;
    
    // area; 2 the value is not of the declared type; 3 out of range; 4 four requests are unanswered already; 5 the AA
    // screen is not in front; 6 no usable read; 7 the car does not give that value now (DanpungCcProto.NO_VALUE);
    // 8 the write mode or the car's state does not permit the operation (NO_POLICY); 10 DiPO did not send the
    // operation; 11 DiPO refused before it could send; 12 the car kept the old value for 3 seconds; 13 the car showed
    // another value; 14 the operations of one request are used up; 15 this code threw while it carried the request
    // out; 16 superseded by a newer set request for the same pair before dispatch; 21..26 a gate of this side, 20 + the
    // number gate() gives (1 Activity gone, 2 no window focus, 3 video view not shown, 4 call, 5 camera view, 6 stock could not be asked)
    static final int R_DONE = 0, R_FULL = 4, R_BACK = 5,
            R_NOT_SENT = 10, R_OTHER = 13, R_THREW = 15, R_SUPERSEDED = 16, R_GATE = 20;
    // "aactl ev=15" b, why no value could be read: 1 the AA screen is not in front, 10..14 DanpungAaClimateClient.FAIL_*,
    // 15 a reply of another length, 16 DiPO answered with status 3 (c: its reason word)
    static final int NO_FRONT = 1, NO_LENGTH = 15, NO_ANSWER = 16;
    static final int SETS = 4;
    static final long READ_MS = 1000L, STALE_MS = 2500L;
    private static final long NEVER = Long.MAX_VALUE;
    private static final String[] NO_PACKAGES = new String[0];
    private static final int E_DECLARED = 1, E_OPENED = 2, E_CLOSED = 3;
    /**
     * The AA Activity while it is resumed, with what gate() asks: {Activity, stock's helper object, the video
     * view, its isCalling, its cy}. Written on the main thread by the two hooks, read by the worker. It belongs to the
     * process, not to a session: a session can start while the Activity is already in front.
     */
    private static volatile Object[] screen;

    private static final Object GATE = new Object();
    private static DanpungCarControl current;
    private static GalReceiver pausedReceiver;
    private static volatile int diagLastState, diagLOk, diagLRef, diagTx5, diagRx1, diagDipo, diagLayout = 1;
    private static volatile int diagLeftCount, diagRightCount, diagCompact, diagSpecFp = -1;
    private static int seq;

    private final Object lock = new Object();
    private final GalReceiver receiver;
    private final Context context;
    private final String name;
    private final int[] layoutSpec, layoutInfo;
    private final int layout, declarationBytes, shownMask, ventMask, vent2StepMask, startSeatCaps, startAmbientHalfC, startThreshC, startVentSelection;
    private final DanpungCcGuard guard;
    private final long startedAt;
    // ---- under lock ----
    private boolean destroyed, open, opened, subscribed;
    // A synchronous DCore exchange can outlive a close and reopen on
    // the same receiver. Only the worker can adopt a new channel.
    private long channelGeneration, workerGeneration;
    private long declaredAt = -1, openedAt, deadline;
    private final byte[][] queue = new byte[QUEUE][];
    private int head, size, dropped, droppedKind;
    private final int[] events = new int[8];
    private final long[] eventAt = new long[8];
    private int eventCount;
    /** the notice thread keeps its connection while following; changed is a notice the worker has not taken yet */
    private boolean following, changed;
    private long changedAt;
    // ---- worker thread only ----
    /** what the phone listens to: the declared pair and the property bytes as the phone wrote them */
    private static final int SLOTS = DanpungCcProto.LISTENER_SLOTS;
    private final int[] heardPair = new int[SLOTS];
    private final byte[][] heardAs = new byte[SLOTS][];
    private final int[] subscriptions = new int[DanpungCcProto.LISTEN_BUFFER];
    private int heardCount, heardMask;
    // Each successful exchange returns a new immutable array. Cache only the pure
    // display decision, never the foreground, permission or hardware read itself.
    // The final two slots are the panel profile and vent decision of this same snapshot.
    private final int[] displayed = new int[SLOTS + 5];
    private int[] lastSnapshot;
    private int lastEnabled, snapshotDriver, previousDriver = -1;
    private int lastRange = -1, lastDirectionReason = -1;
    /** Last delivery per slot. -2 is unseen, -1 unavailable, 0 and up are levels. */
    private static final int UNSEEN = -2, CHANGE_WORDS = 5;
    private final int[] toldLevel = new int[SLOTS], changes = new int[SLOTS * CHANGE_WORDS];
    private int ordinal;
    /** the last usable reply and when it was read; null while the phone is told "unavailable" */
    private int[] values;
    private long valuesAt;
    private boolean readFailed;
    // d-aa/control/refresh.rs. Keep receiver-wide LISTEN history on channel reopen.
    private static final int DEFERRED = 0, BATCH_COUNT = 1, GAP = 3, SPAN = 4, LOCK_AT = 5, CHANNEL_WORDS = 13;
    private static final int DUE = 4, ENABLE_ONLY = 5, PERIODIC = 6, OBSERVE = -2;
    private static final int DEFER = 1, FIRST_DEFER = 2, PAUSE = 4;
    private final int[] timers = new int[21];
    private int forceMask, sentMask;
    /** the next one-second read; when the car part wants the worker next (NEVER: only an event or the screen wakes it) */
    private long readAt, carWake = NEVER;
    private boolean wasFront, groupSent;
    private int enabledTold, readingTold = -1;
    private final int firstEnabled, observedLayout;
    /** set requests not answered yet, oldest first; the oldest is the one being carried out */
    private final byte[][] setMessage = new byte[SETS][];
    private final int[][] setParsed = new int[SETS][];
    private final int[] setPair = new int[SETS], setNumber = new int[SETS];
    private int setHead, setCount;
    // d-aa/control/work.rs. The first eight words carry the compare-before-write plan.
    private static final int PHASE = 8, OPERATIONS = 9, SAID = 11, DELAY = 12;
    private static final int CACHE = 0, READ_BACK = 1, ANSWER = 2, OBSERVE_SET = 3, COMPLETE = 4, DISCONNECT = 5;
    private static final int NEED_READ = -1, WRITE = -2, WAIT = -3;
    private final int[] command = new int[22];
    private int sessionPeak;
    private long lastLogCheckAt = -1;
    private int lastLogGen;
    private volatile boolean seenDeclared;
    private boolean seenOpen, seenListen;
    private int seenOpenMs, seenListenN, seenListenOk, seenListenRef, seenListenBytes;
    private final int[] seenListenItems = new int[4 * MAX_LISTENERS];
    /** set before both threads start; run() serves the two of them */
    private Thread notices;
    /** jobs the worker finished; the PC tests wait on it */
    volatile int handled;

    // The advertised group and subsequent changes use this same frozen session.
    static final int SESSION_VENT = 0, SESSION_STEPS = 1, SESSION_ENABLED = 2, SESSION_SHOWN = 3;
    private static final int SESSION_WORDS = 4;

    private DanpungCarControl(GalReceiver owner, String serviceName, int[] spec, int[] info, int[] session,
            int threshC, int[] seed, DanpungCcGuard state, Context app) {
        super(owner);
        receiver = owner;
        context = app;
        name = serviceName;
        layoutSpec = spec;
        layoutInfo = info;
        layout = DanpungCcProto.layoutId(spec);
        ventMask = session[SESSION_VENT];
        vent2StepMask = session[SESSION_STEPS];
        startSeatCaps = seed == null ? -1 : seed[DanpungAaClimateClient.SEAT_CAPS];
        startAmbientHalfC = seed == null ? DanpungAaClimateClient.AMBIENT_UNKNOWN : seed[DanpungAaClimateClient.AMBIENT_HALF_C];
        startThreshC = threshC;
        startVentSelection = ventMask >>> 4;
        guard = state;
        declarationBytes = (serviceName.length() - DanpungCcProto.MARK.length()) / 2;
        shownMask = session[SESSION_SHOWN];
        firstEnabled = enabledTold = shownMask & session[SESSION_ENABLED];
        observedLayout = observedLayout(shownMask, ventMask, seed == null);
        startedAt = clock();
        if (seed != null) {
            values = seed;
            valuesAt = startedAt;
        }
        deadline = startedAt + DanpungCcGuard.SETTLE_MS;
        lastLogGen = DanpungLog.on() ? DanpungLog.generation() : -1;
    }

    // The 8-bit seat selection already owns 18..25. Report MAX A/C separately
    // at bit 26 here only. firstEnabled and enabledTold keep the actual pair ID.
    static int observedLayout(int shown, int vent, boolean noSeed) {
        return (shown & DanpungCcProto.ALL) | ((vent & 255) << 18)
                | ((shown & (1 << DanpungCcProto.PAIR_MAX_AC)) != 0 ? 1 << 26 : 0)
                | (noSeed ? 1 << 30 : 0);
    }

    static int clampSeatC(int c) {
        return c < SEAT_C_MIN ? SEAT_C_MIN : c > SEAT_C_MAX ? SEAT_C_MAX : c;
    }

    static final String LAYOUT_FILE = "/data/nemesis/danpung-control/cc.layout";
    /** PC tests point this elsewhere; nothing in the product writes it. */
    static File layoutFile = new File(LAYOUT_FILE);

    /**
     * Reads cc.layout once per session start, including legacy v2 and migrated empty v3 layouts.
     * A single trailing LF/CRLF is optional. A missing, oversized or invalid file falls back to Preset 1.
     */
    static int[] layoutSpec() {
        File primary = layoutFile;
        if (primary == null || primary.getParentFile() == null) return DanpungCcProto.presetSpec(1);
        File dir = primary.getParentFile();
        int[] chosen = DanpungAaSide.splitLayout() ? layoutSpec(new File(dir, "cc.split")) : null;
        if (chosen == null) chosen = layoutSpec(primary);
        return chosen == null ? DanpungCcProto.presetSpec(1) : chosen;
    }

    private static int[] layoutSpec(File file) {
        FileInputStream in = null;
        try {
            if (file == null || !file.isFile() || !file.getCanonicalFile().equals(file.getAbsoluteFile())) return null;
            long length = file.length();
            if (length < 1 || length > 256) return null;
            byte[] raw = new byte[257];
            in = new FileInputStream(file);
            int total = 0;
            while (total < raw.length) {
                int r = in.read(raw, total, raw.length - total);
                if (r <= 0) break;
                total += r;
            }
            if (total < 1 || total > 256) return null;
            if (raw[total - 1] == 10) {
                total--;
                if (total > 0 && raw[total - 1] == 13) total--;
            }
            if (total < 1 || total > DanpungCcProto.MAX_SPEC_LENGTH) return null;
            int[] parsed = DAaBridge.controlLayout(raw, total);
            return parsed;
        } catch (Throwable unreadable) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { /* nothing to do */ }
        }
    }

    /** Preset number 1..7, or 0 when a valid custom layout is active. */
    static int layout() {
        return DanpungCcProto.layoutId(layoutSpec());
    }

    private static void setDiagSpec(int[] spec, int[] info) {
        if (info == null || info.length < DanpungCcProto.INFO_HEAD) {
            clearDiagSpec();
            return;
        }
        diagLayout = DanpungCcProto.layoutId(spec);
        diagLeftCount = info[DanpungCcProto.INFO_LEFT];
        diagRightCount = info[DanpungCcProto.INFO_RIGHT];
        diagCompact = DanpungCcProto.isCompactFan(spec) ? 1 : 0;
        diagSpecFp = info[DanpungCcProto.INFO_FP];
    }

    private static void clearDiagSpec() {
        diagLayout = 1;
        diagLeftCount = 0;
        diagRightCount = 0;
        diagCompact = 0;
        diagSpecFp = -1;
    }

    private static long clock() {
        return SystemClock.elapsedRealtime();
    }

    /** For the paths that must finish whatever happens. */
    private static long clockOr(long fallback) {
        try { return clock(); } catch (Throwable noClock) { return fallback; }
    }

    // ---- hooks ------------------------------------------------------------------------------------------------------

    /** End of GalReceiver.init(...): handle is its mNativeGalReceiver, context its mContext. */
    public static void start(GalReceiver receiver, long handle, Context context) {
        try {
            DanpungAaSide.bindReceiver(receiver);
            begin(receiver, handle, context);
        } catch (Throwable broken) {
            note(2, WHY_THREW, 0, 0, 0);
        }
    }

    private static void begin(GalReceiver receiver, long handle, Context context) {
        DanpungCarControl old;
        synchronized (GATE) {
            old = current;
            current = null;
            pausedReceiver = null;
        }
        if (old != null) {
            // Its stop hook never ran: never touch its native side again.
            try { old.end(false); } catch (Throwable ignored) { /* it is out of the way already or never will be */ }
        }
        try {
            if (handle != 0L) {
                DAaBridge.sessionStart(receiver);
                sinkSummary(receiver, 1);
            }
        } catch (Throwable ignored) {}
        checkDiagReset();
        boolean on = SystemProperties.getInt(KEY, 0) == 1
                && !"1.6".equals(SystemProperties.get(KEY_VERSION, "6.1"));
        File dir = null;
        try { if (context != null) dir = context.getFilesDir(); } catch (Throwable noFiles) { dir = null; }
        DanpungCcGuard guard = DanpungCcGuard.open(dir);
        if (on && receiver != null && handle != 0L && DanpungAaSide.climatePaused()) {
            // This decision also suppresses Hero in DanpungAaSide. Leave the startup guard untouched.
            diagLOk = diagLRef = diagTx5 = diagRx1 = diagDipo = 0;
            synchronized (GATE) { pausedReceiver = receiver; }
            try { SystemProperties.set(PROP_DIAG, "paused"); } catch (Throwable ignored) {}
            note(2, WHY_PAUSED, 0, 0, 0);
            return;
        }
        if (!on) {
            if (guard != null && guard.clear()) note(13, 3, 0, 0, 0);
            publishDiag(DIAG_OFF, 0);
            note(2, WHY_SETTING, 0, 0, 0);
            return;
        }
        if (receiver == null || handle == 0L) {
            if (guard == null || !guard.blocked()) publishDiag(DIAG_OFF, guard == null ? 0 : guard.count());
            note(2, WHY_RECEIVER, 0, 0, 0);
            return;
        }
        // A missing or disabled DAA cannot handle responses. Do not open an
        // endpoint or consume the startup guard in that case.
        int[] spec = DAaBridge.controlsReady(receiver) ? layoutSpec() : null;
        int[] info = DAaBridge.controlInfo(spec);
        if (info == null || info.length < DanpungCcProto.INFO_HEAD) {
            if (guard == null || !guard.blocked()) publishDiag(DIAG_OFF, guard == null ? 0 : guard.count());
            note(2, WHY_NAME, 0, 0, 0);
            return;
        }
        if (DanpungCcProto.isEmptyLayout(spec)) {
            diagLOk = diagLRef = diagTx5 = diagRx1 = diagDipo = 0;
            publishDiag(DIAG_OFF, guard == null ? 0 : guard.count(), spec, info);
            return;
        }
        if (guard == null) {
            publishDiag(DIAG_OFF, 0);
            note(2, WHY_STATE, 0, 0, 0);
            return;
        }
        int go = guard.begin();
        if ((go & DanpungCcGuard.CARRIED) != 0) note(13, 1, guard.count(), DanpungCcGuard.WHY_MARK, 0);
        if ((go & DanpungCcGuard.BLOCKED) != 0) {
            publishDiag(DIAG_GUARDED, guard.count());
            note(13, 2, guard.count(), 0, 0);
            note(2, WHY_GUARD, 0, 0, 0);
            return;
        }
        publishDiag(DIAG_OFF, guard.count());
        if ((go & DanpungCcGuard.UNWRITABLE) != 0) { note(2, WHY_STATE, 0, 0, 0); return; }
        int threshC = SEAT_C_DEFAULT;
        try { threshC = clampSeatC(SystemProperties.getInt(KEY_SEAT_C, SEAT_C_DEFAULT)); } catch (Throwable ignored) { threshC = SEAT_C_DEFAULT; }
        int[] seed = null;
        if (info[DanpungCcProto.INFO_SEED] != 0) {
            try {
                seed = DanpungAaClimateClient.exchange(context, DanpungAaClimateClient.READ, -1, null, START_READ_TIMEOUT_MS);
            } catch (Throwable ignored) { seed = null; }
            if (!DanpungCcProto.usable(seed)) seed = null;
        }
        // Resolve a selected smart wheel once. The group, subscriptions and commands
        // must keep using the same compiled spec even when the ambient value changes.
        int[] session = DAaBridge.controlSession(spec, seed, threshC);
        if ((spec[DanpungCcProto.SPEC_FLAGS] & DanpungCcProto.FLAG_USE_MAX_AC) != 0) {
            info = DAaBridge.controlInfo(spec);
            if (info == null || info.length < DanpungCcProto.INFO_HEAD) {
                guard.release();
                note(2, WHY_NAME, 0, 0, 0);
                return;
            }
        }
        String serviceName = null;
        if (session != null && session.length == SESSION_WORDS) {
            try {
                serviceName = DanpungCcProto.name(spec, session[SESSION_VENT], session[SESSION_STEPS], session[SESSION_ENABLED]);
            } catch (Throwable unbuilt) { serviceName = null; }
        }
        if (!DanpungCcProto.nameOk(serviceName)) {
            guard.release();
            note(2, WHY_NAME, 0, 0, 0);
            return;
        }
        DanpungCarControl made = new DanpungCarControl(receiver, serviceName, spec, info, session, threshC, seed, guard, context);
        boolean registered = false;
        try {
            registered = made.create(DanpungCcProto.SERVICE, handle);
        } finally {
            if (!registered) {
                // Not in the router's table, so nothing can reach it and the response will not carry it.
                made.discard();
                guard.release();
                note(2, WHY_REGISTER, 0, 0, 0);
            }
        }
        if (!registered) return;
        synchronized (GATE) {
            current = made;
        }
        Thread worker = new Thread(made, "danpung-cc");
        worker.setDaemon(true);
        made.notices = new Thread(made, "danpung-cc-evt");
        made.notices.setDaemon(true);
        worker.start();
        made.notices.start();
    }

    // Process totals are sampled at existing receiver boundaries. Compare
    // rows in the same PID only. A missing bridge does not imply zero errors.
    private static void sinkSummary(GalReceiver receiver, int event) {
        try {
            if (!DAaBridge.controlsReady(receiver)) return;
            long counts = DAaBridge.nativeSinkCounts();
            DanpungLane.metric("aa", "aasink v=1 ev=" + event + " kind=32789 ok="
                    + (counts >>> 32) + " fail=" + (counts & 0xffffffffL));
        } catch (Throwable unavailable) { /* diagnostic only */ }
    }

    /** GalReceiver.doStop, right after nativePrepareShutdown. */
    public static void stop(GalReceiver receiver) {
        DanpungAaSide.releaseReceiver(receiver);
        sinkSummary(receiver, 2);
        try { DAaBridge.sessionEnd(receiver); } catch (Throwable ignored) {}
        try {
            DanpungCarControl mine;
            synchronized (GATE) {
                if (receiver != null && receiver == pausedReceiver) {
                    pausedReceiver = null;
                    if ("paused".equals(SystemProperties.get(PROP_DIAG, ""))) SystemProperties.set(PROP_DIAG, "");
                    return;
                }
                mine = current;
                if (mine == null || mine.receiver != receiver) return;
                current = null;
            }
            mine.end(true);
        } catch (Throwable broken) { /* never into stock's shutdown */ }
    }

    /** Head of GalReceiver.unrecoverableErrorCallback(int). Only the guard looks at it. */
    public static void error(GalReceiver receiver, int status) {
        try {
            DanpungCarControl mine;
            synchronized (GATE) {
                mine = current;
            }
            if (mine == null || mine.receiver != receiver) return;
            long at;
            synchronized (mine.lock) {
                if (mine.destroyed) return;
                at = mine.declaredAt;
            }
            if (mine.guard.error(clock(), at)) mine.counted(DanpungCcGuard.WHY_ERROR, status);
        } catch (Throwable broken) { /* never into stock's error path */ }
    }

    /**
     * MainActivity.onResume (hook gpm-cc-resume): the AA screen is in front from here. Main
     * thread. Without stock's helper object or the video view the values are still read, but no operation passes gate().
     */
    public static void resumed(Activity activity, Object stock, View surface) {
        try {
            Object[] now = null;
            if (activity != null) {
                Method calling = null, camera = null;
                try {
                    if (stock != null) {
                        calling = stock.getClass().getMethod("isCalling");
                        camera = stock.getClass().getMethod("cy");
                    }
                } catch (Throwable otherStock) { calling = camera = null; }
                now = new Object[]{activity, stock, surface, calling, camera};
            }
            screen = now;
            wake();
        } catch (Throwable broken) { screen = null; }
    }

    /** MainActivity.onPause (hook gpm-cc-pause): from here nothing is read and nothing is written. Main thread. */
    public static void paused(Activity activity) {
        try {
            Object[] was = screen;
            if (was == null || was[0] != activity) return;
            screen = null;
            wake();
        } catch (Throwable broken) { screen = null; }
    }

    private static void wake() {
        DanpungCarControl mine;
        synchronized (GATE) {
            mine = current;
        }
        if (mine != null) synchronized (mine.lock) { mine.lock.notifyAll(); }
    }

    /** The AA Activity is resumed and not on its way out: values may be read. Any thread. */
    private static boolean front() {
        try {
            Object[] now = screen;
            return now != null && !((Activity) now[0]).isFinishing();
        } catch (Throwable gone) { return false; }
    }

    private static int gate() {
        try {
            Object[] now = screen;
            if (now == null || ((Activity) now[0]).isFinishing()) return 1;
            if (!((Activity) now[0]).hasWindowFocus()) return 2;
            View video = (View) now[2];
            if (video == null || !video.isShown() || video.getWindowVisibility() != View.VISIBLE) return 3;
            if (now[1] == null || now[3] == null || now[4] == null) return 6;
            if (!Boolean.FALSE.equals(((Method) now[3]).invoke(now[1]))) return 4;
            if (!Boolean.FALSE.equals(((Method) now[4]).invoke(now[1]))) return 5;
            return 0;
        } catch (Throwable unknown) { return 6; }
    }

    private static void checkDiagReset() {
        try {
            String prev = SystemProperties.get(PROP_DIAG, "");
            if (prev == null || prev.isEmpty()) {
                diagLastState = 0;
                diagLOk = 0;
                diagLRef = 0;
                diagTx5 = 0;
                diagRx1 = 0;
                diagDipo = 0;
                DanpungCarControl mine;
                synchronized (GATE) { mine = current; }
                if (mine != null && mine.seenDeclared) setDiagSpec(mine.layoutSpec, mine.layoutInfo);
                else clearDiagSpec();
            }
        } catch (Throwable ignored) { /* diagnostics only */ }
    }

    private static int clampDiag(int v, int max) {
        return v < 0 ? 0 : v > max ? max : v;
    }

    private static void publishDiag(int state, int fails) {
        publishDiag(state, fails, null, null);
    }

    private static void publishDiag(int state, int fails, int[] spec, int[] info) {
        try {
            checkDiagReset();
            if (spec != null) setDiagSpec(spec, info);
            int st = clampDiag(state, DIAG_GUARDED);
            int f = clampDiag(fails, DanpungCcGuard.LIMIT);
            int last = clampDiag(diagLastState, DIAG_ACTIVE);
            int ok = clampDiag(diagLOk, 99);
            int ref = clampDiag(diagLRef, 99);
            int tx = clampDiag(diagTx5, 999);
            int rx = clampDiag(diagRx1, 999);
            int dp = diagDipo == 1 || (diagDipo >= 10 && diagDipo <= 16) ? diagDipo : 0;
            int lay = diagLayout >= 0 && diagLayout <= 7 ? diagLayout : 1;
            String val = "v2;" + st + ";" + f + ";" + last + ";" + ok + ";" + ref
                    + ";" + tx + ";" + rx + ";" + dp + ";" + lay;
            int fp = diagSpecFp;
            if (fp >= 0 && fp < 1000000) {
                int lc = clampDiag(diagLeftCount, DanpungCcProto.MAX_LAYOUT_CONTROLS);
                int rc = clampDiag(diagRightCount, DanpungCcProto.MAX_LAYOUT_CONTROLS);
                int cf = diagCompact == 1 ? 1 : 0;
                val = val + ";" + lc + ";" + rc + ";" + cf + ";" + fp;
            }
            SystemProperties.set(PROP_DIAG, val);
        } catch (Throwable unavailable) { /* diagnostics only */ }
    }

    private void recordPeak(int st) {
        if (st >= DIAG_DECLARED && st <= DIAG_ACTIVE && st > sessionPeak) {
            sessionPeak = st;
            diagLastState = st;
        }
    }

    private int activeDiagState() {
        boolean isOpen, isSub;
        synchronized (lock) {
            if (destroyed) return DIAG_OFF;
            isOpen = open;
            isSub = subscribed;
        }
        if (guard.blocked()) return DIAG_GUARDED;
        if (!isOpen) return DIAG_DECLARED;
        return isSub ? DIAG_ACTIVE : DIAG_OPEN;
    }

    private void refreshDiag() {
        int st = activeDiagState();
        if (st != DIAG_OFF) publishDiag(st, guard.count());
    }

    private void counted(int why, int status) {
        if (guard.blocked()) publishDiag(DIAG_GUARDED, guard.count());
        else refreshDiag();
        note(13, 1, guard.count(), why, status < -255 ? -255 : status > 255 ? 255 : status);
        if (guard.blocked()) note(13, 2, guard.count(), 0, 0);
    }

    /** create() said no: free the native object nothing points at. */
    private void discard() {
        synchronized (lock) {
            if (destroyed) return;
            destroyed = true;
            lock.notifyAll();
            try { super.destroy(); } catch (Throwable ignored) { /* nothing more to free */ }
        }
    }

    /** The session is over. withNative false: the stop hook never ran, the native object is left alone. */
    private void end(boolean withNative) {
        long declared, since;
        boolean wasOpen;
        synchronized (lock) {
            if (destroyed) return;
            destroyed = true; // from here nothing is sent
            wasOpen = open;
            open = false;
            subscribed = false;
            for (int i = 0; i < QUEUE; i++) queue[i] = null;
            size = 0;
            eventCount = 0;
            declared = declaredAt;
            since = openedAt;
            lock.notifyAll();
            if (withNative) {
                try { super.destroy(); } catch (Throwable ignored) { /* stock goes on shutting down */ }
            }
        }
        long now = clockOr(Long.MAX_VALUE / 4);
        if (wasOpen) note(4, DanpungCcProto.SERVICE, seconds(now - since), 0, 0);
        if (!withNative) {
            guard.abandon();
            return;
        }
        int result = guard.stop(now, declared);
        if (result == DanpungCcGuard.CLEARED) note(13, 3, 0, 0, 0);
        boolean stillOn = true;
        try { stillOn = SystemProperties.getInt(KEY, 0) == 1 && !"1.6".equals(SystemProperties.get(KEY_VERSION, "6.1")); } catch (Throwable ignored) { stillOn = true; }
        if (!stillOn) publishDiag(DIAG_OFF, 0);
        else if (guard.blocked()) publishDiag(DIAG_GUARDED, guard.count());
        else publishDiag(DIAG_OFF, guard.count());
    }

    /** Stock's destroy() is public; anyone who calls it gets the guarded one. */
    public void destroy() {
        try {
            synchronized (GATE) {
                if (current == this) current = null;
            }
            end(true);
        } catch (Throwable broken) { /* nothing to add */ }
    }

    private static int seconds(long ms) {
        long s = ms / 1000L;
        return s < 0 ? 0 : s > 99999999L ? 99999999 : (int) s;
    }

    // ---- stock callbacks (any thread of the native library) --------------------------------------------------------

    protected String getServiceName() {
        try {
            synchronized (lock) {
                if (!destroyed && declaredAt < 0) {
                    declaredAt = clock();
                    deadline = declaredAt + DanpungCcGuard.SETTLE_MS;
                    event(E_DECLARED, declaredAt);
                }
            }
        } catch (Throwable ignored) { /* the name below is all stock needs */ }
        return name;
    }

    protected String[] getPackageWhitelist() {
        return NO_PACKAGES;
    }

    protected void onChannelOpened() {
        try {
            synchronized (lock) {
                if (destroyed) return;
                open = opened = true;
                openedAt = clock();
                event(E_OPENED, openedAt);
            }
        } catch (Throwable ignored) { /* never into the receive thread */ }
    }

    protected void onChannelClosed() {
        try {
            synchronized (lock) {
                if (destroyed || !open) return;
                open = false;
                channelGeneration++;
                subscribed = false;
                following = changed = false;
                java.util.Arrays.fill(queue, null);
                size = dropped = 0;
                event(E_CLOSED, clock() - openedAt);
            }
        } catch (Throwable ignored) { /* never into the receive thread */ }
    }

    /** Copy and queue, nothing else. Stock does not use the result. */
    protected int onMessage(byte[] message) {
        try {
            synchronized (lock) {
                if (destroyed || !open || message == null) return 0;
                if (message.length > MAX_MESSAGE || size == QUEUE) {
                    if (dropped++ == 0) droppedKind = kind(message);
                } else {
                    queue[(head + size++) % QUEUE] = message.clone();
                }
                lock.notifyAll();
            }
        } catch (Throwable ignored) { /* never into the receive thread */ }
        return 0;
    }

    /** under lock */
    private void event(int what, long at) {
        if (eventCount < events.length) {
            events[eventCount] = what;
            eventAt[eventCount++] = at;
        }
        lock.notifyAll();
    }

    private static int kind(byte[] message) {
        return message.length < 2 ? 0 : (message[0] & 255) << 8 | message[1] & 255;
    }

    /** Under lock. Open alone can describe a different channel by the time a read returns. */
    private boolean currentChannelLocked() {
        return !destroyed && open && workerGeneration == channelGeneration;
    }

    /** The one way out, including SET responses and late changes from the previous channel. */
    private boolean send(byte[] message) {
        synchronized (lock) {
            if (!currentChannelLocked() || message == null) return false;
            sendData(message);
            return true;
        }
    }

    // ---- worker -----------------------------------------------------------------------------------------------------

    /**
     * The second thread waits for DCore's change notice and wakes the worker, which alone reads, sends and writes. A
     * notice that was not taken yet covers everything after it, so a turning knob cannot pile up work.
     */
    private void waitForChanges() {
        boolean linked = false;
        try {
            while (true) {
                boolean go;
                synchronized (lock) {
                    while (!destroyed && (following ? changed : !linked)) lock.wait();
                    go = following && !destroyed;
                }
                if (!go) {
                    if (!linked) return;
                    linked = false;
                    DanpungAaClimateClient.stopWaiting();
                    continue;
                }
                linked = true;
                int seen = DanpungAaClimateClient.waitChange();
                if (seen == DanpungAaClimateClient.NO_NOTICES) return;
                synchronized (lock) {
                    if (seen == DanpungAaClimateClient.NO_LINK) following = false; // until the next good one-second read
                    else if (seen == DanpungAaClimateClient.CHANGED && following) {
                        changed = true;
                        changedAt = clock();
                        lock.notifyAll();
                    }
                }
            }
        } catch (Throwable ended) { /* the one-second read goes on */ }
    }

    private void follow(boolean on) {
        synchronized (lock) {
            if (on && !currentChannelLocked()) return;
            if (following == on) return;
            following = on;
            changed = false;
            lock.notifyAll();
        }
    }

    public void run() {
        if (Thread.currentThread() == notices) {
            waitForChanges();
            return;
        }
        try {
            int messagesSinceCar = 0;
            while (true) {
                byte[] message = null;
                int what = 0, lost = 0, lostKind = 0;
                long at = 0;
                boolean timer = false, declared = false, everOpened = false, car = false, logPoll = false;
                synchronized (lock) {
                    while (true) {
                        if (destroyed) return;
                        // Invalidate work independently of the bounded event log.
                        // The callbacks have already removed old incoming packets.
                        if (workerGeneration != channelGeneration) {
                            closed();
                            workerGeneration = channelGeneration;
                            if (open && (enabledTold < 0 || (shownMask & ~enabledTold) != 0)) carWake = 0;
                        }
                        if (eventCount > 0) {
                            what = events[0];
                            at = eventAt[0];
                            eventCount--;
                            System.arraycopy(events, 1, events, 0, eventCount);
                            System.arraycopy(eventAt, 1, eventAt, 0, eventCount);
                            break;
                        }
                        // Even a continuous stream of requests must leave a turn for a due poll or SET.
                        if (messagesSinceCar >= QUEUE && clock() >= carWake) {
                            car = true;
                            break;
                        }
                        if (dropped > 0) {
                            lost = dropped;
                            lostKind = droppedKind;
                            dropped = 0;
                            break;
                        }
                        if (size > 0) {
                            message = queue[head];
                            queue[head] = null;
                            head = (head + 1) % QUEUE;
                            size--;
                            break;
                        }
                        long now = clock();
                        if (deadline >= 0 && now >= deadline) {
                            deadline = -1;
                            timer = true;
                            declared = declaredAt >= 0;
                            everOpened = opened;
                            break;
                        }
                        // The car part: its time has come, the car changed, or the AA screen came to the front or left it.
                        if (now >= carWake || changed && wasFront || front() != wasFront) {
                            car = true;
                            break;
                        }
                        if (declaredAt >= 0 && (lastLogCheckAt < 0 || now - lastLogCheckAt >= 2000L)) {
                            lastLogCheckAt = now;
                            logPoll = true;
                            break;
                        }
                        long until = deadline >= 0 && deadline < carWake ? deadline : carWake;
                        if (until == NEVER) lock.wait(declaredAt >= 0 ? 2000L : 0L);
                        else lock.wait(Math.max(1L, Math.min(until - now, 1000L)));
                    }
                    if (what == E_OPENED) at = declaredAt < 0 ? -1 : at - declaredAt;
                }
                try {
                    checkLogReplay();
                    if (what != 0) happened(what, at);
                    else if (lost > 0) note(12, lostKind, lost, BAD_DROPPED, 0);
                    else if (message != null) message(message);
                    else if (timer) settled(declared, everOpened);
                    else if (car) car();
                } catch (Throwable broken) {
                    if (car) stumbled();
                    note(12, message == null ? 0 : kind(message), message == null ? 0 : message.length, BAD_THREW, 0);
                }
                if (car) messagesSinceCar = 0;
                else if ((message != null || lost > 0) && messagesSinceCar < QUEUE) messagesSinceCar++;
                if (!logPoll) handled++;
            }
        } catch (Throwable ended) {
            /* The endpoint stays registered and silent until the stop hook. */
        } finally {
            closed();
        }
    }

    private void observeLayout() {
        synchronized (GATE) {
            if (current != this || enabledTold < 0) return;
            WirelessPolicy.buttons(13, observedLayout, firstEnabled, enabledTold);
        }
    }

    private void happened(int what, long value) {
        synchronized (lock) {
            if (destroyed) return;
        }
        if (what == E_DECLARED) {
            guard.declared();
            synchronized (lock) {
                if (destroyed) return;
            }
            seenDeclared = true;
            observeLayout();
            checkDiagReset();
            setDiagSpec(layoutSpec, layoutInfo);
            diagLOk = 0;
            diagLRef = 0;
            diagTx5 = 0;
            diagRx1 = 0;
            diagDipo = 0;
            int st = activeDiagState();
            recordPeak(st == DIAG_GUARDED ? DIAG_DECLARED : st);
            if (!guard.blocked() && st != DIAG_OFF) publishDiag(st, guard.count());
            seenListen = false;
            seenListenN = 0;
            seenListenOk = 0;
            seenListenRef = 0;
            seenListenBytes = 0;
            syncLogGen();
            note(1, DanpungCcProto.SERVICE, declarationBytes, layoutInfo[DanpungCcProto.INFO_CONFIGS], layout);
            noteSeatChoice();
        } else if (what == E_OPENED) {
            if (enabledTold < 0 || (shownMask & ~enabledTold) != 0) carWake = 0;
            checkDiagReset();
            recordPeak(DIAG_OPEN);
            int st = activeDiagState();
            if (!guard.blocked() && st != DIAG_OFF) publishDiag(st, guard.count());
            seenOpen = true;
            seenOpenMs = value < 0 ? -1 : value > 99999999L ? 99999999 : (int) value;
            syncLogGen();
            note(3, DanpungCcProto.SERVICE, seenOpenMs, 0, 0);
        } else {
            seenOpen = false;
            seenListen = false;
            seenListenN = 0;
            seenListenOk = 0;
            seenListenRef = 0;
            seenListenBytes = 0;
            diagLOk = 0;
            diagLRef = 0;
            int st = activeDiagState();
            if (!guard.blocked() && st != DIAG_OFF) publishDiag(st, guard.count());
            note(4, DanpungCcProto.SERVICE, seconds(value), 0, 0);
        }
    }

    private void settleIfDue(long now) {
        long declared;
        synchronized (lock) {
            if (destroyed) return;
            declared = declaredAt;
            if (deadline >= 0 && now >= deadline) deadline = -1;
        }
        if (guard.settleIfDue(now, startedAt, declared)) {
            int st = activeDiagState();
            if (!guard.blocked() && declared >= 0 && st != DIAG_OFF) publishDiag(st, guard.count());
            note(13, 3, 0, 0, 0);
        }
    }

    /** 20 s after the declaration, or after the start when nothing was declared. */
    private void settled(boolean declared, boolean everOpened) {
        synchronized (lock) { if (destroyed) return; }
        boolean cleared = guard.settled(declared);
        int st = activeDiagState();
        if (declared && !guard.blocked() && st != DIAG_OFF) publishDiag(st, guard.count());
        if (declared && !everOpened) note(14, NO_CHANNEL_S, 0, 0, 0);
        if (cleared) note(13, 3, 0, 0, 0);
    }

    private void message(byte[] m) {
        int kind = kind(m);
        if (m.length < 2) note(12, 0, m.length, BAD_BODY, 0);
        else if (kind == DanpungCcProto.LISTEN_REQUEST) listen(m);
        else if (kind == DanpungCcProto.SET_REQUEST) set(m);
        else if (kind == DanpungCcProto.ACTION) {
            int action = DanpungCcProto.action(m);
            if (action < 0) note(12, kind, m.length, BAD_BODY, 0);
            else note(10, action > 9999 ? 9999 : action, 0, 0, 0);
        } else note(12, kind, m.length, BAD_KIND, 0);
    }

    private void syncLogGen() {
        if (DanpungLog.on()) lastLogGen = DanpungLog.generation();
    }

    private void noteSeatChoice() {
        int caps = startSeatCaps < -1 ? -1 : startSeatCaps > 65535 ? 65535 : startSeatCaps;
        int amb = startAmbientHalfC < -9999 ? -9999 : startAmbientHalfC > 9999 ? 9999 : startAmbientHalfC;
        note(17, startVentSelection, caps, amb, startThreshC);
    }

    /** When logging turns off->on mid-session, emit the active session's ev=1, 17, 3, 5, 6 handshake once. */
    private void checkLogReplay() {
        if (!DanpungLog.on()) return;
        int g = DanpungLog.generation();
        if (g == lastLogGen) return;
        lastLogGen = g;
        readingTold = -1;
        lastRange = lastDirectionReason = -1;
        if (seenDeclared) {
            note(1, DanpungCcProto.SERVICE, declarationBytes, layoutInfo[DanpungCcProto.INFO_CONFIGS], layout);
            noteSeatChoice();
        }
        if (seenOpen) note(3, DanpungCcProto.SERVICE, seenOpenMs, 0, 0);
        if (seenListen) {
            note(5, seenListenN, seenListenOk, seenListenRef, seenListenBytes);
            for (int i = 0; i < 4 * seenListenN; i += 4)
                note(6, seenListenItems[i], seenListenItems[i + 1], seenListenItems[i + 2], seenListenItems[i + 3]);
        }
    }

    /** Worker-owned tables retain the last successful delivery across incremental subscriptions. */
    private boolean rememberProperty(int pair, byte[] source, int from, int to) {
        int size = to - from;
        if (heardAs[pair] == null) {
            heardPair[heardCount++] = pair;
            heardMask |= 1 << pair;
            toldLevel[pair] = UNSEEN;
        } else if (heardAs[pair].length == size) {
            int j = 0;
            while (j < size && heardAs[pair][j] == source[from + j]) j++;
            if (j == size) return true;
        }
        heardAs[pair] = java.util.Arrays.copyOfRange(source, from, to);
        return false;
    }

    /** Keep a bounded diagnostic snapshot, including changes to a previous result. */
    private void rememberListener(int property, int area, int areaBits, int status) {
        int i = 0;
        for (; i < 4 * seenListenN; i += 4) {
            if (property >= 0 && seenListenItems[i] == property && seenListenItems[i + 1] == area
                    && seenListenItems[i + 2] == areaBits) {
                if (seenListenItems[i + 3] == DanpungCcProto.OK) seenListenOk--;
                break;
            }
        }
        if (i == seenListenItems.length) return;
        if (i == 4 * seenListenN) seenListenN++;
        seenListenItems[i] = property;
        seenListenItems[i + 1] = area;
        seenListenItems[i + 2] = areaBits;
        seenListenItems[i + 3] = status;
        if (status == DanpungCcProto.OK) seenListenOk++;
    }

    /** ACKs are immediate. Only a repeated batch on this channel may defer its values.
     * A loop on this receiver may ask the next connection to pause climate once. */
    private boolean deferBatch(int mask, boolean same, boolean accepted, long now) {
        int kind = (same ? 1 : 0) | (accepted ? 2 : 0);
        int action = DAaBridge.controlRefresh(kind, mask, shownMask, enabledTold, now, timers);
        if (action < 0) return false;
        if ((action & PAUSE) != 0) {
            boolean active, armed;
            synchronized (GATE) {
                active = current == this;
                armed = active && DanpungAaSide.requestPause(now);
            }
            if (active) note(13, armed ? 6 : 7, 4, timers[SPAN], seconds(now - startedAt));
        }
        if ((action & FIRST_DEFER) != 0)
            note(13, 4, Integer.bitCount(mask), timers[GAP], seconds(now - startedAt));
        return (action & DEFER) != 0;
    }

    private void refreshIfDue(long now) {
        if (timers[DEFERRED] == 0) return;
        int due = DAaBridge.controlRefresh(DUE, 0, shownMask, enabledTold, now, timers);
        if (due <= 0) return;
        forceMask |= due;
        note(13, 5, timers[BATCH_COUNT], Integer.bitCount(due), seconds(now - startedAt));
    }

    private void resetLock() {
        timers[LOCK_AT] = timers[LOCK_AT + 1] = 0;
    }

    /** 0x8003: every declared property and area (including bits==0 property-scoped subscriptions) is accepted and merged into active listeners. */
    private void listen(byte[] m) {
        byte[] reply = DanpungCcProto.subscribe(m, layoutSpec, subscriptions);
        int n = subscriptions[0];
        if (reply == null || n < 0 || n > MAX_LISTENERS) {
            note(12, DanpungCcProto.LISTEN_REQUEST, m.length, n == -2 ? BAD_COUNT : BAD_BODY, 0);
            return;
        }
        int accepted = subscriptions[1], canonicalSeen = subscriptions[DanpungCcProto.LISTEN_PLAN];
        boolean same = true;
        seenListen = true;
        seenListenBytes = Math.min(99999999, seenListenBytes + (m.length - 2));
        syncLogGen();
        note(5, n, accepted, n - accepted, m.length - 2);
        int row = DanpungCcProto.LISTEN_HEADER;
        for (int i = 0; i < n; i++, row += DanpungCcProto.LISTEN_WORDS) {
            int property = id(subscriptions[row]), area = subscriptions[row + 1];
            int rawBits = subscriptions[row + 2], mask = subscriptions[row + 3];
            int status = mask == 0 ? DanpungCcProto.LISTENER_FAILED : DanpungCcProto.OK;
            rememberListener(property, area, bits(rawBits), status);
            note(6, property, area, bits(rawBits), status);
        }
        row = DanpungCcProto.LISTEN_PLAN + 1;
        for (int left = Integer.bitCount(canonicalSeen); left > 0; left--, row += 3) {
            int pair = subscriptions[row], from = subscriptions[row + 1];
            byte[] source = from < 0 ? DanpungCcProto.property(pair, ventMask) : m;
            if (source == null) return;
            same &= rememberProperty(pair, source, Math.max(from, 0), from < 0 ? source.length : subscriptions[row + 2]);
        }
        seenListenRef = seenListenN - seenListenOk;
        boolean nowOpen;
        synchronized (lock) {
            if (destroyed) return;
            nowOpen = currentChannelLocked();
            if (nowOpen) subscribed = heardCount > 0;
        }
        if (nowOpen) {
            checkDiagReset();
            diagLOk = clampDiag(heardCount, 99);
            diagLRef = clampDiag(diagLRef + (n - accepted), 99);
            recordPeak(heardCount > 0 ? DIAG_ACTIVE : DIAG_OPEN);
            if (!guard.blocked()) publishDiag(activeDiagState(), guard.count());
        }
        if (!send(reply)) return;
        if (heardCount == 0) {
            resetLock();
            if (setCount == 0) carWake = NEVER;
            return;
        }
        if (canonicalSeen == 0) return;
        long now = clock();
        if (deferBatch(canonicalSeen, same, accepted == n, now)) return;
        forceMask |= canonicalSeen;
        int[] snap = read(true);
        long after = clock();
        if (snap == null) unavailable(values == null || after - valuesAt > STALE_MS);
        else follow(wasFront);
        readAt = after + READ_MS;
        if (snap == null && values != null) readAt = Math.min(readAt, valuesAt + STALE_MS + 1L);
        carWake = setCount > 0 && carWake < readAt ? carWake : readAt;
    }

    /**
     * 0x8001: what can be refused without the car is refused here (-26); the rest waits its turn in the queue of four
     * and is carried out by work().
     */
    private void set(byte[] m) {
        int[] parsed = new int[DanpungCcProto.QUEUED_WORDS];
        parsed[DanpungCcProto.S_HEAD] = setHead;
        parsed[DanpungCcProto.S_COUNT] = setCount;
        parsed[DanpungCcProto.S_ACTIVE] = command[PHASE] == 0 && command[OPERATIONS] == 0 ? 0 : 1;
        System.arraycopy(setPair, 0, parsed, DanpungCcProto.S_SLOTS, SETS);
        if (!DAaBridge.controlSet(m, layoutSpec, ventMask, vent2StepMask, parsed)) {
            note(12, DanpungCcProto.SET_REQUEST, m.length, BAD_BODY, 0);
            return;
        }
        checkDiagReset();
        diagRx1 = clampDiag(diagRx1 + 1, 999);
        refreshDiag();
        if (ordinal >= 99999999) ordinal = 0;
        int number = ++ordinal;
        note(8, id(parsed[DanpungCcProto.S_PROPERTY_ID]), bits(parsed[DanpungCcProto.S_BITS]),
                parsed[DanpungCcProto.S_SHOWN], number);
        int why = parsed[DanpungCcProto.S_REASON];
        if ((why == R_DONE || why == R_FULL) && !front()) why = R_BACK;
        if (why != R_DONE) {
            if (send(DanpungCcProto.setResponse(m, parsed, DanpungCcProto.SET_FAILED))) note(9, number, DanpungCcProto.SET_FAILED, 0, why);
            return;
        }
        int at = parsed[DanpungCcProto.S_DEST];
        if (parsed[DanpungCcProto.S_REPLACE] != 0) {
            if (send(DanpungCcProto.setResponse(setMessage[at], setParsed[at], DanpungCcProto.OK)))
                note(9, setNumber[at], DanpungCcProto.OK, 0, R_SUPERSEDED);
        } else {
            if (++setCount == 1) carWake = 0;
        }
        setMessage[at] = m;
        setParsed[at] = parsed;
        setPair[at] = parsed[DanpungCcProto.S_PAIR];
        setNumber[at] = number;
    }

    /** One turn of the car part: what is due now, and when the worker should come back (carWake). */
    private void car() {
        long now = clock();
        settleIfDue(now);
        boolean inFront = front(), cameBack = inFront && !wasFront, up;
        // Both reasons this turn was taken are settled first, so that a throw below cannot bring it straight back.
        wasFront = inFront;
        carWake = now + READ_MS;
        long noticed;
        synchronized (lock) {
            up = currentChannelLocked();
            noticed = changed && inFront ? changedAt : -1L;
            changed = false;
            lock.notifyAll();
        }
        if (!up) {
            closed();
            return;
        }
        if (!inFront) {
            resetLock();
            follow(false);
            while (setCount > 0) done(DanpungCcProto.SET_FAILED, R_BACK, now);
        }
        // A phone may wait for the first enabled group before subscribing when any shown control started disabled.
        if (heardCount == 0 && !(inFront && (enabledTold < 0 || (shownMask & ~enabledTold) != 0))) {
            if (inFront && setCount > 0) carWake = work(now);
            else carWake = NEVER;
            return;
        }
        if (cameBack) {
            resetLock();
            readAt = now;
        }
        if (inFront && setCount > 0) {
            if (noticed >= 0 && command[PHASE] == 0) read(false);
            carWake = work(now);
        } else {
            sentMask = 0;
            if (now >= readAt) {
                if (read(true) != null) follow(inFront && heardCount > 0);
                readAt = now + READ_MS;
            } else if (noticed >= 0) read(false);
            if (sentMask != 0)
                note(15, 2, noticed < 0 ? -1 : (int) Math.min(99999L, clock() - noticed), sentMask, Integer.bitCount(sentMask));
            carWake = readAt;
        }
        if (values != null && clock() - valuesAt > STALE_MS) unavailable(true);
    }

    /**
     * The car part threw. Its next turn is a second away (car() settled that first). A request that was being carried
     * out is answered -26 and dropped, so that it cannot be the thing that throws every second; nothing is retried.
     */
    private void stumbled() {
        try {
            if (setCount > 0) done(DanpungCcProto.SET_FAILED, R_THREW, clockOr(0L));
        } catch (Throwable again) {
            setHead = setCount = 0;
            finishSet(COMPLETE, 0, 0, R_THREW, clockOr(0L));
        }
        carWake = heardCount == 0 && setCount == 0 ? NEVER : clockOr(0L) + READ_MS;
    }

    /** The channel is closed or the session over: nothing is owed to the phone any more. */
    private void closed() {
        java.util.Arrays.fill(heardAs, null);
        heardCount = heardMask = 0;
        previousDriver = -1;
        lastSnapshot = null;
        for (int i = 0; i < SETS; i++) {
            setMessage[i] = null;
            setParsed[i] = null;
        }
        setHead = setCount = 0;
        finishSet(DISCONNECT, 0, 0, 0, clockOr(0L));
        values = null;
        readFailed = false;
        java.util.Arrays.fill(timers, 0, CHANNEL_WORDS, 0);
        forceMask = 0;
        readingTold = -1;
        // A phone that opens the channel again starts from the declaration or from the last group it was sent; if one
        // was sent, the next read sends the group again whatever it holds.
        if (groupSent) enabledTold = -1;
        carWake = NEVER;
        follow(false);
    }

    /**
     * Operation 0. A usable reply is kept and told to the phone; anything else is one line and null. group false: a read
     * between two one-second reads, which may only give buttons back.
     */
    private int[] read(boolean group) {
        int[] why = {DanpungAaClimateClient.FAIL_IO, -1};
        int[] reply = null;
        try {
            reply = DanpungAaClimateClient.exchange(context, DanpungAaClimateClient.READ, -1, why);
        } catch (RuntimeException gone) { reply = null; }
        synchronized (lock) {
            if (!currentChannelLocked()) return null;
        }
        if (DanpungCcProto.usable(reply)) {
            readFailed = false;
            values = reply;
            valuesAt = clock();
            reading(1, 0, 0, why[1]);
            tell(reply, group);
            return reply;
        }
        follow(false);
        readFailed = true;
        resetLock();
        if (reply == null) reading(0, why[0] == DanpungAaClimateClient.FAIL_NONE ? DanpungAaClimateClient.FAIL_IO : why[0], 0, why[1]);
        else if (reply.length != DanpungAaClimateClient.REPLY_WORDS) reading(0, NO_LENGTH, 0, why[1]);
        else reading(0, NO_ANSWER, reply[DanpungAaClimateClient.STATUS] == 3 ? reason(reply) : 0, why[1]);
        return null;
    }

    /** DiPO's reason word of a status 3 reply, 0..15 (AaClimateMap.WHY_*). */
    private static int reason(int[] reply) {
        int word = reply[1];
        return word < 0 || word > 15 ? 0 : word;
    }

    /**
     * "aactl ev=15", only when it changes: a 1 values are read, 0 they are not; b why not; c DiPO's reason; d the peer
     * check. car() adds a 2 for values that changed without a tap: b ms from the notice to the last send, -1 without a
     * notice; c the controls (bit = pair); d their number.
     */
    private void reading(int live, int why, int step, int peer) {
        int key = live << 16 | why << 8 | step;
        if (key == readingTold) return;
        readingTold = key;
        if (live == 1) {
            checkDiagReset();
            diagDipo = 1;
            refreshDiag();
        } else if (why >= 10 && why <= 16) {
            checkDiagReset();
            diagDipo = why;
            refreshDiag();
        }
        note(15, live, why, step, peer < -1 || peer > 7 ? -1 : peer);
    }

    private int pendingMask() {
        int pending = 0;
        for (int k = 0; k < setCount; k++)
            pending |= 1 << setPair[(setHead + k) % SETS];
        return pending;
    }

    /** One snapshot drives both the visible values and the enabled mask. Retrying or
     * suppressing a pending update remains independent for each subscription. */
    private int prepareDisplay(int[] s) {
        if (lastSnapshot != null && previousDriver == snapshotDriver && java.util.Arrays.equals(lastSnapshot, s))
            return lastEnabled;
        lastSnapshot = null;
        lastEnabled = DAaBridge.controlSnapshot(s[DanpungAaClimateClient.CAN_WRITE], s,
                ventMask, vent2StepMask, previousDriver, displayed);
        if (lastEnabled >= 0) {
            lastSnapshot = s;
            snapshotDriver = previousDriver;
        }
        return lastEnabled;
    }

    private void countSent(int sent) {
        if (sent == 0) return;
        checkDiagReset();
        diagTx5 = clampDiag(diagTx5 + sent, 999);
        refreshDiag();
    }

    private void explainControls(int[] s) {
        if (!DanpungLog.metrics()) return;
        if (s == null && DAaBridge.controlSnapshot(0, null, ventMask, vent2StepMask, -1, displayed) < 0) return;
        int profile = displayed[SLOTS];
        if (lastRange != profile) {
            lastRange = profile;
            note(19, displayed[SLOTS + 2], profile, displayed[SLOTS + 3], displayed[SLOTS + 4]);
        }
        if ((shownMask & (1 << DanpungCcProto.PAIR_DIRECTION)) == 0) return;
        int reason = displayed[SLOTS + 1];
        if (reason == lastDirectionReason) return;
        lastDirectionReason = reason;
        note(18, reason, s == null ? -1 : s[DanpungAaClimateClient.VENT_MODE],
                s == null ? -1 : s[DanpungAaClimateClient.AUTO],
                s == null ? -1 : s[DanpungAaClimateClient.CAN_WRITE]);
    }

    /** d-aa supplies kind, wire value, status, delivered level and log value per slot.
     * Commit only the successful prefix, in the receiver's subscription order. */
    private boolean publishReadings(boolean live, boolean expired) {
        if (heardMask == 0) return true;
        int mask = DAaBridge.controlChanges(displayed, toldLevel, live ? 1 : expired ? 2 : 0,
                heardMask, pendingMask(), forceMask, changes);
        if (mask < 0) return false;
        int sent = 0;
        for (int i = 0; i < heardCount; i++) {
            int pair = heardPair[i], bit = 1 << pair;
            if ((mask & bit) == 0) continue;
            byte[] property = heardAs[pair];
            int row = pair * CHANGE_WORDS, status = changes[row + 2];
            if (!send(DanpungCcProto.changeEvent(property, 0, property.length,
                    changes[row], changes[row + 1], status))) {
                countSent(sent);
                return false;
            }
            sent++;
            if ((forceMask & bit) == 0 && toldLevel[pair] != UNSEEN) sentMask |= bit;
            forceMask &= ~bit;
            toldLevel[pair] = changes[row + 3];
            if (pair == 0) previousDriver = toldLevel[pair];
            note(7, DanpungCcProto.propertyId(pair, ventMask), DanpungCcProto.areaBits(pair),
                    changes[row + 4], status);
        }
        countSent(sent);
        return true;
    }

    /** 0x8005 changes precede a possible 0x8007 group update. */
    private void tell(int[] s, boolean group) {
        refreshIfDue(clock());
        int allowed = prepareDisplay(s);
        DAaBridge.controlWork(OBSERVE_SET, 0, 0, ventMask, vent2StepMask, clock(), valuesAt,
                allowed < 0 ? null : s, pendingMask(), command);
        if (allowed < 0 || !publishReadings(true, false)) return;
        explainControls(s);
        // Never send 0x8007 while the AA Activity is not in front (wireless auto-connect / transient background).
        if (!front()) { resetLock(); return; }
        int mask = DAaBridge.controlRefresh(group ? PERIODIC : ENABLE_ONLY, allowed,
                shownMask, enabledTold, clock(), timers);
        if (mask == OBSERVE) observeLayout();
        if (mask < 0) return;
        byte[] update = DanpungCcProto.groupUpdate(layoutSpec, mask, ventMask);
        if (send(update)) {
            enabledTold = mask;
            observeLayout();
            groupSent = true;
            int mode = s[DanpungAaClimateClient.CAN_WRITE];
            note(11, mode < 0 || mode > 9 ? -1 : mode, mask, 0, 0);
        }
    }

    /** A failed incremental LISTEN must not withdraw other fresh values. New controls without a
     * reading remain unavailable. Read-only capabilities do not require the daemon. */
    private void unavailable(boolean expired) {
        if (expired) {
            values = lastSnapshot = null;
            explainControls(null);
        }
        resetLock();
        publishReadings(false, expired);
    }

    /** Rust chooses the next action from one immutable snapshot. Java owns the clock,
     * actual reads and writes, and all foreground and channel checks. */
    private long work(long now) {
        int pair = setPair[setHead], target = setParsed[setHead][DanpungCcProto.S_TARGET];
        int action = DAaBridge.controlWork(CACHE, pair, target, ventMask, vent2StepMask,
                now, valuesAt, readFailed ? null : values, 0, command);
        if (action == NEED_READ) {
            int[] reply = read(true);
            // A close during the read retires this request. It is not a
            // failed SET on the next channel and has no response there.
            synchronized (lock) {
                if (!currentChannelLocked()) return NEVER;
            }
            action = DAaBridge.controlWork(READ_BACK, pair, target, ventMask, vent2StepMask,
                    now, valuesAt, reply, 0, command);
        }
        // At most one retry after a status-2 correction of a stale cached plan.
        for (int attempt = 0; action == WRITE && attempt < 2; attempt++) {
            int gate = gate();
            if (gate != 0) return done(DanpungCcProto.SET_FAILED, R_GATE + gate, now);
            int op = command[DanpungCcProto.STEP_OP], expected = command[DanpungCcProto.STEP_EXPECTED];
            int[] failed = {DanpungAaClimateClient.FAIL_IO, -1};
            int[] answer;
            // Authorize each dispatch, including the status-2 retry. Do not
            // hold the callback lock during a blocking exchange.
            synchronized (lock) {
                if (!currentChannelLocked()) return NEVER;
            }
            try {
                answer = DanpungAaClimateClient.exchange(context, op, expected, failed);
            } catch (RuntimeException gone) { answer = null; }
            now = clock();
            command[SAID] = 0;
            action = DAaBridge.controlWork(ANSWER, pair, target, ventMask, vent2StepMask,
                    now, valuesAt, answer, failed[0], command);
            if (command[SAID] != 0) note(16, setNumber[setHead], op, expected, command[SAID]);
            if (command[SAID] == 2) {
                readFailed = false;
                values = answer;
                valuesAt = now;
                tell(answer, true);
            }
        }
        if (action == WAIT) return now + command[DELAY];
        if (action < 0) action = R_NOT_SENT;
        return done(action == R_DONE ? DanpungCcProto.OK : DanpungCcProto.SET_FAILED, action, now);
    }

    private void finishSet(int stage, int pair, int target, int status, long now) {
        DAaBridge.controlWork(stage, pair, target, ventMask, vent2StepMask, now, 0, null, status, command);
    }

    /** Answers the oldest set request and takes it off the queue; flushes 0x8005 before 0x8002 if no newer set is queued for pair. */
    private long done(int status, int why, long now) {
        int at = setHead;
        byte[] msg = setMessage[at];
        int[] parsed = setParsed[at];
        int pair = setPair[at], number = setNumber[at], ops = command[OPERATIONS];
        finishSet(COMPLETE, pair, parsed[DanpungCcProto.S_TARGET], status, now);
        setMessage[at] = null;
        setParsed[at] = null;
        setHead = (setHead + 1) % SETS;
        setCount--;
        if (!readFailed && values != null && (pendingMask() & (1 << pair)) == 0) tell(values, true);
        if (send(DanpungCcProto.setResponse(msg, parsed, status))) note(9, number, status, ops, why);
        readAt = now + READ_MS;
        if (heardCount == 0) return setCount > 0 ? 0 : NEVER;
        return setCount > 0 ? 0 : readAt;
    }

    private static int id(int property) {
        return property < 0 ? -1 : property;
    }

    private static int bits(int area) {
        return area < 0 ? -1 : area;
    }

    /** One line. a, b: -1 and up; c: -9999 and up; d: -255 and up. Written only while logging is on. */
    private static void note(int ev, int a, int b, int c, int d) {
        try {
            if (!DanpungLog.metrics()) return;
            int n;
            synchronized (GATE) {
                if (seq >= 99999999) seq = 0;
                n = ++seq;
            }
            DanpungLane.metric("aa", "aactl v=1 seq=" + n + " ev=" + ev + " a=" + Math.max(a, -1) + " b=" + Math.max(b, -255)
                    + " c=" + Math.max(c, -9999) + " d=" + Math.max(d, -255));
        } catch (Throwable diagnosticsOnly) { /* never into the session */ }
    }
}
