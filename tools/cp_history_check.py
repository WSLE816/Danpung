"""호스트 시험을 실행하고 검증 입력 및 후보 ZIP 지문과 사건별 결과를 묶는다."""
import argparse
import ast
from collections import Counter
from contextlib import contextmanager, nullcontext
from contextvars import ContextVar
import fnmatch
from functools import lru_cache
import hashlib
import itertools
import json
import os
from pathlib import Path, PurePosixPath
import re
import shlex
import shutil
import stat
import subprocess
import sys
import tempfile
import threading
import time
import tomllib
import unittest
from unittest.mock import patch
import zipfile

if os.name == "posix":
    import fcntl
else:
    import msvcrt

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "tools") not in sys.path:
    sys.path.append(str(ROOT / "tools"))
import outer_sources  # noqa: E402  (single repo-path -> outer source/ mapping table)
import package_format as fmt  # noqa: E402

CONTRACT = ROOT / "tests/core/cp_history_required.txt"
BINDING = ROOT / "tests/core/cp_history_binding.tsv"
# Keep the old archive excluded even if a developer restores it locally. The seven r1
# comparison scripts live in tests/ and are sealed by source_digest, but only the
# explicit ORACLE_ONLY cases may use them (C-12/C-25).
EXCLUDED_TOP = frozenset({"legacy"})
R1_ORACLE = "tests/fixtures/097r1"
ORACLE_PATHS = (*sorted(EXCLUDED_TOP), R1_ORACLE)
# D-native corresponding-source inputs; absent paths contribute nothing (stable before/after the T1 merge).
D_NATIVE_INPUTS = ("third_party", "src/d-native/Cargo.lock", "src/d-native/canonical.ld",
                   "src/d-native/schema", "tools/build-d-native.py", "tools/d_native")
SOURCE_ROOTS = ("src", "tools", "toolchain", "tests", "profiles", "packaging",
                "docs/technical/examples", "artifacts/DanpungManager.apk", *D_NATIVE_INPUTS)
BACKEND_ROOTS = ("src", "toolchain/chain", "toolchain/dex_porter", "toolchain/native-features", "toolchain/native-recipes",
                 "toolchain/native-source", "tools/outer_sources.py", "packaging/runtime", "tools/asm_package_rows.py", "tools/build_cp_fingerprints.py",
                 "tools/build_aa_fingerprints.py", "tools/native_audio_formats.py", "tools/package_format.py",
                 "tools/build_neev040.py", "tools/v040_inputs.py",
                 "toolchain/managed/Neev040Apps.java", *D_NATIVE_INPUTS)
# Harness code that may be compiled freely (it is the test, not the product).
HARNESS_ROOTS = ("tests", "docs/technical/examples")
# Build inputs of shipped artifacts besides the sealed backend (manager APK, components, profiles, packaging).
SHIPPED_INPUT_ROOTS = ("toolchain", "packaging", "profiles", "artifacts")
BINDING_COLUMNS = ("variant", "shipped_artifact", "harness_driver", "binding_role", "archive_sha_check")
BINDING_ROLES = frozenset({"SHIPPED_ARTIFACT", "SHIPPED_SOURCE", "CHECKER_SELF", "ORACLE_ONLY"})
# host-rust / host-staticlib: next-wave D-native drivers (cargo/rustc host builds, host static libraries).
HARNESS_DRIVERS = frozenset({"host-java", "host-c", "host-python", "host-mksh", "qemu-arm", "restored-dex",
                             "archive-member", "host-rust", "host-staticlib"})
ARCHIVE_CHECKS = frozenset({"required", "none"})
PORTER_APPS = tuple(fmt.PORTER_APPS)
NATIVE_FEATURES = tuple(feature for _, feature in fmt.NATIVE_TARGETS.values())
UNSHIPPED = "UNSHIPPED_SOURCE_TESTED"
COMPILER_RE = re.compile(r"(?:^|[-/\\])(?:cc|gcc|g\+\+|c\+\+|clang|clang\+\+|clang-cpp|cpp|tcc|zig|javac|ecj|rustc|cargo|"
                         r"cargo-zigbuild|as|ld|ld\.lld|lld|llvm-mc|llvm-as)(?:-\d+(?:\.\d+)*)?(?:\.exe)?$")
JAVA_LAUNCHER_RE = re.compile(r"(?:^|[/\\])javaw?(?:\.exe)?$")
PYTHON_RE = re.compile(r"(?:^|[/\\])python(?:\d+(?:\.\d+)?)?w?(?:\.exe)?$")
JAVAC_MAINS = ("com.sun.tools.javac.Main", "jdk.compiler/com.sun.tools.javac.Main")
# A text program (wrapper script given as CC=...) that itself invokes a compiler.
SCRIPT_COMPILER_RE = re.compile(r"(?:^|[\s/\"'=;&|(`])(?:zig\s+(?:cc|c\+\+|build-\w+|ld\.lld)|(?:[\w.+-]*-)?"
                                r"(?:gcc|g\+\+|clang(?:\+\+)?|tcc|javac|rustc|cargo|ld\.lld|cc|c\+\+)(?:-\d+(?:\.\d+)*)?"
                                r"(?:\.exe)?)(?=[\s\"';&|)`]|$)", re.M)
# Shells and wrappers whose real command sits in their arguments: unwrapped before any verdict.
SHELL_NAMES = frozenset({"sh", "bash", "dash", "mksh", "ksh", "zsh", "ash", "cmd"})
WRAPPER_NAMES = frozenset({"env", "nice", "nohup", "time", "timeout", "stdbuf", "ccache", "sccache", "distcc", "icecc",
                           "exec", "command", "builtin", "setsid", "taskset", "chrt", "ionice", "sudo", "doas", "strace",
                           "ltrace", "eatmydata", "fakeroot", "unbuffer", "xcrun", "busybox"})
WRAPPER_VALUE_OPTS = {"env": {"-u", "--unset"}, "nice": {"-n", "--adjustment"}, "exec": {"-a"},
                      "timeout": {"-s", "--signal", "-k", "--kill-after"}, "ionice": {"-c", "-n", "-p"},
                      "strace": {"-o", "-e", "-p", "-s", "-u", "-E", "-P"}, "ltrace": {"-o", "-e", "-p", "-s", "-u"},
                      "sudo": {"-u", "-g", "-C", "-D", "-h", "-p"}, "stdbuf": {"-i", "-o", "-e"}}
WRAPPER_POSITIONALS = {"timeout": 1, "taskset": 1, "chrt": 1}
# Environment that names a compiler, adds search/class paths, or injects compiler arguments (recorded per spawn).
ENV_COMPILER_VARS = ("CC", "CXX", "CPP", "AS", "LD", "JAVAC", "RUSTC", "CARGO", "HOSTCC", "ZIG", "RUSTC_WRAPPER")
ENV_DIR_VARS = ("CPATH", "C_INCLUDE_PATH", "CPLUS_INCLUDE_PATH", "OBJC_INCLUDE_PATH", "LIBRARY_PATH")
ENV_PATH_VARS = ("CLASSPATH",)
ENV_ARG_VARS = ("JDK_JAVAC_OPTIONS", "JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "RUSTFLAGS",
                "CARGO_BUILD_RUSTFLAGS", "CCC_OVERRIDE_OPTIONS")
ENV_ENCODED_ARG_VARS = ("CARGO_ENCODED_RUSTFLAGS",)
TRACE_ENV_VARS = (*ENV_COMPILER_VARS, *ENV_DIR_VARS, *ENV_PATH_VARS, *ENV_ARG_VARS, *ENV_ENCODED_ARG_VARS)
C_SUFFIXES = (".c", ".h", ".inc", ".S", ".s", ".cc", ".cpp")
# Operands that make any program a compilation (fail-closed: unknown compiler names, wrappers, java -jar ecj.jar).
COMPILE_SOURCE_SUFFIXES = (".c", ".h", ".inc", ".S", ".s", ".cc", ".cpp", ".cxx", ".hpp", ".hh", ".m", ".mm", ".asm",
                           ".java", ".rs")
# Data files that merely end like a C include (smali hook fragments read by the porter, never compiled).
NOT_C_SUFFIXES = (".smali.inc",)
C_LANG_RE = re.compile(r"(?:c|c\+\+|c-header|assembler|assembler-with-cpp|objective-c|cpp-output)")
# Any "..."/<...> token (also \"...\" inside inline asm strings and Windows backslash paths) of a compiled
# text file that names an existing file is an input: #include/#include_next/#import/#embed, in-file #define F "x",
# labelled .incbin/.include.
INCLUDE_TOKEN_RE = re.compile(r'(?=["<]((?:[^"<>\n\\]|\\[^"\n>]){1,400})\\?[">])')
PATH_TOKEN_RE = re.compile(r"[\w.+/\\:~-]+")
# #include MACRO / .incbin MACRO whose value comes from a -D definition on the command line.
MACRO_DIRECTIVE_RE = re.compile(r"(?:#[ \t]*(?:include_next|include|import|embed)|\.(?:incbin|include))[ \t]+"
                                r"([A-Za-z_][A-Za-z0-9_]*)\b")
RUST_MOD_RE = re.compile(r'(?:#\[path\s*=\s*"([^"]+)"\]\s*)?^[ \t]*(?:pub(?:\([^)]*\))?[ \t]+)?mod[ \t]+'
                         r'([A-Za-z_][A-Za-z0-9_]*)[ \t]*;', re.M)
RUST_PATH_ATTR_RE = re.compile(r'#\[path\s*=\s*"([^"]+)"\]')
RUST_INCLUDE_RE = re.compile(r'\binclude(?:_str|_bytes)?!\s*\(\s*"([^"]+)"\s*\)')
CARGO_PATH_RE = re.compile(r'\bpath\s*=\s*"([^"]+)"')
CARGO_BUILD_RE = re.compile(r'\bbuild\s*=\s*"([^"]+)"')
# Native/data compile inputs outside src/** and third_party/** (there every unmapped file is unshipped).
NATIVE_INPUT_SUFFIXES = (".c", ".h", ".inc", ".S", ".s", ".cc", ".cpp", ".rs", ".ld", ".bplist")
# Roles that may legitimately carry the bare 'none' artifact token.
UNBOUND_ROLES = frozenset({"CHECKER_SELF", "ORACLE_ONLY"})
SOURCE_SUFFIXES = (".c", ".h", ".inc", ".S", ".s", ".java", ".cc", ".cpp", ".rs", ".ld", ".jar", ".bplist", ".toml")
# Build scripts whose javac inputs are the shipped DEX/component Java (parsed with ast, never imported).
JAVA_BUILD_SCRIPTS = ("toolchain/chain/dex_stages.py", "toolchain/components/build.py")
# Java those scripts compile only into a classpath (signature stubs): never shipped, so never a test input.
COMPILE_ONLY_JAVA_ROOTS = ("src/kr-cluster-pattern-r2/stubs",)
# Build-tool Java outside src/** (each root is compiled by the named builder); any other Java there is dead.
TOOLCHAIN_JAVA_ROOTS = {
    "toolchain/manager/app/src": "toolchain/manager/build.py",
    "toolchain/chain/porter/src/porter": "toolchain/chain/porter_stage.py",
    "toolchain/chain/JavaSignatureInventory.java": "toolchain/chain/stubs.py",
    "toolchain/chain/SmaliTool.java": "toolchain/chain/common.py",
    "toolchain/managed/Neev040Apps.java": "tools/port_neev040_apps.py",
    "toolchain/managed/example": "toolchain/managed/example.py",
}
# Trees whose every compile input must be exactly shipped (elsewhere the backend/shipped-root rule applies).
REPO_SCOPED_TOPS = ("src", "third_party")
# Repository folders indexed for outside-the-repository copies (judged by their bytes).
CONTENT_TOPS = ("legacy", "src", "third_party", "tests", "tools", "toolchain", "packaging", "profiles", "docs",
                "integrations")
TEXT_LIMIT = 4 << 20


def declared_ids(text):
    """Parse the mandatory first line '# ids=cp01..cp32,f01..f08' into the set of incident ids."""
    first = text.splitlines()[0].strip() if text.strip() else ""
    match = re.fullmatch(r"#\s*ids=((?:(?:cp|f)\d{2,}(?:\.\.(?:cp|f)\d{2,})?)(?:,(?:cp|f)\d{2,}(?:\.\.(?:cp|f)\d{2,})?)*)",
                         first)
    if not match:
        raise ValueError("필수 목록 첫 줄에 '# ids=cp01..cpNN,f01..fNN' 선언이 필요함")
    ids = set()
    for part in match[1].split(","):
        lo, _, hi = part.partition("..")
        hi = hi or lo
        prefix, a = re.fullmatch(r"([a-z]+)(\d+)", lo).groups()
        prefix_hi, b = re.fullmatch(r"([a-z]+)(\d+)", hi).groups()
        if prefix != prefix_hi or int(b) < int(a) or len(a) != len(b):
            raise ValueError(f"잘못된 사건 번호 범위 {part}")
        ids |= {f"{prefix}{i:0{len(a)}}" for i in range(int(a), int(b) + 1)}
    return ids


def contract_ids():
    return declared_ids(CONTRACT.read_text(encoding="utf-8"))


def required(text, ids=None):
    """Return the required variant set; every declared incident id must have at least one variant."""
    ids = declared_ids(text) if ids is None else ids
    rows = [s.strip() for s in text.splitlines() if s.strip() and not s.lstrip().startswith("#")]
    present = {s.split("_", 1)[0] for s in rows}
    if not ids <= present or len(rows) != len(set(rows)) or any(
            not re.fullmatch(r"(?:cp|f)\d{2,}_[a-z0-9_]+", s) for s in rows):
        raise ValueError("필수 사건 번호 누락 또는 변형 이름 중복")
    return set(rows)


