"""TD-012. 기록 서비스가 직접 쓴 오디오 표본이 USB ZIP에 그대로 남는지 확인한다."""
import os
from pathlib import Path
import subprocess
import tempfile
import time

from tests.core.log_roundtrip import LogRoundTrip


# dumpsys 출력에서 기록기가 읽는 줄만 지어낸 값으로 만든다.
DUMP = r"""case "$1" in
com.hkmc.micom.audiosetup) printf '%s\n' '  mVolume: 10' '  mMute: 1' '  mIsNaviModeOn: 0' '  mIsGvlsModeOn: 0' \
    '  mIsNaviVolumeAdjustable: 0' '[AudioStack]' '[Audio stack] : i[0] , AudioType : 33, x' \
    '[NaviAudioStack]' '[Navi stack] : i[0] , AudioType : 45, x' '[Navi stack] : i[1] , AudioType : 46, x' \
    'group slot[0]=33, x slot[1]=45, x' 'group slot[0]=46, x' ;;
audio) printf '%s\n' 'Audio Focus stack entries (last is top of stack):' \
    '  source:x -- pack: com.daudio.app.dipo -- client: x' '- STREAM_MUSIC:' '   Mute count: 0' '   Current: 2: 10,' ;;
media.audio_flinger) printf '%s\n' '  Name UndFrmCnt' '  1 0' '' ;;
esac"""


class AudioSampleRoundTripTest(LogRoundTrip):
    def sample(self):
        """실제 기록 서비스를 별도 폴더에서 켜고 `소리 문제` 표시로 표본 하나를 남긴 뒤 정상 종료한다."""
        from tests.core.test_r3_field_diagnostics_and_pii import resolve_arm_dcore
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        props, control = root / "props", root / "data/nemesis/danpung-control"
        for path in (root / "dev/log", root / "system/bin", root / "proc/sys/kernel/random", root / "data/property",
                     root / "data/nemesis/apps/danpung/dp-manager", control, props):
            path.mkdir(parents=True)
        (root / "proc/sys/kernel/random/boot_id").write_text("00000000-0000-0000-0000-000000000001")
        (root / "proc/uptime").symlink_to("/proc/uptime")
        (control / "cg.mode").write_text("off")
        for key in ("sys.boot_completed", "persist.danpung.lane.log", "persist.danpung.log"):
            (props / key).write_text("1")
        (props / "ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902")
        self.car.executable(root / "system/bin/logcat", 'exec cat "$DANPUNG_DEV_LOG_DIR/$3"')
        self.car.executable(root / "system/bin/dumpsys", DUMP)
        for ring in ("main", "system"):
            path = root / "dev/log" / ring
            os.mkfifo(path)
            self.addCleanup(os.close, os.open(path, os.O_RDWR))
        service = subprocess.Popen([*resolve_arm_dcore(), "logd", "supervise", "--svc", "logd.sh"],
                                   env={**os.environ, "DANPUNG_ROOT": str(root), "DANPUNG_PROP_MOCK_DIR": str(props),
                                        "DANPUNG_DEV_LOG_DIR": str(root / "dev/log"), "DANPUNG_TZ": "Asia/Seoul"},
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        def stop():
            if service.poll() is None:
                service.kill()
            service.wait(timeout=10)
        self.addCleanup(stop)

        def wait(ready):
            end = time.monotonic() + 30
            while not ready():
                self.assertIsNone(service.poll(), "기록 서비스가 먼저 끝남")
                self.assertLess(time.monotonic(), end, "기록 서비스 대기 시간 초과")
                time.sleep(.05)
        logs = root / "data/nemesis/danpung-log"
        wait(lambda: any(logs.glob("seg/s*/hb")))
        folder = next(logs.glob("seg/s*/hb")).parent
        (folder / "audiowant.mark").write_text("1 1\n")
        output = folder / "audio.txt"
        wait(lambda: output.exists() and output.read_text().count("audiogroup") == 2)
        (logs / "run/stop.request").touch()
        self.assertEqual(service.wait(timeout=20), 0)
        return output.read_text().splitlines()

    def test_sample_and_groups_reach_usb(self):
        rows = self.sample()
        self.assertEqual(len(rows), 3, rows)
        # 1.0.3 이하가 남긴 줄은 이름이 차대번호 표시와 겹쳐 전처럼 가린다. 새 줄에는 영향이 없다.
        old = rows[0].replace("audiodump v=2", "audiodump v=1").replace("navcount=", "navin=")
        private = "up=1.00 audiodump v=2 why=1 vin=KMHTEST00AB123456 under=0"
        (self.seg / "audio.txt").write_text("\n".join([*rows, old, private, ""]), encoding="utf-8", newline="\n")
        exported = self.export()["seg/s000001/audio.txt"].splitlines()
        self.assertEqual(exported[:3], rows)
        self.assertEqual(exported[3:], ["<WITHHELD>"] * 2)
        self.assertRegex(rows[0], r"^up=[0-9.]+ audiodump v=2 why=1 vol=10 mute=1 .*"
                                  r" stackn=1 stackfirst=33 stacklast=33 navcount=2 navifirst=45 navilast=46 "
                                  r"music=10/0 .* focusn=1 focustop=2 under=0$")
        self.assertRegex(rows[1], r" audiogroup v=1 k=0 slots=33,45$")


if __name__ == "__main__":
    import unittest
    unittest.main()
