// SPDX-License-Identifier: GPL-3.0-or-later
package android.os;

public interface IBinder {
    boolean pingBinder();
    boolean isBinderAlive();
    String getInterfaceDescriptor();
}
