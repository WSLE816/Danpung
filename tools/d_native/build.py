# SPDX-License-Identifier: GPL-3.0-or-later
"""깨끗한 소스 복사본에서 고정 rustc와 LLD로 Rust 산출물을 링크한다. Windows와 Linux의 결과는 같은 바이트다."""
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from fetch_tools import DEFAULT_CACHE, TARGET, check_rustc, prepare_kitkat, verify_rust

REPO = Path(__file__).resolve().parents[2]
MUSL = "armv7-unknown-linux-musleabi"
LIBRARIES = (("d-lanes", "libDLanes.so"), ("d-carplay", "libDCarPlay.so"), ("d-aa", "libDAA.so"),
             ("d-wireless", "libDWireless.so"))
PRODUCT_NAMES = tuple(name for _, name in LIBRARIES) + ("bin/DCore",)
LINTS = ("unwrap_used", "expect_used", "indexing_slicing", "arithmetic_side_effects", "panic", "todo", "unimplemented")
# 모든 기기용 크레이트의 심볼 이름에 들어가는 고정 라벨이다. 제품 버전을 올릴 때 바꾸지 않는다.
# 바꾸면 심볼 순서가 달라져 코드가 같아도 배포 바이트가 바뀐다.
DEFAULT_WAVE = "104r0"


def dcore_metadata(wave=DEFAULT_WAVE):
    if not isinstance(wave, str) or not re.fullmatch(r"[a-z0-9][a-z0-9_]{0,31}", wave):
        raise ValueError(f"DCore 빌드 라벨은 소문자·숫자·밑줄 1..32자: {wave!r}")
    return "-Cmetadata=danpung_dcore_" + wave


def rust_tools():
    if os.name == "nt":
        rust = verify_rust()
        return rust.rustc, rust.cargo, rust.lld
    candidates = [DEFAULT_CACHE / "bin/rustc"]
    installed = shutil.which("rustc")
    if installed:
        candidates.append(Path(installed))
    candidates.append(Path.home() / ".cargo/bin/rustc")
    rustc = next(p for p in candidates if p.is_file())
    check_rustc(rustc)
    host = next(l[6:] for l in subprocess.check_output([rustc, "-vV"], text=True).splitlines() if l.startswith("host: "))
    root = Path(subprocess.check_output([rustc, "--print", "sysroot"], text=True).strip())
    cargo = root / "bin/cargo"
    if not subprocess.check_output([cargo, "-V"], text=True).startswith("cargo 1.98.1 "):
        raise ValueError("고정 Cargo 불일치")
    return root / "bin/rustc", cargo, root / "lib/rustlib" / host / "bin/rust-lld"


def linker():
    """시험이 쓰는 링커. rustc를 부르지 않고 고정 배포본의 자리에서 찾는다."""
    if os.name == "nt":
        return verify_rust().lld
    lld = DEFAULT_CACHE / "lib/rustlib/x86_64-unknown-linux-gnu/bin/rust-lld"
    if not subprocess.check_output([lld, "-flavor", "gnu", "--version"], text=True).startswith("LLD 22.1.8 "):
        raise ValueError("고정 LLD 불일치")
    return lld


def metadata_wrapper(base, rustc, env, wave):
    """기기용 크레이트의 -C metadata를 웨이브 이름으로 고정한다."""
    if os.name == "nt":
        from rustc_wrapper import use_wrapper
        use_wrapper(rustc, base, env, {"*": f"danpung_{{}}_{wave}"})
        return
    wrapper = base / "rustc-metadata.py"
    wrapper.write_text(
        f"#!{sys.executable}\n"
        "import os, sys\n"
        "rustc, *args = sys.argv[1:]\n"
        f"if {TARGET!r} in args and '--test' not in args:\n"
        "    crate = next((args[i + 1] for i, a in enumerate(args[:-1]) if a == '--crate-name'), None)\n"
        "    if crate:\n"
        f"        tag = f'metadata=danpung_{{crate}}_{wave}'\n"
        "        fixed, skip = [], False\n"
        "        for i, arg in enumerate(args):\n"
        "            if skip:\n"
        "                skip = False\n"
        "            elif arg == '-C' and i + 1 < len(args) and args[i + 1].startswith('metadata='):\n"
        "                fixed.extend(('-C', tag))\n"
        "                skip = True\n"
        "            elif arg.startswith('-Cmetadata='):\n"
        "                fixed.append('-C' + tag)\n"
        "            else:\n"
        "                fixed.append(arg)\n"
        "        args = fixed\n"
        "os.execv(rustc, [rustc, *args])\n",
        encoding="utf-8",
        newline="\n",
    )
    wrapper.chmod(0o755)
    env["RUSTC_WRAPPER"] = str(wrapper)


