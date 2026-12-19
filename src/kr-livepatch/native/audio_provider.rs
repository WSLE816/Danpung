//! Loader-visible symbols shared by the installer audit and the scoped audio converter.
pub(super) type Check<T> = Result<T, i32>;
pub(super) const BAD_ELF: i32 = 21;
pub(super) const NO_EXPORT: i32 = 22;
pub(super) const UNQUALIFIED: i32 = 23;
pub(super) const CODEC_IMPORTS: [&str; 6] = [
    "dlopen",
    "dlsym",
    "calloc",
    "free",
    "_LogCategory_Initialize",
    "LogPrintF",
];

pub(super) const UTILS: &[(&str, Option<&str>)] = &[
    (
        "AudioConverterNew",
        Some("5880a399bdc910b08c9ab3df7874f129"),
    ),
    (
        "AudioConverterDispose",
        Some("a8aba779b41d8f971b4efc0a3fc888d6"),
    ),
    (
        "AudioConverterReset",
        Some("757c25f05446a659060c9f1430e159db"),
    ),
    (
        "AudioConverterSetProperty",
        Some("8c71c80d0d0ebc4f2f0d1bbe6b2afd25"),
    ),
    (
        "AudioConverterFillComplexBuffer",
        Some("1db16d5a6ccf9fc429c9bc990a798633"),
    ),
    ("aacDecoder_Open", None),
    ("aacDecoder_ConfigRaw", None),
    ("aacDecoder_Fill", None),
    ("aacDecoder_DecodeFrame", None),
    ("aacDecoder_GetStreamInfo", None),
    ("aacDecoder_Close", None),
];
pub(super) const OPUS: &[(&str, Option<&str>)] = &[
    ("opus_decoder_create", None),
    ("opus_decode", None),
    ("opus_decoder_destroy", None),
    ("opus_encoder_create", None),
    ("opus_encode", None),
    ("opus_encoder_destroy", None),
    ("opus_encoder_ctl", None),
];

fn region(data: &[u8], offset: usize, length: usize) -> Check<&[u8]> {
    data.get(offset..offset.checked_add(length).ok_or(BAD_ELF)?)
        .ok_or(BAD_ELF)
}

// Validate fixed records and dynamically indexed buckets at the same boundary.
fn word(record: &[u8], at: usize) -> Check<u32> {
    let bytes = record.get(at..).and_then(<[_]>::first_chunk).ok_or(BAD_ELF)?;
    Ok(u32::from_le_bytes(*bytes))
}

fn half(record: &[u8], at: usize) -> Check<u16> {
    let bytes = record.get(at..).and_then(<[_]>::first_chunk).ok_or(BAD_ELF)?;
    Ok(u16::from_le_bytes(*bytes))
}

fn named(strings: &[u8], index: u32, name: &str) -> bool {
    strings.get(index as usize..).is_some_and(|tail| {
        tail.get(..name.len()) == Some(name.as_bytes()) && tail.get(name.len()) == Some(&0)
    })
}

struct Image<'a> {
    data: &'a [u8],
    headers: &'a [u8],
}

impl<'a> Image<'a> {
    // A dynamic pointer must designate a complete, uniquely file-backed range.
    fn mapping(&self, addr: u32, count: usize, flags: u32) -> Check<(usize, &'a [u8])> {
        let end = u64::from(addr) + count as u64;
        if count == 0 || end > 1u64 << 32 {
            return Err(BAD_ELF);
        }
        let mut found = None;
        for header in self.headers.as_chunks::<32>().0 {
            if word(header, 0)? != 1 { continue; }
            let start = u64::from(word(header, 8)?);
            if start >= end || start + u64::from(word(header, 20)?) <= u64::from(addr) {
                continue;
            }
            if found.is_some()
                || start > u64::from(addr)
                || end > start + u64::from(word(header, 16)?)
                || word(header, 24)? & flags != flags
            {
                return Err(BAD_ELF);
            }
            let offset = (word(header, 4)? as usize)
                .checked_add((u64::from(addr) - start) as usize)
                .ok_or(BAD_ELF)?;
            found = Some((offset, region(self.data, offset, count)?));
        }
        found.ok_or(BAD_ELF)
    }
}

