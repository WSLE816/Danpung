// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.os.IBinder;
import android.os.Parcel;
import java.lang.reflect.Method;
import java.util.List;

/** DCB1 호출을 현재 펌웨어의 AIDL에 결속한다. 안전 판정에는 이전 프레임의 값을 사용하지 않는다. */
class DClimateOem {
    static final String[] SERVICES = { "", "com.hkmc.micom.datc", "com.hkmc.micom.bcm",
        "com.hkmc.micom.usm", "com.hkmc.micom.system", "com.hkmc.micom.mode", "com.hkmc.micom.pgs",
        "com.hkmc.regulation", "com.hkmc.vr" };
    static final String[] INTERFACES = { "", DClimateCarApi.DATC, DClimateCarApi.BCM, DClimateCarApi.USM,
        "com.hkmc.micom.ISystemService", "com.hkmc.mode.IModeManager", "com.hkmc.pgs.IPgsService",
        "com.hkmc.regulation.IRegulationManager", DClimateCarApi.VR };
    static final int[] NO_ARGS = new int[0];

    final int[] codes = new int[DClimateProtocol.METHODS.length];
    final long abi;
    private final Method getService;
    private final int extendedCode = DClimateCarApi.code(DClimateCarApi.DATC, "isSupportExtTempRange", "()Z");
    private final int evLoHiCode = DClimateCarApi.code(DClimateCarApi.DATC, "isSupportEVLoHiDisp", "()Z");

    DClimateOem() {
        long mask = 0;
        for (int i = 0; i < codes.length && i < 64; i++) {
            DClimateProtocol.Method m = DClimateProtocol.METHODS[i];
            codes[i] = DClimateCarApi.code(INTERFACES[m.service], m.name, m.signature);
            if (codes[i] > 0) mask |= 1L << i;
        }
        abi = mask;
        Method lookup = null;
        try { lookup = Class.forName("android.os.ServiceManager").getMethod("getService", String.class); }
        catch (Exception unavailable) { /* 호스트 및 누락된 서비스 관리자 */ }
        getService = lookup;
    }

    IBinder service(int id) throws Exception {
        if (getService == null) return null;
        return (IBinder)getService.invoke(null, SERVICES[id]);
    }

    long serviceCaps() {
        long mask = 0;
        for (int i = 1; i < SERVICES.length; i++) {
            try {
                IBinder binder = service(i);
                if (binder != null && binder.isBinderAlive()) mask |= 1L << (i - 1);
            } catch (Exception unavailable) { /* 다음 서비스는 독립적으로 검사한다. */ }
        }
        return mask;
    }

    int invoke(IBinder b, int index, int[] args) throws Exception {
        DClimateProtocol.Method m = DClimateProtocol.METHODS[index];
        return transaction(b, INTERFACES[m.service], codes[index], m.result, args);
    }

    private static int optionalFlag(IBinder b, int code) {
        if (code <= 0) return -1;
        try { return transaction(b, INTERFACES[1], code, 'Z', NO_ARGS); }
        catch (Exception unavailable) { return -1; }
    }

    static int transaction(IBinder b, String iface, int code, char result, int[] args) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(iface);
            for (int arg : args) data.writeInt(arg);
            if (!b.transact(code, data, reply, 0)) throw new IllegalStateException("transact");
            reply.readException();
            if (result == 'V') return 0;
            if (reply.dataAvail() != 4) throw new IllegalStateException("scalar reply");
            if (result == 'F') return Float.floatToRawIntBits(reply.readFloat());
            int v = reply.readInt();
            if (result == 'Z' && v != 0 && v != 1) throw new IllegalStateException("boolean");
            return v;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    int readSafety(int method) throws Exception {
        int index = DClimateProtocol.methodIndex(method);
        IBinder b = service(method >>> 8);
        if (b == null || codes[index] <= 0) throw new IllegalStateException("safety service");
        return invoke(b, index, NO_ARGS);
    }

