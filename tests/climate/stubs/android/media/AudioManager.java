// SPDX-License-Identifier: GPL-3.0-or-later
package android.media;

/** API 18 values read by the OEM adapter and DiPO vehicle telemetry. */
public abstract class AudioManager {
    public static final int MODE_NORMAL = 0;
    public abstract int getStreamMaxVolume(int stream);
    public abstract int getStreamVolume(int stream);
}
