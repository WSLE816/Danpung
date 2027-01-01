#!/usr/bin/env python3
r"""Dalvik API 19 (Android 4.4.2) DEX035 static resolver & AccessCheck verifier.

Verifies type, field and method references in unoptimized DEX035 files against the
app, BOOTCLASSPATH and declared shared libraries, mirroring Android 4.4.2 `dalvik/vm/oo/AccessCheck.cpp`
(`dvmCheckClassAccess`, `dvmCheckFieldAccess`, `dvmCheckMethodAccess`) and
`DexVerify.cpp` static/instance & `invoke-{virtual,super,direct,static,interface}` rules.

단풍·신규·수정 범위의 명령·catch 타입 참조와 상위 클래스·구현 인터페이스는 `dvmOptResolveClass`/
`dvmLinkClass`처럼 클래스 가시성, new-instance 대상(인터페이스·추상 금지), 상위 클래스(인터페이스·final
금지), 구현 인터페이스(ACC_INTERFACE 필수)를 검사한다. 필드 타입·메서드 원형은 Dalvik이 접근 검사하지
않으므로(`lookupClassByDescriptor`는 dvmFindClassNoInit만 호출) 접근 불가 타입을 `advisory_type_access`에만
기록하고 통과 여부에 반영하지 않는다. try 시작과 핸들러 주소는 모든 메서드에서 명령 경계여야 한다
(`scanTryCatchBlocks`: try 시작은 페이로드 표 시작도 허용, 핸들러는 코드 흐름 검증의 data table 거부까지 반영).

JNI 전단사 검사 범위는 `Lkr/danpung/dnative/*`, 모든 단풍 클래스(포터 개명 `$nms<N>` 사본 포함),
명세에 적힌 클래스, 그리고 순정 ODEX 대비 새로 생기거나 native로 바뀐 모든 `ACC_NATIVE` 메서드다.
등록표는 명시 명세(`{"RegisterNatives": [...]}`) 또는 `libD*.so` ELF의 `.rodata` `DPJNI01\0` 서명
테이블에서 직접 읽는다(생성·판독은 `build_dpjni_table`/`read_dpjni_table` 참조).

`DPJNI01\0` `.rodata` 서명 테이블 바이너리 포맷 (리틀엔디언, 포인터/재배치 없음):
  +0  8 B     magic  b"DPJNI01\0" (44 50 4a 4e 49 30 31 00)
  +8  u32 LE  count  등록 행 수
  +12 u32 LE  size   +16 이후 행 페이로드 바이트 수 (count == 0이면 size == 0)
  +16 size B  rows   count × (class_desc\0, method_name\0, jni_proto\0), UTF-8
                     (`class_desc`는 `L...;` DEX 디스크립터, `method_name`은 공백·구분자 없는
                      메서드명, `jni_proto`는 `(<params>)<ret>` JNI 원형)

배치 및 심볼 제약:
  - `ELF32` 리틀엔디언 `ET_DYN`(`e_type=3`) `EM_ARM`(`e_machine=40`) 공유 객체와 유효한 섹션 헤더 필수.
  - `SHF_ALLOC` 비-`SHT_NOBITS` 구역 중 `SHT_PROGBITS`이면서 `SHF_WRITE`/`SHF_EXECINSTR`가 없는
    읽기 전용 `.rodata` 또는 `.rodata.*` 구역에 정확히 한 번만 존재해야 하며 타 `SHF_ALLOC` 구역 출현 금지.
  - 테이블 시작 가상 주소(`sh_addr + offset_in_section`)는 4바이트 정렬(`% 4 == 0`) 필수.
  - `.dynsym`(`SHT_DYNSYM`)에 `STB_GLOBAL`/`STB_WEAK`으로 정의(`st_shndx != 0`) 공개된 암묵 `Java_*`
    심볼은 포터 개명 시 깨지므로 금지하며 `JNI_OnLoad` + 명시적 `RegisterNatives`만 허용한다.

GPL-3.0-or-later.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from functools import lru_cache
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import sys
import zipfile
import zlib

# Dalvik access_flags bitmasks (DEX035 specification)
ACC_PUBLIC = 0x0001
ACC_PRIVATE = 0x0002
ACC_PROTECTED = 0x0004
ACC_STATIC = 0x0008
ACC_FINAL = 0x0010
ACC_NATIVE = 0x0100
ACC_INTERFACE = 0x0200
ACC_ABSTRACT = 0x0400
ACC_SYNTHETIC = 0x1000
ACC_ANNOTATION = 0x2000
ACC_ENUM = 0x4000
ACC_CONSTRUCTOR = 0x10000

PRIMITIVE_TYPES = frozenset({"V", "Z", "B", "S", "C", "I", "J", "F", "D"})

# DEX035 widths in 16-bit units, including the KitKat ODEX forms in
# AOSP dalvik/opcode-gen/bytecode.txt (android-4.4.2_r1). The debugger's
# breakpoint (0xec, format 00x) has no standalone width in an on-disk image.
_INSN_WIDTH: list[int] = [0] * 256
for _op in (
    0x00, 0x01, 0x04, 0x07, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11,
    0x12, 0x1D, 0x1E, 0x21, 0x27, 0x28, 0xF1,
):
    _INSN_WIDTH[_op] = 1
for _op in range(0x7B, 0x90):
    _INSN_WIDTH[_op] = 1
for _op in range(0xB0, 0xD0):
    _INSN_WIDTH[_op] = 1
for _op in (
    0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1A, 0x1C, 0x1F, 0x20, 0x22,
    0x23, 0x29, 0xED, 0xFC, 0xFD, 0xFE,
):
    _INSN_WIDTH[_op] = 2
for _op in range(0x2D, 0x3E):
    _INSN_WIDTH[_op] = 2
for _op in range(0x44, 0x6E):
    _INSN_WIDTH[_op] = 2
for _op in range(0x90, 0xB0):
    _INSN_WIDTH[_op] = 2
for _op in range(0xD0, 0xEC):
    _INSN_WIDTH[_op] = 2
for _op in range(0xF2, 0xF8):
    _INSN_WIDTH[_op] = 2
for _op in (
    0x03, 0x06, 0x09, 0x14, 0x17, 0x1B, 0x24, 0x25, 0x26, 0x2A, 0x2B, 0x2C,
    0xEE, 0xEF, 0xF0,
):
    _INSN_WIDTH[_op] = 3
for _op in range(0x6E, 0x73):
    _INSN_WIDTH[_op] = 3
for _op in range(0x74, 0x79):
    _INSN_WIDTH[_op] = 3
for _op in range(0xF8, 0xFC):
    _INSN_WIDTH[_op] = 3
_INSN_WIDTH[0x18] = 5  # const-wide (51l)

# Field & invoke opcodes referencing field_ids / method_ids
INSTANCE_FIELD_OPS = frozenset(range(0x52, 0x60))  # iget* / iput*
STATIC_FIELD_OPS = frozenset(range(0x60, 0x6E))    # sget* / sput*
TYPE_OPS = {
    0x1C: "const-class", 0x1F: "check-cast", 0x20: "instance-of",
    0x22: "new-instance", 0x23: "new-array", 0x24: "filled-new-array",
    0x25: "filled-new-array/range",
}
# 단풍/신규/수정 범위에서 dvmCheckClassAccess 규칙을 적용하는(위반이 되는) 참조.
ACCESS_CHECKED_TYPE_OPS = frozenset({*TYPE_OPS.values(), "catch", "superclass", "interface"})
# Dalvik이 접근 검사하지 않는 디스크립터. 접근 불가 타입은 참고(advisory)로만 기록한다.
ADVISORY_TYPE_OPS = frozenset({"field-type", "prototype"})
# dexopt는 ODEX class_def에 CLASS_ISPREVERIFIED/ISOPTIMIZED(상위 비트)를 기록한다. 순정 대비는 하위 16비트만 본다.
CLASS_ACCESS_FLAGS_MASK = 0xFFFF
# 순정 APK의 uses-library 선언. automotive는 이미 BOOTCLASSPATH에 속한다.
_APP_LIBRARIES = {
    "Bluetooth": ("javax.obex.odex", "com.broadcom.bt.jar", "com.logfilter.odex", "com.infobank.odex"),
    "HKMC_BtSettings": ("com.broadcom.bt.jar", "com.logfilter.odex", "com.infobank.odex"),
    "HKMC_DiPO": ("com.tcc.iap2.odex", "com.broadcom.bt.jar", "com.infobank.odex"),
    "HKMC_GPM": ("com.infobank.odex", "com.broadcom.bt.jar"),
    "HKMC_Navi_ExSL": ("com.infobank.odex", "com.broadcom.bt.jar"),
    "Iap2ServerApp": ("com.tcc.iap2.odex",),
    "PhoneProjection": ("com.broadcom.bt.jar",),
}
INVOKE_OP_KIND: dict[int, str] = {
    0x6E: "virtual",
    0x74: "virtual",
    0x6F: "super",
    0x75: "super",
    0x70: "direct",
    0x76: "direct",
    0x71: "static",
    0x77: "static",
    0x72: "interface",
    0x78: "interface",
}

DANPUNG_CLASS_PREFIXES = (
    "Lkr/danpung/",
    "Lcom/ev6/cpwl/Danpung",
    "Lcom/android/settings2/bluetooth/Danpung",
)


@dataclass(frozen=True)
class FieldDef:
    owner: str
    name: str
    type_desc: str
    access_flags: int
    is_static: bool


@dataclass(frozen=True)
class MethodDef:
    owner: str
    name: str
    proto_desc: str
    access_flags: int
    is_direct: bool
    code_off: int


@dataclass
class ClassDef:
    descriptor: str
    access_flags: int
    super_desc: str | None
    interfaces: tuple[str, ...]
    fields: dict[tuple[str, str], FieldDef] = field(default_factory=dict)
    methods: dict[tuple[str, str], MethodDef] = field(default_factory=dict)
    source: str = ""


def _read_uleb128(data: bytes, pos: int) -> tuple[int, int]:
    result = 0
    shift = 0
    while True:
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if not (b & 0x80):
            return result, pos
        shift += 7


def extract_dex_bytes(path: Path) -> bytes:
    """Load DEX035 bytes from a .dex, .odex (`dey\\n035`/`036`), or .jar/.apk/.zip."""
    raw = path.read_bytes()
    if raw[:8] == b"dex\n035\x00":
        return raw
    if raw[:4] == b"dey\n" and len(raw) >= 40:
        dex_off, dex_len = struct.unpack_from("<II", raw, 8)
        dex = raw[dex_off:dex_off + dex_len]
        if dex[:8] != b"dex\n035\x00":
            raise ValueError(f"ODEX does not contain DEX035 payload: {path}")
        return dex
    if raw[:4] == b"PK\x03\x04":
        with zipfile.ZipFile(path) as zf:
            if "classes.dex" not in zf.namelist():
                raise ValueError(f"Archive has no classes.dex: {path}")
            dex = zf.read("classes.dex")
            if dex[:8] != b"dex\n035\x00":
                raise ValueError(f"Archive classes.dex is not DEX035: {path}")
            return dex
    raise ValueError(f"Unsupported Dalvik container: {path}")


class DexImage:
    """Parsed DEX035 binary image (strings, types, protos, fields, methods, class_defs)."""

    def __init__(self, data: bytes, source: str = "<memory>", *, verify_header: bool = False):
        if len(data) < 112 or data[:8] != b"dex\n035\x00":
            raise ValueError(f"{source}: not a valid DEX035 image")
        file_size = struct.unpack_from("<I", data, 32)[0]
        if file_size != len(data):
            raise ValueError(f"{source}: DEX file_size mismatch ({file_size} != {len(data)})")
        if verify_header:
            if hashlib.sha1(data[32:]).digest() != data[12:32]:
                raise ValueError(f"{source}: DEX SHA-1 signature mismatch")
            if (zlib.adler32(data[12:]) & 0xFFFFFFFF) != struct.unpack_from("<I", data, 8)[0]:
                raise ValueError(f"{source}: DEX Adler32 checksum mismatch")

        self.data = data
        self.source = source

        str_cnt, str_off = struct.unpack_from("<II", data, 56)
        type_cnt, type_off = struct.unpack_from("<II", data, 64)
        proto_cnt, proto_off = struct.unpack_from("<II", data, 72)
        field_cnt, field_off = struct.unpack_from("<II", data, 80)
        method_cnt, method_off = struct.unpack_from("<II", data, 88)
        class_cnt, class_off = struct.unpack_from("<II", data, 96)

        unpack_from = struct.unpack_from
        iter_unpack = struct.iter_unpack
        data_index = data.index
        read_uleb = _read_uleb128

        strings: list[str] = []
        strings_append = strings.append
        for (s_off,) in iter_unpack("<I", data[str_off:str_off + 4 * str_cnt]):
            _, s_pos = read_uleb(data, s_off)
            s_end = data_index(b"\x00", s_pos)
            strings_append(data[s_pos:s_end].decode("utf-8", errors="replace"))
        self.strings = strings

        types = [strings[ti] for (ti,) in iter_unpack("<I", data[type_off:type_off + 4 * type_cnt])]
        self.types = types

        protos: list[str] = [""] * proto_cnt
        proto_types: dict[str, tuple[str, ...]] = {}
        self.proto_types = proto_types
        for i, (_shorty, ret_idx, params_off) in enumerate(iter_unpack("<III", data[proto_off:proto_off + 12 * proto_cnt])):
            if params_off:
                p_cnt = unpack_from("<I", data, params_off)[0]
                p_types = tuple(
                    types[ti]
                    for (ti,) in iter_unpack("<H", data[params_off + 4:params_off + 4 + 2 * p_cnt])
                )
            else:
                p_types = ()
            ret_t = types[ret_idx]
            p_str = f"({''.join(p_types)}){ret_t}"
            protos[i] = p_str
            proto_types[p_str] = (*p_types, ret_t)
        self.protos = protos

        self.field_ids: list[tuple[str, str, str]] = [
            (
                types[cls_i],
                strings[name_i],
                types[type_i],
            )
            for cls_i, type_i, name_i in struct.iter_unpack(
                "<HHI", data[field_off:field_off + 8 * field_cnt]
            )
        ]

        self.method_ids: list[tuple[str, str, str]] = [
            (
                types[cls_i],
                strings[name_i],
                protos[proto_i],
            )
            for cls_i, proto_i, name_i in struct.iter_unpack(
                "<HHI", data[method_off:method_off + 8 * method_cnt]
            )
        ]

        self.classes: dict[str, ClassDef] = {}
        for i in range(class_cnt):
            (
                cls_idx,
                access_flags,
                super_idx,
                ifaces_off,
                _src_idx,
                _ann_off,
                class_data_off,
                _static_vals_off,
            ) = struct.unpack_from("<8I", data, class_off + 32 * i)
            desc = types[cls_idx]
            super_desc = None if super_idx == 0xFFFFFFFF else types[super_idx]
            if ifaces_off:
                icnt = struct.unpack_from("<I", data, ifaces_off)[0]
                ifaces = tuple(
                    types[struct.unpack_from("<H", data, ifaces_off + 4 + 2 * j)[0]]
                    for j in range(icnt)
                )
            else:
                ifaces = ()
            cdef = ClassDef(desc, access_flags, super_desc, ifaces, source=source)
            if class_data_off:
                pos = class_data_off
                sf_cnt, pos = _read_uleb128(data, pos)
                if_cnt, pos = _read_uleb128(data, pos)
                dm_cnt, pos = _read_uleb128(data, pos)
                vm_cnt, pos = _read_uleb128(data, pos)

                fidx = 0
                for _ in range(sf_cnt):
                    diff, pos = _read_uleb128(data, pos)
                    af, pos = _read_uleb128(data, pos)
                    fidx += diff
                    _fcls, fname, ftype = self.field_ids[fidx]
                    cdef.fields[(fname, ftype)] = FieldDef(desc, fname, ftype, af, True)

                fidx = 0
                for _ in range(if_cnt):
                    diff, pos = _read_uleb128(data, pos)
                    af, pos = _read_uleb128(data, pos)
                    fidx += diff
                    _fcls, fname, ftype = self.field_ids[fidx]
                    cdef.fields[(fname, ftype)] = FieldDef(desc, fname, ftype, af, False)

                midx = 0
                for _ in range(dm_cnt):
                    diff, pos = _read_uleb128(data, pos)
                    af, pos = _read_uleb128(data, pos)
                    coff, pos = _read_uleb128(data, pos)
                    midx += diff
                    _mcls, mname, mproto = self.method_ids[midx]
                    cdef.methods[(mname, mproto)] = MethodDef(desc, mname, mproto, af, True, coff)

                midx = 0
                for _ in range(vm_cnt):
                    diff, pos = _read_uleb128(data, pos)
                    af, pos = _read_uleb128(data, pos)
                    coff, pos = _read_uleb128(data, pos)
                    midx += diff
                    _mcls, mname, mproto = self.method_ids[midx]
                    cdef.methods[(mname, mproto)] = MethodDef(desc, mname, mproto, af, False, coff)

            self.classes[desc] = cdef


def package_of(desc: str) -> str:
    """Return slash-separated package name of a class descriptor ('' for default package)."""
    s = desc.lstrip("[")
    if not (s.startswith("L") and s.endswith(";")):
        return ""
    body = s[1:-1]
    slash = body.rfind("/")
    return "" if slash < 0 else body[:slash]


def is_danpung_class(desc: str) -> bool:
    return desc.startswith(DANPUNG_CLASS_PREFIXES)


def _iter_method_ops(dex: DexImage, code_off: int) -> tuple[list[tuple[int, str, tuple[str, str, str]]], list[tuple[int, str, tuple[str, str, str]]]]:
    """Decode DEX035 bytecode instructions in a method, returning (field_ops, method_ops)."""
    fields, invokes, _, _ = _iter_method_ops_detailed(dex, code_off)
    return fields, [(pc, kind, target) for pc, kind, target, _, _ in invokes]


def _proto_arg_words(proto_desc: str, *, is_static: bool) -> int:
    params = proto_desc[1:proto_desc.index(")")]
    words = 0 if is_static else 1
    i = 0
    while i < len(params):
        words += 2 if params[i] in "JD" else 1
        while params[i] == "[":
            i += 1
        i = params.index(";", i) + 1 if params[i] == "L" else i + 1
    return words


def _catch_types(dex: DexImage, code_off: int, insns_size: int,
                 insn_starts: set[int] | None = None, errors: list[dict] | None = None,
                 payload_starts: set[int] = frozenset()):
    """검사 대상 code_item의 모든 typed catch를 순회한다. catch-all은 타입이 없다.

    insn_starts가 주어지면 DexVerify.cpp(scanTryCatchBlocks)처럼 try 범위와 typed/catch-all 핸들러 주소가
    명령 시작점인지 확인해 errors에 기록한다. 4.4.2 DexVerify.cpp의 폭 계산은 페이로드 표 시작에도
    폭을 기록하므로 try 시작은 payload_starts도 허용한다. 핸들러가 페이로드 표를 가리키면 코드 흐름
    검증이 "data table in instruction stream"으로 거부하므로 핸들러는 실제 명령 시작만 허용한다.
    """
    data = dex.data
    tries_size, = struct.unpack_from("<H", data, code_off + 6)
    if not tries_size:
        return

    def check_address(op: str, addr: int) -> None:
        if insn_starts is None or errors is None:
            return
        if not 0 <= addr < insns_size:
            errors.append({"kind": "catch-handler-address", "op": op, "pc": addr,
                           "reason": f"handler address {addr} outside insns_size {insns_size}"})
        elif addr not in insn_starts:
            errors.append({"kind": "catch-handler-address", "op": op, "pc": addr,
                           "reason": f"handler address {addr} is not an instruction start"})

    tries_off = code_off + 16 + 2 * (insns_size + (insns_size & 1))
    handlers_off = tries_off + 8 * tries_size
    count, pos = _read_uleb128(data, handlers_off)
    starts = set()
    for _ in range(count):
        starts.add(pos - handlers_off)
        # encoded_catch_handler.size is signed LEB128.
        start = pos
        size, pos = _read_uleb128(data, pos)
        if data[pos - 1] & 0x40:
            size -= 1 << (7 * (pos - start))
        for _ in range(abs(size)):
            type_idx, pos = _read_uleb128(data, pos)
            handler_pc, pos = _read_uleb128(data, pos)
            check_address("catch", handler_pc)
            yield handler_pc, "catch", dex.types[type_idx]
        if size <= 0:
            catch_all_pc, pos = _read_uleb128(data, pos)
            check_address("catch-all", catch_all_pc)
    for i in range(tries_size):
        try_start, try_count, off = struct.unpack_from("<IHH", data, tries_off + 8 * i)
        if off not in starts:
            raise ValueError(f"{dex.source}: try_item has invalid handler offset {off}")
        if insn_starts is None or errors is None:
            continue
        end = try_start + try_count
        if try_count == 0 or try_start >= insns_size or end > insns_size:
            errors.append({"kind": "try-range", "op": "try", "pc": try_start,
                           "reason": f"try range {try_start}..{end} outside insns_size {insns_size}"})
        elif try_start not in insn_starts and try_start not in payload_starts:
            errors.append({"kind": "try-range", "op": "try", "pc": try_start,
                           "reason": f"try start {try_start} is not an instruction start"})


def _iter_method_ops_detailed(dex: DexImage, code_off: int):
    """(field_ops, method_ops, type_ops, handler_errors)를 반환한다."""
    if code_off == 0:
        return [], [], [], []
    data = dex.data
    insns_size = struct.unpack_from("<I", data, code_off + 12)[0]
    base = code_off + 16
    field_ops: list[tuple[int, str, tuple[str, str, str]]] = []
    method_ops = []
    type_ops = []
    insn_starts: set[int] = set()
    payload_starts: set[int] = set()
    handler_errors: list[dict] = []
    pc = 0
    while pc < insns_size:
        unit = struct.unpack_from("<H", data, base + 2 * pc)[0]
        op = unit & 0xFF
        if op == 0x00 and unit != 0x0000:
            payload_starts.add(pc)
            if unit == 0x0100:  # packed-switch-payload
                cnt = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                pc += cnt * 2 + 4
                continue
            if unit == 0x0200:  # sparse-switch-payload
                cnt = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                pc += cnt * 4 + 2
                continue
            if unit == 0x0300:  # fill-array-data-payload
                ew = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                sz = struct.unpack_from("<I", data, base + 2 * (pc + 2))[0]
                pc += (sz * ew + 1) // 2 + 4
                continue
            raise ValueError(f"{dex.source}: unknown pseudo-opcode 0x{unit:04x} at pc={pc}")
        width = _INSN_WIDTH[op]
        if width == 0:
            raise ValueError(f"{dex.source}: invalid/unhandled opcode 0x{op:02x} at pc={pc}")
        insn_starts.add(pc)
        if op in TYPE_OPS:
            tidx, = struct.unpack_from("<H", data, base + 2 * (pc + 1))
            type_ops.append((pc, TYPE_OPS[op], dex.types[tidx]))
        elif op in INSTANCE_FIELD_OPS:
            fidx = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
            field_ops.append((pc, "instance", dex.field_ids[fidx]))
        elif op in STATIC_FIELD_OPS:
            fidx = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
            field_ops.append((pc, "static", dex.field_ids[fidx]))
        elif op in INVOKE_OP_KIND:
            midx = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
            arg_words = unit >> (12 if op <= 0x72 else 8)
            next_op = data[base + 2 * (pc + width)] if pc + width < insns_size else None
            method_ops.append((pc, INVOKE_OP_KIND[op], dex.method_ids[midx], arg_words, next_op))
        pc += width
    if pc != insns_size:
        raise ValueError(f"{dex.source}: bytecode decode overran insns_size ({pc} != {insns_size})")
    type_ops.extend(_catch_types(dex, code_off, insns_size, insn_starts, handler_errors, payload_starts))
    return field_ops, method_ops, type_ops, handler_errors


class ClassPool:
    """Merged Dalvik class hierarchy across framework ODEXes, extra JARs, and an app DEX."""

    def __init__(self) -> None:
        self.classes: dict[str, ClassDef] = {}
        self.libraries: dict[str, DexImage] = {}
        self._subclass_cache: dict[tuple[str, str], bool] = {}

    def add_image(self, img: DexImage, *, override: bool = False) -> None:
        for desc, cdef in img.classes.items():
            if override or desc not in self.classes:
                self.classes[desc] = cdef
        self._subclass_cache.clear()

    def copy(self) -> "ClassPool":
        clone = ClassPool()
        clone.classes = dict(self.classes)
        clone.libraries = dict(self.libraries)
        return clone

    def is_subclass(self, sub: str, sup: str) -> bool:
        """True iff `sub` is `sup` or inherits from `sup` (superclass or superinterface)."""
        if sub == sup:
            return True
        key = (sub, sup)
        cached = self._subclass_cache.get(key)
        if cached is not None:
            return cached
        visited: set[str] = set()
        stack = [sub]
        found = False
        while stack:
            cur = stack.pop()
            if cur in visited:
                continue
            visited.add(cur)
            if cur == sup:
                found = True
                break
            cdef = self.classes.get(cur)
            if cdef is None:
                continue
            if cdef.super_desc:
                stack.append(cdef.super_desc)
            stack.extend(cdef.interfaces)
        self._subclass_cache[key] = found
        return found

    def can_access_class(self, caller: str, target_desc: str) -> bool:
        """Dalvik dvmCheckClassAccess(accessFrom, clazz)."""
        base = target_desc.lstrip("[")
        if base in PRIMITIVE_TYPES:
            return True
        if base == caller:
            return True
        cdef = self.classes.get(base)
        if cdef is None:
            return True  # handled as unresolved separately
        if cdef.access_flags & ACC_PUBLIC:
            return True
        if package_of(caller) == package_of(base):
            return True
        if cdef.access_flags & ACC_PROTECTED:
            # Protected nested class: accessible to subclasses of its enclosing class
            if "$" in base:
                outer = base[:base.rfind("$")] + ";"
                if self.is_subclass(caller, outer):
                    return True
        return False

    def resolve_field(self, ref_class: str, name: str, type_desc: str) -> tuple[FieldDef | None, bool]:
        """Resolve field per Dalvik rules. Returns (FieldDef | None, chain_complete)."""
        key = (name, type_desc)
        visited_ifaces: set[str] = set()

        def search_ifaces(ifaces: tuple[str, ...]) -> tuple[FieldDef | None, bool]:
            complete = True
            for iface in ifaces:
                if iface in visited_ifaces:
                    continue
                visited_ifaces.add(iface)
                idef = self.classes.get(iface)
                if idef is None:
                    complete = False
                    continue
                f = idef.fields.get(key)
                if f is not None:
                    return f, True
                sub_f, sub_c = search_ifaces(idef.interfaces)
                if sub_f is not None:
                    return sub_f, True
                complete = complete and sub_c
            return None, complete

        cur: str | None = ref_class
        seen: set[str] = set()
        chain_complete = True
        while cur is not None and cur not in seen:
            seen.add(cur)
            cdef = self.classes.get(cur)
            if cdef is None:
                chain_complete = False
                break
            f = cdef.fields.get(key)
            if f is not None:
                return f, True
            iface_f, iface_c = search_ifaces(cdef.interfaces)
            if iface_f is not None:
                return iface_f, True
            chain_complete = chain_complete and iface_c
            cur = cdef.super_desc
        return None, chain_complete

    def resolve_method(self, ref_class: str, name: str, proto_desc: str, invoke_kind: str) -> tuple[MethodDef | None, bool]:
        """Resolve method for invoke_kind. Returns (MethodDef | None, chain_complete)."""
        key = (name, proto_desc)

        # Array receiver types inherit java.lang.Object plus public clone().
        if ref_class.startswith("["):
            if name == "clone" and proto_desc == "()Ljava/lang/Object;":
                return MethodDef(ref_class, name, proto_desc, ACC_PUBLIC, False, 0), True
            ref_class = "Ljava/lang/Object;"

        cdef0 = self.classes.get(ref_class)
        if cdef0 is None:
            return None, False

        if invoke_kind == "direct":
            m = cdef0.methods.get(key)
            if m is not None:
                return m, True
            # Still walk superclasses so we can report static/virtual mismatch instead of unresolved
            cur = cdef0.super_desc
            seen = {ref_class}
            complete = True
            while cur is not None and cur not in seen:
                seen.add(cur)
                cd = self.classes.get(cur)
                if cd is None:
                    complete = False
                    break
                m = cd.methods.get(key)
                if m is not None:
                    return m, True
                cur = cd.super_desc
            return None, complete

        if invoke_kind == "interface":
            visited: set[str] = set()
            queue = [ref_class]
            complete = True
            while queue:
                cur = queue.pop(0)
                if cur in visited:
                    continue
                visited.add(cur)
                cd = self.classes.get(cur)
                if cd is None:
                    complete = False
                    continue
                m = cd.methods.get(key)
                if m is not None:
                    return m, True
                queue.extend(cd.interfaces)
            # Dalvik interface lookup falls back to java.lang.Object public virtual methods
            obj = self.classes.get("Ljava/lang/Object;")
            if obj is not None:
                m = obj.methods.get(key)
                if m is not None and (m.access_flags & ACC_PUBLIC) and not (m.access_flags & ACC_STATIC):
                    return m, True
            return None, complete

        # virtual / super / static: search class -> superclasses -> implemented interfaces
        cur_c: str | None = ref_class
        seen_c: set[str] = set()
        ifaces_to_check: list[str] = []
        complete = True
        while cur_c is not None and cur_c not in seen_c:
            seen_c.add(cur_c)
            cd = self.classes.get(cur_c)
            if cd is None:
                complete = False
                break
            m = cd.methods.get(key)
            if m is not None:
                return m, True
            ifaces_to_check.extend(cd.interfaces)
            cur_c = cd.super_desc

        if invoke_kind in ("virtual", "super"):
            visited_i: set[str] = set()
            while ifaces_to_check:
                iface = ifaces_to_check.pop(0)
                if iface in visited_i:
                    continue
                visited_i.add(iface)
                idef = self.classes.get(iface)
                if idef is None:
                    complete = False
                    continue
                m = idef.methods.get(key)
                if m is not None:
                    return m, True
                ifaces_to_check.extend(idef.interfaces)

        return None, complete

    def check_member_access(self, caller: str, owner: str, flags: int, *, ref_class: str = "") -> str | None:
        """Dalvik AccessCheck.cpp:144 (dvmCheckFieldAccess / dvmCheckMethodAccess)."""
        if caller == owner:
            return None
        if flags & ACC_PUBLIC:
            return None
        if flags & ACC_PRIVATE:
            return "private-access"
        if package_of(caller) == package_of(owner):
            return None
        if flags & ACC_PROTECTED:
            if self.is_subclass(caller, owner):
                return None
            return "protected-access"
        return "package-private-access"


def _boot_odex_names() -> list[str]:
    spec = Path(__file__).resolve().parents[2] / "profiles/hyundai/neev/kor/260902/chain-specs/chain.json"
    return [name + ".odex" for name in json.loads(spec.read_bytes())["bootclasspath"]]


def _read_odex_dep_names(odex_path: Path) -> set[str]:
    with odex_path.open("rb") as f:
        header = f.read(40)
        if not header.startswith(b"dey\n036\x00"):
            return {*_boot_odex_names(), "com.broadcom.bt.jar"}
        offset, size = struct.unpack_from("<II", header, 16)
        f.seek(offset)
        deps = f.read(size)
    if len(deps) != size or size < 16:
        raise ValueError(f"{odex_path.name}: truncated ODEX dependency table")
    count, = struct.unpack_from("<I", deps, 12)
    names = set()
    pos = 16
    for _ in range(count):
        length, = struct.unpack_from("<I", deps, pos)
        pos += 4
        end = pos + length
        if not length or end + 20 > size or deps[end-1] != 0:
            raise ValueError(f"{odex_path.name}: invalid ODEX dependency record")
        match = re.fullmatch(rb"/system/framework/([^/]+\.(?:odex|jar))", deps[pos:end-1])
        if match:
            names.add(match[1].decode("utf-8"))
        pos = end + 20  # SHA-1
    return names


def _app_pool(framework: ClassPool, img: DexImage, parent_names: set[str], app: str) -> ClassPool:
    pool = framework.copy()
    for name in _APP_LIBRARIES.get(app, ()):
        if name in framework.libraries:
            pool.add_image(framework.libraries[name])
    for desc, cdef in img.classes.items():
        parent = pool.classes.get(desc)
        if parent is None or parent.source not in parent_names:
            pool.classes[desc] = cdef
    return pool


_FRAMEWORK_POOL_CACHE: dict[tuple, ClassPool] = {}


def build_framework_pool(framework_dir: Path, extra_files: list[Path] | None = None) -> ClassPool:
    """Index BOOTCLASSPATH and the allowed per-app shared libraries in loader order."""
    fw_resolved = framework_dir.resolve()
    boot_names = _boot_odex_names()
    lib_names = sorted({name for names in _APP_LIBRARIES.values() for name in names})
    extra_paths = [Path(p).resolve() for p in (extra_files or [])]
    sig_items: list[tuple[str, int, int]] = []
    for name in boot_names:
        st = (fw_resolved / name).stat()
        sig_items.append((name, st.st_size, st.st_mtime_ns))
    for name in lib_names:
        lp = fw_resolved / name
        if lp.is_file():
            st = lp.stat()
            sig_items.append(("lib:" + name, st.st_size, st.st_mtime_ns))
    for ep in extra_paths:
        if ep.is_file():
            st = ep.stat()
            sig_items.append(("extra:" + str(ep), st.st_size, st.st_mtime_ns))
    cache_key = (str(fw_resolved), tuple(sig_items))
    cached = _FRAMEWORK_POOL_CACHE.get(cache_key)
    if cached is not None:
        return cached.copy()

    pool = ClassPool()
    for name in boot_names:
        odex = fw_resolved / name
        dex_bytes = extract_dex_bytes(odex)
        pool.add_image(DexImage(dex_bytes, source=odex.name), override=False)
    for name in lib_names:
        library = fw_resolved / name
        if library.is_file():
            pool.libraries[name] = DexImage(extract_dex_bytes(library), source=name)
    for extra in extra_paths:
        if extra.is_file():
            pool.add_image(DexImage(extract_dex_bytes(extra), source=extra.name), override=False)
    _FRAMEWORK_POOL_CACHE[cache_key] = pool
    return pool.copy()


def _hierarchy_errors(pool: ClassPool, desc: str) -> tuple[str, ...]:
    """Resolve every parent and superinterface through to java.lang.Object."""
    errors = set()
    visited = set()
    pending = [(desc, ())]
    while pending:
        current, path = pending.pop()
        if current in path:
            errors.add("cyclic hierarchy: " + " -> ".join((*path, current)))
            continue
        if current in visited:
            continue
        visited.add(current)
        cdef = pool.classes.get(current)
        if cdef is None:
            errors.add(f"unresolved class {current}")
            continue
        ancestors = (*path, current)
        if cdef.super_desc is not None:
            pending.append((cdef.super_desc, ancestors))
        elif current != "Ljava/lang/Object;":
            errors.add(f"{current} has no superclass")
        pending.extend((iface, ancestors) for iface in cdef.interfaces)
    return tuple(sorted(errors))


def _collect_dex_unresolved_ids(pool: ClassPool, img: DexImage) -> set[tuple[str, str, str, str]]:
    """Collect unresolved (kind, ref_class, name, desc) entries from a stock DEX/ODEX pool table."""
    unresolved: set[tuple[str, str, str, str]] = set()
    for cls_d, name, type_d in img.field_ids:
        fdef, _ = pool.resolve_field(cls_d, name, type_d)
        if fdef is None:
            unresolved.add(("field", cls_d, name, type_d))
    for cls_d, name, proto_d in img.method_ids:
        if cls_d.startswith("["):
            mdef, _ = pool.resolve_method(cls_d, name, proto_d, "virtual")
        else:
            cdef = pool.classes.get(cls_d)
            if cdef is not None and (cdef.access_flags & ACC_INTERFACE):
                mdef, _ = pool.resolve_method(cls_d, name, proto_d, "interface")
            else:
                mdef, _ = pool.resolve_method(cls_d, name, proto_d, "virtual")
                if mdef is None:
                    mdef, _ = pool.resolve_method(cls_d, name, proto_d, "direct")
        if mdef is None:
            unresolved.add(("method", cls_d, name, proto_d))
    return unresolved


def _stock_method_code_hashes(stock_img: DexImage) -> dict[tuple[str, str, str], str]:
    """Hash raw method code_item bytes (or 0 for abstract/native) for stock change detection."""
    hashes: dict[tuple[str, str, str], str] = {}
    for desc, cdef in stock_img.classes.items():
        for (mname, mproto), mdef in cdef.methods.items():
            if mdef.code_off == 0:
                hashes[(desc, mname, mproto)] = "nocode"
            else:
                insns_size = struct.unpack_from("<I", stock_img.data, mdef.code_off + 12)[0]
                blob = stock_img.data[mdef.code_off + 16:mdef.code_off + 16 + 2 * insns_size]
                hashes[(desc, mname, mproto)] = hashlib.sha256(blob).hexdigest()
    return hashes


def _class_header(cdef: ClassDef) -> tuple:
    return (cdef.access_flags & CLASS_ACCESS_FLAGS_MASK, cdef.super_desc, cdef.interfaces,
            frozenset(cdef.fields))


def verify_dex(
    dex_path: Path,
    framework_pool: ClassPool,
    *,
    stock_odex_path: Path | None = None,
    app_name: str | None = None,
    edited_methods: dict[str, set[str]] | None = None,
    added_classes: set[str] | None = None,
    fail_on_error: bool = True,
    app_image: DexImage | None = None,
    stock_image: DexImage | None = None,
) -> dict:
    """Verify a single final unoptimized DEX035 against framework_pool + itself.

    Args:
        dex_path: Path to the final unoptimized DEX035 file.
        framework_pool: Boot classes, explicitly supplied dependencies and per-app libraries.
        stock_odex_path: Optional stock `.odex`/`.dex` for computing `new_unresolved` and detecting
            added/patched classes & methods.
        app_name: App library allowlist for a noncanonical filename when stock_odex_path is absent.
        edited_methods: Optional explicit map of `{class_desc: {method_sig, ...}}` for patched methods.
        added_classes: Required descriptors from the injection or porter plan.
        fail_on_error: If True, raise RuntimeError when violations > 0, new_unresolved > 0, or any
            unresolved reference originates in a Danpung class or patched method.
    """
    app_img = app_image if app_image is not None else DexImage(extract_dex_bytes(dex_path), source=dex_path.name, verify_header=True)
    parent_names = _read_odex_dep_names(stock_odex_path or dex_path)
    app = app_name or (stock_odex_path or dex_path).stem.removesuffix(".rebuilt")
    pool = _app_pool(framework_pool, app_img, parent_names, app)

    stock_unresolved: set[tuple[str, str, str, str]] = set()
    stock_classes: set[str] = set()
    stock_method_sigs: dict[str, set[tuple[str, str]]] = {}
    stock_headers: dict[str, tuple] = {}
    if stock_odex_path is not None:
        stock_img = stock_image if stock_image is not None else DexImage(extract_dex_bytes(stock_odex_path), source=stock_odex_path.name)
        stock_pool = _app_pool(framework_pool, stock_img, parent_names, app)
        stock_unresolved = _collect_dex_unresolved_ids(stock_pool, stock_img)
        stock_classes = set(stock_img.classes)
        for cdesc, cdef in stock_img.classes.items():
            stock_method_sigs[cdesc] = set(cdef.methods)
            stock_headers[cdesc] = _class_header(cdef)

    resolved_fields = 0
    unresolved_fields = 0
    resolved_methods = 0
    unresolved_methods = 0
    patched_methods_verified = 0
    violations: list[dict] = []
    unresolved_details: list[dict] = []
    new_unresolved_details: list[dict] = []
    danpung_or_patched_unresolved: list[dict] = []
    injected = set(added_classes or ())
    if stock_odex_path is not None:
        injected.update(app_img.classes.keys() - stock_classes)
    for desc in sorted(injected - app_img.classes.keys()):
        violations.append({"kind": "missing-added-class", "target": desc})

    hierarchy_errors = lru_cache(maxsize=None)(lambda desc: _hierarchy_errors(pool, desc))
    checked_types = 0
    access_checked_types = 0
    advisory_type_access: list[dict] = []

    def check_type(caller: str, op: str, desc: str, pc: int | None = None, *, allow_void: bool = False,
                   access_from: str | None = None):
        """타입 해석을 확인한다. access_from(호출 클래스)이 있으면 단풍/신규/수정 범위로 본다."""
        nonlocal checked_types, access_checked_types
        checked_types += 1
        base = desc.lstrip("[")
        if base == "V":
            if desc != "V" or not allow_void:
                violations.append({"kind": "invalid-type", "op": op, "caller": caller,
                                   "pc": pc, "target": desc, "reason": "void type is not valid here"})
            return
        if op in {"superclass", "interface", "catch", "new-instance"} and not desc.startswith("L"):
            errors = ("object class required",)
        elif op in {"new-array", "filled-new-array", "filled-new-array/range"} and not desc.startswith("["):
            errors = ("array type required",)
        elif base in PRIMITIVE_TYPES:
            errors = ()
        else:
            errors = hierarchy_errors(base)
        for reason in errors:
            violations.append({"kind": "type-resolution", "op": op, "caller": caller,
                               "pc": pc, "target": desc, "reason": reason})
        if errors or access_from is None or base in PRIMITIVE_TYPES:
            return
        tdef = pool.classes.get(base)
        if tdef is None:
            return
        if op in ADVISORY_TYPE_OPS:
            if not pool.can_access_class(access_from, base):
                advisory_type_access.append({"kind": "type-class-access", "op": op, "caller": caller,
                                             "target": desc, "access_flags": hex(tdef.access_flags),
                                             "reason": f"class {base} is not accessible (not checked by Dalvik)"})
            return
        if op not in ACCESS_CHECKED_TYPE_OPS:
            return
        access_checked_types += 1
        # dvmOptResolveClass / dvmLinkClass: 배열은 원소 클래스의 접근 권한을 따른다.
        if not pool.can_access_class(access_from, base):
            violations.append({"kind": "type-class-access", "op": op, "caller": caller, "pc": pc,
                               "target": desc, "access_flags": hex(tdef.access_flags),
                               "reason": f"cannot access class {base}"})
        flags = tdef.access_flags
        flag_error = None
        if op == "new-instance" and flags & (ACC_INTERFACE | ACC_ABSTRACT):
            flag_error = ("type-instantiation", "new-instance on interface or abstract class")
        elif op == "superclass" and flags & (ACC_INTERFACE | ACC_FINAL):
            flag_error = ("superclass-incompatible", "superclass is an interface or final class")
        elif op == "interface" and not flags & ACC_INTERFACE:
            flag_error = ("interface-incompatible", "implemented type is not an interface")
        if flag_error is not None:
            violations.append({"kind": flag_error[0], "op": op, "caller": caller, "pc": pc,
                               "target": desc, "access_flags": hex(flags), "reason": flag_error[1]})

    edited_map = edited_methods or {}
    for caller_desc, cdef in sorted(app_img.classes.items()):
        cls_is_new = caller_desc in injected
        cls_is_danpung = is_danpung_class(caller_desc)
        explicit_edited = edited_map.get(caller_desc, set())
        stock_sigs = stock_method_sigs.get(caller_desc, set())
        # 상위·인터페이스·클래스 플래그·필드 집합 중 하나라도 순정과 다르면 수정 클래스로 본다.
        header_changed = (caller_desc in stock_headers
                          and stock_headers[caller_desc] != _class_header(cdef))
        class_in_scope = (cls_is_danpung or cls_is_new or bool(explicit_edited) or header_changed
                          or (stock_odex_path is not None and not cdef.methods.keys() <= stock_sigs))
        class_access = caller_desc if class_in_scope else None
        if cdef.super_desc is not None:
            check_type(caller_desc, "superclass", cdef.super_desc, access_from=class_access)
        elif caller_desc != "Ljava/lang/Object;":
            violations.append({"kind": "missing-superclass", "target": caller_desc})
        for iface in cdef.interfaces:
            check_type(caller_desc, "interface", iface, access_from=class_access)
        for f in cdef.fields.values():
            check_type(f"{caller_desc}->{f.name}", "field-type", f.type_desc, access_from=class_access)

        for (mname, mproto), mdef in sorted(cdef.methods.items()):
            msig = f"{mname}{mproto}"
            method_is_new = cls_is_new or (
                stock_odex_path is not None and (mname, mproto) not in stock_sigs
            )
            method_is_patched = cls_is_danpung or method_is_new or (msig in explicit_edited)
            if method_is_patched:
                patched_methods_verified += 1

            method_access = caller_desc if method_is_patched else None
            *params, ret = app_img.proto_types[mproto]
            for desc in params:
                check_type(f"{caller_desc}->{msig}", "prototype", desc, access_from=method_access)
            check_type(f"{caller_desc}->{msig}", "prototype", ret, allow_void=True, access_from=method_access)
            if mdef.code_off == 0:
                continue
            field_ops, method_ops, type_ops, handler_errors = _iter_method_ops_detailed(app_img, mdef.code_off)
            for err in handler_errors:
                violations.append({**err, "caller": f"{caller_desc}->{msig}"})
            for pc, op_kind, desc in type_ops:
                check_type(f"{caller_desc}->{msig}", op_kind, desc, pc, access_from=method_access)

            for pc, op_kind, (ref_cls, fname, ftype) in field_ops:
                fdef, _ = pool.resolve_field(ref_cls, fname, ftype)
                if fdef is None:
                    unresolved_fields += 1
                    item = {
                        "kind": "field",
                        "op": op_kind,
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{fname}:{ftype}",
                    }
                    unresolved_details.append(item)
                    if stock_odex_path is not None and ("field", ref_cls, fname, ftype) not in stock_unresolved:
                        new_unresolved_details.append(item)
                    if method_is_patched:
                        danpung_or_patched_unresolved.append(item)
                    continue

                resolved_fields += 1

                # 1. Referenced class visibility
                if not pool.can_access_class(caller_desc, ref_cls):
                    violations.append({
                        "kind": "field-class-access",
                        "op": op_kind,
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{fname}:{ftype}",
                        "owner": fdef.owner,
                        "reason": f"cannot access class {ref_cls}",
                    })
                    continue

                # 2. Static vs instance field match
                want_static = (op_kind == "static")
                if fdef.is_static != want_static:
                    violations.append({
                        "kind": "field-static-mismatch",
                        "op": op_kind,
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{fname}:{ftype}",
                        "owner": fdef.owner,
                        "reason": f"{op_kind} op on {'static' if fdef.is_static else 'instance'} field",
                    })
                    continue

                # 3. Declaring owner & member visibility (AccessCheck.cpp:144)
                acc_err = pool.check_member_access(caller_desc, fdef.owner, fdef.access_flags, ref_class=ref_cls)
                if acc_err is not None:
                    violations.append({
                        "kind": f"field-{acc_err}",
                        "op": op_kind,
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{fname}:{ftype}",
                        "owner": fdef.owner,
                        "access_flags": hex(fdef.access_flags),
                        "reason": acc_err,
                    })

            for pc, inv_kind, (ref_cls, tname, tproto), arg_words, next_op in method_ops:
                expected = _proto_arg_words(tproto, is_static=inv_kind == "static")
                if arg_words != expected:
                    violations.append({
                        "kind": "invoke-argc-mismatch", "op": f"invoke-{inv_kind}",
                        "caller": f"{caller_desc}->{msig}", "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                        "reason": f"encoded {arg_words} argument words, expected {expected}",
                    })
                if next_op in (0x0A, 0x0B, 0x0C):
                    ret = tproto.split(")", 1)[1]
                    result_op = (None if ret == "V" else 0x0B if ret in ("J", "D")
                                 else 0x0C if ret.startswith(("L", "[")) else 0x0A)
                    if next_op != result_op:
                        violations.append({
                            "kind": "move-result-type-mismatch", "op": f"invoke-{inv_kind}",
                            "caller": f"{caller_desc}->{msig}", "pc": pc,
                            "target": f"{ref_cls}->{tname}{tproto}",
                            "reason": f"opcode 0x{next_op:02x} after invoke returning {ret}",
                        })
                # 1. Check referenced class existence & visibility
                base_ref = ref_cls.lstrip("[")
                if not (base_ref in PRIMITIVE_TYPES) and base_ref not in pool.classes:
                    unresolved_methods += 1
                    item = {
                        "kind": "method",
                        "op": f"invoke-{inv_kind}",
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                    }
                    unresolved_details.append(item)
                    if stock_odex_path is not None and ("method", ref_cls, tname, tproto) not in stock_unresolved:
                        new_unresolved_details.append(item)
                    if method_is_patched:
                        danpung_or_patched_unresolved.append(item)
                    continue

                if not pool.can_access_class(caller_desc, ref_cls):
                    resolved_methods += 1
                    violations.append({
                        "kind": "method-class-access",
                        "op": f"invoke-{inv_kind}",
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                        "reason": f"cannot access class {ref_cls}",
                    })
                    continue

                # Interface target vs non-interface target checks
                ref_cdef = None if ref_cls.startswith("[") else pool.classes.get(ref_cls)
                ref_is_iface = ref_cdef is not None and bool(ref_cdef.access_flags & ACC_INTERFACE)

                if inv_kind == "interface" and not ref_is_iface:
                    resolved_methods += 1
                    violations.append({
                        "kind": "invoke-kind-mismatch",
                        "op": "invoke-interface",
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                        "reason": "invoke-interface on non-interface type",
                    })
                    continue

                if inv_kind != "interface" and ref_is_iface:
                    resolved_methods += 1
                    violations.append({
                        "kind": "invoke-kind-mismatch",
                        "op": f"invoke-{inv_kind}",
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                        "reason": f"invoke-{inv_kind} on interface type",
                    })
                    continue

                mtarget, _ = pool.resolve_method(ref_cls, tname, tproto, inv_kind)
                if mtarget is None:
                    unresolved_methods += 1
                    item = {
                        "kind": "method",
                        "op": f"invoke-{inv_kind}",
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                    }
                    unresolved_details.append(item)
                    if stock_odex_path is not None and ("method", ref_cls, tname, tproto) not in stock_unresolved:
                        new_unresolved_details.append(item)
                    if method_is_patched:
                        danpung_or_patched_unresolved.append(item)
                    continue

                resolved_methods += 1
                tflags = mtarget.access_flags
                is_static = bool(tflags & ACC_STATIC)
                is_private = bool(tflags & ACC_PRIVATE)
                is_ctor = (tname == "<init>") or bool(tflags & ACC_CONSTRUCTOR)

                # 2. invoke-* kind vs static/direct/virtual match
                kind_err: str | None = None
                if inv_kind == "static":
                    if not is_static or tname in ("<init>", "<clinit>"):
                        kind_err = "invoke-static on non-static method"
                elif inv_kind == "direct":
                    if is_static:
                        kind_err = "invoke-direct on static method"
                    elif not (is_private or is_ctor):
                        kind_err = "invoke-direct on non-private/non-constructor virtual method"
                elif inv_kind == "virtual":
                    if is_static:
                        kind_err = "invoke-virtual on static method"
                    elif is_private:
                        kind_err = "invoke-virtual on private method"
                    elif is_ctor or tname == "<clinit>":
                        kind_err = "invoke-virtual on constructor"
                elif inv_kind == "super":
                    if is_static:
                        kind_err = "invoke-super on static method"
                    elif is_private:
                        kind_err = "invoke-super on private method"
                    elif is_ctor or tname == "<clinit>":
                        kind_err = "invoke-super on constructor"
                    elif not pool.is_subclass(caller_desc, ref_cls):
                        kind_err = f"invoke-super target {ref_cls} is not a superclass of {caller_desc}"
                elif inv_kind == "interface":
                    if is_static or is_private or is_ctor or tname == "<clinit>":
                        kind_err = "invoke-interface on static/private/constructor method"

                if kind_err is not None:
                    violations.append({
                        "kind": "invoke-kind-mismatch",
                        "op": f"invoke-{inv_kind}",
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                        "owner": mtarget.owner,
                        "access_flags": hex(tflags),
                        "reason": kind_err,
                    })
                    continue

                # 3. Declaring owner & member visibility (AccessCheck.cpp:144)
                acc_err = pool.check_member_access(caller_desc, mtarget.owner, tflags, ref_class=ref_cls)
                if acc_err is not None:
                    violations.append({
                        "kind": f"method-{acc_err}",
                        "op": f"invoke-{inv_kind}",
                        "caller": f"{caller_desc}->{msig}",
                        "pc": pc,
                        "target": f"{ref_cls}->{tname}{tproto}",
                        "owner": mtarget.owner,
                        "access_flags": hex(tflags),
                        "reason": acc_err,
                    })

    receipt = {
        "dex": dex_path.name,
        "classes": len(app_img.classes),
        "added_classes_verified": len(injected & app_img.classes.keys()),
        "type_references_verified": checked_types,
        "type_access_checks": access_checked_types,
        "advisory_type_access": len(advisory_type_access),
        "advisory_type_access_details": advisory_type_access[:32],
        "resolved_fields": resolved_fields,
        "unresolved_fields": unresolved_fields,
        "resolved_methods": resolved_methods,
        "unresolved_methods": unresolved_methods,
        "patched_methods_verified": patched_methods_verified,
        "edited_methods_supplied": sum(len(v) for v in (edited_methods or {}).values()),
        "new_unresolved": len(new_unresolved_details),
        "new_unresolved_details": new_unresolved_details[:32],
        "danpung_or_patched_unresolved": len(danpung_or_patched_unresolved),
        "danpung_or_patched_unresolved_details": danpung_or_patched_unresolved[:32],
        "violations": violations,
        "pass": (
            len(violations) == 0
            and len(new_unresolved_details) == 0
            and len(danpung_or_patched_unresolved) == 0
        ),
    }

    if fail_on_error and not receipt["pass"]:
        parts = []
        if violations:
            parts.append(f"violations={len(violations)} (first: {violations[0]})")
        if new_unresolved_details:
            parts.append(f"new_unresolved={len(new_unresolved_details)} (first: {new_unresolved_details[0]})")
        if danpung_or_patched_unresolved:
            parts.append(
                f"danpung_or_patched_unresolved={len(danpung_or_patched_unresolved)} "
                f"(first: {danpung_or_patched_unresolved[0]})"
            )
        raise RuntimeError(f"dalvik_verify failed on {dex_path.name}: " + "; ".join(parts))

    return receipt


# 개별 검사에 JNI 산출물을 지정하지 않으면 빈 명세도 최종 DEX와 대조한다.
REGISTER_NATIVES_BY_APP: dict[str, dict] = {}
_BINDER_ROW = ("Lkr/danpung/dclimate/DClimateProtocol;", "nativeExchange", "(II[I[BJJ)J")
_DELETE_ROW = ("Lcom/android/settings2/bluetooth/DanpungProjectionDelete;", "nativeDelete", "(IIIIIJJ)I")
JNI_DSOS_BY_APP = {
    "HKMC_BtSettings": ("libDWireless.so",),
    "PhoneProjection": ("libDWireless.so",),
    "HKMC_GPM": ("libDLanes.so", "libDAA.so", "libDWireless.so"),
    "HKMC_DiPO": ("libDLanes.so", "libDCarPlay.so", "libDWireless.so"),
    "HKMC_Navi_ExSL": ("libDLanes.so",),
    "Iap2ServerApp": ("libDCarPlay.so", "libDWireless.so"),
}
_PRIMARY_TBT_ROW = ("Lkr/danpung/dnative/DCarPlayBridge;", "nativePrimaryTbt", "(IIIIIIIII)I")
_W3_CARPLAY_ROWS = {
    ("Lkr/danpung/dnative/DCarPlayBridge;", name, proto) for name, proto in (
        ("nativeAbiVersion", "()I"), ("nativeOpen", "(I)I"), ("nativeSend", "(II[BI)I"),
        ("nativeRecv", "(II[BI)I"), ("nativeClose", "(I)V"),
    )
}


def jni_specs_by_app(elfs: dict) -> dict[str, dict]:
    """해당 빌드가 배포한 ELF만 각 소유 앱의 RegisterNatives 입력으로 사용한다."""
    specs = {app: {name: elfs[name] for name in names if name in elfs}
             for app, names in JNI_DSOS_BY_APP.items()}
    if "libDWireless.so" not in elfs:
        del specs["PhoneProjection"]
    # R1 and older packages use a generated mask without a BtSettings JNI
    # declaration. Only a table with the exact new row can claim that app.
    if ("libDWireless.so" not in elfs or _DELETE_ROW not in
            _jni_table("libDWireless.so", elfs["libDWireless.so"]).rows):
        del specs["HKMC_BtSettings"]
    # 같은 제품 버전의 이전 시험본도 실제 JNI 표를 기준으로 재검증한다.
    # W2는 DLanes만, W3는 DiPO 전용 CP 표, 이후 네이티브 TBT 전까지는 iAP2에도 DLanes가 있었다.
    cp = _jni_table("libDCarPlay.so", elfs["libDCarPlay.so"]) if "libDCarPlay.so" in elfs else None
    if cp and set(cp.rows) == _W3_CARPLAY_ROWS:
        del specs["Iap2ServerApp"]["libDCarPlay.so"]
    if "libDLanes.so" in elfs and (not cp or _PRIMARY_TBT_ROW not in cp.rows):
        specs["Iap2ServerApp"]["libDLanes.so"] = elfs["libDLanes.so"]
    return specs

# libD*.so `.rodata` 자동 서명 표(DPJNI01). 리틀엔디언이며 포인터가 없어 재배치가 필요 없다.
#   +0  8 B  magic  b"DPJNI01\0"
#   +8  u32  count  행 수
#   +12 u32  size   뒤따르는 행 영역 바이트 수
#   +16 행 영역: count × (클래스 디스크립터 NUL, 메서드 이름 NUL, JNI 원형 NUL), UTF-8
# 표 시작은 4바이트 정렬이며 ELF32 ARM ET_DYN의 SHF_ALLOC 읽기 전용 `.rodata`/`.rodata.*` 구역
# 하나에 정확히 한 번 들어 있어야 한다. 클래스는 DEX 디스크립터(`Lkr/danpung/dnative/X;`)다.
DPJNI_MAGIC = b"DPJNI01\x00"
_DPJNI_HEADER = struct.Struct("<8sII")
_JNI_TYPE = r"\[*(?:[ZBSCIJFD]|L[^;\[.()<>]+;)"
_JNI_CLASS_RE = re.compile(r"L[^;\[.()<>]+;")
_JNI_NAME_RE = re.compile(r"[^\s/;\[\]().<>]+")
_JNI_PROTO_RE = re.compile(rf"\((?:{_JNI_TYPE})*\)(?:V|{_JNI_TYPE})")
_SHT_PROGBITS, _SHT_DYNSYM, _SHT_NOBITS = 1, 11, 8
_SHF_WRITE, _SHF_ALLOC, _SHF_EXECINSTR = 0x1, 0x2, 0x4


def _check_jni_row(source: str, row) -> tuple[str, str, str]:
    if (not isinstance(row, (list, tuple)) or len(row) != 3
            or not all(isinstance(s, str) and s for s in row)):
        raise ValueError(f"{source}: expected class, method, descriptor in RegisterNatives row")
    owner, name, proto = row
    if (not _JNI_CLASS_RE.fullmatch(owner) or not _JNI_NAME_RE.fullmatch(name)
            or not _JNI_PROTO_RE.fullmatch(proto)):
        raise ValueError(f"{source}: malformed RegisterNatives row {tuple(row)}")
    return owner, name, proto


def build_dpjni_table(rows) -> bytes:
    r"""`DPJNI01\0` `.rodata` 서명 테이블 바이트를 생성한다(d-native 방출기·시험 공통 포맷).

    바이너리 레이아웃(리틀엔디언, 포인터/재배치 없음):
      +0  (8 B)    magic  b"DPJNI01\0"
      +8  (u32 LE) count  등록 행 수
      +12 (u32 LE) size   행 페이로드 바이트 수 (count == 0이면 size == 0)
      +16 (size B) rows   count × (class_desc\0, method_name\0, jni_proto\0), UTF-8

    각 행은 `_check_jni_row`로 문법을 검증한다(`class_desc`는 `L...;` DEX 디스크립터,
    `method_name`은 공백·구분자 없는 이름, `jni_proto`는 `(<params>)<ret>` JNI 원형).
    생성된 표는 `ELF32` ARM `ET_DYN`의 `SHF_ALLOC` 읽기 전용 `.rodata`/`.rodata.*` 구역에
    4바이트 정렬로 단일 배치해야 하며 `.dynsym`의 암묵 `Java_*` 공개 심볼은 금지된다.
    """
    payload = bytearray()
    checked = [_check_jni_row("DPJNI01", row) for row in rows]
    for row in checked:
        for text in row:
            payload += text.encode("utf-8") + b"\x00"
    return _DPJNI_HEADER.pack(DPJNI_MAGIC, len(checked), len(payload)) + bytes(payload)


def _elf32_sections(elf: bytes, source: str) -> list[dict]:
    if len(elf) < 52 or elf[:4] != b"\x7fELF" or elf[4] != 1 or elf[5] != 1:
        raise ValueError(f"{source}: ELF32 little-endian image required")
    e_type, e_machine = struct.unpack_from("<HH", elf, 16)
    shoff, = struct.unpack_from("<I", elf, 32)
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", elf, 46)
    if e_type != 3 or e_machine != 40:
        raise ValueError(f"{source}: ARM shared object (ET_DYN, EM_ARM) required")
    if not shoff or shentsize != 40 or not shnum or shstrndx >= shnum or shoff + 40 * shnum > len(elf):
        raise ValueError(f"{source}: section headers required to read .rodata")
    sections = []
    for i in range(shnum):
        name, kind, flags, addr, offset, size, link, _info, _align, entsize = struct.unpack_from(
            "<10I", elf, shoff + 40 * i)
        if kind != _SHT_NOBITS and offset + size > len(elf):
            raise ValueError(f"{source}: section {i} exceeds file size")
        sections.append({"name_off": name, "type": kind, "flags": flags, "addr": addr,
                         "offset": offset, "size": size, "link": link, "entsize": entsize})
    strtab = sections[shstrndx]
    names = elf[strtab["offset"]:strtab["offset"] + strtab["size"]]
    for sec in sections:
        end = names.find(b"\x00", sec["name_off"])
        if sec["name_off"] >= len(names) or end < 0:
            raise ValueError(f"{source}: invalid section name offset")
        sec["name"] = names[sec["name_off"]:end].decode("ascii", errors="replace")
    return sections


def _read_dpjni(elf: bytes, sections: list[dict], source: str) -> list[tuple[str, str, str]]:
    found = []
    for sec in sections:
        if sec["type"] == _SHT_NOBITS or not sec["flags"] & _SHF_ALLOC:
            continue
        body = elf[sec["offset"]:sec["offset"] + sec["size"]]
        pos = body.find(DPJNI_MAGIC)
        while pos >= 0:
            found.append((sec, pos))
            pos = body.find(DPJNI_MAGIC, pos + 1)
    if not found:
        raise ValueError(f"{source}: DPJNI01 table not found")
    outside = [sec["name"] for sec, _ in found
               if not (sec["type"] == _SHT_PROGBITS and not sec["flags"] & (_SHF_WRITE | _SHF_EXECINSTR)
                       and (sec["name"] == ".rodata" or sec["name"].startswith(".rodata.")))]
    if outside:
        raise ValueError(f"{source}: DPJNI01 table outside read-only .rodata: {sorted(set(outside))}")
    if len(found) != 1:
        raise ValueError(f"{source}: {len(found)} DPJNI01 tables found, exactly one required")
    sec, pos = found[0]
    if (sec["addr"] + pos) % 4:
        raise ValueError(f"{source}: DPJNI01 table is not 4-byte aligned")
    body = elf[sec["offset"]:sec["offset"] + sec["size"]]
    if pos + _DPJNI_HEADER.size > len(body):
        raise ValueError(f"{source}: truncated DPJNI01 header")
    _magic, count, size = _DPJNI_HEADER.unpack_from(body, pos)
    start = pos + _DPJNI_HEADER.size
    payload = body[start:start + size]
    if len(payload) != size:
        raise ValueError(f"{source}: truncated DPJNI01 rows")
    if (size == 0) != (count == 0) or (size and payload[-1:] != b"\x00"):
        raise ValueError(f"{source}: DPJNI01 rows must be NUL-terminated")
    fields = payload[:-1].split(b"\x00") if size else []
    if len(fields) != 3 * count:
        raise ValueError(f"{source}: DPJNI01 count {count} does not match {len(fields)} strings")
    try:
        texts = [f.decode("utf-8") for f in fields]
    except UnicodeDecodeError as exc:
        raise ValueError(f"{source}: DPJNI01 row is not UTF-8") from exc
    return [_check_jni_row(source, texts[i:i + 3]) for i in range(0, len(texts), 3)]


def _implicit_jni_exports(elf: bytes, sections: list[dict]) -> list[str]:
    """`.dynsym`이 정의·공개하는 Java_* 심볼. 포터 개명 시 깨지는 암묵 바인딩이다."""
    exports = []
    for sec in sections:
        if sec["type"] != _SHT_DYNSYM or sec["entsize"] != 16 or sec["link"] >= len(sections):
            continue
        strtab = sections[sec["link"]]
        names = elf[strtab["offset"]:strtab["offset"] + strtab["size"]]
        for off in range(sec["offset"], sec["offset"] + sec["size"] - 15, 16):
            name_off, _value, _size, info, _other, shndx = struct.unpack_from("<IIIBBH", elf, off)
            end = names.find(b"\x00", name_off)
            if shndx == 0 or (info >> 4) not in (1, 2) or name_off >= len(names) or end < 0:
                continue
            name = names[name_off:end].decode("utf-8", errors="replace")
            if name.startswith("Java_"):
                exports.append(name)
    return sorted(exports)


def read_dpjni_table(elf: bytes | os.PathLike, source: str = "<elf>") -> list[tuple[str, str, str]]:
    r"""`libD*.so` ELF의 `.rodata`에서 `DPJNI01\0` 서명 테이블을 직접 파싱·검증해 반환한다.

    검증 규칙:
      - `ELF32` 리틀엔디언 `ET_DYN`(`e_type=3`) `EM_ARM`(`e_machine=40`) 및 유효한 섹션 헤더 필수.
      - 모든 `SHF_ALLOC` 비-`SHT_NOBITS` 구역 중 `b"DPJNI01\0"`은 정확히 한 번만 존재해야 하며,
        소속 구역은 `SHT_PROGBITS` + `SHF_ALLOC`이면서 `SHF_WRITE`/`SHF_EXECINSTR`가 없는
        읽기 전용 `.rodata` 또는 `.rodata.*`여야 한다.
      - 시작 주소 `(sh_addr + offset_in_section) % 4 == 0` 4바이트 정렬 필수.
      - `+0` 8 B `b"DPJNI01\0"`, `+8` `u32` LE `count`, `+12` `u32` LE `size`,
        `+16` `count × (class_desc\0, method_name\0, jni_proto\0)` UTF-8 페이로드와
        `(size == 0) == (count == 0)` 및 행별 DEX/JNI 서명 문법을 강제한다.
    (`.dynsym` 내 공개 `Java_*` 암묵 심볼 금지는 `verify_jni_bindings`에서 함께 검사한다.)
    """
    data = bytes(elf) if isinstance(elf, (bytes, bytearray)) else Path(elf).read_bytes()
    return _read_dpjni(data, _elf32_sections(data, source), source)


def _native_keys(image: DexImage) -> set[tuple[str, str, str]]:
    return {(owner, method.name, method.proto_desc) for owner, cls in image.classes.items()
            for method in cls.methods.values() if method.access_flags & ACC_NATIVE}


def _canonical_owner(owner: str) -> str:
    return re.sub(r"\$nms[1-8];$", ";", owner)


def _canonical_jni(key):
    owner, name, proto = key
    return _canonical_owner(owner), name, proto


@dataclass(frozen=True)
class _JniTable:
    rows: tuple[tuple[str, str, str], ...]
    elf_sha256: str | None
    implicit_exports: tuple[str, ...]


def _jni_table(dso: str, spec) -> _JniTable:
    if not re.fullmatch(r"libD[\w-]+\.so", dso):
        raise ValueError(f"{dso}: explicit RegisterNatives specification required")
    if isinstance(spec, (bytes, bytearray, os.PathLike)):
        elf = bytes(spec) if isinstance(spec, (bytes, bytearray)) else Path(spec).read_bytes()
        sections = _elf32_sections(elf, dso)
        rows = _read_dpjni(elf, sections, dso)
        return _JniTable(tuple(_canonical_jni(r) for r in rows), hashlib.sha256(elf).hexdigest(),
                         tuple(_implicit_jni_exports(elf, sections)))
    if isinstance(spec, dict) and set(spec) == {"RegisterNatives"}:
        rows = spec["RegisterNatives"]
        if not isinstance(rows, (list, tuple)):
            raise ValueError(f"{dso}: invalid RegisterNatives table")
        return _JniTable(tuple(_canonical_jni(_check_jni_row(dso, r)) for r in rows), None, ())
    raise ValueError(f"{dso}: explicit RegisterNatives specification required")


def verify_jni_bindings(rebuilt_dex: Path | bytes, dso_specs_or_elfs: dict, *,
                        stock_dex: Path | bytes | None = None, fail_on_error: bool = True) -> dict:
    """최종 DEX의 native 선언과 앱별 명시적 등록표의 전단사를 확인한다.

    명세 값은 {"RegisterNatives": [[클래스, 이름, 원형], ...]} 사전 또는 libD*.so ELF(Path/bytes)다.
    ELF는 `.rodata`의 DPJNI01 표를 읽고, 공개된 Java_* 암묵 심볼은 위반으로 기록한다.
    필수 바인딩 대상은 dnative 전체, 모든 단풍 클래스, 명세에 지정된 클래스(클래스 전체 전단사),
    그리고 stock_dex가 주어지면 순정 대비 새로 생기거나 native로 바뀐 모든 ACC_NATIVE 메서드다.
    앱에 존재하는 등록 클래스의 native 선언은 전부 일치해야 한다. 순정 native 인수는
    `stock_native_overrides`에 기록한다. 다른 프로세스 전용 클래스의 행은 전체 앱 검사에서 확인한다.
    """
    tables = {dso: _jni_table(dso, spec) for dso, spec in dso_specs_or_elfs.items()}
    return _verify_jni_tables(rebuilt_dex, tables, stock_dex=stock_dex, fail_on_error=fail_on_error)


def _verify_jni_tables(rebuilt_dex, tables, *, stock_dex, fail_on_error, app_image: DexImage | None = None, stock_image: DexImage | None = None):
    if app_image is not None:
        image = app_image
    else:
        data = rebuilt_dex if isinstance(rebuilt_dex, bytes) else extract_dex_bytes(rebuilt_dex)
        image = DexImage(data, source="JNI DEX", verify_header=True)
    stock_natives = None
    if stock_image is not None:
        stock_natives = _native_keys(stock_image)
    elif stock_dex is not None:
        stock_data = stock_dex if isinstance(stock_dex, bytes) else extract_dex_bytes(stock_dex)
        stock_natives = _native_keys(DexImage(stock_data, source="JNI stock"))
    registrations: dict[tuple[str, str, str], str] = {}
    violations = []
    elf_sha256 = {}
    for dso, table in tables.items():
        violations.extend(f"implicit JNI export in {dso}: {name}" for name in table.implicit_exports)
        if table.elf_sha256:
            elf_sha256[dso] = table.elf_sha256
        for key in table.rows:
            if key in registrations:
                violations.append(f"duplicate registration in {registrations[key]} and {dso}: {key}")
            registrations[key] = dso

    explicit_owners = {owner for owner, _, _ in registrations}
    native = set()
    stock_overrides = set()
    danpung_native = set()
    new_native = set()
    for key in _native_keys(image):
        owner = key[0]
        # 다른 패키지의 명시적 브리지와 포터가 만든 충돌 사본도 범위에 포함한다.
        original = _canonical_owner(owner)
        if owner.startswith("Lkr/danpung/dnative/") or is_danpung_class(owner) or is_danpung_class(original):
            danpung_native.add(key)
        if stock_natives is not None and key not in stock_natives:
            new_native.add(key)
        if key in danpung_native or key in new_native or original in explicit_owners:
            native.add(key)
            if stock_natives is not None and key in stock_natives and _canonical_jni(key) in registrations:
                stock_overrides.add(key)
    # 한 정규 소유자를 두 런타임 클래스가 나눠 쓰면 한 번의 등록으로 둘 다 바인딩할 수 없다.
    owners = {}
    for owner, _, _ in sorted(native):
        owners.setdefault(_canonical_owner(owner), set()).add(owner)
    for aliases in owners.values():
        if len(aliases) > 1:
            violations.append("ambiguous ACC_NATIVE owners: " + ", ".join(sorted(aliases)))
    # 비-native 동명 충돌 클래스가 `$nms1..$nms8` 브리지와 공존하면 FindClass 순서에 따라 오바인딩될 수 있다.
    bridge_classes = {}
    for cls in sorted(image.classes):
        canon = _canonical_owner(cls)
        if canon in explicit_owners:
            bridge_classes.setdefault(canon, set()).add(cls)
    for aliases in bridge_classes.values():
        if len(aliases) > 1:
            violations.append("ambiguous JNI bridge classes: " + ", ".join(sorted(aliases)))
    for key in sorted(native):
        if _canonical_jni(key) not in registrations:
            owner, name, proto = key
            violations.append(f"missing RegisterNatives: {owner}->{name}{proto}")
    declarations = {_canonical_jni(key) for key in native}
    matched_owners, matched_registrations, unmatched_absent_owners = {}, {}, {}
    owner_dsos = {}
    for dso, table in tables.items():
        rows = set(table.rows)
        present = {key for key in rows if key[0] in bridge_classes}
        matched_owners[dso] = sorted({key[0] for key in present})
        if not matched_owners[dso]:
            violations.append(f"no matching JNI bridge owner in DEX for {dso}")
        for owner in matched_owners[dso]:
            if owner in owner_dsos:
                violations.append(f"JNI owner split across {owner_dsos[owner]} and {dso}: {owner}")
            owner_dsos[owner] = dso
        unmatched_absent_owners[dso] = sorted(rows - present)
        for owner, name, proto in sorted(present - declarations):
            violations.append(f"no matching ACC_NATIVE declaration: {owner}->{name}{proto}")
        matched_registrations[dso] = sorted(present & declarations)
    overrides = sorted(f"{o}->{n}{p}" for o, n, p in stock_overrides)
    if violations and fail_on_error:
        raise RuntimeError("JNI binding mismatch: " + "; ".join(violations))
    return {"pass": not violations, "native_methods": len(native), "registrations": len(registrations),
            "danpung_native_methods": len(danpung_native), "new_native_methods": len(new_native),
            "stock_compared": stock_natives is not None, "stock_native_overrides": overrides,
            "elf_tables": sorted(elf_sha256), "elf_sha256": elf_sha256,
            "dsos": sorted(tables), "matched_owners": matched_owners,
            "matched_registrations": matched_registrations, "unmatched_absent_owners": unmatched_absent_owners,
            "violations": violations}


_STOCK_DEX_IMAGE_CACHE: dict[tuple[str, int, int], DexImage] = {}


def _cached_stock_image(stock_odex: Path) -> DexImage:
    resolved = stock_odex.resolve()
    st = resolved.stat()
    key = (str(resolved), st.st_size, st.st_mtime_ns)
    img = _STOCK_DEX_IMAGE_CACHE.get(key)
    if img is None:
        img = DexImage(extract_dex_bytes(resolved), source=resolved.name)
        _STOCK_DEX_IMAGE_CACHE[key] = img
    return img


def _verify_app_reports(dex_map, stock_dir, edited_methods_by_app, tables_by_app, fail_on_error):
    pool = build_framework_pool(stock_dir / "framework")
    reports = {}
    for app, dex_path in dex_map.items():
        stock_odex = stock_dir / "app" / f"{app}.odex"
        app_img = DexImage(extract_dex_bytes(dex_path), source=dex_path.name, verify_header=True)
        stock_img = _cached_stock_image(stock_odex)
        rep = verify_dex(dex_path, pool, stock_odex_path=stock_odex,
                         edited_methods=(edited_methods_by_app or {}).get(app), fail_on_error=fail_on_error,
                         app_image=app_img, stock_image=stock_img)
        jni = _verify_jni_tables(dex_path, tables_by_app.get(app, {}), stock_dex=stock_odex,
                                 fail_on_error=fail_on_error, app_image=app_img, stock_image=stock_img)
        shared = tables_by_app.get(app, {}).get("libDCarPlay.so")
        if shared and set(shared.rows) != _W3_CARPLAY_ROWS:
            owner = {"HKMC_DiPO": "DCarPlayBridge", "Iap2ServerApp": "DIap2Bridge"}.get(app)
            if owner and jni["matched_owners"]["libDCarPlay.so"] != [f"Lkr/danpung/dnative/{owner};"]:
                message = f"{app}: wrong libDCarPlay.so process owner"
                if fail_on_error:
                    raise RuntimeError(message)
                jni["pass"] = False
                jni["violations"].append(message)
        wireless = tables_by_app.get(app, {}).get("libDWireless.so")
        if wireless and _DELETE_ROW in wireless.rows:
            owner = _DELETE_ROW[0] if app == "HKMC_BtSettings" else "Lkr/danpung/usbexisting/WirelessPolicy;"
            if jni["matched_owners"].get("libDWireless.so") != [owner]:
                message = f"{app}: wrong libDWireless.so process owner"
                if fail_on_error:
                    raise RuntimeError(message)
                jni["pass"] = False
                jni["violations"].append(message)
        rep["jni_bindings"] = jni
        rep["pass"] = rep["pass"] and jni["pass"]
        reports[app] = rep
    return {"pass": all(rep["pass"] for rep in reports.values()), "framework_classes": len(pool.classes),
            "apps": reports}


def verify_app_subset(
    dex_map: dict[str, Path],
    stock_dir: Path,
    *,
    edited_methods_by_app: dict[str, dict[str, set[str]]] | None = None,
    jni_specs_by_app: dict[str, dict] | None = None,
    fail_on_error: bool = True,
) -> dict:
    """포팅 중간 산출물의 앱별 DEX·JNI 계약을 검사한다. 전체 등록표 소비는 최종 7앱에서 검사한다."""
    specs = REGISTER_NATIVES_BY_APP if jni_specs_by_app is None else jni_specs_by_app
    tables = {app: {dso: _jni_table(dso, spec) for dso, spec in specs.get(app, {}).items()} for app in dex_map}
    return _verify_app_reports(dex_map, stock_dir, edited_methods_by_app, tables, fail_on_error)


def _verify_climate_binder(path: Path, table: _JniTable) -> dict:
    """The standalone JAR, never an app, owns the DCB1 native method."""
    if path is None or not path.is_file():
        raise ValueError("missing DClimateBinder.jar")
    with zipfile.ZipFile(path) as jar:
        if jar.namelist() != ["classes.dex"]:
            raise ValueError("unexpected DClimateBinder.jar members")
        data = jar.read("classes.dex")
    image = DexImage(data, source=path.name, verify_header=True)
    if (_native_keys(image) != {_BINDER_ROW} or
            any(not c.startswith("Lkr/danpung/dclimate/") for c in image.classes)):
        raise ValueError("wrong DClimateBinder.jar process owner")
    owner, name, sig = _BINDER_ROW
    entry = image.classes[owner].methods[name, sig]
    flags = ACC_NATIVE | ACC_PRIVATE | ACC_STATIC
    if entry.access_flags & flags != flags:
        raise ValueError("invalid DCB1 native method flags")
    report = _verify_jni_tables(data, {"libDWireless.so": table}, stock_dex=None,
                                app_image=image, fail_on_error=True)
    if report["matched_registrations"]["libDWireless.so"] != [_BINDER_ROW]:
        raise ValueError("wrong DCB1 registration")
    report.update({"jar_sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                   "dex_sha256": hashlib.sha256(data).hexdigest()})
    return report


def verify_all_apps(
    dex_map: dict[str, Path],
    stock_dir: Path,
    *,
    edited_methods_by_app: dict[str, dict[str, set[str]]] | None = None,
    jni_specs_by_app: dict[str, dict] | None = None,
    climate_binder: Path | None = None,
    fail_on_error: bool = True,
) -> dict:
    """Verify all 7 final DEXes and the process-local Binder binding when present."""
    specs = REGISTER_NATIVES_BY_APP if jni_specs_by_app is None else jni_specs_by_app
    tables_by_app = {}
    expected, claimed = set(), set()
    shared_rows, shared_digests = {}, {}
    shared_violations = []
    for app, app_specs in specs.items():
        tables_by_app[app] = {}
        for dso, spec in app_specs.items():
            table = _jni_table(dso, spec)
            tables_by_app[app][dso] = table
            expected.update((dso, *row) for row in table.rows)
            rows = tuple(sorted(table.rows))
            if (shared_rows.setdefault(dso, rows) != rows
                    or (table.elf_sha256 and shared_digests.setdefault(dso, table.elf_sha256) != table.elf_sha256)):
                shared_violations.append(f"different JNI tables or ELF bytes assigned for {dso} in {app}")
    report = _verify_app_reports(dex_map, stock_dir, edited_methods_by_app, tables_by_app, fail_on_error)
    for rep in report["apps"].values():
        for dso, rows in rep["jni_bindings"]["matched_registrations"].items():
            claimed.update((dso, *row) for row in rows)
    binder = ("libDWireless.so", *_BINDER_ROW)
    if binder in expected:
        if binder in claimed:
            shared_violations.append("DCB1 registration claimed by an app")
        try:
            table = next(t[binder[0]] for t in tables_by_app.values() if binder[0] in t)
            report["climate_binder"] = _verify_climate_binder(climate_binder, table)
        except (ValueError, OSError, RuntimeError, zipfile.BadZipFile) as exc:
            shared_violations.append(f"DClimateBinder.jar: {exc}")
        else:
            claimed.add(binder)
    unclaimed = sorted(expected - claimed)
    if unclaimed:
        shared_violations.append(f"unclaimed JNI registrations: {unclaimed}")
    if shared_violations and fail_on_error:
        raise RuntimeError("JNI binding mismatch: " + "; ".join(shared_violations))
    report.update({"pass": report["pass"] and not shared_violations, "unclaimed_registrations": unclaimed,
                   "jni_violations": shared_violations})
    return report


def main() -> None:
    import argparse
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--framework", type=Path, required=True, help="/system/framework directory")
    ap.add_argument("--dex", type=Path, required=True, help="Final unoptimized DEX035 file")
    ap.add_argument("--stock-odex", type=Path, default=None, help="Optional stock .odex for new_unresolved baseline")
    ap.add_argument("--app", choices=sorted(_APP_LIBRARIES), help="App library allowlist for a renamed DEX")
    ap.add_argument("--edited-methods", type=Path, default=None, metavar="JSON",
                    help="Patched-method map {\"Lpkg/Cls;\": [\"name(args)ret\", ...]} (e.g. porter diff). "
                         "Stock ODEX code is quickened, so body edits cannot be inferred from it")
    ap.add_argument("--jni", action="append", default=[], metavar="libDX.so=PATH",
                    help="libD*.so ELF whose .rodata DPJNI01 table must biject with the DEX natives")
    ap.add_argument("--no-fail", action="store_true", help="Print JSON report without non-zero exit")
    args = ap.parse_args()

    elfs = {}
    for item in args.jni:
        name, sep, path = item.partition("=")
        if not sep or not path:
            raise ValueError(f"--jni expects libDX.so=PATH: {item}")
        elfs[name] = Path(path)
    edited = None
    if args.edited_methods is not None:
        raw = json.loads(args.edited_methods.read_text(encoding="utf-8"))
        if not isinstance(raw, dict) or not all(
                isinstance(k, str) and k.startswith("L") and k.endswith(";") and isinstance(v, list)
                and all(isinstance(m, str) and "(" in m for m in v) for k, v in raw.items()):
            raise ValueError(f"{args.edited_methods}: expected {{class descriptor: [method signature, ...]}}")
        edited = {k: set(v) for k, v in raw.items()}
    pool = build_framework_pool(args.framework)
    rep = verify_dex(args.dex, pool, stock_odex_path=args.stock_odex, app_name=args.app,
                     edited_methods=edited, fail_on_error=not args.no_fail)
    rep["jni_bindings"] = verify_jni_bindings(args.dex, elfs, stock_dex=args.stock_odex,
                                              fail_on_error=not args.no_fail)
    rep["pass"] = rep["pass"] and rep["jni_bindings"]["pass"]
    print(json.dumps(rep, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError) as exc:
        sys.exit(f"dalvik_verify: {exc}")
