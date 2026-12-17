// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

/** Use the mode reported to the stock map engine. The broadcast can also
 * arrive with no visible map window. VideoSetup covers missing observations. */
public final class DanpungProjectionNight extends BroadcastReceiver {
    private static final String VIDEO = "com.hkmc.setup.IVideoSetupService";
    private static final String VIDEO_SERVICE = "com.hkmc.micom.videosetup";
    private static final int DAY = 16, NIGHT = 32;
    static final String MAP = "com.mnsoft.navi.action.DAYNIGHT_CHANGED";
    static final String STATUS = "daynight_status";
    static final int MAP_DAY = 5, MAP_NIGHT = 6;
    static final DanpungProjectionNight AA = new DanpungProjectionNight();
    static final DanpungProjectionNight CP = new DanpungProjectionNight();
    private volatile Reading cached;
    private long issued, applied, lastAt;
    private String scope;
    private String opening;
    private int openingMode = -1;
    private boolean listening;
    private static volatile int cpGeneration;
    private int palette = -1, paletteDim = -1, paletteLight, paletteUi;
    private Runnable aaRefresh;
    private static long loggedAt;
    private static String lastRow;

    private DanpungProjectionNight() {}

    // AA may receive no further events until the next tunnel. Reset on receiver
    // lifecycle edges, not on an arbitrary timeout between sensor callbacks.
    static void resetAa(Runnable refresh) {
        synchronized (AA) {
            AA.applied = ++AA.issued;
            AA.palette = -1;
            AA.scope = null;
            AA.opening = null;
            AA.aaRefresh = refresh;
        }
    }

    /** The session diagnostics property can be absent or published asynchronously. */
    public static void newCpSession() {
        synchronized (CP) {
            int next = cpGeneration + 1;
            cpGeneration = next > 0 ? next : 1;
            CP.applied = ++CP.issued;
            CP.palette = -1;
            CP.scope = null;
            CP.opening = null;
            CP.cached = null;
        }
    }

    static String scope(int side) {
        if ("1".equals(SystemProperties.get("sys.danpung.accstop",""))) return null;
        String cycle = SystemProperties.get("sys.danpung.accgen","");
        if (side == 1) return cycle;
        int session = cpGeneration;
        if (session > 0) return cycle + "/cp" + session;
        // Only the session number is stable across layout rechecks. Diagnostics
        // may be off, so a long break in the periodic CP reads also ends history.
        String row = SystemProperties.get("sys.danpung.cpsess","");
        int end = row.indexOf(';',3);
        return cycle + "/" + (row.startsWith("v1;") && end > 3 ? row.substring(3,end) : "");
    }

    synchronized long begin() { return ++issued; }

