"""실물 V039 링커용 ARM 게스트를 빌드하고 각 양성·음성 대조를 별도 프로세스에서 실행한다."""
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "src/d-native/guest"
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(Path(__file__).resolve().parent)]
from kitkat_fixture import dependencies, table, verify_fixture


def _dynsym(data):
    shoff = struct.unpack_from("<I", data, 32)[0]
    shnum, shstr = struct.unpack_from("<HH", data, 48)
    rows = [struct.unpack_from("<10I", data, shoff + 40 * i) for i in range(shnum)]

    def name(off):
        return data[off:data.index(0, off)].decode()
    sections = {name(rows[shstr][4] + r[0]): r for r in rows}
    dynsym, strings = sections[".dynsym"], sections[".dynstr"][4]
    for pos in range(dynsym[4] + 16, dynsym[4] + dynsym[5], 16):
        n = name(strings + struct.unpack_from("<I", data, pos)[0])
        _value, _size, info, _other, index = struct.unpack_from("<IIBBH", data, pos + 4)
        yield n, index, info & 15


def stock_root(fixture):
    """runtime-fixtures/<fixture>와 같은 비공개 보관소의 NEEV V039 순정 system 폴더."""
    override = os.environ.get("DANPUNG_CP_STOCK")
    return Path(override) if override else Path(fixture).resolve().parents[1] / "stock/hyundai/neev/kor/260902/system"


def patched_carplay(work, fixture, assembler, run, env):
    """트램펄린을 BUILD.json대로 빌드하고 포터의 펌웨어 시험으로 V039 순정에 적용한 뒤 독립 대조한다."""
    from cp_feature import build as build_features
    from cp_verify import verify as verify_patched, SONAMES
    from build import rust_tools
    stock = stock_root(fixture)
    features = work / "cp-features"
    build_features(features)
    out = work / "cp-patched"
    out.mkdir()
    _, cargo, _ = rust_tools()
    tools = work / "host-cc"
    tools.mkdir()
    zig = Path.home() / ".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
    (tools / "cc").write_text(f'#!/bin/sh\nexec "{zig}" cc -target x86_64-linux-gnu "$@"\n', encoding="ascii")
    (tools / "cc").chmod(0o755)
    cargo_env = {k: v for k, v in env.items() if not k.startswith(("CARGO_", "RUSTFLAGS", "RUSTC"))}
    cargo_env.update(PATH=os.pathsep.join((str(tools), str(cargo.parent), env["PATH"])),
                     CARGO_TARGET_DIR=str(work / "porter-target"), DANPUNG_TEST_STOCK=str(stock),
                     DANPUNG_NATIVE_PLANS=str(features), DANPUNG_TEST_OUT=str(out))
    subprocess.run([cargo, "test", "--release", "--offline", "--locked", "cp_projection::tests::firmware"],
                   cwd=ROOT / "src/kr-livepatch/native-porter", env=cargo_env, check=True, timeout=600)
    for feature, (soname, _, _) in SONAMES.items():
        recipe = json.loads((ROOT / "toolchain/native-recipes" / feature / "recipe.json").read_bytes())
        symbols = json.loads((features / feature / "symbols.json").read_bytes())
        report = verify_patched(feature, (stock / "lib" / soname).read_bytes(), (out / soname).read_bytes(),
                                (features / feature / "feature.bin").read_bytes(), symbols, recipe)
        print(f"G-ELF5 patched {soname} {report['output_size']} B SHA256={report['output_sha256']} "
              f"hooks={report['hooks']}", flush=True)
    return out


def iap2_stub_providers(fixture, session, system_lib, work, assembler, ld, run):
    """libiap2session.so의 DT_NEEDED 중 고정 보관소에 없는 두 공급자를 함수 기호만 가진 스텁으로 만든다."""
    defined = set()
    for lib in sorted((Path(fixture) / "system/lib").glob("*.so")):
        defined |= {n for n, index, _ in _dynsym(lib.read_bytes()) if index}
    missing = sorted(n for n, index, kind in _dynsym(session.read_bytes()) if n and not index and n not in defined)
    source = work / "iap2-util.S"
    source.write_text(".syntax unified\n.arm\n.text\n" + "".join(
        f".global {n}\n.type {n}, %function\n{n}:\n    mov r0, #0\n    bx lr\n" for n in missing), encoding="ascii")
    run(assembler, "-EL", "-march=armv7-a", "--fatal-warnings", "-o", work / "iap2-util.o", source)
    empty = work / "iap2-empty.S"
    empty.write_text(".text\n", encoding="ascii")
    run(assembler, "-EL", "-march=armv7-a", "--fatal-warnings", "-o", work / "iap2-empty.o", empty)
    for soname, objects in (("libiap2util.so", [work / "iap2-util.o"]), ("libiap2osandroid.so", [work / "iap2-empty.o"])):
        run(*ld, "-shared", "--hash-style=sysv", "-soname", soname, "-o", system_lib / soname, *objects)


