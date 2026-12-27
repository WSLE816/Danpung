#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""CarPlay Micro-ABI v2 트램펄린 2종을 BUILD.json 그대로 빌드하고 포터 레시피 입력을 만든다.

`toolchain/native-source/build.py`(외부 USB 구동기)로 기능 폴더를 컴파일·링크한 뒤 `.seg`
바이트(표는 0)를 feature.bin으로, 진입점 오프셋(Thumb 비트 포함)과 푸터 검사 결과를
symbols.json으로 쓴다. 포터는 이 feature.bin의 SHA-256만 승인한다.

  python3 -I -B tools/d_native/cp_feature.py --out <새 폴더>
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
SPEC = ROOT / "toolchain/native-source/BUILD.json"
DRIVER = ROOT / "toolchain/native-source/build.py"
FEATURES = {
    # feature: (table symbol, footer symbol, target id, build label, table words, entry magic, entries)
    "carplay-core": ("cpc_table", "cp_footer", 1, b"DCP097r3", 43, b"DCE1", ("cpc_display_complete",)),
    "iap2-session": ("theme_table", "ip_footer", 2, b"DI2097r3", 10, b"DIE1",
                     ("theme_original_features", "theme_original_group", "theme_original_value")),
}


def fail(message):
    raise SystemExit("cp_feature: " + message)


def tools():
    zig = Path.home() / ".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
    candidates = [Path.home() / ".cache/danpung/arm-binutils-root/usr/bin",
                  Path.home() / "leafia-dev/toolchain/arm-binutils-root/usr/bin"]
    binutils = next((p for p in candidates if (p / "arm-linux-gnueabi-as").is_file()), None)
    if not zig.is_file() or binutils is None:
        fail("zig 0.17.1 또는 arm-linux-gnueabi binutils 없음 (WSL에서 실행하세요)")
    return zig, binutils


def symbols(image):
    shoff = struct.unpack_from("<I", image, 32)[0]
    shnum, shstrndx = struct.unpack_from("<HH", image, 48)
    rows = [struct.unpack_from("<10I", image, shoff + 40 * i) for i in range(shnum)]
    names = rows[shstrndx]

    def name(table, off):
        start = table[4] + off
        return image[start:image.index(b"\0", start)].decode()
    sections = {name(names, r[0]): r for r in rows}
    symtab = sections[".symtab"]
    strtab = rows[symtab[6]]
    out = {}
    for pos in range(symtab[4], symtab[4] + symtab[5], 16):
        off, value, _size, info, _other, shndx = struct.unpack_from("<IIIBBH", image, pos)
        if off and shndx:
            out[name(strtab, off)] = (value, info & 15)
    return sections, out


def build(out, programs=None):
    zig, binutils = programs or tools()
    spec = json.loads(SPEC.read_bytes())
    result = {}
    with tempfile.TemporaryDirectory(prefix="cp-feature-") as temp:
        stage = Path(temp) / "native-porter"
        stage.mkdir()
        shutil.copyfile(SPEC, stage / "BUILD.json")
        for feature in FEATURES:
            folder = stage / feature
            folder.mkdir()
            for name, rel in spec["features"][feature]["files"].items():
                shutil.copyfile(ROOT / rel, folder / name)
        build_out = Path(temp) / "out"
        env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
        subprocess.run([sys.executable, "-I", "-B", str(DRIVER), "--zig", str(zig), "--binutils", str(binutils),
                        "--source", str(stage), "--out", str(build_out),
                        *[x for f in FEATURES for x in ("--feature", f)]], check=True, env=env, timeout=600)
        for feature, (table_name, footer_name, target, label, words, magic, entries) in FEATURES.items():
            elf = (build_out / feature / "feature.elf").read_bytes()
            code = bytearray((build_out / feature / "feature-code.bin").read_bytes())
            sections, syms = symbols(elf)
            base = sections[".seg"][3]
            rel = {n: v - base for n, (v, kind) in syms.items() if base <= v < base + len(code) + 1}
            table, footer = rel[table_name], rel[footer_name]
            if footer != len(code) - 32 or footer % 8 or table % 4:
                fail(f"{feature}: 푸터가 RX 말미 -32 B가 아님 ({footer:#x}/{len(code):#x})")
            head = struct.unpack_from("<8sII8sii", code, footer)
            if head != (b"DPTRMP02", 2, target, label, table - footer, 0):
                fail(f"{feature}: 푸터 불일치 {head}")
            if any(code[table:table + 4 * words]):
                fail(f"{feature}: 표가 0이 아님")
            if bytes(code[table + 4 * words:table + 4 * words + 4]) != magic:
                fail(f"{feature}: 진입 표 표식 없음")
            for i, entry in enumerate(entries):
                got = struct.unpack_from("<i", code, table + 4 * words + 4 + 4 * i)[0]
                # 링커가 Thumb 함수 차이에 비트 0을 남길 수 있다. 소비자는 항상 | 1로 호출한다.
                if got & ~1 != (rel[entry] & ~1) - table or not rel[entry] & 1:
                    fail(f"{feature}: 진입 표 {entry} 불일치 {got:#x} {rel[entry]:#x} {table:#x}")
            stubs = {n: v for n, v in rel.items() if syms[n][1] == 2}
            folder = out / feature
            folder.mkdir(parents=True)
            (folder / "feature.bin").write_bytes(bytes(code))
            info = {"size": len(code), "sha256": hashlib.sha256(code).hexdigest(), "table": table,
                    "footer": footer, "stubs": dict(sorted(stubs.items(), key=lambda kv: kv[1]))}
            (folder / "symbols.json").write_text(json.dumps(info, indent=2) + "\n", encoding="utf-8")
            result[feature] = info
            print(f"{feature} {len(code)} B SHA256={info['sha256']} table={table} footer={footer}")
    return result


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument("--out", type=Path, required=True)
    args = cli.parse_args()
    if args.out.exists():
        fail("새 출력 폴더를 지정하세요")
    build(args.out.resolve())
