// SPDX-License-Identifier: GPL-3.0-or-later
package android.app;
import android.content.*;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** OEM V039/V040: an app-less ReceiverList has no delivery target even
 * when a caller-null registration itself succeeds. No mock reply here. */
public final class ActivityManagerNative extends Context implements IActivityManager {
    private static final ActivityManagerNative TEST = new ActivityManagerNative();
    private static final String PERM = "android.permission.WRITE_SECURE_SETTINGS";
    private int sends, scenario;
    private Intent explicit;
    public int startActivity(IApplicationThread caller, String pkg, Intent intent, String type,
            android.os.IBinder to, String who, int request, int flags, String path,
            android.os.ParcelFileDescriptor fd, android.os.Bundle options) {
        if (caller != null || pkg != null || intent != explicit || type != null || to != null ||
                who != null || request != -1 || flags != 0 || path != null || fd != null || options != null)
            throw new AssertionError("non-standalone activity request");
        return scenario;
    }

    public static IActivityManager getDefault() { return TEST; }

    public void sendBroadcast(Intent intent, String permission) {
        String expected = scenario == 4 ? "com.hkmc.intent.action.Request_Info_Destination"
                : "com.hkmc.telematics.gis.action." + (scenario == 2 ? "SEARCH_CHARGING_STATION" : "REQUEST_NEAREST_CHARGING_STATION");
        if (!PERM.equals(permission) || !"com.mnsoft.navi".equals(intent.pkg)
                || !expected.equals(intent.getAction()))
            throw new AssertionError();
        sends++;
        if (scenario == 0) throw new SecurityException("send");
    }

    public static void main(String[] args) throws Exception {
        int[] safe = {1,0,0,0,0};
        Method m = Class.forName("kr.danpung.dclimate.DEvBinderMain").getDeclaredMethod("request",
                Context.class, int.class, DataOutputStream.class, Intent.class, int[].class, long.class, long.class);
        m.setAccessible(true);
        for (int scenario : new int[]{0,1,2,4}) {
            TEST.scenario = scenario;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try {
                m.invoke(null, TEST, Math.max(1,TEST.scenario), new DataOutputStream(bytes), null, safe, 5L, 605L);
                if (TEST.scenario == 0 || bytes.size() != 4 ||
                        java.nio.ByteBuffer.wrap(bytes.toByteArray()).getInt() !=
                            (scenario == 2 ? 1 : 0x45565230 + scenario)) throw new AssertionError();
            } catch (InvocationTargetException ex) {
                if (TEST.scenario != 0 || !(ex.getCause() instanceof SecurityException) ||
                        bytes.size() != 0) throw ex;
            }
        }
        for (int op=1; op<=4; op++) {
            for (int i=0; i<8; i++) {
                TEST.scenario=op;
                int[] late = safe.clone();
                if (i < 5) late[i] = i == 0 ? 0 : 1;
                if (i == 7) late[4] = -1;
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                m.invoke(null, TEST, op, new DataOutputStream(bytes), null, late, 5L,
                        i == 5 ? 606L : i == 6 ? 4L : 6L);
                if (bytes.size()!=4 || java.nio.ByteBuffer.wrap(bytes.toByteArray()).getInt()!=0x45564231)
                    throw new AssertionError("late EV command " + op + "/" + i);
            }
        }
        if (TEST.sends != 4) throw new AssertionError();
        Method start = m.getDeclaringClass().getDeclaredMethod("startSettings", Intent.class);
        start.setAccessible(true);
        TEST.explicit = new Intent("android.intent.action.MAIN");
        for (int code : new int[]{-4,-1,0,1,2,3,4}) {
            TEST.scenario = code;
            if (!Integer.valueOf(code).equals(start.invoke(null,TEST.explicit))) throw new AssertionError();
        }
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        m.invoke(null, TEST, 3, new DataOutputStream(result), TEST.explicit, safe, 10L, 10L);
        if (java.nio.ByteBuffer.wrap(result.toByteArray()).getInt()!=TEST.scenario)
            throw new AssertionError("settings dispatch result");
        System.out.println("EV permission denial, 32 late vetoes, dispatch-only acknowledgement, settings results passed");
    }
}