def prepare_guest(scratch, fixture, imports, assembler, lld):
    """공용 ARM 실행기와 지문 대조를 마친 V039 링커·기본 라이브러리를 준비한다."""
    scratch, fixture, imports, assembler, lld = map(Path, (scratch, fixture, imports, assembler, lld))
    verify_fixture(fixture, "v039")
    work = scratch / "qemu-kitkat19"
    work.mkdir(parents=True)
    env = os.environ.copy()
    libs = assembler.parent.parent / "lib/x86_64-linux-gnu"
    if libs.is_dir():
        env["LD_LIBRARY_PATH"] = str(libs) + os.pathsep + env.get("LD_LIBRARY_PATH", "")
    env["ZIG_LOCAL_CACHE_DIR"] = str(work / "zig-local")
    env["ZIG_GLOBAL_CACHE_DIR"] = str(work / "zig-global")

    def run(*args):
        subprocess.run([str(s) for s in args], env=env, check=True, cwd=work, timeout=180)

    for name in ("start", "mock"):
        run(assembler, "-EL", "-march=armv7-a", "--fatal-warnings", "-o",
            work / (name + ".o"), SOURCE / (name + ".S"))
    zig = (Path.home() / ".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig")
    compiler = os.environ.get("DANPUNG_GUEST_CC")
    cc = ([compiler, "--target=armv7-linux-gnueabi", "-march=armv7-a"] if compiler else
          [zig, "cc", "-target", "arm-linux-gnueabi", "-mcpu=cortex_a9"])
    def compile_c(name, obj, *flags):
        run(*cc, *flags, "-Oz", "-mfloat-abi=soft", "-ffreestanding", "-fno-builtin",
            "-fno-stack-protector", "-fno-unwind-tables", "-fno-asynchronous-unwind-tables",
            "-fno-sanitize=all", "-fPIC", "-nostdinc", "-c", SOURCE / (name + ".c"),
            "-o", work / obj)
    objects = [work / (name + ".o") for name in ("host", "lanes", "wireless", "carplay", "aa", "cpcore", "tbt")]
    for obj in objects:
        compile_c(obj.stem, obj.name)
    ld = [lld, *(["-flavor", "gnu"] if lld.stem == "rust-lld" else []),
          "-m", "armelf_linux_eabi", "--build-id=none", "-z", "max-page-size=4096"]
    run(*ld, "-pie", "--no-rosegment", "--hash-style=sysv", "--dynamic-linker=/system/bin/linker",
        "-e", "_start", "-z", "defs", "-o", work / "host", work / "start.o", *objects,
        "-L", imports, "-lc", "-ldl")
    root = work / "root"
    system_lib = root / "system/lib"
    system_lib.mkdir(parents=True)
    (root / "system/bin").mkdir()
    shutil.copyfile(fixture / "system/bin/linker", root / "system/bin/linker")
    (root / "system/bin/linker").chmod(0o755)
    for name in ("libc.so", "libdl.so"):
        shutil.copyfile(fixture / "system/lib" / name, system_lib / name)
    prop = root / "dev/__properties__"
    prop.parent.mkdir()
    prop.write_bytes(struct.pack("<4I", 20, 0, 0x504f5250, 0xfc6ed0ab).ljust(128 * 1024, b"\0"))
    prop.chmod(0o444)
    return work, system_lib, ld, run, compile_c, env


def guest_environment():
    """Do not let a same-named host JNI library shadow an ARM guest library."""
    guest_env = dict(os.environ)
    for key in ("LD_LIBRARY_PATH", "LD_PRELOAD", "ANDROID_PROPERTY_WORKSPACE", "QEMU_LD_PREFIX"):
        guest_env.pop(key, None)
    return guest_env


def run_mode(work, qemu, mode, expected=0, diagnostic=None, *, loopback=False):
    root = work / "root"
    guest_env = guest_environment()

    # KitKat 링커의 실행 파일 이름 길이 제한에 작업 폴더의 길이가 들어가지 않게 한다.
    command = [str(qemu), "-L", str(root), "./host", mode]
    if loopback:
        command = ["sh", "-ec", 'ip link set lo up && exec "$@"', "guest", *command]
    # KitKat Bionic 재귀 뮤텍스는 소유 TID를 16비트로 저장한다.
    result = subprocess.run(["unshare", "-Urnpf", "--mount-proc", "--kill-child", *command],
                            cwd=work, env=guest_env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=40)
    message = result.stdout.decode(errors="replace").strip()
    if result.returncode != expected or (diagnostic and diagnostic not in message):
        raise ValueError(f"G-ELF5 {mode}: rc={result.returncode}, 기대={expected}, {message}")
    print(f"G-ELF5 {mode} rc={result.returncode} {message}", flush=True)
    return result.returncode


