"""후보와 바이트가 같은 Rust 대응 소스로 호스트 정적 라이브러리를 만들어 링크한다."""
from functools import lru_cache
import os
import json
from pathlib import Path, PurePosixPath
import shlex
import shutil
import subprocess
import sys
import tempfile
import zipfile

from tools.d_native.carplay_host import build_host

ROOT = Path(__file__).resolve().parents[2]


@lru_cache(maxsize=None)
def host_library(archive):
    if sys.platform != "linux":
        raise RuntimeError("CarPlay 정적 라이브러리는 64비트 Linux에서 검증하세요")
    work = tempfile.TemporaryDirectory(prefix="dcp-history-")
    out = Path(work.name) / "host"
    source_root = ROOT
    if archive:
        from tools.cp_history_check import archive_inventory, backend_digest, verify_backend_source
        from tools.outer_sources import D_NATIVE_PREFIX
        with zipfile.ZipFile(archive) as package:
            receipt = json.loads(package.read("BUILD_RECEIPT.json"))
            if receipt.get("outer_sources") == 0:
                if set(package.namelist()) != {"NEMESIS.data", "packages/danpung.zip", "BUILD_RECEIPT.json"}:
                    raise ValueError("후보 외부 아카이브 멤버 불일치")
                verify_backend_source(receipt, backend_digest())
            else:
                inventory = archive_inventory(archive)["sources"]
                if not inventory:
                    raise ValueError("후보 대응 소스 누락")
                source_root = Path(work.name) / "candidate"
                for member in inventory:
                    if not member.startswith(D_NATIVE_PREFIX):
                        continue
                    relative = PurePosixPath(member[len(D_NATIVE_PREFIX):])
                    if not relative.parts or relative.is_absolute() or ".." in relative.parts or "\\" in str(relative):
                        raise ValueError(f"잘못된 후보 대응 경로 {member}")
                    dest = source_root / relative
                    dest.parent.mkdir(parents=True,exist_ok=True)
                    dest.write_bytes(package.read(member))
        if source_root == ROOT:
            build_host(out)
        else:
            subprocess.run([sys.executable, "-I", "-B", source_root / "tools/d_native/carplay_host.py",
                            "--out", out], cwd=source_root, check=True)
    else:
        build_host(out)
    return work, out / "libd_carplay_host.a", source_root / "src/d-native/include"


def compile_host(source, output, *, flags=(), screen=False):
    _, archive, headers = host_library(os.environ.get("DANPUNG_CP_TEST_ARCHIVE"))
    compiler = shlex.split(os.getenv("CC", "cc"))
    if not shutil.which(compiler[0]):
        zig = Path.home() / ".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
        compiler = [str(zig), "cc", "-target", "x86_64-linux-gnu"]
    wraps = ["-Wl,--wrap=" + name for name in ("poll", "recv", "clock_gettime")] if screen else []
    subprocess.run([*compiler, "-std=c11", "-D_DEFAULT_SOURCE", "-O2", "-UNDEBUG", "-Wall", "-Wextra",
                    "-Werror", *flags, "-I", headers, source, archive,
                    *wraps, "-lgcc_s", "-lutil", "-lrt", "-lpthread", "-lm", "-ldl", "-o", output],
                   check=True, timeout=120)
