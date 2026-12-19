# SPDX-License-Identifier: GPL-3.0-or-later
"""단풍 공개 저장소의 대응 소스만으로 네이티브·D-native 산출물을 독립 재빌드할 수 있는지 실증한다 (C-06 · C-25).

0.9.7-r3부터 설치 USB ZIP에는 `source/` 트리를 동봉하지 않고 `NEMESIS.data`, `packages/danpung.zip`,
`BUILD_RECEIPT.json` 3개 항목만 싣는다. 후보 ZIP(DANPUNG_CP_TEST_ARCHIVE)이 주어지면 바깥 ZIP에
`source/` 항목이 0개임을 검증한 뒤 내부 패키지의 런타임 조각과 공개 저장소 대응 소스
(`tools/outer_sources.outer_sources`)의 독립 재빌드 결과를 바이트 대조한다.
- 단일 대응표 · 패키저 묶음 · native_stages.py · 조각 조립기들이 같은 경로·플래그를 쓰는지 대조(모든 OS)
- 추출 폴더를 작업 디렉터리로 삼아 source/native-porter/build.py로 iap2-session · carplay-core를 컴파일·링크하고
  formats.bin · pcm_write.bin · converter.bin을 재조립해 내부 패키지 멤버와 바이트 대조, 컴파일러 의존 파일에
  저장소 경로 0건, 헤더·.incbin 입력 삭제 음성 대조(Linux/WSL)
- 선택형 EV6 어댑터 변형의 libev6aac.so를 대응 소스만으로 재링크해 출고 멤버와 바이트 대조(Linux/WSL)
- 추출한 source/d-native/의 공개 빌드 진입점(toolchain/native-source/build_d_native.py)으로
  libDLanes.so · bin/DCore 빌드, rustc 의존 파일에 저장소 경로 0건, binary-pins.json 핀 대조(Linux/WSL)
Windows에는 ARM 도구가 없으므로 실행 단계만 건너뛰고, Linux에서는 도구가 없으면 실패한다.
"""
import ast
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile

ROOT = Path(__file__).resolve().parents[2]
for extra in (ROOT / "tools", ROOT / "toolchain/chain"):
    if str(extra) not in sys.path:
        sys.path.insert(0, str(extra))
import outer_sources  # noqa: E402
import package_format as fmt  # noqa: E402

CACHE = Path.home() / ".cache/danpung"
ZIG = CACHE / "zig/zig-x86_64-linux-0.17.1/zig"
BINUTILS = CACHE / "arm-binutils-root/usr/bin"
DRIVER = "source/native-porter/build.py"
FRAGMENTS = {"carplay-audio-formats": ("formats.bin", "pcm_write.bin"), "carplay-utils-converter": ("converter.bin",)}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def load(rel, name):
    """Import a repository script by path under a unique module name (several are called build.py)."""
    import importlib.util

    spec = importlib.util.spec_from_file_location(name, ROOT / rel)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def candidate():
    """(repo corresponding sources, expected runtime fragments, origin) with outer-ZIP 0-source enforcement."""
    archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
    files = outer_sources.outer_sources()
    if archive:
        with zipfile.ZipFile(archive) as outer:
            outer_files = {n: outer.read(n) for n in outer.namelist() if not n.endswith("/")}
            fmt.verify_no_outer_sources(outer_files)
            if set(outer_files) != fmt.OUTER_INSTALL_MEMBERS:
                raise AssertionError(f"외부 설치 ZIP 구성 오류: {sorted(outer_files)}")
            receipt = json.loads(outer_files["BUILD_RECEIPT.json"])
            if receipt.get("outer_sources") != 0:
                raise AssertionError(f"BUILD_RECEIPT.json outer_sources != 0: {receipt.get('outer_sources')!r}")
            inner = fmt.read_zip(outer_files["packages/danpung.zip"])
        expected = {f"{feature}/{name}": inner[f"files/native-porter/{feature}/{name}"]
                    for feature, names in FRAGMENTS.items() for name in names}
        return files, expected, f"후보 ZIP {archive} (공개 저장소 대응 소스)"
    import ev6_codec
    import native_audio_formats

    bundled = {**native_audio_formats.bundle()[0], **ev6_codec.package_members()[0]}
    expected = {f"{feature}/{name}": bundled[f"files/native-porter/{feature}/{name}"]
                for feature, names in FRAGMENTS.items() for name in names}
    return files, expected, "저장소 대응 소스"


