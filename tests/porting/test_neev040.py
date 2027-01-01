"""별도 V040 프로필의 활성 모델·버전·입력 경계."""
import hashlib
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
from unittest.mock import patch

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

    def test_registered_vehicles_also_match_native(self):
        import fnmatch
        fmt = usb.fmt
        selectors, pairs = set(), set()
        for label, pid in fmt.OFFICIAL_PROFILES.items():
            data = usb.read_json(ROOT / "profiles" / pid / "profile.json")
            self.assertEqual(data["id"], pid)
            self.assertIn(data["model"], fmt.MULTI_VEHICLE_MODELS.split(","))
            self.assertEqual(len(set(data["selectors"])), 4)
            for product in data["selectors"]:
                self.assertTrue(any(fnmatch.fnmatchcase(product, pat) for pat in fmt.NATIVE_SELECTORS))
                self.assertEqual(product.split(".")[3], "V040" if label.endswith("040") else "V039")
                selectors.add(product)
            pairs.update((row["key"], row["stock_md5"]) for row in data["patches"] if row["kind"] == "odex")
        self.assertEqual(selectors, set(fmt.MULTI_VEHICLE_SELECTORS))
        self.assertEqual(len(pairs), 47)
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
        ax1 = usb.v040_profile(usb.fmt.OFFICIAL_PROFILES["ax1040"])
        nx4 = usb.v040_profile(usb.fmt.OFFICIAL_PROFILES["nx4040"])
        shared = {r["stock_rel"] for r in ax1["patches"] if r["kind"] in ("odex", "so")}
        self.assertEqual(len(shared), 12)
        for name in shared:
            self.assertEqual(ax1["stock"][name], nx4["stock"][name])
        profile = self.profile
        pins = json.loads((self.directory/"porter-pins.json").read_bytes())
        self.assertEqual(pins["profile_id"], usb.V040_ID)
        self.assertEqual(len(pins["files"]), 28)
        for row in profile["patches"]:
            if row["kind"] == "odex":
                self.assertEqual(row["output_sha256"],pins["reference_dex"][row["key"]]["output_sha256"])

    def test_phone_layout_with_legacy_resume_and_v040_status(self):
        """A public dg()V can coexist with V040 BTCM, handler owner and status getters."""
        from common import ToolEnv, default_cache_dir
        from tools.build import compile_java, jdk, ensure_wireless_host
        ensure_wireless_host()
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
        """Run the JVM selector on stock and Native-restored PhoneProjection signatures of all nine profiles."""
        env = os.environ
        if not all(env.get(k) for k in ("DANPUNG_CP_TEST_ARCHIVE", "DANPUNG_HISTORY_CHAIN_OUT", "DANPUNG_STOCK_DIR")):
            self.skipTest("Native ZIP, 대응 체인, 순정 PhoneProjection ODEX 필요")
        from tools.build import ensure_wireless_host
        ensure_wireless_host()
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
        # Only a Native ZIP carries the rules to replay. Anything else is a wrong candidate.
        self.assertEqual({k: v["sha256"] for k, v in package_stage["install_zips"].items()}, {"native": package_hash})
        self.assertEqual(package_stage["install_zip_sha256"], package_hash)
        members = usb.fmt.read_zip(usb.fmt.read_zip(package)["packages/danpung.zip"])
        self.assertEqual(usb.fmt.lp_table_rows(members, "danpung"), [])
        profiles = {key: usb.read_json(ROOT / "profiles" / pid / "profile.json")
                    for key, pid in usb.fmt.OFFICIAL_PROFILES.items()}
        app = "app/PhoneProjection.odex"
        # Bind the ARM replay to the same package, stock ODEX, edit rule and Java result before disassembly.
        from tests.core.candidate_artifacts import native_outputs
        restored_native = dict(native_outputs(archive, members, "PhoneProjection", chain_receipt=chain_receipt))
        self.assertEqual(set(restored_native), set(profiles))
        compiled = chain / "usbwifi-existing/compile"
        program = compiled / "program-only.jar"
        build = usb.read_json(compiled / "compile-receipt.json")
        self.assertEqual(usb.fmt.sha256(program.read_bytes()), build["program_jar_sha256"])
        prefix = "Lkr/danpung/usbexisting/"
        methods = {
            prefix + "DanpungPendingSwitch;": (
                "<clinit>()V", "ppMatches(Ljava/lang/ClassLoader;I)Z",
                "ppLayoutOf(Ljava/lang/ClassLoader;)I", "ppLayout(Ljava/lang/Object;)I",
                "ppEvidence(Ljava/lang/ClassLoader;I)I", "ppReport(II)V", "ppPlan(Ljava/lang/ClassLoader;)I",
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
                restored = restored_native[key]
                self.assertEqual(usb.fmt.sha256(restored), stages["porter-fp"]["verify_" + key]["apps"][
                    "PhoneProjection"]["rebuilt_dex_sha256"])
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

    def test_port_is_verified_by_dalvik_before_its_reference_pack(self):
        from unittest.mock import patch
        import build_neev040

        apps = usb.fmt.PORTER_APPS
        good = {"pass": True, "apps": {app: {"pass": True, "unresolved_fields": 0, "unresolved_methods": 0, "violations": []}
                                       for app in apps}}
        unresolved = {**good, "apps": {**good["apps"], apps[0]: dict(good["apps"][apps[0]], unresolved_methods=1)}}
        edited = {"Lcom/broadcom/bt/service/btcmservice/t;": {"handleMessage(Landroid/os/Message;)V"}}
        with tempfile.TemporaryDirectory() as tmp:
            for label, diff, report in (("good", edited, good), ("failed", edited, dict(good, **{"pass": False})),
                                        ("unresolved", edited, unresolved),
                                        ("bluetooth", {next(iter(edited)): set()}, good)):
                work = Path(tmp) / label
                (work / "dex").mkdir(parents=True)
                for app in apps:
                    (work / "dex" / f"{app}.dex").write_bytes(b"dex\n035\x00" + app.encode())
                with (
                    self.subTest(label),
                    patch.object(build_neev040.ps, "_diff_target_edited_methods", return_value=diff),
                    patch.object(build_neev040.dv, "verify_all_apps", return_value=report),
                    patch.object(build_neev040.ps, "build_reference_pack",
                                 return_value=(None, None, {}, {}, {"Bluetooth": 5})) as pack,
                    patch.object(build_neev040.ps, "build_porter_pins_doc", return_value={"schema": 1}),
                    patch.object(build_neev040, "fast_reference_rows", return_value={}),
                ):
                    def verify():
                        return build_neev040.verify_port(None, work / "stock", work, work / "cls", {"Iap2ServerApp": {}})
                    if label != "good":
                        with self.assertRaises(RuntimeError):
                            verify()
                        pack.assert_not_called()
                        self.assertFalse((work / "porter-pins.json").exists())
                        continue
                    result = verify()
                    pack.assert_called_once()
                    self.assertEqual(pack.call_args.kwargs["firmware"], "261103")
                    self.assertEqual(result["delta_classes"], {"Bluetooth": 5})
                    self.assertEqual(set(result["dalvik_verify"]), set(apps))
                    self.assertEqual(set(result["dex_sha256"]), set(apps))
                    self.assertEqual(json.loads((work / "porter-pins.json").read_bytes()),
                                     {"schema": 1, "profile_id": usb.V040_ID})
                    self.assertTrue((work / "dalvik-verify.json").is_file())


if os.name == "nt":  # 재현과 비교는 Windows 조립 단계에서만 돈다. Linux의 시험은 Java를 컴파일하지 않는다.
    class ReplayComparisonTest(unittest.TestCase):
        CLASS = """.class public La/{name};
.super Ljava/lang/Object;
.field public f:I
.method public static m(II)I
    .registers 4
    const/4 v0, 0x1
    add-int v0, v0, p0
    return v0
.end method
"""

        def test_every_changed_method_register_field_and_class_is_found(self):
            import common
            import porter_stage

            tools = common.ToolEnv(common.default_cache_dir())
            tools.require_java_dex_tools()
            base = {"A": self.CLASS.format(name="A"), "a": self.CLASS.format(name="a")}
            cases = {
                "same": (base, []),
                "line": ({**base, "a": base["a"].replace("    const/4", "    .line 7\n    const/4")}, []),
                "constant": ({**base, "a": base["a"].replace("0x1", "0x2")}, ["a/a.smali"]),
                "register": ({**base, "a": base["a"].replace("v0, v0, p0", "v0, v0, p1")}, ["a/a.smali"]),
                "field": ({**base, "A": base["A"].replace("f:I", "f:J")}, ["a/A.smali"]),
                "missing-class": ({"A": base["A"]}, ["a/a.smali"]),
                "added-class": ({**base, "b": self.CLASS.format(name="b")}, ["a/b.smali"]),
            }
            with tempfile.TemporaryDirectory() as tmp:
                work = common.ensure_case_sensitive_dir(Path(tmp))
                dex = {}
                for label, (classes, _) in cases.items():
                    folder = common.ensure_case_sensitive_dir(work / label)
                    for name, text in classes.items():
                        (folder / f"{name}.smali").write_text(text, encoding="utf-8", newline="\n")
                    dex[label] = work / f"{label}.dex"
                    common.smali_a(tools, folder, dex[label], work / f"{label}.log")
                found = porter_stage._diff_trees(tools, dex, dict.fromkeys(dex, dex["same"]), work)
                self.assertEqual(found, {label: expected for label, (_, expected) in cases.items()})

                # 이전 실행이 도구 캐시에 남긴 클래스는 소스의 지문이 같아도 쓰지 않는다. 여기서는 늘 같다고 답하는 가짜다.
                sources = [*sorted((ROOT / "toolchain/chain/porter/src/porter").glob("*.java")), ROOT / "toolchain/managed/Neev040Apps.java"]
                key = hashlib.sha256("".join(f"{path.name}:{hashlib.sha256(path.read_bytes()).hexdigest()}\n"
                                             for path in sources).encode()).hexdigest()[:16]
                left = work / "cache/neev040-apps-classes" / key
                fake = work / "fake/Neev040Apps.java"
                fake.parent.mkdir()
                fake.write_text("package porter; public class Neev040Apps { public static void main(String[] a) throws Exception {"
                                " java.nio.file.Files.write(java.nio.file.Paths.get(a[1]), \"{\\\"constant\\\": []}\".getBytes()); } }",
                                encoding="utf-8")
                left.mkdir(parents=True)
                subprocess.run([tools.java, "com.sun.tools.javac.Main", "-d", str(left), str(fake)], check=True)
                (left / ".compiled").write_bytes(b"ok\n")
                with patch.object(tools, "cache", work / "cache"):
                    found = porter_stage._diff_trees(tools, {"constant": dex["constant"]}, {"constant": dex["same"]}, work)
                self.assertEqual(found, {"constant": ["a/a.smali"]})
