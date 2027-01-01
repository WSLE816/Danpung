// SPDX-License-Identifier: GPL-3.0-or-later
//! External AP provider. Decisions are pure over a single sample. The JVM owns
//! the LocalSocket, caller credentials, strings and secret material. Only
//! validity / equality of the passphrase can enter these functions.
use super::ap_lease;
use super::wire::{Fields, Output};

mod power;
mod probe;
mod tether;

const READY: i32 = 0;
const BUILTIN: i32 = 1;
const UNKNOWN: i32 = 2;
const NOT_READY: i32 = 6;
const INVALID: i32 = 7;
const TRANSITION: i32 = 8;
const STOP: i32 = 10;
const LEASE_MS: i64 = 3000;

fn value(lo: i32, hi: i32) -> i64 {
    (i64::from(hi) << 32) | i64::from(lo as u32)
}

fn put(lo: &mut i32, hi: &mut i32, n: i64) {
    *lo = n as i32;
    *hi = (n >> 32) as i32;
}

// A presence observation vetoes an external probe immediately. A negative
// takes three distinct instants across five seconds. Clock rollback revokes it.
fn gate(words: &mut [i32], raw: i32, now: i64) -> Option<i32> {
    let [fl, fh, ll, lh, samples] = words else {
        return None;
    };
    let last = value(*ll, *lh);
    put(ll, lh, now);
    if now < 0 || last > now || !matches!(raw, 0 | 2) {
        put(fl, fh, -1);
        *samples = 0;
        return Some(if raw == 1 { BUILTIN } else { UNKNOWN });
    }
    if value(*fl, *fh) < 0 {
        put(fl, fh, now);
    }
    if now != last {
        *samples = samples.saturating_add(1).min(3);
    }
    Some(
        if *samples == 3 && now.saturating_sub(value(*fl, *fh)) >= 5000 {
            READY
        } else if raw == 2 {
            TRANSITION
        } else {
            UNKNOWN
        },
    )
}

fn publish(
    words: &mut [i32],
    current: i32,
    sampled: i32,
    flags: i32,
    start: i64,
    now: i64,
) -> Option<i32> {
    let [gl, gh, pl, ph, il, ih, el, eh, pending] = words else {
        return None;
    };
    let mut status = match sampled {
        _ if now < start || start < 0 => UNKNOWN,
        READY if flags & 1 == 0 => INVALID,
        READY
            if start
                .checked_add(LEASE_MS)
                .is_none_or(|expiry| now >= expiry) =>
        {
            NOT_READY
        }
        0..=STOP => sampled,
        _ => INVALID,
    };
    let refresh = current == READY && flags & 2 != 0 && start >= value(*il, *ih);
    *pending = 0;
    if status == READY && !refresh {
        if flags & 4 == 0 || start < value(*pl, *ph) {
            put(pl, ph, start);
            *pending = 1;
        } else if start.saturating_sub(value(*pl, *ph)) < 1000 {
            *pending = 1;
        }
        if *pending != 0 {
            status = TRANSITION;
        }
    }
    if current != status || (status == READY && !refresh) {
        put(gl, gh, value(*gl, *gh).checked_add(1)?);
    }
    put(il, ih, if status == READY { start } else { now });
    put(
        el,
        eh,
        if status == READY {
            start.checked_add(LEASE_MS)?
        } else {
            0
        },
    );
    Some(status)
}

pub(super) fn update(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    w: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    Some(i64::from(match op {
        400 => gate(w, a, x)?,
        401 => publish(w, a, b, c, x, y)?,
        // A backwards clock invalidates prior negative hardware evidence.
        402 if b == 0 => gate(w, if y < x { -1 } else { a }, y)?,
        402 if b == 1 => {
            let status = decide(406, a, 0, 0, 0, x, y);
            if status != READY {
                gate(w, -1, y)?;
            }
            status
        }
        _ => return None,
    }))
}

pub(super) fn frequency(channel: i32) -> i32 {
    match channel {
        1..=13 => 2407i32.wrapping_add(channel.wrapping_mul(5)),
        14 => 2484,
        36..=177 => 5000i32.wrapping_add(channel.wrapping_mul(5)),
        _ => -1,
    }
}