def extract(files, directory):
    for name, data in files.items():
        path = Path(directory, *PurePosixPath(name).parts)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)


def require_tools(*paths):
    missing = [str(p) for p in paths if not Path(p).is_file()]
    if missing and os.name == "nt":
        raise unittest.SkipTest("Windows 호스트에는 ARM 도구가 없음(WSL에서 실행): " + ", ".join(missing))
    if missing:
        raise AssertionError("독립 재빌드 도구 누락(toolchain/chain/rebuild.py fetch-tools): " + ", ".join(missing))


def fresh_dir(prefix):
    path = Path(tempfile.mkdtemp(prefix=prefix)).resolve()
    if path.is_relative_to(ROOT.resolve()):
        raise AssertionError(f"임시 폴더가 저장소 안에 있음: {path}")
    return path


class OuterSourceTable(unittest.TestCase):
    """단일 대응표와 패키저·체인·조립기의 정합(도구 없이 모든 OS에서 실행)."""

    def test_table_covers_every_compile_input_and_include(self):
        spec = outer_sources.load_spec()
        native = outer_sources.native_porter_map()
        # The count comes from the table itself (BUILD.json files + the top-level spec/driver/license).
        self.assertEqual(len(native), len(outer_sources.NATIVE_TOP_FILES)
                         + sum(len(outer_sources.feature_files(f)) for f in outer_sources.SPEC_FEATURES))
        self.assertEqual(sorted({m.split("/")[2] for m in native if m.count("/") == 3}),
                         sorted(outer_sources.SPEC_FEATURES))
        for feature in outer_sources.SPEC_FEATURES:
            files = outer_sources.feature_files(feature)
            for name, rel in files.items():
                self.assertTrue((ROOT / rel).is_file(), rel)
                path = ROOT / rel
                if path.suffix not in (".c", ".h", ".inc", ".S"):
                    continue
                text = path.read_text(encoding="utf-8")
                cfg = spec["features"][feature].get("zig_cc", {})
                macros = {k: v for u in cfg.get("units", []) for k, v in u.get("defines", {}).items()}
                for quoted in re.findall(r'^[ \t]*#[ \t]*include[ \t]*"([^"]+)"', text, re.M):
                    self.assertIn(quoted, files, f"{feature}/{name}: #include \"{quoted}\" 가 대응표에 없음")
                for angled in re.findall(r'^[ \t]*#[ \t]*include[ \t]*<([^>]+)>', text, re.M):
                    self.assertNotIn(angled, files)  # toolchain headers only (stddef.h, stdint.h, host-test libc)
                for operand in re.findall(r'^[ \t]*\.incbin[ \t]+(\S+)', text, re.M):
                    target = operand.strip('"') if operand.startswith('"') else macros.get(operand)
                    self.assertIn(target, files, f"{feature}/{name}: .incbin {operand} 입력이 대응표에 없음")

    def test_mapping_is_exact_and_never_by_basename(self):
        self.assertEqual(outer_sources.members_for("src/kr-cpclimate/native/seg.S"),
                         ("source/native-porter/carplay-core/seg.S",))
        self.assertEqual(outer_sources.members_for("src/kr-cptheme/native/seg.S"),
                         ("source/native-porter/iap2-session/seg.S",))
        self.assertEqual(outer_sources.members_for("src/kr-cpclimate/native/hooks_old.c"), ())
        self.assertEqual(outer_sources.members_for("LICENSE"),
                         ("source/d-native/LICENSE", "source/native-porter/LICENSE"))
        self.assertEqual(outer_sources.members_for("third_party/diplay-derived/crates/dcp-info/src/lib.rs"),
                         ("source/d-native/third_party/diplay-derived/crates/dcp-info/src/lib.rs",))
        for name in ("ev6aac.rs", "providers.rs", "stream.rs", "ev6aac.c"):
            self.assertFalse(outer_sources.in_default_set("src/ev6aac/" + name))
            self.assertIn("source/native-porter/carplay-utils-converter/" + name,
                          outer_sources.native_porter_map(include_adapter=True))
        mapping = outer_sources.outer_source_map()
        self.assertEqual(len(mapping), len(set(mapping)))
        for member, rel in mapping.items():
            self.assertIn(member, outer_sources.members_for(rel))
            self.assertTrue(outer_sources.in_default_set(rel), rel)

    def test_private_plan_pins_cover_the_table(self):
        import projection_source_plans

        for feature, (_, _, pins) in projection_source_plans.TARGETS.items():
            files = outer_sources.feature_files(feature)
            # Every pinned plan input is shipped under its own basename, and every compile input is pinned.
            self.assertEqual({Path(rel).name: rel for rel in pins}.items() <= files.items(), True, feature)
            compile_inputs = {n: r for n, r in files.items() if not n.endswith((".NOTICE", ".LIVI-COMMIT"))}
            self.assertEqual(set(compile_inputs.values()), set(pins), feature)
            for rel, digest in pins.items():
                self.assertEqual(sha((ROOT / rel).read_bytes()), digest, rel)

    def test_asm_bundles_are_subsets_of_the_generated_tree(self):
        import ev6_codec
        import native_audio_formats
        import package_usb

        generated = outer_sources.outer_sources()
        for members, _ in (native_audio_formats.bundle(), ev6_codec.package_members()):
            runtime, split = fmt.split_native_sources(members)
            self.assertTrue(split)
            self.assertFalse(any(k.rsplit("/", 1)[-1] not in fmt.NATIVE_RUNTIME_NAMES
                                 for k in runtime if k.startswith("files/native-porter/")))
            for name, data in split.items():
                self.assertEqual(generated.get(name), data, name)
        # 0.9.7-r3: 외부 USB source/ 패킹 함수와 강제 검증은 제거되고 0개 보증만 남는다.
        self.assertFalse(hasattr(package_usb, "outer_source_tree"))
        self.assertFalse(hasattr(fmt, "verify_outer_sources"))
        fmt.verify_no_outer_sources({"NEMESIS.data": b"", "packages/danpung.zip": b"", "BUILD_RECEIPT.json": b"{}"})
        with self.assertRaises(SystemExit):
            fmt.verify_no_outer_sources({"NEMESIS.data": b"", "source/d-native/LICENSE": b""})

    def test_d_native_support_set_is_closed_and_robust(self):
        support = outer_sources.d_native_support()
        self.assertLessEqual(set(outer_sources.D_NATIVE_SUPPORT_FILES), set(support))
        self.assertTrue({p.relative_to(ROOT).as_posix() for p in (ROOT / "tools/d_native").glob("*.py")} <= set(support))
        files = outer_sources.d_native_sources()
        for rel in outer_sources.D_NATIVE_REQUIRED:
            self.assertIn("source/d-native/" + rel, files)
        with self.assertRaises(ValueError):  # a script importing a module that is not shipped is refused
            outer_sources.check_python_closure({"tools/d_native/x.py": b"import not_shipped_helper\n"})
        absolute = str(ROOT).encode()
        self.assertEqual([m for m, d in files.items() if absolute in d], [])

    def test_shipped_source_directories_hold_no_unlisted_files(self):
        # -I/.incbin search folders of shipped native sources: every other file there is a known build note or
        # prebuilt output (never a compile input; cp_history_check judges each one as unshipped).
        extras = {"src/ev6aac/build.sh", "src/ev6aac/recipe.json", "src/kr-livepatch/audio-formats/formats.bin",
                  "src/kr-livepatch/audio-formats/pcm_write.bin", "src/kr-livepatch/audio-formats/recipe.json"}
        mapped = {*outer_sources.native_porter_map(include_adapter=True).values(),
                  *outer_sources.outer_source_map().values()}
        found = set()
        for folder in outer_sources.source_dirs():
            if folder.startswith(outer_sources.D_NATIVE_ROOTS):
                continue
            found |= {p.relative_to(ROOT).as_posix() for p in (ROOT / folder).iterdir() if p.is_file()}
        self.assertEqual(found - mapped, extras)

    def test_native_stages_reads_the_shipped_build_spec(self):
        source = (ROOT / "toolchain/chain/native_stages.py").read_text(encoding="utf-8")
        self.assertIn('ROOT / "toolchain/native-source/BUILD.json"', source)
        literals = {n.value for n in ast.walk(ast.parse(source)) if isinstance(n, ast.Constant) and isinstance(n.value, str)}
        for flag in ("-mcpu=cortex_a8", "-mcpu=cortex-a8", "thumb-freestanding-eabi", "--emit-relocs", "-Ttext",
                     "-fno-builtin", "--no-dynamic-linker", "danpung_nav_transport", "src/kr-cpclimate/native",
                     "src/kr-cptheme/native", "src/kr-aanav/transport.S", "src/kr-wired/utf8_prefix.S"):
            self.assertNotIn(flag, literals, f"native_stages.py에 BUILD.json 밖의 빌드 값 {flag!r}")
        import native_stages

        self.assertEqual(native_stages.SOURCE_BUILD, ROOT / outer_sources.SPEC_REL)
        self.assertEqual(native_stages._source_path("carplay-core", "d_micro_abi_v2.h"),
                         ROOT / "src/d-native/include/d_micro_abi_v2.h")

    def test_assembler_flags_match_the_fragment_builders(self):
        import native_asm

        spec = outer_sources.load_spec()["features"]
        captured = []

        def fake_run(command, *a, **kw):
            captured.append([str(c) for c in command])
            return subprocess.CompletedProcess(command, 1, b"", b"stop")

        with mock.patch.object(native_asm.subprocess, "run", fake_run), self.assertRaises(ValueError):
            native_asm.assemble(ROOT / "src/kr-livepatch/audio-formats/formats.S", Path("/opt/as"))
        command = captured[0]
        for feature, unit in (("carplay-audio-formats", 0), ("carplay-audio-formats", 1), ("aa-receiver", 2)):
            self.assertEqual(command[1:-3], spec[feature]["units"][unit]["asflags"])
        build_ev6aac = load("toolchain/native-features/build_ev6aac.py", "danpung_build_ev6aac")

        calls = []

        def fake_ev6(args, env=None, cwd=None, check=True, timeout=None):
            args = [str(a) for a in args]
            calls.append(args)
            if "-o" in args:
                Path(cwd, args[args.index("-o") + 1]).write_bytes(b"x")
            elif "binary" in args:
                Path(cwd, args[-1]).write_bytes(b"\x00\x01")

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(build_ev6aac.subprocess, "run", fake_ev6), \
                mock.patch.dict(build_ev6aac.ARM["rust_object"].__globals__, rust_compiler=lambda *_: "/opt/rustc"), \
                mock.patch.dict(build_ev6aac.ARM, rust_builtins=lambda _: "/opt/libcompiler_builtins.rlib"):
            build_ev6aac.build(Path(tmp) / "w", Path("/opt/zig"), Path("/opt/bin/arm-linux-gnueabi-as"))
        unit = spec["carplay-utils-converter"]["units"][0]
        assembler = next(c for c in calls if c[0].endswith("arm-linux-gnueabi-as"))
        linker = next(c for c in calls if c[0].endswith("arm-linux-gnueabi-ld"))
        sections = [c[c.index("-j") + 1] for c in calls if c[0].endswith("objcopy")]
        self.assertEqual(assembler[1:assembler.index("-o")], unit["asflags"])
        self.assertEqual([Path(a).name if a.endswith(".ld") else a for a in linker[1:linker.index("-o")]],
                         unit["ldflags"])
        self.assertEqual(sections, unit["extract"])
        # The optional EV6 adapter unit (libev6aac.so) uses the same flags and import stubs as build_ev6aac.py.
        adapter = spec["carplay-utils-converter"]["adapter"]
        self.assertEqual({k: list(v) for k, v in build_ev6aac.IMPORTS.items()}, adapter["imports"])
        codec = next(c for c in calls if c[0] == "/opt/rustc")
        self.assertEqual(codec[-1], "ev6aac.rs")
        self.assertEqual(codec[1:codec.index("--emit=obj")],
                         [*outer_sources.load_spec()["toolchain"]["rust"]["flags"], "-C",
                          "opt-level=" + adapter["opt_level"]])
        self.assertFalse(any("ev6aac.c" in c for c in calls))
        linked = next(c for c in calls if c[1] == "ld.lld" and "libev6aac.so" in c)
        self.assertEqual(linked[2:2 + len(adapter["ldflags"])], adapter["ldflags"])
        self.assertEqual(linked[2 + len(adapter["ldflags"]):linked.index("-soname")], adapter["link"])
        self.assertIn("/opt/libcompiler_builtins.rlib", linked)

    def test_zig_flags_match_the_stockless_feature_build(self):
        features_build = load("toolchain/native-features/build.py", "danpung_native_features_build")

        spec = outer_sources.load_spec()["features"]
        for module, feature in (("climate", "carplay-core"), ("theme", "iap2-session")):
            folder, target, sources, entry = features_build.MODULES[module]
            cfg = spec[feature]["zig_cc"]
            self.assertEqual(cfg["flags"], ["-target", target, *features_build.COMMON_FLAGS])
            self.assertEqual(tuple(u["source"] for u in cfg["units"]), sources)
            self.assertEqual(folder, Path(spec[feature]["files"]["seg.S"]).parts[1])


