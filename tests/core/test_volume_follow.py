# SPDX-License-Identifier: GPL-3.0-or-later
"""TD-069. CarPlay 음악 음량이 iPhone에 전달되는 시점, 조회 조건과 시간 기록의 USB 보존."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tests.core.test_cp_music_panel import PANEL, PANEL_RUNNER, PANEL_SOURCES, STUBS, panel_stubs
from tools.build import compile_java, ensure_wireless_host, host_library, jdk

SDK = Path(os.environ.get("DANPUNG_ANDROID_JAR") or Path.home() / ".cache/danpung/android/android.jar")
BUILD = "NEEV.KOR.0000.V040.001.261103"


def run_java(classpath, name, *args):
    """실행 결과를 돌려준다. 시간 제한은 멈춤만 막으며 판정에는 쓰지 않는다."""
    done = subprocess.run([jdk("java"), "-Dfile.encoding=UTF-8", "-Xverify:all", "-Xcheck:jni", "-cp",
                           os.pathsep.join(map(str, classpath)), name, *args],
                          capture_output=True, text=True, encoding="utf-8", timeout=180)
    if done.returncode:
        raise AssertionError(done.stdout[-1500:] + done.stderr[-3000:])
    return done.stdout


SCREEN = """
package kr.danpung.cpc;
final class CpMusicPanel {
    static volatile int gauge, asked;
    static volatile boolean front;
    static boolean supported(String build) { return true; }
    static int askGate() { return 10; }
    static boolean gaugeShown(int nativeSession) { return nativeSession != 0 && gauge == nativeSession; }
    static void request(int ticket) { }
    static void changed() { asked++; gauge = front ? 77 : 0; }
    static void again(long now) { }
}
"""


def popup_test(work):
    """제품의 브리지에서 네이티브 알림함만 호스트의 것으로 바꾸고 팝업 시험을 함께 컴파일한다."""
    bridge = "kr/danpung/dnative/DCarPlayBridge.java"
    source = (ROOT / "src/kr-cpclimate/java" / bridge).read_text(encoding="utf-8")
    start = source.index("        if (!loaded || ((op == MATCH")
    end = source.index("    }\n", start)
    texts = {"DCarPlayBridge": source[:start] + "        return PanelMailbox.panelEvent(op, generation);\n" + source[end:],
             "PanelMailbox": STUBS[bridge].replace("DCarPlayBridge", "PanelMailbox")}
    for name, text in texts.items():
        (work / (name + ".java")).write_text(text, encoding="utf-8")
    compile_java([ROOT / "tests/lanes/RuntimeFixture.java", ROOT / "tests/core/HostVolumePopupTest.java", *(work / (name + ".java") for name in texts)],
                 work / "popup", [work / "test", work / "product", SDK])
    return work / "popup"


def follow(work, *args, screen=None, popup=False, name="VolumeFollowTest"):
    """제품의 DCL1 작업자, 차량 상태와 채널을 그대로 돌린다. screen은 화면을 확인하는 작업자만 바꾼다."""
    # Projection width, power and foreground are decided by DWireless even
    # when this suite runs alone, before another suite has loaded the JNI path.
    ensure_wireless_host()
    source = list((ROOT / "src/kr-cpclimate/java").rglob("*.java"))
    source += (ROOT / "src/kr-cptheme/java").rglob("*.java")
    source += [ROOT / "src/kr-lanes/NativeFiles.java",
               ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java",
               ROOT / "tests/lanes/stubs/android/os/Process.java"]
    compile_java(source, work / "product", [SDK])
    stubs = ROOT / "tests/climate/stubs"
    compile_java([ROOT / "tests/lanes/RuntimeFixture.java", ROOT / "tests/climate/HostCarPlayRunner.java",
                  ROOT / "tests/climate/VolumeFollowTest.java", ROOT / "tests/climate/VolumeLinkTest.java",
                  *stubs.glob("com/hkmc/media/*.java"), *stubs.glob("com/ev6/cpwl/*.java"),
                  *(stubs / "android" / name for name in
                    ("os/SystemProperties.java", "media/AudioManager.java", "content/Context.java",
                     "app/ActivityManager.java"))],
                 work / "test", [work / "product", SDK])
    path = [work / "test", work / "product", SDK]
    if screen:
        (work / "CpMusicPanel.java").write_text(screen, encoding="utf-8")
        compile_java([work / "CpMusicPanel.java"], work / "screen")
        path.insert(0, work / "screen")
    if popup:
        path.insert(0, popup_test(work))
    return run_java(path, "kr.danpung.cpc.HostCarPlayRunner", host_library("d-carplay", "DCarPlay"),
                    "kr.danpung.cpc." + name, *args)


@unittest.skipUnless(SDK.is_file(), "API 18 android.jar 필요")
class VolumeFollowTest(unittest.TestCase):
    def test_phone_gets_each_new_level(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertRegex(follow(Path(tmp)), r"VolumeFollowTest \d+ checks")

    def test_a_lost_screen_event_is_repaired_by_the_next_turn(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertIn("REPAIRED", follow(Path(tmp), "--repair", screen=SCREEN))

    def test_live_again_after_a_popup_closes(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertRegex(follow(Path(tmp), popup=True, name="HostVolumePopupTest"), r"HostVolumePopupTest \d+ checks")


@unittest.skipUnless(SDK.is_file(), "API 18 android.jar 필요")
class VolumeLinkTest(unittest.TestCase):
    """TD-067. CarPlay 음악 막대가 차량 음량의 0~40 %를 바꾸고, 막아야 할 때는 아무것도 쓰지 않는다."""

    def test_slider_sets_the_car(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertRegex(follow(Path(tmp), name="VolumeLinkTest"), r"VolumeLinkTest \d+ checks")


class VolumeGateTest(unittest.TestCase):
    """팝업 작업자가 화면과 음악의 주인을 확인한 동안에만 빠른 조회를 허용한다."""

    def run_gate(self, build, *args):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sources = [PANEL, ROOT / "tests/core/HostVolumeGateTest.java", *PANEL_SOURCES]
            stubs = {name: text.replace(BUILD, build) for name, text in panel_stubs().items()}
            owner = "com/ev6/cpwl/DanpungProjectionOwner.java"
            self.assertIn("{ reads++; return music; }", stubs[owner])
            stubs[owner] = stubs[owner].replace(
                "{ reads++; return music; }",
                "{ reads++; Runnable now = hook; if (now != null) now.run(); return music; }\n"
                "    public static volatile Runnable hook;")
            for name, text in stubs.items():
                file = root / "src" / name
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text(text, encoding="utf-8")
                sources.append(file)
            compile_java(sources, root / "classes")
            run_java([root / "classes"], PANEL_RUNNER, host_library("d-carplay", "DCarPlay"),
                     "kr.danpung.cpc.HostVolumeGateTest", *args)

    def test_only_while_the_phone_shows_its_gauge(self):
        self.run_gate(BUILD)

    def test_never_on_an_unregistered_build(self):
        self.run_gate("NEEV.KOR.0000.V041.001.270101", "unregistered")


@unittest.skipUnless(sys.platform.startswith("linux") and SDK.is_file(), "Linux의 DCore와 QEMU 필요")
class VolumeTimingRoundTrip(unittest.TestCase):
    """제품이 남긴 줄을 실제 DCore 기록기와 USB 내보내기에 통과시킨다."""

    def test_timing_reaches_usb(self):
        from tests.core.test_r3_field_diagnostics_and_pii import resolve_arm_dcore
        from tests.core.test_storage_export import StorageExportTest
        with tempfile.TemporaryDirectory() as tmp:
            rows = [line[4:] for line in follow(Path(tmp), "--log").splitlines() if line.startswith("ROW ")]
        self.assertGreaterEqual(len(rows), 5)
        with tempfile.TemporaryDirectory() as tmp:
            rows += [line[4:] for line in follow(Path(tmp), "--log", name="VolumeLinkTest").splitlines()
                     if line.startswith("ROW cpvolset ")]
        self.assertTrue(rows[-1].startswith("cpvolset v=1 "))
        rows.append("cpvolgate v=1 why=0")
        car = StorageExportTest()
        self.addCleanup(car.doCleanups)
        car.setUp()
        self.addCleanup(car.tearDown)
        segment = car.nemesis / "danpung-log/seg/s000001"
        segment.mkdir(parents=True)
        # 노브를 돌리는 동안의 줄은 1초에 몰린다. 그 뒤의 기록이 파일 하나를 넘겨 교체가 일어나도 남아야 한다.
        text = "".join(f"12-22 20:10:05.{240 + 7 * n:03} 1234 5678 I DanpungClimate: {row}\n"
                       for n, row in enumerate(rows))
        text += "".join(f"12-22 20:{11 + n // 1200:02}:{n // 20 % 60:02}.{n % 20 * 50:03} 1234 5678 I "
                        f"DanpungClimate: laterow v=1 n={n}\n" for n in range(2200))
        env = {**os.environ, "DANPUNG_ROOT": str(car.root), "DANPUNG_LOGD_DATE": "12-22 20:10:00"}
        for kind in ("basic", "detail"):
            done = subprocess.run([*resolve_arm_dcore(), "logd", kind, str(segment)], input=text.encode(),
                                  env=env, capture_output=True, timeout=120)
            self.assertEqual(done.returncode, 0, done.stderr)
        stored = {file.name: file.read_text("utf-8") for file in segment.glob("*.txt*")}
        self.assertIn("events.txt.1", stored)
        archive = car.collect(1).root
        exported = {name.rsplit("/", 1)[-1]: archive.read(name).decode("utf-8", "replace")
                    for name in archive.namelist() if "s000001/" in name and ".txt" in name}
        for where, files in (("기록", stored), ("USB", exported)):
            for kind in ("events.txt", "detail.txt"):
                lines = [line for name, body in files.items() if name.startswith(kind) for line in body.splitlines()]
                for row in set(rows):
                    self.assertGreaterEqual(sum(line.endswith("DanpungClimate: " + row) for line in lines),
                                            rows.count(row), f"{where} {kind}: {row}")


if __name__ == "__main__":
    unittest.main()
