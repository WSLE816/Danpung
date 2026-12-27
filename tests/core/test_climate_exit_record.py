"""TD-013. 공조 도우미가 끝난 이유와 종료 코드가 기록기와 USB ZIP까지 남는지 실제 프로세스로 확인한다."""
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

EXIT = re.compile(r"v=1 side=dcore stage=exit why=(\d) code=(-?\d+) sig=(\d+) killed=([01]) life=\d+ up=\d+ n=(\d+)")


def write_calls(trace, name):
    """QEMU 추적에서 name의 임시 파일을 연 때부터 이름을 바꿀 때까지의 호출 이름들.

    아직 돌아오지 않은 호출 뒤에는 줄이 바뀌지 않아 다른 스레드의 호출이 같은 줄에 이어진다. 한 줄의 호출을 모두 센다.
    """
    lines, found, start = trace.splitlines(), [], None
    for index, line in enumerate(lines):
        if name + ".tmp" not in line:
            continue
        if "O_CREAT" in line:
            start = index
        elif "rename" in line and start is not None:
            found.append(re.findall(r"(\w+)\(", "\n".join(lines[start:index])))
            start = None
    return found


class WriteCallsTest(unittest.TestCase):
    def test_calls_of_another_thread_on_the_same_line_are_counted(self):
        # 실제 추적의 모양이다. 공조 스레드의 poll이 돌아오기 전에 저장 스레드가 내려쓰기를 불렀다.
        trace = """\
350 open("/c/d_climate.exit.tmp",O_WRONLY|O_CREAT|O_EXCL,0600)350 clock_gettime64(CLOCK_MONOTONIC,0x407f9680) = 0 ({tv_sec=3713,tv_nsec=982976847})
 = 9
350 write(9,0x40805500,37) = 37
350 poll(0x408052f0,4,20)350 fdatasync(9) = 0
350 rename("/c/d_climate.exit.tmp","/c/d_climate.exit") = 0
350 recvfrom(7,0x40805500,4096,0,0,0)350 fdatasync(9) = 49
"""
        calls = [["open", "clock_gettime64", "write", "poll", "fdatasync"]]
        self.assertEqual(write_calls(trace, "d_climate.exit"), calls)
        # 도우미를 띄우는 자식 프로세스도 같은 파일에 찍는다. 그때는 번호와 이름 사이가 끊긴다.
        split = trace.replace("350 fdatasync(9) = 0", "350 \nfdatasync(9) = 0")
        self.assertEqual(write_calls(split, "d_climate.exit"), calls)


