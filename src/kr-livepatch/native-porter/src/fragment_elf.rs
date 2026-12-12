//! Validate the loader's view of a candidate library before a structure-matched edit.
use crate::assembly_slots;

type Result<T> = core::result::Result<T, &'static str>;

fn part(bytes: &[u8], start: usize, len: usize) -> Result<&[u8]> {
    bytes
        .get(start..start.checked_add(len).ok_or("ELF range overflow")?)
        .ok_or("truncated ELF")
}

fn u16_at(bytes: &[u8], at: usize) -> Result<usize> {
    Ok(u16::from_le_bytes(part(bytes, at, 2)?.try_into().unwrap()) as usize)
}

fn u32_at(bytes: &[u8], at: usize) -> Result<usize> {
    Ok(u32::from_le_bytes(part(bytes, at, 4)?.try_into().unwrap()) as usize)
}

#[derive(Clone, Copy)]
struct Text {
    file: usize,
    va: usize,
    size: usize,
}

fn overlap(a: u64, len_a: u64, b: u64, len_b: u64) -> bool {
    len_a != 0 && len_b != 0 && a < b + len_b && b < a + len_a
}

struct Image<'a> {
    bytes: &'a [u8],
    programs: &'a [u8],
    text: Text,
}

impl<'a> Image<'a> {
    fn read(bytes: &'a [u8]) -> Result<Self> {
        let ph = u32_at(bytes, 28)?;
        let sh = u32_at(bytes, 32)?;
        let programs = part(bytes, ph, u16_at(bytes, 44)? * 32)?;
        let sections = part(bytes, sh, u16_at(bytes, 48)? * 40)?;
        let names = part(sections, u16_at(bytes, 50)? * 40, 40)?;
        let strings = part(bytes, u32_at(names, 16)?, u32_at(names, 20)?)?;
        let mut text = None;
        for section in sections.chunks_exact(40) {
            let name = strings
                .get(u32_at(section, 0)?..)
                .ok_or("invalid ELF section name")?;
            if name.starts_with(b".text\0") {
                let region = Text {
                    file: u32_at(section, 16)?,
                    va: u32_at(section, 12)?,
                    size: u32_at(section, 20)?,
                };
                if text.replace(region).is_some() {
                    return Err("ambiguous .text");
                }
            }
        }
        let text = text.ok_or("missing .text")?;
        let touches_text = |offset: usize, size: usize| {
            overlap(
                text.file as u64,
                text.size as u64,
                offset as u64,
                size as u64,
            )
        };
        if touches_text(0, 52)
            || touches_text(ph, programs.len())
            || touches_text(sh, sections.len())
        {
            return Err("assembly text overlaps ELF metadata");
        }
        // An alias of .text would let a write change another section or PT_LOAD at a different VA.
        let mut text_maps = 0;
        for p in programs.chunks_exact(32) {
            let off = u32_at(p, 4)?;
            let size = u32_at(p, 16)?;
            part(bytes, off, size)?;
            if u32_at(p, 0)? == 1 {
                let va = u32_at(p, 8)?;
                let memory = u32_at(p, 20)?;
                let align = u32_at(p, 28)?;
                if size > memory
                    || va as u64 + memory as u64 > 1u64 << 32
                    || (align > 1 && (!align.is_power_of_two() || off % align != va % align))
                {
                    return Err("invalid assembly load segment");
                }
                if touches_text(off, size) {
                    text_maps += 1;
                }
            } else if touches_text(off, size) {
                return Err("assembly text overlaps auxiliary program header data");
            }
        }
        if text_maps != 1 {
            return Err("assembly text has aliased file mappings");
        }
        let mut text_sections = 0;
        for s in sections.chunks_exact(40) {
            let off = u32_at(s, 16)?;
            let size = u32_at(s, 20)?;
            let va = u32_at(s, 12)?;
            let kind = u32_at(s, 4)?;
            let alloc = u32_at(s, 8)? & 2 != 0;
            if kind != 8 {
                part(bytes, off, size)?;
            }
            if (kind != 8 && touches_text(off, size))
                || (alloc && overlap(text.va as u64, text.size as u64, va as u64, size as u64))
            {
                text_sections += 1;
            }
        }
        if text_sections != 1 {
            return Err("assembly text has aliased sections");
        }
        Ok(Self {
            bytes,
            programs,
            text,
        })
    }

    // Resolve a complete readable, uniquely file-backed region. The dynamic records and
    // strings used to validate a patch must be outside the executable code being examined.
    fn metadata(&self, addr: usize, size: usize) -> Result<usize> {
        if size == 0 || addr as u64 + size as u64 > 1u64 << 32 {
            return Err("invalid dynamic pointer");
        }
        let mut hit = None;
        for p in self.programs.chunks_exact(32) {
            if u32_at(p, 0)? != 1 {
                continue;
            }
            let va = u32_at(p, 8)?;
            if !overlap(va as u64, u32_at(p, 20)? as u64, addr as u64, size as u64) {
                continue;
            }
            let relative = addr.checked_sub(va).ok_or("partially mapped metadata")?;
            if u32_at(p, 24)? & 4 == 0
                || u32_at(p, 16)?
                    .checked_sub(relative)
                    .is_none_or(|len| size > len)
            {
                return Err("unreadable or partially mapped metadata");
            }
            let pos = u32_at(p, 4)?
                .checked_add(relative)
                .ok_or("dynamic pointer overflow")?;
            if hit.replace(pos).is_some()
                || overlap(
                    pos as u64,
                    size as u64,
                    self.text.file as u64,
                    self.text.size as u64,
                )
            {
                return Err("aliased dynamic metadata");
            }
        }
        hit.ok_or("unmapped dynamic metadata")
    }

