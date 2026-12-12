"""검토된 ARMv7 어셈블리 레시피를 순정 ELF의 동일 길이 기능 슬롯에 적용한다."""
from dataclasses import dataclass
from functools import lru_cache
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import struct
import subprocess
import tempfile


def require(test, message):
    if not test:
        raise ValueError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def bounded(data, offset, size):
    require(0 <= offset <= len(data) and 0 <= size <= len(data) - offset, "ELF 파일 범위 오류")
    return memoryview(data)[offset:offset + size]


def cstring(table, offset):
    require(0 <= offset < len(table), "ELF 문자열 오프셋 오류")
    end = table.find(b"\0", offset)
    require(end >= 0, "ELF 문자열 종단 누락")
    return table[offset:end]


@dataclass(frozen=True)
class Section:
    name: int
    kind: int
    flags: int
    address: int
    offset: int
    size: int
    link: int
    info: int
    align: int
    entsize: int


class Elf:
    def __init__(self, data, kind):
        self.data = data
        header = struct.unpack("<16sHHIIIIIHHHHHH", bounded(data, 0, 52))
        ident, file_kind, machine, version, _, phoff, shoff, flags, ehsize, phsize, phnum, shsize, shnum, shstr = header
        require(ident[:7] == b"\x7fELF\x01\x01\x01" and (file_kind, machine, version) == (kind, 40, 1)
                and flags >> 24 == 5 and not flags & 0x400 and ehsize == 52, "ARM ELF32 EABI5 형식 불일치")
        require(shnum > 0 and shsize == 40 and 0 < shstr < shnum, "ELF 섹션 표 오류")
        self.sections = [Section(*row) for row in struct.iter_unpack("<10I", bounded(data, shoff, shnum * shsize))]
        strings = self.sections[shstr]
        require(strings.kind == 3, "ELF 섹션 이름표 오류")
        names = bytes(bounded(data, strings.offset, strings.size))
        texts = [s for s in self.sections if cstring(names, s.name) == b".text"]
        require(len(texts) == 1, ".text 섹션이 유일하지 않습니다.")
        self.text = texts[0]
        require(self.text.kind == 1 and self.text.flags & 7 == 6 and self.text.size > 0, ".text 속성 오류")
        self.code = bounded(data, self.text.offset, self.text.size)
        self.headers = []
        if kind == 3:
            require(phnum and phsize == 32, "ELF 프로그램 헤더 오류")
            self.headers = list(struct.iter_unpack("<8I", bounded(data, phoff, phnum * phsize)))
            for ptype, off, va, _, size, memsz, _, _ in self.headers:
                bounded(data, off, size)
                if ptype == 1:
                    require(size <= memsz and va + memsz <= 2**32, "ELF 적재 세그먼트 범위 오류")
            offset, perm = self.mapping(self.text.address, self.text.size)
            require(offset == self.text.offset and perm & 7 == 5, ".text가 읽기·실행 PT_LOAD와 일치하지 않습니다.")
            # A second mapping of the same file bytes would also change unrelated data at another VA.
            text_end = offset + self.text.size
            mappings = [p for p in self.headers if p[0] == 1 and p[1] < text_end and offset < p[1]+p[4]]
            require(len(mappings) == 1, ".text 파일 바이트가 여러 PT_LOAD에서 사용됩니다.")
            metadata = [(0, ehsize), (phoff, phnum*phsize), (shoff, shnum*shsize)]
            metadata.extend((s.offset, s.size) for s in self.sections
                            if s != self.text and s.kind != 8 and s.size)
            require(all(start >= text_end or start+length <= offset for start,length in metadata),
                    ".text가 다른 ELF 레코드와 겹칩니다.")

    def mapping(self, address, size):
        require(size > 0 and address + size <= 2**32, "ELF 가상주소 범위 오류")
        matches = []
        for ptype, offset, start, _, length, memsz, perm, _ in self.headers:
            if ptype == 1 and start < address + size and address < start + memsz:
                require(start <= address and address + size <= start + length, "ELF 적재 구간의 일부만 매핑됩니다.")
                matches.append((offset + address - start, perm))
        require(len(matches) == 1, "ELF 적재 구간을 유일하게 매핑할 수 없습니다.")
        return matches[0]

    def dynamic(self):
        tables = [p for p in self.headers if p[0] == 2]
        require(len(tables) == 1, "PT_DYNAMIC이 유일하지 않습니다.")
        _, offset, va, _, size, _, _, _ = tables[0]
        mapped, permissions = self.mapping(va, size)
        require(size % 8 == 0 and mapped == offset and permissions & 4, "PT_DYNAMIC 매핑 오류")
        tags = {}
        for tag, value in struct.iter_unpack("<II", bounded(self.data, offset, size)):
            if tag == 0:
                return tags
            # These fields are single-valued. DT_NEEDED, for instance, may repeat.
            if tag in (2, 5, 7, 8, 9, 10, 14, 17, 18, 19, 20, 23):
                require(tag not in tags, "중복 동적 테이블 필드")
                tags[tag] = value
            require(tag not in (35, 36, 37, 0x6000000f, 0x60000010, 0x60000011, 0x60000012,
                                0x6fffe000, 0x6fffe001, 0x6fffe003), "지원하지 않는 압축 재배치")
        raise ValueError("동적 테이블 종단 누락")

    def soname_and_relocations(self):
        d = self.dynamic()
        require(all(k in d for k in (5, 10, 14)), "동적 SONAME/문자열 표 누락")
        offset, permissions = self.mapping(d[5], d[10])
        require(permissions & 4, "동적 문자열 표 읽기 권한 오류")
        name = cstring(bytes(bounded(self.data, offset, d[10])), d[14])
        relocations = set()
        def read_table(address, size, with_addend):
            stride = 12 if with_addend else 8
            require(size % stride == 0, "재배치 표 크기 오류")
            if size:
                pos, permissions = self.mapping(address, size)
                require(permissions & 4, "동적 재배치 표 읽기 권한 오류")
                table = bounded(self.data, pos, size)
                for entry in struct.iter_unpack("<III" if with_addend else "<II", table):
                    location, r_type = entry[0], entry[1] & 255
                    if r_type:
                        relocations.add((location, r_type))
        for pointer, length, entry, addend in ((17, 18, 19, False), (7, 8, 9, True)):
            if pointer in d or length in d:
                require(pointer in d and length in d and d.get(entry) == (12 if addend else 8), "재배치 명세 오류")
                read_table(d[pointer], d[length], addend)
        if 23 in d or 2 in d or 20 in d:
            require(23 in d and 2 in d and d.get(20) in (7,17), "PLT 재배치 명세 오류")
            read_table(d[23], d[2], d[20] == 7)
        return name, relocations


