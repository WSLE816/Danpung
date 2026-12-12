"""공개 HMG-API 차량 맵에서 Android Auto 길안내 상태 콜백을 대조한다."""

import argparse
import json
from pathlib import Path
import re
import sys


POINT = "gpm.navigation_status.status"
OWNER = "gpm.navigation_status"
PACKAGE = "com.google.android.projection.sink"
IDENT = r"[a-zA-Z_$][a-zA-Z0-9_$]*"


class Unbound(ValueError):
    """주어진 맵에서 하나의 계약으로 확정할 수 없다."""


def unique_fields(pairs):
    record = {}
    for key, value in pairs:
        if key in record:
            raise Unbound(f"중복 JSON 필드 {key}")
        record[key] = value
    return record


def read_map(path):
    obj = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_fields)
    if not isinstance(obj, dict):
        raise Unbound("맵의 최상위 값이 객체가 아님")
    return obj


def catalog_entry(points, point, kind):
    entries = [item for item in points if isinstance(item, dict) and item.get("id") == point]
    if len(entries) != 1 or entries[0].get("kind") != kind:
        raise Unbound(f"카탈로그에서 {point}의 {kind} 항목을 하나로 확정할 수 없음")
    return entries[0]


def resolve(catalog, base, car):
    points = catalog.get("points")
    if catalog.get("app") != "gpm" or catalog.get("package") != PACKAGE or not isinstance(points, list):
        raise Unbound("GPM 지점 카탈로그가 필요함")
    method = catalog_entry(points, POINT, "method")
    catalog_entry(points, OWNER, "class")
    spec = method.get("find")
    if method.get("of") != OWNER or not isinstance(spec, dict) or spec.get("params") != ["int"] or spec.get("ret") != "void":
        raise Unbound("길안내 상태 콜백의 선언 계약이 다름")

    apps = car.get("apps")
    app_files = car.get("app_files")
    app = app_files.get("gpm") if isinstance(app_files, dict) else None
    if not isinstance(apps, list) or apps.count("gpm") != 1 or not isinstance(app, dict) or app.get("package") != PACKAGE:
        raise Unbound("차량 맵에서 GPM 앱을 하나로 식별할 수 없음")
    overrides = car.get("names", {})
    missing = car.get("missing", {})
    unconfirmed = car.get("unconfirmed", [])
    if not isinstance(overrides, dict) or not isinstance(missing, dict) or not isinstance(unconfirmed, list):
        raise Unbound("차량 맵의 변경·누락·미확인 항목 형식 오류")
    values = []
    for point in (OWNER, POINT):
        if point in missing or point in unconfirmed:
            raise Unbound(f"차량 맵에 누락 또는 미확인으로 표시됨: {point}")
        entry = overrides.get(point, base.get(point))
        if not isinstance(entry, dict):
            raise Unbound(f"{point}의 단일 매핑이 없음")
        values.append(entry)
    owner, binding = values
    cls, name = owner.get("class"), binding.get("method")
    if not isinstance(cls, str) or not re.fullmatch(rf"{IDENT}(?:\.{IDENT})*", cls):
        raise Unbound("소유 클래스의 Java 이름이 유효하지 않음")
    if not isinstance(name, str) or not re.fullmatch(IDENT, name):
        raise Unbound("메서드 이름이 유효하지 않음")
    if set(owner) & {"method", "field", "constructor"} or set(binding) & {"class", "field", "constructor"}:
        raise Unbound("한 항목에 여러 종류의 대상이 선언됨")
    if binding.get("params") != ["int"] or binding.get("ret") != "void" or binding.get("static") is not False:
        raise Unbound("차량 메서드가 인스턴스 메서드 (I)V와 일치하지 않음")
    return f"L{cls.replace('.', '/')};->{name}(I)V"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("upstream", type=Path, help="고정 리비전의 HMG-API 저장소 디렉터리")
    parser.add_argument("cars", nargs="+", help="maps 아래 차량 디렉터리. 예: hyundai/neev/kor/260902")
    args = parser.parse_args()
    maps = args.upstream / "maps"
    try:
        catalog = read_map(args.upstream / "core/hookpoints/gpm.json")
        base = read_map(maps / "base/gpm.json")
    except (OSError, ValueError) as error:
        print(f"UNBOUND  {error}", file=sys.stderr)
        return 1
    failed = False
    for vehicle in args.cars:
        try:
            car = read_map(maps / vehicle / "car.json")
            print(f"BOUND  {vehicle}  {POINT}  {resolve(catalog, base, car)}")
        except (OSError, ValueError) as error:
            print(f"UNBOUND  {vehicle}  {error}", file=sys.stderr)
            failed = True
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
