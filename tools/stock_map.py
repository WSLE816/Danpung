# SPDX-License-Identifier: GPL-3.0-or-later
"""Read-only comparison of a reviewed Stock Extractor system folder or ZIP.

The 22 component identities are independent of installation and runtime
health. Nothing is extracted, executed, transmitted or added to a profile.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from contextlib import contextmanager
import hashlib
import html
import json
import os
from pathlib import Path
import re
import stat
import struct
import sys
import zipfile
import zlib

if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

if __package__:
    from .stock_references import OFFICIAL_PROFILES, profiles
else:
    from stock_references import OFFICIAL_PROFILES, profiles

MAX_COMPONENT = 32 * 1024 * 1024
MAX_ZIP = 512 * 1024 * 1024
FEATURE = "onebin/{model}/featurexml.cfg"
PHONE = "app/PhoneProjection.odex"


def _snapshot(p: Path, relative: str) -> bytes | None:
    """Only expected regular files, no junctions or links below the chosen root."""
    for name in ("", *relative.split("/")):
        if name:
            p = p / name
        s = p.lstat()
        if stat.S_ISLNK(s.st_mode) or getattr(s, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
            return None
    if not stat.S_ISREG(s.st_mode) or not 0 < s.st_size <= MAX_COMPONENT:
        return None
    with p.open("rb") as f:
        # Compare like APIs. On Windows lstat and fstat can use different
        # definitions of ctime (creation vs metadata change).
        start = os.fstat(f.fileno())
        if not os.path.samestat(s, start) or start.st_size != s.st_size:
            return None
        data = f.read(s.st_size + 1)
        end = os.fstat(f.fileno())
    now = p.lstat()
    if (len(data) != s.st_size or not os.path.samestat(s, now)
            or any((a.st_size, a.st_mtime_ns, a.st_ctime_ns) != (b.st_size, b.st_mtime_ns, b.st_ctime_ns)
                   for a, b in ((start, end), (s, now)))):
        return None
    return data


@contextmanager
def _source(p: Path, expected):
    if p.is_dir():
        yield lambda rel: _snapshot(p, rel)
        return
    if p.is_symlink() or not p.is_file() or p.stat().st_size > MAX_ZIP:
        raise ValueError("확인할 수 없는 입력 경로 또는 크기입니다.")
    with zipfile.ZipFile(p) as archive:
        if len(archive.infolist()) > 4096:
            raise ValueError("추출 ZIP의 항목 수를 확인하세요.")
        parts = defaultdict(list)
        roots = set()
        for item in archive.infolist():
            path = item.orig_filename
            if (path != item.filename or "\\" in path or path.startswith("/") or ":" in path
                    or any(x in ("", ".", "..") for x in path.rstrip("/").split("/"))):
                raise ValueError("ZIP 내부 경로를 확인하세요.")
            if item.is_dir():
                continue
            if path in expected:
                prefix, rel = "", path
            else:
                head, mark, rel = ("/" + path).rpartition("/system/")
                if not mark or rel not in expected:
                    continue
                prefix = head + mark
            roots.add(prefix)
            parts[rel].append(item)
        if len(roots) > 1:
            raise ValueError("ZIP에 여러 추출본이 있습니다. 한 번에 한 폴더를 비교하세요.")

        def original(relative):
            group = parts.get(relative, ())
            if len(group) != 1:
                return None
            item = group[0]
            if (stat.S_IFMT(item.external_attr >> 16) not in (0, stat.S_IFREG)
                    or item.flag_bits & 1 or not 0 < item.file_size <= MAX_COMPONENT
                    or item.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED)):
                return None
            with archive.open(item) as stream:
                data = stream.read(item.file_size + 1)
            return data if len(data) == item.file_size else None

        yield original


def _dex(blob: bytes) -> bytes | None:
    """Do not interpret bytes outside the verified bounds of an original KitKat ODEX."""
    if len(blob) < 40 or not blob.startswith(b"dey\n036\0"):
        return None
    pos, size, dep, ndep, opt, nopt, _, checksum = struct.unpack_from("<8I", blob, 8)
    if not (112 <= size <= 8 * 1024 * 1024 and
            40 <= pos < pos + size <= dep < dep + ndep <= opt <= opt + nopt <= len(blob)):
        return None
    if zlib.adler32(blob[dep:opt+nopt]) != checksum:
        return None
    dex = blob[pos:pos+size]
    if (dex[:8] != b"dex\n035\0" or len(dex) != struct.unpack_from("<I", dex, 32)[0]
            or zlib.adler32(dex[12:]) != struct.unpack_from("<I", dex, 8)[0]):
        return None
    return dex


def _phone(dex: bytes) -> list[int] | None:
    """All 11 typed declarations must match. This does not predict the live choice."""
    if __package__:
        from . import port_neev040_reflection as pp
    else:
        import port_neev040_reflection as pp
    if len(dex) > 4 * 1024 * 1024:
        return None
    try:
        image = pp.DexImage(dex, source="PhoneProjection")
        if any(name.startswith(("Lkr/danpung/", "Lcom/ev6/cpwl/")) for name in image.classes):
            return None
        if not {pp.SERVICE, pp.STATUS} <= image.classes.keys():
            return None

        def exists(owner, name, descriptor):
            cls = image.classes.get(owner)
            if cls is None:
                return False
            method = descriptor.startswith("(")
            f = (cls.methods if method else cls.fields).get((name, descriptor))
            return f is not None and (f.access_flags & 8) == 0 and (not method or f.access_flags & 1)

        return [layout for layout in (39, 40, 139, 140, 240)
                for names in (pp.phone_member_names(layout),)
                if all(exists(owner, names[old], typ) for old, (_, owner, typ) in pp.MEMBERS.items())]
    except (ArithmeticError, KeyError, IndexError, RuntimeError, ValueError, struct.error):
        return None


def _identity(blob):
    return len(blob), hashlib.sha256(blob).hexdigest()


def _references(stock_root=None):
    files, payloads = defaultdict(dict), defaultdict(dict)
    for key, (label, profile) in zip(OFFICIAL_PROFILES.values(), profiles(), strict=True):
        for rel, spec in profile["stock"].items():
            target = FEATURE if rel == FEATURE.format(model=profile["model"]) else rel
            identity = (spec["size"], spec["sha256"])
            files[target][label] = identity
            if stock_root is None or not rel.endswith(".odex"):
                continue
            try:
                blob = _snapshot(stock_root / key / "system", rel)
            except OSError:
                continue
            if blob and _identity(blob) == identity and (dex := _dex(blob)) is not None:
                payloads[target][label] = _identity(dex)
    if len(files) != 22 or any(len(r) != len(OFFICIAL_PROFILES) for r in files.values()):
        raise ValueError("등록 프로필의 구성품 목록이 서로 다릅니다.")
    return files, payloads


def _compare(blob, reference, table):
    matches = []
    if blob:
        identity = _identity(blob)
        matches = sorted(k for k, v in table.items() if v == identity)
    state = "unknown" if not blob or reference not in table else "match" if reference in matches else "different"
    return {"state": state, "matches": matches}


def compare(source: Path, reference: str, *, stock_root: Path | None = None):
    if not re.fullmatch(r"[A-Z0-9]{2,16}\.V[0-9]{3}", reference):
        raise ValueError("비교 기준은 NEEV.V040 형식으로 지정하세요.")
    model = reference.split(".")[0].lower() + "_kr"
    files, payloads = _references(stock_root)
    rows = []
    expected = {key.format(model=model) for key in files}
    with _source(source, expected) as read:
        for key in sorted(files):
            rel = key.format(model=model)
            try:
                blob = read(rel)
            except (OSError, zipfile.BadZipFile, zlib.error, EOFError):
                blob = None
            row = {"component": Path(rel).name, **_compare(blob, reference, files[key])}
            if key.endswith(".odex"):
                dex = _dex(blob) if blob else None
                if stock_root is not None:
                    row["dex"] = _compare(dex, reference, payloads[key])
                if key == PHONE:
                    row["declarations"] = _phone(dex) if dex else None
            rows.append(row)
    counts = Counter(row["state"] for row in rows)
    return {"reference": reference, "registered": reference in files[PHONE],
            "counts": {k: counts[k] for k in ("match", "different", "unknown")}, "components": rows}


def render(report):
    names = {"match": "일치", "different": "다름", "unknown": "미확인"}
    totals = "　".join(f"{names[k]} {report['counts'][k]}" for k in names)
    base = report["reference"] + ("　기준 자료 없음" if not report["registered"] else "")
    lines = ["""<!doctype html><html lang="ko"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>단풍 순정 구성품 대조</title>
