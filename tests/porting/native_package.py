"""package_usb.build로 실제 Native ZIP을 조립하는 시험 입력.

커밋된 프로필, 두 세대의 지문 팩과 실행 파일은 그대로 쓴다. ARM DEX 포터와 규칙은 합성하고,
순정 파일과 비공개 소스 플랜은 요청할 때만 실제 입력을 쓴다. Windows와 Linux에서 같은 ZIP이 나온다.
"""
from functools import cache
import json
from pathlib import Path
import struct
import sys
import tempfile
from types import SimpleNamespace
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "tools") not in sys.path:
    sys.path.insert(0, str(ROOT / "tools"))
import cp_history_check
import package_format as fmt
import package_usb
from vehicle_port import REFERENCE, dump

PINS = ROOT / "packaging/binary-pins.json"
V040 = ROOT / "profiles" / package_usb.V040_ID
TIERS = {"fast-test": "Native_Test", "official-release": "Native"}
# 등록 목록 밖의 프로필을 조립하는 package_usb 모드
EXTERNAL_MODE = "external"
PLAN = b"DNP1\x01\x00\x00\x00" + bytes(33)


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
    (synth / "bin").mkdir(parents=True, exist_ok=True)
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


def dex_members(plan=PLAN) -> dict[str, bytes]:
    """A synthetic ARM DEX porter with its fourteen rules and index."""
    rows = "".join(f"{fmt.sha256(plan)}  {name}\n" for name in sorted(fmt.DEX_NATIVE_RULES)).encode("ascii")
    tool = (b"\x7fELF\x01\x01" + bytes(10) + b"\x02\x00\x28\x00" + bytes(32)
            + f"DANPUNG-DNP1|{fmt.sha256(rows)}".encode("ascii"))
    members = {fmt.DEX_NATIVE_TOOL: tool, **dict.fromkeys(fmt.DEX_NATIVE_RULES, plan)}
    return {**members, fmt.DEX_NATIVE_INDEX: fmt.native_dex_index(members)}


def synthetic_fragments(*_args, **_kwargs):
    """asm_package_rows.portable_bundle의 비공개 소스 플랜 대신 쓰는 조각."""
    data = b"synthetic\n"
    return ({f"files/native-porter/{feature}/fragment.fp": data for _, feature in fmt.NATIVE_TARGETS.values()},
            "".join(f"asmfrag|{name}|{feature}|{fmt.sha256(data)}\n"
                    for name, feature in fmt.NATIVE_TARGETS.values()).encode("ascii"), {})


def build_native(work: Path, tier="fast-test", *, stock=None, plan=PLAN, real_plans=False, committed_pins=False,
                 **options):
    """Assemble one Native candidate. Returns package_usb.build's files and the binary pins it was checked with.

    committed_pins=False re-stamps the committed fingerprint pins with this checkout's version and
    backend digest, so a source edit fails only the one test that asks for the pins as committed.
    """
    work.mkdir(parents=True, exist_ok=True)
    rules, dex = work / "native-dex", dex_members(plan)
    for name, data in dex.items():
        (rules / name).parent.mkdir(parents=True, exist_ok=True)
        (rules / name).write_bytes(data)
    d_native, read = _stage_d_native_if_missing(work)
    read = read or package_usb.read_json
    frozen = [folder / "porter-pins.json" for folder in (REFERENCE.parent, V040)]
    backend = cp_history_check.backend_digest()

    def read_json(path):
        doc, path = read(path), Path(path).resolve()
        if path == PINS:
            doc.update({name: fmt.sha256(dex[name]) for name in (fmt.DEX_NATIVE_TOOL, fmt.DEX_NATIVE_INDEX)})
        elif path in frozen and not committed_pins:
            doc["backend_sources_sha256"] = backend
        return doc

    inputs = dict(mode="native", porter_dir=REFERENCE.parent / "porter", v040_porter_dir=V040 / "porter",
                  d_native_dir=d_native, verification_only=True)
    if tier == "fast-test":
        profile = work / "profile.json"
        profile.write_bytes(dump(dict(read_json(REFERENCE), reference=False)))
        live = [work / "porter-pins.json", work / "v040-porter-pins.json"]
        for path, source in zip(live, frozen):
            path.write_bytes(dump(dict(read_json(source), backend_sources_sha256=backend)))
        inputs.update(native_test_dir=rules, porter_pins_path=live[0], v040_porter_pins=live[1],
                      v040_porter_reference=V040 / "profile.json")
    else:
        profile = REFERENCE
        inputs.update(native_release_dir=rules)
    checked_rows = package_usb.checked_rows
    patches = [patch.object(package_usb, "read_json", side_effect=read_json)]
    if stock is None:
        stock = work / "stock"
        patches += [patch.object(package_usb, "check_stock"),
                    patch.object(package_usb, "checked_rows", side_effect=lambda profile, directory, _stock, **kw:
                                 checked_rows(profile, directory, None, **kw))]
    if not real_plans:
        patches.append(patch.object(package_usb.asm_package_rows, "portable_bundle", side_effect=synthetic_fragments))
    for item in patches:
        item.start()
    try:
        return package_usb.build(profile, stock, **{**inputs, **options}), read_json(PINS)
    finally:
        for item in reversed(patches):
            item.stop()


def opened(files, pins, tier="fast-test"):
    """Split build output into the parts the contract tests read."""
    name = f"Danpung_{fmt.VERSION}_{TIERS[tier]}_Install.zip"
    outer = fmt.read_zip(files[name])
    return SimpleNamespace(name=name, data=files[name], files=files, pins=pins, outer=outer,
                           receipt=json.loads(outer["BUILD_RECEIPT.json"]),
                           members=fmt.read_zip(outer["packages/danpung.zip"]))


@cache
def native_package(tier="fast-test"):
    """The synthetic Native candidate of one tier, assembled once per process. Copy before changing it."""
    with tempfile.TemporaryDirectory() as td:
        return opened(*build_native(Path(td), tier), tier)


def repacked(package, members=None, /, **receipt):
    """Rebuild the outer ZIP with changed members or receipt fields and matching digests."""
    members = package.members if members is None else members
    inner = fmt.make_zip(members)
    fields = {"package_sha256": fmt.sha256(inner), "payload_sha256": fmt.payload_sha256(members),
              "members": {name: fmt.sha256(data) for name, data in sorted(members.items())}}
    return fmt.make_zip({**package.outer, "packages/danpung.zip": inner,
                         "BUILD_RECEIPT.json": dump(package.receipt | fields | receipt)})


def build_external(profile: Path, stock, **options):
    """Assemble a profile outside the registered set with its single fingerprint pack."""
    return package_usb.build(profile, stock, mode=EXTERNAL_MODE, verification_only=True, **options)
