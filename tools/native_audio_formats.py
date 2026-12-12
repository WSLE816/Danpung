"""Package the complete, source-assembled wireless format feature for CarPlay audio."""
import argparse
import json
from pathlib import Path
import sys

if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import package_format as fmt

DIRECTORY = Path(__file__).resolve().parents[1] / "src/kr-livepatch/audio-formats"
FEATURE = "carplay-audio-formats"
SONAME = "libCarPlayAudio.so"


def bundle():
    raw = (DIRECTORY / "recipe.json").read_bytes()
    recipe = json.loads(raw)
    source = (DIRECTORY / "formats.S").read_bytes()
    code = (DIRECTORY / "formats.bin").read_bytes()
    digest = fmt.sha256(code)
    if (recipe["feature"] != FEATURE or recipe["soname"] != SONAME
            or recipe["source_sha256"] != fmt.sha256(source) or recipe["object_sha256"] != digest
            or len(code) != recipe["size"]):
        raise ValueError("CarPlay 오디오 어셈블리 소스·산출물·명세 지문 불일치")
    obs = recipe["pcm_observer"]
    pcm_source = (DIRECTORY / "pcm_write.S").read_bytes()
    pcm = (DIRECTORY / "pcm_write.bin").read_bytes()
    if (recipe["schema"] != 2 or obs["source_sha256"] != fmt.sha256(pcm_source)
            or obs["object_sha256"] != fmt.sha256(pcm) or len(pcm) != obs["size"]):
        raise ValueError("안내음 PCM 조각과 명세 지문 불일치")
    fp = (fmt.sha256(raw) + "\n").encode("ascii")
    prefix = f"files/native-porter/{FEATURE}/"
    members = {prefix + "formats.S": source, prefix + "formats.bin": code,
               prefix + "pcm_write.S": pcm_source, prefix + "pcm_write.bin": pcm,
               prefix + "recipe.json": raw, prefix + "fragment.fp": fp}
    return members, f"asmfrag|{SONAME}|{FEATURE}|{fmt.sha256(fp)}\n".encode("ascii")


def main():
    from native_asm import assemble, assembler_path

    parser = argparse.ArgumentParser(description="CarPlay 오디오 formats.S 재조립 및 릴리스 지문 확인")
    parser.add_argument("--assembler", type=Path, help="ARM GNU assembler 경로")
    parser.add_argument("--output", type=Path, help="검증한 조각을 쓸 새 출력 파일")
    args = parser.parse_args()
    code = assemble(DIRECTORY / "formats.S", assembler_path(args.assembler))
    members, _ = bundle()
    if code != members[f"files/native-porter/{FEATURE}/formats.bin"]:
        parser.exit(1, "조립한 코드가 등록된 오디오 조각과 다릅니다.\n")
    if assemble(DIRECTORY / "pcm_write.S", assembler_path(args.assembler)) != members[f"files/native-porter/{FEATURE}/pcm_write.bin"]:
        parser.exit(1, "조립한 PCM 조각이 등록된 코드와 다릅니다.\n")
    if args.output is not None:
        with args.output.open("xb") as output:
            output.write(code)
    print(f"{FEATURE} {len(code)} B sha256={fmt.sha256(code)}")


if __name__ == "__main__":
    main()
