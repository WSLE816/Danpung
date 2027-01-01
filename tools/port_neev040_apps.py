"""NEEV V040 DiPO·GPM·Bluetooth의 개발용 DEX를 비공개 경로에 생성한다."""

from __future__ import annotations

import argparse
import collections
from concurrent.futures import ThreadPoolExecutor
import difflib
import glob
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from toolchain.chain import common as chain_common, dalvik_verify as dv, porter_stage as ps

PROFILES = ROOT / "profiles/hyundai/neev/kor"
APPS = {
    "Bluetooth": "com/broadcom/bt/service/btcmservice",
    "HKMC_DiPO": "com/daudio/app/dipo/service",
    "HKMC_GPM": "com/google/android/projection/service",
}
BT_AIDL = "Lcom/mnsoft/navi/b;"
# 포터 기준 좌표의 V040 본문 지문과 삽입 분량. 순정 본문은 저장하지 않는다.
JOBS = [
    ("HKMC_DiPO", "DipoService", "66df9143e4bcbcb4", [1]),
    ("HKMC_DiPO", "w", "5fa4cddba759fe81", [1, 1, 1, 3]),
    ("HKMC_DiPO", "t", "abe366aa1606e8b0", [1]),
    ("Bluetooth", "t", "5c3955076cfb9a47", [37, 60]),
    ("HKMC_GPM", "GalReceiverService", "18f60d7cd111f4ec", [1]),
]
REFLECTION = {
    "service/DipoService": "at au jo jq dY dZ hK hM fI fJ fP fQ gi gj gD gE iD iF iq is in ip go gp fK fL fH fI jV jX",
    "service/q": "R S",
    "e/b": "ar as ah ai ac ad al am",
    "f/c": "dw dx",
    "e/q": "aM aU",
    "e/u": "Ak An Al Ao Am Ap",
    "e/c": "aR aS aX aY ba bb bb bc bc bd bd be be bf",
    "e/v": "DK DN DM DP DO DR DP DS DQ DT DR DU DS DV DU DX DV DY",
}
HELPERS = {
    "DanpungCpStandard": 30,
    "DanpungCpStandard$GuardedManeuver": 9,
    "DanpungCpTurn": 48,
    "DanpungCpLaneSet": 1,
    "DanpungJunction": 11,
}


def check(ok, context):
    if not ok:
        raise ValueError(f"NEEV V040 검증 실패 {context}")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read(path):
    return path.read_text(encoding="utf-8")


def write(path, text):
    path.write_bytes(text.encode("utf-8"))


def verify_inputs(stock039, stock040, profile_id):
    tools_dir = str(ROOT / "tools")
    if tools_dir not in sys.path:
        sys.path.insert(0, tools_dir)
    from v040_inputs import check_v040_inputs

    # tools/build_neev040.py와 동일한 V040 입력 개수(INPUT_COUNTS)·필수 집합·profile.json 교차·지문 검증.
    check_v040_inputs(stock040, profile_id)

    previous = json.loads(read(PROFILES / "260902/profile.json"))["stock"]
    jobs = [
        (stock039 / key, entry["sha256"], key) for key, entry in previous.items()
    ]

    def _hash_one(item):
        path, expected, key = item
        check(path.is_file() and sha(path.read_bytes()) == expected, key)

    with ThreadPoolExecutor(max_workers=min(8, os.cpu_count() or 1)) as pool:
        list(pool.map(_hash_one, jobs))


def lines(root, variant, simple):
    return read(root / variant / APPS[root.name] / (simple + ".smali")).splitlines()


def methods(root, variant, simple):
    result = {}
    key = None
    for line in lines(root, variant, simple):
        if line.startswith(".method "):
            key = line.split()[-1]
            result[key] = []
        if key and line:
            result[key].append(line.strip())
        if line == ".end method":
            key = None
    return result


def map_names(root):
    table = {}
    for line in read(root / "auto.names").splitlines():
        if line != "END":
            kind, source, target = line.split("\t")
            table[kind, source] = target
    if root.name == "HKMC_DiPO":
        # V040에 신설된 b와 V039 b→V040 c를 구분한다. 이 가상 이름은 DEX에 넣지 않는다.
        table["C", "Ldanpung/map/V040OnlyB;"] = "Lcom/daudio/app/dipo/service/b;"
    if root.name == "HKMC_GPM":
        parent = "Lcom/google/android/projection/service/GalReceiverService"
        for i in range(5, 21):
            old, new = f"{parent}${i};", f"{parent}${i+1};"
            check(table.get(("C", old), new) == new, old)
            table["C", old] = new

        def accessors(variant):
            return {k: [re.sub(r"access\$\d+\(", "(", v[0]), *v[1:]]
                    for k, v in methods(root, variant, "GalReceiverService").items()
                    if k.startswith("access$")}

        old, new = accessors("stock"), accessors("target")
        check(len(old) == 127, "GPM 합성 메서드")
        for key, body in old.items():
            # 메서드 번호를 뺀 서명과 전체 본문이 정확히 한 곳에 대응해야 한다.
            match, = [name for name, candidate in new.items() if body == candidate]
            slot = "M", parent + ";->" + key
            if key != match:
                table[slot] = match.partition("(")[0]
            else:
                check(slot not in table, key)
    write(root / "map.names", "".join(f"{m}\t{k}\t{v}\n" for (m, k), v in table.items()) + "END\n")


