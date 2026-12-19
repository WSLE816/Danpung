//! Structural port of the reviewed upstream CarPlay audio format recipe.
//! The input supplies neither executable fragments nor a list of edits.

pub const FRAGMENT_LEN: u64 = 176;
#[path = "pcm_write.rs"]
mod pcm_write;
const KEY: &[u8] = b"libCarPlayAudio.so";
const FUNCTION_NAMES: [&[u8]; 4] = [
    b"TccCarPlayAudioFeatures_GetSupportedInputFormats",
    b"TccCarPlayAudioFeatures_GetSupportedOutputFormats",
    b"TccCarPlayAudioFeatures_CreateAudioFormatDictionary",
    b"TccCarPlayAudioFeatures_GetFormats",
];
// Keep the width check at the actual read. Address calculations remain
// widened on ARM32, including offsets derived from variable ELF records.
fn half(data: &[u8], at: usize) -> Option<u64> {
    Some(u64::from(u16::from_le_bytes(*data.get(at..)?.first_chunk()?)))
}
fn word(data: &[u8], at: usize) -> Option<u64> {
    Some(u64::from(u32::from_le_bytes(*data.get(at..)?.first_chunk()?)))
}
fn interval(data: &[u8], at: u64, len: u64) -> Option<&[u8]> {
    data.get(usize::try_from(at).ok()?..usize::try_from(at.checked_add(len)?).ok()?)
}
fn inside(at: u64, len: u64, base: u64, size: u64) -> bool {
    at >= base && at - base <= size && len <= size - (at - base)
}
fn overlaps(at: u64, len: u64, base: u64, size: u64) -> bool {
    len != 0 && size != 0 && at < base + size && base < at + len
}
fn string(data: &[u8], at: u64) -> Option<&[u8]> {
    if data.last() != Some(&0) {
        return None;
    }
    let tail = data.get(usize::try_from(at).ok()?..)?;
    Some(&tail[..tail.iter().position(|&b| b == 0)?])
}

#[derive(Clone, Copy, Default)]
struct Segment {
    kind: u64,
    off: u64,
    va: u64,
    file_size: u64,
    mem_size: u64,
    flags: u64,
}
#[derive(Clone, Copy, Default)]
struct Section {
    name: u64,
    kind: u64,
    flags: u64,
    va: u64,
    off: u64,
    len: u64,
    link: u64,
    entsize: u64,
    idx: u64,
}
impl Section {
    fn bytes(self, input: &[u8]) -> Option<&[u8]> {
        interval(input, self.off, self.len)
    }
    fn file(self, addr: u64, len: u64) -> Option<usize> {
        if !inside(addr, len, self.va, self.len) {
            return None;
        }
        usize::try_from(self.off + (addr - self.va)).ok()
    }
}

struct Elf {
    total_len: u64,
    phoff: u64,
    shoff: u64,
    programs: Vec<Segment>,
    sections: Vec<Section>,
    rx: usize,
    rw: usize,
    extra_rx: Option<usize>,
    sym: Section,
    strings: Section,
    text: Section,
    ro: Section,
    plt: Section,
    relplt: Section,
    rel: Section,
    dynamic: Section,
}

