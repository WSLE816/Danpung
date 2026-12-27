# SPDX-License-Identifier: GPL-3.0-or-later
"""고정 Rust 설치의 거절 조건과 빌드 입력 확인. 작은 가짜 배포본을 쓰며 네트워크에 접속하지 않는다."""
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile
import tomllib
from types import SimpleNamespace
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]

import fetch_tools as ft  # noqa: E402
import rust_toolchain as rt  # noqa: E402

# 표준 라이브러리의 제네릭을 이 크레이트에서 펼친다. rust-src가 있으면 이때 그 폴더의 절대 경로가 들어간다.
GENERIC = """use std::collections::BTreeMap;
fn main() {
    let n = std::env::args().count();
    let mut map: BTreeMap<usize, [u16; 3]> = (0..n * 9).step_by(n).map(|i| (i, [i as u16; 3])).collect();
    map.retain(|k, _| k % 3 != 0);
    println!("{:?}", map.into_values().collect::<Vec<_>>().swap_remove(n));
}
"""
HOST = "test-host"
ARM = ("armv7-unknown-linux-musleabi", "armv7a-none-eabi")
LISTING = "lib/rustlib/danpung-files.sha256"


def archive(folder, package, target, files):
    """공식 배포본처럼 <배포본>/<구성 요소>/ 아래에 파일을 둔다. 내용이 None이면 심볼릭 링크를 넣는다."""
    name = f"{package}-{ft.VERSION}-{target}"
    component = f"rust-std-{target}" if package == "rust-std" else package
    path = folder / (name + ".tar.xz")
    with tarfile.open(path, "w:xz") as out:
        for rel, data in {"components": b"x\n", f"{component}/manifest.in": b"x\n",
                          **{f"{component}/{k}": v for k, v in files.items()}}.items():
            row = tarfile.TarInfo(f"{name}/{rel}")
            row.size, row.mode = len(data or b""), 0o755 if "/bin/" in rel else 0o644
            if data is None:
                row.type, row.linkname = tarfile.SYMTYPE, "driver"
            out.addfile(row, io.BytesIO(data or b""))
    return ft.sha256(path)


