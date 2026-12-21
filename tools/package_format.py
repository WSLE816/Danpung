"""단풍 NEMESIS 패키지 형식과 검증 규칙. GPL-3.0-or-later."""

from __future__ import annotations
import hashlib
import io
from pathlib import Path, PurePosixPath
import re
import shutil
import struct
import subprocess
import tempfile
import tomllib
import zipfile

VERSION = "1.0.2-r7"

PACKAGE_VERSION = "1.0.2.7"

LABEL = "danpung-" + VERSION
WAVE = VERSION
SAFEMODE_NAME = f"Danpung_{VERSION}_SafeMode.zip"
BUILD_TIERS = frozenset({"fast-test", "official-release"})
PAYLOAD_EXCLUDED_MEMBERS = frozenset({"BUILD"})
ACTIVE_D_LIBS = ("libDLanes.so", "libDCarPlay.so", "libDAA.so", "libDWireless.so")
CLIMATE_SERVICE = {
    "name": "dp-climate", "kind": "sh", "path": "dp-manager/climate.sh",
    "exec": "dp-manager/climate.sh", "uid": "root", "mode": "restart",
}

PKG = "danpung"

PKG_NAME = "Danpung Wireless CarPlay/AA"

NATIVE_TARGETS = {
    1: ("libautoreceiver_infobank.so", "aa-receiver"),
    2: ("libiap2session.so", "iap2-session"),
    3: ("libCarPlayCore.so", "carplay-core"),
    4: ("libCarPlayAudio.so", "carplay-audio-formats"),
    13: ("libCarPlayUtils.so", "carplay-utils-converter"),
}


STAMP = (2026, 11, 30, 0, 0, 0)

CONTROL_APK_PACKAGE = "kr.danpung.manager"

V039_SELECTORS = (
    "ECOHMC.KOR.0000.V039.001.260902",
    "ECOHMC.KOR.S5W_M.V039.001.260902",
    "NEEV.KOR.0000.V039.001.260902",
    "NEEV.KOR.S5W_M.V039.001.260902",
    "AX1.KOR.0000.V039.001.260902",
    "AX1.KOR.S5W_M.V039.001.260902",
    "NX4.KOR.0000.V039.001.260902",
    "NX4.KOR.S5W_M.V039.001.260902",
    "HYUNDAI.KOR.0000.V039.001.260902",
    "HYUNDAI.KOR.S5W_M.V039.001.260902",
    "CEEV.KOR.0000.V039.001.260902",
    "CEEV.KOR.S5W_M.V039.001.260902",
    "ECOHMCSE.KOR.0000.V039.001.260902",
    "ECOHMCSE.KOR.S5W_M.V039.001.260902",
)

V040_SELECTORS = tuple(
    f"{product}.KOR.{variant}.V040.001.261103"
    for product in ("ECOHMC", "NEEV", "AX1", "NX4", "HYUNDAI", "CVEV", "ECOKMC", "CEEV", "ECOHMCSE")
    for variant in ("0000", "S5W_M")
)
MULTI_VEHICLE_SELECTORS = V039_SELECTORS + V040_SELECTORS
MULTI_VEHICLE_MODELS = "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr"
NEEV040_SELECTORS = tuple(
    f"{product}.KOR.{variant}.V040.001.261103"
    for product in ("ECOHMC", "NEEV")
    for variant in ("0000", "S5W_M")
)
NEEV_SELECTORS = tuple(s for s in MULTI_VEHICLE_SELECTORS if s.startswith(("ECOHMC.", "NEEV.")))
NEEV_AX1_SELECTORS = tuple(
    s for s in MULTI_VEHICLE_SELECTORS if s.startswith(("ECOHMC.", "NEEV.", "AX1.", "HYUNDAI."))
)
NEEV_AX1_MODELS = "neev_kr,ax1_kr"

OUTER_INSTALL_MEMBERS = frozenset({
    "NEMESIS.data",
    "packages/danpung.zip",
    "BUILD_RECEIPT.json",
})

# Only advertise generations that have a dedicated, validated Universal pack.
UNIVERSAL_SELECTORS = V039_SELECTORS + (
    "*.KOR.*.V039.*",
    "*.KOR.*.V040.*",
)

# Only the native porter can compare both rule sets against a previously
# unseen device. DCore checks the numeric fields and the active model.
NATIVE_SELECTORS = V039_SELECTORS + ("*.KOR.*.V???.???.??????",)

UNIVERSAL_MODELS = MULTI_VEHICLE_MODELS + ",*_kr"

LP_MANIFEST_SENTINEL = b"DANPUNG_LP_MANIFEST_V2\x00"

LP_MANIFEST_SLOT_SIZE = 4096

# DANPUNG_LP_MANIFEST_V2 role split (C-06): role -> (executable member, external table member).
# A DEX-only change rewrites only the danpung table/slot; the native porter bytes stay identical.
LP_ROLES = {
    "danpung": ("bin/lp-danpung", "files/lp/manifest-dex.txt"),
    "native-porter": ("bin/lp-native-porter", "files/lp/manifest-native.txt"),
}

LP_TABLE_MAX = 64 * 1024
DEX_NATIVE_TOOL = "bin/lp-dex-porter"
DEX_NATIVE_INDEX = "files/dex-native/SHA256SUMS"

# Members extracted with the executable bit (NEMESIS keeps the ZIP mode). bin/DCore is never a tool=
# target (N-4), so it must carry 0755 itself (C-19, carbon P0-08).
EXECUTABLE_MEMBERS = frozenset({
    "bin/lp-danpung",
    "bin/lp-native-porter",
    DEX_NATIVE_TOOL,
    "bin/DCore",
})

# Files the vehicle executor actually reads under files/native-porter/<feature>/. Everything else there
# is corresponding source, provided from the public repository (same version/commit) and omitted from the ZIP.
NATIVE_RUNTIME_NAMES = frozenset({
    "fragment.fp", "recipe.json", "feature.bin", "formats.bin", "pcm_write.bin", "converter.bin", "libev6aac.so",
})

# C-23 D-naming contract. E-1/E-2/E-4 install-time patch executors keep their
# NEMESIS tool= names, E-3 is the optional EV6 codec adapter that keeps its stock-compatible SONAME.
D_NAMING_EXCEPTIONS = {
    "bin/lp-danpung": "E-1",
    "bin/lp-native-porter": "E-2",
    "libev6aac.so": "E-3",
    DEX_NATIVE_TOOL: "E-4",
}

D_LIB_MEMBER_RE = re.compile(r"files/lib/([0-9a-f]{8})/(libD[A-Za-z0-9_]+\.so)")

OFFICIAL_PROFILES = {
    "neev": "hyundai/neev/kor/260902",
    "ax1": "hyundai/ax1/kor/260902",
    "nx4": "hyundai/nx4/kor/260902",
    "ceev": "hyundai/ceev/kor/260902",
    "neev040": "hyundai/neev/kor/261103",
    "ax1040": "hyundai/ax1/kor/261103",
    "nx4040": "hyundai/nx4/kor/261103",
    "cvev040": "kia/cvev/kor/261103",
    "ceev040": "hyundai/ceev/kor/261103",
}
OFFICIAL_FAST_DELTA_COUNT = 47
MULTI_VEHICLE_PROFILE_IDS = frozenset(OFFICIAL_PROFILES.values())


def native_dex_index(members):
    """Bind one static ARM program and one edit plan per generation and app."""
    wanted = {DEX_NATIVE_TOOL, *DEX_NATIVE_RULES}
    present = {n for n in members if (n.startswith("files/dex-native/") and n != DEX_NATIVE_INDEX)
               or n == DEX_NATIVE_TOOL or n.endswith(".dnp")}
    if present != wanted:
        fail("Native requires exactly one DEX porter and fourteen edit plans")
    elf = members[DEX_NATIVE_TOOL]
    if (len(elf) < 52 or elf[:6] != b"\x7fELF\x01\x01" or elf[16:20] != b"\x02\x00\x28\x00"
            or len(elf) > 4 << 20):
        fail("Native DEX porter must be an ARM executable")
    for path in DEX_NATIVE_RULES:
        data = members[path]
        if not 40 < len(data) <= (32 << 20) or data[:4] != b"DNP1" or not 0 < int.from_bytes(data[4:8], "little") <= (32 << 20):
            fail(f"invalid native edit plan: {path}")
    rows = "".join(f"{sha256(members[k])}  {k}\n" for k in sorted(DEX_NATIVE_RULES)).encode("ascii")
    if elf.count(f"DANPUNG-DNP1|{VERSION}|{sha256(rows)}".encode("ascii")) != 1:
        fail("Native DEX rule digest differs from the packaged ARM code")
    return f"{sha256(elf)}  {DEX_NATIVE_TOOL}\n".encode("ascii") + rows


def native_receipt(receipt):
    """Both Native tiers require the same complete, ARM-verified rule set."""
    if (receipt.get("package_variant") != "native"
            and not any(k in receipt for k in ("native_test", "native_release", "native_rule_count"))):
        return False
    tier = receipt.get("build_tier")
    if (receipt.get("package_variant") != "native" or tier not in ("fast-test", "official-release")
            or receipt.get("profile") != OFFICIAL_PROFILES["neev"] or receipt.get("dex_engine") != "exec"
            or receipt.get("host_os") != "linux" or receipt.get("qemu_arm_verified") is not True
            or type(receipt.get("native_rule_count")) is not int or receipt["native_rule_count"] != len(DEX_NATIVE_RULES)
            or type(receipt.get("fast_delta_count")) is not int or receipt["fast_delta_count"] != 0
            or any(k in receipt for k in ("native_release", "universal_test", "all_fast_test", "vehicles", "neev040_fast_test",
                                          "neev_fast_test", "neev_ax1_fast_test"))):
        raise ValueError("Native 패키지의 엔진·검증 범위·규칙 수 불일치")
    if tier == "fast-test":
        if receipt.get("native_test") is not True or receipt.get("test_build") is not True:
            raise ValueError("Native 시험본에는 native_test와 test_build가 모두 필요합니다.")
    elif "native_test" in receipt or "test_build" in receipt:
        raise ValueError("Native 정식 구성에는 시험 표식을 사용할 수 없습니다.")
    return True


def native_test_receipt(receipt):
    return native_receipt(receipt) and receipt["build_tier"] == "fast-test"


def validate_native_build(build: bytes, tier: str) -> None:
    """The device reads line one. Reject duplicate or hidden tier markers anywhere."""
    if tier not in ("fast-test", "official-release"):
        raise ValueError("Native BUILD requires an explicit tier")
    expected = [b"variant=native", b"tier=" + tier.encode("ascii")]
    if tier == "fast-test":
        expected.append(b"native_test=1")
    keys = {b"variant", b"tier", b"native_test", b"native_release", b"universal_test",
            b"build_tier", b"test_build", b"all_fast_test", b"neev040_fast_test",
            b"neev_fast_test", b"neev_ax1_fast_test"}
    for content in (build.partition(b"\n")[0], build):
        if sorted(w for w in content.split() if w.partition(b"=")[0] in keys) != sorted(expected):
            raise ValueError("Native BUILD requires unique first-line variant and matching tier markers")