impl Elf {
    fn parse(input: &[u8], total_len: u64) -> Option<Self> {
        let h = input.get(..52)?;
        if !h.starts_with(b"\x7fELF\x01\x01\x01")
            || half(h, 16)? != 3
            || half(h, 18)? != 40
            || word(h, 20)? != 1
            || word(h, 36)? != 0x05000000
            || half(h, 40)? != 52
            || half(h, 42)? != 32
            || half(h, 46)? != 40
        {
            return None;
        }
        let (phoff, shoff) = (word(h, 28)?, word(h, 32)?);
        let ph = interval(input, phoff, half(h, 44)? * 32)?;
        let sh = interval(input, shoff, half(h, 48)? * 40)?;
        let mut programs = Vec::new();
        let (mut rx, mut rw, mut dynamic) = (None, None, None);
        let mut extra_rx = None;
        for (i, p) in ph.as_chunks::<32>().0.iter().enumerate() {
            let s = Segment {
                kind: word(p, 0)?,
                off: word(p, 4)?,
                va: word(p, 8)?,
                file_size: word(p, 16)?,
                mem_size: word(p, 20)?,
                flags: word(p, 24)?,
            };
            interval(input, s.off, s.file_size)?;
            if s.va + s.mem_size > u32::MAX as u64 {
                return None;
            }
            if s.kind == 1 {
                let align = word(p, 28)?;
                if s.file_size > s.mem_size
                    || (align > 1 && (!align.is_power_of_two() || s.va % align != s.off % align))
                {
                    return None;
                }
                match s.flags {
                    5 if s.mem_size == s.file_size && rx.is_none() => rx = Some(i),
                    5 if rw.is_some()
                        && i + 1 == ph.len() / 32
                        && s.file_size == ph.len() as u64 + total_len
                        && s.mem_size == s.file_size
                        && s.off == phoff
                        && s.off.is_multiple_of(4096)
                        && s.va.is_multiple_of(4096)
                        && align == 4096 =>
                    {
                        extra_rx = Some(i)
                    }
                    6 if rw.is_none() => rw = Some(i),
                    _ => return None,
                }
            } else if s.kind == 2 && dynamic.replace(i).is_some() {
                return None;
            }
            programs.push(s);
        }
        let (rx, rw) = (rx?, rw?);
        let (r, w) = (programs[rx], programs[rw]);
        if overlaps(r.off, r.file_size, w.off, w.file_size)
            || overlaps(r.va, r.mem_size, w.va, w.mem_size)
        {
            return None;
        }
        if let Some(i) = extra_rx {
            let extra = programs[i];
            if extra.off + extra.file_size != input.len() as u64
                || programs[..i].iter().any(|p| {
                    p.kind == 1
                        && (overlaps(extra.off, extra.file_size, p.off, p.file_size)
                            || extra.va < p.va + p.mem_size)
                })
            {
                return None;
            }
            let mut phdrs = programs.iter().filter(|p| p.kind == 6);
            let table = phdrs.next()?;
            if phdrs.next().is_some()
                || (table.off, table.va, table.file_size, table.mem_size)
                    != (phoff, extra.va, ph.len() as u64, ph.len() as u64)
            {
                return None;
            }
        }
        let sections: Vec<Section> = sh
            .as_chunks::<40>().0.iter()
            .enumerate()
            .map(|(i, s)| Some(Section {
                name: word(s, 0)?,
                kind: word(s, 4)?,
                flags: word(s, 8)?,
                va: word(s, 12)?,
                off: word(s, 16)?,
                len: word(s, 20)?,
                link: word(s, 24)?,
                entsize: word(s, 36)?,
                idx: i as u64,
            }))
            .collect::<Option<_>>()?;
        let names = sections.get(half(h, 50)? as usize)?;
        if names.kind != 3 {
            return None;
        }
        let names = names.bytes(input)?;
        let mut recognized = [None; 8];
        for &s in sections.iter().skip(1) {
            if s.kind != 8 {
                s.bytes(input)?;
            }
            let (idx, kind, flags) = match string(names, s.name)? {
                b".dynsym" => (0, 11, 4),
                b".dynstr" => (1, 3, 4),
                b".text" => (2, 1, 5),
                b".rodata" => (3, 1, 4),
                b".plt" => (4, 1, 5),
                b".rel.plt" => (5, 9, 4),
                b".rel.dyn" => (6, 9, 4),
                b".dynamic" => (7, 6, 4),
                _ => continue,
            };
            if recognized[idx].replace(s).is_some() || s.kind != kind || s.len == 0 {
                return None;
            }
            let mut mappings = programs
                .iter()
                .filter(|p| p.kind == 1 && inside(s.va, s.len, p.va, p.file_size));
            let m = mappings.next()?;
            if mappings.next().is_some()
                || m.flags & flags != flags
                || s.off.checked_sub(m.off)? != s.va - m.va
            {
                return None;
            }
        }
        let [Some(sym), Some(strings), Some(text), Some(ro), Some(plt), Some(relplt), Some(rel), Some(d)] =
            recognized
        else {
            return None;
        };
        let p = programs[dynamic?];
        if (p.off, p.va, p.file_size) != (d.off, d.va, d.len)
            || d.len % 8 != 0
            || sym.link != strings.idx
            || sym.entsize != 16
            || sym.len % 16 != 0
            || [rel, relplt]
                .iter()
                .any(|s| s.link != sym.idx || s.entsize != 8 || s.len % 8 != 0)
        {
            return None;
        }
        Some(Self {
            total_len, phoff,
            shoff,
            programs,
            sections,
            rx,
            rw,
            extra_rx,
            sym,
            strings,
            text,
            ro,
            plt,
            relplt,
            rel,
            dynamic: d,
        })
    }

