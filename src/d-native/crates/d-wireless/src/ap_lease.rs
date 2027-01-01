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

// The provider and all four consumers agree on a single admission policy.
// Passphrases stay in Dalvik. Only length, printable-ASCII observations and
// local equality results are supplied, never passphrase bytes or a digest.
pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64, y: i64) -> i32 {
    let now = i64::from(b) << 32 | i64::from(a as u32);
    i32::from(match op {
        550 => (8..=63).contains(&a) && b == 1,
        551 => (1..=32).contains(&a) && b == 1 && c == 2 && d == 0,
        552 => a == 0 && b == 0x4c475731 && c == 1,
        // Other valid provider states have no lease body. Invalid responses
        // are distinct from a well-formed report without a network.
        553 => return match a {
            0 if x > 0 && y > 0 => 1,
            1..=10 => 0,
            _ => -1,
        },
        // The authenticated decoder already checked the lease lifetime.
        // Freshness is a half-open time test, independent of discovery TTL.
        554 => (x..y).contains(&now),
        555 => a == 7 && lifetime(x, y),
        556 => a == 0x7ff,
        557 => a == 0x1f,
        558 => a == 1 && b == 1 && c == 0,
        // No predecessor / continuous renewal / retired grant. Only the
        // second case can reuse an in-flight message on the new lease.
        559 => return match a {
            0 | 2 => 0,
            15 => 1,
            _ => 2,
        },
        _ => return -1,
    })
}

// Input is the stamped lifetime only. The response carries the
// bounded Java modified-UTF lengths. Never copy the string payload into JNI.
pub(super) fn header(status: i32, data: &mut [i32], epoch: i64, generation: i64) -> Option<i64> {
    let [ih, il, eh, el, _] = data else { return None; };
    match decide(553,status,0,0,0,epoch,generation) {
        0 => return Some(0),
        1 => {}
        _ => return None,
    }
    let join = |hi: i32, lo: i32| i64::from(hi) << 32 | i64::from(lo as u32);
    if !lifetime(join(*ih,*il), join(*eh,*el)) { return None; }
    data.copy_from_slice(&[45,96,64,17,15]);
    Some(1)
}

pub(super) fn discovery(data: &mut [i32], now: i64) -> Option<i64> {
    let (out, text) = data.split_first_chunk_mut::<7>()?;
    *out = announce(text, now)?;
    Some(1)
}

fn announce(text: &[i32], now: i64) -> Option<[i32; 7]> {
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
    Some([
        (epoch >> 32) as i32,
        epoch as i32,
        (generation >> 32) as i32,
        generation as i32,
        (until >> 32) as i32,
        until as i32,
        code as i32,
    ])
}

// Only the four numeric stamps of the observed Java lease enter here. The
// observation and property refer to one instant. The caller retains the grant
// object and rechecks its identity and ACC generation across every IPC.
const ANNOUNCED: i32 = 1;
const FETCHABLE: i32 = 2;
const CURRENT: i32 = 4;
const REUSABLE: i32 = 8;

