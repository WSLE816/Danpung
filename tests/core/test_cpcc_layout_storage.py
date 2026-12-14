"""DCore로 공조 레이아웃·프리셋의 저장, 교체 및 설치 수명주기를 검사한다."""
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

        self.assertEqual(self.value("cc_layout"), "1")
        aa = self.root / "cc.layout"
        for value in ("7", "v2:compact:STEER_HEAT,FAN_SPEED:REAR_DEF", "v3:stepper:-:-", "v3:compact:-:-"):
            self.invoke("ctl", "cc-layout", value)
            self.assertEqual(self.value("cc_layout"), value)
            self.assertEqual(aa.read_bytes(), (value + "\n").encode())
        for bad in ("v2:stepper:-:-", "v2:stepper:AUTO:-", "v2:compact:POWER:-",
                    "v3:compact:POWER:-", "v3:compact:-:POWER",
                    "v3:stepper:POWER:POWER", "v3:compact:AC:-", "v3:stepper:AUTO:-"):
            self.invoke("ctl", "cc-layout", bad, success=False)
            self.assertEqual(self.value("cc_layout"), "v3:compact:-:-")

        for raw in (b"v2:compact:AUTOX:-\n", b"v2:compact:AUTO,AUTO:-\n",
                    b"v2:compact:AUTO,SMART_SEAT_DRV:VENT_DRV\n", b"v2:compact:AUTO:\n",
                    b"v2:compact:AUTO:-\nextra\n", b"v2:compact:AUTO:-\r",
                    b"v2:compact:AUTO,\xff:-\n", b"v2:compact:AUTO:-" + b"A" * 201):
            aa.write_bytes(raw)
            self.assertEqual(self.value("cc_layout"), "1", raw)
            self.invoke("ctl", "reconcile")
            self.assertEqual(aa.read_bytes(), raw)

        aa.write_bytes(b"v2:stepper:AUTO:-")
        aa.chmod(0o444)
        self.invoke("ctl", "reconcile")
        self.assertEqual(self.value("cc_layout"), "v3:stepper:-:-")
        self.assertEqual(aa.read_bytes(), b"v2:stepper:AUTO:-")
        self.assertFalse((self.root / "cc.layout.rollback").exists())

    def test_legacy_power_is_hidden_without_losing_fan_or_other_slots(self):
        for old, new in [
            ("v2:compact:POWER,FAN_SPEED:STEER_HEAT", "v2:compact:FAN_SPEED:STEER_HEAT"),
            ("v2:compact:POWER:-", "v3:compact:-:-"),
            ("v3:compact:-:POWER", "v3:compact:-:-"),
            ("v3:stepper:POWER:-", "v3:stepper:-:-"),
        ]:
            raw = (old + "\n").encode()
            layout = self.root / "cc.layout"
            layout.write_bytes(raw)
            self.assertEqual(self.value("cc_layout"), new)
            self.invoke("ctl", "reconcile")
            self.assertEqual(layout.read_bytes(), (new + "\n").encode())
            self.assertIn(raw, (self.root / "cc.layout.rollback").read_bytes())

    def test_aa_upgrade_retry_and_downgrade_keep_cp_files_identical(self):
        legacy = {
            "cc.layout": b"v2:compact:STEER_HEAT,AUTO,FAN_SPEED:REAR_DEF\r\n",
            "cc.preset.1": b"v2:stepper:AUTO:-\n",
            "cc.preset.2": b"v2:compact:AUTO:POWER\n",
            "cc.preset.3": b"v2:stepper:POWER,AUTO:-\n",
        }
        normalized = {
            "cc.layout": b"v2:compact:STEER_HEAT,FAN_SPEED:REAR_DEF\n",
            "cc.preset.1": b"v3:stepper:-:-\n",
            "cc.preset.2": b"v3:compact:-:-\n",
            "cc.preset.3": b"v3:stepper:-:-\n",
        }
        cp = {"cpcc.layout": b"v1:130975\n", "cpcc.preset.1": b"v1:0\n",
              "cpcc.preset.2": b"v1:17\n", "cpcc.preset.3": b"v1:4194303\n"}
        for name, value in (legacy | cp).items():
            (self.root / name).write_bytes(value)

        def verify(expected):
            for name, value in expected.items():
                self.assertEqual((self.root / name).read_bytes(), value, name)

        cp_inodes = {name: (self.root / name).stat().st_ino for name in cp}
        for name, value in normalized.items():
            self.assertEqual(self.value(name.replace(".", "_")), value.decode().strip())
        verify(legacy | cp)
        self.invoke("ctl", "reconcile")
        verify(normalized | cp)
        receipt = self.root / "cc.layout.rollback"
        original_receipt = receipt.read_bytes()
        self.assertEqual(receipt.stat().st_mode & 0o777, 0o600)
        self.assertEqual(original_receipt.count(b"\naa_layout="), 4)

        # A second install leaves the original downgrade receipt and all eight slots intact.
        self.invoke("ctl", "reconcile")
        verify(normalized | cp)
        self.assertEqual(receipt.read_bytes(), original_receipt)

        # Recreate a killed install with its staged settings and a mixture of legacy and replaced files.
        journal = self.root / "settings.txn"
        config = (self.root / "settings.conf").read_bytes()
        for name in ("settings.txn.new", "settings.txn.old"):
            (self.root / name).write_bytes(config)
        journal.write_bytes(b"op=set\nold_conf=present\n" + b"".join(
            row + b"\n" for row in original_receipt.splitlines() if row.startswith(b"aa_layout=")))
        (self.root / "cc.preset.2").write_bytes(legacy["cc.preset.2"])
        self.assertEqual(self.value("cc_preset_1"), "v3:stepper:-:-")
        verify(legacy | cp)
        self.assertFalse(list(self.root.glob("settings.txn*")))
        self.invoke("ctl", "reconcile")
        verify(normalized | cp)

        # Before downgrading, replay the durable receipt with new DCore. Later slot edits win.
        self.invoke("ctl", "cc-preset-save", "1", "v2:stepper:AC:-")
        self.invoke("ctl", "cc-preset-clear", "3")
        original = receipt.read_bytes()
        journal.write_bytes(original)
        journal.chmod(0o600)
        self.assertEqual(self.value("cc_preset_2"), "v3:compact:-:-")
        verify({"cc.layout": legacy["cc.layout"], "cc.preset.2": legacy["cc.preset.2"],
                "cc.preset.1": b"v2:stepper:AC:-\n"} | cp)
        self.assertFalse((self.root / "cc.preset.3").exists())
        self.assertFalse(journal.exists())
        self.assertEqual({name: (self.root / name).stat().st_ino for name in cp}, cp_inodes)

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

        link = self.root / "cc.preset.2"
        link.unlink()
        outside = self.root / "unmanaged"
        outside.write_bytes(b"v2:compact:AUTO:-\n")
        link.symlink_to(outside)
        missing = self.root / "cc.preset.3"
        missing.unlink()
        self.invoke("ctl", "reconcile")
        self.assertTrue(link.is_symlink())
        self.assertEqual(outside.read_bytes(), b"v2:compact:AUTO:-\n")
        self.assertFalse(missing.exists())
        self.assertEqual(self.value("cc_preset_2"), "")
        self.assertEqual(self.value("cc_preset_3"), "")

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

        # Recovery retains raw bytes while the active layout hides the legacy POWER widget.
        journal = self.root / "settings.txn"
        journal.write_bytes(b"op=defaults\ntouch_cc=1\nold_cc=v2:compact:POWER:-\n")
        (self.root / "settings.txn.new").write_bytes(b"ar_dist_m=450\n")
        self.assertEqual(self.value("cc_layout"), "v3:compact:-:-")
        self.assertFalse(journal.exists())
        self.assertEqual((self.root / "cc.layout").read_bytes(), b"v2:compact:POWER:-\n")