    fn check_dynamic(&self, input: &[u8]) -> Option<()> {
        let strings = self.strings.bytes(input)?;
        let (mut seen, mut needed) = (0u16, 0u8);
        for item in self.dynamic.bytes(input)?.as_chunks::<8>().0 {
            let (tag, v) = (word(item, 0)?, word(item, 4)?);
            let (bit, expected) = match tag {
                0 => return (seen == 2047 && needed == 3).then_some(()),
                1 => {
                    match string(strings, v)? {
                        b"libtinyalsa.so" => needed |= 1,
                        b"libCarPlayCoreUtils.so" => needed |= 2,
                        _ => (),
                    }
                    continue;
                }
                14 if string(strings, v)? == KEY => (1, v),
                14 => return None,
                5 => (2, self.strings.va),
                6 => (4, self.sym.va),
                10 => (8, self.strings.len),
                11 => (16, 16),
                23 => (32, self.relplt.va),
                2 => (64, self.relplt.len),
                20 => (128, 17),
                17 => (256, self.rel.va),
                18 => (512, self.rel.len),
                19 => (1024, 8),
                7..=9 | 22 | 35..=37 | 0x6000000f..=0x60000012 | 0x6fffe000..=0x6fffe003 => {
                    return None
                }
                30 if v & 4 != 0 => return None,
                _ => continue,
            };
            if seen & bit != 0 || v != expected {
                return None;
            }
            seen |= bit;
        }
        None
    }

    fn check_relocations(&self, input: &[u8], section: Section, jump: bool) -> Option<()> {
        let rw = self.programs[self.rw];
        for r in section.bytes(input)?.as_chunks::<8>().0 {
            let (at, info) = (word(r, 0)?, word(r, 4)?);
            let (kind, sym) = (info & 255, info >> 8);
            if at & 3 != 0 || sym >= self.sym.len / 16 || !inside(at, 4, rw.va, rw.mem_size) {
                return None;
            }
            if !(if jump {
                kind == 22 && sym != 0
            } else {
                (kind == 23 && sym == 0) || (kind == 21 && sym != 0)
            }) {
                return None;
            }
        }
        Some(())
    }

    fn check_space(&self, input: &[u8], file: u64, va: u64, patched: bool) -> Option<()> {
        let n = self.total_len;
        let padding = interval(input, file, n)?;
        if va & 3 != 0
            || va + n > u32::MAX as u64
            || overlaps(file, n, 0, 52)
            || overlaps(file, n, self.phoff, self.programs.len() as u64 * 32)
            || overlaps(file, n, self.shoff, self.sections.len() as u64 * 40)
        {
            return None;
        }
        for s in &self.sections {
            if (s.kind != 8 && overlaps(file, n, s.off, s.len))
                || (s.flags & 2 != 0 && overlaps(va, n, s.va, s.len))
            {
                return None;
            }
        }
        for (i, p) in self.programs.iter().enumerate() {
            if i == self.rx {
                continue;
            }
            if overlaps(file, n, p.off, p.file_size) || overlaps(va, n, p.va, p.mem_size) {
                return None;
            }
            if p.kind == 1
                && p.mem_size != 0
                && va >> 12 <= (p.va + p.mem_size - 1) >> 12
                && (va + n - 1) >> 12 >= p.va >> 12
            {
                return None;
            }
        }
        (patched || padding.iter().all(|&b| b == 0)).then_some(())
    }
}

