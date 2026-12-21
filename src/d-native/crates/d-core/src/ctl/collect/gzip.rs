// SPDX-License-Identifier: GPL-3.0-or-later
//! Streaming gzip reader and fixed-code writer for USB export.
//! Callers retain ownership of the files, output staging and disclosure policy.

use super::{bad, interrupted, COPY_BLOCK};
use std::io::{self, BufRead, Read, Write};

pub(super) const MAX_GZIP_SRC_BYTES: u64 = 16 * 1024 * 1024;
pub(super) const MAX_GUNZIP_BYTES: usize = 32 * 1024 * 1024;

pub(super) const LEN_TABLE: [(usize, u32); 29] = [
    (3, 0),
    (4, 0),
    (5, 0),
    (6, 0),
    (7, 0),
    (8, 0),
    (9, 0),
    (10, 0),
    (11, 1),
    (13, 1),
    (15, 1),
    (17, 1),
    (19, 2),
    (23, 2),
    (27, 2),
    (31, 2),
    (35, 3),
    (43, 3),
    (51, 3),
    (59, 3),
    (67, 4),
    (83, 4),
    (99, 4),
    (115, 4),
    (131, 5),
    (163, 5),
    (195, 5),
    (227, 5),
    (258, 0),
];

pub(super) const DIST_TABLE: [(usize, u32); 30] = [
    (1, 0),
    (2, 0),
    (3, 0),
    (4, 0),
    (5, 1),
    (7, 1),
    (9, 2),
    (13, 2),
    (17, 3),
    (25, 3),
    (33, 4),
    (49, 4),
    (65, 5),
    (97, 5),
    (129, 6),
    (193, 6),
    (257, 7),
    (385, 7),
    (513, 8),
    (769, 8),
    (1025, 9),
    (1537, 9),
    (2049, 10),
    (3073, 10),
    (4097, 11),
    (6145, 11),
    (8193, 12),
    (12289, 12),
    (16385, 13),
    (24577, 13),
];

// IEEE 802.3 반사형 CRC-32의 바이트 단위 표. 비트 반복과 같은 값을 컴파일 시간에 만든다.
// 상수 표 생성기는 색인 없이 split_first_mut로 칸을 차례로 채운다.
const CRC_TABLE: [u32; 256] = {
    let mut table = [0u32; 256];
    let mut rest: &mut [u32] = &mut table;
    let mut i = 0u32;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let mut crc = i;
        let mut k = 0;
        while k < 8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xEDB8_8320
            } else {
                crc >> 1
            };
            k += 1;
        }
        *slot = crc;
        rest = tail;
        i += 1;
    }
    table
};

pub(crate) fn update_crc(mut crc: u32, bytes: &[u8]) -> u32 {
    for &b in bytes {
        let slot = CRC_TABLE.get(usize::from(crc as u8 ^ b)).copied().unwrap_or(0);
        crc = slot ^ (crc >> 8);
    }
    crc
}

#[cfg(test)]
pub(super) fn crc32_ieee(bytes: &[u8]) -> u32 {
    !update_crc(u32::MAX, bytes)
}

struct Bits<R> {
    data: R,
    pos: usize,
    buf: u64,
    cnt: u32,
}

// InvalidData produced by a source or a local staging sink is an I/O failure.
// Reserve the decoder's InvalidData result for malformed compressed content.
fn gzip_io(error: io::Error) -> io::Error {
    if error.kind() == io::ErrorKind::InvalidData {
        io::Error::other(error)
    } else {
        error
    }
}

