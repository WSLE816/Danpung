# SPDX-License-Identifier: GPL-3.0-or-later
"""네이티브·D-native 대응 소스의 단일 매핑 표 (C-06 · C-25).

0.9.7-r3부터 설치 USB ZIP에는 `source/` 트리를 동봉하지 않고 단풍 공개 저장소(동일 버전·커밋)에서
전체 대응 소스를 제공한다. 이 모듈은 누적 회귀 판정기(`cp_history_check.classify_path`)와
저장소 기준 독립 재빌드 시험(`tests/porting/test_outer_source_rebuild.py`)의 단일 대응표로 동작한다.

- source/native-porter/<기능>/<이름>: toolchain/native-source/BUILD.json의 files 표(명시 대응)
- source/native-porter/{BUILD.json,build.py,LICENSE}: 독립 빌드 명세·구동기·라이선스
- source/d-native/<저장소 상대 경로>: Rust 작업공간·빌드/검증 도구·고지(규칙 대응)
"""
import ast
from functools import lru_cache
import json
from pathlib import Path, PurePosixPath
import sys

ROOT = Path(__file__).resolve().parents[1]
SPEC_REL = "toolchain/native-source/BUILD.json"
DRIVER_REL = "toolchain/native-source/build.py"
NATIVE_PREFIX = "source/native-porter/"
D_NATIVE_PREFIX = "source/d-native/"
# Top-level members of source/native-porter/ (independent build spec, its driver and the license text).
NATIVE_TOP_FILES = {"BUILD.json": SPEC_REL, "build.py": DRIVER_REL, "LICENSE": "LICENSE"}
# Features whose corresponding sources this table owns (the five [patch.1..4, 13] native targets).
SPEC_FEATURES = ("aa-receiver", "iap2-session", "carplay-core", "carplay-audio-formats", "carplay-utils-converter")

D_NATIVE_ROOTS = ("src/d-native", "third_party/diplay-derived")
# Every file under these directories ships (a new tools/d_native/*.py from a later wave joins automatically).
# contract.py hashes the climate binder source into BUILD_HASH.
D_NATIVE_SUPPORT_DIRS = ("tools/d_native", "src/dp-climate-binder")
# Required single files (build driver, toolchain fetch/fixture helpers, pins, contract Java, notices).
D_NATIVE_SUPPORT_FILES = (
    "tools/build-d-native.py", "toolchain/native-source/build_d_native.py", "toolchain/chain/fetch_tools.py",
    "toolchain/chain/kitkat_fixture.py", "toolchain/chain/kitkat_metadata.py", "toolchain/chain/dalvik_verify.py",
    "packaging/binary-pins.json",
    "src/kr-lanes/DanpungAaClimateClient.java", "src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java",
    "src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java",
    "src/kr-projection-delete/DanpungProjectionDelete.java",
    "src/kr-cpclimate/data/vspi.bplist", "src/kr-cpclimate/data/NOTICE", "src/kr-cpclimate/data/LIVI-COMMIT",
    "src/kr-cptheme/data/vspi-theme.bplist", "src/kr-cptheme/data/NOTICE",
    "LICENSE", "LICENSES/AGPL-3.0.txt", "NOTICE.md", "THIRD_PARTY.md",
)
D_NATIVE_REQUIRED = (
    "src/d-native/Cargo.toml", "src/d-native/Cargo.lock", "src/d-native/canonical.ld",
    "third_party/diplay-derived/NOTICE.md", "tools/d_native/build.py", "tools/d_native/contract.py",
    "tools/d_native/elf.py", "tools/d_native/guest.py", *D_NATIVE_SUPPORT_FILES,
)
# sys.path entries the shipped d-native scripts use (tools/build-d-native.py inserts both).
D_NATIVE_IMPORT_DIRS = ("tools/d_native", "toolchain/chain")
EXCLUDED_PARTS = frozenset({"target", "__pycache__", ".git", ".pytest_cache"})


def _safe_rel(value, what):
    path = PurePosixPath(value)
    if (not isinstance(value, str) or not value or path.is_absolute() or ".." in path.parts
            or "\\" in value or ":" in value or str(path) != value):
        raise ValueError(f"{what}: 정규 상대 경로가 아님 {value!r}")
    return value


def _included(rel):
    parts = PurePosixPath(rel).parts
    return not set(parts) & EXCLUDED_PARTS and not rel.endswith(".pyc")


