"""실제 설치 ZIP의 모든 등록 제품명에서 ARM DCore의 허용과 팩 선택을 대조한다."""
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile

import package_format as fmt
import package_usb
from common import require


def verify_selection(archive, stock_profiles, pack039, pack040, work, *, fast=False, native=False):
    inner = fmt.read_zip(fmt.read_zip(archive.read_bytes())["packages/danpung.zip"])
    if native:
        require(not fast and fmt.native_dex_index(inner) == inner[fmt.DEX_NATIVE_INDEX], "native rule set")
        require(not any(n.startswith("files/porter") or n.endswith(".lpd") for n in inner), "mixed DEX inputs")
    elif fast:
        require(not any(k.startswith("files/porter") for k in inner), "Fast must not carry a porter pack")
    else:
        require(fmt.porter_pack_index(inner) == inner[fmt.PORTER_PACK_INDEX], "firmware pack checksum list")
    qemu = package_usb.template_engine().find_qemu(None)
    runner = [] if os.geteuid() == 0 else ["unshare", "--user", "--map-root-user"]
    work.mkdir()
    rows = {}
    opus_override = os.environ.get("DANPUNG_TEST_OPUS")
    for key, stock, profile in stock_profiles:
        with tempfile.TemporaryDirectory(dir=work) as scratch:
            root = Path(scratch)
            stage = root / "stage"
            for name, data in inner.items():
                if name.startswith(("bin/", "files/porter-", "files/dex-native/", "files/lp/")) or name == "NEMESIS.data":
                    target = stage / name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(data)
            for name in ("bin/DCore", "bin/lp-danpung"):
                (stage / name).chmod(0o755)
            props = root / "props"
            props.mkdir()
            (root / "data/nemesis").mkdir(parents=True)
            (props / "ro.mobis.targetdir").write_text(profile["model"], encoding="ascii")
            framework = root / "system/framework"
            framework.mkdir(parents=True)
            shutil.copyfile(stock / "framework/automotive.odex", framework / "automotive.odex")
            services = root / "system/xbin"
            services.mkdir()
            nemesis = services / "nemesis"
            nemesis.write_bytes(b"#!/bin/sh\ncase $1 in version) echo 1.17.2;; livepatch) echo wrapper=1;; *) exit 1;; esac\n")
            nemesis.chmod(0o755)
            audio = root / "system/lib"
            audio.mkdir()
            opus = Path(opus_override) if opus_override else stock / "lib/libopus.so"
            if opus.is_file():
                shutil.copyfile(stock / "lib/libCarPlayUtils.so", audio / "libCarPlayUtils.so")
                shutil.copyfile(opus, audio / "libopus.so")
                # Use this very ZIP's ARM auditor even on hosts without binfmt_misc.
                tool = stage / "bin/lp-danpung"
                tool.rename(stage / "bin/auditor.arm")
                tool.write_text(f'#!/bin/sh\nexec {shlex.quote(str(qemu))} ./bin/auditor.arm "$@"\n')
                tool.chmod(0o755)
            else:
                # Public extraction profiles omit the separately supplied Opus provider.
                # Exercise only pack selection when a test lacks this audio input.
                for name in ("libCarPlayUtils.so", "libopus.so"):
                    (audio / name).touch()
                (stage / "bin/lp-danpung").write_bytes(b'#!/bin/sh\n[ "$1" = audit-audio ] && [ -f "$3" ]\n')
            env = dict(os.environ, DANPUNG_ROOT=str(root), DANPUNG_PROP_MOCK_DIR=str(props))
            env.pop("DANPUNG_ALLOWED_MODELS", None)
            cmd = [*runner, qemu, stage / "bin/DCore", "hook", "pre"]
            selected = "v040" if fmt.OFFICIAL_PROFILES[key].endswith("/261103") else "v039"
            expected = pack040 if selected == "v040" else pack039
            active = stage / "files/porter"
            require(not active.exists(), "preinstall active directory present before hook")
            products = profile["selectors"]
            require(profile["stock_product"] in products and profile["target_product"] in products,
                    f"{key} missing stock or target selector")
            checked_files = {} if fast or native else {
                p.relative_to(expected): p.read_bytes() for p in expected.rglob("*") if p.is_file()
            }
            for product in products:
                (props / "ro.build.product").write_text(product, encoding="ascii")
                result = subprocess.run(cmd, cwd=stage, env=env, capture_output=True, timeout=90)
                require(result.returncode == 0, f"{key} preinstall {product}: {result.stderr!r}")
                if fast or native:
                    require(not active.exists(), f"{key} exec unexpectedly activated a pack")
                    continue
                actual_files = {p.relative_to(active): p.read_bytes() for p in active.rglob("*") if p.is_file()}
                require(len(actual_files) == 28 and actual_files == checked_files,
                        f"{key} preinstall differs from the 7-app porter serve input")
            probes = {}
            if native:
                # Change only the product string. This exercises the Native
                # admission checks, not an actual release of another firmware.
                fields = profile["stock_product"].split(".")
                for version, ok in (("V038", True), ("V041", True), ("V04x", False), ("V000", False)):
                    fields[3] = version
                    (props / "ro.build.product").write_text(".".join(fields), encoding="ascii")
                    result = subprocess.run(cmd, cwd=stage, env=env, capture_output=True, timeout=90)
                    require((result.returncode == 0) == ok and not active.exists(),
                            f"{key} Native generation check {version}: {result.stderr!r}")
                    probes[version] = ok
                (props / "ro.build.product").write_text(profile["stock_product"], encoding="ascii")
                # Damage the inactive generation. Preinstall must refuse the
                # entire set before launching any of the managed patches.
                inactive = "V039" if selected == "v040" else "V040"
                damaged = stage / "files/dex-native" / inactive / "Bluetooth.dnp"
                damaged.write_bytes(damaged.read_bytes()[:-1])
                result = subprocess.run(cmd, cwd=stage, env=env, capture_output=True, timeout=90)
                require(result.returncode != 0 and not active.exists(), f"{key} accepted a damaged native recipe")
            rows[key] = {"selected": "exec" if fast else selected, "files_equal_to_porter_serve": len(checked_files),
                         **({"native_rules": 14, "damaged_rule_rejected": True,
                             "synthetic_product_checks": probes} if native else {}),
                         "preinstall_runs": len(products), "products": products,
                         "audio_precondition": "provider-audit" if opus.is_file() else "fixture"}
    return {"profiles": rows, "nemesis_service": "fixture", "dcore_sha256": fmt.sha256(inner["bin/DCore"])}
