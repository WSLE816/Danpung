# SPDX-License-Identifier: GPL-3.0-or-later
"""공용 ABI 선언과 Rust 계약 상수를 생성하고 ARM32 필드 위치·설정 키·표시 계약 경계를 검증한다."""
import hashlib
import tomllib
import re
from pathlib import Path

NATIVE = Path(__file__).resolve().parents[2] / "src/d-native"
REPO = NATIVE.parents[1]
SCHEMA = NATIVE / "schema/danpung_contract.toml"
HEADER = NATIVE / "include/d_micro_abi_v2.h"
RUST = NATIVE / "crates/d-kitkat-rt/src/abi_generated.rs"
CONTRACT_RUST = NATIVE / "crates/d-common/src/contract_generated.rs"
CLIENT = REPO / "src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java"
BINDER_SOURCE = "src/dp-climate-binder/kr/danpung/dclimate/DClimateProtocol.java"
BINDER = REPO / BINDER_SOURCE
# 앱과 공조 서버가 HELLO에서 비교하는 값은 이 소스들의 지문이다. 서버 쪽 코드가 한 글자라도 다르면 서로 거절한다.
# 파일을 골라 적지 않고 폴더 전체를 넣는다. 고친 뒤에는 이 파일을 실행해 연결된 생성물과 두 Java 지문을 다시 쓴다.
CLIMATE_SOURCES = ("src/d-native/schema/danpung_contract.toml", "src/d-native/crates/d-climate-wire/src",
                   "src/d-native/crates/d-core/src/climate", "src/d-native/crates/d-wireless/src/climate_binder.rs",
                   "src/dp-climate-binder")
# 대응 소스 묶음(outer_sources.d_native_map)에 포함되는 입력만 읽는다.
GEOMETRY = REPO / "third_party/diplay-derived/crates/dcp-geometry/src/lib.rs"

TYPES = {
    "u64": ("__UINT64_TYPE__", "u64"), "u32": ("__UINT32_TYPE__", "u32"),
    "i32": ("__INT32_TYPE__", "i32"), "ptr32": ("const void *", "u32"),
}
MAGIC_NAMES = {"DTrampolineFooter": "D_TRAMPOLINE_FOOTER_MAGIC", "DAnchorV2": "D_ANCHOR_V2_MAGIC"}
MODELS = ("neev_kr", "ax1_kr", "nx4_kr", "ceev_kr", "cvev_kr")
MODES = ("S0", "S1", "S2")
D_MODULES = ("D", "DCore", "DCorectl", "DHealth", "DLogd", "DClimate", "DCarPlay", "DLanes", "DAA")
D_MODULE_CONSTS = {
    "D": "D",
    "DCore": "D_CORE",
    "DCorectl": "D_CORECTL",
    "DHealth": "D_HEALTH",
    "DLogd": "D_LOGD",
    "DClimate": "D_CLIMATE",
    "DCarPlay": "D_CARPLAY",
    "DLanes": "D_LANES",
    "DAA": "D_AA",
}
SEPARATORS = {"LF": "b'\\n'", "=": "b'='"}
IDENT = re.compile(r"[a-z][a-z0-9_]*")
# [carplay.display.ax1_kr]의 닫힌 키 집합(생성 상수 순서). 화소 수치 키는 두지 않는다(순정 displays[0] 보존).
AX1_DISPLAY_KEYS = (
    "pixels", "physical", "physical_mm_step", "physical_mm_setting_min", "physical_mm_setting_max",
    "physical_mm_reported_min", "physical_mm_reported_max", "split_screen_basis",
    "touch_stock_file", "touch_stock_sha256", "touch_hid_descriptor_offset", "touch_logical_min",
    "touch_logical_max", "touch_report_bits", "touch_inverse_transform",
    "mode_climate_setting", "mode_theme_setting", "panel_pixels", "panel_dpi", "gpm_surface_pixels",
)
# 대응 소스 묶음 밖 근거(4차종 profile.json 순정 지문, DanpungAaSide.java, 볼트 순정 바이너리의 HID 기술자 위치)는
# 여기에 값으로 고정하고, 원본 대조는 tests/porting/test_d_native_contract.py CasperDisplayContract가 맡는다.
AX1_REFERENCE = {
    "touch_stock_file": "lib/libCarPlayUtils.so",
    "touch_stock_sha256": "8bbb98a853748654e802a473bce5e79fd9bd9d04f26270262c2c8edca6545787",
    "touch_hid_descriptor_offset": 0x586EC,
    "panel_pixels": [1280, 720],
    "panel_dpi": 240,
    "gpm_surface_pixels": [1200, 720],
}


