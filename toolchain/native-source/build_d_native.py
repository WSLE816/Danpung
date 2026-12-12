#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""외부 USB source/d-native/에서 libDLanes.so, libDCarPlay.so, libDAA.so, bin/DCore를 재빌드한다.

  python3 -I -B toolchain/native-source/build_d_native.py --out <새 폴더> [--lint]

source/d-native/ 트리를 풀어 둔 폴더에서 실행한다. 이 파일 위치의 두 단계 위(source/d-native)를 저장소 루트로
삼아 그 안의 tools/d_native · toolchain/chain 모듈만 import하고, 고정 Rust·musl·ARM binutils는 도구 캐시
(~/.cache/danpung, toolchain/chain/rebuild.py fetch-tools)에서만 읽는다. 차량 KitKat 픽스처 실행 검증은
tools/build-d-native.py --verify가 맡으며, 이 진입점은 같은 빌드 함수로 산출물 바이트만 재현한다.
libDCarPlay.so는 동봉한 d-danpung-cp의 VSPI 두 종류와 DiPlay 파생 크레이트 4종을 빌드 입력으로 사용한다.
--lint는 clippy가 있는 Rust 설치에서 출고 관문과 같은 lint를 함께 돌린다(산출물 바이트에는 영향 없음).
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys

TREE = Path(__file__).resolve().parents[2]


def modules():
    sys.path[:0] = [str(TREE / "tools/d_native"), str(TREE / "toolchain/chain"), str(TREE)]
    import build as dbuild
    import contract
    import elf
    import fetch_tools
    import kitkat_fixture
    loaded = {m.__name__: Path(m.__file__).resolve() for m in (dbuild, contract, elf, fetch_tools, kitkat_fixture)}
    foreign = {k: str(v) for k, v in loaded.items() if not v.is_relative_to(TREE)}
    if foreign or Path(dbuild.REPO).resolve() != TREE:
        raise SystemExit(f"build_d_native.py: 트리 밖 모듈 사용 {foreign} REPO={dbuild.REPO}")
    return dbuild, contract, elf, fetch_tools, kitkat_fixture, loaded


def build_products(out, *, lint=False):
    dbuild, contract, elf, fetch_tools, kitkat_fixture, loaded = modules()
    contract.generate()  # check mode: the shipped generated ABI files match the shipped schema
    _, _, lld = dbuild.rust_tools()
    cached = Path.home() / ".cache/danpung/arm-binutils-root/usr/bin/arm-linux-gnueabi-as"
    assembler = cached if cached.is_file() else Path(shutil.which("arm-linux-gnueabi-as") or cached)
    libdir = assembler.parents[1] / "lib/x86_64-linux-gnu"
    if libdir.is_dir():
        os.environ["LD_LIBRARY_PATH"] = os.pathsep.join(filter(None, (str(libdir), os.environ.get("LD_LIBRARY_PATH"))))
    out.mkdir(parents=True)
    imports = out / "imports"
    kitkat_fixture.build_imports(TREE / "src/d-native/schema/kitkat19_symbols.json", imports, assembler, lld)
    products = out / "products"
    dbuild.build(products, imports, fetch_tools.DEFAULT_CACHE, lint=lint)
    for name, limit in elf.JNI_SIZE_LIMITS.items():
        elf.require((products / name).stat().st_size <= limit, f"{name} {limit:,} B 상한")
    digests = {n: hashlib.sha256((products / n).read_bytes()).hexdigest() for n in dbuild.PRODUCT_NAMES}
    return {"products": digests, "modules": {k: str(v) for k, v in loaded.items()}}


def main(argv=None):
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument("--out", type=Path, required=True, help="새 출력 폴더")
    cli.add_argument("--lint", action="store_true", help="clippy lint 관문도 실행")
    args = cli.parse_args(argv)
    if args.out.exists():
        raise SystemExit("build_d_native.py: 새 출력 폴더를 지정하세요")
    report = build_products(args.out.resolve(), lint=args.lint)
    pins = TREE / "packaging/binary-pins.json"
    if pins.is_file():
        want = json.loads(pins.read_bytes())
        report["pins"] = {n: want.get("d-native/" + n) == d for n, d in report["products"].items()}
    print(json.dumps(report, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
