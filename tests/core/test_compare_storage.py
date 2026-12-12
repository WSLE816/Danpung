"""저장본 비교에서 하드링크·부분 기록·경로 키 변경으로 인한 오판을 방지한다."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
KEY = "1" * 32


def snapshot(folder, used, rows, *, key=KEY, state="complete", vol="179:7"):
    folder.mkdir()
    lines = [f"H\t1\t{key}", f"V\t{vol}\t/data\t1000000\t{used}\t{1000000-used}"]
    for path, kind, logical, allocated, inode, nlink in rows:
        lines.append(f"F\t{vol}\t{path}\t{kind}\t{logical}\t{allocated}\t{inode}\t{nlink}")
    if state is not None:
        errors = int(state == "partial")
        if errors:
            lines.append(f"E\t{vol}\t/data\tstat")
        lines.append(f"Z\t{state}\t1\t{len(rows)}\t{errors}")
    (folder / "storage-tree.tsv").write_text("\n".join(lines) + "\n", encoding="ascii")


class CompareTest(unittest.TestCase):
    def compare(self, old, new, *args, ok=True):
        cmd = [sys.executable, "-X", "utf8", "-B", str(ROOT / "tools/compare_storage.py"),
               str(old), str(new), *args]
        result = subprocess.run(cmd, capture_output=True, encoding="utf-8", timeout=15)
        self.assertEqual(result.returncode == 0, ok, result.stderr)
        return result.stdout if ok else result.stderr

    def test_hardlink_sparse_and_volume_renumber(self):
        with tempfile.TemporaryDirectory() as tmp:
            old, new = (Path(tmp) / n for n in ("before", "after"))
            before = [("/data/nemesis", "d", 16, 512, 3, 2),
                      ("/data/nemesis/a", "f", 102400, 512, 10, 2),
                      ("/data/nemesis/b", "f", 102400, 512, 10, 2)]
            after = [before[0], ("/data/nemesis/a", "f", 1048576, 1024, 10, 2),
                     ("/data/nemesis/b", "f", 1048576, 1024, 10, 2),
                     ("/data/nemesis/new", "f", 65536, 0, 11, 1)]
            snapshot(old, 4096, before)
            snapshot(new, 4608, after, vol="179:12")
            out = self.compare(old, new)
            self.assertIn("증감 +512 B", out)
            self.assertIn("폴더 합계  +512 B", out)
            self.assertEqual(out.count("파일 변경"), 1)
            self.assertNotIn("65,536 B", out)

    def test_new_hardlink_name_does_not_allocate_another_copy(self):
        with tempfile.TemporaryDirectory() as tmp:
            before, after = (Path(tmp) / n for n in ("old", "more_names"))
            snapshot(before, 4096, [("/data/b", "f", 2000, 4096, 10, 1)])
            snapshot(after, 4096, [("/data/b", "f", 2000, 4096, 10, 2),
                                   ("/data/a", "f", 2000, 4096, 10, 2)])
            out = self.compare(before, after)
            self.assertIn("증감 0 B", out)
            self.assertNotIn("파일 추가", out)
            self.assertNotIn("파일 변경", out)

    def test_partial_and_changed_key(self):
        with tempfile.TemporaryDirectory() as tmp:
            old, partial, interrupted, other = (Path(tmp) / n for n in ("old","partial","cut","other"))
            first = [("/data/a", "f", 1, 512, 11, 1), ("/data/b", "f", 1, 512, 12, 1)]
            second = [("/data/b", "f", 2000, 1024, 12, 1)]
            snapshot(old, 4096, first)
            snapshot(partial, 4608, second, state="partial")
            snapshot(interrupted, 4608, second, state=None)
            snapshot(other, 4608, second, key="2"*32)
            for directory in (partial, interrupted):
                out = self.compare(old, directory)
                self.assertIn("파일 변경  +512 B", out)
                self.assertNotIn("파일 삭제", out)
                self.assertNotIn("\n  폴더 합계", out)
            out = self.compare(old, other)
            self.assertIn("경로 비교 키가 달라", out)
            self.assertNotIn("파일 변경", out)

    def test_forged_complete_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            old = Path(tmp) / "old"
            snapshot(old, 0, [])
            file = old / "storage-tree.tsv"
            file.write_text(file.read_text().replace("complete\t1\t0", "complete\t1\t3"))
            self.assertIn("집계 불일치", self.compare(old, old, ok=False))

    def test_unpublished_footer_does_not_confirm_deletion(self):
        with tempfile.TemporaryDirectory() as tmp:
            before, after = (Path(tmp) / n for n in ("old", "unconfirmed"))
            snapshot(before, 512, [("/data/a", "f", 1, 512, 11, 1)])
            snapshot(after, 0, [])
            (after / "storage-tree.tsv").rename(after / "storage-tree.tsv.partial")
            out = self.compare(before, after)
            self.assertIn("interrupted", out)
            self.assertNotIn("파일 삭제", out)

    def test_unmounted_and_single_tree(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "storage-tree.tsv"
            path.write_text(f"H\t1\t{KEY}\nP\t179:10\t8589934592\tunmounted\n"
                            "A\t179:7\t/mirror\nV\t179:7\t/data\t1048576\t4096\t1000000\n"
                            "F\t179:7\t/data/cache\td\t64\t512\t3\t2\n"
                            "F\t179:7\t/data/cache/a\tf\t4096\t512\t10\t2\n"
                            "F\t179:7\t/data/cache/b\tf\t4096\t512\t10\t2\n"
                            "F\t179:7\t/mirror/test\tf\t8\t512\t25\t1\n"
                            "Z\tcomplete\t1\t4\t0\n", encoding="ascii")
            cmd = [sys.executable, "-X", "utf8", "-B", str(ROOT / "tools/compare_storage.py"), str(path)]
            out = subprocess.run(cmd, capture_output=True, encoding="utf-8", check=True, timeout=15).stdout
            self.assertIn("8,589,934,592 B", out)
            self.assertIn("합계 1,024 B", out)
            self.assertEqual(out.count("(하드링크 중복)"), 1)
            self.assertIn("/mirror/test", out)

    def test_unrelated_gaps_preserve_added_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            old, new = (Path(tmp) / n for n in ("before","after"))
            snapshot(old, 4096, [], state="partial")
            path = old / "storage-tree.tsv"
            path.write_text(path.read_text().replace("\t/data\tstat", "\t/data/hidden\tcovered_mount"))
            snapshot(new, 5120, [("/data/cache/new","f",1,512,10,1),
                                  ("/data/hidden/possible","f",1,512,11,1)])
            out = self.compare(old, new)
            self.assertIn("/data/cache/new", out)
            self.assertIn("폴더 합계  +512 B", out)
            self.assertNotIn("/data/hidden/possible", out)

    def test_reinstalled_key_compares_fixed_folder_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            before, after = (Path(tmp) / n for n in ("before", "after"))
            folder = ("/data/nemesis", "d", 0, 0, 1, 2)
            snapshot(before, 1024, [folder, ("/data/nemesis/~"+"a"*32, "f", 1, 512, 2, 1)])
            snapshot(after, 1536, [folder, ("/data/nemesis/~"+"b"*32, "f", 1, 1024, 2, 1)], key="2"*32)
            out = self.compare(before, after)
            self.assertIn("고정 폴더 합계  +512 B", out)
            self.assertNotIn("/~", out)


if __name__ == "__main__":
    unittest.main()
