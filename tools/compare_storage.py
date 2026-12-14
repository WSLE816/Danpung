"""두 USB 저장본에서 내부 파티션과 파일의 실제 할당량 변화를 비교한다."""
import argparse
from contextlib import contextmanager
from dataclasses import dataclass, field
import heapq
from pathlib import Path
import re
import sqlite3
import sys
import tempfile
import zipfile


@dataclass
class Snapshot:
    key_id: str = ""
    state: str = "interrupted"
    volumes: dict = field(default_factory=dict)
    partitions: dict = field(default_factory=dict)
    aliases: dict = field(default_factory=dict)
    gaps: dict = field(default_factory=dict)
    rows: int = 0
    errors: int = 0


def number(text):
    if not re.fullmatch(r"[0-9]+", text):
        raise ValueError("숫자 필드 오류")
    return int(text)


def safe_path(value):
    if (not value.startswith("/") or not value.isascii() or not value.isprintable()
            or (value != "/" and any(part in {".", "..", ""} for part in value[1:].split("/")))):
        raise ValueError("경로 필드 오류")
    return value


@contextmanager
def source_path(path):
    if path.is_dir():
        for name in ("storage-tree.tsv", "storage-tree.tsv.partial"):
            if (path / name).is_file():
                with (path / name).open("rb") as stream:
                    yield stream, name.endswith(".partial")
                return
        raise ValueError(f"{path.name}에 저장공간 스냅숏이 없습니다.")
    if path.suffix.casefold() == ".zip":
        with zipfile.ZipFile(path) as archive:
            members = [info for info in archive.infolist()
                       if info.filename.casefold() == "storage-tree.tsv"]
            if not members or (len(members) == 1 and members[0].filename != "storage-tree.tsv"):
                raise ValueError(f"{path.name}에 저장공간 스냅숏이 없습니다.")
            if len(members) != 1:
                raise ValueError(f"{path.name}에 저장공간 스냅숏이 중복됩니다.")
            if members[0].flag_bits & 1:
                raise ValueError(f"{path.name}의 저장공간 스냅숏이 암호화되어 있습니다.")
            with archive.open(members[0]) as stream:
                yield stream, False
        return
    with path.open("rb") as stream:
        yield stream, path.name.endswith(".partial")


def view_root(snapshot, vol, path):
    mount = snapshot.volumes[vol][0]
    if path == mount or path.startswith(mount.rstrip("/") + "/"):
        return mount
    # bind로만 보이는 볼륨에는 대표 마운트 외부에 다른 하위 트리가 있을 수 있다.
    roots = [a for a in snapshot.aliases.get(vol, ()) if path == a or path.startswith(a.rstrip("/") + "/")]
    if not roots:
        raise ValueError("파일 경로가 볼륨 및 별칭 밖에 있습니다.")
    return max(roots, key=len)


