// SPDX-License-Identifier: GPL-3.0-or-later
package com.hkmc.media;

/** Host double. Only the type and the volume group of one stream. */
public class StreamTypeParameter {
    final int type, group;

    StreamTypeParameter(int type, int group) {
        this.type = type;
        this.group = group;
    }

    public int getType() { return type; }
    public int getVolumeGroup() { return group; }
}
