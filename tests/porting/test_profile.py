"""프로필 조작은 합성 입력으로, 설치 패키지의 승인 및 DEX 지문은 실제 출시 입력으로 검증한다."""
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]


def identity(data):
    return {"size": len(data), "md5": hashlib.md5(data).hexdigest(),
            "sha256": hashlib.sha256(data).hexdigest()}


def synthetic_lib(note):
    # 코드가 없는 ARM ELF32 메타데이터에 테스트용 문자열을 붙인다.
    ident = b"\x7fELF\x01\x01\x01" + bytes(9)
    header = struct.pack("<16sHHIIIIIHHHHHH", ident, 3, 40, 1, 0, 0, 0,
                         0x05000000, 52, 32, 0, 40, 0, 0)
    return header + note


def synthetic_dex(note):
    return b"dex\n035\x00" + note


def literal_delta(before, after):
    # LPD1의 추가 데이터 한 구간. 외부 도구나 차종별 바이너리가 필요 없다.
    body = (struct.pack("<IiiiII", 1, 0, len(after), 0, 0, len(after)) + after)
    return (b"LPD1" + struct.pack("<I", len(before)) + hashlib.md5(before).digest()
            + struct.pack("<I", len(after)) + hashlib.md5(after).digest()
            + struct.pack("<II", 0, len(body)) + body)


