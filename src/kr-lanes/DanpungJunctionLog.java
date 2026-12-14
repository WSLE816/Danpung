// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.util.Log;

/** DiPO와 Navi가 프로세스별로 사용하는 hudjv 기록 형식과 연속 중복 억제. */
final class DanpungJunctionLog {
    private static final Object LINE = new Object();
    private static int lineSequence, lineGeneration;
    private static String lastLine;

    private DanpungJunctionLog() { }

    static void resetForTest() {
        synchronized (LINE) {
            lineSequence = 0;
            lineGeneration = 0;
            lastLine = null;
        }
    }

    /** One numeric hudjv line, on change only (seq aside), while the log switch is on; true when it was written. */
    static boolean line(String source, int ev, int a, int b, int type, int lanes, int exit, int side, int mode, int meters,
                     int link, int setIndex, int why) {
        try {
            if (!DanpungLog.on()) return false;
            String body = "ev=" + ev + " a=" + DanpungStandard.clamp(a, -1, 65535) + " b=" + DanpungStandard.clamp(b, -1, 65535)
                    + " type=" + DanpungStandard.clamp(type, -1, 255) + " lanes=" + DanpungStandard.clamp(lanes, 0, 8)
                    + " exit=" + DanpungStandard.clamp(exit, 0, 2) + " side=" + side + " mode=" + mode
                    + " m=" + DanpungStandard.clamp(meters, -1, 99999999) + " li=" + DanpungStandard.clamp(link, -1, 65535)
                    + " si=" + DanpungStandard.clamp(setIndex, -1, 65535) + " why=" + why;
            int sequence;
            synchronized (LINE) {
                int generation = DanpungLog.generation();
                if (generation != lineGeneration) {
                    lineGeneration = generation;
                    lastLine = null;
                }
                if (body.equals(lastLine)) return false;
                lastLine = body;
                lineSequence = lineSequence >= 99999999 ? 1 : lineSequence + 1;
                sequence = lineSequence;
            }
            String text = "hudjv v=1 seq=" + sequence + " " + body;
            if ("cp".equals(source)) DanpungLane.note(source, text);
            else Log.i(DanpungLane.TAG, DanpungLane.stamp() + " src=" + source + " " + text);
            return true;
        } catch (Throwable ignored) {
            return false; // diagnostics only
        }
    }
}
