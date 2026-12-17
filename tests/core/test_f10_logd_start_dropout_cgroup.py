"""F10. ARM 감독기 인계와 셸 폴백을 검증하고 r1과 현행 셸을 같은 로그 링에 연결한다."""
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import struct
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
MKSH = os.environ.get("MKSH") or shutil.which("mksh")
if not MKSH:
    cached = Path.home() / ".cache/danpung/privacy-mksh-R43/mksh"
    if cached.is_file():
        MKSH = str(cached)
BEFORE = "05-01 11:59:59.321"
MARK = "05-01 12:00:00.200"
SYSTEM_TAIL = "05-01 12:00:00.510"
LIVE = "05-01 12:00:01.150"
ACTIVE = "isDiPOActivated :true"
WIRELESS = "isDiPOWireless :true"
FAILED = "[ CarPlayService ] onSessionFailed()"
CREATED = "[ CarPlayService ] onSessionCreated()"


def contents(path):
    try:
        return path.read_text(encoding="utf-8")
    except FileNotFoundError:
        return ""


def fake_logcat(args):
    """태그와 버퍼 선택자를 적용하고 KitKat threadtime처럼 행에 링명을 붙이지 않는다."""
    root = Path(os.environ["F10_ROOT"])
    rings = [args[i + 1] for i, arg in enumerate(args) if arg == "-b"]
    if "-t" in args or "-d" in args:
        with (root / "probes").open("a", encoding="utf-8") as fh:
            fh.write(" ".join(args) + "\n")
        try:
            (root / "stall-next-probe").unlink()
        except FileNotFoundError:
            pass
        else:
            (root / "stalled-probe.pid").write_text(str(os.getpid()))
            # KitKat의 두 링이 계속 읽기 가능하면 -d/-t가 EOF를 내지 않을 수 있다.
            signal.pause()
            return
        if (root / "snapshot.rows").exists():
            if "system" in rings:
                print("--------- beginning of /dev/log/system")
                for line in contents(root / "snapshot.rows").splitlines():
                    if line:
                        print(line)
            return
        if "system" in rings:
            print("--------- beginning of /dev/log/system")
            other_day = (root / "rtc-correction").exists()
            if not other_day or "-d" in args:
                print(f"{SYSTEM_TAIL} 91 91 E DiPOManager: {ACTIVE}")
            if other_day:
                print(f"05-02 08:00:00.300 92 92 E DiPOManager: {ACTIVE}")
                if "-d" in args:
                    (root / "scanned-current-day").touch()
        return
    if rings != ["main", "system"] or "*:S" not in args:
        raise ValueError(f"예상 밖 logcat 인수 {args}")
    tags = {tag.split(":")[0] for tag in args if ":" in tag}
    health = "DanpungNativeEpoch" in tags
    role = "reader" if health else "detailp" if "UsbDeviceManager" in tags else "producer"
    (root / f"{role}.exec").write_text(str(os.getpid()))
    if health:
        signal.pause()
        return

    def end_stream(_signal, _frame):
        if (root / "slow-term").exists():
            time.sleep(0.35)
        (root / f"{role}.term-ns").write_text(str(time.monotonic_ns()))
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, end_stream)

    def emit(ring, stamp, tag, message, level="I"):
        if ring in rings and tag in tags:
            print(f"{stamp} 101 102 {level} {tag}: {message}", flush=True)

    if (root / "stream.mode").exists():
        print("--------- beginning of /dev/log/main")
        print("--------- beginning of /dev/log/system")
        for row in contents(root / "ring.rows").splitlines():
            if not row:
                continue
            r_ring, r_stamp, r_level, r_tag, r_msg = row.split("\t", 4)
            emit(r_ring, r_stamp, r_tag, r_msg, r_level)
        if "DanpungLogEpoch" in tags:
            mark_stamp = contents(root / "mark.stamp").strip() or MARK
            for ring, token in (line.split(None, 1) for line in contents(root / "markers").splitlines() if line.strip()):
                emit(ring, mark_stamp, "DanpungLogEpoch", token)
        for row in contents(root / "post-marker.rows").splitlines():
            if not row:
                continue
            r_ring, r_stamp, r_level, r_tag, r_msg = row.split("\t", 4)
            emit(r_ring, r_stamp, r_tag, r_msg, r_level)
        (root / f"{role}.sent").touch()
        seen = 0
        while True:
            rows = contents(root / "live.rows").splitlines()
            while seen < len(rows):
                row = rows[seen]
                seen += 1
                if not row:
                    continue
                r_ring, r_stamp, r_level, r_tag, r_msg = row.split("\t", 4)
                emit(r_ring, r_stamp, r_tag, r_msg, r_level)
            time.sleep(0.01)

    # 'beginning of'는 각 링에서 처음 한 번만 출력된다. 이후 합쳐진 행에는 링 표식이 없다.
    print("--------- beginning of /dev/log/main")
    emit("main", BEFORE, "DiPOManager", ACTIVE, "E")
    print("--------- beginning of /dev/log/system")
    emit("system", BEFORE, "CarPlayService", FAILED)
    markers = [line.split() for line in contents(root / "markers").splitlines()]
    dual = any(ring == "system" for ring, token in markers)
    for ring, token in markers:
        emit(ring, BEFORE, "DanpungLogEpoch", token + "-previous")
        emit(ring, MARK, "DanpungLogEpoch", token)
        if ring == "main" and dual and (".detail" in token) == (role == "detailp"):
            # 첫 번째 표식 뒤에 배출된 system의 과거 행. 스냅샷 상한 이내이다.
            emit("system", SYSTEM_TAIL, "DiPOManager", ACTIVE, "E")
            emit("system", SYSTEM_TAIL, "CarPlayService", FAILED)
    emit("main", LIVE, "DiPOManager", WIRELESS, "E")
    emit("system", LIVE, "CarPlayService", CREATED)
    # main 실시간 행 직후 배출되는 다른 링의 과거 행. 표식 시각을 넘긴 잔류분 및
    # 조회된 system 끝 시각과 같은 밀리초까지 양 모드에서 비교한다.
    for stamp in ("04-30 23:59:59.999", BEFORE, MARK, SYSTEM_TAIL):
        emit("system", stamp, "DiPOManager", ACTIVE, "E")
        emit("system", stamp, "CarPlayService", FAILED)
    if (root / "rtc-correction").exists():
        emit("system", "05-02 08:00:00.300", "DiPOManager", ACTIVE, "E")
        emit("system", "05-02 08:00:00.300", "CarPlayService", FAILED)
    (root / f"{role}.sent").touch()
    signal.pause()


