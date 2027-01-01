// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesCodec;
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
            return owns(now) && DanpungMainOwner.explicitArrival()
                    && token.equals(SystemProperties.get(DanpungMainOwner.ARRIVAL, ""));
        } catch (Throwable ignored) { return false; }
    }

    static synchronized void receive(Intent msg, Object target) {
        if (target == null || msg == null || !ACTION.equals(msg.getAction()) || msg.getIntExtra("v", 0) != 3) return;
        DanpungStockArrival next = new DanpungStockArrival(msg, target);
        long now = DanpungGuide.now();
        if (!next.acceptStock(now, stockAt, next.icon)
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
        return active != null && active.valid(now) && active.holding(now);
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
            int plan = plan(now, type);
            if (plan <= 0) return plan == 0;
            if ((plan & MAIN) != 0) {
                Method api = DanpungStandard.localClearTarget(cluster);
                if (!canWrite(type)) return false;
                if (type == 0) DanpungStandard.clearLocally(api, cluster);
                else if (type == 3) DanpungStandard.writeTurn(api, cluster, 3, 0, 0f, 0f, 0, 0, -1);
                else DanpungStandard.writeTurn(api, cluster, type, 65535, 0f, distance(), 0, 0, 0);
            }
            // DiPO already cleared its turn list. Restore the icon only on
            // transitions, and thereafter update just the HUD distance.
            if ((plan & LIST) != 0) {
                byte[] frame = DLanesCodec.arrivalFrame(type);
                if (canWrite(type)) writeArrivalList(cluster,frame);
            }
            boolean hud = canWrite(type) && hudDistance(cluster, raw());
            trace(now, type, hud ? 1 : 0, role);
            return true;
        } catch (Throwable unavailable) { return false; }
    }

    public void run() {
        synchronized (DanpungStockArrival.class) {
            if (active != this) return;
            long now = DanpungGuide.now();
            if (!owns(now)) { cancel(); return; }
            boolean projecting;
            try { projecting = DanpungStandard.projection(); }
            catch (Throwable unknown) { cancel(); return; }
            int action = poll(now, true, projecting, valid(now));
            if (action < 0 || action == ABANDON) { cancel(); return; }
            if (action == SAMPLE) {
                int frame = advance(now);
                // Reserve cleanup before the Binder call. A failed post never paints.
                if (frame > 0 && DanpungTrapBar.postNavi(this, frame & 255)) {
                    boolean done = (frame & FINAL) != 0;
                    if (write(done ? 3 : icon) && painted(done)) return;
                }
            } else if (action > 0 && DanpungTrapBar.postNavi(this, action)) return;
            if (projecting) { cancel(); return; }
            write(0);
            cancel();
        }
        // Avoid nesting the cache lock under the arrival monitor.
        DanpungStockCluster.restoreAfterArrival();
    }
}
