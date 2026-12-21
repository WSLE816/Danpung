# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the read-only Native comparison using generated ARM files."""
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from tests.porting.test_d_native_elf import arm_image
from tools import native_sizes as ns


def archive(rows):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as out:
        for key, content in rows.items():
            out.writestr(key, content)
    return data.getvalue()


def digest(blob):
    return hashlib.sha256(blob).hexdigest()


def candidate(parts, **overrides):
    inner = archive(parts)
    receipt = dict(version="local", commit="test", package_variant="native", package_sha256=digest(inner),
                   members={name: digest(data) for name, data in parts.items()})
    receipt.update(overrides)
    return archive({"BUILD_RECEIPT.json": json.dumps(receipt), "packages/danpung.zip": inner})


class CompareSizes(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.a, self.b = (Path(folder.name, f"{n}.zip") for n in "ab")
        self.parts = {name if "/" in name else "files/lib/ab12a2de/" + name: arm_image()
                      for name in ns.PRODUCT_SIZE_LIMITS}
        self.a.write_bytes(candidate(self.parts))

    def test_compare_text_and_zero_fill(self):
        data = arm_image(code=b"\x70\x47")
        # p_memsz is independent from the bytes stored on disk.
        data[52 + 32 + 20] += 40
        self.parts["bin/DCore"] = data
        self.b.write_bytes(candidate(self.parts))
        report = ns.compare(self.a, self.b)
        self.assertEqual(set(report["delta"]), set(ns.PRODUCT_SIZE_LIMITS))
        self.assertEqual(report["delta"]["bin/DCore"],
                         dict(size=0, text=-2, rx=0, ro=0, writable=0, zero_fill=40, bss=0))
        self.assertIn("HKMC_DiPO", report["after"]["files"]["libDCarPlay.so"]["users"])
        self.assertIn(digest(self.a.read_bytes()), ns.markdown(report))
        self.assertIn(digest(self.b.read_bytes()), ns.markdown(report))
        self.assertEqual(sorted(self.a.parent.iterdir()), [self.a, self.b])

    def test_disagreeing_receipt(self):
        for override in (dict(package_variant="fast"), dict(package_sha256="0" * 64),
                         dict(members={}), dict(members=[]), dict(commit="")):
            with self.subTest(override=override), self.assertRaises(ValueError):
                self.b.write_bytes(candidate(self.parts, **override))
                ns.inspect(self.b)

    def test_missing_or_wrong_library(self):
        key = "files/lib/ab12a2de/libDCarPlay.so"
        for variant in ("missing", "bad-magic", "truncated", "duplicate", "wrong-path"):
            parts = self.parts.copy()
            original = parts.pop(key)
            if variant == "duplicate":
                parts[key] = original
                parts[key.replace("ab12a2de", "feedf00d")] = original
            if variant == "wrong-path":
                parts[key.replace("ab12a2de", "..")] = original
            if variant in ("bad-magic", "truncated"):
                parts[key] = b"wrong" if variant == "bad-magic" else original[:120]
            with self.subTest(variant=variant), self.assertRaises(ValueError):
                self.b.write_bytes(candidate(parts))
                ns.inspect(self.b)

    def test_invalid_loads(self):
        for flags in (4, 7):
            data = arm_image()
            data[52 + 24] = flags
            with self.subTest(flags=flags), self.assertRaises(ValueError):
                ns.layout("libDAA.so", data)


if __name__ == "__main__":
    unittest.main()
