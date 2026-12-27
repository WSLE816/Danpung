// SPDX-License-Identifier: GPL-3.0-or-later
package com.ev6.cpwl;

/** Host double of the screen verdict. test_dipo_owner.py checks how the real one is reached. */
public final class DanpungProjectionOwner {
    public static volatile int gate, asked;

    public static int volumeGate() {
        asked++;
        return gate;
    }
}