def assembler_path(explicit=None):
    if explicit is not None:
        result = Path(explicit).resolve()
        require(result.is_file(), "지정한 ARM 어셈블러가 없습니다.")
        return result
    cached = Path.home() / ".cache/danpung/arm-binutils-root/usr/bin/arm-linux-gnueabi-as"
    found = shutil.which("arm-linux-gnueabi-as")
    require(cached.is_file() or found, "arm-linux-gnueabi-as가 필요합니다.")
    return cached if cached.is_file() else Path(found).resolve()


def assemble(source, assembler):
    env = os.environ.copy()
    libs = assembler.parent.parent / "lib/x86_64-linux-gnu"
    if libs.is_dir():
        env["LD_LIBRARY_PATH"] = str(libs) + os.pathsep + env.get("LD_LIBRARY_PATH", "")
    with tempfile.TemporaryDirectory() as directory:
        obj = Path(directory) / "fragment.o"
        command = [str(assembler), "-EL", "-march=armv7-a", "--fatal-warnings", "-o", str(obj), str(source)]
        result = subprocess.run(command, cwd=directory, env=env, capture_output=True, timeout=60)
        require(result.returncode == 0, "ARM 조각 조립 실패: " + result.stderr.decode(errors="replace").strip())
        elf = Elf(obj.read_bytes(), 1)
        for section in elf.sections:
            require(not (section.size and section.kind in (4, 9)), "재배치가 필요한 조각")
            require(section == elf.text or not (section.size and section.flags & 2), "조각에 다른 적재 섹션이 있습니다.")
        return bytes(elf.code)


