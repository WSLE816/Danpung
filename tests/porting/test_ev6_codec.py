"""EV6 설정·helper의 설치 계약과 V039 내장 변환기의 r5 동작을 확인한다."""
import json
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import struct
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault
import ev6_codec
import package_usb


class CodecPackageTest(unittest.TestCase):
    def test_independent_plt_and_forwarded_reapplication(self):
        path = os.environ.get("DANPUNG_TEST_CODEC_STUB")
        if not path:
            self.skipTest("DANPUNG_TEST_CODEC_STUB에 검증된 EV6 또는 NX4 V036 원본 지정")
        try:
            package_usb.template_engine().find_qemu(None)
        except SystemExit:
            self.skipTest("ARM QEMU 필요")
        before = Path(path).read_bytes()
        self.assertEqual(hashlib.md5(before).hexdigest(), "246865164c625a55705d5239577b7c89")
        def apply(data):
            return package_usb.native_feature_output(ev6_codec.FEATURE, bytes(data), include_adapter=True)
        self.assertEqual(hashlib.md5(apply(before)).hexdigest(), "8bdf0a2a178abf79a2cbda881d5e8264")
        # Move dlopen/dlsym to *non-adjacent* slots in the first segment's unused page suffix.
        # The existing ARM entry points become forwarding branches for other stock callers.
        moved = bytearray(before)
        struct.pack_into("<II", moved, 52 + 2*32 + 16, 0xced0, 0xced0)
        for old, new, got in [(0x33f0,0xce80,0xef80),(0x33fc,0xceac,0xef84)]:
            displacement = got - new - 8
            self.assertEqual(displacement & ~4095, 0x2000)
            struct.pack_into("<III", moved, new, 0xe28fc000, 0xe28cca02, 0xe5bcf000 | (displacement & 4095))
            struct.pack_into("<III", moved, old, 0xea000000 | ((new-old-8)>>2), 0xe1a00000, 0xe1a00000)
        output = apply(moved)
        self.assertEqual(apply(output), output)
        for at, target in [(0x455e,0xce80),(0x456c,0xceac)]:
            hi, lo = struct.unpack_from("<HH", output, at)
            sign = (hi >> 10) & 1
            bits = (sign << 24) | ((1^sign^((lo>>13)&1))<<23) | ((1^sign^((lo>>11)&1))<<22) | ((hi&1023)<<12) | ((lo&2047)<<1)
            self.assertEqual(((at+4)&~3) + (bits-(1<<25) if sign else bits), target)
        duplicate = moved.copy()
        duplicate[0x33f0:0x33fc] = before[0x33f0:0x33fc]
        with self.assertRaises(ValueError):
            apply(duplicate)
        corrupt = moved.copy()
        corrupt[0x4554] ^= 1
        with self.assertRaises(ValueError):
            apply(corrupt)

    def test_helper_is_selected_by_profile(self):
        self.assertFalse(ev6_codec.profile_uses_adapter({}))
        self.assertTrue(ev6_codec.profile_uses_adapter({"native_codec_adapter": "ev6aac"}))
        with self.assertRaises(ValueError):
            ev6_codec.profile_uses_adapter({"native_codec_adapter": "unknown"})
        normal, stamp = ev6_codec.package_members()
        addon, other_stamp = ev6_codec.package_members(True)
        self.assertEqual(set(addon) - set(normal), {ev6_codec.HELPER})
        self.assertEqual(stamp, other_stamp)
        self.assertEqual(addon[ev6_codec.PREFIX + "converter.S"], (ev6_codec.SOURCE / "converter.S").read_bytes())
        self.assertFalse(any(k.endswith(".lpd") for k in addon))
        with self.assertRaises(ValueError):
            ev6_codec.check_adapter_stock(None)

    def test_reference_pass_through_and_mismatched_profile(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        system = vault / "stock/hyundai/neev/kor/260902/system"
        utils = system / "lib/libCarPlayUtils.so"
        if not utils.is_file():
            self.skipTest("국내 V039 순정 Utils 필요")
        try:
            package_usb.template_engine().find_qemu(None)
        except SystemExit:
            self.skipTest("ARM QEMU 필요")
        before = utils.read_bytes()
        for data in (before, before + b"unchanged unrelated trailer"):
            self.assertEqual(package_usb.native_feature_output(ev6_codec.FEATURE, data), data)
        with self.assertRaisesRegex(ValueError, "스텁"):
            ev6_codec.check_adapter_stock(system)
        for adapter in (False, True):
            with self.assertRaises(ValueError):
                package_usb.native_feature_output(ev6_codec.FEATURE, before[:128], include_adapter=adapter)

    def test_preinstall_selects_owned_helper_and_real_backends(self):
        cached_mksh = Path.home() / ".cache/danpung/privacy-mksh-R43/mksh"
        shell = os.environ.get("MKSH") or (str(cached_mksh) if cached_mksh.is_file() else shutil.which("mksh"))
        if not shell:
            self.skipTest("mksh 필요")
        try:
            qemu = package_usb.template_engine().find_qemu(None)
        except SystemExit:
            self.skipTest("ARM QEMU 필요")
        pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
        root_prefix = []
        if hasattr(os, "geteuid") and os.geteuid() != 0:
            unshare = shutil.which("unshare")
            if not unshare or subprocess.run([unshare, "-r", "true"], capture_output=True).returncode != 0:
                self.skipTest("비루트 실행에는 unshare -r 지원이 필요합니다")
            root_prefix = [unshare, "-r"]
        dcore_bytes, _ = package_usb.d_native_runtime(None, (), pins)
        pre_bytes = (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes()
        self.assertIn(b"exec ./bin/DCore hook pre", pre_bytes)
        cluster_symbols = b"\0".join((
            b"updateTBTInfo", b"updateTBTSubInfo", b"updateTBTSubInfo2C", b"updateTBTTrapInfo",
            b"updateTPTurnList", b"updateTPTurnListNew", b"updateTPCrossroadName",
            b"updateTPFlexibleDestinationName", b"updateLaneInfo", b"updateOperationStatus",
            b"responseNaviAliveStatus",
        ))
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            pkg = work / "pkg"
            system = work / "system/lib"
            vendor = work / "vendor/lib"
            status = work / "data/nemesis/livepatch/pkg/danpung/status"
            receipt = work / "data/nemesis/danpung-native/install"
            props = work / "props"
            for p in (pkg / "bin", pkg / "scripts", system, vendor, work / "system/xbin",
                      work / "system/framework", status.parent, props):
                p.mkdir(parents=True, exist_ok=True)
            real_dcore = work / "DCore.arm"
            real_dcore.write_bytes(dcore_bytes)
            real_dcore.chmod(0o755)
            dcore_wrap = pkg / "bin/DCore"
            dcore_wrap.write_text(f'#!/bin/sh\nexec "{qemu}" "{real_dcore}" "$@"\n', encoding="utf-8")
            dcore_wrap.chmod(0o755)
            hook = pkg / "scripts/pre.sh"
            hook.write_bytes(pre_bytes)
            hook.chmod(0o755)
            nemesis = work / "system/xbin/nemesis"
            nemesis.write_text(
                "#!/bin/sh\ncase \"$1\" in version) echo 1.17.2;; livepatch) echo 'wrapper=1 safe=0';; *) exit 1;; esac\n",
                encoding="utf-8",
            )
            nemesis.chmod(0o755)
            (work / "system/framework/automotive.odex").write_bytes(cluster_symbols)
            (props / "ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902", encoding="utf-8")
            (props / "ro.mobis.targetdir").write_text("/system/onebin/neev_kr", encoding="utf-8")
            (pkg / "NEMESIS.data").write_text(
                "[nemesis]\nid=danpung\nos=NEEV.KOR.0000.V039.001.260902\nmodels=neev_kr\n",
                encoding="utf-8",
            )
            (system / "libopus.so").write_text("opus\n", encoding="utf-8")
            # Each file lists the role it passes. The actual ELF checker runs in the other case.
            exe = pkg / "bin/lp-danpung"
            exe.write_text("#!/bin/sh\n[ \"$1\" = audit-audio ] || exit 2\n"
                           "IFS= read -r role < \"$3\" || exit 20\n[ \"$2" + "\" = \"$role\" ] || exit 23\n",
                           encoding="utf-8")
            exe.chmod(0o755)
            env = {**os.environ, "DANPUNG_ROOT": str(work), "DANPUNG_PROP_MOCK_DIR": str(props)}

            def check(label, expected):
                if receipt.exists():
                    receipt.unlink()
                result = subprocess.run([*root_prefix, shell, hook], cwd=pkg, env=env, capture_output=True, timeout=15)
                self.assertEqual(result.returncode == 0, expected == 0, (label, result.returncode, result.stderr))
                self.assertEqual(receipt.read_text(encoding="utf-8"), f"v1 {expected} 0\n", label)

            utils = system / "libCarPlayUtils.so"
            utils.write_text("utils\n", encoding="utf-8")
            check("내장", 0)
            loose = system / "libev6aac.so"
            loose.write_text("ev6-helper\n", encoding="utf-8")
            check("미관리 helper", 23)
            loose.unlink()
            staged = pkg / ev6_codec.HELPER
            staged.parent.mkdir(parents=True)
            staged.write_text("ev6-helper\n", encoding="utf-8")
            check("내장 펌웨어에 EV6 설정", 23)
            utils.write_text("utils-ev6-stub\n", encoding="utf-8")
            check("FDK 양쪽 없음", 24)
            (vendor / "libstagefright_soft_aacdec.so").write_text("incomplete\n", encoding="utf-8")
            (system / "libbt-codec_aac_dec.so").write_text("fdk-bt\n", encoding="utf-8")
            check("두 번째 FDK로 연결", 0)
            (vendor / "libCarPlayUtils.so").write_text("utils-ev6-stub\n", encoding="utf-8")
            check("vendor 우선 파일", 23)
            (vendor / "libCarPlayUtils.so").unlink()
            loose.write_text("ev6-helper\n", encoding="utf-8")
            utils.write_text("utils-ev6-forwarded\n", encoding="utf-8")
            check("미관리 forwarder", 23)
            status.write_text("/system/lib/libev6aac.so\tok\tchecked\n", encoding="utf-8")
            check("같은 LivePatch 갱신", 0)
            loose.write_text("ev6-previous\n", encoding="utf-8")
            check("단풍 소유 이전 어댑터 교체", 0)
            status.unlink()
            check("소유 증거 없는 이전 어댑터", 23)
            status.write_text("/system/lib/libev6aac.so\tok\tchecked\n", encoding="utf-8")
            staged.write_text("ev6-previous\n", encoding="utf-8")
            check("새 패키지에 이전 어댑터 금지", 23)
            staged.write_text("ev6-helper\n", encoding="utf-8")
            loose.write_text("changed\n", encoding="utf-8")
            check("설치된 어댑터 손상", 23)
            loose.write_text("ev6-helper\n", encoding="utf-8")
            staged.write_text("changed\n", encoding="utf-8")
            check("helper 손상", 23)

    def test_new_profile_qualifies_all_five_and_keeps_previous_file_on_failure(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        system = vault / "stock/hyundai/neev/kor/260902/system"
        if not (system / "lib/libCarPlayUtils.so").is_file():
            self.skipTest("정식 V039 순정 덤프 필요")
        try:
            package_usb.template_engine().find_qemu(None)
        except SystemExit:
            self.skipTest("ARM QEMU 필요")
        import package_format as fmt
        from vehicle_port import REFERENCE
        released = REFERENCE.read_bytes()
        reference = json.loads(released)
        current = fmt.verification_profile(json.loads(released), linux_verify=True, strict=False)
        cli = [sys.executable, "-I", "-B", str(ROOT / "tools/vehicle_port.py")]
        with tempfile.TemporaryDirectory() as temp:
            out = Path(temp) / "profile"
            subprocess.run([*cli, "new", "--id", "hyundai/neev/kor/fixture", "--model", reference["model"],
                            "--product", reference["stock_product"], "--target", reference["target_product"],
                            "--name", "정식 순정 대조", "--stock", system, "--output", out],
                           capture_output=True, check=True, timeout=120)
            path = out / "profile.json"
            cmd = [*cli, "qualify-native", "--profile", path, "--stock", system]
            draft = json.loads(path.read_bytes())
            original = next(p for p in reference["patches"] if p["index"] == 3)
            planned = next(p for p in current["patches"] if p["index"] == 3)
            actual = next(p for p in draft["patches"] if p["index"] == 3)
            self.assertEqual((actual["out_md5"], actual["output_sha256"]),
                             (planned["out_md5"], planned["output_sha256"]))
            if original["output_sha256"] != planned["output_sha256"]:
                # Only new drafts use this build's expected outputs. An older one
                # still requires explicit review instead of automatic rebinding.
                actual.update(out_md5=original["out_md5"], output_sha256=original["output_sha256"])
                stale = out / "stale.json"
                stale.write_text(json.dumps(draft) + "\n", encoding="utf-8")
                previous = stale.read_bytes()
                rejected = subprocess.run([*cli, "qualify-native", "--profile", stale, "--stock", system],
                                          capture_output=True, timeout=120)
                self.assertNotEqual(rejected.returncode, 0)
                self.assertIn(b"libCarPlayCore.so", rejected.stderr)
                self.assertEqual(stale.read_bytes(), previous)
            subprocess.run(cmd, capture_output=True, check=True, timeout=120)
            self.assertEqual(REFERENCE.read_bytes(), released)
            profile = json.loads(path.read_bytes())
            self.assertFalse(ev6_codec.profile_uses_adapter(profile))
            for idx, (soname, feature) in fmt.NATIVE_TARGETS.items():
                row = next(r for r in profile["patches"] if r["index"] == idx)
                expected = next(r for r in current["patches"] if r["index"] == idx)
                self.assertEqual((row["key"], row["native_recipe"], row["out_md5"], row["output_sha256"], row["pkg_delta"]),
                                 (soname, feature, expected["out_md5"], expected["output_sha256"], None))
            # Last required target fails qualification after the preceding outputs were recomputed.
            next(r for r in profile["patches"] if r["key"] == ev6_codec.SONAME)["output_sha256"] = "0" * 64
            path.write_text(json.dumps(profile) + "\n")
            previous = path.read_bytes()
            result = subprocess.run(cmd, capture_output=True, timeout=120)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(path.read_bytes(), previous)


if __name__ == "__main__":
    unittest.main()