impl<R: BufRead> Bits<R> {
    fn new(data: R) -> Self {
        Self {
            data,
            pos: 0,
            buf: 0,
            cnt: 0,
        }
    }
    fn has_more_bytes(&mut self) -> io::Result<bool> {
        Ok(self.cnt >= 8 || !self.data.fill_buf().map_err(gzip_io)?.is_empty())
    }
    // 남은 입력을 57비트 이상까지 미리 적재한다. 소비 위치(pos*8-cnt)와 오류 판정은 바뀌지 않는다.
    fn refill(&mut self) -> io::Result<()> {
        while self.cnt <= 56 {
            let bytes = self.data.fill_buf().map_err(gzip_io)?;
            if bytes.is_empty() {
                break;
            }
            let take = bytes.len().min(((64 - self.cnt) / 8) as usize);
            for &b in &bytes[..take] {
                self.buf |= u64::from(b) << self.cnt;
                self.cnt += 8;
            }
            self.data.consume(take);
            self.pos += take;
        }
        Ok(())
    }
    // 호출자는 n <= cnt <= 64를 지킨다.
    fn consume(&mut self, n: u32) {
        self.buf >>= n;
        self.cnt = self.cnt.wrapping_sub(n);
    }
    fn read_lsb(&mut self, n: u32) -> io::Result<u32> {
        if n == 0 {
            return Ok(0);
        }
        if self.cnt < n {
            self.refill()?;
            if self.cnt < n {
                return Err(bad());
            }
        }
        let v = (self.buf & (1u64 << n).wrapping_sub(1)) as u32;
        self.consume(n);
        Ok(v)
    }
    // 바이트 정렬 뒤 저장 블록 본문을 옮긴다. 입력이 모자라면 바이트 단위 읽기와 같이 실패한다.
    fn copy_bytes(&mut self, mut out: &mut [u8]) -> io::Result<()> {
        while !out.is_empty() && self.cnt >= 8 {
            out[0] = self.buf as u8;
            self.consume(8);
            out = &mut out[1..];
        }
        if out.is_empty() {
            return Ok(());
        }
        if self.cnt != 0 {
            return Err(bad());
        }
        self.data.read_exact(out).map_err(|e| {
            if e.kind() == io::ErrorKind::UnexpectedEof { bad() } else { gzip_io(e) }
        })?;
        self.pos += out.len();
        Ok(())
    }
    fn align_byte(&mut self) {
        let drop_bits = self.cnt & 7;
        self.buf >>= drop_bits;
        self.cnt = self.cnt.wrapping_sub(drop_bits);
    }
    fn read_u8(&mut self) -> io::Result<u8> {
        Ok(self.read_lsb(8)? as u8)
    }
    fn read_u16_le(&mut self) -> io::Result<u16> {
        Ok(self.read_lsb(16)? as u16)
    }
    fn read_u32_le(&mut self) -> io::Result<u32> {
        let lo = self.read_lsb(16)?;
        let hi = self.read_lsb(16)?;
        Ok(lo | (hi << 16))
    }
}

const FAST_BITS: u32 = 9;
const FAST_SIZE: usize = 1 << FAST_BITS;
const FAST_MASK: usize = FAST_SIZE - 1;

struct HuffTable {
    count: [u16; 16],
    symbols: Vec<u16>,
    // 전송 순서 하위 9비트 → 기호 | 길이<<9. 0은 9비트보다 긴 부호나 미할당 부호이며 정규 경로로 판정한다.
    fast: [u16; FAST_SIZE],
}