pub(super) struct Provider<'a> {
    image: Image<'a>,
    dynamic: &'a [u8],
    symbols: &'a [u8],
    strings: &'a [u8],
    buckets: &'a [u8],
    chains: &'a [u8],
}

impl<'a> Provider<'a> {
    pub(super) fn read(data: &'a [u8], soname: &str) -> Check<Self> {
        let h = region(data, 0, 52)?;
        if !h.starts_with(b"\x7fELF\x01\x01\x01")
            || half(h, 16)? != 3
            || half(h, 18)? != 40
            || word(h, 20)? != 1
            || word(h, 36)? & 0xff00_0400 != 0x0500_0000
            || half(h, 40)? != 52
            || half(h, 42)? != 32
        {
            return Err(BAD_ELF);
        }
        let image = Image {
            data,
            headers: region(data, word(h, 28)? as usize, half(h, 44)? as usize * 32)?,
        };
        let mut dynamic = None;
        for header in image.headers.as_chunks::<32>().0 {
            let size = word(header, 16)?;
            if word(header, 0)? == 1 {
                if size > word(header, 20)?
                    || u64::from(word(header, 8)?) + u64::from(word(header, 20)?) > (1u64 << 32)
                {
                    return Err(BAD_ELF);
                }
                region(data, word(header, 4)? as usize, size as usize)?;
            } else if word(header, 0)? == 2 {
                let (offset, table) = image.mapping(word(header, 8)?, size as usize, 4)?;
                if offset != word(header, 4)? as usize
                    || size % 8 != 0
                    || dynamic.replace(table).is_some()
                {
                    return Err(BAD_ELF);
                }
            }
        }
        let dynamic = dynamic.ok_or(BAD_ELF)?;
        let mut values = [None; 15];
        let mut terminated = false;
        for row in dynamic.as_chunks::<8>().0 {
            let tag = word(row, 0)? as usize;
            if tag == 0 {
                terminated = true;
                break;
            }
            if matches!(tag, 4 | 5 | 6 | 10 | 11 | 14)
                && values[tag].replace(word(row, 4)?).is_some()
            {
                return Err(BAD_ELF);
            }
        }
        if !terminated || values[11] != Some(16) {
            return Err(BAD_ELF);
        }
        let hash = values[4].filter(|v| *v != 0).ok_or(BAD_ELF)?;
        let strtab = values[5].filter(|v| *v != 0).ok_or(BAD_ELF)?;
        let symtab = values[6].filter(|v| *v != 0).ok_or(BAD_ELF)?;
        let strings = image
            .mapping(strtab, values[10].ok_or(BAD_ELF)? as usize, 4)?
            .1;
        let son = values[14].filter(|v| *v != 0).ok_or(BAD_ELF)?;
        if strings.first() != Some(&0) || !named(strings, son, soname) {
            return Err(BAD_ELF);
        }
        let header = image.mapping(hash, 8, 4)?.1;
        let n = word(header, 0)? as usize;
        let m = word(header, 4)? as usize;
        if n == 0 || m == 0 || n > data.len() / 4 || m > data.len() / 16 {
            return Err(BAD_ELF);
        }
        let table = image.mapping(hash, (2 + n + m) * 4, 4)?.1;
        let (buckets, chains) = table[8..].split_at(n * 4);
        let symbols = image.mapping(symtab, m * 16, 4)?.1;
        Ok(Self {
            image,
            dynamic,
            symbols,
            strings,
            buckets,
            chains,
        })
    }

    pub(super) fn function(&self, name: &str) -> Check<(u32, usize)> {
        self.symbol(name, 2, 5)
    }

    pub(super) fn converter_log_object(&self) -> Check<u32> {
        Ok(self
            .symbol("gLogCategory_TccCarPlayAudioConverter", 1, 6)?
            .0)
    }

