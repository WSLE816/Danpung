//! Shared, allocation-free ELF32 ARM assembly recipe matcher.
//! Rules and images are admitted by the packaging/catalog or the stamped LivePatch manifest.
#![forbid(unsafe_code)]

type Result<T> = core::result::Result<T, &'static str>;

fn part(s: &[u8], start: usize, len: usize) -> Result<&[u8]> {
    s.get(start..start.checked_add(len).ok_or("range overflow")?)
        .ok_or("outside image")
}

pub(crate) fn fixed<const N: usize>(bytes: &[u8], at: usize) -> Option<[u8; N]> {
    bytes.get(at..)?.first_chunk().copied()
}

pub(crate) fn u16_at(s: &[u8], i: usize) -> Result<usize> {
    Ok(usize::from(u16::from_le_bytes(fixed(s, i).ok_or("outside image")?)))
}

pub(crate) fn u32_at(s: &[u8], i: usize) -> Result<usize> {
    Ok(u32::from_le_bytes(fixed(s, i).ok_or("outside image")?) as usize)
}

#[derive(Clone, Copy)]
struct Text {
    file: usize,
    va: usize,
    size: usize,
}

fn executable_text(image: &[u8]) -> Result<Text> {
    if part(image, 0, 7)? != b"\x7fELF\x01\x01\x01"
        || u16_at(image, 16)? != 3
        || u16_at(image, 18)? != 40
        || u32_at(image, 20)? != 1
        || (u32_at(image, 36)? & 0xff00_0400) != 0x0500_0000
        || u16_at(image, 40)? != 52
        || u16_at(image, 42)? != 32
        || u16_at(image, 46)? != 40
    {
        return Err("expected little-endian ARM EABI5 shared library");
    }
    let ph = part(image, u32_at(image, 28)?, u16_at(image, 44)? * 32)?;
    let sh = part(image, u32_at(image, 32)?, u16_at(image, 48)? * 40)?;
    let names = part(sh, u16_at(image, 50)? * 40, 40)?;
    if u32_at(names, 4)? != 3 {
        return Err("invalid section string table");
    }
    let strings = part(image, u32_at(names, 16)?, u32_at(names, 20)?)?;
    let mut found = None;
    for s in sh.as_chunks::<40>().0 {
        let name = strings.get(u32_at(s, 0)?..).ok_or("invalid section name")?;
        if !name.starts_with(b".text\0") {
            continue;
        }
        if found.is_some() || u32_at(s, 4)? != 1 || (u32_at(s, 8)? & 7) != 6 {
            return Err("invalid or ambiguous executable text");
        }
        let t = Text {
            file: u32_at(s, 16)?,
            va: u32_at(s, 12)?,
            size: u32_at(s, 20)?,
        };
        part(image, t.file, t.size)?;
        if t.size == 0 || (t.va as u64 + t.size as u64) > u32::MAX as u64 {
            return Err("invalid ARM text range");
        }
        found = Some(t);
    }
    let t = found.ok_or("missing executable text")?;
    let mut mapped = false;
    for p in ph.as_chunks::<32>().0 {
        if u32_at(p, 0)? != 1 {
            continue;
        }
        let file = u32_at(p, 4)?;
        let va = u32_at(p, 8)?;
        let size = u32_at(p, 16)?;
        let memory = u32_at(p, 20)?;
        part(image, file, size)?;
        if size > memory {
            return Err("invalid load segment");
        }
        if va as u64 >= t.va as u64 + t.size as u64 || (va as u64 + memory as u64) <= t.va as u64 {
            continue;
        }
        let relative = t.va.checked_sub(va).ok_or("overlapping load segment")?;
        if mapped
            || u32_at(p, 24)? != 5
            || t.file.checked_sub(file) != Some(relative)
            || size.checked_sub(relative).is_none_or(|rest| rest < t.size)
        {
            return Err("text must have exactly one file-backed RX mapping");
        }
        mapped = true;
    }
    if !mapped {
        return Err("unmapped text");
    }
    Ok(t)
}

