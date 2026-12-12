package android.os;

import java.lang.reflect.Proxy;

/** Synthetic GPM Binder identity for the pre-restart status checks. */
public final class ServiceManager {
    public static boolean gpmAvailable = true;
    private static final IBinder GPM = (IBinder)Proxy.newProxyInstance(
            IBinder.class.getClassLoader(), new Class<?>[]{IBinder.class}, (proxy, method, args) -> null);

    public static IBinder getService(String name) {
        return gpmAvailable && "gpm".equals(name) ? GPM : null;
    }
}
