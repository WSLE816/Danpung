// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import kr.danpung.dnative.DLanesBridge;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Use the mode reported to the stock map engine. The broadcast can also
 * arrive with no visible map window. VideoSetup covers missing observations. */
public final class DanpungProjectionNight {
    private static final String VIDEO = "com.hkmc.setup.IVideoSetupService";
    private static final String VIDEO_SERVICE = "com.hkmc.micom.videosetup";
    private static final int DAY = 16, NIGHT = 32;
    static final String MAP = "com.mnsoft.navi.action.DAYNIGHT_CHANGED";
    static final String STATUS = "daynight_status";
    static final int MAP_DAY = 5, MAP_NIGHT = 6;
    private DanpungProjectionNight() {}

    // Only the two projection apps subscribe. The navigation publisher
    // shares the screen and sensor accessors without allocating a palette.
    static final class Session extends BroadcastReceiver {
        static final Session AA = new Session();
        static final Session CP = new Session();
        volatile Reading cached;
        String scope;
        String opening;
        private boolean listening;
        // Native palette history and the current observation belong to this receiver.
        final int[] palette = java.util.Arrays.copyOf(new int[]{
            -1,-1,0,0,0,0,0,0,-1, 0,0,0,0,0,0,0,-1,-1, 0,0,0,0,0
        }, 128);
        private Runnable aaRefresh;
        static final int[] diagnostic = new int[128];

        private Session() {}

        // All changes to palette, sample order and CP generation belong to night.rs.
        // The Java monitor owns the framework objects and string identities.
        int sample(int step, String key, long now, long order) {
            palette[18] = step;
            palette[19] = (this == CP ? 1 : 0) | (key == null ? 0 : 8
                    | (key.equals(scope) ? 2 : 0) | (key.equals(opening) ? 4 : 0));
            return DLanesBridge.guidance(213, palette, now, order);
        }

        synchronized void reset(Runnable refresh) {
            if (sample(0, null, 0, 0) == 1 && this == CP) cpGeneration = palette[15];
            scope = opening = null;
            cached = null;
            aaRefresh = refresh;
        }

        synchronized long begin() {
            if (sample(1, null, 0, 0) != 1) return -1;
            return ((long)palette[10] << 32) | (palette[9] & 0xffffffffL);
        }

        // Listen once per process, with the Application as owner. Both generations
        // of the stock navigation APK request this privileged sender permission.
        void listen() {
            synchronized (this) {
                if (listening) return;
                listening = true;
            }
            try {
                Context app = application();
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
                    palette[20] = value;
                    if (sample(5, key, 0, 0) != 2) return;
                    refresh = aaRefresh;
                }
                // DiPO already watches for changes. AA may receive no further
                // callback, so re-evaluate through the live sensor outside the lock.
                if (refresh != null) refresh.run();
            } catch (Throwable unavailable) { }
        }