def build(output, imports, musl_root, *, lint=True, wave=DEFAULT_WAVE, guest=False, probe=True):
    metadata = dcore_metadata(wave)
    rustc, cargo, lld = rust_tools()
    sysroot = prepare_kitkat(rustc=rustc)
    output.mkdir()
    with tempfile.TemporaryDirectory(prefix="danpung-native-") as tmp, ThreadPoolExecutor(1) as pool:
        base = Path(tmp)
        for rel in ("src/d-native", "third_party/diplay-derived", "src/kr-cpclimate/data", "src/kr-cptheme/data"):
            shutil.copytree(REPO / rel, base / rel, ignore=shutil.ignore_patterns("target", "__pycache__"))
        cwd = base / "src/d-native"
        env = os.environ.copy()
        for key in tuple(env):
            if key.startswith(("CARGO_", "RUSTFLAGS", "RUSTC_", "CLIPPY_")):
                del env[key]
        env.update(CARGO_TARGET_DIR=str(base / "target"), CARGO_HOME=str(base / "cargo"),
                   CARGO_INCREMENTAL="0", CARGO_NET_OFFLINE="true", RUSTC=str(rustc),
                   PYTHONDONTWRITEBYTECODE="1", PATH=os.pathsep.join((str(cargo.parent), env["PATH"])))
        metadata_wrapper(base, rustc, env, wave)

        def run(*args):
            subprocess.run([cargo, *args], cwd=cwd, env=env, check=True, timeout=300)

        # Pinned LLVM 22 folds repeated ARM instruction sequences after LTO.
        # Use the same deterministic passes for both hosts and both product tiers.
        # A second outliner pass breaks ARM startup on this toolchain.
        common = ["-Cllvm-args=--enable-machine-outliner=always", "-Cllvm-args=--machine-outliner-reruns=0",
                  "-Cllvm-args=--inline-threshold=10", "-Cllvm-args=--inlinehint-threshold=15",
                  "-Clinker-flavor=ld.lld", f"-Clinker={lld}", "-Clto=fat", "-Ccodegen-units=1",
                  "-Clink-arg=--build-id=none", "-Clink-arg=-z", "-Clink-arg=noexecstack",
                  f"--remap-path-prefix={base}=/build"]
        # DCore는 코어 하나로 가장 오래 걸리므로 나머지 단계와 함께 컴파일한다.
        dcore = pool.submit(build_dcore, output, base, cwd, dict(env), rustc, musl_root, metadata, common)
        run("clean")
        if guest and lint:
            run("test", "--offline", "--locked", "-p", "d-lanes", "-p", "d-wireless", "--", "--nocapture")
        from kitkat_metadata import metadata_flags
        flags = [*common, "--sysroot", str(sysroot), *metadata_flags(DEFAULT_CACHE, base / "metadata"),
                 "-Cdefault-linker-libraries=no", "-Crelocation-model=pic", f"-Lnative={imports}",
                 "-Clink-arg=--hash-style=sysv", "-Clink-arg=--no-rosegment", "-Clink-arg=--pack-dyn-relocs=none",
                 "-Clink-arg=-z", "-Clink-arg=defs", "-Clink-arg=-z", "-Clink-arg=now",
                 "-Clink-arg=-z", "-Clink-arg=relro", "-Clink-arg=-T" + str(cwd / "canonical.ld")]
        env["CARGO_ENCODED_RUSTFLAGS"] = "\x1f".join(flags)
        opts = ["--release", "--offline", "--locked", "--target", TARGET]
        if lint:
            run("clippy", *opts, "--workspace", "--exclude", "d-core", "--lib",
                "--", *["-Fclippy::" + k for k in LINTS])
        libraries = list(LIBRARIES)
        if guest:
            libraries.append(("rt-check", "libDGuest.so"))
        for package, name in libraries:
            run("rustc", *opts, "-p", package, "--lib", "--crate-type", "cdylib",
                "--", "-Clink-arg=-soname", "-Clink-arg=" + name,
                "-Clink-arg=--as-needed", "-Clink-arg=-lc", "-Clink-arg=-ldl", "-Clink-arg=-llog")
            shutil.copyfile(base / "target" / TARGET / "release" / name, output / name)
        if probe:
            # 독립 소스 복사본에 도달 가능한 패닉과 alloc 의존성을 각각 넣어 관문 자체도 시험한다.
            probe_src = cwd / "crates/d-probe/src/lib.rs"
            original = probe_src.read_bytes()
            controls = (
                (b'#[no_mangle]\npub extern "C" fn dp_negative() { panic!("control"); }\n',
                 "d_unreachable_panic"),
                (b"extern crate alloc;\n", "can't find crate for `alloc`"),
            )
            for injection, diagnostic in controls:
                probe_src.write_bytes(original + injection)
                result = subprocess.run([cargo, "rustc", *opts, "-p", "d-probe"], cwd=cwd, env=env,
                                        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120)
                if result.returncode == 0 or diagnostic.encode() not in result.stdout:
                    raise ValueError(f"음성 대조 실패 {diagnostic}: {result.stdout.decode(errors='replace')}")
        dcore.result()


