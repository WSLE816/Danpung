"""비공개 입력 지정과 동반 보관소 탐색의 우선순위."""
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
from private_vault import find_private_vault, native_plans_dir


class PrivateVaultTest(unittest.TestCase):
    def test_missing_unique_aliased_and_ambiguous_companions(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {}, clear=True):
            parent = Path(tmp)
            first = parent / "archive"
            (first / "stock/hyundai").mkdir(parents=True)
            self.assertIsNone(find_private_vault(parent))
            (first / "withheld").mkdir()
            self.assertEqual(find_private_vault(parent), first.resolve())
            if os.name == "posix":
                (parent / "alias").symlink_to(first, target_is_directory=True)
                self.assertEqual(find_private_vault(parent), first.resolve())
            other = parent / "other"
            (other / "stock/hyundai").mkdir(parents=True)
            (other / "withheld").mkdir()
            with self.assertRaisesRegex(ValueError, "DANPUNG_PRIVATE"):
                find_private_vault(parent)
            with patch.dict(os.environ, DANPUNG_PRIVATE=str(first), DANPUNG_TEST_VAULT=str(other)):
                self.assertEqual(find_private_vault(parent), first)
                self.assertEqual(find_private_vault(parent, test=True), other)
                repo = parent / "source"
                with patch("private_vault.__file__", str(repo / "tools/private_vault.py")):
                    self.assertEqual(native_plans_dir(), first / "withheld/096r1-native-source-plans")
                    local = repo / "build/native-source-plans"
                    (local / "aa-receiver").mkdir(parents=True)
                    (local / "aa-receiver/source_plan.json").write_text("{}", encoding="utf-8")
                    self.assertEqual(native_plans_dir(), local)
                    with patch.dict(os.environ, DANPUNG_NATIVE_PLANS=str(other)):
                        self.assertEqual(native_plans_dir(), other)
