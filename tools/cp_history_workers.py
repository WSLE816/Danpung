"""Execute complete unittest modules with independent Linux loopback and process tables."""
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import json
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
    violations = check.binding_violations(trace.events, request["binding"],
                                          shipped_sources=request["sources"], reads=trace.reads)
    data = dict(summary=summarize(result), violations=violations,
                kinds=check.compile_event_kinds(trace.events), errors=trace.errors)
    (directory / "result.json").write_text(json.dumps(data), encoding="utf-8")


def run_parallel(discovered, jobs, binding, sources):
    # Keep all methods of a module together so its unittest fixtures run once.
    # These two suites translate the same restored climate classes.
    groups = {}
    for test_id in discovered:
        module = test_id.rsplit(".", 2)[0]
        group = ("climate-dex" if module in {"tests.core.test_cp33_dclimate_rail",
                  "tests.core.test_cp36_bridge_files_and_dclimate_sysinfo"} else module)
        groups.setdefault(group, []).append(test_id)

    def collect(item):
        group, ids = item
        with tempfile.TemporaryDirectory(prefix="cp-history-worker-") as name:
            folder = Path(name)
            request = {"tests": ids, "binding": binding, "sources": sources, "profile_jobs": min(jobs, 4)}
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

    # Start long-running modules early without redistributing their fixtures.
    first = ("tests.core.test_cp_queue_history", "tests.core.test_f10_logd_start_dropout_cgroup",
             "climate-dex", "tests.core.test_f12_dlogd_ctl_lifecycle", "tests.core.test_route_silence")
    work = sorted(groups.items(), key=lambda item: first.index(item[0]) if item[0] in first else len(first))
    summary = {"passed": [], "test_wall_seconds": {}, "failed": [], "skipped": [],
               "expected_failures": [], "skip_reasons": {}, "failure_reasons": {}}
    kinds, violations, errors = Counter(), [], []
    with ThreadPoolExecutor(max_workers=jobs) as pool:
        for report in pool.map(collect, work):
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
