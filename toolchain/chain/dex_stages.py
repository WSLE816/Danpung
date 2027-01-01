"""Stages 2-9: Dalvik DEX035 도우미 컴파일 및 smali 훅 스테이지."""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path
import re
import shutil
import tomllib

import dalvik_verify as dv
import dex_closure
from common import (
    PROFILE_DIR,
    REFRESH_HINT,
    ROOT,
    SPECS_DIR,
    ToolEnv,
    baksmali_d,
    baksmali_x,
    compile_java_to_smali,
    create_lpd,
    dex_classes,
    ensure_case_sensitive_dir,
    java_base_opts,
    md5_file,
    parse_methods,
    read_json,
    require,
    run_cmd,
    sha256_bytes,
    sha256_file,
    smali_a,
    smali_tree_hashes,
    write_json,
)

def _check_assembled_classes(dex_path: Path, edited, added) -> None:
    """최종 Dalvik 검증에 넘길 수정 및 신규 클래스가 실제 조립 DEX에 존재하는지 확인한다."""
    expected = {"L" + path.removesuffix(".smali") + ";" for path in set(edited) | set(added)}
    missing = sorted(expected - dex_classes(dex_path.read_bytes()))
    require(not missing, f"{dex_path.name}: assembled DEX missing classes: {missing}")


def _desc(path_rel: str) -> str:
    return "L" + path_rel.removesuffix(".smali") + ";"


def _repeat_assembly(tools: ToolEnv, smali_dir: Path, dex_path: Path, work: Path) -> None:
    """같은 smali를 한 번 더 조립해 바이트가 다르면 멈춘다. 그래서 끝난 단계의 repeat_assembly는 항상 "identical"이다."""
    repeat = dex_path.with_suffix(".repeat.dex")
    smali_a(tools, smali_dir, repeat, work / "assemble-repeat.log")
    require(dex_path.read_bytes() == repeat.read_bytes(), f"non-deterministic smali assembly for {dex_path.stem}")
    repeat.unlink()


def _close_final_dex(tools: ToolEnv, app: str, new_dir: Path, dex_path: Path, work: Path, baseline, *,
                     edits, added, extra_roots=()) -> dict:
    """앱의 마지막 DEX 조립 단계에서만 호출한다: 전체 후보 조립 -> 바이트코드 폐포 -> 가지치기 -> 재조립·건전성 증명.

    baseline은 단풍 파이프라인 입력에 있던 클래스 디스크립터 전체(100% 보존). 가지칠 것이 없으면 전체 후보가 곧
    최종 DEX이므로 바이트가 폐포 도입 전과 같다. 폐포 요약을 돌려준다.
    """
    full = work / f"{app}.closure-full.dex"
    smali_a(tools, new_dir, full, work / "assemble-full.log")
    full_bytes = full.read_bytes()
    image = dv.DexImage(full_bytes, source=full.name)
    plan = dex_closure.plan_closure(image, baseline, app=app, extra_roots=extra_roots)
    dex_closure.verify_ap_entries(image, plan)
    del image
    if app == "HKMC_DiPO":
        retention = "Lcom/ev6/cpwl/DanpungProjectionOwner$BtRetention;"
        require((retention in plan.retained) == _retain_bluetooth(),
                "unexpected Bluetooth override in installed DEX")
    edited = {_desc(p) for p in edits}
    require(not edited & plan.pruned, f"closure: {app} edited class would be pruned: {sorted(edited & plan.pruned)}")
    require({_desc(p) for p in added} <= plan.injected, f"closure: {app} stage helpers counted as baseline")
    applied = dex_closure.apply_plan_to_smali(plan, new_dir)
    if plan.pruned or plan.stale_members or plan.pruned_methods or plan.pruned_fields:
        smali_a(tools, new_dir, dex_path, work / "assemble.log")
        full.unlink()
    else:
        full.replace(dex_path)
    _repeat_assembly(tools, new_dir, dex_path, work)
    proof = dex_closure.verify_closure_soundness(dex_path.read_bytes(), full_bytes, plan)
    return {**plan.summary(), "removed_smali": len(applied["removed_smali"]), "soundness": proof}


# lanes.iap2-* 진단 전용 앵커. 기본 릴리스 빌드는 모두 넣는다(cp29_rejected_subscription 등 누적 회귀가 요구).
# DANPUNG_DEV_OMIT_IAP2_CPDIAG=1(또는 run_lanes(omit_iap2_cpdiag=True))은 개발용으로만 세 앵커를 빼서 Iap2ServerApp
# 훅을 8개(lanes 5 + usbwifi 3)에서 5개로 줄인다. V040 이식(tools/port_neev040_iap2.py)은 세 앵커를 언제나 다시
# 넣으므로 배포할 ZIP을 만들 때는 켜지 않는다.
IAP2_CPDIAG_HOOKS = ("lanes.iap2-cpdiag-receive", "lanes.iap2-cpdiag-submit", "lanes.iap2-cp-rejected")
DEV_OMIT_IAP2_CPDIAG_ENV = "DANPUNG_DEV_OMIT_IAP2_CPDIAG"


def omit_iap2_cpdiag_requested(explicit: bool | None = None, environ=None) -> bool:
    if explicit is not None:
        return bool(explicit)
    value = (os.environ if environ is None else environ).get(DEV_OMIT_IAP2_CPDIAG_ENV, "")
    require(value in ("", "0", "1"), f"{DEV_OMIT_IAP2_CPDIAG_ENV} must be 0 or 1")
    return value == "1"


def select_managed_hooks(app: str, entries: list[dict], *, omit_iap2_cpdiag: bool = False) -> list[dict]:
    """managed-methods.json의 앱 항목 중 이번 빌드에 넣을 훅. 진단 앵커 제외는 Iap2ServerApp에만 적용된다."""
    if app != "Iap2ServerApp" or not omit_iap2_cpdiag:
        return list(entries)
    ids = {e["id"] for e in entries}
    require(set(IAP2_CPDIAG_HOOKS) <= ids, f"Iap2ServerApp diagnostic anchors missing: {sorted(set(IAP2_CPDIAG_HOOKS) - ids)}")
    return [e for e in entries if e["id"] not in IAP2_CPDIAG_HOOKS]


# --------------------------------------------------------------------------- Stage 2: java-owner
def _check_climate_hello(java_source: str, rust_source: str, digest: str) -> None:
    # A successful Java build alone cannot guarantee a matching DCL hello.
    client = re.findall(r"(?m)^\s*private static final long BUILD_HASH = 0x([0-9a-f]{16})L;$", java_source)
    server = re.findall(r"(?m)^\s*pub const BUILD_HASH: u64 = 0x([0-9a-f]{16});$", rust_source)
    require(client == server == [digest], f"climate HELLO: Java {client} and Rust {server} differ from the sources {digest}. "
            "Run tools/d_native/contract.py")


def _retain_bluetooth() -> bool:
    # The policy is identical in both build tiers. javac drops the writes
    # and DEX closure drops the entire helper when the hook is absent.
    schema = ROOT / "src/d-native/schema/danpung_contract.toml"
    with schema.open("rb") as stream:
        flag = tomllib.load(stream)["settings"]["internal"]["cp_keepbt"]["value"]
    source = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
    switches = re.findall(r"(?m)^\s*static final boolean RETAIN_BT = (true|false);$", source)
    require(flag in ("on", "off") and switches == [str(flag == "on").lower()],
            "Bluetooth retention policy differs between the owner and DCore")
    return flag == "on"


def run_java_owner(tools: ToolEnv, stubs_dir: Path, out_dir: Path) -> dict:
    """DanpungProjectionOwner + kr-cpclimate + kr-cptheme Java -> smali."""
    from d_native import contract
    prov = read_json(stubs_dir / "oem-signatures-provenance.json")
    sources = [ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java",
               ROOT / "src/kr-lanes/NativeFiles.java"]
    sources.extend(sorted((ROOT / "src/kr-cpclimate/java/kr/danpung/cpc").glob("*.java")))
    sources.extend(sorted((ROOT / "src/kr-cpclimate/java/kr/danpung/dnative").glob("*.java")))
    sources.extend(sorted((ROOT / "src/kr-cptheme/java/kr/danpung/cpc").glob("*.java")))
    # Bind the exact compilation input. A second source selector could
    # accidentally validate a file which isn't part of the shipped class set.
    client, = (path for path in sources if path.name == "DCoreClimateClient.java")
    _check_climate_hello(
        client.read_text(encoding="utf-8"),
        (ROOT / "src/d-native/crates/d-common/src/contract_generated.rs").read_text(encoding="utf-8"),
        contract.climate_hash())
    return compile_java_to_smali(
        tools,
        sources,
        out_dir,
        classpath_jar=stubs_dir / "oem-signatures.jar",
        forbidden_stubs=set(prov["selected_authentic_signatures"]),
        # libDCarPlay.so 브리지·DCP2 정책은 3-레지스터 정수 덧셈만 쓰고 xor-int가 없다(조립 후 재검사).
        expand_add_in=("kr/danpung/dnative/DCarPlayBridge", "kr/danpung/cpc/CarPlayPolicy"),
        min_api=18,
    )


# --------------------------------------------------------------------------- Stage 3: owner
_DS_DESC = "Lcom/daudio/app/dipo/service/DipoService;"
# Stock DipoService fields the owner hooks anchor on, per firmware layout. HKMC_DiPO V040 shifted the obfuscated
# names (jo:Z -> jq:Z, the jq lock -> js, hJ -> hL), while V040 still has an unrelated jo:Z. The layout is decided once
# from the full field declarations, never by trying one name and then another.
_DIPO_LAYOUTS = {
    "V039": {
        "signature": (
            f".field private static at:{_DS_DESC}",
            ".field private static final jq:Ljava/lang/Object;",
            ".field private jo:Z",
            ".field private hJ:Z",
            ".field private fH:Lcom/daudio/app/dipo/e/b;",
        ),
        "finished": "jo", "lock": "jq", "night": "hJ",
    },
    "V040": {
        "signature": (
            f".field private static au:{_DS_DESC}",
            ".field private static final js:Ljava/lang/Object;",
            ".field private jq:Z",
            ".field private hL:Z",
            ".field private fI:Lcom/daudio/app/dipo/e/b;",
        ),
        "finished": "jq", "lock": "js", "night": "hL",
    },
}


def _dipo_layout(service_smali: str) -> dict[str, str]:
    """Exactly one firmware layout must match every signature line of DipoService.smali."""
    fields = {line.split(" = ", 1)[0].rstrip() for line in service_smali.splitlines() if line.startswith(".field ")}
    matches = [name for name, spec in _DIPO_LAYOUTS.items() if all(sig in fields for sig in spec["signature"])]
    require(len(matches) == 1, f"owner: DipoService field layout not recognised: {matches}")
    spec = _DIPO_LAYOUTS[matches[0]]
    return {"layout": matches[0], "finished": spec["finished"], "lock": spec["lock"], "night": spec["night"]}


def _replace_once(text: str, anchor: str, replacement: str) -> str:
    require(text.count(anchor) == 1, "Non-unique/missing exact hook anchor: " + anchor[:90])
    return text.replace(anchor, replacement, 1)


# 표 2.4-A: 순정 <clinit>의 유일한 loadLibrary 바로 다음 명령어에 무레지스터 정적 호출을 넣는다.
DCARPLAY_CLINIT_CALL = "Lkr/danpung/dnative/DCarPlayBridge;->onCarPlayAndroidLoaded()V"
DIAP2_CLINIT_CALL = "Lkr/danpung/dnative/DIap2Bridge;->onIap2AccLoaded()V"


def _after_load_library(body: str, library: str, call: str) -> str:
    """const-string vN, "<library>" + System.loadLibrary(vN) 쌍이 <clinit>에 정확히 하나일 때 그 직후에 삽입한다."""
    anchor = re.compile(
        r'^    const-string (v\d+), "' + re.escape(library) + r'"\n\n'
        r"    invoke-static \{\1\}, Ljava/lang/System;->loadLibrary\(Ljava/lang/String;\)V\n", re.M)
    found = list(anchor.finditer(body))
    require(len(found) == 1 and body.count("Ljava/lang/System;->loadLibrary(") == 1,
            f"<clinit>: exactly one loadLibrary(\"{library}\") anchor required, found {len(found)}")
    require(call not in body, f"<clinit>: {call} already present")
    end = found[0].end()
    return body[:end] + "\n    invoke-static {}, " + call + "\n" + body[end:]


def _entry_hook(body: str, code: str) -> str:
    match = re.search(r"^    \.registers \d+\n", body, re.M)
    require(match is not None, "No register declaration")
    return body[:match.end()] + "\n" + code + body[match.end():]


def run_owner(
    tools: ToolEnv,
    stock_dir: Path,
    dipo_r2_dex: Path,
    helper_smali_dir: Path,
    out_dir: Path,
    *,
    propagate: bool = False,
) -> dict:
    """HKMC_DiPO.r2.dex + java-owner smali -> owner/HKMC_DiPO.dex + intermediate delta."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh owner directory required: {out_dir}")
    spec = read_json(SPECS_DIR / "chain.json")["owner"]
    require(sha256_file(dipo_r2_dex) == spec["base_dex_sha256"], "HKMC_DiPO.r2.dex SHA-256 mismatch")

    out_dir.mkdir(parents=True)
    ensure_case_sensitive_dir(out_dir)
    old_dir = out_dir / "smali-old"
    new_dir = out_dir / "smali-new"
    baksmali_d(tools, dipo_r2_dex, old_dir, out_dir / "decompile.log")
    shutil.copytree(old_dir, new_dir)

    helper_desc = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
    cp = "com/daudio/app/dipo/telechips/CarPlayService.smali"
    ds = "com/daudio/app/dipo/service/DipoService.smali"
    br = "com/ev6/cpwl/Bridge.smali"
    tx = "com/ev6/cpwl/TxListener.smali"
    bt = "com/daudio/app/dipo/f/c.smali"
    noti_g = "com/daudio/app/dipo/e/g.smali"
    service = "Lcom/daudio/app/dipo/telechips/CarPlayService;"
    names = _dipo_layout((new_dir / ds).read_text(encoding="utf-8"))
    finished_field, lock_field, night_field = names["finished"], names["lock"], names["night"]

    def invoke(args: str, method: str) -> str:
        return f"    invoke-static {args}, {helper_desc}->{method}\n\n"

    edits: dict[str, list[str]] = {}

    def edit(path: str, method: str, fn) -> None:
        target = new_dir / path
        before = target.read_text(encoding="utf-8")
        table = parse_methods(before)
        require(method in table, f"Missing method {path} {method}")
        changed = fn(table[method])
        require(changed != table[method], f"Empty hook on {path} {method}")
        target.write_text(before.replace(table[method], changed, 1), encoding="utf-8", newline="\n")
        edits.setdefault(path, []).append(method)

    # libCarPlayCore.so is mapped as CarPlayAndroid's DT_NEEDED: bind before the first CarPlay session exists.
    edit(cp, "<clinit>()V", lambda b: _after_load_library(b, "CarPlayAndroid", DCARPLAY_CLINIT_CALL))
    # DiPO samples the physical width for its Activity separately from the
    # stream width. Re-read the OEM LCD profile once at creation only when
    # the current split setting (fy) disagrees with the full-width bit (fx).
    # Never resize a live SurfaceView or overwrite the driver's split setting.
    def refresh_lcd(body: str) -> str:
        lcd = "Lcom/daudio/app/dipo/e/a/i;"
        lcd_field = {"V039": "aj", "V040": "ak"}[names["layout"]]
        svc = "Lcom/daudio/app/dipo/service/DipoService;"
        original = (f"    invoke-virtual {{v1}}, {lcd}->mU()I\n\n"
                    "    move-result v1\n\n    move-object/from16 v0, p0\n")
        require(".registers 62" in body and ".catch" not in body and
                f"    iget-object v1, v0, Lcom/daudio/app/dipo/e/b;->{lcd_field}:{lcd}\n\n" + original in body,
                "owner: unknown CarPlay creation registers")
        # v1 holds the original LCD object. v0, v2 and v3 are scratch here.
        hook = f"""    :danpung_lcd_start
    invoke-static {{}}, Lkr/danpung/dnative/DCarPlayBridge;->displayBound()Z
    move-result v0
    if-eqz v0, :danpung_lcd_done

    invoke-virtual {{v1}}, {lcd}->mY()I
    move-result v2
    const/16 v3, 0xf3
    if-lt v2, v3, :danpung_lcd_done

    invoke-virtual {{v1}}, {lcd}->mZ()I
    move-result v3
    if-lez v3, :danpung_lcd_done
    if-ge v3, v2, :danpung_lcd_done

    invoke-static {{}}, {svc}->bC(){svc}
    move-result-object v0
    if-eqz v0, :danpung_lcd_done
    invoke-static {{v0}}, Lcom/daudio/app/dipo/i/e;->f(Landroid/content/Context;)Z
    move-result v2
    if-eqz v2, :danpung_lcd_done

    invoke-virtual {{v0}}, {svc}->fy()Z
    move-result v2
    invoke-virtual {{v0}}, {svc}->fx()Z
    move-result v3
    if-ne v2, v3, :danpung_lcd_done

    invoke-virtual {{v1}}, {lcd}->nc()V
    :danpung_lcd_end
    .catch Ljava/lang/Exception; {{:danpung_lcd_start .. :danpung_lcd_end}} :danpung_lcd_failure
    goto :danpung_lcd_done

    :danpung_lcd_failure
    move-exception v0

    :danpung_lcd_done
"""
        # mU's returned value (including the OEM early return) is the video
        # width, unlike WindowManager's physical panel size. Publish it before
        # the OEM creates its receiver: SETUP can precede onSessionCreated.
        selected = _replace_once(original, "    move-result v1\n", (
            "    move-result v1\n\n"
            "    invoke-static {v1}, Lkr/danpung/cpc/DanpungTheme;->projectionSelected(I)V\n"))
        return _replace_once(body, original, hook + selected)
    edit("com/daudio/app/dipo/e/b.smali", "l()Z", refresh_lcd)

    # mU drives all widths and both mW enums. The panel fallback can still
    # return 1920 when the physical profile selected 1280 + 640.
    # Only touch its full-width fallback; active, full and split are OEM mm.
    def panel_width(body: str) -> str:
        require(".registers 5" in body and "->isSupportWirelessCarPlay()Z" in body
                and "->fy()Z" in body and "const/16 v0, 0x500" in body,
                "owner: unknown CarPlay LCD width selection")
        original = ("    :cond_3c\n"
                    "    iget v0, v1, Landroid/util/DisplayMetrics;->widthPixels:I\n")
        stock = "Lcom/daudio/app/dipo/e/a/i;"
        hook = original + """
    const/16 v2, 0x780

    if-ne v0, v2, :danpung_panel_done

"""
        for reg, getter in enumerate(("mX", "mY", "mZ"), 1):
            hook += (f"    invoke-virtual {{p0}}, {stock}->{getter}()I\n\n"
                     f"    move-result v{reg}\n\n")
        hook += """    invoke-static {v0, v1, v2, v3}, Lkr/danpung/dnative/DCarPlayBridge;->projectionWidth(IIII)I

    move-result v0

    :danpung_panel_done