def ledger_variants(path):
    text = path.read_text(encoding="utf-8")
    index_path = None
    if path.suffix.lower() == ".md":
        links = re.findall(r"^<!-- required-variants: ([^\n]+?) -->$", text, re.MULTILINE)
        if len(links) != 1:
            raise ValueError("사건 원장에 출고 목록 상대 경로 한 개가 필요함")
        index_path = path.resolve()
        path = path.parent / links[0]
        text = path.read_text(encoding="utf-8")
    variants = required(text, contract_ids())
    refs = re.findall(r"^# index=(.+)$", text, re.MULTILINE)
    if len(refs) != 1:
        raise ValueError("비공개 출고 목록에 사건 원장 경로 한 개가 필요함 (# index=...)")
    index_file = (path.parent / refs[0].strip()).resolve()
    if index_path is not None and index_path != index_file:
        raise ValueError("출고 목록이 지정한 사건 원장과 입력 원장이 다름")
    raw = index_file.read_bytes()
    index = raw.decode("utf-8")
    ids = [s.lower() for s in re.findall(r"^### ((?:CP|F)\d{2,})\b", index, re.MULTILINE)]
    mapped = re.findall(r"^- test=([a-z0-9_]+)$", index, re.MULTILINE)
    if len(ids) != len(set(ids)) or set(ids) != {s.split("_",1)[0] for s in variants}:
        raise ValueError("사건 원장의 새 항목·누락·중복을 출고 목록에서 해결해야 함")
    if len(mapped) != len(set(mapped)) or set(mapped) != variants:
        raise ValueError("사건 원장의 필수 변형과 출고 목록 불일치")
    current = None
    for line in index.splitlines():
        heading = re.match(r"^### ((?:CP|F)\d{2,})\b", line)
        if heading:
            current = heading[1].lower()
        elif line.startswith("- test=") and line[7:].split("_",1)[0] != current:
            raise ValueError("사건 원장에 다른 사건의 시험이 연결됨")
    return variants, hashlib.sha256(raw).hexdigest()


_FILE_DIGESTS = ContextVar("cp_history_file_digests", default=None)


@contextmanager
def _digest_session():
    token = _FILE_DIGESTS.set({})
    try:
        yield
    finally:
        _FILE_DIGESTS.reset(token)


def _file_digest(path, info):
    cache = _FILE_DIGESTS.get()
    if cache is None:
        return hashlib.sha256(path.read_bytes()).digest()
    stamp = (info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns)
    entry = cache.get(path)
    if entry is None or entry[0] != stamp:
        entry = stamp, hashlib.sha256(path.read_bytes()).digest()
        cache[path] = entry
    return entry[1]


def tree_digest(roots, root=None):
    """Deterministic digest of existing files under the given roots (absent roots contribute nothing).

    The top-level legacy/ folder is excluded by its first path component only, so a nested
    src/**/legacy/ directory is still sealed.
    """
    base = Path(root or ROOT)
    h = hashlib.sha256()
    seen = set()
    for name in roots:
        if PurePosixPath(name).parts[:1] and PurePosixPath(name).parts[0] in EXCLUDED_TOP:
            raise ValueError("legacy/ must never be a sealed digest root")
        item = base / name
        if item.is_dir():
            collected = []
            for dirpath, dirnames, filenames in os.walk(item):
                dirnames[:] = [d for d in dirnames if d not in ("__pycache__", "target", ".pytest_cache")]
                for fname in filenames:
                    if not fname.endswith(".pyc"):
                        collected.append(Path(dirpath, fname))
            paths = sorted(collected, key=lambda p: p.relative_to(base).parts)
        else:
            paths = [item]
        for path in paths:
            rel = path.relative_to(base)
            if (rel in seen or rel.parts[0] in EXCLUDED_TOP or path.suffix == ".pyc"
                    or set(rel.parts) & {"__pycache__", "target", ".pytest_cache"}):
                continue
            try:
                info = path.stat()
            except (FileNotFoundError, NotADirectoryError):
                continue
            if stat.S_ISREG(info.st_mode):
                seen.add(rel)
                h.update(rel.as_posix().encode() + b"\0" + _file_digest(path, info))
    return h.hexdigest()


def source_digest(root=None):
    return tree_digest(SOURCE_ROOTS, root)


def backend_roots(root=None):
    base = Path(root or ROOT)
    v040_tools = sorted(p.relative_to(base).as_posix() for p in (base / "tools").glob("port_neev040_*.py"))
    return (*BACKEND_ROOTS, *v040_tools)


def backend_digest(root=None):
    # 변경 이력이나 시험 작성일과 독립적으로 실제 런타임·포터·변환 도구의 바이트를 묶는다.
    return tree_digest(backend_roots(root), root)


def checkout_commit():
    """영수증에 현재 체크아웃의 HEAD를 기록한다. 소스 아카이브에는 Git 정보가 없다."""
    git_path = ROOT / ".git"
    if git_path.exists():
        commands = ["git"]
        if os.name == "posix" and git_path.is_file() and shutil.which("git.exe"):
            commands.append("git.exe")  # Windows 경로를 담은 연결 워크트리의 WSL 빌드
        for command in commands:
            try:
                proc = subprocess.run([command, "rev-parse", "--verify", "HEAD"], cwd=ROOT,
                                      capture_output=True, text=True, timeout=30)
            except FileNotFoundError:
                continue
            if proc.returncode == 0 and re.fullmatch(r"[0-9a-f]{40,64}", proc.stdout.strip()):
                return proc.stdout.strip()
    return None


def verify_backend_source(receipt, digest):
    if receipt.get("backend_sources_sha256") != digest:
        raise ValueError("검증 ZIP의 백엔드 소스와 시험 소스가 다름")


def verify_package_revision(receipt, build, head):
    words = build.split()
    waves = [word[5:] for word in words if word.startswith(b"wave=")]
    if receipt.get("wave") != fmt.WAVE or waves != [fmt.WAVE.encode("ascii")]:
        raise ValueError("후보 ZIP의 BUILD_RECEIPT.json·BUILD wave와 현재 패키지 wave가 다름")
    for key in ("commit", "product_commit", "test_commit"):
        prefix = key.encode("ascii") + b"="
        values = [word[len(prefix):] for word in words if word.startswith(prefix)]
        if not head or receipt.get(key) != head or values != [head.encode("ascii")]:
            raise ValueError(f"후보 ZIP의 BUILD·BUILD_RECEIPT.json {key} 커밋과 실행 체크아웃이 다름")
    return receipt["wave"]


# ---------------------------------------------------------------------------------------------
# C-25 harness binding: every required variant is bound to shipped artifacts, and no active
# variant may compile/#include a source that is not a shipped input (legacy/** or dead source).
# ---------------------------------------------------------------------------------------------

def artifact_token_ok(token, role, alone):
    """One shipped_artifact token; dlib:/dcore: (next-wave D-native) are derived from package_format."""
    kind, _, value = token.partition(":")
    return bool(token == "none" and alone and role in UNBOUND_ROLES
                or kind == "dex" and value in PORTER_APPS
                or kind == "native" and value in NATIVE_FEATURES
                or kind == "pkg" and re.fullmatch(r"[A-Za-z0-9._/-]+", value) and ".." not in value
                or kind == "source" and re.fullmatch(r"(?:native-porter|d-native)/[A-Za-z0-9._/-]+", value)
                and ".." not in value
                # dlib:libDxxx.so -> inner files/lib/<build8>/libDxxx.so (package_format.D_LIB_MEMBER_RE)
                or kind == "dlib" and fmt.D_LIB_MEMBER_RE.fullmatch("files/lib/00000000/" + value)
                # dcore:DCore -> inner bin/DCore (an executable D-native member, package_format.EXECUTABLE_MEMBERS)
                or kind == "dcore" and re.fullmatch(r"D[A-Za-z0-9_]{1,14}", value)
                and "bin/" + value in fmt.EXECUTABLE_MEMBERS)


def load_binding(path=BINDING, needed=None):
    """Parse cp_history_binding.tsv strictly; it must bind every required variant to shipped artifacts.

    A required variant can never be ORACLE_ONLY or carry shipped_artifact 'none' (no self-exemption).
    Rows outside the required list are allowed only as ORACLE_ONLY oracle-diff variants.
    """
    text = Path(path).read_text(encoding="utf-8")
    if "\r" in text or not text.endswith("\n"):
        raise ValueError("결속 원장은 LF 텍스트여야 함")
    lines = [s for s in text.splitlines() if s and not s.startswith("#")]
    if not lines or tuple(lines[0].split("\t")) != BINDING_COLUMNS:
        raise ValueError("결속 원장 머리글은 " + " | ".join(BINDING_COLUMNS))
    binding = {}
    for line in lines[1:]:
        cells = line.split("\t")
        if len(cells) != len(BINDING_COLUMNS):
            raise ValueError(f"결속 원장 열 수 오류: {line[:60]!r}")
        row = dict(zip(BINDING_COLUMNS, cells))
        variant = row["variant"]
        if variant in binding or not re.fullmatch(r"(?:cp|f)\d{2,}_[a-z0-9_]+", variant):
            raise ValueError(f"결속 원장 변형 이름 오류 또는 중복: {variant}")
        if row["binding_role"] not in BINDING_ROLES or row["archive_sha_check"] not in ARCHIVE_CHECKS:
            raise ValueError(f"{variant}: binding_role/archive_sha_check 값 오류")
        drivers = row["harness_driver"].split("+")
        if not drivers or not set(drivers) <= HARNESS_DRIVERS:
            raise ValueError(f"{variant}: harness_driver 값 오류 {row['harness_driver']}")
        artifacts = row["shipped_artifact"].split(";")
        for token in artifacts:
            if not artifact_token_ok(token, row["binding_role"], len(artifacts) == 1):
                raise ValueError(f"{variant}: 출고 산출물 토큰 오류 {token!r}")
        if row["binding_role"] not in UNBOUND_ROLES and "none" in artifacts:
            raise ValueError(f"{variant}: 활성 회귀 변형은 출고 산출물에 결속되어야 함")
        if needed is not None and variant in needed and (
                row["binding_role"] == "ORACLE_ONLY" or "none" in artifacts):
            raise ValueError(f"{variant}: 필수 변형은 ORACLE_ONLY 또는 shipped_artifact=none으로 면제할 수 없음")
        binding[variant] = row
    if needed is not None:
        missing = set(needed) - set(binding)
        extra = sorted(v for v in set(binding) - set(needed) if binding[v]["binding_role"] != "ORACLE_ONLY")
        if missing or extra:
            raise ValueError("결속 원장과 필수 변형 목록 불일치 " + str(sorted(missing)[:6] + extra[:6]))
    return binding


SCOPED_FAST_FLAGS = ("neev040_fast_test", "neev_fast_test", "neev_ax1_fast_test")


def universal_test_receipt(receipt):
    """Universal 실차 시험본은 전체 프로필과 두 세대 DEX 팩을 사용한다."""
    if "universal_test" not in receipt and not (
            receipt.get("package_variant") == "universal" and
            (receipt.get("test_build") or receipt.get("build_tier") == "fast-test")):
        return False
    if (receipt.get("universal_test") is not True or receipt.get("test_build") is not True
            or receipt.get("package_variant") != "universal" or receipt.get("build_tier") != "fast-test"
            or receipt.get("dex_engine") != "dex" or receipt.get("profile") != fmt.OFFICIAL_PROFILES["neev"]
            or any(key in receipt for key in (*SCOPED_FAST_FLAGS, "vehicles", "fast_delta_count"))):
        raise ValueError("Universal 실차 시험 ZIP의 빌드 영수증 불일치")
    return True


def check_universal_build(receipt, build):
    # DCore는 첫 줄만 읽고 payload_sha256은 커밋이 들어가는 BUILD를 제외한다.
    trial = universal_test_receipt(receipt)
    words = build.split()
    if fmt.native_receipt(receipt):
        if build.partition(b"\n")[0].split()[:1] != [fmt.LABEL.encode("ascii")]:
            raise ValueError("Native 후보 ZIP의 BUILD 제품명 불일치")
        fmt.validate_native_build(build, receipt["build_tier"])
        return
    if any(w == b"variant=native" or w.partition(b"=")[0] in (b"native_test", b"native_release") for w in words):
        raise ValueError("다른 후보에 Native 표시가 있습니다")
    if fmt.all_fast_test_receipt(receipt):
        first = build.partition(b"\n")[0].split()
        expected = [b"tier=fast-test", b"variant=fast"]
        for row in (first, words):
            if (row[:1] != [fmt.LABEL.encode("ascii")] or
                    sorted(w for w in row if w.partition(b"=")[0] in
                           (b"tier", b"variant", b"build_tier", b"test_build", b"universal_test")) != expected):
                raise ValueError("전체 Fast 시험본의 BUILD 표시 불일치")
        return
    if not (trial or receipt.get("package_variant") == "universal" or b"variant=universal" in words
            or any(w.partition(b"=")[0] == b"universal_test" for w in words)):
        return
    if not trial and "build_tier" not in receipt and "universal_test" not in receipt and not any(
            w.partition(b"=")[0] in (b"tier", b"universal_test") for w in words):
        return  # 빌드 티어 도입 이전의 보관본
    first = build.partition(b"\n")[0].split()
    expected = [b"variant=universal", b"tier=fast-test", b"universal_test=1"] if trial else [
        b"variant=universal", b"tier=official-release"]
    def tokens(line):
        return sorted(w for w in line if w.partition(b"=")[0] in (
            b"variant", b"tier", b"universal_test", b"test_build", b"build_tier"))
    if (receipt.get("package_variant") != "universal"
            or receipt.get("build_tier") != ("fast-test" if trial else "official-release")
            or tokens(words) != sorted(expected) or tokens(first[1:]) != sorted(expected)
            or (trial and first[:1] != [fmt.LABEL.encode("ascii")])):
        raise ValueError("Universal 후보 ZIP의 BUILD 식별자와 빌드 영수증 불일치")


