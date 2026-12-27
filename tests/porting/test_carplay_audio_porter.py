"""실제 V039 사본을 대상으로 오디오 exec 포터를 검사한다. OEM 바이트는 임시 폴더에만 둔다."""
import hashlib
import configparser
import io
import json
import os
import platform
import runpy
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT)]
from private_vault import find_private_vault
from tests.porting.native_package import EXTERNAL_MODE
PROFILE = ROOT / "profiles/hyundai/neev/kor/260902"
KEY = "libCarPlayAudio.so"
U32 = struct.Struct("<I")


def word(data, pos):
    return U32.unpack_from(data, pos)[0]


def branch_target(data, file_offset, address, link_exchange=False):
    upper, lower = struct.unpack_from("<HH", data, file_offset)
    sign = (upper >> 10) & 1
    i1 = 1 ^ ((lower >> 13) & 1) ^ sign
    i2 = 1 ^ ((lower >> 11) & 1) ^ sign
    encoded = (sign << 24) | (i1 << 23) | (i2 << 22) | ((upper & 1023) << 12) | ((lower & 2047) << 1)
    displacement = encoded - (1 << 25) if sign else encoded
    pc = (address + 4) & ~3 if link_exchange else address + 4
    return pc + displacement


def appended_fragment(image):
    table=word(image,28)
    count=struct.unpack_from("<H",image,44)[0]
    entry=struct.unpack_from("<8I",image,table+32*(count-1))
    kind,offset,va,_,size,mem,flags,alignment=entry
    assert kind==1 and flags==5 and alignment==4096 and offset==table
    assert size==mem==count*32+952 and offset+size==len(image)
    return offset+32*count,va+32*count


def moved_audio_image(stock, shift=4096):
    """A synthetic ELF with an extra RX page before PLT/text, not real vehicle evidence.

    Move section and loader addresses together, including the RX->RW boundary,
    dynamic symbol definitions, relative GOT addends and relocation locations.
    An independent 16 bytes of RX padding moves the format fragment relative to
    its callers, so a copy of the original branch bytes cannot pass this test.
    """
    src = bytearray(stock)
    phoff, shoff = struct.unpack_from("<II", src, 28)
    phnum = struct.unpack_from("<H", src, 44)[0]
    shnum = struct.unpack_from("<H", src, 48)[0]
    headers = [struct.unpack_from("<10I", src, shoff + 40 * i) for i in range(shnum)]
    names = headers[struct.unpack_from("<H", src, 50)[0]]
    name = lambda s: stock[names[4]+s[0]:].split(b"\0", 1)[0]
    by_name = {name(s): s for s in headers}
    cut = by_name[b".plt"][4]
    move = lambda v: v + shift if v >= cut else v
    for i in range(phnum):
        p = phoff + 32 * i
        kind, off, va, pa, filesz, memsz, flags, _ = struct.unpack_from("<8I", stock, p)
        for pos, val in ((4, off), (8, va), (12, pa)):
            U32.pack_into(src, p + pos, move(val))
        if kind == 1 and flags == 5:
            U32.pack_into(src, p + 16, filesz + shift + 16)
            U32.pack_into(src, p + 20, memsz + shift + 16)
    for i, (_, kind, flags, va, off, size, _, _, _, ent) in enumerate(headers):
        p = shoff + 40 * i
        U32.pack_into(src, p + 16, move(off))
        if flags & 2:
            U32.pack_into(src, p + 12, move(va))
        if kind == 11:
            for j in range(off, off + size, ent):
                U32.pack_into(src, j + 4, move(word(src, j + 4)))
        if kind == 6:
            for j in range(off, off + size, ent):
                if word(src, j) in (3,4,5,6,7,12,13,17,21,23,25,26,32):
                    U32.pack_into(src, j + 4, move(word(src, j + 4)))
        if kind == 9:
            for j in range(off, off + size, ent):
                reloc_va = word(src, j)
                U32.pack_into(src, j, move(reloc_va))
                if word(src, j + 4) & 255 == 23:  # R_ARM_RELATIVE
                    for sec in headers:
                        if sec[1] != 8 and sec[2]&2 and sec[3] <= reloc_va <= sec[3]+sec[5]-4:
                            target = sec[4] + reloc_va - sec[3]
                            U32.pack_into(src, target, move(word(src, target)))
                            break
    U32.pack_into(src, 32, move(shoff))
    return bytes(src[:cut] + bytearray(shift) + src[cut:])


class CarPlayAudioPorterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if platform.system() != "Linux":
            raise unittest.SkipTest("The ARM audio porter is executed on Linux")
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        cls.stockroot = vault / "stock/hyundai"
        if not all((cls.stockroot / model / "kor/260902/system/lib" / KEY).is_file() for model in ("neev", "ax1")):
            raise unittest.SkipTest("Both V039 private stock profiles are needed for exec tests")
        build = runpy.run_path(str(ROOT / "tools/build-lp-danpung.py"))
        try:
            cls.qemu = build["find_qemu"](None)
        except (SystemExit, RuntimeError):
            raise unittest.SkipTest("The ARM audio qualification command requires qemu-arm-static")
        sys.path.insert(0, str(ROOT / "tools"))
        try:
            import asm_package_rows
            members, manifest, _ = asm_package_rows.portable_bundle(["carplay-audio-formats"])
            executable, native_table = asm_package_rows.portable_tool(manifest)
            members = {**members, "files/lp/manifest-native.txt": native_table}
        finally:
            sys.path.pop(0)
        cls.temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.temp.cleanup)
        cls.work = Path(cls.temp.name)
        cls.stock = (cls.stockroot / "neev/kor/260902/system/lib" / KEY).read_bytes()
        cls.row = next(row for row in json.loads((PROFILE / "profile.json").read_bytes())["patches"]
                       if row["key"] == KEY)
        for member, content in members.items():
            path = cls.work / member
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)
        cls.exe = cls.work / "lp-native-porter"
        cls.exe.write_bytes(executable)
        cls.exe.chmod(0o755)

    def apply(self, data, *, success=True):
        source = self.work / "candidate.so"
        target = self.work / "result.so"
        source.write_bytes(data)
        if target.exists():
            target.unlink()
        result = subprocess.run([self.qemu, self.exe, "fragment", "carplay-audio-formats", source, target],
                                cwd=self.work, capture_output=True, timeout=20)
        self.assertEqual(source.read_bytes(), data)
        if not success:
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(target.exists())
            return None
        self.assertEqual(result.returncode, 0, result.stderr.decode(errors="replace"))
        return target.read_bytes()

    def test_stock_and_unrelated_change(self):
        expected = self.apply(self.stock)
        self.assertEqual(hashlib.md5(expected).hexdigest(), self.row["out_md5"])
        self.assertEqual(hashlib.sha256(expected).hexdigest(), "607bb5c47ad8984af2698da6e99db6cb874eba8f58688c1f59fd991c9cdba7c6")
        ax1 = (self.stockroot / "ax1/kor/260902/system/lib" / KEY).read_bytes()
        self.assertEqual(self.apply(ax1), expected)
        self.assertEqual(self.apply(expected), expected)
        suffix = b"\0portability-fixture\0"
        decorated=self.apply(self.stock + suffix)
        end=len(self.stock)
        # With a new mapped PHDR/RX, an overlay belongs to its original file
        # offset. It must never be moved behind the newly injected segment.
        self.assertEqual(decorated[end:end+len(suffix)],suffix)
        self.assertEqual(decorated[:end],expected[:end])
        self.assertEqual(decorated[end+len(suffix):],expected[end+len(suffix):])
        self.assertEqual(self.apply(decorated),decorated)

    def test_shifted_layout_and_idempotence(self):
        shift = 4096
        candidate = moved_audio_image(self.stock)
        changed = self.apply(candidate)
        file_fragment,fragment=appended_fragment(changed)
        self.assertGreater(file_fragment,len(candidate))
        self.assertEqual(self.apply(changed), changed)
        touched = {i for i,(a,b) in enumerate(zip(candidate, changed)) if a!=b}
        allowed = set(range(28,32)) | set(range(44,46))
        for off in (0x3c32,0x3d00,0x3d0e,0x3f52,0x5800,0x5980,0x59dc,0x5a4a):
            allowed.update(range(4096+off,4096+off+4))
        self.assertTrue(touched.issubset(allowed))
        # Independently decode published caller, return, and PLT targets.
        for source, inside in [(0x3c32,0), (0x3d00,0x8a), (0x3d0e,0x52), (0x3f52,0x14)]:
            pc = source + shift
            self.assertEqual(branch_target(changed, pc, pc), fragment + inside)
        for inside, target in [(0x10,0x3b98), (0x2c,0x3cd0), (0x3c,0x26d4), (0x42,0x26e0),
                               (0x58,0x3b74), (0x90,0x3aac)]:
            pc = fragment + inside
            self.assertEqual(branch_target(changed, file_fragment+inside, pc, inside in (0x3c,0x42)), target + shift)
        media = fragment + 0x2a + struct.unpack_from("<i", changed, file_fragment + 0xa8)[0]
        self.assertEqual(changed[media+8:media+14], b"media\0")
        self.assertEqual(word(changed, file_fragment+0xac), word(candidate, 0x3ff4+shift))
        pcm = fragment + 176
        for site, entry in ((0x5980,0x230),(0x59dc,0x2ee),(0x5a4a,0x58)):
            pc=shift+site
            self.assertEqual(branch_target(changed,pc,pc),pcm+entry)
        for inside, target in ((0x298,0x2854),(0x2a0,0x2860),(0x2b6,0x2884),
                               (0x2cc,0x286c),(0x2e4,0x2854),(0x300,0x2884)):
            pc=pcm+inside
            self.assertEqual(branch_target(changed,file_fragment+176+inside,pc,True),shift+target)

    def test_24_byte_elf_shift_and_nx4_firmware(self):
        shifted = moved_audio_image(self.stock, shift=24)
        result = self.apply(shifted)
        self.assertEqual(self.apply(result), result)
        _,va=appended_fragment(result)
        self.assertEqual(branch_target(result, 0x3c32+24, 0x3c32+24), va)
        self.assertNotEqual(result[0x3c32+24:0x3c36+24],self.apply(self.stock)[0x3c32:0x3c36])
        nx4 = self.stockroot / "nx4/kor/260902/system/lib" / KEY
        if nx4.is_file():
            self.assertEqual(self.apply(nx4.read_bytes()), self.apply(self.stock))

    def test_duplicate_site_and_out_of_range_fragment_rejected(self):
        candidate = bytearray(self.stock)
        candidate[0x3ad2:0x3adc] = self.stock[0x3abc:0x3ac6]
        self.apply(candidate, success=False)
        far = bytearray(self.stock)
        far[0x89e0] = 1  # no tail space, so the new RX must follow the distant RW end
        table = word(far,28)
        count = struct.unpack_from("<H",far,44)[0]
        rw = next(table+32*i for i in range(count)
                  if word(far,table+32*i) == 1 and word(far,table+32*i+24) == 6)
        U32.pack_into(far,rw+20,0x02000000)
        self.apply(far, success=False)

    def test_occupied_padding_appends_mapped_phdr_and_rx_fragment(self):
        candidate = bytearray(self.stock)
        candidate[0x89e0:0x89f0] = bytes(range(1, 17))
        out = self.apply(candidate)
        self.assertEqual(out[0x89e0:0x89f0], candidate[0x89e0:0x89f0])
        table = word(out, 28)
        count = struct.unpack_from("<H", out, 44)[0]
        self.assertEqual(count, struct.unpack_from("<H", candidate, 44)[0] + 1)
        loads = [struct.unpack_from("<8I", out, table + 32*i) for i in range(count)]
        phdr, rx = next(x for x in loads if x[0] == 6), loads[-1]
        self.assertEqual(phdr[1:6], (table, rx[2], rx[2], count*32, count*32))
        self.assertEqual((rx[0],rx[1],rx[4],rx[5],rx[6],rx[7]), (1,table,count*32+952,count*32+952,5,4096))
        self.assertEqual((rx[1] % 4096, rx[2] % 4096), (0,0))
        self.assertEqual(branch_target(out, 0x3c32, 0x3c32), rx[2]+count*32)
        self.assertEqual(self.apply(out), out)
        damaged = bytearray(out)
        damaged[table + count*32 + 1] ^= 1
        self.apply(damaged, success=False)

    def test_symbol_size_and_untouched_instruction_can_differ(self):
        candidate = bytearray(self.stock)
        # Replace the alignment NOP with the equivalent MOV r8,r8. The last
        # literal still lives in .text when the export extent excludes its tail.
        candidate[0x3caa:0x3cac] = bytes.fromhex("c046")
        shoff = word(candidate, 32)
        shnum = struct.unpack_from("<H",candidate,48)[0]
        sections = [struct.unpack_from("<10I",candidate,shoff+40*i) for i in range(shnum)]
        sym = next(x for x in sections if x[1] == 11)
        exports = [j for j in range(sym[4],sym[4]+sym[5],sym[9]) if word(candidate,j+4) == 0x3b75]
        self.assertEqual(len(exports),1)
        U32.pack_into(candidate,exports[0]+8,word(candidate,exports[0]+8)-4)
        changed=self.apply(candidate)
        self.assertEqual(changed[0x3caa:0x3cac],candidate[0x3caa:0x3cac])
        self.assertEqual(self.apply(changed), changed)

    def test_changed_function_and_wrong_import_fail(self):
        for offset in [0x3ac0, self.stock.index(b"pcm_open\0"), 0x3e2a, 0x3cd0]:
            candidate = bytearray(self.stock)
            candidate[offset] ^= 1
            self.apply(candidate,success=False)
        ambiguous = bytearray(self.stock)
        ambiguous[0x7500:0x753a] = self.stock[0x740c-24:0x740c+34]
        self.apply(ambiguous,success=False)
        partial = bytearray(self.apply(self.stock))
        code,_=appended_fragment(partial)
        partial[code+0x21] ^= 1
        self.apply(partial,success=False)

    def test_pcm_observer_requires_complete_worker_and_bundle(self):
        patched = self.apply(self.stock)
        for at in (0x5800, 0x5814, 0x58e4, 0x596a, 0x5978, 0x5980, 0x5988, 0x599c,
                   0x59dc, 0x59e4, 0x5a44, 0x5a4a, 0x5a5c, 0x5ada, 0x5b06):
            with self.subTest(at=at):
                damaged = bytearray(self.stock)
                damaged[at] ^= 1
                self.apply(damaged, success=False)
        code,_=appended_fragment(patched)
        for at in (0x5800, 0x5a4a, code+176+96):
            damaged = bytearray(patched)
            damaged[at] ^= 1
            self.apply(damaged, success=False)
        # A second bindable worker call inside the same owner is ambiguous.
        duplicate = bytearray(self.stock)
        duplicate[0x5ce0:0x5d02] = self.stock[0x5a40:0x5a62]
        self.apply(duplicate, success=False)
        for member in ("formats.bin", "pcm_write.bin", "recipe.json"):
            path = self.work / "files/native-porter/carplay-audio-formats" / member
            original = path.read_bytes()
            try:
                path.unlink()
                self.apply(self.stock, success=False)
                path.write_bytes(original[:-1] + bytes([original[-1] ^ 1]))
                self.apply(self.stock, success=False)
            finally:
                path.write_bytes(original)

    def test_unsupported_or_damaged_elf_is_rejected(self):
        for at, value in [(32, 0xfffffff0), (0x84, 0xfffffff0), (0x229c, 0x3c32), (0x232c, 0x89e0)]:
            with self.subTest(at=at):
                data = bytearray(self.stock)
                U32.pack_into(data, at, value)
                self.apply(data, success=False)
        self.apply(self.stock[:96], success=False)


