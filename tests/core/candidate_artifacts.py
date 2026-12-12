"""한 후보의 회귀 실행에서 실제 바이트가 동일한 DEX 복원·해석 결과를 재사용한다."""
from contextlib import contextmanager
from contextvars import ContextVar
from copy import copy
from dataclasses import dataclass, field, replace
from hashlib import sha256
import os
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
        roots = ("kr/danpung/DanpungAaClimateClient",) + (
            ("kr/danpung/cpc/", "kr/danpung/dnative/DCarPlayBridge") if app == "HKMC_DiPO"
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