def ident(key):
    if not IDENT.fullmatch(key):
        raise ValueError(f"Rust 식별자로 쓸 수 없는 계약 키: {key!r}")
    return key.upper()


def rs_str(value):
    if not isinstance(value, str) or re.search(r'[^ -~]|["\\]', value):
        raise ValueError(f"Rust 문자열로 쓸 수 없는 계약 값: {value!r}")
    return f'"{value}"'


def rs_strs(values):
    return f"[&str; {len(values)}] = [{', '.join(rs_str(v) for v in values)}]"


def rs_uint(value, bits):
    if type(value) is not int or not 0 <= value < 1 << bits:
        raise ValueError(f"u{bits} 범위 밖 계약 값: {value!r}")
    return str(value)


def validate_settings(settings):
    public, internal, retired = (settings[name] for name in ("public", "internal", "retired"))
    if len(public) != 31 or len(retired) != 24 or "detail_log" not in retired:
        raise ValueError("설정 표면 31/6/24 불일치")
    if set(public) != set(settings["defaults"]):
        raise ValueError("공개 설정 기본값 누락")
    if (public.get("knob_focus") != "persist.danpung.knob.focus"
            or settings["defaults"].get("knob_focus") != "off"):
        raise ValueError("지도 노브 기본 꺼짐 계약 불일치")
    if (public.get("projection_climate") != "persist.danpung.proj.climate"
            or settings["defaults"].get("projection_climate") != "on"):
        raise ValueError("공통 프로젝션 공조 설정 불일치")
    required = {
        "aa_version": ("aa.version", "6.1"),
        "aa_climate": ("aa.climate", "on"),
        "cp_climate": ("cp.climate", "on"),
        "cp_theme": ("cp.theme", "on"),
        "cp_keepbt": ("cp.keepbt", "off"),
        "cp_stability": ("cp.stab", "on"),
    }
    if internal != {k: {"property": "persist.danpung." + prop, "value": value}
                    for k, (prop, value) in required.items()}:
        raise ValueError("내부 프로젝션 플래그 불일치")
    if not (public.keys().isdisjoint(internal) and (public.keys() | internal.keys()).isdisjoint(retired)):
        raise ValueError("내부·공개·은퇴 키 중복")
    active = [*public.values(), *(row["property"] for row in internal.values())]
    cleanup = [*active, *retired.values(), settings["cleanup_alias"]]
    if len(set(cleanup)) != 62:
        raise ValueError("설정 속성 중복")
    oversized = {k for k in cleanup if len(k.encode()) > settings["max_writable_property_bytes"]}
    if oversized != set(settings["file_cleanup_only"]) or oversized.intersection(active):
        raise ValueError("31바이트 초과 속성 쓰기")


def geometry_facts():
    """dcp-geometry 소스에서 5 mm 격자 범위, 보고 범위와 Basis 변형을 읽는다."""
    source = GEOMETRY.read_text(encoding="utf-8")
    setting = re.search(r"fn sanitize_width_physical_mm\(value: i32\) -> i32 \{\s*snap_five\(value, (\d+), (\d+)\)", source)
    reported = re.search(r"fn reported_mm\(value: f64\) -> i32 \{\s*\(value\.clamp\((\d+)\.0, (\d+)\.0\)", source)
    basis = re.search(r"pub enum Basis \{([^}]*)\}", source)
    step = re.search(r"fn snap_five\([^)]*\) -> i32 \{[^}]*/ (\d+)\)\.saturating_mul\((\d+)\)", source)
    if not (setting and reported and basis and step) or step[1] != step[2]:
        raise ValueError("dcp-geometry 물리 치수 근거를 찾지 못함")
    variants = tuple(v.strip() for v in basis[1].split(",") if v.strip())
    return {"step": int(step[1]), "setting": (int(setting[1]), int(setting[2])),
            "reported": (int(reported[1]), int(reported[2])), "basis": variants}


