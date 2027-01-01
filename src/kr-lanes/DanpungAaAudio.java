// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemClock;
import android.util.Log;
import java.lang.ref.WeakReference;
import kr.danpung.dnative.DAaBridge;

/** Observes only the PCM sinks of the wireless receiver whose ping just expired. */
public final class DanpungAaAudio {
    private DanpungAaAudio() {}

    private static final Object LOCK = new Object();
    private static volatile WeakReference<Object[]> ending;
    // {slot, playback id, two reader records}. Access only with LOCK held.
    private static final int[] state = new int[8];

    private static void clear() {
        ending = null;
        LOCK.notifyAll();
    }

    /** Mode 2 is the stock wireless transport. A new start invalidates the
     * previous observation for that exact receiver, including reused arrays. */
    public static void pingExpired(Object[] sinks, int mode) {
        if (sinks == null) return;
        synchronized (LOCK) {
            if (ending != null && ending.get() == sinks) return;
            if (DAaBridge.projection(194, state, null, mode, sinks.length) != 1) return;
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

    private static void playback(int op, Object sink, int id) {
        if (ending == null) return;
        synchronized (LOCK) {
            state[0] = index(sink);
            state[1] = id;
            if (DAaBridge.projection(op, state, null, Thread.currentThread().getId(), 0) == 1)
                LOCK.notifyAll();
        }
    }

    public static void playbackStarted(Object sink, int id) { playback(195, sink, id); }
    public static void playbackStopped(Object sink, int id) { playback(196, sink, id); }

    /** Called by GalReceiver.stop before its synchronized doStop. Do not hold
     * the receiver monitor while awaiting a matching native stop callback.
     * No delay on normal shutdown, USB, AAC or the reader's own teardown.
     * A missing STOP never prevents the stock teardown from running. */
    public static void beforeStop(Object[] sinks) {
        long start;
        int result = 0;
        synchronized (LOCK) {
            WeakReference<Object[]> session = ending;
            if (session == null || sinks == null || session.get() != sinks) return;
            long current = Thread.currentThread().getId();
            start = System.nanoTime();
            while (session == ending) {
                int wait = DAaBridge.projection(197, state, null, current, System.nanoTime() - start);
                if (wait <= 0) {
                    if (wait == -2) result = 2;
                    break;
                }
                try {
                    result = 1;
                    LOCK.wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    result = 3;
                    break;
                }
            }
            if (session == ending) clear();
            else result = 4;
        }
        if (result != 0) report(0, result, (System.nanoTime() - start) / 1000000L);
    }

    /** The original isCalling() must run, even when the phone releases focus. */
    public static void callChecked(int request, long since) {
        report(1, request, SystemClock.elapsedRealtime() - since);
    }

    /** Time the second OEM query as a whole. Its Bluetooth and modem checks
     * may short circuit, so neither one can be blamed from this duration. */
    public static void priorityChecked(int request, long since) {
        report(2, request, SystemClock.elapsedRealtime() - since);
    }

    private static void report(int kind, int code, long ms) {
        try {
            String row = DAaBridge.record(111, kind, code, (int)ms, (int)(ms >>> 32));
            if (row != null) Log.i("DanpungExistingAp", row);
        } catch (Throwable ignored) {
            // Logging is not part of the stock callback contract.
        }
    }
}