def all_fast_test_receipt(receipt):
    """Recognize only the full Fast companion of a two-generation S2 trial."""
    if "all_fast_test" not in receipt:
        return False
    if (receipt["all_fast_test"] is not True or receipt.get("test_build") is not True
            or receipt.get("package_variant") != "fast" or receipt.get("build_tier") != "fast-test"
            or receipt.get("profile") != OFFICIAL_PROFILES["neev"] or receipt.get("dex_engine") != "exec"
            or receipt.get("host_os") != "linux" or receipt.get("qemu_arm_verified") is not True
            or receipt.get("fast_delta_count") != OFFICIAL_FAST_DELTA_COUNT
            or receipt.get("vehicles") != list(OFFICIAL_PROFILES)
            or any(k in receipt for k in ("universal_test", "neev040_fast_test", "neev_fast_test", "neev_ax1_fast_test"))):
        raise ValueError("전체 Fast 실차 시험본의 엔진·검증 범위·델타 수 불일치")
    return True


def verification_profile(profile, *, linux_verify, strict):
    """Only a Linux-verified trial build may substitute a bundled profile."""
    if not linux_verify or strict:
        return profile
    return native_output_reference(profile)


def native_output_reference(profile):
    """Expected outputs for this recipe, before checking a port's own stock.

    A draft can inherit a digest only for byte-identical input. It is not a
    qualification. The packager still verifies the ARM output for external ports.
    """
    if profile.get("id") not in MULTI_VEHICLE_PROFILE_IDS:
        return profile
    expected_model = profile["id"].split("/")[1] + "_kr"
    core, = (r for r in profile["patches"] if r["index"] == 3)
    stock = profile["stock"]["lib/libCarPlayCore.so"]
    if (profile.get("model") != expected_model or core["kind"] != "so"
            or (core["key"], core["native_recipe"]) != NATIVE_TARGETS[3]
            or core["stock_rel"] != "lib/libCarPlayCore.so" or core["target"] != "/system/lib/libCarPlayCore.so"
            or stock["size"] != 128952 or core["stock_md5"] != stock["md5"]
            or stock["md5"] != "ef49c09b7ab5eb72298f9973443b66b3"
            or stock["sha256"] != "3924bfb709e7c84a72b196a17b470edc3e5920de5e41cd699a8a289952af1585"):
        raise ValueError("CarPlay Core 시험 프로필의 차종 또는 순정 입력 지문 불일치")
    released = ("f9b625795eda7b1ea7e646553e97a350",
                "b15aa280387f2a050fd7febf60ba17d575f3c05806d7182770bb9b9a5be1eece")
    trial = ("a6da4c45aa6f581b06ab00c54b9ec611",
             "04e652dee7c2343e495fe7fccc3f59a1c57e715f544c6e93df997955ca2b6c6b")
    # Only the old r5 transition accepted both historical and new Core outputs.
    # Keep validating the current input/output pair across later version bumps.
    legacy = ((VERSION, PACKAGE_VERSION) == ("0.9.9-r5", "0.9.9.5")
              and profile["id"] != OFFICIAL_PROFILES["ceev040"])
    observed = core["out_md5"], core["output_sha256"]
    if observed != trial and not (legacy and observed == released):
        raise ValueError("CarPlay Core 미승인 출력 지문")
    # Callers also replace DEX rows, so never share mutable patch rows with the input.
    return dict(profile, patches=[
        dict(row, out_md5=trial[0], output_sha256=trial[1]) if row is core else dict(row)
        for row in profile["patches"]
    ])


PORTER_APPS = (
    "HKMC_GPM",
    "HKMC_DiPO",
    "HKMC_Navi_ExSL",
    "Iap2ServerApp",
    "PhoneProjection",
    "Bluetooth",
    "HKMC_BtSettings",
)
DEX_NATIVE_RULES = tuple(f"files/dex-native/{gen}/{app}.dnp"
                         for gen in ("V039", "V040") for app in PORTER_APPS)

DEPENDS = (
    "usb-handler@>=1.17.2",
    "!danpung.manager",
    "!wireless.projection",
    "!enhanced.projection",
    "!wireless.carplay.aa",
    "!wireless.cp.aa.neev.kor",
    "!carplay.session",
    "!carplay.ultra.lite",
    "!korea.projection",
    "!projection.tbt",
    "!wireless.carplay.bt",
    "!carplay.wifi.audio",
    "!carplay.debuglog",
    "!projection.cardata",
    "!leafia.kr.capture",
    "!leafia.ioniq5.kr.combined.tbt",
    "!leafia.ioniq5.kr.wired.tbt",
    "!hmgapi.wireless-carplay-aa",
    "!hmgapi.wireless-carplay-aa-neev-kor",
    "!jmk-autoplay",
    "!jmk-autoplay-hud",
)

PERMISSION_SPECS = (
    (1, "android.hardware.wifi.xml", "81d3142ca5e8586c25d0b3cab196b9a7"),
    (2, "com.hkmc.software.wifihotspot.xml", "bb0e653c4acd69a705893c861cc1ac9d"),
    (3, "com.hkmc.software.connectivity.androidauto_wireless.xml", "fa91812d3eeee415768018ab6ee6804a"),
    (4, "com.hkmc.software.connectivity.carplay_wireless.xml", "95ff801a064526de56059dba10960b05"),
)

def d_lib_member(build_label: str, soname: str, data: bytes) -> str:
    """Immutable per-build farm source files/lib/<build8>/libD*.so (C-19, opus P0-4).

    <build8> = first 8 hex of SHA-256(build label NUL library bytes): a new build or new bytes gets a
    new path (new inode), so an `install --update` never rewrites a file mapped by a running app.
    """
    if not re.fullmatch(r"libD[A-Za-z0-9_]+\.so", soname):
        fail(f"D-native library name must match libD*.so: {soname!r}")
    build8 = hashlib.sha256(build_label.encode("ascii") + b"\x00" + data).hexdigest()[:8]
    return f"files/lib/{build8}/{soname}"


def farmed_file_bindings(include_adapter: bool, active_d_libs=()) -> list[tuple[str, str]]:
    """Single builder for the gap-free 1-based [file.1..K] list (C-19, astra P1-09).

    Order: the four permission XMLs, the wave's active D libraries in the given order, then the
    optional EV6 adapter in variants that ship it.
    Roles are identified by target path only; no index is fixed.
    """
    from ev6_codec import HELPER

    bindings = [("files/permissions/" + name, "/system/etc/permissions/" + name)
                for _, name, _ in PERMISSION_SPECS]
    seen = set()
    for source in active_d_libs:
        match = D_LIB_MEMBER_RE.fullmatch(source)
        if not match or match.group(2) in seen:
            fail(f"invalid or duplicate D-native farm source: {source!r}")
        seen.add(match.group(2))
        bindings.append((source, "/system/lib/" + match.group(2)))
    if include_adapter:
        bindings.append((HELPER, "/system/lib/libev6aac.so"))
    return bindings


def elf_soname(data: bytes) -> str | None:
    """Read DT_SONAME from an ELF32 little-endian shared object (None if absent or not ELF32)."""
    if len(data) < 52 or data[:6] != b"\x7fELF\x01\x01":
        return None
    phoff = struct.unpack_from("<I", data, 28)[0]
    phsize, phnum = struct.unpack_from("<HH", data, 42)
    loads, dynamic = [], None
    for i in range(phnum):
        off = phoff + i * phsize
        if off + 32 > len(data):
            return None
        p_type, p_offset, p_vaddr, _, p_filesz, *_ = struct.unpack_from("<8I", data, off)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dynamic = (p_offset, p_filesz)
    if dynamic is None:
        return None

    def file_off(vaddr):
        for base, offset, size in loads:
            if base <= vaddr < base + size:
                return offset + vaddr - base
        return None

    strtab = soname = None
    for off in range(dynamic[0], min(dynamic[0] + dynamic[1], len(data) - 7), 8):
        tag, value = struct.unpack_from("<iI", data, off)
        if tag == 0:
            break
        if tag == 5:
            strtab = value
        elif tag == 14:
            soname = value
    if strtab is None or soname is None or file_off(strtab) is None:
        return None
    start = file_off(strtab) + soname
    end = data.find(b"\x00", start)
    return data[start:end].decode("ascii", "replace") if 0 <= start < end else None


def check_d_naming(members: dict[str, bytes], sections: dict[str, dict[str, str]]) -> list[dict]:
    """C-23: every Danpung executable under bin/ and every farmed/added .so carries an uppercase D.

    Scope: bin/** executables, files/lib/** libraries and every *.so member.
    N-1 uppercase D (or a fixed E-1..E-4 exception), N-2 bin/ names <= 15 bytes (comm), N-3 [A-Za-z0-9._-],
    N-4 no [patch.N] tool= may reference bin/D* or libD*, and libD*.so SONAME equals its file name.
    """
    report = []
    for name in sorted(members):
        base = name.rsplit("/", 1)[-1]
        if not (name.startswith(("bin/", "files/lib/")) or base.endswith(".so")):
            continue
        exception = D_NAMING_EXCEPTIONS.get(name) or D_NAMING_EXCEPTIONS.get(base)
        if name == DEX_NATIVE_TOOL and {s for s, row in sections.items() if row.get("tool") == name} != {
                f"patch.{i}" for i in range(5, 12)}:
            fail("C-23 E-4 is restricted to the seven install-time ODEX patches")
        if not re.fullmatch(r"[A-Za-z0-9._-]+", base):
            fail(f"C-23 N-3: invalid D-native file name {name!r}")
        if exception is None and "D" not in base:
            fail(f"C-23 N-1: Danpung native product without uppercase D: {name!r}")
        if exception is None and name.startswith("bin/") and len(base.encode("ascii")) > 15:
            fail(f"C-23 N-2: executable name exceeds the 15-byte comm limit: {name!r}")
        if name.startswith("files/lib/"):
            match = D_LIB_MEMBER_RE.fullmatch(name)
            if not match:
                fail(f"C-23: files/lib/ member must be files/lib/<build8>/libD*.so: {name!r}")
            soname = elf_soname(members[name])
            if soname != match.group(2):
                fail(f"C-23: {name} SONAME {soname!r} differs from its file name")
        report.append({"member": name, "exception": exception})
    for sec_name, sec in sections.items():
        tool = sec.get("tool", "")
        if sec_name.startswith("patch.") and (tool.startswith("bin/D") or "/libD" in tool or tool.startswith("libD")):
            fail(f"C-23 N-4: [{sec_name}] tool= must never reference a D-native product: {tool!r}")
    return report


PROP_SPECS = (
    (1, "persist.ium.support", "carplay"),
    (2, "persist.sys.iap2.wifi", "t"),
    (3, "persist.iap2.iden.wireless", "t"),
    (4, "persist.wifi.state", "3"),
)

BANNED_CMDS = (
    "printf", "awk", "sed", "head", "tail", "wc", "od", "find", "xargs",
    "cut", "tr", "sort", "uniq", "expr", "basename", "dirname",
    "busybox", "toybox", "md5sum",
)

BANNED_CMD_RE = re.compile(
    r"(?:^|[;&|(!{`]|\b(?:if|elif|while|until|then|do|else)\b|\$\()\s*(?:(?:/[\w.-]+)+/)?("
    + "|".join(BANNED_CMDS)
    + r")\b",
    re.M,
)

