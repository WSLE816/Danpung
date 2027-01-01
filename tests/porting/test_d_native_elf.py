# SPDX-License-Identifier: GPL-3.0-or-later
"""ARM32 ELF 출고 판정 및 ARMv7 SeqLock dmb ish 배리어의 양성·음성 대조를 수행한다."""
import importlib.util
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock

from toolchain.chain.dalvik_verify import build_dpjni_table
from tools.d_native.elf import (
    ARM_DMB_ISH_BYTES, ArmElf, JNI_ROWS, LANES_JNI, PRODUCT_SIZE_LIMITS, THUMB2_DMB_ISH_BYTES, check_product_size,
    MAX_PRODUCT_BYTES, check_product_total,
)

ROOT = Path(__file__).resolve().parents[2]
NAME = "libDTest.so"
PROVIDERS = {"libc.so": {"symbols": {"memalign": "STT_FUNC", "tzname": "STT_OBJECT"}}}
THUMB2_NOP_PAIR = b"\x00\xbf\x00\xbf"
THUMB2_NOP_W = b"\xaf\xf3\x00\x80"
ARM_NOP = b"\x00\xf0\x20\xe3"


def arm_image(code=b"\x02\x20\x70\x47", symbol=None, needed=None, symbol_kind=2,
              soname=NAME, defined=(), rodata=None):
    """정상 ELF32 LE에 RX, RW, DYNAMIC, GNU_STACK, GNU_RELRO와 SysV 해시를 만든다."""
    strtab_off = max(0x400, (0x240 + len(rodata or b"") + 15) & ~15)
    shoff = strtab_off + 0x100
    dynoff = 0x1300 if rodata and len(rodata) > 0xc0 else 0x300
    data = bytearray(max(shoff + 0x200, dynoff + 0x40))
    data[:7] = b"\x7fELF\x01\x01\x01"

    names = ["", ".text", ".dynstr", ".dynsym", ".hash", ".dynamic", ".shstrtab"]
    if rodata is not None:
        names.append(".rodata")
    struct.pack_into("<HH5I6H", data, 16, 3, 40, 1, 0, 52, shoff, 0x5000200,
                     52, 32, 5, 40, len(names), 6)
    strings = bytearray(b"\0")

    def add_string(pool, text):
        result = len(pool)
        pool.extend(text.encode() + b"\0")
        return result

    soname_off = add_string(strings, soname)
    imports = symbol if isinstance(symbol, tuple) else (symbol,) if symbol else ()
    imp = [add_string(strings, item) for item in imports]
    dep = add_string(strings, needed) if needed else None
    def_entries = [(add_string(strings, n), rel, size, thumb) for n, rel, size, thumb in defined]
    assert len(code) <= 0x20, "synthetic .text fits 0xe0..0x100"
    data[0xe0:0xe0 + len(code)] = code
    data[0x100:0x100 + len(strings)] = strings
    sym_entries = []
    for item in imp:
        sym_entries.append((item, 0, 0, 0x10 | symbol_kind, 0, 0))
    for name_off, rel, size, thumb in def_entries:
        sym_entries.append((name_off, (0xe0 + rel) | (1 if thumb else 0), size, 0x12, 0, 1))
    count = 1 + len(sym_entries)
    for idx, entry in enumerate(sym_entries, start=1):
        struct.pack_into("<IIIBBH", data, 0x180 + 16 * idx, *entry)
    hash_offset = max(0x200, 0x180 + 16 * count)
    assert len(strings) <= 0x80
    hash_table = (1, count, 0, *(0 for _ in range(count)))
    struct.pack_into("<" + "I" * len(hash_table), data, hash_offset, *hash_table)
    assert hash_offset + 4 * len(hash_table) <= 0x240
    rx_end = 0x240
    if rodata is not None:
        assert 0x240 + len(rodata) <= dynoff, "synthetic .rodata overlaps .dynamic"
        data[0x240:0x240 + len(rodata)] = rodata
        rx_end = 0x240 + len(rodata)
    dynamic = [(4, hash_offset), (5, 0x100), (6, 0x180), (10, len(strings)),
               (11, 16), (14, soname_off)]
    if dep is not None:
        dynamic.append((1, dep))
    dynamic.append((0, 0))
    for i, tag in enumerate(dynamic):
        struct.pack_into("<2I", data, dynoff + 8 * i, *tag)
    dynsize = len(dynamic) * 8
    ph = [
        (1, 0, 0, 0, rx_end, rx_end, 5, 4096),
        (1, dynoff, 0x1300, 0x1300, dynsize, dynsize, 6, 4096),
        (2, dynoff, 0x1300, 0x1300, dynsize, dynsize, 6, 4),
        (0x6474e551, 0, 0, 0, 0, 0, 6, 0),
        (0x6474e552, dynoff, 0x1300, 0x1300, dynsize, 0xd00, 4, 1),
    ]
    for i, header in enumerate(ph):
        struct.pack_into("<8I", data, 52 + 32 * i, *header)
    shstr = bytearray(b"\0")
    offsets = [0] + [add_string(shstr, n) for n in names[1:]]
    data[strtab_off:strtab_off + len(shstr)] = shstr
    sections = [
        (0,) * 9,
        (1, 6, 0xe0, 0xe0, len(code), 0, 0, 4, 0),
        (3, 2, 0x100, 0x100, len(strings), 0, 0, 1, 0),
        (11, 2, 0x180, 0x180, 16 * count, 2, 1, 4, 16),
        (5, 2, hash_offset, hash_offset, 4 * len(hash_table), 3, 0, 4, 4),
        (6, 3, 0x1300, dynoff, dynsize, 2, 0, 4, 8),
        (3, 0, 0, strtab_off, len(shstr), 0, 0, 1, 0),
    ]
    if rodata is not None:
        sections.append((1, 2, 0x240, 0x240, len(rodata), 0, 0, 4, 0))
    for i, header in enumerate(sections):
        struct.pack_into("<10I", data, shoff + 40 * i, offsets[i], *header)
    return data