@lru_cache(maxsize=4)
def _spec_cached(path_text):
    raw = Path(path_text).read_bytes()
    spec = json.loads(raw)
    if spec.get("schema") != 1 or set(spec.get("features", {})) != set(SPEC_FEATURES):
        raise ValueError(f"{SPEC_REL}: schema 1 · 기능 5종 표가 필요함")
    seen = {}
    for feature, cfg in spec["features"].items():
        for group in ("files", "adapter_files"):
            for name, rel in cfg.get(group, {}).items():
                _safe_rel(name, feature)
                if "/" in name:
                    raise ValueError(f"{feature}: 대응 소스는 기능 디렉터리 바로 아래 평면 이름이어야 함 {name!r}")
                _safe_rel(rel, feature)
                member = NATIVE_PREFIX + feature + "/" + name
                if seen.setdefault(member, rel) != rel:
                    raise ValueError(f"중복 대응 소스 멤버 {member}")
        units = cfg.get("zig_cc", {}).get("units", cfg.get("units", []))
        names = set(cfg["files"])
        for unit in units:
            needed = [unit["source"], *unit.get("defines", {}).values()]
            if not set(needed) <= names:
                raise ValueError(f"{feature}: 빌드 입력이 files 표에 없음 {sorted(set(needed) - names)}")
        if cfg.get("adapter_files") and cfg.get("adapter", {}).get("source") not in cfg["adapter_files"]:
            raise ValueError(f"{feature}: adapter_files에 독립 빌드 명세(adapter)가 없음")
        for unit in units:
            flags = unit.get("ldflags", [])
            if any(flag == "-T" and flags[i + 1] not in names for i, flag in enumerate(flags[:-1])):
                raise ValueError(f"{feature}: 링커 스크립트가 files 표에 없음")
    return spec


def load_spec(root=None):
    return _spec_cached(str(Path(root or ROOT) / SPEC_REL))


def feature_files(feature, *, include_adapter=False, root=None):
    """{source/native-porter/<feature>/ 안의 이름: 저장소 상대 경로} (BUILD.json files 표)."""
    cfg = load_spec(root)["features"][feature]
    files = dict(cfg["files"])
    if include_adapter:
        files.update(cfg.get("adapter_files", {}))
    return files


def native_porter_map(features=SPEC_FEATURES, *, include_adapter=False, root=None):
    """{외부 멤버: 저장소 상대 경로} for source/native-porter/ (spec-owned features + top-level files)."""
    owned = [f for f in features if f in SPEC_FEATURES]
    mapping = {NATIVE_PREFIX + name: rel for name, rel in NATIVE_TOP_FILES.items()} if owned else {}
    for feature in owned:
        for name, rel in feature_files(feature, include_adapter=include_adapter, root=root).items():
            mapping[NATIVE_PREFIX + feature + "/" + name] = rel
    return mapping


def d_native_support(root=None):
    """Required single files plus every file under D_NATIVE_SUPPORT_DIRS (sorted repo-relative)."""
    base = Path(root or ROOT)
    found = set(D_NATIVE_SUPPORT_FILES)
    for top in D_NATIVE_SUPPORT_DIRS:
        for path in sorted((base / top).rglob("*")):
            rel = path.relative_to(base).as_posix()
            if path.is_file() and _included(rel):
                found.add(rel)
    return sorted(found)


def check_python_closure(files):
    """Every non-stdlib import of a shipped d-native script must resolve to a shipped module."""
    shipped = set()
    for rel in files:
        path = PurePosixPath(rel)
        if path.suffix == ".py":
            shipped.add(".".join(path.with_suffix("").parts))
            if str(path.parent) in D_NATIVE_IMPORT_DIRS:
                shipped.add(path.stem)
    stdlib = set(sys.stdlib_module_names)
    problems = []
    for rel, data in files.items():
        if not rel.endswith(".py"):
            continue
        for node in ast.walk(ast.parse(data.decode("utf-8"), rel)):
            if isinstance(node, ast.Import):
                names = [a.name for a in node.names]
            elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
                names = [node.module]
            else:
                continue
            problems += [f"{rel}: import {n}" for n in names if n.split(".")[0] not in stdlib and n not in shipped
                         and n != "__future__"]
    if problems:
        raise ValueError("D-native 대응 소스의 파이썬 의존 모듈이 source/d-native/에 없음: " + ", ".join(problems))


