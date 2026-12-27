"""병렬 검증기도 직렬 unittest의 상태와 결속 증거를 모두 전달해야 한다."""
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
sys.path.insert(0, str(ROOT / "tools"))
import cp_history_check as check
import cp_history_workers as workers
from tests.core import test_cp_connection_history as history


class HistoryWorkersTest(unittest.TestCase):
    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux CP worker namespaces")
    def test_worker_procfs_cannot_see_another_workers_app_fixture(self):
        # A shared /proc lets the F04 DiPO fixture look like a live writer to CP36/F10.
        # Check the PID namespace and the procfs mount independently.
        script = (
            "import os; print(os.readlink('/proc/self/ns/pid'),"
            "os.readlink('/proc/self'), os.getpid())"
        )
        parent = os.readlink("/proc/self/ns/pid")
        seen = set()
        for _ in range(2):
            out = subprocess.check_output(
                [*workers.LOOPBACK_PREFIX, sys.executable, "-I", "-B", "-c", script],
                text=True, timeout=15)
            namespace, proc_pid, pid = out.split()
            self.assertNotEqual(namespace, parent)
            self.assertEqual(proc_pid, pid)
            seen.add(namespace)
        self.assertEqual(len(seen), 2)

    def test_class_fixture_subtests_and_nonpassing_outcomes_survive_worker(self):
        class Mixed(unittest.TestCase):
            @classmethod
            def setUpClass(cls):
                subprocess.run([sys.executable, "-I", "-B", "-c", "pass"], check=True)
                response = directory / "fixture.rsp"
                response.write_text(f"-c {next(iter(check.EXCLUDED_TOP))}/synthetic.c", encoding="utf-8")
                # The response file belongs to this worker. Its evidence must be
                # resolved before the parent removes the temporary directory.
                sys.audit("subprocess.Popen", "cc", ["cc", "@" + str(response)], str(ROOT), None)

            def test_pass(self):
                pass

            def test_skip(self):
                self.skipTest("missing fixture")

            def test_subtest(self):
                with self.subTest(value=1):
                    self.fail("subtest evidence")

            @unittest.expectedFailure
            def test_expected(self):
                self.fail("expected")

            @unittest.expectedFailure
            def test_unexpected(self):
                pass

        class Broken(unittest.TestCase):
            @classmethod
            def setUpClass(cls):
                raise RuntimeError("class setup evidence")

            def test_unreachable(self):
                self.fail("fixture should have stopped this method")

        def load():
            loader = unittest.TestLoader()
            return unittest.TestSuite(loader.loadTestsFromTestCase(cls) for cls in (Mixed, Broken))

        requested = list(check.names(load()))
        with tempfile.TemporaryDirectory() as name:
            directory = Path(name)
            request = {"tests": requested, "binding": {}}
            (directory / "tests.json").write_text(json.dumps(request), encoding="utf-8")
            with patch.object(unittest.defaultTestLoader, "loadTestsFromModule", return_value=load()), \
                    contextlib.redirect_stderr(io.StringIO()):
                workers.worker(directory)
            report = json.loads((directory / "result.json").read_bytes())
        summary = report["summary"]
        self.assertEqual(summary["passed"], [Mixed("test_pass").id()])
        self.assertEqual(summary["skipped"], [Mixed("test_skip").id()])
        self.assertEqual(summary["skip_reasons"], {Mixed("test_skip").id(): "missing fixture"})
        self.assertEqual(summary["expected_failures"], [Mixed("test_expected").id()])
        self.assertIn(Mixed("test_unexpected").id(), summary["failed"])
        self.assertEqual(len(summary["failed"]), 3)
        self.assertEqual(len(summary["failure_reasons"]), 2)
        self.assertTrue(any("subtest evidence" in why for why in summary["failure_reasons"].values()))
        self.assertTrue(any("class setup evidence" in why for why in summary["failure_reasons"].values()))
        self.assertEqual(set(summary["test_wall_seconds"]), set(requested) - {Broken("test_unreachable").id()})
        self.assertFalse(report["errors"])
        self.assertGreaterEqual(report["kinds"]["c"], 1)
        self.assertTrue(any(issue["kind"] == "legacy" and issue["test"].endswith(".Mixed.<setUpClass>")
                            for issue in report["violations"]))

    def test_missing_or_duplicate_worker_input_is_rejected_before_execution(self):
        with tempfile.TemporaryDirectory() as name:
            directory = Path(name)
            real_suite = unittest.defaultTestLoader.loadTestsFromModule(history)
            discovered = list(check.names(real_suite))
            for ids in ([discovered[0], discovered[0]], ["missing.test_id"]):
                with self.subTest(ids=ids):
                    request = {"tests": ids, "binding": {}}
                    (directory / "tests.json").write_text(json.dumps(request), encoding="utf-8")
                    with patch.object(unittest.defaultTestLoader, "loadTestsFromModule", return_value=real_suite):
                        with self.assertRaisesRegex(ValueError, "collection"):
                            workers.worker(directory)

    def test_long_modules_are_split_without_losing_or_repeating_a_test(self):
        discovered = list(check.names(unittest.defaultTestLoader.loadTestsFromModule(history)))
        rows = workers.split(discovered)
        self.assertCountEqual([name for _, _, ids in rows for name in ids], discovered)
        self.assertEqual([row[0] for row in rows], sorted((row[0] for row in rows), reverse=True))
        order = {name: i for i, name in enumerate(discovered)}
        for seconds, module, ids in rows:
            with self.subTest(module=module):
                self.assertEqual(ids, sorted(ids, key=order.get))  # 작업자가 모은 순서와 같아야 받는다
                self.assertEqual({name.rsplit(".", 2)[0] for name in ids}, {module})
                self.assertTrue(len(ids) == 1 or seconds <= 2 * workers.SHARE)
        with patch.object(workers, "SLOW", {}):  # 표가 낡아도 시험은 그대로다
            self.assertCountEqual([name for _, _, ids in workers.split(discovered) for name in ids], discovered)

    def test_merge_preserves_input_order_global_counts_and_worker_failures(self):
        modules = [history.__name__, "tests.core.test_cp_queue_history"]
        ids = [module + ".Case.test_ok" for module in modules]
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}

        def child(command, env):
            directory = Path(command[-1])
            self.assertEqual(env["TMPDIR"], str(directory))
            request = json.loads((directory / "tests.json").read_bytes())
            self.assertEqual(request["binding"], binding)
            test_id, = request["tests"]
            summary = {"passed": [test_id], "test_wall_seconds": {test_id: 0.1}, "skipped": [],
                       "failed": [], "expected_failures": [], "skip_reasons": {}, "failure_reasons": {}}
            report = {"summary": summary, "kinds": {"c": 1},
                      "violations": [{"test": test_id}], "errors": [test_id]}
            (directory / "result.json").write_text(json.dumps(report), encoding="utf-8")
            return subprocess.CompletedProcess(command, 0)

        with patch.object(workers.subprocess, "run", side_effect=child):
            summary, violations, kinds, errors = workers.run_parallel(ids, 2, binding)
        self.assertEqual(summary["passed"], ids)
        self.assertEqual(set(summary["test_wall_seconds"]), set(ids))
        self.assertEqual(kinds, {"c": 2})
        self.assertCountEqual(errors, ids)
        self.assertCountEqual([item["test"] for item in violations], ids)
        with patch.object(workers.subprocess, "run", return_value=subprocess.CompletedProcess([], 7)):
            with self.assertRaisesRegex(ValueError, "rc=7"):
                workers.run_parallel(ids, 2, binding)