def _mock_elf(data, name=NAME):
    path = Mock(spec=Path)
    path.name = name
    path.read_bytes.return_value = bytes(data)
    return ArmElf(path)


class GuestLoaderEnvironment(unittest.TestCase):
    def test_host_jni_path_cannot_shadow_the_installed_arm_library(self):
        import os
        from unittest.mock import patch
        from tools.d_native.guest import guest_environment

        keys = ("LD_LIBRARY_PATH", "LD_PRELOAD", "ANDROID_PROPERTY_WORKSPACE", "QEMU_LD_PREFIX")
        with patch.dict(os.environ, {**dict.fromkeys(keys, "host-jni"), "TMPDIR": "guest-fixture"}):
            env = guest_environment()
            self.assertEqual(env["TMPDIR"], "guest-fixture")
            for key in keys:
                self.assertNotIn(key, env)
                self.assertEqual(os.environ[key], "host-jni")


class ArmGate(unittest.TestCase):
    def verify(self, data, lanes=True):
        path = Mock(spec=Path)
        path.name = NAME
        path.read_bytes.return_value = bytes(data)
        return ArmElf(path).verify(PROVIDERS, lanes=lanes)

    def test_complete_product_budgets_and_boundaries(self):
        expected = {"libDCarPlay.so": 244, "libDLanes.so": 96, "libDAA.so": 144,
                    "libDWireless.so": 160, "bin/DCore": 1_480}
        self.assertEqual(sum(expected.values()), 2124)
        self.assertEqual(MAX_PRODUCT_BYTES, 2096 * 1024)
        self.assertEqual(set(expected), set(JNI_ROWS) | {"bin/DCore"})
        self.assertEqual(PRODUCT_SIZE_LIMITS, {k: n * 1024 for k, n in expected.items()})
        for name, kib in expected.items():
            with self.subTest(name=name):
                limit = kib * 1024
                check_product_size(name, limit)
                for size in (0, limit + 1):
                    with self.assertRaisesRegex(ValueError, f"{size:,} B"):
                        check_product_size(name, size)
        with self.assertRaisesRegex(ValueError, "미등록"):
            check_product_size("libUnknown.so", 42)

    def test_total_rejects_growth_even_when_every_file_is_in_budget(self):
        sizes = dict(PRODUCT_SIZE_LIMITS)
        sizes["bin/DCore"] -= 28 * 1024
        self.assertEqual(check_product_total(sizes), MAX_PRODUCT_BYTES)
        sizes["bin/DCore"] += 1
        with self.assertRaisesRegex(ValueError, "합계"):
            check_product_total(sizes)
        sizes["bin/DCore"] -= 4096
        sizes["libDAA.so"] += 1
        with self.assertRaisesRegex(ValueError, "libDAA"):
            check_product_total(sizes)
        del sizes["libDAA.so"]
        with self.assertRaisesRegex(ValueError, "목록"):
            check_product_total(sizes)
        with self.assertRaisesRegex(ValueError, "목록"):
            check_product_total(dict(sizes, **{"libDGuest.so": 1}))

    def test_valid_freestanding_and_import_types(self):
        self.assertEqual(self.verify(arm_image()), ([], []))
        for name, kind in [("memalign", 2), ("tzname", 1)]:
            data = arm_image(symbol=name, needed="libc.so", symbol_kind=kind)
            self.assertEqual(self.verify(data, lanes=False), (["libc.so"], [name]))
            with self.assertRaisesRegex(ValueError, "G-ELF6"):
                self.verify(data)

    def test_lanes_product_requires_exact_jni_abi_and_size(self):
        def product(*, rows=LANES_JNI, exports=("JNI_OnLoad",), padding=0):
            data = arm_image(soname="libDLanes.so", rodata=build_dpjni_table(rows),
                             defined=[(name, 0, 4, True) for name in exports])
            data.extend(bytes(padding))
            return _mock_elf(data, name="libDLanes.so").verify(PROVIDERS)

        self.assertEqual(product(), ([], []))
        for rows in (LANES_JNI[:-1], LANES_JNI[::-1],
                     [*LANES_JNI[:-1], (*LANES_JNI[-1][:2], "(II)I")]):
            with self.subTest(rows=rows), self.assertRaisesRegex(ValueError, "DPJNI01"):
                product(rows=rows)
        for exports in ((), ("Java_kr_danpung",), ("JNI_OnLoad", "extra")):
            with self.subTest(exports=exports), self.assertRaisesRegex(ValueError, ".dynsym"):
                product(exports=exports)
        with self.assertRaisesRegex(ValueError, "98,304"):
            product(padding=98_304)

    def test_climate_jni_products_require_active_abi_and_enforce_size_limits(self):
        for name, limit in (("libDCarPlay.so", 244 * 1024), ("libDAA.so", 144 * 1024), ("libDWireless.so", 160 * 1024)):
            with self.subTest(name=name):
                table = build_dpjni_table(JNI_ROWS[name])
                imports = (("__system_property_get", "clock_gettime", "close", "connect", "memcmp", "send", "socket")
                           if name == "libDWireless.so" else ())
                providers = {"libc.so": {"symbols": dict.fromkeys(imports, "STT_FUNC")}}
                def image(rows=table, exports=(("JNI_OnLoad", 0, 4, True),), symbols=imports):
                    return arm_image(soname=name, rodata=rows, defined=exports, symbol=symbols,
                                     needed="libc.so" if symbols else None)

                if imports:
                    for incomplete in ((), imports[:-1]):
                        with self.assertRaisesRegex(ValueError, "wireless IPC"):
                            _mock_elf(image(symbols=incomplete), name).verify(providers)
                data = image().ljust(limit, b"\0")
                self.assertEqual(_mock_elf(data, name).verify(providers), (["libc.so"] if imports else [], list(imports)))
                with self.assertRaisesRegex(ValueError, f"{limit:,}"):
                    _mock_elf(data + b"\0", name).verify(providers)
                with self.assertRaisesRegex(ValueError, "JNI_OnLoad"):
                    _mock_elf(image(exports=()), name).verify(providers)
                with self.assertRaisesRegex(ValueError, "DPJNI01"):
                    _mock_elf(image(rows=b"\0" * len(table)), name).verify(providers)
                for invalid in ([], JNI_ROWS[name][:-1], JNI_ROWS[name][::-1] if len(JNI_ROWS[name])>1 else JNI_ROWS[name]*2):
                    with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, "DPJNI01"):
                        _mock_elf(image(rows=build_dpjni_table(invalid)), name).verify(providers)

    def test_forbidden_untyped_unknown_and_wrong_provider(self):
        for name, dep, kind, error in [
            ("realloc", "libc.so", 2, "금지 심볼"),
            ("__aeabi_read_tp", "libc.so", 2, "금지 심볼"),
            ("memalign", "libc.so", 0, "타입"),
            ("tzname", "libc.so", 2, "타입"),
            ("memalign", None, 2, "공급자"),
            ("absent", "libc.so", 2, "공급자"),
            ("memalign", "libhost.so", 2, "DT_NEEDED"),
        ]:
            with self.subTest(name=name, dep=dep, kind=kind), self.assertRaisesRegex(ValueError, error):
                self.verify(arm_image(symbol=name, needed=dep, symbol_kind=kind), lanes=False)

    def test_malformed_headers_segments_and_dynamic_tables(self):
        for offset, value, error in [
            (36, 0x05000400, "soft-float"),
            (52 + 24, 4, "no-rosegment"),
            (52 + 32 + 24, 7, "W\\^X"),
            (52 + 32 + 8, 0x300, "페이지 중첩"),
            (52 + 64 + 4, 0x310, "PT_DYNAMIC"),
            (52 + 96 + 24, 7, "PT_GNU_STACK"),
            (52 + 128, 7, "PT_TLS"),
            (52 + 128 + 20, 0x2000, "PT_GNU_RELRO"),
            (0x300, 0x6ffffef5, "SysV hash"),
            (0x304, 0x201, "DT_4"),
            (0x204, 2, "체인"),
            (0x208, 2, "심볼 범위"),
            (0x330, 22, "DT_NULL"),
            (0x500 + 160 + 16, 0xfffffff0, "잘린"),
            (0x500 + 120 + 24, 0xff, "sh_link"),
            (0x500 + 40 + 8, 2, "실행 섹션"),
        ]:
            data = arm_image()
            struct.pack_into("<I", data, offset, value)
            with self.subTest(offset=offset, value=value), self.assertRaisesRegex(ValueError, error):
                self.verify(data)
        with self.assertRaises(ValueError):
            self.verify(arm_image()[:40])

    def test_text_relocations_soname_and_dependency_are_independent(self):
        data = arm_image(needed="libc.so")
        for tag, value in [(22, 0), (30, 4)]:
            struct.pack_into("<II", data, 0x330, tag, value)
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "TEXTREL"):
                self.verify(data)
        struct.pack_into("<II", data, 0x330, 0, 0)
        struct.pack_into("<I", data, 0x32c, 0)
        with self.assertRaisesRegex(ValueError, "SONAME"):
            self.verify(data)

    def test_arm_thumb_svc_zero_controls(self):
        for code in (b"\x00\xdf", bytes.fromhex("000000ef"), bytes.fromhex("0000001f")):
            with self.subTest(code=code), self.assertRaisesRegex(ValueError, "svc 0"):
                self.verify(arm_image(code=code))
        self.assertEqual(self.verify(arm_image(code=bytes.fromhex("01df7047"))), ([], []))
        self.assertEqual(self.verify(arm_image(code=bytes.fromhex("010000ef"))), ([], []))

    def test_dmb_ish_thumb2_and_arm_encodings_and_alignment(self):
        # Thumb-2 dmb ish: bf f3 5b 8f (0xf3bf, 0x8f5b), 2바이트 정렬 경계
        for label, code, expected in [
            ("thumb2_4b_aligned", THUMB2_DMB_ISH_BYTES + b"\x70\x47", [("thumb2", 0xe0)]),
            ("thumb2_2b_aligned", b"\x00\xbf" + THUMB2_DMB_ISH_BYTES + b"\x70\x47", [("thumb2", 0xe2)]),
            ("arm_4b_aligned", ARM_DMB_ISH_BYTES + bytes.fromhex("1eff2fe1"), [("arm", 0xe0)]),
            ("arm_after_nop", ARM_NOP + ARM_DMB_ISH_BYTES, [("arm", 0xe4)]),
        ]:
            with self.subTest(case=label):
                elf = _mock_elf(arm_image(code=code))
                self.assertEqual(elf.find_dmb_ish(), expected)
                self.assertEqual(elf.verify_dmb_ish(), expected)

        # 배리어를 nop으로 덮거나 정렬 경계를 어기거나 다른 옵션(sy/nsh/dsb/isb)이면 즉시 거부한다.
        for label, code in [
            ("thumb2_nop_pair", THUMB2_NOP_PAIR + b"\x70\x47"),
            ("thumb2_nop_wide", THUMB2_NOP_W + b"\x70\x47"),
            ("arm_nop", ARM_NOP + bytes.fromhex("1eff2fe1")),
            ("thumb2_misaligned_odd", b"\x00" + THUMB2_DMB_ISH_BYTES + b"\x00"),
            ("arm_misaligned_2b", b"\x00\xbf" + ARM_DMB_ISH_BYTES),
            ("thumb2_dmb_sy", bytes.fromhex("bff35f8f7047")),
            ("thumb2_dmb_nsh", bytes.fromhex("bff3578f7047")),
            ("thumb2_dsb_ish", bytes.fromhex("bff34b8f7047")),
            ("thumb2_isb", bytes.fromhex("bff36f8f7047")),
            ("arm_dmb_sy", bytes.fromhex("5ff07ff5")),
            ("arm_dsb_ish", bytes.fromhex("4bf07ff5")),
        ]:
            with self.subTest(negative=label):
                elf = _mock_elf(arm_image(code=code))
                self.assertEqual(elf.find_dmb_ish(), [])
                with self.assertRaisesRegex(ValueError, "dmb ish"):
                    elf.verify_dmb_ish()

        # 실행 권한 없는 .rodata에만 dmb ish 바이트가 있고 .text는 nop이면 거부한다.
        ro_only = _mock_elf(arm_image(code=THUMB2_NOP_PAIR, rodata=THUMB2_DMB_ISH_BYTES + ARM_DMB_ISH_BYTES))
        self.assertEqual(ro_only.find_dmb_ish(), [])
        with self.assertRaisesRegex(ValueError, "dmb ish"):
            ro_only.verify_dmb_ish()

        # 최소 개수(min_count) 검증
        two_barriers = _mock_elf(arm_image(code=THUMB2_DMB_ISH_BYTES + THUMB2_DMB_ISH_BYTES))
        self.assertEqual(len(two_barriers.verify_dmb_ish(min_count=2)), 2)
        with self.assertRaisesRegex(ValueError, "dmb ish"):
            two_barriers.verify_dmb_ish(min_count=3)

    def test_dmb_ish_target_and_symbol_scoping(self):
        # 게스트 밖 일반 라이브러리에는 배리어를 강제하지 않는다.
        self.assertEqual(_mock_elf(arm_image()).verify(PROVIDERS), ([], []))

        # libDGuest.so는 build-d-native.py --verify 기본 경로에서 dp_check_bind의 dmb ish를 강제한다.
        guest_ok = _mock_elf(
            arm_image(
                code=THUMB2_DMB_ISH_BYTES + b"\x70\x47\x00\xbf" + THUMB2_NOP_PAIR,
                soname="libDGuest.so",
                defined=[("dp_check_bind", 0, 6, True), ("dp_check_alloc", 8, 4, True)],
            ),
            name="libDGuest.so",
        )
        self.assertEqual(guest_ok.verify(PROVIDERS, lanes=False), ([], []))

        # 다른 함수에는 dmb ish가 있어도 dp_check_bind가 nop이면 즉시 실패한다.
        guest_nop_bind = _mock_elf(
            arm_image(
                code=THUMB2_NOP_PAIR + b"\x70\x47\x00\xbf" + THUMB2_DMB_ISH_BYTES,
                soname="libDGuest.so",
                defined=[("dp_check_bind", 0, 6, True), ("dp_check_alloc", 8, 4, True)],
            ),
            name="libDGuest.so",
        )
        with self.assertRaisesRegex(ValueError, "dp_check_bind.*dmb ish"):
            guest_nop_bind.verify(PROVIDERS, lanes=False)

        # ARM 심볼(st_value & 1 == 0) 안에 Thumb-2 바이트만 넣으면 ISA 불일치로 거부한다.
        arm_sym_wrong_isa = _mock_elf(
            arm_image(
                code=THUMB2_DMB_ISH_BYTES,
                soname="libDGuest.so",
                defined=[("dp_check_bind", 0, 4, False)],
            ),
            name="libDGuest.so",
        )
        with self.assertRaisesRegex(ValueError, "dmb ish"):
            arm_sym_wrong_isa.verify(PROVIDERS, lanes=False)

        # 명시 심볼 목록 require_dmb_ish=("dp_pub", "dp_read") 양성·음성 대조
        code = THUMB2_DMB_ISH_BYTES + b"\x70\x47" + b"\x00\xbf" + THUMB2_DMB_ISH_BYTES + b"\x70\x47"
        defs = [("dp_pub", 0, 6, True), ("dp_read", 8, 6, True)]
        both_ok = _mock_elf(arm_image(code=code, defined=defs))
        self.assertEqual(both_ok.verify(PROVIDERS, lanes=True, require_dmb_ish=("dp_pub", "dp_read")), ([], []))
        read_nop = _mock_elf(arm_image(code=THUMB2_DMB_ISH_BYTES + b"\x70\x47\x00\xbf" + THUMB2_NOP_PAIR + b"\x70\x47",
                                       defined=defs))
        with self.assertRaisesRegex(ValueError, "dp_read.*dmb ish"):
            read_nop.verify(PROVIDERS, lanes=True, require_dmb_ish=("dp_pub", "dp_read"))


