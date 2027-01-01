"""CP36. 0.9.7-r2 실차 P0 묶음 B를 호스트에서 재생한다.

1. 네 D-네이티브 브리지(DIap2·DLanes·DAa·DCarPlay)는 KitKat에서 아직 없는 /data/data/<pkg>/files를
   패키지 확인 뒤 한 단계 0700으로 만들어 바인딩하고, 링크·일반 파일·부모 부재는 거부한다.
2. cp_theme=1인데 iAP2 브리지가 미바인딩이면 sys.danpung.themegate가 why=1을 남긴다(cp_theme=0은 계속 침묵).
3. post.sh는 라이브 업데이트 직후 dp-climate를 다시 띄운다. 0.9.7-r3부터 DiPO는 dp-climate에 끝내 닿지 못해도
   강등하지 않는다(LEGACY_JAVA 제거): 레일은 dcore로 남아 준비 표식 없이 재시도하고, 킬스위치·퓨즈만 off로 닫는다.
4. sysinfo.txt는 sys.danpung.d.climate 열거값과 iap2files·dcontrol·ddaemons 숫자 요약을 개인정보 없이 남긴다.
"""
from contextlib import ExitStack
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tools import build, package_format  # noqa: E402
from tests.core import test_cp33_dclimate_rail as rail  # noqa: E402
from tests.core import test_nemesis_svc_fuse as svc  # noqa: E402
from tests.core import test_storage_export as storage  # noqa: E402

SRC = ROOT / "src"
TESTS = ROOT / "tests"
LANES_APPS = ("HKMC_Navi_ExSL", "Iap2ServerApp", "HKMC_DiPO", "HKMC_GPM")
candidate = None


class Candidate:
    """후보 ZIP의 앱별 복원 클래스와 실행할 셸 바이트를 보존한다."""
    def __init__(self, archive, work):
        self.archive = archive
        self.work = work
        with zipfile.ZipFile(archive) as outer:
            self.members = package_format.read_zip(outer.read("packages/danpung.zip"))
        self.jars = {}

    def restored(self, app):
        if app not in self.jars:
            prefix = "kr/danpung/"
            roots = ["dnative/DLanes", "dnative/NativeFiles"]
            if app == "HKMC_DiPO":
                # DiPO reads its attach width and rail through this class even before DCL1 starts.
                roots += ["cpc/", "dnative/DCarPlayBridge", "DanpungAaClimateClient", "usbexisting/WirelessPolicy"]
            elif app == "HKMC_GPM":
                roots += ["dnative/DAaBridge", "DanpungNav", "DanpungAaClimateClient"]
            elif app == "Iap2ServerApp":
                roots += ["dnative/DIap2Bridge", "DanpungThemeGate", "DanpungIapMetric", "usbexisting/WirelessPolicy"]
            jars = {}
            for i, (label, data) in enumerate(rail.archive_dex(self.archive, self.members, app)):
                jar = self.work / f"{app}-{i}.jar"
                rail.translate_rail(data, app, jar, tuple(prefix + root for root in roots))
                jars[label] = jar
            if not jars:
                raise AssertionError(f"{app}: 후보 DEX 복원 결과 누락")
            self.jars[app] = jars
        return self.jars[app]


def setUpModule():
    global candidate
    if archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
        work = unittest.enterModuleContext(tempfile.TemporaryDirectory(prefix="cp36-restored-"))
        candidate = Candidate(archive, Path(work))


def tearDownModule():
    global candidate
    candidate = None


def android_jar():
    candidates = [os.environ.get("DANPUNG_ANDROID_JAR"), Path.home() / ".cache/danpung/android/android.jar"]
    if os.environ.get("ANDROID_HOME"):
        candidates.append(Path(os.environ["ANDROID_HOME"]) / "platforms/android-18/android.jar")
    for candidate in candidates:
        if candidate and Path(candidate).is_file():
            return Path(candidate)
    return None