    // Listen once per process, with the Application as owner. Both generations
    // of the stock navigation APK request this privileged sender permission.
    private void listen() {
        synchronized (this) {
            if (listening) return;
            listening = true;
        }
        try {
            Context app = (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            app.registerReceiver(this, new IntentFilter(MAP), "android.permission.WRITE_SECURE_SETTINGS", null);
        } catch (Throwable unavailable) {
            synchronized (this) { listening = false; }
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        try {
            int value = DanpungMapTheme.value(intent);
            if (value < 0 || !enabled()) return;
            String key = scope(this == AA ? 1 : 2);
            Runnable refresh;
            synchronized (this) {
                if (key == null) return;
                if (key.equals(opening)) {
                    openingMode = value;
                    return;
                }
                if (!key.equals(scope)) return;
                if (palette == value) return;
                palette = value;
                paletteDim = -1;
                refresh = aaRefresh;
            }
            // DiPO already watches for changes. AA may receive no further
            // callback, so re-evaluate through the live sensor outside the lock.
            if (refresh != null) refresh.run();
        } catch (Throwable unavailable) { }
    }

    private boolean changed(long now,String key) {
        return key == null || !key.equals(scope) || now < lastAt
                || (this == CP && cpGeneration == 0 && now - lastAt > 60000L);
    }

    synchronized int accept(long order, long now, String key, int ui, int dim, int illum, int why) {
        return accept(order,now,key,ui,dim,illum,why,null);
    }

    private int accept(long order,long now,String key,int ui,int dim,int illum,int why,
                       DanpungMapTheme.Initial initial) {
        if (order > applied) {
            applied = order;
            if (changed(now,key)) {
                palette = initial == null ? -1 : initial.mode;
                paletteDim = -1;
            }
            scope = key;
            lastAt = now;
            // A map observation describes one set of inputs. If a later edge
            // occurs with navigation hidden, the earlier palette cannot latch.
            if (dim == 1 || dim == 2 || (paletteDim >= 0 &&
                    (paletteDim != dim || paletteLight != illum || paletteUi != ui))) palette = -1;
            if (palette >= 0 && (dim == 0 || dim == 3)) {
                paletteDim = dim;
                paletteLight = illum;
                paletteUi = ui;
            }
        }
        if (why < 3 && palette >= 0 && (dim == 0 || dim == 3) && key != null && key.equals(scope))
            return palette == 1 ? MAP_NIGHT : MAP_DAY;
        return why;
    }

    // Match the exact domestic builds admitted by DCore. A direct product can
    // retain its passive display policy when model properties are absent. Shared
    // images and developer actions always need an explicit active model.
    private static int model(String dir) {
        if (dir.isEmpty()) return 0;
        if (dir.startsWith("/system/onebin/")) {
            int end = dir.length() - (dir.endsWith("/") ? 1 : 0);
            if (end <= "/system/onebin/".length()) return -1;
            dir = dir.substring("/system/onebin/".length(), end);
        }
        if ("neev_kr".equals(dir)) return 1;
        if ("ax1_kr".equals(dir)) return 2;
        if ("nx4_kr".equals(dir)) return 3;
        if ("ceev_kr".equals(dir)) return 4;
        if ("cvev_kr".equals(dir)) return 5;
        return -1;
    }

    public static boolean enabled() {
        return registered(false);
    }

    static boolean registeredAx1() {
        return registered(true);
    }

    private static boolean registered(boolean ax1Only) {
        try {
            String fw = SystemProperties.get("ro.build.product", "");
            int dot = fw.indexOf('.');
            if (dot <= 0) return false;
            String build = fw.substring(dot);
            boolean v039 = ".KOR.0000.V039.001.260902".equals(build) || ".KOR.S5W_M.V039.001.260902".equals(build);
            if (!v039 && !".KOR.0000.V040.001.261103".equals(build)
                    && !".KOR.S5W_M.V040.001.261103".equals(build)) return false;
            int a = model(SystemProperties.get("ro.mobis.targetdir", ""));
            int b = model(SystemProperties.get("ro.mobis.onebindir", ""));
            if (a < 0 || b < 0 || (a != 0 && b != 0 && a != b)) return false;
            int active = a != 0 ? a : b;
            String product = fw.substring(0, dot);
            if ("AX1".equals(product)) return active == 0 || active == 2;
            if ("HYUNDAI".equals(product)) return active == 2 || (!ax1Only && active == 3);
            if (ax1Only) return false;
            if ("NEEV".equals(product)) return active == 0 || active == 1;
            if ("NX4".equals(product)) return active == 0 || active == 3;
            if ("CEEV".equals(product)) return active == 4 || (v039 && active == 0);
            if ("CVEV".equals(product) || "ECOKMC".equals(product)) return !v039 && active == 5;
            if ("ECOHMC".equals(product)) return active == 1;
            return "ECOHMCSE".equals(product) && active == 4;
        } catch (Throwable unavailable) { return false; }
    }

    /** Preserve UI_MODE_NIGHT_UNDEFINED. A false isNightMode() alone is ambiguous. */
    public static int uiMode() {
        try {
            Object app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            Object resources = Class.forName("android.content.Context").getMethod("getResources").invoke(app);
            Object config = Class.forName("android.content.res.Resources").getMethod("getConfiguration").invoke(resources);
            int value = Class.forName("android.content.res.Configuration").getField("uiMode").getInt(config) & 48;
            if (value == DAY || value == NIGHT) return value;
        } catch (Throwable unavailable) { }
        return 0;
    }

    private static Object service(String name, String api) {
        try {
            Object binder = Class.forName("android.os.ServiceManager").getMethod("getService",String.class)
                    .invoke(null, name);
            if (binder != null) return Class.forName(api + "$Stub")
                    .getMethod("asInterface",Class.forName("android.os.IBinder")).invoke(null,binder);
        } catch (Throwable unavailable) { }
        return null;
    }

    private static int read(Object binder, String api, String method, int max) {
        if (binder != null) try {
            Object result = Class.forName(api).getMethod(method).invoke(binder);
            if (result instanceof Boolean) return Boolean.TRUE.equals(result) ? 1 : 0;
            if (result instanceof Integer) {
                int n = ((Integer) result).intValue();
                if (n >= 0 && n <= max) return n;
            }
        } catch (Throwable unavailable) { }
        return -1;
    }

    public static int vehicleNight() {
        if (!enabled()) return -1;
        Object video = liveVideo();
        int dim = read(video,VIDEO,"getDim",3);
        return mapVideo(dim, illumination(video,dim));
    }

    // MICOM can signal readiness before VideoSetup finishes initialising.
    // Explicitly unavailable is a veto, not seeing the property is inconclusive.
    static Object liveVideo() {
        try {
            if ("1".equals(SystemProperties.get("sys.danpung.accstop",""))) return null;
            String ready = SystemProperties.get("sys.micom_ready","");
            if ("false".equals(ready) || "0".equals(ready)) return null;
            return service(VIDEO_SERVICE, VIDEO);
        } catch (Throwable unavailable) { return null; }
    }

    static int dim(Object video) { return read(video,VIDEO,"getDim",3); }

    static int illumination(Object video,int dim) {
        return dim == 0 || dim == 3 ? read(video,VIDEO,"getIlluminateStatus",1) : -1;
    }

    // VideoSetup reports true for day. Mode 3 adjusts brightness manually
    // but still follows vehicle illumination for the map palette.
    static int mapVideo(int dim,int light) {
        if (dim == 1 || dim == 2) return dim - 1;
        if ((dim == 0 || dim == 3) && (light == 0 || light == 1)) return 1 - light;
        return -1;
    }

    /** 0 keeps OEM. 1 uses the confirmed day UI + bright sensor, 2 the vehicle's
     * scheduled day UI when there is no sensor reading. Neither phone light nor wall time
     * by itself selects day. The two OEM sensor types have different thresholds. */
    static int reason(int raw, int dim, int illum, int ui, int theme, int clock, int freshType, int sensor) {
        if (raw != 1 || dim != 0 || illum != 0 || ui != DAY || theme < 0 || theme > 3 || theme == 1) return 0;
        if (freshType == 1 && sensor >= 0) {
            // Require the higher of the OEM day thresholds (46, 296). Never accept the sentinel.
            return sensor >= 296 && sensor < 65535 ? 1 : 0;
        }
        if (sensor < 0 && clock == 1 && (theme == 2 || theme == 3)) return 2;
        return 0;
    }

    private static final class Reading {
        final long at;
        final int raw;
        final String key;
        final int ui, dim, illum, theme, clock, newSensor, sensor;
        Reading(long now,int display,int input,String session,Object video,int mode,int light) {
            at = now;
            raw = input;
            key = session;
            ui = display;
            dim = mode;
            illum = light;
            newSensor = read(video,VIDEO,"isNewLightSensorOn",1);
            String scheduler = "com.hkmc.theme.IThemeScheduleService";
            theme = read(service("com.hkmc.theme",scheduler),scheduler,"getMode",3);
            String time = "com.hkmc.time.ITimePolicyService";
            clock = read(service("com.hkmc.micom.time",time),time,"isRealTimeSet",1);
            String cluster = "com.hkmc.cluster.IClusterService";
            sensor = read(service("com.hkmc.micom.cluster",cluster),cluster,"getBrightnessSensorSingalValue",65535);
        }
    }

    public static boolean forAa(boolean night) {
        return resolve(1,night ? 1 : 0,aaSelection()) == 1;
    }

    static final long TEST_INTERVAL_MS = 10000L;

    /** DCore supplies a nonpersistent CLOCK_BOOTTIME start. Reject malformed or future timestamps. */
    static long testAge() {
        try {
            String value = SystemProperties.get("sys.danpung.lighttest", "");
            if (value.length() == 0 || value.length() > 19 || !enabled()
                    || "1".equals(SystemProperties.get("sys.danpung.accstop",""))) return -1;
            for (int i = 0; i < value.length(); i++)
                if (value.charAt(i) < '0' || value.charAt(i) > '9') return -1;
            long start = Long.parseLong(value);
            long now = SystemClock.elapsedRealtime();
            if (start > 0 && start <= now) return now - start;
        } catch (Throwable unavailable) { }
        return -1;
    }

    /** Both projections derive the same phase after a pause, reconnection or delayed callback. */
    public static int testNight() {
        long age = testAge();
        return age < 0 ? -1 : (int) ((age / TEST_INTERVAL_MS) & 1);
    }

    /** -1 auto, 0/1 fixed day/night, 2/3 alternating day/night. DiPO handles its own fixed modes. */
    static int aaSelection() {
        int test = testNight();
        if (test >= 0) return 2 + test;
        try {
            String value = SystemProperties.get("persist.danpung.cp.appearance", "auto").trim();
            if ("light".equals(value)) return 0;
            if ("dark".equals(value)) return 1;
        } catch (Throwable unavailable) { }
        return -1;
    }

    /** Called by name from the separately compiled DiPO helpers. */
    public static int forCp(int raw) {
        return resolve(2,raw,-1);
    }

    /** A timed AA refresh may lack an OEM reading. Only a fixed or test choice can fill that gap. */
    static int replayAa(int raw, int selection) {
        return resolve(1, raw, selection);
    }

    private static int resolve(int side,int raw,int selection) {
        if (raw < -1 || raw > 1 || !enabled()) return raw;
        int selected = selection < 0 ? -1 : selection & 1;
        try {
            DanpungProjectionNight state = side == 1 ? AA : CP;
            long order = state.begin();
            String key = scope(side);
            long now = SystemClock.elapsedRealtime();
            if (key == null) return selected >= 0 ? selected : raw;
            synchronized (state) {
                if (order > state.applied && state.changed(now,key) && !key.equals(state.opening)) {
                    // Registration and VideoSetup reads can overlap a direct broadcast.
                    state.opening = key;
                    state.openingMode = -1;
                }
            }
            if (selection < 0) state.listen();
            Object video = liveVideo();
            int dim = dim(video);
            int light = illumination(video,dim);
            int vehicle = mapVideo(dim,light);
            int source = vehicle >= 0 ? vehicle : raw;
            int ui = uiMode();
            Reading r = state.cached;
            // Only the auxiliary inputs may be cached. A dim/illumination
            // transition need not coincide with a UI or projection callback change.
            if (side == 1 || r == null || r.ui != ui || r.raw != raw || r.dim != dim || r.illum != light
                    || !key.equals(r.key) || now < r.at || now - r.at >= 500L) {
                r = new Reading(now,ui,raw,key,video,dim,light);
            }
            if (!key.equals(scope(side))) return selected >= 0 ? selected : raw;
            int why = selection >= 2 ? 4 : selected >= 0 ? 3
                    : reason(source,r.dim,r.illum,r.ui,r.theme,r.clock,r.newSensor,r.sensor);
            DanpungMapTheme.Initial initial = null;
            synchronized (state) {
                if (order > state.applied && state.changed(now,key)) {
                    initial = new DanpungMapTheme.Initial(side,key,now,r.dim,r.illum,r.ui,why);
                    if (key.equals(state.opening) && state.openingMode >= 0 && why < 3
                            && (r.dim == 0 || r.dim == 3)) {
                        initial.mode = state.openingMode;
                        initial.seq = 0;
                        initial.age = 0;
                        initial.rc = 1;
                    }
                }
                if (order > state.applied) state.opening = null;
                if (side == 2 && order > state.applied) state.cached = r;
                why = state.accept(order,now,key,r.ui,r.dim,r.illum,why,initial);
            }
            int out = selected >= 0 ? selected : why == 0 ? source : why == MAP_NIGHT ? 1 : 0;
            if (initial != null && key.equals(scope(side))) initial.record(side,out,now);
            String row = "projlight v=1 side=" + side + " dim=" + r.dim + " illum=" + r.illum
                    + " ui=" + r.ui + " theme=" + r.theme + " clock=" + r.clock + " new=" + r.newSensor
                    + " sensor=" + r.sensor + " raw=" + raw + " out=" + out + " why=" + why;
            synchronized (DanpungProjectionNight.class) {
                if (side == 2 && row.equals(lastRow) && now >= loggedAt && now-loggedAt < 10000L) return out;
                lastRow = row;
                loggedAt = now;
            }
            try { Log.i("DanpungTheme",row); } catch (Throwable ignored) { }
            return out;
        } catch (Throwable unavailable) { return selected >= 0 ? selected : raw; }
    }
}
