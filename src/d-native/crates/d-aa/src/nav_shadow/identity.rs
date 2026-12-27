// SPDX-License-Identifier: GPL-3.0-or-later
//! Semantic identity of an AA STATE. Field order on the wire is irrelevant.
//! Preserve the existing UTF-16-length-prefixed step signatures. Equality
//! still compares the complete normalized content, never just a digest.
use d_kitkat_rt::FallibleVec;

struct Key(FallibleVec<u8>);
impl Key {
    fn new() -> Option<Self> {
        Some(Self(FallibleVec::try_new().ok()?))
    }
    fn raw(&mut self, b: &[u8]) -> Option<()> {
        self.0.try_extend_from_slice(b).ok()
    }
    fn byte(&mut self, c: u8) -> Option<()> {
        self.0.try_push(c).ok()
    }
    fn flag(&mut self, yes: bool, delimiter: u8) -> Option<()> {
        self.raw(if yes { b"true" } else { b"false" })?;
        self.byte(delimiter)
    }
    fn number(&mut self, v: i32, delimiter: u8) -> Option<()> {
        if v < 0 {
            self.byte(b'-')?
        }
        let mut digits = [0; 10];
        let mut n = v.unsigned_abs();
        let mut at = digits.len();
        loop {
            at = at.checked_sub(1)?;
            *digits.get_mut(at)? = b'0'.wrapping_add((n % 10) as u8);
            n /= 10;
            if n == 0 {
                break;
            }
        }
        self.raw(digits.get(at..)?)?;
        self.byte(delimiter)
    }
    fn text(&mut self, raw: &[u8], span: i32) -> Option<()> {
        if span < 0 {
            return self.raw(b"-1:;");
        }
        let word = substring(raw, span)?;
        // Android String.length counts surrogate pairs twice.
        let length = word.iter().fold(0i32, |n, &v| {
            n.wrapping_add(match v {
                0x80..=0xbf => 0,
                0xf0..=255 => 2,
                _ => 1,
            })
        });
        self.number(length, b':')?;
        self.raw(word)?;
        self.byte(b';')
    }
    fn append(&self, out: &mut FallibleVec<i32>) -> Option<()> {
        // Include the unpadded byte count so embedded NULs cannot alias.
        out.try_push(self.0.len() as i32).ok()?;
        for block in self.0.chunks(4) {
            let mut packed = [0; 4];
            for (p, b) in packed.iter_mut().zip(block) {
                *p = *b
            }
            out.try_push(i32::from_le_bytes(packed)).ok()?;
        }
        Some(())
    }
}

fn substring(raw: &[u8], span: i32) -> Option<&[u8]> {
    let start = (span as usize) >> 16;
    raw.get(start..start.checked_add((span & 65535) as usize)?)
}

fn endpoint(raw: &[u8], span: i32) -> Option<i32> {
    if span < 0 {
        return Some(-1);
    }
    let address = substring(raw, span)?;
    let Some(first) = address.iter().position(|&b| b > 32) else {
        return Some(-1);
    };
    let last = address.iter().rposition(|&b| b > 32)?;
    let len = last.checked_sub(first)?.checked_add(1)?;
    Some((((span >> 16).checked_add(first as i32)?) << 16) | len as i32)
}

fn step(raw: &[u8], words: &mut &[i32]) -> Option<Key> {
    let mut key = Key::new()?;
    let (&[_, flags, kind, exit, angle, caption, lanes, names], tail) =
        words.split_first_chunk::<8>()?;
    *words = tail;
    if flags == 0 {
        key.byte(b'0')?
    } else {
        key.byte(b'1')?;
        key.flag(flags & 2 != 0, b':')?;
        key.number(kind, b':')?;
        key.flag(flags & 4 != 0, b':')?;
        key.number(exit, b':')?;
        key.flag(flags & 8 != 0, b':')?;
        key.number(angle, b';')?;
    }
    key.text(raw, caption)?;
    if lanes < 0 {
        key.byte(b'O')?
    }
    key.number(lanes.max(0), b'[')?;
    if lanes > 0 {
        *words = words.get(6..)?
    }
    for _ in 0..lanes {
        let (&n, rest) = words.split_first()?;
        *words = rest;
        key.number(n, b'[')?;
        for _ in 0..n {
            let (&[shape, seen], rest) = words.split_first_chunk::<2>()?;
            *words = rest;
            key.flag(seen & 2 != 0, b':')?;
            key.number(shape, b':')?;
            key.flag(seen & 4 != 0, b':')?;
            key.flag(seen & 1 != 0, b';')?;
        }
        key.byte(b']')?;
    }
    key.byte(b']')?;
    key.number(names, b'[')?;
    for _ in 0..names {
        let (&span, rest) = words.split_first()?;
        *words = rest;
        key.text(raw, span)?;
    }
    key.byte(b']')?;
    Some(key)
}

/// Append a self-contained identity section. Each step has 64 signature
/// characters, then an exact byte count and packed words. Destinations
/// follow in their own order. The footer contains the trimmed endpoint
/// span and the offset of this section in the adapter's int array.
pub(super) fn append(fields: &mut FallibleVec<i32>, body: &[u8]) -> Option<()> {
    let boundary = fields.len();
    let mut parts = fields.get(2..)?;
    let mut rows = FallibleVec::try_new().ok()?;
    let mut destinations = Key::new()?;
    let mut end = -1;
    let (mut count, mut stops) = (0i32, 0i32);
    while let Some(&item) = parts.first() {
        match item {
            1 => {
                count = count.wrapping_add(1);
                let key = step(body, &mut parts)?;
                for byte in d_common::sha256(&key.0) {
                    rows.try_extend_from_slice(&crate::hex_byte(byte).map(i32::from))
                        .ok()?;
                }
                key.append(&mut rows)?;
            }
            2 => {
                let (&[_, span, charging, ports, free, kw], tail) =
                    parts.split_first_chunk::<6>()?;
                parts = tail;
                stops = stops.wrapping_add(1);
                end = endpoint(body, span)?;
                destinations.text(body, span)?;
                destinations.byte(if charging == 0 { b'0' } else { b'1' })?;
                if charging != 0 {
                    destinations.number(ports, b':')?;
                    destinations.number(free, b':')?;
                    destinations.number(kw, b';')?;
                }
            }
            _ => return None,
        }
    }
    fields.try_extend_from_slice(&rows).ok()?;
    destinations.append(fields)?;
    fields
        .try_extend_from_slice(&[count, stops, end, boundary as i32])
        .ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_step_key_keeps_absence_negative_numbers_and_utf16_lengths() {
        let text = "a🎐".as_bytes();
        let mut words = &[1, 3, 9, -1, -1, 5, 0, 0][..];
        let key = step(text, &mut words).unwrap();
        assert_eq!(&*key.0, "1true:9:false:-1:false:-1;3:a🎐;0[]0[]".as_bytes());
        assert!(words.is_empty());
        let mut key = Key::new().unwrap();
        key.number(i32::MIN, b';').unwrap();
        assert_eq!(&*key.0, b"-2147483648;");
    }
    #[test]
    fn only_the_nonempty_trimmed_last_destination_can_replace_a_route() {
        assert_eq!(endpoint(b"  ab  ", 6), Some((2 << 16) | 2));
        assert_eq!(endpoint(b" \t ", 3), Some(-1));
        assert_eq!(endpoint(b"", 0), Some(-1));
        assert_eq!(endpoint(b"gone", -1), Some(-1));
    }
}
