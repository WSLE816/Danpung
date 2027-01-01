package com.hkmc.gpm;

import android.os.IBinder;

public interface IGpmInterfaces {
    int getGpmStatus();
    int getGPMConnectedMode();

    final class Stub {
        public static int status, mode;
        public static boolean fail;
        public static Runnable afterMode;
        private static final IGpmInterfaces SERVICE = new IGpmInterfaces() {
            public int getGpmStatus() {
                if (fail) throw new IllegalStateException("GPM status unavailable");
                return status;
            }
            public int getGPMConnectedMode() {
                int observed=mode;
                Runnable next=afterMode;
                afterMode=null;
                if(next!=null)next.run();
                return observed;
            }
        };
        public static IGpmInterfaces asInterface(IBinder binder) { return binder == null ? null : SERVICE; }
    }
}
