"""아이오닉 5 V040 iAP2. V039에서 추가한 도우미와 V040 순정 smali로 빌드한다."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

PKG = Path("com/tcc/iap2server")
S = "Lcom/tcc/iap2server/Iap2Service;"
MSG = "Lcom/tcc/iap2/Iap2NotiMsg;"
GROUP = "Lcom/tcc/iap2/Iap2NotiMsg$Iap2ObjGroup;"
RECEIVE = "onReceive(Landroid/content/Context;Landroid/content/Intent;)V"
METHOD = re.compile(r"^\.method [^\n]*\n.*?^\.end method", re.S | re.M)


def check(ok, context):
    if not ok:
        raise ValueError("iAP2 V040 불일치: " + str(context))


def read(file):
    return file.read_text(encoding="utf-8")


def once(body, anchor, replacement, count=1):
    check(body.count(anchor) == count, anchor)
    return body.replace(anchor, replacement)


def method(body, key):
    matches = [m.group() for m in METHOD.finditer(body)
               if m.group().splitlines()[0].split()[-1] == key]
    check(len(matches) == 1, key)
    return matches[0]


ROOT = Path(__file__).resolve().parents[1]
IPC_DEX = "85d7a636a5dad2142ba63ce614a60b071d31b77a342adf0594d67ef029ef6005"
LEGACY_HELPERS_COUNT = 34
LEGACY_HELPERS_SHA256 = "9309e5b0984a27424e63f985fba56dbfeb3ef57ca4a0bee5b40038eb86054f7f"


def compiled_lanes_helpers(receipt):
    """V039 영수증에서 iAP2 프로세스에 배정된 브리지와 내부 클래스만 선택한다."""
    files = json.loads(read(receipt))["smali_sha256"]
    bases = ("kr/danpung/dnative/DLanesBridge", "kr/danpung/dnative/DLanesCodec",
             "kr/danpung/dnative/DIap2Bridge")
    required = {base + ".smali" for base in bases}
    check(required <= files.keys(), "DLanes 컴파일 영수증")
    return {Path(n) for n in files if n in required or
            (n.endswith(".smali") and n.startswith(tuple(base + "$" for base in bases)))}


def check_helpers(additions, lanes_helpers):
    paths = set(additions)
    check(len(paths) == len(additions) and lanes_helpers <= paths, "V039 DLanes 도우미 목록")
    original = sorted(p.as_posix() for p in paths - lanes_helpers)
    inventory = ("\n".join(original) + "\n").encode("utf-8")
    check(len(original) == LEGACY_HELPERS_COUNT and hashlib.sha256(inventory).hexdigest() == LEGACY_HELPERS_SHA256,
          f"V039 기존 도우미 {LEGACY_HELPERS_COUNT}개 경로")


def tree_digest(directory):
    """JDK 버전에 따라 달라지는 const 명령의 숫자 주석만 제거한다."""
    h = hashlib.sha256()
    paths = sorted(f.relative_to(directory).as_posix() for f in directory.rglob("*.smali"))
    for path in paths:
        source = read(directory / path)
        source = re.sub(r"(?m)^(\s*const(?:-wide)?(?:/\w+)? [vp]\d+, -?0x[0-9a-fA-F]+L?) +# [^\n]*$",
                        r"\1", source)
        h.update(path.encode("utf-8") + b"\0")
        h.update(hashlib.sha256(source.encode("utf-8")).digest())
    return h.hexdigest()


def prepare(repo, donor, stock, output, lanes_helpers=frozenset()):
    """donor는 패치한 V039, stock은 V040 순정. 둘 다 API 17 baksmali 출력이다."""
    check(tree_digest(stock) == "780219c5b61127ac81f3e9d928467a7e9dcb9acaa347f5661446cfa5f7b5facb",
          "V040 deodex 결과")
    shutil.copytree(stock, output)
    edits = set()

    def app(name):
        return output / PKG / (name + ".smali")

    def hook(name, module="kr-lanes"):
        return read(repo / "src" / module / "hooks" / (name + ".smali.inc")).rstrip()

    def edit(owner, key, anchor, code, where="before"):
        f = app(owner)
        body = read(f)
        block = method(body, key)
        target = "    " + anchor + "\n"
        change = code + "\n"
        if where == "before":
            change += target
        elif where == "after":
            change = target + change
        else:
            check(where == "replace", where)
        body = once(body, block, once(block, target, change))
        f.write_bytes(body.encode("utf-8"))
        edits.add(("Lcom/tcc/iap2server/" + owner + ";", key))

    # 재시도 경로는 메시지 12를 보내는 큐가 여럿 중 어느 것인지까지 확인한다.
    service = read(app("Iap2Service"))
    clinit = method(service, "<clinit>()V")
    loader = "Ljava/lang/System;->loadLibrary(Ljava/lang/String;)V"
    load = re.search(r'^    const-string (v\d+), "Iap2Acc"\n\s*'
                     r'invoke-static \{\1\}, ' + re.escape(loader) + r'$', clinit, re.M)
    check(load and clinit.count(loader) == 1, "Iap2Service.<clinit> 순정 Iap2Acc 적재")
    call = "    invoke-static {}, Lkr/danpung/dnative/DIap2Bridge;->onIap2AccLoaded()V"
    edit("Iap2Service", "<clinit>()V", f"invoke-static {{{load[1]}}}, " + loader, call, "after")
    wifi = method(service, "a(Ljava/lang/String;ZLjava/lang/String;ZIZI)Z")
    for target in ("ag()Ljava/lang/Object;", "ad()J",
                   "Iap2WiFiAccessoryConfigInformation(JLandroid/os/Parcel;)Z"):
        check(S + "->" + target in wifi, target)
    check("->mLock:Ljava/lang/Object;" in method(service, "ag()Ljava/lang/Object;"), "ag")
    check("->cS:J" in method(service, "ad()J"), "ad")
    check("->dx:I" in method(service, "aE()I"), "aE")
    check("->aI()V" in method(service, "f(" + S + ")V"), "aI")
    check(re.search(r"->dA:Ljava/util/concurrent/BlockingQueue;\s+invoke-direct \{v0, p0, v1\}, Lcom/tcc/iap2server/w;-><init>", service), "dA")
    run = method(read(app("w")), "run()V")
    cases = run.split(".packed-switch 0x1\n")[1].split(".end packed-switch")[0].split()
    target = cases[11]
    check(S + "->f(" + S + ")V" in run.split("\n    " + target + "\n")[1].split("\n    :")[0], "w#12")

    # 외부 AP는 리플렉션으로 OEM 필드/메서드를 찾는다. 이 APK의 사본만 변경한다.
    additions = [p.relative_to(donor) for p in (donor / "kr/danpung").rglob("*.smali")]
    additions += [PKG / "Ev6BtTrigger.smali"]
    check_helpers(additions, lanes_helpers)
    for rel in additions:
        f = output / rel
        check(not f.exists(), rel)
        f.parent.mkdir(parents=True, exist_ok=True)
        body = read(donor / rel)
        if rel.name == "DanpungExistingAp.smali":
            for old, new, key in (("getmLock", "ag", "iap2Send"),
                                  ("getmHandleIap2", "ad", "iap2Send"),
                                  ("mMsgQueue", "dA", "tryOfferIap12")):
                block = method(body, key + "(Ljava/lang/Object;)Z")
                body = once(body, block, once(block, '"' + old + '"', '"' + new + '"'))
        if rel.name == "Ev6BtTrigger.smali":
            for old, new, n in (("getComponent", "aE", 1), ("access$500", "a", 2),
                                ("access$600", "a", 1), ("access$700", "b", 1)):
                body = once(body, S + "->" + old + "(", S + "->" + new + "(", n)
        f.write_bytes(body.encode("utf-8"))
    check((output / "kr/danpung/usbexisting/DanpungExistingAp.smali").is_file(), "외부 AP")

    # 이름을 바꾼 실제 호출 대상에 대한 확인은 ABI 및 필드의 정적 검사와 병행한다.
    edit("n", "n(I)Z", "invoke-virtual {v6, v4, v0}, " + S + "->Iap2Main(Landroid/os/Parcel;I)J",
         hook("iap2-cpdiag-submit"))
    edit("j", "b(IIILjava/lang/Object;)I", ".registers 9", hook("iap2-cpdiag-receive"), "after")
    edit("Iap2Service", "f(Ljava/lang/Object;)V", "invoke-static {v0}, " + S + "->A(" + MSG + ")V",
         hook("iap2-cp-rejected"), "after")

    # 상위 무선 경로 안내 지원값. 단풍 테마와 차선은 항목 생성 지점에 별도로 삽입한다.
    edit("c", "j()V", "const/16 v1, 0x3e7", "    const/16 v1, 0x0", "replace")
    theme = once(hook("iap2-theme-features"), "Iap2InitInformationMsg;->getWithCarplay()", "c;->l()")
    edit("c", "m(" + MSG + ")" + GROUP, "return-object v0", theme)
    # V040은 v0가 부모, v1이 하위 항목이다. v2..v7의 의미는 유지된다.
    lanes = once(hook("iap2-getComponentInfo"), "{v0, v2, v7, v3}", "{v1, v2, v7, v3}", 2)
    edit("z", "F(" + MSG + ")V", "const/16 v2, 0x1e", lanes)

    usb = "kr-usbwifi-existing"
    edit("Iap2Service", "aI()V", ".registers 9", hook("iap2-send", usb), "after")
    edit("Iap2Service", "onCreate()V", "invoke-super {p0}, Landroid/app/Service;->onCreate()V",
         hook("Iap2ServerApp-attach", usb), "after")
    edit("Iap2Service", "onDestroy()V", "invoke-super {p0}, Landroid/app/Service;->onDestroy()V",
         hook("Iap2ServerApp-detach", usb))

    # 상위 무선 BT 트리거. 순정 등록과 수신기 본문은 계속 사용한다.
    register = """    :dp_register_begin
    iget-object v1, p0, Lcom/tcc/iap2server/Iap2Service;->dI:Landroid/content/BroadcastReceiver;
    invoke-static {p0, v1}, Lcom/tcc/iap2server/Ev6BtTrigger;->register(Lcom/tcc/iap2server/Iap2Service;Landroid/content/BroadcastReceiver;)V
    :dp_register_end
    .catchall {:dp_register_begin .. :dp_register_end} :dp_register_done
    :dp_register_done"""
    edit("Iap2Service", "onCreate()V", "invoke-virtual {p0, v1, v0}, " + S
         + "->registerReceiver(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;)Landroid/content/Intent;",
         register, "after")
    receive = """    :dp_handle_begin
    iget-object v3, p0, Lcom/tcc/iap2server/f;->bX:Lcom/tcc/iap2server/Iap2Service;
    invoke-static {v3, p2}, Lcom/tcc/iap2server/Ev6BtTrigger;->handle(Lcom/tcc/iap2server/Iap2Service;Landroid/content/Intent;)Z
    move-result v3
    :dp_handle_end
    .catchall {:dp_handle_begin .. :dp_handle_end} :dp_handle_stock
    if-eqz v3, :dp_handle_stock
    return-void
    :dp_handle_stock"""
    edit("f", RECEIVE, ".registers 10", receive, "after")
    return edits, additions


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def audit(stock, patched, edits, additions, lanes_helpers=frozenset()):
    """재조립한 전체 클래스 집합과 순정 헤더·필드·메서드 변경 범위를 검사한다."""
    stock_classes = {f.relative_to(stock) for f in stock.rglob("*.smali")}
    allowed = set(additions)
    check_helpers(additions, lanes_helpers)
    check(not stock_classes.intersection(allowed), "V040 순정 클래스와 V039 도우미 충돌")
    expected = stock_classes | allowed
    found = {f.relative_to(patched) for f in patched.rglob("*.smali")}
    check(found == expected, f"전체 클래스 차이: {sorted(found ^ expected)}")
    actual = set()
    edited = {}
    for f in stock.rglob("*.smali"):
        rel = f.relative_to(stock)
        before = read(f)
        after = read(patched / rel)
        check(METHOD.sub("", before) == METHOD.sub("", after), rel)
        owner = "L" + rel.with_suffix("").as_posix() + ";"
        old, new = [{m.splitlines()[0].split()[-1]: m for m in METHOD.findall(z)}
                    for z in (before, after)]
        check(old.keys() == new.keys(), owner)
        for key, block in old.items():
            if block != new[key]:
                actual.add((owner, key))
                edited.setdefault(owner, set()).add(key)
    check(len(edits) == 11 and actual == edits, actual ^ edits)
    body = method(read(patched / PKG / "Iap2Service.smali"), "<clinit>()V")
    lines = [line.strip() for line in body.splitlines() if line.strip()]
    load, = [i for i, line in enumerate(lines) if "Ljava/lang/System;->loadLibrary(" in line]
    check(lines[load + 1] == "invoke-static {}, Lkr/danpung/dnative/DIap2Bridge;->onIap2AccLoaded()V",
          "복원 DEX Iap2Acc 적재 직후 DIap2Bridge 호출")
    return edited


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT, help="단풍 소스 루트")
    parser.add_argument("--stock", type=Path, required=True, help="비공개 V040 system 디렉터리")
    parser.add_argument("--profile-id", default="hyundai/neev/kor/261103")
    parser.add_argument("--donor", type=Path, required=True, help="검증한 V039 Iap2ServerApp DEX")
    parser.add_argument("--donor-sha256", required=True, help="V039 검증 영수증의 DEX SHA-256")
    parser.add_argument("--lanes-receipt", type=Path, help="V039 java-lanes의 compile-receipt.json")
    parser.add_argument("--lanes-elf", type=Path, help="같은 V039 체인에서 검증한 libDLanes.so")
    parser.add_argument("--carplay-elf", type=Path, help="iAP2 브리지가 배정된 V039 libDCarPlay.so")
    parser.add_argument("--out", type=Path, required=True, help="공개 저장소 밖의 새 작업 디렉터리")
    parser.add_argument("--java", default="java")
    parser.add_argument("--cp", required=True, help="smali 및 baksmali 2.5.2 클래스 경로")
    args = parser.parse_args()
    check(bool(args.lanes_receipt) == bool(args.lanes_elf), "DLanes 도우미 영수증 및 JNI ELF 쌍")
    out = args.out.resolve()
    for deny in (ROOT, args.repo.resolve(), args.stock.resolve()):
        check(out != deny and deny not in out.parents, "비공개 출력 경로 필요")
    sys.path.insert(0, str(ROOT))
    sys.path.insert(0, str(ROOT / "tools"))
    sys.path.insert(0, str(ROOT / "toolchain/chain"))
    from toolchain.chain import common as chain_common
    from toolchain.chain.dalvik_verify import extract_dex_bytes, verify_app_subset
    from v040_inputs import check_v040_inputs

    check_v040_inputs(args.stock, args.profile_id)
    check(sha(args.donor) == args.donor_sha256, "V039 donor")
    odex = args.stock / "app/Iap2ServerApp.odex"
    fw = args.stock / "framework"
    ipc = hashlib.sha256(extract_dex_bytes(fw / "com.tcc.iap2.odex")).hexdigest()
    check(ipc == IPC_DEX, "iAP2 Binder 인터페이스")
    out.mkdir(exist_ok=False, parents=True)
    chain_common.ensure_case_sensitive_dir(out)
    tools = chain_common.ToolEnv(chain_common.default_cache_dir(), java=str(args.java), smali_cp=args.cp)
    java_opts = chain_common.java_base_opts()
    b_jobs = str(chain_common.baksmali_jobs())

    def tool(cmd, *options):
        if os.name == "nt" and tools.use_smali_daemon():
            if cmd == "a":
                check(len(options) == 3 and options[0] == "-o", options)
                diag = tools.run_smali_daemon("assemble", 17, options[1], options[2])
            elif cmd == "d":
                check(len(options) == 3 and options[0] == "-o", options)
                diag = tools.run_smali_daemon("baksmali-d", 17, int(b_jobs), options[1], options[2])
            elif cmd == "x":
                # options: ("-d", fw, "-b", bcp, "-c", extra, "-o", out_dir, odex)
                opts = list(options)
                dirs, bcp, extra, out_dir = [], "", "", None
                i = 0
                while i < len(opts) - 1:
                    if opts[i] == "-d":
                        dirs.append(str(opts[i + 1])); i += 2
                    elif opts[i] == "-b":
                        bcp = str(opts[i + 1]); i += 2
                    elif opts[i] == "-c":
                        extra = str(opts[i + 1]); i += 2
                    elif opts[i] == "-o":
                        out_dir = opts[i + 1]; i += 2
                    else:
                        check(False, opts)
                odex_arg = opts[-1]
                check(out_dir is not None, opts)
                diag = tools.run_smali_daemon("baksmali-x", 17, int(b_jobs), out_dir, odex_arg,
                                              "\x1f".join(dirs), bcp, extra)
            else:
                check(False, cmd)
            errors = [line for line in diag.splitlines() if line.strip() and not line.startswith("WARNING:")]
            check(not errors, errors[:8])
            return
        if cmd == "a" and os.name == "nt":
            # options: ("-o", out_dex, smali_dir)
            check(len(options) == 3 and options[0] == "-o", options)
            tool_dir = tools.ensure_smali_tool()
            cp = os.pathsep.join([str(tool_dir), args.cp])
            r = subprocess.run([str(args.java), *java_opts, "-cp", cp, "SmaliTool", "assemble", "17",
                                str(options[1]), str(options[2])], capture_output=True)
        else:
            main_class = "org.jf.smali.Main" if cmd == "a" else "org.jf.baksmali.Main"
            jobs = "1" if cmd == "a" else b_jobs
            r = subprocess.run([str(args.java), *java_opts, "-cp", args.cp, main_class, cmd, "-a", "17", "-j", jobs,
                                *map(str, options)], capture_output=True)
        errors = [line for line in (r.stdout + r.stderr).decode(errors="replace").splitlines()
                  if not line.startswith("WARNING:")]
        check(r.returncode == 0 and not errors, errors[:8])

    spec = args.repo / "profiles/hyundai/neev/kor/260902/chain-specs/chain.json"
    boot = json.loads(read(spec))["bootclasspath"]
    check(len(set(boot)) == len(boot) == 16, "BOOTCLASSPATH")

    try:
        def _deodex_stock():
            tool("x", "-d", fw, "-b", ":".join(n + ".odex" for n in boot),
                 "-c", "com.tcc.iap2.odex", "-o", out / "deodex", odex)
            tool("a", "-o", out / "stock.dex", out / "deodex")
            tool("d", "-o", out / "stock", out / "stock.dex")

        with ThreadPoolExecutor(max_workers=2) as pool:
            f_stock = pool.submit(_deodex_stock)
            f_donor = pool.submit(tool, "d", "-o", out / "donor", args.donor)
            f_stock.result()
            f_donor.result()
        lanes_helpers = compiled_lanes_helpers(args.lanes_receipt) if args.lanes_receipt else frozenset()
        edits, additions = prepare(args.repo, out / "donor", out / "stock", out / "patched", lanes_helpers)
        candidate = out / "unverified.dex"
        tool("a", "-o", candidate, out / "patched")
        tool("d", "-o", out / "rebuilt", candidate)
    finally:
        tools.close()
    edited = audit(out / "stock", out / "rebuilt", edits, additions, lanes_helpers)
    elfs = {}
    if args.lanes_elf:
        elfs["libDLanes.so"] = args.lanes_elf
    if args.carplay_elf:
        elfs["libDCarPlay.so"] = args.carplay_elf
    report = verify_app_subset({"Iap2ServerApp": candidate}, args.stock,
                               edited_methods_by_app={"Iap2ServerApp": edited}, jni_specs_by_app={"Iap2ServerApp": elfs})
    check(report["pass"], "Dalvik")
    report["apps"]["Iap2ServerApp"]["dex"] = "Iap2ServerApp.dex"
    report.update(odex_sha256=sha(odex), donor_sha256=sha(args.donor),
                  ipc_dex_sha256=ipc, dex_sha256=sha(candidate),
                  patched_smali_sha256=tree_digest(out / "rebuilt"), edits=sorted(edits),
                  added_class_count=len(additions))
    (out / "audit.json").write_bytes((json.dumps(report, indent=2) + "\n").encode("utf-8"))
    candidate.rename(out / "Iap2ServerApp.dex")
    print(report["dex_sha256"], len(edits), len(additions))


if __name__ == "__main__":
    main()
