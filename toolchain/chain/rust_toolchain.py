#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Windows 빌드의 고정 Rust, 도구, 비공개 입력을 조립 전에 확인하고 빠진 것을 한 번에 모두 알린다.

  python -B toolchain/chain/rust_toolchain.py --private-dir <비공개 보관소>

도구 캐시는 DANPUNG_CACHE로 정한다.

Rust 설치와 파일 대조는 fetch_tools.py가 맡는다. 그 파일은 D-native 대응 소스에 실리므로
저장소의 다른 모듈을 쓰는 검사는 여기에 둔다.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import tomllib

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]

from common import (  # noqa: E402
    AAPT2_JAR_SHA256, AAPT2_WIN_JAR_SHA256, ANDROID_API18_SHA256, R8_JAR_SHA256, ToolEnv, default_cache_dir,
    ensure_case_sensitive_dir, read_json, sha256_file,
)
from fetch_tools import (  # noqa: E402
    ARCHIVE, DEFAULT_CACHE, check_archive, prepare_kitkat, rust_environment, verify_rust,
)
import package_format as fmt  # noqa: E402
import private_vault  # noqa: E402
import projection_source_plans  # noqa: E402
import test_kit  # noqa: E402
from v040_inputs import INPUT_COUNTS, check_v040_inputs  # noqa: E402
import vehicle_port  # noqa: E402

DEX_PORTER = ROOT / "src/kr-livepatch/dex-porter"
# D-native 빌드는 TEMP 아래에 최대 149자 경로를 만든다(1.0.3-r4 소스로 잰 값). Windows 기본 한도 260자에서 뺐다.
MAX_TEMP = 110
NO_STD = """#![no_std]
#[no_mangle]
pub extern "C" fn probe(at: usize) -> u8 { b"danpung"[at] }
#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! { loop {} }
"""


def run_tool(*command, env=None):
    result = subprocess.run([str(c) for c in command], env=env, capture_output=True, text=True,
                            encoding="utf-8", errors="replace", timeout=60)
    text = (result.stdout + result.stderr).strip()
    if result.returncode:
        raise RuntimeError(f"{Path(str(command[0])).name} 실패: {text[-600:]}")
    return text


def compile_sample(rust, temp, source, *flags):
    """작은 프로그램을 실제로 컴파일해 표준 라이브러리와 링커까지 확인한다."""
    with tempfile.TemporaryDirectory(dir=temp) as work:
        path = Path(work) / "probe.rs"
        path.write_text(source, encoding="utf-8", newline="\n")
        run_tool(rust.rustc, "--edition=2021", "--crate-name=probe", *flags, "-o", Path(work) / "probe.out", path,
                 env=rust_environment(rust, temp=work))


def check_host_linker(rust, temp):
    if rust is not None:
        compile_sample(rust, temp, "fn main() {}\n")
        return
    # Rust가 없어 링크해 볼 수 없으면 링커가 설치돼 있는지만 본다.
    if os.name != "nt":
        found = shutil.which("cc")
    else:
        vswhere = Path(os.environ.get("ProgramFiles(x86)", "C:/Program Files (x86)"),
                       "Microsoft Visual Studio/Installer/vswhere.exe")
        found = vswhere.is_file() and run_tool(vswhere, "-products", "*", "-property", "installationPath",
                                               "-requires", "Microsoft.VisualStudio.Component.VC.Tools.x86.x64")
    if not found:
        raise FileNotFoundError("없음. Visual Studio Build Tools의 C++ x64 도구와 Windows SDK를 설치하세요.")


def check_cache(root):
    """빌더는 DANPUNG_CACHE로 정해지는 폴더를 쓴다. 다른 폴더를 확인하고 통과시키면 안 된다."""
    if root.resolve() != DEFAULT_CACHE.resolve():
        raise ValueError(f"확인할 폴더는 {root}인데 빌더는 {DEFAULT_CACHE}를 씁니다. DANPUNG_CACHE를 맞추세요.")


def check_kitkat(root, rust):
    if not (root / ARCHIVE).is_file():
        raise FileNotFoundError(f"{root / ARCHIVE} 없음")
    if rust is None:
        check_archive(root / ARCHIVE)
    else:
        prepare_kitkat(root, rustc=rust.rustc)


def check_java(java):
    if java is None:
        raise FileNotFoundError("없음")
    # 체인은 javac를 같은 java로 실행한다. JRE에는 이 클래스가 없다.
    version = run_tool(java, "com.sun.tools.javac.Main", "-version")
    if not version.startswith("javac 17."):
        raise ValueError(f"{version} ({java})")


