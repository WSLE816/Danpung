"""Stock-only Fast coverage, with no dependency on private vehicle files."""
from pathlib import Path
import json
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
try:
    import fast_coverage as coverage
finally:
    sys.path.pop(0)


class FastCoverageTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.stock = Path(work.name) / "private-test-serial"
        self.product = "AX1.KOR.0000.V039.001.260902"
        self.props()
        for item in coverage._framework_files():
            self.put("framework/" + item, b"present")
        profiles = coverage._profiles()
        self.profiles = profiles
        for name in profiles["ax1"]["stock"]:
            material = name.encode()
            self.put(name, material)
            profiles["ax1"]["stock"][name] = coverage.identity(material)
        self.app = coverage.fmt.PORTER_APPS[0]
        fake = patch.object(coverage, "_profiles", return_value=profiles)
        fake.start()
        self.addCleanup(fake.stop)

    def put(self, name, data):
        path = self.stock / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)

    def props(self, model="ax1_kr", product=None):
        self.put("build.prop", (f"ro.build.product={product or self.product}\n"
                                f"ro.mobis.targetdir={model}\n").encode())

    def test_registered_and_missing_framework(self):
        complete = coverage.report(self.stock)
        self.assertEqual(complete["status"], "fast_profile_match")
        self.assertEqual(complete["registered_profile"], "ax1")
        self.assertEqual(complete["odex_matches"], 7)
        self.assertEqual(complete["apk_pair_matches"], 7)
        self.assertIsNone(complete["v040_inputs_match"])
        self.put("framework/core.odex", b"")
        missing = coverage.report(self.stock)
        self.assertEqual(missing["framework_missing"], ["core.odex"])
        self.assertEqual(missing["status"], "incomplete_stock")

    def test_unsupported_and_ambiguous_identity(self):
        self.assertEqual(coverage.report(self.stock, model="nx4_kr")["status"], "identity_conflict")
        self.props("nx4_kr")
        self.assertEqual(coverage.report(self.stock)["status"], "unsupported")
        for change in ("V038", "V041"):
            self.props(product=self.product.replace("V039", change))
            self.assertEqual(coverage.report(self.stock)["status"], "unsupported")
        self.props("other_kr", self.product.replace("AX1", "HYUNDAI"))
        self.assertEqual(coverage.report(self.stock)["status"], "unsupported")
        self.props("")
        self.assertEqual(coverage.report(self.stock)["status"], "fast_profile_match")
        self.put("onebin/nx4_kr/featurexml.cfg", b"alternate")
        self.assertEqual(coverage.report(self.stock)["status"], "identity_conflict")
        self.assertEqual(coverage.report(self.stock, model="/system/onebin/ax1_kr/")["status"], "fast_profile_match")

    def test_shared_v040_image_requires_pinned_inputs_and_exact_active_product(self):
        direct = "CEEV.KOR.0000.V040.001.261103"
        image = direct.replace("CEEV", "ECOHMCSE")
        self.props("ceev_kr", image)
        with patch.object(coverage, "_v040_match", return_value=False):
            self.assertEqual(coverage.report(self.stock, direct)["status"], "identity_conflict")
        with patch.object(coverage, "_v040_match", return_value=True):
            self.assertEqual(coverage.report(self.stock, direct)["registered_profile"], "ceev040")
            for bad in ("NEEV" + direct[4:], direct.replace("0000", "S5W_M"), direct[:-1] + "4"):
                self.assertEqual(coverage.report(self.stock, bad)["status"], "identity_conflict")
            self.assertEqual(coverage.report(self.stock, direct, "cvev_kr")["status"], "identity_conflict")
            self.props("cvev_kr", image)
            self.assertEqual(coverage.report(self.stock, direct)["status"], "identity_conflict")

    def test_unregistered_even_with_seven_matching_pairs(self):
        self.props("other_kr", self.product.replace("AX1", "OTHER"))
        self.put("onebin/other_kr/featurexml.cfg", b"onebin/ax1_kr/featurexml.cfg")
        result = coverage.report(self.stock)
        self.assertEqual(result["status"], "universal_candidate")
        self.assertEqual(result["odex_matches"], 7)
        self.assertEqual(result["common_app_profiles"], ["ax1"])
        self.assertIsNone(result["registered_profile"])

    def test_partial_and_mixed_app_sets(self):
        name = f"app/{self.app}.odex"
        self.put(name, b"new")
        result = coverage.report(self.stock)
        self.assertEqual(result["status"], "universal_candidate")
        self.assertEqual(result["odex_matches"], 6)
        self.profiles["nx4"]["stock"][name] = coverage.identity(b"new")
        mixed = coverage.report(self.stock)
        self.assertEqual(mixed["odex_matches"], 7)
        self.assertEqual(mixed["apk_pair_matches"], 6)
        apk = f"app/{self.app}.apk"
        self.profiles["nx4"]["stock"][apk] = self.profiles["ax1"]["stock"][apk]
        paired = coverage.report(self.stock)
        self.assertEqual(paired["apk_pair_matches"], 7)
        self.assertEqual(paired["common_app_profiles"], [])
        self.assertEqual(paired["status"], "universal_candidate")

    def test_native_or_configuration_change_requires_review(self):
        for name in ("lib/libCarPlayCore.so", "onebin/ax1_kr/featurexml.cfg",
                     "etc/permissions/com.hkmc.software.wifi.module.xml"):
            with self.subTest(name=name):
                self.put(name, b"different")
                result = coverage.report(self.stock)
                self.assertEqual(result["status"], "universal_candidate")
                self.assertFalse(result["registered_stock_match"])
                self.put(name, name.encode())

    def test_v040_requires_additional_inputs(self):
        self.props(product="AX1.KOR.0000.V040.001.261103")
        self.profiles["ax1040"]["stock"] = self.profiles["ax1"]["stock"]
        result = coverage.report(self.stock)
        self.assertTrue(result["registered_stock_match"])
        self.assertFalse(result["v040_inputs_match"])
        self.assertEqual(result["status"], "universal_candidate")

    def test_cli_deterministic_private_and_read_only(self):
        self.props("sentinel_kr", self.product.replace("AX1", "SENTINEL"))
        self.put("onebin/sentinel_kr/featurexml.cfg", b"private-data")
        args = [sys.executable, "-I", "-B", str(ROOT / "tools/vehicle_port.py"),
                "fast-coverage", "--stock", str(self.stock), "--json"]
        def snapshot():
            return {p: (p.stat().st_mtime_ns, p.read_bytes()) for p in self.stock.rglob("*") if p.is_file()}
        before = snapshot()
        raw = subprocess.check_output(args)
        self.assertEqual(raw, subprocess.check_output(args))
        self.assertEqual(snapshot(), before)
        for secret in (b"private", b"sentinel", self.stock.name.encode()):
            self.assertNotIn(secret, raw.lower())
        result = json.loads(raw)
        self.assertEqual(result["odex_matches"], 0)
        self.assertEqual(result["status"], "universal_candidate")


if __name__ == "__main__":
    unittest.main()
