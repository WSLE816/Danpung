// SPDX-License-Identifier: GPL-3.0-or-later
//! iAP2 CarPlayStartSession (0x4301). Construct the nested TLVs into one
//! bounded buffer. Reserve a blank field for the WLAN key. Android inserts
//! its private bytes directly in the final array after native validation.
//! Derived from the StartSession implementation credited to LIVI in the bridge.

use super::wire::{Fields, Output};

fn digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|v| v.is_ascii_digit())
}

fn hex_groups(s: &str, separator: u8, lengths: &[usize]) -> bool {
    let mut groups = s.as_bytes().split(|&b| b == separator);
    lengths.iter().all(|&n| {
        groups
            .next()
            .is_some_and(|v| v.len() == n && v.iter().all(u8::is_ascii_hexdigit))
    }) && groups.next().is_none()
}

fn ids(device: &str, pairing: &str, version: &str) -> bool {
    hex_groups(device, b':', &[2; 6])
        && hex_groups(pairing, b'-', &[8, 4, 4, 4, 12])
        && version.len() <= 31
        && version
            .as_bytes()
            .split(|&b| b == b'.')
            .all(|v| !v.is_empty() && v.iter().all(u8::is_ascii_digit))
}

fn identity(data: &[u8], out: &mut Output) -> Option<()> {
    if data.len() > 320 {
        return None;
    }
    let mut item = [None; 3];
    let mut ended = false;
    for line in data.split(|&b| b == 10) {
        if line.is_empty() {
            ended = true;
            continue;
        }
        if ended {
            return None;
        }
        let (slot, v) = if let Some(v) = line.strip_prefix(b"deviceID=") {
            (&mut item[0], v)
        } else if let Some(v) = line.strip_prefix(b"pi=") {
            (&mut item[1], v)
        } else {
            (&mut item[2], line.strip_prefix(b"sourceVersion=")?)
        };
        if slot.replace(core::str::from_utf8(v).ok()?).is_some() {
            return None;
        }
    }
    for v in item {
        out.field(Some(v?))?;
    }
    Some(())
}

fn tlv(out: &mut Output, tag: u16, write: impl FnOnce(&mut Output) -> Option<()>) -> Option<()> {
    let start = out.slice().len();
    out.bytes(&[0, 0])?;
    out.bytes(&tag.to_be_bytes())?;
    write(out)?;
    out.set16(start, out.slice().len().checked_sub(start)?)
}

fn string(out: &mut Output, value: &str, max: usize) -> Option<()> {
    if value.is_empty() || value.len() > max || value.as_bytes().contains(&0) {
        return None;
    }
    out.bytes(value.as_bytes())?;
    out.bytes(&[0])
}

fn encode(key: i32, channel: i32, port: i32, data: &[u8], out: &mut Output) -> Option<[u8; 2]> {
    // key bits 0..7 bytes, 8..15 UTF-16 units, 16 hex, 17 built-in, 18 theme.
    let n = (key & 255) as usize;
    let units = (key >> 8) & 255;
    if !(8..=64).contains(&n)
        || !(8..=64).contains(&units)
        || units as usize > n
        || (units == 64 && key & (1 << 16) == 0)
        || key & !0x7ffff != 0
        || !(1..=65535).contains(&port)
    {
        return None;
    }
    let ch = u8::try_from(channel).ok()?;
    let mut parts = Fields::new(data);
    let ssid = parts.take()??;
    let device = parts.take()??;
    let pairing = parts.take()??;
    let version = parts.take()??;
    if !ids(device, pairing, version) || parts.empty() {
        return None;
    }
    let mut v4 = 0u8;
    let mut v6 = 0u8;
    // The first word is not part of the frame. It indexes the reserved bytes
    // in the array starting with @@, so it is consumed on the Java side.
    out.bytes(&[0, 0, b'@', b'@', 0, 0, 0x43, 1])?;
    tlv(out, 1, |out| {
        tlv(out, 0, |o| string(o, ssid, 32))?;
        tlv(out, 1, |o| {
            o.set16(0, o.slice().len().checked_sub(2)?)?;
            o.bytes([0; 65].get(..=n)?)
        })?;
        // A built-in AP advertises automatic channel zero explicitly.
        if ch != 0 || key & (1 << 17) != 0 {
            tlv(out, 2, |o| o.bytes(&[ch]))?;
        }
        tlv(out, 3, |o| {
            for _ in 0..4 {
                if parts.empty() {
                    break;
                }
                let value = parts.take()??;
                if !value
                    .bytes()
                    .all(|b| b.is_ascii_hexdigit() || matches!(b, b'.' | b':'))
                {
                    return None;
                }
                string(o, value, 45)?;
                let count = if value.contains(':') { &mut v6 } else { &mut v4 };
                *count = count.checked_add(1)?;
            }
            parts.empty().then_some(())
        })
    })?;
    tlv(out, 2, |o| o.int(port))?;
    tlv(out, 3, |o| string(o, device, 17))?;
    tlv(out, 4, |o| string(o, pairing, 36))?;
    tlv(out, 5, |o| string(o, version, 31))?;
    tlv(out, 6, |o| string(o, "19.0", 8))?;
    if key & (1 << 18) != 0 {
        tlv(out, 7, |o| {
            tlv(o, 0, |field| string(field, "44C9FA31EC", 10))?;
            tlv(o, 1, |field| field.int(985))
        })?;
    }
    let len = out.slice().len().checked_sub(2)?;
    if len > 512 {
        return None;
    }
    out.set16(4, len)?;
    Some([v4, v6])
}

