"""TD-070. AA 공조가 실제 DCore에 기대는 두 가지를 확인한다. 차량이 보고한 값만 받는지, 시간 기록이 USB ZIP까지 남는지."""
import os
from pathlib import Path
import subprocess
import sys
import unittest


ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

# 형식은 tests/core/HostIncidentSignals.java가 실제 작성 함수에서 확인한다.
LINES = (
    # 탭: 수신(d=번호), 차량 전송(b=명령), 완료
    "ev=8 a=289475088 b=49 c=2 d=7", "ev=16 a=7 b=22 c=1282 d=1", "ev=9 a=7 b=0 c=1 d=0",
    # 차에서 바꾼 값: 알림 3 ms 뒤 풍량, 1초 판독에서 찾은 운전석 온도와 풍량
    "ev=15 a=2 b=3 c=4 d=1", "ev=15 a=2 b=-1 c=5 d=2",
    # 가장 큰 값: 21개 기능과 상한 시간
    "ev=15 a=2 b=99999 c=2097151 d=21",
)


@unittest.skipUnless(sys.platform.startswith("linux"), "Linux의 DCore와 QEMU 필요")
class AaClimateRecordTest(unittest.TestCase):
    def setUp(self):
        from tests.core.test_storage_export import StorageExportTest
        self.car = StorageExportTest()
        self.addCleanup(self.car.doCleanups)
        self.car.setUp()
        self.addCleanup(self.car.tearDown)

    def test_tap_and_car_change_times_reach_the_usb_archive(self):
        from tests.core.test_r3_field_diagnostics_and_pii import resolve_arm_dcore
        segment = self.car.nemesis / "danpung-log/seg/s000001"
        segment.mkdir(parents=True)
        rows = [f"aactl v=1 seq={n} {line}" for n, line in enumerate(LINES, 1)]
        text = "".join(f"12-22 20:09:{n:02}.240 1234 5678 I DanpungLane: dp src=aa {row}\n" for n, row in enumerate(rows))
        env = {**os.environ, "DANPUNG_ROOT": str(self.car.root), "DANPUNG_LOGD_DATE": "12-22 20:10:00"}
        for kind in ("basic", "detail"):
            run = subprocess.run([*resolve_arm_dcore(), "logd", kind, str(segment)], input=text.encode(),
                                 env=env, capture_output=True, timeout=120)
            self.assertEqual(run.returncode, 0, run.stderr)
        archive = self.car.collect(1).root
        for name in ("navlog.txt", "detail.txt"):
            member = next(n for n in archive.namelist() if n.endswith("s000001/" + name))
            kept = archive.read(member).decode("utf-8").splitlines()
            for row in rows:
                # 9자리 속성 번호만 가려진다. 시간, 기능 비트와 요청 번호는 그대로 남는다.
                row = row.replace("a=289475088", "a=<NUM>")
                self.assertTrue(any(line.endswith("src=aa " + row) for line in kept), f"{name}: {row}\n" + "\n".join(kept))


@unittest.skipUnless(sys.platform.startswith("linux"), "Linux의 DCore와 QEMU 필요")
class AaClimateSourceTest(unittest.TestCase):
    def test_no_phone_command_is_shown_to_aa_before_the_car_reports_it(self):
        # AA는 쓰기 직후와 알림 직후에 읽은 값을 차량의 응답으로 믿는다. DCore가 쓴 목표를 상태로 먼저 돌려주면
        # 차가 하지 않은 일을 완료로 보인다. 이 시험이 실패하는 DCore와 AA 공조 변경을 함께 출고하지 않는다.
        from tests.climate.test_dcore_climate import ClimateDaemonTest
        car = ClimateDaemonTest()
        self.addCleanup(car.doCleanups)
        car.setUpClass()
        car.setUp()
        car.launch()
        bridge, _ = car.bridge()
        bridge.apply_writes = False
        aa, carplay = car.client(1), car.client(2)
        car.state(aa, lambda w: w[7] == 1 and w[3] == 0)
        why, words = car.req(carplay, 23, 1)
        self.assertEqual((why, words[0], words[3]), (0, 1, 0), "쓰기를 받아들인 답에 요청값이 차량 값으로 실렸다")
        for _ in range(10):
            self.assertEqual(car.req(aa)[1][3], 0)
        self.assertEqual(len([c for c in bridge.calls if c[3]]), 1)


if __name__ == "__main__":
    unittest.main()