def verify(scratch, fixture, products, imports, assembler, lld, qemu):
    fixture, products = Path(fixture), Path(products)
    work, system_lib, ld, run, compile_c, env = prepare_guest(scratch, fixture, imports, assembler, lld)
    root = work / "root"
    climate_libs = ("libDCarPlay.so", "libDAA.so")
    for name in ("libDGuest.so", "libDLanes.so", "libDWireless.so", *climate_libs):
        shutil.copyfile(products / name, system_lib / name)

    def guest(mode, expected, diagnostic=None):
        return run_mode(work, qemu, mode, expected, diagnostic, loopback=mode.startswith("CarPlayCore-"))

    guest("minimal", 0)
    for suffix in ("", "$nms1", "$nms8", "-absent", "-register-error", "-nonnative-then-nms1"):
        guest("WirelessPolicy" + suffix, 0)
    for mode in ("DLanesBridge", "DLanesBridge$nms1", "DLanesBridge$nms8",
                 "DLanesBridge-absent", "DLanesBridge-register-error",
                 "DLanesBridge-nonnative-then-nms1"):
        guest(mode, 0)
    # 포터가 만든 V039 CarPlay 2종(DPTRMP02/DAnchorV2)이 순정 사본보다 먼저 자리를 잡는다.
    patched = patched_carplay(work, fixture, assembler, run, env)
    for name in ("libCarPlayCore.so", "libiap2session.so"):
        shutil.copyfile(patched / name, system_lib / name)
    iap2_stub_providers(fixture, patched / "libiap2session.so", system_lib, work, assembler, ld, run)
    for name in sorted((fixture / "system/lib").glob("*.so")):
        if not (system_lib / name.name).exists():
            shutil.copyfile(name, system_lib / name.name)
    for mode in ("bind", "deferred", "iap2-bind", "iap2-deferred"):
        guest("CarPlayCore-" + mode, 0)
    for mode in ("uds", "nms8", "renamed", "absent", "fallback"):
        guest("DCarPlayBridge-" + mode, 0)
    marker = root / "data/nemesis/danpung-control/d_climate.addr"
    marker.parent.mkdir(parents=True)
    marker.touch()
    guest("DCarPlayBridge-marker", 0)
    marker.unlink()
    # The marker, fuses and UDS live only in this disposable guest and its network namespace.
    dev = marker.with_name("dev.mode")
    for bridge, fuse in (("DAaBridge", "DAA.off"), ("DCarPlayBridge", "DCarPlay.off")):
        guest(bridge + "-tbt", 0)
        for name in ("D.off", "D.off.safemode", "DCore.off", "DClimate.off", "DTbt.off", fuse):
            stop = marker.with_name(name)
            stop.touch()
            guest(bridge + "-tbt-off", 0)
            stop.unlink()
        dev.touch()
        guest(bridge + "-tbt", 0)
        dev.unlink()
    for mode in ("nms1", "nms8", "absent", "register-error", "deferred"):
        guest("DAaBridge-" + mode, 0)
    compile_c("aa", "aa-fixture.o", "-DDAA_FIXTURE", "-mthumb")
    receiver = system_lib / "libautoreceiver_infobank.so"
    for tap_tag, tap_val in (("on", "1"), ("off", "0")):
        tx_obj = work / f"transport-fixture-{tap_tag}.o"
        run(assembler, "-EL", "-mthumb", "-mcpu=cortex-a8", "--fatal-warnings",
            "--defsym", f"DANPUNG_RAW_TAP={tap_val}", "-o", tx_obj,
            ROOT / "src/kr-aanav/transport.S")
        run(*ld, "-shared", "-Bsymbolic", "-T", SOURCE / "mock.ld", "--hash-style=sysv",
            "-soname", receiver.name, "-z", "defs", "-o", receiver, work / "aa-fixture.o", tx_obj)
        guest("DAaBridge-fixture", 0)
    mock = system_lib / "libDanpungGuestOem.so"
    mock_flags = ["-shared", "-T", SOURCE / "mock.ld", "-z", "defs", "--allow-shlib-undefined"]
    run(*ld, *mock_flags, "--hash-style=sysv", "-soname", mock.name, "-o", mock,
        work / "mock.o", "--no-as-needed", system_lib / "libCarPlayCore.so")
    if list(dependencies(mock.read_bytes())) != ["libCarPlayCore.so"]:
        raise ValueError("합성 협력 모듈의 순정 의존성 누락")
    guest("bind", 0)
    guest("deferred", 0)
    control = system_lib / "libDHashControl.so"
    for style, expected in (("sysv", 0), ("gnu", 11)):
        run(*ld, *mock_flags, f"--hash-style={style}", "-soname", control.name,
            "-o", control, work / "mock.o")
        dynamic, _ = table(control.read_bytes(), 6)
        tags = {k for k, _ in struct.iter_unpack("<iI", dynamic)}
        if ((4 in tags), (0x6ffffef5 in tags)) != (style == "sysv", style == "gnu"):
            raise ValueError("해시 대조 모듈의 동적 태그 오류")
        guest("hash", expected, "DT_HASH" if style == "gnu" else None)
