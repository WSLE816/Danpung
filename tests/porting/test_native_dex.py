# SPDX-License-Identifier: GPL-3.0-or-later
"""Portable Native DEX package contract checks. Private inputs are not required."""
from __future__ import annotations
import io
import fnmatch
import os
from pathlib import Path, PureWindowsPath
import subprocess
import sys
import tempfile
import tomllib
import unittest
import zipfile

from tools import package_format as fmt
from tools import cp_history_check as cp
from tools import test_kit
from toolchain.dex_porter import native_dex, patch_source as source

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]

import fetch_tools  # noqa: E402
import rust_cross  # noqa: E402


class NativePackageTest(unittest.TestCase):
    def test_independent_recipe_control_ignores_generation_and_rejects_faults(self):
        from subprocess import CompletedProcess
        dex = b"dex\n035\0fixture"
        valid = CompletedProcess([], 0, dex, b"")
        mismatch = CompletedProcess([], 1, b"", b"dex-porter: context changed\n")

        def verify(left, right):
            run = {"V039": left, "V040": right}
            return native_dex._verified_recipes(run.__getitem__, dex, "test")

        self.assertEqual(verify(valid, mismatch), (["V039"], dex))
        self.assertEqual(verify(mismatch, valid), (["V040"], dex))
        self.assertEqual(verify(valid, valid), (["V039", "V040"], dex))
        with self.assertRaises(ValueError):
            verify(mismatch, mismatch)
        for fault in (CompletedProcess([], 0, dex + b"changed", b""),
                      CompletedProcess([], 1, dex, mismatch.stderr),
                      CompletedProcess([], -9, b"", b""),
                      CompletedProcess([], 1, b"", b"qemu: not found")):
            with self.subTest(fault=fault), self.assertRaises(ValueError):
                verify(fault, valid)

    def test_every_arm_run_is_compared_for_all_profiles_and_apps(self):
        from subprocess import CompletedProcess
        from unittest.mock import patch
        dex = lambda key, app: b"dex\n035\0" + f"{key}/{app}".encode()
        names = [native_dex.TOOL, native_dex.INDEX, "files/lp/manifest-dex.txt",
                 *(f"files/dex-native/{gen}/{app}.dnp" for gen in ("V039", "V040") for app in native_dex.APPS)]
        members = {name: name.encode() for name in names}
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            profiles = []
            for key, profile in fmt.OFFICIAL_PROFILES.items():
                gen = "V040" if profile.endswith("/261103") else "V039"
                (root / key / "app").mkdir(parents=True)
                (root / ("verify-" + key)).mkdir()
                stock = {}
                for app in native_dex.APPS:
                    data = f"{key} {gen} {app}".encode()
                    (root / key / "app" / (app + ".odex")).write_bytes(data)
                    (root / ("verify-" + key) / (app + ".rebuilt.dex")).write_bytes(dex(key, app))
                    stock[f"app/{app}.odex"] = {"sha256": native_dex.sha(data)}
                profiles.append((key, root / key, {"stock_product": f"{key}.KOR.0000.{gen}.001.1", "stock": stock}))

            def arm(change, calls):
                def run(command, **_):
                    _, _, mode, app, label, src, _ = command
                    calls.append(tuple(map(str, command[2:])))
                    key, own, _ = src.read_bytes().decode().split()
                    if mode == "verify":
                        row = (0, dex(key, app), b"") if label == own else (1, b"", b"dex-porter: context changed\n")
                    else:
                        gen = label.split(".")[3]
                        row = 0, dex(key, app), f"dex-porter app={app} gen={gen} recipe={own}\n".encode()
                    return CompletedProcess(command, *change(mode, key, app, label, row))
                return run

            def compare(name, change):
                calls = []
                with patch.object(native_dex.subprocess, "run", arm(change, calls)):
                    return native_dex.compare(members, profiles, root, root / name, "qemu"), calls

            result, calls = compare("good", lambda mode, key, app, label, row: row)
            self.assertEqual(result["java_matches"], fmt.CHAIN_TESTS["dex_comparison"])
            self.assertEqual((len(calls), len(set(calls))), (63 * 5, 63 * 5))
            self.assertEqual(list(result["profiles"]), list(fmt.OFFICIAL_PROFILES))
            for key, rows in result["profiles"].items():
                self.assertEqual(tuple(rows), tuple(native_dex.APPS))
                for app, row in rows.items():
                    self.assertEqual(row["dex_sha256"], native_dex.sha(dex(key, app)))
                    self.assertEqual(len(row["product_probes"]), 3)
            key, app = list(fmt.OFFICIAL_PROFILES)[-1], native_dex.APPS[-1]
            for name, mode, position, value in (("dex", "verify", 1, b"dex\n035\0other"), ("probe", "verify-product", 1, b""),
                                                ("line", "verify-product", 2, b"dex-porter\n"), ("exit", "verify-product", 0, 1)):
                def change(found, k, a, label, row):
                    if (found, k, a) != (mode, key, app) or row[0]:
                        return row
                    return tuple(value if n == position else old for n, old in enumerate(row))
                with self.subTest(name), self.assertRaises(ValueError):
                    compare(name, change)

    def test_native_firmware_probe_is_separate_from_static_packages(self):
        def accepts(product, selectors):
            return any(fnmatch.fnmatchcase(product, item) for item in selectors)

        generations = fmt.V039_SELECTORS + ("*.KOR.*.V039.*", "*.KOR.*.V040.*")
        for entry in fmt.MULTI_VEHICLE_SELECTORS:
            self.assertTrue(accepts(entry, fmt.NATIVE_SELECTORS), entry)
        for gen in ("V036", "V038", "V041", "V100"):
            product = f"NEEV.KOR.0000.{gen}.001.261103"
            self.assertTrue(accepts(product, fmt.NATIVE_SELECTORS))
            self.assertFalse(accepts(product, generations))
            self.assertFalse(accepts(product, fmt.MULTI_VEHICLE_SELECTORS))
        for product in ("NEEV.EUR.0000.V041.001.261103", "NEEV.KOR.0000.V41.001.261103",
                        "NEEV.KOR.0000.V041.001", "NEEV.KOR.0000.V041.001.261103.1"):
            self.assertFalse(accepts(product, fmt.NATIVE_SELECTORS), product)
        self.assertLessEqual(len(",".join(fmt.NATIVE_SELECTORS).encode("ascii")), fmt.META_OS_MAX)

    def trial(self):
        return dict(package_variant="native", build_tier="fast-test", native_test=True,
                    test_build=True, dex_engine="exec", host_os="linux", qemu_arm_verified=True,
                    native_rule_count=14, fast_delta_count=0, profile=fmt.OFFICIAL_PROFILES["neev"])

    def test_release_requires_full_native_scope_and_no_trial_metadata(self):
        release = self.trial()
        del release["test_build"], release["native_test"]
        release["build_tier"] = "official-release"
        self.assertTrue(fmt.native_receipt(release))
        self.assertFalse(fmt.native_test_receipt(release))
        line = f"{fmt.LABEL} variant=native livepatch=1.17.4 tier=official-release".encode()
        fmt.validate_native_build(line, release["build_tier"])
        for field, value in (("native_test", False), ("test_build", False), ("native_release", True),
                             ("universal_test", True), ("vehicles", []), ("all_fast_test", False),
                             ("profile", "other"), ("host_os", "windows-native"), ("qemu_arm_verified", 1),
                             ("native_rule_count", 14.0), ("fast_delta_count", False), ("fast_delta_count", 41),
                             ("dex_engine", "dex"), ("package_variant", "universal"), ("build_tier", "fast-test")):
            with self.subTest(field=field), self.assertRaises(ValueError):
                fmt.native_receipt(dict(release, **{field: value}))
        for suffix in (b"native_test=0", b"native_release=1", b"tier=official-release", b"tier=fast-test",
                       b"test_build", b"universal_test=1", b"build_tier=official-release", b"variant=native"):
            for sep in (b" ", b"\n"):
                with self.subTest(suffix=suffix, sep=sep), self.assertRaises(ValueError):
                    fmt.validate_native_build(line + sep + suffix, release["build_tier"])

    def test_requires_explicit_marker_and_matching_receipt(self):
        good = self.trial()
        first = f"{fmt.LABEL} variant=native livepatch=1.17.4 tier=fast-test native_test=1".encode()
        self.assertTrue(fmt.native_test_receipt(good))
        cp.check_universal_build(good, first)
        for changes in ({"native_test": 1}, {"native_test": False}, {"universal_test": True},
                        {"test_build": False}, {"dex_engine": "dex"}, {"all_fast_test": True},
                        {"vehicles": ["neev"]}, {"fast_delta_count": 7}, {"fast_delta_count": False},
                        {"native_rule_count": 7}, {"package_variant": "fast"}, {"host_os": "windows-native"},
                        {"build_tier": "official-release"}, {"qemu_arm_verified": False}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                cp.check_universal_build({**good, **changes}, first)
        for build in (first.replace(b" native_test", b"\nnative_test"),
                      first + b"\nvariant=fast", first + b" universal_test=1", first + b" native_test=1"):
            with self.subTest(build=build), self.assertRaises(ValueError):
                cp.check_universal_build(good, build)
        with self.assertRaises(ValueError):
            cp.check_universal_build({"package_variant": "fast"}, first)

    def test_elf_and_every_rule_are_bound(self):
        tool = fmt.DEX_NATIVE_TOOL
        elf = b"\x7fELF\x01\x01" + bytes(10) + b"\x02\x00\x28\x00" + bytes(32)
        plan = b"DNP1\x01\x00\x00\x00" + bytes(33)
        rows = "".join(f"{fmt.sha256(plan)}  {n}\n" for n in sorted(fmt.DEX_NATIVE_RULES)).encode()
        elf += f"DANPUNG-DNP1|{fmt.sha256(rows)}".encode()
        members = {tool: elf, **{n: plan for n in fmt.DEX_NATIVE_RULES}}
        index = fmt.native_dex_index(members)
        self.assertEqual(len(index.splitlines()), 15)
        self.assertEqual(fmt.native_dex_index(dict(reversed(list(members.items())))), index)
        for name, content in members.items():
            with self.subTest(name=name):
                changed = members.copy()
                del changed[name]
                with self.assertRaises(SystemExit):
                    fmt.native_dex_index(changed)
                changed[name] = b"LPD1" + content
                with self.assertRaises(SystemExit):
                    fmt.native_dex_index(changed)
                changed[name] = content + b"x"
                if name == tool:
                    self.assertNotEqual(fmt.native_dex_index(changed), index)
                else:
                    with self.assertRaises(SystemExit):
                        fmt.native_dex_index(changed)
        # 다른 규칙으로 만든 실행 파일과 버전을 함께 적던 이전 표시는 거절한다.
        digest = fmt.sha256(rows)
        for stamp in ("DANPUNG-DNP1|" + fmt.sha256(b"other rules"), "DANPUNG-DNP1|1.0.3-r4|" + digest, ""):
            with self.subTest(stamp=stamp), self.assertRaisesRegex(SystemExit, "rule digest"):
                fmt.native_dex_index({**members, tool: elf.replace(b"DANPUNG-DNP1|" + digest.encode(), stamp.encode())})
        members[fmt.DEX_NATIVE_INDEX] = index
        with zipfile.ZipFile(io.BytesIO(fmt.make_zip(members))) as z:
            self.assertEqual((z.getinfo(tool).external_attr >> 16) & 0o777, 0o755)
            for name in fmt.DEX_NATIVE_RULES:
                self.assertEqual((z.getinfo(name).external_attr >> 16) & 0o777, 0o644)
        sections = {f"patch.{i}": {"tool": tool} for i in range(5, 12)}
        self.assertEqual(fmt.check_d_naming(members, sections), [{"member": tool, "exception": "E-4"}])
        del sections["patch.5"]
        with self.assertRaises(SystemExit):
            fmt.check_d_naming(members, sections)

    def test_two_source_sets_and_no_fast_input(self):
        root = Path(__file__).resolve().parents[2]
        self.assertEqual(source.APPS, tuple(fmt.PORTER_APPS))
        for key in ("neev", "neev040"):
            directory = root / "profiles" / fmt.OFFICIAL_PROFILES[key] / "porter" / "delta"
            apps = {app: source.edits(directory / (app + ".delta")) for app in source.APPS}
            # Match the two OEM split-screen anchors independently of the total edit count.
            methods = {name: {(cls, method) for cls, row in classes.items() for method in row.get("K", ())}
                       for name, classes in apps.items()}
            anchors = {("Lcom/daudio/app/dipo/e/b;", "l()Z"), ("Lcom/daudio/app/dipo/e/a/i;", "mU()I")}
            self.assertEqual(methods["HKMC_DiPO"] & anchors, anchors)
            # The junction label is read through this synthetic getter on both generations.
            turn = "Lcom/daudio/app/dipo/e/v;"
            self.assertIn((turn, f"e({turn})Ljava/lang/String;"), methods["HKMC_DiPO"], key)
            # The shared Wi-Fi entry point remains edited. The two private
            # readers and the Bluetooth retention override now stay stock.
            self.assertIn(("Lcom/google/android/projection/protocol/WirelessExplorer;", "getWiFiInfo()V"),
                          methods["HKMC_GPM"])
            for name in ("updateTPCrossroadName", "updateTPFlexibleDestinationName"):
                self.assertIn(("Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;",
                               name + "(Ljava/lang/String;)V"), methods["HKMC_GPM"])
            for reader in ("dQ", "dR"):
                entry = ("Lcom/google/android/projection/sink/wireless/a;", reader + "()Ljava/lang/String;")
                self.assertNotIn(entry, methods["HKMC_GPM"])
            keep_bt = ("Lcom/daudio/app/dipo/f/c;", "g(Z)Z")
            self.assertNotIn(keep_bt, methods["HKMC_DiPO"])
            # The immediate pause hook stays. Resume, vehicle mode and VUI use
            # shared event paths.
            resume = ("Lcom/daudio/app/dipo/ui/DipoActivity;", "onResume()V")
            listener = "bc" if key == "neev040" else "bb"
            mode = ("Lcom/daudio/app/dipo/service/" + listener + ";", "onModeChanged(I)V")
            self.assertNotIn(resume, methods["HKMC_DiPO"])
            self.assertNotIn(mode, methods["HKMC_DiPO"])
            self.assertIn(("Lcom/daudio/app/dipo/i/e;", "am(Z)V"), methods["HKMC_DiPO"])
            self.assertIn((resume[0], "onPause()V"), methods["HKMC_DiPO"])
            voice = "ak" if key == "neev040" else "aj"
            for name in ("onVuiStart()V", "onVuiEnd()V"):
                self.assertNotIn(("Lcom/daudio/app/dipo/service/" + voice + ";", name), methods["HKMC_DiPO"])
            aa_input = "Lcom/google/android/projection/protocol/InputSource;"
            for name in ("registerKeyCodes([I)V", "shutdown()V"):
                self.assertIn((aa_input, name), methods["HKMC_GPM"], key)
            cp = "Lcom/daudio/app/dipo/telechips/CarPlay"
            create = ("createCarPlay(" + "Ljava/lang/String;" * 10 + "ZLjava/lang/String;ZZZZZZ"
                      + cp + "TouchFidelity;Z" + cp + "PhoneConfig;ZZZ" + cp + "PlaybackConfig;ZZZZZZ"
                      + cp + "PrimaryDevice;" + cp + "Screen;IIIIIIIIIIIZ" + cp + "Screen;IIIZZDJZIZI)"
                      + cp + "Return;")
            self.assertIn((cp + "Service;", create), methods["HKMC_DiPO"], key)
            # This synthetic accessor and the direct call must observe the same
            # registration when the queued connection timeout is cancelled.
            pp = "Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;"
            self.assertIn((pp, f"a({pp}Ljava/lang/String;IIZI)V"), methods["PhoneProjection"], key)
            self.assertEqual({name: len(rows) for name, rows in methods.items()}, {
                "Bluetooth": 7, "HKMC_BtSettings": 2,
                "HKMC_DiPO": 90,
                "HKMC_GPM": 85,  # 분할 화면 배치 aF()V, aG()V와 이름 함수 둘 포함
                "HKMC_Navi_ExSL": 11, "Iap2ServerApp": 11, "PhoneProjection": 25,
            })
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "example.delta"
            for blob in (b"LPD1\n", b"dey\n036\0", b"N Lfoo; 2\n", b"C Lfoo;\nK no()V\nE\n"):
                file.write_bytes(blob)
                with self.assertRaises((ValueError, StopIteration)):
                    source.edits(file)
        with self.assertRaises(ValueError):
            source.compile_rules(None, {"V040": None}, {"V040": None}, None, "", "")

    def test_crate_labels_are_fixed_and_cover_the_lock_file(self):
        rows = tomllib.loads((native_dex.MANIFEST.parent / "Cargo.lock").read_text(encoding="utf-8"))["package"]
        tests_only = tomllib.loads(native_dex.MANIFEST.read_text(encoding="utf-8")).get("dev-dependencies", {})
        self.assertEqual(set(native_dex.METADATA), {row["name"].replace("-", "_") for row in rows if row["name"] not in tests_only})
        for label in native_dex.METADATA.values():
            # 버전이나 웨이브가 들어가면 버전만 올려도 순정 변환기의 바이트가 모두 바뀐다.
            self.assertRegex(label, "^[0-9a-f]{16}$")

    def test_host_paths_in_the_porter_are_refused(self):
        rust_cross.check_paths(b"/danpung/src/main.rs\0/home/build/.cargo/registry/src/x/a.rs", Path("C:/Users/me"))
        for left in (b"src\\main.rs", b"C:\\Users\\me\\x", b"C:/Users/me/x"):
            with self.subTest(left=left), self.assertRaises(ValueError):
                rust_cross.check_paths(b"\0" + left + b"\0", PureWindowsPath("C:/Users/me"))

    def test_wrapper_fixes_only_the_device_metadata(self):
        with tempfile.TemporaryDirectory() as folder:
            if test_kit.using():
                env = dict(os.environ, RUSTC_WRAPPER=str(test_kit.program("bin/rustc_metadata")),
                           DANPUNG_CRATE_METADATA="known=aa;other=bb")
            else:
                try:
                    rust = fetch_tools.verify_rust()
                except (OSError, ValueError) as error:
                    self.skipTest(f"고정 Rust 미설치: {error}")
                env = fetch_tools.rust_environment(rust, temp=folder)
                rust_cross.use_wrapper(rust.rustc, Path(folder), env, {"known": "aa", "other": "bb"})

            def run(*args):
                return subprocess.run([env["RUSTC_WRAPPER"], sys.executable, "-c", "import sys; print(*sys.argv[1:])", *args],
                                      env=env, capture_output=True, text=True, timeout=60)

            crate = ("--crate-name", "known", "-C", "metadata=host")
            self.assertEqual(run(*crate, "--target", "arm").stdout.split(), ["--crate-name", "known", "-C", "metadata=aa", "--target", "arm"])
            for untouched in (crate, (*crate, "--target", "arm", "--test")):
                self.assertEqual(run(*untouched).stdout.split(), list(untouched))
            for refused in (("--crate-name", "unknown", "-C", "metadata=host", "--target", "arm"), ("@args",),
                            ("-Cmetadata=host",)):
                with self.subTest(refused=refused):
                    self.assertNotEqual(run(*refused).returncode, 0)

    def test_edit_context_rejects_a_changed_constant(self):
        lines = [".method public example()V", ".registers 1", "#@0", "const/4 v0, 0x1",
                 "#@1", "return-void", ".end method"]
        canonical = [row for row, _ in source.canonical(lines)]
        shaped = source.fingerprint(canonical)
        body = [row for row in canonical if not row.startswith(".registers")]
        context = source.fingerprint(body)
        spec = (shaped, 1, [(2, 2, 0, len(body), context, ["const/4 v1, 0x0"])])
        patched = source.splice(lines, spec, "example")
        self.assertEqual(patched[1], ".registers 2")
        self.assertEqual(patched[2:7], [".line 1", "const/4 v0, 0x1", "const/4 v1, 0x0",
                                       ".line 2", "return-void"])
        with self.assertRaisesRegex(ValueError, "shape mismatch"):
            source.splice([s.replace("0x1", "0x2") for s in lines], spec, "example")
        spec[2][0] = (2, 2, 0, len(body), "00", [])
        with self.assertRaisesRegex(ValueError, "context mismatch"):
            source.splice(lines, spec, "example")


if __name__ == "__main__":
    unittest.main()
