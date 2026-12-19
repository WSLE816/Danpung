// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.Intent;
import android.os.SystemProperties;
import java.lang.reflect.Method;

/** Navi owns the short handover from an early AA or CarPlay route end to the idle compass. */
public final class DanpungStockArrival extends DanpungApproach implements Runnable {
    static final String ACTION = "kr.danpung.action.ARRIVAL";
    private static DanpungStockArrival active;
    private static String previous;
    private static long stockAt = -1;
    private final String token;
    private final int role, generation, icon;
    private int lastMain = -1;
    private final Object cluster;
    private DanpungStockArrival(Intent msg, Object target) {
        super("stocknavi", msg.getLongExtra("at", -1), msg.getIntExtra("meters", -1),
                msg.getIntExtra("display", -1), msg.getIntExtra("kmh", -1));
        role = msg.getIntExtra("role", 0);
        token = msg.getStringExtra("receipt");
        generation = msg.getIntExtra("gen", -1);
        icon = msg.getIntExtra("symbol", -1);
        cluster = target;
    }

    private boolean owns(long now) {
        return now >= requested && generation >= 0 && generation == DanpungMapTheme.generation()
                && token != null && DanpungMainOwner.arrivalOwner(role, token, now);
    }

    private boolean valid(long now) {
        try {
            return owns(now) && "1".equals(SystemProperties.get("persist.danpung.arrival", ""))
                    && token.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, ""));
        } catch (Throwable ignored) { return false; }
    }

    static synchronized void receive(Intent msg, Object target) {
        if (target == null || msg == null || !ACTION.equals(msg.getAction()) || msg.getIntExtra("v", 0) != 3) return;
        DanpungStockArrival next = new DanpungStockArrival(msg, target);
        long now = DanpungGuide.now();
        if (next.display < 0 || next.meters < next.display || next.meters > 60
                || next.icon < 112 || next.icon > 114 || next.initialSpeed < -1 || next.initialSpeed >= 511
                || next.requested < 0 || next.requested <= stockAt || now - next.requested > LATE_MS
                || !next.valid(now) || next.token.equals(previous)) return;
        cancel();
        previous = next.token;
        active = next;
        next.run();
    }

    static synchronized void cancel() {
        if (active != null) {
            DanpungTrapBar.cancelNavi(active);
            active = null;
        }
    }

    static synchronized boolean hold() {
        long now = DanpungGuide.now();
        return active != null && active.valid(now) && (active.shown < 0
                ? active.approaching(now) : now >= active.shown && now - active.shown < SHOW_MS);
    }

    public static synchronized boolean allow(int type) {
        if (type == 0 || type == DanpungStockCluster.NO_ROUTE_GUIDE) return !hold() && !DanpungMainOwner.aaFinishing();
        stockAt = DanpungGuide.now();
        cancel();
        return true;
    }

    private boolean canWrite(int type) throws Exception {
        if (active != this || DanpungStandard.projection()) return false;
        long now = DanpungGuide.now();
        return type == 0 ? owns(now) : valid(now);
    }

    private boolean write(int type) {
        try {
            long now = DanpungGuide.now();
            int raw = type == icon ? (painted ? nextDistance(now) : display) : 0;
            if (raw < 0) return true;
            int distance = mainDistance(raw);
            if (type != icon || distance != lastMain) {
                Method api = DanpungStandard.localClearTarget(cluster);
                if (!canWrite(type)) return false;
                if (type == 0) DanpungStandard.clearLocally(api, cluster);
                else if (type == 3) api.invoke(cluster, 3, 0, 0f, 0f, 0, 0, 0, 0, -1);
                else api.invoke(cluster, type, 65535, 0f, (float) distance, 0, 0, 0, 0, 0);
                lastMain = distance;
            }
            // DiPO already cleared its turn list. Restore the icon only on
            // transitions, and thereafter update just the HUD distance.
            if ((type != icon || !painted) && canWrite(type))
                DanpungResend.arrivalList(cluster, type);
            boolean hud = canWrite(type) && hudDistance(cluster, raw);
            if (DanpungLog.developer()) {
                DanpungLane.note("stocknavi", "arrival v=1 type=" + type + " step=" + display
                        + " target=" + meters + " elapsed=" + (now - requested)
                        + " travelled=" + (progress / 3600L) + " kmh=" + observedSpeed
                        + " initial=" + initialSpeed + " pause_ms=" + (paused < 0 ? 0L : now - paused)
                        + " role=" + role + " stop_ms=" + stoppedMs + " parked=" + (parked ? 1 : 0)
                        + " left=" + raw + " main=" + distance + " hud=" + (hud ? 1 : 0));
            }
            return true;
        } catch (Throwable unavailable) { return false; }
    }

    public void run() {
        synchronized (DanpungStockArrival.class) {
            if (active != this) return;
            long now = DanpungGuide.now();
            if (!owns(now) || now < last) { cancel(); return; }
            boolean projecting;
            try { projecting = DanpungStandard.projection(); }
            catch (Throwable unknown) { cancel(); return; }
            if (projecting) {
                if (!painted && valid(now) && now - requested < LATE_MS
                        && DanpungTrapBar.postNavi(this, 100L)) return;
                cancel();
                return;
            }
            if (valid(now)) {
                if (shown < 0 && approaching(now) && (painted || now - requested <= LATE_MS)) {
                    boolean done = advance(now);
                    // Reserve the next callback before painting anything. A lost
                    // handler must never leave an arrow without a cleanup path.
                    if ((done || approaching(now)) && DanpungTrapBar.postNavi(this, 100L)) {
                        if (done && write(3)) {
                            painted = true;
                            shown = DanpungGuide.now();
                            return;
                        } else if (!done && write(icon)) {
                            painted = true;
                            return;
                        }
                    }
                } else if (shown >= 0 && now >= shown && now - shown < SHOW_MS
                        && DanpungTrapBar.postNavi(this, Math.min(100L, SHOW_MS - (now - shown)))) return;
            }
            if (painted) write(0);
            cancel();
        }
        // Avoid nesting the cache lock under the arrival monitor.
        DanpungStockCluster.restoreAfterArrival();
    }
}