class IndependentRebuild(unittest.TestCase):
    """source/만 추출한 빈 폴더에서 저장소 참조 없이 실제로 컴파일한다(Linux/WSL)."""

    @classmethod
    def setUpClass(cls):
        require_tools(ZIG, BINUTILS / "arm-linux-gnueabi-as", BINUTILS / "arm-linux-gnueabi-ld",
                      BINUTILS / "arm-linux-gnueabi-objcopy")
        cls.files, cls.expected, cls.origin = candidate()
        cls.work = fresh_dir("danpung-outer-src-")
        cls.addClassCleanup(shutil.rmtree, cls.work, True)
        extract(cls.files, cls.work)

    def driver(self, tree, out, *features):
        command = [sys.executable, "-I", "-B", "-X", "utf8", str(tree / DRIVER), "--zig", str(ZIG),
                   "--binutils", str(BINUTILS), "--out", str(out),
                   *(x for f in features for x in ("--feature", f))]
        return subprocess.run(command, cwd=tree / "source/native-porter", capture_output=True, text=True,
                              encoding="utf-8", errors="replace", timeout=600)

    def test_native_porter_sources_rebuild_without_the_repository(self):
        out = self.work / "out"
        proc = self.driver(self.work, out)
        self.assertEqual(proc.returncode, 0, f"{self.origin}: {proc.stdout}\n{proc.stderr}")
        report = json.loads((out / "report.json").read_text(encoding="utf-8"))
        self.assertEqual(set(report), set(outer_sources.SPEC_FEATURES))
        # (3) the reassembled fragments are byte-identical to the members the vehicle executor reads
        for key, data in self.expected.items():
            self.assertEqual((out / key).read_bytes(), data, f"{self.origin}: {key} 재조립 불일치")
        native_specs = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/chain-specs/native-specs.json").read_bytes())
        expected_utf8 = bytes.fromhex(native_specs["libautoreceiver_infobank.so"]["utf8_bytes_hex"])
        self.assertEqual((out / "aa-receiver/utf8_prefix.bin").read_bytes(), expected_utf8)
        self.assertNotEqual((out / "aa-receiver/transport.bin").read_bytes(),
                            (out / "aa-receiver/transport-off.bin").read_bytes())
        for feature in ("carplay-core", "iap2-session"):
            code = (out / feature / "feature-code.bin").read_bytes()
            self.assertEqual(code[-32:-24], b"DPTRMP02")
            contract = json.loads((ROOT / "toolchain/native-recipes" / feature / "recipe.json").read_bytes())
            self.assertEqual(sha(code), contract["payload_sha256"])
        # Depfiles: every dependency is in the extracted tree or the toolchain, never in the repository.
        root = ROOT.resolve()
        deps = 0
        dep_names = {}
        for feature in outer_sources.SPEC_FEATURES:
            seen = set()
            for depfile in (out / feature).glob("*.d"):
                text = depfile.read_text(encoding="utf-8").replace("\\\n", " ")
                # rustc emits one rule per target plus empty source rules. Validate every prerequisite.
                rules = [row.partition(":") for row in text.splitlines() if row.strip()]
                self.assertTrue(rules and all(colon for _, colon, _ in rules), depfile)
                for token in (word for _, _, deps_row in rules for word in deps_row.split()):
                    path = Path(self.work / "source/native-porter" / feature, token).resolve()
                    deps += 1
                    seen.add(path.name)
                    self.assertFalse(path.is_relative_to(root), f"{depfile.name}: 저장소 의존 {path}")
                    self.assertTrue(path.is_relative_to(self.work) or path.is_relative_to(CACHE.resolve()),
                                    f"{depfile.name}: 추출 폴더·도구 밖 의존 {path}")
            dep_names[feature] = seen
        self.assertGreater(deps, 15)
        self.assertLessEqual({"item_span.rs", "item_span.h", "theme.h", "d_micro_abi_v2.h"}, dep_names["iap2-session"])
        self.assertLessEqual({"cpc.h", "d_micro_abi_v2.h", "link_seg.inc"}, dep_names["carplay-core"])
        for command in (c for row in report.values() for c in row["commands"]):
            self.assertFalse([a for a in command["argv"] if str(root) in a], command)

    def test_missing_header_or_incbin_input_breaks_the_build(self):
        # .incbin inputs never appear in depfiles, so each input is also proven necessary by deleting it.
        for feature, name in (("iap2-session", "item_span.rs"), ("iap2-session", "item_span.h"),
                              ("iap2-session", "theme.h"),
                              ("carplay-core", "cpc.h"), ("carplay-core", "link_seg.inc"),
                              ("carplay-core", "d_micro_abi_v2.h"), ("carplay-utils-converter", "utils.ld")):
            with self.subTest(feature=feature, name=name):
                tree = fresh_dir("danpung-outer-neg-")
                self.addCleanup(shutil.rmtree, tree, True)
                extract(self.files, tree)
                victim = tree / "source/native-porter" / feature / name
                self.assertTrue(victim.is_file() and (tree / DRIVER).is_file(),
                                f"{self.origin}: source/native-porter/{feature}/{name} 또는 build.py 누락")
                victim.unlink()
                spec_path = tree / "source/native-porter/BUILD.json"
                spec = json.loads(spec_path.read_bytes())
                del spec["features"][feature]["files"][name]  # pass the driver's own inventory check
                spec_path.write_text(json.dumps(spec), encoding="utf-8")
                proc = self.driver(tree, tree / "out", feature)
                self.assertNotEqual(proc.returncode, 0, f"{feature}/{name} 삭제에도 빌드 성공")
                self.assertIn("실패", proc.stderr)
                self.assertIn(name, proc.stderr, f"{feature}/{name} 삭제 실패 원인이 해당 파일 누락이 아님: {proc.stderr}")


