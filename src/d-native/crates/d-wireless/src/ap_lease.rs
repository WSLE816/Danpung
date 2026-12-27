// SPDX-License-Identifier: GPL-3.0-or-later
//! Provider v1. Only the discovery property and non-secret endpoint fields
//! enter this module. The peer UID and credentials stay on the Android side.

fn decimal(input: &[i32]) -> Option<i64> {
    if input.is_empty() || input.len() > 19 {
        return None;
    }
    input.iter().try_fold(0i64, |v, &ch| {
        if !(48..=57).contains(&ch) {
            return None;
        }
        v.checked_mul(10)?
            .checked_add(i64::from(ch.wrapping_sub(48)))
    })
}

pub(super) fn lifetime(issued: i64, expires: i64) -> bool {
    issued >= 0 && expires > issued && expires.saturating_sub(issued) <= 3000
}

pub(super) fn discovery(data: &mut [i32], now: i64) -> Option<i64> {
    let (out, text) = data.split_first_chunk_mut::<7>()?;
    if text.len() > 91 {
        return None;
    }
    let mut fields = text.split(|&c| c == 59);
    if fields.next()? != [49] {
        return None;
    }
    let status = fields.next()?;
    let code = decimal(status)?;
    let epoch = decimal(fields.next()?)?;
    let generation = decimal(fields.next()?)?;
    let time = fields.next()?;
    if fields.next().is_some() || code > 10 || status.len() > 2 || epoch == 0 {
        return None;
    }
    // Even a non-canonical status can be observed, but is never a grant.
    let until = if generation == 0 || status.len() != 1 {
        -1
    } else {
        match code {
            0 => decimal(time).filter(|&t| lifetime(now, t)).unwrap_or(-1),
            6 | 8 if time == [48] => 0,
            _ => -1,
        }
    };
    *out = [
        (epoch >> 32) as i32,
        epoch as i32,
        (generation >> 32) as i32,
        generation as i32,
        (until >> 32) as i32,
        until as i32,
        code as i32,
    ];
    Some(1)
}

fn iface(input: &[i32]) -> bool {
    let mut name = [0u8; 15];
    let Some(bytes) = name.get_mut(..input.len()) else {
        return false;
    };
    for (output, &unit) in bytes.iter_mut().zip(input) {
        let Ok(value) = u8::try_from(unit) else {
            return false;
        };
        *output = value;
    }
    d_common::wireless_iface(bytes)
}

fn bssid(input: &[i32]) -> bool {
    if input.len() != 17 {
        return false;
    }
    let mut nonzero = false;
    for (i, &c) in input.iter().enumerate() {
        if i % 3 == 2 {
            if c != 58 {
                return false;
            }
        } else {
            let value = match c {
                48..=57 => c.wrapping_sub(48),
                65..=70 => c.wrapping_sub(55),
                97..=102 => c.wrapping_sub(87),
                _ => return false,
            };
            if i == 1 && value & 1 != 0 {
                return false;
            }
            nonzero |= value != 0;
        }
    }
    nonzero
}

fn ipv4(input: &[i32], prefix: i32) -> bool {
    if !(1..=30).contains(&prefix) {
        return false;
    }
    let mut address = 0u32;
    let mut parts = input.split(|&c| c == 46);
    for _ in 0..4 {
        let Some(part) = parts.next() else {
            return false;
        };
        if part.len() > 3 {
            return false;
        }
        let Some(octet @ 0..=255) = decimal(part) else {
            return false;
        };
        address = (address << 8) | octet as u32;
    }
    if parts.next().is_some()
        || matches!(address >> 24, 0 | 127 | 224..=255)
        || address >> 16 == 0xa9fe
    {
        return false;
    }
    let mask = u32::MAX >> (prefix as u32 & 31);
    let host = address & mask;
    host != 0 && host != mask
}

pub(super) fn endpoint(
    input: &[i32],
    name_len: i32,
    mac_len: i32,
    prefix: i32,
    mhz: i64,
    channel: i64,
) -> bool {
    let expected = match channel {
        1..=13 => 2407i64.wrapping_add(channel.wrapping_mul(5)),
        14 => 2484,
        36..=177 => 5000i64.wrapping_add(channel.wrapping_mul(5)),
        _ => return false,
    };
    if expected != mhz || mac_len != 17 {
        return false;
    }
    let Some((name, tail)) = input.split_at_checked(name_len as usize) else {
        return false;
    };
    let Some((mac, ip)) = tail.split_at_checked(mac_len as usize) else {
        return false;
    };
    iface(name) && bssid(mac) && ipv4(ip, prefix)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{vec, vec::Vec};

    fn units(s: &str) -> Vec<i32> {
        s.encode_utf16().map(i32::from).collect()
    }

    #[test]
    fn exact_ap_interface_and_host() {
        for (name, ok) in [
            ("tether", true),
            ("tether0", false),
            ("tether+", false),
            ("Tether", false),
            ("rndis0", false),
            ("wlan1", true),
            ("dl3ap0", true),
        ] {
            let mut data = units(name);
            data.extend(units("02:ab:CD:03:04:05010.000.001.003"));
            assert_eq!(endpoint(&data, name.len() as i32, 17, 24, 5180, 36), ok);
            assert!(!endpoint(&data, name.len() as i32, 17, 30, 5180, 36));
        }
        assert!(!bssid(&units("01:22:33:44:55:66")));
        assert!(!bssid(&units("00:00:00:00:00:00")));
        assert!(!ipv4(&units("169.254.0.1"), 24));
    }

    #[test]
    fn pending_is_not_ready_and_generation_is_not_a_clock() {
        for (prop, until) in [
            ("1;0;4294967296;1;4000", 4000),
            ("1;0;4294967296;1;4001", -1),
            ("1;00;4294967296;1;1001", -1),
            ("1;6;4294967296;1;0", 0),
            ("1;8;4294967296;0;0", -1),
        ] {
            let mut data = vec![0; 7];
            data.extend(units(prop));
            assert_eq!(discovery(&mut data, 1000), Some(1));
            assert_eq!(data[0], 1);
            assert_eq!(data[5], until);
        }
        assert_eq!(decimal(&units("9223372036854775808")), None);
        assert!(lifetime(i64::MAX - 1, i64::MAX));
    }
}
