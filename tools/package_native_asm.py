"""승인한 ARM 기능의 릴리스 명세를 생성하고 정규 단풍 USB의 실제 실행기로 대조한다."""

import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib

if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import native_asm
import package_format as fmt
import package_usb
from vehicle_port import REFERENCE, ROOT, check_stock, delta_result


CATALOG = ROOT / "toolchain/native-recipes/catalog.json"
RELEASE = CATALOG.with_name("release.json")


def require(condition, explanation):
    if not condition:
        raise ValueError(explanation)


def owned(base, name):
    require(isinstance(name, str) and not Path(name).is_absolute(), "저장소 상대 경로가 필요합니다.")
    path = (base / name).resolve()
    require(path.is_relative_to(base.resolve()) and path.is_file(), f"승인 파일을 찾을 수 없습니다: {name}")
    return path


def sha(data):
    return hashlib.sha256(data).hexdigest()


def md5(data):
    return hashlib.md5(data).hexdigest()


def features():
    raw = CATALOG.read_bytes()
    catalog = json.loads(raw)
    require(catalog.get("schema") == 1 and isinstance(catalog.get("features"), list)
            and catalog["features"], "네이티브 기능 카탈로그 형식 오류")
    ids = set()
    result = []
    for feature in catalog["features"]:
        name = feature["id"]
        require(isinstance(name, str) and len(name) <= 63 and re.fullmatch("[a-z0-9]+(?:-[a-z0-9]+)*", name) and name not in ids,
                "기능 ID 오류 또는 중복")
        ids.add(name)
        path = owned(CATALOG.parent, feature["recipe"])
        recipe_raw = path.read_bytes()
        require(sha(recipe_raw) == feature["recipe_sha256"], f"{name}: 레시피 지문 불일치")
        recipe = json.loads(recipe_raw)
        soname = recipe["soname"]
        require(re.fullmatch(r"[A-Za-z0-9_.+-]+\.so", soname) and recipe.get("schema") == 1
                and recipe.get("slots"), f"{name}: SONAME 또는 슬롯 오류")
        asm_names = {slot["asm"] for slot in recipe["slots"]}
        require(asm_names == set(feature["sources"]), f"{name}: .S 소스 집합 불일치")
        for asm in asm_names:
            src = owned(path.parent, asm)
            require(sha(src.read_bytes()) == feature["sources"][asm], f"{name}: .S 소스 지문 불일치")
        variants = feature.get("variants", [])
        require(isinstance(variants, list) and (variants or feature.get("extension") is not None),
                f"{name}: 전체 패치를 배포하는 기능은 기준 차종 입력이 필요합니다.")
        pins = {}
        for variant in variants:
            stock_sha = native_asm.check_hash(variant["stock_sha256"])
            require(stock_sha not in pins, f"{name}: 중복 원본 지문")
            for field in ("fragment_output_sha256", "release_output_sha256"):
                native_asm.check_hash(variant[field])
            pins[stock_sha] = variant
        result.append((name, path, recipe, pins, feature.get("extension") is not None))
    return sha(raw), result


def variant_catalog_sha(catalog_sha):
    """Keep complete-image release pins independent of source-only extensions."""
    raw = CATALOG.read_bytes()
    require(sha(raw) == catalog_sha, "검증 중 카탈로그 변경")
    catalog = json.loads(raw)
    legacy = [feature for feature in catalog["features"] if feature.get("variants")]
    if len(legacy) == len(catalog["features"]):
        return catalog_sha
    return sha(serialized(dict(catalog, features=legacy)))


def compile_fragments(assembler=None):
    """Assemble checked .S sources with no OEM binary, vehicle profile or complete-image digest."""
    catalog_sha, items = features()
    as_bin = native_asm.assembler_path(assembler)
    fragments = {name: [native_asm.compile_fragment(slot, path.parent, as_bin).hex()
                        for slot in recipe["slots"]] for name, path, recipe, _, _ in items}
    return serialized({"schema": 1, "catalog_sha256": catalog_sha, "fragments": fragments})