impl HuffTable {
    fn build(lengths: &[u8]) -> io::Result<Self> {
        let mut count = [0u16; 16];
        for &len in lengths {
            if len > 15 {
                return Err(bad());
            }
            if len > 0 {
                if let Some(c) = count.get_mut(usize::from(len)) {
                    *c = c.wrapping_add(1);
                }
            }
        }
        let mut left = 1i32;
        for &c in count.iter().skip(1) {
            left = (left << 1).wrapping_sub(i32::from(c));
            if left < 0 {
                return Err(bad());
            }
        }
        // offsets[len] = 길이가 len보다 짧은 부호 수(1..len). 길이 기호는 최대 320개라 u16에 든다.
        let mut offsets = [0u16; 16];
        let mut total = 0u16;
        for (off, &c) in offsets.iter_mut().zip(&count).skip(1) {
            *off = total;
            total = total.wrapping_add(c);
        }
        let mut symbols = vec![0u16; usize::from(total)];
        for (sym, &len) in lengths.iter().enumerate() {
            if len == 0 {
                continue;
            }
            if let Some(off) = offsets.get_mut(usize::from(len)) {
                if let Some(slot) = symbols.get_mut(usize::from(*off)) {
                    *slot = sym as u16;
                }
                *off = off.wrapping_add(1);
            }
        }
        // RFC 1951 정규 부호 배정. 위의 과다 배정 거부로 각 부호는 자기 길이 안에 들어간다.
        let mut next = [0u32; 16];
        let mut code = 0u32;
        for (first, &c) in next.iter_mut().skip(1).zip(&count) {
            code = code.wrapping_add(u32::from(c)) << 1;
            *first = code;
        }
        let mut fast = [0u16; FAST_SIZE];
        for (sym, &len) in lengths.iter().enumerate() {
            if len == 0 {
                continue;
            }
            let Some(first) = next.get_mut(usize::from(len)) else {
                continue;
            };
            let assigned = *first;
            *first = first.wrapping_add(1);
            let bits = u32::from(len);
            if bits <= FAST_BITS {
                let entry = sym as u16 | (u16::from(len) << 9);
                let mut slot = (assigned.reverse_bits() >> 32u32.wrapping_sub(bits)) as usize;
                while let Some(e) = fast.get_mut(slot) {
                    *e = entry;
                    slot = slot.wrapping_add(1usize << bits);
                }
            }
        }
        Ok(Self {
            count,
            symbols,
            fast,
        })
    }
    fn decode(&self, bits: &mut Bits<impl BufRead>) -> io::Result<u16> {
        bits.refill()?;
        let entry = self.fast.get((bits.buf as usize) & FAST_MASK).copied().unwrap_or(0);
        let len = u32::from(entry >> 9);
        // 실제로 남은 비트 안에서 끝나는 부호만 표로 확정한다. 접두 부호라 정규 경로와 같은 기호다.
        if len != 0 && len <= bits.cnt {
            bits.consume(len);
            return Ok(entry & 0x1FF);
        }
        self.decode_slow(bits)
    }
    fn decode_slow(&self, bits: &mut Bits<impl BufRead>) -> io::Result<u16> {
        let mut code = 0i32;
        let mut first = 0i32;
        let mut index = 0usize;
        // count[1..=15]: 길이 1부터 15까지 한 비트씩 늘려 정규 부호 구간을 찾는다.
        for &c in self.count.iter().skip(1) {
            code |= bits.read_lsb(1)? as i32;
            let cnt = i32::from(c);
            let rel = code.wrapping_sub(first);
            if rel < cnt {
                return self
                    .symbols
                    .get(index.wrapping_add(rel as usize))
                    .copied()
                    .ok_or_else(bad);
            }
            index = index.wrapping_add(cnt as usize);
            first = first.wrapping_add(cnt) << 1;
            code <<= 1;
        }
        Err(bad())
    }
}

const DEFLATE_WINDOW: usize = 32 * 1024;

// The last 32 KiB serve both as the distance dictionary and as buffered output.
// Flush only the new span at a member boundary so CRC and ISIZE stay per-member.
struct InflateWindow<'a> {
    writer: &'a mut dyn Write,
    bytes: Vec<u8>,
    pending: usize,
    cursor: usize,
    total: usize,
    limit: usize,
    crc: u32,
}

