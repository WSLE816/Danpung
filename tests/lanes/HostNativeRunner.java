// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.util.Arrays;
import kr.danpung.dnative.DAaBridge;
import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.HostLaneLibrary;

/** One fresh JVM per host test. Tests of missing libraries run without this entry point. */
public final class HostNativeRunner {
    private static HostLaneLibrary lanes;

    public static HostLaneLibrary lanes() {
        if (lanes == null) throw new AssertionError("run this test through HostNativeRunner");
        return lanes;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("DAA DLanes mainClass [args...]");
        // DiPO, unlike GPM, has no DAA. Exercise its shared lane and tunnel code in that configuration too.
        if (!"--cp".equals(args[0])) {
            System.load(args[0]);
            if (DAaBridge.nativeRouteFilter(new int[0]) != -1)
                throw new AssertionError("DAA accepted an empty route frame");
        }
        lanes = new HostLaneLibrary(args[1]);
        lanes.enable(true);
        if (DLanesBridge.laneEstimate(0, null, null, 0, 0) != 1)
            throw new AssertionError("DLanes estimate reset failed");
        Class.forName(args[2]).getMethod("main", String[].class)
                .invoke(null, (Object) Arrays.copyOfRange(args, 3, args.length));
        lanes.expect(true);
    }
}