"""
        return _replace_once(body, original, hook)
    edit("com/daudio/app/dipo/e/a/i.smali", "mU()I", panel_width)
    edit(cp, "onCreate()V", lambda b: _replace_once(
        b,
        "    invoke-super {p0}, Landroid/app/Service;->onCreate()V\n",
        "    invoke-super {p0}, Landroid/app/Service;->onCreate()V\n\n" + invoke("{p0}", f"attach({service})V"),
    ))
    edit(cp, "onDestroy()V", lambda b: _entry_hook(b, invoke("{p0}", f"destroyed({service})V")))
    # Observe the actual DiPO callbacks only after the original timeout bit and
    # screen state were updated. They carry no peer identity; DPS1 supplies it.
    callback = "com/daudio/app/dipo/service/q.smali"
    def screen_callback(body: str, fn: str) -> str:
        body = _replace_once(body, "    return-void\n",
                             invoke("{p0}", fn+"(Ljava/lang/Object;)V")+"    return-void\n")
        return _entry_hook(body, invoke("{p0}","staleScreenEnd(Ljava/lang/Object;)Z") +
                           "    move-result v0\n\n    if-eqz v0, :danpung_screen_current\n\n"
                           "    return-void\n\n    :danpung_screen_current\n")
    for original, observer in (("onScreenTimeout", "screenTimeout"), ("onScreenStopped", "screenStopped")):
        edit(callback, original+"()V", lambda b, fn=observer: screen_callback(b,fn))
    edit(cp, "onNotifyDecodeFailure(I)V", lambda b: _entry_hook(b, invoke("{p0, p1}", f"screenDecodeFailure({service}I)V")))
    activity = "com/daudio/app/dipo/ui/DipoActivity.smali"
    edit(activity, "onPause()V", lambda b: _entry_hook(b, invoke("{}", "screenPaused()V")))

    def panel_exit(body: str) -> str:
        # OEM state and all early returns converge here. No register, argument
        # or callback data is captured. Only wake the existing DiPO worker.
        return _replace_once(body, "    return-void\n",
                             invoke("{}", "panelChanged()V") + "    return-void\n")

    def panel_call(body: str) -> str:
        # The V040 reference porter interprets every 0x7f...... literal as
        # an APK resource. Spell this exact signed upper bound as ~INT_MIN
        # (same three code units) and keep the original comparison and branch.
        body = _replace_once(body, "    const v0, 0x7fffffff\n\n    if-le p1, v0, ",
                             "    const/high16 v0, -0x80000000\n\n    not-int v0, v0\n\n    if-le p1, v0, ")
        field = "    iput p1, p0, Lcom/daudio/app/dipo/service/i;->mCallStatus:I\n"
        return _replace_once(body, field, field + "\n" + invoke("{}", "panelChanged()V"))

    edit("com/daudio/app/dipo/service/i.smali", "setCallStatus(I)V", panel_call)
    # am(true) sets the first VUI guard and am(false) clears the last one,
    # including the separate Kakao i exit. Do not notify on a skipped store.
    voice = "com/daudio/app/dipo/i/e.smali"
    flag = "Lcom/daudio/app/dipo/i/e;->pM:Z"
    getter = parse_methods((new_dir / voice).read_text(encoding="utf-8"))["it()Z"]
    require(f"    iget-boolean v0, p0, {flag}\n\n    return v0\n" in getter,
            "owner: unknown VUI read")
    store = f"    iput-boolean p1, p0, {flag}\n"
    edit(voice, "am(Z)V", lambda b: _replace_once(b, store, store + "\n" + invoke("{}", "panelChanged()V")))
    for listener, events in (
        ("q", ("onScreenStarted()V",)),                       # timeout flag cleared
        ("al", ("onCallStateChanged(ILjava/lang/String;)V",)), # other BT call
        ("t", ("onAudioFocusChange(I)V",)),                   # music / sound settings
        ("ax", ("onPowerStatusChanged(I)V",)),
        ("ba", ("onRearViewStatusChanged(Z)V", "onCamOffViewChanged(Z)V")),
    ):
        for signature in events:
            edit("com/daudio/app/dipo/service/" + listener + ".smali", signature, panel_exit)
    edit("com/daudio/app/dipo/ui/a.smali", "a(Z)V",
         lambda b: _entry_hook(b,invoke("{p0, p1}","holdScreenEcho(Ljava/lang/Object;Z)Z") +
             "    move-result v0\n\n    if-eqz v0, :danpung_external_screen\n\n"
             "    return-void\n\n    :danpung_external_screen\n"))
    base = "Lcom/daudio/app/dipo/telechips/CarPlay"
    priority, constraint = base+"TransferPriority;", base+"Constraint;"
    change = base+"TransferType;"+priority+constraint*2+"Ljava/lang/String;"
    for method in ("changeModeTakeScreen("+priority+constraint*2+")V",
                   "changeModeBorrowScreen("+priority+constraint+"Ljava/lang/String;)V",
                   "changeModeUntakeScreen()V","changeModeUnborrowScreen(Ljava/lang/String;)V",
                   "changeModeScreen("+change+")V", "requestUI(Ljava/lang/String;)V"):
        edit(cp, method, lambda b: _entry_hook(b, invoke("{}", "screenInterrupted()V")))
    combined = "changeMode("+change*2+(base+"TriState;")*2+base+"SpeechMode;)V"
    edit(cp, combined, lambda b: _entry_hook(b,
         "    invoke-static/range {p1 .. p1}, "+helper_desc+"->screenResourceRequest(Ljava/lang/Object;)V\n\n"))
    def observe_route_start(body: str) -> str:
        # v0..v4 keep the original component array, same Binder and two arguments.
        # Capture the owner's generation before the first IPC; stale replies never arm a retry.
        start = ("    invoke-interface {v1, v0, v2, v3}, Lcom/tcc/iap2/IIap2Service;"
                 "->Iap2SvcStartRouteGuidanceUpdate([Ljava/lang/String;ZZ)Z\n")
        body = _replace_once(body, "    .registers 6\n", "    .registers 9\n")
        return _replace_once(body, start,
            invoke("{p0, v1, v0, v2, v3}", "routeRequest(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/String;ZZ)Ljava/lang/Object;") + "    move-result-object v5\n\n"
            + start + "    move-result v6\n\n    const/4 v7, 0x0\n\n"
            + invoke("{v5, v6, v7}", "routeReply(Ljava/lang/Object;ZZ)Z")
            + "    move-result v7\n\n    if-eqz v7, :danpung_route_complete\n\n"
            + start + "    move-result v6\n\n    const/4 v7, 0x1\n\n"
            + invoke("{v5, v6, v7}", "routeReply(Ljava/lang/Object;ZZ)Z") + "    :danpung_route_complete\n")
    edit("com/daudio/app/dipo/e/b.smali", "M()V", observe_route_start)
    def observe_route_stop(body: str) -> str:
        stop = ("    invoke-interface {v1, v0}, Lcom/tcc/iap2/IIap2Service;"
                "->Iap2SvcStopRouteGuidanceUpdate([Ljava/lang/String;)Z\n")
        normal = "    invoke-static {}, Lcom/daudio/app/dipo/i/e;->jw()Z\n"
        body = _replace_once(body, "    .registers 5\n", "    .registers 7\n")
        body = _replace_once(body, stop,
            invoke("{p0, v1, v0}", "routeStopToken(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/String;)Ljava/lang/Object;")
            + "    move-result-object v4\n\n" + stop + "    move-result v5\n\n"
            + invoke("{v4, v5}", "routeStopResult(Ljava/lang/Object;Z)Z")
            + "    move-result v5\n\n    if-eqz v5, :danpung_route_stop_normal\n\n"
            + "    return-void\n\n    :danpung_route_stop_normal\n")
        return _replace_once(body, normal, invoke("{p0}", "routeStopped(Ljava/lang/Object;)V") + normal)
    edit("com/daudio/app/dipo/e/b.smali", "N()V", observe_route_stop)
    for m_name, h_name in (
        ("onSessionCreated()V", f"created({service})V"),
        ("onSessionStarted(I)V", f"started({service}I)V"),
        ("onSessionFinalized(I)V", f"finalized({service}I)V"),
        ("onSessionFailed()V", f"sessionFailed({service})V"),
    ):
        edit(cp, m_name, lambda b, h=h_name, m=m_name: _entry_hook(
            b, invoke("{p0}" if m.endswith("()V") else "{p0, p1}", h)
        ))
    for m_name, h_name in (
        ("onControllerAdded(Ljava/lang/String;[BLjava/lang/String;I)V", "controllerAdded"),
        ("onControllerRemoved(Ljava/lang/String;)V", "controllerRemoved"),
        ("onControllerDeactivated(Ljava/lang/String;)V", "controllerDeactivated"),
    ):
        edit(cp, m_name, lambda b, h=h_name: _entry_hook(b, invoke("{p0, p1}", f"{h}({service}Ljava/lang/String;)V")))
    edit(
        cp,
        "onTelephony(Lcom/daudio/app/dipo/telechips/CarPlayTelephony;Z)Lcom/daudio/app/dipo/telechips/CarPlayReturn;",
        lambda b: _entry_hook(b, invoke("{p0, p1, p2}", f"telephony({service}Ljava/lang/Object;Z)V")),
    )
    edit(br, "dipoDropNoti(I)Z", lambda b: _entry_hook(b, invoke("{p0}", "callIdentified(I)V")))

    call_route = (
        invoke("{p0, p1, p2}", "callKeyStock(Ljava/lang/Object;II)V")
        + "    invoke-static {}, Lcom/daudio/app/dipo/i/e;->hU()Z\n\n    move-result v0\n\n"
        + "    if-eqz v0, :danpung_cp_stock_call\n\n"
        + "    invoke-static {}, Lcom/daudio/app/dipo/i/e;->ib()Z\n\n    move-result v0\n\n"
        + "    if-eqz v0, :danpung_cp_stock_call\n\n"
        + invoke("{p0, p1, p2}", "openIdlePhone(Landroid/content/Context;II)Z")
        + "    move-result v0\n\n    if-eqz v0, :danpung_cp_stock_call\n\n    return-void\n\n    :danpung_cp_stock_call\n"
    )
    edit(ds, "a(Lcom/daudio/app/dipo/service/DipoService;II)V", lambda b: _entry_hook(b, call_route))

    # Both vehicle split-screen/remote listeners call this synthetic dispatcher.
    # Its private aa(I)V namesake is not their call target. Leave OEM key delivery
    # and iE writes intact; only overlay a confirmed manual next on the HUD argument.
    dipo = "Lcom/daudio/app/dipo/service/DipoService;"
    sender = "Lcom/daudio/app/dipo/e/b;"
    key = "Lcom/daudio/app/dipo/telechips/CarPlayConsumer;"

    def remote_track(body: str) -> str:
        for start_case, stop_case, cond, command in (
                ("76", "92", "80", "ScanNextTrack"), ("92", "af", "9c", "ScanPreviousTrack")):
            start = f"\n    :pswitch_{start_case}\n"
            stop = f"\n    :pswitch_{stop_case}\n"
            before, tail = body.split(start)
            block, after = tail.split(stop)
            begin = f"    :cond_{cond}\n"
            end = f"    invoke-virtual {{v0, v1, v3}}, {sender}->a({key}Z)V\n"
            require(block.count(f"{key}->{command}:") == 2, "owner: unexpected media dispatcher")
            label = ":danpung_hud_" + start_case
            block = _replace_once(block, begin, begin
                + f"    sget-object v0, {key}->{command}:{key}\n\n"
                + f"    invoke-virtual {{v0}}, {key}->getValue()I\n\n    move-result v0\n\n"
                + f"    iget-object v1, p0, {dipo}->mTitleName:Ljava/lang/String;\n\n"
                + invoke("{p0, v1, v0}", "hudRemoteBegin(Ljava/lang/Object;Ljava/lang/String;I)V")
                + f"    {label}_try\n")
            block = _replace_once(block, end, end + f"    {label}_done\n"
                + f"    .catchall {{{label}_try .. {label}_done}} {label}_failed\n\n"
                + invoke("{p0, v2}", "hudNextEnd(Ljava/lang/Object;Z)V"))
            block = block.replace("    goto :goto_22\n", "    goto/16 :goto_22\n")
            block += (f"    {label}_failed\n    move-exception v0\n\n"
                + invoke("{p0, v3}", "hudNextEnd(Ljava/lang/Object;Z)V") + "    throw v0\n\n")
            body = before + start + block + stop + after
        return body

    edit(ds, f"l({dipo}I)V", remote_track)
    consumer_worker = "com/daudio/app/dipo/telechips/CarPlayService$1OnConsumer.smali"
    start_worker = "    invoke-virtual {p0}, Ljava/lang/Thread;->start()V\n"
    def bind_consumer_worker(body: str) -> str:
        # A fingerprinted method must not present Integer.MAX_VALUE as a resource ID to porter.
        body = _replace_once(body, "    const v0, 0x7fffffff\n",
            "    const/16 v0, -0x1\n\n    ushr-int/lit8 v0, v0, 0x1\n")
        return _replace_once(body, start_worker, f"    sget-object v0, {key}->ScanNextTrack:{key}\n\n"
            + f"    invoke-virtual {{v0}}, {key}->getValue()I\n\n    move-result v0\n\n"
            + invoke("{p0, p1, p2, p3, v0}", f"hudConsumerWorker(Ljava/lang/Thread;{service}IZI)V") + start_worker)
    edit(consumer_worker, f"<init>({service}IZ)V", bind_consumer_worker)
    native_result = f"    invoke-static {{v0, v1, v2}}, {service}->access$5700({service}IZ)I\n\n    move-result v0\n"
    edit(consumer_worker, "run()V", lambda b: _replace_once(
        b, native_result, native_result + "\n" + invoke("{p0, v0}", "hudConsumerResult(Ljava/lang/Thread;I)V")))

    def remote_title(body: str) -> str:
        body = _replace_once(body, "    .registers 9\n", "    .registers 10\n")
        validated = "    :cond_51\n"
        body = _replace_once(body, validated, validated
            + invoke("{p0, p1, p2}", "hudPhoneTitle(Ljava/lang/Object;Ljava/lang/String;I)Z")
            + "    move-result v5\n\n")
        flag = f"    iget-boolean v1, p0, {dipo}->iE:Z\n"
        return _replace_once(body, flag, flag + "\n    or-int/2addr v1, v5\n")

    edit(ds, "a(Ljava/lang/String;II)V", remote_title)
    edit(
        cp,
        "onSessionDetails(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/String;Ljava/lang/String;)V",
        lambda b: _entry_hook(
            b,
            f"    invoke-static/range {{p0 .. p4}}, {helper_desc}->details({service}Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[B)V\n\n",
        ),
    )
    status_anchor = "    invoke-virtual {v0, p1}, Landroid/dipo/DiPOManager;->setDiPOConnectStatus(I)V\n"
    edit(ds, "af(I)V", lambda b: _replace_once(b, status_anchor, status_anchor + "\n" + invoke("{p0, p1}", "status(Landroid/content/Context;I)V")))
    edit(ds, "bQ()V", lambda b: _replace_once(
        _replace_once(
            _replace_once(
                b,
                "    :try_start_1\n",
                "    :try_start_1\n    const/4 v0, 0x1\n\n" + invoke("{v0}", "cpStoppingSet(Z)V"),
            ),
            "    :try_end_35\n",
            "\n    const/4 v0, 0x0\n\n" + invoke("{v0}", "cpStoppingSet(Z)V") + "    :try_end_35\n",
        ),
        "    :catchall_37\n    move-exception v0\n",
        "    :catchall_37\n    move-exception v0\n\n    const/4 v1, 0x0\n\n" + invoke("{v1}", "cpStoppingSet(Z)V"),
    ))
    usb_reset_guard = (
        invoke("{}", "skipWirelessUsbReset()Z")
        + "    move-result v0\n\n    if-eqz v0, :danpung_usb_reset_stock\n\n    return-void\n\n    :danpung_usb_reset_stock\n"
    )
    for rm in ("bP(Lcom/daudio/app/dipo/service/DipoService;)V", "cv()V", "cw()V"):
        edit(ds, rm, lambda b, g=usb_reset_guard: _entry_hook(b, g))
    night_lock = f"    sget-object v1, {_DS_DESC}->{lock_field}:Ljava/lang/Object;\n"
    edit(ds, "W(I)V", lambda b: _replace_once(
        _replace_once(
            b,
            night_lock,
            invoke("{p0}", "cpPrepareInitialNightMode(Ljava/lang/Object;)V") + night_lock,
        ),
        "    iput-boolean v5, p0, Lcom/daudio/app/dipo/service/DipoService;->iI:Z\n",
        "    iput-boolean v5, p0, Lcom/daudio/app/dipo/service/DipoService;->iI:Z\n\n" + invoke("{p0, p1}", "cpAutoActivated(Ljava/lang/Object;I)V"),
    ))
    night_mode_anchor = (
        f"    iget-boolean v0, p0, {_DS_DESC}->{night_field}:Z\n\n"
        "    if-ne v0, p1, :cond_35\n"
    )
    # cp_appearance: p1 becomes the effective night (light/dark/auto) before the forced-send check, so stock's
    # duplicate test, its night field and e/b.setNightMode all see one value. No new OEM anchor.
    night_mode_replacement = (
        invoke("{p0, p1}", "cpAppearanceNight(Ljava/lang/Object;Z)Z")
        + "    move-result p1\n\n"
        + invoke("{p0}", "consumeInitialNightMode(Ljava/lang/Object;)Z")
        + "    move-result v0\n\n    if-nez v0, :cond_35\n\n"
        + night_mode_anchor
    )
    for nm in ("setNightMode(Z)V", "a(Lcom/daudio/app/dipo/service/DipoService;Z)V"):
        edit(ds, nm, lambda b, a=night_mode_anchor, r=night_mode_replacement: _replace_once(b, a, r))
    finish = f"    iput-boolean v0, p0, {_DS_DESC}->{finished_field}:Z\n"
    edit(ds, "ct()V", lambda b: _replace_once(b, finish, finish + "\n" + invoke("{p0}", "cpAutoFinalized(Ljava/lang/Object;)V")))
    edit(ds, "cp(Lcom/daudio/app/dipo/service/DipoService;)V", lambda b: _replace_once(
        b,
        "    :cond_138\n    invoke-direct {p0, v1, v2}, Lcom/daudio/app/dipo/service/DipoService;->c(ZI)V\n",
        "    :cond_138\n    invoke-direct {p0, v1, v2}, Lcom/daudio/app/dipo/service/DipoService;->c(ZI)V\n\n" + invoke("{p0}", "cpAutoScreenEnabled(Ljava/lang/Object;)V"),
    ))

    def patch_init_app_state(body: str, screen_hold: str, audio_keep: str, audio_hold: str) -> str:
        screen_start = (
            "    invoke-virtual {p0}, Lcom/daudio/app/dipo/service/DipoService;->fo()Z\n\n"
            f"    move-result v0\n\n    if-eqz v0, :{screen_hold}\n"
        )
        screen_take = (
            "    sget-object v0, Lcom/daudio/app/dipo/service/DipoService;->LOG_TAG:Ljava/lang/String;\n\n"
            '    const-string v1, "updateInitAppState() : Screen TAKE: NiceToHave/AnyTime/AnyTime "\n'
        )
        audio_old = (
            "    invoke-virtual {p0}, Lcom/daudio/app/dipo/service/DipoService;->fp()Z\n\n"
            f"    move-result v0\n\n    if-eqz v0, :{audio_hold}\n"
        )
        audio_new = (
            invoke("{p0}", "cpHoldReconnectAudio(Ljava/lang/Object;)Z")
            + f"    move-result v0\n\n    if-nez v0, :{audio_hold}\n\n"
            + "    invoke-virtual {p0}, Lcom/daudio/app/dipo/service/DipoService;->fp()Z\n\n"
            f"    move-result v0\n\n    if-nez v0, :{audio_keep}\n\n"
            + invoke("{p0}", "cpAllowAutoPlayInit(Ljava/lang/Object;)Z")
            + f"    move-result v0\n\n    if-eqz v0, :{audio_hold}\n"
        )
        body = _replace_once(
            body, screen_start,
            invoke("{p0}", "cpAllowAutoEnterInit(Ljava/lang/Object;)Z")
            + "    move-result v0\n\n    if-nez v0, :danpung_auto_screen_take\n\n"
            + invoke("{p0}", "cpHoldReconnectScreen(Ljava/lang/Object;)Z")
            + f"    move-result v0\n\n    if-nez v0, :{screen_hold}\n\n" + screen_start,
        )
        body = _replace_once(body, screen_take, "    :danpung_auto_screen_take\n" + screen_take)
        return _replace_once(body, audio_old, audio_new)

    edit(ds, "y(Z)V", lambda b: patch_init_app_state(b, "cond_338", "cond_31b", "cond_3b4"))
    edit(ds, "eJ()V", lambda b: patch_init_app_state(b, "cond_30b", "cond_2f4", "cond_321"))

    auto_guard = (
        invoke("{p0}", "allowAuto(Ljava/lang/String;)Z")
        + "    move-result v0\n\n    if-nez v0, :danpung_auto_allowed\n\n    return-void\n\n    :danpung_auto_allowed\n"
    )
    edit(br, "scheduleSppConnect(Ljava/lang/String;)V", lambda b: _entry_hook(b, auto_guard))
    spp_down_detach = (
        invoke("{p0}", "onSppDownDetach(Ljava/lang/String;)Z")
        + "    move-result v0\n\n    if-eqz v0, :danpung_spp_down_stock\n\n"
        + "    invoke-static {}, Lcom/ev6/cpwl/Bridge;->sendDetach()V\n\n    :danpung_spp_down_stock\n"
    )
    edit(br, "onSppDown(Ljava/lang/String;)V", lambda b: _entry_hook(b, spp_down_detach))
    edit(br, "onSppUp(Ljava/lang/String;)V", lambda b: _replace_once(
        _replace_once(
            _entry_hook(b, auto_guard),
            "    sput-object p0, Lcom/ev6/cpwl/Bridge;->sAddr:Ljava/lang/String;",
            invoke("{p0}", "bootstrap(Ljava/lang/String;)V") + "    sput-object p0, Lcom/ev6/cpwl/Bridge;->sAddr:Ljava/lang/String;",
        ),
        "    sput-boolean v0, Lcom/ev6/cpwl/Bridge;->sSession:Z",
        "    sput-boolean v0, Lcom/ev6/cpwl/Bridge;->sSession:Z\n\n" + invoke("{}", "onSppUpAttached()V").rstrip("\n"),
    ))
    edit(tx, "disconnected(I)V", lambda b: _replace_once(
        b,
        "    sput-boolean v3, Lcom/ev6/cpwl/Bridge;->sSession:Z",
        invoke("{}", "keepSessionOnComp4Disconnect()Z")
        + "    move-result v0\n\n    if-nez v0, :danpung_keep_session\n\n"
        + "    sget-boolean v0, Lcom/ev6/cpwl/Bridge;->sSession:Z\n\n"
        + "    sput-boolean v3, Lcom/ev6/cpwl/Bridge;->sSession:Z\n\n"
        + "    if-eqz v0, :danpung_keep_session\n\n"
        + invoke("{}", "afterBtDetach()V") + "\n    :danpung_keep_session",
    ))
    edit(tx, "connected(ILjava/lang/String;)V", lambda b: _replace_once(
        b, "    return-void\n", invoke("{p1}", "onIap2Connected(I)V") + "    return-void\n"
    ))
    edit(br, "startCpClient(Ljava/lang/String;)V", lambda b: _replace_once(
        b,
        "    sget-object v0, Lcom/ev6/cpwl/Bridge;->sAddr:Ljava/lang/String;",
        "    sget-object v0, Lcom/ev6/cpwl/Bridge;->sAddr:Ljava/lang/String;\n\n"
        + invoke("{v0}", "cpClientAddress(Ljava/lang/String;)Ljava/lang/String;") + "    move-result-object v0",
    ))
    if _retain_bluetooth():
        bt_guard = (
            "    if-eqz p1, :danpung_keep_bt_stock\n\n"
            "    invoke-static {}, Lcom/ev6/cpwl/DanpungProjectionOwner$BtRetention;->keep()Z\n\n"
            "    move-result v0\n\n    if-eqz v0, :danpung_keep_bt_stock\n\n"
            "    const/4 v0, 0x1\n\n    invoke-direct {p0, v0}, Lcom/daudio/app/dipo/f/c;->B(I)V\n\n"
            "    return v0\n\n    :danpung_keep_bt_stock\n"
        )
        edit(bt, "g(Z)Z", lambda b: _entry_hook(b, bt_guard))

    # NEMESIS 1.17.2 porter compatibility: avoid literal 0x7fffffff in notify() so Names.TOK does not flag missingRes.
    edit(
        noti_g,
        "notify(IIILcom/tcc/iap2/Iap2NotiMsg;)V",
        lambda b: _replace_once(
            b,
            "    const v1, 0x7fffffff\n",
            "    const/16 v1, -0x1\n\n    ushr-int/lit8 v1, v1, 0x1\n",
        ),
    )

    # U1-B: Replace mid-loop CallStateUpdate (0x1e) dispatch in e/d->a() with a single post-loop
    # dispatch so out-of-order CallUUID-before-Status and status-only delta updates never drop CallerList.
    call_d = "com/daudio/app/dipo/e/d.smali"
    def patch_call_state_post_loop(body: str) -> str:
        body = _replace_once(body, "    .registers 15\n", "    .registers 16\n")
        body = _replace_once(
            body,
            "    const v1, 0x7fffffff\n",
            "    const/16 v1, -0x1\n\n    ushr-int/lit8 v1, v1, 0x1\n",
        )
        body = _replace_once(
            body,
            "    move v1, v2\n\n    :goto_1e\n",
            "    move v1, v2\n\n    const/4 v12, 0x0\n\n    :goto_1e\n",
        )
        body = _replace_once(
            body,
            "    iput-object v0, p0, Lcom/daudio/app/dipo/e/d;->bC:Ljava/lang/String;\n",
            "    iput-object v0, p0, Lcom/daudio/app/dipo/e/d;->bC:Ljava/lang/String;\n\n    or-int/lit8 v12, v12, 0x1\n",
        )
        body = _replace_once(
            body,
            "    iput-object v0, p0, Lcom/daudio/app/dipo/e/d;->mCallerName:Ljava/lang/String;\n",
            "    iput-object v0, p0, Lcom/daudio/app/dipo/e/d;->mCallerName:Ljava/lang/String;\n\n    or-int/lit8 v12, v12, 0x2\n",
        )
        body = _replace_once(
            body,
            "    iput v0, p0, Lcom/daudio/app/dipo/e/d;->bD:I\n",
            "    iput v0, p0, Lcom/daudio/app/dipo/e/d;->bD:I\n\n    or-int/lit8 v12, v12, 0x4\n",
        )
        body = _replace_once(
            body,
            "    iput v0, p0, Lcom/daudio/app/dipo/e/d;->mCallDirection:I\n",
            "    iput v0, p0, Lcom/daudio/app/dipo/e/d;->mCallDirection:I\n\n    or-int/lit8 v12, v12, 0x8\n",
        )
        mid_loop = (
            "    iput-object v0, p0, Lcom/daudio/app/dipo/e/d;->bE:Ljava/lang/String;\n\n"
            "    iget-object v0, p0, Lcom/daudio/app/dipo/e/d;->aH:Lcom/daudio/app/dipo/e/q;\n\n"
            "    if-eqz v0, :cond_5b\n\n"
            "    iget-object v0, p0, Lcom/daudio/app/dipo/e/d;->aH:Lcom/daudio/app/dipo/e/q;\n\n"
            "    iget-object v5, p0, Lcom/daudio/app/dipo/e/d;->bC:Ljava/lang/String;\n\n"
            "    iget-object v6, p0, Lcom/daudio/app/dipo/e/d;->bE:Ljava/lang/String;\n\n"
            "    invoke-interface {v0, v5, v6}, Lcom/daudio/app/dipo/e/q;->a(Ljava/lang/String;Ljava/lang/String;)V\n\n"
            "    iget-object v0, p0, Lcom/daudio/app/dipo/e/d;->aH:Lcom/daudio/app/dipo/e/q;\n\n"
            "    iget-object v5, p0, Lcom/daudio/app/dipo/e/d;->mCallerName:Ljava/lang/String;\n\n"
            "    invoke-interface {v0, v5}, Lcom/daudio/app/dipo/e/q;->m(Ljava/lang/String;)V\n\n"
            "    iget-object v0, p0, Lcom/daudio/app/dipo/e/d;->aH:Lcom/daudio/app/dipo/e/q;\n\n"
            "    iget v5, p0, Lcom/daudio/app/dipo/e/d;->bD:I\n\n"
            "    invoke-interface {v0, v5}, Lcom/daudio/app/dipo/e/q;->s(I)V\n\n"
            "    iget-object v0, p0, Lcom/daudio/app/dipo/e/d;->aH:Lcom/daudio/app/dipo/e/q;\n\n"
            "    iget v5, p0, Lcom/daudio/app/dipo/e/d;->mCallDirection:I\n\n"
            "    invoke-interface {v0, v5}, Lcom/daudio/app/dipo/e/q;->aM(I)V\n"
        )
        body = _replace_once(
            body,
            mid_loop,
            "    iput-object v0, p0, Lcom/daudio/app/dipo/e/d;->bE:Ljava/lang/String;\n\n"
            "    or-int/lit8 v12, v12, 0x10\n",
        )
        post_loop = (
            "    :cond_204\n"
            "    if-eqz v12, :danpung_call_done\n\n"
            "    iget-object v0, p0, Lcom/daudio/app/dipo/e/d;->aH:Lcom/daudio/app/dipo/e/q;\n\n"
            "    if-eqz v0, :danpung_call_done\n\n"
            "    iget-object v1, p0, Lcom/daudio/app/dipo/e/d;->bC:Ljava/lang/String;\n\n"
            "    iget-object v2, p0, Lcom/daudio/app/dipo/e/d;->mCallerName:Ljava/lang/String;\n\n"
            "    iget v3, p0, Lcom/daudio/app/dipo/e/d;->bD:I\n\n"
            "    iget v4, p0, Lcom/daudio/app/dipo/e/d;->mCallDirection:I\n\n"
            "    iget-object v5, p0, Lcom/daudio/app/dipo/e/d;->bE:Ljava/lang/String;\n\n"
            "    move v6, v12\n\n"
            f"    invoke-static/range {{v0 .. v6}}, {helper_desc}->onCpCallStateNoti("
            "Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;IILjava/lang/String;I)V\n\n"
            "    :danpung_call_done\n"
            "    iget-wide v0, p0, Lcom/daudio/app/dipo/e/d;->bF:J\n"
        )
        return _replace_once(
            body,
            "    :cond_204\n    iget-wide v0, p0, Lcom/daudio/app/dipo/e/d;->bF:J\n",
            post_loop,
        )

    edit(call_d, "a(ILcom/tcc/iap2/Iap2NotiMsg;)V", patch_call_state_post_loop)

    for number, field, component, constructor, registers in (
        (1, "addr", 1, "<init>(Ljava/lang/String;)V", 2),
        (2, "addr", 4, "<init>(Ljava/lang/String;)V", 2),
        (3, "a", 3, "<init>(Ljava/lang/String;)V", 2),
        (4, "serial", 5, "<init>(Ljava/lang/String;Ljava/lang/String;)V", 3),
    ):
        queued = f"com/ev6/cpwl/Bridge${number}.smali"
        owner_cls = f"Lcom/ev6/cpwl/Bridge${number};"
        target = new_dir / queued
        text = _replace_once(
            target.read_text(encoding="utf-8"),
            "# instance fields\n",
            "# instance fields\n.field private danpungQueueToken:Ljava/lang/Object;\n\n",
        )
        target.write_text(text, encoding="utf-8", newline="\n")

        def add_token(body: str, o: str = owner_cls, n: int = registers) -> str:
            body = _replace_once(body, f"    .registers {n}\n", f"    .registers {n + 1}\n")
            anchor = "    invoke-direct {p0}, Ljava/lang/Object;-><init>()V\n"
            return _replace_once(
                body, anchor,
                anchor + "\n" + invoke("{}", "queueToken()Ljava/lang/Object;")
                + f"    move-result-object v0\n\n    iput-object v0, p0, {o}->danpungQueueToken:Ljava/lang/Object;\n",
            )

        edit(queued, constructor, add_token)
        edit(queued, "run()V", lambda body, o=owner_cls, f=field, c=component: _entry_hook(
            body,
            f"    iget-object v0, p0, {o}->val${f}:Ljava/lang/String;\n\n"
            f"    iget-object v1, p0, {o}->danpungQueueToken:Ljava/lang/Object;\n\n"
            f"    const/4 v2, 0x{c:x}\n\n"
            + invoke("{v0, v1, v2}", "allowQueued(Ljava/lang/String;Ljava/lang/Object;I)Z")
            + "    move-result v0\n\n    if-nez v0, :danpung_auto_allowed\n\n    return-void\n\n    :danpung_auto_allowed\n",
        ))

    # The BT attach may be posted again for up to one second while DiPO finishes the CarPlay theme reply.
    edit("com/ev6/cpwl/Bridge$2.smali", "run()V", lambda body: _replace_once(
        body, "    :danpung_auto_allowed\n",
        "    :danpung_auto_allowed\n    iget-object v0, p0, Lcom/ev6/cpwl/Bridge$2;->val$addr:Ljava/lang/String;\n\n"
        "    iget-object v1, p0, Lcom/ev6/cpwl/Bridge$2;->danpungQueueToken:Ljava/lang/Object;\n\n"
        + invoke("{p0, v0, v1}", "holdAttach(Ljava/lang/Runnable;Ljava/lang/String;Ljava/lang/Object;)Z")
        + "    move-result v0\n\n    if-eqz v0, :danpung_attach_now\n\n    return-void\n\n    :danpung_attach_now\n"))

    # The queued HFP check already validated its token and saw a live
    # SPP. If no SPP_UP arrived, the upstream branch would only log it.
    def return_spp(body: str) -> str:
        queued = "Lcom/ev6/cpwl/Bridge$1;"
        anchor = '    const-string v2, "SPP already up for "\n'
        require(".registers 5" in body and "->IbtcmIsSppConnectedDevice(Ljava/lang/String;)Z" in body,
                "owner: unknown queued SPP check")
        return _replace_once(body, anchor,
            f"    iget-object v2, p0, {queued}->val$addr:Ljava/lang/String;\n\n"
            f"    iget-object v3, p0, {queued}->danpungQueueToken:Ljava/lang/Object;\n\n"
            + invoke("{v2, v3}", "returnWithSpp(Ljava/lang/String;Ljava/lang/Object;)V") + "\n" + anchor)
    edit("com/ev6/cpwl/Bridge$1.smali", "run()V", return_spp)

    baseline = smali_tree_hashes(old_dir)
    modified = smali_tree_hashes(new_dir)
    require(set(baseline) == set(modified), "owner: unexpected existing class inventory")
    require({n for n in baseline if baseline[n] != modified[n]} == set(edits), "owner: unlisted existing class edit")
    for path, names in sorted(edits.items()):
        a_m = parse_methods((old_dir / path).read_text(encoding="utf-8"))
        b_m = parse_methods((new_dir / path).read_text(encoding="utf-8"))
        require(set(a_m) == set(b_m) and {n for n in a_m if a_m[n] != b_m[n]} == set(names), f"owner: unlisted method edit in {path}")

    added: dict[str, str] = {}
    for p in sorted(helper_smali_dir.rglob("*.smali")):
        rel = p.relative_to(helper_smali_dir).as_posix()
        require(
            re.fullmatch(r"com/ev6/cpwl/DanpungProjectionOwner(?:\$[A-Za-z0-9_]+)?\.smali", rel) is not None
            or re.fullmatch(r"kr/danpung/cpc/[A-Za-z0-9_]+(?:\$[A-Za-z0-9_]+)*\.smali", rel) is not None
            or DCARPLAY_HELPER.fullmatch(rel) is not None or rel in NATIVE_FILE_HELPERS,
            f"owner: foreign helper class {rel}",
        )
        require(rel not in baseline, f"owner: helper collides with OEM class {rel}")
        dest = new_dir / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(p.read_bytes())
        added[rel] = sha256_file(p)
    require("com/ev6/cpwl/DanpungProjectionOwner.smali" in added, "owner: missing DanpungProjectionOwner.smali")

    dex_path = out_dir / "HKMC_DiPO.dex"
    smali_a(tools, new_dir, dex_path, out_dir / "assemble.log")
    _check_assembled_classes(dex_path, edits, added)
    dex_sha = sha256_file(dex_path)
    delta = create_lpd((stock_dir / "app/HKMC_DiPO.odex").read_bytes(), dex_path.read_bytes(), tools.bsdiff_path)
    (out_dir / "HKMC_DiPO.bridge.lpd").write_bytes(delta)
    delta_sha = sha256_bytes(delta)
    if not propagate:
        require(dex_sha == spec["expected_dex_sha256"],
                f"owner HKMC_DiPO.dex SHA-256 mismatch: got {dex_sha}, want {spec['expected_dex_sha256']}. {REFRESH_HINT}")
        require(delta_sha == spec["expected_delta_sha256"],
                f"owner HKMC_DiPO.bridge.lpd SHA-256 mismatch: got {delta_sha}, want {spec['expected_delta_sha256']}. {REFRESH_HINT}")

    shutil.rmtree(old_dir)
    shutil.rmtree(new_dir)
    receipt = {
        "pass": True,
        "dex_sha256": dex_sha,
        "dex_md5": md5_file(dex_path),
        "delta_sha256": delta_sha,
        "existing_classes": len(baseline),
        "added_classes": len(added),
        # DiPO의 마지막 DEX 단계(usbwifi-existing) 폐포가 순정·상위 기반 클래스와 구별할 단풍 주입 목록.
        "injected_classes": sorted(_desc(p) for p in added),
        "edited_classes": sorted(edits),
        "edited_methods": {p: sorted(ms) for p, ms in sorted(edits.items())},
    }
    write_json(out_dir / "owner-receipt.json", receipt)
    return receipt


# --------------------------------------------------------------------------- Stage 4: java-delete
def run_java_delete(tools: ToolEnv, stubs_dir: Path, out_dir: Path) -> dict:
    """DanpungProjectionDelete.java -> smali."""
    prov = read_json(stubs_dir / "oem-signatures-provenance.json")
    return compile_java_to_smali(
        tools,
        [ROOT / "src/kr-projection-delete/DanpungProjectionDelete.java"],
        out_dir,
        classpath_jar=stubs_dir / "oem-signatures.jar",
        forbidden_stubs=set(prov["selected_authentic_signatures"]),
        min_api=18,
    )


# --------------------------------------------------------------------------- Stage 5: delete
DELETE_HOOK = """
    iget-object v0, p0, Lcom/android/settings2/bluetooth/aW;->mContext:Landroid/content/Context;

    invoke-static {v0, p0, p1}, Lcom/android/settings2/bluetooth/DanpungProjectionDelete;->maybeDelete(Landroid/content/Context;Lcom/android/settings2/bluetooth/aW;Ljava/lang/String;)Z

    move-result v0

    if-eqz v0, :danpung_delete_original

    const/4 v0, 0x0

    return v0

    :danpung_delete_original
