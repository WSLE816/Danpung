// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

/** Compile-only signature. The DiPO owner stage provides the actual JNI bridge. */
public final class DCarPlayBridge {
    private DCarPlayBridge() {}
    public static int clearTbt(Object cluster) { throw new AssertionError(); }
}
