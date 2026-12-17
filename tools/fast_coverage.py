"""Offline Fast stock comparison. A match is not an installation decision."""
from __future__ import annotations

from pathlib import Path
import re
import sys

if __package__:
    from . import package_format as fmt
    from .vehicle_port import ROOT, check_stock, identity, read_json, relative_file
else:
    import package_format as fmt
    from vehicle_port import ROOT, check_stock, identity, read_json, relative_file


def _profiles():
    profiles = {}
    for key, rel in fmt.OFFICIAL_PROFILES.items():
        p = read_json(ROOT / "profiles" / rel / "profile.json")
        odex = {r["key"]: r["stock_md5"] for r in p["patches"] if r["kind"] == "odex"}
        if (p["id"] != rel or p["model"] not in fmt.MULTI_VEHICLE_MODELS.split(",")
                or not set(p["selectors"]) <= set(fmt.MULTI_VEHICLE_SELECTORS)
                or odex != {app: p["stock"][f"app/{app}.odex"]["md5"] for app in fmt.PORTER_APPS}):
            raise ValueError("Fast profile")
        profiles[key] = p
    return profiles


def _framework_files():
    # Keep the boot class path and shared-library names aligned with the verifier.
    sys.path.insert(0, str(ROOT / "toolchain/chain"))
    try:
        import dalvik_verify as dv
        return sorted(set(dv._boot_odex_names()).union(*dv._APP_LIBRARIES.values()))
    finally:
        sys.path.pop(0)


def _v040_match(stock, profile_id):
    sys.path.insert(0, str(ROOT / "tools"))
    try:
        from v040_inputs import check_v040_inputs
        check_v040_inputs(stock, profile_id)
        return True
    except (OSError, ValueError):
        return False
    finally:
        sys.path.pop(0)


def _model(value):
    return value.rstrip("/").removeprefix("/system/onebin/")


def _vehicle(stock, product, model, profiles):
    products = set()
    models = set() if model is None else {_model(model)}
    prop = relative_file(stock, "build.prop")
    if prop.is_file():
        if prop.stat().st_size > 1 << 20:
            raise ValueError("build.prop")
        for line in prop.read_text(encoding="utf-8", errors="replace").splitlines():
            key, _, value = line.partition("=")
            if value.strip() and key.strip() == "ro.build.product":
                products.add(value.strip())
            elif value.strip() and key.strip() in {"ro.mobis.targetdir", "ro.mobis.onebindir"}:
                models.add(_model(value.strip()))
    onebin = relative_file(stock, "onebin")
    if not models and onebin.is_dir():
        models.update(d.name for d in onebin.iterdir() if d.name != "car_region"
                      and not d.is_symlink() and d.is_dir())
    # A vehicle can report its dedicated product while the system image records
    # the shared build. Accept only the exact verified pair for the active model.
    if product is not None and len(products) == 1 and product not in products and len(models) == 1:
        image = next(iter(products))
        matching = [p for p in profiles.values()
                    if p["model"] in models and product in (p["stock_product"], p["target_product"])
                    and image in p["selectors"] and image.partition(".")[2] == product.partition(".")[2]
                    and p["id"].endswith("/261103")]
        if len(matching) != 1 or not _v040_match(stock, matching[0]["id"]):
            return "", "", "identity_conflict"
        products.clear()
    if product is not None:
        products.add(product)
    if len(products) > 1 or len(models) > 1:
        return "", "", "identity_conflict"
    if not products or not models:
        return "", "", "identity_required"
    product, model = products.pop(), models.pop()
    if not (re.fullmatch(r"[a-z0-9][a-z0-9_]*_kr", model) and len(model) <= 32
            and re.fullmatch(r"[A-Z0-9_]+\.KOR\.[A-Z0-9_]+\.V0(?:39|40)\.[0-9]{3}\.[0-9]{6}", product)):
        return "", "", "unsupported"
    return product, model, None


def _candidate(product, model, profiles):
    # Conservative candidate filter only. DCore checks the live properties,
    # wrapper, cluster and audio independently at preinstall.
    head, _, variant, generation, sub, date = product.split(".")
    known = {p["model"] for p in profiles.values()}
    family = {p["model"] for p in profiles.values()
              if any(s.startswith(head + ".") for s in p["selectors"])}
    if not family or (head == "ECOKMC" and model != "cvev_kr"):
        return model not in known
    if model not in family:
        return False
    if generation == "V040" or head in {"CVEV", "ECOKMC"}:
        return True
    return (date, sub) > ("260902", "001") or (
        (date, sub) == ("260902", "001") and variant in {"0000", "S5W_M"})


