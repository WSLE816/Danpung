"""EV6 실물 없이 조건부 helper의 ZIP·NEMESIS 파일 계약과 설치 훅을 연동 시험한다."""
from hashlib import md5, sha256
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT)]
from private_vault import find_private_vault
import ev6_codec
import package_format as fmt
import package_usb
from vehicle_port import REFERENCE, dump
from tests.porting.native_package import build_external


def command(path, body):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("#!/bin/sh\n" + body + "\n")
    path.chmod(0o755)


class ConditionalPackageTest(unittest.TestCase):
    def test_selective_file_from_zip_to_install_and_integrity(self):
        mksh = os.environ.get("MKSH") or shutil.which("mksh")
        if not mksh:
            self.skipTest("KitKat mksh 필요")
        try:
            qemu = package_usb.template_engine().find_qemu(None)
        except SystemExit:
            self.skipTest("ARM QEMU 필요")
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        stock = vault / "stock/hyundai/neev/kor/260902/system"
        if not (stock / "lib/libCarPlayUtils.so").is_file():
            self.skipTest("V039 원본 및 비공개 소스 빌드 결과 필요")
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            profile = json.loads(REFERENCE.read_bytes())
            # Build an isolated synthetic foreign stock copy with dedicated model ev6fix_kr
            # so EV6FIX.KOR.0000.V039.001.260902 does not reuse bundled model neev_kr.
            model = "ev6fix_kr"
            temp_stock = root / "stock"
            for rel in profile["stock"]:
                dst_rel = rel.replace("onebin/neev_kr/", f"onebin/{model}/")
                dst = temp_stock / dst_rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(stock / rel, dst)
            profile["stock"] = {
                rel.replace("onebin/neev_kr/", f"onebin/{model}/"): meta
                for rel, meta in profile["stock"].items()
            }
            for row in profile["patches"]:
                if row.get("stock_rel", "").startswith("onebin/neev_kr/"):
                    row["stock_rel"] = row["stock_rel"].replace("onebin/neev_kr/", f"onebin/{model}/")
            selector = "EV6FIX.KOR.0000.V039.001.260902"
            profile.update(
                id="test/ev6fix/kor/260902",
                reference=False,
                name="합성 코덱 프로필",
                model=model,
                native_codec_adapter="ev6aac",
                stock_product=selector,
                target_product=selector,
                selectors=[selector],
            )
            draft = root / "profile.json"
            draft.write_bytes(dump(profile))
            # Only the unavailable EV6 hardware capability is substituted. Package files, ELF
            # tools, five assembly rows, descriptor validation, ZIP output and integrity are real.
            with patch.object(ev6_codec, "check_adapter_stock", autospec=True) as capability:
                files = build_external(draft, temp_stock)
                capability.assert_called_once_with(temp_stock)
            with ZipFile(io.BytesIO(files[f"Danpung_{fmt.VERSION}_Install.zip"])) as usb:
                packed = usb.read("packages/danpung.zip")
                receipt = json.loads(usb.read("BUILD_RECEIPT.json"))
            self.assertEqual(sha256(packed).hexdigest(), receipt["package_sha256"])
            with ZipFile(io.BytesIO(packed)) as zipfile:
                members = {k: zipfile.read(k) for k in zipfile.namelist()}
            descriptor = members["NEMESIS.data"]
            meta = fmt.validate_nemesis_meta(descriptor, members)
            self.assertEqual((meta["patch_count"], meta["file_count"]), (13, 9))
            sections, _ = fmt.parse_ini_strict(descriptor.decode())
            self.assertEqual(sections["nemesis"]["os"], selector)
            self.assertEqual(sections["nemesis"]["models"], profile["model"])
            self.assertEqual(sections["patch.13"]["args"], "fragment " + ev6_codec.FEATURE)
            target = "/system/lib/libev6aac.so"
            lanes = sections["file.5"]["source"]
            self.assertEqual(lanes, fmt.d_lib_member(fmt.LABEL, "libDLanes.so", members[lanes]))
            self.assertEqual(sections["file.5"]["target"], "/system/lib/libDLanes.so")
            self.assertEqual(sections["file.6"]["target"], "/system/lib/libDCarPlay.so")
            self.assertEqual(sections["file.7"]["target"], "/system/lib/libDAA.so")
            self.assertEqual(sections["file.8"]["target"], "/system/lib/libDWireless.so")
            self.assertEqual(sections["file.9"], {"source": ev6_codec.HELPER, "target": target})
            helper = members[ev6_codec.HELPER]
            self.assertEqual(receipt["members"][ev6_codec.HELPER], sha256(helper).hexdigest())
            target_rows = members["dp-manager/livepatch-targets.txt"].decode().splitlines()
            self.assertEqual(len(target_rows), 22)
            self.assertEqual(target_rows.count("farmed /system/lib/libDLanes.so " + md5(members[lanes]).hexdigest()), 1)
            helper_row = "farmed " + target + " " + md5(helper).hexdigest()
            self.assertEqual(target_rows.count(helper_row), 1)
            for tampered in (dict(members, **{ev6_codec.HELPER: helper + b"broken"}),
                             {k: v for k,v in members.items() if k != ev6_codec.HELPER},
                             dict(members, **{"dp-manager/livepatch-targets.txt":
                                  members["dp-manager/livepatch-targets.txt"].replace(helper_row.encode(), b"")})):
                with self.assertRaises(SystemExit):
                    fmt.validate_nemesis_meta(descriptor, tampered)
            for section in (b"[file.5]", b"[file.6]", b"[file.7]", b"[file.8]", b"[file.9]"):
                with self.subTest(section=section), self.assertRaises(SystemExit):
                    fmt.validate_nemesis_meta(descriptor.replace(section, section + b"\noptional=1"), members)
            self.check_hooks_and_helper(root, members, meta, selector, helper_row, mksh, qemu)

    def check_hooks_and_helper(self, root, members, meta, selector, helper_row, mksh, qemu):
        root_prefix = []
        if hasattr(os, "geteuid") and os.geteuid() != 0:
            unshare = shutil.which("unshare")
            if not unshare or subprocess.run([unshare, "-r", "true"], capture_output=True).returncode != 0:
                self.skipTest("비루트 실행에는 unshare -r 지원이 필요합니다")
            root_prefix = [unshare, "-r"]
        stage = root / "data/nemesis/apps/danpung"
        system = root / "system"
        libs = system / "lib"
        libs.mkdir(parents=True)
        bindir = system / "bin"
        bindir.mkdir()
        for name in ("mkdir", "chmod", "mv", "rm", "grep"):
            (bindir / name).symlink_to(shutil.which(name))
        for name in ("sync", "am", "log", "setprop"):
            command(bindir / name, "exit 0")
        command(bindir / "md5", 'exec /usr/bin/md5sum "$1"')
        (bindir / "sh").symlink_to(mksh)
        props = root / "props"
        props.mkdir(parents=True, exist_ok=True)
        (props / "ro.build.product").write_text(selector, encoding="utf-8")
        (props / "ro.mobis.targetdir").write_text("/system/onebin/ev6fix_kr", encoding="utf-8")
        (props / "sys.boot_completed").write_text("1", encoding="utf-8")
        rand_dir = root / "proc/sys/kernel/random"
        rand_dir.mkdir(parents=True, exist_ok=True)
        (rand_dir / "uuid").write_text("11111111-2222-4333-8444-555555555555\n", encoding="utf-8")
        (rand_dir / "boot_id").write_text("66666666-7777-4888-8999-aaaaaaaaaaaa\n", encoding="utf-8")
        stage.mkdir(parents=True)
        # The single-model descriptor uses the direct pack. Exercise the same
        # preinstall checks as on the device, with all four inputs for each app.
        direct = tuple(f"files/porter/{item}" for app in fmt.PORTER_APPS
                       for item in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"))
        self.assertEqual(len(direct), 28)
        self.assertLessEqual(set(direct), members.keys())
        for name in ("BUILD", "NEMESIS.data", "bin/lp-danpung", "dp-manager/control.sh",
                     "files/settings-default.conf", "scripts/pre.sh", "scripts/post.sh", ev6_codec.HELPER, *direct):
            dest = stage / name
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(members[name])
        real_dcore = root / "DCore.arm"
        real_dcore.write_bytes(members["bin/DCore"])
        real_dcore.chmod(0o755)
        command(stage / "bin/DCore", f'exec "{qemu}" "{real_dcore}" "$@"')
        audit = stage / "bin/audit"
        (stage / "bin/lp-danpung").rename(audit)
        audit.chmod(0o755)
        # Route the genuine bundled helper into the actual ARM checker. Fixture files represent
        # the absent EV6 stub, FDK and Opus providers. No synthetic instructions run.
        command(stage / "bin/lp-danpung",
                'case "$2" in ev6-helper) exec "$QEMU" ./bin/audit "$@";; esac\n'
                'IFS= read -r role < "$3" || exit 20\n[ "$2" = "$role" ] || exit 23')
        for name, role in (("libCarPlayUtils.so", "utils-ev6-stub"), ("libopus.so", "opus"),
                           ("libbt-codec_aac_dec.so", "fdk-bt")):
            (libs / name).write_text(role + "\n", encoding="utf-8")
        (system / "framework").mkdir()
        cluster_symbols = b"\0".join((
            b"updateTBTInfo", b"updateTBTSubInfo", b"updateTBTSubInfo2C", b"updateTBTTrapInfo",
            b"updateTPTurnList", b"updateTPTurnListNew", b"updateTPCrossroadName",
            b"updateTPFlexibleDestinationName", b"updateLaneInfo", b"updateOperationStatus",
            b"responseNaviAliveStatus",
        ))
        (system / "framework/automotive.odex").write_bytes(cluster_symbols)
        nemesis = system / "xbin/nemesis"
        command(nemesis, 'case "$*" in version) echo 1.17.4;; livepatch|"livepatch status") echo "wrapper=1 safe=0";; esac')
        env = dict(os.environ, QEMU=str(qemu), DANPUNG_ROOT=str(root), DANPUNG_PROP_MOCK_DIR=str(props),
                   PATH=f"{bindir}:{os.environ.get('PATH', '')}")
        for hook in meta["hooks"]:
            source = members[hook].decode()
            subprocess.run([mksh, "-n"], input=source, text=True, check=True, timeout=5)
            if hook not in ("scripts/pre.sh", "scripts/post.sh"):
                continue
            mapped = source.replace("/data/nemesis", str(root / "data/nemesis"))
            ran = subprocess.run([*root_prefix, mksh, "-c", mapped], cwd=stage, env=env,
                                 capture_output=True, text=True, timeout=15)
            self.assertEqual(ran.returncode, 0, (hook, ran.stdout, ran.stderr))
        state = root / "data/nemesis/danpung-native"
        self.assertEqual((state / "install").read_text(encoding="utf-8"), "v1 0 0\n")
        self.assertRegex((state / "generation").read_text(encoding="utf-8"), r"^v2 [a-f0-9-]{36} [a-f0-9-]{36}\n$")

        # Replay the ZIP's helper row through the real DCore ctl diag integrity trampoline using
        # a temporary farm, installed output, package ownership row and NEMESIS table.
        helper = stage / ev6_codec.HELPER
        dev_dest = "/system/lib/libev6aac.so"
        dest = libs / "libev6aac.so"
        dest.write_bytes(helper.read_bytes())
        mounted = root / ("data/nemesis/livepatch/out" + dev_dest)
        mounted.parent.mkdir(parents=True, exist_ok=True)
        mounted.write_bytes(helper.read_bytes())
        hint = helper_row.rsplit(" ", 1)[1]
        (stage / "dp-manager/livepatch-targets.txt").write_text(helper_row + "\n", encoding="utf-8")
        table = root / "data/nemesis/livepatch/table"
        table.parent.mkdir(parents=True, exist_ok=True)
        table.write_text(f"{dev_dest} /data/nemesis/livepatch/out{dev_dest} - {hint}\n", encoding="utf-8")
        status = root / "data/nemesis/livepatch/pkg/danpung/status"
        status.parent.mkdir(parents=True, exist_ok=True)
        status.write_text(f"{dev_dest}\tok\tapplied\n", encoding="utf-8")
        command(nemesis, f"echo 'wrapper=1 safe=0'\necho '{dev_dest} farmed'")
        ctrl_mapped = members["dp-manager/control.sh"].decode().replace(
            "/data/nemesis", str(root / "data/nemesis")
        )
        integrity = subprocess.run([*root_prefix, mksh, "-c", ctrl_mapped, "control.sh", "diag", "integrity"],
                                   cwd=stage, env=env, capture_output=True, text=True, check=True, timeout=15)
        self.assertIn("integrity=status=ok ", integrity.stdout)
        self.assertIn("out=1/1", integrity.stdout)


if __name__ == "__main__":
    unittest.main()