def clean(seq):
    skip = ("#", ".line", ".prologue", ".local", ".end local", ".restart local")
    return [x.strip() for x in seq if x.strip() and not x.strip().startswith(skip)]


def norm_label(line):
    return re.sub(r"(:\w+_)[0-9a-f]+\b", r"\1X", line)


def splice(work):
    dipo = work / "HKMC_DiPO"
    focus = methods(dipo, "target", "DipoService")["A(Z)V"]
    check(sha("\n".join(focus).encode()) ==
          "0a90fedd6ac83a93f97a67ae33e6c10e8441e2ab1bc6d7d4390758801f264e2c", "OEM 음원 포커스")
    fields = [line for line in lines(dipo, "target", "x") if line.startswith(".field ")]
    check(fields == [".field final synthetic S:Lcom/daudio/app/dipo/service/DipoService;"], "수신기 필드")
    for app, cls, pin, expected in JOBS:
        root = work / app
        body = clean(read(root / (pin + ".body")).splitlines())
        key = body[0].split()[-1]
        old, pat = [clean(methods(root, v, cls)[key]) for v in ("stock", "patch")]
        check(body[:2] == old[:2] == pat[:2], key)
        changes = []
        for tag, a, b, c, d in difflib.SequenceMatcher(None, old, pat, autojunk=False).get_opcodes():
            if tag == "equal" or (tag == "delete" and old[a:b] == ["nop"]):
                continue
            check(tag == "insert", key)
            add = pat[c:d]
            if add == ["nop"]:
                continue
            if app == "HKMC_DiPO" and cls == "t":
                # Keep the complete OEM callback for this generation. Only
                # the no-argument wake immediately before its sole exit moves.
                check(key == "onAudioFocusChange(I)V" and old.count("return-void") == body.count("return-void") == 1, key)
                check(old[a] == "return-void" and
                      add == ["invoke-static {}, Lcom/ev6/cpwl/DanpungProjectionOwner;->panelChanged()V"], key)
                i = body.index("return-void")
            elif cls == "w" and len(changes) < 3:
                # V040 changed the registers used by equals(), but the
                # same service methods still handle all three actions.
                action, args, method, extra = (
                    ("mobis.intent.action.SCREEN_ON", "v0", "as", ""),
                    ("mobis.intent.action.SCREEN_OFF", "v0", "bI", ""),
                    ("hkmc.intent.action.MODE_CHANGED", "v0, p2", "a", "Landroid/content/Intent;"),
                )[len(changes)]
                check(add == ["invoke-static {}, Lcom/ev6/cpwl/DanpungProjectionOwner;->panelChanged()V"], key)
                marker = '"com.' + action + '"'
                start, = [j for j, line in enumerate(old) if marker in line]
                target, = [j for j, line in enumerate(body) if marker in line]
                service = "Lcom/daudio/app/dipo/service/DipoService;"
                expected_call = f"invoke-static {{{args}}}, {service}->{method}({service}{extra})V"
                check(a == start + 6 and old[a - 1] == expected_call, action)
                i = target + 6
                check(body[i - 1] == old[a - 1] and body[i].startswith("goto"), action)
            elif cls == "w":
                i, = [j for j, line in enumerate(body) if '"com.daudio.app.dipo.ui.DipoActivity"' in line]
                check(old[a-3:a] == body[i-3:i] and body[i].startswith("const-string v2,"), key)
                check(old[a+3] == body[i+3] and body[body.index(":cond_10")+2] == "return-void", key)
                check(add[1:] == ["move-result v1", "if-nez v1, :cond_10"], key)
                # V040은 v1을 getIntExtra의 기본값으로 쓴다. 다음 명령이 덮는 v2만 사용한다.
                add = [line.replace(" v1", " v2") for line in add]
            elif cls == "GalReceiverService":
                check(key == "onDestroy()V" and a == 2 and body[6:] == old[2:], key)
                # Preserve the stock V040 teardown. Match the two variants by
                # their actual registration, not just the number of insertions.
                prefix = "invoke-static {p0}, Lkr/danpung/usbexisting/"
                detach = prefix + "DanpungExistingAp;->detach(Ljava/lang/Object;)V"
                register = prefix + "MapActions;->service(Ljava/lang/Object;)V"
                stop = prefix + "MapActions;->stop(Ljava/lang/Object;)V"
                patched = clean(lines(root, "patch", cls))
                count = patched.count(register)
                check(count in (0, 1) and patched.count(stop) == count, "GPM 입력 서비스 등록·종료 쌍")
                check(add == ([detach, stop] if count else [detach]), "GPM 입력 서비스 종료 순서")
                expected = [len(add)]
                i = 2
            else:
                n = 10 if cls == "DipoService" else 20
                v, u = list(map(norm_label, body)), list(map(norm_label, old))
                i, = [j for j in range(n, len(v)-n) if v[j-n:j+n] == u[a-n:a+n]]
                if cls == "t":
                    check(body[body.index(":goto_9")+1] == "return-void", key)
            changes.append((i, add))
        check([len(chunk) for _, chunk in changes] == expected, key)
        for i, chunk in reversed(changes):
            body[i:i] = chunk
        out = root / "overrides"
        out.mkdir(exist_ok=True)
        write(out / (pin + ".smali"), "\n".join(body) + "\n")


