#!/usr/bin/env python3
"""DEX035 바이트코드 추이 폐포(transitive closure)로 앱별 단풍 주입 클래스를 부분집합화한다.

각 앱의 **마지막 DEX 조립 단계**(Navi=Stage 7 `lanes`, GPM·DiPO·Iap2·PP=Stage 8 `usbwifi-existing`,
BtSettings=Stage 5 `delete`)에서 한 번만 적용한다. 앞 단계(owner/lanes)에서 넣은 도우미를 뒤 단계 훅이
쓰는 경우가 있으므로 중간 단계에서는 가지치기하지 않는다.

모델:
  defined   = 조립한 전체 후보 DEX의 class_def 집합
  baseline  = 단풍 파이프라인 입력(순정 또는 상위 기반 DEX)에 이미 있던 클래스. 100% 보존한다.
  injected  = defined - baseline (단풍 단계가 추가한 클래스)
  R_app     = baseline ∪ JNI(DPJNI01) 브리지 ∪ 트리 밖 검증기 계약 클래스
  retained  = lfp(X = R_app ∪ edges(X)) ∩ injected,   pruned = injected - retained
  STATIC_HELPERS 목록에 있는 주입 final 클래스의 정적 본문은 별도 노드다. 일반 호출·범위 호출과
  주석의 method_id는 해당 오버로드까지, 리플렉션의 문자열 상수는 같은 이름 전체까지 따라간다.

간선 edges(C)는 컴파일된 DEX 바이트에서만 계산한다(정규식 목록으로 smali를 고르지 않는다).
  - class_def: super_desc, interfaces
  - field_def: type_desc / method_def: proto 매개변수·반환형(ACC_NATIVE·ACC_ABSTRACT 포함)
  - code_item 명령: 필드(0x52..0x6D) owner·type, 호출(0x6E..0x72, 0x74..0x78) owner·proto 전체,
    타입(0x1C, 0x1F, 0x20, 0x22, 0x23, 0x24, 0x25), try/catch 핸들러 타입
  - const-string(0x1A)/const-string/jumbo(0x1B), static_values, 주석 문자열의 클래스 이름
    (`a.b.C`, `a/b/C`, `La/b/C;`): `Class.forName`·`loadClass` 리플렉션 대상을 보수적으로 따른다.
  - 클래스·필드·메서드·매개변수 주석(annotations_directory_item)의 type/field/method/enum/array/중첩 주석 값
    (EnclosingClass, EnclosingMethod, Signature, Throws 등). 단, `dalvik/annotation/MemberClasses`(외부→내부)는
    Dalvik이 링크·검증 때 읽지 않고 `Class.getDeclaredClasses()`만 쓰므로 간선이 아니며, 가지친 내부 클래스를
    가리키는 항목은 최종 조립 전에 smali에서 제거한다(`apply_plan_to_smali`).
배열 차원 `[`는 벗기고 원시형은 무시한다. 배열 원소형·체크캐스트 대상까지 모두 따라가므로 과대 근사(sound)다.

리플렉션 예외(`SOFT_REFLECTION_EDGES`)는 문자열로만 이름을 찾고 `catch (Throwable)`로 부재를 허용하는
감사된 조회 한 쌍에만 적용한다. 이 목록 밖의 문자열 간선은 언제나 따라간다.

`verify_closure_soundness()`는 가지친 최종 DEX에서 (1) class_def가 정확히 retained ∪ baseline이고,
(2) type_ids 표에 가지친 디스크립터가 0개이며, (3) 남은 모든 클래스의 모든 간선(문자열 포함)이 가지친
클래스를 가리키지 않음(감사된 SOFT 예외만 허용)을 증명한다.

GPL-3.0-or-later.
"""
from __future__ import annotations

from collections import deque
from dataclasses import dataclass, field
from pathlib import Path
import re
import struct
import sys

CHAIN_DIR = Path(__file__).resolve().parent
if str(CHAIN_DIR) not in sys.path:
    sys.path.insert(0, str(CHAIN_DIR))

import dalvik_verify as dv  # noqa: E402

MEMBER_CLASSES = "Ldalvik/annotation/MemberClasses;"

