"""Check the exact comparison inputs without relying on any Git history."""
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from tests.core import r2_oracle


class R2OracleTest(unittest.TestCase):
    def test_reference_set_and_hashes(self):
        required = {"dp-manager/" + name + ".sh" for name in (
            "common", "control", "detailfilter", "logd", "logfilter", "native-health", "settings"
        )}
        self.assertEqual(set(r2_oracle.SHA256), required | {"scripts/preun.sh"})
        for key in r2_oracle.SHA256:
            with self.subTest(script=key):
                self.assertTrue(r2_oracle.read_script(key))

    def test_missing_or_changed_reference_never_falls_back(self):
        key = "dp-manager/common.sh"
        with tempfile.TemporaryDirectory() as tmp, patch.object(r2_oracle, "FIXTURES", Path(tmp)):
            with self.assertRaises(FileNotFoundError):
                r2_oracle.read_script(key)
            path = Path(tmp) / key
            path.parent.mkdir()
            path.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "지문 불일치"):
                r2_oracle.read_script(key)


if __name__ == "__main__":
    unittest.main()
