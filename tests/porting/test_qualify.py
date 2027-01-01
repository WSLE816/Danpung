# SPDX-License-Identifier: GPL-3.0-or-later
"""조립과 시험을 나눈 Native 체인: 넘겨받기, 시험 영수증, 회귀의 실행 조건, 출고 점검의 거절 조건."""
import contextlib
from contextlib import ExitStack
import copy
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
import time
import types
import unittest
from unittest.mock import Mock, patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
import cp_history_check as history  # noqa: E402
import package_format as fmt  # noqa: E402
import qualify  # noqa: E402
import run_tests  # noqa: E402
import rust_again  # noqa: E402
import workflow_preflight as preflight  # noqa: E402

COMMIT = "a" * 40
SAFE = b"safe"
TIERS = ("official-release", "fast-test")


def zip_bytes(members):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as z:
        for name, content in members.items():
            z.writestr(name, content)
    return data.getvalue()


def native_receipt(tier="official-release", **changes):
    trial = {"native_test": True, "test_build": True} if tier == "fast-test" else {}
    return {"package_variant": "native", "build_tier": tier, "dex_engine": "exec", "native_rule_count": 14,
            "fast_delta_count": 0, "profile": fmt.OFFICIAL_PROFILES["neev"], "receipt_format": 2,
            "arm_tests": "separate-receipt", "commit": COMMIT, "product_commit": COMMIT, "test_commit": COMMIT,
            "safemode_sha256": fmt.sha256(SAFE), **trial, **changes}


def native_zip(tier="official-release", *, core=b"core", **changes):
    mark = " native_test=1" if tier == "fast-test" else ""
    members = {"BUILD": f"{fmt.LABEL} variant=native livepatch=1.17.4 tier={tier}{mark}".encode(), "bin/DCore": core, "NEMESIS.data": b"",
               **{f"files/lib/0000000{i}/{name}": name.encode() for i, name in enumerate(fmt.ACTIVE_D_LIBS)}}
    inner = zip_bytes(members)
    receipt = native_receipt(tier, package_sha256=fmt.sha256(inner), payload_sha256=fmt.payload_sha256(members), **changes)
    return zip_bytes({"NEMESIS.data": b"", "packages/danpung.zip": inner, "BUILD_RECEIPT.json": json.dumps(receipt)})


def sealed(report):
    return dict(report, self_sha256=fmt.qualification_digest(report))


def suite_receipt(identity, products, chain_sha, history_sha, **changes):
    """tools/run_tests.py가 남기는 항목 가운데 시험 단계가 읽는 것."""
    need = {name.removeprefix("suite_"): fmt.CHAIN_TESTS[name] for name in fmt.SUITE_TESTS}
    rows = {name: {"status": "PASS", "collected": count, "ran": count, "in_strict_receipt": 0, "passed": count, "skipped": 0, "failed": 0}
            for name, count in need.items()}
    rows["settings"].update(ran=115, passed=115, in_strict_receipt=75)
    rows["core"].update(passed=91, skipped=3)
    return {"schema": 1, "status": "PASS", "archive_sha256": identity["archive_sha256"], "chain_receipt_sha256": chain_sha,
            "d_native": products, "commit": identity["commit"], "clean": True, "suites_not_run": [], "problems": [],
            "unresolved_skips": {}, "suites": rows,
            "strict_receipt": {"receipt_sha256": history_sha, "status": "verified", "reason": None}, **changes}


def device_receipt(identity, products, chain_sha, **changes):
    return {"schema": 1, "status": "PASS", "archive_sha256": identity["archive_sha256"], "chain_receipt_sha256": chain_sha,
            "d_native": products, "commit": identity["commit"], "tool_sha256": run_tests.DEVICE_TOOL_SHA256, "host": {"os": "linux", "qemu": "q"},
            "tests": {name.removeprefix("device_"): {"status": "PASS", "count": fmt.required_tests(identity["build_tier"])[name],
                                                     "seconds": 1.0, "detail": {}}
                      for name in fmt.DEVICE_TESTS}, **changes}


def history_receipt(identity, **changes):
    passed = [str(i) for i in range(fmt.CHAIN_TESTS[fmt.CP_HISTORY])]
    return {"status": "PASS", "archive_sha256": identity["archive_sha256"], "commit": identity["commit"],
            "strict_all_engines": True, "passed": passed, "required_variants": passed[:148],
            "failed": [], "missing": [], "skipped": [], **changes}


def evidence_files(archive, **changes):
    """설치 ZIP 옆에 두는 네 영수증. changes로 한 영수증의 항목을 바꾼다."""
    _, identity, products = fmt.archive_identity(archive)
    raw = {}

    def put(name, value):
        raw[name] = json.dumps({**value, **changes.get(name, {})}).encode()
        return fmt.sha256(raw[name])

    chain, history, suites, device = fmt.EVIDENCE
    chain_sha = put(chain, {"test_state": fmt.TEST_STAGE, "commit": identity["commit"], "stages": {"package": {
        "install_zip_sha256": identity["archive_sha256"], "cp_history": fmt.QUALIFICATION_NAME}}})
    history_sha = put(history, history_receipt(identity))
    put(suites, suite_receipt(identity, products, chain_sha, history_sha))
    put(device, device_receipt(identity, products, chain_sha))
    return raw


def qualification(archive, files=None, **changes):
    _, identity, products = fmt.archive_identity(archive)
    tests = {name: {"status": "PASS", "count": count} for name, count in fmt.required_tests(identity["build_tier"]).items()}
    tests["d_native"].update(g_elf5_runs=fmt.G_ELF5_RUNS)
    tests[fmt.CP_HISTORY].update(failed=0, missing=0, skipped=0)
    tests["rust_rebuild"].update(products=dict.fromkeys(fmt.RUST_PRODUCTS, "not-required"), tag="v1.0.0-r1", tag_commit="c" * 40,
                                 template_runs=dict(fmt.TEMPLATE_RUNS))
    return sealed({
        "schema": 1, "status": "PASS", **identity, "handover_sha256": "1" * 64, "chain_receipt_sha256": "2" * 64,
        "d_native": {"products": products, "link_test_ran": True, "selftest_ran": True},
        "host": {"os": "linux", "qemu": "qemu-arm version 8.2.2"}, "tests": tests,
        "evidence": {name: fmt.sha256(data) for name, data in (files or evidence_files(archive)).items()}, **changes})


def altered(report, *path, value):
    """한 항목을 바꾸고 지문까지 다시 계산한다. 지문이 아니라 내용 검사로 거절되는지 본다."""
    changed = copy.deepcopy(report)
    row = changed
    for key in path[:-1]:
        row = row[key]
    if value is None:
        del row[path[-1]]
    else:
        row[path[-1]] = value
    return sealed(changed)


class ReceiptFormatTests(unittest.TestCase):
    def test_format_two_is_explicit_and_never_mixed_with_the_old_fields(self):
        for tier in TIERS:
            good = native_receipt(tier)
            self.assertTrue(fmt.native_receipt(good))
            self.assertTrue(fmt.separate_tests(good))
            self.assertEqual(fmt.native_test_receipt(good), tier == "fast-test")
            for change in ({"receipt_format": 1}, {"receipt_format": 3}, {"receipt_format": "2"}, {"receipt_format": 2.0},
                           {"receipt_format": True}, {"arm_tests": "passed"}, {"arm_tests": True}, {"host_os": "linux"},
                           {"host_os": "windows-native"}, {"qemu_arm_verified": True}, {"qemu_arm_verified": False},
                           {"host_os": "linux", "qemu_arm_verified": True}):
                with self.subTest(tier=tier, change=change), self.assertRaises(ValueError):
                    fmt.native_receipt({**good, **change})
            for missing in (("receipt_format",), ("arm_tests",), ("receipt_format", "arm_tests")):
                with self.subTest(tier=tier, missing=missing), self.assertRaises(ValueError):
                    fmt.native_receipt({k: v for k, v in good.items() if k not in missing})

    def test_old_form_stays_strict_and_other_variants_cannot_use_format_two(self):
        old = {k: v for k, v in native_receipt().items() if k not in ("receipt_format", "arm_tests")}
        self.assertTrue(fmt.native_receipt(dict(old, host_os="linux", qemu_arm_verified=True)))
        for host, verified in (("linux", False), ("windows-native", True), ("windows-native", False), ("linux", 1), (None, True)):
            with self.subTest(host=host, verified=verified), self.assertRaises(ValueError):
                fmt.native_receipt(dict(old, host_os=host, qemu_arm_verified=verified))
        for variant in ("fast", "universal"):
            for keys in ({"receipt_format": 2}, {"arm_tests": "separate-receipt"},
                         {"receipt_format": 2, "arm_tests": "separate-receipt"}):
                with self.subTest(variant=variant, keys=keys), self.assertRaises(ValueError):
                    history.check_universal_build({"package_variant": variant, "build_tier": "fast-test", **keys}, b"")


class QualificationTests(unittest.TestCase):
    def test_passes_only_for_its_own_zip(self):
        for tier in TIERS:
            archive = native_zip(tier)
            report = qualification(archive)
            self.assertIs(fmt.check_qualification(report, archive), report)
            others = (native_zip(tier, core=b"other"), native_zip(tier, commit="b" * 40),
                      native_zip(TIERS[tier == TIERS[0]]))
            for other in others:
                with self.assertRaisesRegex(ValueError, "다른 ZIP"):
                    fmt.check_qualification(report, other)

    def test_old_form_zip_has_no_qualification(self):
        archive = native_zip()
        old = {k: v for k, v in native_receipt().items() if k not in ("receipt_format", "arm_tests")}
        outer = fmt.read_zip(archive)
        outer["BUILD_RECEIPT.json"] = json.dumps(dict(old, host_os="linux", qemu_arm_verified=True))
        with self.assertRaisesRegex(ValueError, "형식 2"):
            fmt.check_qualification(qualification(archive), zip_bytes(outer))

    def test_every_missing_failed_or_short_test_is_refused(self):
        archive = native_zip()
        good = qualification(archive)
        for name, count in fmt.required_tests("official-release").items():
            for value in (None, {"status": "NOT_RUN", "count": 0}, {"status": "FAIL", "count": count},
                          {"status": "RUNNING", "count": count}, "PASS",
                          dict(good["tests"][name], count=count - 1), dict(good["tests"][name], count=str(count)),
                          dict(good["tests"][name], count=True)):
                with self.subTest(name=name, value=value), self.assertRaises(ValueError):
                    fmt.check_qualification(altered(good, "tests", name, value=value), archive)
            more = altered(good, "tests", name, "count", value=count + 5)
            with self.subTest(name=name, extra=True):
                if name in fmt.MINIMUM_TESTS:
                    self.assertIs(fmt.check_qualification(more, archive), more)
                else:
                    with self.assertRaises(ValueError):
                        fmt.check_qualification(more, archive)
        for value in (None, 0, fmt.G_ELF5_RUNS - 1, str(fmt.G_ELF5_RUNS), True):
            with self.subTest(runs=value), self.assertRaisesRegex(ValueError, "QEMU"):
                fmt.check_qualification(altered(good, "tests", "d_native", "g_elf5_runs", value=value), archive)
        # 정식판에만 있는 올리기 시험이 빠지면 시험본의 건수를 채워도 거절한다.
        trial = native_zip("fast-test")
        hooks = {"status": "PASS", "count": fmt.CHAIN_TESTS["device_hooks"]}
        fmt.check_qualification(altered(qualification(trial), "tests", "device_hooks", value=hooks), trial)
        with self.assertRaisesRegex(ValueError, "device_hooks"):
            fmt.check_qualification(altered(good, "tests", "device_hooks", value=hooks), archive)
        for key in ("failed", "missing", "skipped"):
            for value in (1, None, False):
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    fmt.check_qualification(altered(good, "tests", fmt.CP_HISTORY, key, value=value), archive)
        with self.assertRaises(ValueError):
            fmt.check_qualification(altered(good, "tests", "extra", value={"status": "PASS", "count": 1}), archive)

    def test_table_covers_every_suite_device_group_and_the_r4_counts(self):
        self.assertEqual({name.removeprefix("suite_") for name in fmt.SUITE_TESTS}, set(run_tests.SUITES))
        self.assertEqual(fmt.DEVICE_TESTS, ("device_guest", "device_hooks", "device_arm"))
        self.assertEqual(set(fmt.AFTER_HISTORY), {"host", *fmt.SUITE_TESTS, *fmt.DEVICE_TESTS})
        self.assertEqual(fmt.MINIMUM_TESTS, {fmt.CP_HISTORY, *fmt.AFTER_HISTORY})
        # porting만 r4(143건)와 다르다. Fast·Universal 시험이 빠지고 Native 후보 시험이 들어왔다.
        self.assertEqual([fmt.CHAIN_TESTS[name] for name in (
            "d_native", "stock", "rule_port", "profile_pins", "native_restore", "preinstall", "dex_comparison", "repeat_assembly",
            "second_assembly", "rust_rebuild", fmt.CP_HISTORY, "host", *fmt.SUITE_TESTS, *fmt.DEVICE_TESTS)],
            [5, 9, 9, 9, 9, 9, 63, 3, 2, 8, 271, 53, 190, 94, 141, 167, 9, 72, 54, 44])
        self.assertEqual(fmt.required_tests("fast-test"), fmt.CHAIN_TESTS)
        self.assertEqual(fmt.required_tests("official-release"), {**fmt.CHAIN_TESTS, "device_hooks": 57})
        self.assertEqual(fmt.G_ELF5_RUNS, 50)

    def test_rust_products_need_a_compile_or_the_tag_they_equal(self):
        archive = native_zip(version="1.0.4-r0")
        good = qualification(archive)
        states = good["tests"]["rust_rebuild"]["products"]
        for products, tag, commit, ok in (
                (dict.fromkeys(states, "compiled"), None, None, True), (states, "v1.0.0-r1", "c" * 40, True),
                (states, None, "c" * 40, False), (states, "", "c" * 40, False), (states, "v1.0.0-r1", None, False),
                (states, "v1.0.0-r1", "c" * 39, False), (states, "v1.0.4-r0", "c" * 40, False), (dict(states, extra="compiled"), "v1.0.0-r1", "c" * 40, False),
                ({k: v for k, v in states.items() if k != "bin/DCore"}, "v1.0.0-r1", "c" * 40, False),
                (dict(states, **{"bin/DCore": "skipped"}), "v1.0.0-r1", "c" * 40, False), (None, "v1.0.0-r1", "c" * 40, False)):
            row = {"status": "PASS", "count": len(states), "products": products, "tag": tag, "tag_commit": commit,
                   "template_runs": fmt.TEMPLATE_RUNS}
            report = altered(good, "tests", "rust_rebuild", value=row)
            with self.subTest(products=products, tag=tag, commit=commit):
                if ok:
                    self.assertIs(fmt.check_qualification(report, archive), report)
                else:
                    with self.assertRaisesRegex(ValueError, "Rust"):
                        fmt.check_qualification(report, archive)
        for runs in (None, {}, {"lp-danpung": 17}, {**fmt.TEMPLATE_RUNS, "lp-native-porter": 13}, 31):
            with self.subTest(runs=runs), self.assertRaisesRegex(ValueError, "거부 시험"):
                fmt.check_qualification(altered(good, "tests", "rust_rebuild", "template_runs", value=runs), archive)

    def test_edited_foreign_host_or_unbound_records_are_refused(self):
        archive = native_zip()
        good = qualification(archive)
        for change in (dict(good, tests=dict(good["tests"], stock={"status": "PASS", "count": 9, "note": "edited"})),
                       dict(good, handover_sha256="9" * 64)):
            with self.assertRaisesRegex(ValueError, "기록 뒤에"):
                fmt.check_qualification(change, archive)
        for path, value in ((("status",), "FAIL"), (("status",), "RUNNING"), (("schema",), 2), (("schema",), True),
                            (("commit",), "b" * 40), (("archive_sha256",), "0" * 64), (("handover_sha256",), "x"),
                            (("chain_receipt_sha256",), None), (("note",), "extra"), (("host", "os"), "windows"),
                            (("host", "qemu"), ""), *((("evidence", name), None) for name in fmt.EVIDENCE),
                            (("evidence", "device-receipt.json"), "x"), (("evidence", "extra.json"), "0" * 64),
                            (("d_native", "products", "bin/DCore"), "0" * 64), (("d_native", "link_test_ran"), False),
                            (("d_native", "selftest_ran"), False)):
            with self.subTest(path=path, value=value), self.assertRaises(ValueError):
                fmt.check_qualification(altered(good, *path, value=value), archive)
        for value in (None, [], "PASS", {}):
            with self.assertRaises(ValueError):
                fmt.check_qualification(value, archive)

    def test_evidence_must_be_the_passing_record_of_the_same_zip_chain_and_commit(self):
        archive = native_zip()
        chain, history, suites, device = fmt.EVIDENCE
        good = evidence_files(archive)
        pin = run_tests.DEVICE_TOOL_SHA256
        fmt.check_evidence(qualification(archive, good), good, pin)
        for name in fmt.EVIDENCE:
            report = qualification(archive, good)
            with self.subTest(missing=name), self.assertRaisesRegex(ValueError, "없습니다"):
                fmt.check_evidence(report, {k: v for k, v in good.items() if k != name}, pin)
            with self.subTest(changed=name), self.assertRaisesRegex(ValueError, "지문"):
                fmt.check_evidence(report, {**good, name: good[name] + b" "}, pin)
        rows = json.loads(good[suites])["suites"]
        tests = json.loads(good[device])["tests"]
        package = json.loads(good[chain])["stages"]["package"]
        foreign = {"libDLanes.so": "0" * 64}
        for name, change in (
                (chain, {"test_state": "passed"}), (chain, {"test_state": "pending"}), (chain, {"commit": "b" * 40}),
                (chain, {"stages": {"package": dict(package, install_zip_sha256="0" * 64)}}),
                (chain, {"stages": {"package": dict(package, cp_history="pending")}}), (chain, {"stages": {}}),
                (history, {"status": "FAIL"}), (history, {"archive_sha256": "0" * 64}), (history, {"commit": "b" * 40}),
                (history, {"strict_all_engines": False}), (history, {"passed": ["1"]}), (history, {"skipped": ["x"]}),
                (history, {"failed": ["x"]}), (history, {"missing": ["x"]}),
                *((receipt, change) for receipt in (suites, device) for change in (
                    {"schema": 2}, {"schema": True}, {"status": "INCOMPLETE"}, {"status": "FAIL"}, {"archive_sha256": "0" * 64},
                    {"chain_receipt_sha256": "0" * 64}, {"d_native": foreign}, {"commit": "b" * 40}, {"commit": None})),
                (suites, {"clean": False}), (suites, {"clean": None}), (suites, {"suites_not_run": ["core"]}),
                (suites, {"problems": ["x"]}), (suites, {"unresolved_skips": {"x": "y"}}), (suites, {"strict_receipt": None}),
                (suites, {"strict_receipt": {"status": "refused", "receipt_sha256": fmt.sha256(good[history])}}),
                (suites, {"strict_receipt": {"status": "verified", "receipt_sha256": "0" * 64}}),
                (suites, {"suites": {k: v for k, v in rows.items() if k != "codec"}}),
                (suites, {"suites": dict(rows, core=dict(rows["core"], failed=1))}),
                (suites, {"suites": dict(rows, core=dict(rows["core"], collected=95))}),
                (suites, {"suites": dict(rows, core=dict(rows["core"], passed=90))}),
                (device, {"tests": {k: v for k, v in tests.items() if k != "arm"}}), (device, {"tool_sha256": None}),
                (device, {"tool_sha256": "5" * 64}),
                (device, {"tests": dict(tests, arm=dict(tests["arm"], status="NOT_RUN"))}),
                (device, {"tests": dict(tests, hooks=dict(tests["hooks"], count=7))})):
            files = evidence_files(archive, **{name: change})
            with self.subTest(name=name, change=str(change)[:120]), self.assertRaises(ValueError):
                fmt.check_evidence(qualification(archive, files), files, pin)

    def test_release_gate_requires_every_matching_receipt_next_to_the_zip(self):
        def problems(archive, tier, **options):
            result = preflight.check_archive_contract(archive, tier=tier, **options)
            return [e for e in result.get("errors", ()) if "시험 영수증" in e]

        for tier in TIERS:
            with self.subTest(tier=tier), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                archive = root / "native.zip"
                archive.write_bytes(native_zip(tier))
                files = evidence_files(archive.read_bytes())
                good = qualification(archive.read_bytes(), files)
                near = root / fmt.QUALIFICATION_NAME
                self.assertTrue(problems(archive, tier))
                near.write_text(json.dumps(good), encoding="utf-8")
                self.assertTrue(problems(archive, tier))  # 근거가 하나도 없음
                for name, data in files.items():
                    (root / name).write_bytes(data)
                self.assertEqual(problems(archive, tier), [])
                for name, data in files.items():
                    for changed in (None, data + b"\n", b"{}"):
                        (root / name).unlink() if changed is None else (root / name).write_bytes(changed)
                        with self.subTest(name=name, changed=changed and len(changed)):
                            self.assertTrue(problems(archive, tier))
                    (root / name).write_bytes(data)
                for bad in (altered(good, "tests", "stock", value=None), altered(good, "status", value="FAIL"),
                            altered(good, "status", value="INCOMPLETE"), dict(good, handover_sha256="9" * 64),
                            qualification(native_zip(tier, core=b"foreign"), files), []):
                    near.write_text(json.dumps(bad), encoding="utf-8")
                    self.assertTrue(problems(archive, tier))
                near.write_text("{", encoding="utf-8")
                self.assertTrue(problems(archive, tier))
                near.unlink()
                elsewhere = root / "kept.json"
                elsewhere.write_text(json.dumps(good), encoding="utf-8")
                self.assertEqual(problems(archive, tier, qualification=elsewhere), [])
                result = preflight.check_archive_contract(None, tier=tier, qualification=elsewhere)
                self.assertEqual(result["status"], "FAIL")  # ZIP 없이 영수증만 주면 조용히 건너뛰지 않는다

    def test_old_format_refuses_a_stray_test_receipt(self):
        archive = native_zip()
        outer = fmt.read_zip(archive)
        old = {k: v for k, v in json.loads(outer["BUILD_RECEIPT.json"]).items() if k not in ("receipt_format", "arm_tests")}
        outer["BUILD_RECEIPT.json"] = json.dumps(dict(old, host_os="linux", qemu_arm_verified=True))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "native.zip"
            path.write_bytes(zip_bytes(outer))
            def errors(**options):
                return [e for e in preflight.check_archive_contract(path, **options)["errors"] if "시험 영수증" in e]
            self.assertEqual(errors(), [])
            self.assertTrue(errors(qualification=Path(tmp) / "any.json"))


class HandoverTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.chain, self.out = Path(temp.name) / "chain", Path(temp.name) / "out"
        for name, data in (("chain-receipt.json", "{}"), ("package/candidate/a.zip", "zip"), ("lanes/x.smali", "s")):
            path = self.chain / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data.encode())
        self.out.mkdir()
        qualify.write_handover(self.chain)

    def rewrite(self, change):
        path = self.chain / "handover.json"
        data = json.loads(path.read_bytes())
        change(data)
        path.write_text(json.dumps(data), encoding="utf-8")

    def test_copies_only_listed_files_and_keeps_the_delivered_receipt(self):
        (self.chain / "unlisted.txt").write_bytes(b"later")
        digest = qualify.copy_chain(self.chain, self.out)
        self.assertEqual(digest, qualify.sha256_file(self.chain / "handover.json"))
        self.assertEqual({p.relative_to(self.out).as_posix() for p in self.out.rglob("*") if p.is_file()},
                         {"assembly/chain-receipt.json", "assembly/handover.json", "package/candidate/a.zip", "lanes/x.smali"})
        listed = json.loads((self.chain / "handover.json").read_bytes())
        self.assertEqual({row["path"] for row in listed["files"]},
                         {"chain-receipt.json", "package/candidate/a.zip", "lanes/x.smali"})

    @unittest.skipUnless(os.name == "posix", "Windows에는 실행 권한이 없다")
    def test_programs_in_the_copy_can_run(self):
        program = self.chain / "d-native/bin/DCore"
        program.parent.mkdir(parents=True)
        program.write_bytes(b"\x7fELF")
        program.chmod(0o644)
        qualify.write_handover(self.chain)
        qualify.copy_chain(self.chain, self.out)
        self.assertEqual([p.name for p in self.out.rglob("*") if p.is_file() and os.access(p, os.X_OK)], ["DCore"])

    def test_missing_or_changed_files_are_refused(self):
        target = self.chain / "lanes/x.smali"
        for data in (b"t", b"longer", None):
            with self.subTest(data=data), tempfile.TemporaryDirectory() as out:
                target.unlink() if data is None else target.write_bytes(data)
                with self.assertRaises(RuntimeError):
                    qualify.copy_chain(self.chain, Path(out))

    def test_a_list_that_changes_during_the_copy_is_refused(self):
        copyfile = qualify.shutil.copyfile

        def later(source, target):
            copyfile(source, target)
            data = json.loads(target.read_bytes())
            data["files"].pop()
            target.write_text(json.dumps(data), encoding="utf-8")
        with patch.object(qualify.shutil, "copyfile", side_effect=later), self.assertRaisesRegex(RuntimeError, "바뀌었습니다"):
            qualify.copy_chain(self.chain, self.out)

    def test_the_packed_chain_is_read_instead_of_the_small_files(self):
        """Windows가 묶은 ZIP이 있으면 낱개 파일은 읽지 않고, ZIP의 목록과 바이트가 넘겨받은 목록과 같아야 한다."""
        packed = qualify.pack_handover(self.chain)
        good = packed.read_bytes()
        (self.chain / "lanes/x.smali").unlink()
        qualify.copy_chain(self.chain, self.out)
        self.assertEqual((self.out / "lanes/x.smali").read_bytes(), b"s")
        self.assertFalse((self.out / packed.name).exists())
        self.assertNotIn(packed.name, [row["path"] for row in qualify.read_handover(self.chain)])
        members = fmt.read_zip(good)
        for message, changed in (("ZIP의|zip의", {k: v for k, v in members.items() if k != "lanes/x.smali"}),
                                 ("zip의", dict(members, extra=b"")), ("lanes/x.smali", dict(members, **{"lanes/x.smali": b"t"})),
                                 ("lanes/x.smali", dict(members, **{"lanes/x.smali": b"longer"}))):
            with self.subTest(message=message, names=sorted(changed)), tempfile.TemporaryDirectory() as out:
                packed.write_bytes(zip_bytes(changed))
                with self.assertRaisesRegex(RuntimeError, message):
                    qualify.copy_chain(self.chain, Path(out))

    def test_unsafe_or_malformed_lists_are_refused(self):
        row = {"path": "ok", "size": 0, "sha256": "0" * 64}
        for name in ("/etc/passwd", "../x", "a/../../x", "a\\b", "C:/x", "a//b", "./a", "", None, "handover.json",
                     "handover.zip", "lanes/x.smali", "porter-fp/verify-neev/HKMC_GPM.log",
                     "porter-fp/verify-neev/a/HKMC_GPM.rebuilt.dex", "porter-fp/verify-neev.rebuilt.dex", "porter-fp/porter-receipt.json",
                     "package/dex-compare/bin/x", "package/installed-native-native/x", "package/native-preinstall/x",
                     "package/usb/x.zip", "qualification.json", "a/cp-history-receipt-native.json", "tests/device/x",
                     "suite-receipt.json", "package/device-receipt.json",
                     history.TEST_STAGE_LOCK, "assembly/chain-receipt.json"):
            with self.subTest(name=name):
                before = (self.chain / "handover.json").read_bytes()
                self.rewrite(lambda d: d["files"].append(dict(row, path=name)))
                with self.assertRaises(RuntimeError):
                    qualify.read_handover(self.chain)
                (self.chain / "handover.json").write_bytes(before)
        for change in (lambda d: d.update(schema=2), lambda d: d.update(schema=True), lambda d: d.update(extra=1),
                       lambda d: d.update(files={}), lambda d: d["files"].pop(0), lambda d: d["files"][0].update(size="1"),
                       lambda d: d["files"][0].update(size=-1), lambda d: d["files"][0].update(sha256="A" * 64),
                       lambda d: d["files"][0].pop("size"), lambda d: d["files"][0].update(note="x")):
            before = (self.chain / "handover.json").read_bytes()
            self.rewrite(change)
            with self.assertRaises(RuntimeError):
                qualify.read_handover(self.chain)
            (self.chain / "handover.json").write_bytes(before)

    def test_test_results_cannot_be_handed_over(self):
        (self.chain / "porter-fp/verify-neev").mkdir(parents=True)
        (self.chain / "porter-fp/verify-neev/x.dex").write_bytes(b"x")
        with self.assertRaisesRegex(RuntimeError, "시험 결과"):
            qualify.write_handover(self.chain)

    @unittest.skipIf(os.name == "nt", "Windows에서는 심볼릭 링크 생성 권한이 필요하다")
    def test_links_are_refused(self):
        (self.chain / "lanes/link").symlink_to(self.chain / "lanes/x.smali")
        with self.assertRaisesRegex(RuntimeError, "링크"):
            qualify.write_handover(self.chain)

    def test_paths_move_with_the_copy(self):
        for old in ("/build/chain", "C:\\build\\chain"):
            sep = "\\" if "\\" in old else "/"
            value = {"a": [old + sep + "porter-fp" + sep + "pack", old, old + "2" + sep + "x", 3], "b": "/stock/x"}
            self.assertEqual(qualify.relocate(value, old, Path("/new")), {
                "a": [str(Path("/new/porter-fp/pack")), str(Path("/new")), old + "2" + sep + "x", 3], "b": "/stock/x"})


def assembled_chain(root, archive, *, trial=False):
    """시험을 기다리는 체인 영수증. 단계 내용은 시험 단계가 읽는 항목만 둔다."""
    name = f"Danpung_{fmt.VERSION}_Native{'_Test' if trial else ''}_Verification.zip"
    path = root / "package/candidate" / name
    stages = {stage: {"pass": True, "seconds": 1.0} for stage in qualify.rebuild.STAGES}
    for stage in qualify.rebuild.REPEAT_CHECKED:
        stages[stage]["repeat_assembly"] = "identical"
    digest = fmt.sha256(archive)
    stages["package"].update(mode="assembled-candidate", arm_tests="pending", cp_history="pending", comparisons=[],
                             diffs=[], profile_source="reference", install_zip=str(path), install_zip_sha256=digest, install_zips={"native": {"path": str(path), "sha256": digest}})
    return {"schema": 1, "commit": COMMIT, "host_os": "linux", "qemu_arm_verified": False, "test_state": "pending",
            "chain_root": str(root), "propagate": False,
            "native_test" if trial else "native_release": True, "stages": stages, "total_seconds": 1.0}


