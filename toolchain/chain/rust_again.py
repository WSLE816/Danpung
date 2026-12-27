# SPDX-License-Identifier: GPL-3.0-or-later
"""ZIP에 넣는 Rust 제품을 조립하는 PC에서 한 번 더 컴파일하고 두 결과의 지문을 체인 영수증에 적는다.

소스가 마지막 정식 태그와 다르거나 배포 핀이 다른 제품만 대상이다. 두 번째 컴파일은 새 임시 폴더와 새 cargo 폴더에서
처음부터 하며 첫 결과를 다시 쓰지 않는다. 시험 단계는 적힌 상태를 믿지 않고 조건을 직접 계산하고, 적힌 지문을 ZIP에
든 파일과 대조한다. 같은 PC에서 두 번 만들므로 다른 운영체제에서도 같은 바이트가 나오는지는 확인하지 않는다.
"""
from concurrent.futures import ThreadPoolExecutor
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import types

import rebuild
from common import ROOT, TOOLS_DIR, read_json, require, run_cmd, sha256_file
import package_format as fmt
import rust_cross

# 커밋된 두 템플릿. ZIP에 든 실행 파일은 이 템플릿의 빈 표만 채운 것이다.
TEMPLATES = {"lp-danpung": "build-lp-danpung.py", "lp-native-porter": "build-native-porter.py"}
# Cargo가 Linux에서 정하는 -C metadata. 심볼 이름에 들어가므로 Windows에서도 이 값을 준다.
METADATA = {
    "lp-danpung": {"adler2": "52c44bbf11039651", "md5": "18dd196c39763a2f", "miniz_oxide": "8bcc3ac546f4bbb9",
                   "libc": "e7ca1addc842b591", "lp_danpung": "41c5d2ede5ed1a2a"},
    "lp-native-porter": {"md5": "18dd196c39763a2f", "libc": "e7ca1addc842b591", "lp_native_porter": "ff5dccfb060d52ce"},
}
# 변환기 크레이트와 그 크레이트가 #[path]로 읽는 다른 폴더의 소스
DEX_PORTER_SOURCES = ("src/kr-livepatch/dex-porter", "src/kr-livepatch/rust/src/odex.rs",
                      "src/d-native/crates/d-common/src/firmware.rs", "src/d-native/crates/d-common/src/hash.rs")


# ---- 다시 컴파일할 조건 ------------------------------------------------------------------------------

def last_official_tag() -> tuple[str, str] | None:
    """시험하는 버전보다 낮은 정식 주석 태그 가운데 가장 높은 것과 그 커밋.

    같은 버전의 태그는 시험 전에 붙었을 수 있어 이미 출고한 바이트의 근거로 쓰지 않는다.
    """
    current = tuple(map(int, re.findall(r"\d+", fmt.VERSION)))
    done = subprocess.run(["git", "-C", ROOT, "for-each-ref", "--format=%(objecttype) %(refname:short) %(*objectname)",
                           "refs/tags"], capture_output=True, text=True, timeout=30)
    tags = [(tuple(map(int, match.groups()[1:])), match.group(1), row[2]) for row in map(str.split, done.stdout.splitlines())
            if len(row) == 3 and row[0] == "tag" and (match := re.fullmatch(r"(v(\d+)\.(\d+)\.(\d+)-r(\d+))", row[1]))]
    tags = [row for row in tags if row[0] < current]
    return max(tags)[1:] if done.returncode == 0 and tags else None


def template_builder(name: str):
    spec = importlib.util.spec_from_file_location("danpung_again_" + name.replace("-", "_"), TOOLS_DIR / TEMPLATES[name])
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def rust_builds() -> dict:
    """빌드 하나가 만드는 제품, 그 소스와 배포 핀. 소스 목록은 각 빌드가 이미 쓰는 것을 그대로 읽는다."""
    d_native, danpung, porter = rebuild._build_d_native(), template_builder("lp-danpung"), template_builder("lp-native-porter")
    return {
        "d-native": (d_native.PRODUCT_NAMES, d_native.D_NATIVE_INPUT_PATHS, ["d-native/" + n for n in d_native.PRODUCT_NAMES]),
        "lp-dex-porter": ((fmt.DEX_NATIVE_TOOL,), DEX_PORTER_SOURCES, [fmt.DEX_NATIVE_TOOL, fmt.DEX_NATIVE_INDEX]),
        "lp-danpung": (("bin/lp-danpung",), tuple(danpung.source_hashes()), [danpung.TEMPLATE_PATH.relative_to(ROOT).as_posix()]),
        "lp-native-porter": (("bin/lp-native-porter",), tuple(porter.source_pins()), [porter.TEMPLATE.relative_to(ROOT).as_posix()]),
    }


