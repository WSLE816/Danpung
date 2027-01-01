#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""ARM 산출물을 실행한 호스트에서 빌드하고 KitKat 호환성을 검증한다. QEMU 시험은 Linux에서만 실행한다."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve()
ROOT = HERE.parents[1]
sys.path[:0] = [str(HERE.parent / "d_native"), str(ROOT / "toolchain/chain"), str(ROOT)]
from build import DEFAULT_WAVE, PRODUCT_NAMES, build, dcore_metadata, linker, rust_tools
from contract import NATIVE, generate
from elf import ArmElf, JNI_ROWS, MAX_DCORE_BYTES, PRODUCT_SIZE_LIMITS, MAX_PRODUCT_BYTES, check_product_size, check_product_total, require
from fetch_tools import DEFAULT_CACHE
from kitkat_fixture import build_imports, verify_fixture

SCHEMA = NATIVE / "schema/kitkat19_symbols.json"


def run_text(*args):
    return subprocess.check_output(args, text=True).strip()


def to_wsl_path(path: Path) -> str:
    text = str(path.resolve())
    match = re.fullmatch(r"([A-Za-z]):[\\/](.*)", text)
    if match:
        return "/mnt/" + match.group(1).lower() + "/" + match.group(2).replace("\\", "/")
    return run_text("wsl", "-e", "wslpath", "-u", text)


def reexec_in_wsl(args, fixtures: Path | None, products: Path | None = None) -> None:
    """경로를 변환해 WSL Linux에서 -I -B로 재실행한다. products를 주면 컴파일하지 않고 그 산출물의 QEMU 시험만 맡긴다."""
    cmd = ["wsl"]
    if args.wsl_distro:
        cmd.extend(["-d", args.wsl_distro])
    cmd.extend([
        "-e", "env", "PYTHONDONTWRITEBYTECODE=1", "python3", "-I", "-B",
        to_wsl_path(HERE),
        "--wave", args.wave,
        "--output", to_wsl_path(args.output),
    ])
    if args.verify:
        cmd.append("--verify")
    if args.fast:
        cmd.append("--fast")
    if args.report_pins:
        cmd.append("--report-pins")
    if fixtures is not None:
        cmd.extend(["--fixtures", to_wsl_path(fixtures)])
    if products is not None:
        cmd.extend(["--test-products", to_wsl_path(products)])
    code = subprocess.call(cmd)
    if code or products is None:
        raise SystemExit(code)


def fixtures_default():
    if vault := os.getenv("DANPUNG_PRIVATE"):
        return Path(vault) / "runtime-fixtures"
    common = ROOT / ".git"
    if common.is_file():
        path = common.read_text().strip().removeprefix("gitdir: ")
        if os.name != "nt" and len(path) > 1 and path[1] == ":":
            path = run_text("wslpath", "-u", path)
        # .git/worktrees/<name>
        common = (ROOT / path).resolve().parents[1]
    return common.parent.with_name(common.parent.name + "-private") / "runtime-fixtures"


def program(name, *candidates):
    for path in (shutil.which(name), *candidates):
        if path and Path(path).is_file():
            return Path(path)
    raise FileNotFoundError(name)


def check_sources():
    generate()
    for manifest in (*NATIVE.glob("crates/*/Cargo.toml"), *NATIVE.glob("guest/*/Cargo.toml"),
                     *(ROOT / "third_party/diplay-derived/crates").glob("*/Cargo.toml")):
        if manifest.parent.name != "d-core":
            source = (manifest.parent / "src/lib.rs").read_text(encoding="utf-8")
            require("#![no_std]" in source.splitlines(), f"{manifest.parent.name}: no_std")


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


BUILD_RECEIPT_NAME = "build-receipt.json"
NO_QEMU = {"g_elf5": False, "dcore_selftest": False}
D_NATIVE_SOURCE_IGNORE = frozenset({"target", "__pycache__", ".pytest_cache"})
_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


