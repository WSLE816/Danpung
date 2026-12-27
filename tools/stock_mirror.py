"""비공개 보관소의 순정 파일과 KitKat 게스트의 파일을 Linux 디스크에 복사하고, 쓸 때마다 지문을 대조한다.

/mnt/c의 파일을 시험마다 다시 읽으면 느리다. 원본은 읽기만 하고, 사본이나 원본이 목록과 다르면 거절한다.
사본 폴더는 보관소와 같은 배치이므로 DANPUNG_PRIVATE로 그대로 지정할 수 있다.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import sys

LIST = "stock-files.json"
COPIED = ("stock", "runtime-fixtures")
# 나머지 시험 입력은 한 번만 읽으므로 복사하지 않고 원본을 가리킨다.
LINKED = ("withheld",)


def listing(root):
    """복사하는 폴더의 상대 경로별 크기와 수정 시각. 링크나 특수 파일이 있으면 거절한다.

    /mnt/c에서는 파일 정보를 읽는 일이 가장 느리므로 항목마다 한 번만 읽는다.
    """
    rows = {}
    for copied in COPIED:
        for folder, names, files in os.walk(root / copied):
            for name in (*names, *files):
                path = Path(folder, name)
                info = path.lstat()
                if stat.S_ISREG(info.st_mode):
                    rows[path.relative_to(root).as_posix()] = [info.st_size, info.st_mtime_ns]
                elif not stat.S_ISDIR(info.st_mode):
                    raise ValueError(f"순정 폴더에 일반 파일이 아닌 항목이 있습니다: {path.relative_to(root).as_posix()}")
    if not any(name.startswith("stock/") for name in rows):
        raise ValueError(f"순정 폴더가 비어 있습니다: {root / 'stock'}")
    return rows


def copy(source, mirror):
    """임시 폴더에 모두 복사한 뒤 이름을 바꾼다. 중간에 멈춘 사본은 쓰이지 않는다."""
    partial = mirror.with_name(f"{mirror.name}.partial-{os.getpid()}")
    partial.mkdir(parents=True)
    try:
        rows = listing(source)
        for name, row in rows.items():
            data = (source / name).read_bytes()
            target = partial / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            row.append(hashlib.sha256(data).hexdigest())
        (partial / LIST).write_text(json.dumps({"schema": 2, "files": rows}, indent=1, sort_keys=True) + "\n",
                                    encoding="utf-8", newline="\n")
        for name in LINKED:
            if (source / name).is_dir():
                (partial / name).symlink_to((source / name).resolve(), target_is_directory=True)
        partial.rename(mirror)
    finally:
        if partial.exists():
            shutil.rmtree(partial)


def check(source, mirror, checked=None):
    """원본 목록과 사본의 모든 바이트를 지문 목록과 대조하고 요약을 돌려준다.

    checked는 같은 실행에서 먼저 한 확인의 list_sha256이다. 목록이 그대로면 원본은 다시 훑지 않고 사본만 대조한다.
    """
    if not (mirror / LIST).is_file():
        raise ValueError(f"순정 사본의 지문 목록이 없습니다: {mirror}")
    linked = {name for name in LINKED if (source / name).is_dir()}
    raw = (mirror / LIST).read_bytes()
    document = json.loads(raw)
    rows = document.get("files") if isinstance(document, dict) and document.get("schema") == 2 else None
    if not isinstance(rows, dict):
        raise ValueError(f"순정 사본의 지문 목록 형식이 다릅니다. 새 사본 폴더를 지정하세요: {mirror}")
    copied = {name.partition("/")[0] for name in rows}
    if any((mirror / name).is_symlink() for name in copied) or {path.name for path in mirror.iterdir()} != {LIST, *copied, *linked}:
        raise ValueError(f"순정 사본 폴더에 다른 항목이 있거나 stock이 링크입니다: {mirror}")
    digest = hashlib.sha256(raw).hexdigest()
    if digest != checked and listing(source) != {name: row[:2] for name, row in rows.items()}:
        raise ValueError("순정 원본이 사본을 만든 뒤에 바뀌었습니다. 새 사본 폴더를 지정하세요")
    if set(listing(mirror)) != set(rows):
        raise ValueError("순정 사본의 파일 목록이 지문 목록과 다릅니다")
    for name, (size, _, expected) in rows.items():
        data = (mirror / name).read_bytes()
        if len(data) != size or hashlib.sha256(data).hexdigest() != expected:
            raise ValueError(f"순정 사본의 지문이 다릅니다: {name}")
    for name in linked:
        if (mirror / name).resolve() != (source / name).resolve():
            raise ValueError(f"순정 사본의 {name} 링크가 보관소를 가리키지 않습니다")
    return {"files": len(rows), "bytes": sum(row[0] for row in rows.values()),
            "list_sha256": digest}


def prepare(source, mirror, checked=None):
    source, mirror = Path(source).resolve(), Path(mirror).resolve()
    if mirror == source or source in mirror.parents or mirror in source.parents:
        raise ValueError("순정 사본은 보관소 밖의 폴더에 만들어야 합니다")
    if not mirror.exists():
        copy(source, mirror)
    return check(source, mirror, checked)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--private-dir", type=Path, required=True, help="읽기만 하는 비공개 보관소")
    parser.add_argument("--mirror", type=Path, required=True, help="사본 폴더. 없으면 만들고, 있으면 대조한다")
    options = parser.parse_args()
    try:
        print(json.dumps(prepare(options.private_dir, options.mirror)))
    except (OSError, ValueError) as error:
        sys.exit(f"실패  순정 사본: {error}")
