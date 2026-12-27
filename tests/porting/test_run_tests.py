"""나눠 실행한 시험은 잃어버린 시험, 죽은 작업자, 다른 ZIP의 영수증을 통과로 바꾸지 않아야 한다."""
import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT)]
import check
import package_format as fmt
import run_tests
import stock_mirror
from tests.porting.native_package import dex_members

HEAD, SOURCE, BACKEND, INDEX = "a" * 40, "1" * 64, "2" * 64, "d" * 64
CHECKOUT = run_tests.checkout
PRODUCTS = (*fmt.ACTIVE_D_LIBS, "bin/DCore")
GOOD = "import unittest\nclass Good(unittest.TestCase):\n    def test_good(self): pass\n"

# 실제 cp_history_check의 CLI와 verify_receipt()를 그대로 쓰고, 체크아웃에서 계산하는 지문만 합성 값으로 바꾼다.
CHECKER = '''
import sys
from pathlib import Path
sys.path.insert(0, {tools!r})
import cp_history_check as check
here, verify = Path(__file__).parent, check.verify_receipt
check.source_digest = lambda: {source!r}
check.backend_digest = lambda: {backend!r}
check.checkout_commit = lambda: {head!r}
check.ledger_variants = lambda path: ({{"cp01_sample"}}, {index!r})
check.verify_receipt = lambda path, **kw: verify(path, binding_path=here / "binding.tsv", needed={{"cp01_sample"}}, **kw)
code = check.main()
if (here / "rewrite").exists():  # 확인이 끝난 직후 다른 작업이 영수증을 바꾼 경우
    Path(sys.argv[sys.argv.index("--verify-receipt") + 1]).open("a").write(" ")
sys.exit(code)
'''
MIXED = '''
import unittest

class Mixed(unittest.TestCase):
    def test_pass(self): pass
    def test_skip(self): self.skipTest("입력 없음")
    def test_subtests(self):
        for value in range(3):
            with self.subTest(value=value):
                self.assertNotEqual(value, 1, "부분 시험의 근거")
    def test_error(self): raise RuntimeError("오류의 근거")
    @unittest.expectedFailure
    def test_expected(self): self.fail()
    @unittest.expectedFailure
    def test_unexpected(self): pass

class NoFixture(unittest.TestCase):
    @classmethod
    def setUpClass(cls): raise unittest.SkipTest("도구 없음")
    def test_first(self): pass
    def test_second(self): pass

class BrokenFixture(unittest.TestCase):
    @classmethod
    def setUpClass(cls): raise RuntimeError("준비 실패")
    def test_never(self): pass

class BrokenTeardown(unittest.TestCase):
    @classmethod
    def tearDownClass(cls): raise RuntimeError("정리 실패")
    def test_done(self): pass
'''


