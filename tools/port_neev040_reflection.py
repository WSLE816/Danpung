"""PhoneProjection·Navi의 단풍 리플렉션 대상 선언과 런타임 이름 선택기를 검사한다."""
from __future__ import annotations

from pathlib import Path
import struct
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "toolchain/chain"))
from dalvik_verify import DexImage, _INSN_WIDTH, _iter_method_ops

PP = "Lcom/daudio/app/phoneprojection/"
SERVICE = PP + "wireless/service/WirelessPhoneProjectionService;"
STATUS = PP + "wireless/info/WPPDeviceStatusInfo;"
HANDLER = PP + "wireless/service/l;"
CVEV_V040 = 240
V040_LAYOUTS = (40, 140, CVEV_V040)
# EV6 mixes V039 and V040 declarations. Unknown models need an explicit audit.
V040_PHONE_LAYOUT = {"neev040": 40, "ax1040": 140, "nx4040": 140, "ceev040": 140, "cvev040": CVEV_V040}
# V039 이름 → V040 이름·선언 클래스·타입. 이름이 겹치므로 순차 치환하지 않는다.
MEMBERS = {
    "dg": ("dd", SERVICE, "()V"),
    "xy": ("xz", PP + "c/b;", "Lcom/broadcom/bt/hfdevice/hfbtcm/HfDeviceBTCMManager;"),
    "Gv": ("Gw", HANDLER, SERVICE),
    "lN": ("lL", SERVICE, "Ljava/util/List;"),
    "lO": ("lM", SERVICE, HANDLER),
    "lP": ("lN", SERVICE, STATUS),
    "lQ": ("lO", SERVICE, STATUS),
    "iU": ("iW", STATUS, "()I"),
    "jN": ("jP", STATUS, "()I"),
    "jO": ("jQ", STATUS, "()I"),
    "jP": ("jR", STATUS, "()I"),
}

# The left-hand keys are stable roles. These old names are only the lookup
# keys used by the Danpung helper, never inputs to the reader search.
STATUS_KEYS = {"mPPType": "jN", "mTransferType": "iU", "mDeviceStatus": "jO", "mReadyStatus": "jP"}
PHONE_ROLE_KEYS = {**STATUS_KEYS, "apReady": "dg", "btManager": "xy", "handlerOwner": "Gv",
                   "devices": "lN", "queue": "lO", "current": "lP", "requested": "lQ"}


def status_readers(image: DexImage) -> dict[str, str]:
    """Resolve direct reads independently in normalized DEX, before consulting any alias list."""
    cls = image.classes[STATUS]
    readers = {}
    for (name, prototype), method in cls.methods.items():
        if (prototype != "()I" or not method.code_off or method.access_flags not in (1, 17)
                or not (cls.access_flags | method.access_flags) & 16):
            continue
        regs, ins, outs, tries, _, size = struct.unpack_from("<4H2I", image.data, method.code_off)
        if not regs or (ins, outs, tries, size) != (1, 0, 0, 3):
            continue
        get, index, ret = struct.unpack_from("<3H", image.data, method.code_off + 16)
        dest = get >> 8 & 15
        if (get & 255 != 0x52 or get >> 12 != regs - 1 or dest >= regs
                or ret != (dest << 8 | 0x0f) or index >= len(image.field_ids)):
            continue
        owner, field, kind = image.field_ids[index]
        if owner != STATUS or field not in STATUS_KEYS or kind != "I":
            continue
        member = cls.fields.get((field, "I"))
        if (not member or member.is_static or field in readers
                or sum(n == field for n, _ in cls.fields) != 1
                or sum(n == name and sig.startswith("()") for n, sig in cls.methods) != 1):
            raise ValueError(f"PhoneProjection 상태 필드 또는 조회 함수 중복·불일치 {field}")
        readers[field] = name
    if readers.keys() != STATUS_KEYS.keys():
        raise ValueError(f"PhoneProjection 직접 읽기 누락 {sorted(STATUS_KEYS.keys() - readers.keys())}")
    return readers


def verify_status_readers(image: DexImage, names: dict[str, str]) -> None:
    for field, actual in status_readers(image).items():
        selected = names[STATUS_KEYS[field]]
        if selected != actual:
            raise ValueError(f"PhoneProjection {field} 조회 함수 불일치 {selected} != {actual}")


def _strings(image, method):
    """DEX035 코드 경계를 따라 문자열 인덱스의 위치와 크기를 읽는다."""
    data, off = image.data, method.code_off
    if not off:
        return
    at = off + 16
    end = at + 2 * struct.unpack_from("<I", data, off + 12)[0]
    while at < end:
        unit = struct.unpack_from("<H", data, at)[0]
        op = unit & 255
        width = _INSN_WIDTH[op]
        if op == 0 and unit:
            n = struct.unpack_from("<H", data, at + 2)[0]
            if unit == 0x100:
                width = 4 + 2 * n
            elif unit == 0x200:
                width = 2 + 4 * n
            elif unit == 0x300:
                width = 4 + (n * struct.unpack_from("<I", data, at + 4)[0] + 1) // 2
            else:
                raise ValueError("알 수 없는 DEX 데이터 블록")
        if width <= 0 or at + 2 * width > end:
            raise ValueError("잘못된 DEX 명령 길이")
        if op in (0x1a, 0x1b):
            fmt = "<H" if op == 0x1a else "<I"
            yield image.strings[struct.unpack_from(fmt, data, at + 2)[0]], at + 2, fmt
        at += width * 2