struct Symbols {
    functions: [u64; 4],
    sizes: [u64; 4],
    plt: [u64; 3],
    media: u64,
    default_format: u64,
}
impl Symbols {
    fn resolve(e: &Elf, input: &[u8]) -> Option<Self> {
        const IMPORTS: [&[u8]; 7] = [
            b"CFArrayAppendValue",
            b"CFRelease",
            b"CFEqual",
            b"pcm_open",
            b"pcm_close",
            b"pcm_read",
            b"pcm_write",
        ];
        let strings = e.strings.bytes(input)?;
        let mut functions = [None; 4];
        let mut sizes = [0; 4];
        let mut imports = [None; 7];
        for (i, sym) in e.sym.bytes(input)?.as_chunks::<16>().0.iter().enumerate().skip(1) {
            let name = string(strings, word(sym, 0)?)?;
            if let Some(k) = FUNCTION_NAMES.iter().position(|&v| v == name) {
                let value = word(sym, 4)?;
                if sym[12] != 0x12
                    || sym[13] & 3 != 0
                    || value & 1 == 0
                    || half(sym, 14)? != e.text.idx
                    || word(sym, 8)? < 12
                    || word(sym, 8)? % 2 != 0
                    || !inside(value - 1, word(sym, 8)?, e.text.va, e.text.len)
                    || functions[k].replace(value - 1).is_some()
                {
                    return None;
                }
                sizes[k] = word(sym, 8)?;
            }
            if let Some(k) = IMPORTS.iter().position(|&v| v == name) {
                if half(sym, 14)? != 0 || sym[12] != 0x12 || imports[k].replace(i as u64).is_some() {
                    return None;
                }
            }
        }
        let [Some(a), Some(b), Some(c), Some(d)] = functions else {
            return None;
        };
        if imports.contains(&None) {
            return None;
        }
        let mut got = [None; 7];
        for rel in e.relplt.bytes(input)?.as_chunks::<8>().0 {
            let info = word(rel, 4)?;
            if let Some(k) = imports.iter().position(|&i| i == Some(info >> 8)) {
                if info & 255 != 22 || got[k].replace(word(rel, 0)?).is_some() {
                    return None;
                }
            }
        }
        if got.contains(&None) {
            return None;
        }
        let mut plt = [0; 3];
        let plt_code = e.plt.bytes(input)?;
        for k in 0..3 {
            let mut found = None;
            for off in (0..plt_code.len().checked_sub(11)?).step_by(4) {
                let va = e.plt.va + off as u64;
                if plt_got(plt_code, off, va) == got[k] && found.replace(va).is_some() {
                    return None;
                }
            }
            plt[k] = found?;
        }
        let ro = e.ro.bytes(input)?;
        let mut media = None;
        let mut default_format = None;
        for i in (24..ro.len()).step_by(4) {
            if ro.len() - i < 34 {
                break;
            }
            if word(ro, i)? == 0x10756
                && word(ro, i + 4)? == 0x7fffffff
                && &ro[i + 8..i + 16] == b"default\0"
                && word(ro, i + 16)? == 0x10756 && word(ro, i + 20)? == 0x7fffffff
                && ro.get(i + 24..i + 42) == Some(b"audioInputFormats\0")
                && default_format.replace(e.ro.va + i as u64).is_some()
            {
                return None;
            }
            if word(ro, i - 24)? == 0x10756
                && word(ro, i - 20)? == 0x7fffffff
                && &ro[i - 16..i - 2] == b"compatibility\0"
                && word(ro, i)? == 0x10756
                && word(ro, i + 4)? == 0x7fffffff
                && &ro[i + 8..i + 16] == b"media\0\0\0"
                && word(ro, i + 16)? == 0x10756
                && word(ro, i + 20)? == 0x7fffffff
                && &ro[i + 24..i + 34] == b"telephony\0"
                && media.replace(e.ro.va + i as u64).is_some()
            {
                return None;
            }
        }
        Some(Self {
            functions: [a, b, c, d],
            sizes,
            plt,
            default_format: default_format?,
            media: media?,
        })
    }

    fn unique(
        &self,
        e: &Elf,
        input: &[u8],
        k: usize,
        mut fits: impl FnMut(&[u8], u64) -> bool,
    ) -> Option<u64> {
        let base = self.functions[k];
        let off = e.text.file(base, self.sizes[k])?;
        let body = input.get(off..off + self.sizes[k] as usize)?;
        let mut found = None;
        for i in (0..body.len()).step_by(2) {
            if fits(&body[i..], base + i as u64) && found.replace(base + i as u64).is_some() {
                return None;
            }
        }
        found
    }
}