def fragment_delta(stock, image):
    require(len(stock) == len(image), "독립 조각의 출력 크기 변경")
    diff = bytes((new - old) & 255 for old, new in zip(stock, image))
    body = struct.pack("<IiiiI", 1, len(stock), 0, 0, len(diff)) + diff + struct.pack("<I", 0)
    encoder = zlib.compressobj(9, zlib.DEFLATED, -15)
    payload = encoder.compress(body) + encoder.flush()
    return (b"LPD1" + struct.pack("<I", len(stock)) + hashlib.md5(stock).digest()
            + struct.pack("<I", len(image)) + hashlib.md5(image).digest()
            + struct.pack("<II", 1, len(payload)) + payload)


def release_image(stock, fragment_image, variant):
    require(sha(fragment_image) == variant["fragment_output_sha256"], "기능 단독 출력 SHA-256 불일치")
    if variant["companion_delta"] is None:
        require(variant.get("companion_delta_sha256") is None, "동반 델타 선언 불일치")
        delta = fragment_delta(stock, fragment_image)
    else:
        delta = owned(ROOT, variant["companion_delta"]).read_bytes()
        require(sha(delta) == variant["companion_delta_sha256"], "동반 델타 SHA-256 불일치")
    result = delta_result(stock, delta)
    require(sha(result) == variant["release_output_sha256"], "종합 릴리스 출력 SHA-256 불일치")
    return result, delta


def release_slots(stock, complete, path, recipe, assembler):
    old = native_asm.Elf(stock, 3)
    final = native_asm.Elf(complete, 3)
    require(final.soname_and_relocations()[0] == recipe["soname"].encode("ascii"), "종합 출력 SONAME 불일치")
    slots = []
    for spec in recipe["slots"]:
        pos, size, off, fragment, applied = native_asm.locate_slot(old, spec, path.parent, assembler)
        require(not applied, "원본 슬롯은 순정 상태여야 합니다.")
        # The installed layer must resolve the same function window in the complete image.
        end_pos, _, _, _, final_applied = native_asm.locate_slot(final, spec, path.parent, assembler)
        require(final_applied and final.text.address + end_pos == old.text.address + pos,
                "릴리스 출력의 기능 창 위치 또는 내용 불일치")
        before = bytes(old.code[pos:pos+size])
        after = bytes(final.code[end_pos:end_pos+size])
        restored = after[:off] + before[off:off+len(fragment)] + after[off+len(fragment):]
        require(restored == before and after[off:off+len(fragment)] == fragment,
                "동반 변경이 조각의 검증 창을 침범합니다.")
        blank = after[:off] + bytes(len(fragment)) + after[off+len(fragment):]
        require(blank != after, "빈 슬롯과 구별할 수 없는 조각입니다.")
        slots.append({"window_size": size, "offset": off, "alignment": spec["alignment"],
                      "file_offset": final.text.offset + end_pos + off, "before_md5": md5(before),
                      "after_md5": md5(after), "blank_md5": md5(blank),
                      "blank_sha256": sha(blank), "after_sha256": sha(after), "fragment_hex": fragment.hex()})
    return slots


