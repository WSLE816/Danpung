"""Stages 10-12: 네이티브 ARM ELF32 빌드 (aanav-native, cpcore-native, iap2-native)."""
from __future__ import annotations

from pathlib import Path
import runpy
import shutil
import struct

from common import (
    PROFILE_DIR,
    ROOT,
    SPECS_DIR,
    ToolEnv,
    create_lpd,
    hexint,
    md5_bytes,
    read_json,
    require,
    run_cmd,
    sha256_bytes,
    write_json,
)
from native_asm import apply_recipe, assemble, assembler_path
from private_vault import native_plans_dir

# V039 reference locations only for clean-room generation. The vehicle porter
# discovers each call in its owning symbol using masked structural fingerprints.
NAV_AUDIO_CALLS = {
    "nav_alloc": 0x15fd2, "nav_initialized": 0x11684, "nav_begin": 0x163e8,
    "nav_copy_full": 0x164e8, "nav_copy_partial": 0x16560, "nav_short": 0x166b4,
    "nav_reset": 0x16202, "nav_free": 0x15f02,
    "nav_signal": 0x1631a, "nav_wait": 0x150f6,
}
SCREEN_LINK_CALLS = {
    "screen_header": 0x14856, "screen_body": 0x148a0,
    "link_timer_end": 0xf80c, "link_offer": 0xf494, "link_begin": 0xf4c2, "link_bind": 0xc1f4,
    "link_result": 0xc240, "link_final": 0xf13e,
    "link_ka_init": 0x8728, "link_ka_active": 0xda58, "link_ka_idle": 0xda14,
    "link_lp": 0x1225e, "link_disconnect": 0x81c8, "link_died": 0xa072,
    "link_teardown_in": 0xaaf8, "link_teardown_out": 0xab02,
    "link_rtsp": 0xa2c8, "link_audio": 0xe6d4, "link_frame": 0x14976,
    "link_inactive": 0x1481e,
}


def _assemble_slots(image: bytes, spec: dict, tools: ToolEnv) -> bytes:
    recipe_root = (ROOT / "toolchain/native-recipes").resolve()
    recipe = (recipe_root / spec["asm_recipe"]).resolve()
    require(recipe.is_relative_to(recipe_root), "native assembly recipe outside source tree")
    require(tools.arm_bin_dir is not None, "ARM binutils 어셈블러(arm-linux-gnueabi-as 또는 arm-none-eabi-as)가 필요합니다.")
    return apply_recipe(image, recipe, assembler=tools.arm_tool("as"))


# Single build spec (C-06): the same file ships as the outer USB source/native-porter/BUILD.json, so the
# flags below and an independent rebuild from source/ alone cannot drift apart.
SOURCE_BUILD = ROOT / "toolchain/native-source/BUILD.json"


def _source_build(feature: str) -> dict:
    return read_json(SOURCE_BUILD)["features"][feature]


def _source_path(feature: str, name: str) -> Path:
    return ROOT / _source_build(feature)["files"][name]


def _zig_compile(tools: ToolEnv, feature: str, build_dir: Path, out_dir: Path, env: dict) -> list[Path]:
    build = read_json(SOURCE_BUILD)
    spec = build["features"][feature]
    cfg, files = spec["zig_cc"], spec["files"]
    src = build_dir / "source"
    src.mkdir()
    require(cfg["include"] == ["."], f"{feature}: unsupported BUILD.json include paths")
    for name, path in files.items():
        require(Path(name).name == name, f"{feature}: invalid source member {name}")
        shutil.copyfile(ROOT / path, src / name)
    objs: list[Path] = []
    for unit in cfg["units"]:
        name = unit["source"]
        stem = Path(name).stem
        defines = [f'-D{key}="{ROOT / files[value]}"' for key, value in unit.get("defines", {}).items()]
        obj = build_dir / f"{stem}.o"
        if name.endswith(".rs"):
            command = runpy.run_path(str(SOURCE_BUILD.with_name("build.py")))["rust_object"]
            run_cmd(command(build["toolchain"], src / name, obj), log_path=out_dir / f"rust-{stem}.log", env=env)
            objs.append(obj)
            continue
        run_cmd([
            tools.zig, "cc", *cfg["flags"], "-I", src, *defines,
            "-c", src / name, "-o", obj,
        ], log_path=out_dir / f"zig-{stem}.log", env=env)
        objs.append(obj)
    return objs


def _zig_link(tools: ToolEnv, feature: str, build_dir: Path, out_dir: Path, env: dict, objs: list[Path],
              base: int) -> None:
    link = _source_build(feature)["zig_cc"]["link"]
    (build_dir / "seg.ld").write_text(link["script"].replace("@BASE@", f"{base:#x}"), encoding="ascii")
    run_cmd([
        tools.zig, "ld.lld", *link["flags"], "-T", build_dir / "seg.ld",
        "-o", build_dir / "seg.elf", *objs,
    ], log_path=out_dir / "zig-ld.log", env=env)


def _thumb_bl(at: int, target: int) -> bytes:
    delta = target - (at + 4)
    if delta & 1 or not -(1 << 24) <= delta < (1 << 24):
        raise ValueError("Thumb BL target outside +/-16 MiB range")
    v = delta & 0x1FFFFFF
    sign = (v >> 24) & 1
    j1 = ((~(v >> 23)) & 1) ^ sign
    j2 = ((~(v >> 22)) & 1) ^ sign
    return struct.pack(
        "<HH",
        0xF000 | (sign << 10) | ((v >> 12) & 0x3FF),
        0xD000 | (j1 << 13) | (j2 << 11) | ((v >> 1) & 0x7FF),
    )


def _thumb_b(at: int, target: int) -> bytes:
    first, second = struct.unpack("<HH", _thumb_bl(at, target))
    return struct.pack("<HH", first, second & ~0x4000)


def _thumb_bw_t4(at: int, to: int) -> bytes:
    off = (to & ~1) - (at + 4)
    if not (-(1 << 24) <= off < (1 << 24) and off % 2 == 0):
        raise ValueError("Thumb B.W target out of range")
    s = 1 if off < 0 else 0
    imm = off & ((1 << 25) - 1)
    i1 = (imm >> 23) & 1
    i2 = (imm >> 22) & 1
    j1 = (1 - i1) ^ s
    j2 = (1 - i2) ^ s
    hw1 = 0xF000 | (s << 10) | ((imm >> 12) & 0x3FF)
    hw2 = 0x9000 | (j1 << 13) | (j2 << 11) | ((imm >> 1) & 0x7FF)
    return struct.pack("<HH", hw1, hw2)


def _elf_sections(data: bytes) -> dict[str, tuple]:
    shoff = struct.unpack_from("<I", data, 32)[0]
    shn, shstr = struct.unpack_from("<HH", data, 48)
    rows = [struct.unpack_from("<10I", data, shoff + 40 * i) for i in range(shn)]
    str_off = rows[shstr][4]
    out = {}
    for r in rows:
        name = data[str_off + r[0]:data.index(b"\0", str_off + r[0])].decode()
        out[name] = r
    return out


