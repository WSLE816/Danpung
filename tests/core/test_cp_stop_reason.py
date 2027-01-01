# SPDX-License-Identifier: GPL-3.0-or-later
"""CarPlay를 누가 왜 끝냈는지의 숫자가 소유자 코드에서 기록기와 USB까지 그대로 가는지 확인한다."""
from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
OWNER = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
TOKEN = re.compile(r'"((?:[^"\\]|\\.)*)"|[()?:+,]|[^"()?:+,]+')


def sentences() -> list[str]:
    """소유자가 log()에 넘기는 모든 문장. 값이 붙는 자리는 1로 채운다."""
    constants = dict(re.findall(r'static final String (\w+)="([^"]+)"', OWNER))
    found = []
    for call in re.finditer(r"(?<![\w])(?:log|quiet|hold)\(", OWNER):
        depth, choices, part, plain = 0, [], "", True

        def close():
            if any(c.isalpha() for c in part) and not plain:
                choices.append(part)
        for token in TOKEN.finditer(OWNER, call.end()):
            text = token[0]
            if not text.strip():
                continue
            if text in "()":
                depth += 1 if text == "(" else -1
                if depth < 0:
                    break
                if depth == 1 and text == "(" and not part.endswith("1"):
                    part += "1"
            elif depth:
                continue
            elif text in ",?:":
                close()
                part, plain = "", True
            elif token[1] is not None:
                part, plain = part + token[1], False
            elif text.strip() in constants:
                part, plain = constants[text.strip()], False
            elif text != "+" and part and not part.endswith("1"):
                part += "1"
        close()
        found.extend(choices)
    found.extend(re.findall(r'(?:why=|return )"((?:details|publish) silent \d+)"', OWNER))
    # cp_peer.rs now selects these reason numbers at runtime. Keep all
    # pre-migration numbers in the USB compatibility check as well.
    found.append("wireless end unavailable; retry scheduled")
    found.append("run silent register")  # the native diagnostic also suppresses repeats
    for kind, limit in (("details", 13), ("publish", 24), ("connect", 6)):
        found.extend(f"{kind} silent {reason}" for reason in range(1, limit + 1))
    # The reporter uses a numeric Rust schema. Run the product and include its
    # output in the same uniqueness, privacy and actual USB recorder checks.
    with tempfile.TemporaryDirectory() as work:
        stop_rows(Path(work), reports=found)
    return sorted(set(found))


def stop_rows(work: Path, *, reports: list[str] | None = None) -> list[str]:
    """제품 소유자로 종료 상황을 재생하고 실제로 남긴 cpstop 줄을 돌려준다."""
    from tests.core import test_dipo_owner as owner
    from tools.build import ensure_wireless_host
    ensure_wireless_host()
    sources = [ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java", owner.OWNER_SRC,
               owner.DELETE_SRC, Path(__file__).with_name("StopReasonTest.java")]
    for name, text in {**owner.STUBS, "com/ev6/cpwl/OwnerRegressionSuite.java": owner.TEST_MAIN_JAVA}.items():
        path = work / "stubs" / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")
        sources.append(path)
    subprocess.run(["javac", "-nowarn", "-encoding", "UTF-8", "-d", work / "classes", *sources], check=True, timeout=120)
    run = subprocess.run(["java", "-Xcheck:jni", "-cp", work / "classes", "com.ev6.cpwl.StopReasonTest"],
                         capture_output=True, text=True, timeout=60)
    if run.returncode or "WARNING in native method" in run.stdout + run.stderr:
        raise AssertionError(run.stdout[-1000:] + run.stderr[-3000:])
    if reports is not None:
        emitted = [line[5:] for line in run.stdout.splitlines() if line.startswith("AUTO ")]
        if len(set(emitted)) != 19:
            raise AssertionError(emitted)
        reports.extend(emitted)
    return [line[4:] for line in run.stdout.splitlines() if line.startswith("ROW ")]


@unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "JDK 필요")
class StopReason(unittest.TestCase):
    def test_every_requested_stop_names_its_reason(self):
        with tempfile.TemporaryDirectory() as work:
            rows = stop_rows(Path(work))
        self.assertEqual({int(row.rsplit("=", 1)[1]) for row in rows}, set(range(1, 9)))