WRITES_SYSTEM_RE = re.compile(
    r"remount[\s,]+rw|rw[\s,]+remount|"
    r"(?:cp|mv|rm|dd|chmod|chown|mkdir|ln)\b[^\n]*\s[\"']?/system/|"
    r">>?\s*[\"']?/system(?:/|\b)"
)

HEREDOC_RE = re.compile(r"<<<?")

META_USB_MAX_BYTES = 8192

META_MAX_BYTES = 16384

META_VAL_MAX = 1024

META_ID_MAX = 64

META_NAME_MAX = 127

META_TYPES_MAX = 79

META_PKG_VER_MAX = 31

META_SHORT_CHARS = 64

META_SHORT_BYTES = 256

META_DETAIL_CHARS = 256

META_DETAIL_BYTES = 1024

META_DEPENDS_MAX = 511

META_OS_MAX = 1023

META_MODELS_MAX = 1023

META_FAVICON_PATH_MAX = 159

META_FAVICON_MAX_BYTES = 256 * 1024

LP_ARGS_MAX = 255

LP_STOP_MAX = 255

LP_RESTART_MAX = 127

LP_APP_RE = re.compile(r"^[A-Za-z0-9._-]+$")

# Strict grammar for NEMESIS 1.17.2 Fp.java fingerprint entries inside files/porter/fp/<App>.zip.
# Matches ONLY class/member headers, 16-hex hashes, and Names.TOK reference tokens (ZERO Dalvik opcodes).
_FP_DESC = r"L[A-Za-z0-9_/$\-]+;"
_FP_MREF = _FP_DESC + r"->[A-Za-z0-9_$\-<>]+[:(][^\s\x1c-\x1f,}]*"
_FP_TOK = r"(?:" + _FP_MREF + r"|" + _FP_DESC + r"|0x7f[0-9a-f]{6})"
_FP_HEADER_RE = re.compile(r"^\.(?:class|super|implements|field|method|end method|end field)(?: .*)?$")
_FP_HASH_RE = re.compile(r"^    (?:\.annotation )?h[0-9a-f]{16}$")
_FP_TOKS_RE = re.compile(r"^    " + _FP_TOK + r"(?: " + _FP_TOK + r")*$")
_FP_FORBIDDEN_BODY_RE = re.compile(
    r"^\s+(?:\.(?:registers|locals|line|param|prologue|packed-switch|sparse-switch|array-data)|"
    r"(?:invoke-|iget|iput|sget|sput|const-string|const/|move-|return-|goto|if-|new-instance|check-cast)\b)"
)

PROP_KEY_MAX = 95

PROP_VAL_MAX = 91

def fail(message: str) -> None:
    raise SystemExit("package_format: " + message)

def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()

def md5(data: bytes) -> str:
    return hashlib.md5(data).hexdigest()

def payload_sha256(members: dict[str, bytes] | dict[str, str]) -> str:
    """Deterministic SHA-256 over inner package members excluding commit-stamped BUILD."""
    if not isinstance(members, dict):
        fail("payload_sha256 requires a mapping of member paths to bytes or SHA-256 hex")
    lines: list[str] = []
    for name in sorted(members):
        if name in PAYLOAD_EXCLUDED_MEMBERS:
            continue
        value = members[name]
        if isinstance(value, (bytes, bytearray)):
            digest = sha256(bytes(value))
        elif isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value):
            digest = value
        else:
            fail(f"payload_sha256: invalid member value for {name!r}")
        lines.append(f"{name}:{digest}\n")
    return sha256("".join(lines).encode("utf-8"))

def read_zip(data: bytes) -> dict[str, bytes]:
    result: dict[str, bytes] = {}
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        if archive.testzip() is not None:
            fail("ZIP CRC verification failed")
        names = archive.namelist()
        if len(names) != len(set(names)):
            fail("Duplicate ZIP member")
        for item in archive.infolist():
            name = item.filename
            path = PurePosixPath(name)
            if path.is_absolute() or ".." in path.parts or "\\" in name or ":" in name:
                fail("Unsafe ZIP member: " + name)
            if item.is_dir():
                continue
            result[name] = archive.read(item)
    return result

