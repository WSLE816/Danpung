"""AA 분할 화면의 새 배치 값을 순정이 화면에 넘기기 전에 1280으로 고친다."""
import os
from pathlib import Path
import struct
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "toolchain/chain"))
import dalvik_verify as dv
import dex_stages


ACTIVITY = "Lcom/google/android/projection/sink/ui/MainActivity;"
SIDE = "Lkr/danpung/DanpungAaSide;"
FIT = (SIDE, "fitSplitParams", "(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;)V")
APPLY = ("Landroid/view/View;", "setLayoutParams", "(Landroid/view/ViewGroup$LayoutParams;)V")
SPLIT = {"aF", "aG"}  # 아랍어·페르시아어의 오버레이 배치, 그 밖의 언어


class GpmSplitWidthTest(unittest.TestCase):
    def test_hooks(self):
        hooks = [h for h in dex_stages.STOCK_RESTORE_HOOKS["HKMC_GPM"] if h["class_path"] == ACTIVITY[1:-1] + ".smali"]
        self.assertEqual([(h["id"], h["method"], h["body_sha256"], h["fragment"]) for h in hooks], [
            ("lanes.gpm-aa-split-overlay", "aF()V",
             "8c9627bc65e83e949f04022a63c8bcbd2cbd6ba96f8ce232b57328fb1c3b862d", "gpm-aa-split-width"),
            ("lanes.gpm-aa-split-device", "aG()V",
             "4804d1f658fcb5b3770e4f65849aa857a6602c1a4f68d6f76acfb129cab56d9e", "gpm-aa-split-width"),
        ])
        for hook in hooks:
            # 화면을 v1에 올린 뒤, 완성된 배치 값 v0을 넘기기 직전에 들어간다.
            surface, apply = [s for s in hook["anchor"].splitlines() if s]
            self.assertEqual(surface.strip(), f"iget-object v1, p0, {ACTIVITY}->iS:Landroid/view/SurfaceView;")
            self.assertEqual(apply.strip(), "invoke-virtual {v1, v0}, " + "%s->%s%s" % APPLY)
            self.assertEqual(hook["at"], "inside:" + surface + "\n\n")
        self.assertEqual(dex_stages.STOCK_RESTORE_FRAGMENTS["gpm-aa-split-width"],
                         "    invoke-static {v1, v0}, " + "%s->%s%s" % FIT + "\n\n")

    def check_dex(self, raw):
        image = dv.DexImage(raw, verify_header=True)
        self.assertIn(FIT[1:], image.classes[SIDE].methods)
        self.assertEqual(image.classes[SIDE].methods[FIT[1:]].access_flags & 9, 9)  # public static
        narrow, applied = set(), []
        for (name, _), method in image.classes[ACTIVITY].methods.items():
            if not method.code_off:
                continue
            size, = struct.unpack_from("<I", raw, method.code_off + 12)
            words = struct.unpack_from(f"<{size}H", raw, method.code_off + 16)
            if any(op & 0xff == 0x13 and value == 1240 for op, value in zip(words, words[1:])):
                narrow.add(name)  # const/16
            calls = {pc: (kind, target) for pc, kind, target in dv._iter_method_ops(image, method.code_off)[1]}
            for pc, (_, target) in calls.items():
                if target != APPLY:
                    continue
                applied.append(name)
                if name in SPLIT:
                    self.assertEqual(calls.get(pc - 3), ("static", FIT), name)
                    # 두 호출 모두 35c 형식이고 인수는 차례로 v1, v0이다.
                    self.assertEqual((words[pc - 3], words[pc - 1], words[pc], words[pc + 2]), (0x2071, 1, 0x206e, 1), name)
                else:
                    self.assertNotIn(("static", FIT), calls.values(), name)
        # 1240을 쓰거나 화면 크기를 바꾸는 순정 경로가 늘면 여기서 드러난다. aE는 전체 화면이다.
        self.assertEqual(narrow, SPLIT)
        self.assertEqual(sorted(applied), ["aE", "aF", "aG"])

    @unittest.skipUnless(os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"), "실제 조립 체인 출력 필요")
    def test_final_firmware_dex(self):
        out = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        for relative in ("usbwifi-existing/HKMC_GPM/HKMC_GPM.dex", "neev040-port/dex/HKMC_GPM.dex"):
            with self.subTest(relative=relative):
                self.check_dex((out / relative).read_bytes())