"""


def run_delete(
    tools: ToolEnv,
    stock_dir: Path,
    btsettings_menu_dex: Path,
    helper_smali_dir: Path,
    out_dir: Path,
    patches_dir: Path,
) -> dict:
    """HKMC_BtSettings.menu.dex + java-delete smali -> HKMC_BtSettings.menu.dc56bcfe.lpd."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh delete directory required: {out_dir}")
    spec = read_json(SPECS_DIR / "chain.json")["delete"]
    require(sha256_file(btsettings_menu_dex) == spec["base_dex_sha256"], "HKMC_BtSettings.menu.dex SHA-256 mismatch")

    out_dir.mkdir(parents=True)
    ensure_case_sensitive_dir(out_dir)
    old_dir = out_dir / "smali-old"
    new_dir = out_dir / "smali-new"
    baksmali_d(tools, btsettings_menu_dex, old_dir, out_dir / "decompile.log")
    shutil.copytree(old_dir, new_dir)

    cls_rel = spec["class_path"]
    method_name = spec["method"]
    target_file = new_dir / cls_rel
    text = target_file.read_text(encoding="utf-8")
    old_m = parse_methods(text)
    require(method_name in old_m, f"delete: missing {cls_rel} {method_name}")
    target_body = old_m[method_name]
    anchor = f".method public {method_name}\n    .registers {spec['registers']}\n"
    require(target_body.startswith(anchor) and "danpung_delete_original" not in target_body, "delete: unexpected method shape")
    changed = target_body.replace(anchor, anchor + DELETE_HOOK, 1)
    require(changed.replace(DELETE_HOOK, "", 1) == target_body, "delete: surrounding code changed")
    edited = text.replace(target_body, changed, 1)
    new_m = parse_methods(edited)
    require(set(new_m) == set(old_m) and {n for n in old_m if old_m[n] != new_m[n]} == {method_name}, "delete: unrelated method changed")
    target_file.write_text(edited, encoding="utf-8", newline="\n")

    added: dict[str, str] = {}
    for p in sorted(helper_smali_dir.rglob("*.smali")):
        rel = p.relative_to(helper_smali_dir).as_posix()
        require(re.fullmatch(r"com/android/settings2/bluetooth/DanpungProjectionDelete(?:\$[A-Za-z0-9_]+)?\.smali", rel) is not None,
                f"delete: foreign helper class {rel}")
        dest = new_dir / rel
        require(not dest.exists(), f"delete: helper collides with OEM class {rel}")
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(p.read_bytes())
        added[rel] = sha256_file(p)

    old_files = smali_tree_hashes(old_dir)
    new_files = smali_tree_hashes(new_dir)
    require(len(old_files) == spec["existing_class_count"], f"delete: expected {spec['existing_class_count']} classes, got {len(old_files)}")
    require(set(new_files) - set(old_files) == set(added), "delete: unexpected added class inventory")
    require({n for n in old_files if old_files[n] != new_files[n]} == {cls_rel}, "delete: unlisted existing class changed")

    dex_path = out_dir / "HKMC_BtSettings.dex"
    closure = _close_final_dex(tools, "HKMC_BtSettings", new_dir, dex_path, out_dir,
                               {_desc(n) for n in old_files}, edits=[cls_rel], added=added)
    kept = {n: h for n, h in added.items() if _desc(n) not in set(closure["pruned_classes"])}
    _check_assembled_classes(dex_path, [cls_rel], kept)
    delta = create_lpd((stock_dir / "app/HKMC_BtSettings.odex").read_bytes(), dex_path.read_bytes(), tools.bsdiff_path)
    patches_dir.mkdir(parents=True, exist_ok=True)
    delta_path = patches_dir / "HKMC_BtSettings.menu.dc56bcfe.lpd"
    delta_path.write_bytes(delta)

    shutil.rmtree(old_dir)
    shutil.rmtree(new_dir)
    receipt = {
        "pass": True,
        "dex_sha256": sha256_file(dex_path),
        "dex_md5": md5_file(dex_path),
        "delta_sha256": sha256_bytes(delta),
        "delta_path": str(delta_path),
        "added_classes": sorted(added),
        "edited_methods": {cls_rel: [method_name]},
        "closure": closure,
        "repeat_assembly": "identical",
    }
    write_json(out_dir / "delete-receipt.json", receipt)
    return receipt


