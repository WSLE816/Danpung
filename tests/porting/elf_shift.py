"""동일 ARM 코드의 PLT·text·rodata·RW를 함께 옮기는 합성 ELF fixture."""
import struct


def shift_elf(image, shift, reserve=0, *, first_section=b".plt"):
    """Remove only fixture-owned padding when testing a negative shift."""
    u = lambda off: struct.unpack_from("<I", image, off)[0]
    phoff, shoff = struct.unpack_from("<II", image, 28)
    phnum, _, shnum, shstr = struct.unpack_from("<4H", image, 44)
    sections = [struct.unpack_from("<10I", image, shoff + 40*i) for i in range(shnum)]
    names = sections[shstr][4]
    def name(row):
        at = names+row[0]
        return image[at:image.index(0,at)]
    by_name = {name(s): s for s in sections}
    cut = by_name[first_section][4]
    if shift<0 and (-shift>reserve or image[cut+shift:cut] != bytes(-shift)):
        raise ValueError("negative shift needs fixture-owned padding")
    move = lambda v: v+shift if v>=cut else v
    b = bytearray(image)
    def write(at, v):
        struct.pack_into("<I", b, at, v)
    for i in range(phnum):
        p = phoff+32*i
        kind,off,va,pa,filesz,memsz,_,_ = struct.unpack_from("<8I",image,p)
        for at,v in ((4,off),(8,va),(12,pa)):
            write(p+at,move(v))
        if kind==1 and off<cut<off+filesz:
            write(p+16,filesz+shift)
            write(p+20,memsz+shift)
    for i, (_,kind,flags,va,off,n,_,_,_,ent) in enumerate(sections):
        p = shoff+40*i
        write(p+16,move(off))
        if flags&2:
            write(p+12,move(va))
        if kind==11:
            for j in range(off,off+n,ent):
                if 0 < struct.unpack_from("<H",image,j+14)[0] < 0xff00:
                    write(j+4,move(u(j+4)))
        if kind==6:
            for j in range(off,off+n,ent):
                if u(j) in (3,4,5,6,7,12,13,17,21,23,25,26,32):
                    write(j+4,move(u(j+4)))
        if kind==9:
            for j in range(off,off+n,ent):
                slot=u(j)
                write(j,move(slot))
                if u(j+4)&255 in (22,23):
                    target=next((s[4]+slot-s[3] for s in sections if s[1]!=8 and s[2]&2 and
                                 s[3]<=slot<=s[3]+s[5]-4),None)
                    if target is not None:
                        write(target,move(u(target)))
    write(24,move(u(24)))
    write(32,move(shoff))
    if shift<0:
        return bytes(b[:cut+shift]+b[cut:])
    return bytes(b[:cut]+bytes(shift)+b[cut:])


def move_program_headers(image):
    """Add a mapped header page and one inert entry while preserving all original sections."""
    expanded = bytearray(shift_elf(image, 4096, first_section=b".interp"))
    ph = struct.unpack_from("<I", expanded, 28)[0]
    count = struct.unpack_from("<H", expanded, 44)[0]
    old_size = count * 32
    new = (ph + old_size + 15) & ~15
    table = expanded[ph:ph + old_size] + bytes(32)
    size = len(table)
    if any(expanded[new:new+size]) or size > 4096:
        raise ValueError("no fixture-owned PHDR padding")
    descriptors = [at for at in range(0, old_size, 32) if struct.unpack_from("<I", table, at)[0] == 6]
    if len(descriptors) != 1:
        raise ValueError("fixture needs one PT_PHDR")
    struct.pack_into("<5I", table, descriptors[0]+4, new, new, new, size, size)
    expanded[new:new+size] = table
    struct.pack_into("<I", expanded, 28, new)
    struct.pack_into("<H", expanded, 44, count+1)
    return bytes(expanded)
