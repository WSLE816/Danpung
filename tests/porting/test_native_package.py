"""Native 후보의 실제 조립, 명령행, 회귀 검사 결속과 새 포트 준비."""
import configparser
import io
from io import StringIO
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
import zipfile
from unittest.mock import patch

from tests.porting.native_package import (
    ROOT, TIERS, build_native, dex_members, native_package, opened, repacked,
    cp_history_check, fmt, package_usb, dump, REFERENCE,
)


class WorkTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)


class NativeCandidateTest(WorkTest):
    def test_each_tier_is_one_complete_candidate(self):
        self.assertEqual(set(TIERS), fmt.BUILD_TIERS)
        for tier in TIERS:
            with self.subTest(tier=tier):
                package = native_package(tier)
                receipt, members = package.receipt, package.members
                trial = tier == "fast-test"
                self.assertEqual(set(package.files), {package.name, fmt.SAFEMODE_NAME})
                self.assertEqual(set(package.outer), fmt.OUTER_INSTALL_MEMBERS)
                fmt.verify_no_outer_sources(package.outer)
                self.assertTrue(fmt.native_receipt(receipt))
                self.assertIs(fmt.native_test_receipt(receipt), trial)
                self.assertEqual([k for k in ("native_test", "test_build") if receipt.get(k) is True],
                                 ["native_test", "test_build"] if trial else [])
                for key, value in {
                    "version": fmt.VERSION, "wave": fmt.VERSION, "build_tier": tier, "package_variant": "native",
                    "dex_engine": "exec", "native_rule_count": 14, "fast_delta_count": 0, "outer_sources": 0,
                    "profile": "hyundai/neev/kor/260902", "package_sha256": fmt.sha256(package.outer["packages/danpung.zip"]),
                    "payload_sha256": fmt.payload_sha256(members),
                    "members": {name: fmt.sha256(data) for name, data in members.items()},
                }.items():
                    self.assertEqual(receipt[key], value, key)
                self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(receipt["members"]))
                self.assertIn("Danpung public repository", receipt["source_repository"])

                fmt.validate_native_build(members["BUILD"], tier)
                self.assertEqual(fmt.NEMESIS_MIN, "1.17.4")
                marker = b"livepatch=1.17.4"
                for wrong in (b"", b"livepatch=1.17.2", b"livepatch=1.18.0", marker + b"\n" + marker):
                    with self.subTest(wrong=wrong), self.assertRaises(ValueError):
                        fmt.validate_native_build(members["BUILD"].replace(marker, wrong), tier)
                data = members["NEMESIS.data"]
                dep = b"usb-handler@>=1.17.4"
                self.assertEqual(data.count(dep), 1)
                self.assertIn("NEMESIS 1.17.4 이상".encode(), data)
                for wrong in (b"usb-handler", b"usb-handler@>=1.17.2", b"usb-handler@>=1.17.3",
                              b"usb-handler@>=1.18.0", dep + b"," + dep, dep + b",!usb-handler"):
                    # Keep the duplicate probe inside the 511-byte NEMESIS buffer.
                    broken = data.replace(dep + b",!danpung.manager", wrong)
                    self.assertNotEqual(broken, data)
                    with self.subTest(wrong=wrong), self.assertRaisesRegex(SystemExit, "usb-handler"):
                        fmt.validate_nemesis_meta(broken, {**members, "NEMESIS.data": broken})
                first = members["BUILD"].decode("ascii").splitlines()[0].split()
                self.assertEqual(first[0], fmt.LABEL)
                self.assertIn(f"wave={fmt.WAVE}", first)
                self.assertFalse([k for k in members if k.endswith(".lpd") or k.startswith("files/porter")])
                self.assertEqual(sum(k.endswith(".dnp") for k in members), 14)
                meta = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
                self.assertEqual((meta["dex_engine"], meta["fast_delta_count"], meta["build_tier"]), ("exec", 0, tier))
                fmt.check_livepatch_scripts(members, meta["hooks"])

                desc = configparser.ConfigParser(interpolation=None)
                desc.read_string(members["NEMESIS.data"].decode())
                section = next(section for section in desc.values() if "models" in section)
                self.assertEqual(section["models"], fmt.UNIVERSAL_MODELS)
                self.assertEqual(section["os"].split(","), list(fmt.NATIVE_SELECTORS))
                targets = members["dp-manager/livepatch-targets.txt"].decode()
                for profile_id in fmt.OFFICIAL_PROFILES.values():
                    profile = json.loads((ROOT / "profiles" / profile_id / "profile.json").read_bytes())
                    row = next(r for r in profile["patches"] if r["key"] == "libautoreceiver_infobank.so")
                    self.assertIn(row["stock_md5"] + ":" + row["out_md5"], targets)

                self.assertEqual(members["scripts/pre.sh"], (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes())
                self.assertEqual(members["scripts/pre.sh"].splitlines()[-1], b'exec ./bin/DCore hook pre "$@"')
                self.assertEqual(sum(path.endswith(".sh") for path in members), 9)
                for removed in ("common", "settings", "logfilter", "detailfilter", "pattern"):
                    self.assertNotIn(f"dp-manager/{removed}.sh", members)

    def test_cp_history_reads_only_the_sealed_native_candidate(self):
        package = native_package()
        archive = self.work / package.name

        def inventory(data):
            archive.write_bytes(data)
            return cp_history_check.archive_inventory(archive)

        found = inventory(package.data)
        self.assertEqual(found["payload_sha256"], package.receipt["payload_sha256"])
        needed = cp_history_check.required(cp_history_check.CONTRACT.read_text(encoding="utf-8"))
        binding = cp_history_check.load_binding(cp_history_check.BINDING, needed)
        self.assertEqual(cp_history_check.check_binding_artifacts(binding, found), [])
        self.assertEqual(inventory(repacked(package))["payload_sha256"], found["payload_sha256"])

        rule = fmt.DEX_NATIVE_RULES[0]
        build = package.members["BUILD"]
        for label, error, members, receipt in (
            ("payload digest", "payload_sha256", {}, {"payload_sha256": "0" * 64}),
            ("package digest", "SHA-256", {}, {"package_sha256": "0" * 64}),
            ("tier", "", {}, {"build_tier": "official-release"}),
            ("fast delta", "Native", {"patches/HKMC_GPM.12345678.lpd": b"LPD1"}, {}),
            ("java pack", "Native", {"files/porter/ref/HKMC_GPM.res": b"x\n"}, {}),
            ("changed rule", "", {rule: package.members[rule] + b"x"}, {}),
            ("hidden variant", "", {"BUILD": build + b"variant=fast\n"}, {}),
            ("trial marker", "", {"BUILD": build.replace(b" native_test=1", b"")}, {}),
        ):
            with self.subTest(label), self.assertRaisesRegex((ValueError, SystemExit), error):
                inventory(repacked(package, package.members | members, **receipt))
        missing = {k: v for k, v in package.members.items() if k != rule}
        with self.assertRaises((ValueError, SystemExit)):
            inventory(repacked(package, missing))

    def test_assembly_refuses_incomplete_or_unpinned_inputs(self):
        for label, error, change in (
            ("missing rule", "14개 규칙", lambda d: (d / fmt.DEX_NATIVE_RULES[0]).unlink()),
            ("extra file", "14개 규칙", lambda d: (d / "bin/extra").write_bytes(b"x")),
            ("changed tool", "지문 불일치", lambda d: (d / fmt.DEX_NATIVE_TOOL).write_bytes(
                (d / fmt.DEX_NATIVE_TOOL).read_bytes() + b"x")),
        ):
            damaged = self.work / label
            real = package_usb.checked_rows

            def damage(*args, **kwargs):
                change(damaged / "native-dex")
                return real(*args, **kwargs)

            with self.subTest(label), patch.object(package_usb, "checked_rows", side_effect=damage), \
                 self.assertRaisesRegex(ValueError, error):
                build_native(damaged)
        rules = self.work / "missing rule/native-dex"
        for tier, options, error in (
            ("fast-test", {"native_release_dir": rules}, "한 개만"),
            ("fast-test", {"native_test_dir": None}, "한 개만"),
            ("fast-test", {"allow_held_delta": True}, "지문 팩"),
            ("fast-test", {"v040_porter_pins": None}, "지문 팩"),
            ("official-release", {"v040_porter_dir": None}, "지문 팩"),
            ("official-release", {"porter_pins_path": self.work / "pins.json"}, "지문 팩"),
        ):
            with self.subTest(tier=tier, options=options), self.assertRaisesRegex(ValueError, error):
                build_native(self.work / "options", tier, **options)
        with patch.object(sys, "platform", "win32"), self.assertRaisesRegex(ValueError, "--verification-only"):
            build_native(self.work / "options", verification_only=False)
        # 다른 소스로 만든 지문 팩은 거부한다.
        with patch.object(cp_history_check, "backend_digest", return_value="0" * 64), \
             self.assertRaisesRegex(ValueError, "backend_sources_sha256"):
            build_native(self.work / "stale", "official-release", committed_pins=True)

    def test_cli_assembles_only_verification_candidates(self):
        for tier, flag in (("fast-test", "--native-test-dir"), ("official-release", "--native-release-dir")):
            package = native_package(tier)
            output = self.work / tier
            command = ["package_usb.py", "--mode", "native", flag, str(self.work), "--output", str(output)]
            with self.subTest(tier=tier), \
                 patch.object(package_usb, "build", side_effect=lambda *a, **kw: dict(package.files)) as assemble:
                with patch.object(sys, "argv", command), patch.object(sys, "stderr", StringIO()) as message, \
                     self.assertRaises(SystemExit):
                    package_usb.main()
                self.assertIn("--verification-only", message.getvalue())
                assemble.assert_not_called()
                self.assertFalse(output.exists())
                with patch.object(sys, "argv", command + ["--verification-only"]):
                    package_usb.main()
                self.assertIs(assemble.call_args.kwargs["verification_only"], True)
                self.assertEqual(assemble.call_args.kwargs["mode"], "native")
                candidate = package.name.replace("_Install", "_Verification")
                self.assertEqual({p.name for p in output.iterdir()}, {candidate, fmt.SAFEMODE_NAME, "SHA256SUMS"})
                self.assertEqual((output / candidate).read_bytes(), package.data)
                self.assertIn(f"{fmt.sha256(package.data)}  {candidate}\n", (output / "SHA256SUMS").read_text())

    def test_both_hosts_assemble_the_same_archive(self):
        other = "linux" if sys.platform == "win32" else "win32"
        package = native_package()
        # The static check of stock libraries differs by host. This build has no stock input.
        with patch.object(package_usb, "sys", SimpleNamespace(**{**vars(sys), "platform": other})):
            again = opened(*build_native(self.work / other))
        self.assertEqual(again.data, package.data)
        self.assertFalse({"host_os", "qemu_arm_verified"} & set(package.receipt))

    def test_chain_dex_must_match_java_and_the_restored_file(self):
        from tests.core.candidate_artifacts import native_outputs

        package, app = native_package(), "HKMC_DiPO"
        archive, receipt = self.work / "native.zip", self.work / "chain-receipt.json"
        archive.write_bytes(package.data)
        profiles, java, files = {}, {}, {}
        for model, profile_id in fmt.OFFICIAL_PROFILES.items():
            dex = f"dex-{model}".encode()
            files[model] = self.work / f"package/dex-compare/restored-{model}/{app}.dex"
            files[model].parent.mkdir(parents=True)
            files[model].write_bytes(dex)
            stock = json.loads((ROOT / "profiles" / profile_id / "profile.json").read_bytes())["stock"]
            rule = f"files/dex-native/{'V040' if model.endswith('040') else 'V039'}/{app}.dnp"
            profiles[model] = {app: {"stock_sha256": stock[f"app/{app}.odex"]["sha256"], "bytes": len(dex),
                                     "rule_sha256": package.receipt["members"][rule], "dex_sha256": fmt.sha256(dex)}}
            java["verify_" + model] = {"apps": {app: {"rebuilt_dex_sha256": fmt.sha256(dex)}}}
        chain = {"native_test": True, "host_os": "linux", "qemu_arm_verified": True, "stages": {
            "porter-fp": java, "package": {
                "mode": "native-test-install-zip", "install_zip_sha256": fmt.sha256(package.data),
                "install_zips": {"native": {"sha256": fmt.sha256(package.data)}},
                "dex_comparison": {"java_matches": 63, "profiles": profiles,
                                   "arm_sha256": fmt.sha256(package.members[fmt.DEX_NATIVE_TOOL]),
                                   "index_sha256": fmt.sha256(package.members[fmt.DEX_NATIVE_INDEX])}}}}

        def read():
            receipt.write_text(json.dumps(chain), encoding="utf-8")
            return dict(native_outputs(archive, package.members, app, chain_receipt=receipt))

        self.assertEqual(read(), {model: path.read_bytes() for model, path in files.items()})
        stage = chain["stages"]["package"]
        for row, key, wrong in (
            (java["verify_cvev040"]["apps"][app], "rebuilt_dex_sha256", "0" * 64),
            *((profiles["cvev040"][app], key, wrong) for key, wrong in (
                ("dex_sha256", "0" * 64), ("rule_sha256", "0" * 64), ("stock_sha256", "0" * 64), ("bytes", 1))),
            *((stage["dex_comparison"], key, wrong) for key, wrong in (
                ("arm_sha256", "0" * 64), ("index_sha256", "0" * 64), ("java_matches", 62))),
            (stage["install_zips"]["native"], "sha256", "0" * 64),
            (chain, "native_test", False),
        ):
            with self.subTest(key=key), patch.dict(row, {key: wrong}), self.assertRaises((AssertionError, ValueError)):
                read()
        files["cvev040"].write_bytes(b"wrong")
        with self.assertRaises(AssertionError):
            read()

    def test_rebuild_rejects_export(self):
        for flag in ("--native-test", "--native-release"):
            with self.subTest(flag=flag):
                result = subprocess.run([sys.executable, "-I", "-B", str(ROOT / "toolchain/chain/rebuild.py"),
                                         "--out", str(self.work / "out"), flag,
                                         "--export-profile", str(self.work / "export")], capture_output=True)
                self.assertEqual(result.returncode, 2, result.stderr)
                self.assertIn(b"--export-profile", result.stderr)
                self.assertFalse((self.work / "out").exists())

    def test_cp_history_verify_receipt_and_auto_jobs(self):
        self.assertEqual(cp_history_check.resolve_jobs("auto", platform="linux", cpu_count=12), 6)
        self.assertEqual(cp_history_check.resolve_jobs("auto", platform="linux", cpu_count=2), 2)
        self.assertEqual(cp_history_check.resolve_jobs("auto", platform="win32", cpu_count=12), 1)
        self.assertEqual(cp_history_check.resolve_jobs("3", platform="linux"), 3)
        for bad in ("0", "-1", "abc", True):
            with self.assertRaises(ValueError):
                cp_history_check.resolve_jobs(bad, platform="linux")

        head_a = "a" * 40
        head_b = "b" * 40
        src_sha = "1" * 64
        back_sha = "2" * 64
        needed = {"cp01_receipt_bind"}
        binding_file = self.work / "binding.tsv"
        binding_file.write_text(
            "variant\tshipped_artifact\tharness_driver\tbinding_role\tarchive_sha_check\n"
            "cp01_receipt_bind\tpkg:dp-manager/control.sh\thost-python\tSHIPPED_ARTIFACT\trequired\n",
            encoding="utf-8", newline="\n",
        )
        binding_sha = fmt.sha256(binding_file.read_bytes())

        def make_archive(commit_sha: str, extra_payload: bytes = b"", tier: str = "fast-test"):
            inner_members = {
                "NEMESIS.data": b"[nemesis]\nid=danpung\n",
                "BUILD": (
                    f"{fmt.LABEL} target=NEEV.KOR.S5W_M.V039.001.260902 variant=native "
                    f"tier={tier}{' native_test=1' if tier == 'fast-test' else ''} livepatch=1.17.4 wave={fmt.WAVE}\n"
                    f"commit={commit_sha} product_commit={commit_sha} test_commit={commit_sha}\n"
                ).encode("ascii"),
                "dp-manager/control.sh": b"#!/system/bin/sh\n" + extra_payload,
                **dex_members(),
            }
            inner_zip = fmt.make_zip(inner_members)
            payload_sha = fmt.payload_sha256(inner_members)
            breceipt = {
                **native_package(tier).receipt,
                "commit": commit_sha, "product_commit": commit_sha, "test_commit": commit_sha,
                "backend_sources_sha256": back_sha, "package_sha256": fmt.sha256(inner_zip),
                "payload_sha256": payload_sha,
                "members": {k: fmt.sha256(v) for k, v in sorted(inner_members.items())},
            }
            outer_bytes = fmt.make_zip({
                "NEMESIS.data": b"[nemesis]\nversion=1.0\ntype=install\npath=packages/danpung.zip\n",
                "packages/danpung.zip": inner_zip,
                "BUILD_RECEIPT.json": dump(breceipt),
            })
            return outer_bytes, payload_sha

        zip_a_bytes, payload_sha = make_archive(head_a)
        zip_b_bytes, payload_sha_b = make_archive(head_b)
        self.assertEqual(payload_sha, payload_sha_b)
        self.assertNotEqual(fmt.sha256(zip_a_bytes), fmt.sha256(zip_b_bytes))
        zip_a = self.work / "a.zip"
        zip_b = self.work / "b.zip"
        zip_a.write_bytes(zip_a_bytes)
        zip_b.write_bytes(zip_b_bytes)

        passed = [f"m.C.test_{v}" for v in sorted(needed)]
        saved_receipt = {
            "schema": 2, "status": "PASS", "wave": fmt.WAVE,
            "commit": head_a, "product_commit": head_a, "test_commit": head_a,
            "source_sha256": src_sha, "backend_sources_sha256": back_sha,
            "archive_sha256": fmt.sha256(zip_a_bytes), "payload_sha256": payload_sha,
            "build_tier": "fast-test", "package_variant": "native",
            "private_ledger": False, "ledger_sha256": None, "incident_index_sha256": None,
            "binding_sha256": binding_sha,
            "binding_violations": [], "binding_artifact_problems": [],
            "archive_required_unbound": [], "driver_problems": [], "trace_errors": [],
            "required_variants": sorted(needed), "missing": [], "skipped": [],
            "failed": [], "expected_failures": [], "discovered": passed, "passed": passed,
        }
        receipt_path = self.work / "cp-history-receipt.json"
        receipt_path.write_text(json.dumps(saved_receipt), encoding="utf-8", newline="\n")

        with (
            patch.object(cp_history_check, "source_digest", return_value=src_sha),
            patch.object(cp_history_check, "backend_digest", return_value=back_sha),
            patch.object(cp_history_check, "checkout_commit", return_value=head_b),
        ):
            # Exact archive match
            exact = cp_history_check.verify_receipt(
                receipt_path, archive=zip_a, binding_path=binding_file, needed=needed,
            )
            self.assertTrue(exact["exact_archive_match"])
            self.assertFalse(exact["rebound"])
            # Commit-only re-binding (same payload_sha256 & source/backend digests, new outer commit)
            rebound = cp_history_check.verify_receipt(
                receipt_path, archive=zip_b, binding_path=binding_file, needed=needed,
            )
            self.assertFalse(rebound["exact_archive_match"])
            self.assertTrue(rebound["rebound"])
            # 1-byte payload change MUST fail closed
            zip_mut = self.work / "mut.zip"
            zip_mut.write_bytes(make_archive(head_b, extra_payload=b"#x\n")[0])
            with self.assertRaisesRegex(ValueError, "payload_sha256"):
                cp_history_check.verify_receipt(
                    receipt_path, archive=zip_mut, binding_path=binding_file, needed=needed,
                )
            # Tier mismatch MUST fail closed
            zip_rel = self.work / "rel.zip"
            zip_rel.write_bytes(make_archive(head_b, tier="official-release")[0])
            with self.assertRaisesRegex(ValueError, "build_tier"):
                cp_history_check.verify_receipt(
                    receipt_path, archive=zip_rel, binding_path=binding_file, needed=needed,
                )
            # Non-PASS receipt MUST fail closed
            bad_rec = self.work / "bad-rec.json"
            bad_rec.write_text(json.dumps(dict(saved_receipt, status="FAIL")), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "PASS"):
                cp_history_check.verify_receipt(
                    bad_rec, archive=zip_a, binding_path=binding_file, needed=needed,
                )
            # Source drift MUST fail closed
            with patch.object(cp_history_check, "source_digest", return_value="9" * 64):
                with self.assertRaisesRegex(ValueError, "source_sha256"):
                    cp_history_check.verify_receipt(
                        receipt_path, archive=zip_a, binding_path=binding_file, needed=needed,
                    )
            # Strict without ledger MUST fail closed
            with self.assertRaisesRegex(ValueError, "--ledger"):
                cp_history_check.verify_receipt(
                    receipt_path, archive=zip_b, strict=True, binding_path=binding_file, needed=needed,
                )
            # P1-6: strict verify-receipt MUST reject non-strict / legacy receipts lacking strict_all_engines=True
            ledger_file = self.work / "fake-ledger.md"
            ledger_file.write_text("# synthetic ledger\n", encoding="utf-8")
            ledger_sha = fmt.sha256(ledger_file.read_bytes())
            idx_sha = "d" * 64
            with (
                patch.object(cp_history_check, "ledger_variants", return_value=(needed, idx_sha)),
                patch.object(cp_history_check, "verify_package_revision", return_value=fmt.WAVE),
            ):
                non_strict_rec = self.work / "non-strict.json"
                non_strict_doc = dict(
                    saved_receipt, private_ledger=True, ledger_sha256=ledger_sha,
                    incident_index_sha256=idx_sha, strict_all_engines=False, require_all_stock=False,
                )
                non_strict_rec.write_text(json.dumps(non_strict_doc), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "strict-all-engines|비엄격"):
                    cp_history_check.verify_receipt(
                        non_strict_rec, archive=zip_b, ledger=ledger_file, strict=True,
                        binding_path=binding_file, needed=needed,
                    )
                # Legacy receipt missing strict_all_engines key MUST also fail closed under strict=True
                legacy_rec = self.work / "legacy-strict.json"
                legacy_doc = {k: v for k, v in non_strict_doc.items()
                              if k not in ("strict_all_engines", "require_all_stock")}
                legacy_rec.write_text(json.dumps(legacy_doc), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "strict-all-engines|비엄격"):
                    cp_history_check.verify_receipt(
                        legacy_rec, archive=zip_b, ledger=ledger_file, strict=True,
                        binding_path=binding_file, needed=needed,
                    )
                # Explicit strict_all_engines=True receipt passes under strict=True
                strict_rec = self.work / "strict-ok.json"
                strict_doc = dict(
                    non_strict_doc, strict_all_engines=True, require_all_stock=True,
                    verification_scope="strict-all-engines",
                )
                for key in ("strict_all_engines", "require_all_stock"):
                    for value in (None, False, 1, "true"):
                        with self.subTest(key=key, value=value):
                            incomplete = strict_doc.copy()
                            if value is None:
                                del incomplete[key]
                            else:
                                incomplete[key] = value
                            legacy_rec.write_text(json.dumps(incomplete), encoding="utf-8")
                            with self.assertRaisesRegex(ValueError, "strict-all-engines"):
                                cp_history_check.verify_receipt(
                                    legacy_rec, archive=zip_b, ledger=ledger_file, strict=True,
                                    binding_path=binding_file, needed=needed,
                                )
                strict_rec.write_text(json.dumps(strict_doc), encoding="utf-8")
                ok_strict = cp_history_check.verify_receipt(
                    strict_rec, archive=zip_b, ledger=ledger_file, strict=True,
                    binding_path=binding_file, needed=needed,
                )
                self.assertTrue(ok_strict["strict_all_engines"])
                self.assertEqual(ok_strict["verification_scope"], "strict-all-engines")

    def test_porter_dedup_digest_and_vehicle_jobs_auto(self):
        if str(ROOT / "toolchain/chain") not in sys.path:
            sys.path.insert(0, str(ROOT / "toolchain/chain"))
        import porter_stage as ps

        self.assertEqual(ps._resolve_vehicle_jobs("auto", cpu_count=16, free_gb=64), 4)
        self.assertEqual(ps._resolve_vehicle_jobs("auto", cpu_count=2, free_gb=64), 2)
        self.assertEqual(ps._resolve_vehicle_jobs("auto", cpu_count=64, free_gb=64), 8)
        self.assertEqual(ps._resolve_vehicle_jobs("auto", cpu_count=32, free_gb=10), 3)
        self.assertEqual(ps._resolve_vehicle_jobs("auto", cpu_count=32, free_gb=0), 1)
        self.assertGreater(ps._free_memory_gb(), 0)
        with patch.dict(os.environ):
            os.environ.pop("DANPUNG_VEHICLE_JOBS", None)
            self.assertEqual(ps._resolve_vehicle_jobs(cpu_count=32, free_gb=64), 8)
        self.assertEqual(ps._resolve_vehicle_jobs("3", cpu_count=16), 3)
        for bad in ("0", "5", "nope"):
            with self.assertRaises(RuntimeError):
                ps._resolve_vehicle_jobs(bad)

        def make_stock(name: str, mutate: tuple[str, bytes] | None = None) -> Path:
            root = self.work / name
            (root / "app").mkdir(parents=True)
            (root / "framework").mkdir(parents=True)
            for app in fmt.PORTER_APPS:
                (root / "app" / f"{app}.odex").write_bytes(b"odex-" + app.encode())
                (root / "app" / f"{app}.apk").write_bytes(b"apk-" + app.encode())
            (root / "framework/core.odex").write_bytes(b"fw-core")
            if mutate is not None:
                (root / mutate[0]).write_bytes(mutate[1])
            return root

        s_ax1 = make_stock("ax1")
        s_nx4 = make_stock("nx4")
        self.assertEqual(ps._vehicle_input_digest(s_ax1), ps._vehicle_input_digest(s_nx4))
        for rel, data in (
            ("app/Bluetooth.odex", b"diff"),
            ("app/Bluetooth.apk", b"diff"),
            ("framework/core.odex", b"diff"),
        ):
            s_diff = make_stock("diff-" + rel.replace("/", "_"), (rel, data))
            self.assertNotEqual(ps._vehicle_input_digest(s_ax1), ps._vehicle_input_digest(s_diff))

        lead_dir = self.work / "verify-ax1"
        peer_dir = self.work / "verify-nx4"
        lead_dir.mkdir()
        apps_report = {}
        for app in fmt.PORTER_APPS:
            dex = b"dex\n035\x00" + app.encode()
            (lead_dir / f"{app}.rebuilt.dex").write_bytes(dex)
            apps_report[app] = {"rebuilt_dex_sha256": fmt.sha256(dex)}
        lead_report = {"pass": True, "apps": apps_report, "dalvik_verify": {a: {"pass": True, "violations": 0} for a in fmt.PORTER_APPS}}
        cloned = ps._clone_verified_vehicle_outputs(
            lead_dir, peer_dir, lead_report, lead_model="ax1", input_digest="a" * 64,
        )
        self.assertEqual(cloned["deduplicated_from"], "ax1")
        self.assertEqual(cloned["input_digest"], "a" * 64)
        for app in fmt.PORTER_APPS:
            self.assertEqual((peer_dir / f"{app}.rebuilt.dex").read_bytes(), (lead_dir / f"{app}.rebuilt.dex").read_bytes())


class ProfilePortTest(WorkTest):
    def test_new_port_discards_outputs_for_different_stock(self):
        from types import SimpleNamespace
        from vehicle_port import create

        reference = REFERENCE.read_bytes()
        stock = self.work / "other-stock"
        for name in json.loads(reference)["stock"]:
            path = stock / name.replace("onebin/neev_kr/", "onebin/other_kr/")
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"distinct synthetic input")
        new = SimpleNamespace(stock=stock, output=self.work / "draft", id="other/model/kor/fixture",
                              model="other_kr", name="Draft", product="OTHER.KOR.0000.V040.001.261103",
                              target="OTHER.KOR.S5W_M.V040.001.261103")
        create(new)
        profile = json.loads((new.output / "profile.json").read_bytes())
        self.assertFalse(profile["reference"])
        self.assertEqual(profile["selectors"], [new.product, new.target])
        native = [row for row in profile["patches"] if row["kind"] == "so"]
        self.assertEqual(len(native), 5)
        for row in native:
            self.assertIsNone(row["out_md5"])
            self.assertNotIn("output_sha256", row)
        self.assertEqual(REFERENCE.read_bytes(), reference)

    def test_core_pin_requires_approved_trial_inputs_and_runtime_verification(self):
        from copy import deepcopy

        trial = ("a6da4c45aa6f581b06ab00c54b9ec611",
                 "04e652dee7c2343e495fe7fccc3f59a1c57e715f544c6e93df997955ca2b6c6b")
        for profile_id in fmt.OFFICIAL_PROFILES.values():
            raw = (ROOT / "profiles" / profile_id / "profile.json").read_bytes()
            profile = json.loads(raw)
            with self.subTest(profile=profile_id):
                original = deepcopy(profile)
                expected = deepcopy(profile)
                row, = (r for r in expected["patches"] if r["index"] == 3)
                self.assertIn((row["out_md5"], row["output_sha256"]), (trial, (
                    "f9b625795eda7b1ea7e646553e97a350",
                    "b15aa280387f2a050fd7febf60ba17d575f3c05806d7182770bb9b9a5be1eece")))
                row["out_md5"], row["output_sha256"] = trial
                current = fmt.native_output_reference(profile)
                self.assertEqual(current, expected)
                self.assertEqual(fmt.native_output_reference(current), expected)
                self.assertIsNot(current["patches"], profile["patches"])
                # Both historical hashes together are a real but obsolete pair.
                stale = deepcopy(profile)
                old_core, = (r for r in stale["patches"] if r["index"] == 3)
                old_core["out_md5"] = "f9b625795eda7b1ea7e646553e97a350"
                old_core["output_sha256"] = "b15aa280387f2a050fd7febf60ba17d575f3c05806d7182770bb9b9a5be1eece"
                with self.assertRaisesRegex(ValueError, "미승인 출력"):
                    fmt.native_output_reference(stale)
                with patch.object(fmt, "VERSION", "0.9.9-r5"), patch.object(fmt, "PACKAGE_VERSION", "0.9.9.5"):
                    if profile_id == fmt.OFFICIAL_PROFILES["ceev040"]:
                        with self.assertRaisesRegex(ValueError, "미승인 출력"):
                            fmt.native_output_reference(stale)
                    else:
                        self.assertEqual(fmt.native_output_reference(stale), expected)
                self.assertEqual(profile, original)
                self.assertEqual(json.loads(raw), original)
                for attr in ("VERSION", "PACKAGE_VERSION"):
                    with patch.object(fmt, attr, "other"):
                        self.assertEqual(fmt.native_output_reference(profile), original)
                foreign = dict(profile, id="other")
                self.assertEqual(fmt.native_output_reference(foreign), foreign)
                for table, key in (("stock", "sha256"), ("stock", "md5"), ("stock", "size"),
                                   ("row", "stock_md5"), ("row", "out_md5"), ("row", "output_sha256"),
                                   ("row", "native_recipe"), ("row", "target"), ("row", "stock_rel"),
                                   ("profile", "model")):
                    changed = deepcopy(profile)
                    core, = (r for r in changed["patches"] if r["index"] == 3)
                    obj = {"profile": changed, "row": core, "stock": changed["stock"][row["stock_rel"]]}[table]
                    obj[key] = "altered"
                    with self.subTest(table=table, key=key), self.assertRaises(ValueError):
                        fmt.native_output_reference(changed)

    @unittest.skipUnless(os.name == "posix", "WSL ARM QEMU 필요")
    def test_neev_ax1_arm_pre_reads_staged_firmware_and_model(self):
        qemu = package_usb.template_engine().find_qemu(None)
        pkg = self.work / "stage"
        props = self.work / "props"
        for folder in (pkg / "bin", props, self.work / "system/xbin", self.work / "system/lib",
                       self.work / "system/framework", self.work / "data/nemesis"):
            folder.mkdir(parents=True)
        def executable(path, data):
            path.write_bytes(data)
            path.chmod(0o755)
        selectors = [f"{head}.KOR.{variant}.{version}" for version in ("V039.001.260902", "V040.001.261103")
                     for head in ("ECOHMC", "NEEV", "AX1", "HYUNDAI") for variant in ("0000", "S5W_M")]
        descriptor = f"[nemesis]\nid=danpung\nos={','.join(selectors)}\nmodels=neev_kr,ax1_kr\n".encode("ascii")
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if archive:
            with zipfile.ZipFile(archive) as outer:
                members = fmt.read_zip(outer.read("packages/danpung.zip"))
            executable(pkg / "bin/DCore", members["bin/DCore"])
        else:
            core = os.getenv("DANPUNG_DCORE_BIN")
            if not core:
                cores = sorted((ROOT / "build/d-native").glob("*/bin/DCore"), key=lambda p: p.stat().st_mtime)
                self.assertTrue(cores, "검사할 DANPUNG_DCORE_BIN 경로가 필요합니다")
                core = cores[-1]
            executable(pkg / "bin/DCore", Path(core).read_bytes())
        # 설치 훅은 UID 0으로 실행된다. 비특권 WSL 시험에서는 호스트 UID를 유지하는 사용자 네임스페이스를 쓴다.
        runner = [] if os.geteuid() == 0 else ["unshare", "--user", "--map-root-user"]
        (pkg / "NEMESIS.data").write_bytes(descriptor)
        executable(self.work / "system/xbin/nemesis",
                   b"#!/bin/sh\ncase $1 in version) echo 1.17.4;; livepatch) echo wrapper=1;; *) exit 1;; esac\n")
        executable(pkg / "bin/lp-danpung", b'#!/bin/sh\n[ "$1" = audit-audio ] && [ -f "$3" ]\n')
        (self.work / "system/framework/automotive.odex").write_bytes(
            b"updateTBTInfo updateTBTSubInfo updateTBTSubInfo2C updateTBTTrapInfo updateTPTurnList "
            b"updateTPTurnListNew updateTPCrossroadName updateTPFlexibleDestinationName updateLaneInfo "
            b"updateOperationStatus responseNaviAliveStatus")
        for name in ("libCarPlayUtils.so", "libopus.so"):
            (self.work / "system/lib" / name).touch()
        env = dict(os.environ, DANPUNG_ROOT=str(self.work), DANPUNG_PROP_MOCK_DIR=str(props))
        env.pop("DANPUNG_ALLOWED_MODELS", None)
        manager = pkg / "dp-manager"
        manager.mkdir()
        ev = manager / "DEvBinder.jar"
        common = manager / "DClimateBinder.jar"
        def component(name):
            key = "dp-manager/" + name
            return members[key] if archive else (ROOT / "packaging/runtime" / key).read_bytes()
        climate_bytes, ev_bytes = component(common.name), component(ev.name)
        common.write_bytes(climate_bytes)
        with zipfile.ZipFile(io.BytesIO(climate_bytes)) as jar:
            self.assertNotIn(b"DEvBinderMain", jar.read("classes.dex"))
        with zipfile.ZipFile(io.BytesIO(ev_bytes)) as jar:
            self.assertIn(b"DEvBinderMain", jar.read("classes.dex"))
        v039 = "NEEV.KOR.0000.V039.001.260902"
        ax1 = "AX1.KOR.S5W_M.V039.001.260902"
        shared = "HYUNDAI.KOR.0000.V039.001.260902"
        for firmware, targetdir, onebindir, allowed in [
            (v039, "", "", True), (v039, "neev_kr", "", True),
            (ax1, "", "", True), (ax1, "ax1_kr", "", True),
            (shared, "/system/onebin/ax1_kr", "ax1_kr", True),
            ("NEEV.KOR.0000.V040.001.261103", "neev_kr", "", True),
            ("NEEV.KOR.0000.V040.001.261103", "", "", False),
            ("AX1.KOR.S5W_M.V040.001.261103", "ax1_kr", "", True),
            ("HYUNDAI.KOR.0000.V040.001.261103", "ax1_kr", "", True),
            ("HYUNDAI.KOR.0000.V040.001.261103", "nx4_kr", "", False),
            (shared, "", "", False), (shared, "nx4_kr", "", False),
            (v039, "neev_kr", "ax1_kr", False), (ax1, "neev_kr", "", False),
            (v039.replace("260902", "260901"), "neev_kr", "", False),
        ]:
            with self.subTest(firmware=firmware, targetdir=targetdir, onebindir=onebindir):
                for key, value in (("ro.build.product", firmware), ("ro.mobis.targetdir", targetdir),
                                   ("ro.mobis.onebindir", onebindir)):
                    (props / key).write_text(value, encoding="ascii")
                # Each new install starts with both modules. A rejected vehicle
                # must not modify the staging directory.
                ev.write_bytes(ev_bytes)
                result = subprocess.run([*runner, qemu, pkg / "bin/DCore", "hook", "pre"], env=env, cwd=pkg,
                                        capture_output=True, text=True, timeout=20)
                self.assertEqual(result.returncode == 0, allowed, result.stderr)
                self.assertEqual(common.read_bytes(), climate_bytes)
                self.assertEqual(ev.exists(), not allowed or firmware.startswith("NEEV."))
                if ev.exists():
                    self.assertEqual(ev.read_bytes(), ev_bytes)
                if not allowed:
                    self.assertIn("펌웨어 버전을 확인해주세요", result.stderr)


if __name__ == "__main__":
    unittest.main()
