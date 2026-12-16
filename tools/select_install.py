"""순정 system과 검증된 S2 시험본 한 쌍을 대조해 PC에서 설치 ZIP을 고른다."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import struct
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT / "tools") not in sys.path:
    sys.path.insert(0, str(ROOT / "tools"))

import cp_history_check as cp
import fast_coverage as coverage
import package_format as fmt
import workflow_preflight as preflight
from private_vault import find_private_vault

NAMES = {key: f"Danpung_{fmt.VERSION}_{key.capitalize()}_Test_Install.zip"
         for key in ("fast", "universal")}


class Refusal(ValueError):
    """Only these messages, never raw vehicle identifiers or exception paths, reach the CLI."""


def require(ok, message):
    if not ok:
        raise Refusal(message)


def _ledger(path):
    if path:
        return path
    if os.environ.get("DANPUNG_CP_HISTORY_LEDGER"):
        return Path(os.environ["DANPUNG_CP_HISTORY_LEDGER"])
    vault = find_private_vault()
    require(vault is not None, "엄격 CP 검증 원장을 --ledger로 지정하세요.")
    return vault / "history/reviews-and-diagnosis/2026-12-03_096r1_cp_connection_history_ledger_KO.md"


def _input_digest(stock):
    # Use the exact host verifier's definition, including *all* framework inputs.
    require(not any(p.is_symlink() for p in (stock / "framework").iterdir()),
            "프레임워크 입력에 링크가 있습니다.")
    sys.path.insert(0, str(ROOT / "toolchain/chain"))
    try:
        from porter_stage import _vehicle_input_digest
        return _vehicle_input_digest(stock)
    finally:
        sys.path.pop(0)


def _candidate_shape(stock):
    """Reject obviously incomplete/non-Gen5W inputs, without certifying unknown stock."""
    error = "Universal 후보의 순정 파일 형식이 올바르지 않습니다."
    for app in fmt.PORTER_APPS:
        with zipfile.ZipFile(stock / "app" / (app + ".apk")) as apk:
            require("AndroidManifest.xml" in apk.namelist() and "classes.dex" not in apk.namelist(), error)
    inputs = [stock / "app" / (app + ".odex") for app in fmt.PORTER_APPS]
    inputs += [stock / "framework" / f for f in coverage._framework_files() if f.endswith(".odex")]
    for path in inputs:
        with path.open("rb") as stream:
            header = stream.read(40)
            require(len(header) == 40 and header[:8] == b"dey\n036\0", error)
            offset, size = struct.unpack_from("<II", header, 8)
            require(offset >= 40 and size >= 112 and offset + size <= path.stat().st_size, error)
            stream.seek(offset)
            require(stream.read(8) == b"dex\n035\0", error)
    for name, _ in fmt.NATIVE_TARGETS.values():
        with (stock / "lib" / name).open("rb") as lib:
            elf = lib.read(52)
            require(len(elf) == 52 and elf[:7] == b"\x7fELF\1\1\1" and elf[18:20] == b"\x28\0", error)


def _route(report):
    status, key = report["status"], report["registered_profile"]
    require(not report["missing_stock"] and not report["framework_missing"], "필수 순정 입력이 부족합니다.")
    require(report["firmware"] in ("V039", "V040"), "국내형 V039·V040 제품명과 활성 모델을 확인하세요.")
    if status == "universal_candidate":
        require(key is None, "등록 차량의 순정 지문이 다릅니다. Universal로 자동 전환하지 않습니다.")
        return "universal"
    require(status == "fast_profile_match" and key in fmt.OFFICIAL_PROFILES
            and report["registered_stock_match"] is True and key in report["common_app_profiles"]
            and (report["firmware"] != "V040" or report["v040_inputs_match"] is True),
            "제품명·활성 모델 또는 순정 입력을 확인할 수 없습니다.")
    return "fast"


def _checksums(bundle):
    rows = (bundle / "SHA256SUMS").read_text(encoding="ascii").splitlines()
    checks = {}
    for row in rows:
        value, sep, name = row.partition("  ")
        require(sep and re.fullmatch("[0-9a-f]{64}", value) and name in (*NAMES.values(), fmt.SAFEMODE_NAME)
                and name not in checks, "SHA256SUMS 항목이 잘못되었습니다.")
        checks[name] = value
    require(set(NAMES.values()) <= checks.keys(), "두 시험 ZIP의 지문이 모두 필요합니다.")
    return checks


def _chain(bundle, head, checks):
    chain = json.loads((bundle / "chain-receipt.json").read_bytes())
    stages = chain["stages"]
    pkg, fp = stages["package"], stages["porter-fp"]
    require(head and chain["commit"] == head and chain.get("universal_test") is True
            and chain.get("with_fast_test") is True and chain.get("qemu_arm_verified") is True
            and all(stage.get("pass") is True for stage in stages.values())
            and pkg.get("cp_history") == "passed" and set(pkg["install_zips"]) == set(NAMES),
            "현재 커밋의 Fast·Universal 실차 시험 체인 검증 기록이 필요합니다.")
    require(pkg["fast_matches_universal"] == {k: list(fmt.PORTER_APPS) for k in fmt.OFFICIAL_PROFILES}
            and all(fp["verify_" + k]["pass"] is True for k in fmt.OFFICIAL_PROFILES),
            "등록 프로필별 Fast·Universal 결과 대조에 실패했습니다.")
    for variant, name in NAMES.items():
        require(pkg["install_zips"][variant]["sha256"] == checks[name], "체인과 ZIP 목록의 지문이 다릅니다.")
    return fp


def _verify_zip(bundle, variant, head, expected, ledger):
    path = bundle / NAMES[variant]
    raw = path.read_bytes()
    require(fmt.sha256(raw) == expected, "설치 ZIP 지문이 다릅니다.")
    contract = preflight.check_archive_contract(path, tier="fast-test", require_archive=True)
    require(contract["status"] == "PASS", "시험 ZIP 패키지 계약에 맞지 않습니다.")
    proof = cp.verify_receipt(bundle / f"cp-history-receipt-{variant}.json",
                              archive=path, ledger=ledger, strict=True)
    require(proof["verified"] is True and proof["exact_archive_match"] is True
            and proof["archive_sha256"] == expected and proof["commit"] == head
            and proof["package_variant"] == variant, "CP 검증 기록과 설치 ZIP이 정확히 일치하지 않습니다.")
    outer = fmt.read_zip(raw)
    require(outer["NEMESIS.data"] == b"[nemesis]\nversion=1.0\ntype=install\npath=packages/danpung.zip\n",
            "설치 USB 지시 파일이 다릅니다.")
    receipt = json.loads(outer["BUILD_RECEIPT.json"])
    fast = variant == "fast"
    require(all(receipt[key] == head for key in ("commit", "product_commit", "test_commit"))
            and receipt["package_variant"] == variant and receipt["build_tier"] == "fast-test"
            and receipt["test_build"] is True and receipt["host_os"] == "linux"
            and receipt["qemu_arm_verified"] is True and receipt["dex_engine"] == ("exec" if fast else "dex")
            and not any(key in receipt for key in ("neev040_fast_test", "neev_fast_test", "neev_ax1_fast_test")),
            "시험본의 커밋·ARM 검증·패키지 종류가 맞지 않습니다.")
    if fast:
        require(receipt.get("all_fast_test") is True and "universal_test" not in receipt
                and receipt.get("vehicles") == list(fmt.OFFICIAL_PROFILES)
                and receipt.get("fast_delta_count") == fmt.OFFICIAL_FAST_DELTA_COUNT,
                "등록된 모든 차량용 Fast 시험본이 필요합니다.")
    else:
        require(receipt.get("universal_test") is True and "all_fast_test" not in receipt,
                "Universal 실차 시험본이 필요합니다.")
    members = fmt.read_zip(outer["packages/danpung.zip"])
    meta = fmt.parse_ini_strict(members["NEMESIS.data"].decode("utf8"))[0]["nemesis"]
    require(meta["package-version"] == fmt.PACKAGE_VERSION
            and meta["os"] == ",".join(fmt.MULTI_VEHICLE_SELECTORS if fast else fmt.UNIVERSAL_SELECTORS)
            and meta["models"] == (fmt.MULTI_VEHICLE_MODELS if fast else fmt.UNIVERSAL_MODELS),
            "펌웨어·모델 선택 범위 또는 내부 패키지 버전이 다릅니다.")
    return raw, receipt


def _shared(receipt):
    # Different DEX transports have distinct tools, manifests and package descriptors.
    different = {"BUILD", "NEMESIS.data", *fmt.LP_ROLES["danpung"], fmt.PORTER_PACK_INDEX}
    shared = {k: v for k, v in receipt["members"].items()
              if k not in different and not k.startswith(("patches/", "files/porter-v039/", "files/porter-v040/"))}
    return receipt["profile_sha256"], receipt["backend_sources_sha256"], receipt["safemode_sha256"], shared


def select(stock, bundle, *, product=None, model=None, ledger=None, output=None, allow_universal_candidate=False):
    """Check both archives before handing out either. Never install or unpack on the vehicle."""
    report = coverage.report(stock, product, model)
    route = _route(report)
    if route == "universal":
        _candidate_shape(stock)
    ledger = _ledger(ledger)
    require(ledger.is_file(), "엄격 CP 검증 원장을 --ledger로 지정하세요.")
    head = cp.checkout_commit()
    checks = _checksums(bundle)
    fp = _chain(bundle, head, checks)
    key = report["registered_profile"]
    if route == "fast":
        require(_input_digest(stock) == fp["verify_" + key]["input_digest"],
                "체인 검증 당시의 앱·프레임워크 입력과 다릅니다. 복사를 중단합니다.")
    pair = {kind: _verify_zip(bundle, kind, head, checks[name], ledger) for kind, name in NAMES.items()}
    require(_shared(pair["fast"][1]) == _shared(pair["universal"][1]), "두 시험본의 공통 구성품이 다릅니다.")
    if fmt.SAFEMODE_NAME in checks:
        require(fmt.sha256((bundle / fmt.SAFEMODE_NAME).read_bytes()) == checks[fmt.SAFEMODE_NAME]
                == pair["universal"][1]["safemode_sha256"], "안전 모드 지문이 다릅니다.")
    name = NAMES[route]
    if output is not None:
        require(route == "fast" or allow_universal_candidate,
                "미등록 차량의 Universal 후보 복사에는 --allow-universal-candidate가 필요합니다.")
        dest = output.resolve()
        require(not str(dest).startswith(("\\\\", "//"))
                and not any(dest.is_relative_to(p.resolve()) for p in (stock, bundle)),
                "순정 입력과 검증 묶음 밖의 새 로컬 폴더를 지정하세요.")
        require(not output.exists() and not output.is_symlink(), "출력 폴더가 이미 있습니다.")
        output.mkdir()
        with (output / name).open("xb") as target:
            target.write(pair[route][0])
        require(fmt.sha256((output / name).read_bytes()) == checks[name], "복사본의 지문이 다릅니다.")
    return {"variant": route, "archive": name, "sha256": checks[name], "commit": head,
            "status": report["status"], "registered_profile": key, "copied": output is not None}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--stock", type=Path, required=True, help="차량에서 추출한 순정 system 디렉터리")
    parser.add_argument("--bundle", type=Path, required=True, help="두 시험 ZIP과 검증 영수증 및 SHA256SUMS가 있는 폴더")
    parser.add_argument("--product", help="ro.build.product")
    parser.add_argument("--model", help="활성 모델 (예: nx4_kr)")
    parser.add_argument("--ledger", type=Path, help="비공개 CP 검증 원장")
    parser.add_argument("--output", type=Path, help="선택한 ZIP만 복사할 새 로컬 폴더. 생략하면 판정만 합니다.")
    parser.add_argument("--allow-universal-candidate", action="store_true", help="미등록 차량의 Universal 후보 복사 허용")
    args = parser.parse_args(argv)
    try:
        choice = select(**vars(args))
    except Refusal as exc:
        print(f"선택 중단 — {exc}", file=sys.stderr)
        return 1
    except (OSError, KeyError, ValueError, TypeError, AttributeError, RuntimeError, zipfile.BadZipFile, SystemExit):
        print("선택 중단 — 순정 입력·검증 묶음·현재 소스·CP 원장을 대조할 수 없습니다.", file=sys.stderr)
        return 1
    if choice["variant"] == "fast":
        print("Fast 순정 일치", choice["registered_profile"])
    else:
        print("Universal 검토 후보입니다. 미등록 차량의 설치 가능 여부는 확인되지 않았습니다.")
    print("복사 완료" if choice["copied"] else "읽기 전용 추천", choice["archive"])
    print("SHA-256", choice["sha256"])
    print("차량에는 설치하지 않았습니다. 실차의 활성 모델·다른 패키지와의 충돌·차량 기능은 별도 확인이 필요합니다.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
