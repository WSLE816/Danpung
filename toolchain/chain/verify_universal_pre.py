"""ARM DCore preinstall이 7개 순정 프로필에서 선택하는 실제 ZIP 지문 팩을 대조한다."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

import package_format as fmt
import package_usb
from common import require


def verify_selection(archive, stock_profiles, pack039, pack040, work):
    inner = fmt.read_zip(fmt.read_zip(archive.read_bytes())["packages/danpung.zip"])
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
                if name.startswith(("bin/", "files/porter-", "files/lp/")) or name == "NEMESIS.data":
                    target = stage / name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(data)
            for name in ("bin/DCore", "bin/lp-danpung"):
                (stage / name).chmod(0o755)
            props = root / "props"
            props.mkdir()
            (root / "data/nemesis").mkdir(parents=True)
            (props / "ro.build.product").write_text(profile["stock_product"], encoding="ascii")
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
            for attempt in (1, 2):
                result = subprocess.run(cmd, cwd=stage, env=env, capture_output=True, timeout=90)
                require(result.returncode == 0, f"{key} preinstall attempt {attempt}: {result.stderr!r}")
                actual_files = {p.relative_to(active): p.read_bytes() for p in active.rglob("*") if p.is_file()}
                checked_files = {p.relative_to(expected): p.read_bytes() for p in expected.rglob("*") if p.is_file()}
                require(len(actual_files) == 28 and actual_files == checked_files,
                        f"{key} preinstall differs from the 7-app porter serve input")
            rows[key] = {"selected": selected, "files_equal_to_porter_serve": 28, "preinstall_runs": 2,
                         "audio_precondition": "provider-audit" if opus.is_file() else "fixture"}
    return {"profiles": rows, "nemesis_service": "fixture", "dcore_sha256": fmt.sha256(inner["bin/DCore"])}