def evaluate(roots, assembler, audit=False, require_all=True):
    from asm_companion import blank_slots
    catalog_sha, items = features()
    as_bin = native_asm.assembler_path(assembler)
    rows = []
    targets = {}
    bases = {}
    audit_rows = []
    approved = {}
    for _, _, recipe, variants, _ in items:
        approved.setdefault(recipe["soname"], set()).update(variants)
    for name, path, recipe, variants, extension in items:
        soname = recipe["soname"]
        seen = set()
        for root in roots:
            target_path = root / "lib" / soname
            if extension and not target_path.is_file():
                continue
            stock = target_path.read_bytes()
            stock_sha = sha(stock)
            if stock_sha in seen:
                continue
            if audit:
                seen.add(stock_sha)
                entry = {"id": name, "soname": soname, "stock_sha256": stock_sha,
                         "catalogued": stock_sha in variants}
                try:
                    entry["fragment_output_sha256"] = sha(native_asm.apply_recipe(stock, path, assembler=as_bin))
                    entry["matches"] = True
                except ValueError as exc:
                    entry.update(matches=False, reason=str(exc))
                audit_rows.append(entry)
                continue
            if stock_sha not in variants and (extension or stock_sha in approved[soname]):
                continue
            require(stock_sha in variants, f"{name}: 카탈로그에서 승인되지 않은 원본 {stock_sha}")
            seen.add(stock_sha)
            fragment_image = native_asm.apply_recipe(stock, path, assembler=as_bin)
            full, delta = release_image(stock, fragment_image, variants[stock_sha])
            slots = release_slots(stock, full, path, recipe, as_bin)
            key = (soname, md5(stock))
            require(key not in targets, f"{name}: 같은 차종·라이브러리의 기능은 한 슬롯 목록에 묶어야 합니다.")
            blank = bytearray(full)
            for slot in slots:
                index = slot["file_offset"]
                fragment = bytes.fromhex(slot["fragment_hex"])
                blank[index:index+len(fragment)] = bytes(len(fragment))
            base_md5 = md5(blank)
            base = blank_slots(delta, slots, base_md5)
            require(delta_result(stock, base) == blank and blank != full, f"{name}: 중간 LPD1 재생 불일치")
            filename = "base.lpd" if len(variants) == 1 else f"base-{key[1]}.lpd"
            relative = (path.parent / filename).relative_to(CATALOG.parent).as_posix()
            require(relative not in bases, "중간 LPD1 저장 경로 중복")
            bases[relative] = base
            rows.append({"id": name, "soname": soname, "stock_md5": key[1], "stock_sha256": stock_sha,
                         "out_md5": md5(full), "release_output_sha256": sha(full),
                         "base_md5": base_md5, "base_delta": relative, "base_delta_sha256": sha(base),
                         "slots": slots})
            targets[key] = (stock, full, base, delta, extension)
        if not audit and require_all:
            require(seen == set(variants), f"{name}: 승인된 모든 차종 입력을 --stock으로 지정하세요.")
    if audit:
        return {"schema": 1, "catalog_sha256": catalog_sha, "candidates": audit_rows}, {}, {}
    rows.sort(key=lambda row: (row["id"], row["stock_md5"]))
    bases["fragments.json"] = compile_fragments(as_bin)
    return {"schema": 1, "catalog_sha256": variant_catalog_sha(catalog_sha), "recipes": rows}, targets, bases


