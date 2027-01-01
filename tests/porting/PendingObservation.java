// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Reorder a pending PP callback around another publisher's selection and expiry. */
public final class PendingObservation {
    private static final Class<?> PP = DanpungPendingSwitch.class;
    private static final Object service = new Object();
    private static final SwitchCore state = new SwitchCore();
    private static volatile long now = 1000L;
    private static Method publish;
    private static Object gate;

    private static Field field(String name) throws Exception {
        Field f = PP.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static void race(int generation, int target) throws Exception {
        FutureTask<Void> callback = new FutureTask<Void>(() -> {
            publish.invoke(null, service, false);
            return null;
        });
        synchronized (gate) {
            Thread delayed = new Thread(callback);
            delayed.setDaemon(true);
            delayed.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (delayed.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline)
                Thread.sleep(1L);
            if (delayed.getState() != Thread.State.BLOCKED) throw new AssertionError("no waiting callback");
            synchronized (PP) {
                if (target != 0) {
                    field("selectionEpoch").setInt(null, generation);
                    state.cancel();
                    state.target = new SwitchCore.Peer("peer", "serial", target, 1, 0);
                    state.selectedAt = ++now;
                    if (!state.change(SwitchCore.CONFIRM, true, now, 0))
                        throw new AssertionError("selection not confirmed");
                } else {
                    now = state.selectedAt + 10001;
                }
            }
            publish.invoke(null, service, false);
        }
        callback.get(3, TimeUnit.SECONDS);
    }

    public static void main(String[] args) throws Exception {
        if (!WirelessPolicy.available()) throw new AssertionError("host JNI required");
        publish = PP.getDeclaredMethod("publish", Object.class, boolean.class);
        publish.setAccessible(true);
        gate = field("PUBLISH_LOCK").get(null);
        Class<?> runtime = DanpungPendingSwitch.Runtime.class;
        field("runtime").set(null, Proxy.newProxyInstance(runtime.getClassLoader(),
                new Class<?>[] {runtime}, (proxy, method, values) -> {
                    if ("now".equals(method.getName())) return Long.valueOf(now);
                    throw new AssertionError("unexpected action " + method.getName());
                }));
        field("owner").set(null, new WeakReference<Object>(service));
        field("core").set(null, state);
        race(1, 1);
        race(1, 0);
        race(2, 2);
        race(2, 0);
        race(3, 1);
    }
}
