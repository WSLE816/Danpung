"""Linux 시험 묶음을 격리된 프로세스로 나눠 실행하고 시험마다 결과를 영수증에 남긴다.

체크아웃, 체인 출력, ARM 제품이 모두 --archive의 ZIP과 맞을 때만 시작한다. 모은 시험 이름과 실행한 이름이
다르면 종료 코드와 관계없이 실패한다. 시간을 재는 시험은 나머지가 끝난 뒤 하나씩 한 번만 돌린다.
판정은 묶음마다 suites[이름]["status"]에 적고, 모두 PASS일 때만 전체도 PASS다.
종료 코드: 0 PASS, 1 FAIL, 2 잘못된 사용법, 3 INCOMPLETE(건너뛴 시험이나 돌리지 않은 묶음이 남음).
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile

import test_kit  # noqa: F401  시험 단계에서는 작업자 안의 컴파일러 실행을 막는다.

ROOT = Path(__file__).resolve().parents[1]
SUITES = {
    "settings": ("tests/core/test_dpctl_parity.py", "tests/core/test_native_guidance.py",
                 "tests/core/test_f10_logd_start_dropout_cgroup.py", "tests/core/test_f11_prop_name_31char_writes.py",
                 "tests/core/test_f12_dlogd_ctl_lifecycle.py"),
    "core": ("tests/core/test_native_health.py", "tests/core/test_r3_field_diagnostics_and_pii.py",
             "tests/climate/test_manager_kitkat_drawables.py", "tests/core/test_storage_export.py",
             "tests/climate/test_dcore_climate.py"),
    "porting": ("tests/porting/test_profile.py", "tests/porting/test_native_package.py",
                "tests/porting/test_dalvik_verify.py", "tests/porting/test_modification_rationale_coverage.py",
                "tests/porting/test_built_smali_contracts.py", "tests/porting/test_native_fragment_package.py",
                "tests/porting/test_lp_manifest_symmetry.py", "tests/porting/test_d_native_contract.py"),
    "extra": ("tests/wifi/test_map_actions.py", "tests/climate/test_cp_vehicle_demo.py", "tests/climate/test_cp_catalog.py",
              "tests/core/test_aa_audio_guard.py",
              "tests/core/test_cp_bootstrap_guard.py", "tests/core/test_cp_music_panel.py",
              "tests/core/test_dipo_owner.py", "tests/core/test_vehicle_viewer.py",
              "tests/porting/test_native_dex.py", "tests/porting/test_dex_closure.py",
              "tests/core/test_manager_update.py", "tests/core/test_dcore_update.py", "tests/core/test_update_path.py",
              "tests/core/test_wireless_hub.py", "tests/core/test_roundtrip_lane_header.py",
              "tests/porting/test_gpm_split_width.py", "tests/porting/test_gpm_name_guard.py",
              "tests/core/test_volume_follow.py", "tests/core/test_first_attach_order.py",
              "tests/core/test_roundtrip_cp_starts.py", "tests/core/test_roundtrip_turn_row.py"),
    # core가 순정 Opus 없이 건너뛰는 오디오 시험을 여기서 실행한다.
    "codec": ("tests/core/test_native_health.py",),
}
# 엄격 CP 회귀에 같은 이름으로 들어 있는 설정 시험. 같은 ZIP의 영수증을 확인했을 때만 뺀다.
IN_STRICT = {"settings": ("tests.core.test_f10_logd_start_dropout_cgroup",
                          "tests.core.test_f11_prop_name_31char_writes",
                          "tests.core.test_f12_dlogd_ctl_lifecycle")}
# 시간을 재는 시험. 200ms 이하의 벽시계 한계는 다른 시험과 함께 돌리면 PC 부하를 재게 된다. 상태 조회는 이전 버전과
# 번갈아 재므로 부하에 덜 흔들리지만, 이 도구의 다른 작업과 겹치지 않게 함께 뒤에서 돌린다.
TIMING = {"settings": ("tests.core.test_dpctl_parity.DCoreParity.test_ui_state_latency",
                       "tests.core.test_dpctl_parity.DCoreParity.test_stop_pipe_eof_and_completion",
                       "tests.core.test_f10_logd_start_dropout_cgroup.LogdStartDropoutTest.test_dual_marker"),
          "core": tuple("tests.climate.test_dcore_climate.ClimateDaemonTest." + name for name in (
              "test_confirm_once_lock_and_delayed_bridge",
              "test_panel_fan_and_mode_survive_delayed_vr_feedback_for_both_roles")),
          # The real hub has a 15 ms fragment deadline and a 70 ms status budget.
          # Retain both limits and the ten concurrent stalled peers inside the test.
          "extra": ("tests.core.test_wireless_hub.HubContract.test_role_exchange_replacement_off_resume_and_restart",)}
# 이 모듈의 JVM 시험은 모두 java.io.tmpdir의 같은 화면 상태 파일을 쓴다. 한 작업자 안에서 차례로 돌린다.
TOGETHER = ("tests.core.test_dipo_owner",)
OPUS_SHA256 = "3a80e9cd0341393a71a779bb6454b27b3ff11258e52fbc9e882aa1bf0cc191a4"
# 볼트에 두는 기기 시험 도구(history/sop/device_tests) 폴더 전체의 지문. 도구를 고치면 이 값도 검토하고 커밋한다.
DEVICE_TOOL_SHA256 = "8371dab9abb6eca81e81fdc5af918a661976a30d104e3a0fa4c0a3c55a9789a1"
HISTORY_PASSED = b"passed\n"  # 함께 도는 엄격 CP 회귀가 통과했다고 표준 입력으로 알리는 한 줄
# 뒤로 갈수록 나쁜 결과다. ok와 skip이 아닌 결과는 모두 실패로 본다.
RANK = ("ok", "skip", "expected-failure", "unexpected-success", "fail", "error")


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def device_tool_digest(folder):
    """기기 시험 도구의 run.py가 영수증에 적는 tool_sha256과 같은 계산. 폴더의 파일이 하나라도 다르면 값이 달라진다."""
    rows = sorted((p.relative_to(folder).as_posix(), sha256(p)) for p in Path(folder).rglob("*") if p.is_file())
    return hashlib.sha256("".join(f"{digest}  {name}\n" for name, digest in rows).encode()).hexdigest()


def history_signal():
    """표준 입력을 따로 떼어 내고 회귀가 끝나기를 기다리는 함수를 돌려준다. 시험이 여는 프로그램은 빈 입력을 받는다.

    이 한 줄은 언제 볼지만 알린다. 통과 여부는 그 뒤에 영수증으로 판정한다.
    """
    source, empty = os.dup(0), os.open(os.devnull, os.O_RDONLY)
    os.dup2(empty, 0)
    os.close(empty)

    def finished():
        with os.fdopen(source, "rb") as stream:
            return stream.readline() == HISTORY_PASSED
    return finished


# ---- 작업자 프로세스 -----------------------------------------------------------------------------

def flatten(suite):
    for entry in suite:
        if isinstance(entry, unittest.TestSuite):
            yield from flatten(entry)
        else:
            yield entry


class Recorder(unittest.TextTestResult):
    """시험이 끝날 때마다 한 줄을 쓴다. 작업자가 죽어도 그때까지의 기록이 남는다."""
    write = None

    def startTest(self, test):
        self.outcomes, self.started = [], time.monotonic()
        super().startTest(test)

    def stopTest(self, test):
        kind, reason = max(self.outcomes, key=lambda row: RANK.index(row[0]),
                           default=("error", "결과를 보고하지 않은 시험"))
        self.write({"id": test.id(), "result": kind, "reason": reason,
                    "seconds": round(time.monotonic() - self.started, 3)})
        super().stopTest(test)

    def note(self, test, kind, reason=None):
        if isinstance(test, unittest.TestCase):
            self.outcomes.append((kind, reason))
        else:  # setUpClass·tearDownClass·setUpModule의 결과에는 시험이 없다.
            self.write({"fixture": test.id(), "result": kind, "reason": reason})

    def addSuccess(self, test):
        super().addSuccess(test)
        self.note(test, "ok")

    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        self.note(test, "skip", reason)

    def addFailure(self, test, err):
        super().addFailure(test, err)
        self.note(test, "fail", self.failures[-1][1][-4000:])

    def addError(self, test, err):
        super().addError(test, err)
        self.note(test, "error", self.errors[-1][1][-4000:])

    def addExpectedFailure(self, test, err):
        super().addExpectedFailure(test, err)
        self.note(test, "expected-failure", self.expectedFailures[-1][1][-4000:])

    def addUnexpectedSuccess(self, test):
        super().addUnexpectedSuccess(test)
        self.note(test, "unexpected-success")

    def addSubTest(self, test, subtest, err):
        super().addSubTest(test, subtest, err)
        if err is not None:
            failed = issubclass(err[0], test.failureException)
            rows = self.failures if failed else self.errors
            self.note(test, "fail" if failed else "error", f"{subtest.id()}\n{rows[-1][1]}"[-4000:])


def worker(request, answer):
    # `python -m unittest`와 같은 탐색 경로를 쓴다. tools/가 앞에 있으면 시험이 다른 모듈을 읽을 수 있다.
    sys.path[0] = os.getcwd()
    request = json.loads(Path(request).read_bytes())
    loader = unittest.defaultTestLoader
    loaded = {module: list(flatten(loader.loadTestsFromName(module))) for module in request["modules"]}
    if loader.errors:
        sys.exit("시험 모듈을 읽지 못했습니다.\n" + "\n".join(loader.errors))
    with open(answer, "w", encoding="utf-8", newline="\n") as out:
        def write(row):
            out.write(json.dumps(row) + "\n")
            out.flush()

        if "tests" not in request:
            write({"collected": {module: [test.id() for test in tests] for module, tests in loaded.items()}})
            return
        wanted = set(request["tests"])
        tests = [test for group in loaded.values() for test in group if test.id() in wanted]
        seen, skipped = set(), []

        def record(row):
            seen.add(row.get("id"))
            if "fixture" in row and row["result"] == "skip":
                skipped.append(row)
            write(row)

        Recorder.write = staticmethod(record)
        unittest.TextTestRunner(verbosity=2, resultclass=Recorder).run(unittest.TestSuite(tests))
        # setUpClass나 setUpModule에서 건너뛰면 unittest는 시험 이름을 보고하지 않는다.
        for row in skipped:
            scope = row["fixture"].partition("(")[2].rstrip(")") + "."
            for name in sorted(wanted - seen):
                if name.startswith(scope):
                    record({"id": name, "result": "skip", "reason": row["reason"], "seconds": 0})
        write({"done": True})


# ---- 실행과 대조 --------------------------------------------------------------------------------

def launch(folder, name, request, *, root, env, prefix, logs):
    """작업자 하나를 실행하고 (기록한 행, 문제)를 돌려준다. 끝 표시와 종료 코드가 모두 있어야 정상이다."""
    private = tempfile.mkdtemp(prefix="w", dir=folder)  # 시험이 유닉스 소켓을 만들므로 경로가 짧아야 한다.
    ask, answer = folder / f"{name}.json", folder / f"{name}.rows"
    ask.write_text(json.dumps(request), encoding="utf-8")
    command = [*prefix, sys.executable, "-B", str(Path(__file__).resolve()), "--worker", str(ask), str(answer)]
    with (logs / f"{name}.log").open("wb") as stream:
        code = subprocess.run(command, cwd=root, env=dict(env, TMPDIR=private), stdin=subprocess.DEVNULL,
                              stdout=stream, stderr=subprocess.STDOUT).returncode
    rows = []
    for line in answer.read_text(encoding="utf-8").splitlines() if answer.is_file() else ():
        try:
            rows.append(json.loads(line))
        except ValueError:  # 쓰는 도중에 죽은 마지막 줄
            break
    finished = bool(rows) and (rows[-1].get("done") is True or "collected" in rows[-1])
    return rows, None if finished and code == 0 else f"{name}: 작업자가 비정상 종료했습니다 (rc={code}, 끝 표시={finished})"


def collect(suites, folder, **kw):
    """묶음별 {시험 이름: 모듈}. 읽지 못한 모듈, 빈 모듈, 같은 이름은 여기서 거절한다."""
    modules = {suite: [name[:-3].replace("/", ".") for name in SUITES[suite]] for suite in suites}
    rows, problem = launch(folder, "collect", {"modules": sorted({m for ms in modules.values() for m in ms})}, **kw)
    if problem:
        log = (kw["logs"] / "collect.log").read_text(encoding="utf-8", errors="replace")
        raise ValueError(f"시험 목록을 만들지 못했습니다. {problem}\n{log[-2000:]}")
    found, plan = rows[-1]["collected"], {}
    for suite, names in modules.items():
        ids = [(test, module) for module in names for test in found[module]]
        empty = [module for module in names if not found[module]]
        if empty or len(dict(ids)) != len(ids) or any(test.startswith("unittest.") for test, _ in ids):
            raise ValueError(f"{suite} 시험 목록에 빈 모듈, 중복 또는 읽지 못한 모듈이 있습니다: {empty}")
        lost = set(TIMING.get(suite, ())) - set(dict(ids))
        if lost:
            raise ValueError(f"시간 시험을 찾지 못했습니다: {sorted(lost)}")
        plan[suite] = dict(ids)
    return plan


def shards(work, times, jobs):
    """오래 걸리는 시험부터 가벼운 조각에 넣는다. 조각을 작업자보다 많이 만들어 시간을 모르는 시험도 고르게 나눈다."""
    # 프로세스 시작과 모듈 읽기에 드는 시간을 함께 본다.
    units = {}
    for suite, tests in work.items():
        groups = {}
        for test in tests:
            module = test.rsplit(".", 2)[0]
            groups.setdefault(module if module in TOGETHER else test, []).append(test)
        units[suite] = [(sum(times.get(suite, {}).get(test, 1.0) for test in group) + 0.1, group) for group in groups.values()]
    total = sum(cost for rows in units.values() for cost, _ in rows)
    out = []
    for suite, rows in units.items():
        if not rows:
            continue
        count = min(len(rows), max(1, round(3 * jobs * sum(cost for cost, _ in rows) / total)))
        bins = [[0.0, index, []] for index in range(count)]
        for cost, group in sorted(rows, key=lambda row: -row[0]):
            lightest = min(bins)
            lightest[0] += cost
            lightest[2].extend(group)
        out.extend((weight, suite, tests) for weight, _, tests in bins)
    return [(suite, tests) for _, suite, tests in sorted(out, key=lambda row: -row[0])]


def verify_strict(root, receipt, archive, ledger):
    """같은 ZIP에서 돌린 엄격 CP 영수증만 인정한다. 내용만 같은 다른 ZIP(rebound)의 영수증은 거절한다."""
    with tempfile.TemporaryDirectory() as folder:
        report = Path(folder) / "verified.json"
        done = subprocess.run([sys.executable, "-X", "utf8", "-I", "-B", str(root / "tools/cp_history_check.py"),
                               "--verify-receipt", str(receipt), "--archive", str(archive),
                               "--strict-all-engines", "--ledger", str(ledger), "--receipt", str(report)],
                              cwd=root, stdin=subprocess.DEVNULL, capture_output=True, text=True, encoding="utf-8",
                              errors="replace")
        if done.returncode:
            raise ValueError("엄격 CP 영수증 확인 실패. " + (done.stderr or done.stdout).strip()[-1000:])
        verified = json.loads(report.read_bytes())
    raw = Path(receipt).read_bytes()
    if verified["exact_archive_match"] is not True or verified["archive_sha256"] != sha256(archive):
        raise ValueError("엄격 CP 영수증이 이 ZIP이 아닌 다른 ZIP에서 만들어졌습니다")
    if verified["source_receipt_sha256"] != hashlib.sha256(raw).hexdigest():
        raise ValueError("엄격 CP 영수증이 확인하는 동안 바뀌었습니다")
    return json.loads(raw)


def strict_tests(plan):
    """엄격 CP 회귀에도 같은 이름으로 들어 있는 시험."""
    return {suite: [test for test, module in plan[suite].items() if module in modules]
            for suite, modules in IN_STRICT.items() if suite in plan}


def strict_coverage(plan, root, receipt, archive, ledger):
    """영수증이 확인한 설정 시험과 그 근거. 하나라도 확인하지 못하면 아무것도 빼지 않는다."""
    if receipt is None:
        return {}, None
    record = {"receipt_sha256": sha256(receipt) if receipt.is_file() else None, "status": "refused", "reason": None}
    try:
        if ledger is None:
            raise ValueError("비공개 원장(--ledger)이 없어 엄격 CP 영수증을 확인할 수 없습니다")
        passed = set(verify_strict(root, receipt, archive, ledger)["passed"])
        covered = strict_tests(plan)
        absent = [test for tests in covered.values() for test in tests if test not in passed]
        if absent:
            raise ValueError(f"엄격 CP 영수증에 통과 기록이 없는 시험이 있습니다: {absent[:5]} (모두 {len(absent)}건)")
    except (OSError, ValueError) as error:
        return {}, dict(record, reason=str(error))
    return covered, dict(record, status="verified")


def execute(plan, covered, *, jobs, times, folder, before_timing=lambda: None, **kw):
    """계획한 시험을 모두 한 번씩 돌리고 결과, 시간 시험, 묶음별 문제 목록을 돌려준다."""
    results, problems, timing = {suite: {} for suite in plan}, {suite: [] for suite in plan}, []
    work = {suite: [test for test in tests if test not in covered.get(suite, ())] for suite, tests in plan.items()}
    late = [(suite, test) for suite in plan for test in TIMING.get(suite, ()) if test in work[suite]]

    def one(name, suite, tests):
        env = dict(kw["env"])
        if suite != "codec":
            env.pop("DANPUNG_TEST_OPUS", None)
        modules = sorted({plan[suite][test] for test in tests})
        return suite, launch(folder, name, {"modules": modules, "tests": tests}, **dict(kw, env=env))

    def merge(suite, answer):
        rows, problem = answer
        if problem:
            problems[suite].append(problem)
        for row in rows:
            if "fixture" in row and row["result"] != "skip":
                problems[suite].append(f"{suite}: {row['fixture']} {row['result']}\n{row['reason']}")
            elif "id" in row:
                if row["id"] in results[suite]:
                    problems[suite].append(f"{suite}: 같은 시험이 두 번 기록되었습니다: {row['id']}")
                results[suite][row["id"]] = {key: row[key] for key in ("result", "seconds", "reason") if row[key] is not None}

    early = {suite: [test for test in tests if (suite, test) not in late] for suite, tests in work.items()}
    with ThreadPoolExecutor(jobs) as pool:
        queue = [pool.submit(one, f"{suite}-{index:02d}", suite, tests)
                 for index, (suite, tests) in enumerate(shards(early, times, jobs))]
        for item in queue:
            merge(*item.result())
    before_timing()  # 함께 도는 회귀가 끝난 뒤에 잰다.
    for index, (suite, test) in enumerate(late):
        before = load()
        merge(*one(f"timing-{index}", suite, [test]))
        timing.append({"suite": suite, "id": test, "load_before": before, "load_after": load(),
                       **results[suite].get(test, {"result": "not-run"})})
    for suite, tests in work.items():
        for label, names in (("실행되지 않은 시험", set(tests) - set(results[suite])),
                             ("모으지 않은 시험", set(results[suite]) - set(tests))):
            if names:
                problems[suite].append(f"{suite}: {label} {len(names)}건 {sorted(names)[:5]}")
    return results, timing, problems


def load():
    return [round(value, 2) for value in os.getloadavg()] if hasattr(os, "getloadavg") else None


def checkout(root):
    def git(*args):
        done = subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True)
        return done.stdout.strip() if done.returncode == 0 else None
    changes = git("status", "--porcelain")
    return {"commit": git("rev-parse", "--verify", "HEAD"), "clean": None if changes is None else not changes}


def fingerprints(archive, chain_out, d_native_dir):
    import package_format as fmt
    return {"archive_sha256": sha256(archive), "chain_receipt_sha256": sha256(chain_out / "chain-receipt.json"),
            "d_native": {name: sha256(d_native_dir / name) for name in (*fmt.ACTIVE_D_LIBS, "bin/DCore")}}


def bind(root, archive, chain_out, d_native_dir):
    """시험이 읽을 체크아웃, 체인, ARM 제품이 모두 이 ZIP의 것일 때만 영수증에 남길 지문을 돌려준다."""
    import cp_history_check as check
    import package_format as fmt
    source, used = checkout(root), fingerprints(archive, chain_out, d_native_dir)
    if source["clean"] is not True:
        raise ValueError(f"커밋하지 않은 변경이 있거나 Git 체크아웃이 아닙니다: {root}")
    try:
        inventory = check.archive_inventory(archive)
        check.verify_package_revision(inventory["receipt"], inventory["build"], source["commit"])
        check.resolve_installed_native_dir(chain_out, archive)
        with zipfile.ZipFile(archive) as outer, zipfile.ZipFile(io.BytesIO(outer.read("packages/danpung.zip"))) as inner:
            shipped = [(name.rsplit("/", 1)[1] if fmt.D_LIB_MEMBER_RE.fullmatch(name) else name,
                        hashlib.sha256(inner.read(name)).hexdigest())
                       for name in inner.namelist() if name == "bin/DCore" or fmt.D_LIB_MEMBER_RE.fullmatch(name)]
    except (KeyError, TypeError, AttributeError, zipfile.BadZipFile) as error:
        raise ValueError(f"후보 ZIP이나 체인 영수증을 읽지 못했습니다: {error!r}") from error
    if sorted(shipped) != sorted(used["d_native"].items()):
        raise ValueError(f"ARM 제품이 이 ZIP에 든 제품과 다릅니다: {d_native_dir}")
    return {**used, **source}


def candidate_env(archive, chain_out, d_native_dir):
    """시험이 ZIP, 체인, ARM 제품을 찾는 변수. 호출한 쪽에 남은 값보다 우선한다."""
    return {"DANPUNG_CP_TEST_ARCHIVE": str(archive), "DANPUNG_CP_CHAIN_RECEIPT": str(chain_out / "chain-receipt.json"),
            **dict.fromkeys(("DANPUNG_HISTORY_CHAIN_OUT", "DANPUNG_CHAIN_OUT", "DANPUNG_DALVIK_CHAIN_DIR"), str(chain_out)),
            "DANPUNG_D_NATIVE_DIR": str(d_native_dir), "DANPUNG_DCORE_BIN": str(d_native_dir / "bin/DCore")}


def run(suites, *, root, archive, chain_out, d_native_dir, env, logs, jobs, strict=None, ledger=None, times=None, prefix=(),
        finished=None):
    """시험 묶음을 실행하고 영수증 내용을 돌려준다. 입력이 ZIP과 맞지 않으면 시험을 시작하지 않는다.

    finished는 함께 도는 엄격 CP 회귀가 끝나기를 기다린다. 겹치는 시험을 빼고 먼저 돌린 뒤 그 영수증을 확인하고,
    확인하지 못하면 뺀 시험을 실행되지 않은 시험으로 적어 실패한다.
    """
    started, first, inputs = time.monotonic(), load(), (archive, chain_out, d_native_dir)
    bound = bind(root, *inputs)
    logs.mkdir(parents=True)
    kw = dict(root=root, env=dict(env, **candidate_env(*inputs)), prefix=prefix, logs=logs)
    with tempfile.TemporaryDirectory(prefix="dt-") as name:
        plan = collect(suites, Path(name), **kw)
        order = dict(jobs=jobs, times=times or {}, folder=Path(name), **kw)
        if finished is None:
            covered, evidence = strict_coverage(plan, root, strict, archive, ledger)
            results, timing, problems = execute(plan, covered, **order)
        else:
            left = strict_tests(plan)
            results, timing, problems = execute(plan, left, before_timing=finished, **order)
            covered, evidence = strict_coverage(plan, root, strict, archive, ledger)
            for suite in left:
                if covered.get(suite) != left[suite]:
                    problems[suite].append(f"{suite}: CP 영수증으로 확인하지 못해 실행되지 않은 시험 {len(left[suite])}건")
    # 입력이 바뀌었으면 어느 묶음의 결과도 이 ZIP의 것이 아니다.
    common = [] if {**fingerprints(*inputs), **checkout(root)} == bound else [
        "시험하는 동안 ZIP, 체인 영수증, ARM 제품 또는 체크아웃이 바뀌었습니다"]
    passed = {test for suite, rows in results.items() if not problems[suite] for test, row in rows.items() if row["result"] == "ok"}
    # codec이 실행한 오디오 시험처럼 다른 묶음에서 통과한 시험은 남은 건너뜀으로 세지 않는다.
    skipped = {test: row["reason"] for rows in results.values() for test, row in rows.items()
               if row["result"] == "skip" and test not in passed}
    summary = {}
    for suite, rows in results.items():
        kinds = [row["result"] for row in rows.values()]
        failed = len(kinds) - kinds.count("ok") - kinds.count("skip")
        summary[suite] = {"status": "FAIL" if common or problems[suite] or failed else
                          "INCOMPLETE" if skipped.keys() & rows.keys() else "PASS",
                          "collected": len(plan[suite]), "ran": len(rows), "in_strict_receipt": len(covered.get(suite, ())),
                          "passed": kinds.count("ok"), "skipped": kinds.count("skip"), "failed": failed}
    absent = [suite for suite in SUITES if suite not in plan]
    states = {row["status"] for row in summary.values()} | ({"INCOMPLETE"} if absent else set())
    return {"schema": 1, "status": next((s for s in ("FAIL", "INCOMPLETE") if s in states), "PASS"),
            **bound, "suites_not_run": absent, "seconds": round(time.monotonic() - started, 1), "jobs": jobs,
            "cpus": os.cpu_count(), "load_start": first, "load_end": load(), "suites": summary,
            "problems": [*sum(problems.values(), []), *common],
            "unresolved_skips": skipped, "timing": timing, "strict_receipt": evidence,
            "in_strict_receipt": covered, "results": results}


def report(receipt):
    for suite, row in receipt["suites"].items():
        print(f"{suite:9} {row['status']:10} 수집 {row['collected']}  실행 {row['ran']}  CP 영수증 {row['in_strict_receipt']}  "
              f"통과 {row['passed']}  건너뜀 {row['skipped']}  실패 {row['failed']}")
    evidence = receipt["strict_receipt"]
    if evidence and evidence["status"] != "verified":
        print(f"CP 영수증을 쓰지 않고 모두 실행함. {evidence['reason']}")
    for row in receipt["timing"]:
        print(f"시간 시험 {row['id'].rsplit('.', 1)[1]}  {row['result']}  부하 {row['load_before']} -> {row['load_after']}")
    slow = sorted(((row["seconds"], suite, test) for suite, rows in receipt["results"].items()
                   for test, row in rows.items()), reverse=True)
    print("가장 느린 시험")
    for seconds, suite, test in slow[:8]:
        print(f"  {seconds:7.1f}초  {suite}  {test.removeprefix('tests.')}")
    for test, reason in receipt["unresolved_skips"].items():
        print(f"건너뜀  {test}  {reason}")
    for suite, rows in receipt["results"].items():
        for test, row in rows.items():
            if row["result"] not in ("ok", "skip"):
                print(f"실패  {suite}  {test}  {row.get('reason', row['result'])[-600:]}")
    if receipt["suites_not_run"]:
        print(f"돌리지 않은 묶음  {' '.join(receipt['suites_not_run'])}")
    for problem in receipt["problems"]:
        print(f"문제  {problem[-1200:]}")
    print(f"{receipt['status']}  {receipt['seconds']}초  작업자 {receipt['jobs']}  부하 {receipt['load_start']} -> {receipt['load_end']}")


def environment(args):
    """r4 교차 검사와 같은 시험 환경. ZIP, 체인, ARM 제품은 run()이 정한다."""
    vault = args.stock_mirror or args.private_dir
    neev = vault / "stock/hyundai/neev/kor"
    env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1", PYTHONUNBUFFERED="1", DANPUNG_PRIVATE=str(vault),
               DANPUNG_DIST=str(args.private_dir / "dist"),  # 순정 사본에는 배포한 ZIP이 없다.
               DANPUNG_STOCK_ROOT=str(neev), DANPUNG_STOCK_DIR=str(neev / "260902/system"))
    env.setdefault("DANPUNG_TEST_QEMU", shutil.which("qemu-arm-static") or "")
    env.pop("DANPUNG_TEST_VAULT", None)  # 이 변수가 남아 있으면 시험이 다른 보관소를 먼저 읽는다.
    if args.opus:
        env["DANPUNG_TEST_OPUS"] = str(args.opus)
    return env


def main(argv=None):
    def given(name):
        return Path(os.environ[name]).resolve() if os.environ.get(name) else None

    def path(text):
        return Path(text).resolve()

    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("suites", nargs="*", metavar="SUITE", help=f"실행할 묶음 (기본 전체: {' '.join(SUITES)})")
    parser.add_argument("--receipt", type=path, required=True, help="새로 만들 결과 JSON. 로그는 옆의 <이름>-logs에 둔다")
    parser.add_argument("--root", type=path, default=ROOT, help="시험할 체크아웃 (기본: 이 도구가 있는 저장소)")
    parser.add_argument("--archive", type=path, default=given("DANPUNG_CP_TEST_ARCHIVE"), help="시험할 설치 ZIP")
    parser.add_argument("--chain-out", type=path, default=given("DANPUNG_HISTORY_CHAIN_OUT"), help="그 ZIP을 만든 체인 출력")
    parser.add_argument("--d-native-dir", type=path, default=given("DANPUNG_D_NATIVE_DIR"), help="그 ZIP에 넣은 ARM 제품")
    parser.add_argument("--private-dir", type=path, default=given("DANPUNG_PRIVATE"), help="비공개 보관소")
    parser.add_argument("--stock-mirror", type=path, help="Linux 디스크의 순정 사본. 없으면 만들고 매번 지문을 대조한다")
    parser.add_argument("--stock-list", metavar="SHA256", help="방금 원본과 대조한 사본의 목록 지문. 같으면 원본을 다시 훑지 않는다")
    parser.add_argument("--opus", type=path, default=given("DANPUNG_TEST_OPUS"), help="codec 묶음의 순정 libopus.so")
    parser.add_argument("--strict-receipt", type=path, help="같은 ZIP의 엄격 CP 영수증. 확인되면 겹치는 설정 시험을 뺀다")
    parser.add_argument("--cp-receipt-follows", action="store_true",
                        help="함께 도는 회귀가 표준 입력으로 끝났다고 알린 뒤에 시간 시험을 돌리고 --strict-receipt를 확인한다")
    parser.add_argument("--ledger", type=path, default=given("DANPUNG_CP_HISTORY_LEDGER"), help="비공개 출고 원장")
    parser.add_argument("--times", type=path, help="이전 결과 JSON. 시험 시간을 참고해 고르게 나눈다")
    parser.add_argument("--jobs", type=int, default=min(8, os.cpu_count() or 1), help="동시 작업자 수")
    args = parser.parse_args(argv)
    suites = args.suites or list(SUITES)
    if not sys.platform.startswith("linux"):
        parser.error("격리된 시험은 Linux나 WSL에서 실행하세요")
    if set(suites) - set(SUITES) or len(set(suites)) != len(suites):
        parser.error(f"묶음은 {' '.join(SUITES)} 가운데 한 번씩만 지정하세요")
    if args.archive is None or not args.archive.is_file():
        parser.error("시험할 설치 ZIP을 --archive로 지정하세요")
    # 빠진 입력이 있으면 일부 시험은 건너뛰거나 다른 제품을 새로 빌드하고도 통과한다.
    for option, folder in (("--chain-out", args.chain_out), ("--d-native-dir", args.d_native_dir),
                           ("--private-dir", args.private_dir)):
        if folder is None or not folder.is_dir():
            parser.error(f"모든 묶음에 {option} 폴더가 필요합니다")
    if not Path(os.environ.get("DANPUNG_ANDROID_JAR", "")).is_file():
        parser.error("모든 묶음에 API 18 android.jar가 필요합니다 (DANPUNG_ANDROID_JAR)")
    if "codec" in suites and (args.opus is None or not args.opus.is_file() or sha256(args.opus) != OPUS_SHA256):
        parser.error("codec 묶음에는 지문이 맞는 순정 libopus.so가 필요합니다 (--opus)")
    if args.cp_receipt_follows and args.strict_receipt is None:
        parser.error("--cp-receipt-follows는 --strict-receipt와 함께 씁니다")
    finished = history_signal() if args.cp_receipt_follows else None
    logs = args.receipt.with_name(args.receipt.stem + "-logs")
    if args.jobs < 1 or args.receipt.exists() or logs.exists():
        parser.error("작업자 수는 1 이상이어야 하고, 이전 영수증이나 로그를 덮어쓰지 않습니다")
    # 작업자가 이 모듈까지 읽지 않도록 여기서만 가져온다.
    sys.path.insert(0, str(ROOT / "tools"))
    from cp_history_workers import LOOPBACK_PREFIX
    import stock_mirror
    try:
        mirror = stock_mirror.prepare(args.private_dir, args.stock_mirror, args.stock_list) if args.stock_mirror else None
        times = {suite: {test: row["seconds"] for test, row in rows.items()} for suite, rows in
                 json.loads(args.times.read_bytes())["results"].items()} if args.times else None
        receipt = run(suites, root=args.root, archive=args.archive, chain_out=args.chain_out,
                      d_native_dir=args.d_native_dir, env=environment(args), logs=logs, jobs=args.jobs,
                      strict=args.strict_receipt, ledger=args.ledger, times=times, prefix=LOOPBACK_PREFIX,
                      finished=finished)
    except (OSError, ValueError) as error:
        print(f"FAIL  {error}", file=sys.stderr)
        return 1
    receipt["stock_mirror"] = mirror
    args.receipt.write_text(json.dumps(receipt, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    report(receipt)
    return {"PASS": 0, "INCOMPLETE": 3}.get(receipt["status"], 1)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--worker"]:
        worker(*sys.argv[2:])
    else:
        sys.exit(main())
