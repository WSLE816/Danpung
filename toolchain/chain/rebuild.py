#!/usr/bin/env python3
"""단풍 클린룸 리빌드 체인 (순정 입력과 공개 소스에서 시험 또는 정식 USB 패키지 조립).

공개 도구 캐시 준비, 대상별 시험 빌드 또는 정식 17단계 재현을 지원한다.
순정·승인 명세·회귀 입력은 docs/BUILD_HOSTS_KO.md를 참조한다.
Windows 기본값은 네이티브 실행이다. --wsl로 WSL에 명시적으로 위임한다.
Windows 패스트 빌드의 ARM 검증은 정적 검사로 제한된다. QEMU 검증과 정식 출고는 Linux에서 실행한다.
"""
from __future__ import annotations

import argparse
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
import configparser
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import urllib.request
import zipfile

CHAIN_DIR = Path(__file__).resolve().parent
if str(CHAIN_DIR) not in sys.path:
    sys.path.insert(0, str(CHAIN_DIR))

from common import (  # noqa: E402
    PROFILE_DIR,
    PROFILE_ID,
    ROOT,
    SPECS_DIR,
    TOOLS_DIR,
    ZIG_ARCHIVE_SHA256,
    ZIG_URL,
    ZIG_WIN_URL,
    ToolEnv,
    apply_lpd,
    create_lpd,
    default_cache_dir,
    ensure_case_sensitive_dir,
    md5_bytes,
    read_json,
    reexec_in_wsl,
    require,
    run_cmd,
    sha256_bytes,
    sha256_file,
    write_json,
)
from dex_stages import (  # noqa: E402
    NATIVE_FILES,
    run_bluetooth,
    run_delete,
    run_java_delete,
    run_java_lanes,
    run_java_owner,
    run_lanes,
    run_owner,
    run_usbwifi_existing,
)
import dalvik_verify as dv  # noqa: E402
from native_stages import build_wired_aa_base, run_aanav_native, run_cpcore_native, run_iap2_native  # noqa: E402
from porter_stage import run_porter_fp  # noqa: E402
from stubs import generate_stubs  # noqa: E402

if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))
if str(CHAIN_DIR.parent) not in sys.path:
    sys.path.insert(0, str(CHAIN_DIR.parent))
from dex_porter import native_dex  # noqa: E402
import package_format as fmt  # noqa: E402
import package_usb  # noqa: E402
import vehicle_port as vp  # noqa: E402
from cp_history_check import checkout_commit  # noqa: E402
from private_vault import find_private_vault  # noqa: E402

STAGES = (
    "stubs",
    "java-owner",
    "owner",
    "java-delete",
    "delete",
    "java-lanes",
    "lanes",
    "usbwifi-existing",
    "bluetooth",
    "dalvik-verify",
    "porter-fp",
    "aanav-native",
    "cpcore-native",
    "iap2-native",
    "components",
    "manager",
    "package",
)
DEPENDS = {
    "java-owner": ("stubs",),
    "owner": ("java-owner",),
    "java-delete": ("stubs",),
    "delete": ("java-delete",),
    "lanes": ("java-lanes", "owner"),
    "usbwifi-existing": ("lanes",),
    "dalvik-verify": ("delete", "lanes", "usbwifi-existing", "bluetooth"),
    "porter-fp": ("dalvik-verify",),
    "package": (
        "delete", "lanes", "usbwifi-existing", "bluetooth",
        "dalvik-verify", "porter-fp",
        "aanav-native", "cpcore-native", "iap2-native",
        "components", "manager",
    ),
}
REBUILT_DELTAS = (
    "HKMC_GPM.tbt.lpd",
    "HKMC_DiPO.bridge.lpd",
    "HKMC_Navi_ExSL.tbt.lpd",
    "Iap2ServerApp.bridge.lpd",
    "PhoneProjection.bridge.lpd",
    "Bluetooth.bridge.lpd",
    "HKMC_BtSettings.menu.dc56bcfe.lpd",
)
SOURCE_STAGES = {
    "libautoreceiver_infobank.so": "aanav-native",
    "libCarPlayCore.so": "cpcore-native",
    "libiap2session.so": "iap2-native",
}


def fetch_tools(cache: Path, tools: ToolEnv) -> None:
    """공개 배포처에서 R8/AAPT2와 공식 Zig 0.17.1을 받아 SHA-256 검증 후 표준 캐시에 설치한다."""
    cache = cache.resolve()
    android_cache = cache / "android"
    android_cache.mkdir(parents=True, exist_ok=True)
    run_cmd([sys.executable, "-B", ROOT / "toolchain/manager/build.py", "fetch", "--cache", android_cache])
    print(f"[fetch-tools] R8 8.3.37 + AAPT2 8.3.2 준비 완료 -> {android_cache}", flush=True)

    if sys.platform == "win32":
        zig_dir = cache / "zig/zig-x86_64-windows-0.17.1"
        zig_bin = zig_dir / "zig.exe"
        if not zig_bin.is_file():
            zig_dir.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.TemporaryDirectory(dir=zig_dir.parent) as td:
                archive = Path(td) / "zig-x86_64-windows-0.17.1.zip"
                print(f"[fetch-tools] Zig 0.17.1 (Windows) 다운로드 중: {ZIG_WIN_URL}", flush=True)
                with urllib.request.urlopen(ZIG_WIN_URL, timeout=180) as src, archive.open("xb") as dst:
                    shutil.copyfileobj(src, dst)
                with zipfile.ZipFile(archive) as zf:
                    zf.extractall(td)
                extracted = Path(td) / "zig-x86_64-windows-0.17.1"
                require((extracted / "zig.exe").is_file(), "Zig Windows 아카이브 내부 구조 오류")
                os.replace(extracted, zig_dir)
    else:
        zig_dir = cache / "zig/zig-x86_64-linux-0.17.1"
        zig_bin = zig_dir / "zig"
        if not zig_bin.is_file():
            zig_dir.parent.mkdir(parents=True, exist_ok=True)
            with tempfile.TemporaryDirectory(dir=zig_dir.parent) as td:
                archive = Path(td) / "zig-x86_64-linux-0.17.1.tar.xz"
                print(f"[fetch-tools] Zig 0.17.1 다운로드 중: {ZIG_URL}", flush=True)
                with urllib.request.urlopen(ZIG_URL, timeout=180) as src, archive.open("xb") as dst:
                    shutil.copyfileobj(src, dst)
                actual = sha256_file(archive)
                require(actual == ZIG_ARCHIVE_SHA256, f"Zig 아카이브 SHA-256 불일치: got {actual}, want {ZIG_ARCHIVE_SHA256}")
                with tarfile.open(archive, "r:xz") as tf:
                    tf.extractall(td, filter="data")
                extracted = Path(td) / "zig-x86_64-linux-0.17.1"
                require((extracted / "zig").is_file(), "Zig 아카이브 내부 구조 오류")
                os.replace(extracted, zig_dir)
    print(f"[fetch-tools] Zig 0.17.1 준비 완료 -> {zig_bin}", flush=True)

    refreshed = ToolEnv(cache)
    status = refreshed.summary()
    print(json.dumps({"cache": str(cache), "tools": status}, ensure_ascii=False, indent=2))
    missing = [k for k, v in status.items() if v is None]
    if missing:
        print("\n[안내] 시스템/SDK에서 추가로 준비할 공개 도구:", ", ".join(missing))
        print("  Ubuntu 24.04 패키지: sudo apt install openjdk-17-jdk-headless libsmali-java gcc-13-arm-linux-gnueabi binutils-arm-linux-gnueabi mksh")
        print("  Android API 18 SDK:  sdkmanager \"platforms;android-18\"  (ANDROID_HOME 설정 또는 --android-jar)")
        print("  Python bsdiff4:      python3 -m pip install --require-hashes -r tools/requirements.txt")


def restore_bases(stock_dir: Path, bases_dir: Path, *, assembler: Path | None = None) -> dict[str, Path]:
    """DEX 베이스를 복원하고 AA 네이티브 베이스는 순정과 소스 구성요소로 조립한다."""
    spec = read_json(SPECS_DIR / "chain.json")["base_deltas"]
    bases_dir.mkdir(parents=True, exist_ok=True)
    name_map = {
        "HKMC_GPM": "HKMC_GPM.wired.dex",
        "HKMC_Navi_ExSL": "HKMC_Navi_ExSL.wired.dex",
        "Iap2ServerApp": "Iap2ServerApp.combined.dex",
        "HKMC_DiPO": "HKMC_DiPO.r2.dex",
        "HKMC_BtSettings": "HKMC_BtSettings.menu.dex",
        "libautoreceiver_infobank.so": "libautoreceiver_infobank.wired.so",
    }
    restored: dict[str, Path] = {}
    for key, meta in spec.items():
        if key == "libautoreceiver_infobank.so":
            out_path = bases_dir / name_map[key]
            result = build_wired_aa_base((stock_dir / meta["stock_rel"]).read_bytes(), assembler=assembler)
            require(sha256_bytes(result) == meta["output_sha256"], "unexpected source-built AA base")
            out_path.write_bytes(result)
            restored[key] = out_path
            continue
        delta_path = PROFILE_DIR / meta["delta_rel"]
        require(sha256_file(delta_path) == meta["delta_sha256"], f"base-delta SHA-256 mismatch: {meta['delta_rel']}")
        out_path = bases_dir / name_map[key]
        if not out_path.is_file():
            stock_bytes = (stock_dir / meta["stock_rel"]).read_bytes()
            result = apply_lpd(stock_bytes, delta_path.read_bytes())
            require(sha256_bytes(result) == meta["output_sha256"], f"base restore SHA-256 mismatch for {key}")
            out_path.write_bytes(result)
        else:
            require(sha256_file(out_path) == meta["output_sha256"], f"cached base SHA-256 mismatch for {key}")
        restored[key] = out_path
    return restored


def _run_components(tools: ToolEnv, out_dir: Path, propagate: bool) -> dict:
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh components directory required: {out_dir}")
    cmd = [
        sys.executable, "-B", ROOT / "toolchain/components/build.py", "all",
        "--output", out_dir,
        "--java", tools.java,
        "--android-jar", tools.android_jar,
        "--r8", tools.r8_jar,
    ]
    if not propagate:
        cmd.append("--check-release")
    env = tools.env_with_libs()
    run_cmd(cmd, log_path=out_dir.parent / "components.log", env=env)
    pins = read_json(ROOT / "packaging/binary-pins.json")
    built = {}
    changed = {}
    for rel in ("dp-manager/DClimateBinder.jar", "dp-manager/DTbtBinder.jar",
                "dp-usbwifi/provider.jar", "dp-manager/pattern.jar"):
        p = out_dir / rel
        h = sha256_file(p)
        built[rel] = h
        if h != pins.get(rel):
            changed[rel] = str(p)
    return {"pass": True, "built_sha256": built, "changed_overrides": changed}


def _run_manager(tools: ToolEnv, key_dir: Path, out_dir: Path, propagate: bool) -> dict:
    tools.require_java_dex_tools()
    require(tools.aapt2_jar is not None, "aapt2-linux.jar를 찾을 수 없습니다 (toolchain/chain/rebuild.py fetch-tools)")
    out_dir.mkdir(parents=True, exist_ok=True)
    common_args = [
        "--java", tools.java,
        "--android-jar", tools.android_jar,
        "--r8", tools.r8_jar,
        "--aapt2", tools.aapt2_jar,
    ]
    verify_cmd = [sys.executable, "-X", "utf8", "-B", ROOT / "toolchain/manager/build.py", "verify", *common_args]
    res = subprocess.run([str(x) for x in verify_cmd], text=True, encoding="utf-8", errors="replace",
                         capture_output=True, env=tools.env_with_libs())
    (out_dir / "verify.log").write_text((res.stdout or "") + (res.stderr or ""), encoding="utf-8", newline="\n")
    if res.returncode == 0:
        apk_path = ROOT / "artifacts/DanpungManager.apk"
        apk_sha = sha256_file(apk_path)
        pinned_sha = read_json(ROOT / "packaging/binary-pins.json").get("dp-manager/DanpungManager.apk")
        override_apk = None
        mode = "verified-prebuilt"
        if apk_sha != pinned_sha:
            if not propagate:
                raise RuntimeError(
                    f"manager APK SHA-256 differs from packaging/binary-pins.json "
                    f"(got {apk_sha}, want {pinned_sha}; rerun with --propagate)"
                )
            override_apk = str(apk_path)
            mode = "verified-prebuilt-unpinned"
        return {
            "pass": True,
            "mode": mode,
            "apk_sha256": apk_sha,
            "override_apk": override_apk,
        }
    if not propagate:
        raise RuntimeError(f"manager verify failed (rerun with --propagate to sign updated Manager APK):\n{res.stdout}\n{res.stderr}")
    keystore = key_dir / "control-ui.jks"
    pw_file = key_dir / "signing-password.txt"
    require(keystore.is_file() and pw_file.is_file(),
            f"Manager 소스가 변경되어 서명이 필요하지만 키가 없습니다: {key_dir}")
    signed_apk = out_dir / "DanpungManager.apk"
    sign_res = run_cmd([
        sys.executable, "-B", ROOT / "toolchain/manager/build.py", "sign",
        *common_args,
        "--keystore", keystore, "--password-file", pw_file, "--output", signed_apk,
    ], log_path=out_dir / "sign.log", env=tools.env_with_libs())
    info = json.loads(sign_res.stdout)
    return {
        "pass": True,
        "mode": "rebuilt-and-signed",
        "apk_sha256": info["apk_sha256"],
        "cert_sha256": info["cert_sha256"],
        "override_apk": str(signed_apk),
    }


def _final_dex_map(out: Path) -> dict[str, Path]:
    return {
        "HKMC_GPM": out / "usbwifi-existing/HKMC_GPM/HKMC_GPM.dex",
        "HKMC_DiPO": out / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
        "HKMC_Navi_ExSL": out / "lanes/ported/HKMC_Navi_ExSL.dex",
        "Iap2ServerApp": out / "usbwifi-existing/Iap2ServerApp/Iap2ServerApp.dex",
        "PhoneProjection": out / "usbwifi-existing/PhoneProjection/PhoneProjection.dex",
        "Bluetooth": out / "bluetooth/Bluetooth.dex",
        "HKMC_BtSettings": out / "delete/HKMC_BtSettings.dex",
    }