def publish(products, output, *, source_sha256: str | None = None, wave: str | None = None,
            qemu_tests: dict[str, bool] | None = None):
    """qemu_tests에는 방금 빌드한 산출물로 이 호스트가 실제로 실행한 QEMU 시험만 참으로 적는다. 재사용이면 None이다."""
    hashes = {name: sha(products / name) for name in PRODUCT_NAMES}
    sums = "".join(f"{value}  {key}\n" for key, value in hashes.items()).encode()
    src_digest = source_sha256 or d_native_source_digest(ROOT)
    receipt_doc = {
        "schema": 1,
        "wave": wave or DEFAULT_WAVE,
        "d_native_source_sha256": src_digest,
        "products": hashes,
        "host_os": "windows-native" if os.name == "nt" else "linux",
        "qemu_tests": qemu_tests or NO_QEMU,
    }
    receipt_bytes = (json.dumps(receipt_doc, indent=2, sort_keys=True) + "\n").encode("utf-8")
    output.mkdir(parents=True, exist_ok=True)
    dest = output / hashlib.sha256(sums).hexdigest()[:16]
    if not dest.exists():
        with tempfile.TemporaryDirectory(dir=output) as tmp:
            stage = Path(tmp) / "products"
            (stage / "bin").mkdir(parents=True)
            for name in PRODUCT_NAMES:
                shutil.copy2(products / name, stage / name)
            (stage / "SHA256SUMS").write_bytes(sums)
            (stage / BUILD_RECEIPT_NAME).write_bytes(receipt_bytes)
            try:
                stage.rename(dest)
            except OSError:
                if not dest.is_dir():
                    raise
    require((dest / "SHA256SUMS").read_bytes() == sums and
            all(sha(dest / name) == digest for name, digest in hashes.items()), "기존 산출물 지문 불일치")
    receipt_path = dest / BUILD_RECEIPT_NAME
    if receipt_path.is_file():
        existing_receipt = json.loads(receipt_path.read_bytes())
        require(
            existing_receipt.get("d_native_source_sha256") == src_digest,
            "기존 산출물 build-receipt.json 소스 지문 불일치",
        )
    if qemu_tests is not None or not receipt_path.is_file():
        receipt_path.write_bytes(receipt_bytes)
    print(f"검증 산출물 {dest}", flush=True)


def checked_fixture(fixture_dir):
    for version in ("v039", "v040"):
        manifest = verify_fixture(fixture_dir / ("kitkat19-neev-" + version))
        print(f"{version}: 실물 ELF {len(manifest)}개 지문 확인", flush=True)
    return fixture_dir / "kitkat19-neev-v039"


def linux_tools():
    """(ARM 어셈블러, qemu-arm-static)"""
    bundle = Path.home() / "leafia-dev/toolchain"
    tools = [Path.home() / ".cache/danpung/arm-binutils-root", bundle / "arm-binutils-root"]
    assembler = program("arm-linux-gnueabi-as", *(t / "usr/bin/arm-linux-gnueabi-as" for t in tools))
    libdir = assembler.parents[1] / "lib/x86_64-linux-gnu"
    if libdir.is_dir():
        os.environ["LD_LIBRARY_PATH"] = str(libdir)
    return assembler, program("qemu-arm-static", bundle / "qemu-root/usr/bin/qemu-arm-static",
                              Path.home() / ".cache/danpung/qemu-root/usr/bin/qemu-arm-static")


def add_guest_files(products, scratch):
    """G-ELF5가 쓰는 시험 파일은 제품의 소스가 아니라 저장소의 시험 묶음 도구가 만든다."""
    from guest import GUEST_FILES
    subprocess.run([sys.executable, "-X", "utf8", "-I", "-B", ROOT / "tools/test_kit.py", "guest-files",
                    products / GUEST_FILES, scratch / "guest-build"], check=True)