    Object audio() throws Exception {
        IBinder binder = (IBinder)getService.invoke(null, "audio");
        if (binder == null) return null;
        return Class.forName("android.media.IAudioService$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
    }

    int mode(Object audio) throws Exception {
        return (Integer)Class.forName("android.media.IAudioService").getMethod("getMode").invoke(audio);
    }

    boolean sco(Object audio) throws Exception {
        return (Boolean)Class.forName("android.media.IAudioService").getMethod("isBluetoothScoOn").invoke(audio);
    }

    private static String prop(String key) throws Exception {
        return (String)Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
    }

    boolean aaEnabled() throws Exception { return "1".equals(prop("persist.danpung.aa.climate")); }
    boolean krRegion() throws Exception { return "KR".equals(prop("ro.product.locale.region")); }

    boolean projectionForeground() throws Exception {
        Object am = Class.forName("android.app.ActivityManagerNative").getMethod("getDefault").invoke(null);
        if (am == null) return false;
        Method getTasks = Class.forName("android.app.IActivityManager").getMethod("getTasks",
                int.class, int.class, Class.forName("android.app.IThumbnailReceiver"));
        List<?> tasks = (List<?>)getTasks.invoke(am, 1, 0, null);
        if (tasks == null || tasks.isEmpty() || !(tasks.get(0) instanceof ActivityManager.RunningTaskInfo)) return false;
        ComponentName top = ((ActivityManager.RunningTaskInfo)tasks.get(0)).topActivity;
        return top != null && "com.google.android.projection.sink".equals(top.getPackageName())
                && "com.google.android.projection.sink.ui.MainActivity".equals(top.getClassName());
    }

    static long ops(int id, int[] args) {
        long mask = DClimateProtocol.operations(id,args);
        return mask>0 ? mask : 0;
    }

    boolean allows(DClimateProtocol.Call call) {
        try {
            long mask = ops(DClimateProtocol.METHODS[call.index].id,call.args);
            if (mask==0) return false;
            int[] s = new int[12];
            s[0] = readSafety(0x0501);
            s[1] = readSafety(0x0601);
            Object audio = audio();
            if (audio==null) return false;
            s[2] = mode(audio);
            s[3] = sco(audio)?1:0;
            int request = DClimateProtocol.gate(7,call.role,s,mask);
            if (request==2) {
                s[4] = aaEnabled()?1:0;
                s[5] = projectionForeground()?1:0;
                s[6] = readSafety(0x0401);
                s[7] = readSafety(0x0402);
                s[8] = readSafety(0x0701);
                s[9] = krRegion()?1:0;
            } else if (request!=3) return false;
            // A camera can take the screen during a blocking audio or role query.
            s[10] = readSafety(0x0501);
            s[11] = readSafety(0x0601);
            return DClimateProtocol.gate(8,call.role,s,mask)==1;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    byte[] execute(DClimateProtocol.Call call) {
        DClimateProtocol.Method m = DClimateProtocol.METHODS[call.index];
        IBinder b;
        try { b = service(m.service); }
        catch (Throwable unavailable) { b = null; }
        if (b == null || codes[call.index] <= 0)
            return DClimateProtocol.result(call.id, m.write() ? DClimateProtocol.LOCKED : DClimateProtocol.UNAVAILABLE, 0, 0);
        if (m.write() && !allows(call)) return DClimateProtocol.result(call.id, DClimateProtocol.LOCKED, 0, 0);
        try {
            int value = invoke(b, call.index, call.args);
            if (m.id == 0x0107 && (extendedCode > 0 || evLoHiCode > 0))
                return DClimateProtocol.rangeResult(call.id, value, optionalFlag(b, extendedCode),
                        optionalFlag(b, evLoHiCode));
            return DClimateProtocol.result(call.id, DClimateProtocol.OK, m.write() ? 0 : 1, value);
        } catch (Throwable failure) {
            return DClimateProtocol.result(call.id, DClimateProtocol.BINDER, 0, 0);
        }
    }
}