# --------------------------------------------------------------------------- Stage 10: aanav-native
def build_wired_aa_base(stock: bytes, assembler=None, upstream_segment=None) -> bytes:
    """Rebuild the reviewed V039 upstream TBT and Danpung UTF-8 layer without LPD input."""
    iface = read_json(PROFILE_DIR / "native-interfaces/libautoreceiver_infobank.so.json")
    stages = {s["id"]: s for s in iface["stages"]}
    require(sha256_bytes(stock) == stages["stock"]["sha256"], "unknown reference AA build input")
    if upstream_segment is None:
        upstream_segment = (native_plans_dir() / "upstream/tbt-v039.thumb").read_bytes()
    helper = bytearray(upstream_segment)
    # Open-HMG's earlier release differs only inside the UTF-8 function replaced below.
    require(sha256_bytes(helper) in {"c2c4be0939099d55183d268f1ba776afb47597942aff2a7f3d987dffe51b253f",
                                   "82cbb8050483009b1913e9079768c5181d2760a68b9d9e1205eb7be797612ac6"},
            "unrecognized upstream navigation feature")
    utf8 = assemble(_source_path("aa-receiver", "utf8_prefix.S"), assembler_path(assembler))
    require(len(utf8) == 32, "unexpected UTF-8 function size")
    helper[0x17a:0x17a + len(utf8)] = utf8
    namespace = read_json(SPECS_DIR / "native-specs.json")["libautoreceiver_infobank.so"]["addresses"]
    base = hexint(namespace["RX_LOAD_BASE"])
    phoff = struct.unpack_from("<I", stock, 28)[0]
    phsize, phnum = struct.unpack_from("<HH", stock, 42)
    require((phoff, phsize, phnum) == (52, 32, 8), "unsupported V039 receiver program table")
    headers = bytearray(stock[phoff:phoff + phsize * phnum])
    size = phsize * (phnum + 1)
    segment_length = size + len(helper)
    require(struct.unpack_from("<I", headers, 0)[0] == 6, "V039 table descriptor missing")
    struct.pack_into("<IIIII", headers, 4, base, base, base, size, size)
    headers.extend(struct.pack("<8I", 1, base, base, base, segment_length, segment_length, 5, 4096))
    out = bytearray(stock)
    struct.pack_into("<I", out, 28, base)
    struct.pack_into("<H", out, 44, phnum + 1)
    # The upstream version request and maneuver enumeration belong to its TBT interface.
    out[0xb1a2e] = 6
    out[0xb6818:0xb681c] = _thumb_b(0xb6818, base + size)
    out[0x144efa] = 3
    out.extend(bytes(base - len(out)))
    out.extend(headers)
    out.extend(helper)
    require(sha256_bytes(out) == stages["danpung.kr_wired_utf8"]["sha256"],
            "source-built navigation base differs from approved V039 ABI")
    return bytes(out)

