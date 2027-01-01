// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.lang.reflect.Field;
import java.util.Arrays;
import android.content.BroadcastReceiver;
import android.os.Handler;

/** Host-only OEM recorder. The product always looks up the real method. */
public final class StockPlayback {
    static java.util.List<Object[]> replay;

    public static void sendClusterData(int type, int[] ints, double[] doubles, String[] strings, byte[] bytes) {
        replay.add(new Object[]{Integer.valueOf(type),ints,strings,bytes});
    }
    public void updateRemainDis(int a, int b, int c, int d) {
        replay.add(new Object[]{"updateRemainDis",new int[]{a,b,c,d},null,null});
    }
    private static Field field(String name) throws Exception {
        Field f=DanpungStockCluster.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
    private static final int[] watch;
    private static final Object[] frames;
    private static final Field[] refs = new Field[4];
    private static final Field scheduled,attached;
    static final BroadcastReceiver receiver;
    static {
        try {
            watch=(int[])field("watch").get(null);
            frames=(Object[])field("cache").get(null);
            receiver=(BroadcastReceiver)field("TASK").get(null);
            refs[0]=field("dataClass"); refs[1]=field("parserClass");
            refs[2]=field("msgCluster"); refs[3]=field("flight");
            scheduled=field("scheduled");
            attached=field("attached");
        } catch(Exception e) { throw new AssertionError(e); }
    }
    static void reset() {
        try {
            replay=null;
            while (Handler.Q.remove(receiver)) {}
            for(Field f:refs) f.set(null,null);
            Arrays.fill(frames,null);
            Arrays.fill(watch,0);
            scheduled.setBoolean(null,false);
            attached.setBoolean(null,false);
        } catch(Exception e) { throw new AssertionError(e); }
    }
    static boolean watching() { return watch[0]!=0; }
    static long restoreAt() { return ((long)watch[2]<<32)|(watch[1]&0xffffffffL); }
}
