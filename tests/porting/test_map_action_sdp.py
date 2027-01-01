# SPDX-License-Identifier: GPL-3.0-or-later
"""Run the actual dual-service Thumb code with a stub only for Android logging."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
HEADER = b"\0\x06"
# V039/V040 use service 21 for wireless AAC guidance, alongside media 20.
# The service number differs from the CarIntent field number (18).
INTENT = b"\x0a\x05\x08\x16\x92\x01\0"
GUIDANCE = b"\x0a\x06\x08\x15\x1a\x02\x08\x01"
OTHER = b"\x0a\x04\x08\x02\x12\0"
CLIMATE = b"\x0a\x05\x08\x0d\xba\x01\0"


def vendor(service, name):
    inner = bytes((8, service, 0x62, len(name)+2, 10, len(name))) + name
    return bytes((10, len(inner))) + inner


CC = vendor(13, b"dpcc1:" + CLIMATE.hex().encode())
CI = vendor(22, b"dpea1:")


class IntentServiceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            from unicorn import Uc, UC_ARCH_ARM, UC_MODE_THUMB
        except ImportError as exc:
            raise unittest.SkipTest("requires Unicorn") from exc
        tool = "arm-linux-gnueabi-"
        env = dict(os.environ)
        root = Path.home()/".cache/danpung/arm-binutils-root/usr"
        if (root/"bin"/(tool+"as")).is_file():
            env["PATH"] = str(root/"bin") + os.pathsep + env["PATH"]
            env["LD_LIBRARY_PATH"] = str(root/"lib/x86_64-linux-gnu") + os.pathsep + env.get("LD_LIBRARY_PATH", "")
        if not shutil.which(tool+"as", path=env["PATH"]):
            raise unittest.SkipTest("requires ARM binutils")
        with tempfile.TemporaryDirectory() as work:
            def run(name, *args):
                return subprocess.check_output([tool+name, *args], env=env, cwd=work)
            run("as", "-mthumb", "-mcpu=cortex-a8", "--defsym", "DANPUNG_RAW_TAP=1",
                "-o", "aa.o", ROOT/"src/kr-aanav/transport.S")
            run("ld", "--build-id=none", "-Ttext", "0x10000", "--unresolved-symbols=ignore-all",
                "--defsym", "danpung_log_plt=0x17ff1", "-e", "danpung_nav_transport", "-o", "aa", "aa.o")
            run("objcopy", "-O", "binary", "-j", ".text", "aa", "aa.bin")
            code = (Path(work)/"aa.bin").read_bytes()
            cls.start, = (int(z.split()[0], 16) for z in run("nm", "aa").decode().splitlines()
                          if z.endswith(" danpung_sdp_with_intent"))
        cls.vm = Uc(UC_ARCH_ARM, UC_MODE_THUMB)
        cls.vm.mem_map(0x10000, 0x20000)
        cls.vm.mem_write(0x10000, code)
        cls.vm.mem_write(0x17ff0, b"\x70\x47")  # bx lr

    def rewrite(self, message):
        from unicorn.arm_const import (UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_SP,
                                        UC_ARM_REG_LR, UC_ARM_REG_PC)
        vm = self.vm
        full = HEADER + message
        # Bound the input at the end of mapped memory. Make any overread fail.
        address = 0x30000 - len(full)
        vm.mem_write(address-8, b"canary!!" + full)
        for k, v in ((UC_ARM_REG_R0, address), (UC_ARM_REG_R1, len(full)),
                     (UC_ARM_REG_SP, 0x1fff0), (UC_ARM_REG_LR, 0x17fe1)):
            vm.reg_write(k, v)
        vm.emu_start(self.start | 1, 0x17fe0, count=100000)
        self.assertEqual(vm.reg_read(UC_ARM_REG_PC), 0x17fe0)
        self.assertEqual(vm.reg_read(UC_ARM_REG_SP), 0x1fff0)
        n = vm.reg_read(UC_ARM_REG_R0)
        self.assertLessEqual(n, len(full))
        self.assertGreaterEqual(n, 2)
        self.assertEqual(bytes(vm.mem_read(address-8, 10)), b"canary!!" + HEADER)
        return bytes(vm.mem_read(address+2, n-2)) if n > 2 else b""

    def test_no_collision_with_real_wireless_guidance(self):
        for body, want in [(CI + GUIDANCE, INTENT + GUIDANCE),
                           (GUIDANCE + CI + CC, GUIDANCE + INTENT + CLIMATE),
                           (GUIDANCE + CC + CI, GUIDANCE + CLIMATE + INTENT)]:
            self.assertEqual(self.rewrite(body), want)
        self.assertEqual(self.rewrite(GUIDANCE + CC), GUIDANCE + CLIMATE)
        old = vendor(21, b"dpea1:")
        self.assertEqual(self.rewrite(old + GUIDANCE), old + GUIDANCE)

    def test_combined_and_standalone(self):
        for block, want in [(b"", b""), (CC, CLIMATE), (CI, INTENT),
                            (CC+CI, CLIMATE+INTENT), (CI+CC, INTENT+CLIMATE)]:
            for pos in (b"", OTHER, b"\x10\x01"):
                self.assertEqual(self.rewrite(pos+block+OTHER), pos+want+OTHER)

    def test_ambiguous_or_unrelated_carriers_never_claim_climate(self):
        for bad in (INTENT, CI, vendor(22, b"other!"), vendor(22, b"dpea2:"),
                    b"\x0a\x04\x08\x16\x08\x16", b"\x0a\x03\x08\x96\0",
                    b"\x0a\x04\x12\0\x08\x16"):
            self.assertEqual(self.rewrite(CI+CC+bad), CI+CLIMATE+bad)
            self.assertEqual(self.rewrite(bad+CC+CI), bad+CLIMATE+CI)
        for unknown in (vendor(12, b"dpea1:"), vendor(13, b"dpea1:"), vendor(22, b"dpea1:!")):
            self.assertEqual(self.rewrite(unknown+CC), unknown+CLIMATE)
        self.assertEqual(self.rewrite(CI+CC+CC), INTENT)  # existing duplicate CC suppression
        self.assertEqual(self.rewrite(CI+vendor(13, b"dpcc1:bad")), INTENT)

    def test_energy_carrier_makes_room_even_when_climate_is_off(self):
        large = vendor(22, b"dpea1:energy")
        self.assertEqual(len(large), 20)
        for tail in (b"", GUIDANCE, CC, GUIDANCE+CC):
            self.assertEqual(self.rewrite(large+tail), self.rewrite(CI+tail))
            self.assertEqual(self.rewrite(tail+large), self.rewrite(tail+CI))
        for bad in (large+CI, CI+large, large+large, large[:-1]+b"X"):
            self.assertEqual(self.rewrite(bad), bad)
        for size in range(1, len(large)):
            self.assertEqual(self.rewrite(large[:size]), large[:size])

    def test_truncated_lengths(self):
        for i in range(1, len(CI)):
            self.assertEqual(self.rewrite(CC+CI[:i]), CC+CI[:i])
        for bad in (b"\x0a\x80", b"\x0a\xff\xff\xff\xff\x7f", b"\x0a\x01\x80",
                    b"\x0a\x03\x08\x16\x80", b"\x0a\x08\x08\x16"):
            self.assertEqual(self.rewrite(CI+bad), CI+bad)


if __name__ == "__main__":
    unittest.main()