class RustInstallTest(unittest.TestCase):
    def setUp(self):
        td = tempfile.TemporaryDirectory()
        self.addCleanup(td.cleanup)
        self.work = Path(td.name).resolve()
        self.archives, self.root = self.work / "archives", self.work / "cache/rust"
        self.archives.mkdir()
        self.root.mkdir(parents=True)
        self.contents = {
            ("rustc", HOST): {"bin/rustc" + ft.EXE: b"rustc", "bin/driver": b"driver",
                              f"lib/rustlib/{HOST}/bin/rust-lld{ft.EXE}": b"lld",
                              "share/doc/README": b"doc", "libexec/server": b"server"},
            ("cargo", HOST): {"bin/cargo" + ft.EXE: b"cargo", "etc/completion": b"x"},
            ("rust-std", HOST): {f"lib/rustlib/{HOST}/lib/libstd.rlib": b"host std"},
            **{("rust-std", t): {f"lib/rustlib/{t}/lib/libcore.rlib": t.encode()} for t in ARM},
        }
        self.pin(self.contents)
        for patch in (mock.patch.object(ft, "rust_host", lambda: HOST),
                      mock.patch.object(ft.urllib.request, "urlopen", side_effect=AssertionError("네트워크 접속")),
                      mock.patch.object(ft.time, "sleep")):
            patch.start()
            self.addCleanup(patch.stop)

    def pin(self, contents):
        pins = {key: archive(self.archives, *key, files) for key, files in contents.items()}
        installed = {k: v for files in contents.values() for k, v in files.items()
                     if v is not None and k.startswith(("bin/", "lib/"))}
        listing = "".join(f"{hashlib.sha256(installed[k]).hexdigest()}  {k}\n" for k in sorted(installed)).encode()
        for name, value in (("RUST_ARCHIVES", pins), ("RUST_FILES_SHA256", hashlib.sha256(listing).hexdigest())):
            patch = mock.patch.dict(getattr(ft, name), {HOST: value})
            patch.start()
            self.addCleanup(patch.stop)
        self.installed = installed

    def install(self):
        return ft.install_rust(self.root, self.archives)

    def tree(self):
        return {p.relative_to(self.root).as_posix() for p in self.root.rglob("*") if p.is_file()}

    def test_install_is_exact_repeatable_and_leaves_the_kitkat_files_alone(self):
        (self.root / "sysroot-kitkat19").mkdir()
        (self.root / "sysroot-kitkat19/keep").write_bytes(b"keep")
        rust = self.install()
        self.assertEqual(self.tree(), {*self.installed, LISTING, "sysroot-kitkat19/keep"})
        self.assertEqual({p.name for p in self.root.iterdir()}, {"bin", "lib", "sysroot-kitkat19"})
        self.assertEqual([p.read_bytes() for p in rust[1:]], [b"rustc", b"cargo", b"lld"])
        if os.name != "nt":
            self.assertTrue(os.access(rust.rustc, os.X_OK))
        shutil.rmtree(self.archives)
        self.assertEqual(self.install(), rust)  # 두 번째는 배포본 없이 대조만 한다.

    def test_wrong_archive_hash_installs_nothing(self):
        path = self.archives / f"rust-std-{ft.VERSION}-{ARM[0]}.tar.xz"
        path.write_bytes(path.read_bytes() + b"\0")
        with self.assertRaisesRegex(ValueError, "SHA-256 불일치.*" + ARM[0]):
            self.install()
        self.assertEqual(self.tree(), set())

    def test_offline_install_names_every_absent_archive(self):
        for target in ARM:
            (self.archives / f"rust-std-{ft.VERSION}-{target}.tar.xz").unlink()
        with self.assertRaisesRegex(FileNotFoundError, f"{ARM[0]}.*{ARM[1]}"):
            self.install()
        self.assertEqual(self.tree(), set())

    def test_archive_with_a_link_or_an_unpinned_file_list_installs_nothing(self):
        with mock.patch.dict(ft.RUST_FILES_SHA256, {HOST: "0" * 64}), \
                self.assertRaisesRegex(ValueError, "파일 목록 지문 불일치"):
            self.install()
        self.pin({**self.contents, ("cargo", HOST): {"bin/cargo" + ft.EXE: b"cargo", "bin/link": None}})
        with self.assertRaisesRegex(ValueError, "멤버 형식.*bin/link"):
            self.install()
        self.assertEqual(self.tree(), set())

    def test_folder_link_is_named_and_not_followed(self):
        self.install()
        link = self.root / "lib/loop"
        if os.name == "nt":
            import _winapi
            _winapi.CreateJunction(str(self.root / "lib"), str(link))
            self.addCleanup(link.rmdir)
        else:
            link.symlink_to(self.root / "lib", target_is_directory=True)
        with self.assertRaisesRegex(ValueError, r": 링크 1개\(lib/loop\)\. "):
            ft.verify_rust(self.root)

    def test_kitkat_sysroot_with_rust_src_is_refused(self):
        archive(self.root, "rust-std", ft.TARGET, {f"{ft.LIBDIR.as_posix()}/lib{name}-0a.rlib": name.encode()
                                                   for name in ("core", "compiler_builtins")})
        with mock.patch.object(ft, "check_rustc"), mock.patch.object(ft, "check_archive"):
            sysroot = ft.prepare_kitkat(self.root)
            (sysroot / "lib/rustlib/src").mkdir()
            with self.assertRaisesRegex(ValueError, "rust-src"):
                ft.prepare_kitkat(self.root)

    def test_rust_src_is_refused_in_an_archive_and_in_an_install(self):
        self.install()
        source = self.root / "lib/rustlib/src/rust/library/core/src/lib.rs"
        source.parent.mkdir(parents=True)
        source.write_bytes(b"")
        for check in (ft.verify_rust, ft.refuse_rust_src, ft.install_rust):
            with self.subTest(check=check.__name__), self.assertRaisesRegex(ValueError, "rust-src"):
                check(self.root)
        shutil.rmtree(self.root)
        self.pin({**self.contents, ("rust-src", HOST): {"lib/rustlib/src/rust/library/core/src/lib.rs": b""}})
        with self.assertRaisesRegex(ValueError, "rust-src"):
            self.install()
        self.assertEqual(self.tree(), set())

    def test_missing_target_is_named(self):
        self.install()
        shutil.rmtree(self.root / "lib/rustlib" / ARM[1])
        with self.assertRaisesRegex(ValueError, "타깃 없음 " + ARM[1]):
            ft.verify_rust(self.root)

    def test_interrupted_install_never_exposes_a_compiler(self):
        move = ft.move_folder

        def stop_before_bin(source, target):
            if target.name == "bin":
                raise KeyboardInterrupt
            move(source, target)

        with mock.patch.object(ft, "move_folder", stop_before_bin), self.assertRaises(KeyboardInterrupt):
            self.install()
        self.assertEqual({p.name for p in self.root.iterdir()}, {"lib"})
        with self.assertRaisesRegex(ValueError, "빠짐 3개"):
            self.install()

    def test_changed_missing_and_extra_files_are_refused(self):
        self.install()
        core, listing = self.root / f"lib/rustlib/{ARM[0]}/lib/libcore.rlib", self.root / LISTING
        original, rows = core.read_bytes(), listing.read_bytes()
        core.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "바뀜 1개.*libcore"):
            ft.verify_rust(self.root)
        # 파일과 목록을 함께 바꿔도 소스에 고정한 목록 지문이 다르다.
        listing.write_bytes(rows.replace(hashlib.sha256(original).hexdigest().encode(),
                                         hashlib.sha256(b"changed").hexdigest().encode()))
        with self.assertRaisesRegex(ValueError, "파일 목록"):
            ft.verify_rust(self.root)
        listing.unlink()
        with self.assertRaisesRegex(ValueError, "파일 목록"):
            ft.verify_rust(self.root)
        core.write_bytes(original)
        listing.write_bytes(rows)
        (self.root / "bin/extra").write_bytes(b"")
        (self.root / "bin/driver").unlink()
        with self.assertRaisesRegex(ValueError, "빠짐 1개.*목록에 없음 1개"):
            ft.verify_rust(self.root)

    def test_environment_puts_the_pinned_rust_first_without_touching_this_process(self):
        before = dict(os.environ)
        rust = self.install()
        env = ft.rust_environment(rust, {
            "PATH": "other", "CARGO_HOME": "home", "CARGO_BUILD_RUSTFLAGS": "x", "RUSTFLAGS": "x", "RUSTC": "x",
            "RUSTC_WRAPPER": "x", "RUSTUP_TOOLCHAIN": "nightly", "OTHER": "1"}, temp=self.work)
        self.assertEqual(env, {"PATH": os.pathsep.join((str(self.root / "bin"), "other")), "CARGO_HOME": "home",
                               "RUSTC": str(rust.rustc), "OTHER": "1", **dict.fromkeys(("TEMP", "TMP", "TMPDIR"), str(self.work))})
        self.assertEqual(dict(os.environ), before)


