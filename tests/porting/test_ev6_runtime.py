"""KitKat 실제 링커와 선택형 Rust 어댑터를 사용한 ARM ABI 회귀. 코덱은 합성한다."""
import json
import os
from pathlib import Path
import runpy
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))


class AdapterGuest(unittest.TestCase):
    @unittest.skipUnless(sys.platform == "linux", "Linux KitKat 게스트 필요")
    def test_optional_module_on_real_linker(self):
        from d_native.guest import run_mode, verify_fixture
        from ev6_codec import package_members, HELPER
        from private_vault import find_private_vault

        cache = Path.home() / ".cache/danpung"
        zig = cache / "zig/zig-x86_64-linux-0.17.1/zig"
        qemu = shutil.which("qemu-arm-static")
        vault = find_private_vault(test=True)
        if not vault or not zig.is_file() or not qemu:
            self.skipTest("KitKat 검증 입력과 고정 Zig 및 QEMU 필요")
        fixture = vault / "runtime-fixtures/kitkat19-neev-v039"
        verify_fixture(fixture, "v039")
        driver = ROOT / "toolchain/native-source/build.py"
        compiler = runpy.run_path(str(driver))["rust_object"]
        toolchain = json.loads(driver.with_name("BUILD.json").read_bytes())["toolchain"]
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            root = work / "root"
            lib = root / "system/lib"
            lib.mkdir(parents=True)
            (root / "system/bin").mkdir()
            (root / "dev").mkdir()
            prop = struct.pack("<4I", 20, 0, 0x504f5250, 0xfc6ed0ab)
            (root / "dev/__properties__").write_bytes(prop.ljust(128 * 1024, b"\0"))
            linker = root / "system/bin/linker"
            shutil.copyfile(fixture / "system/bin/linker", linker)
            linker.chmod(0o755)
            for name in ("libc.so", "libdl.so", "liblog.so", "libstdc++.so", "libm.so"):
                shutil.copyfile(fixture / "system/lib" / name, lib / name)
            (lib / "libev6aac.so").write_bytes(package_members(include_adapter=True)[0][HELPER])

            def command(*args):
                env = dict(os.environ, ZIG_GLOBAL_CACHE_DIR=str(work / "cache"),
                           ZIG_LOCAL_CACHE_DIR=str(work / "cache"))
                subprocess.run(args, cwd=work, env=env, check=True, timeout=120)

            cc = [zig, "cc", "-target", "arm-linux-gnueabi", "-mcpu=cortex_a8", "-mfloat-abi=soft",
                  "-ffreestanding", "-fno-sanitize=all", "-fPIC", "-fno-stack-protector", "-Oz", "-c"]
            ld = [zig, "ld.lld", "-m", "armelf_linux_eabi", "--hash-style=sysv", "--no-rosegment",
                  "--build-id=none", "-z", "defs"]
            command(*cc, ROOT / "src/d-native/guest/start.S", "-o", "start.o")
            command(*cc, ROOT / "src/ev6aac/ev6aac.c", "-o", "caller.o")
            command(*ld, "-pie", "--dynamic-linker=/system/bin/linker", "-e", "_start", "-o", "host",
                    "start.o", "caller.o", "-L", lib, "-lc", "-ldl")
            run_mode(work, qemu, "missing", 0)
            provider = Path(__file__).with_name("ev6_mock_codec.rs").resolve()
            command(*compiler(toolchain, provider, work / "mock.o"))
            for name in ("libopus.so", "libbt-codec_aac_dec.so", "libstagefright_soft_aacdec.so"):
                command(*ld, "-shared", "-soname", name, "-o", lib / name, "mock.o")
                if name != "libopus.so":
                    run_mode(work, qemu, "codec-" + name, 0)
