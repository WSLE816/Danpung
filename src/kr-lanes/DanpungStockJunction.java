// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemClock;
import kr.danpung.dnative.DLanesBridge;

/** 순정 Navi의 메시지 진입점. CP 회전 해석기는 DiPO에서만 필요하다. */
public final class DanpungStockJunction {
    private static final int EV_STOCK_BLOCK=7, EV_STOCK_CLEAR=8;
    private static final int[] LINE=new int[5];

    private DanpungStockJunction() { }

    /**
     * Stock message/a.b(I[I[D[String) entry. False suppresses this stock PE14
     * picture (the hook returns). Only type 0x17e4 with a picture while stock's projection gate is on; everything else,
     * and any doubt, is stock (true).
     */
    public static boolean keep(Object cluster, int type, int[] values) {
        int n=values==null?0:values.length;
        int a=n>0?values[0]:-1, b=n>1?values[1]:-1;
        int plan=DLanesBridge.guidance(178,new int[]{type,n,a,b},0,0);
        if (plan<=0) return true;
        DanpungStockCluster.msg(cluster,type,values);
        DanpungStandard.hudMsgStock(type,values);
        try {
            if (plan==2) {
                synchronized (LINE) { if (LINE[0]==0) return true; }
                if (DanpungStandard.projection()) stockNote(EV_STOCK_CLEAR,a,b);
            } else if (plan==3 && DanpungStandard.projection()) {
                stockNote(EV_STOCK_BLOCK,a,b);
                return false;
            }
            return true;
        } catch (Throwable t) {
            return true;
        }
    }

    private static void stockNote(int ev,int a,int b) {
        int reservation=0;
        boolean sent=false;
        try {
            if (!DanpungLog.on()) return;
            synchronized (LINE) {
                reservation=DLanesBridge.guidance(179,LINE,SystemClock.elapsedRealtime(),ev);
            }
            if (reservation>0) sent=DanpungJunctionLog.line("stocknavi",ev,a,b,-1,0,0,0,0,-1,-1,-1,0);
        } catch (Throwable ignored) {
        } finally {
            if (!sent && reservation>0) synchronized (LINE) {
                DLanesBridge.guidance(179,LINE,reservation,-1);
            }
        }
    }
}
