"""지정한 ARM DSO와 V039 포터 결과의 실제 그룹 24 콜백을 QEMU에서 검사한다."""
import argparse
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import time
import uuid


ROOT = Path(__file__).resolve().parents[2]


def frame(ultra):
    def field(iid, value):
        return (4 + len(value)).to_bytes(2, "big") + iid.to_bytes(2, "big") + value

    # 실제 무선 연결 정보 없이 Java와 같은 구조의 프레임을 만든다.
    wifi = field(0, b"Fixture\x00") + field(1, b"fixture-key\x00") + field(3, b"192.0.2.1\x00")
    device = bytes.fromhex("020000000000").hex(":").encode() + b"\x00"
    pairing = str(uuid.UUID(int=0)).encode() + b"\x00"
    values = [wifi, (7000).to_bytes(4, "big"), device, pairing, b"950.7.1\x00", b"19.0\x00"]
    wire = b"".join(field(iid, value) for iid, value in enumerate(values, 1))
    if ultra:
        wire += field(7, field(0, b"44C9FA31EC\x00") + field(1, (985).to_bytes(4, "big")))
    return b"@@" + (len(wire) + 6).to_bytes(2, "big") + b"\x43\x01" + wire


def run_matrix(work, qemu):
    from tools.d_native.guest import guest_environment

    env = guest_environment()
    data = work / "fixture-data"
    files = data / "data/com.daudio.app.dipo/files"
    flags = data / "nemesis/danpung-control"
    flags.mkdir(parents=True)
    files.mkdir(parents=True)
    # ready PID와 /proc의 소유자는 각각의 독립 네임스페이스 안에서 일치해야 한다.
    owner = ('(exec -a com.daudio.app.dipo sleep 30) & pid=$!; '
             'echo "$pid" > /data/data/com.daudio.app.dipo/files/danpung-theme.ready; '
             'while ! grep -azqx com.daudio.app.dipo /proc/$pid/cmdline; do sleep .01; done; exec "$@"')
    prefix = ["bwrap", "--unshare-user", "--uid", "0", "--gid", "0", "--unshare-net", "--unshare-pid",
              "--ro-bind", "/", "/", "--proc", "/proc", "--dev-bind", "/dev", "/dev", "--bind", data, "/data",
              "--chdir", work, "--", "bash", "-ec", owner, "guest", qemu, "-L", work / "root", "./host"]
    cases = [
        ("stock", False, False, 2, False, 0),
        # S1의 과거 버전 2 게이트와 온전한 무자산 프레임이 남아 있어도 순정 경로를 사용한다.
        ("stock", True, False, 2, False, 0),
        ("ultra", True, True, 1, True, 0),
        ("stock", True, True, 2, False, 0),
        ("stock", True, False, 1, True, 0),
        ("stock", True, False, 2, True, 0),
        ("stock", True, True, 1, False, 0),
        ("stock", True, False, 2, False, 21),
    ]
    for expected, climate, theme, version, asset, age in cases:
        for name, enabled in (("cpclimate.on", climate), ("cptheme.on", theme)):
            if enabled:
                (flags / name).touch()
            else:
                (flags / name).unlink(missing_ok=True)
        (files / "danpung-theme.gate").write_bytes(f"{version} 1 0 {int(time.monotonic())-age} 1\n".encode())
        reply = frame(asset)
        assert (b"44C9FA31EC" in reply) == asset
        (files / "danpung-theme.reply").write_bytes(reply)
        req = files / "danpung-theme.req"
        req.unlink(missing_ok=True)
        subprocess.run([*prefix, "CarPlayCore-iap2-" + expected], env=env, check=True, timeout=20)
        if theme and climate:
            assert req.read_bytes() == (b"1 1 1 1\n" if expected == "ultra" else b"1 1 0 3\n")
        else:
            assert not req.exists()
    print(f"V039/ARM iAP2 group 24 + 0x4301 send: {len(cases)}/{len(cases)}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("product", type=Path, help="검사할 libDCarPlay.so")
    parser.add_argument("--fixtures", type=Path, help="지문이 등록된 runtime-fixtures 폴더")
    args = parser.parse_args()
    build = runpy.run_path(str(ROOT / "tools/build-d-native.py"))
    import guest
    import test_kit

    fixture = (args.fixtures or build["fixtures_default"]()) / "kitkat19-neev-v039"
    build["verify_fixture"](fixture)
    from build import linker
    lld = linker()
    cache = Path.home() / ".cache/danpung"
    bundle = Path.home() / "leafia-dev/toolchain"
    program = build["program"]
    assembler = program("arm-linux-gnueabi-as", *(p / "arm-binutils-root/usr/bin/arm-linux-gnueabi-as"
                                                   for p in (cache, bundle)))
    qemu = program("qemu-arm-static", *(p / "qemu-root/usr/bin/qemu-arm-static" for p in (cache, bundle)))
    libdir = assembler.parents[1] / "lib/x86_64-linux-gnu"
    if libdir.is_dir():
        os.environ["LD_LIBRARY_PATH"] = str(libdir)
    with tempfile.TemporaryDirectory(prefix="dp-iap2-") as scratch:
        work, system, ld, run, _, env = guest.prepare_guest(Path(scratch), fixture, fixture / "system/lib", assembler, lld)
        patched = guest.patched_carplay(work, fixture, test_kit.take) / "libiap2session.so"
        shutil.copyfile(patched, system / patched.name)
        guest.iap2_stub_providers(fixture, patched, system, work, assembler, ld, run)
        for lib in (fixture / "system/lib").glob("*.so"):
            if not (system / lib.name).exists():
                shutil.copyfile(lib, system / lib.name)
        shutil.copyfile(args.product, system / "libDCarPlay.so")
        run_matrix(work, qemu)