fn plt_got(code: &[u8], off: usize, va: u64) -> Option<u64> {
    let (a, b, c) = (
        word(code, off)? as u32,
        word(code, off + 4)? as u32,
        word(code, off + 8)? as u32,
    );
    if a & 0xfffff000 != 0xe28fc000 || b & 0xfffff000 != 0xe28cc000 || c & 0xfffff000 != 0xe5bcf000
    {
        return None;
    }
    fn imm(v: u32) -> u32 {
        (v & 255).rotate_right((v >> 8 & 15) * 2)
    }
    Some(
        (va as u32)
            .wrapping_add(8)
            .wrapping_add(imm(a))
            .wrapping_add(imm(b))
            .wrapping_add(c & 4095) as u64,
    )
}

#[derive(Clone, Copy, PartialEq)]
enum Call {
    Jump,
    Thumb,
    Arm,
}
impl Call {
    fn encode(self, from: u64, to: u64) -> Option<[u8; 4]> {
        let mut pc = from + 4;
        if self == Self::Arm {
            pc &= !3;
            if to & 3 != 0 {
                return None;
            }
        }
        let distance = to as i64 - pc as i64;
        if !(-16777216..=16777214).contains(&distance) || distance & 1 != 0 {
            return None;
        }
        let v = distance as u32;
        let sign = v >> 24 & 1;
        let hi = (0xf000 | sign << 10 | ((v >> 12) & 1023)) as u16;
        let op = match self {
            Self::Jump => 0x9000,
            Self::Thumb => 0xd000,
            Self::Arm => 0xc000,
        };
        let lo = (op
            | (1 ^ sign ^ (v >> 23 & 1)) << 13
            | (1 ^ sign ^ (v >> 22 & 1)) << 11
            | ((v >> 1) & 2047)) as u16;
        let (a, b) = (hi.to_le_bytes(), lo.to_le_bytes());
        Some([a[0], a[1], b[0], b[1]])
    }
}

// Instruction encodings in the assembly fragment describe the arguments that
// have to be live at each call. Match those arguments inside the named exports.
struct Sites {
    callers: [u64; 4],
    resume: u64,
    literal: u32,
}