fn channel(f: i32) -> Option<i32> {
    let n = match f {
        2412..=2472 => f.wrapping_sub(2407) / 5,
        2484 => 14,
        5180..=5885 => f.wrapping_sub(5000) / 5,
        _ => return None,
    };
    (frequency(n) == f).then_some(n)
}

// Limit code growth in the multi-app JNI entry on ARMv7.
#[inline(never)]
pub(super) fn decide(op: i32, a: i32, b: i32, c: i32, _d: i32, x: i64, y: i64) -> i32 {
    match op {
        417..=421 => probe::plan(op,a,b,c,_d,x,y),
        422..=424 => tether::decide(op, a, b, c, _d, x, y),
        // Each step requests just one device observation. Missing sysfs USB
        // and inconclusive driver data do not require scanning processes.
        425 if c == 0 && _d == 0 && x == 0 && y == 0 => match (a, b) {
            (3, 0) | (6, 0) => 0,
            (3, 1) => 5,
            (4, 0) => 1, // USB wlan0 controlled by the OEM
            (4..=6, 1) => 2,
            (5, 0) => 6,
            _ => -1,
        },
        400 => frequency(a),
        401 => channel(a).unwrap_or(-1),
        402 => i32::from(a == 13 && b == 2),
        403 => i32::from(
            matches!(a, 0 | 1010)
                && match c {
                    1 => b & 0o170022 == 0o100000,
                    2 => b & 0o170000 == 0o140000,
                    3 => b & 0o170077 == 0o040000,
                    _ => false,
                },
        ),
        404 => i32::from(a == 0x4c475731 && b == 1 && (0..=4).contains(&c)),
        405 => i32::from(a != READY || (x >= 0 && y >= x && y.saturating_sub(x) < LEASE_MS)),
        // No cached lease may outlive a newly discovered or uncertain built-in radio.
        406 => {
            if y < x || x < 0 {
                UNKNOWN
            } else {
                match a {
                    1 => BUILTIN,
                    0 | 2 => READY,
                    _ => UNKNOWN,
                }
            }
        }
        // Both the legacy and generic AP paths prove the same network identity,
        // including one live IPv4 address and the exact prefix.
        407 => match () {
            _ if a & 1 == 0 => NOT_READY,
            _ if a & 6 != 6 => INVALID,
            _ if a & 8 == 0 || b < 0 => NOT_READY,
            _ if b != 2 => INVALID,
            _ => READY,
        },
        408 => i32::from(a == 31),
        409 => i32::from(a >= 0 && a <= b && c == 0),
        // Discovery never upgrades an absent or ambiguous host to READY.
        410 => match (a, b, c) {
            (0, 1, _) => 5, // GRT station, no external AP
            (0, 0, 3 | 4) => c,
            (1, 0 | 1, _) => READY,
            _ => INVALID,
        },
        411 => i32::from(matches!(a, 0 | 1010) && b == 1 && c == 0),
        412 => i32::from(a == 0 && b == 0x3f), // supervisor, both children, binaries, config
        413 => i32::from(a == 15),             // ctrl directory and DHCP arguments
        414 => evidence(a, b, c),
        // Nonterminal installer samples get another poll until the caller's deadline.
        416 => match a {
            READY => 0,
            BUILTIN | 3 | 5 | INVALID | 9 => 2,
            _ => -1,
        },
        // An AP cannot turn a change in credentials, pid, host or radio into a lease.
        415 => match (a, b) {
            (0, 0x1f) | (1, 0xff) => READY,
            _ => TRANSITION,
        },
        _ => -1,
    }
}

// One authority at a time. Only an absent STATUS may use kernel
// evidence. Disabled or malformed STATUS must veto a positive nl80211 read.
fn evidence(control: i32, status: i32, kernel: i32) -> i32 {
    match (control, status, kernel) {
        (3, 1, -1) => READY, // allowed endpoint, PONG, ENABLED
        (0 | 3, -1, 0) => READY,
        (0 | 3, -1, 1) => 9, // kernel probe unsupported
        _ => NOT_READY,
    }
}

fn trim(s: &str) -> &str {
    s.trim_matches(|c| c <= ' ')
}

