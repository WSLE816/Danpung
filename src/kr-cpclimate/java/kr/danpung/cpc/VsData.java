// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/VsData.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import kr.danpung.dnative.DCarPlayBridge;

/** Catalog data and its access index live in libDCarPlay. */
final class VsData {
    private VsData() { }
    private static final int[] EMPTY = new int[0];

    static byte[] catalog(int table) {
        int n = DCarPlayBridge.vehicleFrame(4, new byte[0], 0, 0, EMPTY, table);
        if (n <= 0 || n > 32768) throw new IllegalArgumentException("catalog size");
        byte[] bytes = new byte[n];
        if (DCarPlayBridge.vehicleFrame(4, bytes, 0, n, EMPTY, table) != n)
            throw new IllegalArgumentException("catalog data");
        return bytes;
    }

    static byte[] values() { return catalog(1); }
}
