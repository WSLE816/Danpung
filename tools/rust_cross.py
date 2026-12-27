# SPDX-License-Identifier: GPL-3.0-or-later
"""Cargo로 만드는 ARM 실행 파일이 Windows와 Linux에서 같은 바이트가 되게 한다.

호스트가 바이트에 남기는 값은 세 가지다. Cargo가 호스트 이름을 섞어 정하는 -C metadata, 패닉 위치의 경로 구분자,
rust-lld가 .comment에 쓰는 자기 빌드 경로다. 모두 Linux에서 나오는 값으로 고정한다.
"""
import os
from pathlib import Path
import re
import tomllib

from d_native.rustc_wrapper import use_wrapper

EXE = ".exe" if os.name == "nt" else ""
# 고정 Rust 1.98.1의 Linux용 rust-lld가 쓰는 문자열. LLD는 LLD_VERSION 환경 변수가 있으면 그 값을 쓴다.
LLD_VERSION = "Linker: LLD 22.1.8 (/checkout/src/llvm-project/llvm 52ed14fcd56afc30f9cccd8ca8ce237c2eef7e04)"
# 선언만 있어 패닉 위치를 남기지 않는 크레이트. 파일이 많아 넣으면 Windows 명령줄 한도를 넘는다.
NO_PANICS = ("libc",)


def outside_sources(crate):
    """크레이트가 #[path]로 읽는 다른 폴더의 소스. rustc는 선언한 파일의 폴더에 속성의 경로를 그대로 이어 적는다."""
    return sorted({path.parent.relative_to(crate) / target for path in (crate / "src").rglob("*.rs")
                   for target in re.findall(r'^\s*#\[path = "([^"]+)"\]', path.read_text(encoding="utf-8"), re.M)
                   if target.startswith("../")})


def path_flags(crate, crates):
    """소스 파일마다 '/'로 적은 이름을 준다. 폴더만 바꾸면 rustc가 나머지를 호스트 구분자로 잇는다."""
    if os.name != "nt":
        return []
    sources = {p.relative_to(crate): p.relative_to(crate).as_posix() for p in sorted((crate / "src").rglob("*.rs"))}
    sources |= {p: p.as_posix() for p in outside_sources(crate)}
    home = Path(os.environ.get("CARGO_HOME") or Path.home() / ".cargo").absolute()
    for row in tomllib.loads((crate / "Cargo.lock").read_text(encoding="utf-8"))["package"]:
        if "checksum" in row and row["name"] in crates and row["name"] not in NO_PANICS:
            files = sorted(home.glob(f"registry/src/*/{row['name']}-{row['version']}/src/**/*.rs"))
            sources |= {p: "/home/build/.cargo/" + p.relative_to(home).as_posix() for p in files}
    return [f"--remap-path-prefix={path}={name}" for path, name in sources.items()]


def check_paths(data, *folders):
    """바꾸지 못한 경로가 산출물에 남았으면 멈춘다. 다른 호스트와 바이트가 달라지고 개인 경로가 공개될 수 있다."""
    left = re.findall(rb"[\w.-]*\\[\w.-]+\.rs", data)
    left += [text for folder in folders for text in {str(folder).encode(), folder.as_posix().encode()} if text in data]
    if left:
        raise ValueError(f"빌드 호스트의 경로가 남았습니다: {left[:3]}")
