// SPDX-License-Identifier: GPL-3.0-or-later

// LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import kr.danpung.usbexisting.WirelessPolicy;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** DiPO owns all private theme state; iAP2 reads only the bounded published reply. */
public final class DanpungTheme {
    static final String FLAG = "/data/nemesis/danpung-control/cptheme.on";
    static final String PROP = "persist.danpung.cp.theme";
    static final String PROP_GUARD = "sys.danpung.cptheme.guard";
    static final String PROP_RETRY = "sys.danpung.cpretry";
    static final String PROP_PPSWITCH = "sys.danpung.ppswitch";
    static final String READY = "danpung-theme.ready";
    static final String REPLY = "danpung-theme.reply";
    static final String IDENTITY = "cpc-airplay";
    static final String APPEARANCE = "danpung-theme.appearance";
    static final String KEY = "cpc-vs-3.key";
    static final String LATCH = "cpc-session.latch", INFO_FIRST = "cpc-session.infofirst", GATE = "danpung-theme.gate";
    static final String ACTION_WIFI_AP = "android.net.wifi.WIFI_AP_STATE_CHANGED";
    static final String ACTION_CONNECTIVITY = "android.net.conn.CONNECTIVITY_CHANGE";
    static final String ACTION_TETHER = "android.net.conn.TETHER_STATE_CHANGED";
    static final int WAKE_WIFI_AP = 1, WAKE_CONNECTIVITY = 2, WAKE_TETHER = 3;
    static final String TOAST_READY = "단풍 CarPlay 테마 준비 완료: 다음 CarPlay 연결부터 세로 테마가 적용됩니다.";
    static final String TOAST_GUARD = "CarPlay 세로 테마 연결이 두 번 연속 끊겨 이번 시동 동안 테마를 끄고 공조가 있는 표준 화면으로 연결합니다";
     
    static final int WHY_PROPERTY = 1, WHY_FLAG = 2, WHY_LANES = 11, WHY_LANES_MARKER = 12, WHY_LISTENERS = 13, WHY_MARKER = 14,
        WHY_THREW = 15, WHY_CLIMATE_GUARD = 16, WHY_PUBLISH = 28, WHY_HEALTH_GUARD = 51;
     
    static final long FAST_MS = 250, SLOW_MS = 1000, FAST_WINDOW_MS = 90000;
    /** Safety valve when native CarPlay skips onSessionFinalized (onSessionFailed) without ever starting, or after switch. */
    static final long ORPHAN_HOLD_MS = 30000L;
    /** Short callback-reordering race window across JNI callback threads (onSessionCreated / Started / Finalized). */
    static final long OVERLAP_HOLD_MS = 2000L;
    /** Pre-SETUP 0x4301 bootstrap failure window, fast-retry supersede bound, settle delay, and ppswitch exemption bounds. */
    static final long PRE_SESSION_TIMEOUT_MS = 10000L;
    static final long PRE_SESSION_SUPERSEDE_MS = 6000L;
    static final long PRE_SESSION_SETTLE_MS = 250L;

    /** T2 / T1b: lock-free AtomicBooleans prevent Worker -> DanpungTheme.class monitor inversion (JS-1). */
    static final AtomicBoolean readyToastSent = new AtomicBoolean(false);
    static final AtomicBoolean guardToastSent = new AtomicBoolean(false);
    /** Host-test seam for pre-SETUP bootstrap failure / guard trip notifications to DanpungProjectionOwner. */
    interface BootstrapFailHook {
        void onBootstrapFailed(boolean guardTripped);
    }
    static volatile BootstrapFailHook testBootstrapFailHook;
    private static volatile Worker worker;

    private DanpungTheme() { }

    static void log(String text) {
        try { Log.i("DanpungTheme", text); } catch (Throwable ignored) { }
    }

    static boolean enabled() {
        return enabled(new File(DanpungClimate.FLAG), new File(FLAG));
    }

    static boolean enabled(File climateFlag, File flag) {
        return DanpungClimate.pairRequested(climateFlag, flag);
    }

    // Only a matching property/marker pair selects a handshake. During a settings
    // transaction keep the OEM path until both sides describe the same mode.
    // 0.9.7-r4: S1 (assetless VSP, developer mode only) sends no CarPlayStartSession (0x4301);
    // only S2 with the theme asset publishes a reply, so S1 bootstraps like S0.
    static int bootstrapMode(File climateFlag, File themeFlag) {
        return enabled(climateFlag, themeFlag) ? CarPlayPolicy.S2 : CarPlayPolicy.S0;
    }

    static boolean healthGuarded() {
        return DanpungClimate.isThemeGuarded();
    }

    static void tripHealthGuard(Context context) {
        DanpungClimate.themeGuarded = true;
        CpLayoutDiag.setSystemProp(PROP_GUARD, "1");
        if (guardToastSent.compareAndSet(false, true)) {
            showToast(context, TOAST_GUARD);
        }
    }

    static String readSwitchProp() {
        return DanpungClimate.prop(PROP_PPSWITCH);
    }

    // The two property snapshots are distinct. A missing or oversized one
    // never masks the other observation, including on older PP processes.
    private static long switchEvent(int op, String first, String last, long start, long end) {
        int n = first == null || first.length() > 91 ? 0 : first.length();
        int m = last == null || last.length() > 91 ? 0 : last.length();
        int[] io = new int[n + m];
        for (int i = 0; i < n; i++) io[i] = first.charAt(i);
        for (int i = 0; i < m; i++) io[n + i] = last.charAt(i);
        return WirelessPolicy.evaluate(47, op, n, 0, io, start, end);
    }

    static int parseSwitchSeq(String raw) { return (int) switchEvent(0, raw, null, 0, 0); }

    static long parseSwitchUp(String raw) { return switchEvent(1, raw, null, 0, 0); }

    static boolean preSessionSwitchExempt(String startRaw, String endRaw, long startMs, long endMs) {
        return switchEvent(2, startRaw, endRaw, startMs, endMs) == 1;
    }

    static int switchMoved(String startRaw, String endRaw) {
        return (int) switchEvent(4, startRaw, endRaw, 0, 0);
    }

    static int wakeCode(String action) {
        if (ACTION_WIFI_AP.equals(action)) return WAKE_WIFI_AP;
        if (ACTION_CONNECTIVITY.equals(action)) return WAKE_CONNECTIVITY;
        if (ACTION_TETHER.equals(action)) return WAKE_TETHER;
        return 0;
    }