fn private_v4(s: &str) -> bool {
    let mut addr = [0u8; 4];
    let mut parts = s.as_bytes().split(|&b| b == b'.');
    for octet in &mut addr {
        let Some(part) = parts.next() else {
            return false;
        };
        if part.is_empty()
            || part.len() > 3
            || part.len() > 1 && part.first() == Some(&b'0')
            || !part.iter().all(u8::is_ascii_digit)
        {
            return false;
        }
        let Some(value) = core::str::from_utf8(part)
            .ok()
            .and_then(|s| s.parse::<u8>().ok())
        else {
            return false;
        };
        *octet = value;
    }
    parts.next().is_none() && matches!(addr, [10, ..] | [172, 16..=31, ..] | [192, 168, ..])
}

fn select(data: &[u8], out: &mut Output) -> Option<()> {
    let mut fields = Fields::new(data);
    let mut addresses = [None; 4];
    let mut ipv6 = false;
    while !fields.empty() {
        let Some(raw) = fields.take()? else { continue };
        let s = raw.get(
            ..raw
                .as_bytes()
                .iter()
                .position(|&b| b == b'%')
                .unwrap_or(raw.len()),
        )?;
        // The input is InetAddress.getHostAddress(), never an arbitrary name.
        if let Some(prefix) = s
            .as_bytes()
            .split(|&b| b == b':')
            .next()
            .filter(|p| p.len() == 4 && s.as_bytes().contains(&b':'))
        {
            let group = u16::from_str_radix(core::str::from_utf8(prefix).ok()?, 16).ok()?;
            if group & 0xffc0 != 0xfe80 {
                continue;
            }
            if !ipv6 {
                addresses.fill(None);
                ipv6 = true;
            }
        } else if ipv6 || !private_v4(s) {
            continue;
        }
        if !addresses.contains(&Some(s)) {
            if let Some(slot) = addresses.iter_mut().find(|v| v.is_none()) {
                *slot = Some(s);
            }
        }
    }
    for v in addresses.into_iter().flatten() {
        out.field(Some(v))?;
    }
    Some(())
}

// Diagnostic correlation uses only the header, file times and the public
// tail. Do not pass the network value (first parameter) back over JNI.
// The Android adapter never supplies credential text here. Only the
// external lease allows unknown/invalid channels to be omitted altogether.
// Built-in automatic channel 0 must still emit the channel field.
pub(super) fn radio(bits: i32, channel: i32, frequency: i32) -> i32 {
    if bits & !7 != 0 { return -1; }
    if bits & 2 == 0 { return 25; }
    if bits & 4 == 0 { return 26; }
    let lease = bits & 1 != 0;
    let ch = match (u8::try_from(channel), lease) {
        (Ok(ch), _) => i32::from(ch),
        (Err(_), true) => 0,
        (Err(_), false) => return 27,
    };
    let checked = if lease && frequency > 0 && ch > 0 {
        if super::provider::frequency(ch) == frequency { 2 } else { 1 }
    } else {
        0
    };
    256 | (checked << 9) | ch
}