pub(super) fn observe(data: &mut [i32], now: i64, issued: i64, expires: i64) -> Option<i64> {
    let (previous, text) = data.split_first_chunk::<4>()?;
    let key = *previous;
    let fields = announce(text, now)?;
    let [epoch_hi, epoch_lo, gen_hi, gen_lo, hi, lo, status] = fields;
    let (reply, _) = data.split_first_chunk_mut::<12>()?;
    let [plan, rest @ ..] = reply;
    let (rest, routes) = rest.split_first_chunk_mut::<7>()?;
    *rest = fields;
    let end = (i64::from(hi) << 32) | i64::from(lo as u32);
    *plan = if end < 0 {
        0
    } else if end == 0 {
        ANNOUNCED
    } else {
        let mut result = ANNOUNCED | FETCHABLE;
        if key == [epoch_hi, epoch_lo, gen_hi, gen_lo] && (issued..expires).contains(&now) {
            // An unexpired local lease still authorizes the current object.
            // Reusing it in the worker also requires an identical expiry.
            result |= CURRENT;
            if end == expires {
                result |= REUSABLE;
            }
        }
        result
    };
    let (routes, _) = routes.split_first_chunk_mut::<4>()?;
    *routes = super::wireless_ap::routes(status, *plan & ANNOUNCED != 0, *plan & CURRENT != 0);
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

pub(super) fn bssid(input: &[i32]) -> bool {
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

fn address(input: &[i32]) -> Option<u32> {
    let mut address = 0u32;
    let mut parts = input.split(|&c| c == 46);
    for _ in 0..4 {
        let part = parts.next()?;
        if part.len() > 3 {
            return None;
        }
        let Some(octet @ 0..=255) = decimal(part) else {
            return None;
        };
        address = (address << 8) | octet as u32;
    }
    if parts.next().is_some()
        || matches!(address >> 24, 0 | 127 | 224..=255)
        || address >> 16 == 0xa9fe
    {
        return None;
    }
    Some(address)
}

pub(super) fn ip(input: &[i32], prefix: Option<i32>) -> bool {
    let Some(address) = address(input) else {
        return false;
    };
    let Some(prefix) = prefix else { return true };
    if !(1..=30).contains(&prefix) {
        return false;
    }
    let mask = u32::MAX >> (prefix as u32 & 31);
    let host = address & mask;
    host != 0 && host != mask
}

fn ipv4(input: &[i32], prefix: i32) -> bool {
    ip(input, Some(prefix))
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
    fn modified_utf_limits_are_granted_only_for_live_announcements() {
        let mut sample = [0,-1,1,2999,0];
        assert_eq!(header(0,&mut sample,1,1),Some(1));
        assert_eq!(sample,[45,96,64,17,15]);
        assert_eq!(header(0,&mut [0,-1,1,3000,0],1,1),None);
        assert_eq!(header(0,&mut sample,1,0),None);
        assert_eq!(header(6,&mut [0;5],0,0),Some(0));
        assert_eq!(header(6,&mut [0;4],0,0),None);
    }

    #[test]
    fn only_uninterrupted_grants_can_renew() {
        for flags in 0..16 {
            let kind = decide(559, flags, 0, 0, 0, 0, 0);
            assert_eq!(kind == 1, flags == 15);
            assert_eq!(kind == 0, matches!(flags, 0 | 2));
        }
        for code in -1..=11 {
            let state = match code { 0 => 1, 1..=10 => 0, _ => -1 };
            assert_eq!(decide(553,code,0,0,0,1,1),state);
        }
        assert_eq!(decide(553,0,0,0,0,0,1),-1);
    }

    #[test]
    fn lifetime_and_transport_are_both_required() {
        for issued in [0i64, (1 << 32) - 9, i64::MAX - 3000] {
            for delta in [-1, 0, 1, 2999, 3000] {
                let now = issued + delta;
                assert_eq!(
                    decide(
                        554,
                        now as i32,
                        (now >> 32) as i32,
                        0,
                        0,
                        issued,
                        issued + 3000
                    ),
                    i32::from((0..3000).contains(&delta))
                );
            }
        }
        assert_eq!(decide(555, 7, 0, 0, 0, 0, 3001), 0);
        assert_eq!(decide(555, 7, 0, 0, 0, 0, 3000), 1);
        assert_eq!(decide(556, 0x7ff, 0, 0, 0, 0, 0), 1);
        for i in 0..11 {
            assert_eq!(decide(556, 0x7ff ^ (1 << i), 0, 0, 0, 0, 0), 0);
        }
        for (len, want) in [(0, 0), (7, 0), (8, 1), (63, 1), (64, 0)] {
            assert_eq!(decide(550, len, 1, 0, 0, 0, 0), want);
            assert_eq!(decide(550, len, 0, 0, 0, 0, 0), 0);
        }
        for (len, want) in [(0, 0), (1, 1), (32, 1), (33, 0)] {
            assert_eq!(decide(551, len, 1, 2, 0, 0, 0), want);
            assert_eq!(decide(551, len, 0, 2, 0, 0, 0), 0);
        }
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
    fn one_observation_distinguishes_expiry_change_from_loss_of_ownership() {
        fn result(property: &str, key: [i32; 4], now: i64, start: i64, end: i64) -> Option<i32> {
            let mut data = key.to_vec();
            data.extend(units(property));
            observe(&mut data, now, start, end)?;
            data.first().copied()
        }
        let key = [1, -1, 0, 1];
        let msg = "1;0;8589934591;1;3999";
        let both = ANNOUNCED | FETCHABLE;
        assert_eq!(result(msg, key, 1000, 1000, 3999), Some(both | CURRENT | REUSABLE));
        assert_eq!(result(msg, key, 1000, 1000, 4000), Some(both | CURRENT));
        for (start, end) in [(1001, 3999), (999, 1000), (0, 0)] {
            assert_eq!(result(msg, key, 1000, start, end), Some(both));
        }
        for other in [[0, -1, 0, 1], [1, 0, 0, 1], [1, -1, 1, 1], [1, -1, 0, 2]] {
            assert_eq!(result(msg, other, 1000, 999, 3999), Some(both));
        }
        assert_eq!(result(msg, key, 998, 990, 3999), Some(0));
        assert_eq!(result(msg, key, 3999, 999, 3999), Some(0));
        assert_eq!(result("1;8;8589934591;1;0", key, 1000, 999, 3999), Some(ANNOUNCED));
        assert_eq!(result("1;00;8589934591;1;3999", key, 1000, 999, 3999), Some(0));
        assert_eq!(result("1;x;8589934591;1;3999", key, 1000, 999, 3999), None);
        for size in 0..8 {
            assert_eq!(observe(&mut std::vec![0; size], 0, 1, 1), None);
        }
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
