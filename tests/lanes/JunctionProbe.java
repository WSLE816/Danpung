// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesBridge;

/** Test-only access to the non-publishing Rust exit selection protocol. */
final class JunctionProbe {
    static int[] rows;

    static void route(Object owner) {
        DanpungJunction.route(owner,DanpungJunction.begin(owner),rows);
    }

    static void resetForTest() {
        DanpungJunction.sessionEnd();
        rows = null;
    }

    static final int W_NOLANES = 12;
    private static final int WORDS = 23, R_NEXT_RIGHT = 6;
    static boolean rightExit(int type, int sign) {
        int[] request = new int[WORDS];
        request[3] = type;
        request[4] = sign;
        return DLanesBridge.cpJunction(request, null) && request[R_NEXT_RIGHT] == 1;
    }

    static int[] select(int type, int nextType, int[] set) {
        return select(type, 0, nextType, 0, set);
    }

    static int[] select(int type, int nextType, int nextAngleSign, int[] set) {
        return select(type, 0, nextType, nextAngleSign, set);
    }

    static int[] select(int type, int angle, int nextType, int nextAngle, int[] set) {
        int[] request = new int[WORDS];
        request[1] = type; request[2] = angle; request[3] = nextType; request[4] = nextAngle;
        return DLanesBridge.cpJunction(request, set) ? java.util.Arrays.copyOf(request, 6)
                : new int[] {-1, -1, 0, 0, 0, W_NOLANES};
    }
}
