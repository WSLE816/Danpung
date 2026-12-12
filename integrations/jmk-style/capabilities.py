"""펌웨어 표기와 기능 이름으로 단풍의 기능표를 조회한다."""

import argparse
import json
from pathlib import Path


DEFAULT_CATALOG = Path(__file__).with_name("firmware-features.json")


def load_catalog(path):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError(f"중복 펌웨어 표기: {key}")
            result[key] = value
        return result

    table = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)
    if not isinstance(table, dict):
        raise ValueError("펌웨어 표기를 키로 갖는 JSON 객체가 필요합니다.")
    for firmware, features in table.items():
        if not firmware.strip():
            raise ValueError("펌웨어 표기가 비어 있습니다.")
        if not isinstance(features, list) or not all(isinstance(f, str) and f.strip() for f in features):
            raise ValueError(f"{firmware}의 값은 기능 이름 배열이어야 합니다.")
        if len(features) != len(set(features)):
            raise ValueError(f"{firmware}에 중복 기능이 있습니다.")
    return table


def matching_features(table, firmware):
    # 공통 메뉴용 별표 행이 있어도 특정 차종의 지원 근거로 사용하지 않는다.
    if firmware == "*" or firmware not in table:
        return None
    return tuple(table[firmware])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("firmware", help="헤드유닛에 표시된 전체 펌웨어 문자열")
    parser.add_argument("--catalog", type=Path, default=DEFAULT_CATALOG, help="조회할 기능표")
    args = parser.parse_args()
    try:
        features = matching_features(load_catalog(args.catalog), args.firmware)
    except (OSError, ValueError) as error:
        parser.error(str(error))
    if features is None:
        print("일치하는 펌웨어 항목이 없습니다.")
        return 1
    print("\n".join(features) if features else "확인된 기능이 없습니다.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
