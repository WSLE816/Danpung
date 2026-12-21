// SPDX-License-Identifier: GPL-3.0-or-later
//! 0.9.7-r3 이전 구현(비트 반복 CRC·비트 단위 허프만·줄 복사 정제)을 그대로 보존한 차분 기준.
#![allow(dead_code)]
use super::*;
use super::gzip::{DIST_TABLE, LEN_TABLE};

pub(super) fn crc32_ieee(bytes: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in bytes {
        crc ^= u32::from(b);
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xEDB8_8320
            } else {
                crc >> 1
            };
        }
    }
    !crc
}

pub(super) struct Bits<'a> {
    pub(super) data: &'a [u8],
    pub(super) pos: usize,
    pub(super) buf: u64,
    pub(super) cnt: u32,
}

impl<'a> Bits<'a> {
    pub(super) fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            pos: 0,
            buf: 0,
            cnt: 0,
        }
    }
    pub(super) fn has_more_bytes(&self) -> bool {
        self.cnt >= 8 || self.pos < self.data.len()
    }
    pub(super) fn read_lsb(&mut self, n: u32) -> io::Result<u32> {
        if n == 0 {
            return Ok(0);
        }
        while self.cnt < n && self.pos < self.data.len() {
            self.buf |= u64::from(self.data[self.pos]) << self.cnt;
            self.pos += 1;
            self.cnt += 8;
        }
        if self.cnt < n {
            return Err(bad());
        }
        let v = (self.buf & ((1u64 << n) - 1)) as u32;
        self.buf >>= n;
        self.cnt -= n;
        Ok(v)
    }
    pub(super) fn align_byte(&mut self) {
        let drop_bits = self.cnt & 7;
        self.buf >>= drop_bits;
        self.cnt -= drop_bits;
    }
    pub(super) fn read_u8(&mut self) -> io::Result<u8> {
        Ok(self.read_lsb(8)? as u8)
    }
    pub(super) fn read_u16_le(&mut self) -> io::Result<u16> {
        Ok(self.read_lsb(16)? as u16)
    }
    pub(super) fn read_u32_le(&mut self) -> io::Result<u32> {
        let lo = self.read_lsb(16)?;
        let hi = self.read_lsb(16)?;
        Ok(lo | (hi << 16))
    }
}

pub(super) struct HuffTable {
    pub(super) count: [u16; 16],
    pub(super) symbols: Vec<u16>,
}

impl HuffTable {
    pub(super) fn build(lengths: &[u8]) -> io::Result<Self> {
        let mut count = [0u16; 16];
        for &len in lengths {
            if len > 15 {
                return Err(bad());
            }
            if len > 0 {
                count[usize::from(len)] += 1;
            }
        }
        let mut left = 1i32;
        for &c in &count[1..=15] {
            left = (left << 1) - i32::from(c);
            if left < 0 {
                return Err(bad());
            }
        }
        let mut offsets = [0u16; 16];
        for len in 1..15 {
            offsets[len + 1] = offsets[len] + count[len];
        }
        let total = usize::from(offsets[15] + count[15]);
        let mut symbols = vec![0u16; total];
        for (sym, &len) in lengths.iter().enumerate() {
            if len > 0 {
                let slot = usize::from(offsets[usize::from(len)]);
                symbols[slot] = sym as u16;
                offsets[usize::from(len)] += 1;
            }
        }
        Ok(Self { count, symbols })
    }
    pub(super) fn decode(&self, bits: &mut Bits<'_>) -> io::Result<u16> {
        let mut code = 0i32;
        let mut first = 0i32;
        let mut index = 0usize;
        for len in 1..=15 {
            code |= bits.read_lsb(1)? as i32;
            let cnt = i32::from(self.count[len]);
            if code - first < cnt {
                return Ok(self.symbols[index + (code - first) as usize]);
            }
            index += cnt as usize;
            first = (first + cnt) << 1;
            code <<= 1;
        }
        Err(bad())
    }
}

