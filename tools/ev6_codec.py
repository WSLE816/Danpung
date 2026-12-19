"""CarPlayUtils 전용 어셈블리와 선택형 EV6 AAC/Opus 변환기를 패키징한다."""
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import tempfile
from vehicle_port import ROOT

FEATURE = "carplay-utils-converter"
SONAME = "libCarPlayUtils.so"
PREFIX = "files/native-porter/" + FEATURE + "/"
SOURCE = ROOT / "src/ev6aac"
HELPER = PREFIX + "libev6aac.so"


def profile_uses_adapter(profile):
    setting = profile.get("native_codec_adapter")
    if setting is not None and setting != "ev6aac":
        raise ValueError("native_codec_adapter는 ev6aac 또는 생략만 허용합니다.")
    return setting == "ev6aac"


def package_members(include_adapter=False):
    pins = json.loads((SOURCE / "prebuilt/manifest.json").read_bytes())
    expected_sources = {"src/ev6aac/" + n for n in ("ev6aac.rs", "providers.rs", "stream.rs", "ev6aac.c",
                                                    "converter.S", "utils.ld", "recipe.json")}
    expected_sources.update({"toolchain/native-features/build_ev6aac.py", "toolchain/native-source/BUILD.json",
                             "toolchain/native-source/build.py"})
    if (set(pins["sources"]) != expected_sources
            or set(pins["outputs"]) != {"converter.bin", "libev6aac.so"}):
        raise ValueError("EV6 변환기 빌드 입력 또는 산출물 목록 불일치")
    for name, digest in pins["sources"].items():
        if sha256((ROOT / name).read_bytes()).hexdigest() != digest:
            raise ValueError("EV6 변환기 빌드 소스와 검증 지문 불일치")
    files = {PREFIX + name: (SOURCE / name).read_bytes() for name in ("converter.S", "utils.ld", "recipe.json")}
    recipe = json.loads(files[PREFIX + "recipe.json"])
    if (recipe["feature"], recipe["soname"], recipe["object_sha256"]) != (
            FEATURE, SONAME, pins["outputs"]["converter.bin"]):
        raise ValueError("EV6 변환기 레시피와 조립 결과 불일치")
    names = ["converter.bin", "libev6aac.so"] if include_adapter else ["converter.bin"]
    for name in names:
        data = (SOURCE / "prebuilt" / name).read_bytes()
        if sha256(data).hexdigest() != pins["outputs"][name]:
            raise ValueError("EV6 변환기 산출물과 검증 지문 불일치")
        files[PREFIX + name] = data
    fp = (pins["outputs"]["converter.bin"] + "\n").encode("ascii")
    files[PREFIX + "fragment.fp"] = fp
    return files, f"asmfrag|{SONAME}|{FEATURE}|{sha256(fp).hexdigest()}\n".encode("ascii")


def check_adapter_stock(stock_root):
    """명시적으로 요청한 EV6 어댑터를 같은 ARM 실행기로 원본과 백엔드에서 확인한다."""
    from package_usb import native_feature_output, template_engine

    if stock_root is None:
        raise ValueError("EV6 어댑터에는 순정 system 및 코덱 라이브러리가 필요합니다.")
    system = Path(stock_root).resolve()
    vendor_libs = {(p / "lib").resolve() for p in (system / "vendor", system.parent / "vendor")
                   if (p / "lib").is_dir()}
    if len(vendor_libs) > 1:
        raise ValueError("순정 vendor 라이브러리 폴더가 둘 이상입니다.")
    folders = [*vendor_libs, system / "lib"]

    def provider(name):
        return next((p / name for p in folders if (p / name).exists() or (p / name).is_symlink()), None)

    utils = provider(SONAME)
    if utils != system / "lib" / SONAME or provider("libev6aac.so") is not None:
        raise ValueError("EV6 어댑터에는 순정 system/lib/libCarPlayUtils.so 및 빈 helper 경로가 필요합니다.")
    engine = template_engine()
    qemu = engine.find_qemu(None)
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        auditor = work / "lp-danpung"
        auditor.write_bytes(engine.TEMPLATE_PATH.read_bytes())
        auditor.chmod(0o755)

        def qualifies(role, path):
            if path is None or not path.is_file() or path.is_symlink():
                return False
            probe = subprocess.run([qemu, auditor, "audit-audio", role, path], capture_output=True, timeout=30)
            return probe.returncode == 0

        if not qualifies("utils-ev6-stub", utils):
            raise ValueError("차량 순정 CarPlayUtils의 EV6 변환기 스텁을 확인할 수 없습니다.")
        if not qualifies("opus", provider("libopus.so")):
            raise ValueError("차량에서 불러올 Opus 인코더·디코더가 필요합니다.")
        if not any(qualifies(role, provider(name)) for role, name in (
                ("fdk-soft", "libstagefright_soft_aacdec.so"), ("fdk-bt", "libbt-codec_aac_dec.so"))):
            raise ValueError("차량에서 불러올 FDK AAC 디코더 함수 6개가 필요합니다.")
        members, _ = package_members(include_adapter=True)
        helper = work / "libev6aac.so"
        helper.write_bytes(members[HELPER])
        if not qualifies("ev6-helper", helper):
            raise ValueError("패키지에 포함된 EV6 어댑터 ELF 지문 또는 함수 불일치")
        out = work / "forwarded.so"
        out.write_bytes(native_feature_output(FEATURE, utils.read_bytes(), include_adapter=True))
        if not qualifies("utils-ev6-forwarded", out):
            raise ValueError("ARM 포터가 EV6 순정 입력에서 변환기 5개의 출력을 재현하지 못했습니다.")