def phone_member_names(layout):
    if layout == 39:
        return {old: old for old in MEMBERS}
    names = {old: row[0] for old, row in MEMBERS.items()}
    if layout == 140:
        names["xy"] = "xx"
    elif layout == CVEV_V040:
        # CVEV는 서비스가 V039 계열이고 BTCM, 핸들러 소유자와 상태 조회가 NEEV V040 계열이다.
        names.update({old: old for old, (_, owner, _) in MEMBERS.items() if owner == SERVICE})
    elif layout == 139:
        names.update(xy="xw", Gv="Gv", iU="iU", jN="jN", jO="jO", jP="jP")
    elif layout != 40:
        raise ValueError(f"미등록 PhoneProjection 프로필 {layout}")
    return names


def verify_phone(data: bytes, layout=40) -> int:
    image = DexImage(data, verify_header=True)
    helper = image.classes["Lkr/danpung/usbexisting/DanpungPendingSwitch;"]
    table = {s for s, _, _ in _strings(image, helper.methods["<clinit>", "()V"])}
    if ("ppName", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;") not in helper.methods:
        raise ValueError("PhoneProjection 심볼 선택기 누락")
    if not set(MEMBERS).union(row[0] for row in MEMBERS.values()).union(("xx", "xw")) <= table:
        raise ValueError("PhoneProjection 펌웨어별 심볼 테이블 불완전")
    names = phone_member_names(layout)
    verify_status_readers(image, names)
    if not {"@" + role for role in PHONE_ROLE_KEYS} <= table or not STATUS_KEYS.keys() <= table:
        raise ValueError("PhoneProjection 역할 연결 슬롯 또는 직접 읽기 필드 누락")
    for old, (_, owner, typ) in MEMBERS.items():
        name = names[old]
        cls = image.classes[owner]
        member = (cls.methods if typ.startswith("(") else cls.fields)[name, typ]
        if member.access_flags & 8 or (typ.startswith("(") and not member.access_flags & 1):
            raise ValueError(f"접근할 수 없는 V040 대상 {owner} {name}")
    service_methods = image.classes[SERVICE].methods
    if names["dg"] == "dg":
        if service_methods["dg", "()V"].access_flags & 9 != 1:
            raise ValueError("PhoneProjection public 인스턴스 dg()V 선언 불일치")
    elif ("dg", "()V") in service_methods or service_methods["dg", "()Z"].access_flags & 15 != 2:
        raise ValueError("V040의 private 인스턴스 dg()Z 선언 불일치")
    signature = ("Lkr/danpung/usbexisting/DanpungPendingSwitch;", "ppName",
                 "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;")
    desc = "(Ljava/lang/ClassLoader;)I"
    selector = (signature[0], "ppPlan", desc)
    classifier = helper.methods.get(selector[1:])
    if classifier is None:
        raise ValueError("PhoneProjection 선언 수집기 누락")
    def role_calls(key):
        method = helper.methods.get(key)
        if method is None:
            raise ValueError(f"PhoneProjection 메서드 누락 {key}")
        return [ref for _, _, ref in _iter_method_ops(image, method.code_off)[1]]
    for key in (("ppLayoutOf", desc), ("ppLayout", "(Ljava/lang/Object;)I"),
                ("ppEvidence", "(Ljava/lang/ClassLoader;I)I")):
        if role_calls(key).count(selector) != 1:
            raise ValueError(f"PhoneProjection 선언 수집기 연결 오류 {key}")
    policy = ("Lkr/danpung/usbexisting/WirelessPolicy;", "decide", "(IIIIIJJ)I")
    if role_calls(selector[1:]).count(policy) != 1 or role_calls(("column", "(I)I")).count(policy) != 1:
        raise ValueError("PhoneProjection 역할 판정 또는 읽기 열의 네이티브 연결 오류")
    offsets = [offset for value, offset, _ in _strings(image, classifier) if value == "dg"]
    if len(offsets) != 1:
        raise ValueError(f"PhoneProjection dg() 선언 조회 개수 오류 {len(offsets)}")
    dg_pc = offsets[0]
    # _strings counts bytes from the start of the DEX to the string operand;
    # Dalvik instruction PCs count 16-bit words from the first instruction.
    dg_pc = (dg_pc - classifier.code_off - 18) // 2
    calls_after_dg = [ref for pc, _, ref in _iter_method_ops(image, classifier.code_off)[1] if pc > dg_pc]
    if not {
        ("Ljava/lang/reflect/Method;", "getReturnType", "()Ljava/lang/Class;"),
        ("Ljava/lang/reflect/Method;", "getModifiers", "()I"),
        ("Ljava/lang/reflect/Modifier;", "isPublic", "(I)Z"),
        ("Ljava/lang/reflect/Modifier;", "isStatic", "(I)Z"),
    } <= set(calls_after_dg):
        raise ValueError("public 인스턴스 dg()V와 private dg()Z의 선택 분기 누락")
    if calls_after_dg.count((signature[0], "ppMatches", "(Ljava/lang/ClassLoader;I)Z")) != 5:
        raise ValueError("PhoneProjection 다섯 가지 선언 조합의 선택 분기 누락")
    getter = (signature[0], "ppInt", "(Ljava/lang/Object;Ljava/lang/String;)I")
    code = helper.methods[getter[1:]].code_off
    calls = [ref[:2] for _, _, ref in _iter_method_ops(image, code)[1]]
    invoke = ("Ljava/lang/reflect/Method;", "invoke")
    if calls.count(invoke) != 1 or not {
        ("Ljava/lang/Class;", "getDeclaredMethod"),
        ("Ljava/lang/reflect/Method;", "getReturnType"),
        ("Ljava/lang/reflect/Method;", "getModifiers"),
        ("Ljava/lang/reflect/Modifier;", "isPublic"),
        ("Ljava/lang/reflect/Modifier;", "isStatic"),
    } <= set(calls[:calls.index(invoke)]):
        raise ValueError("PhoneProjection 정수 조회의 호출 전 선언 검사 누락")
    owner = signature[0]
    field = (owner, "member", "(Ljava/lang/Object;I)Ljava/lang/Object;")
    scalar = (owner, "statusValue", "(Ljava/lang/Object;I)I")
    for read, expected in ((scalar, ("getInt", "(Ljava/lang/Object;)I")),
                           (field, ("get", "(Ljava/lang/Object;)Ljava/lang/Object;"))):
        calls = [ref for _, _, ref in _iter_method_ops(image, helper.methods[read[1:]].code_off)[1]]
        if calls != [(owner, "ppField", "(Ljava/lang/Object;I)Ljava/lang/reflect/Field;"),
                     ("Ljava/lang/reflect/Field;", *expected)]:
            raise ValueError(f"PhoneProjection 필드 직접 읽기 불일치 {read[1]}")
    # Three framework WLDeviceInfo calls remain separate from the private
    # status record. No current/requested device read may invoke an alias.
    for suffix, objects, values, framework in (("ReflectProbe", 3, 3, 0), ("ReflectRuntime", 5, 5, 3)):
        cls = image.classes[owner[:-1] + "$" + suffix + ";"]
        refs = [ref for method in cls.methods.values() if method.code_off
                for _, _, ref in _iter_method_ops(image, method.code_off)[1]]
        if (signature in refs or refs.count(field) != objects or refs.count(scalar) != values
                or refs.count(getter) != framework):
            raise ValueError(f"PhoneProjection 역할별 읽기 위치 불일치 {suffix}")
    resolver = image.classes["Lkr/danpung/usbexisting/DanpungExistingAp;"].methods[
        "ppResumeName", "(Ljava/lang/Object;)Ljava/lang/String;"]
    if not {"dg", "ppName"} <= {s for s, _, _ in _strings(image, resolver)}:
        raise ValueError("PhoneProjection 재개 메서드 선택기 누락")
    return len(MEMBERS)


NAVI_OLD = "com.mnsoft.navi.b.i"
NAVI_NEW = "com.mnsoft.navi.util.NaviConfig"


def verify_navi(data: bytes) -> int:
    image = DexImage(data, verify_header=True)
    config = image.classes["L" + NAVI_NEW.replace(".", "/") + ";"]
    route = config.methods["projectionRoute", "()Z"]
    if not config.access_flags & 1 or route.access_flags & 9 != 9:
        raise ValueError("내비 경로 확인 메서드에 접근할 수 없습니다.")
    lane = image.classes["Lkr/danpung/DanpungLane;"]
    signature = ("naviProjectionRoute", "()Ljava/lang/reflect/Method;")
    literals = [value for value, _, _ in _strings(image, lane.methods[signature])]
    if not {NAVI_OLD, NAVI_NEW, "projectionRoute"} <= set(literals):
        raise ValueError("내비 경로 소유자 폴백 누락")
    for cls, method in (("DanpungLane", "proj"), ("DanpungStandard", "projection")):
        caller = image.classes["Lkr/danpung/" + cls + ";"].methods[method, "()Z"]
        _, calls = _iter_method_ops(image, caller.code_off)
        if ("Lkr/danpung/DanpungLane;", *signature) not in [ref for _, _, ref in calls]:
            raise ValueError(f"내비 소유자 조회 누락 {cls}.{method}")
    return 2
