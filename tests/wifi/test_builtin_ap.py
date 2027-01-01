"""내장 SoftAP(STATE_STOCK) 첫 페어링 회귀: Iap2ServerApp 0x5703 자격 증명·채널과 Connectivity AP 재시작.

`DanpungExistingAp`의 내장 규칙을 실제 `kr.danpung.cpc.StartSession`(읽기 전용 원본)과 같은 입력으로 대조하고,
`tests/wifi/builtin`의 Parcel·SystemProperties·Log·Iap2NotiMsg 대역으로 0x5703 항목 1~4를 확인한다.
Android SDK API 18 `android.jar`가 필요하다(`DANPUNG_ANDROID_JAR` 또는 `~/.cache/danpung/android/android.jar`).
"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import compile_java, ensure_wireless_host, jdk


def android_jar():
    for candidate in (os.environ.get("DANPUNG_ANDROID_JAR"),
                      Path.home() / ".cache/danpung/android/android.jar",
                      Path.home() / ".cache/danpung/android-api18/android.jar"):
        if candidate and Path(candidate).is_file():
            return Path(candidate).resolve()
    return None


class BuiltInApTest(unittest.TestCase):
    def test_builtin_ap_rules_parity_and_5703_items(self):
        sdk = android_jar()
        if sdk is None:
            self.skipTest("Android SDK API 18 android.jar 필요(DANPUNG_ANDROID_JAR)")
        ensure_wireless_host()
        with tempfile.TemporaryDirectory() as temp:
            classes = Path(temp) / "classes"
            sources = list((ROOT / "src/kr-usbwifi-existing").rglob("*.java"))
            sources.extend([ROOT / "src/kr-cptheme/java/kr/danpung/cpc/StartSession.java",
                            ROOT / "src/kr-lanes/NativeFiles.java"])
            sources.extend((ROOT / "tests/wifi/builtin").rglob("*.java"))
            sources.append(ROOT / "docs/technical/examples/connection/Message.java")
            sources.append(ROOT / "tests/wifi/android/ApFixture.java")
            sources.append(ROOT / "tests/wifi/android/BuiltInApTest.java")
            # 대역 소스가 android.jar의 같은 이름 클래스보다 먼저 컴파일·적재된다.
            compile_java(sources, classes, [sdk])
            result = subprocess.run(
                [jdk("java"), "-cp", os.pathsep.join((str(classes), str(sdk))),
                 "kr.danpung.usbexisting.BuiltInApTest", "--require-parity", "--require-send"],
                capture_output=True, text=True, encoding="utf-8", errors="replace", cwd=temp, timeout=60)
            self.assertEqual(result.returncode, 0, result.stdout[-4000:] + result.stderr[-4000:])
            self.assertIn("builtin_ap=ok", result.stdout)
            self.assertIn("parity=startsession send=items", result.stdout)
            for marker in ("Synth", "synth"):
                self.assertNotIn(marker, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
