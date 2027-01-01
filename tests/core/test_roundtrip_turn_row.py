"""안드로이드 오토의 회전 줄(`turn ts=`)이 도로 정보 없이 저장 파일과 USB ZIP에 그대로 남는지 확인한다."""
import re
import unittest

from tests.core.log_roundtrip import ROOT, LogRoundTrip, java_rows, logcat


ROAD = "보기길7"

# 우회전, 도로명 변경, 목적지를 직접 넣는다. 우회전과 도로명 변경이 번갈아 오면 마지막 줄은 버린 회전이 된다.
SEED = """package kr.danpung;
import android.os.SystemClock;
import android.os.SystemProperties;
public final class TurnRowSeed {
    public static void main(String[] args) throws Exception {
        DanpungLane.root = java.nio.file.Files.createTempDirectory("turn") + "/";
        SystemProperties.set(DanpungLog.KEY, "1");
        DanpungLog.reset();
        kr.danpung.test.RuntimeFixture.resetTurn();
        SystemClock.T = 100000;
        Object manager = new Object();
        DanpungTurn.onGpmTurn(manager, "%s", 1, 19, -1, -1);
        int[][] calls = {{2, 4, 90, 0}, {3, 2, -1, -1}, {2, 4, 90, 0}, {3, 2, -1, -1}};
        SystemClock.T += 20000;
        for (int[] c : calls) {
            SystemClock.T += 400;
            DanpungTurn.onGpmTurn(manager, "%s", c[0], c[1], c[2], c[3]);
        }
    }
}
""" % (ROAD, ROAD)

ROW = re.compile(r"turn ts=\d+ seq=\d+ b=[PS-] src=[NL] ev=\d+ side=\d+ ang=-?\d+ num=-?\d+ act=(pass|drop)"
                 r" arm=[01] sig=[0-9a-f]{8}")


def rows():
    fixtures = ROOT / "tests/lanes"
    return java_rows("TurnRowSeed", SEED,
                     [fixtures / "HostNativeRunner.java", fixtures / "HostLaneLibrary.java", fixtures / "RuntimeFixture.java"], lane_jni=True)


def turns(all_rows):
    return [text for _, _, text in all_rows if "turn ts=" in text]


class TurnRowTest(unittest.TestCase):
    def test_numbers_only(self):
        seen = rows()
        lines = turns(seen)
        self.assertEqual(len(lines), 5)
        for line in lines:
            self.assertRegex(line, ROW.pattern + r"$")
        for _, _, text in seen:
            self.assertNotIn(ROAD, text)
            self.assertNotIn("road=", text)
        self.assertIn(" ev=19 side=1 ang=-1 num=-1 act=pass ", lines[0])
        self.assertIn(" act=drop arm=1 ", lines[-1])


class TurnRowRoundTripTest(LogRoundTrip):
    def test_rows_reach_usb(self):
        seen = rows()
        stored = self.store(logcat(seen))
        files = self.export()
        for line in turns(seen):
            text = line[line.index("turn ts="):]
            self.assertKept(text, stored, "navlog.txt")
            self.assertKept(text, files, "s000001/navlog.txt")
        for name, body in {**stored, **files}.items():
            self.assertNotIn(ROAD, body, name)
        for name, body in files.items():
            if name.endswith("s000001/navlog.txt"):
                self.assertEqual(len(re.findall(r"turn ts=\d+ seq=", body)), 5)
                self.assertNotIn("road=", body)
                self.assertFalse([row for row in body.splitlines() if "DanpungLane" in row and "<WITHHELD" in row])


if __name__ == "__main__":
    unittest.main()