// SHA-256, FIPS 180-4. No hardware-specific implementation or allocator on KitKat.
const K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

fn compress(state: &mut [u32; 8], block: &[u8]) {
    let mut words = [0u32; 64];
    for (i, bytes) in block.as_chunks::<4>().0.iter().enumerate() {
        words[i] = u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
    }
    for i in 16..64 {
        let x = words[i - 15];
        let y = words[i - 2];
        let s0 = x.rotate_right(7) ^ x.rotate_right(18) ^ (x >> 3);
        let s1 = y.rotate_right(17) ^ y.rotate_right(19) ^ (y >> 10);
        words[i] = words[i - 16]
            .wrapping_add(s0)
            .wrapping_add(words[i - 7])
            .wrapping_add(s1);
    }
    let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = *state;
    for i in 0..64 {
        let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
        let t1 = h
            .wrapping_add(s1)
            .wrapping_add((e & f) ^ (!e & g))
            .wrapping_add(K[i])
            .wrapping_add(words[i]);
        let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
        let t2 = s0.wrapping_add((a & b) ^ (a & c) ^ (b & c));
        h = g;
        g = f;
        f = e;
        e = d.wrapping_add(t1);
        d = c;
        c = b;
        b = a;
        a = t1.wrapping_add(t2);
    }
    for (s, v) in state.iter_mut().zip([a, b, c, d, e, f, g, h]) {
        *s = s.wrapping_add(v);
    }
}

pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut state = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    let (chunks, rest) = data.as_chunks::<64>();
    for block in chunks {
        compress(&mut state, block);
    }
    let mut tail = [0u8; 64];
    tail[..rest.len()].copy_from_slice(rest);
    tail[rest.len()] = 0x80;
    if rest.len() >= 56 {
        compress(&mut state, &tail);
        tail.fill(0);
    }
    tail[56..].copy_from_slice(&((data.len() as u64) * 8).to_be_bytes());
    compress(&mut state, &tail);
    let mut out = [0u8; 32];
    for (cell, val) in out.as_chunks_mut::<4>().0.iter_mut().zip(state) {
        cell.copy_from_slice(&val.to_be_bytes());
    }
    out
}

fn nibble(c: u8) -> Result<u8> {
    match c {
        b'0'..=b'9' => Ok(c - b'0'),
        b'a'..=b'f' => Ok(c - b'a' + 10),
        _ => Err("invalid hex"),
    }
}

fn byte(pair: &[u8]) -> Result<u8> {
    Ok((nibble(pair[0])? << 4) | nibble(pair[1])?)
}

fn parse_digest(s: &[u8]) -> Result<[u8; 32]> {
    if s.len() != 64 {
        return Err("invalid SHA-256 length");
    }
    let mut hash = [0u8; 32];
    for (v, pair) in hash.iter_mut().zip(s.as_chunks::<2>().0) {
        *v = byte(pair)?;
    }
    Ok(hash)
}

fn numeric(s: &[u8]) -> Result<usize> {
    if s.is_empty() {
        return Err("empty integer");
    }
    s.iter().try_fold(0usize, |a, &ch| {
        if !ch.is_ascii_digit() {
            return Err("invalid integer");
        }
        a.checked_mul(10)
            .and_then(|v| v.checked_add((ch - b'0') as usize))
            .ok_or("integer overflow")
    })
}

#[derive(Clone, Copy)]
struct Rule<'a> {
    align: usize,
    width: usize,
    at: usize,
    before: [u8; 32],
    after: [u8; 32],
    hex: &'a [u8],
}