def archive_inventory(archive):
    """Inner members, NEMESIS patch targets and (when present in legacy ZIPs) verified outer source/ members.

    0.9.7-r3 install ZIPs omit the outer source/ tree (corresponding sources live in the public repository at
    the same version/commit); in that case `sources` is None so binding/source checks validate against the
    repository checkout verified by `backend_sources_sha256`.
    """
    with zipfile.ZipFile(archive) as outer:
        ordered = outer.namelist()
        names = set(ordered)
        if len(names) != len(ordered):
            raise ValueError("후보 ZIP에 중복된 외부 멤버가 있습니다")
        payload = outer.read("packages/danpung.zip")
        sources = {info.filename: outer.read(info) for info in outer.infolist()
                   if info.filename.startswith("source/") and not info.is_dir()}
        receipt = json.loads(outer.read("BUILD_RECEIPT.json")) if "BUILD_RECEIPT.json" in names else {}
    if receipt.get("outer_sources") == 0 or receipt.get("wave") == fmt.WAVE:
        if receipt.get("outer_sources") != 0 or names != fmt.OUTER_INSTALL_MEMBERS:
            raise ValueError("후보 ZIP의 외부 3멤버·outer_sources=0 계약 불일치")
        if hashlib.sha256(payload).hexdigest() != receipt.get("package_sha256"):
            raise ValueError("내부 패키지 SHA-256이 출고 영수증과 다릅니다")
    from io import BytesIO
    with zipfile.ZipFile(BytesIO(payload)) as inner:
        inner_entries = inner.infolist()
        members = set(inner.namelist())
        if len(members) != len(inner_entries):
            raise ValueError("후보 내부 패키지에 중복된 멤버가 있습니다")
        inner_bytes = {info.filename: inner.read(info) for info in inner_entries if not info.is_dir()}
        nemesis = inner_bytes["NEMESIS.data"].decode("utf-8")
        build = inner_bytes.get("BUILD", b"")
    computed_payload_sha = fmt.payload_sha256(inner_bytes)
    if receipt.get("payload_sha256") is not None and receipt.get("payload_sha256") != computed_payload_sha:
        raise ValueError("후보 ZIP의 payload_sha256이 출고 영수증과 다릅니다")
    build_tier = receipt.get("build_tier")
    if build_tier is not None:
        if build_tier not in fmt.BUILD_TIERS:
            raise ValueError(f"후보 ZIP의 build_tier 값이 올바르지 않습니다: {build_tier!r}")
        tier_tokens = [w[5:].decode("ascii", "replace") for w in build.split() if w.startswith(b"tier=")]
        if tier_tokens and (len(tier_tokens) != 1 or tier_tokens[0] != build_tier):
            raise ValueError(f"후보 ZIP의 BUILD tier={tier_tokens!r}과 build_tier={build_tier!r}가 다릅니다")
    check_universal_build(receipt, build)
    if fmt.native_receipt(receipt):
        if (fmt.native_dex_index(inner_bytes) != inner_bytes.get(fmt.DEX_NATIVE_INDEX)
                or any(n.endswith(".lpd") or n.startswith("files/porter") for n in members)):
            raise ValueError("Native 후보 ZIP의 포터, 규칙 또는 델타 구성 불일치")
    elif fmt.DEX_NATIVE_TOOL in members or any(n.startswith("files/dex-native/") or n.endswith(".dnp") for n in members):
        raise ValueError("다른 후보에 Native DEX 포터 또는 규칙이 있습니다")
    shipped = None
    if sources:
        listed = sources.pop("source/SOURCES.sha256", b"").decode("ascii")
        want = "".join(f"{hashlib.sha256(d).hexdigest()}  {n}\n" for n, d in sorted(sources.items()))
        if listed != want:
            raise ValueError("후보 ZIP source/SOURCES.sha256 불일치")
        shipped = {n: hashlib.sha256(d).hexdigest() for n, d in sources.items()}
    return {
        "members": members, "nemesis": nemesis, "sources": shipped,
        "receipt": receipt, "build": build, "payload_sha256": computed_payload_sha,
    }


def check_binding_artifacts(binding, inventory):
    """Every bound artifact must exist in the candidate ZIP (members, patch sections) or repository source table.

    When an install ZIP omits the outer source/ tree (0.9.7-r3+) or when no candidate ZIP is supplied,
    `source:` tokens are verified against the repository's single corresponding-source table (`outer_sources`).
    """
    problems = []
    has_outer_sources = inventory is not None and inventory["sources"] is not None
    generated = None if has_outer_sources else set(outer_sources.outer_source_map())
    for variant, row in sorted(binding.items()):
        for token in row["shipped_artifact"].split(";"):
            kind, _, value = token.partition(":")
            if inventory is None:
                ok = kind != "source" or "source/" + value in generated
            else:
                source_ok = ("source/" + value in inventory["sources"] if has_outer_sources
                             else "source/" + value in generated)
                ok = (token == "none"
                      or kind == "dex" and f"target=/system/app/{value}.odex\n" in inventory["nemesis"]
                      or kind == "native" and f"args=fragment {value}\n" in inventory["nemesis"]
                      or kind == "pkg" and value in inventory["members"]
                      or kind == "source" and source_ok
                      or kind == "dlib" and any((m := fmt.D_LIB_MEMBER_RE.fullmatch(n)) and m.group(2) == value
                                                for n in inventory["members"])
                      or kind == "dcore" and "bin/" + value in inventory["members"])
            if not ok:
                problems.append({"variant": variant, "artifact": token, "reason": "BINDING_ARTIFACT_MISSING"})
    return problems


# ------------------------------------------------------------------ path normalisation (links, case, \\?\)

def _strip_extended(text):
    """Drop Windows extended-length / device prefixes so \\\\?\\C:\\repo compares equal to C:\\repo."""
    for prefix, repl in (("\\\\?\\UNC\\", "\\\\"), ("//?/UNC/", "//"), ("\\\\?\\", ""), ("//?/", ""),
                         ("\\\\.\\", ""), ("//./", "")):
        if text.startswith(prefix):
            return repl + text[len(prefix):]
    return text


def real_path(path, cwd=None):
    text = _strip_extended(os.fsdecode(path))
    if cwd is not None and not os.path.isabs(text):
        text = os.path.join(os.fsdecode(cwd), text)
    return Path(os.path.realpath(text))


@lru_cache(maxsize=16)
def _case_insensitive(base_text):
    """True when the folder holding the repository ignores case (Windows, WSL /mnt/c DrvFs)."""
    if os.name == "nt":
        return True
    base = Path(base_text)
    flipped = base.parent / base.name.swapcase()
    try:
        return flipped.name != base.name and flipped.exists() and os.path.samefile(flipped, base)
    except OSError:
        return False


@contextmanager
def _checker_reads():
    """The checker's own reads (content index) are never attributed to the running test."""
    previous = getattr(_TLS, "busy", False)
    _TLS.busy = True
    try:
        yield
    finally:
        _TLS.busy = previous


def _text_of(path):
    try:
        if Path(path).stat().st_size > TEXT_LIMIT:
            return None
        data = Path(path).read_bytes()
    except OSError:
        return None
    return None if b"\0" in data[:8192] else data.decode("utf-8", errors="replace")


# ------------------------------------------------------------------ child-process and read tracing

_TLS = threading.local()
_TRACE_STACK = []
_AUDIT_INSTALLED = []
SPAWN_EVENTS = frozenset({"subprocess.Popen", "os.system", "os.posix_spawn", "os.spawn", "os.exec"})
READ_EVENTS = frozenset({"open", "os.listdir", "os.scandir"})


def _audit_hook(event, args):
    if not _TRACE_STACK or (event not in SPAWN_EVENTS and event not in READ_EVENTS) or getattr(_TLS, "busy", False):
        return
    _TLS.busy = True
    trace = _TRACE_STACK[-1]
    try:
        trace.audit(event, args)
    except Exception as error:  # never break the traced call; the run fails closed instead
        trace.errors.append(f"{event}: {error!r}")
    finally:
        _TLS.busy = False