# libD*.so `DPJNI01` RegisterNatives 표가 FindClass하는 브리지 클래스. 네이티브가 이름으로 찾으므로 바이트코드
# 간선이 없어도 반드시 남긴다. 키 집합은 dalvik_verify.JNI_DSOS_BY_APP과 같아야 한다(test_dex_closure 대조).
WIRELESS = "Lkr/danpung/usbexisting/WirelessPolicy;"
JNI_ROOTS: dict[str, tuple[str, ...]] = {
    "PhoneProjection": (WIRELESS,),
    "HKMC_GPM": ("Lkr/danpung/dnative/DLanesBridge;", "Lkr/danpung/dnative/DLanesCodec;",
                 "Lkr/danpung/dnative/DAaBridge;", WIRELESS),
    "HKMC_DiPO": ("Lkr/danpung/dnative/DLanesBridge;", "Lkr/danpung/dnative/DLanesCodec;",
                  "Lkr/danpung/dnative/DCarPlayBridge;", WIRELESS),
    "HKMC_Navi_ExSL": ("Lkr/danpung/dnative/DLanesBridge;", "Lkr/danpung/dnative/DLanesCodec;"),
    # iAP2는 수신한 차선 정보를 중계한다. 최종 프레임 인코딩은 DiPO에서만 수행한다.
    "Iap2ServerApp": ("Lkr/danpung/dnative/DIap2Bridge;", WIRELESS),
}

# 0.9.7-r3: LEGACY_JAVA 공조 경로와 DCC4 추상 소켓 폴백을 제거했다. 공조는 D-네이티브 단일 경로이며 레일이
# 닫히면 순정 CarPlay로 fail-closed한다. 휴면 Java 엔진을 강제 보존하던 근이 없으므로 도달하지 않는 공조
# 클래스는 일반 폐포 규칙대로 가지친다.

# 이식기가 이름으로 요구하는 클래스(트리 밖 계약).
#  - tools/port_neev040_apps.py HELPERS: V040 DiPO의 CarPlay 리플렉션 이름 재작성 대상.
#  - tools/port_neev040_apps.py audit(): V040 DiPO 공조 브리지·소유자.
#  - tools/port_neev040_reflection.py verify_phone/verify_navi.
_V040_HELPERS = tuple(f"Lkr/danpung/{n};" for n in (
    "DanpungCpStandard", "DanpungCpStandard$GuardedManeuver", "DanpungCpTurn", "DanpungCpLaneSet",
    "DanpungJunction"))

# The two submitters refer directly to the bridge of their own process.
# Select the entire compiler-generated family, never a similarly prefixed helper.
_PROCESS = {
    **{d.partition("$")[0].removesuffix(";") + ";": "HKMC_DiPO" for d in _V040_HELPERS},
    "Lkr/danpung/DanpungNavBridge;": "HKMC_GPM",
    "Lkr/danpung/DanpungRoutePolicy;": "HKMC_GPM",
    "Lkr/danpung/DanpungRouteFilter;": "HKMC_GPM",
    "Lkr/danpung/DanpungAaRoute;": "HKMC_GPM",
    "Lkr/danpung/DanpungArrival;": "HKMC_GPM",
    "Lkr/danpung/dnative/DAaBridge;": "HKMC_GPM",
    "Lkr/danpung/dnative/DCarPlayBridge;": "HKMC_DiPO",
    "Lkr/danpung/dnative/DIap2Bridge;": "Iap2ServerApp",
}


def helper_process(desc: str) -> str | None:
    return _PROCESS.get(desc.partition("$")[0].removesuffix(";") + ";")


CONTRACT_ROOTS: dict[str, tuple[str, ...]] = {
    "HKMC_DiPO": _V040_HELPERS + (
        # DipoBinderPort is a JVM fixture. On the vehicle the separate DClimateBinder.jar owns DCB1.
        "Lkr/danpung/cpc/ClimateAuthority;",
        "Lkr/danpung/cpc/DCoreClimateClient;", "Lkr/danpung/dnative/DCarPlayBridge;",
        "Lcom/ev6/cpwl/DanpungProjectionOwner;", "Lcom/ev6/cpwl/DanpungProjectionOwner$AutoCarPlayReflect;"),
    "PhoneProjection": (
        "Lkr/danpung/usbexisting/DanpungPendingSwitch;",
        "Lkr/danpung/usbexisting/DanpungPendingSwitch$ReflectProbe;",
        "Lkr/danpung/usbexisting/DanpungPendingSwitch$ReflectRuntime;",
        "Lkr/danpung/usbexisting/DanpungExistingAp;"),
    "HKMC_Navi_ExSL": ("Lkr/danpung/DanpungLane;", "Lkr/danpung/DanpungStandard;"),
}

