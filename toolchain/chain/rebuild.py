#!/usr/bin/env python3
"""단풍 클린룸 리빌드 체인 (순정 입력과 공개 소스에서 Native 시험본 또는 정식판 조립).

조립과 시험(toolchain/chain/qualify.py)을 나눈다. Linux에서 --assemble-only를 빼면 둘을 이어서 실행한다.
Windows는 조립까지만 한다. 방식을 지정하지 않으면 --native-test와 같다.
--refresh-pins는 ZIP을 만들지 않고 바뀐 소스의 새 기준 지문만 새 폴더에 쓴다. 그 지문만 커밋한 뒤에는
--refreshed에 갱신의 --out 폴더를 주면 단계를 다시 빌드하지 않고 조립한다.
순정·승인 명세·회귀 입력은 docs/BUILD_HOSTS_KO.md를 참조한다.
"""
from __future__ import annotations

import argparse
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
import configparser
from contextlib import closing
import io
import json
import os
from pathlib import Path
import shlex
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
    REFRESH_HINT,
    ROOT,
    SPECS_DIR,
    TOOLS_DIR,
    ZIG_ARCHIVE_SHA256,
    ZIG_URL,
    ZIG_WIN_URL,
    ToolEnv,
    apply_lpd,
    default_cache_dir,
    ensure_case_sensitive_dir,
    md5_bytes,
    read_json,
    reexec_in_wsl,
    require,
    run_cmd,
    sha256_bytes,
    sha256_file,
    to_wsl_path,
    write_json,
)
from dex_stages import (  # noqa: E402
    NATIVE_FILE_HELPERS,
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
import porter_stage  # noqa: E402
from porter_stage import build_packs  # noqa: E402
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
    "dalvik-verify": ("delete", "lanes", "usbwifi-existing", "bluetooth", "components"),
    "porter-fp": ("dalvik-verify",),
    # 독립 공조 JAR은 dalvik-verify에서 직접 대조한다. manager는 커밋된 파일과의 대조다. ZIP도 커밋된 파일을 담으므로 기다리지 않는다. 하나라도 실패하면
    # handover.json을 쓰지 않아 조립 결과를 넘길 수 없다.
    "package": (
        "delete", "lanes", "usbwifi-existing", "bluetooth",
        "dalvik-verify", "porter-fp",
        "aanav-native", "cpcore-native", "iap2-native",
    ),
}
# 같은 smali를 두 번 조립해 바이트를 비교하는 단계. 비교한 결과는 각 단계가 repeat_assembly에 직접 적는다.
REPEAT_CHECKED = ("delete", "lanes", "usbwifi-existing")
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
        from fetch_tools import VERSION, install_rust, prepare_kitkat
        rust = install_rust(cache / f"rust-{VERSION}", download=True)
        prepare_kitkat(rust.root, rustc=rust.rustc, download=True)
        import test_kit
        for target in (test_kit.LINUX, test_kit.LINUX32):
            test_kit.linux_std(rust.root, True, target)
        print(f"[fetch-tools] Rust {VERSION}, KitKat sysroot와 시험용 Linux 표준 라이브러리 준비 완료 -> {rust.root}", flush=True)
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


def use_pinned_rust(tools: ToolEnv, stock: dict[str, Path] | None) -> None:
    """이 과정과 하위 과정이 캐시의 고정 Rust를 쓰게 한다. stock이 있으면(전체 실행) 빌드 입력을 모두 먼저 확인한다.

    일부 단계만 실행할 때는 고정 Rust가 설치되지 않은 PC에서 지금까지처럼 PATH의 rustc를 쓴다.
    """
    os.environ["DANPUNG_CACHE"] = str(tools.cache)  # 하위 빌더는 이 값으로 Rust 폴더를 정한다.
    from fetch_tools import VERSION, rust_environment, verify_rust
    if stock is not None:
        from rust_toolchain import require_inputs
        require_inputs(tools, stock)
    try:
        rust = verify_rust(tools.cache / f"rust-{VERSION}")
    except FileNotFoundError:
        if stock is not None:
            raise
        return
    env = rust_environment(rust)
    # Windows treats putenv(key, "") as deletion. Rewriting inherited
    # empty variables breaks later Git commands with numbered config entries.
    for key in os.environ.keys() - env.keys():
        del os.environ[key]
    for key, value in env.items():
        if os.environ.get(key) != value:
            os.environ[key] = value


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
    return {"pass": True, "built_sha256": {rel: sha256_file(out_dir / rel) for rel in (
        "dp-manager/DClimateBinder.jar", "dp-manager/DEvBinder.jar", "dp-manager/DTbtBinder.jar", "dp-usbwifi/provider.jar", "dp-manager/pattern.jar")}}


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
        mode = "verified-prebuilt"
        if apk_sha != pinned_sha:
            if not propagate:
                raise RuntimeError(
                    f"manager APK SHA-256 differs from packaging/binary-pins.json "
                    f"(got {apk_sha}, want {pinned_sha}). {REFRESH_HINT}"
                )
            mode = "verified-prebuilt-unpinned"
        return {"pass": True, "mode": mode, "apk_sha256": apk_sha}
    if not propagate:
        raise RuntimeError(f"manager verify failed. {REFRESH_HINT}\n{res.stdout}\n{res.stderr}")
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
        "compared_members_sha256": info["compared_members_sha256"],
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


def _verify_d_native_dir(directory: Path, required_names=None, *, require_pins: bool = True) -> Path:
    """외부/빌드 D-native 디렉터리의 현재 소스·웨이브·핀 출처를 Fail-Closed 검증한다.

    require_pins=False는 배포 핀 대조만 뺀다. 빌드 영수증의 소스·웨이브·제품 지문은 그대로 요구한다.
    """
    bdn = _build_d_native()
    pins = read_json(ROOT / "packaging/binary-pins.json")
    names = tuple(required_names) if required_names is not None else bdn.PRODUCT_NAMES
    try:
        return bdn.verify_d_native_dir(
            directory, pins=pins, required_names=names, repo=ROOT, require_pins=require_pins,
        )
    except ValueError as exc:
        raise RuntimeError(str(exc)) from exc


