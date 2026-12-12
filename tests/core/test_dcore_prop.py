"""ARM 속성 트라이, 164 B property_service 요청, 영구 속성 삭제 회귀."""
import concurrent.futures
import mmap
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core.test_dpctl_parity import binaries


def fixture_area(path):
    # data 상대 오프셋. 같은 길이의 형제와 길이 우선 비교가 필요한 형제를 모두 둔다.
    data = bytearray()
    def node(token):
        start = len(data)
        data.extend(struct.pack("<5I", len(token), 0, 0, 0, 0) + token.encode() + b"\0")
        data.extend(b"\0" * (-len(data) % 4))
        return start

    root, ro, sysnode, z, a, aa = [node(s) for s in ("", "ro", "sys", "z", "a", "aa")]
    for pos, link in [(root + 16, ro), (ro + 12, sysnode), (ro + 16, z),
                      (z + 8, a), (z + 12, aa)]:
        struct.pack_into("<I", data, pos, link)
    props = {}
    for pos, key, val in [(z, "ro.z", "short"), (a, "ro.a", "left"),
                         (aa, "ro.aa", "X" * 127), (sysnode, "sys", "system")]:
        loc = len(data)
        struct.pack_into("<I", data, pos + 4, loc)
        data.extend(struct.pack("<I128s", (len(val) << 24) | 2, val.encode()) + key.encode() + b"\0")
        data.extend(b"\0" * (-len(data) % 4))
        props[key] = loc + 128
    header = struct.pack("<4I", len(data), 0, 0x504f5250, 0xfc6ed0ab)
    path.write_bytes(header.ljust(128, b"\0") + data)
    return props


class PropertyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.qemu, cls.exe = binaries()

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.area = self.root / "dev/__properties__"
        self.disk = self.root / "data/property"
        self.live = self.root / "mock"
        for d in [self.area.parent, self.disk, self.live]:
            d.mkdir(parents=True)
        self.env = dict(os.environ, DANPUNG_ROOT=str(self.root))
        for key in ["DANPUNG_PROP_MOCK_DIR", "LL_PROP_DIR"]:
            self.env.pop(key, None)

    def call(self, *args, rc=0, out=b""):
        res = subprocess.run([self.qemu, self.exe, "prop", *args],
                             env=self.env, capture_output=True, timeout=8)
        self.assertEqual((res.returncode, res.stdout, res.stderr), (rc, out, b""))

    def test_bionic_word_offsets_serial_dirty_and_missing(self):
        props = fixture_area(self.area)
        for name, val in [("ro.a", "left"), ("ro.z", "short"), ("ro.aa", "X" * 127),
                          ("sys", "system"), ("ro.unknown", ""), ("ro", "")]:
            self.call("get", name, out=val.encode() + b"\n")
        with self.area.open("r+b") as f, mmap.mmap(f.fileno(), 0) as area:
            loc = props["ro.aa"]
            struct.pack_into("<I", area, loc, (127 << 24) | 3)
            self.call("get", "ro.aa", rc=1)
            area[loc+4:loc+7] = b"new"
            struct.pack_into("<I", area, loc, (3 << 24) | 4)
            self.call("get", "ro.aa", out=b"new\n")
            area[loc+132] = ord("x")
            self.call("get", "ro.aa", rc=1)

    def test_damaged_header_and_bounds(self):
        fixture_area(self.area)
        with self.area.open("r+b") as f, mmap.mmap(f.fileno(), 0) as area:
            original = area[:]
            for offset, value in [(0, 0xffffffff), (8, 0), (12, 0), (128 + 16, 3),
                                  (128 + 16, len(original) * 4)]:
                with self.subTest(offset=offset, value=value):
                    struct.pack_into("<I", area, offset, value)
                    self.call("get", "ro.a", rc=1)
                    area[:] = original

    def test_property_service_packet_and_publication(self):
        props = fixture_area(self.area)
        sock = self.root / "dev/socket/property_service"
        sock.parent.mkdir()
        value = "가" * 42 + "a"  # UTF-8 127 B
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as server:
            server.bind(str(sock))
            server.listen()
            server.settimeout(3)
            def serve():
                with server.accept()[0] as peer:
                    msg = peer.recv(512)
                    self.assertEqual(msg, struct.pack("<I32s128s", 1, b"ro.aa", value.encode()))
                    with self.area.open("r+b") as f, mmap.mmap(f.fileno(), 0) as image:
                        loc = props["ro.aa"]
                        struct.pack_into("<I", image, loc, (127 << 24) | 3)
                        image[loc+4:loc+132] = value.encode() + b"\0"
                        struct.pack_into("<I", image, loc, (127 << 24) | 4)
            with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
                receipt = pool.submit(serve)
                self.call("set", "ro.aa", value)
                receipt.result()
            self.call("get", "ro.aa", out=value.encode() + b"\n")
            self.call("set", "ro.aa", "x" * 128, rc=1)
            server.setblocking(False)
            with self.assertRaises(BlockingIOError):
                server.accept()

    def test_clear_two_steps_and_regular_legacy_files(self):
        bindir = self.root / "bin"
        bindir.mkdir()
        for name, script in [("getprop", 'test ! -f "$LIVE/$1" || cat "$LIVE/$1"'),
                             ("setprop", 'printf "%s|%s\\n" "$1" "$2" >> "$TRACE"\n'
                                         'test -f "$DISK/$1" || exit 3\nprintf %s "$2" > "$LIVE/$1"')]:
            p = bindir / name
            p.write_text("#!/bin/sh\n" + script + "\n")
            p.chmod(0o755)
        trace = self.root / "trace"
        self.env.update(PATH=str(bindir) + ":/usr/bin:/bin", LIVE=str(self.live), DISK=str(self.disk), TRACE=str(trace))
        name = "persist.danpung.test"
        for d in [self.disk, self.live]:
            (d / name).write_text("previous")
        self.call("clear-persist", name)
        self.assertFalse((self.disk / name).exists())
        self.assertEqual((self.live / name).read_bytes(), b"")
        for legacy in ["persist.danpung.switch.autoenter", "persist.danpung.cp.skip_usb_reset"]:
            (self.disk / legacy).write_bytes(b"old")
            (self.live / legacy).write_bytes(b"untouched")
            self.call("clear-persist", legacy)
            self.assertFalse((self.disk / legacy).exists())
            self.assertEqual((self.live / legacy).read_bytes(), b"untouched")
            (self.disk / legacy).symlink_to(self.live / legacy)
            self.call("clear-persist", legacy, rc=1)
            self.assertTrue((self.disk / legacy).is_symlink())
        self.assertEqual(trace.read_text(), name + "|\n")

    def test_mock_value_lengths_and_clear(self):
        self.env["DANPUNG_PROP_MOCK_DIR"] = str(self.live)
        name = "persist." + "x" * 23
        self.call("set", name, "on")
        self.assertEqual((self.disk / name).read_bytes(), b"on")
        self.assertEqual((self.live / name).read_bytes(), b"on")
        self.call("set", name + "x", "off", rc=1)
        self.call("set", name, "y" * 128, rc=1)
        self.call("clear-persist", name)
        self.assertEqual(list(self.disk.iterdir()), [])
        self.assertEqual((self.live / name).read_bytes(), b"")
        self.call("get", name, out=b"\n")

    def test_readback_recovers_after_one_error(self):
        bin_dir = self.root / "system/bin"
        bin_dir.mkdir(parents=True)
        attempts = self.root / "attempts"
        self.env.update(TRACE=str(attempts), LIVE=str(self.live))
        for name, body in [
            ("setprop", 'printf %s "$2" > "$LIVE/$1"'),
            ("getprop", 'if [ ! -e "$TRACE" ]; then echo failed > "$TRACE"; exit 1; fi\n'
                        'echo ok >> "$TRACE"; cat "$LIVE/$1"'),
        ]:
            script = bin_dir / name
            script.write_text("#!/bin/sh\n" + body + "\n")
            script.chmod(0o755)
        self.call("set", "sys.danpung.test", "new")
        self.assertEqual(attempts.read_text().splitlines(), ["failed", "ok"])

    def test_mock_directory_alone_is_self_contained(self):
        self.env.pop("DANPUNG_ROOT")
        self.env["DANPUNG_PROP_MOCK_DIR"] = str(self.live)
        name = "persist.danpung.test"
        self.call("set", name, "1")
        self.call("get", name, out=b"1\n")
        self.assertEqual((self.live / ".persist" / name).read_bytes(), b"1")
        self.call("clear-persist", name)
        self.assertFalse((self.live / ".persist" / name).exists())


def load_tests(loader, tests, pattern):
    if os.name != "nt":
        return tests
    def wsl():
        env = os.environ.copy()
        fields = env.get("WSLENV", "").split(":")
        if "DANPUNG_DCORE_BIN" in env and not any(k.partition("/")[0] == "DANPUNG_DCORE_BIN" for k in fields):
            fields.append("DANPUNG_DCORE_BIN/p")
        env["WSLENV"] = ":".join(filter(None, fields))
        subprocess.run(["wsl.exe", "--cd", str(ROOT), "--exec", "env", "PYTHONDONTWRITEBYTECODE=1",
                        "python3", "-I", "-B", "tests/core/" + Path(__file__).name, "-v"],
                       env=env, check=True, timeout=120)
    return unittest.TestSuite([unittest.FunctionTestCase(wsl)])


if __name__ == "__main__":
    unittest.main()