FROZEN_APPS: dict[str, str] = {}

# 외부 호출·동적 이름 조합을 쓰지 않는 단풍 정적 도우미에만 적용한다. OEM, 상류, JNI,
# 인터페이스·인스턴스 디스패치, 생성자와 클래스 초기화는 기존 클래스 단위 보존 정책을 따른다.
# 호출부가 없는 다른 앱의 기능이라도 이름 문자열, 시험 진입점, 펌웨어 이식 계약이 있으면 보존한다.
_AP = "Lkr/danpung/usbexisting/DanpungExistingAp;"
_SHARED = frozenset(f"Lkr/danpung/Danpung{suffix};" for suffix in (
    "AaLink", "Guide", "Junction", "JunctionLog", "Lane", "MainOwner", "MediaPopup", "PhoneFrame",
    "Resend", "Standard", "StockCluster", "TrapBar", "Turn",
))
_CP = frozenset(("Lkr/danpung/DanpungCpRoute;", "Lkr/danpung/DanpungCpInput;"))
STATIC_HELPERS = {
    "HKMC_GPM": _SHARED | {_AP},
    "HKMC_DiPO": _SHARED | _CP | {_AP},
    "HKMC_Navi_ExSL": _SHARED,
    "PhoneProjection": frozenset((_AP,)),
    "Iap2ServerApp": _CP | {_AP},
}

# 이식·복원 검증이 이름으로 찾는 함수는 오버로드까지 유지한다.
# F05는 무선 경합이 가능한 세 앱 각각에서 잠금 안의 상태 재확인과 후속 통지를 검사한다.
# F03은 CpRoute를 싣는 모든 사본에서 거리 검증과 리소스 상수 범위를 검사한다.
_AP_RACE = frozenset(("ppTurnOn", "iap2Send", "dipoOwn", "snapshotBinding"))
_DISPLAY_CHECK = frozenset(("hasConsistentDisplay", "hasFreshDisplayDistance"))
_REQUIRED_NAMES = {
    "HKMC_DiPO": _AP_RACE | _DISPLAY_CHECK,
    "Iap2ServerApp": _AP_RACE | _DISPLAY_CHECK | {"tryOfferIap12"},
    "PhoneProjection": _AP_RACE | {"ppResumeName"},
    "HKMC_Navi_ExSL": frozenset(("naviProjectionRoute", "proj", "projection")),
}
MethodKey = tuple[str, str, str]  # owner, name, proto


# 감사된 리플렉션 예외: (참조 클래스, 대상 클래스) -> (근거, 대상 부재를 허용하는 앱). 대상은 이름 문자열로만 찾고
# ClassNotFoundException이면 대상의 "한 번도 공급되지 않은 상태" 응답으로 동작한다. 허용 목록 밖의 앱에서는 일반
# 간선처럼 따라가므로 대상이 반드시 남는다(GPM의 AA 파서, PhoneProjection의 전환 상태 기계).
SOFT_REFLECTION_EDGES: dict[tuple[str, str], tuple[str, frozenset[str]]] = {
    ("Lkr/danpung/usbexisting/DanpungExistingAp;", "Lkr/danpung/usbexisting/DanpungPendingSwitch;"): (
        "role==2(PhoneProjection) 전용 ppDevices/ppResumeName: 부재 시 수신기 없음·V039 이름 dg",
        frozenset({"HKMC_GPM", "HKMC_DiPO", "Iap2ServerApp"})),
    ("Lkr/danpung/DanpungAaLink;", "Lkr/danpung/DanpungNavBridge;"): (
        "AA 파서는 HKMC_GPM 훅만 공급: 부재 시 DanpungNavBridge의 미공급 상태 응답",
        frozenset({"HKMC_Navi_ExSL", "HKMC_DiPO"})),
}


def _soft_pairs(app: str | None, soft_edges) -> frozenset[tuple[str, str]]:
    """이 앱에서 따라가지 않아도 되는(대상 부재를 허용하는) 문자열 간선 쌍."""
    table = SOFT_REFLECTION_EDGES if soft_edges is None else soft_edges
    return frozenset(pair for pair, (_why, apps) in table.items() if app in apps)

