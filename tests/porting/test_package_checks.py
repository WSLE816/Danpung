# SPDX-License-Identifier: GPL-3.0-or-later
"""Native 전용 조립과 배포 검사의 거절 조건. 잘못된 ZIP은 건너뛰지 않고 오류가 되어야 한다."""
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
import cp_history_check as history  # noqa: E402
import package_format as fmt  # noqa: E402
import package_usb  # noqa: E402
import run_tests  # noqa: E402
import verify_native_assembly_package as replay  # noqa: E402
import verify_universal_pre as preinstall  # noqa: E402
import workflow_preflight as preflight  # noqa: E402
from tests.porting.test_qualify import SAFE, TIERS, evidence_files, native_zip, qualification, zip_bytes  # noqa: E402

DESCRIPTOR = b"[nemesis]\nversion=1.0\ntype=install\npath=packages/danpung.zip\n"
INSTALL = f"Danpung_{fmt.VERSION}_Native_Install.zip"
OLD_ONLY = "형식 2가 아닌 Native ZIP은 공개한 1.0.3-r4 설치본만 받습니다"


def repacked(archive, members=None, drop=(), **receipt):
    """영수증과 내부 멤버를 바꾸고 지문은 모두 다시 맞춘다. 지문이 아니라 내용 검사로 거절되는지 본다."""
    outer = fmt.read_zip(archive)
    inner = {k: v for k, v in {**fmt.read_zip(outer["packages/danpung.zip"]), **(members or {})}.items() if v is not None}
    outer["packages/danpung.zip"] = zip_bytes(inner)
    row = {k: v for k, v in json.loads(outer["BUILD_RECEIPT.json"]).items() if k not in drop}
    row.update({"package_sha256": fmt.sha256(outer["packages/danpung.zip"]), "payload_sha256": fmt.payload_sha256(inner),
                "members": {k: fmt.sha256(v) for k, v in inner.items()}, "outer_sources": 0, **receipt})
    return zip_bytes({**outer, "NEMESIS.data": DESCRIPTOR, "BUILD_RECEIPT.json": json.dumps(row)})


def old_format(archive):
    """형식 2의 ZIP을 이전 형식으로 고쳐 쓴다."""
    return repacked(archive, drop=("receipt_format", "arm_tests"), host_os="linux", qemu_arm_verified=True)


def other_kinds():
    """Native가 아닌 ZIP. 앞의 셋은 이전 빌드가 만들던 구성이고 마지막은 variant만 지운 것이다."""
    drop = ("receipt_format", "arm_tests", "native_rule_count", "fast_delta_count")
    for variant, tier, marks in (("fast", "official-release", {"fast_delta_count": 63}), ("universal", "official-release", {}),
                                 ("fast", "fast-test", {"test_build": True, "fast_delta_count": 14, "neev_fast_test": True})):
        build = f"{fmt.LABEL} variant={variant} tier={tier}".encode()
        yield f"{variant} {tier}", repacked(native_zip(), {"BUILD": build}, drop, package_variant=variant, build_tier=tier, **marks)
    yield "표시 없음", repacked(native_zip(), drop=(*drop, "package_variant"))


