// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemClock;
import android.util.Log;
import java.lang.ref.WeakReference;

/** Observes only the PCM sinks of the wireless receiver whose ping just expired. */
public final class DanpungAaAudio {
    private DanpungAaAudio() {}

    // V039 and V040 PcmPlayThread::run starts AudioTrack then waits 200 ms
    // before checking quit. A queued STOP joins that thread before the Java
    // stop callback. Deleting the player meanwhile attempts a second join.
    private static final long PCM_START_NS = 200000000L;
    private static final Object LOCK = new Object();
    private static volatile WeakReference<Object[]> ending;
    private static final int[] playback = new int[2];
    private static final long[] reader = new long[2];

    private static void clear() {
        ending = null;
        reader[0] = reader[1] = 0;
        LOCK.notifyAll();
    }

    /** Mode 2 is the stock wireless transport. A new start invalidates the
     * previous observation for that exact receiver, including reused arrays. */
    public static void pingExpired(Object[] sinks, int mode) {
        if (mode != 2 || sinks == null || sinks.length != 2) return;
        synchronized (LOCK) {
            if (ending != null && ending.get() == sinks) return;
            clear();
            ending = new WeakReference<Object[]>(sinks);
        }
    }

    public static void starting(Object[] sinks) {
        synchronized (LOCK) {
            if (ending != null && ending.get() == sinks) clear();
        }
    }

    private static int index(Object sink) {
        Object[] sinks = ending == null ? null : ending.get();
        if (sinks == null || sink == null) return -1;
        return sinks[0] == sink ? 0 : sinks[1] == sink ? 1 : -1;
    }

    public static void playbackStarted(Object sink, int id) {
        if (ending == null || id < 0) return;
        synchronized (LOCK) {
            int i = index(sink);
            if (i < 0) return;
            playback[i] = id;
            reader[i] = Thread.currentThread().getId();
        }
    }

    public static void playbackStopped(Object sink, int id) {
        if (ending == null) return;
        synchronized (LOCK) {
            int i = index(sink);
            if (i < 0 || playback[i] != id || reader[i] == 0) return;
            reader[i] = 0;
            LOCK.notifyAll();
        }
    }

    private static boolean pending(long current) {
        return (reader[0] != 0 && reader[0] != current)
                || (reader[1] != 0 && reader[1] != current);
    }

    /** Called by GalReceiver.stop before its synchronized doStop. Do not hold
     * the receiver monitor while awaiting a matching native stop callback.
     * No delay on normal shutdown, USB, AAC or the reader's own teardown.
     * A missing STOP never prevents the stock teardown from running. */
    public static void beforeStop(Object[] sinks) {
        long start;
        int result = 1;
        synchronized (LOCK) {
            WeakReference<Object[]> session = ending;
            if (session == null || sinks == null || session.get() != sinks) return;
            long current = Thread.currentThread().getId();
            if (!pending(current)) {
                clear();
                return;
            }
            start = System.nanoTime();
            while (session == ending && pending(current)) {
                long left = PCM_START_NS - (System.nanoTime() - start);
                if (left <= 0) {
                    result = 2;
                    break;
                }
                try {
                    LOCK.wait((left + 999999L) / 1000000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    result = 3;
                    break;
                }
            }
            if (session == ending) clear();
            else result = 4;
        }
        report("aapcm", result, (System.nanoTime() - start) / 1000000L);
    }

    /** The original isCalling() must run, even when the phone releases focus. */
    public static void callChecked(int request, long since) {
        long elapsed = SystemClock.elapsedRealtime() - since;
        if (elapsed >= 100) report("aafocus", request, elapsed);
    }

    /** Time the second OEM query as a whole. Its Bluetooth and modem checks
     * may short circuit, so neither one can be blamed from this duration. */
    public static void priorityChecked(int request, long since) {
        long elapsed = SystemClock.elapsedRealtime() - since;
        if (elapsed >= 100) report("aapriority", request, elapsed);
    }

    private static void report(String name, int code, long ms) {
        try {
            // Existing connection log accepts only structured numeric fields.
            Log.i("DanpungExistingAp", name + " v=1 ev=" + (code >= 1 && code <= 4 ? code : 0)
                    + " ms=" + Math.min(99999L, Math.max(0L, ms)));
        } catch (Throwable ignored) {
            // Logging is not part of the stock callback contract.
        }
    }
}
