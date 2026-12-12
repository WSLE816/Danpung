"""출고 설정 백엔드에서 은퇴한 CarPlay 안내음 옵션의 이관과 재설정 거부를 재생한다."""
import os
import unittest

from tests.core import test_f11_prop_name_31char_writes as f11


@unittest.skipUnless(os.name == "posix", "DCore 설정 파일 및 링크 검증은 Linux 필요")
class CpNavAudioSettingsTest(unittest.TestCase):
    def test_retired_setting_cannot_change_audio_and_is_cleaned_on_upgrade(self):
        f11.PropNameWritesTest.setUpClass()
        fixture = f11.PropNameWritesTest()
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        flag = fixture.conf / "cp_nav_audio"
        prop = "persist.danpung.cp.navaudio"
        unrelated = fixture.root / "unrelated"
        unrelated.write_text("keep")
        for mode in ("pcm", "grace", "default"):
            with self.subTest(mode=mode):
                (fixture.conf / "settings.conf").write_text(f"ar_dist_m=450\ncp_nav_audio={mode}\n")
                (fixture.live / prop).write_text("2")
                (fixture.disk / prop).write_text("2")
                if mode == "grace":
                    flag.symlink_to(unrelated)
                else:
                    flag.write_text(mode + "\n")
                fixture.run_script("settings.sh", "apply")
                self.assertFalse(flag.exists() or flag.is_symlink())
                self.assertFalse((fixture.disk / prop).exists())
                self.assertEqual((fixture.live / prop).read_text(), "")
                self.assertEqual((fixture.live / "persist.danpung.ar.dist").read_text(), "450")
                self.assertEqual(unrelated.read_text(), "keep")
                flag.symlink_to(unrelated)
                fixture.run_script("control.sh", "set", "cp_nav_audio", mode,
                                   message="은퇴한 설정을 정리했습니다: cp_nav_audio")
                self.assertFalse(flag.exists() or flag.is_symlink())
                self.assertFalse((fixture.disk / prop).exists())
                self.assertEqual((fixture.live / prop).read_text(), "")
                self.assertNotIn("cp_nav_audio=", (fixture.conf / "settings.conf").read_text())
                self.assertEqual(unrelated.read_text(), "keep")