    pub(super) fn literal_string(&self, address: u32) -> Check<&'a [u8]> {
        let (file, _) = self.image.mapping(address, 1, 4)?;
        for h in self.image.headers.as_chunks::<32>().0 {
            let delta = address.wrapping_sub(word(h, 8)?);
            if word(h, 0)? != 1 || delta >= word(h, 16)? {
                continue;
            }
            if word(h, 24)? & 2 != 0 {
                return Err(UNQUALIFIED);
            }
            let bytes = region(
                self.image.data,
                file,
                ((word(h, 16)? - delta) as usize).min(512),
            )?;
            let len = bytes.iter().position(|&x| x == 0).ok_or(UNQUALIFIED)? + 1;
            return Ok(self.image.mapping(address, len, 4)?.1);
        }
        Err(UNQUALIFIED)
    }

    fn symbol(&self, name: &str, kind: u8, flags: u32) -> Check<(u32, usize)> {
        let mut hash = 0u32;
        for &byte in name.as_bytes() {
            hash = hash.wrapping_shl(4).wrapping_add(u32::from(byte));
            let high = hash & 0xf000_0000;
            hash = (hash ^ (high >> 24)) & !high;
        }
        let nbuckets = self.buckets.len() / 4;
        let nsyms = self.chains.len() / 4;
        let mut index = word(self.buckets, (hash as usize % nbuckets) * 4)? as usize;
        let mut visits = 0;
        let mut found = None;
        while index != 0 {
            if index >= nsyms || visits >= nsyms {
                return Err(BAD_ELF);
            }
            visits += 1;
            let symbol = &self.symbols[index * 16..index * 16 + 16];
            index = word(self.chains, index * 4)? as usize;
            let def = half(symbol, 14)?;
            if !matches!(symbol[12] >> 4, 1 | 2)
                || def == 0
                || !named(self.strings, word(symbol, 0)?, name)
            {
                continue;
            }
            if def >= 0xff00 || symbol[12] & 15 != kind || !matches!(symbol[13] & 3, 0 | 3) {
                return Err(NO_EXPORT);
            }
            if found.is_some() {
                return Err(BAD_ELF);
            }
            let size = word(symbol, 8)? as usize;
            let va = word(symbol, 4)?;
            self.image
                .mapping(if kind == 2 { va & !1 } else { va }, size.max(1), flags)?;
            found = Some((word(symbol, 4)?, size));
        }
        found.ok_or(NO_EXPORT)
    }

    pub(super) fn executable(&self, address: u32, size: usize) -> Check<(usize, &'a [u8])> {
        let result = self.image.mapping(address, size, 5)?;
        let span = (result.0 as u64, result.0 as u64 + size as u64);
        let mut mappings = 0;
        for h in self.image.headers.as_chunks::<32>().0 {
            if word(h, 0)? != 1 { continue; }
            let start = u64::from(word(h, 4)?);
            let end = start + u64::from(word(h, 16)?);
            if start < span.1 && span.0 < end {
                if word(h, 24)? != 5 {
                    return Err(BAD_ELF);
                }
                mappings += 1;
            }
        }
        if mappings == 1 {
            Ok(result)
        } else {
            Err(BAD_ELF)
        }
    }

    pub(super) fn exports(&self, names: &[(&str, Option<&str>)]) -> Check<()> {
        for &(name, digest) in names {
            let (address, size) = self.function(name)?;
            if let Some(expected) = digest {
                let code = self.executable(address & !1, size)?.1;
                if format!("{:x}", ::md5::compute(code)) != expected {
                    return Err(UNQUALIFIED);
                }
            }
        }
        Ok(())
    }

    fn tag(&self, tag: u32) -> Check<Option<u32>> {
        let mut found = None;
        for r in self.dynamic.as_chunks::<8>().0 {
            let kind = word(r, 0)?;
            if kind == 0 { break; }
            if kind == tag && found.replace(word(r, 4)?).is_some() {
                return Err(BAD_ELF);
            }
        }
        Ok(found)
    }

    // Look up the two imports in the loader's relocation table, then require one ARM PLT
    // entry that computes each named GOT address. Entries may be anywhere in RX.
    pub(super) fn codec_imports(&self, slots: &[(u32, usize)]) -> Check<[u32; 6]> {
        let relplt = self
            .image
            .mapping(
                self.tag(23)?.ok_or(BAD_ELF)?,
                self.tag(2)?.ok_or(BAD_ELF)? as usize,
                4,
            )?
            .1;
        if self.tag(20)? != Some(17) || relplt.len() % 8 != 0 {
            return Err(BAD_ELF);
        }
        let mut got = [None; 6];
        for rel in relplt.as_chunks::<8>().0 {
            let info = word(rel, 4)?;
            if info & 255 != 22 {
                return Err(BAD_ELF);
            }
            let symbol = region(self.symbols, (info >> 8) as usize * 16, 16)?;
            for (i, name) in CODEC_IMPORTS.iter().enumerate() {
                if named(self.strings, word(symbol, 0)?, name) {
                    if half(symbol, 14)? != 0
                        || !matches!(symbol[12] >> 4, 1 | 2)
                        || !matches!(symbol[12] & 15, 0 | 2)
                        || symbol[13] & 3 != 0
                        || got[i].replace(word(rel, 0)?).is_some()
                    {
                        return Err(BAD_ELF);
                    }
                    self.image.mapping(word(rel, 0)?, 4, 6)?;
                }
            }
        }
        for (i, address) in got.iter().enumerate() {
            if address.is_none() || got[..i].contains(address) {
                return Err(UNQUALIFIED);
            }
        }
        let mut plt = [None; 6];
        for h in self.image.headers.as_chunks::<32>().0 {
            if word(h, 0)? != 1 || word(h, 24)? != 5 { continue; }
            let base = word(h, 8)?;
            let bytes = region(self.image.data, word(h, 4)? as usize, word(h, 16)? as usize)?;
            let start = (base.wrapping_neg() & 3) as usize;
            for offset in (start..bytes.len().saturating_sub(11)).step_by(4) {
                let ins = &bytes[offset..offset + 12];
                let (a, b, c) = (word(ins, 0)?, word(ins, 4)?, word(ins, 8)?);
                if a & 0xfffff000 != 0xe28fc000
                    || b & 0xfffff000 != 0xe28cc000
                    || c & 0xfffff000 != 0xe5bcf000
                {
                    continue;
                }
                let immediate = |x: u32| (x & 255).rotate_right(((x >> 8) & 15) * 2);
                let address = base.checked_add(offset as u32).ok_or(BAD_ELF)?;
                let dest = address
                    .wrapping_add(8)
                    .wrapping_add(immediate(a))
                    .wrapping_add(immediate(b))
                    .wrapping_add(c & 4095);
                if let Some(i) = got.iter().position(|candidate| *candidate == Some(dest)) {
                    self.executable(address, 12)?;
                    if plt[i].replace(address).is_some() {
                        return Err(UNQUALIFIED);
                    }
                }
            }
        }
        let mut imports = [0; 6];
        for (i, entry) in plt.iter().enumerate() {
            imports[i] = entry.ok_or(UNQUALIFIED)?;
        }
        // The known KitKat converter uses ordinary Elf32_Rel records. An input with a
        // different loader representation needs its own review.
        for tag in [
            7, 8, 9, 22, 35, 36, 37, 0x6000000f, 0x60000010, 0x60000011, 0x60000012, 0x6fffe000,
            0x6fffe001, 0x6fffe003,
        ] {
            if self.tag(tag)?.is_some() {
                return Err(BAD_ELF);
            }
        }
        if self.tag(30)?.unwrap_or(0) & 4 != 0 {
            return Err(BAD_ELF);
        }
        let ordinary = match (self.tag(17)?, self.tag(18)?, self.tag(19)?) {
            (Some(ptr), Some(size), Some(8)) if size % 8 == 0 => {
                self.image.mapping(ptr, size as usize, 4)?.1
            }
            (None, None, None) => &[],
            _ => return Err(BAD_ELF),
        };
        for rel in ordinary.as_chunks::<8>().0.iter().chain(relplt.as_chunks::<8>().0) {
            let kind = word(rel, 4)? & 255;
            if kind == 0 {
                continue;
            }
            // A COPY or unknown relocation has no locally verified write width.
            let width = match kind {
                2 | 3 | 17..=19 | 21..=23 => 4,
                13 => 8, // R_ARM_TLS_DESC
                _ => return Err(BAD_ELF),
            };
            let at = u64::from(word(rel, 0)?);
            for (pos, size) in slots
                .iter()
                .copied()
                .chain(imports.iter().map(|&a| (a, 12usize)))
            {
                if at < u64::from(pos) + size as u64 && u64::from(pos) < at + width {
                    return Err(BAD_ELF);
                }
            }
        }
        Ok(imports)
    }
}
