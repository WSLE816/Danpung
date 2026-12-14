// SPDX-License-Identifier: GPL-3.0-or-later
package android.os;

/** Host-only. Link availability is controlled separately from the method result. */
public final class ServiceManager {
    public static boolean alive = true;
    public static IBinder checkService(String name) {
        if (!"com.hkmc.micom.cluster".equals(name)) throw new AssertionError(name);
        return new IBinder() {
            public boolean pingBinder() { return alive; }
            public boolean isBinderAlive() { return alive; }
            public String getInterfaceDescriptor() { return "com.hkmc.cluster.IClusterService"; }
        };
    }
}