def _smali_rel_to_desc(path_rel: str) -> str:
    return "L" + path_rel.removesuffix(".smali") + ";"


def _collect_edited_methods(stages: dict) -> dict[str, dict[str, set[str]]]:
    merged: dict[str, dict[str, set[str]]] = {}

    def add_map(app: str, raw: dict | None) -> None:
        if not raw:
            return
        app_map = merged.setdefault(app, {})
        for path_rel, methods in raw.items():
            desc = _smali_rel_to_desc(path_rel)
            app_map.setdefault(desc, set()).update(methods)

    if "owner" in stages:
        add_map("HKMC_DiPO", stages["owner"].get("edited_methods"))
    if "delete" in stages:
        add_map("HKMC_BtSettings", stages["delete"].get("edited_methods"))
    if "lanes" in stages:
        for app, info in stages["lanes"].get("apps", {}).items():
            add_map(app, info.get("edited_methods"))
    if "usbwifi-existing" in stages:
        for app, info in stages["usbwifi-existing"].get("apps", {}).items():
            add_map(app, info.get("edited_methods"))
    if "bluetooth" in stages:
        add_map("Bluetooth", stages["bluetooth"].get("edited_methods"))
    return merged


_BUILD_D_NATIVE_MOD = None


def _build_d_native():
    global _BUILD_D_NATIVE_MOD
    if _BUILD_D_NATIVE_MOD is None:
        import importlib.util

        path = ROOT / "tools/build-d-native.py"
        d_native_dir = str(ROOT / "tools/d_native")
        prev_build = sys.modules.pop("build", None)
        inserted = d_native_dir not in sys.path
        if inserted:
            sys.path.insert(0, d_native_dir)
        try:
            spec = importlib.util.spec_from_file_location("danpung_chain_build_d_native", path)
            assert spec is not None and spec.loader is not None
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            _BUILD_D_NATIVE_MOD = module
        finally:
            if prev_build is not None:
                sys.modules["build"] = prev_build
            else:
                sys.modules.pop("build", None)
            if inserted and d_native_dir in sys.path:
                sys.path.remove(d_native_dir)
    return _BUILD_D_NATIVE_MOD


def _verify_d_native_dir(directory: Path, required_names=None) -> Path:
    """외부/빌드 D-native 디렉터리의 현재 소스·웨이브·핀 출처를 Fail-Closed 검증한다."""
    bdn = _build_d_native()
    pins = read_json(ROOT / "packaging/binary-pins.json")
    names = tuple(required_names) if required_names is not None else bdn.PRODUCT_NAMES
    try:
        return bdn.verify_d_native_dir(
            directory, pins=pins, required_names=names, repo=ROOT, require_pins=True,
        )
    except ValueError as exc:
        raise RuntimeError(str(exc)) from exc


def d_native_elfs(directory: Path, libraries=None) -> dict[str, Path]:
    """단일 산출물 세대에서 모든 요청 DSO와 현재 소스·웨이브·배포 핀을 대조한다."""
    names = sorted(set(libraries) if libraries is not None else set().union(*dv.JNI_DSOS_BY_APP.values()))
    if not names:
        return {}
    verified = _verify_d_native_dir(directory, required_names=names)
    return {name: (verified / name).resolve() for name in names}


def _run_dalvik_verify(stock_dir: Path, out: Path, stages: dict, jni_specs_by_app: dict) -> dict:
    dex_map = _final_dex_map(out)
    for app, p in dex_map.items():
        require(p.is_file(), f"dalvik-verify: missing final DEX for {app}: {p}")
    edited_by_app = _collect_edited_methods(stages)
    report = dv.verify_all_apps(
        dex_map,
        stock_dir,
        edited_methods_by_app=edited_by_app,
        jni_specs_by_app=jni_specs_by_app,
        fail_on_error=False,
    )
    for app, path in dex_map.items():
        report["apps"][app]["dex_sha256"] = sha256_file(path)
    write_json(out / "dalvik-verify-receipt.json", report)
    for app, app_rep in report["apps"].items():
        print(
            f"  {'OK  ' if app_rep['pass'] else 'FAIL'} {app}: "
            f"fields={app_rep['resolved_fields']}/{app_rep['unresolved_fields']} "
            f"methods={app_rep['resolved_methods']}/{app_rep['unresolved_methods']} "
            f"new_unres={app_rep['new_unresolved']} "
            f"dp_unres={app_rep['danpung_or_patched_unresolved']} "
            f"violations={len(app_rep['violations'])}",
            flush=True,
        )
    return report


def _build_fast_deltas(
    tools: ToolEnv,
    stock_dir: Path,
    additional_stock_dirs: dict[str, Path],
    porter_out_dir: Path,
    porter_receipt: dict,
    fast_deltas_dir: Path,
) -> dict:
    """Universal에서 검증한 모든 관리 DEX로 고유한 순정 ODEX별 Fast 델타를 만든다."""
    require(not fast_deltas_dir.exists(), f"fast-deltas: fresh directory required: {fast_deltas_dir}")
    vehicle_stocks = {"neev": stock_dir, **additional_stock_dirs}
    require(set(vehicle_stocks) == set(fmt.OFFICIAL_PROFILES), "Fast 델타에 등록된 모든 프로필 필요")
    stocks: dict[str, dict[str, bytes]] = {}
    rebuilt: dict[str, dict[str, bytes]] = {}
    for model, sdir in vehicle_stocks.items():
        vrec = porter_receipt[f"verify_{model}"]
        stocks[model] = {}
        rebuilt[model] = {}
        for app in fmt.PORTER_APPS:
            dv_row = vrec["dalvik_verify"][app]
            require(dv_row["pass"] is True and dv_row["violations"] == 0,
                    f"fast-deltas: {model}/{app} failed dalvik_verify")
            stock_path = sdir / "app" / f"{app}.odex"
            dex_path = porter_out_dir / f"verify-{model}" / f"{app}.rebuilt.dex"
            require(stock_path.is_file() and dex_path.is_file(),
                    f"fast-deltas: missing stock or rebuilt DEX for {model}/{app}")
            dex_bytes = dex_path.read_bytes()
            require(dex_bytes.startswith(b"dex\n035\x00"),
                    f"fast-deltas: {model}/{app} rebuilt output is not DEX035")
            require(sha256_bytes(dex_bytes) == vrec["apps"][app]["rebuilt_dex_sha256"],
                    f"fast-deltas: {model}/{app} rebuilt DEX SHA-256 differs from porter receipt")
            stocks[model][app] = stock_path.read_bytes()
            rebuilt[model][app] = dex_bytes

    for peer in ("", "040"):
        for app in fmt.PORTER_APPS:
            require(stocks["ax1" + peer][app] == stocks["nx4" + peer][app],
                    f"fast-deltas: AX1/NX4 {peer} stock {app}.odex mismatch")
            require(rebuilt["ax1" + peer][app] == rebuilt["nx4" + peer][app],
                    f"fast-deltas: AX1/NX4 {peer} rebuilt {app}.dex mismatch")
    require(stocks["neev"]["Iap2ServerApp"] == stocks["ceev"]["Iap2ServerApp"],
            "fast-deltas: NEEV and CEEV stock Iap2ServerApp.odex are not byte-identical")
    require(rebuilt["neev"]["Iap2ServerApp"] == rebuilt["ceev"]["Iap2ServerApp"],
            "fast-deltas: NEEV and CEEV rebuilt Iap2ServerApp.dex are not byte-identical")

    return _write_fast_deltas(tools, stocks, rebuilt, fast_deltas_dir, expected_count=fmt.OFFICIAL_FAST_DELTA_COUNT)


def _build_neev040_fast_deltas(tools, stock040, stages, fast_deltas_dir):
    require(not fast_deltas_dir.exists(), f"fast-deltas: fresh directory required: {fast_deltas_dir}")
    roots = {"neev040": stock040}
    maps = {"neev040": {
        app: stages / "neev040-port/dex" / (app + ".dex") for app in fmt.PORTER_APPS}}
    stocks = {fw: {app: (root / "app" / (app + ".odex")).read_bytes() for app in fmt.PORTER_APPS}
              for fw, root in roots.items()}
    rebuilt = {fw: {app: path.read_bytes() for app, path in paths.items()} for fw, paths in maps.items()}
    return _write_fast_deltas(tools, stocks, rebuilt, fast_deltas_dir, expected_count=7)


def _build_neev_fast_deltas(tools, stock_dir, stock040, stages, fast_deltas_dir):
    require(not fast_deltas_dir.exists(), f"fast-deltas: fresh directory required: {fast_deltas_dir}")
    roots = {"neev": stock_dir, "neev040": stock040}
    maps = {"neev": _final_dex_map(stages), "neev040": {
        app: stages / "neev040-port/dex" / (app + ".dex") for app in fmt.PORTER_APPS}}
    stocks = {fw: {app: (root / "app" / (app + ".odex")).read_bytes() for app in fmt.PORTER_APPS}
              for fw, root in roots.items()}
    rebuilt = {fw: {app: path.read_bytes() for app, path in paths.items()} for fw, paths in maps.items()}
    return _write_fast_deltas(tools, stocks, rebuilt, fast_deltas_dir, expected_count=14)


def _build_neev_ax1_fast_deltas(tools, stock_dir, stock040, ax1_stock_dir, ax1040_stock_dir, stages, fast_deltas_dir):
    require(not fast_deltas_dir.exists(), f"fast-deltas: fresh directory required: {fast_deltas_dir}")
    roots = {"neev": stock_dir, "neev040": stock040, "ax1": ax1_stock_dir, "ax1040": ax1040_stock_dir}
    maps = {
        "neev": _final_dex_map(stages),
        "neev040": {app: stages / "neev040-port/dex" / (app + ".dex") for app in fmt.PORTER_APPS},
        "ax1040": {app: stages / "ax1040-port/dex" / (app + ".dex") for app in fmt.PORTER_APPS},
        "ax1": {app: stages / "ax1-port" / (app + ".rebuilt.dex") for app in fmt.PORTER_APPS},
    }
    stocks = {fw: {app: (root / "app" / (app + ".odex")).read_bytes() for app in fmt.PORTER_APPS}
              for fw, root in roots.items()}
    rebuilt = {fw: {app: path.read_bytes() for app, path in paths.items()} for fw, paths in maps.items()}
    return _write_fast_deltas(tools, stocks, rebuilt, fast_deltas_dir, expected_count=28)


def _run_ax1_port(tools, stock_dir, ax1_stock_dir, out, stages, jni_specs_by_app):
    """NEEV V039 기준 팩으로 AX1 V039 7개 앱 DEX를 이식하고 Dalvik 정적 검증(7/7)을 수행한다."""
    import porter_stage as ps

    work = out / "ax1-port"
    require(not work.exists(), f"fresh ax1-port directory required: {work}")
    edited = _collect_edited_methods(stages)
    ref039 = out / "neev040-port/ref039"
    porter_cls = ref039 / "porter-build/classes"
    pack_dir = ref039 / "pack"
    if not (porter_cls.is_dir() and pack_dir.is_dir()):
        porter_cls, pack_dir, _, _, _ = ps.build_reference_pack(
            tools, stock_dir, _final_dex_map(out), work / "ref039", edited,
        )
    res = ps.verify_porter_serve(
        tools, porter_cls, pack_dir, ax1_stock_dir, fmt.PORTER_APPS, work,
        expected_dex_map=None, require_identical=False, verify_dalvik=True,
        ref_edited_methods_by_app=edited, jni_specs_by_app=jni_specs_by_app,
    )
    require(set(res["dalvik_verify"]) == set(fmt.PORTER_APPS), "AX1 Dalvik 검증 대상 7개 필요")
    for app, dv_row in res["dalvik_verify"].items():
        require(dv_row["pass"] is True and dv_row["violations"] == 0,
                f"ax1-port: {app} failed dalvik_verify")
    res["dex_sha256"] = {app: row["rebuilt_dex_sha256"] for app, row in res["apps"].items()}
    return res


def _write_fast_deltas(tools, stocks, rebuilt, fast_deltas_dir, *, expected_count):
    patches_out = fast_deltas_dir / "patches"
    patches_out.mkdir(parents=True)
    jobs: list[tuple[str, str, list[str], bytes, bytes, str]] = []
    seen_paths: set[str] = set()
    for app in fmt.PORTER_APPS:
        groups: dict[str, list[str]] = {}
        for model in stocks:
            s_md5 = md5_bytes(stocks[model][app])
            groups.setdefault(s_md5, []).append(model)
        for stock_md5 in sorted(groups):
            models_in_group = groups[stock_md5]
            lead = models_in_group[0]
            stock_bytes = stocks[lead][app]
            target_dex = rebuilt[lead][app]
            for peer in models_in_group[1:]:
                require(stocks[peer][app] == stock_bytes,
                        f"fast-deltas: stock MD5 collision without byte equality for {app} ({lead} vs {peer})")
                require(rebuilt[peer][app] == target_dex,
                        f"fast-deltas: shared stock {app} produced different DEX for {lead} vs {peer}")
            pkg_delta = f"patches/{app}.{stock_md5[:8]}.lpd"
            require(pkg_delta not in seen_paths, f"fast-deltas: 8-hex filename collision {pkg_delta}")
            seen_paths.add(pkg_delta)
            jobs.append((app, stock_md5, models_in_group, stock_bytes, target_dex, pkg_delta))

    def _build_one(job: tuple[str, str, list[str], bytes, bytes, str]) -> tuple[tuple[str, str], bytes, dict]:
        app, stock_md5, models_in_group, stock_bytes, target_dex, pkg_delta = job
        delta = create_lpd(stock_bytes, target_dex, tools.bsdiff_path)
        out_md5 = md5_bytes(target_dex)
        hdr = fmt.parse_lpd_header(delta, pkg_delta)
        require(hdr["src_md5"] == stock_md5 and hdr["out_md5"] == out_md5,
                f"fast-deltas: LPD1 header mismatch for {pkg_delta}")
        (fast_deltas_dir / pkg_delta).write_bytes(delta)
        row = {
            "kind": "odex",
            "key": app,
            "stock_md5": stock_md5,
            "out_md5": out_md5,
            "output_sha256": sha256_bytes(target_dex),
            "pkg_delta": pkg_delta,
            "delta_sha256": sha256_bytes(delta),
            "vehicles": sorted(models_in_group),
        }
        return (app, stock_md5), delta, row

    workers = max(1, min(8, len(jobs), os.cpu_count() or 1))
    if workers > 1:
        with ThreadPoolExecutor(max_workers=workers) as pool:
            built = list(pool.map(_build_one, jobs))
    else:
        built = [_build_one(j) for j in jobs]

    rows: list[dict] = []
    delta_by_app_md5: dict[tuple[str, str], bytes] = {}
    for pair, delta, row in built:
        delta_by_app_md5[pair] = delta
        rows.append(row)

    require(len(rows) == expected_count,
            f"fast-deltas: expected {expected_count} deduplicated LPDs, got {len(rows)}")

    # Independent LPD1 round-trip verification across each selected firmware and all seven apps.
    verify_jobs = [(model, app) for model in stocks for app in fmt.PORTER_APPS]

    def _verify_one(item: tuple[str, str]) -> None:
        model, app = item
        stock_bytes = stocks[model][app]
        s_md5 = md5_bytes(stock_bytes)
        delta = delta_by_app_md5[(app, s_md5)]
        restored = apply_lpd(stock_bytes, delta)
        require(restored == rebuilt[model][app] and restored.startswith(b"dex\n035\x00"),
                f"fast-deltas: round-trip LPD1 mismatch for {model}/{app}")

    if workers > 1 and len(verify_jobs) > 1:
        with ThreadPoolExecutor(max_workers=min(8, len(verify_jobs), os.cpu_count() or 1)) as pool:
            list(pool.map(_verify_one, verify_jobs))
    else:
        for item in verify_jobs:
            _verify_one(item)

    from cp_history_check import backend_digest
    manifest_doc = {
        "schema": 1,
        "kind": "danpung-fast-odex-deltas",
        "package_version": fmt.PACKAGE_VERSION,
        "backend_sources_sha256": backend_digest(),
        "vehicles": list(stocks),
        "rows": rows,
    }
    manifest_path = fast_deltas_dir / "fast-deltas-manifest.json"
    write_json(manifest_path, manifest_doc)
    return {
        "dir": str(fast_deltas_dir),
        "count": len(rows),
        "manifest_sha256": sha256_file(manifest_path),
    }