def reflection_rules(root, *, owner_selects_layout):
    cls, mem = ps._parse_names_file(root / "map.names")
    rules = {}
    for relative, row in REFLECTION.items():
        src = "Lcom/daudio/app/dipo/" + relative + ";"
        tgt = cls.get(src, src)
        text = read(root / "target" / (tgt[1:-1] + ".smali"))
        words = row.split()
        for key, new in zip(words[::2], words[1::2]):
            delimiter = "(" if relative == "e/q" else ":"
            orig, = [m for c, m in mem if c == src and m.startswith(key + delimiter)]
            sig = re.sub(r"L[^;]+;", lambda m: cls.get(m[0], m[0]), orig[len(key):])
            check(mem[src, orig] == new and key not in rules, orig)
            check(re.search(r"(?m)^\.(?:field|method) .* " + re.escape(new + sig) + r"(?:\s|$)", text), orig)
            if not owner_selects_layout or relative in ("e/u", "e/c", "e/v"):
                rules[key] = new
    return rules


_OBJECT_FIELD = "field(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;"
_SHARED_DECL = ".method private static declared(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/reflect/Field;"


def shared_field_reads(standard, sources):
    """Check the complete shared-reader call surface before renaming any field."""
    if ".method static safeIntField(" not in standard:
        # Through r6, CpTurn wrapped selected CpStandard accessors locally.
        check(".method private static " + _OBJECT_FIELD in sources["DanpungCpTurn"],
              "CP 공통 필드 판독기 누락")
        return
    sigs = dict(field=_OBJECT_FIELD, integer="integer(Ljava/lang/Object;Ljava/lang/String;)I",
                safeIntField="safeIntField(Ljava/lang/Object;Ljava/lang/String;I)I")
    check(standard.count(_SHARED_DECL) == 1 and all(
        standard.count(".method static " + sig + "\n") == 1 for sig in sigs.values()), "CP 공통 판독기 서명")
    counts = {"DanpungCpTurn": (24, 8, 8), "DanpungJunction": (4, 4, 2), "DanpungCpLaneSet": (1, 0, 0)}
    for stem, expected in counts.items():
        slots = collections.Counter(re.findall(
            r'(?m)^\s*invoke-static(?:/range)? \{[^}]+\}, (\S+;->(?:field|integer|safeIntField)\(\S+)$',
            sources[stem]))
        target = collections.Counter({"Lkr/danpung/DanpungCpStandard;->" + sig: n
                                      for sig, n in zip(sigs.values(), expected) if n})
        check(slots == target, stem + " 공통 필드 판독기 호출")


def turn_field_call(source, key):
    # Legacy packs keep this reader on CpTurn. A shared call must use
    # CpStandard throughout, including the exact register holding the key.
    owner = "DanpungCpTurn" if ".method private static " + _OBJECT_FIELD in source else "DanpungCpStandard"
    return (r'(?m)^\s*const-string(?:/jumbo)? (\w+), "' + key + r'"\s*\n\s*'
            r'invoke-static \{p0, \1\}, Lkr/danpung/' + owner + ";->" + re.escape(_OBJECT_FIELD) + "$")


