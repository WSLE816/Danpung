"""Execute complete unittest modules with independent Linux loopback and process tables."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import json
import math
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


# Keep the exact argv prefix visible to the compiler/JVM audit. DCore enumerates
# /proc even in a fixture: F04's mock DiPO must not become a CP36/F10 writer.
# bwrap provides a reaper for orphaned test services and a matching procfs.
LOOPBACK_PREFIX = ("unshare", "--keep-caps", "--user", "--map-current-user", "--net",
                   "sh", "-ec", 'ip link set lo up && exec setpriv --bounding-set=-all '
                   '--inh-caps=-all --ambient-caps=-all "$@"', "cp-history-worker",
                   "bwrap", "--unshare-user", "--unshare-pid", "--die-with-parent",
                   "--bind", "/", "/", "--dev-bind", "/dev", "/dev", "--proc", "/proc", "--")


# 이전 엄격 회귀에서 8초 이상 걸린 시험의 초. 나누는 데만 쓴다. 빠지거나 오래된 값은 순서만 바꾸고 시험을 빼지 않는다.
SLOW = {
    "test_cp_queue_history.CpQueueHistory.test_f02_delayed_control_queue_and_independent_video_stall": 91,
    "test_cp33_dclimate_rail.ClimateRailHistory.test_cp33_dclimate_rail_integrity": 78,
    "test_cp36_bridge_files_and_dclimate_sysinfo.Cp36ClimateDemotion.test_cp36_late_daemon_and_lost_session_stay_dcore": 47,
    "test_cp36_bridge_files_and_dclimate_sysinfo.Cp36ClimateDemotion.test_cp36_unreachable_daemon_demotes_to_legacy_java": 37,
    "test_cp_queue_history.CpQueueHistory.test_cp27_combined_audio_route_and_video_stall": 31,
    "cp_packaged_history.PackagedHistory.test_cp28_packaged_four_models_cold_and_upgrade": 30,
    "test_cp_bootstrap_guard.CpBootstrapGuardTests.test_manager_retry_waits_for_the_theme_worker": 27,
    "test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_dcore_fallback_and_killswitches": 25,
    "test_cp_package_session_history.PackageSessions.test_cp28_package_first_session_ap_and_collection_modes": 24,
    "test_cp_carplay_modes.CarPlayModes.test_cp35_dcarplay_trampoline_fallback": 21,
    "test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_detached_drain_windows_never_clobber_restarted_supervisor": 19,
    "test_cp_connection_history.ConnectionHistory.test_cp15_cp17_cp18_switch": 13,
    "test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_p1a_p1b_quiet_rollback_and_delayed_backlog_rejection": 11,
    "test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_p1_same_segment_off_on_zero_post_rows_no_rewind": 11,
    "test_cp_lifecycle_history.CpLifecycleHistory.test_cp15_live_aa_empty_slot_wireless_cp_switch": 11,
    "test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_sigterm_200ms_sigkill_drain_and_restart_safety": 10,
    "test_cp_queue_history.AppearanceQueueHistory.test_f08_http_status_and_unrelated_callback": 10,
    "test_f11_prop_name_31char_writes.PropNameWritesTest.test_interrupted_defaults_on_both_sides_of_rename": 9,
    "test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_reattach_sigusr1_wakeup_and_nonblocking_pipeline_wait": 9,
    "test_cp36_bridge_files_and_dclimate_sysinfo.Cp36BridgeFiles.test_cp36_dlanes_bridge_creates_files_dir_for_four_apps": 9,
    "test_f12_dlogd_ctl_lifecycle.ProcessLifecycle.test_f12_shell_source_open_rollback": 8,
    "test_f12_dlogd_ctl_lifecycle.ProcessLifecycle.test_f12_shell_slow_start": 8,
    "test_f12_dlogd_ctl_lifecycle.ProcessLifecycle.test_f12_native_slow_start": 8,
    "test_f12_dlogd_ctl_lifecycle.ProcessLifecycle.test_f12_native_low_space_rollback": 8,
    "test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_watchdogs_logd_exit_and_setprop_guard": 8,
}
SHARE = 45  # 작업자 하나에 맡길 초. 이보다 긴 모듈은 시험 단위로 나누고 준비 코드는 작업자마다 다시 실행한다.


def split(discovered):
    """모듈별로 시험을 묶고 긴 모듈은 나눈다. [(예상 초, 이름, 시험 목록)]을 긴 순서로 돌려주며 모든 시험이 한 번씩 들어간다."""
    modules = {}
    for test_id in discovered:
        modules.setdefault(test_id.rsplit(".", 2)[0], []).append(test_id)
    order, out = {name: i for i, name in enumerate(discovered)}, []
    for module, ids in modules.items():
        cost = {name: SLOW.get(name.removeprefix("tests.core."), 1) for name in ids}
        bins = [[0, i, []] for i in range(min(len(ids), math.ceil(sum(cost.values()) / SHARE)))]
        for name in sorted(ids, key=cost.get, reverse=True):
            lightest = min(bins)
            lightest[0] += cost[name]
            lightest[2].append(name)
        out.extend((seconds, module, sorted(names, key=order.get)) for seconds, _, names in bins)
    return sorted(out, key=lambda row: -row[0])


def summarize(result):
    """Keep TestResult's fixture failures, subtests and unexpected successes."""
    return {
        "passed": result.passed,
        "test_wall_seconds": result.wall_seconds,
        "skipped": [test.id() for test, _ in result.skipped],
        "failed": [test.id() for test, _ in result.failures + result.errors]
                  + [test.id() for test in result.unexpectedSuccesses],
        "expected_failures": [test.id() for test, _ in result.expectedFailures],
        "skip_reasons": {test.id(): why for test, why in result.skipped},
        "failure_reasons": {test.id(): why for test, why in result.failures + result.errors},
    }