def load_snapshot(db, side, source):
    snapshot = Snapshot()
    finished = False
    mounts = set()
    with source_path(source) as (stream, partial):
        for lineno, raw in enumerate(stream, start=1):
            if not raw.endswith(b"\n") and not finished:
                break  # USB가 분리되는 시점의 마지막 행은 일부만 기록됐을 수 있다.
            try:
                row = raw.rstrip(b"\r\n").decode("ascii").split("\t")
                kind = row[0]
                if finished:
                    raise ValueError("종료 표식 이후 행")
                if lineno == 1 and kind == "H" and len(row) == 3 and row[1] == "1":
                    if not re.fullmatch(r"[0-9a-f]{32}", row[2]):
                        raise ValueError("경로 키 식별자 오류")
                    snapshot.key_id = row[2]
                elif not snapshot.key_id:
                    raise ValueError("버전 1 헤더 누락")
                elif kind == "P" and len(row) == 4:
                    _, vol, size, state = row
                    if vol in snapshot.partitions or not re.fullmatch(r"\d+:\d+", vol) or state not in ("mounted", "unmounted"):
                        raise ValueError("블록 파티션 행 오류")
                    snapshot.partitions[vol] = (number(size), state)
                elif kind == "V" and len(row) == 6:
                    _, vol, mount, total, used, avail = row
                    mount = safe_path(mount)
                    if vol in snapshot.volumes or mount in mounts:
                        raise ValueError("중복 볼륨")
                    snapshot.volumes[vol] = (mount, number(total), number(used), number(avail))
                    mounts.add(mount)
                elif kind == "A" and len(row) == 3:
                    snapshot.aliases.setdefault(row[1], set()).add(safe_path(row[2]))
                elif kind == "F" and len(row) == 8 and row[1] in snapshot.volumes:
                    _, vol, path, entry, logical, allocated, inode, links = row
                    mount = snapshot.volumes[vol][0]
                    if entry not in ("d", "f", "l", "o"):
                        raise ValueError("파일 종류 오류")
                    root = view_root(snapshot, vol, safe_path(path))
                    db.execute("INSERT INTO entry VALUES(?,?,?,?,?,?,?,?,?)",
                               (side, mount, root, path, entry, number(logical), number(allocated),
                                str(number(inode)), number(links)))
                    snapshot.rows += 1
                elif kind == "E" and len(row) == 4:
                    snapshot.errors += 1
                    vol, path = row[1], row[2]
                    snapshot.gaps.setdefault(vol, set()).add(path if path == "-" else safe_path(path))
                elif kind == "Z" and len(row) == 5 and row[1] in ("complete", "partial"):
                    if ([number(v) for v in row[2:]] != [len(mounts), snapshot.rows, snapshot.errors]
                            or (row[1] == "complete" and snapshot.errors)):
                        raise ValueError("종료 표식의 집계 불일치")
                    snapshot.state = row[1]
                    finished = True
                else:
                    raise ValueError("알 수 없는 행이나 볼륨 참조")
            except (ValueError, OverflowError, sqlite3.IntegrityError) as exc:
                raise ValueError(f"{source.name} {lineno}행 — {exc}") from exc
    if not snapshot.key_id:
        raise ValueError(f"{source.name}에서 스냅숏 헤더를 읽지 못했습니다.")
    if partial:
        snapshot.state = "interrupted"
    return snapshot


def amount(value, signed=False):
    sign = "+" if signed and value > 0 else ""
    return f"{sign}{value:,} B ({sign}{value / 1048576:,.2f} MiB)"


def unmounted(snapshot, emit):
    for vol, (size, state) in sorted(snapshot.partitions.items()):
        if state == "unmounted":
            emit(f"내부 블록 {vol}  {amount(size)}  미마운트")


def prepare_accounting(db, same_key):
    # 한 볼륨의 하드링크 여러 개는 결정적으로 선택한 대표 경로 한 곳에만 귀속한다.
    db.executescript("""
        CREATE TABLE link_owner AS
          SELECT side, mount, inode, MIN(path) AS path FROM entry
           WHERE links > 1 AND kind != 'd' AND inode != '0' GROUP BY side, mount, inode;
        CREATE UNIQUE INDEX owner_idx ON link_owner(side, mount, inode);
        CREATE VIEW counted AS
          SELECT e.side, e.mount, e.root, e.path, e.kind, e.logical, e.links, e.alloc AS own_alloc,
                 CASE WHEN l.path IS NULL OR l.path=e.path THEN e.alloc ELSE 0 END AS bytes
            FROM entry e LEFT JOIN link_owner l
              ON l.side=e.side AND l.mount=e.mount AND l.inode=e.inode AND e.links>1 AND e.kind!='d';
    """)
    if same_key:
        # A new alias that sorts first must not turn unchanged blocks into a deletion and addition.
        db.executescript("""
            CREATE TEMP TABLE retained AS
              SELECT a.mount, a.inode, MIN(a.path) AS path FROM entry a JOIN entry b
                ON b.side=1 AND a.mount=b.mount AND a.path=b.path AND a.inode=b.inode AND a.kind=b.kind
               WHERE a.side=0 AND a.kind!='d' AND a.inode!='0' AND (a.links>1 OR b.links>1)
               GROUP BY a.mount,a.inode;
            CREATE UNIQUE INDEX retained_idx ON retained(mount,inode);
            UPDATE link_owner SET path=(SELECT r.path FROM retained r
                                        WHERE r.mount=link_owner.mount AND r.inode=link_owner.inode)
             WHERE EXISTS (SELECT 1 FROM retained r WHERE r.mount=link_owner.mount AND r.inode=link_owner.inode);
        """)