def run_aanav_native(
    tools: ToolEnv,
    stock_dir: Path,
    wired_lib_path: Path,
    out_dir: Path,
    patches_dir: Path | None,
    *,
    propagate: bool = False,
) -> dict:
    """libautoreceiver_infobank.wired.so + src/kr-aanav/transport.S -> libautoreceiver_infobank.tbt.lpd."""
    require(tools.arm_bin_dir is not None, "arm-linux-gnueabi binutils를 찾을 수 없습니다")
    require(not out_dir.exists(), f"fresh aanav-native directory required: {out_dir}")
    out_dir.mkdir(parents=True)

    iface = read_json(PROFILE_DIR / "native-interfaces/libautoreceiver_infobank.so.json")
    nspec = read_json(SPECS_DIR / "native-specs.json")["libautoreceiver_infobank.so"]
    stages = {s["id"]: s for s in iface["stages"]}
    sites = {s["id"]: s for s in iface["sites"]}
    addr = {k: hexint(v) for k, v in nspec["addresses"].items()}
    plt = {k: hexint(v) for k, v in nspec["plt"].items()}
    raw_plt = {k: hexint(v) for k, v in nspec["raw_plt"].items()}

    stock_path = stock_dir / "lib/libautoreceiver_infobank.so"
    stock_data = stock_path.read_bytes()
    require(sha256_bytes(stock_data) == stages["stock"]["sha256"] and md5_bytes(stock_data) == stages["stock"]["md5"],
            "stock libautoreceiver_infobank.so hash mismatch")

    input_data = wired_lib_path.read_bytes()
    wired_stage = stages["danpung.kr_wired_utf8"]
    require(sha256_bytes(input_data) == wired_stage["sha256"] and md5_bytes(input_data) == wired_stage["md5"],
            "wired libautoreceiver_infobank.so hash mismatch")

    from build_aa_fingerprints import media_sites
    media, media_bindings = media_sites(stock_data)
    require(all(input_data[pc:pc+4] == stock_data[pc:pc+4] for pc in media.values()),
            "media worker changed before the AA stage")
    aa_spec = _source_build("aa-receiver")
    units = {u["output"]: u for u in aa_spec["units"]}
    env = tools.env_with_libs(tools.arm_lib_dir)

    def assemble(stem: str, raw_tap: bool) -> bytes:
        all_plt = {**plt, **raw_plt}
        unit = units[f"{stem}.bin"]
        require(unit["defsym"] == [f"DANPUNG_RAW_TAP={int(raw_tap)}"] and len(unit["extract"]) == 1,
                f"BUILD.json aa-receiver {stem} unit mismatch")
        source = ROOT / aa_spec["files"][unit["source"]]
        as_bin = tools.arm_tool("as")
        ld_bin = tools.arm_tool("ld")
        objcopy_bin = tools.arm_tool("objcopy")
        run_cmd([
            as_bin, *unit["asflags"], *(x for d in unit["defsym"] for x in ("--defsym", d)),
            "-o", out_dir / f"{stem}.o", source,
        ], log_path=out_dir / f"{stem}-as.log", env=env)
        run_cmd([
            ld_bin, *unit["ldflags"],
            "-o", out_dir / f"{stem}.elf", out_dir / f"{stem}.o",
        ], log_path=out_dir / f"{stem}-ld.log", env=env)
        run_cmd([
            objcopy_bin, "-O", "binary", "-j", unit["extract"][0],
            out_dir / f"{stem}.elf", out_dir / f"{stem}.bin",
        ], log_path=out_dir / f"{stem}-objcopy.log", env=env)
        from aa_pic import bind_transport, transport_relocations
        pic = (out_dir / f"{stem}.bin").read_bytes()
        rels = transport_relocations((out_dir / f"{stem}.elf").read_bytes(), pic)
        bindings = {"original_navbridge": addr["OLD_ENTRY"] | 1,
                    "original_string_init": addr["STRING_INIT_ENTRY"] | 1,
                    "sink_continue": addr["SINK_CONTINUE"] | 1,
                    "session_high": addr["SESSION_HIGH"], "raw_state": addr["SESSION_HIGH"] + 4,
                    "route_original": addr["ROUTE_ENTRY"] | 1, "phone_status_route": addr["PHONE_STATUS_ROUTE"] | 1,
                    "nav_status_route": addr["NAV_STATUS_ROUTE"] | 1,
                    "queue_outgoing": addr["QUEUE_OUTGOING_FULL"] | 1,
                    "route_channel_control": addr["ROUTE_CHANNEL_CONTROL"] | 1}
        state_end = addr["SESSION_HIGH"] + 4 + (int(nspec["raw_state_bytes"]) if raw_tap else 0)
        bindings["anchor"] = (state_end + 7) & ~7
        bindings.update({n + "_plt": v for n, v in all_plt.items()})
        bindings.update(media_bindings)
        if raw_tap:
            write_json(out_dir / "transport-rel32.json", rels)
        return bind_transport(pic, rels, bindings, addr["APPEND_OFFSET"])

    addition = assemble("transport", True)
    no_tap = assemble("transport-off", False)
    require(addition != no_tap, "DANPUNG_RAW_TAP did not affect assembled transport")
    prioritized_input = _assemble_slots(input_data, nspec, tools)

    def stock_window(data: bytes, site_id: str) -> bool:
        w = sites[site_id]["window"]
        start = hexint(w["off"])
        return md5_bytes(data[start:start + w["len"]]) == w["md5_before"]

    def patch_one(code: bytes) -> tuple[bytes, dict]:
        utf8_bytes = bytes.fromhex(nspec["utf8_bytes_hex"])
        version_tail = bytes.fromhex(nspec["version_tail_hex"])
        version_len = sites["aa.version_request.body"]["len"]
        raw_state_bytes = int(nspec["raw_state_bytes"])

        require(input_data[addr["BL_OFFSET"]:addr["BL_OFFSET"] + 4] == _thumb_bl(addr["BL_OFFSET"], addr["OLD_ENTRY"]),
                "unexpected original navbridge BL")
        require(input_data[addr["UTF8_OFFSET"]:addr["UTF8_OFFSET"] + 32] == utf8_bytes, "UTF-8 helper changed")
        for sid in ("aa.version_request.body", "aa.version_request.priority", "aa.media_sink.default"):
            require(stock_window(input_data, sid), f"unexpected stock window at {sid}")
        require(input_data[addr["ROUTE_BL_OFFSET"]:addr["ROUTE_BL_OFFSET"] + 4] == _thumb_bl(addr["ROUTE_BL_OFFSET"], addr["ROUTE_ENTRY"]),
                "unexpected MessageRouter call")
        require(input_data[addr["TX_UNENC_BL"]:addr["TX_UNENC_BL"] + 4] == _thumb_bl(addr["TX_UNENC_BL"], addr["QUEUE_OUTGOING_FULL"]),
                "unexpected unencrypted queueOutgoing call")
        require(input_data[addr["TX_ENC_BL"]:addr["TX_ENC_BL"] + 4] == _thumb_bl(addr["TX_ENC_BL"], addr["QUEUE_OUTGOING_FULL"]),
                "unexpected encrypted queueOutgoing call")
        require(input_data[addr["CTRL_BL"]:addr["CTRL_BL"] + 4] == _thumb_bl(addr["CTRL_BL"], addr["ROUTE_CHANNEL_CONTROL"]),
                "unexpected routeChannelControlMsg call")
        require(bool(code) and len(code) <= 12288 and b"danpung-aa-rich-v1\0" in code, "invalid own transport code")

        footer_at = len(code) - 32
        require(footer_at >= 12 and footer_at % 8 == 0, "AA footer size/alignment")
        magic_abi, abi, target, build, host_rel, anchor_rel = struct.unpack_from("<8sII8sii", code, footer_at)
        require((magic_abi, abi, target, build) == (b"DPTRMP02", 2, 3, b"DAA105i9"), "AA footer identity")
        host_at = footer_at + host_rel
        require(0 <= host_at <= footer_at - 4 and host_at % 4 == 0 and
                all(h & 0xf800 == 0xe000 for h in struct.unpack_from("<2H", code, host_at)),
                "AA host call table")
        entry_code = code[:footer_at]
        raw_tap = entry_code[-52:-48] == b"LFE4"
        count = 12 if raw_tap else 2
        tsize = 4 + count * 4
        magic = b"LFE4" if raw_tap else b"LFE1"
        require(len(entry_code) >= tsize and entry_code[-tsize:-tsize + 4] == magic, "own code entry table missing")
        raw_entries = struct.unpack(f"<{count}I", entry_code[-tsize + 4:])
        require(all((x & 1) and 0 < x < len(entry_code) - tsize for x in raw_entries), "own entry table out of range")
        entries = tuple(addr["APPEND_OFFSET"] + (x & ~1) for x in raw_entries)
        require(raw_tap == (b"danpung-aa-raw.0.bin" in code), "raw tap marker/table mismatch")

        require(input_data[:7] == b"\x7fELF\x01\x01\x01" and struct.unpack_from("<H", input_data, 18)[0] == 40, "expected ARM ELF32")
        phoff = struct.unpack_from("<I", input_data, 28)[0]
        phentsize, phnum = struct.unpack_from("<HH", input_data, 42)
        require(phentsize == 32, "unexpected phdr size")
        rx_cands = []
        rw_cands = []
        for i in range(phnum):
            at = phoff + i * phentsize
            p_type, off, va, _pa, filesz, memsz, flags, _align = struct.unpack_from("<8I", input_data, at)
            if p_type == 1 and off == va == addr["RX_LOAD_BASE"] and flags == 5:
                require(off + filesz == len(input_data) and filesz == memsz, "final RX LOAD not file tail")
                rx_cands.append(at)
            if p_type == 1 and flags == 6:
                rw_cands.append(at)
        require(len(rx_cands) == 1, "expected single injected RX LOAD")
        require(len(rw_cands) == 1
                and struct.unpack_from("<I", input_data, rw_cands[0] + 8)[0] == addr["RW_VADDR"]
                and struct.unpack_from("<I", input_data, rw_cands[0] + 20)[0] == addr["RW_MEMSZ_OLD"],
                "unexpected writable LOAD")
        header, rw = rx_cands[0], rw_cands[0]
        require(addr["RW_VADDR"] + addr["RW_MEMSZ_OLD"] == addr["SESSION_HIGH"], "SESSION_HIGH alignment mismatch")
        require(len(input_data) <= addr["APPEND_OFFSET"], "append offset overlaps old file")

        out = bytearray(prioritized_input)
        out.extend(b"\0" * (addr["APPEND_OFFSET"] - len(out)))
        out.extend(code)
        out[addr["BL_OFFSET"]:addr["BL_OFFSET"] + 4] = _thumb_bl(addr["BL_OFFSET"], addr["APPEND_OFFSET"])
        out[addr["VERSION_OFFSET"]:addr["VERSION_OFFSET"] + version_len] = _thumb_bl(addr["VERSION_OFFSET"], entries[0]) + version_tail
        out[addr["SINK_DEFAULT_OFFSET"]:addr["SINK_DEFAULT_OFFSET"] + 4] = _thumb_b(addr["SINK_DEFAULT_OFFSET"], entries[1])
        if raw_tap:
            out[addr["ROUTE_BL_OFFSET"]:addr["ROUTE_BL_OFFSET"] + 4] = _thumb_bl(addr["ROUTE_BL_OFFSET"], entries[2])
            out[addr["TX_UNENC_BL"]:addr["TX_UNENC_BL"] + 4] = _thumb_bl(addr["TX_UNENC_BL"], entries[5])
            out[addr["TX_ENC_BL"]:addr["TX_ENC_BL"] + 4] = _thumb_bl(addr["TX_ENC_BL"], entries[6])
            out[addr["CTRL_BL"]:addr["CTRL_BL"] + 4] = _thumb_bl(addr["CTRL_BL"], entries[7])
            for pc, dest in zip(media.values(), entries[8:], strict=True):
                out[pc:pc+4] = _thumb_bl(pc, dest)

        load_size = len(out) - addr["RX_LOAD_BASE"]
        struct.pack_into("<II", out, header + 16, load_size, load_size)
        extra = 4 + (raw_state_bytes if raw_tap else 0)
        anchor = (addr["SESSION_HIGH"] + extra + 7) & ~7
        require(addr["APPEND_OFFSET"] + footer_at + anchor_rel == anchor, "AA anchor offset")
        extra = anchor + 32 - addr["SESSION_HIGH"]
        require(addr["RW_VADDR"] + addr["RW_MEMSZ_OLD"] + extra <= addr["RX_LOAD_BASE"], "RW words pass RX LOAD")
        struct.pack_into("<I", out, rw + 20, addr["RW_MEMSZ_OLD"] + extra)

        allowed = (
            set(range(addr["BL_OFFSET"], addr["BL_OFFSET"] + 4))
            | set(range(header + 16, header + 24))
            | set(range(addr["VERSION_OFFSET"], addr["VERSION_OFFSET"] + version_len))
            | set(range(addr["PRIORITY_OFFSET"], addr["PRIORITY_OFFSET"] + 2))
            | set(range(addr["SINK_DEFAULT_OFFSET"], addr["SINK_DEFAULT_OFFSET"] + 4))
            | set(range(rw + 20, rw + 24))
        )
        if raw_tap:
            for pc in media.values():
                allowed.update(range(pc, pc+4))
            for k in ("ROUTE_BL_OFFSET", "TX_UNENC_BL", "TX_ENC_BL", "CTRL_BL"):
                allowed |= set(range(addr[k], addr[k] + 4))
        changed = [i for i, old_b in enumerate(input_data) if out[i] != old_b]
        require(set(changed) <= allowed, "unexpected change to existing libautoreceiver_infobank.so byte")
        require(out[addr["UTF8_OFFSET"]:addr["UTF8_OFFSET"] + 32] == utf8_bytes, "UTF-8 helper not preserved")
        return bytes(out), {
            "append_size": len(code),
            "raw_tap": raw_tap,
            "anchor_va": anchor,
            "footer_offset": addr["APPEND_OFFSET"] + footer_at,
            "changed_old_byte_count": len(changed),
            "utf8_helper_preserved": True,
        }

    result, checks = patch_one(addition)
    no_tap_result, _ = patch_one(no_tap)
    checks["no_tap_sha256"] = sha256_bytes(no_tap_result)
    if not propagate:
        expected_final = read_json(PROFILE_DIR / "native-specs/aanav.json")
        require(sha256_bytes(result) == expected_final["sha256"],
                f"aanav-native output SHA-256 mismatch: {sha256_bytes(result)}")
        require(sha256_bytes(no_tap_result) == expected_final["no_tap_sha256"],
                f"aanav-native no_tap SHA-256 mismatch: {sha256_bytes(no_tap_result)}")

    if patches_dir is None:
        # These are the declared original-image fields from the source stages above.
        # The program table and both linked navigation helpers form the appended feature.
        fields = [
            ("program-table", 28, 4), ("program-count", 44, 2),
            ("upstream-nav-route", 0xb6818, 4), ("upstream-maneuver-enum", 0x144efa, 1),
            ("version-request", addr["VERSION_OFFSET"], sites["aa.version_request.body"]["len"]),
            ("send-priority", addr["PRIORITY_OFFSET"], 2), ("format-default", addr["SINK_DEFAULT_OFFSET"], 4),
            ("message-route", addr["ROUTE_BL_OFFSET"], 4), ("send-clear", addr["TX_UNENC_BL"], 4),
            ("send-protected", addr["TX_ENC_BL"], 4), ("control-channel", addr["CTRL_BL"], 4),
            *((label, pc, 4) for label,pc in media.items()),
        ]
        records = [(name, at, result[at:at+n], at-8, n+16) for name, at, n in fields]
        boundary = addr["RX_LOAD_BASE"]
        _write_cp_source_plan(out_dir / "plan", "aa-receiver", "libautoreceiver_infobank.so",
                              stock_data, result, boundary, result[boundary:], records)
        (out_dir / "libautoreceiver_infobank.so").write_bytes(result)
        receipt = {"pass": True, "output_sha256": sha256_bytes(result), "output_md5": md5_bytes(result),
                   "output_size": len(result), "checks": checks}
        write_json(out_dir / "native-receipt.json", receipt)
        return receipt
    delta = create_lpd(stock_data, result, tools.bsdiff_path)
    patches_dir.mkdir(parents=True, exist_ok=True)
    delta_path = patches_dir / "libautoreceiver_infobank.tbt.lpd"
    delta_path.write_bytes(delta)
    receipt = {
        "pass": True,
        "output_sha256": sha256_bytes(result),
        "output_md5": md5_bytes(result),
        "no_tap_output_sha256": sha256_bytes(no_tap_result),
        "delta_sha256": sha256_bytes(delta),
        "delta_path": str(delta_path),
        "checks": checks,
    }
    write_json(out_dir / "native-receipt.json", receipt)
    return receipt