def _split_command_line(text):
    """Windows command line (CreateProcess string) -> argv with the CommandLineToArgvW rules that
    subprocess.list2cmdline inverts: 2n backslashes + quote -> n backslashes and a quote toggle, 2n+1 -> n and a
    literal quote, other backslashes literal, whitespace outside quotes separates."""
    argv, current, quoted, has_token, i = [], [], False, False, 0
    while i < len(text):
        char = text[i]
        if char == "\\":
            run = len(text[i:]) - len(text[i:].lstrip("\\"))
            if i + run < len(text) and text[i + run] == '"':
                current.append("\\" * (run // 2))
                if run % 2:
                    current.append('"')
                    i += run + 1
                else:
                    i += run
                has_token = True
                continue
            current.append("\\" * run)
            i += run
            has_token = True
            continue
        if char == '"':
            if quoted and text[i + 1:i + 2] == '"':
                current.append('"')
                i += 2
                continue
            quoted = not quoted
            has_token = True
        elif char in " 	" and not quoted:
            if has_token:
                argv.append("".join(current))
            current, has_token = [], False
        else:
            current.append(char)
            has_token = True
        i += 1
    if has_token:
        argv.append("".join(current))
    return argv


def _decode(value):
    return os.fsdecode(value) if isinstance(value, (bytes, os.PathLike)) else str(value)


class SubprocessTrace:
    """Record every child process and every in-process read of legacy/** while the history suite executes.

    Python audit hooks see subprocess.Popen (any import style, executable=, shell=True), os.system,
    os.posix_spawn, os.spawn* and os.exec*, with the program, argv, working directory and the compiler-relevant
    environment (CC, CPATH, CLASSPATH, JDK_JAVAC_OPTIONS, RUSTFLAGS ...). open/os.listdir/os.scandir of a path that
    resolves into legacy/** (through any symlink or junction) is recorded as a read.
    """

    def __init__(self, root=None):
        self.events, self.reads, self.errors = [], [], []
        self.current = None
        base = os.path.realpath(_strip_extended(str(root or ROOT)))
        self.ci = _case_insensitive(base)
        self.root_key = self._key(base)
        keys = set()
        for oracle in ORACLE_PATHS:
            path = os.path.join(base, *oracle.split("/"))
            keys.add(self._key(path))
            keys.add(self._key(os.path.realpath(path)))
        self.legacy_keys = tuple(sorted(keys))

    def _key(self, text):
        text = os.path.normcase(text)
        return text.casefold() if self.ci else text

    def _under_legacy(self, key):
        return any(key == k or key.startswith(k + os.sep) for k in self.legacy_keys)

    def __enter__(self):
        if not _AUDIT_INSTALLED:
            sys.addaudithook(_audit_hook)
            _AUDIT_INSTALLED.append(True)
        _TRACE_STACK.append(self)
        return self

    def __exit__(self, *exc):
        _TRACE_STACK.remove(self)
        return False

    def audit(self, event, args):
        if event in READ_EVENTS:
            path = args[0] if args else "."
            if (event == "open" and len(args) > 1 and args[1] is None and isinstance(path, (str, bytes))
                    and not os.path.isabs(os.fsdecode(path))):
                return  # os.open(name, dir_fd=...) (e.g. shutil.rmtree): relative to an unknown directory fd
            self._read(event, path)
            return
        record = self._spawn(event, args)
        if record is not None:
            self.events.append(record)

    def _read(self, event, path):
        if path is None or isinstance(path, int):
            return
        raw = _strip_extended(_decode(path))
        text = os.path.abspath(raw)
        hit = self._under_legacy(self._key(text))
        if not hit:
            # Aliases can lack the word "legacy". Ask the Linux VFS for the resolved
            # name in one lookup, including for aliases replaced by another process.
            # O_PATH opens no device or FIFO for I/O and needs no read permission.
            target = None
            if sys.platform.startswith("linux") and hasattr(os, "O_PATH"):
                try:
                    fd = os.open(raw, os.O_PATH)
                    try:
                        target = os.readlink(f"/proc/self/fd/{fd}")
                    finally:
                        os.close(fd)
                except OSError:
                    pass
            # Also resolve missing paths, and preserve Windows junction handling.
            text = target if target is not None else os.path.realpath(raw)
            hit = self._under_legacy(self._key(text))
        if hit:
            self.reads.append({"test": self.current, "path": text, "event": event})

    def _spawn(self, event, args):
        env = None
        if event == "subprocess.Popen":
            executable, argv, cwd, env = args
            argv = _split_command_line(_decode(argv)) if isinstance(argv, (str, bytes)) else [_decode(a) for a in argv]
            _TLS.last_spawn = tuple(argv)
        elif event == "os.posix_spawn":
            executable, argv, env = args
            argv = [_decode(a) for a in argv]
            if tuple(argv) == getattr(_TLS, "last_spawn", None):
                _TLS.last_spawn = None  # the same child subprocess.Popen already recorded
                return None
            cwd = None
        elif event == "os.spawn":
            _, executable, argv, env = args
            argv, cwd = [_decode(a) for a in argv], None
        elif event == "os.exec":
            executable, argv, env = args
            argv, cwd = [_decode(a) for a in argv], None
        else:  # os.system
            command = _decode(args[0])
            executable, cwd = None, None
            argv = ["cmd.exe", "/c", command] if os.name == "nt" else ["/bin/sh", "-c", command]
        source = os.environ if env is None else env
        picked = {}
        for key, value in source.items():
            key = _decode(key)
            if key in TRACE_ENV_VARS:
                picked[key] = _decode(value)
        return {"test": self.current, "argv": argv, "executable": _decode(executable) if executable else None,
                "cwd": _decode(cwd) if cwd else os.getcwd(), "env": picked}


@contextmanager
def _fixture_attribution(trace):
    """setUpClass/setUpModule/tearDown* run outside startTest: attribute their children to the class/module."""
    suite_cls = unittest.suite.TestSuite
    originals = {}

    def wrap(name, label):
        original = getattr(suite_cls, name, None)
        if original is None:
            return
        originals[name] = original

        def wrapper(self, *args):
            test = args[0] if args and isinstance(args[0], unittest.TestCase) else None
            previous = trace.current
            trace.current = (f"{type(test).__module__}.{type(test).__qualname__}.<{label}>" if test is not None
                             else f"<{label}>")
            try:
                return original(self, *args)
            finally:
                trace.current = previous
        setattr(suite_cls, name, wrapper)

    wrap("_handleClassSetUp", "setUpClass")
    wrap("_handleModuleFixture", "setUpModule")
    wrap("_tearDownPreviousClass", "tearDownClass")
    wrap("_handleModuleTearDown", "tearDownModule")
    try:
        yield
    finally:
        for name, original in originals.items():
            setattr(suite_cls, name, original)


# ------------------------------------------------------------------ command normalisation

def program_name(text):
    name = re.split(r"[/\\]", str(text))[-1].lower()
    return name[:-4] if name.endswith(".exe") else name


def _shell_script(name, argv):
    if name == "cmd":
        for i, arg in enumerate(argv[1:], 1):
            if arg.lower() in ("/c", "/k", "/s/c", "/c/s"):
                return " ".join(argv[i + 1:])
        return None
    i = 1
    while i < len(argv):
        arg = argv[i]
        if not arg.startswith(("-", "+")):
            return None  # `mksh script.sh -c x`: options end at the script operand
        if arg == "-c" or re.fullmatch(r"-[a-z]*c[a-z]*", arg):
            return argv[i + 1] if i + 1 < len(argv) else None
        i += 2 if arg in ("-o", "+o") else 1
    return None


def _shell_segments(script, posix=True):
    text = script.replace("\r", "").replace("\n", " ; ")
    lex = shlex.shlex(text, posix=posix, punctuation_chars=";&|()<>")
    lex.whitespace_split, lex.commenters = True, ""
    if not posix:
        lex.escape, lex.quotes = "", '"'
    try:
        tokens = list(lex)
    except ValueError:
        tokens = text.split()
    segments, current = [], []
    for token in tokens:
        if token and set(token) <= set(";&|()"):
            if current:
                segments.append(current)
            current = []
        else:
            current.append(token.strip('"') if not posix else token)
    if current:
        segments.append(current)
    return segments


ASSIGNMENT_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*=.*", re.S)


def _unwrap(name, argv, cwd, env):
    rest, env = list(argv[1:]), dict(env)
    skip = WRAPPER_POSITIONALS.get(name, 0)
    i = 0
    while i < len(rest):
        token = rest[i]
        if name == "env" and token in ("-C", "--chdir") and i + 1 < len(rest):
            cwd = str(Path(cwd, rest[i + 1]))
            i += 2
            continue
        if name == "env" and token in ("-S", "--split-string") and i + 1 < len(rest):
            rest[i:i + 2] = shlex.split(rest[i + 1])
            continue
        if token == "--":
            i += 1
            break
        if token.startswith("-"):
            i += 2 if token in WRAPPER_VALUE_OPTS.get(name, ()) else 1
            continue
        if name in ("env", "sudo", "doas") and ASSIGNMENT_RE.fullmatch(token):
            key, _, value = token.partition("=")
            env[key] = value
            i += 1
            continue
        if skip:
            skip -= 1
            i += 1
            continue
        break
    return rest[i:], cwd, env


def expand_event(event, _depth=0):
    """One recorded spawn -> the real commands it runs (shell -c scripts split, cd followed, wrappers removed)."""
    argv = [str(a) for a in event.get("argv") or []]
    cwd = str(event.get("cwd") or os.getcwd())
    env = dict(event.get("env") or {})
    if event.get("executable"):
        argv = [str(event["executable"]), *argv[1:]]  # executable= decides what runs, not the argv[0] label
    out = []
    while argv and _depth < 8:
        name = program_name(argv[0])
        if name == "unshare":
            from cp_history_workers import LOOPBACK_PREFIX
            if tuple(argv[1:len(LOOPBACK_PREFIX)]) == LOOPBACK_PREFIX[1:]:
                argv = argv[len(LOOPBACK_PREFIX):]
                continue
        if name in SHELL_NAMES:
            script = _shell_script(name, argv)
            if script is None:
                break
            for segment in _shell_segments(script, posix=name != "cmd"):
                local = dict(env)
                while segment and ASSIGNMENT_RE.fullmatch(segment[0]):
                    key, _, value = segment.pop(0).partition("=")
                    local[key] = value
                if not segment:
                    env = local
                elif segment[0] == "cd":
                    cwd = str(Path(cwd, segment[1])) if len(segment) > 1 and segment[1] != "-" else cwd
                elif segment[0] in ("export", "set", "setenv"):
                    for item in segment[1:]:
                        if ASSIGNMENT_RE.fullmatch(item):
                            key, _, value = item.partition("=")
                            env[key] = value
                else:
                    out += expand_event({"test": event.get("test"), "argv": segment, "cwd": cwd, "env": local},
                                        _depth + 1)
            return out
        if name in WRAPPER_NAMES:
            argv, cwd, env = _unwrap(name, argv, cwd, env)
            continue
        break
    return [{"test": event.get("test"), "argv": argv, "cwd": cwd, "env": env}] if argv else []


# ------------------------------------------------------------------ compiler recognition and inputs

@lru_cache(maxsize=1024)
def _script_invokes_compiler(path, mtime, size):
    if size > 262144:
        return False
    text = _text_of(path)
    return bool(text and SCRIPT_COMPILER_RE.search(text))


def _env_value(env, key):
    if env and key in env:
        return env[key]
    return os.environ.get(key)


def _compiler_program(program, env=None):
    """argv[0] is a compiler by its resolved name, by CC/JAVAC/... equality, or as a wrapper script calling one."""
    named = set()
    for key in ENV_COMPILER_VARS:
        value = _env_value(env, key)
        if value:
            try:
                first = shlex.split(value)[0]
            except (ValueError, IndexError):
                continue
            named |= {first, program_name(first), os.path.realpath(shutil.which(first) or first)}
    resolved = program if re.search(r"[/\\]", program) else (shutil.which(program) or program)
    real = os.path.realpath(resolved)
    if program in named or real in named or COMPILER_RE.search(real.replace("\\", "/")):
        return True
    try:
        info = os.stat(real)
    except OSError:
        return False
    return stat.S_ISREG(info.st_mode) and _script_invokes_compiler(real, info.st_mtime_ns, info.st_size)


def is_compiling(argv, env=None):
    """Compilers, assemblers, linkers, javac/java-javac, rustc/cargo, wrappers and any program fed source files.

    Fail-closed: whatever the program is called, an operand with a source suffix (or -x <C language>) makes it a
    compilation, so a renamed compiler, ccache/distcc/tcc or `java -jar ecj.jar` cannot slip through.
    """
    if not argv:
        return False
    head = argv[0].replace("\\", "/")
    if COMPILER_RE.search(head) or _compiler_program(argv[0], env):
        return True
    if JAVA_LAUNCHER_RE.search(head) and any(a in JAVAC_MAINS or a.partition("=")[2] in JAVAC_MAINS
                                             for a in argv[1:]):
        return True
    for i, arg in enumerate(argv[1:], 1):
        if arg == "-x" and i + 1 < len(argv) and C_LANG_RE.fullmatch(argv[i + 1]):
            return True
        if arg.startswith("-x") and C_LANG_RE.fullmatch(arg[2:]):
            return True
        if not arg.startswith("-") and arg.endswith(COMPILE_SOURCE_SUFFIXES) and not arg.endswith(NOT_C_SUFFIXES):
            return True
    return False


def compile_kind(argv):
    head, name = argv[0].replace("\\", "/"), program_name(argv[0])
    operands = [a for a in argv[1:] if not a.startswith("-")]
    if "javac" in name or "ecj" in name or JAVA_LAUNCHER_RE.search(head) or any(a.endswith(".java") for a in operands):
        return "java"
    if name.startswith(("rustc", "cargo")) or any(a.endswith(".rs") for a in operands):
        return "rust"
    return "c"


def _clean_define(value):
    value = value.strip()
    return value[1:-1] if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'" else value


DIR_FLAGS = {"-I", "-isystem", "-iquote", "-idirafter", "-iprefix", "-iwithprefix", "-iwithprefixbefore", "-isysroot",
             "--sysroot", "-L", "-B", "-F", "-sourcepath", "--source-path", "--include-directory",
             "--include-directory-after", "--embed-dir", "-embed-dir"}
ATTACHED_DIR_RE = re.compile(r"(?:--include-directory-after=|--include-directory=|--embed-dir=|-embed-dir=|--sysroot=|"
                             r"-isysroot|-iwithprefixbefore|-iwithprefix|-iprefix|-isystem|-iquote|-idirafter|"
                             r"-I|-L|-B)(.+)")
FILE_FLAGS = {"-include", "-imacros", "--include", "--imacros", "-include-pch", "-T", "--script"}
ATTACHED_FILE_RE = re.compile(r"(?:--include=|--imacros=|--script=|-include-pch|-include|-imacros|-T)(.+)")
PATH_LIST_FLAGS = {"-cp", "-classpath", "--class-path", "--module-path", "-p", "-processorpath", "--processor-path",
                   "-bootclasspath", "-extdirs", "--upgrade-module-path", "--extern"}
# Only true outputs drop their operand. Every other value-taking flag (whose arity differs between cc, javac,
# rustc and ld: cc -s/-C/-W are boolean) keeps a path-like operand as an input (fail-closed).
OUTPUT_FLAGS = {"-o", "-d", "-MF", "-MT", "-MQ", "--MD", "--out-dir"}
VALUE_FLAGS = {"-s", "-h", "--target", "-target", "--crate-name", "--crate-type", "--edition", "--cfg", "-C", "-A",
               "-W", "--manifest-path", "-x", "--release", "-source", "-encoding", "--defsym", "-e", "--entry", "-m",
               "--patch-module"}
SPLICE_NEXT = {"-Xassembler", "-Xpreprocessor", "-Xlinker", "-Xclang"}


def _split_args(text):
    try:
        return shlex.split(text, posix=os.name != "nt")
    except ValueError:
        return text.split()


def parse_compile_argv(argv, cwd):
    """Split a compiler/javac/rustc argv into input files, search dirs, other paths and -D definitions."""
    files, dirs, others, defines = [], [], [], {}
    path_like = lambda v: "/" in v or "\\" in v or v.endswith(SOURCE_SUFFIXES)  # noqa: E731
    items = list(argv[1:])
    seen_rsp = set()
    zig_subcmds = {"cc", "c++", "ld.lld", "ar", "ranlib", "objcopy", "build-exe", "build-lib", "build-obj"}
    is_zig = bool(argv) and program_name(argv[0]) == "zig"
    i = 0
    while i < len(items):
        arg = items[i]
        nxt = items[i + 1] if i + 1 < len(items) else None
        if arg.startswith("@") and len(arg) > 1:
            path = Path(cwd, arg[1:])
            key = os.path.realpath(path)
            if path.is_file() and key not in seen_rsp:
                seen_rsp.add(key)
                items[i + 1:i + 1] = [a.strip('"') for a in _split_args(path.read_text(encoding="utf-8",
                                                                                     errors="replace"))]
            i += 1
            continue
        comma = re.fullmatch(r"-W[apl],(.+)", arg, re.S)
        if comma:  # -Wa,-I,dir / -Wp,-include,x / -Wl,-T,script: the tool sees these as its own arguments
            items[i:i + 1] = comma[1].split(",")
            continue
        if arg in SPLICE_NEXT:
            i += 1
            continue
        link = re.fullmatch(r"-Clink-args?=(.+)", arg, re.S)
        if link:
            items[i:i + 1] = link[1].split()
            continue
        if arg in ("-D", "--define-macro") and nxt is not None:
            name, _, value = nxt.partition("=")
            defines[name] = _clean_define(value)
        elif arg in DIR_FLAGS and nxt is not None:
            dirs += [d for d in (nxt.split(os.pathsep) if arg in ("-sourcepath", "--source-path") else [nxt]) if d]
        elif arg in FILE_FLAGS and nxt is not None:
            files.append(nxt)
        elif arg in PATH_LIST_FLAGS and nxt is not None:
            others += [p.split("=", 1)[-1] for p in nxt.split(os.pathsep) if p]
        elif arg in VALUE_FLAGS and nxt is not None and path_like(nxt):
            files.append(nxt)  # a source hidden behind a boolean flag (cc -s x.c)
        if (arg in DIR_FLAGS | FILE_FLAGS | PATH_LIST_FLAGS | OUTPUT_FLAGS | VALUE_FLAGS | {"-D", "--define-macro"}
                and nxt is not None):
            i += 2
            continue
        if arg.startswith("-") and "=" in arg:
            opt, _, val = arg.partition("=")
            if opt in DIR_FLAGS and val:
                dirs += [d for d in (val.split(os.pathsep) if opt in ("-sourcepath", "--source-path") else [val]) if d]
                i += 1
                continue
            if opt in FILE_FLAGS and val:
                files.append(val)
                i += 1
                continue
            if opt in PATH_LIST_FLAGS and val:
                others += [p.split("=", 1)[-1] for p in val.split(os.pathsep) if p]
                i += 1
                continue
        attached_dir = ATTACHED_DIR_RE.fullmatch(arg)
        attached_file = ATTACHED_FILE_RE.fullmatch(arg)
        if arg.startswith(("-D", "--define-macro=")) and len(arg) > 2:
            body = arg[len("--define-macro="):] if arg.startswith("--define-macro=") else arg[2:]
            name, _, value = body.partition("=")
            defines[name] = _clean_define(value)
        elif attached_file and not re.fullmatch(r"-T(?:text|data|bss)(?:-segment)?(?:=.*)?", arg):
            files.append(attached_file[1].lstrip("="))
        elif attached_dir:
            dirs.append(attached_dir[1].split("=", 1)[-1] if arg.startswith("-L") else attached_dir[1])
        elif arg.startswith("--manifest-path="):
            others.append(arg.split("=", 1)[1])
        elif not arg.startswith("-") and not (is_zig and i == 0 and arg in zig_subcmds) and (
                arg.endswith(SOURCE_SUFFIXES) or "/" in arg or "\\" in arg or Path(cwd, arg).is_file()):
            files.append(arg)
        i += 1
    absolute = lambda seq: [Path(cwd, p) for p in seq if p]  # noqa: E731
    return {"files": absolute(files), "dirs": absolute(dirs), "others": absolute(others), "defines": defines}


def _first(base_dirs, name, cache=None):
    key = (tuple(map(str, base_dirs)), name)
    if cache is not None and key in cache:
        return cache[key]
    found = None
    for base in base_dirs:
        target = Path(base, name)
        if target.is_file():
            found = target
            break
    if cache is not None:
        cache[key] = found
    return found


def include_closure(paths, include_dirs, defines=None, cwd=None, cache=None):
    """Every file reachable from compiled text inputs.

    Inside each compiled text file every "..."/<...> path token that names an existing file (searched in the file's
    directory, the working directory and the search directories) is an input: #include/#include_next/#import/#embed,
    in-file #define F "x", .incbin/.include anywhere on a line (labels, ';' or inline asm strings). #include MACRO /
    .incbin MACRO also use the -D definitions. Over-approximation is deliberate (fail-closed).
    """
    defines = defines or {}
    seen = {}
    queue = [Path(p) for p in paths]
    while queue:
        path = Path(os.path.abspath(queue.pop()))
        if path in seen or not path.is_file():
            continue
        seen[path] = None
        if path.suffix in (".java", ".class", ".jar", ".rs"):
            continue
        text = _text_of(path)
        if text is None:
            continue
        bases = [path.parent, *([Path(cwd)] if cwd else []), *include_dirs]
        names = {t.strip() for t in INCLUDE_TOKEN_RE.findall(text)}
        names = {t for t in names if PATH_TOKEN_RE.fullmatch(t) and any(c in t for c in "./\\")}
        for macro in MACRO_DIRECTIVE_RE.findall(text):
            value = defines.get(macro, "")
            if value:
                names.add(value.strip("<>\""))
        for name in sorted(names):
            found = _first(bases, name, cache)
            if found is None and "\\" in name:
                found = _first(bases, name.replace("\\\\", "/").replace("\\", "/"), cache)
            if found is not None and Path(os.path.abspath(found)) not in seen:
                queue.append(found)
    return sorted(seen)


def rust_closure(paths):
    """Rust module tree of the compiled crate roots: `mod x;` (incl. #[path]) and include!/include_str!/_bytes!."""
    seen, queue = set(), [Path(p) for p in paths if str(p).endswith(".rs")]
    while queue:
        path = Path(os.path.abspath(queue.pop()))
        if path in seen or not path.is_file():
            continue
        seen.add(path)
        text = path.read_text(encoding="utf-8", errors="replace")
        base = path.parent if path.name in ("lib.rs", "main.rs", "mod.rs") else path.parent / path.stem
        for attr, name in RUST_MOD_RE.findall(text):
            if attr:
                queue.append(path.parent / attr)
            else:
                queue += [base / f"{name}.rs", base / name / "mod.rs"]
        for attr in RUST_PATH_ATTR_RE.findall(text):
            queue.append(path.parent / attr)
        for rel in RUST_INCLUDE_RE.findall(text):
            target = Path(os.path.abspath(path.parent / rel))
            if rel.endswith(".rs"):
                queue.append(target)
            else:
                seen.add(target)
    return sorted(seen)


def _cargo_manifest_refs(path):
    """Paths referenced by a Cargo.toml: path dependencies, custom lib/bin/build scripts, workspace members."""
    text = path.read_text(encoding="utf-8", errors="replace")
    refs = [path.parent / dep for dep in CARGO_PATH_RE.findall(text)]
    refs += [path.parent / script for script in CARGO_BUILD_RE.findall(text)]
    try:
        doc = tomllib.loads(text)
    except (ValueError, tomllib.TOMLDecodeError):
        return refs
    members = doc.get("workspace", {}).get("members", ()) if isinstance(doc.get("workspace"), dict) else ()
    for member in members:
        if not isinstance(member, str):
            continue
        if any(ch in member for ch in "*?["):
            refs.extend(path.parent.glob(member))
        else:
            refs.append(path.parent / member)
    build = doc.get("package", {}).get("build") if isinstance(doc.get("package"), dict) else None
    if isinstance(build, str):
        refs.append(path.parent / build)
    return refs


def cargo_inputs(argv, cwd):
    """Every file of the cargo workspace/crate the command builds, plus its path dependencies (recursively)."""
    base_cwd = Path(cwd)
    manifest = None
    i = 1
    while i < len(argv):
        arg = argv[i]
        if arg == "-C" and i + 1 < len(argv):
            base_cwd = Path(base_cwd, argv[i + 1])
            i += 2
            continue
        if arg.startswith("-C") and len(arg) > 2:
            base_cwd = Path(base_cwd, arg[2:])
            i += 1
            continue
        if arg == "--manifest-path" and i + 1 < len(argv):
            manifest = Path(base_cwd, argv[i + 1])
            i += 2
            continue
        if arg.startswith("--manifest-path="):
            manifest = Path(base_cwd, arg.split("=", 1)[1])
        i += 1
    if manifest is None:
        manifest = next((d / "Cargo.toml" for d in (base_cwd, *base_cwd.parents) if (d / "Cargo.toml").is_file()), None)
    if manifest is None:
        return []
    top = Path(os.path.abspath(manifest)).parent
    for parent in top.parents:
        candidate = parent / "Cargo.toml"
        if candidate.is_file() and "[workspace]" in candidate.read_text(encoding="utf-8", errors="replace"):
            top = parent
            break
    out, queue, done = [], [top], set()
    while queue:
        entry = Path(os.path.abspath(queue.pop()))
        if entry in done:
            continue
        if entry.is_file():
            done.add(entry)
            out.append(entry)
            continue
        if not entry.is_dir():
            continue
        done.add(entry)
        for dirpath, dirnames, filenames in os.walk(entry):
            dirnames[:] = sorted(d for d in dirnames if d not in ("target", ".git"))
            for fname in sorted(filenames):
                path = Path(dirpath, fname)
                out.append(path)
                if fname == "Cargo.toml":
                    queue += _cargo_manifest_refs(path)
    # include!/include_bytes!/#[path] may reach outside the crate directories (e.g. ../../legacy/...).
    return list(dict.fromkeys([*out, *rust_closure([p for p in out if p.suffix == ".rs"])]))


def _env_inputs(env):
    """(extra argv tokens, search dirs, class/library path entries) injected through the environment."""
    tokens, dirs, paths = [], [], []
    env = env or {}
    for key in ENV_ARG_VARS:
        if env.get(key):
            tokens += [t.lstrip("+") for t in _split_args(env[key])]
    for key in ENV_ENCODED_ARG_VARS:
        if env.get(key):
            tokens += [t for t in env[key].split("\x1f") if t]
    for key in ENV_DIR_VARS:
        dirs += [d for d in env.get(key, "").split(os.pathsep) if d]
    for key in ENV_PATH_VARS:
        paths += [d for d in env.get(key, "").split(os.pathsep) if d]
    return tokens, dirs, paths


def compile_inputs(argv, cwd, env=None, cache=None):
    """Every path a compiling command can read (direct inputs + include/module closures + environment)."""
    tokens, env_dirs, env_paths = _env_inputs(env)
    extra = parse_compile_argv(["env", *tokens], cwd)
    if program_name(argv[0]).startswith("cargo"):
        crate = cargo_inputs(argv, cwd)
        return list(dict.fromkeys([*crate, *extra["files"], *extra["dirs"], *extra["others"],
                                   *(Path(cwd, d) for d in env_dirs + env_paths)]))
    parsed = parse_compile_argv([*argv, *tokens], cwd)
    parsed["dirs"] += [Path(cwd, d) for d in env_dirs]
    parsed["others"] += [Path(cwd, p) for p in env_paths]
    dirs = [d for d in parsed["dirs"] if d.is_dir()] + [p for p in parsed["others"] if p.is_dir()]
    direct = [*parsed["files"], *parsed["dirs"], *parsed["others"]]
    roots = [*parsed["files"], *(p for p in parsed["others"] if p.is_file())]
    for value in parsed["defines"].values():  # -DVSPI_FILE="path": a file named by a definition is an input
        if value and PATH_TOKEN_RE.fullmatch(value.strip("<>")) and any(c in value for c in "./\\"):
            target = _first([Path(cwd), *dirs], value.strip("<>"), cache)
            if target is None and "\\" in value:
                target = _first([Path(cwd), *dirs], value.strip("<>").replace("\\\\", "/").replace("\\", "/"), cache)
            if target is not None:
                roots.append(target)
    closure = include_closure(roots, dirs, parsed["defines"], cwd, cache)
    if compile_kind(argv) == "java":
        # javac reads any .java under its source/class path implicitly; outside the repository each is judged by bytes.
        for folder in dirs:
            if not str(real_path(folder)).startswith(str(real_path(ROOT))):
                closure += list(itertools.islice((p for p in folder.rglob("*.java") if p.is_file()), 5000))
    return list(dict.fromkeys([*direct, *closure, *rust_closure(parsed["files"])]))


# ------------------------------------------------------------------ shipped Java (DEX chain + components)

def _java_globs_in(source):
    """(repo dir or file, 'glob'|'rglob'|'file', pattern) the build script passes to javac (static ast)."""
    tree = ast.parse(source)

    def evaluate(node, env):
        if isinstance(node, ast.Name):
            return set(env.get(node.id, ()))
        if (isinstance(node, ast.BinOp) and isinstance(node.op, ast.Div)
                and isinstance(node.right, ast.Constant) and isinstance(node.right.value, str)):
            return {str(PurePosixPath(left, node.right.value)) if left else node.right.value
                    for left in evaluate(node.left, env)}
        return set()

    def assignments(body, env):
        for _ in range(3):
            for node in body:
                for sub in ast.walk(node) if not isinstance(node, (ast.FunctionDef, ast.ClassDef)) else ():
                    if (isinstance(sub, ast.Assign) and len(sub.targets) == 1
                            and isinstance(sub.targets[0], ast.Name)):
                        value = evaluate(sub.value, env)
                        if value:
                            env[sub.targets[0].id] = env.get(sub.targets[0].id, set()) | value
        return env

    module_env = assignments(tree.body, {"ROOT": {""}})
    functions = [f for f in ast.walk(tree) if isinstance(f, ast.FunctionDef)]
    envs = {f.name: assignments(f.body, dict(module_env)) for f in functions}
    found, param_globs = set(), {}
    for func in functions:
        env, params = envs[func.name], [a.arg for a in func.args.args]
        for node in ast.walk(func):
            if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
                    and node.func.attr in ("glob", "rglob") and node.args
                    and isinstance(node.args[0], ast.Constant) and str(node.args[0].value).endswith(".java")):
                base = node.func.value
                if isinstance(base, ast.Name) and base.id in params and base.id not in env:
                    param_globs.setdefault(func.name, []).append(
                        (params.index(base.id), node.func.attr, node.args[0].value))
                for value in evaluate(base, env):
                    found.add((value, node.func.attr, node.args[0].value))
            elif isinstance(node, ast.BinOp):
                found |= {(v, "file", None) for v in evaluate(node, env) if v.endswith(".java")}
    for func in functions:
        for node in ast.walk(func):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id in param_globs:
                for index, kind, pattern in param_globs[node.func.id]:
                    if index < len(node.args):
                        found |= {(v, kind, pattern) for v in evaluate(node.args[index], envs[func.name])}
    return found


@lru_cache(maxsize=1)
def shipped_java_inputs():
    """Java the release chain compiles into shipped DEX/components, derived from the build scripts' code."""
    found = set()
    for rel in JAVA_BUILD_SCRIPTS:
        found |= _java_globs_in((ROOT / rel).read_text(encoding="utf-8"))
    return frozenset((base, kind, pattern) for base, kind, pattern in found
                     if base.split("/", 1)[0] in REPO_SCOPED_TOPS
                     and not any(base == c or base.startswith(c + "/") for c in COMPILE_ONLY_JAVA_ROOTS))


def is_shipped_java(rel):
    path = PurePosixPath(rel)
    for base, kind, pattern in shipped_java_inputs():
        if (kind == "file" and rel == base
                or kind == "glob" and str(path.parent) == base and fnmatch.fnmatchcase(path.name, pattern)
                or kind == "rglob" and rel.startswith(base + "/") and fnmatch.fnmatchcase(path.name, pattern)):
            return True
    return False


def is_toolchain_java(rel):
    return any(rel == base or rel.startswith(base + "/") for base in TOOLCHAIN_JAVA_ROOTS)


def _shipped_dir(rel):
    """A src/** or third_party/** directory that only holds shipped inputs (valid -I/-sourcepath root)."""
    if rel in outer_sources.source_dirs() or any(rel.startswith(top + "/") for top in outer_sources.D_NATIVE_ROOTS):
        return True
    for base, kind, _ in shipped_java_inputs():
        if kind == "glob" and rel == base or kind == "rglob" and (rel == base or rel.startswith(base + "/")):
            return True
    return False


def _file_sha(path):
    try:
        return hashlib.sha256(Path(path).read_bytes()).hexdigest()
    except OSError:
        return None


class Judge:
    """Exact repository-relative verdicts plus byte verdicts for copies outside the repository (C-25)."""

    def __init__(self, root=None, shipped_sources=None):
        self.base = real_path(root or ROOT)
        self.shipped = shipped_sources
        self.ci = _case_insensitive(str(self.base))
        self._listing = {}
        self._sizes = None
        self._sha = {}
        self._backend = None

    # -- repository-relative path with the on-disk case (WSL /mnt/c ignores case, LEGACY/ is legacy/)
    def rel(self, target):
        try:
            rel = target.relative_to(self.base)
        except ValueError:
            if not self.ci:
                return None
            t, b = os.path.normcase(str(target)).casefold(), os.path.normcase(str(self.base)).casefold()
            if t != b and not t.startswith(b.rstrip(os.sep) + os.sep):
                return None
            rel = Path(str(target)[len(str(self.base)):].lstrip("\\/"))
        parts = list(rel.parts)
        if self.ci:
            current = self.base
            for i, part in enumerate(parts):
                if current not in self._listing:
                    try:
                        self._listing[current] = os.listdir(current)
                    except OSError:
                        self._listing[current] = []
                names = self._listing[current]
                if part not in names:
                    same = [n for n in names if n.casefold() == part.casefold()]
                    part = parts[i] = same[0] if len(same) == 1 else part
                current = current / part
        return PurePosixPath(*parts) if parts else PurePosixPath()

    def backend(self):
        if self._backend is None:
            self._backend = backend_roots(self.base)
        return self._backend

    def classify(self, path, cwd=None):
        target = real_path(path, cwd)
        rel = self.rel(target)
        if rel is None:
            return self.content_verdict(target)
        return self.classify_rel(rel, target)

    def classify_rel(self, rel, target):
        """None for allowed inputs, else 'legacy' or 'unshipped'."""
        parts = rel.parts
        if not parts:
            return "unshipped"  # the repository root as a search/class path reaches every dead file
        posix = rel.as_posix()
        folded = posix.casefold()
        if any(folded == key or folded.startswith(key + "/") for key in ORACLE_PATHS):
            return "legacy"
        if not target.exists() and not posix.endswith((*COMPILE_SOURCE_SUFFIXES, *NATIVE_INPUT_SUFFIXES)):
            return None  # a flag value or output name that names no file and no source cannot be read
        within = lambda roots: any(posix == r or posix.startswith(r + "/") for r in roots)  # noqa: E731
        if within(HARNESS_ROOTS):
            return None
        scoped = parts[0] in REPO_SCOPED_TOPS
        if target.is_dir():
            if scoped:
                return None if _shipped_dir(posix) else "unshipped"
            return None if within((*self.backend(), *SHIPPED_INPUT_ROOTS)) else "unshipped"
        if posix.endswith(".java"):
            if scoped and not is_shipped_java(posix) or not scoped and not is_toolchain_java(posix):
                return "unshipped"
        members = outer_sources.members_for(posix)
        if members:
            if self.shipped is None:
                return None if outer_sources.in_default_set(posix) else "unshipped"
            present = [m for m in members if m in self.shipped]
            digest = _file_sha(target)
            if not present or any(self.shipped[m] != digest for m in present):
                return "unshipped"  # absent from, or different from, the corresponding source shipped in the ZIP
            return None
        if scoped:
            # src/** and third_party/**: whatever the suffix, only shipped Java or an exactly mapped source.
            return None if posix.endswith(".java") else "unshipped"
        if posix.endswith(NATIVE_INPUT_SUFFIXES):
            return "unshipped"
        return None if within((*self.backend(), *SHIPPED_INPUT_ROOTS)) else "unshipped"

    # -- copies outside the repository are the file whose bytes they carry
    def _index(self):
        if self._sizes is None:
            sizes = {}
            with _checker_reads():
                for top in CONTENT_TOPS:
                    folder = self.base / top
                    if not folder.is_dir():
                        continue
                    for dirpath, dirnames, filenames in os.walk(folder):
                        dirnames[:] = [d for d in dirnames if d not in ("__pycache__", "target", ".git", ".pytest_cache")]
                        for name in filenames:
                            path = Path(dirpath, name)
                            try:
                                size = path.stat().st_size
                            except OSError:
                                continue
                            if size:
                                sizes.setdefault(size, []).append(path)
            self._sizes = sizes
        return self._sizes

    def _digest(self, path):
        if path not in self._sha:
            with _checker_reads():
                self._sha[path] = _file_sha(path)
        return self._sha[path]

    def content_verdict(self, target):
        """Outside the repository: allowed if the bytes equal an allowed repository file; legacy if they exist only
        under legacy/**; otherwise unshipped (a dead or unmapped repository file). Bytes that match nothing
        (generated fixtures, ZIP members) are allowed."""
        try:
            if not target.is_file():
                return None
            size = target.stat().st_size
        except OSError:
            return None
        candidates = self._index().get(size) if size else None
        if not candidates:
            return None
        digest = self._digest(target)
        verdicts = set()
        for path in candidates:
            if self._digest(path) == digest:
                verdicts.add(self.classify_rel(PurePosixPath(*path.relative_to(self.base).parts), path))
        if not verdicts or None in verdicts:
            return None
        # legacy only when the bytes exist nowhere but legacy/**: a copy of a live (if unshipped) repository file,
        # read by a non-compiler, is that live file and no oracle read.
        return "legacy" if verdicts == {"legacy"} else "unshipped"


def classify_path(path, root=None, shipped_sources=None):
    """Return None for allowed inputs, else 'legacy' or 'unshipped' (exact repository-relative decision).

    Both sides are fully resolved (symlinks, junctions, \\\\?\\ prefixes) and compared with the on-disk case, so a
    temp link into legacy/** or LEGACY/ on a case-insensitive mount is still legacy. With a candidate ZIP
    (shipped_sources = {source/ member: sha256}) a file the single mapping table ships under source/ is allowed only
    when that exact member exists with the same SHA-256. In src/** and third_party/** every other file (any suffix)
    except shipped DEX-chain/component Java is unshipped. Outside the repository a file is judged by its bytes.
    """
    return Judge(root, shipped_sources).classify(path)


def static_legacy_refs(source):
    """Map test-method name (or '*' for module/helper scope) to legacy/ path literals in the module."""
    refs = {}
    tree = ast.parse(source)
    owner = {}
    for node in ast.walk(tree):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name.startswith("test_"):
            for sub in ast.walk(node):
                owner[id(sub)] = node.name[5:].lower()
    words = {w.casefold() for w in ORACLE_PATHS}
    top = "|".join(r"[/\\]".join(map(re.escape, path.split("/"))) for path in ORACLE_PATHS)
    # "legacy/x", "./legacy/x", "../../legacy/", "src/../legacy/x", f"{ROOT}/legacy/x", str(ROOT) + "/legacy"
    literal = re.compile(r"(?:^|[/\\])(?:%s)[/\\]|[/\\](?:%s)$" % (top, top), re.I)

    def is_word(node):
        return (isinstance(node, ast.Constant) and isinstance(node.value, str)
                and node.value.strip("/\\").casefold() in words)

    def repo_anchored(node):
        # ROOT / REPO / Path(__file__).parents[n]: a repository-relative base (a temp dir / "legacy" is not).
        return any(isinstance(n, ast.Name) and n.id in ("ROOT", "REPO", "REPO_ROOT", "__file__")
                   or isinstance(n, ast.Attribute) and n.attr in ("parents", "parent") for n in ast.walk(node))

    path_calls = ("join", "joinpath", "Path", "PurePath", "PurePosixPath", "PureWindowsPath", "PosixPath",
                  "WindowsPath")
    for node in ast.walk(tree):
        hit = None
        if isinstance(node, ast.Constant) and isinstance(node.value, str) and literal.search(node.value):
            hit = node.value
        elif (isinstance(node, ast.BinOp) and isinstance(node.op, (ast.Div, ast.Add)) and is_word(node.right)
              and repo_anchored(node.left)):
            hit = node.right.value.strip("/\\") + "/"
        elif isinstance(node, ast.Call):
            func = node.func
            name = func.attr if isinstance(func, ast.Attribute) else func.id if isinstance(func, ast.Name) else ""
            words_in = [a for a in node.args if is_word(a)]
            if name in path_calls and words_in and (
                    any(repo_anchored(a) for a in node.args if not is_word(a))
                    or isinstance(func, ast.Attribute) and name == "joinpath" and repo_anchored(func.value)):
                hit = words_in[0].value.strip("/\\") + "/"
        if hit is not None:
            refs.setdefault(owner.get(id(node), "*"), []).append(hit)
    return refs


def _script_legacy_refs(argv, cwd, root):
    """A repository Python helper a test runs (python3 tool.py ...) is scanned for legacy/ literals too."""
    if not argv or not PYTHON_RE.search(argv[0].replace("\\", "/")):
        return None
    script = next((a for a in argv[1:] if a.endswith(".py")), None)
    if script is None:
        return None
    path = Path(cwd, script).resolve()
    try:
        path.relative_to(Path(root or ROOT).resolve())
        refs = static_legacy_refs(path.read_text(encoding="utf-8"))
    except (ValueError, OSError, SyntaxError):
        return None
    return (str(path), refs) if refs else None


def _variant_of(test):
    return test.rsplit(".", 1)[-1].removeprefix("test_").lower() if test else None


def binding_violations(events, binding, *, root=None, shipped_sources=None, static_refs=None, reads=None):
    """C-25 verdicts. ORACLE_ONLY variants alone may read legacy/**; nobody compiles dead source."""
    violations = []
    roles = {v: r["binding_role"] for v, r in binding.items()}
    judge = Judge(root, shipped_sources)
    cache = {}
    for raw in events:
        test = raw.get("test") or ""
        variant = _variant_of(test)
        oracle = roles.get(variant) == "ORACLE_ONLY"
        for event in expand_event(raw):
            argv, cwd, env = event["argv"], event["cwd"], event["env"]
            compiling = is_compiling(argv, env)
            if compiling:
                candidates = compile_inputs(argv, cwd, env, cache)
            else:
                candidates = []
                for a in argv[1:]:
                    val = a.partition("=")[2] if a.startswith("-") and "=" in a else ("" if a.startswith("-") else a)
                    if "/" in val or "\\" in val:
                        candidates.append(Path(cwd, val))
                script = _script_legacy_refs(argv, cwd, root)
                if script and not oracle:
                    violations.append({"test": test or "<fixture>", "variant": variant, "path": script[0],
                                       "reason": UNSHIPPED, "kind": "legacy-literal"})
            # A child started inside legacy/** reads it relative to its working directory.
            if judge.classify(cwd) == "legacy" and not oracle:
                violations.append({"test": test or "<fixture>", "variant": variant, "path": cwd,
                                   "reason": UNSHIPPED, "kind": "legacy"})
            for path in candidates:
                verdict = judge.classify(path)
                if verdict == "legacy" and not oracle or verdict == "unshipped" and compiling and not oracle:
                    violations.append({"test": test or "<fixture>", "variant": variant, "path": str(path),
                                       "reason": UNSHIPPED, "kind": verdict})
    for read in reads or ():
        # In-process open/listdir of legacy/** (copytree into a temp folder included) by an active variant.
        variant = _variant_of(read.get("test") or "")
        if roles.get(variant) != "ORACLE_ONLY":
            violations.append({"test": read.get("test") or "<fixture>", "variant": variant, "path": read["path"],
                               "reason": UNSHIPPED, "kind": "legacy-read"})
    for variant, paths in (static_refs or {}).items():
        # Module/helper scope ('*') and non-variant tests are active code: legacy literals there always fail.
        if roles.get(variant) != "ORACLE_ONLY":
            violations.append({"test": variant, "variant": variant if variant in roles else None,
                               "path": paths[0], "reason": UNSHIPPED, "kind": "legacy-literal"})
    return violations


def compile_event_kinds(events):
    """Counter of normalised compiling commands by kind (c / java / rust)."""
    kinds = Counter()
    for raw in events:
        for event in expand_event(raw):
            if is_compiling(event["argv"], event["env"]):
                kinds[compile_kind(event["argv"])] += 1
    return kinds


def driver_problems(binding, needed, passed, kinds):
    """A passed required host-c/host-java/host-rust variant implies at least one traced compile of that kind.

    Compiles are shared between variants (class fixtures, cached class directories), so this is a suite-level check:
    zero traced compiles of a kind means the compiler escaped the tracer (unrecognised wrapper, ...).
    """
    passed_variants = {_variant_of(t) for t in passed}
    problems = []
    for driver, kind in (("host-c", "c"), ("host-java", "java"), ("host-rust", "rust")):
        users = sorted(v for v in needed & passed_variants if driver in binding[v]["harness_driver"].split("+"))
        if users and not kinds.get(kind):
            problems.append({"driver": driver, "kind": kind, "variants": users[:6],
                             "reason": "COMPILE_EVENTS_MISSING"})
    return problems


def native_chain_tier(chain):
    """The chain records the installation policy even before CP qualification completes."""
    package = chain.get("stages", {}).get("package", {})
    installs = package.get("install_zips")
    flags = [key for key in ("native_test", "native_release") if key in chain]
    if not flags and not (isinstance(installs, dict) and "native" in installs):
        return None
    trial = flags == ["native_test"]
    mode = "native-test-install-zip" if trial else "native-release-install-zip"
    if (len(flags) != 1 or chain[flags[0]] is not True
            or chain.get("host_os") != "linux" or chain.get("qemu_arm_verified") is not True
            or chain.get("official_fast_only") or chain.get("propagate")
            or any(k in chain or k in package for k in (*SCOPED_FAST_FLAGS, "universal_test", "with_fast_test"))
            or package.get("mode") not in ("verified-candidate", mode)
            or not isinstance(installs, dict) or set(installs) != {"native"}
            or not isinstance(installs["native"], dict)
            or not installs["native"].get("sha256")
            or installs["native"]["sha256"] != package.get("install_zip_sha256")
            or not isinstance(package.get("dex_comparison"), dict)
            or package["dex_comparison"].get("java_matches") != len(fmt.OFFICIAL_PROFILES) * len(fmt.PORTER_APPS)
            or "fast_deltas" in package):
        raise ValueError("Native 체인의 티어, 설치 ZIP 또는 Java 비교 결과 불일치")
    return "fast-test" if trial else "official-release"


def resolve_installed_native_dir(chain_out, archive=None):
    """Resolve the candidate's restored ARM files using both archive and chain receipts."""
    if not chain_out:
        return None
    root = Path(chain_out)
    pkg_dir = root / "package"
    receipt_path = root / "chain-receipt.json"
    chain = json.loads(receipt_path.read_bytes()) if receipt_path.is_file() else {}
    stages = chain.get("stages")
    pkg_stage = stages.get("package", {}) if isinstance(stages, dict) else {}
    install_zips = pkg_stage.get("install_zips") if isinstance(pkg_stage, dict) else None
    neev040_test = pkg_stage.get("neev040_fast_test") is True
    neev_test = pkg_stage.get("neev_fast_test") is True
    neev_ax1_test = pkg_stage.get("neev_ax1_fast_test") is True
    if sum((neev040_test, neev_test, neev_ax1_test)) > 1:
        raise ValueError("체인 영수증에 복수의 실차 테스트 Fast 플래그가 설정됨")
    is_fast_test = neev040_test or neev_test or neev_ax1_test
    universal_test = chain.get("universal_test") is True
    native_tier = native_chain_tier(chain)
    paired = chain.get("with_fast_test") is True
    if "with_fast_test" in chain and (not paired or not universal_test):
        raise ValueError("전체 Fast 시험본은 Universal 시험본과 함께 검증해야 합니다")
    variants = {"universal", "fast"} if paired else {"universal"}
    if universal_test and (is_fast_test or any(chain.get(k) for k in SCOPED_FAST_FLAGS)
                           or not isinstance(install_zips, dict) or set(install_zips) != variants):
        raise ValueError("Universal 실차 시험 체인의 ZIP 구성 불일치")
    if paired and (pkg_stage.get("install_zip_sha256") != install_zips["universal"].get("sha256")
                   or not install_zips["fast"].get("sha256")
                   or install_zips["fast"]["sha256"] == pkg_stage.get("install_zip_sha256")):
        raise ValueError("전체 시험본은 서로 다른 Universal·Fast 지문이 필요합니다")
    if neev040_test:
        fast_test_dir = pkg_dir / "installed-native-neev040-fast"
        expected_vehicles = ["neev040"]
    elif neev_ax1_test:
        fast_test_dir = pkg_dir / "installed-native-neev-ax1-fast"
        expected_vehicles = ["neev", "ax1"]
    else:
        fast_test_dir = pkg_dir / "installed-native-neev-fast"
        expected_vehicles = ["neev"]

    if archive is None:
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
    if archive:
        archive_path = Path(archive)
        if not archive_path.is_file():
            raise ValueError(f"후보 ZIP을 찾을 수 없습니다: {archive_path}")
        archive_sha = hashlib.sha256(archive_path.read_bytes()).hexdigest()
        with zipfile.ZipFile(archive_path) as zf:
            build_receipt = json.loads(zf.read("BUILD_RECEIPT.json")) if "BUILD_RECEIPT.json" in zf.namelist() else {}
        variant = build_receipt.get("package_variant")
        full_fast = fmt.all_fast_test_receipt(build_receipt)
        if (build_receipt["build_tier"] if fmt.native_receipt(build_receipt) else None) != native_tier:
            raise ValueError("Native ZIP과 체인 영수증의 티어 불일치")
        if (full_fast != (paired and variant == "fast")
                or universal_test_receipt(build_receipt) != (universal_test and not full_fast)):
            raise ValueError("Universal 실차 시험 ZIP과 체인 영수증 불일치")
        if universal_test or native_tier:
            if not full_fast and pkg_stage.get("install_zip_sha256") != archive_sha:
                raise ValueError("전체 후보 ZIP과 체인 SHA-256 불일치")
        elif is_fast_test or build_receipt.get("test_build") is True:
            if (not is_fast_test or build_receipt.get("test_build") is not True or variant != "fast"
                    or neev040_test != (build_receipt.get("neev040_fast_test") is True)
                    or build_receipt.get("vehicles") != expected_vehicles or install_zips is not None
                    or pkg_stage.get("install_zip_sha256") != archive_sha):
                raise ValueError("실차 테스트 Fast ZIP과 체인 영수증 불일치")
            if not fast_test_dir.is_dir():
                raise ValueError(f"실차 테스트 Fast 네이티브 출력 폴더가 없습니다: {fast_test_dir}")
            return fast_test_dir
        if isinstance(install_zips, dict):
            if variant not in ("fast", "universal", "native") or variant not in install_zips:
                raise ValueError(f"chain-receipt.json에 변형 {variant!r} 항목이 없습니다")
            if install_zips[variant].get("sha256") != archive_sha:
                raise ValueError(f"후보 ZIP({variant}) SHA-256과 chain-receipt.json이 다름")
            target = pkg_dir / f"installed-native-{variant}"
            if not target.is_dir():
                raise ValueError(f"변형 네이티브 출력 폴더가 없습니다: {target}")
            return target
        if pkg_stage.get("install_zip_sha256") and pkg_stage["install_zip_sha256"] != archive_sha:
            raise ValueError("후보 ZIP SHA-256과 chain-receipt.json이 다름")
        legacy = pkg_dir / "installed-native"
        return legacy if legacy.is_dir() else None

    if is_fast_test:
        return fast_test_dir if fast_test_dir.is_dir() else None
    if universal_test or native_tier:
        target = pkg_dir / ("installed-native-native" if native_tier else "installed-native-universal")
        return target if target.is_dir() else None
    for cand in ("installed-native", "installed-native-universal", "installed-native-fast"):
        d = pkg_dir / cand
        if d.is_dir():
            return d
    return None


_THREAD_LOCK = threading.Lock()


@contextmanager
def _loopback_port_lock():
    """Serialize parallel cp_history_check runs that bind stock AirPlay loopback port 7000."""
    lock_path = Path(tempfile.gettempdir()) / "danpung-cp-history-port7000.lock"
    with _THREAD_LOCK, lock_path.open("a+b") as handle:
        if os.name == "posix":
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        else:
            handle.seek(0, os.SEEK_END)
            if handle.tell() == 0:
                handle.write(b"\0")
                handle.flush()
            deadline = time.monotonic() + 300.0
            locked = False
            while True:
                handle.seek(0)
                try:
                    msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
                    locked = True
                    break
                except OSError:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(0.05)
            try:
                yield
            finally:
                if locked:
                    handle.seek(0)
                    msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)


