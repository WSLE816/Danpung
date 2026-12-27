"""네이티브 CP 진단의 로그 설정 독립성·세대·실제 파일을 검증한다."""
from pathlib import Path
import subprocess
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host


ROOT = Path(__file__).resolve().parents[2]

class CarPlayLinkSnapshotTest(unittest.TestCase):
    def test_native_files_and_overlapping_sessions(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            binary = work / "cp-link-test"
            compile_host(ROOT / "tests/climate/cp_link_native.c", binary)
            result = subprocess.run([binary], cwd=work, capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("concurrent callbacks passed", result.stdout)