class BuildInputTest(unittest.TestCase):
    def setUp(self):
        td = tempfile.TemporaryDirectory()
        self.addCleanup(td.cleanup)
        self.work = Path(td.name).resolve()
        self.tools = SimpleNamespace(
            cache=self.work / "cache", java=None, smali_cp=None, android_jar=None, r8_jar=None, aapt2_jar=None, zig=None,
            arm_prefix="arm-none-eabi-", arm_tool=mock.Mock(side_effect=RuntimeError), summary=lambda: {"bsdiff4_1_3_1": None})
        self.stock = {"neev": self.work / "v039", "neev040": self.work / "v040"}
        for patch in (mock.patch.dict(os.environ, DANPUNG_NATIVE_PLANS=str(self.work / "plans"),
                                      CARGO_HOME=str(self.work / "home")),
                      mock.patch.object(rt, "DEFAULT_CACHE", self.tools.cache / rt.DEFAULT_CACHE.name),
                      # 이 PC의 상위 폴더에 있는 설정이 시험 결과를 바꾸지 않게 한다.
                      mock.patch.object(rt, "check_cargo_config"),
                      mock.patch.object(rt, "check_temp")):
            patch.start()
            self.addCleanup(patch.stop)

    def test_every_missing_input_is_reported_at_once_and_nothing_is_created(self):
        rt.check_cargo_config.side_effect = ValueError("있음")
        with mock.patch.object(rt, "check_host_linker", side_effect=FileNotFoundError("없음")):
            rows = rt.missing_inputs(self.tools, self.stock, self.work)
        names = ("Rust", "KitKat", "링커", "JDK 17", "smali", "android.jar", "R8", "AAPT2", "Zig", "binutils", "bsdiff4",
                 "Cargo 설정", "크레이트", "플랜", "neev/kor/260902", "neev/kor/261103",
                 *([*(f"Linux Rust 표준 라이브러리 {t}" for t in ("x86_64-unknown-linux-gnu", "i686-unknown-linux-musl"))] if os.name == "nt" else []))
        self.assertEqual([n for n in names if not any(n in row.split(": ")[0] for row in rows)], [])
        self.assertEqual(len(rows), len(names), rows)
        self.assertEqual(list(self.work.iterdir()), [])
        with self.assertRaisesRegex(RuntimeError, f"{len(names) - 1}건") as caught, \
                mock.patch.object(rt, "check_host_linker"):
            rt.require_inputs(self.tools, self.stock, self.work)
        self.assertEqual(str(caught.exception).count("\n- "), len(names) - 1)

    def test_failing_linker_and_target_do_not_hide_each_other(self):
        rust = ft.Rust(self.work, *(self.work / name for name in ("rustc", "cargo", "lld")))
        with mock.patch.object(rt, "verify_rust", return_value=rust), \
                mock.patch.object(rt, "compile_sample", side_effect=RuntimeError("rustc 실패")):
            rows = rt.missing_inputs(self.tools, {}, self.work)
        self.assertEqual([row for row in rows if row.startswith("Rust:")], [])
        self.assertEqual(sum(row.endswith("rustc 실패") for row in rows), 3, rows)

    def test_present_but_wrong_tools_are_reported(self):
        junk = self.work / "junk"
        junk.write_bytes(b"junk")
        for name in ("java", "android_jar", "r8_jar", "aapt2_jar", "zig"):
            setattr(self.tools, name, junk)
        crates = self.work / "home/registry/cache/index"
        crates.mkdir(parents=True)
        for row in tomllib.loads((rt.DEX_PORTER / "Cargo.lock").read_text(encoding="utf-8"))["package"]:
            (crates / f"{row['name']}-{row['version']}.crate").write_bytes(b"junk")
        for feature in (*rt.projection_source_plans.TARGETS, "upstream"):
            (self.work / "plans" / feature).mkdir(parents=True)
            for name in ("source_plan.json", "tbt-v039.thumb"):
                (self.work / "plans" / feature / name).write_bytes(b"{}")
        with mock.patch.object(rt, "check_host_linker"), mock.patch.object(
                rt, "run_tool", side_effect=lambda _, *args, **__: "0.16.0" if args == ("version",) else "javac 21.0.1"):
            rows = dict(row.split(": ", 1) for row in rt.missing_inputs(self.tools, {}, self.work))
        for name in ("Android API 18 android.jar", "R8 8.3.37", "AAPT2 8.3.2"):
            self.assertIn("SHA-256 불일치", rows[name])
        self.assertIn("javac 21.0.1", rows["JDK 17"])
        self.assertIn("0.16.0", rows["Zig 0.17.1"])
        self.assertIn("libc-", rows["Rust 크레이트"])
        for feature in rt.projection_source_plans.TARGETS:
            self.assertIn(f"{feature}: 승인된 소스 재빌드 명세 지문 불일치", rows["승인된 네이티브 플랜"])

    def test_v039_stock_reports_profile_and_framework_problems_on_one_line(self):
        framework = {"core.odex": b"core", "services.odex": b"services"}
        catalog = self.work / "src/kr-btsettings-menu/stock-sha256.json"
        catalog.parent.mkdir(parents=True)
        catalog.write_text(json.dumps({"framework_odex_sha256": {
            name: hashlib.sha256(data).hexdigest() for name, data in framework.items()}}), encoding="utf-8")
        neev, ax1 = (rt.fmt.OFFICIAL_PROFILES[key] for key in ("neev", "ax1"))
        for profile in (neev, ax1):
            path = self.work / "profiles" / profile / "profile.json"
            path.parent.mkdir(parents=True)
            path.write_text(json.dumps({"stock": {"app/A.odex": rt.vehicle_port.identity(b"a")}}), encoding="utf-8")
        system = self.work / "system"

        def refusal(profile, changes):
            shutil.rmtree(system, ignore_errors=True)
            for name, data in {"app/A.odex": b"a", **{f"framework/{k}": v for k, v in framework.items()}, **changes}.items():
                if data is not None:
                    (system / name).parent.mkdir(parents=True, exist_ok=True)
                    (system / name).write_bytes(data)
            try:
                rt.check_stock(profile, system)
            except ValueError as error:
                return str(error)

        with mock.patch.object(rt, "ROOT", self.work):
            for profile in (neev, ax1):
                with self.subTest(profile=profile):
                    self.assertIsNone(refusal(profile, {}))
                    self.assertEqual(refusal(profile, {"framework/core.odex": None}), "framework ODEX 빠짐 1개(core.odex)")
                    self.assertEqual(refusal(profile, {"app/A.odex": b"x", **{f"framework/{k}": None for k in framework}}),
                                     "app/A.odex — 크기 또는 해시 다름; framework ODEX 빠짐 2개(core.odex, services.odex)")
            self.assertEqual(refusal(neev, {"framework/core.odex": b"changed", "framework/new.odex": b""}),
                             "framework ODEX 바뀜 1개(core.odex); framework ODEX 목록에 없음 1개(new.odex)")

    def test_cache_that_the_builders_do_not_use_is_reported(self):
        self.tools.cache = self.work / "other"
        rows = rt.missing_inputs(self.tools, {}, self.work)
        self.assertEqual(sum(row.startswith("도구 캐시: ") and "DANPUNG_CACHE" in row for row in rows), 1, rows)


