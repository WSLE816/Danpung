"""기본 네이티브 5종 이후 [patch.14]의 .S 기능을 설치 실행기로 복원한다."""
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault
import asm_extensions
import package_format as fmt
import package_native_asm as qualification
import package_usb
import native_asm
from vehicle_port import REFERENCE, dump


class ExtensionTest(unittest.TestCase):
    def test_empty_or_unapproved(self):
        self.assertEqual(asm_extensions.extension_rows({"patches": []}, None), ([], {}))
        with self.assertRaises(ValueError):
            asm_extensions.extension_rows({"native_extensions": {}}, None)
        with patch("asm_extensions.policies", return_value={}), patch("asm_package_rows.checked_variants", return_value={}):
            for item in ({"feature":"unregistered", "stock_sha256":"a"*64},
                         {"feature":"choice", "stock_sha256":"a"*64, "target":"/system/bin/tool"}):
                with self.assertRaises(ValueError):
                    asm_extensions.extension_rows({"patches":[], "native_extensions":[item]}, None)

    def test_package_extends_by_data_only(self):
        try:
            assembler = native_asm.assembler_path(os.environ.get("DANPUNG_ARM_AS"))
        except ValueError as exc:
            self.skipTest(str(exc))
        linker = assembler.with_name("arm-linux-gnueabi-ld")
        try:
            runner = os.environ.get("DANPUNG_TEST_QEMU") or package_usb.template_engine().find_qemu(None)
        except SystemExit:
            self.skipTest("ARM QEMU 필요")
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        stock = vault / "stock/hyundai/neev/kor/260902/system"
        if not stock.is_dir() or not runner or not linker.is_file():
            self.skipTest("공식 순정 입력, ARM 링커와 QEMU 필요")
        pins_doc = json.loads((REFERENCE.parent / "porter-pins.json").read_bytes())
        if pins_doc.get("package_version") != fmt.PACKAGE_VERSION:
            self.skipTest(f"porter-pins.json({pins_doc.get('package_version')})이 {fmt.PACKAGE_VERSION} 통합 리빌드 이후 갱신됩니다")
        with tempfile.TemporaryDirectory() as tmp:
            self.exercise(Path(tmp), assembler, linker, runner, stock)

    def exercise(self, work, assembler, linker, runner, stock):
        name, feature = "libDemoProjection.so", "demo-prompt-volume"
        root = work / "system"
        shutil.copytree(stock, root)
        folder = work / "catalog"
        recipe_dir = folder / feature
        recipe_dir.mkdir(parents=True)
        catalog, release, recipe_path = folder/"catalog.json", folder/"release.json", recipe_dir/"recipe.json"
        old_source, new_source = work/"stock.S", recipe_dir/"volume.S"
        old_source.write_text(".syntax unified\n.thumb\n.text\n.global volume\n.thumb_func\nvolume:\nmovs r0,#8\nbx lr\n")
        new_source.write_text(".syntax unified\n.thumb\n.text\nmovs r0,#9\nbx lr\n")
        env = os.environ.copy()
        libs = assembler.parent.parent / "lib/x86_64-linux-gnu"
        if libs.is_dir():
            env["LD_LIBRARY_PATH"] = str(libs) + os.pathsep + env.get("LD_LIBRARY_PATH", "")
        obj = work / "stock.o"
        target = root/"lib"/name
        subprocess.run([assembler, "-EL", "-march=armv7-a", "-o", obj, old_source], env=env, check=True)
        subprocess.run([linker, "-shared", "-soname", name, "-o", target, obj], env=env, check=True)
        source = target.read_bytes()
        before = bytes.fromhex("08207047")
        after = bytes.fromhex("09207047")
        slot = dict(section=".text", anchor_size=4, anchor_sha256=fmt.sha256(before),
                    patched_anchor_sha256=fmt.sha256(after), offset=0, size=4, asm=new_source.name,
                    alignment=2, output_sha256=fmt.sha256(after))
        recipe_path.write_bytes(dump(dict(schema=1,soname=name,slots=[slot])))
        expected = native_asm.apply_recipe(source, recipe_path, assembler=assembler)
        feature_row = dict(id=feature, recipe=f"{feature}/{recipe_path.name}",
                           recipe_sha256=fmt.sha256(recipe_path.read_bytes()),
                           sources={new_source.name:fmt.sha256(new_source.read_bytes())},
                           extension={"stop":"com.daudio.app.dipo"},
                           variants=[dict(stock_sha256=fmt.sha256(source), fragment_output_sha256=fmt.sha256(expected),
                                          release_output_sha256=fmt.sha256(expected), companion_delta=None,
                                          companion_delta_sha256=None)])
        catalog.write_bytes(dump(dict(schema=1,features=[feature_row])))
        profile = json.loads(REFERENCE.read_bytes())
        profile["native_extensions"] = [{"feature":feature, "stock_sha256":fmt.sha256(source)}]
        profile_file = work / "profile.json"
        profile_file.write_bytes(dump(profile))
        with patch.object(qualification, "CATALOG", catalog), patch.object(qualification, "RELEASE", release):
            (folder/"fragments.json").write_bytes(qualification.compile_fragments(assembler))
            feature_row["variants"][0]["companion_delta"] = "unavailable.lpd"
            catalog.write_bytes(dump(dict(schema=1, features=[feature_row])))
            with self.assertRaisesRegex(ValueError, "독립 .S"):
                asm_extensions.extension_rows(profile, root)
            feature_row["variants"][0]["companion_delta"] = None
            catalog.write_bytes(dump(dict(schema=1, features=[feature_row])))
            duplicate = dict(profile, native_extensions=profile["native_extensions"] * 2)
            with self.assertRaisesRegex(ValueError, "중복"):
                asm_extensions.extension_rows(duplicate, root)
            target.write_bytes(source + b"unqualified")
            with self.assertRaisesRegex(ValueError, "실물 SHA-256"):
                asm_extensions.extension_rows(profile, root)
            target.write_bytes(source)
            result = package_usb.build(profile_file, root)
            install = next(data for filename, data in result.items() if filename.endswith("_Install.zip"))
            with zipfile.ZipFile(io.BytesIO(install)) as outer:
                packed = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(packed)) as inner:
                members = {member:inner.read(member) for member in inner.namelist()}
            sections, _ = fmt.parse_ini_strict(members["NEMESIS.data"].decode())
            self.assertEqual(sections["patch.13"]["target"], "/system/lib/libCarPlayUtils.so")
            self.assertEqual(sections["patch.14"], {"engine":"exec", "tool":"bin/lp-native-porter", "args":f"fragment {feature}",
                             "target":f"/system/lib/{name}", "stop":"com.daudio.app.dipo"})
            self.assertEqual(sections["nemesis"]["models"], profile["model"])
            targets = members["dp-manager/livepatch-targets.txt"].splitlines()
            self.assertEqual(len(targets), 22)
            self.assertEqual(len(fmt.ACTIVE_D_LIBS), 4)
            self.assertEqual([sections[f"file.{i}"]["target"] for i in (5, 6, 7, 8)],
                             ["/system/lib/" + lib for lib in fmt.ACTIVE_D_LIBS])
            self.assertEqual(fmt.validate_nemesis_meta(members["NEMESIS.data"], members)["patch_count"], 14)
            self.assertFalse(any(member.endswith(".lpd") for member in members))
            forged = members["NEMESIS.data"].replace(b"target=/system/lib/libDemoProjection.so",
                                                     b"target=/system/lib/libNotApproved.so")
            with self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(forged, members)
            run_dir = work / "installed"
            for member, data in members.items():
                if member == "bin/lp-native-porter" or member.startswith(("files/native-porter/", "files/lp/")):
                    dest = run_dir/member
                    dest.parent.mkdir(parents=True,exist_ok=True)
                    dest.write_bytes(data)
            exe = run_dir/"bin/lp-native-porter"
            exe.chmod(0o755)
            output = work/"result.so"
            subprocess.run([runner,exe,"fragment",feature,target,output], cwd=run_dir, check=True, timeout=30)
            self.assertEqual(output.read_bytes(), expected)
            self.assertNotEqual(output.read_bytes(), source)

            # This feature has no vehicle variant, complete delta, input/output file digest,
            # or reference stock for compilation. It is selected by ID in a normal full USB.
            del feature_row["variants"]
            catalog.write_bytes(dump(dict(schema=1, features=[feature_row])))
            (folder/"fragments.json").write_bytes(qualification.compile_fragments(assembler))
            profile["native_extensions"] = [{"feature": feature}]
            profile_file.write_bytes(dump(profile))
            result = package_usb.build(profile_file, root)
            install = next(data for filename, data in result.items() if filename.endswith("_Install.zip"))
            with zipfile.ZipFile(io.BytesIO(install)) as usb:
                outer_map = {n: usb.read(n) for n in usb.namelist() if not n.endswith("/")}
                fmt.verify_no_outer_sources(outer_map)
                self.assertEqual(set(outer_map), fmt.OUTER_INSTALL_MEMBERS)
                with zipfile.ZipFile(io.BytesIO(usb.read("packages/danpung.zip"))) as package:
                    meta, _ = fmt.parse_ini_strict(package.read("NEMESIS.data").decode())
                    extension = meta["patch.14"]
                    self.assertEqual(extension, {"engine":"exec", "tool":"bin/lp-native-porter",
                                     "args":f"fragment {feature}", "target":f"/system/lib/{name}",
                                     "stop":"com.daudio.app.dipo"})
                    self.assertEqual(package.getinfo(extension["tool"]).external_attr >> 16 & 0o777, 0o755)
                    self.assertNotIn(f"patches/ext-{feature}.lpd", package.namelist())
                    self.assertNotIn(f"files/native-porter/{feature}/volume.S", package.namelist())
                    self.assertEqual(package.read(f"files/native-porter/{feature}/recipe.json"), recipe_path.read_bytes())
                    self.assertIn(f"mounted /system/lib/{name} assembly:".encode(),
                                  package.read("dp-manager/livepatch-targets.txt").splitlines())
                    for member in package.namelist():
                        if member == extension["tool"] or member.startswith(("files/native-porter/", "files/lp/")):
                            dest = run_dir/member
                            dest.parent.mkdir(parents=True, exist_ok=True)
                            dest.write_bytes(package.read(member))
            portable_exe = run_dir/extension["tool"]
            portable_exe.chmod(0o755)
            args = extension["args"].split()
            old_source.write_text(old_source.read_text().replace(".global volume", "nop\nnop\n.global volume"))
            subprocess.run([assembler, "-EL", "-march=armv7-a", "-o", obj, old_source], env=env, check=True)
            subprocess.run([linker, "-shared", "-soname", name, "-o", target, obj], env=env, check=True)
            shifted = target.read_bytes()
            self.assertNotEqual(fmt.md5(source), fmt.md5(shifted))
            self.assertNotEqual(source.index(before), shifted.index(before))
            for current in (source, shifted):
                target.write_bytes(current)
                output.unlink(missing_ok=True)
                subprocess.run([runner, portable_exe, *args, target, output], cwd=run_dir, check=True, timeout=30)
                self.assertEqual(output.read_bytes(), current.replace(before, after, 1))
                self.assertEqual(target.read_bytes(), current)


if __name__ == "__main__":
    unittest.main()
