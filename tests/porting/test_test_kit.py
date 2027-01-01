# SPDX-License-Identifier: GPL-3.0-or-later
"""시험 묶음: 빠지거나 바뀌거나 더해지거나 다른 소스로 만든 묶음을 거절하고, 시험 단계의 컴파일러 호출을 막는다."""
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
import cp_history_check as history  # noqa: E402
import test_kit  # noqa: E402

SOURCE = {"commit": "a" * 40, "changes": "0" * 64}


class KitFolder(unittest.TestCase):
    def setUp(self):
        self.work = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.kit = self.work / "chain" / test_kit.FOLDER
        for name in (*test_kit.PROGRAMS, "java/one.zip"):
            (self.kit / name).parent.mkdir(parents=True, exist_ok=True)
            (self.kit / name).write_bytes(name.encode())
        self.write()
        for cached in (test_kit.opened, test_kit.take):
            cached.cache_clear()
            self.addCleanup(cached.cache_clear)

    def write(self, **changes):
        files = {p.relative_to(self.kit).as_posix(): {"size": p.stat().st_size, "sha256": test_kit.sha(p.read_bytes())}
                 for p in self.kit.rglob("*") if p.is_file() and p.name != test_kit.INDEX}
        (self.kit / test_kit.INDEX).write_text(json.dumps(
            {"schema": 1, "source": SOURCE, "tools": {}, "files": files, **changes}), encoding="utf-8")

    def using(self, source=SOURCE, **env):
        """WSL의 시험 과정처럼 묶음만 쓰게 한다."""
        for change in (patch.object(test_kit.sys, "platform", "linux"), patch.object(test_kit, "source_state", return_value=source),
                       patch.dict(os.environ, env)):
            self.enterContext(change)
        for name in ("DANPUNG_CHAIN_OUT", test_kit.CHAIN, test_kit.RECORD):
            if name not in env:
                os.environ.pop(name, None)


