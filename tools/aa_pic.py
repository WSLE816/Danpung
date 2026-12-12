"""AA 안내 수신기의 주소 독립 Thumb 조각과 REL32 바인딩 표를 읽는다."""
import struct


def word(data, at):
    return struct.unpack_from("<I", data, at)[0]


def store(data, at, value):
    struct.pack_into("<I", data, at, value & 0xffffffff)


def transport_relocations(elf, code):
    """Read the zero-linked ELF's external R_ARM_REL32 literals. Local references are already PIC."""
    count, strings = struct.unpack_from("<HH", elf, 48)
    sections = [struct.unpack_from("<10I", elf, word(elf, 32) + 40*i) for i in range(count)]
    def name(base, offset):
        pos = base + offset
        return elf[pos:elf.index(0, pos)].decode("ascii")
    named = {name(sections[strings][4], s[0]): s for s in sections}
    rel, sym = named[".rel.text"], named[".symtab"]
    text = named[".text"]
    if text[3] != 0 or text[5] != len(code) or rel[7] != sections.index(text) or rel[9] != 8:
        raise ValueError("unexpected AA link layout")
    result = []
    for pos in range(rel[4], rel[4]+rel[5], 8):
        place, info = struct.unpack_from("<II", elf, pos)
        if info & 255 != 3 or place % 4 or place > len(code)-4:
            raise ValueError("unsupported AA text relocation")
        off = sym[4] + (info >> 8) * sym[9]
        n, _, _, _, _, idx = struct.unpack_from("<3IBBH", elf, off)
        if idx == 0:
            label = name(sections[sym[6]][4], n)
            if not label.startswith("danpung_"): raise ValueError("unknown AA import")
            result.append((place, label[8:]))
    if not result or len({r[0] for r in result}) != len(result):
        raise ValueError("ambiguous AA relocation slots")
    return result


def bind_transport(code, rels, addresses, base):
    result = bytearray(code)
    for offset, symbol in rels:
        store(result, offset, word(code, offset) + addresses[symbol] - base)
    return bytes(result)


def pack_feature(linked, spec):
    """Remove reference PHDRs, padding and all firmware bindings from the private source-stage receipt."""
    ref = spec["reference_feature"]
    start, size, tx = ref["helper_offset"], spec["upstream_bytes"], ref["transport_offset"]
    if len(linked) != tx+spec["transport_bytes"] or any(linked[start+size:tx]):
        raise ValueError("invalid source-stage feature layout")
    helper = bytearray(linked[start:start+size])
    helper[0x2c:0x30] = bytes(4)
    helper[0x40:0x54] = bytes(20)
    transport = bytearray(linked[tx:])
    for offset, _, addend in spec["transport_rel32"]:
        store(transport, offset, addend)
    return bytes(helper + transport)
