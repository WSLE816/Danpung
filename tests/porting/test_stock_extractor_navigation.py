"""Exercise the exact Stock Extractor shell body with isolated mock mounts."""
from __future__ import annotations

import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
KIT = ROOT / "packaging" / "stock-extract"
LIBS = ("libExSLNavi.so", "libExSLAndroidJNI.so")
LOCATIONS = {
    "app-bin": "data/data/com.mnsoft.navi/BIN",
    "system-lib": "system/lib",
    "navi-G40": "storage/navi/navi/BIN/G40",
    "navi-G45": "storage/navi/navi/BIN/G45",
    "navi2-G40": "storage/navi2/navi/BIN/G40",
    "navi2-G45": "storage/navi2/navi/BIN/G45",
}


def elf(marker: str) -> bytes:
    # A minimally shaped ARM DSO, never executed by the mock or the extractor.
    return (b"\x7fELF\x01\x01\x01" + bytes(9) + struct.pack("<HHI", 3, 40, 1)
            + bytes(28) + marker.encode())


class StockNavigationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cached = Path.home() / ".cache/danpung/privacy-mksh-R43/mksh"
        cls.shell = os.environ.get("MKSH") or (str(cached) if cached.is_file() else shutil.which("mksh"))
        if os.name != "posix" or not cls.shell:
            raise unittest.SkipTest("requires Linux mksh")
        cls.source = (KIT / "NEMESIS.sh").read_text(encoding="utf-8")
        subprocess.run([cls.shell, "-n"], input=cls.source.encode(), check=True, timeout=5)

    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="stock-nav-")
        self.addCleanup(directory.cleanup)
        self.base = Path(directory.name)
        self.usb = self.base / "usb"
        self.usb.mkdir()
        self.out = self.usb / "DANPUNG-STOCK"
        self.mounts = self.base / "mounts"
        self.mounts.write_bytes(b"")
        self.marker = self.usb / "DANPUNG-STOCK-EXTRACT"
        self.marker.write_bytes((KIT / self.marker.name).read_bytes())
        self.script = self.usb / "NEMESIS.sh"
        self.ordinary = [
            "app/HKMC_GPM.apk", "app/HKMC_GPM.odex", "framework/services.odex",
            "onebin/neev_kr/featurexml.cfg", "etc/permissions/com.hkmc.software.wifi.module.xml",
            "lib/libc.so", "lib/libCarPlayCore.so", "framework/com.broadcom.bt.jar", "build.prop",
        ]
        for name in self.ordinary:
            self.write("system/" + name, name.encode())

    def write(self, rel, data):
        path = self.base / rel
        path.parent.mkdir(exist_ok=True, parents=True)
        path.write_bytes(data)
        return path

    def extract(self, expect=0, extra=""):
        s = self.source
        start = next(line for line in s.splitlines() if line.startswith("export PATH="))
        s = s.replace(start, 'export PATH=/usr/bin:/bin\nsync() { :; }\n'
                            'getprop() { print -r -- 1; }\n' + extra)
        for assignment, path in [("SYS_ROOT", "system"), ("EX_NEMESIS", "nemesis"),
                                 ("EX_AM", "am"), ("EX_USB_ROOTS", "usb")]:
            line = next(line for line in s.splitlines() if line.startswith(assignment + "="))
            s = s.replace(line, f'{assignment}="$MOCK_ROOT/{path}"')
        for prefix in ("/data/data/com.mnsoft.navi/BIN", "/storage/navi/", "/storage/navi2/", "/proc/mounts"):
            s = s.replace(prefix, "$MOCK_ROOT" + ("/mounts" if prefix == "/proc/mounts" else prefix))
        self.script.write_bytes(s.encode())
        run = subprocess.run([self.shell, str(self.script)], capture_output=True,
                             env={"MOCK_ROOT": str(self.base), "LC_ALL": "C"}, timeout=10)
        self.assertEqual(run.returncode, expect, (run.stdout[-300:], run.stderr[-500:]))

    def stock(self):
        return {p.relative_to(self.out / "system").as_posix(): p.read_bytes()
                for p in (self.out / "system").rglob("*") if p.is_file()}

    def extras(self):
        return {p.relative_to(self.out / "stock-extras").as_posix(): p.read_bytes()
                for p in (self.out / "stock-extras").rglob("*") if p.is_file()}

    def test_exact_locations_and_distinct_outputs(self):
        expected = {}
        for label, location in LOCATIONS.items():
            for lib in LIBS:
                name = f"{label}/{lib}"
                expected[name] = elf(name)
                self.write(f"{location}/{lib}", expected[name])
            for extra in ("enc_libExSLNavi.so", "libgnustl_shared.so", "history.db", "private.txt"):
                self.write(f"{location}/{extra}", elf("NEVER_EXPORT"))
        self.write(f"data/data/com.mnsoft.navi/UserData/{LIBS[0]}", elf("NEVER_EXPORT"))
        self.write(f"storage/navi/navi/BIN/G41/{LIBS[1]}", elf("NEVER_EXPORT"))
        self.write("system/lib/libother.so", elf("NEVER_EXPORT"))
        self.extract()
        self.assertEqual(self.extras(), expected)
        self.assertEqual(self.stock(), {n: n.encode() for n in self.ordinary})
        self.assertIn("navigation ok=12 absent=0 fail=0", (self.out / "collected.txt").read_text())
        self.assertFalse(list(self.out.rglob(".elf-*")))
        for p in self.out.rglob("*"):
            if p.is_file():
                self.assertNotIn(b"NEVER_EXPORT", p.read_bytes())

    def test_no_extras_does_not_break_the_existing_profile(self):
        self.extract()
        self.assertEqual(self.extras(), {})
        self.assertEqual(self.stock(), {n: n.encode() for n in self.ordinary})
        self.assertIn("navigation ok=0 absent=12 fail=0", (self.out / "collected.txt").read_text())

    def test_unsafe_sources_and_invalid_headers(self):
        leak = self.write("elsewhere/" + LIBS[0], elf("not an authorized source"))
        leaf = self.base / LOCATIONS["app-bin"] / LIBS[0]
        leaf.parent.mkdir(parents=True)
        leaf.symlink_to(leak)
        os.mkfifo(leaf.with_name(LIBS[1]))
        (self.base / "storage/navi").mkdir(parents=True)
        (self.base / "storage/navi/navi").symlink_to(self.base / "elsewhere", target_is_directory=True)
        self.write("elsewhere/BIN/G40/" + LIBS[0], elf("not an authorized source"))
        self.write("system/lib/" + LIBS[0], b"\x7fELF")
        self.write("system/lib/" + LIBS[1], bytes(4096))
        for name, at, value in [(LIBS[0], 16, 2), (LIBS[1], 18, 3)]:
            malformed = bytearray(elf("not an ARM DSO"))
            malformed[at] = value
            self.write(LOCATIONS["navi2-G40"] + "/" + name, malformed)
        path = self.write(LOCATIONS["navi2-G45"] + "/" + LIBS[0], elf("oversize"))
        with path.open("r+b") as fd:
            fd.truncate(134217729)
        self.write(LOCATIONS["navi2-G45"] + "/" + LIBS[1], elf("last file"))
        self.extract(1)
        self.assertEqual(self.extras(), {"navi2-G45/" + LIBS[1]: elf("last file")})
        self.assertIn("navigation ok=1 absent=0 fail=11", (self.out / "collected.txt").read_text())
        self.assertEqual(self.stock(), {n: n.encode() for n in self.ordinary})

    def test_existing_output_is_neither_overwritten_nor_reused(self):
        old = self.write("usb/DANPUNG-STOCK/stock-extras/app-bin/" + LIBS[0], b"previous")
        log = self.write("other", b"do not touch")
        (self.out / "RESULT_KO.txt").symlink_to(log)
        self.extract(1)
        self.assertEqual(old.read_bytes(), b"previous")
        self.assertEqual(log.read_bytes(), b"do not touch")
        self.assertFalse((self.out / "collected.txt").exists())

    def test_output_root_link_is_rejected(self):
        other = self.base / "elsewhere"
        other.mkdir()
        self.out.symlink_to(other, target_is_directory=True)
        self.extract(1)
        self.assertFalse(list(other.iterdir()))

    def test_active_patch_prevents_all_copying(self):
        self.write(LOCATIONS["app-bin"] + "/" + LIBS[0], elf("cannot collect"))
        self.mounts.write_text("device /system/app/HKMC_GPM.apk ext4 ro 0 0\n")
        self.extract(1)
        self.assertFalse((self.out / "system").exists())
        self.assertFalse((self.out / "stock-extras").exists())

    def test_bad_marker_prevents_writes(self):
        self.marker.write_bytes(b"not authorized\n")
        self.extract(1)
        self.assertFalse(self.out.exists())

    def test_failed_final_compare_leaves_no_partial_dso(self):
        self.write(LOCATIONS["app-bin"] + "/" + LIBS[0], elf("changed"))
        self.extract(1, 'cmp() { case "$2" in *.part) return 1;; esac; command cmp "$@"; }')
        self.assertFalse(self.extras())
        self.assertIn("navigation ok=0 absent=11 fail=1", (self.out / "collected.txt").read_text())


if __name__ == "__main__":
    unittest.main()
