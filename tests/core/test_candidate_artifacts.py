"""후보 바이트 교체와 독립 실행이 DEX 캐시 경계를 통과하는지 검사한다."""
from pathlib import Path
import subprocess
import tempfile
from unittest import TestCase, TestResult
from unittest.mock import patch

from tests.core import candidate_artifacts as artifacts
from tests.porting.test_dalvik_verify import _build_synthetic_dex
from tests.porting.test_rust_exec import lpd


class CandidateArtifactsTest(TestCase):
    def test_profile_failures_keep_labels_and_do_not_cancel_other_jvms(self):
        from tests.core.test_cp33_dclimate_rail import run_owner_profiles
        from tools import cp_history_check as check
        from tools.cp_history_workers import LOOPBACK_PREFIX

        calls = []

        def launch(argv, *, cwd, env, **kwargs):
            self.assertEqual(tuple(argv[:len(LOOPBACK_PREFIX)]), LOOPBACK_PREFIX)
            event, = check.expand_event({"argv": argv, "cwd": cwd})
            self.assertEqual(event["argv"][0], "java")
            self.assertEqual(env["TMPDIR"], cwd)
            label = Path(argv[argv.index("-cp") + 1]).name
            calls.append((label, cwd))
            return subprocess.CompletedProcess(argv, int(label != "good"), stdout="", stderr=label)

        class Owner(TestCase):
            def runTest(self):
                run_owner_profiles(self, directory, [({"restored": label}, [label])
                                   for label in ("bad1", "good", "bad2")])

        with tempfile.TemporaryDirectory() as directory, artifacts.artifact_session(profile_jobs=2), \
                patch("tests.core.test_cp33_dclimate_rail.build.jdk", return_value="java"), \
                patch("tests.core.test_cp33_dclimate_rail.subprocess.run", side_effect=launch):
            result = TestResult()
            Owner().run(result)
        self.assertEqual(result.errors, [])
        self.assertEqual([case.params["restored"] for case, _ in result.failures], ["bad1", "bad2"])
        self.assertCountEqual([name for name, _ in calls], ["bad1", "good", "bad2"])
        self.assertEqual(len({cwd for _, cwd in calls}), 3)

    def test_delta_key_checks_both_inputs_and_resets_after_each_session(self):
        stock = b"stock odex"
        delta = lpd(stock, b"restored", compressed=False)
        with patch.object(artifacts, "delta_result", wraps=artifacts.delta_result) as restore:
            with artifacts.artifact_session():
                self.assertEqual(artifacts.restore_delta(stock, delta), b"restored")
                self.assertEqual(artifacts.restore_delta(stock, delta), b"restored")
                self.assertEqual(restore.call_count, 1)
                for before, patch_bytes in ((stock[:-1] + b"!", delta), (stock, delta[:-1] + b"!")):
                    with self.assertRaises(ValueError):
                        artifacts.restore_delta(before, patch_bytes)
                self.assertEqual(restore.call_count, 3)
            with artifacts.artifact_session():
                artifacts.restore_delta(stock, delta)
                self.assertEqual(restore.call_count, 4)

    def test_verified_image_isolated_from_consumers_and_changed_input(self):
        descriptor = "Lp/C;"
        raw = _build_synthetic_dex([{"desc": descriptor, "flags": 1}])
        with artifacts.artifact_session(), patch.object(artifacts, "DexImage", wraps=artifacts.DexImage) as parse:
            owned = bytearray(raw)
            changed = artifacts.verified_image(owned)
            changed.strings.clear()
            changed.classes[descriptor].access_flags = 0
            changed.classes[descriptor].methods.clear()
            owned[-1] ^= 1
            intact = artifacts.verified_image(raw)
            self.assertIn(descriptor, intact.strings)
            self.assertEqual(intact.data, raw)
            self.assertEqual(intact.classes[descriptor].access_flags, 1)
            self.assertEqual(parse.call_count, 1)
            with self.assertRaises(ValueError):
                artifacts.verified_image(owned)
            self.assertEqual(parse.call_count, 2)
