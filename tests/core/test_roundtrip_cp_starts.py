"""TD-066. 기록을 켜지 않아도 DiPO가 남기는 마지막 연결의 숫자가 sysinfo에 그대로 나오는지 확인한다.

파일은 CpStartsRecordTest.java가 제품의 작성 함수로 만든 가장 긴 열두 줄과 같다. 그래서 이 시험은 컴파일이 필요 없다.
"""
import re
import unittest

from tests.core.log_roundtrip import ROOT, LogRoundTrip

SOURCE = (ROOT / "tests/climate/CpStartsRecordTest.java").read_text("utf-8")
ROWS = re.findall(r'"(1 [-0-9 ]+)\\n"', SOURCE)


class CpStartsRoundTripTest(LogRoundTrip):
    def setUp(self):
        super().setUp()
        self.folder = self.car.root / "data/data/com.daudio.app.dipo/files"
        self.folder.mkdir(parents=True)
        self.file = self.folder / "danpung-cpc.starts"

    def shown(self):
        return [row for row in self.export()["sysinfo.txt"].splitlines() if row.startswith("cp.start.")]

    def test_the_last_connections_reach_the_usb_without_a_recording(self):
        self.assertEqual(len(ROWS), 12)
        self.assertEqual({len(row.split(" ")) for row in ROWS}, {25})
        self.file.write_text("".join(row + "\n" for row in ROWS))
        self.assertEqual(self.shown(), [f"cp.start.{n}={row}" for n, row in enumerate(ROWS, 1)])

    def test_a_damaged_line_is_left_out_alone(self):
        for bad in ("1 2 3", "", ROWS[5] + " x", ROWS[5].replace("1 ", "2 ", 1), ROWS[5].replace(" 0 ", " 00 "),
                    ROWS[5] + "\t", ROWS[5].replace("10402", "Danpung"), ROWS[5] + " 0" * 8):
            with self.subTest(bad=bad):
                self.file.write_text("".join(row + "\n" for row in [*ROWS[:5], bad, *ROWS[6:]]))
                self.assertEqual(self.shown(), [f"cp.start.{n}={row}" for n, row in enumerate(ROWS, 1) if n != 6])

    def test_an_oversized_or_foreign_file_shows_nothing(self):
        self.file.write_text(("".join(row + "\n" for row in ROWS) * 2)[:2049])
        self.assertEqual(self.shown(), [])
        self.file.unlink()
        other = self.folder / "other"
        other.write_text(ROWS[0] + "\n")
        self.file.symlink_to(other)
        self.assertEqual(self.shown(), [])
        self.file.unlink()
        self.assertEqual(self.shown(), [])


if __name__ == "__main__":
    unittest.main()
