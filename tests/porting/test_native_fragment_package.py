"""독립 포터의 실제 NEMESIS 조립물과 개발용 지문 생성 경로를 대조한다."""
from io import BytesIO
import json
import os
import struct
import subprocess
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault
import native_asm
import native_recipe_fingerprint
import package_format as fmt
import package_native_fragments as package
import test_kit


class NativeFragmentPackageTest(unittest.TestCase):
    ids = ["aa-version-priority", "iap2-lane-value"]

    def test_usb_contains_readable_sources_and_the_rules_the_vehicle_consumes(self):
        first = package.build(self.ids)
        self.assertEqual(first, package.build(list(reversed(self.ids))))
        self.assertIn(f"_{fmt.VERSION}_", next(iter(first)))
        crate = ROOT / "src/kr-livepatch/native-porter"
        crate_versions = set()
        for filename in ("Cargo.toml", "Cargo.lock"):
            text = (crate / filename).read_text(encoding="utf-8")
            matched = [v for v in dict.fromkeys((fmt.VERSION, "0.9.7-r3"))
                       if f'name = "lp-native-porter"\nversion = "{v}"' in text]
            self.assertEqual(len(matched), 1, f"{filename} version mismatch")
            crate_versions.add(matched[0])
        self.assertEqual(len(crate_versions), 1)
        with ZipFile(BytesIO(next(iter(first.values())))) as usb:
            wrapper, _ = fmt.parse_ini_strict(usb.read("NEMESIS.data").decode())
            inner = usb.read(wrapper["nemesis"]["path"])
            receipt = json.loads(usb.read("BUILD_RECEIPT.json"))
            self.assertEqual(receipt["package_sha256"], fmt.sha256(inner))
            self.assertEqual(receipt["version"], fmt.VERSION)
            self.assertEqual(receipt["package_version"], fmt.PACKAGE_VERSION)
        with ZipFile(BytesIO(inner)) as pack:
            meta, _ = fmt.parse_ini_strict(pack.read("NEMESIS.data").decode())
            self.assertEqual(meta["nemesis"]["package-version"], fmt.PACKAGE_VERSION)
            tool = "bin/lp-native-porter"
            self.assertTrue((pack.getinfo(tool).external_attr >> 16) & 0o100)
            self.assertFalse(any(p.endswith(".lpd") for p in pack.namelist()))
            self.assertNotEqual(meta["nemesis"]["id"], "danpung")
            # DANPUNG_LP_MANIFEST_V2: the rows live in the authenticated external native table.
            info = fmt.lp_table({n: pack.read(n) for n in pack.namelist()}, "native-porter")
            table = info["rows"]
            self.assertEqual(info["build"], f"danpung-native-porter-{fmt.VERSION}")
            self.assertEqual(info["version"], fmt.PACKAGE_VERSION)
            for i, fid in enumerate(self.ids, 1):
                base = f"files/native-porter/{fid}/"
                recipe = json.loads(pack.read(base + "recipe.json"))
                rules = pack.read(base + "fragment.fp")
                name = recipe["soname"]
                self.assertIn(f"asmfrag|{name}|{fid}|{fmt.sha256(rules)}", table)
                self.assertEqual(meta[f"patch.{i}"]["tool"], tool)
                self.assertEqual(meta[f"patch.{i}"]["args"], "fragment " + fid)
                self.assertEqual(meta[f"patch.{i}"]["target"], "/system/lib/" + name)
                slot = recipe["slots"][0]
                source = ROOT / "toolchain/native-recipes" / fid / slot["asm"]
                self.assertEqual(pack.read(base + slot["asm"]), source.read_bytes())
                self.assertEqual(fmt.sha256(bytes.fromhex(rules.decode().strip().split(":")[-1])),
                                 slot["output_sha256"])

    def test_profile_only_needs_vehicle_selection(self):
        with tempfile.TemporaryDirectory() as work:
            profile = Path(work) / "profile.json"
            product = "SAMPLE.KOR.0000.V001"
            profile.write_text(json.dumps({"model": "sample_kr", "stock_product": product,
                                           "target_product": product, "selectors": [product]}), encoding="utf-8")
            self.assertEqual(package.selectors(profile), ([product], "sample_kr"))
        with self.assertRaises(ValueError):
            package.build(self.ids * 2)
        with self.assertRaises(ValueError):
            package.build(["unregistered-feature"])

    def test_fingerprint_generator_recreates_reviewed_windows(self):
        try:
            assembler = native_asm.assembler_path()
        except ValueError as error:
            self.skipTest(str(error))
        if test_kit.using():
            matcher = mock.patch.object(native_asm, "host_matcher", lambda: (None, test_kit.program("bin/native_asm")))
            matcher.start()
            self.addCleanup(matcher.stop)
        base = ROOT / "toolchain/native-recipes"
        releases = json.loads((base / "release.json").read_bytes())
        stock = os.environ.get("DANPUNG_STOCK_DIR")
        if stock:
            directory = Path(stock) / "lib"
        elif vault := find_private_vault(test=True):
            directory = vault / "stock/hyundai/neev/kor/260902/system/lib"
        else:
            self.skipTest("NEEV 순정 기준 파일 필요")
        if not directory.is_dir():
            self.skipTest("NEEV 순정 기준 파일 필요")
        for release in releases["recipes"]:
            if release["id"] not in self.ids:
                continue
            expected = json.loads((base / release["id"] / "recipe.json").read_bytes())
            slot = expected["slots"][0]
            window = release["slots"][0]["file_offset"] - slot["offset"]
            src = base / release["id"] / slot["asm"]
            result = native_recipe_fingerprint.create(directory / release["soname"], src, window,
                                                       slot["anchor_size"], slot["offset"],
                                                       slot["alignment"], assembler)
            self.assertEqual(result, expected)


