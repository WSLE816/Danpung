// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

/** Compile-only signature. The DiPO owner stage provides the actual JNI bridge. */
public final class DCarPlayBridge {
    private DCarPlayBridge() {}
    public static int submitTbt(Object cluster, int type, int side, float direction, float distance,
            int a5, int a6, int unit, int bar, int error) { throw new AssertionError(); }
    public static int clearTbt(Object cluster) { throw new AssertionError(); }
}
