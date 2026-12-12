"""선택한 네이티브 지문과 어셈블리 조각을 독립 NEMESIS 설치 USB로 조립한다."""
import re

import asm_package_rows
import package_format as fmt
from vehicle_port import ROOT, dump, read_json, validate_id


def selectors(profile_path):
    if profile_path is None:
        return list(fmt.MULTI_VEHICLE_SELECTORS), fmt.MULTI_VEHICLE_MODELS
    profile = read_json(profile_path)
    products, model = profile["selectors"], profile["model"]
    if (not isinstance(model, str) or not isinstance(products, list) or not products
            or not all(isinstance(product, str) for product in products)
            or len(products) != len(set(products))):
        raise ValueError("차종 모델과 서로 다른 펌웨어 선택값을 지정하세요.")
    for product in products:
        validate_id(model, product)
    if not {profile["stock_product"], profile["target_product"]}.issubset(products):
        raise ValueError("차종 프로필의 펌웨어 선택값이 불완전합니다.")
    if len(",".join(products)) > fmt.META_OS_MAX or len(model) > fmt.META_MODELS_MAX:
        raise ValueError("NEMESIS 모델 또는 펌웨어 선택값 길이 초과")
    return products, model


def build(feature_ids, profile_path=None, version=None):
    if version is None:
        version = fmt.PACKAGE_VERSION
    display_version = fmt.VERSION if version == fmt.PACKAGE_VERSION else version
    if (not re.fullmatch(r"[0-9]+(?:\.[0-9]+)*", version)
            or len(version) > fmt.META_PKG_VER_MAX):
        raise ValueError("조각 패키지 버전은 점으로 구분한 숫자로 지정하세요.")
    ids = sorted(feature_ids)
    members, manifest, definitions = asm_package_rows.portable_bundle(ids)
    if len(ids) > 99:
        raise ValueError("NEMESIS 패치 수 상한 초과")
    products, models = selectors(profile_path)
    # Keep an update tied to the same feature set, independent of machine code or vehicle MD5.
    feature_set = "\n".join(ids).encode("ascii")
    identity = ids[0] if len(ids) == 1 and len(ids[0]) <= 40 else "set." + fmt.sha256(feature_set)[:16]
    package_id = "danpung.native." + identity
    executable = "bin/lp-native-porter"
    lines = ["[nemesis]", "version=1.3", f"id={package_id}", "name=Danpung Native Fragments",
             f"package-version={version}", "type=application",
             "short-desc=단풍 프로젝션용 네이티브 어셈블리 조각",
             f"os={','.join(products)}", f"models={models}", "depends=usb-handler@>=1.17.2"]
    targets = set()
    for index, fid in enumerate(ids, 1):
        entry = definitions[fid]
        name, stop = entry["key"], entry["stop"]
        if name in targets:
            raise ValueError(f"{name}: 같은 대상의 여러 슬롯은 한 기능 명세에 묶으세요.")
        targets.add(name)
        args = "fragment " + fid
        if len(args) > fmt.LP_ARGS_MAX or len(stop) > fmt.LP_STOP_MAX:
            raise ValueError("NEMESIS 실행 인자 또는 중지 프로세스 길이 초과")
        lines += ["", f"[patch.{index}]", f"target=/system/lib/{name}",
                  "engine=exec", f"tool={executable}", f"args={args}", f"stop={stop}"]
    descriptor = ("\n".join(lines) + "\n").encode("utf-8")
    if len(descriptor) >= fmt.META_USB_MAX_BYTES:
        raise ValueError("NEMESIS USB 메타데이터 크기 초과")
    fmt.parse_ini_strict(descriptor.decode("utf-8"))
    members["NEMESIS.data"] = descriptor
    # The standalone developer fragment pack keeps its readable .S sources inside (its purpose is review);
    # only the main danpung install moves corresponding source to the outer USB source/ tree.
    members[executable], members[fmt.LP_ROLES["native-porter"][1]] = asm_package_rows.portable_tool(
        manifest, version=version)
    members["LICENSE"] = (ROOT / "LICENSE").read_bytes()
    members["UPSTREAM_NOTICE.md"] = (ROOT / "NOTICE.md").read_bytes()
    inner = fmt.make_zip(members, executable_names={executable})
    receipt = {"package_id": package_id, "version": display_version, "package_version": version, "features": ids,
               "models": models, "os": products, "package_sha256": fmt.sha256(inner),
               "members": {n: fmt.sha256(b) for n, b in sorted(members.items())}}
    member = f"packages/{package_id}.zip"
    outer = fmt.make_zip({"NEMESIS.data": f"[nemesis]\nversion=1.0\ntype=install\npath={member}\n".encode("ascii"),
                          member: inner, "BUILD_RECEIPT.json": dump(receipt)})
    return {f"Danpung_Native_Porter_{display_version}_{identity}_Install.zip": outer}