class ReleaseCheckTests(unittest.TestCase):
    def setUp(self):
        self.folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.safe = self.folder / fmt.SAFEMODE_NAME

    def place(self, data, name=INSTALL):
        """설치 ZIP과 함께 배포하는 SafeMode ZIP, 시험 영수증, 근거를 한 폴더에 둔다."""
        for old in self.folder.iterdir():
            old.unlink()
        files = evidence_files(data)
        for path, raw in ((name, data), (fmt.SAFEMODE_NAME, SAFE), *files.items(),
                          (fmt.QUALIFICATION_NAME, json.dumps(qualification(data, files)).encode())):
            (self.folder / path).write_bytes(raw)
        return self.folder / name

    def errors(self, archive, **options):
        return preflight.check_archive_contract(archive, **options)["errors"]

    def test_old_format_is_accepted_only_for_the_published_file(self):
        for tier in TIERS:
            new = native_zip(tier)
            archive = self.place(new)
            accepted = self.errors(archive)
            self.assertNotIn(OLD_ONLY, accepted)
            archive.write_bytes(old_format(new))
            for name in (fmt.QUALIFICATION_NAME, *fmt.EVIDENCE):
                (self.folder / name).unlink()
            with self.subTest(tier=tier, case="고쳐 쓴 ZIP"):
                self.assertIn(OLD_ONLY, self.errors(archive))
            with self.subTest(tier=tier, case="공개한 ZIP"), \
                    patch.object(fmt, "PUBLISHED_FORMAT_1", fmt.sha256(archive.read_bytes())):
                self.safe.unlink()  # 공개한 ZIP은 SafeMode ZIP과 함께 배포하지 않았다.
                self.assertLessEqual(set(self.errors(archive)), set(accepted))
                archive.write_bytes(repacked(archive.read_bytes(), commit="b" * 40))
                self.assertIn(OLD_ONLY, self.errors(archive))

    def test_published_file_pin_matches_the_release_tag(self):
        note = subprocess.run(["git", "tag", "-l", "--format=%(contents)", "v1.0.3-r4"], cwd=ROOT, capture_output=True,
                              text=True, encoding="utf-8").stdout
        if not note.strip():
            self.skipTest("이 체크아웃에 v1.0.3-r4 태그가 없음")
        self.assertIn(f"{fmt.PUBLISHED_FORMAT_1}  Danpung_1.0.3-r4_Native_Install.zip", note)

    def test_safemode_next_to_the_archive_must_be_the_one_in_the_receipt(self):
        for tier in TIERS:
            archive = self.place(native_zip(tier))
            accepted = set(self.errors(archive))
            for data, message in ((None, "SafeMode ZIP이 없습니다"), (SAFE + b"x", "safemode_sha256과 다릅니다")):
                self.safe.unlink() if data is None else self.safe.write_bytes(data)
                with self.subTest(tier=tier, message=message):
                    added, = set(self.errors(archive)) - accepted
                    self.assertIn(message, added)
            archive.write_bytes(old_format(native_zip(tier)))
            with self.subTest(tier=tier, case="공개한 ZIP 옆의 다른 SafeMode"), \
                    patch.object(fmt, "PUBLISHED_FORMAT_1", fmt.sha256(archive.read_bytes())):
                self.assertTrue([e for e in self.errors(archive) if "safemode_sha256과 다릅니다" in e])

    def test_qualified_release_must_carry_its_install_name(self):
        candidate = INSTALL.replace("_Install", "_Verification")
        release, trial = native_zip("official-release"), native_zip("fast-test")
        accepted = set(self.errors(self.place(release)))
        added, = set(self.errors(self.place(release, candidate))) - accepted
        self.assertIn("후보 이름", added)
        # 시험본에는 이 규칙이 없고, 시험 전의 정식 후보는 영수증이 없다는 이유로 거절한다.
        self.assertEqual(set(self.errors(self.place(trial, candidate))), set(self.errors(self.place(trial))))
        archive = self.place(release, candidate)
        (self.folder / fmt.QUALIFICATION_NAME).unlink()
        self.assertTrue([e for e in self.errors(archive) if "시험 영수증이 없습니다" in e])