def check_test_definitions(source):
    # Python discards the earlier definition before unittest can discover it.
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, (ast.Module, ast.ClassDef)):
            names = [s.name for s in node.body if isinstance(s, ast.ClassDef)
                     or isinstance(s, (ast.FunctionDef, ast.AsyncFunctionDef)) and s.name.startswith("test_")]
            if len(names) != len(set(names)):
                raise ValueError("시험 클래스 또는 메서드 이름을 다시 정의함")
        elif isinstance(node, ast.Dict):
            names = [v.value.lower() for v in node.keys if isinstance(v, ast.Constant)
                     and isinstance(v.value,str) and re.match(r"(?i)^(?:cp|f)\d+_",v.value)]
            if len(names) != len(set(names)):
                raise ValueError("사건별 시험 등록 이름이 중복됨")


def names(suite):
    for test in suite:
        if isinstance(test, unittest.TestSuite):
            yield from names(test)
        else:
            yield test.id()


class Result(unittest.TextTestResult):
    trace = None

    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.passed = []
        self.wall_seconds = {}

    def startTest(self, test):
        self.start_time = time.monotonic()
        if Result.trace is not None:
            Result.trace.current = test.id()
        super().startTest(test)

    def stopTest(self, test):
        self.wall_seconds[test.id()] = round(time.monotonic()-self.start_time, 4)
        if Result.trace is not None:
            Result.trace.current = None
        super().stopTest(test)

    def addSuccess(self, test):
        self.passed.append(test.id())
        super().addSuccess(test)