pub(super) fn inflate_huff(
    bits: &mut Bits<'_>,
    lit_table: &HuffTable,
    dist_table: &HuffTable,
    out: &mut Vec<u8>,
    max_out: usize,
) -> io::Result<()> {
    loop {
        let sym = usize::from(lit_table.decode(bits)?);
        if sym < 256 {
            if out.len() >= max_out {
                return Err(bad());
            }
            out.push(sym as u8);
        } else if sym == 256 {
            return Ok(());
        } else if sym <= 285 {
            let (base_len, extra_len) = LEN_TABLE[sym - 257];
            let len = base_len + bits.read_lsb(extra_len)? as usize;
            let dist_sym = usize::from(dist_table.decode(bits)?);
            if dist_sym >= DIST_TABLE.len() {
                return Err(bad());
            }
            let (base_dist, extra_dist) = DIST_TABLE[dist_sym];
            let dist = base_dist + bits.read_lsb(extra_dist)? as usize;
            if dist == 0 || dist > out.len() || out.len() + len > max_out {
                return Err(bad());
            }
            for _ in 0..len {
                let b = out[out.len() - dist];
                out.push(b);
            }
        } else {
            return Err(bad());
        }
    }
}

pub(super) fn gzip_decode(compressed: &[u8], max_out: usize) -> io::Result<Vec<u8>> {
    if compressed.is_empty() {
        return Err(bad());
    }
    let mut bits = Bits::new(compressed);
    let mut total_out = Vec::new();
    while bits.has_more_bytes() {
        let id1 = bits.read_u8()?;
        let id2 = bits.read_u8()?;
        let cm = bits.read_u8()?;
        let flg = bits.read_u8()?;
        if id1 != 0x1f || id2 != 0x8b || cm != 0x08 || (flg & 0xE0) != 0 {
            return Err(bad());
        }
        for _ in 0..6 {
            let _ = bits.read_u8()?;
        }
        if (flg & 0x04) != 0 {
            let xlen = bits.read_u16_le()?;
            for _ in 0..xlen {
                let _ = bits.read_u8()?;
            }
        }
        if (flg & 0x08) != 0 {
            while bits.read_u8()? != 0 {}
        }
        if (flg & 0x10) != 0 {
            while bits.read_u8()? != 0 {}
        }
        if (flg & 0x02) != 0 {
            let _ = bits.read_u16_le()?;
        }
        let member_start = total_out.len();
        loop {
            let bfinal = bits.read_lsb(1)?;
            match bits.read_lsb(2)? {
                0 => {
                    bits.align_byte();
                    let len = bits.read_u16_le()?;
                    let nlen = bits.read_u16_le()?;
                    if (len ^ nlen) != 0xFFFF || total_out.len() + usize::from(len) > max_out {
                        return Err(bad());
                    }
                    for _ in 0..len {
                        total_out.push(bits.read_u8()?);
                    }
                }
                1 => {
                    let mut lit_lens = [0u8; 288];
                    lit_lens[..144].fill(8);
                    lit_lens[144..256].fill(9);
                    lit_lens[256..280].fill(7);
                    lit_lens[280..288].fill(8);
                    let dist_lens = [5u8; 32];
                    let lit_table = HuffTable::build(&lit_lens)?;
                    let dist_table = HuffTable::build(&dist_lens)?;
                    inflate_huff(&mut bits, &lit_table, &dist_table, &mut total_out, max_out)?;
                }
                2 => {
                    let hlit = bits.read_lsb(5)? as usize + 257;
                    let hdist = bits.read_lsb(5)? as usize + 1;
                    let hclen = bits.read_lsb(4)? as usize + 4;
                    if hlit > 286 || hdist > 32 {
                        return Err(bad());
                    }
                    const ORDER: [usize; 19] = [
                        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
                    ];
                    let mut cl_lens = [0u8; 19];
                    for &slot in &ORDER[..hclen] {
                        cl_lens[slot] = bits.read_lsb(3)? as u8;
                    }
                    let cl_table = HuffTable::build(&cl_lens)?;
                    let mut all_lens = vec![0u8; hlit + hdist];
                    let mut idx = 0usize;
                    while idx < all_lens.len() {
                        match cl_table.decode(&mut bits)? {
                            sym @ 0..=15 => {
                                all_lens[idx] = sym as u8;
                                idx += 1;
                            }
                            16 => {
                                if idx == 0 {
                                    return Err(bad());
                                }
                                let prev = all_lens[idx - 1];
                                let rep = 3 + bits.read_lsb(2)? as usize;
                                if idx + rep > all_lens.len() {
                                    return Err(bad());
                                }
                                all_lens[idx..idx + rep].fill(prev);
                                idx += rep;
                            }
                            17 => {
                                let rep = 3 + bits.read_lsb(3)? as usize;
                                if idx + rep > all_lens.len() {
                                    return Err(bad());
                                }
                                idx += rep;
                            }
                            18 => {
                                let rep = 11 + bits.read_lsb(7)? as usize;
                                if idx + rep > all_lens.len() {
                                    return Err(bad());
                                }
                                idx += rep;
                            }
                            _ => return Err(bad()),
                        }
                    }
                    if all_lens[256] == 0 {
                        return Err(bad());
                    }
                    let lit_table = HuffTable::build(&all_lens[..hlit])?;
                    let dist_table = HuffTable::build(&all_lens[hlit..])?;
                    inflate_huff(&mut bits, &lit_table, &dist_table, &mut total_out, max_out)?;
                }
                _ => return Err(bad()),
            }
            if bfinal == 1 {
                break;
            }
        }
        bits.align_byte();
        let expected_crc = bits.read_u32_le()?;
        let expected_isize = bits.read_u32_le()?;
        let member_slice = &total_out[member_start..];
        if crc32_ieee(member_slice) != expected_crc
            || (member_slice.len() as u32) != expected_isize
        {
            return Err(bad());
        }
    }
    Ok(total_out)
}