def same_as_tag(commit: str, sources, pins) -> bool:
    """정식 태그와 소스가 같고 배포 핀도 같으면 이 제품은 이미 출고된 바이트다. 확인하지 못하면 같지 않은 것으로 본다."""
    def git(*args):
        return subprocess.run(["git", "-C", ROOT, *args], capture_output=True, timeout=60)
    old = git("show", f"{commit}:packaging/binary-pins.json")
    if old.returncode or git("diff", "--quiet", commit, "HEAD", "--", *sources).returncode:
        return False
    old, now = json.loads(old.stdout), read_json(ROOT / "packaging/binary-pins.json")
    return all(name in now and old.get(name) == now[name] for name in pins)


def required() -> tuple[tuple[str, str] | None, dict]:
    """(태그, {빌드: (제품, 다시 컴파일해야 하는가)}). 태그를 찾지 못하면 모두 다시 컴파일한다."""
    tag = last_official_tag()
    return tag, {name: (products, tag is None or not same_as_tag(tag[1], sources, pins))
                 for name, (products, sources, pins) in rust_builds().items()}


# ---- ZIP에 든 제품 ----------------------------------------------------------------------------------

def shipped(name: str, archive: bytes) -> dict[str, str]:
    """ZIP에 든 제품의 지문. 템플릿 제품은 채워 넣은 표를 비운 바이트의 지문이다."""
    if name == "d-native":
        return fmt.archive_identity(archive)[2]
    members = fmt.read_zip(fmt.read_zip(archive)["packages/danpung.zip"])
    if name == "lp-dex-porter":
        return {n: fmt.sha256(members[n]) for n in (fmt.DEX_NATIVE_TOOL, fmt.DEX_NATIVE_INDEX, *fmt.DEX_NATIVE_RULES)}
    module, data = template_builder("lp-danpung"), members["bin/" + name]
    require(data.count(module.SENTINEL) == 1, f"{name}: ZIP에 든 실행 파일의 표 자리가 하나가 아닙니다")
    start = data.index(module.SENTINEL)
    blank = (module.SENTINEL + module.UNSTAMPED_MARK).ljust(module.SLOT_SIZE, b"\0")
    return {"bin/" + name: fmt.sha256(data[:start] + blank + data[start + len(blank):])}


# ---- 조립 -------------------------------------------------------------------------------------------