def put(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


class VehicleProfileTest(unittest.TestCase):
    def test_stock_reference_labels_are_bound_to_original_inputs(self):
        sys.path.insert(0, str(ROOT / "tools"))
        self.addCleanup(sys.path.pop, 0)
        from package_format import OFFICIAL_PROFILES
        from stock_references import reference_source, DESTINATION, REFERENCE_FILES
        self.assertEqual(DESTINATION.read_text(encoding="utf-8"), reference_source())
        grouped = {}
        for profile in OFFICIAL_PROFILES.values():
            source = json.loads((ROOT / "profiles" / profile / "profile.json").read_bytes())
            self.assertEqual(len(REFERENCE_FILES), 13)
            for _, path in REFERENCE_FILES:
                entry = source["stock"][path.format(model=source["model"])]
                key = path, entry["md5"]
                self.assertEqual(grouped.setdefault(key, entry["sha256"]), entry["sha256"])

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.cli = self.root / "tools/vehicle_port.py"
        self.cli.parent.mkdir()
        shutil.copyfile(ROOT / "tools/vehicle_port.py", self.cli)
        self.stock = self.root / "inputs"
        self.ref = self.root / "profiles/hyundai/neev/kor/260902"
        self.fresh = self.root / "new"
        self.panel = synthetic_dex(b"panel")
        self.sound = synthetic_dex(b"sound")
        cfg = b"synthetic vehicle display option\n"
        self.stock_files = {"app/panel.odex": self.panel, "app/sound.odex": self.sound,
                            "onebin/sample_kr/featurexml.cfg": cfg}
        delta = literal_delta(self.panel, synthetic_dex(b"panel v2"))
        values = [
            {"kind": "odex", "key": "panel", "stock_rel": "app/panel.odex",
             "pkg_delta": "patches/panel.lpd", "delta_sha256": identity(delta)["sha256"],
             "out_md5": identity(synthetic_dex(b"panel v2"))["md5"]},
            {"kind": "odex", "key": "sound", "stock_rel": "app/sound.odex",
             "pkg_delta": "patches/sound.lpd", "delta_sha256": None, "out_md5": None},
            {"kind": "cfg", "key": "featurexml", "stock_rel": "onebin/sample_kr/featurexml.cfg",
             "pkg_delta": None, "delta_sha256": None, "out_md5": None}
        ]
        profile = {"model": "sample_kr", "reference": True, "patches": values,
                   "stock": {k: identity(v) for k, v in self.stock_files.items()}}
        put(self.ref / "profile.json", json.dumps(profile).encode())
        put(self.ref / "patches/panel.lpd", delta)
        for name, data in self.stock_files.items():
            put(self.stock / name, data)

    def call(self, *args, success=True):
        result = subprocess.run([sys.executable, str(self.cli), *map(str, args)], capture_output=True,
                                env={**os.environ, "PYTHONIOENCODING": "utf-8", "PYTHONDONTWRITEBYTECODE": "1"})
        self.assertEqual(result.returncode == 0, success, result.stderr.decode("utf-8", "replace"))

    def create(self):
        put(self.stock / "onebin/demo_kr/featurexml.cfg", self.stock_files["onebin/sample_kr/featurexml.cfg"])
        self.call("new", "--stock", self.stock, "--output", self.fresh, "--id", "sample/demo/kor/test",
                  "--name", "합성 계기판", "--model", "demo_kr",
                  "--product", "DEMO.KOR.DISPLAY1", "--target", "DEMO.KOR.DISPLAY1")
        return self.fresh / "profile.json"

    def test_reference_and_foreign_input(self):
        self.call("check", "--stock", self.stock)
        put(self.stock / "app/panel.odex", synthetic_dex(b"foreign"))
        self.call("check", "--stock", self.stock, success=False)
        profile = json.loads(self.create().read_text(encoding="utf-8"))
        self.assertEqual(profile["stock"]["app/panel.odex"], identity(synthetic_dex(b"foreign")))
        self.assertIn("onebin/demo_kr/featurexml.cfg", profile["stock"])
        self.assertIsNone(profile["patches"][0]["delta_sha256"])
        self.assertFalse(list(self.fresh.rglob("*.lpd")))

    def test_reuse_hold_and_bind(self):
        path = self.create()
        self.call("check", "--stock", self.stock, "--profile", path)
        profile = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual((self.fresh / "patches/panel.lpd").read_bytes(), (self.ref / "patches/panel.lpd").read_bytes())
        self.assertIsNone(profile["patches"][1]["out_md5"])
        self.assertFalse((self.fresh / "patches/sound.lpd").exists())
        updated = synthetic_dex(b"new sound")
        delta = self.root / "update.lpd"
        target = self.root / "result.dex"
        put(delta, literal_delta(self.sound, updated))
        bind = ("bind", "--key", "sound", "--profile", path, "--stock", self.stock, "--delta", delta, "--expected", target)
        put(target, synthetic_dex(b"wrong"))
        original = path.read_bytes()
        self.call(*bind, success=False)
        self.assertEqual(path.read_bytes(), original)
        put(target, updated)
        self.call(*bind)
        bound = json.loads(path.read_text(encoding="utf-8"))["patches"][1]
        self.assertEqual(bound["output_sha256"], identity(updated)["sha256"])
        self.assertEqual((self.fresh / bound["pkg_delta"]).read_bytes(), delta.read_bytes())

    def test_bind_concurrent_slots_idempotent_and_conflict(self):
        # #10: two concurrent binds to different slots both succeed, identical re-bind is idempotent,
        # and conflicting re-bind to an already-bound slot fails without corrupting profile.json.
        put(self.stock / "app/panel.odex", synthetic_dex(b"panel-foreign"))
        path = self.create()
        profile = json.loads(path.read_text(encoding="utf-8"))
        self.assertIsNone(profile["patches"][0]["delta_sha256"])
        self.assertIsNone(profile["patches"][1]["delta_sha256"])

        panel_out = synthetic_dex(b"panel-ported")
        sound_out = synthetic_dex(b"sound-ported")
        panel_delta = self.root / "panel.lpd"
        sound_delta = self.root / "sound.lpd"
        panel_target = self.root / "panel.dex"
        sound_target = self.root / "sound.dex"
        put(panel_delta, literal_delta(synthetic_dex(b"panel-foreign"), panel_out))
        put(sound_delta, literal_delta(self.sound, sound_out))
        put(panel_target, panel_out)
        put(sound_target, sound_out)

        env = {**os.environ, "PYTHONIOENCODING": "utf-8", "PYTHONDONTWRITEBYTECODE": "1"}
        p1 = subprocess.Popen(
            [sys.executable, str(self.cli), "bind", "--key", "panel", "--profile", str(path),
             "--stock", str(self.stock), "--delta", str(panel_delta), "--expected", str(panel_target)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env,
        )
        p2 = subprocess.Popen(
            [sys.executable, str(self.cli), "bind", "--key", "sound", "--profile", str(path),
             "--stock", str(self.stock), "--delta", str(sound_delta), "--expected", str(sound_target)],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env,
        )
        _, err1 = p1.communicate(timeout=30)
        _, err2 = p2.communicate(timeout=30)
        self.assertEqual(p1.returncode, 0, err1.decode("utf-8", "replace"))
        self.assertEqual(p2.returncode, 0, err2.decode("utf-8", "replace"))

        merged = json.loads(path.read_text(encoding="utf-8"))
        self.assertEqual(merged["patches"][0]["output_sha256"], identity(panel_out)["sha256"])
        self.assertEqual(merged["patches"][1]["output_sha256"], identity(sound_out)["sha256"])

        # Identical repeat bind is idempotent.
        self.call("bind", "--key", "sound", "--profile", path, "--stock", self.stock,
                  "--delta", sound_delta, "--expected", sound_target, success=True)
        before_conflict = path.read_bytes()

        # Conflicting repeat bind on already-bound slot fails with 0 changes.
        alt_sound_out = synthetic_dex(b"sound-ported-v2")
        alt_sound_delta = self.root / "sound-v2.lpd"
        alt_sound_target = self.root / "sound-v2.dex"
        put(alt_sound_delta, literal_delta(self.sound, alt_sound_out))
        put(alt_sound_target, alt_sound_out)
        self.call("bind", "--key", "sound", "--profile", path, "--stock", self.stock,
                  "--delta", alt_sound_delta, "--expected", alt_sound_target, success=False)
        self.assertEqual(path.read_bytes(), before_conflict)


class PortedPackageBuildTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        for directory in (str(ROOT), str(ROOT / "tools")):
            if directory not in sys.path:
                sys.path.insert(0, directory)
        from tests.porting.test_d_native_contract import vault
        cls.vault = vault()

    def stock_dirs(self, profile_id):
        relative = Path("stock") / profile_id / "system"
        mirror = Path.home() / ".cache/danpung/wsl-workspace" / self.vault.name
        return self.vault / relative, mirror / relative

    def genuine_stock(self, model="neev"):
        stock, _ = self.stock_dirs(f"hyundai/{model}/kor/260902")
        if not stock.is_dir():
            self.skipTest(f"{model} V039 순정 보관소가 필요한 패키지 통합 검사")
        return stock

    def assert_outer_sources(self, outer):
        """0.9.7-r3: 외부 설치 ZIP은 source/ 없이 3개 항목만 담고 BUILD_RECEIPT.json에 outer_sources=0을 기록한다."""
        import package_format as fmt

        fmt.verify_no_outer_sources(outer)
        self.assertEqual(set(outer), fmt.OUTER_INSTALL_MEMBERS)
        receipt = json.loads(outer["BUILD_RECEIPT.json"])
        self.assertEqual(receipt["outer_sources"], 0)
        self.assertIn("Danpung public repository", receipt["source_repository"])

    def assert_d_runtime(self, outer, pins=None):
        import package_format as fmt

        receipt = json.loads(outer["BUILD_RECEIPT.json"])
        self.assertEqual(receipt["wave"], "1.0.2-r7")
        self.assertEqual(receipt["label"], fmt.LABEL)
        from cp_history_check import checkout_commit
        self.assertEqual(receipt["commit"], checkout_commit())
        if pins is None:
            pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
        manager = json.loads((ROOT / "toolchain/manager/release.json").read_bytes())
        self.assertEqual((manager["versionCode"], manager["versionName"]), (75, "1.0.2-r7"))
        with zipfile.ZipFile(io.BytesIO(outer["packages/danpung.zip"])) as inner:
            self.assertEqual(fmt.sha256(inner.read("dp-manager/DanpungManager.apk")), manager["apk_sha256"])
            build = inner.read("BUILD").decode("ascii")
            # post.sh는 첫 줄 첫 단어를 읽어 개발자 설정의 build=와 대조한다.
            self.assertEqual(build.splitlines()[0].split()[0], fmt.LABEL)
            self.assertIn("wave=1.0.2-r7", build.split())
            if receipt["commit"]:
                for key in ("commit", "product_commit", "test_commit"):
                    self.assertEqual(build.split().count(f"{key}={receipt[key]}"), 1)
            self.assertEqual((inner.getinfo("bin/DCore").external_attr >> 16) & 0o777, 0o755)
            self.assertEqual(fmt.sha256(inner.read("bin/DCore")), pins["d-native/bin/DCore"])
            sections, _ = fmt.parse_ini_strict(inner.read("NEMESIS.data").decode("utf-8"))
            self.assertNotIn("bin/DCore", [section.get("tool") for section in sections.values()])
            sources = [n for n in inner.namelist() if n.startswith("files/lib/")]
            file_sections = {name for name in sections if name.startswith("file.")}
            self.assertEqual(file_sections, {f"file.{i}" for i in range(1, 9)})
            self.assertEqual({s for s in sections if s.startswith("service.")}, {f"service.{i}" for i in range(4)})
            self.assertEqual(sections["service.3"], {
                "name": "dp-climate", "kind": "sh", "uid": "root", "mode": "restart",
                "path": "dp-manager/climate.sh", "exec": "dp-manager/climate.sh",
            })
            self.assertEqual(inner.read("dp-manager/climate.sh"),
                             (ROOT / "packaging/runtime/dp-manager/climate.sh").read_bytes())
            farm_rows = inner.read("dp-manager/livepatch-targets.txt").decode("utf-8").splitlines()
            self.assertEqual(len(sources), 4)
            for i, name in enumerate(("libDLanes.so", "libDCarPlay.so", "libDAA.so", "libDWireless.so"), 5):
                section = sections[f"file.{i}"]
                source = section["source"]
                data = inner.read(source)
                self.assertEqual(source, fmt.d_lib_member(fmt.LABEL, name, data))
                self.assertEqual(fmt.sha256(data), pins["d-native/" + name])
                self.assertEqual((inner.getinfo(source).external_attr >> 16) & 0o777, 0o644)
                target = "/system/lib/" + name
                self.assertEqual(section, {"source": source, "target": target})
                self.assertEqual(farm_rows.count(f"farmed {target} {fmt.md5(data)}"), 1)

    def assert_base_patch_contract(self, members, *, dex_engine="dex"):
        import package_format as fmt

        sections, _ = fmt.parse_ini_strict(members["NEMESIS.data"].decode("utf-8"))
        native = {1: ("libautoreceiver_infobank.so", "aa-receiver"),
                  2: ("libiap2session.so", "iap2-session"),
                  3: ("libCarPlayCore.so", "carplay-core"),
                  4: ("libCarPlayAudio.so", "carplay-audio-formats"),
                  13: ("libCarPlayUtils.so", "carplay-utils-converter")}
        self.assertEqual({k for k in sections if k.startswith("patch.")},
                         {f"patch.{i}" for i in range(1, 14)})
        for index, (library, feature) in native.items():
            row = sections[f"patch.{index}"]
            self.assertEqual(row["target"], "/system/lib/" + library)
            self.assertEqual(row["engine"], "exec")
            self.assertEqual(row["tool"], "bin/lp-native-porter")
            self.assertEqual(row["args"], f"fragment {feature}")
            prefix = f"files/native-porter/{feature}/"
            self.assertIn(prefix + "fragment.fp", members)
            # C-06: corresponding sources ship on the outer USB source/ tree, never in the inner package.
            self.assertFalse([name for name in members if name.startswith(prefix)
                              and name.rsplit("/", 1)[-1] not in fmt.NATIVE_RUNTIME_NAMES],
                             f"{feature} 대응 소스가 내부 패키지에 남아 있음")
        if dex_engine == "exec":
            for index, app in enumerate(fmt.PORTER_APPS, 5):
                self.assertEqual(sections[f"patch.{index}"]["engine"], "exec")
                self.assertEqual(sections[f"patch.{index}"]["tool"], "bin/lp-danpung")
                self.assertEqual(sections[f"patch.{index}"]["args"], f"odex {app}")
            self.assertEqual(sum(k.startswith("files/porter/") for k in members), 0)
            lpds = sorted(k for k in members if k.endswith(".lpd"))
            self.assertEqual(len(lpds), 47)
            self.assertTrue(all(k.startswith("patches/") and any(k.startswith(f"patches/{app}.") for app in fmt.PORTER_APPS) for k in lpds))
        else:
            for index, app in enumerate(fmt.PORTER_APPS, 5):
                self.assertEqual(sections[f"patch.{index}"]["engine"], "dex")
                self.assertEqual(sections[f"patch.{index}"]["app"], app)
                self.assertEqual(sections[f"patch.{index}"]["pack"], "files/porter")
            self.assertEqual([k for k in members if k.endswith(".lpd")], [])
            if fmt.PORTER_PACK_INDEX in members:
                self.assertEqual(members[fmt.PORTER_PACK_INDEX], fmt.porter_pack_index(members))
                for folder in fmt.PORTER_PACK_DIRS:
                    self.assertEqual(sum(k.startswith(folder + "/") for k in members), 28)
                self.assertFalse(any(k.startswith("files/porter/") for k in members))
            else:
                self.assertEqual(sum(k.startswith("files/porter/") for k in members), 28)
        self.assertEqual(sections["patch.12"]["tool"], "bin/lp-danpung")
        self.assertTrue(sections["patch.12"]["args"].startswith("cfg "))
        self.assertEqual(sorted(k for k in sections if k.startswith("file.")),
                         [f"file.{i}" for i in range(1, 9)])
        self.assertEqual([sections[f"file.{i}"]["target"] for i in (5, 6, 7, 8)],
                         ["/system/lib/" + name for name in fmt.ACTIVE_D_LIBS])

    def test_w4a_shipped_settings(self):
        import package_format as fmt

        runtime = ROOT / "packaging/runtime"
        parser_path = runtime / "dp-manager/settings.sh"
        self.assertFalse(parser_path.exists())
        preun = (runtime / "scripts/preun.sh").read_bytes()
        defaults = (runtime / "files/settings-default.conf").read_bytes()
        contract = fmt.settings_contract(None, preun, defaults)
        self.assertEqual((len(contract["public_defaults"]), len(contract["retired_properties"]),
                          len(contract["cleanup_properties"])), (24, 22, 53))
        self.assertIsNone(contract["parser_sha256"])
        flags = contract["internal_flags"]
        self.assertEqual(flags["cp_stability"]["property"], "persist.danpung.cp.stab")
        self.assertEqual(flags["cp_theme"]["property"], "persist.danpung.cp.theme")
        self.assertEqual({k: v["value"] for k, v in flags.items()}, {
            "cp_climate": "on", "cp_theme": "on", "cp_keepbt": "off",
            "cp_stability": "on", "aa_version": "6.1", "aa_climate": "on"})
        self.assertTrue(flags.keys().isdisjoint(contract["public_defaults"]))
        self.assertTrue({f["property"] for f in flags.values()} <= set(contract["cleanup_properties"]))
        self.assertEqual(contract["public_defaults"]["cp_scale"], "100")
        self.assertEqual(contract["public_defaults"]["cp_dock"], "auto")
        self.assertEqual(contract["public_defaults"]["cp_fps"], "60")
        self.assertEqual(contract["public_defaults"]["cp_nav_db"], "0")
        self.assertNotIn("cp_vehicle", contract["public_defaults"])
        self.assertEqual(contract["retired_properties"]["cp_vehicle"], "persist.danpung.cp.vehicle")
        self.assertIn("detail_log", contract["retired_properties"])
        self.assertNotIn("detail_log", contract["public_defaults"])
        with self.assertRaises(SystemExit):
            fmt.settings_contract(None, preun, defaults + b"cp_theme=on\n")
        with self.assertRaises(SystemExit):
            fmt.settings_contract(None, b"#!/system/bin/sh\nexit 0\n", defaults)

    def test_non_reference_package_usb_stamps_pre_and_common_verified(self):
        import package_format as fmt
        import package_usb
        import vehicle_port
        from tests.porting.test_neev_fast_test import _stage_d_native_if_missing

        # This test assembles the current recipe against verified stock in a temporary port.
        # Keep release files unchanged and carry the reviewed development pin into the fixture.
        base = fmt.verification_profile(json.loads(vehicle_port.REFERENCE.read_bytes()),
                                        linux_verify=True, strict=False)
        model = base["model"]
        selectors = [base["stock_product"], base["target_product"]]
        with tempfile.TemporaryDirectory() as td:
            prof_dir = Path(td)
            d_native_dir, patched_read_json = _stage_d_native_if_missing(prof_dir)
            profile = dict(base, id="test/neev/kor/260902", reference=False,
                           selectors=selectors)
            profile_path = prof_dir / "profile.json"
            profile_path.write_bytes(vehicle_port.dump(profile))
            if shutil.which("qemu-arm-static") is None and os.name == "nt":
                self.skipTest("Windows 호스트에는 qemu-arm-static이 없어 package_usb 네이티브 검증은 WSL에서 실행합니다")
            if patched_read_json is not None:
                from unittest.mock import patch
                with patch.object(package_usb, "read_json", side_effect=patched_read_json):
                    built = package_usb.build(profile_path, self.genuine_stock(), d_native_dir=d_native_dir)
            else:
                built = package_usb.build(profile_path, self.genuine_stock())
            outer = fmt.read_zip(built[f"Danpung_{fmt.VERSION}_Install.zip"])
            inner = fmt.read_zip(outer["packages/danpung.zip"])
            self.assert_base_patch_contract(inner)
            self.assertIn(b"version=1.3\n", inner["NEMESIS.data"])
            self.assertIn(b"usb-handler@>=1.17.2", inner["NEMESIS.data"])
            lp_bin = inner["bin/lp-danpung"]
            self.assertIn(f"build={fmt.LABEL}\n".encode("ascii"), lp_bin)
            # V2: the slot only names the table; the 7 per-app porter digests fold into one porter-pack header.
            dex = fmt.lp_table(inner, "danpung")
            self.assertEqual(dex["rows"], [])
            self.assertEqual(dex["porter_pack"], fmt.porter_pack_digest(
                {app: fmt.porter_app_digest(inner, app) for app in fmt.PORTER_APPS}))
            self.assertNotIn(b"porter|", lp_bin)

            self.assertNotIn("dp-manager/common.sh", inner)
            self.assertNotIn("dp-manager/settings.sh", inner)
            self.assertEqual(inner["scripts/pre.sh"], (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes())
            self.assertEqual(inner["scripts/preun.sh"], (ROOT / "packaging/runtime/scripts/preun.sh").read_bytes())
            desc_text = inner["NEMESIS.data"].decode("utf-8")
            self.assertIn(f"os={','.join(selectors)}\n", desc_text)
            self.assertIn(f"models={model}\n", desc_text)
            self.assertNotIn("AX1.KOR.0000.V039.001.260902", desc_text)
            self.assertNotIn("ECOHMC.KOR.0000.V039.001.260902", desc_text)

            meta = fmt.validate_nemesis_meta(inner["NEMESIS.data"], inner)
            fmt.check_livepatch_scripts(inner, meta["hooks"])
            contract = fmt.settings_contract(
                None,
                inner["scripts/preun.sh"],
                inner["files/settings-default.conf"],
            )
            self.assertEqual(contract["cleanup_property_count"], 53)

    def test_check_livepatch_scripts_hardened_patterns(self):
        import package_format as fmt

        bad_cases = (
            "#!/system/bin/sh\nmount -o rw,remount /system\n",
            "#!/system/bin/sh\necho x > \"/system/foo\"\n",
            "#!/system/bin/sh\ncp a '/system/b'\n",
            "#!/system/bin/sh\nif sed -n p /proc/uptime; then :; fi\n",
            "#!/system/bin/sh\nx=`awk '{print $1}' /proc/uptime`\n",
            "#!/system/bin/sh\nx=\"$(/system/bin/sed s/a/b/)\"\n",
            "#!/system/bin/sh\n! head /proc/uptime\n",
            "#!/system/bin/sh\n{ wc /proc/uptime; }\n",
        )
        for sample in bad_cases:
            with self.subTest(sample=sample):
                with self.assertRaises(SystemExit):
                    fmt.check_livepatch_scripts({"test.sh": sample.encode("utf-8")}, ["test.sh"])

        ok_script = '#!/system/bin/sh\nprint -r -- "no (printf or sed or awk) here"\nexit 0\n'
        self.assertEqual(
            fmt.check_livepatch_scripts({"ok.sh": ok_script.encode("utf-8")}, ["ok.sh"]),
            ["ok.sh"],
        )

    def test_held_delta_policy_and_external_profile_override(self):
        from unittest import mock
        import package_format as fmt
        import package_usb
        import vehicle_port

        with self.assertRaisesRegex(ValueError, "공개 저장소 밖"):
            package_usb.build(vehicle_port.REFERENCE, None, allow_held_delta=True)

        # 구형 미수리 결함 iAP2 해시만 HELD_DELTAS에서 차단하고, 수리 완료된 eb6b3ad4...는 허용해야 한다.
        old_buggy_hash = "a3e880b064627b9b31656a9a0daa8829c80e3be04880103ce8adc50bf60eb5b3"
        repaired_hash = "eb6b3ad46ff98858c090ad7f603bb23bf79fad131c1d726ca463748bd21d6c99"
        self.assertEqual(vehicle_port.HELD_DELTAS, frozenset({old_buggy_hash}))
        self.assertNotIn(repaired_hash, vehicle_port.HELD_DELTAS)
        fake_hash = mock.Mock()
        fake_hash.hexdigest.return_value = old_buggy_hash
        with mock.patch.object(vehicle_port.hashlib, "sha256", return_value=fake_hash):
            with self.assertRaisesRegex(ValueError, "구형 미수리 iAP2 결함 델타"):
                vehicle_port.require_reviewed_delta(b"dummy")
        fake_ok = mock.Mock()
        fake_ok.hexdigest.return_value = repaired_hash
        with mock.patch.object(vehicle_port.hashlib, "sha256", return_value=fake_ok):
            self.assertEqual(vehicle_port.require_reviewed_delta(b"dummy"), repaired_hash)

        pins_doc = json.loads((vehicle_port.REFERENCE.parent / "porter-pins.json").read_bytes())
        if pins_doc.get("package_version") != fmt.PACKAGE_VERSION:
            self.skipTest(f"porter-pins.json({pins_doc.get('package_version')})이 {fmt.PACKAGE_VERSION} 통합 리빌드 이후 갱신됩니다")

        # 과거 델타 허용 스위치도 r5 조각을 구형 델타로 대체할 수 없다.
        with tempfile.TemporaryDirectory() as td:
            profile_path = Path(td) / "profile.json"
            profile_path.write_bytes(vehicle_port.REFERENCE.read_bytes())
            obsolete = profile_path.parent / "patches/libiap2session.tbt.lpd"
            put(obsolete, b"unreviewed native delta")
            for option in (False, True):
                built = package_usb.build(profile_path, self.genuine_stock(), allow_held_delta=option)
                outer = fmt.read_zip(built[f"Danpung_{fmt.VERSION}_Universal_Install.zip"])
                self.assert_base_patch_contract(fmt.read_zip(outer["packages/danpung.zip"]))

    def test_external_reference_requires_real_stock_and_qualifies_all_five_outputs(self):
        import package_format as fmt
        import package_usb
        import vehicle_port

        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            profile_path = work / "profile.json"
            profile_path.write_bytes(vehicle_port.REFERENCE.read_bytes())
            with self.assertRaisesRegex(ValueError, "--stock"):
                package_usb.build(profile_path, None)
            stock = self.genuine_stock()
            baseline = fmt.verification_profile(json.loads(profile_path.read_bytes()),
                                                linux_verify=True, strict=False)
            pending = json.loads(profile_path.read_bytes())
            pending["reference"] = False
            for row in pending["patches"]:
                if row["kind"] == "so":
                    row.update(out_md5=None, output_sha256=None)
            profile_path.write_bytes(vehicle_port.dump(pending))
            cli = [sys.executable, "-I", "-B", str(ROOT / "tools/vehicle_port.py")]
            sub_env = {**os.environ, "PYTHONIOENCODING": "utf-8", "PYTHONDONTWRITEBYTECODE": "1"}
            original = stock / "lib/libiap2session.so"
            old = work / "legacy.lpd"
            old.write_bytes(literal_delta(original.read_bytes(), original.read_bytes()))
            rejected = subprocess.run([*cli, "bind", "--key", original.name, "--profile", profile_path,
                                       "--stock", stock, "--delta", old, "--expected", original],
                                      capture_output=True, encoding="utf-8", errors="replace", env=sub_env)
            self.assertNotEqual(rejected.returncode, 0)
            self.assertIn("qualify-native", rejected.stderr)
            self.assertEqual(profile_path.read_bytes(), vehicle_port.dump(pending))
            if shutil.which("qemu-arm-static") is None and os.name == "nt":
                self.skipTest("Windows 호스트에는 qemu-arm-static이 없어 qualify-native 단계는 WSL에서 실행합니다")
            qualified = subprocess.run([*cli, "qualify-native", "--profile", profile_path, "--stock", stock],
                                       capture_output=True, encoding="utf-8", errors="replace", env=sub_env, timeout=120)
            self.assertEqual(qualified.returncode, 0, qualified.stderr)
            for before, after in zip(baseline["patches"], json.loads(profile_path.read_bytes())["patches"]):
                if before["kind"] == "so":
                    for field in ("native_recipe", "out_md5", "output_sha256"):
                        self.assertEqual(after[field], before[field])
                    self.assertIsNone(after["pkg_delta"])
                    self.assertIsNone(after["delta_sha256"])
            # 같은 OEM 상품명을 서술해도 합성 ELF나 앞서 승인된 파일의 지문에 의존할 수 없다.
            forged = json.loads(profile_path.read_bytes())
            forged_stock = work / "forged"
            for rel in forged["stock"]:
                data = (stock / rel).read_bytes()
                if rel == "lib/libiap2session.so":
                    data = synthetic_lib(b"not a qualified V039 image")
                    forged["stock"][rel] = identity(data)
                    for row in forged["patches"]:
                        if row["stock_rel"] == rel:
                            row["stock_md5"] = forged["stock"][rel]["md5"]
                put(forged_stock / rel, data)
            profile_path.write_bytes(vehicle_port.dump(forged))
            with self.assertRaises(ValueError):
                package_usb.build(profile_path, forged_stock)

    def test_external_reference_preserves_bundled_selectors(self):
        import package_format as fmt
        import package_usb
        import vehicle_port

        stock = self.genuine_stock()
        with tempfile.TemporaryDirectory() as td:
            profile_path = Path(td) / "profile.json"
            profile = fmt.verification_profile(json.loads(vehicle_port.REFERENCE.read_bytes()),
                                               linux_verify=True, strict=False)
            profile_path.write_bytes(vehicle_port.dump(dict(profile, reference=False)))
            pins_doc = json.loads((vehicle_port.REFERENCE.parent / "porter-pins.json").read_bytes())
            if pins_doc.get("package_version") != fmt.PACKAGE_VERSION:
                self.skipTest(f"porter-pins.json({pins_doc.get('package_version')})이 {fmt.PACKAGE_VERSION} 통합 리빌드 이후 갱신됩니다")
            inner_zip = package_usb.build(profile_path, stock)[f"Danpung_{fmt.VERSION}_Universal_Install.zip"]
            members = fmt.read_zip(fmt.read_zip(inner_zip)["packages/danpung.zip"])
            self.assertEqual(members["scripts/pre.sh"], (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes())
            desc = members["NEMESIS.data"].decode("utf-8")
            self.assertIn(f"models={fmt.UNIVERSAL_MODELS}\n", desc)
            for selector in fmt.UNIVERSAL_SELECTORS:
                self.assertIn(selector, desc)
            targets = members["dp-manager/livepatch-targets.txt"].decode().splitlines()
            prefix = "mounted /system/lib/libautoreceiver_infobank.so assembly:"
            line = next(row for row in targets if row.startswith(prefix))
            pairs = line[len(prefix):].split(",")
            self.assertEqual(len(pairs), 4)
            for pid in fmt.MULTI_VEHICLE_PROFILE_IDS:
                known = json.loads((ROOT / "profiles" / pid / "profile.json").read_bytes())
                aa = next(row for row in known["patches"] if row["native_recipe"] == "aa-receiver")
                self.assertIn(aa["stock_md5"] + ":" + aa["out_md5"], pairs)
            self.assert_base_patch_contract(members)

    def test_porter_fp_zip_rejects_oem_opcodes_and_binaries(self):
        import package_format as fmt

        bad_archives = (
            ("opcode-invoke", {"com/oem/A.smali": b".class public Lcom/oem/A;\n.method public f()V\n    invoke-virtual {p0}, Ljava/lang/Object;->toString()Ljava/lang/String;\n.end method\n"}),
            ("directive-registers", {"com/oem/A.smali": b".class public Lcom/oem/A;\n.method public f()V\n    .registers 2\n.end method\n"}),
            ("opcode-const-string", {"com/oem/A.smali": b".class public Lcom/oem/A;\n.method public f()V\n    const-string v0, \"leaked\"\n.end method\n"}),
            ("non-smali-dex", {"classes.dex": b"dex\n035\x00dummy"}),
            ("elf-disguised-smali", {"com/oem/A.smali": b"\x7fELF\x01\x01\x01"}),
            ("crlf-smali", {"com/oem/A.smali": b".class public Lcom/oem/A;\r\n.super Ljava/lang/Object;\r\n"}),
        )
        for label, members in bad_archives:
            with self.subTest(case=label):
                archive = fmt.make_zip(members)
                with self.assertRaises(SystemExit):
                    fmt.validate_porter_fp_zip(archive, f"files/porter/fp/{label}.zip")

        good = fmt.make_zip({
            "com/oem/A.smali": (
                ".class public Lcom/oem/A;\n"
                ".super Ljava/lang/Object;\n"
                ".field private static final TAG:Ljava/lang/String; = h0123456789abcdef\n"
                ".method public f()V\n"
                "    hfedcba9876543210\n"
                "    Ljava/lang/Object;->toString()Ljava/lang/String; 0x7f010002\n"
                ".end method\n"
            ).encode("utf-8")
        })
        audit = fmt.validate_porter_fp_zip(good, "files/porter/fp/good.zip")
        self.assertEqual(audit["classes"], 1)
        self.assertGreaterEqual(audit["lines"], 6)

    def test_ceev_public_profile_and_captured_inputs(self):
        import vehicle_port
        profile_id = "hyundai/ceev/kor/260902"
        profile = json.loads((ROOT / "profiles" / profile_id / "profile.json").read_bytes())
        self.assertEqual(profile["model"], "ceev_kr")
        self.assertEqual(profile["selectors"], [
            f"{model}.KOR.{revision}.V039.001.260902"
            for model in ("CEEV", "ECOHMCSE") for revision in ("0000", "S5W_M")])
        self.assertEqual(len(profile["stock"]), 22)
        self.assertIn("onebin/ceev_kr/featurexml.cfg", profile["stock"])
        native = [row for row in profile["patches"] if row["kind"] == "so"]
        self.assertEqual(len(native), 5)
        for row in native:
            self.assertEqual(len(row["output_sha256"]), 64)
            self.assertIsNone(row["pkg_delta"])
        stock, _ = self.stock_dirs(profile_id)
        if stock.is_dir():
            vehicle_port.check_stock(profile, stock)

    def test_vehicle_dex_output_fingerprints(self):
        chain = os.environ.get("DANPUNG_HISTORY_CHAIN_OUT")
        for model in ("ax1", "nx4", "ceev"):
            path = ROOT / "profiles/hyundai" / model / "kor/260902/profile.json"
            rows = [r for r in json.loads(path.read_bytes())["patches"] if r["kind"] == "odex"]
            self.assertEqual([r["index"] for r in rows], list(range(5, 12)))
            for row in rows:
                with self.subTest(model=model, app=row["key"]):
                    self.assertRegex(row["out_md5"], r"^[0-9a-f]{32}$")
                    self.assertRegex(row["output_sha256"], r"^[0-9a-f]{64}$")
                    if chain and (Path(chain) / "porter-fp").is_dir():
                        dex = Path(chain) / "porter-fp" / ("verify-" + model) / (row["key"] + ".rebuilt.dex")
                        restored = identity(dex.read_bytes())
                        self.assertEqual(row["out_md5"], restored["md5"])
                        self.assertEqual(row["output_sha256"], restored["sha256"])

    def test_ax1_public_profile_schema_and_optional_stock_check(self):
        import vehicle_port

        ax1_path = ROOT / "profiles/hyundai/ax1/kor/260902/profile.json"
        raw = ax1_path.read_bytes()
        self.assertFalse(raw.startswith(b"\xef\xbb\xbf"))
        self.assertNotIn(b"\r", raw)
        ax1 = json.loads(raw.decode("utf-8"))
        neev = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/profile.json").read_text(encoding="utf-8"))

        self.assertEqual(ax1["id"], "hyundai/ax1/kor/260902")
        self.assertEqual(ax1["model"], "ax1_kr")
        self.assertFalse(ax1["reference"])
        self.assertEqual(ax1["selectors"], [
            "AX1.KOR.0000.V039.001.260902",
            "AX1.KOR.S5W_M.V039.001.260902",
            "HYUNDAI.KOR.0000.V039.001.260902",
            "HYUNDAI.KOR.S5W_M.V039.001.260902",
        ])
        self.assertEqual(len(ax1["stock"]), 22)
        self.assertIn("onebin/ax1_kr/featurexml.cfg", ax1["stock"])
        self.assertEqual(len(ax1["patches"]), 13)

        for row, ref_row in zip(ax1["patches"], neev["patches"]):
            for field in ("index", "kind", "key", "target", "stop", "optional"):
                self.assertEqual(row[field], ref_row[field])
            if row["target"].endswith(".so"):
                self.assertIsNone(row.get("pkg_delta"))
                self.assertIsNone(row.get("delta_sha256"))
                self.assertRegex(row["out_md5"], r"^[0-9a-f]{32}$")
                self.assertEqual(row["out_md5"], ref_row["out_md5"])
                if row["key"] == "libiap2session.so":
                    version = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/porter-pins.json").read_bytes())
                    # 공개 프로필과 개발 조립본의 해당 버전별 출력 한 개만 허용한다.
                    expected = json.loads((ROOT / "tests/fixtures/iap2_outputs.json").read_bytes())
                    self.assertEqual(row["output_sha256"], expected[version["package_version"]]["sha256"])
                    self.assertEqual(row["output_sha256"], ref_row["output_sha256"])
            elif row["kind"] == "odex":
                self.assertIsNone(row["pkg_delta"])
                self.assertIsNone(row["delta_sha256"])
                self.assertRegex(row["out_md5"], r"^[0-9a-f]{32}$")
                self.assertRegex(row["output_sha256"], r"^[0-9a-f]{64}$")
                self.assertEqual(row["stock_md5"], ax1["stock"][row["stock_rel"]]["md5"])
            elif row["kind"] == "cfg":
                self.assertEqual(row["stock_rel"], "onebin/ax1_kr/featurexml.cfg")
                self.assertIsNotNone(row["out_md5"])

        for cand in self.stock_dirs("hyundai/ax1/kor/260902"):
            if (cand / "onebin/ax1_kr/featurexml.cfg").is_file():
                vehicle_port.check_stock(ax1, cand)
                break

    def test_ax1_stock_build_admits_all_five_features(self):
        import package_format as fmt
        import package_usb
        import vehicle_port

        pins_doc = json.loads((vehicle_port.REFERENCE.parent / "porter-pins.json").read_bytes())
        if pins_doc.get("package_version") != fmt.PACKAGE_VERSION:
            self.skipTest(f"porter-pins.json({pins_doc.get('package_version')})이 {fmt.PACKAGE_VERSION} 통합 리빌드 이후 갱신됩니다")
        profile = ROOT / "profiles/hyundai/ax1/kor/260902/profile.json"
        install = package_usb.build(profile, self.genuine_stock("ax1"))[f"Danpung_{fmt.VERSION}_Universal_Install.zip"]
        members = fmt.read_zip(fmt.read_zip(install)["packages/danpung.zip"])
        self.assert_base_patch_contract(members)

    def test_porter_multi_package_bidirectional_chaining(self):
        chain_dir = str(ROOT / "toolchain/chain")
        if chain_dir not in sys.path:
            sys.path.insert(0, chain_dir)
        from common import ToolEnv, default_cache_dir, dex_classes, java_base_opts, run_cmd
        import dalvik_verify as dv
        import package_format as fmt
        import porter_stage as ps

        tools = ToolEnv(default_cache_dir())
        if not tools.java or not tools.smali_cp:
            self.skipTest("JDK 17 or smali/baksmali classpath unavailable on host")

        stock_dir = None
        for cand in (
            Path(os.environ.get("DANPUNG_STOCK_DIR", "")),
            *self.stock_dirs("hyundai/neev/kor/260902"),
        ):
            if (cand / "app/Iap2ServerApp.odex").is_file() and (cand / "framework/core.odex").is_file():
                stock_dir = cand
                break
        if stock_dir is None:
            self.skipTest("V039 stock directory unavailable on host")

        app = "Iap2ServerApp"
        fw_dir = stock_dir / "framework"
        app_dir = stock_dir / "app"

        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            porter_cls = ps.compile_porter(tools, tmp / "porter-build")
            cp = os.pathsep.join((str(porter_cls), tools.smali_cp))

            stock_smali = tmp / "stock-smali"
            run_cmd([
                tools.java, *java_base_opts(), "-Xmx1536m", "-cp", cp, "porter.Main", "deodex",
                app_dir / f"{app}.odex", stock_smali, fw_dir, app_dir,
            ])

            # Pick two distinct existing non-abstract stock methods to patch independently.
            candidates = []
            for p in sorted(stock_smali.rglob("*.smali")):
                txt = p.read_text(encoding="utf-8")
                if "    return-void\n.end method" in txt:
                    candidates.append(p.relative_to(stock_smali))
                if len(candidates) >= 2:
                    break
            self.assertEqual(len(candidates), 2, "Need two distinct stock smali classes for chaining test")

            def build_fp_pack(name: str, rel_cls: Path, new_cls_rel: str, new_cls_desc: str) -> Path:
                u_dir = tmp / f"u-{name}"
                pack_dir = tmp / f"pack-{name}"
                shutil.copytree(stock_smali, u_dir / "ref/stock" / f"{app}_smali")
                patched_dir = u_dir / "ref/patched" / f"{app}_smali"
                shutil.copytree(stock_smali, patched_dir)

                # Patch 1: inject a harmless nop before return-void in one stock method
                target_file = patched_dir / rel_cls
                orig = target_file.read_text(encoding="utf-8")
                patched = orig.replace("    return-void\n.end method", "    nop\n\n    return-void\n.end method", 1)
                self.assertNotEqual(orig, patched)
                target_file.write_text(patched, encoding="utf-8", newline="\n")

                # Patch 2: add a package-unique helper class
                new_file = patched_dir / new_cls_rel
                new_file.parent.mkdir(parents=True, exist_ok=True)
                new_file.write_text(
                    f".class public {new_cls_desc}\n"
                    ".super Ljava/lang/Object;\n"
                    ".method public constructor <init>()V\n"
                    "    .registers 1\n"
                    "    invoke-direct {p0}, Ljava/lang/Object;-><init>()V\n"
                    "    return-void\n"
                    ".end method\n",
                    encoding="utf-8",
                    newline="\n",
                )

                run_cmd([
                    tools.java, *java_base_opts(), "-Xmx1536m", "-cp", cp, "porter.Main", "pack", "--fp",
                    u_dir, pack_dir, app_dir, app,
                ])
                ps.normalize_and_audit_fp_zip(pack_dir / "fp" / f"{app}.zip")
                return pack_dir

            pack_a = build_fp_pack("danpung-sim", candidates[0], "kr/danpung/ChainSmokeA.smali", "Lkr/danpung/ChainSmokeA;")
            pack_b = build_fp_pack("mini-mod", candidates[1], "kr/mini/ChainSmokeB.smali", "Lkr/mini/ChainSmokeB;")

            pool = dv.build_framework_pool(fw_dir)
            for order_label, first_name, first_pack, second_pack in (
                ("danpung-then-mini", "danpung-sim", pack_a, pack_b),
                ("mini-then-danpung", "mini-mod", pack_b, pack_a),
            ):
                with self.subTest(order=order_label):
                    step1_dir = tmp / f"chain-{order_label}-1"
                    r1 = ps.verify_porter_serve(
                        tools, porter_cls, first_pack, stock_dir, (app,), step1_dir,
                        require_identical=True, verify_dalvik=False, pos=1,
                    )
                    self.assertTrue(r1["pass"])
                    step1_dex = step1_dir / f"{app}.rebuilt.dex"
                    step1_odex = step1_dir / f"{app}.chained.odex"
                    step1_odex.write_bytes(
                        ps.wrap_dex_as_odex(step1_dex.read_bytes(), (app_dir / f"{app}.odex").read_bytes())
                    )

                    step2_dir = tmp / f"chain-{order_label}-2"
                    r2 = ps.verify_porter_serve(
                        tools, porter_cls, second_pack, stock_dir, (app,), step2_dir,
                        require_identical=True, verify_dalvik=False,
                        in_odex_map={app: step1_odex}, pos=2, below_name=first_name, below_dir=str(first_pack),
                    )
                    self.assertTrue(r2["pass"])
                    self.assertEqual(r2["apps"][app]["conflicts"], 0)
                    self.assertEqual(r2["apps"][app]["refs_differ"], 0)

                    final_dex = step2_dir / f"{app}.rebuilt.dex"
                    classes = dex_classes(final_dex.read_bytes())
                    self.assertIn("Lkr/danpung/ChainSmokeA;", classes)
                    self.assertIn("Lkr/mini/ChainSmokeB;", classes)

                    dv_rep = dv.verify_dex(final_dex, pool, stock_odex_path=app_dir / f"{app}.odex", fail_on_error=True)
                    self.assertTrue(dv_rep["pass"])
                    self.assertEqual(dv_rep["new_unresolved"], 0)
                    self.assertEqual(dv_rep["violations"], [])

    def test_porter_pins_provenance_and_package_version_lock(self):
        """[P2-4 & P2-5] Verify valid repack, stale pack, 1-byte tamper, and same-PACKAGE_VERSION mutation rejection."""
        import package_format as fmt
        import package_usb
        import vehicle_port

        # In-repo profile must reject --porter-pins bypass
        with self.assertRaisesRegex(ValueError, "공개 저장소 밖"):
            package_usb.build(vehicle_port.REFERENCE, None, porter_pins_path=ROOT / "profiles/hyundai/neev/kor/260902/porter-pins.json")

        base = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/profile.json").read_text(encoding="utf-8"))
        # The bundled pack retains its official package version during fast tests.
        committed_pins_path = ROOT / "profiles/hyundai/neev/kor/260902/porter-pins.json"
        bpins = json.loads((ROOT / "packaging/binary-pins.json").read_text(encoding="utf-8"))
        self.assertEqual(
            bpins.get("profiles/hyundai/neev/kor/260902/porter-pins.json"),
            fmt.sha256(committed_pins_path.read_bytes()),
        )
        cpins = json.loads(committed_pins_path.read_text(encoding="utf-8"))
        pin_ver = cpins["package_version"]
        self.assertEqual(len(cpins["files"]), 28)
        self.assertEqual(cpins["pack_sha256"], fmt.compute_porter_pack_sha256(cpins["files"]))
        self.assertEqual(cpins["locked_package_versions"].get(pin_ver), cpins["pack_sha256"])

        members = {"files/porter/" + rel: (committed_pins_path.parent / "porter" / rel).read_bytes()
                   for rel in cpins["files"]}
        self.assertEqual(fmt.validate_porter_pins(members, cpins, base, pin_ver), cpins["pack_sha256"])
        prefix, _, revision = pin_ver.rpartition(".")
        with self.assertRaisesRegex(ValueError, "package_version 불일치"):
            fmt.validate_porter_pins(members, cpins, base, f"{prefix}.{int(revision) + 1}")
        stale = dict(members)
        stale["files/porter/fp/HKMC_GPM.ids"] = b"com/example/OldStale.smali fedcba9876543210\n"
        with self.assertRaisesRegex(ValueError, "porter|PACKAGE_VERSION"):
            fmt.validate_porter_pins(stale, cpins, base, pin_ver)
        altered = dict(members)
        key = "files/porter/delta/Bluetooth.delta"
        altered[key] = bytes([members[key][0] ^ 1]) + members[key][1:]
        with self.assertRaisesRegex(ValueError, "porter|PACKAGE_VERSION"):
            fmt.validate_porter_pins(altered, cpins, base, pin_ver)
        rel = key.removeprefix("files/porter/")
        repinned = dict(cpins, files=dict(cpins["files"]))
        repinned["files"][rel] = {"size": len(altered[key]), "sha256": fmt.sha256(altered[key])}
        repinned["pack_sha256"] = fmt.compute_porter_pack_sha256(repinned["files"])
        with self.assertRaisesRegex(ValueError, "PACKAGE_VERSION"):
            fmt.validate_porter_pins(altered, repinned, base, pin_ver)

    def test_reference_package_requires_approved_native_plans(self):
        from unittest import mock
        import package_usb
        import vehicle_port

        with tempfile.TemporaryDirectory() as empty:
            with mock.patch.object(os, "environ", dict(os.environ, DANPUNG_NATIVE_PLANS=empty)), \
                 mock.patch.object(package_usb.fmt, "validate_porter_pins"):
                with self.assertRaises(FileNotFoundError) as missing:
                    package_usb.build(vehicle_port.REFERENCE, None)
                path = Path(missing.exception.filename)
                self.assertTrue(path.is_relative_to(empty))
                self.assertEqual(path.name, "source_plan.json")

    def test_reference_package_reproducibly_includes_five_fragments_and_dex_pack(self):
        """공개 프로필과 비공개 승인 조각을 사용해 동일 바이트의 Universal ZIP을 반복 조립한다."""
        import package_format as fmt
        import package_usb
        import vehicle_port

        pins_doc = json.loads((vehicle_port.REFERENCE.parent / "porter-pins.json").read_bytes())
        if pins_doc.get("package_version") != fmt.PACKAGE_VERSION:
            self.skipTest(f"porter-pins.json({pins_doc.get('package_version')})이 {fmt.PACKAGE_VERSION} 통합 리빌드 이후 갱신됩니다")
        built_a = package_usb.build(vehicle_port.REFERENCE, None)
        built_b = package_usb.build(vehicle_port.REFERENCE, None)
        install_name = f"Danpung_{fmt.VERSION}_Universal_Install.zip"
        self.assertEqual(built_a[install_name], built_b[install_name])
        self.assertEqual(built_a[fmt.SAFEMODE_NAME], built_b[fmt.SAFEMODE_NAME])

        outer = fmt.read_zip(built_a[install_name])
        self.assert_d_runtime(outer)
        receipt = json.loads(outer["BUILD_RECEIPT.json"].decode("utf-8"))
        self.assertEqual(receipt["package_variant"], "universal")
        self.assertEqual(receipt["dex_engine"], "dex")
        inner = fmt.read_zip(outer["packages/danpung.zip"])
        self.assertEqual(
            inner["dp-manager/native-health.sh"],
            (vehicle_port.ROOT / "packaging/runtime/dp-manager/native-health.sh").read_bytes(),
        )
        meta_bytes = inner["NEMESIS.data"]
        self.assertIn(b"mode=restart", meta_bytes.partition(b"[service.2]\n")[2].split(b"\n[", 1)[0])
        self.assertIn(f"models={fmt.UNIVERSAL_MODELS}\n".encode("ascii"), meta_bytes)
        self.assertIn(b"*.KOR.*.V039.*", meta_bytes)
        self.assertIn(b"variant=universal", inner["BUILD"])
        with self.assertRaisesRegex(SystemExit, "observer requires mode=restart"):
            fmt.validate_nemesis_meta(meta_bytes.replace(b"mode=restart", b"mode=background"), inner)
        self.assert_base_patch_contract(inner, dex_engine="dex")
        self.assert_outer_sources(outer)
        meta = fmt.validate_nemesis_meta(inner["NEMESIS.data"], inner)
        self.assertEqual(meta["dex_engine"], "dex")
        self.assertEqual(meta["fast_delta_count"], 0)
        fmt.check_livepatch_scripts(inner, meta["hooks"])

    def _make_synthetic_fast_deltas(self, dest: Path, *, neev_stocks=None):
        """등록 9프로필 47델타 또는 NEEV V039/V040 합성 순정 입력 14델타를 만든다."""
        import package_format as fmt
        import vehicle_port

        ids = sorted(fmt.MULTI_VEHICLE_PROFILE_IDS) if neev_stocks is None else [
            "hyundai/neev/kor/260902", "hyundai/neev/kor/261103",
        ]
        profiles = [
            json.loads((ROOT / "profiles" / pid / "profile.json").read_bytes())
            for pid in ids
        ]
        by_pair: dict[tuple[str, str], list[str]] = {}
        sizes = {}
        for i, veh in enumerate(profiles):
            vshort = veh["model"].removesuffix("_kr")
            for row in veh["patches"]:
                if row["kind"] == "odex":
                    if neev_stocks is not None:
                        data = f"{ids[i]} {row['key']}".encode("ascii")
                        put(neev_stocks[i] / row["stock_rel"], data)
                        row["stock_md5"] = fmt.md5(data)
                        veh["stock"][row["stock_rel"]].update(identity(data))
                        sizes[row["stock_md5"]] = len(data)
                    by_pair.setdefault((row["key"], row["stock_md5"]), []).append(vshort)
        self.assertEqual(len(by_pair), 47 if neev_stocks is None else 14)

        rows = []
        (dest / "patches").mkdir(parents=True, exist_ok=True)
        for app in fmt.PORTER_APPS:
            matching = sorted(s_md5 for a, s_md5 in by_pair if a == app)
            for s_md5 in matching:
                out_dex = synthetic_dex(f"{app}-{s_md5[:8]}".encode("ascii"))
                out_md5 = hashlib.md5(out_dex).hexdigest()
                body = struct.pack("<IiiiII", 1, 0, len(out_dex), 0, 0, len(out_dex)) + out_dex
                delta = (
                    b"LPD1"
                    + struct.pack("<I", sizes.get(s_md5, 4096))
                    + bytes.fromhex(s_md5)
                    + struct.pack("<I", len(out_dex))
                    + bytes.fromhex(out_md5)
                    + struct.pack("<II", 0, len(body))
                    + body
                )
                rel = f"patches/{app}.{s_md5[:8]}.lpd"
                (dest / rel).write_bytes(delta)
                rows.append({
                    "kind": "odex",
                    "key": app,
                    "stock_md5": s_md5,
                    "out_md5": out_md5,
                    "output_sha256": fmt.sha256(out_dex),
                    "pkg_delta": rel,
                    "delta_sha256": fmt.sha256(delta),
                    "vehicles": sorted(by_pair[(app, s_md5)]),
                })
        import cp_history_check
        manifest = {
            "schema": 1,
            "kind": "danpung-fast-odex-deltas",
            "package_version": fmt.PACKAGE_VERSION,
            "backend_sources_sha256": cp_history_check.backend_digest(),
            "vehicles": list(fmt.OFFICIAL_PROFILES) if neev_stocks is None else ["neev", "neev040"],
            "rows": rows,
        }
        (dest / "fast-deltas-manifest.json").write_bytes(vehicle_port.dump(manifest))
        return profiles, rows

    def test_neev_lanes_audit_and_runtime_only_repack(self):
        from unittest.mock import patch
        import package_format as fmt
        import package_usb

        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            stock, stock040 = work / "260902/system", work / "261103/system"
            delta_dir = work / "deltas"
            profiles, _ = self._make_synthetic_fast_deltas(delta_dir, neev_stocks=(stock, stock040))
            profile = work / "profile.json"
            profile.write_text(json.dumps(profiles[0]), encoding="utf-8")
            # 순정 ODEX 14개는 합성 입력이다. OEM .so 복원만 대체하고 ZIP 조립과 핀 감사는 실행한다.
            fp = b"test fragment\n"
            fragments = {f"files/native-porter/{feature}/fragment.fp": fp
                         for _, feature in fmt.NATIVE_TARGETS.values()}
            table = "".join(f"asmfrag|{name}|{feature}|{fmt.sha256(fp)}\n"
                            for name, feature in fmt.NATIVE_TARGETS.values()).encode("ascii")

            from tests.porting.test_neev_fast_test import _stage_d_native_if_missing
            d_native_dir, patched_read_json = _stage_d_native_if_missing(work)

            def build(**options):
                ctx = [
                    patch.object(package_usb, "check_stock"),
                    patch.object(package_usb, "check_v040_inputs"),
                    patch.object(package_usb, "v040_profile", return_value=profiles[1]),
                    patch.object(package_usb, "checked_rows", return_value=({}, None)),
                    patch.object(package_usb, "native_bundle_for", return_value=(fragments, table, {})),
                ]
                if "d_native_dir" not in options and d_native_dir is not None:
                    options["d_native_dir"] = d_native_dir
                if patched_read_json is not None:
                    with ctx[0], ctx[1], ctx[2], ctx[3], ctx[4], \
                         patch.object(package_usb, "read_json", side_effect=patched_read_json):
                        files = package_usb.build(profile, stock, mode="fast", fast_deltas_dir=delta_dir,
                                                  neev_fast_test=True, **options)
                else:
                    with ctx[0], ctx[1], ctx[2], ctx[3], ctx[4]:
                        files = package_usb.build(profile, stock, mode="fast", fast_deltas_dir=delta_dir,
                                                  neev_fast_test=True, **options)
                return files[f"Danpung_{fmt.VERSION}_NEEV_Fast_Install.zip"]

            candidate = build()
            outer = fmt.read_zip(candidate)
            fixture_pins = patched_read_json(ROOT / "packaging/binary-pins.json") if patched_read_json else None
            self.assert_d_runtime(outer, pins=fixture_pins)
            inner = fmt.read_zip(outer["packages/danpung.zip"])
            old = inner.copy()
            for name in ("dp-manager/DanpungManager.apk", "bin/DCore"):
                old[name] += b"previous build"
            previous = work / "previous.zip"

            def write_reference():
                package = fmt.make_zip(old)
                receipt = json.loads(outer["BUILD_RECEIPT.json"])
                receipt.update(package_sha256=fmt.sha256(package),
                               members={name: fmt.sha256(data) for name, data in old.items()})
                previous.write_bytes(fmt.make_zip({"BUILD_RECEIPT.json": json.dumps(receipt).encode("utf-8"),
                                                   "packages/danpung.zip": package}))

            write_reference()
            self.assertEqual(build(expected_patch_tools=[previous]), candidate)
            old["bin/lp-danpung"] += b"!"
            write_reference()
            with self.assertRaisesRegex(ValueError, r"expect-same-patch-tools.*bin/lp-danpung"):
                build(expected_patch_tools=[previous])

            products = work / "products"
            put(products / "bin/DCore", inner["bin/DCore"])
            for name, data in inner.items():
                if name.startswith("files/lib/"):
                    if name.endswith("/libDLanes.so"):
                        data = data[:-1] + bytes([data[-1] ^ 1])
                    put(products / name.rsplit("/", 1)[1], data)
            # 영수증 없는 산출물은 verify_d_native_dir가 바이너리 핀 대조(libDLanes.so 변조) 단계에서
            # audit_binaries보다 먼저 Fail-Closed로 거부한다.
            with self.assertRaisesRegex(ValueError, r"일치하는 산출물이 없습니다: .*products \(products: build-receipt\.json 부재"):
                build(d_native_dir=products)

    def test_dual_package_format_fast_and_universal_contracts(self):
        """Dual packaging byte budgets, 47-delta deduplication, validate_nemesis_meta, and Fast pre.sh guard."""
        import package_format as fmt
        import package_usb

        self.assertEqual(fmt.VERSION, "1.0.2-r7")
        self.assertEqual(fmt.PACKAGE_VERSION, "1.0.2.7")
        self.assertEqual(fmt.LABEL, "danpung-1.0.2-r7")
        self.assertEqual(len(fmt.NEEV_AX1_SELECTORS), 16)
        self.assertEqual(fmt.NEEV_AX1_MODELS, "neev_kr,ax1_kr")
        self.assertEqual(len(fmt.MULTI_VEHICLE_SELECTORS), 32)
        self.assertEqual(len(",".join(fmt.MULTI_VEHICLE_SELECTORS).encode("utf-8")), 1007)
        self.assertEqual(len(fmt.UNIVERSAL_SELECTORS), 16)
        self.assertEqual(fmt.UNIVERSAL_SELECTORS[:14], fmt.V039_SELECTORS)
        self.assertEqual(fmt.UNIVERSAL_SELECTORS[14], "*.KOR.*.V039.*")
        self.assertEqual(fmt.UNIVERSAL_SELECTORS[-1], "*.KOR.*.V040.*")
        os_field = ",".join(fmt.UNIVERSAL_SELECTORS)
        self.assertEqual(len(os_field.encode("utf-8")), 470)
        self.assertLessEqual(len(os_field.encode("utf-8")), fmt.META_OS_MAX)
        self.assertNotIn("[", os_field)
        self.assertNotIn("]", os_field)

        # meta.c glob_match folds ASCII case and treats only '*' and '?' as wildcards.
        globs = [
            re.compile(re.escape(selector).replace(r"\*", ".*").replace(r"\?", "."),
                       re.ASCII | re.IGNORECASE | re.DOTALL)
            for selector in fmt.UNIVERSAL_SELECTORS
        ]

        def os_matches(product):
            return any(glob.fullmatch(product) for glob in globs)

        for version in range(1000):
            product = f"CV.KOR.S5W_M.V{version:03d}.001.270101"
            self.assertEqual(os_matches(product), version in (39, 40), product)
        self.assertFalse(os_matches("CV.KOR.S5W_M.V0390.001.270101"))
        self.assertFalse(os_matches("CV.EUR.S5W_M.V040.001.270101"))
        self.assertTrue(os_matches("cv.kor.s5w_m.v040.001.270101"))
        self.assertFalse(os_matches("CV.KOR.S5W_M.V04X.001.270101"))
        self.assertEqual(fmt.MULTI_VEHICLE_MODELS, "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr")
        self.assertEqual(fmt.UNIVERSAL_MODELS, "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr,*_kr")
        self.assertEqual(len(fmt.UNIVERSAL_MODELS.encode("utf-8")), 42)

        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            fast_dir = work / "fast-deltas"
            profiles, expected_rows = self._make_synthetic_fast_deltas(fast_dir)
            lpd_members, loaded_rows = package_usb._load_fast_deltas(fast_dir, profiles, None)
            self.assertEqual(len(lpd_members), 47)
            self.assertEqual(len(loaded_rows), 47)

            lp = package_usb.template_engine()
            # DANPUNG_LP_MANIFEST_V2: the 47 odex rows live in files/lp/manifest-dex.txt; the slot is tiny.
            stamped_lp, dex_table = lp.stamp_role(lp.TEMPLATE_PATH.read_bytes(), lp.ROLE_DEX, fmt.LABEL,
                                                  fmt.PACKAGE_VERSION, lp.dex_rows(loaded_rows))
            slot = fmt.extract_lp_manifest(stamped_lp)
            self.assertLess(len(slot), 256)
            self.assertEqual(slot.splitlines()[2:4], ["role=danpung", "table=files/lp/manifest-dex.txt"])
            self.assertEqual(len(dex_table.splitlines()), 5 + 47)

            # Assemble minimal valid Fast inner package members to test validate_nemesis_meta rigorously.
            ref = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/profile.json").read_bytes())
            members = {}
            for member, src in json.loads((ROOT / "packaging/files.json").read_bytes()).items():
                members[member] = (ROOT / src).read_bytes()
            members.update(lpd_members)
            members["bin/lp-danpung"] = stamped_lp
            members["files/lp/manifest-dex.txt"] = dex_table
            frag_rows = []
            for name, feature in fmt.NATIVE_TARGETS.values():
                fp = b"2:4:0:" + b"0" * 64 + b":" + b"1" * 64 + b":0000\n"
                members[f"files/native-porter/{feature}/fragment.fp"] = fp
                frag_rows.append(f"asmfrag|{name}|{feature}|{fmt.sha256(fp)}")
            native_tpl = (ROOT / "src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl").read_bytes()
            members["bin/lp-native-porter"], members["files/lp/manifest-native.txt"] = lp.stamp_role(
                native_tpl, lp.ROLE_NATIVE, "danpung-native-porter-" + fmt.VERSION, fmt.PACKAGE_VERSION, frag_rows)
            perms = [
                {"index": i, "source": "files/permissions/" + name, "target": "/system/etc/permissions/" + name, "md5": md5_hex}
                for i, name, md5_hex in fmt.PERMISSION_SPECS
            ]
            rows = [dict(r, kind="fragment", feature=fmt.NATIVE_TARGETS[r["index"]][1])
                    if r["index"] in fmt.NATIVE_TARGETS else r for r in ref["patches"]]
            members["dp-manager/livepatch-targets.txt"] = fmt.render_livepatch_targets(rows, perms)
            members["NEMESIS.data"] = fmt.render_inner_descriptor(
                fmt.PACKAGE_VERSION, rows, perms,
                list(fmt.MULTI_VEHICLE_SELECTORS), fmt.MULTI_VEHICLE_MODELS,
                "Fast 검증용 패키지 설명", dex_engine="exec",
            )
            self.assertNotIn("dp-manager/common.sh", members)
            self.assertEqual(
                members["scripts/pre.sh"].splitlines(),
                [b"#!/system/bin/sh", b"chmod 0755 ./bin/DCore 2>/dev/null", b'exec ./bin/DCore hook pre "$@"'],
            )
            self.assertNotIn(b"/system/app/", members["scripts/pre.sh"])

            meta = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
            self.assertEqual(meta["dex_engine"], "exec")
            self.assertEqual(meta["fast_delta_count"], 47)
            self.assertLess(meta["bytes"], fmt.META_USB_MAX_BYTES)
            fmt.check_livepatch_scripts(members, meta["hooks"])
            # W3 이후 모든 후보에 필수 JNI 라이브러리가 있어야 한다.
            for wave in (b"wave=r2-w3", b"wave=r2-w4a", b"wave=r2-w4b", b"wave=0.9.7-r2", b"wave=0.9.7-r3", b"wave=0.9.7-r4"):
                with self.subTest(wave=wave), self.assertRaisesRegex(SystemExit, "libDLanes"):
                    fmt.validate_nemesis_meta(members["NEMESIS.data"], dict(members, BUILD=wave))

            # Negative 1: mixed engine=dex and engine=exec across [patch.5..11]
            mixed = members["NEMESIS.data"].replace(
                b"[patch.5]\ntarget=/system/app/HKMC_GPM.odex\nengine=exec\ntool=bin/lp-danpung\nargs=odex HKMC_GPM",
                b"[patch.5]\ntarget=/system/app/HKMC_GPM.odex\nengine=dex\npack=files/porter\napp=HKMC_GPM",
                1,
            )
            with self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(mixed, members)

            # Negative 2: Fast package containing any files/porter/* member
            with_porter = dict(members, **{"files/porter/ref/HKMC_GPM.res": b"x\n"})
            with self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(members["NEMESIS.data"], with_porter)

            # Negative 3: Fast package containing an unreferenced/native .so .lpd
            with_native_lpd = dict(members, **{"patches/libCarPlayCore.so.lpd": b"LPD1" + b"\x00" * 48})
            with self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(members["NEMESIS.data"], with_native_lpd)

            # Negative 4: Fast package with 1-byte tampered LPD
            first_lpd = next(iter(lpd_members))
            tampered_lpd = dict(members)
            tampered_lpd[first_lpd] = members[first_lpd][:-1] + bytes([members[first_lpd][-1] ^ 1])
            with self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(members["NEMESIS.data"], tampered_lpd)

            # Negative 5: duplicate stock_md5 in the dex table rows
            with self.assertRaises(SystemExit):
                lp.dex_rows([loaded_rows[0], loaded_rows[0]])

            # Negative 6..11: V2 slot/table contract for the Fast variant (the native table too).
            meta_bytes = members["NEMESIS.data"]
            for label, change in self._v2_negative_cases(members, lp):
                with self.subTest(v2=label), self.assertRaises(SystemExit):
                    fmt.validate_nemesis_meta(meta_bytes, change)

    @staticmethod
    def _v2_negative_cases(members, lp):
        """Missing/tampered tables, swapped roles, V1 sentinel and version drift for both executors."""
        import package_format as fmt

        cases = []
        for role, (tool, table) in fmt.LP_ROLES.items():
            raw = members[table]
            missing = dict(members)
            del missing[table]
            cases.append((f"{role}-missing-table", missing))
            cases.append((f"{role}-tampered-table",
                          dict(members, **{table: raw[:-2] + bytes([raw[-2] ^ 1]) + raw[-1:]})))
            v1 = members[tool].replace(fmt.LP_MANIFEST_SENTINEL, b"DANPUNG_LP_MANIFEST_V1\x00", 1)
            cases.append((f"{role}-v1-sentinel", dict(members, **{tool: v1})))
            info = fmt.lp_table(members, role)
            drift_table = raw.replace(f"version={info['version']}".encode(), b"version=0.9.7.1", 1)
            drift_slot = lp.format_slot(role, info["build"], "0.9.7.1", drift_table)
            body = fmt.extract_lp_manifest(members[tool]).encode("ascii")
            drift_tool = members[tool].replace(body, drift_slot + b"\x00" * (len(body) - len(drift_slot)), 1) \
                if len(drift_slot) <= len(body) else None
            if drift_tool is not None:
                cases.append((f"{role}-version-drift", dict(members, **{tool: drift_tool, table: drift_table})))
        dex_tool, dex_table = fmt.LP_ROLES["danpung"]
        nat_tool, nat_table = fmt.LP_ROLES["native-porter"]
        cases.append(("swapped-roles", dict(members, **{dex_tool: members[nat_tool], nat_tool: members[dex_tool]})))
        cases.append(("stray-table", dict(members, **{"files/lp/manifest-extra.txt": b"x\n"})))
        return cases

    def test_dynamic_file_bindings_d_naming_and_exec_bits(self):
        """C-19 gap-free [file.1..K] builder, C-23 D-naming (E-1..E-3, N-4), bin/DCore 0755, source split."""
        import package_format as fmt
        import ev6_codec

        xml = fmt.farmed_file_bindings(False)
        self.assertEqual([t for _, t in xml], ["/system/etc/permissions/" + n for _, n, _ in fmt.PERMISSION_SPECS])
        self.assertEqual(fmt.farmed_file_bindings(False, ()), xml)
        lane = fmt.d_lib_member(fmt.LABEL, "libDLanes.so", b"lanes")
        car = fmt.d_lib_member(fmt.LABEL, "libDCarPlay.so", b"carplay")
        aa = fmt.d_lib_member(fmt.LABEL, "libDAA.so", b"aa")
        self.assertRegex(lane, r"^files/lib/[0-9a-f]{8}/libDLanes\.so$")
        self.assertNotEqual(lane, fmt.d_lib_member("danpung-0.9.7-r2-w2", "libDLanes.so", b"lanes"))
        adapter = (ev6_codec.HELPER, "/system/lib/libev6aac.so")
        libraries = (lane, car, aa)
        bindings = fmt.farmed_file_bindings(False, libraries)
        self.assertEqual(bindings[4:], [(lane, "/system/lib/libDLanes.so"), (car, "/system/lib/libDCarPlay.so"),
                                        (aa, "/system/lib/libDAA.so")])
        self.assertEqual(fmt.farmed_file_bindings(True, libraries), bindings + [adapter])
        self.assertEqual(fmt.farmed_file_bindings(True, (lane,)), xml + [bindings[4], adapter])
        for bad in (("files/lib/zzzzzzzz/libDLanes.so",), ("files/lib/0123abcd/liblanes.so",), (lane, lane)):
            with self.assertRaises(SystemExit):
                fmt.farmed_file_bindings(False, bad)
        perms = [{"index": i, "source": src, "target": t, "md5": "0" * 32}
                 for i, (src, t) in enumerate(bindings, 1)]
        ref = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/profile.json").read_bytes())
        rows = [dict(r, kind="fragment", feature=fmt.NATIVE_TARGETS[r["index"]][1])
                if r["index"] in fmt.NATIVE_TARGETS else r for r in ref["patches"]]
        targets = fmt.render_livepatch_targets(rows, perms).decode("ascii")
        self.assertIn("farmed /system/lib/libDLanes.so " + "0" * 32, targets)
        descriptor = fmt.render_inner_descriptor(fmt.PACKAGE_VERSION, rows, perms, ["X.KOR.0000.V039"], "neev_kr", "d")
        self.assertIn(b"[file.5]\ntarget=/system/lib/libDLanes.so\nsource=" + lane.encode(), descriptor)
        self.assertNotIn(b"[file.8]", descriptor)
        adapter_perms = perms + [{"index": 8, "source": adapter[0], "target": adapter[1], "md5": "0" * 32}]
        descriptor = fmt.render_inner_descriptor(fmt.PACKAGE_VERSION, rows, adapter_perms, ["X.KOR.0000.V039"],
                                                 "ev6_kr", "d")
        sections, _ = fmt.parse_ini_strict(descriptor.decode())
        self.assertEqual(sections["file.5"], {"source": lane, "target": "/system/lib/libDLanes.so"})
        self.assertEqual(sections["file.8"], {"source": adapter[0], "target": adapter[1]})

        # C-23 naming: exceptions E-1..E-3 pass, a new lowercase Rust product fails, N-4 forbids tool=bin/D*.
        ok = {"bin/lp-danpung": b"", "bin/lp-native-porter": b"", "bin/DCore": b"",
              ev6_codec.HELPER: b""}
        report = fmt.check_d_naming(ok, {})
        self.assertEqual({r["member"]: r["exception"] for r in report},
                         {"bin/DCore": None, "bin/lp-danpung": "E-1", "bin/lp-native-porter": "E-2",
                          ev6_codec.HELPER: "E-3"})
        for bad in ({"bin/core": b""}, {"bin/DCoreWithAVeryLongName": b""}, {"files/lib/0123abcd/liblanes.so": b""},
                    {"files/native-porter/x/libfoo.so": b""}):
            with self.subTest(bad=next(iter(bad))), self.assertRaises(SystemExit):
                fmt.check_d_naming(bad, {})
        with self.assertRaises(SystemExit):
            fmt.check_d_naming({}, {"patch.5": {"tool": "bin/DCore"}})
        with self.assertRaises(SystemExit):  # SONAME must equal the file name
            fmt.check_d_naming({lane: b"\x7fELF\x01\x01not-a-real-dso"}, {})

        # bin/DCore and the executors are extracted 0755 even though no tool= references bin/DCore.
        archive = fmt.make_zip({"bin/DCore": b"x", "bin/lp-danpung": b"y", "files/a.txt": b"z"})
        with zipfile.ZipFile(io.BytesIO(archive)) as zf:
            modes = {i.filename: (i.external_attr >> 16) & 0o777 for i in zf.infolist()}
        self.assertEqual(modes, {"bin/DCore": 0o755, "bin/lp-danpung": 0o755, "files/a.txt": 0o644})

        # Native corresponding sources are split by the executor read allowlist, not by suffix.
        runtime, sources = fmt.split_native_sources({
            "files/native-porter/carplay-core/hooks.c": b"c", "files/native-porter/carplay-core/feature.bin": b"b",
            "files/native-porter/carplay-utils-converter/utils.ld": b"l",
            "files/native-porter/carplay-utils-converter/libev6aac.so": b"so", "bin/lp-native-porter": b"e"})
        self.assertEqual(sorted(sources), ["source/native-porter/carplay-core/hooks.c",
                                           "source/native-porter/carplay-utils-converter/utils.ld"])
        self.assertIn("files/native-porter/carplay-utils-converter/libev6aac.so", runtime)
        fmt.verify_no_outer_sources({"NEMESIS.data": b"", "packages/danpung.zip": b"", "BUILD_RECEIPT.json": b"{}"})
        with self.assertRaises(SystemExit):
            fmt.verify_no_outer_sources({**sources, "NEMESIS.data": b""})

    def test_d_native_corresponding_source_bundle(self):
        """빈 트리, 불완전한 빌드 입력, 제품 지문까지 갖춘 대응 소스를 구분한다."""
        import package_usb

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            self.assertEqual(package_usb.d_native_sources(root), {})
            expected = (
                "src/d-native/Cargo.toml", "src/d-native/Cargo.lock", "src/d-native/crates/d-lanes/src/lib.rs",
                "third_party/diplay-derived/NOTICE.md", "tools/build-d-native.py", "tools/d_native/build.py",
                "tools/d_native/contract.py", "tools/d_native/elf.py", "tools/d_native/guest.py",
                "toolchain/native-source/build_d_native.py",
                "toolchain/chain/fetch_tools.py", "toolchain/chain/kitkat_fixture.py",
                "toolchain/chain/kitkat_metadata.py", "toolchain/chain/dalvik_verify.py", "packaging/binary-pins.json",
                "src/kr-lanes/DanpungAaClimateClient.java",
                "src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java",
                "src/kr-cpclimate/data/vspi.bplist", "src/kr-cpclimate/data/NOTICE", "src/kr-cpclimate/data/LIVI-COMMIT",
                "src/kr-cptheme/data/vspi-theme.bplist", "src/kr-cptheme/data/NOTICE",
                "LICENSE", "LICENSES/AGPL-3.0.txt", "NOTICE.md", "THIRD_PARTY.md",
            )
            for rel in (*expected, "src/d-native/target/release/junk"):
                put(root / rel, rel.encode())
            with self.assertRaisesRegex(ValueError, "canonical.ld"):
                package_usb.d_native_sources(root)
            linker = "src/d-native/canonical.ld"
            put(root / linker, linker.encode())
            self.assertEqual(package_usb.d_native_sources(root),
                             {"source/d-native/" + rel: rel.encode() for rel in (*expected, linker)})
            (root / "tools/d_native/contract.py").unlink()
            with self.assertRaisesRegex(ValueError, "tools/d_native/contract.py"):
                package_usb.d_native_sources(root)

    def test_packaged_d_native_build_inputs(self):
        """독립 위치에 푼 대응 소스로 ABI 생성물과 양쪽 Java DCC4 호출 번호를 검증한다."""
        import package_format as fmt
        import package_usb

        data = fmt.make_zip(package_usb.d_native_sources())
        with tempfile.TemporaryDirectory() as td:
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                archive.extractall(td)
            subprocess.run(
                [sys.executable, "-I", "-B", "-c",
                 "import runpy; runpy.run_path('tools/build-d-native.py')['check_sources']()"],
                cwd=Path(td) / "source/d-native", check=True,
            )

    def test_expect_same_patch_tools_surface(self):
        """Runtime-only rebuild guard compares every chain-key input of the matching previous variant."""
        import package_format as fmt
        import package_usb

        nemesis = (b"[nemesis]\nversion=1.3\nid=danpung\npackage-version=0.9.7.2\n\n"
                   b"[patch.1]\ntarget=/system/lib/libX.so\nengine=exec\ntool=bin/lp-native-porter\nargs=fragment x\n")
        members = {"NEMESIS.data": nemesis, "bin/lp-danpung": b"a", "bin/lp-native-porter": b"b",
                   "files/lp/manifest-dex.txt": b"d", "files/lp/manifest-native.txt": b"n",
                   "files/native-porter/x/fragment.fp": b"f", "patches/A.12345678.lpd": b"l",
                   "dp-manager/DanpungManager.apk": b"apk1", "bin/DCore": b"core1"}
        receipt = {"package_variant": "fast", "test_build": True}
        with tempfile.TemporaryDirectory() as td:
            previous = Path(td) / "previous.zip"
            previous.write_bytes(fmt.make_zip({"BUILD_RECEIPT.json": json.dumps(receipt).encode(),
                                               "packages/danpung.zip": fmt.make_zip(members)}))
            runtime_only = dict(members, **{"dp-manager/DanpungManager.apk": b"apk2", "bin/DCore": b"core2"})
            package_usb.check_same_patch_tools(runtime_only, receipt, [previous])
            for key, value in (("files/lp/manifest-dex.txt", b"D"), ("files/native-porter/x/fragment.fp", b"F"),
                               ("bin/lp-native-porter", b"B"), ("patches/A.12345678.lpd", b"L"),
                               ("NEMESIS.data", nemesis.replace(b"0.9.7.2", b"0.9.7.3"))):
                with self.subTest(changed=key), self.assertRaisesRegex(ValueError, "expect-same-patch-tools"):
                    package_usb.check_same_patch_tools(dict(members, **{key: value}), receipt, [previous])
            with self.assertRaisesRegex(ValueError, "기준 설치 ZIP"):
                package_usb.check_same_patch_tools(members, {"package_variant": "universal"}, [previous])

    def test_fast_mode_package_usb_build_reproducible(self):
        """package_usb.build(mode='fast') produces deterministic 47-delta Fast ZIP with 0 files/porter/* and 0 native LPDs."""
        import package_format as fmt
        import package_usb
        import vehicle_port

        pins_doc = json.loads((vehicle_port.REFERENCE.parent / "porter-pins.json").read_bytes())
        if pins_doc.get("package_version") != fmt.PACKAGE_VERSION:
            self.skipTest(f"4차종 Fast 패키지는 {fmt.PACKAGE_VERSION} 4차종 전파(--propagate) 이후 검증합니다")
        with tempfile.TemporaryDirectory() as td:
            fast_dir = Path(td) / "fast-deltas"
            self._make_synthetic_fast_deltas(fast_dir)
            try:
                built_a = package_usb.build(vehicle_port.REFERENCE, None, mode="fast", fast_deltas_dir=fast_dir)
                built_b = package_usb.build(vehicle_port.REFERENCE, None, mode="fast", fast_deltas_dir=fast_dir)
            except FileNotFoundError:
                self.skipTest("비공개 네이티브 source_plan.json 필요")
            fast_name = f"Danpung_{fmt.VERSION}_Fast_Install.zip"
            self.assertIn(fast_name, built_a)
            self.assertNotIn(f"Danpung_{fmt.VERSION}_Universal_Install.zip", built_a)
            self.assertEqual(built_a[fast_name], built_b[fast_name])
            outer = fmt.read_zip(built_a[fast_name])
            self.assert_d_runtime(outer)
            receipt = json.loads(outer["BUILD_RECEIPT.json"].decode("utf-8"))
            self.assertEqual(receipt["package_variant"], "fast")
            self.assertEqual(receipt["dex_engine"], "exec")
            self.assertEqual(receipt["fast_delta_count"], 47)
            inner = fmt.read_zip(outer["packages/danpung.zip"])
            self.assert_base_patch_contract(inner, dex_engine="exec")
            self.assert_outer_sources(outer)
            self.assertEqual(len(fmt.lp_table_rows(inner, "danpung")), 47)
            self.assertIn(b"variant=fast", inner["BUILD"])
            self.assertIn(f"models={fmt.MULTI_VEHICLE_MODELS}\n".encode("ascii"), inner["NEMESIS.data"])
            self.assertNotIn(b"*.KOR.*.V039.*", inner["NEMESIS.data"])
            self.assertEqual(inner["scripts/pre.sh"], (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes())
            meta = fmt.validate_nemesis_meta(inner["NEMESIS.data"], inner)
            self.assertEqual(meta["dex_engine"], "exec")
            self.assertEqual(meta["fast_delta_count"], 47)
            fmt.check_livepatch_scripts(inner, meta["hooks"])

    def test_product_tier_matrix_and_pre_sh_fast_vs_universal_acceptance(self):
        """DCore pre-hook trampoline and packaging/files.json 23-member runtime contract."""
        import package_format as fmt

        pre_raw = (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes()
        self.assertEqual(
            pre_raw.splitlines(),
            [b"#!/system/bin/sh", b"chmod 0755 ./bin/DCore 2>/dev/null", b'exec ./bin/DCore hook pre "$@"'],
        )
        self.assertFalse((ROOT / "packaging/runtime/dp-manager/common.sh").exists())
        self.assertEqual(fmt.check_livepatch_scripts({"scripts/pre.sh": pre_raw}, ["scripts/pre.sh"]), ["scripts/pre.sh"])
        pkg_files = json.loads((ROOT / "packaging/files.json").read_text(encoding="utf-8"))
        self.assertEqual(len(pkg_files), 23)
        self.assertEqual(pkg_files["dp-manager/DClimateBinder.jar"], "packaging/runtime/dp-manager/DClimateBinder.jar")
        self.assertEqual(pkg_files["dp-manager/DTbtBinder.jar"], "packaging/runtime/dp-manager/DTbtBinder.jar")
        self.assertNotIn("dp-usbwifi/danpung-netlink-ap", pkg_files)
        for retired in ("common", "settings", "logfilter", "detailfilter", "pattern"):
            self.assertNotIn(f"dp-manager/{retired}.sh", pkg_files)

    def test_cp_history_resolve_installed_native_dir_and_lock(self):
        """resolve_installed_native_dir binds BUILD_RECEIPT package_variant + chain-receipt SHA-256 and _loopback_port_lock serializes."""
        import package_format as fmt
        import cp_history_check

        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            chain_out = work / "chain-out"
            fast_dir = chain_out / "package/installed-native-fast"
            uni_dir = chain_out / "package/installed-native-universal"
            fast_dir.mkdir(parents=True)
            uni_dir.mkdir(parents=True)

            fast_zip = work / "Danpung_Fast_Install.zip"
            uni_zip = work / "Danpung_Universal_Install.zip"
            bad_variant_zip = work / "Danpung_BadVariant.zip"
            legacy_zip = work / "Danpung_Legacy.zip"

            fast_bytes = fmt.make_zip({"BUILD_RECEIPT.json": json.dumps({"package_variant": "fast"}).encode("utf-8")})
            uni_bytes = fmt.make_zip({"BUILD_RECEIPT.json": json.dumps({"package_variant": "universal"}).encode("utf-8")})
            bad_bytes = fmt.make_zip({"BUILD_RECEIPT.json": json.dumps({"package_variant": "unknown"}).encode("utf-8")})
            legacy_bytes = fmt.make_zip({"README.txt": b"legacy\n"})
            fast_zip.write_bytes(fast_bytes)
            uni_zip.write_bytes(uni_bytes)
            bad_variant_zip.write_bytes(bad_bytes)
            legacy_zip.write_bytes(legacy_bytes)

            dual_receipt = {
                "stages": {
                    "package": {
                        "install_zips": {
                            "fast": {"path": str(fast_zip), "sha256": fmt.sha256(fast_bytes)},
                            "universal": {"path": str(uni_zip), "sha256": fmt.sha256(uni_bytes)},
                        },
                        "install_zip": str(uni_zip),
                        "install_zip_sha256": fmt.sha256(uni_bytes),
                    }
                }
            }
            (chain_out / "chain-receipt.json").write_text(json.dumps(dual_receipt), encoding="utf-8", newline="\n")

            self.assertEqual(cp_history_check.resolve_installed_native_dir(chain_out, fast_zip), fast_dir)
            self.assertEqual(cp_history_check.resolve_installed_native_dir(chain_out, uni_zip), uni_dir)
            self.assertEqual(cp_history_check.resolve_installed_native_dir(chain_out, ""), uni_dir)

            # Reject unknown/missing package_variant on dual chain output
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(chain_out, bad_variant_zip)
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(chain_out, legacy_zip)

            # Reject SHA-256 mismatch
            tampered = work / "Danpung_Fast_Tampered.zip"
            tampered.write_bytes(fmt.make_zip({
                "BUILD_RECEIPT.json": json.dumps({"package_variant": "fast", "extra": 1}).encode("utf-8")
            }))
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(chain_out, tampered)

            # Reject missing installed-native-fast folder
            fast_dir.rmdir()
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(chain_out, fast_zip)

            # Legacy single-variant chain-receipt fallback
            legacy_out = work / "legacy-out"
            legacy_native = legacy_out / "package/installed-native"
            legacy_native.mkdir(parents=True)
            (legacy_out / "chain-receipt.json").write_text(
                json.dumps({"stages": {"package": {"install_zip_sha256": fmt.sha256(legacy_bytes)}}}),
                encoding="utf-8", newline="\n",
            )
            self.assertEqual(cp_history_check.resolve_installed_native_dir(legacy_out, legacy_zip), legacy_native)
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(legacy_out, fast_zip)

            neev_bytes = fmt.make_zip({"BUILD_RECEIPT.json": json.dumps({
                "package_variant": "fast", "test_build": True, "vehicles": ["neev"],
            }).encode("utf-8")})
            neev_zip = work / "Danpung_NEEV_Fast_Install.zip"
            neev_zip.write_bytes(neev_bytes)
            neev_out = work / "neev-out"
            neev_native = neev_out / "package/installed-native-neev-fast"
            neev_native.mkdir(parents=True)
            (neev_out / "chain-receipt.json").write_text(
                json.dumps({"stages": {"package": {"neev_fast_test": True,
                                                    "install_zip_sha256": fmt.sha256(neev_bytes)}}}),
                encoding="utf-8", newline="\n",
            )
            self.assertEqual(cp_history_check.resolve_installed_native_dir(neev_out, neev_zip), neev_native)
            self.assertEqual(cp_history_check.resolve_installed_native_dir(neev_out, ""), neev_native)
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(chain_out, neev_zip)
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(neev_out, fast_zip)
            neev_native.rmdir()
            with self.assertRaises(ValueError):
                cp_history_check.resolve_installed_native_dir(neev_out, neev_zip)

            # Lock context manager acquires and releases cleanly across sequential entries and blocks other processes.
            with cp_history_check._loopback_port_lock():
                if os.name == "posix":
                    probe = subprocess.run(
                        [sys.executable, "-B", "-c",
                         "import fcntl, tempfile; from pathlib import Path; "
                         "f = (Path(tempfile.gettempdir()) / 'danpung-cp-history-port7000.lock').open('a+b'); "
                         "fcntl.flock(f.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)"],
                        capture_output=True, text=True, timeout=10,
                    )
                    self.assertNotEqual(probe.returncode, 0, "Expected non-blocking flock to contend while held")
            with cp_history_check._loopback_port_lock():
                pass

    def test_stale_backend_digest_rejected_for_porter_pins_and_fast_deltas(self):
        """Stale or missing backend_sources_sha256 in porter-pins.json or fast-deltas-manifest.json must fail."""
        import cp_history_check
        import package_format as fmt
        import package_usb
        import vehicle_port

        ref_profile = json.loads(vehicle_port.REFERENCE.read_bytes())
        porter_dir = vehicle_port.REFERENCE.parent / "porter"
        porter_members = {}
        for app in fmt.PORTER_APPS:
            for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"):
                porter_members[f"files/porter/{rel}"] = (porter_dir / rel).read_bytes()
        pins = json.loads((vehicle_port.REFERENCE.parent / "porter-pins.json").read_bytes())
        pins["package_version"] = fmt.PACKAGE_VERSION
        pins["locked_package_versions"] = dict(pins["locked_package_versions"], **{fmt.PACKAGE_VERSION: pins["pack_sha256"]})
        live_sha = cp_history_check.backend_digest()

        # Missing or mismatched backend_sources_sha256 must fail when enforced
        missing_pins = {k: v for k, v in pins.items() if k != "backend_sources_sha256"}
        with self.assertRaisesRegex(ValueError, "backend_sources_sha256"):
            fmt.validate_porter_pins(porter_members, missing_pins, ref_profile, fmt.PACKAGE_VERSION,
                                     backend_sources_sha256=live_sha)
        stale_pins = dict(pins, backend_sources_sha256="0" * 64)
        with self.assertRaisesRegex(ValueError, "backend_sources_sha256"):
            fmt.validate_porter_pins(porter_members, stale_pins, ref_profile, fmt.PACKAGE_VERSION,
                                     backend_sources_sha256=live_sha)
        fresh_pins = dict(pins, backend_sources_sha256=live_sha)
        self.assertEqual(
            fmt.validate_porter_pins(porter_members, fresh_pins, ref_profile, fmt.PACKAGE_VERSION,
                                     backend_sources_sha256=live_sha),
            pins["pack_sha256"],
        )

        # Fast-deltas manifest missing or mismatched backend_sources_sha256 must also fail
        with tempfile.TemporaryDirectory() as td:
            fast_dir = Path(td) / "fast-deltas"
            profiles, _ = self._make_synthetic_fast_deltas(fast_dir)
            lpd_members, rows = package_usb._load_fast_deltas(
                fast_dir, profiles, None, backend_sources_sha256=live_sha,
            )
            self.assertEqual(len(lpd_members), 47)
            self.assertEqual(len(rows), 47)

            manifest_path = fast_dir / "fast-deltas-manifest.json"
            doc = json.loads(manifest_path.read_bytes())
            manifest_path.write_bytes(vehicle_port.dump(dict(doc, backend_sources_sha256="1" * 64)))
            with self.assertRaisesRegex(ValueError, "backend_sources_sha256"):
                package_usb._load_fast_deltas(fast_dir, profiles, None, backend_sources_sha256=live_sha)
            doc.pop("backend_sources_sha256", None)
            manifest_path.write_bytes(vehicle_port.dump(doc))
            with self.assertRaisesRegex(ValueError, "backend_sources_sha256"):
                package_usb._load_fast_deltas(fast_dir, profiles, None, backend_sources_sha256=live_sha)


class ManagerCarPlayModeTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("java"), "관리 앱 호스트 시험에 JDK가 필요합니다")
    def test_wireless_preferences_and_observed_mode(self):
        manager = ROOT / "toolchain/manager"
        src = manager / "app/src/kr/danpung/manager"
        with tempfile.TemporaryDirectory() as classes:
            subprocess.run(["java", "com.sun.tools.javac.Main", "-encoding", "UTF-8", "-d", classes,
                            *(src / (name + ".java") for name in
                              ("StatusModel", "Scenarios", "ClimateLayoutSpec", "CpClimateLayout",
                               "UiText", "ControlMessages")),
                            ROOT / "tests/porting/CarPlayModeTest.java"], check=True)
            subprocess.run(["java", "-cp", classes, "kr.danpung.manager.CarPlayModeTest"], check=True)


class StockExtractKitTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tools_dir = str(ROOT / "tools")
        if tools_dir not in sys.path:
            sys.path.insert(0, tools_dir)

    def test_stock_extract_only_cli_deterministic_and_mutually_exclusive(self):
        import package_format as fmt

        pkg_cli = ROOT / "tools/package_usb.py"
        env = {**os.environ, "PYTHONIOENCODING": "utf-8", "PYTHONDONTWRITEBYTECODE": "1"}
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            out1 = tmp / "extract-a"
            out2 = tmp / "extract-b"
            for out in (out1, out2):
                res = subprocess.run(
                    [sys.executable, "-B", str(pkg_cli), "--stock-extract-only", "--output", str(out)],
                    capture_output=True, env=env,
                )
                self.assertEqual(res.returncode, 0, res.stderr.decode("utf-8", "replace"))
            z1 = (out1 / "Danpung_StockExtract_USB.zip").read_bytes()
            z2 = (out2 / "Danpung_StockExtract_USB.zip").read_bytes()
            self.assertEqual(z1, z2)
            self.assertEqual((out1 / "SHA256SUMS").read_bytes(), (out2 / "SHA256SUMS").read_bytes())
            self.assertEqual(
                (out1 / "SHA256SUMS").read_text(encoding="utf-8"),
                f"{fmt.sha256(z1)}  Danpung_StockExtract_USB.zip\n",
            )
            members = fmt.read_zip(z1)
            self.assertEqual(
                set(members),
                {"NEMESIS.sh", "NEMESIS.data", "DANPUNG-STOCK-EXTRACT", "README_KO.txt"},
            )
            for name, raw in members.items():
                self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"BOM in {name}")
                self.assertNotIn(b"\r", raw, f"CR in {name}")
                self.assertTrue(raw.endswith(b"\n"), f"Missing trailing LF in {name}")
            self.assertEqual(
                members["NEMESIS.data"].decode("utf-8"),
                "[nemesis]\nversion=1.0\ntype=execute\npath=NEMESIS.sh\n",
            )
            self.assertEqual(
                members["DANPUNG-STOCK-EXTRACT"].decode("utf-8"),
                "danpung-stock-extract-v1\n",
            )

            # --safemode-only와 --stock-extract-only 동시 지정은 거절되어야 한다.
            both = subprocess.run(
                [sys.executable, "-B", str(pkg_cli), "--safemode-only", "--stock-extract-only",
                 "--output", str(tmp / "both")],
                capture_output=True, env=env,
            )
            self.assertNotEqual(both.returncode, 0)

    def test_stock_extract_script_safety_privacy_and_inventory(self):
        import re
        import package_format as fmt
        import package_usb

        zip_bytes = package_usb.stock_extract()
        members = fmt.read_zip(zip_bytes)
        self.assertEqual(fmt.check_livepatch_scripts(members, ["NEMESIS.sh"]), ["NEMESIS.sh"])

        script = members["NEMESIS.sh"].decode("utf-8")
        code_lines = [line for line in script.splitlines() if not line.lstrip().startswith("#")]
        code = "\n".join(code_lines)

        # 1. 상태는 개발자 기록용이다. 설치 앱이나 안전 모드는 복사 조건에 넣지 않는다.
        self.assertIn("livepatch status", code)
        self.assertIn('*" mounted"|*" farmed")', code)
        self.assertIn("/proc/mounts", code)
        self.assertIn("packages unknown", code)
        self.assertIn("livepatch unknown", code)
        self.assertNotIn("LP_TAINTED", code)
        self.assertNotIn("안전 모드 USB", code)
        self.assertNotIn("pkg-list", code)
        # 2. Two fixed NEMESIS locations. Never archive the registry or scan app data.
        data_lines = [line.strip() for line in code_lines if "/data" in line]
        self.assertEqual(data_lines, [
            "EX_PACKAGES_DB=/data/nemesis/packages.db",
            "EX_STOCK_VIEW=/data/nemesis/livepatch/stock/system",
            "ex_nav_location app-bin /data/data/com.mnsoft.navi/BIN &&",
        ])
        self.assertEqual(re.findall(r'^EX_NAV_LIBS="([^"]+)"$', code, re.M),
                         ["libExSLNavi.so libExSLAndroidJNI.so"])

        # 3. 별도 검증하는 두 엔진 파일은 일반 /system 프로필에 섞지 않는다.
        self.assertIn("SKIP_FORBIDDEN", code)
        libs_match = re.search(r'^EX_LIBS="([^"]+)"$', code, re.M)
        self.assertIsNotNone(libs_match)
        self.assertNotIn("libExSLNavi", libs_match.group(1))
        self.assertNotIn("libExSLAndroidJNI", libs_match.group(1))

        # 4. profile.json 기준 22개 순정 대상 + framework/*.odex + build.prop 및 결과/동기화 절차 확인
        for app in ("Bluetooth", "HKMC_BtSettings", "HKMC_DiPO", "HKMC_GPM",
                    "HKMC_Navi_ExSL", "Iap2ServerApp", "PhoneProjection"):
            self.assertIn(app, code)
        for lib in ("libautoreceiver_infobank", "libiap2session",
                    "libCarPlayAudio", "libCarPlayCore", "libCarPlayUtils"):
            self.assertIn(lib, libs_match.group(1))
        # 플랫폼 참조 libc.so(OEM bionic 속성 영역 구조 확인용)는 패치 대상 목록과 분리해 수집한다.
        ref_match = re.search(r'^EX_REF_LIBS="([^"]+)"$', code, re.M)
        self.assertIsNotNone(ref_match)
        self.assertEqual(ref_match.group(1).split(), ["libc"])
        self.assertNotIn("libc", libs_match.group(1).split())
        self.assertIn('for _lib in $EX_REF_LIBS; do\n    ex_copy_stock "lib/$_lib.so"', code)
        for token in (
            "framework/com.broadcom.bt.jar",
            "/framework/*.odex",
            "etc/permissions/com.hkmc.software.wifi.module.xml",
            "/onebin/*/featurexml.cfg",
            'ex_copy_stock "build.prop"',
            "FIRMWARE_INFO.txt",
            "collected.txt",
            "RESULT_KO.txt",
            "apk_classes_dex.",
            "APK 내부 classes.dex 점검",
            "sys.boot_completed",
            "sync",
        ):
            self.assertIn(token, code)


if __name__ == "__main__":
    unittest.main()