class IndependentAdapterRebuild(unittest.TestCase):
    """선택형 EV6 어댑터 변형: source/만으로 libev6aac.so를 링크해 출고 멤버와 바이트 대조(Linux/WSL)."""

    def test_adapter_variant_rebuilds_libev6aac_from_source_only(self):
        require_tools(ZIG, BINUTILS / "arm-linux-gnueabi-as")
        import ev6_codec

        files, _, origin = candidate()
        if outer_sources.NATIVE_PREFIX + "carplay-utils-converter/ev6aac.rs" not in files:
            # Official packages carry no adapter: prove the adapter variant from the packager's own generator.
            files = outer_sources.outer_sources(include_adapter=True)
            origin = "저장소 생성 source/(EV6 어댑터 변형)"
        expected = ev6_codec.package_members(include_adapter=True)[0][
            "files/native-porter/carplay-utils-converter/libev6aac.so"]
        work = fresh_dir("danpung-outer-ev6-")
        self.addCleanup(shutil.rmtree, work, True)
        extract(files, work)
        out = work / "out"
        proc = subprocess.run([sys.executable, "-I", "-B", "-X", "utf8", str(work / DRIVER), "--zig", str(ZIG),
                               "--binutils", str(BINUTILS), "--out", str(out), "--feature", "carplay-utils-converter"],
                              cwd=work / "source/native-porter", capture_output=True, text=True,
                              encoding="utf-8", errors="replace", timeout=600)
        self.assertEqual(proc.returncode, 0, f"{origin}: {proc.stdout}\n{proc.stderr}")
        self.assertEqual((out / "carplay-utils-converter/libev6aac.so").read_bytes(), expected,
                         f"{origin}: libev6aac.so 재링크 불일치")
        depfile = (out / "carplay-utils-converter/adapter.d").read_text(encoding="utf-8")
        self.assertNotIn(str(ROOT.resolve()), depfile)
        for name in ("ev6aac.rs", "providers.rs", "stream.rs"):
            self.assertIn(name, depfile)
        self.assertNotIn("ev6aac.c", depfile)