fn has<const N: usize>(s: &str, needle: &[u8; N]) -> bool {
    s.as_bytes().array_windows::<N>().any(|part| part == needle)
}

fn approved(s: &str) -> bool {
    !s.as_bytes().contains(&0)
        && !s.as_bytes().split(|&c| c == b'/').any(|p| p == b"..")
        && [
            "/data/misc/wifi/",
            "/data/local/tmp/",
            "/data/nemesis/",
            "/data/system/",
        ]
        .iter()
        .any(|p| s.starts_with(p) && s.len() > p.len())
}

fn ctrl(raw: &str) -> Option<&str> {
    let s = trim(raw);
    if s.starts_with('/') {
        return (!s.bytes().any(|b| b <= 32 || b == 127)).then_some(s);
    }
    let mut dir = None;
    for t in s.split_ascii_whitespace() {
        if let Some(v) = t.strip_prefix("DIR=") {
            if dir.is_some() || !v.starts_with('/') || v.bytes().any(|b| b <= 32 || b == 127) {
                return None;
            }
            dir = Some(v);
        } else if !word(t.strip_prefix("GROUP=")?) {
            return None;
        }
    }
    dir
}

fn word(s: &str) -> bool {
    !s.is_empty()
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
}

fn split_last(s: &str, delim: u8) -> Option<(&str, &str)> {
    let n = s.as_bytes().iter().rposition(|&c| c == delim)?;
    Some((s.get(..n)?, s.get(n.checked_add(1)?..)?))
}

fn executable(s: &str) -> bool {
    let base = split_last(s, b'/').map_or(s, |(_, v)| v);
    base == "hostapd"
        || (!matches!(base, "hostapd_cli" | "hostapd-cli")
            && base
                .strip_prefix("hostapd_")
                .or_else(|| base.strip_prefix("hostapd-"))
                .is_some_and(word))
}

fn args(data: &[u8], out: &mut Output) -> Option<()> {
    let mut args = Fields::new(data);
    if !args.empty() {
        args.take()?;
    }
    let (mut iface, mut conf, mut positional) = (None, None, false);
    while !args.empty() {
        let field = args.take()??;
        if field.is_empty() {
            return None;
        }
        if !positional && field == "--" {
            positional = true;
            continue;
        }
        let mut arg = field;
        if !positional && field.len() > 1 && field.starts_with('-') {
            let opt = *field.as_bytes().get(1)?;
            if !matches!(opt, b'i' | b'c' | b'P' | b'e' | b'g' | b'G' | b'f' | b'u') {
                continue;
            }
            arg = if field.len() == 2 {
                args.take()??
            } else {
                field.get(2..)?
            };
            if arg.is_empty() {
                return None;
            }
            if opt == b'i' {
                if iface.replace(arg).is_some() {
                    return None;
                }
                continue;
            }
            if opt != b'c' {
                continue;
            }
        }
        if conf.replace(arg).is_some() {
            return None;
        }
    }
    out.field(conf)?;
    out.field(iface)
}

fn mac(s: &str) -> bool {
    let mut parts = [0; 17];
    if s.len() != 17 {
        return false;
    }
    for (p, b) in parts.iter_mut().zip(s.bytes()) {
        *p = i32::from(b);
    }
    ap_lease::bssid(&parts)
}

fn ip(s: &str, prefix: Option<i32>) -> bool {
    let mut parts = [0; 15];
    let Some(data) = parts.get_mut(..s.len()) else {
        return false;
    };
    for (p, b) in data.iter_mut().zip(s.bytes()) {
        *p = i32::from(b);
    }
    ap_lease::ip(data, prefix)
}

fn ssid(s: &str) -> bool {
    (1..=32).contains(&s.len()) && !s.bytes().any(|b| b < 32 || b == 127)
}

const HEX: &[u8; 16] = b"0123456789abcdef";
fn escape(s: &str, out: &mut Output) -> Option<()> {
    for b in s.bytes() {
        match b {
            b'"' | b'\\' => out.bytes(&[b'\\', b])?,
            27 => out.bytes(b"\\e")?,
            10 => out.bytes(b"\\n")?,
            13 => out.bytes(b"\\r")?,
            9 => out.bytes(b"\\t")?,
            32..=126 => out.bytes(&[b])?,
            _ => out.bytes(&[
                b'\\',
                b'x',
                *HEX.get((b >> 4) as usize)?,
                *HEX.get((b & 15) as usize)?,
            ])?,
        }
    }
    Some(())
}