_DESC_TOKEN = re.compile(r"L[A-Za-z0-9_$/\-]+;")
_BINARY_NAME = re.compile(r"[A-Za-z_$][A-Za-z0-9_$\-]*(?:[./][A-Za-z_$][A-Za-z0-9_$\-]*)+")


class ClosureError(RuntimeError):
    """부분집합 계획·적용·건전성 증명 실패."""


def _element(desc: str) -> str | None:
    """배열 차원을 벗긴 참조형 디스크립터(원시형은 None)."""
    d = desc.lstrip("[")
    return d if d.startswith("L") and d.endswith(";") else None


def string_class_names(value: str) -> set[str]:
    """문자열 상수에 들어 있는 클래스 이름 후보(`La/b/C;` 토큰, 또는 문자열 전체가 `a.b.C`/`a/b/C`)."""
    found = set(_DESC_TOKEN.findall(value))
    if _BINARY_NAME.fullmatch(value):
        found.add("L" + value.replace(".", "/") + ";")
    return found


@dataclass
class ClassRefs:
    hard: set[str] = field(default_factory=set)
    strings: set[str] = field(default_factory=set)
    member_classes: set[str] = field(default_factory=set)
    methods: set[MethodKey] = field(default_factory=set)


class _Reader:
    """DexImage가 버리는 class_def 주석·정적 값 오프셋과 encoded_value를 읽는다."""

    def __init__(self, img: dv.DexImage):
        self.img = img
        data = img.data
        class_cnt, class_off = struct.unpack_from("<II", data, 96)
        self.defs: dict[str, tuple[int, int]] = {}
        for i in range(class_cnt):
            cls_idx, _af, _sup, _if, _src, ann_off, _cd, static_off = struct.unpack_from("<8I", data, class_off + 32 * i)
            self.defs[img.types[cls_idx]] = (ann_off, static_off)

    def _u(self, pos: int, size: int) -> int:
        return int.from_bytes(self.img.data[pos:pos + size], "little")

    def value(self, pos: int, refs: ClassRefs, *, member: bool = False) -> int:
        img = self.img
        head = img.data[pos]
        pos += 1
        vt, arg = head & 0x1F, head >> 5
        size = arg + 1
        if vt in (0x00, 0x02, 0x03, 0x04, 0x06, 0x10, 0x11):
            return pos + size
        if vt == 0x17:
            refs.strings.add(img.strings[self._u(pos, size)])
            return pos + size
        if vt == 0x18:
            t = _element(img.types[self._u(pos, size)])
            if t:
                (refs.member_classes if member else refs.hard).add(t)
            return pos + size
        if vt in (0x19, 0x1B):
            owner, _name, ftype = img.field_ids[self._u(pos, size)]
            refs.hard.update(x for x in (_element(owner), _element(ftype)) if x)
            return pos + size
        if vt == 0x1A:
            owner, name, proto = img.method_ids[self._u(pos, size)]
            refs.methods.add((owner, name, proto))
            refs.hard.update(x for x in (_element(owner), *map(_element, img.proto_types[proto])) if x)
            return pos + size
        if vt == 0x1C:
            count, pos = dv._read_uleb128(img.data, pos)
            for _ in range(count):
                pos = self.value(pos, refs, member=member)
            return pos
        if vt == 0x1D:
            return self.annotation(pos, refs)
        if vt in (0x1E, 0x1F):
            return pos
        raise ClosureError(f"{img.source}: unsupported encoded_value type 0x{vt:02x} at {pos - 1}")

    def annotation(self, pos: int, refs: ClassRefs) -> int:
        img = self.img
        type_idx, pos = dv._read_uleb128(img.data, pos)
        atype = img.types[type_idx]
        if _element(atype):
            refs.hard.add(atype)
        count, pos = dv._read_uleb128(img.data, pos)
        for _ in range(count):
            _name, pos = dv._read_uleb128(img.data, pos)
            pos = self.value(pos, refs, member=atype == MEMBER_CLASSES)
        return pos

    def annotation_set(self, off: int, refs: ClassRefs) -> None:
        if not off:
            return
        data = self.img.data
        count = struct.unpack_from("<I", data, off)[0]
        for i in range(count):
            item = struct.unpack_from("<I", data, off + 4 + 4 * i)[0]
            self.annotation(item + 1, refs)  # visibility u1

    def annotations(self, ann_off: int, refs: ClassRefs) -> None:
        if not ann_off:
            return
        data = self.img.data
        class_set, fields_n, methods_n, params_n = struct.unpack_from("<4I", data, ann_off)
        self.annotation_set(class_set, refs)
        pos = ann_off + 16
        for _ in range(fields_n + methods_n):
            _idx, set_off = struct.unpack_from("<II", data, pos)
            self.annotation_set(set_off, refs)
            pos += 8
        for _ in range(params_n):
            _idx, list_off = struct.unpack_from("<II", data, pos)
            pos += 8
            n = struct.unpack_from("<I", data, list_off)[0]
            for j in range(n):
                self.annotation_set(struct.unpack_from("<I", data, list_off + 4 + 4 * j)[0], refs)

    def code(self, code_off: int, refs: ClassRefs) -> None:
        img = self.img
        data = img.data
        insns_size = struct.unpack_from("<I", data, code_off + 12)[0]
        base = code_off + 16
        pc = 0
        while pc < insns_size:
            unit = struct.unpack_from("<H", data, base + 2 * pc)[0]
            op = unit & 0xFF
            if op == 0x00 and unit != 0x0000:
                count = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                if unit == 0x0100:
                    pc += count * 2 + 4
                elif unit == 0x0200:
                    pc += count * 4 + 2
                elif unit == 0x0300:
                    width = count
                    size = struct.unpack_from("<I", data, base + 2 * (pc + 2))[0]
                    pc += (size * width + 1) // 2 + 4
                else:
                    raise ClosureError(f"{img.source}: unknown pseudo-opcode 0x{unit:04x} at pc={pc}")
                continue
            width = dv._INSN_WIDTH[op]
            if width == 0:
                raise ClosureError(f"{img.source}: invalid/unhandled opcode 0x{op:02x} at pc={pc}")
            arg = base + 2 * (pc + 1)
            if op in dv.TYPE_OPS:
                t = _element(img.types[struct.unpack_from("<H", data, arg)[0]])
                if t:
                    refs.hard.add(t)
            elif 0x52 <= op <= 0x6D:
                owner, _name, ftype = img.field_ids[struct.unpack_from("<H", data, arg)[0]]
                refs.hard.update(x for x in (_element(owner), _element(ftype)) if x)
            elif op in dv.INVOKE_OP_KIND:
                owner, name, proto = img.method_ids[struct.unpack_from("<H", data, arg)[0]]
                refs.methods.add((owner, name, proto))
                refs.hard.update(x for x in (_element(owner), *map(_element, img.proto_types[proto])) if x)
            elif op == 0x1A:
                refs.strings.add(img.strings[struct.unpack_from("<H", data, arg)[0]])
            elif op == 0x1B:
                refs.strings.add(img.strings[struct.unpack_from("<I", data, arg)[0]])
            pc += width
        if pc != insns_size:
            raise ClosureError(f"{img.source}: bytecode decode overran insns_size ({pc} != {insns_size})")
        for _pc, _kind, t in dv._catch_types(img, code_off, insns_size):
            t = _element(t)
            if t:
                refs.hard.add(t)


