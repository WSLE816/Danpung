"""GNU ARM 도구로 만든 서로 다른 공유 라이브러리에서 동일 길이 어셈블리 레시피를 재생한다."""
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import native_asm


def sha(data):
    return hashlib.sha256(data).hexdigest()


def thumb(value):
    return bytes((value, 0x20, 0x70, 0x47))  # movs r0, #value; bx lr


class NativeAsmTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            cls.assembler = native_asm.assembler_path(os.environ.get("DANPUNG_ARM_AS"))
        except ValueError as exc:
            raise unittest.SkipTest(str(exc))
        cls.linker = cls.assembler.with_name("arm-linux-gnueabi-ld")
        if not cls.linker.is_file():
            raise unittest.SkipTest("ARM 공유 라이브러리 시험에 arm-linux-gnueabi-ld가 필요합니다.")

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.recipe_path = self.home / "recipe.json"

    def library(self, name, values, prefix=""):
        assembly = ".syntax unified\n.thumb\n.text\n" + prefix
        for i, value in enumerate(values):
            assembly += f".global sound_{i}\n.type sound_{i},%function\n.thumb_func\nsound_{i}:\n"
            assembly += f"movs r0, #{value}\nbx lr\n"
        # This fixture includes a real dynamic relocation, initially targeting writable data.
        assembly += ".data\n.global sound_pointer\nsound_pointer: .word sound_0\n"
        src, obj, lib = (self.home / n for n in ("stock.S", "stock.o", name))
        src.write_text(assembly, encoding="ascii")
        env = os.environ.copy()
        libs = self.assembler.parent.parent / "lib/x86_64-linux-gnu"
        if libs.is_dir():
            env["LD_LIBRARY_PATH"] = str(libs) + os.pathsep + env.get("LD_LIBRARY_PATH", "")
        subprocess.run([self.assembler, "-EL", "-march=armv7-a", "-o", obj, src], env=env, check=True)
        subprocess.run([self.linker, "-shared", "-soname", name, "-o", lib, obj], env=env, check=True)
        return lib.read_bytes()

    def slot(self, old, new):
        name = f"sound-{new}.S"
        (self.home / name).write_text(f".syntax unified\n.thumb\n.text\nmovs r0, #{new}\nbx lr\n", encoding="ascii")
        return {"section": ".text", "anchor_size": 4, "anchor_sha256": sha(thumb(old)),
                "patched_anchor_sha256": sha(thumb(new)), "offset": 0, "size": 4,
                "asm": name, "alignment": 2, "output_sha256": sha(thumb(new))}

    def apply(self, stock, soname, slots):
        self.recipe_path.write_text(json.dumps({"schema": 1, "soname": soname, "slots": slots}))
        return native_asm.apply_recipe(stock, self.recipe_path, assembler=self.assembler)

    def test_independent_sonames_shift_and_idempotence(self):
        for name, old, new in (("libvolume.so", 21, 22), ("libbalance.so", 39, 40)):
            for prefix in ("", "nop\nnop\n"):
                with self.subTest(name=name, prefix=prefix):
                    stock = self.library(name, [old], prefix)
                    slot = self.slot(old, new)
                    start = stock.index(thumb(old))
                    result = self.apply(stock, name, [slot])
                    self.assertEqual(result, stock[:start] + thumb(new) + stock[start+4:])
                    self.assertEqual(self.apply(result, name, [slot]), result)

    def test_unique_preimage_and_mixed_states(self):
        name = "libvolume.so"
        for values, message in (([21,21], "여러 곳"), ([21,22], "여러 곳"), ([40,41], "찾지 못")):
            with self.subTest(values=values), self.assertRaisesRegex(ValueError, message):
                self.apply(self.library(name, values), name, [self.slot(21,22)])
        with self.assertRaisesRegex(ValueError, "혼재"):
            self.apply(self.library(name, [22,40]), name, [self.slot(21,22), self.slot(40,41)])

    def test_soname_expected_output_and_unresolved_fragment(self):
        stock = self.library("libvolume.so", [21])
        slot = self.slot(21,22)
        with self.assertRaisesRegex(ValueError, "SONAME"):
            self.apply(stock, "libother.so", [slot])
        with self.assertRaisesRegex(ValueError, "조립 결과"):
            self.apply(stock, "libvolume.so", [{**slot, "output_sha256": "0"*64}])
        with self.assertRaisesRegex(ValueError, "적용 후 창"):
            self.apply(stock, "libvolume.so", [{**slot, "patched_anchor_sha256": "0"*64}])
        (self.home / slot["asm"]).write_text(".syntax unified\n.thumb\n.text\nbl unknown_symbol\n")
        with self.assertRaisesRegex(ValueError, "재배치"):
            self.apply(stock, "libvolume.so", [slot])

    def test_loader_relocation_straddling_slot_and_rwx_mapping(self):
        name = "libvolume.so"
        original = self.library(name, [21], "nop\nnop\n")
        elf = native_asm.Elf(original, 3)
        table_address = elf.dynamic()[17]
        table_offset = elf.mapping(table_address, 8)[0]
        stock = bytearray(original)
        struct.pack_into("<I", stock, table_offset, elf.text.address+2)
        with self.assertRaisesRegex(ValueError, "동적 재배치"):
            self.apply(bytes(stock), name, [self.slot(21,22)])
        stock = bytearray(original)
        phoff = struct.unpack_from("<I", stock, 28)[0]
        for i, h in enumerate(elf.headers):
            if h[0] == 1 and h[6] & 1:
                struct.pack_into("<I", stock, phoff+i*32+24, h[6]|2)
        with self.assertRaisesRegex(ValueError, "PT_LOAD"):
            self.apply(bytes(stock), name, [self.slot(21,22)])


if __name__ == "__main__":
    unittest.main()