def compile_template(name: str, work: Path, target: str | None = None, sysroot: Path | None = None) -> Path:
    """템플릿 빌드 스크립트와 같은 소스와 옵션으로 새 폴더에서 컴파일한다. 그 스크립트의 시험은 run_templates가 한다.

    target이 없으면 ARM이다. 고정 Rust에 없는 타깃은 그 표준 라이브러리가 든 sysroot도 받는다.
    """
    module = template_builder(name)
    base = getattr(module, "toolchain", module)  # lp-native-porter는 lp-danpung의 도구 함수를 자기 소스 목록으로 쓴다.
    target = target or base.ARM_RUST_TARGET
    if os.name != "nt":
        rustc = base.default_rustc()
        return module.build_target(rustc, rustc.with_name("cargo"), work, target)
    from fetch_tools import rust_environment, verify_rust
    rust = verify_rust()
    for source in base.NATIVE_SOURCES:
        copied = work / source.relative_to(ROOT)
        copied.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, copied)
    manifest = work / base.CRATE.relative_to(ROOT) / "Cargo.toml"
    home = Path(os.environ.get("CARGO_HOME") or Path.home() / ".cargo").absolute()
    flags = ["-Clinker-flavor=ld.lld", "-Clink-self-contained=yes", "-Ctarget-feature=+crt-static",
             "-Crelocation-model=static", "-Clink-arg=--build-id=none", "-Clink-arg=-z", "-Clink-arg=noexecstack",
             f"--remap-path-prefix={home}=/cargo", *([f"--sysroot={sysroot}"] if sysroot else []),
             *(flag.replace("=/home/build/.cargo/", "=/cargo/") for flag in rust_cross.path_flags(manifest.parent, METADATA[name])),
             # 다른 폴더의 소스가 다시 #[path]로 읽는 소스. rustc가 호스트 구분자로 이은 이름을 '/'로 되돌린다.
             *(f"--remap-path-prefix={path}={path}" for path in (
                 f"src/../../native/{source.name}" for source in sorted((ROOT / "src/kr-livepatch/native").glob("*.rs"))))]
    env = rust_environment(rust)
    env.update(CARGO_INCREMENTAL="0", CARGO_TARGET_DIR=str(work / "target"), CARGO_ENCODED_RUSTFLAGS="\x1f".join(flags),
               LLD_VERSION=rust_cross.LLD_VERSION, **{f"CARGO_TARGET_{target.replace('-', '_').upper()}_LINKER": str(rust.lld)})
    rust_cross.use_wrapper(rust.rustc, work, env, METADATA[name])
    run_cmd([rust.cargo, "build", "--release", "--locked", "--offline", "--target", target,
             "--manifest-path", manifest], env=env, timeout=900)
    built = work / "target" / target / "release" / name
    rust_cross.check_paths(built.read_bytes(), work, Path.home())
    return built


def compile_again(name: str, tools, work: Path, chain: Path, stock_dirs) -> dict[str, str]:
    """빌드 하나를 새 폴더에서 처음부터 다시 한 결과의 지문."""
    folder = work / name
    if name in TEMPLATES:
        return {"bin/" + name: sha256_file(compile_template(name, folder))}
    if name == "d-native":
        run_cmd([sys.executable, "-X", "utf8", "-I", "-B", TOOLS_DIR / "build-d-native.py", "--fast", "--fresh",
                 "--output", folder], log_path=work / "d-native.log", env=dict(tools.env_with_libs(), DANPUNG_NO_WSL="1"),
                timeout=1800)
        folder, = (path.parent for path in folder.glob("*/build-receipt.json"))
        names = rebuild._build_d_native().PRODUCT_NAMES
    else:
        folder = rebuild.native_dex.build(
            tools, folder, {"V039": stock_dirs["neev"], "V040": stock_dirs["neev040"]},
            {"V039": chain / "porter-fp/pack", "V040": chain / "neev040-port/ref040/pack"})
        names = [p.relative_to(folder).as_posix() for p in folder.rglob("*") if p.is_file()]
    return {n: sha256_file(folder / n) for n in names}


def second_builds(tools, work: Path, chain: Path, stock_dirs, packs_ready, done=None) -> dict:
    """필요한 빌드를 모두 다시 하고 {tag, tag_commit, builds: {빌드: {state, second}}}를 돌려준다.

    조립의 다른 단계와 나란히 둘씩 돈다. lp-dex-porter만 두 세대의 규칙 팩(packs_ready)을 기다린다.
    done은 지문만 다른 직전 커밋에서 남긴 같은 기록이다. 대상은 이 체크아웃에서 다시 정하고 거기에 없는 빌드만 컴파일한다.
    """
    kept = {name: row for name, row in done["builds"].items() if row["state"] == "compiled"} if done else {}
    tag, builds = required()
    result = {name: {"state": "not-required"} for name in builds}
    names = sorted((name for name, (_, needed) in builds.items() if needed), key=lambda name: name == "lp-dex-porter")

    def again(name):
        if name in kept:
            return {"state": "compiled", "second": kept[name]["second"]}
        if name == "lp-dex-porter" and not packs_ready():
            raise RuntimeError("규칙 팩을 만들지 못해 lp-dex-porter를 다시 컴파일하지 않았습니다")
        print(f"== Rust 제품 두 번째 컴파일 {name}", flush=True)
        return {"state": "compiled", "second": compile_again(name, tools, work, chain, stock_dirs)}
    with ThreadPoolExecutor(2) as pool:
        result.update(zip(names, pool.map(again, names)))
    return {"tag": tag and tag[0], "tag_commit": tag and tag[1], "builds": result}