def check_hash(value):
    require(isinstance(value, str) and re.fullmatch(r"[a-f0-9]{64}", value), "SHA-256 형식 오류")
    return value


@lru_cache(maxsize=1)
def host_matcher():
    cached = Path.home() / ".cache/danpung/rust-1.98.1/bin/rustc"
    compiler = os.environ.get("DANPUNG_RUSTC") or (str(cached) if cached.is_file() else shutil.which("rustc"))
    require(compiler, "호스트 네이티브 포터 빌드에 rustc가 필요합니다.")
    temp = tempfile.TemporaryDirectory(prefix="danpung-asm-")
    exe = Path(temp.name) / ("danpung-asm.exe" if os.name == "nt" else "danpung-asm")
    source = Path(__file__).with_name("native_asm_host.rs")
    link_flags = []
    env = os.environ.copy()
    if platform.system() == "Linux" and not shutil.which("cc"):
        zig = shutil.which("zig") or next((p for p in (Path.home()/".cache/danpung/zig").glob("*/zig")
                                           if p.is_file()), None)
        require(zig is not None, "Rust 호스트 검증기 링크에 C 컴파일러 또는 Zig가 필요합니다.")
        env["DANPUNG_HOST_ZIG"] = str(zig)
        env["DANPUNG_HOST_TARGET"] = platform.machine() + "-linux-gnu.2.31"
        linker = Path(temp.name) / "cc"
        linker.write_text('#!/bin/sh\nexec "$DANPUNG_HOST_ZIG" cc -target "$DANPUNG_HOST_TARGET" "$@"\n',
                          encoding="ascii")
        linker.chmod(0o755)
        link_flags = ["-C", "linker="+str(linker)]
    try:
        result = subprocess.run([compiler, "--edition=2021", "--cfg", "asm_host_cli", *link_flags, "-O", source, "-o", exe], env=env,
                                capture_output=True, timeout=90)
        require(result.returncode == 0, "Rust 네이티브 포터 빌드 실패: " + result.stderr.decode(errors="replace"))
    except BaseException:
        temp.cleanup()
        raise
    return temp, exe


def run_matcher(mode, image, rule):
    _, exe = host_matcher()
    result = subprocess.run([exe, mode], input=struct.pack("<I", len(rule)) + rule + image,
                            capture_output=True, timeout=90)
    if result.returncode:
        reason = result.stderr.decode(errors="replace").strip()
        reasons = {"ambiguous assembly window": "슬롯 후보가 여러 곳입니다.",
                   "missing assembly window": "승인된 슬롯 창을 찾지 못했습니다.",
                   "assembled window digest mismatch": "적용 후 창 지문 불일치",
                   "partially installed assembly": "순정 슬롯과 적용된 슬롯이 혼재합니다.",
                   "overlapping assembly windows": "슬롯 검증 창이 겹칩니다."}
        raise ValueError("Rust 네이티브 슬롯 검사 실패: " + reasons.get(reason, reason))
    return result.stdout


def fragment_rule(spec, fragment):
    require(isinstance(spec, dict) and spec.get("section") == ".text", "슬롯은 .text 안에 있어야 합니다.")
    fields = ("anchor_size", "offset", "size", "alignment")
    require(all(type(spec.get(k)) is int for k in fields), "슬롯 크기·정렬 형식 오류")
    window, offset, size, align = (spec[k] for k in fields)
    require(align in (2,4) and 0 <= offset < window and 0 < size <= window-offset
            and size % 2 == 0, "슬롯 크기·정렬 범위 오류")
    before = check_hash(spec.get("anchor_sha256"))
    after = check_hash(spec.get("patched_anchor_sha256"))
    require(before != after, "순정/적용 창의 지문이 동일합니다.")
    require(len(fragment) == size and digest(fragment) == check_hash(spec.get("output_sha256")), "조립 결과 지문·크기 불일치")
    return f"{align}:{window}:{offset}:{before}:{after}:{fragment.hex()}".encode("ascii")