# --------------------------------------------------------------------------- Stage 11: cpcore-native
def _relocation_sites(data: bytes) -> list[int]:
    phoff = struct.unpack_from("<I", data, 28)[0]
    phnum = struct.unpack_from("<H", data, 44)[0]
    loads, dynamic = [], []
    for k in range(phnum):
        t, off, va, _pa, fs, _ms, _fl, _al = struct.unpack_from("<8I", data, phoff + 32 * k)
        if t == 1:
            loads.append((va, off, fs))
        elif t == 2:
            dynamic.append((off, fs))
    require(len(dynamic) == 1, "expected one PT_DYNAMIC")
    tags: dict[int, int] = {}
    for o in range(dynamic[0][0], dynamic[0][0] + dynamic[0][1], 8):
        k, v = struct.unpack_from("<II", data, o)
        tags.setdefault(k, v)

    def file_of(va: int) -> int | None:
        for v, off, fs in loads:
            if v <= va < v + fs:
                return va - v + off
        return None

    sites_out: list[int] = []
    for table, size in ((17, 18), (23, 2)):
        if table not in tags:
            continue
        start = file_of(tags[table])
        if start is None:
            continue
        for o in range(start, start + tags[size], 8):
            target = file_of(struct.unpack_from("<I", data, o)[0])
            if target is not None:
                sites_out.append(target)
    return sites_out