@unittest.skipUnless(os.name == "posix" and MKSH, "Linux/WSL mksh 필요")
class LogdStartDropoutTest(unittest.TestCase):
    def setUp(self):
        from tests.core.test_dlogd_parity import oracle_bytes
        self.oracle_bytes=oracle_bytes
        temp = tempfile.TemporaryDirectory(prefix="danpung-f10-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.nemesis = self.root / "data/nemesis"
        self.manager = self.nemesis / "apps/danpung/dp-manager"
        self.commands = self.root / "system/bin"
        self.log = self.nemesis / "danpung-log"
        self.seg = self.log / "seg/s000001"
        self.run_dir = self.log / "run"
        self.config = self.nemesis / "danpung-control"
        self.cgroup = self.root / "dev/cpuctl"
        self.native = self.nemesis / "danpung-native"
        self.status = self.root / "proc/asound/card0/pcm0p/sub0/status"
        mixer = self.root / "proc/201/task/202"
        for directory in (self.manager, self.commands, self.config, self.native,
                          mixer, self.status.parent, self.cgroup / "apps", self.cgroup / "bg_non_interactive"):
            directory.mkdir(parents=True)
        for group in ("apps", "bg_non_interactive"):
            (self.cgroup / group / "tasks").touch()
        self.status.write_text("state: RUNNING\navail: 32\n")
        (self.root / "proc/201/comm").write_text("mediaserver\n")
        (mixer / "comm").write_text("AudioOut_65\n")
        self.schedstat = mixer / "schedstat"
        self.schedstat.write_text("2000000000 1000000000 8\n")
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.native.joinpath("generation").write_text(f"v2 {boot} aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa\n")
        self.env = dict(os.environ, F10_ROOT=str(self.root), F10_PYTHON=sys.executable,
                        F10_TEST=str(Path(__file__).resolve()), PYTHONDONTWRITEBYTECODE="1")
        self.processes = []
        self.addCleanup(self.cleanup_processes)
        for name in ("mkdir", "chmod", "rm", "sleep", "grep", "df", "du"):
            (self.commands / name).symlink_to(shutil.which(name))
        (self.commands / "sh").symlink_to(MKSH)
        self.command("id", "echo 'uid=0(root)'")
        self.command("setprop", 'echo "$1=$2" >> "$F10_ROOT/setprops"\nexit 0')
        self.command("sync", "exit 0")
        # 생산자 종료와 필터 완료를 같은 경과 시계로 잰다. RTC 변경은 시험 대상이다.
        self.command("mv", """case "$2" in
    */filter.done|*/detail.done)
        /bin/mv "$@" && "$F10_PYTHON" -I -B -S -c 'import time; print(time.monotonic_ns())' > "$F10_ROOT/${2##*/}.ns" ;;
    *) exec /bin/mv "$@" ;;
esac""")
        self.command("getprop", """case "$1" in
    sys.boot_completed|persist.danpung.lane.log|persist.danpung.log|persist.danpung.detail.log) echo 1 ;;
    ro.build.product) echo NEEV.KOR.0000.V039.001.260902 ;;
esac""")
        self.command("date", """_clk='05-01 12:00:00'
[ ! -f "$F10_ROOT/clock" ] || IFS= read -r _clk < "$F10_ROOT/clock"
case "$1" in
    '+%m-%d %H:%M:%S') echo "$_clk" ;;
    '+%m-%d') echo "${_clk%% *}" ;;
    *) exec /bin/date "$@" ;;
esac""")
        self.command("renice", '[ "$#" = 2 ] || exit 64\necho "$1 $2" >> "$F10_ROOT/nice"')
        self.command("dumpsys", 'echo "$$ $*" >> "$F10_ROOT/dumps"')
        self.command("log", """[ "$#" = 5 ] && [ "$1 $2 $3" = '-p i -t' ] || exit 64
[ "$4" != DanpungLogEpoch ] || echo "main $5" >> "$F10_ROOT/markers"
""")
        self.command("logcat", 'exec "$F10_PYTHON" -I -B "$F10_TEST" --logcat "$@"')

    def command(self, name, body):
        path = self.commands / name
        path.write_text("#!/bin/sh\n" + body.strip() + "\n", encoding="utf-8")
        path.chmod(0o755)

    def install(self, r1=False, dual=False, native=False):
        names = ("common.sh", "logd.sh", "logfilter.sh", "detailfilter.sh", "native-health.sh")
        if not r1:
            from tests.core.test_dlogd_parity import oracle_bytes
            scripts = {name:oracle_bytes(name) for name in names}
        else:
            from tests.core.r1_oracle import read_script
            scripts = {name: read_script(name) for name in names}
        for name, raw in scripts.items():
            data = raw.decode("utf-8")
            mapped = re.sub(r"(?<![\w./])/(data|system|vendor|sbin|dev/cpuctl|proc/asound)\b",
                            lambda m: str(self.root) + m.group(), data)
            # 프로세스 소유권 검사는 실제 /proc, 합성 믹서 스레드 검색만 시험 경로를 참조한다.
            mapped = mapped.replace("/proc/[0-9]*/comm", str(self.root / "proc/[0-9]*/comm"))
            (self.manager / name).write_text(mapped, encoding="utf-8")
        if dual:
            dcore = self.manager.parent / "bin/DCore"
            dcore.parent.mkdir()
            dcore.write_text("#!/bin/sh\n" + """case "$1" in logd|health) exit 75 ;; esac
[ "$#" = 2 ] && [ "$1" = log-epoch ] || exit 64
echo "main $2" >> "$F10_ROOT/markers"
echo "system $2" >> "$F10_ROOT/markers"
""")
            dcore.chmod(0o755)

    def launch(self, script):
        proc = subprocess.Popen([MKSH, self.manager / script], env=self.env,
                                start_new_session=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.processes.append(proc)
        return proc

    def cleanup_processes(self):
        for proc in self.processes:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            proc.wait(timeout=5)

    def wait_for(self, label, ready, timeout=12):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            value = ready()
            if value:
                return value
            time.sleep(0.01)
        self.fail(f"{label} 시간 초과, 서비스 종료 코드 {[p.poll() for p in self.processes]}, "
                  f"상태 {contents(self.run_dir / 'state')!r}, "
                  f"세그먼트 {[p.name for p in self.seg.glob('*')]}")

    def registered_pids(self, roles, previous=None):
        pids = {}
        for role in roles:
            row = contents(self.run_dir / f"{role}.pid").split()
            if not row:
                return {}
            pid = int(row[0])
            if previous is not None and pid == previous[role]:
                return {}
            pids[role] = pid
        return pids

    def test_observer_waits_for_republished_filter_pid(self):
        pid = self.root / "filter.pid"
        pid.write_text("31 old", encoding="utf-8")
        read = Path.read_text
        attempts = []

        def rotate_before_open(path, *args, **kwargs):
            attempts.append(path)
            if len(attempts) == 1:
                path.unlink()
                try:
                    return read(path, *args, **kwargs)
                finally:
                    path.write_text("32 current", encoding="utf-8")
            return read(path, *args, **kwargs)

        with patch.object(Path, "read_text", rotate_before_open):
            self.assertEqual(self.wait_for("filter PID 재등록", lambda: contents(pid)), "32 current")
        self.assertEqual(attempts, [pid, pid])
        with self.assertRaises(IsADirectoryError):
            contents(self.root)

    def assert_scheduled(self, pid, group, nice):
        self.assertIn(str(pid), contents(self.cgroup / group / "tasks").splitlines(), (group, pid))
        self.assertIn(f"{nice} {pid}", contents(self.root / "nice").splitlines())

    def run_services(self, r1=False, dual=False, crash_native=False):
        self.install(r1, dual)
        health = self.launch("native-health.sh")
        supervisor = self.launch("logd.sh")
        if crash_native:
            # 부팅 대기 중인 실제 ARM 감독기 한 번을 중단한다. 셸이 다시 등록되기 전 iAP2 복구를 관찰한다.
            def native_pid():
                calls = contents(self.root / "native.calls").splitlines()
                owner = contents(self.run_dir / "logd.pid").split()
                if len(calls) == 2 and owner and owner[0] == calls[-1].split()[0]:
                    return int(owner[0])
                return None
            pid = self.wait_for("ARM 감독기 등록", native_pid)
            (self.run_dir / "iap2.saved").write_text("persist.iap2.debug.dbg=f\n")
            (self.run_dir / "iap2.touched").touch()
            os.kill(pid, signal.SIGKILL)
        roles = ("logd", "producer", "filter", "detailp", "detailf", "connsnap", "sampler")
        pids = self.wait_for("감독기와 자식 등록", lambda: self.registered_pids(roles))
        self.assertEqual(pids["logd"], supervisor.pid)
        for role in ("producer", "detailp"):
            self.wait_for(f"{role} 백로그 완료", lambda: (self.root / f"{role}.sent").exists())
            self.assertEqual(int(contents(self.root / f"{role}.exec")), pids[role])
        reader = int(self.wait_for("native-health logcat", lambda: contents(self.root / "reader.exec")))
        self.wait_for("실시간 main 이벤트", lambda: "state.dipowireless=1" in contents(self.seg / "live.kv"))
        self.wait_for("system 실시간 기본 이벤트", lambda: "domain=2 event=1 a=0" in contents(self.seg / "events.txt"))
        self.wait_for("system 실시간 상세 이벤트", lambda: "ev=created" in contents(self.seg / "sessions.txt"))
        if r1:
            self.assertFalse((self.root / "nice").exists())
            self.assertEqual(contents(self.cgroup / "bg_non_interactive/tasks"), "")
            self.wait_for("r1 과거 system 상태", lambda: "state.dipo=1" in contents(self.seg / "live.kv"))
            self.wait_for("r1 과거 오류", lambda: (self.seg / "fault.mark").exists())
        else:
            marker_rows = contents(self.root / "markers").splitlines()
            boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
            token = f"{boot}:s000001:{supervisor.pid}"
            expected_rings = ["main", "system"] if dual else ["main"]
            self.assertEqual([ring for ring, value in (s.split() for s in marker_rows) if value == token],
                             expected_rings)
            detail = {s.split()[1] for s in marker_rows if s.split()[1] != token}
            self.assertEqual(len(detail), 1)
            detail_token = detail.pop()
            self.assertRegex(detail_token, rf"^{boot}:s000001\.detail[0-9]+:{supervisor.pid}$")
            self.assertEqual([ring for ring, value in (s.split() for s in marker_rows) if value == detail_token],
                             expected_rings)
            for role in ("logd", "producer", "filter", "detailp", "detailf", "connsnap"):
                self.assert_scheduled(pids[role], "bg_non_interactive", 19)
            for pid in (health.pid, reader):
                self.assert_scheduled(pid, "bg_non_interactive", 19)
            self.assert_scheduled(pids["sampler"], "apps", 0)
            self.check_sampler()
            (self.seg / "audiowant.mark").write_text("1 1\n")
            dumps = self.root / "dumps"
            for name in ("-l", "bluetooth_manager", "audio", "media.audio_flinger"):
                self.wait_for(f"dumpsys {name}", lambda: any(row.endswith(" " + name)
                              for row in contents(dumps).splitlines()))
            for row in contents(dumps).splitlines():
                self.assert_scheduled(int(row.split()[0]), "apps", 0)

        if dual:
            (self.run_dir / "stop.request").touch()
        else:
            supervisor.terminate()
        self.wait_for("두 필터 EOF", lambda: all((self.seg / f"{r}.done").exists() for r in ("filter", "detail")))
        self.assertEqual(supervisor.wait(timeout=12), 0)
        if not r1:
            for producer, consumer, done in (("producer", "filter", "filter.done"), ("detailp", "detailf", "detail.done")):
                self.assert_scheduled(pids[consumer], "apps", 0)
                term_ns = int(contents(self.root / f"{producer}.term-ns"))
                done_ns = int(contents(self.root / f"{done}.ns"))
                elapsed_ms = (done_ns - term_ns) / 1e6
                self.assertGreaterEqual(elapsed_ms, 0)
                self.assertLessEqual(elapsed_ms, 200, f"{consumer} EOF {elapsed_ms:.2f} ms")
                print(f"f10 {'W1b' if dual else 'W1a'} {consumer} EOF {elapsed_ms:.2f} ms", flush=True)
            self.assertNotIn("state.dipo=1", contents(self.seg / "live.kv"))
            self.assertNotIn("domain=7 event=1", contents(self.seg / "events.txt"))
            self.assertNotIn("ev=end", contents(self.seg / "sessions.txt"))
            self.assertFalse((self.seg / "fault.mark").exists())
            self.assertFalse((self.log / "faults/fault-cp-end.txt").exists())
        health.terminate()
        self.assertEqual(health.wait(timeout=4), 0)

    def check_sampler(self):
        pcm = int(self.wait_for("PCM 등록", lambda: contents(self.run_dir / "pcm.pid")).split()[0])
        self.assert_scheduled(pcm, "apps", 0)
        stats = self.seg / "pcm.stats"
        self.wait_for("ALSA avail", lambda: "avail=32" in contents(stats))
        self.assertIn("sched_group=apps sched_nice=0", contents(stats))
        sched_tmp = self.schedstat.with_suffix(".tmp")
        sched_tmp.write_text("2200000000 1005000000 16\n")
        sched_tmp.replace(self.schedstat)
        self.wait_for("믹서 run_delay 5 ms", lambda: "run_delay_valid_us=5000 " in contents(stats))

        def late_count():
            match = re.search(r"\bxrun_indeterminate=(\d+)", contents(stats))
            return int(match[1]) if match else 0

        before = late_count()
        os.kill(pcm, signal.SIGSTOP)
        time.sleep(0.4)
        os.kill(pcm, signal.SIGCONT)
        self.wait_for("XRUN 판정 불가 증가", lambda: late_count() > before)
        delayed = dict(field.split("=", 1) for field in contents(stats).split())
        self.assertGreater(int(delayed["late_samples"]), 0)
        self.assertEqual((delayed["xrun_samples"], delayed["xrun"]), ("0", "indeterminate"))
        self.assertIn(" run_delay_ms=indeterminate ", contents(stats))
        status_tmp = self.status.with_suffix(".tmp")
        status_tmp.write_text("state: XRUN\navail: 57\n")
        status_tmp.replace(self.status)
        self.wait_for("ALSA XRUN 관측", lambda: " xrun=1 " in contents(stats) and "avail=57" in contents(stats))
        observed = dict(field.split("=", 1) for field in contents(stats).split())
        self.assertGreater(int(observed["late_samples"]), 0)
        self.assertGreater(int(observed["xrun_samples"]), 0)
        self.assertEqual(observed["xrun"], "1")

    def test_f10_r1_oracle_only(self):
        self.run_services(r1=True)

    def test_f10_logd_start_dropout_cgroup(self):
        from tests.core.logd_archive_fixture import native_logd, logd_members
        engine=native_logd(self.root)
        wrapper=logd_members(["logd.sh"])["logd.sh"]
        self.assertIn(b'BIN=$APPS/danpung/bin/DCore', wrapper)
        self.assertIn(b'APPS=/data/nemesis/storage/apps', wrapper)
        self.assertIn(b'/system/bin/toolbox readlink "$APPS"', wrapper)
        self.assertEqual(wrapper.splitlines()[-1], b'exec "$BIN" logd supervise "$@"')
        self.assertLessEqual(len(wrapper.splitlines()), 15)
        props=self.root/"props";props.mkdir()
        rings=self.root/"dev/log";rings.mkdir(parents=True)
        writers=[]
        for ring in ("main","system"):
            fifo=rings/ring
            os.mkfifo(fifo)
            fd=os.open(fifo,os.O_RDWR)
            writers.append(fd)
            self.addCleanup(os.close,fd)
        (self.root/"data/property").mkdir()
        for key,value in (("sys.boot_completed","1"),("ro.build.product","NEEV.KOR.0000.V039.001.260902"),
                          ("persist.danpung.lane.log","1"),("persist.danpung.detail.log","0")):
            (props/key).write_text(value)
        env=dict(os.environ,DANPUNG_ROOT=str(self.root),DANPUNG_PROP_MOCK_DIR=str(props),DANPUNG_DEV_LOG_DIR=str(rings))
        (self.manager.parent / "BUILD").write_text("fixture\n")
        raw = self.config / "aaraw.on"
        raw.write_text("on\n")
        proc=subprocess.Popen([*engine.prefix(),"logd","supervise"],env=env,start_new_session=True)
        self.processes.append(proc)
        self.wait_for("native recorder startup",lambda:(self.seg/"hb").exists())
        owner=contents(self.run_dir/"logd.pid")
        self.assertEqual(owner,contents(self.run_dir/"ddetailf.pid"))
        self.assertEqual(int(owner.split()[0]),proc.pid)
        for i,fd in enumerate(writers):
            msg=f"climprobe v=1 seq={i+1}"
            payload=b"\x04DanpungClimate\0"+msg.encode()+b"\0"
            sec=time.time()
            os.write(fd,struct.pack("<HHiiii",len(payload),0,21,22,int(sec),int(sec%1*1e9))+payload)
        sec=time.time()
        for tag,message in (("danpung-private-daemon","status=7"),("OEMExtra","AC : Recv -> phase=2\nUNRELATED_PRIVATE_TEXT"),
                            ("OEMRenderer","aadisp v=1 seq=3")):
            payload=b"\x04"+tag.encode()+b"\0"+message.encode()+b"\0"
            os.write(writers[0],struct.pack("<HHiiii",len(payload),0,21,22,int(sec),int(sec%1*1e9))+payload)
        self.wait_for("unlisted high signal",lambda:all(s in contents(self.seg/"detail.txt") for s in ("status=7","AC : Recv -> phase=2")))
        for name in ("navlog.txt","events.txt","detail.txt"):
            self.wait_for(name,lambda:name and all(f"climprobe v=1 seq={n}" in contents(self.seg/name) for n in (1,2)))
        for name in ("navlog.txt","events.txt","detail.txt"):
            self.wait_for(name,lambda:"aadisp v=1 seq=3" in contents(self.seg/name))
            self.assertNotIn("UNRELATED_PRIVATE_TEXT",contents(self.seg/name))
        self.assertFalse(raw.exists(), "ordinary recording must clear a stale raw capture marker")
        (self.config / "dev.mode").write_text("v=1 build=fixture\n")
        self.wait_for("current developer mode activates raw capture", raw.is_file)
        proc.terminate()
        self.assertEqual(proc.wait(timeout=20),0)
        for name in ("detail.done","filter.done","seg.kib","pcm.stats","procs.txt","conn.txt"):
            self.assertTrue((self.seg/name).is_file(),name)
        self.assertFalse((self.config/"aaraw.on").exists())
        self.assertFalse((self.run_dir/"logd.pid").exists())
        for key in ("persist.iap2.debug.dbg","persist.iap2.debug.data","persist.iap2.dbg.control","persist.iap2.data.control"):
            self.assertEqual((props/key).read_text(),"f")

    def test_packaged_native_supervise_happy_path(self):
        from tests.core.logd_archive_fixture import native_logd
        engine=native_logd(self.root)
        props=self.root/"props";props.mkdir()
        (self.root/"data/property").mkdir()
        (props/"sys.boot_completed").write_text("1")
        (props/"ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902")
        env=dict(os.environ,DANPUNG_ROOT=str(self.root),DANPUNG_PROP_MOCK_DIR=str(props))
        subprocess.run([*engine.prefix(),"logd","supervise"],env=env,timeout=12,check=True)
        self.assertEqual(contents(self.run_dir/"state"),"idle\n")
        self.assertFalse((self.config/"aaraw.on").exists())

    def test_dual_marker(self):
        # RTC를 하루 되돌린 합성 링: 최신 벽시각과 현재 날짜가 달라 같은 날의 상한을 별도로 읽는다.
        (self.root / "rtc-correction").touch()
        self.run_services(dual=True)
        self.assertTrue((self.root / "scanned-current-day").exists())

    def test_missing_second_marker_withholds_both_filters(self):
        self.install()
        self.seg.mkdir(parents=True)
        (self.log / "faults").mkdir()
        # main에는 맞는 표식이 있지만 system 표식이 리더 기동 전 링에서 밀려났다.
        token = "abcd:s000001:500"
        data = "\n".join((f"{MARK} 501 501 I DanpungLogEpoch: {token}",
                          f"{MARK} 501 501 I DanpungLogEpoch: {token}1",
                          f"{MARK} 501 501 W DanpungLogEpoch: {token}",
                          f"{LIVE} 502 503 E DiPOManager: {ACTIVE}",
                          f"{LIVE} 502 503 I CarPlayService: {FAILED}")) + "\n"
        env = dict(self.env, PATH=str(self.commands))
        for name, cutoff in (("logfilter", MARK + "|0"), ("detailfilter", MARK)):
            subprocess.run([MKSH, self.manager / f"{name}.sh", self.seg, cutoff, token, "2"],
                           input=data, text=True, capture_output=True, check=True, env=env, timeout=4)
        self.assertEqual(contents(self.seg / "events.txt"), "")
        self.assertFalse((self.seg / "live.kv").exists())
        self.assertFalse((self.seg / "fault.mark").exists())
        self.assertFalse((self.seg / "sessions.txt").exists())
        self.assertEqual(list((self.log / "faults").iterdir()), [])

    def test_stalled_snapshot_is_reaped_before_live_recovery(self):
        self.install()
        (self.root / "stall-next-probe").touch()
        supervisor = self.launch("logd.sh")
        probe = int(self.wait_for("응답 없는 첫 조회", lambda: contents(self.root / "stalled-probe.pid")))
        self.assertFalse((self.root / "producer.exec").exists())
        self.assertFalse((self.seg / "live.kv").exists())
        self.wait_for("감독기의 조회 프로세스 회수", lambda: not Path(f"/proc/{probe}").exists(), timeout=10)
        self.wait_for("후속 조회 성공 후 실시간 재개", lambda: "state.dipowireless=1" in contents(self.seg / "live.kv"),
                      timeout=15)
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        tokens = contents(self.root / "markers").splitlines()
        # 스냅샷을 표식 기록 전에 수행하므로 실패한 첫 시도에서는 표식이 기록되지 않는다.
        self.assertNotIn(f"main {boot}:s000001:{supervisor.pid}", tokens)
        self.assertIn(f"main {boot}:s000001.retry1:{supervisor.pid}", tokens)
        self.assertNotIn("domain=7 event=1", contents(self.seg / "events.txt"))
        supervisor.terminate()
        self.assertEqual(supervisor.wait(timeout=12), 0)

    def test_scheduling_overrides_and_missing_cgroup(self):
        self.install()
        bg = self.cgroup / "bg_non_interactive/tasks"
        common = self.manager / "common.sh"
        command = '. "$1"; ll_sched_bg; ll_sched_apps'
        env = dict(self.env, PATH=str(self.commands))
        for value, want in (("0", 0), ("11", 11), ("19", 19), ("20", 19), ("-1", 19), ("x", 19)):
            with self.subTest(nice=value):
                (self.config / "cg.nice").write_text(value if value == "11" else value + "\n")
                proc = subprocess.Popen([MKSH, "-c", command, "f10", common], env=env)
                self.assertEqual(proc.wait(timeout=3), 0)
                self.assert_scheduled(proc.pid, "bg_non_interactive", want)
                self.assert_scheduled(proc.pid, "apps", 0)
        (self.config / "cg.mode").write_text("off")
        before_bg = contents(bg)
        proc = subprocess.Popen([MKSH, "-c",
                                 '. "$1"; ll_sched_bg; echo "bg=$LL_SCHED_GROUP/$LL_SCHED_NICE"; '
                                 'll_sched_apps; echo "apps=$LL_SCHED_GROUP/$LL_SCHED_NICE"',
                                 "f10", common], env=env, stdout=subprocess.PIPE, text=True)
        out, _ = proc.communicate(timeout=3)
        self.assertEqual(proc.returncode, 0)
        # cg.mode=off는 bg 강등만 생략하고 apps 복구는 항상 수행해야 한다.
        self.assertEqual(before_bg, contents(bg))
        self.assert_scheduled(proc.pid, "apps", 0)
        self.assertEqual(out.splitlines(), ["bg=off/off", "apps=apps/0"])
        (self.config / "cg.mode").unlink()
        bg.unlink()
        nested = self.cgroup / "apps/bg_non_interactive/tasks"
        nested.parent.mkdir()
        nested.touch()
        proc = subprocess.Popen([MKSH, "-c", command, "f10", common], env=env)
        self.assertEqual(proc.wait(timeout=3), 0)
        self.assert_scheduled(proc.pid, "apps/bg_non_interactive", 19)
        self.assert_scheduled(proc.pid, "apps", 0)
        self.assertFalse(bg.exists())
        nested.unlink()
        subprocess.run([MKSH, "-c", command, "f10", common], check=True, env=env)
        self.assertFalse(bg.exists())
        self.assertFalse(nested.exists())

    def set_clock(self, value):
        tmp = self.root / "clock.tmp"
        tmp.write_text(value + "\n", encoding="utf-8")
        tmp.replace(self.root / "clock")

    def append_row(self, filename, ring, stamp, level, tag, message):
        with (self.root / filename).open("a", encoding="utf-8") as fh:
            fh.write(f"{ring}\t{stamp}\t{level}\t{tag}\t{message}\n")

    def pid_dead(self, pid):
        stat = Path(f"/proc/{pid}/stat")
        if not stat.exists():
            return True
        try:
            text = stat.read_text()
        except OSError:
            return True
        rest = text.rsplit(") ", 1)[-1].split()
        return bool(rest) and rest[0] in ("Z", "X", "x")

    def test_dcore_fallback_and_killswitches(self):
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        for label, body in (
            ("exit64_partial", 'echo "main $2" >> "$F10_ROOT/markers"\nexit 64'),
            ("exit75", "exit 75"),
            ("exit126", "exit 126"),
            ("exit127", "exit 127"),
            ("sigsegv", "kill -SEGV $$"),
        ):
            with self.subTest(case=label):
                self.setUp()
                self.install()
                dcore = self.manager.parent / "bin/DCore"
                dcore.parent.mkdir(exist_ok=True)
                dcore.write_text('#!/bin/sh\ncase "$1" in logd|health) exit 75 ;; esac\n' + body + "\n", encoding="utf-8")
                dcore.chmod(0o755)
                supervisor = self.launch("logd.sh")
                self.wait_for(f"{label} 실시간 main", lambda: "state.dipowireless=1" in contents(self.seg / "live.kv"))
                self.wait_for(f"{label} 실시간 상세", lambda: "ev=created" in contents(self.seg / "sessions.txt"))
                markers = contents(self.root / "markers").splitlines()
                self.assertIn(f"main {boot}:s000001:{supervisor.pid}.fb", markers)
                self.assertTrue(any(m.startswith(f"main {boot}:s000001.detail") and m.endswith(f":{supervisor.pid}.fb")
                                    for m in markers), markers)
                self.assertFalse(any(".retry" in m for m in markers), markers)
                self.assertNotIn("state.dipo=1", contents(self.seg / "live.kv"))
                self.assertNotIn("ev=end", contents(self.seg / "sessions.txt"))
                fuse = self.config / "dcrash.logd"
                if label in ("exit75", "exit126", "exit127"):
                    self.assertFalse(fuse.exists(), label)
                else:
                    self.assertEqual(contents(fuse), f"{boot} 2\n", label)
                    self.assertEqual(stat.S_IMODE(fuse.stat().st_mode), 0o644, label)
                supervisor.terminate()
                self.assertEqual(supervisor.wait(timeout=12), 0)
                self.cleanup_processes()

        for kind, name in (
            ("file", "D.off"),
            ("file", "D.off.safemode"),
            ("file", "DCore.off"),
            ("file", "DLogd.off"),
            ("dangling_symlink", "DCore.off"),
            ("dangling_symlink", "DLogd.off"),
            ("dcore_symlink", "DCore"),
        ):
            with self.subTest(killswitch=f"{kind}:{name}"):
                self.setUp()
                self.install()
                dcore = self.manager.parent / "bin/DCore"
                dcore.parent.mkdir(exist_ok=True)
                target = self.root / "dcore.real"
                target.write_text('#!/bin/sh\ntouch "$F10_ROOT/dcore.invoked"\nexit 0\n', encoding="utf-8")
                target.chmod(0o755)
                if kind == "dcore_symlink":
                    dcore.symlink_to(target)
                else:
                    shutil.copy2(target, dcore)
                    ks = self.config / name
                    if kind == "file":
                        ks.write_text("1\n", encoding="utf-8")
                    else:
                        ks.symlink_to(self.root / "nonexistent-target")
                supervisor = self.launch("logd.sh")
                self.wait_for(f"{kind}:{name} 실시간", lambda: "state.dipowireless=1" in contents(self.seg / "live.kv"))
                self.assertFalse((self.root / "dcore.invoked").exists())
                markers = contents(self.root / "markers").splitlines()
                self.assertIn(f"main {boot}:s000001:{supervisor.pid}", markers)
                supervisor.terminate()
                self.assertEqual(supervisor.wait(timeout=12), 0)
                self.cleanup_processes()

    def test_dcore_logd_fuse_blocks_after_two_crashes_and_ignores_delegation(self):
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.install()
        self.config.chmod(0o700)
        dcore = self.manager.parent / "bin/DCore"
        dcore.parent.mkdir(exist_ok=True)
        dcore.write_text(
            '#!/bin/sh\ncase "$1" in logd|health) exit 75 ;; esac\nulimit -c 0\necho "$*" >> "$F10_ROOT/dcore.calls"\nkill -SEGV $$\n',
            encoding="utf-8",
        )
        dcore.chmod(0o755)
        fuse = self.config / "dcrash.logd"

        # First supervisor hits basic + detail epochs (2 crashes) and trips dcrash.logd to "<boot> 2".
        sup1 = self.launch("logd.sh")
        self.wait_for("s000001 실시간", lambda: "state.dipowireless=1" in contents(self.seg / "live.kv")
                      and "ev=created" in contents(self.seg / "sessions.txt"))
        self.assertEqual(contents(fuse), f"{boot} 2\n")
        self.assertEqual(stat.S_IMODE(fuse.stat().st_mode), 0o644)
        self.assertEqual(stat.S_IMODE(self.config.stat().st_mode), 0o755)
        self.assertEqual(len(contents(self.root / "dcore.calls").splitlines()), 2)
        sup1.terminate()
        self.assertEqual(sup1.wait(timeout=12), 0)

        # Second supervisor in the same boot must skip DCore completely (3rd+ epoch) and emit plain token.
        (self.run_dir / "stop.wall").unlink(missing_ok=True)
        (self.run_dir / "last.stamp").unlink(missing_ok=True)
        (self.run_dir / "last.detail.stamp").unlink(missing_ok=True)
        seg2 = self.log / "seg/s000002"
        sup2 = self.launch("logd.sh")
        self.wait_for("s000002 퓨즈 우회 실시간", lambda: "state.dipowireless=1" in contents(seg2 / "live.kv")
                      and "ev=created" in contents(seg2 / "sessions.txt"))
        self.assertEqual(len(contents(self.root / "dcore.calls").splitlines()), 2)
        markers = contents(self.root / "markers").splitlines()
        self.assertIn(f"main {boot}:s000002:{sup2.pid}", markers)
        self.assertNotIn(f"main {boot}:s000002:{sup2.pid}.fb", markers)
        sup2.terminate()
        self.assertEqual(sup2.wait(timeout=12), 0)

        # Previous-boot dcrash.logd must allow retrying again.
        fuse.write_text("00000000-0000-4000-8000-000000000000 2\n", encoding="utf-8")
        (self.run_dir / "stop.wall").unlink(missing_ok=True)
        (self.run_dir / "last.stamp").unlink(missing_ok=True)
        (self.run_dir / "last.detail.stamp").unlink(missing_ok=True)
        seg3 = self.log / "seg/s000003"
        sup3 = self.launch("logd.sh")
        self.wait_for("이전 부팅 퓨즈 재시도", lambda: "state.dipowireless=1" in contents(seg3 / "live.kv")
                      and "ev=created" in contents(seg3 / "sessions.txt"))
        self.assertEqual(len(contents(self.root / "dcore.calls").splitlines()), 4)
        self.assertEqual(contents(fuse), f"{boot} 2\n")
        sup3.terminate()
        self.assertEqual(sup3.wait(timeout=12), 0)

    def run_rollover_case(self, day1, day2):
        self.install()
        (self.root / "stream.mode").touch()
        self.set_clock(f"{day1} 23:59:59")
        (self.root / "mark.stamp").write_text(f"{day1} 23:59:59.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"{day1} 23:59:59.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        self.append_row("ring.rows", "system", f"{day1} 23:59:59.100", "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", f"{day1} 23:59:59.100", "I", "CarPlayService", FAILED)
        supervisor = self.launch("logd.sh")
        self.wait_for("s000001 파이프라인", lambda: all(contents(self.run_dir / f"{r}.pid")
                                                    for r in ("producer", "filter", "detailp", "detailf")))
        self.wait_for("s000001 백로그 완료", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())

        pre_stamp = f"{day1} 23:59:59.990"
        self.append_row("ring.rows", "main", pre_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("ring.rows", "system", pre_stamp, "I", "CarPlayService", CREATED)
        self.append_row("live.rows", "main", pre_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("live.rows", "system", pre_stamp, "I", "CarPlayService", CREATED)
        self.wait_for("자정 직전 기본 기록", lambda: pre_stamp in contents(self.seg / "events.txt"))
        self.wait_for("자정 직전 상세 기록", lambda: pre_stamp in contents(self.seg / "sessions.txt"))

        # 자정 직후 벽시각이 이미 00:00:01이어도 재부착은 floor를 00:00:01.000으로 밀지 않고 00:00:00.100을 보존한다.
        post_stamp = f"{day2} 00:00:00.100"
        trailing_old = f"{day1} 23:59:59.500"
        self.set_clock(f"{day2} 00:00:01")
        self.append_row("ring.rows", "main", post_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", post_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        # 새 날 첫 행 뒤에 섞여 나오는 전날 system 잔류분은 s000002로 복제되면 안 된다.
        self.append_row("ring.rows", "system", trailing_old, "I", "CarPlayService", FAILED)
        t0 = time.monotonic()
        self.append_row("live.rows", "main", post_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("live.rows", "system", post_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")

        seg2 = self.log / "seg/s000002"
        self.wait_for("자정 직후 기본 무손실 포착",
                      lambda: post_stamp in contents(seg2 / "events.txt")
                      and "state.dipo=1" in contents(seg2 / "live.kv"), timeout=6)
        self.wait_for("자정 직후 상세 무손실 포착",
                      lambda: post_stamp in contents(seg2 / "sessions.txt")
                      and post_stamp in contents(seg2 / "detail.txt"), timeout=6)
        elapsed = time.monotonic() - t0
        # pause 5 대기 없이 즉시 재부착해야 한다.
        self.assertLess(elapsed, 3.0, f"자정 재부착 지연 {elapsed:.2f}s")
        self.assertEqual(contents(self.seg / "filter.done").strip(), "ok")
        self.assertEqual(contents(self.seg / "detail.done").strip(), "ok")
        self.assertNotIn("pipeline_restart", contents(self.log / "marks.txt"))
        self.assertIn("ring_gap=0", contents(seg2 / "seg.meta"))
        self.assertIn(f"skip_before={day2} 00:00:00.000|0", contents(seg2 / "seg.meta"))
        self.assertNotIn(pre_stamp, contents(seg2 / "events.txt"))
        self.assertNotIn(trailing_old, contents(seg2 / "sessions.txt"))
        self.assertNotIn("ev=end", contents(seg2 / "sessions.txt"))
        supervisor.terminate()
        self.assertEqual(supervisor.wait(timeout=12), 0)

    def test_midnight_rollover_lossless_reattach(self):
        self.run_rollover_case("12-06", "12-07")

    def test_year_end_rollover_lossless_reattach(self):
        self.run_rollover_case("12-31", "01-01")

    def test_same_day_clock_rollback_clamp_and_live_retention(self):
        self.install()
        (self.root / "stream.mode").touch()
        self.set_clock("05-01 12:00:00")
        (self.root / "mark.stamp").write_text("05-01 12:00:00.200\n", encoding="utf-8")
        # 같은 날 미래 시각(15:00:00.300)이 system 링에 남아 있어도 EPOCH_FLOOR는 _now 이하로 클램프되어야 한다.
        (self.root / "snapshot.rows").write_text(
            f"05-01 11:59:00.100 91 91 E DiPOManager: {ACTIVE}\n"
            f"05-01 15:00:00.300 92 92 E DiPOManager: {ACTIVE}\n",
            encoding="utf-8",
        )
        supervisor = self.launch("logd.sh")
        self.wait_for("파이프라인 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        probes = contents(self.root / "probes").splitlines()
        self.assertTrue(probes)
        for line in probes:
            self.assertNotIn("-t ", line)
            self.assertNotIn("*:V", line)
            self.assertIn("-d ", line)
            self.assertIn("-b system", line)
        self.assertIn("skip_before=05-01 12:00:00.000|0", contents(self.seg / "seg.meta"))

        self.append_row("live.rows", "main", "05-01 12:00:01.150", "E", "DiPOManager", WIRELESS)
        self.append_row("live.rows", "system", "05-01 12:00:01.150", "I", "CarPlayService", CREATED)
        self.wait_for("실시간 진입", lambda: "state.dipowireless=1" in contents(self.seg / "live.kv")
                      and "ev=created" in contents(self.seg / "sessions.txt"))

        # live 모드 진입 후 같은 날 벽시각 롤백(12:00:00 -> 11:30:00): 실시간 이벤트가 SKIPPED로 누락되면 안 된다.
        self.set_clock("05-01 11:30:00")
        rb_stamp = "05-01 11:30:00.250"
        self.append_row("live.rows", "system", "04-30 23:59:59.999", "I", "CarPlayService", FAILED)
        self.append_row("live.rows", "main", rb_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("live.rows", "system", rb_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        self.wait_for("롤백 후 기본 실시간 유지", lambda: rb_stamp in contents(self.seg / "events.txt")
                      and "state.dipo=1" in contents(self.seg / "live.kv"))
        self.wait_for("롤백 후 상세 실시간 유지", lambda: rb_stamp in contents(self.seg / "sessions.txt")
                      and rb_stamp in contents(self.seg / "detail.txt"))
        self.assertNotIn("ev=end", contents(self.seg / "sessions.txt"))
        supervisor.terminate()
        self.assertEqual(supervisor.wait(timeout=12), 0)

    def test_collect_resume_handoff_lossless(self):
        self.install()
        (self.root / "stream.mode").touch()
        self.set_clock("05-01 12:00:00")
        (self.root / "mark.stamp").write_text("05-01 12:00:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        sup1 = self.launch("logd.sh")
        self.wait_for("s000001 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        s1_stamp = "05-01 12:00:01.150"
        self.append_row("ring.rows", "main", s1_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("ring.rows", "system", s1_stamp, "I", "CarPlayService", CREATED)
        self.append_row("live.rows", "main", s1_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("live.rows", "system", s1_stamp, "I", "CarPlayService", CREATED)
        self.wait_for("s000001 기록", lambda: s1_stamp in contents(self.seg / "events.txt")
                      and s1_stamp in contents(self.seg / "sessions.txt"))
        sup1.terminate()
        self.assertEqual(sup1.wait(timeout=12), 0)

        # control.sh collect 재개 시뮬레이션: stop.wall + last.stamp + last.detail.stamp가 있는 상태에서
        # 정지 중(12:00:02.100) 발생한 이벤트를 12:00:05 재기동 시 무손실로 이어받는다.
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        (self.run_dir / "stop.wall").write_text(f"{boot} 05-01 12:00:01\n", encoding="utf-8")
        gap_stamp = "05-01 12:00:02.100"
        self.append_row("ring.rows", "main", gap_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", gap_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        (self.root / "live.rows").write_text("", encoding="utf-8")
        self.set_clock("05-01 12:00:05")

        sup2 = self.launch("logd.sh")
        seg2 = self.log / "seg/s000002"
        self.wait_for("collect 재개 기본 무손실", lambda: gap_stamp in contents(seg2 / "events.txt"))
        self.wait_for("collect 재개 상세 무손실", lambda: gap_stamp in contents(seg2 / "sessions.txt"))
        self.assertNotIn(s1_stamp, contents(seg2 / "events.txt"))
        self.assertNotIn(s1_stamp, contents(seg2 / "sessions.txt"))
        sup2.terminate()
        self.assertEqual(sup2.wait(timeout=12), 0)

    def test_sigterm_200ms_sigkill_drain_and_restart_safety(self):
        self.install()
        (self.root / "slow-term").touch()
        supervisor = self.launch("logd.sh")
        roles = ("logd", "producer", "filter", "detailp", "detailf", "pcm", "connsnap", "sampler")
        pids = self.wait_for("전체 자식 등록", lambda: self.registered_pids(roles))
        self.wait_for("실시간 이벤트와 iAP2 플래그", lambda: "state.dipowireless=1" in contents(self.seg / "live.kv")
                      and "ev=created" in contents(self.seg / "sessions.txt")
                      and (self.config / "aaraw.on").exists()
                      and (self.run_dir / "iap2.saved").exists())

        # NEMESIS 정지 시뮬레이션: logd PID에만 TERM 후 200 ms 뒤 KILL.
        os.kill(supervisor.pid, signal.SIGTERM)
        time.sleep(0.2)
        os.kill(supervisor.pid, signal.SIGKILL)
        self.assertEqual(supervisor.wait(timeout=4), -signal.SIGKILL)

        # 분리된 /apps 서브셸이 드레인, 자식 정리, iAP2 복원, 상태 기록을 완결해야 한다.
        self.wait_for("SIGKILL 후 두 필터 EOF", lambda: contents(self.seg / "filter.done").strip() == "ok"
                      and contents(self.seg / "detail.done").strip() == "ok", timeout=10)
        self.wait_for("SIGKILL 후 모든 자식 종료", lambda: all(self.pid_dead(pids[r])
                                                          for r in roles if r != "logd"), timeout=10)
        self.wait_for("SIGKILL 후 상태·플래그·PID 정리", lambda: not (self.config / "aaraw.on").exists()
                      and not (self.run_dir / "iap2.saved").exists()
                      and not (self.run_dir / "logd.pid").exists()
                      and contents(self.run_dir / "state").strip() == "stopped"
                      and bool(contents(self.run_dir / "last.stamp").strip()), timeout=10)
        self.assert_scheduled(pids["filter"], "apps", 0)
        self.assert_scheduled(pids["detailf"], "apps", 0)
        setprops = contents(self.root / "setprops").splitlines()
        for prop in ("persist.iap2.debug.dbg", "persist.iap2.debug.data",
                     "persist.iap2.dbg.control", "persist.iap2.data.control"):
            self.assertIn(f"{prop}=f", setprops)

        # service restart 시뮬레이션: SIGKILL 직후 새 logd가 즉시 기동해도 이전 분리 드레인이
        # 새 logd.pid·state·자식 파이프라인을 건드리지 않아야 한다.
        sup_old = self.launch("logd.sh")
        seg_old = self.log / "seg/s000002"
        self.wait_for("재시작 전 구 감독기 준비",
                      lambda: contents(self.run_dir / "logd.pid").startswith(f"{sup_old.pid} ")
                      and "state.dipowireless=1" in contents(seg_old / "live.kv")
                      and "ev=created" in contents(seg_old / "sessions.txt"))
        os.kill(sup_old.pid, signal.SIGTERM)
        time.sleep(0.2)
        os.kill(sup_old.pid, signal.SIGKILL)
        self.assertEqual(sup_old.wait(timeout=4), -signal.SIGKILL)
        sup_new = self.launch("logd.sh")
        self.wait_for("새 감독기 기동 및 등록",
                      lambda: contents(self.run_dir / "logd.pid").startswith(f"{sup_new.pid} ")
                      and contents(self.run_dir / "state").strip() == "running", timeout=12)
        new_seg = self.log / "seg/s000003"
        self.wait_for("새 감독기 실시간 이벤트",
                      lambda: "state.dipowireless=1" in contents(new_seg / "live.kv"), timeout=12)
        # 구 드레인 서브셸의 최대 대기(2s)를 지난 뒤에도 새 감독기와 logd.pid가 살아 있어야 한다.
        time.sleep(2.5)
        self.assertIsNone(sup_new.poll())
        self.assertTrue(contents(self.run_dir / "logd.pid").startswith(f"{sup_new.pid} "))
        self.assertEqual(contents(self.run_dir / "state").strip(), "running")
        sup_new.terminate()
        self.assertEqual(sup_new.wait(timeout=12), 0)

    def test_watchdogs_logd_exit_and_setprop_guard(self):
        self.install()
        common = self.manager / "common.sh"
        env = dict(self.env, PATH=f"{self.commands}:/usr/bin:/bin")

        # 1. ll_setprop_checked 31 B 대칭 가드
        self.command("getprop", 'IFS= read -r _v 2>/dev/null < "$F10_ROOT/prop.$1" && echo "$_v"')
        self.command("setprop", 'echo "$1=$2" >> "$F10_ROOT/setprops"\nprintf "%s\\n" "$2" > "$F10_ROOT/prop.$1"')
        p31 = "p" * 31
        p32 = "p" * 32
        res_ok = subprocess.run([MKSH, "-c", '. "$1"; ll_setprop_checked "$2" ok', "t", common, p31],
                                env=env, capture_output=True, text=True, timeout=5)
        self.assertEqual(res_ok.returncode, 0, res_ok.stderr)
        res_bad = subprocess.run([MKSH, "-c", '. "$1"; ll_setprop_checked "$2" bad', "t", common, p32],
                                 env=env, capture_output=True, text=True, timeout=5)
        self.assertNotEqual(res_bad.returncode, 0)
        self.assertNotIn(f"{p32}=bad", contents(self.root / "setprops"))

        # 2. dump.pid / connsvc.pid 자체 워치독이 멈춘 외부 명령을 회수한다.
        self.run_dir.mkdir(parents=True, exist_ok=True)
        (self.config / "aaraw.on").write_text("on\n", encoding="utf-8")
        self.command("dumpsys", "exec sleep 30")
        self.command("service", "exec sleep 30")
        t0 = time.monotonic()
        r_dump = subprocess.run(
            [MKSH, "-c", '. "$1"; ll_dirs; ll_read_boot; ll_register_self logd; ll_dump audio | while IFS= read -r _; do :; done', "t", common],
            env=env, capture_output=True, text=True, timeout=12,
        )
        self.assertEqual(r_dump.returncode, 0)
        self.assertLess(time.monotonic() - t0, 9.0)
        t1 = time.monotonic()
        r_svc = subprocess.run(
            [MKSH, "-c", '. "$1"; ll_dirs; ll_read_boot; ll_register_self logd; conn_lister service list | while IFS= read -r _; do :; done',
             "t", common],
            env=env, capture_output=True, text=True, timeout=12,
        )
        self.assertEqual(r_svc.returncode, 0)
        self.assertLess(time.monotonic() - t1, 9.0)

        # 3. logd가 사라지면 sampler_loop / conn_loop가 stop.request 없이도 즉시 종료한다.
        self.seg.mkdir(parents=True, exist_ok=True)
        for loop_fn in ("sampler_loop", "conn_loop"):
            with self.subTest(loop=loop_fn):
                r_loop = subprocess.run(
                    [MKSH, "-c",
                     f'. "$1"; ll_dirs; ll_read_boot; ll_register_self filter; '
                     f'rm -f "$LL_RUN/logd.pid" "$LL_RUN/stop.request"; '
                     f'{loop_fn} "$2"; exit 99',
                     "t", common, self.seg],
                    env=env, capture_output=True, text=True, timeout=5,
                )
                self.assertEqual(r_loop.returncode, 0, r_loop.stderr)

        # 4. native-health.sh: 부모 측 PID 재사용 경쟁 제거, 코프로세스 내부 exec 직전 ll_sched_bg 호출 확인
        nh_src = self.oracle_bytes("native-health.sh").decode("utf-8")
        self.assertNotIn('ll_sched_bg "$reader"', nh_src)
        self.assertIn('( [ "$sched_loaded" = 0 ] || ll_sched_bg; exec /system/bin/logcat ', nh_src)

        # 5. common.sh stderr 가드: 파일 부재·읽기/쓰기 실패 경로에서도 stderr가 비어야 한다.
        r_err = subprocess.run(
            [MKSH, "-c",
             '. "$1"; LL_RUN="$2/nope"; LL_SEG="$2/noseg"; LL_FAULTS="$2/nofaults"; '
             'LL_MARKS="$2/nomarks/m"; LL_STOP_WALL="$2/nope/stop.wall"; '
             'll_ring_gap; ll_record_last; ll_next_mark; '
             'll_register_self testrole; ll_fault_append ctx 0 "a"; '
             'CONN_USB_NET=0 CONN_LEASE=0 CONN_IF= CONN_PROCS= CONN_MARK= CONN_BASIS= CONN_HEALTH= CONN_RESOURCE_AT=0 CONN_ALIVE=9999 LL_UP=0; '
             'conn_fault_context "$2/nope"; '
             '_unknown=0 _ticks=1 _xruns=0 _delay_unknown=0 _sum_us=0 _interval=0 _max_interval=0 _active=0 _late=0 _avail=0 _max_avail=0 _valid_ms=0 _dir="$2/nope"; '
             'pcm_stats; exit 0',
             "t", common, self.root],
            env=env, capture_output=True, text=True, timeout=5,
        )
        self.assertEqual(r_err.returncode, 0, r_err.stderr)
        self.assertEqual(r_err.stderr, "")

        # 6. KitKat mksh R43 /proc/<pid>/stat -ESRCH 무한 스핀 방어 검증
        common_src = self.oracle_bytes("common.sh").decode("utf-8")
        self.assertIn('IFS= read -r -t 0.05 _stat 2>/dev/null < "/proc/$1/stat"', common_src)
        positive = subprocess.run([MKSH, "-c", 'IFS= read -r -t 0.05 _stat || exit 3; print -r -- "$_stat"'],
                                  input="ok\n", env=env, capture_output=True, text=True, timeout=2)
        self.assertEqual((positive.returncode, positive.stdout, positive.stderr), (0, "ok\n", ""))
        doomed = subprocess.Popen(["/bin/sleep", "30"])
        esrch_fd = os.open(f"/proc/{doomed.pid}/stat", os.O_RDONLY)
        try:
            doomed.kill()
            doomed.wait(timeout=3)
            with self.assertRaises(ProcessLookupError):
                os.read(esrch_fd, 1)
            r_esrch = subprocess.run(
                [MKSH, "-c", "IFS= read -r -t 0.05 _stat 2>/dev/null; echo rc=$?"],
                stdin=esrch_fd, env=env, capture_output=True, text=True, timeout=2,
            )
            self.assertEqual(r_esrch.returncode, 0)
            # R43의 timed read는 사라진 항목을 I/O 실패(1) 또는 timeout(2)으로 끝낸다.
            self.assertIn(r_esrch.stdout.strip(), ("rc=1", "rc=2"))
            self.assertEqual(r_esrch.stderr, "")
        finally:
            os.close(esrch_fd)

    def test_detached_drain_windows_never_clobber_restarted_supervisor(self):
        # slow-term 마스킹 없이 3가지 결정적 경합 창(a: renice 지연, b: SIGKILL 후 필터 대기, c: ll_iap2_off setprop 중)을 검증한다.
        for window in ("renice_delay", "postkill_filter_wait", "iap2_off_mid_prop"):
            with self.subTest(window=window):
                self.setUp()
                self.install()
                if window == "renice_delay":
                    self.command("renice", """[ "$#" = 2 ] || exit 64
echo "$1 $2" >> "$F10_ROOT/nice"
if [ "$1" = 0 ] && [ -f "$F10_ROOT/hold-drain-renice" ]; then
    if mkdir "$F10_ROOT/drain-renice-held" 2>/dev/null; then
        echo "$$" > "$F10_ROOT/drain-renice.pid"
        while [ ! -f "$F10_ROOT/release-drain-renice" ]; do /bin/sleep 0.02; done
    fi
fi""")
                elif window == "postkill_filter_wait":
                    self.command("renice", """[ "$#" = 2 ] || exit 64
echo "$1 $2" >> "$F10_ROOT/nice"
if [ "$1" = 0 ] && [ -f "$F10_ROOT/hold-postkill-renice" ]; then
    IFS=' ' read -r _r_logd _r_flt < "$F10_ROOT/hold-postkill-renice"
    if [ "$2" = "$_r_flt" ] && ! kill -0 "$_r_logd" 2>/dev/null; then
        if mkdir "$F10_ROOT/postkill-renice-held" 2>/dev/null; then
            echo "$$" > "$F10_ROOT/postkill-renice.pid"
            while [ ! -f "$F10_ROOT/release-postkill-renice" ]; do /bin/sleep 0.02; done
        fi
    fi
fi""")
                else:
                    self.command("setprop", """echo "$1=$2" >> "$F10_ROOT/setprops"
if [ "$2" = f ] && [ -f "$F10_ROOT/hold-iap2-setprop" ]; then
    if mkdir "$F10_ROOT/iap2-setprop-held" 2>/dev/null; then
        echo "$$" > "$F10_ROOT/iap2-setprop.pid"
        while [ ! -f "$F10_ROOT/release-iap2-setprop" ]; do /bin/sleep 0.02; done
    fi
fi
exit 0""")

                sup_old = self.launch("logd.sh")
                roles = ("logd", "producer", "filter", "detailp", "detailf", "sampler", "connsnap")
                old_pids = self.wait_for(f"{window} 구 감독기 준비",
                                         lambda: "state.dipowireless=1" in contents(self.seg / "live.kv")
                                         and "ev=created" in contents(self.seg / "sessions.txt")
                                         and (self.config / "aaraw.on").exists()
                                         and (self.run_dir / "iap2.saved").exists()
                                         and self.registered_pids(roles))

                held_pid = None
                stopped_filter = None
                try:
                    if window == "renice_delay":
                        (self.root / "hold-drain-renice").touch()
                        os.kill(sup_old.pid, signal.SIGTERM)
                        held_pid = int(self.wait_for("분리 서브셸 renice 포착",
                                                     lambda: contents(self.root / "drain-renice.pid").strip()))
                        (self.root / "hold-drain-renice").unlink()
                        os.kill(sup_old.pid, signal.SIGKILL)
                        self.assertEqual(sup_old.wait(timeout=4), -signal.SIGKILL)
                    elif window == "postkill_filter_wait":
                        stopped_filter = old_pids["filter"]
                        os.kill(stopped_filter, signal.SIGSTOP)
                        os.kill(sup_old.pid, signal.SIGTERM)
                        # 초기 패스의 filter /apps 승격이 끝난 뒤 SIGKILL을 보내 SIGKILL 후 복구 블록 진입을 보장한다.
                        self.wait_for("초기 패스 filter 승격",
                                      lambda: f"0 {stopped_filter}" in contents(self.root / "nice").splitlines(),
                                      timeout=6)
                        (self.root / "hold-postkill-renice").write_text(
                            f"{sup_old.pid} {stopped_filter}\n",
                            encoding="utf-8",
                        )
                        os.kill(sup_old.pid, signal.SIGKILL)
                        self.assertEqual(sup_old.wait(timeout=4), -signal.SIGKILL)
                        held_pid = int(self.wait_for("SIGKILL 후 복구 블록 filter 승격 포착",
                                                     lambda: contents(self.root / "postkill-renice.pid").strip(),
                                                     timeout=10))
                        self.assertFalse((self.seg / "filter.done").exists())
                        (self.root / "hold-postkill-renice").unlink()
                        os.kill(stopped_filter, signal.SIGCONT)
                        self.wait_for("구 filter 종료", lambda: self.pid_dead(stopped_filter), timeout=6)
                        stopped_filter = None
                    else:
                        (self.root / "hold-iap2-setprop").touch()
                        os.kill(sup_old.pid, signal.SIGTERM)
                        held_pid = int(self.wait_for("ll_iap2_off setprop 포착",
                                                     lambda: contents(self.root / "iap2-setprop.pid").strip(),
                                                     timeout=6))
                        (self.root / "hold-iap2-setprop").unlink()
                        os.kill(sup_old.pid, signal.SIGKILL)
                        self.assertEqual(sup_old.wait(timeout=4), -signal.SIGKILL)

                    # 구 분리 드레인이 정지된 상태에서 새 감독기를 완전히 가동한다.
                    sup_new = self.launch("logd.sh")
                    seg_new = self.log / "seg/s000002"
                    new_pids = self.wait_for(f"{window} 새 감독기 완전 가동",
                                  lambda: contents(self.run_dir / "logd.pid").startswith(f"{sup_new.pid} ")
                                  and contents(self.run_dir / "state").strip() == "running"
                                  and (self.config / "aaraw.on").exists()
                                  and (self.run_dir / "iap2.saved").exists()
                                  and "state.dipowireless=1" in contents(seg_new / "live.kv")
                                  and "ev=created" in contents(seg_new / "sessions.txt")
                                  and self.registered_pids(("producer", "filter", "detailp", "detailf"), old_pids),
                                  timeout=12)
                    setprops_before = len(contents(self.root / "setprops").splitlines())

                    # 정지시켰던 구 분리 드레인을 재개한다.
                    release = {
                        "renice_delay": "release-drain-renice",
                        "postkill_filter_wait": "release-postkill-renice",
                        "iap2_off_mid_prop": "release-iap2-setprop",
                    }[window]
                    (self.root / release).touch()
                    self.wait_for(f"{window} 보류 명령 종료", lambda: self.pid_dead(held_pid), timeout=6)
                    time.sleep(1.2)

                    # 새 감독기의 플래그·속성·PID·상태·자식 파이프라인이 전혀 훼손되지 않아야 한다.
                    self.assertIsNone(sup_new.poll())
                    self.assertTrue(contents(self.run_dir / "logd.pid").startswith(f"{sup_new.pid} "))
                    self.assertEqual(contents(self.run_dir / "state").strip(), "running")
                    self.assertTrue((self.config / "aaraw.on").exists())
                    self.assertTrue((self.run_dir / "iap2.saved").exists())
                    after_props = contents(self.root / "setprops").splitlines()[setprops_before:]
                    self.assertFalse(any(p.startswith("persist.iap2.") and p.endswith("=f") for p in after_props),
                                     after_props)
                    for r, pid in new_pids.items():
                        self.assertFalse(self.pid_dead(pid), f"{window}: new {r} ({pid}) died")
                        self.assertTrue(contents(self.run_dir / f"{r}.pid").startswith(f"{pid} "))

                    sup_new.terminate()
                    self.assertEqual(sup_new.wait(timeout=12), 0)
                finally:
                    if stopped_filter is not None:
                        try:
                            os.kill(stopped_filter, signal.SIGCONT)
                        except ProcessLookupError:
                            pass
                    self.cleanup_processes()

        # Track A-5(a),(b): stop.request에 $LOGD_ID를 기록하고 기동 중 SIGTERM->SIGKILL 시 자가 삭제 금지 + state stopped 선기록.
        with self.subTest(window="startup_stop_request_ownership"):
            self.setUp()
            self.install()
            logd_src = self.oracle_bytes("logd.sh").decode("utf-8")
            self.assertIn('print -r -- "$LOGD_ID" 2>/dev/null > "$LL_RUN/stop.request"', logd_src)
            idx_rec = logd_src.index("ll_record_last")
            idx_state = logd_src.index("state stopped", idx_rec)
            idx_rmpid = logd_src.index('rm -f "$LL_RUN/logd.pid" 2>/dev/null', idx_rec)
            self.assertLess(idx_state, idx_rmpid)
            self.assertIn("logd_still_ours || exit 0", logd_src[idx_rec:idx_state])
            self.assertIn("logd_still_ours || exit 0", logd_src[idx_state:idx_rmpid])
            # 부팅 대기(sys.boot_completed=0) 중 SIGTERM + 200ms SIGKILL: stop.request가 유지되고 state=stopped로 정리된다.
            self.command("getprop", """case "$1" in
    sys.boot_completed) echo 0 ;;
    persist.danpung.lane.log|persist.danpung.log|persist.danpung.detail.log) echo 1 ;;
    ro.build.product) echo NEEV.KOR.0000.V039.001.260902 ;;
esac""")
            self.run_dir.mkdir(parents=True, exist_ok=True)
            (self.run_dir / "stop.request").write_text("stale-prev-id\n", encoding="utf-8")
            sup = self.launch("logd.sh")
            self.wait_for("기동 중 logd.pid 등록 및 구 stop.request 제거",
                          lambda: contents(self.run_dir / "logd.pid").startswith(f"{sup.pid} ")
                          and not (self.run_dir / "stop.request").exists())
            os.kill(sup.pid, signal.SIGTERM)
            self.wait_for("stop.request에 현재 LOGD_ID 기록",
                          lambda: contents(self.run_dir / "stop.request").strip().startswith(f"{sup.pid} "))
            time.sleep(0.05)
            os.kill(sup.pid, signal.SIGKILL)
            sup.wait(timeout=4)
            self.wait_for("기동 중 SIGKILL 후 state=stopped 정리",
                          lambda: contents(self.run_dir / "state").strip() == "stopped"
                          and not (self.run_dir / "logd.pid").exists(), timeout=8)
            self.assertTrue(contents(self.run_dir / "stop.request").strip().startswith(f"{sup.pid} "))
            self.cleanup_processes()

    def test_live_and_continuation_same_day_clock_rollback_edge_cases(self):
        def install_counted_date():
            self.command("date", """_clk='05-01 12:00:00'
[ ! -f "$F10_ROOT/clock" ] || IFS= read -r _clk < "$F10_ROOT/clock"
echo "$_clk" >> "$F10_ROOT/date.calls"
case "$1" in
    '+%m-%d %H:%M:%S') echo "$_clk" ;;
    '+%m-%d') echo "${_clk%% *}" ;;
    *) exec /bin/date "$@" ;;
esac""")

        def date_calls():
            return len(contents(self.root / "date.calls").splitlines())

        def start_filter(name, seg, *extra_args):
            seg.mkdir(parents=True, exist_ok=True)
            (self.log / "faults").mkdir(parents=True, exist_ok=True)
            env = dict(self.env, PATH=str(self.commands))
            proc = subprocess.Popen(
                [MKSH, self.manager / f"{name}.sh", str(seg), *extra_args],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, env=env, start_new_session=True,
            )
            self.processes.append(proc)
            return proc

        def finish_filter(proc):
            if proc.stdin and not proc.stdin.closed:
                proc.stdin.close()
            out = proc.stdout.read()
            err = proc.stderr.read()
            proc.stdout.close()
            proc.stderr.close()
            proc.wait(timeout=6)
            return out, err

        def close_filter(proc):
            for pipe in (proc.stdin, proc.stdout, proc.stderr):
                if pipe and not pipe.closed:
                    pipe.close()

        # (a) 단일 링 백로그 + live 진입 후 25행 이상 잔류 버스트 직후 같은 _up 초 내 롤백(센티초 캐시).
        for name, cutoff, expected_file, line_ok, line_rb in (
            ("logfilter", "05-01 12:00:00.510|0", "events.txt",
             f"05-01 12:00:01.150 101 102 E DiPOManager: {WIRELESS}\n",
             f"05-01 11:59:59.800 101 102 E DiPOManager: {ACTIVE}\n"),
            ("detailfilter", "05-01 12:00:00.510", "sessions.txt",
             f"05-01 12:00:01.150 101 102 I CarPlayService: {CREATED}\n",
             "05-01 11:59:59.800 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
        ):
            with self.subTest(case="a_backlog_burst_and_same_sec", filter=name):
                self.setUp()
                self.install()
                install_counted_date()
                # 날짜 조회가 한 번 끝나도 이전 버스트가 파이프에 남을 수 있다.
                # 이 시험의 임시 사본에서만 입력 확인용 표식을 처리한다. 표식은
                # 필터에 전달하지 않고 실제 50행의 시각과 순서도 유지한다.
                script = self.manager / f"{name}.sh"
                original = script.read_bytes()
                loop = b'while IFS= read -r LINE || [ -n "$LINE" ]; do'
                self.assertEqual(original.count(loop), 1)
                ack = self.root / "burst-read"
                script.write_bytes(original.replace(
                    loop, loop + b'\n    if [ "$LINE" = F10_BURST_END ]; then : > "$F10_ROOT/burst-read"; continue; fi',
                ))
                self.set_clock("05-01 12:00:00")
                token = "boota:s000001:900"
                seg = self.seg
                proc = start_filter(name, seg, cutoff, token, "1")
                try:
                    proc.stdin.write(f"05-01 12:00:00.200 101 102 I DanpungLogEpoch: {token}\n")
                    for sec in range(40, 60):
                        proc.stdin.write(f"05-01 11:59:{sec:02d}.100 101 102 E DiPOManager: {ACTIVE}\n")
                        proc.stdin.write(f"05-01 11:59:{sec:02d}.100 101 102 I CarPlayService: {FAILED}\n")
                    proc.stdin.write(line_ok)
                    proc.stdin.flush()
                    self.wait_for(f"a:{name} live 진입", lambda: "12:00:01.150" in contents(seg / expected_file))
                    time.sleep(0.025)
                    calls_before_stale = date_calls()
                    # live 진입 후 25개 잔류 백로그 버스트(기존 16회/초 상한을 초과)가 와도 모두 버려야 한다.
                    for ms in range(200, 225):
                        proc.stdin.write(f"05-01 11:59:59.{ms:03d} 101 102 E DiPOManager: {ACTIVE}\n")
                        proc.stdin.write(f"05-01 11:59:59.{ms:03d} 101 102 I CarPlayService: {FAILED}\n")
                    proc.stdin.write("F10_BURST_END\n")
                    proc.stdin.flush()
                    self.wait_for(f"a:{name} 과거 버스트 날짜 확인", lambda: date_calls() > calls_before_stale)
                    self.wait_for(f"a:{name} 과거 버스트 평가 완료", ack.is_file)
                    # 다음 10 ms 센티초(여전히 같은 정수 초 이내)로 롤백: 새 date 조회로 즉시 보존된다.
                    time.sleep(0.025)
                    self.set_clock("05-01 11:59:59")
                    proc.stdin.write(line_rb)
                    out, err = finish_filter(proc)
                    self.assertEqual(proc.returncode, 0, err)
                    self.assertEqual(err, "")
                    saved = contents(seg / expected_file)
                    self.assertIn("05-01 11:59:59.800", saved)
                    for ms in range(200, 225):
                        self.assertNotIn(f"05-01 11:59:59.{ms:03d}", saved)
                    self.assertNotIn("05-01 11:59:40.100", saved)
                finally:
                    close_filter(proc)
                    self.cleanup_processes()

        # (b) 비영 밀리초 EPOCH_FLOOR(12:00:00.800) + <3s 내 [12:00:00.000, 12:00:00.800) 롤백(무음 초 포함).
        for variant in ("enter_at_next_sec", "advance_after_enter", "quiet_second_rollback"):
            for name, cutoff, expected_file, first_line, second_line, rb_line in (
                ("logfilter", "05-01 12:00:00.800|0", "events.txt",
                 f"05-01 12:00:00.900 101 102 E DiPOManager: {WIRELESS}\n",
                 "05-01 12:00:01.100 101 102 E DiPOManager: isDiPOWireless :false\n",
                 f"05-01 12:00:00.200 101 102 E DiPOManager: {ACTIVE}\n"),
                ("detailfilter", "05-01 12:00:00.800", "sessions.txt",
                 f"05-01 12:00:00.900 101 102 I CarPlayService: {CREATED}\n",
                 f"05-01 12:00:01.100 101 102 I CarPlayService: {CREATED}\n",
                 "05-01 12:00:00.200 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
            ):
                with self.subTest(case=f"b_{variant}", filter=name):
                    self.setUp()
                    self.install()
                    install_counted_date()
                    token = "bootb:s000001:901"
                    seg = self.seg
                    if variant == "enter_at_next_sec":
                        self.set_clock("05-01 12:00:01")
                    else:
                        self.set_clock("05-01 12:00:00")
                    proc = start_filter(name, seg, cutoff, token, "1")
                    try:
                        if variant == "enter_at_next_sec":
                            proc.stdin.write(f"05-01 12:00:00.200 101 102 I DanpungLogEpoch: {token}\n")
                            proc.stdin.write(second_line)
                            proc.stdin.flush()
                            self.wait_for(f"b1:{name} live 진입", lambda: "12:00:01.100" in contents(seg / expected_file))
                            time.sleep(0.025)
                        elif variant == "advance_after_enter":
                            proc.stdin.write(f"05-01 12:00:00.200 101 102 I DanpungLogEpoch: {token}\n")
                            proc.stdin.write(first_line)
                            proc.stdin.flush()
                            self.wait_for(f"b2:{name} 첫 live", lambda: "12:00:00.900" in contents(seg / expected_file))
                            time.sleep(0.025)
                            calls_before = date_calls()
                            self.set_clock("05-01 12:00:01")
                            proc.stdin.write(second_line)
                            proc.stdin.flush()
                            self.wait_for(f"b2:{name} 벽시각 상승 반영",
                                          lambda: "12:00:01.100" in contents(seg / expected_file)
                                          and date_calls() > calls_before)
                            time.sleep(0.025)
                        else:
                            # Track A-4(b): 12:00:00.900 진입 후 무음 1.2s(<3s) 뒤 12:00:00.200으로 롤백.
                            proc.stdin.write(f"05-01 12:00:00.200 101 102 I DanpungLogEpoch: {token}\n")
                            proc.stdin.write(first_line)
                            proc.stdin.flush()
                            self.wait_for(f"b3:{name} 첫 live", lambda: "12:00:00.900" in contents(seg / expected_file))
                            time.sleep(1.25)
                        # <3s 이내 12:00:00으로 롤백 후 [12:00:00.000, 12:00:00.800) 실시간 행 전송.
                        self.set_clock("05-01 12:00:00")
                        proc.stdin.write(rb_line)
                        out, err = finish_filter(proc)
                        self.assertEqual(proc.returncode, 0, err)
                        self.assertEqual(err, "")
                        self.assertIn("05-01 12:00:00.200", contents(seg / expected_file))
                    finally:
                        close_filter(proc)
                        self.cleanup_processes()

        # (c) SKIP_ARG 연속 모드(EPOCH_TOKEN 없음): 25행 초기 링 리플레이 버스트 직후에도 SKIP_ACTIVE=1 롤백 포착.
        for rb_clock, rb_stamp in (("05-01 12:00:01", "05-01 12:00:01.050"),
                                   ("05-01 11:30:00", "05-01 11:30:00.250")):
            for name, skip_arg, expected_file, old1, old2, rb_line in (
                ("logfilter", "05-01 12:00:01.150|1", "events.txt",
                 f"05-01 12:00:00.500 101 102 E DiPOManager: {ACTIVE}\n",
                 f"05-01 12:00:01.150 101 102 E DiPOManager: {WIRELESS}\n",
                 f"{rb_stamp} 101 102 E DiPOManager: {ACTIVE}\n"),
                ("detailfilter", "05-01 12:00:01.150", "sessions.txt",
                 f"05-01 12:00:00.500 101 102 I CarPlayService: {FAILED}\n",
                 f"05-01 12:00:01.150 101 102 I CarPlayService: {CREATED}\n",
                 f"{rb_stamp} 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
            ):
                with self.subTest(case=f"c_skip_rollback_{rb_clock}", filter=name):
                    self.setUp()
                    self.install()
                    install_counted_date()
                    # A date invocation can occur while backlog rows still sit in the pipe.
                    # Only the temporary filter acknowledges this sentinel, before its first
                    # counter or clock read. Reaching it requires processing the prior row.
                    filter_script = self.manager / f"{name}.sh"
                    loop = b'while IFS= read -r LINE || [ -n "$LINE" ]; do\n'
                    script = filter_script.read_bytes()
                    self.assertEqual(script.count(loop), 1)
                    sentinel = "F10_BACKLOG_DRAINED"
                    ack = self.root / "backlog.ack"
                    checkpoint = f'    if [ "$LINE" = "{sentinel}" ]; then : > "$F10_ROOT/{ack.name}"; continue; fi\n'
                    filter_script.write_bytes(script.replace(loop, loop + checkpoint.encode("ascii")))
                    self.set_clock("05-01 12:00:05")
                    seg = self.seg
                    proc = start_filter(name, seg, skip_arg)
                    try:
                        # 초기 링 리플레이 25행 버스트(16회/초 상한 초과) + exact match 행을 모두 스킵한다.
                        for ms in range(475, 500):
                            proc.stdin.write(f"05-01 12:00:00.{ms:03d} 101 102 E DiPOManager: {ACTIVE}\n")
                            proc.stdin.write(f"05-01 12:00:00.{ms:03d} 101 102 I CarPlayService: {FAILED}\n")
                        proc.stdin.write(old1)
                        proc.stdin.write(old2)
                        proc.stdin.write(sentinel + "\n")
                        proc.stdin.flush()
                        self.wait_for(f"c:{name} 초기 리플레이 평가 완료", lambda: ack.is_file() and date_calls() >= 2)
                        time.sleep(0.025)
                        self.assertEqual(contents(seg / expected_file), "")
                        # 아직 SKIP_ACTIVE=1인 상태에서 벽시각 롤백 후 실시간 이벤트 전송.
                        self.set_clock(rb_clock)
                        proc.stdin.write(rb_line)
                        out, err = finish_filter(proc)
                        self.assertEqual(proc.returncode, 0, err)
                        self.assertEqual(err, "")
                        saved = contents(seg / expected_file)
                        self.assertIn(rb_stamp, saved)
                        self.assertNotIn("05-01 12:00:00.500", saved)
                        self.assertNotIn("05-01 12:00:01.150", saved)
                    finally:
                        close_filter(proc)
                        self.cleanup_processes()

    def test_detail_first_midnight_rollover_rotates_whole_segment(self):
        # Track A-1: detailfilter.sh가 logfilter.sh보다 먼저 자정을 관찰해도 구 세그먼트에 재부착하지 않고
        # 전체 세그먼트를 즉시 회전하며 RESTARTS=0·s000002 양 스트림 00:00:00.100 무손실을 유지한다.
        self.install()
        (self.root / "stream.mode").touch()
        self.set_clock("12-06 23:59:59")
        (self.root / "mark.stamp").write_text("12-06 23:59:59.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"12-06 23:59:59.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        self.append_row("ring.rows", "system", "12-06 23:59:59.100", "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", "12-06 23:59:59.100", "I", "CarPlayService", FAILED)
        supervisor = self.launch("logd.sh")
        self.wait_for("s000001 파이프라인", lambda: all(contents(self.run_dir / f"{r}.pid")
                                                    for r in ("producer", "filter", "detailp", "detailf")))
        self.wait_for("s000001 백로그 완료", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())

        pre = "12-06 23:59:59.990"
        for fn in ("ring.rows", "live.rows"):
            self.append_row(fn, "main", pre, "E", "DiPOManager", WIRELESS)
            self.append_row(fn, "system", pre, "I", "CarPlayService", CREATED)
        self.wait_for("자정 직전 기록", lambda: pre in contents(self.seg / "events.txt")
                      and pre in contents(self.seg / "sessions.txt"))

        post = "12-07 00:00:00.100"
        self.set_clock("12-07 00:00:01")
        self.append_row("ring.rows", "main", post, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", post, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        t0 = time.monotonic()
        # LL_DETAIL_TAGS 전용 태그(Iap2Service)를 live.rows에 먼저 보내 detailfilter.sh가 반드시 선행하도록 만든다.
        self.append_row("live.rows", "main", post, "I", "Iap2Service", "detail-only-rollover-trigger")

        seg2 = self.log / "seg/s000002"
        self.wait_for("detail 선행 자정 회전 기본 무손실",
                      lambda: post in contents(seg2 / "events.txt")
                      and "state.dipo=1" in contents(seg2 / "live.kv"), timeout=6)
        self.wait_for("detail 선행 자정 회전 상세 무손실",
                      lambda: post in contents(seg2 / "sessions.txt")
                      and post in contents(seg2 / "detail.txt"), timeout=6)
        self.assertLess(time.monotonic() - t0, 3.0)
        self.assertIn("restarts=0", contents(self.seg / "detail.stats"))
        self.assertNotIn(post, contents(self.seg / "detail.txt"))
        self.assertNotIn(post, contents(self.seg / "sessions.txt"))
        self.assertNotIn("pipeline_restart", contents(self.log / "marks.txt"))
        self.assertIn("skip_before=12-07 00:00:00.000|0", contents(seg2 / "seg.meta"))
        supervisor.terminate()
        self.assertEqual(supervisor.wait(timeout=12), 0)

    def test_continuation_rollover_silent_day_jan3_and_trailing_backlog(self):
        # Track A-2(a),(b),(c): 연말 회전(s000002, EPOCH_TOKEN="") 후 01-01/01-02 무음일을 거쳐 01-03에
        # 첫 이벤트가 와도 영구 차단 없이 s000003으로 회전해 양 스트림에 무손실 포착되어야 한다.
        self.install()
        (self.root / "stream.mode").touch()
        self.set_clock("12-31 23:59:59")
        (self.root / "mark.stamp").write_text("12-31 23:59:59.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"12-31 23:59:59.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        supervisor = self.launch("logd.sh")
        self.wait_for("s000001 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        pre = "12-31 23:59:59.990"
        for fn in ("ring.rows", "live.rows"):
            self.append_row(fn, "main", pre, "E", "DiPOManager", WIRELESS)
            self.append_row(fn, "system", pre, "I", "CarPlayService", CREATED)
        self.wait_for("12-31 기록", lambda: pre in contents(self.seg / "events.txt")
                      and pre in contents(self.seg / "sessions.txt"))

        # 1차 연말 회전: 01-01에 basic 전용 행만 트리거해 detail이 01-01에 0행(무음)이 되도록 한다.
        self.set_clock("01-01 00:00:01")
        self.append_row("live.rows", "main", "01-01 00:00:00.100", "E", "DiPOManager", ACTIVE)
        seg2 = self.log / "seg/s000002"
        self.wait_for("s000002 진입", lambda: "skip_before=01-01 00:00:00.000|0" in contents(seg2 / "seg.meta")
                      and all(contents(self.run_dir / f"{r}.pid") for r in ("producer", "filter", "detailp", "detailf")),
                      timeout=6)
        self.assertEqual(contents(seg2 / "sessions.txt"), "")

        # 01-01·01-02 무음 경과 후 01-03 첫 이벤트 도착 -> s000003으로 즉시 회전하고 양 스트림 포착.
        jan3 = "01-03 08:00:00.100"
        self.set_clock("01-03 08:00:01")
        self.append_row("ring.rows", "main", jan3, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", jan3, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        t0 = time.monotonic()
        self.append_row("live.rows", "main", jan3, "E", "DiPOManager", ACTIVE)
        self.append_row("live.rows", "system", jan3, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        seg3 = self.log / "seg/s000003"
        self.wait_for("01-03 무음일 후 재회전 기본", lambda: jan3 in contents(seg3 / "events.txt"), timeout=6)
        self.wait_for("01-03 무음일 후 재회전 상세", lambda: jan3 in contents(seg3 / "sessions.txt")
                      and jan3 in contents(seg3 / "detail.txt"), timeout=6)
        self.assertLess(time.monotonic() - t0, 3.0)
        self.assertIn("skip_before=01-03 00:00:00.000|0", contents(seg3 / "seg.meta"))
        self.assertNotIn("pipeline_restart", contents(self.log / "marks.txt"))
        supervisor.terminate()
        self.assertEqual(supervisor.wait(timeout=12), 0)
        self.cleanup_processes()

        # Track A-2(a),(c),(d): collect 연속 모드에서 같은 날 잔류 백로그 중복 차단 + 자정/01-03 exit 76.
        for label, skip_lf, skip_df, clock_str, gap_stamp, dup_stamp, next_stamp, next_day in (
            ("midnight_cont", "12-06 23:59:58.000|1", "12-06 23:59:58.000", "12-07 00:00:05",
             "12-06 23:59:59.500", "12-06 23:59:50.000", "12-07 00:00:01.000", "12-07"),
            ("jan3_cont", "12-31 23:59:50.000|1", "12-31 23:59:50.000", "01-03 08:00:05",
             "12-31 23:59:55.000", "12-31 23:59:40.000", "01-03 08:00:01.000", "01-03"),
        ):
            for name, skip_arg, out_file, req_file, gap_line, dup_line, next_line in (
                ("logfilter", skip_lf, "events.txt", "reattach.request",
                 f"{gap_stamp} 101 102 E DiPOManager: {WIRELESS}\n",
                 f"{dup_stamp} 101 102 E DiPOManager: {ACTIVE}\n",
                 f"{next_stamp} 101 102 E DiPOManager: {ACTIVE}\n"),
                ("detailfilter", skip_df, "sessions.txt", "reattach.detail",
                 f"{gap_stamp} 101 102 I CarPlayService: {CREATED}\n",
                 f"{dup_stamp} 101 102 I CarPlayService: {FAILED}\n",
                 f"{next_stamp} 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
            ):
                with self.subTest(case=label, filter=name):
                    self.setUp()
                    self.install()
                    self.set_clock(clock_str)
                    self.seg.mkdir(parents=True, exist_ok=True)
                    self.run_dir.mkdir(parents=True, exist_ok=True)
                    (self.log / "faults").mkdir(parents=True, exist_ok=True)
                    env = dict(self.env, PATH=str(self.commands))
                    res = subprocess.run(
                        [MKSH, self.manager / f"{name}.sh", str(self.seg), skip_arg],
                        input=gap_line + dup_line + next_line,
                        text=True, capture_output=True, env=env, timeout=5,
                    )
                    self.assertEqual(res.returncode, 76, res.stderr)
                    self.assertEqual(res.stderr, "")
                    saved = contents(self.seg / out_file)
                    self.assertIn(gap_stamp, saved)
                    self.assertNotIn(dup_stamp, saved)
                    self.assertNotIn(next_stamp, saved)
                    self.assertTrue(contents(self.run_dir / req_file).strip().endswith(f" {next_day}"))

    def test_reattach_sigusr1_wakeup_and_nonblocking_pipeline_wait(self):
        # Track A-3(a): SLEEP_PID가 비어 있는 창에 SIGUSR1이 도착해도 REATTACH_WAKE로 pause 5가 0s 반환된다.
        self.install()
        env = dict(self.env, PATH=str(self.commands))
        t0 = time.monotonic()
        r_wake = subprocess.run(
            [MKSH, "-c",
             'STOP=0 REATTACH_WAKE=0 PAUSE_PID= SLEEP_PID=;'
             'on_reattach() { REATTACH_WAKE=1; [ -z "$SLEEP_PID" ] || kill -TERM "$SLEEP_PID" 2>/dev/null; };'
             'pause() { [ "$STOP" -eq 0 ] && [ "$REATTACH_WAKE" -eq 0 ] || return 0;'
             '  sleep "$1" & PAUSE_PID=$! SLEEP_PID=$!;'
             '  if [ "$STOP" -ne 0 ] || [ "$REATTACH_WAKE" -ne 0 ]; then'
             '    kill -TERM "$PAUSE_PID" 2>/dev/null; wait "$PAUSE_PID" 2>/dev/null;'
             '  else wait "$PAUSE_PID"; fi; PAUSE_PID= SLEEP_PID=; };'
             'trap on_reattach USR1; kill -USR1 $$; pause 5; echo "wake=$REATTACH_WAKE"'],
            env=env, capture_output=True, text=True, timeout=3,
        )
        self.assertEqual(r_wake.returncode, 0, r_wake.stderr)
        self.assertEqual(r_wake.stdout.strip(), "wake=1")
        self.assertLess(time.monotonic() - t0, 1.0)

        # Track A-3(b): reattach.request 기록이 실패해 filter가 exit 76만 남기고 idle logcat이 살아 있어도
        # check_reattach()가 producer를 먼저 종료해 wait "$PIPE_PID"가 막히지 않고 즉시 회전한다.
        self.setUp()
        self.install()
        common_p = self.manager / "common.sh"
        common_p.write_text(
            common_p.read_text(encoding="utf-8").replace(
                "ll_request_reattach() {", "ll_request_reattach() { return 1;", 1
            ),
            encoding="utf-8",
        )
        (self.root / "stream.mode").touch()
        self.set_clock("12-06 23:59:59")
        (self.root / "mark.stamp").write_text("12-06 23:59:59.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"12-06 23:59:59.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        supervisor = self.launch("logd.sh")
        self.wait_for("s000001 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        pre = "12-06 23:59:59.990"
        for fn in ("ring.rows", "live.rows"):
            self.append_row(fn, "main", pre, "E", "DiPOManager", WIRELESS)
            self.append_row(fn, "system", pre, "I", "CarPlayService", CREATED)
        self.wait_for("자정 직전 기록", lambda: pre in contents(self.seg / "events.txt")
                      and pre in contents(self.seg / "sessions.txt"))

        post = "12-07 00:00:00.100"
        self.set_clock("12-07 00:00:01")
        self.append_row("ring.rows", "main", post, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", post, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        self.append_row("live.rows", "main", post, "E", "DiPOManager", ACTIVE)
        self.append_row("live.rows", "system", post, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        # producer/detailp는 이후 유휴 상태로 유지되므로, 먼저 종료하지 않으면 wait "$PIPE_PID"가 영구 차단된다.
        seg2 = self.log / "seg/s000002"
        self.wait_for("reattach 파일 없이 exit 76 폴백 회전",
                      lambda: post in contents(seg2 / "events.txt")
                      and post in contents(seg2 / "sessions.txt"), timeout=10)
        self.assertIn("skip_before=12-07 00:00:00.000|0", contents(seg2 / "seg.meta"))
        self.assertNotIn("pipeline_restart", contents(self.log / "marks.txt"))
        supervisor.terminate()
        self.assertEqual(supervisor.wait(timeout=12), 0)

    def test_p1a_p1b_quiet_rollback_and_delayed_backlog_rejection(self):
        def install_counted_date():
            self.command("date", """_clk='05-01 12:00:00'
[ ! -f "$F10_ROOT/clock" ] || IFS= read -r _clk < "$F10_ROOT/clock"
echo "$_clk" >> "$F10_ROOT/date.calls"
case "$1" in
    '+%m-%d %H:%M:%S') echo "$_clk" ;;
    '+%m-%d') echo "${_clk%% *}" ;;
    *) exec /bin/date "$@" ;;
esac""")

        def date_calls():
            return len(contents(self.root / "date.calls").splitlines())

        def start_filter(name, seg, *extra_args):
            seg.mkdir(parents=True, exist_ok=True)
            (self.log / "faults").mkdir(parents=True, exist_ok=True)
            env = dict(self.env, PATH=str(self.commands))
            proc = subprocess.Popen(
                [MKSH, self.manager / f"{name}.sh", str(seg), *extra_args],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, env=env, start_new_session=True,
            )
            self.processes.append(proc)
            return proc

        def finish_filter(proc):
            if proc.stdin and not proc.stdin.closed:
                proc.stdin.close()
            out = proc.stdout.read()
            err = proc.stderr.read()
            proc.stdout.close()
            proc.stderr.close()
            proc.wait(timeout=6)
            return out, err

        def close_filter(proc):
            for pipe in (proc.stdin, proc.stdout, proc.stderr):
                if pipe and not pipe.closed:
                    pipe.close()

        # P1-A(a): DanpungLogEpoch 소비 직후 중간 이벤트(> EPOCH_FLOOR) 0건 무음 구간 뒤 같은 날 롤백.
        for name, cutoff, expected_file, rb_line in (
            ("logfilter", "05-01 12:00:00.800|0", "events.txt",
             f"05-01 12:00:00.200 101 102 E DiPOManager: {ACTIVE}\n"),
            ("detailfilter", "05-01 12:00:00.800", "sessions.txt",
             "05-01 12:00:00.200 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
        ):
            with self.subTest(case="p1a_epoch_quiet_rollback", filter=name):
                self.setUp()
                self.install()
                install_counted_date()
                self.set_clock("05-01 12:00:00")
                token = "bootp1a:s000001:910"
                proc = start_filter(name, self.seg, cutoff, token, "1")
                try:
                    proc.stdin.write(f"05-01 12:00:00.800 101 102 I DanpungLogEpoch: {token}\n")
                    proc.stdin.flush()
                    # 기동 1회 + DanpungLogEpoch 소비 시 기준 시각 기록 1회 = 2회.
                    self.wait_for(f"p1a:{name} 에폭 표식 소비", lambda: date_calls() >= 2)
                    # 중간 실시간 행 없이 0.45s 무음 뒤 .800 -> .200 같은 초 롤백(45+80 >= 110).
                    time.sleep(0.45)
                    proc.stdin.write(rb_line)
                    out, err = finish_filter(proc)
                    self.assertEqual(proc.returncode, 0, err)
                    self.assertEqual(err, "")
                    self.assertIn("05-01 12:00:00.200", contents(self.seg / expected_file))
                finally:
                    close_filter(proc)
                    self.cleanup_processes()

        # P1-A(b): 동일 초 SKIP_ACTIVE=1 연속 기동 직후 즉시 백로그는 버리고, 무음 구간 뒤 같은 날 롤백은 보존한다.
        for name, skip_arg, expected_file, stale_line, rb_line in (
            ("logfilter", "05-01 12:00:05.800|1", "events.txt",
             f"05-01 12:00:05.100 101 102 E DiPOManager: {WIRELESS}\n",
             f"05-01 12:00:05.200 101 102 E DiPOManager: {ACTIVE}\n"),
            ("detailfilter", "05-01 12:00:05.800", "sessions.txt",
             f"05-01 12:00:05.100 101 102 I CarPlayService: {FAILED}\n",
             "05-01 12:00:05.200 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
        ):
            with self.subTest(case="p1a_skip_quiet_rollback", filter=name):
                self.setUp()
                self.install()
                install_counted_date()
                self.set_clock("05-01 12:00:05")
                proc = start_filter(name, self.seg, skip_arg)
                try:
                    # 기동 직후 링 리플레이 과거 행(12:00:05.100)은 반드시 버려야 한다.
                    proc.stdin.write(stale_line)
                    proc.stdin.flush()
                    self.wait_for(f"p1a-skip:{name} 초기 리플레이 평가", lambda: date_calls() >= 2)
                    self.assertEqual(contents(self.seg / expected_file), "")
                    # 중간 이벤트(> SKIP_STAMP) 0건 무음 0.45s 후 .800 -> .200 같은 초 롤백.
                    time.sleep(0.45)
                    proc.stdin.write(rb_line)
                    out, err = finish_filter(proc)
                    self.assertEqual(proc.returncode, 0, err)
                    self.assertEqual(err, "")
                    saved = contents(self.seg / expected_file)
                    self.assertIn("05-01 12:00:05.200", saved)
                    self.assertNotIn("05-01 12:00:05.100", saved)
                finally:
                    close_filter(proc)
                    self.cleanup_processes()

        # P1-B(1): >= 4s CPU 스로틀링 지연 동안 벽시각이 정상 전진할 때 과거 /dev/log/system 백로그를 허용하면 안 된다.
        with self.subTest(case="p1b_4s_forward_clock_drops_stale_backlog"):
            self.setUp()
            self.install()
            install_counted_date()
            self.set_clock("05-01 12:00:00")
            token = "bootp1b:s000001:911"
            specs = [
                ("epoch_lf", "logfilter", self.log / "seg/s000001", ("05-01 12:00:00.800|0", token, "1"),
                 "events.txt", f"05-01 12:00:01.100 101 102 E DiPOManager: {WIRELESS}\n",
                 f"05-01 12:00:00.200 101 102 E DiPOManager: {ACTIVE}\n"),
                ("epoch_df", "detailfilter", self.log / "seg/s000002", ("05-01 12:00:00.800", token, "1"),
                 "sessions.txt", f"05-01 12:00:01.100 101 102 I CarPlayService: {CREATED}\n",
                 f"05-01 12:00:00.200 101 102 I CarPlayService: {FAILED}\n"),
                ("skip_lf", "logfilter", self.log / "seg/s000003", ("05-01 12:00:00.800|1",),
                 "events.txt", f"05-01 12:00:01.100 101 102 E DiPOManager: {WIRELESS}\n",
                 f"05-01 12:00:00.200 101 102 E DiPOManager: {ACTIVE}\n"),
                ("skip_df", "detailfilter", self.log / "seg/s000004", ("05-01 12:00:00.800",),
                 "sessions.txt", f"05-01 12:00:01.100 101 102 I CarPlayService: {CREATED}\n",
                 f"05-01 12:00:00.200 101 102 I CarPlayService: {FAILED}\n"),
            ]
            procs = []
            try:
                for label, name, seg, args, out_file, live_line, stale_line in specs:
                    p = start_filter(name, seg, *args)
                    procs.append((label, seg, out_file, stale_line, p))
                    if len(args) == 3:
                        p.stdin.write(f"05-01 12:00:00.800 101 102 I DanpungLogEpoch: {token}\n")
                    p.stdin.write(live_line)
                    p.stdin.flush()
                for label, seg, out_file, _, _ in procs:
                    self.wait_for(f"p1b1:{label} live 진입", lambda s=seg, f=out_file: "12:00:01.100" in contents(s / f))
                # 4.1s 경과에 맞춰 벽시각도 12:00:00 -> 12:00:05로 정상 전진시킨다.
                time.sleep(4.1)
                self.set_clock("05-01 12:00:05")
                for label, seg, out_file, stale_line, p in procs:
                    p.stdin.write(stale_line)
                    out, err = finish_filter(p)
                    self.assertEqual(p.returncode, 0, f"{label}: {err}")
                    self.assertEqual(err, "")
                    saved = contents(seg / out_file)
                    self.assertIn("05-01 12:00:01.100", saved, label)
                    self.assertNotIn("05-01 12:00:00.200", saved, label)
            finally:
                for _, _, _, _, p in procs:
                    close_filter(p)
                self.cleanup_processes()

        # P1-B(2): >= 4s 지연 후 자정을 넘긴 12-07 00:00:03에서 도착한 12-06 백로그는 버리고,
        # 이후 실제 RTC가 12-06으로 역행하면 *_SAW_OTHER_DAY로 즉시 보존한다.
        with self.subTest(case="p1b_4s_cross_midnight_backlog_and_rtc_rollback"):
            self.setUp()
            self.install()
            install_counted_date()
            self.set_clock("12-06 23:59:58")
            token = "bootp1b2:s000001:912"
            specs = [
                ("epoch_lf", "logfilter", self.log / "seg/s000001", ("12-06 23:59:58.500|0", token, "1"),
                 "events.txt", f"12-06 23:59:59.100 101 102 E DiPOManager: {WIRELESS}\n",
                 f"12-06 23:59:50.000 101 102 E DiPOManager: {ACTIVE}\n",
                 f"12-06 23:59:55.200 101 102 E DiPOManager: {ACTIVE}\n"),
                ("epoch_df", "detailfilter", self.log / "seg/s000002", ("12-06 23:59:58.500", token, "1"),
                 "sessions.txt", f"12-06 23:59:59.100 101 102 I CarPlayService: {CREATED}\n",
                 f"12-06 23:59:50.000 101 102 I CarPlayService: {FAILED}\n",
                 "12-06 23:59:55.200 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
                ("skip_lf", "logfilter", self.log / "seg/s000003", ("12-06 23:59:58.500|1",),
                 "events.txt", f"12-06 23:59:59.100 101 102 E DiPOManager: {WIRELESS}\n",
                 f"12-06 23:59:50.000 101 102 E DiPOManager: {ACTIVE}\n",
                 f"12-06 23:59:55.200 101 102 E DiPOManager: {ACTIVE}\n"),
                ("skip_df", "detailfilter", self.log / "seg/s000004", ("12-06 23:59:58.500",),
                 "sessions.txt", f"12-06 23:59:59.100 101 102 I CarPlayService: {CREATED}\n",
                 f"12-06 23:59:50.000 101 102 I CarPlayService: {FAILED}\n",
                 "12-06 23:59:55.200 101 102 I CarPlayService: [ CarPlayService ] onSessionInitialized()\n"),
            ]
            procs = []
            try:
                for label, name, seg, args, out_file, live_line, stale_line, rb_line in specs:
                    p = start_filter(name, seg, *args)
                    procs.append((label, seg, out_file, stale_line, rb_line, p))
                    if len(args) == 3:
                        p.stdin.write(f"12-06 23:59:58.500 101 102 I DanpungLogEpoch: {token}\n")
                    p.stdin.write(live_line)
                    p.stdin.flush()
                for label, seg, out_file, _, _, _ in procs:
                    self.wait_for(f"p1b2:{label} live 진입", lambda s=seg, f=out_file: "23:59:59.100" in contents(s / f))
                # >= 4s 경과 + 다음 날 12-07 00:00:03 진입.
                time.sleep(4.1)
                self.set_clock("12-07 00:00:03")
                calls_before = date_calls()
                for label, seg, out_file, stale_line, _, p in procs:
                    p.stdin.write(stale_line)
                    p.stdin.flush()
                self.wait_for("p1b2 자정 경과 백로그 4개 평가", lambda: date_calls() >= calls_before + 4)
                for label, seg, out_file, _, _, _ in procs:
                    self.assertNotIn("12-06 23:59:50.000", contents(seg / out_file), label)
                # 이후 실제 RTC가 12-07 -> 12-06으로 역행: *_SAW_OTHER_DAY=1이 즉시 역행을 감지해야 한다.
                time.sleep(0.025)
                self.set_clock("12-06 23:59:55")
                for label, seg, out_file, _, rb_line, p in procs:
                    p.stdin.write(rb_line)
                    out, err = finish_filter(p)
                    self.assertEqual(p.returncode, 0, f"{label}: {err}")
                    self.assertEqual(err, "")
                    saved = contents(seg / out_file)
                    self.assertIn("12-06 23:59:55.200", saved, label)
                    self.assertNotIn("12-06 23:59:50.000", saved, label)
            finally:
                for _, _, _, _, _, p in procs:
                    close_filter(p)
                self.cleanup_processes()

    def install_dynamic_detail_prop(self, initial="0"):
        (self.root / "detail.prop").write_text(initial + "\n", encoding="utf-8")
        self.command("getprop", """case "$1" in
    sys.boot_completed|persist.danpung.lane.log|persist.danpung.log) echo 1 ;;
    persist.danpung.detail.log)
        _dv=0
        [ ! -f "$F10_ROOT/detail.prop" ] || IFS= read -r _dv < "$F10_ROOT/detail.prop"
        echo "$_dv" ;;
    ro.build.product) echo NEEV.KOR.0000.V039.001.260902 ;;
esac""")

    def test_detail_log_off_midnight_reattach_and_late_enable_rejects_backlog(self):
        self.install()
        self.install_dynamic_detail_prop("0")
        (self.root / "stream.mode").touch()
        self.set_clock("12-06 23:59:59")
        (self.root / "mark.stamp").write_text("12-06 23:59:59.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"12-06 23:59:59.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        sup = self.launch("logd.sh")
        self.wait_for("s000001 기본 파이프라인 준비", lambda: (self.root / "producer.sent").exists())
        self.assertFalse((self.run_dir / "detailp.pid").exists())
        self.assertFalse((self.run_dir / "detail.active").exists())
        self.assertFalse((self.config / "aaraw.on").exists())

        pre_stamp = "12-06 23:59:59.990"
        self.append_row("ring.rows", "main", pre_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("live.rows", "main", pre_stamp, "E", "DiPOManager", WIRELESS)
        self.wait_for("자정 직전 기본 기록", lambda: pre_stamp in contents(self.seg / "events.txt"))

        # detail_log=off 상태로 자정 재부착: s000002 시작 시 DETAIL_HANDOFF가 주입되면 안 된다.
        post_stamp = "12-07 00:00:00.100"
        pre_toggle_detail = "12-07 00:02:00.100"
        self.set_clock("12-07 00:00:01")
        self.append_row("ring.rows", "main", post_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", post_stamp, "I", "CarPlayService", CREATED)
        self.append_row("ring.rows", "system", pre_toggle_detail, "I", "CarPlayService", FAILED)
        self.append_row("live.rows", "main", post_stamp, "E", "DiPOManager", ACTIVE)
        seg2 = self.log / "seg/s000002"
        self.wait_for("자정 재부착 s000002 기본 무손실", lambda: post_stamp in contents(seg2 / "events.txt"))
        self.assertFalse((self.run_dir / "detailp.pid").exists())
        self.assertFalse((self.run_dir / "detail.active").exists())
        self.assertFalse((self.run_dir / "last.detail.stamp").exists())

        # 5분 뒤 늦게 detail_log=on: 과거 00:00:00.100 / 00:02:00.100 백로그를 거부하고 start_epoch로 시작해야 한다.
        self.set_clock("12-07 00:05:00")
        (self.root / "mark.stamp").write_text("12-07 00:05:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"12-07 00:05:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        (self.root / "detail.prop").write_text("1\n", encoding="utf-8")
        os.kill(sup.pid, signal.SIGUSR1)
        self.wait_for("늦은 detail_log=on detailp 준비", lambda: (self.root / "detailp.sent").exists())

        live_detail = "12-07 00:05:01.100"
        self.append_row("live.rows", "system", live_detail, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        self.wait_for("늦은 detail_log=on 실시간 상세 기록",
                      lambda: live_detail in contents(seg2 / "sessions.txt")
                      and live_detail in contents(seg2 / "detail.txt"))
        markers = contents(self.root / "markers").splitlines()
        self.assertTrue(any(":s000002.detail" in m for m in markers), markers)
        self.assertNotIn(post_stamp, contents(seg2 / "sessions.txt"))
        self.assertNotIn(pre_toggle_detail, contents(seg2 / "sessions.txt"))
        self.assertNotIn(pre_toggle_detail, contents(seg2 / "detail.txt"))
        self.assertNotIn("ev=end", contents(seg2 / "sessions.txt"))
        sup.terminate()
        self.assertEqual(sup.wait(timeout=12), 0)

    def test_detail_log_on_off_on_across_cont_segments_runs_fresh_epoch(self):
        self.install()
        self.install_dynamic_detail_prop("1")
        (self.root / "stream.mode").touch()
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.set_clock("05-01 12:00:00")
        (self.root / "mark.stamp").write_text("05-01 12:00:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        # s000001: detail_log=on
        sup1 = self.launch("logd.sh")
        self.wait_for("s000001 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        s1_stamp = "05-01 12:00:01.150"
        self.append_row("ring.rows", "main", s1_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("ring.rows", "system", s1_stamp, "I", "CarPlayService", CREATED)
        self.append_row("live.rows", "main", s1_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("live.rows", "system", s1_stamp, "I", "CarPlayService", CREATED)
        self.wait_for("s000001 기록", lambda: s1_stamp in contents(self.seg / "events.txt")
                      and s1_stamp in contents(self.seg / "sessions.txt"))
        sup1.terminate()
        self.assertEqual(sup1.wait(timeout=12), 0)
        self.assertTrue((self.run_dir / "detail.active").exists())
        self.assertIn(s1_stamp, contents(self.run_dir / "last.detail.stamp"))

        # s000002: detail_log=off (_cont=1) -> detail.active / last.detail.stamp가 정리되어야 한다.
        (self.run_dir / "stop.wall").write_text(f"{boot} 05-01 12:00:01\n", encoding="utf-8")
        (self.root / "detail.prop").write_text("0\n", encoding="utf-8")
        (self.root / "live.rows").write_text("", encoding="utf-8")
        s2_stamp = "05-01 12:00:02.100"
        self.append_row("ring.rows", "main", s2_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", s2_stamp, "I", "CarPlayService", FAILED)
        self.set_clock("05-01 12:00:05")
        sup2 = self.launch("logd.sh")
        seg2 = self.log / "seg/s000002"
        self.wait_for("s000002 기본 이어받기", lambda: s2_stamp in contents(seg2 / "events.txt"))
        self.assertFalse((self.run_dir / "detail.active").exists())
        self.assertFalse((self.run_dir / "last.detail.stamp").exists())
        self.assertFalse((seg2 / "sessions.txt").exists())
        sup2.terminate()
        self.assertEqual(sup2.wait(timeout=12), 0)
        self.assertFalse((self.run_dir / "detail.active").exists())
        self.assertFalse((self.run_dir / "last.detail.stamp").exists())

        # s000003: detail_log=on (_cont=1) -> stale last.detail.stamp 없이 start_epoch로 시작해야 한다.
        (self.run_dir / "stop.wall").write_text(f"{boot} 05-01 12:00:05\n", encoding="utf-8")
        (self.root / "detail.prop").write_text("1\n", encoding="utf-8")
        (self.root / "live.rows").write_text("", encoding="utf-8")
        if (self.root / "detailp.sent").exists():
            (self.root / "detailp.sent").unlink()
        off_detail = "05-01 12:02:00.100"
        self.append_row("ring.rows", "system", off_detail, "I", "CarPlayService", FAILED)
        self.set_clock("05-01 12:05:00")
        (self.root / "mark.stamp").write_text("05-01 12:05:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:05:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        sup3 = self.launch("logd.sh")
        seg3 = self.log / "seg/s000003"
        self.wait_for("s000003 detailp 준비", lambda: (self.root / "detailp.sent").exists())
        s3_live = "05-01 12:05:01.100"
        self.append_row("live.rows", "system", s3_live, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        self.wait_for("s000003 실시간 상세 기록", lambda: s3_live in contents(seg3 / "sessions.txt")
                      and s3_live in contents(seg3 / "detail.txt"))
        markers = contents(self.root / "markers").splitlines()
        self.assertTrue(any(":s000003.detail" in m for m in markers), markers)
        self.assertNotIn(s2_stamp, contents(seg3 / "sessions.txt"))
        self.assertNotIn(off_detail, contents(seg3 / "sessions.txt"))
        self.assertNotIn("ev=end", contents(seg3 / "sessions.txt"))
        sup3.terminate()
        self.assertEqual(sup3.wait(timeout=12), 0)

    def test_silent_detail_collect_resume_preserves_gap_events(self):
        self.install()
        (self.root / "stream.mode").touch()
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.set_clock("05-01 12:00:00")
        (self.root / "mark.stamp").write_text("05-01 12:00:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        # pre-floor 과거 상세 행은 s000002에서도 차단되어야 한다.
        stale_detail = "05-01 11:59:59.500"
        self.append_row("ring.rows", "system", stale_detail, "I", "CarPlayService", FAILED)
        sup1 = self.launch("logd.sh")
        self.wait_for("s000001 파이프라인 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        self.assertEqual(contents(self.run_dir / "detail.active").strip(),
                         f"{boot} s000001 05-01 12:00:00.100")

        # 기본 전용 태그(DanpungLane, LL_DETAIL_TAGS 미포함)만 유입 -> s000001은 기본 >0건, 상세 0건.
        basic_only_stamp = "05-01 12:00:01.150"
        basic_only_msg = "aacompact v=1 seq=1 vid=1920x720 reg=1920x720 surf=1920x720 dpi=240"
        self.append_row("ring.rows", "main", basic_only_stamp, "I", "DanpungLane", basic_only_msg)
        self.append_row("live.rows", "main", basic_only_stamp, "I", "DanpungLane", basic_only_msg)
        self.wait_for("s000001 기본 전용 이벤트 기록", lambda: basic_only_stamp in contents(self.seg / "events.txt"))
        sup1.terminate()
        self.assertEqual(sup1.wait(timeout=12), 0)
        self.assertIn("last_stamp=none", contents(self.seg / "detail.stats"))
        self.assertEqual(contents(self.run_dir / "last.detail.stamp").strip(),
                         f"{boot} 05-01 12:00:00.100")

        # collect stop..resume 구간(12:00:02.100)에 상세 이벤트 발생 -> s000002가 새 start_epoch 없이 포착해야 한다.
        (self.run_dir / "stop.wall").write_text(f"{boot} 05-01 12:00:01\n", encoding="utf-8")
        gap_stamp = "05-01 12:00:02.100"
        self.append_row("ring.rows", "system", gap_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        (self.root / "live.rows").write_text("", encoding="utf-8")
        self.set_clock("05-01 12:00:05")
        sup2 = self.launch("logd.sh")
        seg2 = self.log / "seg/s000002"
        self.wait_for("s000002 정지 구간 상세 무손실 포착",
                      lambda: gap_stamp in contents(seg2 / "sessions.txt")
                      and gap_stamp in contents(seg2 / "detail.txt"))
        markers = contents(self.root / "markers").splitlines()
        self.assertFalse(any(":s000002.detail" in m for m in markers), markers)
        self.assertNotIn(stale_detail, contents(seg2 / "sessions.txt"))
        self.assertNotIn("ev=end", contents(seg2 / "sessions.txt"))
        sup2.terminate()
        self.assertEqual(sup2.wait(timeout=12), 0)

        # |0 inclusive floor(자정 재부착 직후 무상세 세그먼트)도 ll_record_last -> ll_detail_skip_value로 보존된다.
        env = dict(self.env, PATH=f"{self.commands}:/usr/bin:/bin")
        common = self.manager / "common.sh"
        seg3 = self.log / "seg/s000003"
        seg3.mkdir(parents=True)
        (seg3 / "seg.meta").write_text(f"boot_id={boot}\n", encoding="utf-8")
        (seg3 / "detail.stats").write_text("last_stamp=none\nprocessed_stamp=none\n", encoding="utf-8")
        (seg3 / "filter.done").write_text("ok\n", encoding="utf-8")
        (self.run_dir / "detail.active").write_text(f"{boot} s000003 12-07 00:00:00.000|0\n", encoding="utf-8")
        res = subprocess.run(
            [MKSH, "-c", '. "$1"; ll_record_last; ll_detail_skip_value; print -r -- "$LL_DETAIL_SKIP"', "t", common],
            env=env, capture_output=True, text=True, timeout=5,
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(res.stderr, "")
        self.assertEqual(res.stdout.strip(), "12-07 00:00:00.000|0")

    def test_conn_loop_initial_connsnap_on_fast_start_and_atomic_logd_id(self):
        self.install()
        (self.root / "stream.mode").touch()
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.set_clock("12-06 23:59:59")
        (self.root / "mark.stamp").write_text("12-06 23:59:59.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"12-06 23:59:59.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        sup1 = self.launch("logd.sh")
        self.wait_for("s000001 초기 connsnap", lambda: "connsnap v=1" in contents(self.seg / "conn.txt"))
        self.wait_for("s000001 백로그 완료", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())

        pre_stamp = "12-06 23:59:59.990"
        self.append_row("ring.rows", "main", pre_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("ring.rows", "system", pre_stamp, "I", "CarPlayService", CREATED)
        self.append_row("live.rows", "main", pre_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("live.rows", "system", pre_stamp, "I", "CarPlayService", CREATED)
        self.wait_for("s000001 자정 직전 기록", lambda: pre_stamp in contents(self.seg / "events.txt")
                      and pre_stamp in contents(self.seg / "sessions.txt"))

        # 1. 빠른 reattach 기동: 5초 재시도 대기 없이 t=0 connsnap 행을 즉시 기록해야 한다.
        post_stamp = "12-07 00:00:00.100"
        self.set_clock("12-07 00:00:01")
        self.append_row("ring.rows", "main", post_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("ring.rows", "system", post_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        t_reattach = time.monotonic()
        self.append_row("live.rows", "main", post_stamp, "E", "DiPOManager", ACTIVE)
        self.append_row("live.rows", "system", post_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        seg2 = self.log / "seg/s000002"
        self.wait_for("reattach 초기 connsnap", lambda: "connsnap v=1" in contents(seg2 / "conn.txt"), timeout=6)
        reattach_elapsed = time.monotonic() - t_reattach
        self.assertLess(reattach_elapsed, 3.5, f"reattach connsnap 지연 {reattach_elapsed:.2f}s")
        self.wait_for("reattach 기본/상세 기록", lambda: post_stamp in contents(seg2 / "events.txt")
                      and post_stamp in contents(seg2 / "sessions.txt"))
        sup1.terminate()
        self.assertEqual(sup1.wait(timeout=12), 0)

        # 2. 빠른 _cont=1 기동: 5초 재시도 대기 없이 t=0 connsnap 행을 즉시 기록해야 한다.
        (self.run_dir / "stop.wall").write_text(f"{boot} 12-07 00:00:01\n", encoding="utf-8")
        gap_stamp = "12-07 00:00:02.100"
        self.append_row("ring.rows", "main", gap_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("ring.rows", "system", gap_stamp, "I", "CarPlayService", CREATED)
        (self.root / "live.rows").write_text("", encoding="utf-8")
        self.set_clock("12-07 00:00:05")
        t_cont = time.monotonic()
        sup2 = self.launch("logd.sh")
        seg3 = self.log / "seg/s000003"
        self.wait_for("_cont=1 초기 connsnap", lambda: "connsnap v=1" in contents(seg3 / "conn.txt"), timeout=6)
        cont_elapsed = time.monotonic() - t_cont
        self.assertLess(cont_elapsed, 3.5, f"_cont=1 connsnap 지연 {cont_elapsed:.2f}s")
        sup2.terminate()
        self.assertEqual(sup2.wait(timeout=12), 0)

        # 3. conn_loop은 filter.pid가 없으면 conn_services를 포크하지 않고 즉시 종료해야 한다.
        common = self.manager / "common.sh"
        env = dict(self.env, PATH=f"{self.commands}:/usr/bin:/bin")
        seg4 = self.log / "seg/s000004"
        seg4.mkdir(parents=True)
        (self.config / "aaraw.on").write_text("on\n", encoding="utf-8")
        dumps_before = len(contents(self.root / "dumps").splitlines())
        r_conn = subprocess.run(
            [MKSH, "-c",
             '. "$1"; ll_dirs; ll_read_boot; ll_register_self logd; '
             'rm -f "$LL_RUN/filter.pid" "$LL_RUN/stop.request"; '
             'conn_loop "$2"; exit 99',
             "t", common, seg4],
            env=env, capture_output=True, text=True, timeout=5,
        )
        self.assertEqual(r_conn.returncode, 0, r_conn.stderr)
        self.assertEqual(r_conn.stderr, "")
        self.assertFalse((seg4 / "services.txt").exists())
        self.assertFalse((seg4 / "conn.txt").exists())
        self.assertEqual(len(contents(self.root / "dumps").splitlines()), dumps_before)

        # 4. P2(detail_sync 순서) · P3(원자적 LOGD_ID 갱신) 구조 계약 확인
        logd_src = self.oracle_bytes("logd.sh").decode("utf-8")
        common_src = self.oracle_bytes("common.sh").decode("utf-8")
        idx_pipe = logd_src.index("start_pipeline\n    DETAIL_STARTS=0")
        idx_wait_filter = logd_src.index("while ! ll_filter_live", idx_pipe)
        idx_dsync = logd_src.index("detail_sync", idx_wait_filter)
        idx_sampler = logd_src.index("start_sampler", idx_dsync)
        self.assertLess(idx_wait_filter, idx_dsync)
        self.assertLess(idx_dsync, idx_sampler)
        self.assertNotIn("detail_sync\n    _try=0", logd_src)
        held_idx = logd_src.index("if ll_store_held; then")
        held_block = logd_src[held_idx:logd_src.index("\nfi\n", held_idx)]
        self.assertIn("IFS= read -r _new_id 2>/dev/null < \"$LL_RUN/logd.pid\"", held_block)
        self.assertIn('[ -z "$_new_id" ] || LOGD_ID=$_new_id', held_block)
        self.assertNotIn("LOGD_ID=\n", held_block)
        conn_idx = common_src.index("conn_loop() {")
        conn_block = common_src[conn_idx:common_src.index("\n}\n", conn_idx)]
        self.assertLess(conn_block.index("ll_filter_live || exit 0"), conn_block.index('conn_services "$_dir" &'))

    def test_p1_aaraw_off_and_detail_start_off_toggle_race(self):
        self.install()
        self.install_dynamic_detail_prop("1")
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        common = self.manager / "common.sh"
        env = dict(self.env, PATH=f"{self.commands}:/usr/bin:/bin")
        self.run_dir.mkdir(parents=True, exist_ok=True)
        # 1. detail_log=1일 때 ll_aaraw_off는 aaraw.on만 내리고 detail.active/last.detail.stamp는 보존해야 한다.
        (self.config / "aaraw.on").write_text("on\n", encoding="utf-8")
        (self.run_dir / "detail.active").write_text(f"{boot} s000001 05-01 12:00:01.000\n", encoding="utf-8")
        (self.run_dir / "last.detail.stamp").write_text(f"{boot} 05-01 12:00:01.000\n", encoding="utf-8")
        r_keep = subprocess.run([MKSH, "-c", '. "$1"; ll_aaraw_off; exit 0', "t", common],
                                env=env, capture_output=True, text=True, timeout=5)
        self.assertEqual(r_keep.returncode, 0, r_keep.stderr)
        self.assertEqual(r_keep.stderr, "")
        self.assertFalse((self.config / "aaraw.on").exists())
        self.assertTrue((self.run_dir / "detail.active").exists())
        self.assertTrue((self.run_dir / "last.detail.stamp").exists())

        # 2. detail_log=0일 때 ll_aaraw_off(control.sh set detail_log off 경로)는 둘을 즉시 삭제해야 한다.
        (self.root / "detail.prop").write_text("0\n", encoding="utf-8")
        (self.config / "aaraw.on").write_text("on\n", encoding="utf-8")
        r_wipe = subprocess.run([MKSH, "-c", '. "$1"; ll_aaraw_off; exit 0', "t", common],
                                env=env, capture_output=True, text=True, timeout=5)
        self.assertEqual(r_wipe.returncode, 0, r_wipe.stderr)
        self.assertEqual(r_wipe.stderr, "")
        self.assertFalse((self.config / "aaraw.on").exists())
        self.assertFalse((self.run_dir / "detail.active").exists())
        self.assertFalse((self.run_dir / "last.detail.stamp").exists())

        # 3. detail_start의 start_epoch 도중 detail_log=off + aaraw.on 제거가 발생하면 detail.active/detailp를 쓰지 않아야 한다.
        (self.root / "stream.mode").touch()
        self.set_clock("05-01 12:00:00")
        (self.root / "mark.stamp").write_text("05-01 12:00:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        (self.root / "detail.prop").write_text("1\n", encoding="utf-8")
        self.command("log", """[ "$#" = 5 ] && [ "$1 $2 $3" = '-p i -t' ] || exit 64
[ "$4" != DanpungLogEpoch ] || echo "main $5" >> "$F10_ROOT/markers"
case "$5" in
    *.detail*)
        echo 0 > "$F10_ROOT/detail.prop"
        rm -f "$F10_ROOT/data/nemesis/danpung-control/aaraw.on"
        echo 1 > "$F10_ROOT/detail-off-during-epoch" ;;
esac
""")
        sup = self.launch("logd.sh")
        self.wait_for("start_epoch 중 detail_log=off 경쟁 발동",
                      lambda: (self.root / "detail-off-during-epoch").exists()
                      and (self.root / "producer.sent").exists())
        time.sleep(0.3)
        self.assertFalse((self.run_dir / "detail.active").exists())
        self.assertFalse((self.run_dir / "last.detail.stamp").exists())
        self.assertFalse((self.run_dir / "detailp.pid").exists())
        self.assertFalse((self.root / "detailp.sent").exists())
        sup.terminate()
        self.assertEqual(sup.wait(timeout=12), 0)

    def test_p1_same_segment_off_on_zero_post_rows_no_rewind(self):
        self.install()
        self.install_dynamic_detail_prop("1")
        (self.root / "stream.mode").touch()
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.set_clock("05-01 12:00:00")
        (self.root / "mark.stamp").write_text("05-01 12:00:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        sup1 = self.launch("logd.sh")
        self.wait_for("s000001 파이프라인 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        first_stamp = "05-01 12:00:01.000"
        self.append_row("ring.rows", "main", first_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("ring.rows", "system", first_stamp, "I", "CarPlayService", CREATED)
        self.append_row("live.rows", "main", first_stamp, "E", "DiPOManager", WIRELESS)
        self.append_row("live.rows", "system", first_stamp, "I", "CarPlayService", CREATED)
        self.wait_for("s000001 첫 상세 기록", lambda: first_stamp in contents(self.seg / "events.txt")
                      and first_stamp in contents(self.seg / "sessions.txt"))

        # 같은 세그먼트 s000001에서 detail_log=off 전환 후 off 구간(12:00:03.000) 이벤트 발생.
        (self.root / "detail.prop").write_text("0\n", encoding="utf-8")
        os.kill(sup1.pid, signal.SIGUSR1)
        self.wait_for("같은 세그먼트 detail_log=off 반영",
                      lambda: not (self.config / "aaraw.on").exists()
                      and not (self.run_dir / "detail.active").exists()
                      and not (self.run_dir / "last.detail.stamp").exists()
                      and contents(self.seg / "detail.done").strip() == "ok")
        off_stamp = "05-01 12:00:03.000"
        self.append_row("ring.rows", "system", off_stamp, "I", "CarPlayService", FAILED)

        # 같은 세그먼트 s000001에서 12:00:10에 detail_log=on 재활성화, 이후 상세 0건 상태에서 정지.
        self.set_clock("05-01 12:00:10")
        (self.root / "mark.stamp").write_text("05-01 12:00:10.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:10.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        (self.root / "detailp.sent").unlink()
        (self.root / "detail.prop").write_text("1\n", encoding="utf-8")
        os.kill(sup1.pid, signal.SIGUSR1)
        self.wait_for("같은 세그먼트 detail_log=on 재시작",
                      lambda: (self.root / "detailp.sent").exists()
                      and contents(self.run_dir / "detail.active").strip() == f"{boot} s000001 05-01 12:00:10.100")
        sup1.terminate()
        self.assertEqual(sup1.wait(timeout=12), 0)
        self.assertIn(f"last_stamp={first_stamp}", contents(self.seg / "detail.stats"))
        # detail.stats의 과거 last_stamp(12:00:01.000)로 되감기지 않고 _dfloor(12:00:10.100)로 전진해야 한다.
        self.assertEqual(contents(self.run_dir / "last.detail.stamp").strip(),
                         f"{boot} 05-01 12:00:10.100")

        # collect 재개 s000002: off 구간(12:00:03.000)은 거부하고 정지 구간(12:00:11.500)은 포착해야 한다.
        (self.run_dir / "stop.wall").write_text(f"{boot} 05-01 12:00:10\n", encoding="utf-8")
        gap_stamp = "05-01 12:00:11.500"
        self.append_row("ring.rows", "system", gap_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        (self.root / "live.rows").write_text("", encoding="utf-8")
        self.set_clock("05-01 12:00:12")
        sup2 = self.launch("logd.sh")
        seg2 = self.log / "seg/s000002"
        self.wait_for("s000002 정지 구간 상세 포착",
                      lambda: gap_stamp in contents(seg2 / "sessions.txt")
                      and gap_stamp in contents(seg2 / "detail.txt"))
        self.assertNotIn(off_stamp, contents(seg2 / "sessions.txt"))
        self.assertNotIn(off_stamp, contents(seg2 / "detail.txt"))
        self.assertNotIn("ev=end", contents(seg2 / "sessions.txt"))
        sup2.terminate()
        self.assertEqual(sup2.wait(timeout=12), 0)

    def test_p1_cont_zero_basic_lines_still_uses_detail_handoff(self):
        self.install()
        (self.root / "stream.mode").touch()
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        self.set_clock("05-01 12:00:00")
        (self.root / "mark.stamp").write_text("05-01 12:00:00.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:00.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        stale_detail = "05-01 11:59:59.500"
        self.append_row("ring.rows", "system", stale_detail, "I", "CarPlayService", FAILED)
        sup1 = self.launch("logd.sh")
        self.wait_for("s000001 파이프라인 준비", lambda: (self.root / "producer.sent").exists()
                      and (self.root / "detailp.sent").exists())
        # s000001은 LL_BASIC_TAGS 이벤트 0건(last.stamp 없음) 상태로 정지한다.
        sup1.terminate()
        self.assertEqual(sup1.wait(timeout=12), 0)
        self.assertFalse((self.run_dir / "last.stamp").exists())
        self.assertEqual(contents(self.run_dir / "last.detail.stamp").strip(),
                         f"{boot} 05-01 12:00:00.100")

        # _cont=1 재개 s000002: LL_SKIP이 비어 있어도 DETAIL_HANDOFF를 사용해 정지 구간(12:00:02.100)을 포착해야 한다.
        (self.run_dir / "stop.wall").write_text(f"{boot} 05-01 12:00:01\n", encoding="utf-8")
        gap_stamp = "05-01 12:00:02.100"
        self.append_row("ring.rows", "system", gap_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        self.set_clock("05-01 12:00:05")
        (self.root / "mark.stamp").write_text("05-01 12:00:05.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:00:05.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        sup2 = self.launch("logd.sh")
        seg2 = self.log / "seg/s000002"
        self.wait_for("기본 0건 _cont=1 상세 무손실 포착",
                      lambda: gap_stamp in contents(seg2 / "sessions.txt")
                      and gap_stamp in contents(seg2 / "detail.txt"))
        markers = contents(self.root / "markers").splitlines()
        self.assertTrue(any(f":{seg2.name}:{sup2.pid}" in m for m in markers), markers)
        self.assertFalse(any(f":{seg2.name}.detail" in m for m in markers), markers)
        self.assertNotIn(stale_detail, contents(seg2 / "sessions.txt"))
        self.assertNotIn("ev=end", contents(seg2 / "sessions.txt"))
        sup2.terminate()
        self.assertEqual(sup2.wait(timeout=12), 0)

    def test_p1_parallel_collect_deleted_empty_newer_segment_preserves_detail_floor(self):
        self.install()
        self.install_dynamic_detail_prop("1")
        (self.root / "stream.mode").touch()
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        common = self.manager / "common.sh"
        env = dict(self.env, PATH=f"{self.commands}:/usr/bin:/bin")

        # s000001(복사 중)은 남아 있고 빈 s000002가 이미 삭제된 병렬 collect 재개 경쟁 시뮬레이션.
        self.seg.mkdir(parents=True, exist_ok=True)
        self.run_dir.mkdir(parents=True, exist_ok=True)
        (self.log / "seq").write_text("2\n", encoding="utf-8")
        (self.seg / "seg.meta").write_text(f"boot_id={boot}\n", encoding="utf-8")
        (self.seg / "filter.stats").write_text("last_stamp=05-01 12:00:01.000\nlast_stamp_lines=1\n", encoding="utf-8")
        (self.seg / "filter.done").write_text("ok\n", encoding="utf-8")
        (self.run_dir / "detail.active").write_text(f"{boot} s000002 05-01 12:05:00.100\n", encoding="utf-8")
        (self.run_dir / "last.detail.stamp").write_text(f"{boot} 05-01 12:05:00.100\n", encoding="utf-8")
        (self.run_dir / "stop.wall").write_text(f"{boot} 05-01 12:05:01\n", encoding="utf-8")

        r_keep = subprocess.run([MKSH, "-c", '. "$1"; ll_record_last', "t", common],
                                env=env, capture_output=True, text=True, timeout=5)
        self.assertEqual(r_keep.returncode, 0, r_keep.stderr)
        self.assertEqual(r_keep.stderr, "")
        self.assertEqual(contents(self.run_dir / "detail.active").strip(),
                         f"{boot} s000002 05-01 12:05:00.100")
        self.assertEqual(contents(self.run_dir / "last.detail.stamp").strip(),
                         f"{boot} 05-01 12:05:00.100")

        # 재개된 logd.sh 기동(logd.sh:292 ll_record_last -> s000003 _cont=1)이 s000002의 바닥을 유지해 정지 구간 이벤트를 포착해야 한다.
        gap_stamp = "05-01 12:05:02.100"
        stale_stamp = "05-01 12:04:59.500"
        self.append_row("ring.rows", "system", stale_stamp, "I", "CarPlayService", FAILED)
        self.append_row("ring.rows", "system", gap_stamp, "I", "CarPlayService",
                        "[ CarPlayService ] onSessionInitialized()")
        self.set_clock("05-01 12:05:05")
        (self.root / "mark.stamp").write_text("05-01 12:05:05.200\n", encoding="utf-8")
        (self.root / "snapshot.rows").write_text(
            f"05-01 12:05:05.100 91 91 E DiPOManager: {ACTIVE}\n", encoding="utf-8"
        )
        sup = self.launch("logd.sh")
        seg3 = self.log / "seg/s000003"
        self.wait_for("s000003 병렬 collect 정지 구간 상세 포착",
                      lambda: gap_stamp in contents(seg3 / "sessions.txt")
                      and gap_stamp in contents(seg3 / "detail.txt"))
        markers = contents(self.root / "markers").splitlines()
        self.assertFalse(any(":s000003.detail" in m for m in markers), markers)
        self.assertNotIn(stale_stamp, contents(seg3 / "sessions.txt"))
        self.assertNotIn("ev=end", contents(seg3 / "sessions.txt"))
        sup.terminate()
        self.assertEqual(sup.wait(timeout=12), 0)

        # 반대 경계: (a) 과거 세그먼트 detail.active(s000001 < s000003), (b) 10자리 초과/비정상 세그먼트, (c) detail_log=0은 삭제해야 한다.
        for label, prop_v, dact in (
            ("older_seg", "1", f"{boot} s000001 05-01 12:00:01.000"),
            ("overlong_seg", "1", f"{boot} s1234567890 05-01 12:05:00.100"),
            ("detail_off_newer_seg", "0", f"{boot} s000009 05-01 12:05:00.100"),
        ):
            with self.subTest(case=label):
                (self.root / "detail.prop").write_text(prop_v + "\n", encoding="utf-8")
                (self.run_dir / "detail.active").write_text(dact + "\n", encoding="utf-8")
                (self.run_dir / "last.detail.stamp").write_text(f"{boot} 05-01 12:05:00.100\n", encoding="utf-8")
                res = subprocess.run([MKSH, "-c", '. "$1"; ll_record_last', "t", common],
                                     env=env, capture_output=True, text=True, timeout=5)
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertEqual(res.stderr, "")
                self.assertFalse((self.run_dir / "detail.active").exists(), label)
                self.assertFalse((self.run_dir / "last.detail.stamp").exists(), label)


def raw_capture_lifecycle(test, dcore=None, qemu=None):
    """실제 ctl·감독자와 USB 저장을 같은 임시 시스템에서 실행한다."""
    from unittest.mock import patch
    from tests.core.logd_archive_fixture import logd_members, native_logd
    from tests.core.test_f12_dlogd_ctl_lifecycle import ProcessLifecycle
    service = ProcessLifecycle()
    service.mksh = MKSH
    if dcore is None:
        temp = test.enterContext(tempfile.TemporaryDirectory())
        engine = native_logd(Path(temp))
        dcore, qemu = engine.exe, engine.qemu
    service.bin_path = dcore
    scripts = logd_members(["control.sh", "logd.sh"])
    service.control_script = scripts["control.sh"].decode()
    service.service_script = scripts["logd.sh"].decode()
    test.addCleanup(service.doCleanups)
    with patch.dict(os.environ, {"QEMU_ARM": qemu} if qemu else {}):
        service.setUp()
    if os.geteuid() != 0:
        service.f.command[:0] = ["unshare", "-r"]
    return service


@unittest.skipUnless(os.name == "posix" and MKSH, "Linux/WSL mksh 필요")
class RawCaptureLifecycleTest(unittest.TestCase):
    def setUp(self):
        self.service = raw_capture_lifecycle(self)
        self.f = self.service.f
        self.log = self.service.log
        self.sink = self.f.root / "data/data/com.google.android.projection.sink/files"
        self.sink.mkdir(parents=True)
        (self.f.app / "BUILD").write_text("fixture\n")
        (self.f.props / "persist.danpung.lane.log").write_text("0")

    def start_developer_capture(self):
        (self.f.usb / "DANPUNG-DEV.ini").write_text(
            "[danpung-dev]\npackage=danpung\ndanpung_dev=danpung-dev-v1\nbuild=fixture\n")
        self.service.command("native", "dev-from-usb")
        self.service.start("native")
        self.service.wait((self.f.conf / "aaraw.on").is_file, "개발용 원시 캡처 활성화")
        sources = {
            self.sink / "danpung-aa-raw.0.bin": b"\x00source\xff",
            self.log / "spool/c000010/aa-raw.1.bin": b"\x00spool\xff",
            self.log / "before/aa-raw.0.bin": b"\x00before\xff",
            self.service.seg / "aa-raw.1.bin": b"\x00segment\xff",
        }
        for path, payload in sources.items():
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(payload)
        return sources

    def collect(self):
        self.service.command("native", "collect")
        state = self.service.run / "job.state"
        self.service.wait(lambda: " done " in contents(state), "USB 수집 작업 종료", 35)
        self.assertIn("collect done 0 ", contents(state), contents(self.service.run / "job.out"))
        return self.f.open_archive(self.f.archive_path(1))

    def assert_raw_collected(self, sources):
        expected = sorted(sources.values())
        out = self.collect()
        files = list(out.rglob("*.bin"))
        self.assertEqual(sorted(p.read_bytes() for p in files), expected)
        self.assertTrue(all(p.name in ("aa-raw.0.bin", "aa-raw.1.bin") for p in files))
        for path in sources:
            self.assertFalse(path.exists(), path)
        self.assertFalse(list(self.log.rglob("aa-raw.*.bin")))
        self.assertIn("unsaved=0", self.service.command("native", "ui-state").stdout.splitlines())
        self.service.start("native")
        return out

    def test_dev_off_collect_exports_old_raw_and_allows_manual_restart(self):
        sources = self.start_developer_capture()
        spool = self.log / "spool/c000010"
        (spool / "aa.log").write_text("fixture\n")
        self.service.command("native", "dev-off")
        for path, payload in sources.items():
            self.assertEqual(path.read_bytes(), payload)
        out = self.assert_raw_collected(sources)
        self.assertEqual((out / "spool/c000010/aa.log").read_text(), "fixture\n")

    def test_release_raw_needs_verified_export_and_ignores_links(self):
        source = self.sink / "danpung-aa-raw.0.bin"
        source.write_bytes(b"original capture")
        target = self.f.root / "unrelated"
        target.write_bytes(b"preserve")
        link = self.sink / "danpung-aa-raw.1.bin"
        link.symlink_to(target)
        self.assertIn("unsaved=1", self.service.command("native", "ui-state").stdout.splitlines())
        denied = self.service.command("native", "start", check=False)
        self.assertIn("저장하지 않은 기록", denied.stdout)
        self.assertEqual(source.read_bytes(), b"original capture")
        self.assert_raw_collected({source: b"original capture"})
        self.assertTrue(link.is_symlink())
        self.assertEqual(target.read_bytes(), b"preserve")

    def test_release_spool_and_before_require_export_before_restart(self):
        spool = self.log / "spool/c000010"
        before = self.log / "before"
        sources = {}
        for parent in (spool, before):
            parent.mkdir(parents=True)
            p = parent / "aa-raw.1.bin"
            sources[p] = parent.name.encode()
            p.write_bytes(sources[p])
        denied = self.service.command("native", "start", check=False)
        self.assertNotEqual(denied.returncode, 0)
        self.assertIn("저장하지 않은 기록", denied.stdout)
        self.assert_raw_collected(sources)

    def test_dev_on_collect_exports_both_slots_and_legacy_captures(self):
        sources = self.start_developer_capture()
        second = self.sink / "danpung-aa-raw.1.bin"
        sources[second] = bytes(range(256)) * 4097
        second.write_bytes(sources[second])
        self.assert_raw_collected(sources)

    def test_manual_usb_restart_does_not_discard_later_cp_logs(self):
        self.start_developer_capture()
        self.collect()
        cp = self.f.root / "data/data/com.daudio.app.dipo/files"
        cp.mkdir(parents=True, exist_ok=True)
        newer = cp / "danpung-lane.log.g6"
        newer.write_bytes(b"new generation after snapshot\n")
        denied = self.service.command("native", "start", check=False)
        self.assertNotEqual(denied.returncode, 0)
        self.assertIn("저장하지 않은 기록", denied.stdout)
        self.assertEqual(newer.read_bytes(), b"new generation after snapshot\n")

    def test_r5_dev_on_aa_raw_alone_never_needs_erase_before_restart(self):
        sources = self.start_developer_capture()
        for path in sources:
            if path.parent != self.sink:
                path.unlink()
        out = self.collect()
        self.assertEqual([p.read_bytes() for p in out.rglob("*.bin")], [b"\x00source\xff"])
        self.assertIn("last_collect_remain=unsaved=0 app_text=0 aa_raw=0 ",
                      self.service.command("native", "sysinfo").stdout)
        self.service.start("native")
        self.assertFalse((self.sink / "danpung-aa-raw.0.bin").exists())

    def test_cp_only_generation_can_restart_after_collect(self):
        self.service.start("native")
        cp = self.f.root / "data/data/com.daudio.app.dipo/files"
        cp.mkdir(parents=True, exist_ok=True)
        captured = cp / "danpung-lane.log.g5"
        captured.write_text("fixture\n")
        out = self.collect()
        self.assertTrue(list(out.rglob("cp.g5.log")))
        self.assertFalse(captured.exists())
        self.assertIn("unsaved=0", self.service.command("native", "ui-state").stdout.splitlines())
        self.service.start("native")

    def test_usb_detach_before_publish_retains_raw_and_text(self):
        spool = self.log / "spool/c000010"
        spool.mkdir(parents=True)
        text = spool / "aa.log"
        text.write_text("fixture\n")
        raw = spool / "aa-raw.1.bin"
        raw.write_bytes(b"captured before dev-off")
        segment_raw = self.log / "seg/s000010/aa-raw.0.bin"
        segment_raw.parent.mkdir(parents=True)
        segment_raw.write_bytes(b"raw-only segment")
        (self.log / "session").touch()
        started, release = self.f.hold_sysinfo()
        self.service.command("native", "collect")
        self.f.wait_for(started.exists)
        detached = self.f.usb.with_name("detached")
        self.f.usb.rename(detached)
        self.f.usb.mkdir()
        release.touch()
        state = self.service.run / "job.state"
        self.f.wait_for(lambda: " done " in contents(state))
        self.assertIn("collect done 1 ", contents(state))
        self.assertFalse(self.f.archive_path(1).exists())
        self.assertFalse(self.f.archive_path(1, detached).exists())
        self.assertEqual(text.read_text(), "fixture\n")
        self.assertEqual(raw.read_bytes(), b"captured before dev-off")
        self.assertIn("recording=1", self.service.command("native", "ui-state").stdout.splitlines())
        self.assertEqual(segment_raw.read_bytes(), b"raw-only segment")

    def test_collect_rejects_raw_changed_during_prepare(self):
        before = self.log / "before"
        before.mkdir(parents=True)
        raw = before / "aa-raw.0.bin"
        raw.write_bytes(b"first")
        stable = before / "aa-raw.1.bin"
        stable.write_bytes(b"stable")
        started, release = self.f.hold_sysinfo()
        self.service.command("native", "collect")
        self.f.wait_for(started.exists)
        newer = self.f.root / "replacement"
        newer.write_bytes(b"later")
        newer.replace(raw)
        release.touch()
        state = self.service.run / "job.state"
        self.f.wait_for(lambda: " done " in contents(state))
        self.assertIn("collect done 1 ", contents(state))
        self.assertEqual(stable.read_bytes(), b"stable")
        self.assertEqual(raw.read_bytes(), b"later")
        self.assertFalse(self.f.archive_path(1).exists())

    def test_release_collect_leaves_reopened_raw_slot_for_next_save(self):
        raw = self.sink / "danpung-aa-raw.0.bin"
        raw.write_bytes(b"old slot")
        started, release = self.f.hold_sysinfo()
        self.service.command("native", "collect")
        self.f.wait_for(started.exists)
        self.assertFalse(raw.exists())
        raw.write_bytes(b"new slot")
        release.touch()
        state = self.service.run / "job.state"
        self.f.wait_for(lambda: " done " in contents(state))
        self.assertIn("collect done 0 ", contents(state))
        self.assertEqual(raw.read_bytes(), b"new slot")
        out = self.f.open_archive(self.f.archive_path(1))
        self.assertEqual([p.read_bytes() for p in out.rglob("*.bin")], [b"old slot"])
        self.assertIn("unsaved=1", self.service.command("native", "ui-state").stdout.splitlines())


if __name__ == "__main__":
    if sys.argv[1:2] == ["--logcat"]:
        fake_logcat(sys.argv[2:])
    else:
        unittest.main()
