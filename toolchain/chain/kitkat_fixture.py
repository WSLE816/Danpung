"""순정 DT_NEEDED 폐포의 읽기 전용 픽스처 및 링크 전용 심볼 스텁."""

import argparse
import contextlib
import hashlib
import json
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[2]
SCHEMA = ROOT / "src/d-native/schema/kitkat19_symbols.json"
PINS = {
    "linker": "5f946508c3066bacafcf70afa51913812acfb4364eae41fed1c031e9dd3dbf26",
    "libc.so": "186f19148a56f15039898ccb0984f53d5257336b98dafaaaaab1b22093e7f668",
    "libdl.so": "3b4a48d467cefa97a860b8ca75fe8c82d74579a84e40c369b23dd6260474a961",
    "liblog.so": "25b0ff7c4c71a0f976e77a23597e157bbc0c164168002cefb4cb4477547a37fd",
}
CORE = "libCarPlayCore.so"
CORE_SHA256 = "3924bfb709e7c84a72b196a17b470edc3e5920de5e41cd699a8a289952af1585"
# 두 차종 추출 시점의 SHA256SUMS. libmdnssd.so의 바이트는 버전마다 다르다.
MANIFEST_PINS = {
    "v039": "abfe654c1b83765fd57c0505bd1799f8c1d667125106f9fc7bdc693f68622ca1",
    "v040": "e94cbc6b790f5e04303e3bbdd18061467efcb39452f0007980e0fbe94f668316",
}
FORBIDDEN = frozenset("realloc epoll_create1 accept4 dup3 getrandom stat64 mmap64 "
                      "__errno_location __aeabi_read_tp".split())


def digest(data):
    return hashlib.sha256(data).hexdigest()


def stock_name(name):
    return "system/" + ("bin/" if name == "linker" else "lib/") + name


def table(data, kind):
    """ARM32 파일의 섹션 및 연결 문자열표를 경계 검사 후 반환한다."""
    ident, etype, machine, _, _, _, shoff, _, _, _, _, entsz, count, _ = struct.unpack_from(
        "<16sHHIIIIIHHHHHH", data)
    if ident[:7] != b"\x7fELF\x01\x01\x01" or etype not in (2, 3) or machine != 40 or entsz != 40:
        raise ValueError("ARM ELF32 형식 불일치")
    sections = [struct.unpack_from("<10I", data, shoff + i * entsz) for i in range(count)]
    matching = [s for s in sections if s[1] == kind]
    if len(matching) != 1:
        raise ValueError("동적 ELF 섹션 개수 오류")
    section = matching[0]
    strings = sections[section[6]]
    if strings[1] != 3 or section[9] != {6: 8, 11: 16}[kind]:
        raise ValueError("동적 ELF 엔트리 형식 불일치")
    def content(s):
        start, size = s[4:6]
        if start + size > len(data):
            raise ValueError("ELF 섹션 범위 초과")
        return data[start:start + size]
    return content(section), content(strings)


def string_at(strings, index):
    end = strings.find(b"\0", index)
    if end < 0:
        raise ValueError("ELF 문자열 종단 누락")
    return strings[index:end].decode("ascii")


def dependencies(data):
    dynamics, strings = table(data, 6)
    for tag, value in struct.iter_unpack("<iI", dynamics):
        if tag == 0:
            return
        if tag == 1:
            name = string_at(strings, value)
            if not re.fullmatch(r"lib[A-Za-z0-9_+.\-]+\.so", name):
                raise ValueError(f"예상하지 않은 DT_NEEDED: {name!r}")
            yield name
    raise ValueError("DT_NULL 누락")


def inventory(data):
    records, strings = table(data, 11)
    result = {}
    for start, _, _, info, other, section in struct.iter_unpack("<IIIBBH", records):
        kind = info & 15
        if not section or info >> 4 not in (1, 2) or other & 3 not in (0, 3) or kind not in (1, 2):
            continue
        name = string_at(strings, start)
        if not re.fullmatch(r"[A-Za-z_.$][A-Za-z0-9_.$]*", name):
            raise ValueError(f"예상하지 않은 공개 심볼명: {name!r}")
        if name not in FORBIDDEN:
            typ = {1: "STT_OBJECT", 2: "STT_FUNC"}[kind]
            if name in result and result[name] != typ:
                raise ValueError(f"심볼 타입 충돌: {name}")
            result[name] = typ
    return dict(sorted(result.items()))


def collect(read):
    files = {}
    pending = [CORE]
    while pending:
        name = pending.pop()
        if name in files:
            continue
        data = read(stock_name(name))
        files[name] = data
        pending.extend(dependencies(data))
    if len(files) != 37:
        raise ValueError(f"libCarPlayCore.so DT_NEEDED 폐포 개수 불일치: {len(files)}")
    files["linker"] = read(stock_name("linker"))
    for name, wanted in {**PINS, CORE: CORE_SHA256}.items():
        if digest(files[name]) != wanted:
            raise ValueError(f"순정 원본 핀 불일치: {name}")
    return files


def render_manifest(files):
    return "".join(f"{digest(files[name])}  {stock_name(name)}\n"
                   for name in sorted(files, key=stock_name)).encode("ascii")


def schema_bytes(files):
    providers = {k: {"sha256": digest(files[k]), "symbols": inventory(files[k])} for k in PINS}
    return (json.dumps({"providers": providers}, indent=2, sort_keys=True) + "\n").encode("ascii")


@contextlib.contextmanager
def source_reader(path):
    if path.is_dir():
        if path.name != "system":
            raise ValueError("--source 경로로 추출본의 system/ 디렉터리를 지정하세요")
        yield lambda name: (path / name.removeprefix("system/")).read_bytes()
    else:
        with zipfile.ZipFile(path) as z:
            names = z.namelist()
            if len(names) != len(set(names)):
                raise ValueError("추출 ZIP에 중복 멤버가 있습니다")
            yield z.read


