"""검토된 .S 소스, 조립 결과, 빈 슬롯 동반 델타를 차량 실행기의 매니페스트에 결합한다."""
from collections import defaultdict
import importlib.util
import json
from pathlib import Path, PurePosixPath
import re

import package_format as fmt


def portable_bundle(feature_ids, *, include_adapter=False):
    """Package checked source and local before/after fingerprints without a vehicle image."""
    import native_asm
    from asm_extensions import policies
    from package_native_asm import CATALOG, features, owned
    from vehicle_port import REFERENCE
    import native_audio_formats
    import projection_source_plans
    import ev6_codec

    selected = list(feature_ids)
    if not selected or len(selected) != len(set(selected)):
        raise ValueError("서로 다른 네이티브 조각 기능을 선택하세요.")
    catalog_sha, entries = features()
    release = json.loads(CATALOG.with_name("fragments.json").read_bytes())
    catalog = CATALOG.read_bytes()
    if (release.get("schema") != 1 or release.get("catalog_sha256") != catalog_sha
            or fmt.sha256(catalog) != catalog_sha):
        raise ValueError("조립 명세와 카탈로그 지문 불일치")
    pins = {f["id"]: f for f in json.loads(catalog)["features"]}
    by_id = {entry[0]: entry for entry in entries}
    primary = {row["key"]: row["stop"] for row in json.loads(REFERENCE.read_bytes())["patches"] if row["kind"] == "so"}
    extensions = policies()
    members, definitions, lines = {}, {}, []
    for fid in selected:
        if fid in projection_source_plans.TARGETS or fid == ev6_codec.FEATURE:
            if fid == ev6_codec.FEATURE:
                feature_members, feature_stamp = ev6_codec.package_members(include_adapter)
                name = ev6_codec.SONAME
            else:
                feature_members, feature_stamp = projection_source_plans.bundle(fid)
                name = projection_source_plans.TARGETS[fid][0]
            members.update(feature_members)
            lines.append(feature_stamp.decode("ascii"))
            definitions[fid] = {"key": name, "stop": primary[name]}
            continue
        if fid == native_audio_formats.FEATURE:
            audio_members, audio_manifest = native_audio_formats.bundle()
            members.update(audio_members)
            lines.append(audio_manifest.decode("ascii"))
            name = native_audio_formats.SONAME
            definitions[fid] = {"key": name, "stop": primary[name]}
            continue
        if fid not in by_id:
            raise ValueError(f"승인되지 않은 네이티브 기능 {fid}")
        _, path, recipe, _, extension = by_id[fid]
        name = recipe["soname"]
        if extension:
            _, stop = extensions[fid]
        elif name in primary:
            stop = primary[name]
        else:
            raise ValueError(f"{fid}: 시스템 라이브러리의 프로세스 계약 누락")
        definitions[fid] = {"key": name, "stop": stop}
        blobs = release.get("fragments", {}).get(fid)
        if not isinstance(blobs, list) or len(blobs) != len(recipe["slots"]):
            raise ValueError(f"{fid}: 소스 조각의 조립 결과 개수 불일치")
        rules = []
        prefix = f"files/native-porter/{fid}/"
        recipe_bytes = path.read_bytes()
        if fmt.sha256(recipe_bytes) != pins[fid]["recipe_sha256"]:
            raise ValueError(f"{fid}: 패키징 중 조각 명세 변경")
        members[prefix + "recipe.json"] = recipe_bytes
        for slot, encoded in zip(recipe["slots"], blobs):
            if not isinstance(encoded, str) or not re.fullmatch(r"(?:[a-f0-9]{2})+", encoded):
                raise ValueError(f"{fid}: 조립된 조각의 인코딩 오류")
            rules.append(native_asm.fragment_rule(slot, bytes.fromhex(encoded)))
            source = slot["asm"]
            rel = PurePosixPath(source)
            if (not source.endswith(".S") or str(rel) != source or rel.is_absolute()
                    or ".." in rel.parts or "\\" in source or ":" in source):
                raise ValueError(f"{fid}: 기능 디렉터리 안의 정규 상대 .S 경로가 필요합니다.")
            data = owned(path.parent, source).read_bytes()
            if fmt.sha256(data) != pins[fid]["sources"][source]:
                raise ValueError(f"{fid}: 패키징 중 어셈블리 소스 변경")
            members[prefix + source] = data
        fp = b",".join(rules) + b"\n"
        if len(fp) > 4096:
            raise ValueError(f"{fid}: 기능별 지문 팩의 차량 읽기 한도 4096바이트를 초과했습니다.")
        members[prefix + "fragment.fp"] = fp
        lines.append(f"asmfrag|{name}|{fid}|{fmt.sha256(fp)}\n")
    return members, "".join(lines).encode("ascii"), definitions


def portable_tool(manifest, *, version=None):
    """Stamp lp-native-porter for the given asmfrag rows (DANPUNG_LP_MANIFEST_V2).

    Returns (executable bytes, files/lp/manifest-native.txt bytes); both must be shipped/staged
    together because the executor authenticates the external table against its slot.
    """
    import package_usb

    path = Path(__file__).with_name("build-native-porter.py")
    spec = importlib.util.spec_from_file_location("native_porter_build", path)
    builder = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(builder)
    lp = package_usb.template_engine()
    rows = [line for line in manifest.decode("ascii").splitlines() if line]
    return lp.stamp_role(builder.checked_template(), lp.ROLE_NATIVE, f"danpung-native-porter-{fmt.VERSION}",
                         version or fmt.PACKAGE_VERSION, rows)


