# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the four assembled AAC/PCM/video bridge sites, plus the router.
The real worker arguments are the contract. No frame contents are captured."""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
BASE = 0x10000
STOP = 0x18000
ANCHOR = 0x19000
CTX = ANCHOR + 128
HIGH = 0x19100
RAW = 0x19200
REPORT = 0x18400
PACKET = 0x18420
QUEUE = 0x18600
RELEASE = 0x18620
WRITE = 0x18640
ROUTE = 0x18660
SLEEP = 0x18680
SENSOR = 0x186a0
OUT = 0x186c0
CLOCK = 0x186e0
LOG = 0x18700
SP = 0x32000
THREAD = 0x24100
PLAYER = 0x24200
SINK = 0x24300
BUFFER = 0x24400


def word(value):
    return struct.pack("<I", value)


class MediaSites(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            from unicorn import Uc, UC_ARCH_ARM, UC_HOOK_CODE, UC_MODE_THUMB, arm_const
        except ImportError as error:
            raise unittest.SkipTest("requires Unicorn and ARM binutils") from error
        cls.reg = arm_const
        cls.regs = [getattr(arm_const, "UC_ARM_REG_R" + str(i)) for i in range(13)]
        env = dict(os.environ)
        usr = Path.home() / ".cache/danpung/arm-binutils-root/usr"
        prefix = "arm-linux-gnueabi-"
        if (usr / "bin" / (prefix + "as")).is_file():
            env["PATH"] = str(usr / "bin") + os.pathsep + env["PATH"]
            env["LD_LIBRARY_PATH"] = str(usr / "lib/x86_64-linux-gnu") + os.pathsep + env.get("LD_LIBRARY_PATH", "")
        if not shutil.which(prefix + "as", path=env["PATH"]):
            raise unittest.SkipTest("ARM binutils")
        symbols = {
            "clock_gettime_plt": CLOCK, "log_plt": LOG, "queue_outgoing": OUT | 1,
            "anchor": ANCHOR, "session_high": HIGH, "raw_state": RAW,
            "video_queue": QUEUE | 1, "video_release": RELEASE | 1,
            "track_write_plt": WRITE, "route_original": ROUTE | 1, "usleep_plt": SLEEP,
        }
        with tempfile.TemporaryDirectory() as work:
            def run(tool, *args):
                return subprocess.check_output([prefix + tool, *args], env=env, cwd=work)
            run("as", "-mthumb", "-mcpu=cortex-a8", "--defsym", "DANPUNG_RAW_TAP=1",
                "-o", "aa.o", ROOT / "src/kr-aanav/transport.S")
            run("ld", "--build-id=none", "-Ttext", hex(BASE), "--unresolved-symbols=ignore-all",
                *(arg for k, v in symbols.items() for arg in ("--defsym", f"danpung_{k}={v}")),
                "-e", "danpung_nav_transport", "-o", "aa", "aa.o")
            run("objcopy", "-O", "binary", "-j", ".text", "aa", "aa.bin")
            code = (Path(work) / "aa.bin").read_bytes()
        table = struct.unpack_from("<4s12I", code, len(code) - 32 - 52)
        if table[0] != b"LFE4" or not all(p & 1 for p in table[1:]):
            raise AssertionError(table)
        cls.entry = [BASE + p for p in table[1:]]
        cls.vm = vm = Uc(UC_ARCH_ARM, UC_MODE_THUMB)
        vm.mem_map(BASE, 0x30000)
        vm.mem_write(BASE, code)
        for address in (REPORT, PACKET, QUEUE, RELEASE, ROUTE, SENSOR, OUT):
            vm.mem_write(address, b"\x70\x47")
        for addr in (WRITE, CLOCK, LOG):
            vm.mem_write(addr, word(0xe12fff1e))
        vm.mem_write(CTX + 20, word(PACKET | 1) + word(REPORT | 1) + word(SENSOR | 1))
        vm.mem_write(HIGH, word(1))
        vm.mem_write(RAW + 4, word(1))  # recording disabled, no raw worker
        vm.mem_write(THREAD + 24, word(PLAYER))
        vm.mem_write(PLAYER + 16, word(SINK))

        def capture(v, at, _size, _data):
            if at in (REPORT, PACKET, QUEUE, RELEASE, WRITE, ROUTE, SENSOR, OUT):
                cls.calls.append((at, tuple(v.reg_read(r) for r in cls.regs[:4]),
                                  v.reg_read(arm_const.UC_ARM_REG_SP)))
                if at == SENSOR:
                    mode, _, _, n = cls.calls[-1][1]
                    v.reg_write(cls.regs[0], n if mode == 0 else cls.consume)
                if at in (REPORT, PACKET):
                    for r in cls.regs[:4] + [cls.regs[12]]:
                        v.reg_write(r, 0x99999999)
        vm.hook_add(UC_HOOK_CODE, capture)

    consume = 0

    def run_entry(self, index, args, present=True, size=None, expected=None):
        self.calls.clear()
        v = self.vm
        v.mem_write(ANCHOR + 16, word(CTX if present else 0))
        registers = [*args, THREAD, 10, THREAD, 11, 12, 13, 14, 15, 16]
        for reg, value in zip(self.regs, registers, strict=True):
            v.reg_write(reg, value)
        v.reg_write(self.reg.UC_ARM_REG_SP, SP)
        v.reg_write(self.reg.UC_ARM_REG_LR, STOP | 1)
        v.mem_write(SP, bytes(range(128)))
        v.mem_write(SP + 36, word(BUFFER))
        if size is not None:
            v.mem_write(SP, word(size) + word(1))
        before = v.mem_read(SP, 128)
        if expected is not None:
            before[:4] = word(expected)
        v.emu_start(self.entry[index], STOP, count=2000)
        self.assertEqual(v.reg_read(self.reg.UC_ARM_REG_PC), STOP)
        self.assertEqual(v.reg_read(self.reg.UC_ARM_REG_SP), SP)
        self.assertEqual([v.reg_read(r) for r in self.regs[4:12]], registers[4:12])
        self.assertEqual(v.mem_read(SP, 128), before)
        self.assertTrue(all(sp % 8 == 0 for _, _, sp in self.calls))

    calls = []

    def test_live_sensor_router_is_borrowed_only_for_our_request_and_batch(self):
        v = self.vm
        router, manager, shared, obj, channel = 0x26000, 0x29000, 0x27000, 0x28000, 17
        v.mem_write(manager + 0x800, word(router))
        v.mem_write(router + channel, bytes([3]))
        v.mem_write(router + 4*67, word(SINK))
        v.mem_write(SINK + 4, bytes([1,channel,0,0]) + word(router) + word(3))
        v.mem_write(shared + 4, word(obj))
        v.mem_write(obj, word(BUFFER) + word(0) + word(4) + word(10))
        v.mem_write(BUFFER + 4, b"\x80\x01\x08\x17\x10\x00")
        rx = (router, channel, shared, 0)
        tx = (manager, channel, 0, BUFFER+4)
        call = (SENSOR, (channel, router, BUFFER+6, 4), SP-56)
        try:
            for taken in (0, 1):
                type(self).consume = taken
                self.run_entry(2, rx)
                self.assertEqual(self.calls[0], call)
                self.assertEqual([c[0] for c in self.calls[1:]], [] if taken else [ROUTE])
                if taken:
                    self.assertEqual(v.reg_read(self.regs[0]), 0)
            self.run_entry(2, rx, False)
            self.assertEqual([c[0] for c in self.calls], [ROUTE])
            v.mem_write(BUFFER + 4, b"\x80\x03")
            self.run_entry(6, tx, size=6)
            self.assertEqual(self.calls, [(SENSOR, (channel+256, router, 0, 0), SP-48), (OUT, tx, SP)])
            for offset, wrong in ((4, bytes([0])), (5, bytes([2])), (8, word(router+4))):
                before = bytes(v.mem_read(SINK+offset, len(wrong)))
                v.mem_write(SINK+offset, wrong)
                v.mem_write(BUFFER + 4, b"\x80\x01")
                self.run_entry(2, rx)
                self.assertEqual([c[0] for c in self.calls], [ROUTE])
                v.mem_write(BUFFER + 4, b"\x80\x03")
                self.run_entry(6, tx, size=6)
                self.assertEqual(self.calls, [(OUT, tx, SP)])
                v.mem_write(SINK+offset, before)
            sdp = b"\0\x06\x0a\x12\x08\x16\x62\x0e\x0a\x0cdpea1:energy"
            v.mem_write(BUFFER, sdp)
            args = (manager, 0, 0, BUFFER)
            self.run_entry(6, args, size=len(sdp), expected=9)
            self.assertEqual(self.calls, [(SENSOR, (0, len(sdp), BUFFER, 9), SP-48), (OUT, args, SP)])
            self.assertEqual(v.mem_read(BUFFER,9), b"\0\x06\x0a\x05\x08\x16\x92\x01\0")
        finally:
            type(self).consume = 0
            v.mem_write(SINK+4, bytes(12))

    def test_forecast_and_full_route_bytes_never_reach_raw_recording(self):
        v = self.vm
        router, shared, obj, slot = 0x26000, 0x27000, 0x28000, 0x2a000
        v.mem_write(router + 7, bytes([9]))
        v.mem_write(router + 4*73, word(SINK))
        v.mem_write(SINK + 12, word(9))
        v.mem_write(shared+4, word(obj))
        v.mem_write(obj, word(BUFFER)+word(0)+word(0)+word(8))
        v.mem_write(RAW, word(1))
        v.mem_write(RAW+28, word(slot))
        try:
            for service,kind in ((9,0x8008),(9,0x8009),(23,0x8023)):
                v.mem_write(router+7,bytes([service]))
                v.mem_write(router+4*(64+service),word(SINK))
                v.mem_write(SINK+12,word(service))
                for bound in (False, True):
                    v.mem_write(RAW+8, word(0))
                    v.mem_write(slot, b"\x41"*64)
                    v.mem_write(BUFFER, struct.pack(">H",kind)+b"foobar")
                    self.run_entry(2,(router,7,shared,0),bound)
                    self.assertEqual(v.mem_read(RAW+8,4),word(1))
                    self.assertEqual(v.mem_read(slot,4),b"LAR1")
                    self.assertEqual(v.mem_read(slot+12,10),struct.pack("<IHHBB",6,0,kind,7,2))
                    self.assertEqual(v.mem_read(slot+24,6),b"AAAAAA")
                    self.assertEqual([c[0] for c in self.calls], ([PACKET] if bound else [])+[ROUTE])
        finally:
            v.mem_write(RAW, word(0)+word(1)+bytes(24))

    def test_callbacks_restore_arguments_and_never_delay_guidance(self):
        args = (0x20200, 0x23400, 1, BUFFER)
        for index, service, target, want in (
            (8, 1, QUEUE, (0, args[0], SP, BUFFER)),
            (9, 1, RELEASE, (1, args[0], SP+32, SLEEP)),
            (10, 20, WRITE, (20, args[0], SP+88, BUFFER)),
            (11, 4, WRITE, (4, args[0], BUFFER, BUFFER)),
            (10, 21, WRITE, None), (11, 5, WRITE, None), (10, 4, WRITE, None), (11, 20, WRITE, None)
        ):
            for present in (True, False):
                self.vm.mem_write(SINK + 12, word(service))
                self.run_entry(index, args, present)
                expected = [(REPORT, want, SP-24)] if want and present else []
                self.assertEqual(self.calls, expected + [(target, args, SP)])
        self.run_entry(9, (args[0], 19, 0, 0))
        self.assertEqual(self.calls, [(RELEASE, (args[0], 19, 0, 0), SP)])

    def test_media_control_includes_the_body_when_raw_logging_is_off(self):
        router, shared, obj = 0x26000, 0x27000, 0x28000
        args = (router, 20, shared, 0)
        v = self.vm
        v.mem_write(router + 20, word(2))
        v.mem_write(router + 4*66, word(SINK))
        v.mem_write(SINK + 12, word(20))
        v.mem_write(shared + 4, word(obj))
        v.mem_write(obj, word(BUFFER) + word(0) + word(4) + word(8))
        for kind in (0x8001, 0x8002, 0x8014, 0x8015, 0, 1):
            v.mem_write(BUFFER + 4, struct.pack(">H", kind) + b"\x10\x01")
            self.run_entry(2, args)
            self.assertEqual(self.calls[-1][0], ROUTE)
            self.assertEqual(self.calls[-1][1][:3], args[:3])
            expected = [(PACKET, (276, kind, BUFFER+6, 2), SP-56)] if kind else []
            if kind == 1:
                expected = []
            self.assertEqual(self.calls[:-1], expected)
        self.assertEqual(bytes(v.mem_read(RAW, 4)), word(0))


if __name__ == "__main__":
    unittest.main()