def run_qemu_tests(scratch, fixture, products, stubs, assembler, lld, qemu):
    """실행한 시험을 돌려준다. fixture가 없으면 실물 링커 시험(G-ELF5)은 하지 않는다."""
    if fixture:
        from guest import verify as guest_verify
        guest_verify(scratch, fixture, products, stubs, assembler, lld, qemu)
        print("G-ELF5 OK", flush=True)
    subprocess.run([qemu, products / "bin/DCore", "selftest"], check=True, timeout=15)
    print("DCore selftest OK", flush=True)
    return {"g_elf5": fixture is not None, "dcore_selftest": True}


def check_pins(products, current_src, *, report=False):
    """제품과 소스가 배포 핀과 다르면 멈춘다. report이면 다른 항목을 알리기만 한다."""
    pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
    mismatches = [name for name in PRODUCT_NAMES if sha(products / name) != pins.get("d-native/" + name)]
    src_pin_ok = pins.get("d_native_source_sha256") == current_src
    if report:
        if mismatches:
            print(f"배포 지문과 다름: {', '.join(mismatches)}", flush=True)
        if not src_pin_ok:
            print("배포 소스 지문(d_native_source_sha256)과 다름", flush=True)
    else:
        require(not mismatches, f"배포 지문 불일치: {', '.join(mismatches)}")
        require(src_pin_ok, "배포 소스 지문(d_native_source_sha256) 불일치")


def linux_verify(fixture_dir, output, wave=DEFAULT_WAVE, *, fast=False, report_pins=False):
    check_sources()
    current_src = d_native_source_digest(ROOT)
    fixture = None if fast else checked_fixture(fixture_dir)
    _, _, lld = rust_tools()
    assembler, qemu = linux_tools()
    with tempfile.TemporaryDirectory(prefix="danpung-elf19-") as temp:
        scratch = Path(temp)
        products = scratch / "linux"
        stubs = scratch / "imports"
        build_imports(SCHEMA, stubs, assembler, lld)
        build(products, stubs, DEFAULT_CACHE, lint=not fast, wave=wave, guest=not fast, probe=not fast)
        print("G-ELF0 OK · G-ELF1 OK" + (" (fast)" if fast else ""), flush=True)
        verify_static_products(products, include_guest=not fast)
        if fixture:
            add_guest_files(products, scratch)
        ran = run_qemu_tests(scratch, fixture, products, stubs, assembler, lld, qemu)
        print("G-ELF2/3/6 OK (Linux)", flush=True)
        check_pins(products, current_src, report=fast or report_pins)
        print("G-ELF0..3,6 FAST PASS" if fast else "G-ELF0..3,5,6 PASS", flush=True)
        publish(products, output, source_sha256=current_src, wave=wave, qemu_tests=ran)


def test_products(given, fixture_dir, *, fast=False):
    """Windows에서 빌드한 산출물의 QEMU 시험만 실행한다. 제품은 다시 컴파일하지 않는다."""
    fixture = None if fast else checked_fixture(fixture_dir)
    lld = linker()
    assembler, qemu = linux_tools()
    with tempfile.TemporaryDirectory(prefix="danpung-elf19-") as temp:
        scratch = Path(temp)
        products = shutil.copytree(given, scratch / "products", copy_function=shutil.copyfile)
        for path in products.rglob("*"):
            path.chmod(0o755)
        for name in PRODUCT_NAMES:
            print(f"시험 대상 {name} SHA256={sha(products / name)}", flush=True)
        stubs = build_imports(SCHEMA, scratch / "imports", assembler, lld)
        run_qemu_tests(scratch, fixture, products, stubs, assembler, lld, qemu)


