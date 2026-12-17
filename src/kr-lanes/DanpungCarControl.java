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

public final class DanpungCarControl extends VendorExtensionBase implements Runnable {
    static final String KEY = "persist.danpung.aa.climate", PROP_DIAG = "sys.danpung.aaclimate",
            KEY_VERSION = "persist.danpung.aa.version", KEY_SEAT_C = "persist.danpung.aa.seat_c";
    static final int SEAT_C_DEFAULT = 18, SEAT_C_MIN = 0, SEAT_C_MAX = 35, START_READ_TIMEOUT_MS = 350;
    static final int DIAG_OFF = 0, DIAG_DECLARED = 1, DIAG_OPEN = 2, DIAG_ACTIVE = 3, DIAG_GUARDED = 4;
    static final int QUEUE = 16, MAX_MESSAGE = 8192, MAX_LISTENERS = 64, NO_CHANNEL_S = 20;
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
    // operation; 11 DiPO refused before it could send; 12 the car kept the old value for CONFIRM_MS; 13 the car showed
    // another value; 14 the operations of one request are used up; 15 this code threw while it carried the request
    // out; 16 superseded by a newer set request for the same pair before dispatch; 21..26 a gate of this side, 20 + the
    // number gate() gives (1 Activity gone, 2 no window focus, 3 video view not shown, 4 call, 5 camera view, 6 stock could not be asked)
    static final int R_DONE = 0, R_UNDECLARED = 1, R_KIND = 2, R_RANGE = 3, R_FULL = 4, R_BACK = 5, R_READ = 6,
            R_NOT_SENT = 10, R_REFUSED = 11, R_UNCONFIRMED = 12, R_OTHER = 13, R_LIMIT = 14, R_THREW = 15,
            R_SUPERSEDED = 16, R_GATE = 20;
    // "aactl ev=15" b, why no value could be read: 1 the AA screen is not in front, 10..14 DanpungAaClimateClient.FAIL_*,
    // 15 a reply of another length, 16 DiPO answered with status 3 (c: its reason word)
    static final int NO_FRONT = 1, NO_LENGTH = 15, NO_ANSWER = 16;
    static final int SETS = 4;
    static final long READ_MS = 1000L, STALE_MS = 2500L, CONFIRM_MS = 3000L;
    // An AA UI can subscribe again while the same channel and its subscriptions remain live.
    private static final long REPEAT_GAP_MS = 4000L, QUIET_MS = 3000L, MAX_DEFER_MS = 8000L;
    static final long[] CONFIRM_POLL_MS = {60L, 60L, 80L, 120L, 200L};
    private static final long NEVER = Long.MAX_VALUE;
    private static final int PLAN = 0, CONFIRM = 1;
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
    private final int[] layoutSpec;
    private final int layout, declarationBytes, shownMask, ventMask, vent2StepMask, startSeatCaps, startAmbientHalfC, startThreshC, startVentSelection;
    private final DanpungCcGuard guard;
    private final long startedAt;
    // ---- under lock ----
    private boolean destroyed, open, opened, subscribed;
    private long declaredAt = -1, openedAt, deadline;
    private final byte[][] queue = new byte[QUEUE][];
    private int head, size, dropped, droppedKind;
    private final int[] events = new int[8];
    private final long[] eventAt = new long[8];
    private int eventCount;
    // ---- worker thread only ----
    /** what the phone listens to: the declared pair and the property bytes as the phone wrote them */
    private int[] heardPair = new int[0];
    private byte[][] heardAs = new byte[0][];
    /** what the phone was last told about each of them: AVAILABLE with a level, or UNAVAILABLE */
    private int[] toldStatus = new int[0], toldLevel = new int[0];
    private int ordinal;
    /** the last usable reply and when it was read; null while the phone is told "unavailable" */
    private int[] values;
    private long valuesAt;
    private boolean readFailed;
    private int batchMask, batchCount, deferredMask, forceMask;
    private long batchAt, refreshAt = NEVER, refreshLimit, lockedAt;
    private final long[] fullListenAt = new long[4];
    private int fullListenCount, fullListenNext;
    private long lastPauseAt = -1L;
    /** the next one-second read; when the car part wants the worker next (NEVER: only an event or the screen wakes it) */
    private long readAt, carWake = NEVER;
    private boolean wasFront, groupSent;
    private int enabledTold, readingTold = -1, lockStreak;
    /** set requests not answered yet, oldest first; the oldest is the one being carried out */
    private final byte[][] setMessage = new byte[SETS][];
    private final int[][] setParsed = new int[SETS][];
    private final int[] setPair = new int[SETS], setTarget = new int[SETS], setNumber = new int[SETS];
    private int setHead, setCount;
    private int phase, operations, confirmPoll, oldLevel, expectLevel, sessionPeak;
    private long confirmUntil, lastOperationAt = -1, lastLogCheckAt = -1;
    private int lastLogGen;
    private volatile boolean seenDeclared;
    private boolean seenOpen, seenListen;
    private int seenOpenMs, seenListenN, seenListenOk, seenListenRef, seenListenBytes;
    private int[] seenListenItems = new int[0];
    /** jobs the worker finished; the PC tests wait on it */
    volatile int handled;

    private DanpungCarControl(GalReceiver owner, String serviceName, int[] spec, int vMask, int v2Mask,
            int sCaps, int sAmb, int threshC, int[] seed, DanpungCcGuard state, Context app) {
        super(owner);
        receiver = owner;
        context = app;
        name = serviceName;
        layoutSpec = spec;
        layout = DanpungCcProto.layoutId(spec);
        ventMask = vMask;
        vent2StepMask = v2Mask;
        startSeatCaps = sCaps;
        startAmbientHalfC = sAmb;
        startThreshC = threshC;
        startVentSelection = vMask >>> 4;
        guard = state;
        declarationBytes = (serviceName.length() - DanpungCcProto.MARK.length()) / 2;
        int mask = 0;
        int[] shown = DanpungCcProto.controls(spec);
        for (int i = 0; i < shown.length; i++) mask |= 1 << shown[i];
        int initEnabled = initialEnabled(seed, vMask);
        shownMask = mask;
        enabledTold = mask & initEnabled; // mirrors the initial enabled flags declared in SDP
        startedAt = clock();
        if (seed != null) {
            values = seed;
            valuesAt = startedAt;
        }
        deadline = startedAt + DanpungCcGuard.SETTLE_MS;
        lastLogGen = DanpungLog.on() ? DanpungLog.generation() : -1;
    }

