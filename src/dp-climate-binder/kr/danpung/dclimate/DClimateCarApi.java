// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/CarApi.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.dclimate;

import android.os.IBinder;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * The car's own binder calls, looked up by name in its framework (automotive.jar is on the boot class path)
 * instead of numbers written for one firmware: AIDL numbers its calls in declaration order, so a firmware
 * whose services gained or lost a method numbers them differently, and a hard-coded number would call
 * something else. A call whose method is missing, or has other parameter or return types, comes back as -1
 * and cp-climate leaves that control out.
 *
 * Only void instance callbacks may be answered by this Binder. Forward the ordered Android
 * declarations to Rust for a complete match before registering either listener.
 */
public final class DClimateCarApi {
    public static final String DATC = "com.hkmc.datc.IDATCService", DATC_LISTENER = "com.hkmc.datc.IDATCListener";
    public static final String USM = "com.hkmc.usm.IUSMService", VR = "com.hkmc.vr.IVRService";
    public static final String BCM = "com.hkmc.bcm.IBCMService", BCM_LISTENER = "com.hkmc.bcm.IBCMListener";
    private DClimateCarApi() {
    }

    /** the transaction code of iface.method if the method exists with exactly this descriptor, else -1 */
    public static int code(String iface, String method, String descriptor) {
        try {
            Class<?> i = Class.forName(iface);
            Method m = only(i.getMethods(), method);
            if (m == null || !descriptor.equals(descriptor(m))) return -1;
            Field f = Class.forName(iface + "$Stub").getDeclaredField("TRANSACTION_" + method);
            if (f.getType() != int.class || !Modifier.isStatic(f.getModifiers())) return -1;
            f.setAccessible(true);
            int code = f.getInt(null);
            return code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION ? code : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    static boolean listener(int service, String iface) {
        try {
            Class<?> type = Class.forName(iface);
            int count = DClimateProtocol.listenerCount(service);
            if (count <= 0) return false;
            Method[] calls = new Method[count], methods = type.getMethods();
            for (Field f : Class.forName(iface + "$Stub").getDeclaredFields()) {
                if (!f.getName().startsWith("TRANSACTION_")) continue;
                if (f.getType() != int.class || !Modifier.isStatic(f.getModifiers())) return false;
                f.setAccessible(true);
                int slot = f.getInt(null) - IBinder.FIRST_CALL_TRANSACTION;
                if (slot < 0 || slot >= calls.length || calls[slot] != null) return false;
                Method m = only(methods, f.getName().substring("TRANSACTION_".length()));
                if (m == null || m.getReturnType() != void.class) return false;
                calls[slot] = m;
            }
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < calls.length; i++) {
                if (calls[i] == null) return false;
                if (i != 0) text.append('\n');
                text.append(i + IBinder.FIRST_CALL_TRANSACTION).append(':').append(calls[i].getName()).append('(');
                Class<?>[] params = calls[i].getParameterTypes();
                for (int j = 0; j < params.length; j++) text.append(j == 0 ? "" : ",").append(params[j].getName());
                text.append(')');
            }
            return DClimateProtocol.listenerMatches(service, text.toString().getBytes("UTF-8"));
        } catch (Throwable unavailable) { return false; }
    }

    /** the one method of that name, or null if there is none or more than one */
    private static Method only(Method[] methods, String name) {
        Method found = null;
        for (Method m : methods) {
            if (!m.getName().equals(name)) continue;
            if (found != null || Modifier.isStatic(m.getModifiers())) return null;
            found = m;
        }
        return found;
    }

    /** a JVM method descriptor, e.g. "(III)V" */
    static String descriptor(Method m) {
        StringBuilder s = new StringBuilder("(");
        for (Class<?> p : m.getParameterTypes()) s.append(desc(p));
        return s.append(')').append(desc(m.getReturnType())).toString();
    }

    static String desc(Class<?> c) {
        if (c.isArray()) return "[" + desc(c.getComponentType());
        if (c == int.class) return "I";
        if (c == void.class) return "V";
        if (c == boolean.class) return "Z";
        if (c == byte.class) return "B";
        if (c == long.class) return "J";
        if (c == float.class) return "F";
        if (c == double.class) return "D";
        if (c == short.class) return "S";
        if (c == char.class) return "C";
        return "L" + c.getName().replace('.', '/') + ";";
    }
}