impl InflateWindow<'_> {
    fn flush_span(&mut self) -> io::Result<()> {
        let bytes = &self.bytes[self.pending..self.cursor];
        self.writer.write_all(bytes).map_err(gzip_io)?;
        self.crc = update_crc(self.crc, bytes);
        self.pending = self.cursor;
        Ok(())
    }

    fn append(&mut self, mut bytes: &[u8]) -> io::Result<()> {
        if bytes.len() > self.limit.saturating_sub(self.total) {
            return Err(bad());
        }
        self.total += bytes.len();
        while !bytes.is_empty() {
            let n = bytes.len().min(DEFLATE_WINDOW - self.cursor);
            self.bytes[self.cursor..self.cursor + n].copy_from_slice(&bytes[..n]);
            self.cursor += n;
            bytes = &bytes[n..];
            if self.cursor == DEFLATE_WINDOW {
                interrupted()?;
                self.flush_span()?;
                self.cursor = 0;
                self.pending = 0;
            }
        }
        Ok(())
    }

    fn copy_match(&mut self, dist: usize, len: usize) -> io::Result<()> {
        if dist == 0 || dist > self.total || dist > DEFLATE_WINDOW || len > 258 {
            return Err(bad());
        }
        let mut run = [0u8; 258];
        let start = (self.cursor + DEFLATE_WINDOW - dist) % DEFLATE_WINDOW;
        let seed = len.min(dist);
        let first = seed.min(DEFLATE_WINDOW - start);
        run[..first].copy_from_slice(&self.bytes[start..start + first]);
        run[first..seed].copy_from_slice(&self.bytes[..seed - first]);
        // Repetition can overlap the newly decoded bytes (including distance one).
        let mut copied = seed;
        while copied < len {
            let n = copied.min(len - copied);
            let (initialized, tail) = run.split_at_mut_checked(copied).ok_or_else(bad)?;
            let src = initialized.get(..n).ok_or_else(bad)?;
            tail.get_mut(..n).ok_or_else(bad)?.copy_from_slice(src);
            copied += n;
        }
        self.append(&run[..len])
    }
}

fn inflate_huff(
    bits: &mut Bits<impl BufRead>,
    lit_table: &HuffTable,
    dist_table: &HuffTable,
    out: &mut InflateWindow<'_>,
) -> io::Result<()> {
    loop {
        let sym = usize::from(lit_table.decode(bits)?);
        if sym < 256 {
            out.append(&[sym as u8])?;
        } else if sym == 256 {
            return Ok(());
        } else {
            // 기호 257..=285만 표에 있다. 286·287과 그 밖의 값은 표 밖이라 거부된다.
            let &(base_len, extra_len) = LEN_TABLE.get(sym.wrapping_sub(257)).ok_or_else(bad)?;
            let len = base_len.wrapping_add(bits.read_lsb(extra_len)? as usize);
            let dist_sym = usize::from(dist_table.decode(bits)?);
            let &(base_dist, extra_dist) = DIST_TABLE.get(dist_sym).ok_or_else(bad)?;
            let dist = base_dist.wrapping_add(bits.read_lsb(extra_dist)? as usize);
            out.copy_match(dist, len)?;
        }
    }
}

