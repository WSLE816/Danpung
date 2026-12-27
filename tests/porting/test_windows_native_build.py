"""Windows의 Native 조립·SmaliTool 결정론·D-native 빌드와 프리빌트 재사용 회귀."""
from __future__ import annotations

import importlib.util
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
from types import SimpleNamespace
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]

import common as chain_common  # noqa: E402
import dex_stages  # noqa: E402
import fetch_tools  # noqa: E402
import package_format as fmt  # noqa: E402
import package_usb  # noqa: E402
import rebuild  # noqa: E402
import rust_cross  # noqa: E402
import rust_toolchain  # noqa: E402


def _load_build_d_native():
    spec = importlib.util.spec_from_file_location("build_d_native_mod", ROOT / "tools/build-d-native.py")
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    # The CLI imports tools/d_native/build.py under the same short name as the
    # host JAR builder. Keep both the import cache and search path local here.
    with patch.dict(sys.modules), patch.object(sys, "path", list(sys.path)):
        sys.modules.pop("build", None)
        spec.loader.exec_module(mod)
    return mod


def _windows_build_env(**settings):
    # The simulated CLI must not change pathlib, Git's environment or other tests.
    env = dict(os.environ, DANPUNG_NO_WSL="1", **settings)
    return SimpleNamespace(**{**vars(os), "name": "nt", "environ": env, "getenv": env.get})


def _make_arm_elf32(*, e_type: int = 2, e_machine: int = 40, e_flags: int = 0x05000200, ph_type: int = 1) -> bytes:
    """Minimal syntactically valid ARMv7 EABI5 ELF32 header + 1 program header."""
    ehdr = struct.pack(
        "<16sHHIIIIIHHHHHH",
        b"\x7fELF\x01\x01\x01" + b"\x00" * 9,
        e_type, e_machine, 1, 0, 52, 0, e_flags, 52, 32, 1, 0, 0, 0,
    )
    phdr = struct.pack("<8I", ph_type, 0, 0, 0, 84, 84, 5, 4096)
    return ehdr + phdr


