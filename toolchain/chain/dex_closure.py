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
JNI_ROOTS: dict[str, tuple[str, ...]] = {
    "HKMC_GPM": ("Lkr/danpung/dnative/DLanesBridge;", "Lkr/danpung/dnative/DLanesCodec;",
                 "Lkr/danpung/dnative/DAaBridge;"),
    "HKMC_DiPO": ("Lkr/danpung/dnative/DLanesBridge;", "Lkr/danpung/dnative/DLanesCodec;",
                  "Lkr/danpung/dnative/DCarPlayBridge;"),
    "HKMC_Navi_ExSL": ("Lkr/danpung/dnative/DLanesBridge;", "Lkr/danpung/dnative/DLanesCodec;"),
    "Iap2ServerApp": ("Lkr/danpung/dnative/DLanesBridge;", "Lkr/danpung/dnative/DLanesCodec;",
                      "Lkr/danpung/dnative/DIap2Bridge;"),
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
CONTRACT_ROOTS: dict[str, tuple[str, ...]] = {
    "HKMC_DiPO": _V040_HELPERS + (
        "Lkr/danpung/cpc/ClimateAuthority;", "Lkr/danpung/cpc/DipoBinderPort;",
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
            owner, _name, proto = img.method_ids[self._u(pos, size)]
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
                owner, _name, proto = img.method_ids[struct.unpack_from("<H", data, arg)[0]]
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


def class_refs(img: dv.DexImage, desc: str, reader: _Reader | None = None) -> ClassRefs:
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
        refs.hard.update(x for x in map(_element, img.proto_types[m.proto_desc]) if x)
        if m.code_off:
            reader.code(m.code_off, refs)
    ann_off, static_off = reader.defs[desc]
    reader.annotations(ann_off, refs)
    if static_off:
        count, pos = dv._read_uleb128(img.data, static_off)
        for _ in range(count):
            pos = reader.value(pos, refs)
    refs.hard.discard(desc)
    return refs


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

    def summary(self) -> dict:
        return {
            "defined": len(self.defined),
            "baseline": len(self.baseline),
            "injected": len(self.injected),
            "retained": len(self.retained),
            "pruned": len(self.pruned),
            "pruned_classes": sorted(self.pruned),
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

    reader = _Reader(img)
    cache: dict[str, ClassRefs] = {}
    reached = set(roots)
    witness: dict[str, str] = {}
    soft_dangling: set[tuple[str, str]] = set()
    queue = deque(sorted(roots))
    while queue:
        cur = queue.popleft()
        refs = cache.setdefault(cur, class_refs(img, cur, reader))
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
                queue.append(t)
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


def apply_plan_to_smali(plan: ClosurePlan, smali_dir: Path) -> dict:
    """가지친 클래스 smali를 지우고, 남는 외부 클래스의 오래된 MemberClasses 항목을 정리한다."""
    removed = []
    for desc in sorted(plan.pruned):
        path = smali_dir / smali_rel(desc)
        if not path.is_file():
            raise ClosureError(f"{plan.app}: pruned class has no smali file: {path}")
        path.unlink()
        removed.append(smali_rel(desc))
    for outer, members in sorted(plan.stale_members.items()):
        path = smali_dir / smali_rel(outer)
        text = path.read_text(encoding="utf-8")
        path.write_text(strip_member_classes(text, set(members)), encoding="utf-8", newline="\n")
    for parent in sorted({(smali_dir / r).parent for r in removed}, key=lambda p: len(p.parts), reverse=True):
        while parent != smali_dir and parent.is_dir() and not any(parent.iterdir()):
            parent.rmdir()
            parent = parent.parent
    return {"removed_smali": removed, "member_classes_stripped": sorted(plan.stale_members)}


def verify_closure_soundness(pruned_dex: bytes, full_dex: bytes, plan: ClosurePlan,
                             *, soft_edges: dict[tuple[str, str], tuple[str, frozenset[str]]] | None = None) -> dict:
    """가지친 최종 DEX가 가지친 클래스를 한 번도 참조하지 않음을 바이트 수준에서 증명한다."""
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
    reader = _Reader(final)
    violations: list[str] = []
    soft_seen: set[tuple[str, str]] = set()
    for desc in sorted(final.classes):
        refs = class_refs(final, desc, reader)
        for t in sorted((refs.hard | refs.member_classes) & plan.pruned):
            violations.append(f"{desc} -> {t}")
        for t in sorted(_string_targets(refs, plan.pruned)):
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
        "soft_reflection_dangling": [list(p) for p in sorted(soft_seen)],
    }
