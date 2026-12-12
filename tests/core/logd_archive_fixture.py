"""F08/F10에서 실제로 실행할 후보 ZIP 멤버를 같은 배포 핀으로 확인한다."""
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import zipfile


ROOT = Path(__file__).resolve().parents[2]


def local_dcore_candidates():
    if override := os.environ.get("DANPUNG_DCORE_BIN"):
        return [Path(override)]
    products = ROOT / "build/d-native"
    return [products / "bin/DCore", *sorted(products.glob("*/bin/DCore"))]


def logd_members(scripts, *, with_dcore=False):
    pinned = (json.loads((ROOT / "packaging/binary-pins.json").read_bytes())["d-native/bin/DCore"]
              if with_dcore else None)
    archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
    if archive is not None:
        with zipfile.ZipFile(archive) as outer, zipfile.ZipFile(io.BytesIO(outer.read("packages/danpung.zip"))) as pkg:
            members = {name: pkg.read("dp-manager/" + name) for name in scripts}
            if with_dcore:
                members["DCore"] = pkg.read("bin/DCore")
    else:
        members = {name: (ROOT / "packaging/runtime/dp-manager" / name).read_bytes() for name in scripts}
        if with_dcore:
            for exe in local_dcore_candidates():
                if exe.is_file():
                    data = exe.read_bytes()
                    if hashlib.sha256(data).hexdigest() == pinned:
                        members["DCore"] = data
                        break
            else:
                raise AssertionError("build/d-native에서 배포 핀이 일치하는 bin/DCore를 찾을 수 없습니다")
    if with_dcore and hashlib.sha256(members["DCore"]).hexdigest() != pinned:
        raise AssertionError("후보 ZIP bin/DCore SHA-256 배포 핀 불일치")
    return members


def qemu_arm():
    for candidate in (os.environ.get("DANPUNG_TEST_QEMU"), os.environ.get("QEMU_ARM"),
                      shutil.which("qemu-arm-static"), Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static",
                      Path.home() / ".cache/danpung/qemu-root/usr/bin/qemu-arm-static"):
        if candidate and Path(candidate).is_file():
            return str(Path(candidate).resolve())
    raise RuntimeError("로그 하니스에 qemu-arm-static이 필요합니다")


def native_logd(directory):
    """후보 ZIP, 지정 ELF 또는 현행 소스 빌드로 실행할 로거를 선택한다."""
    from tests.core.test_dlogd_parity import RustEngine, rust_engine
    if os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
        exe = directory / "DCore"
        exe.write_bytes(logd_members([], with_dcore=True)["DCore"])
        exe.chmod(0o755)
    elif override := os.getenv("DANPUNG_DCORE_BIN"):
        exe = Path(override).resolve()
    else:
        engine, error = rust_engine()
        if not engine:
            raise RuntimeError(error)
        return engine
    header = exe.read_bytes()[:20]
    if header[:4] != b"\x7fELF":
        raise AssertionError("DCore ELF 헤더 오류")
    return RustEngine(exe, qemu_arm() if int.from_bytes(header[18:20],"little") == 40 else None)