pub(super) fn identity_offset(n: i32, prefix: i32, message: i32, tag: i32, initial: i64, at: i64) -> i32 {
    let next = 6i32.saturating_add(message & 65535);
    if (10..=512).contains(&n) && prefix == (0x4040_0000 | n)
        && message >> 16 == 0x4301 && tag == 1 && (10..n).contains(&next)
        && at > 0 && at != initial {
        next
    } else {
        -1
    }
}

fn tail(data: &[u8], out: &mut Output) -> Option<()> {
    let mut fields = data;
    let mut ids = [None; 3];
    while !fields.is_empty() {
        let [hi, lo, a, b] = *fields.first_chunk::<4>()?;
        let n = usize::from(u16::from_be_bytes([hi, lo]));
        if n < 4 {
            return None;
        }
        let (raw, rest) = fields.split_at_checked(n)?;
        fields = rest;
        let tag = u16::from_be_bytes([a, b]);
        if (3..=5).contains(&tag) {
            let slot = ids.get_mut(usize::from(tag).checked_sub(3)?)?;
            let v = raw.get(4..)?.strip_suffix(&[0])?;
            if v.is_empty() || slot.replace(core::str::from_utf8(v).ok()?).is_some() {
                return None;
            }
        }
    }
    for v in ids {
        out.field(Some(v?))?;
    }
    Some(())
}

pub(super) fn packet(op: i32, a: i32, b: i32, c: i32, data: &[u8], out: &mut Output) -> Option<()> {
    match op {
        // Android consumes these counts separately. They are outside the
        // advertised frame and never reach the accessory transport.
        446 => {
            let counts = encode(a, b, c, data, out)?;
            out.bytes(&counts)
        }
        441 => identity(data, out),
        442 => out.int(i32::from(
            Fields::read::<1>(data)?[0].is_some_and(private_v4),
        )),
        443 => select(data, out),
        444 => tail(data, out),
        445 => {
            let [override_value] = Fields::read(data)?;
            let selected = if let Some(v) = override_value.filter(|s| !s.is_empty()) {
                if !digits(v.strip_prefix('+').or(v.strip_prefix('-')).unwrap_or(v)) {
                    return None;
                }
                v.parse::<i32>().ok()?
            } else if a == 2 {
                b
            } else {
                c
            };
            out.int(u8::try_from(selected).map_or(-1, i32::from))
        }
        _ => None,
    }
}

pub(super) fn source(flags: i32, mode: i32, data: &mut [i32]) -> Option<i64> {
    let [choice, sampled_mode, vendor, ..] = data else { return None; };
    if flags & !63 != 0 { return None; }
    *choice = credentials(flags,mode);
    *sampled_mode = if (0..=2).contains(&mode) { mode } else { -1 };
    *vendor = if flags & 8 != 0 { i32::from(flags & 16 != 0) } else { -1 };
    Some(if *choice == 3 && flags & 32 == 0 { 0 } else { i64::from(*choice) })
}

