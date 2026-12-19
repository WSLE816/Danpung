//! Loader-visible ARM ELF information used by the two CarPlay feature recipes.
use std::collections::BTreeMap;
pub type Result<T> = std::result::Result<T, &'static str>;

pub fn block(b: &[u8], at: usize, n: usize) -> Result<&[u8]> {
    b.get(at..at.checked_add(n).ok_or("ELF range overflow")?)
        .ok_or("truncated CarPlay ELF")
}
pub fn fixed<const N: usize>(b: &[u8], at: usize) -> Result<[u8; N]> {
    crate::assembly_slots::fixed(b, at).ok_or("truncated CarPlay ELF")
}
pub fn word(b: &[u8], at: usize) -> Result<u32> {
    Ok(u32::from_le_bytes(fixed(b, at)?))
}
fn half(b: &[u8], at: usize) -> Result<u16> {
    Ok(u16::from_le_bytes(fixed(b, at)?))
}
fn string(b: &[u8], at: u32) -> Result<&str> {
    let s = b.get(at as usize..).ok_or("bad string offset")?;
    std::str::from_utf8(
        &s[..s
            .iter()
            .position(|v| *v == 0)
            .ok_or("unterminated string")?],
    )
    .map_err(|_| "invalid ELF text")
}
pub fn sum(a: u32, b: u32) -> Result<u32> {
    a.checked_add(b).ok_or("ELF32 address overflow")
}