def _load_d_native_toolchain():
    """고정 Rust 1.98.1과 오프라인 KitKat sysroot가 있으면 (rustc, lld, sysroot, metadata_flags)를 반환한다."""
    chain_dir = str(ROOT / "toolchain/chain")
    sys.path.insert(0, chain_dir)
    try:
        spec = importlib.util.spec_from_file_location("danpung_d_native_build_elf_test", ROOT / "tools/d_native/build.py")
        d_build = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(d_build)
        import fetch_tools  # noqa: E402
        import kitkat_metadata  # noqa: E402
        rustc, _, lld = d_build.rust_tools()
        sysroot = fetch_tools.prepare_kitkat(rustc=rustc)
        return rustc, lld, sysroot, fetch_tools.DEFAULT_CACHE, fetch_tools.TARGET, kitkat_metadata.metadata_flags
    except (FileNotFoundError, StopIteration, ValueError, OSError, RuntimeError):
        return None
    finally:
        if chain_dir in sys.path:
            sys.path.remove(chain_dir)


def _erase_symbol_barriers(elf, symbol, barrier_bytes, nop_bytes):
    """ELF 바이트 사본에서 지정 STT_FUNC 심볼 내부의 dmb ish를 모두 nop으로 치환한다."""
    addr, size, _, shndx = elf.defined_functions()[symbol]
    sec = elf.sh[shndx]
    file_off = sec[4] + (addr - sec[3])
    mutated = bytearray(elf.data)
    replaced = 0
    for _, va in elf.find_dmb_ish(symbol=symbol):
        off = file_off + (va - addr)
        assert mutated[off:off + 4] == barrier_bytes
        mutated[off:off + 4] = nop_bytes
        replaced += 1
    assert replaced > 0
    return bytes(mutated), replaced