# --------------------------------------------------------------------------- Stage 6: java-lanes
def run_java_lanes(tools: ToolEnv, out_dir: Path) -> dict:
    """src/kr-lanes/stubs -> compile-only jar + src/kr-lanes/*.java -> smali."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh java-lanes directory required: {out_dir}")
    stubs_dir = out_dir / "stubs"
    stub_classes = stubs_dir / "classes"
    stub_classes.mkdir(parents=True)

    stub_names = [
        "android/os/SystemProperties",
        "kr/danpung/dnative/DCarPlayBridge",
        "com/ev6/cpwl/DanpungProjectionOwner",
        "com/google/android/projection/protocol/GalReceiver",
        "com/google/android/projection/protocol/VendorExtensionBase",
    ]
    stub_sources = [ROOT / "src/kr-lanes/stubs" / (n + ".java") for n in stub_names]
    from common import run_cmd
    import zipfile

    run_cmd([
        tools.java, "com.sun.tools.javac.Main",
        "-encoding", "UTF-8", "-source", "7", "-target", "7", "-g:none", "-Xlint:-options",
        "-bootclasspath", tools.android_jar, "-d", stub_classes, *stub_sources,
    ], log_path=stubs_dir / "javac-stubs.log")

    emitted = sorted(p.relative_to(stub_classes).as_posix() for p in stub_classes.rglob("*.class"))
    require(emitted == sorted(n + ".class" for n in stub_names), f"unexpected kr-lanes stub classes: {emitted}")
    stub_jar = stubs_dir / "oem-signatures.jar"
    with zipfile.ZipFile(stub_jar, "x", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for name in stub_names:
            info = zipfile.ZipInfo(name + ".class", (2026, 10, 31, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            z.writestr(info, (stub_classes / (name + ".class")).read_bytes(),
                       compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)

    java_sources = sorted((ROOT / "src/kr-lanes").glob("*.java"))
    require({"DLanesBridge.java", "DLanesCodec.java", "NativeFiles.java"} <= {p.name for p in java_sources},
            "java-lanes: DLanes JNI 브리지 또는 Java 폴백 소스 누락")
    require(len(java_sources) >= 26, f"expected >=26 kr-lanes Java sources, found {len(java_sources)}")
    return compile_java_to_smali(
        tools,
        java_sources,
        out_dir / "compile",
        classpath_jar=stub_jar,
        forbidden_stubs={"L" + n + ";" for n in stub_names},
        required_prefix="Lkr/danpung/",
        expand_add_in=("kr/danpung/DanpungAaSide", "kr/danpung/DanpungLane", "kr/danpung/DanpungNavBridge",
                       "kr/danpung/DanpungProjectionNight", "kr/danpung/DanpungMapTheme",
                       "kr/danpung/DanpungLaneOffer",
                       "kr/danpung/dnative/DIap2Bridge"),
        min_api=18,
    )


# --------------------------------------------------------------------------- Stage 7: lanes
NATIVE_FILE_HELPERS = ("kr/danpung/dnative/NativeFiles.smali",
                       "kr/danpung/dnative/NativeFiles$Health.smali",
                       "kr/danpung/dnative/NativeFiles$Store.smali")

IAP2_HELPER_FILES = (
    *NATIVE_FILE_HELPERS,
    "kr/danpung/dnative/DIap2Bridge.smali",
    "kr/danpung/dnative/DLanesBridge.smali",
    "kr/danpung/dnative/DLanesCodec.smali",
    "kr/danpung/DanpungCpInput.smali",
    "kr/danpung/DanpungIapMetric.smali",
    "kr/danpung/DanpungCpRoute.smali",
    "kr/danpung/DanpungLog.smali",
    # Required by the shared writer class. openWatcher still excludes iAP2.
    "kr/danpung/DanpungLog$FenceWatch.smali",
    "kr/danpung/DanpungPhoneFrame.smali",
    "kr/danpung/DanpungThemeGate.smali",
)

# Exact anchors for non-wide (!bO(), e.g. Casper 800x480) HKMC_GPM hooks from @wp-climate-ax1.
COMPACT_GPM_ANCHORS: dict[str, dict[str, str]] = {
    "lanes.gpm-aa-side-res1080": {
        "anchor": "    :cond_b0\n    const/16 v1, 0x500\n\n    if-gt p1, v1, :cond_c5\n",
        "at": "inside:    :cond_b0\n    const/16 v1, 0x500\n\n    if-gt p1, v1, :cond_c5\n",
    },
    "lanes.gpm-aa-compact-surface": {
        "anchor": (
            "    iget-object v0, p0, Lcom/google/android/projection/sink/ui/MainActivity;->iS:Landroid/view/SurfaceView;\n\n"
            "    const/4 v1, 0x1\n\n"
            "    invoke-virtual {v0, v1}, Landroid/view/SurfaceView;->setZOrderOnTop(Z)V\n\n"
            "    return-void\n"
        ),
        "at": (
            "inside:    iget-object v0, p0, Lcom/google/android/projection/sink/ui/MainActivity;->iS:Landroid/view/SurfaceView;\n\n"
            "    const/4 v1, 0x1\n\n"
            "    invoke-virtual {v0, v1}, Landroid/view/SurfaceView;->setZOrderOnTop(Z)V\n"
        ),
    },
    "lanes.gpm-aa-compact-fallback": {
        "anchor": (
            "    :goto_d7\n"
            "    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession;->mGalReceiver:Lcom/google/android/projection/protocol/GalReceiver;\n\n"
            "    iget-object v0, v0, Lcom/google/android/projection/protocol/GalReceiver;->mDisplay:Lcom/google/android/projection/protocol/VideoSink;\n\n"
            "    invoke-virtual {v0}, Lcom/google/android/projection/protocol/VideoSink;->addSupportedConfiguration()V\n"
        ),
        "at": (
            "inside:    :goto_d7\n"
            "    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession;->mGalReceiver:Lcom/google/android/projection/protocol/GalReceiver;\n\n"
            "    iget-object v0, v0, Lcom/google/android/projection/protocol/GalReceiver;->mDisplay:Lcom/google/android/projection/protocol/VideoSink;\n\n"
            "    invoke-virtual {v0}, Lcom/google/android/projection/protocol/VideoSink;->addSupportedConfiguration()V\n"
        ),
    },
    "lanes.gpm-aa-compact-touch-reg": {
        "anchor": (
            "    invoke-virtual {v1, v0}, Lcom/google/android/projection/protocol/GalReceiver;->registerKeyCodes([I)V\n\n"
            "    invoke-static {}, Lcom/google/android/projection/sink/d/d;->bs()Z\n"
        ),
        "at": "inside:    invoke-virtual {v1, v0}, Lcom/google/android/projection/protocol/GalReceiver;->registerKeyCodes([I)V\n\n",
    },
    "lanes.gpm-aa-compact-vcfg": {
        "anchor": (
            "    invoke-static {v0, v1}, Lcom/google/android/projection/sink/c/k;->d(Ljava/lang/String;Ljava/lang/String;)V\n\n"
            "    iget-object v0, p0, Lcom/google/android/projection/service/GalConnectionSession$5;->this$0:Lcom/google/android/projection/service/GalConnectionSession;\n"
        ),
        "at": "inside:    invoke-static {v0, v1}, Lcom/google/android/projection/sink/c/k;->d(Ljava/lang/String;Ljava/lang/String;)V\n\n",
    },
    "lanes.gpm-aa-compact-touch-scale": {
        "anchor": "    :cond_3\n    invoke-virtual/range {p1 .. p1}, Landroid/view/MotionEvent;->getPointerCount()I\n",
        "at": "inside:    :cond_3\n",
    },
}
# 0.9.7-r3: insert-only hooks for the stock-cluster restore (HKMC_Navi_ExSL) and the AA end order (HKMC_GPM).
# SOUND_ON/SOUND_OFF are received by DanpungStockCluster's own receiver (DanpungTrapBar.attachNaviBar), not by editing
# NaviETCReceiver.onReceive: that stock method carries a 0x7fffffff literal the engine=dex porter would treat as an
# unmapped resource id on NEEV V040.
# They stay outside managed-methods.json (its row count is a pinned contract) but are applied exactly like its
# rows: stock body pin, unique anchor, LF fragment, byte-identical surroundings. They go first in their method
# group, so a shared insertion point (sendClusterParser :sswitch_57, message/a.b entry) runs them before the
# existing gates that may return.
_NAVI_DATA = ("com/mnsoft/navi/e/a.smali", "sendClusterData(I[I[D[Ljava/lang/String;[B)V",
              "442d95e096a48d977d885098ebdf663bc3cbc058ddb89bf44239d942b601f84d")
_NAVI_PARSER = ("com/mnsoft/navi/NativeCall.smali", "sendClusterParser([BI)V",
                "f731c711186fed76f09fa51497d9f0cf9dbfa4ae66acf2e26d478ec58cc63276")
_NAVI_WARN = ("com/mnsoft/navi/message/a.smali", "b(I[I[D[Ljava/lang/String;)V",
              "32cef2557cdddaac5f7a0ae445e3cfcce95f2ced6239d7cc444f11238c459ca6")
_NAVI_LANE = "Lcom/hkmc/cluster/NavigationCluster;->updateLaneInfo([B)V\n"
_NAVI_LANE_DATA = "    invoke-virtual {v1, v0}, " + _NAVI_LANE
_NAVI_LANE_PARSER = "    invoke-virtual {v0, p0}, " + _NAVI_LANE
_NAVI_WARN_CALL = ("    invoke-virtual/range {v0 .. v10}, Lcom/hkmc/cluster/NavigationCluster;"
                   "->updateNaviWarnDist2(IIIIIIIIII)V\n")
_GPM_ROUTE = ("com/google/android/projection/service/GalReceiverService$8.smali",
              "onReceive(Landroid/content/Context;Landroid/content/Intent;)V",
              "e08ec4e5895a2d2efc3eb0c7985c0882ade696de0f4bd84df0e44481ff9af651")
_GPM_CONN = ("com/google/android/projection/service/GalReceiverService$ConnectionHandler.smali",
             "handleMessage(Landroid/os/Message;)V",
             "eba1cdcba8e08a783f097ec0c2bb351c63a53b36fed1d4a43bec1364c24c1d38")
_GRS = "Lcom/google/android/projection/service/GalReceiverService"
_GPM_SENSOR = "com/google/android/projection/protocol/SensorSource"
_GPM_NIGHT = (_GPM_SENSOR + ".smali", "reportNightModeData(Z)V",
              "f81ad38b8525dc0a5d36b4da0ededeaa88cd63df9d0b426209430c9b08ea655f")
_GPM_RECEIVER = "com/google/android/projection/protocol/GalReceiver"
_GPM_AUDIO = "Lkr/danpung/DanpungAaAudio;"
_GPM_SINK = "com/google/android/projection/protocol/AudioSink"
_GPM_PCM_LOAD = f"    iget-object v0, p0, L{_GPM_RECEIVER};->mAudioSinks:[L{_GPM_SINK};\n\n"
_GPM_SINK_LISTENER = f"    iget-object v0, p0, L{_GPM_SINK};->mAudioListener:L{_GPM_SINK}$AudioListener;\n"
_GPM_FOCUS = "com/google/android/projection/sink/audio/AudioFocusManager"
_GPM_REQUEST = (_GPM_FOCUS + ".smali", "handleAudioFocusRequest(I)V",
                "42f6bbf267bd046101e2feb184a28f0abcb8e335f7cd9fe63be81b9f56136f40")
_GPM_FIRST_CALL = ("    :cond_29\n"
                   f"    iget-object v0, p0, L{_GPM_FOCUS};->mUtils:Lcom/google/android/projection/sink/d/d;\n\n")
_GPM_CALL_RESULT = (_GPM_FIRST_CALL
                    + "    invoke-virtual {v0}, Lcom/google/android/projection/sink/d/d;->isCalling()Z\n\n"
                      "    move-result v0\n\n")
_GPM_PRIORITY_CALL = (f"    invoke-direct {{p0}}, L{_GPM_FOCUS};->isCarPlayingHighPrioritySound()Z\n\n"
                      "    move-result v0\n\n")
_GPM_CLOCK = "    invoke-static {}, Landroid/os/SystemClock;->elapsedRealtime()J\n\n    move-result-wide v1\n\n"
_GPM_TBT = "Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;"
_GPM_HUD_LIST = (_GPM_TBT[1:-1] + ".smali", "sendHudList()V",
                 "0d54f818b4b8cddaa1f9bb6c65287fd7eaa4c0e253c97f3c293b9c48e75a0457")
_GPM_HUD_LOAD = f"    iget v1, p0, {_GPM_TBT}->mDisplayType:I\n"
_GPM_NIGHT_START = (_GPM_RECEIVER + ".smali", "initDrivingDataSensors()V",
                    "fb2c890c280bcf3629a593aa09d358b2bcaff639538239dfa0e96b4cc1fa6afd")
# The sole sensor shutdown call is in the existing synchronized AA stop hook.
# Pin both sides, including the sensor body we now leave untouched.
_GPM_SENSOR_SHUTDOWN = "aed6611414e1b1b6287826502cd3926f7d7758f433d817845574096d5e58cd67"
_GPM_NIGHT_STOP = (_GPM_RECEIVER + ".smali", "doStop(Z)V",
                   "f3ff53186ccdf2ae425c7200a7d29993bc5cac0c8c703af3f4bc1060d4d6b37a")
_GPM_NIGHT_OVERRIDE = (_GPM_SENSOR + ".smali", "overrideNightModeData(Ljava/lang/Boolean;)V",
                       "fd0a94589cd6243de72668743f059cd0fba3ce677a4b14207824811528810006")
_GPM_NIGHT_UI = (_GRS[1:] + ".smali", "onConfigurationChanged(Landroid/content/res/Configuration;)V",
                 "3d5e531a7ab6f8da54d69db173c53ba735b5e8766276ccebc3164385f0b0f681")
_GPM_ACTIVITY = "com/google/android/projection/sink/ui/MainActivity"
_GPM_SURFACE = f"    iget-object v1, p0, L{_GPM_ACTIVITY};->iS:Landroid/view/SurfaceView;\n\n"
_GPM_SURFACE_APPLY = (_GPM_SURFACE + "    invoke-virtual {v1, v0}, Landroid/view/View;"
                      "->setLayoutParams(Landroid/view/ViewGroup$LayoutParams;)V\n")


# Inline fragments of the Track 2 hooks. The src/**/*.smali.inc inventory is a pinned contract, so these
# insert-only snippets live here and are applied by name exactly like a hooks/ file.
STOCK_RESTORE_FRAGMENTS: dict[str, str] = {
    # V039 and V040 own separate PCM and AAC arrays. Only expose the PCM pair.
    "gpm-pcm-start": _GPM_PCM_LOAD + f"    invoke-static {{v0}}, {_GPM_AUDIO}->starting([Ljava/lang/Object;)V\n\n",
    "gpm-pcm-ping": (_GPM_PCM_LOAD
                     + f"    iget v1, p0, L{_GPM_RECEIVER};->mGpmStartMode:I\n\n"
                       f"    invoke-static {{v0, v1}}, {_GPM_AUDIO}->pingExpired([Ljava/lang/Object;I)V\n\n"),
    "gpm-pcm-stop": _GPM_PCM_LOAD + f"    invoke-static {{v0}}, {_GPM_AUDIO}->beforeStop([Ljava/lang/Object;)V\n\n",
    "gpm-pcm-play": f"    invoke-static {{p0, p1}}, {_GPM_AUDIO}->playbackStarted(Ljava/lang/Object;I)V\n\n",
    "gpm-pcm-joined": f"    invoke-static {{p0, p1}}, {_GPM_AUDIO}->playbackStopped(Ljava/lang/Object;I)V\n\n",
    # v1:v2 are dead across this first synchronous OEM call-status read.
    "gpm-focus-clock": _GPM_CLOCK,
    "gpm-focus-return": f"    invoke-static {{p1, v1, v2}}, {_GPM_AUDIO}->callChecked(IJ)V\n\n",
    # Stock sends RELEASE to :cond_77 for BOTH results of the second,
    # read-only high-priority query. Reuse dead v1:v2 only after the bypass.
    "gpm-focus-release": (f"    sget v0, L{_GPM_RECEIVER};->AUDIO_FOCUS_RELEASE:I\n\n"
                          "    if-eq p1, v0, :cond_77\n\n" + _GPM_CLOCK),
    "gpm-focus-priority": f"    invoke-static {{p1, v1, v2}}, {_GPM_AUDIO}->priorityChecked(IJ)V\n\n",
    # v2..v4 are dead before the list's initial type check. Only v1 feeds
    # both the current-icon byte and mHudType. Never write back mDisplayType.
    "gpm-hud-icon": (
        f"    iget v2, p0, {_GPM_TBT}->mEvent:I\n"
        f"    iget v3, p0, {_GPM_TBT}->mTurnSide:I\n"
        f"    iget v4, p0, {_GPM_TBT}->mDirection:I\n"
        "    invoke-static {v1, v2, v3, v4}, Lkr/danpung/DanpungTurn;->hudIcon(IIII)I\n"
        "    move-result v1\n"
    ),
    "navi-lane-data-return": "\n    invoke-static {v1, v0}, Lkr/danpung/DanpungLane;->naviDelivered(Ljava/lang/Object;[B)V\n",
    "navi-lane-parser-return": "\n    invoke-static {v0, p0}, Lkr/danpung/DanpungLane;->naviDelivered(Ljava/lang/Object;[B)V\n",
    "navi-warning-return": (
        "\n    invoke-static {p0, p1}, Lkr/danpung/DanpungStandard;->hudMsgStock(I[I)V\n"
    ),
    "navi-stock-cache": (
        "    move v12, v0\n"
        "\n"
        "    const-class v11, Lcom/mnsoft/navi/e/a;\n"
        "\n"
        "    invoke-static/range {v11 .. v17}, Lkr/danpung/DanpungStockCluster;->data(Ljava/lang/Class;ZI[I[D[Ljava/lang/String;[B)V\n"
        "\n"
    ),
    "navi-stock-cache-parser": (
        "    const-class v0, Lcom/mnsoft/navi/NativeCall;\n"
        "\n"
        "    invoke-static {v0, p0}, Lkr/danpung/DanpungStockCluster;->parser(Ljava/lang/Class;[B)V\n"
        "\n"
    ),
    "gpm-oem-sound-route": (
        "    invoke-static {v0, v9}, Lkr/danpung/DanpungNavBridge;->oemSoundOn(Ljava/lang/Object;Z)V\n"
        "\n"
    ),
    # Capture the actual foreground result before stock returns to the
    # previous Activity. v3 is still needed by the stock branch. v4 is scratch.
    "gpm-wireless-leave": (
        f"    iget-object v4, p0, {_GRS}$ConnectionHandler;->this$0:{_GRS};\n\n"
        "    invoke-static {v4, v3}, Lkr/danpung/DanpungAutoProjection;->beforeWirelessLeave(Ljava/lang/Object;Z)V\n\n"
    ),
    "gpm-oem-sound-disconnect": (
        "    invoke-static {v3, v1}, Lkr/danpung/DanpungNavBridge;->oemSoundOn(Ljava/lang/Object;Z)V\n"
        "\n"
    ),
    # V039/V040 share this merge point. v0 is the boxed receiver override
    # (null in automatic mode). The stock log and JNI both consume p1.
    "gpm-night": (
        "    if-nez v0, :danpung_aa_night_ready\n\n"
        "    invoke-static {p0, p1}, Lkr/danpung/DanpungAaNight;->sample(Ljava/lang/Object;Z)Z\n\n"
        "    move-result v2\n\n"
        "    if-nez v2, :danpung_aa_night_ready\n\n"
        "    invoke-static {p1}, Lkr/danpung/DanpungProjectionNight;->forAa(Z)Z\n\n"
        "    move-result p1\n\n"
        "    :danpung_aa_night_ready\n"
    ),
    "gpm-night-start": (
        f"    iget-object v0, p0, L{_GPM_RECEIVER};->mSensors:L{_GPM_SENSOR};\n\n"
        "    invoke-static {p0, v0}, Lkr/danpung/DanpungAaNight;->start(Ljava/lang/Object;Ljava/lang/Object;)V\n\n"
    ),
    "gpm-night-stop": "    invoke-static {v1}, Lkr/danpung/DanpungAaNight;->stop(Ljava/lang/Object;)V\n\n",
    "gpm-night-override": "    invoke-static {p0}, Lkr/danpung/DanpungAaNight;->suspend(Ljava/lang/Object;)V\n\n",
    "gpm-night-ui": (
        "    iget v1, v0, Landroid/content/res/Configuration;->uiMode:I\n\n"
        "    invoke-static {v1}, Lkr/danpung/DanpungAaNight;->changed(I)V\n\n"
    ),
    # Both stock split paths build a new 1240px v0 for the SurfaceView in v1.
    "gpm-aa-split-width": ("    invoke-static {v1, v0}, Lkr/danpung/DanpungAaSide;"
                           "->fitSplitParams(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;)V\n\n"),
}


def check_gpm_sensor_stop(image: dv.DexImage) -> None:
    """An additional caller would leave a live timer if we only guarded GalReceiver.doStop."""
    receiver, sensor = "L" + _GPM_RECEIVER + ";", "L" + _GPM_SENSOR + ";"
    shutdown = (sensor, "shutdown", "()V")
    cancel = ("Lkr/danpung/DanpungAaNight;", "stop", "(Ljava/lang/Object;)V")
    calls = []
    for owner, cls in image.classes.items():
        for (name, proto), m in cls.methods.items():
            if not m.code_off:
                continue
            for pc, op, target in dv._iter_method_ops(image, m.code_off)[1]:
                if target in (cancel, shutdown):
                    calls.append((owner, name, proto, pc, op, target))
    require(len(calls) == 2 and calls[0][:3] == calls[1][:3] == (receiver, "doStop", "(Z)V"),
            f"lanes: unexpected AA sensor shutdown paths: {calls[:4]}")
    first, last = calls
    require(first[4:] == ("static", cancel) and last[4:] == ("virtual", shutdown)
            and last[3] == first[3] + 3, "lanes: AA cancellation must immediately precede sensor shutdown")
    at = image.classes[receiver].methods["doStop", "(Z)V"].code_off + 16 + first[3] * 2
    # Both instructions are DEX 35c with exactly v1 as the argument.
    require(image.data[at:at+2] == b"\x71\x10" and image.data[at+6:at+8] == b"\x6e\x10"
            and image.data[at+4:at+6] == image.data[at+10:at+12] == b"\x01\x00",
            "lanes: AA sensor register changed at shutdown")


def _stock_hook(hook_id: str, target: tuple[str, str, str], fragment: str, anchor: str, at: str) -> dict:
    return {"id": hook_id, "class_path": target[0], "method": target[1], "body_sha256": target[2],
            "fragment": fragment, "anchor": anchor, "at": "inside:" + at}


STOCK_RESTORE_HOOKS: dict[str, tuple[dict, ...]] = {
    "HKMC_Navi_ExSL": (
        _stock_hook("lanes.navi-stock-cache", _NAVI_DATA, "navi-stock-cache",
                    "    invoke-static {}, Lcom/mnsoft/navi/b/i;->projectionRoute()Z\n\n    move-result v0\n\n"
                    "    if-eqz v0, :cond_18\n",
                    "    invoke-static {}, Lcom/mnsoft/navi/b/i;->projectionRoute()Z\n\n    move-result v0\n\n"),
        _stock_hook("lanes.navi-stock-cache-parser", _NAVI_PARSER, "navi-stock-cache-parser",
                    "    :sswitch_57\n    :try_start_57\n"
                    "    invoke-static {}, Lcom/mnsoft/navi/message/a;->al()Lcom/hkmc/cluster/NavigationCluster;\n",
                    "    :sswitch_57\n"),
        # The registers still contain the receiver and F1 on normal return.
        _stock_hook("lanes.navi-lane-data-return", _NAVI_DATA, "navi-lane-data-return",
                    _NAVI_LANE_DATA, _NAVI_LANE_DATA),
        _stock_hook("lanes.navi-lane-parser-return", _NAVI_PARSER, "navi-lane-parser-return",
                    _NAVI_LANE_PARSER, _NAVI_LANE_PARSER),
        # Do not send, gate or synthesize warning distances in the entry hook.
        _stock_hook("lanes.navi-warning-return", _NAVI_WARN, "navi-warning-return",
                    _NAVI_WARN_CALL, _NAVI_WARN_CALL),
    ),
    "HKMC_GPM": (
        _stock_hook("lanes.gpm-pcm-start", (_GPM_RECEIVER + ".smali", "start()V",
                    "8424bd04f20cacf09365be6343021ba003574c3726f9f60393f89741c2869893"),
                    "gpm-pcm-start", "    .registers 4\n\n    const/4 v1, 0x0\n", "    .registers 4\n\n"),
        _stock_hook("lanes.gpm-pcm-ping", (_GPM_RECEIVER + ".smali", "pingTimeOutCallback()V",
                    "4fea02c5e81e85c2d50bb82508d65a9ff0cb13e9bcb321a43da47a6c559caba4"),
                    "gpm-pcm-ping", "    if-eqz v0, :cond_10\n\n"
                    f"    iget-object v0, p0, L{_GPM_RECEIVER};->mByeByeHandler:L{_GPM_RECEIVER}$ByeByeHandler;\n",
                    "    if-eqz v0, :cond_10\n\n"),
        _stock_hook("lanes.gpm-pcm-stop", (_GPM_RECEIVER + ".smali", "stop(Z)V",
                    "61b74f4232abe11bb642ad9ee8fdf500dfbbea7cc80bc7894bc486ca2b05e1ca"),
                    "gpm-pcm-stop", f"    invoke-direct {{p0, p1}}, L{_GPM_RECEIVER};->doStop(Z)V\n", ""),
        _stock_hook("lanes.gpm-pcm-play", (_GPM_SINK + ".smali", "playbackStartCallback(I)V",
                    "a0d0462495d3ddf48fb8764998c6e844a1a16de0744de85b1645240c358e9234"),
                    "gpm-pcm-play", _GPM_SINK_LISTENER, ""),
        _stock_hook("lanes.gpm-pcm-joined", (_GPM_SINK + ".smali", "playbackStopCallback(I)V",
                    "c6f9d08433a19671255bf12b8a9c07764cfeddc34336812d4e70f83d936ff988"),
                    "gpm-pcm-joined", _GPM_SINK_LISTENER, ""),
        _stock_hook("lanes.gpm-focus-clock", _GPM_REQUEST, "gpm-focus-clock", _GPM_CALL_RESULT, _GPM_FIRST_CALL),
        _stock_hook("lanes.gpm-focus-return", _GPM_REQUEST, "gpm-focus-return", _GPM_CALL_RESULT, _GPM_CALL_RESULT),
        _stock_hook("lanes.gpm-focus-release", _GPM_REQUEST, "gpm-focus-release",
                    "    :goto_46\n" + _GPM_PRIORITY_CALL + "    if-eqz v0, :cond_77\n\n"
                    f"    sget v0, L{_GPM_RECEIVER};->AUDIO_FOCUS_RELEASE:I\n\n"
                    "    if-eq p1, v0, :cond_77\n", "    :goto_46\n"),
        _stock_hook("lanes.gpm-focus-priority", _GPM_REQUEST, "gpm-focus-priority",
                    _GPM_PRIORITY_CALL + "    if-eqz v0, :cond_77\n", _GPM_PRIORITY_CALL),
        _stock_hook("lanes.gpm-hud-icon", _GPM_HUD_LIST, "gpm-hud-icon",
                    _GPM_HUD_LOAD + "\n    const/16 v0, 0x40\n", _GPM_HUD_LOAD),
        _stock_hook("lanes.gpm-night-start", _GPM_NIGHT_START, "gpm-night-start",
                    "    if-eqz v0, :cond_9\n\n"
                    f"    iget-object v0, p0, L{_GPM_RECEIVER};->mDrivingDataSensors:Lcom/google/android/projection/sink/b/l;\n",
                    "    if-eqz v0, :cond_9\n\n"),
        _stock_hook("lanes.gpm-night-stop", _GPM_NIGHT_STOP, "gpm-night-stop",
                    f"    iget-object v1, p0, L{_GPM_RECEIVER};->mSensors:L{_GPM_SENSOR};\n\n"
                    f"    invoke-virtual {{v1}}, L{_GPM_SENSOR};->shutdown()V\n",
                    f"    iget-object v1, p0, L{_GPM_RECEIVER};->mSensors:L{_GPM_SENSOR};\n\n"),
        _stock_hook("lanes.gpm-night-override", _GPM_NIGHT_OVERRIDE, "gpm-night-override",
                    f"    iput-object p1, p0, L{_GPM_SENSOR};->mOverrideNightMode:Ljava/lang/Boolean;\n", ""),
        _stock_hook("lanes.gpm-night-ui", _GPM_NIGHT_UI, "gpm-night-ui",
                    "    invoke-super {p0, v0}, Landroid/app/Service;->onConfigurationChanged(Landroid/content/res/Configuration;)V\n\n"
                    f"    sget-object v1, {_GRS};->TAG:Ljava/lang/String;\n",
                    "    invoke-super {p0, v0}, Landroid/app/Service;->onConfigurationChanged(Landroid/content/res/Configuration;)V\n\n"),
        _stock_hook("lanes.gpm-night", _GPM_NIGHT, "gpm-night",
                    "    move-result p1\n\n    :cond_a\n"
                    f"    sget-object v0, L{_GPM_SENSOR};->TAG:Ljava/lang/String;\n",
                    "    move-result p1\n\n    :cond_a\n"),
        _stock_hook("lanes.gpm-oem-sound-route", _GPM_ROUTE, "gpm-oem-sound-route",
                    f"    iget-object v0, p0, {_GRS}$8;->this$0:{_GRS};\n\n"
                    f"    invoke-virtual {{v0, v9}}, {_GRS};->setOemNaviSound(Z)V\n",
                    f"    iget-object v0, p0, {_GRS}$8;->this$0:{_GRS};\n\n"),
        _stock_hook("lanes.gpm-wireless-leave", _GPM_CONN, "gpm-wireless-leave",
                    "    invoke-virtual {v3}, Lcom/google/android/projection/sink/d/d;->cd()Z\n\n"
                    "    move-result v3\n\n    if-eqz v3, :cond_494\n",
                    "    invoke-virtual {v3}, Lcom/google/android/projection/sink/d/d;->cd()Z\n\n"
                    "    move-result v3\n\n"),
        _stock_hook("lanes.gpm-oem-sound-disconnect", _GPM_CONN, "gpm-oem-sound-disconnect",
                    f"    iget-object v3, p0, {_GRS}$ConnectionHandler;->this$0:{_GRS};\n\n"
                    f"    invoke-virtual {{v3, v1}}, {_GRS};->setOemNaviSound(Z)V\n",
                    f"    iget-object v3, p0, {_GRS}$ConnectionHandler;->this$0:{_GRS};\n\n"),
        _stock_hook("lanes.gpm-aa-split-overlay", (_GPM_ACTIVITY + ".smali", "aF()V",
                    "8c9627bc65e83e949f04022a63c8bcbd2cbd6ba96f8ce232b57328fb1c3b862d"),
                    "gpm-aa-split-width", _GPM_SURFACE_APPLY, _GPM_SURFACE),
        _stock_hook("lanes.gpm-aa-split-device", (_GPM_ACTIVITY + ".smali", "aG()V",
                    "4804d1f658fcb5b3770e4f65849aa857a6602c1a4f68d6f76acfb129cab56d9e"),
                    "gpm-aa-split-width", _GPM_SURFACE_APPLY, _GPM_SURFACE),
    ),
}


DCARPLAY_HELPER = re.compile(r"kr/danpung/dnative/DCarPlayBridge(?:\$[A-Za-z0-9_]+)*\.smali")
DAA_HELPER = re.compile(r"kr/danpung/dnative/DAaBridge(?:\$[A-Za-z0-9_]+)*\.smali")
# Iap2ServerApp 전용: HKMC_DiPO에는 DCarPlayBridge만, Iap2ServerApp에는 DIap2Bridge만 들어간다.
DIAP2_HELPER = re.compile(r"kr/danpung/dnative/DIap2Bridge(?:\$[A-Za-z0-9_]+)*\.smali")
IAP2_SERVICE = "com/tcc/iap2server/Iap2Service.smali"


def _apply_iap2_clinit(old_dir: Path, new_dir: Path, edits: dict) -> None:
    """Iap2Service.<clinit>: loadLibrary("Iap2Acc") 직후 DIap2Bridge.onIap2AccLoaded() (libiap2session.so만 바인딩)."""
    target = new_dir / IAP2_SERVICE
    text = target.read_text(encoding="utf-8")
    table = parse_methods(text)
    method = "<clinit>()V"
    require(method in table, f"lanes: missing Iap2ServerApp {IAP2_SERVICE} {method}")
    require(table[method] == parse_methods((old_dir / IAP2_SERVICE).read_text(encoding="utf-8"))[method],
            "lanes: Iap2Service.<clinit> changed before the iAP2 bridge hook")
    changed = _after_load_library(table[method], "Iap2Acc", DIAP2_CLINIT_CALL)
    target.write_text(text.replace(table[method], changed, 1), encoding="utf-8", newline="\n")
    edits.setdefault(IAP2_SERVICE, []).append({
        "method": method,
        "before_sha256": hashlib.sha256(table[method].encode()).hexdigest(),
        "after_sha256": hashlib.sha256(changed.encode()).hexdigest(),
    })


GPM_ONLY_HELPER_FILES = (
    "kr/danpung/DanpungPhoneKey.smali",
    "kr/danpung/DanpungAaAudio.smali",
    "kr/danpung/DanpungAaNight.smali",
    "kr/danpung/DanpungAaClimateClient.smali",
    "kr/danpung/DanpungCarControl.smali",
    "kr/danpung/DanpungCarControl$CarIntent.smali",
    "kr/danpung/DanpungCarControl$GalEvents.smali",
    "kr/danpung/DanpungCcGuard.smali",
    "kr/danpung/DanpungCcGuard$AtomicReplace.smali",
    "kr/danpung/DanpungCcProto.smali",
    "kr/danpung/DanpungAutoProjection.smali",
    "kr/danpung/DanpungAutoProjection$Runtime.smali",
    "kr/danpung/DanpungAutoProjection$Task.smali",
)
GPM_MAIN_WRAPPER = """.method private updateTBTInfo()V
    .registers 3

    const-class v0, Lkr/danpung/DanpungLane;
    monitor-enter v0

    :danpung_owned_try_start
    invoke-direct {p0}, Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;->danpungUpdateTBTInfoOwned()V
    monitor-exit v0
    :danpung_owned_try_end
    .catchall {:danpung_owned_try_start .. :danpung_owned_try_end} :danpung_owned_catch

    return-void

    :danpung_owned_catch
    move-exception v1
    :danpung_owned_unlock_start
    monitor-exit v0
    :danpung_owned_unlock_end
    .catchall {:danpung_owned_unlock_start .. :danpung_owned_unlock_end} :danpung_owned_catch

    throw v1