def compile_fragment(spec, directory, assembler):
    raw_name = spec.get("asm")
    require(isinstance(raw_name, str) and raw_name.endswith(".S"), "검토된 .S 파일이 필요합니다.")
    source = (directory / raw_name).resolve()
    require(not Path(raw_name).is_absolute() and source.is_relative_to(directory) and source.is_file(),
            ".S 파일 경로 오류")
    fragment = assemble(source, assembler)
    fragment_rule(spec, fragment)
    return fragment


def locate_compiled(elf, spec, fragment):
    rule = fragment_rule(spec, fragment)
    window, offset = spec["anchor_size"], spec["offset"]
    match = re.fullmatch(rb"(\d+) ([01])\n", run_matcher("locate", elf.data, rule))
    require(match is not None, "Rust 포터 위치 확인 응답 오류")
    pos = int(match[1]) - elf.text.offset
    require(0 <= pos <= len(elf.code) - window, "Rust 포터가 반환한 위치가 .text 범위 밖입니다.")
    return pos, window, offset, fragment, match[2] == b"1", rule


def locate_slot(elf, spec, directory, assembler):
    return locate_compiled(elf, spec, compile_fragment(spec, directory, assembler))[:5]


def apply_recipe(stock: bytes, recipe_path: Path, *, assembler=None) -> bytes:
    """차종별 소스와 출력 지문은 호출자가 관리한다. 모든 슬롯이 검증된 뒤에만 바이트를 반환한다."""
    recipe_path = Path(recipe_path).resolve()
    spec = json.loads(recipe_path.read_text(encoding="utf-8"))
    require(isinstance(spec, dict) and spec.get("schema") == 1 and isinstance(spec.get("slots"), list)
            and spec["slots"], "네이티브 조각 레시피 형식 오류")
    assembler = assembler_path(assembler)
    fragments = [compile_fragment(slot, recipe_path.parent, assembler) for slot in spec["slots"]]
    return apply_compiled(stock, spec, fragments)


def apply_compiled(stock, spec, fragments):
    soname = spec.get("soname")
    require(isinstance(soname, str) and re.fullmatch(r"[A-Za-z0-9_.+-]+\.so", soname), "레시피 SONAME 오류")
    elf = Elf(stock, 3)
    actual, relocations = elf.soname_and_relocations()
    require(actual == soname.encode("ascii"), "대상 SONAME 불일치")
    require(len(fragments) == len(spec["slots"]) and fragments, "슬롯·조각 개수 불일치")
    plans = sorted((locate_compiled(elf, slot, blob) for slot, blob in zip(spec["slots"], fragments)), key=lambda x: x[0])
    require(all(row[4] == plans[0][4] for row in plans), "순정 슬롯과 적용된 슬롯이 혼재합니다.")
    last_end = 0
    for pos, window, offset, fragment, _, _rule in plans:
        require(pos >= last_end, "슬롯 검증 창이 겹칩니다.")
        last_end = pos + window
        start = elf.text.address + pos + offset
        end = start + len(fragment)
        for location, r_type in relocations:
            # COPY has variable width; other KitKat dynamic ARM relocations write at most two words.
            require(r_type != 20, "가변 크기 COPY 재배치를 사용하는 대상은 지원하지 않습니다.")
            require(location >= end or location + (8 if r_type == 13 else 4) <= start, "슬롯과 동적 재배치가 겹칩니다.")
    result = run_matcher("apply", stock, b",".join(row[5] for row in plans))
    require(len(result) == len(stock), "Rust 네이티브 포터 출력 크기 불일치")
    return result
