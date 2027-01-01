"""TD-073. 앱이 쓴 기록 파일에는 버전이 없으므로, 어느 버전의 기록인지 USB ZIP 안에서 찾을 수 있는지 확인한다."""
from pathlib import Path
import re

from tests.core.log_roundtrip import ROOT, LogRoundTrip, java_rows


SEED = """package kr.danpung;
import android.os.SystemProperties;
import android.util.Log;
public final class LaneHeaderSeed {
    public static void main(String[] args) throws Exception {
        java.nio.file.Path data = java.nio.file.Files.createTempDirectory("lane");
        DanpungLane.root = data + "/";
        SystemProperties.set(DanpungLog.KEY, "1");
        DanpungLog.reset();
        DanpungLane.cpClear(DanpungLane.clearFrame(null));
        java.nio.file.Path file = data.resolve(DanpungLane.packageFor("cp") + "/files/" + DanpungLog.fileName());
        for (String line : java.nio.file.Files.readAllLines(file)) Log.i("File", line);
    }
}
"""


def lane_rows():
    # Frame diagnostics now use the same Rust decoder as the vehicle.
    fixtures = ROOT / "tests/lanes"
    return java_rows("LaneHeaderSeed", SEED,
                     [fixtures / "HostNativeRunner.java", fixtures / "HostLaneLibrary.java", fixtures / "RuntimeFixture.java"], lane_jni=True)


class LaneHeaderRoundTripTest(LogRoundTrip):
    def test_a_lane_file_leads_to_the_release_that_wrote_it(self):
        written = [text for _, tag, text in lane_rows() if tag == "File"]
        self.assertEqual(len(written), 2, written)
        self.assertTrue(written[1].endswith(" mode=-1 len=81 b0=f1 n=0 st= ar= other=-"), written)
        # 새 버전을 설치했지만 차를 다시 켜지 않은 상태. 앱은 아직 이전 버전으로 돈다.
        car, boot = self.car, Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        car.install_package("1.0.3-r4", "10000000-0000-4000-8000-000000000001")
        car.install_package("1.0.4-r0", boot)
        self.seg.rmdir()
        stop_recorder = car.prepare_recorder()
        started = car.action("start")
        self.assertEqual(started.returncode, 0, started.stdout + started.stderr)
        car.wait_for((self.seg / "seg.meta").is_file)
        stop_recorder()
        own = car.root / "data/data/com.daudio.app.dipo/files/danpung-lane.log"
        own.parent.mkdir(parents=True, exist_ok=True)
        own.write_text("\n".join(written) + "\n", encoding="utf-8", newline="\n")
        archive = car.collect(1)
        kept, = (row.filename for row in archive.root.infolist() if Path(row.filename).match("spool/c*/cp.log"))
        header, frame = (archive / kept).read_text().splitlines()
        # USB 저장은 아홉 자리가 넘는 숫자를 가린다. 시각은 줄 앞의 날짜로 남는다.
        self.assertEqual(frame, re.sub(r" t=\d{13} ", " t=<NUM> ", written[1]))
        found = re.search(r" session pid=\d+ uid=\d+ src=cp boot=([0-9a-f]{8})$", header)
        self.assertIsNotNone(found, header)
        self.assertNotIn("danpung-1", "\n".join(written))
        meta = (archive / "seg/s000001/seg.meta").read_text()
        self.assertEqual(re.search(r"(?m)^boot_id=(.{8})", meta)[1], found[1])
        self.assertIn("build=1.0.4-r0\nreboot_pending=1\nboot_build=1.0.3-r4\n", meta)


if __name__ == "__main__":
    import unittest
    unittest.main()