def stage_portable_tool(work, manifest, *, version=None):
    """Write bin/lp-native-porter and its external table under work/ and return the executable path."""
    exe_data, table = portable_tool(manifest, version=version)
    exe = Path(work) / "bin/lp-native-porter"
    exe.parent.mkdir(parents=True, exist_ok=True)
    exe.write_bytes(exe_data)
    exe.chmod(0o755)
    table_path = Path(work) / fmt.LP_ROLES["native-porter"][1]
    table_path.parent.mkdir(parents=True, exist_ok=True)
    table_path.write_bytes(table)
    return exe


def checked_variants():
    from package_native_asm import RELEASE, features, owned, variant_catalog_sha

    catalog_sha, features_by_id = features()
    if not any(pins for _, _, _, pins, _ in features_by_id):
        return {}
    release = json.loads(RELEASE.read_bytes())
    if release.get("schema") != 1 or release.get("catalog_sha256") != variant_catalog_sha(catalog_sha):
        raise ValueError("네이티브 조립 결과와 카탈로그의 지문 불일치")
    approved = {(feature_id, source): (spec, variant)
                for feature_id, _, spec, pins, _ in features_by_id for source, variant in pins.items()}
    by_name = defaultdict(list)
    seen = set()
    for variant in release["recipes"]:
        key = (variant["id"], variant["stock_sha256"])
        if key not in approved or key in seen:
            raise ValueError("승인 목록에 없거나 중복된 네이티브 변형")
        seen.add(key)
        spec, pins = approved[key]
        if variant["soname"] != spec["soname"] or variant["release_output_sha256"] != pins["release_output_sha256"]:
            raise ValueError("네이티브 출력 또는 SONAME 승인 불일치")
        if len(variant["slots"]) != len(spec["slots"]) or not spec["slots"]:
            raise ValueError("네이티브 슬롯 수 불일치")
        packed = []
        for slot, source in zip(variant["slots"], spec["slots"]):
            fragment = bytes.fromhex(slot["fragment_hex"])
            if (len(fragment) != source["size"] or fmt.sha256(fragment) != source["output_sha256"]
                    or (slot["window_size"], slot["offset"], slot["alignment"]) !=
                       (source["anchor_size"], source["offset"], source["alignment"])
                    or slot["after_sha256"] != source["patched_anchor_sha256"]
                    or not re.fullmatch("[0-9a-f]{64}", slot["blank_sha256"])):
                raise ValueError("조립된 .S 조각 또는 매칭 조건 불일치")
            packed.append(":".join(str(slot[k]) for k in (
                "alignment", "window_size", "offset", "blank_sha256", "after_sha256", "fragment_hex")))
        base = owned(RELEASE.parent, variant["base_delta"]).read_bytes()
        header = fmt.parse_lpd_header(base, variant["base_delta"])
        if (fmt.sha256(base), header["src_md5"], header["out_md5"]) != (
                variant["base_delta_sha256"], variant["stock_md5"], variant["base_md5"]):
            raise ValueError("빈 슬롯 동반 델타 또는 지문 불일치")
        by_name[spec["soname"]].append((variant, base, ",".join(packed)))
    if seen != set(approved):
        raise ValueError("승인된 네이티브 변형의 조립 결과 누락")
    return by_name


def install_rows(profile, rows, members):
    variants = checked_variants()
    regular = []
    lines = []
    for row in rows:
        name = row["key"]
        variants_here = variants.get(name, [])
        source = profile["stock"].get(row["stock_rel"], {}).get("sha256")
        # An optional extension may keep its approved input fingerprint in the row itself.
        source = source or row.get("stock_sha256")
        first = next((v for v, _, _ in variants_here if v["stock_sha256"] == source), None)
        if first is None:
            regular.append(row)
            continue
        if first["stock_md5"] != row["stock_md5"] or first["out_md5"] != row["out_md5"]:
            raise ValueError(f"{name} 프로필의 최종 출력과 네이티브 조각 승인이 다릅니다.")
        seen_inputs = set()
        for variant, base, slots in variants_here:
            if variant["stock_md5"] in seen_inputs:
                raise ValueError(f"{name}에서 같은 순정 입력에 복수의 설치 규칙이 있습니다.")
            seen_inputs.add(variant["stock_md5"])
            member = row["pkg_delta"] if variant is first else f'patches/asm-{variant["base_delta_sha256"]}.lpd'
            if variant is not first and member in members and members[member] != base:
                raise ValueError("동반 델타 파일명 충돌")
            members[member] = base
            lines.append("|".join(("asmso", name, variant["stock_md5"], variant["out_md5"],
                                   member, variant["base_delta_sha256"], variant["base_md5"], slots)) + "\n")
    return regular, "".join(lines).encode("ascii")


def integrity_pairs(manifest):
    pairs = defaultdict(list)
    for line in manifest.decode("ascii").splitlines():
        if line.startswith("asmso|"):
            _, key, stock, output, *_ = line.split("|")
            pairs[key].append(stock + ":" + output)
    return {k: v for k, v in pairs.items() if len(v) > 1}
