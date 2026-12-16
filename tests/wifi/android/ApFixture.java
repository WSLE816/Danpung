// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/** Host setup for both javac and restored DEX tests. The service, lease and wake code runs in the app. */
final class ApFixture {
    private static final Class<?> AP = DanpungExistingAp.class;
    private static final Class<?> CLIENT = ExistingApClient.class;
    // Preserve the loaded firmware's names, including any V040 porter substitutions.
    private static final String PP = (String) get(AP, "ppHelperClass");
    private static final String DIPO = (String) get(AP, "dipoBridgeClass");
    private static final Class<?> CONTEXT = (Class<?>) get(AP, "contextParamType");

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object get(Class<?> owner, String name) {
        try { return field(owner, name).get(null); }
        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private static void set(Class<?> owner, String name, Object value) {
        try { field(owner, name).set(null, value); }
        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private static void call(Class<?> owner, String name, Object instance) {
        try {
            Method m = owner.getDeclaredMethod(name);
            m.setAccessible(true);
            m.invoke(instance);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    static void stockHooks(String pp, String dipo, Class<?> context) {
        set(AP, "ppHelperClass", pp);
        set(AP, "dipoBridgeClass", dipo);
        set(AP, "contextParamType", context);
    }

    static void install(ExistingApClient.Runtime runtime, int role) {
        ExistingApClient.stop();
        set(CLIENT, "manual", true);
        set(CLIENT, "runtime", runtime);
        set(CLIENT, "stateListener", null);
        set(CLIENT, "everExternal", false);
        set(CLIENT, "lastState", ExistingApClient.STATE_STOCK);
        ExistingApClient.start(role);
    }

    // Exercise the real log switch and the Method.invoke path used by the restored app.
    // The two test methods stand in for SystemProperties.get and Log.i only in this JVM.
    private static volatile List<String> aaver, builtIn;
    private static volatile boolean logging;

    public static String logProperty(String key, String fallback) {
        return "persist.danpung.log".equals(key) ? (logging ? "1" : "0") : fallback;
    }

    public static int logInfo(String tag, String line) {
        List<String> sink = "DanpungPPSwitch".equals(tag) ? aaver
                : "DanpungExistingAp".equals(tag) ? builtIn : null;
        if (sink != null) sink.add(line);
        return 0;
    }

    private static Method logMethod(String name) {
        try {
            Method m = ApFixture.class.getDeclaredMethod(name, String.class, String.class);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    static void captureAaver(List<String> lines) {
        aaver = lines;
        logging = lines != null;
        set(AP, "sysPropGet", lines == null ? null : logMethod("logProperty"));
        set(AP, "logInfo", lines == null && builtIn == null ? null : logMethod("logInfo"));
    }

    static void disableAaverLog() { logging = false; }

    static void captureBuiltIn(List<String> lines) {
        builtIn = lines;
        set(AP, "logInfo", lines == null && aaver == null ? null : logMethod("logInfo"));
    }

    static void reset() {
        synchronized (AP) {
            ExistingApClient.bindRoute(0);
            ((Reference<?>) get(AP, "service")).clear();
            set(AP, "attached", (Long) get(AP, "attached") + 1L);
            set(AP, "role", 0);
            call(AP, "clearPendingSlotsLocked", null);
            Object wake = get(AP, "pendingWake");
            if (wake != null) {
                call(wake.getClass().getSuperclass(), "detached", wake);
                // Other apps deliberately omit GpmWake from their DEX.
                if (wake.getClass().getName().endsWith("$GpmWake")) {
                    for (String key : new String[]{"EXT_DATA_INSTANCES", "EXT_CRED_INSTANCES", "EXPLORER_CANCEL_SEQ"})
                        ((Map<?, ?>) get(wake.getClass(), key)).clear();
                }
            }
            set(AP, "pendingWake", null);
            for (String key : new String[]{"ppRequestSeq", "dipoRequestSeq", "gpmRequestSeq"})
                set(AP, key, (Long) get(AP, key) + 1L);
            stockHooks(PP, DIPO, CONTEXT);
            set(AP, "ppSwitchResolved", false);
            for (String key : new String[]{"ppSwitchClass", "ppAttachDevices", "ppDetachDevices", "ppNameMethod"})
                set(AP, key, null);
            captureAaver(null);
            captureBuiltIn(null);
            set(AP, "builtInFixes", 0);
            set(AP, "builtInFixAt", 0L);
            set(AP, "builtInSkipLoggedAt", -1L);
            synchronized (get(AP, "AAVER_LOCK")) { set(AP, "aaverSeq", 0); }
        }
    }
}
