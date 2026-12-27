# SPDX-License-Identifier: GPL-3.0-or-later
"""TD-070. CarPlay 공조 조작과 차량 버튼의 반응."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tools.build import compile_java, host_library, jdk

SDK = Path(os.environ.get("DANPUNG_ANDROID_JAR") or Path.home() / ".cache/danpung/android/android.jar")


def react(work):
    """제품의 DCL1 작업자, 차량 상태와 채널을 가상 시각으로 돌린다. 시간 제한은 멈춤만 막는다."""
    source = [*(ROOT / "src/kr-cpclimate/java").rglob("*.java"), *(ROOT / "src/kr-cptheme/java").rglob("*.java"),
              ROOT / "src/kr-lanes/NativeFiles.java",
              ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java",
              ROOT / "tests/lanes/stubs/android/os/Process.java"]
    compile_java(source, work / "product", [SDK])
    compile_java([ROOT / "tests/climate/ClimateReactionTest.java",
                  ROOT / "tests/climate/stubs/android/os/SystemProperties.java"],
                 work / "test", [work / "product", SDK])
    carplay = host_library("d-carplay", "DCarPlay")
    done = subprocess.run([jdk("java"), "-Dfile.encoding=UTF-8", "-Xverify:all", "-Xcheck:jni",
                           "-Dtest.dcarplay=" + str(carplay), "-cp",
                           os.pathsep.join(map(str, (work / "test", work / "product", SDK))),
                           "kr.danpung.cpc.ClimateReactionTest"],
                          capture_output=True, text=True, encoding="utf-8", timeout=180)
    if done.returncode:
        raise AssertionError(done.stdout[-1500:] + done.stderr[-3000:])
    return done.stdout


@unittest.skipUnless(SDK.is_file(), "API 18 android.jar 필요")
class ClimateReactionTest(unittest.TestCase):
    def test_taps_and_car_buttons_on_a_simulated_clock(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = react(Path(tmp))
        self.assertRegex(out, r"ClimateReactionTest \d+ checks")
        print("\n" + "\n".join(line for line in out.splitlines() if line.startswith("SIM ")))


if __name__ == "__main__":
    unittest.main()