def run_java(classpath, name, *args, cwd):
    command = [build.jdk("java"), "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join(map(str, classpath)), name, *args]
    result = subprocess.run(command, cwd=cwd, capture_output=True, text=True, encoding="utf-8",
                            errors="replace", timeout=240)
    if result.returncode:
        raise AssertionError(f"{name} {' '.join(args)}\n{result.stdout[-6000:]}\n{result.stderr[-6000:]}")
    return result.stdout


def host_sources():
    # tools/check.py host_tests()와 같은 입력: Android 장치 없이 실행하는 kr-lanes와 그 호스트 시험.
    inputs = build.lane_host_sources()
    inputs.extend((TESTS / "wifi").glob("*.java"))
    inputs.extend([TESTS / "climate/CpStreamBridgeFixture.java", TESTS / "climate/HostDCarPlayBridgeTest.java", TESTS / "core/CoreFormatsTest.java"])
    return inputs


class Cp36BridgeFiles(unittest.TestCase):
    """files/가 미리 없는 패키지 디렉터리에서 네 브리지가 스스로 바인딩하는지, 위험 경로는 거부하는지."""

    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory(prefix="cp36-bridges-")
        cls.addClassCleanup(tmp.cleanup)
        cls.work = Path(tmp.name)
        cls.lanes = cls.work / "lanes"
        build.compile_java(host_sources(), cls.lanes)
        cls.iap2 = cls.work / "iap2"
        build.compile_java([TESTS / "lanes/RuntimeFixture.java", SRC / "kr-lanes/NativeFiles.java", SRC / "kr-lanes/DIap2Bridge.java", TESTS / "climate/HostDIap2BridgeTest.java"], cls.iap2)
        cls.carplay = cls.work / "carplay"
        build.compile_java([TESTS / "lanes/RuntimeFixture.java", SRC / "kr-lanes/NativeFiles.java",
                            SRC / "kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java",
                            TESTS / "climate/HostDCarPlayBridgeTest.java"], cls.carplay)
        # 후보를 시험하는 실행 경로에서는 제품 소스로 컴파일한 API 디렉터리를 모두 뺀다.
        cls.fixtures = cls.work / "fixtures"
        build.compile_java([TESTS / "lanes/RuntimeFixture.java", TESTS / "lanes/HostDAaTest.java", TESTS / "lanes/HostDLanesFuseTest.java",
                            TESTS / "climate/HostDIap2BridgeTest.java", TESTS / "climate/HostDCarPlayBridgeTest.java"],
                           cls.fixtures, [cls.lanes, cls.iap2, cls.carplay])

    def replay(self, classpath, name, expected, apps):
        cases = ((f"{app}/{label}", [self.fixtures, jar])
                 for app in apps for label, jar in candidate.restored(app).items()) if candidate else (
                     ("host", [classpath]),)
        for label, paths in cases:
            with self.subTest(restored=label), tempfile.TemporaryDirectory(dir=self.work) as cwd:
                out = run_java(paths, "kr.danpung.dnative." + name, "--cp36", cwd=cwd)
                self.assertIn(expected, out)
                if os.name == "posix":
                    self.assertNotIn("link cases not run", out, "POSIX 링크 거부 사례 미실행")

    def test_cp36_iap2_bridge_creates_files_dir(self):
        self.replay(self.iap2, "HostDIap2BridgeTest", "cp36 DIap2Bridge files/", ["Iap2ServerApp"])

    def test_cp36_dlanes_bridge_creates_files_dir_for_four_apps(self):
        # Keep the historical four-app case. Select the contract from the shipped
        # native ABI, never from whether the expected class happened to load.
        apps = LANES_APPS
        if candidate:
            from toolchain.chain import dalvik_verify as dv

            libraries = {name: candidate.members[member]
                         for name in ("libDCarPlay.so", "libDLanes.so", "libDWireless.so")
                         for member in candidate.members
                         if member.startswith("files/lib/") and member.endswith("/" + name)}
            self.assertIn("libDLanes.so", libraries)
            cp = "libDCarPlay.so"
            if cp in libraries and dv._PRIMARY_TBT_ROW in dv.read_dpjni_table(libraries[cp], cp):
                specs = dv.jni_specs_by_app(libraries)
                apps = tuple(app for app in LANES_APPS if "libDLanes.so" in specs[app])
                self.assertEqual(set(apps), {"HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL"})
                self.assertEqual(set(specs["Iap2ServerApp"]), {cp, "libDWireless.so"})
                self.assertEqual(set(specs["PhoneProjection"]), {"libDWireless.so"})
                # The receiver still has to create a private files directory and
                # reject symlinks, regular files and a missing parent on every model.
                for label, jar in candidate.restored("Iap2ServerApp").items():
                    with self.subTest(restored=label), zipfile.ZipFile(jar) as frame:
                        self.assertIn("kr/danpung/dnative/DIap2Bridge$Platform.class", frame.namelist())
                        self.assertFalse(any("dnative/DLanes" in path for path in frame.namelist()))
                self.replay(self.iap2, "HostDIap2BridgeTest", "cp36 DIap2Bridge files/", ["Iap2ServerApp"])
        self.replay(self.lanes, "HostDLanesFuseTest", "cp36 DLanesBridge files/", apps)

    def test_cp36_daa_bridge_creates_files_dir(self):
        self.replay(self.lanes, "HostDAaTest", "HostDAaTest cp36 files/", ["HKMC_GPM"])

    def test_cp36_dcarplay_bridge_creates_files_dir(self):
        self.replay(self.carplay, "HostDCarPlayBridgeTest", "cp36 DCarPlayBridge files/", ["HKMC_DiPO"])


THEME_STUBS = {
    "android/os/SystemProperties.java": """package android.os;
public class SystemProperties {
    public static final java.util.Map<String, String> VALUES = new java.util.HashMap<String, String>();
    static public Runnable onRail;
    public static String get(String key) {
        if (key.equals("sys.danpung.d.carplay") && onRail!=null) onRail.run();
        String v=VALUES.get(key); return v==null?"":v;
    }
    public static String get(String key, String fallback) { String v = get(key); return v.isEmpty() ? fallback : v; }
    public static int getInt(String key, int fallback) {
        try { return Integer.parseInt(get(key)); } catch (NumberFormatException e) { return fallback; }
    }
    public static void set(String key, String value) {
        if (value == null || value.isEmpty()) VALUES.remove(key); else VALUES.put(key, value);
    }
}
""",
    "android/os/SystemClock.java": """package android.os;
public class SystemClock {
    public static long elapsedRealtime() { return 4321L; }
    public static Runnable beforeGate;
    public static long uptimeMillis() {
        Runnable hook=beforeGate; beforeGate=null;
        if (hook!=null) hook.run();
        return 4321L;
    }
}
""",
    "android/util/Log.java": """package android.util;
public final class Log {
    public static String last = "";
    public static int i(String tag, String line) { last = tag + " " + line; return 0; }
}
""",
    "kr/danpung/Cp36ThemeGate.java": """package kr.danpung;
import android.os.SystemProperties;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
public final class Cp36ThemeGate {
    static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }
    static String note() { return SystemProperties.get("sys.danpung.themegate"); }
    static void fresh() { DanpungThemeGate.resetNotes(); SystemProperties.set("sys.danpung.themegate", ""); }
    static byte[] frame(int... ids) {
        ByteBuffer bytes = ByteBuffer.allocate(128);
        bytes.putShort((short)0x4040).putShort((short)0).putShort((short)0x4301);
        for (int id : ids) {
            byte[] value = id == 6 ? new byte[] {'1', '9', '.', '0', 0}
                : (id == 1 || id == 7) ? new byte[] {0, 5, 0, 1, 1} : new byte[] {1};
            bytes.putShort((short)(4 + value.length)).putShort((short)id).put(value);
        }
        bytes.putShort(2, (short)bytes.position());
        return java.util.Arrays.copyOf(bytes.array(), bytes.position());
    }
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        File dir = new File(root, "dipo/files"), flag = new File(root, "cptheme.on"), proc = new File(root, "proc");
        check(dir.mkdirs() && flag.createNewFile(), "fixture");
        SystemProperties.set("persist.danpung.log", "0");
        SystemProperties.set("sys.danpung.recent", "1");

        // cp_theme=0: the setting alone refuses, the property stays empty and DiPO's directory is untouched.
        fresh();
        SystemProperties.set("persist.danpung.cp.theme", "0");
        check(!DanpungThemeGate.supported(flag, dir, proc, false), "cp_theme=0 refuses");
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "cp_theme=0 refuses while bound");
        check(note().isEmpty() && dir.list().length == 0, "cp_theme=0 stays silent and leaves DiPO alone: " + note());

        // cp_theme=1 on a non-S0 rail, iAP2 bridge unbound: why=1 is named, still nothing published to DiPO.
        fresh();
        SystemProperties.set("persist.danpung.cp.theme", "1");
        SystemProperties.set("persist.danpung.cp.climate", "1");
        SystemProperties.set("sys.danpung.d.carplay", "1");
        check(!DanpungThemeGate.supported(flag, dir, proc, false), "unbound refuses");
        String[] v = note().split(";");
        check(v.length == 7 && "v1".equals(v[0]) && "1".equals(v[1]) && "0".equals(v[3]) && "1".equals(v[4])
                && "1".equals(v[6]), "cp_theme=1 unbound refusal is visible as why=1: " + note());
        check(dir.list().length == 0, "an unbound refusal publishes no gate file");
        String metric = android.util.Log.last;
        check(metric.startsWith("DanpungCpLanes themegate v=2 ") && metric.contains(" ok=0 why=1 "),
                "a refused theme emits its numeric diagnostic while ordinary logging is off");
        // The iAP2 rail no longer contains the lane file writer. Only typed
        // observations may cross its metric API while logging is off.
        check(DanpungIapMetric.enabled(true) && !DanpungIapMetric.enabled(false),
                "recent diagnostics must not enable free text");
        for (java.lang.reflect.Method m : DanpungIapMetric.class.getDeclaredMethods()) {
            if (java.lang.reflect.Modifier.isPrivate(m.getModifiers())) continue;
            for (Class<?> type : m.getParameterTypes())
                check(type.isPrimitive() || type == int[].class, "unexpected free-text path " + m);
        }
        SystemProperties.set("sys.danpung.recent", "0");
        DanpungIapMetric.observe(1, 1, 1, 1, 1, 1, 1);
        check(metric.equals(android.util.Log.last), "no diagnostics after recent mode ends");
        SystemProperties.set("sys.danpung.recent", "1");
        SystemProperties.set("sys.danpung.d.carplay", "");
        check(!DanpungThemeGate.supported(flag, dir, proc, false), "unknown rail, unbound refuses");
        check(note().startsWith("v1;2;") && note().split(";")[4].equals("1"), "an unset rail is not S0: " + note());

        // S0 (sys.danpung.d.carplay=0) is the stock layout by design: silent in a fresh process.
        fresh();
        SystemProperties.set("sys.danpung.d.carplay", "0");
        check(!DanpungThemeGate.supported(flag, dir, proc, false), "S0 refuses");
        check(note().isEmpty() && dir.list().length == 0, "S0 refusal stays silent: " + note());
        if (File.separatorChar == '/') exerciseModes(root, flag, dir, proc);
        System.out.println("cp36 themegate passed");
    }

    static void exerciseModes(File root, File flag, File dir, File proc) throws Exception {
        // Use the owner's exact kernel cmdline, a regular-file PID and separate S1 and S2 wire replies.
        File pid = new File(proc, "42");
        check(pid.mkdirs(), "pid");
        File ready = new File(dir, "danpung-theme.ready"), reply = new File(dir, "danpung-theme.reply");
        File gate = new File(dir, "danpung-theme.gate"), climate = new File(root, "cpclimate.on");
        Files.write(new File(pid, "cmdline").toPath(), "com.daudio.app.dipo\\0".getBytes("US-ASCII"));
        Files.write(ready.toPath(), "42\\n".getBytes("US-ASCII"));
        check(climate.createNewFile() && flag.delete(), "S1 flags");
        SystemProperties.set("persist.danpung.cp.theme", "0");
        SystemProperties.set("sys.danpung.d.carplay", "1");
        byte[] standard = frame(1, 2, 3, 4, 5, 6), themed = frame(1, 2, 3, 4, 5, 6, 7);
        Files.write(reply.toPath(), standard);
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "S1 withholds 0x4301");
        check(!gate.exists(), "S1 writes no gate");
        byte[] brokenNested = standard.clone(), brokenSdk = standard.clone();
        brokenNested[11] = 6;
        brokenSdk[brokenSdk.length - 2] = '1';
        for (byte[] bad : new byte[][] {themed, brokenNested, brokenSdk, frame(1, 2, 3, 4, 6), frame(1, 2, 3, 4, 5, 6, 6)}) {
            Files.write(reply.toPath(), bad);
            check(!DanpungThemeGate.supported(flag, dir, proc, true), "S1 rejects wrong TLVs");
        }
        Files.write(reply.toPath(), standard);
        check(flag.createNewFile(), "stale theme flag");
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "pending theme switch refuses");
        SystemProperties.set("persist.danpung.cp.theme", "1");
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "S2 rejects assetless frame");
        Files.write(reply.toPath(), themed);
        check(DanpungThemeGate.supported(flag, dir, proc, true), "S2 admits");
        check(new String(Files.readAllBytes(gate.toPath()), "US-ASCII").startsWith("1 1 0 "), "S2 gate");
        for (final File withdrawn : new File[]{ready,reply,new File(pid,"cmdline")}) {
            byte[] prior=Files.readAllBytes(withdrawn.toPath());
            android.os.SystemClock.beforeGate=new Runnable() { public void run() {
                check(withdrawn.delete(),"withdraw before publication");
            }};
            check(!DanpungThemeGate.supported(flag,dir,proc,true),"withdrawn before gate: "+withdrawn.getName());
            check(!gate.exists() || !new String(Files.readAllBytes(gate.toPath()),"US-ASCII").startsWith("1 1 0 "),
                    "stale approval on disk");
            Files.write(withdrawn.toPath(),prior);
            check(DanpungThemeGate.supported(flag,dir,proc,true),"retry with live publisher");
        }
        // Lose DiPO immediately after tmp->gate, during the last Android property read.
        final File gateFile=gate, marker=ready;
        final byte[] priorGate=Files.readAllBytes(gate.toPath());
        SystemProperties.onRail=new Runnable(){ public void run(){
            try {
                if (gateFile.isFile() && !java.util.Arrays.equals(Files.readAllBytes(gateFile.toPath()),priorGate)) {
                    SystemProperties.onRail=null;
                    check(marker.delete(),"retire after rename");
                }
            } catch(java.io.IOException e) {throw new AssertionError(e);}
        }};
        boolean stale=DanpungThemeGate.supported(flag,dir,proc,true);
        check(SystemProperties.onRail==null,"late callback was exercised");
        check(!stale && !gate.exists(),"late withdrawal must retire installed gate");
        Files.write(ready.toPath(),"42\\n".getBytes("US-ASCII"));
        File cmd=new File(pid,"cmdline");
        for (String invalid : new String[]{"com.daudio.app.dipo","com.daudio.app.dipo:other\\0","com.daudio.app.dip\\0"}) {
            Files.write(cmd.toPath(),invalid.getBytes("US-ASCII"));
            check(!DanpungThemeGate.supported(flag,dir,proc,true),"foreign publisher");
        }
        Files.write(cmd.toPath(),"com.daudio.app.dipo\\0extra".getBytes("US-ASCII"));
        check(DanpungThemeGate.supported(flag,dir,proc,true),"restored publisher");
        // The replacement publisher is valid on its own but does not own this offer.
        File replacement=new File(proc,"43");
        check(replacement.mkdirs(),"replacement pid");
        Files.write(new File(replacement,"cmdline").toPath(),"com.daudio.app.dipo\\0".getBytes("US-ASCII"));
        final File changed=ready;
        android.os.SystemClock.beforeGate=new Runnable() { public void run() {
            try {Files.write(changed.toPath(),"43\\n".getBytes("US-ASCII"));}
            catch(java.io.IOException e) {throw new AssertionError(e);}
        }};
        check(!DanpungThemeGate.supported(flag,dir,proc,true) && !gate.exists(),"owner changed during offer");
        check(DanpungThemeGate.supported(flag,dir,proc,true),"new owner on the next offer");
        Files.write(ready.toPath(),"42\\n".getBytes("US-ASCII"));
        SystemProperties.set("sys.danpung.cptheme.guard", "1");
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "guarded S2 refuses");
        check(flag.delete(), "theme off");
        SystemProperties.set("persist.danpung.cp.theme", "0");
        Files.write(reply.toPath(), standard);
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "S1 after S2 withholds 0x4301");
        File guard = new File(dir, "cpstd.guard");
        check(guard.createNewFile() && !DanpungThemeGate.supported(flag, dir, proc, true), "S1 guard");
        check(guard.delete(), "S1 guard removed");
        Files.write(ready.toPath(), "43\\n".getBytes("US-ASCII"));
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "stale PID");
        byte[] prior = Files.readAllBytes(gate.toPath());
        SystemProperties.set("persist.danpung.cp.climate", "0");
        check(!DanpungThemeGate.supported(flag, dir, proc, true), "S0 after S1");
        check(java.util.Arrays.equals(prior, Files.readAllBytes(gate.toPath())), "S0 leaves DiPO gate intact");
    }
}
""",
}


class Cp36ThemeGate(unittest.TestCase):
    def test_cp36_unbound_refusal_is_visible_when_cp_theme_on(self):
        build.ensure_wireless_host()
        with tempfile.TemporaryDirectory(prefix="cp36-theme-") as tmp:
            root = Path(tmp)
            sources = [TESTS / "lanes/stubs/android/os/FileObserver.java"]
            for rel, text in THEME_STUBS.items():
                path = root / "src" / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding="utf-8", newline="\n")
                sources.append(path)
            api = root / "api"
            classes = root / "fixtures"
            build.compile_java([*sources, SRC / "kr-lanes/NativeFiles.java",
                                SRC / "kr-lanes/DanpungThemeGate.java", SRC / "kr-lanes/DIap2Bridge.java",
                                SRC / "kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java",
                                SRC / "kr-lanes/DanpungIapMetric.java"], api)
            build.compile_java(sources, classes, [api])
            cases = {"host": [api]}
            if candidate:
                cases = {label: [classes, jar] for label, jar in candidate.restored("Iap2ServerApp").items()}
            for label, paths in cases.items():
                with self.subTest(restored=label), tempfile.TemporaryDirectory(dir=root) as work:
                    out = run_java(paths, "kr.danpung.Cp36ThemeGate", work, cwd=root)
                    self.assertIn("cp36 themegate passed", out)