        synchronized int accept(long order, long now, String key, int ui, int dim, int illum, int why) {
            palette[4] = dim; palette[5] = illum; palette[6] = ui; palette[7] = why;
            palette[8] = palette[21] = palette[22] = -1;
            int result = sample(4, key, now, order);
            if (result >= 0) { scope = key; opening = null; }
            return result;
        }
    }

    private static volatile int cpGeneration;
    static void resetAa(Runnable refresh) { Session.AA.reset(refresh); }
    public static void newCpSession() { Session.CP.reset(null); }
    static long beginAa() { return Session.AA.begin(); }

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

    public static boolean enabled() { return display() > 0; }
    static boolean registeredAx1() { return display() == 2; }

    private static int display() {
        try {
            String fw = SystemProperties.get("ro.build.product","");
            String target = SystemProperties.get("ro.mobis.targetdir","");
            String onebin = SystemProperties.get("ro.mobis.onebindir","");
            int[] v = DLanesBridge.property(fw + target + onebin,2);
            if (v == null) return 0;
            v[0] = fw.length();
            v[1] = target.length();
            return DLanesBridge.guidance(80,v,0,0);
        } catch (Throwable unavailable) { return 0; }
    }

    // Fixed KitKat signatures. Cache only the accessor, not the Application,
    // Configuration, service binder, sensor reading or a failed lookup.
    private static final AtomicReferenceArray<Method> METHODS = new AtomicReferenceArray<Method>(16);
    private static final Object[] NO_ARGS = new Object[0];
    private static volatile Field modeField;

    private static Method method(int slot, String api, String name) throws Exception {
        Method m = METHODS.get(slot);
        if (m == null) {
            if (slot == 3) m = Class.forName(api).getMethod(name, String.class);
            else if (slot >= 4 && slot < 8)
                m = Class.forName(api + "$Stub").getMethod(name, Class.forName("android.os.IBinder"));
            else m = Class.forName(api).getMethod(name);
            METHODS.set(slot, m);
        }
        return m;
    }

    private static Context application() throws Exception {
        return (Context)method(0,"android.app.ActivityThread","currentApplication").invoke(null,NO_ARGS);
    }

    /** Preserve UI_MODE_NIGHT_UNDEFINED. A false isNightMode() alone is ambiguous. */
    public static int uiMode() {
        try {
            Object resources = method(1,"android.content.Context","getResources").invoke(application(),NO_ARGS);
            Object config = method(2,"android.content.res.Resources","getConfiguration").invoke(resources,NO_ARGS);
            Field f = modeField;
            if (f == null) modeField = f = Class.forName("android.content.res.Configuration").getField("uiMode");
            int value = f.getInt(config) & 48;
            if (value == DAY || value == NIGHT) return value;
        } catch (Throwable unavailable) { }
        return 0;
    }

    private static Object service(int slot, String name, String api) {
        try {
            Object binder = method(3,"android.os.ServiceManager","getService").invoke(null,name);
            if (binder != null) return method(slot,api,"asInterface").invoke(null,binder);
        } catch (Throwable unavailable) { }
        return null;
    }

    private static int read(int slot, Object binder, String api, String name, int max) {
        if (binder != null) try {
            Object result = method(slot,api,name).invoke(binder,NO_ARGS);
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
        int dim = read(8,video,VIDEO,"getDim",3);
        return mapVideo(dim, illumination(video,dim));
    }

    // MICOM can signal readiness before VideoSetup finishes initialising.
    // Explicitly unavailable is a veto, not seeing the property is inconclusive.
    static Object liveVideo() {
        try {
            if ("1".equals(SystemProperties.get("sys.danpung.accstop",""))) return null;
            String ready = SystemProperties.get("sys.micom_ready","");
            if ("false".equals(ready) || "0".equals(ready)) return null;
            return service(4,VIDEO_SERVICE,VIDEO);
        } catch (Throwable unavailable) { return null; }
    }

    static int dim(Object video) { return read(8,video,VIDEO,"getDim",3); }

    static int illumination(Object video,int dim) {
        return dim == 0 || dim == 3 ? read(9,video,VIDEO,"getIlluminateStatus",1) : -1;
    }

    static int mapVideo(int dim,int light) {
        return DLanesBridge.guidance(81,new int[]{dim,light},0,0);
    }

    static int reason(int raw,int dim,int illum,int ui,int theme,int clock,int freshType,int sensor) {
        int[] v = {raw,dim,illum,ui,theme,clock,freshType,sensor};
        return DLanesBridge.guidance(82,v,0,0);
    }

    private static final class Reading {
        final long at;
        final String key;
        final int[] values;

        Reading(long now, String session, Object video, int[] fields) {
            at = now;
            key = session;
            values = fields;
            fields[6] = read(10,video,VIDEO,"isNewLightSensorOn",1);
            String theme = "com.hkmc.theme.IThemeScheduleService";
            fields[4] = read(11,service(5,"com.hkmc.theme",theme),theme,"getMode",3);
            String time = "com.hkmc.time.ITimePolicyService";
            fields[5] = read(12,service(6,"com.hkmc.micom.time",time),time,"isRealTimeSet",1);
            String cluster = "com.hkmc.cluster.IClusterService";
            fields[7] = read(13,service(7,"com.hkmc.micom.cluster",cluster),cluster,"getBrightnessSensorSingalValue",65535);
        }
    }

    public static boolean forAa(boolean night) {
        return resolve(1,night ? 1 : 0,aaSelection(),0) == 1;
    }

    private static int pulse(int choice) {
        try {
            String value=SystemProperties.get("sys.danpung.lighttest","");
            if (value.length()==0 || !enabled()
                    || "1".equals(SystemProperties.get("sys.danpung.accstop",""))) return -1;
            return DLanesBridge.guidance(182,DLanesBridge.property(value,0),SystemClock.elapsedRealtime(),choice);
        } catch (Throwable unavailable) { return -1; }
    }

    public static int testNight() { return pulse(-1); }
    static int testDelay(int choice) { return pulse(choice); }

    static int aaSelection() {
        int test = testNight();
        if (test >= 0) return 2 + test;
        try {
            String value = SystemProperties.get("persist.danpung.cp.appearance", "auto").trim();
            return DLanesBridge.guidance(183,DLanesBridge.property(value,0),0,0);
        } catch (Throwable unavailable) { return -1; }
    }

    public static int forCp(int raw) {
        return resolve(2,raw,-1,0);
    }

    /** A timed AA refresh may lack an OEM reading. Only a fixed or test choice can fill that gap. */
    static int replayAa(int raw, int selection, long order) {
        return resolve(1, raw, selection, order);
    }

    private static int resolve(int side,int raw,int selection,long order) {
        if (raw < -1 || raw > 1 || !enabled()) return raw;
        int selected = selection < 0 ? -1 : selection & 1;
        try {
            Session state = side == 1 ? Session.AA : Session.CP;
            if (order == 0) order = state.begin();
            String key = scope(side);
            long now = SystemClock.elapsedRealtime();
            if (key == null) return selected >= 0 ? selected : raw;
            synchronized (state) {
                if (state.sample(2, key, now, order) == 1) state.opening = key;
            }
            if (selection < 0) state.listen();
            Object video = liveVideo();
            int dim = dim(video);
            int light = illumination(video,dim), ui = uiMode();
            Reading r = state.cached;
            // Four signed bytes, live from this Android callback. Only a
            // matching session may present its unmodified previous sample.
            int inputs = (dim & 255) | ((light & 255) << 8) | (ui << 16) | (raw << 24);
            if (r == null || !key.equals(r.key) || DLanesBridge.guidance(184,r.values,now-r.at,inputs)!=0)
                r = new Reading(now,key,video,new int[]{side,dim,light,ui,0,0,0,0,raw});
            if (!key.equals(scope(side))) return selected >= 0 ? selected : raw;
            int out, why;
            int[] initial = null;
            synchronized (state) {
                int[] p = state.palette;
                System.arraycopy(r.values, 0, p, 23, 9);
                p[21] = selection;
                int plan = state.sample(6, key, now, order);
                if (plan > 0) {
                    DanpungMapTheme.fetch(p, side, key);
                    plan = state.sample(7, key, now, order);
                }
                if (plan == -2) return p[17];
                if (plan != 0) return selected >= 0 ? selected : raw;
                state.scope = key;
                state.opening = null;
                if (side == 2) state.cached = r;
                out = p[17];
                why = p[7];
                if (p[32] >= 0) initial = java.util.Arrays.copyOfRange(p, 32, 37);
            }
            if (out < 0) return selected >= 0 ? selected : raw;
            if (initial != null && key.equals(scope(side))) DanpungMapTheme.record(initial,side,out,now);
            String row;
            int[] diagnostic = Session.diagnostic;
            synchronized (diagnostic) {
                System.arraycopy(r.values, 0, diagnostic, 0, 9);
                diagnostic[9]=out; diagnostic[10]=why;
                row=DLanesBridge.line(185,diagnostic,now,0);
            }
            if (row==null) return out;
            try { Log.i("DanpungTheme",row); } catch (Throwable ignored) { }
            return out;
        } catch (Throwable unavailable) { return selected >= 0 ? selected : raw; }
    }
}