def windows_build(args, fixtures):
    """Windows에서 컴파일과 정적 관문을 끝낸다. QEMU 시험은 WSL에 맡기고, WSL을 막았으면 실행하지 않았다고 적는다."""
    check_sources()
    current_src = d_native_source_digest(ROOT)
    _, _, lld = rust_tools()
    fast, wave = args.fast, args.wave
    assembler = program("arm-none-eabi-as", DEFAULT_CACHE.parent / "arm-binutils-win/bin/arm-none-eabi-as.exe")
    with tempfile.TemporaryDirectory(prefix="danpung-elf19-") as temp:
        products = Path(temp) / "windows"
        stubs = build_imports(SCHEMA, Path(temp) / "imports", assembler, lld)
        build(products, stubs, DEFAULT_CACHE, lint=not fast, wave=wave, guest=not fast, probe=not fast)
        print("G-ELF0 OK · G-ELF1 OK" + (" (fast)" if fast else ""), flush=True)
        verify_static_products(products, include_guest=not fast)
        print("G-ELF2/3/6 OK (Windows)", flush=True)
        check_pins(products, current_src, report=fast or args.report_pins)
        if os.environ.get("DANPUNG_NO_WSL") == "1":
            print(f"QEMU 시험({'' if fast else 'G-ELF5, '}DCore selftest)은 실행하지 않았습니다(DANPUNG_NO_WSL=1). "
                  "출고 전에 Linux 시험 단계에서 실행해야 합니다.", flush=True)
        else:
            if not fast:
                add_guest_files(products, Path(temp))
            reexec_in_wsl(args, fixtures, products)
        publish(products, args.output, source_sha256=current_src, wave=wave, qemu_tests=NO_QEMU)


D_NATIVE_INPUT_PATHS = (
    "src/d-native",
    "third_party/diplay-derived",
    "src/kr-cpclimate/data",
    "src/kr-cptheme/data",
    "tools/d_native",
)


def d_native_source_digest(repo: Path = ROOT) -> str:
    """D-native 입력 소스 트리 전체(파일 경로+바이트)의 결정론적 SHA-256을 계산한다."""
    repo = Path(repo).resolve()
    entries: list[tuple[str, Path]] = []
    for rel_root in D_NATIVE_INPUT_PATHS:
        root_path = repo / rel_root
        if not root_path.exists():
            raise FileNotFoundError(f"D-native 입력 경로 누락: {rel_root}")
        if root_path.is_file():
            entries.append((root_path.relative_to(repo).as_posix(), root_path))
            continue
        for p in root_path.rglob("*"):
            if not p.is_file():
                continue
            rel = p.relative_to(repo).as_posix()
            parts = set(rel.split("/"))
            if parts & D_NATIVE_SOURCE_IGNORE or rel.endswith((".pyc", ".pyo")):
                continue
            entries.append((rel, p))
    if not entries:
        raise ValueError("D-native 입력 소스가 비어 있습니다.")
    h = hashlib.sha256()
    for rel, path in sorted(entries):
        data = path.read_bytes()
        h.update(rel.encode("utf-8"))
        h.update(b"\0")
        h.update(str(len(data)).encode("ascii"))
        h.update(b"\0")
        h.update(data)
        h.update(b"\0")
    return h.hexdigest()


def d_native_sources_clean(repo: Path = ROOT) -> bool:
    """D-native Rust 입력 트리에 미커밋 변경이 없는지 git status로 확인한다."""
    try:
        proc = subprocess.run(
            ["git", "status", "--porcelain", "--", *D_NATIVE_INPUT_PATHS],
            cwd=repo, capture_output=True, text=True, timeout=15,
        )
    except OSError:
        return False
    return proc.returncode == 0 and not proc.stdout.strip()


def _receipt_matches(
    root: Path,
    *,
    expected_source_sha256: str | None = None,
    expected_wave: str | None = None,
) -> bool:
    """Fail-Closed: build-receipt.json 부재·손상·소스/웨이브/산출물 해시 불일치를 모두 거부한다."""
    receipt_path = root / BUILD_RECEIPT_NAME
    if not receipt_path.is_file():
        return False
    try:
        doc = json.loads(receipt_path.read_bytes())
    except (OSError, UnicodeDecodeError, json.JSONDecodeError):
        return False
    if not isinstance(doc, dict) or doc.get("schema") != 1:
        return False
    src = doc.get("d_native_source_sha256")
    if not isinstance(src, str) or not _HEX64_RE.fullmatch(src):
        return False
    if expected_source_sha256 is not None and src != expected_source_sha256:
        return False
    if expected_wave is not None and doc.get("wave") != expected_wave:
        return False
    products = doc.get("products")
    if products is not None:
        if not isinstance(products, dict):
            return False
        for name in PRODUCT_NAMES:
            p = root / name
            if not p.is_file() or products.get(name) != sha(p):
                return False
    return True