class CarPlayAudioPackagingTest(unittest.TestCase):
    def test_qualify_and_package_shifted_external_profile(self):
        if platform.system() != "Linux":
            self.skipTest("The ARM audio qualification command uses Linux qemu-arm-static")
        builder = runpy.run_path(str(ROOT / "tools/build-lp-danpung.py"))
        try:
            qemu = builder["find_qemu"](None)
        except (SystemExit, RuntimeError):
            self.skipTest("The ARM audio qualification command requires qemu-arm-static")
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        stock_source = vault / "stock/hyundai/neev/kor/260902/system"
        if not stock_source.is_dir():
            self.skipTest("Private V039 stock required to create the synthetic external profile")
        base = json.loads((PROFILE / "profile.json").read_text(encoding="utf-8"))
        recipe = next(row for row in base["patches"] if row["key"] == KEY)

        def cli(tool, *args, success=True):
            result = subprocess.run([sys.executable, "-B", str(ROOT / "tools" / tool), *map(str, args)],
                                    capture_output=True, timeout=120)
            if success:
                self.assertEqual(result.returncode, 0, result.stderr.decode(errors="replace"))
            else:
                self.assertNotEqual(result.returncode, 0)
            return result

        with tempfile.TemporaryDirectory() as folder:
            work = Path(folder)
            draft, stock = work / "profile", work / "stock"
            for rel in base["stock"]:
                dest = stock / rel.replace("onebin/neev_kr/", "onebin/synth_kr/")
                dest.parent.mkdir(parents=True, exist_ok=True)
                data = (stock_source / rel).read_bytes()
                dest.write_bytes(moved_audio_image(data) if rel == recipe["stock_rel"] else data)
            cli("vehicle_port.py", "new", "--stock", stock, "--output", draft,
                "--id", "sample/synth/kor/260902", "--name", "합성 이동", "--model", "synth_kr",
                "--product", "SYNTH.KOR.0000.V039.001.260902", "--target", "SYNTH.KOR.S5W_M.V039.001.260902")
            manifest = draft / "profile.json"
            select_audio = lambda content: next(row for row in content["patches"] if row["key"] == KEY)
            self.assertIsNone(select_audio(json.loads(manifest.read_bytes()))["out_md5"])
            qualify = ("vehicle_port.py", "qualify-audio", "--profile", manifest, "--stock", stock)
            cli(*qualify)
            first = manifest.read_bytes()
            cli(*qualify)
            self.assertEqual(manifest.read_bytes(), first)
            audio = select_audio(json.loads(first))
            self.assertEqual(audio["native_recipe"], "carplay-audio-formats")
            self.assertNotEqual(audio["stock_md5"], recipe["stock_md5"])
            self.assertNotEqual(audio["out_md5"], recipe["out_md5"])
            self.assertIsNone(audio["delta_sha256"])
            self.assertIsNone(audio["pkg_delta"])
            out = work / "usb"
            cli("package_usb.py", "--mode", EXTERNAL_MODE, "--verification-only", "--profile", manifest, "--stock", stock, "--output", out)
            install, = out.glob("*_Verification.zip")
            with zipfile.ZipFile(install) as outer, zipfile.ZipFile(io.BytesIO(outer.read("packages/danpung.zip"))) as inner:
                receipt = json.loads(outer.read("BUILD_RECEIPT.json"))
                self.assertEqual(receipt.get("dex_engine"), "dex")
                self.assertEqual(receipt.get("package_variant"), "universal")
                descriptor = configparser.ConfigParser(interpolation=None)
                descriptor.read_string(inner.read("NEMESIS.data").decode())
                self.assertEqual(descriptor["patch.4"]["args"], "fragment carplay-audio-formats")
                self.assertEqual(descriptor["patch.4"]["tool"], "bin/lp-native-porter")
                self.assertFalse(any(name.endswith(".lpd") for name in inner.namelist()))
                self.assertEqual(descriptor["patch.4"]["engine"], "exec")
                self.assertIn("mounted " + audio["target"] + " audio:" + audio["stock_md5"] + ":" + audio["out_md5"],
                              inner.read("dp-manager/livepatch-targets.txt").decode().splitlines())
                pack_root = work / "installed"
                # 0.9.7-r3: 외부 USB에는 source/를 동봉하지 않고 내부 패키지에도 .S 대응 소스를 남기지 않는다.
                if str(ROOT / "tools") not in sys.path:
                    sys.path.insert(0, str(ROOT / "tools"))
                import package_format as fmt
                outer_map = {n: outer.read(n) for n in outer.namelist() if not n.endswith("/")}
                fmt.verify_no_outer_sources(outer_map)
                self.assertEqual(set(outer_map), fmt.OUTER_INSTALL_MEMBERS)
                self.assertEqual(receipt.get("outer_sources"), 0)
                for name in ("formats.S", "pcm_write.S"):
                    self.assertNotIn("files/native-porter/carplay-audio-formats/" + name, inner.namelist())
                for member in ("bin/lp-native-porter", "files/lp/manifest-native.txt",
                               "files/native-porter/carplay-audio-formats/fragment.fp",
                               "files/native-porter/carplay-audio-formats/formats.bin",
                               "files/native-porter/carplay-audio-formats/pcm_write.bin",
                               "files/native-porter/carplay-audio-formats/recipe.json"):
                    dest = pack_root / member
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    dest.write_bytes(inner.read(member))
                packaged_exec = pack_root / descriptor["patch.4"]["tool"]
                packaged_exec.chmod(0o755)
                args = descriptor["patch.4"]["args"].split()
            candidate = stock / recipe["stock_rel"]
            output = work / "output.so"
            actual = subprocess.run([qemu, packaged_exec, *args, candidate, output],
                                    cwd=pack_root, capture_output=True, timeout=30)
            self.assertEqual(actual.returncode, 0, actual.stderr.decode(errors="replace"))
            self.assertEqual(hashlib.sha256(output.read_bytes()).hexdigest(), audio["output_sha256"])

            incorrect = json.loads(first)
            select_audio(incorrect)["output_sha256"] = "0" * 64
            manifest.write_text(json.dumps(incorrect), encoding="utf-8")
            refused = work / "refused"
            cli("package_usb.py", "--mode", EXTERNAL_MODE, "--verification-only", "--profile", manifest, "--stock", stock, "--output", refused, success=False)
            self.assertFalse(list(refused.glob("*.zip")))


if __name__ == "__main__":
    unittest.main()
