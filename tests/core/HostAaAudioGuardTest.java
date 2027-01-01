// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemClock;
import android.util.Log;

/** Replay the order of callbacks, including the GalReader/teardown split. */
public final class HostAaAudioGuardTest {
    private static final Object[] PCM = {new Object(), new Object()};
    private static final Object[] OTHER = {new Object(), new Object()};

    private static void check(boolean value) {
        if (!value) throw new AssertionError(Log.LINES.toString());
    }

    private static Thread stop(final Object[] sinks) {
        Thread t = new Thread(new Runnable() {
            public void run() { DanpungAaAudio.beforeStop(sinks); }
        });
        t.start();
        return t;
    }

    private static void join(Thread t) throws Exception {
        t.join(2000);
        check(!t.isAlive());
    }

    private static void waiting(Thread t) throws Exception {
        long start = System.nanoTime();
        while (t.getState() != Thread.State.TIMED_WAITING && t.isAlive()
                && System.nanoTime() - start < 1000000000L) Thread.yield();
        check(t.getState() == Thread.State.TIMED_WAITING);
    }

    private static void event(int expected) {
        check(Log.LINES.size() == 1);
        check(Log.LINES.get(0).contains("aapcm v=1 ev=" + expected + " ms="));
        Log.LINES.clear();
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        // No observer in the normal, already joined, wired and AAC cases.
        DanpungAaAudio.playbackStarted(PCM[1], 24);
        join(stop(PCM));
        DanpungAaAudio.pingExpired(PCM, 1);
        DanpungAaAudio.playbackStarted(PCM[1], 24);
        join(stop(PCM));
        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(OTHER[0], 24);
        join(stop(PCM));
        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(PCM[1], 24);
        DanpungAaAudio.playbackStopped(PCM[1], 24);
        join(stop(PCM));
        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(PCM[1], 24);
        DanpungAaAudio.beforeStop(PCM); // no self-join
        check(Log.LINES.isEmpty());

        // Wireless ping -> new guidance playback -> concurrent receiver stop.
        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(PCM[1], 25);
        DanpungAaAudio.pingExpired(PCM, 2); // duplicate must retain the observation
        join(stop(OTHER));
        Thread stopping = stop(PCM);
        waiting(stopping);
        DanpungAaAudio.playbackStopped(PCM[1], 24);
        DanpungAaAudio.playbackStopped(OTHER[1], 25);
        DanpungAaAudio.playbackStopped(PCM[0], 25);
        check(stopping.isAlive());
        DanpungAaAudio.playbackStopped(PCM[1], 25);
        join(stopping);
        event(1);

        // Both PCM streams share a single bound, and a stale stop cannot
        // release the newer playback on the same sink.
        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(PCM[0], 1);
        DanpungAaAudio.playbackStarted(PCM[1], 2);
        DanpungAaAudio.playbackStarted(PCM[1], 3);
        DanpungAaAudio.playbackStopped(PCM[0], 1);
        DanpungAaAudio.playbackStopped(PCM[1], 2);
        stopping = stop(PCM);
        waiting(stopping);
        DanpungAaAudio.playbackStopped(PCM[1], 3);
        join(stopping);
        event(1);

        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(PCM[1], 25);
        stopping = stop(PCM);
        waiting(stopping);
        DanpungAaAudio.starting(PCM);
        join(stopping);
        event(4);
        DanpungAaAudio.playbackStarted(PCM[1], 26);
        join(stop(PCM));
        check(Log.LINES.isEmpty());

        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(PCM[1], 25);
        stopping = stop(PCM);
        waiting(stopping);
        stopping.interrupt();
        join(stopping);
        event(3);

        DanpungAaAudio.pingExpired(PCM, 2);
        DanpungAaAudio.playbackStarted(PCM[1], 25);
        join(stop(PCM)); // peer never sent STOP
        event(2);
        join(stop(PCM));
        check(Log.LINES.isEmpty());

        SystemClock.T = 4200;
        DanpungAaAudio.callChecked(4, 4101);
        check(Log.LINES.isEmpty());
        DanpungAaAudio.callChecked(4, 40);
        check(Log.LINES.size() == 1 && Log.LINES.get(0).endsWith("aafocus v=1 ev=4 ms=4160"));
        DanpungAaAudio.priorityChecked(3, 4101);
        check(Log.LINES.size() == 1);
        DanpungAaAudio.priorityChecked(3, 4100);
        check(Log.LINES.size() == 2 && Log.LINES.get(1).endsWith("aapriority v=1 ev=3 ms=100"));
        DanpungAaAudio.callChecked(9, -0x100000000L);
        check(Log.LINES.size() == 3 && Log.LINES.get(2).endsWith("aafocus v=1 ev=0 ms=99999"));
        System.out.println("AA PCM guard and call query timing passed");
    }
}
