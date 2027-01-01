// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import kr.danpung.dnative.DLanesBridge;

/** The navigation Application publishes complete observations, even when
 * recording is off. The first in this ignition cycle survives writer restarts. */
final class DanpungMapTheme {
    private static final String MAP_KEY = "sys.danpung.maptheme";
    private static final String FIRST_KEY = "sys.danpung.mtfirst";
    private static final String AA_KEY = "sys.danpung.mtaa";
    private static final String CP_KEY = "sys.danpung.mtcp";
    private static final String GEN = "sys.danpung.accgen";
    private static final String READY = "kr.danpung.action.MAP_THEME_READY";
    private static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";
    private static BroadcastReceiver registered;

    static int generation() {
        try {
            String stop = SystemProperties.get("sys.danpung.accstop","");
            int[] raw = DLanesBridge.property(SystemProperties.get(GEN,""),0);
            return raw == null ? -1 : DLanesBridge.guidance(146,raw,stop.length(),stop.isEmpty() ? 0 : stop.charAt(0));
        } catch (Throwable unavailable) { return -1; }
    }

    static void event(int kind, int side, int gen, int seq, int mode, long age, int rc) {
        try {
            int[] row = new int[128];
            row[0] = side; row[1] = gen; row[2] = seq; row[3] = mode; row[4] = rc;
            String line = DLanesBridge.line(67, row, age, kind);
            if (line != null) Log.i("DanpungTheme", line);
        } catch (Throwable ignored) { }
    }

    private static boolean publish(int gen,String value) {
        try {
            if (gen < 0 || value == null || generation() != gen) return false;
            SystemProperties.set(MAP_KEY,value);
            return value.equals(SystemProperties.get(MAP_KEY,"")) && generation() == gen;
        } catch (Throwable denied) { return false; }
    }

    private static boolean rememberFirst(int gen, String row) {
        try {
            if (generation() != gen) return false;
            String known = SystemProperties.get(FIRST_KEY,"");
            int keep = DLanesBridge.guidance(219, DLanesBridge.property(known,0), SystemClock.elapsedRealtime(), gen);
            if (keep != 0) return keep == 1;
            if (generation() != gen) return false;
            SystemProperties.set(FIRST_KEY,row);
            return row.equals(SystemProperties.get(FIRST_KEY,"")) && generation() == gen;
        } catch (Throwable denied) { return false; }
    }

    /** Runs before the stock boot receiver or service, even without a map window. */
    static synchronized void attachNaviTheme(Context app,Handler handler) {
        if (registered != null || app == null || handler == null) return;
        int gen = generation();
        Publisher receiver = new Publisher();
        try {
            app.registerReceiver(receiver,new IntentFilter(DanpungProjectionNight.MAP),PERMISSION,handler);
            registered = receiver;
        } catch (Throwable denied) { /* never retry with a weaker permission */ }
        if (registered != null) try {
            app.registerReceiver(receiver,new IntentFilter(READY),PERMISSION,handler);
        } catch (Throwable unavailable) { /* direct observation still works */ }
        // A restarted navigation process must first establish its own observation.
        int[] hello = new int[128];
        hello[2] = gen;
        boolean ok = publish(gen, DLanesBridge.line(147,hello,0,registered == null ? 0 : 1));
        if (!ok && registered != null) receiver.relay(app,gen,-1,0,-1,-1,0,false);
        event(4,0,Math.max(0,gen),0,-1,-1,registered == null ? 6 : ok ? 0 : 7);
    }

    static int value(Intent intent) {
        if (intent == null || !DanpungProjectionNight.MAP.equals(intent.getAction())) return -1;
        boolean night = intent.getBooleanExtra(DanpungProjectionNight.STATUS,false);
        if (night != intent.getBooleanExtra(DanpungProjectionNight.STATUS,true)) return -1;
        return night ? 1 : 0;
    }

    // Only NAVIGATION receives the OEM changes and owns pending intents.
    private static final class Publisher extends BroadcastReceiver {
        private final int[] observation = new int[128];
        private Intent pending, firstPending;

        Publisher() {}

