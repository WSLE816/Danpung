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
WIRELESS_SO = "libDWireless.so"
WIRELESS_JNI = ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeDecide", "(IIIIIJJ)I")
WIRELESS_ROWS = [WIRELESS_JNI, ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeEvaluate", "(IIII[IJJ)J"),
                               ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeFields", "(IIII[C)[B"),
                               ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativePacket", "(IIII[B)[B")]


def compiled_lanes_helpers(receipt):
    """V039 영수증에서 iAP2 프로세스에 배정된 브리지와 내부 클래스만 선택한다."""
    files = json.loads(read(receipt))["smali_sha256"]
    bases = ("kr/danpung/dnative/DLanesBridge", "kr/danpung/dnative/DLanesCodec",
             "kr/danpung/dnative/DIap2Bridge")
    required = {base + ".smali" for base in bases}
    check(required <= files.keys(), "DLanes 컴파일 영수증")
    return {Path(n) for n in files if n in required or
            (n.endswith(".smali") and n.startswith(tuple(base + "$" for base in bases)))}


def iap2_helpers(compilation, closure_receipt, donor_sha256, lanes_elf, carplay_elf, wireless_elf=None):
    """차선 JNI가 없는 경우에도 전체 컴파일 목록과 기검증한 V039 입력에 제외 사유를 결속한다."""
    if not compilation or lanes_elf:
        check(not wireless_elf and bool(compilation) == bool(lanes_elf) and (not carplay_elf or compilation),
              "DLanes 도우미 영수증 및 JNI ELF 쌍")
        return compiled_lanes_helpers(compilation) if compilation else frozenset()
    omitted = proven_omissions(closure_receipt, donor_sha256)
    check(carplay_elf and omitted, "iAP2 JNI 증명")
    stages = json.loads(read(closure_receipt))["stages"]
    files = json.loads(read(compilation))["smali_sha256"]
    check(stages["java-lanes"]["pass"] is True and files == stages["java-lanes"]["smali_sha256"],
          "V039 컴파일 영수증 불일치")
    app = "Iap2ServerApp"
    jni = stages["dalvik-verify"]["apps"][app]["jni_bindings"]
    hashes = {"libDCarPlay.so": sha(carplay_elf)}
    owners = {"libDCarPlay.so": ["Lkr/danpung/dnative/DIap2Bridge;"]}
    extra = set()
    if wireless_elf:
        from toolchain.chain.dalvik_verify import read_dpjni_table, _DELETE_ROW, _BINDER_ROW
        table = read_dpjni_table(wireless_elf)
        check(omitted in (WAKE_OMITTED, PENDING_WAKE_OMITTED)
              and table in (WIRELESS_ROWS, [*WIRELESS_ROWS, _DELETE_ROW], [*WIRELESS_ROWS, _DELETE_ROW, _BINDER_ROW])
              and jni.get("matched_registrations", {}).get(WIRELESS_SO) == [list(entry) for entry in WIRELESS_ROWS],
              "V039 iAP2 무선 정책 JNI 서명")
        hashes[WIRELESS_SO] = sha(wireless_elf)
        if _BINDER_ROW in table:
            # This process never imports the Binder endpoint. Its proof must
            # come from the independent JAR against this very same ARM DSO.
            binder = stages["dalvik-verify"].get("climate_binder", {})
            built = stages.get("components", {})
            digest = built.get("built_sha256", {}).get("dp-manager/DClimateBinder.jar", "")
            check(binder.get("pass") is True and built.get("pass") is True
                  and re.fullmatch("[0-9a-f]{64}", digest) and binder.get("jar_sha256") == digest
                  and binder.get("elf_sha256") == {WIRELESS_SO: hashes[WIRELESS_SO]}
                  and binder.get("matched_registrations") == {WIRELESS_SO: [list(_BINDER_ROW)]},
                  "독립 DCB1 등록 확인")
        owners[WIRELESS_SO] = [WIRELESS_JNI[0]]
        extra.add(Path(WIRELESS_JNI[0][1:-1] + ".smali"))
    check(jni["pass"] is True and jni["elf_tables"] == sorted(hashes)
          and jni["elf_sha256"] == hashes and jni["matched_owners"] == owners,
          "V039 iAP2 JNI 검증")
    helpers = compiled_lanes_helpers(compilation)
    excluded = {p for p in helpers if p.name.startswith("DLanes")}
    expected = {"DLanesBridge", "DLanesBridge$1", "DLanesBridge$Platform", "DLanesCodec"}
    pruned = stages["usbwifi-existing"]["apps"][app]["closure"]["pruned_classes"]
    # Keep the legacy helper inventory pinned. Only this exact nested class
    # can be added by the paired Java compilation and verified DEX closure.
    observer = "kr/danpung/DanpungLog$FenceWatch.smali"
    metric = "kr/danpung/DanpungIapMetric.smali"
    if metric in files:
        # The accessory process has no lane writer. Prove both its exclusion
        # and the independent metric class against the same V039 compilation.
        writer = "kr/danpung/DanpungLog.smali"
        check(wireless_elf and omitted == PENDING_WAKE_OMITTED
              and all(isinstance(files.get(n), str) and re.fullmatch("[0-9a-f]{64}", files[n])
                      for n in (writer, observer, metric))
              and all("L" + n.removesuffix(".smali") + ";" in pruned for n in (writer, observer))
              and "Lkr/danpung/DanpungIapMetric;" not in pruned,
              "V039 iAP2 계측 및 파일 작성자 제외 확인")
        extra.add(Path(metric))
    elif observer in files:
        defs = ("kr/danpung/DanpungLog.smali", observer)
        check(wireless_elf and all(isinstance(files.get(name), str)
                                   and re.fullmatch("[0-9a-f]{64}", files[name])
                                   and "L" + name.removesuffix(".smali") + ";" not in pruned
                                   for name in defs),
              "V039 로그 작성자 컴파일·폐포 확인")
        extra.add(Path(observer))
    shared = "kr/danpung/dnative/NativeFiles.smali"
    health = "kr/danpung/dnative/NativeFiles$Health.smali"
    store = "kr/danpung/dnative/NativeFiles$Store.smali"
    nested = {path for path in files if path.startswith("kr/danpung/dnative/NativeFiles$")}
    kept = {"DIap2Bridge", "DIap2Bridge$1", "DIap2Bridge$Platform"}
    if nested:
        # The health-only and the newer shared writer layout each require
        # a complete manifest, verified digests and positive closure below.
        check(nested in ({health}, {health, store}) and shared in files, "V039 공용 감시자·저장 도우미 목록")
        expected.remove("DLanesBridge$1")
        kept.remove("DIap2Bridge$1")
    if shared in files:
        for helper in {shared} | nested:
            check(wireless_elf and isinstance(files[helper], str) and re.fullmatch("[0-9a-f]{64}", files[helper])
                  and "L" + helper.removesuffix(".smali") + ";" not in pruned,
                  "V039 iAP2 공용 파일 연산의 컴파일·폐포 확인")
            extra.add(Path(helper))
    check({p.stem for p in excluded} == expected and {p.stem for p in helpers - excluded} == kept
          and {"L" + p.with_suffix("").as_posix() + ";" for p in excluded} <= set(pruned),
          "V039 차선 JNI 제외 목록")
    return (helpers - excluded) | extra


# V039의 정적 메서드 폐포로 제거된 경로만 원래 34개 목록에 역산한다.
# 임의의 부분집합을 받지 않으며, 증명이 없는 단독 이식은 원래 목록을 그대로 요구한다.
OMITTED_HELPERS = frozenset(Path("kr/danpung/" + suffix + ".smali") for suffix in (
    "DanpungPhoneFrame", "usbexisting/DanpungExistingAp$3", "usbexisting/DanpungExistingAp$3$1",
    "usbexisting/DanpungExistingAp$4",
))


# 앱별 대기 콜백으로 분리한 빌드는 익명 클래스의 번호도 달라진다. 기존 34개에
# 역산하지 않고 실제 24개 경로와 다른 세 프로세스의 제외 증명을 모두 검사한다.
WAKE_HELPERS_COUNT = 24
WAKE_HELPERS_SHA256 = "6182b39615e1f86b4d8504e1bfcd4ecfe424d0850899a34376872ba9d6176131"
# 무선 정책과 기록 경계 감시자를 함께 검증한 기부자에서만 이전 Listener를 뺀 목록을 허용한다.
STATE_WAKE_COUNT = 23
STATE_WAKE_SHA256 = "f7c209fd8c81b85095c26865c1eeb0581acd6a79253861c7177498b9f659fd9b"
_AP_PREFIX = "kr/danpung/usbexisting/DanpungExistingAp"
WAKE_OMITTED = frozenset(Path(_AP_PREFIX + "$" + suffix + ".smali") for suffix in (
    "1", "1$1", "2", "AaWork", "DipoWake", "DipoWake$1", "GpmWake", "GpmWake$1", "PendingAa",
    "PpWake", "PpWake$1", "SendFrame",
)) | {Path("kr/danpung/DanpungPhoneFrame.smali")}


# 1.0.5에서 PendingWake가 공통 post를 소유한다. 구형 Listener의 24개와
# 개수가 같아도 제외 클래스와 실제 DEX에 남은 경로는 서로 교환할 수 없다.
PENDING_WAKE_OMITTED = frozenset(Path(_AP_PREFIX + "$" + suffix + ".smali") for suffix in (
    "1", "AaWork", "DipoWake", "GpmWake", "GpmWake$1", "PendingAa", "PpWake", "SendFrame", "VersionRetry",
)) | {Path("kr/danpung/DanpungPhoneFrame.smali")}
IAP_METRIC = Path("kr/danpung/DanpungIapMetric.smali")
# Shared Android descriptor closer removes the two adapters and two
# anonymous classes. This is a separate inventory, never a wildcard.
SHARED_CLOSE_COUNT = 19
SHARED_CLOSE_SHA256 = "e96cf92a551a23a0af05f97b5e5a093b23eb395d3390f1baf7c6dc66efb5d5e7"
IAP_METRIC_COUNT = 23
IAP_METRIC_SHA256 = "ec6f33bf2d6388094343c31dae05d8ecc5e40d520c442ba398d306982d596a93"
PENDING_WAKE_COUNT = 24
PENDING_WAKE_SHA256 = "503797da20fc066ee7ff5e564ff50ca8c92efe9a22909e1be7ff01de3510ef58"


def proven_omissions(receipt, donor_sha256):
    if not receipt:
        return frozenset()
    stages = json.loads(read(receipt))["stages"]
    app = "Iap2ServerApp"
    entry = stages["usbwifi-existing"]["apps"][app]
    dalvik = stages["dalvik-verify"]
    check(dalvik["pass"] is True and entry["dex_sha256"] == donor_sha256 == dalvik["apps"][app]["dex_sha256"],
          "V039 메서드 폐포 DEX 지문")
    closure = entry["closure"]
    proof = closure["soundness"]
    check(proof["pass"] is True and proof["pruned_refs"] == proof["pruned_method_refs"] == 0
          and closure["pruned_methods"], "V039 메서드 폐포 검증")
    removed = set(closure["pruned_classes"])
    if any(t.startswith("L" + _AP_PREFIX + "$") and "Wake" in t for t in removed):
        actual = {t for t in removed if t.startswith("L" + _AP_PREFIX + "$") or t == "Lkr/danpung/DanpungPhoneFrame;"}
        omitted = frozenset(Path(t[1:-1] + ".smali") for t in actual if t.endswith(";"))
        check(len(omitted) == len(actual) and omitted in (WAKE_OMITTED, PENDING_WAKE_OMITTED)
              and actual == {"L" + p.with_suffix("").as_posix() + ";" for p in omitted}, "V039 iAP2 대기 콜백 제외 목록")
        pruned_attach = {m for m in closure["pruned_methods"] if m.startswith("L" + _AP_PREFIX + ";->attach")}
        check(pruned_attach == {"L" + _AP_PREFIX + ";->attach" + role + "(Ljava/lang/Object;)V"
                                for role in ("Gpm", "Pp", "Dipo")}, "V039 iAP2 서비스 역할")
        return omitted
    check({"L" + p.with_suffix("").as_posix() + ";" for p in OMITTED_HELPERS} <= removed,
          "V039 제외 도우미 경로")
    return OMITTED_HELPERS


def check_helpers(additions, lanes_helpers, omitted=frozenset(), verified_added=None):
    paths = set(additions)
    check(len(paths) == len(additions) and lanes_helpers <= paths, "V039 DLanes 도우미 목록")
    if verified_added is not None:
        check(len(paths) == verified_added, "V039 Dalvik 신규 클래스 수")
    check(omitted in (frozenset(), OMITTED_HELPERS, WAKE_OMITTED, PENDING_WAKE_OMITTED) and not paths & omitted, "V039 도우미 제외 집합")
    expected = paths - lanes_helpers
    if omitted == PENDING_WAKE_OMITTED:
        observer = Path("kr/danpung/DanpungLog$FenceWatch.smali")
        metric = IAP_METRIC in lanes_helpers
        required = {Path(WIRELESS_JNI[0][1:-1] + ".smali"), IAP_METRIC if metric else observer,
                    Path("kr/danpung/dnative/NativeFiles.smali")}
        count, digest = ((IAP_METRIC_COUNT, IAP_METRIC_SHA256) if metric
                         else (PENDING_WAKE_COUNT, PENDING_WAKE_SHA256))
        if metric and verified_added == len(lanes_helpers) + SHARED_CLOSE_COUNT:
            count, digest = SHARED_CLOSE_COUNT, SHARED_CLOSE_SHA256
        check(verified_added == len(lanes_helpers) + count and required <= lanes_helpers
              and (not metric or not paths & {observer, Path("kr/danpung/DanpungLog.smali")}),
              "V039 공용 대기 콜백 무선 정책 및 공용 파일 연산 확인")
    elif omitted == WAKE_OMITTED:
        count, digest = WAKE_HELPERS_COUNT, WAKE_HELPERS_SHA256
        if verified_added == len(lanes_helpers) + STATE_WAKE_COUNT:
            check({Path(WIRELESS_JNI[0][1:-1] + ".smali"), Path("kr/danpung/DanpungLog$FenceWatch.smali")}
                  <= lanes_helpers, "V039 무선 정책 및 기록 감시자 확인")
            count, digest = STATE_WAKE_COUNT, STATE_WAKE_SHA256
    else:
        count, digest = LEGACY_HELPERS_COUNT, LEGACY_HELPERS_SHA256
        expected.update(omitted)
    inventory = ("\n".join(sorted(p.as_posix() for p in expected)) + "\n").encode("utf-8")
    check(len(expected) == count and hashlib.sha256(inventory).hexdigest() == digest,
          f"V039 도우미 {count}개 경로")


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


def prepare(repo, donor, stock, output, lanes_helpers=frozenset(), omitted=frozenset(), verified_added=None):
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
    check_helpers(additions, lanes_helpers, omitted, verified_added)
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


def audit(stock, patched, edits, additions, lanes_helpers=frozenset(), omitted=frozenset(), verified_added=None):
    """재조립한 전체 클래스 집합과 순정 헤더·필드·메서드 변경 범위를 검사한다."""
    stock_classes = {f.relative_to(stock) for f in stock.rglob("*.smali")}
    allowed = set(additions)
    check_helpers(additions, lanes_helpers, omitted, verified_added)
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
    parser.add_argument("--closure-receipt", type=Path, help="정적 메서드 제외 시 V039 DEX 검증 영수증")
    parser.add_argument("--lanes-receipt", type=Path, help="V039 java-lanes의 compile-receipt.json")
    parser.add_argument("--lanes-elf", type=Path, help="같은 V039 체인에서 검증한 libDLanes.so")
    parser.add_argument("--carplay-elf", type=Path, help="iAP2 브리지가 배정된 V039 libDCarPlay.so")
    parser.add_argument("--wireless-elf", type=Path, help="무선 정책을 검증한 V039 libDWireless.so")
    parser.add_argument("--out", type=Path, required=True, help="공개 저장소 밖의 새 작업 디렉터리")
    parser.add_argument("--java", default="java")
    parser.add_argument("--cp", required=True, help="smali 및 baksmali 2.5.2 클래스 경로")
    parser.add_argument("--cache", type=Path, help="공개 도구 캐시 (기본: DANPUNG_CACHE 또는 ~/.cache/danpung)")
    args = parser.parse_args()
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
    omitted = proven_omissions(args.closure_receipt, args.donor_sha256)
    lanes_helpers = iap2_helpers(args.lanes_receipt, args.closure_receipt, args.donor_sha256,
                                 args.lanes_elf, args.carplay_elf, args.wireless_elf)
    verified_added = None
    if args.wireless_elf:
        # proven_omissions와 iap2_helpers에서 대조한 동일 DEX의 검증 수만 사용한다.
        app = json.loads(read(args.closure_receipt))["stages"]["dalvik-verify"]["apps"]["Iap2ServerApp"]
        check(app["dex_sha256"] == args.donor_sha256 and app["pass"] is True, "V039 iAP2 Dalvik 지문")
        verified_added = app["added_classes_verified"]
    odex = args.stock / "app/Iap2ServerApp.odex"
    fw = args.stock / "framework"
    ipc = hashlib.sha256(extract_dex_bytes(fw / "com.tcc.iap2.odex")).hexdigest()
    check(ipc == IPC_DEX, "iAP2 Binder 인터페이스")
    out.mkdir(exist_ok=False, parents=True)
    chain_common.ensure_case_sensitive_dir(out)
    tools = chain_common.ToolEnv(args.cache or chain_common.default_cache_dir(), java=str(args.java), smali_cp=args.cp)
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
        edits, additions = prepare(args.repo, out / "donor", out / "stock", out / "patched",
                                   lanes_helpers, omitted, verified_added)
        candidate = out / "unverified.dex"
        tool("a", "-o", candidate, out / "patched")
        tool("d", "-o", out / "rebuilt", candidate)
    finally:
        tools.close()
    edited = audit(out / "stock", out / "rebuilt", edits, additions, lanes_helpers, omitted, verified_added)
    elfs = {}
    if args.lanes_elf:
        elfs["libDLanes.so"] = args.lanes_elf
    if args.carplay_elf:
        elfs["libDCarPlay.so"] = args.carplay_elf
    if args.wireless_elf:
        elfs[WIRELESS_SO] = args.wireless_elf
    report = verify_app_subset({"Iap2ServerApp": candidate}, args.stock,
                               edited_methods_by_app={"Iap2ServerApp": edited}, jni_specs_by_app={"Iap2ServerApp": elfs})
    check(report["pass"], "Dalvik")
    report["apps"]["Iap2ServerApp"]["dex"] = "Iap2ServerApp.dex"
    report.update(odex_sha256=sha(odex), donor_sha256=sha(args.donor),
                  ipc_dex_sha256=ipc, dex_sha256=sha(candidate),
                  patched_smali_sha256=tree_digest(out / "rebuilt"), edits=sorted(edits),
                  added_class_count=len(additions), excluded_helpers=sorted(p.as_posix() for p in omitted))
    (out / "audit.json").write_bytes((json.dumps(report, indent=2) + "\n").encode("utf-8"))
    candidate.rename(out / "Iap2ServerApp.dex")
    print(report["dex_sha256"], len(edits), len(additions))


if __name__ == "__main__":
    main()
