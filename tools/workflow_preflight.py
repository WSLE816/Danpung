#!/usr/bin/env python3
"""단풍 8대 프리/포스트플라이트 자동 점검기 (오케스트레이션 드리프트 방지). GPL-3.0-or-later.

점검 항목:
  1. git_clean            - 작업트리 변경·미추적 오염 여부
  2. no_pyc               - __pycache__ / *.pyc / *.pyo 잔존 0건
  3. text_hygiene         - 텍스트 파일 UTF-8(무BOM) · LF(\n) 전용
  4. commit_attribution   - 각 커밋의 작성자·커미터 이름과 이메일 형식 확인
  5. tier_scope_guard     - fast-test vs official-release 수정 경계·금지 자산 차단
  6. pins_consistency     - binary-pins / reference.sha256 / files.json / manager / settings 계약 일치
  7. archive_contract     - 설치 ZIP 외부 3멤버 · outer_sources=0 · build_tier · payload_sha256 · BUILD 1행 검증
  8. private_vault_hygiene- 비공개 볼트 .gitignore · 원격 0개 · 루트 위생 · 비밀 미노출 · SOP 존재 · MD LF/UTF-8
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import package_format as fmt  # noqa: E402
from private_vault import find_private_vault  # noqa: E402

ALL_CHECKS = (
    "git_clean",
    "no_pyc",
    "text_hygiene",
    "commit_attribution",
    "tier_scope_guard",
    "pins_consistency",
    "archive_contract",
    "private_vault_hygiene",
)

BANNED_AUTHOR_NAMES = frozenset({
    "user", "root", "unknown", "admin", "developer", "local", "test", "none",
    "your name", "your name here", "username", "test user", "n/a", "사용자 이름",
})
EMAIL_ATOM = r"[\w!#$%&'*+/=?^`{|}~-]+"
EMAIL_LOCAL = re.compile(rf"{EMAIL_ATOM}(?:\.{EMAIL_ATOM})*(?:\[bot\])?")
DOMAIN_LABEL = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", re.ASCII)

TEXT_EXTENSIONS = frozenset({
    ".py", ".md", ".txt", ".json", ".toml", ".sh", ".java", ".rs", ".c", ".h",
    ".S", ".inc", ".xml", ".conf", ".tsv", ".yml", ".yaml", ".cfg", ".ld",
    ".smali", ".ids", ".res",
})
TEXT_SPECIAL_NAMES = frozenset({".gitignore", "LICENSE", "BUILD", "NEMESIS.data", "SHA256SUMS"})
SKIP_WALK_DIRS = frozenset({".git", "target", ".pytest_cache", "build"})

FAST_TEST_FORBIDDEN_EXACT = frozenset({
    "README.md",
    "docs/CHANGELOG_KO.md",
    "docs/USER_GUIDE_KO.md",
    "docs/INSTALL_AND_SAFEMODE_KO.md",
    "docs/ARCHITECTURE_KO.md",
    "docs/PORTING_KO.md",
    "docs/RESEARCH_KO.md",
    "docs/VERIFICATION_KO.md",
    "docs/CONNECTION_CHECK_KO.md",
    "docs/PRIVATE_VAULT_SETUP_KO.md",
    "packaging/reference.sha256",
})
FAST_TEST_FORBIDDEN_PREFIXES = (
    "docs/changelogs/",
    "artifacts/usb/",
    "profiles/",
)

REQUIRED_VAULT_GITIGNORE = (
    "stock/",
    "keys/",
    "withheld/",
    "logs/",
    "dist/",
    "*.jks",
    "signing-password.txt",
)
ALLOWED_VAULT_ROOT_FILES = frozenset({".gitignore", "MANIFEST.json", "README_KO.md"})

REPO_PIN_TARGETS = {
    "dp-manager/DClimateBinder.jar": "packaging/runtime/dp-manager/DClimateBinder.jar",
    "dp-manager/DTbtBinder.jar": "packaging/runtime/dp-manager/DTbtBinder.jar",
    "dp-manager/DanpungManager.apk": "artifacts/DanpungManager.apk",
    "dp-manager/pattern.jar": "packaging/runtime/dp-manager/pattern.jar",
    "dp-usbwifi/provider.jar": "packaging/runtime/dp-usbwifi/provider.jar",
    "src/kr-livepatch/prebuilt/lp-danpung.tpl": "src/kr-livepatch/prebuilt/lp-danpung.tpl",
    "src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl":
        "src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl",
    "profiles/hyundai/neev/kor/260902/porter-pins.json":
        "profiles/hyundai/neev/kor/260902/porter-pins.json",
    "profiles/hyundai/neev/kor/261103/porter-pins.json":
        "profiles/hyundai/neev/kor/261103/porter-pins.json",
}


def _sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _run_git(repo: Path, args: list[str]) -> subprocess.CompletedProcess:
    commands = ["git"]
    if os.name == "posix" and (repo / ".git").is_file() and shutil.which("git.exe"):
        commands.append("git.exe")
    last: subprocess.CompletedProcess | None = None
    for command in commands:
        try:
            proc = subprocess.run(
                [command, *args], cwd=repo, capture_output=True, text=True,
                encoding="utf-8", errors="replace", timeout=30,
            )
        except FileNotFoundError:
            continue
        last = proc
        if proc.returncode == 0:
            return proc
    if last is not None:
        return last
    raise RuntimeError("git 실행 파일을 찾을 수 없습니다")


def _result(name: str, status: str, errors: list[str] | None = None, **details) -> dict:
    return {"name": name, "status": status, "errors": list(errors or ()), **details}


def check_git_clean(repo: Path, *, allow_untracked: bool = False) -> dict:
    repo = Path(repo).resolve()
    if not (repo / ".git").exists():
        return _result("git_clean", "FAIL", [f"Git 저장소가 아닙니다: {repo}"], dirty_files=[])
    proc = _run_git(repo, ["status", "--porcelain"])
    if proc.returncode != 0:
        return _result("git_clean", "FAIL", [f"git status 실패: {proc.stderr.strip()}"], dirty_files=[])
    dirty: list[str] = []
    for line in proc.stdout.splitlines():
        if not line.strip():
            continue
        if allow_untracked and line.startswith("?? "):
            continue
        dirty.append(line)
    if dirty:
        return _result("git_clean", "FAIL", [f"작업트리 미정리 항목 {len(dirty)}건: {dirty[:10]}"], dirty_files=dirty)
    return _result("git_clean", "PASS", dirty_files=[])


def check_no_pyc(repo: Path) -> dict:
    repo = Path(repo).resolve()
    found: list[str] = []
    for dirpath, dirnames, filenames in os.walk(repo):
        rel_dir = Path(dirpath).relative_to(repo)
        pruned: list[str] = []
        for d in sorted(dirnames):
            if d in SKIP_WALK_DIRS:
                continue
            if d == "__pycache__":
                found.append((rel_dir / d).as_posix() + "/")
                continue
            pruned.append(d)
        dirnames[:] = pruned
        for fname in sorted(filenames):
            if fname.endswith((".pyc", ".pyo")):
                found.append((rel_dir / fname).as_posix())
    if found:
        return _result("no_pyc", "FAIL", [f"Python 바이트코드 캐시 발견 ({len(found)}건): {found[:10]}"], found=found)
    return _result("no_pyc", "PASS", found=[])


def _is_text_candidate(path: Path) -> bool:
    return path.suffix in TEXT_EXTENSIONS or path.name in TEXT_SPECIAL_NAMES


def check_text_hygiene(repo: Path, *, files: list[Path] | None = None) -> dict:
    repo = Path(repo).resolve()
    candidates: list[Path] = []
    if files is not None:
        candidates = [Path(p) for p in files]
    elif (repo / ".git").exists():
        proc = _run_git(repo, ["ls-files", "-z"])
        if proc.returncode != 0:
            return _result("text_hygiene", "FAIL", [f"git ls-files 실패: {proc.stderr.strip()}"], checked_files=0)
        seen: set[Path] = set()
        for rel in proc.stdout.split("\0"):
            if not rel:
                continue
            p = repo / rel
            if p.is_file() and _is_text_candidate(p):
                seen.add(p)
                candidates.append(p)
        untracked = _run_git(repo, ["ls-files", "--others", "--exclude-standard", "-z"])
        if untracked.returncode == 0:
            for rel in untracked.stdout.split("\0"):
                if not rel:
                    continue
                p = repo / rel
                if p.is_file() and p not in seen and _is_text_candidate(p):
                    candidates.append(p)
    else:
        for dirpath, dirnames, filenames in os.walk(repo):
            dirnames[:] = sorted(d for d in dirnames if d not in SKIP_WALK_DIRS and d != "__pycache__")
            for fname in sorted(filenames):
                p = Path(dirpath, fname)
                if _is_text_candidate(p):
                    candidates.append(p)

    errors: list[str] = []
    checked = 0
    for path in sorted(candidates):
        if not path.is_file():
            continue
        checked += 1
        rel = path.relative_to(repo).as_posix() if path.is_relative_to(repo) else str(path)
        raw = path.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            errors.append(f"UTF-8 BOM 금지: {rel}")
        if b"\r" in raw:
            errors.append(f"CR/CRLF 줄바꿈 금지 (LF 전용): {rel}")
        try:
            raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            errors.append(f"UTF-8 디코딩 오류: {rel} ({exc})")
    status = "FAIL" if errors else "PASS"
    return _result("text_hygiene", status, errors, checked_files=checked)


def _valid_commit_email(address: str) -> bool:
    """기본적인 공개 이메일 형식과 GitHub의 +계정[bot] 주소를 검사한다."""
    local, _, domain = address.partition("@")
    if not EMAIL_LOCAL.fullmatch(local) or not domain or not address.isprintable():
        return False
    try:
        labels = domain.encode("idna").decode("ascii").lower().split(".")
    except UnicodeError:
        return False
    if len(labels) < 2 or labels[-1].isdigit() or labels[-1] in {"invalid", "localhost"}:
        return False
    if domain.lower() in {"example.com", "example.org", "example.net"} and local.lower() in {
        "me", "you", "user", "test", "name", "username", "yourname",
    }:
        return False
    return all(DOMAIN_LABEL.fullmatch(label) for label in labels)


def check_commit_attribution(
    repo: Path,
    *,
    commit_range: str | None = None,
    count: int = 1,
    allowed_emails: frozenset[str] | None = None,
    name_regex: str | None = None,
) -> dict:
    """Git 메타데이터의 형식을 검사한다. 계정 소유권이나 서명을 인증하지 않는다.

    기여자의 커밋을 관리자가 병합할 수 있으므로 두 역할을 각각 검사한다.
    별도 정책을 적용하는 호출자는 이메일 허용 목록과 이름 패턴을 추가할 수 있다.
    """
    repo = Path(repo).resolve()
    if not (repo / ".git").exists():
        return _result("commit_attribution", "FAIL", [f"Git 저장소가 아닙니다: {repo}"], checked_commits=0)
    cmd = ["log", "-z", "--no-show-signature", "--no-notes", "--format=%H%x1f%an%x1f%ae%x1f%cn%x1f%ce"]
    if commit_range is not None:
        if not commit_range.strip() or commit_range.startswith("-"):
            return _result("commit_attribution", "FAIL", ["잘못된 커밋 범위"], checked_commits=0)
        cmd.extend(["--end-of-options", commit_range])
    else:
        if count < 1:
            return _result("commit_attribution", "FAIL", ["검사할 커밋 수는 1 이상이어야 합니다"], checked_commits=0)
        cmd.extend(["-n", str(count)])
    try:
        proc = _run_git(repo, [*cmd, "--"])
    except (OSError, RuntimeError, subprocess.TimeoutExpired):
        return _result("commit_attribution", "FAIL", ["git log 실행 실패"], checked_commits=0)
    if proc.returncode != 0:
        return _result("commit_attribution", "FAIL", ["git log 실패: 검사 범위를 확인하세요"], checked_commits=0)
    if not proc.stdout:
        return _result("commit_attribution", "FAIL", ["검사할 커밋이 없습니다"], checked_commits=0)

    records = proc.stdout.removesuffix("\0").split("\0")
    pattern = re.compile(name_regex) if name_regex is not None else None
    errors: list[str] = []
    for record in records:
        parts = record.split("\x1f")
        if len(parts) != 5 or not re.fullmatch(r"[0-9a-f]{40}(?:[0-9a-f]{24})?", parts[0]):
            errors.append("커밋 메타데이터 파싱 오류")
            continue
        sha, an, ae, cn, ce = parts
        for role, name, email in (("작성자", an, ae), ("커미터", cn, ce)):
            normalized = " ".join(name.casefold().split())
            if (not name.isprintable() or "\ufffd" in name or not any(c.isalnum() for c in name)
                    or normalized in BANNED_AUTHOR_NAMES or (pattern and not pattern.fullmatch(name))):
                errors.append(f"{sha[:8]}: {role} 이름을 확인하세요")
            if not _valid_commit_email(email) or (allowed_emails is not None and email not in allowed_emails):
                errors.append(f"{sha[:8]}: {role} 이메일을 확인하세요")
    status = "FAIL" if errors else "PASS"
    return _result("commit_attribution", status, errors, checked_commits=len(records))


def _collect_changed_paths(
    repo: Path, base_ref: str | None = None, *, include_deletions: bool = True,
) -> list[str]:
    paths: set[str] = set()
    proc = _run_git(repo, ["status", "--porcelain"])
    if proc.returncode != 0:
        raise ValueError("git status 실패")
    for line in proc.stdout.splitlines():
        if len(line) < 4 or (not include_deletions and line[:2] in {" D", "D "}):
            continue
        entry = line[3:].strip()
        if " -> " in entry:
            entry = entry.split(" -> ", 1)[1].strip()
        entry = entry.strip('"')
        if entry:
            paths.add(entry.replace("\\", "/"))
    if base_ref is not None:
        if not base_ref.strip() or base_ref.startswith("-"):
            raise ValueError("잘못된 --base-ref")
        # An official cleanup may remove old, non-shippable files. Check every
        # destination, including renames, and keep protected deletions in fast-test.
        flags = [] if include_deletions else ["--diff-filter=d"]
        diff = _run_git(repo, ["diff", "--name-only", "--no-renames", *flags,
                               "--end-of-options", f"{base_ref}...HEAD", "--"])
        if diff.returncode != 0:
            raise ValueError("git diff 실패: --base-ref와 공통 조상을 확인하세요")
        for line in diff.stdout.splitlines():
            if line.strip():
                paths.add(line.strip().replace("\\", "/"))
    return sorted(paths)


def check_tier_scope_guard(
    repo: Path,
    *,
    tier: str = "fast-test",
    changed_files: list[str] | None = None,
    base_ref: str | None = None,
) -> dict:
    if tier not in fmt.BUILD_TIERS:
        return _result("tier_scope_guard", "FAIL", [f"알 수 없는 빌드 티어: {tier!r} (허용: {sorted(fmt.BUILD_TIERS)})"],
                       tier=tier, checked_files=0)
    repo = Path(repo).resolve()
    if changed_files is None:
        if not (repo / ".git").exists():
            return _result("tier_scope_guard", "FAIL", [f"Git 저장소가 아닙니다: {repo}"], tier=tier, checked_files=0)
        try:
            paths = _collect_changed_paths(repo, base_ref=base_ref, include_deletions=tier == "fast-test")
        except ValueError as exc:
            return _result("tier_scope_guard", "FAIL", [str(exc)], tier=tier, checked_files=0)
        except (OSError, RuntimeError, subprocess.TimeoutExpired):
            return _result("tier_scope_guard", "FAIL", ["변경 경로 조회 실패"], tier=tier, checked_files=0)
    else:
        paths = sorted(p.replace("\\", "/").removeprefix("./") for p in changed_files if p)

    errors: list[str] = []
    for raw_path in paths:
        posix = PurePosixPath(raw_path).as_posix()
        parts = PurePosixPath(posix).parts
        name = parts[-1] if parts else ""
        if (
            "Danpung-private" in parts
            or name == "signing-password.txt"
            or name.endswith((".jks", ".keystore", ".pk8", ".pem", ".odex", ".pyc", ".pyo"))
            or "__pycache__" in parts
            or (name.endswith(".apk") and posix != "artifacts/DanpungManager.apk")
        ):
            errors.append(f"공개 저장소 절대 금지 경로/파일: {posix}")
            continue
        if tier == "fast-test":
            if posix in FAST_TEST_FORBIDDEN_EXACT or posix.startswith(FAST_TEST_FORBIDDEN_PREFIXES):
                errors.append(f"fast-test 티어 수정 금지 경로(정식 릴리스 전용): {posix}")
    status = "FAIL" if errors else "PASS"
    return _result("tier_scope_guard", status, errors, tier=tier, checked_files=len(paths))


def check_pins_consistency(
    repo: Path,
    *,
    tier: str = "fast-test",
    d_native_dir: Path | None = None,
) -> dict:
    if tier not in fmt.BUILD_TIERS:
        return _result("pins_consistency", "FAIL", [f"알 수 없는 빌드 티어: {tier!r}"], tier=tier)
    repo = Path(repo).resolve()
    errors: list[str] = []

    pins_path = repo / "packaging/binary-pins.json"
    files_path = repo / "packaging/files.json"
    ref_sha_path = repo / "packaging/reference.sha256"
    ref_profile_path = repo / "profiles/hyundai/neev/kor/260902/profile.json"
    mgr_release_path = repo / "toolchain/manager/release.json"

    for req in (pins_path, files_path, ref_sha_path, ref_profile_path):
        if not req.is_file():
            errors.append(f"필수 메타 파일 누락: {req.relative_to(repo).as_posix()}")
    if errors:
        return _result("pins_consistency", "FAIL", errors, tier=tier)

    try:
        pins = json.loads(pins_path.read_text(encoding="utf-8"))
        files_map = json.loads(files_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        return _result("pins_consistency", "FAIL", [f"JSON 파싱 실패: {exc}"], tier=tier)

    for member, src_rel in sorted(files_map.items()):
        src_path = repo / src_rel
        if not src_path.is_file():
            errors.append(f"packaging/files.json 대상 누락: {member} -> {src_rel}")

    for pin_key, rel_path in sorted(REPO_PIN_TARGETS.items()):
        target = repo / rel_path
        want = pins.get(pin_key)
        if not want:
            errors.append(f"binary-pins.json 키 누락: {pin_key}")
            continue
        if not target.is_file():
            errors.append(f"핀 대상 파일 누락: {rel_path}")
            continue
        actual = _sha256_file(target)
        if actual != want:
            errors.append(f"핀 SHA-256 불일치 ({pin_key}): got {actual[:12]}, want {want[:12]}")

    want_ref_sha = ref_sha_path.read_text(encoding="utf-8").strip()
    actual_ref_sha = _sha256_file(ref_profile_path)
    if actual_ref_sha != want_ref_sha:
        errors.append(f"packaging/reference.sha256 불일치: got {actual_ref_sha[:12]}, want {want_ref_sha[:12]}")

    if mgr_release_path.is_file():
        try:
            mgr = json.loads(mgr_release_path.read_text(encoding="utf-8"))
        except (OSError, UnicodeError, json.JSONDecodeError) as exc:
            errors.append(f"toolchain/manager/release.json 파싱 실패: {exc}")
            return _result("pins_consistency", "FAIL", errors, tier=tier)
        if not isinstance(mgr, dict):
            errors.append("toolchain/manager/release.json은 JSON 객체여야 합니다")
            return _result("pins_consistency", "FAIL", errors, tier=tier)
        if mgr.get("apk_sha256") != pins.get("dp-manager/DanpungManager.apk"):
            errors.append("toolchain/manager/release.json apk_sha256과 binary-pins.json 불일치")
        if tier == "official-release" and mgr.get("versionName") != fmt.VERSION:
            errors.append(
                f"official-release versionName 불일치: release.json={mgr.get('versionName')!r} != {fmt.VERSION!r}"
            )

    preun = repo / "packaging/runtime/scripts/preun.sh"
    conf = repo / "packaging/runtime/files/settings-default.conf"
    schema = repo / "src/d-native/schema/danpung_contract.toml"
    if preun.is_file() and conf.is_file() and schema.is_file():
        try:
            fmt.settings_contract(None, preun.read_bytes(), conf.read_bytes(), schema_path=schema)
        except SystemExit as exc:
            errors.append(f"settings_contract 실패: {exc}")

    if d_native_dir is not None:
        ddir = Path(d_native_dir).resolve()
        if not (ddir / "bin").is_dir():
            for manifest in sorted(ddir.glob("*/SHA256SUMS")):
                if (manifest.parent / "bin/DCore").is_file():
                    ddir = manifest.parent
                    break
        for rel in ("bin/DCore", *fmt.ACTIVE_D_LIBS):
            p = ddir / rel
            pin_key = "d-native/" + rel
            if not p.is_file():
                errors.append(f"D-native 산출물 누락: {p}")
            elif _sha256_file(p) != pins.get(pin_key):
                errors.append(f"D-native 핀 불일치 ({pin_key})")

    if tier == "official-release":
        contract_py = repo / "tools/d_native/contract.py"
        if contract_py.is_file():
            m = re.search(r'^BUILD_VERSION\s*=\s*"([^"]+)"', contract_py.read_text(encoding="utf-8"), re.M)
            if not m or m.group(1) != fmt.VERSION:
                errors.append(
                    f"official-release BUILD_VERSION 불일치: contract.py={m.group(1) if m else None!r} != {fmt.VERSION!r}"
                )
        for p_rel in (
            "profiles/hyundai/neev/kor/260902/porter-pins.json",
            "profiles/hyundai/neev/kor/261103/porter-pins.json",
            "profiles/hyundai/neev/kor/261103/profile.json",
            "profiles/hyundai/ax1/kor/261103/profile.json",
            "profiles/hyundai/nx4/kor/261103/profile.json",
            "profiles/kia/cvev/kor/261103/profile.json",
            "profiles/hyundai/ceev/kor/261103/profile.json",
        ):
            pp = repo / p_rel
            if pp.is_file():
                doc = json.loads(pp.read_text(encoding="utf-8"))
                if doc.get("package_version") != fmt.PACKAGE_VERSION:
                    errors.append(
                        f"official-release package_version 불일치 ({p_rel}): "
                        f"{doc.get('package_version')!r} != {fmt.PACKAGE_VERSION!r}"
                    )

    status = "FAIL" if errors else "PASS"
    return _result("pins_consistency", status, errors, tier=tier)


def check_archive_contract(
    archive: Path | None,
    *,
    tier: str | None = None,
    require_archive: bool = False,
) -> dict:
    if tier is not None and tier not in fmt.BUILD_TIERS:
        return _result("archive_contract", "FAIL", [f"알 수 없는 빌드 티어: {tier!r}"])
    if archive is None:
        if require_archive:
            return _result("archive_contract", "FAIL", ["검사할 설치 ZIP(--archive)이 지정되지 않았습니다"])
        return _result("archive_contract", "SKIP", archive=None)
    apath = Path(archive).resolve()
    if not apath.is_file():
        return _result("archive_contract", "FAIL", [f"설치 ZIP을 찾을 수 없습니다: {apath}"], archive=str(apath))

    errors: list[str] = []
    try:
        outer = fmt.read_zip(apath.read_bytes())
        fmt.verify_no_outer_sources(outer)
    except SystemExit as exc:
        return _result("archive_contract", "FAIL", [f"외부 ZIP 구조 오류: {exc}"], archive=str(apath))

    if set(outer) != fmt.OUTER_INSTALL_MEMBERS:
        errors.append(f"외부 ZIP 멤버가 3멤버 계약과 다릅니다: {sorted(outer)}")
        return _result("archive_contract", "FAIL", errors, archive=str(apath))

    try:
        receipt = json.loads(outer["BUILD_RECEIPT.json"].decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        return _result("archive_contract", "FAIL", [f"BUILD_RECEIPT.json 파싱 오류: {exc}"], archive=str(apath))

    if receipt.get("outer_sources") != 0:
        errors.append(f"BUILD_RECEIPT.json outer_sources != 0: {receipt.get('outer_sources')!r}")
    inner_bytes = outer["packages/danpung.zip"]
    if fmt.sha256(inner_bytes) != receipt.get("package_sha256"):
        errors.append("BUILD_RECEIPT.json package_sha256 불일치")
    try:
        members = fmt.read_zip(inner_bytes)
    except SystemExit as exc:
        errors.append(f"내부 packages/danpung.zip 구조 오류: {exc}")
        return _result("archive_contract", "FAIL", errors, archive=str(apath))

    expected_members = {k: fmt.sha256(v) for k, v in sorted(members.items())}
    if receipt.get("members") != expected_members:
        errors.append("BUILD_RECEIPT.json members SHA-256 목록 불일치")

    computed_payload = fmt.payload_sha256(members)
    if receipt.get("payload_sha256") != computed_payload:
        errors.append(
            f"BUILD_RECEIPT.json payload_sha256 불일치: "
            f"got {str(receipt.get('payload_sha256'))[:12]!r}, want {computed_payload[:12]!r}"
        )

    build_tier = receipt.get("build_tier")
    if build_tier not in fmt.BUILD_TIERS:
        errors.append(f"BUILD_RECEIPT.json build_tier 오류: {build_tier!r}")
    elif tier is not None and build_tier != tier:
        errors.append(f"BUILD_RECEIPT.json build_tier({build_tier!r}) != 요청 티어({tier!r})")

    if receipt.get("version") != fmt.VERSION or receipt.get("wave") != fmt.WAVE:
        errors.append(
            f"BUILD_RECEIPT.json version/wave 불일치: "
            f"{receipt.get('version')!r}/{receipt.get('wave')!r} != {fmt.VERSION!r}/{fmt.WAVE!r}"
        )

    build_raw = members.get("BUILD", b"").decode("ascii", "replace")
    line1_words = build_raw.splitlines()[0].split() if build_raw.splitlines() else []
    if not line1_words or line1_words[0] != fmt.LABEL:
        errors.append(f"BUILD 1행 라벨 불일치: {line1_words[:1]!r} != [{fmt.LABEL!r}]")
    variant = receipt.get("package_variant")
    if f"variant={variant}" not in line1_words:
        errors.append(f"BUILD 1행에 variant={variant} 누락")
    if build_tier in fmt.BUILD_TIERS and f"tier={build_tier}" not in line1_words:
        errors.append(f"BUILD 1행에 tier={build_tier} 누락")
    if f"wave={fmt.WAVE}" not in line1_words:
        errors.append(f"BUILD 1행에 wave={fmt.WAVE} 누락")

    universal_test = build_tier == "fast-test" and variant == "universal"
    try:
        native = fmt.native_receipt(receipt)
        if native != (fmt.DEX_NATIVE_TOOL in members):
            errors.append("Native 영수증과 ARM DEX 포터 구성 불일치")
        if native:
            fmt.validate_native_build(members.get("BUILD", b""), build_tier)
    except ValueError as exc:
        errors.append(str(exc))
        native = False
    try:
        full_fast = fmt.all_fast_test_receipt(receipt)
    except ValueError as exc:
        errors.append(str(exc))
        full_fast = False
    if not universal_test and ("universal_test" in receipt or "universal_test=1" in line1_words):
        errors.append("Universal 시험 전용 표시가 다른 아카이브에 있습니다")
    if build_tier == "fast-test":
        if receipt.get("test_build") is not True or variant not in ("fast", "universal", "native"):
            errors.append("fast-test 아카이브에는 test_build=True 및 Fast·Universal·Native 구분이 필요합니다")
        if universal_test:
            if (receipt.get("universal_test") is not True or "universal_test=1" not in line1_words
                    or receipt.get("dex_engine") != "dex" or receipt.get("host_os") != "linux"
                    or receipt.get("qemu_arm_verified") is not True
                    or any(k in receipt for k in ("vehicles", "fast_delta_count", "neev040_fast_test",
                                                  "neev_fast_test", "neev_ax1_fast_test"))):
                errors.append("Universal 시험 표시·엔진·ARM 검증 또는 전체 차종 범위 불일치")
        elif full_fast:
            fields = [s for s in line1_words if s.partition("=")[0] in ("tier", "variant", "build_tier", "test_build")]
            if sorted(fields) != ["tier=fast-test", "variant=fast"]:
                errors.append("전체 Fast 시험본의 BUILD 표시 불일치")
        elif not native and receipt.get("fast_delta_count") not in (7, 14, 28):
            errors.append(f"fast-test fast_delta_count 범위 오류: {receipt.get('fast_delta_count')!r}")
    elif build_tier == "official-release":
        if variant not in ("fast", "universal", "native"):
            errors.append("official-release 아카이브의 설치 방식이 올바르지 않습니다")
        if receipt.get("test_build"):
            errors.append("official-release 아카이브에 test_build=True가 설정되었습니다")
        if variant == "fast" and receipt.get("fast_delta_count") != fmt.OFFICIAL_FAST_DELTA_COUNT:
            errors.append(f"official-release Fast 델타 수 오류: {receipt.get('fast_delta_count')!r} != {fmt.OFFICIAL_FAST_DELTA_COUNT}")

    try:
        meta = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
        fmt.check_livepatch_scripts(members, meta["hooks"])
    except SystemExit as exc:
        errors.append(f"NEMESIS.data/스크립트 계약 위반: {exc}")

    status = "FAIL" if errors else "PASS"
    return _result(
        "archive_contract", status, errors,
        archive=str(apath), build_tier=build_tier, package_variant=variant,
        payload_sha256=computed_payload,
    )


def check_private_vault_hygiene(private_dir: Path | None, *, require_vault: bool = False) -> dict:
    resolved = Path(private_dir).resolve() if private_dir is not None else find_private_vault()
    if resolved is None or not resolved.is_dir():
        if require_vault:
            return _result("private_vault_hygiene", "FAIL", ["비공개 동반 볼트를 찾을 수 없습니다"])
        return _result("private_vault_hygiene", "SKIP", private_dir=None)

    errors: list[str] = []
    manifest_path = resolved / "MANIFEST.json"
    if not manifest_path.is_file():
        errors.append("MANIFEST.json 누락")
    else:
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
            if not isinstance(manifest, dict) or not isinstance(manifest.get("inventory_excludes"), list):
                errors.append("MANIFEST.json schema/inventory_excludes 형식 오류")
        except (OSError, json.JSONDecodeError) as exc:
            errors.append(f"MANIFEST.json 파싱 실패: {exc}")

    gitignore_path = resolved / ".gitignore"
    if not gitignore_path.is_file():
        errors.append(".gitignore 누락")
    else:
        gi_lines = {line.strip() for line in gitignore_path.read_text(encoding="utf-8").splitlines()}
        missing_gi = [rule for rule in REQUIRED_VAULT_GITIGNORE if rule not in gi_lines]
        if missing_gi:
            errors.append(f".gitignore 필수 차단 규칙 누락: {missing_gi}")

    stray_root = sorted(
        entry.name for entry in resolved.iterdir()
        if entry.is_file() and entry.name not in ALLOWED_VAULT_ROOT_FILES
    )
    if stray_root:
        errors.append(f"비공개 볼트 루트에 미허용 파일 잔존: {stray_root[:10]}")

    if (resolved / ".git").exists():
        proc = _run_git(resolved, ["remote"])
        if proc.returncode != 0:
            errors.append(f"비공개 볼트 git remote 검사 실패: {proc.stderr.strip()}")
        elif proc.stdout.strip():
            errors.append(f"비공개 볼트에 Git 원격(remote)이 등록됨 (절대 금지): {proc.stdout.strip().splitlines()}")

    pyc_hits: list[str] = []
    for dirpath, dirnames, filenames in os.walk(resolved):
        rel_dir = Path(dirpath).relative_to(resolved)
        pruned: list[str] = []
        for d in sorted(dirnames):
            if d == ".git":
                continue
            if d == "__pycache__":
                pyc_hits.append((rel_dir / d).as_posix() + "/")
                continue
            pruned.append(d)
        dirnames[:] = pruned
        for fname in sorted(filenames):
            if fname.endswith((".pyc", ".pyo")):
                pyc_hits.append((rel_dir / fname).as_posix())
    if pyc_hits:
        errors.append(f"비공개 볼트 내 Python 캐시 잔존: {pyc_hits[:10]}")

    history_dir = resolved / "history"
    if history_dir.is_dir():
        sop_path = history_dir / "sop/ORCHESTRATION_SOP_KO.md"
        if not sop_path.is_file():
            errors.append("비공개 오케스트레이션 SOP 누락: history/sop/ORCHESTRATION_SOP_KO.md")

    md_files: list[Path] = []
    if (resolved / "README_KO.md").is_file():
        md_files.append(resolved / "README_KO.md")
    if history_dir.is_dir():
        md_files.extend(sorted(history_dir.rglob("*.md")))
    for md in md_files:
        raw = md.read_bytes()
        rel = md.relative_to(resolved).as_posix()
        if raw.startswith(b"\xef\xbb\xbf"):
            errors.append(f"비공개 Markdown UTF-8 BOM 금지: {rel}")
        if b"\r" in raw:
            errors.append(f"비공개 Markdown CR/CRLF 금지: {rel}")
        try:
            raw.decode("utf-8")
        except UnicodeDecodeError:
            errors.append(f"비공개 Markdown UTF-8 오류: {rel}")

    pw_file = resolved / "keys/danpung-control/signing-password.txt"
    if pw_file.is_file():
        secret = pw_file.read_text(encoding="utf-8", errors="ignore").strip()
        if secret:
            secret_sha = hashlib.sha256(secret.encode("utf-8")).hexdigest().lower()
            scan_targets: list[Path] = [p for p in (resolved / "README_KO.md", manifest_path) if p.is_file()]
            if history_dir.is_dir():
                scan_targets.extend(sorted(history_dir.rglob("*.md")))
                scan_targets.extend(sorted(history_dir.rglob("*.json")))
            for target in scan_targets:
                try:
                    text = target.read_text(encoding="utf-8", errors="ignore")
                except OSError:
                    continue
                if secret in text or secret_sha in text.lower():
                    errors.append(f"서명 비밀번호 또는 그 해시 노출 감지: {target.relative_to(resolved).as_posix()}")

    status = "FAIL" if errors else "PASS"
    return _result("private_vault_hygiene", status, errors, private_dir=str(resolved))


def run_all(
    *,
    repo: Path = ROOT,
    phase: str = "preflight",
    tier: str = "fast-test",
    private_dir: Path | None = None,
    archive: Path | None = None,
    d_native_dir: Path | None = None,
    checks: tuple[str, ...] | list[str] | None = None,
    commit_range: str | None = None,
    commit_count: int = 1,
    base_ref: str | None = None,
    allow_untracked: bool = False,
    require_archive: bool = False,
    require_vault: bool = False,
) -> dict:
    selected = list(ALL_CHECKS) if not checks else list(checks)
    unknown = sorted(set(selected) - set(ALL_CHECKS))
    if unknown:
        raise ValueError(f"알 수 없는 점검 항목: {unknown}")

    results: list[dict] = []
    for name in selected:
        if name == "git_clean":
            res = check_git_clean(repo, allow_untracked=allow_untracked)
        elif name == "no_pyc":
            res = check_no_pyc(repo)
        elif name == "text_hygiene":
            res = check_text_hygiene(repo)
        elif name == "commit_attribution":
            res = check_commit_attribution(repo, commit_range=commit_range, count=commit_count)
        elif name == "tier_scope_guard":
            res = check_tier_scope_guard(repo, tier=tier, base_ref=base_ref)
        elif name == "pins_consistency":
            res = check_pins_consistency(repo, tier=tier, d_native_dir=d_native_dir)
        elif name == "archive_contract":
            res = check_archive_contract(
                archive, tier=tier, require_archive=require_archive or (phase == "postflight" and archive is not None),
            )
        elif name == "private_vault_hygiene":
            res = check_private_vault_hygiene(private_dir, require_vault=require_vault)
        else:
            raise ValueError(f"처리되지 않은 점검 항목: {name}")
        results.append(res)

    failed = [r["name"] for r in results if r["status"] == "FAIL"]
    skipped = [r["name"] for r in results if r["status"] == "SKIP"]
    passed = [r["name"] for r in results if r["status"] == "PASS"]
    return {
        "schema": 1,
        "phase": phase,
        "tier": tier,
        "status": "FAIL" if failed else "PASS",
        "passed": passed,
        "failed": failed,
        "skipped": skipped,
        "checks": results,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phase", choices=("preflight", "postflight"), default="preflight")
    parser.add_argument("--tier", choices=sorted(fmt.BUILD_TIERS), default="fast-test")
    parser.add_argument("--repo", type=Path, default=ROOT)
    parser.add_argument("--private-dir", type=Path, default=None)
    parser.add_argument("--archive", type=Path, default=None)
    parser.add_argument("--d-native-dir", type=Path, default=None)
    parser.add_argument("--checks", default="all", help="all 또는 쉼표 구분 점검명: " + ",".join(ALL_CHECKS))
    parser.add_argument("--commit-range", default=None, help="작성자·커미터를 검사할 Git 범위 (예: main..HEAD, 빈 결과는 실패)")
    parser.add_argument("--commit-count", type=int, default=1, help="commit_attribution 최근 커밋 수 (기본 1)")
    parser.add_argument("--base-ref", default=None, help="tier_scope_guard 기준 Git ref")
    parser.add_argument("--allow-untracked", action="store_true")
    parser.add_argument("--require-archive", action="store_true")
    parser.add_argument("--require-vault", action="store_true")
    parser.add_argument("--json", action="store_true", dest="as_json")
    args = parser.parse_args(argv)

    selected = None if args.checks == "all" else [c.strip() for c in args.checks.split(",") if c.strip()]
    try:
        report = run_all(
            repo=args.repo,
            phase=args.phase,
            tier=args.tier,
            private_dir=args.private_dir,
            archive=args.archive,
            d_native_dir=args.d_native_dir,
            checks=selected,
            commit_range=args.commit_range,
            commit_count=args.commit_count,
            base_ref=args.base_ref,
            allow_untracked=args.allow_untracked,
            require_archive=args.require_archive,
            require_vault=args.require_vault,
        )
    except ValueError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1

    if args.as_json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        for item in report["checks"]:
            print(f"[{item['status']:4s}] {item['name']}")
            for err in item["errors"]:
                print(f"       - {err}")
        print(
            f"RESULT={report['status']} phase={report['phase']} tier={report['tier']} "
            f"pass={len(report['passed'])} skip={len(report['skipped'])} fail={len(report['failed'])}"
        )
    return 0 if report["status"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())
