"""완성된 GPM DEX에서 대기열의 도로명과 직접 전송하는 목적지 이름 경로를 구분한다."""
import os
from pathlib import Path
import struct
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "toolchain/chain"))
import dalvik_verify as dv


GPM = "Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;"
MAY_DRAW = ("Lkr/danpung/DanpungNavBridge;", "mayDraw", "(Ljava/lang/Object;)Z")
WRITERS = {"updateTPCrossroadName", "updateTPFlexibleDestinationName"}


class GpmNameGuardTest(unittest.TestCase):
    def check_dex(self, raw):
        image = dv.DexImage(raw, verify_header=True)
        self.assertEqual(image.classes[MAY_DRAW[0]].methods[MAY_DRAW[1:]].access_flags & 9, 9)  # public static
        methods = {key: method for key, method in image.classes[GPM].methods.items() if method.code_off}
        for name in WRITERS:
            method = methods[name, "(Ljava/lang/String;)V"]
            registers, = struct.unpack_from("<H", raw, method.code_off)
            words = struct.unpack_from("<7H", raw, method.code_off + 16)
            calls = {pc: (kind, target) for pc, kind, target in dv._iter_method_ops(image, method.code_off)[1]}
            self.assertEqual(calls[0], ("static", MAY_DRAW), name)
            # {p0} · move-result v0 · if-nez v0(return-void 다음) · return-void
            self.assertEqual((words[0], words[2], *words[3:]), (0x1071, registers - 2, 0x000a, 0x0039, 3, 0x000e), name)
        # 이름 함수는 대기열의 두 메시지만 부른다. 다른 경로가 생기면 여기서 드러난다.
        callers = sorted(target[1] for method in methods.values()
                         for _, _, target in dv._iter_method_ops(image, method.code_off)[1]
                         if target[0] == GPM and target[1] in WRITERS)
        self.assertEqual(callers, sorted(WRITERS))

        # 이름에 Destination이 있어도 이 함수에 대기열이 넘기는 값은 mRoad다.
        queue = image.classes["Lcom/google/android/projection/sink/navigation/a;"]
        handler = queue.methods["handleMessage", "(Landroid/os/Message;)V"]
        calls = [t[1] for _, _, t in dv._iter_method_ops(image, handler.code_off)[1] if t[0] == GPM]
        getter = methods["access$200", f"({GPM})Ljava/lang/String;"]
        fields, _ = dv._iter_method_ops(image, getter.code_off)
        self.assertEqual([t[1] for _, _, t in fields], ["mRoad"])
        for bridge, name in (("access$300", "updateTPFlexibleDestinationName"), ("access$600", "updateTPCrossroadName")):
            self.assertIn(bridge, calls)
            for index, call in enumerate(calls):
                if call == bridge:
                    self.assertEqual(calls[index - 1:index], ["access$200"])
            writer = methods[bridge, f"({GPM}Ljava/lang/String;)V"]
            _, invokes = dv._iter_method_ops(image, writer.code_off)
            self.assertEqual([t for _, _, t in invokes], [(GPM, name, "(Ljava/lang/String;)V")])

        # 0x20으로 온 목적지 이름은 첫 회전 전에도 대기열을 거치지 않고 직접 전송한다.
        turn = methods["onNextTurn", "(Ljava/lang/String;IIII)V"]
        _, calls = dv._iter_method_ops(image, turn.code_off)
        self.assertEqual(sum(t == (GPM, "sendDestName", "()V") for _, _, t in calls), 2)
        self.assertNotIn(MAY_DRAW, [t for _, _, t in calls])
        fields, calls = dv._iter_method_ops(image, methods["sendDestName", "()V"].code_off)
        self.assertIn((GPM, "mDestName", "Ljava/lang/String;"), [t for _, _, t in fields])
        self.assertNotIn(MAY_DRAW, [t for _, _, t in calls])
        cluster = "Lcom/hkmc/cluster/NavigationCluster"
        self.assertIn((cluster + ";", "updateTPFlexibleDestinationName", f"({cluster}$DestinationName;)V"),
                      [t for _, _, t in calls])

    @unittest.skipUnless(os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"), "실제 조립 체인 출력 필요")
    def test_final_firmware_dex(self):
        out = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        for relative in ("usbwifi-existing/HKMC_GPM/HKMC_GPM.dex", "neev040-port/dex/HKMC_GPM.dex"):
            with self.subTest(relative=relative):
                self.check_dex((out / relative).read_bytes())


if __name__ == "__main__":
    unittest.main()
