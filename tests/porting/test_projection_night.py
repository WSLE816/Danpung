"""주야간 판정을 실제 CP·AA 진입점과 서비스 대역으로 재생한다."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import compile_java, ensure_wireless_host, jdk, lane_host_main
from toolchain.chain import dalvik_verify as dv


class ProjectionNightTest(unittest.TestCase):
    @staticmethod
    def _stubs():
        sources = {
            "android.os.IBinder": "public interface IBinder {}",
            "android.os.ServiceManager": """
public class ServiceManager implements IBinder {
    public static boolean online = true;
    public static int reads;
    public static String name;
    public static IBinder getService(String key) {
        name = key;
        reads++;
        return online ? new ServiceManager() : null;
    }
}""",
            "android.app.ActivityThread": """public class ActivityThread {
    public static android.content.Context currentApplication() { return new android.content.Context(); }
}""",
            "android.content.Context": """public class Context {
    public static final java.util.List<BroadcastReceiver> receivers = new java.util.ArrayList<>();
    public static final java.util.List<BroadcastReceiver> ready = new java.util.ArrayList<>();
    public static final java.util.List<Intent> relayed = new java.util.ArrayList<>();
    public static boolean denied;
    public static android.os.Handler mapHandler;
    public Intent registerReceiver(BroadcastReceiver r, IntentFilter f, String sender, android.os.Handler handler) {
        if (denied || !"android.permission.WRITE_SECURE_SETTINGS".equals(sender) || handler != mapHandler)
            throw new SecurityException();
        if ("com.mnsoft.navi.action.DAYNIGHT_CHANGED".equals(f.action)) receivers.add(r);
        else if ("kr.danpung.action.MAP_THEME_READY".equals(f.action) && handler != null) ready.add(r);
        else throw new SecurityException();
        return null;
    }
    public void sendBroadcast(Intent i) { relayed.add(i); }
    public android.content.res.Resources getResources() { return new android.content.res.Resources(); }
}""",
            "android.content.res.Resources": """public class Resources {
    public Configuration getConfiguration() { return new Configuration(); }
}""",
            "android.content.res.Configuration": """public class Configuration {
    public static int current = 0x13;
    public int uiMode = current;
}""",
        }
        for api, service, body in (
            ("setup.IVideoSetupService", "com.hkmc.micom.videosetup", """
    public static int dim, illuminations;
    public static boolean light, unavailable;
    public static Runnable onRead;
    public int getDim() {
        Runnable task = onRead;
        onRead = null;
        if (task != null) task.run();
        return dim;
    }
    public boolean getIlluminateStatus() {
        illuminations++;
        if (unavailable) throw new IllegalStateException("disconnected");
        return light;
    }
    public boolean isNewLightSensorOn() { return true; }"""),
            ("time.ITimePolicyService", "com.hkmc.micom.time", "public boolean isRealTimeSet() { return true; }"),
            ("theme.IThemeScheduleService", "com.hkmc.theme", "public static int theme = 3; public int getMode() { return theme; }"),
            ("cluster.IClusterService", "com.hkmc.micom.cluster", """
    public static int sensor = 400;
    public int getBrightnessSensorSingalValue() { return sensor; }"""),
        ):
            name = api.split(".")[-1]
            sources["com.hkmc." + api] = f"""public class {name} {{
    {body}
    public static class Stub {{
        public static {name} asInterface(android.os.IBinder binder) {{
            return "{service}".equals(android.os.ServiceManager.name) ? new {name}() : null;
        }}
    }}
}}"""
        return sources

    def test_service_read_and_owner(self):
        sources = ProjectionNightTest._stubs()
        sources["kr.danpung.cpc.NightProbe"] = """