def worker(directory):
    import cp_history_check as check
    sys.path.insert(0, str(check.ROOT))
    from tests.core.candidate_artifacts import artifact_session

    request = json.loads((directory / "tests.json").read_bytes())
    requested = request["tests"]
    # Use the same loader as the serial entry point. This includes generated tests.
    from tests.core import test_cp_connection_history
    complete = unittest.defaultTestLoader.loadTestsFromModule(test_cp_connection_history)

    def select(suite):
        for entry in suite:
            if isinstance(entry, unittest.TestSuite):
                yield from select(entry)
            elif entry.id() in wanted:
                yield entry

    wanted = set(requested)
    suite = unittest.TestSuite(select(complete))
    if list(check.names(suite)) != requested:
        raise ValueError("worker test collection differs from parent")
    with check._digest_session(), artifact_session(profile_jobs=request.get("profile_jobs", 1)), \
            check.SubprocessTrace() as trace, check._fixture_attribution(trace):
        check.Result.trace = trace
        try:
            result = unittest.TextTestRunner(resultclass=check.Result).run(suite)
        finally:
            check.Result.trace = None
    # Resolve includes, response files and symlinks while process-owned fixture
    # directories still exist. Only the static scan and global driver totals are shared.
    violations = check.binding_violations(trace.events, request["binding"], reads=trace.reads)
    data = dict(summary=summarize(result), violations=violations,
                kinds=check.compile_event_kinds(trace.events), errors=trace.errors)
    (directory / "result.json").write_text(json.dumps(data), encoding="utf-8")


def run_parallel(discovered, jobs, binding):
    def collect(item):
        _, group, ids = item
        with tempfile.TemporaryDirectory(prefix="cp-history-worker-") as name:
            folder = Path(name)
            request = {"tests": ids, "binding": binding, "profile_jobs": min(jobs, 4)}
            (folder / "tests.json").write_text(json.dumps(request), encoding="utf-8")
            env = dict(os.environ, TMPDIR=name)
            # Each worker gets a real private loopback device. Drop namespace
            # capabilities before running tests so permission-denial cases still apply.
            command = [*LOOPBACK_PREFIX,
                       sys.executable, "-I", "-B", str(Path(__file__).resolve()), name]
            proc = subprocess.run(command, env=env)
            if proc.returncode:
                raise ValueError(f"isolated history worker failed ({group}, rc={proc.returncode})")
            return json.loads((folder / "result.json").read_bytes())

    summary = {"passed": [], "test_wall_seconds": {}, "failed": [], "skipped": [],
               "expected_failures": [], "skip_reasons": {}, "failure_reasons": {}}
    kinds, violations, errors = Counter(), [], []
    with ThreadPoolExecutor(max_workers=jobs) as pool:
        for report in pool.map(collect, split(discovered)):
            violations.extend(report["violations"])
            kinds.update(report["kinds"])
            errors.extend(report["errors"])
            for key, value in report["summary"].items():
                if isinstance(value, dict):
                    summary[key].update(value)
                else:
                    summary[key].extend(value)
    order = {name: i for i, name in enumerate(discovered)}
    for field in ("passed", "failed", "skipped", "expected_failures"):
        summary[field].sort(key=lambda name: order.get(name, len(order)))
    return summary, violations, kinds, errors


if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    worker(Path(sys.argv[1]))
