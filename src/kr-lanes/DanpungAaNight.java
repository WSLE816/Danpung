// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.Handler;
import android.os.Looper;
import java.lang.ref.WeakReference;
import kr.danpung.dnative.DLanesBridge;

/** Live AA refresh on UI changes, return from Settings, and developer test boundaries. */
public final class DanpungAaNight implements Runnable {
    private static final Object LOCK = new Object();
    private static DanpungAaNight active;
    private final WeakReference<Object> receiver;
    private final WeakReference<Object> source;
    private final int[] policy = new int[9];
    private String cycle;
    private boolean replaying;
    private long revision;
    private Handler handler;

    private DanpungAaNight(Object owner, Object sensor, int ui) {
        receiver = new WeakReference<Object>(owner);
        source = new WeakReference<Object>(sensor);
        policy[0] = ui;
        policy[3] = -1;
    }

    private int event(int op, int a, int b, int c, int d) {
        policy[5]=a; policy[6]=b; policy[7]=c; policy[8]=d;
        return DLanesBridge.guidance(212,policy,op,0);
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
            int choice = DanpungProjectionNight.aaSelection();
            if (active.event(0,choice,raw?1:0,active.cycle!=null?1:0,0)==1) active.arm(choice);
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
    private int sameCycle() { return cycle!=null && cycle.equals(currentCycle()) ? 1 : 0; }

    private void retire() {
        event(1,0,0,0,0);
        revision++;
        cancel();
    }

    public static void suspend(Object sensor) {
        synchronized (LOCK) {
            if (active != null && active.source.get() == sensor) active.retire();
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
        try {
            int delay = DanpungProjectionNight.testDelay(choice);
            if (delay<1) delay=1; // Reconcile a test cancelled between selection and arming.
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            else handler.removeCallbacks(this);
            if (!handler.postDelayed(this, delay)) cancel();
        } catch (Throwable unavailable) { cancel(); }
    }

    @Override public void run() {
        refresh(0, true, this);
    }

    public static void changed(int uiMode) {
        refresh(uiMode, false, null);
    }

    /** The user may return to AA after changing the shared setting without any UI mode event. */
    public static void resumed() {
        refresh(0, true, null);
    }

    private boolean current(int step, int choice, int value, int info, boolean resume) {
        int facts = sameCycle() | (DanpungProjectionNight.aaSelection()==choice?2:0) | (resume?4:0);
        int plan = event(step, choice, value, info, facts);
        if (plan==2) retire();
        if (plan==3) arm(choice);
        return plan==1;
    }

    private static void refresh(int mode, boolean resume, DanpungAaNight trigger) {
        try {
            DanpungAaNight session;
            Object owner, sensor;
            long revision, order;
            int selection;
            synchronized (LOCK) {
                session = active;
                if (session == null || (trigger != null && trigger != session)) return;
                int flags = (resume?1:0) | (trigger!=null?2:0) | (session.handler!=null?4:0);
                int plan = session.event(2,mode,flags,session.sameCycle(),0);
                if (plan == 2) session.retire();
                if (plan != 1) return;
                mode = session.policy[0];
                owner = session.receiver.get();
                sensor = session.source.get();
                if (owner == null || sensor == null || !DanpungProjectionNight.enabled()) {
                    session.cancel();
                    active = null;
                    return;
                }
                selection = DanpungProjectionNight.aaSelection();
                plan = session.event(3,selection,0,0,0);
                if (plan < 0) return;
                if ((plan&2) != 0) session.arm(selection); else session.cancel();
                if ((plan&1) == 0) return;
                // Reserve before the Binder read. A newer automatic sample
                // or a new receiver must win even after the lock is released.
                order = DanpungProjectionNight.beginAa();
                if (order <= 0) return;
                revision = ++session.revision;
            }
            // Read current OEM state without holding either the receiver or the session lock.
            int raw = DanpungProjectionNight.vehicleNight();
            int actual = resume ? mode : DanpungProjectionNight.uiMode();
            synchronized (LOCK) {
                if (active != session || session.revision != revision ||
                        !session.current(6, selection, raw, actual, resume)) return;
                raw = session.policy[6];
            }
            int out = DanpungProjectionNight.replayAa(raw, selection, order);
            if (out != 0 && out != 1) return;
            if (!resume && selection < 0 && DanpungProjectionNight.uiMode() != mode) return;
            java.lang.reflect.Method report = sensor.getClass().getMethod("reportNightModeData", Boolean.TYPE);
            // doStop holds this same receiver monitor before nativePrepareShutdown.
            // Only the original public reporting method applies overrides and calls JNI.
            synchronized (owner) {
                synchronized (LOCK) {
                    if (active != session || session.revision != revision) return;
                    if (!session.current(4, selection, out, raw, resume)) return;
                    session.replaying = true;
                    try {
                        report.invoke(sensor, Boolean.valueOf(out == 1));
                        if (active == session && session.revision == revision)
                            session.event(5,selection,out,raw,0);
                    }
                    finally { session.replaying = false; }
                }
            }
        } catch (Throwable unavailable) { /* a failed refresh cannot block normal configuration handling */ }
    }
}
