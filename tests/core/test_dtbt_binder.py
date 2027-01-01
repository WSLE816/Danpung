"""DTB1 기본 검증과 주 안내 전용 송신. DANPUNG_CP_TEST_ARCHIVE 지정 시 실제 멤버를 복원한다."""
from hashlib import sha256
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
import zlib

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tools.build import ensure_wireless_host
from tests.core.candidate_artifacts import translate_rail
from toolchain.chain.dalvik_verify import DexImage, _iter_method_ops

MODULE = ROOT / "src/dp-tbt-binder/kr"
FIXTURE = ROOT / "tests/core/dtbt/DTbtFixture.java"
MEMBER = "dp-manager/DTbtBinder.jar"
MAIN = "kr.danpung.dtbt.DTbtBinderMain"
HELLO_UNAVAILABLE = struct.pack("<4sBBHII", b"DTB1", 0, 2, 0, 0, 0)
HELLO_READY = struct.pack("<4sBBHII", b"DTB1", 0, 0, 0, 0, 319)
TURN = struct.Struct("<iiffiiiii")


def request(kind, seq, body):
    return struct.pack("<4sBBHII", b"DTB1", kind, 0, len(body), seq, 0) + body


def response(kind, seq, body, status=0, caps=319):
    return struct.pack("<4sBBHIII", b"DTB1", kind | 128, status, 4, seq, caps, zlib.crc32(body))


class TbtBridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        ensure_wireless_host()
        android_home = os.getenv("ANDROID_HOME")
        sdk = (Path(android_home) / "platforms/android-18/android.jar" if android_home
               else Path.home() / ".cache/danpung/android/android.jar")
        cls.sdk = Path(os.getenv("DANPUNG_ANDROID_JAR", sdk))
        cls.tmp = tempfile.TemporaryDirectory(prefix="dtbt-")
        cls.addClassCleanup(cls.tmp.cleanup)
        cls.root = Path(cls.tmp.name)
        cls.api = cls.root / "api"
        cls.fixture = cls.root / "fixture"
        cls.mock = cls.root / "mock"
        subprocess.run(["javac", "-encoding", "UTF-8", "-source", "7", "-target", "7", "-Xlint:-options",
                        "-g:none", "-bootclasspath", cls.sdk, "-d", cls.api, *sorted(MODULE.rglob("*.java")),
                        ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"],
                       check=True, timeout=60)
        subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-cp", cls.api,
                        "-d", cls.fixture, FIXTURE], check=True, timeout=60)
        subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-cp", cls.fixture,
                        "-d", cls.mock, *sorted((FIXTURE.parent / "mock").rglob("*.java"))],
                       check=True, timeout=60)

    def run_bridge(self, entry):
        # Only the specified implementation is on the class path. Do not fall back
        # to the javac API directory when exercising a packaged classes.dex.
        cp = os.pathsep.join(map(str, (self.fixture, entry)))
        subprocess.run(["java", "-cp", cp, "kr.danpung.dtbt.DTbtFixture"], check=True, timeout=20)
        body = struct.pack("<8i16I", 0x8006, 1, 0, 3, 0, 1, -1, -1, 513, *([0] * 15))
        call = struct.pack("<4sBBHII", b"DTB1", 7, 0, 96, 1, 0)
        no_binder = struct.pack("<4sBBHIII", b"DTB1", 135, 2, 4, 1, 0, zlib.crc32(body))
        for packet, response, code in ((b"", b"", 0), (call + body, no_binder, 0), (call + body[:-1], b"", 1)):
            result = subprocess.run(["java", "-cp", cp, MAIN], input=packet, capture_output=True, timeout=10)
            self.assertEqual(result.returncode, code, result.stderr)
            self.assertEqual(result.stdout, HELLO_UNAVAILABLE + response)
        primary = struct.pack("<iiffiiiii", 13, 0, 270.0, 143.0, 0, 0, 0, 40, 0)
        packet = struct.pack("<4sBBHII", b"DTB1", 1, 0, len(primary), 1, 0) + primary
        rejected = struct.pack("<4sBBHIII", b"DTB1", 129, 2, 4, 1, 0, zlib.crc32(primary))
        for args, code, reply in ((["primary"], 0, HELLO_UNAVAILABLE + rejected),
                                  (["PRIMARY"], 2, b""), (["primary", "primary"], 2, b"")):
            result = subprocess.run(["java", "-cp", cp, MAIN, *args], input=packet,
                                    capture_output=True, timeout=10)
            self.assertEqual(result.returncode, code, result.stderr)
            self.assertEqual(result.stdout, reply)

    def test_fragmentation_status_and_typed_mock(self):
        self.run_bridge(self.api)

    def run_primary(self, entry):
        cp = os.pathsep.join(map(str, (self.mock, self.fixture, entry)))

        def exercise(packet, expected, writes=(), *, mode="", primary=True, exit_code=0):
            args = ["primary"] if primary else []
            result = subprocess.run(["java", "-Dmock=" + mode, "-cp", cp, MAIN, *args],
                                    input=packet, capture_output=True, timeout=10)
            self.assertEqual(result.returncode, exit_code, result.stderr)
            self.assertEqual(result.stdout, expected)
            trace = [line for line in result.stderr.decode().splitlines() if line.startswith("dtbt:")]
            self.assertEqual(trace, (["dtbt:bind"] if primary else []) +
                             ["dtbt:write " + " ".join(map(str, struct.unpack("<9i", p))) for p in writes])

        # r7 주행 기록의 AA 4개·CP 1개와 각각의 해제 값. tbtout의 정수 표시값만 재현한다.
        clear = TURN.pack(0, 0, 0, 0, -1, 0, 0, 0, -1)
        samples = [TURN.pack(13, 0, angle, meters, 0, 0, 0, bar, 0)
                   for angle, meters, bar in [(270, 143, 40), (270, 35, 10), (90, 89, 20), (270, 8, 10)]]
        samples += [clear, TURN.pack(13, 0, 270, 13, 0, 0, 0, 10, 0), clear,
                    TURN.pack(65535, 65535, 360, 8.125, -3, 4, 15, 100, -2),
                    TURN.pack(1, 1, -0.0, 0.03125, -2, 1, 4, 1, 0)]
        packets = b"".join(request(1, seq, body) for seq, body in enumerate(samples, 1))
        replies = b"".join(response(1, seq, body) for seq, body in enumerate(samples, 1))
        exercise(packets, HELLO_READY + replies, samples)
        body = samples[0]
        one = request(1, 1, body)
        hello_shadow = struct.pack("<4sBBHII", b"DTB1", 0, 0, 0, 0, 63)
        exercise(one, hello_shadow + response(1, 1, body, caps=63), primary=False)
        # A first stock turn at zero distance with error=-1 is also valid
        # on the read-only connection. It must not bind or write a turn.
        stock = TURN.pack(8, 0, 315, 0, 0, 0, 0, 0, -1)
        exercise(request(1, 1, stock), hello_shadow + response(1, 1, stock, caps=63), primary=False)
        no_proxy = struct.pack("<4sBBHII", b"DTB1", 0, 2, 0, 0, 63)
        for mode in ("null", "mismatch"):
            exercise(one, no_proxy + response(1, 1, body, 2, 63), mode=mode)
        for mode in ("throw", "deny"):
            exercise(packets, HELLO_READY + response(1, 1, body, 3), [body], mode=mode)
        exercise(one + request(1, 2, clear), HELLO_READY + response(1, 1, body) + response(1, 2, clear, 2),
                 [body], mode="die")
        exercise(one + one, HELLO_READY + response(1, 1, body), [body], exit_code=1)
        exercise(one[:-1], HELLO_READY, exit_code=1)
        exercise(request(1, 2, body), HELLO_READY, exit_code=1)
        invalid = [(2, b"\xf1" + bytes(80)), (3, bytes(16)), (4, bytes(20)),
                   (5, bytes(88)), (6, b"\xf2\0"), (7, bytes(96))]
        for index, values in enumerate(([-1, 65536], [-1, 65536], [-1, 360.125, float("nan")],
                                        [-1, float("inf"), float("nan")], [-4, 1], [-1, 5, 15],
                                        [-1, 5, 14, 16], [-1, 101], [-3, 1])):
            for value in values:
                args = list(TURN.unpack(body))
                args[index] = value
                invalid.append((1, TURN.pack(*args)))
        attempts = b"".join(request(k, i, p) for i, (k, p) in enumerate(invalid, 1))
        rejected = b"".join(response(k, i, p, 1) for i, (k, p) in enumerate(invalid, 1))
        follow = len(invalid) + 1
        exercise(attempts + request(1, follow, clear),
                 HELLO_READY + rejected + response(1, follow, clear), [clear])

    def test_primary_only_unchanged_calls(self):
        self.run_primary(self.api)

    def missing_policy(self, entry):
        cp = os.pathsep.join(map(str, (self.mock, self.fixture, entry)))
        packet = request(1, 1, TURN.pack(13,0,90,5,0,0,0,5,0))
        proc = subprocess.run(["java", "-Djava.library.path=" + str(self.root / "empty"),
                               "-cp", cp, MAIN, "primary"], input=packet, capture_output=True, timeout=10)
        self.assertEqual((proc.returncode,proc.stdout,proc.stderr), (1,HELLO_UNAVAILABLE,b""))

    def test_missing_policy_cannot_bind_or_write(self):
        self.missing_policy(self.api)

    def test_apk_independent_dex(self):
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if archive:
            with zipfile.ZipFile(archive) as outer:
                receipt = json.loads(outer.read("BUILD_RECEIPT.json"))
                contents = outer.read("packages/danpung.zip")
                self.assertEqual(sha256(contents).hexdigest(), receipt["package_sha256"])
                with zipfile.ZipFile(io.BytesIO(contents)) as pkg:
                    data = pkg.read(MEMBER)
                self.assertEqual(sha256(data).hexdigest(), receipt["members"][MEMBER])
        else:
            target = self.root / "components"
            subprocess.run([sys.executable, "-I", "-B", ROOT / "toolchain/components/build.py", "tbt-binder",
                            "--android-jar", self.sdk, "--output", target], check=True, timeout=120)
            data = (target / MEMBER).read_bytes()
        with zipfile.ZipFile(io.BytesIO(data)) as jar:
            self.assertEqual(jar.namelist(), ["classes.dex"])
            dex = jar.read("classes.dex")
        image = DexImage(dex, verify_header=True)
        policy = "Lkr/danpung/usbexisting/WirelessPolicy;"
        self.assertEqual({c for c in image.classes if not c.startswith("Lkr/danpung/dtbt/")}, {policy})
        main = image.classes["Lkr/danpung/dtbt/DTbtBinderMain;"].methods["main", "([Ljava/lang/String;)V"]
        self.assertEqual(main.access_flags & 9, 9)
        self.assertEqual({(owner,name,sig) for owner,c in image.classes.items()
                          for (name,sig),m in c.methods.items() if m.access_flags & 0x100}, {
            (policy,"nativeDecide","(IIIIIJJ)I"), (policy,"nativeEvaluate","(IIII[IJJ)J"),
            (policy,"nativeFields","(IIII[C)[B"),
            (policy,"nativePacket","(IIII[B)[B")})
        self.assertFalse(any(owner.startswith("Lcom/hkmc/") or method in
                             ("transact", "newInstance", "setInt", "addListener", "linkToDeath")
                             for owner, method, _ in image.method_ids))
        # No dynamic loading in DTbtBinder itself. Exactly the shared loader and
        # two public entry points of WirelessPolicy may cross this boundary.
        loads, calls = set(), set()
        for owner, cls in image.classes.items():
            for (name,_), method in cls.methods.items():
                for _, _, (target, func, _) in _iter_method_ops(image, method.code_off)[1]:
                    if func == "loadLibrary" or (func == "load" and target != "Lkr/danpung/dtbt/ClusterProbe;"):
                        loads.add((owner,name,target,func))
                    if owner != policy and target == policy:
                        calls.add((owner,func))
        self.assertEqual(loads, {(policy,"refresh","Ljava/lang/System;",op) for op in ("load","loadLibrary")})
        self.assertEqual(calls, {("Lkr/danpung/dtbt/TbtFrame;",op) for op in ("decide","packet")})
        if archive or os.getenv("DANPUNG_ENJARIFY_PATH"):
            restored = self.root / "binder.jar"
            translate_rail(dex, "DTbtBinder", restored, roots=("kr/danpung/dtbt/", policy[1:-1]))
            self.run_bridge(restored)
            self.run_primary(restored)
            self.missing_policy(restored)


if __name__ == "__main__":
    unittest.main()
