"""Decode the standard and themed catalogs and /info overlays from the production Rust host ABI."""
import plistlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host
from tools.build import ROOT, compile_java, jdk


@unittest.skipUnless(sys.platform.startswith("linux"), "CarPlay host ABI requires Linux")
class CarPlayDisplayModes(unittest.TestCase):
    def test_publication_tags_the_selected_policy_and_bench_override(self):
        sdk = Path(os.environ.get("DANPUNG_ANDROID_JAR") or Path.home() / ".cache/danpung/android/android.jar")
        if not sdk.is_file():
            self.skipTest("CarPlay writer requires the API 18 SDK")
        with tempfile.TemporaryDirectory() as work:
            classes = Path(work) / "classes"
            inputs = list((ROOT / "src/kr-cpclimate/java").rglob("*.java"))
            inputs.extend((ROOT / "src/kr-cptheme/java").rglob("*.java"))
            inputs.extend([ROOT / "tests/lanes/stubs/android/os/Process.java",
                           ROOT / "tests/climate/stubs/android/os/SystemProperties.java",
                           ROOT / "tests/climate/AppearanceRecordTest.java"])
            compile_java(inputs, classes, [sdk])
            cp = os.pathsep.join([str(classes), str(sdk)])
            subprocess.run([jdk("java"), "-cp", cp, "kr.danpung.cpc.AppearanceRecordTest"],
                           cwd=work, timeout=30, check=True)

    def test_display_identity_and_climate_catalog_in_each_mode(self):
        stock = {"displays": [{"uuid": "Stock_Main", "widthPixels": 1920, "heightPixels": 720}]}
        with tempfile.TemporaryDirectory() as work:
            probe = Path(work) / "appearance"
            compile_host(Path(__file__).with_name("cp_appearance_native.c"), probe)
            for mode in (1, 2):
                with self.subTest(mode=mode):
                    patch = plistlib.loads(subprocess.check_output(
                        [probe, "overlay", "1", "1", str(mode)], input=plistlib.dumps(stock, fmt=plistlib.FMT_BINARY)))
                    self.assertIn("enhancedRequestCarUI", patch["extendedFeatures"])
                    self.assertFalse(patch["nightMode"])
                    main = patch["displays"][0]
                    self.assertEqual((main["mapAppearanceMode"], main["mapAppearanceSetting"]), (0, 1))
                    # 0.9.7-r4: wide Dock::Auto S1/S2 pairs SETUP VIEW_AREAS (approved 15/5) with a bottom
                    # status-bar viewArea (edge=1), restoring the 0.9.7-r1 contract (field -6753 regression).
                    self.assertEqual([a["viewAreaStatusBarEdge"] for a in main["viewAreas"]], [1])
                    self.assertEqual(main["features"] & 2, 2)
                    # S1 no longer adds the assetless Cluster_Display-panel; only S2 adds the themed cluster panel.
                    self.assertEqual(len(patch["displayPanels"]), 2 if mode == 2 else 1)
                    self.assertNotIn("Cluster_Display-panel", [p.get("uid") for p in patch["displayPanels"]])
                    catalog = plistlib.loads(subprocess.check_output([probe, "catalog", str(mode)]))
                    accessories = {a["iid"]: a for a in catalog["pluginConfigs"][0]["accessories"]}
                    self.assertIn(512, accessories)
                    self.assertIn(1024, accessories)
                    variants = [c["initialValue"] for c in accessories[768]["services"][0]["characteristics"]]
                    if mode == 1:
                        self.assertEqual(variants, ["5Seater"])
                        self.assertEqual(len(patch["displays"]), 1)
                        self.assertNotIn("uuid", main)
                        self.assertNotIn("uiSyncInfo", patch)
                    else:
                        self.assertEqual(variants, ["DBX"] * 3)
                        self.assertEqual([d["uuid"] for d in patch["displays"]], ["Center_Display", "Cluster_Display"])
                        self.assertIn("uiSyncInfo", patch)