def _write_cp_source_plan(directory, feature, soname, stock, result, payload_offset, payload, sites, *, portable=None):
    """Serialize the named V039 source stage, without reading a delta or inferring edits via diff."""
    require((feature, soname) in {("carplay-core", "libCarPlayCore.so"), ("iap2-session", "libiap2session.so"),
                                  ("aa-receiver", "libautoreceiver_infobank.so")},
            "unsupported full CP source stage")
    directory.mkdir()
    expected = bytearray(stock)
    writes, guards, excludes = [], [], []
    for name, at, data, window, width in sorted(sites, key=lambda rec: rec[1]):
        end = at + len(data)
        require(0 <= window <= at < end <= window + width <= len(stock), f"invalid CP source site {name}")
        expected[at:end] = data
        writes.append({"name": name, "offset": at, "write_hex": data.hex(),
                       "window_offset": window, "window_size": width,
                       "before_sha256": sha256_bytes(stock[window:window+width]),
                       "after_sha256": sha256_bytes(result[window:window+width])})
        excludes.append((at, end))
    expected.extend(bytes(payload_offset - len(stock)))
    expected.extend(payload)
    require(bytes(expected) == result, "CP source records must reproduce the complete linked output")
    # A different unallocated compiler comment does not change executable code, symbol bindings or the ABI.
    # Guard every remaining byte, including every unmodified instruction and all ELF layout metadata.
    sections = _elf_sections(stock)
    comment = sections.get(".comment")
    if comment is not None and comment[5]:
        off, size = comment[4:6]
        phoff = struct.unpack_from("<I", stock, 28)[0]
        phnum = struct.unpack_from("<H", stock, 44)[0]
        require(comment[1] == 1 and not comment[2] & 2 and off+size <= len(stock),
                "unexpected CP compiler comment section")
        for i in range(phnum):
            kind, base, _, _, extent, _, _, _ = struct.unpack_from("<8I", stock, phoff + 32*i)
            require(kind != 1 or base + extent <= off or off + size <= base, "mapped CP compiler comment")
        excludes.append((off, off+size))
    cursor = 0
    for start, end in sorted(excludes) + [(len(stock), len(stock))]:
        require(start >= cursor, "overlapping CP source regions")
        if start > cursor:
            guards.append({"name": "immutable-" + str(len(guards)+1), "offset": cursor,
                           "size": start-cursor, "sha256": sha256_bytes(stock[cursor:start])})
        cursor = end
    extra = {}
    if portable is not None:
        (directory / "linked-feature.bin").write_bytes(payload)
        extra["linked_payload_sha256"] = sha256_bytes(payload)
        payload = portable
    (directory / "feature.bin").write_bytes(payload)
    write_json(directory / "source_plan.json", {
        "schema": 1, "feature": feature, "soname": soname,
        "stock_size": len(stock), "output_size": len(result),
        "stock_sha256": sha256_bytes(stock), "output_sha256": sha256_bytes(result),
        "payload_offset": payload_offset, "payload_sha256": sha256_bytes(payload),
        "sites": writes, "guards": guards, **extra,
    })


def _cp_anchor(stock, seg_va):
    from d_native.cp_verify import phdrs
    headers = phdrs(stock)
    rw = [(pos, row) for pos, row in headers if row[0] == 1 and row[6] == 6]
    require(len(rw) == 1, "단일 RW PT_LOAD 필요")
    pos, row = rw[0]
    va = (row[2] + row[5] + 7) & ~7
    require(va + 32 <= seg_va and all(p[2] + p[5] <= va for _, p in headers if p[0] == 0x6474E552),
            "DAnchorV2가 RELRO 또는 RX 구간에 겹침")
    return va, pos + 20, struct.pack("<I", va + 32 - row[2])


def _bind_cp_footer(code, seg_va, anchor, table, target, label):
    footer = len(code) - 32
    require(footer >= 0 and footer % 8 == 0 and
            struct.unpack_from("<8sII8sii", code, footer) ==
            (b"DPTRMP02", 2, target, label, table - seg_va - footer, 0),
            "Micro-ABI v2 푸터 위치·식별자·표 오프셋 불일치")
    struct.pack_into("<i", code, footer + 28, anchor - (seg_va + footer))


def _check_cp_output(expected, result, windows):
    window_hash = sha256_bytes(b"".join(bytes.fromhex(v) for _, v in sorted(windows.items())))
    require((len(result), md5_bytes(result), sha256_bytes(result), window_hash) ==
            (expected["size"], expected["md5"], expected["sha256"], expected["windows_sha256"]),
            f"{expected['id']}: 전체 출력 또는 순정 창 검증 실패")


