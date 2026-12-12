"""누적 회귀 판정기(cp_history_check.py) 자체의 증명 무결성 음성 시험 (C-12 · C-25).

공개 시험 모듈(tests/core/cp_history_selfcheck.py)의 순수 판정 시험(합성 저장소·합성 사건)과 함께,
실제 run() 경로에 합성 시험 모듈과 합성 후보 ZIP을 넣어 다음을 확인한다.
- 활성 변형이 legacy/** 또는 비출고 소스를 컴파일하면 FAIL (UNSHIPPED_SOURCE_TESTED)
  · src/** 안의 미출고 죽은 .c · legacy/를 가리키는 임시 심볼릭 링크/정션 · java -cp … com.sun.tools.javac.Main
    래퍼 · cargo 경로 의존성 · 후보 ZIP source/에 없는 헤더(#include "…"/<…>) · .incbin 매크로 입력
- ORACLE_ONLY는 필수 변형 밖의 오라클 차분 변형만 쓸 수 있고, 필수 변형의 ORACLE_ONLY 자가 면제는 거부
- 정적 legacy/ 경로 리터럴(../legacy/ 포함)도 같은 판정으로 거부
- 저장소 밖 임시 사본(죽은 src·legacy 바이트), 프로세스 안 legacy/ 읽기(copytree·링크), executable=·shell=True의
  cd &&·os.system 실행, CPATH 주입, ccache·CC 래퍼 스크립트, 레이블 뒤·인라인 asm .incbin도 FAIL
- host-c 필수 변형이 통과했는데 추적된 C 컴파일이 0건이면 FAIL (COMPILE_EVENTS_MISSING)
- --strict-all-engines 실행에 --ledger 또는 --archive 누락 시 즉시 거부, 후보 ZIP의 백엔드 지문 불일치 거부
- third_party/ 1바이트 변조는 두 봉인 해시를 모두 바꾸고 legacy/ 변경은 바꾸지 않음
"""
from functools import lru_cache
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
sys.path[:0] = [str(TOOLS), str(ROOT)]
import cp_history_check as chk  # noqa: E402
import outer_sources  # noqa: E402

LEGACY_TOP = sorted(chk.EXCLUDED_TOP)[0]
R1_SAMPLE = ROOT / chk.R1_ORACLE / "dp-manager/native-health.sh"
HEADER = "\t".join(chk.BINDING_COLUMNS)
PROBE = "cp01_selfcheck_probe"
ORACLE = "cp01_selfcheck_oracle_diff"
MISSING = Path(tempfile.gettempdir()) / "danpung-selfcheck-missing"
# A real file under src/** that no outer source/ member and no DEX chain ships (dead for the history suite).
DEAD_C = ROOT / "src/ev6aac/ev6aac.c"
SHIPPED_C = ROOT / outer_sources.feature_files("iap2-session")["item_span.c"]


def binding_file(directory, role="SHIPPED_SOURCE", extra="", *, driver="host-c", archive_check="none"):
    path = Path(directory) / "binding.tsv"
    path.write_text(f"{HEADER}\n{PROBE}\tdex:HKMC_DiPO\t{driver}\t{role}\t{archive_check}\n{extra}",
                    encoding="utf-8", newline="\n")
    return path


def probe_suite(commands):
    """One test per (variant, argv): each spawns a (missing) tool; the trace records argv before resolution."""
    attrs = {}
    if len({variant for variant, _, _ in commands}) != len(commands):
        raise ValueError("probe variants must be unique (a later test would silently replace an earlier one)")
    for variant, argv, cwd in commands:
        def test(self, argv=argv, cwd=cwd):
            if callable(argv):  # in-process actions (copies, reads, os.system, shell=True ...) inside the test
                argv()
                return
            try:
                subprocess.run([str(a) for a in argv], cwd=cwd, check=False)
            except OSError:
                pass
        attrs["test_" + variant] = test
    return unittest.defaultTestLoader.loadTestsFromTestCase(type("Probe", (unittest.TestCase,), attrs))


def compile_probe(*inputs, tool="cc"):
    return [MISSING / tool, "-c", *map(str, inputs), "-o", os.devnull]


@lru_cache(maxsize=1)
def live_backend():
    return chk.backend_digest()


