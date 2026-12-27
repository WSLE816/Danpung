"""TD-011. 밀리초가 0으로 시작하는 시각에 남은 줄이 USB ZIP에서 사라지지 않는지 확인한다."""
from tests.core.log_roundtrip import LogRoundTrip, logcat


class ClockRoundTripTest(LogRoundTrip):
    def test_rows_survive_and_private_messages_do_not(self):
        body = "src=aa navhold v=1 act=1 kmh={} quiet=18"
        rows = [("I", "DanpungLane", "dp " + body.format(100 + n)) for n in range(4)]
        text = logcat(rows[:1], ms=0) + logcat(rows[1:2], ms=40) + logcat(rows[2:3], ms=99) + logcat(rows[3:], ms=240)
        stored = self.store(text)
        # 이전 판이 저장한 원문도 USB로 옮길 때 다시 검사한다.
        with (self.seg / "navlog.txt").open("a", encoding="utf-8", newline="\n") as out:
            for private in ("010 5555 0100", "KMHTEST00AB123456", "AABBCCDDEE09"):
                out.write(logcat([("I", "Other", "state " + private)], ms=40))
        files = self.export()
        for n in range(4):
            self.assertKept(body.format(100 + n), stored, "navlog.txt", "detail.txt")
            self.assertKept(body.format(100 + n), files, "s000001/navlog.txt", "s000001/detail.txt")
        for name, content in files.items():
            for private in ("5555", "KMHTEST00", "AABBCC"):
                self.assertNotIn(private, content, name)


if __name__ == "__main__":
    import unittest
    unittest.main()
