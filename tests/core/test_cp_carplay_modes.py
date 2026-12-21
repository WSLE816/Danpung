"""후보 ZIP의 CarPlay 모드, 세션 래치 및 프로세스별 폴백 계약."""
from collections import Counter
import io
import os
from pathlib import Path
import unittest
import zipfile

from toolchain.chain.dalvik_verify import read_dpjni_table


class CarPlayModes(unittest.TestCase):
    def setUp(self):
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if not archive:
            self.skipTest("INCOMPLETE 후보 설치 ZIP 필요")
        self.archive = Path(archive)
        with zipfile.ZipFile(self.archive) as outer:
            payload = outer.read("packages/danpung.zip")
        with zipfile.ZipFile(io.BytesIO(payload)) as package:
            self.defaults = package.read("files/settings-default.conf").splitlines()
            libs = [n for n in package.namelist() if n.startswith("files/lib/")
                    and n.endswith("/libDCarPlay.so")]
            self.assertEqual(len(libs), 1)
            self.elf = package.read(libs[0])

    def test_cp34_wireless_standard_mode_and_vspi_theme(self):
        fields = [line.partition(b"=")[0] for line in self.defaults if line and not line.startswith(b"#")]
        self.assertEqual(len(fields), 24)
        self.assertTrue({b"cp_theme", b"cp_climate", b"cp_keepbt", b"cp_stability",
                         b"aa_version", b"aa_climate", b"cp_climate_theme"}.isdisjoint(fields))
        from tests.core.carplay_mode_replay import replay_modes
        replay_modes(self.archive)

    def test_f09_standard_main_uuid_and_latch_v4(self):
        self.assertTrue(b"last_scr_err" in self.elf, "후보 ARM 런타임에 cp.link v2 마지막 화면 오류 필드 필요")
        from tests.core.carplay_mode_replay import replay_latch
        replay_latch(self.archive)

    def test_cp35_dcarplay_trampoline_fallback(self):
        rows = read_dpjni_table(self.elf, "libDCarPlay.so")
        self.assertEqual(Counter(desc.rsplit("/", 1)[-1] for desc, _, _ in rows),
                         {"DCarPlayBridge;": 16, "DIap2Bridge;": 3}, "후보 JNI 2프로세스 등록표")
        self.assertEqual([(c, sig) for c, name, sig in rows if name == "nativePrimaryTbt"],
                         [("Lkr/danpung/dnative/DCarPlayBridge;", "(IIIIIIIII)I")])
        from tests.core.carplay_mode_replay import replay_fallback
        replay_fallback(self.archive)
