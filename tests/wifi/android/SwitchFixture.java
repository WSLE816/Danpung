// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.util.List;

/** Reset the host's fake Android service between runs, including on restored PhoneProjection DEX. */
final class SwitchFixture {
    private static final Class<?> PP = DanpungPendingSwitch.class;

    private SwitchFixture() { }

    private static Field field(String name) throws ReflectiveOperationException {
        Field f = PP.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object get(String name) {
        try { return field(name).get(null); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static Object owner(String name) {
        Reference<?> value = (Reference<?>) get(name);
        return value == null ? null : value.get();
    }

    private static void set(Object value, String... names) {
        try {
            for (String name : names) field(name).set(null, value);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    static void useProbe(DanpungPendingSwitch.Probe probe) {
        synchronized (PP) {
            set(probe, "probe");
            set(0, "probeSequence");
        }
    }

    static void useRuntime(DanpungPendingSwitch.Runtime runtime) {
        DanpungPendingSwitch.Runtime old;
        Object service, token, sppService, sppToken;
        synchronized (PP) {
            old = (DanpungPendingSwitch.Runtime) get("runtime");
            service = owner("owner");
            sppService = owner("sppOwner");
            sppToken = get("sppQueuedObject");
            SwitchCore core = (SwitchCore) get("core");
            token = core == null ? null : core.queuedObject;
            if (core != null) core.cancel();

            set(runtime, "runtime");
            set(runtime != null, "stateLogging");
            set(null, "stateFeed", "owner", "core", "retired", "table", "tableOwner", "watch",
                    "sppOwner", "sppArmedTarget", "sppRetryTarget", "sppQueuedObject",
                    "timeoutOwner", "timeoutObj", "timeoutAddr", "replacedTimeout", "priorTimeout",
                    "apWaitOwner", "apWaitAddr", "freshBondAddr", "earlyCp", "earlyCpService");
            set(0, "sequence", "supersededCp", "supersededLive", "cpStopDefers", "sppRetries",
                    "sppDeferrals", "sppHfpGrace", "sppSelfCall", "selectionEpoch", "cpDeferSeq",
                    "timeoutSelEpoch", "apWaitRevision", "apWaitSelEpoch");
            set(-1, "timeoutUser", "apWaitUser");
            set(-1L, "freshBondAt", "earlyCpAt");
            set(false, "sppRetryExhausted", "apWaitValid");
            ((List<?>) get("CP_DEFERS")).clear();
        }
        remove(old, service, token);
        remove(old, sppService, sppToken);
    }

    private static void remove(DanpungPendingSwitch.Runtime old, Object service, Object token) {
        if (old != null && service != null && token != null)
            try { old.remove(service, token); }
            catch (Exception e) { throw new AssertionError(e); }
    }
}
