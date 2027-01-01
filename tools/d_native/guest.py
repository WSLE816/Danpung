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
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(Path(__file__).resolve().parent), str(ROOT / "tools")]
from kitkat_fixture import dependencies, table, verify_fixture

GUEST_FILES = "guest-files"  # D-native를 빌드한 호스트가 제품 옆에 둔 시험 파일. 없으면 시험 묶음에서 꺼낸다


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


def patched_carplay(work, fixture, take):
    """트램펄린을 포터의 펌웨어 시험으로 V039 순정에 적용한 뒤 독립 대조한다. take는 이름을 받아 그 파일의 경로를 준다."""
    from cp_verify import verify as verify_patched, SONAMES
    stock, features, out = stock_root(fixture), work / "cp-features", work / "cp-patched"
    for name in (f"cp-features/{feature}/{part}" for feature in SONAMES for part in ("feature.bin", "symbols.json")):
        (work / name).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(take(name), work / name)
    out.mkdir()
    subprocess.run([take("bin/firmware"), "cp_projection::tests::firmware"], cwd=work, check=True, timeout=600,
                   env=dict(os.environ, DANPUNG_TEST_STOCK=str(stock), DANPUNG_NATIVE_PLANS=str(features),
                            DANPUNG_TEST_OUT=str(out)))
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


def gal_fixture(work, qemu):
    """Supply four development permissions in the disposable guest only."""
    data = bytearray()

    def node(word):
        pos = len(data)
        data.extend(struct.pack("<5I", len(word), 0, 0, 0, 0) + word + b"\0")
        data.extend(b"\0" * (-len(data) % 4))
        return pos

    root, sys_node, product = (node(k) for k in (b"", b"sys", b"danpung"))
    struct.pack_into("<I", data, root + 16, sys_node)
    struct.pack_into("<I", data, sys_node + 16, product)
    # Sibling keys ordered first by length and then by byte value.
    link = product + 16
    for name in (b"evm", b"diag", b"aaradio", b"aaenergy"):
        entry = node(name)
        struct.pack_into("<I", data, link, entry)
        link = entry + 12
        struct.pack_into("<I", data, entry + 4, len(data))
        data.extend(struct.pack("<I92s", 0x01000002, b"1") + b"sys.danpung." + name + b"\0")
        data.extend(b"\0" * (-len(data) % 4))
    header = struct.pack("<4I", len(data), 0, 0x504f5250, 0xfc6ed0ab).ljust(128, b"\0")
    area = work / "root/dev/__properties__"
    original = area.read_bytes()
    try:
        area.chmod(0o600)
        area.write_bytes((header + data).ljust(128 * 1024, b"\0"))
        area.chmod(0o444)
        run_mode(work, qemu, "DAaBridge-gal")
    finally:
        area.chmod(0o600)
        area.write_bytes(original)
        area.chmod(0o444)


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


def verify(scratch, fixture, products, imports, assembler, lld, qemu, take=None):
    """take는 시험 묶음에서 파일을 꺼내는 함수다. 없으면 제품 옆의 guest-files를 쓴다."""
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
    for suffix in ("-delete", "-delete$nms8", "-delete-error", "-binder", "-binder$nms8", "-binder-error"):
        guest("WirelessPolicy" + suffix, 0)
    for mode in ("DLanesBridge", "DLanesBridge$nms1", "DLanesBridge$nms8",
                 "DLanesBridge-absent", "DLanesBridge-register-error",
                 "DLanesBridge-nonnative-then-nms1"):
        guest(mode, 0)
    # 포터가 만든 V039 CarPlay 2종(DPTRMP02/DAnchorV2)이 순정 사본보다 먼저 자리를 잡는다.
    given = products / GUEST_FILES
    patched = patched_carplay(work, fixture, given.joinpath if given.is_dir() or take is None else take)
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
            "-soname", receiver.name, "-z", "defs", "-o", receiver, work / "aa-fixture.o", tx_obj,
            # As on both receiver generations, resolve usleep through a
            # retained Bionic dependency. Exercise actual input pacing.
            "--no-as-needed", system_lib / "libc.so")
        guest("DAaBridge-fixture", 0)
        gal_fixture(work, qemu)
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
