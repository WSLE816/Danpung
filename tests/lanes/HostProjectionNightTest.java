// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

public final class HostProjectionNightTest {
    static int checks;
    static void check(boolean ok) {
        ++checks;
        if (!ok) throw new AssertionError("projection night check " + checks);
    }
    static int why(int raw, int dim, int illum, int ui, int theme, int clock, int sensor) {
        return DanpungProjectionNight.reason(raw, dim, illum, ui, theme, clock, 1, sensor);
    }
    static int auto(DanpungProjectionNight state, long now, String key, int raw, int illum) {
        return state.accept(state.begin(),now,key,raw,0,illum,why(raw,0,illum,16,3,1,-1));
    }
    static void tunnel() {
        DanpungProjectionNight aa = DanpungProjectionNight.AA, cp = DanpungProjectionNight.CP;
        for (DanpungProjectionNight state : new DanpungProjectionNight[] {aa, cp}) {
            // The scheduled UI stays white. A stale start and its repeats may
            // be corrected, but a confirmed day followed by darkness must pass.
            check(auto(state,100,"drive",1,0)==2);
            check(auto(state,200,"drive",1,0)==2);
            check(auto(state,300,"drive",0,0)==0);
            check(auto(state,310,"drive",1,0)==2);
            check(auto(state,400,"drive",0,1)==0);
            check(auto(state,480,"drive",1,0)==0);
            check(auto(state,490,"drive",1,0)==0);
            check(state.accept(state.begin(),500,"drive",1,0,0,1)==0);
            check(state.accept(state.begin(),520,"drive",1,0,0,3)==3);
            check(state.accept(state.begin(),580,"drive",1,0,0,4)==4);
            check(auto(state,700,"drive",0,1)==0);
            check(auto(state,60000,"drive",1,0)==0);
            check(auto(state,60010,"new",1,0)==2);
            check(state.accept(state.begin(),60020,"new",0,0,1,3)==3);
            check(auto(state,60030,"new",1,0)==2);
            check(auto(state,60040,"new",0,1)==0);
            check(auto(state,1,"new",1,0)==2);
            // A late pre-transition read cannot re-arm a newer session.
            long stale = state.begin();
            check(auto(state,10,"next",1,0)==2);
            state.accept(stale,9,"next",0,0,1,0);
            check(auto(state,11,"next",1,0)==2);
        }
        check(auto(aa,20,"cycle",0,1)==0);
        check(auto(cp,21,"cycle",1,0)==2);
        check(auto(aa,7200020,"cycle",1,0)==0);
        long prior = aa.begin();
        DanpungProjectionNight.resetAa();
        aa.accept(prior,7200021,"cycle",0,0,1,0);
        check(auto(aa,7200022,"cycle",1,0)==2);
        check(auto(cp,50,"cycle",0,1)==0);
        check(auto(cp,60051,"cycle",1,0)==2);
        String session = "sys.danpung.cpsess", gen = "sys.danpung.accgen";
        SystemProperties.set(gen,"1");
        SystemProperties.set(session,"v1;123;1;0;300");
        String first = DanpungProjectionNight.scope(2);
        SystemProperties.set(session,"v1;123;2;2;350");
        check(first.equals(DanpungProjectionNight.scope(2)));
        SystemProperties.set(session,"v1;124;1;0;301");
        check(!first.equals(DanpungProjectionNight.scope(2)));
        String second = DanpungProjectionNight.scope(2);
        SystemProperties.set(gen,"2");
        check(!second.equals(DanpungProjectionNight.scope(2)));
        SystemProperties.set("sys.danpung.accstop","1");
        check(DanpungProjectionNight.scope(1)==null && DanpungProjectionNight.scope(2)==null);
        SystemProperties.set("sys.danpung.accstop","0");
        SystemProperties.set(session,"");
        SystemProperties.set(gen,"");
    }
    private boolean night;
    private int reports;
    public void reportNightModeData(boolean raw) {
        night = DanpungAaNight.sample(this, raw) ? raw : DanpungProjectionNight.forAa(raw);
        reports++;
    }
    static void alternatingTest(String choice, String test) {
        // Neither the VideoSetup nor the cluster service is available in this host process.
        HostProjectionNightTest sensor = new HostProjectionNightTest();
        SystemProperties.set(choice, "dark");
        SystemProperties.set(test, "");
        DanpungAaNight.start(sensor, sensor);
        sensor.reportNightModeData(false);
        check(sensor.night && Handler.Q.isEmpty());
        SystemProperties.set(test, Long.toString(SystemClock.T));
        DanpungAaNight.resumed();
        check(!sensor.night && Handler.Q.size() == 1 && sensor.reports == 2);
        check(Log.LINES.get(Log.LINES.size()-1).endsWith("raw=-1 out=0 why=4"));
        SystemClock.T += 10000L;
        Handler.runAll();
        check(sensor.night && Handler.Q.size() == 1 && sensor.reports == 3);
        check(Log.LINES.get(Log.LINES.size()-1).endsWith("raw=-1 out=1 why=4"));
        SystemProperties.set(test, "");
        SystemClock.T += 10000L;
        Handler.runAll();
        check(sensor.night && Handler.Q.isEmpty() && sensor.reports == 4);
        check(Log.LINES.get(Log.LINES.size()-1).endsWith("raw=-1 out=1 why=3"));
        SystemProperties.set(test, Long.toString(SystemClock.T));
        SystemProperties.set(choice, "auto");
        DanpungAaNight.resumed();
        SystemClock.T += 10000L;
        Handler.runAll();
        check(sensor.night && sensor.reports == 6);
        SystemProperties.set(test, "");
        DanpungAaNight.resumed();
        check(!sensor.night && sensor.reports == 7 && Handler.Q.isEmpty());
        check(Log.LINES.get(Log.LINES.size()-1).endsWith("raw=0 out=0 why=0"));
        DanpungAaNight.stop(sensor);
    }
    static void hudRamps(boolean ax1) {
        int[][] cases = {{173,7,2,30,161}, {174,7,1,330,162}, {81,8,2,30,164}, {82,8,1,330,165}};
        for (int[] c : cases) {
            int mapped = DanpungTurn.hudIcon(c[0], c[1], c[2], c[3]);
            check(mapped == (ax1 ? c[4] : c[0]));
            check(DanpungTurn.hudIcon(mapped, c[1], c[2], c[3]) == mapped);
            check(DanpungTurn.hudIcon(c[0], 9, c[2], c[3]) == c[0]);
            check(DanpungTurn.hudIcon(c[0], c[1], 0, c[3]) == c[0]);
            check(DanpungTurn.hudIcon(c[0], c[1], 3 - c[2], c[3]) == c[0]);
            check(DanpungTurn.hudIcon(c[0], c[1], c[2], 0) == c[0]);
        }
        // A fork can follow a ramp with the same road name and main icon.
        check(DanpungTurn.hudIcon(173, 9, 2, 0) == 173);
        check(DanpungTurn.hudIcon(174, 9, 1, 0) == 174);
        check(DanpungTurn.hudIcon(65, 14, 2, 0) == 65);
    }
    static void vehicles() {
        String product = "ro.build.product", target = "ro.mobis.targetdir", onebin = "ro.mobis.onebindir";
        String choice = "persist.danpung.cp.appearance", test = "sys.danpung.lighttest";
        String[][] cars = {{"NEEV","ECOHMC","neev_kr"}, {"CEEV","ECOHMCSE","ceev_kr"},
                {"AX1","HYUNDAI","ax1_kr"}, {"NX4","HYUNDAI","nx4_kr"}, {"CVEV","ECOKMC","cvev_kr"}};
        for (String[] car : cars) for (String build : new String[]{"V039.001.260902","V040.001.261103"}) {
            boolean ev6 = "CVEV".equals(car[0]);
            boolean ok = ev6 ? build.startsWith("V040") : !("CEEV".equals(car[0]) && build.startsWith("V040"));
            for (String head : new String[]{car[0], car[1]}) for (String variant : new String[]{"0000","S5W_M"}) {
                SystemProperties.set(product, head+".KOR."+variant+"."+build);
                SystemProperties.set(target, "");
                SystemProperties.set(onebin, "");
                check(DanpungProjectionNight.enabled() == (ok && !ev6 && head.equals(car[0])));
                hudRamps("AX1".equals(head));
                SystemProperties.set(target, "/system/onebin/"+car[2]+"/");
                check(DanpungProjectionNight.enabled()==ok);
                hudRamps("AX1".equals(car[0]));
                SystemProperties.set(onebin, car[2]);
                check(DanpungProjectionNight.enabled()==ok);
                SystemProperties.set(choice, "light");
                check(DanpungProjectionNight.forAa(true)!=ok);
                SystemProperties.set(choice, "dark");
                check(DanpungProjectionNight.forAa(false)==ok);
                SystemProperties.set(test, Long.toString(SystemClock.T));
                check(DanpungProjectionNight.testNight()==(ok?0:-1));
                SystemClock.T+=10000L;
                check(DanpungProjectionNight.testNight()==(ok?1:-1));
                SystemProperties.set(test, "");
                SystemProperties.set(target, "");
                check(DanpungProjectionNight.enabled()==ok);
                hudRamps("AX1".equals(car[0]));
                for (String[] other : cars) if (!other[2].equals(car[2])) {
                    SystemProperties.set(target, other[2]);
                    check(!DanpungProjectionNight.enabled());
                    hudRamps(false);
                }
                for (String bad : new String[]{"unknown_kr","/system/onebin/","/system/onebin/"+car[2]+"//",
                        car[2]+" ","garbage/"+car[2]}) {
                    SystemProperties.set(target, bad);
                    check(!DanpungProjectionNight.enabled());
                }
            }
        }
        SystemProperties.set(target, "neev_kr");
        SystemProperties.set(onebin, "");
        for (String bad : new String[]{"NEEV.KOR.0000.V040.001.261104","NEEV.KOR.0000.V041.001.261103",
                "NEEV.USA.0000.V040.001.261103","NEEV.KOR.OTHER.V039.001.260902","HYUNDAI.KOR.0000.V039.001.260902"}) {
            SystemProperties.set(product,bad);
            check(!DanpungProjectionNight.enabled());
        }
        SystemProperties.set(product, "");
        SystemProperties.set(target, "");
        SystemProperties.set(choice, "");
    }
    public static void main(String[] args) {
        long initial = SystemClock.T;
        vehicles();
        SystemClock.T = initial;
        check(!DanpungProjectionNight.enabled());
        SystemProperties.set("ro.build.product","NEEV.KOR.0000.V040.001.261103");
        check(DanpungProjectionNight.enabled());
        SystemProperties.set("ro.mobis.targetdir","/system/onebin/ax1_kr");
        check(!DanpungProjectionNight.enabled());
        SystemProperties.set("ro.mobis.targetdir","/system/onebin/neev_kr");
        SystemProperties.set("ro.build.product","ECOHMC.KOR.S5W_M.V040.001.261103");
        check(DanpungProjectionNight.enabled());
        check(DanpungProjectionNight.vehicleNight()==-1);
        check(DanpungProjectionNight.forAa(true) && !DanpungProjectionNight.forAa(false));
        check(DanpungProjectionNight.forCp(-1)==-1 && DanpungProjectionNight.forCp(1)==1);
        String choice = "persist.danpung.cp.appearance";
        SystemProperties.set(choice, "light");
        check(!DanpungProjectionNight.forAa(true) && !DanpungProjectionNight.forAa(false));
        check(DanpungProjectionNight.forCp(1)==1);
        SystemProperties.set(choice, "dark");
        check(DanpungProjectionNight.forAa(true) && DanpungProjectionNight.forAa(false));
        check(DanpungProjectionNight.forCp(0)==0);
        for (String other : new String[]{"", "auto", "LIGHT", "unknown"}) {
            SystemProperties.set(choice, other);
            check(DanpungProjectionNight.forAa(true) && !DanpungProjectionNight.forAa(false));
        }
        String test = "sys.danpung.lighttest";
        for (String bad : new String[]{"", "0", "-1", "+1", " 1", "123457", "9223372036854775808", "foo"}) {
            SystemProperties.set(test, bad);
            check(DanpungProjectionNight.testNight()==-1);
        }
        SystemProperties.set(test, "123456");
        SystemProperties.set(choice, "dark");
        SystemProperties.set("sys.danpung.accstop","1");
        check(DanpungProjectionNight.testNight()==-1);
        SystemProperties.set("sys.danpung.accstop","0");
        check(DanpungProjectionNight.testNight()==0 && !DanpungProjectionNight.forAa(true));
        SystemClock.T += 9999L;
        check(DanpungProjectionNight.testNight()==0);
        SystemClock.T++;
        SystemProperties.set(choice, "light");
        check(DanpungProjectionNight.testNight()==1 && DanpungProjectionNight.forAa(false));
        SystemClock.T += 10000L;
        check(DanpungProjectionNight.testNight()==0);
        SystemClock.T += 50001L;
        check(DanpungProjectionNight.testNight()==1);
        alternatingTest(choice, test);
        SystemProperties.set(test, Long.toString(SystemClock.T));
        SystemProperties.set("ro.build.product","NEEV.KOR.0000.V041.001.261103");
        check(!DanpungProjectionNight.enabled());
        check(DanpungProjectionNight.testNight()==-1);
        SystemProperties.set(choice, "dark");
        check(!DanpungProjectionNight.forAa(false));
        SystemProperties.set(choice, "light");
        check(DanpungProjectionNight.forAa(true));
        // An unavailable theme, unspecified uiMode and the OEM's real night value are not daylight.
        for (int u : new int[]{-1,0,32,48}) check(why(1,0,0,u,3,1,600)==0);
        for (int d : new int[]{-1,1,2,3}) check(why(1,d,0,16,3,1,600)==0);
        for (int raw : new int[]{-1,0}) check(why(raw,0,0,16,3,1,600)==0);
        for (int illum : new int[]{-1,1}) check(why(1,0,illum,16,3,1,600)==0);
        for (int fixed : new int[]{-1,0,1}) check(why(1,0,0,16,fixed,1,-1)==0);
        for (int sensor : new int[]{0,5,45,261,295,65535}) check(why(1,0,0,16,3,1,sensor)==0);
        check(why(1,0,0,16,3,1,296)==1);
        check(why(1,0,0,16,0,1,400)==1);
        check(why(1,0,0,16,1,1,400)==0);
        check(why(1,0,0,16,2,1,-1)==2);
        check(why(1,0,0,16,3,1,-1)==2);
        check(why(1,0,0,16,3,0,-1)==0);
        check(why(1,0,0,16,3,-1,-1)==0);
        check(DanpungProjectionNight.reason(1,0,0,16,0,1,0,400)==0);
        tunnel();
        System.out.println("projection day/night " + checks + " checks");
    }
}
