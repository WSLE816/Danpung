"""순정 바이너리 없이 ARM 기능 모듈을 컴파일하고 링크 결과의 ELF 구성을 점검한다."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import struct
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[2]
COMMON_FLAGS = [
    "-mcpu=cortex_a8", "-mthumb", "-Os", "-fPIC",
    "-ffreestanding", "-fno-builtin", "-fno-stack-protector", "-fno-unwind-tables",
    "-fno-asynchronous-unwind-tables", "-fvisibility=hidden", "-fno-common", "-Wall", "-Wextra", "-Werror",
]
MODULES = {
    "climate": ("kr-cpclimate", "thumb-freestanding-eabi", ("seg.S",), "cpc_stub_info"),
    "theme": ("kr-cptheme", "thumb-freestanding-eabi", ("seg.S", "item_span.rs"), "theme_original_group"),
}


def run(command, cache):
    env = dict(os.environ, ZIG_GLOBAL_CACHE_DIR=str(cache), ZIG_LOCAL_CACHE_DIR=str(cache))
    subprocess.run([str(arg) for arg in command], cwd=ROOT, env=env, check=True)


def linked_text(path):
    image = path.read_bytes()
    if image[:7] != b"\x7fELF\x01\x01\x01" or struct.unpack_from("<HH", image, 16) != (2, 40):
        raise ValueError("32비트 리틀엔디언 ARM 실행형 ELF가 필요합니다")
    header = struct.unpack_from("<16sHHIIIIIHHHHHH", image)
    offset, size, count, names_index = header[6], header[11], header[12], header[13]
    rows = [struct.unpack_from("<10I", image, offset + size * i) for i in range(count)]
    names = rows[names_index]
    strings = image[names[4]:names[4] + names[5]]
    sections = {strings[r[0]:strings.index(b"\0", r[0])].decode(): r for r in rows}
    for name, row in sections.items():
        if row[5] and (row[1] in (4, 6, 9) or name.startswith((".bss", ".data", ".got"))):
            raise ValueError(f"독립 모듈에 허용되지 않는 ELF 섹션  {name}")
    text = sections[".feature"]
    if text[3] != 0x10000 or text[5] == 0 or text[2] & 7 != 6:
        raise ValueError("링크 기준 주소 또는 코드 섹션 권한이 일치하지 않습니다")
    symbols, string_index = sections[".symtab"], sections[".symtab"][6]
    names = rows[string_index]
    strings = image[names[4]:names[4] + names[5]]
    for pos in range(symbols[4], symbols[4] + symbols[5], symbols[9]):
        name, _, _, _, _, section = struct.unpack_from("<IIIBBH", image, pos)
        if name:
            identifier = strings[name:strings.index(b"\0", name)].decode()
            if section == 0:
                raise ValueError(f"해결되지 않은 기호  {identifier}")
            if "ABSLongThunk" in identifier or "Thunk" in identifier:
                raise ValueError(f"비-PIC 절대 주소 썽크 기호 금지  {identifier}")
    return image[text[4]:text[4] + text[5]]


def build_module(zig, name, directory):
    folder, target, sources, entry = MODULES[name]
    feature = {"climate": "carplay-core", "theme": "iap2-session"}[name]
    spec_path = ROOT / "toolchain/native-source/BUILD.json"
    build = json.loads(spec_path.read_bytes())
    spec = build["features"][feature]
    native = directory.parent / (name + "-source")
    native.mkdir()
    for basename, rel in spec["files"].items():
        shutil.copyfile(ROOT / rel, native / basename)
    cache = directory.parent / "zig-cache"
    objects = []
    for source_name in sources:
        source = native / source_name
        obj = directory / f"{name}-{source.stem}.o"
        if source.suffix == ".rs":
            command = runpy.run_path(str(spec_path.with_name("build.py")))["rust_object"]
            run(command(build["toolchain"], source, obj), cache)
        else:
            run([zig, "cc", "-target", target, *COMMON_FLAGS, "-I", native, "-c", source, "-o", obj], cache)
        objects.append(obj)
    script = directory / (name + ".ld")
    script.write_text(f"ENTRY({entry})\nSECTIONS {{\n"
                      "  . = 0x10000;\n"
                      "  .feature : { *(.text.entry) *(.text .text.*) *(.rodata .rodata.*) KEEP(*(.dp.footer)) }\n"
                      "  /DISCARD/ : { *(.ARM.exidx*) *(.ARM.attributes) *(.comment) *(.note*) }\n}\n",
                      encoding="ascii")
    elf = directory / (name + ".elf")
    run([zig, "ld.lld", *spec["zig_cc"]["link"]["flags"], "-T", script, "-o", elf, *objects], cache)
    section = linked_text(elf)
    contract = json.loads((ROOT / "toolchain/native-recipes" / feature / "recipe.json").read_bytes())
    if section[-32:-24] != b"DPTRMP02" or hashlib.sha256(section).hexdigest() != contract["payload_sha256"]:
        raise ValueError(f"{feature}: 독립 모듈과 출고 레시피 불일치")
    return {"파일": elf.name, "코드_바이트": len(section), "코드_SHA256": hashlib.sha256(section).hexdigest()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zig", default="zig", help="Zig 실행 파일의 경로")
    parser.add_argument("--out", type=Path, required=True, help="빌드 결과를 저장할 새 디렉터리")
    parser.add_argument("--reference", type=Path, help="같은 컴파일러로 만든 기준 결과 JSON")
    args = parser.parse_args()
    executable = shutil.which(args.zig)
    if not executable:
        parser.error("Zig를 PATH에 추가하거나 --zig로 지정하세요.")
    zig = str(Path(executable).resolve())
    output = args.out.resolve()
    if output.exists():
        parser.error("출력 경로가 이미 존재합니다. 새 경로를 지정하세요.")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temp:
        stage = Path(temp) / "modules"
        stage.mkdir()
        result = {"Zig": subprocess.check_output([zig, "version"], text=True).strip(),
                  "링크_기준_주소": "0x10000",
                  "모듈": {name: build_module(zig, name, stage) for name in MODULES}}
        if args.reference and json.loads(args.reference.read_text(encoding="utf-8")) != result:
            raise SystemExit("기준과 다릅니다. 도구 버전과 코드 차이를 확인하세요.")
        (stage / "reference.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        os.rename(stage, output)
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
