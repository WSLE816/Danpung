"""별도 V040 프로필의 활성 모델·버전·입력 경계."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import package_usb as usb
import port_neev040_reflection as reflection
from dalvik_verify import DexImage, extract_dex_bytes


def phone_members(image):
    """Extract both names of each reflected member, including collisions with a different type."""
    selected = {}
    for old, (new, owner, prototype) in reflection.MEMBERS.items():
        cls = image.classes[owner]
        declarations = cls.methods if prototype.startswith("(") else cls.fields
        for (name, signature), member in declarations.items():
            if name in {reflection.phone_member_names(layout)[old] for layout in (39, 40, 139, 140)} and (
                    not prototype.startswith("(") or signature.startswith("()")):
                selected.setdefault(owner, {})[name, signature] = member.access_flags
    return selected


def write_phone_fixture(declarations, root):
    """Write signature-only JVM fixtures. Method implementations only provide default return values."""
    types = {owner: [] for owner in declarations}
    primitives = {"V": ("void", ""), "Z": ("boolean", "false"), "I": ("int", "0")}
    for owner, rows in declarations.items():
        for (name, signature), flags in sorted(rows.items()):
            method = signature.startswith("()")
            desc = signature[2:] if method else signature
            if desc in primitives:
                typ, default = primitives[desc]
            else:
                if not (desc.startswith("L") and desc.endswith(";")):
                    raise ValueError(f"지원하지 않는 필드/반환 형식 {desc}")
                typ, default = desc[1:-1].replace("/", "."), "null"
                if not typ.startswith("java."):
                    types.setdefault(desc, [])
            modifiers = " ".join(word for mask, word in (
                (1, "public"), (2, "private"), (4, "protected"), (8, "static"), (16, "final"),
                (0x20000, "synchronized")) if flags & mask)
            suffix = ("() { return " + default + "; }") if method else (" = " + default + ";")
            types[owner].append(modifiers + " " + typ + " " + name + suffix)
    sources = []
    for desc, members in types.items():
        qualified = desc[1:-1].replace("/", ".")
        package, cls = qualified.rsplit(".", 1)
        file = root / (desc[1:-1] + ".java")
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text("package " + package + ";\npublic class " + cls + " {\n" +
                        "\n".join(members) + "\n}\n", encoding="utf-8")
        sources.append(str(file))
    return sources


class Neev040(unittest.TestCase):
    def setUp(self):
        self.directory = ROOT / "profiles" / usb.V040_ID
        self.profile = json.loads((self.directory/"profile.json").read_bytes())

    def test_registration(self):
        for model, count, shared in (("neev", 66, "ECOHMC"), ("ax1", 66, "HYUNDAI"), ("nx4", 67, "HYUNDAI")):
            with self.subTest(model=model):
                profile_id = f"hyundai/{model}/kor/261103"
                directory = ROOT / "profiles" / profile_id
                profile = json.loads((directory / "profile.json").read_bytes())
                inputs = json.loads((directory / "inputs.json").read_bytes())
                self.assertIn(profile_id, usb.fmt.MULTI_VEHICLE_PROFILE_IDS)
                self.assertEqual(profile["model"], model + "_kr")
                self.assertEqual(set(profile["selectors"]), {
                    f"{prefix}.KOR.{variant}.V040.001.261103"
                    for prefix in (model.upper(), shared) for variant in ("0000", "S5W_M")
                })
                self.assertEqual(len(inputs), count)
                self.assertIn("lib/libc.so", inputs)
                if model == "nx4":
                    self.assertIn("onebin/nx4hev_kr/featurexml.cfg", inputs)
                self.assertEqual(len(profile["stock"]), 22)
                for name, item in profile["stock"].items():
                    self.assertEqual(inputs[name], item["sha256"])
                native = {row["index"]: row for row in profile["patches"] if row["kind"] == "so"}
                self.assertEqual(set(native), {1, 2, 3, 4, 13})
                for row in native.values():
                    self.assertIsNone(row["pkg_delta"])
                    self.assertEqual(row["stock_md5"], profile["stock"][row["stock_rel"]]["md5"])
                    self.assertRegex(row["output_sha256"], r"^[0-9a-f]{64}$")
                # A trial can advance independently of the last published seven-profile pack.
                self.assertEqual(profile["package_version"], self.profile["package_version"])
        v039 = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/porter-pins.json").read_bytes())
        self.assertEqual(self.profile["package_version"], v039["package_version"])
        self.assertIn(v039["package_version"], ("0.9.7.6", usb.fmt.PACKAGE_VERSION))
        ax1 = usb.v040_profile(usb.fmt.OFFICIAL_PROFILES["ax1040"])
        nx4 = usb.v040_profile(usb.fmt.OFFICIAL_PROFILES["nx4040"])
        shared = {r["stock_rel"] for r in ax1["patches"] if r["kind"] in ("odex", "so")}
        self.assertEqual(len(shared), 12)
        for name in shared:
            self.assertEqual(ax1["stock"][name], nx4["stock"][name])
        profile = self.profile
        pins = json.loads((self.directory/"porter-pins.json").read_bytes())
        self.assertEqual(pins["profile_id"], usb.V040_ID)
        self.assertEqual(pins["package_version"], profile["package_version"])
        self.assertEqual(pins["locked_package_versions"][pins["package_version"]], pins["pack_sha256"])
        self.assertEqual(len(pins["files"]), 28)
        for row in profile["patches"]:
            if row["kind"] == "odex":
                self.assertEqual(row["output_sha256"],pins["reference_dex"][row["key"]]["output_sha256"])

    def test_packaged_phone_layout_on_stock_and_restored_signatures(self):
        """Relate the executed JVM selector to the PhoneProjection DEX restored for every Fast target."""
        env = os.environ
        if not all(env.get(k) for k in ("DANPUNG_CP_TEST_ARCHIVE", "DANPUNG_HISTORY_CHAIN_OUT", "DANPUNG_STOCK_DIR")):
            self.skipTest("NEEV Fast 시험 ZIP, 대응 체인, 순정 PhoneProjection ODEX 필요")
        from common import ToolEnv, default_cache_dir, baksmali_d
        from porter_stage import _smali_methods_by_class
        tools = ToolEnv(default_cache_dir())
        chain = Path(env["DANPUNG_HISTORY_CHAIN_OUT"])
        package = Path(env["DANPUNG_CP_TEST_ARCHIVE"]).read_bytes()
        stages = usb.read_json(chain / "chain-receipt.json")["stages"]
        package_hash = usb.fmt.sha256(package)
        package_stage = stages["package"]
        official = package_stage.get("install_zips", {}).get("fast")
        if official and official["sha256"] != package_hash:
            self.skipTest("PhoneProjection LPD1 복원은 Fast 후보에 적용")
        self.assertEqual(official["sha256"] if official else package_stage["install_zip_sha256"], package_hash)
        keys = (tuple(usb.fmt.OFFICIAL_PROFILES) if official else
                ("neev040",) if package_stage.get("neev040_fast_test") else
                ("neev", "neev040", "ax1", "ax1040") if package_stage.get("neev_ax1_fast_test") else
                ("neev", "neev040"))
        members = usb.fmt.read_zip(usb.fmt.read_zip(package)["packages/danpung.zip"])
        rows = [line.split("|") for line in usb.fmt.lp_table_rows(members, "danpung")
                if line.startswith("odex|PhoneProjection|")]
        profiles = {key: usb.read_json(ROOT / "profiles" / usb.fmt.OFFICIAL_PROFILES[key] / "profile.json")
                    for key in keys}
        app = "app/PhoneProjection.odex"
        self.assertEqual({r[2] for r in rows}, {p["stock"][app]["md5"] for p in profiles.values()})
        compiled = chain / "usbwifi-existing/compile"
        program = compiled / "program-only.jar"
        build = usb.read_json(compiled / "compile-receipt.json")
        self.assertEqual(usb.fmt.sha256(program.read_bytes()), build["program_jar_sha256"])
        prefix = "Lkr/danpung/usbexisting/"
        methods = {
            prefix + "DanpungPendingSwitch;": (
                "<clinit>()V", "ppMatches(Ljava/lang/ClassLoader;I)Z",
                "ppLayoutOf(Ljava/lang/ClassLoader;)I", "ppLayout(Ljava/lang/Object;)I",
                "ppName(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;"),
            prefix + "DanpungExistingAp;": ("ppResumeName(Ljava/lang/Object;)Ljava/lang/String;",),
        }
        stock39 = Path(env["DANPUNG_STOCK_DIR"])
        stock_root = Path(env["DANPUNG_PRIVATE"]) / "stock" if env.get("DANPUNG_PRIVATE") else stock39.parents[4]
        harness = ROOT / "tests/wifi/android/PhoneLayoutSignatureProbe.java"
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            donor_dex = compiled / "dex/classes.dex"
            self.assertEqual(usb.fmt.sha256(donor_dex.read_bytes()), build["dex_sha256"])
            baksmali_d(tools, donor_dex, work/"donor", work/"donor.log")
            donor = _smali_methods_by_class(work/"donor")
            for key, profile in profiles.items():
                stock = stock39 if key == "neev" else Path(
                    env.get(f"DANPUNG_{key.upper()}_STOCK_DIR", stock_root / profile["id"] / "system"))
                fw = {"ceev": 139, "neev040": 40, "ax1040": 140, "nx4040": 140}.get(key, 39)
                source = stock / app
                stock_bytes = source.read_bytes()
                self.assertEqual(usb.fmt.sha256(stock_bytes), profile["stock"][app]["sha256"])
                row, = [r for r in rows if r[2] == usb.fmt.md5(stock_bytes)]
                logical = usb.fmt.read_fast_delta(members, row[4])
                self.assertEqual(usb.fmt.sha256(logical), row[5])
                restored = usb.delta_result(stock_bytes, logical)
                self.assertEqual(usb.fmt.md5(restored), row[3])
                if official:
                    stage_digest = stages["porter-fp"]["verify_" + key]["apps"]["PhoneProjection"]["rebuilt_dex_sha256"]
                elif key == "neev":
                    stage_digest = stages["dalvik-verify"]["apps"]["PhoneProjection"]["dex_sha256"]
                elif key == "ax1":
                    stage_digest = stages["ax1-port"]["apps"]["PhoneProjection"]["rebuilt_dex_sha256"]
                else:
                    stage_digest = stages[key + "-port"]["dex_sha256"]["PhoneProjection"]
                self.assertEqual(usb.fmt.sha256(restored), stage_digest)
                dex_file = work/f"restored-{key}.dex"
                dex_file.write_bytes(restored)
                smali = work/f"smali-{key}"
                baksmali_d(tools, dex_file, smali, work/f"baksmali-{key}.log")
                target = _smali_methods_by_class(smali)
                for cls, signatures in methods.items():
                    for signature in signatures:
                        self.assertEqual(donor[cls][signature], target[cls][signature], (fw, cls, signature))
                stock_declarations = phone_members(DexImage(extract_dex_bytes(source)))
                restored_declarations = phone_members(DexImage(restored, verify_header=True))
                self.assertEqual(restored_declarations, stock_declarations)
                for label, declarations in (("stock", stock_declarations), ("restored", restored_declarations)):
                    with self.subTest(profile=key, source=label):
                        fixture = work/f"fixture-{key}-{label}"
                        files = write_phone_fixture(declarations, fixture)
                        cp = os.pathsep.join(map(str, (fixture, program, tools.android_jar)))
                        subprocess.run([tools.java, "com.sun.tools.javac.Main", "-cp", cp, "-d", fixture,
                                        harness, *files], check=True)
                        result = subprocess.run([tools.java, "-cp", cp, "kr.danpung.usbexisting.PhoneLayoutSignatureProbe",
                                                 str(fw)], capture_output=True, text=True)
                        print(f"PhoneProjection {label} zip={package_hash} {result.stdout.strip()}", flush=True)
                        self.assertEqual(result.returncode, 0, result.stderr)

    def test_neev_ax1_test_selectors(self):
        pre_sh = (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes()
        self.assertFalse((ROOT / "packaging/runtime/dp-manager/common.sh").exists())
        self.assertEqual(
            pre_sh.splitlines(),
            [b"#!/system/bin/sh", b"chmod 0755 ./bin/DCore 2>/dev/null", b'exec ./bin/DCore hook pre "$@"'],
        )
        self.assertIn(usb.V040_PRODUCT, usb.fmt.NEEV_AX1_SELECTORS)
        self.assertIn(usb.V040_PRODUCT.replace("0000", "S5W_M"), usb.fmt.NEEV_AX1_SELECTORS)
        self.assertIn(usb.V040_PRODUCT.replace("NEEV", "ECOHMC"), usb.fmt.NEEV_AX1_SELECTORS)
        self.assertIn(usb.V040_PRODUCT.replace("NEEV", "AX1"), usb.fmt.NEEV_AX1_SELECTORS)
        self.assertNotIn(usb.V040_PRODUCT.replace("NEEV", "NX4"), usb.fmt.NEEV_AX1_SELECTORS)

    def test_neev040_selectors_and_skip_ref040_pack_contract(self):
        from unittest.mock import patch
        import build_neev040

        self.assertEqual(len(usb.fmt.NEEV040_SELECTORS), 4)
        self.assertEqual(list(usb.fmt.NEEV040_SELECTORS), self.profile["selectors"])
        self.assertIn("fast-test", usb.fmt.BUILD_TIERS)
        self.assertIn("official-release", usb.fmt.BUILD_TIERS)

        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp) / "work"
            stock040 = Path(tmp) / "stock040"
            (work / "dex").mkdir(parents=True)
            (stock040 / "app").mkdir(parents=True)
            (stock040 / "framework").mkdir(parents=True)
            for app in usb.fmt.PORTER_APPS:
                (work / "dex" / f"{app}.dex").write_bytes(b"dex\n035\x00" + app.encode())
                (stock040 / "app" / f"{app}.odex").write_bytes(b"dey\n036\x00" + app.encode())
            fake_edited = {
                "Lcom/broadcom/bt/service/btcmservice/t;": {"handleMessage(Landroid/os/Message;)V"}
            }
            fake_report = {
                "pass": True,
                "apps": {
                    app: {"pass": True, "unresolved_fields": 0, "unresolved_methods": 0, "violations": []}
                    for app in usb.fmt.PORTER_APPS
                },
            }
            with (
                patch.object(build_neev040.ps, "_diff_target_edited_methods", return_value=fake_edited),
                patch.object(build_neev040.dv, "verify_all_apps", return_value=fake_report) as mock_dv,
                patch.object(build_neev040.ps, "build_reference_pack") as mock_pack,
            ):
                res = build_neev040.verify_port(
                    tools=None, stock040=stock040, work=work, cls=work / "cls",
                    jni_specs_by_app={"Iap2ServerApp": {}}, skip_ref040_pack=True,
                )
            self.assertTrue(res["pass"])
            self.assertTrue(res["ref040_pack_skipped"])
            self.assertNotIn("delta_classes", res)
            self.assertEqual(set(res["dalvik_verify"]), set(usb.fmt.PORTER_APPS))
            self.assertEqual(set(res["dex_sha256"]), set(usb.fmt.PORTER_APPS))
            self.assertTrue((work / "dalvik-verify.json").is_file())
            self.assertFalse((work / "ref040").exists())
            self.assertFalse((work / "porter-pins.json").exists())
            mock_dv.assert_called_once()
            mock_pack.assert_not_called()
