"""독립 브리지의 실제 Java 진입점, OEM 쓰기 가드, 배포 DEX 경계를 검사한다."""
import json
import os
from pathlib import Path
import re
import socket
import struct
import subprocess
import tempfile
import unittest
import zipfile

from toolchain.chain.dalvik_verify import DexImage


ROOT = Path(__file__).resolve().parents[2]
MODULE = ROOT / "src/dp-climate-binder"
MAIN = "kr.danpung.dclimate.DClimateBinderMain"
MEMBER = "dp-manager/DClimateBinder.jar"


class BinderArtifactTest(unittest.TestCase):
    def test_hello_bitmap_has_same_order_and_signatures_as_dcore(self):
        rust = (ROOT / "src/d-native/crates/d-climate-wire/src/oem.rs").read_text(encoding="utf-8")
        java = (MODULE / "kr/danpung/dclimate/DClimateProtocol.java").read_text(encoding="utf-8")
        contract = re.findall(r'= (0x\w+), (?:true|false), \d+, "(\w+)", "([^"]+)";', rust)
        bindings = re.findall(r'new Method\((0x\w+), "(\w+)", "([^"]+)"\)', java)
        self.assertEqual(len(contract), 46)
        self.assertEqual(bindings, contract)

    def test_packaged_dex_has_no_app_or_jni_dependency(self):
        mapping = json.loads((ROOT / "packaging/files.json").read_text(encoding="utf-8"))
        with zipfile.ZipFile(ROOT / mapping[MEMBER]) as jar:
            self.assertEqual(jar.namelist(), ["classes.dex"])
            dex = DexImage(jar.read("classes.dex"), verify_header=True)
        package = "Lkr/danpung/dclimate/"
        self.assertTrue(all(cls.startswith(package) for cls in dex.classes))
        main = dex.classes[package + "DClimateBinderMain;"].methods[("main", "([Ljava/lang/String;)V")]
        self.assertEqual(main.access_flags & 9, 9)
        self.assertFalse(any(m.access_flags & 0x100 for cls in dex.classes.values() for m in cls.methods.values()))
        self.assertFalse(any(t for t in dex.types if "Lkr/danpung/" in t and package not in t))
        self.assertFalse(any(owner == "Ljava/lang/System;" and name in ("load", "loadLibrary")
                             for owner, name, _ in dex.method_ids))


class BinderJvmTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        android_home = os.environ.get("ANDROID_HOME")
        cached = Path.home() / ".cache/danpung/android/android.jar"
        sdk = Path(android_home) / "platforms/android-18/android.jar" if android_home else cached
        cls.android = Path(os.environ.get("DANPUNG_ANDROID_JAR", sdk))
        tmp = tempfile.TemporaryDirectory(prefix="dp-binder-jvm-")
        cls.addClassCleanup(tmp.cleanup)
        cls.classes = Path(tmp.name)
        sources = sorted((MODULE / "kr").rglob("*.java"))
        opts = ["javac", "-encoding", "UTF-8", "-d", str(cls.classes)]
        subprocess.run([*opts, "-classpath", cls.android, *sources, ROOT / "tests/core/dclimate/DClimateBinderFixture.java"],
                       check=True)
        # app_process 시작 중 라이브러리가 System.out을 사용하더라도 DCB1에는 들어갈 수 없다.
        logger = cls.classes / "Log.java"
        logger.write_text(
            'package android.util; public class Log { public static int i(String tag, String msg) {'
            ' if (Boolean.getBoolean("test.noisy.stdout")) System.out.println(msg); return 0; } }',
            encoding="utf-8")
        subprocess.run([*opts, ROOT / "tests/climate/stubs/android/os/SystemClock.java", logger], check=True)
        cls.java = ["java", "-classpath", os.pathsep.join(map(str, (cls.classes, cls.android)))]

    def test_oem_guards_stream_framing_and_listener_lifecycle(self):
        subprocess.run([*self.java, "kr.danpung.dclimate.DClimateBinderFixture"], check=True, timeout=30)

    def test_callback_leaves_without_waiting_for_the_idle_poll(self):
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", self.classes, "-classpath",
                        os.pathsep.join(map(str, (self.classes, self.android))),
                        ROOT / "tests/climate/BinderWakeTest.java"], check=True)
        subprocess.run([*self.java, "kr.danpung.dclimate.BinderWakeTest"], check=True, timeout=120)

    def test_temperature_reply_preserves_v2_size_and_legacy_method_slot(self):
        fixture = self.classes / "RangeReply.java"
        fixture.write_text(
            'package kr.danpung.dclimate; class RangeReply {'
            ' public static void main(String[] a) throws Exception {'
            ' System.out.write(DClimateProtocol.result(7, DClimateProtocol.OK, 1, 0));'
            ' System.out.write(DClimateProtocol.rangeResult(8, 1, -1, 0));'
            ' }}', encoding="ascii")
        subprocess.run(["javac", "-d", self.classes, "-classpath", self.classes, fixture], check=True)
        actual = subprocess.check_output([*self.java, "kr.danpung.dclimate.RangeReply"], timeout=10)
        header = struct.pack("<4sBBH", b"DCB1", 2, 0x41, 41)
        expected = (header + struct.pack("<iiBi28x", 7, 0, 1, 0)
                    + header + struct.pack("<iiBiii20x", 8, 0, 3, 1, -1, 0))
        self.assertEqual(actual, expected)

    @unittest.skipUnless(os.name == "posix", "상속된 Unix socketpair FD는 POSIX에서 검사한다")
    def test_main_inherited_stdio_starts_without_android_services(self):
        parent, child = socket.socketpair()
        with parent, child:
            parent.settimeout(10)
            with subprocess.Popen([*self.java, "-Dtest.noisy.stdout=true", MAIN], stdin=child, stdout=child,
                                  stderr=subprocess.PIPE) as process:
                child.close()
                try:
                    parent.shutdown(socket.SHUT_WR)
                    with parent.makefile("rb") as frames:
                        # OEM 서비스가 없는 호스트에서도 능력 비트 0인 HELLO 한 개만 기록한다.
                        self.assertEqual(frames.read(24), struct.pack("<4sBBHQQ", b"DCB1", 2, 1, 16, 0, 0))
                        self.assertEqual(frames.read(1), b"")
                    _, stderr = process.communicate(timeout=5)
                    self.assertEqual(process.returncode, 0, stderr)
                    self.assertIn(b"climbridge v=1 side=binder stage=start ", stderr)
                    self.assertIn(b"climbridge v=1 side=binder stage=closed ", stderr)
                finally:
                    if process.poll() is None:
                        process.kill()