fn parse(rule: &[u8]) -> Result<Rule<'_>> {
    let mut fields = rule.split(|&b| b == b':');
    let mut field = || fields.next().ok_or("missing slot field");
    let r = Rule {
        align: numeric(field()?)?,
        width: numeric(field()?)?,
        at: numeric(field()?)?,
        before: parse_digest(field()?)?,
        after: parse_digest(field()?)?,
        hex: field()?,
    };
    if fields.next().is_some()
        || !r.align.is_power_of_two()
        || r.align > 4096
        || r.hex.is_empty()
        || !r.hex.len().is_multiple_of(2)
        || r.before == r.after
        || r.width
            .checked_sub(r.at)
            .is_none_or(|n| n < r.hex.len() / 2)
    {
        return Err("invalid slot geometry or digest");
    }
    for pair in r.hex.as_chunks::<2>().0 {
        byte(pair)?;
    }
    Ok(r)
}

fn search(image: &[u8], t: Text, r: &Rule<'_>, blank_only: bool) -> Result<(usize, bool)> {
    let code = part(image, t.file, t.size)?;
    let last = t.size.checked_sub(r.width).ok_or("window outside text")?;
    let first = 0usize.wrapping_sub(t.va).wrapping_sub(r.at) & (r.align - 1);
    let mut hit = None;
    for i in (first..=last).step_by(r.align) {
        let window = &code[i..i + r.width];
        let slot = &window[r.at..r.at + r.hex.len() / 2];
        if blank_only && slot.iter().any(|&v| v != 0) {
            continue;
        }
        let h = sha256(window);
        let applied = !blank_only && h == r.after;
        if h != r.before && !applied {
            continue;
        }
        if hit.is_some() {
            return Err("ambiguous assembly window");
        }
        if applied {
            for (pair, &value) in r.hex.as_chunks::<2>().0.iter().zip(slot) {
                if byte(pair)? != value {
                    return Err("installed fragment mismatch");
                }
            }
        }
        hit = Some((t.file + i, applied));
    }
    hit.ok_or("missing assembly window")
}

#[allow(dead_code)]
pub fn locate(image: &[u8], rule: &[u8]) -> Result<(usize, bool)> {
    search(image, executable_text(image)?, &parse(rule)?, false)
}

pub fn apply(image: &mut [u8], rules: &[u8], blank_only: bool) -> Result<()> {
    // The stamped 4096-byte manifest cannot encode 32 rules (two 64-digit digests per rule).
    const CAP: usize = 32;
    if rules.len() >= 4096 {
        return Err("assembly rules exceed manifest capacity");
    }
    let t = executable_text(image)?;
    let mut original = [0u8; 2048];
    let mut spans = [(0usize, 0usize); CAP];
    let mut previous_state = None;
    for (n, raw) in rules.split(|&b| b == b',').enumerate() {
        if n == CAP {
            return Err("too many assembly windows for manifest");
        }
        let r = parse(raw)?;
        let (pos, applied) = search(image, t, &r, blank_only)?;
        if previous_state.is_some_and(|state| state != applied) {
            return Err("partially installed assembly");
        }
        previous_state = Some(applied);
        if spans[..n]
            .iter()
            .any(|&(a, b)| pos < b && a < pos + r.width)
        {
            return Err("overlapping assembly windows");
        }
        if !applied {
            // Preflight the complete result of each rule, then put back its original bytes.
            // A bad later rule leaves the caller's entire image unchanged.
            let window = &mut image[pos..pos + r.width];
            let len = r.hex.len() / 2;
            let saved = &mut original[..len];
            saved.copy_from_slice(&window[r.at..r.at + len]);
            for (dest, pair) in window[r.at..].iter_mut().zip(r.hex.as_chunks::<2>().0) {
                *dest = byte(pair)?;
            }
            let valid = sha256(window) == r.after;
            window[r.at..r.at + len].copy_from_slice(saved);
            if !valid {
                return Err("assembled window digest mismatch");
            }
        }
        spans[n] = (pos, pos + r.width);
    }
    if previous_state == Some(true) {
        return Ok(());
    }
    for (raw, (start, end)) in rules.split(|&b| b == b',').zip(spans) {
        let r = parse(raw)?;
        let window = &mut image[start..end];
        for (v, pair) in window[r.at..].iter_mut().zip(r.hex.as_chunks::<2>().0) {
            *v = byte(pair)?;
        }
    }
    Ok(())
}