def _copy_d_native(source: Path, target: Path) -> Path:
    """시험 단계가 체인 폴더만으로 같은 제품을 찾도록 제품과 빌드 영수증을 함께 둔다."""
    bdn = _build_d_native()
    for name in (*bdn.PRODUCT_NAMES, bdn.BUILD_RECEIPT_NAME):
        if name == bdn.BUILD_RECEIPT_NAME and not (source / name).is_file():
            continue
        (target / name).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source / name, target / name)
    return target


def d_native_elfs(directory: Path, libraries=None, *, require_pins: bool = True) -> dict[str, Path]:
    """단일 산출물 세대에서 모든 요청 DSO와 현재 소스·웨이브·배포 핀을 대조한다."""
    names = sorted(set(libraries) if libraries is not None else set().union(*dv.JNI_DSOS_BY_APP.values()))
    if not names:
        return {}
    verified = _verify_d_native_dir(directory, required_names=names, require_pins=require_pins)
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
        climate_binder=out / "components/dp-manager/DClimateBinder.jar",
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


def _verify_installed_native(
    tools,
    install_zip,
    stock_profiles,
    stages_dir,
    work,
):
    """Native ZIP의 ARM 실행기·네이티브 레시피·ELF 헤더를 대조하고 등록된 순정을 ARM 실행기로 복원한다."""
    import aa_pic
    import build_aa_fingerprints
    import build_cp_fingerprints
    require(sys.platform != "win32",
            "qemu-arm-static 런타임 검증은 Linux/WSL 호스트에서만 실행할 수 있습니다.")
    qemu = package_usb.template_engine().find_qemu(None)
    work.mkdir()
    with zipfile.ZipFile(install_zip) as usb, zipfile.ZipFile(io.BytesIO(usb.read("packages/danpung.zip"))) as pkg:
        members = pkg.namelist()
        all_member_bytes = {name: pkg.read(name) for name in members if not name.endswith("/")}
        fmt.validate_nemesis_meta(all_member_bytes["NEMESIS.data"], all_member_bytes)
        require(fmt.DEX_NATIVE_TOOL in all_member_bytes, "package: not a Native install")
        require(not any(name.endswith(".lpd") for name in members), "package: unexpected .lpd member in Native install")
        descriptor = configparser.ConfigParser(interpolation=None)
        descriptor.read_string(all_member_bytes["NEMESIS.data"].decode("utf-8"))
        # Pure-Python ARM ELF32 static header audit for every shipped ARM executable and D-native DSO.
        for exe_name in ("bin/lp-native-porter", "bin/lp-danpung", "bin/DCore", fmt.DEX_NATIVE_TOOL):
            _audit_arm_elf32_static(all_member_bytes[exe_name], exe_name, expected_type=2)
        for lib_name in sorted(n for n in all_member_bytes if n.startswith("files/lib/") and n.endswith(".so")):
            _audit_arm_elf32_static(all_member_bytes[lib_name], lib_name, expected_type=3)
        for name in members:
            # DANPUNG_LP_MANIFEST_V2: both executors authenticate files/lp/manifest-*.txt in their cwd.
            if (name in ("bin/lp-native-porter", "bin/lp-danpung")
                    or name.startswith(("files/native-porter/", "files/lp/"))):
                target = (work / name).resolve()
                require(target.is_relative_to(work.resolve()), "package: invalid package member path")
                if name.endswith("/"):
                    continue
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(all_member_bytes[name])
        executable = work / "bin/lp-native-porter"
        cfg_exe = work / "bin/lp-danpung"
        executable.chmod(0o755)
        cfg_exe.chmod(0o755)
    plans = work / "fresh-source-plans"
    recipes = work / "fresh-recipes"
    reference = next(stock for model, stock, _ in stock_profiles if model == "neev")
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

    # Real ARM executors refuse a one-byte-tampered V2 table (before any output).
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


def check_additional_stock(stock_dirs: dict[str, Path]) -> None:
    for model, system in stock_dirs.items():
        require(system.is_dir(), f"stock directory required for {model.upper()} (--{model}-stock-dir): {system}")
        profile_id = fmt.OFFICIAL_PROFILES[model]
        print(f"== check-stock: verifying 22 stock files ({profile_id})", flush=True)
        if model.endswith("040"):
            package_usb.check_v040_inputs(system, profile_id)
        vp.check_stock(read_json(ROOT / "profiles" / profile_id / "profile.json"), system)


def check_vehicle_receipts(porter_receipt: dict) -> None:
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


def replay_rules(tools: ToolEnv, out: Path, stages: dict, stock_dirs: dict[str, Path], jni_specs_by_app: dict, commit: str) -> dict:
    """규칙 팩을 아홉 순정 조합에서 빌드마다 한 번 실행하고 입력과 결과의 지문을 함께 적는다.

    시험 단계는 다시 실행하지 않고 이 기록을 커밋된 핀, 자기 순정과 넘겨받은 DEX 63개로 대조한다.
    """
    folder, built, began = out / "porter-fp", stages["porter-fp"], time.monotonic()
    print("== 아홉 순정 조합에서 규칙 팩 재실행", flush=True)
    result = porter_stage.verify_packs(
        tools, stock_dirs["neev"], _final_dex_map(out), folder, built,
        additional_stock_dirs={key: path for key, path in stock_dirs.items() if key != "neev"},
        edited_methods_by_app=_collect_edited_methods(stages), jni_specs_by_app=jni_specs_by_app)
    check_vehicle_receipts(result)
    outputs = {}
    for model in fmt.OFFICIAL_PROFILES:
        served = {app: folder / f"verify-{model}/{app}.rebuilt.dex" for app in fmt.PORTER_APPS}
        outputs[model] = {app: sha256_file(path) for app, path in served.items()}
        require(outputs[model] == {app: result["verify_" + model]["apps"][app]["rebuilt_dex_sha256"] for app in served},
                f"{model}: 검증 뒤에 바뀐 DEX")
        for path in (folder / f"verify-{model}").iterdir():  # 넘기는 결과는 DEX뿐이다. 로그와 중간 파일은 남기지 않는다.
            if path not in served.values():
                shutil.rmtree(path) if path.is_dir() else path.unlink()
    (folder / "porter-receipt.json").unlink(missing_ok=True)  # 같은 내용이 체인 영수증의 rule_port에 들어간다.
    print(f"== 아홉 순정 조합: pass ({time.monotonic() - began:.1f} s)", flush=True)
    return {"result": result, "outputs": outputs, "inputs": {
        "packs": {"neev": built["pack_sha256"], "neev040": built["v040_pack_sha256"]},
        "porter_sources": porter_stage.porter_sources_sha256(),
        "stock": {model: porter_stage._vehicle_input_digest(stock_dirs[model]) for model in fmt.OFFICIAL_PROFILES},
        "commit": commit}}