pub(super) struct BitWriter {
    pub(super) out: Vec<u8>,
    pub(super) buf: u32,
    pub(super) cnt: u32,
}

impl BitWriter {
    pub(super) fn with_header() -> Self {
        Self {
            out: vec![0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0x00, 0x03],
            buf: 0,
            cnt: 0,
        }
    }
    pub(super) fn write_lsb(&mut self, val: u32, n: u32) {
        if n == 0 {
            return;
        }
        let mask = if n == 32 { u32::MAX } else { (1u32 << n) - 1 };
        self.buf |= (val & mask) << self.cnt;
        self.cnt += n;
        while self.cnt >= 8 {
            self.out.push(self.buf as u8);
            self.buf >>= 8;
            self.cnt -= 8;
        }
    }
    pub(super) fn write_huff_msb(&mut self, code: u32, n: u32) {
        for shift in (0..n).rev() {
            self.write_lsb((code >> shift) & 1, 1);
        }
    }
    pub(super) fn write_fixed_sym(&mut self, sym: usize) {
        match sym {
            0..=143 => self.write_huff_msb(0x30 + sym as u32, 8),
            144..=255 => self.write_huff_msb(0x190 + (sym - 144) as u32, 9),
            256..=279 => self.write_huff_msb((sym - 256) as u32, 7),
            _ => self.write_huff_msb(0xC0 + (sym - 280) as u32, 8),
        }
    }
    pub(super) fn finish(mut self, crc: u32, isize_val: u32) -> Vec<u8> {
        if self.cnt > 0 {
            self.out.push(self.buf as u8);
            self.buf = 0;
            self.cnt = 0;
        }
        self.out.extend_from_slice(&crc.to_le_bytes());
        self.out.extend_from_slice(&isize_val.to_le_bytes());
        self.out
    }
}

pub(super) fn encode_len_code(len: usize) -> (usize, u32, u32) {
    if len == 258 {
        return (285, 0, 0);
    }
    for (i, &(base, extra)) in LEN_TABLE[..28].iter().enumerate().rev() {
        if len >= base {
            return (257 + i, (len - base) as u32, extra);
        }
    }
    (257, 0, 0)
}

pub(super) fn encode_dist_code(dist: usize) -> (u32, u32, u32) {
    for (i, &(base, extra)) in DIST_TABLE.iter().enumerate().rev() {
        if dist >= base {
            return (i as u32, (dist - base) as u32, extra);
        }
    }
    (0, 0, 0)
}

