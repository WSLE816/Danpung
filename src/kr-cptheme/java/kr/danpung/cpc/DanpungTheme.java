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
import kr.danpung.dnative.NativeFiles;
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
     
    static final long FAST_MS = 250, FAST_WINDOW_MS = 90000;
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
        return WirelessPolicy.decide(876,enabled(climateFlag,themeFlag)?1:0);
    }

    static boolean healthGuarded() {
        return DanpungClimate.isThemeGuarded();
    }

    static void tripHealthGuard(Context context) {
        DanpungClimate.themeGuarded = true;
        // A guard must survive a full or delayed diagnostics queue.
        DanpungClimate.setProp(PROP_GUARD, "1");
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
    /**
     * The phone is about to be offered. True while the reply can still get ready, so that the caller may look again
     * shortly. The panel and the early width are read again first: a split chosen since then withdraws the reply here.
     */
    public static boolean attachMayWait() {
        Worker w = worker;
        if (w == null) return false;
        long now = CpLayoutDiag.clock();
        boolean first = WirelessPolicy.decide(448,0,0,0,0,
                w.firstLookAt < 0 ? -1 : now - w.firstLookAt,0)==1;
        if (first) {
            w.firstLookAt = now;
            w.firstLookAp = StartSession.accessPointCode();
        }
        if (DanpungClimate.screenWidthPx == 0) DanpungClimate.publishScreenWidth(w.context);
        int width = DanpungClimate.expectedWidth();
        if (width != DanpungClimate.expectedWidthPx) w.selectExpected(width);
        if (!w.preparing() || w != worker) return false;
        if (WirelessPolicy.decide(447,w.lastState,first?1:0,0,0,CpLayoutDiag.clock()-w.armed,0)==1)
            w.wake();
        return true;
    }

    /**
     * The attach decision is over. ageMs counts from the phone's arrival. end: 0 not held, also when the first look came
     * too late for it, 1 ended early, 2 held to the limit, 3 dropped, 4 the next look could not be posted.
     */
    public static void attachHeld(long ageMs, boolean held, int end) {
        Worker w = worker;
        int initial = w == null ? -1 : w.firstLookAp;
        if (w != null) {
            if (WirelessPolicy.decide(880,end,0,0,0,w.firstLookAt,0)==1) w.missed = true;
            w.firstLookAt = -1L;
            w.firstLookAp = -1;
        }
        try {
            int[] row = startReadings();
            int recorded = (int) WirelessPolicy.evaluate(501, end, initial, StartSession.accessPointCode(),
                    row, CpLayoutDiag.clock(), ageMs);
            if (recorded == 1) CpLayoutDiag.SENT.set(row);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** What the connection record (CpLayoutDiag.REC_STARTS) can tell right now, -1 for the rest. No lock, nothing written. */
    static int[] startNow() {
        int[] row = startReadings();
        return WirelessPolicy.evaluate(501, -1, 0, 0, row, 0, 0) == 1 ? row : null;
    }

    private static int[] startReadings() {
        Worker w = worker;
        int[] row = new int[CpLayoutDiag.STARTS_FIELDS];
        Arrays.fill(row, -1);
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
                    completed = WirelessPolicy.decide(878,worker.running?1:0,worker.holds[2],
                            worker.boot[2],CpLayoutDiag.cleanSetupEnded()?1:0)==1;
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
        Worker w=currentWorker();
        int ticket=0;
        ThemeChannels ch=null;
        if (w!=null) synchronized (w) {
            if (!w.acceptSessionStarted(transport)) return false;
            ticket=w.sessionEpoch;
            ch=w.channels;
        }
        if (!current(w,ticket)) return false;
        try { DanpungClimate.started(transport); } catch (Throwable t) { log("climate unavailable"); }
        if (!current(w,ticket)) return false;
        CpLayoutDiag.sessionStarted(transport, ch);
        return true;
    }

    private static boolean current(Worker w,int ticket) {
        return WirelessPolicy.decide(879,worker==w?1:0,w==null||w.running?1:0,0,0,
                ticket,w==null?0:w.sessionEpoch)==1;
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
        Worker w=currentWorker();
        if (w != null) w.noteWirelessBootstrap();
    }

    /** CarPlayService.onSessionFailed reached the owner: shown as ce=1 on the next cpsessx end line. */
    public static void noteSessionFailed() {
        try { CpLayoutDiag.noteConnectionError(); } catch (Throwable ignored) { }
    }

    /** Marks any active pre-SETUP bootstrap episode as explicitly cancelled/aborted by Owner. */
    public static void cancelPreSession() {
        Worker w=currentWorker();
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

    /**
     * Both producers publish the policy together with its mode and wire setting. Recheck the
     * selection under the writer lock so a delayed call cannot label an old pair as the new policy.
     */
    public static boolean publishAppearance(File dir, int mode, int setting) {
        if (dir == null) return false;
        synchronized (APPEARANCE_LOCK) {
            int policy = CpAppearance.recordPolicy(mode, setting, DanpungClimate.prop(CpAppearance.PROP),
                    DanpungClimate.prop(CpAppearance.OVERRIDE_PROP));
            if (policy < 0) return false;
            String line=CpAppearance.policyRow(Process.myPid(), policy, mode, setting);
            if (line==null) return false;
            byte[] bytes=line.getBytes(StartSession.UTF8);
            return matchesFile(dir,APPEARANCE,bytes) || publish(dir, APPEARANCE, bytes);
        }
    }

    private static boolean matchesFile(File dir, String name, byte[] bytes) {
        if (bytes==null) return false;
        byte[] copy=null;
        try {
            File target=new File(dir,name);
            if (!target.isFile() || target.length()!=bytes.length ||
                    !target.getAbsoluteFile().equals(target.getCanonicalFile())) return false;
            copy=NativeFiles.prefix(target,bytes.length+1);
            return Arrays.equals(bytes,copy);
        } catch (java.io.IOException ignored) { return false; }
        finally { if (copy!=null) Arrays.fill(copy,(byte)0); }
    }

    /** Removes the appearance record: hooks.c then keeps the OEM's values and the USER setting. */
    static void clearAppearance(File dir) {
        if (dir == null) return;
        synchronized (APPEARANCE_LOCK) {
            clear(dir, APPEARANCE);
        }
    }

    /** Permissions precede every sensitive write; rename publishes one complete record. */
    static boolean publish(File dir, String name, byte[] bytes) {
        try {
            return NativeFiles.Store.publish(dir, name, name+".tmp", null, bytes, bytes.length, true);
        } catch (Exception e) { return false; }
    }

    static final class Worker extends Thread {
        // Do not acquire this worker's monitor on the SPP offer path. A signal
        // that arrives during file I/O must still be visible at tryAcquire.
        private final java.util.concurrent.Semaphore refreshSignal = new java.util.concurrent.Semaphore(0);
        private volatile long firstLookAt = -1L;
        private volatile int firstLookAp = -1;
        final Context context;
        final File dir;
        final File flag;
        final File climateFlag;
        volatile boolean running = true;
        private long offer;
        private volatile int sessionEpoch;
        ThemeChannels channels;
        byte[] published;
        int[] publishedFacts;
        final long initialIdentityStamp;
        volatile int lastState = -1, lastWhy = -1;
        private int lastClimateOn = -1;
        private int lastBootstrapMode = CarPlayPolicy.S0;
        // Private to this worker. The Rust transition returns platform effects.
        private final int[] holds = new int[13];
        private String startSwitchRaw;
        // Worker-scoped request window. Numeric state and deadlines are owned by d-wireless.
        private final int[] boot = new int[15];
        private String bootstrapStartSwitchRaw;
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
            return WirelessPolicy.videoSetup(null)[0];
        }

        /** The car's day/night through the cp_appearance policy (auto/light/dark), at most once a second. */
        private void refreshAppearance(long now) {
            if (WirelessPolicy.decide(743, 0, 0, 0, 0, now, lastAppearanceRead) != 1) return;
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

        void wake() {
            armed = CpLayoutDiag.clock();
            if (refreshSignal.availablePermits() == 0) refreshSignal.release();
        }

        synchronized ThemeChannels channels() { return channels; }

        synchronized long openSessions() { return holds[0]; }

        private int transition(int event,int moved,long now) {
            int plan=(int)WirelessPolicy.evaluate(81,event,moved,startSwitchRaw==null?1:0,holds,now,0);
            if (plan<0) throw new IllegalStateException("theme session");
            if ((plan&64)!=0) startSwitchRaw=null;
            if ((plan&1)!=0) startSwitchRaw=readSwitchProp();
            if ((plan&2)!=0) VsChannel.keys=new VsChannel.KeyReads();
            if ((plan&4)!=0) CpLayoutDiag.sessionCreated();
            CpLayoutDiag.holdDepth=holds[0];
            return plan;
        }

        synchronized boolean isBootstrapActive() { return boot[2] > 0; }
        synchronized boolean isBootstrapSettling() { return boot[14] != 0; }
        synchronized int maxObservedTx() { return boot[0]; }
        synchronized int ackedTx() { return boot[1]; }

        private long stamp(int i) { return ((long)boot[i+1] << 32) | (boot[i] & 0xffffffffL); }

        private int episode(int event, int tx, int flag, long now) {
            long live = (holds[2]&1) | (openSessions() != 0 ? 2 : 0);
            int step = (int)WirelessPolicy.evaluate(80, event, tx, flag, boot, now, live);
            if (step < 0) return 0;
            if ((step & 1) != 0) {
                bootstrapStartSwitchRaw = null;
                if (live == 0 && (holds[2]&4)==0) CpLayoutDiag.forget();
            }
            if ((step & 2) != 0) {
                if (live == 0) CpLayoutDiag.prepareNextSession();
                bootstrapStartSwitchRaw = readSwitchProp();
            }
            return step;
        }

        private void resetBootstrapAllLocked() {
            int[] req = dir == null ? null : CpLayoutDiag.record(new File(dir, CpLayoutDiag.REC_REQUEST), 4);
            episode(1, req == null ? 0 : req[2], 0, 0);
        }

        private void syncPreSessionTxLocked(long now) {
            if (dir == null || !running || healthGuarded() || !enabled(climateFlag, flag)) return;
            int[] req = CpLayoutDiag.record(new File(dir, CpLayoutDiag.REC_REQUEST), 4);
            if (req != null) episode(3, req[2], req[3], now);
        }

        private boolean checkPreSessionLocked(long now) {
            if (!running || healthGuarded() || !enabled(climateFlag, flag)) return false;
            syncPreSessionTxLocked(now);
            int step = episode(4, 0, 0, now);
            if (step == 4) {
                episode(CpLayoutDiag.hasMatchingSetup(boot[2]) ? 5 : 2, 0, 0, now);
                return false;
            }
            if (step != 8) return false;
            int startTx = boot[2], coalescedTx = boot[3], nextTx = boot[4];
            long startMs = stamp(8), failMs = stamp(10);
            boolean setupMatched = nextTx > 0
                    ? CpLayoutDiag.hasMatchingSetupInRange(startTx, nextTx - 1)
                    : CpLayoutDiag.hasMatchingSetup(startTx);
            String endSw = readSwitchProp();
            boolean recorded = WirelessPolicy.decide(761, boot[5], setupMatched ? 1 : 0,
                    WirelessPolicy.powerInterrupted(boot[6]) ? 1 : 0,
                    preSessionSwitchExempt(bootstrapStartSwitchRaw, endSw, startMs, now) ? 1 : 0,
                    healthGuarded() ? 1 : 0, 0) == 1;
            boolean tripped = false;
            if (recorded) {
                tripped = CpLayoutDiag.recordPreSessionFailure(channels, startMs, failMs);
                log("theme pre-session failure tx=" + startTx + ".." + coalescedTx + " strikes="
                        + CpLayoutDiag.currentGuardStrikes() + " tripped=" + (tripped ? 1 : 0));
            }
            episode(5, 0, tripped ? 1 : healthGuarded() ? 2 : 0, now);
            if (tripped) {
                tripHealthGuard(context);
                withdrawGuardLocked();
                notifyOwnerBootstrapFailed(true);
            } else if (recorded && nextTx <= 0) {
                notifyOwnerBootstrapFailed(false);
            }
            return tripped;
        }

        synchronized void noteWirelessBootstrap() {
            if (!running) return;
            syncPreSessionTxLocked(CpLayoutDiag.clock());
            wake();
        }

        private void releaseListeners() {
            if (channels != null) channels.close();
            channels = null;
            erasePublished();
            VehicleState.variant = "";
        }

        private void changeBootstrapModeLocked(int mode) {
            int action=WirelessPolicy.decide(877,lastBootstrapMode,mode);
            if (action==0) return;
            if (action!=1) {
                clear(dir,READY,REPLY,KEY,GATE);
                releaseListeners();
                resetBootstrapAllLocked();
            }
            lastBootstrapMode=mode;
        }

        void selectViewport(int width) { select(0,width); }
        void selectExpected(int width) { select(1,width); }

        private synchronized void select(int source,int width) {
            int action=WirelessPolicy.decide(875,source,width,DanpungClimate.projectionWidthPx,
                    DanpungClimate.expectedWidthPx,running?1:0,0);
            if (action<=0) return;
            ++offer;
            if (action==1) DanpungClimate.projectionWidthPx=width;
            DanpungClimate.expectedWidthPx=action==2 ? width : 0;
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
            if (WirelessPolicy.decide(762, running ? 1 : 0, missed ? 1 : 0, healthGuarded() ? 1 : 0,
                    new File(dir, IDENTITY).isFile() ? 0 : 1,
                    DanpungClimate.pairAllowed(climateFlag, flag) ? 1 : 0, 0) != 1) return false;
            String view = DanpungClimate.viewport();
            int screen = "pending".equals(view) ? 0 : "wide".equals(view) ? 2 : 1;
            return WirelessPolicy.decide(443,screen,DanpungClimate.widthWhy,lastState,lastWhy) == 1;
        }

        synchronized void cancelPreSession() {
            if (!running) return;
            syncPreSessionTxLocked(CpLayoutDiag.clock());
            if (isBootstrapActive()) {
                episode(1, 0, 0, 0);
            }
        }

        private void resetSessionHoldLocked() {
            transition(0,0,0);
        }

        synchronized void beginSession() {
            if (!running) return;
            ++sessionEpoch;
            long now=CpLayoutDiag.clock();
            lastAppearanceRead=-1L;
            if (running && enabled(climateFlag,flag)) refreshAppearance(now);
            expireOrphanHoldLocked(now);
            syncPreSessionTxLocked(now);
            transition(2,0,now);
            wake();
        }

        synchronized boolean acceptSessionStarted(int transport) {
            if (!running) return false;
            long now=CpLayoutDiag.clock();
            expireOrphanHoldLocked(now);
            syncPreSessionTxLocked(now);
            if ((transition(3,0,now)&8)==0) return false;
            ++sessionEpoch;
            // A matching start passes guard ownership to the post-SETUP path.
            episode(1,0,0,0);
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
            if (!running) return false;
            long now = CpLayoutDiag.clock();
            syncPreSessionTxLocked(now);
            int plan=transition(4,0,now);
            if ((plan&16)==0) return false;
            ++sessionEpoch;
            long depthBefore=plan>>>8;
            boolean wasStarted=(plan&32)!=0;
            String endSwitch = readSwitchProp();
            int sw = switchMoved(startSwitchRaw, endSwitch);
            startSwitchRaw = null;
            boolean hadMatchingSetup = isBootstrapActive() && CpLayoutDiag.hasMatchingSetup(boot[2]);
            int strikesBefore = CpLayoutDiag.currentGuardStrikes();
            boolean trippedNow = CpLayoutDiag.sessionEnded(transport, channels, depthBefore, ownerDisconnect, sw);
            if (channels != null) channels.endSession();
            if (trippedNow) {
                episode(1, 0, 0, 0);
                tripHealthGuard(context);
                withdrawGuardLocked();
                notifyOwnerBootstrapFailed(true);
            } else if (isBootstrapActive()) {
                boolean switched = sw == 1 && switchEvent(3, endSwitch, null, 0, 0) != 1;
                int reason = WirelessPolicy.bits(hadMatchingSetup, wasStarted, switched);
                int action = WirelessPolicy.decide(746, transport, ownerDisconnect, reason, 0,
                        CpLayoutDiag.currentGuardStrikes(), strikesBefore);
                if (action == 1) episode(1, 0, 0, 0);
                if (action == 2) episode(2, ownerDisconnect, 0, now);
            }
            wake();
            return true;
        }

        private void expireOrphanHoldLocked(long now) {
            int moved=(holds[2]&1)!=0?switchMoved(startSwitchRaw,readSwitchProp()):0;
            int plan=transition(1,moved,now);
            if ((plan&128)!=0) CpLayoutDiag.clearSessionCreated();
            if ((plan&64)!=0) CpLayoutDiag.forget();
            if ((plan&128)!=0 && isBootstrapActive()) episode(2,0,0,now);
        }

        private void withdrawGuardLocked() {
            if (!running) return;
            boolean enteringGuard = lastState != 5;
            // A stock fallback may have been created while theme publication was suspended.
            if (WirelessPolicy.decide(747, lastState, holds[0], holds[2]) == 1) {
                resetSessionHoldLocked();
                CpLayoutDiag.clearSessionCreated();
            }
            resetBootstrapAllLocked();
            clear(dir, READY, REPLY, KEY);
            releaseListeners();
            state(5, WHY_HEALTH_GUARD);
            if (enteringGuard || new File(dir, DanpungClimate.READY).exists()) {
                DanpungClimate.clearIfAllOff(climateFlag, flag);
            }
            lastClimateOn = 0;
        }

        synchronized void close() {
            if (!running) return;
            running = false;
            ++sessionEpoch;
            ++offer;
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
            releaseListeners();
            if (lastBootstrapMode != CarPlayPolicy.S0) clear(dir, READY, REPLY, KEY);
            refreshSignal.release();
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
            if (WirelessPolicy.decide(744, lastBootstrapMode, value, prevState, prevWhy) == 1
                    && readyToastSent.compareAndSet(false, true)) showToast(context, TOAST_READY);
        }

        // Keep the published frame throughout a created..finalized interval. Readiness may
        // still go away when the listeners are down. Switching off always withdraws both.
        private boolean retainReply(boolean settingOn) {
            return WirelessPolicy.decide(745, holds[0], settingOn ? 1 : 0) == 1;
        }

        synchronized void withdrawIfIdle(boolean settingOn) {
            if (!running) return;
            clear(dir, READY);
            if (!retainReply(settingOn)) {
                clear(dir, REPLY);
                erasePublished();
            }
        }

        private static final int ERASE=256, PUBLISH=512, RETAIN=1024, WITHDRAW=2048, ANNOUNCE=4096;

        private void consumeManualRetry() {
            String request = DanpungClimate.prop(PROP_RETRY);
            if (WirelessPolicy.decide(885,request.isEmpty()?0:request.charAt(0),request.length())!=1) return;
            // Consume once even if a session starts, the worker restarts or the request expires.
            DanpungClimate.setProp(PROP_RETRY, "busy");
            if (!CpLayoutDiag.retryGuardWhenIdle(request, holds[0], holds[2],
                    isBootstrapActive(), enabled(climateFlag, flag))) return;
            resetBootstrapAllLocked();
            guardToastSent.set(false);
            armed = CpLayoutDiag.clock();
            DanpungClimate.setProp(PROP_RETRY, "done");
        }

        private int listeners(int mode) {
            ThemeChannels ch=channels;
            return WirelessPolicy.decide(881,mode,ch!=null&&ch.alive()?1:0,
                    ch!=null&&ch.ready()?1:0);
        }

        synchronized void refresh() {
            if (!running) return;
            long visit=++offer;
            consumeManualRetry();
            long now = CpLayoutDiag.clock();
            expireOrphanHoldLocked(now);
            boolean climateOn = DanpungClimate.controlsOn(climateFlag);
            int mode = bootstrapMode(climateFlag, flag);
            boolean themed = mode == CarPlayPolicy.S2;
            changeBootstrapModeLocked(mode);
            int flags = ("1".equals(DanpungClimate.prop(PROP)) ? 1 : 0)
                    | (climateOn ? 2 : 0) | (themed && healthGuarded() ? 4 : 0);
            int start = WirelessPolicy.decide(758,mode,flags,lastClimateOn);
            if (start < 0) { clear(dir, READY, REPLY, KEY); erasePublished(); return; }
            if (start != 0 && start != WHY_HEALTH_GUARD) {
                resetSessionHoldLocked();
                CpLayoutDiag.clearSessionCreated();
                if ((start & 256) != 0) clear(dir, LATCH, INFO_FIRST);
                DanpungClimate.clearIfAllOff(climateFlag, flag);
                lastClimateOn = climateOn ? 1 : 0;
                state(0, start & 255);
                return;
            }
            if (start == WHY_HEALTH_GUARD) {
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
            if (offer!=visit) return;
            boolean up = DanpungClimate.up;
            int reason = WirelessPolicy.decide(759,up ? 1 : 0,
                    !up && DanpungClimate.crashGuardTripped(dir) ? 1 : 0,
                    up && new File(dir, DanpungClimate.READY).isFile() ? 1 : 0);
            if (reason != 0) {
                withdrawIfIdle(bootstrapMode(climateFlag, flag) == mode);
                state(1, reason);
                return;
            }
            int listener= listeners(mode);
            if (listener==1) {
                if (channels != null) channels.close();
                withdrawIfIdle(enabled(climateFlag, flag));
                clear(dir, KEY);
                channels = new ThemeChannels(dir);
                channels.start();
                listener=listeners(mode);
            }
            if (listener!=3) {
                withdrawIfIdle(enabled(climateFlag, flag));
                state(1, WHY_LISTENERS);
                return;
            }
            VehicleState.variant = "DBX"; // Only after both S2 listeners are ready.
            if (bootstrapMode(climateFlag, flag) != mode) {
                clear(dir, READY, REPLY, KEY);
                return;
            }
            byte[] pid=(Process.myPid()+"\n").getBytes(StartSession.UTF8);
            int[] facts = new int[9];
            byte[] frame = StartSession.build(context, dir, facts, themed);
            try {
                int files = (frame!=null && Arrays.equals(frame,published)?1:0)
                        | (matchesFile(dir,REPLY,published)?0:2) | (matchesFile(dir,READY,pid)?0:4);
                boolean current = bootstrapMode(climateFlag, flag) == mode;
                int plan = WirelessPolicy.decide(760,holds[0],current ? 1 : 0,
                        frame != null ? 1 : 0,files,visit,offer);
                if (plan==0) return;
                if ((plan & WITHDRAW)!=0) clear(dir, READY);
                if (plan < 0 || (plan & ERASE) != 0) {
                    clear(dir, REPLY);
                    if (!current || plan < 0) clear(dir, READY, KEY);
                    erasePublished();
                    state(2, frame == null ? StartSession.why : WHY_PUBLISH);
                    return;
                }
                if ((plan & PUBLISH) != 0) {
                    if (bootstrapMode(climateFlag, flag) != mode || !publish(dir, REPLY, frame)
                            || bootstrapMode(climateFlag, flag) != mode) {
                        clear(dir, READY, REPLY);
                        erasePublished();
                        state(2, WHY_PUBLISH);
                        return;
                    }
                    erasePublished();
                    published = frame;
                }
                if ((plan & ANNOUNCE)!=0 && (bootstrapMode(climateFlag,flag)!=mode
                        || !publish(dir, READY, pid) || bootstrapMode(climateFlag,flag)!=mode)) {
                    clear(dir, READY);
                    state(1, WHY_MARKER);
                    return;
                }
                if ((plan & RETAIN) == 0) publishedFacts = facts;
                if (publishedFacts != null)
                    CpLayoutDiag.frame(publishedFacts, StartSession.identityMatch(published, new File(dir, IDENTITY), initialIdentityStamp));
                state(plan & 255, frame==null ? StartSession.why
                        : (plan&(WITHDRAW|RETAIN))==(WITHDRAW|RETAIN) ? WHY_PUBLISH : 0);
            } finally {
                if (frame != null && frame != published) Arrays.fill(frame, (byte) 0);
            }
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
                    refreshSignal.drainPermits();
                    if (!running) break;
                    try { refresh(); } catch (Throwable t) {
                        withdrawIfIdle(enabled(climateFlag, flag));
                        log("theme waiting: " + t.getClass().getSimpleName());
                        try { state(1, WHY_THREW); } catch (Throwable ignored) { }
                    }
                    
                    if (!running) break;
                    CpLayoutDiag.requestSeen();
                    try { DanpungClimate.guardTick(); } catch (Throwable ignored) { }
                    CpLayoutDiag.startsTick();
                    if (running) {
                        int waitMs = WirelessPolicy.decide(445,lastState,isBootstrapActive()?1:0,0,0,
                                CpLayoutDiag.clock()-armed,0);
                        if (waitMs<=0) break;
                        refreshSignal.tryAcquire(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { close(); }
        }
    }
}
