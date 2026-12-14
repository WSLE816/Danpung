// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

/** Keep the OEM night polarity on registered builds. Resolve a conflicting automatic night
 * indication only when the head unit explicitly displays day and a second input agrees. */
public final class DanpungProjectionNight {
    private static final String VIDEO = "com.hkmc.setup.IVideoSetupService";
    private static final String VIDEO_SERVICE = "com.hkmc.micom.videosetup";
    private static final int DAY = 16, NIGHT = 32;
    private static volatile Reading cached;
    private static long loggedAt;
    private static String lastRow;

    private DanpungProjectionNight() {}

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
            if ("CEEV".equals(product)) return v039 && (active == 0 || active == 4);
            if ("ECOHMC".equals(product)) return active == 1;
            return "ECOHMCSE".equals(product) && v039 && active == 4;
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
        Object video = service(VIDEO_SERVICE, VIDEO);
        int dim = read(video,VIDEO,"getDim",3);
        if (dim == 1 || dim == 2) return dim - 1;
        if (dim != 0 && dim != 3) return -1;
        int light = read(video,VIDEO,"getIlluminateStatus",1);
        return light < 0 ? -1 : 1 - light;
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
        final int ui, dim, illum, theme, clock, newSensor, sensor;
        Reading(long now,int display) {
            at = now;
            ui = display;
            Object video = service(VIDEO_SERVICE, VIDEO);
            dim = read(video,VIDEO,"getDim",3);
            illum = read(video,VIDEO,"getIlluminateStatus",1);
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
        if ((raw != 0 && raw != 1 && !(raw == -1 && selection >= 0)) || !enabled()) return raw;
        int selected = selection < 0 ? -1 : selection & 1;
        try {
            long now = SystemClock.elapsedRealtime();
            int ui = uiMode();
            Reading r = cached;
            // CP's multiple producers share a short read snapshot. A new AA sensor event
            // always samples again. No binder calls are made under the diagnostic lock.
            if (side == 1 || r == null || r.ui != ui || now < r.at || now - r.at >= 500L) {
                r = new Reading(now,ui);
                cached = r;
            }
            int why = selection >= 2 ? 4 : selected >= 0 ? 3
                    : reason(raw,r.dim,r.illum,r.ui,r.theme,r.clock,r.newSensor,r.sensor);
            int out = selected >= 0 ? selected : why == 0 ? raw : 0;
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
