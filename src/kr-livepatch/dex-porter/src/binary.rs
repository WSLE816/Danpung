// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounds-checked little-endian data primitives and Dalvik container integrity.
use crate::model::Result;
use std::{fs, io::Read, path::Path};
pub const MAX: usize = 32 << 20;
pub fn read(path: &Path) -> Result<Vec<u8>> {
    let mut opts = fs::OpenOptions::new();
    opts.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let f = opts.open(path).map_err(|e| format!("input open: {e}"))?;
    let m = f.metadata().map_err(|e| e.to_string())?;
    if !m.is_file() || m.len() == 0 || m.len() > MAX as u64 {
        return Err("invalid input length".into());
    }
    let mut data = Vec::with_capacity(m.len() as usize);
    f.take(MAX as u64 + 1)
        .read_to_end(&mut data)
        .map_err(|e| e.to_string())?;
    if m.len() != data.len() as u64 {
        return Err("input changed".into());
    }
    Ok(data)
}
pub fn part(b: &[u8], o: usize, n: usize) -> Result<&[u8]> {
    b.get(o..o.saturating_add(n))
        .ok_or_else(|| format!("range {o}+{n} outside {}", b.len()))
}
fn fixed<const N: usize>(b: &[u8], offset: usize) -> Result<[u8; N]> {
    b.get(offset..)
        .and_then(<[_]>::first_chunk::<N>)
        .copied()
        .ok_or_else(|| format!("range {offset}+{N} outside {}", b.len()))
}
pub fn int(b: &[u8], o: usize) -> Result<u32> {
    Ok(u32::from_le_bytes(fixed(b, o)?))
}
pub fn uint(b: &[u8], o: usize) -> Result<usize> {
    Ok(int(b, o)? as usize)
}
pub fn short(b: &[u8], o: usize) -> Result<usize> {
    Ok(usize::from(u16::from_le_bytes(fixed(b, o)?)))
}
pub struct Reader<'a> {
    pub b: &'a [u8],
    pub at: usize,
}
impl<'a> Reader<'a> {
    pub fn new(b: &'a [u8], at: usize) -> Result<Self> {
        if at > b.len() {
            return Err("invalid offset".into());
        }
        Ok(Self { b, at })
    }
    pub fn get(&mut self, n: usize) -> Result<&'a [u8]> {
        let bytes = part(self.b, self.at, n)?;
        self.at += n;
        Ok(bytes)
    }
    pub fn array<const N: usize>(&mut self) -> Result<[u8; N]> {
        let value = fixed(self.b, self.at)?;
        // fixed proved the full width fits. A failed read never advances at.
        self.at += N;
        Ok(value)
    }
    pub fn byte(&mut self) -> Result<u8> {
        let [byte] = self.array()?;
        Ok(byte)
    }
    pub fn le(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes(self.array()?))
    }
    pub fn small(&mut self) -> Result<u16> {
        Ok(u16::from_le_bytes(self.array()?))
    }
    pub fn uleb(&mut self) -> Result<u32> {
        let mut n = 0;
        for shift in [0, 7, 14, 21, 28] {
            let b = self.byte()?;
            if shift == 28 && b > 15 {
                return Err("unsigned LEB128 overflow".into());
            }
            n |= u32::from(b & 127) << shift;
            if b < 128 {
                return Ok(n);
            }
        }
        Err("unterminated LEB128".into())
    }
    pub fn sleb(&mut self) -> Result<i32> {
        let mut n = 0i64;
        for shift in [0, 7, 14, 21, 28] {
            let b = self.byte()?;
            n |= i64::from(b & 127) << shift;
            if b < 128 {
                if b & 64 != 0 {
                    n |= (-1i64) << (shift + 7)
                }
                return i32::try_from(n).map_err(|_| "signed LEB128 overflow".into());
            }
        }
        Err("unterminated signed LEB128".into())
    }
    pub fn count(&mut self) -> Result<usize> {
        let n = self.uleb()? as usize;
        if n > 65536 || n > self.b.len() - self.at {
            return Err("impossible list size".into());
        }
        Ok(n)
    }
}
pub trait Output {
    fn word(&mut self, v: u32);
    fn small(&mut self, v: u16);
    fn uleb(&mut self, v: u32);
    fn sleb(&mut self, v: i32);
    fn align(&mut self);
    fn put(&mut self, off: usize, v: u32);
}
impl Output for Vec<u8> {
    fn word(&mut self, v: u32) {
        self.extend_from_slice(&v.to_le_bytes())
    }
    fn small(&mut self, v: u16) {
        self.extend_from_slice(&v.to_le_bytes())
    }
    fn uleb(&mut self, mut v: u32) {
        while v >= 128 {
            self.push(v as u8 | 128);
            v >>= 7;
        }
        self.push(v as u8)
    }
    fn sleb(&mut self, mut v: i32) {
        loop {
            let b = v as u8 & 127;
            v >>= 7;
            if (v == 0 && b & 64 == 0) || (v == -1 && b & 64 != 0) {
                self.push(b);
                return;
            }
            self.push(b | 128);
        }
    }
    fn align(&mut self) {
        while !self.len().is_multiple_of(4) {
            self.push(0)
        }
    }
    fn put(&mut self, off: usize, v: u32) {
        self[off..off + 4].copy_from_slice(&v.to_le_bytes())
    }
}
pub fn hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &byte in bytes {
        s.push(char::from(HEX[usize::from(byte >> 4)]));
        s.push(char::from(HEX[usize::from(byte & 15)]));
    }
    s
}
pub fn sha(b: &[u8]) -> String {
    hex(&crate::hash::sha256(b))
}
/// SHA-1 is mandated by the DEX035 header. Package pins use SHA-256.
pub fn signature(bytes: &[u8]) -> [u8; 20] {
    let mut s = [
        0x67452301u32,
        0xefcdab89,
        0x98badcfe,
        0x10325476,
        0xc3d2e1f0,
    ];
    let (chunks, tail) = bytes.as_chunks::<64>();
    let mut last = [0u8; 128];
    let n = if tail.len() < 56 { 64 } else { 128 };
    last[..tail.len()].copy_from_slice(tail);
    last[tail.len()] = 128;
    last[n - 8..n].copy_from_slice(&((bytes.len() as u64) * 8).to_be_bytes());
    for chunk in chunks.iter().chain(last[..n].as_chunks::<64>().0) {
        let mut words = [0u32; 80];
        for (w, b) in words.iter_mut().zip(chunk.as_chunks::<4>().0) {
            *w = u32::from_be_bytes(*b);
        }
        for i in 16..80 {
            words[i] = (words[i - 3] ^ words[i - 8] ^ words[i - 14] ^ words[i - 16]).rotate_left(1)
        }
        let [mut a, mut b, mut c, mut d, mut e] = s;
        for (i, w) in words.into_iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | (!b & d), 0x5a827999),
                20..=39 => (b ^ c ^ d, 0x6ed9eba1),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8f1bbcdc),
                _ => (b ^ c ^ d, 0xca62c1d6),
            };
            let t = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(w);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = t;
        }
        for (h, v) in s.iter_mut().zip([a, b, c, d, e]) {
            *h = h.wrapping_add(v)
        }
    }
    let mut result = [0; 20];
    for (h, dst) in s.iter().zip(result.as_chunks_mut::<4>().0) {
        dst.copy_from_slice(&h.to_be_bytes())
    }
    result
}
pub fn dex_header(b: &[u8], optimized: bool) -> Result<()> {
    if b.len() < 112
        || b.len() > MAX
        || !b.starts_with(b"dex\n035\0")
        || uint(b, 32)? != b.len()
        || int(b, 36)? != 112
        || int(b, 40)? != 0x12345678
        || int(b, 8)? != adler2::adler32_slice(&b[12..])
    {
        return Err("invalid DEX035 header or checksum".into());
    }
    if !optimized && signature(&b[32..]) != b[12..32] {
        return Err("DEX signature mismatch".into());
    }
    Ok(())
}
pub struct Odex<'a> {
    pub dex: &'a [u8],
    pub deps: Vec<(&'a str, &'a [u8])>,
}
pub fn odex(b: &[u8]) -> Result<Odex<'_>> {
    if !b.starts_with(b"dey\n036\0") {
        return Err("expected Dalvik ODEX036".into());
    }
    let (o, n, d, z, opt, end) = (
        uint(b, 8)?,
        uint(b, 12)?,
        uint(b, 16)?,
        uint(b, 20)?,
        uint(b, 24)?,
        uint(b, 28)?,
    );
    let dex = part(b, o, n)?;
    let deps = part(b, d, z)?;
    part(b, opt, end)?;
    if o != 40
        || o + n > d
        || d + z > opt
        || opt + end != b.len()
        || z < 16
        || adler2::adler32_slice(&b[d..]) != int(b, 36)?
    {
        return Err("ODEX ranges or dependency checksum".into());
    }
    dex_header(dex, true)?;
    let mut r = Reader::new(deps, 12)?;
    let mut names = Vec::new();
    let n = r.le()?;
    if n > 128 {
        return Err("too many boot files".into());
    }
    for _ in 0..n {
        let len = r.le()? as usize;
        let path = std::str::from_utf8(r.get(len)?).map_err(|_| "bad dependency")?;
        let name = path
            .strip_prefix("/system/framework/")
            .and_then(|s| s.strip_suffix('\0'))
            .ok_or("unsupported boot path")?;
        if !name.ends_with(".odex")
            || !name
                .bytes()
                .all(|x| x.is_ascii_alphanumeric() || b"._-".contains(&x))
        {
            return Err("invalid boot name".into());
        }
        names.push((name, r.get(20)?));
    }
    if r.at != deps.len() {
        return Err("extra ODEX dependencies".into());
    }
    Ok(Odex { dex, deps: names })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn dex_sha() {
        assert_eq!(
            hex(&signature(b"abc")),
            "a9993e364706816aba3e25717850c26c9cd0d89d"
        );
        assert_eq!(
            hex(&signature(&[b'a'; 1000000])),
            "34aa973cd4c4daa4f61eeb2bdbad27316534016f"
        );
    }
    #[test]
    fn leb() {
        for i in [0, 1, -1, 63, 64, -65, -64, 128, 10000, i32::MIN, i32::MAX] {
            let mut b = Vec::new();
            b.sleb(i);
            b.uleb(i as u32);
            let mut r = Reader::new(&b, 0).unwrap();
            assert_eq!(r.sleb().unwrap(), i);
            assert_eq!(r.uleb().unwrap(), i as u32);
        }
        assert!(Reader::new(&[0xff; 6], 0).unwrap().uleb().is_err());
    }
}

#[cfg(test)]
mod fixed_tests {
    use super::*;

    #[test]
    fn clipped_fields_do_not_consume_the_prefix() {
        let bytes = [0x78, 0x56, 0x34, 0x12, 0xff];
        let mut r = Reader::new(&bytes, 0).unwrap();
        assert_eq!(r.le(), Ok(0x1234_5678));
        assert!(r.small().is_err());
        assert!(r.array::<32>().is_err());
        assert_eq!(r.at, 4);
        assert_eq!(r.byte(), Ok(255));
        assert!(r.byte().is_err());
        assert_eq!(r.at, bytes.len());
        assert!(int(&bytes, usize::MAX).is_err());
        assert!(short(&bytes, usize::MAX).is_err());
    }

    #[test]
    fn hex_preserves_all_nibbles_including_zeroes() {
        let bytes: Vec<_> = (0..=255u8).collect();
        let expected: String = bytes.iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(hex(&bytes), expected);
    }
}
