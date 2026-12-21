"""한 후보의 회귀 실행에서 실제 바이트가 동일한 DEX 복원·해석 결과를 재사용한다."""
from contextlib import contextmanager
from contextvars import ContextVar
from copy import copy
from dataclasses import dataclass, field, replace
from hashlib import sha256
import json
import os
from pathlib import Path
import sys
from unittest.mock import patch
import zipfile

from toolchain.chain.dalvik_verify import DexImage
from tools.vehicle_port import delta_result


@dataclass
class _Artifacts:
    profile_jobs: int = 1
    deltas: dict = field(default_factory=dict)
    images: dict = field(default_factory=dict)
    translations: dict = field(default_factory=dict)


_active = ContextVar("candidate_artifacts", default=None)


@contextmanager
def artifact_session(*, profile_jobs=1):
    token = _active.set(_Artifacts(profile_jobs=profile_jobs))
    try:
        yield
    finally:
        _active.reset(token)


def profile_jobs():
    session = _active.get()
    return session.profile_jobs if session is not None else 1


def native_outputs(archive, inner, app, *, chain_receipt=None):
    """Read the packaged ARM program's bytes, bound to this USB and Java replay."""
    from tools import package_format as fmt
    from tools.cp_history_check import native_chain_tier

    def member(name):
        return inner.read(name) if isinstance(inner, zipfile.ZipFile) else inner[name]

    def digest(data):
        return sha256(data).hexdigest()

    receipt = Path(chain_receipt if chain_receipt is not None else os.environ["DANPUNG_CP_CHAIN_RECEIPT"])
    chain = json.loads(receipt.read_bytes())
    stages = chain["stages"]
    package = stages["package"]
    parity = package["dex_comparison"]
    with zipfile.ZipFile(archive) as outer:
        build = json.loads(outer.read("BUILD_RECEIPT.json"))
    if (not fmt.native_receipt(build) or native_chain_tier(chain) != build["build_tier"]
            or app not in fmt.PORTER_APPS or set(package["install_zips"]) != {"native"}
            or digest(Path(archive).read_bytes()) != package["install_zips"]["native"]["sha256"]
            or digest(member(fmt.DEX_NATIVE_TOOL)) != parity["arm_sha256"]
            or digest(member(fmt.DEX_NATIVE_INDEX)) != parity["index_sha256"]
            or parity["java_matches"] != len(fmt.OFFICIAL_PROFILES) * len(fmt.PORTER_APPS) or set(parity["profiles"]) != set(fmt.OFFICIAL_PROFILES)):
        raise AssertionError("Native ZIP과 ARM 비교 영수증 불일치")
    for model, profile in fmt.OFFICIAL_PROFILES.items():
        generation = "V040" if model.endswith("040") else "V039"
        rules = f"files/dex-native/{generation}/{app}.dnp"
        result = parity["profiles"][model][app]
        java = stages["porter-fp"]["verify_" + model]["apps"][app]
        root = Path(__file__).resolve().parents[2]
        stock = json.loads((root / "profiles" / profile / "profile.json").read_bytes())["stock"]
        data = (receipt.parent / "package/dex-compare" / ("restored-" + model) / (app + ".dex")).read_bytes()
        if (result["stock_sha256"] != stock[f"app/{app}.odex"]["sha256"]
                or result["rule_sha256"] != digest(member(rules))
                or result["rule_sha256"] != build["members"][rules]
                or result["bytes"] != len(data) or digest(data) != result["dex_sha256"]
                or result["dex_sha256"] != java["rebuilt_dex_sha256"]):
            raise AssertionError(f"{model}/{app}: ARM 복원본과 순정·규칙·Java 지문 불일치")
        yield model, data


def restore_delta(stock, delta):
    cache = _active.get()
    if cache is None:
        return delta_result(stock, delta)
    key = (sha256(stock).digest(), sha256(delta).digest())
    if key not in cache.deltas:
        cache.deltas[key] = delta_result(stock, delta)
    return cache.deltas[key]


def verified_image(data):
    cache = _active.get()
    if cache is None:
        return DexImage(data, verify_header=True)
    data = bytes(data)
    key = sha256(data).digest()
    if key not in cache.images:
        cache.images[key] = DexImage(data, verify_header=True)

    # An assertion may edit its own parsed tables. Only share immutable bytes,
    # strings, tuples and the frozen FieldDef/MethodDef values across cases.
    original = cache.images[key]
    image = copy(original)
    for name in ("strings", "types", "protos", "field_ids", "method_ids", "proto_types"):
        setattr(image, name, getattr(original, name).copy())
    image.classes = {key: replace(cls, fields=cls.fields.copy(), methods=cls.methods.copy())
                     for key, cls in original.classes.items()}
    return image


def translate_rail(data, app, jar, roots=None):
    """Write exactly the requested classes, in the original DEX declaration order."""
    location = os.environ.get("DANPUNG_ENJARIFY_PATH")
    if location and location not in sys.path:
        sys.path.insert(0, location)
    from enjarify import parsedex
    from enjarify.jvm import writeclass
    from enjarify.jvm.optimization import options
    from enjarify.mutf8 import decode

    if roots is None:
        roots = ("kr/danpung/DanpungAaClimateClient", "kr/danpung/dnative/NativeFiles") + (
            ("kr/danpung/cpc/", "kr/danpung/dnative/DCarPlayBridge", "kr/danpung/usbexisting/WirelessPolicy")
            if app == "HKMC_DiPO"
            else ("kr/danpung/dnative/DAaBridge", "kr/danpung/DanpungNav"))

    cache = _active.get()
    # The DEX owns the string, method and field resolution tables, including
    # references from classes outside the selected namespace.
    translations = cache.translations if cache is not None else {}
    data = bytes(data)
    digest = sha256(data).digest()
    if digest not in translations:
        classes = tuple((decode(cls.name), cls) for cls in parsedex.DexFile(data).classes)
        translations[digest] = classes, {}
    classes, bytecode = translations[digest]
    parse_ops = parsedex.parseBytecode

    def parse(dex, start, words, handler_pcs):
        # R8 can share entry PC 0 with a catch handler that discards the exception.
        # Adjust only Enjarify's move-result tracking, preserving the original tries.
        if 0 in handler_pcs and (words[0] & 0xff) not in (0x0a, 0x0b, 0x0c, 0x0d):
            handler_pcs = handler_pcs - {0}
        return parse_ops(dex, start, words, handler_pcs)

    with patch.object(parsedex, "parseBytecode", parse), zipfile.ZipFile(jar, "x") as output:
        for index, (name, cls) in enumerate(classes):
            if not name.startswith(roots):
                continue
            if index not in bytecode:
                try:
                    bytecode[index] = writeclass.toClassFile(cls, options.NONE)
                except Exception as exc:
                    raise ValueError(f"{app}: {name} DEX→JVM 변환 실패") from exc
            output.writestr(zipfile.ZipInfo(name + ".class"), bytecode[index])
