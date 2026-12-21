"""순수 Windows 네이티브 빌드(fast-test)·SmaliTool 결정론·Tier 3 Fail-Closed·D-native 프리빌트 재사용 회귀."""
from __future__ import annotations

import importlib.util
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
import package_format as fmt  # noqa: E402
import package_usb  # noqa: E402
import rebuild  # noqa: E402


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

    def test_tier3_official_release_fails_closed_on_windows_rebuild(self):
        fake_priv = self.work / "priv"
        (fake_priv / "stock/hyundai/neev/kor/260902/system").mkdir(parents=True)
        out_dir = self.work / "out"
        with patch.object(rebuild.sys, "platform", "win32"):
            for argv in (
                ["--private-dir", str(fake_priv), "--out", str(out_dir)],
                ["--official-fast-only", "--private-dir", str(fake_priv), "--out", str(out_dir)],
                ["--neev040-fast-test", "--linux-verify", "--private-dir", str(fake_priv), "--out", str(out_dir)],
            ):
                with patch.object(rebuild.sys, "argv", ["rebuild.py", *argv]):
                    with self.assertRaisesRegex(RuntimeError, r"Linux/WSL|official-release|--linux-verify"):
                        rebuild.main()

    def test_tier3_official_release_and_linux_verify_fail_closed_on_windows_package_usb(self):
        fake_ledger = self.work / "ledger.json"
        fake_ledger.write_text("{}\n", encoding="utf-8")
        fake_deltas = self.work / "deltas"
        fake_deltas.mkdir()
        out_dir = self.work / "usb-out"
        with patch.object(package_usb.sys, "platform", "win32"):
            # Official release (no fast-test flag) MUST fail closed even with a ledger present.
            with (
                patch.object(package_usb, "build", return_value={f"Danpung_{fmt.VERSION}_Fast_Install.zip": b"fixture"}),
                patch.object(package_usb.sys, "argv", [
                    "package_usb.py", "--mode", "fast", "--fast-deltas-dir", str(fake_deltas),
                    "--cp-history-ledger", str(fake_ledger), "--output", str(out_dir),
                ]),
            ):
                with self.assertRaisesRegex(ValueError, r"정식 출고 빌드|Linux/WSL"):
                    package_usb.main()
            # --linux-verify on Windows MUST fail closed inside package_usb.build() even for fast-test.
            with patch.object(package_usb.sys, "argv", [
                "package_usb.py", "--neev040-fast-test", "--linux-verify", "--mode", "fast",
                "--fast-deltas-dir", str(fake_deltas), "--output", str(out_dir),
            ]):
                with self.assertRaisesRegex(ValueError, r"--linux-verify|Linux/WSL"):
                    package_usb.main()

    def test_build_d_native_windows_fail_closed_when_no_wsl_and_sources_dirty(self):
        mod = _load_build_d_native()
        out_dir = self.work / "d-native-out"
        with (
            patch.object(mod, "os", _windows_build_env()),
            patch.object(mod, "d_native_sources_clean", return_value=False),
            patch.object(mod, "reexec_in_wsl", side_effect=AssertionError("wsl.exe must not be invoked")),
            patch.object(mod.sys, "argv", ["build-d-native.py", "--verify", "--fast", "--output", str(out_dir)]),
        ):
            with self.assertRaises(SystemExit) as ctx:
                mod.main()
            self.assertNotEqual(ctx.exception.code, 0)
            self.assertIn("DANPUNG_NO_WSL=1", str(ctx.exception.code))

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
        """[P0] git status가 clean(커밋 완료)이더라도 D-native 소스 해시가 핀/영수증과 다르면 Fail-Closed rc=1."""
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

        # 1) pins has old source hash while current committed source tree has new_src -> MUST fail closed.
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
                    patch.object(mod, "reexec_in_wsl", side_effect=AssertionError("wsl.exe must not be invoked")),
                    patch.object(mod.sys, "argv", ["build-d-native.py", "--verify", "--fast", "--output", str(out_dir)]),
                ):
                    with self.assertRaises(SystemExit) as ctx:
                        mod.main()
                    self.assertNotEqual(ctx.exception.code, 0)
                    self.assertIn("DANPUNG_NO_WSL=1", str(ctx.exception.code))

    def test_porter_stage_invalidates_committed_pack_when_porter_sources_change(self):
        """[P1] toolchain/chain/porter/src/** 해시 불일치·누락 시 커밋된 지문 팩 재사용을 거부한다."""
        import porter_stage as ps

        app = "Bluetooth"
        stock = self.work / "Bluetooth.odex"
        patched = self.work / "Bluetooth.dex"
        stock.write_bytes(b"stock-odex-bytes")
        patched.write_bytes(b"patched-dex-bytes")
        pack = self.work / "pack"
        files_pins: dict[str, dict] = {}
        for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"):
            dst = pack / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            data = f"pack-{rel}".encode("ascii")
            dst.write_bytes(data)
            files_pins[rel] = {"size": len(data), "sha256": chain_common.sha256_bytes(data)}

        cur_porter_sha = ps.porter_sources_sha256()
        self.assertEqual(len(cur_porter_sha), 64)
        pins = {
            "porter_sources_sha256": cur_porter_sha,
            "reference_dex": {
                app: {
                    "stock_sha256": chain_common.sha256_file(stock),
                    "output_sha256": chain_common.sha256_file(patched),
                }
            },
            "files": files_pins,
        }
        self.assertTrue(ps._can_reuse_committed_app(app, stock, patched, pack, pins, current_porter_sha=cur_porter_sha))
        # Fp.java 등 포터 생성기 소스가 바뀌면 재사용 False.
        self.assertFalse(ps._can_reuse_committed_app(app, stock, patched, pack, pins, current_porter_sha="f" * 64))
        # 구형 porter-pins.json(porter_sources_sha256 누락)도 Fail-Closed False.
        legacy_pins = {k: v for k, v in pins.items() if k != "porter_sources_sha256"}
        self.assertFalse(ps._can_reuse_committed_app(app, stock, patched, pack, legacy_pins, current_porter_sha=cur_porter_sha))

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

    def test_windows_native_host_receipt_metadata_in_fast_test_package(self):
        # Verify BUILD_RECEIPT.json records host_os and qemu_arm_verified transparently.
        from tests.porting.test_neev_fast_test import _make_synthetic_deltas, _stage_d_native_if_missing

        profile040 = package_usb.v040_profile()
        stock040 = self.work / "261103/system"
        deltas = _make_synthetic_deltas(self.work, [(profile040, stock040, "neev040")], ["neev040"])
        profile_path = self.work / "profile040.json"
        profile_path.write_bytes(json.dumps(profile040, indent=2).encode("utf-8"))
        d_native_dir, patched_read_json = _stage_d_native_if_missing(self.work)
        fingerprints = {
            f"files/native-porter/{feature}/fragment.fp": b"synthetic\n"
            for _, feature in fmt.NATIVE_TARGETS.values()
        }
        frag_rows = "".join(
            f"asmfrag|{name}|{feature}|{fmt.sha256(b'synthetic' + bytes([10]))}\n"
            for name, feature in fmt.NATIVE_TARGETS.values()
        ).encode("ascii")
        base_read_json = patched_read_json or package_usb.read_json
        with (
            patch.object(package_usb, "v040_profile", return_value=profile040),
            patch.object(package_usb, "check_stock"),
            patch.object(package_usb, "check_v040_inputs"),
            patch.object(package_usb, "checked_rows", side_effect=lambda *a, **kw: ({}, None)),
            patch.object(package_usb.asm_package_rows, "portable_bundle", return_value=(fingerprints, frag_rows, {})),
            patch.object(package_usb, "read_json", side_effect=base_read_json),
            # Only simulate the packager's platform. shutil.which still uses
            # the real host when verifying scripts with mksh on Linux.
            patch.object(package_usb, "sys", SimpleNamespace(**{**vars(sys), "platform": "win32"})),
        ):
            files = package_usb.build(
                profile_path, stock040, mode="fast", fast_deltas_dir=deltas,
                neev040_fast_test=True, d_native_dir=d_native_dir,
                linux_verify=False,
            )
        name = f"Danpung_{fmt.VERSION}_NEEV_V040_Fast_Install.zip"
        outer = fmt.read_zip(files[name])
        receipt = json.loads(outer["BUILD_RECEIPT.json"])
        self.assertEqual(receipt["build_tier"], "fast-test")
        self.assertEqual(receipt["host_os"], "windows-native")
        self.assertIs(receipt["qemu_arm_verified"], False)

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
