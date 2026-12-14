# SPDX-License-Identifier: GPL-3.0-or-later
"""Fast negative vectors must reach the intended check even when NEEV uses LPA1."""
from pathlib import Path
from subprocess import CompletedProcess
import tempfile
import unittest
from unittest.mock import patch

from toolchain.chain import rebuild


class FastDamageTest(unittest.TestCase):
    def exercise(self, defect=None):
        app = "HKMC_GPM"
        first = (app, "01" * 16)
        second = (app, "02" * 16)
        direct = "patches/HKMC_GPM.01010101.lpd"
        alias = "patches/HKMC_GPM.02020202.lpd"
        rows = {second: ("out", alias, "alias"), first: ("out", direct, "full")}
        full = b"LPD1" + bytes(4) + bytes.fromhex(first[1]) + bytes(64)
        ref = b"LPA1" + bytes.fromhex(first[1])
        observed = []
        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            (work / "patches").mkdir()
            (work / "files/lp").mkdir(parents=True)
            (work / direct).write_bytes(full)
            (work / alias).write_bytes(ref)
            originals = {first: work / "ax1.odex", second: work / "neev.odex"}

            def check(cmd, *, cwd, **kw):
                self.assertEqual(cmd[2:4], ["odex", app])
                self.assertEqual((cwd / direct).read_bytes(), full[:-1] + b"\x01")
                if cmd[4] == originals[first]:
                    why = "package delta digest mismatch"
                else:
                    self.assertEqual(cmd[4], originals[second])
                    body = (cwd / alias).read_bytes()
                    if body == ref:
                        why = "invalid shared LPD1 body"
                    else:
                        self.assertEqual(body, b"LPA1" + bytes.fromhex(second[1]))
                        why = "invalid LPD1 alias"
                observed.append(why)
                if defect == "writes":
                    cmd[-1].write_bytes(b"unexpected")
                return CompletedProcess(cmd, 0 if defect == "accepted" else 1, "",
                                        "unknown target or incompatible stock fingerprint" if defect == "wrong" else why)

            with patch.object(rebuild.subprocess, "run", side_effect=check):
                rebuild._verify_fast_damage("qemu", "lp-danpung", work, rows, originals)
            self.assertEqual((work / direct).read_bytes(), full)
            self.assertEqual((work / alias).read_bytes(), ref)
            self.assertCountEqual(observed, ["package delta digest mismatch", "invalid LPD1 alias",
                                             "invalid shared LPD1 body"])

    def test_distinguish_three_negative_cases_without_touching_inputs(self):
        self.exercise()

    def test_reject_wrong_reason_success_or_written_result(self):
        for wrong in ("wrong", "accepted", "writes"):
            with self.subTest(wrong=wrong), self.assertRaisesRegex(RuntimeError, "fast ARM"):
                self.exercise(wrong)

    def test_reject_missing_input(self):
        with self.assertRaisesRegex(RuntimeError, "inputs"):
            rebuild._verify_fast_damage(None, None, None, {("HKMC_GPM", "x"): ()}, {})
