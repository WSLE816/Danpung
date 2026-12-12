"""실제 ARM 조사기를 Linux 사용자 네임스페이스 안의 차량 파일시스템 모형에서 실행한다."""
import hashlib
import hmac
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
MKKEY = bytes(range(32))


def identifier(domain, value):
    return hmac.new(MKKEY, domain.encode() + b"\0" + value.encode(), hashlib.md5).hexdigest()


class StorageTreeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.qemu = os.environ.get("DANPUNG_TEST_QEMU") or shutil.which("qemu-arm-static")
        cls.template = Path(os.environ.get("DANPUNG_TEST_STORAGE_EXE",
                                           ROOT / "src/kr-livepatch/prebuilt/lp-danpung.tpl"))
        if not cls.qemu or not shutil.which("unshare") or not shutil.which("chroot"):
            raise unittest.SkipTest("Linux 사용자 네임스페이스와 정적 ARM QEMU 필요")
        check = subprocess.run(["unshare", "-Ur", "true"], capture_output=True)
        if check.returncode:
            raise unittest.SkipTest("Linux 사용자 네임스페이스 비활성")

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        dev = self.root.stat().st_dev
        self.dev = f"{os.major(dev)}:{os.minor(dev)}"
        if os.major(dev) == 0:
            self.skipTest("실제 블록 파일시스템에 위치한 임시 디렉터리 필요")
        self.offline = f"{os.major(dev)}:{os.minor(dev) + 1}"
        for directory in ("proc/self", "sys/dev/block", "data/nemesis", "data/tmpmount",
                          "data/bind", "data/removable", "data/loop", "mnt/alias"):
            (self.root / directory).mkdir(parents=True)
        self.key = self.root / "data/nemesis/danpung-storage.key"
        self.key.write_bytes(MKKEY)
        self.key.chmod(0o600)
        shutil.copyfile(self.template, self.root / "lp")
        shutil.copyfile(self.qemu, self.root / "qemu")
        for name in ("qemu", "lp"):
            (self.root / name).chmod(0o755)
        for identifier_, disk, partition in [(self.dev, "platform/mmc", "p1"),
                                              (self.offline, "platform/mmc", "p2"),
                                              ("8:254", "platform/usb1", "p1")]:
            diskpath = self.root / "sys/devices" / disk
            partpath = diskpath / partition
            partpath.mkdir(parents=True)
            (diskpath / "removable").write_text("0\n")
            (partpath / "partition").write_text("1\n")
            (partpath / "size").write_text("16777217\n")  # odd sector count and > 4 GiB
            link = self.root / "sys/dev/block" / identifier_
            link.symlink_to(os.path.relpath(partpath, link.parent))
        self.mountinfo = self.root / "proc/self/mountinfo"
        self.mountinfo.write_text(
            f"12 1 {self.dev} / /data rw - ext4 /dev/block/int rw\n"
            f"14 1 {self.dev} / /mnt/alias rw - ext4 /dev/block/int rw\n"
            f"15 12 {self.dev} /source /data/bind rw - ext4 /dev/block/int rw\n"
            "16 12 8:254 / /data/removable rw - vfat /dev/block/sd rw\n"
            "17 12 0:80 / /data/tmpmount rw - tmpfs none rw\n")
        (self.root / "proc/partitions").write_text(
            "major minor  #blocks  name\n\n"
            + "".join(f"{device.replace(':', ' ')} 8388608 opaque\n"
                      for device in (self.dev, self.offline, "8:254")))
        for dir_ in ("mnt/alias", "data/bind", "data/removable", "data/tmpmount"):
            (self.root / dir_ / "outside_name").write_text("outside contents")
        for name in ("bind", "removable", "tmpmount"):
            lower = self.root / "mnt/alias" / name
            lower.mkdir()
            (lower / "underlying").write_text("KERNEL LOWER VIEW")
        self.private = self.root / "data" / "private\tname"
        self.private.write_bytes(b"DO NOT EXPORT FILE CONTENT")
        os.link(self.private, self.root / "data/hardlink")
        (self.root / "data/loop/up").symlink_to("/data")
        self.sparse = self.root / "data/large"
        with self.sparse.open("wb") as stream:
            stream.truncate(5 * 1024 ** 3 + 123)

    def run_helper(self, rc):
        result = subprocess.run(["unshare", "-Ur", "chroot", str(self.root),
                                 "/qemu", "/lp", "storage-tree"],
                                capture_output=True, timeout=20)
        self.assertEqual(result.returncode, rc, (result.stdout[-1500:], result.stderr))
        return result.stdout.decode("ascii")

    def test_complete_private_regular_sparse_hardlink_and_mounts(self):
        text = self.run_helper(0)
        self.assertNotIn("private", text)
        self.assertNotIn("DO NOT", text)
        self.assertNotIn("outside", text)
        rows = [line.split("\t") for line in text.splitlines()]
        self.assertEqual(rows[0], ["H", "1", identifier("key-id", "storage-tree-v1")])
        self.assertIn(["P", self.dev, str(16777217 * 512), "mounted"], rows)
        self.assertIn(["P", self.offline, str(16777217 * 512), "unmounted"], rows)
        self.assertFalse(any("8:254" in row for row in rows))
        vols = [r for r in rows if r[0] == "V"]
        self.assertEqual(len(vols), 1)
        self.assertEqual(vols[0][1:3], [self.dev, "/data"])
        sysfs = os.statvfs(self.root)
        self.assertEqual(int(vols[0][3]), sysfs.f_frsize * sysfs.f_blocks)
        self.assertLessEqual(int(vols[0][4]) + int(vols[0][5]), int(vols[0][3]))
        files = {r[2]: r for r in rows if r[0] == "F"}
        self.assertEqual(rows[-1], ["Z", "complete", "1", str(len(files)), "0"])
        self.assertLess(rows.index(vols[0]), next(i for i,r in enumerate(rows) if r[0] == "F"))
        self.assertEqual(sum(r[0] == "A" for r in rows), 2)
        def path(name):
            return "/data/~" + identifier("path", "/data/" + name)
        self.assertEqual(files[path("private\tname")][3:], files[path("hardlink")][3:])
        self.assertEqual(files[path("hardlink")][-1], "2")
        self.assertEqual(files[path("large")][4:6],
                         [str(self.sparse.stat().st_size), str(self.sparse.stat().st_blocks * 512)])
        self.assertTrue(any(r[3] == "l" for r in files.values()))
        for directory in ("tmpmount", "bind", "removable"):
            prefix = "/data/" + directory + "/"
            self.assertIn(path(directory) + "/~" + identifier("path", prefix + "underlying"), files)
            self.assertNotIn(path(directory) + "/~" + identifier("path", prefix + "outside_name"), files)
        self.assertIn("/data/nemesis/danpung-storage.key", files)
        self.assertEqual(set(files), {r.split("\t")[2] for r in self.run_helper(0).splitlines()
                                      if r.startswith("F\t")})

    def test_unusable_secret_and_partial_read(self):
        self.key.chmod(0o644)
        self.assertEqual(self.run_helper(4), "")
        self.key.chmod(0o600)
        (self.root / "proc/partitions").unlink()
        text = self.run_helper(3)
        self.assertIn("E\t-\t-\tpartitions_read\n", text)
        self.assertTrue(text.splitlines()[-1].startswith("Z\tpartial\t1\t"))
        self.mountinfo.write_text("malformed\n")
        result = self.run_helper(4)
        self.assertIn("mountinfo_format", result)
        self.assertNotIn("\nZ\t", result)

    def test_covered_and_stacked_mounts_do_not_report_complete(self):
        (self.root / "mnt/alias/tmpmount/underlying").unlink()
        (self.root / "mnt/alias/tmpmount").rmdir()
        partial = self.run_helper(3)
        self.assertIn("covered_mount\n", partial)
        self.mountinfo.write_text(
            f"12 1 {self.dev} / /data rw - ext4 /dev/block/int rw\n"
            f"13 1 {self.dev} /lower/subtree /data rw - ext4 /dev/block/int rw\n")
        stacked = self.run_helper(3)
        self.assertIn("stacked_mount\n", stacked)
        self.assertFalse(any(line.startswith("F\t") for line in stacked.splitlines()))
        # A clean alternate root exposes the backing tree and replaces the ambiguous path.
        with self.mountinfo.open("a") as f:
            f.write(f"14 1 {self.dev} / /mnt/alias rw - ext4 /dev/block/int rw\n")
        recovered = self.run_helper(0)
        self.assertNotIn("stacked_mount", recovered)
        self.assertIn("\nF\t", recovered)

    def test_untrusted_regular_output_and_write_error(self):
        cmd = ["unshare", "-Ur", "chroot", str(self.root), "/qemu", "/lp", "storage-tree"]
        with (self.root / "data/should-stay-empty").open("wb") as dest:
            self.assertEqual(subprocess.run(cmd, stdout=dest, timeout=15).returncode, 4)
            self.assertEqual(dest.tell(), 0)
        with open("/dev/full", "wb") as dest:
            self.assertEqual(subprocess.run(cmd, stdout=dest, timeout=15).returncode, 4)

    def test_stacked_child_mount_wins_without_fdinfo_mount_id(self):
        # KitKat's 3.10 fdinfo has no mnt_id. The mount IDs supply independent
        # evidence of the top view when it is a descendant of all competing views.
        self.mountinfo.write_text(
            f"12 1 {self.dev} /older /data rw - ext4 /dev/block/int rw\n"
            f"13 12 {self.dev} / /data rw - ext4 /dev/block/int rw\n")
        rows = self.run_helper(0).splitlines()
        self.assertEqual(sum(row.startswith("V\t") for row in rows), 1)
        self.assertTrue(any(row.startswith("F\t") for row in rows))
        self.assertFalse(any("stacked_mount" in row for row in rows))


if __name__ == "__main__":
    unittest.main()
