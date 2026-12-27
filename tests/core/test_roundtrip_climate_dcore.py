# SPDX-License-Identifier: GPL-3.0-or-later
"""TD-070. DCore의 공조 서버가 실제로 쓴 로그 줄이 기록기와 USB 내보내기를 지나도 그대로인지 본다."""
import os
import struct
import threading
import unittest

from tests.climate import test_dcore_climate as climate
from tests.core.log_roundtrip import LogRoundTrip, logcat


class Logger:
    """DCore의 /dev/log/main 자리에 둔 의사 단말. 안드로이드 로그 장치처럼 문자 장치라 제품 코드가 그대로 쓴다."""

    def __init__(self, root):
        import tty
        self.master, self.slave = os.openpty()
        tty.setraw(self.slave)
        path = root / "dev/log/main"
        path.parent.mkdir(parents=True)
        path.symlink_to(os.ttyname(self.slave))
        self.data = b""
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        while True:
            try:
                self.data += os.read(self.master, 4096)
            except OSError:
                return

    def rows(self):
        parts = self.data.split(b"\0")
        return [text.decode() for tag, text in zip(parts, parts[1:])
                if tag == b"\4DanpungClimate" and text.startswith(b"ccbind ")]


class ClimateServerRecord(LogRoundTrip):
    def test_every_command_and_car_change_reaches_usb(self):
        climate.ClimateDaemonTest.setUpClass()
        car = climate.ClimateDaemonTest("launch")
        self.addCleanup(car.doCleanups)
        car.setUp()
        log = Logger(car.root)
        car.launch()
        bridge, _ = car.bridge()
        phones = [car.client(role) for role in (1, 2)]
        cp = phones[1]
        car.state(cp, lambda w: w[7] == 1 and w[2] == 3 and w[9] == 1)
        # 앞유리, 좌석과 풍량 명령. 다음 명령은 앞 명령의 확인이 끝난 뒤에 받는다.
        for op, expected, word, value in ((11, 1, 9, 0), (22, 3 << 8 | 5, 2, 5), (23, 1, 3, 1)):
            self.assertEqual(car.req(cp, op, expected)[0], 0)
            car.state(cp, lambda w: w[word] == value)
            car.until(lambda: any(f" op={op} " in row for row in log.rows()))
        for sock in phones:
            sock.sendall(climate.frame(climate.DCL, 0x20, struct.pack("<I", 0xffffffff)))
        events = []
        for sock in phones:
            code, body = climate.message(sock, climate.DCL)
            self.assertEqual(code, 0x21)
        bridge.readings[5] = 7
        bridge.lsn(0x0103, 7)
        for sock in phones:
            code, body = climate.message(sock, climate.DCL)
            sequence, _, _, *words = struct.unpack("<3i26i", body)
            self.assertEqual((code, words[2]), (0x21, 6))
            events.append(sequence)
        self.assertEqual(events[0], events[1])
        car.until(lambda: any(f" evt={events[0]} " in row for row in log.rows()))
        # 기대값이 낡아 쓰기 전에 거절된 명령은 줄이 없고, 차량이 끝내 답하지 않은 쓰기는 남는다.
        command = car.client(2)
        writes = len([call for call in bridge.calls if call[3]])
        why, words = car.req(command, 22, 5 << 8 | 7)
        self.assertEqual((why, words[0]), (0, 2))
        self.assertEqual(len([call for call in bridge.calls if call[3]]), writes)
        bridge.stall_writes = True
        self.assertIn(car.req(command, 11, 0)[0], (5, 9))
        car.until(lambda: any(" seq=4 " in row for row in log.rows()))
        rows = log.rows()
        self.assertEqual(len([row for row in rows if f" evt={events[0]} " in row]), 1, rows)
        self.assertEqual(len([row for row in rows if " seq=" in row]), 4, rows)
        for pattern in (r"^ccbind v=1 seq=1 role=2 op=11 target=-1 goal=0 m=0x0104 rc=0 rb=0 ms=\d+ fb=0 pre=\d+ car=\d+$",
                        r"^ccbind v=1 seq=2 role=2 op=22 target=-1 goal=5 m=0x0104 rc=0 rb=5 ms=\d+ fb=0 pre=\d+ car=\d+$",
                        r"^ccbind v=1 seq=3 role=2 op=23 target=0 goal=\d+ m=0x0309 rc=0 rb=\d+ ms=\d+ fb=0 pre=\d+ car=\d+$",
                        r"^ccbind v=1 seq=4 role=2 op=11 target=-1 goal=1 m=0x0104 rc=5 rb=0 ms=\d+ fb=0 pre=\d+ car=-1$",
                        rf"^ccbind v=1 evt={events[0]} ev=259 ms=\d+ word=2 val=6 n=1 own=0$"):
            self.assertRegex("\n".join(rows), "(?m)" + pattern)
        # 8건 링은 전처럼 좌석과 핸들 열선만 담는다.
        car.saved(car.ctrl / "d_climate.txring", r"\Av=1 seq=3 role=2 op=23 .+\n\Z")
        stored = self.store(logcat([("I", "DanpungClimate", row) for row in rows]))
        for where in (stored, self.export()):
            for row in rows:
                self.assertKept("DanpungClimate: " + row, where, "events.txt", "detail.txt")


if __name__ == "__main__":
    unittest.main()
