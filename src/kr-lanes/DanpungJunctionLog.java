// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.util.Log;

/** DiPO와 Navi가 프로세스별로 사용하는 hudjv 기록 형식과 연속 중복 억제. */
final class DanpungJunctionLog {
    private static final int[] STATE = new int[128];

    private DanpungJunctionLog() { }

    /** One numeric hudjv line, on change only (seq aside), while the log switch is on; true when it was written. */
    static boolean line(String source, int ev, int a, int b, int type, int lanes, int exit, int side, int mode, int meters,
                     int link, int setIndex, int why) {
        try {
            if (!DanpungLog.on()) return false;
            String text;
            synchronized (STATE) {
                int[] values = {ev, a, b, type, lanes, exit, side, mode, meters, link, setIndex, why};
                System.arraycopy(values, 0, STATE, 30, values.length);
                text = DanpungStandard.numericLine(92, STATE, 0);
            }
            if (text == null) return false;
            if ("cp".equals(source)) DanpungLane.note(source, text);
            else Log.i(DanpungLane.TAG, DanpungLane.stamp() + " src=" + source + " " + text);
            return true;
        } catch (Throwable ignored) {
            return false; // diagnostics only
        }
    }
}