.end method"""


def _cp_r1_wrapper(signature: str, delegate: str) -> str:
    parameters = 3 if signature.startswith("a(") else 2 if signature.startswith("sendTrip(") else 1
    arguments = ", ".join(f"p{i}" for i in range(parameters))
    guard = ""
    if signature.startswith(("a(", "sendTrip(")):
        guard = ("    invoke-static {}, Lkr/danpung/DanpungCpTurn;->guidanceAllowed()Z\n\n"
                 "    move-result v1\n\n    if-eqz v1, :danpung_cp_write_done\n\n")
    return (
        f".method private {signature}\n"
        f"    .registers {parameters + 2}\n\n"
        "    const-class v0, Lkr/danpung/DanpungCpTurn;\n\n"
        "    monitor-enter v0\n\n"
        "    :danpung_cp_owned_try_start\n"
        f"{guard}    invoke-direct {{{arguments}}}, Lcom/daudio/app/dipo/e/u;->{delegate}\n\n"
        "    :danpung_cp_write_done\n"
        "    monitor-exit v0\n"
        "    :danpung_cp_owned_try_end\n"
        "    .catchall {:danpung_cp_owned_try_start .. :danpung_cp_owned_try_end} :danpung_cp_owned_catch\n\n"
        "    return-void\n\n"
        "    :danpung_cp_owned_catch\n"
        "    move-exception v1\n\n"
        "    :danpung_cp_owned_unlock_start\n"
        "    monitor-exit v0\n"
        "    :danpung_cp_owned_unlock_end\n"
        "    .catchall {:danpung_cp_owned_unlock_start .. :danpung_cp_owned_unlock_end} :danpung_cp_owned_catch\n\n"
        "    throw v1\n"
        ".end method"
    )


def _route_primary_tbt(body: str, role: str) -> str:
    """Route the final OEM call. AA rejects unconfirmed HUD effects, CP retains its own lifecycle."""
    call = "    invoke-virtual/range {v0 .. v9}, Lcom/hkmc/cluster/NavigationCluster;->updateTBTInfo(IIFFIIIII)V\n"
    bridge = "DCarPlayBridge" if role == "cp" else "DAaBridge"
    submit = (f"    invoke-static/range {{v0 .. v9}}, Lkr/danpung/dnative/{bridge};"
              "->submitTbt(Ljava/lang/Object;IIFFIIIII)I\n")
    receipt = {
        "aa": "    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->mainSent(Ljava/lang/Object;)V\n",
        "cp": "    invoke-static {p0}, Lcom/ev6/cpwl/DanpungProjectionOwner;->routeWritten(Ljava/lang/Object;)V\n",
        "aa-clear": "",
    }[role]
    trace = "->tbtCp(IIFFIIIII)V" if role == "cp" else "->tbtAa(IIFFIIIII)V"
    require(body.count(call) == 1 and ":danpung_tbt_" not in body, f"{role}: primary TBT anchor changed")
    head, tail = body.split(call)
    # v5 contains the fifth argument. The two main formatters force it to 0 and release uses -1.
    value = "-0x1" if role == "aa-clear" else "0x0"
    require(head.rstrip().endswith(trace) and f"    const/4 v5, {value}\n" in head,
            f"{role}: primary TBT argument layout changed")
    restore = f"    const/4 v5, {value}\n\n"
    branch = submit + "\n    move-result v5\n\n"
    if role != "cp":
        # We are in a private delegate (not under an inline monitor). A
        # superseded frame must not write either HUD channel or arm arrival.
        branch += ("    if-gez v5, :danpung_tbt_confirmable\n\n"
                   "    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->unconfirmed(Ljava/lang/Object;)V\n"
                   "    return-void\n\n    :danpung_tbt_confirmable\n")
    if receipt:
        require(tail.count(receipt) == 1, f"{role}: missing primary success hook")
        if role == "cp":
            require(0 <= tail.find("DanpungCpTurn;->sent(") < tail.index(receipt)
                    < tail.find("DanpungStandard;->rawDistance()F"), "cp: primary receipt/HUD order changed")
        # 0 = confirmed. A negative result may already have changed the display. It is
        # neither a local retry permit nor a receipt for the new main owner.
        if role == "cp":
            branch += "    if-ltz v5, :danpung_tbt_done\n\n"
        branch += "    if-eqz v5, :danpung_tbt_sent\n\n"
        body = head + branch + restore + call + "\n    :danpung_tbt_sent\n" + tail
        # v1 and v8 still carry the actual icon and bar at both receipts.
        bar = "barCp" if role == "cp" else "barAa"
        confirm = f"    invoke-static {{v1, v8}}, Lkr/danpung/DanpungStandard;->{bar}(II)V\n"
        return body.replace(receipt, receipt + confirm + "\n    :danpung_tbt_done\n" + restore, 1)
    return (head + branch + "    if-lez v5, :danpung_tbt_done\n\n" + restore + call +
            "\n    :danpung_tbt_done\n" + restore + tail)


def _apply_cp_junction_name(old_dir: Path, new_dir: Path, edits: dict) -> None:
    # All three OEM readers use this accessor. Never mutate the cached e/v
    # object. V040 code is generated through the checked field map.
    path = "com/daudio/app/dipo/e/v.smali"
    sig = "e(Lcom/daudio/app/dipo/e/v;)Ljava/lang/String;"
    before = parse_methods((old_dir / path).read_text(encoding="utf-8"))[sig]
    pin = "d0cfb9b5970d5feaf3c0bed599a83b4abc31e4a75c543b9fcf457bc8a4a9d1a5"
    target = new_dir / path
    original = target.read_text(encoding="utf-8")
    require(sha256_bytes(before.encode()) == pin and original.count(before) == 1,
            "DiPO: unexpected junction name accessor")
    after = before.replace(".registers 2", ".registers 4").replace(
        "    return-object v0",
        "    iget v1, p0, Lcom/daudio/app/dipo/e/v;->DM:I\n\n"
        "    iget-object v2, p0, Lcom/daudio/app/dipo/e/v;->DL:Ljava/lang/String;\n\n"
        "    invoke-static {p0, v1, v2, v0}, Lkr/danpung/DanpungCpTurn;->junctionName"
        "(Ljava/lang/Object;ILjava/lang/String;Ljava/lang/String;)Ljava/lang/String;\n\n"
        "    move-result-object v0\n\n    return-object v0")
    target.write_bytes(original.replace(before, after).encode())
    edits.setdefault(path, []).append({"method": sig, "before_sha256": pin,
                                        "after_sha256": sha256_bytes(after.encode())})


def _cp_preview_icons(text: str, original: dict, rows: list) -> str:
    # The two readers of the short 1..4 selector share one typed adapter.
    # Pass the selected e/v, not the current (different) maneuver. With
    # registers=18 (instance + two arguments) p0 is v15, still a 35c operand.
    selector = "aheadIcon(IIII)I"
    require(sha256_bytes(original[selector].encode()) ==
            "0af6318bf5277336334263b991eda6a1d864dbe8a3f8fae74e6444fcee373700",
            "DiPO: unexpected preview selector")
    table = parse_methods(text)
    for sig, pin, source, dest in (
        ("sendAhead(Ljava/lang/Integer;Lcom/daudio/app/dipo/e/c;)V",
         "34583a3d190bbc55f8c3053045daac512fd1a7c8b50c1b2c85a352c0abbae4da", "v7", "v10"),
        ("sendHud(ILjava/lang/Integer;Lcom/daudio/app/dipo/e/c;)V",
         "fc28de9fc075337649ccbebd3e8862040f08a3fae7dcf7ae0352829b69538f90", "v6", "v0"),
    ):
        require(sha256_bytes(original[sig].encode()) == pin, f"DiPO: changed preview reader {sig}")
        before = table[sig]
        results = [row for row in rows if row["method"] == sig]
        require(len(results) <= 1, f"DiPO: ambiguous preview hook {sig}")
        if not results:
            results.append({"method": sig, "before_sha256": pin})
            rows.extend(results)
        anchor = f"->{selector}\n\n    move-result {dest}\n"
        hook = (f"\n    invoke-static {{p0, {source}, {dest}}}, Lkr/danpung/DanpungCpTurn;"
                f"->aheadIcon(Ljava/lang/Object;Ljava/lang/Object;I)I\n\n    move-result {dest}\n")
        after = _replace_once(before, anchor, anchor + hook)
        text = _replace_once(text, before, after)
        results[0]["after_sha256"] = sha256_bytes(after.encode())
    return text


def _apply_cp_r1_supplement(old_dir: Path, new_dir: Path, edits: dict, spec: dict) -> None:
    path_rel = spec["class_path"]
    original = parse_methods((old_dir / path_rel).read_text(encoding="utf-8"))
    target = new_dir / path_rel
    text = target.read_text(encoding="utf-8")
    table = parse_methods(text)
    rows = edits.setdefault(path_rel, [])
    hooks_dir = ROOT / "src/kr-lanes/hooks"

    def read_frag(name: str) -> str:
        data = (hooks_dir / name).read_text(encoding="utf-8")
        require(data.endswith("\n") and "\r" not in data, f"CP r1 fragment must be LF: {name}")
        return data

    for sig, pin in spec["method_pins"].items():
        require(sig in original and hashlib.sha256(original[sig].encode()).hexdigest() == pin,
                f"CP r1 original method pin mismatch: {sig}")
        body = table[sig]
        before_supp = body

        def replace(old_s: str, new_s: str, label: str) -> None:
            nonlocal body
            require(body.count(old_s) == 1, f"CP r1 exact anchor mismatch: {sig} / {label}")
            body = body.replace(old_s, new_s, 1)

        if sig.startswith("a("):
            for nm in ("projection", "format"):
                sfx = "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;I)" + ("I" if nm == "projection" else "[I")
                replace("Lkr/danpung/DanpungCpStandard;->" + nm + sfx, "Lkr/danpung/DanpungCpTurn;->" + nm + sfx, nm)
            call = "    invoke-virtual/range {v0 .. v9}, Lcom/hkmc/cluster/NavigationCluster;->updateTBTInfo(IIFFIIIII)V\n\n"
            replace(call, call + read_frag("dipo-r1-main-sent.smali.inc"), "main-sent")
            body = _route_primary_tbt(body, "cp")
        elif sig.startswith("laneOne("):
            old_b = (
                "    const/4 v5, 0x5\n\n    if-eq v4, v5, :cond_28\n\n"
                "    const/16 v5, 0x8\n\n    if-ne v4, v5, :cond_4d\n\n"
            )
            replace(old_b, read_frag("dipo-r1-lane-types.smali.inc"), "lane-types")
            old_b2 = (
                "    const/4 v8, 0x5\n\n    if-eq v4, v8, :danpung_raw_type\n\n"
                "    const/16 v8, 0x8\n\n    if-ne v4, v8, :danpung_raw_next\n\n"
            )
            replace(old_b2, "    const/4 v8, 0x4\n\n    if-eq v4, v8, :danpung_raw_type\n\n" + old_b2, "raw-status")
        elif sig == "nT()V":
            replace("    .registers 4\n\n", "    .registers 4\n\n" + read_frag("dipo-r1-reset.smali.inc"), "reset")
        elif sig == "sendHudBlank()V":
            replace("    .registers 5\n\n", "    .registers 5\n\n" + read_frag("dipo-r1-release.smali.inc"), "release")
        elif sig.startswith("sendTrip("):
            call = "    invoke-virtual/range {v0 .. v10}, Lcom/hkmc/cluster/NavigationCluster;->updateTBTSubInfo(FIIIIIIFII)V\n\n"
            replace(call, call + read_frag("dipo-r1-trip-sent.smali.inc"), "trip-sent")

        require(body != before_supp, f"CP r1 empty supplement: {sig}")
        existing = [r for r in rows if r["method"] == sig]
        row = existing[0] if existing else {"method": sig, "before_sha256": pin}
        if not existing:
            rows.append(row)
        if sig in spec["delegates"]:
            delegate = spec["delegates"][sig]
            require(delegate not in table, f"CP r1 delegate already exists: {delegate}")
            header, rest = body.split("\n", 1)
            require(header.endswith(" " + sig), f"CP r1 header mismatch: {sig}")
            delegated = header[:-len(sig)] + delegate + "\n" + rest
            wrapped = _cp_r1_wrapper(sig, delegate)
            text = text.replace(table[sig], wrapped + "\n\n" + delegated, 1)
            rows.append({"method": delegate, "added": True, "after_sha256": hashlib.sha256(delegated.encode()).hexdigest()})
            row["after_sha256"] = hashlib.sha256(wrapped.encode()).hexdigest()
        else:
            text = text.replace(table[sig], body, 1)
            row["after_sha256"] = hashlib.sha256(body.encode()).hexdigest()
    # These three method bodies already passed their individual lane-hook pins.
    # Record only calls that actually returned, on the same cluster instance.
    table=parse_methods(text)
    for sig,call,record in (
        ("applyLanes(Ljava/lang/Object;)V", "invoke-virtual {v0, v2}, Lcom/hkmc/cluster/NavigationCluster;->updateLaneInfo([B)V",
         "invoke-static {v6, v10, v0, v2}, Lkr/danpung/DanpungCpLaneSet;"
         "->finishApply(Ljava/lang/Object;[ILjava/lang/Object;[B)V"),
        ("sendHud(ILjava/lang/Integer;Lcom/daudio/app/dipo/e/c;)V",
         "invoke-virtual {v4, v7}, Lcom/hkmc/cluster/NavigationCluster;->updateTPTurnListNew([B)V",
         "invoke-static {v4, v7}, Lkr/danpung/DanpungCpTurn;->extraSent(Ljava/lang/Object;[B)V"),
        ("sendHudDist(FI)V","invoke-virtual/range {v0 .. v9}, Lcom/hkmc/cluster/NavigationCluster;->updateTBTSubInfo2C(IIIIIIIII)V",
         "invoke-static {v0}, Lkr/danpung/DanpungCpTurn;->distanceSent(Ljava/lang/Object;)V"),
    ):
        existing=[r for r in rows if r["method"]==sig]
        require(len(existing)==1 and sig in table,f"CP HUD receipt owner mismatch: {sig}")
        if sig.startswith("applyLanes("):
            # The cluster call alone is in the protected region. On a
            # thrown OEM call, release the pending array and rethrow it.
            delivery = (
                ":dp_lane_start\n    "+call+"\n    :dp_lane_end\n"
                "    .catchall {:dp_lane_start .. :dp_lane_end} :dp_lane_failed\n\n"
                "    "+record+"\n    goto :dp_lane_ok\n\n"
                "    :dp_lane_failed\n    move-exception v3\n    const/4 v2, 0x0\n"
                "    "+record+"\n    throw v3\n\n    :dp_lane_ok\n"
            )
            body=_replace_once(table[sig],call+"\n",delivery)
        else:
            body=_replace_once(table[sig],call+"\n",call+"\n\n    "+record+"\n")
        if sig.startswith("sendHud("):
            # Select the current HUD glyph before DiPO checks for a repeated
            # list. The original and next turns in the main route are untouched.
            registers = re.findall(r"(?m)^    \.(?:registers|locals) \d+$", body)
            require(len(registers)==1, "CP HUD register declaration changed")
            body = _replace_once(body, registers[0] + "\n", registers[0] + "\n\n"
                    "    invoke-static/range {p0 .. p3}, Lkr/danpung/DanpungCpTurn;"
                    "->hudCurrent(Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;)I\n"
                    "    move-result p1\n")
        text=text.replace(table[sig],body,1)
        existing[0]["after_sha256"]=hashlib.sha256(body.encode()).hexdigest()
    text = _cp_preview_icons(text, original, rows)
    target.write_text(text, encoding="utf-8", newline="\n")


def _apply_gpm_nav_tick_preswitch(old_dir: Path, new_dir: Path, edits: dict) -> None:
    """NEMESIS 1.17.2 porter compatibility: dispatch msg.what == 8 (onUnitTick) before .packed-switch 0x0.

    Restores the stock 8-case .packed-switch 0x0 table (which has duplicate :pswitch_33 targets)
    so porter Merge.java cleanly merges without packed-switch ambiguity.
    """
    path_rel = "com/google/android/projection/sink/navigation/a.smali"
    method_name = "handleMessage(Landroid/os/Message;)V"
    old_table = parse_methods((old_dir / path_rel).read_text(encoding="utf-8"))
    require(method_name in old_table, f"nav_tick_preswitch: missing {path_rel} {method_name}")
    target = new_dir / path_rel
    before = target.read_text(encoding="utf-8")
    table = parse_methods(before)
    body = table[method_name]
    before_sha = hashlib.sha256(body.encode()).hexdigest()

    switch_anchor = (
        "    iget v1, v0, Landroid/os/Message;->what:I\n\n"
        "    packed-switch v1, :pswitch_data_dc\n"
    )
    preswitch_replacement = (
        "    iget v1, v0, Landroid/os/Message;->what:I\n\n"
        "    const/16 v2, 0x8\n\n"
        "    if-ne v1, v2, :danpung_unit_tick_skip\n\n"
        "    iget-object v0, p0, Lcom/google/android/projection/sink/navigation/a;->ei:Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;\n\n"
        "    invoke-virtual {v0}, Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;->onUnitTick()V\n\n"
        "    goto :goto_b\n\n"
        "    :danpung_unit_tick_skip\n"
        "    packed-switch v1, :pswitch_data_dc\n"
    )
    case8_block = (
        "\n    :pswitch_d4\n"
        "    iget-object v0, p0, Lcom/google/android/projection/sink/navigation/a;->ei:Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;\n\n"
        "    invoke-virtual {v0}, Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;->onUnitTick()V\n\n"
        "    goto/16 :goto_b\n"
    )
    table_tail_old = "        :pswitch_c8\n        :pswitch_d4\n    .end packed-switch\n"
    table_tail_new = "        :pswitch_c8\n    .end packed-switch\n"

    changed = _replace_once(body, switch_anchor, preswitch_replacement)
    changed = _replace_once(changed, case8_block, "")
    changed = _replace_once(changed, table_tail_old, table_tail_new)
    target.write_text(before.replace(body, changed, 1), encoding="utf-8", newline="\n")
    edits.setdefault(path_rel, []).append({
        "method": method_name,
        "before_sha256": before_sha,
        "after_sha256": hashlib.sha256(changed.encode()).hexdigest(),
    })


# The fixed wired base inherits four edits from the upstream AA turn table.
# Keep the shipped upstream delta intact. Only the OEM methods (second digest)
# from this build's stock input can replace the upstream methods (first digest).
_GPM_SELECTORS = {
    "setDestinationDisplayType()V": (
        "4ba3bed2cefa4ff0a82388723887efa9e40f6da1b588f6680ec32450dd7b2575",
        "2353ffc02e049adcb890da47da9ddc6723a81d99f4a0c27abe72954bca46ac11",
    ),
    "setRampDisplayType(II)V": (
        "f99c6e510ea039ae05ab89ecbfd7940cf247470fc9aa176504cb069131a95bdd",
        "f951d38ae8c78a5a897f966c7c056a88bd63e882fddcae851ee82f95a6ceba90",
    ),
    "setRoundAboutDisplayType(III)V": (
        "8bd6a8e90e8c62297fc6704af44a680457602edb119e29adb8833f6551f415a8",
        "9b27ebbcd4cd755ba100c5876704c617cb39a25464db3f6f0898a8eb7ee0a94e",
    ),
    "setTurnDisplayType(II)V": (
        "b6c7b51d28118aed549440253221e7eb06537659ceefbd4f272a3a09c36d2235",
        "5f301250b1fb0dee94ca17fb26d789f21b44e5e058d9825905d2bc1843dbc4a4",
    ),
}


def check_gpm_turn_dispatch(image: dv.DexImage) -> None:
    """Restoring the four setters is safe only with the original consumer order."""
    handler = _GPM_TBT.rsplit("/", 1)[0] + "/a;"
    arguments = {
        "access$800": ("II", "setTurnDisplayType"),
        "access$900": ("II", "setRampDisplayType"),
        "access$1100": ("III", "setRoundAboutDisplayType"),
    }
    expected = {
        (_GPM_TBT, method, f"({args})V"): (_GPM_TBT, accessor, f"({_GPM_TBT}{args})V")
        for accessor, (args, method) in arguments.items()
    }
    following = (_GPM_TBT, "access$500", f"({_GPM_TBT})V")
    dispatchers = {caller: 2 if caller[1] == "access$800" else 1 for caller in expected.values()}
    # access$1200 inlines the destination and never enters the private setter.
    dispatchers[(_GPM_TBT, "access$1200", f"({_GPM_TBT})V")] = 1
    correction = ("Lkr/danpung/dnative/DAaBridge;", "turnCorrection", "(III)I")
    owners = []
    seen = set()
    for cls, info in image.classes.items():
        for (method, proto), member in info.methods.items():
            if not member.code_off:
                continue
            caller = cls, method, proto
            calls = dv._iter_method_ops(image, member.code_off)[1]
            for i, (pc, kind, target) in enumerate(calls):
                if target == correction:
                    owners.append((caller, kind, pc))
                elif target in expected:
                    require(expected[target] == caller and kind == "direct" and target not in seen,
                            f"GPM selector caller changed: {caller}")
                    seen.add(target)
                elif target == (_GPM_TBT, "setDestinationDisplayType", "()V"):
                    raise RuntimeError("GPM: destination setter became reachable")
                elif target in dispatchers:
                    require(caller == (handler, "handleMessage", "(Landroid/os/Message;)V")
                            and kind == "static" and i + 1 < len(calls)
                            and calls[i + 1] == (pc + 5, "static", following),
                            f"GPM: selector no longer followed by main update at {caller} {pc}")
                    dispatchers[target] -= 1
    require(seen == expected.keys() and not any(dispatchers.values()), "GPM selector dispatch count changed")
    require(owners == [((_GPM_TBT, "danpungUpdateTBTInfoOwned", "()V"), "static", 8)],
            f"GPM turn correction must run once at the owned entry: {owners}")


def _restore_gpm_selectors(tools, stock_dir, work, new_dir, edits, bcp):
    # Extract only the defining class. No OEM code is stored in the source tree.
    out = work / "stock-turn"
    result = run_cmd([
        tools.java, *java_base_opts(), "-Xmx1024m", "-cp", tools.smali_cp,
        "org.jf.baksmali.Main", "x", "-a", "18", "-j", "1", "-d", stock_dir / "framework",
        "-b", ":".join(n + ".odex" for n in bcp), "--classes", _GPM_TBT,
        "-o", out, stock_dir / "app/HKMC_GPM.odex",
    ], log_path=work / "stock-turn.log")
    require(not (result.stdout + result.stderr).strip(), "GPM: stock selector extraction failed")
    path = _GPM_TBT[1:-1] + ".smali"
    original = parse_methods((out / path).read_text(encoding="utf-8"))
    target = new_dir / path
    text = target.read_text(encoding="utf-8")
    table = parse_methods(text)
    rows = edits[path]
    for method, (base, stock) in _GPM_SELECTORS.items():
        require(sha256_bytes(table[method].encode()) == base and sha256_bytes(original[method].encode()) == stock,
                f"GPM: unexpected selector pair {method}")
        text = text.replace(table[method], original[method], 1)
        rows.append({"method": method, "before_sha256": base, "after_sha256": stock})
    target.write_text(text, encoding="utf-8", newline="\n")


# access$800/900/1100 dispatch immediately to the same owned main update.
# The destination accessor writes OEM 3 directly, with no call to the unused
# setDestinationDisplayType. Do not turn that dormant code into a new event.
# A zero result preserves BOTH fields, and zero in the upper half preserves
# direction for roundabouts. Work registers are dead at entry to the delegate.
_GPM_TURN_FIX = f"""
    iget v0, p0, {_GPM_TBT}->mDisplayType:I
    iget v1, p0, {_GPM_TBT}->mDirection:I
    invoke-static {{p0, v0}}, Lkr/danpung/DanpungNavBridge;->circleInput(Ljava/lang/Object;I)I
    move-result v2
    invoke-static {{v0, v1, v2}}, Lkr/danpung/dnative/DAaBridge;->turnCorrection(III)I

    move-result v0
    if-eqz v0, :danpung_turn_ready
    int-to-char v1, v0
    iput v1, p0, {_GPM_TBT}->mDisplayType:I
    ushr-int/lit8 v0, v0, 0x10
    if-eqz v0, :danpung_turn_ready
    add-int/lit8 v0, v0, -0x1
    iput v0, p0, {_GPM_TBT}->mDirection:I

    :danpung_turn_ready
