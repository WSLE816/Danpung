#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""포터가 만든 CarPlay 2종 ELF를 레시피와 독립적으로 대조한다(수준 ② 정적 검사).

- 추가 RX PT_LOAD = 변환된 GNU_STACK, 크기 = feature.bin, 말미 -32 B DTrampolineFooter(DPTRMP02)
- RW PT_LOAD p_memsz 증가분 = 8 B 정렬 + 32 B DAnchorV2, anchor_rel_off가 그 앵커를 가리킴
- 표 각 행이 레시피 결속 대상(순정 동적 기호·GOT·PLT·창 위치)을 가리킴(미사용 행 0)
- 각 지점이 트램펄린 진입점으로 가는 Thumb BL/B.W(또는 R_ARM_RELATIVE 처리기 주소)
- 레시피가 허용한 지점·헤더·추가 구간 밖의 모든 바이트는 순정과 일치

  python3 -I -B tools/d_native/cp_verify.py --stock <system> --output <포터 출력 폴더> --features <cp_feature 출력>
"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import sys
import re


ROOT = Path(__file__).resolve().parents[2]
if __package__:
    from .cp_recipe import Elf
else:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from cp_recipe import Elf

SONAMES = {"carplay-core": ("libCarPlayCore.so", 1, b"DCP097r3"), "iap2-session": ("libiap2session.so", 2, b"DI2097r3")}


def fail(message):
    raise SystemExit("cp_verify: " + message)


def u32(data, pos):
    return struct.unpack_from("<I", data, pos)[0]


def phdrs(data):
    phoff, = struct.unpack_from("<I", data, 28)
    phnum, = struct.unpack_from("<H", data, 44)
    return [(phoff + 32 * i, struct.unpack_from("<8I", data, phoff + 32 * i)) for i in range(phnum)]


def thumb_target(data, at):
    hi, lo = struct.unpack_from("<HH", data, at)
    if hi & 0xf800 != 0xf000 or lo & 0xc000 != 0xc000 and lo & 0xd000 != 0x9000:
        return None
    s = hi >> 10 & 1
    imm = (s << 24 | (1 ^ s ^ (lo >> 13 & 1)) << 23 | (1 ^ s ^ (lo >> 11 & 1)) << 22
           | (hi & 1023) << 12 | (lo & 2047) << 1)
    kind = "Call" if lo & 0xd000 == 0xd000 else "ArmCall" if lo & 0xd001 == 0xc000 else "Branch"
    return kind, at + 4 + imm - (s << 25)


def bindings(data):
    """build_cp_fingerprints.py와 같은 규칙의 sym:/plt:/got: 주소."""
    shoff = u32(data, 32)
    shnum, shstr = struct.unpack_from("<HH", data, 48)
    rows = [struct.unpack_from("<10I", data, shoff + 40 * i) for i in range(shnum)]

    def name(off):
        return data[off:data.index(0, off)].decode()
    sections = {name(rows[shstr][4] + r[0]): r for r in rows}
    dynsym, strings = sections[".dynsym"], sections[".dynstr"][4]
    names, result = [], {}
    for pos in range(dynsym[4], dynsym[4] + dynsym[5], 16):
        n = name(strings + u32(data, pos))
        names.append(n)
        value, _size, _info, _other, index = struct.unpack_from("<IIBBH", data, pos + 4)
        if n and index:
            result["sym:" + n] = value
    for section, kind in ((".rel.plt", "plt"), (".rel.dyn", "got")):
        sec = sections[section]
        for i, pos in enumerate(range(sec[4], sec[4] + sec[5], 8)):
            where, info = struct.unpack_from("<II", data, pos)
            if kind == "plt" or info & 255 == 21:
                result[kind + ":" + names[info >> 8]] = sections[".plt"][3] + 20 + 12 * i if kind == "plt" else where
    return result


def matches_anchor(elf, rule, at):
    sec = elf.sections[rule["section"]]
    start = at - rule["site_in_window"]
    end = start + rule["width"]
    if start < sec[4] or end > sec[4] + sec[5]:
        return False
    if rule["symbol"]:
        val, size, kind = elf.symbols[rule["symbol"]]
        owner = (val & ~int(kind == 2)) - sec[3] + sec[4]
        if not owner <= at < owner + size:
            return False
    window = bytearray(elf.data[start:end])
    for i in rule["masked_bytes"]:
        window[i] = 0
    return hashlib.sha256(window).hexdigest() == rule["sha256"]


