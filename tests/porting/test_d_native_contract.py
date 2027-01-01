# SPDX-License-Identifier: GPL-3.0-or-later
"""W0 설정·표시·Micro-ABI 계약을 기존 소비자와 독립 ARM32 레이아웃에서 검사한다."""
import copy
import hashlib
import importlib.util
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import tomllib
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
from tools import test_kit  # noqa: E402
from tools.d_native import contract


def schema():
    with contract.SCHEMA.open("rb") as stream:
        return tomllib.load(stream)


class NativeContract(unittest.TestCase):
    def test_layout_and_generated_source_bytes(self):
        contract.generate(check=True)
        abi = schema()["micro_abi"]
        self.assertEqual(abi["version"], 2)
        for name, magic, fields in (
            ("DTrampolineFooter", "DPTRMP02", ("Q", "I", "I", "Q", "i", "i")),
            ("DAnchorV2", "DPANCH02", ("Q", "I", "I", "I", "I", "I", "I")),
        ):
            layout = abi[name]
            self.assertEqual(layout["magic"], magic)
            offsets = [struct.calcsize("<" + "".join(fields[:n])) for n in range(len(fields))]
            self.assertEqual(layout["offsets"], offsets)
            self.assertEqual(layout["size"], struct.calcsize("<" + "".join(fields)))
            self.assertEqual((layout["size"], layout["align"]), (32, 8))
        self.assertEqual(abi["DAnchorV2"]["fields"][-1], "reserved:u32")

    def test_settings_and_casper_modes(self):
        doc = schema()
        settings = doc["settings"]
        self.assertEqual(settings["max_writable_property_bytes"], 31)
        self.assertTrue(all(len(key.encode()) <= 31 for key in settings["public"].values()))
        self.assertEqual(settings["file_cleanup_only"], ["persist.danpung.switch.autoenter"])
        defaults = contract.NATIVE.parents[1] / "packaging/runtime/files/settings-default.conf"
        for line in defaults.read_text(encoding="utf-8").splitlines():
            if line and not line.startswith("#"):
                key, value = line.split("=", 1)
                self.assertEqual(settings["defaults"].get(key), value, key)
        carplay = doc["carplay"]
        self.assertEqual(carplay["models"]["ax1_kr"], ["S0", "S1", "S2"])
        self.assertEqual(carplay["models"]["cvev_kr"], ["S0", "S1", "S2"])
        for key, value in {"wired": "S0", "wireless_climate_off": "S0",
                           "wireless_climate_on_theme_off": "S1",
                           "wireless_climate_on_theme_on": "S2"}.items():
            self.assertEqual(carplay[key], value)

    def test_settings_surface_preserves_aa_retires_idle_and_rejects_drift(self):
        from tools import package_format
        doc_r3 = copy.deepcopy(schema())
        contract.validate_settings(doc_r3["settings"])
        # 기존 설정 파일과 배포·개발 공통 내부 플래그의 경계가 겹치지 않아야 한다.
        settings = doc_r3["settings"]
        shipped = package_format.settings_contract(
            None, None, (ROOT / "packaging/runtime/files/settings-default.conf").read_bytes())
        self.assertEqual(shipped["public_defaults"], settings["defaults"])
        self.assertEqual(shipped["retired_properties"], settings["retired"])
        self.assertEqual((len(settings["public"]), len(settings["retired"])), (31, 24))
        self.assertEqual(shipped["cleanup_property_count"], 62)
        for field, value in (("defaults", "on"), ("public", "persist.danpung.nav.focus")):
            broken = copy.deepcopy(settings)
            broken[field]["knob_focus"] = value
            with self.assertRaisesRegex(ValueError, "지도 노브"):
                contract.validate_settings(broken)
        for field, value in (("defaults", "off"), ("public", "persist.danpung.proj.x")):
            broken = copy.deepcopy(settings)
            broken[field]["projection_climate"] = value
            with self.assertRaisesRegex(ValueError, "공통 프로젝션 공조"):
                contract.validate_settings(broken)
        for obsolete in ("tunnel_max_s", "tunnel_exit_s"):
            self.assertNotIn(obsolete, settings["public"])
            self.assertIn(obsolete, settings["retired"])
        self.assertEqual(shipped["internal_flags"], settings["internal"])
        self.assertTrue(shipped["internal_flags"].keys().isdisjoint(settings["public"]))
        for key, flag in settings["internal"].items():
            for field in ("property", "value"):
                broken = copy.deepcopy(settings)
                broken["internal"][key][field] += "x"
                with self.assertRaisesRegex(ValueError, "플래그"):
                    contract.validate_settings(broken)
        self.assertEqual(settings["public"]["aa_stock_lanes"], "persist.danpung.aa.lanes")
        self.assertEqual(settings["defaults"]["aa_stock_lanes"], "off")
        self.assertNotIn("always_lanes", settings["public"])
        self.assertNotIn("always_lanes", settings["defaults"])
        self.assertEqual(settings["retired"]["always_lanes"], "persist.danpung.lanes.always")
        self.assertNotIn("cp_vehicle", settings["public"])
        self.assertNotIn("cp_vehicle", settings["defaults"])
        self.assertEqual(settings["retired"]["cp_vehicle"], "persist.danpung.cp.vehicle")
        bad_missing = copy.deepcopy(doc_r3)
        bad_missing["settings"]["retired"].pop("detail_log")
        with self.assertRaisesRegex(ValueError, "31/6/24"):
            contract.validate_settings(bad_missing["settings"])
        bad_unretired = copy.deepcopy(doc_r3)
        bad_unretired["settings"]["public"]["cp_vehicle"] = bad_unretired["settings"]["retired"].pop("cp_vehicle")
        bad_unretired["settings"]["defaults"]["cp_vehicle"] = "on"
        with self.assertRaisesRegex(ValueError, "31/6/24"):
            contract.validate_settings(bad_unretired["settings"])
        bad_wrong_key = copy.deepcopy(doc_r3)
        bad_wrong_key["settings"]["public"]["detail_log"] = bad_wrong_key["settings"]["retired"].pop("detail_log")
        bad_wrong_key["settings"]["defaults"]["detail_log"] = "off"
        bad_wrong_key["settings"]["retired"]["log"] = bad_wrong_key["settings"]["public"].pop("log")
        bad_wrong_key["settings"]["defaults"].pop("log")
        with self.assertRaisesRegex(ValueError, "31/6/24"):
            contract.validate_settings(bad_wrong_key["settings"])

    def test_contract_rejects_existing_client_op_drift(self):
        doc = schema()
        ops = doc["dcc4"]["ops"]
        ops["SET_FAN"], ops["SET_STEER_HEAT"] = ops["SET_STEER_HEAT"], ops["SET_FAN"]
        with patch.object(contract.tomllib, "load", return_value=doc):
            with self.assertRaisesRegex(ValueError, "기존 호출 번호"):
                contract.render()

    def test_climate_hello_build_hash(self):
        literal = "0x" + contract.climate_hash()
        self.assertIn(f"BUILD_HASH = {literal}L;", contract.CLIENT.read_text(encoding="utf-8"))
        self.assertIn(f"BUILD_HASH = {literal}L;", contract.BINDER.read_text(encoding="utf-8"))
        self.assertIn(f"BUILD_HASH: u64 = {literal};", contract.CONTRACT_RUST.read_text(encoding="utf-8"))

    def test_climate_hash_follows_the_server_sources_only(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for source in contract.CLIMATE_SOURCES:
                copy_of = shutil.copytree if (ROOT / source).is_dir() else shutil.copy2
                (root / source).parent.mkdir(parents=True, exist_ok=True)
                copy_of(ROOT / source, root / source)
            now = contract.climate_hash()
            self.assertEqual(contract.climate_hash(root), now)
            self.assertRegex(now, "^[0-9a-f]{16}$")
            # 앱 쪽 소스, 제품 버전과 실행 중 생긴 캐시는 값에 들어가지 않는다.
            for rel in ("src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java", "packaging/release.json",
                        "src/d-native/crates/d-aa/src/lib.rs", "src/dp-climate-binder/__pycache__/build.cpython-313.pyc"):
                (root / rel).parent.mkdir(parents=True, exist_ok=True)
                (root / rel).write_bytes(b"changed")
                self.assertEqual(contract.climate_hash(root), now, rel)
            server = ("src/d-native/schema/danpung_contract.toml", "src/d-native/crates/d-climate-wire/src/lib.rs",
                      "src/d-native/crates/d-core/src/climate/server.rs",
                      "src/d-native/crates/d-wireless/src/climate_binder.rs", contract.BINDER_SOURCE,
                      "src/dp-climate-binder/kr/danpung/dclimate/DClimateOem.java")
            for rel in server:
                path = root / rel
                data = path.read_bytes()
                path.write_bytes(data + b"\n")
                self.assertNotEqual(contract.climate_hash(root), now, rel)
                path.write_bytes(data)
            (root / server[1]).rename(root / server[1].replace("lib.rs", "moved.rs"))
            self.assertNotEqual(contract.climate_hash(root), now)
            shutil.rmtree(root / contract.CLIMATE_SOURCES[-1])
            with self.assertRaisesRegex(ValueError, "dp-climate-binder"):
                contract.climate_hash(root)

    def test_a_release_bump_changes_no_source_digest(self):
        """버전만 올린 커밋은 규칙, D-native와 변환기를 다시 만들 이유가 없다. 백엔드와 D-native의 소스 지문이 그대로여야 한다."""
        probe = """if True:
            import importlib.util, json, sys
            from pathlib import Path
            root = Path(sys.argv[1])
            sys.path[:0] = [str(root / "tools"), str(root / "toolchain/chain"), str(root / "tools/d_native")]
            import contract, cp_history_check, package_format
            spec = importlib.util.spec_from_file_location("build_d_native", root / "tools/build-d-native.py")
            build = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(build)
            print(json.dumps([package_format.PACKAGE_VERSION, cp_history_check.backend_digest(root), build.d_native_source_digest(root),
                              cp_history_check.source_digest(root), [text for _, text in sorted(contract.render().items())]]))
        """
        names = subprocess.run(["git", "-C", str(ROOT), "ls-files", "-z", "--", "src", "third_party", "tools", "toolchain", "packaging"],
                               capture_output=True, check=True).stdout.decode("utf-8").split("\0")[:-1]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "repo"
            for name in names:
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(ROOT / name, root / name)

            def digests(version):
                (root / "packaging/release.json").write_text(json.dumps({"version": version}), encoding="utf-8")
                done = subprocess.run([sys.executable, "-B", "-c", probe, str(root)], capture_output=True, text=True, encoding="utf-8")
                self.assertEqual(done.returncode, 0, done.stderr)
                package, backend, native, sources, generated = json.loads(done.stdout)
                self.assertEqual(package, version.replace("-r", "."))
                return (backend, native, generated), sources
            now, sources = digests("1.0.4-r1")
            bumped, other = digests("9.9.9-r9")
            self.assertEqual(bumped, now)
            self.assertNotEqual(other, sources)  # 엄격 회귀의 영수증은 버전마다 다르다.
            (root / "src/d-native/crates/d-common/src/lib.rs").write_text("// changed", encoding="utf-8")
            self.assertNotEqual(digests("9.9.9-r9")[0], now)

    def test_generator_writes_and_checks_the_java_value(self):
        with tempfile.TemporaryDirectory() as temporary:
            client = Path(temporary) / "DCoreClimateClient.java"
            current = contract.CLIENT.read_text(encoding="utf-8")
            digest = contract.climate_hash()
            client.write_bytes(current.replace(digest, "0123456789abcdef").encode("utf-8"))
            with patch.object(contract, "CLIENT", client):
                with self.assertRaisesRegex(ValueError, "DCoreClimateClient.java"):
                    contract.generate(check=True)
                self.assertEqual(contract.render()[client], current)
                client.write_bytes(current.replace(" BUILD_HASH = 0x", " OTHER = 0x").encode("utf-8"))
                with self.assertRaisesRegex(ValueError, "BUILD_HASH"):
                    contract.render()

    def test_binder_stamp_is_verified_but_never_hashes_itself(self):
        with tempfile.TemporaryDirectory() as temporary:
            target = Path(temporary) / contract.BINDER.name
            text = contract.BINDER.read_text(encoding="utf-8")
            target.write_bytes(text.replace(contract.climate_hash(), "0123456789abcdef").encode("utf-8"))
            with patch.object(contract, "BINDER", target):
                with self.assertRaisesRegex(ValueError, "DClimateProtocol.java"):
                    contract.generate(check=True)
                self.assertEqual(contract.render()[target], text)

    def test_dcb1_methods_match_java_oem_bindings(self):
        # 차량의 독립 Binder가 결속하는 DClimateProtocol.METHODS와
        # d-climate-wire MethodId 표가 같은 순서(HELLO.abi_ok_mask 비트 순서)·이름·서명이어야 한다.
        java = (ROOT / "src/dp-climate-binder/kr/danpung/dclimate/DClimateProtocol.java").read_text(encoding="utf-8")
        # Independent frozen oracle. BinderJvmTest verifies the *actual*
        # JNI rows in this order, including their Java descriptors.
        frozen = (ROOT / "tests/climate/dcb/oem_v2.tsv").read_text(encoding="ascii")
        expected = [(int(mid, 16), name, sig) for mid, name, sig in
                    (line.split("\t") for line in frozen.splitlines())]
        self.assertIn("static final Method[] METHODS = catalog();", java)
        self.assertIn("write(3,24,0,null,abi,services)", java)
        binding = (contract.NATIVE / "crates/d-wireless/src/climate_binder.rs").read_text(encoding="utf-8")
        self.assertIn("abi_ok_mask: x as u64", binding)
        self.assertIn("service_caps: y as u64", binding)
        self.assertIn("Dcb1::decode(packet)", binding)
        rust = (contract.NATIVE / "crates/d-climate-wire/src/oem.rs").read_text(encoding="utf-8")
        table = rust.split("method_table! {", 1)[1].split("\n}", 1)[0]
        actual = []
        for service, rows in re.findall(r'(\w+)\s*\{([^{}]*)\}', table):
            for mid, direction, argc, name, sig in re.findall(
                    r'\w+\s*=\s*0x([0-9a-f]{4})\s*,\s*(true|false)\s*,\s*(\d+)\s*,\s*"(\w+)"\s*,\s*"([^"]+)"', rows):
                self.assertEqual(direction == "true", sig.endswith(")V"), name)
                self.assertEqual(int(argc), sig.split(")")[0].count("I"), name)
                actual.append((int(mid, 16), name, sig))
        self.assertEqual(actual, expected)
        ids = [mid for mid, _, _ in expected]
        self.assertEqual(ids, sorted(set(ids)))
        self.assertEqual(len(ids), 46)
        self.assertLessEqual(len(ids), 64)
        # 캐스퍼 B-CAN 시트 백엔드: BCM 사양·상태·4좌석/프로필 요청과 VR 앞좌석 단수 명령·운전석/동승석 사양.
        for mid, name, sig in ((0x0202, "getDrvSeatHeatOption", "()I"), (0x0209, "getRRSeatHeatState", "()I"),
                               (0x020a, "requestSeatHeaterVentInfo", "(IIII)V"),
                               (0x020b, "requestHeatingSeatProfileCmd", "(IIIIIIII)V"),
                               (0x0803, "set_FLSeatHeatVRcmd_Cmd_AVN", "(I)V"),
                               (0x0804, "set_FRSeatHeatVRcmd_Cmd_AVN", "(I)V"),
                               (0x0805, "get_VR_SeatDrv_Option", "()I"),
                               (0x0806, "getVRStatus", "(I)I")):
            self.assertIn((mid, name, sig), expected)
        oem = (ROOT / "src/dp-climate-binder/kr/danpung/dclimate/DClimateOem.java").read_text(encoding="utf-8")
        self.assertIn("mask |= 1L << i;", oem)
        self.assertNotIn("mask |= 1 << i;", oem)

    def test_dcc4_reply_words_reasons_and_moving_mask_match_java(self):
        client = (ROOT / "src/kr-lanes/DanpungAaClimateClient.java").read_text(encoding="utf-8")
        server = (ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java").read_text(encoding="utf-8")
        wire = (contract.NATIVE / "crates/d-climate-wire/src/dcc4.rs").read_text(encoding="utf-8")
        words = re.findall(r"pub const (\w+): usize = (\d+);", wire)
        self.assertCountEqual([int(value) for _, value in words], range(schema()["dcc4"]["reply_words"]))
        for name, value in words:
            self.assertRegex(client, rf"\b{name}\s*=\s*{value}\b")
        self.assertIn("pub const WHY: usize = TEMP_HALF_C;", wire)
        self.assertRegex(server, r"\bWHY\s*=\s*1\b")
        reasons = re.findall(r"pub const (ANSWERED|WHY_\w+): i32 = (\d+);", wire)
        self.assertCountEqual([int(value) for _, value in reasons], range(12))
        for name, value in reasons:
            self.assertRegex(server, rf"\b{name}\s*=\s*{value}\b")
        mask = int(re.search(r"MOVING_OPS: u64 = (0x[\da-f_]+)_u64;", wire)[1], 16)
        for java in (client, server):
            self.assertEqual(mask, int(re.search(r"MOVING_OPS\s*=\s*(0x[\da-f]+)L", java)[1], 16))

    def test_declared_lints_apply_to_each_tier_a_crate(self):
        with (contract.NATIVE / "Cargo.toml").open("rb") as stream:
            workspace = tomllib.load(stream)
        denied = workspace["workspace"]["lints"]["clippy"]
        for lint in ("unwrap_used", "expect_used", "indexing_slicing", "arithmetic_side_effects",
                     "panic", "todo", "unimplemented"):
            self.assertEqual(denied[lint], "deny")
        for member in workspace["workspace"]["members"]:
            crate = contract.NATIVE / member
            with (crate / "Cargo.toml").open("rb") as stream:
                manifest = tomllib.load(stream)
            if manifest["package"]["name"] == "d-core":
                continue
            self.assertIs(manifest["lints"]["workspace"], True)
            self.assertIn("#![no_std]", (crate / "src/lib.rs").read_text(encoding="utf-8").splitlines())


def _posix_from_windows_drive(raw):
    """Windows 드라이브 경로(C:/... 또는 C:\\...)를 WSL /mnt/<drive>/... 경로로 변환한다."""
    if re.match(r"^[A-Za-z]:[/\\]", raw):
        converted = f"/mnt/{raw[0].lower()}/" + raw[3:].replace("\\", "/")
        if os.name == "nt" or Path(f"/mnt/{raw[0].lower()}").is_dir():
            return converted
        if shutil.which("wslpath"):
            proc = subprocess.run(["wslpath", "-u", raw], capture_output=True, text=True, check=False)
            if proc.returncode == 0 and proc.stdout.strip():
                return proc.stdout.strip()
        return converted
    return raw


def _git_common_dir(root=ROOT):
    if shutil.which("git"):
        proc = subprocess.run(["git", "-C", str(root), "rev-parse", "--path-format=absolute", "--git-common-dir"],
                              capture_output=True, text=True, check=False)
        if proc.returncode == 0 and proc.stdout.strip():
            return Path(proc.stdout.strip())
    dotgit = root / ".git"
    try:
        is_dotgit_file = dotgit.is_file()
    except OSError:
        is_dotgit_file = False
    if is_dotgit_file:
        try:
            line = dotgit.read_text(encoding="utf-8", errors="replace").strip()
        except OSError:
            return None
        if line.startswith("gitdir:"):
            raw = line.removeprefix("gitdir:").strip()
            if os.name != "nt":
                raw = _posix_from_windows_drive(raw)
            gitdir = Path(raw)
            if not gitdir.is_absolute():
                try:
                    gitdir = (root / gitdir).resolve()
                except OSError:
                    gitdir = root / gitdir
            commondir = gitdir / "commondir"
            try:
                has_commondir = commondir.is_file()
            except OSError:
                has_commondir = False
            if has_commondir:
                try:
                    rel = commondir.read_text(encoding="utf-8", errors="replace").strip()
                except OSError:
                    rel = ""
                if rel:
                    if os.name != "nt":
                        rel = _posix_from_windows_drive(rel)
                    target = Path(rel)
                    if target.is_absolute():
                        return target
                    try:
                        return (gitdir / target).resolve()
                    except OSError:
                        return gitdir / target
            if gitdir.parent.name == "worktrees":
                return gitdir.parents[1]
            return gitdir
    return None


def vault():
    if supplied := os.environ.get("DANPUNG_TEST_VAULT"):
        return Path(supplied)
    if supplied := os.environ.get("DANPUNG_PRIVATE"):
        return Path(supplied)
    common = _git_common_dir(ROOT)
    repos = (common.parent, ROOT) if common else (ROOT,)
    candidates = [repo.with_name(repo.name + "-private") for repo in repos]
    for candidate in candidates:
        try:
            if candidate.is_dir():
                return candidate
        except OSError:
            continue
    return candidates[0]


def find_cargo(home=None, path=None):
    """PATH, ~/.cargo/bin, ~/.cache/danpung/rust-*/bin 순으로 cargo 실행 파일을 찾는다."""
    found = shutil.which("cargo", path=path)
    if found:
        return Path(found)
    base = Path.home() if home is None else Path(home)
    suffix = ".exe" if os.name == "nt" else ""
    candidates = [
        base / ".cargo" / "bin" / ("cargo" + suffix),
        *sorted((base / ".cache" / "danpung").glob(f"rust-*/bin/cargo{suffix}"), reverse=True),
    ]
    for candidate in candidates:
        if candidate.is_file() and (candidate.parent / ("rustc" + suffix)).is_file():
            return candidate
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    return None


def hid_axes(data, offset):
    """HID 짧은 항목을 첫 최상위 컬렉션 끝까지 읽어 Generic Desktop X/Y의 (논리 최소, 최대, 비트)를 돌려준다."""
    axes, state, usages, depth, pos = {}, {}, [], 0, offset
    while pos < len(data):
        prefix = data[pos]
        size = (0, 1, 2, 4)[prefix & 3]
        value = int.from_bytes(data[pos + 1:pos + 1 + size], "little")
        signed = value - (1 << (8 * size)) if size and value >> (8 * size - 1) else value
        pos += 1 + size
        tag = prefix & 0xfc
        if tag == 0x04:
            state["page"] = value
        elif tag == 0x08:
            usages.append((state.get("page"), value))
        elif tag == 0x14:
            state["min"] = signed
        elif tag == 0x24:
            state["max"] = signed if state.get("min", 0) < 0 else value
        elif tag == 0x74:
            state["bits"] = value
        elif tag == 0x80:
            for page, usage in usages:
                if page == 0x01 and usage in (0x30, 0x31):
                    axes["XY"[usage - 0x30]] = (state["min"], state["max"], state["bits"])
            usages = []
        elif tag == 0xa0:
            depth += 1
            usages = []
        elif tag == 0xc0:
            depth -= 1
            if depth == 0:
                return axes
    raise AssertionError("HID 컬렉션이 닫히지 않음")


class CasperDisplayContract(unittest.TestCase):
    def ax1(self):
        return schema()["carplay"]["display"]["ax1_kr"]

    def test_policy_and_settings_toggles(self):
        ax1 = self.ax1()
        self.assertEqual((ax1["pixels"], ax1["physical"], ax1["split_screen_basis"]),
                         ("stock_displays0", "virtual_mm_grid", "Height"))
        self.assertEqual((ax1["touch_logical_min"], ax1["touch_logical_max"], ax1["touch_report_bits"]), (0, 32767, 16))
        self.assertIs(ax1["touch_inverse_transform"], False)
        internal = schema()["settings"]["internal"]
        self.assertEqual([internal[ax1[k]]["property"] for k in ("mode_climate_setting", "mode_theme_setting")],
                         ["persist.danpung.cp.climate", "persist.danpung.cp.theme"])
        generated = contract.CONTRACT_RUST.read_text(encoding="utf-8")
        self.assertIn("pub const MODE_CLIMATE_SETTING: Setting = settings::CP_CLIMATE;", generated)
        self.assertIn("pub const TOUCH_LOGICAL_MAX: u32 = 32767;", generated)

    def test_reference_facts_match_repository_sources(self):
        ax1 = self.ax1()
        side = (ROOT / "src/kr-lanes/DanpungAaSide.java").read_text(encoding="utf-8")
        (pw, ph), (sw, sh) = ax1["panel_pixels"], ax1["gpm_surface_pixels"]
        self.assertIn(f"Casper ax1_kr: {pw}x{ph} panel @{ax1['panel_dpi']}dpi, GPM SurfaceView {sw}x{sh}", side)
        for model in ("neev", "ax1", "nx4", "ceev"):
            profile = json.loads((ROOT / f"profiles/hyundai/{model}/kor/260902/profile.json").read_text(encoding="utf-8"))
            self.assertEqual(profile["stock"][ax1["touch_stock_file"]]["sha256"], ax1["touch_stock_sha256"], model)
        geometry = contract.geometry_facts()
        self.assertEqual(geometry["setting"], (ax1["physical_mm_setting_min"], ax1["physical_mm_setting_max"]))
        self.assertIn(ax1["split_screen_basis"], geometry["basis"])

    def test_stock_touch_descriptor_when_vault_available(self):
        ax1 = self.ax1()
        explicit = bool(os.environ.get("DANPUNG_TEST_VAULT") or os.environ.get("DANPUNG_PRIVATE"))
        path = vault() / "stock/hyundai/ax1/kor/260902/system" / ax1["touch_stock_file"]
        try:
            exists = path.is_file()
        except OSError:
            if explicit:
                raise
            self.skipTest("캐스퍼 순정 libCarPlayUtils.so 자동 탐색 경로에 접근할 수 없습니다")
        if not exists:
            self.skipTest("캐스퍼 순정 libCarPlayUtils.so 대조에는 DANPUNG_TEST_VAULT가 필요합니다")
        try:
            data = path.read_bytes()
        except OSError:
            if explicit:
                raise
            self.skipTest("캐스퍼 순정 libCarPlayUtils.so 자동 탐색 경로를 읽을 수 없습니다")
        self.assertEqual(hashlib.sha256(data).hexdigest(), ax1["touch_stock_sha256"])
        offset = ax1["touch_hid_descriptor_offset"]
        # Digitizer(0x0d) Touch Screen(0x04) Application 컬렉션
        self.assertEqual(data[offset:offset + 6], bytes.fromhex("050d0904a101"))
        expected = (ax1["touch_logical_min"], ax1["touch_logical_max"], ax1["touch_report_bits"])
        self.assertEqual(hid_axes(data, offset), {"X": expected, "Y": expected})

    def test_contract_rejects_display_drift(self):
        drifts = {
            "split_screen_basis": "Width", "touch_logical_max": 65535, "touch_report_bits": 15,
            "touch_inverse_transform": True, "physical_mm_step": 10, "physical_mm_setting_max": 405,
            "physical_mm_reported_max": 1000, "pixels": "scaled", "mode_theme_setting": "cp_appearance",
            "touch_stock_sha256": "8BBB", "gpm_surface_pixels": [1300, 720],
            # 참고 사실은 형식이 아니라 값으로 고정된다(순정 지문·기술자 위치·패널·SurfaceView).
            "panel_dpi": 160, "panel_pixels": [1920, 720], "touch_hid_descriptor_offset": 0x1234,
            "touch_stock_file": "lib/libCarPlayCore.so",
            # 0 == False, True == 1처럼 파이썬 비교로 섞이는 형식 바꿈도 거부한다.
            "touch_logical_min": False, "touch_inverse_transform": 0, "physical_mm_reported_min": True,
        }
        drifts["touch_stock_sha256 (zero)"] = "0" * 64
        drifts["gpm_surface_pixels (AA 800x465)"] = [800, 465]
        drifts["gpm_surface_pixels (bool)"] = [1200, True]
        drifts["physical_mm_step (float)"] = 5.0
        for label, value in drifts.items():
            doc = copy.deepcopy(schema())
            doc["carplay"]["display"]["ax1_kr"][label.split(" ")[0]] = value
            with self.subTest(key=label), patch.object(contract.tomllib, "load", return_value=doc):
                with self.assertRaisesRegex(ValueError, "ax1_kr"):
                    contract.render()

    def test_contract_rejects_display_key_set_drift(self):
        """화소 수치를 새 키로 지어 넣거나, 키를 빼거나, 순서를 바꾸면 생성 전에 거부한다."""
        extras = {"width_pixels": 800, "height_pixels": 480, "displays0_pixels": [800, 480], "unknown_extra": 7}
        for key, value in extras.items():
            doc = copy.deepcopy(schema())
            doc["carplay"]["display"]["ax1_kr"][key] = value
            with self.subTest(extra=key), patch.object(contract.tomllib, "load", return_value=doc):
                with self.assertRaisesRegex(ValueError, re.escape(f"ax1_kr 표시 계약 키 집합 불일치: ['{key}']")):
                    contract.render()
        for key in ("panel_dpi", "touch_hid_descriptor_offset", "pixels"):
            doc = copy.deepcopy(schema())
            del doc["carplay"]["display"]["ax1_kr"][key]
            with self.subTest(missing=key), patch.object(contract.tomllib, "load", return_value=doc):
                with self.assertRaisesRegex(ValueError, re.escape(f"ax1_kr 표시 계약 키 집합 불일치: ['{key}']")):
                    contract.render()
        doc = copy.deepcopy(schema())
        ax1 = doc["carplay"]["display"]["ax1_kr"]
        doc["carplay"]["display"]["ax1_kr"] = dict(reversed(list(ax1.items())))
        with patch.object(contract.tomllib, "load", return_value=doc):
            with self.assertRaisesRegex(ValueError, "ax1_kr 표시 계약 키 집합 불일치"):
                contract.render()
        self.assertEqual(tuple(self.ax1()), contract.AX1_DISPLAY_KEYS)
        # 화소 키는 정책 이름(pixels)과 참고 사실 두 개뿐이며 CarPlay displays[0] 수치 키는 없다.
        self.assertEqual({k for k in contract.AX1_DISPLAY_KEYS if "pixel" in k},
                         {"pixels", "panel_pixels", "gpm_surface_pixels"})

    def test_contract_rejects_mode_table_drift(self):
        doc = copy.deepcopy(schema())
        doc["carplay"]["wireless_climate_on_theme_off"] = "S2"
        with patch.object(contract.tomllib, "load", return_value=doc):
            with self.assertRaisesRegex(ValueError, "S0/S1/S2"):
                contract.render()

    def test_generated_rust_module_is_declared_and_checked(self):
        lib = (contract.NATIVE / "crates/d-common/src/lib.rs").read_text(encoding="utf-8")
        self.assertIn("pub mod contract_generated;", lib.splitlines())
        rendered = contract.render()
        self.assertEqual(set(rendered), {contract.HEADER, contract.RUST, contract.CONTRACT_RUST, contract.CLIENT, contract.BINDER})
        text = rendered[contract.CONTRACT_RUST]
        for module in ("settings", "settings_txn", "dcc4", "climate_wire", "carplay", "d_modules"):
            self.assertRegex(text, rf"(?m)^pub mod {module} \{{$")
        self.assertNotRegex(text, r"\.unwrap\(|\.expect\(|panic!|\[[a-z_]+\]")
        self.assertNotIn("\r", text)

    def test_generated_rust_module_compiles_and_passes(self):
        """생성 상수 모듈을 실제 d-common 크레이트로 컴파일하고 tests/contract.rs를 돌린다."""
        if test_kit.using():
            proc = subprocess.run([test_kit.program("bin/contract")], capture_output=True, text=True, timeout=900)
        elif (cargo := find_cargo()) is None:
            self.skipTest("호스트 cargo가 없어 d-common 계약 시험을 건너뜁니다")
        else:
            env = dict(os.environ, CARGO_TARGET_DIR=str(Path(tempfile.gettempdir()) / "dp-d-common-contract-target"),
                       PATH=os.pathsep.join(filter(None, (str(cargo.parent), os.environ.get("PATH")))))
            rustc = cargo.with_name("rustc.exe" if os.name == "nt" else "rustc")
            if rustc.is_file():
                env["RUSTC"] = str(rustc)
            proc = subprocess.run([str(cargo), "test", "--offline", "--locked", "-p", "d-common", "--test", "contract",
                                   "--manifest-path", str(contract.NATIVE / "Cargo.toml")],
                                  capture_output=True, text=True, encoding="utf-8", errors="replace", env=env,
                                  timeout=900)
        output = proc.stdout + proc.stderr
        if proc.returncode and re.search(r"linker `[^`]+` not found", output):
            self.skipTest("호스트 링커가 없어 d-common 계약 시험을 건너뜁니다")
        self.assertEqual(proc.returncode, 0, output[-4000:])
        for name in ("settings_surface_is_writable_and_unique", "transaction_and_wire_constants",
                     "carplay_modes_follow_cp_climate_and_cp_theme", "casper_display_contract",
                     "d_modules_surface_is_canonical_and_unique"):
            self.assertRegex(output, rf"test {name} \.\.\. ok", output[-4000:])

    def test_wsl_vault_and_cargo_discovery_helpers(self):
        self.assertEqual(_posix_from_windows_drive("E:/work/sample-repo/.git/worktrees/wt-alpha"),
                         "/mnt/e/work/sample-repo/.git/worktrees/wt-alpha")
        self.assertEqual(_posix_from_windows_drive(r"D:\Work\Danpung\.git"), "/mnt/d/Work/Danpung/.git")
        suffix = ".exe" if os.name == "nt" else ""
        with tempfile.TemporaryDirectory(prefix="dp-cargo-find-") as td:
            home = Path(td)
            cached = home / ".cache/danpung/rust-1.98.1/bin"
            cached.mkdir(parents=True)
            (cached / ("cargo" + suffix)).write_bytes(b"")
            (cached / ("rustc" + suffix)).write_bytes(b"")
            self.assertEqual(find_cargo(home=home, path=""), cached / ("cargo" + suffix))
            user_bin = home / ".cargo/bin"
            user_bin.mkdir(parents=True)
            (user_bin / ("cargo" + suffix)).write_bytes(b"")
            (user_bin / ("rustc" + suffix)).write_bytes(b"")
            self.assertEqual(find_cargo(home=home, path=""), user_bin / ("cargo" + suffix))

    def test_git_common_dir_falls_back_on_commondir_oserror(self):
        with tempfile.TemporaryDirectory(prefix="dp-git-common-") as td:
            base = Path(td)
            repo_git = base / "repo/.git"
            wt_git = repo_git / "worktrees/wt1"
            wt_git.mkdir(parents=True)
            (wt_git / "commondir").write_text("../..\n", encoding="utf-8")
            worktree = base / "wt1"
            worktree.mkdir()
            (worktree / ".git").write_text(f"gitdir: {wt_git}\n", encoding="utf-8")
            real_read_text = Path.read_text

            def deny_commondir(path_self, *args, **kwargs):
                if path_self.name == "commondir":
                    raise PermissionError("ACL denied")
                return real_read_text(path_self, *args, **kwargs)

            with patch.object(shutil, "which", return_value=None), patch.object(Path, "read_text", deny_commondir):
                self.assertEqual(_git_common_dir(worktree), repo_git)

    def test_stock_touch_descriptor_skips_on_auto_vault_permission_error(self):
        with tempfile.TemporaryDirectory(prefix="dp-vault-acl-") as td:
            fake_vault = Path(td)
            stock_rel = Path("stock/hyundai/ax1/kor/260902/system") / self.ax1()["touch_stock_file"]
            stock_file = fake_vault / stock_rel
            stock_file.parent.mkdir(parents=True)
            stock_file.write_bytes(b"placeholder")
            real_read_bytes = Path.read_bytes

            def deny_stock(path_self):
                if path_self == stock_file:
                    raise PermissionError("ACL denied")
                return real_read_bytes(path_self)

            clean_env = {k: v for k, v in os.environ.items() if k not in {"DANPUNG_TEST_VAULT", "DANPUNG_PRIVATE"}}
            # Replacing a process-wide environment clears empty values in Windows
            # child processes. Replace the mapping without touching the OS environment.
            with patch.object(os, "environ", clean_env), \
                 patch.object(sys.modules[__name__], "vault", return_value=fake_vault), \
                 patch.object(Path, "read_bytes", deny_stock):
                with self.assertRaises(unittest.SkipTest):
                    self.test_stock_touch_descriptor_when_vault_available()

            explicit_env = dict(clean_env, DANPUNG_TEST_VAULT=str(fake_vault))
            with patch.object(os, "environ", explicit_env), \
                 patch.object(Path, "read_bytes", deny_stock):
                with self.assertRaises(PermissionError):
                    self.test_stock_touch_descriptor_when_vault_available()


class DCoreBuildLabel(unittest.TestCase):
    def test_default_label_keeps_pinned_metadata_and_rejects_unsafe_labels(self):
        # tools/build.py와 같은 모듈 이름 "build"를 피해 파일 경로로 독립 적재한다.
        spec = importlib.util.spec_from_file_location("danpung_d_native_build", ROOT / "tools/d_native/build.py")
        d_build = importlib.util.module_from_spec(spec)
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
        try:
            spec.loader.exec_module(d_build)
        finally:
            sys.path.remove(str(ROOT / "toolchain/chain"))
        self.assertEqual(d_build.PRODUCT_NAMES, ("libDLanes.so", "libDCarPlay.so", "libDAA.so", "libDWireless.so", "bin/DCore"))
        self.assertEqual(d_build.dcore_metadata(), "-Cmetadata=danpung_dcore_" + d_build.DEFAULT_WAVE)
        # 심볼 라벨은 제품 버전이 아니다. 이 값이 바뀌면 코드가 같아도 배포 바이트가 달라진다.
        self.assertEqual(d_build.DEFAULT_WAVE, "104r0")
        with self.assertRaises(ValueError):
            d_build.dcore_metadata("danpung-1.0.4-r0")
        self.assertEqual(d_build.dcore_metadata("w1a"), "-Cmetadata=danpung_dcore_w1a")
        for label in ("", "W1", "w1 a", "w1-a", "_w1", "w" * 33, "w1\n", None):
            with self.subTest(label=label), self.assertRaises(ValueError):
                d_build.dcore_metadata(label)
        # 0.9.7-r3: WSL Linux 단일 호스트 빌드 전환(Windows 이중 빌드 및 carplay_direct 우회 제거).
        d_build_src = (ROOT / "tools/d_native/build.py").read_text(encoding="utf-8")
        for removed in ("carplay_direct", "CARPLAY_CRATES", "verify_carplay_graph"):
            self.assertNotIn(removed, d_build_src)
        cli_spec = importlib.util.spec_from_file_location("danpung_build_d_native_cli", ROOT / "tools/build-d-native.py")
        cli_mod = importlib.util.module_from_spec(cli_spec)
        prior_build = sys.modules.pop("build", None)
        try:
            cli_spec.loader.exec_module(cli_mod)
        finally:
            if prior_build is not None:
                sys.modules["build"] = prior_build
            else:
                sys.modules.pop("build", None)
        self.assertEqual(cli_mod.MAX_DCORE_BYTES, 1_480 * 1024)
        self.assertEqual(cli_mod.MAX_PRODUCT_BYTES, 2_096 * 1024)
        cli = (ROOT / "tools/build-d-native.py").read_text(encoding="utf-8")
        for removed in ("--build-peer", "--windows-python", "DANPUNG_WINDOWS_PYTHON", "G-ELF4"):
            self.assertNotIn(removed, cli)
        self.assertIn("def reexec_in_wsl(", cli)
        self.assertIn('"--fast"', cli)
        self.assertEqual(cli.count('"--wave", args.wave'), 1)
        self.assertIn("lint=not fast, wave=wave, guest=not fast, probe=not fast", cli)


class DModulesContract(unittest.TestCase):
    EXPECTED = ("D", "DCore", "DCorectl", "DHealth", "DLogd", "DClimate", "DCarPlay", "DLanes", "DAA")

    def test_canonical_nine_toggleable_modules_and_rust_parity(self):
        contract.generate(check=True)
        doc = schema()
        self.assertEqual(tuple(doc["d_modules"]), ("toggleable",))
        modules = doc["d_modules"]["toggleable"]
        self.assertEqual(tuple(modules), self.EXPECTED)
        self.assertEqual(tuple(modules), contract.D_MODULES)
        self.assertEqual(len(modules), 9)
        self.assertEqual(len(set(modules)), 9)
        generated = contract.CONTRACT_RUST.read_text(encoding="utf-8")
        match = re.search(r"(?ms)^pub mod d_modules \{\n(.*?)\n\}$", generated)
        self.assertIsNotNone(match, "d_modules Rust 모듈이 생성되지 않음")
        body = match[1]
        self.assertIn("pub const COUNT: usize = 9;", body)
        self.assertIn("const _: () = assert!(TOGGLEABLE.len() == COUNT);", body)
        for name in self.EXPECTED:
            const_name = contract.D_MODULE_CONSTS[name]
            self.assertIn(f'pub const {const_name}: &str = "{name}";', body)
        arr_match = re.search(r"pub const TOGGLEABLE: \[&str; 9\] = \[\n(.*?)\n    \];", body, re.S)
        self.assertIsNotNone(arr_match, "TOGGLEABLE 배열 상수 누락")
        arr_items = [line.strip().rstrip(",") for line in arr_match[1].splitlines() if line.strip()]
        self.assertEqual(arr_items, [contract.D_MODULE_CONSTS[name] for name in self.EXPECTED])

    def test_bridge_control_action_matches_d_modules_toggleable(self):
        bridge_path = ROOT / "toolchain/manager/app/src/kr/danpung/manager/Bridge.java"
        bridge_src = bridge_path.read_text(encoding="utf-8")
        pattern_match = re.search(
            r"private\s+static\s+final\s+Pattern\s+CONTROL_ACTION\s*=\s*Pattern\.compile\((.*?)\);",
            bridge_src,
            re.S,
        )
        self.assertIsNotNone(pattern_match, "Bridge.java에서 CONTROL_ACTION 패턴 정의를 찾을 수 없음")
        d_set_matches = re.findall(r"d-set\s+\(\?:([^)]+)\)\s+\(\?:on\|off\)", pattern_match[1])
        self.assertEqual(len(d_set_matches), 1, f"CONTROL_ACTION 내 d-set 절 개수가 1이 아님: {d_set_matches!r}")
        bridge_modules = tuple(d_set_matches[0].split("|"))
        contract_modules = tuple(schema()["d_modules"]["toggleable"])
        self.assertEqual(bridge_modules, contract_modules)
        self.assertEqual(bridge_modules, self.EXPECTED)

    def test_contract_rejects_d_modules_drift(self):
        base = schema()
        cases = {
            "missing section": (lambda d: d.pop("d_modules"), "d_modules"),
            "extra key": (lambda d: d["d_modules"].__setitem__("extra", []), "d_modules"),
            "non-list": (lambda d: d["d_modules"].__setitem__("toggleable", "DCore"), "형식"),
            "non-str item": (lambda d: d["d_modules"].__setitem__("toggleable", [*self.EXPECTED[:-1], 1]), "형식"),
            "missing DHealth": (lambda d: d["d_modules"].__setitem__("toggleable", [m for m in self.EXPECTED if m != "DHealth"]), "집합 불일치"),
            "missing D": (lambda d: d["d_modules"].__setitem__("toggleable", list(self.EXPECTED[1:])), "집합 불일치"),
            "extra module": (lambda d: d["d_modules"].__setitem__("toggleable", [*self.EXPECTED, "DProbe"]), "집합 불일치"),
            "mutated module": (lambda d: d["d_modules"].__setitem__("toggleable", [m if m != "DHealth" else "DProbe" for m in self.EXPECTED]), "집합 불일치"),
            "case drift": (lambda d: d["d_modules"].__setitem__("toggleable", [m if m != "DCorectl" else "DCoreCtl" for m in self.EXPECTED]), "집합 불일치"),
            "bad prefix": (lambda d: d["d_modules"].__setitem__("toggleable", [m if m != "DAA" else "AA" for m in self.EXPECTED]), "이름 형식"),
            "duplicate extra": (lambda d: d["d_modules"].__setitem__("toggleable", [*self.EXPECTED, "DHealth"]), "중복"),
            "duplicate same len": (lambda d: d["d_modules"].__setitem__("toggleable", [*self.EXPECTED[:-1], "D"]), "중복"),
            "reordered": (lambda d: d["d_modules"].__setitem__("toggleable", list(reversed(self.EXPECTED))), "정규 순서"),
        }
        for label, (mutate, pattern) in cases.items():
            doc = copy.deepcopy(base)
            mutate(doc)
            with self.subTest(case=label), patch.object(contract.tomllib, "load", return_value=doc):
                with self.assertRaisesRegex(ValueError, pattern):
                    contract.render()


if __name__ == "__main__":
    unittest.main()