class AaReceiverV2Test(unittest.TestCase):
    def test_stock_groups_restore_and_reapply(self):
        import asm_package_rows
        import package_usb
        import projection_source_plans

        location = os.getenv("DANPUNG_TEST_VAULT") or os.getenv("DANPUNG_PRIVATE")
        if not location:
            self.skipTest("순정 펌웨어 볼트 위치가 필요합니다")
        vault = Path(location)
        plans = Path(os.getenv("DANPUNG_NATIVE_PLANS", vault / "withheld/096r1-native-source-plans"))
        if not (vault / "stock/hyundai").is_dir() or not (plans / "aa-receiver/source_plan.json").is_file():
            self.skipTest("비공개 순정 펌웨어와 AA 소스 빌드가 필요합니다")
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
        from common import ToolEnv, create_lpd, apply_lpd
        tools = ToolEnv(Path.home() / ".cache/danpung")
        qemu = package_usb.template_engine().find_qemu(None)
        files, rows = projection_source_plans.bundle("aa-receiver")
        spec = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/native-specs/aanav.json").read_bytes())
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            for rel, data in files.items():
                target = work / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
            porter = asm_package_rows.stage_portable_tool(work, rows)
            def apply(inp, out, ok=True):
                run = subprocess.run([qemu, porter, "fragment", "aa-receiver", inp, out],
                                     cwd=work, capture_output=True, timeout=60)
                self.assertEqual(run.returncode, 0 if ok else 2, run.stderr)
            for group in spec["groups"]:
                for system in group["systems"]:
                    with self.subTest(system=system):
                        stock = vault / "stock/hyundai" / system / "system/lib/libautoreceiver_infobank.so"
                        before = stock.read_bytes()
                        self.assertEqual(fmt.sha256(before), group["stock"])
                        out, retry = work / "ported", work / "again"
                        apply(stock, out)
                        apply(out, retry)
                        data = out.read_bytes()
                        self.assertEqual(data, retry.read_bytes())
                        self.assertEqual(fmt.sha256(data), group["output"])
                        delta = create_lpd(before, data, tools.bsdiff_path)
                        self.assertEqual(apply_lpd(before, delta), data)
                        self.assertEqual(stock.read_bytes(), before)
                        footer = struct.unpack_from("<8sII8sii", data, len(data) - 32)
                        self.assertEqual(footer[:4], (b"DPTRMP02", 2, 3, b"DAA097r3"))
                        bad = work / "damaged"
                        bad.write_bytes(data[:-32] + bytes(32))
                        apply(bad, retry, ok=False)
                        self.assertEqual(retry.read_bytes(), data)


