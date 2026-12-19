// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemClock;

/** 순정 Navi의 메시지 진입점. CP 회전 해석기는 DiPO에서만 필요하다. */
public final class DanpungStockJunction {
    private static final int MSG_CLU14 = 0x17e4;
    private static final int NONE = 65535;
    private static final int EV_STOCK_BLOCK = 7, EV_STOCK_CLEAR = 8;
    private static final int STOCK_LINES_PER_MIN = 6;
    private static final long STOCK_WINDOW_MS = 60000L;
    private static final Object LINE = new Object();
    private static boolean stockBlocked;
    private static long stockWindowStart = Long.MIN_VALUE;
    private static int stockWindowCount;

    private DanpungStockJunction() { }

    /**
     * Stock message/a.b(I[I[D[String) entry. False suppresses this stock PE14
     * picture (the hook returns). Only type 0x17e4 with a picture while stock's projection gate is on; everything else,
     * and any doubt, is stock (true).
     */
    public static boolean keep(Object cluster, int type, int[] values) {
        // 0x17e9 has an independent OEM output. Observe only after it returns.
        if (type == 0x17e9) return true;
        // Preserve the order of the two former hooks, including for frames suppressed below.
        DanpungStockCluster.msg(cluster, type, values);
        DanpungStandard.hudMsgStock(type, values);
        try {
            if (type != MSG_CLU14 || values == null || values.length < 3) return true;
            int a = values[0], b = values[1];
            if (a == NONE || (a == 0 && b == NONE)) {
                stockClearNote(a, b);
                return true;
            }
            boolean projecting;
            try {
                projecting = DanpungStandard.projection();
            } catch (Throwable t) {
                return true;
            }
            if (!projecting) return true;
            stockNote(EV_STOCK_BLOCK, a, b);
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /** ev 8 only for the first stock clear after a blocked picture, and only while the gate is on. */
    private static void stockClearNote(int a, int b) {
        try {
            if (!DanpungLog.on()) return;
            synchronized (LINE) {
                if (!stockBlocked) return;
            }
            if (!DanpungStandard.projection()) return;
            synchronized (LINE) {
                stockBlocked = false;
            }
            stockNote(EV_STOCK_CLEAR, a, b);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static void stockNote(int ev, int a, int b) {
        try {
            if (!DanpungLog.on()) return;
            long now = SystemClock.elapsedRealtime();
            synchronized (LINE) {
                if (ev == EV_STOCK_BLOCK) stockBlocked = true;
                if (stockWindowStart == Long.MIN_VALUE || now - stockWindowStart >= STOCK_WINDOW_MS || now < stockWindowStart) {
                    stockWindowStart = now;
                    stockWindowCount = 0;
                }
                if (stockWindowCount >= STOCK_LINES_PER_MIN) return;
            }
            if (DanpungJunctionLog.line("stocknavi", ev, a, b, -1, 0, 0, 0, 0, -1, -1, -1, 0)) {
                synchronized (LINE) {
                    stockWindowCount++;
                }
            }
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }
}