def check_file(path, digest=None):
    if path is None:
        raise FileNotFoundError("없음")
    if digest is not None and sha256_file(path) != digest:
        raise ValueError(f"SHA-256 불일치 {path}")


def check_zig(zig):
    check_file(zig)
    if (version := run_tool(zig, "version")) != "0.17.1":
        raise ValueError(f"{version} ({zig})")


def check_binutils(tools):
    missing = []
    for name in ("as", "ld", "objcopy", "readelf"):
        try:
            tools.arm_tool(name)
        except RuntimeError:
            missing.append(name)
    if missing:
        raise FileNotFoundError(f"{', '.join(missing)} 없음 ({tools.arm_prefix})")


def check_bsdiff(tools):
    if tools.summary()["bsdiff4_1_3_1"] is None:
        raise ImportError(f"Python {sys.version_info.major}.{sys.version_info.minor}에서 불러올 수 없음")


def check_cargo_config(temp):
    """Cargo는 CARGO_HOME과 작업 폴더의 모든 상위 폴더에서 설정을 읽는다. 래퍼나 프로필이 산출물을 바꿀 수 있다."""
    homes = [Path(os.environ.get("CARGO_HOME") or Path.home() / ".cargo")]
    homes += [folder / ".cargo" for start in (ROOT, temp, Path.cwd()) for folder in (start, *start.parents)]
    found = dict.fromkeys(str(home / name) for home in homes for name in ("config.toml", "config")
                          if (home / name).is_file())
    if found:
        raise ValueError(f"컴파일 결과를 바꿀 수 있는 설정 파일이 있습니다: {', '.join(found)}. "
                         "빌드하는 동안 다른 곳으로 옮기세요.")


def check_crates(rust, temp):
    """변환기는 --offline으로 빌드하므로 Cargo.lock의 외부 크레이트가 이미 있어야 한다."""
    cached = Path(os.environ.get("CARGO_HOME") or Path.home() / ".cargo") / "registry/cache"
    rows = tomllib.loads((DEX_PORTER / "Cargo.lock").read_text(encoding="utf-8"))["package"]
    missing = [name for row in rows if "checksum" in row
               for name in (f"{row['name']}-{row['version']}.crate",)
               if row["checksum"] not in map(sha256_file, cached.glob("*/" + name))]
    if missing:
        raise FileNotFoundError(f"{', '.join(missing)} 없음 ({cached}). "
                                f"cargo fetch --locked --manifest-path {DEX_PORTER / 'Cargo.toml'}")
    if rust is not None:  # 크레이트 파일이 있어도 색인이 없으면 cargo가 찾지 못한다.
        run_tool(rust.cargo, "metadata", "--offline", "--locked", "--format-version=1", "--manifest-path",
                 DEX_PORTER / "Cargo.toml", env=rust_environment(rust, temp=temp))


def check_plans():
    folder, problems = private_vault.native_plans_dir(), []
    for feature in projection_source_plans.TARGETS:
        try:
            projection_source_plans.bundle(feature, folder=folder / feature)
        except (OSError, ValueError, KeyError) as error:
            problems.append(f"{feature}({error})")
    if not (folder / "upstream/tbt-v039.thumb").is_file():
        problems.append("upstream/tbt-v039.thumb 없음")
    if problems:
        raise ValueError(f"{folder}: {'; '.join(problems)}. DANPUNG_NATIVE_PLANS로 승인본을 지정하세요.")


def check_stock(profile_id, system):
    if not system.is_dir():
        raise FileNotFoundError(f"{system} 없음")
    if profile_id in INPUT_COUNTS:
        check_v040_inputs(system, profile_id)  # 프로필의 순정 파일과 framework를 모두 포함한다.
        return
    problems = []
    try:
        vehicle_port.check_stock(read_json(ROOT / "profiles" / profile_id / "profile.json"), system)
    except ValueError as error:
        problems += str(error).splitlines()
    # V039 프로필에는 framework의 ODEX가 없다. NEEV는 stubs 단계와 같은 목록으로 내용까지 대조한다.
    # 다른 차종은 저장소에 지문이 없고 파일 이름만 같으므로 빠진 것만 찾는다.
    pins = read_json(ROOT / "src/kr-btsettings-menu/stock-sha256.json")["framework_odex_sha256"]
    names = {path.name for path in (system / "framework").glob("*.odex")}
    rows = {"빠짐": pins.keys() - names}
    if profile_id == fmt.OFFICIAL_PROFILES["neev"]:
        rows["바뀜"] = {name for name in pins.keys() & names if sha256_file(system / "framework" / name) != pins[name]}
        rows["목록에 없음"] = names - pins.keys()
    problems += [f"framework ODEX {label} {len(found)}개({', '.join(sorted(found)[:3])})"
                 for label, found in rows.items() if found]
    if problems:
        raise ValueError("; ".join(problems))