fn matches_ssid(s: &str, reply: &str) -> bool {
    let mut buf = [0; 128];
    let mut text = Output::new(&mut buf);
    escape(s, &mut text).is_some()
        && (text.slice() == reply.as_bytes()
            || (s == reply && (!s.is_ascii() || !s.contains(['\\', '"']))))
}

fn token(s: Option<&str>, expected: &str) -> bool {
    s.is_some_and(|raw| {
        trim(raw)
            .split_ascii_whitespace()
            .any(|part| part == expected)
    })
}

fn security(h: &[Option<&str>], valid_secret: bool) -> bool {
    let [driver, wpa, rsn, cipher, mgmt, name] = h else {
        return false;
    };
    valid_secret
        && driver.is_none_or(|s| trim(s) == "nl80211")
        && wpa.is_some_and(|s| trim(s) == "2")
        && token(rsn.filter(|s| !trim(s).is_empty()).or(*cipher), "CCMP")
        && (mgmt.is_none() || token(*mgmt, "WPA-PSK"))
        && name.is_some_and(ssid)
}

fn usable(
    name: &str,
    network: &str,
    hardware: &str,
    address: &str,
    identity: &str,
    prefix: i32,
) -> bool {
    d_common::wireless_iface(name.as_bytes())
        && ssid(network)
        && mac(hardware)
        && ip(address, Some(prefix))
        && (1..=256).contains(&identity.encode_utf16().count())
}

// Rendered configuration versus a fresh STATUS / GET_CONFIG or raw kernel
// response. Do not decode an escaped-looking kernel SSID as a control reply.
fn verify(flags: i32, prefix: i32, index: i32, data: &[u8], out: &mut Output) -> Option<()> {
    let row = Fields::read::<24>(data)?;
    let [iface, ctrl_dir, ch, addr, v4, id, state, freq, live_mac, live_name, live_ch, active_name, key, cipher, active_mac, status, typ, ifindex] =
        row[6..]
    else {
        return None;
    };
    let addr = addr?;
    let name = row[5]?;
    if !security(&row[..6], flags & 1 != 0)
        || flags & 2 == 0
        || !usable(iface?, name, addr, v4?, id?, prefix)
        || ctrl_dir.is_some_and(|v| !ctrl(v).is_some_and(approved))
    {
        return None;
    }
    let active = flags & 4 != 0;
    if active
        && (!matches_ssid(name, active_name?)
            || !token(key, "WPA-PSK")
            || !token(cipher, "CCMP")
            || active_mac.is_some_and(|s| !addr.eq_ignore_ascii_case(s)))
    {
        return None;
    }
    if !active && (live_name.is_none() || live_mac.is_none()) {
        return None;
    }
    if !addr.eq_ignore_ascii_case(live_mac.or(active_mac)?) {
        return None;
    }
    if flags & 8 != 0 {
        if status? != "0"
            || typ? != "3"
            || index <= 0
            || ifindex?.parse::<i32>().ok()? != index
            || live_name? != name
            || !addr.eq_ignore_ascii_case(live_mac?)
        {
            return None;
        }
    } else if state? != "ENABLED" || live_name.is_some_and(|s| !matches_ssid(name, s)) {
        return None;
    }
    let mhz = trim(freq?).parse::<i32>().ok()?;
    let chan = channel(mhz)?;
    let config = trim(ch?);
    if !matches!(config, "0" | "acs_survey")
        && (config.starts_with('0')
            || !config.bytes().all(|b| b.is_ascii_digit())
            || config.len() > 3
            || config.parse::<i32>().ok()? != chan)
    {
        return None;
    }
    if live_ch.is_some_and(|s| trim(s).parse::<i32>().ok() != Some(chan)) {
        return None;
    }
    out.int(mhz)?;
    out.int(chan)
}

