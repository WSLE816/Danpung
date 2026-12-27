// SPDX-License-Identifier: GPL-3.0-or-later

// uiSync, iAP channel, cluster sink or experiment files). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import kr.danpung.usbexisting.WirelessPolicy;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Process;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.io.File;
import java.io.FileWriter;
import java.lang.ref.WeakReference;
import kr.danpung.dnative.DCarPlayBridge;

public final class DanpungClimate {
    static final String TAG = "DanpungClimate";
    static final String READY = "danpung-cpc.ready";
    static final String GUARD = "danpung-cpc.guard";
    static final String[] KEYS = { "cpc-vs-0.key", "cpc-vs-1.key" };
    static final String FLAG = "/data/nemesis/danpung-control/cpclimate.on";
    static final String THEME_FLAG = "/data/nemesis/danpung-control/cptheme.on";
    static final String PROP_ON = "persist.danpung.cp.climate";
    static final String PROP_GUARD = "sys.danpung.cpc.guard";
    static final String PROP_THEME = "persist.danpung.cp.theme";
    static final String PROP_THEME_GUARD = "sys.danpung.cptheme.guard";
    /** S1(표준 외관·공조) 2회 연속 실패 가드: 23자, 시스템 속성 이름 한도(31자) 안. */
    static final String PROP_STD_GUARD = "sys.danpung.cpstd.guard";
    static final String STD_GUARD = "cpstd.guard";
    /** S1 가드: 무선 S1 세션이 시작 후 이 시간 안에 끝나면 1회 실패, HEALTHY 이상 유지되면 실패 횟수를 지운다. */
    static final long STD_STRIKE_MS = 10000L, STD_HEALTHY_MS = 60000L;
    static volatile boolean themeGuarded;
    static volatile boolean stdGuarded;
    /** 호스트 시험 전용: -1이면 DCarPlayBridge 바인딩을 따르고 0/1이면 그 값으로 고정한다. */
    static volatile int carplayOverride = -1;
    /** 호스트 시험 전용: -1이면 DCarPlayBridge 공조 레일 결속을 따르고 0/1이면 그 값으로 고정한다. */
    static volatile int climateOverride = -1;
    /** danpung-cpc.ready를 이 프로세스가 게시한 동안의 상태와 마지막 caps 게시값(DCP2 caps_mask). */
    static volatile boolean readyMarked;
    static volatile int capsPublished = -1;
    private static int stdStrikes;
    private static long stdStartMs = -1L;
    private static String stdStartSwitch;
    private static int stdPower = -1;
    static volatile int screenWidthPx;
    // DiPO creates a receiver before the phone negotiates features. A wide
    // panel alone is not evidence of a full-width projection.
    static volatile int projectionWidthPx;
    /** 1920 while stock's own split setting promises a full-width receiver and none was created yet, else 0. */
    static volatile int expectedWidthPx;
    /**
     * Why expectedWidth() last answered as it did: 0 full (setting and LCD size agree), 1 the real width is known,
     * 2 panel width unread, 3 another panel, 4 stock's answer missing or unreadable, 5 split chosen after the LCD size
     * was taken, 6 split, 7 full by the setting while the LCD size is still split. Only 2 and 4 can change by waiting.
     */
    static volatile int widthWhy;
    static final String PROP_VIEW = "sys.danpung.cpview";

    static File dir;
    static volatile File activeClimateFlag = new File(FLAG);
    static volatile File activeThemeFlag = new File(THEME_FLAG);
    static volatile Context application;
    static CrashGuard guard;
    private static WeakReference<Context> service;
    private static long serviceGeneration;
    private static boolean sessionActive, startedReady, endedReady;
    // This start's own crash guard stamp. All under the class monitor.
    private static long quietSince = -1L, stampAt;
    private static int stampOut;            // 0 in the file, 1 out: ignition off, 2 out: calm
    private static boolean stampParked;     // the ignition was already off when it was written
    /** the lanes and the car reader of this process */
    static VsChannel[] lanes;
    static VehicleState[] state;
    /** 프로세스의 공조 레일: null(미판정) → "dcore" 또는 "off". dcore → off 단방향만 허용한다. */
    static volatile String rail;
    static volatile File activeControl;
    static volatile File activeBootId;
    static DCoreClimateClient dcore;
    static volatile boolean up;
    static volatile boolean rearDefrost;
    static volatile int healthyTicket;
    static String lastOffWhy;
    static int suppressedOffLogs;
    static boolean lastOffWasCrashGuard;
    static boolean lastOffWasFileError;

    interface LogSink {
        void log(String message);
    }
    static volatile LogSink testLog;

    private DanpungClimate() {
    }

    static void log(String message) {
        LogSink sink = testLog;
        if (sink != null) {
            sink.log(message);
            return;
        }
        try {
            Log.i(TAG, message);
        } catch (Throwable t) {
            // host test: no android.util.Log
        }
    }