def _candidate_d_native_roots(directory: Path) -> list[Path]:
    base = Path(directory)
    if not base.is_dir():
        return []
    rbase = base.resolve()
    seen: set[Path] = set()
    roots: list[Path] = []
    for cand in [rbase, *(m.parent.resolve() for m in sorted(rbase.glob("*/SHA256SUMS")))]:
        if cand not in seen and cand.is_dir():
            seen.add(cand)
            roots.append(cand)
    return roots


def verify_d_native_dir(
    directory: Path | str,
    *,
    pins: dict[str, str] | None = None,
    required_names: tuple[str, ...] | list[str] | set[str] = PRODUCT_NAMES,
    repo: Path = ROOT,
    expected_wave: str = DEFAULT_WAVE,
    require_pins: bool = True,
) -> Path:
    """외부 --d-native-dir 또는 출력 디렉터리의 현재 소스·웨이브·핀 출처를 Fail-Closed 검증한다."""
    base = Path(directory)
    roots = _candidate_d_native_roots(base)
    if not roots:
        raise ValueError(
            f"D-native 산출물 디렉터리를 찾을 수 없습니다: {base} "
            "(tools/build-d-native.py --verify 실행 후 지정하세요)"
        )
    req_names = tuple(dict.fromkeys(required_names))
    all_check_names = tuple(dict.fromkeys((*PRODUCT_NAMES, *req_names)))
    pins_map = pins if pins is not None else json.loads((repo / "packaging/binary-pins.json").read_bytes())
    current_src = d_native_source_digest(repo)
    pinned_src = pins_map.get("d_native_source_sha256")
    pins_src_ok = (
        isinstance(pinned_src, str)
        and bool(_HEX64_RE.fullmatch(pinned_src))
        and pinned_src == current_src
    )
    reasons: list[str] = []
    for root in roots:
        missing = [n for n in req_names if not (root / n).is_file()]
        if missing:
            reasons.append(f"{root.name}: 파일 누락 {missing}")
            continue
        pins_bin_ok = all(
            (root / n).is_file() and sha(root / n) == pins_map.get("d-native/" + n)
            for n in all_check_names
        )
        receipt_path = root / BUILD_RECEIPT_NAME
        receipt_exists = receipt_path.is_file()
        receipt_ok = _receipt_matches(
            root, expected_source_sha256=current_src, expected_wave=expected_wave,
        )
        if receipt_exists and not receipt_ok:
            reasons.append(
                f"{root.name}: {BUILD_RECEIPT_NAME} 소스({current_src[:12]})·웨이브({expected_wave}) 또는 산출물 해시 불일치"
            )
            continue
        if not (receipt_ok or (pins_src_ok and pins_bin_ok)):
            reasons.append(
                f"{root.name}: {BUILD_RECEIPT_NAME} 부재 및 binary-pins.json d_native_source_sha256({str(pinned_src)[:12]}) != 현재 소스({current_src[:12]})"
            )
            continue
        if require_pins and not pins_bin_ok:
            reasons.append(f"{root.name}: packaging/binary-pins.json D-native 바이너리 핀 불일치")
            continue
        return root
    detail = "; ".join(reasons[:4]) if reasons else "유효한 산출물 세대 없음"
    raise ValueError(
        f"현재 D-native 소스({current_src[:12]}, wave={expected_wave})와 일치하는 산출물이 없습니다: {base} "
        f"({detail}). tools/build-d-native.py --verify로 재빌드하세요."
    )