impl Sites {
    fn discover(e: &Elf, input: &[u8], sym: &Symbols) -> Option<Self> {
        // Verify each exported entry's register saves and stack-frame contract
        // before a caller may dispatch to a pinned fragment.
        for (k, prefix) in [
            (0, &[0xf0, 0xb5][..]),
            (1, &[0xf0, 0xb5][..]),
            (2, &[0x2d, 0xe9, 0xf0, 0x4f][..]),
            (3, &[0xf0, 0xb5][..]),
        ] {
            let off = e.text.file(sym.functions[k], prefix.len() as u64)?;
            if !input[off..].starts_with(prefix) {
                return None;
            }
            for other in k + 1..4 {
                if overlaps(
                    sym.functions[k],
                    sym.sizes[k],
                    sym.functions[other],
                    sym.sizes[other],
                ) {
                    return None;
                }
            }
        }
        for k in [0, 1] {
            sym.unique(e, input, k, |x, _| {
                x.starts_with(&[0x85, 0xb0, 0x7b, 0x44, 0x1e, 0x68])
            })?;
        }
        sym.unique(e, input, 2, |x, _| {
            x.starts_with(&[
                0x89, 0xb0, 0x14, 0x2e, 0xfa, 0x44, 0x80, 0x46, 0x89, 0x46, 0x14, 0x46, 0x07, 0x93,
            ])
        })?;
        sym.unique(e, input, 3, |x, _| {
            x.starts_with(&[0x87, 0xb0, 0x04, 0x46, 0x0e, 0x46])
        })?;
        // The input ABI returns a two-register format mask for the connection kind.
        sym.unique(e, input, 0, |x, _| {
            x.len() >= 10
                && half(x, 0) == Some(0x4614)
                && half(x, 2).is_some_and(|v| v & 0xff00 == 0xdd00)
                && half(x, 4) == Some(0x2c01)
                && half(x, 6).is_some_and(|v| v & 0xff00 == 0xd000)
                && half(x, 8) == Some(0x2d64)
        })?;
        // Output flags follow CFEqual(media). The untouched narrow branch still
        // names the stock epilogue on both the first and every subsequent pass.
        let seq = sym.unique(e, input, 1, |x, va| {
            x.len() >= 18
                && half(x, 0).is_some_and(|v| v & 0xff00 == 0x4900)
                && half(x, 2) == Some(0x4638)
                && half(x, 4) == Some(0x4479)
                && half(x, 6) == Some(0x3198)
                && transfer(x, 8, va + 8, Call::Arm, sym.plt[2])
                && half(x, 16).is_some_and(|v| v & 0xf800 == 0xe000)
        })?;
        let fo = e.text.file(seq, 18)?;
        let literal_addr = ((seq + 4) & !3) + 4 * (half(input, fo)? & 255);
        let fetch = e.text.file(literal_addr, 4)?;
        if !inside(literal_addr, 4, sym.functions[1], sym.sizes[1])
            || (word(input, fetch)? as u32)
                .wrapping_add((seq + 8) as u32)
                .wrapping_add(152) as u64
                != sym.media
        {
            return None;
        }
        let branch = half(input, fo + 16)?;
        let displacement = ((branch as i16) << 5 >> 4) as i64;
        let resume = u64::try_from((seq + 20) as i64 + displacement).ok()?;
        if !inside(resume, 6, sym.functions[1], sym.sizes[1]) {
            return None;
        }
        let epilogue = e.text.file(resume, 6)?;
        if !input[epilogue..].starts_with(&[0x10, 0x46, 0x05, 0xb0, 0xf0, 0xbd]) {
            return None;
        }

        // Both 64-bit returns must be captured/combined with the expected regs.
        let dict = sym.unique(e, input, 2, |x, _| {
            x.len() >= 32
                && x.starts_with(&[0x22, 0x46, 0x40, 0x46, 0x49, 0x46])
                && x[10..20] == [0x22, 0x46, 0x06, 0x46, 0x0f, 0x46, 0x40, 0x46, 0x49, 0x46]
                && x[24..32] == [0x40, 0xea, 0x06, 0x02, 0x41, 0xea, 0x07, 0x03]
        })?;

        // GetFormats uses r5 for the array, r4 for connection kind, and a stack
        // error slot. Verify the actual CF/format call destinations on both sides.
        let block = sym.unique(e, input, 3, |x, va| {
            x.len() >= 30
                && x.starts_with(&[0x28, 0x46, 0x39, 0x46])
                && transfer(x, 4, va + 4, Call::Arm, sym.plt[0])
                && half(x, 8) == Some(0x4638)
                && transfer(x, 10, va + 10, Call::Arm, sym.plt[1])
                && x[18..26] == [0x79, 0x44, 0xe8, 0x31, 0x65, 0x20, 0x05, 0xab]
                && transfer(x, 26, va + 26, Call::Thumb, sym.functions[2])
        })?;
        let hook = block + 14;
        let literal = (sym.default_format as u32)
            .wrapping_sub(232)
            .wrapping_sub((hook + 8) as u32);
        Some(Self {
            callers: [seq + 12, dict + 6, dict + 20, hook],
            resume,
            literal,
        })
    }
}

fn transfer(buf: &[u8], off: usize, va: u64, kind: Call, to: u64) -> bool {
    kind.encode(va, to)
        .is_some_and(|bytes| buf.get(off..off + 4) == Some(&bytes))
}

#[derive(Clone, Copy)]
struct Placement {
    file: u64,
    va: u64,
    new_table: bool,
}

impl Placement {
    fn appended(e: &Elf, input: &[u8]) -> Option<Self> {
        fn page(n: u64) -> Option<u64> {
            Some(n.checked_add(4095)? & !4095)
        }
        let n = e.programs.len();
        // ELF32 KitKat accepts at most 64 KiB of program headers.
        if n + 1 > 65536 / 32 {
            return None;
        }
        let mut phdr = e.programs.iter().filter(|p| p.kind == 6);
        let old = phdr.next()?;
        let rx = e.programs[e.rx];
        if phdr.next().is_some()
            || old.off != e.phoff
            || old.file_size != n as u64 * 32
            || old.mem_size != old.file_size
            || !inside(old.off, old.file_size, rx.off, rx.file_size)
            || old.va != rx.va + (old.off - rx.off)
        {
            return None;
        }
        let table_len = (n + 1) as u64 * 32;
        let file = page(input.len() as u64)? + table_len;
        let end = e
            .programs
            .iter()
            .filter(|p| p.kind == 1)
            .map(|p| p.va + p.mem_size)
            .max()?;
        let va = page(end)? + table_len;
        if va + e.total_len > u32::MAX as u64 || file + e.total_len > u32::MAX as u64 {
            return None;
        }
        Some(Self {
            file,
            va,
            new_table: true,
        })
    }

