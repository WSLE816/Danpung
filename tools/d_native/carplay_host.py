#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""64비트 Linux 호스트용 CarPlay 정적 라이브러리를 빌드하고 C 호출 경계를 검사한다."""
import argparse
import hashlib
import os
from pathlib import Path
import plistlib
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
WORKSPACE = ROOT / "src/d-native"
sys.path.insert(0, str(ROOT / "toolchain/chain"))
from fetch_tools import DEFAULT_CACHE, check_rustc


def build_host(out):
    if sys.platform != "linux" or struct.calcsize("P") != 8:
        raise ValueError("64비트 Linux 또는 WSL에서 실행하세요")
    out.mkdir(parents=True, exist_ok=True)
    rustc = DEFAULT_CACHE / "bin/rustc"
    if not rustc.exists():
        rustc = Path(shutil.which("rustc") or rustc)
    check_rustc(rustc)
    cargo = rustc.parent / "cargo"
    env = dict(os.environ, RUSTC=str(rustc), CARGO_INCREMENTAL="0")
    if env.get("CC"):
        cc = shlex.split(env["CC"])
    elif compiler := shutil.which("cc"):
        cc = [compiler]
    else:
        zig = Path.home() / ".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
        if not zig.is_file():
            raise FileNotFoundError("호스트 C 컴파일러를 설치하거나 CC를 지정하세요")
        cc = [str(zig), "cc", "-target", "x86_64-linux-gnu"]
    filename = "libd_carplay_host.a"
    with tempfile.TemporaryDirectory(prefix="d-carplay-host-") as temp:
        scratch = Path(temp)
        env["CARGO_TARGET_DIR"] = str(scratch / "target")
        subprocess.run([cargo, "rustc", "--release", "--offline", "--locked",
                        "-p", "d-carplay", "--features", "host-ffi", "--lib",
                        "--crate-type", "staticlib"], cwd=WORKSPACE, env=env, check=True)
        artifact = scratch / "target/release/libDCarPlay.a"
        harness = scratch / "host-check"
        subprocess.run([*cc, "-std=c11", "-Wall", "-Wextra", "-Werror",
                        "-I", WORKSPACE / "include", WORKSPACE / "crates/d-carplay/tests/host.c",
                        WORKSPACE / "crates/d-carplay/tests/queue_frame.c",
                        artifact, "-lgcc_s", "-lutil", "-lrt", "-lpthread", "-lm", "-ldl",
                        "-o", harness], env=env, check=True)
        stock_display = dict(uuid="Main", widthPixels=1920, heightPixels=720,
                             widthPhysical=292, heightPhysical=110, viewArea={"widthPixels": 1920})
        (scratch / "stock.bplist").write_bytes(plistlib.dumps({"displays": [stock_display]},
                                                              fmt=plistlib.FMT_BINARY))
        subprocess.run([harness, scratch], cwd=scratch, check=True, timeout=30)
        overlay = plistlib.loads((scratch / "overlay.bplist").read_bytes())
        main, cluster = overlay["displays"]
        panel = overlay["displayPanels"][0]
        if (main["uuid"], cluster["uuid"], cluster["type"]) != ("Center_Display", "Cluster_Display", 111):
            raise ValueError("S2 주 화면 또는 클러스터 불일치")
        if (panel["widthPhysical"], panel["heightPhysical"]) != (292, 110):
            raise ValueError("S2 와이드 화면 물리 치수 불일치")
        if set(main) & {"widthPixels", "heightPixels", "viewArea"} or main["viewAreas"][0]["widthPixels"] != 1920:
            raise ValueError("S2 와이드 전체 화면 영역 불일치")
        with tempfile.TemporaryDirectory(dir=out) as stage:
            dest = Path(stage) / filename
            shutil.copyfile(artifact, dest)
            digest = hashlib.sha256(dest.read_bytes()).hexdigest()
            size = dest.stat().st_size
            dest.replace(out / filename)
    print(f"{filename} {size} B SHA256={digest}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    build_host(parser.parse_args().out.resolve())
