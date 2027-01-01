// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import android.util.Log;
import kr.danpung.usbexisting.WirelessPolicy;

/** iAP2 has no file writer or fence. It only publishes bounded observations
 * to logcat. No lane encoder is loaded into the accessory process. */
final class DanpungIapMetric {
    private DanpungIapMetric() { }
    private static final int[] sequence = new int[1];

    static boolean enabled(boolean recent) {
        try {
            return WirelessPolicy.decide(681,
                    SystemProperties.getInt("persist.danpung.log", -1),
                    SystemProperties.getInt("persist.danpung.lane.log", 0),
                    SystemProperties.getInt("sys.danpung.recent", 0),
                    SystemProperties.getInt("sys.danpung.accstop", 0), recent ? 1 : 0, 0) == 1;
        } catch (Throwable unavailable) { return false; }
    }

    static void observe(int stage,int... values) {
        try {
            if(!enabled(true))return;
            String line=WirelessPolicy.cpObservation(sequence,stage,values);
            if(line!=null && enabled(true))Log.i("DanpungCpLanes",line);
        } catch(Throwable ignored) { }
    }
}