class SeqLockArmBarrierGate(unittest.TestCase):
    """실제 d-kitkat-rt SeqLock을 ARMv7 KitKat ELF(Thumb-2 및 ARM)로 컴파일해 dmb ish 생성을 검증한다."""

    def test_compiled_seqlock_emits_dmb_ish_and_fails_when_erased_to_nop(self):
        toolchain = _load_d_native_toolchain()
        if toolchain is None:
            self.skipTest("고정 Rust 1.98.1 또는 오프라인 KitKat sysroot가 없어 실제 SeqLock ELF 검증을 건너뜁니다")
        rustc, lld, sysroot, cache, target, metadata_flags = toolchain
        probe_src = """#![no_std]
use d_kitkat_rt::SeqLock;

#[no_mangle]
pub extern "C" fn dp_seqlock_pub(s: &SeqLock<[u32; 4]>, a: u32, b: u32, c: u32, d: u32) -> bool {
    s.try_publish([a, b, c, d])
}

#[no_mangle]
pub extern "C" fn dp_seqlock_read(s: &SeqLock<[u32; 4]>, out: &mut [u32; 4]) -> bool {
    match s.try_read() {
        Some(v) => {
            *out = v;
            true
        }
        None => false,
    }
}
"""
        canonical_ld = str((ROOT / "src/d-native/canonical.ld").resolve())
        rt_lib = str((ROOT / "src/d-native/crates/d-kitkat-rt/src/lib.rs").resolve())
        with tempfile.TemporaryDirectory(prefix="dp-seqlock-elf-") as td:
            base = Path(td)
            mflags = metadata_flags(cache, base / "meta")
            common = [str(rustc), "--edition=2021", "--target", target, "--sysroot", str(sysroot),
                      *mflags, "-Copt-level=2", "-Crelocation-model=pic", "-Cpanic=abort"]
            rlib = base / "libd_kitkat_rt.rlib"
            subprocess.run([*common, "--crate-name", "d_kitkat_rt", "--crate-type=rlib",
                            rt_lib, "-o", str(rlib)], check=True, capture_output=True, timeout=120)
            probe = base / "probe.rs"
            probe.write_text(probe_src, encoding="utf-8", newline="\n")

            cases = (
                ("thumb2", [], THUMB2_DMB_ISH_BYTES, THUMB2_NOP_PAIR),
                ("arm", ["-Ctarget-feature=-thumb-mode"], ARM_DMB_ISH_BYTES, ARM_NOP),
            )
            for mode, extra, barrier_bytes, nop_bytes in cases:
                with self.subTest(mode=mode):
                    so = base / f"libDSeqLock_{mode}.so"
                    subprocess.run([
                        *common, *extra, "--crate-name", f"d_seqlock_{mode}", "--crate-type=cdylib",
                        "-Clinker-flavor=ld.lld", f"-Clinker={lld}", "-Clto=fat", "-Ccodegen-units=1",
                        "-Cdefault-linker-libraries=no",
                        "-Clink-arg=--build-id=none", "-Clink-arg=-z", "-Clink-arg=noexecstack",
                        "-Clink-arg=--hash-style=sysv", "-Clink-arg=--no-rosegment",
                        "-Clink-arg=--pack-dyn-relocs=none", "-Clink-arg=-z", "-Clink-arg=defs",
                        "-Clink-arg=-z", "-Clink-arg=now", "-Clink-arg=-z", "-Clink-arg=relro",
                        "-Clink-arg=-soname", f"-Clink-arg={so.name}",
                        f"-Clink-arg=-T{canonical_ld}",
                        "--extern", f"d_kitkat_rt={rlib}",
                        str(probe), "-o", str(so),
                    ], check=True, capture_output=True, timeout=120)

                    elf = ArmElf(so)
                    self.assertEqual(
                        elf.verify({}, lanes=True, require_dmb_ish=("dp_seqlock_pub", "dp_seqlock_read")),
                        ([], []),
                    )
                    pub_hits = elf.verify_dmb_ish(symbols=("dp_seqlock_pub",), min_count=2, mode=mode)["dp_seqlock_pub"]
                    read_hits = elf.verify_dmb_ish(symbols=("dp_seqlock_read",), min_count=2, mode=mode)["dp_seqlock_read"]
                    self.assertTrue(all(kind == mode for kind, _ in pub_hits))
                    self.assertTrue(all(kind == mode for kind, _ in read_hits))

                    # 음성 대조 1: dp_seqlock_pub의 dmb ish를 nop으로 지우면 즉시 실패한다.
                    mutated_pub, n_pub = _erase_symbol_barriers(elf, "dp_seqlock_pub", barrier_bytes, nop_bytes)
                    self.assertGreaterEqual(n_pub, 2)
                    bad_pub = _mock_elf(mutated_pub, name=so.name)
                    with self.assertRaisesRegex(ValueError, "dp_seqlock_pub.*dmb ish"):
                        bad_pub.verify({}, lanes=True, require_dmb_ish=("dp_seqlock_pub", "dp_seqlock_read"))
                    # dp_seqlock_read 쪽 배리어는 그대로 살아 있어야 한다.
                    self.assertGreaterEqual(len(bad_pub.find_dmb_ish(symbol="dp_seqlock_read")), 2)

                    # 음성 대조 2: dp_seqlock_read의 dmb ish를 nop으로 지우면 즉시 실패한다.
                    mutated_read, n_read = _erase_symbol_barriers(elf, "dp_seqlock_read", barrier_bytes, nop_bytes)
                    self.assertGreaterEqual(n_read, 2)
                    bad_read = _mock_elf(mutated_read, name=so.name)
                    with self.assertRaisesRegex(ValueError, "dp_seqlock_read.*dmb ish"):
                        bad_read.verify({}, lanes=True, require_dmb_ish=("dp_seqlock_pub", "dp_seqlock_read"))

                    # 음성 대조 3: ELF 전체의 dmb ish를 nop으로 지우면 전체 검사도 즉시 실패한다.
                    mutated_all, _ = _erase_symbol_barriers(bad_pub, "dp_seqlock_read", barrier_bytes, nop_bytes)
                    bad_all = _mock_elf(mutated_all, name=so.name)
                    self.assertEqual(bad_all.find_dmb_ish(), [])
                    with self.assertRaisesRegex(ValueError, "dmb ish"):
                        bad_all.verify({}, lanes=True, require_dmb_ish=True)


if __name__ == "__main__":
    unittest.main()
