# SPDX-License-Identifier: GPL-3.0-or-later
"""f12. 실제 DCore 감독자와 두 관리 진입점의 기록·종료 수명주기를 검증한다."""
import io
import shutil
import os
from pathlib import Path
import re
import shlex
import signal
import struct
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core import test_dpctl_parity as ctl
from tests.core import test_storage_export as storage
from tests.core.logd_archive_fixture import logd_members

MANAGER = ROOT / "packaging/runtime/dp-manager"


def read(path):
    try:
        return path.read_text().strip()
    except FileNotFoundError:
        return ""


class ProcessLifecycle(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mksh = os.getenv("MKSH") or shutil.which("mksh")
        if not cls.mksh:
            raise RuntimeError("서비스 트램펄린 검증에 mksh가 필요합니다.")
        archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        cls.bin_path = os.environ.get("DANPUNG_DCORE_BIN")
        parts = logd_members(["logd.sh","control.sh"], with_dcore=bool(archive))
        if archive:
            temp = Path(cls.enterClassContext(tempfile.TemporaryDirectory()))
            cls.bin_path = temp/"DCore"
            cls.bin_path.write_bytes(parts["DCore"])
        cls.control_script = parts["control.sh"].decode()
        cls.service_script = parts["logd.sh"].decode()

    def setUp(self):
        self.f = f = storage.StorageExportTest("test_recording_off_export_repeat_and_partial_segment")
        f.binary = self.bin_path
        f.setUp()
        self.addCleanup(f.doCleanups)
        f.live = f.props
        f.conf = f.nemesis/"danpung-control"
        f.conf.mkdir()
        f.manager = f.bin
        f.mksh = self.mksh
        def shim(name, body):
            f.executable(f.commands/name, body)
        f.shim = shim
        f.shim("df", "echo '/data 200.0M 100.0M 100.0M 4096'")
        sysdir = f.root/"system/bin"
        sysdir.mkdir(parents=True)
        (sysdir/"df").symlink_to(f.commands/"df")
        (sysdir/"sh").symlink_to(f.mksh)
        self.log = f.root / "data/nemesis/danpung-log"
        self.run = self.log / "run"
        self.seg = self.log / "seg/s000001"
        self.usb = f.usb
        boot = f.root/"proc/sys/kernel/random/boot_id"
        boot.parent.mkdir(parents=True)
        boot.write_text(ctl.BOOT+"\n")
        self.tasks = f.root / "dev/cpuctl/apps/tasks"
        self.tasks.parent.mkdir(parents=True)
        self.tasks.touch()
        # QEMU가 필요한 경우 실제 ARM ELF 앞에 사용자 공간 에뮬레이터만 둔다.
        runner = f.core.with_name("run-core")
        f.executable(runner,"exec "+shlex.join([str(word) for word in f.command])+' "$@"')
        self.core = str(runner)
        for name,script in (("control.sh",self.control_script),("logd.sh",self.service_script)):
            (f.manager/name).write_text(script.replace("/data/nemesis", str(f.nemesis))
                                        .replace("/bin/DCore", "/bin/run-core"))
        rings = f.root / "dev/log"
        rings.mkdir()
        self.rings = []
        for name in ("main", "system"):
            os.mkfifo(rings / name)
            fd = os.open(rings / name, os.O_RDWR | os.O_NONBLOCK)
            self.addCleanup(os.close, fd)
            self.rings.append(fd)
        f.env.update(DANPUNG_DEV_LOG_DIR=str(rings), TEST_MKSH=self.mksh, F12_SERVICE=str(f.manager/"logd.sh"))
        # NEMESIS의 start 요청만 대역으로 받는다. 종료 상태는 실제 wait 결과다.
        f.shim("nemesis", """
[ "$*" = 'service start danpung/dp-logd' ] || exit 1
(
    "$TEST_MKSH" "$F12_SERVICE" &
    pid=$!
    echo "$pid" >> "$DANPUNG_ROOT/services"
    wait "$pid"
    echo "$?" > "$DANPUNG_ROOT/exit.$pid"
) </dev/null >> "$DANPUNG_ROOT/service.out" 2>&1 &
""")
        nemesis = f.root / "system/xbin/nemesis"
        nemesis.parent.mkdir()
        nemesis.symlink_to(f.commands / "nemesis")
        self.addCleanup(self.cleanup_services)

    def cleanup_services(self):
        for pid in read(self.f.root / "services").splitlines():
            if not (self.f.root / f"exit.{pid}").exists():
                try:
                    os.kill(int(pid), signal.SIGCONT)
                    os.kill(int(pid), signal.SIGTERM)
                except ProcessLookupError:
                    pass
                self.wait(lambda: (self.f.root / f"exit.{pid}").exists(), "감독자 종료", 20)

    def wait(self, predicate, label, seconds=6):
        until = time.monotonic() + seconds
        while not predicate():
            if time.monotonic() >= until:
                self.fail(f"{label}: state={read(self.run / 'state')} "
                          f"service={read(self.f.root / 'service.out')}")
            time.sleep(0.02)

    def command(self, mode, *words, check=True):
        if mode == "shell":
            cmd = [self.f.mksh, self.f.manager / "control.sh"]
        else:
            cmd = [self.core, "ctl"]
        result = subprocess.run([*cmd, *words], env=self.f.env, text=True,
                                capture_output=True, timeout=40)
        if check:
            self.assertEqual(result.returncode, 0, (words, result.stdout, result.stderr,
                             read(self.run / "state"), read(self.f.root / "service.out")))
        return result

    def start(self, mode):
        self.command(mode, "start")
        token = read(self.run / "logd.pid")
        self.assertRegex(token, rf"^[1-9]\d* \d+ {ctl.BOOT}$")
        self.assertEqual(read(self.run / "dfilter.pid"), token)
        self.assertFalse((self.run / "filter.pid").exists())
        return token

    def test_f12_native_start(self):
        self.start("native")

    def test_f12_shell_start(self):
        self.start("shell")

    def check_retiring_owner(self, mode, state):
        self.run.mkdir(parents=True)
        with subprocess.Popen(["sh", "-c",
                               'while [ ! -f "$1" ]; do sleep 0.02; done; sleep 0.4',
                               "sh", self.log / "session"]) as retiring:
            try:
                fields = Path(f"/proc/{retiring.pid}/stat").read_text().rsplit(") ", 1)[1].split()
                old = f"{retiring.pid} {fields[19]} {ctl.BOOT}"
                (self.run / "logd.pid").write_text(old + "\n")
                (self.run / "state").write_text(state + "\n")
                self.assertNotEqual(self.start(mode), old)
            finally:
                if retiring.poll() is None:
                    retiring.terminate()

    def test_f12_native_idle_handoff(self):
        self.check_retiring_owner("native", "idle")

    def test_f12_shell_stopped_handoff(self):
        self.check_retiring_owner("shell", "stopped")

    def live_without_ctl(self):
        # start 결함이 상태·전환·종료의 독립 반례까지 가리지 않게 한다.
        self.log.mkdir(parents=True, exist_ok=True)
        (self.log / "session").touch()
        self.command_service()
        self.wait(lambda: (self.seg / "hb").is_file(), "첫 세그먼트")
        return int(read(self.run / "logd.pid").split()[0])

    def command_service(self):
        subprocess.run([self.f.commands / "nemesis", "service", "start", "danpung/dp-logd"],
                       check=True, env=self.f.env)

    def test_f12_recording_diag_and_mark(self):
        self.live_without_ctl()
        for mode in ("native", "shell"):
            with self.subTest(mode=mode, command="ui-state"):
                self.assertIn("recording=1", self.command(mode, "ui-state").stdout.splitlines())
            with self.subTest(mode=mode, command="diag"):
                self.assertIn("recording=1", self.command(mode, "diag", "conn").stdout.splitlines())
            with self.subTest(mode=mode, command="mark"):
                self.command(mode, "mark", "5")
                mark = self.seg / "audiowant.mark"
                self.assertRegex(read(mark), r"^\d+ 1$")
                mark.unlink()

    def test_f12_detail_switch(self):
        self.live_without_ctl()
        token = read(self.run / "logd.pid")
        for mode in ("native", "shell"):
            with self.subTest(mode=mode):
                self.command(mode, "set", "detail_log", "on")
                # 같은 세그먼트에서 재활성화하면 이전 detail.txt가 이미 존재한다.
                self.wait(lambda: "detail_stream=on" in
                          self.command(mode, "ui-state").stdout.splitlines(), "detail_stream=on")
                self.assertEqual(read(self.run / "ddetailf.pid"), token)
                self.command(mode, "set", "detail_log", "off")
                self.assertEqual(read(self.run / "ddetailf.pid"), token)
                self.assertNotIn("detail_log=", self.command(mode, "ui-state").stdout)
                self.assertIn("detail_stream=on", self.command(mode, "ui-state").stdout.splitlines())
                self.assertEqual(read(self.run / "logd.pid"), token)
                self.assertEqual(read(self.run / "dfilter.pid"), token)

    def test_f12_detail_off_preserves_legacy_supervisor(self):
        self.run.mkdir(parents=True)
        # logd.pid만 있는 셸 감독자에게 SIGUSR1을 잘못 보내면 sleep이 신호로 종료된다.
        with subprocess.Popen(["sleep", "30"]) as legacy:
            try:
                fields = Path(f"/proc/{legacy.pid}/stat").read_text().rsplit(") ", 1)[1].split()
                (self.run / "logd.pid").write_text(f"{legacy.pid} {fields[19]} {ctl.BOOT}\n")
                for mode in ("native", "shell"):
                    self.command(mode, "set", "detail_log", "on")
                    self.command(mode, "set", "detail_log", "off")
                    self.assertIsNone(legacy.poll(), mode)
            finally:
                if legacy.poll() is None:
                    legacy.terminate()

    def test_f12_midnight_filter_identity(self):
        self.run.mkdir(parents=True)
        self.f.env.update(DANPUNG_LOGD_DATE="12-07 00:00:05", DANPUNG_TZ="Asia/Seoul")
        (self.run / "stop.wall").write_text(f"{ctl.BOOT} 12-06 23:59:58\n")
        (self.run / "last.stamp").write_text(f"{ctl.BOOT} 12-06 23:59:58.000|1\n")
        self.live_without_ctl()
        marker = self.run / "dfilter.pid"
        with marker.open() as opened:
            # 열린 inode는 unlink + 재게시를 짧은 폴링보다 정확히 잡아낸다.
            next_day = 1765033201  # 2025-12-07 00:00:01 KST
            for fd in self.rings:
                row = b"\x04DanpungTheme\0cpuisync v=1 seq=8 cmd=19 ui=99 map=-1\0"
                os.write(fd, struct.pack("<HHiiii", len(row), 0, 55, 77, next_day, 0) + row)
            rotated = self.log / "seg/s000002"
            self.wait(lambda: "seq=8 " in read(rotated / "events.txt"), "날짜 변경 행")
            self.assertEqual(os.fstat(opened.fileno()).st_nlink, 1)
            self.assertTrue(os.path.samestat(os.fstat(opened.fileno()), marker.stat()))
            self.assertEqual(opened.read().strip(), read(self.run / "logd.pid"))

    def test_f12_stop_allows_slow_drain(self):
        pid = self.live_without_ctl()
        self.wait(lambda: (self.seg / "detail.txt").exists(), "상세 필터")
        # 감독자를 직접 멈춰 3초를 넘겨도 부모가 조기 KILL하지 않는지 결정적으로 관찰한다.
        os.kill(pid, signal.SIGSTOP)
        try:
            self.command("native", "stop")
            time.sleep(4)
            self.assertFalse((self.f.root / f"exit.{pid}").exists(),
                             f"3초 조기 종료 rc={read(self.f.root / f'exit.{pid}')}")
            self.assertIn(str(pid), read(self.tasks).splitlines())
        finally:
            try:
                os.kill(pid, signal.SIGCONT)
            except ProcessLookupError:
                pass
        self.wait(lambda: (self.run / "stop.done").exists(), "드레인", 22)
        self.assertEqual(read(self.run / "stop.done"), "0")
        self.assertEqual(read(self.f.root / f"exit.{pid}"), "0")
        for name in ("filter.done", "detail.done"):
            self.assertEqual(read(self.seg / name), "ok")
        for name in ("dfilter.pid", "ddetailf.pid", "logd.pid"):
            self.assertFalse((self.run / name).exists())

    def test_f12_stop_during_native_finalization(self):
        # iAP2 정리 직전의 실제 flock을 점유해 dfilter.pid를 회수한 후에도 감독자가 살아 있게 한다.
        import fcntl
        pid = self.live_without_ctl()
        self.wait(lambda:(self.run/"ddetailf.pid").is_file(),"상세 필터 준비")
        with (self.run/"iap2.lock").open("r+") as barrier:
            fcntl.flock(barrier,fcntl.LOCK_EX)
            (self.run / "stop.request").touch()
            self.wait(lambda:not (self.run/"dfilter.pid").exists() and (self.run/"stop.wall").is_file(),
                      "감독자의 마지막 기록")
            self.command("native", "stop")
            time.sleep(4)
            self.assertFalse((self.f.root / f"exit.{pid}").exists())
        self.wait(lambda: read(self.run / "stop.done") == "0", "감독자 종료 완료")
        self.assertEqual(read(self.f.root / f"exit.{pid}"), "0")

    def test_f12_collect_resumes_always_on(self):
        # 상시 기록 프로세스를 유지하면서 두 링 모두 이전/다음 세대에 한 번씩 기록한다.
        (self.f.live / "persist.danpung.lane.log").write_text("1")
        self.live_without_ctl()
        first = read(self.run / "logd.pid")

        def emit(first_seq):
            for idx, fd in enumerate(self.rings):
                sec, ns = divmod(time.time_ns(), 1_000_000_000)
                row = f"\x04DanpungTheme\0cpuisync v=1 seq={first_seq + idx} cmd=19 ui=99 map=-1\0".encode()
                os.write(fd, struct.pack("<HHiiii", len(row), 0, 55, 77, sec, ns) + row)

        emit(810)
        self.wait(lambda: all(f"seq={seq} " in read(self.seg / "events.txt") for seq in (810, 811)),
                  "두 링의 이전 세대 입력")
        package = "com.mnsoft.navi"
        files = self.f.root / "data/data" / package / "files"
        files.mkdir(parents=True)
        with subprocess.Popen([package, "30"], executable="/bin/sleep") as writer:
            try:
                proc = Path(f"/proc/{writer.pid}")
                self.wait(lambda: (proc / "cmdline").read_bytes().startswith(package.encode() + b"\0"),
                          "앱 작성자 시작")
                start = (proc / "stat").read_text().rsplit(") ", 1)[1].split()[19]
                self.command("shell", "job", "collect")
                fence = self.f.conf / "log-fence"
                self.wait(lambda: fence.is_file(), "앱 작성자 장벽 요청")
                request = read(fence)
                time.sleep(0.105)
                temporary = files / f"danpung-log-ack.{writer.pid}.tmp"
                temporary.write_text(f"{request} {start} 3 5\n")
                temporary.replace(files / f"danpung-log-ack.{writer.pid}")
                self.wait(lambda:"collect done 0 " in read(self.run/"job.state"),
                          "USB 저장 및 상시 재개",20)
            finally:
                writer.terminate()
        archive = self.f.open_archive(self.f.archive_path(1))
        saved = (archive / "seg/s000001/events.txt").read_text()
        trace = read(self.run / "last-collect-trace.txt")
        self.assertRegex(trace, r"(?m)^BARRIER mode=ack generation=[1-9]\d* writers=[1-9]\d* "
                                r"main_seq=[1-9]\d* system_seq=[1-9]\d* file_seq_sum=3 log_seq_sum=5 ")
        self.assertEqual(read(self.run / "dfilter.pid"), first)
        self.assertEqual(read(self.run / "logd.pid"), first)
        emit(820)
        live = self.seg.with_name("s000002") / "events.txt"
        self.wait(lambda: all(f"seq={seq} " in read(live) for seq in (820, 821)), "두 링의 다음 세대 입력")
        for seq in (810, 811):
            self.assertEqual(saved.count(f"seq={seq} "), 1)
            self.assertNotIn(f"seq={seq} ", read(live))
        for seq in (820, 821):
            self.assertEqual(read(live).count(f"seq={seq} "), 1)
            self.assertNotIn(f"seq={seq} ", saved)
        self.assertIn("recording=1", self.command("native", "ui-state").stdout.splitlines())

    def test_f12_first_heartbeat_follows_storage_check(self):
        # 첫 세그먼트의 용량 확인을 막는다. 준비를 알린 직후에는 감독자가
        # collect.pin을 잡고 로그를 정리하는 구간이 남아 있으면 안 된다.
        self.f.shim("df", """
if [ -f "$DANPUNG_ROOT/data/nemesis/danpung-log/run/dfilter.pid" ]; then
    touch "$DANPUNG_ROOT/checking"
    while [ ! -f "$DANPUNG_ROOT/checked" ]; do sleep 0.05; done
fi
echo '/data 200.0M 100.0M 100.0M 4096'
""")
        self.log.mkdir(parents=True, exist_ok=True)
        (self.log / "session").touch()
        try:
            self.command_service()
            self.wait(lambda: (self.f.root / "checking").is_file(), "기록 세그먼트 용량 확인")
            self.assertFalse((self.seg / "hb").exists())
        finally:
            (self.f.root / "checked").touch()
        self.wait(lambda: (self.seg / "hb").is_file(), "정리 후 첫 준비 알림")

    def test_f12_collect_falls_back_when_barrier_owner_stalls(self):
        (self.f.live / "persist.danpung.lane.log").write_text("1")
        pid = self.live_without_ctl()
        token = read(self.run / "logd.pid")
        os.kill(pid, signal.SIGSTOP)
        try:
            self.command("native", "collect")
            self.wait(lambda: (self.run / "stop.request").exists(), "장벽 시간 초과 후 drain 요청")
            self.assertFalse(self.f.archive_path(1).exists())
        finally:
            os.kill(pid, signal.SIGCONT)
        self.wait(lambda: "collect done 0 " in read(self.run / "job.state"), "종료 후 저장 및 상시 재개", 20)
        self.f.open_archive(self.f.archive_path(1))
        self.assertIn("BARRIER mode=legacy", read(self.run / "last-collect-trace.txt").splitlines())
        resumed = read(self.run / "dfilter.pid")
        self.assertTrue(resumed)
        self.assertNotEqual(resumed, token)

    def test_f12_reconcile_and_set_log_on(self):
        self.live_without_ctl()
        token = read(self.run / "logd.pid")
        self.command("shell", "set", "log", "on")
        self.command("shell", "reconcile")
        self.assertEqual(read(self.run / "dfilter.pid"), token)

    def check_slow_start(self, mode):
        # ctl과 감독자가 같은 부팅 완료 조건을 보면서, 감독자의 공간 조사만 지연시킨다.
        self.f.shim("df", 'while [ ! -f "$DANPUNG_ROOT/ready" ]; do sleep 0.1; done\n'
                          "echo '/data 200.0M 100.0M 100.0M 4096'")
        result = self.command(mode, "start", check=False)
        self.assertNotEqual(result.returncode, 0)
        token = read(self.run / "logd.pid")
        self.assertTrue(token, result.stdout)
        self.assertTrue((self.log / "session").is_file())
        self.assertFalse((self.run / "dfilter.pid").exists())
        self.assertFalse((self.run / "stop.request").exists())
        (self.f.root / "ready").touch()
        self.wait(lambda: read(self.run / "dfilter.pid") == token, "기동 중인 소유자 재개")
        self.start(mode)

    def test_f12_native_slow_start(self):
        self.check_slow_start("native")

    def test_f12_shell_slow_start(self):
        self.check_slow_start("shell")

    def check_rollback(self, mode, state):
        result = self.command(mode, "start", check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(read(self.run / "state"), state)
        for path in (self.log / "session", self.run / "dfilter.pid", self.run / "ddetailf.pid",
                     self.run / "logd.pid", self.run / "start.time"):
            self.assertFalse(path.exists(), path.name)
        self.assertEqual(read(self.f.live / "persist.danpung.log"), "0")

    def test_f12_native_low_space_rollback(self):
        self.f.shim("df", "echo '/data 200.0M 199.0M 1.0M 4096'")
        self.check_rollback("native", "low_space")

    def test_f12_shell_source_open_rollback(self):
        (self.f.root / "dev/log/system").unlink()
        self.check_rollback("shell", "failed_segment")

    def test_f12_scenario_arm_and_defaults(self):
        self.live_without_ctl()
        (self.f.manager.parent / "BUILD").write_text("f12\n")
        (self.f.conf / "dev.mode").write_text("v=1 build=f12\n")
        self.command("shell", "scenario-arm")
        token = read(self.run / "logd.pid")
        self.assertEqual(read(self.run / "ddetailf.pid"), token)
        self.command("native", "defaults")
        self.assertEqual(read(self.run / "ddetailf.pid"), token)
        self.assertEqual(read(self.run / "dfilter.pid"), token)


class OwnershipContract(unittest.TestCase):
    def test_f12_direct_consumers_and_signals(self):
        self.maxDiff = None
        errors = []
        ctl_dir = ROOT / "src/d-native/crates/d-core/src/ctl"
        paths = sorted(ctl_dir.rglob("*.rs")) + sorted(MANAGER.glob("*.sh"))
        archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        if archive:
            with zipfile.ZipFile(archive) as outer, zipfile.ZipFile(io.BytesIO(outer.read("packages/danpung.zip"))) as pkg:
                rust = {ROOT / name.removeprefix("source/d-native/"): outer.read(name)
                        for name in outer.namelist()
                        if name.startswith("source/d-native/src/d-native/crates/d-core/src/ctl/") and name.endswith(".rs")}
                if not rust:
                    import json
                    from tools.cp_history_check import backend_digest, verify_backend_source
                    from tools.package_format import OUTER_INSTALL_MEMBERS
                    self.assertEqual(set(outer.namelist()), OUTER_INSTALL_MEMBERS)
                    receipt = json.loads(outer.read("BUILD_RECEIPT.json"))
                    self.assertEqual(receipt.get("outer_sources"), 0)
                    verify_backend_source(receipt, backend_digest())
                    rust = {path: path.read_bytes() for path in ctl_dir.rglob("*.rs")}
                scripts = {MANAGER / name.removeprefix("dp-manager/"): pkg.read(name)
                           for name in pkg.namelist() if name.startswith("dp-manager/") and name.endswith(".sh")}
            sources = {**rust, **scripts}
            self.assertEqual(set(sources), set(paths), "출고 Rust·셸 소비자 목록 불일치")
        else:
            sources = {path: path.read_bytes() for path in paths}
        for path, data in sources.items():
            source = data.decode("utf-8")
            code = re.sub(r"(?m)^[ \t]*(?://|#)[^\n]*", "", source)
            # 줄바꿈이나 생산자 목록을 통해 감독자의 준비 표식을 시그널 대상으로 넘기지 않는다.
            forbidden = (
                r'\b(?:signal|stop_owned)\s*\(\s*"d(?:detailf|filter)"',
                r'\b(?:for\s+\w+\s+in\s*\[|const\s+PRODUCERS\b[^=]*=\s*\[)'
                r'[^\]]*"d(?:detailf|filter)"[^\]]*\]\s*(?:;|\{[^}]*\bsignal\s*\()',
                r'\bfor\s+\w+\s+in\s+[^;\n]*\bd(?:detailf|filter)\b[^;\n]*;\s*do\b'
                r'(?:(?!\bdone\b)[\s\S])*?\b(?:kill|ll_stop_owned_file)\b',
                r'\b(?:ll_stop_owned_file|ll_signal_owned|kill)[ \t]+[^;&|\n]*'
                r'\bd(?:detailf|filter)(?:\.pid)?\b',
                r'\bll_owned\s+d(?:detailf|filter)\b\s*(?:&&|;\s*then)\s*kill\s+[^;\n]*\$OWN_PID',
            )
            for rule in forbidden:
                errors.extend(f"{path.name}: {match[0]}" for match in re.finditer(rule, code))
            if path == ctl_dir / "jobs.rs":
                code = re.sub(r"(?ms)^pub\(super\) fn (?:filter_live|detail_live)\(\)"
                              r" -> bool \{.*?^\}", "", code)
            elif path == MANAGER / "common.sh":
                code = re.sub(r"(?m)^ll_(?:filter|detail)_live\(\) \{[^\n}]*\}", "", code)
                for legacy in ("ll_stop_detail", "ll_stop_pipeline"):
                    # 두 정리 함수의 실제 외부 필터 PID 조회만 예외로 둔다.
                    code = re.sub(rf"(?ms)^{legacy}\(\) \{{.*?^\}}",
                                  lambda m: re.sub(r'\bll_owned_file\s+\S*/(?:filter|detailf)\.pid',
                                                   "", m[0]), code)
            direct = (r'\bowned\s*\(\s*"(?:filter|detailf)"\s*\)|'
                      r'\bll_owned\s+["\']?(?:filter|detailf)\b|'
                      r'\bll_owned_file\s+\S*/(?:filter|detailf)\.pid')
            errors.extend(f"{path.name}: {match[0]}" for match in re.finditer(direct, code))
        self.assertEqual(errors, [])


def load_tests(loader, suite, pattern):
    return ctl.wsl_suite(suite, __file__)


if __name__ == "__main__":
    unittest.main()