class NativeOnlyTests(unittest.TestCase):
    def setUp(self):
        self.path = Path(self.enterContext(tempfile.TemporaryDirectory())) / "candidate.zip"

    def test_other_archives_are_errors_in_every_checker(self):
        for name, data in other_kinds():
            self.path.write_bytes(data)
            receipt = json.loads(fmt.read_zip(data)["BUILD_RECEIPT.json"])
            with self.subTest(kind=name, checker="CP 회귀"), self.assertRaisesRegex(ValueError, "Native 후보 ZIP이 아닙니다"):
                history.archive_inventory(self.path)
            with self.subTest(kind=name, checker="배포 점검"):
                result = preflight.check_archive_contract(self.path)
                self.assertEqual(result["status"], "FAIL")
                self.assertTrue([e for e in result["errors"] if "Native 설치 ZIP이 아닙니다" in e], result["errors"])
            with self.subTest(kind=name, checker="재생기"), patch.object(replay, "check_stock"), \
                    self.assertRaisesRegex(ValueError, "Native 설치 ZIP의 영수증이 아닙니다"):
                replay.verify(self.path, {}, None, None)
            with self.subTest(kind=name, checker="설치 전 검사"), self.assertRaisesRegex(RuntimeError, "native rule set"):
                preinstall.verify_selection(self.path, [], None, None, self.path.with_name("work"), native=True)
            with self.subTest(kind=name, checker="체인"), self.assertRaisesRegex(ValueError, "티어 불일치"), \
                    patch.object(history, "native_chain_tier", return_value=receipt["build_tier"]):
                (self.path.parent / "chain-receipt.json").write_text("{}", encoding="utf-8")
                history.resolve_installed_native_dir(self.path.parent, self.path)

    def test_build_line_of_another_kind_is_an_error(self):
        for build in ("variant=fast tier=official-release", "variant=universal tier=official-release",
                      "variant=native tier=fast-test native_test=1", "variant=native tier=official-release universal_test=1",
                      "variant=native tier=official-release\nvariant=fast"):
            self.path.write_bytes(repacked(native_zip(), {"BUILD": f"{fmt.LABEL} {build}\n".encode()}))
            with self.subTest(build=build, checker="CP 회귀"), self.assertRaisesRegex(ValueError, "Native BUILD"):
                history.archive_inventory(self.path)
            with self.subTest(build=build, checker="배포 점검"):
                self.assertTrue([e for e in preflight.check_archive_contract(self.path)["errors"] if "Native BUILD" in e])

    def test_chain_of_another_kind_is_an_error(self):
        chain = self.path.parent
        for receipt in ({}, {"stages": {"package": {"install_zips": {"fast": {"sha256": "0" * 64}}}}},
                        {"universal_test": True, "stages": {"package": {"install_zip_sha256": "0" * 64}}}):
            (chain / "chain-receipt.json").write_text(json.dumps(receipt), encoding="utf-8")
            with self.subTest(receipt=receipt), self.assertRaisesRegex(ValueError, "Native ZIP을 만든 기록이 아닙니다"):
                history.resolve_installed_native_dir(chain)

    def test_replay_compares_the_receipt_with_the_package_inside(self):
        def refused(message, tier="official-release", drop=(), **receipt):
            self.path.write_bytes(repacked(native_zip(tier), drop=drop, **receipt))
            with self.subTest(tier=tier, receipt=receipt), patch.object(replay, "check_stock"), \
                    patch.object(replay, "verify_checkout"), self.assertRaisesRegex(ValueError, message):
                replay.verify(self.path, {}, None, None)

        refused("Native BUILD", build_tier="fast-test", native_test=True, test_build=True)
        refused("Native BUILD", "fast-test", ("native_test", "test_build"), build_tier="official-release")
        for value in ("0" * 64, None):
            refused("payload checksum", payload_sha256=value)

    def test_replay_accepts_only_fourteen_rules_and_no_other_dex_input(self):
        plan = b"DNP1\x01\x00\x00\x00" + bytes(33)
        rows = "".join(f"{fmt.sha256(plan)}  {name}\n" for name in sorted(fmt.DEX_NATIVE_RULES)).encode("ascii")
        rules = {fmt.DEX_NATIVE_TOOL: b"\x7fELF\x01\x01" + bytes(10) + b"\x02\x00\x28\x00" + bytes(32)
                 + f"DANPUNG-DNP1|{fmt.sha256(rows)}".encode("ascii"),
                 **dict.fromkeys(fmt.DEX_NATIVE_RULES, plan)}
        table = fmt.LP_ROLES["danpung"][1]
        good = {**rules, fmt.DEX_NATIVE_INDEX: fmt.native_dex_index(rules), "bin/lp-danpung": b"tool", table: b""}

        def verify(members=None, deltas=0, **receipt):
            self.path.write_bytes(repacked(native_zip(), {**good, **(members or {})}, **receipt))
            with patch.object(replay, "check_stock"), patch.object(replay, "verify_checkout"), \
                    patch.object(fmt, "lp_table_rows", side_effect=lambda inner, role: inner[table].splitlines()), \
                    patch.object(fmt, "validate_nemesis_meta", return_value={"dex_engine": "exec", "fast_delta_count": deltas}):
                replay.verify(self.path, {}, None, None)

        # 규칙 구성을 통과하면 다음 검사인 실행 권한에서 멈춘다. 합성 ZIP에는 권한이 없다.
        with self.assertRaisesRegex(ValueError, "lp-danpung mode"):
            verify()
        rule = fmt.DEX_NATIVE_RULES[0]
        for name, members in (("LPD1 델타", {"patches/a.lpd": b"LPD1"}), ("지문 팩", {"files/porter/fp/a.zip": b"x"}),
                              ("세대별 팩", {"files/porter-v040/fp/a.zip": b"x"}), ("빠진 규칙", {rule: None}),
                              ("바뀐 규칙", {rule: plan + b"x"}), ("바뀐 목록", {fmt.DEX_NATIVE_INDEX: b"x"}),
                              ("델타 행", {table: b"odex|HKMC_GPM"})):
            with self.subTest(name), self.assertRaisesRegex((ValueError, SystemExit), "Native DEX|Native requires"):
                verify(members)
        for options in ({"deltas": 63}, {"dex_engine": "dex"}):
            with self.subTest(options), self.assertRaisesRegex(ValueError, "Native DEX 규칙 구성|Native 패키지의 엔진"):
                verify(**options)