def report(stock: Path, product: str | None = None, model: str | None = None) -> dict:
    """Return only counts, known app/profile keys and status codes, never local identifiers."""
    if not stock.is_dir():
        raise ValueError("system")
    profiles = _profiles()
    product, model, blocked = _vehicle(stock, product, model, profiles)
    generation = product.split(".")[3] if product else None
    matches = [k for k, p in profiles.items() if model == p["model"] and product in p["selectors"]]
    registered = matches[0] if len(matches) == 1 else None
    if not blocked and (len(matches) > 1 or not _candidate(product, model, profiles)):
        blocked = "unsupported"

    # All standard profiles describe the same logical inputs. Normalize only
    # the active featurexml location, never substitute a different model's file.
    natives = sorted("lib/" + name for name, _ in fmt.NATIVE_TARGETS.values())
    wifi = "etc/permissions/com.hkmc.software.wifi.module.xml"
    cfg = "onebin/{model}/featurexml.cfg"
    required = [f"app/{app}.{ext}" for app in fmt.PORTER_APPS for ext in ("odex", "apk")]
    required.extend([*natives, wifi, "framework/com.broadcom.bt.jar"])
    if model:
        required.append(cfg)
    files = {}
    for name in required:
        path = relative_file(stock, name.format(model=model))
        if not path.is_file() or not path.stat().st_size:
            files[name] = None
        elif path.stat().st_size > 32 << 20:
            files[name] = {}  # Too large for any registered stock file.
        else:
            files[name] = identity(path.read_bytes())

    def sharing(name):
        return {key for key, p in profiles.items()
                if files.get(name) and files[name] == p["stock"][name.format(model=p["model"])]}

    apps = {}
    common = set(profiles)
    for app in fmt.PORTER_APPS:
        odex = sharing(f"app/{app}.odex")
        apk = sharing(f"app/{app}.apk")
        common &= odex & apk
        apps[app] = {"odex": sorted(odex), "apk": sorted(apk), "pair": sorted(odex & apk)}

    framework = _framework_files()
    missing_fw = []
    for name in framework:
        path = relative_file(stock, "framework/" + name)
        if not path.is_file() or not path.stat().st_size:
            missing_fw.append(name)
    missing = [name for name, value in files.items() if value is None]
    # V039 profiles pin only the shared BT jar. Do not claim full framework
    # identity from presence alone. V040 additionally pins all build inputs.
    pinned = None
    exact = False
    if registered and not missing and not missing_fw and all(files.values()):
        p = profiles[registered]
        try:
            check_stock(p, stock)
        except ValueError:
            pass
        else:
            exact = True
            if generation == "V040":
                pinned = _v040_match(stock, p["id"])
    if not blocked and (missing_fw or missing):
        blocked = "incomplete_stock"
    status = blocked or ("fast_profile_match" if exact and pinned is not False else "universal_candidate")
    return {
        "schema": 1, "status": status,
        "firmware": generation, "registered_profile": registered,
        "odex_matches": sum(bool(v["odex"]) for v in apps.values()),
        "apk_pair_matches": sum(bool(v["pair"]) for v in apps.values()),
        "app_count": len(apps), "apps": apps, "common_app_profiles": sorted(common),
        "native": {name: sorted(sharing(name)) for name in natives},
        "featurexml": sorted(sharing(cfg)), "wifi": sorted(sharing(wifi)),
        "framework_required": len(framework), "framework_missing": missing_fw,
        "missing_stock": missing, "registered_stock_match": exact, "v040_inputs_match": pinned,
        "scope": "stock_only_no_porter_dexopt_runtime_or_install_verification",
    }


def summary(data):
    label = {
        "identity_conflict": "제품명 또는 활성 모델이 서로 다르거나 모호합니다.",
        "identity_required": "제품명과 활성 모델 확인이 필요합니다.",
        "unsupported": "지원 대상 제품명·모델 조합이 아닙니다.",
        "incomplete_stock": "필수 순정 파일이 부족합니다.",
        "fast_profile_match": "등록 Fast 프로필의 순정 입력과 일치합니다.",
        "universal_candidate": "Universal 포팅 검토가 필요합니다.",
    }
    lines = [label[data["status"]],
             f'등록 프로필 {data["registered_profile"] or "-"} · ODEX {data["odex_matches"]}/{data["app_count"]}'
             f' · 동일 프로필 APK 쌍 {data["apk_pair_matches"]}/{data["app_count"]}']
    for app, value in data["apps"].items():
        lines.append(f'{app}  ODEX {", ".join(value["odex"]) or "-"}  APK 쌍 {", ".join(value["pair"]) or "-"}')
    pins = {True: "일치", False: "불일치 또는 누락", None: "미실시"}
    lines.append('앱 7개가 모두 같은 프로필 ' + (", ".join(data["common_app_profiles"]) or "없음"))
    lines.extend([f'네이티브 일치 {sum(map(bool, data["native"].values()))}/{len(data["native"])}'
                  f' · featurexml {", ".join(data["featurexml"]) or "-"}',
                  f'프레임워크 필수 파일 누락 {len(data["framework_missing"])}개'
                  f' · V040 전체 입력 대조 {pins[data["v040_inputs_match"]]}',
                  '순정 지문 대조 결과입니다. 포터·DEX 최적화·차량 기능·설치 가능 여부는 별도 검증이 필요합니다.'])
    if data["missing_stock"] or data["framework_missing"]:
        lines.append("누락 파일 " + ", ".join(data["missing_stock"] + data["framework_missing"]))
    return "\n".join(lines)