@unittest.skipUnless(sys.platform.startswith("linux"), "Linux의 DCore와 QEMU 필요")
class StopReasonRecord(unittest.TestCase):
    """소유자가 쓴 줄을 실제 기록기와 USB 내보내기에 넣는다."""

    def setUp(self):
        from tests.core.test_storage_export import StorageExportTest
        self.car = StorageExportTest()
        self.addCleanup(self.car.doCleanups)
        self.car.setUp()
        self.addCleanup(self.car.tearDown)
        self.seg = self.car.nemesis / "danpung-log/seg/s000001"
        self.seg.mkdir(parents=True)

    def usb(self, rows: list[str]) -> dict[str, list[str]]:
        """USB ZIP의 기본·상세 기록에서 소유자 줄의 본문만 돌려준다."""
        from tests.core.test_r3_field_diagnostics_and_pii import resolve_arm_dcore
        text = "".join(f"12-22 20:{9 + n // 60:02}:{n % 60:02}.240  1234  5678 I DanpungPPOwner: {row}\n"
                       for n, row in enumerate(rows))
        env = {**os.environ, "DANPUNG_ROOT": str(self.car.root), "DANPUNG_LOGD_DATE": "12-22 20:10:00"}
        for kind in ("basic", "detail"):
            run = subprocess.run([*resolve_arm_dcore(), "logd", kind, str(self.seg)], input=text.encode(),
                                 env=env, capture_output=True, timeout=120)
            self.assertEqual(run.returncode, 0, run.stderr)
        archive = self.car.collect(1).root
        return {name: [line.split(" DanpungPPOwner: ", 1)[1] for line in
                       archive.read(f"seg/s000001/{name}").decode("utf-8", "replace").splitlines()
                       if " DanpungPPOwner: " in line] for name in ("events.txt", "detail.txt")}

    def test_stop_rows_reach_usb_unchanged(self):
        with tempfile.TemporaryDirectory() as work:
            rows = stop_rows(Path(work))
        # 1.0.3 이하가 남긴 줄도 계속 읽는다. 범위를 벗어난 사유와 이름은 저장하지 않는다.
        old = re.sub(r"cpstop v=2 (.*) why=\d+", r"cpstop v=1 \1", rows[0])
        refused = [rows[0] + suffix for suffix in (" name=PRIVATE", "9")] + [old + " why=1", rows[0].replace("v=2", "v=3")]
        stored = self.usb([*rows, old, *refused])
        self.assertEqual(stored["events.txt"], [*rows, old])
        self.assertEqual(stored["detail.txt"], [*rows, old, *["<WITHHELD>"] * len(refused)])

    def test_every_owner_sentence_is_stored_as_its_own_number(self):
        rows = sentences()
        self.assertGreater(len(rows), 130)
        stored = self.usb(rows)
        numbers = dict(zip(rows, stored["detail.txt"], strict=True))
        self.assertEqual([row for row, number in numbers.items() if number == "<WITHHELD>"], [])
        self.assertEqual(stored["events.txt"], stored["detail.txt"])
        events = [number for number in numbers.values() if number.startswith("ppowner v=1 event=")]
        self.assertEqual(len(events), len(set(events)), "같은 사건 번호를 두 문장이 쓴다")
        self.assertEqual({re.sub(r"\d+", "", number) for number in numbers.values()},
                         {"ppowner v= event=", "cpauto v= op= why=", "cpvideo v= cmd= ok="})
        # 번호는 저장된 기록의 뜻이므로 바꾸거나 다시 쓰지 않는다.
        for number, row in {43: "details unavailable", 95: "cp blocked peer reconnected unsolicited; ending native session",
                            98: "wired cp disconnect requested for switch", 99: "details silent 13",
                            100: "publish silent 24", 125: "wireless end unavailable; retry scheduled",
                            142: "wireless end unavailable"}.items():
            self.assertEqual(numbers[row], f"ppowner v=1 event={number}")


if __name__ == "__main__":
    unittest.main()
