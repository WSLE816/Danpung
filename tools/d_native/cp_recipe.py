#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""CarPlay Micro-ABI v2 트램펄린의 포터 레시피와 `cp_fingerprints.rs`를 갱신한다.

순정 창 지문(anchors)은 그대로 두고 트램펄린 쪽 값만 바꾼다: feature.bin SHA-256, 표 위치,
각 지점의 진입점 오프셋, r1 RW 래치 행(미사용). carplay-core에는 OEM 로그가 켜진 60초 화면
무활동 경로의 순정 명령 창을 기호와 SHA-256으로 식별한다.

  python3 -I -B tools/d_native/cp_recipe.py --stock <순정 system 폴더> --features <cp_feature.py 출력>
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import struct

ROOT = Path(__file__).resolve().parents[2]
RECIPES = ROOT / "toolchain/native-recipes"
RUST = ROOT / "src/kr-livepatch/native-porter/src/cp_fingerprints.rs"
SOURCES = {"carplay-core": ("CORE", "libCarPlayCore.so", 1, "DCP097r3"),
           "iap2-session": ("IAP2", "libiap2session.so", 2, "DI2097r3")}
# 순정 지점 이름 -> (쓰기 종류, 트램펄린 진입점)
CORE_SITES = {
    "info": ("Branch", "cpc_stub_info"), "setup": ("Branch", "cpc_stub_setup"),
    "stream": ("Branch", "cpc_stub_stream"), "appearance": ("Call", "cpc_stub_appearance"),
    "appearance_tick": ("Call", "cpc_stub_appearance_tick"),
    "nav_copy_full": ("Call", "cpc_stub_nav_copy"), "nav_copy_partial": ("Call", "cpc_stub_nav_copy"),
}
IAP2_SITES = {
    "value": ("Branch", "theme_value"), "group": ("Branch", "theme_group"),
    "features": ("Branch", "theme_features"),
    "lane_guidance": ("Handler", "lane_guidance_notify"), "theme_start": ("Handler", "theme_notify"),
}
INACTIVE_LOG_STOCK = bytes.fromhex("cff6ff74")  # movt r4, #0xffff


def digest(data):
    return hashlib.sha256(data).hexdigest()


def fmt(value):
    return json.dumps(value, ensure_ascii=False)


class Elf:
    def __init__(self, data):
        self.data = data
        shoff = struct.unpack_from("<I", data, 32)[0]
        shnum, shstr = struct.unpack_from("<HH", data, 48)
        rows = [struct.unpack_from("<10I", data, shoff + 40 * i) for i in range(shnum)]

        def name(off):
            return data[off:data.index(0, off)].decode()
        self.sections = {name(rows[shstr][4] + r[0]): r for r in rows}
        dynsym, names = self.sections[".dynsym"], self.sections[".dynstr"][4]
        self.symbols = {}
        for pos in range(dynsym[4], dynsym[4] + dynsym[5], 16):
            n = name(names + struct.unpack_from("<I", data, pos)[0])
            value, size, info, _, index = struct.unpack_from("<IIBBH", data, pos + 4)
            if n and index:
                self.symbols[n] = (value, size, info & 15)
        self.relocated = set()
        for section in (".rel.plt", ".rel.dyn"):
            sec = self.sections[section]
            for pos in range(sec[4], sec[4] + sec[5], 8):
                self.relocated.add(struct.unpack_from("<I", data, pos)[0])

    def owner(self, va):
        found = [n for n, (v, size, kind) in self.symbols.items()
                 if kind == 2 and (v & ~1) <= va < (v & ~1) + size]
        assert len(found) == 1, found
        return found[0]


def inactive_site(stock):
    elf = Elf(stock)
    text = elf.sections[".text"]
    va, size, _ = elf.symbols["AirPlayReceiverSessionScreen_ProcessFrames"]
    begin = (va & ~1) - text[3] + text[4]
    matches = []
    for at in range(begin + 14, begin + size - 21, 2):
        if stock[at:at + 4] != INACTIVE_LOG_STOCK:
            continue
        window = stock[at-14:at] + bytes(4) + stock[at+4:at+22]
        if digest(window) == "2ae3ff4019cdbe9592c677ce3a81c51fd56fc761a4862cb2394b6ec5066d928e":
            matches.append(at)
    if len(matches) != 1:
        raise ValueError("화면 무활동 로그 창이 순정 기호 안에서 유일해야 함")
    return matches[0]