class IndependentDNativeRebuild(unittest.TestCase):
    """추출한 source/d-native/만으로 Rust 산출물 2종을 빌드하고 배포 핀과 대조한다(Linux/WSL)."""

    def test_d_native_products_rebuild_from_extracted_tree(self):
        if os.name == "nt":
            self.skipTest("Rust ARM 대상·musl 캐시는 WSL에만 있음")
        as_bin = next((p for p in (BINUTILS / "arm-linux-gnueabi-as",
                                   Path(shutil.which("arm-linux-gnueabi-as")) if shutil.which("arm-linux-gnueabi-as")
                                   else None) if p and p.is_file()), BINUTILS / "arm-linux-gnueabi-as")
        rustc = next((p for p in (CACHE / "rust-1.98.1/bin/rustc",
                                  Path(shutil.which("rustc")) if shutil.which("rustc") else None,
                                  Path.home() / ".cargo/bin/rustc") if p and p.is_file()),
                     CACHE / "rust-1.98.1/bin/rustc")
        require_tools(as_bin, rustc)
        rustc_sysroot = Path(subprocess.check_output([str(rustc), "--print", "sysroot"], text=True).strip()).resolve()
        files, _, origin = candidate()
        work = fresh_dir("danpung-outer-dnative-")
        self.addCleanup(shutil.rmtree, work, True)
        extract({n: d for n, d in files.items() if n.startswith("source/d-native/")}, work)
        tree = work / "source/d-native"
        out = work / "out"
        # The public build-only entry shipped in source/d-native/ (no private fixtures, no repository).
        self.assertTrue((tree / "toolchain/native-source/build_d_native.py").is_file(), origin)
        proc = subprocess.run([sys.executable, "-I", "-B", "-X", "utf8", str(ROOT / "tests/porting/outer_dnative_build.py"),
                               str(tree), str(out)], cwd=tree, capture_output=True, text=True,
                              encoding="utf-8", errors="replace", timeout=1800)
        self.assertEqual(proc.returncode, 0, f"{origin}: {proc.stderr[-4000:]}")
        result = json.loads(proc.stdout.strip().splitlines()[-1])
        root = str(ROOT.resolve())
        self.assertTrue(Path(result["entry"]).is_relative_to(tree), result["entry"])
        self.assertTrue(all(Path(v).is_relative_to(tree) for v in result["modules"].values()), result["modules"])
        cargo = [c for c in result["calls"] if Path(c["argv"][0]).name.startswith("cargo")]
        self.assertTrue(cargo)
        self.assertFalse([c for c in result["calls"] if root in c["cwd"] or any(root in a for a in c["argv"])])
        # rustc depfiles: every dependency is the build's own copy of the tree, the tree or the tool cache.
        deps = [Path(d).resolve() for d in result["deps"]]
        self.assertGreater(len(deps), 20)
        for suffix in ("d-lanes/src/lanes.rs", "d-core/src/ctl/settings/modules/lanes.rs"):
            self.assertTrue(any(d.as_posix().endswith("/" + suffix) for d in deps), suffix)
        self.assertEqual([d for d in deps if d.is_relative_to(ROOT.resolve())], [], f"{origin}: 저장소 의존")
        allowed = (tree, Path(tempfile.gettempdir()).resolve(), CACHE.resolve(), rustc_sysroot)
        self.assertEqual([d for d in deps if not any(d.is_relative_to(a) for a in allowed)], [],
                         f"{origin}: 추출 트리·도구 캐시 밖 의존")
        pins = json.loads((tree / "packaging/binary-pins.json").read_bytes())
        mismatch = {n: (d, pins.get("d-native/" + n)) for n, d in result["products"].items()
                    if pins.get("d-native/" + n) != d}
        self.assertEqual(mismatch, {}, f"{origin}: 추출 source/d-native/ 빌드 산출물과 packaging/binary-pins.json "
                         "핀 불일치(소스 변경 후 핀 미동기화이면 리드의 핀 동기화 대상) {산출물: (빌드, 핀)}")


if __name__ == "__main__":
    unittest.main()