"""


def _apply_gpm_main_guard(old_dir: Path, new_dir: Path, edits: dict, spec: dict) -> None:
    path_rel = spec["class_path"]
    method_name = spec["method"]
    owned_name = spec["owned_method"]
    old_table = parse_methods((old_dir / path_rel).read_text(encoding="utf-8"))
    require(method_name in old_table and owned_name not in old_table, "main_guard: unexpected GPM methods")
    require(hashlib.sha256(old_table[method_name].encode()).hexdigest() == spec["original_sha256"],
            "main_guard: GPM original method pin mismatch")

    target = new_dir / path_rel
    before = target.read_text(encoding="utf-8")
    table = parse_methods(before)
    body = table[method_name]
    require(body.startswith(f".method private {method_name}\n") and body.count("    .registers 11\n") == 1,
            "main_guard: GPM prototype/registers changed")
    owned = _route_primary_tbt(body, "aa").replace(".method private " + method_name,
                                                    ".method private " + owned_name, 1)
    owned = _replace_once(owned, "    .registers 11\n", "    .registers 11\n" + _GPM_TURN_FIX)
    after = before.replace(body, GPM_MAIN_WRAPPER + "\n\n" + owned, 1)
    release = table["releaseGuidance()V"]
    clear = _route_primary_tbt(release, "aa-clear")
    # An uncertain main clear must not be replayed. Still let this owner
    # release its independent trip and HUD slots after rechecking ownership.
    uncertain = "    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->unconfirmed(Ljava/lang/Object;)V\n"
    clear = _replace_once(clear, uncertain + "    return-void\n", uncertain + """
    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->canClear(Ljava/lang/Object;)Z
    move-result v5
    if-nez v5, :danpung_tbt_done
    return-void