class PackageModeTests(unittest.TestCase):
    def test_removed_modes_and_registered_external_profiles_are_refused(self):
        for mode in ("fast", "universal", "both", "", None):
            with self.subTest(mode=mode), self.assertRaisesRegex(ValueError, "지원하지 않는 패키징 모드"):
                package_usb.build(package_usb.REFERENCE, None, mode=mode)
        with self.assertRaises(TypeError):
            package_usb.build(package_usb.REFERENCE, None)
        for key, profile in fmt.OFFICIAL_PROFILES.items():
            with self.subTest(profile=key), self.assertRaisesRegex(ValueError, "--mode native로 조립"):
                package_usb.build(ROOT / "profiles" / profile / "profile.json", ROOT, mode="external")

    def test_command_line_builds_only_named_candidates(self):
        for options, message in (([], "--mode native 또는 --mode external"), (["--mode", "universal"], "invalid choice"),
                                 (["--mode", "native"], "qualify.py"), (["--mode", "external"], "qualify.py"),
                                 (["--mode", "native", "--safemode-only"], "--mode 없이")):
            errors = io.StringIO()
            with self.subTest(options=options), patch.object(sys, "argv", ["package_usb.py", "--output", "x", *options]), \
                    contextlib.redirect_stderr(errors), self.assertRaises(SystemExit) as stop:
                package_usb.main()
            self.assertEqual(stop.exception.code, 2)
            self.assertIn(message, errors.getvalue())

    def test_a_template_built_from_other_sources_or_not_pinned_is_refused(self):
        engine = package_usb.check_templates()
        for name, value, message in (("source_hashes", lambda: {}, "ARM 도구와 소스 지문"), ("TEMPLATE_PATH", Path(__file__), "ARM 도구와 소스 지문")):
            with self.subTest(name), patch.object(package_usb, "template_engine", return_value=engine), \
                    patch.object(engine, name, value), self.assertRaisesRegex(ValueError, message):
                package_usb.check_templates()
        for name in package_usb.TEMPLATE_PINS:
            with self.subTest(name), patch.dict(package_usb.TEMPLATE_PINS, {name: Path(__file__)}), \
                    self.assertRaisesRegex(ValueError, "템플릿 핀 불일치: " + name):
                package_usb.check_templates()

    def test_candidates_never_get_the_install_name(self):
        for mode, tag in (("native", "_Native_Test"), ("external", "")):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as folder:
                out = Path(folder) / "usb"
                built = {f"Danpung_{fmt.VERSION}{tag}_Install.zip": b"zip", fmt.SAFEMODE_NAME: SAFE}
                with patch.object(package_usb, "build", return_value=built), contextlib.redirect_stdout(io.StringIO()), \
                        patch.object(sys, "argv", ["package_usb.py", "--mode", mode, "--verification-only", "--output", str(out)]):
                    package_usb.main()
                self.assertEqual({p.name for p in out.iterdir()},
                                 {f"Danpung_{fmt.VERSION}{tag}_Verification.zip", fmt.SAFEMODE_NAME, "SHA256SUMS"})


