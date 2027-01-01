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
    fn text(&mut self, raw: &[u8], span: i32) -> Option<i32> {
        if span < 0 {
            self.raw(b"-1:;")?;
            return Some(-1);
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
        // Reuse these UTF-8 bytes for lazy text access. The start is
        // relative to this step (or the ordered list of destinations).
        let start = self.0.len();
        if start > i16::MAX as usize || word.len() > u16::MAX as usize {
            return None;
        }
        self.raw(word)?;
        self.byte(b';')?;
        Some(((start as i32) << 16) | word.len() as i32)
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

// A fixed twelve-word row allows direct access to a later maneuver. The
// trace fields are already in the order consumed by nav_trace. Lane tokens
// follow the directory in packed little-endian words. A step has at most
// 16 lanes of 16 directions, i.e. 272 tokens including the lane lengths.
fn step(
    raw: &[u8],
    words: &mut &[i32],
    directory: &mut FallibleVec<i32>,
    payload: &mut FallibleVec<i32>,
    text: &mut [i32; 17],
) -> Option<Key> {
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
    text[0] = key.text(raw, caption)?;
    if lanes < 0 {
        key.byte(b'O')?
    }
    key.number(lanes.max(0), b'[')?;
    let mut trace = [lanes.max(0), 0, if lanes < 0 { 5 } else { 0 }, 0, 0, 0, 0];
    if lanes > 0 {
        let (&[marked, unsupported, shapes, directions, reason, hint], rest) =
            words.split_first_chunk::<6>()?;
        trace = [lanes, directions, reason, shapes, marked, unsupported, hint];
        *words = rest;
    }
    directory.try_extend_from_slice(&trace).ok()?;
    let mut bytes = [0u8; 272];
    let mut count = 0usize;
    let mut token = |v: u8| -> Option<()> {
        *bytes.get_mut(count)? = v;
        count = count.checked_add(1)?;
        Some(())
    };
    for _ in 0..lanes {
        let (&n, rest) = words.split_first()?;
        *words = rest;
        key.number(n, b'[')?;
        token(n as u8)?;
        for _ in 0..n {
            let (&[shape, seen], rest) = words.split_first_chunk::<2>()?;
            *words = rest;
            token((seen >> 8) as u8)?;
            key.flag(seen & 2 != 0, b':')?;
            key.number(shape, b':')?;
            key.flag(seen & 4 != 0, b':')?;
            key.flag(seen & 1 != 0, b';')?;
        }
        key.byte(b']')?;
    }
    key.byte(b']')?;
    let pos = if count == 0 { 0 } else { payload.len() };
    directory
        .try_push(((pos as i32) << 9) | count as i32)
        .ok()?;
    let padded = count.checked_next_multiple_of(4)?;
    for &chunk in bytes.get(..padded)?.as_chunks::<4>().0 {
        payload.try_push(i32::from_le_bytes(chunk)).ok()?;
    }
    key.number(names, b'[')?;
    for label in text.get_mut(1..)?.get_mut(..names as usize)? {
        let (&span, rest) = words.split_first()?;
        *words = rest;
        *label = key.text(raw, span)?;
    }
    key.byte(b']')?;
    Some(key)
}

fn write_hash(out: &mut FallibleVec<i32>, input: &[u8]) -> Option<()> {
    for &word in d_common::sha256(input).as_chunks::<4>().0 {
        out.try_push(i32::from_be_bytes(word)).ok()?;
    }
    Some(())
}

/// Order: decoded fields, directory, packed lanes, stop offsets and raw digest.
/// Semantic equality begins AFTER the raw digest. Each step retains both its
/// eight big-endian SHA-256 words and the complete length-prefixed key. Neither
/// raw field order nor optional estimates may start another route.
pub(super) fn append(fields: &mut FallibleVec<i32>, body: &[u8]) -> Option<()> {
    let boundary = fields.len();
    let mut cursor = 2usize;
    let mut payload = FallibleVec::try_new().ok()?;
    let mut rows = FallibleVec::try_new().ok()?;
    let mut directory = FallibleVec::try_new().ok()?;
    let mut destinations = Key::new()?;
    let mut end = -1;
    let mut offsets = [0i32; 16];
    let (mut count, mut stops) = (0i32, 0i32);
    while let Some(&item) = fields.get(cursor) {
        let mut parts = fields.get(cursor..)?;
        let base = directory.len();
        let at = cursor as i32;
        match item {
            1 => {
                directory.try_push(at).ok()?;
                count = count.wrapping_add(1);
                let sig = rows.len();
                directory.try_extend_from_slice(&[0, sig as i32, 0]).ok()?;
                let mut labels = [-1; 17];
                let key = step(body, &mut parts, &mut directory, &mut payload, &mut labels)?;
                let start = cursor;
                cursor = boundary.checked_sub(parts.len())?;
                // Rewrite only the string spans. The typed directions stay
                // available independently of the projected token sequence.
                let detail = fields.get_mut(start..cursor)?;
                let (head, rest) = detail.split_first_chunk_mut::<8>()?;
                head[5] = labels[0];
                let n = head[7] as usize;
                let road = rest.len().checked_sub(n)?;
                rest.get_mut(road..)?
                    .copy_from_slice(labels.get(1..)?.get(..n)?);
                write_hash(&mut rows, &key.0)?;
                key.append(&mut rows)?;
                let span = directory.get_mut(base..)?.first_chunk_mut::<4>()?;
                span[1] = cursor as i32;
                span[3] = rows.len().checked_sub(sig)? as i32;
            }
            2 => {
                let (&[_, span, ..], tail) = parts.split_first_chunk::<6>()?;
                cursor = boundary.checked_sub(tail.len())?;
                *offsets.get_mut(stops as usize)? = at;
                stops = stops.wrapping_add(1);
                end = endpoint(body, span)?;
                *fields.get_mut(cursor.checked_sub(5)?)? = destinations.text(body, span)?;
                // Estimates (including the optional charge plan) may change
                // for the same ordered stops without a route change.
            }
            _ => return None,
        }
    }
    fields.try_extend_from_slice(&directory).ok()?;
    fields.try_extend_from_slice(&payload).ok()?;
    fields
        .try_extend_from_slice(offsets.get(..stops as usize)?)
        .ok()?;
    write_hash(fields, body)?;
    let keys = fields.len();
    fields.try_extend_from_slice(&rows).ok()?;
    destinations.append(fields)?;
    fields
        .try_extend_from_slice(&[count, stops, boundary as i32, end, keys as i32])
        .ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_step_key_keeps_absence_negative_numbers_and_utf16_lengths() {
        let text = "a🎐".as_bytes();
        let mut words = &[1, 3, 9, -1, -1, 5, 0, 0][..];
        let mut directory = FallibleVec::try_new().unwrap();
        let key = step(
            text,
            &mut words,
            &mut directory,
            &mut FallibleVec::try_new().unwrap(),
            &mut [-1; 17],
        )
        .unwrap();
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
