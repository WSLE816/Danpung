// SPDX-License-Identifier: GPL-3.0-or-later
package com.hkmc.media;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

/** Host double of the stock volume calls. Other tests leave the service unavailable (level -1). */
public class MicomAudioManager {
    public static int level = -1, steps = 45, reads, wrong;
    public static Runnable during;
    /** Runs inside getRearSleepMode, a call before setVolume that waits for a lock of the stock service. */
    public static Runnable asking, streamQuery;

    // The slider's side of the service.
    public static final Map<Integer, StreamTypeParameter> streams = new HashMap<Integer, StreamTypeParameter>();
    public static final TreeSet<Integer> stack = new TreeSet<Integer>();
    public static int minimum, stream, rear, radio, aux, sets, unmutes, open;
    public static boolean muted, ignore, refuse, broken;
    public static Object lock;
    /** Runs inside setVolume before the level changes, and inside setMuteStreams. */
    public static Runnable setting, unmuting;

    public static void reset() {
        level = 10;
        steps = 45;
        minimum = sets = unmutes = reads = wrong = open = 0;
        stream = 14;
        rear = 2;
        radio = aux = -1;
        muted = ignore = refuse = broken = false;
        lock = null;
        during = asking = streamQuery = setting = unmuting = null;
        stack.clear();
        streams.clear();
        int[][] table = { { 14, 22, 4 }, { 0, 21, 4 }, { 38, 21, 7 }, { 1, 21, 1 }, { 13, 52, 5 }, { 10, 51, 5 },
                { 11, 53, 5 }, { 12, 60, 5 }, { 20, 11, 9 }, { 21, 12, 9 }, { 22, 41, 9 }, { 23, 42, 9 }, { 24, 43, 9 },
                { 44, 44, 9 }, { 25, 32, 9 }, { 33, 8, -1 }, { 55, 81, 9 }, { 31, 6, -1 } };
        for (int[] row : table) streams.put(row[0], new StreamTypeParameter(row[1], row[2]));
    }

    private static boolean answers() {
        if (lock != null && Thread.holdsLock(lock)) wrong++;
        return level >= 0;
    }

    public int getVolumeGroupInfoMember(int group, int member) {
        if (!answers()) {
            if (member == 3) reads++;
            return -1;
        }
        if (group == 7 && member == 3) return radio;
        if (group == 1 && member == 3) return aux;
        if (group != 4 || (member != 3 && member != 6 && member != 7)) {
            wrong++;
            return -1;
        }
        if (member == 7) return steps;
        if (member == 6) return minimum;
        reads++;
        int now = level;
        if (during != null) during.run();
        return now;
    }

    public int getCurrentStreamType() {
        if (streamQuery != null) streamQuery.run();
        return answers() ? stream : 0;
    }
    public StreamTypeParameter getStreamTypeParameter(int id) { return answers() ? streams.get(id) : null; }
    public boolean getUserMuteState() { return answers() && muted; }
    public int getRearSleepMode() {
        if (asking != null) asking.run();
        return answers() ? rear : -1;
    }
    public boolean hasStreamTypeInAudioStack(int id) { return answers() && stack.contains(id); }

    public boolean setVolume(int id, int value, int flags) {
        if (!answers()) return false;
        if (id != 14 || flags != 1 || value < minimum || value > steps || open++ != 0) wrong++;
        sets++;
        try {
            if (setting != null) setting.run();
            if (broken) throw new IllegalStateException("service");
            if (refuse) return false;
            if (!ignore) level = value;
            return true;
        } finally {
            open--;
        }
    }

    public boolean setMuteStreams(int mode, int flags) {
        if (!answers()) return false;
        if (mode != 0 || flags != 1) wrong++;
        unmutes++;
        if (unmuting != null) unmuting.run();
        muted = false;
        return true;
    }
}