def inspect_results(needed, discovered, passed):
    if not discovered or len(set(discovered)) != len(discovered):
        raise ValueError("시험 미수집 또는 중복 등록")
    actual = Counter(x.rsplit(".", 1)[-1].removeprefix("test_").lower() for x in passed)
    if any(actual[k] > 1 for k in needed):
        raise ValueError("서로 다른 사건 시험이 같은 이름을 사용함")
    return sorted(k for k in needed if actual[k] != 1)


def history_module_sources():
    """Source text of the aggregator and every history module it loads (static legacy scan input)."""
    from tests.core import test_cp_connection_history as aggregator
    core = Path(aggregator.__file__).resolve().parent
    names = ("test_cp_connection_history", "candidate_artifacts", *aggregator.HISTORY_MODULES)
    return {name: (core / (name + ".py")).read_text(encoding="utf-8") for name in names}


def resolve_jobs(value, *, platform=None, cpu_count=None, allow_parallel=True):
    """Parse --jobs / DANPUNG_CP_JOBS ('auto' or positive integer)."""
    plat = sys.platform if platform is None else platform
    if isinstance(value, bool):
        raise ValueError(f"--jobs는 양의 정수 또는 'auto'여야 합니다: {value!r}")
    if isinstance(value, int):
        if value < 1:
            raise ValueError(f"--jobs는 1 이상이어야 합니다: {value}")
        return value
    raw = str(value).strip().lower()
    if raw == "auto":
        if plat != "linux" or not allow_parallel:
            return 1
        cpus = (os.cpu_count() or 1) if cpu_count is None else int(cpu_count)
        return max(1, min(6, cpus))
    try:
        parsed = int(raw)
    except ValueError as exc:
        raise ValueError(f"--jobs는 양의 정수 또는 'auto'여야 합니다: {value!r}") from exc
    if parsed < 1:
        raise ValueError(f"--jobs는 1 이상이어야 합니다: {parsed}")
    return parsed