def validate_carplay(doc):
    carplay = doc["carplay"]
    for model in MODELS:
        if carplay["models"].get(model) != list(MODES):
            raise ValueError(f"{model} CarPlay 정책")
    if set(carplay["models"]) != set(MODELS):
        raise ValueError("CarPlay 정책 차종 불일치")
    expected = {"wired": "S0", "wireless_climate_off": "S0",
                "wireless_climate_on_theme_off": "S1", "wireless_climate_on_theme_on": "S2"}
    if {k: carplay.get(k) for k in expected} != expected:
        raise ValueError("CarPlay S0/S1/S2 설정 조합 불일치")
    displays = carplay.get("display", {})
    if set(displays) != {"ax1_kr"}:
        raise ValueError("CarPlay 표시 계약 차종 불일치")
    ax1 = displays["ax1_kr"]
    if tuple(ax1) != AX1_DISPLAY_KEYS:
        raise ValueError(f"ax1_kr 표시 계약 키 집합 불일치: {sorted(set(ax1) ^ set(AX1_DISPLAY_KEYS))}")
    text = {"pixels", "physical", "split_screen_basis", "touch_stock_file", "touch_stock_sha256",
            "mode_climate_setting", "mode_theme_setting"}
    kinds = {k: list if k.endswith("_pixels") else bool if k == "touch_inverse_transform"
             else str if k in text else int for k in AX1_DISPLAY_KEYS}
    # True == 1, 0 == False처럼 파이썬 비교가 섞지 못하도록 값 형식을 먼저 고정한다.
    if any(type(ax1[k]) is not kind for k, kind in kinds.items()) or any(
            type(v) is not int for k in kinds if kinds[k] is list for v in ax1[k]):
        raise ValueError("ax1_kr 표시 계약 값 형식 불일치")
    if {k: ax1[k] for k in AX1_REFERENCE} != AX1_REFERENCE:
        raise ValueError("ax1_kr 참고 사실(순정 터치 지문·기술자 위치·패널·SurfaceView)이 고정값과 불일치")
    if (ax1.get("pixels"), ax1.get("physical")) != ("stock_displays0", "virtual_mm_grid"):
        raise ValueError("ax1_kr 화소 보존·물리 치수 가상화 정책")
    facts = geometry_facts()
    if (ax1["physical_mm_step"], (ax1["physical_mm_setting_min"], ax1["physical_mm_setting_max"]),
            (ax1["physical_mm_reported_min"], ax1["physical_mm_reported_max"])) != (
            facts["step"], facts["setting"], facts["reported"]) or facts["step"] != 5:
        raise ValueError("ax1_kr 5 mm 격자가 dcp-geometry와 불일치")
    if facts["basis"] != ("Width", "Height") or ax1["split_screen_basis"] != "Height":
        raise ValueError("ax1_kr 분할 화면 Basis::Height 불일치")
    bits = ax1["touch_report_bits"]
    if (ax1["touch_stock_file"], ax1["touch_logical_min"], bits, ax1["touch_logical_max"],
            ax1["touch_inverse_transform"]) != ("lib/libCarPlayUtils.so", 0, 16, (1 << (bits - 1)) - 1, False):
        raise ValueError("ax1_kr libCarPlayUtils 0..32767 정규화 터치 계약")
    flags = doc["settings"]["internal"]
    modes = (ax1["mode_climate_setting"], ax1["mode_theme_setting"])
    if modes != ("cp_climate", "cp_theme") or [flags.get(k, {}).get("property") for k in modes] != [
            "persist.danpung.cp.climate", "persist.danpung.cp.theme"]:
        raise ValueError("ax1_kr S0/S1/S2 내부 플래그 불일치")


def validate_d_modules(doc):
    section = doc.get("d_modules")
    if not isinstance(section, dict) or tuple(section) != ("toggleable",):
        raise ValueError("d_modules 계약 키 집합 불일치")
    toggleable = section["toggleable"]
    if type(toggleable) is not list or any(type(item) is not str for item in toggleable):
        raise ValueError("d_modules.toggleable 값 형식 불일치")
    if len(toggleable) != len(set(toggleable)):
        raise ValueError("d_modules.toggleable 중복 모듈")
    if any(not re.fullmatch(r"D[A-Za-z0-9]*", item) for item in toggleable):
        raise ValueError("d_modules.toggleable 모듈 이름 형식 불일치")
    if set(toggleable) != set(D_MODULES):
        missing = sorted(set(D_MODULES) - set(toggleable))
        extra = sorted(set(toggleable) - set(D_MODULES))
        raise ValueError(f"d_modules.toggleable 집합 불일치: missing={missing} extra={extra}")
    if tuple(toggleable) != D_MODULES:
        raise ValueError("d_modules.toggleable 정규 순서 불일치")