class Cp36ClimateDemotion(unittest.TestCase):
    """실제 DanpungClimate attach 경로: 늦은 데몬·끊긴 세션·끝내 닿지 않는 데몬 모두 dcore 유지(강등 없음, fail-closed)."""

    @classmethod
    def setUpClass(cls):
        jar = android_jar()
        if jar is None:
            raise unittest.SkipTest("INCOMPLETE Android API 18 android.jar 필요(DANPUNG_ANDROID_JAR)")
        tmp = tempfile.TemporaryDirectory(prefix="cp36-climate-")
        cls.addClassCleanup(tmp.cleanup)
        cls.work = Path(tmp.name)
        harness, stubs = rail.compile_harness(cls.work, jar)
        if candidate:
            dipo, gpm = (candidate.restored(app) for app in ("HKMC_DiPO", "HKMC_GPM"))
            cls.paths = {(a, b): [harness, stubs, dipo[a], gpm[b], jar] for a, b in rail.matching_pairs(dipo, gpm)}
        else:
            cls.paths = {"host": [harness, stubs, cls.work / "compile-api", jar]}

    def owner(self, mode):
        cases = [({"restored": label, "mode": mode}, paths) for label, paths in self.paths.items()]
        rail.run_owner_profiles(self, self.work, cases, mode=mode)

    def test_cp36_late_daemon_and_lost_session_stay_dcore(self):
        self.owner("production-reconnect")
        self.owner("dcore-late")

    def test_cp36_unreachable_daemon_demotes_to_legacy_java(self):
        # 필수 이력 ID라 이름은 유지한다. 0.9.7-r3 계약은 반대다: 강등 없이 dcore를 유지하고 준비 표식을 내지 않는다.
        self.owner("production-unreachable")
        self.owner("unreachable-reattach")


