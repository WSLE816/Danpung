// SPDX-License-Identifier: GPL-3.0-or-later
package android.os;

/** Only the gear service is present. This fixture never touches a device. */
public final class ServiceManager {
    public static IBinder getService(String name) {
        if (!"com.hkmc.micom.system".equals(name)) return null;
        return (IBinder) java.lang.reflect.Proxy.newProxyInstance(ServiceManager.class.getClassLoader(),
                new Class<?>[]{IBinder.class}, new java.lang.reflect.InvocationHandler() {
            public Object invoke(Object self, java.lang.reflect.Method m, Object[] args) {
                throw new AssertionError("no real transaction");
            }
        });
    }
}
