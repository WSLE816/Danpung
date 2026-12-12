"""AA 구조 명세를 실제 ARM 링커와 기준 펌웨어로 독립 재생한다."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault, native_plans_dir
import aa_pic
import build_aa_fingerprints
import asm_package_rows
import projection_source_plans
sys.path.insert(0, str(Path(__file__).resolve().parent))
from aa_plt_fixture import blx, independently_shift_plt, receiver_call_variants
from elf_shift import move_program_headers
from build_cp_fingerprints import arm_branch


def message_route_cases(stock, legacy):
    """V040의 무변경 인접 BL부터 두 로컬 함수와 PLT까지 각각 손상한다."""
    pc, old = 0xb2d66, 0xe150e
    release = arm_branch(stock[pc+6:pc+10], pc+6)
    buffer = arm_branch(stock[release+8:release+12], release+8)
    yield "v040", stock, True
    for name, at in (
        ("route-bl", pc+2), ("neighbor-bl", pc+8),
        ("release-entry", release), ("release-call", release+10),
        ("buffer-entry", buffer), ("free-plt", buffer+38),
        ("delete-first", buffer+52), ("delete-last", buffer+62),
    ):
        broken = bytearray(stock)
        broken[at] ^= 2
        yield name, broken, False
    # Restoring the old accepted window would send BL into the middle of
    # the new helper. Digest matching alone would accept it.
    broken = bytearray(stock)
    broken[pc+6:pc+10] = legacy[old+6:old+10]
    yield "v039-displacement", broken, False
    broken = bytearray(stock)
    broken[pc-112:pc-84] = legacy[old-12:old+16]
    yield "ambiguous-v039-v040", broken, False
    broken = bytearray(stock)
    broken[pc-15] = 0xbf
    broken[pc-13] = 0xf0
    yield "mid-instruction", broken, False


class AaFingerprintTest(unittest.TestCase):
    def test_arm_porter_v040_message_route(self):
        qemu = (os.environ.get("DANPUNG_TEST_QEMU") or shutil.which("qemu-arm-static")
                or str(Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static"))
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        base = vault / "stock/hyundai/neev/kor"
        inputs = [base / version / "system/lib" / build_aa_fingerprints.SONAME
                  for version in ("261103", "260902")]
        if not shutil.which(qemu) or not all(p.is_file() for p in inputs):
            self.skipTest("QEMU ARM 및 국내형 아이오닉 5 V039·V040 수신기 필요")
        stock, legacy = [p.read_bytes() for p in inputs]
        self.assertEqual(hashlib.sha256(stock).hexdigest(),
                         "471012b41c7eed0116e2dd881c99fd9cfbb63204bc13dcc6097d6cafdc1e546b")
        members, manifest = projection_source_plans.bundle("aa-receiver")
        with tempfile.TemporaryDirectory() as tmp:
            cwd = Path(tmp)
            for key, value in members.items():
                path = cwd / key
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(value)
            exe = asm_package_rows.stage_portable_tool(cwd, manifest)
            command = [qemu, exe, "fragment", "aa-receiver"]
            src, dest, repeat = [cwd / name for name in ("in", "out", "repeat")]
            for label, image, valid in message_route_cases(stock, legacy):
                with self.subTest(label=label):
                    src.write_bytes(image)
                    dest.write_bytes(b"prior")
                    run = subprocess.run([*command, src, dest], cwd=cwd, capture_output=True, timeout=60)
                    self.assertEqual(run.returncode, 0 if valid else 2, run.stderr)
                    self.assertEqual(src.read_bytes(), image)
                    if valid:
                        self.assertEqual(hashlib.sha256(dest.read_bytes()).hexdigest(),
                                         "b3ac8e9851db47c27b373b7f5c74c1356acd3f0157c1174019e212818fbf081d")
                        subprocess.run([*command, dest, repeat], cwd=cwd, check=True, timeout=60)
                        self.assertEqual(repeat.read_bytes(), dest.read_bytes())
                    else:
                        self.assertEqual(dest.read_bytes(), b"prior")

    def test_arm_porter_named_targets_and_phdr(self):
        qemu = os.environ.get("DANPUNG_TEST_QEMU") or shutil.which("qemu-arm-static")
        if not qemu:
            cached = Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static"
            qemu = str(cached) if cached.is_file() else None
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        original = vault / "stock/hyundai/neev/kor/260902/system/lib" / build_aa_fingerprints.SONAME
        plans = native_plans_dir()
        if not qemu or not original.is_file() or not (plans / "aa-receiver/feature.bin").is_file():
            self.skipTest("QEMU ARM, 기준 펌웨어 및 소스 링크 결과 필요")
        stock = original.read_bytes()
        layout = json.loads((plans / "aa-receiver/source_plan.json").read_bytes())
        sites = {r["name"]: r["offset"] for r in layout["sites"]}
        specs = build_aa_fingerprints.Elf(stock)
        wrong_import = bytearray(stock)
        pc = sites["version-request"]-8
        wrong_import[pc:pc+4] = blx(pc, specs.bindings["plt:_ZdaPv"])
        bad_veneer = bytearray(stock)
        # Keep the original B.W and named operand, change the target's interworking instruction.
        thunk = struct.pack("<3I", 0x46c04778, 0xe59fc000, 0xe08cf00f)
        plt = specs.bindings["plt:_ZdlPv"]
        veneer = next(at for at in range(0, len(stock)-16, 4) if stock.startswith(thunk, at)
                      and (at+16+aa_pic.word(stock, at+12)) & 0xffffffff == plt)
        bad_veneer[veneer] ^= 1
        members, manifest = projection_source_plans.bundle("aa-receiver")
        with tempfile.TemporaryDirectory() as tmp:
            cwd = Path(tmp)
            for key, value in members.items():
                path = cwd / key
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(value)
            exe = asm_package_rows.stage_portable_tool(cwd, manifest)
            cases = [("independent-plt", independently_shift_plt(stock), True),
                     ("phdr", move_program_headers(stock), True), ("wrong-import", wrong_import, False),
                     ("veneer-instruction", bad_veneer, False), *receiver_call_variants(stock, split=False)]
            ceev = vault / "stock/hyundai/ceev/kor/260902/system/lib" / build_aa_fingerprints.SONAME
            if ceev.is_file():
                cases.extend(("split-" + name, blob, valid)
                             for name, blob, valid in receiver_call_variants(ceev.read_bytes(), split=True))
            for label, image, valid in cases:
                with self.subTest(label=label):
                    src, dest, retry = (cwd / (label+x) for x in ("-in", "-out", "-again"))
                    src.write_bytes(image)
                    cmd = [qemu, exe, "fragment", "aa-receiver"]
                    ran = subprocess.run([*cmd, src, dest], cwd=cwd, capture_output=True, timeout=60)
                    self.assertEqual(ran.returncode, 0 if valid else 2, ran.stderr)
                    self.assertEqual(src.read_bytes(), image)
                    self.assertEqual(dest.exists(), valid)
                    if valid:
                        subprocess.run([*cmd, dest, retry], cwd=cwd, check=True, timeout=60)
                        self.assertEqual(retry.read_bytes(), dest.read_bytes())
            source = cwd / "link-source"
            source.symlink_to(original)
            output = cwd / "link-output"
            output.write_bytes(b"prior")
            run = subprocess.run([*cmd, source, output], cwd=cwd, capture_output=True, timeout=60)
            self.assertEqual(run.returncode, 2)
            self.assertEqual(output.read_bytes(), b"prior")
            self.assertEqual(original.read_bytes(), stock)

    def test_zero_link_and_structural_recipe(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        stock = vault / "stock/hyundai/neev/kor/260902/system/lib" / build_aa_fingerprints.SONAME
        plans = native_plans_dir()
        assembler = Path.home() / ".cache/danpung/arm-binutils-root/usr/bin/arm-linux-gnueabi-as"
        if not assembler.is_file():
            found = shutil.which("arm-linux-gnueabi-as")
            if not found:
                self.skipTest("ARM binutils 필요")
            assembler = Path(found)
        if not stock.is_file() or not (plans / "aa-receiver/feature.bin").is_file():
            self.skipTest("기준 V039 수신기 및 소스 링크 결과 필요")
        env = dict(os.environ)
        libs = assembler.parent.parent / "lib/x86_64-linux-gnu"
        if libs.is_dir():
            env["LD_LIBRARY_PATH"] = str(libs) + os.pathsep + env.get("LD_LIBRARY_PATH", "")
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp)
            obj = target / "transport.o"
            elf = target / "transport.elf"
            pic = target / "transport.bin"
            subprocess.run([assembler, "-mthumb", "-mcpu=cortex-a8", "--defsym", "DANPUNG_RAW_TAP=1", "-o",
                            obj, ROOT / "src/kr-aanav/transport.S"], env=env, check=True)
            subprocess.run([assembler.with_name("arm-linux-gnueabi-ld"), "--build-id=none", "-Ttext", "0",
                            "--emit-relocs", "--unresolved-symbols=ignore-all", "-e", "danpung_nav_transport",
                            "-o", elf, obj], env=env, check=True)
            subprocess.run([assembler.with_name("arm-linux-gnueabi-objcopy"), "-j", ".text", "-O", "binary",
                            elf, pic], env=env, check=True)
            zero = pic.read_bytes()
            rels = aa_pic.transport_relocations(elf.read_bytes(), zero)
            spec, rust = build_aa_fingerprints.generate(stock, plans / "aa-receiver", zero, rels)
            self.assertEqual(spec, (ROOT / "toolchain/native-recipes/aa-receiver/recipe.json").read_bytes())
            self.assertEqual(rust, (ROOT / "src/kr-livepatch/native-porter/src/aa_fingerprints.rs").read_bytes())
            doc = json.loads(spec)
            self.assertTrue(all(a["required_matches"] == 1 for a in doc["anchors"]))
            self.assertEqual(len(set(role for _, role in rels)), len(doc["aanav_table"]))
            self.assertEqual(len(doc["upstream_table"]["entries"]), 5)