def verify_fixture(root, version=None):
    root = Path(root)
    if version is None:
        version = root.name.removeprefix("kitkat19-neev-")
    if version not in MANIFEST_PINS:
        raise ValueError("NEEV 픽스처 V039 또는 V040 식별자가 필요합니다")
    files = collect(lambda name: (root / name).read_bytes())
    manifest = render_manifest(files)
    if digest(manifest) != MANIFEST_PINS[version] or (root / "SHA256SUMS").read_bytes() != manifest:
        raise ValueError("런타임 픽스처 SHA256SUMS 불일치")
    if {p.relative_to(root).as_posix() for p in root.rglob("*") if p.is_file()} != (
        {"SHA256SUMS"} | {stock_name(k) for k in files}
    ):
        raise ValueError("픽스처 파일 집합 불일치")
    if schema_bytes(files) != SCHEMA.read_bytes():
        raise ValueError("키트캣 공개 심볼 스키마와 순정 추출본 불일치")
    return {name: digest(data) for name, data in files.items()}


def install(source, vault, version):
    root = vault / "runtime-fixtures" / ("kitkat19-neev-" + version)
    with source_reader(source) as read:
        files = collect(read)
    manifest = render_manifest(files)
    if digest(manifest) != MANIFEST_PINS[version]:
        raise ValueError("지정된 NEEV 버전의 전체 폐포 지문과 일치하지 않습니다")
    if schema_bytes(files) != SCHEMA.read_bytes():
        raise ValueError("설치 전 순정 공급자 SHA-256/심볼 대조 실패")
    if not root.exists():
        root.parent.mkdir(exist_ok=True, parents=True)
        with tempfile.TemporaryDirectory(dir=root.parent) as scratch:
            stage = Path(scratch) / "fixture"
            for name, data in files.items():
                target = stage / stock_name(name)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
                target.chmod(0o555 if name == "linker" else 0o444)
            (stage / "SHA256SUMS").write_bytes(manifest)
            verify_fixture(stage, version)
            try:
                stage.rename(root)
            except OSError:
                if not root.is_dir():
                    raise
    verify_fixture(root)
    if (root / "SHA256SUMS").read_bytes() != manifest:
        raise ValueError("기존 픽스처와 새 입력의 SHA-256 불일치")
    return root


def build_imports(schema, output, assembler, linker):
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    libs = json.loads(Path(schema).read_bytes())["providers"]
    if set(libs) != set(PINS):
        raise ValueError("키트캣 심볼 공급자 집합 오류")
    linker_args = [str(linker)]
    if Path(linker).stem == "rust-lld":
        linker_args += ["-flavor", "gnu"]
    with tempfile.TemporaryDirectory(dir=output) as scratch:
        for name in ("libc.so", "libdl.so", "liblog.so"):
            provider = libs[name]
            symbols = provider["symbols"]
            if provider["sha256"] != PINS[name] or not symbols or FORBIDDEN.intersection(symbols):
                raise ValueError(f"스텁 심볼 핀 또는 금지 심볼 오류: {name}")
            lines = [".syntax unified", ".arm"]
            for symbol, typ in sorted(symbols.items()):
                if not re.fullmatch(r"[A-Za-z_.$][A-Za-z0-9_.$]*", symbol):
                    raise ValueError("유효하지 않은 심볼명")
                section, typename = {"STT_FUNC": (".text", "function"),
                                     "STT_OBJECT": (".data", "object")}[typ]
                lines.extend([section, ".balign 4", f".global {symbol}",
                              f".type {symbol}, %{typename}", f"{symbol}:",
                              "udf #0" if typ == "STT_FUNC" else ".word 0",
                              f".size {symbol}, .-{symbol}"])
            lines.append('.section .note.GNU-stack,"",%progbits')
            src = Path(scratch) / "import.S"
            src.write_bytes(("\n".join(lines) + "\n").encode("ascii"))
            obj = src.with_suffix(".o")
            if "clang" in Path(assembler).stem:
                flags = ["--target=armv7-linux-androideabi", "-c", "-march=armv7-a"]
            else:
                flags = ["-EL", "-march=armv7-a", "--fatal-warnings"]
            subprocess.run([str(assembler), *flags, "-o", str(obj), str(src)], check=True)
            so = Path(scratch) / name
            subprocess.run([*linker_args, "-m", "armelf_linux_eabi", "-shared", "--hash-style=sysv",
                            "--build-id=none", "-soname", name, "-o", str(so), str(obj)], check=True)
            if inventory(so.read_bytes()) != symbols:
                raise ValueError(f"생성 스텁 심볼 타입/이름 불일치: {name}")
            so.replace(output / name)
    return output


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    sub = p.add_subparsers(dest="action", required=True)
    s = sub.add_parser("install")
    s.add_argument("--source", required=True, type=Path)
    s.add_argument("--vault", required=True, type=Path)
    s.add_argument("--version", choices=("v039", "v040"), required=True)
    v = sub.add_parser("verify")
    v.add_argument("root", type=Path)
    s = sub.add_parser("schema")
    s.add_argument("--source", required=True, type=Path)
    s.add_argument("--out", type=Path, required=True)
    args = p.parse_args()
    if args.action == "install":
        print(install(args.source, args.vault, args.version))
    elif args.action == "verify":
        print(f"{len(verify_fixture(args.root))}개 순정 파일 확인")
    else:
        with source_reader(args.source) as read:
            blob = schema_bytes(collect(read))
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_bytes(blob)