def lines(path):
    return path.read_text(encoding="utf-8").splitlines() if path.exists() else []


def kitkat_mksh():
    """test_nemesis_svc_fuse와 같은 KitKat mksh R43. POSIX 호스트에서 없으면 건너뛰지 않고 오류로 끝낸다."""
    if os.name != "posix":
        raise unittest.SkipTest("INCOMPLETE Linux/WSL의 KitKat mksh R43 필요")
    svc.NemesisServiceFuseTest.setUpClass()
    return svc.NemesisServiceFuseTest.mksh


class Cp36PostStartsClimate(unittest.TestCase):
    """post.sh: 안전 모드·킬스위치가 없을 때만 dp-climate를 비차단으로 다시 띄운다."""

    def harness(self):
        if not candidate or "dp-manager/common.sh" not in candidate.members:
            return self.native_harness()
        kitkat_mksh()
        h = svc.NemesisServiceFuseTest("test_post_permissions_build_and_wave")
        h.setUp()
        self.addCleanup(h.doCleanups)
        if candidate:
            script = h.root / "packaged-post.sh"
            script.write_bytes(candidate.members["scripts/post.sh"])
            h.install(script, h.post)
        # service start는 stdout을 쥔 채 오래 사는 자식을 남긴다. post.sh가 표준 입출력을 닫지 않으면 훅이 멈춘다.
        h.command(h.root / "system/xbin/nemesis", """
echo "$*" >> "$TEST_ROOT/nemesis.calls"
case "$*" in
  "livepatch status") cat "$TEST_ROOT/status" ;;
  "service start danpung/dp-climate") /bin/sleep 30 & echo "$!" >> "$TEST_ROOT/sleepers"; exit 1 ;;
  "service stop "*) exit 0 ;;
  *) exit 1 ;;
esac""")
        self.addCleanup(self.reap, h.root / "sleepers")
        return h

    def native_harness(self):
        h = storage.StorageExportTest("test_recording_off_export_repeat_and_partial_segment")
        if candidate:
            extracted = self.enterContext(tempfile.TemporaryDirectory(prefix="cp36-hook-"))
            h.binary = Path(extracted) / "DCore"
            h.binary.write_bytes(candidate.members["bin/DCore"])
        h.setUp()
        self.addCleanup(h.doCleanups)
        h.flags = h.nemesis / "danpung-control"
        h.flags.mkdir()
        (h.nemesis / "danpung-native").mkdir()
        h.post = "post"
        h.env["TEST_ROOT"] = str(h.root)
        h.run_shell = lambda subcommand: subprocess.run(
            [*h.command, "hook", subcommand], env=h.env, capture_output=True, text=True, timeout=15, check=True)
        from tools.package_format import LABEL, WAVE
        (h.app / "BUILD").write_text(f"{LABEL} wave={WAVE}\n")
        kernel = h.root / "proc/sys/kernel/random"
        kernel.mkdir(parents=True)
        for name in ("boot_id", "uuid"):
            (kernel / name).write_text(Path("/proc/sys/kernel/random", name).read_text())
        (h.root / "status").write_text("safe=0\n")
        cli = h.root / "system/xbin/nemesis"
        cli.parent.mkdir(parents=True)
        h.executable(cli, '''echo "$*" >> "$TEST_ROOT/nemesis.calls"
case "$*" in
  "livepatch status") cat "$TEST_ROOT/status" ;;
  "service start danpung/dp-climate") sleep 30 & echo "$!" >> "$TEST_ROOT/sleepers"; exit 1 ;;
  "service stop "*) exit 0 ;;
  *) exit 1 ;;
esac''')
        self.addCleanup(self.reap, h.root / "sleepers")
        return h

    @staticmethod
    def reap(path):
        for pid in lines(path):
            try:
                os.kill(int(pid), 9)
            except (OSError, ValueError):
                pass

    def test_cp36_post_restarts_dp_climate(self):
        h = self.harness()
        calls = h.root / "nemesis.calls"
        start = "service start danpung/dp-climate"
        def wait_for_start():
            until = time.monotonic() + 2
            while start not in lines(calls) and time.monotonic() < until:
                time.sleep(.02)
        # 가짜 nemesis는 service start에 1을 돌려준다. 설치는 그래도 성공하고 15초 안에 끝나야 한다.
        h.run_shell(h.post)
        wait_for_start()
        self.assertEqual(lines(calls).count(start), 1)
        self.assertEqual(lines(calls)[-1], start, "dp-climate는 세대 기록 뒤 마지막에 시작한다")
        for name in ("D.off", "DCore.off", "DClimate.off"):
            for kind in ("file", "link"):
                with self.subTest(switch=name, kind=kind):
                    calls.unlink(missing_ok=True)
                    flag = h.flags / name
                    if kind == "file":
                        flag.touch()
                    else:
                        flag.symlink_to(h.root / "nowhere")
                    h.run_shell(h.post)
                    self.assertNotIn(start, lines(calls))
                    flag.unlink()
        calls.unlink(missing_ok=True)
        (h.root / "status").write_text("safe=1\n")
        (h.flags / "D.off.safemode").touch()
        h.run_shell(h.post)
        self.assertTrue((h.flags / "D.off.safemode").is_file())
        self.assertNotIn(start, lines(calls))
        calls.unlink(missing_ok=True)
        (h.flags / "D.off.safemode").unlink()
        h.run_shell(h.post)
        self.assertNotIn(start, lines(calls), "safe=1 without the marker still must not start the service")
        (h.root / "status").write_text("safe=0\n")
        calls.unlink(missing_ok=True)
        h.run_shell(h.post)
        wait_for_start()
        self.assertEqual(lines(calls).count(start), 1)


