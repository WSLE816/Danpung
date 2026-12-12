"""차량 프로필이 선택한 추가 프로젝션 라이브러리를 저장소의 승인 목록에 연결한다."""
import json
import re

import package_format as fmt
from vehicle_port import relative_file


def policies():
    from package_native_asm import CATALOG, features

    digest, features_by_id = features()
    data = CATALOG.read_bytes()
    if fmt.sha256(data) != digest:
        raise ValueError("검증 중 네이티브 카탈로그가 변경됐습니다.")
    recipes = {name: recipe for name, _, recipe, _, _ in features_by_id}
    result = {}
    for feature in json.loads(data)["features"]:
        if "extension" not in feature:
            continue
        policy = feature["extension"]
        name = feature["id"]
        soname = recipes[name]["soname"]
        if not isinstance(policy, dict) or set(policy) != {"stop"}:
            raise ValueError(f"{name}: 추가 대상의 중지 프로세스 선언이 필요합니다.")
        stop = policy["stop"]
        if (not isinstance(stop, str) or not stop or len(stop) > fmt.LP_STOP_MAX or
                not all(re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z0-9_]+)+", part)
                        for part in stop.split(",")) or len(set(stop.split(","))) != len(stop.split(","))):
            raise ValueError(f"{name}: 추가 대상 프로세스 형식 오류")
        if not re.fullmatch(r"lib[A-Za-z0-9_+-]+(?:\.[A-Za-z0-9_+-]+)*\.so", soname) or len(soname) > 127:
            raise ValueError(f"{name}: 시스템 라이브러리 SONAME 오류")
        result[name] = (soname, stop)
    return result


def extension_rows(profile, stock_root):
    selected = profile.get("native_extensions", [])
    if not isinstance(selected, list) or len(selected) > 86:  # [patch.14] through [patch.99].
        raise ValueError("추가 라이브러리 목록 또는 NEMESIS 패치 개수 오류")
    if not selected:
        return [], {}
    from asm_package_rows import portable_bundle
    from native_asm import apply_compiled
    from package_native_asm import features

    policy = policies()
    variants = {fid: pins for fid, _, _, pins, ext in features()[1] if ext}
    occupied = {row["target"] for row in profile["patches"]}
    occupied.update({"/system/lib/libCarPlayUtils.so", "/system/lib/libev6aac.so"})
    rows = []
    for item in selected:
        if (not isinstance(item, dict) or set(item) not in ({"feature"}, {"feature", "stock_sha256"})
                or not isinstance(item["feature"], str)):
            raise ValueError("추가 라이브러리는 기능 ID와 선택적인 순정 SHA-256으로 지정합니다.")
        fid = item["feature"]
        if fid not in policy:
            raise ValueError("승인되지 않은 추가 기능 또는 순정 입력 지문")
        name, stop = policy[fid]
        target, rel = "/system/lib/" + name, "lib/" + name
        if target in occupied:
            raise ValueError(f"{name}: 중복 또는 승인 대상 불일치")
        occupied.add(target)
        pins = variants[fid]
        if "stock_sha256" in item:
            sha = item["stock_sha256"]
            if not isinstance(sha, str) or sha not in pins:
                raise ValueError(f"{name}: 승인되지 않은 순정 SHA-256")
            if stock_root is None:
                raise ValueError(f"{name}: 지정한 순정 SHA-256 확인에 실물 입력이 필요합니다.")
            known = profile.get("stock", {}).get(rel)
            if known is not None and known["sha256"] != sha:
                raise ValueError(f"{name}: 프로필 순정 지문 불일치")
            checked = [pins[sha]]
        else:
            checked = list(pins.values())
        if any(v.get("companion_delta") is not None or v.get("companion_delta_sha256") is not None
               or v["fragment_output_sha256"] != v["release_output_sha256"] for v in checked):
            raise ValueError(f"{name}: 전체 기능을 조립하는 독립 .S 명세가 필요합니다.")
        if stock_root is not None:
            stock = relative_file(stock_root, rel).read_bytes()
            digest = fmt.sha256(stock)
            if "stock_sha256" in item and digest != item["stock_sha256"]:
                raise ValueError(f"{name}: 추가 라이브러리 실물 SHA-256 불일치")
            bundle, _, _ = portable_bundle([fid])
            prefix = f"files/native-porter/{fid}/"
            recipe = json.loads(bundle[prefix + "recipe.json"])
            fp = bundle[prefix + "fragment.fp"].decode("ascii").rstrip("\n")
            fragments = [bytes.fromhex(rule.rsplit(":", 1)[1]) for rule in fp.split(",")]
            final = apply_compiled(stock, recipe, fragments)
            if digest in pins and fmt.sha256(final) != pins[digest]["release_output_sha256"]:
                raise ValueError(f"{name}: 추가 라이브러리 최종 출력 지문 불일치")
        rows.append(dict(index=14 + len(rows), key=name, target=target, stock_rel=rel,
                         stop=stop, optional=False, kind="fragment", feature=fid))
    return rows, {}
