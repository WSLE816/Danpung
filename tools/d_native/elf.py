# SPDX-License-Identifier: GPL-3.0-or-later
"""ARM ELF32의 실제 적재 헤더·동적 심볼·명령 섹션을 검사한다."""
import struct


FORBIDDEN = {"realloc", "epoll_create1", "accept4", "dup3", "getrandom", "stat64",
             "mmap64", "__errno_location", "__aeabi_read_tp", "d_unreachable_panic"}
PT_LOAD, PT_DYNAMIC, PT_TLS = 1, 2, 7
PT_GNU_STACK, PT_GNU_RELRO = 0x6474e551, 0x6474e552
PF_R, PF_W, PF_X = 4, 2, 1
PAGE = 4096
STT_FUNC = 2
# ARMv7 SMP 메모리 배리어(dmb ish): Thumb-2 (0xf3bf, 0x8f5b) 2B 정렬, ARM 0xf57ff05b 4B 정렬.
THUMB2_DMB_ISH = (0xf3bf, 0x8f5b)
ARM_DMB_ISH = 0xf57ff05b
THUMB2_DMB_ISH_BYTES = struct.pack("<HH", *THUMB2_DMB_ISH)
ARM_DMB_ISH_BYTES = struct.pack("<I", ARM_DMB_ISH)
# build-d-native.py --verify 대상 중 d-kitkat-rt SMP 배리어를 실제 인스턴스화하는 .so
DEFAULT_DMB_TARGETS = {"libDGuest.so": ("dp_check_bind",)}
# 단풍이 관리하는 파일 크기 예산. 기기의 로딩 제한이나 상주 메모리 크기와 별개다.
# 1.0.5-r7은 DCore의 여유 공간 중 24 KiB를 AA의 미디어·센서 처리에 재배분한다.
# 개별 합계는 2,124 KiB로 고정하고 실제 동봉 파일은 이보다 28 KiB 더 작게 제한한다.
JNI_SIZE_LIMITS = {
    "libDLanes.so": 96 * 1024,
    "libDCarPlay.so": 244 * 1024,
    "libDAA.so": 144 * 1024,
    "libDWireless.so": 160 * 1024,
}
MAX_DCORE_BYTES = 1_480 * 1024
PRODUCT_SIZE_LIMITS = {**JNI_SIZE_LIMITS, "bin/DCore": MAX_DCORE_BYTES}
MAX_PRODUCT_BYTES = 2_096 * 1024
LANES_BRIDGE = "Lkr/danpung/dnative/DLanesBridge;"
LANES_JNI = [(LANES_BRIDGE, method, proto) for method, proto in (
    ("nativeAbiVersion", "()I"),
    ("nativeFrames", "(I[B[B[IIIII)I"),
    ("nativeTiming", "(II[B[IIJJ)I"),
    ("nativeEncodeCpFrame", "([B[I[I[I[I)I"),
    ("nativeCpJunction", "([I[I)I"),
    ("nativeCpAngles", "(II[I[I[I)Z"),
    ("nativeGuidance", "(I[IJJ)I"),
)]
JNI_ROWS = {
    "libDLanes.so": LANES_JNI,
    "libDWireless.so": [
        ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeDecide", "(IIIIIJJ)I"),
        ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeEvaluate", "(IIII[IJJ)J"),
        ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeFields", "(IIII[C)[B"),
        ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativePacket", "(IIII[B)[B"),
        ("Lcom/android/settings2/bluetooth/DanpungProjectionDelete;", "nativeDelete", "(IIIIIJJ)I"),
        ("Lkr/danpung/dclimate/DClimateProtocol;", "nativeExchange", "(II[I[BJJ)J"),
    ],
    # HKMC_DiPO(DCarPlayBridge 25행)와 Iap2ServerApp(DIap2Bridge 3행)이 한 표를 공유한다.
    "libDCarPlay.so": [("Lkr/danpung/dnative/DCarPlayBridge;", method, proto) for method, proto in (
        ("nativeAbiVersion", "()I"), ("nativeOpen", "(I)I"), ("nativeSend", "(II[BI)I"),
        ("nativeRecv", "(II[BI)I"), ("nativeClose", "(I)V"), ("nativeBindCarPlayCore", "()I"),
        ("nativeUnbindCarPlayCore", "()V"), ("nativeSyncCarPlayPolicy", "([B)I"),
        ("nativeTakeStreamKey", "(I[B)I"),
        ("nativeStreamCipherInit", "(I[B)I"),
        ("nativeStreamSeal", "(I[BII[BI)I"),
        ("nativeStreamOpen", "(I[BII[BI)I"),
        ("nativeUiSyncStep", "(I[BII[B)I"),
        ("nativePrimaryTbt", "(IIIIIIIII)I"),
        ("nativeDisplayFlags", "()I"), ("nativeProjectionWidth", "(IIII)I"),
        ("nativePanelEvent", "(II)I"), ("nativeDemoArchive", "(I[B)I"),
        ("nativeClimateLayout", "([BII)I"),
        ("nativeOpackDecode", "([B[I)[I"),
        ("nativeOpackEncode", "([I[B)[B"),
        ("nativeVehicle", "(IIII[IJJ)I"),
        ("nativeClimateFrame", "(I[I[BJ)I"),
        ("nativeVehicleFrame", "(I[BII[IJ)I"),
        ("nativeOpackView", "(I[I[B)[B"),
    )] + [("Lkr/danpung/dnative/DIap2Bridge;", method, proto) for method, proto in (
        ("nativeAbiVersion", "()I"), ("nativeBindIap2Session", "()I"), ("nativeUnbindIap2Session", "()V"),
    )],
    "libDAA.so": [("Lkr/danpung/dnative/DAaBridge;", method, proto) for method, proto in (
        ("nativeAbiVersion", "()I"), ("nativeSinkCounts", "()J"), ("nativeBindAutoReceiver", "()I"),
        ("nativeClimateExchange", "(III[I)Z"),
        ("nativePrimaryTbt", "(IIIIIIIII)I"),
        ("nativeTurnCorrection", "(III)I"),
        ("nativeControlDescription", "(I[IIII)[B"),
        ("nativeControlReply", "(I[B[I[II)[B"),
        ("nativeControlEvent", "([BIIIII)[B"),
        ("nativeControlListen", "([B[I[I)[B"),
        ("nativeControlSnapshot", "(I[IIII[I)I"),
        ("nativeControlSet", "([B[III[I)Z"),
        ("nativeControlLayout", "([BI)[I"),
        ("nativeControlInfo", "([I)[I"),
        ("nativeNavShape", "(I[B)[I"),
        ("nativeControlSession", "([I[II[I)[B"),
        ("nativeRouteDelta", "(IIIIIIII)I"), ("nativeNearTurn", "(IIIIII)I"),
        ("nativeControlChanges", "([I[IIIII[I)I"),
        ("nativeRouteFilter", "([I)I"),
        ("nativeControlWork", "(IIIIIJJ[II[I)I"), ("nativeControlRefresh", "(IIIIJ[I)I"),
        ("nativeRouteLane", "([I)I"),
        ("nativeNavigationImage", "(I[B)[I"),
        ("nativeProjection", "(I[I[BJJ)I"),
        ("nativeRouteChunk", "([I[BLjava/lang/String;J)I"),
    )],
}


def _scan_dmb_ish(code, base_va, mode=None):
    require(mode in (None, "thumb2", "arm"), f"알 수 없는 ARM 명령 모드: {mode!r}")
    hits = []
    if mode in (None, "thumb2"):
        pos = 0
        while True:
            pos = code.find(THUMB2_DMB_ISH_BYTES, pos)
            if pos < 0:
                break
            if (base_va + pos) % 2 == 0:
                hits.append(("thumb2", base_va + pos))
            pos += 1
    if mode in (None, "arm"):
        pos = 0
        while True:
            pos = code.find(ARM_DMB_ISH_BYTES, pos)
            if pos < 0:
                break
            if (base_va + pos) % 4 == 0:
                hits.append(("arm", base_va + pos))
            pos += 1
    hits.sort(key=lambda item: (item[1], item[0]))
    return hits


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_product_size(name: str, size: int) -> None:
    """빌드·재사용·소스 재현에서 동일한 파일 길이 제한을 적용한다."""
    require(name in PRODUCT_SIZE_LIMITS, f"G-ELF6 크기 예산 미등록 {name}")
    limit = PRODUCT_SIZE_LIMITS[name]
    require(0 < size <= limit, f"G-ELF6 {name} {limit:,} B 상한 (실측 {size:,} B)")


def check_product_total(sizes: dict[str, int]) -> int:
    """개별 상한과 전체 제한을 독립 검사한다. 시험용 libDGuest.so는 출고 파일이 아니다."""
    require(sizes.keys() == PRODUCT_SIZE_LIMITS.keys(), "G-ELF6 제품 목록 누락 또는 초과")
    for name, size in sizes.items():
        check_product_size(name, size)
    total = sum(sizes.values())
    require(total <= MAX_PRODUCT_BYTES,
            f"G-ELF6 합계 {MAX_PRODUCT_BYTES:,} B 상한 (실측 {total:,} B)")
    return total


def inside(start, length, base, span):
    return base <= start and start + length <= base + span


class ArmElf:
    def __init__(self, path):
        self.path = path
        self.data = path.read_bytes()
        require(len(self.data) >= 52 and self.data[:7] == b"\x7fELF\x01\x01\x01",
                f"{path.name}: ELF32 LE")
        (self.kind, machine, version, _, phoff, shoff, flags, ehsize, phsize, phnum,
         shsize, shnum, names) = struct.unpack_from("<HH5I6H", self.data, 16)
        require(machine == 40 and flags >> 24 == 5 and not flags & 0x400, "ARM soft-float EABI5")
        require(version == 1 and ehsize == 52 and phsize == 32 and shsize == 40,
                "ELF 헤더 크기/버전")
        require(phnum and shnum and 0 < names < shnum, "ELF 헤더 개수")
        self.ph_end = phoff + phnum * phsize
        self.ph = list(struct.iter_unpack("<8I", self.content(phoff, phnum * phsize)))
        self.sh = list(struct.iter_unpack("<10I", self.content(shoff, shnum * shsize)))
        self.sections = {}
        for section in self.sh:
            if section[1] != 8:  # SHT_NOBITS
                self.content(section[4], section[5])
            name = self.string(names, section[0])
            require(not name or name not in self.sections, f"중복 ELF 섹션 {name}")
            self.sections[name] = section

    def content(self, offset, size):
        require(inside(offset, size, 0, len(self.data)), "잘린 ELF 섹션/헤더")
        return self.data[offset:offset + size]

    def string(self, index, offset):
        require(0 < index < len(self.sh), "문자열 테이블 번호")
        sec = self.sh[index]
        require(sec[1] == 3 and offset < sec[5], "문자열 테이블 범위")
        start = sec[4] + offset
        end = self.data.find(b"\0", start, sec[4] + sec[5])
        require(end >= 0, "미종결 ELF 문자열")
        return self.data[start:end].decode("ascii")

    def section(self, name, kind):
        section = self.sections.get(name)
        require(section is not None and section[1] == kind, f"{name} ELF 섹션 누락/형식")
        return section

    def dynamic(self):
        section = self.section(".dynamic", 6)
        segments = [p for p in self.ph if p[0] == PT_DYNAMIC]
        require(len(segments) == 1 and segments[0][1:3] == (section[4], section[3])
                and segments[0][4] == section[5], "PT_DYNAMIC과 .dynamic 불일치")
        require(section[9] == 8 and section[5] % 8 == 0, "Elf32_Dyn 크기")
        tags = {}
        for tag, value in struct.iter_unpack("<II", self.content(section[4], section[5])):
            if tag == 0:
                break
            tags.setdefault(tag, []).append(value)
        else:
            raise ValueError("DT_NULL 누락")
        return tags, lambda i: self.string(section[6], i)

    def undefined(self):
        dyn = self.section(".dynsym", 11)
        require(dyn[9] == 16 and dyn[5] >= 16 and dyn[5] % 16 == 0, "Elf32_Sym 크기")
        symbols = {}
        for i, sym in enumerate(struct.iter_unpack("<IIIBBH", self.content(dyn[4], dyn[5]))):
            name, _, _, info, _, section_index = sym
            if i == 0:
                require(not any(sym), "STN_UNDEF")
            elif section_index == 0:
                text = self.string(dyn[6], name)
                require(text and text not in symbols, "빈/중복 UND 심볼")
                symbols[text] = info & 15
        return symbols

    def verify_loads(self):
        loads = [p for p in self.ph if p[0] == PT_LOAD]
        require(loads and loads[0][1] == 0 and loads[0][6] == PF_R | PF_X
                and loads[0][4] >= self.ph_end, "--no-rosegment: RX 헤더 적재")
        for _, off, va, _, filesz, memsz, flags, align in loads:
            self.content(off, filesz)
            require(filesz <= memsz and va + memsz <= 1 << 32, "PT_LOAD 크기")
            require(align >= PAGE and align & (align - 1) == 0
                    and (va - off) % align == 0, "PT_LOAD 정렬")
            require(flags in (PF_R | PF_X, PF_R | PF_W), "W^X/--no-rosegment")
        for rx in (p for p in loads if p[6] & PF_X):
            for rw in (p for p in loads if p[6] & PF_W):
                # KitKat은 4 KiB 단위로 매핑한다. 바이트 단위 비중첩만으로는 부족하다.
                require((rx[2] + rx[5] + PAGE - 1) // PAGE <= rw[2] // PAGE
                        or (rw[2] + rw[5] + PAGE - 1) // PAGE <= rx[2] // PAGE, "W^X 페이지 중첩")
        for p in (p for p in self.ph if p[0] == PT_GNU_RELRO):
            # LLD의 p_memsz는 페이지 끝까지 반올림될 수 있다.
            require(any(load[6] == PF_R | PF_W and inside(p[1], p[4], load[1], load[4])
                        and p[1] - load[1] == p[2] - load[2] and p[4] <= p[5]
                        and p[2] + p[5] <= (load[2] + load[5] + PAGE - 1) // PAGE * PAGE
                        for load in loads), "PT_GNU_RELRO 범위")
        for section in self.sh:
            _, kind, flags, addr, offset, size, *_ = section
            if not flags & 2 or not size:  # SHF_ALLOC
                continue
            require(any(inside(addr, size, p[2], p[5])
                        and (kind == 8 or (inside(offset, size, p[1], p[4])
                                           and addr - p[2] == offset - p[1]))
                        and (not flags & 4 or p[6] & PF_X)
                        and (not flags & 1 or p[6] & PF_W)
                        for p in loads), "적재 섹션의 파일/VA/권한 불일치")
        require(not any(p[0] == PT_TLS for p in self.ph), "PT_TLS")
        stacks = [p for p in self.ph if p[0] == PT_GNU_STACK]
        require(len(stacks) == 1 and not stacks[0][6] & PF_X, "PT_GNU_STACK")

    def verify_tables(self, tags):
        dynstr = self.section(".dynstr", 3)
        dynsym = self.section(".dynsym", 11)
        sysv_hash = self.section(".hash", 5)
        require(self.kind == 3 and 0x6ffffef5 not in tags, "ET_DYN/SysV hash")
        for tag, value in [(4, sysv_hash[3]), (5, dynstr[3]), (6, dynsym[3]),
                           (10, dynstr[5]), (11, 16)]:
            require(tags.get(tag) == [value], f"동적 테이블 DT_{tag} 불일치")
        dynamic = self.section(".dynamic", 6)
        for section in (dynamic, dynsym, dynstr, sysv_hash):
            require(section[2] & 2, "동적 테이블 SHF_ALLOC")
        require(all(0 < s[6] < len(self.sh) for s in (dynamic, dynsym, sysv_hash))
                and self.sh[dynamic[6]] == dynstr and self.sh[dynsym[6]] == dynstr
                and self.sh[sysv_hash[6]] == dynsym,
                "동적 테이블 sh_link 불일치")
        raw = self.content(sysv_hash[4], sysv_hash[5])
        require(len(raw) >= 8 and len(raw) % 4 == 0, "잘린 DT_HASH")
        buckets, chains = struct.unpack_from("<II", raw)
        require(buckets and chains == dynsym[5] // 16
                and len(raw) == (2 + buckets + chains) * 4, "DT_HASH 버킷/체인 크기")
        require(all(i < chains for i, in struct.iter_unpack("<I", raw[8:])), "DT_HASH 심볼 범위")

    def executable_sections(self):
        executable = [s for s in self.sh if s[2] & 4 and s[5]]
        require(executable and all(s[1] == 1 and s[2] & 2 for s in executable),
                "실행 섹션 누락/형식")
        return executable

    def defined_functions(self):
        """정의된 STT_FUNC 심볼의 {이름: (addr, size, mode, shndx)}를 반환한다(.dynsym 우선, .symtab 보충)."""
        functions = {}
        for sec_name, sec_kind in ((".dynsym", 11), (".symtab", 2)):
            sec = self.sections.get(sec_name)
            if sec is None or sec[1] != sec_kind:
                continue
            require(sec[9] == 16 and sec[5] >= 16 and sec[5] % 16 == 0, "Elf32_Sym 크기")
            for i, sym in enumerate(struct.iter_unpack("<IIIBBH", self.content(sec[4], sec[5]))):
                name_off, value, size, info, _, shndx = sym
                if i == 0:
                    require(not any(sym), "STN_UNDEF")
                    continue
                if shndx == 0 or shndx >= len(self.sh) or (info & 15) != STT_FUNC or not size:
                    continue
                text = self.string(sec[6], name_off)
                if text and text not in functions:
                    mode = "thumb2" if value & 1 else "arm"
                    functions[text] = (value & ~1, size, mode, shndx)
        return functions

    def find_dmb_ish(self, *, symbol=None, mode=None):
        """실행 섹션(또는 지정 STT_FUNC 심볼 범위)에서 정렬된 ARMv7 dmb ish 배리어 목록을 반환한다."""
        require(mode in (None, "thumb2", "arm"), f"알 수 없는 ARM 명령 모드: {mode!r}")
        executable = self.executable_sections()
        if symbol is not None:
            funcs = self.defined_functions()
            require(symbol in funcs, f"{self.path.name}: dmb ish 검사 대상 심볼 누락 ({symbol})")
            addr, size, sym_mode, shndx = funcs[symbol]
            sec = self.sh[shndx]
            require(sec[1] == 1 and (sec[2] & 6) == 6 and inside(addr, size, sec[3], sec[5]),
                    f"{self.path.name}({symbol}): 심볼이 실행 섹션 범위를 벗어남")
            effective_mode = sym_mode if mode is None else mode
            require(effective_mode == sym_mode,
                    f"{self.path.name}({symbol}): 심볼 ISA({sym_mode})와 요청 모드({mode}) 불일치")
            code = self.content(sec[4] + (addr - sec[3]), size)
            return _scan_dmb_ish(code, addr, effective_mode)
        hits = []
        for sec in executable:
            hits.extend(_scan_dmb_ish(self.content(sec[4], sec[5]), sec[3], mode))
        hits.sort(key=lambda item: (item[1], item[0]))
        return hits

    def verify_dmb_ish(self, *, min_count=1, symbols=None, mode=None):
        """ARMv7 SMP 메모리 배리어(dmb ish)가 실행 코드에 실제 생성되었는지 검증한다."""
        require(isinstance(min_count, int) and not isinstance(min_count, bool) and min_count >= 1,
                "dmb ish 최소 개수는 1 이상 정수")
        if symbols is not None:
            if isinstance(symbols, str):
                symbols = (symbols,)
            require(bool(symbols), "dmb ish 검사 대상 심볼 목록이 비어 있음")
            found = {}
            for name in symbols:
                hits = self.find_dmb_ish(symbol=name, mode=mode)
                require(len(hits) >= min_count,
                        f"{self.path.name}({name}): ARMv7 dmb ish 배리어 누락 ({len(hits)} < {min_count})")
                found[name] = hits
            return found
        hits = self.find_dmb_ish(mode=mode)
        require(len(hits) >= min_count,
                f"{self.path.name}: ARMv7 dmb ish 배리어 누락 ({len(hits)} < {min_count})")
        return hits

    def verify_lanes(self, undefined, needed):
        require(not undefined and not needed, "G-ELF6 named UND/NEEDED")
        self.verify_no_svc()

    def verify_no_svc(self):
        executable = self.executable_sections()
        for sec in executable:
            code = self.content(sec[4], sec[5])
            for off in range(0, len(code) - 1, 2):
                require(code[off:off + 2] != b"\x00\xdf", "G-ELF6 Thumb svc 0")
                if (sec[3] + off) % 4 == 0 and off + 4 <= len(code):
                    word = struct.unpack_from("<I", code, off)[0]
                    require(word >> 28 == 15 or word & 0x0fffffff != 0x0f000000,
                            "G-ELF6 ARM svc 0")

    def verify_jni_bridge(self):
        from toolchain.chain.dalvik_verify import read_dpjni_table

        name = self.path.name
        check_product_size(name, len(self.data))
        dyn = self.section(".dynsym", 11)
        exports = []
        for offset, _, _, info, visibility, section in struct.iter_unpack(
                "<IIIBBH", self.content(dyn[4], dyn[5])):
            if section and info >> 4 != 0 and visibility & 3 in (0, 3):
                exports.append((self.string(dyn[6], offset), info & 15))
        require(exports == [("JNI_OnLoad", STT_FUNC)], f"{name} .dynsym JNI_OnLoad 공개 계약: {exports}")
        rows = read_dpjni_table(self.data, name)
        require(rows == JNI_ROWS[name], f"{name} DPJNI01 등록 메서드 계약 불일치")

    def verify(self, providers, lanes=False, require_dmb_ish=None):
        self.verify_loads()
        tags, string = self.dynamic()
        self.verify_tables(tags)
        require([string(i) for i in tags.get(14, [])] == [self.path.name], "SONAME")
        require(22 not in tags and not any(v & 4 for v in tags.get(30, [])), "TEXTREL")
        require(not any(s[5] for n, s in self.sections.items()
                        if n.startswith((".comment", ".ARM.exidx", ".ARM.extab", ".eh_frame"))),
                "금지 섹션")
        needed = [string(i) for i in tags.get(1, [])]
        require(set(needed) <= {"libc.so", "libdl.so", "liblog.so"}, "DT_NEEDED")
        undefined = self.undefined()
        require(not (undefined.keys() & FORBIDDEN), f"금지 심볼 {undefined.keys() & FORBIDDEN}")
        for name, kind in undefined.items():
            expected = {1: "STT_OBJECT", 2: "STT_FUNC"}.get(kind)
            require(expected and any(p in providers and providers[p]["symbols"].get(name) == expected
                                     for p in needed),
                    f"순정 공급자/심볼 타입 누락 {name}, type={kind}")
        if self.path.name == "libDWireless.so":
            imports = {"memcmp", "socket", "connect", "send", "close", "clock_gettime", "__system_property_get"}
            require(needed == ["libc.so"] and set(undefined) == imports, "G-ELF6 wireless IPC imports")
            self.verify_no_svc()
        elif lanes or self.path.name == "libDLanes.so":
            self.verify_lanes(undefined, needed)
        if self.path.name in JNI_SIZE_LIMITS:
            self.verify_jni_bridge()
        if require_dmb_ish is None:
            targets = DEFAULT_DMB_TARGETS.get(self.path.name)
            if targets is not None:
                funcs = self.defined_functions()
                self.verify_dmb_ish(symbols=targets if funcs else None)
        elif require_dmb_ish is False:
            pass
        elif require_dmb_ish is True:
            self.verify_dmb_ish()
        elif isinstance(require_dmb_ish, int) and not isinstance(require_dmb_ish, bool):
            self.verify_dmb_ish(min_count=require_dmb_ish)
        elif isinstance(require_dmb_ish, str):
            self.verify_dmb_ish(symbols=(require_dmb_ish,))
        elif isinstance(require_dmb_ish, (tuple, list, set, frozenset)):
            self.verify_dmb_ish(symbols=tuple(require_dmb_ish))
        else:
            raise ValueError(f"require_dmb_ish 인자 형식 오류: {require_dmb_ish!r}")
        return needed, sorted(undefined)