def build_dex_porter(tools: ToolEnv, out: Path, stock_dirs: dict[str, Path]) -> Path:
    """ZIP에 넣을 lp-dex-porter와 규칙. 지문 갱신과 조립이 이 한 번의 결과를 함께 쓴다."""
    work, began = out / "package/native-dex", time.monotonic()
    print("== lp-dex-porter와 규칙 빌드", flush=True)
    package = native_dex.build(tools, work, {"V039": stock_dirs["neev"], "V040": stock_dirs["neev040"]},
                               {"V039": out / "porter-fp/pack", "V040": out / "neev040-port/ref040/pack"})
    shutil.rmtree(work / "cargo", ignore_errors=True)
    print(f"== lp-dex-porter: pass ({time.monotonic() - began:.1f} s)", flush=True)
    return package


def check_vehicle_pins(porter_receipt: dict) -> int:
    """Compare every served DEX with its vehicle profile and return the number of compared DEX files."""
    checked = 0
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
                checked += 1
    return checked


def verify_candidate_archives(tools, candidate_dir, native_inputs, out_dir, porter_pack_dir, v040_dir,
                              *, native_test=False, native_release=False, done=lambda name: None):
    """Restore the existing ZIP without rebuilding it. Only success qualifies the package stage.

    done(name) reports each finished check, so a failed run shows which of the later checks never ran.
    """
    require(native_test != native_release, "Native 정식 또는 시험 후보 중 하나를 지정해야 합니다")
    safe_zip = candidate_dir / fmt.SAFEMODE_NAME
    require(safe_zip.is_file(), "package_usb did not emit SafeMode")
    archive = candidate_dir / f"Danpung_{fmt.VERSION}_Native{'_Test' if native_test else ''}_Verification.zip"
    require(archive.is_file(), "package_usb did not emit the Native candidate")
    from verify_universal_pre import verify_selection
    native_results = _verify_installed_native(
        tools, archive, native_inputs, out_dir.parent, out_dir / "installed-native-native",
    )
    done("native_restore")
    preinstall = verify_selection(
        archive, native_inputs, porter_pack_dir, v040_dir, out_dir / "native-preinstall", native=True,
    )
    done("preinstall")
    outer = fmt.read_zip(archive.read_bytes())
    receipt = json.loads(outer["BUILD_RECEIPT.json"])
    require(fmt.native_receipt(receipt) and fmt.native_test_receipt(receipt) == native_test,
            "Native candidate tier mismatch")
    parity = native_dex.compare(fmt.read_zip(outer["packages/danpung.zip"]), native_inputs, porter_pack_dir.parent,
                                out_dir / "dex-compare", package_usb.template_engine().find_qemu(None))
    require(parity["java_matches"] == len(fmt.OFFICIAL_PROFILES) * len(fmt.PORTER_APPS), "missing native DEX comparison")
    done("dex_comparison")
    digest = sha256_file(archive)
    return {
        "pass": True,
        # The install candidate above was restored by its packaged ARM tools under QEMU.
        "qemu_arm_verified": True,
        "dex_comparison": parity,
        "mode": "native-release-install-zip" if native_release else "native-test-install-zip",
        "porter_pack_dir": str(porter_pack_dir),
        "native_results": native_results,
        "native_results_by_variant": {"native": native_results},
        "native_preinstall": preinstall,
        "install_zips": {"native": {"path": str(archive), "sha256": digest}},
        "install_zip": str(archive),
        "install_zip_sha256": digest,
        "safemode_zip": str(safe_zip),
        "safemode_zip_sha256": sha256_file(safe_zip),
    }


def native_package_command(tools: ToolEnv, chain: Path, stock_dirs: dict[str, Path], *, trial: bool, output: Path) -> list:
    """체인 폴더와 순정만으로 Native 후보를 조립하는 명령. 시험 단계(qualify.py)도 이 명령으로 같은 ZIP을 다시 만든다."""
    package = chain / "package"
    return [
        sys.executable, "-B", ROOT / "tools/package_usb.py",
        # 정식 Native는 커밋된 프로필로만, 시험본은 이번 체인이 만든 프로필과 핀으로 조립한다.
        "--profile", package / "assembled-profile/profile.json" if trial else PROFILE_DIR / "profile.json",
        "--stock", stock_dirs["neev"],
        "--porter-dir", chain / "porter-fp/pack",
        "--mode", "native",
        "--d-native-dir", chain / "d-native",
        "--native-test-dir" if trial else "--native-release-dir", package / "native-dex/package",
        "--v040-porter-dir", chain / "neev040-port/ref040/pack",
        *(("--porter-pins", chain / "porter-fp/porter-pins.json",
           "--v040-porter-pins", chain / "neev040-port/porter-pins.json",
           "--v040-porter-reference", package / "assembled-profile/v040-reference.json") if trial else ()),
        "--verification-only", "--output", output,
    ]