def find_pinned_prebuilt(
    candidates: list[Path],
    pins: dict[str, str],
    *,
    expected_source_sha256: str | None = None,
    expected_wave: str | None = None,
) -> Path | None:
    """후보 경로에서 packaging/binary-pins.json과 모든 D-native 해시·소스 영수증이 일치하는 산출물 세대를 찾는다."""
    seen: set[Path] = set()
    roots: list[Path] = []
    for base in candidates:
        if not base or not base.is_dir():
            continue
        rbase = base.resolve()
        for cand in [rbase, *(m.parent.resolve() for m in sorted(rbase.glob("*/SHA256SUMS")))]:
            if cand not in seen and cand.is_dir():
                seen.add(cand)
                roots.append(cand)
    for root in roots:
        if not all((root / name).is_file() and sha(root / name) == pins.get("d-native/" + name)
                   for name in PRODUCT_NAMES):
            continue
        if not _receipt_matches(
            root,
            expected_source_sha256=expected_source_sha256,
            expected_wave=expected_wave,
        ):
            continue
        return root
    return None


def verify_static_products(products: Path, *, include_guest: bool = False) -> None:
    """순수 Python ELF 파서로 DSO/DCore 정적 게이트(G-ELF2/3/6)를 검증한다."""
    providers = json.loads(SCHEMA.read_bytes())["providers"]
    require(set(PRODUCT_NAMES) == set(PRODUCT_SIZE_LIMITS), "D-native 제품과 크기 예산 목록 불일치")
    sizes = {}
    targets = (*PRODUCT_NAMES, "libDGuest.so") if include_guest else PRODUCT_NAMES
    for name in targets:
        image = ArmElf(products / name)
        digest = hashlib.sha256(image.data).hexdigest()
        size = len(image.data)
        if name.endswith(".so"):
            needed, undefined = image.verify(providers, lanes=name == "libDLanes.so")
            print(f"{name} {size} B SHA256={digest} NEEDED={needed} UND={undefined}", flush=True)
            if name == "libDLanes.so":
                print("G-ELF6 libDLanes.so svc #0=0", flush=True)
            if name in JNI_ROWS:
                print(f"G-ELF6 {name} .dynsym=JNI_OnLoad · DPJNI01={len(JNI_ROWS[name])}", flush=True)
        else:
            require(image.kind == 2 and all(p[0] not in (2, 3) for p in image.ph), "DCore 정적 ELF")
            check_product_size(name, size)
            sections = {n: s[5] for n, s in image.sections.items() if n}
            print(f"{name} {size} B SHA256={digest} sections={sections}", flush=True)
        if name in PRODUCT_SIZE_LIMITS:
            sizes[name] = size
            limit = PRODUCT_SIZE_LIMITS[name]
            print(f"G-ELF6 {name} {size:,}/{limit:,} B · 여유 {limit - size:,} B", flush=True)
    total = check_product_total(sizes)
    print(f"G-ELF6 합계 {total:,}/{MAX_PRODUCT_BYTES:,} B · 여유 {MAX_PRODUCT_BYTES - total:,} B", flush=True)