class KitCheckTests(KitFolder):
    def test_linux_assembly_compiles_smali_but_qualification_only_unpacks(self):
        self.using()
        output, stubs = self.work / "second", self.work / "stubs"
        with patch("tools.build.compile_smali") as compile_smali:
            test_kit.build_second_smali(output, stubs)
            compile_smali.assert_called_once_with(output, stubs)
            compile_smali.reset_mock()
            with self.assertRaisesRegex(SystemExit, "묶음이 없습니다"):
                test_kit.second_smali(output, stubs)
            with patch.object(test_kit, "take", return_value="packed") as take, \
                    patch.object(test_kit, "unpack") as unpack:
                test_kit.second_smali(output, stubs)
                take.assert_called_once_with(test_kit.SECOND_SMALI)
                unpack.assert_called_once_with("packed", output)
            compile_smali.assert_not_called()

    @unittest.skipUnless(os.name == "posix", "POSIX executable permissions")
    def test_standalone_guest_firmware_is_executable_after_copy(self):
        source = self.work / "firmware-test"
        source.write_bytes(b"#!/bin/sh\nexit 0\n")
        source.chmod(0o600)
        builder = Mock(spec=test_kit.Builder)
        builder.test_program.return_value = source
        test_kit.build_firmware(builder, self.kit)
        program = self.kit / "bin/firmware"
        self.assertEqual(program.read_bytes(), source.read_bytes())
        self.assertEqual(program.stat().st_mode & 0o777, 0o700)
        self.assertEqual(source.stat().st_mode & 0o777, 0o600)
        subprocess.run([program], check=True, timeout=10)

    def test_missing_changed_extra_and_stale_files_are_refused(self):
        self.assertEqual(set(test_kit.check(self.kit, SOURCE)["files"]), {*test_kit.PROGRAMS, "java/one.zip"})
        good = self.work / "good"
        shutil.copytree(self.kit, good)
        target = self.kit / "bin/DCore"

        def unlisted():
            target.unlink()
            self.write()

        for message, change in (
                ("빠진 파일 1개.*bin/DCore", target.unlink), ("빠진 파일 1개.*java/one", (self.kit / "java/one.zip").unlink),
                ("빠진 파일 1개.*bin/DCore", unlisted),
                ("바뀐 파일 1개.*bin/DCore", lambda: target.write_bytes(b"bin/DCorE")), ("바뀐 파일", lambda: target.write_bytes(b"")),
                ("목록에 없는 파일 1개.*lib/new.so", lambda: (self.kit / "lib/new.so").write_bytes(b"")),
                ("목록 형식", lambda: self.write(schema=2)), ("목록 형식", lambda: self.write(more=1)),
                ("다릅니다.*Windows에서", lambda: self.write(source=dict(SOURCE, commit="b" * 40))),
                ("다릅니다.*Windows에서", lambda: self.write(source=dict(SOURCE, changes="1" * 64))),
                ("묶음이 없습니다.*Windows에서", (self.kit / test_kit.INDEX).unlink)):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                change()
                test_kit.check(self.kit, SOURCE)
            shutil.rmtree(self.kit)
            shutil.copytree(good, self.kit)
        test_kit.check(self.kit, SOURCE)

    def test_a_test_without_a_usable_kit_stops_with_one_line(self):
        """대신 컴파일하지도, 건너뛰지도 않는다."""
        chain = {test_kit.CHAIN: str(self.kit.parent)}
        for message, env, change in (
                ("묶음이 없습니다.*Windows에서.*test_kit.py make", {}, None),
                ("묶음이 없습니다.*Windows에서.*test_kit.py make", {test_kit.CHAIN: str(self.work)}, None),
                ("이 컴파일이 없습니다: java/", chain, None),
                ("목록에 없는 파일", chain, lambda: (self.kit / "x").write_bytes(b""))):
            with self.subTest(message=message, env=env):
                test_kit.opened.cache_clear()
                self.using(**env)
                if change:
                    change()
                with patch.object(test_kit.subprocess, "run", side_effect=AssertionError("컴파일했다")), \
                        self.assertRaisesRegex(SystemExit, message) as stopped:
                    test_kit.javac(["-d", self.work, "A.java"], cwd=self.source("class A {}"))
                self.assertNotIn("\n", str(stopped.exception))

    def source(self, text, folder="src"):
        path = self.work / folder
        path.mkdir(exist_ok=True)
        (path / "A.java").write_text(text, encoding="utf-8")
        return path

    def test_a_file_changed_after_the_check_is_refused_at_use(self):
        self.using(**{test_kit.CHAIN: str(self.kit.parent)})
        self.assertEqual(test_kit.program("bin/DCore"), self.kit / "bin/DCore")
        (self.kit / "lib/libDAA.so").write_bytes(b"lib/libDAA.sO")
        with self.assertRaisesRegex(SystemExit, "바뀌었습니다: lib/libDAA.so"):
            test_kit.program("lib/libDAA.so")

    def test_the_same_compilation_has_one_name_wherever_it_runs(self):
        first, second = self.source("class A {}"), self.source("class A {}", "other")
        name = test_kit.java_name(["-g:none", "-cp", "lib", "-d", "out", "A.java"], first)
        self.assertEqual(name[1], first / "out")
        self.assertEqual(test_kit.java_name(["-g:none", "-cp", "lib", "-d", "new", str(second / "A.java")], second)[0], name[0])
        (second / "lib").mkdir()
        (second / "lib/B.class").write_bytes(b"b")
        for args in (["-g", "-cp", "lib", "-d", "out", "A.java"], ["-g:none", "-cp", "lib", "-d", "out", "A.java", "A.java"],
                     ["-g:none", "-cp", "lib", "-d", "out", "A.java"]):
            self.assertNotEqual(test_kit.java_name(args, second)[0], name[0])
        self.source("class A { int x; }")
        self.assertNotEqual(test_kit.java_name(["-g:none", "-cp", "lib", "-d", "out", "A.java"], first)[0], name[0])
        # Windows는 이름을 대소문자 구별 없이 정렬한다. 두 운영체제가 같은 순서로 적어야 한 묶음을 쓴다.
        for part in ("lib/a.class", "lib/kr/C.class", "lib/Kq.class"):
            (second / part).parent.mkdir(exist_ok=True)
            (second / part).write_bytes(b"x")
        self.assertEqual([row[0] for row in test_kit._class_path("lib", second)[0]],
                         ["B.class", "Kq.class", "a.class", "kr/C.class"])

    def test_classes_from_the_kit_are_still_judged_as_a_compilation(self):
        """회귀 검사기는 묶음에서 꺼낸 컴파일도 그 자리에서 한 것과 똑같이 기록한다."""
        source, out = self.source("class A {}"), self.work / "out"
        args = ["-d", str(out), "A.java"]
        classes = self.work / "classes"
        classes.mkdir()
        (classes / "A.class").write_bytes(b"class")
        test_kit.pack(classes, self.kit / test_kit.java_name(args, source)[0])
        self.write()
        self.using(**{test_kit.CHAIN: str(self.kit.parent)})
        with history.SubprocessTrace() as trace:
            trace.current = "a.test"
            self.assertEqual(test_kit.javac(args, cwd=source, check=True).returncode, 0)
            test_kit.program("lib/libDAA.so")
        self.assertEqual((out / "A.class").read_bytes(), b"class")
        java, rust = trace.events
        self.assertEqual((java["test"], java["argv"], java["cwd"]), ("a.test", ["javac", *args], str(source)))
        self.assertEqual([(history.is_compiling(e["argv"], e["env"]), history.compile_kind(e["argv"])) for e in (java, rust)],
                         [(True, "java"), (True, "rust")])
        self.assertEqual(trace.errors, [])


