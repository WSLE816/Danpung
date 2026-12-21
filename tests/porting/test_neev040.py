"""별도 V040 프로필의 활성 모델·버전·입력 경계."""
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import package_usb as usb
import port_neev040_reflection as reflection
from dalvik_verify import DexImage, extract_dex_bytes


def phone_members(image):
    """Extract all known names of each reflected member, including collisions with a different type."""
    selected = {}
    for old, (new, owner, prototype) in reflection.MEMBERS.items():
        cls = image.classes[owner]
        declarations = cls.methods if prototype.startswith("(") else cls.fields
        for (name, signature), member in declarations.items():
            if name in {reflection.phone_member_names(layout)[old] for layout in (39, 139, *reflection.V040_LAYOUTS)} and (
                    not prototype.startswith("(") or signature.startswith("()")):
                selected.setdefault(owner, {})[name, signature] = member.access_flags
    for member in reflection.STATUS_KEYS:
        field = image.classes[reflection.STATUS].fields[member, "I"]
        selected[reflection.STATUS][member, "I"] = field.access_flags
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


class StatusReaderTest(unittest.TestCase):
    def status(self, names, *, code=(0x1052, 3, 15), flags=17, duplicate=False):
        # Only normalized iget and return, deliberately independent of the target's declaration table.
        ids = [(reflection.STATUS, f, "I") for f in
               ("mPPType", "mTransferType", "mDeviceStatus", "mReadyStatus")]
        fields = {(name, "I"): SimpleNamespace(is_static=False) for _, name, _ in ids}
        data, methods = bytearray(16), {}
        for index, name in enumerate(names):
            words = code if index == 3 else (0x1052, index, 15)
            methods[name, "()I"] = SimpleNamespace(access_flags=flags, code_off=len(data))
            data.extend(struct.pack("<4H2I", 2, 1, 0, 0, 0, len(words)))
            data.extend(struct.pack("<" + "H" * len(words), *words))
        if duplicate:
            methods["alsoReady", "()I"] = methods[names[3], "()I"]
        owner = SimpleNamespace(fields=fields, methods=methods, access_flags=17)
        return SimpleNamespace(data=data, field_ids=ids, classes={reflection.STATUS: owner})

    def test_swapped_names_reject_the_wrong_reference(self):
        old = self.status(("jN", "iU", "jO", "jP"))
        new = self.status(("jP", "iW", "jQ", "jR"))
        for layout in (39, 139, *reflection.V040_LAYOUTS):
            reflection.verify_status_readers(old if layout in (39, 139) else new, reflection.phone_member_names(layout))
        swap = self.status(("jR", "iW", "jQ", "jP"))
        self.assertEqual(reflection.status_readers(swap)["mReadyStatus"], "jP")
        with self.assertRaisesRegex(ValueError, "mPPType"):
            reflection.verify_status_readers(swap, reflection.phone_member_names(40))

    def test_only_unambiguous_direct_readers(self):
        names = ("type", "wire", "active", "ready")
        self.assertEqual(reflection.status_readers(self.status(names))["mReadyStatus"], "ready")
        for options in (dict(duplicate=True), dict(flags=9), dict(flags=0),
                        dict(code=(0x52, 3, 15)), dict(code=(0x1052, 3, 0x10f)),
                        dict(code=(0x1052, 3, 15, 0)), dict(code=(0x1052, 2, 15)),
                        dict(code=(0x10f2, 24, 15)), dict(code=(0x1052, 256, 15))):
            with self.subTest(options=options), self.assertRaises(ValueError):
                reflection.status_readers(self.status(names, **options))