def candidate_zip(directory, *, drop=(), backend=None, include_d_native=False, tamper=None, include_receipt=True):
    """A minimal candidate ZIP: inner NEMESIS patch target for HKMC_DiPO, receipt and the generated source/."""
    pool = outer_sources.outer_sources() if include_d_native else outer_sources.native_porter_sources()
    unknown = (set(drop) | set(tamper or {})) - pool.keys()
    if unknown:
        raise ValueError(f"시험 후보에 없는 대응 소스 {sorted(unknown)}")
    sources = {m: d for m, d in pool.items() if m not in drop}
    for name, data in (tamper or {}).items():
        sources[name] = data
    inner = io.BytesIO()
    with zipfile.ZipFile(inner, "w") as z:
        z.writestr("NEMESIS.data", "[patch.5]\ntarget=/system/app/HKMC_DiPO.odex\n")
    receipt = {"backend_sources_sha256": backend if backend is not None else live_backend()}
    path = Path(directory) / "candidate.zip"
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("NEMESIS.data", "[nemesis]\n")
        z.writestr("packages/danpung.zip", inner.getvalue())
        if include_receipt:
            z.writestr("BUILD_RECEIPT.json", json.dumps(receipt))
        for name, data in sorted(sources.items()):
            z.writestr(name, data)
        z.writestr("source/SOURCES.sha256",
                   "".join(f"{hashlib.sha256(d).hexdigest()}  {n}\n" for n, d in sorted(sources.items())))
    return path


def link_dir(link, target):
    """Symlink, or an NTFS junction where Windows refuses unprivileged symlinks (never skipped)."""
    try:
        os.symlink(target, link, target_is_directory=True)
    except OSError:
        if os.name != "nt":
            raise
        import _winapi
        _winapi.CreateJunction(str(target), str(link))


