"""Offline selector tests. No OEM files, real payloads or private ledger required."""
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
try:
    import select_install as si
finally:
    sys.path.pop(0)


class InstallSelectorTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.stock = self.root / "confidential-tree"
        self.bundle = self.root / "bundle"
        self.output = self.root / "output"
        self.bundle.mkdir()
        self.stock.mkdir()
        self.ledger = self.root / "index"
        self.ledger.touch()
        self.report = dict(status="fast_profile_match", firmware="V039", registered_profile="neev",
                           registered_stock_match=True, missing_stock=[], framework_missing=[],
                           v040_inputs_match=None, common_app_profiles=["neev"])
        self.head = "a" * 40
        self.digest = "b" * 64
        self.meta = {}
        self.sums = {}
        self.strict = {}
        self.package = {
            "pass": True, "cp_history": "passed", "install_zips": {},
            "fast_matches_universal": {k: list(si.fmt.PORTER_APPS) for k in si.fmt.OFFICIAL_PROFILES},
        }
        self.fp = {"pass": True}
        for key in si.fmt.OFFICIAL_PROFILES:
            self.fp["verify_" + key] = {"pass": True, "input_digest": self.digest}
        self.chain = dict(commit=self.head, universal_test=True, with_fast_test=True, qemu_arm_verified=True,
                          stages={"package": self.package, "porter-fp": self.fp})
        for variant, name in si.NAMES.items():
            fast = variant == "fast"
            os_list = si.fmt.MULTI_VEHICLE_SELECTORS if fast else si.fmt.UNIVERSAL_SELECTORS
            models = si.fmt.MULTI_VEHICLE_MODELS if fast else si.fmt.UNIVERSAL_MODELS
            extra = (dict(all_fast_test=True, vehicles=list(si.fmt.OFFICIAL_PROFILES),
                          fast_delta_count=si.fmt.OFFICIAL_FAST_DELTA_COUNT)
                     if fast else dict(universal_test=True))
            self.meta[variant] = dict(
                commit=self.head, product_commit=self.head, test_commit=self.head,
                test_build=True, package_variant=variant, build_tier="fast-test",
                dex_engine="exec" if fast else "dex", host_os="linux", qemu_arm_verified=True,
                version=si.fmt.VERSION, wave=si.fmt.WAVE, profile_sha256="c" * 64,
                backend_sources_sha256="d" * 64, safemode_sha256="e" * 64, **extra)
            descriptor = (f"[nemesis]\npackage-version={si.fmt.PACKAGE_VERSION}\n"
                          f"os={','.join(os_list)}\nmodels={models}\n").encode()
            inner = si.fmt.make_zip({"NEMESIS.data": descriptor, "BUILD": b"build", "bin/DCore": b"core"})
            self.meta[variant]["members"] = {k: si.fmt.sha256(v) for k, v in si.fmt.read_zip(inner).items()}
            self.meta[variant]["payload_sha256"] = si.fmt.payload_sha256(si.fmt.read_zip(inner))
            self._write(variant, inner)
            self.strict[variant] = dict(verified=True, exact_archive_match=True, commit=self.head,
                                        archive_sha256=self.sums[name], package_variant=variant,
                                        source_receipt_sha256=si.fmt.sha256(b"{}"))
            (self.bundle / f"cp-history-receipt-{variant}.json").write_bytes(b"{}")
        self.argv = ["--stock", str(self.stock), "--bundle", str(self.bundle), "--ledger", str(self.ledger)]
        # Only stub components with separate integration tests and private inputs.
        mocks = (patch.object(si.coverage, "report", return_value=self.report),
                 patch.object(si, "_input_digest", return_value=self.digest),
                 patch.object(si.preflight, "check_archive_contract", return_value={"status": "PASS"}),
                 patch.object(si.cp, "checkout_commit", return_value=self.head),
                 patch.object(si.cp, "verify_receipt", side_effect=self._verify))
        for mock in mocks:
            mock.start()
            self.addCleanup(mock.stop)

    def _write(self, variant, inner=None):
        name = si.NAMES[variant]
        path = self.bundle / name
        if inner is None:
            inner = si.fmt.read_zip(path.read_bytes())["packages/danpung.zip"]
        raw = si.fmt.make_zip({"NEMESIS.data": b"[nemesis]\nversion=1.0\ntype=install\npath=packages/danpung.zip\n",
                               "BUILD_RECEIPT.json": json.dumps(self.meta[variant]).encode(),
                               "packages/danpung.zip": inner})
        path.write_bytes(raw)
        self.sums[name] = si.fmt.sha256(raw)
        self.package["install_zips"][variant] = {"sha256": self.sums[name], "path": "/out/" + name}
        if variant in self.strict:
            self.strict[variant]["archive_sha256"] = self.sums[name]

    def _verify(self, path, *, archive, strict, ledger):
        self.assertTrue(strict)
        self.assertEqual(Path(ledger), self.ledger)
        variant = next(k for k, v in si.NAMES.items() if v == archive.name)
        self.assertEqual(path.name, f"cp-history-receipt-{variant}.json")
        return self.strict[variant]

    def run_selector(self, *args):
        (self.bundle / "chain-receipt.json").write_text(json.dumps(self.chain), encoding="utf8")
        (self.bundle / "SHA256SUMS").write_text(
            "".join(f"{s}  {n}\n" for n, s in self.sums.items()), encoding="ascii")
        stream = StringIO()
        with redirect_stdout(stream), redirect_stderr(stream):
            rc = si.main([*self.argv, *map(str, args)])
        self.assertNotIn("confidential-tree", stream.getvalue())
        return rc, stream.getvalue()

    def test_verified_fast_preview_and_exact_copy_once(self):
        rc, text = self.run_selector()
        self.assertEqual(rc, 0, text)
        self.assertIn(si.NAMES["fast"], text)
        self.assertFalse(self.output.exists())
        rc, text = self.run_selector("--output", self.output)
        self.assertEqual(rc, 0, text)
        path, = self.output.iterdir()
        self.assertEqual(path.name, si.NAMES["fast"])
        self.assertEqual(path.read_bytes(), (self.bundle / path.name).read_bytes())
        self.assertNotEqual(self.run_selector("--output", self.output)[0], 0)

    @patch.object(si, "_candidate_shape", return_value=None)
    def test_candidate_requires_explicit_copy_opt_in(self, shape):
        self.report.update(registered_profile=None, status="universal_candidate", registered_stock_match=False)
        rc, text = self.run_selector()
        self.assertEqual(rc, 0, text)
        self.assertIn(si.NAMES["universal"], text)
        self.assertNotEqual(self.run_selector("--output", self.output)[0], 0)
        self.assertFalse(self.output.exists())
        rc, text = self.run_selector("--output", self.output, "--allow-universal-candidate")
        self.assertEqual(rc, 0, text)
        self.assertEqual([f.name for f in self.output.iterdir()], [si.NAMES["universal"]])
        shape.assert_called_with(self.stock)

    def test_reject_unidentified_or_malformed_candidate(self):
        self.report.update(registered_profile=None, status="universal_candidate", registered_stock_match=False)
        self.assertNotEqual(self.run_selector("--allow-universal-candidate", "--output", self.output)[0], 0)
        self.assertFalse(self.output.exists())

    def test_optional_safemode_in_original_checksums(self):
        safe = b"unchanged SafeMode"
        self.sums[si.fmt.SAFEMODE_NAME] = si.fmt.sha256(safe)
        for key in si.NAMES:
            self.meta[key]["safemode_sha256"] = si.fmt.sha256(safe)
            self._write(key)
        (self.bundle / si.fmt.SAFEMODE_NAME).write_bytes(safe)
        self.assertEqual(self.run_selector()[0], 0)
        (self.bundle / si.fmt.SAFEMODE_NAME).write_bytes(b"edited")
        self.assertNotEqual(self.run_selector()[0], 0)

    def test_avoid_writing_to_bundle_or_inputs_and_reject_unverified_pair(self):
        for folder in (self.bundle, self.stock):
            self.assertNotEqual(self.run_selector("--output", folder / "nested")[0], 0)
            self.assertFalse((folder / "nested").exists())
        with patch.object(si.cp, "verify_receipt", side_effect=ValueError("confidential-tree")):
            self.assertNotEqual(self.run_selector("--output", self.output)[0], 0)
        self.assertFalse(self.output.exists())

    def test_member_mismatch_fails_even_when_shared_metadata_agrees(self):
        self.meta["fast"]["members"]["bin/DCore"] = "f" * 64
        self._write("fast")
        self.assertNotEqual(self.run_selector("--output", self.output)[0], 0)

    def test_block_modified_registered_inputs_even_if_opted_in(self):
        for status in ("universal_candidate", "identity_conflict", "identity_required", "incomplete_stock",
                       "unsupported", "unknown"):
            with self.subTest(status=status):
                self.report.update(status=status, registered_stock_match=False)
                rc, _ = self.run_selector("--allow-universal-candidate", "--output", self.output)
                self.assertNotEqual(rc, 0)
                self.assertFalse(self.output.exists())

    def test_no_fallback_on_framework_mutation(self):
        self.fp["verify_neev"]["input_digest"] = "0" * 64
        self.assertNotEqual(self.run_selector("--allow-universal-candidate")[0], 0)

    def test_other_variant_modified_or_unbound_blocks_copy(self):
        self.strict["universal"]["exact_archive_match"] = False
        self.assertNotEqual(self.run_selector("--output", self.output)[0], 0)
        self.strict["universal"]["exact_archive_match"] = True
        (self.bundle / si.NAMES["universal"]).write_bytes(b"changed")
        self.assertNotEqual(self.run_selector("--output", self.output)[0], 0)
        self.assertFalse(self.output.exists())

    def test_scoped_fast_or_different_source(self):
        for key, value in (("all_fast_test", False), ("vehicles", ["neev"]), ("fast_delta_count", 7),
                           ("test_build", False), ("product_commit", "b" * 40), ("dex_engine", "dex"),
                           ("backend_sources_sha256", "f" * 64)):
            with self.subTest(key=key):
                previous = self.meta["fast"][key]
                self.meta["fast"][key] = value
                self._write("fast")
                self.assertNotEqual(self.run_selector()[0], 0)
                self.meta["fast"][key] = previous

    def test_reject_incomplete_pair_or_changed_chain(self):
        for target, key, value in ((self.chain, "with_fast_test", False),
                                   (self.chain, "qemu_arm_verified", False),
                                   (self.package, "cp_history", "skipped"),
                                   (self.package["install_zips"]["fast"], "sha256", "0" * 64),
                                   (self.package["fast_matches_universal"], "ax1", [])):
            with self.subTest(key=key):
                with patch.dict(target, {key: value}):
                    self.assertNotEqual(self.run_selector()[0], 0)
        self.sums.pop(si.NAMES["universal"])
        self.assertNotEqual(self.run_selector()[0], 0)


if __name__ == "__main__":
    unittest.main()
