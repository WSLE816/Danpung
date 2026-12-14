# SPDX-License-Identifier: GPL-3.0-or-later
"""Replay the restored CarPlay Core's initial SETUP and both OEM beacon guards.

Use DANPUNG_CP_TEST_ARCHIVE with DANPUNG_HISTORY_CHAIN_OUT for an installed
candidate, or DANPUNG_CONTROL_CORE for a source-assembled Core ELF. The mock
implements the synchronous Rust decision only. No phone or sockets are used.
"""
import struct
import unittest

from tests.core.test_screen_deadlines import _find_candidate_core, _import_unicorn


BASE, STACK, CTX, CALLBACK = 0x100000, 0x180000, 0x160000, 0x170000
REQUEST, SESSION = 0x12000000, 0x150000


class InitialOffer(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.unicorn, cls.arm = _import_unicorn()
        path = _find_candidate_core()
        if not cls.unicorn or not path:
            raise unittest.SkipTest("restored CarPlay Core and Unicorn required")
        cls.elf = path.read_bytes()

    def core(self):
        uc = self.unicorn.Uc(self.unicorn.UC_ARCH_ARM, self.unicorn.UC_MODE_THUMB)
        uc.mem_map(BASE, 0x100000)
        phoff = struct.unpack_from("<I", self.elf, 28)[0]
        stride, count = struct.unpack_from("<HH", self.elf, 42)
        for i in range(count):
            typ, off, va, _, size = struct.unpack_from("<5I", self.elf, phoff + i * stride)
            if typ == 1:
                uc.mem_write(BASE + va, self.elf[off:off + size])
                if self.elf[off + size - 32:off + size - 24] == b"DPTRMP02":
                    delta = struct.unpack_from("<i", self.elf, off + size - 4)[0]
                    self.anchor = BASE + va + size - 32 + delta
        uc.reg_write(self.arm.UC_ARM_REG_SP, STACK)
        return uc

    def offer(self, low, high, bound, decline):
        uc, a = self.core(), self.arm
        uc.reg_write(a.UC_ARM_REG_C1_C0_2, uc.reg_read(a.UC_ARM_REG_C1_C0_2) | 0xF00000)
        uc.reg_write(a.UC_ARM_REG_FPEXC, 0x40000000)
        uc.mem_write(self.anchor + 16, struct.pack("<I", CTX if bound else 0))
        uc.mem_write(CTX + 64, struct.pack("<I", CALLBACK | 1))
        uc.mem_write(CALLBACK, b"\x70\x47")  # Thumb bx lr
        uc.mem_write(STACK + 0x70, struct.pack("<I", REQUEST))
        gp = [getattr(a, f"UC_ARM_REG_R{i}") for i in range(13)]
        fp = [getattr(a, f"UC_ARM_REG_D{i}") for i in range(8)]
        values = {r: 0x111000 + i for i, r in enumerate(gp + fp)}
        values.update({gp[0]: low, gp[1]: high, gp[11]: SESSION})
        for reg, value in values.items():
            uc.reg_write(reg, value)
        uc.reg_write(a.UC_ARM_REG_APSR, 0x38000000)  # preserve C/V/Q
        events = []

        def observe(cpu, pc, size, data):
            if pc == CALLBACK:
                self.assertEqual(cpu.reg_read(gp[0]), CTX)
                event = cpu.reg_read(gp[1])
                self.assertEqual(event % 8, 0)
                kind, key, offer, decision, *tail = struct.unpack("<16I", cpu.mem_read(event, 64))
                events.append((kind, key, offer))
                self.assertFalse(any(tail))
                self.assertEqual(struct.unpack("<II", cpu.mem_read(decision, 8)), (REQUEST, 0))
                if decline:
                    cpu.mem_write(decision + 4, struct.pack("<I", 1))
                # An ordinary AAPCS callee may clobber volatile GP, VFP and condition flags.
                for reg in [*gp[:4], gp[12], *fp]:
                    cpu.reg_write(reg, 0)
                cpu.reg_write(a.UC_ARM_REG_APSR, 0)
            if pc in (BASE + 0x12266, BASE + 0x12406):
                cpu.emu_stop()

        uc.hook_add(self.unicorn.UC_HOOK_CODE, observe)
        uc.emu_start(BASE + 0x1225F, 0, count=128)
        self.assertEqual(events, [(0x8A, SESSION, low | high)] if bound else [])
        result = 0 if bound and decline else low | high
        self.assertEqual(uc.reg_read(a.UC_ARM_REG_PC), BASE + (0x12406 if result else 0x12266))
        self.assertEqual(uc.reg_read(a.UC_ARM_REG_SP), STACK)
        self.assertEqual(uc.reg_read(a.UC_ARM_REG_LR), BASE + 0x12263)
        nz = (result & 0x80000000) | (0 if result else 0x40000000)
        self.assertEqual(uc.reg_read(a.UC_ARM_REG_APSR) & 0xF8000000, nz | 0x38000000)
        values[gp[7]] = result
        for reg, value in values.items():
            self.assertEqual(uc.reg_read(reg), value, f"ARM register {reg}")

    def test_offer_fallback_and_explicit_decline(self):
        for low, high in ((0, 0), (1, 0), (0, 0x80000000)):
            for bound, decline in ((False, False), (True, False), (True, True)):
                with self.subTest(low=low, high=high, bound=bound, decline=decline):
                    self.offer(low, high, bound, decline)

    def test_oem_idle_and_active_skip_beacon_only_work_when_no_socket(self):
        # Both branches test the same optional socket. With -1 the OEM keeps its initial TCP settings.
        for start, without_socket, with_socket in ((0xD9AE, 0xDA18, 0xD9BA), (0xDA3A, 0xDA5C, 0xDA46)):
            for fd in (-1, 7):
                with self.subTest(start=hex(start), fd=fd):
                    uc = self.core()
                    uc.reg_write(self.arm.UC_ARM_REG_R10, SESSION)
                    uc.mem_write(SESSION + 0x15DC, struct.pack("<i", fd))
                    uc.emu_start(BASE + start + 1, 0, count=5)
                    target = without_socket if fd < 0 else with_socket
                    self.assertEqual(uc.reg_read(self.arm.UC_ARM_REG_PC), BASE + target)