class EndToEnd(unittest.TestCase):
    needed = {PROBE}

    def report(self, commands, role="SHIPPED_SOURCE", sources=None, archive=None, extra=""):
        commands = [(PROBE, c, None) if not isinstance(c, tuple) else c for c in commands]
        with tempfile.TemporaryDirectory() as tmp:
            return chk.run(archive, suite=probe_suite(commands), needed=self.needed,
                           binding_path=binding_file(tmp, role, extra),
                           module_sources=sources if sources is not None else {"probe": "x = 1\n"})

    def assert_fail(self, report, kinds):
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual({v["reason"] for v in report["binding_violations"]}, {chk.UNSHIPPED})
        self.assertEqual(sorted({v["kind"] for v in report["binding_violations"]}), sorted(kinds))

    def test_active_variant_compiling_legacy_oracle_fails(self):
        report = self.report([compile_probe(ROOT / LEGACY_TOP / "097r1" / "src" / "hooks.c")])
        self.assert_fail(report, [LEGACY_TOP])
        self.assertGreaterEqual(report["compile_events"], 1)

    def test_oracle_only_diff_variant_may_read_legacy(self):
        oracle = f"{ORACLE}\tnone\thost-c\tORACLE_ONLY\tnone\n"
        report = self.report([(ORACLE, R1_SAMPLE.read_bytes, None),
                              compile_probe(SHIPPED_C)], extra=oracle)
        self.assertEqual((report["status"], report["binding_violations"]), ("PASS", []))

    def test_required_variant_cannot_self_exempt_as_oracle_only(self):
        for role, artifact in (("ORACLE_ONLY", "dex:HKMC_DiPO"), ("ORACLE_ONLY", "none")):
            with self.subTest(role=role, artifact=artifact), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / "binding.tsv"
                path.write_text(f"{HEADER}\n{PROBE}\t{artifact}\thost-c\t{role}\tnone\n", encoding="utf-8",
                                newline="\n")
                with self.assertRaises(ValueError):
                    chk.run(suite=probe_suite([(PROBE, compile_probe("x.c"), None)]), needed=self.needed,
                            binding_path=path, module_sources={"probe": "x = 1\n"})

    def test_active_variant_compiling_unshipped_tree_fails(self):
        self.assert_fail(self.report([compile_probe(ROOT / "integrations" / "never-shipped.c")]), ["unshipped"])

    def test_dead_source_inside_src_fails_even_without_archive(self):
        # A retired input outside the shipped source map must still be rejected.
        report = self.report([compile_probe(ROOT / "src/kr-cpclimate/native/hooks_w4a_retired.c")])
        self.assert_fail(report, ["unshipped"])

    def test_boolean_flag_cannot_hide_the_next_input(self):
        # cc -s / -C are boolean: the following operand is still a compiled input (fail-closed arity).
        self.assert_fail(self.report([[MISSING / "cc", "-s", ROOT / LEGACY_TOP / "097r1" / "src" / "hooks.c"]]),
                         [LEGACY_TOP])
        self.assert_fail(self.report([[MISSING / "cc", "-C", ROOT / "src/kr-cpclimate/native/hooks_w4a_retired.c"]]),
                         ["unshipped"])

    def test_legacy_reached_through_temp_symlink_or_junction_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            link = Path(tmp) / "looks-temporary"
            inside = R1_SAMPLE
            link_dir(link, inside.parent)
            probe = link / inside.name
            self.assertTrue(probe.is_file())
            report = self.report([compile_probe(probe)])
            if os.name == "nt":
                os.rmdir(link)  # remove the junction itself, never its target
        self.assert_fail(report, [LEGACY_TOP])
        if os.name == "nt":  # extended-length prefix and case changes still resolve into legacy/**
            for alias in ("\\\\?\\" + str(inside), str(inside).replace("097r1", "097R1")):
                self.assert_fail(self.report([compile_probe(alias)]), [LEGACY_TOP])

    def test_javac_through_java_launcher_is_traced(self):
        stub = ROOT / "src/kr-lanes/stubs/android/os/SystemProperties.java"
        wrapper = [MISSING / "java", "-cp", MISSING, "com.sun.tools.javac.Main", "-d", MISSING, stub]
        self.assert_fail(self.report([wrapper]), ["unshipped"])
        # The same path handed to a plain program run is not a compilation.
        # Fail-closed: any program handed a .java operand compiles it (java -jar ecj.jar ...).
        self.assert_fail(self.report([[MISSING / "java", "-jar", MISSING / "ecj.jar", stub]]), ["unshipped"])
        plain = [MISSING / "java", "-cp", MISSING, "kr.danpung.Main", stub.parent]
        self.assertEqual(self.report([plain])["binding_violations"], [])

    def test_cargo_path_dependency_into_legacy_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            crate = Path(tmp) / "crate"
            (crate / "src").mkdir(parents=True)
            (crate / "src/lib.rs").write_text("#![no_std]\n", encoding="utf-8")
            oracle = R1_SAMPLE.parent.as_posix()
            (crate / "Cargo.toml").write_text(f'[package]\nname = "p"\n[dependencies]\nx = {{ path = "{oracle}" }}\n',
                                              encoding="utf-8")
            report = self.report([[MISSING / "cargo", "build", "--manifest-path", crate / "Cargo.toml"]])
        self.assert_fail(report, [LEGACY_TOP])

    def test_static_legacy_path_literal_fails(self):
        for literal in (f"{LEGACY_TOP}/x.c", f"../{LEGACY_TOP}/x.c", f"../../{LEGACY_TOP}/x.c",
                        f"{chk.R1_ORACLE}/x.sh", str(R1_SAMPLE)):
            with self.subTest(literal=literal):
                text = "def test_cp01_selfcheck_probe():\n    return %r\n" % literal
                report = self.report([compile_probe(SHIPPED_C)], sources={"probe": text})
                self.assert_fail(report, ["legacy-literal"])

    def test_temp_copy_of_dead_src_or_legacy_fails(self):
        # Copying a dead src/** file (or a legacy/** file) to a temp folder does not make it a new file.
        with tempfile.TemporaryDirectory() as tmp:
            dead = Path(tmp) / "probe.c"
            shutil.copyfile(DEAD_C, dead)
            self.assert_fail(self.report([compile_probe(dead)]), ["unshipped"])
            live = Path(tmp) / "live.c"
            shutil.copyfile(SHIPPED_C, live)
            self.assertEqual(self.report([compile_probe(live)])["binding_violations"], [])

    def test_in_process_legacy_reads_fail(self):
        # shutil.copytree / open of legacy/** inside an active test (directly or through a temp link).
        inside = R1_SAMPLE
        with tempfile.TemporaryDirectory() as tmp:
            def copy():
                shutil.copyfile(inside, Path(tmp) / "copied")
            report = self.report([(PROBE, copy, None)])
            self.assertEqual(report["status"], "FAIL")
            self.assertIn("legacy-read", {v["kind"] for v in report["binding_violations"]})
            link = Path(tmp) / "innocent"
            link_dir(link, inside.parent)
            try:
                report = self.report([(PROBE, lambda: (link / inside.name).read_bytes(), None)])
            finally:
                if os.name == "nt":
                    os.rmdir(link)
            self.assertIn("legacy-read", {v["kind"] for v in report["binding_violations"]})

    def test_temp_folder_named_like_the_oracle_is_not_a_legacy_read(self):
        # shutil.rmtree opens entries relative to a directory fd; a temp '<legacy>' folder is not the oracle even
        # when the working directory is the repository root.
        def churn():
            previous = os.getcwd()
            os.chdir(ROOT)
            try:
                with tempfile.TemporaryDirectory() as tmp:
                    (Path(tmp) / LEGACY_TOP / "sub").mkdir(parents=True)
                    (Path(tmp) / LEGACY_TOP / "sub" / "f.txt").write_text("x", encoding="utf-8")
                    (Path(tmp) / LEGACY_TOP / "sub" / "f.txt").read_text(encoding="utf-8")
            finally:
                os.chdir(previous)
        report = self.report([(PROBE, churn, None), (ORACLE, compile_probe(SHIPPED_C),
                                                     None)], extra=f"{ORACLE}\tnone\thost-c\tORACLE_ONLY\tnone\n")
        self.assertEqual(report["binding_violations"], [])

    def test_disguised_spawns_are_traced(self):
        native = DEAD_C.parent
        cc = str(MISSING / "cc")
        quiet = " >NUL 2>&1" if os.name == "nt" else " >/dev/null 2>&1"
        line = f'cd "{native}" && "{cc}" -c {DEAD_C.name}{quiet}'

        def with_executable():
            try:
                subprocess.run(["harness", "-c", str(DEAD_C)], executable=cc, check=False)
            except OSError:
                pass
        for label, action in (("executable=", with_executable),
                              ("shell=True cd &&", lambda: subprocess.run(line, shell=True, check=False)),
                              ("os.system", lambda: os.system(line))):
            with self.subTest(spawn=label):
                report = self.report([(PROBE, action, None)])
                self.assertEqual(report["status"], "FAIL")
                self.assertIn((DEAD_C.name, "unshipped"),
                              {(Path(v["path"]).name, v["kind"]) for v in report["binding_violations"]})

    def test_environment_and_wrappers_are_judged(self):
        with tempfile.TemporaryDirectory() as tmp:
            wrap = Path(tmp) / "w.c"
            wrap.write_text('#include "%s"\n' % DEAD_C.name, encoding="utf-8")
            script = Path(tmp) / "my-cc-wrapper"
            script.write_text('#!/bin/sh\nexec zig cc "$@"\n', encoding="utf-8")

            def cpath():
                try:
                    subprocess.run([str(MISSING / "cc"), "-c", str(wrap)], check=False,
                                   env={**os.environ, "CPATH": str(DEAD_C.parent)})
                except OSError:
                    pass
            cases = {"CPATH": [(PROBE, cpath, None)],
                     "ccache": [[MISSING / "ccache", MISSING / "gcc", "-c", DEAD_C]],
                     "CC wrapper script": [[script, "-c", ROOT / "src/ev6aac/build.sh"]]}
            for label, commands in cases.items():
                with self.subTest(case=label):
                    report = self.report(commands)
                    self.assertEqual(report["status"], "FAIL")
                    self.assertIn("unshipped", {v["kind"] for v in report["binding_violations"]})

    def test_assembler_directives_anywhere_on_a_line_are_followed(self):
        with tempfile.TemporaryDirectory() as tmp:
            labelled = Path(tmp) / "x.S"
            labelled.write_text('blob: .incbin "%s"\n' % DEAD_C.as_posix(), encoding="utf-8")
            inline = Path(tmp) / "y.c"
            inline.write_text('__asm__(".incbin \\"%s\\"");\n' % DEAD_C.as_posix(), encoding="utf-8")
            for path in (labelled, inline):
                with self.subTest(path=path.name):
                    self.assert_fail(self.report([compile_probe(path)]), ["unshipped"])

    def test_required_host_c_variant_without_any_compile_fails(self):
        # binding says host-c, but the C compiler escaped the tracer: zero traced C compiles is a FAIL.
        report = self.report([[MISSING / "replay-binary", "--frames", "3"]])
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual([p["driver"] for p in report["driver_problems"]], ["host-c"])

    def test_shipped_backend_source_passes(self):
        report = self.report([compile_probe(SHIPPED_C)])
        self.assertEqual((report["status"], report["binding_violations"]), ("PASS", []))