""")
    # Preserve the HUD list, trip and destination as well as the main icon.
    # GPM still ends the phone route immediately in onStatus(INACTIVE).
    guard = "    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->canClear(Ljava/lang/Object;)Z\n"
    clear = _replace_once(clear, guard + "\n    move-result v0\n", """    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->deferRelease(Ljava/lang/Object;)Z
    move-result v0
    if-eqz v0, :danpung_release_now
    return-void

    :danpung_release_now
""" + guard + "\n    move-result v0\n")
    destroy = table["destroy()V"]
    require(destroy == old_table["destroy()V"] and destroy.count("->mClusterService:") == 2,
            "GPM: unexpected manager teardown")
    guarded_destroy = _replace_once(destroy, "    .registers 3\n", """    .registers 3
    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->destroying(Ljava/lang/Object;)V
""")
    after = after.replace(destroy, guarded_destroy, 1)
    # GPM's queue sends the name of the road or the destination right before the main, outside the gate of the main.
    names = []
    for name in ("updateTPCrossroadName(Ljava/lang/String;)V", "updateTPFlexibleDestinationName(Ljava/lang/String;)V"):
        writer = table[name]
        require(writer == old_table[name] and before.count(f"{_GPM_TBT}->{name}") == 1,
                "GPM: unexpected name writer or callers")
        guarded_name = _replace_once(writer, "    .registers 4\n", """    .registers 4

    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->mayDraw(Ljava/lang/Object;)Z
    move-result v0
    if-nez v0, :danpung_name
    return-void

    :danpung_name
""")
        after = after.replace(writer, guarded_name, 1)
        names.append({"method": name, "before_sha256": sha256_bytes(writer.encode()),
                      "after_sha256": sha256_bytes(guarded_name.encode())})
    blank = f"    invoke-direct {{p0}}, {_GPM_TBT}->sendHudBlank()V\n"
    clear = _replace_once(clear, blank, blank +
                          "\n    invoke-static {p0}, Lkr/danpung/DanpungNavBridge;->released(Ljava/lang/Object;)V\n")
    after = after.replace(release, clear, 1)
    # The upstream list defaults a real FORK to straight. All three preview paths
    # use this one selector. Keep its existing result for all other events.
    ahead = table["aheadType(II)I"]
    require(sha256_bytes(ahead.rstrip().encode()) == "82746fb5e629f68559d7096a00972a1f36a676f5dd8758798b594f5026d79113"
            and ahead == old_table["aheadType(II)I"] and "->FORK:" not in ahead
            and "->SLIGHT_TURN:" in ahead and before.count("->aheadType(II)I") == 3,
            "GPM: unexpected ahead selector or callers")
    changed = _replace_once(ahead, "    .registers 5\n", """    .registers 5

    invoke-static {p1, p2}, Lkr/danpung/DanpungNavBridge;->aheadFork(II)I
    move-result v0
    if-eqz v0, :danpung_original_ahead
    return v0
    :danpung_original_ahead
""")
    after = after.replace(ahead, changed, 1)
    # sendHudList was already checked by its hook anchor. Its deduplication
    # key includes v2. Refresh a cached fork before comparing, then record
    # the F2 bytes only after the real cluster call returned successfully.
    hud = table["sendHudList()V"]
    cache = f"    iget v4, p0, {_GPM_TBT}->mHudType:I\n"
    record = "    invoke-static {v7}, Lkr/danpung/DanpungStandard;->hudTurnAa([B)V\n"
    call = "    invoke-virtual {v0, v7}, Lcom/hkmc/cluster/NavigationCluster;->updateTPTurnListNew([B)V\n"
    require(hud.index(cache) < hud.index(record) < hud.index(call), "GPM HUD cache order changed")
    sent = _replace_once(hud, cache,
        "    invoke-static {p0, v2}, Lkr/danpung/DanpungNavBridge;->nextIcon(Ljava/lang/Object;I)I\n"
        "    move-result v2\n\n" + cache)
    sent = _replace_once(_replace_once(sent, record, ""), call, call + "\n" + record)
    after = after.replace(hud, sent, 1)
    target.write_text(after, encoding="utf-8", newline="\n")

    rows = edits[path_rel]
    rows.append({"method": "destroy()V", "before_sha256": sha256_bytes(destroy.encode()),
                 "after_sha256": sha256_bytes(guarded_destroy.encode())})
    rows.extend(names)
    hud_row = next(r for r in rows if r["method"] == "sendHudList()V")
    hud_row["after_sha256"] = sha256_bytes(sent.encode())
    rows.append({"method": "aheadType(II)I", "before_sha256": sha256_bytes(ahead.encode()),
                 "after_sha256": sha256_bytes(changed.encode())})
    release_row = next(r for r in rows if r["method"] == "releaseGuidance()V")
    release_row["after_sha256"] = hashlib.sha256(clear.encode()).hexdigest()
    row = next(r for r in rows if r["method"] == method_name)
    row["after_sha256"] = hashlib.sha256(GPM_MAIN_WRAPPER.encode()).hexdigest()
    rows.append({"method": owned_name, "added": True, "after_sha256": hashlib.sha256(owned.encode()).hexdigest()})


def run_lanes(
    tools: ToolEnv,
    stock_dir: Path,
    base_dex_map: dict[str, Path],
    helper_smali_dir: Path,
    out_dir: Path,
    patches_dir: Path,
    *,
    omit_iap2_cpdiag: bool | None = None,
) -> dict:
    """HKMC_GPM, HKMC_Navi_ExSL, Iap2ServerApp, HKMC_DiPO lanes 변환 및 Navi 최종 .lpd 생성.

    HKMC_Navi_ExSL은 이 단계가 마지막 DEX 조립이므로 여기서 바이트코드 폐포 부분집합을 적용한다. 나머지 세 앱은
    Stage 8(usbwifi-existing) 훅이 lanes·owner 도우미를 더 쓰므로 주입 목록(`injected_classes`)만 넘긴다.
    """
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh lanes directory required: {out_dir}")
    omit_cpdiag = omit_iap2_cpdiag_requested(omit_iap2_cpdiag)
    out_dir.mkdir(parents=True)
    ensure_case_sensitive_dir(out_dir)
    ported_dir = out_dir / "ported"
    ported_dir.mkdir()

    mm = read_json(PROFILE_DIR / "managed-methods.json")
    anchors_doc = read_json(SPECS_DIR / "lanes-anchors.json")
    chain_spec = read_json(SPECS_DIR / "chain.json")
    hooks_dir = ROOT / "src/kr-lanes/hooks"

    all_helper_files = sorted(p.relative_to(helper_smali_dir).as_posix() for p in helper_smali_dir.rglob("*.smali"))
    gpm_only_set = set(GPM_ONLY_HELPER_FILES)
    gpm_only_set.update(n for n in all_helper_files if n.startswith((
        "kr/danpung/DanpungRoutePolicy", "kr/danpung/DanpungRouteFilter",
        "kr/danpung/DanpungAaRoute", "kr/danpung/DanpungArrival",
    )))
    for rel in all_helper_files:
        text = (helper_smali_dir / rel).read_text(encoding="utf-8")
        if (dex_closure.helper_process(_desc(rel)) == "HKMC_GPM"
                or DAA_HELPER.fullmatch(rel) or "Lcom/google/android/projection/" in text):
            gpm_only_set.add(rel)
    gpm_only_refs = ["Lcom/google/android/projection/"] + ["L" + n.removesuffix(".smali") + ";" for n in sorted(gpm_only_set)]

    def select_helpers(app: str) -> list[str]:
        if app == "Iap2ServerApp":
            nested = [n for n in all_helper_files if n.startswith((
                "kr/danpung/dnative/DIap2Bridge$", "kr/danpung/dnative/DLanesBridge$",
                "kr/danpung/dnative/DLanesCodec$"))]
            return [*IAP2_HELPER_FILES, *nested]
        return [
            n for n in all_helper_files
            if n != "kr/danpung/DanpungThemeGate.smali" and not DIAP2_HELPER.fullmatch(n)
            # The owner stage already supplied these exact classes for DiPO.
            and not (app == "HKMC_DiPO" and n in NATIVE_FILE_HELPERS)
            # The unpruned CP readers also contain iAP2 callbacks. Keep their
            # logger only for the intermediate donor DEX. The final DiPO
            # closure rejects it as an iAP2-only type.
            and (dex_closure.helper_process(_desc(n)) in (None, app)
                 or (app == "HKMC_DiPO" and n == "kr/danpung/DanpungIapMetric.smali"))
            # iAP2 uses the explicit list above. Do not put these readers
            # in either AA or navigation, even in an intermediate DEX.
            and (app == "HKMC_DiPO" or not dex_closure.cp_message_helper(_desc(n)))
            and (app == "HKMC_GPM" or n not in gpm_only_set)
            and (app in ("HKMC_GPM", "HKMC_DiPO") or n != "kr/danpung/DanpungMediaPopup.smali")
        ]

    delta_names = {
        "HKMC_GPM": "HKMC_GPM.tbt.lpd",
        "HKMC_DiPO": "HKMC_DiPO.bridge.lpd",
        "HKMC_Navi_ExSL": "HKMC_Navi_ExSL.tbt.lpd",
        "Iap2ServerApp": "Iap2ServerApp.bridge.lpd",
    }

    patches_dir.mkdir(parents=True, exist_ok=True)
    lane_apps = ("HKMC_GPM", "HKMC_Navi_ExSL", "Iap2ServerApp", "HKMC_DiPO")

    def _lane_one(app: str) -> tuple[str, dict]:
        work = out_dir / app
        work.mkdir(parents=True, exist_ok=True)
        old_dir = work / "smali-old"
        new_dir = work / "smali-new"
        in_dex = base_dex_map[app]
        baksmali_d(tools, in_dex, old_dir, work / "decompile.log")
        shutil.copytree(old_dir, new_dir)

        edits: dict[str, list[dict]] = {}
        grouped: dict[tuple[str, str], list[tuple[str, str, str, str]]] = {}
        app_anchors = anchors_doc["anchors"][app]
        deferred_compact: list[str] = []
        compact_present = [
            entry["id"]
            for entry in mm[app]
            if entry["id"] in COMPACT_GPM_ANCHORS and (hooks_dir / entry["fragment"]).is_file()
        ]
        compact_total = [entry["id"] for entry in mm[app] if entry["id"] in COMPACT_GPM_ANCHORS]
        if compact_present and len(compact_present) != len(compact_total):
            missing_c = sorted(set(compact_total) - set(compact_present))
            raise RuntimeError(f"lanes: partial compact GPM hook fragments present; missing {missing_c}")

        for entry in select_managed_hooks(app, mm[app], omit_iap2_cpdiag=omit_cpdiag):
            eid = entry["id"]
            if eid in COMPACT_GPM_ANCHORS and not compact_present:
                deferred_compact.append(eid)
                continue
            anc = app_anchors[eid] if eid in app_anchors else COMPACT_GPM_ANCHORS[eid]
            grouped.setdefault((entry["class_path"], entry["method"]), []).append(
                (entry["body_sha256"], entry["fragment"], anc["anchor"], anc["at"])
            )
        # Track 2 hooks lead their method group (reverse insert keeps their own table order).
        for extra in reversed(STOCK_RESTORE_HOOKS.get(app, ())):
            grouped.setdefault((extra["class_path"], extra["method"]), []).insert(
                0, (extra["body_sha256"], extra["fragment"], extra["anchor"], extra["at"]))

        for (path_rel, method_name), hook_list in grouped.items():
            target = new_dir / path_rel
            before = target.read_text(encoding="utf-8")
            table = parse_methods(before)
            require(method_name in table, f"lanes: missing {app} {path_rel} {method_name}")
            pinned = hook_list[0][0]
            require(all(h[0] == pinned for h in hook_list), f"lanes: conflicting method pins on {app} {method_name}")
            require(hashlib.sha256(table[method_name].encode()).hexdigest() == pinned,
                    f"lanes: original method body changed: {app} {method_name}")
            original = table[method_name]
            inserts: list[tuple[int, str, str]] = []
            for _, frag_name, anchor, at_spec in hook_list:
                frag = STOCK_RESTORE_FRAGMENTS.get(frag_name) or (hooks_dir / frag_name).read_text(encoding="utf-8")
                require(frag.endswith("\n") and "\r" not in frag, f"lanes: fragment must be LF: {frag_name}")
                require(original.count(anchor) == 1, f"lanes: anchor missing/non-unique: {frag_name}")
                prefix = at_spec.removeprefix("inside:")
                require(anchor.startswith(prefix), f"lanes: bad split prefix: {frag_name}")
                point = original.index(anchor) + len(prefix)
                inserts.append((point, frag, frag_name))
            # Allow multiple hooks at the same insertion point only if applied sequentially in list order,
            # preserving exact order from managed-methods.json (e.g., two hooks sharing an anchor split).
            changed = original
            offsets: list[tuple[int, str]] = []
            # Resolve in order: track cumulative shift from prior insertions at <= point.
            applied: list[tuple[int, int, str]] = []
            for point, frag, _ in inserts:
                shift = sum(flen for p0, flen, _ in applied if p0 <= point)
                actual_pos = point + shift
                changed = changed[:actual_pos] + frag + changed[actual_pos:]
                applied.append((point, len(frag), frag))
            # Undo in exact reverse application order and prove surrounding method is byte-identical.
            restored = changed
            for idx in range(len(applied) - 1, -1, -1):
                point, flen, frag = applied[idx]
                shift = sum(fl for p0, fl, _ in applied[:idx] if p0 <= point)
                actual_pos = point + shift
                require(restored[actual_pos:actual_pos + flen] == frag, f"lanes: fragment restoration failed on {app} {method_name}")
                restored = restored[:actual_pos] + restored[actual_pos + flen:]
            require(restored == original, f"lanes: surrounding code changed on {app} {method_name}")
            target.write_text(before.replace(original, changed, 1), encoding="utf-8", newline="\n")
            edits.setdefault(path_rel, []).append({
                "method": method_name,
                "before_sha256": pinned,
                "after_sha256": hashlib.sha256(changed.encode()).hexdigest(),
            })

        if app == "HKMC_DiPO":
            _apply_cp_r1_supplement(old_dir, new_dir, edits, anchors_doc["cp_r1_supplement"])
            _apply_cp_junction_name(old_dir, new_dir, edits)
        if app == "Iap2ServerApp":
            _apply_iap2_clinit(old_dir, new_dir, edits)
        if app == "HKMC_GPM":
            sensor = parse_methods((new_dir / (_GPM_SENSOR + ".smali")).read_text(encoding="utf-8"))
            require(sha256_bytes(sensor["shutdown()V"].encode("utf-8")) == _GPM_SENSOR_SHUTDOWN,
                    "lanes: GPM SensorSource.shutdown must remain stock")
            _apply_gpm_main_guard(old_dir, new_dir, edits, anchors_doc["main_guard"])
            _restore_gpm_selectors(tools, stock_dir, work, new_dir, edits, chain_spec["bootclasspath"])
            _apply_gpm_nav_tick_preswitch(old_dir, new_dir, edits)
        if app in ("HKMC_GPM", "HKMC_DiPO"):
            from media_stages import apply_media
            apply_media(app, old_dir, new_dir, edits)

        baseline = smali_tree_hashes(old_dir)
        require(not any(n.startswith("kr/danpung/") and not n.startswith("kr/danpung/cpc/")
                        and not (app == "HKMC_DiPO" and (DCARPLAY_HELPER.fullmatch(n) or n in NATIVE_FILE_HELPERS))
                        for n in baseline),
                f"lanes: helper already present in {app}")
        if app == "HKMC_DiPO":
            require(all(n in baseline for n in NATIVE_FILE_HELPERS), "lanes: missing owner file helpers")
        added: dict[str, str] = {}
        for rel in select_helpers(app):
            src_f = helper_smali_dir / rel
            require(src_f.is_file(), f"lanes: missing compiled helper {rel}")
            if app != "HKMC_GPM":
                txt = src_f.read_text(encoding="utf-8")
                bad = [r for r in gpm_only_refs if r in txt]
                require(not bad, f"lanes: helper outside GPM references GPM-only symbol: {app} {rel} -> {bad}")
            dest = new_dir / rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(src_f.read_bytes())
            added[rel] = sha256_file(src_f)

        modified = smali_tree_hashes(new_dir)
        require(set(modified) == set(baseline) | set(added), f"lanes: class inventory mismatch on {app}")
        absent = sorted({
            f"{app} {p} -> {nm}"
            for p in edits.keys() | added.keys()
            for nm in re.findall(r"L(kr/danpung/[A-Za-z0-9_$/]+);", (new_dir / p).read_text(encoding="utf-8"))
            if nm + ".smali" not in modified
            # The next stage supplies this JNI owner. Closure and DPJNI01 recheck it on the final DEX.
            and not (nm == "kr/danpung/usbexisting/WirelessPolicy" and (app, p) in {
                ("HKMC_GPM", "kr/danpung/DanpungAutoProjection.smali"),
                ("HKMC_GPM", "kr/danpung/DanpungAutoProjection$Task.smali"),
                ("HKMC_GPM", "kr/danpung/DanpungCarControl.smali"),
                ("HKMC_GPM", "kr/danpung/DanpungMediaPopup.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungMediaPopup.smali"),
                ("Iap2ServerApp", "kr/danpung/DanpungThemeGate.smali"),
                ("Iap2ServerApp", "kr/danpung/DanpungIapMetric.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungIapMetric.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpStandard.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpStandard$Progress.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpRoute.smali"),
                ("Iap2ServerApp", "kr/danpung/DanpungCpRoute.smali"),
                ("Iap2ServerApp", "kr/danpung/DanpungCpInput.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpInput.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpTurn.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpTurn$CpTunnel.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpTurn$LaneHint.smali"),
                ("HKMC_DiPO", "kr/danpung/DanpungCpTurn$State.smali"),
            })
        })
        require(not absent, "lanes: edited/added class references missing helper: " + "; ".join(absent))
        require({n for n in baseline if baseline[n] != modified[n]} == set(edits), f"lanes: unlisted class edit in {app}")
        for path_rel, rows in edits.items():
            a_m = parse_methods((old_dir / path_rel).read_text(encoding="utf-8"))
            b_m = parse_methods((new_dir / path_rel).read_text(encoding="utf-8"))
            added_m = {r["method"] for r in rows if r.get("added") is True}
            require(set(b_m) == set(a_m) | added_m and not (set(a_m) & added_m), f"lanes: method inventory mismatch in {path_rel}")
            require({n for n in a_m if a_m[n] != b_m[n]} == {r["method"] for r in rows if not r.get("added")},
                    f"lanes: unlisted method edit in {path_rel}")
            for r in rows:
                require(hashlib.sha256(b_m[r["method"]].encode()).hexdigest() == r["after_sha256"],
                        f"lanes: method hash mismatch {path_rel} {r['method']}")

        prior_injected: set[str] = set()
        if app == "HKMC_DiPO":
            owner_receipt = read_json(in_dex.parent / "owner-receipt.json")
            require(owner_receipt["dex_sha256"] == sha256_file(in_dex), "lanes: owner receipt does not describe DiPO input")
            prior_injected = set(owner_receipt["injected_classes"])
        injected = prior_injected | {_desc(n) for n in added}
        dex_path = ported_dir / f"{app}.dex"
        closure = None
        if app == "HKMC_Navi_ExSL":
            closure = _close_final_dex(tools, app, new_dir, dex_path, work,
                                       {_desc(n) for n in baseline} - prior_injected, edits=edits, added=added)
            kept = {n: h for n, h in added.items() if _desc(n) not in set(closure["pruned_classes"])}
            _check_assembled_classes(dex_path, edits, kept)
        else:
            smali_a(tools, new_dir, dex_path, work / "assemble.log")
            _check_assembled_classes(dex_path, edits, added)
            _repeat_assembly(tools, new_dir, dex_path, work)

        if app == "HKMC_GPM":
            image = dv.DexImage(dex_path.read_bytes(), verify_header=True)
            check_gpm_sensor_stop(image)
            check_gpm_turn_dispatch(image)
        defined = dex_classes(dex_path.read_bytes())
        require("Lkr/danpung/DanpungTbtClient;" not in defined, f"lanes: old TBT transport in {app}")
        require(("Lkr/danpung/dnative/DAaBridge;" in defined) == (app == "HKMC_GPM"),
                f"lanes: unexpected AA JNI bridge placement in {app}")
        bridges = {c for c in defined if c.startswith(("Lkr/danpung/dnative/DCarPlayBridge", "Lkr/danpung/dnative/DIap2Bridge"))}
        own = {"HKMC_DiPO": "Lkr/danpung/dnative/DCarPlayBridge", "Iap2ServerApp": "Lkr/danpung/dnative/DIap2Bridge"}.get(app)
        require(all(own is not None and (c == own + ";" or c.startswith(own + "$")) for c in bridges),
                f"lanes: foreign CarPlay JNI bridge in {app}: {sorted(bridges)}")
        if own is not None:
            require(own + ";" in defined, f"lanes: {app} DEX missing {own};")
        if app == "HKMC_DiPO":
            missing = [c for c in chain_spec["final_dipo_classes"] if c not in defined]
            require(not missing, f"lanes: final DiPO DEX missing classes: {missing}")

        delta = create_lpd((stock_dir / "app" / f"{app}.odex").read_bytes(), dex_path.read_bytes(), tools.bsdiff_path)
        (work / delta_names[app]).write_bytes(delta)
        if app == "HKMC_Navi_ExSL":
            (patches_dir / delta_names[app]).write_bytes(delta)

        shutil.rmtree(old_dir)
        shutil.rmtree(new_dir)
        return app, {
            "baseline_dex_sha256": sha256_file(in_dex),
            "dex_sha256": sha256_file(dex_path),
            "dex_md5": md5_file(dex_path),
            "delta_sha256": sha256_bytes(delta),
            "added_classes": len(added),
            "edited_classes": sorted(edits),
            "edited_methods": {p: sorted(r["method"] for r in rs) for p, rs in sorted(edits.items())},
            **({"deferred_compact_hooks": deferred_compact} if deferred_compact else {}),
            **({"omitted_dev_hooks": list(IAP2_CPDIAG_HOOKS)} if omit_cpdiag and app == "Iap2ServerApp" else {}),
            **({"closure": closure} if closure is not None else {"injected_classes": sorted(injected)}),
        }

    with ThreadPoolExecutor(max_workers=min(len(lane_apps), os.cpu_count() or 1)) as pool:
        report: dict[str, dict] = dict(pool.map(_lane_one, lane_apps))

    receipt = {"pass": True, "apps": report, "repeat_assembly": "identical"}
    write_json(out_dir / "lanes-receipt.json", receipt)
    return receipt


# --------------------------------------------------------------------------- Stage 8: usbwifi-existing
def run_usbwifi_existing(
    tools: ToolEnv,
    stock_dir: Path,
    lanes_ported_dir: Path,
    out_dir: Path,
    patches_dir: Path,
    *,
    propagate: bool = False,
) -> dict:
    """src/kr-usbwifi-existing -> HKMC_GPM, HKMC_DiPO, Iap2ServerApp, PhoneProjection 최종 .lpd."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh usbwifi-existing directory required: {out_dir}")
    out_dir.mkdir(parents=True)
    ensure_case_sensitive_dir(out_dir)

    src_dir = ROOT / "src/kr-usbwifi-existing"
    contract = read_json(src_dir / "hooks.json")
    chain_spec = read_json(SPECS_DIR / "chain.json")
    lanes_receipt = read_json(lanes_ported_dir.parent / "lanes-receipt.json")
    catalog = read_json(ROOT / "src/kr-btsettings-menu/stock-sha256.json")["framework_odex_sha256"]
    bcp = list(chain_spec["bootclasspath"])
    framework_dir = stock_dir / "framework"
    require({p.name for p in framework_dir.glob("*.odex")} == set(catalog), "usbwifi: framework inventory mismatch")
    for name, pin in catalog.items():
        require(sha256_file(framework_dir / name) == pin, f"usbwifi: framework/{name} mismatch")

    java_sources = sorted(src_dir.rglob("*.java"))
    helper_smali_dir = out_dir / "compile/smali"
    own_ns = contract["own_namespace"]
    delta_names = {
        "HKMC_GPM": "HKMC_GPM.tbt.lpd",
        "HKMC_DiPO": "HKMC_DiPO.bridge.lpd",
        "Iap2ServerApp": "Iap2ServerApp.bridge.lpd",
        "PhoneProjection": "PhoneProjection.bridge.lpd",
    }

    patches_dir.mkdir(parents=True, exist_ok=True)
    usbwifi_apps = ("HKMC_GPM", "HKMC_DiPO", "Iap2ServerApp", "PhoneProjection")

    with ThreadPoolExecutor(max_workers=min(len(usbwifi_apps) + 1, os.cpu_count() or 1)) as pool:
        compile_fut = pool.submit(
            compile_java_to_smali,
            tools,
            java_sources,
            out_dir / "compile",
            required_prefix="Lkr/danpung/usbexisting/",
            min_api=18,
            stamp=(2026, 11, 5, 0, 0, 0),
        )

        def _usbwifi_one(app: str) -> tuple[str, dict]:
            work = out_dir / app
            work.mkdir()
            odex_path = stock_dir / "app" / f"{app}.odex"
            old_dex = work / f"{app}.base.dex"
            if app == "PhoneProjection":
                deodex_dir = work / "stock-deodex"
                baksmali_x(tools, odex_path, framework_dir, bcp, [], deodex_dir, work / "stock-deodex.log")
                smali_a(tools, deodex_dir, old_dex, work / "baseline-assemble.log")
                shutil.rmtree(deodex_dir)
                require(sha256_file(old_dex) == contract["input_dex_sha256"][app],
                        f"usbwifi: stock PhoneProjection deodex DEX mismatch: {sha256_file(old_dex)}")
            else:
                shutil.copyfile(lanes_ported_dir / f"{app}.dex", old_dex)
                if not propagate:
                    require(sha256_file(old_dex) == contract["input_dex_sha256"][app],
                            f"usbwifi: {app} lanes DEX pin mismatch: {sha256_file(old_dex)}. {REFRESH_HINT}")
            prior_injected: set[str] = set()
            if app != "PhoneProjection":
                lanes_app = lanes_receipt["apps"][app]
                require(lanes_app["dex_sha256"] == sha256_file(old_dex), f"usbwifi: lanes receipt does not describe {app}")
                prior_injected = set(lanes_app["injected_classes"])

            old_dir = work / "smali-old"
            new_dir = work / "smali-new"
            baksmali_d(tools, old_dex, old_dir, work / "decompile.log")
            shutil.copytree(old_dir, new_dir)

            groups: dict[tuple[str, str], list[dict]] = {}
            for h in contract["hooks"]:
                if h["app"] == app:
                    groups.setdefault((h["class_path"], h["method"]), []).append(h)
            require(bool(groups), f"usbwifi: no hooks for {app}")

            edits: dict[str, list[dict]] = {}
            for (path_rel, method_name), hooks in groups.items():
                target = new_dir / path_rel
                text = target.read_text(encoding="utf-8")
                table = parse_methods(text)
                require(method_name in table, f"usbwifi: missing {app} {path_rel} {method_name}")
                original = table[method_name]
                pin = hashlib.sha256(original.encode()).hexdigest()
                require(all(h["body_sha256"] == pin for h in hooks), f"usbwifi: original method changed: {app} {method_name}")
                inserts = []
                for h in hooks:
                    frag = (src_dir / h["fragment"]).read_text(encoding="utf-8")
                    if not propagate:
                        require(hashlib.sha256(frag.encode()).hexdigest() == h["fragment_sha256"],
                                f"usbwifi: fragment pin mismatch: {h['fragment']}")
                    require(frag.endswith("\n") and "\r" not in frag, f"usbwifi: fragment must be LF: {h['fragment']}")
                    require(original.count(h["anchor"]) == 1 and h["anchor"].startswith(h["split"]),
                            f"usbwifi: non-unique anchor in {app} {method_name}")
                    point = original.index(h["anchor"]) + len(h["split"])
                    inserts.append((point, frag, h))
                require(len({pt for pt, _, _ in inserts}) == len(inserts), f"usbwifi: colliding insertion points in {app} {method_name}")
                changed = original
                for point, frag, _ in sorted(inserts, key=lambda x: x[0], reverse=True):
                    changed = changed[:point] + frag + changed[point:]
                restored, shift, offsets = changed, 0, []
                for point, frag, _ in sorted(inserts, key=lambda x: x[0]):
                    offsets.append((point + shift, frag))
                    shift += len(frag)
                for point, frag in reversed(offsets):
                    require(restored[point:point + len(frag)] == frag, f"usbwifi: fragment restoration failed: {app} {method_name}")
                    restored = restored[:point] + restored[point + len(frag):]
                require(restored == original, f"usbwifi: surrounding code changed: {app} {method_name}")
                target.write_text(text.replace(original, changed, 1), encoding="utf-8", newline="\n")
                edits.setdefault(path_rel, []).append({"method": method_name, "before_sha256": pin})

            compile_fut.result()
            baseline = smali_tree_hashes(old_dir)
            require(not any(n.startswith(own_ns) for n in baseline), f"usbwifi: consumer already present in {app}")
            added: dict[str, str] = {}
            for p in sorted(helper_smali_dir.rglob("*.smali")):
                rel = p.relative_to(helper_smali_dir).as_posix()
                require(rel.startswith(own_ns), f"usbwifi: unowned helper namespace {rel}")
                dest = new_dir / rel
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(p.read_bytes())
                added[rel] = sha256_file(p)
            modified = smali_tree_hashes(new_dir)
            require(set(modified) == set(baseline) | set(added), f"usbwifi: class inventory mismatch on {app}")
            require({n for n in baseline if baseline[n] != modified[n]} == set(edits), f"usbwifi: unlisted class edit on {app}")
            for path_rel, rows in edits.items():
                before_m = parse_methods((old_dir / path_rel).read_text(encoding="utf-8"))
                after_m = parse_methods((new_dir / path_rel).read_text(encoding="utf-8"))
                require(set(before_m) == set(after_m) and {n for n in before_m if before_m[n] != after_m[n]} == {r["method"] for r in rows},
                        f"usbwifi: unlisted method edit in {app} {path_rel}")

            dex_path = work / f"{app}.dex"
            # 이 앱의 마지막 DEX 조립: lanes·owner·usbwifi 주입 전체에 대해 한 번만 폐포를 적용한다.
            closure = _close_final_dex(
                tools, app, new_dir, dex_path, work, {_desc(n) for n in baseline} - prior_injected,
                edits=edits, added=added,
                extra_roots=chain_spec["final_dipo_classes"] if app == "HKMC_DiPO" else (),
            )
            kept = {n: h for n, h in added.items() if _desc(n) not in set(closure["pruned_classes"])}
            _check_assembled_classes(dex_path, edits, kept)
            delta = create_lpd(odex_path.read_bytes(), dex_path.read_bytes(), tools.bsdiff_path)
            delta_path = patches_dir / delta_names[app]
            delta_path.write_bytes(delta)

            shutil.rmtree(old_dir)
            shutil.rmtree(new_dir)
            old_dex.unlink()
            return app, {
                "dex_sha256": sha256_file(dex_path),
                "dex_md5": md5_file(dex_path),
                "delta_sha256": sha256_bytes(delta),
                "delta_path": str(delta_path),
                "added_classes": len(added),
                "edited_classes": sorted(edits),
                "edited_methods": {p: sorted(r["method"] for r in rs) for p, rs in sorted(edits.items())},
                "closure": closure,
            }

        app_futs = [pool.submit(_usbwifi_one, app) for app in usbwifi_apps]
        compile_res = compile_fut.result()
        report: dict[str, dict] = dict(f.result() for f in app_futs)

    receipt = {"pass": True, "compile_classes": compile_res["program_class_count"], "apps": report,
               "repeat_assembly": "identical"}
    write_json(out_dir / "usbwifi-receipt.json", receipt)
    return receipt