def shared_route_head(source, rules):
    """공유된 선두 인덱스 판독기와 세 호출 위치를 V039 입력에서 검사한다."""
    ref = "routeHead(Ljava/lang/Object;)I"
    signature = ".method private static " + ref
    if signature not in source:
        return False
    check(source.count(signature) == 1 and rules.get("bd") == "be", "DanpungCpTurn.routeHead")
    body = source.split(signature, 1)[1].split(".end method", 1)[0]
    call = turn_field_call(source, "bd")
    check(len(re.findall(call, body)) == 1 and body.count("->head(Ljava/lang/Object;)I") == 1,
          "DanpungCpTurn.routeHead 필드")
    callers = collections.Counter()
    for header, method in re.findall(r"(?ms)^\.method ([^\n]+)\n(.*?)^\.end method", source):
        count = method.count("Lkr/danpung/DanpungCpTurn;->" + ref)
        if count:
            callers[header.split("(", 1)[0].split()[-1]] += count
    check(callers == collections.Counter(projection=1, step=1, afterManeuver=1),
          "DanpungCpTurn.routeHead 호출")
    return True


def late_turn_references(source, rules):
    # V039 원본의 회전 배포와 개별 재검사에서 V040 치환이 필요한 필드 호출을 각각 확인한다.
    ready = ".method private static checkReady(Lkr/danpung/DanpungCpTurn$Ready;Ljava/lang/Object;)I"
    if ready not in source:
        return 0
    after = ".method public static afterManeuver(Ljava/lang/Object;Ljava/lang/Object;)V"
    def references(signature):
        check(source.count(signature) == 1, signature)
        body = source.split(signature, 1)[1].split(".end method", 1)[0]
        return collections.Counter(key for key in re.findall(
            r'(?m)^\s*const-string(?:/jumbo)? \w+, "([^"]+)"$', body) if key in rules)

    old = collections.Counter(Al=2, Am=1, aR=3, bd=2)
    dispatch, recheck = references(after), references(ready)
    expected = collections.Counter(Al=1, Am=1, aR=1)
    if not shared_route_head(source, rules):
        expected["bd"] = 1
    check(dispatch == expected, "DanpungCpTurn.afterManeuver")
    check(recheck == collections.Counter(aR=1, bd=1), "DanpungCpTurn.checkReady")
    return sum(dispatch.values()) + sum(recheck.values()) - sum(old.values())


def shared_turn_references(source, rules):
    """r3에서 회전 읽기를 한 곳으로 합쳤다. 승인 직전 재확인만 CpTurn에 남는다."""
    selector = ".method private static distancePermit("
    if selector not in source:
        return 0
    check(source.count(selector) == 1 and ".method private static facts(" not in source
          and ".method private static currentDistance(" not in source, "DanpungCpTurn 중복 판독기")
    body = source.split(selector, 1)[1].split(".end method", 1)[0]
    fields = {"bd": "be", "DU": "DX", "DM": "DP", "DR": "DU", "DS": "DV", "aR": "aS"}
    def keys(text):
        return collections.Counter(key for key in re.findall(
            r'(?m)^\s*const-string(?:/jumbo)? \w+, "([^"]+)"$', text) if key in rules)
    check(keys(body) == collections.Counter(fields.keys())
          and all(rules.get(k) == v for k, v in fields.items())
          and body.count("->lookupManeuver(") == 1 and body.count("->integer(") == 5
          and body.count("->field(") == 1, "DanpungCpTurn.distancePermit")
    shared = shared_route_head(source, rules)
    check(keys(source) == collections.Counter(bd=7 if shared else 9, aR=7, Am=6, Ak=6, Al=5, DM=3, bb=2, bc=2,
          DO=1, DU=1, DR=1, DS=1, be=1, aX=1), "DanpungCpTurn 필드별 참조")
    # Am lookup now shares the existing lookupManeuver helper. Six other
    # original field reads belong to the live receipt recheck.
    previous = collections.Counter(Am=1, bd=1, DM=1, DR=1, DS=1, DU=1, aR=1)
    # Three inline reads became one. late_turn_references already
    # counted the change to afterManeuver, leaving one other reduction.
    return len(fields) - sum(previous.values()) - int(shared)


