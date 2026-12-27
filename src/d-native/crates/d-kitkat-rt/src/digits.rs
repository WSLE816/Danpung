// SPDX-License-Identifier: GPL-3.0-or-later
//! Decimal numbers from short Android property strings. Each word is one
//! UTF-16 code unit. Reject missing digits, non-ASCII lookalikes and overflow.
pub fn unsigned(text: &[i32]) -> Option<i64> {
    if text.is_empty() || text.len() > 19 {
        return None;
    }
    let mut n = 0i64;
    for &ch in text {
        let d = ch.wrapping_sub(48);
        if !(0..=9).contains(&d) || n > i64::MAX / 10 || n == i64::MAX / 10 && d > 7 {
            return None;
        }
        n = n.wrapping_mul(10).wrapping_add(i64::from(d));
    }
    Some(n)
}

pub fn signed(text: &[i32]) -> Option<i64> {
    match text {
        [45, rest @ ..] => unsigned(rest).map(i64::wrapping_neg),
        [43, rest @ ..] => unsigned(rest),
        _ => unsigned(text),
    }
}

pub fn integer(text: &[i32]) -> Option<i32> {
    signed(text)?.try_into().ok()
}

pub fn canonical(text: &[i32]) -> Option<i32> {
    if matches!(text, [43, ..] | [45, 48, ..] | [48, _, ..]) {
        return None;
    }
    integer(text)
}

pub fn hex16(text: &[i32]) -> Option<i64> {
    if text.len() != 16 {
        return None;
    }
    let mut number = 0i64;
    for &ch in text {
        let d = match ch {
            48..=57 => ch.wrapping_sub(48),
            97..=102 => ch.wrapping_sub(87),
            _ => return None,
        };
        number = (number << 4) | i64::from(d);
    }
    Some(number)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bounded_decimal_never_truncates() {
        let parse = |s: &str| unsigned(&s.bytes().map(i32::from).collect::<std::vec::Vec<_>>());
        assert_eq!(parse("9223372036854775807"), Some(i64::MAX));
        for text in [
            "",
            "-1",
            "9223372036854775808",
            "00000000000000000000",
            "1a",
        ] {
            assert_eq!(parse(text), None);
        }
        assert_eq!(unsigned(&[0xFF11]), None);
        assert_eq!(integer(&[48, 49]), Some(1));
        assert_eq!(canonical(&[48, 49]), None);
        assert_eq!(canonical(&[45, 48]), None);
        assert_eq!(canonical(&[45, 49]), Some(-1));
    }
}
