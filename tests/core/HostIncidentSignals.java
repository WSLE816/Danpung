// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import android.util.Log;

/** Replay the one-hour AA report with the production channel worker, ordinary
 * recording off and an isolated logcat stand-in ahead of android.jar. */
public final class HostIncidentSignals {
    public static void main(String[] args) throws Exception {
        SystemProperties.set(DanpungLog.KEY, "0");
        SystemProperties.set("sys.danpung.recent", "1");
        SystemProperties.set("sys.danpung.accstop", "0");
        DanpungLog.reset();
        int generation = DanpungLog.generation();
        if (DanpungLog.on() || !DanpungLog.metrics()) throw new AssertionError("incident gates");
        Log.LINES.clear();
        AaListenRefreshTest.main(args);
        int expected = 0;
        for (String line : Log.LINES) {
            if (line.startsWith("I/DanpungLane: dp src=aa aactl v=1 seq=")
                    && line.contains(" ev=13 a=6 b=4 c=4731 d=")) expected++;
        }
        if (expected != 1) throw new AssertionError("first repeated full listen marker count " + expected);
        if (DanpungLog.on() || DanpungLog.developer() || DanpungLog.generation() != generation)
            throw new AssertionError("enabling incident telemetry must not start a file or developer generation");
        System.out.println("one AA guard marker at 4731 ms, no ordinary recording generation");
    }
}