def preview_references(turn, standard, rules):
    """주 안내와 다음 회전 두 곳에서 같은 세대의 회전 필드를 읽는지 검사한다."""
    head = ".method public static aheadIcon(Ljava/lang/Object;Ljava/lang/Object;I)I"
    suffix = "maneuverFacts(Ljava/lang/Object;)Lkr/danpung/DanpungCpStandard$Facts;"
    reader = ".method static " + suffix
    if head not in turn and reader not in standard:
        return  # r5 and earlier
    check(turn.count(head) == 1 and standard.count(reader) == 1, "CP 미리보기 판독기")
    preview = turn.split(head, 1)[1].split(".end method", 1)[0]
    body = standard.split(reader, 1)[1].split(".end method", 1)[0]
    target = "Lkr/danpung/DanpungCpStandard;->" + suffix
    check(preview.count(target) == 1 and standard.count(target) == 1
          and preview.count("->decide(IIIIIJJ)I") == 1, "CP 미리보기 판정")
    keys = re.findall(r'(?m)^\s*const-string(?:/jumbo)? \w+, "([^"]+)"$', body)
    check(keys == ["DM", "DR", "DS", "DU"] and [rules.get(k) for k in keys] == ["DP", "DU", "DV", "DX"]
          and body.count("->integer(") == 4 and body.count("->observed(") == 1, "CP 미리보기 필드 순서")


def handoff_references(source, rules):
    """1.0.5-r2부터 저장과 소비가 같은 필드 판독기를 쓴다. 구형은 종전 수량을 유지한다."""
    signature = (".method private static transfer(Lkr/danpung/DanpungCpStandard$Progress;"
                 "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;II)Z")
    if signature not in source:
        return 0
    check(source.count(signature) == 1 and "matchesHandoffLocked(" not in source
          and "storeHandoffLocked(" not in source, "DanpungCpStandard.transfer 중복")
    body = source.split(signature, 1)[1].split(".end method", 1)[0]
    def keys(text):
        return collections.Counter(key for key in re.findall(
            r'(?m)^\s*const-string(?:/jumbo)? \w+, "([^"]+)"$', text) if key in rules)
    once = collections.Counter(bd=1, aR=1, aX=1, bb=1)
    check(keys(body) == once and all(rules.get(k) == v for k, v in
          {"bd": "be", "aR": "aS", "aX": "aY", "bb": "bc"}.items()), "DanpungCpStandard.transfer")
    # r7 reads the angle and checks presence from the very same DU observation.
    single = ".method static declared-synchronized commitDisplay(Ljava/lang/Object;II)V"
    angle = ".method static declared-synchronized maneuverAngleSign(Ljava/lang/Object;)I"
    reads = 3
    if single in source:
        check(source.count(single) == source.count(angle) == 1 and "->anglePresence(" not in source,
              "DanpungCpStandard 단일 각도 진입점")
        code = source.split(angle, 1)[1].split(".end method", 1)[0]
        cls = "Lkr/danpung/DanpungCpStandard;->"
        same = (r'(?m)^\s*const-string(?:/jumbo)? (\w+), "DU"\s+'
                r'invoke-static \{p0, \1\}, ' + cls + r'integer\(Ljava/lang/Object;Ljava/lang/String;\)I\s+'
                r'move-result (\w+)\s+invoke-static \{p0, \2\}, ' + cls + r'observed\(Ljava/lang/Object;I\)I$')
        check(rules.get("DU") == "DX" and keys(code) == {"DU": 1} and re.search(same, code)
              and code.count(cls + "observed(") == 1 and code.count(cls + "integer(") == 1,
              "DanpungCpStandard 단일 DU 판독·관측 일치")
        reads = 2
    check(keys(source) == collections.Counter(DU=reads, Am=3, aR=3, aX=2, bb=2, bd=4, DK=1,
                                               DO=1, DQ=1, DP=1, DM=2, ba=1, DR=1, DS=1), "DanpungCpStandard 필드별 참조")
    return reads - 3 - sum(once.values())


def junction_references(source, rules):
    """표시 영수증을 직접 지우는 형식에서만 종전 Ak 읽기 1회를 제외한다."""
    selector = ".method static route(Ljava/lang/Object;J[I)V"
    if selector not in source:
        return 0
    release = ".method private static clearOwn(Ljava/lang/Object;I)V"
    context = ".method static context(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V"
    link = ".method static laneGuidanceIndex(Ljava/lang/Object;)I"
    aliases = dict(Ak="An", Am="Ap", aR="aS", bd="be", DM="DP", DR="DU", DS="DV", DV="DY")
    check(all(rules.get(k) == v for k, v in aliases.items()), "DanpungJunction 필드 대응")

    def keys(text):
        return collections.Counter(k for k in re.findall(
            r'(?m)^\s*const-string(?:/jumbo)? \w+, "([^"]+)"$', text) if k in rules)

    def body(name):
        check(source.count(name) == 1, name)
        part, end, _ = source.split(name, 1)[1].partition(".end method")
        check(end and ".method " not in part, name)
        return part

    clear = body(release)
    saved = r"(?m)^\s*sget-object \w+, Lkr/danpung/DanpungJunction;->shownCluster:Ljava/lang/ref/WeakReference;$"
    check(not keys(clear) and "->field(" not in clear and len(re.findall(saved, clear)) == 1
          and clear.count("WeakReference;->get()Ljava/lang/Object;") == 2, "DanpungJunction.clearOwn")
    route = collections.Counter(Ak=1, Am=1, bd=1, aR=1, DM=2, DR=1, DS=1)
    check(keys(body(selector)) == route and keys(body(context)) == {"Ak": 1} and keys(body(link)) == {"DV": 1}
          and keys(source) == route + collections.Counter(Ak=1, DV=1), "DanpungJunction 필드별 참조")
    return -1


