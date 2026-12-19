// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dclimate;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.media.AudioManager;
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
    private static final int FRONT_DRIVER_ONLY = 24, FRONT_DRIVER_C = 28;
    private static final int FRONT_PASSENGER_C = 29, FRONT_PASSENGER_F = 31;
    private static final long MOVING_OPS = 0x1fffffffeL;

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
        return transaction(b, m.service, codes[index], m.result, args);
    }

    private static int optionalFlag(IBinder b, int code) {
        if (code <= 0) return -1;
        try { return transaction(b, 1, code, 'Z', NO_ARGS); }
        catch (Exception unavailable) { return -1; }
    }

    private static int transaction(IBinder b, int service, int code, char result, int[] args) throws Exception {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(INTERFACES[service]);
            for (int arg : args) data.writeInt(arg);
            if (!b.transact(code, data, reply, 0)) throw new IllegalStateException("transact");
            reply.readException();
            if (result == 'V') return 0;
            if (reply.dataAvail() < 4) throw new IllegalStateException("short reply");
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

    // CALL에는 원래 DCC4 op가 없다. 같은 OEM 명령을 생성하는 모든 op의 비트를 요구한다.
    // 후속 정책에서 일부 op가 금지되면 동일 OEM 명령을 통한 우회도 허용되지 않는다.
    static long ops(int id, int[] args) {
        if (id == 0x0104) {
            switch (args[0]) {
                case 2: return bits(1, 2, 20);
                case 5: return bits(3, 4, 19, 22);
                case 6: return bits(15, 27);
                case 8: return bits(12);
                case 9: return bits(11);
                case 10: return bits(13);
                case 11: return bits(14);
                case 22: return bits(16);
                default: return 0;
            }
        }
        if (id == 0x0105) {
            switch (args[0]) {
                case FRONT_DRIVER_ONLY: return bits(17);
                case FRONT_DRIVER_C: return bits(1, 2, 20);
                case FRONT_PASSENGER_C:
                case FRONT_PASSENGER_F: return bits(9, 10, 21);
                default: return 0;
            }
        }
        if (id >= 0x0309 && id <= 0x030c) return seat(id - 0x0309);
        // B-CAN 앞좌석 VR 단수 명령과 4좌석 요청(-1은 그 좌석을 바꾸지 않는다)도 같은 좌석 op를 요구한다.
        if (id == 0x0803 || id == 0x0804) return seat(id - 0x0803);
        if (id == 0x020a) {
            long mask = 0;
            for (int i = 0; i < 4 && i < args.length; i++) if (args[i] != -1) mask |= seat(i);
            return mask;
        }
        if (id == 0x020b) {
            if (args.length < 8 || args[0] != 3 || args[1] != 3 || args[2] != 3 || args[7] != 3) return 0;
            long mask = 0;
            for (int i = 0; i < 4; i++) {
                int v = args[3 + i];
                if (v != 0xF && v != -1) mask |= seat(i);
            }
            return mask;
        }
        if (id == 0x0801) return bits(18);
        if (id == 0x0802) return bits(32);
        return 0;
    }

    private static long seat(int index) {
        return bits(5 + index, 23 + index, 28 + index);
    }

    private static long bits(int... values) {
        long mask = 0;
        for (int v : values) mask |= 1L << v;
        return mask;
    }

    boolean allows(DClimateProtocol.Call call) {
        try {
            if (readSafety(0x0501) != 0 || readSafety(0x0601) != 0) return false;
            Object audio = audio();
            if (audio == null || mode(audio) != AudioManager.MODE_NORMAL || sco(audio)) return false;
            if (call.role == DClimateProtocol.CP) return true;
            if (call.role != DClimateProtocol.AA || !aaEnabled() || !projectionForeground()) return false;
            int gearP = readSafety(0x0401);
            int speed = readSafety(0x0402);
            int regulation = readSafety(0x0701);
            if ((gearP != 0 && gearP != 1) || speed < 0 || speed >= 511
                    || (regulation != 0 && regulation != 1)) return false;
            long ops = ops(DClimateProtocol.METHODS[call.index].id, call.args);
            if (ops == 0) return false;
            if (gearP == 1 && speed == 0 && regulation == 0) return true;
            return krRegion() && (ops & MOVING_OPS) == ops;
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