class CandidateArchive(unittest.TestCase):
    """Archive mode: every compiled native input must be the exact SHA-256 shipped under the ZIP's source/."""
    needed = {PROBE}

    def run_with(self, argv, *, drop=(), backend=None, include_d_native=False, tamper=None, include_receipt=True,
                 driver="host-c", archive_check="none"):
        with tempfile.TemporaryDirectory() as tmp:
            archive = candidate_zip(tmp, drop=drop, backend=backend, include_d_native=include_d_native,
                                    tamper=tamper, include_receipt=include_receipt)
            wrapper = Path(tmp) / "wrap.c"
            wrapper.write_text('#include "item_span.h"\n#include <theme.h>\n', encoding="utf-8")
            asm = Path(tmp) / "wrap.S"
            asm.write_text(".incbin THEME_VSPI_FILE\n", encoding="utf-8")
            argv = [str(a).replace("@WRAP@", str(wrapper)).replace("@ASM@", str(asm)) for a in argv]
            return chk.run(archive, suite=probe_suite([(PROBE, argv, tmp)]), needed=self.needed,
                           binding_path=binding_file(tmp, driver=driver, archive_check=archive_check),
                           module_sources={"probe": "x = 1\n"})

    native = SHIPPED_C.parent
    theme_member = "source/d-native/src/kr-cptheme/data/vspi-theme.bplist"
    theme_input = ROOT / "src/kr-cptheme/data/vspi-theme.bplist"
    theme = f'-DTHEME_VSPI_FILE="{theme_input.as_posix()}"'

    def test_complete_candidate_sources_pass(self):
        report = self.run_with(compile_probe("@WRAP@", "@ASM@", "-I", self.native, self.theme), include_d_native=True)
        self.assertEqual((report["status"], report["binding_violations"]), ("PASS", []))

    def test_archive_sha_check_required_blocks_pass_without_archive(self):
        with tempfile.TemporaryDirectory() as tmp:
            bpath = binding_file(tmp, archive_check="required")
            without = chk.run(None, suite=probe_suite([(PROBE, compile_probe(SHIPPED_C),
                                                        None)]), needed=self.needed, binding_path=bpath,
                              module_sources={"probe": "x = 1\n"})
        self.assertEqual(without["status"], "INCOMPLETE")
        self.assertEqual(without["archive_required_unbound"], [PROBE])
        with_zip = self.run_with(compile_probe("@WRAP@", "-I", self.native), archive_check="required")
        self.assertEqual((with_zip["status"], with_zip["archive_required_unbound"]), ("PASS", []))

    def test_d_native_source_exact_path_and_sha_enforced_against_archive(self):
        rs = ROOT / "src/d-native/crates/d-common/src/lib.rs"
        member = "source/d-native/src/d-native/crates/d-common/src/lib.rs"
        argv = [MISSING / "rustc", "--crate-type", "lib", str(rs)]
        ok = self.run_with(argv, include_d_native=True, driver="host-rust")
        self.assertEqual((ok["status"], ok["binding_violations"]), ("PASS", []))
        dropped = self.run_with(argv, include_d_native=True, drop={member}, driver="host-rust")
        self.assertEqual(dropped["status"], "FAIL")
        self.assertEqual([Path(v["path"]).name for v in dropped["binding_violations"]], ["lib.rs"])
        tampered = self.run_with(argv, include_d_native=True, tamper={member: b"// tampered\n"}, driver="host-rust")
        self.assertEqual(tampered["status"], "FAIL")
        self.assertEqual([Path(v["path"]).name for v in tampered["binding_violations"]], ["lib.rs"])

    def test_quoted_header_missing_from_candidate_fails(self):
        report = self.run_with(compile_probe("@WRAP@", "-I", self.native),
                               drop={"source/native-porter/iap2-session/item_span.h"})
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual([Path(v["path"]).name for v in report["binding_violations"]], ["item_span.h"])

    def test_angle_include_missing_from_candidate_fails(self):
        report = self.run_with(compile_probe("@WRAP@", "-I", self.native),
                               drop={"source/native-porter/iap2-session/theme.h"})
        self.assertEqual([Path(v["path"]).name for v in report["binding_violations"]], ["theme.h"])

    def test_incbin_macro_input_missing_from_candidate_fails(self):
        report = self.run_with(compile_probe("@ASM@", self.theme), include_d_native=True,
                               drop={self.theme_member})
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual({Path(v["path"]).name for v in report["binding_violations"]}, {"vspi-theme.bplist"})

    def test_incbin_macro_input_one_changed_byte_fails(self):
        data = self.theme_input.read_bytes()
        changed = bytes([data[0] ^ 1]) + data[1:]
        report = self.run_with(compile_probe("@ASM@", self.theme), include_d_native=True,
                               tamper={self.theme_member: changed})
        self.assertEqual(report["status"], "FAIL")
        self.assertEqual([Path(v["path"]).name for v in report["binding_violations"]], ["vspi-theme.bplist"])

    def test_backend_fingerprint_mismatch_is_refused(self):
        with self.assertRaises(ValueError) as ctx:
            self.run_with(compile_probe("@WRAP@"), backend="0" * 64)
        self.assertIn("백엔드", str(ctx.exception))
        with self.assertRaises(ValueError) as ctx:
            self.run_with(compile_probe("@WRAP@"), include_receipt=False)
        self.assertIn("백엔드", str(ctx.exception))


