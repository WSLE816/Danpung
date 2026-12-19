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

/** The navigation Application publishes complete observations, even when
 * recording is off. The first in this ignition cycle survives writer restarts. */
final class DanpungMapTheme extends BroadcastReceiver {
    private static final String MAP_KEY = "sys.danpung.maptheme";
    private static final String FIRST_KEY = "sys.danpung.mtfirst";
    private static final String AA_KEY = "sys.danpung.mtaa";
    private static final String CP_KEY = "sys.danpung.mtcp";
    private static final String GEN = "sys.danpung.accgen";
    private static final String READY = "kr.danpung.action.MAP_THEME_READY";
    private static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";
    private static DanpungMapTheme registered;
    private int cycle = -1, count;
    private Intent pending, firstPending;

    private static int integer(String s) {
        int n = Integer.parseInt(s);
        if (!Integer.toString(n).equals(s)) throw new NumberFormatException();
        return n;
    }

    static int generation() {
        try {
            String stop = SystemProperties.get("sys.danpung.accstop","");
            if (!stop.isEmpty() && !"0".equals(stop)) return -1;
            String s = SystemProperties.get(GEN,"");
            return s.isEmpty() ? 0 : integer(s);
        } catch (Throwable unavailable) { return -1; }
    }

    private static void event(String ev,int side,int gen,int seq,int mode,long age,int rc) {
        try {
            Log.i("DanpungTheme","maptheme v=1 ev=" + ev + " side=" + side + " gen=" + gen
                    + " seq=" + seq + " mode=" + mode + " age=" + age + " rc=" + rc);
        } catch (Throwable ignored) { }
    }

    private static boolean publish(int gen,String value) {
        try {
            if (gen < 0 || generation() != gen) return false;
            SystemProperties.set(MAP_KEY,value);
            return value.equals(SystemProperties.get(MAP_KEY,"")) && generation() == gen;
        } catch (Throwable denied) { return false; }
    }

    private static boolean rememberFirst(int gen, String row) {
        try {
            if (generation() != gen) return false;
            if (SystemProperties.get(FIRST_KEY,"").startsWith("v1;" + gen + ";1;1;")) return true;
            SystemProperties.set(FIRST_KEY,row);
            return row.equals(SystemProperties.get(FIRST_KEY,"")) && generation() == gen;
        } catch (Throwable denied) { return false; }
    }

    /** Runs before the stock boot receiver or service, even without a map window. */
    static synchronized void attach(Context app,Handler handler) {
        if (registered != null || app == null || handler == null) return;
        int gen = generation();
        DanpungMapTheme receiver = new DanpungMapTheme();
        try {
            app.registerReceiver(receiver,new IntentFilter(DanpungProjectionNight.MAP),PERMISSION,handler);
            registered = receiver;
        } catch (Throwable denied) { /* never retry with a weaker permission */ }
        if (registered != null) try {
            app.registerReceiver(receiver,new IntentFilter(READY),PERMISSION,handler);
        } catch (Throwable unavailable) { /* direct observation still works */ }
        // A restarted navigation process must first establish its own observation.
        boolean ok = publish(gen,"v1;" + gen + ";" + (registered == null ? 0 : 1) + ";0;-1;0;-1;-1;0");
        if (!ok && registered != null) receiver.relay(app,gen,-1,0,-1,-1,0,false);
        event("register",0,Math.max(0,gen),0,-1,-1,registered == null ? 6 : ok ? 0 : 7);
    }

    // A late PhoneProjection receiver can recover the first observation
    // without ever replaying that historical value over the latest map mode.
    private void relay(Context app,int gen,int mode,long ms,int dim,int light,int ui,boolean firstOnly) {
        if (gen < 0 || gen != generation()) return;
        try {
            Intent value = new Intent("kr.danpung.action.MAP_THEME");
            value.setPackage("com.daudio.app.phoneprojection");
            value.addFlags(0x40000000); // FLAG_RECEIVER_REGISTERED_ONLY
            value.putExtra("gen",gen).putExtra("reg",1).putExtra("seq",count).putExtra("mode",mode);
            value.putExtra("hi",(int)(ms >>> 32)).putExtra("lo",(int)ms);
            value.putExtra("dim",dim).putExtra("illum",light).putExtra("ui",ui);
            if (firstOnly) {
                firstPending = value.putExtra("firstOnly",1);
            } else {
                pending = value;
                if (count == 1) firstPending = value;
            }
            app.sendBroadcast(value);
        } catch (Throwable unavailable) { /* keep the live AA and CP subscriptions */ }
    }