def serialized(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode("utf-8")


def canonical_package(profile, roots):
    profile = profile.resolve()
    require(profile.is_relative_to(ROOT / "profiles") and profile.name == "profile.json", "공식 저장소 프로필이 필요합니다.")
    spec = json.loads(profile.read_bytes())
    stock_root = None
    for root in roots:
        try:
            check_stock(spec, root)
        except (ValueError, OSError):
            continue
        stock_root = root
        break
    require(stock_root is not None, "차종 프로필에 맞는 전체 순정 system 입력이 필요합니다.")
    return package_usb.build(profile, stock_root)


def verify_package(data, expected, targets, qemu):
    # Compare every payload member to the repo-owned package before executing its tool.
    install = next(data for name, data in expected.items() if name.endswith("_Install.zip"))
    reference = fmt.read_zip(install)
    archive = fmt.read_zip(data)
    require(set(archive) == set(reference) and archive["NEMESIS.data"] == reference["NEMESIS.data"],
            "정식 설치 USB 외부 구조 불일치")
    inner_name = "packages/danpung.zip"
    inner = fmt.read_zip(archive[inner_name])
    require(inner == fmt.read_zip(reference[inner_name]), "설치 ZIP과 정규 패키지 멤버 불일치")
    receipt = json.loads(archive["BUILD_RECEIPT.json"])
    require(receipt["package_sha256"] == sha(archive[inner_name]), "내부 ZIP 영수증 불일치")
    expected_receipt = json.loads(reference["BUILD_RECEIPT.json"])
    expected_receipt["package_sha256"] = receipt["package_sha256"]
    # The SafeMode ZIP is a separate artifact and the host DEFLATE implementation may differ.
    native_asm.check_hash(receipt.get("safemode_sha256"))
    expected_receipt["safemode_sha256"] = receipt["safemode_sha256"]
    require(receipt == expected_receipt, "설치 메타데이터와 멤버 영수증 불일치")
    with zipfile.ZipFile(io.BytesIO(archive[inner_name])) as installed, zipfile.ZipFile(io.BytesIO(reference[inner_name])) as generated:
        require(all(installed.getinfo(k).external_attr == generated.getinfo(k).external_attr for k in inner),
                "설치 ZIP 실행 권한 불일치")
    sections, _ = fmt.parse_ini_strict(inner["NEMESIS.data"].decode("utf-8"))
    engine = package_usb.template_engine()
    runner = Path(qemu).resolve() if qemu else engine.find_qemu(None)
    results = []
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        for member, data in inner.items():
            if member == "bin/lp-danpung" or member.startswith("patches/") and member.endswith(".lpd"):
                out = work / member
                out.parent.mkdir(exist_ok=True)
                out.write_bytes(data)
        exe = work / "bin/lp-danpung"
        exe.chmod(0o755)
        for (soname, _), (stock, complete, base, full_delta, extension) in targets.items():
            patches = [v for k, v in sections.items() if k.startswith("patch.") and v.get("target") == "/system/lib/" + soname]
            if extension and not patches:
                continue
            require(len(patches) == 1 and patches[0].get("engine") == "exec"
                    and patches[0].get("tool") == "bin/lp-danpung", f"{soname}: 설치 exec 계약 불일치")
            args = patches[0]["args"].split()
            require(args == ["so", soname], f"{soname}: 예상하지 않은 실행 인수")
            base_members = [name for name, data in inner.items()
                            if name.startswith("patches/") and name.endswith(".lpd") and data == base]
            require(len(base_members) == 1, f"{soname}: 실제 패키지에 승인된 중간 LPD1이 유일해야 합니다.")
            src, dst = work / "input.so", work / "output.so"
            src.write_bytes(stock)
            dst.unlink(missing_ok=True)
            result = subprocess.run([runner, exe, *args, src, dst], cwd=work, capture_output=True, timeout=90)
            require(result.returncode == 0 and dst.is_file() and dst.read_bytes() == complete
                    and src.read_bytes() == stock, f"{soname}: 설치 ZIP 내부 ARM 실행기 출력 불일치")
            # A complete legacy delta must not bypass the fragment path. The expected failure emits no file.
            dst.unlink()
            base_path = work / base_members[0]
            base_path.write_bytes(full_delta)
            try:
                negative = subprocess.run([runner, exe, *args, src, dst], cwd=work, capture_output=True, timeout=90)
                require(negative.returncode != 0 and not dst.exists(), f"{soname}: 종전 LPD1이 조각 검사를 우회했습니다.")
            finally:
                base_path.write_bytes(base)
            results.append({"soname": soname, "stock_sha256": sha(stock), "release_output_sha256": sha(complete),
                            "base_member": base_members[0], "complete_delta_refused": True})
    return {"package_sha256": sha(archive[inner_name]), "verified": results}


def publish_bundle(directory, products):
    require(not directory.exists() and not directory.is_symlink(), "새 출력 디렉터리를 지정하세요.")
    directory.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=directory.parent) as temp:
        ready = Path(temp) / "usb"
        ready.mkdir()
        for name, data in products.items():
            (ready / name).write_bytes(data)
        (ready / "SHA256SUMS").write_bytes("".join(f"{sha(data)}  {name}\n"
                                                  for name, data in products.items()).encode("ascii"))
        ready.rename(directory)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("mode", choices=("generate", "check", "audit", "build", "verify-package", "compile-fragments", "check-fragments"))
    cli.add_argument("--stock", type=Path, action="append", help="순정 system 폴더. 순정 입력 검증 모드에서는 필수")
    cli.add_argument("--assembler", type=Path, help="ARMv7 GNU as")
    cli.add_argument("--package", type=Path, help="verify-package용 정규 설치 ZIP")
    cli.add_argument("--output", type=Path, help="build용 새 USB 출력 디렉터리")
    cli.add_argument("--profile", type=Path, default=REFERENCE, help="정규 설치 ZIP의 저장소 프로필")
    cli.add_argument("--qemu", type=Path, help="qemu-arm-static")
    args = cli.parse_args()
    require((args.package is not None) == (args.mode == "verify-package"), "verify-package에는 --package가 필요합니다.")
    require((args.output is not None) == (args.mode == "build"), "build에는 --output이 필요합니다.")
    if args.mode in ("compile-fragments", "check-fragments"):
        require(not args.stock, "조각 소스 조립에는 --stock을 사용하지 않습니다.")
        data = compile_fragments(args.assembler)
        out = CATALOG.with_name("fragments.json")
        if args.mode == "check-fragments":
            require(out.read_bytes() == data, "조립 결과가 fragments.json과 다릅니다.")
        elif not out.exists() or out.read_bytes() != data:
            with tempfile.TemporaryDirectory(dir=out.parent) as tmp:
                stage = Path(tmp) / out.name
                stage.write_bytes(data)
                os.replace(stage, out)
        print(f"{out.name}  SHA-256 {sha(data)}")
        return
    require(args.stock, "순정 입력을 검증하는 모드에는 --stock이 필요합니다.")
    full_catalog = args.mode in ("generate", "check")
    report, targets, bases = evaluate(args.stock, args.assembler, audit=args.mode == "audit", require_all=full_catalog)
    if args.mode == "audit":
        print(serialized(report).decode("utf-8"), end="")
        return
    raw = serialized(report)
    if args.mode == "generate":
        with tempfile.TemporaryDirectory(dir=RELEASE.parent) as temp:
            # Prepare all bytes before publishing the checked, hash-bound catalog last.
            objects = {**bases, RELEASE.name: raw}
            for index, data in enumerate(objects.values()):
                (Path(temp) / str(index)).write_bytes(data)
            for index, (name, data) in enumerate(objects.items()):
                target = CATALOG.parent / name
                if not target.is_file() or target.read_bytes() != data:
                    os.replace(Path(temp) / str(index), target)
    else:
        if full_catalog:
            require(RELEASE.read_bytes() == raw, "재생성한 네이티브 릴리스 명세가 배포 핀과 다릅니다.")
        else:
            checked = json.loads(RELEASE.read_bytes())
            require(checked.get("schema") == 1 and checked["catalog_sha256"] == report["catalog_sha256"],
                    "네이티브 릴리스 카탈로그 지문 불일치")
            require(report["recipes"] and all(checked["recipes"].count(row) == 1 for row in report["recipes"]),
                    "현재 차량에 적용할 조립 결과와 배포 핀이 일치하지 않습니다.")
        for name, data in bases.items():
            require(owned(CATALOG.parent, name).read_bytes() == data, f"{name}: 중간 LPD1 바이트 불일치")
    if args.mode in ("build", "verify-package"):
        products = canonical_package(args.profile, args.stock)
        archive = (args.package.read_bytes() if args.package else
                   next(data for name, data in products.items() if name.endswith("_Install.zip")))
        result = verify_package(archive, products, targets, args.qemu)
        if args.output:
            publish_bundle(args.output, products)
        print(serialized(result).decode("utf-8"), end="")
    else:
        print(f"{RELEASE.name}  {len(targets)}개 차종·기능 출력 검증  SHA-256 {sha(raw)}")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, TypeError, OSError, subprocess.TimeoutExpired) as exc:
        sys.exit(f"네이티브 명세 검증 중단 — {exc}")