def run_cpcore_native(
    tools: ToolEnv,
    stock_dir: Path,
    out_dir: Path,
    patches_dir: Path | None,
    *,
    propagate: bool = False,
) -> dict:
    """stock libCarPlayCore.so + src/kr-cpclimate/native + bplists -> libCarPlayCore.cpc.lpd."""
    require(tools.zig is not None, "zig 0.17.1을 찾을 수 없습니다 (toolchain/chain/rebuild.py fetch-tools)")
    require(not out_dir.exists(), f"fresh cpcore-native directory required: {out_dir}")
    out_dir.mkdir(parents=True)

    iface = read_json(PROFILE_DIR / "native-interfaces/libCarPlayCore.so.json")
    nspec = read_json(SPECS_DIR / "native-specs.json")["libCarPlayCore.so"]
    stages = {s["id"]: s for s in iface["stages"]}
    addr = {k: hexint(v) for k, v in nspec["addresses"].items()}
    branch_sites = nspec["branch_sites"]
    windows = {
        sid: next(s["window"] for s in iface["sites"] if f".{sid}." in s["id"])
        for sid in ("info", "setup", "stream")
    }

    stock_path = stock_dir / "lib/libCarPlayCore.so"
    stock = stock_path.read_bytes()
    stock_stage = stages["stock"]
    require(
        sha256_bytes(stock) == stock_stage["sha256"]
        and md5_bytes(stock) == stock_stage["md5"]
        and len(stock) == stock_stage["size"],
        "stock libCarPlayCore.so identity mismatch",
    )

    phoff = struct.unpack_from("<I", stock, 28)[0]
    phnum = struct.unpack_from("<H", stock, 44)[0]
    high = len(stock)
    stand_in = None
    for k in range(phnum):
        at_ph = phoff + 32 * k
        p_type, off, va, pa, filesz, memsz, flags, _align = struct.unpack_from("<8I", stock, at_ph)
        if p_type == 1:
            high = max(high, va + memsz)
        elif p_type == 0x6474E551 and (off, va, pa, filesz, memsz) == (0, 0, 0, 0, 0):
            stand_in = at_ph
    require(stand_in is not None, "no PT_GNU_STACK to convert into PT_LOAD")
    seg_va = (high + 0xFFF) & ~0xFFF
    anchor, memsz_off, memory_size = _cp_anchor(stock, seg_va)

    build_dir = out_dir / "build"
    build_dir.mkdir()
    zig_cache = out_dir / "zig-cache"
    env = tools.env_with_libs()
    env["ZIG_GLOBAL_CACHE_DIR"] = str(zig_cache)
    env["ZIG_LOCAL_CACHE_DIR"] = str(zig_cache)
    objs = _zig_compile(tools, "carplay-core", build_dir, out_dir, env)
    _zig_link(tools, "carplay-core", build_dir, out_dir, env, objs, seg_va)

    elf = (build_dir / "seg.elf").read_bytes()
    sec = _elf_sections(elf)
    for bad, row in sec.items():
        require(not bad.startswith(".rel"), f"segment has relocations: {bad}")
        require((row[2] & 0x3) != 0x3, f"segment has writable allocated section: {bad}")
    seg = sec[".seg"]
    require(seg[3] == seg_va, f"segment did not land at {seg_va:#x}")
    code = bytearray(elf[seg[4]:seg[4] + seg[5]])
    symtab, strtab = sec[".symtab"], sec[".strtab"]
    syms: dict[str, int] = {}
    for o in range(symtab[4], symtab[4] + symtab[5], 16):
        nameoff, value, _size, _info, _other, shndx = struct.unpack_from("<IIIBBH", elf, o)
        nm = elf[strtab[4] + nameoff:elf.index(b"\0", strtab[4] + nameoff)].decode()
        if nm:
            require(shndx != 0, f"undefined symbol in segment: {nm}")
            require("Thunk" not in nm, f"non-PIC thunk symbol in segment: {nm}")
            syms[nm] = value

    # Resolve cpc_table from stock ELF tables (matches src/kr-cpclimate/native/cpc.h)
    table_spec = [
        "sym:AirPlayCopyServerInfo",
        addr["ret_info"],
        addr["ret_setup"],
        "sym:gLogCategory_AirPlayReceiverCore",
        "got:kCFLDictionaryKeyCallBacksCFLTypes",
        "got:kCFLDictionaryValueCallBacksCFLTypes",
        "got:kCFLArrayCallBacksCFLTypes",
        "plt:CFDictionaryGetValue",
        "plt:CFDictionarySetValue",
        "plt:CFRelease",
        "plt:CFBinaryPlistV0CreateWithData",
        "plt:CFArrayGetCount",
        "plt:CFArrayGetValueAtIndex",
        "plt:CFEqual",
        "plt:CFArrayCreateMutable",
        "plt:CFArrayAppendValue",
        "plt:CFDictionaryCreateMutable",
        "plt:CFDictionarySetInt64",
        "plt:CFStringGetCStringPtr",
        "plt:CFStringCreateWithCString",
        "plt:LogPrintF",
        "plt:CFGetTypeID",
        "plt:CFArrayGetTypeID",
        "plt:CFStringGetTypeID",
        "plt:CFDictionaryGetTypeID",
        "plt:CFDictionaryApplyFunction",
        addr["ret_stream_stock"],
        addr["ret_stream_done"],
        addr["derive_stream_keys"],
        addr["add_stream_reply"],
        "plt:CFDictionaryGetInt64",
        None,
        "plt:calloc", "plt:free", "plt:memcpy", "plt:pthread_cond_signal", "plt:pthread_cond_wait",
        "plt:UpTicks", "plt:SocketSetKeepAlive", "sym:AirPlayReceiverSessionSendCommand",
        "plt:dispatch_async_f", "plt:CFRetain", 0xd3a9,
    ]
    ssec = _elf_sections(stock)
    dsym, dstr = ssec[".dynsym"], ssec[".dynstr"]
    dsyms = []
    for o in range(dsym[4], dsym[4] + dsym[5], 16):
        nameoff, value = struct.unpack_from("<II", stock, o)[:2]
        nm = stock[dstr[4] + nameoff:stock.index(b"\0", dstr[4] + nameoff)].decode()
        dsyms.append((nm, value))
    sym_value = dict(dsyms)
    relplt, plt_sec = ssec[".rel.plt"], ssec[".plt"]
    plt_at = {}
    for i, o in enumerate(range(relplt[4], relplt[4] + relplt[5], 8)):
        info = struct.unpack_from("<II", stock, o)[1]
        plt_at[dsyms[info >> 8][0]] = plt_sec[3] + 20 + 12 * i
    reldyn = ssec[".rel.dyn"]
    got_at = {}
    for o in range(reldyn[4], reldyn[4] + reldyn[5], 8):
        offset, info = struct.unpack_from("<II", stock, o)
        got_at[dsyms[info >> 8][0]] = offset

    resolved: list[int] = []
    for entry in table_spec:
        if entry is None:
            resolved.append(None)
        elif isinstance(entry, int):
            resolved.append(entry)
        elif entry.startswith("plt:"):
            resolved.append(plt_at[entry[4:]])
        elif entry.startswith("got:"):
            resolved.append(got_at[entry[4:]])
        elif entry.startswith("sym:"):
            resolved.append(sym_value[entry[4:]])
        else:
            raise ValueError(f"bad cpc_table entry: {entry}")

    table_va = syms["cpc_table"]
    portable = bytes(code)
    _bind_cp_footer(code, seg_va, anchor, table_va, 1, b"DCP097r3")
    for i, target in enumerate(resolved):
        slot = table_va - seg_va + 4 * i
        require(code[slot:slot+4] == bytes(4), "Core 미결속 표가 0이 아님")
        if target is not None:
            struct.pack_into("<i", code, slot, target - table_va)

    relocs_before = _relocation_sites(stock)
    reloc_set = set(relocs_before)
    for sid in ("info", "setup", "stream"):
        at = hexint(branch_sites[sid]["file_off"])
        for s in reloc_set:
            require(not (s < at + 4 and at < s + 4), f"dynamic relocation overlaps {sid}")

    out_lib = bytearray(stock)
    require(len(out_lib) <= seg_va, "library longer than seg_va")
    out_lib.extend(b"\0" * (seg_va - len(out_lib)))
    out_lib.extend(code)
    source_sites = []
    for sid in ("info", "setup", "stream"):
        at = hexint(branch_sites[sid]["file_off"])
        w = windows[sid]
        woff, wlen = hexint(w["off"]), w["len"]
        require(woff <= at and at + 4 <= woff + wlen, f"site {sid} outside its window")
        require(md5_bytes(stock[woff:woff + wlen]) == w["md5_before"], f"site {sid} stock window mismatch")
        stub_va = syms[branch_sites[sid]["stub"]]
        require((stub_va & 1) == 1, f"cpcore stub {branch_sites[sid]['stub']} is not Thumb")
        word = _thumb_bw_t4(at, stub_va)
        source_sites.append((sid, at, word, woff, wlen))
        out_lib[at:at + 4] = word
    night = (sym_value["AirPlayReceiverSessionSetNightMode"] & ~1) + 0x80
    require(stock[night:night+4] == _thumb_bl(night, sym_value["AirPlayReceiverSessionSendCommand"] & ~1),
            "OEM SetNightMode command site mismatch")
    # RECORD installs a 250 ms timer on the server queue with the session as
    # callback context. The worker saves it in r8 and calls the stock clock.
    tick = 0xc360
    require(stock[tick-2:tick+4] == bytes.fromhex("8046f9f772ee"), "OEM periodic worker mismatch")
    from d_native.cp_recipe import inactive_site
    events = {**NAV_AUDIO_CALLS, **SCREEN_LINK_CALLS, "appearance": night, "appearance_tick": tick,
              "link_inactive_log": inactive_site(stock)}
    for sid, at in events.items():
        require(all(s + 4 <= at or at + 4 <= s for s in reloc_set),
                f"dynamic relocation overlaps {sid}")
        entry = "nav_copy" if sid.startswith("nav_copy_") else sid
        destination = syms["cpc_stub_" + entry]
        require(destination & 1, f"{sid}: not Thumb")
        call = _thumb_bl(at, destination & ~1)
        out_lib[at:at + 4] = call
        source_sites.append((sid, at, call, at-14, 36))
    header = struct.pack("<8I", 1, seg_va, seg_va, seg_va, len(code), len(code), 5, 0x1000)
    source_sites += [("feature-load", stand_in, header, stand_in, 32),
                     ("anchor-size", memsz_off, memory_size, memsz_off-20, 32)]
    out_lib[stand_in:stand_in+32] = header
    out_lib[memsz_off:memsz_off+4] = memory_size
    result = bytes(out_lib)
    require(_relocation_sites(result) == relocs_before, "relocation table changed")

    receipt = {
        "pass": True,
        "output_sha256": sha256_bytes(result),
        "output_md5": md5_bytes(result),
        "output_size": len(result),
        "seg_va": hex(seg_va),
        "segment_bytes": len(code),
        "rw_anchor_va": hex(anchor),
        "rw_anchor_bytes": 32,
        "relocations_checked": len(relocs_before),
        "windows_after": {
            sid: md5_bytes(result[hexint(w["off"]):hexint(w["off"]) + w["len"]])
            for sid, w in windows.items()
        },
    }
    if not propagate:
        _check_cp_output(stages["danpung.cp_carplay_micro_abi_v2"], result, receipt["windows_after"])
    if patches_dir is None:
        _write_cp_source_plan(out_dir / "plan", "carplay-core", "libCarPlayCore.so",
                              stock, result, seg_va, bytes(code), source_sites, portable=portable)
        output = out_dir / "libCarPlayCore.so"
        output.write_bytes(result)
        receipt["output_path"] = str(output)
    else:
        delta = create_lpd(stock, result, tools.bsdiff_path)
        patches_dir.mkdir(parents=True, exist_ok=True)
        delta_path = patches_dir / "libCarPlayCore.cpc.lpd"
        delta_path.write_bytes(delta)
        receipt.update(delta_sha256=sha256_bytes(delta), delta_path=str(delta_path))
    write_json(out_dir / "native-receipt.json", receipt)
    return receipt