def verify(feature, stock, out, payload, symbols, recipe):
    soname, target, label = SONAMES[feature]
    before, after = phdrs(stock), phdrs(out)
    if len(before) != len(after):
        fail(f"{feature}: PHDR 개수 변경")
    changed = [(i, b, a) for i, ((_, b), (_, a)) in enumerate(zip(before, after)) if b != a]
    stack = [i for i, (_, p) in enumerate(before) if p[0] == 0x6474e551]
    rw = [i for i, (_, p) in enumerate(before) if p[0] == 1 and p[6] == 6]
    if len(stack) != 1 or len(rw) != 1 or {c[0] for c in changed} != {stack[0], rw[0]}:
        fail(f"{feature}: 변경된 PHDR {[c[0] for c in changed]}")
    seg = after[stack[0]][1]
    va = seg[2]
    if seg[0] != 1 or seg[6] != 5 or seg[1] != va or seg[4] != seg[5] or seg[4] != len(payload) or va % 4096:
        fail(f"{feature}: 추가 RX PT_LOAD {seg}")
    old_rw, new_rw = before[rw[0]][1], after[rw[0]][1]
    anchor = (old_rw[2] + old_rw[5] + 7) & ~7
    if new_rw[:5] + new_rw[6:] != old_rw[:5] + old_rw[6:] or old_rw[2] + new_rw[5] != anchor + 32:
        fail(f"{feature}: RW p_memsz 증가가 32 B 앵커가 아님 {old_rw[5]:#x}->{new_rw[5]:#x}")
    if anchor + 32 > va:
        fail(f"{feature}: 앵커가 RX와 겹침")
    code = out[va:va + len(payload)]
    if len(out) != va + len(payload) or any(out[len(stock):va]):
        fail(f"{feature}: 파일 꼬리 배치")
    footer = len(payload) - 32
    magic, abi, tid, build, table_rel, anchor_rel = struct.unpack_from("<8sII8sii", code, footer)
    if (magic, abi, tid, build) != (b"DPTRMP02", 2, target, label):
        fail(f"{feature}: 푸터 머리")
    if footer + table_rel != recipe["table_in_payload"] or va + footer + anchor_rel != anchor:
        fail(f"{feature}: 푸터 오프셋 {table_rel} {anchor_rel}")
    table = recipe["table_in_payload"]
    # 표·푸터 꼬리 외 트램펄린 바이트는 feature.bin 그대로
    words = len(recipe["table_bindings"])
    if code[table + 4 * words:footer + 28] != payload[table + 4 * words:footer + 28] or code[:table] != payload[:table]:
        fail(f"{feature}: 트램펄린 본문 변조")
    elf = Elf(stock)
    addresses = bindings(stock)
    named = {a["name"]: a for a in recipe["anchors"]}
    for i, entry in enumerate(recipe["table_bindings"]):
        value = struct.unpack_from("<i", code, table + 4 * i)[0]
        if entry == "unused":
            if value:
                fail(f"{feature}: 미사용 행 {i} != 0")
            continue
        if entry.startswith("@"):
            name, delta = entry[1:].split("+")
            rule = named["appearance event completion ABI" if name == "command_worker" else name]
            sec = elf.sections[rule["section"]]
            site = va + table + value - int(delta, 0) - sec[3] + sec[4]
            if not matches_anchor(elf, rule, site):
                fail(f"{feature}: 표 행 {i}의 순정 창 불일치")
            continue
        base, _, add = entry.partition("+")
        if (va + table + value) & 0xffffffff != addresses[base] + int(add or "0", 0):
            fail(f"{feature}: 표 행 {i} {entry} 불일치")
    diff = {i for i in range(len(stock)) if stock[i] != out[i]}
    allowed = set()
    for index, _, _ in changed:
        ph = after[index][0]
        allowed.update(range(ph, ph + 32))
    hooks = 0
    byte_sites = 0
    for site in recipe["sites"]:
        rule = recipe["anchors"][site["anchor"]]
        width = site["width"]
        candidates = {i - back for i in diff - allowed for back in range(width) if i >= back}
        hits = [at for at in candidates if matches_anchor(elf, rule, at)
                and hashlib.sha256(stock[at:at + width]).hexdigest() == site["before_sha256"]]
        if len(hits) != 1:
            fail(f"{feature}: {rule['name']} 순정 지점 {len(hits)}개")
        at = hits[0]
        allowed.update(range(at, at + width))
        operation = site["operation"]
        if operation.startswith("Write::Bytes("):
            value = bytes(json.loads(operation[operation.index("["):operation.rindex("]") + 1]))
            if out[at:at + width] != value:
                fail(f"{feature}: {rule['name']} 바이트 불일치")
            byte_sites += 1
            continue
        kind, offset = re.match(r"Write::(\w+)\((\d+)", operation).groups()
        target_va = va + int(offset)
        if int(offset) & ~1 not in {v & ~1 for v in symbols["stubs"].values()}:
            fail(f"{feature}: {rule['name']} 트램펄린 진입점 불일치")
        sec = elf.sections[rule["section"]]
        if kind == "Handler":
            correct = u32(out, at) == target_va
        else:
            decoded = thumb_target(out, at)
            correct = decoded is not None and (decoded[0], decoded[1] - sec[4] + sec[3]) == (kind, target_va)
        if not correct:
            fail(f"{feature}: {rule['name']} {kind} 불일치")
        hooks += 1
    if diff - allowed:
        fail(f"{feature}: 레시피 지점 밖의 순정 바이트 변경")
    return {"output_size": len(out), "output_sha256": hashlib.sha256(out).hexdigest(),
            "output_md5": hashlib.md5(out).hexdigest(), "segment_va": va, "anchor_va": anchor,
            "hooks": hooks, "byte_sites": byte_sites}


def main():
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument("--stock", type=Path, required=True)
    cli.add_argument("--output", type=Path, required=True)
    cli.add_argument("--features", type=Path, required=True)
    args = cli.parse_args()
    report = {}
    for feature, (soname, _, _) in SONAMES.items():
        recipe = json.loads((ROOT / "toolchain/native-recipes" / feature / "recipe.json").read_bytes())
        symbols = json.loads((args.features / feature / "symbols.json").read_bytes())
        payload = (args.features / feature / "feature.bin").read_bytes()
        if hashlib.sha256(payload).hexdigest() != recipe["payload_sha256"]:
            fail(f"{feature}: feature.bin과 레시피 SHA 불일치")
        report[feature] = verify(feature, (args.stock / "lib" / soname).read_bytes(),
                                 (args.output / soname).read_bytes(), payload, symbols, recipe)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