class CommandLine(unittest.TestCase):
    def cli(self, *args):
        return subprocess.run([sys.executable, "-I", "-B", "-X", "utf8", str(TOOLS / "cp_history_check.py"), *args],
                              capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60)

    def test_strict_mode_without_ledger_is_refused(self):
        proc = self.cli("--strict-all-engines")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("--ledger", proc.stderr)

    def test_strict_mode_without_archive_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            ledger = Path(tmp) / "ledger.txt"
            ledger.write_text("# placeholder\n", encoding="utf-8")
            proc = self.cli("--strict-all-engines", "--ledger", str(ledger))
        self.assertEqual(proc.returncode, 2)
        self.assertIn("--archive", proc.stderr)
        with self.assertRaises(ValueError):
            chk.run(None, strict=True, suite=probe_suite([]), needed=set())

    def test_third_party_tamper_moves_seals_and_legacy_does_not(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / "third_party/diplay-derived/crates/dcp-bplist/src/lib.rs"
            oracle = root / LEGACY_TOP / "097r1/src/kr-cpclimate/native/hooks.c"
            for path in (target, oracle, root / "src/kr-x/a.c", root / "toolchain/native-source/BUILD.json"):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"// v1\n")
            seals = (chk.backend_digest(root), chk.source_digest(root))
            oracle.write_bytes(b"// v2\n")
            self.assertEqual((chk.backend_digest(root), chk.source_digest(root)), seals)
            for path in (target, root / "toolchain/native-source/BUILD.json"):
                path.write_bytes(b"// v2\n")
                self.assertNotEqual(chk.backend_digest(root), seals[0])
                self.assertNotEqual(chk.source_digest(root), seals[1])
                path.write_bytes(b"// v1\n")


def main():
    loader = unittest.defaultTestLoader
    suite = unittest.TestSuite([loader.loadTestsFromName("tests.core.cp_history_selfcheck"),
                                *(loader.loadTestsFromTestCase(c) for c in (EndToEnd, CandidateArchive, CommandLine))])
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    return 0 if result.wasSuccessful() and not result.skipped else 1


if __name__ == "__main__":
    sys.exit(main())
