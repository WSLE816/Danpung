"""NEEV 및 NEEV+AX1 실차 시험용 Fast 패키지, 트램펄린 pre.sh, 0-source 외부 ZIP 경계 회귀."""
import configparser
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import cp_history_check
import package_format as fmt
import package_usb
from vehicle_port import REFERENCE, delta_result, dump


def _synthetic_elf32_soname(soname: str) -> bytes:
    """Minimal valid ELF32 LE shared object carrying DT_SONAME for host packaging tests."""
    dynstr = b"\x00" + soname.encode("ascii") + b"\x00"
    dyn_off = 52 + 2 * 32  # 116
    str_off = dyn_off + 24  # 140
    total = str_off + len(dynstr)
    ehdr = struct.pack(
        "<16sHHIIIIIHHHHHH",
        b"\x7fELF\x01\x01\x01" + b"\x00" * 9,
        3, 40, 1, 0, 52, 0, 0, 52, 32, 2, 0, 0, 0,
    )
    ph_load = struct.pack("<8I", 1, 0, 0, 0, total, total, 5, 4096)
    ph_dyn = struct.pack("<8I", 2, dyn_off, dyn_off, dyn_off, 24, 24, 6, 4)
    dynamic = struct.pack("<iIiIiI", 5, str_off, 14, 1, 0, 0)
    return ehdr + ph_load + ph_dyn + dynamic + dynstr