def climate_hash(root=REPO):
    """공조 서버 쪽 소스 전체의 SHA-256 앞 16자리(BUILD_HASH). 제품 버전과 앱 쪽 소스는 들어가지 않는다."""
    root, files = Path(root), {}
    for source in CLIMATE_SOURCES:
        path = root / source
        for item in [path] if path.is_file() else path.rglob("*"):
            name = item.relative_to(root).as_posix()
            if item.is_file() and "__pycache__" not in name.split("/") and not name.endswith(".pyc"):
                files[name] = item.read_bytes()
        if not any(name == source or name.startswith(source + "/") for name in files):
            raise ValueError(f"공조 소스가 없습니다: {source}")
    digest = hashlib.sha256()
    for name, data in sorted(files.items()):
        # DCB1 embeds this value too. Normalize only its own literal.
        if name == BINDER_SOURCE:
            data = render_client("0" * 16, root / name).encode("utf-8")
        digest.update(f"{name}\0{len(data)}\0".encode("utf-8") + data + b"\0")
    return digest.hexdigest()[:16]


def render_client(build_hash, source=None):
    """Java 클라이언트에서 BUILD_HASH 한 줄의 값만 바꾼다."""
    path = source if source is not None else CLIENT
    text, count = re.subn(r"(?m)^(    private static final long BUILD_HASH = 0x)[0-9a-f]{16}(L;)$",
                          rf"\g<1>{build_hash}\g<2>", path.read_bytes().decode("utf-8"))
    if count != 1:
        raise ValueError(f"BUILD_HASH 줄이 하나가 아닙니다: {path.name}")
    return text