def remap_reflection(work):
    dipo = work / "HKMC_DiPO"
    owner, = (dipo / "planned").rglob("DanpungProjectionOwner.smali")
    selector = ".method static stockField(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/reflect/Field;"
    dynamic = selector in read(owner)
    rules = reflection_rules(dipo, owner_selects_layout=dynamic)
    helpers = dict(HELPERS)
    if dynamic:
        reflect, = (dipo / "planned").rglob("DanpungProjectionOwner$AutoCarPlayReflect.smali")
        check("->stockField(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/reflect/Field;" in read(reflect),
              "AutoCarPlay 펌웨어별 필드 선택기")
    else:
        # 기존 r4 지문 팩의 오너는 런타임 이름 선택기를 갖지 않는다.
        helpers.update({"DanpungProjectionOwner": 24, "DanpungProjectionOwner$AutoCarPlayReflect": 16})
    hits = collections.Counter()
    planned = dipo / "planned"
    turn, = planned.rglob("DanpungCpTurn.smali")
    standard, = planned.rglob("DanpungCpStandard.smali")
    preview_references(read(turn), read(standard), rules)
    shared_field_reads(read(standard), {p.stem: read(p) for name in
                       ("DanpungCpTurn", "DanpungJunction", "DanpungCpLaneSet")
                       for p in planned.rglob(name + ".smali")})
    for stem, expected in helpers.items():
        path, = planned.rglob(stem + ".smali")
        check(not (dipo / "target" / path.relative_to(planned)).exists(), stem)
        count = collections.Counter()
        source = read(path)
        if stem == "DanpungJunction":
            expected += junction_references(source, rules)
        if stem == "DanpungCpStandard":
            expected += handoff_references(source, rules)
        if stem == "DanpungCpTurn":
            # r3의 거리 무효화 경로가 NavigationCluster 필드를 한 번 더 읽는다.
            # 이전 팩의 48개 참조와 별도로 새 메서드의 실제 Ak → An 호출을 확인한다.
            selector = ".method private static clusterOf(Ljava/lang/Object;)Ljava/lang/Object;"
            if selector in source:
                body = source.split(selector, 1)[1].split(".end method", 1)[0]
                call = turn_field_call(source, "Ak")
                check(rules.get("Ak") == "An" and len(re.findall(call, body)) == 1, stem + ".clusterOf")
                expected += 1
            expected += late_turn_references(source, rules)
            expected += shared_turn_references(source, rules)

        def rewrite(match):
            key = match[2]
            if key not in rules:
                return match[0]
            count[key] += 1
            return match[1] + rules[key] + '"'

        text = re.sub(r'(?m)^(\s*const-string(?:/jumbo)? \w+, ")([^"]+)"$', rewrite, source)
        check(sum(count.values()) == expected, stem)
        write(path, text)
        hits.update(count)
    check(hits.keys() == rules.keys(), "리플렉션 대응표")
    return dict(hits)


