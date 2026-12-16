"""주야간 판정을 실제 CP·AA 진입점과 서비스 대역으로 재생한다."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import compile_java, jdk
from toolchain.chain import dalvik_verify as dv


class ProjectionNightTest(unittest.TestCase):
    def test_service_read_and_owner(self):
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
    public int getDim() { return dim; }
    public boolean getIlluminateStatus() {
        illuminations++;
        if (unavailable) throw new IllegalStateException("disconnected");
        return light;
    }
    public boolean isNewLightSensorOn() { return true; }"""),
            ("time.ITimePolicyService", "com.hkmc.micom.time", "public boolean isRealTimeSet() { return true; }"),
            ("theme.IThemeScheduleService", "com.hkmc.theme", "public int getMode() { return 3; }"),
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
        sources["kr.danpung.cpc.NightProbe"] = """
import android.os.ServiceManager;
import android.content.res.Configuration;
import com.hkmc.setup.IVideoSetupService;
import kr.danpung.DanpungProjectionNight;
public class NightProbe {
    static void check(boolean value) { if (!value) throw new AssertionError(android.util.Log.LINES); }
    static int cp(String mode) { return CpAppearance.resolve(1, mode, "")[1]; }
    static void row(String suffix) {
        java.util.List<String> lines = android.util.Log.LINES;
        check(lines.get(lines.size()-1).endsWith(suffix));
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
        // The phone and UI may keep an older bit through both tunnel edges.
        // No elapsed time, map app, position, or UI mode change is required.
        Configuration.current = 0x13;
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
        check(cp("auto")==0);  // retain startup protection until a genuine day sample
        video(0,true,0);
        video(0,false,1);
        android.os.SystemProperties.set("sys.danpung.accstop","1");
        check(CpAppearance.resolve(0,"auto","")[1]==0);
        check(!DanpungProjectionNight.forAa(false));
        android.os.SystemProperties.set("sys.danpung.accstop","0");
        android.os.SystemProperties.set("ro.build.product","UNKNOWN");
        check(CpAppearance.resolve(0,"auto","")[1]==0);
        check(!DanpungProjectionNight.forAa(false));
    }
}"""
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            files = [ROOT / "src/kr-lanes/DanpungProjectionNight.java",
                     ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/CpAppearance.java"]
            files.extend(ROOT / "tests/lanes/stubs/android" / name for name in
                         ("os/SystemClock.java", "os/SystemProperties.java", "util/Log.java"))
            for api, body in sources.items():
                package, name = api.rsplit(".", 1)
                path = folder / (name + ".java")
                path.write_text(f"package {package};\n{body}\n", encoding="utf-8", newline="\n")
                files.append(path)
            compile_java(files, folder / "classes")
            subprocess.run([jdk("java"), "-cp", folder / "classes", "kr.danpung.cpc.NightProbe"],
                           check=True, cwd=folder, timeout=15)

    @unittest.skipUnless(os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"), "실제 조립 체인 출력 필요")
    def test_dipo_keeps_reflective_policy(self):
        out = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        for relative in ("usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex", "neev040-port/dex/HKMC_DiPO.dex"):
            with self.subTest(relative=relative):
                img = dv.DexImage((out / relative).read_bytes(), verify_header=True)
                helper = img.classes["Lkr/danpung/DanpungProjectionNight;"]
                self.assertEqual(helper.methods["forCp", "(I)I"].access_flags & 9, 9)
                self.assertEqual(helper.methods["testNight", "()I"].access_flags & 9, 9)
                self.assertIn("Lkr/danpung/DanpungProjectionNight$Reading;", img.classes)
                self.assertIn("kr.danpung.DanpungProjectionNight", img.strings)
                self.assertIn(("autoNight", "(III)I"), img.classes["Lkr/danpung/cpc/CpAppearance;"].methods)
                policy = img.classes["Lkr/danpung/cpc/CarPlayPolicy;"]
                self.assertEqual(policy.methods["refreshAppearance", "()V"].access_flags & 9, 9)
                self.assertIn("kr.danpung.cpc.CarPlayPolicy", img.strings)