def add_parents(totals, path, mount, delta):
    while path != mount:
        path = path.rsplit("/", 1)[0] or "/"
        totals[path] = totals.get(path, 0) + delta


def volume_gaps(snapshot, mount):
    if snapshot.state == "interrupted" or "-" in snapshot.gaps:
        return {"-"}
    return next((snapshot.gaps.get(vol, set()) for vol, row in snapshot.volumes.items()
                 if row[0] == mount), {"-"})


def observed(path, gaps):
    if not gaps:
        return True
    if "-" in gaps:
        return False
    while path != "/" and path not in gaps:
        path = path.rsplit("/", 1)[0] or "/"
    return path not in gaps


def incomplete_parents(gaps):
    parents = set()
    for path in gaps - {"-"}:
        while path != "/":
            path = path.rsplit("/", 1)[0] or "/"
            parents.add(path)
    return parents


def folder_totals(db, side, mount):
    totals = {}
    query = "SELECT root,path,kind,bytes FROM counted WHERE side=? AND mount=?"
    for root, path, kind, size in db.execute(query, (side, mount)):
        add_parents(totals, path, root, size)
        if kind == "d":
            totals[path] = totals.get(path, 0) + size
    return totals


def show_tree(db, snapshot, emit=print):
    emit(f"저장 상태  {snapshot.state}  | 폴더 합계는 수집된 하위 경로의 할당량을 포함합니다.")
    unmounted(snapshot, emit)
    for mount, total, used, avail in sorted(snapshot.volumes.values()):
        emit(f"{mount}  전체 {amount(total)}  사용 {amount(used)}  가용 {amount(avail)}")
        totals = folder_totals(db, 0, mount)
        query = """SELECT path,kind,logical,own_alloc,bytes FROM counted WHERE mount=?
                    ORDER BY REPLACE(path,'/',CHAR(1))"""
        for path, kind, logical, own_alloc, accounted in db.execute(query, (mount,)):
            if kind == "d":
                emit(f"  d  합계 {amount(totals[path])}  {path}")
            else:
                link = "  (하드링크 중복)" if own_alloc != accounted else ""
                emit(f"  {kind}  할당 {amount(own_alloc)}  논리 {logical:,} B  {path}{link}")