import android.os.ServiceManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import com.hkmc.setup.IVideoSetupService;
import kr.danpung.DanpungAaNight;
import kr.danpung.DanpungProjectionNight;
public class NightProbe {
    static final String MAP = "com.mnsoft.navi.action.DAYNIGHT_CHANGED";
    boolean last;
    int reports;
    public void reportNightModeData(boolean raw) {
        last = DanpungAaNight.sample(this, raw) ? raw : DanpungProjectionNight.forAa(raw);
        reports++;
    }
    static void rendered(Intent i) {
        for (android.content.BroadcastReceiver r : Context.receivers) r.onReceive(null, i);
    }
    static void check(boolean value) { if (!value) throw new AssertionError(android.util.Log.LINES); }
    static int cp(String mode) { return CpAppearance.resolve(1, mode, "")[1]; }
    static void row(String suffix) {
        java.util.List<String> lines = android.util.Log.LINES;
        for (int i=lines.size()-1; i>=0; --i) {
            if (!lines.get(i).contains(": projlight v=1 ")) continue;
            check(lines.get(i).endsWith(suffix));
            return;
        }
        throw new AssertionError("missing projlight");
    }
    static void video(int dim, boolean light, int expected) {
        IVideoSetupService.dim = dim;
        IVideoSetupService.light = light;
        int opposite = 1 - expected;
        int before = IVideoSetupService.illuminations;
        check(CpAppearance.resolve(opposite, "auto", "")[1] == expected);
        check(CpAppearance.resolve(-1, "auto", "")[1] == expected);
        check(DanpungProjectionNight.forAa(opposite == 1) == (expected == 1));
        check(DanpungProjectionNight.vehicleNight() == expected);
        if (dim == 1 || dim == 2) check(before == IVideoSetupService.illuminations);
    }
    public static void main(String[] args) {
        android.os.SystemProperties.set("ro.build.product","NEEV.KOR.0000.V040.001.261103");
        check(cp("auto")==1);
        CpAppearance.sessionMode(2);
        check(cp("dark")==1 && cp("light")==0 && ServiceManager.reads==0);
        check(DanpungProjectionNight.vehicleNight()==1);
        Context.denied = true;
        check(!DanpungProjectionNight.forAa(true));
        check(Context.receivers.isEmpty());
        Context.denied = false;
        check(!DanpungProjectionNight.forAa(true));
        row("side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=400 raw=1 out=0 why=1");
        int calls = ServiceManager.reads;
        // AA and CP live in different processes. Only the CP callers share a cache.
        check(cp("auto")==0 && calls < ServiceManager.reads);
        row("side=2 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=400 raw=1 out=0 why=1");
        Configuration.current = 0x23;
        check(cp("auto")==1 && DanpungProjectionNight.forAa(true));
        Configuration.current = 3;
        check(cp("auto")==1);
        Configuration.current = 0x13;
        com.hkmc.cluster.IClusterService.sensor = 4;
        check(cp("auto")==1);
        com.hkmc.cluster.IClusterService.sensor = -1;
        android.os.SystemClock.T += 501;
        CpAppearance.sessionMode(1);
        check(cp("auto")==0);
        row("sensor=-1 raw=1 out=0 why=2");
        // r1 field case: OEM reports night despite a scheduled day UI and a valid clock.
        String key = "persist.danpung.cp.appearance";
        android.os.SystemProperties.set(key, "auto");
        check(!DanpungProjectionNight.forAa(true));
        row("side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=-1 raw=1 out=0 why=2");
        // With the new NEEV signal profile, bound S0 also corrects the r1 daylight case.
        check(CpAppearance.mapDiagCode("") == 6);
        CpAppearance.sessionMode(0, CpAppearance.mapDiagCode(""));
        check(cp("auto")==0 && cp("light")==0 && cp("dark")==1);
        row("side=2 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=-1 raw=1 out=0 why=2");
        CpAppearance.sessionMode(0, CpAppearance.mapDiagCode("d"));
        check(cp("auto")==1);
        CpAppearance.sessionMode(1);
        android.os.SystemProperties.set(key, "dark");
        check(DanpungProjectionNight.forAa(true));
        row("side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=-1 raw=1 out=1 why=3");
        check(DanpungProjectionNight.forAa(false));
        row("raw=0 out=1 why=3");
        // CP policy remains the responsibility of CpAppearance, not the AA property read.
        check(cp("auto")==0 && cp("light")==0 && cp("dark")==1);
        Configuration.current = 0x23;
        android.os.SystemProperties.set(key, "light");
        check(!DanpungProjectionNight.forAa(true));
        row("side=1 dim=0 illum=0 ui=32 theme=3 clock=1 new=1 sensor=-1 raw=1 out=0 why=3");
        android.os.SystemProperties.set(key, "auto");
        check(DanpungProjectionNight.forAa(true));
        row("raw=1 out=1 why=0");
        Configuration.current = 0x13;
        com.hkmc.setup.IVideoSetupService.dim = 2;
        check(DanpungProjectionNight.forAa(true) && cp("auto")==1);
        ServiceManager.online = false;
        check(DanpungProjectionNight.vehicleNight()==-1 && DanpungProjectionNight.forAa(true));
        check(cp("auto")==1 && !DanpungProjectionNight.forAa(false));
        String test = "sys.danpung.lighttest";
        android.os.SystemProperties.set(key, "dark");
        android.os.SystemProperties.set(test, Long.toString(android.os.SystemClock.T));
        check(DanpungProjectionNight.testNight()==0 && !DanpungProjectionNight.forAa(true));
        row("raw=1 out=0 why=4");
        android.os.SystemClock.T += 10000L;
        check(DanpungProjectionNight.testNight()==1 && DanpungProjectionNight.forAa(false));
        row("raw=0 out=1 why=4");
        android.os.SystemProperties.set(test, "");
        check(DanpungProjectionNight.testNight()==-1 && DanpungProjectionNight.forAa(false));
        row("raw=0 out=1 why=3");
        ServiceManager.online = true;
        android.os.SystemProperties.set(key, "auto");
        CpAppearance.sessionMode(2,6);
        // A real low sensor reading allows both tunnel edges without a map.
        Configuration.current = 0x13;
        com.hkmc.cluster.IClusterService.sensor = 10;
        android.os.SystemClock.T += 501;
        video(0,true,0);
        video(0,false,1);
        video(0,true,0);
        video(2,true,1);
        video(1,false,0);
        video(3,false,1);
        video(3,true,0);
        video(0,false,1);
        check(cp("light")==0);
        video(0,true,0);
        check(cp("dark")==1);
        IVideoSetupService.unavailable=true;
        check(DanpungProjectionNight.vehicleNight()==-1);
        check(CpAppearance.resolve(-1,"auto","")[1]==-1);
        check(CpAppearance.resolve(0,"auto","")[1]==0 && cp("auto")==1);
        check(DanpungProjectionNight.forAa(true) && !DanpungProjectionNight.forAa(false));
        IVideoSetupService.unavailable=false;
        IVideoSetupService.dim=9;
        check(DanpungProjectionNight.vehicleNight()==-1);
        check(CpAppearance.resolve(-1,"auto","")[1]==-1);
        IVideoSetupService.dim=0;
        IVideoSetupService.light=false;
        android.os.SystemProperties.set("sys.micom_ready","false");
        check(CpAppearance.resolve(0,"auto","")[1]==0);
        check(DanpungProjectionNight.vehicleNight()==-1);
        android.os.SystemProperties.set("sys.micom_ready","true");
        android.os.SystemProperties.set("sys.danpung.accgen","5");
        com.hkmc.cluster.IClusterService.sensor = -1;
        check(cp("auto")==0);
        video(0,true,0);
        check(Context.receivers.size()==2);
        NightProbe a = new NightProbe();
        DanpungAaNight.start(a,a);
        a.reportNightModeData(false);
        IVideoSetupService.light=false;
        a.reportNightModeData(true);
        check(!a.last && a.reports==2 && cp("auto")==0);
        android.os.SystemClock.T += 81280;
        check(!DanpungProjectionNight.forAa(true) && cp("auto")==0);
        Intent day = new Intent(MAP).putExtra("daynight_status",false);
        Intent night = new Intent(MAP).putExtra("daynight_status",true);
        rendered(new Intent("other").putExtra("daynight_status",true));
        rendered(new Intent(MAP).putExtra("daynight_status",1));
        check(a.reports==2 && cp("auto")==0);
        rendered(night);
        check(a.last && a.reports==3 && cp("auto")==1);
        row("raw=1 out=1 why=6");
        rendered(night);
        rendered(new Intent(MAP));
        rendered(new Intent(MAP).putExtra("daynight_status",0));
        check(a.reports==3 && cp("auto")==1);
        check(cp("light")==0);
        rendered(day);
        check(!a.last && a.reports==4 && cp("auto")==0);
        row("raw=1 out=0 why=5");
        check(cp("dark")==1 && android.os.Handler.Q.isEmpty());
        // A stale completed frame cannot pin the next UI or video state.
        Configuration.current = 0x23;
        DanpungAaNight.changed(Configuration.current);
        check(a.last && a.reports==5 && cp("auto")==1);
        rendered(day);
        check(!a.last && a.reports==6 && cp("auto")==0);
        IVideoSetupService.light=true;
        a.reportNightModeData(false);
        check(!a.last && cp("auto")==0);
        IVideoSetupService.light=false;
        a.reportNightModeData(true);
        check(a.last && cp("auto")==1);
        // The fixed dark Android UI of another car is not by itself a night map.
        com.hkmc.theme.IThemeScheduleService.theme=1;
        IVideoSetupService.light=true;
        a.reportNightModeData(false);
        check(!a.last && cp("auto")==0);
        DanpungAaNight.suspend(a);
        rendered(night);
        check(!a.last && a.reports==9 && cp("auto")==1);
        DanpungAaNight.stop(a);
        rendered(day);
        check(a.reports==9 && cp("auto")==0);
        DanpungAaNight.start(a,a);
        a.reportNightModeData(false);
        check(!a.last && a.reports==10 && Context.receivers.size()==2);
        android.os.SystemProperties.set(key,"light");
        DanpungAaNight.resumed();
        rendered(night);
        check(!a.last && a.reports==11);
        android.os.SystemProperties.set(key,"auto");
        DanpungAaNight.stop(a);
        android.os.SystemProperties.set("sys.danpung.accstop","1");
        check(CpAppearance.resolve(0,"auto","")[1]==0);
        check(!DanpungProjectionNight.forAa(false));
        android.os.SystemProperties.set("sys.danpung.accstop","0");
        android.os.SystemProperties.set("ro.build.product","UNKNOWN");
        check(CpAppearance.resolve(0,"auto","")[1]==0);
        check(!DanpungProjectionNight.forAa(false));
    }
}"""
        ProjectionNightTest._run(sources, "kr.danpung.cpc.NightProbe")

    def test_boot_map_snapshot(self):
        sources = self._stubs()
        sources["kr.danpung.MapBootProbe"] = """
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import com.hkmc.setup.IVideoSetupService;
public class MapBootProbe {
    static final String CACHE = "sys.danpung.maptheme";
    static final String FIRST = "sys.danpung.mtfirst";
    static final String AA = "sys.danpung.mtaa", CP = "sys.danpung.mtcp";
    static final String GEN = "sys.danpung.accgen", STOP = "sys.danpung.accstop";
    static final String MODE = "persist.danpung.cp.appearance";
    static final String MAP = "com.mnsoft.navi.action.DAYNIGHT_CHANGED";
    static final String STATUS = "daynight_status";
    static final Context nav = new Context();
    static final Handler thread = new Handler(null);
    static final Intent night = new Intent(MAP).putExtra(STATUS,true);
    static final Intent day = new Intent(MAP).putExtra(STATUS,false);

    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label + " " + SystemProperties.S + " " + Log.LINES);
    }
    static String get(String k) { return SystemProperties.get(k,""); }
    static void set(String k, String v) { SystemProperties.set(k,v); }
    static int count(String part) {
        int n=0;
        for (String row : Log.LINES) if (row.contains(part)) n++;
        return n;
    }
    static void attach() {
        Context.mapHandler=thread;
        DanpungMapTheme.attachNaviTheme(nav,thread);
        Context.mapHandler=null;
    }
    // Deliver only to the stock process before either projection process exists.
    static void observe(Intent i) { Context.receivers.get(0).onReceive(nav,i); }
    static void newAa() { DanpungProjectionNight.resetAa(null); }
    static boolean aa() { return DanpungProjectionNight.forAa(false); }
    static int cp() { return DanpungProjectionNight.forCp(0); }

    static void reconnect() {
        newAa();
        DanpungProjectionNight.newCpSession();
    }
    static void garage() {
        // NEEV V040. The first map night predates logging. AA and CP connect later.
        set(GEN,"12");
        IVideoSetupService.light=false;
        com.hkmc.cluster.IClusterService.sensor=-1;
        SystemClock.T+=100;
        long firstAt=SystemClock.T;
        observe(night);
        String first="v1;12;1;1;1;"+firstAt+";0;0;16";
        Log.LINES.clear();
        reconnect();
        SystemClock.T+=116563;
        check(cp()==0, "scheduled day prevails over first night on CP");
        SystemClock.T+=12543;
        check(!aa(), "scheduled day prevails over first night on AA");
        check(first.equals(get(FIRST)), "late collection preserves original observation");
        check(count("side=2 gen=12 seq=1 mode=0 age=116563 rc=9")==1
                && count("side=1 gen=12 seq=1 mode=0 age=129106 rc=9")==1,
                "source, age and reason for the garage decision");
        check(get(AA).endsWith(";9") && get(CP).endsWith(";9"), "persist initial decision reasons");
        SystemClock.T+=1000;
        check(!aa() && cp()==0, "no relatching on a routine read");
        com.hkmc.cluster.IClusterService.sensor=296;
        reconnect();
        check(!aa() && cp()==0 && get(AA).endsWith(";8") && get(CP).endsWith(";8"),
                "bright live sensor has its own decision code");
        com.hkmc.cluster.IClusterService.sensor=12;
        reconnect();
        check(aa() && cp()==1 && get(AA).endsWith(";0"), "positive evidence of darkness");
        com.hkmc.cluster.IClusterService.sensor=-1;
        android.content.res.Configuration.current=32;
        reconnect();
        check(aa() && cp()==1, "night UI");
        android.content.res.Configuration.current=16;
        set(MODE,"dark");
        reconnect();
        check(aa() && get(AA).endsWith(";4"), "fixed AA night");
        set(MODE,"auto");
        reconnect();
        check(!aa() && cp()==0, "day fallback restored");
        // Direct repeated night must override the withheld snapshot even if
        // Navigation has not stored its second observation yet.
        for (int j=1;j<3;j++) Context.receivers.get(j).onReceive(null,night);
        check(aa() && cp()==1, "fresh night takes precedence immediately");
        observe(night);
        reconnect();
        check(aa() && cp()==1 && get(AA).endsWith(";0"), "second night is authoritative");
        observe(day);
        check(first.equals(get(FIRST)) && !first.equals(get(CACHE)), "first remains independent of latest");
        // A new navigation process can restart its sequence at one in the same ACC.
        set(CACHE,"v1;12;1;1;1;"+SystemClock.T+";0;0;16");
        reconnect();
        check(aa() && cp()==1, "a restarted writer is not the ignition's first observation");
        set(GEN,"13");
        SystemClock.T+=1;
        observe(day);
        reconnect();
        check(!aa() && cp()==0 && get(FIRST).equals(get(CACHE))
                && get(FIRST).startsWith("v1;13;1;1;0;"), "new ignition replaces first");
    }

    static void partialFirst() {
        attach();
        set(GEN,"12");
        set(FIRST,"v1;12;1;1;");
        SystemClock.T+=100;
        observe(night);
        String first=get(CACHE);
        check(first.equals(get(FIRST)) && first.startsWith("v1;12;1;1;1;"), "repair truncated first");
        observe(day);
        check(first.equals(get(FIRST)) && !first.equals(get(CACHE)), "next value is not the first");
        set(GEN,"13");
        String prior="v1;13;1;1;0;1;0;1;16";
        set(FIRST,prior);
        SystemClock.T+=100;
        observe(night);
        check(prior.equals(get(FIRST)) && !prior.equals(get(CACHE)), "preserve prior writer on restart");
    }

    static void bootThenConnect() {
        // A navigation process restart in the same ignition cycle must reset the old writer.
        set(CACHE,"v1;0;1;9;1;100;0;1;16");
        attach();
        attach();
        check(Context.receivers.size()==1 && Context.ready.size()==1, "register once at boot");
        check(count("maptheme v=1 ev=register side=0 ")==1, "registration diagnostic");
        String empty=get(CACHE);
        check(empty.equals("v1;0;1;0;-1;0;-1;-1;0"), "no observation yet");
        observe(new Intent("wrong").putExtra(STATUS,true));
        observe(new Intent(MAP));
        observe(new Intent(MAP).putExtra(STATUS,1));
        check(get(CACHE).equals(empty), "ignore wrong action and missing or nonboolean status");

        observe(day);
        SystemClock.T+=100;
        observe(night);
        SystemClock.T+=100;
        observe(night);
        check(count("maptheme v=1 ev=receive side=0 ")==3, "count repeated broadcasts");
        ready();
        check(Context.relayed.isEmpty(), "direct storage needs no PP relay");
        check(get(CACHE).equals("v1;0;1;3;1;"+SystemClock.T+";0;1;16"), "last status and time");
        check(get(AA).isEmpty() && get(CP).isEmpty(), "no premature initial decision");
        SystemClock.T+=7200000L;
        set("sys.danpung.cpsess","v1;3;0");
        check(aa() && cp()==1, "early night used by both sides with unchanged inputs after two hours");
        String status="v1;0;3;1;"+SystemClock.T+";0";
        check(get(AA).equals(status) && get(CP).equals(status), "both initial snapshots");
        for (int side=1; side<=2; ++side) {
            String row="maptheme v=1 ev=initial side="+side+" gen=0 seq=3 mode=1 age=7200000 rc=0";
            check(count(row)==1, "side-specific initial source, sequence and elapsed time");
        }
        check(count(" raw=0 out=1 why=6")==2, "cached map night diagnostic");
        SystemClock.T+=1000;
        check(aa() && cp()==1 && get(AA).equals(status) && get(CP).equals(status),
                "routine sample does not rewrite initial state");
        check(count("maptheme v=1 ev=initial ")==2, "no repeated initial logging");
        check(Context.receivers.size()==3, "live subscriptions preserved");
        // Exercise delivery in a different order across processes.
        for (int j=1; j<3; j++) Context.receivers.get(j).onReceive(null,day);
        check(!aa() && cp()==0, "live day precedes writer and beats stored night");
        check(count(" raw=0 out=0 why=5")==2, "live map day diagnostic");
        observe(day);
        SystemClock.T+=500;
        newAa();
        set("sys.danpung.cpsess","v1;4;0");
        check(!aa() && cp()==0, "reconnect uses last day");
        String next="v1;0;4;0;"+SystemClock.T+";0";
        check(get(AA).equals(next) && get(CP).equals(next), "new initial decisions");
        garage();
    }
    static void boundaries() {
        set(GEN,"7");
        attach();
        observe(night);
        check(aa() && cp()==1, "cache for powered vehicle");
        String saved=get(CACHE);
        set(STOP,"1");
        observe(day);
        check(!aa() && cp()==0, "no seed during ACC off");
        set(GEN,"8");
        set(STOP,"0");
        set(CACHE,saved);
        check(!aa() && cp()==0, "ignore stale snapshot even if the clear was missed");
        observe(night);
        newAa();
        set("sys.danpung.cpsess","v1;5;0");
        check(aa() && cp()==1, "new generation gets its own map");
        IVideoSetupService.light=false;
        com.hkmc.cluster.IClusterService.sensor=400;
        newAa();
        set("sys.danpung.cpsess","v1;6;0");
        check(!aa() && cp()==0, "illumination changed while disconnected");
        IVideoSetupService.light=true;
        android.content.res.Configuration.current=32;
        newAa();
        check(!aa(), "UI changed while disconnected");
        android.content.res.Configuration.current=16;
        IVideoSetupService.dim=3;
        newAa();
        check(!aa(), "brightness mode changed while disconnected");
        IVideoSetupService.dim=0;
        set(MODE,"light");
        newAa();
        check(!aa(), "manual AA preference");
        set(MODE,"auto");
        IVideoSetupService.dim=1;
        observe(night);
        newAa();
        check(!aa() && cp()==0, "fixed vehicle setting");
    }
    static void invalid() {
        attach();
        for (String bad:new String[]{
                "", "v2;0;1;1;1;100;0;1;16", "v1;0;0;1;1;100;0;1;16",
                "v1;0;1;1;1;999999999;0;1;16", "v1;0;1;1;1;100;0;1;16;EXTRA",
                "v1;0;1;1;1;18446744073709551616;0;1;16", "v1;0;1;1;2;100;0;1;16",
                "v1;0;1;0;1;100;0;1;16", "v1;0;1;1;1;100;0;1;16 EXTRA"}) {
            set(CACHE,bad);
            newAa();
            check(!aa(), "invalid snapshot " + bad);
        }
        check(count("EXTRA")==0, "invalid property is never logged verbatim");
    }
    static void denied() {
        Context.denied=true;
        attach();
        check(Context.receivers.isEmpty() && Context.ready.isEmpty(), "no fallback to unprotected receiver");
        Context.denied=false;
        check(!aa() && cp()==0, "preserve default on registration failure");
        check(Context.receivers.size()==2, "projection subscriptions remain independent");
        for (BroadcastReceiver r:Context.receivers) r.onReceive(null,night);
        check(aa() && cp()==1, "live map survives registration failure");
    }
    static void ready() {
        Context.ready.get(0).onReceive(nav,new Intent("kr.danpung.action.MAP_THEME_READY"));
    }
    static void relay(int seq, int mode, long stamp) {
        check(Context.relayed.size()==1, "one PP relay");
        Intent i=Context.relayed.remove(0);
        check("kr.danpung.action.MAP_THEME".equals(i.action)
                && "com.daudio.app.phoneprojection".equals(i.pkg) && i.flags==0x40000000,
                "registered PhoneProjection receivers only");
        String[] names={"gen","reg","seq","mode","hi","lo","dim","illum","ui"};
        int[] values={0,1,seq,mode,(int)(stamp>>>32),(int)stamp,
                      seq==0?-1:0,seq==0?-1:1,seq==0?0:16};
        check(i.extras.size()==names.length, "only expected relay data");
        for (int n=0; n<names.length; n++)
            check(i.getIntExtra(names[n],Integer.MIN_VALUE)==values[n], "relay " + names[n]);
    }
    static void writesDenied() {
        SystemProperties.DENY.add(CACHE);
        SystemProperties.DENY.add(FIRST);
        SystemProperties.DENY.add(AA);
        SystemProperties.DENY.add(CP);
        attach();
        relay(0,-1,0L);
        SystemClock.T=0x1abcdef01L;
        observe(night);
        relay(1,1,SystemClock.T);
        long received=SystemClock.T;
        SystemClock.T+=5000;
        ready();
        relay(1,1,received);
        check(get(CACHE).isEmpty() && !aa() && cp()==0, "failed write cannot fabricate data");
        check(count("maptheme v=1 ev=receive side=0 gen=0 seq=1 mode=1 age=0 rc=7")==1,
                "write denial is distinguishable from no broadcast");
        for (BroadcastReceiver r:Context.receivers) r.onReceive(nav,night);
        check(aa() && cp()==1, "direct broadcast unaffected by denied diagnostics");
        relay(2,1,SystemClock.T);
        ready();
        check(Context.relayed.size()==2, "late PP registration recovers first and latest");
        Intent initial=Context.relayed.remove(0);
        check(initial.getIntExtra("firstOnly",0)==1 && initial.getIntExtra("seq",0)==1
                && initial.getIntExtra("lo",0)==(int)received
                && initial.getIntExtra("hi",0)==(int)(received>>>32), "first relay retains original time");
        relay(2,1,SystemClock.T);
        set(STOP,"1");
        ready();
        check(Context.relayed.isEmpty(), "do not relay with ACC off");
        set(GEN,"1");
        set(STOP,"0");
        ready();
        for (Intent row:Context.relayed)
            check(row.getIntExtra("gen",-1)==1 && row.getIntExtra("seq",-1)==0
                    && row.getIntExtra("mode",0)==-1, "never relay the last ignition's mode");
    }
    static void earlyBoot() {
        attach();
        android.os.ServiceManager.online=false;
        observe(night);
        check(get(CACHE).endsWith(";-1;-1;16"), "service not ready at broadcast time");
        android.os.ServiceManager.online=true;
        SystemClock.T+=1000;
        check(aa() && cp()==1, "pre-service map status survives service initialization");
        // Only an initial decision may seed from the property.
        IVideoSetupService.light=false;
        check(!aa() && cp()==0, "later illumination edge discards the initial snapshot");
        IVideoSetupService.light=true;
        check(!aa() && cp()==0, "prior cache cannot relatch in the same session");
    }
    static void cpSessions() {
        attach();
        observe(night);
        DanpungProjectionNight.newCpSession();
        check(cp()==1, "CP initial value with diagnostics off");
        String first=get(CP);
        SystemClock.T+=120000;
        observe(day);
        set("sys.danpung.cpsess","v1;19;0");
        check(cp()==1 && first.equals(get(CP)), "idle period and late diagnostics do not restart CP");
        DanpungProjectionNight.newCpSession();
        check(cp()==0 && !first.equals(get(CP)), "same diagnostic id, fresh CP connection");
        check(count("maptheme v=1 ev=initial side=2 ")==2, "exactly one initial per connection");
    }
    static void nestedRead() {
        attach();
        set(GEN,"12");
        reconnect();
        for (int i=1; i<=2; i++) {
            final boolean isAa = i==1;
            final int[] observed = {-1};
            IVideoSetupService.dim = 1;
            IVideoSetupService.onRead = new Runnable() {
                public void run() {
                    IVideoSetupService.dim = 2;
                    observed[0] = isAa ? (aa()?1:0) : cp();
                    IVideoSetupService.dim = 1;
                }
            };
            int resumed = isAa ? (aa()?1:0) : cp();
            check(observed[0]==1 && resumed==1, "older sensor read replaced newer night, side=" + i);
            check(isAa ? !aa() : cp()==0, "a fresh read can select day again");
        }
    }
    static void duringFirstRead() {
        attach();
        observe(night);
        // A fresh direct notification can arrive between receiver registration and the
        // first service read completing, before the navigation writer sees that broadcast.
        IVideoSetupService.onRead=new Runnable() {
            public void run() { Context.receivers.get(1).onReceive(null,day); }
        };
        check(!aa(), "live AA day takes precedence over an older snapshot");
        DanpungProjectionNight.newCpSession();
        IVideoSetupService.onRead=new Runnable() {
            public void run() { Context.receivers.get(2).onReceive(null,day); }
        };
        check(cp()==0, "live CP day takes precedence over an older snapshot");
        check(count(" raw=0 out=0 why=5")==2, "initial live decisions");
        check(get(AA).endsWith(";1") && get(CP).endsWith(";1"), "direct notice initial source");
        set(GEN,"6");
        IVideoSetupService.light=false;
        com.hkmc.cluster.IClusterService.sensor=-1;
        observe(night);
        reconnect();
        for (int j=1;j<3;j++) {
            final int side=j;
            IVideoSetupService.onRead=new Runnable() {
                public void run() { Context.receivers.get(side).onReceive(null,night); }
            };
            check(side==1 ? aa() : cp()==1, "direct night beats first-night deferral");
        }
        check(get(AA).endsWith(";1") && get(CP).endsWith(";1"), "direct night arrival recorded");
        String before=get(CACHE);
        IVideoSetupService.onRead=new Runnable() {
            public void run() { set(GEN,"7"); }
        };
        observe(night);
        check(get(CACHE).equals(before), "drop callback spanning an ignition boundary");
    }
    public static void main(String[] args) {
        set("ro.build.product","NEEV.KOR.0000.V040.001.261103");
        IVideoSetupService.light=true;
        if ("partial".equals(args[0])) partialFirst();
        else if ("boot".equals(args[0])) bootThenConnect();
        else if ("power".equals(args[0])) boundaries();
        else if ("invalid".equals(args[0])) invalid();
        else if ("denied".equals(args[0])) denied();
        else if ("writes".equals(args[0])) writesDenied();
        else if ("early".equals(args[0])) earlyBoot();
        else if ("cp".equals(args[0])) cpSessions();
        else if ("race".equals(args[0])) duringFirstRead();
        else if ("nested".equals(args[0])) nestedRead();
        else throw new AssertionError(args[0]);
    }
}"""
        self._run(sources, "kr.danpung.MapBootProbe",
                  ("partial", "boot", "power", "invalid", "denied", "writes", "early", "cp", "race", "nested"))

    @staticmethod
    def _run(sources, probe, scenarios=("",)):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            ensure_wireless_host()
            files = [ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java",
                     ROOT / "src/kr-lanes/DanpungProjectionNight.java",
                     ROOT / "src/kr-lanes/DanpungMapTheme.java",
                     ROOT / "src/kr-lanes/DanpungAaNight.java",
                     ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/CpAppearance.java"]
            files.extend(ROOT / "src/kr-lanes" / (name + ".java") for name in
                         ("DLanesBridge", "DAaBridge", "NativeFiles"))
            files.extend(ROOT / "tests/lanes" / (name + ".java") for name in
                         ("HostNativeRunner", "HostLaneLibrary", "RuntimeFixture"))
            files.extend(ROOT / "tests/lanes/stubs/android" / name for name in
                         ("os/SystemClock.java", "os/SystemProperties.java", "util/Log.java", "os/Handler.java",
                          "os/Looper.java", "content/BroadcastReceiver.java", "content/Intent.java", "content/IntentFilter.java"))
            for api, body in sources.items():
                package, name = api.rsplit(".", 1)
                path = folder / (name + ".java")
                path.write_text(f"package {package};\n{body}\n", encoding="utf-8", newline="\n")
                files.append(path)
            compile_java(files, folder / "classes")
            main = lane_host_main(probe, aa=False)
            for scenario in scenarios:
                subprocess.run([jdk("java"), "-Xcheck:jni", "-cp", folder / "classes", *main, scenario],
                               check=True, cwd=folder, timeout=15)

    @unittest.skipUnless(os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"), "실제 조립 체인 출력 필요")
    def test_dipo_keeps_night_lookup_and_direct_policy_refresh(self):
        out = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        for relative in ("usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex", "neev040-port/dex/HKMC_DiPO.dex"):
            with self.subTest(relative=relative):
                img = dv.DexImage((out / relative).read_bytes(), verify_header=True)
                helper = img.classes["Lkr/danpung/DanpungProjectionNight;"]
                self.assertEqual(helper.methods["forCp", "(I)I"].access_flags & 9, 9)
                self.assertEqual(helper.methods["testNight", "()I"].access_flags & 9, 9)
                self.assertEqual(helper.methods["newCpSession", "()V"].access_flags & 9, 9)
                self.assertIn("Lkr/danpung/DanpungProjectionNight$Reading;", img.classes)
                self.assertIn("kr.danpung.DanpungProjectionNight", img.strings)
                self.assertIn(("autoNight", "(IIIZ)I"), img.classes["Lkr/danpung/cpc/CpAppearance;"].methods)
                policy = img.classes["Lkr/danpung/cpc/CarPlayPolicy;"]
                self.assertEqual(policy.methods["refreshAppearance", "()V"].access_flags & 9, 9)
                # The OEM-independent palette reader resolves the helper by name.
                # The DiPO watcher now calls the policy directly. A class-name
                # string here would not prove either notification is delivered.
                owner = "Lcom/ev6/cpwl/DanpungProjectionOwner"
                watch = img.classes[owner + "$AppearanceWatch;"]
                poll = watch.methods["poll", "()Z"]
                refresh = ("Lkr/danpung/cpc/CarPlayPolicy;", "refreshAppearance", "()V")
                calls = dv._iter_method_ops(img, poll.code_off)[1]
                self.assertEqual([kind for _, kind, target in calls if target == refresh], ["static"])
                self.assertNotIn("kr.danpung.cpc.CarPlayPolicy", img.strings)