class RunTestsCase(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.root = self.work / "checkout"
        (self.root / "tests/core").mkdir(parents=True)
        (self.root / "tools").mkdir()
        for package in ("tests", "tests/core"):
            (self.root / package / "__init__.py").touch()
        self.archive, self.chain, self.products = (self.work / name for name in ("candidate.zip", "chain", "products"))
        self.payload = self.candidate(self.archive)
        (self.chain / "package/installed-native-native").mkdir(parents=True)
        (self.products / "bin").mkdir(parents=True)
        for name in PRODUCTS:
            (self.products / name).write_bytes(name.encode())
        self.enterContext(patch.object(run_tests, "checkout", return_value={"commit": HEAD, "clean": True}))
        self.suites, self.timing, self.in_strict = {}, {}, {}
        for name, value in (("SUITES", self.suites), ("TIMING", self.timing), ("IN_STRICT", self.in_strict)):
            self.enterContext(patch.object(run_tests, name, value))

    def module(self, name, text, suite="settings"):
        (self.root / f"tests/core/{name}.py").write_text(textwrap.dedent(text), encoding="utf-8")
        self.suites[suite] = (*self.suites.get(suite, ()), f"tests/core/{name}.py")
        return f"tests.core.{name}"

    def candidate(self, path, script=b"#!/system/bin/sh\n", note=b"path=packages/danpung.zip\n", commit=HEAD, extra=()):
        inner = {"NEMESIS.data": b"[nemesis]\nid=danpung\n", "dp-manager/control.sh": script,
                 "BUILD": (f"{fmt.LABEL} variant=native livepatch=1.17.4 tier=fast-test native_test=1 wave={fmt.WAVE}\n"
                           f"commit={commit} product_commit={commit} test_commit={commit}\n").encode("ascii"),
                 **dex_members(), **{name if name == "bin/DCore" else f"files/lib/00000000/{name}": name.encode() for name in PRODUCTS},
                 **dict(extra)}
        package, payload = fmt.make_zip(inner), fmt.payload_sha256(inner)
        receipt = {"commit": commit, "product_commit": commit, "test_commit": commit, "wave": fmt.WAVE, "version": fmt.VERSION,
                   "build_tier": "fast-test", "package_variant": "native", "test_build": True, "native_test": True,
                   "profile": fmt.OFFICIAL_PROFILES["neev"], "dex_engine": "exec", "native_rule_count": 14, "fast_delta_count": 0,
                   "host_os": "linux", "qemu_arm_verified": True, "backend_sources_sha256": BACKEND,
                   "outer_sources": 0, "package_sha256": fmt.sha256(package), "payload_sha256": payload,
                   "members": {name: fmt.sha256(data) for name, data in sorted(inner.items())}}
        path.write_bytes(fmt.make_zip({"NEMESIS.data": b"[nemesis]\nversion=1.0\ntype=install\n" + note,
                                       "packages/danpung.zip": package, "BUILD_RECEIPT.json": json.dumps(receipt).encode()}))
        return payload

    def assembled(self, archive):
        """이 ZIP을 만든 체인의 영수증을 쓴다."""
        digest = run_tests.sha256(archive)
        (self.chain / "chain-receipt.json").write_text(json.dumps({
            "host_os": "linux", "qemu_arm_verified": True, "native_test": True, "stages": {"package": {
                "mode": "native-test-install-zip", "install_zip_sha256": digest, "install_zips": {"native": {"sha256": digest}},
                "dex_comparison": {"java_matches": len(fmt.OFFICIAL_PROFILES) * len(fmt.PORTER_APPS)}}}}), encoding="utf-8")

    def run_suites(self, *suites, chain=None, **kw):
        kw = {"jobs": 2, "env": dict(os.environ), "archive": self.archive, "chain_out": self.chain,
              "d_native_dir": self.products, **kw}
        self.assembled(chain or kw["archive"])
        receipt = run_tests.run(suites or tuple(self.suites), root=self.root,
                                logs=Path(tempfile.mkdtemp(dir=self.work)) / "logs", **kw)
        with contextlib.redirect_stdout(io.StringIO()):
            run_tests.report(receipt)
        return receipt


class SplitRunTest(RunTestsCase):
    def test_every_id_keeps_the_result_of_a_plain_run(self):
        module = self.module("test_mixed", MIXED)
        plain = subprocess.run([sys.executable, "-B", "-m", "unittest", "-v", "tests/core/test_mixed.py"], cwd=self.root,
                               env=dict(os.environ, PYTHONIOENCODING="utf-8"), capture_output=True, text=True,
                               encoding="utf-8")
        self.assertIn("FAILED (failures=1, errors=3, skipped=2, expected failures=1, unexpected successes=1)", plain.stderr)
        receipt = self.run_suites(jobs=3)
        rows = {name.removeprefix(module + "."): row for name, row in receipt["results"]["settings"].items()}
        self.assertEqual({name: row["result"] for name, row in rows.items()}, {
            "Mixed.test_pass": "ok", "Mixed.test_skip": "skip", "Mixed.test_subtests": "fail", "Mixed.test_error": "error",
            "Mixed.test_expected": "expected-failure", "Mixed.test_unexpected": "unexpected-success",
            "NoFixture.test_first": "skip", "NoFixture.test_second": "skip", "BrokenTeardown.test_done": "ok"})
        self.assertEqual(rows["NoFixture.test_first"]["reason"], "도구 없음")
        self.assertIn("부분 시험의 근거", rows["Mixed.test_subtests"]["reason"])
        self.assertEqual(receipt["status"], "FAIL")
        problems = "\n".join(receipt["problems"])
        for evidence in ("준비 실패", "정리 실패", "실행되지 않은 시험 1건", "BrokenFixture.test_never"):
            self.assertIn(evidence, problems)

    def test_skip_is_incomplete_until_another_suite_passes_the_same_test(self):
        self.module("test_audio", '''
            import os, unittest
            class Audio(unittest.TestCase):
                @unittest.skipUnless(os.environ.get("DANPUNG_TEST_OPUS"), "순정 Opus 필요")
                def test_opus(self): pass
        ''', "core")
        self.suites["codec"] = self.suites["core"]
        env = dict(os.environ, DANPUNG_TEST_OPUS="libopus.so")
        alone = self.run_suites("core", env=env)
        self.assertEqual((alone["status"], list(alone["unresolved_skips"].values())), ("INCOMPLETE", ["순정 Opus 필요"]))
        self.assertEqual(self.run_suites("core", "codec", env=env)["status"], "PASS")

    def test_lost_test_id_is_refused_even_with_exit_code_zero(self):
        self.module("test_quiet", '''
            import os, unittest
            class Quiet(unittest.TestCase):
                def test_1_first(self): pass
                def test_2_leaves_quietly(self): os._exit(0)
                def test_3_never_runs(self): pass
        ''')
        receipt = self.run_suites(jobs=1, times={"settings": {}})
        self.assertEqual(receipt["status"], "FAIL")
        self.assertIn("rc=0", "\n".join(receipt["problems"]))
        self.assertIn("실행되지 않은 시험", "\n".join(receipt["problems"]))

    def test_collection_that_changes_in_the_worker_is_refused(self):
        self.module("test_shrinks", '''
            import unittest
            from pathlib import Path
            marker = Path(__file__).with_suffix(".seen")
            class Shrinks(unittest.TestCase):
                def test_stays(self): pass
                if not marker.exists():
                    def test_disappears(self): pass
            marker.touch()
        ''')
        receipt = self.run_suites(jobs=1)
        self.assertEqual(receipt["status"], "FAIL")
        self.assertIn("test_disappears", "\n".join(receipt["problems"]))

    def test_crashed_worker_is_refused_and_keeps_what_it_ran(self):
        module = self.module("test_crash", '''
            import os, unittest
            class Crash(unittest.TestCase):
                def test_1_first(self): pass
                def test_2_dies(self): os.abort()
        ''')
        with patch.object(run_tests, "shards", return_value=[("settings", [
                f"{module}.Crash.test_1_first", f"{module}.Crash.test_2_dies"])]):
            receipt = self.run_suites()
        self.assertEqual(receipt["status"], "FAIL")
        self.assertIn("작업자가 비정상 종료", "\n".join(receipt["problems"]))
        self.assertEqual(receipt["results"]["settings"][f"{module}.Crash.test_1_first"]["result"], "ok")
        self.assertNotIn(f"{module}.Crash.test_2_dies", receipt["results"]["settings"])

    def test_bad_exit_code_after_every_test_ran_is_refused(self):
        module = self.module("test_exit", '''
            import atexit, os, unittest
            class Exit(unittest.TestCase):
                def test_pass(self): atexit.register(os._exit, 3)
        ''')
        receipt = self.run_suites()
        self.assertEqual(receipt["results"]["settings"][f"{module}.Exit.test_pass"]["result"], "ok")
        self.assertEqual((receipt["status"], len(receipt["problems"])), ("FAIL", 1))
        self.assertIn("rc=3, 끝 표시=True", receipt["problems"][0])

    def test_test_that_ran_twice_is_refused(self):
        test = self.module("test_twice", GOOD) + ".Good.test_good"
        with patch.object(run_tests, "shards", return_value=[("settings", [test])] * 2):
            receipt = self.run_suites()
        self.assertEqual(receipt["status"], "FAIL")
        self.assertIn("두 번 기록", "\n".join(receipt["problems"]))

    def test_part_of_the_suites_is_incomplete(self):
        self.module("test_a", GOOD)
        self.module("test_b", GOOD, "core")
        part = self.run_suites("settings")
        self.assertEqual((part["status"], part["suites_not_run"], part["problems"]), ("INCOMPLETE", ["core"], []))
        full = self.run_suites("core", "settings")
        self.assertEqual((full["status"], full["suites_not_run"]), ("PASS", []))

    def test_unreadable_empty_and_duplicate_modules_stop_the_run(self):
        for name, text, message in (("test_broken", "import no_such_module\n", "no_such_module"),
                                    ("test_empty", "", "빈 모듈"),
                                    ("test_absent", "import unittest\nraise unittest.SkipTest('x')\n", "SkipTest"),
                                    ("test_again", GOOD + "Same = Good\n", "중복")):
            with self.subTest(name=name):
                self.suites.clear()
                self.module(name, text)
                with self.assertRaisesRegex(ValueError, message):
                    self.run_suites()

    def test_timing_tests_run_once_each_after_the_shards(self):
        log = self.work / "order"  # 두 프로세스가 한 파일에 덧붙이면 Windows에서 줄을 잃을 수 있다.
        log.mkdir()
        module = self.module("test_order", f'''
            import os, time, unittest
            def note(name):
                open(os.path.join({str(log)!r}, f"{{time.time_ns()}} {{name}} {{os.getpid()}}"), "x").close()
            class Order(unittest.TestCase):
                def test_a_latency(self):
                    note("latency")
                    self.fail("한계 초과")
                def test_b_marker(self): note("marker")
                def test_c(self): time.sleep(.3); note("shard")
                def test_d(self): time.sleep(.3); note("shard")
        ''')
        self.timing["settings"] = (f"{module}.Order.test_a_latency", f"{module}.Order.test_b_marker")
        receipt = self.run_suites()
        order = [path.name.split()[1:] for path in sorted(log.iterdir())]
        self.assertEqual([name for name, _ in order], ["shard", "shard", "latency", "marker"])
        self.assertNotEqual(order[2][1], order[3][1])
        self.assertEqual([row["result"] for row in receipt["timing"]], ["fail", "ok"])
        self.assertTrue(all({"load_before", "load_after"} <= set(row) for row in receipt["timing"]))
        self.assertEqual(receipt["status"], "FAIL")
        self.timing["settings"] = (f"{module}.Order.test_renamed",)
        with self.assertRaisesRegex(ValueError, "test_renamed"):
            self.run_suites()

    def test_candidate_changed_during_the_run_is_refused(self):
        self.module("test_writes", f'''
            import unittest
            class Writes(unittest.TestCase):
                def test_writes(self): open({str(self.archive)!r}, "ab").write(b"x")
        ''')
        self.assertIn("바뀌었습니다", "\n".join(self.run_suites()["problems"]))

    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux 네임스페이스 필요")
    def test_worker_uses_the_history_isolation_and_a_private_temporary_folder(self):
        from cp_history_workers import LOOPBACK_PREFIX
        self.module("test_space", '''
            import os, tempfile, unittest
            class Space(unittest.TestCase):
                def test_space(self):
                    for kind in ("pid", "net"):
                        self.assertNotEqual(os.readlink("/proc/self/ns/" + kind), os.environ["OUTER_" + kind])
                    self.assertLess(len(tempfile.gettempdir()) - int(os.environ["OUTER_TMP"]), 30)
        ''')
        env = dict(os.environ, OUTER_TMP=str(len(tempfile.gettempdir())),
                   **{"OUTER_" + kind: os.readlink("/proc/self/ns/" + kind) for kind in ("pid", "net")})
        self.assertEqual(self.run_suites(env=env, prefix=LOOPBACK_PREFIX)["status"], "PASS")


class CandidateBindingTest(RunTestsCase):
    """시험을 시작하기 전에 체크아웃, 체인, ARM 제품이 모두 영수증에 적을 ZIP의 것인지 확인한다."""

    def setUp(self):
        super().setUp()
        self.module("test_good", GOOD)

    def refused(self, reason, **kw):
        with patch.object(run_tests, "launch") as launch, self.assertRaisesRegex((ValueError, OSError), reason):
            self.run_suites(**kw)
        launch.assert_not_called()

    def test_receipt_names_the_chain_and_products_that_were_tested(self):
        receipt = self.run_suites()
        self.assertEqual(receipt["status"], "PASS")
        self.assertEqual(receipt["archive_sha256"], run_tests.sha256(self.archive))
        self.assertEqual(receipt["chain_receipt_sha256"], run_tests.sha256(self.chain / "chain-receipt.json"))
        self.assertEqual(receipt["d_native"], {name: fmt.sha256(name.encode()) for name in PRODUCTS})
        self.assertEqual((receipt["commit"], receipt["clean"]), (HEAD, True))

    def test_altered_zip_is_refused(self):
        members = fmt.make_zip({"dp-manager/control.sh": b"altered"})
        with zipfile.ZipFile(self.archive) as source:
            outer = {name: source.read(name) for name in source.namelist()}
        altered = self.work / "altered.zip"
        altered.write_bytes(fmt.make_zip(dict(outer, **{"packages/danpung.zip": members})))
        self.refused("내부 패키지 SHA-256", archive=altered)
        altered.write_bytes(b"not a zip")
        self.refused("읽지 못했습니다", archive=altered)

    def test_chain_of_another_zip_is_refused(self):
        # 설치 내용까지 같은 ZIP이라도 이 체인이 만든 파일이 아니면 거절한다.
        for options in ({"script": b"#!/system/bin/sh\n#\n"}, {"note": b"#\n"}):
            with self.subTest(options=options):
                other = self.work / "other.zip"
                self.candidate(other, **options)
                self.refused("후보 ZIP.*SHA-256", archive=other, chain=self.archive)

    def test_chain_without_a_record_of_the_zip_is_refused(self):
        no_folder = {"stages": {"package": {"install_zip_sha256": run_tests.sha256(self.archive)}}}
        legacy = self.chain / "package/installed-native"
        for document, reason in ((no_folder, "체인 영수증[이의]"), ({"stages": {"package": {}}}, "체인 영수증[이의]"),
                                 ({}, "체인 영수증[이의]"), ([], "읽지 못했습니다"), (None, "chain-receipt.json")):
            def write(archive):
                receipt = self.chain / "chain-receipt.json"
                receipt.unlink(missing_ok=True) if document is None else receipt.write_text(json.dumps(document))

            with self.subTest(document=document), patch.object(self, "assembled", write):
                self.refused(reason)
            legacy.mkdir(exist_ok=True)

    def test_other_arm_products_are_refused(self):
        for name in PRODUCTS:
            with self.subTest(name=name):
                (self.products / name).write_bytes(b"other build")
                self.refused("ARM 제품이")
                (self.products / name).unlink()
                self.refused(Path(name).name)
                (self.products / name).write_bytes(name.encode())
        twice = self.work / "twice.zip"
        self.candidate(twice, extra={"files/lib/11111111/libDAA.so": b"libDAA.so"})
        self.refused("ARM 제품이", archive=twice)

    def test_inputs_changed_during_the_run_are_refused(self):
        for index, path in enumerate((self.chain / "chain-receipt.json", self.products / "libDAA.so")):
            with self.subTest(path=path.name):
                self.suites.clear()
                self.module(f"test_change_{index}", f'''
                    import unittest
                    class Change(unittest.TestCase):
                        def test_change(self): open({str(path)!r}, "ab").write(b" ")
                ''')
                receipt = self.run_suites()
                self.assertEqual(receipt["status"], "FAIL")
                self.assertIn("바뀌었습니다", "\n".join(receipt["problems"]))

    def test_tests_read_the_bound_inputs_whatever_the_caller_exported(self):
        self.suites.clear()
        names = ("CP_TEST_ARCHIVE", "CP_CHAIN_RECEIPT", "HISTORY_CHAIN_OUT", "CHAIN_OUT", "DALVIK_CHAIN_DIR", "D_NATIVE_DIR",
                 "DCORE_BIN")
        seen = self.work / "seen.json"
        self.module("test_env", f'''
            import json, os, unittest
            class Env(unittest.TestCase):
                def test_env(self):
                    json.dump([os.environ["DANPUNG_" + name] for name in {names!r}], open({str(seen)!r}, "w"))
        ''')
        stale = {"DANPUNG_" + name: "stale" for name in names}
        self.assertEqual(self.run_suites(env=dict(os.environ, **stale))["status"], "PASS")
        self.assertEqual([Path(value) for value in json.loads(seen.read_bytes())],
                         [self.archive, self.chain / "chain-receipt.json", *[self.chain] * 3, self.products,
                          self.products / "bin/DCore"])

    def test_checkout_must_be_the_clean_commit_of_the_zip(self):
        def git(*args):
            return subprocess.run(["git", "-C", str(self.root), "-c", "user.name=t", "-c", "user.email=t@example.invalid",
                                   "-c", "commit.gpgSign=false", *args], check=True, capture_output=True, text=True).stdout

        with patch.object(run_tests, "checkout", CHECKOUT):
            self.refused("Git 체크아웃이 아닙니다")
            git("init", "-q")
            git("add", "-A")
            git("commit", "-q", "-m", "fixture")
            self.refused("커밋과 실행 체크아웃이 다름")
            self.candidate(self.archive, commit=git("rev-parse", "HEAD").strip())
            self.assertEqual(self.run_suites()["status"], "PASS")
            (self.root / "new.txt").touch()
            self.refused("커밋하지 않은 변경")

    def test_command_needs_every_input_and_reports_the_status(self):
        jar = self.work / "android.jar"
        jar.touch()
        given = {"--archive": self.archive, "--chain-out": self.chain, "--d-native-dir": self.products,
                 "--private-dir": self.work, "--receipt": self.work / "out.json"}
        clean = {key: value for key, value in os.environ.items() if not key.startswith("DANPUNG_")}

        def main(options, **env):
            argv = ["settings", *(str(part) for pair in options.items() for part in pair)]
            with patch.object(sys, "platform", "linux"), patch.dict(os.environ, dict(clean, **env), clear=True), \
                    contextlib.redirect_stderr(io.StringIO()) as errors:
                try:
                    return run_tests.main(argv), errors.getvalue()
                except SystemExit as stop:
                    return stop.code, errors.getvalue()

        self.suites["settings"] = ("tests/core/test_good.py",)
        with patch.object(run_tests, "run") as run:
            for option in ("--archive", "--chain-out", "--d-native-dir", "--private-dir"):
                with self.subTest(option=option):
                    code, message = main({key: value for key, value in given.items() if key != option},
                                         DANPUNG_ANDROID_JAR=str(jar))
                    self.assertEqual(code, 2)
                    self.assertIn(option, message.splitlines()[-1])
            self.assertIn("DANPUNG_ANDROID_JAR", main(given)[1])
            run.assert_not_called()
            for status, code in (("PASS", 0), ("FAIL", 1), ("INCOMPLETE", 3)):
                run.return_value = {"status": status}
                with patch.object(run_tests, "report"):
                    self.assertEqual(main(given, DANPUNG_ANDROID_JAR=str(jar)), (code, ""))
                self.assertEqual(json.loads((self.work / "out.json").read_bytes()), {"status": status, "stock_mirror": None})
                (self.work / "out.json").unlink()


class StrictReceiptTest(RunTestsCase):
    def setUp(self):
        super().setUp()
        text = "import unittest\nclass C(unittest.TestCase):\n    def test_one(self): pass\n    def test_two(self): pass\n"
        self.module("test_own", text)
        module = self.module("test_shared", text)
        self.in_strict["settings"] = (module,)
        self.shared = [f"{module}.C.test_one", f"{module}.C.test_two"]
        (self.root / "tools/cp_history_check.py").write_text(CHECKER.format(
            tools=str(ROOT / "tools"), source=SOURCE, backend=BACKEND, head=HEAD, index=INDEX), encoding="utf-8")
        binding = self.root / "tools/binding.tsv"
        binding.write_text("variant\tshipped_artifact\tharness_driver\tbinding_role\tarchive_sha_check\n"
                           "cp01_sample\tpkg:dp-manager/control.sh\thost-python\tSHIPPED_ARTIFACT\trequired\n",
                           encoding="utf-8", newline="\n")
        self.ledger = self.work / "ledger.md"
        self.ledger.write_text("합성 원장\n", encoding="utf-8")
        passed = ["history.C.test_cp01_sample", *self.shared]
        self.document = {
            "schema": 2, "status": "PASS", "wave": fmt.WAVE, "commit": HEAD, "product_commit": HEAD, "test_commit": HEAD,
            "strict_all_engines": True, "require_all_stock": True, "verification_scope": "strict-all-engines",
            "source_sha256": SOURCE, "backend_sources_sha256": BACKEND, "archive_sha256": run_tests.sha256(self.archive),
            "payload_sha256": self.payload, "build_tier": "fast-test", "package_variant": "native", "private_ledger": True,
            "ledger_sha256": run_tests.sha256(self.ledger), "incident_index_sha256": INDEX,
            "binding_sha256": run_tests.sha256(binding), "required_variants": ["cp01_sample"], "discovered": passed,
            "passed": passed, **{key: [] for key in (
                "binding_violations", "binding_artifact_problems", "archive_required_unbound", "driver_problems",
                "trace_errors", "missing", "skipped", "failed", "expected_failures")}}
        self.receipt = self.work / "strict.json"
        self.save()

    def save(self, **changes):
        self.receipt.write_text(json.dumps(dict(self.document, **changes)), encoding="utf-8")

    def settings(self, **kw):
        receipt = self.run_suites(**{"strict": self.receipt, "ledger": self.ledger, **kw})
        self.assertEqual(receipt["status"], "PASS", receipt["problems"])
        return receipt

    def assert_all_ran(self, receipt, reason):
        self.assertEqual(receipt["strict_receipt"]["status"], "refused")
        self.assertRegex(receipt["strict_receipt"]["reason"], reason)
        self.assertEqual(receipt["suites"]["settings"]["ran"], 4)
        self.assertEqual(receipt["in_strict_receipt"], {})

    def test_verified_receipt_covers_exactly_the_listed_ids(self):
        receipt = self.settings()
        self.assertEqual(receipt["strict_receipt"]["status"], "verified")
        self.assertEqual(receipt["in_strict_receipt"], {"settings": self.shared})
        self.assertEqual(set(receipt["results"]["settings"]), {"tests.core.test_own.C.test_one", "tests.core.test_own.C.test_two"})
        self.assertEqual({key: receipt["suites"]["settings"][key] for key in ("collected", "ran", "in_strict_receipt")},
                         {"collected": 4, "ran": 2, "in_strict_receipt": 2})
        self.assertEqual(self.settings(strict=None)["suites"]["settings"]["ran"], 4)

    def test_tampered_receipt_is_refused(self):
        for change, reason in (({"status": "FAIL"}, "PASS가 아닙니다"), ({"source_sha256": "3" * 64}, "source_sha256"),
                               ({"payload_sha256": "3" * 64}, "payload_sha256"), ({"skipped": self.shared[:1]}, "skipped="),
                               ({"strict_all_engines": False}, "비엄격"), ({"ledger_sha256": "3" * 64}, "ledger_sha256"),
                               ({"passed": self.document["passed"][:-1]}, "통과 집합")):
            with self.subTest(change=list(change)):
                self.save(**change)
                self.assert_all_ran(self.settings(), reason)

    def test_receipt_for_another_zip_is_refused(self):
        other = self.work / "other.zip"
        # 내용이 다른 ZIP과, 설치 내용은 같지만 이 영수증을 만든 ZIP은 아닌 파일을 모두 거절한다.
        for options, reason in (({"script": b"#!/system/bin/sh\n#\n"}, "payload_sha256"), ({"note": b"#\n"}, "다른 ZIP")):
            with self.subTest(reason=reason):
                self.candidate(other, **options)
                self.assert_all_ran(self.settings(archive=other), reason)

    def test_unlisted_id_or_missing_ledger_runs_everything(self):
        self.save(passed=self.document["passed"][:-1], discovered=self.document["discovered"][:-1])
        self.assert_all_ran(self.settings(), "test_two")
        self.save()
        self.assert_all_ran(self.settings(ledger=None), "원장")

    def test_receipt_rewritten_while_it_was_checked_is_refused(self):
        (self.root / "tools/rewrite").touch()
        self.assert_all_ran(self.settings(), "확인하는 동안 바뀌었습니다")

    def test_host_check_verifies_the_receipt_instead_of_a_second_run(self):
        env = {"DANPUNG_CP_TEST_ARCHIVE": str(self.archive), "DANPUNG_CP_HISTORY_LEDGER": str(self.ledger)}
        other = self.work / "other.zip"
        self.candidate(other, note=b"#\n")
        out = io.StringIO()
        with patch.object(check, "ROOT", self.root), contextlib.redirect_stdout(out):
            check.reuse_history(self.receipt, env)
            self.assertIn("시험 3건", out.getvalue())
            with self.assertRaisesRegex(SystemExit, "다른 ZIP"):
                check.reuse_history(self.receipt, dict(env, DANPUNG_CP_TEST_ARCHIVE=str(other)))
            self.save(status="INCOMPLETE")
            with self.assertRaisesRegex(SystemExit, "PASS"):
                check.reuse_history(self.receipt, env)


class HostCheckCommandTest(unittest.TestCase):
    def command(self, env, receipt=None):
        with patch.object(check.subprocess, "run") as call:
            check.run_history(env, receipt)
        self.assertTrue(call.call_args.kwargs["check"])
        return [str(part) for part in call.call_args.args[0][4:]]

    def test_run_without_the_option_is_unchanged(self):
        archive = {"DANPUNG_CP_TEST_ARCHIVE": "a.zip"}
        receipt = Path("out.json")
        self.assertEqual(self.command({}), [])
        self.assertEqual(self.command({"DANPUNG_CP_HISTORY_LEDGER": "l.md"}), [])
        self.assertEqual(self.command(archive), ["--archive", "a.zip"])
        self.assertEqual(self.command(dict(archive, DANPUNG_CP_HISTORY_LEDGER="l.md"), receipt),
                         ["--archive", "a.zip", "--strict-all-engines", "--ledger", "l.md", "--receipt", str(receipt.resolve())])

    def test_reuse_needs_the_archive_and_ledger_and_excludes_a_new_receipt(self):
        env = {key: value for key, value in os.environ.items()
               if key not in ("DANPUNG_CP_TEST_ARCHIVE", "DANPUNG_CP_HISTORY_LEDGER")}
        both = dict(env, DANPUNG_CP_TEST_ARCHIVE="a.zip", DANPUNG_CP_HISTORY_LEDGER="l.md")
        for options, variables in (([], env), ([], dict(both, DANPUNG_CP_HISTORY_LEDGER="")),
                                   (["--cp-history-receipt", "new.json"], both)):
            done = subprocess.run([sys.executable, "-I", "-B", str(ROOT / "tools/check.py"), "--verified-cp-receipt", "r.json",
                                   *options], env=variables, capture_output=True, timeout=60)
            self.assertEqual(done.returncode, 2)


class SuiteTableTest(unittest.TestCase):
    def test_table_names_existing_files_and_settings_tests(self):
        for files in run_tests.SUITES.values():
            for name in files:
                self.assertTrue((ROOT / name).is_file(), name)
        for table in (run_tests.IN_STRICT, {suite: [name.rsplit(".", 2)[0] for name in names]
                                            for suite, names in run_tests.TIMING.items()}):
            for suite, modules in table.items():
                self.assertLessEqual(set(modules), {name[:-3].replace("/", ".") for name in run_tests.SUITES[suite]})

    def test_shards_keep_every_test_once_and_start_with_the_slowest(self):
        work = {"a": [f"t{index}" for index in range(40)], "b": ["only"], "c": []}
        parts = run_tests.shards(work, {"a": {"t7": 50.0}}, 4)
        self.assertEqual(parts[0], ("a", ["t7"]))
        for suite, tests in work.items():
            self.assertEqual(sorted(test for name, group in parts if name == suite for test in group), sorted(tests))
        # 같은 파일을 쓰는 모듈의 시험은 동시에 돌면 안 된다.
        shared = [f"{run_tests.TOGETHER[0]}.C.test_{index}" for index in range(9)]
        parts = run_tests.shards({"a": [*work["a"], *shared]}, {}, 4)
        self.assertEqual(len([group for _, group in parts if set(group) & set(shared)]), 1)


@unittest.skipIf(os.name == "nt", "링크를 만들 수 있는 Linux 디스크 필요")
class StockMirrorTest(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.vault, self.mirror = self.work / "vault", self.work / "cache/mirror"
        (self.vault / "stock/kia/app").mkdir(parents=True)
        (self.vault / "runtime-fixtures").mkdir()
        (self.vault / "runtime-fixtures/linker").write_bytes(b"linker")
        (self.vault / "withheld").mkdir()
        (self.vault / "stock/kia/app/a.odex").write_bytes(b"stock a")
        (self.vault / "stock/kia/build.prop").write_bytes(b"stock b")

    def test_copy_is_checked_before_every_use(self):
        before = {path: (path.stat().st_mtime_ns, path.is_file() and path.read_bytes()) for path in self.vault.rglob("*")}
        first = stock_mirror.prepare(self.vault, self.mirror)
        self.assertEqual((first["files"], first["bytes"]), (3, 20))
        self.assertEqual(stock_mirror.prepare(self.vault, self.mirror), first)
        with patch.object(stock_mirror, "listing", side_effect=stock_mirror.listing) as listed:
            self.assertEqual(stock_mirror.prepare(self.vault, self.mirror, first["list_sha256"]), first)
            self.assertEqual([call.args for call in listed.call_args_list], [(self.mirror,)])
            stock_mirror.prepare(self.vault, self.mirror, "0" * 64)
            self.assertIn((self.vault,), [call.args for call in listed.call_args_list])
        self.assertEqual((self.mirror / "stock/kia/app/a.odex").read_bytes(), b"stock a")
        self.assertEqual((self.mirror / "runtime-fixtures/linker").read_bytes(), b"linker")
        self.assertEqual((self.mirror / "withheld").resolve(), self.vault / "withheld")
        after = {path: (path.stat().st_mtime_ns, path.is_file() and path.read_bytes()) for path in self.vault.rglob("*")}
        self.assertEqual(after, before)
        self.assertEqual(sorted(path.name for path in self.mirror.parent.iterdir()), ["mirror"])

    def test_changed_copy_or_source_is_refused(self):
        def same_size(root):
            (root / "stock/kia/app/a.odex").write_bytes(b"stock A")

        def linked(root):
            (root / "stock").rename(root.with_name(root.name + "-moved"))
            (root / "stock").symlink_to(root.with_name(root.name + "-moved"))

        cases = {"지문이 다릅니다": lambda: same_size(self.mirror),
                 "파일 목록": lambda: (self.mirror / "stock/kia/extra").write_bytes(b""),
                 "원본이": lambda: (self.vault / "stock/kia/new").write_bytes(b""),
                 "일반 파일이 아닌": lambda: (self.mirror / "stock/kia/link").symlink_to(self.vault / "stock/kia/build.prop"),
                 "목록이 없습니다": lambda: (self.mirror / stock_mirror.LIST).unlink(),
                 "목록 형식": lambda: (self.mirror / stock_mirror.LIST).write_text("{}"),
                 "지문이 다릅니다: runtime-fixtures/linker": lambda: (self.mirror / "runtime-fixtures/linker").write_bytes(b"LINKER"),
                 "다른 항목": lambda: (self.mirror / "dist").mkdir(),
                 "stock이 링크": lambda: linked(self.mirror)}
        for message, change in cases.items():
            with self.subTest(message=message):
                self.mirror = self.work / f"mirror-{len(list(self.work.iterdir()))}"
                stock_mirror.prepare(self.vault, self.mirror)
                change()
                with self.assertRaisesRegex(ValueError, message):
                    stock_mirror.prepare(self.vault, self.mirror)
        with self.assertRaisesRegex(ValueError, "보관소 밖"):
            stock_mirror.prepare(self.vault, self.vault / "stock/copy")


if __name__ == "__main__":
    unittest.main()
