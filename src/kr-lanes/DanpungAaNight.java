// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.Handler;
import android.os.Looper;
import java.lang.ref.WeakReference;

/** Live AA refresh on UI changes, return from Settings, and developer test boundaries. */
public final class DanpungAaNight implements Runnable {
    private static final Object LOCK = new Object();
    private static DanpungAaNight active;
    private final WeakReference<Object> receiver;
    private final WeakReference<Object> source;
    private int mode;
    private int selection;
    private int lastRaw;
    private int lastReplay = -1;
    private String cycle;
    private boolean automatic, replaying;
    private long revision;
    private Handler handler;

    private DanpungAaNight(Object owner, Object sensor, int ui) {
        receiver = new WeakReference<Object>(owner);
        source = new WeakReference<Object>(sensor);
        mode = ui;
    }

    /** Called at video preparation, before the stock initial night sample is queued. */
    public static void start(Object owner, Object sensor) {
        synchronized (LOCK) {
            if (active != null) active.cancel();
            active = null;
            try {
                if (owner != null && sensor != null && DanpungProjectionNight.enabled())
                    active = new DanpungAaNight(owner, sensor, DanpungProjectionNight.uiMode());
            } catch (Throwable unavailable) { /* keep the stock sensor path */ }
            DanpungProjectionNight.resetAa(active);
        }
    }

    /** Only the one synchronous, already resolved replay may skip the policy callback. */
    public static boolean sample(Object sensor, boolean raw) {
        synchronized (LOCK) {
            if (active == null || active.source.get() != sensor) return false;
            if (active.replaying) {
                active.replaying = false;
                return true;
            }
            active.cycle = currentCycle();
            active.automatic = active.cycle != null;
            active.lastRaw = raw ? 1 : 0;
            // The stock callback is resolved by forAa after this hook returns.
            // Its input alone cannot prove which value reached the phone.
            active.lastReplay = -1;
            active.selection = DanpungProjectionNight.aaSelection();
            if (active.automatic) active.arm(active.selection);
            else active.cancel();
            active.revision++;
            return false;
        }
    }

    private static String currentCycle() {
        try { return DanpungProjectionNight.scope(1); }
        catch (Throwable unavailable) { return null; }
    }

    // Under LOCK. A fresh live sensor report can establish a new ACC generation.
    private boolean sameCycle() {
        if (cycle != null && cycle.equals(currentCycle())) return true;
        automatic = false;
        revision++;
        cancel();
        return false;
    }

    /** Any override transaction suspends refresh until another automatic report. */
    public static void suspend(Object sensor) {
        synchronized (LOCK) {
            if (active == null || active.source.get() != sensor) return;
            active.automatic = false;
            active.revision++;
            active.cancel();
        }
    }

    public static void stop(Object sensor) {
        synchronized (LOCK) {
            if (active != null && active.source.get() == sensor) {
                active.cancel();
                active = null;
                DanpungProjectionNight.resetAa(null);
            }
        }
    }

    // LOCK is held for every change to the single pending main-loop callback.
    private void cancel() {
        if (handler != null) {
            try { handler.removeCallbacks(this); } catch (Throwable unavailable) { }
            handler = null;
        }
    }

    private void arm(int choice) {
        if (choice < 2) { cancel(); return; }
        try {
            long age = DanpungProjectionNight.testAge();
            long period = DanpungProjectionNight.TEST_INTERVAL_MS;
            // If the phase changed while we were sampling, resolve the new phase promptly.
            long delay = age < 0 || ((age / period) & 1) != (choice & 1) ? 1 : period - age % period;
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            else handler.removeCallbacks(this);
            if (!handler.postDelayed(this, delay)) cancel();
        } catch (Throwable unavailable) { cancel(); }
    }

    @Override public void run() {
        refresh(0, true, this);
    }

    public static void changed(int uiMode) {
        int mode = uiMode & 0x30;
        if (mode != 0x10 && mode != 0x20) return;
        refresh(mode, false, null);
    }

    /** The user may return to AA after changing the shared setting without any UI mode event. */
    public static void resumed() {
        refresh(0, true, null);
    }

    private static void refresh(int mode, boolean resume, DanpungAaNight trigger) {
        try {
            DanpungAaNight session;
            Object owner, sensor;
            long revision;
            int selection, restoreRaw;
            synchronized (LOCK) {
                session = active;
                if (session == null || (trigger != null && trigger != session)) return;
                // A map render also invokes run() in automatic mode, without
                // starting a timer. Manual choices ignore those callbacks.
                if (trigger != null && trigger.handler == null && session.selection >= 0) return;
                int prior = session.mode;
                if (!resume) {
                    if (prior == mode) return;
                    session.mode = mode;
                }
                if (!session.automatic || !session.sameCycle() || (!resume && prior == 0)) return;
                owner = session.receiver.get();
                sensor = session.source.get();
                if (owner == null || sensor == null || !DanpungProjectionNight.enabled()) {
                    session.cancel();
                    active = null;
                    return;
                }
                selection = DanpungProjectionNight.aaSelection();
                session.arm(selection);
                // In automatic mode VideoSetup can change while AA is hidden,
                // even if neither the UI theme nor the user's choice changed.
                if (session.selection == selection && selection >= 0) return;
                // Never leave a synthetic test phase latched after the test is disabled.
                restoreRaw = session.selection >= 2 ? session.lastRaw : -1;
                revision = ++session.revision;
            }
            // Read current OEM state without holding either the receiver or the session lock.
            int raw = DanpungProjectionNight.vehicleNight();
            if (raw < 0 && selection < 0) raw = restoreRaw;
            int out = DanpungProjectionNight.replayAa(raw, selection);
            if (out != 0 && out != 1) return;
            if (!resume && selection < 0 && DanpungProjectionNight.uiMode() != mode) return;
            java.lang.reflect.Method report = sensor.getClass().getMethod("reportNightModeData", Boolean.TYPE);
            // doStop holds this same receiver monitor before nativePrepareShutdown.
            // Only the original public reporting method applies overrides and calls JNI.
            synchronized (owner) {
                synchronized (LOCK) {
                    if (active != session || session.revision != revision || !session.automatic
                            || !session.sameCycle()) return;
                    if (DanpungProjectionNight.aaSelection() != selection) {
                        if (selection >= 2) session.arm(selection);
                        return;
                    }
                    if (resume && selection < 0 && session.selection == selection && session.lastReplay == out) {
                        if (raw >= 0) session.lastRaw = raw;
                        return;
                    }
                    // LOCK is reentrant and remains held until the call returns. A concurrent
                    // stock sample cannot consume the exemption or take a second binder read here.
                    session.replaying = true;
                    try {
                        report.invoke(sensor, Boolean.valueOf(out == 1));
                        session.selection = selection;
                        session.lastReplay = out;
                        if (raw >= 0) session.lastRaw = raw;
                    }
                    finally { session.replaying = false; }
                }
            }
        } catch (Throwable unavailable) { /* a failed refresh cannot block normal configuration handling */ }
    }
}
