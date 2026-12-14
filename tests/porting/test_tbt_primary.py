# SPDX-License-Identifier: GPL-3.0-or-later
"""Single-owner projection TBT transport and final register/receipt ordering."""
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT)]
from dex_stages import _check_climate_hello, _route_primary_tbt
from tools.d_native import contract
from tools.build import jdk

LEGACY = ROOT / "tests/fixtures/098r8-tbt-java"
HOOKS = ROOT / "src/kr-lanes/hooks"
OEM = "    invoke-virtual/range {v0 .. v9}, Lcom/hkmc/cluster/NavigationCluster;->updateTBTInfo(IIFFIIIII)V\n"
ENTRY = "invoke-static/range {v0 .. v9}, Lkr/danpung/dnative/BRIDGE;->submitTbt(Ljava/lang/Object;IIFFIIIII)I"


def fixture(role):
    def hook(name):
        return (HOOKS / (name + ".smali.inc")).read_text(encoding="utf-8")

    if role == "aa-clear":
        return "    const/4 v5, -0x1\n\n" + hook("gpm-release-tbt") + OEM + "\n    return-void\n"
    if role == "cp":
        return hook("dipo-updateTBTInfo") + OEM + "\n" + hook("dipo-r1-main-sent")
    return hook("gpm-updateTBTInfo") + OEM + "\n" + hook("gpm-main-sent")


class TbtPrimaryTest(unittest.TestCase):
    def test_java_and_rust_build_must_agree_before_assembly(self):
        java = (ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java").read_text(encoding="utf8")
        rust = contract.CONTRACT_RUST.read_text(encoding="utf8")
        version, schema = contract.BUILD_VERSION, contract.SCHEMA.read_bytes()
        _check_climate_hello(java, rust, version, schema)
        for bad in [(java, rust, version + "-old", schema),
                    (java, rust, version, schema + b"\n"),
                    (java.replace("BUILD_HASH =", "OLD_TAG ="), rust, version, schema),
                    (java, rust.replace("BUILD_HASH:", "OLD_TAG:"), version, schema)]:
            with self.assertRaisesRegex(RuntimeError, "climate HELLO"):
                _check_climate_hello(*bad)

    def test_pre_migration_reference_contract(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            stubs = sorted((ROOT / "tests/lanes/stubs/android/net").glob("*.java"))
            driver = LEGACY / "HostTbtClientTest.java"
            subprocess.run([jdk("javac"), "-source", "7", "-target", "7", "-Xlint:-options", "-encoding",
                            "UTF-8", "-d", work, LEGACY / "DanpungTbtClient.java", driver, *stubs], check=True, timeout=60)
            subprocess.run([jdk("java"), "-cp", work, "kr.danpung.HostTbtClientTest", work],
                           check=True, timeout=30)

    def test_loaded_bridge_only_and_missing_library_fallback(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            sources = (ROOT / "src/kr-lanes/DAaBridge.java",
                       ROOT / "src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java",
                       ROOT / "tests/lanes/stubs/android/os/SystemProperties.java",
                       ROOT / "tests/lanes/HostPrimaryBridgeTest.java")
            subprocess.run([jdk("javac"), "-source", "7", "-target", "7", "-Xlint:-options", "-encoding",
                            "UTF-8", "-d", work, *sources], check=True, timeout=60)
            subprocess.run([jdk("java"), "-cp", work, "kr.danpung.dnative.HostPrimaryBridgeTest", work],
                           check=True, timeout=30)

    def test_original_local_fallback_and_primary_receipts(self):
        for role in ("aa", "aa-clear", "cp"):
            with self.subTest(role=role):
                text = _route_primary_tbt(fixture(role), role)
                primary = ENTRY.replace("BRIDGE", "DCarPlayBridge" if role == "cp" else "DAaBridge")
                self.assertNotIn("DanpungTbtClient", text)
                self.assertEqual(text.count("->submitTbt("), 1)
                self.assertEqual(text.count(primary), 1)
                self.assertEqual(text.count(OEM), 1)
                self.assertLess(text.index("->tbt"), text.index(primary))
                self.assertLess(text.index(primary), text.index("move-result v5", text.index(primary)))
                branch = text[text.index(primary):text.index(OEM)]
                restore = "    const/4 v5, " + ("-0x1" if role == "aa-clear" else "0x0")
                self.assertTrue(branch.rstrip().endswith(restore))
                self.assertIn("\n    :danpung_tbt_done\n" + restore, text)
                if role == "aa-clear":
                    self.assertIn("if-lez v5, :danpung_tbt_done", branch)
                    continue
                self.assertIn("if-ltz v5, :danpung_tbt_done", branch)
                self.assertIn("if-eqz v5, :danpung_tbt_sent", branch)
                success = text.split("\n    :danpung_tbt_sent\n", 1)[1].split("\n    :danpung_tbt_done\n")[0]
                if role == "aa":
                    self.assertIn("->mainSent(", success)
                else:
                    self.assertLess(success.index("->sent("), success.index("->routeWritten("))
                    self.assertLess(text.index("\n    :danpung_tbt_done\n"), text.index("->rawDistance()F"))
                    self.assertLess(text.index("->rawDistance()F"), text.index("->rawUnit()I"))

    def test_drift_cannot_redirect_unknown_or_duplicate_a_call(self):
        for role in ("aa", "aa-clear", "cp"):
            body = fixture(role)
            for broken in (body + OEM, body.replace(OEM, ""), _route_primary_tbt(body, role)):
                with self.assertRaises(RuntimeError):
                    _route_primary_tbt(broken, role)
        for role, token in (("cp", "->routeWritten("), ("cp", "->sent("), ("aa", "->mainSent(")):
            with self.assertRaises(RuntimeError):
                _route_primary_tbt(fixture(role).replace(token, "->missing("), role)


if __name__ == "__main__":
    unittest.main()