#[derive(Clone, Copy, Default)]
pub struct Range {
    pub va: u32,
    pub off: u32,
    pub size: u32,
}
impl Range {
    pub fn bytes<'a>(&self, b: &'a [u8]) -> Result<&'a [u8]> {
        block(b, self.off as usize, self.size as usize)
    }
    pub fn file(&self, va: u32, n: u32) -> Result<usize> {
        let delta = va.checked_sub(self.va).ok_or("address outside section")?;
        if sum(delta, n)? > self.size {
            return Err("address outside section");
        }
        Ok(sum(self.off, delta)? as usize)
    }
}
#[derive(Clone, Copy)]
pub struct Ph {
    pub kind: u32,
    pub range: Range,
    pub mem: u32,
    pub flags: u32,
    pub at: usize,
}
#[derive(Clone, Copy)]
pub struct Symbol {
    pub value: u32,
    pub size: u32,
    pub kind: u8,
    pub section: u16,
}
type NamedSections<'a> = BTreeMap<&'a str, (u16, Range)>;
pub struct Image<'a> {
    pub data: &'a [u8],
    pub ph: Vec<Ph>,
    sections: NamedSections<'a>,
    pub symbols: BTreeMap<&'a str, Symbol>,
    pub got: BTreeMap<&'a str, u32>,
    pub plt: BTreeMap<&'a str, u32>,
    pub rel: BTreeMap<u32, (u32, u32)>,
}
impl<'a> Image<'a> {
    pub fn read(b: &'a [u8], soname: &str) -> Result<Self> {
        if block(b, 0, 7)? != b"\x7fELF\x01\x01\x01"
            || half(b, 16)? != 3
            || half(b, 18)? != 40
            || word(b, 20)? != 1
            || word(b, 36)? != 0x05000000
            || half(b, 40)? != 52
            || half(b, 42)? != 32
            || half(b, 46)? != 40
        {
            return Err("expected KitKat ARM EABI5 shared object");
        }
        let p_at = word(b, 28)? as usize;
        let mut ph = Vec::new();
        for (i, p) in block(b, p_at, half(b, 44)? as usize * 32)?
            .as_chunks::<32>().0.iter()
            .enumerate()
        {
            let range = Range {
                off: word(p, 4)?,
                va: word(p, 8)?,
                size: word(p, 16)?,
            };
            let h = Ph {
                kind: word(p, 0)?,
                range,
                mem: word(p, 20)?,
                flags: word(p, 24)?,
                at: p_at + i * 32,
            };
            let align = word(p, 28)?;
            range.bytes(b)?;
            sum(range.va, h.mem)?;
            if h.kind == 1
                && (h.mem < range.size
                    || !matches!(h.flags, 4..=6)
                    || word(p, 12)? != range.va
                    || align != 4096
                    || range.va % align != range.off % align)
            {
                return Err("invalid PT_LOAD");
            }
            if h.kind == 1
                && ph.iter().filter(|p: &&Ph| p.kind == 1).any(|p| {
                    let a = p.range;
                    (range.va < a.va + p.mem && a.va < range.va + h.mem)
                        || (range.off < a.off + a.size && a.off < range.off + range.size)
                })
            {
                return Err("overlapping PT_LOAD");
            }
            ph.push(h);
        }
        let sh = block(b, word(b, 32)? as usize, half(b, 48)? as usize * 40)?;
        let names = block(sh, half(b, 50)? as usize * 40, 40)?;
        let strtab = block(b, word(names, 16)? as usize, word(names, 20)? as usize)?;
        let mut sections = BTreeMap::new();
        for (idx, h) in sh.as_chunks::<40>().0.iter().enumerate().skip(1) {
            let name = string(strtab, word(h, 0)?)?;
            let r = Range {
                va: word(h, 12)?,
                off: word(h, 16)?,
                size: word(h, 20)?,
            };
            let kind = word(h, 4)?;
            if kind != 8 {
                r.bytes(b)?;
            }
            if matches!(name, ".text" | ".data") {
                let expected_flags = if name == ".text" { 6 } else { 3 };
                if kind != 1 || word(h, 8)? != expected_flags {
                    return Err("wrong code or data section type");
                }
                let overlap = |start: usize, len: usize| {
                    len != 0
                        && u64::from(r.off) < start as u64 + len as u64
                        && (start as u64) < u64::from(r.off) + u64::from(r.size)
                };
                if overlap(0, 52)
                    || overlap(p_at, ph.len() * 32)
                    || overlap(word(b, 32)? as usize, sh.len())
                {
                    return Err("feature section overlaps ELF headers");
                }
                for (j, other) in sh.as_chunks::<40>().0.iter().enumerate() {
                    if idx != j
                        && word(other, 4)? != 8
                        && overlap(word(other, 16)? as usize, word(other, 20)? as usize)
                    {
                        return Err("feature section aliases another section");
                    }
                }
            }
            if word(h, 8)? & 2 != 0 && r.size != 0 {
                let end = sum(r.va, r.size)?;
                let load = ph
                    .iter()
                    .find(|p| p.kind == 1 && r.va >= p.range.va && end <= p.range.va + p.mem)
                    .ok_or("unmapped allocated section")?;
                if kind != 8
                    && (sum(load.range.off, r.va - load.range.va)? != r.off
                        || end > sum(load.range.va, load.range.size)?)
                {
                    return Err("section disagrees with PT_LOAD");
                }
                if (word(h, 8)? & 4 != 0 && load.flags != 5)
                    || (word(h, 8)? & 1 != 0 && load.flags != 6)
                {
                    return Err("section permissions disagree with PT_LOAD");
                }
            }
            if sections.insert(name, (idx as u16, r)).is_some() {
                return Err("duplicate section name");
            }
        }
        let section = |n: &str| sections.get(n).map(|v| v.1).ok_or("missing ELF section");
        let dyns = section(".dynamic")?;
        let pd: Vec<_> = ph.iter().filter(|p| p.kind == 2).collect();
        if pd.len() != 1
            || (pd[0].range.va, pd[0].range.off, pd[0].range.size) != (dyns.va, dyns.off, dyns.size)
        {
            return Err("PT_DYNAMIC mismatch");
        }
        let mut dt = BTreeMap::new();
        let mut terminated = false;
        for row in dyns.bytes(b)?.as_chunks::<8>().0 {
            let (tag, v) = (word(row, 0)?, word(row, 4)?);
            if tag == 0 {
                terminated = true;
                break;
            }
            if matches!(tag,7..=9|22|35..=37|0x6000000f..=0x60000012|0x6fffe000..=0x6fffe003)
                || (tag == 30 && v & 4 != 0)
            {
                return Err("unsupported dynamic relocations");
            }
            if tag != 1 && dt.insert(tag, v).is_some() {
                return Err("ambiguous dynamic tag");
            }
        }
        let ds = section(".dynstr")?;
        let sy = section(".dynsym")?;
        let rel = section(".rel.dyn")?;
        let jump = section(".rel.plt")?;
        let pl = section(".plt")?;
        if !terminated || string(ds.bytes(b)?, *dt.get(&14).ok_or("missing SONAME")?)? != soname {
            return Err("CarPlay SONAME mismatch");
        }
        for (tag, expected) in [
            (5, ds.va),
            (10, ds.size),
            (6, sy.va),
            (11, 16),
            (17, rel.va),
            (18, rel.size),
            (19, 8),
            (23, jump.va),
            (2, jump.size),
            (20, 17),
        ] {
            if dt.get(&tag) != Some(&expected) {
                return Err("loader and ELF tables disagree");
            }
        }
        let strings = ds.bytes(b)?;
        let mut symbols = BTreeMap::new();
        let mut entries = Vec::new();
        if sy.size % 16 != 0 || rel.size % 8 != 0 || jump.size % 8 != 0 {
            return Err("unaligned ELF table");
        }
        for s in sy.bytes(b)?.as_chunks::<16>().0 {
            let name = string(strings, word(s, 0)?)?;
            let sym = Symbol {
                value: word(s, 4)?,
                size: word(s, 8)?,
                kind: s[12] & 15,
                section: half(s, 14)?,
            };
            if sym.section != 0
                && !name.is_empty()
                && matches!(s[12] >> 4, 1 | 2)
                && s[13] & 3 == 0
                && symbols.insert(name, sym).is_some()
            {
                return Err("duplicate defined symbol");
            }
            entries.push((name, sym));
        }
        let mut got = BTreeMap::new();
        let mut plt = BTreeMap::new();
        let mut relocs = BTreeMap::new();
        for (table, is_plt) in [(rel, false), (jump, true)] {
            for (i, r) in table.bytes(b)?.as_chunks::<8>().0.iter().enumerate() {
                let at = word(r, 0)?;
                let info = word(r, 4)?;
                let kind = info & 255;
                if kind == 0 {
                    continue;
                }
                if !matches!(kind, 2 | 3 | 21 | 22 | 23)
                    || at & 3 != 0
                    || !ph.iter().any(|p| {
                        p.kind == 1
                            && p.flags == 6
                            && at >= p.range.va
                            && at as u64 + 4 <= p.range.va as u64 + p.mem as u64
                    })
                    || relocs.insert(at, (kind, info >> 8)).is_some()
                {
                    return Err("invalid or overlapping dynamic relocation");
                }
                let (name, _) = entries
                    .get((info >> 8) as usize)
                    .ok_or("invalid relocation symbol")?;
                if is_plt {
                    if kind != 22 || name.is_empty() {
                        return Err("invalid JUMP_SLOT");
                    }
                    // Verify the ARM PLT stub computes the same GOT address as the loader.
                    let addr = sum(pl.va, 20 + 12 * i as u32)?;
                    let ins = block(b, pl.file(addr, 12)?, 12)?;
                    let (a, b, c) = (word(ins, 0)?, word(ins, 4)?, word(ins, 8)?);
                    let imm = |v: u32| (v & 255).rotate_right(2 * ((v >> 8) & 15));
                    if a & 0xfffff000 != 0xe28fc000
                        || b & 0xfffff000 != 0xe28cc000
                        || c & 0xfffff000 != 0xe5bcf000
                        || addr
                            .wrapping_add(8)
                            .wrapping_add(imm(a))
                            .wrapping_add(imm(b))
                            .wrapping_add(c & 4095)
                            != at
                        || plt.insert(*name, addr).is_some()
                    {
                        return Err("PLT stub and relocation disagree");
                    }
                } else if kind == 21 && got.insert(*name, at).is_some() {
                    return Err("ambiguous GOT slot");
                }
                if kind == 23 && info >> 8 != 0 {
                    return Err("unexpected relative relocation symbol");
                }
            }
        }
        Ok(Self {
            data: b,
            ph,
            sections,
            symbols,
            got,
            plt,
            rel: relocs,
        })
    }
    pub fn section(&self, n: &str) -> Result<(u16, Range)> {
        self.sections
            .get(n)
            .copied()
            .ok_or("missing feature section")
    }
    pub fn symbol(&self, n: &str) -> Result<Symbol> {
        self.symbols
            .get(n)
            .copied()
            .ok_or("required symbol missing")
    }
}