fn decode(frame: &[u8], expected: i32, out: &mut Output) -> Option<()> {
    let f: &[u8; 64] = frame.try_into().ok()?;
    if expected <= 0 || &f[..5] != b"LNAP\x01" || f[5] > 3 || f[6..8] != [0, 64] {
        return None;
    }
    out.int(i32::from(f[5]))?;
    if f[5] != 0 {
        return f[8..].iter().all(|b| *b == 0).then_some(());
    }
    let number = |i: usize| Some(i32::from_be_bytes(*f.get(i..)?.first_chunk::<4>()?));
    let freq = number(16)?;
    let n = usize::from(f[20]);
    if number(8)? != expected
        || number(12)? != 3
        || !(1..=100000).contains(&freq)
        || !(1..=32).contains(&n)
        || f[21] != 0
        || f[28..].get(n..)?.iter().any(|&b| b != 0)
        || f[22] & 1 != 0
        || f[22..28].iter().all(|&b| b == 0)
    {
        return None;
    }
    let network = core::str::from_utf8(f[28..].get(..n)?).ok()?;
    if !ssid(network) {
        return None;
    }
    out.int(freq)?;
    out.field(Some(network))?;
    let mut address = [b':'; 17];
    for (slot, b) in address.chunks_mut(3).zip(&f[22..28]) {
        let [hi, lo] = slot.first_chunk_mut::<2>()?;
        *hi = *HEX.get(usize::from(b >> 4))?;
        *lo = *HEX.get(usize::from(b & 15))?;
    }
    out.field(Some(core::str::from_utf8(&address).ok()?))
}

fn pulse(status: i32, parked: bool, data: &[u8], out: &mut Output) -> Option<()> {
    let [iface, id] = Fields::read(data)?;
    let mut index = 0;
    let role = match status {
        _ if parked || status == STOP => 7,
        BUILTIN => 1,
        READY if iface.is_some_and(|s| d_common::wireless_iface(s.as_bytes())) => {
            if let Some((head, n)) = id.and_then(|s| split_last(s, b'/')) {
                if !head.is_empty()
                    && n.len() <= 9
                    && !n.starts_with('0')
                    && n.bytes().all(|b| b.is_ascii_digit())
                {
                    index = n.parse::<i32>().unwrap_or(0);
                }
            }
            if index > 0 {
                2
            } else {
                0
            }
        }
        3 => 3,
        5 => 4,
        4 => 5,
        7 | 9 => 6,
        _ => 0,
    };
    out.int(role)?;
    out.int(index)?;
    out.field(Some(match role {
        1 => "wlan0",
        2 => iface?,
        _ => "",
    }))
}

fn watch(role: i32, usb: i32, stock: i32, data: &[u8], out: &mut Output) -> Option<()> {
    let [name, time, instant] = Fields::read(data)?;
    let issued = time?.parse::<i64>().ok()?;
    let now = instant?.parse::<i64>().ok()?;
    let iface = name.unwrap_or("");
    let role = match role {
        _ if issued < 0 || now < issued || now.saturating_sub(issued) >= LEASE_MS => 0,
        1 if stock <= 0 => 5,
        1 if iface != "wlan0" => 6,
        2 if usb <= 0 || !d_common::wireless_iface(iface.as_bytes()) => 6,
        0..=7 => role as u8,
        _ => 6,
    };
    let mut buf = [0u8; 32];
    buf[..4].copy_from_slice(b"DPW1");
    buf[4] = role;
    buf[8..16].copy_from_slice(&issued.to_be_bytes());
    if matches!(role, 1 | 2) {
        buf[5] = u8::try_from(iface.len()).ok()?;
        for (dst, ch) in buf[16..28]
            .get_mut(..iface.len())?
            .iter_mut()
            .zip(iface.bytes())
        {
            *dst = ch;
        }
        let index = if role == 1 { stock } else { usb };
        buf[28..].copy_from_slice(&index.to_be_bytes());
    }
    out.bytes(&buf)
}

fn peer(uid: i32, pid: i32, role: i32, name: Option<&str>) -> bool {
    let allowed = match role {
        0 => return pid > 0 && uid == 0,
        1 => "com.google.android.projection.sink",
        2 => "com.daudio.app.phoneprojection",
        3 => "com.tcc.iap2server",
        4 => "com.daudio.app.dipo",
        _ => return false,
    };
    pid > 0 && uid == 1000 && name == Some(allowed)
}