def try_windows_pinned_reuse(args) -> bool:
    """Windows 호스트에서 D-native 소스가 핀 소스 해시와 1바이트도 다름없고 핀 일치 프리빌트가 있으면 wsl.exe 없이 재사용한다."""
    if args.wave != DEFAULT_WAVE:
        return False
    check_sources()
    if not d_native_sources_clean(ROOT):
        return False
    pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
    pinned_src = pins.get("d_native_source_sha256")
    if not isinstance(pinned_src, str) or not _HEX64_RE.fullmatch(pinned_src):
        return False
    current_src = d_native_source_digest(ROOT)
    if current_src != pinned_src:
        return False
    cache_root = Path(os.environ.get("DANPUNG_CACHE") or (Path.home() / ".cache/danpung"))
    candidates: list[Path] = [args.output]
    if os.environ.get("DANPUNG_D_NATIVE_DIR"):
        candidates.append(Path(os.environ["DANPUNG_D_NATIVE_DIR"]))
    build_dir = ROOT / "build"
    if build_dir.is_dir():
        candidates.append(build_dir / "d-native")
        candidates.extend(sorted(p for p in build_dir.glob("d-native*") if p.is_dir()))
    if cache_root.is_dir():
        candidates.extend(sorted(p for p in cache_root.glob("d-native*") if p.is_dir()))
    pinned = find_pinned_prebuilt(
        candidates, pins, expected_source_sha256=current_src, expected_wave=args.wave,
    )
    if pinned is None:
        return False
    verify_static_products(pinned)
    print("G-ELF2/3/6 OK (Windows 네이티브 핀 일치 D-native 산출물 재사용, wsl.exe 미호출)", flush=True)
    publish(pinned, args.output, source_sha256=current_src, wave=args.wave)
    return True


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--verify", action="store_true",
                     help="전체 빌드와 G-ELF0..3,6 검증. G-ELF5와 DCore selftest는 Linux에서 실행(Windows는 WSL에 맡김)")
    cli.add_argument("--fast", action="store_true",
                     help="반복 실차 테스트용 고속 빌드(clippy·네거티브 프로브·게스트 픽스처 생략, 핵심 ARM ELF·ELF 게이트·QEMU selftest 실행)")
    cli.add_argument("--report-pins", action="store_true",
                     help="--verify의 검사를 모두 하고 배포 지문과 다른 항목은 알리기만 한다(새 지문을 만들 때 사용)")
    cli.add_argument("--fixtures", type=Path, help="두 kitkat19-neev 하위 디렉터리를 담은 경로")
    cli.add_argument("--output", type=Path, default=ROOT / "build/d-native", help="검증 산출물 출력 디렉터리")
    cli.add_argument("--wave", default=DEFAULT_WAVE, metavar="LABEL",
                     help=f"시험용 심볼 라벨(기본 {DEFAULT_WAVE}. 제품 버전과 무관한 고정값)")
    cli.add_argument("--wsl-distro", default=None, help="Windows에서 WSL 재실행 시 사용할 배포판 이름")
    cli.add_argument("--force-wsl", action="store_true",
                     help="Windows에서도 핀 일치 프리빌트 재사용을 건너뛰고 WSL Linux에서 강제 재컴파일")
    cli.add_argument("--fresh", action="store_true",
                     help="Windows에서 핀과 같은 산출물이 있어도 다시 쓰지 않고 이 PC에서 처음부터 컴파일")
    cli.add_argument("--test-products", type=Path, metavar="DIR",
                     help="Linux에서 이미 빌드한 산출물의 QEMU 시험만 실행")
    args = cli.parse_args()
    if not (args.verify or args.fast):
        cli.error("--verify 또는 --fast 중 하나 이상을 지정하세요.")
    if args.fast and args.report_pins:
        cli.error("--fast는 일부 검사를 생략하므로 --report-pins와 함께 쓸 수 없습니다.")
    try:
        dcore_metadata(args.wave)
    except ValueError as error:
        cli.error(str(error))
    fixtures = args.fixtures or (None if args.fast else fixtures_default())
    if os.name == "nt":
        if args.test_products:
            cli.error("--test-products의 QEMU 시험은 Linux에서만 실행합니다.")
        if not args.force_wsl:
            if args.fresh or not try_windows_pinned_reuse(args):
                windows_build(args, fixtures)
            return
        if os.environ.get("DANPUNG_NO_WSL") == "1":
            raise SystemExit("build-d-native: DANPUNG_NO_WSL=1이면 --force-wsl을 쓸 수 없습니다.")
        reexec_in_wsl(args, fixtures)
    elif args.test_products:
        test_products(args.test_products, fixtures, fast=args.fast)
    else:
        linux_verify(fixtures, args.output, args.wave, fast=args.fast, report_pins=args.report_pins)


if __name__ == "__main__":
    main()