        // A late PhoneProjection receiver can recover the first observation
        // without ever replaying that historical value over the latest map mode.
        private void relay(Context app,int gen,int mode,long ms,int dim,int light,int ui,boolean firstOnly) {
            if (gen < 0 || gen != generation()) return;
            try {
                Intent value = new Intent("kr.danpung.action.MAP_THEME");
                value.setPackage("com.daudio.app.phoneprojection");
                value.addFlags(0x40000000); // FLAG_RECEIVER_REGISTERED_ONLY
                value.putExtra("gen",gen).putExtra("reg",1).putExtra("seq",observation[1]).putExtra("mode",mode);
                value.putExtra("hi",(int)(ms >>> 32)).putExtra("lo",(int)ms);
                value.putExtra("dim",dim).putExtra("illum",light).putExtra("ui",ui);
                if (firstOnly) {
                    firstPending = value.putExtra("firstOnly",1);
                } else {
                    pending = value;
                    if (observation[7] != 0) firstPending = value;
                }
                app.sendBroadcast(value);
            } catch (Throwable unavailable) { /* keep the live AA and CP subscriptions */ }
        }

        @Override public void onReceive(Context context,Intent intent) {
            try {
                synchronized (DanpungMapTheme.class) { if (registered != this) return; }
                if (intent != null && READY.equals(intent.getAction())) {
                    if (firstPending != null && firstPending != pending
                            && firstPending.getIntExtra("gen",-2) == generation())
                        context.sendBroadcast(firstPending.putExtra("firstOnly",1));
                    if (pending != null && pending.getIntExtra("gen",-2) == generation())
                        context.sendBroadcast(pending);
                    return;
                }
                int mode = value(intent), gen = generation();
                if (mode < 0 || gen < 0 || !DanpungProjectionNight.enabled()) return;
                long now = SystemClock.elapsedRealtime();
                Object video = DanpungProjectionNight.liveVideo();
                int dim = DanpungProjectionNight.dim(video);
                int light = DanpungProjectionNight.illumination(video,dim);
                int ui = DanpungProjectionNight.uiMode();
                if (generation() != gen || now <= 0) return;
                observation[2] = gen; observation[3] = mode;
                observation[4] = dim; observation[5] = light; observation[6] = ui;
                String row = DLanesBridge.line(147,observation,now,2);
                if (row == null) return;
                if (observation[7] != 0) firstPending = null;
                boolean firstOk = observation[7] == 0 || rememberFirst(gen,row);
                boolean ok = publish(gen,row);
                if (ok) pending = null;
                if (!ok || !firstOk) relay(context,gen,mode,now,dim,light,ui,ok);
                event(5,0,gen,observation[1],mode,0,ok ? 0 : 7);
            } catch (Throwable ignored) { /* do not disrupt navigation or the cluster handler */ }
        }
    }

    /** One attempt per projection scope. Never replay the initial snapshot
     * over a later direct notification or after an input transition. */
    static void fetch(int[] p, int side, String key) {
        p[32] = generation();
        p[35] = -2;
        if (p[32] < 0 || !key.equals(DanpungProjectionNight.scope(side))) return;
        p[35] = -1;
        try {
            String raw = SystemProperties.get(MAP_KEY,"");
            if (raw.length() > p.length - 37) return;
            p[33] = raw.equals(SystemProperties.get(FIRST_KEY,"")) ? 1 : 0;
            for (int i = 0; i < raw.length(); i++) p[37 + i] = raw.charAt(i);
            p[34] = generation();
            p[35] = raw.length();
        } catch (Throwable unavailable) { }
    }

    static void record(int[] receipt, int side, int out, long now) {
        if (receipt[0] != generation()) return;
        int[] record = new int[128];
        record[1] = receipt[1]; record[2] = receipt[0]; record[3] = out; record[4] = receipt[4];
        String value = DLanesBridge.line(147,record,now,3);
        if (value == null) return;
        boolean ok = false;
        try {
            String property = side == 1 ? AA_KEY : CP_KEY;
            SystemProperties.set(property,value);
            ok = value.equals(SystemProperties.get(property,""));
        } catch (Throwable denied) { }
        long age = ((long)receipt[3] << 32) | (receipt[2] & 0xffffffffL);
        event(6,side,receipt[0],receipt[1],out,age,ok ? receipt[4] : 7);
    }
}
