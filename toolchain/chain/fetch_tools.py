"""고정 Rust와 KitKat Tier A 전용 sysroot를 공식 배포본에서 준비하고 검증한다."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path, PurePosixPath
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
from typing import NamedTuple
import urllib.request


TARGET = "armv7-linux-androideabi"
VERSION = "1.98.1"
COMMIT = "48a229ceaefd4985c50990b14116b6d856af0985"
ARCHIVE = f"rust-std-{VERSION}-{TARGET}.tar.xz"
ARCHIVE_SHA256 = "334eafa31f3f4e5746306e20761566305e5e2c3a0caf04e54db4e733d303be62"
DIST = "https://static.rust-lang.org/dist/2026-09-03/"
DEFAULT_CACHE = Path(os.environ.get("DANPUNG_CACHE") or Path.home() / ".cache/danpung") / f"rust-{VERSION}"
LIBDIR = Path("lib/rustlib") / TARGET / "lib"

# 공식 명세 channel-rust-1.98.1.toml의 xz_hash. clippy는 D-native 검증이, i686은 Linux 시험이 쓴다.
ARM_STD = {
    ("rust-std", "armv7-unknown-linux-musleabi"): "3c139a8912e5a8fcb69f1cd6ddeb4906da14eb26a443ffe0db33994dd4432fcc",
    ("rust-std", "armv7a-none-eabi"): "f1fd8284835f50f54f6a6aad9cfc97358741f6d1192c5dc113e042e2f4dd9b05",
}
RUST_ARCHIVES = {
    "x86_64-pc-windows-msvc": {
        ("rustc", "x86_64-pc-windows-msvc"): "cb5370843a9d15ce6e6cf6461b4c997722220d268d0d813c2b2b86f3ed59ac24",
        ("cargo", "x86_64-pc-windows-msvc"): "d6e8c738a0503b16b04db3838a38769620d553e436f632d2ebf667f793b2d44d",
        ("clippy", "x86_64-pc-windows-msvc"): "12d0b3606a66d01aebaf7fa282e2164779150dec52935ca3d07fa6fd3ec776fd",
        ("rust-std", "x86_64-pc-windows-msvc"): "42727764a01a54db7423e43db08a9c818405679af6a9a677068e8cd4b8361242",
        **ARM_STD,
    },
    "x86_64-unknown-linux-gnu": {
        ("rustc", "x86_64-unknown-linux-gnu"): "e974f036b28565f37c0f3bd92ddefa809bee16c04f9dcf07b9ed96e05aaaf7c4",
        ("cargo", "x86_64-unknown-linux-gnu"): "ea1de9f9e23107d97ee2b41a72c552f34064a593da503789218387aee59f3ba4",
        ("clippy", "x86_64-unknown-linux-gnu"): "e167f333be24e1d5eea56ea563c7def0aa0bd613f5ce3445976c93b0288799d1",
        ("rust-std", "x86_64-unknown-linux-gnu"): "fa3ff450172a16c026944030230c5069947af93c728d9179971d44e5e0cfb561",
        ("rust-std", "i686-unknown-linux-musl"): "c1b066d393bf15bcdf823388b4358b5d339fe064cc48c8a08e1b7ff6f41abcf3",
        **ARM_STD,
    },
}
# 설치된 bin·lib의 파일 목록. 목록 자체의 지문을 고정해 파일과 목록을 함께 바꾼 경우도 거절한다.
RUST_FILES = "lib/rustlib/danpung-files.sha256"
RUST_FILES_SHA256 = {
    "x86_64-pc-windows-msvc": "9b4fc0cab2f8474dd34d0e45a582f8925212caeb5458e6e4728843b2d0997b59",
    "x86_64-unknown-linux-gnu": "0a9f64229f2b072994651320c5186544979853be8d973edd8a02fecedf1407d7",
}
EXE = ".exe" if os.name == "nt" else ""


class Rust(NamedTuple):
    root: Path  # 두 ARM 타깃의 --sysroot
    rustc: Path
    cargo: Path
    lld: Path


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


def download_archive(path):
    with urllib.request.urlopen(DIST + path.name, timeout=180) as src, path.open("xb") as dst:
        shutil.copyfileobj(src, dst)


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
                download_archive(incoming)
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
        refuse_rust_src(sysroot)
        directory = sysroot / LIBDIR
        if directory.is_symlink() or set(hashes) != {entry.name for entry in directory.iterdir()}:
            raise ValueError("격리된 Tier A sysroot에는 두 rlib만 허용됩니다")
        if any((directory / k).is_symlink() or sha256(directory / k) != v for k, v in hashes.items()):
            raise ValueError("설치된 Tier A rlib SHA-256 불일치")
    return sysroot


def rust_host():
    machine = platform.machine().lower()
    host = {"win32": "x86_64-pc-windows-msvc", "linux": "x86_64-unknown-linux-gnu"}.get(sys.platform)
    if host is None or machine not in ("amd64", "x86_64"):
        raise ValueError(f"고정 Rust는 x86-64 Windows와 Linux용입니다: {sys.platform} {machine}")
    return host


def refuse_rust_src(sysroot):
    """rust-src가 있으면 rustc가 이 PC의 사용자 폴더 경로를 ARM 실행 파일에 써 넣는다."""
    found = [name for name in ("src", "rustc-src", "manifest-rust-src")
             if os.path.lexists(Path(sysroot) / "lib/rustlib" / name)]
    if found:
        raise ValueError(f"rust-src가 들어 있는 Rust는 쓸 수 없습니다: {Path(sysroot) / 'lib/rustlib' / found[0]}")


def unpack_rust(archive, stage):
    """배포본의 bin과 lib만 펼치고 {상대 경로: SHA-256}을 돌려준다."""
    hashes = {}
    with tarfile.open(archive, "r|xz") as package:
        for member in package:
            path = PurePosixPath(member.name)
            # <배포본>/<구성 요소>/{bin,lib}/...
            if member.isdir() or len(path.parts) < 4 or path.parts[2] not in ("bin", "lib"):
                continue
            name = "/".join(path.parts[2:])
            if not member.isfile() or ".." in path.parts or name in hashes:
                raise ValueError(f"Rust 배포본의 멤버 형식 또는 중복 오류: {member.name}")
            target = stage / name
            target.parent.mkdir(parents=True, exist_ok=True)
            digest = hashlib.sha256()
            with package.extractfile(member) as src, target.open("xb") as dst:
                while block := src.read(1 << 20):
                    digest.update(block)
                    dst.write(block)
            target.chmod(0o755 if member.mode & 0o100 else 0o644)
            hashes[name] = digest.hexdigest()
    return hashes


def move_folder(source, target):
    """이름을 바꿔 한 번에 드러낸다. Windows 백신이 새 파일을 여는 동안에는 잠시 기다린다."""
    for wait in (0.2, 0.5, 1, 2, 4, 8, 0):
        try:
            source.rename(target)
            return
        except OSError:
            if target.is_dir():  # 다른 과정이 먼저 놓았다. 내용은 verify_rust가 확인한다.
                return
            if not wait:
                raise
            time.sleep(wait)


def install_rust(root=None, archives=None, download=False):
    """공식 배포본으로 root의 bin과 lib을 만든다. 이미 있으면 파일을 대조하기만 한다.

    rustup, PATH, root 안의 KitKat sysroot는 건드리지 않는다.
    """
    root = Path(root or DEFAULT_CACHE)
    host = rust_host()
    if any(os.path.lexists(root / name) for name in ("bin", "lib")):
        return verify_rust(root)
    pins = {f"{package}-{VERSION}-{target}.tar.xz": digest
            for (package, target), digest in RUST_ARCHIVES[host].items()}
    given = {name: Path(archives) / name for name in pins if archives and (Path(archives) / name).is_file()}
    if not download and (absent := sorted(pins.keys() - given.keys())):
        raise FileNotFoundError(f"오프라인 Rust 배포본이 필요합니다: {', '.join(absent)}")
    root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root) as scratch:
        incoming, stage = Path(scratch) / "archives", Path(scratch) / "rust"
        incoming.mkdir()

        def obtain(name):
            path = given.get(name) or incoming / name
            if name not in given:
                download_archive(path)
            if sha256(path) != pins[name]:
                raise ValueError(f"Rust 배포본 SHA-256 불일치: {name}")
            return path

        # 펼치기 전에 모든 배포본을 대조한다.
        with ThreadPoolExecutor(4) as pool:
            sources = list(pool.map(obtain, pins))
            parts = list(pool.map(unpack_rust, sources, [stage] * len(sources)))
        hashes = {name: digest for part in parts for name, digest in part.items()}
        if len(hashes) != sum(map(len, parts)):
            raise ValueError("Rust 배포본끼리 같은 파일이 겹칩니다")
        refuse_rust_src(stage)
        listing = "".join(f"{hashes[name]}  {name}\n" for name in sorted(hashes)).encode()
        if (digest := hashlib.sha256(listing).hexdigest()) != RUST_FILES_SHA256[host]:
            raise ValueError(f"Rust 파일 목록 지문 불일치: {digest}")
        (stage / RUST_FILES).write_bytes(listing)
        # rustc가 있는 bin을 마지막에 놓는다. 중간에 끊기면 bin이 없어 어떤 빌더도 이 사본을 쓰지 못한다.
        for name in ("lib", "bin"):
            move_folder(stage / name, root / name)
    return verify_rust(root)


def verify_rust(root=None):
    """저장된 목록과 bin·lib의 모든 파일을 대조한다. 빠지거나 바뀌거나 더해진 파일이 있으면 거절한다."""
    root = Path(root or DEFAULT_CACHE).absolute()
    host = rust_host()
    if not any(os.path.lexists(root / name) for name in ("bin", "lib")):
        raise FileNotFoundError(f"고정 Rust {VERSION}이 없습니다: {root} (toolchain/chain/fetch_tools.py --rust --download)")
    refuse_rust_src(root)
    problems = [f"타깃 없음 {target}" for package, target in RUST_ARCHIVES[host]
                if package == "rust-std" and not (root / "lib/rustlib" / target / "lib").is_dir()]
    raw = (root / RUST_FILES).read_bytes() if (root / RUST_FILES).is_file() else b""
    if hashlib.sha256(raw).hexdigest() != RUST_FILES_SHA256[host]:
        problems.append("파일 목록이 없거나 다름")
    else:
        expected = {name: digest for digest, name in (line.split("  ", 1) for line in raw.decode().splitlines())}
        found, links = {}, []

        def scan(path):
            # 정션과 심볼릭 링크는 목록 밖이나 자기 상위 폴더를 가리킬 수 있어 따라가지 않는다.
            if path.is_symlink() or getattr(path.lstat(), "st_file_attributes", 0) & 0x400:
                links.append(path.relative_to(root).as_posix())
            elif path.is_dir():
                for child in path.iterdir():
                    scan(child)
            elif path.is_file():
                found[path.relative_to(root).as_posix()] = path

        for name in ("bin", "lib"):
            if os.path.lexists(root / name):
                scan(root / name)
        found.pop(RUST_FILES, None)
        with ThreadPoolExecutor(8) as pool:
            names = sorted(expected.keys() & found.keys())
            changed = [name for name, digest in zip(names, pool.map(sha256, (found[n] for n in names)))
                       if digest != expected[name]]
        for label, rows in (("빠짐", sorted(expected.keys() - found.keys())), ("바뀜", changed),
                            ("목록에 없음", sorted(found.keys() - expected.keys())), ("링크", sorted(links))):
            if rows:
                problems.append(f"{label} {len(rows)}개({', '.join(rows[:3])})")
    if problems:
        raise ValueError(f"고정 Rust가 온전하지 않습니다: {'; '.join(problems)}. "
                         f"설치 중인 다른 과정이 없으면 {root}의 bin과 lib을 지우고 다시 설치하세요.")
    return Rust(root, root / ("bin/rustc" + EXE), root / ("bin/cargo" + EXE),
                root / "lib/rustlib" / host / ("bin/rust-lld" + EXE))


def rust_environment(rust, base=None, temp=None):
    """빌드 과정에만 넘길 환경. 고정 Rust를 PATH 맨 앞에 두고 컴파일 결과를 바꾸는 설정을 뺀다."""
    env = {key: value for key, value in (os.environ if base is None else base).items()
           if key == "CARGO_HOME" or not key.startswith(("CARGO_", "RUSTC", "RUSTDOC", "RUSTFLAGS", "RUSTUP_", "CLIPPY_"))}
    path = next((key for key in env if key.upper() == "PATH"), "PATH")
    env[path] = os.pathsep.join(filter(None, (str(rust.rustc.parent), env.get(path))))
    env["RUSTC"] = str(rust.rustc)  # Cargo 설정 파일의 build.rustc는 PATH보다 먼저 쓰인다.
    if temp is not None:
        env.update(dict.fromkeys(("TEMP", "TMP", "TMPDIR"), str(temp)))
    return env


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=DEFAULT_CACHE)
    parser.add_argument("--archive", type=Path)
    parser.add_argument("--rustc", default="rustc")
    parser.add_argument("--rust", action="store_true", help=f"고정 Rust {VERSION}도 설치하거나 대조하고 그 rustc를 사용")
    parser.add_argument("--rust-archives", type=Path, help="미리 받은 Rust 배포본 폴더")
    parser.add_argument("--download", action="store_true", help="캐시 최초 준비 시에만 네트워크 사용")
    args = parser.parse_args()
    if args.rust:
        args.rustc = install_rust(args.cache, args.rust_archives, args.download).rustc
        print(args.rustc)
    print(prepare_kitkat(args.cache, args.archive, args.rustc, args.download))
