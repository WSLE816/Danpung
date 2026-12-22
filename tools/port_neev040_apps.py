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
                check(a == 2 and body[6:] == old[2:], key)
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
    for stem, expected in helpers.items():
        path, = planned.rglob(stem + ".smali")
        check(not (dipo / "target" / path.relative_to(planned)).exists(), stem)
        count = collections.Counter()
        source = read(path)
        if stem == "DanpungCpTurn":
            # r3의 거리 무효화 경로가 NavigationCluster 필드를 한 번 더 읽는다.
            # 이전 팩의 48개 참조와 별도로 새 메서드의 실제 Ak → An 호출을 확인한다.
            selector = ".method private static clusterOf(Ljava/lang/Object;)Ljava/lang/Object;"
            if selector in source:
                body = source.split(selector, 1)[1].split(".end method", 1)[0]
                call = (r'(?m)^\s*const-string(?:/jumbo)? (\w+), "Ak"\s*\n\s*'
                        r'invoke-static \{p0, \1\}, Lkr/danpung/DanpungCpTurn;'
                        r'->field\(Ljava/lang/Object;Ljava/lang/String;\)Ljava/lang/Object;')
                check(rules.get("Ak") == "An" and len(re.findall(call, body)) == 1, stem + ".clusterOf")
                expected += 1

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


def ensure_neev040_classes(java_bin: Path | str, smali_cp: str, cache_dir: Path | None = None) -> Path:
    """porter + Neev040Apps.java 바이트코드를 캐시에 1회 컴파일해 반환한다."""
    import tempfile

    sources = sorted((ROOT / "toolchain/chain/porter/src/porter").glob("*.java"))
    sources.append(ROOT / "toolchain/managed/Neev040Apps.java")
    key = sha("".join(f"{p.name}:{sha(p.read_bytes())}\n" for p in sources).encode("utf-8"))[:16]
    base = (cache_dir or chain_common.default_cache_dir()) / "neev040-apps-classes" / key
    marker = base / ".compiled"
    if marker.is_file() and (base / "porter/Neev040Apps.class").is_file():
        return base
    base.parent.mkdir(parents=True, exist_ok=True)
    jars = [p for entry in smali_cp.split(os.pathsep) for p in sorted(glob.glob(entry))]
    cp = os.pathsep.join(jars)
    with tempfile.TemporaryDirectory(dir=base.parent, prefix="n040-cls-") as td:
        stage = Path(td) / "classes"
        stage.mkdir()
        subprocess.run([str(java_bin), "com.sun.tools.javac.Main", "-encoding", "UTF-8",
                        "-cp", cp, "-d", str(stage), *map(str, sources)], check=True)
        (stage / ".compiled").write_bytes(b"ok\n")
        try:
            stage.rename(base)
        except OSError:
            if not (base / "porter/Neev040Apps.class").is_file():
                raise
    return base


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stock039", type=Path, required=True)
    parser.add_argument("--stock040", type=Path, required=True)
    parser.add_argument("--profile-id", default="hyundai/neev/kor/261103")
    parser.add_argument("--java", type=Path, required=True)
    parser.add_argument("--pack", type=Path, default=PROFILES / "260902/porter")
    parser.add_argument("--smali-cp", required=True, help="smali/baksmali 2.5.2 JAR 클래스 경로")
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
    classes = ensure_neev040_classes(args.java, args.smali_cp)
    jars = [p for entry in args.smali_cp.split(os.pathsep) for p in sorted(glob.glob(entry))]
    cp = os.pathsep.join([str(classes), *jars])
    java_opts = chain_common.java_base_opts()
    session_env = dict(os.environ)
    names_cache_dir = chain_common.default_cache_dir() / "porter-names"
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