def class_refs(img: dv.DexImage, desc: str, reader: _Reader | None = None, *,
               deferred: dict[MethodKey, ClassRefs] | None = None) -> ClassRefs:
    """클래스 하나가 DEX035 바이트에서 참조하는 모든 디스크립터(문자열·MemberClasses 분리)."""
    reader = reader or _Reader(img)
    cdef = img.classes[desc]
    refs = ClassRefs()
    refs.hard.update(x for x in (cdef.super_desc and _element(cdef.super_desc),
                                 *map(_element, cdef.interfaces)) if x)
    for f in cdef.fields.values():
        t = _element(f.type_desc)
        if t:
            refs.hard.add(t)
    for m in cdef.methods.values():
        body = refs
        if (deferred is not None and m.is_direct and m.code_off and m.access_flags & dv.ACC_STATIC
                and not m.access_flags & (dv.ACC_NATIVE | dv.ACC_ABSTRACT) and not m.name.startswith("<")):
            body = deferred[desc, m.name, m.proto_desc] = ClassRefs()
        body.hard.update(x for x in map(_element, img.proto_types[m.proto_desc]) if x)
        if m.code_off:
            reader.code(m.code_off, body)
    ann_off, static_off = reader.defs[desc]
    reader.annotations(ann_off, refs)
    if static_off:
        count, pos = dv._read_uleb128(img.data, static_off)
        for _ in range(count):
            pos = reader.value(pos, refs)
    refs.hard.discard(desc)
    return refs


