"""JVM이 실제 작성한 DLanes 파일을 출고 ARM ctl과 KitKat 셸에 함께 전달한다."""
from pathlib import Path
import select
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core import test_dpctl_parity as parity


class DLanesFuseIntegration(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        parity.DCoreParity.setUpClass()
        cls.addClassCleanup(parity.DCoreParity.doClassCleanups)
        cls.controller = parity.DCoreParity()
        compiled = tempfile.TemporaryDirectory()
        cls.addClassCleanup(compiled.cleanup)
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", compiled.name,
                        ROOT / "src/kr-lanes/NativeFiles.java",
                        ROOT / "src/kr-lanes/DLanesBridge.java", ROOT / "src/kr-lanes/DLanesCodec.java",
                        ROOT / "tests/lanes/RuntimeFixture.java", ROOT / "tests/lanes/HostDLanesFuseTest.java"], check=True, timeout=45)
        cls.writer = ["java", "-cp", compiled.name, "kr.danpung.dnative.HostDLanesFuseTest", "records"]

    def prepare(self, f, pkg):
        data = f.root / "data/data"
        app = data / pkg / "files"
        app.mkdir(parents=True, exist_ok=True)
        cmdline = f.root / "proc/self/cmdline"
        cmdline.parent.mkdir(exist_ok=True)
        cmdline.write_bytes(pkg.encode() + b":renderer\0")
        proc = f.root / "data/proc"
        if not proc.exists():
            proc.symlink_to(f.root / "proc", target_is_directory=True)
        library = f.root / "system/lib/libDLanes.so"
        library.parent.mkdir(parents=True, exist_ok=True)
        library.touch()
        f.env.update(DANPUNG_DATA_ROOT=str(data), DANPUNG_SYSTEM_ROOT=str(f.root / "system"))
        return app

    def records(self, f, pkg, mode, state):
        subprocess.run([*self.writer, f.root / "data", pkg, mode, state], check=True, timeout=15)

    def ui(self, f, fused):
        for native in (False, True):
            # 설치된 DCore가 있어도 셸 UI와 직접 ARM UI를 각각 실행한다.
            flag = f.conf / "DCorectl.off"
            force_shell = not native and not flag.exists()
            if force_shell:
                flag.touch()
            try:
                result = self.controller.invoke(f, ["ui-state"], native)
            finally:
                if force_shell:
                    flag.unlink()
            self.assertEqual(result.returncode, 0, result.stdout)
            lines = [line for line in result.stdout.splitlines()
                     if line.startswith((b"d_fused=", b"d_state="))]
            climate = b"ready" if (f.manager.parent / "bin/DCore").is_file() else b"absent"
            self.assertEqual(lines, [
                b"d_fused=DLanes" if fused else b"d_fused=none",
                (b"d_state=DLanes:fused" if fused else b"d_state=DLanes:ready")
                + b",DClimate:" + climate + b",DCarPlay:absent,DAA:absent",
            ])

    def reset(self, f, native):
        if not native:
            (f.conf / "DCorectl.off").touch()
        result = self.controller.invoke(f, ["d-reset"], native)
        self.assertEqual(result.returncode, 0, result.stdout)
        self.ui(f, False)

    def test_four_packages_real_records(self):
        boot = parity.BOOT.encode("ascii")
        with parity.fixture() as f:
            self.controller.install_dcore_wrapper(f)
            for pkg in parity.LANE_PACKAGES:
                with self.subTest(pkg=pkg):
                    app = self.prepare(f, pkg)
                    self.records(f, pkg, "fail", "absent")
                    self.assertEqual((app / "d_lanes.loading").read_bytes(), b"v=1 boot=" + boot + b"\n")
                    self.assertEqual((app / "d_lanes.starts").read_bytes(), boot + b" 100 1\n")
                    self.ui(f, True)
                    self.reset(f, False)
                    for count in (1, 2):
                        self.records(f, pkg, "session", "on")
                        self.assertEqual((app / "d_lanes.sess_guard").read_bytes(),
                                         boot + f" {count} 100\n".encode())
                        self.ui(f, False)
                    self.records(f, pkg, "start", "fused")
                    self.assertEqual((app / "d_lanes.sess_guard").read_bytes(), boot + b" 2 0\n")
                    self.ui(f, True)
                    self.reset(f, True)
                    for count in (1, 2, 3):
                        self.records(f, pkg, "start", "fused" if count == 3 else "on")
                        self.assertEqual((app / "d_lanes.starts").read_bytes(),
                                         boot + f" 100 {count}\n".encode())
                        self.ui(f, count == 3)
                    self.reset(f, False)
                    self.assertEqual([p.name for p in app.iterdir()], ["d_lanes.lock"])
            f.install("preun.sh", f.scripts["preun.sh"])
            f.run_script("preun.sh")
            for pkg in parity.LANE_PACKAGES:
                self.assertEqual(list((f.root / "data/data" / pkg / "files").iterdir()), [])

    def test_reset_preserves_active_java_lock(self):
        import fcntl

        for mode in ("native", "shell-helper", "shell-only"):
            with self.subTest(mode=mode), parity.fixture() as f:
                native = mode == "native"
                pkg = parity.LANE_PACKAGES[-1]
                other = self.prepare(f, parity.LANE_PACKAGES[0])
                self.records(f, parity.LANE_PACKAGES[0], "start", "on")
                app = self.prepare(f, pkg)
                if mode == "shell-helper":
                    self.controller.install_dcore_wrapper(f)
                if not native:
                    (f.conf / "DCorectl.off").touch()
                for directory in (app, other):
                    for suffix in (".tmp", ".new"):
                        (directory / ("d_lanes.starts" + suffix)).write_bytes(b"writing")
                (f.conf / "dcrash.health").write_text(f"{parity.BOOT} 2\n")
                with subprocess.Popen(
                        [*self.writer, f.root / "data", pkg, "pause", "on"], stdin=subprocess.PIPE,
                        stdout=subprocess.PIPE) as writer:
                    try:
                        self.assertTrue(select.select([writer.stdout], [], [], 15)[0])
                        self.assertEqual(writer.stdout.readline(), b"locked\n")
                        lock = app / "d_lanes.lock"
                        before = lock.stat()
                        snapshots = [parity.files(d) for d in (app, other, f.conf)]
                        refused = self.controller.invoke(f, ["d-reset"], native)
                        self.assertNotEqual(refused.returncode, 0)
                        self.assertEqual([parity.files(d) for d in (app, other, f.conf)], snapshots)
                        after = lock.stat()
                        self.assertEqual((before.st_dev, before.st_ino), (after.st_dev, after.st_ino))
                        with lock.open("r+b") as competitor:
                            with self.assertRaises(BlockingIOError):
                                fcntl.lockf(competitor, fcntl.LOCK_EX | fcntl.LOCK_NB)
                            writer.communicate(input=b"x", timeout=15)
                            self.assertEqual(writer.returncode, 0)
                            fcntl.lockf(competitor, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    finally:
                        if writer.poll() is None:
                            writer.kill()
                if mode == "shell-only":
                    remaining = [parity.files(d) for d in (app, other, f.conf)]
                    self.assertNotEqual(self.controller.invoke(f, ["d-reset"], False).returncode, 0)
                    self.assertEqual([parity.files(d) for d in (app, other, f.conf)], remaining)
                    self.controller.install_dcore_wrapper(f)
                self.reset(f, native)
                self.assertEqual(set(parity.files(app)), {"d_lanes.lock"})
                self.assertEqual(set(parity.files(other)), {"d_lanes.lock"})
                self.assertFalse((f.conf / "dcrash.health").exists())


def load_tests(loader, suite, pattern):
    return parity.wsl_suite(suite, __file__)


if __name__ == "__main__":
    unittest.main()
