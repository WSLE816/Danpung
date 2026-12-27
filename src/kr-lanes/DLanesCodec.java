// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dnative;

/** JNI access shared by the phone and the receiver of OEM lane frames. */
public final class DLanesCodec {
    private DLanesCodec() { }

    public static int aaArrow(int shape) {
        return Math.max(0, DLanesBridge.laneData(1, shape, null, null));
    }

    public static int icon(int angle) {
        return Math.max(0, DLanesBridge.laneData(2, angle, null, null));
    }

    public static int summary(byte[] frame) {
        return DLanesBridge.laneData(3, 0, frame, null);
    }

    public static int legacy(byte[] text, byte[] output) {
        return DLanesBridge.laneData(4, 0, text, output);
    }
}