# --------------------------------------------------------------------------- Stage 9: bluetooth
REG_RE = re.compile(r"^    \.registers (\d+)$", re.M)
OWN_BT_LABEL_RE = re.compile(r":danpung_bt_[a-z_]+")


def run_bluetooth(
    tools: ToolEnv,
    stock_dir: Path,
    out_dir: Path,
    patches_dir: Path,
    *,
    propagate: bool = False,
) -> dict:
    """stock Bluetooth.odex + src/kr-bluetooth -> Bluetooth.bridge.lpd."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh bluetooth directory required: {out_dir}")
    out_dir.mkdir(parents=True)
    ensure_case_sensitive_dir(out_dir)

    src_dir = ROOT / "src/kr-bluetooth"
    contract = read_json(src_dir / "hooks.json")
    chain_spec = read_json(SPECS_DIR / "chain.json")
    catalog = read_json(ROOT / "src/kr-btsettings-menu/stock-sha256.json")["framework_odex_sha256"]
    bcp = list(chain_spec["bootclasspath"])
    framework_dir = stock_dir / "framework"
    require({p.name for p in framework_dir.glob("*.odex")} == set(catalog), "bluetooth: framework inventory mismatch")
    for name, pin in catalog.items():
        require(sha256_file(framework_dir / name) == pin, f"bluetooth: framework/{name} mismatch")
    extras: list[Path] = []
    for rel, pin in contract["classpath_extra_sha256"].items():
        f = framework_dir / Path(rel).name
        require(sha256_file(f) == pin, f"bluetooth: extra classpath mismatch {rel}")
        extras.append(f)

    odex_path = stock_dir / "app/Bluetooth.odex"
    deodex_dir = out_dir / "stock-deodex"
    old_dex = out_dir / "Bluetooth.base.dex"
    baksmali_x(tools, odex_path, framework_dir, bcp, extras, deodex_dir, out_dir / "stock-deodex.log")
    smali_a(tools, deodex_dir, old_dex, out_dir / "baseline-assemble.log")
    shutil.rmtree(deodex_dir)
    require(sha256_file(old_dex) == contract["input_dex_sha256"],
            f"bluetooth: stock deodex DEX mismatch: {sha256_file(old_dex)}")

    old_dir = out_dir / "smali-old"
    new_dir = out_dir / "smali-new"
    baksmali_d(tools, old_dex, old_dir, out_dir / "decompile.log")
    shutil.copytree(old_dir, new_dir)

    groups: dict[tuple[str, str], list[dict]] = {}
    for h in contract["hooks"]:
        groups.setdefault((h["class_path"], h["method"]), []).append(h)

    edits: dict[str, list[str]] = {}
    for (path_rel, method_name), hooks in groups.items():
        target = new_dir / path_rel
        text = target.read_text(encoding="utf-8")
        table = parse_methods(text)
        require(method_name in table, f"bluetooth: missing {path_rel} {method_name}")
        original = table[method_name]
        pin = hashlib.sha256(original.encode()).hexdigest()
        require(all(h["body_sha256"] == pin for h in hooks), f"bluetooth: original method changed: {method_name}")
        counts = REG_RE.findall(original)
        require(len(counts) == 1, f"bluetooth: expected one .registers line in {method_name}")
        have = int(counts[0])
        wants = {tuple(h["registers"]) for h in hooks}
        require(len(wants) == 1, f"bluetooth: hooks disagree on registers in {method_name}")
        before_reg, after_reg = next(iter(wants))
        require(before_reg == have and before_reg <= after_reg <= 16, f"bluetooth: bad registers in {method_name}")

        inserts = []
        for h in hooks:
            frag = (src_dir / h["fragment"]).read_text(encoding="utf-8")
            if not propagate:
                require(hashlib.sha256(frag.encode()).hexdigest() == h["fragment_sha256"],
                        f"bluetooth: fragment pin mismatch: {h['id']}")
            require(frag.endswith("\n") and "\r" not in frag, f"bluetooth: fragment must be LF: {h['id']}")
            require(not any(lbl in original for lbl in OWN_BT_LABEL_RE.findall(frag)), f"bluetooth: label collision: {h['id']}")
            require(original.count(h["anchor"]) == 1 and h["anchor"].startswith(h["split"]),
                    f"bluetooth: non-unique anchor: {h['id']}")
            inserts.append((original.index(h["anchor"]) + len(h["split"]), frag, h))
        require(len({pt for pt, _, _ in inserts}) == len(inserts), f"bluetooth: colliding insertion points in {method_name}")
        changed = original
        for point, frag, _ in sorted(inserts, key=lambda x: x[0], reverse=True):
            changed = changed[:point] + frag + changed[point:]
        restored, shift, offsets = changed, 0, []
        for point, frag, _ in sorted(inserts, key=lambda x: x[0]):
            offsets.append((point + shift, frag))
            shift += len(frag)
        for point, frag in reversed(offsets):
            require(restored[point:point + len(frag)] == frag, f"bluetooth: restoration failed: {method_name}")
            restored = restored[:point] + restored[point + len(frag):]
        require(restored == original, f"bluetooth: surrounding code changed: {method_name}")
        if after_reg != before_reg:
            reg_line = f"    .registers {before_reg}\n"
            require(changed.count(reg_line) == 1, f"bluetooth: register line not unique: {method_name}")
            changed = changed.replace(reg_line, f"    .registers {after_reg}\n", 1)
        require(text.count(original) == 1, f"bluetooth: method not unique in class: {method_name}")
        target.write_text(text.replace(original, changed, 1), encoding="utf-8", newline="\n")
        edits.setdefault(path_rel, []).append(method_name)

    baseline = smali_tree_hashes(old_dir)
    modified = smali_tree_hashes(new_dir)
    require(set(modified) == set(baseline), "bluetooth: class inventory changed")
    require({n for n in baseline if baseline[n] != modified[n]} == set(edits), "bluetooth: unlisted changed class")
    for path_rel, names in edits.items():
        b_m = parse_methods((old_dir / path_rel).read_text(encoding="utf-8"))
        a_m = parse_methods((new_dir / path_rel).read_text(encoding="utf-8"))
        require(set(b_m) == set(a_m) and {n for n in b_m if b_m[n] != a_m[n]} == set(names),
                f"bluetooth: unlisted method edit in {path_rel}")

    dex_path = out_dir / "Bluetooth.dex"
    smali_a(tools, new_dir, dex_path, out_dir / "assemble.log")
    delta = create_lpd(odex_path.read_bytes(), dex_path.read_bytes(), tools.bsdiff_path)
    patches_dir.mkdir(parents=True, exist_ok=True)
    delta_path = patches_dir / "Bluetooth.bridge.lpd"
    delta_path.write_bytes(delta)

    shutil.rmtree(old_dir)
    shutil.rmtree(new_dir)
    old_dex.unlink()
    receipt = {
        "pass": True,
        "dex_sha256": sha256_file(dex_path),
        "dex_md5": md5_file(dex_path),
        "delta_sha256": sha256_bytes(delta),
        "delta_path": str(delta_path),
        "edited_classes": sorted(edits),
        "edited_methods": {p: sorted(ms) for p, ms in sorted(edits.items())},
    }
    write_json(out_dir / "bluetooth-receipt.json", receipt)
    return receipt
