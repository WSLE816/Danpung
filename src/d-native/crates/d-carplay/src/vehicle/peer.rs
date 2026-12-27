// SPDX-License-Identifier: GPL-3.0-or-later
//! VehicleState accepts loopback and local peers. A pinned or established
//! AirPlay address restricts local traffic to those peers. The Android side
//! owns session locks and descriptors. No addresses are stored here.
const ANY: i32 = 1;
const MATCH: i32 = 2;
const LOCAL: i32 = 2;
const LOOPBACK: i32 = 1;

fn normalized(raw: &[u8]) -> Option<&[u8]> {
    match raw {
        [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 255, 255, v4 @ ..] if v4.len() == 4 => Some(v4),
        _ if matches!(raw.len(), 4 | 16) => Some(raw),
        _ => None,
    }
}

fn class(ip: &[u8]) -> i32 {
    match ip {
        [127, _, _, _] => LOOPBACK,
        [10, _, _, _] | [172, 16..=31, _, _] | [192, 168, _, _] | [169, 254, _, _] => LOCAL,
        [prefix @ .., 1] if prefix.len() == 15 && prefix.iter().all(|&b| b == 0) => LOOPBACK,
        [0xfe, 0x80..=0xff, ..] | [0xfc | 0xfd, ..] if ip.len() == 16 => LOCAL,
        _ => 0,
    }
}

fn compare(actual: &[u8], peer: &[u8]) -> i32 {
    if class(peer) == LOOPBACK || peer.iter().all(|&b| b == 0) {
        0
    } else if actual == peer {
        ANY | MATCH
    } else {
        ANY
    }
}

fn hex(byte: i32) -> Option<u8> {
    match byte {
        48..=57 => Some((byte as u8).wrapping_sub(b'0')),
        65..=70 | 97..=102 => Some(((byte as u8) | 32).wrapping_sub(b'a').wrapping_add(10)),
        _ => None,
    }
}

// Linux prints a native-endian word at a time in both tcp and tcp6.
// Parse only the fixed columns of an existing local AirPlay connection.
// Later columns are deliberately ignored and are never retained.
fn row(actual: &[u8], fields: &[i32], words: i32) -> Option<i32> {
    let mut cols = fields.split(|&ch| ch <= 32).filter(|s| !s.is_empty());
    cols.next()?;
    let local = cols.next()?;
    let remote = cols.next()?;
    if !matches!(cols.next()?, [48, 49]) {
        return None;
    }
    cols.next()?;
    let n = match words {
        1 => 8,
        4 => 32,
        _ => return None,
    };
    let (_, [58, a, b, c, d]) = local.split_at_checked(n)? else {
        return None;
    };
    if [hex(*a)?, hex(*b)?, hex(*c)?, hex(*d)?] != [1, 11, 5, 8] {
        return None;
    }
    let (addr, [58, ..]) = remote.split_at_checked(n)? else {
        return None;
    };
    let mut octets = [0u8; 16];
    for (word, target) in addr
        .as_chunks::<8>()
        .0
        .iter()
        .zip(octets.as_chunks_mut::<4>().0.iter_mut())
    {
        let value = word.iter().try_fold(0u32, |value, &digit| {
            Some((value << 4) | u32::from(hex(digit)?))
        })?;
        *target = value.to_ne_bytes();
    }
    Some(compare(actual, normalized(octets.get(..n / 2)?)?))
}

fn address<'a>(source: &[i32], len: i32, storage: &'a mut [u8; 16]) -> Option<&'a [u8]> {
    if !matches!(len, 4 | 16) {
        return None;
    }
    for (out, &input) in storage.iter_mut().zip(source.get(..len as usize)?) {
        *out = u8::try_from(input).ok()?;
    }
    normalized(storage.get(..len as usize)?)
}

pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, data: &[i32]) -> Option<i32> {
    if op == 34 {
        return Some(i32::from(
            a == LOOPBACK || (a == LOCAL && matches!(b, 0 | 3)),
        ));
    }
    let mut first = [0u8; 16];
    let actual = address(data, a, &mut first)?;
    if op == 30 {
        return Some(class(actual));
    }
    let next = data.get(16..)?;
    if op == 33 {
        return Some(row(actual, next.get(..b as usize)?, c).unwrap_or(0));
    }
    let mut second = [0u8; 16];
    let peer = address(next, b, &mut second)?;
    match op {
        31 => Some(i32::from(actual == peer)),
        32 => Some(compare(actual, peer)),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn address_families_and_pinned_match() {
        for (ip, expected) in [
            ([172, 15, 255, 255], 0),
            ([172, 16, 0, 1], LOCAL),
            ([172, 31, 255, 254], LOCAL),
            ([172, 32, 0, 1], 0),
            ([127, 0, 0, 2], LOOPBACK),
            ([169, 254, 5, 6], LOCAL),
        ] {
            let mut words = [0; 32];
            words[..4].copy_from_slice(&ip);
            words[26..28].fill(255);
            words[28..].copy_from_slice(&ip);
            assert_eq!(decide(30, 4, 0, 0, &words), Some(expected));
            assert_eq!(decide(31, 4, 16, 0, &words), Some(1));
        }
        for (facts, allowed) in [(0, 1), (1, 0), (3, 1), (-1, 0), (2, 0)] {
            assert_eq!(decide(34, LOCAL, facts, 0, &[]), Some(allowed));
        }
    }

    #[test]
    fn proc_words_are_not_reversed_as_one_ipv6_integer() {
        if cfg!(target_endian = "little") {
            let bytes = b"0: 00000000000000000000000000000000:1b58 0000000000000000FFFF0000012BA8C0:1111 01 0";
            let line = bytes.map(i32::from);
            assert_eq!(row(&[192, 168, 43, 1], &line, 4), Some(3));
            assert_eq!(row(&[192, 168, 43, 2], &line, 4), Some(1));
            for n in 0..line.len() {
                assert_eq!(row(&[192, 168, 43, 1], &line[..n], 4), None);
            }
            assert_eq!(row(&[192, 168, 43, 1], &line, 1), None);
        }
    }
}