    // Cache only the two framework entry points. Values can change during
    // every session and are always read from the actual Android service.
    private static java.lang.reflect.Method propertyMethod(String name, Class<?>... parameters) {
        try { return Class.forName("android.os.SystemProperties").getMethod(name, parameters); }
        catch (Throwable unavailable) { return null; }
    }

    private static final java.lang.reflect.Method GET = propertyMethod("get", String.class);
    private static final java.lang.reflect.Method SET = propertyMethod("set", String.class, String.class);

    static String prop(String key) {
        try {
            Object v = GET == null ? null : GET.invoke(null, key);
            return v == null ? "" : (String) v;
        } catch (Throwable t) {
            return "";
        }
    }

    static void setProp(String key, String value) {
        try {
            if (SET != null) SET.invoke(null, key, value == null ? "" : value);
        } catch (Throwable t) {
            // host test without set() or unavailable
        }
    }

    /** the owner deletes the marker before anything else; this does it again for a direct caller */
    public static void clearReady(File files) {
        ready(false);
        capsPublished = -1;
        try {
            new File(files, READY).delete();
            new File(files, READY + ".tmp").delete();
            new File(files, CpClimateCatalog.CAPS).delete();
            new File(files, CpClimateCatalog.CAPS+".tmp").delete();
        } catch (Throwable t) {
            // nothing to delete
        }
    }

    /** DCore가 보고한 장비 마스크만 danpung-cpc.ready 전에 게시한다. 레일이 없으면 공조를 열지 않는다. */
    static synchronized boolean publishInitialCaps(File files, int pid) {
        if (files == null || !controlsOn() || "1".equals(prop(PROP_GUARD))) return false;
        int mask = dcore == null ? -1 : dcore.connectedCaps();
        return mask >= 0 && ((new File(files, CpClimateCatalog.CAPS).isFile() && capsPublished == mask)
                || publishCaps(files, pid, mask));
    }

    /** CAPS 파일과 DCP2 caps_mask가 같은 값을 말하도록 게시 성공 시에만 메모리 값을 갱신한다. */
    private static boolean publishCaps(File files, int pid, int mask) {
        if (!CpClimateCatalog.publish(files, pid, mask)) return false;
        capsPublished = mask;
        return true;
    }

    /** DCP2 caps_mask: 준비 표식이 서 있을 때의 게시값, 아니면 -1(공조 미준비). */
    static int readyCapsMask() {
        int caps = capsPublished;
        return readyMarked && caps >= 0 ? caps : -1;
    }

    static synchronized boolean publishCapabilities(VehicleState.Car source, int mask, int previous) {
        if (source == null || source != dcore || dir == null || dcore.connectedCaps() != mask
                || !controlsOn() || "1".equals(prop(PROP_GUARD)))
            return false;
        int pid = Process.myPid();
        boolean published = (previous == mask && capsPublished == mask && new File(dir, CpClimateCatalog.CAPS).isFile())
                || publishCaps(dir, pid, mask);
        if (published && allListening(lanes) && !new File(dir, READY).isFile())
            writeReady(dir, pid);
        if (published) CarPlayPolicy.refresh();
        return published;
    }

    static synchronized void capabilitiesLost(DCoreClimateClient source) {
        if (source != null && source == dcore && dir != null) clearReady(dir);
    }

    private static void ready(boolean value) {
        if (readyMarked == value) return;
        readyMarked = value;
        panelChanged();
    }

    public static void panelChanged() {
        CpMusicPanel.changed();
    }

    private static boolean publishReady(File files, int pid) {
        if (!publishInitialCaps(files, pid)) return false;
        if (new File(files, READY).isFile()) {
            ready(true);
            return true;
        }
        return writeReady(files, pid);
    }

