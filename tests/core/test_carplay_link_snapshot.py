"""네이티브 CP 진단의 로그 설정 독립성·세대·실제 파일을 검증한다."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host


ROOT = Path(__file__).resolve().parents[2]

class CarPlayLinkSnapshotTest(unittest.TestCase):
    @unittest.skipUnless(os.name == "posix", "POSIX 파일·pthread 실행 환경 필요")
    def test_native_files_and_overlapping_sessions(self):
        cc = os.environ.get("CC") or shutil.which("cc")
        if not cc:
            self.skipTest("C 컴파일러 필요")
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            binary = work / "cp-link-test"
            compile_host(ROOT / "tests/climate/cp_link_native.c", binary)
            result = subprocess.run([binary], cwd=work, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("concurrent callbacks passed", result.stdout)
