// SPDX-License-Identifier: GPL-3.0-or-later
//! CarPlay cold-start observations. No string from Android enters the
//! journal without strict validation. Session order uses monotonic time.
use crate::wire::{Fields, Output};
const SIZE: usize = 25;
const MAX: i32 = 99_999_999;
type Row = [i32; SIZE];

// File rows are canonical decimals. Only the sequence, boot and service
// attachment are the identity of a provisional entry and its late answer.
fn identity(line: &[u8]) -> Option<[i32; 3]> {
    let mut id = [0; 3];
    let mut fields = line.split(|&s| s == b' ');
    for n in 0..SIZE {
        let v = fields.next()?;
        let value = match v {
            b"-1" => -1,
            b"0" => 0,
            [b'1'..=b'9', ..] if v.len() <= 8 => decimal(v)?,
            _ => return None,
        };
        match n {
            0 if value != 1 => return None,
            1 => id[0] = value,
            2 => id[1] = value,
            5 => id[2] = value,
            _ => {}
        }
    }
    fields.next().is_none().then_some(id)
}

fn decimal(v: &[u8]) -> Option<i32> {
    if v.is_empty() {
        return None;
    }
    let mut n = 0i32;
    for &digit in v {
        if !digit.is_ascii_digit() {
            return None;
        }
        n = n
            .checked_mul(10)?
            .checked_add(i32::from(digit.wrapping_sub(b'0')))?;
    }
    Some(n)
}

fn append(old: &[u8], line: &[u8], out: &mut Output) -> Option<()> {
    let key = identity(line)?;
    let mut used = line.len().checked_add(1)?;
    let mut older = [&[][..]; 11];
    let mut last = true;
    let mut count = 0usize;
    for prior in old.rsplit(|&s| s == b'\n') {
        let Some(k) = identity(prior) else { continue };
        let replace = last && k == key;
        last = false;
        if replace {
            continue;
        }
        used = used.checked_add(prior.len())?.checked_add(1)?;
        if used > 2048 || count == older.len() {
            break;
        }
        *older.get_mut(count)? = prior;
        count = count.wrapping_add(1);
    }
    for row in older.iter().take(count).rev() {
        out.bytes(row)?;
        out.bytes(b"\n")?;
    }
    out.bytes(line)?;
    out.bytes(b"\n")
}

fn boot(id: &[u8]) -> Option<i32> {
    let mut n = 0;
    for ch in id.first_chunk::<4>()? {
        let value = match *ch {
            c @ b'0'..=b'9' => c.wrapping_sub(b'0'),
            c @ b'a'..=b'f' => c.wrapping_sub(b'a').wrapping_add(10),
            _ => return None,
        };
        n = (n << 4) | i32::from(value);
    }
    Some(n)
}

fn version(id: &[u8]) -> Option<i32> {
    let body = id.strip_prefix(b"danpung-")?.split(|&x| x == b'+').next()?;
    let mut parts = body.split(|&x| x == b'.');
    let read = |v: &[u8]| if v.len() <= 2 { decimal(v) } else { None };
    let major = read(parts.next()?)?;
    let minor = read(parts.next()?)?;
    let mut last = parts.next()?.split(|&x| x == b'-');
    let patch = read(last.next()?)?;
    let rev = read(last.next()?.strip_prefix(b"r")?)?;
    if last.next().is_some() || parts.next().is_some() {
        return None;
    }
    major
        .checked_mul(10_000)?
        .checked_add(minor.checked_mul(1_000)?)?
        .checked_add(patch.checked_mul(100)?)?
        .checked_add(rev)
}

pub(super) fn packet(op: i32, input: &[u8], out: &mut Output) -> Option<()> {
    match op {
        500 => {
            let [a, b] = Fields::read(input)?;
            append(a?.as_bytes(), b?.as_bytes(), out)
        }
        501 | 502 => {
            let [v] = Fields::read(input)?;
            let code = if op == 501 {
                boot(v?.as_bytes())
            } else {
                version(v?.as_bytes())
            };
            out.int(code.unwrap_or(-1))
        }
        _ => None,
    }
}

#[derive(Clone, Copy)]
struct Pending {
    rows: i32,
    seen: i32,
    since: i64,
    written: bool,
    active: bool,
    row: Row,
}

impl Pending {
    fn open(&mut self, mut row: Row, now: i64) {
        self.rows = self.rows.saturating_add(1).min(9999);
        row[1] = self.rows;
        self.since = now;
        self.active = true;
        self.written = false;
        self.row = row;
    }
}