def _audit_arm_elf32_static(raw: bytes, label: str, *, expected_type: int) -> None:
    """순수 Python으로 ARMv7 EABI5 ELF32 헤더와 프로그램 헤더 범위를 정적 검증한다."""
    require(len(raw) >= 52 and raw[:7] == b"\x7fELF\x01\x01\x01", f"{label}: ARM ELF32 리틀엔디안 아님")
    e_type, e_machine = struct.unpack_from("<HH", raw, 16)
    require((e_type, e_machine) == (expected_type, 40),
            f"{label}: ELF type/machine 불일치 ({e_type}, {e_machine})")
    e_flags = struct.unpack_from("<I", raw, 36)[0]
    require((e_flags >> 24) == 5 and not (e_flags & 0x400), f"{label}: ARM soft-float EABI5 아님 (0x{e_flags:08x})")
    phoff = struct.unpack_from("<I", raw, 28)[0]
    phsize, phnum = struct.unpack_from("<HH", raw, 42)
    require(phsize == 32 and phnum > 0 and phoff + phsize * phnum <= len(raw), f"{label}: ELF 프로그램 헤더 범위 오류")
    if expected_type == 2:
        headers = [struct.unpack_from("<8I", raw, phoff + i * phsize) for i in range(phnum)]
        require(all(h[0] not in (2, 3) for h in headers), f"{label}: 정적 ELF에 PT_DYNAMIC/PT_INTERP 존재")


def _verify_native_target_static(
    row: dict,
    stock_target: Path,
    reference_stock: Path,
    stages_dir: Path,
    *,
    strict_pins: bool,
) -> tuple[str, str]:
    """Windows fast-test에서 qemu-arm-static 없이 순정 지문·레시피 번들·커밋 핀/소스 산출물을 정적 검증한다."""
    name = row["key"]
    feature = row["native_recipe"]
    stock_bytes = (stock_target / row["stock_rel"]).read_bytes()
    require(md5_bytes(stock_bytes) == row["stock_md5"], f"{name}: 순정 바이너리 MD5 불일치")
    package_usb.native_bundle_for([feature])
    ref_bytes = (reference_stock / row["stock_rel"]).read_bytes()
    if name in SOURCE_STAGES and stock_bytes == ref_bytes:
        output = (stages_dir / SOURCE_STAGES[name] / name).read_bytes()
        out_md5, out_sha = md5_bytes(output), sha256_bytes(output)
        if strict_pins:
            require(row["out_md5"] == out_md5 and row["output_sha256"] == out_sha,
                    f"strict mode: {name} output mismatch")
        return out_md5, out_sha
    require(bool(row.get("out_md5")) and bool(row.get("output_sha256")),
            f"{name}: 정적 검증에 필요한 출력 지문이 프로필에 없습니다")
    return row["out_md5"], row["output_sha256"]


def _verify_fast_damage(qemu, cfg_exe, work, rows, inputs):
    """Exercise the stamped full LPD1 body and each LPA1 reference separately."""
    require(set(rows) == set(inputs), "Fast ARM test inputs do not match the stamped rows")
    sandbox = work / "tamper-test"
    (sandbox / "patches").mkdir(parents=True)
    shutil.copytree(work / "files/lp", sandbox / "files/lp")
    aliases = []
    direct = []
    for pair, (_, rel, _) in sorted(rows.items()):
        data = (work / rel).read_bytes()
        if data.startswith(b"LPA1"):
            require(len(data) == 20, f"bad Fast alias: {rel}")
            aliases.append((pair, rel, data))
        else:
            require(data.startswith(b"LPD1") and len(data) >= 52, f"bad Fast delta: {rel}")
            direct.append(pair)
            (sandbox / rel).write_bytes(data[:-1] + bytes([data[-1] ^ 1]))
    require(direct, "Fast ARM test requires a complete LPD1 body")

    def reject(pair, expected):
        app, _ = pair
        dest = sandbox / "tampered.out"
        result = subprocess.run([qemu, cfg_exe, "odex", app, inputs[pair], dest],
                                cwd=sandbox, capture_output=True, text=True, timeout=60)
        require(result.returncode == 1 and expected in result.stderr and not dest.exists(),
                f"fast ARM {app} expected {expected!r}: rc={result.returncode} stderr={result.stderr!r}")

    for pair in direct:
        reject(pair, "package delta digest mismatch")
    for pair, rel, data in aliases:
        app, md5 = pair
        require((app, data[4:].hex()) in direct, f"missing Fast alias owner: {rel}")
        # A self-reference must fail before opening any body. With the real reference
        # restored, the damaged owner's SHA-256 must then fail independently.
        (sandbox / rel).write_bytes(b"LPA1" + bytes.fromhex(md5))
        reject(pair, "invalid LPD1 alias")
        (sandbox / rel).write_bytes(data)
        reject(pair, "invalid shared LPD1 body")
    write_json(work / "fast-damage.json", {"rejected_damaged_lpd": len(direct),
                                          "rejected_self_alias": len(aliases),
                                          "rejected_damaged_owner": len(aliases)})