// Separate selector from the old single-shot classifier so that an earlier
// provider or DSO sees "unavailable", never a probe ID as a final verdict.
fn first_observation(kind: i32, supported: i32, module: &str, boot: Option<&str>) -> i32 {
    let name = trim(module);
    if kind == 1 || supported == 1 || name.starts_with("WIFI_") {
        return 1;
    }
    if name != "NONE" || supported != 0 || boot != Some("1") {
        return -1;
    }
    match kind {
        0 => 3, // look for a separate USB interface
        2 => 4, // live external AP or stock USB driver
        _ => -1,
    }
}

pub(super) fn packet(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    input: &[u8],
    out: &mut Output,
) -> Option<()> {
    let single = || Fields::read::<1>(input)?[0];
    let yes = match op {
        429..=432 => return probe::observe(op,a,input,out),
        433 => return tether::verify(a, b, c, input, out),
        434 if matches!(a,0|1) && matches!(b,0|1) && c==0 => return probe::endpoint(a==1,b==1,input,out),
        400 => d_common::wireless_iface(single()?.as_bytes()),
        401 => mac(single()?),
        402 => ip(single()?, None),
        403 => ip(single()?, Some(a)),
        404 => approved(single()?),
        405 => return out.field(ctrl(single()?)),
        406 => return escape(single()?, out),
        407 => peer(a, b, c, Fields::read::<1>(input)?[0]),
        408 => {
            let [name, network, address, v4, id] = Fields::read(input)?;
            b > 0 && frequency(c) == b && usable(name?, network?, address?, v4?, id?, a)
        }
        409 => security(&Fields::read::<6>(input)?, a == 1),
        410 => return verify(a, b, c, input, out),
        411 => return decode(input, a, out),
        435 if b == 0 => {
            let [module, boot] = Fields::read(input)?;
            return out.int(first_observation(a, c, module.unwrap_or(""), boot));
        }
        413 => executable(single()?),
        414 => return args(input, out),
        415 => {
            let raw = single()?;
            raw.strip_suffix(".conf").is_some_and(|s| {
                s.len() <= 63 && word(s) && !s.starts_with(['-', '.']) && !has(raw, b"..")
            })
        }
        416 | 417 => {
            let s = single()?;
            let usb = has(s, b"/usb") && !has(s, b"/../");
            if op == 417 {
                usb
            } else {
                return out.int(
                    if a != 0 || has(s, b"/sys/class/net/") || has(s, b"/devices/virtual/") {
                        0
                    } else if usb {
                        2
                    } else {
                        1
                    },
                );
            }
        }
        418 => return pulse(a, b != 0, input, out),
        419 => return watch(a, b, c, input, out),
        421 => {
            let [path, root, link, canonical] = Fields::read(input)?;
            let apps = "/data/nemesis/apps/";
            let base = "/data/nemesis/storage/apps/";
            let s = path?.strip_prefix(apps)?;
            if s.as_bytes()
                .split(|&c| c == b'/')
                .any(|c| matches!(c, b"." | b".."))
            {
                return None;
            }
            let matches = match (root, link) {
                (Some("/data/nemesis/apps"), None) => canonical == path,
                (Some("/data/nemesis/storage/apps"), l) if l == root => {
                    canonical?.strip_prefix(base) == Some(s)
                }
                _ => false,
            };
            matches
        }
        422 => return power::observe(a, b, c, input, out),
        423 => {
            let s = core::str::from_utf8(input).ok()?;
            let mut lines = s
                .as_bytes()
                .split(|&b| b == 10)
                .filter_map(|line| core::str::from_utf8(line.strip_prefix(b"Uid:")?).ok());
            let mut ids = lines.next()?.split_ascii_whitespace();
            let effective = ids.nth(1)?;
            if lines.next().is_some()
                || ids.count() != 2
                || !effective.bytes().all(|v| v.is_ascii_digit())
            {
                return None;
            }
            return out.int(effective.parse::<i32>().ok()?);
        }
        424 => {
            let raw = core::str::from_utf8(input).ok()?;
            let mut items = split_last(raw, b')')?.1.split_ascii_whitespace();
            let parent = items.nth(1)?;
            let start = items.nth(17)?;
            if !start
                .bytes()
                .chain(parent.bytes())
                .all(|v| v.is_ascii_digit())
            {
                return None;
            }
            out.int(parent.parse::<i32>().ok()?)?;
            return out.field(Some(start));
        }
        425 => {
            let s = trim(single()?);
            let unquoted = ['\'', '"']
                .iter()
                .find_map(|&q| s.strip_prefix(q)?.strip_suffix(q));
            return out.field(Some(unquoted.unwrap_or(s)));
        }
        426 => {
            return out.field(Some(match a {
                READY => "ready",
                BUILTIN => "builtin-present",
                UNKNOWN => "builtin-unknown",
                3 => "grt-absent",
                4 => "grt-stopped",
                5 => "sta-mode",
                NOT_READY => "ap-not-ready",
                TRANSITION => "transition",
                9 => "unsupported",
                STOP => "stopping",
                _ => "invalid-source",
            }))
        }
        427 => return probe::value_end(a,b,c,input,out),
        428 => {
            let key = single()?.as_bytes();
            (1..=9).contains(&key.len())
                && key.first() != Some(&b'0')
                && key.iter().all(u8::is_ascii_digit)
        }
        420 => {
            let [cwd, exe] = Fields::read(input)?;
            let app = |s: &str| s.starts_with("/data/nemesis/") && approved(s);
            matches!(a, 0 | 1010)
                && b == 1
                && app(cwd?)
                && (app(exe?) || exe? == "/system/bin/hostapd")
        }
        _ => return None,
    };
    out.int(i32::from(yes))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn reference_class(kind: i32, flags: i32, supported: i32, module: &str, boot: Option<&str>) -> i32 {
        let name = trim(module);
        if kind == 1 || supported == 1 || name.starts_with("WIFI_") {
            return 1;
        }
        if name != "NONE" || supported != 0 || boot != Some("1") {
            return -1;
        }
        if kind == 2 && flags & 2 == 0 {
            return 1;
        }
        if flags & 1 != 0 && flags & 6 != 0 {
            return 2;
        }
        0
    }

    #[test]
    fn builtin_probe_reads_only_the_evidence_needed_for_the_same_verdict() {
        for kind in 0..=2 {
            for driver in ["NONE", " NONE ", "WIFI_BCM", "", "OTHER"] {
                for boot in [None, Some("1"), Some("0"), Some("10")] {
                    for supported in [-1, 0, 1] {
                        for flags in 0..8 {
                            if kind == 2 && flags & 1 == 0 { continue; }
                            let expected = reference_class(kind, flags, supported, driver, boot);
                            let mut next = first_observation(kind, supported, driver, boot);
                            let mut reads=0;
                            while next>2 {
                                let bit=match next {
                                    3=>1,
                                    4 | 5=>2,
                                    6=>4,
                                    _=>panic!("nonexistent probe"),
                                };
                                assert_eq!(reads & bit, 0);
                                reads |= bit;
                                next = decide(425,next,i32::from(flags&bit!=0),0,0,0,0);
                            }
                            assert_eq!(next,expected,"kind={kind} driver={driver} boot={boot:?} flags={flags}");
                            if kind==1 || expected<0 || supported==1 || driver.starts_with("WIFI_") {
                                assert_eq!(reads,0);
                            } else if kind==2 {
                                assert_eq!(reads,2);
                            } else if flags & 1 == 0 {
                                assert_eq!(reads,1);
                            } else if flags & 2 != 0 {
                                assert_eq!(reads,3);
                            } else {
                                assert_eq!(reads,7);
                            }
                        }
                    }
                }
            }
        }
        for (step, value) in [(0,0),(3,-1),(4,2),(7,1)] {
            assert_eq!(decide(425,step,value,0,0,0,0),-1);
        }
    }
    #[test]
    fn discovery_requires_one_host_and_independent_rechecks() {
        for n in -1..=9 {
            for sta in 0..=1 {
                for fallback in [0, 3, 4, 5, 9] {
                    assert_eq!(decide(410, n, sta, fallback, 0, 0, 0) == READY, n == 1);
                }
            }
        }
        for mask in 0..=0xff {
            assert_eq!(decide(412, 0, mask, 0, 0, 0, 0) == 1, mask == 63);
            assert_eq!(decide(412, 1, mask, 0, 0, 0, 0), 0);
            assert_eq!(decide(413, mask, 0, 0, 0, 0, 0) == 1, mask == 15);
            for (role, all) in [(0, 31), (1, 255)] {
                assert_eq!(decide(415, role, mask, 0, 0, 0, 0) == READY, mask == all);
            }
        }
        for flags in 0..=4 {
            for status in -1..=2 {
                for kernel in -1..=3 {
                    assert_eq!(
                        evidence(flags, status, kernel) == READY,
                        (flags == 3 && status == 1 && kernel == -1)
                            || (matches!(flags, 0 | 3) && status == -1 && kernel == 0)
                    );
                }
            }
        }
    }
    #[test]
    fn publication_rechecks_radio_and_ip_prefix() {
        for raw in [-1, 0, 1, 2, 3] {
            assert_eq!(
                decide(406, raw, 0, 0, 0, 7, 8),
                match raw {
                    0 | 2 => READY,
                    1 => BUILTIN,
                    _ => UNKNOWN,
                }
            );
            assert_eq!(decide(406, raw, 0, 0, 0, 7, 6), UNKNOWN);
        }
        assert_eq!(decide(407, 15, 2, 0, 0, 0, 0), READY);
        assert_eq!(decide(407, 15, 0, 0, 0, 0, 0), INVALID);
        for bit in 0..5 {
            assert_eq!(decide(408, 31 ^ (1 << bit), 0, 0, 0, 0, 0), 0);
        }
    }
    #[test]
    fn sample_time_drives_expiry_and_stable_publish() {
        let mut gate_state = [-1, -1, -1, -1, 0];
        let mut sample = |raw, time| gate(&mut gate_state, raw, time).unwrap();
        assert_eq!(sample(0, 0), UNKNOWN);
        assert_eq!(sample(2, 5000), TRANSITION);
        assert_eq!(sample(2, 5000), TRANSITION);
        assert_eq!(sample(0, 5001), READY);
        assert_eq!(sample(1, 5001), BUILTIN);
        assert_eq!(sample(0, 5002), UNKNOWN);
        assert_eq!(sample(0, 4300), UNKNOWN);
        let mut mem = [0; 9];
        let start = 0x1_ffff_ffff;
        assert_eq!(
            publish(&mut mem, UNKNOWN, READY, 1, start, start),
            Some(TRANSITION)
        );
        assert_eq!(
            publish(&mut mem, TRANSITION, READY, 5, start + 999, start + 999),
            Some(TRANSITION)
        );
        assert_eq!(
            publish(&mut mem, TRANSITION, READY, 5, start + 1000, start + 3999),
            Some(READY)
        );
        assert_eq!(value(mem[6], mem[7]), start + 4000);
        assert_eq!(
            publish(&mut mem, READY, READY, 3, start + 2000, start + 5000),
            Some(NOT_READY)
        );
        assert_eq!(mem[0], 3);
        assert_eq!(
            publish(&mut mem, NOT_READY, READY, 1, i64::MAX, i64::MAX),
            Some(NOT_READY)
        );
    }
    #[test]
    fn exact_mac_ssid_channel_and_literal_paths() {
        assert!(matches_ssid("단풍", r"\xeb\x8b\xa8\xed\x92\x8d"));
        assert!(!matches_ssid(r"\x11", r"\x11"));
        assert!(matches_ssid(r"\x11", r"\\x11"));
        for c in -32..256 {
            let f = frequency(c);
            if f > 0 {
                assert_eq!(channel(f), Some(c));
            }
        }
        assert_eq!(channel(5181), None);
        assert!(!mac("00:00:00:00:00:00"));
        assert!(!ip("169.254.1.2", None));
        assert!(!approved("/data/nemesis/app/../tmp"));
        assert_eq!(
            ctrl("DIR=/data/system/ctrl GROUP=wifi"),
            Some("/data/system/ctrl")
        );
        assert_eq!(ctrl("DIR=/data/system/ctrl DIR=/data/system/other"), None);
        assert!(!peer(0, 1, 1, Some("com.google.android.projection.sink")));
    }
}