def audit(work, pack, stock, jni_specs, *, skip_dalvik_subset: bool = False):
    def _audit_one(app):
        root = work / app
        cls, mem = ps._parse_names_file(root / "map.names")
        expected, classes, added = {}, set(), set()
        for line in read(pack / "delta" / (app + ".delta")).splitlines():
            if line.startswith("C "):
                owner = line.split()[1]
                classes.add(cls.get(owner, owner))
            elif line.startswith("N "):
                added.add(line.split()[1])
            elif line.startswith(("A ", "K ")) and "(" in line:
                expected.setdefault(owner, set()).add(line.split()[1])

        session_audit_path = root / "session-audit.json"
        if session_audit_path.is_file():
            sa = json.loads(read(session_audit_path))
            check(not sa["dropped_classes"] and not sa["dropped_methods"], app + " 클래스/메서드 누락")
            actual = set(sa["actual"])
            added_actual = set(sa["added"])
            diff = {c: set(ms) for c, ms in sa["diff"].items()}
            stock_count = int(sa["stock_count"])
            clinits = sa["clinits"]
        else:
            old, new = [ps._smali_methods_by_class(root / d) for d in ("target", "final")]
            actual, diff = set(), {}
            for c, before in old.items():
                path = c[1:-1] + ".smali"
                if (root / "target" / path).read_bytes() != (root / "final" / path).read_bytes():
                    actual.add(c)
                check(before.keys() <= new[c].keys(), c)
                for k, body in new[c].items():
                    if body != before.get(k):
                        diff.setdefault(c, set()).add(k)
            added_actual = new.keys() - old.keys()
            stock_count = len(old)
            clinits = {c: ms["<clinit>()V"] for c, ms in new.items() if "<clinit>()V" in ms}

        check(actual == classes and added_actual == added, app + " 전체 클래스 차분")
        check(diff == ps._map_edited_methods(expected, cls, mem), app + " 전체 메서드 차분")
        if "libDAA.so" in jni_specs.get(app, {}):
            for name in ("GalReceiver", "UsbTransport", "WifiTransport"):
                method = clinits["Lcom/google/android/projection/protocol/" + name + ";"]
                call = "invoke-static {}, Lkr/danpung/dnative/DAaBridge;->onAutoReceiverLoaded()V"
                load = 'const-string v0, "autoreceiver_infobank"\ninvoke-static {v0}, Ljava/lang/System;->loadLibrary(Ljava/lang/String;)V'
                check(method.count(call) == 1 and load + "\n" + call in method,
                      "V040 GPM 순정 수신기 적재 후 JNI 등록 " + name)
        if "libDCarPlay.so" in jni_specs.get(app, {}):
            check({"Lkr/danpung/cpc/ClimateAuthority;",
                   "Lkr/danpung/cpc/DCoreClimateClient;", "Lkr/danpung/dnative/DCarPlayBridge;"} <= added,
                  "V040 DiPO 공조 브리지·소유자 이식")
            check("Lkr/danpung/cpc/DipoBinderPort;" not in added, "V040 DiPO 호스트 시험용 DCB1 제외")
            owner = "Lcom/daudio/app/dipo/telechips/CarPlayService;"
            method = clinits[owner]
            pattern = (r'^const-string (v\d+), "CarPlayAndroid"\n'
                       r'invoke-static \{\1\}, Ljava/lang/System;->loadLibrary\(Ljava/lang/String;\)V\n'
                       r'invoke-static \{\}, Lkr/danpung/dnative/DCarPlayBridge;->onCarPlayAndroidLoaded\(\)V$')
            check(len(re.findall(pattern, method, re.M)) == 1 and method.count("->onCarPlayAndroidLoaded()V") == 1,
                  "V040 복원 DiPO DEX의 CarPlayAndroid 적재 직후 DCarPlayBridge 호출")
        dex_path = root / (app + ".dex")
        data = dex_path.read_bytes()
        check(b"Ldanpung/map/" not in data, app)
        rep = dict(stock_count=stock_count, modified_count=len(actual), new_count=len(added),
                   modified_methods=sum(map(len, diff.values())), sha256=sha(data))
        return app, diff, dex_path, rep

    with ThreadPoolExecutor(max_workers=len(APPS)) as pool:
        results = list(pool.map(_audit_one, APPS))
    reports, edited, paths = {}, {}, {}
    for app, diff, dex_path, rep in results:
        edited[app] = diff
        paths[app] = dex_path
        reports[app] = rep
    if skip_dalvik_subset:
        return dict(dalvik={"pass": True, "deferred_to_verify_all_apps": True}, apps=reports)
    result = dv.verify_app_subset(paths, stock, edited_methods_by_app=edited,
                                  jni_specs_by_app=jni_specs, fail_on_error=False)
    check(result["pass"], result)
    return dict(dalvik=result, apps=reports)


_CLASSES: dict[tuple[str, str], tempfile.TemporaryDirectory] = {}
_CLASSES_LOCK = threading.Lock()