class CargoConfigTest(unittest.TestCase):
    def test_every_config_that_cargo_would_read_is_named(self):
        with tempfile.TemporaryDirectory() as td:
            work = Path(td).resolve()
            planted = [work / name for name in ("home/config.toml", "a/.cargo/config.toml", "b/.cargo/config",
                                                "c/deep/.cargo/config.toml")]
            for path in (*planted, work / "elsewhere/.cargo/config.toml"):
                path.parent.mkdir(parents=True)
                path.write_bytes(b"")
            with mock.patch.dict(os.environ, CARGO_HOME=str(work / "home")), \
                    mock.patch.object(rt, "ROOT", work / "a/repo"), \
                    mock.patch.object(rt.Path, "cwd", return_value=work / "b/cwd"), \
                    self.assertRaises(ValueError) as caught:
                rt.check_cargo_config(work / "c/deep/temp")
            for path in planted:
                self.assertIn(str(path), str(caught.exception))
            self.assertNotIn("elsewhere", str(caught.exception))


class TempPathTest(unittest.TestCase):
    @unittest.skipUnless(os.name == "nt", "Windows 경로 한도")
    def test_long_windows_temp_is_refused(self):
        with self.assertRaisesRegex(ValueError, "111자"):
            rt.check_temp("C:\\" + "t" * (rt.MAX_TEMP - 2))


