"""KitKat Tier A 전용 Rust 배포본을 검증하고 격리 sysroot를 준비한다."""

import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request


TARGET = "armv7-linux-androideabi"
VERSION = "1.98.1"
COMMIT = "48a229ceaefd4985c50990b14116b6d856af0985"
ARCHIVE = f"rust-std-{VERSION}-{TARGET}.tar.xz"
ARCHIVE_SHA256 = "334eafa31f3f4e5746306e20761566305e5e2c3a0caf04e54db4e733d303be62"
DEFAULT_CACHE = Path.home() / ".cache" / "danpung" / f"rust-{VERSION}"
LIBDIR = Path("lib/rustlib") / TARGET / "lib"


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def check_rustc(rustc):
    version = subprocess.check_output([str(rustc), "-vV"], text=True)
    fields = dict(line.split(": ", 1) for line in version.splitlines() if ": " in line)
    if (fields.get("release"), fields.get("commit-hash"), fields.get("LLVM version")) != (
        VERSION, COMMIT, "22.1.8"
    ):
        raise ValueError(f"rustc {VERSION} / LLVM 22.1.8 지문 불일치")


def check_archive(path):
    if path.stat().st_size != 27188320 or sha256(path) != ARCHIVE_SHA256:
        raise ValueError("KitKat Rust 타깃 아카이브 크기 또는 SHA-256 불일치")


def prepare_kitkat(cache=DEFAULT_CACHE, archive=None, rustc="rustc", download=False):
    """이미 준비된 캐시도 매번 원본 아카이브와 두 rlib의 내용을 대조한다."""
    check_rustc(rustc)
    cache = Path(cache)
    cache.mkdir(parents=True, exist_ok=True)
    cached = cache / ARCHIVE
    sysroot = cache / "sysroot-kitkat19"
    if archive:
        check_archive(Path(archive))
    if not cached.exists() and archive is None and not download:
        raise FileNotFoundError(f"오프라인 공급본이 필요합니다: --archive {ARCHIVE}")
    with tempfile.TemporaryDirectory(dir=cache) as scratch:
        stage = Path(scratch)
        if not cached.exists():
            incoming = stage / ARCHIVE
            if archive:
                shutil.copyfile(archive, incoming)
            else:
                url = f"https://static.rust-lang.org/dist/2026-09-03/{ARCHIVE}"
                with urllib.request.urlopen(url, timeout=180) as src, incoming.open("xb") as dst:
                    shutil.copyfileobj(src, dst)
            check_archive(incoming)
            incoming.replace(cached)
        check_archive(cached)
        prefix = f"rust-std-{VERSION}-{TARGET}/rust-std-{TARGET}/{LIBDIR.as_posix()}/"
        stage_root = stage / "sysroot"
        target = stage_root / LIBDIR
        target.mkdir(parents=True)
        hashes = {}
        with tarfile.open(cached, "r:xz") as package:
            for member in package:
                if not member.name.startswith(prefix):
                    continue
                name = member.name[len(prefix):]
                if not re.fullmatch(r"lib(?:core|compiler_builtins)-[a-f0-9]+\.rlib", name):
                    continue
                if not member.isfile() or name in hashes:
                    raise ValueError("Rust 타깃 멤버 형식 또는 중복 오류")
                with package.extractfile(member) as src, (target / name).open("xb") as dst:
                    shutil.copyfileobj(src, dst)
                hashes[name] = sha256(target / name)
        if {k.split("-")[0] for k in hashes} != {"libcore", "libcompiler_builtins"} or len(hashes) != 2:
            raise ValueError("core/compiler_builtins rlib 쌍 누락")
        if not sysroot.exists():
            try:
                stage_root.rename(sysroot)
            except OSError:
                if not sysroot.is_dir():
                    raise
        directory = sysroot / LIBDIR
        if directory.is_symlink() or set(hashes) != {entry.name for entry in directory.iterdir()}:
            raise ValueError("격리된 Tier A sysroot에는 두 rlib만 허용됩니다")
        if any((directory / k).is_symlink() or sha256(directory / k) != v for k, v in hashes.items()):
            raise ValueError("설치된 Tier A rlib SHA-256 불일치")
    return sysroot


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=DEFAULT_CACHE)
    parser.add_argument("--archive", type=Path)
    parser.add_argument("--rustc", default="rustc")
    parser.add_argument("--download", action="store_true", help="캐시 최초 준비 시에만 네트워크 사용")
    args = parser.parse_args()
    print(prepare_kitkat(args.cache, args.archive, args.rustc, args.download))