    /** Read display widthPixels from WindowManager (real metrics preferred) or Resources; 0 if unavailable. */
    public static int readScreenWidth(Context context) {
        if (context == null) return 0;
        try {
            Object svc = context.getSystemService(Context.WINDOW_SERVICE);
            if (svc instanceof WindowManager) {
                Display display = ((WindowManager) svc).getDefaultDisplay();
                if (display != null) {
                    DisplayMetrics dm = new DisplayMetrics();
                    try {
                        display.getRealMetrics(dm);
                    } catch (Throwable ignored) {
                        display.getMetrics(dm);
                    }
                    if (dm.widthPixels > 0) return dm.widthPixels;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Resources res = context.getResources();
            DisplayMetrics dm = res != null ? res.getDisplayMetrics() : null;
            if (dm != null && dm.widthPixels > 0) return dm.widthPixels;
        } catch (Throwable ignored) {
        }
        return 0;
    }

    /** Publish real panel metrics via DCP2. The receiver never reads a width file. */
    public static int publishScreenWidth(Context context) {
        int width = readScreenWidth(context);
        if (width > 0) screenWidthPx = width;
        return width;
    }

    /**
     * DipoService fills its LCD size from the current user's split setting in onCreate, before CarPlayService exists.
     * fx() compares the active width with the full width and fy() reads the setting again; both are public on V039 and
     * V040. The setting alone decides: where the two disagree, our createDipo hook takes the LCD size again before the
     * receiver exists. A missing or unreadable answer is 0: wait for the created receiver. Preparation only, the created
     * receiver's own width always replaces this one.
     */
    static int expectedWidth() {
        if (projectionWidthPx != 0) { widthWhy = 1; return 0; }
        int panel = screenWidthPx;
        if (panel != 1920) { widthWhy = panel == 0 ? 2 : 3; return 0; }
        try {
            Class<?> type = Class.forName("com.daudio.app.dipo.service.DipoService");
            Object dipo = type.getMethod("bC").invoke(null);
            if (dipo != null) {
                Object full = type.getMethod("fx").invoke(dipo), split = type.getMethod("fy").invoke(dipo);
                if (full instanceof Boolean && split instanceof Boolean) {
                    boolean lcd = ((Boolean) full).booleanValue();
                    if (((Boolean) split).booleanValue()) { widthWhy = lcd ? 5 : 6; return 0; }
                    widthWhy = lcd ? 0 : 7;
                    return 1920;
                }
            }
        } catch (Exception unreadable) {
            // below
        } catch (LinkageError unreadable) {
            // below
        }
        widthWhy = 4;
        return 0;
    }

    static String viewport() {
        int screen = screenWidthPx, video = projectionWidthPx;
        if (video == 0 && screen == 1920) video = expectedWidthPx;
        if (screen > 0 && screen != 1920) return "compact";
        if (video == 1920) return "wide";
        if (video > 0 && screen == 1920) return "split";
        return "pending";
    }

    static void reportViewport() {
        String view = viewport();
        setProp(PROP_VIEW, view);
        log("cpview v=1 panel=" + screenWidthPx + " video=" + projectionWidthPx + " view=" + view);
    }

    /** libDCarPlay.so의 CarPlay DCL1 클라이언트 결속(호스트 시험은 climateOverride로 고정). */
    static boolean nativeClimate() {
        int forced = climateOverride;
        if (forced >= 0) return forced == 1;
        try {
            return DCarPlayBridge.climateAvailable();
        } catch (Throwable unavailable) {
            return false;
        }
    }

    /** 첫 attach에서 한 번 판정한다. 킬스위치·충돌 퓨즈·레일 미결속이면 "off"이며 대체 경로는 없다. */
    static synchronized String selectRail(File control, File bootId) {
        if (rail != null) return rail;
        boolean on;
        try {
            on = ClimateAuthority.enabled(control, bootId) && nativeClimate();
        } catch (Throwable unavailable) {
            on = false;
        }
        rail = on ? ClimateAuthority.DCORE : ClimateAuthority.OFF;
        if (!on) log("climate rail off (fail-closed): stock CarPlay only");
        return rail;
    }

    static boolean dcoreRail() {
        return ClimateAuthority.DCORE.equals(rail);
    }

    /** Diagnostics only: 0 rail off, else DCoreClimateClient.linkState(). */
    static int climateLink() {
        DCoreClimateClient client = dcore;
        return !dcoreRail() ? 0 : client == null ? 1 : client.linkState();
    }

    static boolean railOff() {
        return ClimateAuthority.OFF.equals(rail);
    }

    static boolean dcoreStillAuthorized() {
        if (!dcoreRail()) return false;
        File ctrl = activeControl;
        File bootId = activeBootId;
        if (ctrl == null || bootId == null) return false;
        try {
            return ClimateAuthority.enabled(ctrl, bootId) && nativeClimate();
        } catch (Throwable unavailable) {
            return false;
        }
    }

    static void checkRail() {
        if (dcoreRail() && !dcoreStillAuthorized()) revoke();
    }

    /** DiPO의 킬스위치·퓨즈가 서면 CP 준비 표식을 철회하고 CP의 DCL1 연결을 닫는다. */
    static void revoke() {
        DCoreClimateClient client;
        synchronized (DanpungClimate.class) {
            if (!dcoreRail()) return;
            rail = ClimateAuthority.OFF;
            CpMusicPanel.request(0);
            client = dcore;
            dcore = null;
            if (dir != null) clearReady(dir);
            if (VsChannel.car == client) VsChannel.car = null;
            if (state != null) {
                synchronized (state) {
                    if (state[0] != null && state[0].car == client) state[0].car = null;
                }
            }
        }
        log("climate rail off (fail-closed): kill switch or crash fuse");
        if (client != null) client.shutdown();
        CarPlayPolicy.refresh();
    }

    static void awaitWorker(Thread worker) {
        boolean interrupted = false;
        while (worker.isAlive()) {
            try { worker.join(); }
            catch (InterruptedException wake) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** CarPlayService.onCreate (also a new service instance in the same process). */
    public static void attach(Context context) {
        attach(context, ClimateAuthority.CONTROL, ClimateAuthority.BOOT_ID);
    }

    static void attach(Context context, File control, File bootId) {
        try {
            File files = context != null ? context.getFilesDir() : null;
            if (files == null) return;
            synchronized (DanpungClimate.class) {
                if (service == null || service.get() != context || !files.equals(dir)) {
                    service = new WeakReference<Context>(context);
                    serviceGeneration++;
                    healthyTicket++;
                    CpMusicPanel.request(0);
                    guard = new CrashGuard(new File(files, GUARD));
                    sessionActive = startedReady = endedReady = false;
                    forgetStamp();
                }
                if (activeControl == null && control != null) activeControl = control;
                if (activeBootId == null && bootId != null) activeBootId = bootId;
                selectRail(control, bootId);
                application = context.getApplicationContext();
                dir = files;
                CarPlayPolicy.forget();
                clearReady(files);
                clearKeys(files);
                publishScreenWidth(context);
                expectedWidthPx = expectedWidth();
            reportViewport();
                if (dcoreRail() && dcoreStillAuthorized()) startDcore();
            }
            checkRail();
            evaluate("attach");
        } catch (Throwable t) {
            log("climate off: " + t.getClass().getName());
        }
    }

    static void evaluate(String when) {
        evaluate(when, new File(FLAG), new File(THEME_FLAG));
    }

    static boolean allListening(VsChannel[] ls) {
        return ls != null && ls.length == 2 && ls[0] != null && ls[1] != null
                && ls[0].server != null && ls[1].server != null;
    }

    static void onLaneListening(VsChannel ch) {
        // Capability delivery can precede either listener. Do not wait for a
        // second climate report and never publish policy under the lane lock.
        if (listenerChanged(ch)) CarPlayPolicy.refresh();
    }

    private static synchronized boolean listenerChanged(VsChannel ch) {
        VsChannel[] cur = lanes;
        if (cur == null || (cur[0] != ch && cur[1] != ch)) return false;
        boolean listening = allListening(cur);
        if (up == listening) return false;
        up = listening;
        if (!listening) {
            if (dir != null) clearReady(dir);
            return true;
        }
        if (dir == null || !publishReady(dir, Process.myPid())) return false;
        log("climate on (rear defroster " + (rearDefrost ? "on" : "off") + ")");
        return true;
    }

    /** Evaluates the start gate and deduplicates repeated climate-off logs (1 on entry, 1 on reason change, 1 on exit). */
    static synchronized String evaluateGate(String when, String sharedSetting, boolean sharedFlag, File files, long nowMs) {
        String why = decide(sharedSetting, sharedFlag, guard, nowMs);
        if (why != null) {
            if (!why.startsWith("crash guard") && "1".equals(prop(PROP_GUARD)) && guard != null) {
                int active = guard.count(nowMs);
                if (active >= 0 && active < CrashGuard.STARTS) setProp(PROP_GUARD, "0");
            }
            if (files != null) clearReady(files);
            boolean isCg = why.startsWith("crash guard");
            boolean isFe = isCg && why.indexOf("file_error") >= 0;
            if (lastOffWhy == null) {
                lastOffWhy = why;
                suppressedOffLogs = 0;
                lastOffWasCrashGuard = isCg;
                lastOffWasFileError = isFe;
                log("climate off (" + when + "): " + why);
            } else if (why.equals(lastOffWhy)) {
                suppressedOffLogs++;
            } else {
                int sup = suppressedOffLogs;
                lastOffWhy = why;
                suppressedOffLogs = 0;
                lastOffWasCrashGuard = isCg;
                lastOffWasFileError = isFe;
                log("climate off (" + when + "): " + why + " (suppressed=" + sup + ")");
            }
            return why;
        }
        if (lastOffWhy != null) {
            int sup = suppressedOffLogs;
            String reason = lastOffWasCrashGuard ? (lastOffWasFileError ? "file_error" : "expired") : "enabled";
            lastOffWhy = null;
            suppressedOffLogs = 0;
            lastOffWasCrashGuard = false;
            lastOffWasFileError = false;
            log("climate block recovered (" + when + ", reason=" + reason + ", suppressed=" + sup + ")");
        }
        if (files != null) log("cpcguard v=1 gen=" + serviceGeneration + " ev=1");
        return null;
    }

    /** Settings and flag read again; the climate side starts once, the marker follows them. */
    static void evaluate(String when, final File climateFlag, final File themeFlag) {
        checkRail();
        synchronized (DanpungClimate.class) {
            evaluateLocked(when, climateFlag, themeFlag);
        }
        CarPlayPolicy.refresh();
    }

    private static void evaluateLocked(String when, final File climateFlag, final File themeFlag) {
        File files = dir;
        if (files == null) return;
        activeClimateFlag = climateFlag;
        activeThemeFlag = themeFlag;
        boolean pair = controlsOn(climateFlag);
        rearDefrost = pair;
        if (!pair) {
            clearReady(files);
            clearKeys(files);
            return;
        }
        if (lanes != null) {
            if ("1".equals(prop(PROP_GUARD))) setProp(PROP_GUARD, "0");
            up = allListening(lanes);
            startCar();
            if (up) {
                int pid = Process.myPid();
                publishReady(files, pid);
            } else {
                clearReady(files);
            }
            return;
        }
        long wall = System.currentTimeMillis();
        if (evaluateGate(when, "1", true, files, wall) != null) {
            return;
        }
        stampAt = wall;
        stampOut = 0;
        stampParked = ignitionOff();
        quietSince = VehicleState.monoMs();
        VsChannel.Log out = new VsChannel.Log() {
            @Override
            public void log(String m) {
                DanpungClimate.log(m);
            }
        };
        if (state == null) state = new VehicleState[1];
        VsChannel[] made = new VsChannel[2];
        for (int lane = 0; lane < made.length; lane++)
            made[lane] = new VsChannel(lane, files, out, state, made);
        lanes = made;
        for (VsChannel ch : made) ch.start();
        if (controlsOn(climateFlag)) startCar();
        // Both listeners call onLaneListening after bind. If DCore connects
        // last, publishCapabilities completes the same gate. No timer needed.
    }

    /** Silent off-state reconciliation: removes readiness marker and retained keys when both switches are off. */
    static synchronized void clearIfAllOff() {
        clearIfAllOff(new File(FLAG), new File(THEME_FLAG));
    }

    /**
     * The theme worker's tick while S2 is not requested. S1 (climate without theme) starts its lanes from here, so
     * a runtime cp_climate change takes effect before the next session; the policy frame follows every tick.
     */
    static void clearIfAllOff(File climateFlag, File themeFlag) {
        boolean start;
        synchronized (DanpungClimate.class) {
            File files = dir;
            if (files == null) return;
            rearDefrost = controlsOn(climateFlag);
            if (!rearDefrost) {
                clearReady(files);
                clearKeys(files);
            }
            start = rearDefrost && lanes == null;
        }
        if (start) evaluate("climate setting", climateFlag, themeFlag);
        else CarPlayPolicy.refresh();
    }

    static boolean isThemeGuarded() {
        return themeGuarded || "1".equals(prop(PROP_THEME_GUARD));
    }

    static boolean isStdGuarded() {
        File files = dir;
        return stdGuarded || "1".equals(prop(PROP_STD_GUARD)) || (files != null && new File(files, STD_GUARD).isFile());
    }

    /** libDCarPlay.so의 libCarPlayCore 바인딩(sys.danpung.d.carplay=1과 같은 판정). 없으면 모든 차종이 S0이다. */
    static boolean carplayRail() {
        int forced = carplayOverride;
        if (forced >= 0) return forced == 1;
        try {
            return DCarPlayBridge.carplayAvailable();
        } catch (Throwable unavailable) {
            return false;
        }
    }

    static boolean climateRequested(File climateFlag) {
        return "wide".equals(viewport()) && climateFlag != null && "1".equals(prop(PROP_ON)) && climateFlag.isFile();
    }

    static boolean themeRequested(File themeFlag) {
        return "wide".equals(viewport()) && themeFlag != null && "1".equals(prop(PROP_THEME)) && themeFlag.isFile();
    }

    /**
     * S2 requested: cp_climate=on and cp_theme=on, the CarPlay rail bound and S1 not guarded. The S2 (theme) guard is
     * the theme worker's own check, so S2 falls back to S1 rather than S0.
     */
    static boolean pairRequested(File climateFlag, File themeFlag) {
        return climateRequested(climateFlag) && themeRequested(themeFlag) && !isStdGuarded() && carplayRail();
    }

    /** Everything that S2 and its climate need except the screen: could it be offered if the receiver turns out full? */
    static boolean pairAllowed(File climateFlag, File themeFlag) {
        return climateFlag != null && themeFlag != null && "1".equals(prop(PROP_ON)) && climateFlag.isFile()
                && "1".equals(prop(PROP_THEME)) && themeFlag.isFile() && !isStdGuarded() && carplayRail() && !railOff();
    }

    /** S0, S1 or S2 for the active settings (wired sessions are S0 in the native layer regardless). */
    static int mode() {
        return CarPlayPolicy.mode(carplayRail(), climateRequested(activeClimateFlag), themeRequested(activeThemeFlag),
                isStdGuarded(), isThemeGuarded());
    }

    static boolean themeOn() {
        return themeOn(activeThemeFlag);
    }

    /** S2: the theme channels and the theme layout. */
    static boolean themeOn(File themeFlag) {
        return !isThemeGuarded() && pairRequested(activeClimateFlag, themeFlag);
    }

    static boolean controlsOn() {
        return controlsOn(activeClimateFlag);
    }

    /**
     * S1 or S2: CarPlay climate. Neither the theme setting nor the S2 guard turns it off. A climate rail that is off
     * (kill switch, crash fuse or unbound DSO) leaves stock CarPlay: there is no other climate engine.
     */
    static boolean controlsOn(File climateFlag) {
        return climateRequested(climateFlag) && !isStdGuarded() && carplayRail() && !railOff();
    }

    /** Called only by the one-shot worker for the acknowledged Vehicle button.
     * No Binder, foreground, or launch call runs under a session/Vehicle monitor. */
    static void openVehicleDemo(VsChannel sender, VehicleState session, long click) throws Exception {
        final Context context;
        synchronized (DanpungClimate.class) {
            if (!sessionActive || lanes == null || lanes[sender.lane] != sender) return;
            context = application;
        }
        if (context == null || !"com.daudio.app.dipo".equals(context.getPackageName())
                || !liveView(sender, session, click)) return;
        PendingIntent origin = PendingIntent.getBroadcast(context, 1356,
                new Intent("kr.danpung.manager.DEMO_ORIGIN").setPackage(context.getPackageName()),
                PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_ONE_SHOT);
        if (origin == null) return;
        try {
            Intent view = new Intent("kr.danpung.manager.VEHICLE_DEMO")
                    .setClassName("kr.danpung.manager", "kr.danpung.manager.VehicleDemoActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_HISTORY
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                    .putExtra("origin", origin);
            if (!CpDemoPage.parked() || !liveView(sender, session, click)) return;
            // ProjectionOwner is linked by a separate DiPO stage. Missing protection denies launch.
            if (!Boolean.TRUE.equals(Class.forName("com.ev6.cpwl.DanpungProjectionOwner")
                    .getMethod("allowDemoScreen").invoke(null)) || !liveView(sender, session, click)) return;
            context.startActivity(view);
            // This worker has no other work and never sends the origin token as a broadcast.
            Thread.sleep(5000L);
        } finally {
            origin.cancel();
        }
    }

    private static boolean liveView(VsChannel sender, VehicleState session, long click) {
        long age = VehicleState.monoMs() - click;
        return age >= 0 && age <= 750L && sender.demoPeer(session)
                && session.demo != null && mode() == CarPlayPolicy.S2 && CpDemoPage.requested();
    }

    /** Only a delivered, measured media level can replace the OEM feedback.
     * No socket, VehicleState or service query under the class monitor. */
    static int mediaGeneration(int ticket) {
        VehicleState[] ref;
        VsChannel[] channels;
        synchronized (DanpungClimate.class) {
            if (ticket != healthyTicket || !sessionActive || !up || !readyMarked
                    || state == null || lanes == null || !dcoreRail()) return 0;
            ref = state;
            channels = lanes;
        }
        VehicleState session;
        synchronized (ref) { session = ref[0]; }
        if (session == null || !session.mediaReady()) return 0;
        int lane = session.mediaLane;
        return lane >= 0 && lane < channels.length && channels[lane] != null
                && channels[lane].mediaPeer(session) && mode() == CarPlayPolicy.S2
                && ticket == healthyTicket ? session.nativeSession : 0;
    }

    static boolean aaControlsOn() {
        return "1".equals(prop("persist.danpung.aa.climate"));
    }

    private static synchronized void startCar() {
        if (dcoreRail()) startDcore();
    }

    private static void startDcore() {
        if (state == null) state = new VehicleState[1];
        if (dcore == null) {
            dcore = new DCoreClimateClient(state);
            dcore.start();
        }
        dcore.attachService();
        dcore.lanes = lanes;
        synchronized (state) {
            VsChannel.car = dcore;
            if (state[0] != null) state[0].car = dcore;
        }
    }

    /** null when the climate side may start, else why not. The order is the gate's: setting, flag, guard. */
    static String decide(String setting, boolean flag, CrashGuard g, long now) {
        if (!"1".equals(setting)) return "cp_climate off";
        if (!flag) return "gate flag absent";
        if (g == null) {
            setProp(PROP_GUARD, "1");
            return "crash guard (file_error)";
        }
        if (!g.admit(now)) {
            setProp(PROP_GUARD, "1");
            int active = g.count(now);
            if (active < CrashGuard.STARTS) {
                return "crash guard (file_error)";
            }
            return "crash guard (" + CrashGuard.STARTS + " starts in " + CrashGuard.WINDOW_MS / 60000
                    + " min, cleared after a " + CrashGuard.HEALTHY_MS / 1000 + " s CarPlay session)";
        }
        setProp(PROP_GUARD, "0");
        return null;
    }

    /** once started, the marker stands only while setting and flag are on and both lanes listen; no guard is consulted */
    static boolean keepReady(String setting, boolean flag, boolean listening) {
        return "1".equals(setting) && flag && listening;
    }

    static boolean writeReady(File files, int pid) {
        File tmp = new File(files, READY + ".tmp");
        try {
            FileWriter w = new FileWriter(tmp);
            try {
                w.write(pid + "\n");
            } finally {
                w.close();
            }
            if (tmp.renameTo(new File(files, READY))) {
                ready(true);
                return true;
            }
        } catch (Throwable t) {
            // below
        }
        tmp.delete();
        return false;
    }

    private static boolean ignitionOff() {
        return "1".equals(prop("sys.danpung.accstop"));
    }

    /** Diagnostics only: the starts that count against the guard, -1 unreadable. */
    static int guardCount(long now) {
        CrashGuard g = guard;
        return g == null ? -1 : g.count(now);
    }

    private static void forgetStamp() {
        quietSince = -1L;
        stampOut = 0;
        stampParked = false;
    }

    /**
     * Theme worker tick. The stamp stands for a start that may crash CarPlay. It leaves the file when the ignition went
     * off, or when this start ran for half the window without a receiver or a session. Any doubt leaves it in.
     */
    static synchronized void guardTick() {
        if (guard == null || lanes == null) return;
        boolean parked = ignitionOff();
        if (!parked) stampParked = false;
        if (stampOut != 0) {
            if (!parked && (sessionActive || stampOut == 1)) guardBusy();
            return;
        }
        if (quietSince < 0L) return;
        int why = parked && !stampParked ? 1
                : !sessionActive && VehicleState.monoMs() - quietSince >= CrashGuard.WINDOW_MS / 2 ? 2 : 0;
        if (why == 0) return;
        quietSince = -1L;
        if (!guard.release(System.currentTimeMillis())) return;
        stampOut = why;
        if (sessionActive) guard.watch();
        log("cpcguard v=1 gen=" + serviceGeneration + " ev=3 why=" + why);
    }

    /** CarPlay is about to be used: the same stamp, with its original time, counts again. */
    static synchronized void guardBusy() {
        if (guard == null || lanes == null) return;
        if (stampOut != 0 && guard.admit(stampAt)) {
            stampOut = 0;
            stampParked = ignitionOff();
            if (sessionActive) guard.watch();
            log("cpcguard v=1 gen=" + serviceGeneration + " ev=4");
        }
        quietSince = VehicleState.monoMs();
    }

    static synchronized boolean completeHealthySession(int ticket, CrashGuard g) {
        if (ticket != healthyTicket || g == null || g != guard || !g.clear()) return false;
        stampOut = 0;
        quietSince = -1L;
        setProp(PROP_GUARD, "0");
        if (lastOffWhy != null && lastOffWasCrashGuard) {
            int sup = suppressedOffLogs;
            lastOffWhy = null;
            suppressedOffLogs = 0;
            lastOffWasCrashGuard = false;
            lastOffWasFileError = false;
            log("climate block recovered (healthy_session, suppressed=" + sup
                    + "): crash guard cleared after a healthy CarPlay session");
        } else {
            log("crash guard cleared after a healthy CarPlay session");
        }
        return true;
    }

    /** onSessionStarted: settings again; a wireless session that lasts HEALTHY_MS clears the crash guard, climate on or off. */
    public static void started(int transport) {
        try {
            final int ticket;
            final CrashGuard g;
            synchronized (DanpungClimate.class) {
                ticket = ++healthyTicket;
                g = guard;
                CpMusicPanel.request(transport == 1 ? ticket : 0);
                startedReady = !sessionActive && transport == 1 && up && readyMarked && allListening(lanes);
                sessionActive = true;
                endedReady = false;
                guardBusy();
            }
            checkRail();
            // The session fuse covers the CarPlay hooks as well as the climate rail: armed whenever the DSO is loaded.
            DCarPlayBridge.sessionStart();
            stdSessionStarted(transport, VehicleState.monoMs(), prop(PROP_PPSWITCH));
            checkRail();
            evaluate("session start");
            if (transport != 1 || g == null) return;
            synchronized (DanpungClimate.class) {
                if (ticket != healthyTicket || g != guard || !g.watch()) return;
            }
            Thread t = new Thread("danpung-cpc-healthy") {
                @Override
                public void run() {
                    try {
                        Thread.sleep(CrashGuard.HEALTHY_MS);
                        completeHealthySession(ticket, g);
                    } catch (Throwable e) {
                        // stopped
                    }
                }
            };
            t.setDaemon(true);
            t.start();
        } catch (Throwable t) {
            // never back into DiPO
        }
    }

    static final String PROP_PPSWITCH = "sys.danpung.ppswitch";

    /** A wireless session that starts in S1 is watched by the S1 guard; any other session is not. */
    static synchronized void stdSessionStarted(int transport, long nowMs, String switchRaw) {
        stdStartMs = transport == 1 && mode() == CarPlayPolicy.S1 ? Math.max(0L, nowMs) : -1L;
        stdStartSwitch = switchRaw;
        stdPower = stdStartMs >= 0L ? WirelessPolicy.powerCycle() : -1;
    }

    /**
     * True when this end trips the S1 guard: two S1 sessions in a row ended within STD_STRIKE_MS of their start
     * without a phone switch in between. A session of STD_HEALTHY_MS or more clears the count. S1 then becomes S0.
     */
    static synchronized boolean stdSessionEnded(int transport, long nowMs, String switchRaw) {
        long start = stdStartMs;
        String startSwitch = stdStartSwitch;
        stdStartMs = -1L;
        stdStartSwitch = null;
        if (transport != 1 || start < 0L || isStdGuarded() || WirelessPolicy.powerInterrupted(stdPower))
            return false;
        long dur = nowMs - start;
        if (dur < 0L) return false;
        if (dur >= STD_HEALTHY_MS) {
            stdStrikes = 0;
            return false;
        }
        if (dur > STD_STRIKE_MS) return false;
        if (startSwitch == null ? switchRaw != null && switchRaw.length() > 0 : !startSwitch.equals(switchRaw)) return false;
        // Two strikes at most; written without integer addition (API 18 porter opcode rule).
        stdStrikes = stdStrikes < 1 ? 1 : 2;
        if (stdStrikes < 2) return false;
        setProp(PROP_STD_GUARD, "1");
        File files = dir;
        boolean marked = false;
        if (files != null) {
            File marker = new File(files, STD_GUARD);
            try {
                marked = marker.createNewFile() || marker.isFile();
            } catch (Exception unavailable) {
                log("S1 guard marker unavailable");
            }
        }
        // 둘 다 실패할 때만 메모리로 보호한다. 정상 표식은 관리자 초기화 직후 해제된다.
        stdGuarded = !marked && !"1".equals(prop(PROP_STD_GUARD));
        stdStrikes = 0;
        return true;
    }

    static synchronized void resetStdGuardForTest() {
        stdGuarded = false;
        stdStrikes = 0;
        stdStartMs = -1L;
        stdStartSwitch = null;
    }

    private static void clearKeys(File files) {
        for (String name : KEYS) {
            new File(files, name).delete();
            new File(files, name + ".tmp").delete();
        }
    }

    /** True when the shared climate startup crash guard is blocking lane startup (never touches the DCore rail). */
    static synchronized boolean crashGuardTripped(File files) {
        if (lanes != null || files == null) return false;
        try {
            CrashGuard g = guard != null && files.equals(dir) ? guard : new CrashGuard(new File(files, GUARD));
            int n = g.count(System.currentTimeMillis());
            return n < 0 || n >= CrashGuard.STARTS;
        } catch (Throwable t) {
            return false;
        }
    }

    /** onSessionFinalized: stream keys stay across session end (the next native stream SETUP overwrites them). */
    public static void finalized(int transport) {
        finalized(transport, new File(FLAG), new File(THEME_FLAG));
    }

    static void finalized(int transport, File climateFlag, File themeFlag) {
        try {
            DCarPlayBridge.sessionEnd();
            if (stdSessionEnded(transport, VehicleState.monoMs(), prop(PROP_PPSWITCH)))
                log("CarPlay standard layout ended early twice: S0 (stock CarPlay) for this boot");
            synchronized (DanpungClimate.class) {
                healthyTicket++;
                CpMusicPanel.request(0);
                endedReady = false;
                VsChannel.endSession(state, lanes);
                endedReady = sessionActive && startedReady && transport == 1;
                sessionActive = startedReady = false;
                quietSince = VehicleState.monoMs();
            }
            File files = dir;
            if (files == null) return;
            evaluate("session end", climateFlag, themeFlag);
        } catch (Throwable t) {
            // never back into DiPO
        }
    }

    /** CarPlayService.onDestroy: stop listeners, car poller, and clear readiness/session state. */
    public static synchronized void detach() {
        detach(null, false);
    }

    static synchronized void detach(Context context, boolean completed) {
        try {
            if (context != null && (service == null || service.get() != context)) return;
            boolean clean = completed && context != null && endedReady && !sessionActive
                    && up && readyMarked && allListening(lanes) && guard != null;
            healthyTicket++;
            CpMusicPanel.request(0);
            service = null;
            sessionActive = startedReady = endedReady = false;
            forgetStamp();
            up = false;
            screenWidthPx = 0;
            projectionWidthPx = expectedWidthPx = 0;
            setProp(PROP_VIEW, "");
            lastOffWhy = null;
            suppressedOffLogs = 0;
            lastOffWasCrashGuard = false;
            lastOffWasFileError = false;
            File files = dir;
            if (files != null) {
                clearReady(files);
                clearKeys(files);
            }
            VsChannel[] cur = lanes;
            lanes = null;
            VsChannel.endSession(state, cur);
            if (cur != null) {
                for (VsChannel ch : cur) {
                    if (ch != null) ch.stopListener();
                }
            }
            VsChannel.car = null;
            // 서비스가 재생성되면 기존 CP 클라이언트에 새 세션 채널을 연결한다.
            dir = null;
            if (dcore != null) dcore.detachService();
            DCarPlayBridge.sessionEnd();
            stdStartMs = -1L;
            CarPlayPolicy.forget();
            boolean retired = clean && guard.release(System.currentTimeMillis());
            log("cpcguard v=1 gen=" + serviceGeneration + " ev=2 clean=" + (clean ? 1 : 0)
                    + " retired=" + (retired ? 1 : 0));
        } catch (Throwable t) {
            // never back into DiPO
        }
    }
}