class SuiteStatusTests(unittest.TestCase):
    """한 묶음의 실패가 다른 묶음의 결과를 덮거나 통과로 바꾸지 않는다."""

    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        (self.root / "tests").mkdir()
        (self.root / "tests/__init__.py").touch()
        self.enterContext(patch.object(run_tests, "bind", return_value={"archive_sha256": "a"}))
        self.enterContext(patch.object(run_tests, "fingerprints", return_value={"archive_sha256": "a"}))
        self.checkout = self.enterContext(patch.object(run_tests, "checkout", return_value={}))
        self.enterContext(patch.object(run_tests, "TIMING", {}))

    def run_suites(self, **bodies):
        modules = {}
        for suite, body in bodies.items():
            (self.root / f"tests/test_{suite}.py").write_text(
                "import os, unittest\nclass Case(unittest.TestCase):\n    def test_first(self): pass\n"
                f"    def test_second(self): {body}\n", encoding="utf-8")
            modules[suite] = (f"tests/test_{suite}.py",)
        with patch.object(run_tests, "SUITES", modules):
            receipt = run_tests.run(tuple(modules), root=self.root, archive=self.root, chain_out=self.root,
                                    d_native_dir=self.root, env=dict(os.environ), jobs=2,
                                    logs=Path(tempfile.mkdtemp(dir=self.root)) / "logs")
        with contextlib.redirect_stdout(io.StringIO()) as shown:
            run_tests.report(receipt)
        for suite, row in receipt["suites"].items():
            self.assertRegex(shown.getvalue(), rf"(?m)^{suite} +{row['status']} ")
        return receipt["status"], {suite: row["status"] for suite, row in receipt["suites"].items()}

    def test_each_suite_keeps_its_own_result(self):
        good, bad, dead, skip = "pass", "self.fail()", "os._exit(0)", "self.skipTest('입력 없음')"
        self.assertEqual(self.run_suites(one=good, two=good), ("PASS", {"one": "PASS", "two": "PASS"}))
        self.assertEqual(self.run_suites(one=good, two=bad, three=dead, four=skip),
                         ("FAIL", {"one": "PASS", "two": "FAIL", "three": "FAIL", "four": "INCOMPLETE"}))
        self.assertEqual(self.run_suites(one=good, four=skip), ("INCOMPLETE", {"one": "PASS", "four": "INCOMPLETE"}))

    def test_changed_inputs_fail_every_suite(self):
        self.checkout.return_value = {"commit": "b" * 40}
        self.assertEqual(self.run_suites(one="pass", two="pass"), ("FAIL", {"one": "FAIL", "two": "FAIL"}))

    def test_skip_is_resolved_only_by_a_sound_suite(self):
        """같은 시험을 다른 묶음이 통과시켰더라도 그 묶음의 기록에 문제가 있으면 건너뜀으로 남는다."""
        row = {"seconds": 0}
        results = {"core": {"t": {**row, "result": "skip", "reason": "입력 없음"}}, "codec": {"t": {**row, "result": "ok"}}}
        for problems, statuses in (([], ("PASS", "PASS")), (["작업자가 비정상 종료했습니다"], ("INCOMPLETE", "FAIL"))):
            plan = {suite: {"t": "m"} for suite in results}
            with patch.object(run_tests, "SUITES", dict.fromkeys(plan, ())), patch.object(run_tests, "collect", return_value=plan), \
                    patch.object(run_tests, "execute", return_value=(results, [], {"core": [], "codec": problems})):
                receipt = run_tests.run(tuple(plan), root=self.root, archive=self.root, chain_out=self.root, d_native_dir=self.root,
                                        env={}, jobs=1, logs=Path(tempfile.mkdtemp(dir=self.root)) / "logs")
            self.assertEqual(tuple(row["status"] for row in receipt["suites"].values()), statuses)
            self.assertEqual(receipt["status"], "FAIL" if problems else "PASS")


if __name__ == "__main__":
    unittest.main()
