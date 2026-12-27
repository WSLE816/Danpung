"""후보 바이트 교체와 독립 실행이 DEX 캐시 경계를 통과하는지, Native가 아닌 ZIP을 거부하는지 검사한다."""
import inspect
import json
from pathlib import Path
import subprocess
import tempfile
from unittest import TestCase, TestResult
from unittest.mock import patch
import zipfile

from tests.core import candidate_artifacts as artifacts
from tests.porting.test_dalvik_verify import _build_synthetic_dex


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

    def test_names_used_by_the_private_device_tests_stay_available(self):
        """비공개 볼트의 기기 시험 도구는 저장소 검색에 나오지 않는다. 지우면 전체 시험의 끝에서야 드러난다."""
        from tests.core import carplay_guest_fixture as guest
        from tools import package_format as fmt
        from tools.vehicle_port import delta_result

        self.assertIs(artifacts.restore_delta, delta_result)
        self.assertEqual(guest.NEEV_PROFILES, {"neev": (fmt.OFFICIAL_PROFILES["neev"], "v039"),
                                               "neev040": (fmt.OFFICIAL_PROFILES["neev040"], "v040")})
        self.assertEqual(inspect.signature(guest.prepare).parameters["version"].kind, inspect.Parameter.KEYWORD_ONLY)

    def test_non_native_zip_is_an_error_in_every_reader(self):
        from tests.core import carplay_guest_fixture as guest, cp_packaged_history as history

        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "candidate.zip"
            for variant in ("fast", "universal", None):
                receipt = {"profile": guest.PROFILE, "build_tier": "official-release", "package_variant": variant}
                with zipfile.ZipFile(archive, "w") as outer:
                    outer.writestr("BUILD_RECEIPT.json", json.dumps(receipt))
                with self.subTest(variant=variant):
                    with self.assertRaisesRegex(AssertionError, "Native"):
                        list(artifacts.native_outputs(archive, {}, "HKMC_DiPO", chain_receipt=Path(directory) / "none"))
                    with self.assertRaisesRegex(AssertionError, "Native"):
                        history.profile_labels(receipt)
                    with self.assertRaisesRegex(ValueError, "Native"):
                        guest.native_output_pins(archive=archive)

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