def make_zip(files: dict[str, bytes], executable_names: set[str] | None = None) -> bytes:
    exec_set = executable_names or set()
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name, data in sorted(files.items()):
            item = zipfile.ZipInfo(name, STAMP)
            item.create_system = 3
            executable = (
                name in exec_set
                or name.endswith(".sh")
                or name in EXECUTABLE_MEMBERS
            )
            item.external_attr = (0o100755 if executable else 0o100644) << 16
            archive.writestr(item, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
    data = buffer.getvalue()
    if read_zip(data) != files:
        fail("ZIP round-trip differs from staged bytes")
    return data

def parse_lpd_header(data: bytes, label: str) -> dict:
    """Parse LPD1 header: magic[4], srclen u32, src_md5[16], outlen u32, out_md5[16]."""
    if len(data) < 44 or data[:4] != b"LPD1":
        fail("Invalid LPD1 header: " + label)
    srclen = struct.unpack_from("<I", data, 4)[0]
    src_md5 = data[8:24].hex()
    outlen = struct.unpack_from("<I", data, 24)[0]
    out_md5 = data[28:44].hex()
    return {"srclen": srclen, "src_md5": src_md5, "outlen": outlen, "out_md5": out_md5}

def extract_lp_manifest(raw: bytes, label: str = "LivePatch executable") -> str:
    """Extract the stamped 4 KiB DANPUNG_LP_MANIFEST_V2 slot text (header only, rows live in the table)."""
    if raw.count(LP_MANIFEST_SENTINEL) != 1:
        fail(f"{label} must contain exactly 1 DANPUNG_LP_MANIFEST_V2 sentinel")
    slot_off = raw.index(LP_MANIFEST_SENTINEL)
    if slot_off + LP_MANIFEST_SLOT_SIZE > len(raw):
        fail(f"{label} manifest slot extends past EOF")
    body = raw[slot_off + len(LP_MANIFEST_SENTINEL):slot_off + LP_MANIFEST_SLOT_SIZE]
    if b"\x00" not in body:
        fail(f"{label} stamped manifest is not NUL-terminated")
    payload = body[:body.index(b"\x00")]
    try:
        text = payload.decode("ascii")
    except UnicodeDecodeError:
        fail(f"{label} stamped manifest must be ASCII")
    if not text.startswith("build=") or not text.endswith("\n"):
        fail(f"{label} manifest is unstamped or incomplete")
    if re.search(r"[^\n!-~]", text):
        fail(f"{label} stamped manifest must be LF-separated printable ASCII")
    return text


_LP_VALUE_RE = re.compile(r"[!-~]{1,96}")


def parse_lp_slot(raw: bytes, role: str) -> dict[str, str]:
    """Parse and role-check one V2 slot: build/version/role/table/table_sha256 in this exact order."""
    if role not in LP_ROLES:
        fail(f"unknown LivePatch manifest role: {role!r}")
    tool, table = LP_ROLES[role]
    lines = extract_lp_manifest(raw, tool)[:-1].split("\n")  # LF only, exactly like lp_manifest.rs
    keys = ("build", "version", "role", "table", "table_sha256")
    if len(lines) != len(keys) or any("=" not in line for line in lines):
        fail(f"{tool}: V2 slot must hold exactly {', '.join(keys)}")
    pairs = [line.split("=", 1) for line in lines]
    if [key for key, _ in pairs] != list(keys):
        fail(f"{tool}: V2 slot must hold exactly {', '.join(keys)}")
    slot = dict(pairs)
    for key in ("build", "version"):
        if not _LP_VALUE_RE.fullmatch(slot[key]) or any(c in slot[key] for c in "|="):
            fail(f"{tool}: invalid slot {key}={slot[key]!r}")
    if slot["role"] != role or slot["table"] != table:
        fail(f"{tool}: slot role/table {slot['role']!r}/{slot['table']!r} != {role!r}/{table!r}")
    if not re.fullmatch(r"[0-9a-f]{64}", slot["table_sha256"]):
        fail(f"{tool}: invalid table_sha256")
    return slot


def lp_table(members: dict[str, bytes], role: str) -> dict:
    """Validate a role's slot + external table exactly like the vehicle executor and return its content.

    Fast, NEEV Fast and Universal all go through this: the table must exist, match table_sha256,
    and repeat role/build/version with a correct row count (Universal: 0 rows + porter-pack header).
    """
    if role not in LP_ROLES:
        fail(f"unknown LivePatch manifest role: {role!r}")
    tool, table_name = LP_ROLES[role]
    if tool not in members:
        fail(f"{tool} missing")
    slot = parse_lp_slot(members[tool], role)
    raw = members.get(table_name)
    if raw is None:
        fail(f"{tool}: external manifest table {table_name} missing")
    if len(raw) > LP_TABLE_MAX or sha256(raw) != slot["table_sha256"]:
        fail(f"{tool}: external manifest table {table_name} SHA-256/size mismatch")
    try:
        text = raw.decode("ascii")
    except UnicodeDecodeError:
        fail(f"{table_name} must be ASCII")
    if not text.endswith("\n") or re.search(r"[^\n -~]", text):
        fail(f"{table_name} must be LF-terminated printable ASCII")
    lines = text[:-1].split("\n")  # LF only, exactly like lp_manifest.rs
    head = [f"lp-table=2", f"role={role}", f"build={slot['build']}", f"version={slot['version']}"]
    if lines[:4] != head or len(lines) < 5 or not re.fullmatch(r"rows=[0-9]+", lines[4]):
        fail(f"{table_name}: header does not repeat the slot role/build/version")
    digits = lines[4][5:].lstrip("0") or "0"
    if len(digits) > 9:
        fail(f"{table_name}: row count exceeds table limit")
    count = int(digits)
    rest = lines[5:]
    porter_pack = None
    if role == "danpung" and rest and rest[0].startswith("porter-pack="):
        porter_pack = rest.pop(0)[len("porter-pack="):]
        if not re.fullmatch(r"[0-9a-f]{64}", porter_pack):
            fail(f"{table_name}: invalid porter-pack header")
    kinds = ("odex", "so", "asmso") if role == "danpung" else ("asmfrag",)
    if len(rest) != count or any("|" not in row or row.split("|", 1)[0] not in kinds for row in rest):
        fail(f"{table_name}: row count or row kind mismatch")
    return {**slot, "rows": rest, "porter_pack": porter_pack, "table_member": table_name}


def lp_table_rows(members: dict[str, bytes], role: str = "danpung") -> list[str]:
    return lp_table(members, role)["rows"]


def share_fast_deltas(deltas: dict[str, bytes]) -> dict[str, bytes]:
    """Share exact LPD1 bytes except stock MD5 within an app. Keep all stamped rows intact."""
    result = {}
    owners = {}
    for path, data in sorted(deltas.items()):
        match = re.fullmatch(r"patches/([A-Za-z0-9_]+)\.([0-9a-f]{8})\.lpd", path)
        if (not match or match[1] not in PORTER_APPS or not data.startswith(b"LPD1")
                or len(data) < 52 or data[8:12].hex() != match[2]):
            fail(f"Invalid Fast LPD1 input: {path}")
        # Filenames have a unique eight-hex MD5 prefix per app, checked at assembly.
        # Equality includes source length, output identity, encoding and every payload byte.
        owner = owners.setdefault((match[1], data[:8], data[24:]), data[8:24])
        result[path] = data if owner == data[8:24] else b"LPA1" + owner
    return result


def read_fast_delta(members: dict[str, bytes] | zipfile.ZipFile, path: str) -> bytes:
    """Resolve exactly one Fast member using the same one-hop rule as lp-danpung.

    The ZIP and BUILD_RECEIPT bind physical bytes. The stamped table binds the
    full reconstructed LPD1 SHA-256 for every input, including each alias.
    """
    def read(name: str) -> bytes:
        try:
            return members[name] if isinstance(members, dict) else members.read(name)
        except KeyError:
            fail(f"Missing Fast member: {name}")

    data = read(path)
    if not data.startswith(b"LPA1"):
        return data
    if len(data) != 20:
        fail(f"Invalid LPA1 length: {path}")
    table = {name: read(name) for name in LP_ROLES["danpung"]}
    index = {}
    for line in lp_table_rows(table):
        fields = line.split("|")
        if len(fields) != 6 or fields[0] != "odex" or fields[1] not in PORTER_APPS:
            fail("Invalid Fast alias table")
        _, app, stock, out, name, digest = fields
        if (not re.fullmatch(r"[0-9a-f]{32}", stock) or name in index
                or name != f"patches/{app}.{stock[:8]}.lpd"):
            fail(f"Invalid Fast alias row: {name}")
        index[name] = (app, stock, out, digest)
    if path not in index:
        fail(f"Unstamped Fast alias: {path}")
    app, stock, out, digest = index[path]
    owner = data[4:].hex()
    target = f"patches/{app}.{owner[:8]}.lpd"
    if owner >= stock or target not in index or index[target][:3] != (app, owner, out):
        fail(f"Invalid Fast alias target: {path}")
    full = read(target)
    if (not full.startswith(b"LPD1") or not 52 <= len(full) <= (6 << 20)
            or full[8:24] != data[4:] or full[28:44].hex() != out or sha256(full) != index[target][3]):
        fail(f"Invalid shared LPD1 body: {target}")
    logical = full[:8] + bytes.fromhex(stock) + full[24:]
    if sha256(logical) != digest:
        fail(f"Reconstructed Fast delta SHA-256 mismatch: {path}")
    return logical


def porter_app_digest(members: dict[str, bytes], app: str) -> str:
    """Per-app files/porter/ digest (pack files + overrides), identical to package_usb's loader."""
    prefix = "files/porter/"
    keys = sorted(
        k for k in members
        if k in {f"{prefix}fp/{app}.zip", f"{prefix}fp/{app}.ids", f"{prefix}delta/{app}.delta", f"{prefix}ref/{app}.res"}
        or k.startswith(f"{prefix}overrides/{app}/")
    )
    return sha256("".join(f"{k}:{sha256(members[k])}\n" for k in keys).encode("ascii"))


def porter_pack_digest(porter_hashes: dict[str, str]) -> str:
    return sha256("".join(f"porter|{k}|{v}\n" for k, v in sorted(porter_hashes.items())).encode("ascii"))


PORTER_PACK_DIRS = ("files/porter-v039", "files/porter-v040")
PORTER_PACK_INDEX = "files/porter-packs.sha256"


def porter_pack_index(members):
    """두 펌웨어의 고정된 28개 파일씩을 경로와 SHA-256에 결속한다."""
    paths = sorted(f"{tree}/{rel}" for tree in PORTER_PACK_DIRS for app in PORTER_APPS
                   for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"))
    found = {k for k in members if k.startswith(tuple(tree + "/" for tree in PORTER_PACK_DIRS))}
    if set(paths) != found:
        fail("Universal requires exactly 28 fingerprint files per firmware")
    return "".join(f"{sha256(members[path])}  {path.removeprefix('files/')}\n" for path in paths).encode("ascii")


def split_native_sources(members: dict[str, bytes]) -> tuple[dict[str, bytes], dict[str, bytes]]:
    """Split files/native-porter/** into runtime members and corresponding-source members (C-06).

    Classification is by the executor's read allowlist, never by suffix.
    """
    runtime, sources = {}, {}
    for name, data in members.items():
        if name.startswith("files/native-porter/") and name.rsplit("/", 1)[-1] not in NATIVE_RUNTIME_NAMES:
            sources["source/native-porter/" + name[len("files/native-porter/"):]] = data
        else:
            runtime[name] = data
    return runtime, sources


def verify_no_outer_sources(outer: dict[str, bytes]) -> None:
    """Verify an outer install ZIP carries zero source/ members (corresponding sources live in the public repo)."""
    leaked = sorted(k for k in outer if k.startswith("source/"))
    if leaked:
        fail(f"outer install ZIP must not contain source/ members: {leaked[:4]}")


PATCH_TOOL_PREFIXES = ("files/lp/", "files/native-porter/", "files/dex-native/", "files/porter/", "files/porter-", "patches/")


def patch_tool_surface(members: dict[str, bytes]) -> dict[str, str]:
    """Everything a NEMESIS chain key can depend on: tools, tables, packs, deltas and [patch.N] sections.

    `--expect-same-patch-tools` compares this surface of a runtime-only rebuild with the previous ZIP.
    """
    surface = {name: sha256(data) for name, data in members.items()
               if name in ("bin/lp-danpung", "bin/lp-native-porter", DEX_NATIVE_TOOL) or name.startswith(PATCH_TOOL_PREFIXES)}
    sections, _ = parse_ini_strict(members["NEMESIS.data"].decode("utf-8"))
    for sec_name, sec in sections.items():
        if sec_name.startswith("patch."):
            surface["[" + sec_name + "]"] = sha256(repr(sorted(sec.items())).encode("utf-8"))
    surface["package-version"] = sections["nemesis"].get("package-version", "")
    return surface

def parse_ini_strict(text: str) -> tuple[dict[str, dict[str, str]], list[tuple[str, str, str]]]:
    """Parse NEMESIS.data INI matching meta.c/ini.c rules."""
    sections: dict[str, dict[str, str]] = {}
    items: list[tuple[str, str, str]] = []
    sec: str | None = None
    for lineno, line in enumerate(text.splitlines(), 1):
        s = line.strip()
        if not s or s.startswith((";", "#")):
            continue
        if s.startswith("[") and s.endswith("]"):
            sec = s[1:-1].strip()
            if not sec or len(sec.encode("utf-8")) > 79:
                fail(f"NEMESIS.data:{lineno}: invalid section [{sec}]")
            if sec in sections:
                fail(f"NEMESIS.data:{lineno}: duplicate section [{sec}]")
            sections[sec] = {}
            continue
        if "=" not in line or sec is None:
            fail(f"NEMESIS.data:{lineno}: invalid INI line: {line!r}")
        k, v = line.split("=", 1)
        k = k.strip()
        v = v.strip()
        if not k or len(k.encode("utf-8")) > 79:
            fail(f"NEMESIS.data:{lineno}: invalid key {k!r}")
        if len(v.encode("utf-8")) >= META_VAL_MAX:
            fail(f"NEMESIS.data:{lineno}: value for {k} exceeds {META_VAL_MAX - 1} bytes ({len(v.encode('utf-8'))} B)")
        if k in sections[sec]:
            fail(f"NEMESIS.data:{lineno}: duplicate key {k} in [{sec}]")
        sections[sec][k] = v
        items.append((sec, k, v))
    return sections, items

def validate_porter_fp_zip(data: bytes, label: str) -> dict:
    """Verify files/porter/fp/<App>.zip holds ONLY fingerprint metadata (0 OEM opcodes/binaries)."""
    entries = read_zip(data)
    if not entries:
        fail(f"{label}: empty fingerprint archive")
    total_lines = 0
    for inner_name, inner_bytes in sorted(entries.items()):
        if not inner_name.endswith(".smali"):
            fail(f"{label}: non-.smali entry inside fingerprint zip: {inner_name}")
        if inner_bytes.startswith((b"dex\n", b"dey\n", b"\x7fELF", b"PK\x03\x04")):
            fail(f"{label}: binary payload inside fingerprint zip: {inner_name}")
        if b"\r" in inner_bytes or inner_bytes.startswith(b"\xef\xbb\xbf"):
            fail(f"{label}: non-LF or BOM entry inside fingerprint zip: {inner_name}")
        try:
            text = inner_bytes.decode("utf-8")
        except UnicodeDecodeError:
            fail(f"{label}: non-UTF-8 entry inside fingerprint zip: {inner_name}")
        for lineno, line in enumerate(text.splitlines(), 1):
            if not line:
                continue
            total_lines += 1
            if _FP_FORBIDDEN_BODY_RE.match(line):
                fail(f"{label}:{inner_name}:{lineno}: OEM bytecode/directive leak detected: {line[:80]!r}")
            if not (_FP_HEADER_RE.match(line) or _FP_HASH_RE.match(line) or _FP_TOKS_RE.match(line)):
                fail(f"{label}:{inner_name}:{lineno}: unexpected non-fingerprint line: {line[:80]!r}")
    return {"classes": len(entries), "lines": total_lines}


def compute_porter_pack_sha256(files_map: dict[str, dict]) -> str:
    """Deterministic SHA-256 over all 28 files/porter/{fp,delta,ref}/* (rel, size, sha256)."""
    lines = [
        f"{rel}:{int(meta['size'])}:{meta['sha256']}\n"
        for rel, meta in sorted(files_map.items())
    ]
    return sha256("".join(lines).encode("ascii"))


def validate_porter_pins(
    loaded_members: dict[str, bytes],
    pins_doc: dict,
    ref_profile: dict,
    package_version: str = PACKAGE_VERSION,
    *,
    backend_sources_sha256: str | None = None,
) -> str:
    """Verify loaded files/porter/* against committed porter-pins.json, reference profile, and PACKAGE_VERSION lock."""
    if not isinstance(pins_doc, dict) or pins_doc.get("schema") != 1:
        raise ValueError("porter-pins.json 스키마 오류")
    if pins_doc.get("package_version") != package_version:
        raise ValueError(
            f"porter-pins.json package_version 불일치: got {pins_doc.get('package_version')!r}, want {package_version!r}"
        )
    if backend_sources_sha256 is not None:
        got_backend = pins_doc.get("backend_sources_sha256")
        if got_backend != backend_sources_sha256:
            raise ValueError(
                "porter-pins.json backend_sources_sha256 불일치 "
                "(오래된 지문 팩 — 17단계 --propagate 재빌드 필요): "
                f"got {str(got_backend)[:16]!r}, want {backend_sources_sha256[:16]!r}"
            )

    expected_rels = sorted(
        rel
        for app in PORTER_APPS
        for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res")
    )
    pinned_files = pins_doc.get("files")
    if not isinstance(pinned_files, dict) or sorted(pinned_files) != expected_rels:
        raise ValueError("porter-pins.json 28개 파일 목록 불일치")

    actual_files: dict[str, dict] = {}
    prefix = "files/porter/"
    for member_name, raw in sorted(loaded_members.items()):
        if not member_name.startswith(prefix):
            continue
        rel = member_name[len(prefix):]
        actual_files[rel] = {"size": len(raw), "sha256": sha256(raw)}

    if sorted(actual_files) != expected_rels:
        missing = sorted(set(expected_rels) - set(actual_files))
        extra = sorted(set(actual_files) - set(expected_rels))
        raise ValueError(f"porter 지문 팩 파일 집합 불일치 (누락={missing[:3]}, 추가={extra[:3]})")

    actual_pack_sha = compute_porter_pack_sha256(actual_files)
    locked = pins_doc.get("locked_package_versions")
    if not isinstance(locked, dict) or not locked:
        raise ValueError("porter-pins.json locked_package_versions 누락")
    if package_version in locked and locked[package_version] != actual_pack_sha:
        raise ValueError(
            f"동일 PACKAGE_VERSION({package_version})에서 변조·변경된 porter 지문 팩을 배포할 수 없습니다 "
            f"(got {actual_pack_sha[:16]}, locked {str(locked[package_version])[:16]}); PACKAGE_VERSION을 올리세요"
        )

    for rel in expected_rels:
        want = pinned_files[rel]
        got = actual_files[rel]
        if int(want.get("size", -1)) != got["size"] or want.get("sha256") != got["sha256"]:
            raise ValueError(
                f"porter 지문 팩 파일 지문 불일치: files/porter/{rel} "
                f"(size {got['size']} vs {want.get('size')}, sha256 {got['sha256'][:16]} vs {str(want.get('sha256'))[:16]})"
            )

    if pins_doc.get("pack_sha256") != actual_pack_sha:
        raise ValueError(
            f"porter-pins.json pack_sha256 불일치: got {actual_pack_sha[:16]}, want {str(pins_doc.get('pack_sha256'))[:16]}"
        )

    # Cross-check all 7 reference source/final DEX digests against reference profile.json
    ref_dex = pins_doc.get("reference_dex")
    if not isinstance(ref_dex, dict) or set(ref_dex) != set(PORTER_APPS):
        raise ValueError("porter-pins.json reference_dex 7개 앱 항목 누락")
    ref_patch_by_key = {row["key"]: row for row in ref_profile["patches"] if row.get("kind") == "odex"}
    for app in PORTER_APPS:
        entry = ref_dex[app]
        row = ref_patch_by_key.get(app)
        if row is None:
            raise ValueError(f"기준 profile.json에 {app} 항목이 없습니다")
        srel = row["stock_rel"]
        stock_entry = ref_profile["stock"].get(srel)
        if not stock_entry:
            raise ValueError(f"기준 profile.json stock에 {srel}이 없습니다")
        if entry.get("stock_rel") != srel or entry.get("stock_md5") != stock_entry["md5"] or entry.get("stock_sha256") != stock_entry["sha256"]:
            raise ValueError(f"porter-pins.json {app} 순정 DEX 지문이 기준 profile.json과 불일치")
        if row.get("out_md5") and entry.get("out_md5") != row["out_md5"]:
            raise ValueError(f"porter-pins.json {app} 최종 DEX out_md5가 기준 profile.json과 불일치")
        if row.get("output_sha256") and entry.get("output_sha256") != row["output_sha256"]:
            raise ValueError(f"porter-pins.json {app} 최종 DEX output_sha256이 기준 profile.json과 불일치")
        if not re.fullmatch(r"[0-9a-f]{32}", str(entry.get("out_md5", ""))) or not re.fullmatch(r"[0-9a-f]{64}", str(entry.get("output_sha256", ""))):
            raise ValueError(f"porter-pins.json {app} 최종 DEX 해시 형식 오류")

    return actual_pack_sha


def validate_nemesis_meta(meta_bytes: bytes, members: dict[str, bytes]) -> dict:
    """Enforce every NEMESIS 1.17.2 (version=1.3) C-struct limit and LivePatch schema rule."""
    if b"\r" in meta_bytes or meta_bytes.startswith(b"\xef\xbb\xbf") or not meta_bytes.endswith(b"\n"):
        fail("NEMESIS.data must be LF UTF-8 without BOM")
    if len(meta_bytes) >= META_USB_MAX_BYTES:
        fail(f"NEMESIS.data too large for usb.c buffer: {len(meta_bytes)} >= {META_USB_MAX_BYTES}")
    if len(meta_bytes) >= META_MAX_BYTES:
        fail(f"NEMESIS.data too large: {len(meta_bytes)} >= {META_MAX_BYTES}")
    text = meta_bytes.decode("utf-8")
    if "|" in text:
        fail("NEMESIS.data must not contain DB separator '|'")
    sections, _ = parse_ini_strict(text)
    if "nemesis" not in sections:
        fail("NEMESIS.data missing [nemesis]")
    hdr = sections["nemesis"]
    if hdr.get("version") != "1.3":
        fail("NEMESIS.data must set version=1.3 (fingerprint porter pack requires NEMESIS 1.17.2+)")
    pid = hdr.get("id", "")
    if not pid or len(pid) > META_ID_MAX or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", pid) or ".." in pid:
        fail(f"Invalid package id: {pid!r}")
    name = hdr.get("name", "")
    if not name or len(name.encode("utf-8")) > META_NAME_MAX or any(c in name for c in "()"):
        fail(f"Invalid package name (length or usb.c-sanitized chars): {name!r}")
    pver = hdr.get("package-version", "")
    if not re.fullmatch(r"\d+(?:\.\d+)*", pver) or len(pver) > META_PKG_VER_MAX:
        fail(f"Invalid package-version: {pver!r}")
    types = hdr.get("type", "") or hdr.get("types", "")
    if not types or len(types.encode("utf-8")) > META_TYPES_MAX:
        fail(f"Invalid type field: {types!r}")
    sdesc = hdr.get("short-desc", "")
    if len(sdesc) > META_SHORT_CHARS or len(sdesc.encode("utf-8")) > META_SHORT_BYTES:
        fail(f"short-desc exceeds {META_SHORT_CHARS} chars / {META_SHORT_BYTES} bytes")
    ddesc = hdr.get("detailed-desc", "")
    if len(ddesc) > META_DETAIL_CHARS or len(ddesc.encode("utf-8")) > META_DETAIL_BYTES:
        fail(f"detailed-desc exceeds {META_DETAIL_CHARS} chars / {META_DETAIL_BYTES} bytes")
    depends = hdr.get("depends", "")
    if len(depends.encode("utf-8")) > META_DEPENDS_MAX:
        fail(f"depends exceeds {META_DEPENDS_MAX} bytes ({len(depends.encode('utf-8'))} B)")
    if "usb-handler@>=1.17.2" not in [x.strip() for x in depends.split(",")]:
        fail("depends must include usb-handler@>=1.17.2")
    for dep_item in [x.strip() for x in depends.split(",") if x.strip()]:
        raw_id = dep_item.lstrip("!").split("@", 1)[0]
        if raw_id == pid:
            fail("depends must not reference self: " + pid)
    os_val = hdr.get("os", "")
    if len(os_val.encode("utf-8")) > META_OS_MAX:
        fail(f"os exceeds {META_OS_MAX} bytes")
    models_val = hdr.get("models", "")
    if len(models_val.encode("utf-8")) > META_MODELS_MAX:
        fail(f"models exceeds {META_MODELS_MAX} bytes")
    fav = hdr.get("favicon", "")
    if fav:
        if len(fav) > META_FAVICON_PATH_MAX or fav.startswith("/") or ".." in fav or "\\" in fav:
            fail(f"Invalid favicon path: {fav!r}")
        if fav not in members:
            fail(f"favicon missing in package: {fav}")
        if len(members[fav]) > META_FAVICON_MAX_BYTES:
            fail(f"favicon exceeds {META_FAVICON_MAX_BYTES} bytes")
    hooks = []
    for hk in ("preinstall", "postinstall", "preuninstall", "postuninstall"):
        hv = hdr.get(hk, "")
        if not hv:
            fail(f"Missing hook {hk} in [nemesis]")
        if hv.startswith("/") or ".." in hv or hv not in members:
            fail(f"Hook {hk}={hv!r} missing or unsafe")
        hooks.append(hv)

    # NEMESIS는 앱과 서비스 번호를 0부터 읽는다.
    if "app.0" not in sections or "app.1" in sections:
        fail("Expected exactly [app.0]")
    if sections["app.0"].get("path") not in members:
        fail("[app.0] path missing in package")
    if {s for s in sections if s.startswith("service.")} != {f"service.{i}" for i in range(4)}:
        fail("Expected exactly [service.0..3]")
    if sections["service.2"].get("path") != "dp-manager/native-health.sh":
        fail("Native dependency observer is missing")
    if sections["service.2"].get("mode") != "restart":
        fail("Native dependency observer requires mode=restart")
    if sections["service.3"] != CLIMATE_SERVICE:
        fail("Invalid dp-climate service descriptor")
    for sidx in range(4):
        if sections[f"service.{sidx}"].get("path") not in members:
            fail(f"[service.{sidx}] path missing in package")

    # Reject 0-based LivePatch sections.
    for bad_zero in ("patch.0", "file.0", "prop.0"):
        if bad_zero in sections:
            fail(f"[{bad_zero}] is ignored by NEMESIS 1.17.2 (must be 1-based)")

    # 1-based [patch.1..13]:
    #   [patch.1..4, 13] .so   -> engine=exec, tool=bin/lp-native-porter, args=fragment <feature>
    #   [patch.5..11]    .odex -> homogeneously either:
    #                             engine=dex  (Universal: pack=files/porter, app=<App>, 28 files, 0 .lpd)
    #                             engine=exec (Fast: tool=bin/lp-danpung, args=odex <App>, stamped .lpd, 0 files/porter/*)
    #                             engine=exec (Native: bin/lp-dex-porter, 14 DNP1 rules, 0 .lpd)
    #   [patch.12]       cfg   -> engine=exec, tool=bin/lp-danpung, args=cfg featurexml, optional=1
    patch_secs = sorted(
        (int(s.split(".")[1]), s) for s in sections if re.fullmatch(r"patch\.\d+", s)
    )
    if not 13 <= len(patch_secs) <= 99 or [s for _, s in patch_secs] != [f"patch.{i}" for i in range(1, len(patch_secs) + 1)]:
        fail(f"Expected contiguous [patch.1..N] including the 12 base targets, got {[s for _, s in patch_secs]}")
    extension_policy = {}
    if len(patch_secs) > 12:
        from asm_extensions import policies
        extension_policy = policies()
    seen_targets = set()
    native_dex = DEX_NATIVE_TOOL in members
    if not native_dex and any(n.startswith("files/dex-native/") or n.endswith(".dnp") for n in members):
        fail("native DEX rules without their porter")
    dex_engine: str | None = None
    odex_apps: list[str] = []
    for idx, sec_name in patch_secs:
        sec = sections[sec_name]
        if "create" in sec or "prebuilt" in sec:
            fail(f"[{sec_name}] must not use legacy create=/prebuilt=")
        target = sec.get("target", "")
        if not target.startswith("/system/") or ".." in target:
            fail(f"[{sec_name}] invalid target: {target!r}")
        if target in seen_targets:
            fail(f"[{sec_name}] duplicate patch target: {target!r}")
        seen_targets.add(target)
        if len(sec.get("stop", "").encode("utf-8")) > LP_STOP_MAX:
            fail(f"[{sec_name}] stop exceeds {LP_STOP_MAX} bytes")
        if len(sec.get("restart", "").encode("utf-8")) > LP_RESTART_MAX:
            fail(f"[{sec_name}] restart exceeds {LP_RESTART_MAX} bytes")

        if idx in NATIVE_TARGETS:
            name, feature = NATIVE_TARGETS[idx]
            if (target != "/system/lib/" + name or sec.get("tool") != "bin/lp-native-porter"
                    or sec.get("engine") != "exec" or sec.get("args") != "fragment " + feature
                    or "bin/lp-native-porter" not in members or "optional" in sec
                    or f"files/native-porter/{feature}/fragment.fp" not in members):
                fail(f"[{sec_name}] expected the dedicated assembly porter for {name}")
        elif idx <= 11:
            eng = sec.get("engine")
            if eng not in ("dex", "exec"):
                fail(f"[{sec_name}] expected engine=dex or engine=exec, got {eng!r}")
            if dex_engine is None:
                dex_engine = eng
            elif dex_engine != eng:
                fail(f"[{sec_name}] mixed engines across [patch.5..11]: {dex_engine!r} vs {eng!r}")
            if "optional" in sec:
                fail(f"[{sec_name}] .odex patch must not set optional=")
            if not target.endswith(".odex") or "*" in target:
                fail(f"[{sec_name}] must be a non-optional .odex target")
            if eng == "dex":
                if "tool" in sec or "args" in sec:
                    fail(f"[{sec_name}] engine=dex must not set tool=/args=")
                pack_dir = sec.get("pack", "")
                if pack_dir != "files/porter":
                    fail(f"[{sec_name}] expected pack=files/porter, got {pack_dir!r}")
                app_name = sec.get("app", "")
                if not app_name or len(app_name) > 63 or not LP_APP_RE.fullmatch(app_name):
                    fail(f"[{sec_name}] invalid app name: {app_name!r}")
                if target != f"/system/app/{app_name}.odex":
                    fail(f"[{sec_name}] target {target!r} does not match app {app_name!r}")
                odex_apps.append(app_name)
                trees = PORTER_PACK_DIRS if PORTER_PACK_INDEX in members else (pack_dir,)
                for tree in trees:
                    for suffix in (f"fp/{app_name}.zip", f"fp/{app_name}.ids", f"delta/{app_name}.delta", f"ref/{app_name}.res"):
                        rel = f"{tree}/{suffix}"
                        if rel not in members:
                            fail(f"[{sec_name}] missing porter pack file: {rel}")
                    validate_porter_fp_zip(members[f"{tree}/fp/{app_name}.zip"], f"{tree}/fp/{app_name}.zip")
            else:
                if "pack" in sec or "app" in sec:
                    fail(f"[{sec_name}] engine=exec must not set pack=/app=")
                wanted_tool = DEX_NATIVE_TOOL if native_dex else "bin/lp-danpung"
                if sec.get("tool") != wanted_tool or wanted_tool not in members:
                    fail(f"[{sec_name}] engine=exec .odex patch requires tool={wanted_tool}")
                args_val = sec.get("args", "")
                if len(args_val.encode("utf-8")) > LP_ARGS_MAX or not args_val.startswith("odex "):
                    fail(f"[{sec_name}] expected args=odex <App>, got {args_val!r}")
                app_name = args_val.removeprefix("odex ")
                if not app_name or len(app_name) > 63 or not LP_APP_RE.fullmatch(app_name):
                    fail(f"[{sec_name}] invalid exec odex app name: {app_name!r}")
                if target != f"/system/app/{app_name}.odex":
                    fail(f"[{sec_name}] target {target!r} does not match exec app {app_name!r}")
                odex_apps.append(app_name)
        elif idx == 12:
            if sec.get("engine") != "exec":
                fail(f"[{sec_name}] expected engine=exec")
            tool = sec.get("tool", "")
            if tool != "bin/lp-danpung" or tool not in members:
                fail(f"[{sec_name}] tool missing: {tool!r}")
            args_val = sec.get("args", "")
            if target != "/system/onebin/*/featurexml.cfg" or target.count("*") != 1:
                fail(f"[{sec_name}] must target single-wildcard /system/onebin/*/featurexml.cfg, got {target!r}")
            if args_val != "cfg featurexml" or sec.get("optional") != "1":
                fail(f"[{sec_name}] must set args=cfg featurexml and optional=1")
        else:
            name = target.rsplit("/", 1)[-1]
            stop = sec.get("stop")
            args = sec.get("args", "")
            if args.startswith("fragment "):
                feature = args.removeprefix("fragment ")
                approved = extension_policy.get(feature) == (name, stop)
                tool = "bin/lp-native-porter"
                approved = approved and f"files/native-porter/{feature}/fragment.fp" in members
            else:
                approved = (name, stop) in extension_policy.values() and args == f"so {name}"
                tool = "bin/lp-danpung"
            if (not approved or tool not in members or
                    sec != {"engine": "exec", "tool": tool, "args": args,
                            "target": "/system/lib/" + name, "stop": stop}):
                fail(f"[{sec_name}] unapproved native extension descriptor")

    if dex_engine not in ("dex", "exec") or len(odex_apps) != 7 or len(set(odex_apps)) != 7:
        fail("Expected exactly 7 distinct .odex targets in [patch.5..11]")

    # DANPUNG_LP_MANIFEST_V2 (C-06): Fast, NEEV Fast and Universal all carry both role-split slots
    # and both external tables; missing/tampered tables or swapped roles are refused for every variant.
    lp_tables = {role: lp_table(members, role) for role in LP_ROLES}
    for role, info in lp_tables.items():
        if info["version"] != pver:
            fail(f"{LP_ROLES[role][0]}: slot version={info['version']!r} differs from package-version={pver!r}")
    if lp_tables["danpung"]["build"] != LABEL or lp_tables["native-porter"]["build"] != "danpung-native-porter-" + VERSION:
        fail("LivePatch executor build labels differ from this release")
    expected_native = set()
    so_rows_allowed = set()
    for _, sec_name in patch_secs:
        sec = sections[sec_name]
        target_name = sec.get("target", "").rsplit("/", 1)[-1]
        if sec.get("tool") == "bin/lp-native-porter":
            feature = sec.get("args", "").removeprefix("fragment ")
            fp = members.get(f"files/native-porter/{feature}/fragment.fp")
            if fp is None:
                fail(f"[{sec_name}] fragment.fp missing for {feature}")
            expected_native.add(f"asmfrag|{target_name}|{feature}|{sha256(fp)}")
        elif sec.get("tool") == "bin/lp-danpung" and sec.get("args", "").startswith("so "):
            so_rows_allowed.add(target_name)
    native_rows = lp_tables["native-porter"]["rows"]
    if len(native_rows) != len(set(native_rows)) or set(native_rows) != expected_native:
        fail("files/lp/manifest-native.txt rows differ from the declared fragment patches and fragment.fp digests")

    lpd_members = sorted(k for k in members if k.lower().endswith(".lpd"))
    porter_members_list = sorted(k for k in members if k.startswith(("files/porter/", "files/porter-")))
    dex_info = lp_tables["danpung"]
    odex_rows = [r for r in dex_info["rows"] if r.startswith("odex|")]
    for row in dex_info["rows"]:
        if not row.startswith("odex|") and row.split("|")[1] not in so_rows_allowed:
            fail(f"files/lp/manifest-dex.txt row without a declared so patch: {row[:60]!r}")
    fast_delta_count = 0
    if native_dex:
        if (dex_engine != "exec" or set(odex_apps) != set(PORTER_APPS)
                or porter_members_list or lpd_members or odex_rows or dex_info["rows"]
                or any(k.startswith("patches/") or k.endswith((".dex", ".odex", ".delta"))
                       or v.startswith((b"LPD1", b"LPA1", b"dex\n", b"dey\n")) for k, v in members.items())):
            fail("Native DEX requires seven exec patches without deltas or a Java porter pack")
        index = native_dex_index(members)
        if members.get(DEX_NATIVE_INDEX) != index or dex_info["porter_pack"] != sha256(index):
            fail("native DEX manifest or program digest mismatch")
    elif dex_engine == "dex":
        if lpd_members:
            fail(f"engine=dex package must not contain .lpd members: {lpd_members[:3]}")
        if odex_rows:
            fail("Universal files/lp/manifest-dex.txt must carry 0 odex rows")
        split_pack = PORTER_PACK_INDEX in members
        if pver == PACKAGE_VERSION and models_val == UNIVERSAL_MODELS and not split_pack:
            fail("official Universal requires both V039 and V040 fingerprint packs")
        if split_pack:
            if any(k.startswith("files/porter/") for k in members):
                fail("Universal active porter path must be selected during preinstall")
            index = porter_pack_index(members)
            if index != members[PORTER_PACK_INDEX]:
                fail("Universal firmware pack digest list mismatch")
            want_pack = sha256(index)
        else:
            if any(k.startswith("files/porter-") for k in members):
                fail("Universal firmware pack digest list missing")
            want_pack = porter_pack_digest({app: porter_app_digest(members, app) for app in odex_apps})
        if dex_info["porter_pack"] != want_pack:
            fail("Universal files/lp/manifest-dex.txt porter-pack header differs from files/porter/")
    else:
        if porter_members_list:
            fail(f"engine=exec fast package must not contain files/porter/* members: {porter_members_list[:3]}")
        if dex_info["porter_pack"] is not None:
            fail("Fast files/lp/manifest-dex.txt must not carry a porter-pack header")
        seen_app_stock: set[tuple[str, str]] = set()
        referenced_lpds: set[str] = set()
        covered_apps: set[str] = set()
        for lineno, row_line in enumerate(odex_rows, 1):
            parts = row_line.split("|")
            if len(parts) != 6 or parts[0] != "odex":
                fail(f"files/lp/manifest-dex.txt row {lineno} must be an odex row: {row_line!r}")
            _kind, app_key, stock_md5, out_md5, pkg_delta, delta_sha = parts
            if app_key not in odex_apps:
                fail(f"files/lp/manifest-dex.txt references undeclared app {app_key!r}")
            if (not re.fullmatch(r"[0-9a-f]{32}", stock_md5)
                    or not re.fullmatch(r"[0-9a-f]{32}", out_md5)
                    or not re.fullmatch(r"[0-9a-f]{64}", delta_sha)):
                fail(f"files/lp/manifest-dex.txt row {lineno} has invalid hex digest")
            if (app_key, stock_md5) in seen_app_stock:
                fail(f"files/lp/manifest-dex.txt duplicate (app, stock_md5): {(app_key, stock_md5)}")
            seen_app_stock.add((app_key, stock_md5))
            expected_delta = f"patches/{app_key}.{stock_md5[:8]}.lpd"
            if pkg_delta != expected_delta:
                fail(f"files/lp/manifest-dex.txt delta path {pkg_delta!r} != {expected_delta!r}")
            if pkg_delta not in members:
                fail(f"files/lp/manifest-dex.txt missing delta member: {pkg_delta}")
            raw_delta = read_fast_delta(members, pkg_delta)
            if sha256(raw_delta) != delta_sha:
                fail(f"files/lp/manifest-dex.txt delta SHA-256 mismatch: {pkg_delta}")
            hdr = parse_lpd_header(raw_delta, pkg_delta)
            if hdr["src_md5"] != stock_md5 or hdr["out_md5"] != out_md5:
                fail(f"LPD1 header MD5 mismatch against the manifest table: {pkg_delta}")
            referenced_lpds.add(pkg_delta)
            covered_apps.add(app_key)
        if covered_apps != set(odex_apps):
            missing_apps = sorted(set(odex_apps) - covered_apps)
            fail(f"files/lp/manifest-dex.txt missing odex rows for apps: {missing_apps}")
        if set(lpd_members) != referenced_lpds:
            extra = sorted(set(lpd_members) - referenced_lpds)
            fail(f"Fast package contains unreferenced or native .lpd members: {extra[:3]}")
        fast_delta_count = len(referenced_lpds)
    stray_tables = sorted(k for k in members if k.startswith("files/lp/")
                          and k not in {t for _, t in LP_ROLES.values()})
    if stray_tables:
        fail(f"unexpected files/lp/ members: {stray_tables[:3]}")

    # Gap-free dynamic [file.1..K]: four permission XMLs, active D libraries, then the optional EV6 helper.
    import ev6_codec
    file_secs = sorted((int(s.split(".")[1]), s) for s in sections if re.fullmatch(r"file\.\d+", s))
    active_d_libs = [sections[s].get("source", "") for _, s in file_secs
                     if sections[s].get("target", "").startswith("/system/lib/libD")]
    build_words = members.get("BUILD", b"").split()
    tier_tokens = [w[5:].decode("ascii", "replace") for w in build_words if w.startswith(b"tier=")]
    if tier_tokens and (len(tier_tokens) != 1 or tier_tokens[0] not in BUILD_TIERS):
        fail(f"Invalid BUILD tier token: {tier_tokens!r}")
    if native_dex or any(w.partition(b"=")[0] in (b"native_test", b"native_release")
                         or w == b"variant=native" for w in build_words):
        try:
            validate_native_build(members.get("BUILD", b""), tier_tokens[0] if tier_tokens else "")
        except ValueError as exc:
            fail(str(exc))
        if not native_dex or models_val != UNIVERSAL_MODELS or os_val != ",".join(NATIVE_SELECTORS):
            fail("Native requires the ARM DEX porter and the domestic firmware selector")
    if (any(w.partition(b"=")[0] == b"universal_test" for w in build_words)
            or (dex_engine == "dex" and tier_tokens == ["fast-test"])):
        def trial_fields(words):
            return sorted(w for w in words if w.partition(b"=")[0] in (
                b"variant", b"tier", b"universal_test", b"test_build", b"build_tier"))

        expected = sorted([b"variant=universal", b"tier=fast-test", b"universal_test=1"])
        if (trial_fields(build_words) != expected
                or trial_fields(members["BUILD"].splitlines()[0].split()) != expected):
            fail("Universal test requires unique first-line variant, tier and universal_test=1")
        if (dex_engine != "dex" or PORTER_PACK_INDEX not in members
                or models_val != UNIVERSAL_MODELS or os_val != ",".join(UNIVERSAL_SELECTORS)):
            fail("Universal test requires both firmware packs and all Universal selectors")
    if {b"wave=r2-w3", b"wave=r2-w4a", b"wave=r2-w4b", b"wave=0.9.7-r2", b"wave=0.9.7-r3", b"wave=0.9.7-r4", f"wave={WAVE}".encode("ascii")}.intersection(build_words):
        expected_libs = ACTIVE_D_LIBS if f"wave={WAVE}".encode("ascii") in build_words else ACTIVE_D_LIBS[:3]
        if tuple(src.rsplit("/", 1)[-1] for src in active_d_libs) != expected_libs:
            fail(f"{WAVE} requires the active D-native libraries {ACTIVE_D_LIBS}")
    bindings = farmed_file_bindings(ev6_codec.HELPER in members, active_d_libs)
    if [s for _, s in file_secs] != [f"file.{i}" for i in range(1, len(bindings) + 1)]:
        fail(f"Expected [file.1..{len(bindings)}], got {[s for _, s in file_secs]}")
    for (_, sec_name), (src, target) in zip(file_secs, bindings):
        sec = sections[sec_name]
        if sec != {"target": target, "source": src} or src not in members or target in seen_targets:
            fail(f"[{sec_name}] unexpected source, target or file options")
    unfarmed = sorted(k for k in members if k.startswith("files/lib/") and k not in active_d_libs)
    if unfarmed:
        fail(f"files/lib/ members without a [file.N] binding: {unfarmed[:3]}")
    for source in active_d_libs:
        name = D_LIB_MEMBER_RE.fullmatch(source).group(2)
        if source != d_lib_member(LABEL, name, members[source]):
            fail(f"{source}: <build8> must be derived from the build label and library bytes")
    integrity = members.get("dp-manager/livepatch-targets.txt", b"").splitlines()
    farmed = [line for line in integrity if line.startswith(b"farmed ")]
    if farmed != [f"farmed {target} {md5(members[src])}".encode("ascii") for src, target in bindings]:
        fail("Farmed file integrity rows do not match the declared package files")
    if ev6_codec.HELPER in members:
        approved_files, _ = ev6_codec.package_members(include_adapter=True)
        if members[ev6_codec.HELPER] != approved_files[ev6_codec.HELPER]:
            fail("EV6 codec provider differs from the approved helper")
    d_naming = check_d_naming(members, sections)

    # 1-based [prop.1..4].
    prop_secs = sorted(
        (int(s.split(".")[1]), s) for s in sections if re.fullmatch(r"prop\.\d+", s)
    )
    if [i for i, _ in prop_secs] != [1, 2, 3, 4]:
        fail(f"Expected [prop.1..4], got {[s for _, s in prop_secs]}")
    for _, sec_name in prop_secs:
        sec = sections[sec_name]
        pk = sec.get("key", "")
        pv = sec.get("value", "")
        pr = sec.get("restart", "")
        if not pk or len(pk.encode("utf-8")) > PROP_KEY_MAX or any(c in pk for c in " \t\n/"):
            fail(f"[{sec_name}] invalid prop key: {pk!r}")
        if len(pv.encode("utf-8")) > PROP_VAL_MAX or any(c in pv for c in "\t\n"):
            fail(f"[{sec_name}] invalid prop value: {pv!r}")
        if pr:
            if len(pr.encode("utf-8")) > LP_RESTART_MAX:
                fail(f"[{sec_name}] restart exceeds {LP_RESTART_MAX} bytes")
            if any(c in pr for c in ", \t\r\n;|&$`'\"()<>\\"):
                fail(f"[{sec_name}] invalid prop restart value: {pr!r}")

    return {
        "bytes": len(meta_bytes),
        "depends_bytes": len(depends.encode("utf-8")),
        "os_bytes": len(os_val.encode("utf-8")),
        "models_bytes": len(models_val.encode("utf-8")),
        "short_desc_chars": len(sdesc),
        "detailed_desc_chars": len(ddesc),
        "hooks": hooks,
        "patch_count": len(patch_secs),
        "file_count": len(file_secs),
        "prop_count": len(prop_secs),
        "dex_engine": dex_engine,
        "fast_delta_count": fast_delta_count,
        "build_tier": tier_tokens[0] if tier_tokens else None,
        "d_libs": active_d_libs,
        "d_naming": d_naming,
        "lp_tables": {role: {k: v for k, v in info.items() if k != "rows"} | {"row_count": len(info["rows"])}
                      for role, info in lp_tables.items()},
    }

def strip_shell_noncode(text: str) -> str:
    """Strip shell comments, quoted strings, ${...} parameter expansions, and $((...)) arithmetic."""
    out: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if ch == "#" and (i == 0 or text[i - 1] in " \t\n;|&("):
            while i < n and text[i] != "\n":
                i += 1
            continue
        if ch == "\\":
            out.append(" ")
            i += 2 if i + 1 < n else 1
            continue
        if ch == "'":
            out.append("''")
            i += 1
            while i < n and text[i] != "'":
                if text[i] == "\n":
                    out.append("\n")
                i += 1
            if i < n:
                i += 1
            continue
        if ch == '"':
            out.append('""')
            i += 1
            while i < n and text[i] != '"':
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if text[i] == "$" and i + 2 < n and text[i + 1:i + 3] == "((":
                    out.append(" $(()) ")
                    i += 3
                    depth = 2
                    while i < n and depth > 0:
                        if text[i] == "(":
                            depth += 1
                        elif text[i] == ")":
                            depth -= 1
                        elif text[i] == "\n":
                            out.append("\n")
                        i += 1
                    continue
                if text[i] == "$" and i + 1 < n and text[i + 1] == "(":
                    i += 2
                    start = i
                    depth = 1
                    while i < n and depth > 0:
                        if text[i] == "\\" and i + 1 < n:
                            i += 2
                            continue
                        if text[i] == "'":
                            i += 1
                            while i < n and text[i] != "'":
                                i += 1
                        elif text[i] == '"':
                            i += 1
                            while i < n and text[i] != '"':
                                if text[i] == "\\" and i + 1 < n:
                                    i += 2
                                    continue
                                i += 1
                        elif text[i] == "(":
                            depth += 1
                        elif text[i] == ")":
                            depth -= 1
                        i += 1
                    inner = text[start:i - 1] if depth == 0 else text[start:i]
                    out.append(" $(" + strip_shell_noncode(inner) + ") ")
                    continue
                if text[i] == "`":
                    i += 1
                    start = i
                    while i < n and text[i] != "`":
                        if text[i] == "\\" and i + 1 < n:
                            i += 2
                            continue
                        i += 1
                    inner = text[start:i]
                    if i < n:
                        i += 1
                    out.append(" `" + strip_shell_noncode(inner) + "` ")
                    continue
                if text[i] == "\n":
                    out.append("\n")
                i += 1
            if i < n:
                i += 1
            continue
        if ch == "$" and i + 2 < n and text[i + 1:i + 3] == "((":
            out.append("$(())")
            i += 3
            depth = 2
            while i < n and depth > 0:
                if text[i] == "(":
                    depth += 1
                elif text[i] == ")":
                    depth -= 1
                elif text[i] == "\n":
                    out.append("\n")
                i += 1
            continue
        if ch == "$" and i + 1 < n and text[i + 1] == "{":
            out.append("${}")
            i += 2
            depth = 1
            while i < n and depth > 0:
                c2 = text[i]
                if c2 == "\\" and i + 1 < n:
                    i += 2
                    continue
                if c2 == "'":
                    i += 1
                    while i < n and text[i] != "'":
                        i += 1
                elif c2 == '"':
                    i += 1
                    while i < n and text[i] != '"':
                        if text[i] == "\\" and i + 1 < n:
                            i += 2
                            continue
                        i += 1
                elif c2 == "{":
                    depth += 1
                elif c2 == "}":
                    depth -= 1
                elif c2 == "\n":
                    out.append("\n")
                i += 1
            continue
        out.append(ch)
        i += 1
    return "".join(out)

def check_livepatch_scripts(
    members: dict[str, bytes],
    hooks: list[str],
    mksh: Path | None = None,
) -> list[str]:
    """Enforce pkg_livepatch_check.py rules across ALL shipped scripts: LF, no banned cmds, no heredocs, no /system writes, mksh -n."""
    checked = []
    mksh_bin = str(mksh) if mksh else shutil.which("mksh")
    with tempfile.TemporaryDirectory(prefix="danpung-lp-check-") as td:
        tmp_dir = Path(td)
        for name, data in sorted(members.items()):
            first_line = data.splitlines()[0] if data else b""
            if not first_line.startswith(b"#!/system/bin/sh") and not name.endswith(".sh"):
                continue
            if b"\r" in data or data.startswith(b"\xef\xbb\xbf") or not data.endswith(b"\n"):
                fail(f"Script must be LF UTF-8 without BOM: {name}")
            text = data.decode("utf-8")
            code = "\n".join(line for line in text.splitlines() if not line.lstrip().startswith("#"))
            unquoted = strip_shell_noncode(text)
            for m in BANNED_CMD_RE.finditer(unquoted):
                fail(f"{name}: calls banned head-unit command {m.group(1)!r}")
            if HEREDOC_RE.search(unquoted):
                fail(f"{name}: uses heredoc/here-string (fails on KitKat mksh with RO / and unset TMPDIR)")
            if re.search(r"\[:[a-z]+:\]", code):
                fail(f"{name}: POSIX character class is unsupported in KitKat mksh globs")
            if WRITES_SYSTEM_RE.search(code):
                fail(f"{name}: matches /system write pattern (LivePatch scripts must never write /system)")
            if mksh_bin:
                probe = tmp_dir / name.replace("/", "__")
                probe.write_bytes(data)
                res = subprocess.run([mksh_bin, "-n", str(probe)], capture_output=True, text=True)
                if res.returncode != 0:
                    fail(f"{name}: mksh -n failed: {res.stderr.strip()}")
            checked.append(name)
    return checked

PUBLIC_SETTING_COUNT = 24
INTERNAL_SETTING_COUNT = 6
RETIRED_SETTING_COUNT = 22
CLEANUP_PROPERTY_COUNT = 53


def settings_contract(
    parser: bytes | None,
    preun: bytes | None,
    conf: bytes,
    depends: tuple[str, ...] | list[str] = DEPENDS,
    *,
    schema_path: Path | None = None,
) -> dict:
    """Validate the shipped settings against the schema used by DCore."""
    contract_path = schema_path or (Path(__file__).resolve().parents[1] / "src/d-native/schema/danpung_contract.toml")
    with contract_path.open("rb") as stream:
        settings = tomllib.load(stream)["settings"]
    if __package__:
        from .d_native.contract import validate_settings
    else:
        from d_native.contract import validate_settings
    try:
        validate_settings(settings)
    except (KeyError, ValueError, TypeError) as e:
        fail(f"Invalid DCore settings contract: {e}")
    defaults = settings["defaults"]
    public = settings["public"]
    internal = settings["internal"]
    retired = settings["retired"]
    expected_cleanup = { *public.values(), *(flag["property"] for flag in internal.values()),
                         *retired.values(), settings["cleanup_alias"] }
    if (len(public), len(internal), len(retired), len(expected_cleanup)) != (
            PUBLIC_SETTING_COUNT, INTERNAL_SETTING_COUNT, RETIRED_SETTING_COUNT, CLEANUP_PROPERTY_COUNT):
        fail("DCore and package setting counts disagree")

    def words(source: bytes, key: str) -> list[str]:
        values = re.findall(r'^' + re.escape(key) + r'="([^"]*)"$', source.decode("utf-8"), re.M)
        if len(values) != 1:
            fail("Missing/duplicate settings contract variable: " + key)
        return values[0].split()

    if parser is not None:
        if words(parser, "LS_KEYS") != list(defaults) or words(parser, "LS_ALIAS_KEYS") != ["lane_log"]:
            fail("Public settings/hidden alias inventory differs from the approved policy")
        if words(parser, "LS_RETIRED_KEYS") != list(retired):
            fail("Retired settings inventory differs from the approved keys")
    if preun is not None and re.search(r'^LP_PERSIST_PROPS="([^"]*)"$', preun.decode("utf-8"), re.M):
        cleanup = words(preun, "LP_PERSIST_PROPS")
        if len(cleanup) != CLEANUP_PROPERTY_COUNT or set(cleanup) != expected_cleanup:
            fail(f"preun.sh must clear all {CLEANUP_PROPERTY_COUNT} persist.danpung.* properties")
    elif preun is not None:
        if "DCore" not in preun.decode("utf-8"):
            fail(f"preun.sh must declare LP_PERSIST_PROPS ({CLEANUP_PROPERTY_COUNT} entries) or delegate to DCore")
        cleanup = sorted(expected_cleanup)
    else:
        cleanup = sorted(expected_cleanup)
    if "!leafia.kr.capture" not in depends:
        fail("depends must refuse the separate capture package (!leafia.kr.capture)")
    selected: dict[str, str] = {}
    for line in conf.decode("utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith(("#", ";")):
            continue
        if "=" not in line:
            fail("Unexpected shipped default settings syntax")
        key, value = (part.strip() for part in line.split("=", 1))
        if key in selected:
            fail("Duplicate shipped default settings key: " + key)
        selected[key] = value
    if selected != defaults:
        fail(f"Shipped default settings must contain exactly the {len(defaults)} approved defaults")
    return {
        "public_defaults": defaults,
        "public_properties": public,
        "internal_flags": internal,
        "hidden_alias": {"lane_log": "log"},
        "retired_properties": retired,
        "cleanup_properties": cleanup,
        "cleanup_property_count": len(cleanup),
        "settings_default_sha256": sha256(conf),
        "parser_sha256": sha256(parser) if parser is not None else None,
        "preun_sha256": sha256(preun) if preun is not None else None,
    }

def render_livepatch_targets(patches: list[dict], permissions: list[dict], *, asm_pairs=None) -> bytes:
    """Include the reference input/output pair for the adaptive CarPlay audio recipe."""
    rows = []
    for row in patches:
        if row["kind"] == "odex":
            col3 = "-"
        elif row["kind"] == "cfg":
            col3 = "featurexml"
        elif asm_pairs and row["key"] in asm_pairs:
            col3 = "assembly:" + ",".join(asm_pairs[row["key"]])
        elif row["kind"] == "fragment" and row.get("feature") == "carplay-audio-formats":
            col3 = f'audio:{row["stock_md5"]}:{row["out_md5"]}'
        elif row["kind"] == "fragment" and row.get("out_md5") and row.get("stock_md5"):
            col3 = f'assembly:{row["stock_md5"]}:{row["out_md5"]}'
        elif row["kind"] == "fragment":
            # No whole-output fingerprint is asserted. The manager can check NEMESIS's chain read-back.
            col3 = "assembly:"
        elif (row["key"] == "libCarPlayAudio.so"
              and row["stock_md5"] == "2b748bf85652b683abfbc4ce55db3efa"
              and row["out_md5"] == "7e71ad01f27f081dca7e9fb588ad9875"):
            col3 = f'audio:{row["stock_md5"]}:{row["out_md5"]}'
        else:
            col3 = row["out_md5"]
        rows.append(f'mounted {row["target"]} {col3}\n')
    for perm in permissions:
        rows.append(f'farmed {perm["target"]} {perm["md5"]}\n')
    # Roles come from target paths only (no fixed [file.5] EV6 slot).
    bindings = farmed_file_bindings(
        any(p["target"] == "/system/lib/libev6aac.so" for p in permissions),
        [p["source"] for p in permissions if p["target"].startswith("/system/lib/libD")],
    )
    if ([(p["source"], p["target"]) for p in permissions] != bindings
            or [p["index"] for p in permissions] != list(range(1, len(bindings) + 1))
            or not all(re.fullmatch("[0-9a-f]{32}", p["md5"]) for p in permissions)
            or not 13 <= len(patches) <= 99
            or [p["index"] for p in patches] != list(range(1, len(patches) + 1))):
        fail("Invalid native patch or permission inventory in livepatch-targets.txt")
    return "".join(rows).encode("ascii")

def render_inner_descriptor(
    version: str,
    patches: list[dict],
    permissions: list[dict],
    os_ids: list[str],
    model: str,
    description: str,
    dex_engine: str = "dex",
    native_dex: bool = False,
) -> bytes:
    if dex_engine not in ("dex", "exec") or native_dex and dex_engine != "exec":
        fail(f"Unsupported dex_engine: {dex_engine!r}")
    lines = [
        "[nemesis]",
        "version=1.3",
        f"id={PKG}",
        f"name={PKG_NAME}",
        f"package-version={version}",
        f"short-desc=단풍 무선 프로젝션 및 계기판 안내",
        f"detailed-desc={description}",
        "favicon=assets/icon.png",
        "type=application,service",
        "os=" + ",".join(os_ids),
        f"models={model}",
        "depends=" + ",".join(DEPENDS),
        "preinstall=scripts/pre.sh",
        "postinstall=scripts/post.sh",
        "preuninstall=scripts/preun.sh",
        "postuninstall=scripts/postun.sh",
        "",
        "[app.0]",
        "kind=apk",
        "path=dp-manager/DanpungManager.apk",
        f"package={CONTROL_APK_PACKAGE}",
        f"component={CONTROL_APK_PACKAGE}/.MainActivity",
        "",
        "[service.0]",
        "name=dp-usbwifi-provider",
        "kind=sh",
        "path=dp-usbwifi/service.sh",
        "uid=root",
        "mode=background",
        "",
        "[service.1]",
        "name=dp-logd",
        "kind=sh",
        "path=dp-manager/logd.sh",
        "uid=root",
        "mode=background",
        "",
        "[service.2]",
        "name=dp-native-health",
        "kind=sh",
        "path=dp-manager/native-health.sh",
        "uid=root",
        "mode=restart",
        "",
        "[service.3]",
        *(f"{key}={value}" for key, value in CLIMATE_SERVICE.items()),
    ]
    for row in patches:
        if row["kind"] == "odex":
            if dex_engine == "exec":
                lines.extend([
                    "",
                    f'[patch.{row["index"]}]',
                    f'target={row["target"]}',
                    "engine=exec",
                    f"tool={DEX_NATIVE_TOOL}" if native_dex else "tool=bin/lp-danpung",
                    f'args=odex {row["key"]}',
                    f'stop={row["stop"]}',
                ])
            else:
                lines.extend([
                    "",
                    f'[patch.{row["index"]}]',
                    f'target={row["target"]}',
                    "engine=dex",
                    "pack=files/porter",
                    f'app={row["key"]}',
                    f'stop={row["stop"]}',
                ])
        else:
            portable = row["kind"] == "fragment"
            lines.extend([
                "",
                f'[patch.{row["index"]}]',
                f'target={row["target"]}',
                "engine=exec",
                "tool=bin/lp-native-porter" if portable else "tool=bin/lp-danpung",
                f'args={row["kind"]} {row["feature"] if portable else row["key"]}',
                f'stop={row["stop"]}',
            ])
            if row.get("optional"):
                lines.append("optional=1")
    for perm in permissions:
        lines.extend([
            "",
            f'[file.{perm["index"]}]',
            f'target={perm["target"]}',
            f'source={perm["source"]}',
        ])
    for idx, key, value in PROP_SPECS:
        lines.extend([
            "",
            f"[prop.{idx}]",
            f"key={key}",
            f"value={value}",
        ])
    return ("\n".join(lines) + "\n").encode("utf-8")