    fn dynamic(&self) -> Result<[Option<usize>; 24]> {
        let mut table = None;
        for p in self.programs.chunks_exact(32) {
            if u32_at(p, 0)? == 2 {
                let size = u32_at(p, 16)?;
                let off = self.metadata(u32_at(p, 8)?, size)?;
                if off != u32_at(p, 4)?
                    || size % 8 != 0
                    || table.replace(part(self.bytes, off, size)?).is_some()
                {
                    return Err("invalid dynamic table");
                }
            }
        }
        let mut tags = [None; 24];
        for entry in table.ok_or("missing dynamic table")?.chunks_exact(8) {
            match u32_at(entry, 0)? {
                0 => return Ok(tags),
                tag @ (2 | 5 | 7 | 8 | 9 | 10 | 14 | 17 | 18 | 19 | 20 | 23) => {
                    if tags[tag].replace(u32_at(entry, 4)?).is_some() {
                        return Err("duplicate dynamic tag");
                    }
                }
                35..=37 | 0x6000_000f..=0x6000_0012 | 0x6fff_e000 | 0x6fff_e001 | 0x6fff_e003 => {
                    return Err("unsupported packed relocations");
                }
                _ => {}
            }
        }
        Err("unterminated dynamic table")
    }
}

#[derive(Clone, Copy, Default)]
struct Table {
    offset: usize,
    size: usize,
    stride: usize,
}

struct Relocations([Table; 3]);

impl Relocations {
    fn read(image: &Image, soname: &[u8]) -> Result<Self> {
        let tags = image.dynamic()?;
        let size = tags[10].ok_or("missing dynamic string table size")?;
        let offset = image.metadata(tags[5].ok_or("missing dynamic string table")?, size)?;
        let strings = part(image.bytes, offset, size)?;
        let index = tags[14].ok_or("missing dynamic SONAME")?;
        let name = strings.get(index..).ok_or("invalid dynamic SONAME")?;
        if strings.first() != Some(&0)
            || soname.is_empty()
            || name.get(..soname.len()) != Some(soname)
            || name.get(soname.len()) != Some(&0)
        {
            return Err("library SONAME does not match assembly recipe");
        }
        let mut tables = [Table::default(); 3];
        for (entry, (pointer, length, kind)) in [(17, 18, 19), (7, 8, 9), (23, 2, 20)]
            .into_iter()
            .enumerate()
        {
            if tags[pointer].is_none()
                && tags[length].is_none()
                && (entry != 2 || tags[kind].is_none())
            {
                continue;
            }
            let addr = tags[pointer].ok_or("incomplete relocation description")?;
            let size = tags[length].ok_or("incomplete relocation description")?;
            let stride = match (entry, tags[kind]) {
                (0, Some(8)) | (2, Some(17)) => 8,
                (1, Some(12)) | (2, Some(7)) => 12,
                _ => return Err("invalid relocation entry kind or size"),
            };
            if size % stride != 0 {
                return Err("invalid relocation table size");
            }
            if size != 0 {
                tables[entry] = Table {
                    offset: image.metadata(addr, size)?,
                    size,
                    stride,
                };
            }
        }
        Ok(Self(tables))
    }

    fn check_slot(&self, bytes: &[u8], start: u64, size: usize) -> Result<()> {
        for table in self.0.iter().filter(|table| table.size != 0) {
            for entry in part(bytes, table.offset, table.size)?.chunks_exact(table.stride) {
                let kind = u32_at(entry, 4)? & 255;
                let width = match kind {
                    0 => continue,
                    13 => 8, // R_ARM_TLS_DESC covers two words.
                    20 => return Err("variable-width COPY relocation is unsupported"),
                    _ => 4,
                };
                let location = u32_at(entry, 0)? as u64;
                if overlap(start, size as u64, location, width) {
                    return Err("assembly slot intersects a dynamic relocation");
                }
            }
        }
        Ok(())
    }
}

pub(super) fn apply(bytes: &mut [u8], soname: &[u8], rules: &[u8]) -> Result<()> {
    let image = Image::read(bytes)?;
    let relocations = Relocations::read(&image, soname)?;
    for rule in rules.split(|&b| b == b',') {
        // locate checks the complete rule, including geometry, SHA-256 and Thumb alignment.
        let (window, _) = assembly_slots::locate(bytes, rule)?;
        let spec = core::str::from_utf8(rule).map_err(|_| "invalid assembly feature rule")?;
        let mut fields = spec.split(':');
        let slot: usize = fields
            .nth(2)
            .ok_or("missing slot offset")?
            .parse()
            .map_err(|_| "invalid slot offset")?;
        let width = fields.nth(2).ok_or("missing assembled bytes")?.len() / 2;
        let start = image.text.va as u64 + (window - image.text.file + slot) as u64;
        relocations.check_slot(bytes, start, width)?;
    }
    // Shared r4 implementation validates every postimage and rejects mixed and overlapping slots
    // before committing the mutations. The caller publishes the resulting file atomically.
    assembly_slots::apply(bytes, rules, false)
}