class Cp36Sysinfo(unittest.TestCase):
    """sysinfo.txt: d.climate 열거값, iap2files·dcontrol·ddaemons 숫자 요약, 개인 문자열·부팅 토큰 비노출."""

    def setUp(self):
        h = storage.StorageExportTest("test_recording_off_export_repeat_and_partial_segment")
        self.legacy = candidate and "dp-manager/common.sh" in candidate.members
        if candidate:
            binary = self.enterContext(tempfile.TemporaryDirectory(prefix="cp36-DCore-"))
            h.binary = Path(binary) / "DCore"
            h.binary.write_bytes(candidate.members["bin/DCore"])
        h.setUp()
        if self.legacy:
            # 과거 봉인 ZIP도 그 ZIP의 훅·공통 라이브러리로 재생한다.
            h.mksh = kitkat_mksh()
            for name in ("control.sh", "common.sh"):
                text = candidate.members["dp-manager/" + name].decode()
                for key in ("/data/", "/storage/usb", "/mnt/media_rw/usb", "/proc/mounts", "/proc/self/mountinfo"):
                    text = text.replace(key, str(h.root) + key)
                text = text.replace("/proc/sys/vm/drop_caches", str(h.root / "disabled"))
                text = text.replace("exec /system/bin/sh", "exec "+h.mksh)
                text = "\n".join("export PATH="+str(h.commands)+":/usr/bin:/bin" if row.startswith("export PATH=") else row
                                 for row in text.split("\n"))
                (h.bin / name).write_text(text)
            h.mounts.write_text(f"fixture {h.usb} vfat rw 0 0\n")
            h.executable(h.commands/"sync","exit 0")
            h.action = lambda *args: subprocess.run([h.mksh, h.bin/"control.sh", *args],
                                                      capture_output=True, text=True, timeout=15)
        self.addCleanup(h.doCleanups)
        self.addCleanup(h.tearDown)
        self.h = h
        self.props = h.root / "props"
        self.props.mkdir(exist_ok=True)
        h.executable(h.commands / "getprop",
                     'case "$1" in sys.boot_completed) echo 1 ;; ro.build.product) echo NEEV.KOR.0000.V039.001.260902 ;;\n'
                     f'*) [ ! -f "{self.props}/$1" ] || cat "{self.props}/$1" ;; esac')
        # 호스트 커널의 다른 시험 프로세스와 섞이지 않도록 프로세스 표만 가짜 /proc로 옮긴다.
        self.proc = h.root / ("fakeproc" if self.legacy else "proc")
        self.proc.mkdir(exist_ok=True)
        if self.legacy:
            control = h.bin / "control.sh"
            text = control.read_text()
            scan = "for _p in /proc/[0-9]*; do"
            self.assertEqual(text.count(scan), 1)
            control.write_text(text.replace(scan, f"for _p in {self.proc}/[0-9]*; do"))
        self.boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.control = h.root / "data/nemesis/danpung-control"
        self.control.mkdir(parents=True, exist_ok=True)

    def prop(self, key, value):
        (self.props / key).write_text(value + ("\n" if self.legacy else ""))

    def task(self, pid, comm, *argv):
        entry = self.proc / str(pid)
        entry.mkdir()
        (entry / "stat").write_text(f"{pid} ({comm}) S 1 {pid} {pid} 0 -1\n")
        (entry / "cmdline").write_bytes(b"".join(a.encode() + b"\0" for a in argv))

    def fuses(self, records):
        for name, value in records.items():
            path = self.control / name
            if path.is_symlink() or path.is_file():
                path.unlink()
            elif path.is_dir():
                path.rmdir()
            if value is None:
                continue
            if value == "<link>":
                path.symlink_to(self.control / "dcrash.climate")
            elif value == "<dir>":
                path.mkdir()
            else:
                path.write_bytes(value.encode())

    def info(self, number):
        return (self.h.collect(number) / "sysinfo.txt").read_text().splitlines()

    @staticmethod
    def row(info, key):
        found = [line[len(key) + 1:] for line in info if line.startswith(key + "=")]
        assert len(found) == 1, (key, found)
        return found[0]

    def check_exited_task_sysinfo(self):
        # collect의 초기화와 실제 write_sysinfo를 사용하되, 1초 제한에는 USB 복사 시간을 넣지 않는다.
        h = self.h
        script = h.root / "proc-sysinfo.sh"
        if self.legacy:
            control = (h.bin / "control.sh").read_text(encoding="utf-8")
            prefix, dispatch, _ = control.rpartition('\ncase "$ACTION" in\n')
            self.assertTrue(dispatch)
            script.write_text(prefix + '\nwrite_sysinfo "$CP36_INFO"\n', encoding="utf-8")
        self.task(102, "DHealth", "DHealth")
        for name in ("stat", "cmdline"):
            with self.subTest(exited_proc_file=name), ExitStack() as resources:
                self.task(101, "sh", "/system/bin/sh", "dp-manager/climate.sh")
                resources.callback(shutil.rmtree, self.proc / "101")
                entry = self.proc / "101" / name
                info = h.root / ("sysinfo-" + name)
                with subprocess.Popen(["/bin/cat"], stdin=subprocess.PIPE) as child, \
                        Path(f"/proc/{child.pid}/{name}").open("rb", buffering=0) as handle:
                    child.stdin.close()
                    child.wait(timeout=1)
                    entry.unlink()
                    entry.symlink_to(f"/proc/self/fd/{handle.fileno()}")
                    # 엔트리가 사라져 open이 실패하는 경우와 실제 procfs read의 ESRCH를 구별한다.
                    with entry.open("rb", buffering=0) as check:
                        with self.assertRaises(ProcessLookupError):
                            check.read(1)
                    command = [h.mksh, script, "collect"] if self.legacy else [*h.command, "ctl", "sysinfo"]
                    with info.open("w") as output, subprocess.Popen(command, pass_fds=(handle.fileno(),),
                            stdout=output if not self.legacy else subprocess.DEVNULL,
                            env={**h.env, "CP36_INFO": str(info)}, start_new_session=True) as process:
                        try:
                            self.assertEqual(process.wait(timeout=1), 0)
                        except subprocess.TimeoutExpired:
                            os.killpg(process.pid, signal.SIGKILL)
                            self.fail(f"sysinfo가 {name} ESRCH 후 1초 안에 반환하지 않음")
                self.assertEqual(self.row(info.read_text().splitlines(), "ddaemons"),
                                 "climate_sh=0 climate=0 logd_sh=0 logd=0 health=1 dfilter=0")
        shutil.rmtree(self.proc / "102")

    def test_cp36_sysinfo_d_climate_and_numeric_summaries(self):
        self.check_exited_task_sysinfo()
        h, boot = self.h, self.boot
        files = h.root / "data/data/com.tcc.iap2server/files"
        files.mkdir(parents=True)
        (files / "d_carplay.starts").write_text("PRIVATEBOOTTOKEN 1 2\n")
        (files / "d_lanes.starts").write_text("PRIVATEBOOTTOKEN 1 1\n")
        (files / "d_carplay.loading").symlink_to(files / "d_carplay.starts")
        (self.control / "DCarPlay.off").touch()
        (self.control / "DHealth.off").symlink_to(h.root / "nowhere")
        self.fuses({"dcrash.climate": f"{boot} 2\n", "dcrash.carplay": "0ldb00tprivatetoken 2\n",
                    "dcrash.aa": "<link>", "dcrash.lanes": f"{boot} 1\n", "dcrash.logd": f"{boot} 2\r\n",
                    "dcrash.health": f"{boot} 2\nx\n", "dcrash.ctl": f"{boot}\n"})
        app = str(h.app)
        self.task(201, "DClimate", f"{app}/bin/DCore", "climate")
        self.task(202, "DLogd", f"{app}/bin/DCore", "logd", "supervise", "--svc", "logd.sh")
        self.task(203, "DHealth", f"{app}/bin/DCore", "health")
        self.task(204, "DLogDetail", "DLogDetail")
        self.task(205, "sh", "/system/bin/sh", f"{app}/dp-manager/climate.sh")
        self.task(206, "sh", "/system/bin/sh", f"{app}/dp-manager/logd.sh")
        self.task(207, "com.daudio.app.dipo", "com.daudio.app.dipo")
        self.prop("sys.danpung.d.climate", "dcore")
        for role, value in (("navi", "fused"), ("gpm", "on"), ("dipo", "absent"), ("iap2", "PRIVATEBOOTTOKEN")):
            self.prop("sys.danpung.d.lanes." + role, value)

        info = self.info(1)
        for role, expected in (("navi", "fused"), ("gpm", "on"), ("dipo", "absent"), ("iap2", "invalid")):
            self.assertEqual(self.row(info, "sys.danpung.d.lanes." + role), expected)
        self.assertEqual(self.row(info, "sys.danpung.d.climate"), "dcore")
        self.assertEqual(self.row(info, "iap2files"),
                         "dir=1 d_carplay.loading=0 d_carplay.starts=1 d_carplay.sess_guard=0 "
                         "d_lanes.loading=0 d_lanes.starts=1")
        self.assertEqual(self.row(info, "dcontrol"),
                         "D.off=0 D.off.safemode=0 DCore.off=0 DCorectl.off=0 DHealth.off=1 DLogd.off=0 DClimate.off=0 "
                         "DCarPlay.off=1 DAA.off=0 DLanes.off=0 dcrash.carplay=1/0 dcrash.climate=1/1 dcrash.aa=1/1 "
                         "dcrash.lanes=1/0 dcrash.logd=1/1 dcrash.health=1/1 dcrash.ctl=1/1")
        self.assertEqual(self.row(info, "ddaemons"), "climate_sh=1 climate=1 logd_sh=1 logd=1 health=1 dfilter=1")
        text = "\n".join(info)
        for secret in ("PRIVATEBOOTTOKEN", "0ldb00tprivatetoken"):
            self.assertNotIn(secret, text)
        for key in ("iap2files", "dcontrol", "ddaemons"):
            self.assertNotIn(boot, self.row(info, key))

        # 정상 기록(0|1), 공백뿐인 둘째 줄, 세 필드, 127자 이상, 빈 파일, 디렉터리를 Java crashFused와 같이 판정한다.
        for entry in self.proc.iterdir():
            if entry.name.isdigit():
                shutil.rmtree(entry)
        self.task(301, "sh", "/system/bin/sh", f"{app}/dp-manager/logd.sh", "conn", "/seg")
        self.task(302, "sh", "/system/bin/sh", "/tmp/dp-manager-copy/climate.sh.bak")
        self.task(303, "DClimate2", f"{app}/bin/DCore", "climate")
        self.fuses({"dcrash.climate": f"{boot} 2 extra\n", "dcrash.carplay": f"{boot} 0\n", "dcrash.aa": "x" * 130 + "\n",
                    "dcrash.lanes": f"{boot} 1\n   \n", "dcrash.logd": "", "dcrash.health": None, "dcrash.ctl": "<dir>"})
        for name in ("DCarPlay.off", "DHealth.off"):
            (self.control / name).unlink()
        self.prop("sys.danpung.d.climate", "legacy")
        shutil.rmtree(files)
        info = self.info(2)
        self.assertEqual(self.row(info, "sys.danpung.d.climate"), "legacy")
        self.assertEqual(self.row(info, "iap2files"),
                         "dir=0 d_carplay.loading=0 d_carplay.starts=0 d_carplay.sess_guard=0 "
                         "d_lanes.loading=0 d_lanes.starts=0")
        self.assertEqual(self.row(info, "dcontrol"),
                         "D.off=0 D.off.safemode=0 DCore.off=0 DCorectl.off=0 DHealth.off=0 DLogd.off=0 DClimate.off=0 "
                         "DCarPlay.off=0 DAA.off=0 DLanes.off=0 dcrash.carplay=1/0 dcrash.climate=1/1 dcrash.aa=1/1 "
                         "dcrash.lanes=1/0 dcrash.logd=1/1 dcrash.health=0/0 dcrash.ctl=1/1")
        self.assertEqual(self.row(info, "ddaemons"), "climate_sh=0 climate=0 logd_sh=0 logd=0 health=0 dfilter=0")

        # 링크인 files/는 실제 파일이 있어도 dir=0, 영수증 0이다. d.climate는 열거값만 그대로 남긴다.
        elsewhere = h.root / "elsewhere"
        elsewhere.mkdir()
        (elsewhere / "d_lanes.starts").write_text("1\n")
        files.symlink_to(elsewhere, target_is_directory=True)
        for number, value, shown in ((3, "private name", "unreadable"), (4, "", ""), (5, "0", "0"), (6, "1", "1")):
            with self.subTest(d_climate=value):
                self.prop("sys.danpung.d.climate", value)
                info = self.info(number)
                self.assertEqual(self.row(info, "sys.danpung.d.climate"), shown)
                self.assertNotIn("private name", "\n".join(info))
                self.assertEqual(self.row(info, "iap2files"),
                                 "dir=0 d_carplay.loading=0 d_carplay.starts=0 d_carplay.sess_guard=0 "
                                 "d_lanes.loading=0 d_lanes.starts=0")


if __name__ == "__main__":
    unittest.main()