def _verify_installed_native(
    tools,
    install_zip,
    stock_profiles,
    stages_dir,
    work,
    *,
    reference_stock=None,
    allow_static_native: bool = False,
    served_dex=None,
):
    """ZIP의 ARM 실행기·네이티브 레시피·ELF 헤더 및 Fast 델타를 대조한다."""
    import aa_pic
    import build_aa_fingerprints
    import build_cp_fingerprints
    if allow_static_native:
        qemu = None
    else:
        require(sys.platform != "win32",
                "qemu-arm-static 런타임 검증은 Linux/WSL 호스트에서만 실행할 수 있습니다.")
        qemu = package_usb.template_engine().find_qemu(None)
    work.mkdir()
    with zipfile.ZipFile(install_zip) as usb, zipfile.ZipFile(io.BytesIO(usb.read("packages/danpung.zip"))) as pkg:
        members = pkg.namelist()
        all_member_bytes = {name: pkg.read(name) for name in members if not name.endswith("/")}
        meta_info = fmt.validate_nemesis_meta(all_member_bytes["NEMESIS.data"], all_member_bytes)
        dex_engine = meta_info["dex_engine"]
        direct = fmt.DEX_NATIVE_TOOL in all_member_bytes
        if dex_engine == "dex" or direct:
            require(not any(name.endswith(".lpd") for name in members),
                    "package: unexpected .lpd member in non-Fast install")
        else:
            lpd_names = sorted(name for name in members if name.endswith(".lpd"))
            expected_lpd_count = len({(app, md5_bytes((stock / "app" / f"{app}.odex").read_bytes()))
                                      for _, stock, _ in stock_profiles for app in fmt.PORTER_APPS})
            require(len(lpd_names) == meta_info["fast_delta_count"] == expected_lpd_count,
                    f"package: expected {expected_lpd_count} stamped odex LPDs in Fast install, got {len(lpd_names)}")
            require(not any(name.startswith(("files/porter/", "files/porter-")) for name in members),
                    "package: unexpected files/porter/* member in Fast install")
        descriptor = configparser.ConfigParser(interpolation=None)
        descriptor.read_string(all_member_bytes["NEMESIS.data"].decode("utf-8"))
        # Pure-Python ARM ELF32 static header audit for every shipped ARM executable and D-native DSO.
        executors = ["bin/lp-native-porter", "bin/lp-danpung", "bin/DCore"]
        if direct:
            executors.append(fmt.DEX_NATIVE_TOOL)
        for exe_name in executors:
            _audit_arm_elf32_static(all_member_bytes[exe_name], exe_name, expected_type=2)
        for lib_name in sorted(n for n in all_member_bytes if n.startswith("files/lib/") and n.endswith(".so")):
            _audit_arm_elf32_static(all_member_bytes[lib_name], lib_name, expected_type=3)
        for name in members:
            # DANPUNG_LP_MANIFEST_V2: both executors authenticate files/lp/manifest-*.txt in their cwd.
            if (name in ("bin/lp-native-porter", "bin/lp-danpung")
                    or name.startswith(("files/native-porter/", "files/lp/"))
                    or (dex_engine == "exec" and name.startswith("patches/") and name.endswith(".lpd"))):
                target = (work / name).resolve()
                require(target.is_relative_to(work.resolve()), "package: invalid package member path")
                if name.endswith("/"):
                    continue
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(all_member_bytes[name])
        executable = work / "bin/lp-native-porter"
        cfg_exe = work / "bin/lp-danpung"
        if sys.platform != "win32":
            executable.chmod(0o755)
            cfg_exe.chmod(0o755)
    plans = work / "fresh-source-plans"
    recipes = work / "fresh-recipes"
    reference = (Path(reference_stock) if reference_stock is not None
                 else next(stock for model, stock, _ in stock_profiles if model == "neev"))
    probe_stock = stock_profiles[0][1]
    for name, stage_id in SOURCE_STAGES.items():
        feature = next(fid for filename, fid in fmt.NATIVE_TARGETS.values() if filename == name)
        shutil.copytree(stages_dir / stage_id / "plan", plans / feature)
    rust_dir = ROOT / "src/kr-livepatch/native-porter/src"
    aa_stage = stages_dir / SOURCE_STAGES["libautoreceiver_infobank.so"]
    with ThreadPoolExecutor(max_workers=2) as fp_pool:
        f_cp = fp_pool.submit(build_cp_fingerprints.generate, reference, plans, ROOT, recipes)
        f_aa = fp_pool.submit(
            build_aa_fingerprints.generate,
            reference / "lib/libautoreceiver_infobank.so",
            plans / "aa-receiver",
            (aa_stage / "transport.bin").read_bytes(),
            read_json(aa_stage / "transport-rel32.json"),
        )
        cp_rs = f_cp.result()
        aa_spec, aa_rs = f_aa.result()
    require(cp_rs.encode() == (rust_dir / "cp_fingerprints.rs").read_bytes(),
            "fresh CarPlay fingerprint constants differ from the compiled source")
    require(aa_rs == (rust_dir / "aa_fingerprints.rs").read_bytes(),
            "fresh AA fingerprint constants differ from the compiled source")
    for name, stage_id in SOURCE_STAGES.items():
        feature = next(fid for filename, fid in fmt.NATIVE_TARGETS.values() if filename == name)
        packaged = work / "files/native-porter" / feature
        spec = aa_spec if feature == "aa-receiver" else (recipes / feature / "recipe.json").read_bytes()
        payload = (stages_dir / stage_id / "plan/feature.bin").read_bytes()
        if feature == "aa-receiver":
            payload = aa_pic.pack_feature(payload, json.loads(spec))
        require(spec == (packaged / "recipe.json").read_bytes() and
                payload == (packaged / "feature.bin").read_bytes(),
                f"{feature}: packaged structural recipe or PIC feature differs from fresh source")

    if not allow_static_native:
        # Real ARM executors refuse a one-byte-tampered V2 table (all three variants, before any output).
        for role, (tool, table_name) in fmt.LP_ROLES.items():
            table_path = work / table_name
            good_table = table_path.read_bytes()
            table_path.write_bytes(good_table[:-2] + bytes([good_table[-2] ^ 1]) + good_table[-1:])
            probe_out = work / f"tampered-{role}.out"
            probe_args = ([qemu, cfg_exe, "cfg", "featurexml", probe_stock / "onebin/neev_kr/featurexml.cfg", probe_out]
                          if role == "danpung" else
                          [qemu, executable, "fragment", "iap2-session", probe_stock / "lib/libiap2session.so", probe_out])
            probe = subprocess.run(probe_args, cwd=work, capture_output=True, text=True, timeout=60)
            table_path.write_bytes(good_table)
            require(probe.returncode == 2 and "manifest table digest mismatch" in probe.stderr and not probe_out.exists(),
                    f"package: ARM {tool} accepted a tampered {table_name}: rc={probe.returncode} {probe.stderr!r}")

    if dex_engine == "exec" and not direct:
        # Verify all LPD1 restorations against the V2 dex table (pure Python on every host).
        stamped_rows: dict[tuple[str, str], tuple[str, str, str]] = {}
        for line in fmt.lp_table_rows(all_member_bytes, "danpung"):
            kind, app_key, s_md5, o_md5, p_rel, d_sha = line.split("|")
            require(kind == "odex", f"fast manifest non-odex row: {line!r}")
            stamped_rows[(app_key, s_md5)] = (o_md5, p_rel, d_sha)
        lpd_check_jobs = [(model, stock, app) for model, stock, _profile in stock_profiles for app in fmt.PORTER_APPS]

        def _check_one_lpd(item: tuple[str, Path, str]) -> tuple[tuple[str, str], Path]:
            model, stock, app = item
            stock_bytes = (stock / "app" / f"{app}.odex").read_bytes()
            s_md5 = md5_bytes(stock_bytes)
            require((app, s_md5) in stamped_rows, f"fast manifest missing {model}/{app} ({s_md5})")
            o_md5, p_rel, d_sha = stamped_rows[(app, s_md5)]
            require((work / p_rel).read_bytes() == all_member_bytes[p_rel],
                    f"fast member extraction mismatch: {p_rel}")
            delta_bytes = fmt.read_fast_delta(all_member_bytes, p_rel)
            require(sha256_bytes(delta_bytes) == d_sha, f"fast delta sha256 mismatch: {p_rel}")
            restored = apply_lpd(stock_bytes, delta_bytes)
            require(restored.startswith(b"dex\n035\x00") and md5_bytes(restored) == o_md5,
                    f"fast LPD1 apply mismatch for {model}/{app}")
            if served_dex is not None:
                served = served_dex / f"verify-{model}" / f"{app}.rebuilt.dex"
                require(restored == served.read_bytes(), f"Fast/Universal DEX mismatch for {model}/{app}")
            return (app, s_md5), stock / "app" / f"{app}.odex"

        with ThreadPoolExecutor(max_workers=min(len(lpd_check_jobs), 8, os.cpu_count() or 1)) as lpd_pool:
            inputs = dict(lpd_pool.map(_check_one_lpd, lpd_check_jobs))
        if not allow_static_native:
            # Negative stock rejection via real ARM bin/lp-danpung under qemu-arm-static
            neev_gpm_src = (probe_stock / "app/HKMC_GPM.odex").read_bytes()
            bad_stock = work / "bad-stock-gpm.odex"
            bad_stock.write_bytes(bytes([neev_gpm_src[0] ^ 1]) + neev_gpm_src[1:])
            bad_out = work / "bad-stock-gpm.out"
            neg = subprocess.run([qemu, cfg_exe, "odex", "HKMC_GPM", bad_stock, bad_out],
                                 cwd=work, capture_output=True, text=True, timeout=60)
            require(neg.returncode == 1 and "unknown target or incompatible stock fingerprint" in neg.stderr
                    and not bad_out.exists(),
                    f"fast ARM lp-danpung did not reject mismatched stock: rc={neg.returncode} stderr={neg.stderr!r}")
            _verify_fast_damage(qemu, cfg_exe, work, stamped_rows, inputs)

    readelf_bin = tools.arm_tool("readelf") if tools.arm_bin_dir is not None else None
    comparisons = {}
    for model, stock, profile in stock_profiles:
        native = {}
        for row in profile["patches"]:
            if row["index"] not in fmt.NATIVE_TARGETS:
                continue
            name, feature = fmt.NATIVE_TARGETS[row["index"]]
            spec = descriptor[f"patch.{row['index']}"]
            require(row["key"] == name and row.get("native_recipe") == feature
                    and row["pkg_delta"] is None and row["delta_sha256"] is None
                    and spec["tool"] == "bin/lp-native-porter" and spec["args"] == f"fragment {feature}"
                    and spec["target"] == row["target"], f"{name}: installed native descriptor mismatch")
            src = stock / row["stock_rel"]
            same_reference_input = sha256_file(src) == sha256_file(reference / row["stock_rel"])
            if allow_static_native:
                require(md5_bytes(src.read_bytes()) == row["stock_md5"], f"{model}/{name}: stock MD5 mismatch")
                if name in SOURCE_STAGES and same_reference_input:
                    stage_elf = stages_dir / SOURCE_STAGES[name] / name
                    data = stage_elf.read_bytes()
                    require(sha256_bytes(data) == row["output_sha256"] and md5_bytes(data) == row["out_md5"],
                            f"{model}/{name}: source-stage ELF differs from profile")
                    _audit_arm_elf32_static(data, f"{model}/{name}", expected_type=3)
                    if readelf_bin is not None:
                        elf_audit = subprocess.run([str(readelf_bin), "-W", "-l", "-S", "-d", "-r", str(stage_elf)],
                            stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                            env=tools.env_with_libs(tools.arm_lib_dir), timeout=60)
                        require(elf_audit.returncode == 0 and not elf_audit.stderr.strip(),
                                f"{model}/{name}: readelf diagnostic")
                native[name] = {
                    "feature": feature,
                    "output_sha256": row["output_sha256"],
                    "output_md5": row["out_md5"],
                    "source_stage": SOURCE_STAGES.get(name) if same_reference_input else None,
                    "qemu_arm_verified": False,
                    "verification_mode": "static-windows-native",
                }
                continue
            dest = work / (model + "-" + name)
            proc = subprocess.run([qemu, executable, "fragment", feature, src, dest], cwd=work,
                                  capture_output=True, timeout=60)
            require(proc.returncode == 0 and dest.is_file(), f"{model}/{name}: native porter rejected stock")
            data = dest.read_bytes()
            digest = sha256_bytes(data)
            require(digest == row["output_sha256"] and md5_bytes(data) == row["out_md5"],
                    f"{model}/{name}: installed output differs from profile")
            repeat = work / f"{model}-{name}.repeat"
            require(subprocess.run([qemu, executable, "fragment", feature, dest, repeat], cwd=work,
                                   capture_output=True, timeout=60).returncode == 0 and repeat.read_bytes() == data,
                    f"{model}/{name}: reapplying changed the result")
            elf_audit = subprocess.run([str(tools.arm_tool("readelf")), "-W", "-l", "-S", "-d", "-r", str(dest)],
                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, env=tools.env_with_libs(tools.arm_lib_dir), timeout=60)
            require(elf_audit.returncode == 0 and not elf_audit.stderr.strip(), f"{model}/{name}: readelf diagnostic")
            if name in SOURCE_STAGES and same_reference_input:
                stage = stages_dir / SOURCE_STAGES[name]
                require((stage / name).read_bytes() == data, f"{model}/{name}: installed result differs from source")
            native[name] = {"feature": feature, "output_sha256": digest, "output_md5": md5_bytes(data),
                            "source_stage": SOURCE_STAGES.get(name) if same_reference_input else None,
                            "repeat_identical": True, "readelf_warnings": 0, "qemu_arm_verified": True}
        require(len(native) == len(fmt.NATIVE_TARGETS), f"{model}: incomplete native coverage")
        if not allow_static_native:
            cfg_rows = {}
            for onebin in (("nx4_kr", "nx4hev_kr") if model.startswith("nx4") else (profile["model"],)):
                original = stock / "onebin" / onebin / "featurexml.cfg"
                target = work / f"{model}-{onebin}.cfg"
                cmd = [qemu, cfg_exe, "cfg", "featurexml"]
                require(subprocess.run([*cmd, original, target], cwd=work, timeout=30).returncode == 0,
                        f"{onebin}: configuration patch failed")
                before = original.read_bytes().splitlines(keepends=True)
                after = target.read_bytes().splitlines(keepends=True)
                expected = {b"-/system/etc/permissions/com.hkmc.software." + token + b".xml"
                            for token in (b"wifihotspot", b"connectivity.androidauto_wireless",
                                          b"connectivity.carplay_wireless")}
                changes = [(a, b) for a, b in zip(before, after) if a != b]
                require(len(before) == len(after) and len(changes) == 3 and
                        {a.strip() for a, b in changes if b == b"#" + a} == expected,
                        f"{onebin}: unexpected configuration changes")
                repeat = work / f"{model}-{onebin}.repeat"
                require(subprocess.run([*cmd, target, repeat], cwd=work, timeout=30).returncode == 10
                        and not repeat.exists(), f"{onebin}: configuration repeat changed the output")
                cfg_rows[onebin] = {"output_sha256": sha256_file(target), "apply": 0, "repeat": 10}
            write_json(work / f"{model}-cfg-receipt.json", cfg_rows)
        comparisons[model] = native
    return comparisons


def _run_package_neev040_fast_test(
    tools, stock_dir, stock040, out_dir, binary_overrides, verification_only,
    d_native_dir, expect_same_patch_tools=(), *, strict_pins=False, linux_verify=False,
):
    stages_dir = out_dir.parent
    allow_static_native = (sys.platform == "win32") and not linux_verify
    profile040 = fmt.verification_profile(package_usb.v040_profile(), linux_verify=linux_verify, strict=strict_pins)
    profile040["reference"] = False
    fast_dir = stages_dir / "fast-deltas"
    fast_deltas = _build_neev040_fast_deltas(tools, stock040, stages_dir, fast_dir)
    dex_rows = {(r["key"], r["stock_md5"]): r for r in read_json(fast_dir / "fast-deltas-manifest.json")["rows"]}
    if strict_pins:
        v040_pins = ROOT / "profiles" / package_usb.V040_ID / "porter-pins.json"
        require((stages_dir / "neev040-port/porter-pins.json").read_bytes() == v040_pins.read_bytes(),
                "strict mode: rebuilt V040 porter fingerprints differ from committed pins")
        for row in profile040["patches"]:
            if row["kind"] == "odex":
                fresh = dex_rows[row["key"], row["stock_md5"]]
                for field in ("out_md5", "output_sha256", "delta_sha256"):
                    require(row[field] == fresh[field], f"strict mode: {row['stock_rel']} {field} mismatch")
    plans = stages_dir / "source-plans"
    for name, stage in SOURCE_STAGES.items():
        feature = next(fid for filename, fid in fmt.NATIVE_TARGETS.values() if filename == name)
        shutil.copytree(stages_dir / stage / "plan", plans / feature)
    prev_plans = os.environ.get("DANPUNG_NATIVE_PLANS")
    os.environ["DANPUNG_NATIVE_PLANS"] = str(plans)
    try:
        for row in profile040["patches"]:
            name = row["key"]
            if row["kind"] == "odex":
                fresh = dex_rows[name, row["stock_md5"]]
                require(row["stock_md5"] == fresh["stock_md5"], f"{name}: NEEV V040 stock MD5 mismatch")
                for field in ("out_md5", "output_sha256", "delta_sha256", "pkg_delta"):
                    row[field] = fresh[field]
            elif row["index"] in fmt.NATIVE_TARGETS:
                if allow_static_native:
                    out_md5, out_sha = _verify_native_target_static(
                        row, stock040, stock_dir, stages_dir, strict_pins=strict_pins,
                    )
                else:
                    output = package_usb.native_feature_output(
                        row["native_recipe"], (stock040 / row["stock_rel"]).read_bytes(),
                    )
                    out_md5, out_sha = md5_bytes(output), sha256_bytes(output)
                    if row["index"] == 3:
                        require((out_md5, out_sha) == (row["out_md5"], row["output_sha256"]),
                                "NEEV V040 CarPlay Core 포터 재현 지문 불일치")
                    if strict_pins:
                        require(row["out_md5"] == out_md5 and row["output_sha256"] == out_sha,
                                f"strict mode: V040 {name} output mismatch")
                row.update(out_md5=out_md5, output_sha256=out_sha)
    finally:
        if prev_plans is None:
            os.environ.pop("DANPUNG_NATIVE_PLANS", None)
        else:
            os.environ["DANPUNG_NATIVE_PLANS"] = prev_plans
    assembled = out_dir / "assembled-profile"
    shutil.copytree(fast_dir / "patches", assembled / "patches")
    assembled_profile = assembled / "profile.json"
    write_json(assembled_profile, profile040)
    usb_dir = out_dir / "usb"
    cmd = [
        sys.executable, "-X", "utf8", "-I", "-B", ROOT / "tools/package_usb.py",
        "--neev040-fast-test", "--mode", "fast",
        "--d-native-dir", d_native_dir,
        "--profile", assembled_profile,
        "--neev040-stock-dir", stock040,
        "--fast-deltas-dir", fast_dir,
        "--output", usb_dir,
    ]
    if verification_only:
        cmd.append("--verification-only")
    if linux_verify:
        cmd.append("--linux-verify")
    for member, path in sorted(binary_overrides.items()):
        cmd.extend(["--override-binary", f"{member}={path}"])
    for previous in expect_same_patch_tools:
        cmd.extend(["--expect-same-patch-tools", previous])
    env = tools.env_with_libs(extra_path=tools.mksh.parent if tools.mksh else None)
    env["DANPUNG_NATIVE_PLANS"] = str(plans)
    run_cmd(cmd, log_path=out_dir / "package_usb.log", env=env)
    suffix = "Verification" if verification_only else "Install"
    fast_zip = usb_dir / f"Danpung_{fmt.VERSION}_NEEV_V040_Fast_{suffix}.zip"
    native_results = _verify_installed_native(
        tools, fast_zip,
        [("neev040", stock040, profile040)],
        stages_dir, out_dir / "installed-native-neev040-fast",
        reference_stock=stock_dir,
        allow_static_native=allow_static_native,
    )
    return {
        "pass": True,
        "mode": "neev040-fast-test-install-zip",
        "neev040_fast_test": True,
        "host_os": "windows-native" if sys.platform == "win32" else "linux",
        "qemu_arm_verified": not allow_static_native,
        "fast_deltas": fast_deltas,
        "native_results": native_results,
        "install_zip": str(fast_zip),
        "install_zip_sha256": sha256_file(fast_zip),
    }