@unittest.skipUnless(sys.platform == "linux", "Linux의 DCore와 QEMU 필요")
class ClimateExitRecordTest(unittest.TestCase):
    def helper(self):
        from tests.climate.test_dcore_climate import ClimateDaemonTest
        car = ClimateDaemonTest()
        car.setUpClass()
        self.addCleanup(car.doCleanups)
        car.setUp()
        output = (car.root / "stderr").open("wb")
        self.addCleanup(output.close)
        car.stderr = output
        return car

    def test_reasons_codes_and_signals_reach_the_usb_record(self):
        car = self.helper()
        (car.root / "stall-writes").touch()
        car.private_runtime()
        record, launches = car.ctrl / "d_climate.exit", car.root / "child-launches"
        aa = car.client(1)

        def pid(count):
            car.until(lambda: launches.is_file() and len(launches.read_text().splitlines()) == count)
            return int(launches.read_text().splitlines()[-1])

        def ended(count):
            # 저장이 밀리면 다음 줄까지 한 번에 써질 수 있어 회차로 찾는다. 로그와 파일은 서로 기다리지 않는다.
            row = re.search(f"(?m)^.* n={count}$", car.saved(record, f"(?m) n={count}$"))[0]
            car.until(lambda: row in (car.root / "stderr").read_text())
            return EXIT.fullmatch(row).groups()

        car.state(aa, lambda w: w[23] & 0x100 and w[3] == 0)
        # 응답이 500 ms를 넘긴 쓰기.
        (car.root / "stall-writes").unlink()
        car.req(aa, 23, 1)
        why, _, _, _, n = ended(1)
        self.assertEqual((why, n), ("2", "1"))
        # 도우미가 비정상으로 끝난다. DCore는 신호를 보내지 않았다.
        second = pid(2)
        car.state(aa, lambda w: w[23] & 0x100)
        (car.root / "exit-code").write_text("7")
        os.kill(second, signal.SIGSEGV)
        self.assertEqual(ended(2), ("4", "-1", "11", "0", "2"))
        # 다음 도우미는 HELLO 뒤 스스로 코드 7로 끝난다.
        self.assertEqual(ended(3), ("4", "7", "0", "0", "3"))
        # 킬 스위치.
        pid(4)
        car.state(aa, lambda w: w[23] & 0x100)
        (car.ctrl / "DClimate.off").touch()
        self.assertEqual(ended(4)[0], "7")
        saved = record.read_text().splitlines()
        self.assertEqual([EXIT.fullmatch(row)[5] for row in saved], ["1", "2", "3", "4"])
        self.assertEqual(record.stat().st_mode & 0o777, 0o600)
        # 단계 기록과 오류 감지기가 읽는 줄은 그대로다.
        self.assertEqual((car.ctrl / "d_climate.bridge").read_text(), "v=1 side=dcore stage=off rc=0 n=4\n")
        output = [row.split("DanpungClimate: ", 1)[1] for row in (car.root / "stderr").read_text().splitlines()
                  if "DanpungClimate: climbridge " in row]
        self.assertEqual([row for row in output if "stage=exit" in row], ["climbridge " + row for row in saved])
        self.assertEqual([row for row in output if "stage=retry" in row],
                         [f"climbridge v=1 side=dcore stage=retry rc=-1 n={n}" for n in (1, 2, 3)])
        # 다섯 번째는 가장 오래된 줄을 밀어낸다.
        (car.ctrl / "DClimate.off").unlink()
        fifth = pid(5)
        car.state(aa, lambda w: w[23] & 0x100)
        os.kill(fifth, signal.SIGKILL)
        self.assertEqual(ended(5), ("4", "-1", "9", "0", "5"))
        saved = record.read_text().splitlines()
        self.assertEqual([EXIT.fullmatch(row)[5] for row in saved], ["2", "3", "4", "5"])
        # DCore를 새로 시작하면 앞선 실행의 값을 지운다.
        car.stop_daemon(car.daemon)
        self.assertTrue(record.exists())
        car.launch()
        car.until(lambda: not record.exists())
        self.round_trip(output, saved)

    def test_record_never_waits_for_the_disk_before_the_next_helper(self):
        """USB 저장 중에는 내려쓰기 한 번이 수백 ms다. 기록이 새 도우미와 앱 요청을 그만큼 늦추면 안 된다."""
        car = self.helper()
        car.env["QEMU_STRACE"] = "1"
        car.private_runtime()
        launches, record = car.root / "child-launches", car.ctrl / "d_climate.exit"
        aa = car.client(1)
        for count in (1, 2):
            car.until(lambda: launches.is_file() and len(launches.read_text().splitlines()) == count)
            car.state(aa, lambda w: w[23] & 0x100)
            os.kill(int(launches.read_text().splitlines()[-1]), signal.SIGKILL)
            car.until(lambda: record.is_file() and f" n={count}\n" in record.read_text())
        trace = (car.root / "stderr").read_text(errors="replace")
        exits, stages = write_calls(trace, "d_climate.exit"), write_calls(trace, "d_climate.bridge")
        self.assertEqual(len(exits), 2)
        self.assertTrue(stages and all("fdatasync" in names for names in stages), "추적에 내려쓰기가 보여야 한다")
        for names in exits:
            self.assertFalse({"fdatasync", "fsync", "sync", "syncfs"} & set(names), names)

    def round_trip(self, output, saved):
        from tests.core.test_r3_field_diagnostics_and_pii import resolve_arm_dcore
        from tests.core.test_storage_export import StorageExportTest
        car = StorageExportTest()
        self.addCleanup(car.doCleanups)
        car.setUp()
        self.addCleanup(car.tearDown)
        segment = car.nemesis / "danpung-log/seg/s000001"
        segment.mkdir(parents=True)
        control = car.nemesis / "danpung-control"
        control.mkdir(exist_ok=True)
        text = "".join(f"12-22 20:10:{n:02}.240  1234  5678 I DanpungClimate: {row}\n" for n, row in enumerate(output))
        env = {**os.environ, "DANPUNG_ROOT": str(car.root), "DANPUNG_LOGD_DATE": "12-22 20:10:00"}
        for kind in ("basic", "detail"):
            run = subprocess.run([*resolve_arm_dcore(), "logd", kind, str(segment)], input=text.encode(),
                                 env=env, capture_output=True, timeout=120)
            self.assertEqual(run.returncode, 0, run.stderr)
        record = control / "d_climate.exit"
        record.write_text("\n".join(saved) + "\n")
        archive = car.collect(1).root
        for name in ("events.txt", "detail.txt"):
            body = next(archive.read(p).decode() for p in archive.namelist() if p.endswith("s000001/" + name))
            for row in output:
                self.assertIn(": " + row + "\n", body, name)

        def summary():
            return [row for row in car.action("sysinfo").stdout.splitlines() if row.startswith("climbexit=")]

        info = next(archive.read(p).decode() for p in archive.namelist() if p.endswith("sysinfo.txt"))
        self.assertIn("climbexit=" + " ; ".join(saved), info.splitlines())
        self.assertEqual(summary(), ["climbexit=" + " ; ".join(saved)])
        for bad in (saved[0] + " who=canary", saved[0].replace("why=4", "why=9"), "v=1 side=dcore stage=off rc=0 n=1"):
            record.write_text(saved[1] + "\n" + bad + "\n")
            self.assertEqual(summary(), [], bad)


if __name__ == "__main__":
    unittest.main()