def build_dcore(output, base, cwd, env, rustc, musl_root, metadata, common):
    # 고정 rustc와 웨이브 식별자로 DCore 심볼·패닉 경로를 결정적으로 고정한다.
    sources = sorted(p.relative_to(cwd) for crate in ("d-common", "d-climate-wire", "d-core")
                     for p in (cwd / "crates" / crate / "src").rglob("*.rs"))
    remaps = [f"--remap-path-prefix={p}=/src/{p.as_posix()}" for p in sources]
    compiler = [rustc, "--edition=2021", "--target", MUSL, "--sysroot", musl_root, metadata,
                "-Ctarget-feature=+crt-static,+thumb-mode", "-Copt-level=z", "-Cpanic=abort", "-Cembed-bitcode=yes", *common, *remaps]
    contract = base / "libd_common.rlib"
    subprocess.run([*compiler, "--crate-name", "d_common", "--crate-type=rlib",
                    "crates/d-common/src/lib.rs", "-o", contract], cwd=cwd, env=env, check=True, timeout=300)
    wire = base / "libd_climate_wire.rlib"
    subprocess.run([*compiler, "--crate-name", "d_climate_wire", "--crate-type=rlib",
                    "crates/d-climate-wire/src/lib.rs", "--extern", f"d_common={contract}",
                    "-o", wire], cwd=cwd, env=env, check=True, timeout=300)
    (output / "bin").mkdir()
    executable = (output / "bin/DCore").resolve()
    subprocess.run([*compiler, "--crate-name", "DCore", "--crate-type=bin",
        "crates/d-core/src/main.rs", "--extern", f"d_common={contract}",
        "--extern", f"d_climate_wire={wire}", f"-Ldependency={base}", "-Cstrip=symbols",
        # 정적 ARMv7 EABI는 유지하고 감독기와 필터의 코드 크기를 Thumb-2로 줄인다.
        "-Clink-self-contained=yes", "-Crelocation-model=static",
        "-Clink-arg=--gc-sections", "-Clink-arg=--icf=safe",
        "-Clink-arg=-T" + str(cwd / "crates/d-core/link.ld"),
        "-o", executable], cwd=cwd, env=env, check=True, timeout=300)
    executable.chmod(0o755)
