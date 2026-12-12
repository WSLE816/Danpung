"""개발자가 지정한 기준 ELF의 코드 구간과 .S로 위치 독립적인 지문 명세를 만든다."""
import argparse
import json
from pathlib import Path
import re
import sys

if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import native_asm
from vehicle_port import dump


def create(reference, source, window_start, window_size, slot_offset, alignment, assembler=None):
    source = source.resolve()
    if source.suffix != ".S":
        raise ValueError("조각 소스는 .S 파일이어야 합니다.")
    image = reference.read_bytes()
    elf = native_asm.Elf(image, 3)
    soname, _ = elf.soname_and_relocations()
    if not re.fullmatch(rb"lib[A-Za-z0-9_+.\-]+\.so", soname):
        raise ValueError("시스템 공유 라이브러리의 SONAME이 필요합니다.")
    fragment = native_asm.assemble(source, native_asm.assembler_path(assembler))
    window_in_text = window_start - elf.text.offset
    before = bytes(native_asm.bounded(elf.code, window_in_text, window_size))
    if not (0 < len(fragment) <= window_size - slot_offset and 0 <= slot_offset < window_size):
        raise ValueError(".S 조각이 지정한 지문 구간을 벗어납니다.")
    after = before[:slot_offset] + fragment + before[slot_offset + len(fragment):]
    slot = {"section": ".text", "anchor_sha256": native_asm.digest(before),
            "patched_anchor_sha256": native_asm.digest(after), "anchor_size": window_size,
            "offset": slot_offset, "size": len(fragment), "alignment": alignment,
            "asm": source.name, "output_sha256": native_asm.digest(fragment)}
    recipe = {"schema": 1, "soname": soname.decode("ascii"), "slots": [slot]}
    result = native_asm.apply_compiled(image, recipe, [fragment])
    start = window_start + slot_offset
    if result != image[:start] + fragment + image[start + len(fragment):]:
        raise ValueError("기준 파일에서 선택한 위치와 포터가 복원한 위치가 다릅니다.")
    return recipe


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reference", type=Path, required=True, help="읽기 전용 기준 .so")
    parser.add_argument("--source", type=Path, required=True, help="검토한 .S 조각")
    number = lambda value: int(value, 0)
    parser.add_argument("--window-start", type=number, required=True, help="기준 ELF 안의 지문 창 시작 파일 오프셋")
    parser.add_argument("--window-size", type=number, required=True, help="창의 바이트 수")
    parser.add_argument("--slot-offset", type=number, required=True, help="창 시작부터 조각까지의 바이트 수")
    parser.add_argument("--alignment", type=int, choices=(2, 4), required=True)
    parser.add_argument("--assembler", type=Path)
    parser.add_argument("--output", type=Path, help=".S 옆에 생성할 새 명세 (기본 recipe.json)")
    args = parser.parse_args()
    output = args.output or args.source.with_name("recipe.json")
    if output.resolve().parent != args.source.resolve().parent:
        parser.error("명세는 .S와 같은 디렉터리에 생성해야 합니다.")
    recipe = create(args.reference, args.source, args.window_start, args.window_size,
                    args.slot_offset, args.alignment, args.assembler)
    raw = dump(recipe)
    with output.open("xb") as stream:
        stream.write(raw)
    print(json.dumps({"recipe_sha256": native_asm.digest(raw),
                      "sources": {args.source.name: native_asm.digest(args.source.read_bytes())}}, indent=2))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as exc:
        sys.exit(f"지문 생성 중단 — {exc}")
