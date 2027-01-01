"""출고 판정기가 누락을 거절하고 화면 성공 대역으로 실패를 숨길 수 없는지 검사한다."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from tests.core.carplay_host_fixture import compile_host

import contextlib
import io
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
import cp_history_check as chk  # noqa: E402

# The excluded top-level folder name comes from the checker, so this module carries no such path literal.
LEGACY_TOP = sorted(chk.EXCLUDED_TOP)[0]
from cp_history_check import CONTRACT, check_test_definitions, inspect_results, ledger_variants, required, verify_backend_source

BUILD = f"{chk.fmt.LABEL} variant=native livepatch=1.17.4 tier=fast-test native_test=1 wave={chk.fmt.WAVE}\n".encode("ascii")


def native_package(build, **receipt):
    """The smallest inner package and receipt that the checker accepts as a Native trial."""
    fmt = chk.fmt
    rule = b"DNP1\x01\x00\x00\x00" + bytes(33)
    rows = "".join(f"{fmt.sha256(rule)}  {n}\n" for n in sorted(fmt.DEX_NATIVE_RULES)).encode("ascii")
    members = {"NEMESIS.data": b"", "BUILD": build, **dict.fromkeys(fmt.DEX_NATIVE_RULES, rule),
               fmt.DEX_NATIVE_TOOL: b"\x7fELF\x01\x01" + bytes(10) + b"\x02\x00\x28\x00" + bytes(32)
               + f"DANPUNG-DNP1|{fmt.sha256(rows)}".encode("ascii")}
    members[fmt.DEX_NATIVE_INDEX] = fmt.native_dex_index(members)
    inner = fmt.make_zip(members)
    return inner, dict(package_variant="native", build_tier="fast-test", native_test=True, test_build=True,
                       dex_engine="exec", profile=fmt.OFFICIAL_PROFILES["neev"], receipt_format=fmt.RECEIPT_FORMAT,
                       arm_tests=fmt.ARM_TESTS, native_rule_count=len(fmt.DEX_NATIVE_RULES), fast_delta_count=0,
                       outer_sources=0, package_sha256=fmt.sha256(inner),
                       payload_sha256=fmt.payload_sha256(members), **receipt)


def false_success():
    """부분 읽기의 성공을 위조한 화면 시험. 본문 바이트까지 검사하는 소비자가 잡아야 한다."""
    source = Path(__file__).with_name("screen_grace_test.c").read_text(encoding="utf-8")
    anchor = "    return result;"
    if source.count(anchor) != 1:
        raise AssertionError("screen_grace_test.c의 고칠 줄이 하나가 아님")
    return source.replace(anchor, "    return phase == DCP_BODY && got < len ? 0 : result;")


class HistoryChecker(unittest.TestCase):
    def test_unmapped_private_incident_is_rejected(self):
        text=CONTRACT.read_text(encoding="utf-8")
        variants=required(text)
        index="".join("### "+key.upper()+"\n"+"".join("- test="+v+"\n" for v in sorted(variants)
                       if v.split("_",1)[0]==key) for key in sorted({v.split("_",1)[0] for v in variants}))
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/"list"; i=p.with_name("index.md")
            p.write_text("# index=index.md\n"+text,encoding="utf-8",newline="\n");i.write_text(index,encoding="utf-8",newline="\n")
            self.assertEqual(ledger_variants(p)[0],variants)
            i.write_text("<!-- required-variants: list -->\n" + index, encoding="utf-8", newline="\n")
            self.assertEqual(ledger_variants(i), ledger_variants(p))
            i.write_text(index+"### CP33\n",encoding="utf-8",newline="\n")
            with self.assertRaises(ValueError):
                ledger_variants(p)

    def test_previous_build_receipt_cannot_attest_new_runtime(self):
        old={"backend_sources_sha256":"1"*64}
        with self.assertRaises(ValueError):
            verify_backend_source(old,"2"*64)
        with self.assertRaises(ValueError):
            verify_backend_source({},"1"*64)
        verify_backend_source(old,"1"*64)

    def test_manual_reentry_and_outbound_stop_do_not_qualify_automatic_recovery(self):
        contract = required(CONTRACT.read_text(encoding="utf-8"))
        unresolved = {"cp25_two_automatic_stream_reopens", "f03_route_silence_or_explicit_stop"}
        self.assertTrue(unresolved <= contract)
        observations = ["a.test_cp24_manual_same_session", "b.test_cp25_two_stalls_with_frames_after_manual_resume",
                        "c.test_cp29_accepted_route_stall_to_new_distance", "d.test_cp29_rejected_subscription"]
        self.assertEqual(inspect_results(unresolved, observations, observations), sorted(unresolved))

    def test_removed_incident_or_overwritten_case(self):
        for text in ("class A:\n def test_case(self): pass\n def test_case(self): pass",
                     "x = {'CP01_frame':1, 'CP01_frame':2}"):
            with self.assertRaises(ValueError):
                check_test_definitions(text)
        full = CONTRACT.read_text(encoding="utf-8")
        with self.assertRaises(ValueError):
            required("\n".join(s for s in full.splitlines() if not s.startswith("cp23_")))
        with self.assertRaises(ValueError):
            required(full + "\ncp23_first_full_end_and_next_frame")
        with self.assertRaises(ValueError):
            inspect_results({"frame"}, ["a.test_frame", "a.test_frame"], [])
        with self.assertRaises(ValueError):
            inspect_results({"frame"}, ["a.test_frame", "b.test_frame"], ["a.test_frame", "b.test_frame"])
        self.assertEqual(inspect_results({"frame"}, ["a.test_frame"], []), ["frame"])

    def test_false_success_without_complete_frame_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            replay = work / "fault_injection.c"
            replay.write_text(false_success(), encoding="utf-8")
            binary = work / "replay"
            compile_host(replay, binary, screen=True)
            trial = subprocess.run([binary], cwd=work, capture_output=True, timeout=15)
            self.assertNotEqual(trial.returncode, 0)
            self.assertIn(b"cpc_screen_read_part", trial.stderr)

    def test_declared_incident_ids_are_parsed_not_hardcoded(self):
        text = CONTRACT.read_text(encoding="utf-8")
        self.assertTrue(text.startswith("# ids=cp01..cp40,f01..f12\n"))
        ids = chk.declared_ids(text)
        self.assertEqual(len(ids), 52)
        self.assertEqual(ids, {f"cp{i:02}" for i in range(1, 41)} | {f"f{i:02}" for i in range(1, 13)})
        self.assertEqual(chk.declared_ids("# ids=cp33..cp35,f09\n"), {"cp33", "cp34", "cp35", "f09"})
        for bad in ("# 설명\n# ids=cp01..cp32\n", "# ids=cp05..cp01\n", "# ids=cp01..f08\n", "cp01_x\n"):
            with self.assertRaises(ValueError):
                chk.declared_ids(bad)
        # A declared incident without any variant is rejected; an extra declared id must be backed by a row.
        with self.assertRaises(ValueError):
            required(text.replace("# ids=cp01..cp40", "# ids=cp01..cp41", 1))
        with self.assertRaises(ValueError):
            required(text.replace("cp40_carplay_service_knob_boolean_arguments\n", "", 1))

    def test_strict_all_engines_requires_private_ledger(self):
        with contextlib.redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as ctx:
            chk.main(["--strict-all-engines"])
        self.assertEqual(ctx.exception.code, 2)
        self.assertIn("--ledger", err.getvalue())

    def test_strict_archive_requires_current_wave_and_all_three_commits(self):
        head = "a" * 40
        baseline = dict.fromkeys(("commit", "product_commit", "test_commit"), head)
        baseline.update(wave=chk.fmt.WAVE, backend_sources_sha256="b" * 64)
        build = BUILD + f"commit={head} product_commit={head} test_commit={head}\n".encode("ascii")
        wave_token = f" wave={chk.fmt.WAVE}".encode("ascii")
        self.assertEqual(chk.verify_package_revision(baseline, build, head), baseline["wave"])
        cases = [
            ("missing-wave", {k: v for k, v in baseline.items() if k != "wave"}, build, head),
            ("wrong-wave", dict(baseline, wave="stale"), build, head),
            ("missing-inner-wave", baseline, build.replace(wave_token, b""), head),
            ("wrong-inner-wave", baseline, build.replace(wave_token, b" wave=stale"), head),
            ("duplicate-inner-wave", baseline, build + b"wave=stale", head),
            ("empty-head", baseline, build, ""),
        ]
        for key in ("commit", "product_commit", "test_commit"):
            cases.append((key, dict(baseline, **{key: "f" * 40}), build, head))
            cases.append(("missing-" + key, {k: v for k, v in baseline.items() if k != key}, build, head))
            token = f"{key}={head}".encode("ascii")
            for replacement in (b"", f"{key}={'f' * 40}".encode("ascii"), token + b" " + token):
                fields = [replacement if word == token else word for word in build.split()]
                cases.append(("inner-" + key, baseline, b" ".join(fields), head))
        suite = unittest.TestSuite([unittest.FunctionTestCase(lambda: None)])
        with tempfile.TemporaryDirectory() as tmp, patch.object(chk, "backend_digest", return_value="b" * 64):
            archive = Path(tmp) / "candidate.zip"
            for label, receipt, inner_build, checkout in cases:
                with self.subTest(case=label), patch.object(chk, "checkout_commit", return_value=checkout):
                    inner, bound_receipt = native_package(inner_build, **receipt)
                    archive.write_bytes(chk.fmt.make_zip({
                        "NEMESIS.data": b"[nemesis]\ntype=install\npath=packages/danpung.zip\n",
                        "BUILD_RECEIPT.json": json.dumps(bound_receipt).encode(),
                        "packages/danpung.zip": inner,
                    }))
                    with self.assertRaisesRegex(ValueError, "wave|커밋"):
                        chk.run(archive, strict=True, suite=suite, module_sources={})

    def test_current_archive_requires_exact_outer_members_and_payload_digest(self):
        import warnings
        import zipfile
        inner, receipt = native_package(BUILD, wave=chk.fmt.WAVE)
        members = {"NEMESIS.data": b"[nemesis]\ntype=install\npath=packages/danpung.zip\n",
                   "packages/danpung.zip": inner, "BUILD_RECEIPT.json": json.dumps(receipt).encode()}
        with tempfile.TemporaryDirectory() as tmp:
            candidate = Path(tmp) / "candidate.zip"
            candidate.write_bytes(chk.fmt.make_zip(members))
            chk.archive_inventory(candidate)
            for label, changes in (("extra", {"unexpected": b""}), ("bad payload", {"packages/danpung.zip": b"changed"})):
                with self.subTest(label=label), self.assertRaises(ValueError):
                    candidate.write_bytes(chk.fmt.make_zip(members | changes))
                    chk.archive_inventory(candidate)
            candidate.write_bytes(chk.fmt.make_zip({k:v for k,v in members.items() if k != "NEMESIS.data"}))
            with self.assertRaisesRegex(ValueError, "3멤버"):
                chk.archive_inventory(candidate)
            candidate.write_bytes(chk.fmt.make_zip(members))
            with warnings.catch_warnings(), zipfile.ZipFile(candidate, "a") as z:
                warnings.simplefilter("ignore", UserWarning)
                z.writestr("NEMESIS.data", b"duplicate")
            with self.assertRaisesRegex(ValueError, "중복"):
                chk.archive_inventory(candidate)

    def test_binding_ledger_maps_every_required_variant(self):
        needed = required(CONTRACT.read_text(encoding="utf-8"))
        binding = chk.load_binding(chk.BINDING, needed)
        oracles = {v for v, r in binding.items() if r["binding_role"] == "ORACLE_ONLY"}
        self.assertEqual(oracles, {"f10_r1_oracle_only", "f11_r1_apply_oracle"})
        self.assertEqual(set(binding) - oracles, needed)
        text = chk.BINDING.read_text(encoding="utf-8")
        lines = text.splitlines()
        cut = next(i for i, line in enumerate(lines) if line.startswith("variant\t")) + 1
        header, body = lines[:cut], lines[cut:]
        first = body[0].split("\t")[0]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "binding.tsv"
            cases = {
                "missing-row": body[1:],
                "duplicate-row": body + body[:1],
                "bad-role": [body[0].replace("SHIPPED_SOURCE", "MAYBE", 1).replace("SHIPPED_ARTIFACT", "MAYBE", 1)] + body[1:],
                "unbound-active": [body[0].split("\t")[0] + "\tnone\thost-java\tSHIPPED_SOURCE\tnone"] + body[1:],
                "bad-artifact": [body[0].split("\t")[0] + "\tpkg:../escape\thost-java\tSHIPPED_SOURCE\tnone"] + body[1:],
                # A required variant may not exempt itself as an oracle (with or without artifacts).
                "required-oracle": [first + "\tdex:HKMC_DiPO\thost-java\tORACLE_ONLY\tnone"] + body[1:],
                "required-oracle-none": [first + "\tnone\thost-java\tORACLE_ONLY\tnone"] + body[1:],
                "required-checker-none": [first + "\tnone\thost-java\tCHECKER_SELF\tnone"] + body[1:],
                # Rows outside the required list may only be oracle-diff variants.
                "extra-active": body + ["cp01_not_required_extra\tdex:HKMC_DiPO\thost-java\tSHIPPED_SOURCE\tnone"],
                "bad-dlib": [first + "\tdlib:libProbe.so\thost-rust\tSHIPPED_ARTIFACT\tnone"] + body[1:],
                "bad-dcore": [first + "\tdcore:Core\thost-rust\tSHIPPED_ARTIFACT\tnone"] + body[1:],
                "bad-driver": [first + "\tdex:HKMC_DiPO\thost-fortran\tSHIPPED_SOURCE\tnone"] + body[1:],
            }
            for label, rows in cases.items():
                with self.subTest(case=label):
                    path.write_text("\n".join(header + rows) + "\n", encoding="utf-8", newline="\n")
                    with self.assertRaises(ValueError):
                        chk.load_binding(path, needed)
            accepted = {
                "extra-oracle": body + ["cp01_oracle_diff_only\tnone\thost-c\tORACLE_ONLY\tnone"],
                # Next-wave D-native drivers and artifacts (dlib: -> files/lib/<build8>/libD*.so, dcore: -> bin/D*).
                "next-wave-d-native": [first + "\tdlib:libDLanes.so;dcore:DCore\thost-rust+host-staticlib"
                                       "\tSHIPPED_ARTIFACT\trequired"] + body[1:],
            }
            for label, rows in accepted.items():
                with self.subTest(case=label):
                    path.write_text("\n".join(header + rows) + "\n", encoding="utf-8", newline="\n")
                    self.assertLessEqual(needed, set(chk.load_binding(path, needed)))

    def test_one_byte_change_in_third_party_moves_both_seals_but_legacy_never_does(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            files = {
                "src/kr-x/a.c": b"int a;\n",
                f"src/{LEGACY_TOP}/kept.c": b"int nested_copy_is_still_sealed;\n",
                "third_party/diplay-derived/crates/dcp-info/src/lib.rs": b"pub fn info() {}\n",
                "src/d-native/Cargo.lock": b"version = 4\n",
                "src/d-native/canonical.ld": b"SECTIONS {}\n",
                "src/d-native/schema/danpung_contract.toml": b"[abi]\n",
                "tools/build-d-native.py": b"print(1)\n",
                "tools/d_native/build.py": b"FLAGS = []\n",
                "tools/package_format.py": b"VERSION = 1\n",
            }
            for rel, data in files.items():
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_bytes(data)
            oracle = root / LEGACY_TOP / "097r1" / "src" / "hooks.c"
            oracle.parent.mkdir(parents=True)
            oracle.write_bytes(b"int oracle;\n")
            base = (chk.backend_digest(root), chk.source_digest(root))
            oracle.write_bytes(b"int oraclf;\n")
            self.assertEqual((chk.backend_digest(root), chk.source_digest(root)), base)
            for rel in ("third_party/diplay-derived/crates/dcp-info/src/lib.rs", "src/d-native/Cargo.lock",
                        "src/d-native/canonical.ld", "src/d-native/schema/danpung_contract.toml",
                        "tools/build-d-native.py", "tools/d_native/build.py", f"src/{LEGACY_TOP}/kept.c"):
                with self.subTest(path=rel):
                    data = (root / rel).read_bytes()
                    (root / rel).write_bytes(data[:-2] + bytes([data[-2] ^ 1]) + data[-1:])
                    self.assertNotEqual(chk.backend_digest(root), base[0])
                    self.assertNotEqual(chk.source_digest(root), base[1])
                    (root / rel).write_bytes(data)
            self.assertEqual((chk.backend_digest(root), chk.source_digest(root)), base)
            with self.assertRaises(ValueError):
                chk.tree_digest((LEGACY_TOP,), root)
            with chk._digest_session(), patch.object(Path, "read_bytes", autospec=True,
                                                      side_effect=Path.read_bytes) as read:
                self.assertEqual(chk.source_digest(root), base[1])
                reads = read.call_count
                self.assertEqual(chk.backend_digest(root), base[0])
                self.assertEqual(read.call_count, reads)
                source = root / "tools/package_format.py"
                stamp = source.stat()
                source.write_bytes(b"VERSION = 2\n")
                os.utime(source, ns=(stamp.st_atime_ns, stamp.st_mtime_ns))
                # End-of-suite verification opens a new snapshot even on filesystems
                # that preserve every observable timestamp for a same-size write.
                chk._FILE_DIGESTS.get().clear()
                self.assertNotEqual(chk.source_digest(root), base[1])
                self.assertNotEqual(chk.backend_digest(root), base[0])

    def test_binding_verdicts_on_synthetic_compiler_events(self):
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}, "cp02_y": {"binding_role": "ORACLE_ONLY"}}
        oracle_dir = "/".join((LEGACY_TOP, "097r1", "src"))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel in ("src/kr-cptheme/native/item_span.h", oracle_dir + "/item_span.h", "integrations/dead.c"):
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_bytes(b"int x;\n")
            event = lambda test, *argv: {"test": "m.C.test_" + test, "argv": ["/usr/bin/cc", *argv], "cwd": str(root)}  # noqa: E731
            ok = chk.binding_violations([event("cp01_x", "-I", "src/kr-cptheme/native", "tests/core/t.c")],
                                        binding, root=root)
            self.assertEqual(ok, [])
            bad = chk.binding_violations([event("cp01_x", "-I" + oracle_dir, "tests/core/x.c"),
                                          event("cp01_x", "integrations/dead.c"),
                                          {"test": None, "argv": ["/usr/bin/javac", oracle_dir + "/A.java"], "cwd": str(root)}],
                                         binding, root=root)
            self.assertEqual([v["reason"] for v in bad], [chk.UNSHIPPED] * 3)
            self.assertEqual([v["kind"] for v in bad], [LEGACY_TOP, "unshipped", LEGACY_TOP])
            self.assertEqual(chk.binding_violations([event("cp02_y", oracle_dir + "/item_span.h")], binding, root=root), [])
            # A tested source that differs from the corresponding source shipped in the candidate also fails.
            shipped = {"source/native-porter/iap2-session/item_span.h": "0" * 64}
            stale = chk.binding_violations([event("cp01_x", "src/kr-cptheme/native/item_span.h")], binding,
                                           root=root, shipped_sources=shipped)
            self.assertEqual([v["kind"] for v in stale], ["unshipped"])
            # A harness wrapper under tests/ that #includes an oracle copy is caught through the include closure.
            wrapper = root / "tests/core/wrap.c"
            wrapper.parent.mkdir(parents=True, exist_ok=True)
            wrapper.write_text('#include "item_span.h"\n', encoding="utf-8")
            hidden = chk.binding_violations([event("cp01_x", "-I", oracle_dir, "tests/core/wrap.c")],
                                            binding, root=root)
            self.assertEqual(sorted(v["kind"] for v in hidden), [LEGACY_TOP, LEGACY_TOP])
            self.assertTrue(any(v["path"].endswith("item_span.h") for v in hidden))
            shipped_ok = chk.binding_violations([event("cp01_x", "-I", "src/kr-cptheme/native", "tests/core/wrap.c")],
                                                binding, root=root)
            self.assertEqual(shipped_ok, [])

    def test_exact_mapping_rules_on_synthetic_events(self):
        """C-25 우회 1·2·3·5: 경로 정확 대응, 죽은 src 소스, 심볼릭 링크, javac 래퍼, <..>·.incbin·cargo·rustc."""
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as outside:
            root = Path(tmp)
            files = {
                "src/kr-cptheme/native/item_span.rs": "pub fn check() {}\n",
                "src/kr-cptheme/native/item_span.h": '#include "theme.h"\n',
                "src/kr-cptheme/native/hooks_retired.c": "int dead;\n",
                "src/kr-cptheme/native/seg.S": '#include "theme.h"\n',
                "src/kr-cptheme/native/theme.h": "#define T 1\n",
                "src/kr-cptheme/data/vspi-theme.bplist": "bplist00",
                "src/kr-cptheme/java/kr/danpung/cpc/StartSession.java": "class S {}\n",
                "src/kr-cptheme/java/test/kr/danpung/cpc/GuardTest.java": "class G {}\n",
                "src/kr-lanes/stubs/android/os/SystemProperties.java": "class P {}\n",
                "src/d-native/crates/d-x/src/lib.rs": "mod inner;\n",
                "src/d-native/crates/d-x/src/inner.rs": "pub fn f() {}\n",
                "src/dead-crate/src/lib.rs": "mod gone;\n",
                "src/dead-crate/src/gone.rs": "pub fn g() {}\n",
                LEGACY_TOP + "/097r1/src/item_span.c": "int oracle;\n",
            }
            for rel, text in files.items():
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_text(text, encoding="utf-8")
            sha = lambda rel: hashlib.sha256((root / rel).read_bytes()).hexdigest()  # noqa: E731
            event = lambda *argv, cwd=root: {"test": "m.C.test_cp01_x", "argv": [*argv], "cwd": str(cwd)}  # noqa: E731
            verdict = lambda events, shipped=None: sorted(  # noqa: E731
                (Path(v["path"]).name, v["kind"]) for v in chk.binding_violations(events, binding, root=root,
                                                                                   shipped_sources=shipped))
            # Dead C next to shipped C, and Java outside the DEX chain inputs (e.g. a src/**/test/ class).
            self.assertEqual(verdict([event("/usr/bin/cc", "-c", "src/kr-cptheme/native/hooks_retired.c")]),
                             [("hooks_retired.c", "unshipped")])
            self.assertEqual(verdict([event("/usr/bin/javac", "-d", "o",
                                            "src/kr-cptheme/java/kr/danpung/cpc/StartSession.java",
                                            "src/kr-cptheme/java/test/kr/danpung/cpc/GuardTest.java")]),
                             [("GuardTest.java", "unshipped")])
            # Flag arity differs between cc/javac/rustc: a boolean cc flag cannot swallow the next input.
            self.assertEqual(verdict([event("/usr/bin/cc", "-s", LEGACY_TOP + "/097r1/src/item_span.c"),
                                      event("/usr/bin/cc", "-C", "src/kr-cptheme/native/hooks_retired.c")]),
                             [("hooks_retired.c", "unshipped"), ("item_span.c", LEGACY_TOP)])
            # java -cp ... com.sun.tools.javac.Main is a compilation; so is any program handed a source operand
            # (fail-closed: java -jar ecj.jar, a renamed compiler); a plain java run without sources is not.
            stub = "src/kr-lanes/stubs/android/os/SystemProperties.java"
            self.assertEqual(verdict([event("/usr/bin/java", "-cp", outside, "com.sun.tools.javac.Main", stub)]),
                             [("SystemProperties.java", "unshipped")])
            self.assertEqual(verdict([event("/usr/bin/java", "-jar", "/opt/ecj.jar", stub)]),
                             [("SystemProperties.java", "unshipped")])
            self.assertEqual(verdict([event("/usr/bin/java", "-cp", outside, "kr.Main", "src/kr-lanes")]), [])
            # A temp symlink (or junction) into legacy/** resolves to legacy/**.
            link = Path(outside) / "innocent"
            try:
                os.symlink(root / LEGACY_TOP / "097r1", link, target_is_directory=True)
            except OSError:
                if os.name != "nt":
                    raise
                import _winapi
                _winapi.CreateJunction(str(root / LEGACY_TOP / "097r1"), str(link))
            try:
                self.assertEqual(verdict([event("/usr/bin/cc", "-c", str(link / "src/item_span.c"))]),
                                 [("item_span.c", LEGACY_TOP)])
            finally:
                if os.name == "nt" and not link.is_symlink():
                    os.rmdir(link)
            # Archive mode: exact member + SHA-256; the same basename under another feature never matches.
            wrapper = Path(outside) / "wrap.c"
            wrapper.write_text("#include <item_span.h>\n", encoding="utf-8")
            compile_span = event("/usr/bin/cc", "-I", "src/kr-cptheme/native", str(wrapper))
            full = {"source/native-porter/iap2-session/item_span.h": sha("src/kr-cptheme/native/item_span.h"),
                    "source/native-porter/iap2-session/theme.h": sha("src/kr-cptheme/native/theme.h")}
            self.assertEqual(verdict([compile_span], full), [])
            self.assertEqual(verdict([compile_span], {**full, "source/native-porter/iap2-session/theme.h": "0" * 64}),
                             [("theme.h", "unshipped")])
            renamed = {"source/native-porter/carplay-core/item_span.h": full.pop("source/native-porter/iap2-session/item_span.h"),
                       **full}
            self.assertEqual(verdict([compile_span], renamed), [("item_span.h", "unshipped")])
            rust = event("/usr/bin/rustc", "--test", "src/kr-cptheme/native/item_span.rs")
            rust_member = "source/native-porter/iap2-session/item_span.rs"
            self.assertEqual(verdict([rust], {rust_member: sha("src/kr-cptheme/native/item_span.rs")}), [])
            self.assertEqual(verdict([rust], {rust_member: "0" * 64}), [("item_span.rs", "unshipped")])
            self.assertEqual(verdict([rust], full), [("item_span.rs", "unshipped")])
            # .incbin MACRO with -DMACRO="path" and an #include reached from an assembler file.
            asm = Path(outside) / "wrap.S"
            asm.write_text('.incbin THEME\n#include "theme.h"\n', encoding="utf-8")
            incbin = event("/usr/bin/cc", "-I", "src/kr-cptheme/native",
                           '-DTHEME="src/kr-cptheme/data/vspi-theme.bplist"', "-c", str(asm))
            self.assertEqual(verdict([incbin], {"source/native-porter/iap2-session/theme.h": sha("src/kr-cptheme/native/theme.h")}),
                             [("vspi-theme.bplist", "unshipped")])
            # rustc follows `mod x;`; cargo takes the whole crate plus path dependencies.
            self.assertEqual(verdict([event("/usr/bin/rustc", "src/dead-crate/src/lib.rs")]),
                             [("gone.rs", "unshipped"), ("lib.rs", "unshipped")])
            crate = Path(outside) / "crate"
            (crate / "src").mkdir(parents=True)
            (crate / "src/lib.rs").write_text("\n", encoding="utf-8")
            (crate / "Cargo.toml").write_text('[dependencies]\nx = { path = "%s" }\n'
                                              % (root / "src/d-native/crates/d-x").as_posix(), encoding="utf-8")
            cargo = event("/usr/bin/cargo", "build", "--manifest-path", str(crate / "Cargo.toml"))
            self.assertEqual(verdict([cargo]), [])  # no ZIP: the d-native tree is in the generated source/
            self.assertEqual(verdict([cargo], {}), [("inner.rs", "unshipped"), ("lib.rs", "unshipped")])
            # include_bytes!/include! inside a crate may escape the crate directory into legacy/**.
            (crate / "src/lib.rs").write_text('static X: &[u8] = include_bytes!("%s");\n'
                                              % (root / LEGACY_TOP / "097r1/src/item_span.c").as_posix(), encoding="utf-8")
            self.assertEqual(verdict([cargo]), [("item_span.c", LEGACY_TOP)])

    def test_relative_legacy_literals_and_helper_scripts(self):
        for literal in (f"{LEGACY_TOP}/a.c", f"./{LEGACY_TOP}/a.c", f"../{LEGACY_TOP}/a.c",
                        f"..\\..\\{LEGACY_TOP}\\a.c", f"../../../{LEGACY_TOP}/097r1/"):
            with self.subTest(literal=literal):
                self.assertEqual(chk.static_legacy_refs("X = %r\n" % literal), {"*": [literal]})
        self.assertEqual(chk.static_legacy_refs("X = 'src/a.c'\nY = 'not-%s/x'\n" % LEGACY_TOP), {})
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            helper = root / "docs/technical/examples/replay.py"
            helper.parent.mkdir(parents=True)
            helper.write_text("SRC = '../../../%s/097r1/item_span.c'\n" % LEGACY_TOP, encoding="utf-8")
            found = chk.binding_violations([{"test": "m.C.test_cp01_x", "argv": ["/usr/bin/python3", "-B", str(helper)],
                                             "cwd": str(root)}], binding, root=root)
            self.assertEqual([v["kind"] for v in found], ["legacy-literal"])

    def test_shipped_java_inputs_are_derived_from_the_chain_code(self):
        derived = chk.shipped_java_inputs()
        self.assertEqual(sorted(derived), [
            ("src/dp-climate-binder/kr", "rglob", "*.java"),
            ("src/dp-ev-binder/kr", "rglob", "*.java"),
            ("src/dp-tbt-binder/kr", "rglob", "*.java"),
            ("src/dp-usbwifi/kr", "rglob", "*.java"),
            ("src/kr-cluster-pattern-r2/kr", "rglob", "*.java"),
            ("src/kr-cpclimate/java/kr/danpung/cpc", "glob", "*.java"),
            ("src/kr-cpclimate/java/kr/danpung/dnative", "glob", "*.java"),
            ("src/kr-cptheme/java/kr/danpung/cpc", "glob", "*.java"),
            ("src/kr-lanes", "glob", "*.java"),
            # DiPO also compiles this pre-load helper explicitly, outside the lanes glob.
            ("src/kr-lanes/NativeFiles.java", "file", None),
            ("src/kr-projection-delete/DanpungProjectionDelete.java", "file", None),
            ("src/kr-projection-owner/DanpungProjectionOwner.java", "file", None),
            ("src/kr-usbwifi-existing", "rglob", "*.java"),
            # The standalone AP provider also compiles the shared Rust JNI bridge.
            ("src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java", "file", None),
        ])
        root = Path(chk.ROOT)
        self.assertTrue(chk.is_shipped_java("src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java"))
        self.assertFalse(chk.is_shipped_java("src/dp-climate-binder/tests/DClimateBinderFixture.java"))
        self.assertTrue(chk.is_shipped_java("src/dp-ev-binder/kr/danpung/dclimate/DEvBinderMain.java"))
        self.assertTrue(chk.is_shipped_java("src/dp-tbt-binder/kr/danpung/dtbt/DTbtBinderMain.java"))
        self.assertFalse(chk.is_shipped_java("tests/core/dtbt/DTbtFixture.java"))
        self.assertTrue(chk.is_shipped_java("src/kr-lanes/DanpungNav.java"))
        self.assertTrue(chk.is_shipped_java("src/kr-lanes/NativeFiles.java"))
        self.assertFalse(chk.is_shipped_java("tests/lanes/HostNativeFilesTest.java"))
        self.assertFalse(chk.is_shipped_java("src/kr-lanes/stubs/android/os/SystemProperties.java"))
        self.assertFalse(chk.is_shipped_java("src/kr-cluster-pattern-r2/stubs/com/hkmc/cluster/NavigationCluster.java"))
        # Host regression harnesses live under tests/, never inside a shipped Java tree.
        stray = [p.relative_to(root).as_posix() for p in (root / "src").rglob("*Test.java")]
        self.assertEqual(stray, [])

    def test_archive_artifacts_include_next_wave_d_native(self):
        binding = {"cp01_x": {"shipped_artifact": "dlib:libDLanes.so;dcore:DCore", "binding_role": "SHIPPED_ARTIFACT",
                              "archive_sha_check": "required"}}
        inventory = {"members": {"files/lib/0a1b2c3d/libDLanes.so", "bin/DCore"}, "nemesis": ""}
        self.assertEqual(chk.check_binding_artifacts(binding, inventory), [])
        inventory["members"] = {"files/lib/libDLanes.so", "bin/DCoreX"}
        self.assertEqual(len(chk.check_binding_artifacts(binding, inventory)), 2)
        # source: tokens are checked against the repository's corresponding-source table.
        stale = {"cp01_x": {"shipped_artifact": "source:native-porter/carplay-core/gone.h",
                            "binding_role": "SHIPPED_SOURCE", "archive_sha_check": "none"}}
        self.assertEqual([p["artifact"] for p in chk.check_binding_artifacts(stale, None)],
                         ["source:native-porter/carplay-core/gone.h"])
        self.assertEqual(chk.check_binding_artifacts(chk.load_binding(chk.BINDING), None), [])

    def test_tracer_normalises_wrappers_shells_and_environment(self):
        """C-25 우회 5: executable=, sh -c 'cd … && cc', ccache/env 래퍼, CC 래퍼 스크립트, CPATH·JDK_JAVAC_OPTIONS."""
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as outside:
            root = Path(tmp)
            for rel, text in {"src/dp-usbwifi/native/ap_probe.c": "int dead;\n",
                              "src/kr-cpclimate/native/hooks.c": "int live;\n",
                              "src/kr-lanes/stubs/android/os/SystemProperties.java": "class P {}\n",
                              "src/ev6aac/build.sh": "zig cc x\n"}.items():
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_text(text, encoding="utf-8")
            verdict = lambda events: sorted(  # noqa: E731
                (Path(v["path"]).name, v["kind"]) for v in chk.binding_violations(events, binding, root=root))
            ev = lambda argv, **kw: {"test": "m.C.test_cp01_x", "argv": argv, "cwd": str(root), **kw}  # noqa: E731
            dead = [("ap_probe.c", "unshipped")]
            # executable= decides the program; argv[0] is only a label.
            self.assertEqual(verdict([ev(["harness", "-c", "src/dp-usbwifi/native/ap_probe.c"],
                                         executable="/opt/zig/zig")]), dead)
            # shell -c scripts: cd is followed and each && / ; / | command is judged.
            self.assertEqual(verdict([ev(["/bin/sh", "-c", "cd src/dp-usbwifi/native && /opt/x/mycc -c ap_probe.c"])]),
                             dead)
            self.assertEqual(verdict([ev(["cmd.exe", "/c", "cd src\\dp-usbwifi\\native & cl.exe ap_probe.c"])]), dead)
            # ccache / env / nice wrappers are unwrapped; tcc and unknown names are compilers by their operands.
            self.assertEqual(verdict([ev(["/usr/bin/ccache", "/usr/bin/tcc", "src/dp-usbwifi/native/ap_probe.c"]),
                                      ev(["env", "A=1", "nice", "-n", "5", "distcc", "x", "src/dp-usbwifi/native/ap_probe.c"])]),
                             dead + dead)
            # A wrapper script named by CC (or calling a compiler itself) compiles even a suffix-less dead file.
            wrapper = Path(outside) / "my-wrapper"
            wrapper.write_text("#!/bin/sh\nexec zig cc \"$@\"\n", encoding="utf-8")
            self.assertEqual(verdict([ev([str(wrapper), "-c", "src/ev6aac/build.sh"])]), [("build.sh", "unshipped")])
            self.assertEqual(verdict([ev(["/opt/bin/notacompiler", "-c", "src/ev6aac/build.sh"],
                                         env={"CC": "/opt/bin/notacompiler"})]), [("build.sh", "unshipped")])
            self.assertEqual(verdict([ev(["/usr/bin/cc", "-x", "c", "src/ev6aac/build.sh"])]), [("build.sh", "unshipped")])
            # Search paths and arguments injected through the environment.
            wrap = Path(outside) / "w.c"
            wrap.write_text('#include "ap_probe.c"\n', encoding="utf-8")
            self.assertEqual(verdict([ev(["/usr/bin/cc", "-c", str(wrap)],
                                         env={"CPATH": str(root / "src/dp-usbwifi/native")})]),
                             dead + [("native", "unshipped")])  # the dead file and its unshipped search folder
            self.assertEqual(verdict([ev(["/usr/bin/javac", "-d", outside],
                                         env={"JDK_JAVAC_OPTIONS": "src/kr-lanes/stubs/android/os/SystemProperties.java"})]),
                             [("SystemProperties.java", "unshipped")])
            # The repository root as a search path reaches every dead file.
            self.assertEqual([v["kind"] for v in chk.binding_violations([ev(["/usr/bin/cc", "-I", str(root), str(wrap)])],
                                                                        binding, root=root)], ["unshipped"])

    def test_directive_scanner_finds_every_preprocessor_and_assembler_form(self):
        """C-25 우회 5: 레이블 뒤·인라인 asm .incbin, 파일 안 #define include, #import, #embed, 플래그 철자."""
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as outside:
            root = Path(tmp)
            dead = root / "src/dp-usbwifi/native/ap_probe.c"
            dead.parent.mkdir(parents=True)
            dead.write_text("int dead;\n", encoding="utf-8")
            native = str(dead.parent)
            forms = {
                "label.S": 'blob: .incbin "%s"\n' % dead.as_posix(),
                "semi.S": "nop; .incbin \"%s\"\n" % dead.as_posix(),
                "inline.c": '__asm__(".incbin \\"%s\\"");\n' % dead.as_posix(),
                "define.c": '#define F "%s"\n#include F\n' % dead.as_posix(),
                "import.c": '#import "ap_probe.c"\n',
                "next.c": '#include_next <ap_probe.c>\n',
                "embed.c": 'static const char d[] = {\n#embed "ap_probe.c"\n};\n',
            }
            flags = {"import.c": ["--include-directory=" + native], "next.c": ["-I", native],
                     "embed.c": ["--embed-dir=" + native]}
            for name, text in forms.items():
                with self.subTest(form=name):
                    path = Path(outside) / name
                    path.write_text(text, encoding="utf-8")
                    found = chk.binding_violations([{"test": "m.C.test_cp01_x", "cwd": outside,
                                                     "argv": ["/usr/bin/cc", *flags.get(name, []), "-c", str(path)]}],
                                                   binding, root=root)
                    # The dead file (and, when named as a search folder, its unshipped folder) is unshipped.
                    self.assertEqual({(Path(v["path"]).name, v["kind"]) for v in found} - {("native", "unshipped")},
                                     {("ap_probe.c", "unshipped")})
            asm = Path(outside) / "via-wa.S"
            asm.write_text('.incbin "ap_probe.c"\n', encoding="utf-8")
            argfile = Path(outside) / "args.rsp"
            argfile.write_text('"-Wa,-I,%s" "%s"\n' % (native, asm.as_posix()), encoding="utf-8")
            for argv in (["/usr/bin/cc", "-Wa,-I," + native, "-c", str(asm)], ["/usr/bin/cc", "@" + str(argfile)]):
                with self.subTest(argv=argv[1]):
                    found = chk.binding_violations([{"test": "m.C.test_cp01_x", "argv": argv, "cwd": outside}],
                                                   binding, root=root)
                    self.assertIn(("ap_probe.c", "unshipped"), [(Path(v["path"]).name, v["kind"]) for v in found])

    def test_outside_copies_are_judged_by_their_bytes(self):
        """C-25 우회 1·2: 저장소 밖 임시 폴더로 복사한 legacy/·죽은 src 소스도 바이트로 판정(살아 있는 사본은 허용)."""
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as outside:
            root = Path(tmp)
            files = {"src/dp-usbwifi/native/ap_probe.c": "int dead_probe;\n",
                     LEGACY_TOP + "/097r1/src/hooks.c": "int oracle_only;\n",
                     LEGACY_TOP + "/097r1/src/same.c": "int live_and_archived;\n",
                     "src/kr-cptheme/native/item_span.h": "int live_and_archived;\n"}
            for rel, text in files.items():
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_text(text, encoding="utf-8")
            copies = {}
            for rel in files:
                copies[rel] = Path(outside, rel.replace("/", "_"))
                shutil.copyfile(root / rel, copies[rel])
            generated = Path(outside) / "generated.c"
            generated.write_text("int fresh;\n", encoding="utf-8")
            judge = chk.Judge(root)
            self.assertEqual(judge.classify(copies["src/dp-usbwifi/native/ap_probe.c"]), "unshipped")
            self.assertEqual(judge.classify(copies[LEGACY_TOP + "/097r1/src/hooks.c"]), LEGACY_TOP)
            # Bytes identical to a live shipped file are that live file, even if legacy/ archives the same bytes.
            self.assertIsNone(judge.classify(copies[LEGACY_TOP + "/097r1/src/same.c"]))
            self.assertIsNone(judge.classify(generated))
            found = chk.binding_violations([{"test": "m.C.test_cp01_x", "cwd": outside,
                                             "argv": ["/usr/bin/cc", "-c", *map(str, copies.values())]}],
                                           binding, root=root)
            self.assertEqual(sorted(v["kind"] for v in found), sorted([LEGACY_TOP, "unshipped"]))
            # Bytes shared by legacy/** and a live but unmapped repository file (a .smali.inc hook, a tool) are that
            # live file: a non-compiling read is fine, a compilation is unshipped, never a legacy read.
            shared = "int shared_with_tool;\n"
            for rel in (LEGACY_TOP + "/097r1/tools/hook.smali.inc", "tools/hook.smali.inc"):
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_text(shared, encoding="utf-8")
            copy = Path(outside) / "unpacked" / "hook.smali.inc"
            copy.parent.mkdir()
            copy.write_text(shared, encoding="utf-8")
            judge = chk.Judge(root)
            self.assertEqual(judge.classify(copy), "unshipped")
            read = {"test": "m.C.test_cp01_x", "cwd": outside, "argv": ["/usr/bin/mksh", "run.sh", str(copy)]}
            self.assertEqual(chk.binding_violations([read], binding, root=root), [])
            compiled = {"test": "m.C.test_cp01_x", "cwd": outside, "argv": ["/usr/bin/cc", "-c", str(copy)]}
            self.assertEqual([v["kind"] for v in chk.binding_violations([compiled], binding, root=root)],
                             ["unshipped"])

    def test_case_and_extended_prefix_cannot_hide_legacy(self):
        """C-25 우회 3: 대소문자 무시 마운트의 LEGACY/와 Windows \\\\?\\ 접두."""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / LEGACY_TOP).mkdir()
            (root / LEGACY_TOP / "a.c").write_text("int a;\n", encoding="utf-8")
            judge = chk.Judge(root)
            judge.ci = True  # what /mnt/c (DrvFs) and NTFS report
            self.assertEqual(judge.classify(chk.real_path(root) / LEGACY_TOP.upper() / "a.c"), LEGACY_TOP)
            self.assertEqual(chk._strip_extended("\\\\?\\C:\\repo\\x.c"), "C:\\repo\\x.c")
            self.assertEqual(chk._strip_extended("\\\\?\\UNC\\srv\\share\\x"), "\\\\srv\\share\\x")
            if os.name == "nt":
                self.assertEqual(chk.classify_path("\\\\?\\" + str(root / LEGACY_TOP / "a.c"), root), LEGACY_TOP)

    def test_static_scan_catches_joined_and_formatted_legacy_paths(self):
        word = LEGACY_TOP
        for code in ('X = os.path.join(ROOT, "%s", "x.c")' % word, 'X = f"{ROOT}/%s/x.c"' % word,
                     'X = Path(ROOT, "%s")' % word, 'X = str(ROOT) + "/%s/x"' % word, 'X = "src/../%s/x"' % word,
                     'X = "%s/a"' % word.upper(), 'X = ROOT.joinpath("%s")' % word, 'X = ROOT / "%s"' % word):
            with self.subTest(code=code):
                self.assertTrue(chk.static_legacy_refs(code + "\n"), code)
        # A temporary folder's own sub-folder of that name is not the repository oracle.
        for code in ('X = self.dir / "%s"' % word, 'X = "not-%s/x"' % word, 'X = "%s.lpd"' % word):
            with self.subTest(code=code):
                self.assertEqual(chk.static_legacy_refs(code + "\n"), {}, code)

    def test_dead_files_in_shipped_directories_are_unshipped_whatever_the_suffix(self):
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel in ("src/kr-cpclimate/native/hooks_old.c.txt", "src/kr-cpclimate/native/old.bin",
                        "src/ev6aac/prebuilt/libev6aac.so", "toolchain/old/Dead.java"):
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_bytes(b"x\n")
            wrap = root / "tests/core/w.S"
            wrap.parent.mkdir(parents=True)
            wrap.write_text('.incbin "src/kr-cpclimate/native/old.bin"\n', encoding="utf-8")
            events = [{"test": "m.C.test_cp01_x", "cwd": str(root), "argv": argv} for argv in (
                ["/usr/bin/cc", "-x", "c", "-c", "src/kr-cpclimate/native/hooks_old.c.txt"],
                ["/usr/bin/cc", "-c", "tests/core/w.S"],
                ["/usr/bin/ld", "-o", "out", "src/ev6aac/prebuilt/libev6aac.so"],
                ["/usr/bin/javac", "-d", "out", "toolchain/old/Dead.java"])]
            self.assertEqual(sorted(Path(v["path"]).name for v in chk.binding_violations(events, binding, root=root)),
                             ["Dead.java", "hooks_old.c.txt", "libev6aac.so", "old.bin"])
        self.assertTrue(chk.is_toolchain_java("toolchain/manager/app/src/kr/danpung/manager/MainActivity.java"))
        stray = [p.relative_to(chk.ROOT).as_posix() for top in ("toolchain", "packaging", "profiles", "artifacts")
                 for p in (chk.ROOT / top).rglob("*.java")
                 if not chk.is_toolchain_java(p.relative_to(chk.ROOT).as_posix())]
        self.assertEqual(stray, [])
        for base, builder in chk.TOOLCHAIN_JAVA_ROOTS.items():
            self.assertTrue((chk.ROOT / base).exists() and (chk.ROOT / builder).is_file(), base)

    def test_required_driver_without_any_traced_compile_fails(self):
        binding = {"cp01_x": {"harness_driver": "host-c+host-java"}, "cp02_y": {"harness_driver": "host-python"}}
        passed = ["m.C.test_cp01_x", "m.C.test_cp02_y"]
        problems = chk.driver_problems(binding, set(binding), passed, {"java": 3})
        self.assertEqual([(p["driver"], p["variants"]) for p in problems], [("host-c", ["cp01_x"])])
        self.assertEqual(chk.driver_problems(binding, set(binding), passed, {"java": 3, "c": 1}), [])
        self.assertEqual(chk.driver_problems(binding, set(binding), ["m.C.test_cp02_y"], {}), [])

    def test_additional_evasion_vectors_are_blocked(self):
        binding = {"cp01_x": {"binding_role": "SHIPPED_SOURCE"}}
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as outside:
            root = Path(tmp)
            for rel, text in {
                LEGACY_TOP + "/097r1/src/hooks.c": "int oracle;\n",
                LEGACY_TOP + "/097r1/src/lib.rs": "pub fn o() {}\n",
                LEGACY_TOP + "/097r1/src/build.rs": "fn main() {}\n",
                "src/kr-lanes/stubs/android/os/SystemProperties.java": "class P {}\n",
                "src/dp-usbwifi/native/README_dead": "int x;\n",
            }.items():
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_text(text, encoding="utf-8")
            verdict = lambda events: sorted(  # noqa: E731
                (Path(v["path"]).name, v["kind"]) for v in chk.binding_violations(events, binding, root=root))
            ev = lambda argv, cwd=root: {"test": "m.C.test_cp01_x", "argv": argv, "cwd": str(cwd)}  # noqa: E731
            # Equals-attached javac/java flags and --module=jdk.compiler/com.sun.tools.javac.Main.
            self.assertEqual(verdict([ev(["/usr/bin/javac", f"--source-path={LEGACY_TOP}/097r1/src", "-d", outside])]),
                             [("src", LEGACY_TOP)])
            self.assertEqual(verdict([ev(["/usr/bin/java", "--module=jdk.compiler/com.sun.tools.javac.Main",
                                          f"--class-path={LEGACY_TOP}/097r1/src"])]),
                             [("src", LEGACY_TOP)])
            # Backslash #include path in C source.
            win_inc = Path(outside) / "bs.c"
            rel_oracle = (root / LEGACY_TOP / "097r1/src/hooks.c").as_posix().replace("/", "\\")
            win_inc.write_text(f'#include "{rel_oracle}"\n', encoding="utf-8")
            self.assertEqual(verdict([ev(["/usr/bin/cc", "-c", str(win_inc)], cwd=outside)]),
                             [("hooks.c", LEGACY_TOP)])
            # Cargo [lib] path = file, [package] build = file, cargo -C dir, and separated #[path = ...].
            crate = Path(outside) / "c1"
            (crate / "src").mkdir(parents=True)
            (crate / "Cargo.toml").write_text(
                '[package]\nname = "p"\nbuild = "%s"\n[lib]\npath = "%s"\n'
                % ((root / LEGACY_TOP / "097r1/src/build.rs").as_posix(),
                   (root / LEGACY_TOP / "097r1/src/lib.rs").as_posix()), encoding="utf-8")
            self.assertEqual(verdict([ev(["/usr/bin/cargo", "-C", str(crate), "build"], cwd=outside)]),
                             [("build.rs", LEGACY_TOP), ("lib.rs", LEGACY_TOP)])
            rs = Path(outside) / "split_attr.rs"
            rs.write_text('#[path = "%s"]\n#[allow(dead_code)]\nmod o;\n'
                          % (root / LEGACY_TOP / "097r1/src/lib.rs").as_posix(), encoding="utf-8")
            self.assertEqual(verdict([ev(["/usr/bin/rustc", str(rs)], cwd=outside)]), [("lib.rs", LEGACY_TOP)])
            # Suffixless dead file in cwd compiled with -x c.
            self.assertEqual(verdict([ev(["/usr/bin/cc", "-x", "c", "-c", "README_dead"],
                                         cwd=root / "src/dp-usbwifi/native")]),
                             [("README_dead", "unshipped")])
            # Non-compiling --flag=legacy/... reference.
            self.assertEqual(verdict([ev(["/usr/bin/cat", f"--file={LEGACY_TOP}/097r1/src/hooks.c"])]),
                             [("hooks.c", LEGACY_TOP)])
            # In-repository symlink/junction into legacy/** read in-process must be caught by SubprocessTrace._read.
            (root / "tests").mkdir(exist_ok=True)
            in_repo_link = root / "tests" / "in_repo_oracle"
            in_repo_link.mkdir()
            (in_repo_link / "src").mkdir()
            harmless_file = in_repo_link / "src/hooks.c"
            harmless_file.write_bytes(b"ordinary")
            trace = chk.SubprocessTrace(root)
            with trace:
                harmless_file.read_bytes()
            self.assertEqual(trace.reads, [])
            shutil.rmtree(in_repo_link)
            try:
                os.symlink(root / LEGACY_TOP / "097r1", in_repo_link, target_is_directory=True)
            except OSError:
                if os.name != "nt":
                    raise
                import _winapi
                _winapi.CreateJunction(str(root / LEGACY_TOP / "097r1"), str(in_repo_link))
            try:
                with trace:
                    trace.current = "m.C.test_cp01_x"
                    (in_repo_link / "src/hooks.c").read_bytes()
                    if os.name == "posix":
                        (in_repo_link / "../097r1/src/hooks.c").read_bytes()
                self.assertEqual(len(trace.reads), 2 if os.name == "posix" else 1)
                self.assertEqual([v["kind"] for v in chk.binding_violations([], binding, root=root, reads=trace.reads)],
                                 ["legacy-read"] * len(trace.reads))
            finally:
                if os.name == "nt" and not in_repo_link.is_symlink():
                    os.rmdir(in_repo_link)
