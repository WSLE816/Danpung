#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""조립을 마친 Native 후보를 Linux에서 시험하고 통과한 ZIP만 설치본으로 확정한다.

체인 폴더를 handover.json과 대조하며 새 폴더로 복사하고 그 사본에서만 시험한다. 같은 ZIP을 Linux에서 한 번 더
조립해 바이트를 비교한다. 그 뒤 엄격 CarPlay 회귀, 호스트 검사, 기기 시험, 다섯 시험 묶음을 함께 돌린다. 회귀는 한 번만
돌고, 호스트 검사와 시험 묶음은 맨 끝에 그 영수증을 확인한다. 하나가 실패하면 나머지를 바로 멈춘다. 여기서는 컴파일하지 않는다. 시험이 쓰는 프로그램은 조립이 만든 test-kit에서 꺼내고, Rust 제품의
재컴파일은 조립이 남긴 기록을 대조한다. cargo, rustc, javac를 부르면 실패다. 결과는 qualification.json에 적는다.
모든 시험을 통과한 뒤 마지막 단계로 후보를 *_Install.zip으로 바꾼다.
원인을 찾을 때는 --diagnose로 고른 묶음을 실패해도 끝까지 돌린다. 이때는 설치본도 통과 판정도 나오지 않는다.
종료 코드: 0 통과, 1 실패, 2 잘못된 사용법, 3 도구나 입력이 없어 판정하지 못함(INCOMPLETE).
"""
from __future__ import annotations

import argparse
import json
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import types
import zipfile

CHAIN_DIR = Path(__file__).resolve().parent
if str(CHAIN_DIR) not in sys.path:
    sys.path.insert(0, str(CHAIN_DIR))

import rebuild  # noqa: E402
from common import (  # noqa: E402
    ROOT, TOOLS_DIR, ToolEnv, default_cache_dir, read_json, require, run_cmd, sha256_file, write_json,
)
from cp_history_check import TEST_STAGE_LOCK  # noqa: E402
from cp_history_workers import LOOPBACK_PREFIX  # noqa: E402
import package_format as fmt  # noqa: E402
import package_usb  # noqa: E402
import porter_stage  # noqa: E402
from private_vault import find_private_vault  # noqa: E402
import run_tests  # noqa: E402
import rust_again  # noqa: E402
import rust_toolchain  # noqa: E402
import stock_mirror as mirrors  # noqa: E402
import test_kit  # noqa: E402

HANDOVER = "handover.json"
PACKED = "handover.zip"  # 목록의 파일을 압축 없이 모두 담은 ZIP. WSL이 /mnt/c의 작은 파일을 하나씩 읽지 않게 한다
COMPILER_CALLS = "tests/compiler-calls.log"
CHAIN_RECEIPT, CP_RECEIPT, SUITE_RECEIPT, DEVICE_RECEIPT = fmt.EVIDENCE
DEVICE_TOOL = "history/sop/device_tests"
OPUS = "history/reviews-and-diagnosis/20261201_tucson_port/input/V039/system/lib/libopus.so"
COMMANDS = ("java", "mksh", "bwrap", "unshare", "ip", "setpriv", "git")
WINDOWS_DISK = re.compile(r"/mnt/[a-z](/|$)")
FREE_SPACE = 8 << 30  # 사본과 시험 출력, 임시 폴더에 쓸 여유
# 시험 단계가 직접 만들어야 하는 결과. 넘겨받은 목록에 있으면 시험이 자기 자신과 비교하게 된다.
RESULT_PATHS = re.compile(
    r"porter-fp/(verify-(?!\w+/\w+\.rebuilt\.dex$)|porter-receipt\.json)|package/(dex-compare|installed-native|native-preinstall|usb)"
    r"|assembly/|tests/|(.*/)?((suite|device)-receipt\.json|qualification\.json|cp-history-receipt[^/]*\.json)$|" + re.escape(TEST_STAGE_LOCK) + "$")


def write_handover(chain: Path) -> Path:
    """시험 단계에 넘길 모든 파일의 상대 경로, 크기와 SHA-256을 체인 영수증 옆에 적는다."""
    def row(path):
        require(not path.is_symlink(), f"넘길 체인에 심볼릭 링크가 있습니다: {path}")
        if path.is_file() and path not in (chain / HANDOVER, chain / PACKED):
            return {"path": path.relative_to(chain).as_posix(), "size": path.stat().st_size, "sha256": sha256_file(path)}

    with ThreadPoolExecutor(max_workers=8) as pool:  # 파일마다 여는 시간이 대부분이다.
        files = [found for found in pool.map(row, sorted(chain.rglob("*"))) if found]
    write_json(chain / HANDOVER, {"schema": 1, "files": files})
    read_handover(chain)
    return chain / HANDOVER


def read_handover(chain: Path) -> list[dict]:
    data = read_json(chain / HANDOVER)
    require(isinstance(data, dict) and set(data) == {"schema", "files"} and type(data["schema"]) is int
            and data["schema"] == 1 and isinstance(data["files"], list), f"{HANDOVER} 형식 불일치")
    seen = set()
    for row in data["files"]:
        require(isinstance(row, dict) and set(row) == {"path", "size", "sha256"}, f"{HANDOVER} 항목 형식 불일치")
        name = row["path"]
        require(isinstance(name, str) and bool(name), f"{HANDOVER} 경로 오류: {name!r}")
        pure = PurePosixPath(name)
        require(not pure.is_absolute() and ".." not in pure.parts and "\\" not in name and ":" not in name
                and pure.as_posix() == name and name not in (HANDOVER, PACKED), f"{HANDOVER} 경로 오류: {name!r}")
        require(name not in seen, f"{HANDOVER} 중복 경로: {name}")
        require(not RESULT_PATHS.match(name), f"조립 결과에 시험 결과가 섞여 있습니다: {name}")
        require(type(row["size"]) is int and row["size"] >= 0 and isinstance(row["sha256"], str)
                and re.fullmatch(r"[0-9a-f]{64}", row["sha256"]) is not None, f"{HANDOVER} 지문 오류: {name}")
        seen.add(name)
    require(CHAIN_RECEIPT in seen, f"{HANDOVER}에 체인 영수증이 없습니다")
    return data["files"]


def pack_handover(chain: Path) -> Path:
    """목록의 파일을 ZIP 하나로 묶는다. 시험 단계는 이 ZIP만 Linux 디스크로 옮겨 읽는다."""
    with zipfile.ZipFile(chain / PACKED, "x") as packed:
        for row in read_handover(chain):
            packed.write(chain / row["path"], row["path"])
    return chain / PACKED


@contextmanager
def handed_over(chain: Path, rows: list[dict]):
    """넘겨받은 파일을 읽는 함수. 묶은 ZIP이 있으면 Linux 디스크로 한 번 복사해 거기서만 읽는다."""
    if not (chain / PACKED).is_file():
        def loose(name):
            source = chain / name
            require(source.is_file() and source.resolve().is_relative_to(chain.resolve()), f"넘겨받은 파일 누락: {name}")
            return source.read_bytes()
        yield loose
        return
    with tempfile.TemporaryDirectory(prefix="handover-") as folder, \
            zipfile.ZipFile(shutil.copyfile(chain / PACKED, Path(folder) / PACKED)) as packed:
        names, listed = packed.namelist(), {row["path"] for row in rows}
        require(len(names) == len(listed) and set(names) == listed,
                f"{PACKED}의 파일이 {HANDOVER}과 다릅니다: {sorted(set(names) ^ listed)[:3]}")
        yield packed.read


def copy_chain(chain: Path, out: Path) -> str:
    """목록의 파일만 지문을 대조하며 복사한다. 원본 체인 영수증과 목록은 assembly/에 그대로 둔다."""
    rows = read_handover(chain)
    originals = out / "assembly"
    originals.mkdir(exist_ok=True)

    def copy(row):
        name = row["path"]
        data = read(name)
        require(len(data) == row["size"] and fmt.sha256(data) == row["sha256"], f"넘겨받은 파일이 목록과 다릅니다: {name}")
        target = (originals if name == CHAIN_RECEIPT else out) / name
        if target != chain / name:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        if data.startswith(b"\x7fELF"):  # Windows에서 넘어온 파일에는 실행 권한이 없다. 시험은 이 사본의 DCore를 실행한다.
            target.chmod(0o755)

    with handed_over(chain, rows) as read, ThreadPoolExecutor(max_workers=8) as pool:
        list(pool.map(copy, rows))
    if originals != chain:
        shutil.copyfile(chain / HANDOVER, originals / HANDOVER)
    require(read_handover(originals) == rows, f"복사하는 동안 {HANDOVER}이 바뀌었습니다")
    return sha256_file(originals / HANDOVER)


def relocate(value, old: str, new: Path):
    """체인 영수증의 절대 경로를 사본의 경로로 바꾼다. 체인 밖의 경로는 그대로 둔다."""
    if isinstance(value, dict):
        return {k: relocate(v, old, new) for k, v in value.items()}
    if isinstance(value, list):
        return [relocate(v, old, new) for v in value]
    if isinstance(value, str) and (value == old or value.startswith((old + "/", old + "\\"))):
        return str(new.joinpath(*re.split(r"[\\/]", value[len(old):].strip("\\/")))) if value != old else str(new)
    return value


def check_assembled(chain: dict, commit: str) -> bool:
    """시험을 기다리는 Native 체인인지 확인하고 시험본 여부를 돌려준다."""
    flags = [key for key in ("native_test", "native_release") if key in chain]
    require(len(flags) == 1 and chain[flags[0]] is True, "Native 정식 또는 시험 체인 한 개가 필요합니다")
    stages = chain.get("stages")
    require(chain.get("test_state") == "pending" and chain.get("qemu_arm_verified") is False
            and isinstance(stages, dict) and set(stages) == set(rebuild.STAGES)
            and all(row.get("pass") is True for row in stages.values())
            and stages["package"].get("mode") == "assembled-candidate",
            "시험을 기다리는 조립 체인이 아닙니다")
    require(chain.get("commit") == commit, f"체인({chain.get('commit')})과 체크아웃({commit})의 커밋이 다릅니다")
    return flags == ["native_test"]


@contextmanager
def running(out: Path):
    """cp_history_check가 시험 단계가 실제로 돌고 있는지 확인하는 잠금. 프로세스가 끝나면 풀린다."""
    import fcntl
    with (out / TEST_STAGE_LOCK).open("w") as handle:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


class Incomplete(RuntimeError):
    """시험할 도구나 입력이 없어 판정할 수 없다. 설치 이름을 붙이지 않고 실패와 다른 종료 코드로 끝낸다."""


class Stopped(RuntimeError):
    """함께 돌던 다른 시험이 실패해 시작하지 않았다."""


def available(ok, message: str) -> None:
    if not ok:
        raise Incomplete(message)


class Report:
    """시험이 끝날 때마다 저장한다. 중간에 멈추면 남은 시험은 NOT_RUN이고 판정은 PASS가 되지 않는다."""

    def __init__(self, path: Path, head: dict, *, keep_going=False, stop=lambda: None):
        """stop은 첫 실패에서 한 번 부른다. keep_going이면 실패해도 멈추지 않는다."""
        self.path, self.lock, self.began, self.stopped = path, threading.RLock(), {}, False
        self.first, self.keep_going, self.stop = None, keep_going, stop
        self.data = {"schema": 1, "status": "RUNNING", **head, "evidence": {},
                     "tests": {name: {"status": "NOT_RUN", "count": 0} for name in fmt.CHAIN_TESTS}}
        self.save()

    def save(self) -> None:
        with self.lock:
            self.data["self_sha256"] = fmt.qualification_digest(self.data)
            partial = self.path.with_suffix(".partial")
            write_json(partial, self.data)
            partial.replace(self.path)

    def start(self, name: str) -> None:
        with self.lock:
            if self.stopped:
                raise Stopped(f"다른 시험이 실패해 {name} 시험을 시작하지 않았습니다")
            print(f"== 시험 {name}", flush=True)
            self.began[name] = time.monotonic()
            self.data["tests"][name] = {"status": "RUNNING", "count": 0}
            self.save()

    def passed(self, name: str, count: int, **detail) -> None:
        with self.lock:
            seconds = round(time.monotonic() - self.began[name], 1)
            self.data["tests"][name] = {"status": "PASS", "count": count, "seconds": seconds, **detail}
            self.save()

    @contextmanager
    def guard(self, *names):
        """이 시험들이 도는 동안 난 오류를 그 시험의 결과로 적고 아직 시작하지 않은 시험을 막는다.

        첫 실패가 멈춘 시험은 스스로 실패한 것이 아니므로 NOT_RUN으로 남긴다.
        """
        try:
            yield
        except BaseException as error:
            with self.lock:
                state = "NOT_RUN" if self.stopped else "INCOMPLETE" if isinstance(error, Incomplete) else "FAIL"
                for name in names:
                    if self.data["tests"][name]["status"] == "RUNNING":
                        self.data["tests"][name].update(status=state, error=str(error)[-2000:])
                self.first = self.first or error
                first, self.stopped = not self.stopped, not self.keep_going
                self.save()
            if first and self.stopped:
                self.stop()
            raise

    @contextmanager
    def test(self, *names):
        with self.guard(*names):
            for name in names:
                self.start(name)
            yield

    def close(self, error: BaseException) -> None:
        failed = any(row["status"] == "FAIL" for row in self.data["tests"].values())
        self.data.update(status="INCOMPLETE" if isinstance(error, Incomplete) and not failed else "FAIL",
                         error=str(error)[-2000:])
        self.save()


def side_by_side(report: Report, *jobs, sequential=False) -> None:
    """서로의 결과를 읽지 않는 시험을 함께 돌린다. 모두 멈춘 뒤에 처음 실패한 시험의 오류를 올린다."""
    with ThreadPoolExecutor(max_workers=1 if sequential else len(jobs)) as pool:
        errors = [error for error in [future.exception() for future in [pool.submit(job) for job in jobs]] if error]
    if errors:
        raise report.first or errors[0]


STAGE: list[Report] = []  # 이 프로세스에서 도는 시험 단계


def refuse_programs(event, args) -> None:
    if event == "subprocess.Popen" and STAGE and STAGE[-1].stopped:
        raise Stopped("다른 시험이 실패해 프로그램을 시작하지 않았습니다")


def stop_programs() -> None:
    """이 프로세스가 시작한 프로그램과 그 자식을 모두 끝낸다. 새 프로그램은 refuse_programs가 막는다."""
    parents = {}
    for entry in Path("/proc").glob("[0-9]*/stat"):
        try:
            parents.setdefault(int(entry.read_text().rpartition(")")[2].split()[1]), []).append(int(entry.parent.name))
        except (OSError, ValueError, IndexError):
            pass  # 읽는 사이에 끝난 프로세스
    family = [os.getpid()]
    for pid in family:
        family.extend(parents.get(pid, ()))
    for pid in family[1:]:
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass


@contextmanager
def stoppable(report: Report):
    """첫 실패가 함께 도는 시험의 프로그램까지 바로 멈추게 한다."""
    if not getattr(refuse_programs, "added", False):
        sys.addaudithook(refuse_programs)
        refuse_programs.added = True
    STAGE.append(report)
    report.stop = stop_programs
    try:
        yield
    finally:
        STAGE.remove(report)


@contextmanager
def announcement(readers: int):
    """엄격 회귀가 끝나기를 기다리는 도구의 표준 입력과, 끝났다고 알리는 함수. 통과하지 않으면 빈 입력으로 닫힌다."""
    pipes = [os.pipe() for _ in range(readers)]
    writers = [write for _, write in pipes]

    def tell(passed: bool) -> None:
        while writers:
            write = writers.pop()
            if passed:
                os.write(write, run_tests.HISTORY_PASSED)
            os.close(write)
    try:
        yield [read for read, _ in pipes], tell
    finally:
        tell(False)
        for read, _ in pipes:
            os.close(read)


def shares(cores: int) -> dict[str, int]:
    """함께 도는 묶음이 나눠 쓰는 작업자 수. 회귀에는 실제 시간 한도가 있는 시험이 있어 혼자 돌 때의 6개를 넘기지 않는다."""
    return {"history": max(1, min(6, cores)), "suites": max(2, min(8, cores // 4))}


@contextmanager
def short_tmpdir():
    """시험은 임시 폴더에 유닉스 소켓을 만든다. 호출한 쪽의 긴 TMPDIR로는 경로 한도를 넘으므로 짧은 폴더를 쓰고 지운다."""
    before = os.environ.get("TMPDIR"), tempfile.tempdir
    path = tempfile.mkdtemp(prefix="q", dir="/tmp")
    os.environ["TMPDIR"] = tempfile.tempdir = path
    try:
        yield Path(path)
    finally:
        os.environ.pop("TMPDIR")
        if before[0] is not None:
            os.environ["TMPDIR"] = before[0]
        tempfile.tempdir = before[1]
        shutil.rmtree(path, ignore_errors=True)


def check_inputs(out: Path, *, tools: ToolEnv, private_dir: Path, stock_dirs: dict[str, Path], ledger: Path | None,
                 device_tests: Path | None = None):
    """조립이나 시험에 시간을 쓰기 전에 없는 입력과 잘못된 입력을 거절한다. 시험할 체인이 없어도 부를 수 있다."""
    require(sys.platform == "linux", "시험 단계는 qemu-arm-static이 있는 Linux에서만 실행합니다")
    available(private_dir.is_dir(), f"비공개 보관소를 찾을 수 없습니다: {private_dir}")
    ledger = ledger or (Path(os.environ["DANPUNG_CP_HISTORY_LEDGER"]) if os.environ.get("DANPUNG_CP_HISTORY_LEDGER") else None)
    available(ledger is not None and ledger.is_file(), "엄격 CarPlay 회귀의 비공개 원장(--cp-history-ledger)이 필요합니다")
    require(set(stock_dirs) == set(fmt.OFFICIAL_PROFILES), "등록된 아홉 순정 조합이 모두 필요합니다")
    absent = [str(path) for path in stock_dirs.values() if not path.is_dir()]
    available(not absent, f"순정 폴더를 찾을 수 없습니다: {absent}")
    require(not WINDOWS_DISK.match(out.as_posix()), f"--out에는 Linux 자체 디스크의 폴더를 지정하세요: {out}")
    for protected in (ROOT, private_dir.resolve()):
        require(not out.is_relative_to(protected) and not protected.is_relative_to(out), f"--out must be outside {protected}")
    folder = Path(device_tests or private_dir / DEVICE_TOOL)
    available((folder / "run.py").is_file(), f"기기 시험 도구(--device-tests)를 찾을 수 없습니다: {folder / 'run.py'}")
    check_device_tool(folder)
    available(tools.android_jar is not None, "API 18 android.jar가 필요합니다 (DANPUNG_ANDROID_JAR)")
    opus = private_dir / OPUS
    available(opus.is_file(), f"오디오 시험에 쓰는 순정 libopus.so를 찾을 수 없습니다: {opus}")
    require(sha256_file(opus) == run_tests.OPUS_SHA256, f"순정 libopus.so의 지문이 다릅니다: {opus}")
    audio = os.environ.get("DANPUNG_F08_BASELINE_AUDIO", "")
    available(Path(audio).is_file(), "엄격 회귀가 비교할 배포본의 libCarPlayAudio.so(DANPUNG_F08_BASELINE_AUDIO)가 필요합니다")
    path = os.pathsep.join((os.path.join(os.environ.get("JAVA_HOME", ""), "bin"), os.environ.get("PATH", "")))
    absent = [name for name in COMMANDS if shutil.which(name, path=path) is None]
    available(not absent, f"시험에 쓰는 명령을 PATH에서 찾을 수 없습니다: {', '.join(absent)}")
    try:
        qemu = package_usb.template_engine().find_qemu(None)
    except SystemExit as error:
        raise Incomplete(str(error)) from None
    rust_toolchain.check_plans()
    previous = previous_dcore(private_dir)
    require(os.getpriority(os.PRIO_PROCESS, 0) == 0,
            "프로세스 우선순위가 기본값이 아닙니다. DCore의 우선순위를 확인하는 시험이 있으므로 nice 없이 실행하세요")
    for place in (next(p for p in (out, *out.parents) if p.exists()), Path("/tmp")):
        free = shutil.disk_usage(place).free
        require(free >= FREE_SPACE, f"디스크 여유가 부족합니다: {place} {free >> 20} MiB, 필요 {FREE_SPACE >> 20} MiB")
    return types.SimpleNamespace(ledger=ledger, device_tool=folder / "run.py", opus=opus, qemu=qemu, previous=previous)


def check_device_tool(folder: Path) -> None:
    """도구는 저장소 밖에 있으므로 커밋된 지문과 같은 폴더만 실행한다. 도구가 스스로 적은 지문은 근거로 쓰지 않는다."""
    found = run_tests.device_tool_digest(folder)
    require(found == run_tests.DEVICE_TOOL_SHA256,
            f"기기 시험 도구가 커밋된 지문과 다릅니다: {folder} ({found}). 도구를 고쳤으면 검토한 뒤 "
            "tools/run_tests.py의 DEVICE_TOOL_SHA256도 함께 커밋하세요")


def clean_commit() -> str:
    source = run_tests.checkout(ROOT)
    require(source["clean"] is True, f"커밋하지 않은 변경이 있거나 Git 체크아웃이 아닙니다: {ROOT}")
    return source["commit"]


def d_native_worker(products: Path, fixtures: Path, assembler: Path, qemu: Path) -> None:
    """ZIP에서 꺼낸 제품으로 G-ELF5와 DCore selftest를 실행한다. build 모듈 이름이 겹쳐 별도 프로세스로 돌린다."""
    sys.path.insert(0, str(TOOLS_DIR / "d_native"))
    import guest
    from kitkat_fixture import SCHEMA, build_imports, verify_fixture
    from build import linker
    lld = linker()
    for version in ("v039", "v040"):
        print(f"{version}: 실물 ELF {len(verify_fixture(fixtures / ('kitkat19-neev-' + version)))}개 지문 확인", flush=True)
    with tempfile.TemporaryDirectory(prefix="danpung-elf19-") as temp:
        scratch = Path(temp)
        tested = shutil.copytree(products, scratch / "products")
        stubs = build_imports(SCHEMA, scratch / "imports", assembler, lld)
        shutil.copyfile(test_kit.program("bin/libDGuest.so"), tested / "libDGuest.so")
        guest.verify(scratch, fixtures / "kitkat19-neev-v039", tested, stubs, assembler, lld, qemu, test_kit.take)
        print("G-ELF5 OK", flush=True)
        subprocess.run([qemu, tested / "bin/DCore", "selftest"], check=True, timeout=15)
        print("DCore selftest OK", flush=True)


def test_d_native(report: Report, tools, archive: bytes, delivered: Path, out: Path, private_dir: Path, qemu: Path) -> None:
    """ZIP에서 꺼낸 다섯 제품으로 G-ELF5와 DCore selftest를 실행한다. 빌드가 적은 시험 결과는 보지 않는다."""
    _, _, products = fmt.archive_identity(archive)
    names = rebuild._build_d_native().PRODUCT_NAMES
    require(set(products) == set(names) and all(sha256_file(delivered / n) == products[n] for n in names),
            "ZIP의 D-native 제품이 체인의 제품과 다릅니다")
    stage = out / "tests/d-native"
    for path, data in fmt.read_zip(fmt.read_zip(archive)["packages/danpung.zip"]).items():
        match = fmt.D_LIB_MEMBER_RE.fullmatch(path)
        if match or path == "bin/DCore":
            target = stage / (match.group(2) if match else path)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            target.chmod(0o755)
    log = run_cmd([sys.executable, "-X", "utf8", "-I", "-B", Path(__file__).resolve(), "d-native-worker",
                   stage, private_dir / "runtime-fixtures", tools.arm_tool("as"), qemu],
                  log_path=out / "tests/d-native.log", env=tools.env_with_libs(tools.arm_lib_dir), timeout=1200).stdout
    runs = len(re.findall(r"^G-ELF5 \S+ rc=", log, re.M))
    require(runs >= fmt.G_ELF5_RUNS and "\nG-ELF5 OK\n" in log and log.endswith("DCore selftest OK\n"),
            "D-native QEMU 시험의 완료 기록이 없습니다")
    report.data["d_native"].update(link_test_ran=True, selftest_ran=True)
    report.passed("d_native", len(products), g_elf5_runs=runs)


def differing(first: bytes, second: bytes) -> list[str]:
    """두 ZIP에서 다른 항목의 이름. 안쪽 패키지까지 본다."""
    a, b = fmt.read_zip(first), fmt.read_zip(second)
    names, inner = [name for name in sorted(a.keys() | b.keys()) if a.get(name) != b.get(name)], "packages/danpung.zip"
    if inner in names and inner in a and inner in b:
        names += [f"{inner}/{name}" for name in differing(a[inner], b[inner])]
    return names


def assemble_again(report, tools, out: Path, candidate: Path, archive: bytes, stock_dirs, trial: bool) -> None:
    """넘겨받은 부품으로 같은 명령을 Linux에서 다시 실행한다. 조립한 호스트나 시각이 바이트를 바꾸면 여기서 드러난다."""
    again = out / "tests/second-assembly"
    run_cmd(rebuild.native_package_command(tools, out, stock_dirs, trial=trial, output=again),
            log_path=out / "tests/second-assembly.log",
            env=tools.env_with_libs(extra_path=tools.mksh.parent if tools.mksh else None), timeout=1200)
    first = {candidate.name: archive, fmt.SAFEMODE_NAME: candidate.with_name(fmt.SAFEMODE_NAME).read_bytes()}
    names = {path.name for path in again.glob("*.zip")}
    require(names == set(first), f"다시 조립한 ZIP의 목록이 다릅니다: {sorted(names)}")
    for name, data in first.items():
        second = (again / name).read_bytes()
        if second != data:
            raise RuntimeError(f"Linux에서 다시 조립한 {name}이 넘겨받은 ZIP과 다릅니다: {differing(data, second)[:12]}")
    report.passed("second_assembly", len(first))


def previous_dcore(private_dir: Path) -> bytes:
    """속도를 비교할 이전 정식 버전의 DCore. 보관소의 정식 ZIP에서 꺼내고 그 태그에 커밋된 지문과 같을 때만 쓴다."""
    tag = rust_again.last_official_tag()
    available(tag is not None, "속도를 비교할 이전 정식 버전의 태그를 찾을 수 없습니다. 태그까지 가져온 체크아웃에서 실행하세요")
    version = tag[0].removeprefix("v")
    name = f"dist/danpung-{version}-ready/assets/Danpung_{version}_Native_Install.zip"
    available((private_dir / name).is_file(), f"속도를 비교할 이전 정식 버전의 설치 ZIP을 보관소에서 찾을 수 없습니다: {name}")
    pins = subprocess.run(["git", "-C", ROOT, "show", f"{tag[1]}:packaging/binary-pins.json"], capture_output=True, timeout=60)
    require(pins.returncode == 0, f"{tag[0]}의 배포 핀을 읽지 못했습니다")
    program = fmt.read_zip(fmt.read_zip((private_dir / name).read_bytes())["packages/danpung.zip"])["bin/DCore"]
    require(fmt.sha256(program) == json.loads(pins.stdout)["d-native/bin/DCore"], f"{name}의 DCore가 {tag[0]}의 배포 핀과 다릅니다")
    return program


def rebuild_rust(report, delivered: dict, archive: bytes, qemu) -> None:
    """조립이 두 번 컴파일한 기록을 대조한다. 적힌 상태는 믿지 않고 조건과 ZIP의 지문을 여기서 다시 계산한다.

    lp-danpung과 lp-native-porter가 잘못된 표를 거절하는지는 소스가 그대로여도 매번 실행해 확인한다.
    """
    states, tag = rust_again.check(delivered.get("rust_rebuild"), archive)
    runs = rust_again.run_templates(archive, qemu, lambda name: test_kit.program(f"bin/{name}-i686"))
    report.passed("rust_rebuild", len(states), products=states, template_runs=runs, ran_in="assembly",
                  **({"tag": tag[0], "tag_commit": tag[1]} if tag else {}))


def check_direct_pins(out: Path) -> int:
    """기준 두 프로필은 직접 빌드한 DEX의 지문을 고정하므로 넘겨받은 DEX와 대조한다."""
    checked = 0
    neev040 = {app: out / "neev040-port/dex" / f"{app}.dex" for app in fmt.PORTER_APPS}
    for key, dex in (("neev", rebuild._final_dex_map(out)), ("neev040", neev040)):
        for row in read_json(ROOT / "profiles" / fmt.OFFICIAL_PROFILES[key] / "profile.json")["patches"]:
            if row["kind"] == "odex":
                require(sha256_file(dex[row["key"]]) == row["output_sha256"], f"{key}/{row['key']} DEX pin mismatch")
                checked += 1
    return checked


def check_pack_files(out: Path) -> None:
    """넘겨받은 두 세대의 규칙 팩 파일이 핀에 적힌 28개 그대로인지 확인한다."""
    from build_neev040 import checked_pack
    for folder, pins in ((out / "porter-fp", out / "porter-fp"), (out / "neev040-port/ref040", out / "neev040-port")):
        checked_pack(folder, read_json(pins / "porter-pins.json"))


def check_rule_port(out: Path, chain: dict, stock_dirs: dict[str, Path]) -> dict:
    """조립이 두 세대의 규칙 팩을 아홉 순정 조합에서 실행한 기록을 대조하고 그 결과를 돌려준다.

    적힌 판정은 그대로 믿지 않는다. 커밋된 핀, 이 체크아웃의 포터 소스, 시험 단계의 순정, 넘겨받은 DEX 63개의 지문을
    여기서 다시 계산해 기록과 비교한다. 하나라도 다르거나 빠지면 거절한다.
    """
    record, stages = chain.get("rule_port"), chain["stages"]
    require(isinstance(record, dict) and set(record) == {"result", "inputs", "outputs"}
            and all(isinstance(part, dict) for part in record.values()), "조립에 규칙 팩 실행 기록이 없거나 형식이 다릅니다")
    result, committed, folder = record["result"], {}, out / "porter-fp"
    dex_map = rebuild._final_dex_map(out)
    for app, path in dex_map.items():
        require(sha256_file(path) == stages["dalvik-verify"]["apps"][app]["dex_sha256"], f"V039 검증 후 DEX 변경 {app}")
    for key, field in (("neev", "pack_sha256"), ("neev040", "v040_pack_sha256")):
        committed[key] = read_json(ROOT / "profiles" / fmt.OFFICIAL_PROFILES[key] / "porter-pins.json")["pack_sha256"]
        require(committed[key] == stages["porter-fp"][field], f"{key}: 규칙 팩이 커밋된 핀과 다릅니다")
    with ThreadPoolExecutor(max_workers=4) as pool:
        stock = dict(zip(stock_dirs, pool.map(porter_stage._vehicle_input_digest, stock_dirs.values())))
    now = {"packs": committed, "porter_sources": porter_stage.porter_sources_sha256(), "stock": stock, "commit": chain["commit"]}
    check_pack_files(out)
    changed = sorted(key for key in now.keys() | record["inputs"].keys() if record["inputs"].get(key) != now.get(key))
    require(not changed, f"규칙 팩을 실행한 입력이 지금과 다릅니다: {', '.join(changed)}")
    rebuild.check_vehicle_receipts(result)
    served = {model: {app: folder / f"verify-{model}/{app}.rebuilt.dex" for app in fmt.PORTER_APPS} for model in fmt.OFFICIAL_PROFILES}
    files = {path for apps in served.values() for path in apps.values()}
    require({path for path in folder.glob("verify-*/**/*") if not path.is_dir()} == files, "규칙 팩이 만든 DEX 63개가 모두 있지 않습니다")
    outputs = {model: {app: sha256_file(path) for app, path in apps.items()} for model, apps in served.items()}
    require(set(record["outputs"]) == set(outputs), "규칙 팩의 결과 기록에 빠지거나 더해진 차종이 있습니다")
    for model, apps in outputs.items():
        row = result["verify_" + model]
        require(record["outputs"][model] == apps and row["input_digest"] == stock[model]
                and {app: row["apps"][app]["rebuilt_dex_sha256"] for app in apps} == apps, f"{model}: 규칙 팩의 결과가 기록과 다릅니다")
    return result


def qualify(chain: Path, out: Path, *, tools: ToolEnv, private_dir: Path, stock_dirs: dict[str, Path],
            ledger: Path | None = None, device_tests: Path | None = None, stock_mirror: Path | None = None,
            diagnose: tuple[str, ...] | None = None, low_load: bool = False) -> Path | None:
    chain, out = Path(chain).resolve(), Path(out).resolve()
    given = check_inputs(out, tools=tools, private_dir=private_dir, stock_dirs=stock_dirs, ledger=ledger,
                         device_tests=device_tests)
    require(chain.is_dir(), f"체인 폴더를 찾을 수 없습니다: {chain}")
    require(not out.exists() or set(out.iterdir()) <= {chain}, f"fresh empty --out directory required: {out}")
    require(chain == out / "assembly" or not out.is_relative_to(chain) and not chain.is_relative_to(out),
            f"--out must be outside {chain}")
    commit = clean_commit()
    read_handover(chain)
    check_assembled(read_json(chain / CHAIN_RECEIPT), commit)
    out.mkdir(parents=True, exist_ok=True)
    with running(out), short_tmpdir():
        handover_sha = copy_chain(chain, out)
        print(f"== 체인 사본 완료: {out}", flush=True)
        delivered = read_json(out / "assembly" / CHAIN_RECEIPT)
        trial = check_assembled(delivered, commit)
        merged = relocate(delivered, delivered["chain_root"], out)
        package = merged["stages"]["package"]
        candidate = out / "package/candidate" / f"Danpung_{fmt.VERSION}_Native{'_Test' if trial else ''}_Verification.zip"
        archive = candidate.read_bytes()
        test_kit.check(out / test_kit.FOLDER, test_kit.source_state())
        receipt, identity, products = fmt.archive_identity(archive)
        require(Path(package["install_zip"]) == candidate and package["install_zip_sha256"] == identity["archive_sha256"]
                and set(package["install_zips"]) == {"native"}, "후보 ZIP과 체인 영수증이 다릅니다")
        require(fmt.native_receipt(receipt) and fmt.separate_tests(receipt) and fmt.native_test_receipt(receipt) == trial
                and receipt["commit"] == commit, "후보 ZIP의 빌드 영수증이 체인과 다릅니다")
        require(sha256_file(candidate.with_name(fmt.SAFEMODE_NAME)) == receipt["safemode_sha256"],
                "SafeMode ZIP이 후보 ZIP의 빌드 영수증과 다릅니다")
        report = Report(out / fmt.QUALIFICATION_NAME, {
            **identity, "handover_sha256": handover_sha,
            "chain_receipt_sha256": sha256_file(out / "assembly" / CHAIN_RECEIPT),
            "d_native": {"products": products, "link_test_ran": False, "selftest_ran": False},
            "host": {"os": "linux", "qemu": subprocess.run([given.qemu, "--version"], capture_output=True, text=True,
                                                           check=True, timeout=15).stdout.splitlines()[0]},
            **({} if diagnose is None else {"diagnosis": list(diagnose)}),  # 이 항목이 있는 영수증은 어떤 검사도 통과로 받지 않는다.
        }, keep_going=diagnose is not None)
        try:
            if stock_mirror is not None:
                stock_mirror = Path(stock_mirror).resolve()
                given.stock_list = mirrors.prepare(private_dir, stock_mirror)["list_sha256"]
                stock_dirs = {key: stock_mirror / path.resolve().relative_to(private_dir.resolve())
                              for key, path in stock_dirs.items()}
            with stoppable(report), test_kit.no_compilers(out, out / COMPILER_CALLS):
                return _run_tests(report, tools, out, merged, candidate, archive, stock_dirs, private_dir, given,
                                  trial, stock_mirror, diagnose, low_load)
        except BaseException as error:
            report.close(error)
            raise


GROUPS = ("history", "host", "devices", "suites")  # 체인 시험 뒤에 함께 도는 묶음


def _run_tests(report, tools, out, merged, candidate, archive, stock_dirs, private_dir, given, trial, stock_mirror=None,
               diagnose=None, low_load=False):
    started = time.monotonic()
    (out / "tests").mkdir(exist_ok=True)
    chain_tests(report, tools, out, merged, candidate, archive, stock_dirs, stock_mirror or private_dir, given.qemu, trial)
    usb = out / "package/usb"
    tested = usb / candidate.name
    install = usb / candidate.name.replace("_Verification.zip", "_Install.zip")
    package = merged["stages"]["package"]
    env = test_environment(tools, out, tested, stock_dirs, private_dir, stock_mirror, given)

    usb.mkdir()
    tested.write_bytes(archive)
    shutil.copyfile(candidate.with_name(fmt.SAFEMODE_NAME), usb / fmt.SAFEMODE_NAME)
    # 여기서 체인 영수증을 마무리한다. 함께 도는 시험의 영수증이 모두 같은 지문을 적으므로 그 뒤에는 고치지 않는다.
    # 설치 경로는 마지막에 붙을 이름이다. 통과 여부는 이 파일이 아니라 qualification.json에만 있다.
    package.update(
        mode=f"native-{'test' if trial else 'release'}-install-zip", cp_history=fmt.QUALIFICATION_NAME, install_zip=str(install),
        install_zips={"native": {"path": str(install), "sha256": package["install_zip_sha256"]}},
        safemode_zip=str(usb / fmt.SAFEMODE_NAME))
    merged["total_seconds"] = round(merged["total_seconds"] + time.monotonic() - started, 1)
    write_json(out / CHAIN_RECEIPT, merged)
    with report.lock:
        report.data["evidence"][CHAIN_RECEIPT] = sha256_file(out / CHAIN_RECEIPT)
        report.save()

    share, chosen = shares(os.cpu_count() or 1), GROUPS if diagnose is None else diagnose
    if low_load:
        # Keep the same jobs, archives, timeouts and receipt checks. History
        # publishes its receipt to both consumers before either one starts.
        share = {"history": min(share["history"], 3), "suites": min(share["suites"], 4)}
        print(f"== 묶음 순차 실행, 엄격 CP 작업자 {share['history']}, 추가 시험 작업자 {share['suites']}", flush=True)
    with announcement(2) as ((host_input, suite_input), tell):
        jobs = {"history": lambda: run_history(report, tested, given, dict(env, DANPUNG_CP_JOBS=str(share["history"])), tell),
                "host": lambda: host_check(report, tools, out, usb / CP_RECEIPT, env, host_input),
                "devices": lambda: run_devices(report, out, tested, private_dir, given.device_tool, env),
                "suites": lambda: run_suites(report, out, tested, usb / CP_RECEIPT, private_dir, given, env, stock_mirror,
                                             share["suites"], suite_input)}
        side_by_side(report, *(jobs[name] for name in GROUPS if name in chosen), sequential=low_load)
    if diagnose is not None:
        report.data["status"] = "DIAGNOSIS"
        report.save()
        print(f"\n진단을 마쳤습니다. 통과 판정이 아닙니다: {report.path}", flush=True)
        return None

    for name in (SUITE_RECEIPT, DEVICE_RECEIPT):
        shutil.copyfile(out / "tests" / name, usb / name)
        report.data["evidence"][name] = sha256_file(usb / name)
    shutil.copyfile(out / CHAIN_RECEIPT, usb / CHAIN_RECEIPT)
    require(clean_commit() == report.data["commit"], "시험하는 동안 체크아웃의 커밋이 바뀌었습니다")
    calls = out / COMPILER_CALLS
    require(not calls.exists(), f"시험이 컴파일러를 불렀습니다: {calls.read_text(encoding='utf-8')[:500] if calls.exists() else ''}")
    require(sha256_file(usb / fmt.SAFEMODE_NAME) == package["safemode_zip_sha256"], "SafeMode ZIP bytes changed")
    report.data["status"] = "PASS"
    report.data["self_sha256"] = fmt.qualification_digest(report.data)
    fmt.check_qualification(report.data, tested.read_bytes())
    fmt.check_evidence(report.data, {name: (usb / name).read_bytes() for name in fmt.EVIDENCE}, run_tests.DEVICE_TOOL_SHA256)
    report.save()
    shutil.copyfile(report.path, usb / fmt.QUALIFICATION_NAME)
    (usb / "SHA256SUMS").write_bytes("".join(f"{sha256_file(path)}  {name}\n" for name, path in sorted((
        (install.name, tested), (fmt.SAFEMODE_NAME, usb / fmt.SAFEMODE_NAME)))).encode())
    tested.rename(install)  # 설치 이름은 모든 기록을 남긴 뒤 맨 마지막에 붙인다.
    print(f"\n시험 통과 ({round(time.monotonic() - started, 1)} s): {install}\n시험 영수증: {report.path}", flush=True)
    return install


def chain_tests(report, tools, out, merged, candidate, archive, stock_dirs, private_dir, qemu, trial) -> None:
    """엄격 회귀 앞의 시험. 서로의 결과를 읽지 않는 시험은 함께 돌리고, 끝나면 회귀가 읽을 체인 영수증을 쓴다."""
    stages = merged["stages"]
    additional = {k: v for k, v in stock_dirs.items() if k != "neev"}
    ported, results = {}, {}
    ported_ready = threading.Event()

    with report.test("repeat_assembly"):
        for name in rebuild.REPEAT_CHECKED:
            require(stages[name].get("repeat_assembly") == "identical", f"{name}: 같은 소스를 두 번 조립한 비교가 없습니다")
        report.passed("repeat_assembly", len(rebuild.REPEAT_CHECKED), ran_in="assembly")

    with report.test("stock"):
        reference = read_json(rebuild.PROFILE_DIR / "profile.json")
        rebuild.vp.check_stock(reference, stock_dirs["neev"])
        rebuild.check_additional_stock(additional)
        report.passed("stock", len(stock_dirs), files_each=len(reference["stock"]))
    delivered = rebuild._verify_d_native_dir(out / "d-native")

    def d_native():
        with report.test("d_native"):
            test_d_native(report, tools, archive, delivered, out, private_dir, qemu)

    def rules():
        try:
            begun = time.monotonic()
            with report.test("rule_port"):
                ported.update(check_rule_port(out, merged, stock_dirs))
                report.passed("rule_port", len(stock_dirs), dex=len(stock_dirs) * len(fmt.PORTER_APPS),
                              pack_files=ported["total_files"], ran_in="assembly")
            results["rule_seconds"] = time.monotonic() - begun
        finally:
            ported_ready.set()
        with report.test("profile_pins"):
            pinned = rebuild.check_vehicle_pins(ported) + check_direct_pins(out)
            require(pinned == len(stock_dirs) * len(fmt.PORTER_APPS), f"대조한 프로필 핀 수 오류: {pinned}")
            report.passed("profile_pins", len(stock_dirs), dex=pinned)

    def products():
        with report.test("second_assembly"):
            assemble_again(report, tools, out, candidate, archive, stock_dirs, trial)
        with report.test("rust_rebuild"):
            rebuild_rust(report, merged, archive, qemu)

    def restored():
        steps = ["native_restore", "preinstall", "dex_comparison"]

        def done(name):
            require(name == steps.pop(0), f"시험 순서 오류: {name}")
            report.passed(name, fmt.CHAIN_TESTS[name])
            if name == "preinstall":  # DEX 비교는 조립의 규칙 실행이 만든 63개 DEX를 읽는다. 그 기록을 먼저 대조한다.
                ported_ready.wait()
            if steps:
                report.start(steps[0])

        begun = time.monotonic()
        with report.guard(*steps):
            report.start(steps[0])
            native_inputs = [(model, system, read_json(ROOT / "profiles" / fmt.OFFICIAL_PROFILES[model] / "profile.json"))
                             for model, system in stock_dirs.items()]
            result = rebuild.verify_candidate_archives(
                tools, candidate.parent, native_inputs, out / "package", out / "porter-fp/pack",
                out / "neev040-port/ref040/pack", native_test=trial, native_release=not trial, done=done)
            rows, native = result["native_preinstall"]["profiles"], result["native_results"]
            require(not steps and len(native) == len(rows) == len(stock_dirs), "차종별 시험 결과 누락")
            require(result["dex_comparison"]["java_matches"] == fmt.CHAIN_TESTS["dex_comparison"], "DEX 비교 건수 오류")
        results.update(package=result, seconds=time.monotonic() - begun)

    side_by_side(report, rules, d_native, products, restored)
    stages["porter-fp"] = {"seconds": round(stages["porter-fp"]["seconds"] + results["rule_seconds"], 1), **ported}
    assembled, result = stages["package"], results["package"]
    details = {key: assembled[key] for key in ("comparisons", "diffs", "profile_source")}
    stages["package"] = {"seconds": round(assembled["seconds"] + results["seconds"], 1), **result, **details,
                         "mode": "verified-candidate", "cp_history": "pending"}
    merged.update(test_state=fmt.TEST_STAGE, qemu_arm_verified=result["qemu_arm_verified"])
    write_json(out / CHAIN_RECEIPT, merged)


def test_environment(tools, out, tested, stock_dirs, private_dir, stock_mirror, given) -> dict[str, str]:
    """회귀와 뒤 시험이 모두 같은 ZIP, 체인, ARM 제품과 순정을 읽게 하는 변수."""
    env = run_tests.environment(types.SimpleNamespace(stock_mirror=stock_mirror, private_dir=private_dir, opus=None))
    env.update(run_tests.candidate_env(tested, out, rebuild._verify_d_native_dir(out / "d-native")),
               DANPUNG_STOCK_DIR=str(stock_dirs["neev"]), DANPUNG_ANDROID_JAR=str(tools.android_jar),
               DANPUNG_TEST_QEMU=str(given.qemu), DANPUNG_CP_HISTORY_LEDGER=str(given.ledger))
    previous = out / "tests/previous/DCore"
    previous.parent.mkdir(parents=True, exist_ok=True)
    previous.write_bytes(given.previous)
    previous.chmod(0o755)
    env["DANPUNG_PREVIOUS_DCORE"] = str(previous)
    return env


def run_history(report, tested: Path, given, env, tell) -> None:
    """엄격 CarPlay 회귀. 통과한 영수증의 지문을 적은 뒤에 기다리는 시험에 알린다."""
    try:
        with report.test(fmt.CP_HISTORY):
            package_usb._qualify_installs([tested], given.ledger, env=env, timeout=3600)
            path = tested.with_name(CP_RECEIPT)
            history = read_json(path)
            with report.lock:
                report.data["evidence"][CP_RECEIPT] = sha256_file(path)
                report.passed(fmt.CP_HISTORY, len(history["passed"]), required=len(history["required_variants"]),
                              **{key: len(history[key]) for key in ("failed", "missing", "skipped")})
        tell(True)
    finally:
        tell(False)


def run_logged(command, log: Path, env, timeout: int, stdin=subprocess.DEVNULL) -> tuple[int, str]:
    with log.open("wb") as stream:
        code = subprocess.run([str(part) for part in command], cwd=ROOT, env=env, stdin=stdin,
                              stdout=stream, stderr=subprocess.STDOUT, timeout=timeout).returncode
    return code, log.read_text(encoding="utf-8", errors="replace")


# 사설 주소가 하나도 없으면 VehicleStateTest가 아이폰이 아닌 기기의 접속을 거절하는 실제 연결을 건너뛴다.
HOST_PREFIX = tuple(part.replace("ip link set lo up", "ip link set lo up && ip link add name lan0 type dummy && "
                                 "ip address add 192.168.77.1/32 dev lan0 && ip link set lan0 up") for part in LOOPBACK_PREFIX)


def host_check(report, tools, out, history: Path, env, stdin) -> None:
    with report.test("host"):
        log = out / "tests/host.log"
        code, text = run_logged([*HOST_PREFIX, sys.executable, "-B", TOOLS_DIR / "check.py", "--android-jar", tools.android_jar,
                                 "--cp-receipt-follows", "--verified-cp-receipt", history], log, env, 3600, stdin)
        require(code == 0, f"호스트 검사가 실패했습니다 (rc={code}): {text[-1500:]}")
        require("not exercised" not in text, "호스트 검사가 일부 확인을 건너뛰었습니다: "
                + " / ".join(line for line in text.splitlines() if "not exercised" in line)[:500])
        report.passed("host", len(re.findall(r"^통과 ", text, re.M)), log_sha256=sha256_file(log))


def run_devices(report, out, tested, private_dir, tool: Path, env) -> None:
    """KitKat 게스트, 설치·업그레이드 훅, ARM 재생. 도구가 영수증에 적은 지문은 check_evidence가 대조한다."""
    with report.test(*fmt.DEVICE_TESTS):
        receipt = out / "tests" / DEVICE_RECEIPT
        # 도구는 짧은 경로와 체인 밖의 새 폴더를 요구한다. 시험 뒤 지울 임시 폴더를 주고 기록만 남긴다.
        work = Path(tempfile.gettempdir()) / "device"
        tool = Path(shutil.copytree(tool.parent, work.with_name("device-tool"))) / tool.name
        check_device_tool(tool.parent)  # 지문을 확인한 사본을 실행하므로 그 뒤 볼트의 도구가 바뀌어도 섞이지 않는다.
        code, text = run_logged([sys.executable, "-B", tool, *(name.removeprefix("device_") for name in fmt.DEVICE_TESTS),
                                 "--zip", tested, "--chain", out, "--d-native", env["DANPUNG_D_NATIVE_DIR"],
                                 "--private-dir", private_dir, "--root", ROOT, "--work", work,
                                 "--receipt", receipt], out / "tests/device.log", env, 7200)
        if (work / "logs").is_dir():
            shutil.copytree(work / "logs", out / "tests/device-logs")
        result = read_json(receipt) if receipt.is_file() else {}
        available(result.get("status") != "INCOMPLETE", f"기기 시험을 마치지 못했습니다: {text[-1500:]}")
        require(code == 0 and result.get("status") == "PASS", f"기기 시험이 실패했습니다 (rc={code}): {text[-1500:]}")
        for name in fmt.DEVICE_TESTS:
            row = result["tests"][name.removeprefix("device_")]
            require(row["status"] == "PASS", f"통과하지 않은 기기 시험: {name}")
            report.passed(name, row["count"])


def run_suites(report, out, tested, history: Path, private_dir, given, env, stock_mirror, jobs: int, stdin) -> None:
    with report.test(*fmt.SUITE_TESTS):
        receipt = out / "tests" / SUITE_RECEIPT
        code, text = run_logged([sys.executable, "-B", TOOLS_DIR / "run_tests.py", "--root", ROOT, "--archive", tested,
                                 "--chain-out", out, "--d-native-dir", env["DANPUNG_D_NATIVE_DIR"],
                                 "--private-dir", private_dir, "--opus", given.opus, "--strict-receipt", history,
                                 "--cp-receipt-follows", "--ledger", given.ledger, "--receipt", receipt, "--jobs", jobs,
                                 *(("--stock-mirror", stock_mirror, "--stock-list", given.stock_list) if stock_mirror else ())],
                                out / "tests/suites.log", env, 7200, stdin)
        require(receipt.is_file(), f"시험 묶음의 영수증이 없습니다 (rc={code}): {text[-1500:]}")
        result = read_json(receipt)
        require(result["strict_receipt"]["status"] == "verified",
                f"시험 묶음이 엄격 회귀 영수증을 거절했습니다: {result['strict_receipt']['reason']}")
        # 통과한 묶음만 먼저 적는다. 나머지는 아래 오류의 결과로 남는다.
        for name in fmt.SUITE_TESTS:
            row = result["suites"][name.removeprefix("suite_")]
            if row["status"] == "PASS":
                report.passed(name, row["collected"], **{key: row[key] for key in ("passed", "skipped", "in_strict_receipt")})
        available(code != 3, f"건너뛴 시험이 남았습니다: {text[-1500:]}")
        require(code == 0, f"시험 묶음이 실패했습니다 (rc={code}): {text[-1500:]}")


def main(argv=None) -> None:
    argv = sys.argv[1:] if argv is None else argv
    if argv[:1] == ["d-native-worker"]:
        d_native_worker(*map(Path, argv[1:]))
        return
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--chain", type=Path, required=True, help="rebuild.py --assemble-only가 만든 폴더 (handover.json 포함)")
    p.add_argument("--out", type=Path, required=True, help="사본과 시험 결과를 둘 Linux 자체 디스크의 새 폴더")
    p.add_argument("--private-dir", type=Path, help="비공개 보관소 (기본값은 DANPUNG_PRIVATE 또는 인접 보관소)")
    p.add_argument("--cp-history-ledger", type=Path, help="비공개 접속 시험 목록 (기본값은 DANPUNG_CP_HISTORY_LEDGER)")
    p.add_argument("--device-tests", type=Path, help=f"기기 시험 도구 폴더 (기본값은 비공개 보관소의 {DEVICE_TOOL})")
    p.add_argument("--stock-mirror", type=Path,
                   help="Linux 디스크의 순정 사본. 없으면 만들고 매번 지문을 대조한다 (보관소가 /mnt/<드라이브>에 있을 때 기본값은 "
                        "~/.cache/danpung/stock-mirror)")
    p.add_argument("--low-load", action="store_true",
                   help="엄격 CP·호스트·기기·추가 시험 묶음을 순서대로 실행하고 묶음 안의 작업자 수를 제한합니다.")
    p.add_argument("--diagnose", nargs="*", choices=GROUPS, metavar="GROUP",
                   help=f"체인 시험 뒤에 고른 묶음({' '.join(GROUPS)}, 생략하면 모두)만 실패해도 끝까지 돌린다. host와 suites는 "
                        "회귀 영수증을 읽으므로 history도 함께 돈다. 결과는 DIAGNOSIS나 FAIL이고 설치 ZIP을 만들지 않는다")
    p.add_argument("--cache", type=Path, default=default_cache_dir(), help="공개 도구 캐시")
    a = p.parse_args(argv)
    if a.diagnose is not None:
        chosen = set(a.diagnose or GROUPS)
        a.diagnose = tuple(name for name in GROUPS if name in chosen or name == "history" and chosen & {"host", "suites"})
    private_dir = a.private_dir or find_private_vault()
    available(private_dir is not None, "--private-dir 또는 DANPUNG_PRIVATE로 비공개 보관소를 지정하세요.")
    private_dir = private_dir.resolve()
    if a.stock_mirror is None and WINDOWS_DISK.match(private_dir.as_posix()):
        a.stock_mirror = default_cache_dir() / "stock-mirror"
    require(not WINDOWS_DISK.match(ROOT.as_posix()), f"Linux 자체 디스크의 체크아웃에서 실행하세요: {ROOT}")
    # Windows 폴더에서 이름을 찾으면 느리고, WSL이 Windows의 도구를 실행할 수도 있다.
    os.environ["PATH"] = os.pathsep.join(p for p in os.environ.get("PATH", "").split(os.pathsep) if not WINDOWS_DISK.match(p))
    os.environ.setdefault("DANPUNG_NATIVE_PLANS", str(private_dir / "withheld/096r1-native-source-plans"))
    os.environ.setdefault("DANPUNG_VEHICLE_JOBS", "auto")
    tools = ToolEnv(a.cache)
    try:
        qualify(a.chain, a.out, tools=tools, private_dir=private_dir, ledger=a.cp_history_ledger,
                device_tests=a.device_tests, stock_mirror=a.stock_mirror, diagnose=a.diagnose, low_load=a.low_load,
                stock_dirs={key: private_dir / "stock" / profile / "system"
                            for key, profile in fmt.OFFICIAL_PROFILES.items()})
    finally:
        tools.close()


if __name__ == "__main__":
    try:
        main()
    except Incomplete as exc:
        print(f"qualify: INCOMPLETE {exc}", file=sys.stderr)
        sys.exit(3)
    except (RuntimeError, ValueError, OSError, KeyError, subprocess.SubprocessError) as exc:
        sys.exit(f"qualify: {exc}")
