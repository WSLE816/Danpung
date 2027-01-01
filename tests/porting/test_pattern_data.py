"""패턴 JAR의 닫힌 표와 DCore 실행 인수를 동일한 r0 바인더 벡터로 대조한다."""
from hashlib import md5, sha256
from io import BytesIO
import os
from pathlib import Path
import subprocess
import tempfile
from unittest import TestCase, skipUnless
from zipfile import ZipFile

from tools.build import compile_java, ensure_wireless_host, jdk

ROOT = Path(__file__).resolve().parents[2]
MODULE = ROOT / "src/kr-cluster-pattern-r2"
CTL = ROOT / "src/d-native/crates/d-core/src/ctl"
VECTOR = ROOT / "tests/porting/pattern/PatternVectors.java"
# 478a364d의 Cases.steps() 99개와 clearSequence() 마스크 0..63 전체.
EXPECTED = "77e941eab49613c0b1a34ee2010ba501940d40800ece0bb66f67dd8d2fe2a694"


class PatternTable(TestCase):
    @skipUnless(os.getenv("DANPUNG_ANDROID_JAR"), "Android API 18 required")
    def test_all_outputs_and_clear_masks(self):
        with tempfile.TemporaryDirectory(prefix="pattern-calls-") as temp:
            work = Path(temp)
            sdk = Path(os.environ["DANPUNG_ANDROID_JAR"])
            api = work / "api"
            ensure_wireless_host()
            wireless = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"
            compile_java([wireless, *sorted(MODULE.rglob("*.java"))], api, [sdk])
            probe = work / "probe"
            compile_java([*sorted(VECTOR.parent.rglob("*.java")), *sorted((MODULE / "stubs").rglob("*.java"))], probe, [api, sdk])
            row = bytes.fromhex((CTL / "pattern/catalog.hex").read_text(encoding="ascii"))
            resource = "kr/danpung/clupat2/cases.bin"
            table = work / "data.jar"
            with ZipFile(table, "w") as z:
                z.writestr(resource, row)

            def run(classes):
                cp = os.pathsep.join(map(str, (probe, classes, table, sdk)))
                result = subprocess.run([jdk("java"), "-Xverify:all", "-cp", cp, "kr.danpung.clupat2.PatternVectors"],
                                        capture_output=True, timeout=25)
                self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", errors="replace"))
                self.assertEqual(sha256(result.stdout).hexdigest(), EXPECTED)

            run(api)
            if archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
                with ZipFile(archive) as z, ZipFile(BytesIO(z.read("packages/danpung.zip"))) as payload:
                    binary = payload.read("dp-manager/pattern.jar")
            elif jar := os.getenv("DANPUNG_PATTERN_JAR"):
                binary = Path(jar).read_bytes()
            else:
                return
            self.assertIn('const PIN: &str = "' + md5(binary).hexdigest() + '"', (CTL / "pattern.rs").read_text(encoding="utf-8"))
            from tests.core.candidate_artifacts import translate_rail
            with ZipFile(BytesIO(binary)) as z:
                self.assertEqual(set(z.namelist()), {"classes.dex", resource})
                self.assertEqual(z.read(resource), row)
                restored = work / "restored.jar"
                translate_rail(z.read("classes.dex"), "Pattern", restored, roots=("kr/danpung/clupat2/", "kr/danpung/usbexisting/WirelessPolicy"))
            run(restored)