    fn write(self, e: &Elf, input: &[u8], out: &mut Vec<u8>) -> Option<()> {
        let rx = e.programs[e.rx];
        if !self.new_table {
            let p = e.phoff as usize + e.rx * 32;
            let size = (rx.file_size + e.total_len) as u32;
            out[p + 16..p + 20].copy_from_slice(&size.to_le_bytes());
            out[p + 20..p + 24].copy_from_slice(&size.to_le_bytes());
            return Some(());
        }
        let count = e.programs.len() + 1;
        let bytes = count * 32;
        let table = self.file as usize - bytes;
        let mapped = (self.va - bytes as u64) as u32;
        let size = (bytes + e.total_len as usize) as u32;
        out.resize(self.file as usize + e.total_len as usize, 0);
        out[table..table + bytes - 32].copy_from_slice(interval(
            input,
            e.phoff,
            (bytes - 32) as u64,
        )?);
        let write_record = |out: &mut [u8], start: usize, v: [u32; 8]| {
            for (i, w) in v.iter().enumerate() {
                out[start + i * 4..start + i * 4 + 4].copy_from_slice(&w.to_le_bytes());
            }
        };
        let h = e.programs.iter().position(|p| p.kind == 6)?;
        write_record(
            out,
            table + h * 32,
            [
                6,
                table as u32,
                mapped,
                mapped,
                bytes as u32,
                bytes as u32,
                4,
                4,
            ],
        );
        write_record(
            out,
            table + bytes - 32,
            [1, table as u32, mapped, mapped, size, size, 5, 4096],
        );
        out[28..32].copy_from_slice(&(table as u32).to_le_bytes());
        out[44..46].copy_from_slice(&(count as u16).to_le_bytes());
        Some(())
    }
}

