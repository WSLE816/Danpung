# SPDX-License-Identifier: GPL-3.0-or-later
"""Input comparison is independent of LivePatch policy and never executes the sample."""
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path
from unittest.mock import patch

from tools import stock_map as sm


class StockMapTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.system = Path(temp.name)
        self.reference = "NEEV.V040"

    def test_empty_unknown_and_malformed(self):
        for name in (self.reference, "CVEV.V039"):
            report = sm.compare(self.system, name)
            self.assertEqual(report["registered"], name == self.reference)
            self.assertEqual(report["counts"], {"match": 0, "different": 0, "unknown": 22})
            self.assertNotIn(str(self.system), sm.render(report))
        for name in ("NEEV", "../NEEV.V040", "NEEV.V040\n", "0<script>.V039"):
            with self.assertRaises(ValueError):
                sm.compare(self.system, name)

    def test_mixed_complete_missing_and_ambiguous_records(self):
        archive = self.system / "collected.zip"
        with zipfile.ZipFile(archive, "w") as z, warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            prefix = "DANPUNG-STOCK/system/"
            z.writestr(prefix + sm.PHONE, b"TEST")
            z.writestr(prefix + "app/Bluetooth.apk", b"other")
            z.writestr(prefix + "app/Bluetooth.odex", b"one")
            z.writestr(prefix + "app/Bluetooth.odex", b"two")
            z.writestr(prefix + "onebin/nx4_kr/featurexml.cfg", b"other car")
        files, dex = sm._references()
        files[sm.PHONE][self.reference] = sm._identity(b"TEST")
        files[sm.PHONE]["AX1.V039"] = sm._identity(b"TEST")
        with patch.object(sm, "_references", return_value=(files, dex)):
            r = sm.compare(archive, self.reference)
            self.assertEqual(r["counts"], {"match": 1, "different": 1, "unknown": 20})
            phone = next(row for row in r["components"] if "declarations" in row)
            self.assertEqual(phone["matches"], ["AX1.V039", self.reference])
            self.assertIsNone(phone["declarations"])
            self.assertEqual(sm.compare(archive, "CVEV.V039")["counts"]["unknown"], 22)
        self.assertEqual(list(self.system.iterdir()), [archive])

    def test_never_join_paths_or_mix_extracts(self):
        for i, path in enumerate(("../app/Bluetooth.apk", "B/system/app/Bluetooth.apk", "/app/a", r"app\a")):
            z = self.system / (str(i) + ".zip")
            with zipfile.ZipFile(z, "w") as arc:
                arc.writestr("A/system/" + sm.PHONE, b"fake")
                arc.writestr(path, b"fake")
            # Windows normalizes backslashes on construction. Restore this
            # exact invalid header in both directory entries before reading it.
            if "\\" in path:
                z.write_bytes(z.read_bytes().replace(b"app/a", b"app\\a"))
            with self.subTest(path=path), self.assertRaises(ValueError):
                sm.compare(z, self.reference)

    def test_declaration_and_dex_require_a_valid_payload(self):
        original = self.system / sm.PHONE
        original.parent.mkdir()
        original.write_bytes(b"dey\n036\0" + bytes(256))
        report = sm.compare(self.system, self.reference, stock_root=self.system)
        phone = next(row for row in report["components"] if "declarations" in row)
        self.assertEqual(phone["state"], "different")
        self.assertEqual(phone["dex"]["state"], "unknown")
        self.assertIsNone(phone["declarations"])
        self.assertIn("일치 0", sm.render(report))


if __name__ == "__main__":
    unittest.main()