def render_contract(doc):
    """[settings]·[settings_txn]·[dcc4]·[climate_wire]·DCL1/DCB1·[carplay]·[d_modules]의 Rust 상수 모듈."""
    settings, txn, dcc4, wire, carplay, d_modules = (
        doc[k] for k in ("settings", "settings_txn", "dcc4", "climate_wire", "carplay", "d_modules")
    )
    limit = settings["max_writable_property_bytes"]
    out = ["// SPDX-License-Identifier: GPL-3.0-or-later", "// danpung_contract.toml 자동 생성", "",
           "pub mod settings {",
           "    #[derive(Clone, Copy, Debug, PartialEq, Eq)]",
           "    pub struct Setting {",
           "        pub key: &'static str,",
           "        pub property: &'static str,",
           "        pub default: &'static str,",
           "    }",
           "",
           f"    pub const MAX_WRITABLE_PROPERTY_BYTES: usize = {rs_uint(limit, 8)};",
           f"    pub const CLEANUP_ALIAS: &str = {rs_str(settings['cleanup_alias'])};",
           f"    pub const FILE_CLEANUP_ONLY: {rs_strs(settings['file_cleanup_only'])};"]
    active = {key: (prop, settings["defaults"][key]) for key, prop in settings["public"].items()}
    active.update({key: (row["property"], row["value"]) for key, row in settings["internal"].items()})
    for key, (prop, value) in active.items():
        out += [f"    pub const {ident(key)}: Setting = Setting {{",
                f"        key: {rs_str(key)},",
                f"        property: {rs_str(prop)},",
                f"        default: {rs_str(value)},",
                "    };",
                f"    const _: () = assert!({ident(key)}.property.len() <= MAX_WRITABLE_PROPERTY_BYTES);"]
    for group in ("public", "internal"):
        out.append(f"    pub const {ident(group)}: [Setting; {len(settings[group])}] = [")
        out += [f"        {ident(key)}," for key in settings[group]]
        out.append("    ];")
    out += ["", "    pub mod retired {"]
    out.append(f"        pub const BY_KEY: [(&str, &str); {len(settings['retired'])}] = [")
    out += [f"            ({rs_str(k)}, {ident(k)})," for k in settings["retired"]]
    out.append("        ];")
    out += [f"        pub const {ident(k)}: &str = {rs_str(v)};" for k, v in settings["retired"].items()]
    out.append(f"        pub const ALL: [&str; {len(settings['retired'])}] = [")
    out += [f"            {ident(k)}," for k in settings["retired"]]
    out += ["        ];", "    }", "}", "", "pub mod settings_txn {"]
    for key, value in txn.items():
        if key.endswith("_separator"):
            if value not in SEPARATORS:
                raise ValueError(f"settings_txn 구분자: {value!r}")
            out.append(f"    pub const {ident(key)}: u8 = {SEPARATORS[value]};")
        elif isinstance(value, list):
            out.append(f"    pub const {ident(key)}: {rs_strs(value)};")
        else:
            out.append(f"    pub const {ident(key)}: &str = {rs_str(value)};")
    magic = dcc4["magic"]
    if not re.fullmatch(r"[A-Z0-9]{4}", magic):
        raise ValueError("DCC4 magic")
    out += ["}", "", "pub mod dcc4 {", f'    pub const MAGIC: [u8; 4] = *b"{magic}";',
            f"    pub const REPLY_WORDS: usize = {rs_uint(dcc4['reply_words'], 16)};",
            f"    pub const OP_COUNT: usize = {len(dcc4['ops'])};", "", "    pub mod ops {"]
    out += [f"        pub const {ident(op.lower())}: u8 = {rs_uint(v, 8)};" for op, v in dcc4["ops"].items()]
    if wire["byte_order"] != "little":
        raise ValueError("climate_wire byte_order")
    out += ["    }", "}", "", "pub mod climate_wire {",
            f"    pub const BUILD_HASH: u64 = 0x{climate_hash()};",
            f"    pub const VERSION: u32 = {rs_uint(wire['version'], 32)};",
            f"    pub const BYTE_ORDER: &str = {rs_str(wire['byte_order'])};",
            f"    pub const HEADER_BYTES: usize = {rs_uint(wire['header_bytes'], 16)};",
            f"    pub const MAX_PAYLOAD_BYTES: usize = {rs_uint(wire['max_payload_bytes'], 16)};"]
    for protocol in ("dcl1", "dcb1"):
        out += ["", f"    pub mod {protocol} {{"]
        out += [f"        pub const {ident(op.lower())}: u8 = 0x{int(rs_uint(v, 8)):02x};"
                for op, v in doc[protocol]["ops"].items()]
        out.append("    }")
    modes = doc["micro_abi"]["carplay_constants"]
    out += ["}", "", "pub mod carplay {", "    #[repr(u32)]", "    #[derive(Clone, Copy, Debug, PartialEq, Eq)]",
            "    pub enum Mode {", *[f"        {m} = {modes['D_CP_MODE_' + m]}," for m in MODES], "    }", ""]
    for key in ("wired", "wireless_climate_off", "wireless_climate_on_theme_off", "wireless_climate_on_theme_on"):
        out.append(f"    pub const {ident(key)}: Mode = Mode::{carplay[key]};")
    out += ["",
            "    /// 유선은 항상 WIRED, 무선은 공조·테마의 실제 가용 상태로 고른다.",
            "    pub const fn mode(wireless: bool, cp_climate: bool, cp_theme: bool) -> Mode {",
            "        match (wireless, cp_climate, cp_theme) {",
            "            (false, _, _) => WIRED,",
            "            (true, false, _) => WIRELESS_CLIMATE_OFF,",
            "            (true, true, false) => WIRELESS_CLIMATE_ON_THEME_OFF,",
            "            (true, true, true) => WIRELESS_CLIMATE_ON_THEME_ON,",
            "        }",
            "    }", "", "    pub mod models {", "        use super::Mode;"]
    out += [f"        pub const {ident(m)}: [Mode; {len(v)}] = [{', '.join('Mode::' + x for x in v)}];"
            for m, v in carplay["models"].items()]
    out += ["    }", "", "    pub mod display {"]
    for model, spec in carplay["display"].items():
        out += [f"        pub mod {ident(model).lower()} {{", "            use super::super::super::settings::{self, Setting};"]
        for key, value in spec.items():
            name = ident(key)
            if key.startswith("mode_") and key.endswith("_setting"):
                out.append(f"            pub const {name}: Setting = settings::{ident(value)};")
            elif isinstance(value, bool):
                out.append(f"            pub const {name}: bool = {str(value).lower()};")
            elif isinstance(value, int):
                literal = f"0x{value:x}" if key.endswith("_offset") else rs_uint(value, 32)
                out.append(f"            pub const {name}: u32 = {literal};")
            elif isinstance(value, list):
                out.append(f"            pub const {name}: [u32; {len(value)}] = [{', '.join(rs_uint(v, 32) for v in value)}];")
            else:
                out.append(f"            pub const {name}: &str = {rs_str(value)};")
        out.append("        }")
    out += ["    }", "}", "", "pub mod d_modules {"]
    toggleable = d_modules["toggleable"]
    out += [f"    pub const {D_MODULE_CONSTS[name]}: &str = {rs_str(name)};" for name in toggleable]
    out.append(f"    pub const COUNT: usize = {len(toggleable)};")
    out.append(f"    pub const TOGGLEABLE: [&str; {len(toggleable)}] = [")
    out += [f"        {D_MODULE_CONSTS[name]}," for name in toggleable]
    out += ["    ];", "    const _: () = assert!(TOGGLEABLE.len() == COUNT);", "}", ""]
    return "\n".join(out)