<style>
*{box-sizing:border-box}body{background:#f2f5f7;color:#19333c;margin:0;font:16px/1.6 system-ui,sans-serif}
main{max-width:1130px;margin:auto;padding:4vw}article{overflow:auto;background:white;border-radius:16px}
h1{margin:0;font-size:clamp(24px,3vw,36px)}b{color:#136555}
table{width:100%;border-collapse:collapse;text-align:left;font-size:14px}th,td{padding:12px 16px;border-bottom:1px solid #e4e9ea}
th{background:#153745;color:white}th:nth-child(2){min-width:94px}td:first-child{font-weight:600}
.match{color:#006956}.different{color:#ab4018;background:#fff3de}.unknown{color:#505e6e}
</style><main><h1>순정 구성품 대조</h1>""",
        f"<p><b>{html.escape(base)}</b>　{totals}</p>",
        "<p>파일 크기와 SHA-256을 함께 비교합니다. 같은 파일을 여러 차종이 공유할 수 있습니다. "
        "이 표는 차종이나 설치 가능 여부를 판정하지 않습니다.</p>",
        "<article><table><thead><tr><th>구성품</th><th>기준 대비</th><th>같은 파일이 등록된 조합</th>"
        "<th>내부 DEX</th></tr></thead><tbody>"]
    layouts = None
    for row in report["components"]:
        if "declarations" in row:
            layouts = row["declarations"]
        peers = ", ".join(row["matches"]) or "—"
        dex = row.get("dex", {})
        state = row["state"]
        lines.append(f'<tr><td>{html.escape(row["component"])}</td><td class="{state}">{names[state]}</td>'
                     f'<td>{html.escape(peers)}</td><td>{names.get(dex.get("state"), "—")}</td></tr>')
    pp = "미확인" if layouts is None else "일치하는 조합 없음" if not layouts else ", ".join(map(str, layouts))
    lines += ["</tbody></table></article>", f"<p><b>폰 프로젝션의 11개 선언과 일치하는 형식</b>　{pp}</p>",
              "<p>형식 번호는 내부 이름 조합이며 펌웨어 버전을 뜻하지 않습니다. 실제 선택은 차량의 무결성 진단에서 확인하세요. "
              "내부 DEX 대조는 원본 기준 폴더를 지정한 경우에만 표시됩니다.</p></main></html>"]
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Stock Extractor system/ folder or one ZIP")
    parser.add_argument("--reference", required=True, help="e.g. NEEV.V040 or CVEV.V039")
    parser.add_argument("--stock-root", type=Path, help="optional reviewed stock/ tree for inner DEX comparison")
    parser.add_argument("--html", type=Path, help="save a new standalone local comparison sheet")
    args = parser.parse_args()
    try:
        report = compare(args.source, args.reference, stock_root=args.stock_root)
        if args.html:
            with args.html.open("x", encoding="utf-8", newline="\n") as output:
                output.write(render(report))
        print(json.dumps(report, ensure_ascii=True, indent=2))
    except (OSError, ValueError, zipfile.BadZipFile):
        parser.error("확인할 수 있는 순정 폴더나 ZIP, 비교 기준, 새 출력 경로를 지정하세요.")


if __name__ == "__main__":
    main()
