// SPDX-License-Identifier: GPL-3.0-or-later
package com.hkmc.cluster;

import android.os.IBinder;
import android.os.ServiceManager;
import java.lang.reflect.Proxy;
import kr.danpung.dtbt.DTbtFixture;

public interface IClusterService extends DTbtFixture.Service {
    IBinder asBinder();
    void updateNavigationTBTTrapInfoNew(NavigationCluster.NaviTbtTrapInfo value);

    final class Stub {
        public static IClusterService asInterface(IBinder binder) {
            System.err.println("dtbt:bind");
            String mode = System.getProperty("mock", "");
            if ("null".equals(mode)) return null;
            return (IClusterService) Proxy.newProxyInstance(IClusterService.class.getClassLoader(),
                    new Class<?>[] { IClusterService.class }, (proxy, method, args) -> {
                        if ("asBinder".equals(method.getName()))
                            return "mismatch".equals(mode) ? null : binder;
                        if (!"updateNavigationTBTInfo".equals(method.getName()))
                            throw new AssertionError("unexpected OEM call");
                        StringBuilder call = new StringBuilder("dtbt:write");
                        for (Object v : args)
                            call.append(" ").append(v instanceof Float ? Float.floatToRawIntBits((Float) v) : (Integer) v);
                        System.err.println(call.toString());
                        if ("die".equals(mode)) ServiceManager.alive = false;
                        if ("throw".equals(mode)) throw new IllegalStateException("reply lost");
                        if ("deny".equals(mode)) throw new SecurityException("permission");
                        return null;
                    });
        }
    }
}