// Header 6 words, then pending, latest attach, optional fallback snapshot,
// and two outgoing rows. 4 requests a snapshot from the caller and commits
// nothing until the adapter has read Android properties.
pub(super) fn tick(
    start: i32,
    transport: i32,
    flags: i32,
    data: &mut [i32],
    now: i64,
) -> Option<i64> {
    if !(0..8).contains(&flags) {
        return None;
    }
    let (header, rows) = data.split_first_chunk_mut::<6>()?;
    let (list, tail) = rows.as_chunks_mut::<SIZE>();
    let [row, sent, context, first, second] = list else {
        return None;
    };
    if !tail.is_empty() {
        return None;
    }
    let mut s = Pending {
        rows: header[0],
        seen: header[1],
        since: i64::from(header[2]) << 32 | i64::from(header[3] as u32),
        written: header[4] == 1,
        active: header[5] == 1,
        row: *row,
    };
    let mut result = 0i64;
    if flags & 1 != 0 {
        if s.active && s.row[23] < 0 && !s.written {
            let mut next = *sent;
            next[7] = s.row[7].saturating_add(1).clamp(0, 99);
            next[1] = s.row[1];
            s.row = next;
        } else {
            if s.active && s.row[23] >= 0 {
                result |= 1;
            }
            s.open(*sent, now);
        }
    }
    if start >= 0 && s.seen != start {
        s.seen = start;
        if transport == 1 {
            if !s.active || s.row[6] > start {
                if flags & 4 == 0 {
                    return Some(4);
                }
                s.open(*context, now);
            }
            s.row[23] = start;
        }
    }
    if s.active {
        if s.row[23] >= 0 {
            if flags & 2 == 0 || now.saturating_sub(i64::from(s.row[23])) >= 2000 {
                result |= 2;
                s.active = false;
            }
        } else if !s.written && now.saturating_sub(s.since) >= 12_000 {
            result |= 2;
            s.written = true;
        }
    }
    if result & 1 != 0 {
        *first = *row;
    }
    if result & 2 != 0 {
        *second = s.row;
    }
    *row = s.row;
    *header = [
        s.rows,
        s.seen,
        (s.since >> 32) as i32,
        s.since as i32,
        i32::from(s.written),
        i32::from(s.active),
    ];
    Some(result)
}

pub(super) fn attach(
    end: i32,
    first: i32,
    current: i32,
    data: &mut [i32],
    now: i64,
    age: i64,
) -> Option<i64> {
    let row: &mut Row = data.try_into().ok()?;
    row[0] = 1;
    row[7] = 0;
    if end >= 0 {
        let valid = (0..=60_000).contains(&age);
        row[6] = if valid {
            now.saturating_sub(age).clamp(0, i64::from(MAX)) as i32
        } else {
            -1
        };
        row[8] = if valid { age as i32 } else { -1 };
        row[9] = end;
        row[14] = first;
        row[15] = current;
    }
    Some(1)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn codes_are_strict() {
        assert_eq!(boot(b"0aff98"), Some(0xaff));
        assert_eq!(boot(b"FGaa"), None);
        assert_eq!(version(b"danpung-1.0.5-r1+abc"), Some(10501));
        assert_eq!(version(b"danpung-1.0.5-r123"), None);
        assert_eq!(version(b"danpung-1.0.5-1"), None);
        assert_eq!(identity(b"1 1 2 3"), None);
        let good = b"1 2 3 0 0 4 0 -1 -1 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0";
        assert_eq!(identity(good), Some([2, 3, 4]));
        let mut out = [0u8; 2048];
        let mut row = Output::new(&mut out);
        append(good, good, &mut row).unwrap();
        assert_eq!(row.slice().len(), good.len() + 1);
        assert_eq!(append(good, b"1 2 3 4\\n", &mut row), None);
    }
    #[test]
    fn late_start_replaces_timeout_not_another_boot() {
        let mut io = [-1; 131];
        io[..6].copy_from_slice(&[0, -1, 0, 0, 0, 0]);
        io[31] = 1;
        io[38] = 0;
        assert_eq!(tick(-1, 1, 1, &mut io, 100), Some(0));
        assert_eq!(tick(-1, 1, 0, &mut io, 12099), Some(0));
        assert_eq!(tick(-1, 1, 0, &mut io, 12100), Some(2));
        assert_eq!(tick(-1, 1, 0, &mut io, 15000), Some(0));
        assert_eq!(tick(15000, 1, 2, &mut io, 16999), Some(0));
        assert_eq!(tick(15000, 1, 2, &mut io, 17000), Some(2));
        assert_eq!(io[107], 1);
        let old = io;
        assert_eq!(tick(20000, 1, 2, &mut io, 21000), Some(4));
        assert_eq!(io, old);
        assert_eq!(tick(20000, 1, 6, &mut io, 22000), Some(2));
        assert_eq!(io[107], 2);
    }
}