ABI_TYPES = {
    "void": ("void", "()"),
    "ro": ("const void *", "*const core::ffi::c_void"),
    "rw": ("void *", "*mut core::ffi::c_void"),
    "bytes": ("unsigned char *", "*mut u8"),
    "cbytes": ("const unsigned char *", "*const u8"),
    "relative": ("const __INT32_TYPE__ *", "*const i32"),
    "iptr": ("__INT32_TYPE__ *", "*mut i32"),
    "uptr": ("__UINT32_TYPE__ *", "*mut u32"),
    "link_event": ("const struct DCarPlayLinkEventV2 *", "*const DCarPlayLinkEventV2"),
    "u8": ("unsigned char", "u8"), "u16": ("__UINT16_TYPE__", "u16"),
    "u32": TYPES["u32"], "i32": TYPES["i32"],
}


def abi_slot(field, signature, context):
    """스키마 한 슬롯을 같은 AAPCS 원형의 C·Rust 필드로 변환한다."""
    if "(" not in signature:
        ctype, rtype = ABI_TYPES[signature]
        return f"    {ctype} {field};", f"    pub {field}: {rtype},"
    result, params = signature.removesuffix(")").split("(")
    cargs, rargs = [], []
    if context is not None:
        cargs.append(f"const struct {context} *ctx")
        rargs.append(f"ctx: *const {context}")
    for param in params.split(","):
        name, kind = param.split(":")
        ctype, rtype = ABI_TYPES[kind]
        cargs.append(f"{ctype} {name}")
        rargs.append(f"{name}: {rtype}")
    cret, rret = ABI_TYPES[result]
    suffix = "" if result == "void" else f" -> {rret}"
    return (f"    {cret} (*{field})({', '.join(cargs)});",
            f'    pub {field}: unsafe extern "C" fn({", ".join(rargs)}){suffix},')


def render_carplay_abi(abi, header, rust):
    for key, value in [*abi["carplay_constants"].items(),
                       *((f"D_CP_LINK_{key.upper()}", val) for key, val in abi["link_events"].items())]:
        literal = hex(value) if key.endswith("_MAGIC") else rs_uint(value, 32)
        header.append(f"#define {key} {literal}")
        rust.append(f"pub const {key}: u32 = {literal};")
    header += ["", "#ifndef __ASSEMBLER__",
               "struct DCarPlayLinkEventV2 { __UINT32_TYPE__ kind, args[15]; };",
               '_Static_assert(sizeof(struct DCarPlayLinkEventV2) == 64, "link event");',
               "struct DCarPlayNavTailV2 { __UINT32_TYPE__ magic, state[17]; } __attribute__((aligned(8)));",
               '_Static_assert(sizeof(struct DCarPlayNavTailV2) == D_CP_NAV_TAIL_BYTES, "jitter tail");',
               '_Static_assert(__builtin_offsetof(struct DCarPlayNavTailV2, magic) == D_CP_NAV_MAGIC_OFFSET, "DNAV");',
               "#endif"]
    rust += ["", "#[repr(C)]", "pub struct DCarPlayLinkEventV2 {",
             "    pub kind: u32,", "    pub args: [u32; 15],", "}",
             "const _: [(); 64] = [(); core::mem::size_of::<DCarPlayLinkEventV2>()];",
             "#[repr(C, align(8))]", "pub struct DCarPlayNavTailV2 {",
             "    pub magic: u32,", "    pub state: [u32; 17],", "}",
             "const _: [(); D_CP_NAV_TAIL_BYTES as usize] = [(); core::mem::size_of::<DCarPlayNavTailV2>()];",
             "const _: [(); D_CP_NAV_MAGIC_OFFSET as usize] = [(); core::mem::offset_of!(DCarPlayNavTailV2, magic)];"]
    for target, prefix in (("DCarPlay", "D_CP"), ("DIap2", "D_IAP2")):
        context = target + "CtxV2"
        header += ["", "#ifndef __ASSEMBLER__", f"struct {context};", "#endif"]
        host_offset = 0
        for role in ("Ops", "Host"):
            name = target + role + "V2"
            fields = abi["tables"][name]
            macros = {field: f"{prefix}_{role.upper()}_{field.upper()}_OFF" for field in fields}
            header.extend(f"#define {macro} {4 * index}" for index, macro in enumerate(macros.values()))
            header += ["#ifndef __ASSEMBLER__", f"struct {name} {{"]
            rust += ["", "#[repr(C)]", f"pub struct {name} {{"]
            for field, signature in fields.items():
                cdecl, rdecl = abi_slot(field, signature, context if role == "Ops" else None)
                header.append(cdecl)
                rust.append(rdecl)
            header += ["};", "#if __SIZEOF_POINTER__ == 4"]
            rust += ["}", '#[cfg(target_pointer_width = "32")]', "const _: () = {"]
            for index, (field, macro) in enumerate(macros.items()):
                header.append(f'_Static_assert(__builtin_offsetof(struct {name}, {field}) == {macro}, "{field}");')
                rust.append(f"    assert!(core::mem::offset_of!({name}, {field}) == {4 * index});")
            size = 4 * len(fields)
            header += [f'_Static_assert(sizeof(struct {name}) == {size}, "{name}");', "#endif", "#endif"]
            rust += [f"    assert!(core::mem::size_of::<{name}>() == {size});", "};"]
            if role == "Ops":
                host_offset = size
        header += [f"#define {prefix}_CTX_HOST_OFF {host_offset}", "#ifndef __ASSEMBLER__",
                   f"struct {context} {{ struct {target}OpsV2 ops; struct {target}HostV2 host; }};",
                   "#if __SIZEOF_POINTER__ == 4",
                   f'_Static_assert(__builtin_offsetof(struct {context}, host) == {prefix}_CTX_HOST_OFF, "host");',
                   f'_Static_assert(sizeof(struct {context}) == {host_offset + size}, "{context}");', "#endif", "#endif"]
        rust += ["", "#[repr(C)]", f"pub struct {context} {{", f"    pub ops: {target}OpsV2,",
                 f"    pub host: {target}HostV2,", "}", '#[cfg(target_pointer_width = "32")]', "const _: () = {",
                 f"    assert!(core::mem::offset_of!({context}, host) == {host_offset});",
                 f"    assert!(core::mem::size_of::<{context}>() == {host_offset + size});", "};"]