def check_temp(temp):
    if os.name == "nt" and len(str(temp)) > MAX_TEMP:
        raise ValueError(f"{len(str(temp))}자. TEMP와 TMP에 {MAX_TEMP}자 이하의 폴더를 지정하세요: {temp}")
    with tempfile.TemporaryDirectory(dir=temp) as work:
        ensure_case_sensitive_dir(Path(work) / "case")


def missing_inputs(tools, stock, temp=None):
    """빠지거나 다른 입력을 '이름: 이유' 목록으로 돌려준다. 빈 목록이면 조립을 시작해도 된다.

    tools는 rebuild.py가 쓰는 ToolEnv, stock은 {OFFICIAL_PROFILES의 이름: 순정 system 폴더}다.
    """
    root = tools.cache / DEFAULT_CACHE.name
    temp = Path(temp or tempfile.gettempdir()).absolute()
    rust, problem = None, None
    try:
        rust = verify_rust(root)
    except (OSError, ValueError) as error:
        problem = f"Rust: {error}"
    checks = {"도구 캐시": (check_cache, root),
              "KitKat sysroot": (check_kitkat, root, rust),
              "MSVC 링커" if os.name == "nt" else "호스트 링커": (check_host_linker, rust, temp)}
    if rust is not None:
        lld = ("-Clinker-flavor=ld.lld", f"-Clinker={rust.lld}")
        checks["타깃 armv7-unknown-linux-musleabi"] = (
            compile_sample, rust, temp, "fn main() {}\n", "--target=armv7-unknown-linux-musleabi", *lld)
        checks["타깃 armv7a-none-eabi"] = (
            compile_sample, rust, temp, NO_STD, "--target=armv7a-none-eabi", "--crate-type=lib", "--emit=obj")
    checks |= {
        "JDK 17": (check_java, tools.java),
        "smali·baksmali 2.5.2": (check_file, tools.smali_cp),
        "Android API 18 android.jar": (check_file, tools.android_jar, ANDROID_API18_SHA256),
        "R8 8.3.37": (check_file, tools.r8_jar, R8_JAR_SHA256),
        "AAPT2 8.3.2": (check_file, tools.aapt2_jar, AAPT2_WIN_JAR_SHA256 if os.name == "nt" else AAPT2_JAR_SHA256),
        "Zig 0.17.1": (check_zig, tools.zig),
        "ARM binutils": (check_binutils, tools),
        "bsdiff4 1.3.1": (check_bsdiff, tools),
        "Cargo 설정": (check_cargo_config, temp),
        "Rust 크레이트": (check_crates, rust, temp),
        "승인된 네이티브 플랜": (check_plans,),
        "임시 경로": (check_temp, temp),
        **({f"시험용 Linux Rust 표준 라이브러리 {target}": (test_kit.linux_std, root, False, target)
            for target in (test_kit.LINUX, test_kit.LINUX32)} if os.name == "nt" else {}),
        **{f"순정 {fmt.OFFICIAL_PROFILES[key]}": (check_stock, fmt.OFFICIAL_PROFILES[key], Path(system))
           for key, system in stock.items()},
    }

    def outcome(name):
        check, *args = checks[name]
        try:
            check(*args)
        except Exception as error:  # 하나가 실패해도 나머지를 모두 확인한다.
            return f"{name}: {error}"

    with ThreadPoolExecutor(8) as pool:
        return [row for row in (problem, *pool.map(outcome, checks)) if row]


def require_inputs(tools, stock, temp=None):
    if problems := missing_inputs(tools, stock, temp):
        raise RuntimeError(f"빌드 입력 {len(problems)}건이 빠졌거나 다릅니다.\n- " + "\n- ".join(problems))


def main():
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument("--private-dir", type=Path, help="비공개 보관소 (기본: DANPUNG_PRIVATE 또는 인접 보관소)")
    args = cli.parse_args()
    if args.private_dir:
        os.environ["DANPUNG_PRIVATE"] = str(args.private_dir)
    start, vault = time.monotonic(), private_vault.find_private_vault() or Path("비공개 보관소")
    with closing(ToolEnv(default_cache_dir())) as tools:
        problems = missing_inputs(tools, {key: vault / "stock" / profile / "system"
                                          for key, profile in fmt.OFFICIAL_PROFILES.items()})
    print("\n".join(problems) or "빌드 입력을 모두 확인했습니다.")
    print(f"빠졌거나 다른 입력 {len(problems)}건, {time.monotonic() - start:.1f}초")
    raise SystemExit(bool(problems))


if __name__ == "__main__":
    main()