def d_native_map(root=None):
    """{source/d-native/<rel>: rel} for the Rust workspace, its build/verify inputs and notices."""
    base = Path(root or ROOT)
    if not (base / "src/d-native").is_dir():
        return {}
    missing = [rel for rel in D_NATIVE_REQUIRED if not (base / rel).is_file()]
    if missing:
        raise ValueError(f"D-native 대응 소스 필수 파일 누락: {missing}")
    rels = set(d_native_support(base))
    for top in D_NATIVE_ROOTS:
        for path in (base / top).rglob("*"):
            rel = path.relative_to(base).as_posix()
            if path.is_file() and _included(rel):
                rels.add(rel)
    return {D_NATIVE_PREFIX + rel: rel for rel in sorted(rels)}


def git_unshipped_files(root=None):
    """(ignored, untracked) files git reports under the outer source/ input folders, or None without git.

    outer_sources() stays a pure function of the tree (Windows and WSL must produce the same SOURCES.sha256, and
    git cannot resolve a Windows worktree from WSL), so this is a separate packaging precheck.
    """
    import subprocess

    base = Path(root or ROOT)
    tops = sorted({*D_NATIVE_ROOTS, *D_NATIVE_SUPPORT_DIRS, *(str(PurePosixPath(rel).parent) for rel in
                   (*D_NATIVE_SUPPORT_FILES, *native_porter_map(include_adapter=True, root=root).values())
                   if "/" in rel)})
    tops = [t for t in tops if (base / t).exists()]
    found = []
    for extra in (["--ignored"], []):
        try:
            proc = subprocess.run(["git", "-C", str(base), "ls-files", "--others", "--exclude-standard", *extra,
                                   "--", *tops], capture_output=True, text=True, timeout=60)
        except OSError:
            return None
        if proc.returncode:
            return None
        found.append(sorted(rel for rel in proc.stdout.splitlines() if rel and _included(rel)))
    ignored, untracked = found
    return ignored, untracked


def outer_source_map(*, features=SPEC_FEATURES, include_adapter=False, root=None):
    mapping = native_porter_map(features, include_adapter=include_adapter, root=root)
    for member, rel in d_native_map(root).items():
        if mapping.setdefault(member, rel) != rel:
            raise ValueError(f"중복 외부 대응 소스 멤버 {member}")
    return dict(sorted(mapping.items()))


def native_porter_sources(features=SPEC_FEATURES, *, include_adapter=False, root=None):
    base = Path(root or ROOT)
    return {m: (base / rel).read_bytes()
            for m, rel in native_porter_map(features, include_adapter=include_adapter, root=root).items()}


def d_native_sources(root=None):
    """Rust 소스와 빌드·검증 입력 및 저작자 고지를 저장소 상대 경로로 동봉한다."""
    base = Path(root or ROOT)
    files = {m: (base / rel).read_bytes() for m, rel in d_native_map(base).items()}
    check_python_closure({m[len(D_NATIVE_PREFIX):]: d for m, d in files.items()})
    return files


def outer_sources(*, features=SPEC_FEATURES, include_adapter=False, root=None):
    """The complete source/ tree (without SOURCES.sha256) generated from the repository alone."""
    return {**native_porter_sources(features, include_adapter=include_adapter, root=root),
            **d_native_sources(root)}


# ------------------------------------------------------------------ inverse lookup (classification)

@lru_cache(maxsize=1)
def _static_inverse():
    inverse = {}
    for member, rel in native_porter_map(include_adapter=True).items():
        inverse.setdefault(rel, []).append(member)
    return {rel: tuple(sorted(members)) for rel, members in inverse.items()}


@lru_cache(maxsize=1)
def _default_native_rels():
    return frozenset(native_porter_map().values())


def _is_d_native_rel(rel):
    if not _included(rel):
        return False
    path = PurePosixPath(rel)
    return (rel in D_NATIVE_SUPPORT_FILES
            or any(rel.startswith(top + "/") for top in (*D_NATIVE_ROOTS, *D_NATIVE_SUPPORT_DIRS))
            or str(path.parent) in D_NATIVE_SUPPORT_DIRS)


def members_for(rel):
    """Every outer source/ member a repository-relative file can be shipped as (exact, not by basename)."""
    members = list(_static_inverse().get(rel, ()))
    if _is_d_native_rel(rel):
        members.append(D_NATIVE_PREFIX + rel)
    return tuple(sorted(set(members)))


def in_default_set(rel):
    """True when the default official packaging (no EV6 adapter) ships this repository file under source/."""
    return rel in _default_native_rels() or _is_d_native_rel(rel)


@lru_cache(maxsize=1)
def source_dirs():
    """Repository directories whose native inputs are shipped (valid -I / .incbin search roots)."""
    dirs = {str(PurePosixPath(rel).parent) for rel in _static_inverse() if "/" in rel}
    return frozenset(dirs | set(D_NATIVE_ROOTS))
