"""출고 ARM DCore로 공조 레이아웃·프리셋의 저장, 교체 및 설치 수명주기를 검사한다."""
import os
import subprocess
import unittest

from tests.core import test_f11_prop_name_31char_writes as f11


@unittest.skipUnless(os.name == "posix", "DCore의 Linux 파일 권한·링크 검증 필요")
class CarPlayLayoutStorageTest(unittest.TestCase):
    def setUp(self):
        f11.PropNameWritesTest.setUpClass()
        self.fixture = f11.PropNameWritesTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.root = self.fixture.conf

    def invoke(self, *args, success=True):
        result = subprocess.run([*self.fixture.native_cmd, *args], env=self.fixture.env,
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode == 0, success, (args, result.stdout, result.stderr))
        return result.stdout

    def value(self, key):
        return dict(line.split("=", 1) for line in self.invoke("ctl", "ui-state").splitlines() if "=" in line)[key]

    def test_canonical_file_replacement_and_fallback(self):
        self.assertEqual(self.value("cpcc_layout"), "v1:131071")
        for spec in ("v1:0", "v1:1", "v1:131071", "v1:4194303", "v1:130975"):
            self.invoke("ctl", "cpcc-layout", spec)
            self.assertEqual(self.value("cpcc_layout"), spec)
        for bad in ("v2:0", "v1:01", "v1:-1", "v1:0\n2", "v1:4194304", "v1:99999999", "v1:1+1"):
            self.invoke("ctl", "cpcc-layout", bad, success=False)
        self.assertEqual(self.value("cpcc_layout"), "v1:130975")
        layout = self.root / "cpcc.layout"
        layout.write_text("v1:15\n0\n")
        self.assertEqual(self.value("cpcc_layout"), "v1:131071")
        self.invoke("ctl", "defaults")
        self.assertFalse(layout.exists())
        target = self.root / "protected"
        target.write_text("v1:7\n")
        layout.symlink_to(target)
        self.assertEqual(self.value("cpcc_layout"), "v1:131071")
        self.invoke("ctl", "cpcc-layout", "v1:3", success=False)
        self.assertEqual(target.read_text(), "v1:7\n")

    def test_six_slots_round_trip_isolation_atomicity_and_links(self):
        for kind, values in (("cc", ["1", "6", "v2:stepper:HEAT_DRV:VENT_PASS"]),
                             ("cpcc", ["v1:0", "v1:17", "v1:4194303"])):
            save, clear = kind + "-preset-save", kind + "-preset-clear"
            for i, value in enumerate(values, 1):
                key = f"{kind}_preset_{i}"
                self.assertEqual(self.value(key), "")
                self.invoke("ctl", save, str(i), value)
                self.assertEqual(self.value(key), value)
                self.assertEqual((self.root / f"{kind}.preset.{i}").stat().st_mode & 0o777, 0o644)
            for bad in ("../bad", "4", "01", "0", "a", "-1"):
                self.invoke("ctl", save, bad, values[0], success=False)
            self.invoke("ctl", save, "1", "junk", success=False)
            self.assertEqual(self.value(kind + "_preset_1"), values[0])
            self.invoke("ctl", save, "1", values[2])
            self.assertEqual(self.value(kind + "_preset_1"), values[2])
            self.invoke("ctl", clear, "2")
            self.assertEqual(self.value(kind + "_preset_2"), "")
            f = self.root / f"{kind}.preset.2"
            f.symlink_to(self.root / f"{kind}.preset.1")
            self.invoke("ctl", save, "2", values[0], success=False)
            self.invoke("ctl", clear, "2", success=False)
            self.assertEqual(self.value(kind + "_preset_2"), "")
            f.unlink()
            f.write_text(values[1] + "\nextra")
            self.assertEqual(self.value(kind + "_preset_2"), "")
            self.assertEqual(self.value(kind + "_preset_3"), values[2])
        self.assertFalse((self.root / "cc.layout").exists())
        self.assertFalse((self.root / "cpcc.layout").exists())

    def test_defaults_update_and_removal_preserve_regular_slots(self):
        values = (("cc", "6"), ("cpcc", "v1:0"))
        for kind, value in values:
            for i in (1, 2, 3):
                self.invoke("ctl", kind + "-preset-save", str(i), value)
            self.invoke("ctl", kind + "-layout", value)
        self.invoke("ctl", "defaults")
        for kind, _ in values:
            self.assertFalse((self.root / (kind + ".layout")).exists())
        unsafe = self.root / "cc.layout"
        unsafe.symlink_to(self.root / "cc.preset.1")
        self.invoke("hook", "preun", "--update")
        self.assertTrue(unsafe.is_symlink())
        self.invoke("hook", "preun")
        self.assertFalse(unsafe.is_symlink())
        for kind, value in values:
            for i in (1, 2, 3):
                self.assertEqual((self.root / f"{kind}.preset.{i}").read_text(), value + "\n")