fn apply_recipe(input: &[u8], prototype: &[u8], e: &Elf, sym: &Symbols, observer: Option<&[u8]>) -> Option<Vec<u8>> {
    let sites = Sites::discover(e, input, sym)?;
    let [_, in_call, out_call, formats] = sites.callers;
    let mut offsets = [0usize; 4];
    for (i, &va) in sites.callers.iter().enumerate() {
        offsets[i] = e.text.file(va, 4)?;
    }
    let pc_ldr = half(input, offsets[3])?;
    let pre = pc_ldr & 0xff00 == 0x4900 && half(input, offsets[3] + 2)? == 0x4622;
    if pre {
        let address = ((formats + 4) & !3) + 4 * (pc_ldr & 255);
        if !inside(address, 4, sym.functions[3], sym.sizes[3])
            || word(input, e.text.file(address, 4)?)? != sites.literal as u64
        {
            return None;
        }
    }
    let kinds = [Call::Jump, Call::Thumb, Call::Thumb, Call::Thumb];
    let entries = [0, 0x8a, 0x52, 0x14];
    let original = [
        input.get(offsets[0]..offsets[0] + 4)? == [0, 0x22, 0, 0x21],
        transfer(input, offsets[1], in_call, Call::Thumb, sym.functions[0]),
        transfer(input, offsets[2], out_call, Call::Thumb, sym.functions[1]),
        pre,
    ];
    let patched = match original {
        [true, true, true, true] => false,
        [false, false, false, false] => true,
        _ => return None,
    };
    let rx = e.programs[e.rx];
    let place = if let Some(i) = e.extra_rx {
        if !patched {
            return None;
        }
        let extra = e.programs[i];
        Placement {
            file: extra.off + extra.file_size - e.total_len,
            va: extra.va + extra.mem_size - e.total_len,
            new_table: true,
        }
    } else if patched {
        let edge = rx.file_size.checked_sub(e.total_len)?;
        e.check_space(input, rx.off + edge, rx.va + edge, true)?;
        Placement {
            file: rx.off + edge,
            va: rx.va + edge,
            new_table: false,
        }
    } else if e
        .check_space(input, rx.off + rx.file_size, rx.va + rx.file_size, false)
        .is_some()
    {
        Placement {
            file: rx.off + rx.file_size,
            va: rx.va + rx.file_size,
            new_table: false,
        }
    } else {
        Placement::appended(e, input)?
    };

    let va = place.va;
    let mut fragment = prototype.to_vec();
    for (off, to, kind) in [
        (0x10, sites.resume, Call::Jump),
        (0x2c, sym.functions[2], Call::Thumb),
        (0x3c, sym.plt[0], Call::Arm),
        (0x42, sym.plt[1], Call::Arm),
        (0x58, sym.functions[1], Call::Thumb),
        (0x90, sym.functions[0], Call::Thumb),
    ] {
        fragment[off..off + 4].copy_from_slice(&kind.encode(va + off as u64, to)?);
    }
    fragment[0xa8..0xac].copy_from_slice(
        &(sym.media as u32)
            .wrapping_sub((va + 0x2a) as u32)
            .to_le_bytes(),
    );
    fragment[0xac..0xb0].copy_from_slice(&sites.literal.to_le_bytes());
    let mut out = input.to_vec();
    if !patched {
        place.write(e, input, &mut out)?;
    }
    for i in 0..4 {
        let wanted = kinds[i].encode(sites.callers[i], va + entries[i])?;
        let dst = &mut out[offsets[i]..offsets[i] + 4];
        if patched && dst != wanted {
            return None;
        }
        dst.copy_from_slice(&wanted);
    }
    if let Some(code) = observer {
        let tail = pcm_write::instrument(e, input, &mut out, va + FRAGMENT_LEN, code, patched)?;
        fragment.extend(tail);
    }
    let dst = out.get_mut(place.file as usize..place.file as usize + fragment.len())?;
    if patched && dst != fragment {
        return None;
    }
    dst.copy_from_slice(&fragment);
    Some(out)
}
pub fn apply_parts(input: &[u8], prototype: &[u8], observer: Option<&[u8]>) -> Result<Vec<u8>, String> {
    const EXPECTED: [u8; 32] = [
        0xe0, 0x52, 0xb4, 0xa3, 0x00, 0x1f, 0x34, 0xda, 0xf2, 0xde, 0x60, 0x8e, 0xb1, 0xfc, 0x09,
        0xf4, 0x65, 0x13, 0xbe, 0xb6, 0x02, 0x4e, 0xea, 0x3b, 0xa9, 0x35, 0x5f, 0x1a, 0x81, 0xa3,
        0x2d, 0xbf,
    ];
    if prototype.len() != FRAGMENT_LEN as usize
        || crate::assembly_slots::sha256(prototype) != EXPECTED
    {
        return Err("unexpected assembled audio format feature".into());
    }
    if observer.is_some_and(|v| v.len() != pcm_write::SIZE || crate::assembly_slots::sha256(v) != pcm_write::DIGEST) {
        return Err("unexpected assembled PCM observer".into());
    }
    let total_len = FRAGMENT_LEN + observer.map_or(0, |x| x.len() as u64);
    let e = Elf::parse(input, total_len).ok_or("unsupported CarPlay audio ELF layout")?;
    e.check_dynamic(input)
        .ok_or("unsupported CarPlay audio dynamic table")?;
    e.check_relocations(input, e.rel, false)
        .ok_or("unsupported CarPlay audio data relocations")?;
    e.check_relocations(input, e.relplt, true)
        .ok_or("unsupported CarPlay audio PLT relocations")?;
    let sym = Symbols::resolve(&e, input).ok_or("unrecognized CarPlay audio symbols")?;
    let output = apply_recipe(input, prototype, &e, &sym, observer)
        .ok_or("unrecognized CarPlay audio code or placement")?;
    if output != input {
        let after = Elf::parse(&output, total_len).ok_or("invalid post-patch CarPlay audio layout")?;
        let symbols =
            Symbols::resolve(&after, &output).ok_or("invalid post-patch CarPlay audio symbols")?;
        if apply_recipe(&output, prototype, &after, &symbols, observer).as_deref() != Some(output.as_slice())
        {
            return Err("post-patch CarPlay audio relocation mismatch".into());
        }
    }
    Ok(output)
}