class Neev040(unittest.TestCase):
    def setUp(self):
        self.directory = ROOT / "profiles" / usb.V040_ID
        self.profile = json.loads((self.directory/"profile.json").read_bytes())

    def test_registered_vehicles_also_match_universal(self):
        import fnmatch
        fmt = usb.fmt
        selectors, pairs = set(), set()
        for label, pid in fmt.OFFICIAL_PROFILES.items():
            data = usb.read_json(ROOT / "profiles" / pid / "profile.json")
            self.assertEqual(data["id"], pid)
            self.assertIn(data["model"], fmt.MULTI_VEHICLE_MODELS.split(","))
            self.assertEqual(len(set(data["selectors"])), 4)
            for product in data["selectors"]:
                self.assertTrue(any(fnmatch.fnmatchcase(product, pat) for pat in fmt.UNIVERSAL_SELECTORS))
                self.assertEqual(product.split(".")[3], "V040" if label.endswith("040") else "V039")
                selectors.add(product)
            pairs.update((row["key"], row["stock_md5"]) for row in data["patches"] if row["kind"] == "odex")
        self.assertEqual(selectors, set(fmt.MULTI_VEHICLE_SELECTORS))
        self.assertEqual(len(pairs), fmt.OFFICIAL_FAST_DELTA_COUNT)
        self.assertEqual(set(reflection.V040_PHONE_LAYOUT),
                         {model for model in fmt.OFFICIAL_PROFILES if model.endswith("040")})
        self.assertEqual(reflection.V040_PHONE_LAYOUT["cvev040"], 240)
        self.assertEqual(reflection.V040_PHONE_LAYOUT["ceev040"], 140)
        self.assertNotIn("cvev", fmt.OFFICIAL_PROFILES)
        self.assertFalse(any(x.startswith(("CVEV.", "ECOKMC.")) for x in fmt.V039_SELECTORS))

    def test_registration(self):
        for model, count, shared in (("neev", 66, "ECOHMC"), ("ax1", 66, "HYUNDAI"),
                                     ("nx4", 67, "HYUNDAI"), ("ceev", 67, "ECOHMCSE"), ("cvev", 66, "ECOKMC")):
            with self.subTest(model=model):
                make = "kia" if model == "cvev" else "hyundai"
                profile_id = f"{make}/{model}/kor/261103"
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
                # A trial can advance independently of the last published pack.
                self.assertEqual(profile["package_version"], self.profile["package_version"])
        v039 = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/porter-pins.json").read_bytes())
        self.assertEqual(self.profile["package_version"], v039["package_version"])
        # Trial builds keep the last official pack. Check the actual lock on
        # both generations, including the V039 reference used by V040 trials.
        self.assertIn(v039["package_version"], ("0.9.8.11", usb.fmt.PACKAGE_VERSION))
        self.assertEqual(v039["locked_package_versions"][v039["package_version"]], v039["pack_sha256"])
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

    def test_phone_layout_with_legacy_resume_and_v040_status(self):
        """A public dg()V can coexist with V040 BTCM, handler owner and status getters."""
        from common import ToolEnv, default_cache_dir
        from tools.build import compile_java, jdk
        ev = reflection.CVEV_V040
        self.assertEqual(reflection.phone_member_names(ev), {
            "dg": "dg", "xy": "xz", "Gv": "Gw", "lN": "lN", "lO": "lO", "lP": "lP", "lQ": "lQ",
            "iU": "iW", "jN": "jP", "jO": "jQ", "jP": "jR",
        })
        jar = os.environ.get("DANPUNG_ANDROID_JAR") or ToolEnv(default_cache_dir()).android_jar
        if not jar:
            self.skipTest("PhoneProjection 호스트 검사에 Android API 18 android.jar 필요")
        sources = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
        harness = ROOT / "tests/wifi/android/PhoneLayoutSignatureProbe.java"
        with tempfile.TemporaryDirectory() as directory:
            program = Path(directory) / "program"
            compile_java([*sources.glob("*.java"), harness], program, [jar])
            getters = {
                "void": "public void jO() { mutations++; }",
                "static": "public static int jO() { mutations++; return 1; }",
                "private": "private int jO() { mutations++; return 1; }",
            }
            cases = [(str(layout), layout) for layout in (39, 139, *reflection.V040_LAYOUTS)]
            cases.extend(("bound-" + name, num) for name, num in cases.copy())
            for case, expected in [*cases, ("ambiguous", 39), *((name, 39) for name in getters)]:
                with self.subTest(case=case):
                    declarations = {}
                    layouts = (ev, 39) if case == "ambiguous" else (ev,) if case in getters else (expected,)
                    for layout in layouts:
                        for old, name in reflection.phone_member_names(layout).items():
                            _, owner, prototype = reflection.MEMBERS[old]
                            declarations.setdefault(owner, {})[name, prototype] = 1
                    # Same type as the device list. Looking up the first List field would pick the wrong one.
                    declarations[reflection.SERVICE]["lL", "Ljava/util/List;"] = 2
                    if case in getters:
                        # Reject the incomplete CVEV layout, then prove even the V039 fallback cannot mutate it.
                        declarations[reflection.STATUS]["jR", "()I"] = 9
                    if case.startswith("bound-"):
                        declarations[reflection.STATUS] = {}
                        # Deliberately use names of other same-type members.
                        # A sequential rename would alias these two records.
                        names = reflection.phone_member_names(expected)
                        for role, alias in (("dg", "resumeNow"), ("xy", "btRef"), ("Gv", "parentRef"),
                                            ("lN", "records"), ("lO", "timer")):
                            _, target, typ = reflection.MEMBERS[role]
                            del declarations[target][names[role], typ]
                            declarations[target][alias, typ] = 1
                    for field in reflection.STATUS_KEYS:
                        declarations[reflection.STATUS][field, "I"] = 2
                    fixture = Path(directory) / case
                    files = write_phone_fixture(declarations, fixture)
                    if case.startswith("bound-"):
                        status = fixture / (reflection.STATUS[1:-1] + ".java")
                        body = status.read_text(encoding="utf-8").rsplit("}", 1)[0]
                        status.write_text(body + "public static int calls; public int jR(){calls++;return 7;} "
                                          "public int wire(){calls++;return 11;} public int now(){calls++;return 13;} "
                                          "public int jP(){calls++;return 17;} }", encoding="utf-8")
                    if case in getters:
                        status = fixture / (reflection.STATUS[1:-1] + ".java")
                        body = status.read_text(encoding="utf-8").rsplit("}", 1)[0]
                        status.write_text(body + "public static int mutations; public int jN(){return 1;} "
                                          "public int iU(){return 1;} " + getters[case] + "}\n", encoding="utf-8")
                    compile_java(files, fixture)
                    cp = os.pathsep.join(map(str, (fixture, program, jar)))
                    args = [jdk("java"), "-cp", cp, "kr.danpung.usbexisting.PhoneLayoutSignatureProbe", str(expected)]
                    if case in getters:
                        args.append("reject-getter")
                    elif case == "ambiguous":
                        args.append("ambiguous")
                    elif case.startswith("bound-"):
                        args.append("bound")
                    subprocess.run(args, check=True)

    def test_packaged_phone_layout_on_stock_and_restored_signatures(self):
        """Run the JVM selector on stock and restored PhoneProjection signatures for each Native or Fast target."""
        env = os.environ
        if not all(env.get(k) for k in ("DANPUNG_CP_TEST_ARCHIVE", "DANPUNG_HISTORY_CHAIN_OUT", "DANPUNG_STOCK_DIR")):
            self.skipTest("Native 또는 Fast ZIP, 대응 체인, 순정 PhoneProjection ODEX 필요")
        from common import ToolEnv, default_cache_dir, baksmali_d
        from porter_stage import _smali_methods_by_class
        tools = ToolEnv(default_cache_dir())
        self.addCleanup(tools.close)
        chain = Path(env["DANPUNG_HISTORY_CHAIN_OUT"])
        archive = Path(env["DANPUNG_CP_TEST_ARCHIVE"])
        package = archive.read_bytes()
        chain_receipt = chain / "chain-receipt.json"
        stages = usb.read_json(chain_receipt)["stages"]
        package_hash = usb.fmt.sha256(package)
        package_stage = stages["package"]
        installs = package_stage.get("install_zips", {})
        native = "native" in installs
        official = installs.get("fast")
        if native:
            self.assertEqual(set(installs), {"native"})
        if official and official["sha256"] != package_hash:
            self.skipTest("PhoneProjection LPD1 복원은 Fast 후보에 적용")
        self.assertEqual(official["sha256"] if official else package_stage["install_zip_sha256"], package_hash)
        keys = (tuple(usb.fmt.OFFICIAL_PROFILES) if native or official else
                ("neev040",) if package_stage.get("neev040_fast_test") else
                ("neev", "neev040", "ax1", "ax1040") if package_stage.get("neev_ax1_fast_test") else
                ("neev", "neev040"))
        members = usb.fmt.read_zip(usb.fmt.read_zip(package)["packages/danpung.zip"])
        rows = [line.split("|") for line in usb.fmt.lp_table_rows(members, "danpung")
                if line.startswith("odex|PhoneProjection|")]
        profiles = {key: usb.read_json(ROOT / "profiles" / usb.fmt.OFFICIAL_PROFILES[key] / "profile.json")
                    for key in keys}
        app = "app/PhoneProjection.odex"
        if native:
            # Native ZIPs carry generation-specific rules. Bind the ARM replay to the
            # same package, stock ODEX, edit rule and Java result before disassembly.
            from tests.core.candidate_artifacts import native_outputs
            self.assertFalse(rows)
            restored_native = dict(native_outputs(archive, members, "PhoneProjection",
                                                  chain_receipt=chain_receipt))
            self.assertEqual(set(restored_native), set(profiles))
        else:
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
                "ppEvidence(Ljava/lang/ClassLoader;I)I", "ppReport(II)V",
                "boundReader([Ljava/lang/String;)Z", "ppMember([Ljava/lang/String;I)Ljava/lang/String;",
                "ppInt(Ljava/lang/Object;Ljava/lang/String;)I",
                "ppName(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;",
                "column(I)I", "bindFields(Ljava/lang/Object;)[Ljava/lang/reflect/Field;",
                "ppField(Ljava/lang/Object;I)Ljava/lang/reflect/Field;",
                "statusValue(Ljava/lang/Object;I)I", "member(Ljava/lang/Object;I)Ljava/lang/Object;",
                "apReadyConnect(IZ)Z"),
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
                fw = {"ceev": 139, "neev040": 40, "ax1040": 140, "nx4040": 140, "ceev040": 140, "cvev040": 240}.get(key, 39)
                source = stock / app
                stock_bytes = source.read_bytes()
                self.assertEqual(usb.fmt.sha256(stock_bytes), profile["stock"][app]["sha256"])
                if native:
                    restored = restored_native[key]
                else:
                    row, = [r for r in rows if r[2] == usb.fmt.md5(stock_bytes)]
                    logical = usb.fmt.read_fast_delta(members, row[4])
                    self.assertEqual(usb.fmt.sha256(logical), row[5])
                    restored = usb.delta_result(stock_bytes, logical)
                    self.assertEqual(usb.fmt.md5(restored), row[3])
                if native or official:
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
                image = DexImage(restored, verify_header=True)
                restored_declarations = phone_members(image)
                reflection.verify_status_readers(image, reflection.phone_member_names(fw))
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
                        print(f"PhoneProjection {key} {label} zip={package_hash} {result.stdout.strip()}", flush=True)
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