def inactive_log_anchor(elf):
    """build_cp_fingerprints.py와 같은 규칙: 36 B 창, 지점 4 B와 재배치 워드만 가린다."""
    text = elf.sections[".text"]
    at = inactive_site(elf.data)
    start, length = at - 14, 36
    mask = [i - start for i in range(start, start + length)
            if at <= i < at + 4 or ((text[3] + i - text[4]) & ~3) in elf.relocated]
    stable = bytes(0 if i in mask else elf.data[start + i] for i in range(length))
    tag = next(i for i in range(length) if i not in mask)
    owner = elf.owner(text[3] + at - text[4])
    value, size, _ = elf.symbols[owner]
    if not ((value & ~1) <= text[3] + start - text[4] and text[3] + start - text[4] + length <= (value & ~1) + size):
        raise SystemExit("cp_recipe: 창이 소유 함수 밖")
    rule = dict(name="link_inactive_log", section=".text", symbol=owner, width=length,
                site_in_window=14, masked_bytes=mask, sha256=digest(stable), required_matches=1)
    rust = ("Anchor { label:%s, section:%s, owner:%s, back:%d, len:%d, mask:&%s, tag:(%d,%d), sha:%s }"
            % (fmt("link_inactive_log"), fmt(".text"), fmt(owner), 14, length, str(mask), tag, stable[tag],
               fmt(digest(stable))))
    site = dict(width=4, before_sha256=digest(INACTIVE_LOG_STOCK))
    return rule, rust, site


def mask_new_site(elf, rule, at):
    """새 지점을 덮는 기존 함수 전체 창(back 0, 소유 함수 시작)에 지점 4 B를 가림 목록으로 더한다."""
    if rule["site_in_window"] != 0 or not rule["symbol"]:
        return None
    text = elf.sections[".text"]
    value, size, _ = elf.symbols[rule["symbol"]]
    start = (value & ~1) - text[3] + text[4]
    if rule["width"] != size or not (start <= at and at + 4 <= start + rule["width"]):
        return None
    mask = sorted(set(rule["masked_bytes"]) | {at - start + i for i in range(4)})
    stable = bytes(0 if i in mask else elf.data[start + i] for i in range(rule["width"]))
    original = bytes(0 if i in rule["masked_bytes"] else elf.data[start + i] for i in range(rule["width"]))
    if digest(original) != rule["sha256"]:
        raise SystemExit(f"cp_recipe: {rule['name']} 순정 지문 불일치")
    rule["masked_bytes"] = mask
    rule["sha256"] = digest(stable)
    tag = next(i for i in range(rule["width"]) if i not in mask)
    return ("Anchor { label:%s, section:%s, owner:%s, back:%d, len:%d, mask:&%s, tag:(%d,%d), sha:%s }"
            % (fmt(rule["name"]), fmt(rule["section"]), fmt(rule["symbol"]), 0, rule["width"], str(mask), tag,
               stable[tag], fmt(rule["sha256"])))


def stub_operation(kind, symbols, name, handler_target=None):
    value = symbols["stubs"][name]
    if kind == "Handler":
        return "Write::Handler(%d,%s)" % (value, fmt(handler_target))
    return "Write::%s(%d)" % (kind, value & ~1)


def rust_blocks(text):
    """기존 생성 파일에서 레시피별 Anchor 줄 목록과 IMPORTS 꼬리를 꺼낸다."""
    blocks = {}
    for prefix in ("CORE", "IAP2"):
        body = text.split(f"pub(super) static {prefix}:Recipe = Recipe {{", 1)[1].split("\n};", 1)[0]
        anchors = re.findall(r"^        (Anchor \{.*\}),$", body.split("    sites:&[", 1)[0], re.M)
        blocks[prefix] = anchors
    tail = "pub(super) const IMPORTS" + text.split("pub(super) const IMPORTS", 1)[1]
    return blocks, tail


