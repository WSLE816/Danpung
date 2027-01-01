"""후보 ZIP의 CarPlay 모드, 세션 래치 및 프로세스별 폴백 계약."""
from collections import Counter
import io
import os
from pathlib import Path
import unittest
import zipfile

from toolchain.chain.dalvik_verify import read_dpjni_table
from tools.d_native.elf import JNI_ROWS


def check_fresh_settings(test, lines, *, trial_install=False):
    """Independent CP28/34 oracle for the shipped defaults and a fresh post-install file."""
    expected = {
        "ar_dist_m": "350", "ar_speed": "off", "ar_low_kmh": "30", "ar_low_m": "300",
        "ar_high_kmh": "80", "ar_high_m": "1000", "dist_round": "off", "log": "off",
        "switch_autoplay": "on", "aa_seat_c": "18", "aa_dpi": "216", "aa_buffer": "normal",
        "aa_stock_lanes": "off", "aa_roundabout": "auto", "warn_guard": "on",
        "arrival_hold": "off", "tunnel_guide": "off", "boot_confirm": "off",
        "cp_appearance": "auto", "media_auto_popup": "off", "knob_focus": "off", "cp_scale": "100",
        "cp_dock": "auto", "cp_fps": "60", "cp_nav_db": "0", "cp_demo": "off",
        "music_resume": "off", "nav_focus": "off", "aa_split_cc": "off",
        "aa_split_dpi": "auto", "projection_climate": "on",
    }
    if trial_install:
        expected.update(cp_dock="left", arrival_hold="on", tunnel_guide="on")
    settings = {}
    for line in lines:
        if not line or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        test.assertEqual(sep, "=", line)
        test.assertNotIn(key, settings, "duplicate settings row: " + key)
        settings[key] = value
    test.assertEqual(len(settings), 31)
    test.assertDictEqual(settings, expected)
    return settings


class CarPlayModes(unittest.TestCase):
    def setUp(self):
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if not archive:
            self.skipTest("INCOMPLETE 후보 설치 ZIP 필요")
        self.archive = Path(archive)
        with zipfile.ZipFile(self.archive) as outer:
            payload = outer.read("packages/danpung.zip")
        with zipfile.ZipFile(io.BytesIO(payload)) as package:
            self.defaults = package.read("files/settings-default.conf").decode("utf-8").splitlines()
            libs = [n for n in package.namelist() if n.startswith("files/lib/")
                    and n.endswith("/libDCarPlay.so")]
            self.assertEqual(len(libs), 1)
            self.elf = package.read(libs[0])

    def test_cp34_wireless_standard_mode_and_vspi_theme(self):
        fields = check_fresh_settings(self, self.defaults)
        self.assertTrue({"cp_theme", "cp_climate", "cp_keepbt", "cp_stability",
                         "aa_version", "aa_climate", "cp_climate_theme"}.isdisjoint(fields))
        from tests.core.carplay_mode_replay import replay_modes
        replay_modes(self.archive)

    def test_f09_standard_main_uuid_and_latch_v4(self):
        self.assertTrue(b"last_scr_err" in self.elf, "후보 ARM 런타임에 cp.link v2 마지막 화면 오류 필드 필요")
        from tests.core.carplay_mode_replay import replay_latch
        replay_latch(self.archive)

    def test_cp35_dcarplay_trampoline_fallback(self):
        rows = read_dpjni_table(self.elf, "libDCarPlay.so")
        self.assertEqual(Counter(desc.rsplit("/", 1)[-1] for desc, _, _ in rows),
                         {"DCarPlayBridge;": 25, "DIap2Bridge;": 3}, "후보 JNI 2프로세스 등록표")
        self.assertCountEqual(rows, JNI_ROWS["libDCarPlay.so"])
        for method, expected in (("nativePrimaryTbt", "(IIIIIIIII)I"),
                                 ("nativeVehicle", "(IIII[IJJ)I"),
                                 ("nativeClimateFrame", "(I[I[BJ)I"),
                                 ("nativeVehicleFrame", "(I[BII[IJ)I"),
                                 ("nativeOpackView", "(I[I[B)[B")):
            self.assertEqual([(c, sig) for c, name, sig in rows if name == method],
                             [("Lkr/danpung/dnative/DCarPlayBridge;", expected)], method)
        from tests.core.carplay_mode_replay import replay_fallback
        replay_fallback(self.archive)
