# SPDX-License-Identifier: GPL-3.0-or-later
"""Rust 1.98 분리 메타데이터를 빌드 수명의 검색 경로에 공급한다."""
import hashlib
from pathlib import Path
import re
import shutil
import tarfile

from fetch_tools import ARCHIVE, ARCHIVE_SHA256, LIBDIR, TARGET, VERSION


def metadata_flags(cache: Path, scratch: Path) -> list[str]:
    lib = cache / "sysroot-kitkat19" / LIBDIR
    archives = [p for p in lib.iterdir()]
    kinds = [re.fullmatch(r"lib(core|compiler_builtins)-[0-9a-f]+\.rlib", p.name)
             for p in archives]
    if (len(kinds) != 2 or not all(kinds) or not all(p.is_file() for p in archives)
            or {m.group(1) for m in kinds} != {"core", "compiler_builtins"}):
        raise ValueError("Tier A sysroot에 허용된 두 rlib만 있어야 합니다")
    prefix = f"rust-std-{VERSION}-{TARGET}/rust-std-{TARGET}/{LIBDIR.as_posix()}/"
    wanted = {prefix + p.with_suffix(".rmeta").name for p in archives}
    scratch.mkdir()  # 호출마다 비어 있는 전용 경로를 사용한다.
    with (cache / ARCHIVE).open("rb") as raw:
        if hashlib.file_digest(raw, "sha256").hexdigest() != ARCHIVE_SHA256:
            raise ValueError("Rust 메타데이터 원본 SHA-256 불일치")
        raw.seek(0)
        with tarfile.open(fileobj=raw, mode="r|xz") as package:
            for member in package:
                if member.name in wanted:
                    if not member.isfile():
                        raise ValueError("Rust 메타데이터 멤버 형식 오류")
                    with package.extractfile(member) as src, (scratch / Path(member.name).name).open("xb") as out:
                        shutil.copyfileobj(src, out)
    if {p.name for p in scratch.iterdir()} != {Path(name).name for name in wanted}:
        raise ValueError("Rust core/compiler_builtins 메타데이터 불일치")
    # 직접 core와 전이 compiler_builtins 양쪽에 적용된다.
    return [f"-Lall={scratch}"]
