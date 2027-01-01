# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the actual KitKat CarPlayService registration, including the disabled branch."""
import io
import json
import os
from pathlib import Path
import struct
import unittest
import zipfile

from tests.core.candidate_artifacts import native_outputs, verified_image
from toolchain.chain.dalvik_verify import _iter_method_ops_detailed
from tools.package_format import OFFICIAL_PROFILES


class CarPlayServiceStart(unittest.TestCase):
    def test_cp40_carplay_service_knob_boolean_arguments(self):
        archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        if not archive:
            # Bare checkout. Strict qualification always takes the archive branch.
            root = Path(__file__).resolve().parents[2] / "src/kr-usbwifi-existing"
            records = json.loads((root / "hooks.json").read_bytes())["hooks"]
            hook, = [h for h in records if h["kind"] == "map-cp-register"]
            snippet = (root / hook["fragment"]).read_text(encoding="utf-8")
            self.assertIn("    const/4 v0, 0x1\n    move/16 v33, v0\n    move/16 v34, v0\n", snippet)
            self.assertIn(":danpung_map_focus_only\n    const/4 v0, 0x1\n    move/16 v20, v0", snippet)
            return

        checked = []
        with zipfile.ZipFile(archive) as usb, zipfile.ZipFile(io.BytesIO(usb.read("packages/danpung.zip"))) as pkg:
            for model, data in native_outputs(archive, pkg, "HKMC_DiPO"):
                with self.subTest(profile=model):
                    self.check_registration(verified_image(data))
                checked.append(model)
        self.assertCountEqual(checked, OFFICIAL_PROFILES)

    def check_registration(self, image):
        service = "Lcom/daudio/app/dipo/telechips/CarPlayService;"
        knob = ("Lkr/danpung/usbexisting/MapActions;", "knob", "(Ljava/lang/Object;)I")
        method, = [fn for (name, _), fn in image.classes[service].methods.items() if name == "createCarPlay"]
        _, calls, _, errors = _iter_method_ops_detailed(image, method.code_off)
        self.assertFalse(errors)
        pc, = [pc for pc, _, ref, _, _ in calls if ref == knob]
        sink, = [pc for pc, _, ref, _, _ in calls if ref[:2] == (service, "TccCarPlayNativeMethod_Create")]
        regs, ins, _, _, _, count = struct.unpack_from("<4H2I", image.data, method.code_off)
        words = struct.unpack_from(f"<{count}H", image.data, method.code_off + 16)
        p0 = regs - ins
        self.assertEqual(words[pc - 4:pc], (0x2102, p0 + 30, 0x2202, p0 + 31))
        self.assertEqual(words[pc], 0x0177)     # invoke-static/range {p0 .. p0}
        self.assertEqual(words[pc + 2], p0)
        # An integer from shr-int/lit8 can be 0 or 1 but its verifier type is
        # still Integer. Both branches must pass a Boolean to the OEM call.
        # The VM verifies even the branch a disabled knob will never take.
        self.assertEqual(words[pc + 3:pc + 21], (
            0x000a,               # move-result v0
            0x0038, 17,           # disabled -> keep all three OEM parameters
            0x00e1, 0x0100,       # shr-int/lit8 v0, v0, 1
            0x0038, 9,            # focus only -> keep Home and Back
            0x1012,               # const/4 v0, 1
            0x0003, 33, 0,        # move/16 v33, v0
            0x0003, 34, 0,        # move/16 v34, v0
            0x1012,               # const/4 v0, 1
            0x0003, 20, 0,        # move/16 v20, v0
        ))
        # The remainder of the range setup only copies later arguments.
        self.assertGreater(sink, pc + 21)
        self.assertEqual((words[sink], words[sink + 2]), (0x3b76, 2))
        tail = words[pc + 21:sink]
        self.assertEqual(len(tail) % 2, 0)
        for move in tail[::2]:
            self.assertIn(move & 255, (0x02, 0x05))
            self.assertGreater(move >> 8, 34)