def _check_windows_no_wsl_strict(strict: bool) -> None:
    """순수 Windows(DANPUNG_NO_WSL=1)에서 --strict-all-engines 호출 시 즉시 Fail-Closed 거부."""
    if strict and (sys.platform == "win32" or os.name == "nt") and os.environ.get("DANPUNG_NO_WSL") == "1":
        raise ValueError(
            "--strict-all-engines는 Linux qemu-arm-static·mksh·64비트 Linux 정적 픽스처가 필수이며 "
            "순수 Windows(DANPUNG_NO_WSL=1)에서는 실행할 수 없습니다 (WSL Linux에서 실행하세요)."
        )


@_digest_session()
def run(archive=None, ledger=None, *, strict=False, suite=None, needed=None, binding_path=BINDING,
        module_sources=None, jobs=1):
    if suite is None:
        _check_windows_no_wsl_strict(strict)
    sys.path.insert(0, str(ROOT))
    from cp_history_workers import run_parallel, summarize
    is_auto = isinstance(jobs, str) and jobs.strip().lower() == "auto"
    jobs = resolve_jobs(jobs, allow_parallel=(sys.platform == "linux" and suite is None) if is_auto else True)
    if jobs < 1 or (jobs > 1 and (sys.platform != "linux" or suite is not None)):
        raise ValueError("parallel history workers require Linux and the full history suite")
    if archive is None and os.environ.get("DANPUNG_CP_TEST_ARCHIVE"):
        archive = Path(os.environ["DANPUNG_CP_TEST_ARCHIVE"])
    if strict and archive is None:
        raise ValueError("--strict-all-engines 판정에는 후보 설치 ZIP(--archive)이 필수임 (C-25)")
    archive = Path(archive) if archive is not None else None
    if needed is None:
        needed = required(CONTRACT.read_text(encoding="utf-8"))
    binding = load_binding(binding_path, needed)
    index_hash = None
    if ledger is not None:
        # 비공개 원장은 독립적인 사건 수집 경로. 원장에 새로 등록된 항목도 강제한다.
        extra, index_hash = ledger_variants(ledger)
        if needed != extra:
            raise ValueError("공개 시험 목록과 비공개 출고 목록의 차이 " + str(sorted(needed ^ extra)))
    if suite is None:
        from tools.build import ensure_wireless_host
        ensure_wireless_host()
        from tests.core import test_cp_connection_history
        suite = unittest.defaultTestLoader.loadTestsFromModule(test_cp_connection_history)
    if module_sources is None:
        module_sources = history_module_sources()
    static_refs = {}
    for text in module_sources.values():
        for key, values in static_legacy_refs(text).items():
            static_refs.setdefault(key, []).extend(values)
    discovered = list(names(suite))
    inspect_results(needed, discovered, [])
    inventory = archive_inventory(archive) if archive else None
    backend = backend_digest()
    head = checkout_commit()
    product_commit = None
    wave = None
    if inventory is not None:
        # The candidate's runtime/porter/converter bytes must come from exactly the backend being tested.
        verify_backend_source(inventory["receipt"], backend)
        receipt = inventory["receipt"]
        product_commit = receipt.get("product_commit", receipt.get("commit"))
        wave = verify_package_revision(receipt, inventory["build"], head) if strict else receipt.get("wave")
    artifact_problems = check_binding_artifacts(binding, inventory)
    # archive_sha_check=required rows are bound to a candidate ZIP: without one they can never PASS. Non-strict runs
    # (tools/check.py, no ZIP) report INCOMPLETE rather than FAIL; --strict-all-engines refuses a missing --archive.
    archive_unbound = sorted(v for v, r in binding.items() if v in needed
                             and r["archive_sha_check"] == "required") if inventory is None else []
    # Parallel workers each bring up their own loopback; only the serial suite
    # binds the host's well-known ports and needs the inter-process lock.
    with (_loopback_port_lock() if jobs == 1 else nullcontext()):
        before = source_digest()
        zip_hash = hashlib.sha256(archive.read_bytes()).hexdigest() if archive else None
        started = time.monotonic()
        fixture_env = {"DANPUNG_CP_REQUIRE_ALL_STOCK": "1" if strict else "0"}
        if archive:
            fixture_env["DANPUNG_CP_TEST_ARCHIVE"] = str(archive.resolve())
        from tests.core.candidate_artifacts import artifact_session
        sources = inventory["sources"] if inventory else None
        with patch.dict(os.environ, fixture_env):
            if jobs > 1:
                summary, violations, kinds, trace_errors = run_parallel(discovered, jobs, binding, sources)
            else:
                with artifact_session(), SubprocessTrace() as trace, _fixture_attribution(trace):
                    Result.trace = trace
                    try:
                        result = unittest.TextTestRunner(verbosity=1, resultclass=Result).run(suite)
                    finally:
                        Result.trace = None
                summary = summarize(result)
                violations = binding_violations(trace.events, binding, shipped_sources=sources, reads=trace.reads)
                kinds = compile_event_kinds(trace.events)
                trace_errors = trace.errors
        passed = summary["passed"]
        missing = inspect_results(needed, discovered, passed)
        # Read every byte again at the end. Timestamp granularity (particularly
        # on DrvFs) never decides whether source mutation invalidates a receipt.
        _FILE_DIGESTS.get().clear()
        if (before != source_digest() or backend != backend_digest()
                or (archive and zip_hash != hashlib.sha256(archive.read_bytes()).hexdigest())):
            raise ValueError("시험 중 소스 또는 후보 ZIP이 변경됨")
        elapsed = round(time.monotonic()-started, 3)
    violations.extend(binding_violations([], binding, shipped_sources=sources, static_refs=static_refs))
    drivers = driver_problems(binding, needed, passed, kinds)
    if head != checkout_commit():
        raise ValueError("시험 중 체크아웃의 HEAD가 변경됨")
    status = ("FAIL" if summary["failed"] or summary["expected_failures"] or violations or artifact_problems or drivers or trace_errors
              else "INCOMPLETE" if missing or summary["skipped"] or set(discovered) != set(passed) or archive_unbound
              else "PASS")
    return dict(schema=2, status=status, wave=wave, commit=head, product_commit=product_commit, test_commit=head,
                strict_all_engines=bool(strict), require_all_stock=bool(strict),
                verification_scope="strict-all-engines" if strict else "standard",
                source_sha256=before, backend_sources_sha256=backend, archive_sha256=zip_hash,
                payload_sha256=inventory["payload_sha256"] if inventory is not None else None,
                build_tier=inventory["receipt"].get("build_tier") if inventory is not None else None,
                package_variant=inventory["receipt"].get("package_variant") if inventory is not None else None,
                private_ledger=ledger is not None,
                ledger_sha256=hashlib.sha256(ledger.read_bytes()).hexdigest() if ledger else None,
                incident_index_sha256=index_hash,
                binding_sha256=hashlib.sha256(Path(binding_path).read_bytes()).hexdigest(),
                binding_violations=violations, binding_artifact_problems=artifact_problems,
                archive_required_unbound=archive_unbound, driver_problems=drivers, trace_errors=trace_errors,
                compile_events=sum(kinds.values()), compile_events_by_kind=dict(sorted(kinds.items())),
                seconds=elapsed, required_variants=sorted(needed), missing=missing, discovered=discovered, **summary)