class ManifestV2VariantMatrixTest(unittest.TestCase):
    """C-06: both Native tiers carry both role-split slots plus both external tables, and each refuses
    missing/tampered/swapped/V1/version-drift tables."""

    @classmethod
    def setUpClass(cls):
        import package_usb
        from tests.porting.native_package import TIERS, native_package

        cls.lp = package_usb.template_engine()
        cls.packages = {tier: native_package(tier) for tier in TIERS}

    def test_exec_switch_declarations_are_complete_and_consistent(self):
        for tier, package in self.packages.items():
            with self.subTest(tier=tier):
                original = package.members["NEMESIS.data"]
                sections, _ = fmt.parse_ini_strict(original.decode())
                patches = [s for key, s in sections.items() if key.startswith("patch.")]
                self.assertEqual(len(patches), 13)
                self.assertTrue(all(s["engine"] == "exec" and s["input"] == "" for s in patches))
                depends = sections["nemesis"]["depends"].split(",")
                self.assertIn("usb-handler@>=1.17.4", depends)
                self.assertIn("!projection.carplay-aa", depends)
                self.assertIn("!projection.turn-by-turn", depends)
                for replacement in (b"", b"input=relative\n", b"input=/data/local/unknown\n"):
                    broken = original.replace(b"input=\n", replacement, 1)
                    with self.assertRaisesRegex(SystemExit, "input="):
                        fmt.validate_nemesis_meta(broken, package.members)
                older = original.replace(b"input=\n", b"")
                version = tuple(map(int, sections["nemesis"]["package-version"].split(".")))
                if version >= (1, 0, 4, 6):
                    with self.assertRaisesRegex(SystemExit, "input="):
                        fmt.validate_nemesis_meta(older, package.members)
                else:
                    fmt.validate_nemesis_meta(older, package.members)

    def test_positive_matrix(self):
        for tier, package in self.packages.items():
            with self.subTest(tier=tier):
                members = package.members
                meta = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
                self.assertEqual(meta["fast_delta_count"], 0)
                self.assertEqual(fmt.lp_table_rows(members, "danpung"), [])
                self.assertEqual(meta["lp_tables"]["danpung"]["row_count"], 0)
                self.assertEqual(meta["lp_tables"]["native-porter"]["row_count"], len(fmt.NATIVE_TARGETS))
                sections, _ = fmt.parse_ini_strict(members["NEMESIS.data"].decode("utf-8"))
                self.assertEqual(meta["d_libs"], [sections[f"file.{i}"]["source"] for i in (5, 6, 7, 8)])
                for i, library in enumerate(("libDLanes.so", "libDCarPlay.so", "libDAA.so", "libDWireless.so"), 5):
                    section = sections[f"file.{i}"]
                    self.assertEqual(section["target"], "/system/lib/" + library)
                    source = section["source"]
                    self.assertEqual(source, fmt.d_lib_member(fmt.LABEL, library, members[source]))
                for role, (tool, table) in fmt.LP_ROLES.items():
                    slot = fmt.parse_lp_slot(members[tool], role)
                    self.assertEqual((slot["table"], slot["version"]), (table, fmt.PACKAGE_VERSION))
                    self.assertEqual(slot["table_sha256"], fmt.sha256(members[table]))
                    self.assertLess(len(fmt.extract_lp_manifest(members[tool])), 256)
                self.assertEqual(fmt.lp_table(members, "danpung")["porter_pack"],
                                 fmt.sha256(members[fmt.DEX_NATIVE_INDEX]))

    def test_role_split_keeps_native_porter_bytes_across_dex_changes(self):
        from tests.porting.native_package import PLAN, build_native, opened

        before = self.packages["fast-test"].members
        with tempfile.TemporaryDirectory() as td:
            after = opened(*build_native(Path(td), plan=PLAN + b"x")).members
        for role, same in (("native-porter", True), ("danpung", False)):
            for name in fmt.LP_ROLES[role]:
                self.assertIs(before[name] == after[name], same, name)

    def test_negative_matrix(self):
        from tests.porting.test_profile import PortedPackageBuildTest

        for tier, package in self.packages.items():
            for label, change in PortedPackageBuildTest._v2_negative_cases(package.members, self.lp):
                with self.subTest(tier=tier, case=label), self.assertRaises(SystemExit):
                    fmt.validate_nemesis_meta(package.members["NEMESIS.data"], change)
        members = self.packages["official-release"].members
        # Native: a delta row or a stale rule index header is refused.
        reference = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/profile.json").read_bytes())
        row = next(r for r in reference["patches"] if r["kind"] == "odex")
        delta = self.lp.dex_rows([dict(row, pkg_delta=f"patches/{row['key']}.{row['stock_md5'][:8]}.lpd",
                                       delta_sha256="0" * 64)])
        info = fmt.lp_table(members, "danpung")
        for label, rows, pack in (("odex-row", delta, info["porter_pack"]), ("stale-pack", [], "0" * 64)):
            exe, table = self.lp.stamp_role(self.lp.TEMPLATE_PATH.read_bytes(), self.lp.ROLE_DEX, fmt.LABEL,
                                            fmt.PACKAGE_VERSION, rows, porter_pack=pack)
            changed = dict(members, **{"bin/lp-danpung": exe, "files/lp/manifest-dex.txt": table})
            with self.subTest(table=label), self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(members["NEMESIS.data"], changed)
        # The host validator splits on LF only, exactly like lp_manifest.rs: a self-consistent table that uses
        # form-feed/group separators (or a tab inside a row) is refused even with a matching table_sha256.
        good = members["files/lp/manifest-dex.txt"]
        for label, table in (("form-feed", good.replace(b"\n", b"\x0c", 2)),
                             ("group-separator", good.replace(b"\nrows=", b"\x1drows=", 1))):
            slot = self.lp.format_slot(self.lp.ROLE_DEX, info["build"], info["version"], table)
            exe = self.lp.stamp_template(self.lp.TEMPLATE_PATH.read_bytes(), slot)
            changed = dict(members, **{"bin/lp-danpung": exe, "files/lp/manifest-dex.txt": table})
            with self.subTest(parser=label), self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(members["NEMESIS.data"], changed)

    def test_outer_usb_carries_no_source_tree(self):
        from tests.porting.native_package import build_native, opened

        # 소스가 들어 있는 실제 조각으로 조립해야 대응 소스를 가려내는 단계를 확인할 수 있다.
        with tempfile.TemporaryDirectory() as td:
            try:
                built = opened(*build_native(Path(td), real_plans=True))
            except FileNotFoundError:
                self.skipTest("비공개 네이티브 source_plan.json(DANPUNG_NATIVE_PLANS) 필요")
        # 0.9.7-r3: 외부 USB ZIP에는 source/가 0개이며 내부 패키지에도 네이티브 대응 소스가 남지 않는다.
        fmt.verify_no_outer_sources(built.outer)
        self.assertEqual(set(built.outer), fmt.OUTER_INSTALL_MEMBERS)
        self.assertEqual(built.receipt["outer_sources"], 0)
        names = [n for n in built.members if n.startswith("files/native-porter/")]
        self.assertGreater(len(names), len(fmt.NATIVE_TARGETS))
        self.assertFalse([n for n in names if n.rsplit("/", 1)[-1] not in fmt.NATIVE_RUNTIME_NAMES])


if __name__ == "__main__":
    unittest.main()