    private static final int SEED_REQUIRED_MASK = (1 << DanpungCcProto.PAIR_POWER) | (1 << DanpungCcProto.PAIR_AUTO)
            | (1 << 1) | (1 << 7) | (1 << 12) | (1 << 13)
            | (1 << DanpungCcProto.PAIR_REAR_DEF) | (1 << DanpungCcProto.PAIR_STEER_HEAT);

    static int initialEnabled(int[] seed, int ventMask) {
        if (seed == null || seed.length != DanpungAaClimateClient.REPLY_WORDS)
            return DanpungCcProto.ALL & ~SEED_REQUIRED_MASK;
        return DanpungCcProto.allowed(seed[DanpungAaClimateClient.CAN_WRITE], ventMask, seed);
    }

    static int clampSeatC(int c) {
        return c < SEAT_C_MIN ? SEAT_C_MIN : c > SEAT_C_MAX ? SEAT_C_MAX : c;
    }

    static int computeVentMask(int[] reply, int threshC) {
        if (!DanpungCcProto.usable(reply)) return 0;
        int caps = reply[DanpungAaClimateClient.SEAT_CAPS];
        if (caps <= 0) return 0;
        int ambientHalf = reply[DanpungAaClimateClient.AMBIENT_HALF_C];
        int threshHalf = clampSeatC(threshC) * 2;
        boolean warmEnough = ambientHalf != DanpungAaClimateClient.AMBIENT_UNKNOWN && ambientHalf >= threshHalf;
        int mask = 0;
        for (int idx = 0; idx < 4; idx++) {
            if ((caps & (1 << idx)) == 0) continue;
            int ventLv = reply[DanpungAaClimateClient.DRIVER_VENT + idx];
            int heatLv = reply[DanpungAaClimateClient.DRIVER_HEAT + idx];
            if (ventLv > 0) mask |= 1 << idx;
            else if (heatLv > 0) continue;
            else if (warmEnough) mask |= 1 << idx;
        }
        return mask;
    }

    /**
     * Derives per-seat and steering step mask from 16-bit SEAT_CAPS and STEER_MAX:
     * bits 0..3 mark 2-step vent; bits 4..7 mark explicit heat-step known; bits 8..11 mark 2-step heat;
     * bit 12 marks 2-step steering wheel heater.
     */
    static int computeSeatStepMask(int[] reply) {
        if (!DanpungCcProto.usable(reply)) return 0;
        int caps = reply[DanpungAaClimateClient.SEAT_CAPS];
        int mask = 0;
        if (caps > 0) {
            for (int idx = 0; idx < 4; idx++) {
                if ((caps & (1 << idx)) != 0
                        && (caps & (1 << (DanpungAaClimateClient.CAPS_VENT3_SHIFT + idx))) == 0) {
                    mask |= 1 << (DanpungCcProto.STEP_VENT2_SHIFT + idx);
                }
                if ((caps & (1 << (DanpungAaClimateClient.CAPS_HEAT_SHIFT + idx))) != 0) {
                    mask |= 1 << (DanpungCcProto.STEP_HEAT_KNOWN_SHIFT + idx);
                    if ((caps & (1 << (DanpungAaClimateClient.CAPS_HEAT3_SHIFT + idx))) == 0)
                        mask |= 1 << (DanpungCcProto.STEP_HEAT2_SHIFT + idx);
                }
            }
        }
        if (reply[DanpungAaClimateClient.STEER_MAX] == 2) mask |= 1 << DanpungCcProto.STEP_STEER2_SHIFT;
        return mask;
    }

    static final String LAYOUT_FILE = "/data/nemesis/danpung-control/cc.layout";
    /** PC tests point this elsewhere; nothing in the product writes it. */
    static File layoutFile = new File(LAYOUT_FILE);

    /**
     * Reads cc.layout once per session start, including legacy v2 and migrated empty v3 layouts.
     * A single trailing LF/CRLF is optional. A missing, oversized or invalid file falls back to Preset 1.
     */
    static int[] layoutSpec() {
        FileInputStream in = null;
        try {
            File file = layoutFile;
            if (file == null || !file.isFile()) return DanpungCcProto.presetSpec(1);
            long length = file.length();
            if (length < 1 || length > 256) return DanpungCcProto.presetSpec(1);
            byte[] raw = new byte[257];
            in = new FileInputStream(file);
            int total = 0;
            while (total < raw.length) {
                int r = in.read(raw, total, raw.length - total);
                if (r < 0) break;
                total += r;
            }
            if (total < 1 || total > 256) return DanpungCcProto.presetSpec(1);
            if (raw[total - 1] == 10) {
                total--;
                if (total > 0 && raw[total - 1] == 13) total--;
            }
            if (total < 1 || total > DanpungCcProto.MAX_SPEC_LENGTH) return DanpungCcProto.presetSpec(1);
            char[] chars = new char[total];
            for (int i = 0; i < total; i++) {
                int b = raw[i] & 255;
                if (b < 0x20 || b > 0x7e) return DanpungCcProto.presetSpec(1);
                chars[i] = (char) b;
            }
            return DanpungCcProto.resolveLayout(new String(chars));
        } catch (Throwable unreadable) {
            return DanpungCcProto.presetSpec(1);
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { /* nothing to do */ }
        }
    }

    /** Preset number 1..7, or 0 when a valid custom layout is active. */
    static int layout() {
        return DanpungCcProto.layoutId(layoutSpec());
    }