    static int value(Intent intent) {
        if (intent == null || !DanpungProjectionNight.MAP.equals(intent.getAction())) return -1;
        boolean night = intent.getBooleanExtra(DanpungProjectionNight.STATUS,false);
        if (night != intent.getBooleanExtra(DanpungProjectionNight.STATUS,true)) return -1;
        return night ? 1 : 0;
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
            if (cycle != gen) { cycle = gen; count = 0; firstPending = null; }
            // Reserve zero for the initial state. The porter treats 0x7f...... literals as resources.
            if (++count <= 0) count = 1;
            String row = "v1;" + gen + ";1;" + count + ";" + mode + ";" + now
                    + ";" + dim + ";" + light + ";" + ui;
            boolean firstOk = count != 1 || rememberFirst(gen,row);
            boolean ok = publish(gen,row);
            if (ok) pending = null;
            if (!ok || !firstOk) relay(context,gen,mode,now,dim,light,ui,ok);
            event("receive",0,gen,count,mode,0,ok ? 0 : 7);
        } catch (Throwable ignored) { /* do not disrupt navigation or the cluster handler */ }
    }

    /** One attempt per projection scope. Never replay the initial snapshot
     * over a later direct notification or after an input transition. */
    static final class Initial {
        int seq, mode = -1, rc = 2;
        long age = -1;
        final int gen;

        Initial(int side,String key,long now,int dim,int illum,int ui,int why) {
            gen = generation();
            if (gen < 0 || !key.equals(DanpungProjectionNight.scope(side))) { rc = 6; return; }
            if (why >= 3 || dim == 1 || dim == 2) { rc = 4; return; }
            if (dim != 0 && dim != 3) { rc = 6; return; }
            try {
                String raw = SystemProperties.get(MAP_KEY,"");
                if (raw.isEmpty()) return;
                rc = 5;
                if (raw.length() > 91) return;
                String[] f = raw.split(";",-1);
                if (f.length != 9 || !"v1".equals(f[0])) return;
                if (integer(f[1]) != gen) { rc = 3; return; }
                if (!"1".equals(f[2])) { rc = 6; return; }
                if ("0".equals(f[3]) && "-1".equals(f[4]) && "0".equals(f[5])) { rc = 2; return; }
                int n = integer(f[3]), m = integer(f[4]);
                long time = Long.parseLong(f[5]);
                if (n < 1 || m < 0 || m > 1 || !Long.toString(time).equals(f[5])
                        || time <= 0 || time > now) return;
                int d = integer(f[6]), l = integer(f[7]), u = integer(f[8]);
                if (d < -1 || d > 3 || l < -1 || l > 1 || (u != 0 && u != 16 && u != 32)) return;
                seq = n;
                age = now - time;
                if ((d >= 0 && d != dim) || (l >= 0 && illum != l) || (u != 0 && ui != u)
                        || gen != generation()) { rc = 3; return; }
                // A process restart can also produce sequence one. Require
                // identity with the ignition's first observation. Leave the
                // palette unset, so the next live map event always takes over.
                if (n == 1 && m == 1 && (why == 1 || why == 2)
                        && raw.equals(SystemProperties.get(FIRST_KEY,""))) {
                    rc = why == 1 ? 8 : 9;
                    return;
                }
                mode = m;
                rc = 0;
            } catch (Throwable malformed) { rc = 5; }
        }

        void record(int side,int out,long now) {
            if (gen < 0 || gen != generation()) return;
            String value = "v1;" + gen + ";" + seq + ";" + out + ";" + now + ";" + rc;
            boolean ok = false;
            try {
                if (side == 1) SystemProperties.set(AA_KEY,value);
                else SystemProperties.set(CP_KEY,value);
                ok = value.equals(SystemProperties.get(side == 1 ? AA_KEY : CP_KEY,""));
            } catch (Throwable denied) { }
            event("initial",side,gen,seq,out,age,ok ? rc : 7);
        }
    }
}
