"""수신기에서 코드 주소와 PLT 임포트 주소를 독립 이동시키는 합성 ELF 지도."""
import struct
from build_cp_fingerprints import Elf, arm_branch
from elf_shift import shift_elf


def blx(pc, dest):
    offset = dest - ((pc + 4) & ~3)
    if dest & 3 or not -(1 << 24) <= offset < (1 << 24):
        raise ValueError("Thumb BLX out of range")
    x = offset & 0x1ffffff
    sign = x >> 24
    j1 = 1 ^ sign ^ ((x >> 23) & 1)
    j2 = 1 ^ sign ^ ((x >> 22) & 1)
    return struct.pack("<HH", 0xf000 | sign << 10 | ((x >> 12) & 1023),
                       0xc000 | j1 << 13 | j2 << 11 | (x >> 1) & 2046)


def thumb_branch(pc, dest, *, call):
    offset = dest - (pc + 4)
    assert not offset & 1 and -(1 << 24) <= offset < (1 << 24)
    x = offset & 0x1ffffff
    sign = x >> 24
    j1 = 1 ^ sign ^ ((x >> 23) & 1)
    j2 = 1 ^ sign ^ ((x >> 22) & 1)
    return struct.pack("<HH", 0xf000 | sign << 10 | ((x >> 12) & 1023),
                       (0xd000 if call else 0x9000) | j1 << 13 | j2 << 11 | (x >> 1) & 2047)


def receiver_call_variants(data, split):
    """Offline fixtures on an input copy: move a local node, rebuild edges, and corrupt one edge."""
    e = Elf(data)
    sym = lambda n: e.sym[n][0] & ~1
    version = sym("_ZN10Controller18sendVersionRequestEv")
    turn = sym("_ZN24NavigationStatusEndpoint29handleNavigationNextTurnEventERK23NavigationNextTurnEvent")
    # Borrow an unrelated function's text for these parser-only test inputs.
    scratch = sym("_ZN21MediaBrowserCallbacks18sourceNodeCallbackERK21MediaSourceNodeStruct")
    queue = arm_branch(data[version+38:version+42], version+38)
    queue_end = sym("_ZN13MessageRouter24queueOutgoingUnencryptedEhPvj")
    moved = bytearray(data)
    moved[scratch:scratch+28] = data[queue:queue+28]
    moved[version+38:version+42] = thumb_branch(version+38, scratch, call=True)
    moved[scratch+22:scratch+26] = thumb_branch(scratch+22, queue_end, call=False)
    yield "relocated-queue", moved, True
    bad = bytearray(moved)
    bad[scratch+22:scratch+26] = thumb_branch(scratch+22, queue_end+2, call=False)
    yield "wrong-internal-queue", bad, False
    ambiguous = bytearray(data)
    ambiguous[turn+12:turn+30] = data[turn+58:turn+76]
    yield "duplicate-named-caller-context", ambiguous, False
    if split:
        release = arm_branch(data[turn+120:turn+124], turn+120)
        direct = bytearray(data)
        direct[release+14:release+18] = thumb_branch(release+14, scratch, call=False)
        struct.pack_into("<9H", direct, scratch, 0xb510, 0x2980, 0xd902, 0, 0, 0xbd10, 0, 0, 0xbd10)
        for offset, name in [(6, "_ZdlPv"), (12, "_ZNSt12__node_alloc13_M_deallocateEPvj")]:
            direct[scratch+offset:scratch+offset+4] = blx(scratch+offset, e.bindings["plt:"+name])
        yield "split-direct-plt-release", direct, True
        switched = bytearray(direct)
        switched[scratch+6:scratch+10] = blx(scratch+6, e.bindings["plt:_Znwj"])
        yield "wrong-release-import", switched, False


def independently_shift_plt(data):
    b = bytearray(shift_elf(data, 4096))
    e = Elf(b)
    table = e.sections[".plt"]
    addr, off, size = table[3:6]
    start = addr - 24
    assert b[off-24:off] == bytes(24)
    st = struct.unpack_from("<I", b, 32)[0]
    num = struct.unpack_from("<H", b, 48)[0]
    p = next(st+40*i for i in range(num) if struct.unpack_from("<10I", b, st+40*i) == table)
    struct.pack_into("<II", b, p+12, start, off-24)
    stub = bytearray(b[off:off+size])
    struct.pack_into("<I", stub, 16, struct.unpack_from("<I",stub,16)[0]+24)
    rel = e.sections[".rel.plt"]
    got = e.sections[".got"]
    entries = set()
    for i, r in enumerate(range(rel[4],rel[4]+rel[5],8)):
        target = struct.unpack_from("<I", b, r)[0]
        relative = 20 + 12*i
        entries.add(addr+relative)
        delta = target - (start+relative+8)
        assert 0 <= delta < (1 << 28)
        struct.pack_into("<3I", stub, relative, 0xe28fc600 | ((delta>>20)&255),
                         0xe28cca00 | ((delta>>12)&255),0xe5bcf000 | (delta&4095))
        index = got[4]+target-got[3]
        if struct.unpack_from("<I", b,index)[0]==addr:
            struct.pack_into("<I", b,index,start)
    b[off:off+size] = bytes(size)
    b[off-24:off-24+size] = stub
    txt=e.sections[".text"]
    calls=0
    for pos in range(txt[4],txt[4]+txt[5]-3,2):
        h,l=struct.unpack_from("<HH",b,pos)
        if h&0xf800!=0xf000 or l&0xd001!=0xc000:continue
        pc=pos-txt[4]+txt[3]
        old=arm_branch(b[pos:pos+4],pc)-((pc+4)&3)
        if old in entries:
            b[pos:pos+4]=blx(pc, old-24)
            calls+=1
    thunk = struct.pack("<3I", 0x46c04778, 0xe59fc000, 0xe08cf00f)
    for pos in range(txt[4],txt[4]+txt[5]-15,4):
        if b[pos:pos+12] != thunk:
            continue
        pc = pos - txt[4] + txt[3]
        distance = struct.unpack_from("<I", b, pos+12)[0]
        if (pc + 16 + distance) & 0xffffffff in entries:
            struct.pack_into("<I", b, pos+12, (distance-24) & 0xffffffff)
    assert calls
    return bytes(b)
