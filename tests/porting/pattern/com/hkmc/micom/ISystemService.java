// SPDX-License-Identifier: GPL-3.0-or-later
package com.hkmc.micom;
import android.os.IBinder;

public final class ISystemService {
    public static int remaining;
    public int getGearPStatus() { return remaining-- > 0 ? 1 : 0; }
    public static final class Stub {
        public static ISystemService asInterface(IBinder binder) { return new ISystemService(); }
    }
}