pub(super) fn credentials(flags: i32, mode: i32) -> i32 {
    // override, factory pair, explicit mode, vendor field, vendor set, connectivity pair
    if flags & 1 != 0 {
        1
    } else if flags & 2 != 0 {
        2
    } else if if flags & 12 != 0 {
        (flags & 8 == 0 || flags & 16 != 0) && mode == 2
    } else {
        flags & 32 != 0
    } {
        3
    } else {
        1
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn start_session_channel_and_address_failures_are_independent() {
        for invalid in [i32::MIN, -1, 256, i32::MAX] {
            assert_eq!(radio(7, invalid, 5180), 256);
            assert_eq!(radio(6, invalid, 5180), 27);
        }
        assert_eq!(radio(7, 36, 5180), 256 | 36 | (2 << 9));
        assert_eq!(radio(7, 36, 2412), 256 | 36 | (1 << 9));
        assert_eq!(radio(6, 0, 0), 256);
        for flags in [0, 1, 4, 5] { assert_eq!(radio(flags, 36, 5180), 25); }
        for flags in [2, 3] { assert_eq!(radio(flags, 36, 5180), 26); }
    }
    const PAIR: &str = "00000000-0000-0000-0000-000000000000";
    #[test]
    fn identity_match_is_scoped_to_the_declared_public_tail() {
        for n in [10, 11, 82, 256, 512, 513] {
            for size in [0, 3, 4, 100, 506, 65535] {
                let offset = identity_offset(n,0x4040_0000 | n,0x4301_0000 | size,1,100,101);
                let ok = n <= 512 && size >= 4 && size + 6 < n;
                assert_eq!(offset,if ok {size + 6} else {-1});
            }
        }
        assert_eq!(identity_offset(200,0x404000c8,0x43010010,1,9,9), -1);
        assert_eq!(identity_offset(200,0x404000c8,0x43010010,1,9,0), -1);
    }
    #[test]
    fn empty_key_hole_before_android_copy() {
        let mut request = [0; 140];
        let mut row = Output::new(&mut request);
        for s in ["테스트", "00:00:00:00:00:00", PAIR, "1.2.3", "fe80::1"] {
            row.field(Some(s)).unwrap();
        }
        for flags in 0..4 {
            let mut result = [0; 514];
            let mut output = Output::new(&mut result);
            let flags_in = (flags << 17) | 0x0808;
            assert_eq!(encode(flags_in, 0, 7000, row.slice(), &mut output), Some([0,1]));
            let mut scratch = [0; 516];
            let mut with_counts = Output::new(&mut scratch);
            packet(446, flags_in, 0, 7000, row.slice(), &mut with_counts).unwrap();
            assert_eq!(&with_counts.slice()[..output.slice().len()], output.slice());
            assert!(with_counts.slice().ends_with(&[0,1]));
            let [at, n] = *output.slice().first_chunk().unwrap();
            let wire = &output.slice()[2..];
            let offset = u16::from_be_bytes([at, n]) as usize;
            assert_eq!(&wire[offset..offset + 9], &[0; 9]);
            assert_eq!(wire.len(), u16::from_be_bytes([wire[2], wire[3]]) as usize);
            assert_eq!(
                wire.windows(5).any(|w| w == [0, 5, 0, 2, 0]),
                flags & 1 != 0
            );
            assert_eq!(wire.windows(10).any(|w| w == b"44C9FA31EC"), flags & 2 != 0);
        }
    }
}

// 908. Once the theme query returns, only the same selection may
// start a hotspot or clear the session. A held runnable may have been
// re-authorized for its new queue token immediately before this call.
// Low bits: suppress this send, retire the bridge, prepare the AP.
// Bits 3..5 report the end reason, the high bytes carry the repost delay.
pub(super) fn offer(facts: i32, proof: i32, age: i64) -> i32 {
    if !(0..32).contains(&facts) || (proof != 13 && !(proof == 5 && facts & 1 != 0)) {
        return -1;
    }
    match attach(444, facts, 0, 0, 0, age) {
        1 => (super::cp_session::signals::decide(826,0,0,0,0,0,0) << 8)
            | (4 << 3) | if facts & 1 == 0 { 4 } else { 0 },
        2 => 1 | (facts & 2) | (3 << 3),
        _ => attach(446, (facts & 1) << 2 | facts & 8, 0, 0, 0, 0) << 3,
    }
}

// Before the receiver exists, only an explicit "full" split preference can
// arm a wide reply. A measured receiver always supersedes this hint.
// Keep attachment dispatch out of the main JNI switch on ARMv7.
#[inline(never)]
pub(super) fn attach(op: i32, a: i32, b: i32, c: i32, d: i32, x: i64) -> i32 {
    match op {
        441 => {
            let why = match (a, b, c, d) {
                (_, v, _, _) if v != 0 => 1,
                (0, _, _, _) => 2,
                (w, _, _, _) if w != 1920 => 3,
                (_, _, 1, 1) => 5,
                (_, _, 0, 1) => 6,
                (_, _, 1, 0) => 0,
                (_, _, 0, 0) => 7,
                _ => 4,
            };
            (why << 16) | if matches!(why, 0 | 7) { 1920 } else { 0 }
        }
        442 => {
            let width = if b == 0 && a == 1920 { c } else { b };
            if a > 0 && a != 1920 {
                1
            } else if width == 1920 {
                2
            } else if width > 0 && a == 1920 {
                3
            } else {
                0
            }
        }
        443 => i32::from(match a {
            0 => matches!(b, 2 | 4),
            2 => c <= 0 || c == 1 && matches!(d, 11..=13) || c == 2 && matches!(d, 23..=26),
            _ => false,
        }),
        444 => {
            // 1 repeat, 2 retire a held peer, 0 release. Never extend the
            // original one-second deadline when the handler posts late.
            if a & 1 != 0 && (a & 2 == 0 || a & 4 != 0) {
                2
            } else if a & 24 == 24 && (0..=900_000_000).contains(&x) {
                1
            } else {
                0
            }
        }
        445 => {
            if b==1 || (matches!(a, 1 | 2) && (0..90_000).contains(&x)) {
                250
            } else {
                1000
            }
        }
        446 => {
            if a & 1 != 0 {
                3
            } else if a & 2 != 0 {
                4
            } else if a & 4 == 0 {
                0
            } else if a & 8 != 0 {
                2
            } else {
                1
            }
        }
        // State 0 polls once per second. A newly eligible first offer must
        // not spend the entire attach allowance waiting for that poll.
        447 => i32::from((matches!(a, -1 | 0) && b == 1) || (a > 0 && x >= 90_000)),
        448 => i32::from(!(0..=1500).contains(&x)),
        _ => -1,
    }
}

#[cfg(test)]
mod attach_tests {
    use super::*;
    #[test]
    fn fast_poll_is_retained_only_during_bootstrap_or_within_the_window() {
        for age in [-1,0,89999,90000] {
            for state in -1..=5 {
                assert_eq!(attach(445,state,1,0,0,age),250);
                let fast=(1..=2).contains(&state) && (0..90000).contains(&age);
                assert_eq!(attach(445,state,0,0,0,age),if fast {250} else {1000});
            }
        }
    }
    #[test]
    fn first_offer_can_wake_a_previously_disabled_worker_once() {
        assert_eq!(attach(447,-1,1,0,0,554),1);
        assert_eq!(attach(447,-1,0,0,0,554),0);
        assert_eq!(attach(447,0,1,0,0,554),1);
        assert_eq!(attach(447,0,0,0,0,654),0);
        assert_eq!(attach(447,1,1,0,0,554),0);
        assert_eq!(attach(447,1,0,0,0,90000),1);
    }
    #[test]
    fn attachment_loses_authority_during_offer_and_repost() {
        for facts in 0..32 {
            for proof in 0..16 {
                let result = super::offer(facts, proof, 1);
                if proof != 13 && !(proof == 5 && facts & 1 != 0) {
                    assert_eq!(result, -1);
                    continue;
                }
                let step = attach(444, facts, 0, 0, 0, 1);
                assert_eq!(result >> 8, if step == 1 {100} else {0});
                assert_eq!(result & 4 != 0, step == 1 && facts & 1 == 0);
                assert_eq!(result & 2 != 0, step == 2 && facts & 2 != 0);
                assert_eq!(result & 1 != 0, step == 2);
                let feedback = i32::from(step == 2) | (i32::from(step == 1)<<1)
                    | ((facts&1)<<2) | (facts&8);
                assert_eq!((result>>3)&7,attach(446,feedback,0,0,0,0));
            }
        }
    }
    #[test]
    fn attach_budget_never_restarts_on_repost() {
        let result = |flags, age| attach(444, flags, 0, 0, 0, age);
        assert_eq!(result(26, 0), 1);
        assert_eq!(result(27, 900_000_000), 1);
        assert_eq!(result(27, 900_000_001), 0);
        assert_eq!(result(27, -1), 0);
        assert_eq!(result(25, 50), 2);
        assert_eq!(result(31, 50), 2);
    }
    #[test]
    fn screen_evidence_and_pending_causes() {
        assert_eq!(attach(441, 1920, 0, 0, 0, 0), 7 << 16 | 1920);
        assert_eq!(attach(441, 1920, 0, 1, 1, 0), 5 << 16);
        assert_eq!(attach(441, 1280, 0, 1, 0, 0), 3 << 16);
        assert_eq!(attach(442, 1920, 1280, 1920, 0, 0), 3);
        assert_eq!(attach(443, 0, 4, 1, 0, 0), 1);
        assert_eq!(attach(443, 0, 6, 1, 0, 0), 0);
        assert_eq!(attach(443, 2, 0, 2, 21, 0), 0);
        assert_eq!(attach(443, 2, 0, 2, 26, 0), 1);
    }
}
