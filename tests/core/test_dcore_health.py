"""실제 ARM DCore의 로그 마커·장애 기록·KitKat 시간대 회귀."""
import os
from pathlib import Path
import re
import shlex
import shutil
import signal
import socket
import struct
import subprocess
import tempfile
import time
import unittest


ROOT = Path(__file__).resolve().parents[2]
GEN = "10000000-0000-4000-8000-000000000001"
BOOT = "20000000-0000-4000-8000-000000000002"


def binary_row(header, sec, tag, message, priority=6, pid=22, tid=33):
    payload = bytes([priority]) + tag.encode() + b"\0" + message.encode() + b"\0"
    row = struct.pack("<HHiiii", len(payload), header, pid, tid, sec, 123000000)
    if header == 24:
        row += struct.pack("<I", 1000)
    return row + payload


class HealthTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        candidates = [os.getenv("DANPUNG_TEST_QEMU"), shutil.which("qemu-arm-static"),
                      Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static",
                      Path.home() / ".cache/danpung/qemu-root/usr/bin/qemu-arm-static"]
        cls.qemu = next((str(p) for p in candidates if p and Path(p).is_file()), None)
        if not cls.qemu:
            raise RuntimeError("qemu-arm-static 경로가 필요합니다 (DANPUNG_TEST_QEMU)")
        products = sorted((ROOT / "build/d-native").glob("*/bin/DCore"), key=lambda p: p.stat().st_mtime)
        cls.exe = os.environ.get("DANPUNG_DCORE_BIN") or (products and products[-1])
        if not cls.exe:
            raise RuntimeError("build-d-native.py 산출물 또는 DANPUNG_DCORE_BIN이 필요합니다")
        image = Path(cls.exe).read_bytes()
        if image[:6] != b"\x7fELF\x01\x01" or int.from_bytes(image[18:20], "little") != 40:
            raise AssertionError("시험 대상이 ELF32 ARM이 아닙니다")

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.dir = self.root / "data/nemesis/danpung-native"
        self.props = self.root / "properties"
        self.boot = self.root / "proc/sys/kernel/random/boot_id"
        self.logs = self.root / "dev/log"
        for d in [self.dir, self.props, self.boot.parent, self.logs]:
            d.mkdir(parents=True)
        self.boot.write_text(BOOT + "\n")
        (self.dir / "generation").write_text(f"v2 {GEN} {GEN}\n")
        for ring in ("main", "system"):
            (self.logs / ring).touch()
        self.env = dict(os.environ, DANPUNG_ROOT=str(self.root), DANPUNG_DEV_LOG_DIR=str(self.logs),
                        DANPUNG_PROP_MOCK_DIR=str(self.props), TZ="Asia/Seoul")

    def call(self, *args, data=b"", rc=0):
        res = subprocess.run([self.qemu, self.exe, *args], input=data,
                             env=self.env, capture_output=True, timeout=5)
        self.assertEqual((res.returncode, res.stdout, res.stderr), (rc, b"", b""))

    def state(self):
        return {p.name: p.read_text() for p in self.dir.iterdir() if p.name != "generation"}

    def test_epoch_bytes_for_two_rings_and_partial_failure(self):
        token = f"{BOOT}:2:335"
        packet = b"\x04DanpungLogEpoch\0" + token.encode() + b"\0"
        self.call("log-epoch", token)
        for ring in ("main", "system"):
            self.assertEqual((self.logs / ring).read_bytes(), packet)
        (self.logs / "main").unlink()
        self.call("log-epoch", token, rc=1)
        self.assertEqual((self.logs / "system").read_bytes(), packet * 2)
        (self.logs / "main").touch()
        (self.logs / "system").unlink()
        self.call("log-epoch", token, rc=1)
        self.assertEqual((self.logs / "main").read_bytes(), packet)

    def test_epoch_fifo_and_datagram(self):
        main, system = self.logs / "main", self.logs / "system"
        main.unlink()
        system.unlink()
        os.mkfifo(main)
        with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as server:
            server.bind(str(system))
            server.settimeout(1)
            fd = os.open(main, os.O_RDONLY | os.O_NONBLOCK)
            try:
                self.call("log-epoch", "token")
                expected = b"\x04DanpungLogEpoch\0token\0"
                self.assertEqual(os.read(fd, 100), expected)
                self.assertEqual(server.recv(100), expected)
            finally:
                os.close(fd)

    def test_epoch_fence_classification_and_restart(self):
        (self.dir / "generation").write_text(f"v2 {GEN} {BOOT}\n")
        rows = [
            ("linker", "dlopen failed libCarPlayAudio"),
            ("DanpungNativeEpoch", "old"),
            ("linker", "could not load library libautoreceiver_infobank"),
            ("DanpungNativeEpoch", GEN),
            ("linker", "cannot locate symbol libCarPlayCore"),
            ("DanpungNative", "iap2 previous handoff unresolved"),
            ("EV6AAC", "FDK providers unavailable"),
            ("dalvikvm", "No implementation found for native Lcom/google/android/projection/X;"),
            ("AndroidRuntime", "Native method not found: com.android.bluetooth.Backend.test"),
            ("dalvikvm", "Native method not found: x.com.tcc.iap2server.Iap2Service.x"),
        ]
        buffer = "".join(f"12-07 11:22:33.{i:03d} 222 333 E {tag}  : {msg} private\n"
                         if tag != "DanpungNativeEpoch" else f"12-07 11:22:33.{i:03d} 222 333 I {tag}: {msg}\n"
                         for i, (tag, msg) in enumerate(rows)).encode()
        self.call("health", "--stdin-threadtime", data=buffer)
        written = (self.logs / "main").read_bytes()
        self.assertRegex(written, rb"^\x04DanpungNativeEpoch\x00" + GEN.encode() + rb":reader:[0-9]+\x00$")
        self.assertEqual((self.props / "sys.danpung.native.gen").read_text(), GEN)
        self.call("health", "--stdin-threadtime", data=buffer.replace(b"11:22:33", b"11:22:44"))
        self.assertEqual(self.state(), {key: f"v2 {GEN} {BOOT} 12-07 11:22:33.{i:03d}\n"
                                        for i, key in enumerate(("carplay.symbol", "iap2.journal", "codec.load",
                                                                 "aa.jni", "bt.jni"), 4)})
        self.assertEqual(self.dir.stat().st_mode & 0o777, 0o700)
        for name in self.state():
            self.assertEqual((self.dir / name).stat().st_mode & 0o777, 0o600)

    def test_fatal_slots_clock_bounds_and_pid_reuse(self):
        def row(ms, pid, msg, tid=3, day="12-07"):
            return f"{day} 11:22:{ms // 1000:02d}.{ms % 1000:03d} {pid} {tid} E AndroidRuntime: {msg}\n"

        error = "java.lang.UnsatisfiedLinkError: example.backend.open"
        pid = 222
        fatal = row(1000, pid, "FATAL EXCEPTION: main")
        owner = row(1001, pid, f"Process: com.daudio.app.dipo, PID: {pid}")
        interleaved = [row(1002, p, "FATAL EXCEPTION: main") for p in range(301, 309)]
        cases = [
            (owner + row(1002, pid, error), False),
            (fatal + owner + row(3001, pid, error), False),
            (fatal + owner + row(999, pid, error), False),
            (fatal + owner + row(1002, pid, error, day="12-08"), False),
            (fatal + owner + row(1002, pid, error, tid=9), False),
            (fatal + owner + fatal + row(1002, pid, error), False),
            (fatal + owner + "".join(interleaved) + row(1004, pid, error), False),
            (fatal + owner + "".join(interleaved[:7]) + row(3000, pid, error), True),
        ]
        for trace, valid in cases:
            with self.subTest(trace=trace):
                self.call("health", "--stdin-threadtime", data=trace.encode())
                self.assertEqual(set(self.state()), {"carplay.jni"} if valid else set())

    def test_binary_v1_v2_kst_filters_and_merge(self):
        (self.logs / "main").write_bytes(binary_row(0, 100, "linker", "dlopen failed libCarPlayAudio")
            + binary_row(0, 110, "linker", "cannot locate symbol libbluetooth_jni", priority=3))
        (self.logs / "system").write_bytes(binary_row(24, 90, "linker", "dlopen failed libCarPlayAudio")
            + binary_row(24, 120, "AndroidRuntime", "FATAL EXCEPTION: main\nProcess: com.tcc.iap2server, PID: 22\njava.lang.UnsatisfiedLinkError: native"))
        self.call("health")
        self.assertEqual(self.state(), {"carplay.load": f"v2 {GEN} {BOOT} 01-01 09:01:30.123\n",
                                        "iap2.jni": f"v2 {GEN} {BOOT} 01-01 09:02:00.123\n"})

    def test_truncated_main_ring_preserves_system_records_and_zero_fuse(self):
        cached_mksh = Path.home() / ".cache/danpung/privacy-mksh-R43/mksh"
        mksh = os.environ.get("MKSH") or (str(cached_mksh) if cached_mksh.is_file() else shutil.which("mksh"))
        self.assertTrue(mksh and Path(mksh).is_file(), "mksh 실행 파일이 필요합니다 (MKSH)")

        system_rows = (
            binary_row(24, 90, "linker", "dlopen failed libbluetooth_jni")
            + binary_row(0, 100, "linker", "cannot locate symbol libCarPlayCore")
        )
        main_sample = binary_row(24, 80, "linker", "dlopen failed libautoreceiver_infobank")
        expected_state = {
            "bt.load": f"v2 {GEN} {BOOT} 01-01 09:01:30.123\n",
            "carplay.symbol": f"v2 {GEN} {BOOT} 01-01 09:01:40.123\n",
        }
        cases = (
            ("empty_0b", b""),
            ("trunc_3b", main_sample[:3]),
            ("trunc_19b", main_sample[:19]),
            ("trunc_n_minus_1", main_sample[:-1]),
        )

        # Prepare isolated native-health.sh harness pointing at our ARM DCore under QEMU.
        ctrl = self.root / "data/nemesis/danpung-control"
        ctrl.mkdir(parents=True, exist_ok=True)
        sysbin = self.root / "system/bin"
        sysxbin = self.root / "system/xbin"
        sysbin.mkdir(parents=True, exist_ok=True)
        sysxbin.mkdir(parents=True, exist_ok=True)
        for tool in ("chmod", "mkdir", "mv", "rm"):
            found = shutil.which(tool)
            self.assertIsNotNone(found, tool)
            (sysbin / tool).symlink_to(found)
        logcat = sysbin / "logcat"
        logcat.write_text("#!/bin/sh\necho fallback-logcat >&2\nexit 99\n", encoding="utf-8")
        logcat.chmod(0o755)
        dcore_wrap = self.root / "data/nemesis/apps/danpung/bin/DCore"
        dcore_wrap.parent.mkdir(parents=True, exist_ok=True)
        dcore_wrap.write_text(
            f"#!/bin/sh\nexec {shlex.quote(self.qemu)} {shlex.quote(str(self.exe))} \"$@\"\n",
            encoding="utf-8",
        )
        dcore_wrap.chmod(0o755)
        device_path = re.compile(r"(?<![\w./])/(data|system|proc/sys/kernel/random/boot_id)\b")
        script_src = (ROOT / "packaging/runtime/dp-manager/native-health.sh").read_text(encoding="utf-8")
        script_path = self.root / "data/nemesis/apps/danpung/dp-manager/native-health.sh"
        script_path.parent.mkdir(parents=True, exist_ok=True)
        script_path.write_text(
            device_path.sub(lambda m: str(self.root) + m.group(), script_src),
            encoding="utf-8",
        )
        fuse = ctrl / "dcrash.health"

        def clear_records():
            for p in list(self.dir.iterdir()):
                if p.name != "generation":
                    p.unlink()
            fuse.unlink(missing_ok=True)

        for label, main_bytes in cases:
            with self.subTest(case=label):
                clear_records()
                (self.logs / "main").write_bytes(main_bytes)
                (self.logs / "system").write_bytes(system_rows)
                self.call("health", rc=0)
                self.assertEqual(self.state(), expected_state)

                clear_records()
                (self.logs / "main").write_bytes(main_bytes)
                (self.logs / "system").write_bytes(system_rows)
                res = subprocess.run([mksh, str(script_path)], env=self.env, capture_output=True, timeout=10)
                self.assertEqual((res.returncode, res.stdout, res.stderr), (0, b"", b""))
                self.assertEqual(self.state(), expected_state)
                self.assertFalse(fuse.exists(), f"{label}: unexpected dcrash.health")

    def test_threadtime_fallback_uses_own_marker_not_old_incidents(self):
        # On the recovery path logcat merges the two buffers as threadtime.
        # Relay DCore's marker back through that stream, with its emitting PID.
        (self.dir / "generation").write_text(f"v2 {GEN} {BOOT}\n")
        with subprocess.Popen([self.qemu, self.exe, "health", "--stdin-threadtime"],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              env=self.env) as proc:
            try:
                until = time.monotonic() + 3
                while not (self.logs / "main").stat().st_size:
                    self.assertLess(time.monotonic(), until)
                    time.sleep(.01)
                token = (self.logs / "main").read_bytes().split(b"\0")[1].decode()
                lines = [
                    "12-07 11:22:33.111 123 124 I CarPlayService: [ CarPlayService ] onScreenTimeout()",
                    f"12-07 11:22:33.123 {proc.pid} {proc.pid} I DanpungNativeEpoch: {token}",
                    "12-07 11:22:34.111 123 124 I GalReceiver: [VideoSink]playbackStart()",
                    "12-07 11:22:35.111 123 124 E linker: dlopen failed libCarPlayCore",
                ]
                out, err = proc.communicate(("\n".join(lines) + "\n").encode(), timeout=8)
                self.assertEqual((proc.returncode,out,err), (0,b"",b""))
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()
        slots = list((self.dir.parent / "danpung-log/incidents").glob("*.cap"))
        self.assertEqual(len(slots),1)
        data = slots[0].read_bytes()
        for field in (b"cause=native_module_failed", b"component=carplay", b"signal=load",
                      b"aavideo v=1 ev=play", b"trigger=12-07 11:22:35.111"):
            self.assertIn(field, data)
        for private in (b"onScreenTimeout", b"dlopen failed", token.encode()):
            self.assertNotIn(private, data)

    def test_binary_install_boot_with_kernel_headers(self):
        (self.dir / "generation").write_text(f"v2 {GEN} {BOOT}\n")
        trace = binary_row(24, 50, "linker", "dlopen failed libCarPlay")
        with_marker = trace + binary_row(24, 80, "DanpungNativeEpoch", GEN, priority=4)
        newer = binary_row(0, 100, "linker", "undefined symbol libbluetooth_jni")
        for recording, names in [(trace, set()), (with_marker, {"bt.symbol"})]:
            (self.logs / "main").write_bytes(recording)
            (self.logs / "system").write_bytes(newer)
            self.call("health")
            self.assertEqual(set(self.state()), names)
            own = (self.logs / "main").read_bytes()[len(recording):]
            self.assertEqual(struct.unpack_from("<H", own)[0], len(own) - 20)
            self.assertRegex(own[20:], rb"^\x04DanpungNativeEpoch\x00" + GEN.encode() + rb":reader:[0-9]+\x00$")

    def test_android_tzdata_dst_transition(self):
        root = self.root / "system/usr/share/zoneinfo"
        root.mkdir(parents=True)
        names = ("America/New_York", "Asia/Seoul")
        bodies = [Path("/usr/share/zoneinfo", n).read_bytes() for n in names]
        assert bodies[0][:5] == b"TZif2"
        index = bytearray()
        offset = 0
        for name, body in zip(names, bodies):
            index.extend(struct.pack(">40sIII", name.encode(), offset, len(body), 0))
            offset += len(body)
        start = 24 + len(index)
        (root / "tzdata").write_bytes(b"tzdata2024a\0" + struct.pack(">III", 24, start, start + offset)
                                      + index + b"".join(bodies))
        rows = (binary_row(0, 1710053999, "linker", "dlopen failed libCarPlay")
                + binary_row(24, 1710054000, "linker", "missing symbols libCarPlay"))
        ny = ":" + names[0] + " \n"
        for override, prop, tz in [(ny, names[1], names[1]), (" ", ny, names[1]), ("", " \n", ny)]:
            with self.subTest(override=override, prop=prop, tz=tz):
                self.env.update(DANPUNG_TZ=override, TZ=tz)
                (self.props / "persist.sys.timezone").write_text(prop)
                (self.logs / "main").write_bytes(rows)
                (self.logs / "system").write_bytes(b"")
                self.call("health")
                self.assertEqual(self.state(), {"carplay.load": f"v2 {GEN} {BOOT} 03-10 01:59:59.123\n",
                                                "carplay.symbol": f"v2 {GEN} {BOOT} 03-10 03:00:00.123\n"})
                for key in ("carplay.load", "carplay.symbol"):
                    (self.dir / key).unlink()

    def test_invalid_generation_boot_and_symlinks(self):
        gen = self.dir / "generation"
        for record in [f"v1 {GEN} {BOOT}", f"v2 short {BOOT}", f"v2 {GEN} {BOOT} extra", f"v2 {GEN} {BOOT[:-1]}Z"]:
            gen.write_text(record + "\n")
            self.call("health", "--stdin-threadtime", rc=1)
        gen.unlink()
        gen.symlink_to(self.boot)
        self.call("health", "--stdin-threadtime", rc=1)
        gen.unlink()
        gen.write_text(f"v2 {GEN} {GEN}\n")
        self.boot.write_text("bad-boot\n")
        self.call("health", "--stdin-threadtime", rc=1)
        self.assertEqual(list(self.props.iterdir()), [])
        self.boot.write_text(BOOT + "\n")
        (self.dir / "runtime.new").symlink_to(self.boot)
        self.call("health", "--stdin-threadtime", data=b"12-07 00:00:00.000 22 33 E linker: dlopen failed libCarPlay\n")
        self.assertEqual(self.boot.read_text(), BOOT + "\n")
        self.assertFalse((self.dir / "carplay.load").exists())

    def test_installer_epoch_after_failed_reader_marker_and_common_link(self):
        (self.dir / "generation").write_text(f"v2 {GEN} {BOOT}\n")
        (self.logs / "main").unlink()
        before = b"12-07 00:00:00.000 22 33 E linker: dlopen failed libCarPlay\n"
        after = b"12-07 00:00:01.000 22 33 W DanpungNative: iap2 journal unavailable\n"
        marker = f"12-07 00:00:01.000 55 56 I DanpungNativeEpoch: {GEN}\n".encode()
        self.call("health", "--stdin-threadtime", data=before + marker + after)
        self.assertEqual(set(self.state()), {"iap2.journal"})
        real = self.root / "real/common.sh"
        real.parent.mkdir()
        real.write_bytes(b"")
        manager = self.root / "data/nemesis/apps/danpung/dp-manager"
        manager.parent.mkdir(parents=True)
        manager.symlink_to(real.parent, target_is_directory=True)
        self.call("health", "--stdin-threadtime", rc=1)

    def test_signals_idle_binary_reader_and_scheduling(self):
        tasks = self.root / "dev/cpuctl/apps/bg_non_interactive/tasks"
        tasks.parent.mkdir(parents=True)
        tasks.touch()
        ctrl = self.root / "data/nemesis/danpung-control"
        ctrl.mkdir()
        # FIFO 양쪽의 쓰기 끝을 부모가 유지하여 poll이 빈 입력에서 대기한다.
        keep = []
        for name in ("main", "system"):
            path = self.logs / name
            path.unlink()
            os.mkfifo(path)
            keep.append(os.open(path, os.O_RDWR | os.O_NONBLOCK))
        self.addCleanup(lambda: [os.close(fd) for fd in keep])
        for sig, nice in [(signal.SIGHUP, 19), (signal.SIGTERM, 8), (signal.SIGINT, 0)]:
            (ctrl / "cg.mode").write_text("off\n" if nice == 0 else "on\n")
            if nice == 8:
                (ctrl / "cg.nice").write_text("8\n")
            tasks.write_bytes(b"")
            marker = self.props / "sys.danpung.native.gen"
            marker.unlink(missing_ok=True)
            with subprocess.Popen([self.qemu, self.exe, "health"], env=self.env,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
                try:
                    deadline = time.monotonic() + 3
                    while not marker.exists() and proc.poll() is None and time.monotonic() < deadline:
                        time.sleep(0.005)
                    self.assertTrue(marker.exists())
                    self.assertEqual(Path(f"/proc/{proc.pid}/comm").read_text().strip(), "DHealth")
                    self.assertEqual(tasks.read_text().strip(), str(proc.pid) if nice else "")
                    self.assertEqual(os.getpriority(os.PRIO_PROCESS, proc.pid), nice if nice else os.getpriority(os.PRIO_PROCESS, 0))
                    proc.send_signal(sig)
                    self.assertEqual(proc.communicate(timeout=1), (b"", b""))
                    self.assertEqual(proc.returncode, 0)
                finally:
                    if proc.poll() is None:
                        proc.kill()

    def test_termination_during_early_cgroup_setup(self):
        tasks = self.root / "dev/cpuctl/bg_non_interactive/tasks"
        tasks.parent.mkdir(parents=True)
        os.mkfifo(tasks)
        # tasks 열기에서 기동을 정지시킨다. 이 시점에는 부팅 마커를 아직 게시하지 않았다.
        with subprocess.Popen([self.qemu, self.exe, "health"], env=self.env) as proc:
            try:
                comm = Path(f"/proc/{proc.pid}/comm")
                deadline = time.monotonic() + 3
                while comm.read_text().strip() != "DHealth":
                    self.assertLess(time.monotonic(), deadline)
                    time.sleep(0.002)
                self.assertFalse((self.props / "sys.danpung.native.gen").exists())
                proc.send_signal(signal.SIGTERM)
                self.assertEqual(proc.wait(timeout=1), 0)
            finally:
                if proc.poll() is None:
                    proc.kill()


def load_tests(loader, tests, pattern):
    if os.name != "nt":
        return tests

    def wsl_suite():
        env = os.environ.copy()
        forwarding = env.get("WSLENV", "").split(":")
        if "DANPUNG_DCORE_BIN" in env and not any(v.partition("/")[0] == "DANPUNG_DCORE_BIN" for v in forwarding):
            forwarding.append("DANPUNG_DCORE_BIN/p")
        env["WSLENV"] = ":".join(filter(None, forwarding))
        subprocess.run(["wsl.exe", "--cd", str(ROOT), "--exec", "env", "PYTHONDONTWRITEBYTECODE=1",
                        "python3", "-I", "-B", "tests/core/" + Path(__file__).name, "-v"],
                       check=True, timeout=120, env=env)

    return unittest.TestSuite([unittest.FunctionTestCase(wsl_suite)])


if __name__ == "__main__":
    unittest.main()