def render():
    with SCHEMA.open("rb") as fp:
        doc = tomllib.load(fp)
    validate_settings(doc["settings"])
    wire = doc["dcc4"]["ops"]
    if sorted(wire.values()) != list(range(33)):
        raise ValueError("DCC4 op 0..32 불일치")
    # W0의 기존 Java 소비자(서로 다른 두 DEX)와 ABI 원장을 함께 확인한다.
    client = (NATIVE.parent / "kr-lanes/DanpungAaClimateClient.java").read_text(encoding="utf-8")
    server = (NATIVE.parent / "kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java").read_text(encoding="utf-8")
    for op, value in wire.items():
        literal = rf"\b{op}\s*=\s*{value}\b"
        if not re.search(literal, client) or (value >= 13 and not re.search(literal, server)):
            raise ValueError(f"DCC4 기존 호출 번호 불일치: {op}")
    for protocol in ("dcl1", "dcb1"):
        ops = list(doc[protocol]["ops"].values())
        if len(ops) != len(set(ops)) or any(not 0 <= op <= 255 for op in ops):
            raise ValueError(f"{protocol} op 번호")
    validate_carplay(doc)
    validate_d_modules(doc)
    abi = doc["micro_abi"]
    header = ["/* SPDX-License-Identifier: GPL-3.0-or-later */", "/* danpung_contract.toml 자동 생성 */",
              "#ifndef D_MICRO_ABI_V2_H", "#define D_MICRO_ABI_V2_H", "",
              f"#define D_MICRO_ABI_VERSION {abi['version']}u"]
    rust = ["// SPDX-License-Identifier: GPL-3.0-or-later", "// danpung_contract.toml 자동 생성",
            f"pub const D_MICRO_ABI_VERSION: u32 = {abi['version']};"]
    for name, macro in MAGIC_NAMES.items():
        layout = abi[name]
        magic = int.from_bytes(layout["magic"].encode("ascii"), "little")
        fields = [x.split(":") for x in layout["fields"]]
        header += ["", f"#define {macro} 0x{magic:016x}ULL", "#ifndef __ASSEMBLER__", f"struct {name} {{"]
        rust += ["", f"pub const {macro}: u64 = 0x{magic:016x};", f"#[repr(C, align({layout['align']}))]",
                 "#[derive(Clone, Copy)]", f"pub struct {name} {{"]
        for field, kind in fields:
            ctype, rtype = TYPES[kind]
            header.append(f"    {ctype} {field};")
            rust.append(f"    pub {field}: {rtype},")
        header += ["};", "#if __SIZEOF_POINTER__ == 4"]
        rust += ["}"]
        for (field, _), offset in zip(fields, layout["offsets"], strict=True):
            header.append(f'_Static_assert(__builtin_offsetof(struct {name}, {field}) == {offset}, "{field}");')
            rust.append(f"const _: [(); {offset}] = [(); core::mem::offset_of!({name}, {field})];")
        size, align = layout["size"], layout["align"]
        header += [f'_Static_assert(sizeof(struct {name}) == {size}, "{name}");',
                   f'_Static_assert(_Alignof(struct {name}) == {align}, "{name} alignment");', "#endif", "#endif"]
        rust += [f"const _: [(); {size}] = [(); core::mem::size_of::<{name}>()];",
                 f"const _: [(); {align}] = [(); core::mem::align_of::<{name}>()];"]
    render_carplay_abi(abi, header, rust)
    return {HEADER: "\n".join(header + ["", "#endif", ""]), RUST: "\n".join(rust + [""]),
            CONTRACT_RUST: render_contract(doc), CLIENT: render_client(climate_hash()),
            BINDER: render_client(climate_hash(), BINDER)}