def _stage_d_native_if_missing(work: Path):
    """Return (d_native_dir_or_None, read_json_patch_or_None) so tests run in clean worktrees without build/d-native."""
    pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
    bdn = package_usb._build_d_native()
    extra_pins: dict[str, str] = {}
    cb_jar = ROOT / "packaging/runtime/dp-manager/DClimateBinder.jar"
    if "dp-manager/DClimateBinder.jar" not in pins and cb_jar.is_file():
        extra_pins["dp-manager/DClimateBinder.jar"] = fmt.sha256(cb_jar.read_bytes())
    try:
        package_usb.d_native_runtime(None, fmt.ACTIVE_D_LIBS, pins)
        if not extra_pins:
            return None, None
        real_read_json = package_usb.read_json
        merged = {**pins, **extra_pins}

        def patched_read_json_extra(path):
            if Path(path).resolve() == (ROOT / "packaging/binary-pins.json").resolve():
                return dict(merged)
            return real_read_json(path)

        return None, patched_read_json_extra
    except ValueError:
        pass
    synth = work / "synth-d-native"
    (synth / "bin").mkdir(parents=True)
    dcore = b"\x7fELF\x01\x01\x01" + b"\x00" * 57 + b"synthetic-dcore"
    (synth / "bin/DCore").write_bytes(dcore)
    override_pins = {**pins, **extra_pins}
    override_pins["d-native/bin/DCore"] = fmt.sha256(dcore)
    products = {"bin/DCore": override_pins["d-native/bin/DCore"]}
    for lib in fmt.ACTIVE_D_LIBS:
        raw = _synthetic_elf32_soname(lib)
        (synth / lib).write_bytes(raw)
        override_pins["d-native/" + lib] = fmt.sha256(raw)
        products[lib] = override_pins["d-native/" + lib]
    current_src = bdn.d_native_source_digest(ROOT)
    override_pins["d_native_source_sha256"] = current_src
    (synth / bdn.BUILD_RECEIPT_NAME).write_text(
        json.dumps({
            "schema": 1,
            "wave": bdn.DEFAULT_WAVE,
            "d_native_source_sha256": current_src,
            "products": products,
        }, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    real_read_json = package_usb.read_json

    def patched_read_json(path):
        if Path(path).resolve() == (ROOT / "packaging/binary-pins.json").resolve():
            return dict(override_pins)
        return real_read_json(path)

    return synth, patched_read_json


def _make_synthetic_deltas(work: Path, profiles_and_roots: list[tuple[dict, Path, str]], vehicles_list: list[str]):
    directory = work / "fast-deltas"
    (directory / "patches").mkdir(parents=True)
    rows = []
    for vehicle, root, tag in profiles_and_roots:
        (root / "app").mkdir(parents=True, exist_ok=True)
        for row in vehicle["patches"]:
            if row["kind"] != "odex":
                continue
            app = row["key"]
            source = b"synthetic stock " + app.encode() + b" " + tag.encode()
            (root / "app" / (app + ".odex")).write_bytes(source)
            target = b"dex\n035\0" + app.encode() + b" " + tag.encode()
            source_md5, out_md5 = fmt.md5(source), fmt.md5(target)
            body = struct.pack("<IiiiII", 1, 0, len(target), 0, 0, len(target)) + target
            delta = struct.pack("<4sI16sI16sII", b"LPD1", len(source), bytes.fromhex(source_md5),
                                len(target), bytes.fromhex(out_md5), 0, len(body)) + body
            assert delta_result(source, delta) == target
            member = f"patches/{app}.{source_md5[:8]}.lpd"
            (directory / member).write_bytes(delta)
            row.update(stock_md5=source_md5, out_md5=out_md5, output_sha256=fmt.sha256(target),
                       delta_sha256=fmt.sha256(delta), pkg_delta=member)
            vehicle["stock"][row["stock_rel"]].update(md5=source_md5, size=len(source), sha256=fmt.sha256(source))
            rows.append(dict(row, vehicles=[tag]))
    (directory / "fast-deltas-manifest.json").write_bytes(dump({
        "schema": 1, "kind": "danpung-fast-odex-deltas", "package_version": fmt.PACKAGE_VERSION,
        "backend_sources_sha256": cp_history_check.backend_digest(), "vehicles": vehicles_list, "rows": rows,
    }))
    return directory


class NeevFastTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)

    def make_deltas(self):
        profile = json.loads(REFERENCE.read_bytes())
        profile040 = package_usb.v040_profile()
        self.stock = self.work / "260902/system"
        self.stock040 = self.work / "261103/system"
        directory = _make_synthetic_deltas(
            self.work,
            [(profile, self.stock, "neev"), (profile040, self.stock040, "neev040")],
            ["neev"],
        )
        profile_path = self.work / "profile.json"
        profile_path.write_bytes(dump(profile))
        return directory, profile_path, profile040

    def test_test_build_and_release_delta_count(self):
        deltas, profile_path, profile040 = self.make_deltas()
        d_native_dir, patched_read_json = _stage_d_native_if_missing(self.work)
        # 비공개 네이티브 소스 플랜만 합성한다. ZIP 조립, 매니페스트 각인과 검사는 실제 경로를 사용한다.
        fingerprints = {f"files/native-porter/{feature}/fragment.fp": b"synthetic\n"
                        for _, feature in fmt.NATIVE_TARGETS.values()}
        frag_rows = "".join(f"asmfrag|{name}|{feature}|{fmt.sha256(b'synthetic' + bytes([10]))}\n"
                            for name, feature in fmt.NATIVE_TARGETS.values()).encode("ascii")
        ref_doc = json.loads(REFERENCE.read_bytes())
        ref_so_by_stock = {
            (r["index"], r["stock_md5"]): (r["out_md5"], r["output_sha256"])
            for r in ref_doc["patches"] if r["index"] in fmt.NATIVE_TARGETS
        }
        base_read_json = patched_read_json or package_usb.read_json

        def aligned_read_json(path):
            doc = base_read_json(path)
            p = Path(path).resolve()
            if p.name == "profile.json" and isinstance(doc, dict) and doc.get("id") in fmt.MULTI_VEHICLE_PROFILE_IDS:
                doc = json.loads(json.dumps(doc))
                for row in doc.get("patches", ()):
                    key = (row.get("index"), row.get("stock_md5"))
                    if key in ref_so_by_stock:
                        row["out_md5"], row["output_sha256"] = ref_so_by_stock[key]
            return doc

        patches = [
            patch.object(package_usb, "v040_profile", return_value=profile040),
            patch.object(package_usb, "check_stock"),
            patch.object(package_usb, "check_v040_inputs"),
            patch.object(package_usb, "checked_rows", side_effect=lambda *a, **kw: ({}, None)),
            patch.object(package_usb.asm_package_rows, "portable_bundle", return_value=(fingerprints, frag_rows, {})),
            patch.object(package_usb, "read_json", side_effect=aligned_read_json),
        ]
        with patches[0], patches[1], patches[2], patches[3], patches[4], patches[5]:
            files = package_usb.build(profile_path, self.stock, mode="fast", fast_deltas_dir=deltas,
                                      neev_fast_test=True, d_native_dir=d_native_dir)
            with self.assertRaisesRegex(ValueError, "got 14, want 47"):
                package_usb.build(REFERENCE, None, mode="fast", fast_deltas_dir=deltas,
                                  neev_fast_test=False, d_native_dir=d_native_dir)
        name = f"Danpung_{fmt.VERSION}_NEEV_Fast_Install.zip"
        self.assertEqual(set(files), {name, fmt.SAFEMODE_NAME})
        outer = fmt.read_zip(files[name])
        self.assertEqual(set(outer), fmt.OUTER_INSTALL_MEMBERS)
        fmt.verify_no_outer_sources(outer)
        receipt = json.loads(outer["BUILD_RECEIPT.json"])
        self.assertIs(receipt["test_build"], True)
        self.assertEqual(receipt["build_tier"], "fast-test")
        self.assertEqual(receipt["vehicles"], ["neev"])
        self.assertEqual(receipt["fast_delta_count"], 14)
        self.assertEqual(receipt["outer_sources"], 0)
        members = fmt.read_zip(outer["packages/danpung.zip"])
        self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(members))
        self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(receipt["members"]))
        self.assertIn(b"variant=fast", members["BUILD"])
        self.assertIn(b"tier=fast-test", members["BUILD"])
        self.assertEqual(sum(k.endswith(".lpd") for k in members), 14)
        self.assertFalse(any(k.startswith("files/porter/") for k in members))
        meta = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
        self.assertEqual(meta["dex_engine"], "exec")
        fmt.check_livepatch_scripts(members, meta["hooks"])
        desc = configparser.ConfigParser(interpolation=None)
        desc.read_string(members["NEMESIS.data"].decode())
        section = next(section for section in desc.values() if "models" in section)
        self.assertEqual(section["models"], "neev_kr")
        selectors = section["os"].split(",")
        self.assertEqual(len(selectors), 8)
        self.assertEqual(selectors, list(fmt.NEEV_SELECTORS))
        targets = members["dp-manager/livepatch-targets.txt"].decode()
        for key in ("libautoreceiver_infobank.so", "libCarPlayCore.so"):
            row = next(r for r in profile040["patches"] if r["key"] == key)
            self.assertIn(row["stock_md5"] + ":" + row["out_md5"], targets)
        (self.stock040 / "app/Bluetooth.odex").unlink()
        with self.assertRaisesRegex(ValueError, "14"):
            package_usb._load_fast_deltas(deltas, [json.loads(profile_path.read_bytes()), profile040],
                                          self.stock, stock040=self.stock040)
        self.assertEqual(members["scripts/pre.sh"], (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes())

    def test_release_requires_ledger_and_test_cli_names(self):
        name = f"Danpung_{fmt.VERSION}_NEEV_Fast_Install.zip"
        # Restore the mapping itself. Clearing and repopulating the process
        # environment loses empty Git config values on Windows.
        with patch.object(os, "environ", dict(os.environ, DANPUNG_CP_HISTORY_LEDGER="")), \
             patch.object(package_usb, "build", return_value={name: b"fixture"}) as assemble:
            output = self.work / "usb"
            argv = ["package_usb.py", "--output", str(output)]
            with patch.object(sys, "argv", argv), self.assertRaisesRegex(ValueError, "--cp-history-ledger"):
                package_usb.main()
            self.assertFalse(output.exists())
            for verification in (False, True):
                output = self.work / str(verification)
                argv = ["package_usb.py", "--neev-fast-test", "--fast-deltas-dir", str(self.work),
                        "--output", str(output)]
                with patch.object(sys, "argv", argv + (["--verification-only"] if verification else [])):
                    package_usb.main()
                self.assertIs(assemble.call_args.kwargs["verification_only"], verification)
                expected = name.replace("_Install", "_Verification") if verification else name
                self.assertEqual({p.name for p in output.iterdir()}, {expected, "SHA256SUMS"})

    def test_rebuild_rejects_export(self):
        if sys.platform == "win32":
            self.skipTest("rebuild.py CLI는 WSL Linux에서 직접 검증합니다")
        for flag in ("--neev040-fast-test", "--neev-fast-test", "--neev-ax1-fast-test"):
            with self.subTest(flag=flag):
                result = subprocess.run([sys.executable, "-I", "-B", str(ROOT / "toolchain/chain/rebuild.py"),
                                         "--out", str(self.work / "out"), flag,
                                         "--export-profile", str(self.work / "export")], capture_output=True)
                self.assertEqual(result.returncode, 2, result.stderr)
                self.assertIn(flag.encode(), result.stderr)
                self.assertIn(b"--export-profile", result.stderr)
                self.assertFalse((self.work / "out").exists())


class NeevAx1FastTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)

    def make_deltas(self):
        profile = json.loads(REFERENCE.read_bytes())
        profile040 = package_usb.v040_profile()
        profile_ax1 = package_usb.ax1_profile()
        profile_ax1040 = package_usb.v040_profile(fmt.OFFICIAL_PROFILES["ax1040"])
        self.stock = self.work / "stock/hyundai/neev/kor/260902/system"
        self.stock040 = self.work / "stock/hyundai/neev/kor/261103/system"
        self.stock_ax1 = self.work / "stock/hyundai/ax1/kor/260902/system"
        self.stock_ax1040 = self.work / "stock/hyundai/ax1/kor/261103/system"
        directory = _make_synthetic_deltas(
            self.work,
            [
                (profile, self.stock, "neev"),
                (profile040, self.stock040, "neev040"),
                (profile_ax1, self.stock_ax1, "ax1"),
                (profile_ax1040, self.stock_ax1040, "ax1040"),
            ],
            ["neev", "neev040", "ax1", "ax1040"],
        )
        profile_path = self.work / "profile.json"
        profile_path.write_bytes(dump(profile))
        return directory, profile_path, profile040, profile_ax1, profile_ax1040

    def test_neev_ax1_fast_build_selectors_28_deltas_and_zero_outer_sources(self):
        deltas, profile_path, profile040, profile_ax1, profile_ax1040 = self.make_deltas()
        d_native_dir, patched_read_json = _stage_d_native_if_missing(self.work)
        fingerprints = {f"files/native-porter/{feature}/fragment.fp": b"synthetic\n"
                        for _, feature in fmt.NATIVE_TARGETS.values()}
        frag_rows = "".join(f"asmfrag|{name}|{feature}|{fmt.sha256(b'synthetic' + bytes([10]))}\n"
                            for name, feature in fmt.NATIVE_TARGETS.values()).encode("ascii")
        ctx = [
            patch.object(package_usb, "v040_profile", side_effect=lambda pid=package_usb.V040_ID:
                         profile040 if pid == package_usb.V040_ID else profile_ax1040),
            patch.object(package_usb, "ax1_profile", return_value=profile_ax1),
            patch.object(package_usb, "check_stock"),
            patch.object(package_usb, "check_v040_inputs"),
            patch.object(package_usb, "checked_rows", side_effect=lambda *a, **kw: ({}, None)),
            patch.object(package_usb.asm_package_rows, "portable_bundle", return_value=(fingerprints, frag_rows, {})),
        ]
        if patched_read_json is not None:
            ctx.append(patch.object(package_usb, "read_json", side_effect=patched_read_json))
        with ctx[0], ctx[1], ctx[2], ctx[3], ctx[4], ctx[5]:
            if patched_read_json is not None:
                with ctx[6]:
                    files = package_usb.build(
                        profile_path, self.stock, mode="fast", fast_deltas_dir=deltas,
                        neev_ax1_fast_test=True, neev040_stock_dir=self.stock040,
                        ax1_stock_dir=self.stock_ax1, d_native_dir=d_native_dir,
                    )
            else:
                files = package_usb.build(
                    profile_path, self.stock, mode="fast", fast_deltas_dir=deltas,
                    neev_ax1_fast_test=True, neev040_stock_dir=self.stock040,
                    ax1_stock_dir=self.stock_ax1,
                )

        name = f"Danpung_{fmt.VERSION}_NEEV_AX1_Fast_Install.zip"
        self.assertEqual(name, "Danpung_1.0.0-r4_NEEV_AX1_Fast_Install.zip")
        self.assertEqual(set(files), {name})
        outer = fmt.read_zip(files[name])
        self.assertEqual(set(outer), fmt.OUTER_INSTALL_MEMBERS)
        fmt.verify_no_outer_sources(outer)
        receipt = json.loads(outer["BUILD_RECEIPT.json"])
        self.assertIs(receipt["test_build"], True)
        self.assertEqual(receipt["build_tier"], "fast-test")
        self.assertEqual(receipt["version"], "1.0.0-r4")
        self.assertEqual(receipt["wave"], "1.0.0-r4")
        self.assertEqual(receipt["vehicles"], ["neev", "ax1"])
        self.assertEqual(receipt["fast_delta_count"], 28)
        self.assertEqual(receipt["outer_sources"], 0)
        self.assertIn("Danpung public repository", receipt["source_repository"])

        members = fmt.read_zip(outer["packages/danpung.zip"])
        self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(members))
        self.assertIn(b"variant=fast", members["BUILD"])
        self.assertIn(b"tier=fast-test", members["BUILD"])
        self.assertEqual(sum(k.endswith(".lpd") for k in members), 28)
        self.assertFalse(any(k.startswith("files/porter/") for k in members))
        meta = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
        self.assertEqual(meta["dex_engine"], "exec")
        self.assertEqual(meta["fast_delta_count"], 28)
        fmt.check_livepatch_scripts(members, meta["hooks"])

        desc = configparser.ConfigParser(interpolation=None)
        desc.read_string(members["NEMESIS.data"].decode())
        section = next(section for section in desc.values() if "models" in section)
        self.assertEqual(section["models"], "neev_kr,ax1_kr")
        selectors = section["os"].split(",")
        self.assertEqual(len(selectors), 16)
        self.assertEqual(selectors, list(fmt.NEEV_AX1_SELECTORS))

        hook = (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes()
        self.assertEqual(members["scripts/pre.sh"], hook)
        self.assertEqual(hook.splitlines()[-1], b'exec ./bin/DCore hook pre "$@"')
        self.assertEqual(sum(path.endswith(".sh") for path in members), 9)
        for removed in ("common", "settings", "logfilter", "detailfilter", "pattern"):
            self.assertNotIn(f"dp-manager/{removed}.sh", members)

        # cp_history_check must handle 0-source install ZIPs seamlessly via repository checkout sources.
        zip_path = self.work / name
        zip_path.write_bytes(files[name])
        inv = cp_history_check.archive_inventory(zip_path)
        self.assertIsNone(inv["sources"])
        needed = cp_history_check.required(cp_history_check.CONTRACT.read_text(encoding="utf-8"))
        binding = cp_history_check.load_binding(cp_history_check.BINDING, needed)
        self.assertEqual(cp_history_check.check_binding_artifacts(binding, inv), [])

        # Missing one AX1 ODEX fails closed with count 28.
        (self.stock_ax1 / "app/HKMC_GPM.odex").unlink()
        with self.assertRaisesRegex(ValueError, "28"):
            package_usb._load_fast_deltas(
                deltas, [json.loads(profile_path.read_bytes()), profile040, profile_ax1, profile_ax1040],
                self.stock, stock040=self.stock040, ax1_stock=self.stock_ax1, ax1040_stock=self.stock_ax1040,
            )

    @unittest.skipUnless(os.name == "posix", "WSL ARM QEMU 필요")
    def test_neev_ax1_arm_pre_reads_staged_firmware_and_model(self):
        qemu = package_usb.template_engine().find_qemu(None)
        pkg = self.work / "stage"
        props = self.work / "props"
        for folder in (pkg / "bin", props, self.work / "system/xbin", self.work / "system/lib",
                       self.work / "system/framework", self.work / "data/nemesis"):
            folder.mkdir(parents=True)
        def executable(path, data):
            path.write_bytes(data)
            path.chmod(0o755)
        descriptor = ("[nemesis]\nid=danpung\nos=" + ",".join(fmt.NEEV_AX1_SELECTORS)
                      + "\nmodels=" + fmt.NEEV_AX1_MODELS + "\n").encode("ascii")
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if archive:
            with zipfile.ZipFile(archive) as outer:
                receipt = json.loads(outer.read("BUILD_RECEIPT.json"))
                members = fmt.read_zip(outer.read("packages/danpung.zip"))
            executable(pkg / "bin/DCore", members["bin/DCore"])
            if receipt.get("test_build") and receipt.get("vehicles") == ["neev", "ax1"]:
                descriptor = members["NEMESIS.data"]
        else:
            core = os.getenv("DANPUNG_DCORE_BIN")
            if not core:
                cores = sorted((ROOT / "build/d-native").glob("*/bin/DCore"), key=lambda p: p.stat().st_mtime)
                self.assertTrue(cores, "검사할 DANPUNG_DCORE_BIN 경로가 필요합니다")
                core = cores[-1]
            executable(pkg / "bin/DCore", Path(core).read_bytes())
        # 설치 훅은 UID 0으로 실행된다. 비특권 WSL 시험에서는 호스트 UID를 유지하는 사용자 네임스페이스를 쓴다.
        runner = [] if os.geteuid() == 0 else ["unshare", "--user", "--map-root-user"]
        self.assertIn(b"models=neev_kr,ax1_kr\n", descriptor)
        (pkg / "NEMESIS.data").write_bytes(descriptor)
        executable(self.work / "system/xbin/nemesis",
                   b"#!/bin/sh\ncase $1 in version) echo 1.17.2;; livepatch) echo wrapper=1;; *) exit 1;; esac\n")
        executable(pkg / "bin/lp-danpung", b'#!/bin/sh\n[ "$1" = audit-audio ] && [ -f "$3" ]\n')
        (self.work / "system/framework/automotive.odex").write_bytes(
            b"updateTBTInfo updateTBTSubInfo updateTBTSubInfo2C updateTBTTrapInfo updateTPTurnList "
            b"updateTPTurnListNew updateTPCrossroadName updateTPFlexibleDestinationName updateLaneInfo "
            b"updateOperationStatus responseNaviAliveStatus")
        for name in ("libCarPlayUtils.so", "libopus.so"):
            (self.work / "system/lib" / name).touch()
        env = dict(os.environ, DANPUNG_ROOT=str(self.work), DANPUNG_PROP_MOCK_DIR=str(props))
        env.pop("DANPUNG_ALLOWED_MODELS", None)
        v039 = "NEEV.KOR.0000.V039.001.260902"
        ax1 = "AX1.KOR.S5W_M.V039.001.260902"
        shared = "HYUNDAI.KOR.0000.V039.001.260902"
        for firmware, targetdir, onebindir, allowed in [
            (v039, "", "", True), (v039, "neev_kr", "", True),
            (ax1, "", "", True), (ax1, "ax1_kr", "", True),
            (shared, "/system/onebin/ax1_kr", "ax1_kr", True),
            (package_usb.V040_PRODUCT, "neev_kr", "", True),
            (package_usb.V040_PRODUCT, "", "", False),
            ("AX1.KOR.S5W_M.V040.001.261103", "ax1_kr", "", True),
            ("HYUNDAI.KOR.0000.V040.001.261103", "ax1_kr", "", True),
            ("HYUNDAI.KOR.0000.V040.001.261103", "nx4_kr", "", False),
            (shared, "", "", False), (shared, "nx4_kr", "", False),
            (v039, "neev_kr", "ax1_kr", False), (ax1, "neev_kr", "", False),
            (v039.replace("260902", "260901"), "neev_kr", "", False),
        ]:
            with self.subTest(firmware=firmware, targetdir=targetdir, onebindir=onebindir):
                for key, value in (("ro.build.product", firmware), ("ro.mobis.targetdir", targetdir),
                                   ("ro.mobis.onebindir", onebindir)):
                    (props / key).write_text(value, encoding="ascii")
                result = subprocess.run([*runner, qemu, pkg / "bin/DCore", "hook", "pre"], env=env, cwd=pkg,
                                        capture_output=True, text=True, timeout=20)
                self.assertEqual(result.returncode == 0, allowed, result.stderr)
                if not allowed:
                    self.assertIn("펌웨어 버전을 확인해주세요", result.stderr)

    def test_neev_ax1_cli_and_chain_receipt_resolution(self):
        name = f"Danpung_{fmt.VERSION}_NEEV_AX1_Fast_Install.zip"
        receipt_bytes = json.dumps({"package_variant": "fast"}).encode("utf-8")
        archive = fmt.make_zip({"BUILD_RECEIPT.json": receipt_bytes})
        with patch.object(os, "environ", dict(os.environ, DANPUNG_CP_HISTORY_LEDGER="")), \
             patch.object(package_usb, "build", side_effect=lambda *a, **kw: {name: archive}):
            for verification in (False, True):
                output = self.work / f"ax1-{verification}"
                argv = ["package_usb.py", "--neev-ax1-fast-test", "--fast-deltas-dir", str(self.work),
                        "--output", str(output)]
                with patch.object(sys, "argv", argv + (["--verification-only"] if verification else [])):
                    package_usb.main()
                expected = name.replace("_Install", "_Verification") if verification else name
                self.assertEqual({p.name for p in output.iterdir()}, {expected, "BUILD_RECEIPT.json", "SHA256SUMS"})
                self.assertEqual((output / "BUILD_RECEIPT.json").read_bytes(), receipt_bytes)

        ax1_bytes = fmt.make_zip({"BUILD_RECEIPT.json": json.dumps({
            "package_variant": "fast", "test_build": True, "vehicles": ["neev", "ax1"],
        }).encode("utf-8")})
        ax1_zip = self.work / name
        ax1_zip.write_bytes(ax1_bytes)
        chain_out = self.work / "chain-out"
        native_dir = chain_out / "package/installed-native-neev-ax1-fast"
        native_dir.mkdir(parents=True)
        (chain_out / "chain-receipt.json").write_text(
            json.dumps({"stages": {"package": {
                "neev_ax1_fast_test": True,
                "install_zip_sha256": fmt.sha256(ax1_bytes),
            }}}),
            encoding="utf-8", newline="\n",
        )
        self.assertEqual(cp_history_check.resolve_installed_native_dir(chain_out, ax1_zip), native_dir)
        self.assertEqual(cp_history_check.resolve_installed_native_dir(chain_out, ""), native_dir)


class Neev040FastTest(unittest.TestCase):
    def test_new_port_discards_outputs_for_different_stock(self):
        from types import SimpleNamespace
        from vehicle_port import create

        reference = REFERENCE.read_bytes()
        stock = self.work / "other-stock"
        for name in json.loads(reference)["stock"]:
            path = stock / name.replace("onebin/neev_kr/", "onebin/other_kr/")
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"distinct synthetic input")
        new = SimpleNamespace(stock=stock, output=self.work / "draft", id="other/model/kor/fixture",
                              model="other_kr", name="Draft", product="OTHER.KOR.0000.V040.001.261103",
                              target="OTHER.KOR.S5W_M.V040.001.261103")
        create(new)
        profile = json.loads((new.output / "profile.json").read_bytes())
        self.assertFalse(profile["reference"])
        self.assertEqual(profile["selectors"], [new.product, new.target])
        native = [row for row in profile["patches"] if row["kind"] == "so"]
        self.assertEqual(len(native), 5)
        for row in native:
            self.assertIsNone(row["out_md5"])
            self.assertNotIn("output_sha256", row)
        self.assertEqual(REFERENCE.read_bytes(), reference)

    def test_core_pin_requires_approved_trial_inputs_and_runtime_verification(self):
        from copy import deepcopy

        trial = ("a6da4c45aa6f581b06ab00c54b9ec611",
                 "04e652dee7c2343e495fe7fccc3f59a1c57e715f544c6e93df997955ca2b6c6b")
        options = dict(linux_verify=True, strict=False)
        for profile_id in fmt.OFFICIAL_PROFILES.values():
            raw = (ROOT / "profiles" / profile_id / "profile.json").read_bytes()
            profile = json.loads(raw)
            with self.subTest(profile=profile_id):
                original = deepcopy(profile)
                expected = deepcopy(profile)
                row, = (r for r in expected["patches"] if r["index"] == 3)
                self.assertIn((row["out_md5"], row["output_sha256"]), (trial, (
                    "f9b625795eda7b1ea7e646553e97a350",
                    "b15aa280387f2a050fd7febf60ba17d575f3c05806d7182770bb9b9a5be1eece")))
                row["out_md5"], row["output_sha256"] = trial
                self.assertEqual(fmt.native_output_reference(profile), expected)
                current = fmt.verification_profile(profile, **options)
                self.assertEqual(current, expected)
                self.assertEqual(fmt.verification_profile(current, **options), expected)
                self.assertIsNot(current["patches"], profile["patches"])
                # Both historical hashes together are a real but obsolete pair.
                stale = deepcopy(profile)
                old_core, = (r for r in stale["patches"] if r["index"] == 3)
                old_core["out_md5"] = "f9b625795eda7b1ea7e646553e97a350"
                old_core["output_sha256"] = "b15aa280387f2a050fd7febf60ba17d575f3c05806d7182770bb9b9a5be1eece"
                with self.assertRaisesRegex(ValueError, "미승인 출력"):
                    fmt.verification_profile(stale, **options)
                with patch.object(fmt, "VERSION", "0.9.9-r5"), patch.object(fmt, "PACKAGE_VERSION", "0.9.9.5"):
                    if profile_id == fmt.OFFICIAL_PROFILES["ceev040"]:
                        with self.assertRaisesRegex(ValueError, "미승인 출력"):
                            fmt.verification_profile(stale, **options)
                    else:
                        self.assertEqual(fmt.verification_profile(stale, **options), expected)
                self.assertEqual(profile, original)
                self.assertEqual(json.loads(raw), original)
                for flag, value in options.items():
                    self.assertEqual(fmt.verification_profile(profile, **{**options, flag: not value}), original)
                for attr in ("VERSION", "PACKAGE_VERSION"):
                    with patch.object(fmt, attr, "other"):
                        self.assertEqual(fmt.verification_profile(profile, **options), original)
                foreign = dict(profile, id="other")
                self.assertEqual(fmt.verification_profile(foreign, **options), foreign)
                self.assertEqual(fmt.native_output_reference(foreign), foreign)
                for table, key in (("stock", "sha256"), ("stock", "md5"), ("stock", "size"),
                                   ("row", "stock_md5"), ("row", "out_md5"), ("row", "output_sha256"),
                                   ("row", "native_recipe"), ("row", "target"), ("row", "stock_rel"),
                                   ("profile", "model")):
                    changed = deepcopy(profile)
                    core, = (r for r in changed["patches"] if r["index"] == 3)
                    obj = {"profile": changed, "row": core, "stock": changed["stock"][row["stock_rel"]]}[table]
                    obj[key] = "altered"
                    with self.subTest(table=table, key=key), self.assertRaises(ValueError):
                        fmt.verification_profile(changed, **options)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.work = Path(temp.name)

    def make_deltas(self):
        profile040 = package_usb.v040_profile()
        self.stock040 = self.work / "stock/hyundai/neev/kor/261103/system"
        directory = _make_synthetic_deltas(
            self.work,
            [(profile040, self.stock040, "neev040")],
            ["neev040"],
        )
        profile_path = self.work / "profile040.json"
        profile_path.write_bytes(dump(profile040))
        return directory, profile_path, profile040

    def test_neev040_fast_build_4_selectors_7_deltas_no_safemode_and_tier(self):
        deltas, profile_path, profile040 = self.make_deltas()
        d_native_dir, patched_read_json = _stage_d_native_if_missing(self.work)
        fingerprints = {f"files/native-porter/{feature}/fragment.fp": b"synthetic\n"
                        for _, feature in fmt.NATIVE_TARGETS.values()}
        frag_rows = "".join(f"asmfrag|{name}|{feature}|{fmt.sha256(b'synthetic' + bytes([10]))}\n"
                            for name, feature in fmt.NATIVE_TARGETS.values()).encode("ascii")
        base_read_json = patched_read_json or package_usb.read_json
        with (
            patch.object(package_usb, "v040_profile", return_value=profile040),
            patch.object(package_usb, "check_stock"),
            patch.object(package_usb, "check_v040_inputs"),
            patch.object(package_usb, "checked_rows", side_effect=lambda *a, **kw: ({}, None)),
            patch.object(package_usb.asm_package_rows, "portable_bundle", return_value=(fingerprints, frag_rows, {})),
            patch.object(package_usb, "read_json", side_effect=base_read_json),
        ):
            files = package_usb.build(
                profile_path, None, mode="fast", fast_deltas_dir=deltas,
                neev040_fast_test=True, neev040_stock_dir=self.stock040,
                d_native_dir=d_native_dir,
            )

        name = f"Danpung_{fmt.VERSION}_NEEV_V040_Fast_Install.zip"
        self.assertEqual(name, "Danpung_1.0.0-r4_NEEV_V040_Fast_Install.zip")
        self.assertEqual(set(files), {name})
        self.assertNotIn(fmt.SAFEMODE_NAME, files)
        outer = fmt.read_zip(files[name])
        self.assertEqual(set(outer), fmt.OUTER_INSTALL_MEMBERS)
        fmt.verify_no_outer_sources(outer)
        receipt = json.loads(outer["BUILD_RECEIPT.json"])
        self.assertIs(receipt["test_build"], True)
        self.assertIs(receipt["neev040_fast_test"], True)
        self.assertEqual(receipt["build_tier"], "fast-test")
        self.assertEqual(receipt["vehicles"], ["neev040"])
        self.assertEqual(receipt["fast_delta_count"], 7)
        self.assertEqual(receipt["outer_sources"], 0)
        self.assertEqual(receipt["profile"], package_usb.V040_ID)

        members = fmt.read_zip(outer["packages/danpung.zip"])
        self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(members))
        self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(receipt["members"]))
        self.assertEqual(sum(k.endswith(".lpd") for k in members), 7)
        self.assertFalse(any(k.startswith(("files/porter/", "files/porter-")) for k in members))
        build_line1 = members["BUILD"].decode("ascii").splitlines()[0].split()
        self.assertEqual(build_line1[0], fmt.LABEL)
        self.assertIn("variant=fast", build_line1)
        self.assertIn("tier=fast-test", build_line1)
        self.assertIn(f"wave={fmt.WAVE}", build_line1)

        meta = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
        self.assertEqual(meta["dex_engine"], "exec")
        self.assertEqual(meta["fast_delta_count"], 7)
        self.assertEqual(meta["build_tier"], "fast-test")
        fmt.check_livepatch_scripts(members, meta["hooks"])

        desc = configparser.ConfigParser(interpolation=None)
        desc.read_string(members["NEMESIS.data"].decode())
        section = next(section for section in desc.values() if "models" in section)
        self.assertEqual(section["models"], "neev_kr")
        selectors = section["os"].split(",")
        self.assertEqual(len(selectors), 4)
        self.assertEqual(selectors, list(fmt.NEEV040_SELECTORS))

        if str(ROOT) not in sys.path:
            sys.path.insert(0, str(ROOT))
        from tests.core import cp_packaged_history as packaged
        self.assertEqual(packaged.profile_labels(receipt), ("neev040",))
        self.assertEqual(packaged.expected_delta_count(receipt), 7)

        zip_path = self.work / name
        zip_path.write_bytes(files[name])
        inv = cp_history_check.archive_inventory(zip_path)
        self.assertEqual(inv["payload_sha256"], receipt["payload_sha256"])

        # Tampered payload_sha256 in BUILD_RECEIPT.json fails closed.
        bad_receipt = dict(receipt, payload_sha256="0" * 64)
        bad_zip = self.work / "bad-payload.zip"
        bad_zip.write_bytes(fmt.make_zip({**outer, "BUILD_RECEIPT.json": dump(bad_receipt)}))
        with self.assertRaisesRegex(ValueError, "payload_sha256"):
            cp_history_check.archive_inventory(bad_zip)

        # Missing one V040 ODEX fails closed with count 7.
        (self.stock040 / "app/HKMC_GPM.odex").unlink()
        with self.assertRaisesRegex(ValueError, "7"):
            package_usb._load_fast_deltas(
                deltas, [profile040], self.stock040, stock040=self.stock040,
            )

    def test_neev040_cli_and_chain_receipt_resolution(self):
        name = f"Danpung_{fmt.VERSION}_NEEV_V040_Fast_Install.zip"
        receipt_bytes = json.dumps({
            "package_variant": "fast", "test_build": True,
            "neev040_fast_test": True, "vehicles": ["neev040"],
        }).encode("utf-8")
        archive = fmt.make_zip({"BUILD_RECEIPT.json": receipt_bytes})
        with patch.object(os, "environ", dict(os.environ, DANPUNG_CP_HISTORY_LEDGER="")), \
             patch.object(package_usb, "build", side_effect=lambda *a, **kw: {name: archive}):
            for verification in (False, True):
                output = self.work / f"v040-{verification}"
                argv = ["package_usb.py", "--neev040-fast-test", "--fast-deltas-dir", str(self.work),
                        "--output", str(output)]
                with patch.object(sys, "argv", argv + (["--verification-only"] if verification else [])):
                    package_usb.main()
                expected = name.replace("_Install", "_Verification") if verification else name
                self.assertEqual({p.name for p in output.iterdir()}, {expected, "BUILD_RECEIPT.json", "SHA256SUMS"})
                self.assertEqual((output / "BUILD_RECEIPT.json").read_bytes(), receipt_bytes)

        v040_zip = self.work / name
        v040_zip.write_bytes(archive)
        chain_out = self.work / "chain-out"
        native_dir = chain_out / "package/installed-native-neev040-fast"
        native_dir.mkdir(parents=True)
        (chain_out / "chain-receipt.json").write_text(
            json.dumps({"stages": {"package": {
                "neev040_fast_test": True,
                "install_zip_sha256": fmt.sha256(archive),
            }}}),
            encoding="utf-8", newline="\n",
        )
        self.assertEqual(cp_history_check.resolve_installed_native_dir(chain_out, v040_zip), native_dir)
        self.assertEqual(cp_history_check.resolve_installed_native_dir(chain_out, ""), native_dir)

        wrong_zip = self.work / "wrong.zip"
        wrong_zip.write_bytes(fmt.make_zip({"BUILD_RECEIPT.json": json.dumps({
            "package_variant": "fast", "test_build": True, "vehicles": ["neev"],
        }).encode("utf-8")}))
        with self.assertRaisesRegex(ValueError, "불일치"):
            cp_history_check.resolve_installed_native_dir(chain_out, wrong_zip)

    def test_universal_trial_cp_binding_uses_full_chain_and_rejects_mixed_markers(self):
        from tests.core.cp_packaged_history import profile_labels, profile_dex

        trial = dict(package_variant="universal", test_build=True, universal_test=True,
                     build_tier="fast-test", profile=fmt.OFFICIAL_PROFILES["neev"], dex_engine="dex")
        tokens = "variant=universal tier=fast-test universal_test=1"
        archive = self.work / "trial.zip"

        def inventory(flags, metadata):
            members = {"BUILD": f"{fmt.LABEL} {flags}\n".encode("ascii"), "NEMESIS.data": b"[nemesis]\n"}
            payload = fmt.make_zip(members)
            archive.write_bytes(fmt.make_zip({
                "NEMESIS.data": b"[nemesis]\n", "packages/danpung.zip": payload,
                "BUILD_RECEIPT.json": dump(dict(metadata, outer_sources=0, package_sha256=fmt.sha256(payload),
                                               payload_sha256=fmt.payload_sha256(members))),
            }))
            return cp_history_check.archive_inventory(archive)["receipt"]

        for bad in (tokens.replace(" universal_test=1", ""), tokens.replace(" universal_test=1", "\nuniversal_test=1"),
                    tokens + " universal_test=1", tokens + " variant=fast", tokens + " tier=fast-test",
                    tokens + " test_build=1", tokens + " build_tier=fast-test", tokens.replace("=1", "=0")):
            with self.subTest(flags=bad), self.assertRaises(ValueError):
                inventory(bad, trial)
        for bad in ({"universal_test": 1}, {"test_build": False}, {"vehicles": ["neev"]},
                    {"neev040_fast_test": True}, {"package_variant": "fast"}, {"dex_engine": "exec"},
                    {"profile": fmt.OFFICIAL_PROFILES["neev040"]}, {"fast_delta_count": 0}):
            with self.subTest(receipt=bad), self.assertRaises(ValueError):
                inventory(tokens, trial | bad)
        for missing in ("universal_test", "test_build", "build_tier"):
            with self.subTest(missing=missing), self.assertRaises(ValueError):
                inventory(tokens, {k: v for k, v in trial.items() if k != missing})
        official = dict(package_variant="universal", build_tier="official-release")
        inventory("variant=universal tier=official-release", official)
        with self.assertRaises(ValueError):
            inventory("variant=universal tier=official-release universal_test=1", official)

        receipt = inventory(tokens, trial)
        labels = profile_labels(receipt)
        self.assertEqual(labels, ("neev", "ax1", "nx4", "ceev", "neev040", "ax1040", "nx4040", "cvev040", "ceev040"))
        sha = fmt.sha256(archive.read_bytes())
        pkg = {"install_zips": {"universal": {"sha256": sha}}, "install_zip_sha256": sha}
        output = self.work / "package/installed-native-universal"
        output.mkdir(parents=True)
        (self.work / "package/installed-native").mkdir()
        chain = self.work / "chain-receipt.json"

        def resolve(stage, *, marker=True, candidate=archive):
            chain.write_bytes(dump({"universal_test": marker, "stages": {"package": stage}}))
            return cp_history_check.resolve_installed_native_dir(self.work, candidate)

        self.assertEqual(resolve(pkg), output)
        self.assertEqual(resolve(pkg, candidate=""), output)
        with self.assertRaises(ValueError):
            resolve(pkg, marker=False)
        for bad in ({"install_zips": {}}, {"install_zips": {"universal": {"sha256": "0" * 64}}},
                    {"install_zips": pkg["install_zips"] | {"fast": {"sha256": sha}}},
                    {"install_zip_sha256": "0" * 64}, {"neev_fast_test": True}):
            with self.subTest(stage=bad), self.assertRaises(ValueError):
                resolve(pkg | bad)
        model, app = "cvev040", "HKMC_DiPO"
        dex = self.work / "porter-fp" / ("verify-" + model) / (app + ".rebuilt.dex")
        dex.parent.mkdir(parents=True)
        dex.write_bytes(b"ev6")
        stages = {"porter-fp": {"verify_" + model: {"apps": {app: {"rebuilt_dex_sha256": fmt.sha256(b"ev6")}}}}}
        self.assertEqual(profile_dex(self.work, stages, receipt, model, app), b"ev6")
        dex.write_bytes(b"wrong")
        with self.assertRaises(AssertionError):
            profile_dex(self.work, stages, receipt, model, app)

    def test_cp_history_verify_receipt_and_auto_jobs(self):
        self.assertEqual(cp_history_check.resolve_jobs("auto", platform="linux", cpu_count=12), 6)
        self.assertEqual(cp_history_check.resolve_jobs("auto", platform="linux", cpu_count=2), 2)
        self.assertEqual(cp_history_check.resolve_jobs("auto", platform="win32", cpu_count=12), 1)
        self.assertEqual(cp_history_check.resolve_jobs("3", platform="linux"), 3)
        for bad in ("0", "-1", "abc", True):
            with self.assertRaises(ValueError):
                cp_history_check.resolve_jobs(bad, platform="linux")

        head_a = "a" * 40
        head_b = "b" * 40
        src_sha = "1" * 64
        back_sha = "2" * 64
        needed = {"cp01_receipt_bind"}
        binding_file = self.work / "binding.tsv"
        binding_file.write_text(
            "variant\tshipped_artifact\tharness_driver\tbinding_role\tarchive_sha_check\n"
            "cp01_receipt_bind\tpkg:dp-manager/control.sh\thost-python\tSHIPPED_ARTIFACT\trequired\n",
            encoding="utf-8", newline="\n",
        )
        binding_sha = fmt.sha256(binding_file.read_bytes())

        def make_archive(commit_sha: str, extra_payload: bytes = b"", tier: str = "fast-test"):
            inner_members = {
                "NEMESIS.data": b"[nemesis]\nid=danpung\n",
                "BUILD": (
                    f"{fmt.LABEL} target=NEEV.KOR.S5W_M.V040.001.261103 variant=fast "
                    f"tier={tier} livepatch=1.17.2 wave={fmt.WAVE}\n"
                    f"commit={commit_sha} product_commit={commit_sha} test_commit={commit_sha}\n"
                ).encode("ascii"),
                "dp-manager/control.sh": b"#!/system/bin/sh\n" + extra_payload,
            }
            inner_zip = fmt.make_zip(inner_members)
            payload_sha = fmt.payload_sha256(inner_members)
            breceipt = {
                "commit": commit_sha, "product_commit": commit_sha, "test_commit": commit_sha,
                "wave": fmt.WAVE, "version": fmt.VERSION, "build_tier": tier,
                "package_variant": "fast", "backend_sources_sha256": back_sha,
                "outer_sources": 0, "package_sha256": fmt.sha256(inner_zip),
                "payload_sha256": payload_sha,
                "members": {k: fmt.sha256(v) for k, v in sorted(inner_members.items())},
            }
            outer_bytes = fmt.make_zip({
                "NEMESIS.data": b"[nemesis]\nversion=1.0\ntype=install\npath=packages/danpung.zip\n",
                "packages/danpung.zip": inner_zip,
                "BUILD_RECEIPT.json": dump(breceipt),
            })
            return outer_bytes, payload_sha

        zip_a_bytes, payload_sha = make_archive(head_a)
        zip_b_bytes, payload_sha_b = make_archive(head_b)
        self.assertEqual(payload_sha, payload_sha_b)
        self.assertNotEqual(fmt.sha256(zip_a_bytes), fmt.sha256(zip_b_bytes))
        zip_a = self.work / "a.zip"
        zip_b = self.work / "b.zip"
        zip_a.write_bytes(zip_a_bytes)
        zip_b.write_bytes(zip_b_bytes)

        passed = [f"m.C.test_{v}" for v in sorted(needed)]
        saved_receipt = {
            "schema": 2, "status": "PASS", "wave": fmt.WAVE,
            "commit": head_a, "product_commit": head_a, "test_commit": head_a,
            "source_sha256": src_sha, "backend_sources_sha256": back_sha,
            "archive_sha256": fmt.sha256(zip_a_bytes), "payload_sha256": payload_sha,
            "build_tier": "fast-test", "package_variant": "fast",
            "private_ledger": False, "ledger_sha256": None, "incident_index_sha256": None,
            "binding_sha256": binding_sha,
            "binding_violations": [], "binding_artifact_problems": [],
            "archive_required_unbound": [], "driver_problems": [], "trace_errors": [],
            "required_variants": sorted(needed), "missing": [], "skipped": [],
            "failed": [], "expected_failures": [], "discovered": passed, "passed": passed,
        }
        receipt_path = self.work / "cp-history-receipt.json"
        receipt_path.write_text(json.dumps(saved_receipt), encoding="utf-8", newline="\n")

        with (
            patch.object(cp_history_check, "source_digest", return_value=src_sha),
            patch.object(cp_history_check, "backend_digest", return_value=back_sha),
            patch.object(cp_history_check, "checkout_commit", return_value=head_b),
        ):
            # Exact archive match
            exact = cp_history_check.verify_receipt(
                receipt_path, archive=zip_a, binding_path=binding_file, needed=needed,
            )
            self.assertTrue(exact["exact_archive_match"])
            self.assertFalse(exact["rebound"])
            # Commit-only re-binding (same payload_sha256 & source/backend digests, new outer commit)
            rebound = cp_history_check.verify_receipt(
                receipt_path, archive=zip_b, binding_path=binding_file, needed=needed,
            )
            self.assertFalse(rebound["exact_archive_match"])
            self.assertTrue(rebound["rebound"])
            # 1-byte payload change MUST fail closed
            zip_mut = self.work / "mut.zip"
            zip_mut.write_bytes(make_archive(head_b, extra_payload=b"#x\n")[0])
            with self.assertRaisesRegex(ValueError, "payload_sha256"):
                cp_history_check.verify_receipt(
                    receipt_path, archive=zip_mut, binding_path=binding_file, needed=needed,
                )
            # Tier mismatch MUST fail closed
            zip_rel = self.work / "rel.zip"
            zip_rel.write_bytes(make_archive(head_b, tier="official-release")[0])
            with self.assertRaisesRegex(ValueError, "build_tier"):
                cp_history_check.verify_receipt(
                    receipt_path, archive=zip_rel, binding_path=binding_file, needed=needed,
                )
            # Non-PASS receipt MUST fail closed
            bad_rec = self.work / "bad-rec.json"
            bad_rec.write_text(json.dumps(dict(saved_receipt, status="FAIL")), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "PASS"):
                cp_history_check.verify_receipt(
                    bad_rec, archive=zip_a, binding_path=binding_file, needed=needed,
                )
            # Source drift MUST fail closed
            with patch.object(cp_history_check, "source_digest", return_value="9" * 64):
                with self.assertRaisesRegex(ValueError, "source_sha256"):
                    cp_history_check.verify_receipt(
                        receipt_path, archive=zip_a, binding_path=binding_file, needed=needed,
                    )
            # Strict without ledger MUST fail closed
            with self.assertRaisesRegex(ValueError, "--ledger"):
                cp_history_check.verify_receipt(
                    receipt_path, archive=zip_b, strict=True, binding_path=binding_file, needed=needed,
                )
            # P1-6: strict verify-receipt MUST reject non-strict / legacy receipts lacking strict_all_engines=True
            ledger_file = self.work / "fake-ledger.md"
            ledger_file.write_text("# synthetic ledger\n", encoding="utf-8")
            ledger_sha = fmt.sha256(ledger_file.read_bytes())
            idx_sha = "d" * 64
            with (
                patch.object(cp_history_check, "ledger_variants", return_value=(needed, idx_sha)),
                patch.object(cp_history_check, "verify_package_revision", return_value=fmt.WAVE),
            ):
                non_strict_rec = self.work / "non-strict.json"
                non_strict_doc = dict(
                    saved_receipt, private_ledger=True, ledger_sha256=ledger_sha,
                    incident_index_sha256=idx_sha, strict_all_engines=False, require_all_stock=False,
                )
                non_strict_rec.write_text(json.dumps(non_strict_doc), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "strict-all-engines|비엄격"):
                    cp_history_check.verify_receipt(
                        non_strict_rec, archive=zip_b, ledger=ledger_file, strict=True,
                        binding_path=binding_file, needed=needed,
                    )
                # Legacy receipt missing strict_all_engines key MUST also fail closed under strict=True
                legacy_rec = self.work / "legacy-strict.json"
                legacy_doc = {k: v for k, v in non_strict_doc.items()
                              if k not in ("strict_all_engines", "require_all_stock")}
                legacy_rec.write_text(json.dumps(legacy_doc), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "strict-all-engines|비엄격"):
                    cp_history_check.verify_receipt(
                        legacy_rec, archive=zip_b, ledger=ledger_file, strict=True,
                        binding_path=binding_file, needed=needed,
                    )
                # Explicit strict_all_engines=True receipt passes under strict=True
                strict_rec = self.work / "strict-ok.json"
                strict_doc = dict(
                    non_strict_doc, strict_all_engines=True, require_all_stock=True,
                    verification_scope="strict-all-engines",
                )
                for key in ("strict_all_engines", "require_all_stock"):
                    for value in (None, False, 1, "true"):
                        with self.subTest(key=key, value=value):
                            incomplete = strict_doc.copy()
                            if value is None:
                                del incomplete[key]
                            else:
                                incomplete[key] = value
                            legacy_rec.write_text(json.dumps(incomplete), encoding="utf-8")
                            with self.assertRaisesRegex(ValueError, "strict-all-engines"):
                                cp_history_check.verify_receipt(
                                    legacy_rec, archive=zip_b, ledger=ledger_file, strict=True,
                                    binding_path=binding_file, needed=needed,
                                )
                strict_rec.write_text(json.dumps(strict_doc), encoding="utf-8")
                ok_strict = cp_history_check.verify_receipt(
                    strict_rec, archive=zip_b, ledger=ledger_file, strict=True,
                    binding_path=binding_file, needed=needed,
                )
                self.assertTrue(ok_strict["strict_all_engines"])
                self.assertEqual(ok_strict["verification_scope"], "strict-all-engines")

    def test_porter_dedup_digest_and_vehicle_jobs_auto(self):
        if str(ROOT / "toolchain/chain") not in sys.path:
            sys.path.insert(0, str(ROOT / "toolchain/chain"))
        import porter_stage as ps

        self.assertEqual(ps._resolve_vehicle_jobs("auto", cpu_count=16), 4)
        self.assertEqual(ps._resolve_vehicle_jobs("auto", cpu_count=2), 2)
        self.assertEqual(ps._resolve_vehicle_jobs("3", cpu_count=16), 3)
        for bad in ("0", "5", "nope"):
            with self.assertRaises(RuntimeError):
                ps._resolve_vehicle_jobs(bad)

        def make_stock(name: str, mutate: tuple[str, bytes] | None = None) -> Path:
            root = self.work / name
            (root / "app").mkdir(parents=True)
            (root / "framework").mkdir(parents=True)
            for app in fmt.PORTER_APPS:
                (root / "app" / f"{app}.odex").write_bytes(b"odex-" + app.encode())
                (root / "app" / f"{app}.apk").write_bytes(b"apk-" + app.encode())
            (root / "framework/core.odex").write_bytes(b"fw-core")
            if mutate is not None:
                (root / mutate[0]).write_bytes(mutate[1])
            return root

        s_ax1 = make_stock("ax1")
        s_nx4 = make_stock("nx4")
        self.assertEqual(ps._vehicle_input_digest(s_ax1), ps._vehicle_input_digest(s_nx4))
        for rel, data in (
            ("app/Bluetooth.odex", b"diff"),
            ("app/Bluetooth.apk", b"diff"),
            ("framework/core.odex", b"diff"),
        ):
            s_diff = make_stock("diff-" + rel.replace("/", "_"), (rel, data))
            self.assertNotEqual(ps._vehicle_input_digest(s_ax1), ps._vehicle_input_digest(s_diff))

        lead_dir = self.work / "verify-ax1"
        peer_dir = self.work / "verify-nx4"
        lead_dir.mkdir()
        apps_report = {}
        for app in fmt.PORTER_APPS:
            dex = b"dex\n035\x00" + app.encode()
            (lead_dir / f"{app}.rebuilt.dex").write_bytes(dex)
            apps_report[app] = {"rebuilt_dex_sha256": fmt.sha256(dex)}
        lead_report = {"pass": True, "apps": apps_report, "dalvik_verify": {a: {"pass": True, "violations": 0} for a in fmt.PORTER_APPS}}
        cloned = ps._clone_verified_vehicle_outputs(
            lead_dir, peer_dir, lead_report, lead_model="ax1", input_digest="a" * 64,
        )
        self.assertEqual(cloned["deduplicated_from"], "ax1")
        self.assertEqual(cloned["input_digest"], "a" * 64)
        for app in fmt.PORTER_APPS:
            self.assertEqual((peer_dir / f"{app}.rebuilt.dex").read_bytes(), (lead_dir / f"{app}.rebuilt.dex").read_bytes())


if __name__ == "__main__":
    unittest.main()
