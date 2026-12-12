"""무선 연결의 누적 호스트 회귀. 차종별 복원·실차 시험은 별도로 판정한다."""
from fnmatch import fnmatch
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import check as host
from cp_history_check import BINDING, CONTRACT, check_test_definitions, inspect_results, load_binding, names, required


def android_jar():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    candidates = [os.environ.get("DANPUNG_ANDROID_JAR"),
                  Path(sdk) / "platforms/android-18/android.jar" if sdk else None,
                  Path.home() / ".cache/danpung/android/android.jar"]
    return next((Path(p).resolve() for p in candidates if p and Path(p).is_file()), None)


# 누적 검사기는 이 모듈들과 현재 파일의 보존본 참조를 검사하고 변형별 출고 결속을 확인한다.
HISTORY_MODULES = (
    "cp_history_selfcheck", "cp_owner_history", "cp_packaged_history", "test_cp_package_session_history",
    "test_cp_attach_history", "test_cp_bt_listener_history", "test_cp_display_history",
    "test_cp_lifecycle_history", "test_route_silence", "test_cp_queue_history", "test_dipo_owner",
    "test_cp_bootstrap_guard", "test_screen_grace", "test_screen_deadlines",
    "test_carplay_link_snapshot", "test_carplay_session_observability",
    "test_cp33_dclimate_rail", "test_cp_carplay_modes", "test_f10_logd_start_dropout_cgroup",
    "test_f11_prop_name_31char_writes", "test_f12_dlogd_ctl_lifecycle",
    "test_cp36_bridge_files_and_dclimate_sysinfo",
)


class ConnectionHistory(unittest.TestCase):
    def test_cp10_cp11_f07_provider(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "classes"
            host.compile_java([*host.domain_sources(), ROOT / "tests/wifi/ProviderCoreTest.java"], out)
            host.run_test([out], "kr.danpung.grt.ProviderCoreTest", directory=tmp)

    def test_cp15_cp17_cp18_switch(self):
        sdk = android_jar()
        if not sdk:
            self.skipTest("INCOMPLETE 무선 전환 시험에 Android API 18 JAR 필요")
        with tempfile.TemporaryDirectory() as tmp:
            host.wifi_android_tests(Path(tmp), sdk)

    def test_cp16_connection_replay(self):
        sdk = android_jar()
        if not sdk:
            self.skipTest("INCOMPLETE 전환 어댑터 시험에 Android API 18 JAR 필요")
        subprocess.run([sys.executable, "-B", ROOT / "docs/technical/examples/connection_replay.py",
                        "--android-jar", sdk], check=True, timeout=120)


class ScreenHistory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc = os.environ.get("CC") or shutil.which("cc")
        if not cc or not sys.platform.startswith("linux"):
            raise unittest.SkipTest("INCOMPLETE 화면 리더·링크 세대 결합 시험에 Linux 및 C 컴파일러 필요")
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.binary = Path(temp.name) / "history"
        compile_host(Path(__file__).with_name("cp_history_trace.c"), cls.binary, screen=True)

    def replay(self, name):
        with tempfile.TemporaryDirectory() as work:
            return subprocess.check_output([self.binary, name], cwd=work, text=True, timeout=15).strip()

    def test_cp23_first_full_end_and_next_frame(self):
        self.replay("final-one")

    def test_cp23_second_full_end_and_next_frame(self):
        self.replay("final-two")

    def test_cp24_manual_same_session(self):
        self.assertEqual(self.replay("manual"), "complete_frames=2 full_ends=0 manual_reentries=1")

    def test_cp25_two_stalls_with_frames_after_manual_resume(self):
        self.assertEqual(self.replay("two-stalls"), "complete_frames=4 full_ends=1 manual_reentries=2")

    def test_cp31_live_control_with_stopped_video(self):
        self.replay("control-live")

    def test_cp32_repeated_native_sessions_and_file_descriptors(self):
        self.replay("churn")


def load_tests(loader, standard_tests, pattern):
    """기존 스위트에서 검증하는 실제 Java·C·셸 경로를 그대로 실행한다."""
    check_test_definitions(Path(__file__).read_text(encoding="utf-8"))
    # Validate the entire ledger even when discovery will load matching siblings itself.
    present = list(names(standard_tests))
    for name in HISTORY_MODULES:
        filename = name + ".py"
        check_test_definitions(Path(__file__).with_name(filename).read_text(encoding="utf-8"))
        suite = loader.loadTestsFromName("tests.core." + name)
        if not suite.countTestCases():
            raise RuntimeError("필수 접속 시험 누락 " + name)
        present.extend(names(suite))
        if pattern is None or not fnmatch(filename, pattern):
            standard_tests.addTests(suite)
    expected = required(CONTRACT.read_text(encoding="utf-8"))
    load_binding(BINDING, expected)  # every required variant is bound to shipped artifacts (C-25)
    missing = inspect_results(expected, present, present)
    class Pending(unittest.TestCase):
        pass
    def incomplete(self):
        self.skipTest("INCOMPLETE 사건의 독립 종단 시험 미구현")
    for name in missing:
        setattr(Pending, "test_" + name, incomplete)
    standard_tests.addTests(loader.loadTestsFromTestCase(Pending))
    return standard_tests