def _run_package_neev_fast_test(tools, stock_dir, stock040, out_dir, binary_overrides, verification_only,
                                 d_native_dir, expect_same_patch_tools=(), *, strict_pins=False, linux_verify=False):
    stages_dir = out_dir.parent
    allow_static_native = (sys.platform == "win32") and not linux_verify
    profile = fmt.verification_profile(read_json(PROFILE_DIR / "profile.json"),
                                       linux_verify=linux_verify, strict=strict_pins)
    profile040 = fmt.verification_profile(package_usb.v040_profile(), linux_verify=linux_verify, strict=strict_pins)
    profile["reference"] = False
    fast_dir = stages_dir / "fast-deltas"
    fast_deltas = _build_neev_fast_deltas(tools, stock_dir, stock040, stages_dir, fast_dir)
    dex_rows = {(r["key"], r["stock_md5"]): r for r in read_json(fast_dir / "fast-deltas-manifest.json")["rows"]}
    if strict_pins:
        v040_pins = ROOT / "profiles" / package_usb.V040_ID / "porter-pins.json"
        require((stages_dir / "neev040-port/porter-pins.json").read_bytes() == v040_pins.read_bytes(),
                "strict mode: rebuilt V040 porter fingerprints differ from committed pins")
        for firmware in (profile, profile040):
            for row in firmware["patches"]:
                if row["kind"] == "odex":
                    fresh = dex_rows[row["key"], row["stock_md5"]]
                    for field in ("out_md5", "output_sha256", "delta_sha256"):
                        require(row[field] == fresh[field], f"strict mode: {row['stock_rel']} {field} mismatch")
    assembled = out_dir / "assembled-profile"
    for row in profile["patches"]:
        name = row["key"]
        if row["kind"] == "odex":
            fresh = dex_rows[name, row["stock_md5"]]
            require(row["stock_md5"] == fresh["stock_md5"], f"{name}: NEEV stock MD5 mismatch")
            for field in ("out_md5", "output_sha256", "delta_sha256", "pkg_delta"):
                row[field] = fresh[field]
        elif row["index"] in fmt.NATIVE_TARGETS:
            if allow_static_native:
                out_md5, out_sha = _verify_native_target_static(
                    row, stock_dir, stock_dir, stages_dir, strict_pins=strict_pins,
                )
            else:
                if name in SOURCE_STAGES:
                    output = (stages_dir / SOURCE_STAGES[name] / name).read_bytes()
                else:
                    output = package_usb.native_feature_output(row["native_recipe"], (stock_dir / row["stock_rel"]).read_bytes())
                out_md5, out_sha = md5_bytes(output), sha256_bytes(output)
                if strict_pins:
                    require(row["out_md5"] == out_md5 and row["output_sha256"] == out_sha,
                            f"strict mode: {name} output mismatch")
            row.update(out_md5=out_md5, output_sha256=out_sha)
    shutil.copytree(fast_dir / "patches", assembled / "patches")
    assembled_profile = assembled / "profile.json"
    write_json(assembled_profile, profile)
    usb_dir = out_dir / "usb"
    cmd = [sys.executable, "-I", "-B", ROOT / "tools/package_usb.py", "--neev-fast-test", "--mode", "fast",
           "--d-native-dir", d_native_dir,
           "--profile", assembled_profile, "--stock", stock_dir, "--neev040-stock-dir", stock040, "--fast-deltas-dir", fast_dir, "--output", usb_dir]
    if verification_only:
        cmd.append("--verification-only")
    if linux_verify:
        cmd.append("--linux-verify")
    for member, path in sorted(binary_overrides.items()):
        cmd.extend(["--override-binary", f"{member}={path}"])
    for previous in expect_same_patch_tools:
        cmd.extend(["--expect-same-patch-tools", previous])
    run_cmd(cmd, log_path=out_dir / "package_usb.log",
            env=tools.env_with_libs(extra_path=tools.mksh.parent if tools.mksh else None))
    suffix = "Verification" if verification_only else "Install"
    fast_zip = usb_dir / f"Danpung_{fmt.VERSION}_NEEV_Fast_{suffix}.zip"
    safe_zip = usb_dir / fmt.SAFEMODE_NAME
    native_results = _verify_installed_native(tools, fast_zip, [("neev", stock_dir, profile),
                                              ("neev040", stock040, profile040)],
                                              stages_dir, out_dir / "installed-native-neev-fast",
                                              allow_static_native=allow_static_native)
    return {
        "pass": True, "mode": "neev-fast-test-install-zip", "neev_fast_test": True,
        "host_os": "windows-native" if sys.platform == "win32" else "linux",
        "qemu_arm_verified": not allow_static_native,
        "fast_deltas": fast_deltas, "native_results": native_results,
        "install_zip": str(fast_zip), "install_zip_sha256": sha256_file(fast_zip),
        "safemode_zip": str(safe_zip), "safemode_zip_sha256": sha256_file(safe_zip),
    }


def _run_package_neev_ax1_fast_test(
    tools, stock_dir, stock040, ax1_stock_dir, ax1040_stock_dir, out_dir, binary_overrides, verification_only,
    d_native_dir, expect_same_patch_tools=(), *, strict_pins=False, linux_verify=False,
):
    stages_dir = out_dir.parent
    allow_static_native = (sys.platform == "win32") and not linux_verify
    def trial(raw):
        return fmt.verification_profile(raw, linux_verify=linux_verify, strict=strict_pins)

    profile = trial(read_json(PROFILE_DIR / "profile.json"))
    profile["reference"] = False
    profile040 = trial(package_usb.v040_profile())
    ax1_prof = trial(package_usb.ax1_profile())
    ax1040_prof = trial(package_usb.v040_profile(fmt.OFFICIAL_PROFILES["ax1040"]))
    fast_dir = stages_dir / "fast-deltas"
    fast_deltas = _build_neev_ax1_fast_deltas(tools, stock_dir, stock040, ax1_stock_dir, ax1040_stock_dir, stages_dir, fast_dir)
    dex_rows = {(r["key"], r["stock_md5"]): r for r in read_json(fast_dir / "fast-deltas-manifest.json")["rows"]}
    if strict_pins:
        v040_pins = ROOT / "profiles" / package_usb.V040_ID / "porter-pins.json"
        require((stages_dir / "neev040-port/porter-pins.json").read_bytes() == v040_pins.read_bytes(),
                "strict mode: rebuilt V040 porter fingerprints differ from committed pins")
        for firmware in (profile, profile040, ax1_prof, ax1040_prof):
            for row in firmware["patches"]:
                if row["kind"] == "odex":
                    fresh = dex_rows[row["key"], row["stock_md5"]]
                    for field in ("out_md5", "output_sha256"):
                        require(row[field] == fresh[field], f"strict mode: {row['stock_rel']} {field} mismatch")
                    if row.get("delta_sha256"):
                        require(row["delta_sha256"] == fresh["delta_sha256"],
                                f"strict mode: {row['stock_rel']} delta_sha256 mismatch")
    assembled = out_dir / "assembled-profile"
    for row in profile["patches"]:
        name = row["key"]
        if row["kind"] == "odex":
            fresh = dex_rows[name, row["stock_md5"]]
            require(row["stock_md5"] == fresh["stock_md5"], f"{name}: NEEV stock MD5 mismatch")
            for field in ("out_md5", "output_sha256", "delta_sha256", "pkg_delta"):
                row[field] = fresh[field]
        elif row["index"] in fmt.NATIVE_TARGETS:
            if allow_static_native:
                out_md5, out_sha = _verify_native_target_static(
                    row, stock_dir, stock_dir, stages_dir, strict_pins=strict_pins,
                )
            else:
                if name in SOURCE_STAGES:
                    output = (stages_dir / SOURCE_STAGES[name] / name).read_bytes()
                else:
                    output = package_usb.native_feature_output(row["native_recipe"], (stock_dir / row["stock_rel"]).read_bytes())
                out_md5, out_sha = md5_bytes(output), sha256_bytes(output)
                if strict_pins:
                    require(row["out_md5"] == out_md5 and row["output_sha256"] == out_sha,
                            f"strict mode: {name} output mismatch")
            row.update(out_md5=out_md5, output_sha256=out_sha)
    shutil.copytree(fast_dir / "patches", assembled / "patches")
    assembled_profile = assembled / "profile.json"
    write_json(assembled_profile, profile)
    usb_dir = out_dir / "usb"
    cmd = [
        sys.executable, "-I", "-B", ROOT / "tools/package_usb.py",
        "--neev-ax1-fast-test", "--mode", "fast",
        "--d-native-dir", d_native_dir,
        "--profile", assembled_profile,
        "--stock", stock_dir,
        "--neev040-stock-dir", stock040,
        "--ax1-stock-dir", ax1_stock_dir,
        "--ax1040-stock-dir", ax1040_stock_dir,
        "--fast-deltas-dir", fast_dir,
        "--output", usb_dir,
    ]
    if verification_only:
        cmd.append("--verification-only")
    if linux_verify:
        cmd.append("--linux-verify")
    for member, path in sorted(binary_overrides.items()):
        cmd.extend(["--override-binary", f"{member}={path}"])
    for previous in expect_same_patch_tools:
        cmd.extend(["--expect-same-patch-tools", previous])
    plans = stages_dir / "source-plans"
    for name, stage in SOURCE_STAGES.items():
        feature = next(fid for filename, fid in fmt.NATIVE_TARGETS.values() if filename == name)
        shutil.copytree(stages_dir / stage / "plan", plans / feature)
    env = tools.env_with_libs(extra_path=tools.mksh.parent if tools.mksh else None)
    env["DANPUNG_NATIVE_PLANS"] = str(plans)
    run_cmd(cmd, log_path=out_dir / "package_usb.log", env=env)
    suffix = "Verification" if verification_only else "Install"
    fast_zip = usb_dir / f"Danpung_{fmt.VERSION}_NEEV_AX1_Fast_{suffix}.zip"
    native_results = _verify_installed_native(
        tools, fast_zip,
        [("neev", stock_dir, profile),
         ("neev040", stock040, profile040),
         ("ax1", ax1_stock_dir, ax1_prof),
         ("ax1040", ax1040_stock_dir, ax1040_prof)],
        stages_dir, out_dir / "installed-native-neev-ax1-fast",
        allow_static_native=allow_static_native,
    )
    return {
        "pass": True, "mode": "neev-ax1-fast-test-install-zip", "neev_ax1_fast_test": True,
        "host_os": "windows-native" if sys.platform == "win32" else "linux",
        "qemu_arm_verified": not allow_static_native,
        "fast_deltas": fast_deltas, "native_results": native_results,
        "install_zip": str(fast_zip), "install_zip_sha256": sha256_file(fast_zip),
    }


def verify_candidate_archives(tools, candidate_dir, native_inputs, out_dir, porter_pack_dir, v040_dir,
                              *, official_fast_only=False, universal_test=False, with_fast_test=False,
                              native_test=False, native_release=False):
    """Restore existing ZIPs without rebuilding them. Only success qualifies the package stage."""
    require(official_fast_only or v040_dir is not None, "Universal requires both firmware packs")
    require(sum(map(bool, (official_fast_only, universal_test, native_test, native_release))) <= 1,
            "conflicting candidate variants")
    require(not with_fast_test or universal_test, "Fast trial requires a Universal trial")
    native = native_test or native_release
    variants = (("native",) if native else ("universal",) if universal_test and not with_fast_test else
                ("fast",) if official_fast_only else ("universal", "fast"))
    safe_zip = candidate_dir / fmt.SAFEMODE_NAME
    require(safe_zip.is_file(), "package_usb did not emit SafeMode")
    install_zips = {}
    native_results = {}
    from verify_universal_pre import verify_selection
    preinstall = {}
    for variant in variants:
        tag = variant.capitalize() + ("_Test" if universal_test or native_test else "")
        archive = candidate_dir / f"Danpung_{fmt.VERSION}_{tag}_Verification.zip"
        require(archive.is_file(), f"package_usb did not emit {variant} candidate")
        native_results[variant] = _verify_installed_native(
            tools, archive, native_inputs, out_dir.parent, out_dir / ("installed-native-" + variant),
            served_dex=porter_pack_dir.parent if variant == "fast" else None,
        )
        preinstall[variant] = verify_selection(
            archive, native_inputs, porter_pack_dir, v040_dir, out_dir / f"{variant}-preinstall",
            fast=variant == "fast", native=native,
        )
        if native:
            outer = fmt.read_zip(archive.read_bytes())
            receipt = json.loads(outer["BUILD_RECEIPT.json"])
            require(fmt.native_receipt(receipt) and fmt.native_test_receipt(receipt) == native_test,
                    "Native candidate tier mismatch")
            content = fmt.read_zip(outer["packages/danpung.zip"])
            parity = native_dex.compare(content, native_inputs, porter_pack_dir.parent,
                                        out_dir / "dex-compare", package_usb.template_engine().find_qemu(None))
            require(parity["java_matches"] == len(fmt.OFFICIAL_PROFILES) * len(fmt.PORTER_APPS), "missing native DEX comparison")
        install_zips[variant] = {"path": str(archive), "sha256": sha256_file(archive)}
    if len(variants) == 2:
        require(native_results["universal"] == native_results["fast"], "Fast/Universal native mismatch")
        require(preinstall["universal"]["dcore_sha256"] == preinstall["fast"]["dcore_sha256"],
                "Fast/Universal DCore mismatch")
        for model, _, _ in native_inputs:
            configs = [read_json(out_dir / ("installed-native-" + v) / f"{model}-cfg-receipt.json")
                       for v in variants]
            require(configs[0] == configs[1], f"Fast/Universal configuration mismatch for {model}")
    primary = variants[0]
    return {
        "pass": True,
        **({"dex_comparison": parity} if native else {}),
        "mode": ("native-release-install-zip" if native_release else "native-test-install-zip" if native_test else
                 "paired-test-install-zips" if with_fast_test else "universal-test-install-zip" if universal_test else
                 "official-fast-install-zip" if official_fast_only else "dual-fast-universal-install-zips"),
        "porter_pack_dir": str(porter_pack_dir),
        "native_results": native_results[primary],
        "native_results_by_variant": native_results,
        **{f"{variant}_preinstall": preinstall[variant] for variant in variants},
        **({} if len(variants) != 2 else {
            "fast_matches_universal": {key: list(fmt.PORTER_APPS) for key, _, _ in native_inputs},
        }),
        "install_zips": install_zips,
        "install_zip": install_zips[primary]["path"],
        "install_zip_sha256": install_zips[primary]["sha256"],
        "safemode_zip": str(safe_zip),
        "safemode_zip_sha256": sha256_file(safe_zip),
    }