def update(stock, features):
    text = RUST.read_text(encoding="utf-8")
    anchors_rust, tail = rust_blocks(text)
    pending = []
    out = ["//! Generated by tools/build_cp_fingerprints.py from reviewed stock and feature build;",
           "//! r2 Micro-ABI v2 trampoline fields updated by tools/d_native/cp_recipe.py.",
           "use super::{Anchor, Binding, Recipe, Site, Write};"]
    for feature, (prefix, soname, target, label) in SOURCES.items():
        path = RECIPES / feature / "recipe.json"
        recipe = json.loads(path.read_bytes())
        symbols = json.loads((features / feature / "symbols.json").read_bytes())
        payload = (features / feature / "feature.bin").read_bytes()
        if digest(payload) != symbols["sha256"]:
            raise SystemExit(f"cp_recipe: {feature} feature.bin 불일치")
        elf = Elf((stock / "lib" / soname).read_bytes())
        names = [a["name"] for a in recipe["anchors"]]
        rust_anchors = anchors_rust[prefix]
        if len(rust_anchors) != len(names):
            raise SystemExit(f"cp_recipe: {feature} 지문 개수 불일치")
        if prefix == "CORE" and "link_inactive_log" not in names:
            rule, line, site = inactive_log_anchor(elf)
            recipe["anchors"].append(rule)
            rust_anchors.append(line)
            names.append(rule["name"])
            recipe["sites"].append(dict(anchor=len(names) - 1, **site, operation=""))
            at = inactive_site(elf.data)
            covered = 0
            for i, existing in enumerate(recipe["anchors"][:-1]):
                line = mask_new_site(elf, existing, at)
                if line:
                    rust_anchors[i] = line
                    covered += 1
            if covered != 1:
                raise SystemExit(f"cp_recipe: 무활동 로그 지점을 덮는 함수 전체 창 {covered}개")
        for site in recipe["sites"]:
            name = names[site["anchor"]]
            if prefix == "CORE":
                kind, stub = CORE_SITES.get(name, ("Call", "cpc_stub_" + name))
                site["operation"] = stub_operation(kind, symbols, stub)
            elif name in IAP2_SITES:
                kind, stub = IAP2_SITES[name]
                handler = re.search(r'Handler\(\d+,"([^"]+)"\)', site["operation"])
                site["operation"] = stub_operation(kind, symbols, stub, handler and handler.group(1))
        recipe["payload_sha256"] = symbols["sha256"]
        recipe["table_in_payload"] = symbols["table"]
        recipe["table_bindings"] = ["unused" if b == "rw" else b for b in recipe["table_bindings"]]
        encoded = (json.dumps(recipe, ensure_ascii=False, indent=2) + "\n").encode()
        pending.append((path, encoded))
        kinds = []
        for entry in recipe["table_bindings"]:
            if entry == "unused":
                kinds.append("Binding::Unused")
            elif entry.startswith("@"):
                name, delta = entry[1:].split("+")
                alias = {"command_worker": "appearance event completion ABI"}.get(name, name)
                kinds.append("Binding::Anchor(%d,%s)" % (names.index(alias), delta))
            else:
                locator, name = entry.split(":")
                n, *offset = name.split("+")
                add = int(offset[0], 0) if offset else 0
                kinds.append("Binding::%s(%s%s)" % ({"plt": "Plt", "got": "Got", "sym": "Symbol"}[locator], fmt(n),
                                                     "," + str(add) if locator == "sym" else ""))
        sites = ["Site { anchor:%d, len:%d, before:%s, write:%s }" % (s["anchor"], s["width"], fmt(s["before_sha256"]),
                                                                       s["operation"].replace("Write::Bytes([", "Write::Bytes(&["))
                 for s in recipe["sites"]]
        out += [f"pub(super) static {prefix}:Recipe = Recipe {{", f"    soname:{fmt(soname)},",
                f"    spec_sha:{fmt(digest(encoded))},",
                f"    sha:{fmt(symbols['sha256'])}, table:{symbols['table']}, target:{target}, build:b{fmt(label)},",
                "    anchors:&[", *["        " + x + "," for x in rust_anchors], "    ],",
                "    sites:&[", *["        " + x + "," for x in sites], "    ],",
                "    bindings:&[", *["        " + x + "," for x in kinds], "    ],", "};"]
        print(f"{feature} recipe {digest(encoded)} payload {symbols['sha256']}")
    for path, encoded in pending:
        path.write_bytes(encoded)
    RUST.write_bytes(("\n".join(out) + "\n" + tail).encode())


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument("--stock", type=Path, required=True, help="lib/libCarPlayCore.so가 있는 system 폴더")
    cli.add_argument("--features", type=Path, required=True)
    args = cli.parse_args()
    update(args.stock.resolve(), args.features.resolve())
