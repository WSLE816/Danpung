# SPDX-License-Identifier: GPL-3.0-or-later
"""TD-070. CarPlay 작업자가 남긴 공조 시간 기록이 기록기와 USB 내보내기를 지나도 그대로인지 본다."""
from pathlib import Path
import tempfile
import unittest

from tests.climate.test_climate_reaction import SDK, react
from tests.core.log_roundtrip import LogRoundTrip, logcat


@unittest.skipUnless(SDK.is_file(), "API 18 android.jar 필요")
class CarPlayClimateRecord(LogRoundTrip):
    def test_client_times_reach_usb(self):
        with tempfile.TemporaryDirectory() as tmp:
            rows = [line[4:] for line in react(Path(tmp)).splitlines() if line.startswith("ROW ")]
        self.assertTrue(any(" op=" in row for row in rows) and any(" evt=" in row for row in rows), rows)
        stored = self.store(logcat([("I", "DanpungClimate", row) for row in rows]))
        for where in (stored, self.export()):
            for row in rows:
                self.assertKept("DanpungClimate: " + row, where, "events.txt", "detail.txt")


if __name__ == "__main__":
    unittest.main()