def _reference_graph(img: dv.DexImage, app: str | None, injected: frozenset[str]):
    """감사된 정적 본문만 분리한다. 메타데이터와 나머지 메서드는 클래스가 도달하면 모두 도달한다."""
    reader = _Reader(img)
    eligible = STATIC_HELPERS.get(app, frozenset()) & injected
    eligible = eligible.difference(JNI_ROOTS.get(app, ()))
    if app in FROZEN_APPS:
        eligible = frozenset()
    classes: dict[str, ClassRefs] = {}
    bodies: dict[MethodKey, ClassRefs] = {}
    for desc, cls in img.classes.items():
        split = (desc in eligible and cls.access_flags & dv.ACC_FINAL
                 and not cls.access_flags & (dv.ACC_ABSTRACT | dv.ACC_INTERFACE)
                 and not any(m.access_flags & dv.ACC_NATIVE for m in cls.methods.values()))
        classes[desc] = class_refs(img, desc, reader, deferred=bodies if split else None)
    if bodies:
        # 보수적으로 미도달 코드, static_values와 annotation의 문자열까지 포함한다.
        names = set(_REQUIRED_NAMES.get(app, ()))
        for table in (classes, bodies):
            for refs in table.values():
                names.update(refs.strings)
        for key in bodies:
            desc, name, _ = key
            if name in names or name.endswith("ForTest"):
                classes[desc].methods.add(key)
    return classes, bodies


def _string_targets(refs: ClassRefs, defined) -> set[str]:
    out: set[str] = set()
    for s in refs.strings:
        out.update(d for d in string_class_names(s) if d in defined)
    return out


def app_roots(app: str | None) -> dict[str, str]:
    """앱별 필수 근(JNI·트리 밖 계약). 반드시 DEX에 정의되어 있어야 한다."""
    roots: dict[str, str] = {}
    for table, why in ((CONTRACT_ROOTS, "contract"), (JNI_ROOTS, "jni")):
        for desc in table.get(app, ()):
            roots[desc] = why
    return roots


@dataclass
class ClosurePlan:
    app: str
    defined: frozenset[str]
    baseline: frozenset[str]
    injected: frozenset[str]
    roots: dict[str, str]
    retained: frozenset[str]
    pruned: frozenset[str]
    witness: dict[str, str]
    soft_dangling: tuple[tuple[str, str], ...]
    stale_members: dict[str, tuple[str, ...]]
    pruned_methods: tuple[MethodKey, ...] = ()

    def summary(self) -> dict:
        return {
            "defined": len(self.defined),
            "baseline": len(self.baseline),
            "injected": len(self.injected),
            "retained": len(self.retained),
            "pruned": len(self.pruned),
            "pruned_classes": sorted(self.pruned),
            "pruned_methods": [f"{d}->{n}{p}" for d, n, p in self.pruned_methods],
            "root_reasons": {why: sum(1 for d, w in self.roots.items() if w == why and d in self.injected)
                             for why in sorted(set(self.roots.values()))},
            "soft_reflection_dangling": [list(p) for p in self.soft_dangling],
            "member_classes_stripped": {k: list(v) for k, v in sorted(self.stale_members.items())},
        }