class WindowsNativeBuildTest(unittest.TestCase):
    def setUp(self):
        td = tempfile.TemporaryDirectory()
        self.addCleanup(td.cleanup)
        self.work = Path(td.name).resolve()

    def test_arm_elf32_static_audit_accepts_valid_and_rejects_bad(self):
        rebuild._audit_arm_elf32_static(_make_arm_elf32(e_type=2), "ok-exec", expected_type=2)
        rebuild._audit_arm_elf32_static(_make_arm_elf32(e_type=3, ph_type=2), "ok-dyn", expected_type=3)
        # Wrong machine (x86_64=62)
        with self.assertRaises(RuntimeError):
            rebuild._audit_arm_elf32_static(_make_arm_elf32(e_machine=62), "bad-arch", expected_type=2)
        # Hard-float ABI flag (EF_ARM_ABI_FLOAT_HARD = 0x400)
        with self.assertRaises(RuntimeError):
            rebuild._audit_arm_elf32_static(_make_arm_elf32(e_flags=0x05000400), "hardfloat", expected_type=2)
        # Static executable carrying PT_DYNAMIC (2) or PT_INTERP (3)
        with self.assertRaises(RuntimeError):
            rebuild._audit_arm_elf32_static(_make_arm_elf32(e_type=2, ph_type=2), "dyn-exec", expected_type=2)
        with self.assertRaises(RuntimeError):
            rebuild._audit_arm_elf32_static(_make_arm_elf32(e_type=2, ph_type=3), "interp-exec", expected_type=2)
        # Truncated ELF
        with self.assertRaises(RuntimeError):
            rebuild._audit_arm_elf32_static(b"\x7fELF\x01\x01\x01", "short", expected_type=2)

    def test_env_with_libs_uses_os_pathsep(self):
        fake_bsdiff = self.work / "bsdiff-root"
        (fake_bsdiff / "bsdiff4").mkdir(parents=True)
        extra_bin = self.work / "extra-bin"
        extra_bin.mkdir()
        tools = chain_common.ToolEnv(self.work / "empty-cache", bsdiff_path=fake_bsdiff)
        try:
            env = tools.env_with_libs(extra_path=extra_bin)
            self.assertEqual(env["PYTHONDONTWRITEBYTECODE"], "1")
            self.assertEqual(env["PYTHONUTF8"], "1")
            self.assertTrue(env["PATH"].startswith(str(extra_bin) + os.pathsep))
            self.assertEqual(env["PYTHONPATH"].split(os.pathsep, 1)[0], str(fake_bsdiff.resolve()))
        finally:
            tools.close()

    def test_build_d_native_windows_rebuilds_without_wsl_when_sources_dirty(self):
        mod = _load_build_d_native()
        out_dir = self.work / "d-native-out"
        with (
            patch.object(mod, "os", _windows_build_env()),
            patch.object(mod, "d_native_sources_clean", return_value=False),
            patch.object(mod, "publish", side_effect=AssertionError("프리빌트를 재사용하면 안 된다")),
            patch.object(mod, "windows_build") as rebuilt,
            patch.object(mod, "reexec_in_wsl", side_effect=AssertionError("wsl.exe must not be invoked")),
        ):
            with patch.object(mod.sys, "argv", ["build-d-native.py", "--verify", "--fast", "--output", str(out_dir)]):
                mod.main()
            rebuilt.assert_called_once()
            with patch.object(mod.sys, "argv", ["build-d-native.py", "--verify", "--fast", "--force-wsl"]), \
                    self.assertRaises(SystemExit) as ctx:
                mod.main()
            self.assertIn("DANPUNG_NO_WSL=1", str(ctx.exception.code))
            rebuilt.assert_called_once()

    def test_build_d_native_windows_receipt_never_claims_qemu_tests(self):
        """WSL에 시험을 맡겼는지와 무관하게 Windows 영수증에는 이 호스트가 실행한 시험만 적는다."""
        mod = _load_build_d_native()

        def fake_build(products, *_a, **_kw):
            (products / "bin").mkdir(parents=True)
            for name in mod.PRODUCT_NAMES:
                (products / name).write_bytes(name.encode("ascii"))

        for no_wsl in ("1", "0"):
            with self.subTest(no_wsl=no_wsl), patch.object(mod, "os", _windows_build_env()) as fake_os, \
                    patch.object(mod, "check_sources"), patch.object(mod, "d_native_source_digest", return_value="a" * 64), \
                    patch.object(mod, "rust_tools", return_value=(None, None, None)), \
                    patch.object(mod, "program", return_value=None), patch.object(mod, "build_imports", return_value=None), \
                    patch.object(mod, "build", side_effect=fake_build), patch.object(mod, "verify_static_products") as static, \
                    patch.object(mod, "check_pins") as pins, patch.object(mod, "reexec_in_wsl") as wsl, \
                    patch.object(mod, "add_guest_files") as guest_files:
                fake_os.environ["DANPUNG_NO_WSL"] = no_wsl
                out_dir = self.work / f"receipt-{no_wsl}"
                mod.windows_build(SimpleNamespace(fast=False, report_pins=False, wave=mod.DEFAULT_WAVE, output=out_dir), None)
                receipt = json.loads(next(out_dir.glob("*/" + mod.BUILD_RECEIPT_NAME)).read_text(encoding="utf-8"))
                self.assertEqual(receipt["host_os"], "windows-native")
                self.assertEqual(receipt["qemu_tests"], {"g_elf5": False, "dcore_selftest": False})
                self.assertEqual(wsl.called, no_wsl == "0")
                self.assertEqual(guest_files.called, no_wsl == "0")  # WSL은 이 PC가 만든 시험 파일만 실행한다.
                static.assert_called_once()
                pins.assert_called_once()

    def test_build_d_native_windows_reuses_pinned_prebuilt_without_wsl(self):
        mod = _load_build_d_native()
        prebuilt = self.work / "fake-prebuilt"
        (prebuilt / "bin").mkdir(parents=True)
        fake_pins: dict[str, str] = {}
        for name in mod.PRODUCT_NAMES:
            data = f"fake-{name}".encode("ascii")
            (prebuilt / name).write_bytes(data)
            fake_pins["d-native/" + name] = mod.sha(prebuilt / name)
        src_sha = "a" * 64
        fake_pins["d_native_source_sha256"] = src_sha
        (prebuilt / mod.BUILD_RECEIPT_NAME).write_text(
            json.dumps({
                "schema": 1,
                "wave": mod.DEFAULT_WAVE,
                "d_native_source_sha256": src_sha,
                "products": {n: fake_pins["d-native/" + n] for n in mod.PRODUCT_NAMES},
            }) + "\n",
            encoding="utf-8",
        )
        out_dir = self.work / "d-native-reused"
        orig_read_bytes = Path.read_bytes

        def fake_read_bytes(p: Path):
            if p.name == "binary-pins.json":
                return json.dumps(fake_pins).encode("utf-8")
            return orig_read_bytes(p)

        with (
            patch.object(mod, "os", _windows_build_env(
                DANPUNG_D_NATIVE_DIR=str(prebuilt), DANPUNG_CACHE=str(self.work / "cache"))),
            patch.object(mod, "check_sources"),
            patch.object(mod, "d_native_sources_clean", return_value=True),
            patch.object(mod, "d_native_source_digest", return_value=src_sha),
            patch.object(mod, "verify_static_products"),
            patch.object(Path, "read_bytes", fake_read_bytes),
            patch.object(mod, "reexec_in_wsl", side_effect=AssertionError("wsl.exe must not be invoked")),
            patch.object(mod.sys, "argv", ["build-d-native.py", "--verify", "--fast", "--output", str(out_dir)]),
        ):
            mod.main()
        sums = list(out_dir.glob("*/SHA256SUMS"))
        self.assertEqual(len(sums), 1)
        pub = sums[0].parent
        for name in mod.PRODUCT_NAMES:
            self.assertEqual(mod.sha(pub / name), fake_pins["d-native/" + name])
        receipt = json.loads((pub / mod.BUILD_RECEIPT_NAME).read_text(encoding="utf-8"))
        self.assertEqual(receipt["d_native_source_sha256"], src_sha)
        self.assertEqual(receipt["wave"], mod.DEFAULT_WAVE)

    def test_build_d_native_rejects_stale_prebuilt_when_committed_source_changed(self):
        """[P0] git status가 clean(커밋 완료)이더라도 D-native 소스 해시가 핀/영수증과 다르면 프리빌트를 버리고 다시 빌드한다."""
        mod = _load_build_d_native()
        prebuilt = self.work / "stale-prebuilt"
        (prebuilt / "bin").mkdir(parents=True)
        old_src = "1" * 64
        new_src = "2" * 64
        stale_pins: dict[str, str] = {"d_native_source_sha256": old_src}
        for name in mod.PRODUCT_NAMES:
            (prebuilt / name).write_bytes(f"stale-{name}".encode("ascii"))
            stale_pins["d-native/" + name] = mod.sha(prebuilt / name)
        (prebuilt / mod.BUILD_RECEIPT_NAME).write_text(
            json.dumps({"schema": 1, "wave": mod.DEFAULT_WAVE, "d_native_source_sha256": old_src}) + "\n",
            encoding="utf-8",
        )
        orig_read_bytes = Path.read_bytes

        # 1) pins has old source hash while current committed source tree has new_src -> MUST NOT be reused.
        for label, pins_payload in (
            ("mismatched-pin", stale_pins),
            ("missing-src-pin", {k: v for k, v in stale_pins.items() if k != "d_native_source_sha256"}),
            ("mismatched-receipt", {**stale_pins, "d_native_source_sha256": new_src}),
        ):
            with self.subTest(case=label):
                out_dir = self.work / f"out-{label}"

                def fake_read_bytes(p: Path, payload=pins_payload):
                    if p.name == "binary-pins.json":
                        return json.dumps(payload).encode("utf-8")
                    return orig_read_bytes(p)

                with (
                    patch.object(mod, "os", _windows_build_env(
                        DANPUNG_D_NATIVE_DIR=str(prebuilt), DANPUNG_CACHE=str(self.work / "cache"))),
                    patch.object(mod, "check_sources"),
                    patch.object(mod, "d_native_sources_clean", return_value=True),
                    patch.object(mod, "d_native_source_digest", return_value=new_src),
                    patch.object(mod, "verify_static_products"),
                    patch.object(Path, "read_bytes", fake_read_bytes),
                    patch.object(mod, "publish", side_effect=AssertionError("낡은 프리빌트를 재사용하면 안 된다")),
                    patch.object(mod, "windows_build") as rebuilt,
                    patch.object(mod, "reexec_in_wsl", side_effect=AssertionError("wsl.exe must not be invoked")),
                    patch.object(mod.sys, "argv", ["build-d-native.py", "--verify", "--fast", "--output", str(out_dir)]),
                ):
                    mod.main()
                    rebuilt.assert_called_once()
                    self.assertFalse(out_dir.exists())

    def test_d_native_pins_refuse_a_product_or_source_that_differs(self):
        """[P0] 다시 빌드해도 출고 검증에서는 제품과 소스 지문이 모두 핀과 같아야 한다."""
        mod = _load_build_d_native()
        pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
        with patch.object(mod, "sha", side_effect=lambda path: pins["d-native/" + path.relative_to(self.work).as_posix()]):
            mod.check_pins(self.work, pins["d_native_source_sha256"])
            with self.assertRaisesRegex(ValueError, "소스 지문"):
                mod.check_pins(self.work, "0" * 64)
        with patch.object(mod, "sha", return_value="0" * 64), self.assertRaisesRegex(ValueError, "배포 지문"):
            mod.check_pins(self.work, pins["d_native_source_sha256"])

    def test_report_pins_keeps_every_check_and_only_reports_the_differences(self):
        """새 지문을 만드는 빌드는 핀이 달라도 멈추지 않을 뿐이며 --fast처럼 검사를 빼지 않는다."""
        mod = _load_build_d_native()

        def fake_build(products, *_a, **_kw):
            (products / "bin").mkdir(parents=True)
            for name in mod.PRODUCT_NAMES:
                (products / name).write_bytes(b"changed")

        out_dir = self.work / "report"
        argv = ["build-d-native.py", "--verify", "--fixtures", str(self.work), "--output", str(out_dir)]
        with patch.object(mod, "os", _windows_build_env()), patch.object(mod, "try_windows_pinned_reuse", return_value=False), \
                patch.object(mod, "check_sources"), patch.object(mod, "d_native_source_digest", return_value="a" * 64), \
                patch.object(mod, "rust_tools", return_value=(None, None, None)), patch.object(mod, "program"), \
                patch.object(mod, "build_imports"), patch.object(mod, "build", side_effect=fake_build) as build, \
                patch.object(mod, "verify_static_products") as static, patch.object(sys, "stdout", io.StringIO()) as printed, \
                patch.object(sys, "stderr", io.StringIO()):
            with patch.object(sys, "argv", argv), self.assertRaisesRegex(ValueError, "배포 지문"):
                mod.main()
            self.assertFalse(out_dir.exists())
            with patch.object(sys, "argv", [*argv, "--report-pins"]):
                mod.main()
            for call in build.call_args_list:
                self.assertEqual({k: call.kwargs[k] for k in ("lint", "guest", "probe")}, dict(lint=True, guest=True, probe=True))
            self.assertTrue(all(call.kwargs == {"include_guest": True} for call in static.call_args_list))
            with patch.object(sys, "argv", [*argv, "--fast", "--report-pins"]), self.assertRaises(SystemExit) as refused:
                mod.main()
            self.assertEqual(refused.exception.code, 2)
        self.assertIn("배포 지문과 다름: " + ", ".join(mod.PRODUCT_NAMES), printed.getvalue())
        self.assertEqual(len(list(out_dir.glob("*/" + mod.BUILD_RECEIPT_NAME))), 1)
        given = SimpleNamespace(wsl_distro=None, wave="x", output=out_dir, verify=True, fast=False, report_pins=True)
        with patch.object(mod.subprocess, "call", return_value=0) as call, patch.object(mod, "to_wsl_path", str), \
                self.assertRaises(SystemExit):
            mod.reexec_in_wsl(given, None)
        self.assertIn("--report-pins", call.call_args.args[0])

    def test_repeat_assembly_reports_identical_only_after_comparing(self):
        dex = self.work / "app.dex"
        dex.write_bytes(b"first")
        for second, same in ((b"first", True), (b"other", False)):
            with self.subTest(second=second), patch.object(
                    dex_stages, "smali_a", side_effect=lambda _t, _d, out, _log, data=second: out.write_bytes(data)) as run:
                if same:
                    dex_stages._repeat_assembly(None, self.work, dex, self.work)
                else:
                    with self.assertRaisesRegex(RuntimeError, "non-deterministic"):
                        dex_stages._repeat_assembly(None, self.work, dex, self.work)
                run.assert_called_once()

    def test_package_stops_before_the_rules_when_a_committed_pin_differs(self):
        """규칙 팩과 커밋된 핀이 어긋나면 ARM 포터를 빌드하기 전에 --refresh-pins를 안내한다."""
        ids = {rebuild.PROFILE_ID: "porter-fp/porter-pins.json", package_usb.V040_ID: "neev040-port/porter-pins.json"}
        backend, fields = "b" * 64, ("stock_md5", "pkg_delta", "delta_sha256", "out_md5", "output_sha256")
        chain, root = self.work / "chain", self.work / "repo"
        rows = {row["key"]: {field: row[field] for field in fields}
                for row in package_usb.v040_profile()["patches"] if row["kind"] == "odex"}
        docs = {profile_id: json.loads((ROOT / "profiles" / profile_id / "porter-pins.json").read_bytes()) for profile_id in ids}

        subprocess.run(["git", "init", "-q", str(root)], check=True)

        def check(trial=True, committed=backend, profile_id=None, change=None, row=None):
            for key, name in ids.items():
                chain_common.write_json(root / "profiles" / key / "porter-pins.json", dict(docs[key], backend_sources_sha256=committed))
                chain_common.write_json(chain / name, {**docs[key], "backend_sources_sha256": backend,
                                                       **(change or {} if key == profile_id else {})})
            chain_common.write_json(chain / "neev040-port/fast-reference-rows.json", {**rows, **(row or {})})
            with patch.object(rebuild, "ROOT", root), patch("cp_history_check.backend_digest", return_value=backend):
                return rebuild.check_committed_pins(chain, trial=trial)

        self.assertEqual(check(), package_usb.v040_profile())
        self.assertEqual(check(trial=False), package_usb.v040_profile())
        check(committed="0" * 64)  # 시험본은 소스 지문만 다를 수 있다.
        refused = [dict(trial=False, committed="0" * 64)]
        for profile_id in ids:
            refused += [dict(profile_id=profile_id, change={name: "0" * 64}) for name in (
                "pack_sha256", "porter_sources_sha256", "backend_sources_sha256")]
        app, good = "Bluetooth", rows["Bluetooth"]
        refused += [dict(row={app: {**good, field: "0"}}) for field in fields]
        for options in refused:
            with self.subTest(options), self.assertRaisesRegex(RuntimeError, "--refresh-pins"):
                check(**options)
        for field in fields:
            with self.subTest(missing=field), self.assertRaises(KeyError):
                check(row={app: {name: value for name, value in good.items() if name != field}})

    def test_windows_native_package_is_only_a_candidate(self):
        """Windows에서는 Native 설치 이름이 생기지 않고, QEMU 대조는 Linux 재조립에만 남는다."""
        native = dict(mode="native", porter_dir=self.work, v040_porter_dir=self.work, native_release_dir=self.work)
        profile = package_usb.REFERENCE
        for platform, static in (("win32", True), ("linux", False)):
            with self.subTest(platform=platform), patch.object(
                    package_usb, "sys", SimpleNamespace(**{**vars(sys), "platform": platform})), \
                    patch.object(package_usb, "check_stock"), \
                    patch.object(package_usb, "checked_rows", side_effect=InterruptedError) as rows:
                with self.assertRaises(InterruptedError):
                    package_usb.build(profile, self.work, verification_only=True, **native)
                self.assertIs(rows.call_args.kwargs["allow_static_native_verify"], static)
        name = f"Danpung_{fmt.VERSION}_Native_Install.zip"
        with patch.object(package_usb, "sys", SimpleNamespace(**{**vars(sys), "platform": "win32"})):
            for key in ("native_release_dir", "native_test_dir"):
                with self.subTest(key=key), self.assertRaisesRegex(ValueError, "qualify.py"):
                    package_usb.build(profile, self.work, mode="native", porter_dir=self.work,
                                      v040_porter_dir=self.work, **{key: self.work})
            argv = ["package_usb.py", "--mode", "native", "--native-release-dir", str(self.work), "--output", str(self.work / "usb")]
            with patch.object(package_usb, "build", return_value={name: b"zip"}):
                with patch.object(sys, "argv", argv), patch.object(sys, "stderr", io.StringIO()), self.assertRaises(SystemExit):
                    package_usb.main()
                self.assertFalse((self.work / "usb").exists())
                with patch.object(sys, "argv", [*argv, "--verification-only"]):
                    package_usb.main()
        self.assertEqual({p.name for p in (self.work / "usb").iterdir()},
                         {name.replace("_Install", "_Verification"), "SHA256SUMS"})

    def test_pinned_rust_replaces_the_environment_but_keeps_the_build_settings(self):
        keep = {"JAVA_HOME": "jdk", "ANDROID_HOME": "sdk", "DANPUNG_PRIVATE": "vault", "DANPUNG_NATIVE_PLANS": "plans",
                "DANPUNG_NO_WSL": "1", "SYSTEMROOT": "windows", "TEMP": "temp", "GIT_CONFIG_VALUE_0": ""}
        tools = SimpleNamespace(cache=self.work / "cache")
        rust = SimpleNamespace(rustc=self.work / "pinned/rustc")
        with patch.dict(os.environ, {**keep, "PATH": "other", "RUSTFLAGS": "x", "RUSTUP_TOOLCHAIN": "nightly"}, clear=True), \
                patch.object(fetch_tools, "verify_rust", return_value=rust) as verify, \
                patch.object(rust_toolchain, "require_inputs") as inputs:
            # On Windows putenv(key, "") deletes an inherited empty value
            # from the OS environment even though os.environ still lists it.
            with patch.object(os, "putenv", wraps=os.putenv) as put, patch.object(os, "unsetenv", wraps=os.unsetenv) as drop:
                rebuild.use_pinned_rust(tools, {"neev": self.work})
            self.assertNotIn("GIT_CONFIG_VALUE_0", [os.fsdecode(call.args[0]) for call in put.call_args_list + drop.call_args_list])
            inputs.assert_called_once_with(tools, {"neev": self.work})
            verify.assert_called_once_with(tools.cache / "rust-1.98.1")
            self.assertEqual(dict(os.environ), {**keep, "DANPUNG_CACHE": str(tools.cache), "RUSTC": str(rust.rustc),
                                                "PATH": os.pathsep.join((str(rust.rustc.parent), "other"))})
            # 일부 단계만 실행할 때는 입력 전체를 요구하지 않고, 고정 Rust가 없으면 환경을 그대로 둔다.
            before = dict(os.environ)
            verify.side_effect = FileNotFoundError
            rebuild.use_pinned_rust(tools, None)
            self.assertEqual(dict(os.environ), before)
            with self.assertRaises(FileNotFoundError):
                rebuild.use_pinned_rust(tools, {})
            self.assertEqual(inputs.call_count, 2)

    def test_sources_outside_the_porter_crate_keep_their_linux_names(self):
        """변환기는 다른 폴더의 소스도 #[path]로 읽는다. 빠뜨리면 그 파일에 패닉이 생긴 버전을 Windows에서 빌드하지 못한다."""
        crate = rebuild.native_dex.MANIFEST.parent
        names = ["src/../../../d-native/crates/d-common/src/firmware.rs", "src/../../../d-native/crates/d-common/src/hash.rs",
                 "src/../../rust/src/odex.rs"]
        self.assertEqual([p.as_posix() for p in rust_cross.outside_sources(crate)], names)
        with patch.object(rust_cross, "os", SimpleNamespace(name="nt", environ=os.environ)):
            flags = rust_cross.path_flags(crate, ())
        for name in (*names, "src/main.rs"):
            self.assertIn(f"--remap-path-prefix={Path(name)}={name}", flags)
        with patch.object(rust_cross, "os", SimpleNamespace(name="posix", environ=os.environ)):
            self.assertEqual(rust_cross.path_flags(crate, ()), [])

    def test_v040_ports_follow_the_given_cache(self):
        import port_neev040_apps as pna

        argv = ["port_neev040_apps.py", "--stock039", "a", "--stock040", "b", "--java", "java", "--smali-cp", "cp",
                "--cache", str(self.work / "cache"), "--out", str(self.work / "apps")]
        with patch.object(sys, "argv", argv), patch.object(pna, "verify_inputs"), \
                patch.object(pna.chain_common, "ensure_case_sensitive_dir"), \
                patch.object(pna, "compile_neev040_classes", return_value=self.work / "classes"), \
                patch.object(pna.subprocess, "Popen", side_effect=InterruptedError) as session, \
                patch.dict(os.environ), self.assertRaises(InterruptedError):
            os.environ.pop("PORTER_CACHE", None)
            pna.main()
        self.assertEqual(Path(session.call_args.kwargs["env"]["PORTER_CACHE"]), (self.work / "cache/porter-names").resolve())
        driver = (ROOT / "tools/build_neev040.py").read_text(encoding="utf-8")
        self.assertEqual(driver.count('"--cache", tools.cache'), driver.count('script("port_neev040_'))

    def test_cp_history_strict_all_engines_fails_closed_immediately_on_windows_no_wsl(self):
        """[P1] 순수 Windows(DANPUNG_NO_WSL=1) --strict-all-engines 호출 시 1초 이내 rc=1 Fail-Closed."""
        import time
        import cp_history_check

        t0 = time.monotonic()
        with (
            patch.object(cp_history_check.sys, "platform", "win32"),
            patch.object(os, "environ", dict(os.environ, DANPUNG_NO_WSL="1")),
        ):
            rc = cp_history_check.main([
                "--strict-all-engines",
                "--ledger", str(self.work / "ledger.md"),
                "--archive", str(self.work / "cand.zip"),
            ])
            self.assertEqual(rc, 1)
            with self.assertRaisesRegex(ValueError, r"DANPUNG_NO_WSL=1|Linux"):
                cp_history_check.run(strict=True)
        self.assertLess(time.monotonic() - t0, 1.0)

    def test_smali_worker_closes_all_pipes_on_crash_and_times_out_on_hang(self):
        """[P2] SmaliTool 데몬 비정상 종료 시 3개 파이프 무조건 닫기 + readline 무한 대기 타임아웃 방지."""
        import time

        orig_popen = subprocess.Popen

        def spawn_py(code: str):
            def _fake_popen(*_a, **kw):
                return orig_popen([sys.executable, "-c", code], **kw)
            return _fake_popen

        # 1) 비정상 종료(크래시): stderr 출력 후 즉시 종료 -> call() 실패 + stdin/stdout/stderr 모두 closed.
        crash_code = "import sys; sys.stdin.readline(); sys.stderr.write('boom\\n'); sys.stderr.flush(); sys.exit(2)"
        with patch.object(chain_common.subprocess, "Popen", side_effect=spawn_py(crash_code)):
            w = chain_common._SmaliWorker("java", "cp", timeout=5.0)
        with self.assertRaisesRegex(RuntimeError, r"exited unexpectedly|boom"):
            w.call("dis", "in.dex", "out")
        self.assertFalse(w.alive)
        self.assertTrue(w.proc.stdin.closed)
        self.assertTrue(w.proc.stdout.closed)
        self.assertTrue(w.proc.stderr.closed)
        w.close()  # 멱등 호출 확인

        # 2) 무한 대기(행): stdout에 아무것도 안 씀 -> timeout 내 강제 종료 + 3개 파이프 closed.
        hang_code = "import sys, time; sys.stdin.readline(); time.sleep(30)"
        with patch.object(chain_common.subprocess, "Popen", side_effect=spawn_py(hang_code)):
            w2 = chain_common._SmaliWorker("java", "cp", timeout=0.3)
        t0 = time.monotonic()
        with self.assertRaisesRegex(RuntimeError, r"timed out"):
            w2.call("asm", "in", "out.dex")
        self.assertLess(time.monotonic() - t0, 3.0)
        self.assertFalse(w2.alive)
        self.assertTrue(w2.proc.stdin.closed)
        self.assertTrue(w2.proc.stdout.closed)
        self.assertTrue(w2.proc.stderr.closed)

    def test_port_neev040_apps_verify_inputs_uses_check_v040_inputs(self):
        """[P2] port_neev040_apps.verify_inputs가 build_neev040.py와 동일한 check_v040_inputs를 호출한다."""
        import port_neev040_apps as pna

        with self.assertRaisesRegex(ValueError, r"미등록 V040 프로필"):
            pna.verify_inputs(self.work / "s39", self.work / "s40", "hyundai/unknown/kor/261103")

        # 유효한 프로필이라도 V040 입력 파일이 누락되면 check_v040_inputs 경로에서 거부된다.
        empty039 = self.work / "empty39"
        empty040 = self.work / "empty40"
        empty039.mkdir()
        empty040.mkdir()
        with self.assertRaises((FileNotFoundError, ValueError)):
            pna.verify_inputs(empty039, empty040, "hyundai/neev/kor/261103")

    def test_smali_output_requires_real_case_separation(self):
        # fsutil can report success even though a redirected output path
        # still aliases case variants. Never let such a tree reach smali.
        target = self.work / "case-probe"
        target.mkdir()
        with patch.object(chain_common, "os", _windows_build_env()), \
             patch.object(chain_common, "_keeps_case_variants", side_effect=[False, False]) as probe, \
             patch.object(chain_common.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "ok", "")):
            with self.assertRaisesRegex(RuntimeError, "A.smali"):
                chain_common.ensure_case_sensitive_dir(target)
            self.assertEqual(probe.call_count, 2)
        with patch.object(chain_common, "os", _windows_build_env()), \
             patch.object(chain_common, "_keeps_case_variants", return_value=True), \
             patch.object(chain_common.subprocess, "run") as change_flag:
            self.assertEqual(chain_common.ensure_case_sensitive_dir(target), target)
            change_flag.assert_not_called()
        self.assertFalse(any(target.iterdir()))

    @unittest.skipUnless(os.name == "nt", "Windows-only SmaliTool case-collision & daemon test")
    def test_smali_tool_posix_order_case_collision_and_daemon_determinism(self):
        tools = chain_common.ToolEnv(chain_common.default_cache_dir())
        if not tools.use_smali_daemon():
            self.skipTest("Windows JDK 17 / smali_cp 캐시 없음")
        try:
            smali_dir = self.work / "case-smali"
            chain_common.ensure_case_sensitive_dir(smali_dir)
            pkg = smali_dir / "p"
            pkg.mkdir()
            (pkg / "A.smali").write_text(
                ".class public Lp/A;\n.super Ljava/lang/Object;\n"
                ".method public static v()I\n    .registers 1\n    const/4 v0, 0x1\n    return v0\n.end method\n",
                encoding="utf-8", newline="\n",
            )
            (pkg / "a.smali").write_text(
                ".class public Lp/a;\n.super Ljava/lang/Object;\n"
                ".method public static v()I\n    .registers 1\n    const/4 v0, 0x2\n    return v0\n.end method\n",
                encoding="utf-8", newline="\n",
            )
            dex1 = self.work / "out1.dex"
            dex2 = self.work / "out2.dex"
            chain_common.smali_a(tools, smali_dir, dex1, self.work / "a1.log")
            chain_common.smali_a(tools, smali_dir, dex2, self.work / "a2.log")
            raw1, raw2 = dex1.read_bytes(), dex2.read_bytes()
            self.assertEqual(raw1, raw2)
            classes = chain_common.dex_classes(raw1)
            self.assertEqual(classes, {"Lp/A;", "Lp/a;"})
            # Round-trip disassemble via warm daemon preserves both case-colliding classes
            dis_dir = self.work / "dis"
            chain_common.baksmali_d(tools, dex1, dis_dir, self.work / "d.log")
            self.assertEqual(set(chain_common.smali_tree_hashes(dis_dir)), {"p/A.smali", "p/a.smali"})
            dex3 = self.work / "out3.dex"
            chain_common.smali_a(tools, dis_dir, dex3, self.work / "a3.log")
            self.assertEqual(dex3.read_bytes(), raw1)
        finally:
            tools.close()

    def test_p1_4_receipt_missing_and_stale_d_native_dir_fail_closed(self):
        """[P1-4] _receipt_matches()는 영수증 부재 시 False, verify_d_native_dir/package_usb/rebuild는 구버전(r5)을 거부한다."""
        mod = _load_build_d_native()
        stale_dir = self.work / "r5-d-native"
        (stale_dir / "bin").mkdir(parents=True)
        stale_pins: dict[str, str] = {"d_native_source_sha256": "1" * 64}
        products: dict[str, str] = {}
        for name in mod.PRODUCT_NAMES:
            (stale_dir / name).write_bytes(f"r5-{name}".encode("ascii"))
            h = mod.sha(stale_dir / name)
            stale_pins["d-native/" + name] = h
            products[name] = h

        # 1) build-receipt.json absent -> _receipt_matches MUST return False (never True!)
        self.assertFalse(mod._receipt_matches(stale_dir, expected_source_sha256="2" * 64, expected_wave=mod.DEFAULT_WAVE))
        self.assertFalse(mod._receipt_matches(stale_dir))

        # 2) Missing receipt + stale pins source hash -> verify_d_native_dir / package_usb / rebuild MUST fail closed
        current_src = mod.d_native_source_digest(ROOT)
        with self.assertRaises(ValueError):
            mod.verify_d_native_dir(stale_dir, pins=stale_pins, repo=ROOT)
        with self.assertRaises(ValueError):
            package_usb.d_native_runtime(stale_dir, fmt.ACTIVE_D_LIBS, stale_pins)
        with patch.object(rebuild, "read_json", return_value=stale_pins):
            with self.assertRaises(RuntimeError):
                rebuild.d_native_elfs(stale_dir)
        # audit_binaries MUST also reject stale d_native_source_sha256 in pins when staging DCore
        with self.assertRaisesRegex(ValueError, "d_native_source_sha256"):
            package_usb.audit_binaries({"bin/DCore": (stale_dir / "bin/DCore").read_bytes()}, stale_pins)

        # 3) Stale r5 wave receipt MUST be rejected even if source hash matches
        (stale_dir / mod.BUILD_RECEIPT_NAME).write_text(
            json.dumps({
                "schema": 1, "wave": "097r5",
                "d_native_source_sha256": current_src, "products": products,
            }) + "\n",
            encoding="utf-8",
        )
        self.assertFalse(mod._receipt_matches(stale_dir, expected_source_sha256=current_src, expected_wave=mod.DEFAULT_WAVE))
        with self.assertRaises(ValueError):
            mod.verify_d_native_dir(
                stale_dir, pins={**stale_pins, "d_native_source_sha256": current_src}, repo=ROOT,
            )

        # 4) Matching current wave + current source hash + matching products + pins -> ACCEPTED
        (stale_dir / mod.BUILD_RECEIPT_NAME).write_text(
            json.dumps({
                "schema": 1, "wave": mod.DEFAULT_WAVE,
                "d_native_source_sha256": current_src, "products": products,
            }) + "\n",
            encoding="utf-8",
        )
        self.assertTrue(mod._receipt_matches(stale_dir, expected_source_sha256=current_src, expected_wave=mod.DEFAULT_WAVE))
        ok_pins = {**stale_pins, "d_native_source_sha256": current_src}
        self.assertEqual(mod.verify_d_native_dir(stale_dir, pins=ok_pins, repo=ROOT), stale_dir.resolve())

    def test_p1_5_porter_sources_sha256_includes_neev040_apps(self):
        """[P1-5] porter_sources_sha256()가 toolchain/managed/Neev040Apps.java 변경을 감지한다."""
        import porter_stage as ps

        self.assertIn(ROOT / "toolchain/managed/Neev040Apps.java", ps.PORTER_EXTRA_SOURCES)
        src_dir = self.work / "porter-src"
        src_dir.mkdir()
        (src_dir / "Learn.java").write_text("class Learn {}\n", encoding="utf-8")
        extra_a = self.work / "Neev040Apps.java"
        extra_a.write_text("class Neev040Apps { int v = 1; }\n", encoding="utf-8")
        h1 = ps.porter_sources_sha256(src_root=src_dir, extra_files=[extra_a])
        extra_a.write_text("class Neev040Apps { int v = 2; }\n", encoding="utf-8")
        h2 = ps.porter_sources_sha256(src_root=src_dir, extra_files=[extra_a])
        self.assertNotEqual(h1, h2)

    def test_p1_6_cp_history_replay_events_mutually_exclusive_with_strict(self):
        """[P1-6] --strict-all-engines와 --replay-events 동시 지정 시 0건 성공 우회 없이 즉시 오류(rc=2)로 차단한다."""
        import cp_history_check

        ev = self.work / "events.json"
        ev.write_text("[]\n", encoding="utf-8")
        with self.assertRaises(SystemExit) as ctx:
            cp_history_check.main(["--strict-all-engines", "--replay-events", str(ev)])
        self.assertEqual(ctx.exception.code, 2)
        with self.assertRaises(SystemExit) as ctx2:
            cp_history_check.main(["--verify-receipt", str(ev), "--replay-events", str(ev)])
        self.assertEqual(ctx2.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