def compile_neev040_classes(java_bin: Path | str, smali_cp: str) -> Path:
    """porter와 Neev040Apps.java를 이 프로세스에서 한 번 컴파일한 폴더. 프로세스가 끝나면 지운다.

    규칙 재현이 검사할 메서드를 이 클래스가 고른다. 다른 실행이 남긴 클래스는 소스의 지문이 같아도 쓰지 않는다.
    """
    with _CLASSES_LOCK:
        key = (str(java_bin), smali_cp)
        if key not in _CLASSES:
            sources = sorted((ROOT / "toolchain/chain/porter/src/porter").glob("*.java"))
            sources.append(ROOT / "toolchain/managed/Neev040Apps.java")
            cp = os.pathsep.join(p for entry in smali_cp.split(os.pathsep) for p in sorted(glob.glob(entry)))
            folder = tempfile.TemporaryDirectory(prefix="danpung-n040-", ignore_cleanup_errors=True)
            subprocess.run([str(java_bin), "com.sun.tools.javac.Main", "-encoding", "UTF-8",
                            "-cp", cp, "-d", folder.name, *map(str, sources)], check=True)
            _CLASSES[key] = folder
        return Path(_CLASSES[key].name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stock039", type=Path, required=True)
    parser.add_argument("--stock040", type=Path, required=True)
    parser.add_argument("--profile-id", default="hyundai/neev/kor/261103")
    parser.add_argument("--java", type=Path, required=True)
    parser.add_argument("--pack", type=Path, default=PROFILES / "260902/porter")
    parser.add_argument("--smali-cp", required=True, help="smali/baksmali 2.5.2 JAR 클래스 경로")
    parser.add_argument("--cache", type=Path, default=chain_common.default_cache_dir(), help="공개 도구 캐시")
    parser.add_argument("--out", type=Path, required=True, help="공개 저장소 밖의 새 작업 폴더")
    parser.add_argument("--jni-elf", type=Path, action="append", default=[],
                        help="V039에서 검증한 DSO. 여러 개 지정할 수 있다.")
    parser.add_argument("--skip-dalvik-subset", action="store_true",
                        help="호출자가 직후 7앱 전체 verify_all_apps를 실행할 때 중복 부분 Dalvik 검증 생략")
    args = parser.parse_args()
    work = args.out.resolve()
    check(not work.is_relative_to(ROOT), "공개 저장소에 순정 코드 저장 금지")
    verify_inputs(args.stock039, args.stock040, args.profile_id)
    work.mkdir(parents=True)
    chain_common.ensure_case_sensitive_dir(work)
    classes = compile_neev040_classes(args.java, args.smali_cp)
    jars = [p for entry in args.smali_cp.split(os.pathsep) for p in sorted(glob.glob(entry))]
    cp = os.pathsep.join([str(classes), *jars])
    java_opts = chain_common.java_base_opts()
    session_env = dict(os.environ)
    names_cache_dir = args.cache.resolve() / "porter-names"
    names_cache_dir.mkdir(parents=True, exist_ok=True)
    session_env.setdefault("PORTER_CACHE", str(names_cache_dir))

    sessions = {}
    try:
        for app in APPS:
            sessions[app] = subprocess.Popen(
                [str(args.java), *java_opts, "-Xmx3g", "-cp", cp, "porter.Neev040Apps", "session", app,
                 str(args.stock039), str(args.stock040), str(args.pack), str(work)],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8", bufsize=1,
                env=session_env,
            )

        def run(mode):
            def _one(app):
                proc = sessions[app]
                assert proc.stdin is not None and proc.stdout is not None
                proc.stdin.write(mode + "\n")
                proc.stdin.flush()
                reply = proc.stdout.readline().strip()
                check(reply == "OK", f"{app} {mode} failed (reply={reply!r})")

            with ThreadPoolExecutor(max_workers=len(APPS)) as pool:
                list(pool.map(_one, APPS))

        run("prepare")
        for app in APPS:
            map_names(work / app)
        run("probe")
        splice(work)
        run("patch")
        bt = work / "Bluetooth"
        aidl = BT_AIDL[1:-1] + ".smali"
        check((bt / "target" / aidl).read_bytes() == (bt / "planned" / aidl).read_bytes(),
              "Bluetooth 내비 Binder 무변경")
        hits = remap_reflection(work)
        run("build")
        run("quit")
    finally:
        for proc in sessions.values():
            if proc.stdin:
                try:
                    proc.stdin.close()
                except OSError:
                    pass
            if proc.stdout:
                try:
                    proc.stdout.close()
                except OSError:
                    pass
            try:
                proc.wait(timeout=30)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=10)
    for app, proc in sessions.items():
        check(proc.returncode == 0, f"{app} session exited rc={proc.returncode}")
    elfs = {elf.name: elf for elf in args.jni_elf}
    check(len(elfs) == len(args.jni_elf) and elfs.keys() <= set().union(*dv.JNI_DSOS_BY_APP.values()),
          "JNI ELF 이름 중복 또는 미등록")
    report = audit(work, args.pack, args.stock040, dv.jni_specs_by_app(elfs),
                   skip_dalvik_subset=args.skip_dalvik_subset)
    report["reflection"] = hits
    write(work / "report.json", json.dumps(report, indent=2, ensure_ascii=False) + "\n")
    for app in APPS:
        shutil.copyfile(work / app / (app + ".dex"), work / (app + ".dex"))


if __name__ == "__main__":
    main()
