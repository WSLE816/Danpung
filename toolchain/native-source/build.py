#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""외부 USB source/native-porter/만으로 네이티브 포터 5종의 대응 소스를 다시 컴파일·조립한다.

이 파일과 BUILD.json은 저장소 밖에서도 동작하도록 표준 라이브러리만 쓴다. 각 기능 디렉터리를
작업 디렉터리로 삼아 BUILD.json의 플래그로 컴파일하고, 컴파일러 의존 파일(.d)을 함께 남긴다.

  python3 -I -B build.py --zig <zig 0.17.1> --binutils <arm-linux-gnueabi-as가 있는 bin> --out <새 폴더>

- zig 기능(iap2-session · carplay-core): 단위별 오브젝트를 만들고 BUILD.json의 check_base 주소로
  링크해 미해결 기호·재배치·쓰기 가능 섹션이 없는지 확인한다(차량 주소 결합은 순정 ELF가 필요하다).
- GNU as 기능(aa-receiver · carplay-audio-formats · carplay-utils-converter): 조립한 조각 바이트를
  <out>/<기능>/<output>에 쓴다. 내부 설치 패키지의 같은 이름 조각과 바이트 단위로 대조할 수 있다.
- 선택형 EV6 어댑터 변형(carplay-utils-converter/ev6aac.c가 실린 경우): BUILD.json adapter 명세로
  libev6aac.so를 링크한다(내부 패키지 files/native-porter/carplay-utils-converter/libev6aac.so와 대조).