    static void showToast(final Context context, final String message) {
        if (context == null || message == null) return;
        try {
            final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try { Toast.makeText(app, message, Toast.LENGTH_LONG).show(); } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    /** how long the worker waits before its next pass: state as Worker.state, sinceArmedMs since it started or was woken */
    static long period(int state, long sinceArmedMs) {
        return (state == 1 || state == 2) && sinceArmedMs >= 0 && sinceArmedMs < FAST_WINDOW_MS ? FAST_MS : SLOW_MS;
    }

    public static synchronized void attach(Context context) {
        attach(context, new File(FLAG), new File(DanpungClimate.FLAG));
    }

    static synchronized void attach(Context context, File themeFlag, File climateFlag) {
        try {
            if (context == null) return;
            if (worker != null) {
                worker.close();
                worker = null;
            }
            File dir = context.getFilesDir();
            if (dir == null) return;
            // A previous process may have died on a wide session. The new
            // receiver can still be waiting for its LCD selection at attach.
            clear(dir, READY, REPLY, KEY, LATCH, INFO_FIRST, GATE);
            clearAppearance(dir);
            DanpungClimate.publishScreenWidth(context);
            CpLayoutDiag.attached(dir, healthGuarded());
            log("theme worker starts up=" + CpLayoutDiag.uptime());
            Worker w = new Worker(context, dir, themeFlag, climateFlag);
            startAttachedWorker(w);
        } catch (Throwable t) { log("theme unavailable at attach"); }
    }

    /** Observe only the receiver being created, not an arbitrary call to the
     * LCD getter. Do not change the user's switches or an existing Surface. */
    public static void projectionSelected(int width) {
        try {
            DanpungClimate.guardBusy();
            Worker w;
            synchronized (DanpungTheme.class) {
                w = worker;
                if (w == null) {
                    // The service can attach after the LCD object is created.
                    DanpungClimate.expectedWidthPx = 0;
                    DanpungClimate.projectionWidthPx = width;
                    return;
                }
            }
            w.selectViewport(width);
        } catch (Throwable unavailable) {
            log("CarPlay viewport unavailable");
        }
    }

    /** When one attach was first looked at and what the access point was then. Bluetooth thread only, diagnostics only. */
    private static final long FIRST_LOOK_MS = 1500L;
    private static long firstLookAt = -1L;
    private static int firstLookAp = -1;

    /**
     * The phone is about to be offered. True while the reply can still get ready, so that the caller may look again
     * shortly. The panel and the early width are read again first: a split chosen since then withdraws the reply here.
     */
    public static boolean attachMayWait() {
        Worker w = worker;
        if (w == null) return false;
        long now = CpLayoutDiag.clock();
        if (firstLookAt < 0 || now - firstLookAt > FIRST_LOOK_MS) {
            firstLookAt = now;
            firstLookAp = StartSession.accessPointCode();
        }
        if (DanpungClimate.screenWidthPx == 0) DanpungClimate.publishScreenWidth(w.context);
        int width = DanpungClimate.expectedWidth();
        if (width != DanpungClimate.expectedWidthPx) w.selectExpected(width);
        if (!w.preparing()) return false;
        // The worker holds its monitor while it writes files. Only wake it out of the slow part of its own sleep.
        if (w.lastState > 0 && CpLayoutDiag.clock() - w.armed >= FAST_WINDOW_MS
                && w.getState() == Thread.State.TIMED_WAITING) w.wake();
        return true;
    }

    /**
     * The attach decision is over. ageMs counts from the phone's arrival. end: 0 not held, also when the first look came
     * too late for it, 1 ended early, 2 held to the limit, 3 dropped, 4 the next look could not be posted.
     */
    public static void attachHeld(long ageMs, boolean held, int end) {
        Worker w = worker;
        if (w != null && end == 2) w.missed = true;
        try {
            int[] row = startNow();
            boolean aged = ageMs >= 0 && ageMs <= 60000;
            row[6] = aged ? CpLayoutDiag.clamp(CpLayoutDiag.clock() - ageMs, 0, CpLayoutDiag.MAX) : -1;
            row[8] = aged ? (int) ageMs : -1;
            row[9] = end;
            row[14] = firstLookAp;
            row[15] = StartSession.accessPointCode();
            firstLookAt = -1L;
            firstLookAp = -1;
            CpLayoutDiag.SENT.set(row);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** What the connection record (CpLayoutDiag.REC_STARTS) can tell right now, -1 for the rest. No lock, nothing written. */
    static int[] startNow() {
        Worker w = worker;
        int[] row = new int[CpLayoutDiag.STARTS_FIELDS];
        Arrays.fill(row, -1);
        row[0] = 1;
        row[7] = 0;
        String view = DanpungClimate.viewport(), stop = DanpungClimate.prop("sys.danpung.accstop");
        row[10] = "wide".equals(view) ? 1 : "split".equals(view) ? 2 : "compact".equals(view) ? 3 : 0;
        row[11] = DanpungClimate.widthWhy;
        if (w != null) {
            row[12] = w.lastState;
            row[13] = w.lastWhy;
        }
        row[16] = DanpungClimate.climateLink();
        row[17] = ("1".equals(DanpungClimate.prop(DanpungClimate.PROP_GUARD)) ? 1 : 0)
                | (DanpungClimate.isThemeGuarded() ? 2 : 0) | (DanpungClimate.isStdGuarded() ? 4 : 0);
        row[19] = "1".equals(stop) ? 1 : "0".equals(stop) ? 0 : -1;
        return row;
    }

    static synchronized void startAttachedWorker(Worker w) {
        w.registerWakeReceiver();
        w.setDaemon(true);
        try {
            w.start();
            worker = w;
        } catch (Throwable startError) {
            w.close();
            if (startError instanceof RuntimeException) throw (RuntimeException) startError;
            if (startError instanceof Error) throw (Error) startError;
            throw new RuntimeException(startError);
        }
    }

    public static synchronized void detach(Context context) {
        try {
            if (context == null) return;
            if (worker != null && worker.context == context) {
                boolean completed;
                synchronized (worker) {
                    completed = worker.running && worker.createdCount == 1L && worker.finalizedCount == 1L
                            && !worker.sessionLive && worker.earlyStartedAtMs < 0L && !worker.bootstrapActive
                            && CpLayoutDiag.cleanSetupEnded();
                    worker.close();
                }
                worker = null;
                DanpungClimate.detach(context, completed);
            }
        } catch (Throwable t) { log("theme unavailable"); }
    }

    public static synchronized void created() {
        // The lanes helper is added in a later DEX stage. Reset even with CP logging disabled.
        try {
            Class.forName("kr.danpung.DanpungProjectionNight").getMethod("newCpSession").invoke(null);
        } catch (Throwable unavailable) { }
        if (worker != null) worker.beginSession();
        else CpLayoutDiag.sessionCreated();
    }

    /** Runs DanpungClimate.started and CpLayoutDiag.sessionStarted outside DanpungTheme/Worker locks when accepted. */
    public static boolean started(int transport) {
        Worker w;
        synchronized (DanpungTheme.class) {
            w = worker;
        }
        ThemeChannels ch = null;
        if (w != null) {
            if (!w.acceptSessionStarted(transport)) return false;
            ch = w.channels();
        }
        try { DanpungClimate.started(transport); } catch (Throwable t) { log("climate unavailable"); }
        CpLayoutDiag.sessionStarted(transport, ch);
        return true;
    }

    public static synchronized void finalized(int transport) {
        finishCurrent(transport, -1);
    }

    public static synchronized boolean finishCurrent(int transport) {
        return finishCurrent(transport, -1);
    }

    /** A later created callback owns the active worker. An old finalize must not reset its
     * channels, counters, diagnostics or climate healthy timer. No session ID is on this callback. */
    public static synchronized boolean finishCurrent(int transport, int ownerDisconnect) {
        if (worker != null) return worker.finishSession(transport, ownerDisconnect);
        CpLayoutDiag.sessionEnded(transport, null, 0L, ownerDisconnect, -1);
        return true;
    }

    /** Wakes the theme worker promptly when wireless CarPlay bootstrap starts or expires. */
    public static void noteWirelessBootstrap() {
        Worker w;
        synchronized (DanpungTheme.class) {
            w = worker;
        }
        if (w != null) w.noteWirelessBootstrap();
    }

    /** CarPlayService.onSessionFailed reached the owner: shown as ce=1 on the next cpsessx end line. */
    public static void noteSessionFailed() {
        try { CpLayoutDiag.noteConnectionError(); } catch (Throwable ignored) { }
    }

    /** Marks any active pre-SETUP bootstrap episode as explicitly cancelled/aborted by Owner. */
    public static void cancelPreSession() {
        Worker w;
        synchronized (DanpungTheme.class) {
            w = worker;
        }
        if (w != null) w.cancelPreSession();
    }

    /** Asynchronously notifies DanpungProjectionOwner to detach half-open comp=4 iAP2 (never locks Owner on caller). */
    static void notifyOwnerBootstrapFailed(boolean guardTripped) {
        BootstrapFailHook hook = testBootstrapFailHook;
        if (hook != null) {
            hook.onBootstrapFailed(guardTripped);
            return;
        }
        try {
            Class.forName("com.ev6.cpwl.DanpungProjectionOwner")
                .getMethod("onThemeBootstrapFailed", boolean.class)
                .invoke(null, Boolean.valueOf(guardTripped));
        } catch (Throwable ignored) { }
    }

    static synchronized Worker currentWorker() {
        return worker;
    }

    static synchronized void reset() {
        if (worker != null) {
            worker.close();
            worker = null;
        }
        DanpungClimate.themeGuarded = false;
        readyToastSent.set(false);
        guardToastSent.set(false);
        testBootstrapFailHook = null;
    }

    static void clear(File dir, String... names) {
        for (String name : names) {
            new File(dir, name).delete();
            new File(dir, name + ".tmp").delete();
        }
    }

    /** Every appearance write and removal holds this leaf lock: one writer at a time on the shared .tmp file. */
    private static final Object APPEARANCE_LOCK = new Object();
    private static File appearanceDir;
    private static int appearanceMode = -1, appearanceSetting = -1, appearancePolicy = -1;

    /**
     * Both producers publish the policy together with its mode and wire setting. Recheck the
     * selection under the writer lock so a delayed call cannot label an old pair as the new policy.
     */
    public static boolean publishAppearance(File dir, int mode, int setting) {
        if (dir == null || (mode != 0 && mode != 1) || setting < CpAppearance.SETTING_AUTO
                || setting > CpAppearance.SETTING_ALWAYS) return false;
        synchronized (APPEARANCE_LOCK) {
            int policy = CpAppearance.recordPolicy(mode, setting, DanpungClimate.prop(CpAppearance.PROP),
                    DanpungClimate.prop(CpAppearance.OVERRIDE_PROP));
            if (policy < 0) return false;
            if (dir.equals(appearanceDir) && mode == appearanceMode && setting == appearanceSetting
                    && policy == appearancePolicy) return true;
            if (!publish(dir, APPEARANCE, CpAppearance.policyRow(Process.myPid(), policy, mode, setting).getBytes(StartSession.UTF8))) {
                return false;
            }
            appearanceDir = dir;
            appearanceMode = mode;
            appearanceSetting = setting;
            appearancePolicy = policy;
            return true;
        }
    }

    /** Removes the appearance record: hooks.c then keeps the OEM's values and the USER setting. */
    static void clearAppearance(File dir) {
        if (dir == null) return;
        synchronized (APPEARANCE_LOCK) {
            clear(dir, APPEARANCE);
            if (dir.equals(appearanceDir)) {
                appearanceDir = null;
                appearanceMode = appearanceSetting = appearancePolicy = -1;
            }
        }
    }

    /** Permissions precede every sensitive write; rename publishes one complete record. */
    static boolean publish(File dir, String name, byte[] bytes) {
        File tmp = new File(dir, name + ".tmp");
        try {
            if (!tmp.getCanonicalFile().equals(tmp.getAbsoluteFile())) return false;
            FileOutputStream stream = new FileOutputStream(tmp);
            try {
                if (!tmp.setReadable(false, false) || !tmp.setWritable(false, false) ||
                    !tmp.setExecutable(false, false) || !tmp.setReadable(true, true) || !tmp.setWritable(true, true)) return false;
                stream.write(bytes);
                stream.getFD().sync();
            } finally { stream.close(); }
            return tmp.renameTo(new File(dir, name));
        } catch (Exception e) { return false; }
        finally { tmp.delete(); }
    }

    static final class Worker extends Thread {
        final Context context;
        final File dir;
        final File flag;
        final File climateFlag;
        volatile boolean running = true;
        ThemeChannels channels;
        byte[] published;
        int[] publishedFacts;
        final long initialIdentityStamp;
        volatile int lastState = -1, lastWhy = -1;
        private int lastClimateOn = -1;
        private int lastBootstrapMode = CarPlayPolicy.S0;
        private long createdCount, finalizedCount;
        private long unstartedSinceMs = -1L, overlapSinceMs = -1L, switchMovedSinceMs = -1L;
        private long earlyStartedAtMs = -1L, unstartedFinalizeAtMs = -1L;
        private boolean sessionLive, overlapSkippedFinalize;
        private String startSwitchRaw;
        private int maxObservedTx, ackedTx;
        private boolean bootstrapActive, bootstrapCancelled;
        private int bootstrapStartTx, bootstrapCoalescedTx, supersededTx;
        private int bootstrapOwnerDisc;
        private long bootstrapStartMs = -1L, bootstrapFailAtMs = -1L, bootstrapSettleAtMs = -1L, supersededStartMs = -1L;
        private String bootstrapStartSwitchRaw;
        private int bootstrapPower = -1, supersededPower = -1;
        private BroadcastReceiver wakeReceiver;
        private boolean receiverRegistered;
        /** uptime in ms when the worker started or was last woken: the start of its fast window */
        volatile long armed = CpLayoutDiag.clock();
        /** An attach waited to the limit for nothing. The same reason holds no other phone until something changes. */
        volatile boolean missed;

        private long lastAppearanceRead = -1;
        private int publishedAppearance = -1;

        // The OEM manager returns false on a failed illumination read. Query its
        // Binder directly so that an unavailable service cannot manufacture night.
        static int vehicleAppearance() {
            try {
                String name = (String) Class.forName("com.hkmc.Service").getField("VIDEOSETUP_SERVICE").get(null);
                Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                        .invoke(null, name);
                if (binder == null) return -1;
                Class<?> api = Class.forName("com.hkmc.setup.IVideoSetupService");
                Object service = Class.forName("com.hkmc.setup.IVideoSetupService$Stub")
                        .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
                int dim = ((Integer) api.getMethod("getDim").invoke(service)).intValue();
                if (dim == 1 || dim == 2) return dim - 1;
                if (dim != 0 && dim != 3) return -1;
                return Boolean.TRUE.equals(api.getMethod("getIlluminateStatus").invoke(service)) ? 0 : 1;
            } catch (Exception unavailable) { return -1; }
            catch (LinkageError unavailable) { return -1; }
        }

        /** The car's day/night through the cp_appearance policy (auto/light/dark), at most once a second. */
        private void refreshAppearance(long now) {
            if (lastAppearanceRead >= 0 && now >= lastAppearanceRead && now-lastAppearanceRead < 1000L) return;
            lastAppearanceRead = now;
            int[] current = CpAppearance.resolve(vehicleAppearance(), DanpungClimate.prop(CpAppearance.PROP),
                    DanpungClimate.prop(CpAppearance.OVERRIDE_PROP));
            int mode = current[1], setting = current[2];
            if (mode < 0) {
                if (publishedAppearance < 0) return;
                clearAppearance(dir);
                publishedAppearance = -1;
            } else if (publishAppearance(dir, mode, setting)) {
                publishedAppearance = mode;
            }
        }

        Worker(Context context, File dir) {
            this(context, dir, new File(FLAG), new File(DanpungClimate.FLAG));
        }

        Worker(Context context, File dir, File flag, File climateFlag) {
            super("danpung-theme");
            this.context = context;
            this.dir = dir;
            this.initialIdentityStamp = new File(dir, IDENTITY).lastModified();
            this.flag = flag;
            this.climateFlag = climateFlag;
        }

        synchronized void registerWakeReceiver() {
            if (!running || context == null || receiverRegistered) return;
            try {
                IntentFilter filter = new IntentFilter();
                filter.addAction(ACTION_WIFI_AP);
                filter.addAction(ACTION_CONNECTIVITY);
                filter.addAction(ACTION_TETHER);
                BroadcastReceiver r = new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent intent) {
                        onWakeBroadcast(intent == null ? null : intent.getAction());
                    }
                };
                context.registerReceiver(r, filter);
                wakeReceiver = r;
                receiverRegistered = true;
            } catch (Throwable ignored) {
                wakeReceiver = null;
                receiverRegistered = false;
            }
        }

        synchronized void onWakeBroadcast(String action) {
            if (!running) return;
            int wk = wakeCode(action);
            if (wk == 0) return;
            log("theme wake src=" + wk + " up=" + CpLayoutDiag.uptime());
            CpLayoutDiag.themeWake(wk);
            wake();
        }

        synchronized void wake() {
            armed = CpLayoutDiag.clock();
            notifyAll();
        }

        synchronized ThemeChannels channels() { return channels; }

        synchronized long openSessions() {
            return createdCount > finalizedCount ? createdCount - finalizedCount : 0L;
        }

        synchronized boolean isBootstrapActive() { return bootstrapActive; }

        synchronized boolean isBootstrapSettling() { return bootstrapActive && bootstrapSettleAtMs >= 0L; }

        synchronized int maxObservedTx() { return maxObservedTx; }

        synchronized int ackedTx() { return ackedTx; }

        private void clearBootstrapFieldsLocked() {
            boolean wasActive = bootstrapActive;
            bootstrapActive = false;
            bootstrapCancelled = false;
            bootstrapStartTx = 0;
            bootstrapCoalescedTx = 0;
            supersededTx = 0;
            bootstrapOwnerDisc = 0;
            bootstrapStartMs = -1L;
            bootstrapFailAtMs = -1L;
            bootstrapSettleAtMs = -1L;
            supersededStartMs = -1L;
            bootstrapStartSwitchRaw = null;
            bootstrapPower = supersededPower = -1;
            if (wasActive && !sessionLive && earlyStartedAtMs < 0L && openSessions() == 0L) {
                CpLayoutDiag.forget();
            }
        }

        private void clearBootstrapEpisodeLocked(boolean consumeAll) {
            if (consumeAll) {
                ackedTx = maxObservedTx;
            } else if (bootstrapCoalescedTx > ackedTx) {
                ackedTx = bootstrapCoalescedTx;
            }
            clearBootstrapFieldsLocked();
        }

        private void resetBootstrapAllLocked() {
            if (dir != null) {
                int[] req = CpLayoutDiag.record(new File(dir, CpLayoutDiag.REC_REQUEST), 4);
                if (req != null && req[2] > maxObservedTx) maxObservedTx = req[2];
            }
            ackedTx = maxObservedTx;
            clearBootstrapFieldsLocked();
        }

        private void supersedeLocked(int tx, long now) {
            if (supersededTx == 0) {
                supersededStartMs = now;
                supersededPower = WirelessPolicy.powerCycle();
            }
            supersededTx = tx;
        }

        private void openBootstrapLocked(int tx, long now, int power) {
            if (!sessionLive && openSessions() == 0L) {
                CpLayoutDiag.prepareNextSession();
            }
            bootstrapActive = true;
            bootstrapCancelled = false;
            bootstrapStartTx = tx;
            bootstrapCoalescedTx = tx;
            supersededTx = 0;
            bootstrapOwnerDisc = 0;
            bootstrapStartMs = now;
            bootstrapFailAtMs = -1L;
            bootstrapSettleAtMs = -1L;
            supersededStartMs = -1L;
            bootstrapPower = power;
            bootstrapStartSwitchRaw = readSwitchProp();
        }

        private void armBootstrapSettleLocked(long now, int ownerDisconnect) {
            if (!bootstrapActive) return;
            if (ownerDisconnect == 1) bootstrapOwnerDisc = 1;
            if (bootstrapSettleAtMs < 0L) {
                bootstrapFailAtMs = now;
                bootstrapSettleAtMs = now + PRE_SESSION_SETTLE_MS;
            }
        }

        private void syncPreSessionTxLocked(long now) {
            if (dir == null || !running || healthGuarded() || !enabled(climateFlag, flag)) return;
            int[] req = CpLayoutDiag.record(new File(dir, CpLayoutDiag.REC_REQUEST), 4);
            if (req == null) return;
            int tx = req[2];
            int last = req[3];
            if (tx <= 0) return;
            boolean increased = tx > maxObservedTx;
            if (increased) maxObservedTx = tx;
            if (sessionLive) {
                ackedTx = maxObservedTx;
                if (bootstrapActive) clearBootstrapFieldsLocked();
                return;
            }
            if (maxObservedTx <= ackedTx) return;
            if (!increased && last != 1) return;

            // A fresh request after an ACC transition gets its own timeout,
            // even if the previous attempt is still settling or could coalesce.
            if (bootstrapActive && increased
                    && WirelessPolicy.powerInterrupted(supersededTx == 0 ? bootstrapPower : supersededPower)) {
                if (supersededTx > ackedTx) ackedTx = supersededTx;
                clearBootstrapEpisodeLocked(false);
            }
            if (!bootstrapActive) {
                openBootstrapLocked(maxObservedTx, now, WirelessPolicy.powerCycle());
                return;
            }
            if (maxObservedTx <= bootstrapCoalescedTx) return;

            if (bootstrapSettleAtMs >= 0L) {
                if (maxObservedTx > supersededTx) supersedeLocked(maxObservedTx, now);
                return;
            }
            if (openSessions() == 0L && bootstrapStartMs >= 0L
                    && (now < bootstrapStartMs || now - bootstrapStartMs >= PRE_SESSION_SUPERSEDE_MS)) {
                supersedeLocked(maxObservedTx, now);
                armBootstrapSettleLocked(now, 0);
                return;
            }
            bootstrapCoalescedTx = maxObservedTx;
        }

        private boolean settleBootstrapLocked(long now) {
            if (!bootstrapActive) return false;
            int startTx = bootstrapStartTx;
            int coalescedTx = bootstrapCoalescedTx;
            int nextTx = supersededTx;
            long nextStartMs = supersededStartMs;
            int nextPower = supersededPower;
            long startMs = bootstrapStartMs;
            long failMs = bootstrapFailAtMs >= 0L ? bootstrapFailAtMs : now;
            boolean cancelled = bootstrapCancelled || bootstrapOwnerDisc == 1;
            String startSw = bootstrapStartSwitchRaw;

            if (sessionLive) {
                clearBootstrapEpisodeLocked(true);
                return false;
            }
            if (nextTx == 0 && openSessions() > 0L) {
                bootstrapFailAtMs = -1L;
                bootstrapSettleAtMs = -1L;
                return false;
            }

            boolean setupMatched = nextTx > 0
                    ? CpLayoutDiag.hasMatchingSetupInRange(startTx, nextTx - 1)
                    : CpLayoutDiag.hasMatchingSetup(startTx);

            String endSw = readSwitchProp();
            boolean exempt = cancelled || setupMatched || WirelessPolicy.powerInterrupted(bootstrapPower)
                    || preSessionSwitchExempt(startSw, endSw, startMs, now);

            boolean trippedNow = false;
            boolean recordedFailure = false;
            if (!exempt && !healthGuarded()) {
                recordedFailure = true;
                trippedNow = CpLayoutDiag.recordPreSessionFailure(channels, startMs, failMs);
                log("theme pre-session failure tx=" + startTx + ".." + coalescedTx + " strikes="
                        + CpLayoutDiag.currentGuardStrikes() + " tripped=" + (trippedNow ? 1 : 0));
            }

            if (coalescedTx > ackedTx) ackedTx = coalescedTx;
            clearBootstrapFieldsLocked();

            if (trippedNow) {
                ackedTx = maxObservedTx;
                tripHealthGuard(context);
                withdrawGuardLocked();
                notifyOwnerBootstrapFailed(true);
                return true;
            }
            if (recordedFailure && nextTx <= 0) {
                notifyOwnerBootstrapFailed(false);
            }
            if (nextTx > ackedTx && !healthGuarded()) {
                openBootstrapLocked(nextTx, nextStartMs >= 0L ? nextStartMs : now, nextPower);
            }
            return false;
        }

        private boolean checkPreSessionLocked(long now) {
            if (!running || healthGuarded() || !enabled(climateFlag, flag)) return false;
            syncPreSessionTxLocked(now);
            if (!bootstrapActive) return false;
            if (bootstrapSettleAtMs < 0L) {
                if (bootstrapCancelled) {
                    clearBootstrapEpisodeLocked(true);
                    return false;
                }
                if (openSessions() == 0L && bootstrapStartMs >= 0L
                        && (now < bootstrapStartMs || now - bootstrapStartMs >= PRE_SESSION_TIMEOUT_MS)) {
                    if (CpLayoutDiag.hasMatchingSetup(bootstrapStartTx)) {
                        clearBootstrapEpisodeLocked(false);
                        return false;
                    }
                    armBootstrapSettleLocked(now, 0);
                }
            }
            if (bootstrapSettleAtMs >= 0L && (now < bootstrapFailAtMs || now >= bootstrapSettleAtMs)) {
                return settleBootstrapLocked(now);
            }
            return false;
        }

        synchronized void noteWirelessBootstrap() {
            if (!running) return;
            syncPreSessionTxLocked(CpLayoutDiag.clock());
            wake();
        }

        private void changeBootstrapModeLocked(int mode) {
            if (lastBootstrapMode != mode) {
                // Withhold the old reply even during a live-session hold.
                if (lastBootstrapMode != CarPlayPolicy.S0) {
                    clear(dir, READY, REPLY, KEY, GATE);
                    erasePublished();
                    if (channels != null) {
                        channels.close();
                        channels = null;
                    }
                    VehicleState.variant = "";
                    resetBootstrapAllLocked();
                }
                lastBootstrapMode = mode;
            }
        }

        synchronized void selectViewport(int width) {
            if (!running || (width == DanpungClimate.projectionWidthPx && DanpungClimate.expectedWidthPx == 0)) return;
            DanpungClimate.expectedWidthPx = 0;
            DanpungClimate.projectionWidthPx = width;
            viewportSelectedLocked();
        }

        synchronized void selectExpected(int width) {
            if (!running || DanpungClimate.projectionWidthPx != 0 || width == DanpungClimate.expectedWidthPx) return;
            DanpungClimate.expectedWidthPx = width;
            viewportSelectedLocked();
        }

        private void viewportSelectedLocked() {
            missed = false;
            CarPlayPolicy.forget();
            DanpungClimate.reportViewport();
            if (!"wide".equals(DanpungClimate.viewport())) {
                // No residual S2 iAP2 reply in the interval before the next
                // worker tick. The stock session may start immediately.
                changeBootstrapModeLocked(CarPlayPolicy.S0);
                clear(dir, READY, REPLY, KEY, GATE, LATCH, INFO_FIRST);
                DanpungClimate.clearIfAllOff(climateFlag, flag);
            }
            wake();
        }

        /**
         * Lock-free for the Bluetooth thread. True only while the reply can still get ready by waiting: the width is not
         * readable yet, or the listeners, the climate report or the hotspot are on their way. A chosen split, another
         * panel, a setting that is off, a guard and an unknown receiver identity end the wait at once.
         */
        boolean preparing() {
            if (!running || missed || healthGuarded() || !new File(dir, IDENTITY).isFile()
                    || !DanpungClimate.pairAllowed(climateFlag, flag)) return false;
            String view = DanpungClimate.viewport();
            if ("pending".equals(view)) return DanpungClimate.widthWhy == 2 || DanpungClimate.widthWhy == 4;
            if (!"wide".equals(view)) return false;
            int state = lastState, why = lastWhy;
            return state <= 0
                    || state == 1 && (why == WHY_LANES || why == WHY_LANES_MARKER || why == WHY_LISTENERS)
                    || state == 2 && (why == StartSession.WHY_WIFI || why == StartSession.WHY_AP
                            || why == StartSession.WHY_KEY || why == StartSession.WHY_ADDRESS);
        }

        synchronized void cancelPreSession() {
            if (!running) return;
            syncPreSessionTxLocked(CpLayoutDiag.clock());
            if (bootstrapActive) {
                bootstrapCancelled = true;
                clearBootstrapEpisodeLocked(true);
            }
        }

        private void resetSessionHoldLocked() {
            finalizedCount = createdCount;
            sessionLive = false;
            overlapSkippedFinalize = false;
            unstartedSinceMs = -1L;
            overlapSinceMs = -1L;
            switchMovedSinceMs = -1L;
            earlyStartedAtMs = -1L;
            unstartedFinalizeAtMs = -1L;
            startSwitchRaw = null;
            CpLayoutDiag.holdDepth = 0L;
        }

        synchronized void beginSession() {
            long now = CpLayoutDiag.clock();
            lastAppearanceRead = -1L;
            if (running && enabled(climateFlag, flag)) refreshAppearance(now);
            expireOrphanHoldLocked(now);
            syncPreSessionTxLocked(now);
            unstartedFinalizeAtMs = -1L;
            long prevOpen = openSessions();
            if (prevOpen > 0 && !sessionLive && unstartedSinceMs >= 0
                    && (now < unstartedSinceMs || now - unstartedSinceMs > OVERLAP_HOLD_MS)) {
                finalizedCount = createdCount;
                prevOpen = 0L;
                overlapSinceMs = -1L;
                overlapSkippedFinalize = false;
            } else if (prevOpen > 0 && overlapSkippedFinalize && overlapSinceMs >= 0
                    && (now < overlapSinceMs || now - overlapSinceMs > OVERLAP_HOLD_MS)) {
                finalizedCount = createdCount;
                prevOpen = 0L;
                overlapSinceMs = -1L;
                overlapSkippedFinalize = false;
                sessionLive = false;
            }
            createdCount++;
            if (createdCount - finalizedCount > 2L) {
                finalizedCount = createdCount - 2L;
            }
            long open = openSessions();
            switchMovedSinceMs = -1L;
            if (prevOpen == 0L && earlyStartedAtMs >= 0L) {
                earlyStartedAtMs = -1L;
                sessionLive = true;
                unstartedSinceMs = -1L;
                if (startSwitchRaw == null) startSwitchRaw = readSwitchProp();
            } else {
                sessionLive = false;
                unstartedSinceMs = now;
                startSwitchRaw = readSwitchProp();
                VsChannel.keys = new VsChannel.KeyReads();
                CpLayoutDiag.sessionCreated();
            }
            if (open > 1L) {
                overlapSinceMs = now;
                overlapSkippedFinalize = false;
            }
            CpLayoutDiag.holdDepth = open;
            wake();
        }

        synchronized boolean acceptSessionStarted(int transport) {
            long now = CpLayoutDiag.clock();
            expireOrphanHoldLocked(now);
            syncPreSessionTxLocked(now);
            long open = openSessions();
            if (open == 0L && unstartedFinalizeAtMs >= 0L
                    && now >= unstartedFinalizeAtMs && now - unstartedFinalizeAtMs <= OVERLAP_HOLD_MS) {
                unstartedFinalizeAtMs = -1L;
                return false;
            }
            unstartedFinalizeAtMs = -1L;
            if (open == 0L) {
                earlyStartedAtMs = now;
                startSwitchRaw = readSwitchProp();
                VsChannel.keys = new VsChannel.KeyReads();
            } else {
                sessionLive = true;
                unstartedSinceMs = -1L;
                earlyStartedAtMs = -1L;
                if (startSwitchRaw == null) startSwitchRaw = readSwitchProp();
            }
            // Session reached onSessionStarted: hand off guard evaluation to post-SETUP lifecycle
            // while preserving unified CpLayoutDiag.guardStrikes until sy==1 or (wasLive && dur>=60).
            clearBootstrapEpisodeLocked(true);
            CpLayoutDiag.holdDepth = open;
            wake();
            return true;
        }

        synchronized void onSessionStarted(int transport) {
            if (acceptSessionStarted(transport)) {
                CpLayoutDiag.sessionStarted(transport, channels);
            }
        }

        synchronized boolean finishSession(int transport) {
            return finishSession(transport, -1);
        }

        synchronized boolean finishSession(int transport, int ownerDisconnect) {
            long now = CpLayoutDiag.clock();
            syncPreSessionTxLocked(now);
            if (earlyStartedAtMs >= 0L && (now < earlyStartedAtMs || now - earlyStartedAtMs > OVERLAP_HOLD_MS)) {
                earlyStartedAtMs = -1L;
            }
            if (unstartedFinalizeAtMs >= 0L && (now < unstartedFinalizeAtMs || now - unstartedFinalizeAtMs > OVERLAP_HOLD_MS)) {
                unstartedFinalizeAtMs = -1L;
            }
            long openNow = openSessions();
            if (openNow > 1L && overlapSinceMs >= 0L && (now < overlapSinceMs || now - overlapSinceMs > OVERLAP_HOLD_MS)) {
                finalizedCount = createdCount - 1L;
                overlapSinceMs = -1L;
                overlapSkippedFinalize = false;
                CpLayoutDiag.holdDepth = 1L;
            }
            long depthBefore = openSessions();
            boolean wasStarted = sessionLive;
            if (createdCount > finalizedCount) finalizedCount++;
            long remaining = openSessions();
            CpLayoutDiag.holdDepth = remaining;
            if (remaining > 0L) {
                overlapSkippedFinalize = true;
                return false;
            }
            sessionLive = false;
            overlapSkippedFinalize = false;
            unstartedSinceMs = -1L;
            overlapSinceMs = -1L;
            switchMovedSinceMs = -1L;
            earlyStartedAtMs = -1L;
            if (!wasStarted && depthBefore > 0L) {
                unstartedFinalizeAtMs = now;
            }
            String endSwitch = readSwitchProp();
            int sw = switchMoved(startSwitchRaw, endSwitch);
            startSwitchRaw = null;
            boolean hadMatchingSetup = bootstrapActive && CpLayoutDiag.hasMatchingSetup(bootstrapStartTx);
            int strikesBefore = CpLayoutDiag.currentGuardStrikes();
            boolean trippedNow = CpLayoutDiag.sessionEnded(transport, channels, depthBefore, ownerDisconnect, sw);
            if (channels != null) channels.endSession();
            if (trippedNow) {
                clearBootstrapEpisodeLocked(true);
                tripHealthGuard(context);
                withdrawGuardLocked();
                notifyOwnerBootstrapFailed(true);
            } else if (bootstrapActive) {
                boolean postSetupHandled = hadMatchingSetup || wasStarted
                        || CpLayoutDiag.currentGuardStrikes() > strikesBefore || transport != 1;
                if (postSetupHandled || ownerDisconnect != 0 || bootstrapCancelled ||
                        (sw == 1 && switchEvent(3, endSwitch, null, 0, 0) != 1)) {
                    clearBootstrapEpisodeLocked(true);
                } else {
                    armBootstrapSettleLocked(now, ownerDisconnect);
                }
            }
            wake();
            return true;
        }

        private void expireOrphanHoldLocked(long now) {
            if (earlyStartedAtMs >= 0L && (now < earlyStartedAtMs || now - earlyStartedAtMs > OVERLAP_HOLD_MS)) {
                earlyStartedAtMs = -1L;
            }
            if (unstartedFinalizeAtMs >= 0L && (now < unstartedFinalizeAtMs || now - unstartedFinalizeAtMs > OVERLAP_HOLD_MS)) {
                unstartedFinalizeAtMs = -1L;
            }
            long open = openSessions();
            if (open <= 0L) return;
            if (!sessionLive && unstartedSinceMs >= 0L && now >= unstartedSinceMs && now - unstartedSinceMs > ORPHAN_HOLD_MS) {
                resetSessionHoldLocked();
                CpLayoutDiag.clearSessionCreated();
                CpLayoutDiag.forget();
                if (bootstrapActive) {
                    if (bootstrapCancelled) {
                        clearBootstrapEpisodeLocked(true);
                    } else {
                        armBootstrapSettleLocked(now, 0);
                    }
                }
                return;
            }
            if (open > 1L && overlapSinceMs >= 0L && (now < overlapSinceMs || now - overlapSinceMs > OVERLAP_HOLD_MS)) {
                finalizedCount = createdCount - 1L;
                overlapSinceMs = -1L;
                overlapSkippedFinalize = false;
                CpLayoutDiag.holdDepth = 1L;
                open = 1L;
            }
            if (open == 1L && sessionLive) {
                if (switchMoved(startSwitchRaw, readSwitchProp()) == 1) {
                    if (switchMovedSinceMs < 0L) {
                        switchMovedSinceMs = now;
                    } else if (now >= switchMovedSinceMs && now - switchMovedSinceMs > ORPHAN_HOLD_MS) {
                        resetSessionHoldLocked();
                        CpLayoutDiag.forget();
                    }
                } else {
                    switchMovedSinceMs = -1L;
                }
            }
        }

        private void withdrawGuardLocked() {
            if (!running) return;
            boolean enteringGuard = lastState != 5;
            // A stock fallback may have been created while theme publication was suspended.
            if (enteringGuard && openSessions() == 0 && earlyStartedAtMs < 0) {
                resetSessionHoldLocked();
                CpLayoutDiag.clearSessionCreated();
            }
            resetBootstrapAllLocked();
            clear(dir, READY, REPLY, KEY);
            if (channels != null) {
                channels.close();
                channels = null;
            }
            erasePublished();
            VehicleState.variant = "";
            state(5, WHY_HEALTH_GUARD);
            if (enteringGuard || new File(dir, DanpungClimate.READY).exists()) {
                DanpungClimate.clearIfAllOff(climateFlag, flag);
            }
            lastClimateOn = 0;
        }

        synchronized void close() {
            if (!running) {
                erasePublished();
                return;
            }
            running = false;
            clearAppearance(dir);
            if (receiverRegistered) {
                receiverRegistered = false;
                BroadcastReceiver r = wakeReceiver;
                wakeReceiver = null;
                try {
                    if (context != null && r != null) context.unregisterReceiver(r);
                } catch (Throwable ignored) { }
            }
            resetSessionHoldLocked();
            resetBootstrapAllLocked();
            CpLayoutDiag.clearSessionCreated();
            if (channels != null) {
                channels.close();
                channels = null;
            }
            erasePublished();
            VehicleState.variant = "";
            if (lastBootstrapMode != CarPlayPolicy.S0) clear(dir, READY, REPLY, KEY);
            notifyAll();
        }

        synchronized void state(int value, int why) {
            if (value == lastState && why == lastWhy) return;
            missed = false;
            int prevState = lastState, prevWhy = lastWhy;
            lastState = value;
            lastWhy = why;
            log("theme state=" + value + " why=" + why + " up=" + CpLayoutDiag.uptime()
                + " (0 off, 1 waiting listeners, 2 waiting local identity or Wi-Fi, 3 ready, 4 held, 5 guarded)");
            CpLayoutDiag.theme(value, why);
            if (lastBootstrapMode == CarPlayPolicy.S2 && (value == 3 || value == 4)
                    && prevState == 2 && prevWhy == StartSession.WHY_IDENTITY_ABSENT) {
                if (readyToastSent.compareAndSet(false, true)) {
                    showToast(context, TOAST_READY);
                }
            }
        }

        // Keep the published frame throughout a created..finalized interval. Readiness may
        // still go away when the listeners are down. Switching off always withdraws both.
        synchronized void withdrawIfIdle(boolean settingOn) {
            if (!running) return;
            clear(dir, READY);
            if (openSessions() == 0L || !settingOn) {
                clear(dir, REPLY);
                erasePublished();
            }
        }

        synchronized boolean holdFrame(byte[] frame, boolean settingOn) {
            if (openSessions() == 0L || !settingOn) return false;
            if (frame == null) {
                state(2, StartSession.why);
            } else {
                boolean same = Arrays.equals(frame, published) && new File(dir, REPLY).isFile();
                state(same ? 3 : 4, 0);
                Arrays.fill(frame, (byte) 0);
            }
            return true;
        }

        private void consumeManualRetry() {
            String request = DanpungClimate.prop(PROP_RETRY);
            if (!request.startsWith("q") || request.length() > 12) return;
            // Consume once even if a session starts, the worker restarts or the request expires.
            DanpungClimate.setProp(PROP_RETRY, "busy");
            if (!"busy".equals(DanpungClimate.prop(PROP_RETRY))) return;
            long issued;
            try { issued = Long.parseLong(request.substring(1)); }
            catch (NumberFormatException malformed) { return; }
            long age = CpLayoutDiag.clock() / 1000L - issued;
            if (issued < 0 || age < 0 || age > 5 || openSessions() != 0 || earlyStartedAtMs >= 0 || bootstrapActive
                    || !enabled(climateFlag, flag)
                    || !"1".equals(DanpungClimate.prop(PROP_GUARD))
                    || !CpLayoutDiag.retryGuardWhenIdle()) return;
            resetBootstrapAllLocked();
            guardToastSent.set(false);
            armed = CpLayoutDiag.clock();
            DanpungClimate.setProp(PROP_RETRY, "done");
        }

        synchronized void refresh() {
            if (!running) return;
            consumeManualRetry();
            long now = CpLayoutDiag.clock();
            expireOrphanHoldLocked(now);
            boolean climateOn = DanpungClimate.controlsOn(climateFlag);
            int mode = bootstrapMode(climateFlag, flag);
            boolean themed = mode == CarPlayPolicy.S2;
            changeBootstrapModeLocked(mode);
            if (mode == CarPlayPolicy.S0) {
                resetSessionHoldLocked();
                CpLayoutDiag.clearSessionCreated();
                if (!climateOn && lastClimateOn == 1) {
                    clear(dir, LATCH, INFO_FIRST);
                }
                DanpungClimate.clearIfAllOff(climateFlag, flag);
                lastClimateOn = climateOn ? 1 : 0;
                state(0, "1".equals(DanpungClimate.prop(PROP)) ? WHY_FLAG : WHY_PROPERTY);
                return;
            }
            if (themed && healthGuarded()) {
                resetBootstrapAllLocked();
                CpLayoutDiag.markGuardTripped();
                withdrawGuardLocked();
                return;
            }
            refreshAppearance(now);
            if (themed && checkPreSessionLocked(now)) {
                return;
            }
            lastClimateOn = climateOn ? 1 : 0;
            DanpungClimate.evaluate("theme setting", climateFlag, flag);
            if (!DanpungClimate.up || !new File(dir, DanpungClimate.READY).isFile()) {
                withdrawIfIdle(bootstrapMode(climateFlag, flag) == mode);
                int why = DanpungClimate.up ? WHY_LANES_MARKER
                    : DanpungClimate.crashGuardTripped(dir) ? WHY_CLIMATE_GUARD : WHY_LANES;
                state(1, why);
                return;
            }
            if (themed && (channels == null || !channels.alive())) {
                if (channels != null) channels.close();
                withdrawIfIdle(enabled(climateFlag, flag));
                clear(dir, KEY);
                channels = new ThemeChannels(dir);
                channels.start();
            }
            if (themed && !channels.ready()) {
                withdrawIfIdle(enabled(climateFlag, flag));
                state(1, WHY_LISTENERS);
                return;
            }
            VehicleState.variant = themed ? "DBX" : ""; // Variant belongs to the signed asset only.
            if (bootstrapMode(climateFlag, flag) != mode) {
                clear(dir, READY, REPLY, KEY);
                return;
            }
            File ready = new File(dir, READY);
            if (!ready.isFile() && !publish(dir, READY, (Process.myPid() + "\n").getBytes(StartSession.UTF8))) {
                state(1, WHY_MARKER);
                return;
            }
            int[] facts = new int[9];
            byte[] frame = StartSession.build(context, dir, facts, themed);
            if (holdFrame(frame, bootstrapMode(climateFlag, flag) == mode)) {
                if (publishedFacts != null)
                    CpLayoutDiag.frame(publishedFacts, StartSession.identityMatch(published, new File(dir, IDENTITY), initialIdentityStamp));
                return;
            }
            if (frame == null || bootstrapMode(climateFlag, flag) != mode) {
                clear(dir, REPLY);
                erasePublished();
                if (bootstrapMode(climateFlag, flag) != mode) clear(dir, READY, KEY);
                state(2, frame == null ? StartSession.why : WHY_PUBLISH);
                if (frame != null) Arrays.fill(frame, (byte) 0);
                return;
            }
            if (!Arrays.equals(frame, published) || !new File(dir, REPLY).isFile()) {
                if (bootstrapMode(climateFlag, flag) != mode || !publish(dir, REPLY, frame)
                        || bootstrapMode(climateFlag, flag) != mode) {
                    clear(dir, READY, REPLY);
                    erasePublished();
                    Arrays.fill(frame, (byte) 0);
                    state(2, WHY_PUBLISH);
                    return;
                }
                erasePublished();
                published = frame;
            } else Arrays.fill(frame, (byte) 0);
            publishedFacts = facts;
            CpLayoutDiag.frame(facts, StartSession.identityMatch(published, new File(dir, IDENTITY), initialIdentityStamp));
            state(3, 0);
        }

        synchronized void erasePublished() {
            if (published != null) Arrays.fill(published, (byte) 0);
            published = null;
            publishedFacts = null;
            CpLayoutDiag.clearFrame();
        }

        @Override public void run() {
            try {
                while (running) {
                    try { refresh(); } catch (Throwable t) {
                        withdrawIfIdle(enabled(climateFlag, flag));
                        log("theme waiting: " + t.getClass().getSimpleName());
                        try { state(1, WHY_THREW); } catch (Throwable ignored) { }
                    }
                    
                    CpLayoutDiag.requestSeen();
                    try { DanpungClimate.guardTick(); } catch (Throwable ignored) { }
                    CpLayoutDiag.startsTick();
                    synchronized (this) {
                        if (running) {
                            long waitMs = (bootstrapActive || bootstrapSettleAtMs >= 0L)
                                    ? FAST_MS : period(lastState, CpLayoutDiag.clock() - armed);
                            wait(waitMs);
                        }
                    }
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { close(); }
        }
    }
}