# --------------------------------------------------------------------------- Stage 12: iap2-native
def run_iap2_native(
    tools: ToolEnv,
    stock_dir: Path,
    out_dir: Path,
    patches_dir: Path | None,
    *,
    propagate: bool = False,
) -> dict:
    """stock libiap2session.so + src/kr-cptheme/native -> libiap2session.tbt.lpd."""
    require(tools.zig is not None, "zig 0.17.1을 찾을 수 없습니다 (toolchain/chain/rebuild.py fetch-tools)")
    require(not out_dir.exists(), f"fresh iap2-native directory required: {out_dir}")
    out_dir.mkdir(parents=True)

    iface = read_json(PROFILE_DIR / "native-interfaces/libiap2session.so.json")
    nspec = read_json(SPECS_DIR / "native-specs.json")["libiap2session.so"]
    stages = {s["id"]: s for s in iface["stages"]}
    sites = {s["id"]: s for s in iface["sites"]}
    branch_sites = nspec["branch_sites"]
    handler_slots = nspec["handler_slots"]
    byte_patches = nspec["byte_patches"]
    table_spec = nspec["table_symbols"]

    stock_path = stock_dir / "lib/libiap2session.so"
    stock = stock_path.read_bytes()
    stock_stage = stages["stock"]
    require(
        sha256_bytes(stock) == stock_stage["sha256"]
        and md5_bytes(stock) == stock_stage["md5"]
        and len(stock) == stock_stage["size"],
        "stock libiap2session.so identity mismatch",
    )

    for sid, site in sites.items():
        w = site["window"]
        woff, wlen = hexint(w["off"]), w["len"]
        require(md5_bytes(stock[woff:woff + wlen]) == w["md5_before"],
                f"site {sid} stock window mismatch")

    phoff = struct.unpack_from("<I", stock, 28)[0]
    phnum = struct.unpack_from("<H", stock, 44)[0]
    high = len(stock)
    stand_in = None
    for k in range(phnum):
        p_type, off, va, pa, filesz, memsz, _flags, _align = struct.unpack_from("<8I", stock, phoff + 32 * k)
        if p_type == 1:
            high = max(high, va + memsz)
        if p_type == 0x6474E551 and (off, va, pa, filesz, memsz) == (0, 0, 0, 0, 0):
            stand_in = phoff + 32 * k
    require(stand_in is not None, "no PT_GNU_STACK to convert into PT_LOAD")
    seg_va = (high + 0xFFF) & ~0xFFF

    build_dir = out_dir / "build"
    build_dir.mkdir()
    zig_cache = out_dir / "zig-cache"
    env = tools.env_with_libs()
    env["ZIG_GLOBAL_CACHE_DIR"] = str(zig_cache)
    env["ZIG_LOCAL_CACHE_DIR"] = str(zig_cache)
    objs = _zig_compile(tools, "iap2-session", build_dir, out_dir, env)
    _zig_link(tools, "iap2-session", build_dir, out_dir, env, objs, seg_va)

    elf = (build_dir / "seg.elf").read_bytes()
    sec = _elf_sections(elf)
    for bad, row in sec.items():
        require(not bad.startswith(".rel"), f"iap2 segment has relocations: {bad}")
        require((row[2] & 0x3) != 0x3, f"iap2 segment has writable allocated section: {bad}")
    seg = sec[".seg"]
    require(seg[3] == seg_va, f"iap2 segment did not land at {seg_va:#x}")
    code = bytearray(elf[seg[4]:seg[4] + seg[5]])
    symtab, strtab = sec[".symtab"], sec[".strtab"]
    syms: dict[str, int] = {}
    for o in range(symtab[4], symtab[4] + symtab[5], 16):
        nameoff, value, _size, _info, _other, shndx = struct.unpack_from("<IIIBBH", elf, o)
        nm = elf[strtab[4] + nameoff:elf.index(b"\0", strtab[4] + nameoff)].decode()
        if nm:
            require(shndx != 0, f"undefined symbol in iap2 segment: {nm}")
            require("Thunk" not in nm, f"non-PIC thunk symbol in iap2 segment: {nm}")
            syms[nm] = value

    # Resolve theme_table[0..9] from stock .dynsym (matches src/kr-cptheme/native/theme.h)
    ssec = _elf_sections(stock)
    dsym, dstr = ssec[".dynsym"], ssec[".dynstr"]
    sym_value: dict[str, int] = {}
    for o in range(dsym[4], dsym[4] + dsym[5], 16):
        nameoff, value = struct.unpack_from("<II", stock, o)[:2]
        nm = stock[dstr[4] + nameoff:stock.index(b"\0", dstr[4] + nameoff)].decode()
        if nm:
            sym_value[nm] = value

    resolved: list[int] = []
    for entry in table_spec:
        require(isinstance(entry, str) and entry.startswith("sym:"), f"bad theme_table entry: {entry}")
        expr = entry[4:]
        if "+" in expr:
            sym_name, add_str = expr.split("+", 1)
            target = sym_value[sym_name] + int(add_str, 0)
        else:
            target = sym_value[expr]
        resolved.append(target)
    require(len(resolved) == 10, f"expected 10 theme_table entries, got {len(resolved)}")

    table_va = syms["theme_table"]
    table_off = table_va - seg_va
    anchor, memsz_off, memory_size = _cp_anchor(stock, seg_va)
    portable = bytes(code)
    _bind_cp_footer(code, seg_va, anchor, table_va, 2, b"DI2097r3")
    require(0 <= table_off and table_off + 4 * len(resolved) <= len(code), "theme_table out of segment bounds")
    for i, target in enumerate(resolved):
        require(code[table_off+4*i:table_off+4*i+4] == bytes(4), "iAP2 미결속 표가 0이 아님")
        struct.pack_into("<i", code, table_off + 4 * i, target - table_va)

    relocs_before = _relocation_sites(stock)
    reloc_set = set(relocs_before)
    allowed: set[int] = set(range(stand_in, stand_in + 32))
    asm_site = sites[nspec["asm_site"]]
    asm_start = hexint(asm_site["file_off"])
    allowed.update(range(asm_start, asm_start + asm_site["len"]))
    out_lib = bytearray(_assemble_slots(stock, nspec, tools))
    window = asm_site["window"]
    source_sites = [(nspec["asm_site"], asm_start, bytes(out_lib[asm_start:asm_start + asm_site["len"]]),
                     hexint(window["off"]), window["len"])]
    require(len(out_lib) <= seg_va, "libiap2session.so longer than seg_va")
    out_lib.extend(b"\0" * (seg_va - len(out_lib)))
    out_lib.extend(code)

    for key, spec in branch_sites.items():
        at = hexint(spec["file_off"])
        w = sites[spec["site_id"]]["window"]
        woff, wlen = hexint(w["off"]), w["len"]
        require(woff <= at and at + 4 <= woff + wlen, f"branch {key} outside its window")
        for s in reloc_set:
            require(not (s < at + 4 and at < s + 4), f"dynamic relocation overlaps branch {key}")
        stub_va = syms[spec["stub"]]
        require((stub_va & 1) == 1, f"iap2 branch target {spec['stub']} is not Thumb")
        word = _thumb_bw_t4(at, stub_va)
        source_sites.append((key, at, word, woff, wlen))
        out_lib[at:at + 4] = word
        allowed |= set(range(at, at + 4))

    for bp in byte_patches:
        at = hexint(bp["file_off"])
        before = bytes.fromhex(bp["before_hex"])
        after = bytes.fromhex(bp["after_hex"])
        require(len(before) == len(after), f"byte patch length mismatch at {hex(at)}")
        w = sites[bp["site_id"]]["window"]
        woff, wlen = hexint(w["off"]), w["len"]
        require(woff <= at and at + len(before) <= woff + wlen, f"byte patch {hex(at)} outside its window")
        require(stock[at:at + len(before)] == before, f"stock bytes mismatch at {hex(at)}")
        for s in reloc_set:
            require(not (s < at + len(before) and at < s + 4), f"dynamic relocation overlaps byte patch {hex(at)}")
        source_sites.append((bp["site_id"], at, after, woff, wlen))
        out_lib[at:at + len(after)] = after
        allowed |= set(range(at, at + len(after)))

    for key, spec in handler_slots.items():
        at = hexint(spec["file_off"])
        w = sites[spec["site_id"]]["window"]
        woff, wlen = hexint(w["off"]), w["len"]
        require(woff <= at and at + 4 <= woff + wlen, f"handler slot {key} outside its window")
        require(at in reloc_set, f"handler slot {key} at {hex(at)} missing R_ARM_RELATIVE relocation")
        stock_word = struct.unpack_from("<I", stock, at)[0]
        require(stock_word == hexint(spec["stock_word"]),
                f"handler slot {key} stock word mismatch: {hex(stock_word)}")
        target = syms[spec["stub"]]
        require((target & 1) == 1, f"iap2 handler target {spec['stub']} is not Thumb")
        word = struct.pack("<I", target)
        source_sites.append((key, at, word, woff, wlen))
        out_lib[at:at + 4] = word
        allowed |= set(range(at, at + 4))

    header = struct.pack("<8I", 1, seg_va, seg_va, seg_va, len(code), len(code), 5, 0x1000)
    source_sites.append(("feature-load", stand_in, header, stand_in, 32))
    source_sites.append(("anchor-size", memsz_off, memory_size, memsz_off-20, 32))
    allowed.update(range(memsz_off, memsz_off+4))
    out_lib[memsz_off:memsz_off+4] = memory_size
    out_lib[stand_in:stand_in+32] = header
    result = bytes(out_lib)
    changed = [i for i, old_b in enumerate(stock) if result[i] != old_b]
    require(set(changed) <= allowed, "unexpected modification to stock libiap2session.so byte")
    require(_relocation_sites(result) == relocs_before, "libiap2session.so relocation table changed")

    windows_after = {
        sid: md5_bytes(result[hexint(site["window"]["off"]):hexint(site["window"]["off"]) + site["window"]["len"]])
        for sid, site in sites.items()
    }
    if not propagate:
        _check_cp_output(stages["danpung.iap2_micro_abi_v2"], result, windows_after)

    receipt = {
        "pass": True,
        "output_sha256": sha256_bytes(result),
        "output_md5": md5_bytes(result),
        "output_size": len(result),
        "seg_va": hex(seg_va),
        "segment_bytes": len(code),
        "changed_stock_bytes": len(changed),
        "rw_anchor_va": hex(anchor),
        "rw_anchor_bytes": 32,
        "relocations_checked": len(relocs_before),
        "handler_targets": {
            key: hex(syms[spec["stub"]] | 1) for key, spec in handler_slots.items()
        },
        "windows_after": windows_after,
    }
    if patches_dir is None:
        _write_cp_source_plan(out_dir / "plan", "iap2-session", "libiap2session.so",
                              stock, result, seg_va, bytes(code), source_sites, portable=portable)
        output = out_dir / "libiap2session.so"
        output.write_bytes(result)
        receipt["output_path"] = str(output)
    else:
        delta = create_lpd(stock, result, tools.bsdiff_path)
        patches_dir.mkdir(parents=True, exist_ok=True)
        delta_path = patches_dir / "libiap2session.tbt.lpd"
        delta_path.write_bytes(delta)
        receipt.update(delta_sha256=sha256_bytes(delta), delta_path=str(delta_path))
    write_json(out_dir / "native-receipt.json", receipt)
    return receipt
