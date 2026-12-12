"""아이오닉 5 V040 PhoneProjection·Navi의 단풍 리플렉션 대상 선언과 런타임 이름 선택기를 검사한다."""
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
    for old, (_, owner, typ) in MEMBERS.items():
        name = names[old]
        cls = image.classes[owner]
        member = (cls.methods if typ.startswith("(") else cls.fields)[name, typ]
        if member.access_flags & 8 or (typ.startswith("(") and not member.access_flags & 1):
            raise ValueError(f"접근할 수 없는 V040 대상 {owner} {name}")
    service_methods = image.classes[SERVICE].methods
    if layout == 39:
        if service_methods["dg", "()V"].access_flags & 9 != 1:
            raise ValueError("V039 public 인스턴스 dg()V 선언 불일치")
    elif ("dg", "()V") in service_methods or service_methods["dg", "()Z"].access_flags & 15 != 2:
        raise ValueError("V040의 private 인스턴스 dg()Z 선언 불일치")
    signature = ("Lkr/danpung/usbexisting/DanpungPendingSwitch;", "ppName",
                 "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;")
    classifier = helper.methods["ppLayoutOf", "(Ljava/lang/ClassLoader;)I"]
    dg_pc, = [offset for value, offset, _ in _strings(image, classifier) if value == "dg"]
    # _strings counts bytes from the start of the DEX to the string operand;
    # Dalvik instruction PCs count 16-bit words from the first instruction.
    dg_pc = (dg_pc - classifier.code_off - 18) // 2
    calls_after_dg = {ref for pc, _, ref in _iter_method_ops(image, classifier.code_off)[1] if pc > dg_pc}
    if not {
        ("Ljava/lang/reflect/Method;", "getReturnType", "()Ljava/lang/Class;"),
        ("Ljava/lang/reflect/Method;", "getModifiers", "()I"),
        ("Ljava/lang/reflect/Modifier;", "isPublic", "(I)Z"),
        ("Ljava/lang/reflect/Modifier;", "isStatic", "(I)Z"),
    } <= calls_after_dg:
        raise ValueError("V039 public 인스턴스 dg()V와 V040 private dg()Z의 선택 분기 누락")
    for suffix, expected in (("ReflectProbe", 8), ("ReflectRuntime", 10)):
        cls = image.classes[signature[0][:-1] + "$" + suffix + ";"]
        count = sum(ref == signature for method in cls.methods.values() if method.code_off
                    for _, _, ref in _iter_method_ops(image, method.code_off)[1])
        if count != expected:
            raise ValueError(f"PhoneProjection 선택기 사용 위치 불일치 {suffix}: {count}")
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