def binder_permissions():
    """Validate the numeric coverage of the shared DCB1 rules before computing BUILD_HASH."""
    source = (NATIVE / "crates/d-climate-wire/src/permission.rs").read_text(encoding="utf-8")
    modes = {k: int(v) for k, v in re.findall(r"^const ([A-Z]+): u8 = (\d+);", source, re.M)}
    if modes != {"DIRECT": 0, "SELECT": 1, "REQUIRE": 2, "CHANGE": 3}:
        raise ValueError("DCB1 write guard actions")
    table = source.split(" = &[\n", 1)[1].split("\n];", 1)[0]
    granted = 0
    for row in table.splitlines():
        m = re.fullmatch(r"\s*\((0x[0-9a-f]{4}), ([A-Z]+), (\d+), (-?\d+), &\[([0-9, ]*)\]\),", row)
        if not m:
            raise ValueError(f"DCB1 write guard row {row}")
        method, mode, arg, value, ops = m.groups()
        method, mode, arg, value = int(method,16), modes[mode], int(arg), int(value)
        if not (0 < method < 0x8000 and arg < 8 and -128 <= value <= 127):
            raise ValueError(f"DCB1 write selector {row}")
        codes = [int(op) for op in ops.split(",") if op.strip()]
        if ((mode == modes["REQUIRE"]) != (not codes) or len(set(codes)) != len(codes)
                or any(not 1 <= code <= 32 for code in codes)):
            raise ValueError(f"DCB1 write operations {row}")
        mask = sum(1 << op for op in codes)
        granted |= mask
    if granted != (1 << 33) - 2:
        raise ValueError("DCB1 operation coverage")


def delete_permissions():
    """Export the five rule identifiers for the BtSettings JNI handshake."""
    source = (NATIVE / "crates/d-common/src/pp_delete.rs").read_text(encoding="utf-8")
    block = source.split("pub const RULES: &[(u8, u8)] = &[\n", 1)[1].split("\n];", 1)[0]
    words = []
    for line in block.splitlines():
        match = re.fullmatch(r"    \((0x[0-9a-f]{2}), (0x[0-9a-f]{2})\),\s*//.*", line)
        if not match:
            raise ValueError(f"Bluetooth settings rule {line}")
        mask, value = (int(n, 16) for n in match.groups())
        if value & ~mask or mask & 3 != 3 or value & 3 != 1:
            raise ValueError("Bluetooth settings claim must be current and uncancelled")
        words.append(f"0x{mask:02x}{value:02x}")
    if len(words) != 5:
        raise ValueError("Bluetooth settings rule count")
    path = REPO / "src/kr-projection-delete/DanpungProjectionDelete.java"
    text, count = re.subn(r"(private static final int\[\] ADMISSION = \{)[^}]*\};",
                          lambda m: m[1] + ", ".join(words) + "};", path.read_text(encoding="utf-8"))
    if count != 1:
        raise ValueError("DanpungProjectionDelete.java ADMISSION")
    return path, text.encode("utf-8")


def generate(check=True):
    adapter, data = delete_permissions()
    if adapter.read_bytes() != data:
        if check:
            raise ValueError("DanpungProjectionDelete.java ADMISSION 불일치. python -B tools/d_native/contract.py")
        adapter.write_bytes(data)
    binder_permissions()
    for path, content in render().items():
        expected = content.encode("utf-8")
        if check:
            if not path.is_file() or path.read_bytes() != expected:
                raise ValueError(f"생성물 불일치: {path.name}. python -B tools/d_native/contract.py로 다시 만드세요")
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(expected)


if __name__ == "__main__":
    generate(check=False)