    private static void setDiagSpec(int[] spec) {
        if (spec == null || spec.length < DanpungCcProto.SPEC_HEAD) {
            clearDiagSpec();
            return;
        }
        diagLayout = DanpungCcProto.layoutId(spec);
        diagLeftCount = DanpungCcProto.leftCount(spec);
        diagRightCount = DanpungCcProto.rightCount(spec);
        diagCompact = DanpungCcProto.isCompactFan(spec) ? 1 : 0;
        diagSpecFp = DanpungCcProto.specFingerprint(spec);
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
        try { if (handle != 0L) DAaBridge.sessionStart(receiver); } catch (Throwable ignored) {}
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
        int[] spec = layoutSpec();
        if (DanpungCcProto.isEmptyLayout(spec)) {
            diagLOk = diagLRef = diagTx5 = diagRx1 = diagDipo = 0;
            publishDiag(DIAG_OFF, guard == null ? 0 : guard.count(), spec);
            return;
        }
        if (receiver == null || handle == 0L) {
            if (guard == null || !guard.blocked()) publishDiag(DIAG_OFF, guard == null ? 0 : guard.count());
            note(2, WHY_RECEIVER, 0, 0, 0);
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
        int vMask = 0, v2Mask = 0, sCaps = -1, sAmb = DanpungAaClimateClient.AMBIENT_UNKNOWN;
        if (DanpungCcProto.needsSeed(spec)
                || DanpungCcProto.hasPair(spec, 1) || DanpungCcProto.hasPair(spec, 7)) {
            try {
                seed = DanpungAaClimateClient.exchange(context, DanpungAaClimateClient.READ, -1, null, START_READ_TIMEOUT_MS);
            } catch (Throwable ignored) { seed = null; }
            if (DanpungCcProto.usable(seed)) {
                sCaps = seed[DanpungAaClimateClient.SEAT_CAPS];
                sAmb = seed[DanpungAaClimateClient.AMBIENT_HALF_C];
                vMask = DanpungCcProto.sessionSeatMask(spec, sCaps, computeVentMask(seed, threshC));
                v2Mask = computeSeatStepMask(seed);
            } else {
                seed = null;
            }
        }
        int initEnabled = initialEnabled(seed, vMask);
        String serviceName = null;
        try { serviceName = DanpungCcProto.name(spec, vMask, v2Mask, initEnabled); } catch (Throwable unbuilt) { serviceName = null; }
        if (!DanpungCcProto.nameOk(serviceName)) {
            guard.release();
            note(2, WHY_NAME, 0, 0, 0);
            return;
        }
        DanpungCarControl made = new DanpungCarControl(receiver, serviceName, spec, vMask, v2Mask, sCaps, sAmb, threshC, seed, guard, context);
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
        worker.start();
    }

    /** GalReceiver.doStop, right after nativePrepareShutdown. */
    public static void stop(GalReceiver receiver) {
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
                if (mine != null && mine.seenDeclared) setDiagSpec(mine.layoutSpec);
                else clearDiagSpec();
            }
        } catch (Throwable ignored) { /* diagnostics only */ }
    }

    private static int clampDiag(int v, int max) {
        return v < 0 ? 0 : v > max ? max : v;
    }

    private static void publishDiag(int state, int fails) {
        publishDiag(state, fails, null);
    }

    private static void publishDiag(int state, int fails, int[] spec) {
        try {
            checkDiagReset();
            if (spec != null) setDiagSpec(spec);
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
                subscribed = false;
                size = 0;
                event(E_CLOSED, clock());
            }
        } catch (Throwable ignored) { /* never into the receive thread */ }
    }

    /** Copy and queue, nothing else. Stock does not use the result. */
    protected int onMessage(byte[] message) {
        try {
            synchronized (lock) {
                if (destroyed || message == null) return 0;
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

    /** The one way out. False when the endpoint is gone or the channel is not open (stock would drop it silently). */
    private boolean send(byte[] message) {
        synchronized (lock) {
            if (destroyed || !open || message == null) return false;
            sendData(message);
            return true;
        }
    }

    // ---- worker -----------------------------------------------------------------------------------------------------

    public void run() {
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
                        // The car part: its time has come, or the AA screen came to the front or left it.
                        if (now >= carWake || front() != wasFront) {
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
                    else if (what == E_CLOSED) at = at - openedAt;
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
            checkDiagReset();
            setDiagSpec(layoutSpec);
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
            seenListenItems = new int[0];
            syncLogGen();
            note(1, DanpungCcProto.SERVICE, declarationBytes, DanpungCcProto.configs(layoutSpec, ventMask), layout);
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
            seenListenItems = new int[0];
            diagLOk = 0;
            diagLRef = 0;
            closed();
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
        if (seenDeclared) {
            note(1, DanpungCcProto.SERVICE, declarationBytes, DanpungCcProto.configs(layoutSpec, ventMask), layout);
            noteSeatChoice();
        }
        if (seenOpen) note(3, DanpungCcProto.SERVICE, seenOpenMs, 0, 0);
        if (seenListen) {
            note(5, seenListenN, seenListenOk, seenListenRef, seenListenBytes);
            for (int i = 0; i + 3 < seenListenItems.length; i += 4)
                note(6, seenListenItems[i], seenListenItems[i + 1], seenListenItems[i + 2], seenListenItems[i + 3]);
        }
    }

    private static int upsertHeard(int[] pairs, byte[][] as, int[] status, int[] level, int count, int pair, byte[] raw) {
        for (int i = 0; i < count; i++) {
            if (pairs[i] == pair) {
                as[i] = raw; // keep the last delivery until we actually have a replacement
                return count;
            }
        }
        if (count < pairs.length) {
            pairs[count] = pair;
            as[count] = raw;
            status[count] = 0;
            level[count] = 0;
            return count + 1;
        }
        return count;
    }

    /** Four complete, accepted control sets in ten seconds on the same receiver. Short individual
     * subscriptions and the diagnostic replay never enter this counter. A channel reopen on its own
     * still needs the whole current state. Never tear down an active projection from this worker. */
    private void observeFullListen(int mask, long now) {
        if (Integer.bitCount(shownMask) < 3 || (mask & shownMask) != shownMask) return;
        fullListenAt[fullListenNext] = now;
        fullListenNext = (fullListenNext + 1) % fullListenAt.length;
        if (fullListenCount < fullListenAt.length) fullListenCount++;
        if (fullListenCount < fullListenAt.length) return;
        long span = now - fullListenAt[fullListenNext];
        if (span < 0 || span > 10000L || (lastPauseAt >= 0 && now - lastPauseAt < 60000L)) return;
        boolean armed;
        synchronized (GATE) {
            if (current != this) return;
            lastPauseAt = now;
            armed = DanpungAaSide.requestPause(now);
        }
        note(13, armed ? 6 : 7, fullListenCount, (int) span, seconds(now - startedAt));
    }

    /** Only repeated batches of the same controls on this open channel qualify. Never delay an ACK,
     * a new listener, a changed value, a SET, or the first full reply after a channel reopen. */
    private boolean deferBatch(int mask, boolean same, long now) {
        if (Integer.bitCount(mask & shownMask) < 3) return false;
        long gap = now - batchAt;
        if (!same || mask != batchMask || gap < 0 || gap > REPEAT_GAP_MS) batchCount = 0;
        batchMask = mask;
        batchAt = now;
        if (batchCount < 9999) batchCount++;
        if (batchCount < 3) return false;
        if (deferredMask == 0) refreshLimit = now + MAX_DEFER_MS;
        deferredMask |= mask;
        refreshAt = Math.min(now + QUIET_MS, refreshLimit);
        if (batchCount == 3) note(13, 4, Integer.bitCount(mask), (int) gap, seconds(now - startedAt));
        return true;
    }

    private void refreshIfDue(long now) {
        if (deferredMask == 0 || now < refreshAt) return;
        forceMask |= deferredMask;
        note(13, 5, batchCount, Integer.bitCount(deferredMask), seconds(now - startedAt));
        deferredMask = 0;
        refreshAt = NEVER;
    }

    /** 0x8003: every declared property and area (including bits==0 property-scoped subscriptions) is accepted and merged into active listeners. */
    private void listen(byte[] m) {
        int[] spans = new int[2 * MAX_LISTENERS];
        int n = DanpungCcProto.listeners(m, spans, MAX_LISTENERS);
        if (n < 0) { note(12, DanpungCcProto.LISTEN_REQUEST, m.length, n == -2 ? BAD_COUNT : BAD_BODY, 0); return; }
        int[] status = new int[n], masks = new int[n], rawBits = new int[n], items = new int[4 * n], one = new int[7];
        int accepted = 0;
        for (int i = 0; i < n; i++) {
            boolean read = DanpungCcProto.property(m, spans[2 * i], spans[2 * i + 1], one);
            if (read) { // a wrapper's inner CarProperty is what 0x8004 and 0x8005 echo
                spans[2 * i] = one[5];
                spans[2 * i + 1] = one[6];
            }
            masks[i] = read ? DanpungCcProto.pairsMask(layoutSpec, one, ventMask) : 0;
            rawBits[i] = read ? one[2] : -1;
            status[i] = masks[i] != 0 ? DanpungCcProto.OK : DanpungCcProto.LISTENER_FAILED;
            if (masks[i] != 0) accepted++;
            items[4 * i] = read ? id(one[0]) : -1;
            items[4 * i + 1] = read ? one[4] : -1;
            items[4 * i + 2] = read ? bits(one[2]) : -1;
            items[4 * i + 3] = status[i];
        }
        // Merge/deduplicate seenListenItems so mid-session log replay emits all active incremental subscriptions.
        int[] mergedSeen = new int[4 * MAX_LISTENERS];
        int seenCount = Math.min(seenListenItems.length / 4, MAX_LISTENERS);
        System.arraycopy(seenListenItems, 0, mergedSeen, 0, 4 * seenCount);
        for (int i = 0; i < n; i++) {
            int pid = items[4 * i], at = items[4 * i + 1], ab = items[4 * i + 2], st = items[4 * i + 3];
            int found = -1;
            if (pid >= 0) {
                for (int j = 0; j < seenCount; j++) {
                    if (mergedSeen[4 * j] == pid && mergedSeen[4 * j + 1] == at && mergedSeen[4 * j + 2] == ab) {
                        found = j;
                        break;
                    }
                }
            }
            if (found >= 0) {
                mergedSeen[4 * found + 3] = st;
            } else if (seenCount < MAX_LISTENERS) {
                mergedSeen[4 * seenCount] = pid;
                mergedSeen[4 * seenCount + 1] = at;
                mergedSeen[4 * seenCount + 2] = ab;
                mergedSeen[4 * seenCount + 3] = st;
                seenCount++;
            }
        }
        int[] finalSeen = new int[4 * seenCount];
        System.arraycopy(mergedSeen, 0, finalSeen, 0, 4 * seenCount);
        int seenOkCount = 0;
        for (int j = 0; j < seenCount; j++) if (finalSeen[4 * j + 3] == DanpungCcProto.OK) seenOkCount++;
        seenListen = true;
        seenListenN = seenCount;
        seenListenOk = seenOkCount;
        seenListenRef = seenCount - seenOkCount;
        seenListenBytes = Math.min(99999999, seenListenBytes + (m.length - 2));
        seenListenItems = finalSeen;
        syncLogGen();
        note(5, n, accepted, n - accepted, m.length - 2);
        for (int i = 0; i < n; i++) note(6, items[4 * i], items[4 * i + 1], items[4 * i + 2], items[4 * i + 3]);
        // Each declared actuator, including a smart seat's companion, has independent subscription state.
        int maxPairs = DanpungCcProto.LISTENER_SLOTS;
        int[] mPair = new int[maxPairs], mStatus = new int[maxPairs], mLevel = new int[maxPairs];
        byte[][] mAs = new byte[maxPairs][];
        int mCount = Math.min(heardPair.length, maxPairs);
        System.arraycopy(heardPair, 0, mPair, 0, mCount);
        System.arraycopy(heardAs, 0, mAs, 0, mCount);
        System.arraycopy(toldStatus, 0, mStatus, 0, mCount);
        System.arraycopy(toldLevel, 0, mLevel, 0, mCount);
        int[] shown = DanpungCcProto.declared(layoutSpec);
        int canonicalSeen = 0, upserted = 0;
        for (int i = 0; i < n; i++) {
            if (masks[i] == 0) continue;
            if (rawBits[i] == 0 && (masks[i] & (masks[i] - 1)) != 0) {
                for (int s = 0; s < shown.length; s++) {
                    int p = shown[s];
                    if ((masks[i] >> p & 1) == 0 || (canonicalSeen >> p & 1) != 0) continue;
                    canonicalSeen |= 1 << p;
                    mCount = upsertHeard(mPair, mAs, mStatus, mLevel, mCount, p, DanpungCcProto.property(p, ventMask));
                    upserted++;
                }
            } else {
                int p = Integer.numberOfTrailingZeros(masks[i]);
                if ((canonicalSeen >> p & 1) != 0) continue;
                canonicalSeen |= 1 << p;
                byte[] raw;
                if (rawBits[i] != 0 || DanpungCcProto.areaBits(p) == 0) {
                    raw = new byte[spans[2 * i + 1] - spans[2 * i]];
                    System.arraycopy(m, spans[2 * i], raw, 0, raw.length);
                } else {
                    raw = DanpungCcProto.property(p, ventMask);
                }
                mCount = upsertHeard(mPair, mAs, mStatus, mLevel, mCount, p, raw);
                upserted++;
            }
        }
        int[] nowPair = new int[mCount], nowStatus = new int[mCount], nowLevel = new int[mCount];
        byte[][] nowAs = new byte[mCount][];
        System.arraycopy(mPair, 0, nowPair, 0, mCount);
        System.arraycopy(mAs, 0, nowAs, 0, mCount);
        System.arraycopy(mStatus, 0, nowStatus, 0, mCount);
        System.arraycopy(mLevel, 0, nowLevel, 0, mCount);
        boolean nowOpen;
        synchronized (lock) {
            if (destroyed) return;
            nowOpen = open;
            if (nowOpen) subscribed = mCount > 0;
        }
        if (nowOpen) {
            checkDiagReset();
            diagLOk = clampDiag(mCount, 99);
            diagLRef = clampDiag(diagLRef + (n - accepted), 99);
            recordPeak(mCount > 0 ? DIAG_ACTIVE : DIAG_OPEN);
            if (!guard.blocked()) publishDiag(activeDiagState(), guard.count());
        }
        boolean same = mCount == heardPair.length;
        for (int i = 0; same && i < mCount; i++)
            same = java.util.Arrays.equals(heardAs[i], nowAs[i]);
        heardPair = nowPair;
        heardAs = nowAs;
        toldStatus = nowStatus;
        toldLevel = nowLevel;
        if (!send(DanpungCcProto.listenersResponse(m, spans, n, status))) return;
        if (mCount == 0) {
            lockStreak = 0;
            if (setCount == 0) carWake = NEVER;
            return;
        }
        if (upserted == 0) return;
        long now = clock();
        if (accepted == n) observeFullListen(canonicalSeen, now);
        if (deferBatch(canonicalSeen, same, now)) return;
        deferredMask &= ~canonicalSeen;
        forceMask |= canonicalSeen;
        int[] snap = read();
        long after = clock();
        if (snap == null) unavailable(values == null || after - valuesAt > STALE_MS);
        readAt = after + READ_MS;
        if (snap == null && values != null) readAt = Math.min(readAt, valuesAt + STALE_MS + 1L);
        carWake = setCount > 0 && carWake < readAt ? carWake : readAt;
    }

    /**
     * 0x8001: what can be refused without the car is refused here (-26); the rest waits its turn in the queue of four
     * and is carried out by work().
     */
    private void set(byte[] m) {
        int[] parsed = new int[DanpungCcProto.S_WORDS], one = new int[7];
        if (!DanpungCcProto.setRequest(m, parsed)) { note(12, DanpungCcProto.SET_REQUEST, m.length, BAD_BODY, 0); return; }
        checkDiagReset();
        diagRx1 = clampDiag(diagRx1 + 1, 999);
        refreshDiag();
        boolean read = DanpungCcProto.property(m, parsed[DanpungCcProto.S_PROPERTY], parsed[DanpungCcProto.S_PROPERTY_END], one);
        if (read) { // 0x8002 echoes the inner CarProperty of a wrapper
            parsed[DanpungCcProto.S_PROPERTY] = one[5];
            parsed[DanpungCcProto.S_PROPERTY_END] = one[6];
        }
        if (ordinal >= 99999999) ordinal = 0;
        int number = ++ordinal;
        note(8, read ? id(one[0]) : -1, read ? bits(one[2]) : -1, shown(parsed[DanpungCcProto.S_KIND], parsed[DanpungCcProto.S_VALUE]), number);
        int pair = read ? DanpungCcProto.pair(layoutSpec, one, ventMask) : -1;
        int target = pair < 0 ? 0 : DanpungCcProto.target(pair, parsed[DanpungCcProto.S_KIND], parsed[DanpungCcProto.S_VALUE], ventMask, vent2StepMask);
        int why = pair < 0 ? R_UNDECLARED : target == DanpungCcProto.T_WRONG_KIND ? R_KIND : target < 0 ? R_RANGE
                : !front() ? R_BACK : R_DONE;
        if (why != R_DONE) {
            if (send(DanpungCcProto.setResponse(m, parsed, DanpungCcProto.SET_FAILED))) note(9, number, DanpungCcProto.SET_FAILED, 0, why);
            return;
        }
        for (int k = 0; k < setCount; k++) {
            int slot = (setHead + k) % SETS;
            if (setPair[slot] == pair && (k > 0 || (phase == PLAN && operations == 0))) {
                if (send(DanpungCcProto.setResponse(setMessage[slot], setParsed[slot], DanpungCcProto.OK)))
                    note(9, setNumber[slot], DanpungCcProto.OK, 0, R_SUPERSEDED);
                setMessage[slot] = m;
                setParsed[slot] = parsed;
                setTarget[slot] = target;
                setNumber[slot] = number;
                return;
            }
        }
        if (setCount == SETS) {
            if (send(DanpungCcProto.setResponse(m, parsed, DanpungCcProto.SET_FAILED))) note(9, number, DanpungCcProto.SET_FAILED, 0, R_FULL);
            return;
        }
        int at = (setHead + setCount++) % SETS;
        setMessage[at] = m;
        setParsed[at] = parsed;
        setPair[at] = pair;
        setTarget[at] = target;
        setNumber[at] = number;
        if (setCount == 1) carWake = 0;
    }

    /** One turn of the car part: what is due now, and when the worker should come back (carWake). */
    private void car() {
        long now = clock();
        settleIfDue(now);
        boolean inFront = front(), cameBack = inFront && !wasFront, up;
        // Both reasons this turn was taken are settled first, so that a throw below cannot bring it straight back.
        wasFront = inFront;
        carWake = now + READ_MS;
        synchronized (lock) {
            up = open && !destroyed;
        }
        if (!up) {
            closed();
            return;
        }
        if (!inFront) {
            lockStreak = 0;
            while (setCount > 0) done(DanpungCcProto.SET_FAILED, R_BACK, now);
        }
        // A phone may wait for the first enabled group before subscribing when any shown control started disabled.
        if (heardAs.length == 0 && !(inFront && (enabledTold < 0 || (shownMask & ~enabledTold) != 0))) {
            if (inFront && setCount > 0) carWake = work(now);
            else carWake = NEVER;
            return;
        }
        if (cameBack) {
            lockStreak = 0;
            readAt = now;
        }
        if (inFront && setCount > 0) carWake = work(now);
        else {
            if (now >= readAt) {
                read();
                readAt = now + READ_MS;
            }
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
            phase = PLAN;
            operations = 0;
            confirmPoll = 0;
        }
        carWake = heardAs.length == 0 && setCount == 0 ? NEVER : clockOr(0L) + READ_MS;
    }

    /** The channel is closed or the session over: nothing is owed to the phone any more. */
    private void closed() {
        heardPair = new int[0];
        heardAs = new byte[0][];
        toldStatus = new int[0];
        toldLevel = new int[0];
        for (int i = 0; i < SETS; i++) {
            setMessage[i] = null;
            setParsed[i] = null;
        }
        setHead = setCount = 0;
        phase = PLAN;
        operations = 0;
        confirmPoll = 0;
        values = null;
        readFailed = false;
        batchMask = batchCount = deferredMask = forceMask = 0;
        refreshAt = NEVER;
        readingTold = -1;
        lockStreak = 0;
        // A phone that opens the channel again starts from the declaration or from the last group it was sent; if one
        // was sent, the next read sends the group again whatever it holds.
        if (groupSent) enabledTold = -1;
        carWake = NEVER;
    }

    /** Operation 0. A usable reply is kept and told to the phone; anything else is one line and null. */
    private int[] read() {
        int[] why = {DanpungAaClimateClient.FAIL_IO, -1};
        int[] reply = null;
        try {
            reply = DanpungAaClimateClient.exchange(context, DanpungAaClimateClient.READ, -1, why);
        } catch (RuntimeException gone) { reply = null; }
        if (DanpungCcProto.usable(reply)) {
            readFailed = false;
            values = reply;
            valuesAt = clock();
            reading(1, 0, 0, why[1]);
            tell(reply);
            return reply;
        }
        readFailed = true;
        lockStreak = 0;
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

    /** "aactl ev=15", only when it changes: a 1 values are read, 0 they are not; b why not; c DiPO's reason; d the peer check. */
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

    private boolean hasPendingSet(int pair) {
        for (int k = 0; k < setCount; k++)
            if (setPair[(setHead + k) % SETS] == pair) return true;
        return false;
    }

    private long nextConfirmPoll(long now) {
        int idx = confirmPoll < CONFIRM_POLL_MS.length ? confirmPoll++ : CONFIRM_POLL_MS.length - 1;
        return now + CONFIRM_POLL_MS[idx];
    }

    private static boolean isFixed(int pair) {
        return pair == DanpungCcProto.PAIR_UNITS || pair == DanpungCcProto.PAIR_IGNITION
                || pair == DanpungCcProto.PAIR_DIRECTIONS;
    }

    /** Read-only capabilities do not depend on the live DCL1 snapshot. */
    private boolean sendFixed(int i) {
        int pair = heardPair[i];
        boolean directions = pair == DanpungCcProto.PAIR_DIRECTIONS;
        int val = directions ? DanpungCcProto.DIRECTION_COUNT : DanpungCcProto.level(pair, null);
        byte[] event = directions ? DanpungCcProto.directionsEvent(heardAs[i])
                : DanpungCcProto.changeEvent(heardAs[i], 0, heardAs[i].length,
                        DanpungCcProto.VALUE_INT, val, DanpungCcProto.AVAILABLE);
        if (!send(event)) return false;
        toldStatus[i] = DanpungCcProto.AVAILABLE;
        toldLevel[i] = val;
        note(7, DanpungCcProto.propertyId(pair, ventMask), DanpungCcProto.areaBits(pair), val, DanpungCcProto.AVAILABLE);
        return true;
    }

    /** 0x8005 for every heard property whose level or availability is not what the phone was last told; then the group, if the write mode changed. */
    private void tell(int[] s) {
        refreshIfDue(clock());
        int sentEvents = 0;
        for (int i = 0; i < heardAs.length; i++) {
            int pair = heardPair[i];
            if (setCount > 0 && hasPendingSet(pair)) continue;
            boolean force = (forceMask & (1 << pair)) != 0;
            forceMask &= ~(1 << pair);
            if (isFixed(pair)) {
                if (!force && toldStatus[i] == DanpungCcProto.AVAILABLE) continue;
                if (!sendFixed(i)) {
                    if (sentEvents > 0) { checkDiagReset(); diagTx5 = clampDiag(diagTx5 + sentEvents, 999); refreshDiag(); }
                    return;
                }
                sentEvents++;
                continue;
            }
            if ((pair == DanpungCcProto.PAIR_STEER_HEAT || pair == DanpungCcProto.PAIR_REAR_DEF
                    || pair == DanpungCcProto.PAIR_DIRECTION
                    || pair == DanpungCcProto.PAIR_POWER || pair == DanpungCcProto.PAIR_AUTO
                    || pair == 1 || pair == 7 || DanpungCcProto.seatPair(pair))
                    && DanpungCcProto.level(pair, s, ventMask, vent2StepMask) < 0) {
                if (!force && toldStatus[i] == DanpungCcProto.UNAVAILABLE) continue;
                byte[] event = DanpungCcProto.changeEvent(heardAs[i], 0, heardAs[i].length,
                        DanpungCcProto.VALUE_NONE, 0, DanpungCcProto.UNAVAILABLE);
                if (!send(event)) {
                    if (sentEvents > 0) { checkDiagReset(); diagTx5 = clampDiag(diagTx5 + sentEvents, 999); refreshDiag(); }
                    return;
                }
                sentEvents++;
                toldStatus[i] = DanpungCcProto.UNAVAILABLE;
                toldLevel[i] = 0;
                note(7, DanpungCcProto.propertyId(pair, ventMask), DanpungCcProto.PAIRS[pair][DanpungCcProto.P_BITS],
                        0, DanpungCcProto.UNAVAILABLE);
                continue;
            }
            int level = DanpungCcProto.displayLevel(pair, s, toldStatus[i] == DanpungCcProto.AVAILABLE ? toldLevel[i] : -1, ventMask, vent2StepMask);
            int status = DanpungCcProto.AVAILABLE;
            if (!force && status == toldStatus[i] && level == toldLevel[i]) continue;
            byte[] event = DanpungCcProto.changeEvent(heardAs[i], 0, heardAs[i].length,
                    DanpungCcProto.kind(pair), DanpungCcProto.raw(pair, level), status);
            if (!send(event)) {
                if (sentEvents > 0) { checkDiagReset(); diagTx5 = clampDiag(diagTx5 + sentEvents, 999); refreshDiag(); }
                return;
            }
            sentEvents++;
            toldStatus[i] = status;
            toldLevel[i] = level;
            int propId = DanpungCcProto.propertyId(pair, ventMask);
            int propBits = DanpungCcProto.PAIRS[pair][DanpungCcProto.P_BITS];
            note(7, propId, propBits, DanpungCcProto.seatPair(pair) ? DanpungCcProto.raw(pair, level) : level, status);
        }
        if (sentEvents > 0) {
            checkDiagReset();
            diagTx5 = clampDiag(diagTx5 + sentEvents, 999);
            refreshDiag();
        }
        // Never send 0x8007 while the AA Activity is not in front (wireless auto-connect / transient background).
        if (!front()) { lockStreak = 0; return; }
        int mask = DanpungCcProto.allowed(s[DanpungAaClimateClient.CAN_WRITE], ventMask, s, vent2StepMask) & shownMask;
        // Debounce transient enabled->0 flips (MainActivity.onResume racing DiPO ActivityManager.getRunningTasks(1)):
        // require 2 consecutive mask==0 polls before sending 0x8007 enabled=0, while re-enabling fires immediately.
        if (mask == 0 && enabledTold != 0) {
            // Several LISTEN or SET callbacks on the same sample are not independent polls.
            long now = clock();
            if (lockStreak == 0) { lockedAt = now; lockStreak = 1; }
            if (now - lockedAt < READ_MS) return;
        } else {
            lockStreak = 0;
        }
        if (mask == enabledTold) return;
        byte[] update = DanpungCcProto.groupUpdate(layoutSpec, mask, ventMask);
        if (update == null) enabledTold = mask;
        else if (send(update)) {
            enabledTold = mask;
            groupSent = true;
            int mode = s[DanpungAaClimateClient.CAN_WRITE];
            note(11, mode < 0 || mode > 9 ? -1 : mode, mask, 0, 0);
        }
    }

    /** A failed incremental LISTEN must not withdraw other fresh values. New controls without a
     * reading remain unavailable. Read-only capabilities do not require the daemon. */
    private void unavailable(boolean expired) {
        if (expired) values = null;
        lockStreak = 0;
        // AUTO and POWER are state properties, never standalone 0x8007 controls.
        int sentEvents = 0;
        for (int i = 0; i < heardAs.length; i++) {
            int pair = heardPair[i];
            boolean force = (forceMask & (1 << pair)) != 0;
            boolean fixed = isFixed(pair);
            if (!expired && !fixed && toldStatus[i] != 0) continue;
            forceMask &= ~(1 << pair);
            if (fixed) {
                if (!force && toldStatus[i] == DanpungCcProto.AVAILABLE) continue;
                if (!sendFixed(i)) break;
                sentEvents++;
                continue;
            }
            if (!force && toldStatus[i] == DanpungCcProto.UNAVAILABLE) continue;
            if (!send(DanpungCcProto.changeEvent(heardAs[i], 0, heardAs[i].length, DanpungCcProto.VALUE_NONE, 0, DanpungCcProto.UNAVAILABLE))) {
                if (sentEvents > 0) { checkDiagReset(); diagTx5 = clampDiag(diagTx5 + sentEvents, 999); refreshDiag(); }
                return;
            }
            sentEvents++;
            toldStatus[i] = DanpungCcProto.UNAVAILABLE;
            int[] p = DanpungCcProto.PAIRS[pair];
            note(7, DanpungCcProto.propertyId(pair, ventMask), p[DanpungCcProto.P_BITS], 0, DanpungCcProto.UNAVAILABLE);
        }
        if (sentEvents > 0) {
            checkDiagReset();
            diagTx5 = clampDiag(diagTx5 + sentEvents, 999);
            refreshDiag();
        }
    }

    /**
     * The oldest set request, one step further; the time to come back. In PLAN a fresh snapshot (<= READ_MS) with a
     * steppable non-target level skips the redundant pre-write read and falls back once if DiPO returns a newer state.
     * In CONFIRM the read must show the level that operation gives, polled with adaptive backoff CONFIRM_POLL_MS.
     */
    private long work(long now) {
        int pair = setPair[setHead], target = setTarget[setHead];
        int[] reply = null;
        int[] plan = new int[3];
        int level = -1;
        boolean freshSnap = false;
        if (phase == CONFIRM) {
            reply = read();
            int seen = reply == null ? -2 : DanpungCcProto.level(pair, reply, ventMask, vent2StepMask);
            if (seen == expectLevel) {
                phase = PLAN;
                confirmPoll = 0;
            } else if (reply != null && seen != oldLevel) return done(DanpungCcProto.SET_FAILED, R_OTHER, now);
            else if (now >= confirmUntil) return done(DanpungCcProto.SET_FAILED, R_UNCONFIRMED, now);
            else return nextConfirmPoll(now);
        } else if (!readFailed && values != null && now - valuesAt <= READ_MS) {
            int cached = DanpungCcProto.level(pair, values, ventMask, vent2StepMask);
            if (cached >= 0 && cached != target && DanpungCcProto.step(pair, target, values, plan, ventMask, vent2StepMask) == 0) {
                reply = values;
                level = cached;
                freshSnap = true;
            }
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!freshSnap) {
                if (reply == null) reply = read();
                if (reply == null) return done(DanpungCcProto.SET_FAILED, R_READ, now);
                level = DanpungCcProto.level(pair, reply, ventMask, vent2StepMask);
                if (level == target) return done(DanpungCcProto.OK, R_DONE, now);
                int why = DanpungCcProto.step(pair, target, reply, plan, ventMask, vent2StepMask);
                if (why != 0) return done(DanpungCcProto.SET_FAILED, why, now);
            }
            if (operations >= DanpungCcProto.limit(pair, ventMask, vent2StepMask)) return done(DanpungCcProto.SET_FAILED, R_LIMIT, now);
            // DiPO holds a second AA write back for 80 ms (CarClimate.AA_HOLD_MS) and answers "not sent"; WRITE_GAP_MS
            // (100 ms) waits it out here, reading on as usual.
            if (lastOperationAt >= 0 && now - lastOperationAt < DanpungCcProto.WRITE_GAP_MS)
                return Math.min(lastOperationAt + DanpungCcProto.WRITE_GAP_MS, now + READ_MS);
            int gate = gate();
            if (gate != 0) return done(DanpungCcProto.SET_FAILED, R_GATE + gate, now);
            synchronized (lock) {
                if (destroyed || !open) return NEVER; // the session ended while this was read: nothing leaves for the car
            }
            int[] failed = {DanpungAaClimateClient.FAIL_IO, -1};
            int[] answer = null;
            try {
                answer = DanpungAaClimateClient.exchange(context, plan[DanpungCcProto.STEP_OP], plan[DanpungCcProto.STEP_EXPECTED], failed);
            } catch (RuntimeException gone) { answer = null; }
            now = clock();
            int said;
            boolean left; // DiPO sent it, or the answer leaves that open
            if (answer == null) {
                int fail = failed[0] == DanpungAaClimateClient.FAIL_NONE ? DanpungAaClimateClient.FAIL_IO : failed[0];
                said = -fail;
                left = fail == DanpungAaClimateClient.FAIL_IO || fail == DanpungAaClimateClient.FAIL_MAGIC; // the request may have been read
            } else if (answer.length != DanpungAaClimateClient.REPLY_WORDS) {
                said = -NO_LENGTH;
                left = true;
            } else if (answer[DanpungAaClimateClient.STATUS] == 1) {
                said = 1;
                left = true;
            } else if (answer[DanpungAaClimateClient.STATUS] == 2) {
                said = 2;
                left = false;
            } else {
                int step = reason(answer);
                said = 100 + step;
                // DiPO's reasons that come before its send: busy, setting, not in front, expired, the car not readable.
                // A timeout of its queue (5), an exception (10) and anything unknown leave open whether it sent.
                left = !(answer[DanpungAaClimateClient.STATUS] == 3 && (step == 4 || step == 6 || step == 7 || step == 8 || step == 9));
            }
            note(16, setNumber[setHead], plan[DanpungCcProto.STEP_OP], plan[DanpungCcProto.STEP_EXPECTED], said);
            if (!left) {
                if (said == 2 && DanpungCcProto.usable(answer)) {
                    readFailed = false;
                    values = answer;
                    valuesAt = now;
                    tell(answer);
                    if (freshSnap && attempt == 0) {
                        int liveLevel = DanpungCcProto.level(pair, answer, ventMask, vent2StepMask);
                        if (liveLevel == target) return done(DanpungCcProto.OK, R_DONE, now);
                        boolean stalePlan = false;
                        if (liveLevel >= 0) {
                            if (liveLevel != level) {
                                stalePlan = true;
                            } else {
                                int[] livePlan = new int[3];
                                if (DanpungCcProto.step(pair, target, answer, livePlan, ventMask, vent2StepMask) == 0) {
                                    if (livePlan[DanpungCcProto.STEP_OP] != plan[DanpungCcProto.STEP_OP]
                                            || livePlan[DanpungCcProto.STEP_EXPECTED] != plan[DanpungCcProto.STEP_EXPECTED]) {
                                        stalePlan = true;
                                    }
                                }
                            }
                        }
                        if (stalePlan) {
                            freshSnap = false;
                            reply = answer;
                            continue;
                        }
                    }
                }
                return done(DanpungCcProto.SET_FAILED, said == 2 ? R_NOT_SENT : R_REFUSED, now);
            }
            operations++;
            lastOperationAt = now;
            phase = CONFIRM;
            confirmPoll = 0;
            oldLevel = level;
            expectLevel = plan[DanpungCcProto.STEP_NEXT];
            confirmUntil = now + CONFIRM_MS;
            return nextConfirmPoll(now);
        }
        return done(DanpungCcProto.SET_FAILED, R_NOT_SENT, now);
    }

    /** Answers the oldest set request and takes it off the queue; flushes 0x8005 before 0x8002 if no newer set is queued for pair. */
    private long done(int status, int why, long now) {
        int at = setHead;
        byte[] msg = setMessage[at];
        int[] parsed = setParsed[at];
        int pair = setPair[at], number = setNumber[at], ops = operations;
        setMessage[at] = null;
        setParsed[at] = null;
        setHead = (setHead + 1) % SETS;
        setCount--;
        phase = PLAN;
        operations = 0;
        confirmPoll = 0;
        if (!readFailed && values != null && !hasPendingSet(pair)) tell(values);
        if (send(DanpungCcProto.setResponse(msg, parsed, status))) note(9, number, status, ops, why);
        readAt = now + READ_MS;
        if (heardAs.length == 0) return setCount > 0 ? 0 : NEVER;
        return setCount > 0 ? 0 : readAt;
    }

    /** A value for a line: an int as it is, a float in half degrees, a bool as 0 or 1, anything else 0; -9999..9999. */
    static int shown(int kind, int raw) {
        long v = 0;
        if (kind == DanpungCcProto.VALUE_INT) v = raw;
        else if (kind == DanpungCcProto.VALUE_BOOL) v = raw != 0 ? 1 : 0;
        else if (kind == DanpungCcProto.VALUE_FLOAT) {
            float f = Float.intBitsToFloat(raw);
            v = f != f ? 0 : f > 5000f ? 9999 : f < -5000f ? -9999 : Math.round(f * 2f);
        }
        return v < -9999 ? -9999 : v > 9999 ? 9999 : (int) v;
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
            if (!DanpungLog.on()) return;
            int n;
            synchronized (GATE) {
                if (seq >= 99999999) seq = 0;
                n = ++seq;
            }
            DanpungLane.note("aa", "aactl v=1 seq=" + n + " ev=" + ev + " a=" + Math.max(a, -1) + " b=" + Math.max(b, -255)
                    + " c=" + Math.max(c, -9999) + " d=" + Math.max(d, -255));
        } catch (Throwable diagnosticsOnly) { /* never into the session */ }
    }
}
