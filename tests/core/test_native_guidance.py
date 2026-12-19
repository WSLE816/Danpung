# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the actual ARM DCore command surface inside the disposable controller fixture."""
from pathlib import Path
import hashlib
import io
import json
import os
import sys
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core import test_dpctl_parity as ctl  # noqa: E402
from tests.core import test_guidance_filter as corpus  # noqa: E402


@unittest.skipUnless(sys.platform == "linux" and os.getenv("DANPUNG_DCORE_BIN"),
                     "requires ARM DCore, Linux user namespaces and QEMU")
class NativeGuidance(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        ctl.DCoreParity.setUpClass()
        cls.addClassCleanup(ctl.DCoreParity.doClassCleanups)
        binary = Path(ctl.DCoreParity.arm[-1]).read_bytes()
        expected = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())["d-native/bin/DCore"]
        if hashlib.sha256(binary).hexdigest() != expected:
            raise AssertionError("unbound DCore")
        if archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
            with zipfile.ZipFile(archive) as f, zipfile.ZipFile(io.BytesIO(f.read("packages/danpung.zip"))) as payload:
                if payload.read("bin/DCore") != binary:
                    raise AssertionError("DCore differs from the archive")

    def setUp(self):
        self.unit = ctl.DCoreParity()
        self.f = self.enterContext(ctl.fixture())
        self.prop = self.f.live
        self.build = self.f.manager.parent / "BUILD"
        self.version = json.loads((ROOT / "toolchain/manager/release.json").read_bytes())["versionName"]
        self.label = f"danpung-{self.version}"
        self.revisions = " ".join(f"{name}=" + "a" * 40 for name in ("commit", "product_commit", "test_commit"))
        self.build.write_text(f"{self.label} variant=native tier=fast-test native_test=1\n{self.revisions}\n")
        self.call("defaults")

    def call(self, command, success=True):
        result = self.unit.invoke(self.f, command.split(), True)
        text = result.stdout.decode()
        self.assertEqual(result.returncode == 0, success, (command.split()[0], result.returncode, text[:150]))
        return text

    def state(self):
        lines = self.call("ui-state").splitlines()
        return dict(row.split("=", 1) for row in lines if "=" in row)

    def park(self):
        service = self.f.root / "system/bin/service"
        service.parent.mkdir(parents=True, exist_ok=True)
        service.write_text("""#!/bin/sh
case "$*" in
list) echo '1 com.hkmc.micom.system: [com.hkmc.micom.ISystemService]' ;;
'call com.hkmc.micom.system 36') echo 'Result: Parcel(00000000 00000001)' ;;
'call com.hkmc.micom.system 33') echo 'Result: Parcel(00000000 00000000)' ;;
*) exit 1 ;;
esac
""")
        service.chmod(0o755)
        (self.prop / "sys.danpung.accstop").write_text("0")

    def test_fields_and_release_identity(self):
        expected = {"nav_filter": "on", "nav_slot": "2", "nav_revision": "1", "boot_confirm": "off",
                    "boot_notice": "off", "build": self.label, "build_tier": "fast-test",
                    "aa_stock_lanes": "off", "warn_guard": "on", "arrival_hold": "off", "aa_roundabout": "auto"}
        current = self.state()
        self.assertEqual(current["nav_preview"], self.call("nav-list").splitlines()[1].split()[-1])
        self.assertEqual({key: current[key] for key in expected}, expected)
        for key, value in [("aa_stock_lanes", "estimate"), ("aa_roundabout", "cw"),
                           ("warn_guard", "off"), ("arrival_hold", "on"), ("boot_confirm", "on")]:
            self.call(f"set {key} {value}")
            expected[key] = value
        expected["boot_notice"] = "waiting"
        self.call("nav-off")
        expected.update(nav_filter="off", nav_slot="0", nav_revision="0")
        current = self.state()
        self.assertNotIn("nav_preview", current)
        self.assertEqual({key: current[key] for key in expected}, expected)
        for cmd in ["set aa_roundabout auto1", "set aa_stock_lanes 2", "set boot_confirm true",
                    "set warn_guard 0", "nav-set 27 invalid", "nav-list extra", "nav-edit"]:
            self.call(cmd, False)
        self.build.write_text(f"{self.label} variant=native tier=official-release\n{self.revisions}\n")
        self.assertEqual(self.state()["build_tier"], "official-release")
        self.build.write_text(self.build.read_text() + "tier=fast-test\n")
        self.assertEqual(self.state()["build_tier"], "unknown")
        self.call("defaults")
        self.assertEqual(self.state()["nav_slot"], "2")
        self.assertEqual(self.state()["boot_confirm"], "off")

    def usb(self):
        (self.f.root / "proc/self").mkdir(exist_ok=True)
        folder = self.f.root / "storage/usb0/DANPUNG/FILTERS"
        folder.mkdir(parents=True)
        (self.f.root / "proc/mounts").write_text("/dev/block/usb /storage/usb0 vfat rw 0 0\n")
        info = self.f.root / "proc/self/mountinfo"
        info.write_text("120 2 8:1 / /storage/usb0 rw - vfat /dev/usb rw\n")
        return folder, info

    def test_kitkat_usb_agreement_with_pc(self):
        self.park()
        folder, _ = self.usb()
        original = self.call("nav-list")
        examples = list(corpus.cases())
        accepted = rejected = 0
        for start in range(0, len(examples), 24):
            batch = examples[start:start + 24]
            for i, data in enumerate(batch):
                (folder / f"case-{i:02}.toml").write_bytes(data)
            rows = self.call("nav-scan").splitlines()
            self.assertEqual(len(rows), len(batch) + 3)
            self.assertEqual((rows[0], rows[-1]), ("nav=1", "end=ok"))
            for i, (data, row) in enumerate(zip(batch, rows[2:-1])):
                fields = row.split()
                self.assertEqual(fields[1], str(i + 1))
                with self.subTest(case=start + i):
                    try:
                        config = corpus.tool.parse(data)
                    except ValueError as reason:
                        self.assertEqual((fields[0], fields[3]), ("invalid", str(reason)))
                        rejected += 1
                    else:
                        self.assertEqual(fields[0], "usb")
                        self.assertEqual(bytes.fromhex(fields[3]).decode("utf-8"), config["name"])
                        self.assertEqual(fields[4], corpus.tool.vector(config))
                        accepted += 1
                (folder / f"case-{i:02}.toml").unlink()
        self.assertGreater(accepted, 40)
        self.assertGreater(rejected, 75)
        self.assertEqual(self.call("nav-list"), original)

    def test_common_tunnel_is_independent_of_filter_and_old_usb(self):
        self.park()
        listing = self.call("nav-list")
        base = listing.splitlines()[1].split()[-1]
        self.assertEqual(len(base.split(",")), 13)
        for pair in ("120", "601,5", "120,11", "0,0,1", "180,8"):
            self.call(f"nav-save 0 0 74657374 {base},{pair}", False)
        self.assertEqual(listing, self.call("nav-list"))
        expected = dict(tunnel_guide="on")
        for k, v in expected.items():
            self.call(f"set {k} {v}")
        self.call("set tunnel_guide 1", False)
        for k, v in (("tunnel_max_s", "180"), ("tunnel_exit_s", "8")):
            self.call(f"set {k} {v}")
            self.assertNotIn(k, self.state())
        self.call("nav-off")
        self.assertEqual(self.state()["nav_filter"], "off")
        folder, _ = self.usb()
        legacy = corpus.B + b"\n[tunnel]\nmax_s = 0\nexit_s = 2\n"
        (folder / "r5.toml").write_bytes(legacy)
        lines = self.call("nav-scan").splitlines()
        scan = lines[2].split()
        self.assertEqual(scan[-1], base)
        self.call(f"nav-import 1 {scan[2]} 0 0 636f7079")
        row = self.call("nav-list").splitlines()[-2].split()
        self.call(f"nav-set 3 {row[3]}")
        self.assertEqual((self.prop / "sys.danpung.nav").read_text().strip(), f"1.{row[3][:16]}.{base}")
        self.call(f"nav-export 3 {row[3]} {lines[1].split()[1]}")
        self.assertEqual((folder / "r5.toml").read_bytes(), legacy)
        [written] = [p for p in folder.glob("*.toml") if p.name != "r5.toml"]
        self.assertNotIn(b"[tunnel]", written.read_bytes())
        ui = self.state()
        self.assertEqual({k:ui[k] for k in expected}, expected)

    def test_usb_limits_and_untrusted_entries(self):
        self.park()
        folder, _ = self.usb()
        source = self.f.root / "outside.toml"
        source.write_bytes(corpus.A)
        (folder / "01.toml").symlink_to(source)
        (folder / "02.toml").hardlink_to(source)
        (folder / "03.toml").mkdir()
        (folder / "04.toml").write_bytes(corpus.B)
        (folder / ".ignore.toml").write_bytes(corpus.A)
        rows = self.call("nav-scan").splitlines()[2:-1]
        self.assertEqual([row.split()[0] for row in rows], ["invalid"] * 3 + ["usb"])
        token = rows[-1].split()[2]
        original = self.call("nav-list")
        (folder / "04.toml").write_bytes(corpus.A)
        self.assertIn("naverr=changed", self.call(f"nav-import 4 {token} 0 0 54657374", False))
        for n in range(5, 26):
            (folder / f"{n:02}.toml").write_bytes(corpus.B)
        self.assertIn("naverr=usb", self.call("nav-scan", False))
        self.assertEqual(source.read_bytes(), corpus.A)
        self.assertEqual(self.call("nav-list"), original)

    def test_storage_policy_and_usb(self):
        self.assertIn("naverr=park", self.call("nav-scan", False))
        self.park()
        settings = self.f.conf / "nav.active"
        system = self.prop / "sys.danpung.nav"
        self.assertIn("parked", self.call("nav-edit"))
        listing = self.call("nav-list")
        self.assertTrue(listing.startswith("nav=1\nactive 2 1 ") and listing.endswith("end=ok\n"))
        vector = listing.splitlines()[2].split()[-1]
        name = "City #1".encode().hex()
        digest = self.call(f"nav-save 0 0 {name} {vector}").splitlines()[1].split()[3]
        self.assertEqual(self.state()["nav_slot"], "2")
        self.call(f"nav-set 3 {digest}")
        snapshot = (settings.read_bytes(), system.read_bytes())
        self.assertEqual(self.state()["nav_slot"], "3")
        self.assertEqual(self.state()["nav_preview"], vector)
        self.call(f"nav-save 3 {digest} 4e6577 {listing.splitlines()[3].split()[-1]}")
        self.assertEqual(self.state()["nav_preview"], vector)
        self.call(f"nav-set 3 {digest}", False)
        self.assertEqual((settings.read_bytes(), system.read_bytes()), snapshot)
        folder, info = self.usb()
        data = (ROOT / "src/d-native/schema/guidance/preset-1.toml").read_bytes()
        (folder / "test.toml").write_bytes(data)
        scan = self.call("nav-scan").splitlines()
        device = scan[1].split()[1]
        source = scan[2].split()[2]
        self.call(f"nav-import 1 {source} 0 0 436f7079")
        row = self.call("nav-list").splitlines()[-2].split()
        self.assertEqual(row[1], "4")
        self.call(f"nav-export 4 {row[3]} {device}")
        self.assertIn(b'name = "Copy"', (folder / "route-04-01.toml").read_bytes())
        info.write_text("125 2 8:1 / /storage/usb0 rw - vfat /dev/usb rw\n")
        self.assertIn("changed", self.call(f"nav-import 1 {source} 0 0 436f707932", False))
        (self.prop / "sys.danpung.accstop").write_text("1")
        self.assertIn("park", self.call(f"nav-set 4 {row[3]}", False))
        self.assertEqual((settings.read_bytes(), system.read_bytes()), snapshot)
        self.call("nav-off")
        self.assertEqual(system.read_bytes(), b"")


if __name__ == "__main__":
    unittest.main()