class PinnedRustTest(unittest.TestCase):
    """이 PC에 설치된 고정 Rust로 두 ARM 타깃을 컴파일한다."""

    def setUp(self):
        try:
            self.rust = ft.verify_rust()
        except (OSError, ValueError) as error:
            self.skipTest(f"고정 Rust 미설치: {error}")

    def test_cargo_config_cannot_replace_the_pinned_rustc(self):
        with tempfile.TemporaryDirectory() as td:
            work = Path(td).resolve()
            for name, text in {"home/config.toml": "[build]\nrustc = 'no-such-rustc'\n",
                               "Cargo.toml": '[package]\nname = "probe"\nversion = "0.0.0"\nedition = "2021"\n',
                               "src/lib.rs": rt.NO_STD}.items():
                (work / name).parent.mkdir(exist_ok=True)
                (work / name).write_text(text, encoding="utf-8")
            command = [self.rust.cargo, "build", "--offline", "--target", ARM[1]]
            env = {**ft.rust_environment(self.rust, temp=work), "CARGO_HOME": str(work / "home")}
            subprocess.run(command, cwd=work, env=env, check=True, capture_output=True, timeout=120)
            del env["RUSTC"]  # 설정이 실제로 읽히는지 확인한다.
            result = subprocess.run(command, cwd=work, env=env, capture_output=True, timeout=120)
            self.assertIn(b"no-such-rustc", result.stderr)

    def test_arm_output_keeps_standard_panic_paths_and_no_local_path(self):
        rust = self.rust
        with tempfile.TemporaryDirectory() as td:
            work = Path(td).resolve()
            env = ft.rust_environment(rust, temp=work)
            (work / "bare.rs").write_text(rt.NO_STD, encoding="utf-8")
            (work / "full.rs").write_text(GENERIC, encoding="utf-8")
            for target, name, flags in (
                    (ARM[0], "full", ("-Clinker-flavor=ld.lld", f"-Clinker={rust.lld}")),
                    (ARM[1], "bare", ("--crate-type=lib", "--emit=obj"))):
                with self.subTest(target=target):
                    subprocess.run([rust.rustc, "--edition=2021", "--target", target, "-Copt-level=2", *flags,
                                    "-o", name, name + ".rs"], cwd=work, env=env, check=True, timeout=120)
                    data = (work / name).read_bytes()
                    self.assertEqual(data[:6] + data[18:20], b"\x7fELF\x01\x01\x28\x00")
                    if name == "full":
                        self.assertIn(f"/rustc/{ft.COMMIT}/library/core/src/iter/adapters/step_by.rs".encode(), data)
                    for path in {Path.home(), work, rust.root}:
                        for text in (str(path), path.as_posix()):
                            self.assertNotIn(text.encode(), data)


if __name__ == "__main__":
    unittest.main()