"""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import struct
import subprocess
import sys

HERE = Path(__file__).resolve().parent


def fail(message):
    raise SystemExit("build.py: " + message)


def safe_name(name):
    path = PurePosixPath(name)
    if (not name or path.is_absolute() or ".." in path.parts or "\\" in name or ":" in name
            or str(path) != name):
        fail(f"기능 디렉터리 밖을 가리키는 경로 {name!r}")
    return name


def sections(image):
    if image[:7] != b"\x7fELF\x01\x01\x01":
        fail("32비트 리틀엔디언 ELF가 아님")
    shoff = struct.unpack_from("<I", image, 32)[0]
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", image, 46)
    rows = [struct.unpack_from("<10I", image, shoff + shentsize * i) for i in range(shnum)]
    names = rows[shstrndx]
    strings = image[names[4]:names[4] + names[5]]
    return {strings[r[0]:strings.index(b"\0", r[0])].decode(): r for r in rows}, rows


def check_linked(image, section_name):
    table, rows = sections(image)
    for name, row in table.items():
        if name.startswith(".rel"):
            fail(f"링크 결과에 재배치 섹션 {name}")
        if row[2] & 0x3 == 0x3:
            fail(f"링크 결과에 쓰기 가능한 적재 섹션 {name}")
    symtab = table[".symtab"]
    strtab = rows[symtab[6]]
    names = image[strtab[4]:strtab[4] + strtab[5]]
    for pos in range(symtab[4], symtab[4] + symtab[5], 16):
        name_off, _, _, _, _, shndx = struct.unpack_from("<IIIBBH", image, pos)
        if name_off:
            name = names[name_off:names.index(b"\0", name_off)].decode()
            if shndx == 0:
                fail(f"미해결 기호 {name}")
            if "Thunk" in name:
                fail(f"비-PIC 썽크 기호 {name}")
    row = table[section_name]
    return image[row[4]:row[4] + row[5]]


def run(command, cwd, env, log):
    result = subprocess.run([str(c) for c in command], cwd=cwd, env=env, capture_output=True, timeout=300)
    log.append({"argv": [str(c) for c in command], "returncode": result.returncode})
    if result.returncode:
        fail(f"{Path(str(command[0])).name} 실패 ({cwd.name}): "
             + (result.stderr or result.stdout).decode(errors="replace").strip()[-2000:])


def build_zig(feature, spec, src, out, zig, env, log):
    cfg = spec["zig_cc"]
    includes = []
    for name in cfg["include"]:
        includes += ["-I", "." if name == "." else safe_name(name)]
    objects = []
    for unit in cfg["units"]:
        source = safe_name(unit["source"])
        stem = Path(source).stem
        defines = [f'-D{k}="{safe_name(v)}"' for k, v in unit.get("defines", {}).items()]
        obj = out / f"{stem}.o"
        # zig cc -MD changes the object bytes: the dependency list comes from a separate -M pass, and the object
        # is compiled with exactly the chain's flags (toolchain/chain/native_stages.py passes no -MD).
        # Preprocessing-only (-M) leaves zig's internal -Xclangas target-feature flags unused, which -Werror rejects.
        run([zig, "cc", *cfg["flags"], "-Wno-unused-command-line-argument", *includes, *defines,
             "-M", "-MF", out / f"{stem}.d", source], src, env, log)
        run([zig, "cc", *cfg["flags"], *includes, *defines, "-c", source, "-o", obj], src, env, log)
        objects.append(obj)
    link = cfg["link"]
    script = out / "link.ld"
    script.write_text(link["script"].replace("@BASE@", link["check_base"]), encoding="ascii")
    elf = out / "feature.elf"
    run([zig, "ld.lld", *link["flags"], "-T", script, "-o", elf, *objects], src, env, log)
    code = check_linked(elf.read_bytes(), link["section"])
    (out / "feature-code.bin").write_bytes(code)
    return {"feature-code.bin": code}


def build_gnu(feature, spec, src, out, binutils, env, log):
    produced = {}
    for index, unit in enumerate(spec["units"]):
        source = safe_name(unit["source"])
        stem = f"{index}-{Path(source).stem}"
        obj = out / f"{stem}.o"
        defsym = [x for d in unit.get("defsym", []) for x in ("--defsym", d)]
        run([binutils / "arm-linux-gnueabi-as", *unit["asflags"], *defsym, "--MD", out / f"{stem}.d",
             "-o", obj, source], src, env, log)
        image = obj
        if "ldflags" in unit:
            image = out / f"{stem}.elf"
            run([binutils / "arm-linux-gnueabi-ld", *unit["ldflags"], "-o", image, obj], src, env, log)
        parts = []
        for section in unit["extract"]:
            part = out / f"{stem}{section}.bin"
            run([binutils / "arm-linux-gnueabi-objcopy", "-O", "binary", "-j", section, image, part], src, env, log)
            parts.append(part.read_bytes())
        if unit.get("framing") == "u16le-length":
            data = b"".join(len(p).to_bytes(2, "little") + p for p in parts if 0 < len(p) <= 0xFFFF)
            if len(data) != sum(2 + len(p) for p in parts):
                fail(f"{feature}: 빈 조각 또는 길이 초과")
        elif "framing" in unit:
            fail(f"{feature}: 알 수 없는 framing {unit['framing']!r}")
        else:
            data = b"".join(parts)
        if not data or ("size" in unit and len(data) != unit["size"]):
            fail(f"{feature}: {unit['output']} 크기 불일치 {len(data)}")
        output = safe_name(unit["output"])
        (out / output).write_bytes(data)
        produced[output] = data
    return produced


def build_adapter(feature, spec, src, out, zig, env, log):
    """선택형 EV6 어댑터: ev6aac.c가 실린 경우에만 import 스텁 라이브러리와 함께 libev6aac.so를 링크한다."""
    cfg = spec["adapter"]
    source = safe_name(cfg["source"])
    work = out / "adapter"
    work.mkdir()
    shutil.copyfile(src / source, work / source)
    cc = [zig, "cc", *cfg["cflags"]]
    ld = [zig, "ld.lld", *cfg["ldflags"]]
    for library, names in cfg["imports"].items():
        (work / "imports.c").write_text("".join(f"void {name}(void) {{}}\n" for name in names), encoding="ascii")
        run([*cc, "-c", "imports.c", "-o", "imports.o"], work, env, log)
        run([*ld, "-soname", library + ".so", "-o", library + ".so", "imports.o"], work, env, log)
    # zig cc -MD changes the object bytes, so the dependency list comes from a separate -M pass.
    run([*cc, "-Wno-unused-command-line-argument", "-M", "-MF", out / "adapter.d", source], work, env, log)
    run([*cc, "-c", source, "-o", "codec.o"], work, env, log)
    output = safe_name(cfg["output"])
    run([*ld, *cfg["link"], "-soname", output, "-o", output, "codec.o",
         *(library + ".so" for library in cfg["imports"])], work, env, log)
    data = (work / output).read_bytes()
    (out / output).write_bytes(data)
    return {output: data}


def main(argv=None):
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument("--zig", type=Path, required=True)
    cli.add_argument("--binutils", type=Path, required=True, help="arm-linux-gnueabi-{as,ld,objcopy}가 있는 폴더")
    cli.add_argument("--out", type=Path, required=True, help="새 출력 폴더")
    cli.add_argument("--source", type=Path, default=HERE, help="BUILD.json이 있는 source/native-porter 폴더")
    cli.add_argument("--feature", action="append", help="일부 기능만 (기본: 전체)")
    args = cli.parse_args(argv)
    source = args.source.resolve()
    spec = json.loads((source / "BUILD.json").read_bytes())
    if spec.get("schema") != 1:
        fail("BUILD.json schema 1이 필요함")
    out_root = args.out.resolve()
    if out_root.exists():
        fail("새 출력 폴더를 지정하세요")
    features = args.feature or list(spec["features"])
    env = dict(os.environ)
    libs = args.binutils.resolve().parent / "lib/x86_64-linux-gnu"
    if libs.is_dir():
        env["LD_LIBRARY_PATH"] = os.pathsep.join(filter(None, (str(libs), env.get("LD_LIBRARY_PATH"))))
    report = {}
    for feature in features:
        cfg = spec["features"][feature]
        src = source / safe_name(feature)
        missing = [n for n in cfg["files"] if not (src / safe_name(n)).is_file()]
        if missing:
            fail(f"{feature}: 대응 소스 누락 {missing}")
        out = out_root / feature
        out.mkdir(parents=True)
        log = []
        cache = out / "zig-cache"
        feature_env = dict(env, ZIG_GLOBAL_CACHE_DIR=str(cache), ZIG_LOCAL_CACHE_DIR=str(cache))
        if "zig_cc" in cfg:
            produced = build_zig(feature, cfg, src, out, args.zig.resolve(), feature_env, log)
        else:
            produced = build_gnu(feature, cfg, src, out, args.binutils.resolve(), feature_env, log)
        adapter = cfg.get("adapter_files", {})
        if adapter and all((src / safe_name(n)).is_file() for n in adapter):
            produced.update(build_adapter(feature, cfg, src, out, args.zig.resolve(), feature_env, log))
        shutil.rmtree(cache, ignore_errors=True)
        report[feature] = {"outputs": {k: hashlib.sha256(v).hexdigest() for k, v in produced.items()},
                           "depfiles": sorted(p.name for p in out.glob("*.d")), "commands": log}
    (out_root / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    for feature, row in report.items():
        for name, digest in row["outputs"].items():
            print(f"{feature}/{name} {digest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