def plan_closure(
    img: dv.DexImage,
    baseline,
    *,
    app: str | None = None,
    extra_roots=(),
    soft_edges: dict[tuple[str, str], tuple[str, frozenset[str]]] | None = None,
) -> ClosurePlan:
    """baseline·필수 근에서 출발한 최소 고정점을 구하고 가지칠 주입 클래스를 정한다."""
    soft = _soft_pairs(app, soft_edges)
    defined = frozenset(img.classes)
    baseline = frozenset(baseline)
    missing_base = sorted(baseline - defined)
    if missing_base:
        raise ClosureError(f"{app}: baseline classes missing from candidate DEX: {missing_base[:5]}")
    injected = defined - baseline
    roots = {d: "baseline" for d in baseline}
    required = app_roots(app)
    for d in extra_roots:
        required.setdefault(d, "extra")
    if app in FROZEN_APPS:
        for d in injected:
            required.setdefault(d, "frozen")
    absent = sorted(d for d in required if d not in defined)
    if absent:
        raise ClosureError(f"{app}: mandatory closure roots missing from candidate DEX: {absent}")
    for d, why in required.items():
        roots.setdefault(d, why)

    cache, bodies = _reference_graph(img, app, injected)
    reached = set(roots)
    witness: dict[str, str] = {}
    soft_dangling: set[tuple[str, str]] = set()
    queue = deque((d, cache[d]) for d in sorted(roots))
    while queue:
        cur, refs = queue.popleft()
        for key in sorted(refs.methods):
            if key in bodies:
                queue.append((key[0], bodies.pop(key)))
        targets = {t for t in refs.hard if t in defined}
        for t in _string_targets(refs, defined):
            if (cur, t) in soft:
                soft_dangling.add((cur, t))
            else:
                targets.add(t)
        for t in sorted(targets):
            if t not in reached:
                reached.add(t)
                witness[t] = cur
                queue.append((t, cache[t]))
    retained = frozenset(injected & reached)
    pruned = frozenset(injected - reached)
    stale: dict[str, tuple[str, ...]] = {}
    for d in sorted(reached):
        members = cache[d].member_classes & pruned
        if members:
            if d in baseline:
                raise ClosureError(f"{app}: baseline class {d} lists pruned member classes {sorted(members)}")
            stale[d] = tuple(sorted(members))
    return ClosurePlan(
        app=app or "", defined=defined, baseline=baseline, injected=frozenset(injected), roots=roots,
        retained=retained, pruned=pruned, witness=witness,
        pruned_methods=tuple(sorted(key for key in bodies if key[0] in retained)),
        soft_dangling=tuple(sorted(p for p in soft_dangling if p[1] in pruned)), stale_members=stale,
    )


def smali_rel(desc: str) -> str:
    return desc[1:-1] + ".smali"


_MEMBER_BLOCK = re.compile(
    r"^\.annotation system Ldalvik/annotation/MemberClasses;\n"
    r"    value = \{\n((?:        L[^\n]*;,?\n)+)    \}\n\.end annotation\n\n?",
    re.M,
)


def strip_member_classes(text: str, pruned) -> str:
    """MemberClasses 주석에서 가지친 내부 클래스 항목을 지운다(비면 주석 전체 제거)."""
    blocks = list(_MEMBER_BLOCK.finditer(text))
    if len(blocks) != 1:
        raise ClosureError(f"expected exactly one MemberClasses annotation, found {len(blocks)}")
    block = blocks[0]
    entries = [line.strip().rstrip(",") for line in block[1].splitlines()]
    keep = [e for e in entries if e not in pruned]
    if keep:
        body = ",\n".join("        " + e for e in keep) + "\n"
        replacement = (".annotation system Ldalvik/annotation/MemberClasses;\n    value = {\n"
                       + body + "    }\n.end annotation\n\n")
    else:
        replacement = ""
    return text[:block.start()] + replacement + text[block.end():]


def _strip_static_methods(text: str, signatures: set[str]) -> str:
    """전체 DEX에서 결정한 정확한 서명만 제거한다. 중복·불일치는 조립 전에 차단한다."""
    from common import METHOD_RE

    removed = set()

    def strip(match):
        tokens = match[0].partition("\n")[0].split()
        sig = tokens[-1]
        if sig not in signatures:
            return match[0]
        if (sig in removed or "static" not in tokens or "native" in tokens or "abstract" in tokens
                or sig.startswith("<") or match[0].count("\n.method ")):
            raise ClosureError(f"ambiguous static helper {sig}")
        removed.add(sig)
        return ""

    result = METHOD_RE.sub(strip, text)
    if removed != signatures:
        raise ClosureError(f"missing static helpers {sorted(signatures - removed)}")
    return result


def apply_plan_to_smali(plan: ClosurePlan, smali_dir: Path) -> dict:
    """제외할 클래스·정적 메서드와 오래된 MemberClasses 항목만 조립용 사본에서 정리한다."""
    removed = []
    for desc in sorted(plan.pruned):
        path = smali_dir / smali_rel(desc)
        if not path.is_file():
            raise ClosureError(f"{plan.app}: pruned class has no smali file: {path}")
        path.unlink()
        removed.append(smali_rel(desc))
    by_class: dict[str, set[str]] = {}
    for desc, name, proto in plan.pruned_methods:
        if desc not in plan.retained:
            raise ClosureError(f"{plan.app}: method outside retained helpers: {desc}")
        by_class.setdefault(desc, set()).add(name + proto)
    for outer in sorted(plan.stale_members.keys() | by_class.keys()):
        path = smali_dir / smali_rel(outer)
        text = path.read_text(encoding="utf-8")
        if outer in plan.stale_members:
            text = strip_member_classes(text, set(plan.stale_members[outer]))
        if outer in by_class:
            text = _strip_static_methods(text, by_class[outer])
        path.write_text(text, encoding="utf-8", newline="\n")
    for parent in sorted({(smali_dir / r).parent for r in removed}, key=lambda p: len(p.parts), reverse=True):
        while parent != smali_dir and parent.is_dir() and not any(parent.iterdir()):
            parent.rmdir()
            parent = parent.parent
    return {"removed_smali": removed, "member_classes_stripped": sorted(plan.stale_members),
            "removed_methods": len(plan.pruned_methods)}