pub(super) fn gzip_decode_to(input: impl BufRead, max_out: usize, writer: &mut dyn Write) -> io::Result<()> {
    let mut bits = Bits::new(input);
    if !bits.has_more_bytes()? {
        return Err(bad());
    }
    let mut window = InflateWindow {
        writer,
        bytes: vec![0; DEFLATE_WINDOW],
        pending: 0,
        cursor: 0,
        total: 0,
        limit: max_out,
        crc: u32::MAX,
    };
    let mut fixed: Option<(HuffTable, HuffTable)> = None;
    while bits.has_more_bytes()? {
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
        let member_start = window.total;
        window.crc = u32::MAX;
        loop {
            let bfinal = bits.read_lsb(1)?;
            match bits.read_lsb(2)? {
                0 => {
                    bits.align_byte();
                    let len = bits.read_u16_le()?;
                    let nlen = bits.read_u16_le()?;
                    if (len ^ nlen) != 0xFFFF
                        || window.total.saturating_add(usize::from(len)) > max_out
                    {
                        return Err(bad());
                    }
                    let mut block = [0u8; 4096];
                    let mut left = usize::from(len);
                    while left > 0 {
                        let n = block.len().min(left);
                        bits.copy_bytes(&mut block[..n])?;
                        window.append(&block[..n])?;
                        left -= n;
                    }
                }
                1 => {
                    if fixed.is_none() {
                        let mut lit_lens = [0u8; 288];
                        lit_lens[..144].fill(8);
                        lit_lens[144..256].fill(9);
                        lit_lens[256..280].fill(7);
                        lit_lens[280..288].fill(8);
                        let dist_lens = [5u8; 32];
                        fixed = Some((HuffTable::build(&lit_lens)?, HuffTable::build(&dist_lens)?));
                    }
                    let Some((lit_table, dist_table)) = &fixed else {
                        return Err(bad());
                    };
                    inflate_huff(&mut bits, lit_table, dist_table, &mut window)?;
                }
                2 => {
                    let hlit = (bits.read_lsb(5)? as usize).wrapping_add(257);
                    let hdist = (bits.read_lsb(5)? as usize).wrapping_add(1);
                    let hclen = (bits.read_lsb(4)? as usize).wrapping_add(4);
                    if hlit > 286 || hdist > 32 {
                        return Err(bad());
                    }
                    const ORDER: [usize; 19] = [
                        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
                    ];
                    let mut cl_lens = [0u8; 19];
                    for &slot in ORDER.iter().take(hclen) {
                        let v = bits.read_lsb(3)? as u8;
                        if let Some(l) = cl_lens.get_mut(slot) {
                            *l = v;
                        }
                    }
                    let cl_table = HuffTable::build(&cl_lens)?;
                    let total = hlit.wrapping_add(hdist);
                    let mut all_lens = vec![0u8; total];
                    let mut idx = 0usize;
                    while idx < total {
                        // 반복 기호는 남은 칸을 넘으면 거부한다. 17·18은 이미 0인 칸을 건너뛴다.
                        let (fill, rep) = match cl_table.decode(&mut bits)? {
                            sym @ 0..=15 => (Some(sym as u8), 1),
                            16 => {
                                let prev = all_lens
                                    .get(idx.wrapping_sub(1))
                                    .copied()
                                    .filter(|_| idx > 0)
                                    .ok_or_else(bad)?;
                                (Some(prev), (bits.read_lsb(2)? as usize).wrapping_add(3))
                            }
                            17 => (None, (bits.read_lsb(3)? as usize).wrapping_add(3)),
                            18 => (None, (bits.read_lsb(7)? as usize).wrapping_add(11)),
                            _ => return Err(bad()),
                        };
                        let end = idx.wrapping_add(rep);
                        let run = all_lens.get_mut(idx..end).ok_or_else(bad)?;
                        if let Some(v) = fill {
                            run.fill(v);
                        }
                        idx = end;
                    }
                    if all_lens.get(256).is_none_or(|&l| l == 0) {
                        return Err(bad());
                    }
                    let (lit_lens, dist_lens) = all_lens.split_at_checked(hlit).ok_or_else(bad)?;
                    let lit_table = HuffTable::build(lit_lens)?;
                    let dist_table = HuffTable::build(dist_lens)?;
                    inflate_huff(&mut bits, &lit_table, &dist_table, &mut window)?;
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
        window.flush_span()?;
        if !window.crc != expected_crc
            || (window.total - member_start) as u32 != expected_isize
            || bits.pos as u64 > MAX_GZIP_SRC_BYTES
        {
            return Err(bad());
        }
    }
    Ok(())
}

#[cfg(test)]
pub(super) fn gzip_decode(compressed: &[u8], max_out: usize) -> io::Result<Vec<u8>> {
    let mut out = Vec::new();
    gzip_decode_to(compressed, max_out, &mut out)?;
    Ok(out)
}

// 고정 허프만 부호를 전송 순서로 미리 뒤집는다: 하위 16비트 부호, 상위 16비트 길이.
const FIXED_LIT: [u32; 288] = {
    let mut table = [0u32; 288];
    let mut rest: &mut [u32] = &mut table;
    let mut s = 0u32;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let (code, len) = if s <= 143 {
            (0x30 + s, 8)
        } else if s <= 255 {
            (0x190 + (s - 144), 9)
        } else if s <= 279 {
            (s - 256, 7)
        } else {
            (0xC0 + (s - 280), 8)
        };
        *slot = (code.reverse_bits() >> (32 - len)) | (len << 16);
        rest = tail;
        s += 1;
    }
    table
};

// 일치 길이 3..=258 → LEN_TABLE 색인. 겹치면 뒤 항목이 이긴다: 258은 마지막 항목(기호 285).
const LEN_CODE: [u8; 256] = {
    let mut table = [0u8; 256];
    let mut rest: &mut [u8] = &mut table;
    let mut len = 3usize;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let mut entries: &[(usize, u32)] = &LEN_TABLE;
        let mut i = 0u8;
        while let Some((&(base, extra), more)) = entries.split_first() {
            if base <= len && len < base + (1 << extra) {
                *slot = i;
            }
            entries = more;
            i += 1;
        }
        rest = tail;
        len += 1;
    }
    table
};

// 거리 1..=32768 → DIST_TABLE 색인. d-1 < 256은 그대로, 나머지는 256 + (d-1)>>7 칸을 쓴다.
// 256·257 칸은 쓰이지 않아 0으로 남는다.
const DIST_CODE: [u8; 512] = {
    let mut table = [0u8; 512];
    let mut rest: &mut [u8] = &mut table;
    let mut at = 0usize;
    while let Some((slot, tail)) = rest.split_first_mut() {
        let dist = if at < 256 {
            at + 1
        } else if at >= 258 {
            ((at - 256) << 7) + 1
        } else {
            0
        };
        let mut entries: &[(usize, u32)] = &DIST_TABLE;
        let mut i = 0u8;
        while let Some((&(base, extra), more)) = entries.split_first() {
            if dist != 0 && base <= dist && dist < base + (1 << extra) {
                *slot = i;
            }
            entries = more;
            i += 1;
        }
        rest = tail;
        at += 1;
    }
    table
};

// 호출자는 1 <= dist <= 32768을 지킨다. 범위 밖은 색인 0으로 떨어진다(도달하지 않음).
fn dist_code(dist: usize) -> usize {
    let d = dist.wrapping_sub(1);
    let slot = if d < 256 { d } else { 256usize.wrapping_add(d >> 7) };
    usize::from(DIST_CODE.get(slot).copied().unwrap_or(0))
}

struct BitWriter {
    out: Vec<u8>,
    buf: u64,
    cnt: u32,
}

impl BitWriter {
    fn with_header(capacity: usize) -> Self {
        let mut out = Vec::with_capacity(capacity);
        out.extend_from_slice(&[0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0x00, 0x03]);
        Self { out, buf: 0, cnt: 0 }
    }
    // 한 번에 32비트 이하를 LSB부터 잇는다. 32비트가 차면 4바이트를 한꺼번에 내보낸다.
    fn write_lsb(&mut self, val: u32, n: u32) {
        let mask = if n >= 32 {
            u32::MAX
        } else {
            (1u32 << n).wrapping_sub(1)
        };
        self.buf |= u64::from(val & mask) << self.cnt;
        self.cnt = self.cnt.wrapping_add(n);
        if self.cnt >= 32 {
            self.out.extend_from_slice(&(self.buf as u32).to_le_bytes());
            self.buf >>= 32;
            self.cnt = self.cnt.wrapping_sub(32);
        }
    }
    // 고정 부호표의 한 항목(하위 16비트 부호, 상위 16비트 길이)을 한 번에 쓴다.
    fn write_code(&mut self, code: u32) {
        self.write_lsb(code & 0xFFFF, code >> 16);
    }
    fn write_lit(&mut self, sym: usize) {
        self.write_code(FIXED_LIT.get(sym).copied().unwrap_or(0));
    }
    // 길이 부호+추가 비트, 거리 부호+추가 비트를 각각 한 번에 쓴다(최대 13·18비트).
    // 호출자는 3 <= len <= 258, 1 <= dist <= 32768을 지킨다.
    fn write_match(&mut self, len: usize, dist: usize) {
        let li = usize::from(LEN_CODE.get(len.wrapping_sub(3)).copied().unwrap_or(0));
        let (base, extra) = LEN_TABLE.get(li).copied().unwrap_or((3, 0));
        let code = FIXED_LIT.get(li.wrapping_add(257)).copied().unwrap_or(0);
        let n = code >> 16;
        let len_extra = (len.wrapping_sub(base) as u32) << n;
        self.write_lsb((code & 0xFFFF) | len_extra, n.wrapping_add(extra));
        let di = dist_code(dist);
        let (base, extra) = DIST_TABLE.get(di).copied().unwrap_or((1, 0));
        let rev = (di as u32).reverse_bits() >> 27;
        let dist_extra = (dist.wrapping_sub(base) as u32) << 5;
        self.write_lsb(rev | dist_extra, extra.wrapping_add(5));
    }
    fn finish(mut self, crc: u32, isize_val: u32) -> Vec<u8> {
        while self.cnt > 0 {
            self.out.push(self.buf as u8);
            self.buf >>= 8;
            self.cnt = self.cnt.saturating_sub(8);
        }
        self.out.extend_from_slice(&crc.to_le_bytes());
        self.out.extend_from_slice(&isize_val.to_le_bytes());
        self.out
    }
}

fn hash3(s: [u8; 3]) -> usize {
    (((usize::from(s[0]) << 8) ^ (usize::from(s[1]) << 4) ^ usize::from(s[2]))
        .wrapping_mul(2654435761))
        & 4095
}

pub(super) fn gzip_encode_to(mut input: impl Read, out: &mut (impl Write + ?Sized)) -> io::Result<()> {
    let mut bw = BitWriter::with_header(COPY_BLOCK + 16);
    bw.write_lsb(1, 1); // BFINAL = 1
    bw.write_lsb(1, 2); // BTYPE = 01 (Fixed Huffman)
    let mut head = [usize::MAX; 4096];
    // A full 258-byte match also indexes the next two bytes for its final hash.
    const LOOKAHEAD: usize = 260;
    let mut plain = Vec::with_capacity(DEFLATE_WINDOW + LOOKAHEAD + COPY_BLOCK + 1);
    let (mut base, mut pos) = (0usize, 0usize);
    let mut crc = u32::MAX;
    let mut eof = false;
    loop {
        if plain.len() - pos < LOOKAHEAD && !eof {
            interrupted()?;
            let discard = pos.saturating_sub(DEFLATE_WINDOW);
            plain.drain(..discard);
            base += discard;
            pos -= discard;
            let old = plain.len();
            let n = (&mut input).take(COPY_BLOCK as u64).read_to_end(&mut plain)?;
            crc = update_crc(crc, &plain[old..]);
            eof = n < COPY_BLOCK;
        }
        let rest = &plain[pos..];
        if rest.is_empty() {
            break;
        }
        if bw.out.len() >= COPY_BLOCK {
            out.write_all(&bw.out)?;
            bw.out.clear();
        }
        let i = base + pos;
        if let Some(&key) = rest.first_chunk::<3>() {
            let prev = head
                .get_mut(hash3(key))
                .map_or(usize::MAX, |e| std::mem::replace(e, i));
            // prev < i이므로 거리는 1 이상이다. 빈 칸(usize::MAX)은 먼저 걸러낸다.
            let dist = i.wrapping_sub(prev);
            let past = prev.checked_sub(base).and_then(|p| plain.get(p..))
                .filter(|_| prev != usize::MAX && dist <= DEFLATE_WINDOW);
            if let Some(past) = past.filter(|p| p.first_chunk::<3>() == Some(&key)) {
                let max_len = rest.len().min(258);
                let mlen = past
                    .iter()
                    .zip(rest)
                    .take(max_len)
                    .skip(3)
                    .take_while(|(a, b)| a == b)
                    .count()
                    .wrapping_add(3);
                bw.write_match(mlen, dist);
                for step in 1..mlen {
                    let at = i.wrapping_add(step);
                    if let Some(&k) = rest.get(step..).and_then(<[u8]>::first_chunk::<3>) {
                        if let Some(e) = head.get_mut(hash3(k)) {
                            *e = at;
                        }
                    }
                }
                pos += mlen;
                continue;
            }
        }
        if let Some(&b) = rest.first() {
            bw.write_lit(usize::from(b));
        }
        pos += 1;
    }
    bw.write_lit(256); // EOB
    out.write_all(&bw.finish(!crc, (base + pos) as u32))
}

#[cfg(test)]
pub(super) fn gzip_encode(plain: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    gzip_encode_to(plain, &mut out).unwrap();
    out
}

#[cfg(test)]
mod tests;
