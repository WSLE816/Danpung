// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;

/** One private DCore request. No HEV writes or exported Android components. */
public final class DEvBinderMain {
    private static final String HEV = "com.hkmc.hev.IHEVService";
    private static final String NAV = "com.mnsoft.navi";
    private static final String EV = "com.hkmc.daudio.app.ev";
    private static final String GIS = "com.hkmc.telematics.gis.";
    private static final String PERM = "android.permission.WRITE_SECURE_SETTINGS";

    private static int read(String service, String iface, String method, String flag) {
        try {
            int code = DClimateCarApi.code(iface, method, flag == null ? "()I" : "(I)I");
            if (code <= 0) return -1;
            IBinder b = (IBinder)Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "com.hkmc.micom." + service);
            if (b == null || !iface.equals(b.getInterfaceDescriptor())) return -1;
            int[] args = flag == null ? DClimateOem.NO_ARGS : new int[] {
                    Class.forName("com.hkmc.hev.HEVManager$HEVFlag").getField(flag).getInt(null)};
            return DClimateOem.transaction(b, iface, code, 'I', args);
        } catch (Throwable unavailable) { return -1; }
    }

    private static DClimateOem snapshot(Context ctx, DataOutputStream out) throws Exception {
        boolean ev = Boolean.TRUE.equals(Class.forName("com.hkmc.Feature").getMethod("hasFeature",
                String.class).invoke(null, "com.hkmc.hardware.ev"));
        out.writeInt(0x44455631);
        out.writeInt(ev ? 1 : 0);
        if (!ev) return null;
        float soc = Float.NaN;
        int km = -1;
        try {
            ClassLoader l = new dalvik.system.PathClassLoader("/system/framework/com.hkmc.ext.hcan.jar",
                    DEvBinderMain.class.getClassLoader());
            Class<?> cls = l.loadClass("com.hkmc.telematics.hscan.tm_interface.TM_HSCANAdapter");
            Object adapter = cls.getMethod("getDefaultAdapter", Context.class).invoke(null, ctx);
            try {
                soc = ((Float)cls.getMethod("remainBatteryPercentage").invoke(adapter)).floatValue();
            } catch (Throwable unavailable) { /* Range can still be available. */ }
            try {
                km = ((Integer)cls.getMethod("ableDriveDistance", Byte.TYPE).invoke(adapter, (byte)0)).intValue();
            } catch (Throwable unavailable) { /* Keep the SOC reading. */ }
        } catch (Throwable unavailable) { /* No adapter. Both readings stay unknown. */ }
        out.writeFloat(soc);
        out.writeInt(km);
        out.writeInt(read("hev", HEV, "getHEVStatus", "EV_RDY"));
        out.writeInt(read("hev", HEV, "getHEVStatus", "EV_BATTERYCONDITIONING"));
        out.writeInt(read("bcm", DClimateCarApi.BCM, "getBattCondIndSta", null));
        DClimateOem oem = new DClimateOem();
        for (int value : safety(oem)) out.writeInt(value);
        return oem;
    }

    private static final int[] STATUS = {0x0401, 0x0402, 0x0501, 0x0601, 0x0701};

    private static int[] safety(DClimateOem oem) {
        int[] result = new int[STATUS.length];
        for (int i = 0; i < result.length; i++) {
            try { result[i] = oem.readSafety(STATUS[i]); }
            catch (Throwable unavailable) { result[i] = -1; }
        }
        return result;
    }

    private static int startSettings(Intent screen) throws Exception {
        Object manager = Class.forName("android.app.ActivityManagerNative").getMethod("getDefault").invoke(null);
        Method start = Class.forName("android.app.IActivityManager").getMethod("startActivity",
                Class.forName("android.app.IApplicationThread"), String.class, Intent.class, String.class,
                IBinder.class, String.class, Integer.TYPE, Integer.TYPE, String.class,
                android.os.ParcelFileDescriptor.class, android.os.Bundle.class);
        return (Integer)start.invoke(manager,null,null,screen,null,null,null,-1,0,null,null,null);
    }

    private static void navigate(Context ctx, int operation, DataOutputStream out, DClimateOem oem) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        ApplicationInfo app = pm.getApplicationInfo(operation == 3 ? EV : NAV, 0);
        if (!app.enabled || (app.flags & ApplicationInfo.FLAG_SYSTEM) == 0) throw new SecurityException();
        Intent screen = null;
        if (operation == 3) {
            screen = new Intent(Intent.ACTION_MAIN).setClassName(EV, EV + ".MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ActivityInfo info = pm.getActivityInfo(screen.getComponent(), 0);
            if (!info.enabled || !info.exported) throw new SecurityException();
        } else if (pm.checkPermission(PERM, NAV) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException();
        }
        long started = SystemClock.elapsedRealtime();
        int[] facts = safety(oem);
        request(ctx, operation, out, screen, facts, started, SystemClock.elapsedRealtime());
    }

    private static void request(Context ctx, int operation, DataOutputStream out, Intent screen,
                                int[] observed, long started, long now) throws Exception {
        int receipt = DClimateProtocol.evDispatch(operation, observed, started, now);
        if (receipt < 0) throw new IllegalArgumentException();
        if (receipt == 0x45564231) { out.writeInt(receipt); return; }
        if (operation == 3) { out.writeInt(startSettings(screen)); return; }
        // Never register a receiver from systemMain. On Korean V039/V040 a
        // null application record can register but cannot receive a broadcast.
        String action = operation == 4 ? "com.hkmc.intent.action.Request_Info_Destination"
                : GIS + (operation == 1 ? "action.REQUEST_NEAREST_CHARGING_STATION" : "action.SEARCH_CHARGING_STATION");
        ctx.sendBroadcast(new Intent(action).setPackage(NAV), PERM);
        // EVR1 (nearest) and EVR4 (active destination) acknowledge dispatch only.
        out.writeInt(receipt);
    }

    public static void main(String[] args) {
        DataOutputStream out = new DataOutputStream(new FileOutputStream(FileDescriptor.out));
        System.setOut(System.err);
        try {
            if (args.length != 0 || android.os.Process.myUid() != 0) return;
            Looper.prepareMainLooper();
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object system = thread.getMethod("systemMain").invoke(null);
            Context ctx = (Context)thread.getMethod("getSystemContext").invoke(system);
            DClimateOem oem = snapshot(ctx, out);
            out.flush();
            if (oem == null) return;
            int operation = new DataInputStream(new FileInputStream(FileDescriptor.in)).read();
            if (operation >= 1 && operation <= 4) navigate(ctx, operation, out, oem);
            out.flush();
        } catch (Throwable unavailable) { /* DCore rejects missing or short replies. */ }
    }
}