pub(super) fn gzip_encode(plain: &[u8]) -> Vec<u8> {
    let mut bw = BitWriter::with_header();
    bw.write_lsb(1, 1); // BFINAL = 1
    bw.write_lsb(1, 2); // BTYPE = 01 (Fixed Huffman)
    let mut head = [usize::MAX; 4096];
    let hash3 = |s: &[u8]| -> usize {
        (((usize::from(s[0]) << 8) ^ (usize::from(s[1]) << 4) ^ usize::from(s[2]))
            .wrapping_mul(2654435761))
            & 4095
    };
    let mut i = 0usize;
    while i < plain.len() {
        if i + 3 <= plain.len() {
            let h = hash3(&plain[i..i + 3]);
            let prev = head[h];
            head[h] = i;
            if prev != usize::MAX && i - prev <= 32768 && plain[prev..prev + 3] == plain[i..i + 3]
            {
                let max_len = (plain.len() - i).min(258);
                let mut mlen = 3usize;
                while mlen < max_len && plain[prev + mlen] == plain[i + mlen] {
                    mlen += 1;
                }
                let dist = i - prev;
                let (lsym, lextra_val, lextra_bits) = encode_len_code(mlen);
                bw.write_fixed_sym(lsym);
                bw.write_lsb(lextra_val, lextra_bits);
                let (dsym, dextra_val, dextra_bits) = encode_dist_code(dist);
                bw.write_huff_msb(dsym, 5);
                bw.write_lsb(dextra_val, dextra_bits);
                for step in 1..mlen {
                    if i + step + 3 <= plain.len() {
                        head[hash3(&plain[i + step..i + step + 3])] = i + step;
                    }
                }
                i += mlen;
                continue;
            }
        }
        bw.write_fixed_sym(usize::from(plain[i]));
        i += 1;
    }
    bw.write_fixed_sym(256); // EOB
    bw.finish(crc32_ieee(plain), plain.len() as u32)
}

pub(super) fn normalized(name: &str, line: &[u8], format: Format) -> Vec<u8> {
    let mut row = line.to_vec();
    if matches!(format, Format::Own | Format::OwnGz) {
        let mut i = 0;
        while i < row.len() {
            if row[i..].starts_with(b"road=") {
                let start = i + 5;
                let n = row[start..]
                    .iter()
                    .take_while(|v| v.is_ascii_digit())
                    .count();
                if n > 0 && row.get(start + n) == Some(&b':') {
                    let end = row[start..]
                        .iter()
                        .position(|b| b.is_ascii_whitespace())
                        .map_or(row.len(), |o| o + start);
                    row.splice(start..end, b"<masked>".iter().copied());
                    i = start + 8;
                    continue;
                }
            }
            i += 1;
        }
    }
    let logical = name.strip_suffix(".gz").unwrap_or(name);
    crate::logd::export_line_oracle(logical, &row).into_owned()
}

pub(super) fn scrub_reader_lines(
    mut reader: impl BufRead,
    name: &str,
    format: Format,
    out: &mut impl Write,
) -> io::Result<()> {
    let mut row = Vec::new();
    loop {
        interrupted()?;
        row.clear();
        if (&mut reader).take(16385).read_until(b'\n', &mut row)? == 0 {
            break;
        }
        if row.last() == Some(&b'\n') {
            row.pop();
        }
        if row.len() > 16384 {
            reader.skip_until(b'\n')?;
            out.write_all(b"<WITHHELD>")?;
        } else {
            out.write_all(&normalized(name, &row, format))?;
        }
        out.write_all(b"\n")?;
    }
    Ok(())
}

pub(super) fn render(src: &Path, format: Format, out: &mut impl Write) -> io::Result<()> {
    interrupted()?;
    let mut f = open_file(src)?;
    if format == Format::Bytes {
        let mut block = [0u8; 32768];
        loop {
            interrupted()?;
            let n = f.read(&mut block)?;
            if n == 0 {
                return Ok(());
            }
            out.write_all(&block[..n])?;
        }
    }
    let name = src.file_name().and_then(|s| s.to_str()).ok_or_else(bad)?;
    if matches!(format, Format::DetailGz | Format::OwnGz) {
        let mut compressed = Vec::new();
        (&mut f)
            .take(MAX_GZIP_SRC_BYTES + 1)
            .read_to_end(&mut compressed)?;
        let scrubbed_plain = if compressed.len() as u64 <= MAX_GZIP_SRC_BYTES {
            if let Ok(plain) = gzip_decode(&compressed, MAX_GUNZIP_BYTES) {
                let mut buf = Vec::with_capacity(plain.len());
                scrub_reader_lines(BufReader::new(plain.as_slice()), name, format, &mut buf)?;
                buf
            } else {
                b"<WITHHELD>\n".to_vec()
            }
        } else {
            b"<WITHHELD>\n".to_vec()
        };
        out.write_all(&gzip_encode(&scrubbed_plain))?;
        return Ok(());
    }
    scrub_reader_lines(BufReader::new(f), name, format, out)
}