def _method_contract(m: dv.MethodDef) -> tuple[int, bool, bool]:
    return m.access_flags, m.is_direct, bool(m.code_off)


def verify_closure_soundness(pruned_dex: bytes, full_dex: bytes, plan: ClosurePlan,
                             *, soft_edges: dict[tuple[str, str], tuple[str, frozenset[str]]] | None = None) -> dict:
    """최종 DEX의 클래스·메서드 계약과 제거한 참조의 부재를 검사한다."""
    soft = _soft_pairs(plan.app or None, soft_edges)
    full = dv.DexImage(full_dex, source=f"{plan.app}.full.dex")
    final = dv.DexImage(pruned_dex, source=f"{plan.app}.dex", verify_header=True)
    if frozenset(full.classes) != plan.defined:
        raise ClosureError(f"{plan.app}: full candidate DEX differs from the planned class set")
    expected = plan.defined - plan.pruned
    got = frozenset(final.classes)
    if got != expected:
        raise ClosureError(f"{plan.app}: final class set mismatch: missing {sorted(expected - got)[:5]}, "
                           f"extra {sorted(got - expected)[:5]}")
    typed = sorted({t for t in map(_element, final.types) if t} & plan.pruned)
    if typed:
        raise ClosureError(f"{plan.app}: final DEX type_ids still reference pruned classes: {typed[:5]}")
    def foreign(target):
        if plan.app == "Iap2ServerApp" and target.startswith("Lkr/danpung/dnative/DLanes"):
            return True
        owner = helper_process(target)
        return owner and owner != plan.app

    if plan.app in JNI_ROOTS:
        wrong = sorted(t for t in map(_element, final.types) if t and foreign(t))
        if wrong:
            raise ClosureError(f"{plan.app}: foreign projection helper types: {wrong[:5]}")
    dropped = set(plan.pruned_methods)
    stale = dropped.intersection(final.method_ids)
    if stale:
        raise ClosureError(f"{plan.app}: final method_ids still reference pruned methods: {sorted(stale)[:5]}")
    if len(dropped) != len(plan.pruned_methods) or any(
        d not in plan.retained or (n, p) not in full.classes[d].methods for d, n, p in dropped
    ):
        raise ClosureError(f"{plan.app}: invalid pruned method inventory")
    for desc in sorted(got):
        expected_methods = {(n, p): _method_contract(m)
                            for (n, p), m in full.classes[desc].methods.items() if (desc, n, p) not in dropped}
        if {key: _method_contract(m) for key, m in final.classes[desc].methods.items()} != expected_methods:
            raise ClosureError(f"{plan.app}: unexpected final method signatures or flags in {desc}")
    reader = _Reader(final)
    violations: list[str] = []
    soft_seen: set[tuple[str, str]] = set()
    for desc in sorted(final.classes):
        refs = class_refs(final, desc, reader)
        for t in sorted((refs.hard | refs.member_classes) & plan.pruned):
            violations.append(f"{desc} -> {t}")
        missing = _string_targets(refs, plan.pruned)
        if plan.app in JNI_ROOTS:
            missing.update(t for s in refs.strings for t in string_class_names(s) if foreign(t))
        for t in sorted(missing):
            if (desc, t) in soft:
                soft_seen.add((desc, t))
            else:
                violations.append(f"{desc} ~> {t} (string)")
    if violations:
        raise ClosureError(f"{plan.app}: {len(violations)} references to pruned classes: {violations[:5]}")
    return {
        "pass": True,
        "final_classes": len(got),
        "pruned_refs": 0,
        "pruned_method_refs": 0,
        "soft_reflection_dangling": [list(p) for p in sorted(soft_seen)],
    }