def check_published(packs: dict[str, str]) -> None:
    """배포한 버전에 다른 규칙 팩을 넣지 않는다. 태그가 있으면 {프로필: pack_sha256}이 그 태그의 기록과 같아야 한다."""
    def git(*args):
        return subprocess.run(["git", "-C", str(ROOT), *args], capture_output=True, check=True).stdout

    tag = f"v{fmt.VERSION}"
    if not git("tag", "--list", tag).strip():
        return
    for profile_id, pack in packs.items():
        want = json.loads(git("show", f"{tag}:profiles/{profile_id}/porter-pins.json"))["pack_sha256"]
        require(pack == want, f"{profile_id}: 배포한 {tag}의 규칙 팩과 다릅니다. {pack} / {want}. "
                "packaging/release.json의 버전을 올리세요")


def check_version() -> None:
    """버전만 올리면 바뀌는 지문이 없다. 관리 앱의 파일이 다르면 옛 버전의 앱을 새 버전의 ZIP에 담으므로 거절한다."""
    problems = fmt.version_problems(ROOT)
    require(not problems, "\n  ".join(["조립하기 전에 관리 앱의 버전을 맞춰 커밋하세요.", *problems]))


def check_committed_pins(chain: Path, *, trial: bool) -> dict:
    """다시 만든 두 세대의 규칙 팩과 V040 기준 델타가 커밋된 핀과 같은지 확인하고 V040 프로필을 돌려준다."""
    from cp_history_check import backend_digest
    backend, built = backend_digest(), {}
    for profile_id, name in ((PROFILE_ID, "porter-fp/porter-pins.json"), (package_usb.V040_ID, "neev040-port/porter-pins.json")):
        path = ROOT / "profiles" / profile_id / "porter-pins.json"
        want, fresh = read_json(path), read_json(chain / name)
        require(fresh["pack_sha256"] == want["pack_sha256"], f"다시 만든 규칙 팩이 커밋된 핀과 다릅니다: {path} "
                f"{fresh['pack_sha256']} / {want['pack_sha256']}. {REFRESH_HINT}")
        # 시험본은 이 체크아웃의 소스 지문만 커밋된 핀과 달라도 된다.
        require(fresh == dict(want, backend_sources_sha256=backend) and (trial or (chain / name).read_bytes() == path.read_bytes()),
                f"규칙 팩은 같지만 커밋된 핀이 지금 소스의 것이 아닙니다: {path}. {REFRESH_HINT}")
        built[profile_id] = fresh
    check_published({profile_id: fresh["pack_sha256"] for profile_id, fresh in built.items()})
    profile, rows = package_usb.v040_profile(), read_json(chain / "neev040-port/fast-reference-rows.json")
    for row in (r for r in profile["patches"] if r["kind"] == "odex"):
        fresh, dex = rows[row["key"]], built[package_usb.V040_ID]["reference_dex"][row["key"]]
        require(fresh["output_sha256"] == dex["output_sha256"]
                and all(fresh[field] == row[field] for field in ("stock_md5", "pkg_delta", "delta_sha256", "out_md5", "output_sha256")),
                f"V040 {row['key']}: DEX가 커밋된 프로필과 다릅니다. {REFRESH_HINT}")
    return profile