class AssembledChainTests(unittest.TestCase):
    def test_only_a_pending_assembly_of_this_commit_is_tested(self):
        good = assembled_chain(Path("/x"), b"")
        self.assertFalse(qualify.check_assembled(good, COMMIT))
        self.assertTrue(qualify.check_assembled(assembled_chain(Path("/x"), b"", trial=True), COMMIT))
        stages = good["stages"]
        for bad in (dict(good, test_state="passed"), dict(good, test_state="running"), dict(good, qemu_arm_verified=True),
                    dict(good, commit="b" * 40), dict(good, native_test=True), dict(good, native_release=1),
                    {k: v for k, v in good.items() if k != "native_release"}, {k: v for k, v in good.items() if k != "test_state"},
                    dict(good, stages={k: v for k, v in stages.items() if k != "lanes"}),
                    dict(good, stages=dict(stages, lanes={"pass": False})),
                    dict(good, stages=dict(stages, package=dict(stages["package"], mode="verified-candidate")))):
            with self.assertRaises(RuntimeError):
                qualify.check_assembled(bad, COMMIT)

    def test_a_changed_or_foreign_candidate_is_refused_after_the_copy(self):
        """복사와 시험 사이의 대조. 하나라도 다르면 시험을 시작하지 않는다."""
        good = native_zip()

        def attempt(change=lambda chain, folder: None, *, archive=good, commit=COMMIT, safe=SAFE, fail=None, kit=Mock()):
            with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
                root = Path(tmp).resolve()
                chain = assembled_chain(root / "chain", archive)
                folder = root / "chain/package/candidate"
                folder.mkdir(parents=True)
                (folder / Path(chain["stages"]["package"]["install_zip"]).name).write_bytes(archive)
                (folder / fmt.SAFEMODE_NAME).write_bytes(safe)
                change(chain, folder)
                (root / "chain/chain-receipt.json").write_text(json.dumps(chain), encoding="utf-8")
                qualify.write_handover(root / "chain")
                run = types.SimpleNamespace(stdout="qemu-arm version 8.2.2\n")
                for target, name, value in (
                        (qualify, "check_inputs", lambda *a, **k: types.SimpleNamespace(qemu="qemu")),
                        (qualify, "clean_commit", lambda: commit), (qualify.subprocess, "run", lambda *a, **k: run),
                        (qualify, "running", lambda out: contextlib.nullcontext()),
                        (qualify, "short_tmpdir", contextlib.nullcontext), (qualify.test_kit, "source_state", dict),
                        (qualify.test_kit, "check", kit)):
                    stack.enter_context(patch.object(target, name, value))
                stack.enter_context(patch("sys.stdout", io.StringIO()))
                tests = stack.enter_context(patch.object(qualify, "_run_tests", side_effect=fail))
                options = dict(tools=None, private_dir=root / "vault", stock_dirs=dict.fromkeys(fmt.OFFICIAL_PROFILES, root))
                try:
                    qualify.qualify(root / "chain", root / "out", **options)
                finally:
                    path = root / "out" / fmt.QUALIFICATION_NAME
                    self.report = json.loads(path.read_bytes()) if path.is_file() else None
                    self.started = tests.called

        attempt()
        self.assertTrue(self.started)
        self.assertEqual((self.report["status"], self.report["host"]["qemu"]), ("RUNNING", "qemu-arm version 8.2.2"))

        def package(**values):
            return lambda chain, folder: chain["stages"]["package"].update(values)

        for message, change, options in (
                ("체인 영수증이 다릅니다", package(install_zip_sha256="0" * 64), {}),
                ("체인 영수증이 다릅니다", package(install_zip="/elsewhere/a.zip"), {}),
                ("체인 영수증이 다릅니다", package(install_zips={"fast": {}, "native": {}}), {}),
                ("빌드 영수증이 체인과", lambda *a: None, {"archive": native_zip(commit="b" * 40)}),
                ("SafeMode ZIP이", lambda *a: None, {"safe": b"other"}),
                ("커밋이 다릅니다", lambda *a: None, {"commit": "b" * 40}),
                ("시험 묶음", lambda *a: None, {"kit": Mock(side_effect=RuntimeError("시험 묶음"))})):
            with self.subTest(message=message, options=list(options)), self.assertRaisesRegex(RuntimeError, message):
                attempt(change, **options)
            self.assertFalse(self.started)
        trial_name = Path(assembled_chain(Path("/x"), b"", trial=True)["stages"]["package"]["install_zip"]).name
        with self.assertRaises((RuntimeError, OSError)):  # 정식 체인에 시험본 ZIP
            attempt(lambda chain, folder: [p.rename(folder / trial_name) for p in folder.glob("*_Native_*")])

        for error, status in ((RuntimeError("x"), "FAIL"), (qualify.Incomplete("x"), "INCOMPLETE"), (KeyboardInterrupt(), "FAIL")):
            with self.subTest(error=error), self.assertRaises(type(error)):
                attempt(fail=error)
            self.assertEqual(self.report["status"], status)

    def test_inputs_are_refused_before_any_work(self):
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            root = Path(tmp).resolve()
            vault, tool = root / "vault", root / "vault/history/sop/device_tests"
            for folder in (root / "chain", root / "stock", tool, (vault / qualify.OPUS).parent):
                folder.mkdir(parents=True)
            for path in (root / "ledger.md", root / "audio.so", tool / "run.py", vault / qualify.OPUS):
                path.write_bytes(b"x")
            stock = dict.fromkeys(fmt.OFFICIAL_PROFILES, root / "stock")
            good = dict(tools=types.SimpleNamespace(android_jar=root / "android.jar"), private_dir=vault, stock_dirs=stock,
                        ledger=root / "ledger.md")
            state = types.SimpleNamespace(nice=0, free=1 << 40, commands=set(), qemu=lambda x: Path("qemu"))
            stack.enter_context(patch.dict(os.environ, DANPUNG_F08_BASELINE_AUDIO=str(root / "audio.so")))
            os.environ.pop("DANPUNG_CP_HISTORY_LEDGER", None)
            for target, name, value in (
                    (qualify.sys, "platform", "linux"), (qualify.run_tests, "OPUS_SHA256", fmt.sha256(b"x")),
                    (qualify.run_tests, "DEVICE_TOOL_SHA256", fmt.sha256(f"{fmt.sha256(b'x')}  run.py\n".encode())),
                    (qualify.shutil, "which", lambda name, path=None: None if name in state.commands else name),
                    (qualify.shutil, "disk_usage", lambda path: types.SimpleNamespace(free=state.free)),
                    (qualify.package_usb, "template_engine", lambda: types.SimpleNamespace(find_qemu=lambda x: state.qemu(x)))):
                stack.enter_context(patch.object(target, name, value))
            plans = stack.enter_context(patch.object(qualify.rust_toolchain, "check_plans"))
            previous = stack.enter_context(patch.object(qualify, "previous_dcore", return_value=b"old"))
            stack.enter_context(patch.object(qualify.os, "getpriority", lambda *a: state.nice, create=True))
            stack.enter_context(patch.object(qualify.os, "PRIO_PROCESS", 0, create=True))

            given = qualify.check_inputs(root / "out", **good)
            self.assertEqual((given.ledger, given.device_tool, given.qemu), (root / "ledger.md", tool / "run.py", Path("qemu")))
            self.assertTrue(plans.called)
            self.assertEqual((given.previous, previous.call_args.args), (b"old", (vault,)))
            other = root / "other"
            other.mkdir()
            (other / "run.py").write_bytes(b"x")
            self.assertEqual(qualify.check_inputs(root / "out", **good, device_tests=other).device_tool, other / "run.py")

            def refused(kind, message, out=root / "out", device_tests=None, **change):
                with self.subTest(message=message, change=str(change)[:90]), self.assertRaisesRegex(RuntimeError, message) as caught:
                    qualify.check_inputs(out, **{**good, **change}, device_tests=device_tests)
                self.assertIs(isinstance(caught.exception, qualify.Incomplete), kind == "INCOMPLETE")

            # 없는 입력은 INCOMPLETE, 잘못된 입력은 FAIL이다. 어느 쪽도 설치 이름을 만들지 않는다.
            refused("INCOMPLETE", "보관소", private_dir=root / "none")
            refused("INCOMPLETE", "원장", ledger=None)
            refused("INCOMPLETE", "원장", ledger=root / "none")
            refused("FAIL", "아홉", stock_dirs={"neev": root / "stock"})
            refused("INCOMPLETE", "순정 폴더", stock_dirs=dict(stock, nx4=root / "none"))
            refused("FAIL", "outside", out=vault / "out")
            refused("FAIL", "outside", out=ROOT / "build/out")
            refused("INCOMPLETE", "기기 시험 도구", device_tests=root / "stock")
            (other / "inputs.json").write_bytes(b"x")  # 시험 스크립트나 입력 목록이 하나라도 다르면 실행하지 않는다
            refused("FAIL", "커밋된 지문", device_tests=other)
            (other / "inputs.json").unlink()
            (other / "run.py").write_bytes(b"y")
            refused("FAIL", "커밋된 지문", device_tests=other)
            refused("INCOMPLETE", "android.jar", tools=types.SimpleNamespace(android_jar=None))
            if os.name == "posix":
                refused("FAIL", "자체 디스크", out=Path("/mnt/c/none/out"))
            with patch.object(qualify.run_tests, "OPUS_SHA256", "0" * 64):
                refused("FAIL", "libopus")
            with patch.object(qualify, "OPUS", "none.so"):
                refused("INCOMPLETE", "libopus")
            for value in ("", str(root / "none")):
                with patch.dict(os.environ, DANPUNG_F08_BASELINE_AUDIO=value):
                    refused("INCOMPLETE", "libCarPlayAudio")
            for name in qualify.COMMANDS:
                state.commands = {name}
                refused("INCOMPLETE", name)
            state.commands, state.nice = set(), 5
            refused("FAIL", "우선순위")
            state.nice, state.free = 0, qualify.FREE_SPACE - 1
            refused("FAIL", "디스크")
            state.free = 1 << 40

            def no_qemu(_):
                raise SystemExit("qemu-arm-static not found")
            state.qemu = no_qemu
            refused("INCOMPLETE", "qemu-arm-static")
            state.qemu = lambda x: Path("qemu")
            previous.side_effect = qualify.Incomplete("이전 정식 버전")
            refused("INCOMPLETE", "이전 정식 버전")
            previous.side_effect = None
            plans.side_effect = ValueError("승인본")
            with self.assertRaisesRegex(ValueError, "승인본"):
                qualify.check_inputs(root / "out", **good)
            with patch.object(qualify.sys, "platform", "win32"):
                refused("FAIL", "Linux")

    def test_the_folder_and_the_checkout_are_checked_before_the_copy(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(qualify, "check_inputs"), \
                patch.object(qualify.run_tests, "checkout") as checkout:
            root = Path(tmp).resolve()
            for name in ("chain", "used"):
                (root / name).mkdir()
            (root / "used/file").write_bytes(b"x")
            options = dict(tools=None, private_dir=root, stock_dirs={})
            for chain, out, message in (("none", "out", "체인 폴더"), ("chain", "used", "fresh"), ("chain", "chain/out", "outside")):
                with self.subTest(out=out), self.assertRaisesRegex(RuntimeError, message):
                    qualify.qualify(root / chain, root / out, **options)
            for clean in (False, None):
                checkout.return_value = {"commit": COMMIT, "clean": clean}
                with self.subTest(clean=clean), self.assertRaisesRegex(RuntimeError, "커밋하지 않은"):
                    qualify.qualify(root / "chain", root / "out", **options)
            self.assertFalse((root / "out").exists())

    @unittest.skipUnless(os.name == "posix", "시험 단계는 Linux에서만 돈다")
    def test_the_stage_uses_a_short_temporary_folder_and_removes_it(self):
        for before in ("/very/long/folder" * 9, None):
            with patch.dict(os.environ), patch.object(tempfile, "tempdir", "/before"):
                os.environ.pop("TMPDIR", None)
                if before:
                    os.environ["TMPDIR"] = before
                with self.assertRaises(ZeroDivisionError), qualify.short_tmpdir() as path:
                    self.assertEqual((os.environ["TMPDIR"], tempfile.gettempdir()), (str(path), str(path)))
                    self.assertLess(len(str(path)), 20)
                    (path / "left").write_bytes(b"x")
                    1 / 0
                self.assertFalse(path.exists())
                self.assertEqual((os.environ.get("TMPDIR"), tempfile.tempdir), (before, "/before"))

    def test_exit_codes_tell_a_failure_from_missing_inputs(self):
        source = str(Path(qualify.__file__))
        with tempfile.TemporaryDirectory() as tmp:
            def code(*options):
                env = {k: v for k, v in os.environ.items() if not k.startswith("DANPUNG_")}
                return subprocess.run([sys.executable, "-X", "utf8", "-B", source, *options], cwd=tmp, env=env, capture_output=True,
                                      text=True, encoding="utf-8", timeout=60)
            self.assertEqual(code().returncode, 2)
            with patch.object(qualify, "find_private_vault", return_value=None), self.assertRaises(qualify.Incomplete):
                qualify.main(["--chain", tmp, "--out", tmp + "/out", "--cache", tmp])
            done = code("--chain", tmp, "--out", tmp + "/out", "--private-dir", tmp + "/none", "--cache", tmp)
            self.assertEqual(done.returncode, 3 if sys.platform == "linux" else 1, done.stderr)
            if sys.platform == "linux":
                self.assertIn("INCOMPLETE", done.stderr)


class TestStageRun(unittest.TestCase):
    BEFORE = ("rule_port", "profile_pins", "d_native", "second_assembly", "rust_rebuild",
              "native_restore", "preinstall", "dex_comparison")
    STEPS = ("stock", *BEFORE, "cp_history", "host", "device", "suites")

    def rows(self, step):
        return {"device": fmt.DEVICE_TESTS, "suites": fmt.SUITE_TESTS}.get(step, (step,))

    def run_stage(self, root, *, fail=None, trial=False, repeat="identical", host_log="통과  x\n" * fmt.CHAIN_TESTS["host"],
                  suites=None, device=None, suite_code=0, device_code=0, host_code=0, commit=COMMIT, matches=63, change_safe=False,
                  tool_digest=run_tests.DEVICE_TOOL_SHA256, diagnose=None, low_load=False):
        archive = native_zip("fast-test" if trial else "official-release")
        chain = assembled_chain(root, archive, trial=trial)
        chain["host_os"] = "windows-native"
        chain["stages"]["lanes"]["repeat_assembly"] = repeat
        candidate = Path(chain["stages"]["package"]["install_zip"])
        candidate.parent.mkdir(parents=True)
        candidate.write_bytes(archive)
        (candidate.parent / fmt.SAFEMODE_NAME).write_bytes(SAFE)
        _, identity, products = fmt.archive_identity(archive)
        report = qualify.Report(root / fmt.QUALIFICATION_NAME, {
            **identity, "handover_sha256": "1" * 64, "chain_receipt_sha256": "2" * 64,
            "d_native": {"products": products, "link_test_ran": False, "selftest_ran": False},
            "host": {"os": "linux", "qemu": "qemu-arm version 8.2.2"},
            **({} if diagnose is None else {"diagnosis": list(diagnose)})}, keep_going=diagnose is not None)
        order, tests, ported = [], self, threading.Event()

        def step(name, value=None):
            def call(*args, **kwargs):
                order.append(name)
                if name == fail:
                    raise RuntimeError("synthetic " + name)
                return value
            return call

        def d_native(rep, *args):
            step("d_native")()
            rep.data["d_native"].update(link_test_ran=True, selftest_ran=True)
            rep.passed("d_native", 5, g_elf5_runs=fmt.G_ELF5_RUNS)

        def rules(*args):
            try:
                return step("rule_port", {"pass": True, "total_files": 56})()
            finally:
                ported.set()

        def verify(tools, folder, inputs, *args, done, **kwargs):
            self.assertEqual([row[0] for row in inputs], list(fmt.OFFICIAL_PROFILES))
            self.assertEqual((kwargs["native_test"], kwargs["native_release"]), (trial, not trial))
            for name in ("native_restore", "preinstall", "dex_comparison"):
                step(name)()
                if name == "dex_comparison":
                    self.assertTrue(ported.is_set())  # 비교할 DEX의 기록을 먼저 대조한다
                done(name)
            row = {"preinstall_runs": 4, "damaged_rule_rejected": True, "synthetic_product_checks": {"V038": True, "V04x": False}}
            return {"pass": True, "qemu_arm_verified": True, "mode": "native-release-install-zip",
                    "native_results": {k: dict.fromkeys(range(5)) for k in fmt.OFFICIAL_PROFILES},
                    "native_preinstall": {"profiles": dict.fromkeys(fmt.OFFICIAL_PROFILES, row)},
                    "dex_comparison": {"java_matches": matches}, "install_zip_sha256": identity["archive_sha256"],
                    "install_zip": str(candidate), "install_zips": {"native": {
                        "path": str(candidate), "sha256": identity["archive_sha256"]}},
                    "safemode_zip_sha256": fmt.sha256(SAFE)}

        def rust(rep, *args):
            step("rust_rebuild")()
            rep.passed("rust_rebuild", 8, products=dict.fromkeys(fmt.RUST_PRODUCTS, "compiled"), template_runs=fmt.TEMPLATE_RUNS)

        def readable(archive_path):
            """시험 단계가 도는 동안 뒤 시험이 실제로 쓰는 읽기 경로."""
            tests.assertEqual(list(root.rglob("*_Install.zip")), [])
            # Windows에서는 읽는 중인 파일을 바꿀 수 없어 저장과 겹치지 않게 한다.
            with report.lock, patch.object(history, "_test_stage_running", return_value=True):
                tests.assertEqual(history.resolve_installed_native_dir(root, archive_path), root / "package/installed-native-native")

        def regression(installs, ledger, *, env, timeout):
            merged = json.loads((root / "chain-receipt.json").read_bytes())
            self.assertEqual((merged["test_state"], merged["qemu_arm_verified"], merged["host_os"]),
                             (fmt.TEST_STAGE, True, "windows-native"))
            self.assertEqual(merged["stages"]["package"]["cp_history"], fmt.QUALIFICATION_NAME)
            jobs = qualify.shares(os.cpu_count() or 1)["history"]
            self.assertEqual(env["DANPUNG_CP_JOBS"], str(min(jobs, 3) if low_load else jobs))
            self.assertEqual((env["DANPUNG_HISTORY_CHAIN_OUT"], env["DANPUNG_CP_TEST_ARCHIVE"]), (str(root), str(installs[0])))
            self.assertEqual([p.name for p in installs], [candidate.name])
            readable(installs[0])
            step("cp_history")()
            (installs[0].parent / "cp-history-receipt-native.json").write_text(json.dumps(history_receipt(identity)), encoding="utf-8")

        def logged(command, log, env, timeout, stdin=None):
            script = next(Path(part).name for part in command if str(part).endswith(".py"))
            readable(root / "package/usb" / candidate.name)
            self.assertEqual(env["DANPUNG_CP_TEST_ARCHIVE"], str(root / "package/usb" / candidate.name))
            command = [str(part) for part in command]
            chain_sha = fmt.sha256((root / "chain-receipt.json").read_bytes())
            history_path = root / "package/usb/cp-history-receipt-native.json"
            if script != "run.py" and os.read(stdin, 99) != run_tests.HISTORY_PASSED:
                return 1, "no receipt"  # 회귀가 통과하지 않으면 영수증을 확인하는 도구는 실패한다
            if script == "check.py":
                self.assertEqual(command[-3:], ["--cp-receipt-follows", "--verified-cp-receipt", str(history_path)])
                log.write_text(host_log, encoding="utf-8")
                step("host")()
                if change_safe:
                    (root / "package/usb" / fmt.SAFEMODE_NAME).write_bytes(b"changed")
                return host_code, host_log
            receipt = Path(command[command.index("--receipt") + 1])
            if script == "run.py":
                self.assertEqual((command[2], command[3:6]), (str(Path(tempfile.tempdir) / "device-tool/run.py"), ["guest", "hooks", "arm"]))
                self.assertEqual(Path(command[2]).read_bytes(), b"tool")
                work = Path(command[command.index("--work") + 1])
                self.assertFalse(work.exists() or work.is_relative_to(root))
                self.assertTrue(work.parent.is_dir())
                step("device")()
                value, code = device_receipt(identity, products, chain_sha, **(device or {})), device_code
            else:
                self.assertEqual(script, "run_tests.py")
                self.assertIn("--cp-receipt-follows", command)  # 시간 시험은 회귀가 끝난 뒤에 돈다
                self.assertIn("cp_history", order)
                step("suites")()
                value, code = suite_receipt(identity, products, chain_sha, fmt.sha256(history_path.read_bytes()),
                                            **(suites or {})), suite_code
            receipt.write_text(json.dumps(value), encoding="utf-8")
            return code, "log"

        def run_cmd(command, *, log_path, env, timeout):
            step("second_assembly")()
            folder = Path(command[-1])
            folder.mkdir(parents=True)
            (folder / candidate.name).write_bytes(archive)
            (folder / fmt.SAFEMODE_NAME).write_bytes(SAFE)

        (root / "package/installed-native-native").mkdir(parents=True)
        tools = types.SimpleNamespace(mksh=None, android_jar=root / "android.jar", env_with_libs=lambda extra_path=None: {})
        given = types.SimpleNamespace(ledger=root / "ledger", device_tool=root / "tool/run.py", opus=root / "opus", qemu=root / "qemu",
                                      previous=b"old")
        given.device_tool.parent.mkdir()
        given.device_tool.write_bytes(b"tool")
        with ExitStack() as stack:
            stack.enter_context(patch.object(tempfile, "tempdir", stack.enter_context(tempfile.TemporaryDirectory())))
            for target, name, value in (
                    (qualify.run_tests, "device_tool_digest", lambda folder: tool_digest),
                    (qualify.rebuild.vp, "check_stock", step("stock")), (qualify.rebuild, "check_additional_stock", lambda x: None),
                    (qualify.rebuild, "_verify_d_native_dir", lambda x: x), (qualify, "test_d_native", d_native),
                    (qualify, "check_rule_port", rules), (qualify, "rebuild_rust", rust), (qualify, "run_cmd", run_cmd),
                    (qualify.rebuild, "check_vehicle_pins", step("profile_pins", 49)), (qualify, "check_direct_pins", lambda x: 14),
                    (qualify.rebuild, "verify_candidate_archives", verify), (qualify.package_usb, "_qualify_installs", regression),
                    (qualify, "run_logged", logged), (qualify, "clean_commit", lambda: commit)):
                stack.enter_context(patch.object(target, name, value))
            stack.enter_context(patch("sys.stdout", io.StringIO()))
            self.error = None
            try:
                install = qualify._run_tests(report, tools, root, chain, candidate, archive,
                                             dict.fromkeys(fmt.OFFICIAL_PROFILES, root), root, given, trial, None, diagnose, low_load)
            except (RuntimeError, ValueError) as error:
                report.close(error)
                install, self.error = None, error
        return install, archive, order

    @unittest.skipUnless(sys.platform.startswith("linux"), "네트워크 네임스페이스는 Linux에만 있다")
    def test_host_check_has_a_private_address_other_than_loopback(self):
        """이 주소가 없으면 VehicleStateTest가 낯선 기기의 접속 거절을 건너뛰고도 통과했다."""
        shown = subprocess.check_output([*qualify.HOST_PREFIX, "ip", "-br", "-4", "address"], text=True, timeout=30)
        rows = {line.split()[0]: line.split()[2:] for line in shown.splitlines()}
        self.assertEqual(rows, {"lo": ["127.0.0.1/8"], "lan0": ["192.168.77.1/32"]})
        self.assertNotIn("lan0", " ".join(qualify.LOOPBACK_PREFIX))

    def test_low_load_keeps_all_groups_and_rejects_a_failed_history(self):
        for fail in (None, "cp_history"):
            with self.subTest(fail=fail), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp).resolve()
                install, archive, order = self.run_stage(root, fail=fail, trial=True, low_load=True)
                receipt = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
                if fail:
                    self.assertIsNone(install)
                    self.assertEqual(receipt["status"], "FAIL")
                    self.assertFalse(list(root.rglob("*_Install.zip")))
                else:
                    self.assertEqual(list(order)[-4:], ["cp_history", "host", "device", "suites"])
                    self.assertEqual(install.read_bytes(), archive)
                    fmt.check_qualification(receipt, archive)

    def test_success_copies_the_same_bytes_and_leaves_every_receipt_next_to_the_zip(self):
        for trial in (False, True):
            with self.subTest(trial=trial), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp).resolve()
                install, archive, order = self.run_stage(root, trial=trial)
                self.assertIsNone(self.error)
                self.assertEqual(sorted(order), sorted(self.STEPS))
                self.assertEqual((order[0], set(order[9:])), ("stock", {"cp_history", "host", "device", "suites"}))
                self.assertTrue(install.name.endswith("_Native_Test_Install.zip" if trial else "_Native_Install.zip"))
                self.assertEqual(install.read_bytes(), archive)
                self.assertEqual({p.name for p in install.parent.iterdir()}, {
                    install.name, fmt.SAFEMODE_NAME, "SHA256SUMS", fmt.QUALIFICATION_NAME, *fmt.EVIDENCE})
                self.assertEqual((install.parent / "SHA256SUMS").read_text(encoding="ascii"), "".join(
                    f"{fmt.sha256(data)}  {name}\n" for name, data in sorted({install.name: archive, fmt.SAFEMODE_NAME: SAFE}.items())))
                report = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
                fmt.check_qualification(report, archive)
                self.assertEqual(preflight.check_qualification_file(install, None), [])
                self.assertEqual((report["tests"]["host"]["count"], report["tests"]["suite_settings"]["in_strict_receipt"]), (53, 75))
                chain = json.loads((root / "chain-receipt.json").read_bytes())
                self.assertEqual((chain["test_state"], chain["stages"]["package"]["cp_history"], chain["host_os"]),
                                 (fmt.TEST_STAGE, fmt.QUALIFICATION_NAME, "windows-native"))
                self.assertNotIn("arm_tests", chain["stages"]["package"])
                self.assertEqual(history.native_chain_tier(chain, root), TIERS[trial])

    def test_any_failure_stops_before_the_install_zip(self):
        for name in self.STEPS:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp).resolve()
                install, archive, order = self.run_stage(root, fail=name)
                self.assertIsNone(install)
                self.assertRegex(str(self.error), "synthetic " + name)
                self.assertEqual(list(root.rglob("*_Install.zip")), [])
                report = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
                states = {k: v["status"] for k, v in report["tests"].items()}
                self.assertEqual({states[row] for row in self.rows(name)}, {"FAIL"})
                self.assertEqual(sum(v == "FAIL" for v in states.values()), len(self.rows(name)))
                # 함께 도는 시험은 먼저 통과했거나 멈춘 것이고, 회귀 영수증이 필요한 시험은 회귀가 실패하면 통과할 수 없다.
                later = {"stock": self.STEPS[1:], "cp_history": ("host", "suites"), "host": (), "device": (),
                         "suites": ()}.get(name, self.STEPS[-4:])
                self.assertEqual({states[row] for later_step in later for row in self.rows(later_step)} - {"NOT_RUN"}, set())
                self.assertFalse(set(later) & set(order))
                self.assertLessEqual(set(states.values()), {"PASS", "FAIL", "NOT_RUN"})
                if name == "rule_port":
                    self.assertEqual((states["profile_pins"], states["dex_comparison"]), ("NOT_RUN", "NOT_RUN"))
                self.assertEqual(report["status"], "FAIL")
                with self.assertRaises(ValueError):
                    fmt.check_qualification(report, archive)

    def test_a_skipped_repeat_comparison_blocks_the_candidate(self):
        for repeat in ("skipped", None, True):
            with tempfile.TemporaryDirectory() as tmp:
                install, _, order = self.run_stage(Path(tmp).resolve(), repeat=repeat)
                self.assertEqual((install, order), (None, []))

    def test_an_unknown_device_tool_is_never_run(self):
        """시험하지 않고 통과 영수증만 쓰는 도구가 진짜 도구의 지문을 적어도 설치 이름이 붙지 않는다."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            install, _, order = self.run_stage(root, tool_digest="5" * 64)
            self.assertRegex(str(self.error), "커밋된 지문")
            self.assertEqual((install, "device" in order, list(root.rglob("*_Install.zip"))), (None, False, []))
            report = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
            self.assertEqual({report["tests"][name]["status"] for name in fmt.DEVICE_TESTS}, {"FAIL"})

    def test_the_committed_digest_is_the_one_the_tool_computes(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / "sub").mkdir()
            for name, data in (("run.py", b"a"), ("sub/x.json", b"b"), ("inputs.json", b"c")):
                (folder / name).write_bytes(data)
            rows = "".join(f"{fmt.sha256(data)}  {name}\n" for name, data in (("inputs.json", b"c"), ("run.py", b"a"), ("sub/x.json", b"b")))
            self.assertEqual(run_tests.device_tool_digest(folder), fmt.sha256(rows.encode()))

    def test_later_tools_must_report_a_full_pass_for_this_candidate(self):
        cut = {name: {"status": "PASS", "count": fmt.required_tests("official-release")["device_" + name]} for name in ("guest", "hooks")}
        for expected, options in (
                ("INCOMPLETE", {"suite_code": 3, "suites": {"status": "INCOMPLETE"}}), ("FAIL", {"suite_code": 1}),
                ("FAIL", {"suite_code": 2}), ("FAIL", {"suites": {"strict_receipt": {"status": "refused", "reason": "x"}}}),
                ("FAIL", {"suites": {"archive_sha256": "0" * 64}}), ("FAIL", {"suites": {"clean": False}}),
                ("FAIL", {"suites": {"commit": "b" * 40}}), ("INCOMPLETE", {"device_code": 3, "device": {"status": "INCOMPLETE"}}),
                ("FAIL", {"device_code": 1}), ("FAIL", {"device": {"status": "FAIL"}}), ("FAIL", {"device": {"status": None}}),
                ("FAIL", {"device": {"tool_sha256": "5" * 64}}), ("FAIL", {"device": {"archive_sha256": "0" * 64}}), ("FAIL", {"device": {"chain_receipt_sha256": "0" * 64}}),
                ("FAIL", {"device": {"tests": {**cut, "arm": {"status": "FAIL", "count": 44}}}}),
                ("FAIL", {"device": {"tests": {**cut, "arm": {"status": "PASS", "count": 43}}}}),
                ("FAIL", {"host_log": "통과  x\n" * 52 + "실패\n"}),
                ("FAIL", {"host_log": "통과  x\n" * 52 + "통과  VehicleStateTest  1 checks, LAN refusal not exercised\n"}), ("FAIL", {"host_code": 1}), ("FAIL", {"commit": "b" * 40}),
                ("FAIL", {"change_safe": True}), ("FAIL", {"matches": 62})):
            with self.subTest(options=options), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp).resolve()
                install, archive, _ = self.run_stage(root, **options)
                report = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
                self.assertEqual((install, report["status"], list(root.rglob("*_Install.zip"))), (None, expected, []))
                if "refused" in str(options):
                    self.assertRegex(report["tests"]["suite_core"]["error"], "엄격 회귀 영수증을 거절")
                if "'arm': {'status': 'FAIL'" in str(options):
                    self.assertRegex(report["tests"]["device_arm"]["error"], "device_arm")
                with self.assertRaises(ValueError):
                    fmt.check_qualification(report, archive)

    def test_only_the_failing_suite_is_recorded_as_failed(self):
        rows = json.loads(evidence_files(native_zip())[fmt.EVIDENCE[2]])["suites"]
        rows["core"].update(status="FAIL", passed=90, failed=1)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp).resolve()
            install, _, _ = self.run_stage(root, suite_code=1, suites={"status": "FAIL", "suites": rows})
            report = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
        states = {name: report["tests"][name]["status"] for name in fmt.SUITE_TESTS}
        self.assertEqual(states, {name: "FAIL" if name == "suite_core" else "PASS" for name in fmt.SUITE_TESTS})
        self.assertEqual((install, report["status"]), (None, "FAIL"))

    def test_nothing_the_build_claims_replaces_the_d_native_tests(self):
        archive = native_zip()
        _, _, products = fmt.archive_identity(archive)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "dn/bin").mkdir(parents=True)
            (root / "dn/bin/DCore").write_bytes(b"core")
            for name in fmt.ACTIVE_D_LIBS:
                (root / "dn" / name).write_bytes(name.encode())
            (root / "dn/build-receipt.json").write_text(json.dumps(
                {"products": products, "qemu_tests": {"g_elf5": True, "dcore_selftest": True}}), encoding="utf-8")
            rows = []
            report = types.SimpleNamespace(data={"d_native": {}}, passed=lambda *a, **k: rows.append((a, k)))
            tools = types.SimpleNamespace(arm_tool=Path, arm_lib_dir=None, env_with_libs=lambda *a: {})

            def attempt(log):
                with patch.object(qualify, "run_cmd", return_value=types.SimpleNamespace(stdout=log)) as run:
                    qualify.test_d_native(report, tools, archive, root / "dn", root / "out", root, Path("qemu"))
                return run

            runs = "G-ELF5 minimal rc=0 \n"
            self.assertTrue(attempt(runs * 50 + "G-ELF5 OK\nDCore selftest OK\n").called)
            self.assertEqual(rows, [(("d_native", 5), {"g_elf5_runs": 50})])
            self.assertEqual(report.data["d_native"], {"link_test_ran": True, "selftest_ran": True})
            for bad in (runs * 49 + "G-ELF5 OK\nDCore selftest OK\n", runs * 50 + "G-ELF5 OK\n", ""):
                with self.subTest(bad=bad), self.assertRaises(RuntimeError):
                    attempt(bad)
            (root / "dn/bin/DCore").write_bytes(b"changed")
            with self.assertRaisesRegex(RuntimeError, "다릅니다"):
                attempt("")

    def test_the_recorded_replay_must_match_the_pins_the_stock_and_the_delivered_files(self):
        rebuild = qualify.rebuild
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            out = Path(tmp)
            (out / "x.dex").write_bytes(b"dex")
            digest = fmt.sha256(b"dex")
            pins = {key: json.loads((ROOT / "profiles" / fmt.OFFICIAL_PROFILES[key] / "porter-pins.json").read_bytes())["pack_sha256"]
                    for key in ("neev", "neev040")}
            outputs, result = {}, {"total_files": 56}
            for model in fmt.OFFICIAL_PROFILES:
                folder = out / f"porter-fp/verify-{model}"
                folder.mkdir(parents=True)
                for app in fmt.PORTER_APPS:
                    (folder / f"{app}.rebuilt.dex").write_bytes(f"{model}/{app}".encode())
                outputs[model] = {app: fmt.sha256(f"{model}/{app}".encode()) for app in fmt.PORTER_APPS}
                result["verify_" + model] = {
                    "pass": True, "input_digest": "stock-" + model,
                    "apps": {app: {"rebuilt_dex_sha256": value} for app, value in outputs[model].items()},
                    "dalvik_verify": dict.fromkeys(fmt.PORTER_APPS, {"pass": True, "violations": 0})}
            good = {"commit": COMMIT, "stages": {
                "dalvik-verify": {"apps": {app: {"dex_sha256": digest} for app in fmt.PORTER_APPS}},
                "porter-fp": {"pack_sha256": pins["neev"], "v040_pack_sha256": pins["neev040"]}},
                "rule_port": {"result": result, "outputs": outputs, "inputs": {
                    "packs": pins, "porter_sources": qualify.porter_stage.porter_sources_sha256(), "commit": COMMIT,
                    "stock": {model: "stock-" + model for model in fmt.OFFICIAL_PROFILES}}}}
            stock = {model: Path("stock-" + model) for model in fmt.OFFICIAL_PROFILES}
            stack.enter_context(patch.object(rebuild, "_final_dex_map", return_value=dict.fromkeys(fmt.PORTER_APPS, out / "x.dex")))
            stack.enter_context(patch.object(qualify.porter_stage, "_vehicle_input_digest", str))
            packs = stack.enter_context(patch.object(qualify, "check_pack_files"))
            self.assertEqual(qualify.check_rule_port(out, good, stock), result)
            packs.assert_called_once_with(out)

            def refused(message, *path, value):
                bad = copy.deepcopy(good)
                row = bad
                for key in path[:-1]:
                    row = row[key]
                if value is None:
                    del row[path[-1]]
                else:
                    row[path[-1]] = value
                with self.subTest(path=path, value=str(value)[:40]), self.assertRaisesRegex((RuntimeError, KeyError), message):
                    qualify.check_rule_port(out, bad, stock)

            refused("규칙 팩이 커밋된", "stages", "porter-fp", "pack_sha256", value="0" * 64)
            refused("규칙 팩이 커밋된", "stages", "porter-fp", "v040_pack_sha256", value="0" * 64)
            refused("DEX 변경", "stages", "dalvik-verify", "apps", value=dict.fromkeys(fmt.PORTER_APPS, {"dex_sha256": "0"}))
            refused("기록이 없", "rule_port", value=None)
            for part in ("result", "inputs", "outputs"):
                refused("기록이 없", "rule_port", part, value=None)
                refused("기록이 없", "rule_port", part, value=[])
            for key in ("packs", "porter_sources", "stock", "commit"):
                refused(key, "rule_port", "inputs", key, value=None)
                refused(key, "rule_port", "inputs", key, value="0" * 64)
            refused("extra", "rule_port", "inputs", "extra", value=1)
            refused("stock", "rule_port", "inputs", "stock", "cvev040", value="stock-neev")
            for model in fmt.OFFICIAL_PROFILES:
                refused(model, "rule_port", "result", "verify_" + model, value=None)
                refused(model, "rule_port", "result", "verify_" + model, "pass", value=False)
                refused(model, "rule_port", "result", "verify_" + model, "dalvik_verify", "Bluetooth",
                        value={"pass": True, "violations": 1})
                refused(model, "rule_port", "result", "verify_" + model, "input_digest", value="stock-other")
                refused(model, "rule_port", "result", "verify_" + model, "apps", "Bluetooth", value={"rebuilt_dex_sha256": "0" * 64})
                refused("차종", "rule_port", "outputs", model, value=None)
                refused(model, "rule_port", "outputs", model, "Bluetooth", value="0" * 64)
            path = out / "porter-fp/verify-ceev/Bluetooth.rebuilt.dex"
            before = path.read_bytes()
            path.write_bytes(b"changed")
            with self.assertRaisesRegex(RuntimeError, "ceev"):
                qualify.check_rule_port(out, good, stock)
            path.unlink()
            with self.assertRaisesRegex(RuntimeError, "63개"):
                qualify.check_rule_port(out, good, stock)
            path.write_bytes(before)
            (path.parent / "extra.rebuilt.dex").write_bytes(b"x")
            with self.assertRaisesRegex(RuntimeError, "63개"):
                qualify.check_rule_port(out, good, stock)

    def test_a_failure_stops_the_other_programs_at_once(self):
        """실패한 시험만 FAIL이고 멈춘 시험은 NOT_RUN이다. 진단에서는 멈추지 않는다."""
        for keep_going in (False, True):
            with self.subTest(keep_going=keep_going), tempfile.TemporaryDirectory() as tmp:
                report, stopped = qualify.Report(Path(tmp) / "q.json", {}, keep_going=keep_going), threading.Event()
                report.stop = stopped.set

                def bad():
                    with report.test("host"):
                        raise RuntimeError("first")

                def killed():
                    with report.test("cp_history"):
                        stopped.wait(0 if keep_going else 30)
                        raise RuntimeError("rc=-9")

                with self.assertRaisesRegex(RuntimeError, "first" if not keep_going else ""):
                    qualify.side_by_side(report, bad, killed)
                rows = report.data["tests"]
                self.assertEqual((rows["host"]["status"], rows["cp_history"]["status"], stopped.is_set()),
                                 ("FAIL", "FAIL" if keep_going else rows["cp_history"]["status"], not keep_going))
                self.assertNotEqual(rows["cp_history"]["status"], "PASS")

    @unittest.skipUnless(sys.platform.startswith("linux"), "프로세스 목록은 Linux의 /proc에서 읽는다")
    def test_stop_ends_every_descendant_and_refuses_new_programs(self):
        with tempfile.TemporaryDirectory() as tmp:
            report = qualify.Report(Path(tmp) / "q.json", {})
            with qualify.stoppable(report):
                read, write = os.pipe()
                with subprocess.Popen(["sh", "-c", "setsid sh -c 'echo up; exec sleep 60' & wait"], stdout=write) as shell:
                    os.close(write)
                    with os.fdopen(read, "rb") as stream:
                        self.assertEqual(stream.readline(), b"up\n")
                        with self.assertRaises(ZeroDivisionError), report.test("host"):
                            1 / 0
                        self.assertEqual(stream.read(), b"")  # 자식의 자식까지 끝나야 파이프가 닫힌다
                    self.assertEqual(shell.wait(timeout=10), -9)
                with self.assertRaises(qualify.Stopped):
                    subprocess.run(["true"])
            subprocess.run(["true"], check=True)

    def test_diagnosis_runs_every_chosen_group_and_never_passes(self):
        for chosen, fail in ((qualify.GROUPS, "cp_history"), (("devices",), None)):
            with self.subTest(chosen=chosen), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp).resolve()
                install, archive, order = self.run_stage(root, fail=fail, diagnose=chosen)
                report = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
                self.assertEqual((install, list(root.rglob("*_Install.zip"))), (None, []))
                self.assertIn(report["status"], ("DIAGNOSIS", "FAIL"))
                self.assertEqual({report["tests"][name]["status"] for name in fmt.DEVICE_TESTS}, {"PASS"})
                self.assertEqual("cp_history" in order, chosen == qualify.GROUPS)
                with self.assertRaises(ValueError):
                    fmt.check_qualification(report, archive)

    def test_a_pack_that_differs_from_its_build_receipt_is_not_replayed(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "porter-pins.json").write_text(json.dumps({"pack_sha256": "1" * 64}), encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "build receipt"):
                qualify.porter_stage.verify_packs(None, Path(tmp), {}, Path(tmp), {"pack_sha256": "0" * 64}, additional_stock_dirs={})

    def test_direct_and_served_dex_are_compared_with_every_profile(self):
        rebuild = qualify.rebuild
        rows = {key: {row["key"]: row["output_sha256"] for row in json.loads(
            (ROOT / "profiles" / profile / "profile.json").read_bytes())["patches"] if row["kind"] == "odex"}
            for key, profile in fmt.OFFICIAL_PROFILES.items()}
        served = {f"verify_{key}": {"apps": {app: {"rebuilt_dex_sha256": digest} for app, digest in apps.items()}}
                  for key, apps in rows.items()}
        self.assertEqual(rebuild.check_vehicle_pins(served), 49)
        with tempfile.TemporaryDirectory() as tmp, \
                patch.object(rebuild, "_final_dex_map", return_value={app: Path(tmp) / f"neev/{app}" for app in fmt.PORTER_APPS}):
            named = {**{Path(tmp) / f"neev/{app}": digest for app, digest in rows["neev"].items()},
                     **{Path(tmp) / f"neev040-port/dex/{app}.dex": digest for app, digest in rows["neev040"].items()}}
            with patch.object(qualify, "sha256_file", side_effect=lambda path: named[path]):
                self.assertEqual(qualify.check_direct_pins(Path(tmp)), 14)
                for path in list(named):
                    before, named[path] = named[path], "0" * 64
                    with self.subTest(path=path.name), self.assertRaisesRegex(RuntimeError, "pin mismatch"):
                        qualify.check_direct_pins(Path(tmp))
                    named[path] = before
        for key in set(fmt.OFFICIAL_PROFILES) - {"neev", "neev040"}:
            bad = copy.deepcopy(served)
            bad[f"verify_{key}"]["apps"]["Bluetooth"]["rebuilt_dex_sha256"] = "0" * 64
            with self.subTest(key=key), self.assertRaisesRegex(RuntimeError, key):
                rebuild.check_vehicle_pins(bad)

    def test_short_totals_are_not_a_pass(self):
        for target, name, value, message in (
                (qualify, "check_direct_pins", lambda out: 13, "핀 수"),
                (qualify.rebuild, "verify_candidate_archives", None, "누락")):
            with self.subTest(name=name), tempfile.TemporaryDirectory() as tmp:
                original = TestStageRun.run_stage
                enter = ExitStack.enter_context

                def swap(stack, context):
                    if getattr(context, "attribute", None) == name:
                        inner = context.new
                        context.new = value or (lambda *a, **k: (lambda r: dict(
                            r, native_results=dict(list(r["native_results"].items())[1:])))(inner(*a, **k)))
                    return enter(stack, context)

                with patch.object(ExitStack, "enter_context", swap):
                    install, _, _ = original(self, Path(tmp).resolve())
                self.assertIsNone(install)
                self.assertRegex(str(self.error), message)


class SecondAssemblyTests(unittest.TestCase):
    def test_the_same_command_must_give_the_same_two_zips(self):
        archive = native_zip()
        for message, files in (
                (None, {}), ("bin/DCore", {"native": native_zip(core=b"other")}), ("SafeMode", {"safe": b"PK"}),
                ("목록", {"safe": None}), ("목록", {"extra": b"x"})):
            with self.subTest(message=message), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                candidate = root / "package/candidate/Danpung_Native_Verification.zip"
                candidate.parent.mkdir(parents=True)
                candidate.write_bytes(archive)
                safe = zip_bytes({"a": b"1"})
                candidate.with_name(fmt.SAFEMODE_NAME).write_bytes(safe)

                def run_cmd(command, **options):
                    folder = Path(command[-1])
                    folder.mkdir(parents=True)
                    changed = zip_bytes({"a": b"2"}) if files.get("safe") == b"PK" else safe
                    for name, data in ((candidate.name, files.get("native", archive)),
                                       (fmt.SAFEMODE_NAME, None if "safe" in files and files["safe"] is None else changed),
                                       ("extra.zip", files.get("extra"))):
                        if data is not None:
                            (folder / name).write_bytes(data)

                rows = []
                report = types.SimpleNamespace(passed=lambda *a, **k: rows.append(a))
                tools = types.SimpleNamespace(mksh=None, env_with_libs=lambda extra_path=None: {})
                with patch.object(qualify, "run_cmd", side_effect=run_cmd):
                    arguments = (report, tools, root, candidate, archive, dict.fromkeys(fmt.OFFICIAL_PROFILES, root), False)
                    if message is None:
                        qualify.assemble_again(*arguments)
                    else:
                        with self.assertRaisesRegex(RuntimeError, message):
                            qualify.assemble_again(*arguments)
                self.assertEqual(rows, [("second_assembly", 2)] if message is None else [])

    def test_the_command_uses_only_the_chain_the_stock_and_the_checkout(self):
        chain, stock = Path("/chain"), {key: Path("/stock") / key for key in fmt.OFFICIAL_PROFILES}
        for trial in (False, True):
            command = qualify.rebuild.native_package_command(None, chain, stock, trial=trial, output=Path("/new"))
            self.assertEqual(command[-3:], ["--verification-only", "--output", Path("/new")])
            options = dict(zip(command[3:-3:2], command[4:-3:2]))
            self.assertEqual({k: v for k, v in options.items() if k in ("--stock", "--porter-dir", "--mode", "--d-native-dir", "--v040-porter-dir")}, {
                "--stock": Path("/stock/neev"), "--porter-dir": chain / "porter-fp/pack", "--mode": "native",
                "--d-native-dir": chain / "d-native", "--v040-porter-dir": chain / "neev040-port/ref040/pack"})
            self.assertEqual(options["--native-test-dir" if trial else "--native-release-dir"], chain / "package/native-dex/package")
            extra = {"--porter-pins": chain / "porter-fp/porter-pins.json", "--v040-porter-pins": chain / "neev040-port/porter-pins.json",
                     "--v040-porter-reference": chain / "package/assembled-profile/v040-reference.json"}
            self.assertEqual({k: v for k, v in options.items() if k in extra}, extra if trial else {})
            self.assertEqual(options["--profile"], chain / "package/assembled-profile/profile.json" if trial
                             else qualify.rebuild.PROFILE_DIR / "profile.json")
            self.assertEqual(len(options), 10 if trial else 7)


class RustRebuildTests(unittest.TestCase):
    @staticmethod
    def git(root, *args):
        return subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "commit.gpgSign=false",
                               "-c", "tag.gpgSign=false", "-C", str(root), *args], check=True, capture_output=True, text=True).stdout.strip()

    def test_speed_is_compared_with_the_published_program_of_the_previous_version(self):
        """태그에 커밋된 지문과 다른 파일이나 다른 버전의 파일과 비교하면 느려져도 통과할 수 있다."""
        with tempfile.TemporaryDirectory() as tmp, patch.object(qualify, "ROOT", Path(tmp) / "repo"), \
                patch.object(rust_again, "ROOT", Path(tmp) / "repo"), patch.object(fmt, "VERSION", "1.0.4-r1"):
            root, vault = Path(tmp) / "repo", Path(tmp) / "vault"
            (root / "packaging").mkdir(parents=True)
            self.git(root, "init", "-q")

            def refused(kind, message):
                with self.subTest(message=message), self.assertRaisesRegex(RuntimeError, message) as caught:
                    qualify.previous_dcore(vault)
                self.assertIs(isinstance(caught.exception, qualify.Incomplete), kind == "INCOMPLETE")

            def publish(version, pinned, shipped):
                (root / "packaging/binary-pins.json").write_text(json.dumps({"d-native/bin/DCore": fmt.sha256(pinned)}))
                self.git(root, "add", "-A")
                self.git(root, "commit", "-q", "--allow-empty", "-m", "x")
                self.git(root, "tag", "-a", "v" + version, "-m", "x")
                if shipped is not None:
                    inner, outer = io.BytesIO(), vault / f"dist/danpung-{version}-ready/assets/Danpung_{version}_Native_Install.zip"
                    with zipfile.ZipFile(inner, "w") as archive:
                        archive.writestr("bin/DCore", shipped)
                    outer.parent.mkdir(parents=True)
                    with zipfile.ZipFile(outer, "w") as archive:
                        archive.writestr("packages/danpung.zip", inner.getvalue())

            refused("INCOMPLETE", "태그")
            publish("1.0.2-r7", b"older", b"older")
            publish("1.0.3-r4", b"previous", b"previous")
            publish("1.0.4-r1", b"same version", b"same version")
            self.assertEqual(qualify.previous_dcore(vault), b"previous")
            publish("1.0.4-r0", b"pinned", b"other")
            refused("FAIL", "배포 핀과 다릅니다")
            with patch.object(fmt, "VERSION", "1.0.5-r0"):
                publish("1.0.4-r9", b"x", None)
                refused("INCOMPLETE", "1.0.4-r9.*Install.zip")

    def test_only_sources_and_pins_equal_to_the_last_annotated_tag_need_no_compile(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(rust_again, "ROOT", Path(tmp)), \
                patch.object(fmt, "VERSION", "1.0.4-r1"):
            root = Path(tmp)
            self.git(root, "init", "-q")
            self.assertIsNone(rust_again.last_official_tag())
            (root / "packaging").mkdir()

            def commit(source, **pins):
                (root / "source.rs").write_text(source, encoding="utf-8")
                (root / "packaging/binary-pins.json").write_text(json.dumps(pins), encoding="utf-8")
                self.git(root, "add", "-A")
                self.git(root, "commit", "-q", "--allow-empty", "-m", "x")
                return self.git(root, "rev-parse", "HEAD")

            old = commit("old", tool="1")
            self.git(root, "tag", "-a", "v1.0.3-r9", "-m", "x")
            new = commit("new", tool="2", other="1")
            self.git(root, "tag", "-a", "v1.0.3-r10", "-m", "x")
            for name in ("v1.0.4-r0", "v9"):  # 주석이 없거나 정식 형식이 아닌 태그
                self.git(root, "tag", name)
            self.git(root, "tag", "-a", "trial-v2.0.0-r1", "-m", "x")
            self.assertEqual(rust_again.last_official_tag(), ("v1.0.3-r10", new))
            # 시험하는 버전이나 그보다 높은 버전의 태그는 시험 전에 붙었어도 재컴파일을 줄이지 못한다.
            for name in ("v1.0.4-r1", "v1.0.10-r0"):
                self.git(root, "tag", "-a", name, "-m", "x")
                self.assertEqual(rust_again.last_official_tag(), ("v1.0.3-r10", new))
            same = lambda pins=("tool",), sources=("source.rs",), tag=new: rust_again.same_as_tag(tag, sources, pins)
            self.assertTrue(same())
            self.assertFalse(same(tag=old))
            self.assertFalse(same(tag="0" * 40))
            self.assertFalse(same(pins=("tool", "absent")))
            commit("new", tool="3", other="1")
            self.assertFalse(same())
            self.assertTrue(same(pins=("other",)))
            commit("changed", tool="2", other="1")
            self.assertFalse(same())

    @contextlib.contextmanager
    def condition(self, *needed, tag=("v1.0.3-r9", "c" * 40)):
        """빌드 네 개 가운데 needed만 소스가 태그와 다르다고 본다."""
        products = {name: row[0] for name, row in rust_again.rust_builds().items()}
        builds = {name: (row, (name,), ()) for name, row in products.items()}
        with patch.object(rust_again, "last_official_tag", return_value=tag), \
                patch.object(rust_again, "rust_builds", return_value=builds), \
                patch.object(rust_again, "same_as_tag", side_effect=lambda commit, sources, pins: sources[0] not in needed), \
                patch("sys.stdout", io.StringIO()):
            yield products

    def test_products_with_other_sources_or_without_a_tag_are_compiled(self):
        tag = ("v1.0.3-r9", "c" * 40)
        for needed, given, compiled in (((), tag, []), (("d-native",), tag, ["d-native"]),
                                        (("lp-dex-porter", "lp-danpung"), tag, ["lp-danpung", "lp-dex-porter"]),
                                        ((), None, ["d-native", "lp-danpung", "lp-native-porter", "lp-dex-porter"])):
            ran = []

            def compile_again(name, tools, work, chain, stock):
                ran.append((name, name != "lp-dex-porter" or ready.called))
                return {name: "2"}
            with self.condition(*needed, tag=given) as products, patch.object(rust_again, "compile_again", compile_again):
                ready = Mock(return_value=True)
                record = rust_again.second_builds(None, Path("work"), Path("chain"), {}, ready)
            # 변환기는 규칙 팩을 기다린다.
            self.assertEqual(sorted(ran), sorted((name, True) for name in compiled))
            self.assertEqual(ready.called, "lp-dex-porter" in compiled)
            self.assertEqual((record["tag"], record["tag_commit"]), given or (None, None))
            self.assertEqual(record["builds"], {name: {"state": "compiled", "second": {name: "2"}} if name in compiled
                                                else {"state": "not-required"} for name in products})
        with self.condition("lp-dex-porter"), self.assertRaisesRegex(RuntimeError, "규칙 팩"):
            rust_again.second_builds(None, Path("work"), Path("chain"), {}, lambda: False)

    def test_a_pin_commit_keeps_only_the_second_compiles_it_still_needs(self):
        done = {"tag": None, "tag_commit": None, "builds": {
            "d-native": {"state": "compiled", "second": {"d": "1"}}, "lp-danpung": {"state": "compiled", "second": {"x": "1"}},
            "lp-dex-porter": {"state": "not-required"}, "lp-native-porter": {"state": "not-required"}}}
        with self.condition("d-native", "lp-dex-porter"), patch.object(rust_again, "compile_again", return_value={"new": "2"}) as again:
            builds = rust_again.second_builds(None, Path("work"), Path("chain"), {}, lambda: True, done=done)["builds"]
        self.assertEqual([call.args[0] for call in again.call_args_list], ["lp-dex-porter"])  # 지문이 새로 달라진 빌드
        self.assertEqual(builds, {
            "d-native": done["builds"]["d-native"], "lp-dex-porter": {"state": "compiled", "second": {"new": "2"}},
            "lp-danpung": {"state": "not-required"}, "lp-native-porter": {"state": "not-required"}})

    def test_the_recorded_second_compile_is_judged_against_the_zip(self):
        """적힌 상태를 믿지 않는다. 필요한 기록이 없거나 다르면 어느 쪽 PC에서 확인하든 실패한다."""
        module = rust_again.template_builder("lp-danpung")
        blank = module.SENTINEL + module.UNSTAMPED_MARK + b"\0" * (module.SLOT_SIZE - len(module.SENTINEL + module.UNSTAMPED_MARK))
        tools = {"bin/" + name: module.stamp_slot(name.encode() + blank + b"end", b"table") for name in rust_again.TEMPLATES}
        members = {**fmt.read_zip(fmt.read_zip(native_zip())["packages/danpung.zip"]), **tools, fmt.DEX_NATIVE_TOOL: b"arm",
                   fmt.DEX_NATIVE_INDEX: b"rows", **{n: n.encode() for n in fmt.DEX_NATIVE_RULES}}
        archive = zip_bytes({**fmt.read_zip(native_zip()), "packages/danpung.zip": zip_bytes(members)})
        second = {"d-native": fmt.archive_identity(archive)[2],
                  "lp-dex-porter": {n: fmt.sha256(members[n]) for n in (fmt.DEX_NATIVE_TOOL, fmt.DEX_NATIVE_INDEX, *fmt.DEX_NATIVE_RULES)},
                  **{name: {"bin/" + name: fmt.sha256(name.encode() + blank + b"end")} for name in rust_again.TEMPLATES}}

        def record(*compiled, tag=("v1.0.3-r9", "c" * 40)):
            return {"tag": tag and tag[0], "tag_commit": tag and tag[1], "builds": {
                name: {"state": "compiled", "second": dict(rows)} if name in compiled else {"state": "not-required"}
                for name, rows in second.items()}}

        for needed, tag in ((("d-native",), ("v1.0.3-r9", "c" * 40)), (tuple(second), None), ((), ("v1.0.3-r9", "c" * 40))):
            with self.condition(*needed, tag=tag) as products:
                rows = []
                report = types.SimpleNamespace(passed=lambda *a, **k: rows.append((a, k)))
                good = rust_again.finish(record(*needed, tag=tag), archive)
                with patch.object(rust_again, "run_templates", return_value=fmt.TEMPLATE_RUNS) as templates:
                    qualify.rebuild_rust(report, {"rust_rebuild": good}, archive, "qemu")
                self.assertEqual(templates.call_args.args[:2], (archive, "qemu"))
            (_, count), detail = rows[0]
            self.assertEqual((count, detail.get("tag"), detail["ran_in"]), (len(fmt.RUST_PRODUCTS), tag and tag[0], "assembly"))
            self.assertEqual(detail["template_runs"], fmt.TEMPLATE_RUNS)
            self.assertEqual(detail["products"], {p: "compiled" if name in needed else "not-required"
                                                  for name, row in products.items() for p in row})

        with self.condition(*second):
            good = json.dumps(rust_again.finish(record(*second), archive))

            def refused(message, change):
                bad = json.loads(good)
                bad = change(bad) or bad
                with self.subTest(message=message), self.assertRaisesRegex(RuntimeError, message):
                    qualify.rebuild_rust(None, {"rust_rebuild": bad}, archive, None)
            with self.assertRaisesRegex(RuntimeError, "기록이 없거나"):
                qualify.rebuild_rust(None, {}, archive, None)
            for change in (lambda r: r.pop("tag") and None, lambda r: r["builds"].pop("d-native") and None, lambda r: r.update(more=1),
                           lambda r: r.update(builds=[]), lambda r: ["compiled"]):
                refused("기록이 없거나", change)
            for name in second:
                refused("compiled이어야", lambda r: r["builds"].update({name: {"state": "not-required"}}))
                refused("compiled이어야", lambda r: r["builds"].update({name: None}))
                for label in ("first", "second"):
                    refused("지문이 빠졌습니다", lambda r: r["builds"][name].pop(label) and None)
                    refused(label, lambda r: r["builds"][name][label].update({min(r["builds"][name][label]): "0" * 64}))
                    refused(label, lambda r: r["builds"][name][label].popitem() and None)
                    refused(label, lambda r: r["builds"][name][label].update(more="0" * 64))
                    refused(label, lambda r: r["builds"][name].update({label: None}))
            for tag in ({"tag": "v1.0.3-r8"}, {"tag_commit": "d" * 40}, {"tag": None, "tag_commit": None}):
                refused("정식 태그가 다릅니다", lambda r: r.update(tag))
        # 소스가 그대로인 제품을 다시 만들었다고 적어도 맞지 않는 기록이다.
        with self.condition(), self.assertRaisesRegex(RuntimeError, "not-required이어야"):
            qualify.rebuild_rust(None, {"rust_rebuild": json.loads(good)}, archive, None)
        # 조립하는 PC에서도 두 결과가 다르면 넘기기 전에 멈춘다.
        with self.condition("lp-danpung"), self.assertRaisesRegex(RuntimeError, "second"):
            other = record("lp-danpung")
            other["builds"]["lp-danpung"]["second"] = {"bin/lp-danpung": "0" * 64}
            rust_again.finish(other, archive)

    def test_the_programs_in_the_zip_must_refuse_a_wrong_table(self):
        """빌드 스크립트의 거부 시험을 ZIP에 든 템플릿에 실행한다. 거절하지 않는 프로그램이나 다른 템플릿은 통과하지 못한다."""
        module = rust_again.template_builder("lp-danpung")
        template, ran = module.TEMPLATE_PATH.read_bytes(), []
        stamped = {"bin/lp-danpung": module.stamp_slot(template, b"table")}

        def archive(data):
            members = {**fmt.read_zip(fmt.read_zip(native_zip())["packages/danpung.zip"]), **data}
            return zip_bytes({**fmt.read_zip(native_zip()), "packages/danpung.zip": zip_bytes(members)})

        def accepts(command, **options):
            ran.append(command)
            return subprocess.CompletedProcess(command, 0, "", "")
        with patch.object(rust_again, "TEMPLATES", {"lp-danpung": rust_again.TEMPLATES["lp-danpung"]}), \
                patch.object(rust_again.subprocess, "run", accepts):
            with self.assertRaisesRegex(RuntimeError, "ZIP에 든 실행 파일과 다릅니다"):
                rust_again.run_templates(archive({"bin/lp-danpung": stamped["bin/lp-danpung"] + b"x"}), "qemu", None)
            self.assertEqual(ran, [])
            with self.assertRaisesRegex(RuntimeError, "lp-danpung: .*did not refuse"):
                rust_again.run_templates(archive(stamped), "qemu", lambda name: Path(name))
            self.assertEqual(ran[0][0], "qemu")
            # 시험 단계는 이 시험을 빼고 통과 기록을 남길 수 없다.
            with patch.object(rust_again, "check", return_value=({}, None)), patch.object(qualify.test_kit, "program", Path), \
                    self.assertRaisesRegex(RuntimeError, "did not refuse"):
                qualify.rebuild_rust(None, {}, archive(stamped), "qemu")

    def test_every_build_is_listed_once_with_the_sources_it_reads(self):
        builds = rust_again.rust_builds()
        self.assertEqual(sorted(p for products, _, _ in builds.values() for p in products), sorted(fmt.RUST_PRODUCTS))
        pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
        for name, (_, sources, wanted) in builds.items():
            with self.subTest(name=name):
                self.assertTrue(set(wanted) <= set(pins))
                self.assertEqual([s for s in sources if not (ROOT / s).exists()], [])
        crate = ROOT / "src/kr-livepatch/dex-porter/src"
        outside = {(path.parent / target).resolve().relative_to(ROOT).as_posix() for path in crate.rglob("*.rs")
                   for target in re.findall(r'(?:#\[path = |include_(?:bytes|str)!\()"([^"]+)"', path.read_text(encoding="utf-8"))}
        self.assertEqual({p for p in outside if not p.startswith("src/kr-livepatch/dex-porter/")}, set(builds["lp-dex-porter"][1][1:]))

    def test_the_second_compile_starts_from_nothing(self):
        stock = {"neev": Path("39"), "neev040": Path("40")}
        with tempfile.TemporaryDirectory() as tmp:
            work, chain = Path(tmp), Path("chain")

            def build(tools, folder, stocks, packs):
                self.assertEqual((folder, stocks, packs), (work / "lp-dex-porter", {"V039": Path("39"), "V040": Path("40")}, {
                    "V039": chain / "porter-fp/pack", "V040": chain / "neev040-port/ref040/pack"}))
                (folder / "package/bin").mkdir(parents=True)
                (folder / "package" / fmt.DEX_NATIVE_TOOL).write_bytes(b"arm")
                (folder / "package/more").write_bytes(b"x")
                return folder / "package"
            with patch.object(rust_again.rebuild.native_dex, "build", side_effect=build):
                self.assertEqual(rust_again.compile_again("lp-dex-porter", None, work, chain, stock),
                                 {fmt.DEX_NATIVE_TOOL: fmt.sha256(b"arm"), "more": fmt.sha256(b"x")})

            def run(command, *, log_path, env, timeout):
                self.assertEqual(env["DANPUNG_NO_WSL"], "1")
                self.assertTrue({"--fast", "--fresh"} <= set(command))  # --fresh가 핀과 같은 이전 결과를 다시 쓰지 않게 한다
                (work / "d-native/0123/bin").mkdir(parents=True)
                for name in (*rust_again.rebuild._build_d_native().PRODUCT_NAMES, "build-receipt.json"):
                    (work / "d-native/0123" / name).write_bytes(name.encode())
            with patch.object(rust_again, "run_cmd", side_effect=run):
                self.assertEqual(rust_again.compile_again("d-native", types.SimpleNamespace(env_with_libs=dict), work, chain, stock),
                                 {n: fmt.sha256(n.encode()) for n in (*fmt.ACTIVE_D_LIBS, "bin/DCore")})
            for name in rust_again.TEMPLATES:
                (work / name).mkdir()
                (work / name / "built").write_bytes(b"new")
                with patch.object(rust_again, "compile_template", side_effect=lambda name, folder: folder / "built"):
                    self.assertEqual(rust_again.compile_again(name, None, work, chain, stock), {"bin/" + name: fmt.sha256(b"new")})


class HistoryAccessTests(unittest.TestCase):
    """새 체인은 시험 단계가 도는 동안과 모든 기록이 맞는 통과 뒤에만 회귀와 뒤 시험이 읽을 수 있다."""

    def make(self, root, *, phase="regression", trial=False, host="linux"):
        """phase: regression(회귀가 도는 중), after(뒤 시험이 도는 중), passed(설치 이름까지 붙음)."""
        archive = native_zip("fast-test" if trial else "official-release")
        chain = assembled_chain(root, archive, trial=trial)
        package = chain["stages"]["package"]
        package.update(mode="verified-candidate", dex_comparison={"java_matches": 63})
        chain.update(test_state=fmt.TEST_STAGE, qemu_arm_verified=True, host_os=host)
        report = qualification(archive)
        install = root / "package/usb" / Path(package["install_zip"]).name.replace("Verification", "Install")
        if phase != "passed":
            report.update(status="RUNNING", evidence={})  # write()가 체인 영수증의 지문만 적는다
            report["tests"].update({name: {"status": "NOT_RUN", "count": 0} for name in fmt.AFTER_HISTORY})
        if phase == "regression":
            report["tests"][fmt.CP_HISTORY] = {"status": "RUNNING", "count": 0}
        else:
            package["install_zip"] = install.as_posix()
        if phase == "passed":
            install.parent.mkdir(parents=True, exist_ok=True)
            install.write_bytes(archive)
        self.write(root, chain, report)
        return archive, chain, report

    @staticmethod
    def write(root, chain, report, *, bind=True):
        raw = json.dumps(chain).encode()
        (root / "chain-receipt.json").write_bytes(raw)
        if bind:
            report["evidence"]["chain-receipt.json"] = fmt.sha256(raw)
        (root / fmt.QUALIFICATION_NAME).write_text(json.dumps(sealed(report)), encoding="utf-8")

    def refused(self, chain, root):
        with self.assertRaises(ValueError):
            history.native_chain_tier(chain, root)

    def test_running_stage_is_accepted_only_after_the_earlier_tests(self):
        before = set(fmt.CHAIN_TESTS) - {fmt.CP_HISTORY, *fmt.AFTER_HISTORY}
        for trial, phase in ((False, "regression"), (True, "regression"), (False, "after"), (True, "after")):
            with tempfile.TemporaryDirectory() as tmp, patch.object(history, "_test_stage_running", return_value=True):
                root = Path(tmp)
                archive, chain, report = self.make(root, phase=phase, trial=trial)
                self.assertEqual(history.native_chain_tier(chain, root), TIERS[trial])
                with patch.dict(os.environ, DANPUNG_HISTORY_CHAIN_OUT=str(root)):
                    self.assertEqual(history.native_chain_tier(chain), TIERS[trial])
                (root / "package/installed-native-native").mkdir(parents=True)
                path = root / "a.zip"
                path.write_bytes(archive)
                self.assertEqual(history.resolve_installed_native_dir(root, path), root / "package/installed-native-native")
                for name in fmt.CHAIN_TESTS:
                    for status in ("NOT_RUN", "FAIL", "INCOMPLETE", "RUNNING", "PASS"):
                        changed = copy.deepcopy(report)
                        changed["tests"][name]["status"] = status
                        self.write(root, chain, changed)
                        # 뒤 시험 하나가 실패해도 함께 도는 다른 시험은 읽던 체인을 계속 읽는다. 설치 이름은 붙지 않는다.
                        # 회귀가 실패하면 영수증이 나오지 않으므로 아무도 더 읽지 못한다.
                        allowed = {"PASS"} if name in before else {"NOT_RUN", "RUNNING", "PASS"} if name == fmt.CP_HISTORY else \
                            {"NOT_RUN", "FAIL", "INCOMPLETE", "RUNNING", "PASS"}
                        with self.subTest(phase=phase, name=name, status=status):
                            if status in allowed:
                                self.assertEqual(history.native_chain_tier(chain, root), TIERS[trial])
                            else:
                                self.refused(chain, root)
                for change in ({"status": "PASS"}, {"status": "FAIL"}, {"status": "INCOMPLETE"}, {"archive_sha256": "0" * 64},
                               {"tests": {}}, {"tests": {k: v for k, v in report["tests"].items() if k != "stock"}},
                               {"tests": {k: v for k, v in report["tests"].items() if k != "host"}}, {"evidence": None}):
                    self.write(root, chain, {**report, **change}, bind=False)
                    with self.subTest(change=str(change)[:60]):
                        self.refused(chain, root)
                self.write(root, chain, report)
                edited = json.loads((root / fmt.QUALIFICATION_NAME).read_bytes())
                edited["handover_sha256"] = "9" * 64
                (root / fmt.QUALIFICATION_NAME).write_text(json.dumps(edited), encoding="utf-8")
                self.refused(chain, root)
                (root / fmt.QUALIFICATION_NAME).unlink()
                self.refused(chain, root)

    def test_chain_receipt_is_fixed_before_the_regression_starts(self):
        for phase in ("regression", "after"):
            with tempfile.TemporaryDirectory() as tmp, patch.object(history, "_test_stage_running", return_value=True):
                root = Path(tmp)
                _, chain, report = self.make(root, phase=phase)
                history.native_chain_tier(chain, root)
                changed = dict(chain, total_seconds=2.0)
                self.write(root, changed, report, bind=False)
                self.refused(changed, root)
                del report["evidence"]["chain-receipt.json"]
                self.write(root, chain, report, bind=False)
                self.refused(chain, root)

    def test_stopped_pending_or_changed_chain_is_refused(self):
        for phase in ("regression", "after"):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                _, chain, report = self.make(root, phase=phase)
                self.refused(chain, root)  # 잠금 없음
                with patch.object(history, "_test_stage_running", return_value=True):
                    history.native_chain_tier(chain, root)
                    for change in ({"test_state": "pending"}, {"test_state": "running"}, {"test_state": "passed"}, {"test_state": None},
                                   {"qemu_arm_verified": False}, {"host_os": "windows"}, {"host_os": None}):
                        bad = {**chain, **change}
                        self.write(root, bad, report)
                        with self.subTest(phase=phase, change=change):
                            self.refused(bad, root)
                    self.write(root, chain, report)
                    self.refused(dict(chain, note=1), root)  # 파일과 다른 체인
                    self.refused({k: v for k, v in assembled_chain(root, b"").items() if k != "test_state"}, root)  # 표시만 지운 조립 체인

    def test_windows_chains_are_read_only_through_the_test_stage(self):
        for phase in ("regression", "after", "passed"):
            with tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                _, chain, _ = self.make(root, phase=phase, host="windows-native")
                with patch.object(history, "_test_stage_running", return_value=phase != "passed"):
                    self.assertEqual(history.native_chain_tier(chain, root), TIERS[0])
                if phase != "passed":
                    self.refused(chain, root)
                # 시험 단계가 없는 이전 형식의 체인은 지금처럼 Linux에서 조립한 것만 받는다.
                old = {k: v for k, v in chain.items() if k != "test_state"}
                self.refused(old, root)
                self.assertEqual(history.native_chain_tier(dict(old, host_os="linux"), root), TIERS[0])

    def test_finished_stage_needs_every_record_to_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive, chain, report = self.make(root, phase="passed")
            self.assertEqual(history.native_chain_tier(chain, root), TIERS[0])
            install = root / "package/usb" / Path(chain["stages"]["package"]["install_zip"]).name
            install.write_bytes(native_zip(core=b"other"))
            self.refused(chain, root)
            install.unlink()  # 설치 이름이 없으면 통과한 단계가 아니다
            self.refused(chain, root)
            install.write_bytes(archive)
            for name in ("stock", *fmt.AFTER_HISTORY):
                bad = copy.deepcopy(report)
                bad["tests"][name]["status"] = "NOT_RUN"
                self.write(root, chain, bad)
                with self.subTest(name=name):
                    self.refused(chain, root)
            self.write(root, chain, report)
            (root / "chain-receipt.json").write_text(json.dumps(chain, indent=1), encoding="utf-8")
            self.refused(chain, root)

    def test_archive_and_chain_must_use_the_same_format(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(history, "_test_stage_running", return_value=True):
            root = Path(tmp)
            archive, chain, _ = self.make(root)
            outer = fmt.read_zip(archive)
            old = {k: v for k, v in native_receipt().items() if k not in ("receipt_format", "arm_tests")}
            outer["BUILD_RECEIPT.json"] = json.dumps(dict(old, host_os="linux", qemu_arm_verified=True))
            path = root / "old.zip"
            path.write_bytes(zip_bytes(outer))
            with self.assertRaisesRegex(ValueError, "형식 불일치"):
                history.resolve_installed_native_dir(root, path)
            legacy = {k: v for k, v in chain.items() if k != "test_state"}
            (root / "chain-receipt.json").write_text(json.dumps(legacy), encoding="utf-8")
            self.assertEqual(history.native_chain_tier(legacy, root), TIERS[0])
            path.write_bytes(archive)
            with self.assertRaisesRegex(ValueError, "형식 불일치"):
                history.resolve_installed_native_dir(root, path)

    def test_lock_must_be_held_on_linux(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.assertFalse(history._test_stage_running(root))
            if sys.platform == "linux":
                with qualify.running(root):
                    self.assertTrue(history._test_stage_running(root))
                    with self.assertRaises(BlockingIOError), qualify.running(root):
                        pass
                self.assertFalse(history._test_stage_running(root))
                for phase in ("regression", "after"):
                    _, chain, _ = self.make(root, phase=phase)
                    with qualify.running(root):
                        self.assertEqual(history.native_chain_tier(chain, root), TIERS[0])
                        with patch.object(history.sys, "platform", "win32"):
                            self.refused(chain, root)


RECORD = {"files": {"x": {"changed": True}}}  # refresh_pins.write()의 결과


class RebuildEntryTests(unittest.TestCase):
    REMOVED = ("--universal-test", "--with-fast-test", "--official-fast-only", "--neev040-fast-test", "--neev-fast-test",
               "--neev-ax1-fast-test", "--strict-neev-pins", "--verification-only", "--linux-verify", "--export-profile")

    def run_main(self, *options, platform="linux", package=None, refuse=None, refresh=None, write=None, prebuilt=True, refreshed=None):
        """rebuild.main()을 가짜 단계로 실행한다. refresh는 --refresh-pins에 줄 폴더의 이름, refreshed는 take_over의 결과다."""
        rebuild = qualify.rebuild
        with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
            root = Path(tmp).resolve()
            stock = root / "vault/stock"
            (root / "dn").mkdir()
            for profile in fmt.OFFICIAL_PROFILES.values():
                (stock / profile / "system").mkdir(parents=True)
            done = {"pass": True}
            stages = ("generate_stubs", "run_java_owner", "run_owner", "run_java_delete", "run_delete", "run_java_lanes",
                      "run_lanes", "run_usbwifi_existing", "run_bluetooth", "_run_dalvik_verify", "build_packs",
                      "run_aanav_native", "run_cpcore_native", "run_iap2_native", "_run_components", "_run_manager")
            mocks = {name: stack.enter_context(patch.object(rebuild, name, side_effect=lambda *a, **k: dict(done)))
                     for name in stages}
            candidate = root / "candidate.zip"
            candidate.write_bytes(b"zip")
            mocks["_run_package"] = stack.enter_context(patch.object(
                rebuild, "_run_package", side_effect=lambda *a, **k: dict(done, install_zip=str(candidate), **(package or {}))))
            for name, value in (("second_builds", {"builds": {}}), ("finish", {"builds": {"x": {"state": "compiled"}}})):
                mocks[name] = stack.enter_context(patch.object(rust_again, name, return_value=value))
            mocks["replay_rules"] = stack.enter_context(patch.object(rebuild, "replay_rules", return_value={"result": {"verify": 1}}))
            mocks["build_dex_porter"] = stack.enter_context(patch.object(rebuild, "build_dex_porter", return_value=root / "dex"))
            for name, value in (("sha256_file", "0" * 64), ("check_committed_pins", None), ("_build_d_native", None), ("checkout_commit", COMMIT), ("restore_bases", {
                    k: None for k in ("HKMC_DiPO", "HKMC_BtSettings", "HKMC_GPM", "HKMC_Navi_ExSL", "Iap2ServerApp",
                                      "libautoreceiver_infobank.so")}), ("run_cmd", None),
                    ("_final_dex_map", {}), ("_collect_edited_methods", {}), ("d_native_elfs", {}), ("check_additional_stock", None)):
                mocks[name] = stack.enter_context(patch.object(rebuild, name, return_value=value))
            mocks["verify"] = stack.enter_context(patch.object(rebuild, "_verify_d_native_dir", side_effect=lambda path, **k: path))
            mocks["copy"] = stack.enter_context(patch.object(rebuild, "_copy_d_native", side_effect=lambda a, b: b))
            stack.enter_context(patch.object(rebuild.vp, "check_stock"))
            tools = stack.enter_context(patch.object(rebuild, "ToolEnv"))
            tools.return_value.arm_bin_dir = None
            tools.return_value.summary.return_value = {}
            tools.return_value.env_with_libs.side_effect = dict
            for name in ("qualify", "check_inputs", "clean_commit"):
                mocks[name] = stack.enter_context(patch.object(qualify, name))
            for name in ("use_pinned_rust", "ensure_case_sensitive_dir"):
                mocks[name] = stack.enter_context(patch.object(rebuild, name))
            out = root / "out"

            def before_any_output(*args, **kwargs):
                self.assertFalse(out.exists(), "출력 폴더보다 입력 확인이 먼저다")
            for name in ("use_pinned_rust", "check_inputs", "clean_commit"):
                mocks[name].side_effect = before_any_output
            refresh_pins = types.SimpleNamespace(write=Mock(side_effect=write), check_published=Mock(), seal=Mock(),
                                                 take_over=Mock(return_value=refreshed),
                                                 check_source=Mock(side_effect=before_any_output))
            mocks.update(vars(refresh_pins))
            stack.enter_context(patch.dict(sys.modules, refresh_pins=refresh_pins))
            mocks["version_problems"] = stack.enter_context(patch.object(rebuild.fmt, "version_problems", return_value=[]))
            if refuse:
                mocks[refuse].side_effect = RuntimeError(refuse)
            stack.enter_context(patch.dict(os.environ))
            os.environ.pop("DANPUNG_D_NATIVE_DIR", None)
            stack.enter_context(patch.object(rebuild.sys, "platform", platform))
            stack.enter_context(patch.object(rebuild.sys, "argv", [
                "rebuild.py", "--private-dir", str(root / "vault"), "--out", str(out),
                *(("--d-native-dir", str(root / "dn")) if prebuilt else ()),
                *(("--refresh-pins", str(root / refresh)) if refresh else ()),
                *(("--refreshed", str(root / "before")) if refreshed else ()), *options]))
            mocks["stdout"] = stack.enter_context(patch("sys.stdout", io.StringIO()))
            stack.enter_context(patch("sys.stderr", io.StringIO()))
            if refuse:
                with self.assertRaisesRegex(RuntimeError, refuse):
                    rebuild.main()
                self.assertFalse(out.exists() or mocks["qualify"].called or mocks["use_pinned_rust"].called)
                return None
            try:
                rebuild.main()
            except RuntimeError:
                self.assertFalse(out.exists())
                raise
            files = {p.relative_to(out).as_posix(): p.read_bytes() for p in out.rglob("*.json")}
            return root, files, mocks

    def test_assemble_only_leaves_a_pending_chain_and_a_hand_over_list(self):
        for flag in ("--native-release", "--native-test"):
            with self.subTest(flag=flag):
                root, files, mocks = self.run_main(flag, "--assemble-only")
                chain = json.loads(files["chain-receipt.json"])
                self.assertEqual((chain["test_state"], chain["qemu_arm_verified"]), ("pending", False))
                self.assertEqual(set(chain["stages"]), set(qualify.rebuild.STAGES))
                self.assertEqual(chain["rust_rebuild"], {"builds": {"x": {"state": "compiled"}}})
                self.assertEqual(chain["rule_port"], {"result": {"verify": 1}})
                self.assertEqual([mocks[name].call_count for name in ("replay_rules", "build_dex_porter", "check_committed_pins")], [1, 1, 1])
                self.assertNotIn("stages_built", chain)
                self.assertEqual(mocks["finish"].call_args.args, ({"builds": {}}, b"zip"))
                # 비교는 각 단계가 직접 보고한다. 실행하지 않은 비교를 조립 옵션만 보고 적지 않는다.
                self.assertFalse(any("repeat_assembly" in chain["stages"][s] for s in qualify.rebuild.REPEAT_CHECKED))
                self.assertFalse(mocks["use_pinned_rust"].called)
                self.assertIn("handover.json", files)
                self.assertNotIn(str(root), files["handover.json"].decode())
                self.assertEqual(mocks["copy"].call_args.args[1], root / "out/d-native")
                self.assertTrue(all(call.kwargs == {"require_pins": True}
                                    for name in ("verify", "d_native_elfs") for call in mocks[name].call_args_list))
                self.assertFalse(any(mocks[name].called for name in ("qualify", "check_inputs")))

    def test_one_command_build_runs_both_halves(self):
        root, files, mocks = self.run_main("--native-release")
        self.assertIn("assembly/handover.json", files)
        args = mocks["qualify"].call_args
        self.assertEqual(args.args, (root / "out/assembly", root / "out"))
        self.assertEqual(set(args.kwargs["stock_dirs"]), set(fmt.OFFICIAL_PROFILES))
        given = mocks["check_inputs"].call_args
        self.assertEqual((given.args, given.kwargs["stock_dirs"]), ((root / "out",), args.kwargs["stock_dirs"]))
        for name in ("check_inputs", "clean_commit"):  # 시험할 수 없으면 조립도 시작하지 않는다.
            self.run_main("--native-release", refuse=name)
        for options in (("--native-release", "--assemble-only"), ("--native-test", "--assemble-only")):
            self.run_main(*options, refuse="clean_commit")
        self.run_main("--native-release", platform="win32", refuse="clean_commit")

    def test_an_app_of_another_version_is_never_assembled(self):
        """packaging/release.json만 올리면 바뀌는 지문이 없어, 옛 버전의 앱을 새 이름의 ZIP에 담을 수 있었다."""
        taken = {"stages": {}, "rule_port": {}, "rust_rebuild": {}, "stages_built": {}}
        for options, more in ((("--native-test",), {}), (("--native-release",), {}), ((), {}), (("--native-test", "--assemble-only"), {}),
                              (("--native-test",), {"refreshed": taken, "prebuilt": False})):
            for platform in ("linux", "win32"):
                with self.subTest(options=options, platform=platform, refreshed=bool(more)):
                    self.run_main(*options, platform=platform, refuse="version_problems", **more)
        with patch.object(fmt, "version_problems", return_value=["a.java"]), self.assertRaisesRegex(RuntimeError, "a.java"):
            qualify.rebuild.check_version()

    def test_a_full_run_without_a_mode_is_a_trial_and_never_a_release(self):
        line = "--native-test와 같은 시험본"
        for platform in ("linux", "win32"):
            for options in ((), ("--assemble-only",)):
                with self.subTest(platform=platform, options=options):
                    _, files, mocks = self.run_main(*options, platform=platform)
                    whole = platform == "linux" and not options
                    chain = json.loads(files["assembly/chain-receipt.json" if whole else "chain-receipt.json"])
                    self.assertIs(chain["native_test"], True)
                    self.assertNotIn("native_release", chain)
                    self.assertIs(mocks["_run_package"].call_args.kwargs["trial"], True)
                    self.assertEqual(mocks["stdout"].getvalue().count(line), 1)
                    self.assertEqual(mocks["qualify"].called, whole)
                    self.run_main(*options, platform=platform, refuse="clean_commit")
        for flag, trial in (("--native-test", True), ("--native-release", False)):
            _, files, mocks = self.run_main(flag, "--assemble-only")
            self.assertIs(mocks["_run_package"].call_args.kwargs["trial"], trial)
            self.assertEqual("native_test" in json.loads(files["chain-receipt.json"]), trial)
            self.assertNotIn(line, mocks["stdout"].getvalue())

    def test_the_assembly_never_claims_the_qemu_tests(self):
        for options in (("--native-test", "--assemble-only"), ("--stages", "stubs")):
            _, files, _ = self.run_main(*options, package={"qemu_arm_verified": True})
            self.assertIs(json.loads(files["chain-receipt.json"])["qemu_arm_verified"], False)

    def refused(self, *options, **settings):
        for platform in ("linux", "win32"):
            with self.subTest(options=options, platform=platform), self.assertRaises(SystemExit) as stopped:
                self.run_main(*options, platform=platform, **settings)
            self.assertEqual(stopped.exception.code, 2)

    def test_removed_options_are_refused(self):
        for option in self.REMOVED:
            self.refused(option)
            self.refused("--native-test", option)

    def test_invalid_combinations_stay_refused(self):
        for options in (("--native-test", "--native-release"), ("--native-release", "--stages", "stubs"),
                        ("--native-test", "--stages", "stubs"), ("--assemble-only", "--stages", "stubs"),
                        ("--stages", "package"), ("--stages", "stubs,package"), ("--propagate",),
                        ("--native-test", "--propagate"), ("--native-release", "--propagate")):
            self.refused(*options)
        self.refused("--stages", "stubs", "--expect-same-patch-tools", "x.zip")
        for options in (("--native-test",), ("--native-release",), ("--stages", "stubs"), ("--assemble-only",), ("--propagate",),
                        ("--expect-same-patch-tools", "x.zip")):
            self.refused(*options, refresh="pins")

    def test_partial_stages_have_no_mode_and_make_no_package(self):
        for platform in ("linux", "win32"):
            for extra in ((), ("--propagate",)):
                with self.subTest(platform=platform, extra=extra):
                    _, files, mocks = self.run_main("--stages", "porter-fp,aanav-native", *extra, platform=platform)
                    self.assertEqual(set(files), {"chain-receipt.json"})
                    chain = json.loads(files["chain-receipt.json"])
                    self.assertFalse({"native_test", "native_release", "test_state"} & set(chain))
                    # porter-fp runs dalvik-verify, including the independent
                    # climate Binder JAR. No manager or package is requested.
                    self.assertEqual(set(chain["stages"]), {
                        "stubs", "java-owner", "owner", "java-delete", "delete", "java-lanes",
                        "lanes", "usbwifi-existing", "bluetooth", "dalvik-verify",
                        "porter-fp", "aanav-native", "components",
                    })
                    mocks["_run_components"].assert_called_once()
                    mocks["_run_manager"].assert_not_called()
                    self.assertIs(chain["propagate"], bool(extra))
                    for name in ("run_owner", "run_usbwifi_existing", "run_bluetooth", "run_aanav_native"):
                        self.assertIs(mocks[name].call_args.kwargs["propagate"], bool(extra))
                    self.assertIs(mocks["d_native_elfs"].call_args.kwargs["require_pins"], not extra)
                    self.assertFalse(any(mocks[name].called for name in (
                        "_run_package", "qualify", "clean_commit", "write", "second_builds", "run_cmd", "replay_rules",
                        "build_dex_porter")))

    def test_windows_native_always_stops_before_the_tests(self):
        for flag in ("--native-release", "--native-test"):
            for extra in ((), ("--assemble-only",)):
                with self.subTest(flag=flag, extra=extra):
                    _, files, mocks = self.run_main(flag, *extra, platform="win32")
                    chain = json.loads(files["chain-receipt.json"])
                    self.assertEqual((chain["host_os"], chain["test_state"], chain["qemu_arm_verified"]),
                                     ("windows-native", "pending", False))
                    self.assertEqual(set(files), {"chain-receipt.json", "handover.json"})
                    self.assertFalse(mocks["qualify"].called)
                    self.assertEqual(set(mocks["use_pinned_rust"].call_args.args[1]), set(fmt.OFFICIAL_PROFILES))

    def test_refresh_runs_every_stage_but_the_package_and_hands_over_the_result(self):
        for platform in ("linux", "win32"):
            with self.subTest(platform=platform):
                before, began = [], time.time()
                root, files, mocks = self.run_main(refresh="pins", platform=platform,
                                                   write=lambda *a, **k: before.append(sys.stdout.getvalue()) or RECORD)
                self.assertEqual(set(files), {"chain-receipt.json"})
                chain = json.loads(files["chain-receipt.json"])
                self.assertFalse({"native_test", "native_release", "test_state"} & set(chain))
                self.assertIs(chain["propagate"], True)
                self.assertEqual(set(chain["stages"]), set(qualify.rebuild.STAGES) - {"package"})
                self.assertFalse(any(mocks[name].called for name in ("_run_package", "qualify", "check_inputs", "check_committed_pins")))
                # 다음 커밋의 조립이 그대로 쓰도록 재실행, 변환기와 두 번째 컴파일도 여기서 한 번 한다.
                self.assertEqual([mocks[name].call_count for name in ("replay_rules", "build_dex_porter", "second_builds")], [1, 1, 1])
                self.assertEqual((chain["rule_port"], chain["rust_rebuild"]), ({"result": {"verify": 1}}, {"builds": {}}))
                self.assertEqual(mocks["seal"].call_args.args[1:], (root / "out", RECORD))
                for name in ("run_owner", "run_usbwifi_existing", "run_bluetooth"):
                    self.assertIs(mocks[name].call_args.kwargs["propagate"], True)
                for name in ("_run_components", "_run_manager"):
                    self.assertIs(mocks[name].call_args.args[-1], True)
                # 새로 쓰지 않는 네이티브 출력 지문이 어긋나면 쓸 수 없는 핀을 만들기 전에 멈춘다.
                for name in ("run_aanav_native", "run_cpcore_native", "run_iap2_native"):
                    self.assertIs(mocks[name].call_args.kwargs["propagate"], False)
                self.assertTrue(all(call.kwargs == {"require_pins": False}
                                    for name in ("verify", "d_native_elfs") for call in mocks[name].call_args_list))
                self.assertEqual(mocks["copy"].call_args.args[1], root / "out/d-native")
                self.assertEqual(mocks["check_published"].call_args.args, ({"pass": True},))  # porter-fp의 결과
                mocks["write"].assert_called_once()
                args, options = mocks["write"].call_args
                self.assertEqual(args[1:], (root / "out", root / "pins"))
                self.assertEqual(set(options), {"stages", "stock_dirs", "ported", "package", "private_dir", "since"})
                self.assertTrue(began <= options["since"] <= time.time())
                self.assertEqual((options["ported"], options["package"]), ({"verify": 1}, root / "dex"))
                self.assertEqual(options["stages"], chain["stages"])
                self.assertEqual(set(options["stock_dirs"]), set(fmt.OFFICIAL_PROFILES))
                summary = f'refresh_pins.py apply "{root / "pins"}"'
                self.assertNotIn(summary, before[0])
                self.assertIn(summary, mocks["stdout"].getvalue())
                if platform == "win32":
                    self.assertEqual(set(mocks["use_pinned_rust"].call_args.args[1]), set(fmt.OFFICIAL_PROFILES))
                for name in ("clean_commit", "check_source"):
                    self.run_main(refresh="pins", platform=platform, refuse=name)

    def test_a_refreshed_chain_is_assembled_without_building_its_stages_again(self):
        stages = {name: {"pass": True, "seconds": 1, "source": True} for name in qualify.rebuild.STAGES if name not in ("manager", "package")}
        taken = {"stages": stages, "rule_port": {"kept": 1}, "rust_rebuild": {"builds": {"kept": 1}}, "stages_built": {"commit": "a" * 40}}
        for flag in ("--native-test", "--native-release"):
            with self.subTest(flag=flag):
                root, files, mocks = self.run_main(flag, refreshed=taken, prebuilt=False, platform="win32")
                self.assertEqual(mocks["take_over"].call_args.args[1:3], (root / "before", root / "out"))
                chain = json.loads(files["chain-receipt.json"])
                self.assertEqual({name for name, row in chain["stages"].items() if not row.get("source")}, {"manager", "package"})
                self.assertEqual(set(chain["stages"]), set(qualify.rebuild.STAGES))
                self.assertEqual((chain["commit"], chain["stages_built"], chain["rule_port"]),
                                 (COMMIT, taken["stages_built"], taken["rule_port"]))
                self.assertIs(chain["propagate"], False)
                self.assertFalse(any(mocks[name].called for name in (
                    "run_owner", "run_lanes", "run_bluetooth", "build_packs", "_run_components", "replay_rules", "build_dex_porter",
                    "restore_bases")))
                self.assertIs(mocks["_run_manager"].call_args.args[-1], False)  # 커밋한 관리 앱과 대조한다.
                self.assertEqual(mocks["verify"].call_args.kwargs, {"require_pins": True})
                self.assertEqual(mocks["second_builds"].call_args.kwargs["done"], {"builds": {"kept": 1}})
                self.assertEqual([str(call.args[0][5]) for call in mocks["run_cmd"].call_args_list], [str(ROOT / "tools/test_kit.py")])
                self.run_main(flag, refreshed=taken, prebuilt=False, platform="win32", refuse="clean_commit")
        for options in (("--stages", "stubs"), ("--native-test", "--d-native-dir", "x")):
            self.refused(*options, refreshed=taken, prebuilt=False)
        self.refused(refresh="pins", refreshed=taken, prebuilt=False)

    def test_refresh_refuses_a_folder_it_must_not_write(self):
        for place in ("out", "out/pins", "vault", "vault/pins", "dn", "dn/pins", "."):
            with self.subTest(place=place), self.assertRaisesRegex(RuntimeError, "--refresh-pins"):
                self.run_main(refresh=place, write=lambda *a, **k: RECORD)
        with self.assertRaisesRegex(RuntimeError, "--refresh-pins"):
            self.run_main(refresh=str(ROOT / "refresh-pins"))

    def test_only_a_refresh_lets_the_d_native_build_differ_from_the_pins(self):
        for options, refresh, folder in ((("--native-test", "--assemble-only"), None, "d-native"), ((), "pins", "d-native-build")):
            with self.subTest(refresh=refresh):
                root, _, mocks = self.run_main(*options, refresh=refresh, prebuilt=False, platform="win32", write=lambda *a, **k: RECORD)
                command, kit = mocks["run_cmd"].call_args_list[0].args[0], mocks["run_cmd"].call_args_list[1:]
                self.assertEqual([call.args[0][5:] for call in kit], [] if refresh else [
                    [ROOT / "tools/test_kit.py", "make", "--chain", root / "out",
                     "--device-tests", root / "vault" / qualify.DEVICE_TOOL]])
                self.assertEqual("--report-pins" in command, bool(refresh))
                self.assertIn("--verify", command)
                self.assertNotIn("--fast", command)
                self.assertEqual(command[command.index("--output") + 1], root / "out" / folder)
                self.assertEqual(mocks["run_cmd"].call_args_list[0].kwargs["env"]["DANPUNG_NO_WSL"], "1")
                self.assertEqual(mocks["copy"].called, bool(refresh))


if __name__ == "__main__":
    unittest.main()