def finish(record: dict, archive: bytes) -> dict:
    """첫 컴파일의 결과인 ZIP의 지문을 더하고 두 번째와 비교한다."""
    for name, row in record["builds"].items():
        if row["state"] == "compiled":
            row["first"] = shipped(name, archive)
    check(record, archive)
    return record


# ---- 시험 ------------------------------------------------------------------------------------------

def run_templates(archive: bytes, qemu, host32) -> dict[str, int]:
    """템플릿 빌드 스크립트의 거부 시험을 ZIP에 든 두 실행기의 템플릿에 실행하고, 프로그램을 실행한 횟수를 돌려준다.

    host32(이름)은 같은 소스의 i686 프로그램이다. 조립하는 PC가 만들어 시험 묶음에 넣는다. 여기서는 컴파일하지 않는다.
    """
    counts = {}
    for name in TEMPLATES:
        module, commands = template_builder(name), []
        arm = (module.TEMPLATE_PATH if name == "lp-danpung" else module.TEMPLATE).read_bytes()
        require(shipped(name, archive) == {"bin/" + name: fmt.sha256(arm)}, f"{name}: 커밋된 템플릿이 ZIP에 든 실행 파일과 다릅니다")

        def run(command, **options):
            commands.append(command)
            return subprocess.run(command, **options)
        module.subprocess = types.SimpleNamespace(**{**vars(subprocess), "run": run})
        with tempfile.TemporaryDirectory() as folder:
            try:
                if name == "lp-danpung":
                    module.smoke_test(arm, host32(name), qemu, Path(folder))
                else:
                    module.smoke(arm, host32(name).read_bytes(), qemu, Path(folder))
            except SystemExit as error:  # lp-danpung의 스크립트는 실패를 이렇게 알린다.
                raise RuntimeError(f"{name}: {error}") from None
        counts[name] = len(commands)
    return counts


# ---- 조립과 시험 단계가 함께 쓰는 판정 ------------------------------------------------------------------

def check(record, archive: bytes) -> tuple[dict, tuple[str, str] | None]:
    """영수증의 기록을 이 체크아웃과 ZIP으로 다시 판정하고 ({제품: 상태}, 태그)를 돌려준다."""
    tag, builds = required()
    require(isinstance(record, dict) and set(record) == {"tag", "tag_commit", "builds"} and isinstance(record["builds"], dict)
            and set(record["builds"]) == set(builds), "Rust 제품의 두 번째 컴파일 기록이 없거나 형식이 다릅니다")
    require((record["tag"], record["tag_commit"]) == (tag or (None, None)),
            f"두 번째 컴파일이 기준으로 삼은 정식 태그가 다릅니다: 조립 {record['tag']}, 이 체크아웃 {tag and tag[0]}. "
            "git fetch --tags로 두 체크아웃의 태그를 맞추세요")
    states = {}
    for name, (products, needed) in builds.items():
        row, state = record["builds"][name], "compiled" if needed else "not-required"
        require(isinstance(row, dict) and row.get("state") == state,
                f"{name}: 두 번째 컴파일의 상태가 {state}이어야 합니다: {row}")
        if needed:
            require(set(row) == {"state", "first", "second"}, f"{name}: 두 번째 컴파일의 지문이 빠졌습니다")
            for label in ("first", "second"):
                files, real = row[label] if isinstance(row[label], dict) else {}, shipped(name, archive)
                changed = sorted(n for n in files.keys() | real.keys() if files.get(n) != real.get(n))
                require(not changed, f"{name}: 다시 컴파일한 제품({label})이 ZIP과 다릅니다: {changed}")
        states.update(dict.fromkeys(products, state))
    return states, tag