def _run_package(tools: ToolEnv, stock_dirs: dict[str, Path], patches_dir: Path, porter_receipt: dict, out_dir: Path,
                 *, trial: bool, expect_same_patch_tools=()) -> dict:
    """이번에 만든 DEX와 규칙 팩을 커밋된 기준과 대조하고 Native 후보를 조립한다. 시험은 qualify.py가 맡는다."""
    chain, stock_dir = out_dir.parent, stock_dirs["neev"]
    pack_dir, port040 = chain / "porter-fp/pack", chain / "neev040-port"
    require(pack_dir.is_dir(), f"package: missing porter-fp pack directory: {pack_dir}")
    require((read_json(chain / "porter-fp/porter-pins.json")["pack_sha256"], read_json(port040 / "porter-pins.json")["pack_sha256"])
            == (porter_receipt["pack_sha256"], porter_receipt["v040_pack_sha256"]), "규칙 팩이 porter-fp 단계의 것이 아닙니다")
    profile040 = check_committed_pins(chain, trial=trial)

    # The seven DEX deltas are host-side reproducibility checks. The package carries native rules.
    comparisons = []
    for name in REBUILT_DELTAS:
        fresh_p, committed_p = patches_dir / name, PROFILE_DIR / "patches" / name
        require(fresh_p.is_file(), f"package: missing rebuilt delta {name}")
        require(committed_p.is_file(), f"package: missing committed delta {committed_p}")
        f_sha, c_sha = sha256_file(fresh_p), sha256_file(committed_p)
        same = f_sha == c_sha
        comparisons.append({"delta": name, "fresh_sha256": f_sha, "committed_sha256": c_sha, "identical": same})
        print(f"  {'OK  ' if same else 'DIFF'} patches/{name}: {f_sha}" + ("" if same else f" (want {c_sha})"), flush=True)
    diffs = [row["delta"] for row in comparisons if not row["identical"]]
    require(not diffs, f"다시 만든 델타가 커밋된 patches/와 다릅니다: {diffs}. {REFRESH_HINT}")

    # 시험본은 커밋된 프로필과 구분되는 이 프로필로 조립한다. 지문은 커밋된 값과 같아야 한다.
    assembled_dir = out_dir / "assembled-profile"
    (assembled_dir / "patches").mkdir(parents=True)
    profile = read_json(PROFILE_DIR / "profile.json")
    profile["reference"] = False
    for row in profile["patches"]:
        if row["kind"] != "odex":
            continue
        name = Path(row["pkg_delta"]).name
        delta = (patches_dir / name).read_bytes()
        rebuilt = apply_lpd((stock_dir / row["stock_rel"]).read_bytes(), delta)
        require((row["delta_sha256"], row["out_md5"], row["output_sha256"])
                == (sha256_bytes(delta), md5_bytes(rebuilt), sha256_bytes(rebuilt)),
                f"{row['key']}: DEX가 커밋된 프로필과 다릅니다. {REFRESH_HINT}")
        (assembled_dir / "patches" / name).write_bytes(delta)
    write_json(assembled_dir / "profile.json", profile)

    write_json(assembled_dir / "v040-reference.json", profile040)

    require((out_dir / "native-dex/package" / fmt.DEX_NATIVE_INDEX).is_file(), "package: lp-dex-porter가 없습니다")
    candidate_dir = out_dir / "candidate"
    command = native_package_command(tools, chain, stock_dirs, trial=trial, output=candidate_dir)
    for previous in expect_same_patch_tools:
        command += ["--expect-same-patch-tools", previous]
    run_cmd(command, log_path=out_dir / "assemble-candidate.log",
            env=tools.env_with_libs(extra_path=tools.mksh.parent if tools.mksh else None))
    archive, = candidate_dir.glob("*_Native*_Verification.zip")
    digest = sha256_file(archive)
    return {"pass": True, "qemu_arm_verified": False, "mode": "assembled-candidate",
            "arm_tests": "pending", "cp_history": "pending",
            "comparisons": comparisons, "diffs": diffs, "profile_source": "rebuilt" if trial else "reference",
            "install_zips": {"native": {"path": str(archive), "sha256": digest}},
            "install_zip": str(archive), "install_zip_sha256": digest}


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
                   help="사전 빌드된 D-native 산출물 디렉터리 (지정 시 build-d-native.py 재실행 생략. --refresh-pins와 --propagate가 아니면 배포 핀과 대조)")
    p.add_argument("--out", type=Path, required=True, help="새 빌드 출력 디렉터리 (공개·비공개 저장소 외부)")
    p.add_argument("--stages", default="all", help="실행할 스테이지 목록 (all 또는 쉼표 구분: " + ",".join(STAGES) + ")")
    p.add_argument("--propagate", action="store_true",
                   help="--stages로 고른 단계에서 수정한 소스의 변경을 중간 핀 충돌 없이 다음 단계로 전파")
    mode = p.add_mutually_exclusive_group()
    mode.add_argument("--native-test", action="store_true",
                      help="실차 시험용 Native 시험본(S2) 구성을 조립 (기본값)")
    mode.add_argument("--native-release", action="store_true",
                      help="Native 정식 설치본 구성을 조립 (새 설치 시 CarPlay 공조·테마 켜짐). 시험본과 정식판 모두 시험은 qualify.py가 맡는다")
    mode.add_argument("--refresh-pins", type=Path, metavar="DIR",
                      help="ZIP을 만들지 않고 package 앞까지 실행해 바뀐 소스의 새 기준 지문을 새 폴더 DIR에 쓴다. "
                           "저장소는 고치지 않으며 toolchain/chain/refresh_pins.py apply DIR로 적용한다")
    p.add_argument("--refreshed", type=Path, metavar="DIR",
                   help="--refresh-pins를 실행한 --out 폴더. 그 뒤에 지문만 커밋했을 때 이 폴더의 결과를 대조해 조립한다")
    p.add_argument("--device-tests", type=Path, help="기기 시험 도구 (기본: 보관소의 history/sop/device_tests)")
    p.add_argument("--assemble-only", action="store_true",
                   help="후보(_Verification.zip)와 handover.json까지만 생성. "
                        "시험과 설치 ZIP은 Linux에서 toolchain/chain/qualify.py가 맡는다")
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
    p.add_argument("--wsl", action="store_true",
                   help="Windows 호스트에서 명시적으로 WSL Ubuntu로 재실행")
    p.add_argument("--wsl-distro", default="Ubuntu")
    a = p.parse_args(argv)
    whole, refresh = a.stages == "all", a.refresh_pins is not None
    selected = ([s for s in STAGES if not refresh or s != "package"] if whole
                else [s.strip() for s in a.stages.split(",") if s.strip()])
    if not whole and (a.native_test or a.native_release or refresh or a.assemble_only):
        p.error("--native-test, --native-release, --refresh-pins와 --assemble-only는 --stages와 함께 사용할 수 없습니다.")
    if not whole and "package" in selected:
        p.error("package는 전체 조립에서만 실행합니다. --stages를 빼고 실행하세요.")
    if whole and a.propagate:
        p.error("--propagate는 --stages로 고른 단계에만 사용합니다. 바뀐 지문은 --refresh-pins로 받으세요.")
    if refresh and a.assemble_only:
        p.error("--refresh-pins는 ZIP을 만들지 않으므로 --assemble-only와 함께 사용할 수 없습니다.")
    native = whole and not refresh
    if a.refreshed and (not native or a.d_native_dir):
        p.error("--refreshed는 전체 조립에서만 쓰며 --d-native-dir와 함께 사용할 수 없습니다.")
    if a.expect_same_patch_tools and not native:
        p.error("--expect-same-patch-tools는 ZIP을 조립할 때만 사용합니다.")
    if native and not a.native_release and not a.native_test:
        a.native_test = True
        print("방식을 지정하지 않아 --native-test와 같은 시험본을 만듭니다. 정식판은 --native-release로 만듭니다.", flush=True)
    windows_native = sys.platform == "win32"
    propagate = a.propagate or refresh

    private_dir = a.private_dir or find_private_vault()
    if private_dir is None:
        p.error("--private-dir 또는 DANPUNG_PRIVATE로 비공개 보관소를 지정하세요.")
    private_dir = private_dir.resolve()
    os.environ.setdefault("DANPUNG_NATIVE_PLANS", str(private_dir / "withheld/096r1-native-source-plans"))
    stock_dirs = {
        key: (getattr(a, "stock_dir" if key == "neev" else key + "_stock_dir")
              or private_dir / "stock" / profile_id / "system").resolve()
        for key, profile_id in fmt.OFFICIAL_PROFILES.items()
    }
    stock_dir = stock_dirs["neev"]
    additional_stock_dirs = {key: path for key, path in stock_dirs.items() if key != "neev"}
    key_dir = (a.key_dir or (private_dir / "keys/danpung-control")).resolve()
    out = a.out.resolve()

    t_all, since = time.monotonic(), time.time()
    protected_dirs = [ROOT.resolve(), private_dir, *stock_dirs.values()]
    if a.d_native_dir is not None:
        protected_dirs.append(a.d_native_dir.resolve())
    if a.refreshed is not None:
        a.refreshed = a.refreshed.resolve()
        protected_dirs.append(a.refreshed)
    for protected in protected_dirs:
        require(out != protected and not out.is_relative_to(protected) and not protected.is_relative_to(out),
                f"--out must be outside {protected}")
    require(not out.exists() or not any(out.iterdir()), f"fresh empty --out directory required: {out}")
    require(stock_dir.is_dir(), f"stock directory not found: {stock_dir}")
    if refresh:
        target = a.refresh_pins.resolve()
        require(not target.exists(), f"--refresh-pins에는 아직 없는 폴더를 지정하세요: {target}")
        for protected in (*protected_dirs, out):
            require(not target.is_relative_to(protected) and not protected.is_relative_to(target),
                    f"--refresh-pins must be outside {protected}")
    final_out = out
    assemble_only = a.assemble_only or native and windows_native
    if native and not assemble_only:
        out = final_out / "assembly"  # qualify.py가 이 폴더를 final_out으로 복사해 시험한다.
    if native and windows_native and not a.assemble_only:
        print("Windows에서는 조립까지만 합니다. 설치 ZIP은 WSL에서 toolchain/chain/qualify.py로 시험을 마쳐야 생깁니다.",
              flush=True)
    unknown = set(selected) - set(STAGES)
    require(not unknown, "unknown stage(s): " + ", ".join(sorted(unknown)))
    # Automatically include transitive dependencies in canonical order
    expanded = set(selected)
    changed_dep = True
    while changed_dep:
        changed_dep = False
        for s in list(expanded):
            for dep in DEPENDS.get(s, ()):
                if dep not in expanded:
                    expanded.add(dep)
                    changed_dep = True
    run_order = [s for s in STAGES if s in expanded]

    def make_tools():
        return ToolEnv(
            a.cache,
            java=a.java, android_jar=a.android_jar, r8_jar=a.r8, aapt2_jar=a.aapt2,
            smali_cp=a.smali_cp, zig=a.zig, arm_prefix=a.arm_prefix, cc1=a.cc1,
            mksh=a.mksh, bsdiff_path=a.bsdiff_path,
        )

    tools = make_tools()
    if whole:  # 커밋하지 않은 변경은 몇 분 뒤 핀 대조나 시험 단계에서야 드러나므로 먼저 거절한다.
        import qualify
        import rust_again
        qualify.clean_commit()
    if refresh or a.refreshed:
        import refresh_pins
    if refresh:
        refresh_pins.check_source()
    elif whole:
        check_version()
    if windows_native:
        use_pinned_rust(tools, stock_dirs if whole else None)
    if native and not assemble_only:  # 조립에 몇 분을 쓰기 전에 시험 단계의 입력까지 확인한다.
        qualify.check_inputs(final_out, tools=tools, private_dir=private_dir, ledger=None, stock_dirs=stock_dirs)

    out.mkdir(parents=True, exist_ok=True)
    if windows_native:
        ensure_case_sensitive_dir(out)
    patches_dir = out / "patches"
    patches_dir.mkdir(parents=True, exist_ok=True)

    print("== check-stock: verifying 22 V039 stock files (NEEV)", flush=True)
    vp.check_stock(read_json(PROFILE_DIR / "profile.json"), stock_dir)
    if "porter-fp" in run_order:
        check_additional_stock(additional_stock_dirs)
    taken = {}
    if a.refreshed:
        print(f"== 지문 갱신의 결과 대조: {a.refreshed}", flush=True)
        taken = refresh_pins.take_over(tools, a.refreshed, out, stock_dirs)
    else:
        print("== restore-bases: five managed bases and the source-built native AA receiver", flush=True)
        bases = restore_bases(stock_dir, out / "bases", assembler=tools.arm_tool("as") if tools.arm_bin_dir else None)

    receipt: dict = {
        "schema": 1,
        "tool": "toolchain/chain/rebuild.py",
        "commit": checkout_commit(),
        "profile_id": PROFILE_ID,
        "host_os": "windows-native" if windows_native else "linux",
        "qemu_arm_verified": False,  # 시험 단계(qualify.py)가 실제로 QEMU 검사를 마친 뒤에만 바꾼다.
        **({"test_state": "pending"} if native else {}),
        **({"chain_root": str(out)} if whole else {}),
        "propagate": propagate,
        **({"native_release" if a.native_release else "native_test": True} if native else {}),
        "tools": tools.summary(),
        "stages": {},
        **taken,
    }

    def build_d_native() -> dict:
        if a.refreshed:
            return dv.jni_specs_by_app(d_native_elfs(_verify_d_native_dir(out / "d-native", require_pins=True)))
        given = a.d_native_dir or os.environ.get("DANPUNG_D_NATIVE_DIR")
        # refresh_pins가 어디서 만든 제품이든 d-native 바로 아래에서 찾도록 빌드 결과를 따로 두고 옮긴다.
        d_native_dir = Path(given).resolve() if given else out / ("d-native-build" if refresh else "d-native")
        if given:
            require(d_native_dir.is_dir(), f"D-native 산출물 디렉터리를 찾을 수 없습니다: {d_native_dir}")
        else:
            d_native_cmd = [sys.executable, "-X", "utf8", "-I", "-B", TOOLS_DIR / "build-d-native.py", "--verify",
                            "--fixtures", private_dir / "runtime-fixtures", "--output", d_native_dir]
            if propagate:
                d_native_cmd.append("--report-pins")
            d_native_env = tools.env_with_libs()
            if whole and windows_native:
                d_native_env["DANPUNG_NO_WSL"] = "1"  # D-native의 QEMU 시험은 qualify.py가 항상 실행한다.
            run_cmd(d_native_cmd, env=d_native_env, log_path=out / "d-native.log", timeout=1200)
        if given or refresh:
            d_native_dir = _verify_d_native_dir(d_native_dir, require_pins=not propagate)
            if whole:
                d_native_dir = _verify_d_native_dir(_copy_d_native(d_native_dir, out / "d-native"), require_pins=not propagate)
                shutil.rmtree(out / "d-native-build", ignore_errors=True)
        return dv.jni_specs_by_app(d_native_elfs(d_native_dir, require_pins=not propagate))

    state_lock = threading.Lock()
    stage_results: dict[str, dict] = dict(taken.get("stages", {}))
    packs_done, jobs = threading.Event(), {}

    def packs_ready() -> bool:
        packs_done.wait()
        return "porter-fp" in done_stages

    def rule_port() -> dict:
        require(packs_ready(), "규칙 팩을 만들지 못했습니다")
        with state_lock:
            stages = dict(stage_results)
        return replay_rules(tools, out, stages, stock_dirs, jobs["d-native"].result(), receipt["commit"])

    def dex_porter() -> Path:
        require(packs_ready(), "규칙 팩을 만들지 못했습니다")
        return build_dex_porter(tools, out, stock_dirs)

    def second_builds(work: Path) -> dict:
        """배포 바이트를 만드는 Rust 제품의 두 번째 컴파일. dalvik-verify가 기다리는 첫 컴파일에 CPU를 먼저 준다."""
        jobs["d-native"].result()
        return rust_again.second_builds(tools, work, out, stock_dirs, packs_ready, done=taken.get("rust_rebuild"))

    def _execute_stage(stage: str) -> tuple[dict, float]:
        with state_lock:
            print(f"== {stage}", flush=True)
            stages_snapshot = dict(stage_results)
        t0 = time.monotonic()
        if stage == "stubs":
            res = generate_stubs(tools, stock_dir / "framework", bases["HKMC_DiPO"], bases["HKMC_BtSettings"], out / "stubs")
        elif stage == "java-owner":
            res = run_java_owner(tools, out / "stubs", out / "java-owner")
        elif stage == "owner":
            res = run_owner(tools, stock_dir, bases["HKMC_DiPO"], out / "java-owner/smali", out / "owner",
                            propagate=propagate)
        elif stage == "java-delete":
            res = run_java_delete(tools, out / "stubs", out / "java-delete")
        elif stage == "delete":
            res = run_delete(tools, stock_dir, bases["HKMC_BtSettings"], out / "java-delete/smali", out / "delete", patches_dir)
        elif stage == "java-lanes":
            res = run_java_lanes(tools, out / "java-lanes")
        elif stage == "lanes":
            # DiPO takes the copy compiled with its owner. Every other
            # consumer takes the independently compiled lanes copy.
            for helper in NATIVE_FILE_HELPERS:
                require(sha256_file(out / "java-lanes/compile/smali" / helper)
                        == sha256_file(out / "java-owner/smali" / helper),
                        f"lanes: different pre-load file helpers in owner and lanes: {helper}")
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
            )
        elif stage == "usbwifi-existing":
            res = run_usbwifi_existing(tools, stock_dir, out / "lanes/ported", out / "usbwifi-existing", patches_dir,
                                       propagate=propagate)
        elif stage == "bluetooth":
            res = run_bluetooth(tools, stock_dir, out / "bluetooth", patches_dir, propagate=propagate)
        elif stage == "dalvik-verify":
            res = _run_dalvik_verify(stock_dir, out, stages_snapshot, jobs["d-native"].result())
        elif stage == "porter-fp":
            res = build_packs(
                tools, stock_dir, _final_dex_map(out), out / "porter-fp",
                additional_stock_dirs=additional_stock_dirs,
                edited_methods_by_app=_collect_edited_methods(stages_snapshot),
                jni_specs_by_app=jobs["d-native"].result(),
            )
            if refresh:  # 쓸 수 없는 버전이면 남은 단계와 아홉 조합 재실행을 기다리지 않는다.
                refresh_pins.check_published(res)
            if native:  # 지문이 다르면 아홉 조합 재실행을 기다리지 않는다.
                check_committed_pins(out, trial=a.native_test)
        # refresh_pins는 네이티브 출력 지문(native-specs, native-interfaces)을 쓰지 않으므로 그 지문은 항상 대조한다.
        elif stage == "aanav-native":
            res = run_aanav_native(tools, stock_dir, bases["libautoreceiver_infobank.so"], out / "aanav-native", None, propagate=a.propagate)
        elif stage == "cpcore-native":
            res = run_cpcore_native(tools, stock_dir, out / "cpcore-native", None, propagate=a.propagate)
        elif stage == "iap2-native":
            res = run_iap2_native(tools, stock_dir, out / "iap2-native", None, propagate=a.propagate)
        elif stage == "components":
            res = _run_components(tools, out / "components", propagate)
        elif stage == "manager":
            res = _run_manager(tools, key_dir, out / "manager", propagate)
        elif stage == "package":
            if not a.refreshed:
                jobs["dex-porter"].result()
            jobs["d-native"].result()
            res = _run_package(
                tools, stock_dirs, patches_dir, stages_snapshot["porter-fp"], out / "package",
                trial=a.native_test, expect_same_patch_tools=[p.resolve() for p in a.expect_same_patch_tools],
            )
        else:
            raise RuntimeError(f"unhandled stage: {stage}")
        return res, round(time.monotonic() - t0, 1)

    deps_map = {s: set(DEPENDS.get(s, ())) & set(run_order) for s in run_order}
    stage_priority = {
        "stubs": 0, "java-owner": 1, "owner": 2, "java-lanes": 3, "lanes": 4,
        "usbwifi-existing": 5, "dalvik-verify": 6, "porter-fp": 10,
        "java-delete": 11, "delete": 12, "bluetooth": 13,
        "aanav-native": 20, "cpcore-native": 21, "iap2-native": 22,
        "components": 23, "manager": 24, "package": 30,
    }
    max_stage_workers = 1 if os.environ.get("DANPUNG_SERIAL_STAGES") == "1" else max(1, min(4, os.cpu_count() or 1))
    done_stages: set[str] = set(stage_results)
    pending = set(run_order) - done_stages
    if a.refreshed:
        packs_done.set()
    running: dict = {}
    try:
        with tempfile.TemporaryDirectory(prefix="dr", ignore_cleanup_errors=True) as again, \
                ThreadPoolExecutor(4) as beside, ThreadPoolExecutor(max_workers=max_stage_workers) as pool:
            if "dalvik-verify" in run_order:  # 앞 단계는 D-native를 읽지 않으므로 함께 시작한다.
                _build_d_native()  # 모듈을 읽는 동안 sys.path가 바뀌므로 다른 작업보다 먼저 읽는다.
                jobs["d-native"] = beside.submit(build_d_native)
            if whole:
                if not a.refreshed:
                    jobs["rules"] = beside.submit(rule_port)
                    jobs["dex-porter"] = beside.submit(dex_porter)
                jobs["second"] = beside.submit(second_builds, Path(again))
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
                        packs_done.set()
                        raise
                    with state_lock:
                        stage_results[stage] = {"seconds": elapsed, **res}
                        receipt["stages"] = {s: stage_results[s] for s in run_order if s in stage_results}
                        write_json(out / "chain-receipt.json", receipt)
                        print(f"== {stage}: pass ({elapsed} s)", flush=True)
                    if stage == "dalvik-verify" and not res["pass"]:
                        failed_apps = [app for app, rep in res["apps"].items() if not rep["pass"]]
                        packs_done.set()
                        raise RuntimeError(f"dalvik-verify failed on {', '.join(failed_apps)} (see {out / 'dalvik-verify-receipt.json'})")
                    done_stages.add(stage)
                    if stage == "porter-fp":
                        packs_done.set()
            if whole:
                if not a.refreshed:
                    receipt["rule_port"], package_dir = jobs["rules"].result(), jobs["dex-porter"].result()
                receipt["rust_rebuild"] = jobs["second"].result()
            if native:
                archive = Path(stage_results["package"]["install_zip"]).read_bytes()
                receipt["rust_rebuild"] = rust_again.finish(receipt["rust_rebuild"], archive)
                print("== Rust 제품 두 번째 컴파일: " + " ".join(
                    f"{name}={row['state']}" for name, row in receipt["rust_rebuild"]["builds"].items()), flush=True)
        if native:
            began = time.monotonic()
            print("== test-kit: 시험이 쓰는 프로그램과 Java 클래스", flush=True)
            run_cmd([sys.executable, "-X", "utf8", "-I", "-B", TOOLS_DIR / "test_kit.py", "make", "--chain", out,
                     "--device-tests", a.device_tests or private_dir / qualify.DEVICE_TOOL],
                    env=tools.env_with_libs(), log_path=out / "test-kit.log", timeout=1800)
            receipt["test_kit_seconds"] = round(time.monotonic() - began, 1)
            print(f"== test-kit: pass ({receipt['test_kit_seconds']} s)", flush=True)
    finally:
        packs_done.set()
        tools.close()

    receipt["total_seconds"] = round(time.monotonic() - t_all, 1)
    receipt_path = out / "chain-receipt.json"
    write_json(receipt_path, receipt)
    print(f"\n완료 ({receipt['total_seconds']} s) — 영수증: {receipt_path} (sha256 {sha256_file(receipt_path)})")
    if native:
        qualify.write_handover(out)
        if windows_native:
            qualify.pack_handover(out)
            print("조립만 끝났습니다. ARM 시험과 엄격 CP 회귀를 하지 않아 설치 ZIP은 없습니다. WSL에서 이어서 실행하세요.\n"
                  f"  python3 -B toolchain/chain/qualify.py --chain {shlex.quote(to_wsl_path(str(out)))} --out <Linux 디스크의 새 폴더>",
                  flush=True)
        if not assemble_only:
            qualify.qualify(out, final_out, tools=make_tools(), private_dir=private_dir, stock_dirs=stock_dirs)
    if refresh:
        with closing(make_tools()) as tools:
            record = refresh_pins.write(tools, out, target, stages=receipt["stages"], stock_dirs=stock_dirs,
                                        ported=receipt["rule_port"]["result"], package=package_dir, private_dir=private_dir,
                                        since=since)
            refresh_pins.seal(tools, out, record)
        changed = any(row["changed"] for row in record["files"].values())
        print(f"ZIP은 만들지 않았고 ARM 시험은 시험 단계(qualify.py)에서 합니다. 새 기준 지문은 {target}에 있습니다. "
              + ("검토한 뒤 같은 커밋에서 적용하고 바뀐 파일만 커밋하세요.\n"
                 f"  python -B toolchain/chain/refresh_pins.py apply \"{target}\"\n" if changed else "바뀐 지문이 없어 적용할 것이 없습니다.\n")
              + "조립은 이번 결과를 그대로 씁니다. 정식판이면 --native-release로 바꾸세요.\n"
              f"  python -B toolchain/chain/rebuild.py --native-test --refreshed \"{out}\" --out <새 폴더>", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, ValueError, OSError, KeyError, subprocess.CalledProcessError) as exc:
        sys.exit(f"rebuild: {exc}")