def _run_package(
    tools: ToolEnv,
    stock_dir: Path,
    additional_stock_dirs: dict[str, Path],
    patches_dir: Path,
    porter_pack_dir: Path,
    porter_receipt: dict,
    out_dir: Path,
    *,
    propagate: bool,
    d_native_dir: Path,
    binary_overrides: dict[str, str],
    export_profile_dir: Path | None,
    verification_only: bool = False,
    official_fast_only: bool = False,
    universal_test: bool = False,
    with_fast_test: bool = False,
    native_test: bool = False,
    native_release: bool = False,
    linux_verify: bool = False,
    expect_same_patch_tools=(),
) -> dict:
    """관리 DEX 검증 델타 7종과 소스 조립 네이티브 5종을 각각 검증한다."""
    # Use the alternate pin only for a local QEMU verification set. The strict and
    # release paths require their original committed fingerprints.
    trial = propagate and verification_only and linux_verify
    require(not with_fast_test or universal_test, "Fast trial requires a Universal trial")
    full_trial = universal_test or native_test
    native = native_test or native_release
    include_fast = not (full_trial or native_release) or with_fast_test
    if full_trial or native_release:
        require(sum(map(bool, (universal_test, native_test, native_release))) == 1, "select one DEX porter")
        require(not (propagate or export_profile_dir or official_fast_only or binary_overrides),
                "two-generation package requires strict profiles and signed components")
    if native_release:
        require(sys.platform == "linux" and not verification_only, "Native release requires Linux and strict CP")
    ref_profile = fmt.verification_profile(read_json(PROFILE_DIR / "profile.json"),
                                          linux_verify=trial, strict=not propagate)
    public_patches = PROFILE_DIR / "patches"
    require(porter_pack_dir.is_dir(), f"package: missing porter-fp pack directory: {porter_pack_dir}")
    for model in fmt.OFFICIAL_PROFILES:
        veh_key = f"verify_{model}"
        vrec = porter_receipt.get(veh_key)
        require(
            isinstance(vrec, dict)
            and vrec.get("pass") is True
            and set(vrec.get("apps", {})) == set(fmt.PORTER_APPS)
            and set(vrec.get("dalvik_verify", {})) == set(fmt.PORTER_APPS)
            and all(r["pass"] is True and r["violations"] == 0 for r in vrec["dalvik_verify"].values()),
            f"package: missing or incomplete {veh_key} verification receipt",
        )
    porter_pins_built = Path(porter_receipt["porter_pins_path"])
    require(porter_pins_built.is_file(), f"package: missing generated porter-pins.json: {porter_pins_built}")
    committed_porter_pins = PROFILE_DIR / "porter-pins.json"
    require(committed_porter_pins.is_file(), f"missing committed {committed_porter_pins}")
    from cp_history_check import backend_digest
    c_pins = read_json(committed_porter_pins)
    same_porter = (
        porter_receipt.get("pack_sha256") == c_pins.get("pack_sha256")
        and c_pins.get("backend_sources_sha256") == backend_digest()
    )
    if not official_fast_only:
        v040_dir = Path(porter_receipt["v040_pack_dir"])
        v040_pins_file = Path(porter_receipt["v040_porter_pins_path"])
        v040_pins = read_json(v040_pins_file)
        require(v040_pins["pack_sha256"] == porter_receipt["v040_pack_sha256"]
                and v040_pins["backend_sources_sha256"] == backend_digest(),
                "V040 rebuilt firmware pack digest mismatch")
        committed_v040_pins = ROOT / "profiles" / package_usb.V040_ID / "porter-pins.json"
        same_porter = same_porter and committed_v040_pins.read_bytes() == v040_pins_file.read_bytes()

    if full_trial:
        # The packager additionally checks each generated pin against the frozen
        # document and the live backend before it can produce even a candidate.
        require(porter_receipt["pack_sha256"] == c_pins["pack_sha256"]
                and v040_pins["pack_sha256"] == read_json(committed_v040_pins)["pack_sha256"],
                "Universal trial firmware packs differ from reference")
    elif not propagate:
        require(
            same_porter,
            f"strict mode: rebuilt porter pack_sha256 {porter_receipt.get('pack_sha256')} != committed {c_pins.get('pack_sha256')}",
        )

    # The seven DEX deltas are host-side reproducibility checks. The package carries fingerprint packs.
    comparisons = []
    diffs = []
    for name in REBUILT_DELTAS:
        fresh_p = patches_dir / name
        committed_p = public_patches / name
        require(fresh_p.is_file(), f"package: missing rebuilt delta {name}")
        require(committed_p.is_file(), f"package: missing committed delta {committed_p}")
        f_sha = sha256_file(fresh_p)
        c_sha = sha256_file(committed_p)
        same = f_sha == c_sha
        comparisons.append({"delta": name, "fresh_sha256": f_sha, "committed_sha256": c_sha, "identical": same})
        print(f"  {'OK  ' if same else 'DIFF'} patches/{name}: {f_sha}" + ("" if same else f" (want {c_sha})"), flush=True)
        if not same:
            diffs.append(name)

    if diffs and not propagate:
        raise RuntimeError(f"strict mode: rebuilt deltas differ from committed patches/: {diffs}")

    # Assemble external profile outside ROOT (unified single package including [patch.2] libiap2session.so)
    assembled_dir = out_dir / "assembled-profile"
    assembled_patches = assembled_dir / "patches"
    assembled_patches.mkdir(parents=True)
    profile = json.loads(json.dumps(ref_profile))
    profile["reference"] = False

    for row in profile["patches"]:
        if row["kind"] != "odex":
            continue
        delta_rel = row["pkg_delta"]
        delta_name = Path(delta_rel).name
        src_delta = patches_dir / delta_name
        dst_delta = assembled_patches / delta_name
        shutil.copyfile(src_delta, dst_delta)
        delta_data = dst_delta.read_bytes()
        rebuilt = apply_lpd((stock_dir / row["stock_rel"]).read_bytes(), delta_data)
        row["delta_sha256"] = sha256_bytes(delta_data)
        row["out_md5"] = md5_bytes(rebuilt)
        row["output_sha256"] = sha256_bytes(rebuilt)

    fast_deltas_dir = out_dir.parent / "fast-deltas"
    if include_fast:
        fast_deltas_info = _build_fast_deltas(
            tools, stock_dir, additional_stock_dirs, porter_pack_dir.parent, porter_receipt, fast_deltas_dir,
        )
    if not propagate:
        if include_fast:
            fast_rows = {(row["key"], row["stock_md5"]): row
                         for row in read_json(fast_deltas_dir / "fast-deltas-manifest.json")["rows"]}
        for key, profile_id in fmt.OFFICIAL_PROFILES.items():
            # The two reference profiles pin the direct build. The porter gate compares
            # their normalized code; the other targets pin the served DEX byte-for-byte.
            if key in ("neev", "neev040"):
                continue
            vehicle = read_json(ROOT / "profiles" / profile_id / "profile.json")
            for row in vehicle["patches"]:
                if row["kind"] == "odex":
                    app = row["key"]
                    served = porter_receipt[f"verify_{key}"]["apps"][app]["rebuilt_dex_sha256"]
                    require(row["output_sha256"] == served, f"strict mode: {key}/{app} DEX pin mismatch")
                    if include_fast:
                        actual = fast_rows[app, row["stock_md5"]]
                        require(served == actual["output_sha256"] and row["out_md5"] == actual["out_md5"],
                                f"strict mode: {key}/{app} Fast DEX pin mismatch")

    if not official_fast_only:
        from build_neev040 import fast_reference_rows
        v040_reference = fmt.verification_profile(package_usb.v040_profile(), linux_verify=trial, strict=not propagate)
        reference_rows_path = v040_pins_file.parent / "fast-reference-rows.json"
        if reference_rows_path.is_file():
            reference_rows = read_json(reference_rows_path)
        else:
            reference_rows = fast_reference_rows(tools, additional_stock_dirs["neev040"], v040_pins_file.parent, v040_pins)
        for row in v040_reference["patches"]:
            if row["kind"] == "odex":
                app = row["key"]
                fresh = reference_rows[app]
                require(row["stock_md5"] == fresh["stock_md5"]
                        and fresh["output_sha256"] == v040_pins["reference_dex"][app]["output_sha256"],
                        f"V040 direct reference fingerprint mismatch for {app}")
                for field in ("pkg_delta", "delta_sha256", "out_md5", "output_sha256"):
                    require(propagate or row.get(field) == fresh[field], f"strict mode: V040 {app}/{field} mismatch")
                    row[field] = fresh[field]
        assembled_v040 = assembled_dir / "v040-reference.json"
        write_json(assembled_v040, v040_reference)

    if export_profile_dir is not None:
        exp = export_profile_dir.resolve()
        require(not exp.exists(), f"--export-profile directory already exists: {exp}")
        exp_patches = exp / "patches"
        exp_patches.mkdir(parents=True)
        for p in sorted(assembled_patches.glob("*.lpd")):
            shutil.copyfile(p, exp_patches / p.name)
        shutil.copytree(porter_pack_dir, exp / "porter")
        shutil.copytree(fast_deltas_dir, exp / "fast-deltas")
        export_profile = json.loads(json.dumps(ref_profile))
        export_profile["reference"] = ref_profile.get("reference", True)
        for exp_row, ref_row, asm_row in zip(export_profile["patches"], ref_profile["patches"], profile["patches"]):
            if exp_row["kind"] != "odex":
                continue
            exp_row["out_md5"] = asm_row["out_md5"]
            exp_row["delta_sha256"] = asm_row["delta_sha256"]
            if "output_sha256" in ref_row:
                exp_row["output_sha256"] = asm_row["output_sha256"]
        exp_profile_path = exp / "profile.json"
        write_json(exp_profile_path, export_profile)
        (exp / "reference.sha256").write_bytes((sha256_file(exp_profile_path) + "\n").encode("ascii"))
        shutil.copyfile(porter_pins_built, exp / "porter-pins.json")
        if not official_fast_only:
            shutil.copytree(v040_dir, exp / "v040/porter")
            shutil.copyfile(v040_pins_file, exp / "v040/porter-pins.json")
            shutil.copyfile(assembled_v040, exp / "v040/profile.json")

    usb_dir = out_dir / "usb"
    env = tools.env_with_libs(extra_path=tools.mksh.parent if tools.mksh else None)
    candidate_dir = usb_dir if verification_only else out_dir / "candidate"

    assembled_profile_path = assembled_dir / "profile.json"
    write_json(assembled_profile_path, profile)

    same_dex_pins = all(
        current["delta_sha256"] == original["delta_sha256"] and current["out_md5"] == original["out_md5"]
        and (not original.get("output_sha256") or current["output_sha256"] == original["output_sha256"])
        for current, original in zip(profile["patches"], ref_profile["patches"]) if current["kind"] == "odex"
    )
    require(propagate or same_dex_pins, "strict mode: DEX result differs from reference profile")
    # Identical inputs must give the USB the same profile identity in either build mode.
    # A changed DEX, fingerprint pack or signed component keeps its own rebuilt identity.
    use_committed_profile = not full_trial and not trial and not diffs and same_dex_pins and same_porter and not binary_overrides
    require(not native_release or use_committed_profile, "Native release requires the committed profile")
    pkg_cmd = [
        sys.executable, "-B", ROOT / "tools/package_usb.py",
        "--profile", (PROFILE_DIR / "profile.json") if use_committed_profile else assembled_profile_path,
        "--stock", stock_dir,
        "--porter-dir", porter_pack_dir,
        "--mode", "native" if native else "universal" if not include_fast else "fast" if official_fast_only else "both",
        "--d-native-dir", d_native_dir,
    ]
    if native:
        native_dir = native_dex.build(
            tools, out_dir / "native-dex",
            {"V039": stock_dir, "V040": additional_stock_dirs["neev040"]},
            {"V039": porter_pack_dir, "V040": v040_dir},
        )
        pkg_cmd += ["--native-release-dir" if native_release else "--native-test-dir", native_dir]
    if universal_test:
        pkg_cmd.append("--universal-test")
    if with_fast_test:
        pkg_cmd.append("--with-fast-test")
    if include_fast:
        pkg_cmd += ["--fast-deltas-dir", fast_deltas_dir]
    if trial:
        pkg_cmd.append("--linux-verify")
    if not official_fast_only:
        pkg_cmd += ["--v040-porter-dir", v040_dir]
        if (propagate or full_trial) and not use_committed_profile:
            pkg_cmd += ["--porter-pins", porter_pins_built, "--v040-porter-pins", v040_pins_file,
                        "--v040-porter-reference", assembled_v040]
    for member, src_path in sorted(binary_overrides.items()):
        pkg_cmd += ["--override-binary", f"{member}={src_path}"]
    for previous in expect_same_patch_tools:
        pkg_cmd += ["--expect-same-patch-tools", previous]
    run_cmd([*pkg_cmd, "--verification-only", "--output", candidate_dir],
            log_path=out_dir / "assemble-candidate.log", env=env)

    native_inputs = [("neev", stock_dir, profile)]
    for model, system in additional_stock_dirs.items():
        target_profile = read_json(ROOT / "profiles" / fmt.OFFICIAL_PROFILES[model] / "profile.json")
        native_inputs.append((model, system, fmt.verification_profile(
            target_profile, linux_verify=trial, strict=not propagate)))
    result = verify_candidate_archives(
        tools, candidate_dir, native_inputs, out_dir, porter_pack_dir,
        None if official_fast_only else v040_dir, official_fast_only=official_fast_only,
        universal_test=universal_test,
        with_fast_test=with_fast_test,
        native_test=native_test, native_release=native_release,
    )
    result.update({
        "comparisons": comparisons,
        "diffs": diffs,
        **({"fast_deltas": fast_deltas_info} if include_fast else {}),
        "profile_source": "reference" if use_committed_profile else "rebuilt",
        "binary_overrides": binary_overrides,
    })
    if verification_only:
        return result

    # Each archive's CP history run reads this chain's DEX and restored native files.
    chain_receipt = out_dir.parent / "chain-receipt.json"
    progress = read_json(chain_receipt)
    # "pass" covers all assembly/restore stages, exactly as for --verification-only.
    # Only Verification.zip paths exist at this point; install paths are set after qualification.
    progress["stages"]["package"] = {**result, "mode": "verified-candidate", "cp_history": "pending"}
    write_json(chain_receipt, progress)
    env.update(DANPUNG_HISTORY_CHAIN_OUT=str(out_dir.parent), DANPUNG_CP_CHAIN_RECEIPT=str(chain_receipt),
               DANPUNG_STOCK_DIR=str(stock_dir))
    # Each strict suite includes bounded integration tests and waits for the shared loopback lock.
    # A 300 s outer compiler timeout cannot accommodate two completed suites.
    run_cmd([*pkg_cmd, "--output", usb_dir], log_path=out_dir / "package_usb.log", env=env, timeout=3600)
    for variant, row in result["install_zips"].items():
        install = usb_dir / Path(row["path"]).name.replace("_Verification.zip", "_Install.zip")
        require(sha256_file(install) == row["sha256"], f"{variant}: validated ZIP bytes changed")
        row["path"] = str(install)
    primary = "native" if native else "fast" if official_fast_only else "universal"
    safe_zip = Path(result["safemode_zip"])
    result["install_zip"] = result["install_zips"][primary]["path"]
    result["safemode_zip"] = str(usb_dir / safe_zip.name)
    require(sha256_file(usb_dir / safe_zip.name) == result["safemode_zip_sha256"], "SafeMode ZIP bytes changed")
    result["cp_history"] = "passed"
    return result