def verify_receipt(receipt_path, *, archive, ledger=None, strict=False, binding_path=BINDING, needed=None):
    """Fail-Closed re-binding verification of a saved cp-history-receipt.json against current sources and archive.

    Accepts exact-archive verification and commit-only payload re-binding ONLY when:
      - saved receipt is schema=2 PASS with zero failed/skipped/missing/violations/problems
      - required variants and cp_history_binding.tsv SHA-256 match the current repository
      - current source_digest() and backend_digest() match the saved receipt byte-for-byte
      - archive inventory passes outer/inner/payload integrity and payload_sha256 matches the saved receipt
      - wave, build_tier, and package_variant agree between receipt and archive
      - ledger (when given or strict) and HEAD package revision (when strict) match strictly.
    """
    rpath = Path(receipt_path)
    if not rpath.is_file():
        raise ValueError(f"검증할 영수증 파일을 찾을 수 없습니다: {rpath}")
    if archive is None:
        raise ValueError("--verify-receipt에는 후보 설치 ZIP(--archive)이 필수입니다")
    apath = Path(archive)
    if not apath.is_file():
        raise ValueError(f"후보 ZIP을 찾을 수 없습니다: {apath}")
    if strict and ledger is None:
        raise ValueError("--strict-all-engines --verify-receipt에는 비공개 출고 원장 --ledger가 필수입니다")
    raw_receipt = rpath.read_bytes()
    try:
        receipt = json.loads(raw_receipt.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError(f"영수증 JSON 파싱 실패: {rpath}") from exc
    if not isinstance(receipt, dict) or receipt.get("schema") != 2:
        raise ValueError("영수증 스키마(schema=2) 불일치")
    if strict and (receipt.get("strict_all_engines") is not True or receipt.get("require_all_stock") is not True):
        raise ValueError(
            "비엄격 실행 또는 구형 cp-history-receipt.json은 --strict-all-engines --verify-receipt를 통과할 수 없습니다"
        )
    if receipt.get("status") != "PASS":
        raise ValueError(f"영수증 판정이 PASS가 아닙니다: {receipt.get('status')!r}")
    for key in ("failed", "expected_failures", "missing", "skipped", "binding_violations",
                "binding_artifact_problems", "driver_problems", "trace_errors", "archive_required_unbound"):
        value = receipt.get(key)
        if not isinstance(value, list) or value:
            raise ValueError(f"영수증 결함/미완료 항목 존재: {key}={value!r}")

    if needed is None:
        needed = required(CONTRACT.read_text(encoding="utf-8"))
    else:
        needed = set(needed)
    if receipt.get("required_variants") != sorted(needed):
        raise ValueError("영수증의 필수 변형 목록이 현재 cp_history_required.txt와 다릅니다")
    passed = receipt.get("passed")
    discovered = receipt.get("discovered")
    if not isinstance(passed, list) or not isinstance(discovered, list) or not discovered:
        raise ValueError("영수증의 discovered/passed 목록이 비어 있습니다")
    if set(passed) != set(discovered) or inspect_results(needed, discovered, passed):
        raise ValueError("영수증의 통과 집합이 필수 변형·수집 시험과 일치하지 않습니다")

    binding = load_binding(binding_path, needed)
    cur_binding_sha = hashlib.sha256(Path(binding_path).read_bytes()).hexdigest()
    if receipt.get("binding_sha256") != cur_binding_sha:
        raise ValueError("영수증의 binding_sha256이 현재 cp_history_binding.tsv와 다릅니다")

    cur_source = source_digest()
    cur_backend = backend_digest()
    if receipt.get("source_sha256") != cur_source:
        raise ValueError("영수증의 source_sha256이 현재 작업트리와 다릅니다 (회귀 재실행 필요)")
    if receipt.get("backend_sources_sha256") != cur_backend:
        raise ValueError("영수증의 backend_sources_sha256이 현재 백엔드 소스와 다릅니다 (회귀 재실행 필요)")

    inventory = archive_inventory(apath)
    verify_backend_source(inventory["receipt"], cur_backend)
    artifact_problems = check_binding_artifacts(binding, inventory)
    if artifact_problems:
        raise ValueError(f"후보 ZIP에 결속 산출물이 누락되었습니다: {artifact_problems[:4]}")

    inv_receipt = inventory["receipt"]
    if receipt.get("wave") != fmt.WAVE or inv_receipt.get("wave") != fmt.WAVE:
        raise ValueError("영수증 또는 후보 ZIP의 wave가 현재 패키지와 다릅니다")

    saved_payload = receipt.get("payload_sha256")
    inv_payload = inventory["payload_sha256"]
    if not (isinstance(saved_payload, str) and re.fullmatch(r"[0-9a-f]{64}", saved_payload)):
        raise ValueError("영수증에 유효한 payload_sha256이 없습니다")
    if saved_payload != inv_payload:
        raise ValueError("영수증의 payload_sha256이 후보 ZIP 내부 페이로드와 다릅니다")

    saved_archive = receipt.get("archive_sha256")
    if not (isinstance(saved_archive, str) and re.fullmatch(r"[0-9a-f]{64}", saved_archive)):
        raise ValueError("영수증에 유효한 archive_sha256이 없습니다")
    actual_archive = hashlib.sha256(apath.read_bytes()).hexdigest()

    if receipt.get("build_tier") is not None or inv_receipt.get("build_tier") is not None:
        if receipt.get("build_tier") != inv_receipt.get("build_tier"):
            raise ValueError(
                f"영수증 build_tier({receipt.get('build_tier')!r})와 후보 ZIP({inv_receipt.get('build_tier')!r}) 불일치"
            )
    if receipt.get("package_variant") is not None or inv_receipt.get("package_variant") is not None:
        if receipt.get("package_variant") != inv_receipt.get("package_variant"):
            raise ValueError(
                f"영수증 package_variant({receipt.get('package_variant')!r})와 후보 ZIP({inv_receipt.get('package_variant')!r}) 불일치"
            )

    if ledger is not None:
        ledger_path = Path(ledger)
        extra, index_hash = ledger_variants(ledger_path)
        if needed != extra:
            raise ValueError("공개 시험 목록과 비공개 출고 목록의 차이 " + str(sorted(needed ^ extra)))
        if receipt.get("private_ledger") is not True:
            raise ValueError("비공개 원장 없이 발행된 영수증은 원장 검증을 통과할 수 없습니다")
        if receipt.get("ledger_sha256") != hashlib.sha256(ledger_path.read_bytes()).hexdigest():
            raise ValueError("영수증의 ledger_sha256이 현재 비공개 출고 원장과 다릅니다")
        if receipt.get("incident_index_sha256") != index_hash:
            raise ValueError("영수증의 incident_index_sha256이 현재 사건 원장과 다릅니다")

    head = checkout_commit()
    if strict:
        verify_package_revision(inv_receipt, inventory["build"], head)

    exact_match = (actual_archive == saved_archive)
    return {
        "schema": 2,
        "status": "PASS",
        "verified": True,
        "strict_all_engines": bool(receipt.get("strict_all_engines")),
        "require_all_stock": bool(receipt.get("require_all_stock", False)),
        "verification_scope": receipt.get("verification_scope") or (
            "strict-all-engines" if receipt.get("strict_all_engines") else "standard"
        ),
        "exact_archive_match": exact_match,
        "rebound": not exact_match,
        "wave": fmt.WAVE,
        "commit": head,
        "source_sha256": cur_source,
        "backend_sources_sha256": cur_backend,
        "archive_sha256": actual_archive,
        "original_archive_sha256": saved_archive,
        "payload_sha256": inv_payload,
        "build_tier": inv_receipt.get("build_tier"),
        "package_variant": inv_receipt.get("package_variant"),
        "source_receipt_sha256": hashlib.sha256(raw_receipt).hexdigest(),
        "required_count": len(needed),
        "passed_count": len(passed),
    }


def replay_events(events, *, prefix=None, renames=(), archive=None, needed=None, binding_path=BINDING,
                  module_sources=None):
    """Re-judge recorded compiler events (cp_history_check event dump) with the current rules.

    prefix: the path that stood for this repository root when the events were recorded; renames: repo-relative
    OLD=NEW moves applied to the replayed argv. Without a candidate ZIP the shipped source/ set is the tree the
    packager generates now (tools/outer_sources.py), i.e. the source/ layout the next candidate will carry.
    """
    root = ROOT.as_posix()
    if str(ROOT) not in sys.path:
        sys.path.insert(0, str(ROOT))

    def rewrite(text):
        text = text.replace(prefix.rstrip("/"), root) if prefix else text
        for old, new in renames:
            text = text.replace(f"{root}/{old}", f"{root}/{new}")
        return text

    if prefix and not any(prefix.rstrip("/") in a for e in events for a in (*e["argv"], e["cwd"])):
        raise ValueError(f"재판정 접두 {prefix!r}가 사건 기록에 없음 (공허한 재판정 거부)")
    replayed = [{"test": e.get("test"), "argv": [rewrite(a) for a in e["argv"]], "cwd": rewrite(e["cwd"]),
                 "executable": rewrite(e["executable"]) if e.get("executable") else None, "env": e.get("env") or {}}
                for e in events]
    if needed is None:
        needed = required(CONTRACT.read_text(encoding="utf-8"))
    binding = load_binding(binding_path, needed)
    shipped = archive_inventory(archive)["sources"] if archive is not None else None
    if shipped is None:
        shipped = {m: hashlib.sha256(d).hexdigest() for m, d in outer_sources.outer_sources().items()}
    static_refs = {}
    for text in (module_sources if module_sources is not None else history_module_sources()).values():
        for key, values in static_legacy_refs(text).items():
            static_refs.setdefault(key, []).extend(values)
    violations = binding_violations(replayed, binding, shipped_sources=shipped, static_refs=static_refs)
    compiling = [e for r in replayed for e in expand_event(r) if is_compiling(e["argv"], e["env"])]
    return {"events": len(replayed), "compile_events": len(compiling),
            "compilers": dict(Counter(program_name(e["argv"][0]) for e in compiling)),
            "shipped_sources": len(shipped), "binding_violations": violations}


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--archive", type=Path)
    p.add_argument("--ledger", type=Path)
    p.add_argument("--receipt", type=Path)
    p.add_argument("--verify-receipt", type=Path,
                   help="기존 cp-history-receipt.json을 현재 소스·후보 ZIP payload_sha256에 Fail-Closed 재결속 검증")
    p.add_argument("--strict-all-engines", action="store_true")
    p.add_argument("--jobs", default=os.environ.get("DANPUNG_CP_JOBS", "1"),
                   help="Linux 독립 루프백에서 동시에 실행할 회귀 모듈 수 (양의 정수 또는 'auto', 기본 1)")
    p.add_argument("--replay-events", type=Path, help="기록된 컴파일 사건 JSON을 현재 규칙으로 재판정")
    p.add_argument("--replay-prefix", help="사건 기록 당시 저장소 루트를 나타내던 경로 접두")
    p.add_argument("--replay-rename", action="append", default=[], metavar="OLD=NEW",
                   help="재판정 전에 argv의 저장소 상대 경로 OLD를 NEW로 바꾼다(이동한 파일)")
    args=p.parse_args(argv)
    if args.replay_events is not None and args.strict_all_engines:
        p.error("--replay-events와 --strict-all-engines는 함께 사용할 수 없습니다")
    if args.replay_events is not None and args.verify_receipt is not None:
        p.error("--replay-events와 --verify-receipt는 함께 사용할 수 없습니다")
    if args.replay_events is not None:
        data = json.loads(args.replay_events.read_text(encoding="utf-8"))
        renames = [tuple(r.split("=", 1)) for r in args.replay_rename]
        report = replay_events(data["events"] if isinstance(data, dict) else data, prefix=args.replay_prefix,
                               renames=renames, archive=args.archive)
        print(json.dumps({k: v for k, v in report.items() if k != "binding_violations"}, ensure_ascii=False))
        for item in report["binding_violations"][:40]:
            print(f"  {UNSHIPPED}: {item['test']} -> {item['path']} ({item['kind']})")
        print("replay violations", len(report["binding_violations"]))
        return int(bool(report["binding_violations"]))
    if args.verify_receipt is not None:
        if args.archive is None:
            p.error("--verify-receipt에는 후보 설치 ZIP --archive가 필수입니다")
        if args.strict_all_engines and args.ledger is None:
            p.error("--strict-all-engines --verify-receipt에는 비공개 출고 원장 --ledger가 필수입니다")
        try:
            verified = verify_receipt(
                args.verify_receipt, archive=args.archive, ledger=args.ledger,
                strict=args.strict_all_engines,
            )
        except ValueError as error:
            print(f"FAIL: {error}", file=sys.stderr)
            return 1
        if args.receipt:
            args.receipt.write_text(
                json.dumps(verified, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8", newline="\n",
            )
        mode_tag = "exact" if verified["exact_archive_match"] else "rebound"
        print(
            f"PASS verify-receipt ({mode_tag}) passed={verified['passed_count']} "
            f"payload={verified['payload_sha256'][:12]} archive={verified['archive_sha256'][:12]}"
        )
        return 0
    if args.strict_all_engines and args.ledger is None:
        p.error("--strict-all-engines에는 비공개 출고 원장 --ledger가 필수입니다 (C-12)")
    if args.strict_all_engines and args.archive is None:
        p.error("--strict-all-engines에는 후보 설치 ZIP --archive가 필수입니다 (C-25)")
    try:
        _check_windows_no_wsl_strict(args.strict_all_engines)
    except ValueError as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    try:
        report=run(args.archive, args.ledger, strict=args.strict_all_engines, jobs=args.jobs)
    except ValueError as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    if args.receipt:
        args.receipt.write_text(json.dumps(report, ensure_ascii=False, indent=2)+chr(10), encoding="utf-8", newline=chr(10))
    tag = f" ({UNSHIPPED})" if report["binding_violations"] else ""
    print(report["status"] + tag, "passed",len(report["passed"]), "missing",report["missing"], "skip",report["skipped"])
    for item in report["binding_violations"][:20]:
        print(f"  {UNSHIPPED}: {item['test']} -> {item['path']} ({item['kind']})")
    for item in report["binding_artifact_problems"][:20]:
        print(f"  BINDING_ARTIFACT_MISSING: {item['variant']} -> {item['artifact']}")
    for item in report["driver_problems"]:
        print(f"  COMPILE_EVENTS_MISSING: {item['driver']} ({item['kind']}) {item['variants']}")
    for item in report["trace_errors"][:20]:
        print(f"  TRACE_ERROR: {item}")
    if report["archive_required_unbound"]:
        print(f"  ARCHIVE_REQUIRED_UNBOUND: {len(report['archive_required_unbound'])} variants need --archive")
    return int(report["status"]=="FAIL" or args.strict_all_engines and report["status"]!="PASS")


if __name__ == "__main__":
    sys.exit(main())
