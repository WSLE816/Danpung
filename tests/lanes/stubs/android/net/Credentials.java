// SPDX-License-Identifier: GPL-3.0-or-later
package android.net;

public final class Credentials {
    private final int uid;
    Credentials(int value) { uid = value; }
    public int getUid() { return uid; }
}