def _stage_deps(stage: str, *, neev040_fast_test: bool, neev_fast_test: bool, neev_ax1_fast_test: bool) -> tuple[str, ...]:
    if stage == "neev040-port":
        return ("dalvik-verify",)
    if stage in ("ax1-port", "ax1040-port"):
        return ("dalvik-verify", "neev040-port")
    out: list[str] = []
    for dep in DEPENDS.get(stage, ()):
        if dep == "porter-fp":
            if neev040_fast_test or neev_fast_test:
                out.append("neev040-port")
            elif neev_ax1_fast_test:
                out.extend(("neev040-port", "ax1-port", "ax1040-port"))
            else:
                out.append(dep)
        else:
            out.append(dep)
    return tuple(out)


def main() -> None:
    argv = sys.argv[1:]
    wsl_distro = "Ubuntu"
    if "--wsl-distro" in argv:
        idx = argv.index("--wsl-distro")
        if idx + 1 < len(argv):
            wsl_distro = argv[idx + 1]
    if sys.platform == "win32" and "--wsl" in argv:
        reexec_in_wsl(Path(__file__), [x for x in argv if x != "--wsl"], distro=wsl_distro)

    # Support `rebuild.py fetch-tools` cleanly while keeping default invocation simple.
    if argv and argv[0] == "fetch-tools":
        fp = argparse.ArgumentParser(prog="rebuild.py fetch-tools", description="공개 빌드 도구 캐시 다운로드 및 검증")
        fp.add_argument("--cache", type=Path, default=default_cache_dir())
        fp.add_argument("--wsl", action="store_true")
        fp.add_argument("--wsl-distro", default="Ubuntu")
        fa = fp.parse_args(argv[1:])
        fetch_tools(fa.cache, ToolEnv(fa.cache))
        return

    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--private-dir", type=Path,
                   help="비공개 보관소 (기본값은 DANPUNG_PRIVATE 또는 순정·플랜이 있는 인접 보관소)")
    p.add_argument("--ax1040-stock-dir", type=Path, help="AX1 V040 순정 system")
    p.add_argument("--ceev040-stock-dir", type=Path, help="아이오닉 6 CEEV V040 순정 system")
    p.add_argument("--cvev040-stock-dir", type=Path, help="기아 EV6 CVEV V040 순정 system")
    p.add_argument("--nx4040-stock-dir", type=Path, help="NX4 V040 순정 system")
    p.add_argument("--neev040-stock-dir", type=Path, help="NEEV V040 순정 system")
    p.add_argument("--stock-dir", type=Path,
                   help="순정 system 디렉터리 직접 지정 (기본: <private-dir>/stock/hyundai/neev/kor/260902/system)")
    p.add_argument("--ax1-stock-dir", type=Path,
                   help="캐스퍼(AX1) 순정 system 디렉터리 (기본: 존재 시 <private-dir>/stock/hyundai/ax1/kor/260902/system)")
    p.add_argument("--ceev-stock-dir", type=Path, help="아이오닉 6 CEEV V039 차량 수집 system 디렉터리")
    p.add_argument("--nx4-stock-dir", type=Path, help="투싼 하이브리드 NX4 V039 순정 system 디렉터리")
    p.add_argument("--key-dir", type=Path,
                   help="Manager 서명 키 디렉터리 (기본: <private-dir>/keys/danpung-control)")
    p.add_argument("--d-native-dir", type=Path,
                   help="사전 빌드된 D-native 산출물 디렉터리 (지정 시 build-d-native.py 재실행 생략, 배포 핀 대조 유지)")
    p.add_argument("--out", type=Path, required=True, help="새 빌드 출력 디렉터리 (공개·비공개 저장소 외부)")
    p.add_argument("--stages", default="all", help="실행할 스테이지 목록 (all 또는 쉼표 구분: " + ",".join(STAGES) + ")")
    pin_mode = p.add_mutually_exclusive_group()
    pin_mode.add_argument("--propagate", action="store_true",
                   help="수정한 소스의 변경을 중간 핀 충돌 없이 하위 스테이지와 패키징으로 전파")
    pin_mode.add_argument("--strict-neev-pins", action="store_true",
                   help="NEEV Fast 출고 시 전파를 끄고 V039·V040 커밋 지문까지 대조")
    p.add_argument("--export-profile", type=Path,
                   help="리빌드한 관리 DEX 검증 델타 7개·porter 팩·profile.json을 새 디렉터리로 내보냄")
    test_mode = p.add_mutually_exclusive_group()
    test_mode.add_argument("--native-test", action="store_true",
                           help="순정 ODEX를 ARM 포터로 직접 변환하고 Java와 등록된 모든 조합을 대조한 Native 시험본(S2) 생성")
    test_mode.add_argument("--native-release", action="store_true",
                           help="등록된 모든 순정 조합에서 ARM·Java 출력와 엄격 CP를 검증한 Native 정식 설치본 생성 (새 설치 시 CarPlay 공조·테마 켜짐)")
    p.add_argument("--with-fast-test", action="store_true",
                   help="--universal-test의 전체 순정 입력과 같은 조합의 Fast 시험본도 검증해 함께 생성")
    test_mode.add_argument("--universal-test", action="store_true",
                           help="V039·V040 전체 지문 팩과 등록 차종을 검증하고 Universal 실차 시험본(S2) 생성")
    test_mode.add_argument("--official-fast-only", action="store_true",
                           help="공식 Fast 7프로필을 독립 빌드·검증 (V040 전용 이식, 설치 ZIP은 누적 회귀 필수)")
    test_mode.add_argument("--neev040-fast-test", action="store_true",
                           help="NEEV V040 단일 4선택자·7델타 Fast 패키지 (V039 기준 입력 필요, V040 7/7 Dalvik, 네이티브 5종은 Windows 정적 검사 또는 Linux QEMU)")
    test_mode.add_argument("--neev-fast-test", action="store_true",
                           help="실차 시험용 NEEV V039/V040 14-델타 Fast 설치 패키지만 고속 빌드 (porter-fp·타 차종·커밋 핀 생략, Dalvik·네이티브 검증 유지)")
    test_mode.add_argument("--neev-ax1-fast-test", action="store_true",
                           help="실차 시험용 NEEV·AX1 V039/V040 28-델타 Fast 설치 패키지만 고속 빌드 (NX4·CEEV·Universal porter 팩·공식 출고 원장 생략)")
    p.add_argument("--verification-only", action="store_true", help="출고 전 등록 프로필 복원 검사용 ZIP 생성")
    p.add_argument("--expect-same-patch-tools", action="append", type=Path, default=[], metavar="PREVIOUS_INSTALL_ZIP",
                   help="런타임 단독 재빌드: 이전 설치 ZIP과 패치 실행기·V2 표·델타·[patch.N]이 같음을 강제(chain_key 불변)")
    p.add_argument("--cache", type=Path, default=default_cache_dir(),
                   help="공개 도구 캐시 디렉터리 (기본: ~/.cache/danpung)")
    p.add_argument("--java", default=None)
    p.add_argument("--android-jar", type=Path, default=None)
    p.add_argument("--r8", type=Path, default=None)
    p.add_argument("--aapt2", type=Path, default=None)
    p.add_argument("--smali-cp", default=None)
    p.add_argument("--zig", type=Path, default=None)
    p.add_argument("--arm-prefix", default=None)
    p.add_argument("--cc1", type=Path, default=None)
    p.add_argument("--mksh", type=Path, default=None)
    p.add_argument("--bsdiff-path", type=Path, default=None)
    p.add_argument("--linux-verify", action="store_true",
                   help="fast-test에서도 qemu-arm-static 런타임 검증 강제 (Windows 네이티브에서는 미지원 시 거부)")
    p.add_argument("--wsl", action="store_true",
                   help="Windows 호스트에서 명시적으로 WSL Ubuntu로 재실행")
    p.add_argument("--wsl-distro", default="Ubuntu")
    a = p.parse_args(argv)
    if a.with_fast_test and not a.universal_test:
        p.error("--with-fast-test는 --universal-test와 함께 사용하세요.")
    if (a.universal_test or a.native_test or a.native_release) and (a.propagate or a.export_profile is not None):
        p.error("--native-release, --native-test, --universal-test는 --propagate 또는 --export-profile과 함께 사용할 수 없습니다.")
    if (a.native_test or a.native_release) and a.stages != "all":
        p.error("--native-test와 --native-release에는 전체 조립과 Java/ARM 대조가 필요합니다.")
    if a.native_release and (sys.platform != "linux" or a.verification_only):
        p.error("--native-release에는 Linux/WSL과 엄격 CP 회귀가 필요합니다. --verification-only와 함께 사용할 수 없습니다.")
    is_fast_test = a.neev040_fast_test or a.neev_fast_test or a.neev_ax1_fast_test
    windows_native = sys.platform == "win32"
    fast_test_flag = (
        "--neev040-fast-test" if a.neev040_fast_test
        else "--neev-ax1-fast-test" if a.neev_ax1_fast_test
        else "--neev-fast-test"
    )
    if is_fast_test and a.export_profile is not None:
        p.error(f"{fast_test_flag}와 --export-profile은 함께 사용할 수 없습니다.")
    if a.strict_neev_pins and not is_fast_test:
        p.error("--strict-neev-pins에는 --neev040-fast-test, --neev-fast-test 또는 --neev-ax1-fast-test가 필요합니다.")
    if windows_native and a.linux_verify:
        raise RuntimeError(
            "--linux-verify는 qemu-arm-static이 있는 Linux/WSL 호스트에서만 실행할 수 있습니다 "
            "(--wsl 옵션을 사용하거나 WSL Ubuntu에서 실행하세요)."
        )
    effective_propagate = a.propagate or (is_fast_test and not a.strict_neev_pins)

    private_dir = a.private_dir or find_private_vault()
    if private_dir is None:
        p.error("--private-dir 또는 DANPUNG_PRIVATE로 비공개 보관소를 지정하세요.")
    private_dir = private_dir.resolve()
    os.environ.setdefault("DANPUNG_NATIVE_PLANS", str(private_dir / "withheld/096r1-native-source-plans"))
    stock_dir = (a.stock_dir or (private_dir / "stock" / PROFILE_ID / "system")).resolve()
    if a.neev040_fast_test or a.neev_fast_test:
        other_targets = ()
    elif a.neev_ax1_fast_test:
        other_targets = ("ax1", "ax1040")
    else:
        other_targets = [key for key in fmt.OFFICIAL_PROFILES if key != "neev"]
    additional_stock_dirs = {
        key: (getattr(a, key + "_stock_dir") or private_dir / "stock" / fmt.OFFICIAL_PROFILES[key] / "system").resolve()
        for key in other_targets
    }
    key_dir = (a.key_dir or (private_dir / "keys/danpung-control")).resolve()
    out = a.out.resolve()

    stock040 = (a.neev040_stock_dir or private_dir / "stock" / package_usb.V040_ID / "system").resolve()
    protected_dirs = [stock040, ROOT.resolve(), private_dir, stock_dir, *additional_stock_dirs.values()]
    if a.d_native_dir is not None:
        protected_dirs.append(a.d_native_dir.resolve())
    for protected in protected_dirs:
        require(out != protected and not out.is_relative_to(protected) and not protected.is_relative_to(out),
                f"--out must be outside {protected}")
    require(not out.exists() or not any(out.iterdir()), f"fresh empty --out directory required: {out}")
    require(stock_dir.is_dir(), f"stock directory not found: {stock_dir}")
    selected = list(STAGES) if a.stages == "all" else [s.strip() for s in a.stages.split(",") if s.strip()]
    if windows_native and not is_fast_test and (
        a.stages == "all" or a.official_fast_only or "package" in selected or "porter-fp" in selected
    ):
        raise RuntimeError(
            "정식 출고 빌드(tier=official-release)는 Windows 네이티브에서 실행할 수 없습니다. "
            "qemu-arm-static·mksh·cp_history_check --strict-all-engines 검증이 필수이므로 "
            "Linux/WSL에서 실행하거나 --wsl 옵션을 사용하세요. "
            "(평소 개발·실차 시험은 --neev040-fast-test / --neev-fast-test / --neev-ax1-fast-test 사용)"
        )
    if is_fast_test and "porter-fp" in selected:
        if a.stages != "all":
            p.error(f"{fast_test_flag}에서는 porter-fp를 실행할 수 없습니다.")
        selected.remove("porter-fp")
    order = list(STAGES)
    if a.neev040_fast_test or a.neev_fast_test:
        order[order.index("porter-fp")] = "neev040-port"
        if a.stages == "all":
            selected.append("neev040-port")
    elif a.neev_ax1_fast_test:
        idx = order.index("porter-fp")
        order[idx:idx + 1] = ["neev040-port", "ax1-port", "ax1040-port"]
        if a.stages == "all":
            selected.extend(["neev040-port", "ax1-port", "ax1040-port"])
    unknown = set(selected) - set(order)
    require(not unknown, "unknown stage(s): " + ", ".join(sorted(unknown)))
    # Automatically include transitive dependencies in canonical order
    expanded = set(selected)
    changed_dep = True
    while changed_dep:
        changed_dep = False
        for s in list(expanded):
            if s == "neev040-port":
                deps = ("dalvik-verify",)
            elif s in ("ax1-port", "ax1040-port"):
                deps = ("dalvik-verify", "neev040-port")
            else:
                deps = DEPENDS.get(s, ())
            for dep in deps:
                if dep == "porter-fp":
                    if a.neev040_fast_test or a.neev_fast_test:
                        mapped = ("neev040-port",)
                    elif a.neev_ax1_fast_test:
                        mapped = ("neev040-port", "ax1-port", "ax1040-port")
                    else:
                        mapped = (dep,)
                else:
                    mapped = (dep,)
                for target_dep in mapped:
                    if target_dep not in expanded:
                        expanded.add(target_dep)
                        changed_dep = True
    run_order = [s for s in order if s in expanded]

    tools = ToolEnv(
        a.cache,
        java=a.java, android_jar=a.android_jar, r8_jar=a.r8, aapt2_jar=a.aapt2,
        smali_cp=a.smali_cp, zig=a.zig, arm_prefix=a.arm_prefix, cc1=a.cc1,
        mksh=a.mksh, bsdiff_path=a.bsdiff_path,
    )

    out.mkdir(parents=True, exist_ok=True)
    if windows_native:
        ensure_case_sensitive_dir(out)
    patches_dir = out / "patches"
    patches_dir.mkdir(parents=True, exist_ok=True)

    print("== check-stock: verifying 22 V039 stock files (NEEV)", flush=True)
    ref_profile = read_json(PROFILE_DIR / "profile.json")
    if is_fast_test:
        with ThreadPoolExecutor(max_workers=2) as pre_pool:
            f_v39 = pre_pool.submit(vp.check_stock, ref_profile, stock_dir)
            f_v40 = pre_pool.submit(package_usb.check_v040_inputs, stock040)
            f_v39.result()
            f_v40.result()
    else:
        vp.check_stock(ref_profile, stock_dir)
    if "porter-fp" in run_order or "ax1-port" in run_order or "ax1040-port" in run_order or "package" in run_order:
        for model, system in additional_stock_dirs.items():
            require(system.is_dir(), f"stock directory required for {model.upper()} (--{model}-stock-dir): {system}")
            profile_id = fmt.OFFICIAL_PROFILES[model]
            print(f"== check-stock: verifying 22 stock files ({profile_id})", flush=True)
            if model.endswith("040"):
                package_usb.check_v040_inputs(system, profile_id)
            vp.check_stock(read_json(ROOT / "profiles" / profile_id / "profile.json"), system)

    print("== restore-bases: five managed bases and the source-built native AA receiver", flush=True)
    bases = restore_bases(stock_dir, out / "bases", assembler=tools.arm_tool("as") if tools.arm_bin_dir else None)

    receipt: dict = {
        "schema": 1,
        "tool": "toolchain/chain/rebuild.py",
        "commit": checkout_commit(),
        "profile_id": PROFILE_ID,
        "host_os": "windows-native" if windows_native else "linux",
        "qemu_arm_verified": not (windows_native and is_fast_test and not a.linux_verify),
        "propagate": effective_propagate,
        "official_fast_only": a.official_fast_only,
        **({"universal_test": True} if a.universal_test else {}),
        **({"native_test": True} if a.native_test else {}),
        **({"native_release": True} if a.native_release else {}),
        **({"with_fast_test": True} if a.with_fast_test else {}),
        **({"neev040_fast_test": True} if a.neev040_fast_test
           else {"neev_fast_test": True} if a.neev_fast_test
           else {"neev_ax1_fast_test": True} if a.neev_ax1_fast_test else {}),
        "tools": tools.summary(),
        "stages": {},
    }
    binary_overrides: dict[str, str] = {}
    t_all = time.monotonic()

    if "dalvik-verify" in run_order:
        existing_d_native = a.d_native_dir or (
            Path(os.environ["DANPUNG_D_NATIVE_DIR"]) if os.environ.get("DANPUNG_D_NATIVE_DIR") else None
        )
        d_native_dir = existing_d_native.resolve() if existing_d_native is not None else out / "d-native"
        if existing_d_native is not None:
            require(d_native_dir.is_dir(), f"D-native 산출물 디렉터리를 찾을 수 없습니다: {d_native_dir}")
            d_native_dir = _verify_d_native_dir(d_native_dir)
        else:
            d_native_cmd = [sys.executable, "-X", "utf8", "-I", "-B", TOOLS_DIR / "build-d-native.py", "--verify",
                            "--fixtures", private_dir / "runtime-fixtures", "--output", d_native_dir]
            if is_fast_test and not a.strict_neev_pins:
                d_native_cmd.append("--fast")
            run_cmd(d_native_cmd, env=tools.env_with_libs(), log_path=out / "d-native.log", timeout=1200)
        jni_elfs = d_native_elfs(d_native_dir)
        jni_specs_by_app = dv.jni_specs_by_app(jni_elfs)

    state_lock = threading.Lock()
    stage_results: dict[str, dict] = {}

    def _execute_stage(stage: str) -> tuple[dict, float]:
        with state_lock:
            print(f"== {stage}", flush=True)
            stages_snapshot = dict(stage_results)
            overrides_snapshot = dict(binary_overrides)
        t0 = time.monotonic()
        if stage == "stubs":
            res = generate_stubs(tools, stock_dir / "framework", bases["HKMC_DiPO"], bases["HKMC_BtSettings"], out / "stubs")
        elif stage == "java-owner":
            res = run_java_owner(tools, out / "stubs", out / "java-owner")
        elif stage == "owner":
            res = run_owner(tools, stock_dir, bases["HKMC_DiPO"], out / "java-owner/smali", out / "owner",
                            propagate=effective_propagate, skip_intermediate_lpd=is_fast_test and effective_propagate)
        elif stage == "java-delete":
            res = run_java_delete(tools, out / "stubs", out / "java-delete")
        elif stage == "delete":
            res = run_delete(tools, stock_dir, bases["HKMC_BtSettings"], out / "java-delete/smali", out / "delete", patches_dir,
                             skip_repeat_check=is_fast_test, skip_intermediate_lpd=is_fast_test and effective_propagate)
        elif stage == "java-lanes":
            res = run_java_lanes(tools, out / "java-lanes")
        elif stage == "lanes":
            # DiPO takes the copy compiled with its owner. Every other
            # consumer takes the independently compiled lanes copy.
            require(sha256_file(out / "java-lanes/compile/smali" / NATIVE_FILES)
                    == sha256_file(out / "java-owner/smali" / NATIVE_FILES),
                    "lanes: different pre-load file helpers in owner and lanes")
            res = run_lanes(
                tools, stock_dir,
                {
                    "HKMC_GPM": bases["HKMC_GPM"],
                    "HKMC_Navi_ExSL": bases["HKMC_Navi_ExSL"],
                    "Iap2ServerApp": bases["Iap2ServerApp"],
                    "HKMC_DiPO": out / "owner/HKMC_DiPO.dex",
                },
                out / "java-lanes/compile/smali",
                out / "lanes",
                patches_dir,
                skip_repeat_check=is_fast_test,
                skip_intermediate_lpd=is_fast_test and effective_propagate,
            )
        elif stage == "usbwifi-existing":
            res = run_usbwifi_existing(tools, stock_dir, out / "lanes/ported", out / "usbwifi-existing", patches_dir,
                                       propagate=effective_propagate, skip_repeat_check=is_fast_test,
                                       skip_intermediate_lpd=is_fast_test and effective_propagate)
        elif stage == "bluetooth":
            res = run_bluetooth(tools, stock_dir, out / "bluetooth", patches_dir, propagate=effective_propagate,
                                skip_intermediate_lpd=is_fast_test and effective_propagate)
        elif stage == "dalvik-verify":
            res = _run_dalvik_verify(stock_dir, out, stages_snapshot, jni_specs_by_app)
        elif stage == "neev040-port":
            from build_neev040 import run_port
            skip_ref040 = (a.neev040_fast_test or a.neev_fast_test) and not a.strict_neev_pins
            res = run_port(tools, stock_dir, stock040, out, out / stage, jni_elfs=jni_elfs,
                           skip_ref040_pack=skip_ref040)
        elif stage == "ax1040-port":
            from build_neev040 import run_port
            res = run_port(tools, stock_dir, additional_stock_dirs["ax1040"], out, out / stage,
                           jni_elfs=jni_elfs, profile_id=fmt.OFFICIAL_PROFILES["ax1040"],
                           ref039_dir=out / "neev040-port/ref039", ref040_dir=out / "neev040-port",
                           skip_ref040_pack=not a.strict_neev_pins)
        elif stage == "ax1-port":
            res = _run_ax1_port(tools, stock_dir, additional_stock_dirs["ax1"], out, stages_snapshot, jni_specs_by_app)
        elif stage == "porter-fp":
            res = run_porter_fp(
                tools, stock_dir, _final_dex_map(out), out / "porter-fp",
                additional_stock_dirs=additional_stock_dirs, verify_dalvik=True,
                edited_methods_by_app=_collect_edited_methods(stages_snapshot),
                jni_specs_by_app=jni_specs_by_app,
            )
        elif stage == "aanav-native":
            res = run_aanav_native(tools, stock_dir, bases["libautoreceiver_infobank.so"], out / "aanav-native", None, propagate=effective_propagate)
        elif stage == "cpcore-native":
            res = run_cpcore_native(tools, stock_dir, out / "cpcore-native", None, propagate=effective_propagate)
            if is_fast_test or (a.propagate and a.verification_only and a.linux_verify):
                profile = fmt.verification_profile(read_json(PROFILE_DIR / "profile.json"),
                                                   linux_verify=a.linux_verify, strict=not effective_propagate)
                core, = (row for row in profile["patches"] if row["index"] == 3)
                require((res["output_md5"], res["output_sha256"]) == (core["out_md5"], core["output_sha256"]),
                        "CarPlay Core 출력 지문 불일치")
        elif stage == "iap2-native":
            res = run_iap2_native(tools, stock_dir, out / "iap2-native", None, propagate=effective_propagate)
        elif stage == "components":
            res = _run_components(tools, out / "components", effective_propagate)
        elif stage == "manager":
            res = _run_manager(tools, key_dir, out / "manager", effective_propagate)
        elif stage == "package" and a.neev040_fast_test:
            res = _run_package_neev040_fast_test(
                tools, stock_dir, stock040, out / "package", overrides_snapshot, a.verification_only,
                d_native_dir, [p.resolve() for p in a.expect_same_patch_tools],
                strict_pins=a.strict_neev_pins, linux_verify=a.linux_verify,
            )
        elif stage == "package" and a.neev_ax1_fast_test:
            res = _run_package_neev_ax1_fast_test(
                tools, stock_dir, stock040, additional_stock_dirs["ax1"], additional_stock_dirs["ax1040"], out / "package",
                overrides_snapshot, a.verification_only, d_native_dir,
                [p.resolve() for p in a.expect_same_patch_tools],
                strict_pins=a.strict_neev_pins, linux_verify=a.linux_verify,
            )
        elif stage == "package" and a.neev_fast_test:
            res = _run_package_neev_fast_test(
                tools, stock_dir, stock040, out / "package", overrides_snapshot, a.verification_only,
                d_native_dir, [p.resolve() for p in a.expect_same_patch_tools],
                strict_pins=a.strict_neev_pins, linux_verify=a.linux_verify,
            )
        elif stage == "package":
            res = _run_package(
                tools, stock_dir, additional_stock_dirs, patches_dir, out / "porter-fp/pack", stages_snapshot["porter-fp"], out / "package",
                propagate=a.propagate,
                d_native_dir=d_native_dir,
                binary_overrides=overrides_snapshot,
                export_profile_dir=a.export_profile,
                verification_only=a.verification_only, official_fast_only=a.official_fast_only, linux_verify=a.linux_verify,
                universal_test=a.universal_test,
                with_fast_test=a.with_fast_test,
                native_test=a.native_test, native_release=a.native_release,
                expect_same_patch_tools=[p.resolve() for p in a.expect_same_patch_tools],
            )
        else:
            raise RuntimeError(f"unhandled stage: {stage}")
        return res, round(time.monotonic() - t0, 1)

    deps_map = {
        s: set(_stage_deps(
            s,
            neev040_fast_test=a.neev040_fast_test,
            neev_fast_test=a.neev_fast_test,
            neev_ax1_fast_test=a.neev_ax1_fast_test,
        )) & set(run_order)
        for s in run_order
    }
    stage_priority = {
        "stubs": 0, "java-owner": 1, "owner": 2, "java-lanes": 3, "lanes": 4,
        "usbwifi-existing": 5, "dalvik-verify": 6, "neev040-port": 7,
        "ax1-port": 8, "ax1040-port": 9, "porter-fp": 10,
        "java-delete": 11, "delete": 12, "bluetooth": 13,
        "aanav-native": 20, "cpcore-native": 21, "iap2-native": 22,
        "components": 23, "manager": 24, "package": 30,
    }
    max_stage_workers = 1 if os.environ.get("DANPUNG_SERIAL_STAGES") == "1" else max(1, min(4, os.cpu_count() or 1))
    pending = set(run_order)
    done_stages: set[str] = set()
    running: dict = {}
    try:
        with ThreadPoolExecutor(max_workers=max_stage_workers) as pool:
            while pending or running:
                ready = sorted(
                    (s for s in run_order if s in pending and deps_map[s] <= done_stages),
                    key=lambda s: (stage_priority.get(s, 50), run_order.index(s)),
                )
                for s in ready:
                    if len(running) >= max_stage_workers:
                        break
                    pending.remove(s)
                    running[pool.submit(_execute_stage, s)] = s
                require(bool(running), f"stage DAG deadlock: pending={sorted(pending)}")
                finished, _ = wait(running.keys(), return_when=FIRST_COMPLETED)
                for fut in finished:
                    stage = running.pop(fut)
                    try:
                        res, elapsed = fut.result()
                    except BaseException:
                        for other in running:
                            other.cancel()
                        raise
                    with state_lock:
                        if stage == "components":
                            binary_overrides.update(res.get("changed_overrides", {}))
                        elif stage == "manager" and res.get("override_apk"):
                            binary_overrides["dp-manager/DanpungManager.apk"] = res["override_apk"]
                        stage_results[stage] = {"seconds": elapsed, **res}
                        receipt["stages"] = {s: stage_results[s] for s in run_order if s in stage_results}
                        write_json(out / "chain-receipt.json", receipt)
                        print(f"== {stage}: pass ({elapsed} s)", flush=True)
                    if stage == "dalvik-verify" and not res["pass"]:
                        failed_apps = [app for app, rep in res["apps"].items() if not rep["pass"]]
                        raise RuntimeError(f"dalvik-verify failed on {', '.join(failed_apps)} (see {out / 'dalvik-verify-receipt.json'})")
                    done_stages.add(stage)
    finally:
        tools.close()

    receipt["total_seconds"] = round(time.monotonic() - t_all, 1)
    receipt_path = out / "chain-receipt.json"
    write_json(receipt_path, receipt)
    print(f"\n완료 ({receipt['total_seconds']} s) — 영수증: {receipt_path} (sha256 {sha256_file(receipt_path)})")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError, KeyError, subprocess.CalledProcessError) as exc:
        sys.exit(f"rebuild: {exc}")
