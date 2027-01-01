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
        self.assertEqual(receipt["wave"], fmt.VERSION)
        self.assertEqual(receipt["label"], fmt.LABEL)
        from cp_history_check import checkout_commit
        self.assertEqual(receipt["commit"], checkout_commit())
        if pins is None:
            pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
        manager = json.loads((ROOT / "toolchain/manager/release.json").read_bytes())
        self.assertEqual(manager["versionName"], fmt.VERSION)
        with zipfile.ZipFile(io.BytesIO(outer["packages/danpung.zip"])) as inner:
            self.assertEqual(fmt.sha256(inner.read("dp-manager/DanpungManager.apk")), manager["apk_sha256"])
            build = inner.read("BUILD").decode("ascii")
            # post.sh는 첫 줄 첫 단어를 읽어 개발자 설정의 build=와 대조한다.
            self.assertEqual(build.splitlines()[0].split()[0], fmt.LABEL)
            self.assertIn("wave=" + fmt.VERSION, build.split())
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

    def assert_base_patch_contract(self, members, *, native_dex=False):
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
        self.assertEqual([k for k in members if k.endswith(".lpd")], [])
        packs = [k for k in members if k.startswith("files/porter")]
        for index, app in enumerate(fmt.PORTER_APPS, 5):
            row = sections[f"patch.{index}"]
            self.assertEqual(row["target"], f"/system/app/{app}.odex")
            if native_dex:
                self.assertEqual((row["engine"], row["tool"], row["args"]), ("exec", fmt.DEX_NATIVE_TOOL, f"odex {app}"))
            else:
                self.assertEqual((row["engine"], row["app"], row["pack"]), ("dex", app, "files/porter"))
        if native_dex:
            self.assertEqual(packs, [])
            self.assertEqual(members[fmt.DEX_NATIVE_INDEX], fmt.native_dex_index(members))
        else:
            self.assertEqual(sum(k.startswith("files/porter/") for k in packs), 28)
            self.assertEqual(len(packs), 28)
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
                          len(contract["cleanup_properties"])), (31, 24, 62))
        self.assertEqual(contract["public_defaults"]["knob_focus"], "off")
        self.assertIn("persist.danpung.knob.focus", contract["cleanup_properties"])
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
        from tests.porting.native_package import _stage_d_native_if_missing, build_external

        # This test assembles the current recipe against verified stock in a temporary port.
        # Keep release files unchanged and carry the reviewed development pin into the fixture.
        base = fmt.native_output_reference(json.loads(vehicle_port.REFERENCE.read_bytes()))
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
                    built = build_external(profile_path, self.genuine_stock(), d_native_dir=d_native_dir)
            else:
                built = build_external(profile_path, self.genuine_stock())
            outer = fmt.read_zip(built[f"Danpung_{fmt.VERSION}_Install.zip"])
            inner = fmt.read_zip(outer["packages/danpung.zip"])
            self.assert_base_patch_contract(inner)
            self.assertIn(b"version=1.3\n", inner["NEMESIS.data"])
            self.assertIn(b"usb-handler@>=1.17.4", inner["NEMESIS.data"])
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
            self.assertEqual(contract["cleanup_property_count"], 62)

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
        import vehicle_port
        from tests.porting.native_package import build_external

        with self.assertRaisesRegex(ValueError, "공개 저장소 밖"):
            build_external(vehicle_port.REFERENCE, None, allow_held_delta=True)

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

        if shutil.which("qemu-arm-static") is None and os.name == "nt":
            self.skipTest("Windows 호스트에는 qemu-arm-static이 없어 package_usb 네이티브 검증은 WSL에서 실행합니다")
        # 과거 델타 허용 스위치도 r5 조각을 구형 델타로 대체할 수 없다.
        with tempfile.TemporaryDirectory() as td:
            profile_path = Path(td) / "profile.json"
            profile_path.write_bytes(vehicle_port.dump(
                dict(json.loads(vehicle_port.REFERENCE.read_bytes()), id="test/neev/kor/260902", reference=False)))
            obsolete = profile_path.parent / "patches/libiap2session.tbt.lpd"
            put(obsolete, b"unreviewed native delta")
            for option in (False, True):
                built = build_external(profile_path, self.genuine_stock(), allow_held_delta=option)
                outer = fmt.read_zip(built[f"Danpung_{fmt.VERSION}_Install.zip"])
                self.assert_base_patch_contract(fmt.read_zip(outer["packages/danpung.zip"]))

    def test_external_reference_requires_real_stock_and_qualifies_all_five_outputs(self):
        import package_format as fmt
        import vehicle_port
        from tests.porting.native_package import build_external

        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            profile_path = work / "profile.json"
            profile_path.write_bytes(vehicle_port.dump(
                dict(json.loads(vehicle_port.REFERENCE.read_bytes()), id="test/neev/kor/260902")))
            with self.assertRaisesRegex(ValueError, "--stock"):
                build_external(profile_path, None)
            profile_path.write_bytes(vehicle_port.REFERENCE.read_bytes())
            stock = self.genuine_stock()
            baseline = fmt.native_output_reference(json.loads(profile_path.read_bytes()))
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
            forged = dict(json.loads(profile_path.read_bytes()), id="test/neev/kor/260902")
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
                build_external(profile_path, forged_stock)

    def test_external_reference_preserves_bundled_selectors(self):
        """실제 순정과 승인된 소스 플랜으로 조립한 Native 시험본이 등록 9개 조합을 모두 유지한다."""
        import package_format as fmt
        from tests.porting.native_package import build_native, opened

        stock = self.genuine_stock()
        with tempfile.TemporaryDirectory() as td:
            members = opened(*build_native(Path(td), stock=stock, real_plans=True)).members
        self.assertEqual(members["scripts/pre.sh"], (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes())
        desc = members["NEMESIS.data"].decode("utf-8")
        self.assertIn(f"models={fmt.UNIVERSAL_MODELS}\n", desc)
        for selector in fmt.NATIVE_SELECTORS:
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
        self.assert_base_patch_contract(members, native_dex=True)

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
                    # 승인한 출력 한 개만 허용한다.
                    expected = json.loads((ROOT / "tests/fixtures/iap2_outputs.json").read_bytes())
                    self.assertEqual(row["output_sha256"], expected["sha256"])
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
        import package_usb

        if shutil.which("qemu-arm-static") is None and os.name == "nt":
            self.skipTest("Windows 호스트에는 qemu-arm-static이 없어 네이티브 출력 재현은 WSL에서 실행합니다")
        path = ROOT / "profiles/hyundai/ax1/kor/260902/profile.json"
        profile = json.loads(path.read_bytes())
        self.assertEqual([row["native_recipe"] for row in profile["patches"] if row["kind"] == "so"],
                         ["aa-receiver", "iap2-session", "carplay-core", "carplay-audio-formats", "carplay-utils-converter"])
        # 등록된 순정에서 다섯 출력을 다시 만들어 프로필의 지문과 비교한다. 다르면 거부한다.
        stock = self.genuine_stock("ax1")
        porter = package_usb.REFERENCE.parent / "porter"
        _, hashes = package_usb.checked_rows(profile, path.parent, stock, porter_dir=porter)
        self.assertEqual(set(hashes), set(package_usb.fmt.PORTER_APPS))
        next(row for row in profile["patches"] if row["kind"] == "so")["output_sha256"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "출력 지문 불일치"):
            package_usb.checked_rows(profile, path.parent, stock, porter_dir=porter)

    def test_porter_multi_package_bidirectional_chaining(self):
        chain_dir = str(ROOT / "toolchain/chain")
        if chain_dir not in sys.path:
            sys.path.insert(0, chain_dir)
        from common import ToolEnv, default_cache_dir, dex_classes, java_base_opts, run_cmd
        import dalvik_verify as dv
        import package_format as fmt
        import porter_stage as ps
        from tools import test_kit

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
            porter_cls = test_kit.porter_classes(tools, tmp / "porter-build")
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

    def test_porter_pins_provenance(self):
        """[P2-4 & P2-5] Verify valid repack, stale pack, 1-byte tamper and a pack digest that is not the files' own."""
        import package_format as fmt
        import vehicle_port
        from tests.porting.native_package import build_external

        # In-repo profile must reject --porter-pins bypass
        with self.assertRaisesRegex(ValueError, "공개 저장소 밖"):
            build_external(vehicle_port.REFERENCE, None, porter_pins_path=ROOT / "profiles/hyundai/neev/kor/260902/porter-pins.json")

        base = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/profile.json").read_text(encoding="utf-8"))
        committed_pins_path = ROOT / "profiles/hyundai/neev/kor/260902/porter-pins.json"
        bpins = json.loads((ROOT / "packaging/binary-pins.json").read_text(encoding="utf-8"))
        self.assertEqual(
            bpins.get("profiles/hyundai/neev/kor/260902/porter-pins.json"),
            fmt.sha256(committed_pins_path.read_bytes()),
        )
        cpins = json.loads(committed_pins_path.read_text(encoding="utf-8"))
        self.assertEqual(len(cpins["files"]), 28)
        self.assertEqual(cpins["pack_sha256"], fmt.compute_porter_pack_sha256(cpins["files"]))

        members = {"files/porter/" + rel: (committed_pins_path.parent / "porter" / rel).read_bytes()
                   for rel in cpins["files"]}
        self.assertEqual(fmt.validate_porter_pins(members, cpins, base), cpins["pack_sha256"])
        stale = dict(members)
        stale["files/porter/fp/HKMC_GPM.ids"] = b"com/example/OldStale.smali fedcba9876543210\n"
        with self.assertRaisesRegex(ValueError, "porter"):
            fmt.validate_porter_pins(stale, cpins, base)
        altered = dict(members)
        key = "files/porter/delta/Bluetooth.delta"
        altered[key] = bytes([members[key][0] ^ 1]) + members[key][1:]
        with self.assertRaisesRegex(ValueError, "porter"):
            fmt.validate_porter_pins(altered, cpins, base)
        rel = key.removeprefix("files/porter/")
        repinned = dict(cpins, files=dict(cpins["files"]))
        repinned["files"][rel] = {"size": len(altered[key]), "sha256": fmt.sha256(altered[key])}
        with self.assertRaisesRegex(ValueError, "pack_sha256 불일치"):
            fmt.validate_porter_pins(altered, repinned, base)

    def test_reference_package_requires_approved_native_plans(self):
        from unittest import mock
        from tests.porting.native_package import build_native

        with tempfile.TemporaryDirectory() as td, tempfile.TemporaryDirectory() as empty:
            with mock.patch.object(os, "environ", dict(os.environ, DANPUNG_NATIVE_PLANS=empty)), \
                 self.assertRaises(FileNotFoundError) as missing:
                build_native(Path(td), "official-release", real_plans=True)
            path = Path(missing.exception.filename)
            self.assertTrue(path.is_relative_to(empty))
            self.assertEqual(path.name, "source_plan.json")

    def test_reference_package_reproducibly_includes_five_fragments_and_dex_pack(self):
        """커밋된 지문 팩 핀과 비공개 승인 조각을 그대로 사용해 같은 바이트의 Native ZIP을 반복 조립한다."""
        import package_format as fmt
        import vehicle_port
        from tests.porting.native_package import build_native, opened

        tier, built = "official-release", []
        for _ in range(2):
            with tempfile.TemporaryDirectory() as td:
                built.append(build_native(Path(td), tier, real_plans=True, committed_pins=True))
        self.assertEqual(*(files for files, _ in built))
        self.assertEqual(set(built[0][0]), {f"Danpung_{fmt.VERSION}_Native_Install.zip", fmt.SAFEMODE_NAME})

        package = opened(*built[0], tier)
        self.assert_d_runtime(package.outer, pins=package.pins)
        self.assertEqual((package.receipt["package_variant"], package.receipt["dex_engine"]), ("native", "exec"))
        inner = package.members
        self.assertEqual(
            inner["dp-manager/native-health.sh"],
            (vehicle_port.ROOT / "packaging/runtime/dp-manager/native-health.sh").read_bytes(),
        )
        meta_bytes = inner["NEMESIS.data"]
        self.assertIn(b"mode=restart", meta_bytes.partition(b"[service.2]\n")[2].split(b"\n[", 1)[0])
        self.assertIn(f"models={fmt.UNIVERSAL_MODELS}\n".encode("ascii"), meta_bytes)
        self.assertIn(b"*.KOR.*.V???.???.??????", meta_bytes)
        self.assertIn(b"variant=native", inner["BUILD"])
        with self.assertRaisesRegex(SystemExit, "observer requires mode=restart"):
            fmt.validate_nemesis_meta(meta_bytes.replace(b"mode=restart", b"mode=background"), inner)
        self.assert_base_patch_contract(inner, native_dex=True)
        self.assert_outer_sources(package.outer)
        meta = fmt.validate_nemesis_meta(meta_bytes, inner)
        self.assertEqual((meta["dex_engine"], meta["fast_delta_count"]), ("exec", 0))
        fmt.check_livepatch_scripts(inner, meta["hooks"])

    def test_neev_lanes_audit_and_runtime_only_repack(self):
        import package_format as fmt
        from tests.porting.native_package import build_native, native_package, repacked

        package = native_package()
        self.assert_d_runtime(package.outer, pins=package.pins)
        inner = package.members
        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            previous = work / "previous.zip"

            def rebuild(**options):
                return build_native(work / "again", **options)[0][package.name]

            old = {**inner, **{name: inner[name] + b"previous build"
                               for name in ("dp-manager/DanpungManager.apk", "bin/DCore")}}
            previous.write_bytes(repacked(package, old))
            self.assertEqual(rebuild(expected_patch_tools=[previous]), package.data)
            for name in ("bin/lp-danpung", fmt.DEX_NATIVE_TOOL):
                previous.write_bytes(repacked(package, {**old, name: old[name] + b"!"}))
                with self.subTest(changed=name), \
                     self.assertRaisesRegex(ValueError, f"expect-same-patch-tools.*{name}"):
                    rebuild(expected_patch_tools=[previous])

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
                rebuild(d_native_dir=products)

    def test_native_package_format_contracts(self):
        """Selector and size budgets, validate_nemesis_meta refusals and both executor tables of the Native package."""
        import package_format as fmt
        import package_usb
        from tests.porting.native_package import native_package

        self.assertEqual(fmt.LABEL, "danpung-" + fmt.VERSION)
        self.assertEqual(len(fmt.MULTI_VEHICLE_SELECTORS), 32)
        self.assertEqual(len(",".join(fmt.MULTI_VEHICLE_SELECTORS).encode("utf-8")), 1007)
        self.assertEqual(fmt.NATIVE_SELECTORS, fmt.V039_SELECTORS + ("*.KOR.*.V???.???.??????",))
        self.assertEqual(len(fmt.NATIVE_SELECTORS), 15)
        os_field = ",".join(fmt.NATIVE_SELECTORS)
        self.assertEqual(len(os_field.encode("utf-8")), 464)
        self.assertLessEqual(len(os_field.encode("utf-8")), fmt.META_OS_MAX)
        self.assertNotIn("[", os_field)
        self.assertNotIn("]", os_field)

        # meta.c glob_match folds ASCII case and treats only '*' and '?' as wildcards.
        globs = [
            re.compile(re.escape(selector).replace(r"\*", ".*").replace(r"\?", "."),
                       re.ASCII | re.IGNORECASE | re.DOTALL)
            for selector in fmt.NATIVE_SELECTORS
        ]

        def os_matches(product):
            return any(glob.fullmatch(product) for glob in globs)

        # NEMESIS admits every three-character generation. DCore then checks the digits and the model.
        for version in range(1000):
            product = f"CV.KOR.S5W_M.V{version:03d}.001.270101"
            self.assertTrue(os_matches(product), product)
        self.assertTrue(os_matches("cv.kor.s5w_m.v040.001.270101"))
        for product in ("CV.KOR.S5W_M.V0390.001.270101", "CV.EUR.S5W_M.V040.001.270101", "CV.KOR.S5W_M.V40.001.270101"):
            self.assertFalse(os_matches(product), product)
        self.assertEqual(fmt.MULTI_VEHICLE_MODELS, "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr")
        self.assertEqual(fmt.UNIVERSAL_MODELS, "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr,*_kr")
        self.assertEqual(len(fmt.UNIVERSAL_MODELS.encode("utf-8")), 42)

        members = native_package().members
        descriptor = members["NEMESIS.data"]
        # DANPUNG_LP_MANIFEST_V2: the Native DEX table names the rule index and has no ODEX rows; the slot is tiny.
        slot = fmt.extract_lp_manifest(members["bin/lp-danpung"])
        self.assertLess(len(slot), 256)
        self.assertEqual(slot.splitlines()[2:4], ["role=danpung", "table=files/lp/manifest-dex.txt"])
        table = fmt.lp_table(members, "danpung")
        self.assertEqual((table["rows"], table["porter_pack"]), ([], fmt.sha256(members[fmt.DEX_NATIVE_INDEX])))
        self.assertNotIn("dp-manager/common.sh", members)
        self.assertEqual(
            members["scripts/pre.sh"].splitlines(),
            [b"#!/system/bin/sh", b"chmod 0755 ./bin/DCore 2>/dev/null", b'exec ./bin/DCore hook pre "$@"'],
        )
        self.assertNotIn(b"/system/app/", members["scripts/pre.sh"])
        meta = fmt.validate_nemesis_meta(descriptor, members)
        self.assertEqual((meta["dex_engine"], meta["fast_delta_count"]), ("exec", 0))
        self.assertLess(meta["bytes"], fmt.META_USB_MAX_BYTES)
        fmt.check_livepatch_scripts(members, meta["hooks"])

        # W3 이후 모든 후보에 필수 JNI 라이브러리가 있어야 한다.
        without_libs = {k: v for k, v in members.items() if not k.startswith("files/lib/")}
        for wave in ("r2-w3", "r2-w4a", "r2-w4b", "0.9.7-r2", "0.9.7-r3", "0.9.7-r4"):
            build = members["BUILD"].replace(f"wave={fmt.WAVE}".encode(), f"wave={wave}".encode())
            with self.subTest(wave=wave), self.assertRaisesRegex(SystemExit, "libDLanes"):
                fmt.validate_nemesis_meta(descriptor, dict(without_libs, BUILD=build))

        # NEMESIS 1.18 uses this declaration to decide whether repair can be incremental.
        # A missing key is distinct from an explicit, empty set of external switches.
        self.assertEqual(descriptor.count(b"\nengine=exec\ninput=\n"), 13)
        self.assertEqual(descriptor.count(b"\ninput="), 13)
        executor = b"engine=exec\ninput=\ntool=bin/lp-dex-porter\nargs=odex HKMC_GPM"
        native = b"[patch.5]\ntarget=/system/app/HKMC_GPM.odex\n" + executor
        self.assertEqual(descriptor.count(native), 1)
        rule = fmt.DEX_NATIVE_RULES[0]
        for label, meta_bytes, change in (
            ("java engine", descriptor.replace(native, native.replace(
                executor, b"engine=dex\npack=files/porter\napp=HKMC_GPM")), {}),
            ("all undeclared", descriptor.replace(b"\ninput=\n", b"\n"), {}),
            ("partial declaration", descriptor.replace(b"\ninput=\n", b"\n", 1), {}),
            ("unexpected switch", descriptor.replace(b"\ninput=\n", b"\ninput=/data/fixture\n", 1), {}),
            ("delta tool", descriptor.replace(native, native.replace(b"lp-dex-porter", b"lp-danpung")), {}),
            ("java pack", descriptor, {"files/porter/ref/HKMC_GPM.res": b"x\n"}),
            ("library delta", descriptor, {"patches/libCarPlayCore.so.lpd": b"LPD1" + bytes(48)}),
            ("app delta", descriptor, {"patches/HKMC_GPM.12345678.lpd": b"LPD1" + bytes(48)}),
            ("changed rule", descriptor, {rule: members[rule][:-1] + b"\x01"}),
            ("changed porter", descriptor, {fmt.DEX_NATIVE_TOOL: members[fmt.DEX_NATIVE_TOOL] + b"x"}),
        ):
            with self.subTest(label), self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(meta_bytes, members | change)
        for label, change in self._v2_negative_cases(members, package_usb.template_engine()):
            with self.subTest(v2=label), self.assertRaises(SystemExit):
                fmt.validate_nemesis_meta(descriptor, change)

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
                "src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java",
                "src/dp-climate-binder/kr/danpung/dclimate/DClimateOem.java",
                "src/kr-projection-delete/DanpungProjectionDelete.java",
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
            approval = "src/kr-projection-delete/DanpungProjectionDelete.java"
            (root / approval).unlink()
            with self.assertRaisesRegex(ValueError, "DanpungProjectionDelete.java"):
                package_usb.d_native_sources(root)
            put(root / approval, approval.encode())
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
        receipt = {"package_variant": "native", "test_build": True}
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
                package_usb.check_same_patch_tools(members, {"package_variant": "native"}, [previous])

    def test_product_runtime_files_and_pre_sh_trampoline(self):
        """DCore pre-hook trampoline and packaging/files.json 24-member runtime contract."""
        import package_format as fmt

        pre_raw = (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes()
        self.assertEqual(
            pre_raw.splitlines(),
            [b"#!/system/bin/sh", b"chmod 0755 ./bin/DCore 2>/dev/null", b'exec ./bin/DCore hook pre "$@"'],
        )
        self.assertFalse((ROOT / "packaging/runtime/dp-manager/common.sh").exists())
        self.assertEqual(fmt.check_livepatch_scripts({"scripts/pre.sh": pre_raw}, ["scripts/pre.sh"]), ["scripts/pre.sh"])
        pkg_files = json.loads((ROOT / "packaging/files.json").read_text(encoding="utf-8"))
        self.assertEqual(len(pkg_files), 24)
        self.assertEqual(pkg_files["dp-manager/DEvBinder.jar"], "packaging/runtime/dp-manager/DEvBinder.jar")
        self.assertEqual(pkg_files["dp-manager/DClimateBinder.jar"], "packaging/runtime/dp-manager/DClimateBinder.jar")
        self.assertEqual(pkg_files["dp-manager/DTbtBinder.jar"], "packaging/runtime/dp-manager/DTbtBinder.jar")
        self.assertNotIn("dp-usbwifi/danpung-netlink-ap", pkg_files)
        for retired in ("common", "settings", "logfilter", "detailfilter", "pattern"):
            self.assertNotIn(f"dp-manager/{retired}.sh", pkg_files)

    def test_cp_history_resolve_installed_native_dir_and_lock(self):
        """The restored ARM folder belongs to one Native ZIP and chain. _loopback_port_lock serializes processes."""
        import package_format as fmt
        import cp_history_check

        with tempfile.TemporaryDirectory() as td:
            work = Path(td)
            chain_out = work / "chain-out"
            native_dir = chain_out / "package/installed-native-native"
            native_dir.mkdir(parents=True)
            receipt = {
                "package_variant": "native", "build_tier": "fast-test", "test_build": True, "native_test": True,
                "profile": fmt.OFFICIAL_PROFILES["neev"], "dex_engine": "exec", "native_rule_count": 14,
                "fast_delta_count": 0, "host_os": "linux", "qemu_arm_verified": True,
            }

            def archive(name, content):
                path = work / name
                path.write_bytes(fmt.make_zip({"BUILD_RECEIPT.json": json.dumps(content).encode("utf-8")}))
                return path

            native_zip = archive("native.zip", receipt)
            sha = fmt.sha256(native_zip.read_bytes())
            package = {
                "mode": "native-test-install-zip", "install_zips": {"native": {"sha256": sha}},
                "install_zip_sha256": sha,
                "dex_comparison": {"java_matches": len(fmt.OFFICIAL_PROFILES) * len(fmt.PORTER_APPS)},
            }

            def resolve(candidate, stage=package, **chain):
                (chain_out / "chain-receipt.json").write_text(json.dumps({
                    "host_os": "linux", "qemu_arm_verified": True, "native_test": True,
                    "stages": {"package": stage}, **chain}), encoding="utf-8", newline="\n")
                return cp_history_check.resolve_installed_native_dir(chain_out, candidate)

            self.assertEqual(resolve(native_zip), native_dir)
            self.assertEqual(resolve(""), native_dir)
            for label, candidate, options in (
                ("unknown variant", archive("unknown.zip", {"package_variant": "unknown"}), {}),
                ("no receipt fields", archive("empty.zip", {}), {}),
                ("fast", archive("fast.zip", {"package_variant": "fast"}), {}),
                ("other digest", archive("tampered.zip", dict(receipt, extra=1)), {}),
                ("other tier", archive("release.zip", {k: v for k, v in receipt.items()
                                                       if k not in ("native_test", "test_build")}
                                       | {"build_tier": "official-release"}), {}),
                ("unfinished comparison", native_zip, {"stage": dict(package, dex_comparison={"java_matches": 62})}),
                ("second archive", native_zip, {"stage": dict(package, install_zips={
                    "native": {"sha256": sha}, "fast": {"sha256": "0" * 64}})}),
            ):
                with self.subTest(label), self.assertRaises(ValueError):
                    resolve(candidate, **options)
            native_dir.rmdir()
            with self.assertRaises(ValueError):
                resolve(native_zip)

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

    def test_stale_backend_digest_rejected_for_porter_pins(self):
        """Stale or missing backend_sources_sha256 in porter-pins.json must fail."""
        import cp_history_check
        import package_format as fmt
        import vehicle_port

        ref_profile = json.loads(vehicle_port.REFERENCE.read_bytes())
        porter_dir = vehicle_port.REFERENCE.parent / "porter"
        porter_members = {}
        for app in fmt.PORTER_APPS:
            for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"):
                porter_members[f"files/porter/{rel}"] = (porter_dir / rel).read_bytes()
        pins = json.loads((vehicle_port.REFERENCE.parent / "porter-pins.json").read_bytes())
        live_sha = cp_history_check.backend_digest()

        # Missing or mismatched backend_sources_sha256 must fail when enforced
        missing_pins = {k: v for k, v in pins.items() if k != "backend_sources_sha256"}
        with self.assertRaisesRegex(ValueError, "backend_sources_sha256"):
            fmt.validate_porter_pins(porter_members, missing_pins, ref_profile,
                                     backend_sources_sha256=live_sha)
        stale_pins = dict(pins, backend_sources_sha256="0" * 64)
        with self.assertRaisesRegex(ValueError, "backend_sources_sha256"):
            fmt.validate_porter_pins(porter_members, stale_pins, ref_profile,
                                     backend_sources_sha256=live_sha)
        fresh_pins = dict(pins, backend_sources_sha256=live_sha)
        self.assertEqual(
            fmt.validate_porter_pins(porter_members, fresh_pins, ref_profile,
                                     backend_sources_sha256=live_sha),
            pins["pack_sha256"],
        )


class ManagerCarPlayModeTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("java"), "관리 앱 호스트 시험에 JDK가 필요합니다")
    def test_wireless_preferences_and_observed_mode(self):
        manager = ROOT / "toolchain/manager"
        src = manager / "app/src/kr/danpung/manager"
        with tempfile.TemporaryDirectory() as classes:
            from tools.build import javac
            javac(["-encoding", "UTF-8", "-d", classes,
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

    @unittest.skipUnless(sys.platform == "linux", "실제 NEMESIS 셸 시험은 Linux에서 실행")
    def test_stock_extract_labels_direct_mounts_without_tainting_stock_view(self):
        import package_usb
        import package_format as fmt

        kit = fmt.read_zip(package_usb.stock_extract())
        shell = os.getenv("MKSH") or shutil.which("mksh") or str(Path.home() / ".cache/danpung/privacy-mksh-R43/mksh")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            usb, system, view = root / "usb", root / "system", root / "view"
            for folder in (usb, system / "app", system / "lib", view / "lib", system / "onebin/abc_kr"):
                folder.mkdir(parents=True)
            (usb / "DANPUNG-STOCK-EXTRACT").write_bytes(kit["DANPUNG-STOCK-EXTRACT"])
            stock = view / "lib/libCarPlayCore.so"
            stock.write_bytes(b"library from read-only view")
            (system / "lib/libCarPlayCore.so").symlink_to("unavailable")
            (system / "app/HKMC_GPM.odex").write_bytes(b"patched gpm")
            (system / "app/HKMC_DiPO.odex").write_bytes(b"stock cp")
            (system / "onebin/abc_kr/featurexml.cfg").write_bytes(b"patched features")
            mounts = root / "mounts"
            mounts.write_text(f"x {view}/lib ext4 ro,noexec 0 0\n"
                              "x /system/app/HKMC_GPM.odex ext4 ro 0 0\n"
                              "x /system/app/HKMC_DiPO.odex.bak ext4 ro 0 0\n")
            stub = root / "nemesis"
            stub.write_text("#!/bin/sh\nprintf '%s\\n' '/system/app/HKMC_GPM.odex mounted' "
                            "'/system/lib/libCarPlayCore.so farmed' '/system/app/HKMC_DiPO.odex unmounted' "
                            "'/system/onebin/abc_kr/featurexml.cfg mounted'\n")
            stub.chmod(0o700)
            # Map external endpoints into the test root, keeping /system paths in the inventory.
            script = kit["NEMESIS.sh"].decode("utf-8")
            script = re.sub(r"^export PATH=.*$", "getprop() { echo 1; }\nsync() { :; }", script, flags=re.M)
            for key, path in (("SYS_ROOT", system), ("EX_STOCK_VIEW", view), ("EX_USB_ROOTS", usb),
                              ("EX_NEMESIS", stub), ("EX_AM", "/bin/true"), ("EX_PACKAGES_DB", root / "absent")):
                script = re.sub("^" + key + "=.*$", f'{key}="{path}"', script, flags=re.M)
            script = script.replace("/proc/mounts", str(mounts))
            script = script.replace("/data/data/", str(root / "data") + "/").replace("/storage/navi", str(root / "nav"))
            program = usb / "NEMESIS.sh"
            program.write_text(script, encoding="utf-8")
            rc = subprocess.run([shell, program], cwd=root, timeout=20, text=True, capture_output=True)
            self.assertEqual(rc.returncode, 0, rc.stderr)
            out = usb / "DANPUNG-STOCK"
            record = (out / "collected.txt").read_text(encoding="utf-8")
            self.assertEqual([line for line in record.splitlines() if line.startswith("patched ")], [
                "patched app/HKMC_GPM.odex", "patched onebin/abc_kr/featurexml.cfg"])
            self.assertIn("origins patched=2 unknown=0", record)
            self.assertIn("stock_view lib/libCarPlayCore.so", record)
            self.assertIn("패치 적용 경로에서 복사한 파일 2개", (out / "RESULT_KO.txt").read_text(encoding="utf-8"))
            self.assertEqual((out / "system/lib/libCarPlayCore.so").read_bytes(), stock.read_bytes())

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
