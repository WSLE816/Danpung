"""WSL에서 ARM DCore를 실제 UDS 및 독립 자식/외부 주입 DCB1 픽스처에 연결한다."""
import array
import json
import os
from pathlib import Path
import re
import select
import shlex
import signal
import socket
import stat
import statistics
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import uuid

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))  # DCore가 이 파일을 `python -I`로 띄워 브리지 대역으로 쓴다.
from tools.d_native import contract  # noqa: E402

CP, AA = "com.daudio.app.dipo", "com.google.android.projection.sink"
BOOT = "cdcd0000-1234-5678-aaaa-0000ffff1234"
DCB, DCL = b"DCB1", b"DCL1"
HEADER = struct.Struct("<4sBBH")
REQ, REP = struct.Struct("<IBiH"), struct.Struct("<Ii26i")
CALL, RET = struct.Struct("<IBBHBB8i"), struct.Struct("<IiB8i")
HELLO_OK = struct.Struct("<IQ26i")
# HELLO 값은 공조 서버 쪽 소스의 지문이다. 제품 버전과 무관하다.
BUILD_HASH = int(contract.climate_hash(), 16)
# 시험 PC의 저장 장치가 밀리면 DCore의 파일 쓰기 하나가 1초를 넘는다. 끝낼 때도 마지막 상태를 쓰고 나서 끝난다.
DISK_LIMIT = 10


def frame(magic, op, body=b""):
    return HEADER.pack(magic, 2, op, len(body)) + body


def receive(sock, count):
    data = bytearray()
    while len(data) < count:
        part = sock.recv(count - len(data))
        if not part:
            raise EOFError("프레임 수신 중 소켓 종료")
        data.extend(part)
    return data


def message(sock, magic):
    got, ver, op, length = HEADER.unpack(receive(sock, HEADER.size))
    if (got, ver) != (magic, 2) or length > 2048:
        raise ValueError("와이어 헤더 불일치")
    return op, receive(sock, length)


def float_word(x):
    return struct.unpack("<i", struct.pack("<f", x))[0]


def address(magic, suffix, fallback=False):
    base = b"\0kr.danpung.d.climate" + (b".bridge" if magic == DCB else b"") + b".v2"
    return base + (b"." + BOOT.encode() if fallback else b"") + b"." + suffix.encode()


def peer_entry(fd):
    # connect()를 실행한 서로 다른 앱 PID를 끝까지 유지한다.
    with socket.socket(fileno=fd) as control, socket.socket(socket.AF_UNIX) as peer:
        peer.connect(control.recv(256))
        socket.send_fds(control, [b"1"], [peer.fileno()])
        control.recv(1)


def identity(root, pid, package, parent, start=8001):
    directory = root / str(pid)
    directory.mkdir(exist_ok=True)
    (directory / "cmdline").write_bytes(package.encode() + b"\0argument\0")
    (directory / "status").write_text(f"Name:\tfixture\nPPid:\t{parent}\n")
    # comm에 공백과 닫는 괄호가 있어도 필드 22를 찾아야 한다.
    fields = ["S", str(parent)] + ["0"] * 17 + [str(start)] + ["0"] * 8
    (directory / "stat").write_text(f"{pid} (peer ) app) " + " ".join(fields) + "\n")


class Bridge:
    def __init__(self, sock, *, methods=0xffffffffffffffff, services=0xff):
        self.sock = sock
        self.methods = methods
        self.services = services
        self.calls = []
        self.seat_raw = 2
        self.other_seats = (2, 2, 2)
        self.usm_option = 6
        self.bcan = {}
        self.apply_vr = True
        self.readings = {2: 22, 5: 4, 6: 1, 8: 0, 9: 1, 10: 0, 11: 1,
                         12: 1, 22: 0, 29: 100000}
        self.reply_status = 0
        self.stall_writes = False
        self.apply_writes = True
        self.wrote = threading.Event()
        self.reverse = 0
        self.error = None
        self.send_lock = threading.Lock()
        self.thread = threading.Thread(target=self.serve, daemon=True)

    def send(self, op, payload):
        with self.send_lock:
            self.sock.sendall(frame(DCB, op, payload))

    def start(self):
        self.send(1, struct.pack("<QQ", self.methods, self.services))
        self.sock.settimeout(None)
        self.thread.start()
        return self

    def lsn(self, kind, *words):
        payload = struct.pack("<BHB8i", kind >> 8, kind, len(words),
                              *words, *([0] * (8 - len(words))))
        self.send(0x42, payload)

    def value(self, method, args):
        if method == 0x103:
            return float_word(self.readings.get(args[0], 100000))
        if 0x301 <= method <= 0x304:
            return (self.seat_raw, *self.other_seats)[method - 0x301]
        if 0x305 <= method <= 0x308:
            return (self.usm_option[method - 0x305] if isinstance(self.usm_option, tuple)
                    else self.usm_option)
        # USM 시트 차종의 B-CAN 시트 사양·상태와 VR 운전석·동승석 사양은 0이다(USM이 시트 백엔드를 유지).
        if 0x202 <= method <= 0x209 or method == 0x805:
            return self.bcan.get(method, 0)
        if method == 0x806:
            return self.bcan.get((0x806, args[0]), self.bcan.get(0x806, 0))
        return {0x101: 1, 0x102: 0, 0x106: 0, 0x107: 1, 0x108: 1,
                0x109: 1, 0x10a: 1, 0x10b: 0, 0x10c: 1,
                0x201: 2, 0x401: 1, 0x402: 0, 0x501: 0,
                0x601: self.reverse, 0x701: 0}[method]

    def serve(self):
        try:
            while True:
                op, body = message(self.sock, DCB)
                if op != 0x40:
                    raise ValueError(f"CALL 대신 op={op}")
                call_id, role, service, method, write, argc, *words = CALL.unpack(body)
                assert service == method >> 8
                args = tuple(words[:argc])
                self.calls.append((time.monotonic(), role, method, write, args))
                result, count, value = 0, 0, 0
                if write:
                    self.wrote.set()
                    if self.stall_writes:
                        continue
                    result = self.reply_status
                    if self.apply_writes and result == 0 and method == 0x309:
                        self.seat_raw = args[0]
                    elif self.apply_writes and result == 0 and method in (0x803, 0x804) and self.apply_vr:
                        self.bcan[0x206 + method - 0x803] = args[0]
                    elif self.apply_writes and result == 0 and method == 0x20a:
                        for seat, goal in enumerate(args):
                            if goal != -1:
                                self.bcan[0x206 + seat] = goal
                    elif self.apply_writes and result == 0 and method == 0x20b:
                        for seat, goal in enumerate(args[3:7]):
                            if goal not in (-1, 15):
                                self.bcan[0x206 + seat] = goal
                    elif self.apply_writes and result == 0 and method == 0x104:
                        self.readings[args[0]] = args[1]
                else:
                    count, value = 1, self.value(method, args)
                self.send(0x41, RET.pack(call_id, result, count, value, *([0] * 7)))
        except (EOFError, ConnectionError, OSError):
            pass
        except Exception as error:
            self.error = error


def binder_child(args):
    """app_process 대역. DCore가 exec한 자식의 실제 FD 0/1로 DCB1을 주고받는다."""
    directory = Path(args[0])
    spec = ROOT / "profiles/hyundai/neev/kor/260902/chain-specs/chain.json"
    stock = ":".join(f"/system/framework/{s}.jar" for s in json.loads(spec.read_bytes())["bootclasspath"])
    if os.environ.get("BOOTCLASSPATH") != os.environ.get("EXPECTED_BINDER_BCP", stock):
        raise RuntimeError("app_process 부트 클래스 경로 불일치")
    if (args[1:] != ["--nice-name=DClimateBinder", "kr.danpung.dclimate.DClimateBinderMain"]
            or Path(os.environ["CLASSPATH"]) != directory / "DClimateBinder.jar"
            or not os.path.samestat(os.fstat(0), os.fstat(1)) or not stat.S_ISSOCK(os.fstat(0).st_mode)):
        raise RuntimeError("app_process argv/FD 계약 불일치")
    class Stdio:
        def recv(self, n):
            return os.read(0, n)

        def sendall(self, data):
            sys.stdout.buffer.write(data)
            sys.stdout.buffer.flush()

    root = Path(os.environ["DANPUNG_ROOT"])
    with (root / "child-launches").open("a") as tracking:
        tracking.write(f"{os.getpid()}\n")
    if (root / "no-hello").exists():
        (root / "withheld-hello").touch()
        signal.pause()
    bridge = Bridge(Stdio())
    bridge.stall_writes = (root / "stall-writes").exists()
    bridge.send(1, struct.pack("<QQ", bridge.methods, bridge.services))
    leave = root / "exit-code"
    if leave.exists():
        code = int(leave.read_text())
        leave.unlink()
        raise SystemExit(code)
    bridge.serve()
    if bridge.error:
        raise bridge.error
    (root / f"detached-{os.getpid()}").touch()


class ClimateDaemonTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        sys.path.insert(0, str(ROOT))
        from tests.core.test_dpctl_parity import binaries
        cls.qemu, cls.binary = binaries()

    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="climate-wire-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.proc = self.root / "proc"
        self.ctrl = self.root / "data/nemesis/danpung-control"
        self.apps = self.root / "data/system/packages.list"
        self.seed = self.root / f"data/data/{CP}/files/danpung-cpc.detected"
        self.cache = self.ctrl / "d_climate.detected"
        self.addrfile = self.ctrl / "d_climate.addr"
        self.tasks = self.root / "dev/cpuctl/apps/tasks"
        self.props = self.root / "props"
        boot = self.proc / "sys/kernel/random/boot_id"
        for directory in [boot.parent, self.ctrl, self.apps.parent, self.props,
                          self.seed.parent, self.tasks.parent]:
            directory.mkdir(parents=True)
        boot.write_text(BOOT + "\n")
        self.tasks.touch()
        uid = os.getuid()
        self.packages = f"{CP} {uid} 0 /data/data/{CP} platform\n{AA} {uid} 0 /data/data/{AA} platform\n"
        self.apps.write_text(self.packages)
        identity(self.proc, os.getpid(), "zygote", 1)
        self.suffix = uuid.uuid4().hex[:12]
        self.env = dict(os.environ, DANPUNG_ROOT=str(self.root), DANPUNG_PROC_ROOT=str(self.proc),
                        DANPUNG_PACKAGES_LIST=str(self.apps), DANPUNG_PROP_MOCK_DIR=str(self.props),
                        DANPUNG_CLIMATE_SOCKET_SUFFIX=self.suffix)
        for key, value in {"ro.product.locale.region": "KR", "persist.danpung.aa.seat_c": "18",
                           "ro.build.product": "TEST", "ro.mobis.targetdir": "neev_kr",
                           "ro.build.version.incremental": "TEST"}.items():
            (self.props / key).write_text(value)
        self.fallback = False
        self.stderr = None
        self.counter = 0

    def launch(self):
        self.started = time.monotonic()
        self.daemon = subprocess.Popen([self.qemu, self.binary, "climate"], env=self.env, stderr=self.stderr)
        self.addCleanup(self.stop_daemon, self.daemon)
        while True:
            with socket.socket(socket.AF_UNIX) as sock:
                if sock.connect_ex(address(DCL, self.suffix, self.fallback)) == 0 and (
                        not self.fallback or self.addrfile.exists()):
                    break
            self.assertIsNone(self.daemon.poll(), "DClimate 기동 실패")
            self.assertLess(time.monotonic() - self.started, 3)
            time.sleep(.005)

    def wait_end(self, daemon):
        """종료 신호를 받으면 1초 안에 끝나야 한다. 상태 파일을 쓰는 동안만 그 쓰기가 끝날 때까지 더 기다린다."""
        begun = busy = time.monotonic()
        while True:
            try:
                return daemon.wait(timeout=.05)
            except subprocess.TimeoutExpired:
                now = time.monotonic()
                if any(self.ctrl.glob("*.tmp")):
                    busy = now
                if now - busy > 1 or now - begun > DISK_LIMIT:
                    raise

    def stop_daemon(self, daemon):
        if daemon.poll() is None:
            daemon.terminate()
            try:
                self.wait_end(daemon)
            except subprocess.TimeoutExpired:
                daemon.kill()
                daemon.wait()
                self.fail("SIGTERM 종료 시간 초과")
        self.assertEqual(daemon.returncode, 0)

    def peer(self, magic, package, ppid=None):
        control, child = socket.socketpair()
        self.addCleanup(control.close)
        with child:
            process = subprocess.Popen([sys.executable, "-I", "-B", __file__,
                                        "--peer", str(child.fileno())], pass_fds=(child.fileno(),))
        def stop():
            control.close()
            process.wait(timeout=2)
        self.addCleanup(stop)
        identity(self.proc, process.pid, package, os.getpid() if ppid is None else ppid)
        control.settimeout(2)
        control.sendall(address(magic, self.suffix, self.fallback))
        data, fds, _, _ = socket.recv_fds(control, 1, 1)
        self.assertEqual(data, b"1")
        sock = socket.socket(fileno=fds[0])
        self.addCleanup(sock.close)
        sock.settimeout(2)
        return sock, process.pid

    def hello(self, sock, role):
        sock.sendall(frame(DCL, 1, struct.pack("<BIQ", role, 2, BUILD_HASH)))
        op, body = message(sock, DCL)
        self.assertEqual(op, 2)
        return HELLO_OK.unpack(body)

    def client(self, role=1):
        sock, _ = self.peer(DCL, AA if role == 1 else CP)
        self.hello(sock, role)
        return sock

    def bridge(self, configure=None, **kwargs):
        sock, pid = self.peer(DCB, CP)
        bridge = Bridge(sock, **kwargs)
        if configure:
            configure(bridge)  # HELLO 직후 사양 조회보다 먼저 모의 차량 값을 정한다.
        bridge.start()
        def finish():
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            bridge.thread.join(1)
            self.assertIsNone(bridge.error)
        self.addCleanup(finish)
        return bridge, pid

    def req(self, sock, op=0, expected=0, deadline=600):
        self.counter += 1
        sock.sendall(frame(DCL, 0x10, REQ.pack(self.counter, op, expected, deadline)))
        code, body = message(sock, DCL)
        self.assertEqual(code, 0x11)
        ident, why, *words = REP.unpack(body)
        self.assertEqual(ident, self.counter)
        return why, words

    def state(self, sock, predicate):
        end = time.monotonic() + 2
        while True:
            why, words = self.req(sock)
            if why == 0 and predicate(words):
                return words
            self.assertLess(time.monotonic(), end, (why, words))
            time.sleep(.01)

    def denied(self, sock, payload):
        try:
            sock.sendall(payload)
            self.assertEqual(sock.recv(1), b"", "신원 불일치에 응답 바이트가 전송됨")
        except (ConnectionResetError, BrokenPipeError):
            pass

    def until(self, check, timeout=5):
        end = time.monotonic() + timeout
        while True:
            value = check()
            if value:
                return value
            self.assertLess(time.monotonic(), end, getattr(check, "__name__", "timeout"))
            time.sleep(.015)

    def saved(self, path, pattern):
        """DCore는 답을 보낸 뒤 다른 스레드에서 상태 파일을 쓴다. 내용이 pattern과 맞을 때까지 기다린다."""
        end = time.monotonic() + DISK_LIMIT
        while True:
            text = path.read_text() if path.is_file() else ""
            if re.search(pattern, text) or time.monotonic() >= end:
                self.assertRegex(text, pattern, path.name)
                return text
            time.sleep(.015)

    def private_runtime(self, status="wrapper=1 safe=0", manager=None, *, launch=True):
        policy = self.root / "wrapper-status"
        policy.write_text(status + "\n")
        commands = {
            "system/xbin/nemesis": manager or (
                '#!/bin/sh\n[ "$*" = "livepatch status" ] || exit 1\ncat "$DANPUNG_ROOT/wrapper-status"\n'),
            "system/bin/app_process": "#!/bin/sh\nexec " + shlex.join(
                [sys.executable, "-I", "-B", str(Path(__file__).resolve()), "--binder-child"]) + ' "$@"\n',
        }
        for name, content in commands.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
            path.chmod(0o755)
        jar = self.root / "data/nemesis/apps/danpung/dp-manager/DClimateBinder.jar"
        jar.parent.mkdir(parents=True)
        jar.parent.chmod(0o755)
        jar.touch()
        jar.chmod(0o644)
        self.env["BOOTCLASSPATH"] = self.env.get("EXPECTED_BINDER_BCP", "")
        if launch:
            self.launch()
        return policy

    def test_primary_guidance_is_independent_of_dev_and_stops_with_the_vehicle(self):
        # Only exercise the listener. This process is not a projection owner.
        target = b"\0danpung.tbt.primary.v1." + self.suffix.encode()

        def listening():
            with socket.socket(socket.AF_UNIX) as sock:
                sock.settimeout(1)
                return sock.connect_ex(target) == 0

        product = self.props / "ro.build.product"
        product.write_text("NEEV.KOR.0000.V040.001.261103")
        self.assertFalse((self.ctrl / "dev.mode").exists())
        self.private_runtime()
        self.until(listening)
        (self.ctrl / "DTbt.off").touch()
        self.until(lambda: not listening())
        (self.ctrl / "DTbt.off").unlink()
        self.until(listening)
        (self.props / "sys.danpung.accstop").write_text("1")
        self.until(lambda: not listening())
        self.assertIsNone(self.daemon.poll())

    def test_primary_guidance_requires_a_verified_model_even_in_dev(self):
        (self.props / "ro.build.product").write_text("NEEV.KOR.0000.V040.001.261103")
        (self.props / "ro.mobis.targetdir").write_text("ax1_kr")
        (self.ctrl / "dev.mode").write_text("v=1 build=fixture\n")
        self.private_runtime()
        self.until(lambda: (self.root / "child-launches").exists())
        for _ in range(8):
            with socket.socket(socket.AF_UNIX) as sock:
                self.assertNotEqual(sock.connect_ex(b"\0danpung.tbt.primary.v1." + self.suffix.encode()), 0)
            time.sleep(.1)
        self.assertIsNone(self.daemon.poll())

    def test_private_child_serves_both_roles_and_recovers_without_dipo(self):
        # DiPO 없이 AA가 먼저 붙고, 응답이 멈춘 자식이 교체되면 같은 AA 연결에서 쓰기를 완료한다.
        stalled = self.root / "stall-writes"
        stalled.touch()
        self.env["EXPECTED_BINDER_BCP"] = "/fixture/inherited/boot.jar"
        self.private_runtime()
        aa = self.client(1)
        self.state(aa, lambda w: w[23] & 0x100 and w[3] == 0)
        launches = self.root / "child-launches"
        first = int(launches.read_text())
        status_file = self.ctrl / "d_climate.bridge"
        self.saved(status_file, "stage=hello")
        self.assertEqual(stat.S_IMODE(status_file.stat().st_mode), 0o600)
        self.assertEqual((self.props / "sys.danpung.d.climate").read_text().strip(), "dcore")
        with socket.socket(socket.AF_UNIX) as outsider:
            self.assertNotEqual(outsider.connect_ex(address(DCB, self.suffix)), 0)
        stalled.unlink()
        self.assertIn(self.req(aa, 23, 1)[0], (5, 9))
        self.until(lambda: len(launches.read_text().splitlines()) == 2)
        self.assertFalse(Path(f"/proc/{first}").exists())
        self.state(aa, lambda w: w[23] & 0x100 and w[3] == 0)
        self.assertEqual(self.req(aa, 23, 1)[0], 0)
        readback = time.monotonic() + .2
        cp = self.client(2)
        self.state(cp, lambda w: w[3] == 1 and time.monotonic() >= readback)
        self.assertEqual(self.req(cp, 23, (1 << 8) | 2)[0], 0)
        self.state(aa, lambda w: w[3] == 2)
        self.assertEqual(len(launches.read_text().splitlines()), 2)
        second = int(launches.read_text().splitlines()[1])
        self.stop_daemon(self.daemon)
        self.assertFalse(Path(f"/proc/{second}").exists())
        self.assertTrue((self.root / f"detached-{second}").is_file())
        self.assertEqual((self.props / "sys.danpung.d.climate").read_text().strip(), "off")

    def test_private_child_obeys_live_safemode_and_killswitch(self):
        policy = self.private_runtime("wrapper=1 safe=1")
        aa = self.client()
        launches = self.root / "child-launches"
        prop = self.props / "sys.danpung.d.climate"
        self.until(lambda: prop.is_file() and prop.read_text().strip() == "off")
        self.assertFalse(launches.exists())
        self.assertEqual(self.req(aa)[0], 9)
        policy.write_text("wrapper=1 safe=0\n")
        self.until(lambda: launches.is_file())
        self.state(aa, lambda w: w[23] & 0x100)
        first = int(launches.read_text())
        policy.write_text("wrapper=1 safe=1\n")
        self.until(lambda: prop.read_text().strip() == "off" and not Path(f"/proc/{first}").exists())
        self.assertTrue((self.root / f"detached-{first}").is_file())
        self.assertEqual(self.req(aa)[0], 9)
        kill = self.ctrl / "DClimate.off"
        kill.touch()
        policy.write_text("wrapper=1 safe=0\n")
        time.sleep(.6)
        self.assertEqual(len(launches.read_text().splitlines()), 1)
        kill.unlink()
        self.until(lambda: len(launches.read_text().splitlines()) == 2)
        self.state(aa, lambda w: w[23] & 0x100)
        kill.touch()
        self.until(lambda: prop.read_text().strip() == "off")
        self.assertEqual(self.req(aa)[0], 9)

    def test_confirmed_power_off_parks_live_bridge_and_requires_fresh_hello(self):
        self.private_runtime()
        aa, cp = self.client(1), self.client(2)
        self.state(aa, lambda w: w[23] & 0x100 and w[3] == 0)
        launches = self.root / "child-launches"
        old = int(launches.read_text())
        stop = self.props / "sys.danpung.accstop"
        active = self.props / "sys.danpung.d.climate"
        stop.write_text("1")
        self.until(lambda: active.read_text().strip() == "off"
                   and not Path(f"/proc/{old}").exists())
        self.assertTrue((self.root / f"detached-{old}").is_file())
        for sock in (aa, cp):
            self.assertEqual(self.req(sock)[0], 9)
            self.assertEqual(self.req(sock, 23, 1)[0], 9)
        time.sleep(.65)
        self.assertEqual(len(launches.read_text().splitlines()), 1)
        stop.write_text("0")
        self.until(lambda: len(launches.read_text().splitlines()) == 2)
        for sock in (aa, cp):
            self.state(sock, lambda w: w[23] & 0x100 and w[3] == 0)
        self.assertEqual(self.req(cp, 23, 1)[0], 0)
        self.state(aa, lambda w: w[3] == 1)

    def test_private_child_missing_hello_is_reaped(self):
        blocked = self.root / "no-hello"
        blocked.touch()
        self.private_runtime()
        aa = self.client()
        launches = self.root / "child-launches"
        self.until(lambda: launches.is_file())
        first = int(launches.read_text())
        self.assertEqual(self.req(aa)[0], 9)
        # 첫 자식이 HELLO 대기에 진입한 후 다음 자식만 정상 동작시킨다.
        self.until(lambda: (self.root / "withheld-hello").is_file())
        blocked.unlink()
        self.until(lambda: len(launches.read_text().splitlines()) == 2, timeout=14)
        self.assertFalse(Path(f"/proc/{first}").exists())
        self.state(aa, lambda w: w[23] & 0x100)
        # HELLO를 10초 기다린 뒤 끊었고 자식이 스스로 끝나지 않아 SIGTERM을 보냈다.
        self.saved(self.ctrl / "d_climate.exit",
                   r"\Av=1 side=dcore stage=exit why=1 code=-1 sig=15 killed=1 life=(9\d{3}|1\d{4}) up=\d+ n=1\n\Z")

    def test_active_child_survives_status_timeout_until_explicit_safemode(self):
        policy = self.private_runtime(manager="""#!/bin/sh
[ "$*" = "livepatch status" ] || exit 1
IFS= read -r status < "$DANPUNG_ROOT/wrapper-status" || exit 1
case "$status" in
    timeout) echo "$$" > "$DANPUNG_ROOT/slow-status-pid"; exec sleep 30 ;;
    'wrapper=1 safe=1') touch "$DANPUNG_ROOT/safe-reported" ;;
esac
echo "$status"
""")
        aa = self.client()
        self.state(aa, lambda w: w[23] & 0x100)
        launches = self.root / "child-launches"
        binder = Path("/proc") / str(int(launches.read_text()))
        prop = self.props / "sys.danpung.d.climate"
        policy.write_text("timeout\n")
        marker = self.root / "slow-status-pid"
        status_pid = self.until(lambda: marker.is_file() and marker.read_text().strip())
        # 30초 sleep이 회수될 때까지 기다려 상태 조회 기한을 실제로 넘긴다.
        self.until(lambda: not (Path("/proc") / status_pid).exists(), timeout=3)
        self.assertTrue(binder.is_dir())
        self.assertEqual(launches.read_text().splitlines(), [binder.name])
        self.assertEqual(prop.read_text().strip(), "dcore")
        why, words = self.req(aa)
        self.assertEqual(why, 0)
        self.assertTrue(words[23] & 0x100)

        policy.write_text("wrapper=1 safe=1\n")
        self.until((self.root / "safe-reported").is_file)
        self.until(lambda: prop.read_text().strip() == "off" and not binder.exists(), timeout=1)
        self.assertEqual(self.req(aa)[0], 9)
        self.assertEqual(launches.read_text().splitlines(), [binder.name])

    def test_private_child_rejects_untrusted_jar_and_parent(self):
        self.private_runtime(launch=False)
        jar = self.root / "data/nemesis/apps/danpung/dp-manager/DClimateBinder.jar"
        launches = self.root / "child-launches"
        status = self.ctrl / "d_climate.bridge"
        cases = [(jar, 0o664, os.geteuid()), (jar.parent, 0o757, os.geteuid())]
        if os.geteuid() == 0:
            cases.extend([(jar, 0o644, 1), (jar.parent, 0o755, 1)])
        for path, mode, uid in cases:
            with self.subTest(path=path.name, mode=oct(mode), uid=uid):
                trusted = path.stat()
                if uid != trusted.st_uid:
                    os.chown(path, uid, -1)
                path.chmod(mode)
                self.launch()
                try:
                    self.until(lambda: status.is_file() and "stage=retry" in status.read_text())
                    self.assertFalse(launches.exists())
                finally:
                    self.stop_daemon(self.daemon)
                    if uid != trusted.st_uid:
                        os.chown(path, trusted.st_uid, -1)
                    path.chmod(stat.S_IMODE(trusted.st_mode))
        self.launch()
        self.state(self.client(), lambda w: w[23] & 0x100)
        self.assertEqual(len(launches.read_text().splitlines()), 1)

    def test_unresponsive_wrapper_status_keeps_dcl1_responsive(self):
        self.private_runtime(manager='#!/bin/sh\necho "$$" > "$DANPUNG_ROOT/status-pid"\nexec sleep 30\n')
        marker = self.root / "status-pid"
        self.until(lambda: marker.is_file() and marker.read_text().strip())
        pid = int(marker.read_text())
        aa = self.client()
        self.assertEqual(self.req(aa)[0], 9)
        self.assertFalse((self.root / "child-launches").exists())
        prop = self.props / "sys.danpung.d.climate"
        self.assertFalse(prop.exists(), "첫 상태 판정 대기 중 공조 속성이 게시됨")
        self.until(lambda: not Path(f"/proc/{pid}").exists(), timeout=3)
        self.assertFalse(prop.exists(), "첫 조회 시간 초과가 확정 상태로 게시됨")
        self.stop_daemon(self.daemon)

    def test_wrapperinit_lineage_and_orphan(self):
        self.launch()
        shell_pid = 20202020
        identity(self.proc, shell_pid, "/system/bin/sh", os.getpid())
        for role, package in ((1, AA), (2, CP)):
            peer, _ = self.peer(DCL, package, shell_pid)
            self.hello(peer, role)
        orphan, pid = self.peer(DCL, CP, 1)
        self.denied(orphan, frame(DCL, 1, struct.pack("<BIQ", 2, 2, BUILD_HASH)))
        image = self.root / "system/bin/app_process"
        image.parent.mkdir(parents=True)
        image.touch()
        (self.props / ("wrap." + CP)).write_text("/system/bin/sh")
        real = image.with_name("app_process.real")
        real.touch()
        for binary in (image, real):
            binary.chmod(0o755)
            orphan, pid = self.peer(DCL, CP, 1)
            (self.proc / str(pid) / "exe").symlink_to(binary)
            self.hello(orphan, 2)
        imposter = image.with_name("other")
        imposter.touch()
        orphan, pid = self.peer(DCL, CP, 1)
        (self.proc / str(pid) / "exe").symlink_to(imposter)
        self.denied(orphan, frame(DCL, 1, struct.pack("<BIQ", 2, 2, BUILD_HASH)))
        real.chmod(0o777)
        orphan, pid = self.peer(DCL, CP, 1)
        (self.proc / str(pid) / "exe").symlink_to(real)
        self.denied(orphan, frame(DCL, 1, struct.pack("<BIQ", 2, 2, BUILD_HASH)))

    def test_listener_recovers_cold_seat_backend(self):
        def cold(bridge):
            bridge.usm_option = 0
            bridge.seat_raw = 0
            bridge.other_seats = (0, 0, 0)
        self.launch()
        bridge, _ = self.bridge(configure=cold)
        probe = self.ctrl / "d_climate.probe"
        self.until(lambda: probe.is_file() and "backend=none" in probe.read_text()
                   and any(c[2] == 0x806 for c in bridge.calls))
        bridge.bcan.update({0x202: 2, 0x206: 2})
        bridge.lsn(0x204, 2)
        self.until(lambda: "backend=bcm_vr" in probe.read_text(), timeout=4)
        self.assertLess(time.monotonic() - self.started, 12)

    def test_roles_and_starttime(self):
        self.launch()
        for package, role, parent, bad_uid in [
                (AA, 1, os.getpid(), True), (AA + ".other", 1, os.getpid(), False),
                (AA, 2, os.getpid(), False), (AA, 1, 77, False)]:
            with self.subTest(package=package, role=role, parent=parent, bad_uid=bad_uid):
                if bad_uid:
                    self.apps.write_text(self.packages.replace(f"{AA} {os.getuid()} ", f"{AA} {os.getuid()+1} "))
                sock, _ = self.peer(DCL, package, parent)
                self.denied(sock, frame(DCL, 1, struct.pack("<BIQ", role, 2, BUILD_HASH)))
                self.apps.write_text(self.packages)
        for role, package in ((1, AA), (2, CP)):
            stale, _ = self.peer(DCL, package)
            self.denied(stale, frame(DCL, 1, struct.pack("<BIQ", role, 2, BUILD_HASH ^ 1)))
        wrong, _ = self.peer(DCB, AA)
        self.denied(wrong, frame(DCB, 1, struct.pack("<QQ", 0xffffffffffffffff, 0xff)))
        sock, pid = self.peer(DCL, AA)
        self.hello(sock, 1)
        identity(self.proc, pid, AA, os.getpid(), start=8002)
        self.denied(sock, frame(DCL, 0x10, REQ.pack(1, 0, 0, 600)))
        # DCB1 HELLO 이후 시작 시각이 변한 RET·LSN도 거부한다.
        for opcode in (0x41, 0x42):
            bridge, pid = self.peer(DCB, CP)
            bridge.sendall(frame(DCB, 1, struct.pack("<QQ", 0xffffffffffffffff, 0xff)))
            _, payload = message(bridge, DCB)
            call_id = CALL.unpack(payload)[0]
            identity(self.proc, pid, CP, os.getpid(), start=8003)
            packet = (RET.pack(call_id, 0, 1, *([0] * 8)) if opcode == 0x41
                      else struct.pack("<BHB8i", 1, 0x103, 1, *([0] * 8)))
            self.denied(bridge, frame(DCB, opcode, packet))
        self.assertEqual(self.req(self.client(2))[0], 9)

    def test_address_pair_and_stop(self):
        for occupied in (DCB, DCL):
            with self.subTest(occupied=occupied), socket.socket(socket.AF_UNIX) as owner:
                owner.bind(address(occupied, self.suffix))
                owner.listen()
                self.fallback = True
                self.launch()
                self.assertEqual(self.addrfile.read_bytes(), f"v=1 boot={BOOT} mode=boot_id\n".encode())
                self.assertEqual(stat.S_IMODE(self.addrfile.stat().st_mode), 0o644)
                sock = self.client()
                bridge, _ = self.bridge()
                self.state(sock, lambda w: w[23] > 0)
                self.daemon.send_signal(signal.SIGINT)
                self.assertEqual(self.wait_end(self.daemon), 0)
                self.assertEqual(sock.recv(1), b"")
                self.assertFalse(self.addrfile.exists())
        self.fallback = False
        self.addrfile.write_text("stale\n")
        self.launch()
        # listen() 직후에도 connect가 성공한다. 실제 HELLO 응답까지 받은 뒤 기동 결과를 읽는다.
        self.client()
        self.assertFalse(self.addrfile.exists())
        self.assertEqual(Path(f"/proc/{self.daemon.pid}/comm").read_text().strip(), "DClimate")
        self.assertEqual(self.tasks.read_text().strip(), str(self.daemon.pid))
        self.assertEqual(os.getpriority(os.PRIO_PROCESS, self.daemon.pid), 0)
        # fdinfo의 실제 O_NONBLOCK/O_CLOEXEC를 검사한다.
        sockets = []
        descriptor_dir = Path(f"/proc/{self.daemon.pid}/fd")
        for fd in descriptor_dir.iterdir():
            try:
                is_socket = os.readlink(fd).startswith("socket:")
            except FileNotFoundError:
                continue
            if is_socket:
                info = (descriptor_dir.parent / "fdinfo" / fd.name).read_text()
                flags = int(next(l.split()[1] for l in info.splitlines() if l.startswith("flags:")), 8)
                sockets.append(flags)
        self.assertGreaterEqual(len(sockets), 3)
        self.assertTrue(all(f & os.O_NONBLOCK and f & os.O_CLOEXEC for f in sockets))

    def test_a_slow_stop_is_accepted_only_while_a_state_file_is_written(self):
        """차에서는 감독자가 종료 신호 75 ms 뒤에 강제로 끝낸다. 쓰기와 관계없이 늦게 끝나는 DCore를 놓치면 안 된다."""
        def stop():
            program = ("import signal, sys, time\n"
                       "signal.signal(signal.SIGTERM, lambda *_: (time.sleep(2), sys.exit()))\n"
                       "print(flush=True)\nsignal.pause()")
            with subprocess.Popen([sys.executable, "-I", "-c", program], stdout=subprocess.PIPE) as slow:
                slow.stdout.readline()
                self.stop_daemon(slow)
        with self.assertRaisesRegex(self.failureException, "SIGTERM 종료 시간 초과"):
            stop()
        (self.ctrl / "d_climate.txring.tmp").touch()
        stop()

    def test_idle_peer_uses_no_periodic_oem_reads_and_resumes_fresh(self):
        self.launch()
        bridge, _ = self.bridge()
        self.until(lambda: any(c[2] == 0x304 for c in bridge.calls))
        aa, cp = self.client(1), self.client(2)
        cp.sendall(frame(DCL, 0x20, struct.pack("<I", 0xffffffff)))
        time.sleep(.35)
        before = len(bridge.calls)
        time.sleep(2.6)
        self.assertEqual(len(bridge.calls), before, "HELLO and SUB are not a projection")
        bridge.readings[5] = 7
        why, words = self.req(aa)
        self.assertEqual((why, words[2]), (0, 6), "first READ after idle must refresh the fan")
        self.assertFalse(any(c[3] for c in bridge.calls))
        # Open peer sockets, including a subscriber, must become quiet after the last READ.
        time.sleep(2.3)
        before = len(bridge.calls)
        time.sleep(1.4)
        self.assertEqual(len(bridge.calls), before)
        bridge.readings[5] = 3
        self.assertEqual(self.req(aa)[1][2], 2)
        self.assertFalse(any(c[3] for c in bridge.calls))

    def test_cold_probes_and_cache_ownership(self):
        seed = (b"v=2\nscope=TEST|neev_kr|TEST\ndetected=32768\nsteps=1\nsteps_known=1\n"
                b"seat_opts=2,-1,-1,-1\nsteer_opt=0\n")
        self.seed.write_bytes(seed)
        self.seed.chmod(0o400)
        seed_stat = self.seed.stat()
        self.launch()
        # HELLO 이전에 루트 캐시가 생성되는 것을 확인하여 Java 시드 판독과
        # 이후의 라이브 탐지 결과를 독립적으로 관찰한다.
        end = time.monotonic() + 2
        while not self.cache.is_file():
            self.assertLess(time.monotonic(), end)
            time.sleep(.005)
        self.assertEqual(self.cache.read_bytes(), seed)
        bridge, _ = self.bridge()
        end = time.monotonic() + 2
        while not any(c[2] == 0x304 for c in bridge.calls):
            self.assertLess(time.monotonic(), end)
            time.sleep(.005)
        def ticks():
            fields = Path(f"/proc/{self.daemon.pid}/stat").read_text().rsplit(") ", 1)[1].split()
            return sum(map(int, fields[11:13]))
        time.sleep(.15)
        calls, cpu = len(bridge.calls), ticks()
        time.sleep(.5)
        self.assertEqual(len(bridge.calls), calls)
        self.assertLessEqual(ticks() - cpu, 1)
        sock = self.client(2)
        self.state(sock, lambda w: w[23] & 0x100)
        # usm 초기 장착 옵션 판독의 첫째 메서드는 라운드당 한 번이다.
        end = time.monotonic() + 28
        while len([c for c in bridge.calls if c[2] == 0x305]) < 3:
            self.assertLess(time.monotonic(), end)
            # A live projection renews its read demand. A parked socket alone must not.
            self.assertEqual(self.req(sock)[0], 0)
            time.sleep(.08)
        times = [c[0] for c in bridge.calls if c[2] == 0x305]
        self.assertEqual(len(times), 3)
        for observed, planned in zip(times[1:], (12, 25)):
            self.assertAlmostEqual(observed - times[0], planned, delta=1.2)
        self.assertTrue(self.cache.is_file())
        self.assertEqual(stat.S_IMODE(self.cache.stat().st_mode), 0o600)
        self.assertEqual(self.seed.read_bytes(), seed)
        for key in ("st_uid", "st_ino", "st_mode", "st_mtime_ns"):
            self.assertEqual(getattr(seed_stat, key), getattr(self.seed.stat(), key))
        print("장착 재탐색 간격(초)", [round(t-times[0], 3) for t in times], flush=True)

    def test_single_zone_and_seat_policy(self):
        (self.props / "persist.sys.climate.variant").write_text("0")
        self.launch()
        bridge, _ = self.bridge()
        sock = self.client()
        words = self.state(sock, lambda w: w[23] & 0x100 and w[3] == 0)
        # A confirmed single-zone cabin must not advertise CP passenger HVAC
        # groups 532/566 or SYNC 537. Passenger seat controls are independent.
        cp, _ = self.peer(DCL, CP)
        _, caps, *cp_words = self.hello(cp, 2)
        self.assertEqual(caps & ((1 << 4) | (1 << 6) | (1 << 10)), 0)
        self.assertEqual(caps & (1 << 16), 1 << 16)
        self.assertEqual([cp_words[i] for i in (8, 14, 15)], [-1, -1, -1])
        self.assertEqual(words[22], -9999)
        self.assertFalse(words[17] & (1 << 16))
        self.assertEqual(self.req(sock, 16, 0)[1][0], 2)
        self.assertFalse(any(c[3] for c in bridge.calls))
        # 동일 좌석의 스마트 순환을 냉간·온간에서 독립적으로 관찰한다.
        for outside, raw in [(10, 6), (26, 3)]:
            bridge.seat_raw = 2
            bridge.lsn(0x204, 2)
            bridge.lsn(0x102, float_word(outside), 0xffff, float_word(outside * 1.8 + 32), 0xffff)
            self.state(sock, lambda w: w[22] == outside*2 and w[3] == 0 and w[18] == 0)
            before = len(bridge.calls)
            why, words = self.req(sock, 5, 0)
            self.assertEqual(why, 0, words)
            self.assertEqual([(c[2], c[4]) for c in bridge.calls[before:] if c[3]], [(0x309, (raw,))])
            issued = next(c[0] for c in bridge.calls[before:] if c[3])
            # 낙관적 표시가 끝난 뒤 USM에서 실제로 같은 단계가 되읽혔는지 검증한다.
            self.state(sock, lambda w: w[18 if raw == 3 else 3] == 1
                       and time.monotonic() >= issued + .1
                       and any(c[0] > issued and c[2] == 0x301 for c in bridge.calls[before:]))

    def test_confirm_once_lock_and_delayed_bridge(self):
        self.launch()
        bridge, _ = self.bridge()
        aa, cp = self.client(), self.client(2)
        self.state(aa, lambda w: w[23] & 0x100 and w[3] == 0)
        bridge.reply_status = 1
        why, words = self.req(aa, 23, 1)
        self.assertEqual((why, words[7]), (7, 0))
        # 브리지가 쓰기 응답을 지연하는 동안 다른 연결의 PING을 처리한다.
        bridge.reply_status = 0
        bridge.stall_writes = True
        bridge.wrote.clear()
        request_id = 0xbaa
        start = time.monotonic()
        aa.sendall(frame(DCL, 0x10, REQ.pack(request_id, 23, 1, 600)))
        self.assertTrue(bridge.wrote.wait(.5))
        ping_start = time.monotonic()
        cp.sendall(frame(DCL, 0x30, struct.pack("<I", 0x9981)))
        self.assertEqual(message(cp, DCL), (0x31, struct.pack("<I", 0x9981)))
        latency = time.monotonic() - ping_start
        self.assertLess(latency, .15)
        op, body = message(aa, DCL)
        elapsed = time.monotonic() - start
        self.assertEqual(op, 0x11)
        self.assertIn(REP.unpack(body)[:2], [(request_id, 5), (request_id, 9)])
        self.assertLessEqual(elapsed, .6)
        self.assertEqual(len([c for c in bridge.calls if c[3]]), 2)
        print(f"브리지 응답 지연 {elapsed*1000:.2f} ms · 병행 PING {latency*1000:.2f} ms", flush=True)

    def test_bcm_heating_replay_reaches_aa_and_cp_without_write(self):
        self.launch()
        bridge, _ = self.bridge()
        aa, cp = self.client(1), self.client(2)
        rear, operable, wheel, steps = 16, 17, 24, 25
        for sock in (aa, cp):
            cold = self.state(sock, lambda w: w[steps] == 2)
            self.assertEqual((cold[wheel], cold[rear], cold[operable] & (1 << 18)), (-1, -1, 0))
        # One BCM event feeds both connected clients. A confirmed zero must
        # survive the same path as a nonzero level, including a partial reply.
        for level, defog in ((0, -1), (0, 1), (2, 0), (0, 0)):
            bridge.lsn(0x201, level, defog)
            for sock in (aa, cp):
                values = self.state(sock, lambda w: (w[wheel], w[rear]) == (level, defog))
                self.assertEqual(values[steps], 2)
                self.assertEqual(bool(values[operable] & (1 << 18)), defog >= 0)
        self.assertFalse(bridge.wrote.is_set())

    def test_panel_feedback_uses_shipping_method_mask_and_refreshes_both_roles(self):
        # All nine V039/V040 IVRService interfaces lack the optional getVRStatus RPC.
        self.launch()
        bridge, _ = self.bridge(methods=(1 << 45) - 1)
        clients = [self.client(role) for role in (1, 2)]
        for sock in clients:
            self.state(sock, lambda w: w[2] == 3 and w[13] == 1)
        bridge.readings.update({5: 6, 6: 3, 8: 1, 9: 0, 11: 2})
        start = len(bridge.calls)
        bridge.lsn(0x103, 5)
        bridge.lsn(0x104, 2)
        bridge.lsn(0x105, 1, 1, 0, 2, 0, 0)
        for sock in clients:
            self.state(sock, lambda w: (w[2], w[13], w[9], w[10], w[12]) == (5, 3, 0, 1, 0))
        self.assertTrue({5, 6}.issubset({c[4][0] for c in bridge.calls[start:] if c[2] == 0x103}))
        self.assertFalse(any(c[3] or c[2] == 0x806 for c in bridge.calls))

    def test_panel_fan_and_mode_survive_delayed_vr_feedback_for_both_roles(self):
        self.launch()
        bridge, _ = self.bridge(methods=(1 << 45) - 1)
        clients = [self.client(role) for role in (1, 2)]
        hvac_on = (1 << 28) | (1 << 29)
        for sock in clients:
            self.state(sock, lambda w: w[7] == 1 and w[17] & hvac_on == hvac_on
                       and (w[2], w[13]) == (3, 1))

        # Bridge.calls records a request before it sends the answer. Wait for
        # both stale replies to leave the single bridge worker before reading.
        sent = set()
        replied = threading.Event()
        send = bridge.send

        def track_reply(op, payload):
            send(op, payload)
            if op == 0x41:
                at, _, method, _, args = bridge.calls[-1]
                if at >= start and method == 0x103 and args in ((5,), (6,)):
                    sent.add(args[0])
                    if sent == {5, 6}:
                        replied.set()

        start = time.monotonic()
        bridge.send = track_reply
        # Keep the previous VR values for over 200 ms. A second real panel
        # change must still take effect immediately, even in the opposite direction.
        for old, new in [((4, 1), (6, 3)), ((6, 3), (4, 1))]:
            bridge.readings.update({5: old[0], 6: old[1]})
            sent.clear()
            replied.clear()
            start = time.monotonic()
            bridge.lsn(0x103, new[0])
            bridge.lsn(0x104, new[1])
            self.assertTrue(replied.wait(.2), "missing fan or mode readback")
            for offset in (.025, .140):
                time.sleep(max(0, start + offset - time.monotonic()))
                for sock in clients:
                    why, words = self.req(sock)
                    self.assertEqual((why, words[2], words[13]), (0, new[0] - 1, new[1]))
                    self.assertLess(time.monotonic() - start, .2)
            time.sleep(max(0, start + .210 - time.monotonic()))
        self.assertFalse(bridge.wrote.is_set())

    def test_unsolicited_events_coalesce_for_both_roles(self):
        self.launch()
        bridge, _ = self.bridge()
        monitor = self.client()
        self.state(monitor, lambda w: w[7] == 1 and w[3] == 0)
        clients = [self.client(role) for role in (1, 2)]
        for sock in clients:
            sock.sendall(frame(DCL, 0x20, struct.pack("<I", 0xffffffff)))
            sock.sendall(frame(DCL, 0x30, struct.pack("<I", 123)))
            self.assertEqual(message(sock, DCL), (0x31, struct.pack("<I", 123)))
        # 20개 외기 변화가 100ms 이내에 들어와도 마지막 상태를 양쪽에 전달한다.
        for celsius in range(20):
            bridge.lsn(0x102, float_word(celsius), 0xffff, float_word(32 + celsius*1.8), 0xffff)
        streams = []
        for sock in clients:
            events = []
            while not events or events[-1][2 + 22] != 38:
                op, body = message(sock, DCL)
                self.assertEqual(op, 0x21)
                events.append(HELLO_OK.unpack(body))
                self.assertLessEqual(len(events), 2)
            streams.append(events)
        self.assertEqual([e[0] for e in streams[0]], [e[0] for e in streams[1]])
        bridge.lsn(0x102, float_word(19), 0xffff, float_word(66.2), 0xffff)
        self.assertEqual(select.select(clients, [], [], .13)[0], [])

    def test_reply_shows_the_car_and_readback_never_writes_twice(self):
        self.launch()
        bridge, _ = self.bridge()
        bridge.apply_writes = False
        sock = self.client()
        self.state(sock, lambda w: w[7] == 1 and w[3] == 0)
        why, words = self.req(sock, 23, 1)
        # 쓰기를 받아들였다는 답이다. 차량이 보고하지 않은 목표를 상태로 보여 주지 않는다.
        self.assertEqual((why, words[0], words[3]), (0, 1, 0))
        issued = next(c[0] for c in bridge.calls if c[3])
        due = issued + .8
        while time.monotonic() < due:
            self.assertEqual(self.req(sock)[1][3], 0)
            time.sleep(.01)
        times = [c[0] - issued for c in bridge.calls if c[0] > issued and c[2] == 0x301]
        # USM 쓰기를 수락했지만 상태가 바뀌지 않았다. 다섯 번 되읽고도
        # 바뀌지 않으면 확인 창 동안 상태가 실제 값으로 유지되어야 한다.
        for expected in (.060, .120, .200, .320, .520):
            self.assertTrue(any(abs(t - expected) < .04 for t in times), (expected, times))
        self.assertEqual(self.req(sock)[1][3], 0)
        self.assertEqual(len([c for c in bridge.calls if c[3]]), 1)

    def test_front_bcm_rear_usm_snapshot_listener_and_writes(self):
        # Only an OEM simulator. A valid USM rear seat must not make both
        # front seats unavailable. The same DCore instance serves AA and CP.
        def configure(b):
            b.usm_option = (-1, -1, 1, 1)
            b.seat_raw, b.other_seats = -1, (-1, -1, -1)
            b.bcan.update({0x202: 6, 0x203: 6, 0x204: 1, 0x205: 1, 0x805: 6,
                           0x206: 7, 0x207: 2, 0x208: 2, 0x209: 2})
        self.launch()
        bridge, _ = self.bridge(configure=configure, methods=0x1fffffffffff)
        aa, cp = self.client(1), self.client(2)
        probe = self.ctrl / "d_climate.probe"
        self.until(lambda: probe.is_file() and "seat_routes=bcm_vr,bcm_vr,usm,usm " in probe.read_text())
        self.assertIn("backend=mixed ", probe.read_text())
        for sock in (aa, cp):
            w = self.state(sock, lambda s: s[3:5] == [2, 0])
            self.assertEqual(w[18:20], [0, 0])
            self.assertEqual(w[23] & 0x3333, 0x3333)
        bridge.bcan[0x206] = 6
        bridge.lsn(0x204, 6)
        for sock in (aa, cp):
            self.state(sock, lambda s: s[3:5] == [1, 0])
        self.assertFalse(any(c[3] for c in bridge.calls))
        self.assertEqual(self.req(aa, 23, 1 << 8)[0], 0)
        self.until(lambda: "last_wr=0,2,0x0803,0,2," in probe.read_text())
        self.assertEqual(self.req(cp, 24, 2)[0], 0)
        self.until(lambda: "last_wr=1,7,0x0804,0,7," in probe.read_text())
        for sock in (aa, cp):
            self.state(sock, lambda s: s[3:5] == [0, 2])
        self.assertEqual([(c[2], c[4]) for c in bridge.calls if c[3]],
                         [(0x803, (2,)), (0x804, (7,))])

    def test_casper_bcan_seats_vr_first_then_one_bcm_fallback_and_climprobe(self):
        # 캐스퍼(B-CAN): USM 시트 사양·상태 0, BCM 운전석 3단, 동승석은 BCM 사양 0이지만 getVRStatus(0x52)=1(2단 열선).
        def casper(bridge):
            bridge.usm_option = 0
            bridge.seat_raw = 0
            bridge.bcan.update({0x202: 2, 0x203: 0, (0x806, 0x52): 1, 0x206: 2, 0x207: 2})
            bridge.apply_vr = False  # VR 단수 명령이 반영되지 않는 차량
        self.launch()
        bridge, _ = self.bridge(configure=casper)
        sock = self.client(2)
        words = self.state(sock, lambda w: w[23] & 0x300 == 0x300 and w[3] == 0 and w[4] == 0)
        self.assertEqual(words[23] & 0x1000, 0x1000)  # 운전석 열선 3단
        self.assertEqual(words[5:7], [-1, -1])
        probe = self.ctrl / "d_climate.probe"
        txring = self.ctrl / "d_climate.txring"
        self.saved(probe, r"^v=1 abi=0xffffffffffffffff backend=bcm_vr usm_opt=0,0,0,0 usm_st=0,2,2,2 "
                          r"bcm_opt=2,0,0,0 bcm_st=2,2,0,0 vr_opt=0,1 caps=0x[0-9a-f]+ "
                          r"last_wr=-1,-1,0x0000,0,-1,0 fb=0\n$")
        self.assertEqual(stat.S_IMODE(probe.stat().st_mode), 0o600)
        before = len(bridge.calls)
        why, words = self.req(sock, 23, (0 << 8) | 2)
        self.assertEqual((why, words[0]), (0, 1), words)
        self.until(lambda: bridge.bcan.get(0x206) == 7, timeout=3)
        self.saved(probe, r" bcm_st=7,2,0,0 .* last_wr=0,7,0x020b,0,7,\d+ fb=1\n$")
        writes = [(c[2], c[4]) for c in bridge.calls[before:] if c[3]]
        self.assertEqual(writes, [(0x803, (7,)), (0x20b, (3, 3, 3, 7, 15, 15, 15, 3))])
        self.saved(txring, r"^v=1 seq=1 role=2 op=23 target=0 goal=7 m=0x020b rc=0 rb=7 ms=\d+ fb=1"
                           r" pre=\d+ car=\d+\n$")
        self.assertEqual(stat.S_IMODE(txring.stat().st_mode), 0o600)
        self.state(sock, lambda w: w[3] == 2)
        # 반영되는 VR 명령에는 대체 요청을 보내지 않는다.
        bridge.apply_vr = True
        before = len(bridge.calls)
        why, words = self.req(sock, 24, (0 << 8) | 3)
        self.assertEqual(why, 0, words)
        self.state(sock, lambda w: w[4] == 3)
        time.sleep(.8)
        self.assertEqual([(c[2], c[4]) for c in bridge.calls[before:] if c[3]], [(0x804, (8,))])
        self.saved(probe, r" last_wr=1,8,0x0804,0,8,\d+ fb=0\n$")
        self.saved(txring, r"\A(.+\n){2}\Z")

    def test_power_cycle_during_command_preflight(self):
        # OFF and ON can both occur between supervisor polls, even before the
        # coordinator is available. The live switch alone is then already ON.
        self.launch()
        bridge, _ = self.bridge()
        sock = self.client(2)
        self.state(sock, lambda w: w[23] & 0x100 and w[3] == 0)
        cycle = self.props / "sys.danpung.accgen"
        old = bridge.value

        def during_check(method, args):
            if method == 0x601 and bridge.calls[-1][1] == 2:
                bridge.value = old
                cycle.write_text("1")
            return old(method, args)

        bridge.value = during_check
        why, words = self.req(sock, 23, 1)
        self.assertTrue(cycle.is_file())
        self.assertEqual((why, words[0], words[7]), (8, 3, 0))
        self.assertFalse(any(call[3] for call in bridge.calls))
        self.assertEqual(self.req(sock, 23, 1)[0], 0)
        self.state(sock, lambda w: w[3] == 1)
        self.assertEqual(sum(call[3] for call in bridge.calls), 1)

    def test_resume_cancels_only_unsent_fallback(self):
        def casper(bridge):
            bridge.usm_option = 0
            bridge.seat_raw = 0
            bridge.bcan.update({0x202: 2, 0x206: 2})
            bridge.apply_vr = False
        # Deliberately leave the old coordinator property in place on resume.
        (self.props / "sys.danpung.hub").write_text("1;1;1;1;1;0;0")
        cycle = self.props / "sys.danpung.accgen"
        cycle.write_text("7")
        self.launch()
        bridge, _ = self.bridge(configure=casper)
        sock = self.client(2)
        self.state(sock, lambda w: w[23] & 0x100 and w[3] == 0)
        self.assertEqual(self.req(sock, 23, 2)[0], 0)
        self.assertTrue(bridge.wrote.is_set())
        cycle.write_text("8")
        time.sleep(.85)
        self.assertEqual([c[2] for c in bridge.calls if c[3]], [0x803])
        self.state(sock, lambda w: w[3] == 0)
        bridge.apply_vr = True
        self.assertEqual(self.req(sock, 23, 2)[0], 0)
        self.state(sock, lambda w: w[3] == 2)
        self.assertEqual([c[2] for c in bridge.calls if c[3]], [0x803, 0x803])

    def test_missing_abi_and_secondary_reverse_gate(self):
        self.launch()
        aa = self.client()
        # DATC 서비스가 있다고 해도 GetVrClimateStatus 하나가 미검증이면 공조를 열지 않는다.
        bridge, _ = self.bridge(methods=0xffffffffffffffff ^ (1 << 2))
        other, _ = self.peer(DCL, CP)
        _, caps, *words = self.hello(other, 2)
        self.assertEqual((caps, words[0], words[1], words[7]), (0, 3, 9, 0))
        self.assertEqual(self.req(aa)[0], 9)
        self.assertEqual(self.req(aa, 23, 1)[0], 9)
        self.assertFalse(any(call[3] for call in bridge.calls))
        self.stop_daemon(self.daemon)
        self.launch()
        bridge, _ = self.bridge()
        aa = self.client()
        self.state(aa, lambda w: w[7] == 1 and w[3] == 0)
        # UI가 정차 상태를 본 직후 후진으로 바뀐 경우 해당 쓰기를 보내기 전에 거부한다.
        bridge.reverse = 1
        why, words = self.req(aa, 23, 1)
        self.assertEqual((why, words[0], words[7]), (7, 3, 0))
        self.assertFalse(any(call[3] for call in bridge.calls))

    def test_split_and_coalesced_reads_do_not_cross_projection_peers(self):
        self.launch()
        aa, cp = self.client(1), self.client(2)

        def ping(i):
            return frame(DCL, 0x30, struct.pack("<I", i))

        def echoed(sock, i):
            self.assertEqual(message(sock, DCL), (0x31, struct.pack("<I", i)))

        # Interleave one incomplete AA frame with complete CarPlay packets.
        for cut in range(1, len(ping(0))):
            aa.sendall(ping(cut)[:cut])
            cp.sendall(ping(100 + cut) + ping(200 + cut))
            echoed(cp, 100 + cut)
            echoed(cp, 200 + cut)
            aa.sendall(ping(cut)[cut:])
            echoed(aa, cut)
        # Cross the 4 KiB read limit mid-frame and keep the exact order.
        cp.sendall(b"".join(ping(1000 + i) for i in range(512)))
        for i in range(512):
            echoed(cp, 1000 + i)
        # An impossible length terminates only its sender. A replacement
        # socket must never receive the discarded prefix or buffered reply.
        aa.sendall(HEADER.pack(DCL, 2, 0x30, 2049))
        self.assertEqual(aa.recv(1), b"")
        cp.sendall(ping(4097))
        echoed(cp, 4097)
        next_aa = self.client(1)
        next_aa.sendall(ping(8123))
        echoed(next_aa, 8123)

    def test_100000_rpc_fd_and_latency(self):
        self.launch()
        bridge, _ = self.bridge()
        sock = self.client(2)
        self.state(sock, lambda w: w[2] == 3 and w[23] > 0)
        fds = Path(f"/proc/{self.daemon.pid}/fd")

        def stable_fds():
            # 사양 조회와 캐시 저장은 RPC와 비동기로 수행된다. 순간의 임시 파일이 아닌
            # 유휴 시점의 FD 번호와 대상 전체를 양쪽에서 같은 조건으로 비교한다.
            # 임시 파일이 열려 있으면 저장 스레드가 아직 쓰는 중이다. 닫지 않고 새는 FD는 이 기한에 걸린다.
            previous = None
            deadline = time.monotonic() + DISK_LIMIT
            stable_since = time.monotonic()
            while time.monotonic() < deadline:
                try:
                    current = {entry.name: os.readlink(entry) for entry in fds.iterdir()}
                except FileNotFoundError:
                    previous = None
                    continue
                if current != previous or any(".tmp" in target for target in current.values()):
                    previous, stable_since = current, time.monotonic()
                elif time.monotonic() - stable_since >= .1:
                    return current
                time.sleep(.01)
            self.fail("DCore FD 집합이 100 ms 동안 안정되지 않음")

        before = stable_fds()
        samples = array.array("d")
        start = time.perf_counter()
        for _ in range(100000):
            mark = time.perf_counter_ns()
            why, words = self.req(sock)
            samples.append((time.perf_counter_ns() - mark) / 1000)
            self.assertEqual((why, words[2]), (0, 3))
        elapsed = time.perf_counter() - start
        after = stable_fds()
        p99 = sorted(samples)[98999]
        print(f"ARM DCL1 REQ/REP 100000회 FD {len(before)}→{len(after)} · {elapsed:.3f} s · "
              f"평균 {statistics.mean(samples):.1f} µs · p50 {statistics.median(samples):.1f} µs · "
              f"p99 {p99:.1f} µs", flush=True)
        self.assertEqual(after, before)

    def slow_disk(self):
        """돌려준 파일이 있는 동안 DCore가 부른 fdatasync는 끝나지 않는다."""
        flag, wrapper = self.root / "slow-disk", self.root / "slow-qemu"
        wrapper.write_text("#!/bin/sh\nexec " + shlex.join(
            [sys.executable, "-I", "-B", str(ROOT / "tests/climate/slow_disk.py"), str(flag), self.qemu]) + ' "$@"\n')
        wrapper.chmod(0o755)
        self.qemu = str(wrapper)
        return flag

    def tap_seat(self, sock, shown, goal):
        """화면 값이 shown일 때 운전석을 goal로 바꾼다. 앞 명령을 확인하는 동안의 BUSY와 아직 읽지 못한 값은 기다린다."""
        def accepted():
            why, words = self.req(sock, 23, shown << 8 | goal)
            return (why, words[0]) == (0, 1)
        self.until(accepted)

    def test_a_stalled_disk_holds_neither_requests_nor_the_helper(self):
        """좌석을 조작하면 기록 두 개를 디스크에 쓴다. 그 쓰기가 멈춰도 요청에 답하고 차량 도우미를 끊지 않는다."""
        flag = self.slow_disk()
        log = (self.root / "stderr").open("w+b")
        self.addCleanup(log.close)
        self.stderr = log
        self.launch()
        self.addCleanup(flag.unlink, missing_ok=True)
        bridge, _ = self.bridge()
        aa, cp = self.client(1), self.client(2)
        self.state(cp, lambda w: w[23] & 0x100 and w[3] == 0)
        txring, probe = self.ctrl / "d_climate.txring", self.ctrl / "d_climate.probe"
        self.until(probe.is_file)
        flag.touch()
        for number, goal in enumerate((1, 2, 3), 1):
            self.tap_seat(cp, goal - 1, goal)
            self.state(aa, lambda w: w[3] == goal)
            self.assertEqual(len([c for c in bridge.calls if c[3]]), number)
        end = time.monotonic() + 1.2  # 도우미의 응답 기한 500 ms와 정기 조회 1초를 넘긴다.
        while time.monotonic() < end:
            self.assertEqual((self.req(aa)[0], self.req(cp)[0]), (0, 0))
            time.sleep(.02)
        self.assertFalse(txring.exists(), "쓰기가 정말 멈춰 있어야 한다")
        flag.unlink()
        # 밀린 동안의 마지막 상태가 남는다.
        self.until(lambda: "last_wr=0," in probe.read_text() and txring.read_text().count("\n") == 3)
        self.assertRegex(txring.read_text().splitlines()[-1], r"^v=1 seq=3 role=2 op=23 target=0 ")
        self.assertEqual(self.req(cp)[0], 0)
        log.seek(0)
        stages = re.findall(rb"stage=(\w+)", log.read())
        self.assertEqual(stages, [b"waiting", b"hello"], "도우미 연결이 한 번도 끊기지 않아야 한다")

    def test_the_last_state_survives_a_stop_and_a_kill_during_a_stalled_write(self):
        flag = self.slow_disk()
        self.addCleanup(flag.unlink, missing_ok=True)
        txring, status = self.ctrl / "d_climate.txring", self.ctrl / "d_climate.bridge"

        def start():
            self.launch()
            bridge, _ = self.bridge()
            cp = self.client(2)
            self.state(cp, lambda w: w[23] & 0x100 and w[3] == 0)
            return bridge, cp

        def tap_and_stall(cp, shown, goal):
            flag.touch()
            self.tap_seat(cp, shown, goal)
            # 확인이 끝나 기록을 맡길 때까지는 BUSY다. 화면 값이 다른 요청이라 차량에는 쓰지 않는다.
            self.until(lambda: self.req(cp, 23, shown << 8 | goal)[0] != 4)
            self.until(lambda: any(self.ctrl.glob("d_climate.*.tmp")))

        _, cp = start()
        self.tap_seat(cp, 0, 1)
        self.until(lambda: txring.is_file() and self.cache.is_file() and "stage=hello" in status.read_text())
        first = txring.read_bytes()
        tap_and_stall(cp, 1, 2)
        self.daemon.terminate()
        with self.assertRaises(subprocess.TimeoutExpired):
            self.daemon.wait(timeout=.5)
        self.assertEqual(txring.read_bytes(), first)
        flag.unlink()
        self.assertEqual(self.daemon.wait(timeout=DISK_LIMIT), 0)
        self.assertEqual(txring.read_bytes().count(b"\n"), 2)
        self.assertIn("stage=off", status.read_text())
        # 쓰는 도중에 강제로 끝나면 앞 내용이 그대로 남고, 다시 시작하면 새 기록을 쓴다.
        bridge, cp = start()
        tap_and_stall(cp, 0, 2)
        self.assertEqual(sum(c[3] for c in bridge.calls), 1)
        # 쓰는 스레드가 멈춰 있으므로 이제 어떤 파일도 바뀌지 않는다.
        before, saved = txring.read_bytes(), self.cache.read_bytes()
        self.assertEqual(before.count(b"\n"), 2)
        self.assertTrue(saved.startswith(b"v=2\n") and saved.endswith(b"\n"), saved)
        tracer = self.daemon.pid
        os.kill(int(Path(f"/proc/{tracer}/task/{tracer}/children").read_text()), signal.SIGKILL)
        self.assertNotEqual(self.daemon.wait(timeout=DISK_LIMIT), 0)
        self.daemon.returncode = 0  # 강제로 끝낸 것은 이 시험이다.
        flag.unlink()
        self.assertEqual((txring.read_bytes(), self.cache.read_bytes()), (before, saved))
        _, cp = start()
        self.tap_seat(cp, 0, 3)
        self.until(lambda: txring.read_bytes().count(b"\n") == 1)
        self.assertRegex(txring.read_text(), r"^v=1 seq=1 role=2 op=23 target=0 ")

    def test_auto_toggle_for_aa_fan_and_cp_confirms_against_word_10(self):
        self.launch()
        bridge, _ = self.bridge()
        aa, cp = self.client(1), self.client(2)
        for role, sock in ((1, aa), (2, cp)):
            bridge.reverse = 0
            bridge.readings[8] = 0
            self.state(sock, lambda words: words[10] == 0 and words[0] == 0)
            for current in (0, 1):
                before = len(bridge.calls)
                why, words = self.req(sock, 12, current)
                self.assertEqual((why, words[0]), (0, 1))
                writes = [call for call in bridge.calls[before:] if call[3]]
                self.assertEqual([call[1:] for call in writes], [(role, 0x104, 1, (8, 1 - current, 0))])
                issued = writes[0][0]
                self.state(sock, lambda w: w[10] == 1 - current and time.monotonic() >= issued + .1 and any(
                    call[0] > issued and call[2:] == (0x103, 0, (8,)) for call in bridge.calls[before:]))
                before = len(bridge.calls)
                # A second toggle with the old observed value must not undo the first.
                why, words = self.req(sock, 12, current)
                self.assertEqual((why, words[0]), (0, 2))
                self.assertFalse(any(call[3] for call in bridge.calls[before:]))

            before = len(bridge.calls)
            bridge.readings[8] = 2
            why, words = self.req(sock, 12, 0)
            self.assertEqual((why, words[0], words[10]), (0, 2, -1))
            self.assertFalse(any(call[3] for call in bridge.calls[before:]))

            bridge.readings[8] = 0
            bridge.reverse = 1
            why, words = self.req(sock, 12, 0)
            self.assertEqual((why, words[0]), (7, 3))
            self.assertFalse(any(call[3] for call in bridge.calls[before:]))

    def test_hvac_bits_across_hello_evt_rep_and_cp_vent_during_auto_defrost(self):
        hvac_known, hvac_on = 1 << 28, 1 << 29
        hvac_mask = hvac_known | hvac_on
        self.launch()
        bridge, _ = self.bridge()
        aa = self.client(1)
        cp = self.client(2)
        words = self.state(cp, lambda w: w[7] == 1 and (w[17] & hvac_mask) == hvac_mask)
        self.assertEqual(words[17] & hvac_mask, hvac_mask)

        # ON=1 상태에서 신규 클라이언트 HelloOk도 HVAC_KNOWN|HVAC_ON 비트를 포함한다.
        fresh_on, _ = self.peer(DCL, CP)
        _, _, *hello_on = self.hello(fresh_on, 2)
        self.assertEqual(hello_on[17] & hvac_mask, hvac_mask)

        # 구독 상태에서 ON=2(공조 OFF)로 전환 시 Evt·Rep·HelloOk 모두 HVAC_KNOWN=1, HVAC_ON=0을 운반한다.
        cp.sendall(frame(DCL, 0x20, struct.pack("<I", 0xffffffff)))
        cp.sendall(frame(DCL, 0x30, struct.pack("<I", 55)))
        # SUB와 PING 사이에 구독 직후 Evt가 먼저 도착할 수 있다.
        op, body = message(cp, DCL)
        while op == 0x21:
            self.assertEqual(len(body), HELLO_OK.size)
            op, body = message(cp, DCL)
        self.assertEqual((op, body), (0x31, struct.pack("<I", 55)))

        bridge.readings[12] = 2
        bridge.lsn(0x0105, 2, 0, 1, 1, 0, 0)
        evt_words = None
        deadline = time.monotonic() + 2
        while time.monotonic() < deadline:
            op, body = message(cp, DCL)
            self.assertEqual(op, 0x21)
            _, _, *cand = HELLO_OK.unpack(body)
            if (cand[17] & hvac_mask) == hvac_known:
                evt_words = cand
                break
        self.assertIsNotNone(evt_words, "ON=2 Evt에 HVAC_KNOWN만 설정된 스냅샷이 도착해야 한다")

        why, rep_off = self.req(aa)
        self.assertEqual(why, 0)
        self.assertEqual(rep_off[17] & hvac_mask, hvac_known)

        fresh_off, _ = self.peer(DCL, AA)
        _, _, *hello_off = self.hello(fresh_off, 1)
        self.assertEqual(hello_off[17] & hvac_mask, hvac_known)

        # AUTO=1 + 제상(VENT=4) 중: AA SET_VENT_MODE는 거부, CP SET_VENT_MODE(op 27)는 즉시 허용.
        bridge.readings[12] = 1
        bridge.readings[8] = 1
        bridge.readings[6] = 4
        bridge.lsn(0x0105, 1, 1, 1, 1, 0, 0)
        bridge.lsn(0x0104, 4)
        words = self.state(aa, lambda w: w[10] == 1 and w[13] == 4 and (w[17] & hvac_mask) == hvac_mask)
        self.assertEqual(words[17] & ((1 << 15) | (1 << 27)), 0)

        before = len(bridge.calls)
        why_aa, rep_aa = self.req(aa, 27, (4 << 8) | 2)
        self.assertEqual((why_aa, rep_aa[0]), (0, 2))
        self.assertFalse(any(c[3] for c in bridge.calls[before:]))

        # cp에 구독 중인 Evt를 비우기 위해 비구독 CP 세션을 사용한다.
        cp_cmd = self.client(2)
        why_cp, rep_cp = self.req(cp_cmd, 27, (4 << 8) | 2)
        # 답의 값은 쓴 목표가 아니라 차량이 마지막으로 보고한 값이다.
        self.assertEqual((why_cp, rep_cp[0], rep_cp[13]), (0, 1, 4))
        self.assertEqual([(c[2], c[4]) for c in bridge.calls[before:] if c[3]], [(0x0104, (6, 2, 0))])
        issued = next(c[0] for c in bridge.calls[before:] if c[3])

        # 확인 되읽기(60ms)가 끝나 confirm 슬롯이 비워진 뒤 AUTO=1 + 일반 송풍(VENT=2) 검증.
        words = self.state(aa, lambda w: w[10] == 1 and w[13] == 2
                           and time.monotonic() >= issued + .1
                           and any(c[0] > issued and c[2] == 0x103 and c[4] == (6,) for c in bridge.calls[before:]))
        self.assertEqual(words[17] & ((1 << 15) | (1 << 27)), 1 << 27)
        before = len(bridge.calls)
        why_aa2, rep_aa2 = self.req(aa, 27, (2 << 8) | 3)
        self.assertEqual((why_aa2, rep_aa2[0], rep_aa2[13]), (0, 1, 2))
        self.assertEqual([(c[2], c[4]) for c in bridge.calls[before:] if c[3]], [(0x0104, (6, 3, 0))])
        issued = next(c[0] for c in bridge.calls[before:] if c[3])
        self.state(aa, lambda w: w[10] == 1 and w[13] == 3
                   and time.monotonic() >= issued + .1
                   and any(c[0] > issued and c[2] == 0x103 and c[4] == (6,) for c in bridge.calls[before:]))

        before = len(bridge.calls)
        why_cp2, rep_cp2 = self.req(cp_cmd, 27, (3 << 8) | 2)
        self.assertEqual((why_cp2, rep_cp2[0], rep_cp2[13]), (0, 1, 3))
        self.assertEqual([(c[2], c[4]) for c in bridge.calls[before:] if c[3]], [(0x0104, (6, 2, 0))])


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--peer":
        peer_entry(int(sys.argv[2]))
    elif sys.argv[1:2] == ["--binder-child"]:
        binder_child(sys.argv[2:])
    else:
        unittest.main()