@unittest.skipUnless(os.name == "posix", "시험 단계는 Linux에서만 돈다")
class CompilerBlockTests(unittest.TestCase):
    CALL = "import sys; sys.path.insert(0, sys.argv[1]); import test_kit, subprocess; subprocess.run(sys.argv[2:])"

    def test_every_compiler_call_is_refused_and_recorded(self):
        with tempfile.TemporaryDirectory() as temp:
            log, before = Path(temp, "calls.log"), dict(os.environ)
            real = Path(temp, "jdk/javac")
            real.parent.mkdir()
            real.write_bytes(b"")

            def child(*command):
                return subprocess.run([sys.executable, "-B", "-c", self.CALL, str(ROOT / "tools"), *command],
                                      capture_output=True, text=True)

            with test_kit.no_compilers(Path(temp), log):
                self.assertEqual(os.environ[test_kit.CHAIN], temp)
                self.assertEqual(child("true").returncode, 0)
                self.assertFalse(log.exists())
                for count, command in enumerate((
                        ("cargo", "build"), ("rustc", "-V"), ("javac", "A.java"), (str(real), "A.java"),
                        ("java", "-cp", "tools.jar", "com.sun.tools." + "javac.Main", "A.java"))):
                    with self.subTest(command=command):
                        # 이 과정의 훅은 자식을 띄우는 명령줄의 이름도 보므로 자식 안에서 부르는 경우는 셸로 시작한다.
                        script = shlex.join([sys.executable, "-B", "-c", self.CALL, str(ROOT / "tools"), *command])
                        done = subprocess.run(["sh"], input=script, capture_output=True, text=True)
                        self.assertNotEqual(done.returncode, 0)
                        self.assertIn("시험 단계에서 컴파일러를 불렀습니다", done.stderr)
                        self.assertEqual(log.read_text(encoding="utf-8").splitlines()[count:], [" ".join(command)])
                with self.assertRaisesRegex(SystemExit, "컴파일러를"):
                    subprocess.run(["rustc", "-V"])
                for name in test_kit.COMPILERS:  # Python을 거치지 않는 호출은 PATH의 대역이 막는다.
                    done = subprocess.run(["sh", "-c", name + " x"], capture_output=True, text=True)
                    self.assertEqual((done.returncode, "실행하지 않습니다" in done.stderr), (1, True))
                    self.assertTrue(log.read_text(encoding="utf-8").endswith(name + " x\n"))
            self.assertEqual(dict(os.environ), before)
            size = log.stat().st_size
            test_kit._refuse("subprocess.Popen", ("javac", ["javac"], None, None))  # 밖에서는 막지 않는다.
            self.assertEqual(log.stat().st_size, size)


if __name__ == "__main__":
    unittest.main()
