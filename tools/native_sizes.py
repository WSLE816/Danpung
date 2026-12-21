# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare the file and load sizes of two local Native ZIPs. No installation or extraction."""
from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import io
import json
from pathlib import Path
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT / "toolchain/chain")]
from d_native.elf import ArmElf, PRODUCT_SIZE_LIMITS, PF_W, PF_X, PT_LOAD
from dalvik_verify import JNI_DSOS_BY_APP
from package_format import D_LIB_MEMBER_RE


@dataclass
class Member:
    name: str
    data: bytes

    def read_bytes(self):
        return self.data


def _sha(data):
    return hashlib.sha256(data).hexdigest()


def _read(z, name, maximum):
    found = [item for item in z.infolist() if item.filename == name]
    if len(found) != 1 or found[0].flag_bits & 1 or not 0 < found[0].file_size <= maximum:
        raise ValueError(f"Missing, duplicate or oversized member {name}")
    data = z.read(found[0])
    if len(data) != found[0].file_size:
        raise ValueError(f"Truncated member {name}")
    return data


def layout(name, data):
    image = ArmElf(Member(name, data))
    stats = dict(size=len(data), sha256=_sha(data), rx=0, ro=0, writable=0, zero_fill=0,
                 users=sorted(app for app, dsos in JNI_DSOS_BY_APP.items() if name in dsos))
    for kind, off, _, _, length, memory, flags, _ in image.ph:
        if kind != PT_LOAD:
            continue
        if length > memory or (flags & PF_X and flags & PF_W):
            raise ValueError(f"Bad load segment in {name}")
        image.content(off, length)
        stats["rx" if flags & PF_X else "writable" if flags & PF_W else "ro"] += length
        stats["zero_fill"] += memory - length
    text, bss = image.sections.get(".text"), image.sections.get(".bss")
    if (not stats["rx"] or not text or not text[5] or not text[2] & 4 or text[2] & 1
            or bss and bss[1] != 8):
        raise ValueError(f"Invalid code or bss section in {name}")
    stats.update(text=text[5], bss=bss[5] if bss else 0)
    return stats


def inspect(archive):
    if not archive.is_file() or not 0 < archive.stat().st_size <= 128 * 1024 * 1024:
        raise ValueError("Review a local Native ZIP under 128 MiB")
    data = archive.read_bytes()
    with zipfile.ZipFile(io.BytesIO(data)) as usb:
        receipt = json.loads(_read(usb, "BUILD_RECEIPT.json", 4 * 1024 * 1024))
        payload = _read(usb, "packages/danpung.zip", 128 * 1024 * 1024)
    if (not isinstance(receipt, dict) or receipt.get("package_variant") != "native"
            or receipt.get("package_sha256") != _sha(payload) or not isinstance(receipt.get("members"), dict)
            or not all(isinstance(receipt.get(key), str) and receipt[key] for key in ("version", "commit"))):
        raise ValueError("Native receipt and package do not match")
    rows = {}
    with zipfile.ZipFile(io.BytesIO(payload)) as z:
        for member in z.namelist():
            if not member.startswith(("files/lib/", "bin/")):
                continue
            name = member.rsplit("/", 1)[-1] if member.startswith("files/") else member
            if name not in PRODUCT_SIZE_LIMITS:
                continue
            if member.startswith("files/") and not D_LIB_MEMBER_RE.fullmatch(member):
                raise ValueError(f"Unexpected library path {member}")
            blob = _read(z, member, 8 * 1024 * 1024)
            if name in rows or _sha(blob) != receipt["members"].get(member):
                raise ValueError(f"Duplicate or inconsistent library {name}")
            rows[name] = layout(name, blob)
    if rows.keys() != PRODUCT_SIZE_LIMITS.keys():
        raise ValueError("Missing native artifact")
    return dict(sha256=_sha(data), commit=receipt["commit"], version=receipt["version"], files=rows)


def compare(old, new):
    a, b = inspect(old), inspect(new)
    changes = {}
    for name, after in b["files"].items():
        before = a["files"][name]
        changes[name] = {k: after[k] - before[k] for k in ("size", "text", "rx", "ro", "writable", "zero_fill", "bss")}
    return {"before": a, "after": b, "delta": changes}


def markdown(report):
    lines = ["# 설치 전 네이티브 파일 비교", "",
             "단위는 바이트입니다. 괄호는 이전 설치본 대비 증감입니다. 각 열은 서로 겹칠 수 있습니다.",
             "", "| 파일 | 전체 | 코드 .text | 실행 구간 RX | 읽기 전용 R | 초기값 있는 RW | .bss | 앱 수 |",
             "|---|---:|---:|---:|---:|---:|---:|---:|"]
    for name in PRODUCT_SIZE_LIMITS:
        row, delta = report["after"]["files"][name], report["delta"][name]
        stats = [f"{row[k]:,} ({delta[k]:+,})" for k in ("size", "text", "rx", "ro", "writable", "bss")]
        count = str(len(row["users"])) if row["users"] else "독립 실행"
        lines.append("| " + " | ".join((name, *stats, count)) + " |")
    lines += ["", "RX에 코드와 읽기 전용 상수가 함께 들어갈 수 있습니다. R이 0이어도 읽기 전용 데이터가 있을 수 있습니다.",
              ".bss는 초기값을 파일에서 읽지 않는 영역입니다. 표에는 실제 상주 메모리와 익명 할당량을 포함하지 않습니다.",
              "앱 수는 현재 소스의 JNI 등록 대상입니다. 실제 실행 중인 앱 수는 다를 수 있습니다.", ""]
    for name, row in report["after"]["files"].items():
        if row["users"]:
            lines.append(f"- {name}  ·  " + ", ".join(row["users"]))
    lines += ["", "## 비교한 설치본의 SHA-256", "",
              "- 이전  ·  " + report["before"]["sha256"], "- 현재  ·  " + report["after"]["sha256"], ""]
    return "\n".join(lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    parser.add_argument("--table", type=Path, help="new UTF-8 Markdown comparison")
    args = parser.parse_args()
    try:
        result = compare(args.before, args.after)
    except (ValueError, OSError, zipfile.BadZipFile, NotImplementedError) as exc:
        parser.error(str(exc))
    if args.table:
        with args.table.open("x", encoding="utf-8", newline="\n") as out:
            out.write(markdown(result))
    print(json.dumps(result, sort_keys=True, indent=2))