def compare(db, before, after, limit, emit=print):
    by_mount = [{v[0]: v[1:] for v in s.volumes.values()} for s in (before, after)]
    shared = by_mount[0].keys() & by_mount[1].keys()
    emit(f"저장 상태  이전 {before.state} · 이후 {after.state}")
    for mount in sorted(by_mount[0].keys() | by_mount[1].keys()):
        if mount not in shared:
            emit(f"{mount}  {'이전' if mount in by_mount[0] else '이후'} 저장본에만 관측")
            continue
        a, b = (m[mount] for m in by_mount)
        emit(f"{mount}  사용 {amount(a[1])} → {amount(b[1])}  증감 {amount(b[1] - a[1], True)}"
             f"  | 가용 {amount(a[2])} → {amount(b[2])}")
    unmounted(after, emit)
    if before.key_id != after.key_id:
        emit("경로 비교 키가 달라 공통 고정 경로의 폴더 합계만 대조합니다. 차량이 같은지 확인하세요.")
        for mount in sorted(shared):
            a, b = (folder_totals(db, side, mount) for side in (0, 1))
            gaps = volume_gaps(before, mount) | volume_gaps(after, mount)
            parents = incomplete_parents(gaps)
            changes = ((path, b[path] - a[path]) for path in a.keys() & b.keys()
                       if path != mount and not re.search(r"/~[0-9a-f]{32}(?:/|$)", path)
                       and path not in parents and observed(path, gaps) and a[path] != b[path])
            for path, delta in heapq.nlargest(limit, changes, key=lambda item: (abs(item[1]), item[0])):
                emit(f"  고정 폴더 합계  {amount(delta, True)}  {path}")
        return
    if before.state != "complete" or after.state != "complete":
        emit("부분 수집 경로에서는 양쪽에서 확인한 파일만 비교합니다. 누락을 포함한 폴더 합계는 생략합니다.")
    for mount in sorted(shared):
        old_gaps, new_gaps = (volume_gaps(s, mount) for s in (before, after))
        gaps = old_gaps | new_gaps
        parents = incomplete_parents(gaps)
        query = """SELECT path, MIN(root), MAX(IIF(side=0,kind,NULL)), MAX(IIF(side=1,kind,NULL)),
                          SUM(IIF(side=0,bytes,0)), SUM(IIF(side=1,bytes,0)),
                          SUM(IIF(side=0,own_alloc,0)), SUM(IIF(side=1,own_alloc,0)), MAX(links)
                   FROM counted WHERE mount=? GROUP BY path"""
        directory_delta = {}
        biggest = []
        uncertain_dirs = set()
        for path, root, old_kind, new_kind, old, new, old_own, new_own, links in db.execute(query, (mount,)):
            if ((old_kind is None and not observed(path, old_gaps))
                    or (new_kind is None and not observed(path, new_gaps))):
                continue
            covered = observed(path, gaps)
            # A missing hardlink may change the representative path even outside the observed gap.
            uncertain_link = bool(gaps and links > 1 and "d" not in (old_kind, new_kind))
            if uncertain_link and (old != new or old_own != new_own):
                parent = path
                while parent != root:
                    parent = parent.rsplit("/", 1)[0] or "/"
                    uncertain_dirs.add(parent)
            delta = new - old if covered and not uncertain_link else new_own - old_own
            if uncertain_link and (old_kind is None or new_kind is None):
                continue
            if delta == 0:
                continue
            if covered and not uncertain_link:
                add_parents(directory_delta, path, root, delta)
                if path != mount and ("d" in (old_kind, new_kind)):
                    # 디렉터리 inode 자체가 차지하는 블록까지 포함한다.
                    own_delta = (new if new_kind == "d" else 0) - (old if old_kind == "d" else 0)
                    directory_delta[path] = directory_delta.get(path, 0) + own_delta
            if old_kind == "d" or new_kind == "d":
                continue
            label = "추가" if old_kind is None else "삭제" if new_kind is None else "변경"
            item = (abs(delta), path, delta, label)
            if len(biggest) < limit:
                heapq.heappush(biggest, item)
            elif item > biggest[0]:
                heapq.heapreplace(biggest, item)
        directory_delta.pop(mount, None)
        visible = ((p, d) for p, d in directory_delta.items()
                   if d and p not in uncertain_dirs and p not in parents and observed(p, gaps))
        for path, delta in heapq.nlargest(limit, visible, key=lambda x: (abs(x[1]), x[0])):
            emit(f"  폴더 합계  {amount(delta, True)}  {path}")
        for _, path, delta, label in sorted(biggest, reverse=True):
            emit(f"  파일 {label}  {amount(delta, True)}  {path}")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("before", type=Path, help="설치 전 DANPUNG-LOG 폴더, ZIP 또는 storage-tree.tsv")
    cli.add_argument("after", type=Path, nargs="?", help="설치 후 폴더, ZIP 또는 TSV. 생략하면 이전 저장본의 전체 트리를 출력")
    cli.add_argument("--top", type=int, default=12, help="파티션별 표시할 폴더와 파일 수 (기본 12)")
    args = cli.parse_args()
    if args.top < 1:
        cli.error("--top은 양의 정수여야 합니다.")
    with tempfile.TemporaryDirectory() as temp:
        db = sqlite3.connect(Path(temp) / "entries.db")
        try:
            db.execute("""CREATE TABLE entry(side INTEGER, mount TEXT, root TEXT, path TEXT, kind TEXT,
                        logical INTEGER, alloc INTEGER, inode TEXT, links INTEGER,
                        PRIMARY KEY(side,mount,path)) WITHOUT ROWID""")
            before = load_snapshot(db, 0, args.before)
            after = load_snapshot(db, 1, args.after) if args.after else None
            prepare_accounting(db, after is not None and before.key_id == after.key_id)
            if after:
                compare(db, before, after, args.top)
            else:
                show_tree(db, before)
        finally:
            db.close()


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, sqlite3.Error, zipfile.BadZipFile, NotImplementedError) as exc:
        sys.exit(f"저장공간 비교 중단 — {exc}")
