// SPDX-License-Identifier: GPL-3.0-or-later
//! DCore·DiPO·GPM 생산자가 기록하는 실차 진단의 고정 필드와 허용 범위.

type Fields<'a> = std::str::Split<'a, char>;

fn field<'a>(words: &mut Fields<'a>, name: &str) -> Option<&'a str> {
    let (key, value) = words.next()?.split_once('=')?;
    (key == name).then_some(value)
}

// Integer parsing checks the rest of the digits and the target width.
// Reject signs on zero, leading zeroes and an explicit plus before parsing.
fn number(raw: &str, min: i32, max: i32) -> bool {
    let n = match raw.as_bytes() {
        [b'0'] => 0,
        [d @ b'1'..=b'9'] => i32::from(*d - b'0'),
        [b'-', d @ b'1'..=b'9'] => -i32::from(*d - b'0'),
        [b'1'..=b'9', ..] | [b'-', b'1'..=b'9', ..] => {
            let Ok(n) = raw.parse::<i32>() else { return false };
            n
        }
        _ => return false,
    };
    (min..=max).contains(&n)
}

fn number64(raw: &str, min: i64, max: i64) -> bool {
    match raw.as_bytes() {
        [b'0'] => (min..=max).contains(&0),
        [b'1'..=b'9', ..] | [b'-', b'1'..=b'9', ..] => {
            raw.len() <= 20 && raw.parse::<i64>().is_ok_and(|n| (min..=max).contains(&n))
        }
        _ => false,
    }
}

fn pair(raw: &str, separator: char, min: i32, max: i32) -> bool {
    raw.split_once(separator)
        .is_some_and(|(a, b)| number(a, min, max) && number(b, min, max))
}

fn mask(raw: &str) -> bool {
    raw.strip_prefix("0x").is_some_and(|hex| {
        !hex.is_empty()
            && hex.len() <= 16
            && (hex == "0" || !hex.starts_with('0'))
            && hex
                .bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
    })
}

fn hex_code(raw: &str, max_digits: usize) -> bool {
    raw.strip_prefix("0x").is_some_and(|hex| {
        !hex.is_empty()
            && hex.len() <= max_digits
            && hex
                .bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
    })
}

/// d_climate.probe에는 태그 접두어 없이 동일한 한 줄이 저장된다.
pub(crate) fn climate_probe(raw: &str) -> bool {
    let mut w = raw.split(' ');
    if field(&mut w, "v") != Some("1") || !field(&mut w, "abi").is_some_and(mask) {
        return false;
    }
    let mixed = match field(&mut w, "backend") {
        Some("usm" | "bcm_vr" | "none") => false,
        Some("mixed") => true,
        _ => return false,
    };
    for key in ["usm_opt", "usm_st", "bcm_opt", "bcm_st"] {
        let Some(raw) = field(&mut w, key) else {
            return false;
        };
        let mut values = raw.split(',');
        if !(0..4).all(|_| values.next().is_some_and(|v| number(v, i32::MIN, i32::MAX)))
            || values.next().is_some()
        {
            return false;
        }
    }
    let Some(vr_raw) = field(&mut w, "vr_opt") else {
        return false;
    };
    let mut vr_parts = vr_raw.split(',');
    let vr = |v| number(v, i32::MIN, i32::MAX);
    if !vr_parts.next().is_some_and(vr)
        || vr_parts.next().is_some_and(|v| !vr(v))
        || vr_parts.next().is_some()
        || !field(&mut w, "caps").is_some_and(mask)
    {
        return false;
    }
    // Only the three mixed front layouts produced by DCore. Never accept
    // arbitrary text in either the export or the rolling incident buffer.
    if mixed && !matches!(field(&mut w, "seat_routes"),
        Some("bcm_vr,bcm_vr,usm,usm" | "bcm_vr,usm,usm,usm" | "usm,bcm_vr,usm,usm"))
    {
        return false;
    }
    let Some(write) = field(&mut w, "last_wr") else {
        return false;
    };
    let mut parts = write.split(',');
    let mut next = || parts.next().unwrap_or("");
    number(next(), -1, 3)
        && number(next(), -1, 8)
        && next().strip_prefix("0x").is_some_and(|hex| {
            hex.len() == 4
                && hex
                    .bytes()
                    .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
        })
        && number(next(), i32::MIN, i32::MAX)
        && number(next(), i32::MIN, i32::MAX)
        && number(next(), 0, 99999)
        && parts.next().is_none()
        && matches!(field(&mut w, "fb"), Some("0" | "1"))
        && w.next().is_none()
}

fn geometry(w: &mut Fields<'_>) -> bool {
    field(w, "dm")
        .and_then(|v| v.split_once('@'))
        .is_some_and(|(size, dpi)| pair(size, 'x', 0, 9999) && number(dpi, 0, 999))
        && field(w, "sv")
            .and_then(|v| v.split_once('@'))
            .is_some_and(|(size, offset)| {
                pair(size, 'x', 0, 9999) && pair(offset, ',', -9999, 9999)
            })
        && field(w, "parent").is_some_and(|v| pair(v, 'x', 0, 9999))
        && field(w, "lp").is_some_and(|v| pair(v, ',', -9999, 9999))
        && matches!(field(w, "wide"), Some("0" | "1"))
        && matches!(field(w, "fix"), Some("0" | "1" | "null"))
}

fn touch(w: &mut Fields<'_>, has_seq: bool) -> bool {
    match field(w, "kind") {
        Some("ev") if has_seq => {
            matches!(field(w, "act"), Some("0" | "1"))
                && field(w, "raw").is_some_and(|v| pair(v, ',', -9999, 9999))
                && field(w, "out").is_some_and(|v| pair(v, ',', 0, 9999))
                && field(w, "den").is_some_and(|v| pair(v, 'x', 0, 9999))
                && field(w, "off").is_some_and(|v| pair(v, ',', -9999, 9999))
        }
        Some("sum") => match w.next() {
            Some(first) if has_seq && first.starts_with("n=") => {
                first
                    .strip_prefix("n=")
                    .is_some_and(|v| number(v, 0, 99999999))
                    && ["raw_min", "raw_max"]
                        .iter()
                        .all(|k| field(w, k).is_some_and(|v| pair(v, ',', -9999, 9999)))
                    && ["out_min", "out_max"]
                        .iter()
                        .all(|k| field(w, k).is_some_and(|v| pair(v, ',', 0, 9999)))
                    && field(w, "den").is_some_and(|v| pair(v, 'x', 0, 9999))
                    && field(w, "clamp").is_some_and(|v| number(v, 0, 99999999))
            }
            Some(first) if first.starts_with("count=") => {
                first
                    .strip_prefix("count=")
                    .is_some_and(|v| number(v, 0, 99999999))
                    && ["min_x", "max_x", "min_y", "max_y"]
                        .iter()
                        .all(|k| field(w, k).is_some_and(|v| number(v, -9999, 9999)))
                    && field(w, "rail_hits").is_some_and(|v| number(v, 0, 99999999))
            }
            _ => false,
        },
        _ => false,
    }
}

const SAFE_COUNTER_KEYS: &[&str] = &["titles", "phone_titles", "title_cnt", "title_len"];

fn forbidden_key(key: &str) -> bool {
    if SAFE_COUNTER_KEYS.contains(&key) {
        return false;
    }
    const EXACT: &[&str] = &[
        "pi", "mac", "bssid", "ssid", "psk", "vin", "uuid", "phone", "tel", "dial", "name",
        "title", "artist", "album", "song", "track", "road", "dest", "label", "serial", "imei",
        "imsi", "iccid", "token", "secret", "passwd", "password", "addr", "address", "ip",
    ];
    static SENSITIVE: super::literals::Literals = super::literals::Literals::new(&[
        b"ssid", b"psk", b"pass", b"mac", b"bssid", b"vin", b"uuid", b"phone",
        b"title", b"artist", b"album", b"song", b"road", b"dest", b"pair", b"serial",
        b"token", b"secret", b"addr",
    ]);
    EXACT.contains(&key) || SENSITIVE.occurs_in(key.as_bytes())
}

fn safe_enum_value(val: &str) -> bool {
    matches!(
        val,
        "auto"
            | "bottom"
            | "left"
            | "right"
            | "top"
            | "light"
            | "dark"
            | "on"
            | "off"
            | "true"
            | "false"
            | "null"
            | "none"
            | "cp"
            | "aa"
            | "other"
            | "stock"
            | "stocknavi"
            | "rewind"
            | "usm"
            | "bcm_vr"
            | "ev"
            | "sum"
            | "ok"
            | "fail"
            | "err"
            | "wired"
            | "wireless"
            | "s0"
            | "s1"
            | "s2"
            | "S0"
            | "S1"
            | "S2"
            | "height"
            | "width"
            | "Height"
            | "Width"
            | "normal"
            | "large"
            | "compact"
            | "stepper"
            | "stock_displays0"
            | "neev_kr"
            | "ax1_kr"
            | "nx4_kr"
            | "ceev_kr"
            | "cvev_kr"
            | "dcore"
            | "legacy"
            | "ready"
            | "waiting"
            | "guarded"
            | "unavailable"
            | "unobserved"
            | "active"
            | "idle"
            | "ended"
            | "stopped"
            | "timeout"
            | "denied"
            | "locked"
    )
}

fn hex_allowed_key(key: &str) -> Option<usize> {
    if matches!(
        key,
        "abi" | "caps" | "mask" | "flags" | "bits" | "feat" | "features"
    ) {
        Some(16)
    } else if matches!(
        key,
        "m" | "method" | "op_mask" | "code" | "cmd" | "msg" | "ev" | "status" | "err" | "id_mask"
    ) {
        Some(8)
    } else {
        None
    }
}

fn safe_typed_value(key: &str, val: &str) -> bool {
    if val.is_empty() || val.len() > 64 {
        return false;
    }
    if SAFE_COUNTER_KEYS.contains(&key) {
        return number64(val, 0, 9_999_999);
    }
    if number(val, i32::MIN, i32::MAX) || safe_enum_value(val) {
        return true;
    }
    if let Some(max_hex) = hex_allowed_key(key) {
        if hex_code(val, max_hex) {
            return true;
        }
    }
    // Bounded integer tuples/geometries such as 1920x720@160, 1200x720@80,0, 1800x1080, 2,1,0,0.
    if val
        .bytes()
        .any(|b| matches!(b, b'x' | b',' | b'/' | b'@' | b';'))
    {
        let mut count = 0;
        for part in val.split(['x', ',', '/', '@', ';']) {
            if count == 8 || !number(part, -999_999, 9_999_999) {
                return false;
            }
            count += 1;
        }
        return count >= 2;
    }
    false
}

// Only a negative bucket test is definitive. On a collision, compare the
// complete key with all preceding fields. A line is limited to 480 bytes.
fn repeated(text: &str, prior: usize, key: &str, buckets: &mut [u64; 4]) -> bool {
    let hash = key.bytes().fold(0u8, |h, c| h.wrapping_mul(31).wrapping_add(c));
    let slot = &mut buckets[usize::from(hash >> 6)];
    let bit = 1u64 << (hash & 63);
    if *slot & bit == 0 {
        *slot |= bit;
        return false;
    }
    text.split(' ').skip(1).take(prior).any(|word| {
        word.strip_prefix(key).is_some_and(|tail| tail.starts_with('='))
    })
}

/// Zero-PII typed `v=<expected> <key>=<val>...` record validator.
pub(crate) fn typed_versioned_fields(text: &str, expected_version: Option<&str>) -> bool {
    if text.is_empty()
        || text.len() > 480
        || !super::shared::canon(text.as_bytes())
        || super::shared::private_detail_identity(text.as_bytes())
        || super::shared::private_network_text(&super::shared::folded(text.as_bytes()))
    {
        return false;
    }
    let mut words = text.split(' ');
    let Some(first) = words.next() else {
        return false;
    };
    let Some(ver) = first.strip_prefix("v=") else {
        return false;
    };
    if let Some(exp) = expected_version {
        if ver != exp {
            return false;
        }
    } else if !number(ver, 1, 9) {
        return false;
    }
    let mut seen = [0u64; 4];
    let mut count = 0usize;
    for word in words {
        let Some((key, val)) = word.split_once('=') else {
            return false;
        };
        if key.is_empty()
            || key.len() > 24
            || !key.bytes().next().is_some_and(|b| b.is_ascii_lowercase())
            || !key
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'.'))
            || key == "v"
            || forbidden_key(key)
            || repeated(text, count, key, &mut seen)
            || !safe_typed_value(key, val)
        {
            return false;
        }
        count += 1;
    }
    count >= 1
}

const MEDIA_V3_REQUIRED: &[&str] = &["src", "hook", "changed", "kind", "input"];

fn media_v3_valid(fields: &str) -> bool {
    typed_versioned_fields(fields, Some("3"))
        && MEDIA_V3_REQUIRED.iter().all(|req| {
            fields
                .split(' ')
                .any(|tok| tok.split_once('=').is_some_and(|(k, _)| k == *req))
        })
}

fn media_v3_legacy_parity(fields: &[u8]) -> bool {
    super::shared::fixed_fields(
        b"v:3:3 src:1:2 raw_src:-1:2 changed:0:1 active:0:1 state:-1:4 has_pos:0:1 dur_ok:0:1 key_ms:-1:99999 kind:0:4 why:0:18 input:0:1 auto:0:1 keys:0:999999 titles:0:999999",
        fields,
    ) || super::shared::fixed_fields(
        b"v:3:3 src:1:2 raw_src:-1:2 changed:0:1 active:0:1 state:-1:4 has_pos:0:1 dur_ok:0:1 key_ms:-1:99999 kind:0:4 why:0:18 input:0:1 auto:0:1 keys:0:999999 titles:0:999999 dir:0:2 phone_titles:0:999999",
        fields,
    )
}

pub(crate) fn media_v3_bytes(msg: &[u8]) -> bool {
    let Ok(text) = std::str::from_utf8(msg) else {
        return false;
    };
    text.strip_prefix("media ").is_some_and(|fields| {
        media_v3_valid(fields) || media_v3_legacy_parity(fields.as_bytes())
    })
}

/// Normalizes single-line or multi-line `key=val` post-mortem bridge snapshots for `sysinfo.txt`.
pub(crate) fn typed_kv_record(raw: &str) -> Option<String> {
    let trimmed = raw.trim_matches(|c| c == '\n' || c == '\r');
    if trimmed.is_empty() || trimmed.len() > 1024 || trimmed.contains('\r') {
        return None;
    }
    let multi = trimmed.contains('\n');
    if multi && (trimmed.contains(' ') || trimmed.split('\n').enumerate().any(|(i, s)| i >= 32 || s.is_empty())) {
        return None;
    }
    // Validate the full input (including any producer name) before
    // stripping it. Only a multiline record needs a separator rewrite.
    let body = trimmed.split_once(if multi { '\n' } else { ' ' })
        .and_then(|(first, rest)| (!first.contains('=') && rest.starts_with("v=")).then_some(rest))
        .unwrap_or(trimmed);
    if multi {
        let flat = body.replace('\n', " ");
        typed_versioned_fields(&flat, None).then_some(flat)
    } else {
        typed_versioned_fields(body, None).then(|| body.to_owned())
    }
}

pub(crate) fn media_ring_row(raw: &str) -> Option<&str> {
    let row = raw.trim_end_matches('\n');
    if row.contains('\r') || row.is_empty() || row.len() > 480 {
        return None;
    }
    let fields = row.strip_prefix("media ").unwrap_or(row);
    media_v3_valid(fields).then_some(fields)
}

/// Validates structured `<name> v=<1..9> ...` (or `v=<1..9> ...`) records on `DanpungClimate`,
/// `DanpungTheme`, and `DanpungExistingAp` while rejecting free-text log lines.
pub(super) fn structured_tag_line<'a>(tag: &[u8], body: &'a [u8]) -> Option<&'a [u8]> {
    if !crate::is_one_of(tag, &[b"DanpungClimate", b"DanpungTheme", b"DanpungExistingAp"]) {
        return None;
    }
    let text = std::str::from_utf8(body).ok()?.trim_start_matches(' ');
    if text.is_empty() || text.len() > 480 || text.starts_with("cpuisync v=1 ") {
        return None;
    }
    if text.starts_with("v=") {
        return typed_versioned_fields(text, None).then_some(text.as_bytes());
    }
    let (name, fields) = text.split_once(' ')?;
    if let Some(version) = lossless_probe_version(name.as_bytes()) {
        return lossless_fields(name.as_bytes(), version, fields).then_some(text.as_bytes());
    }
    if name.is_empty()
        || name.len() > 24
        || !name.bytes().next().is_some_and(|b| b.is_ascii_lowercase())
        || !name
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'-'))
        || forbidden_key(name)
    {
        return None;
    }
    typed_versioned_fields(fields, None).then_some(text.as_bytes())
}

// These infrequent appearance/bridge measurements must survive boot bursts. Their version
// and typed values are checked before either stream grants the budget exemption.
pub(super) const LOSSLESS_V1: &[&[u8]] = &[
    b"cpdim", b"cpnight_tx", b"cptheme_neg", b"climbridge", b"projlight", b"maptheme", b"laneoffer",
    b"climrange", b"tunnel", b"tunnelhold", b"tunnelmotion", b"tunnelhud", b"nearturn", b"stockrow", b"cpvehicle",
    b"cpvol", b"cpvolgate", b"cpvolset", b"cpnavgain", b"cpmapzoom", b"aaci",
];
pub(super) const LOSSLESS_V2: &[&[u8]] = &[b"cpinfo_appear", b"cpappear", b"cpuisync"];

pub(crate) fn lossless_probe_version(name: &[u8]) -> Option<&'static str> {
    if LOSSLESS_V1.contains(&name) {
        Some("1")
    } else if LOSSLESS_V2.contains(&name) {
        Some("2")
    } else {
        None
    }
}

pub(crate) fn lossless_probe_candidate(tag: &[u8], body: &[u8]) -> bool {
    strip_diagnostic_envelope(tag, body).is_some_and(|(name, fields)| {
        lossless_probe_version(name).is_some()
            && !(name == b"cpuisync" && fields.starts_with(b"v=1 "))
    })
}

fn metric(w: &mut Fields<'_>, key: &str, min: i64, max: i64) -> bool {
    field(w, key).is_some_and(|v| number64(v, min, max))
}

// Fixed runs share one ordered reader. Keep dynamic bounds and optional
// suffixes in the surrounding record grammar. The sign of the lower
// bound and the full u32 ceiling are both significant on ARMv7.
#[inline(never)]
fn metrics(words: &mut Fields<'_>, fields: &[(&str, i32, u32)]) -> bool {
    fields.iter().all(|&(key, min, max)| metric(words, key, i64::from(min), i64::from(max)))
}

fn lossless_fields(name: &[u8], version: &str, text: &str) -> bool {
    let Some((head, payload)) = text.split_once(' ') else { return false };
    if head.strip_prefix("v=") != Some(version) {
        return false;
    }
    let mut w = payload.split(' ');
    let gen_max = i64::from(u32::MAX);
    let status = (i64::from(i32::MIN), i64::from(i32::MAX));
    let valid = match name {
        part if part == b"cpappear" && payload.starts_with("gen=") => {
            // Appearance::tick packs a local monotonically increasing request counter
            // into the ticket. Only this exact record may export the word "serial".
            metrics(&mut w, &[
                ("gen", 0, u32::MAX), ("why", 1, 4), ("target", 0, 3),
                ("mode", 0, 1), ("setting", 0, 2),
            ]) && metric(&mut w, "serial", 1, i64::from(u32::MAX >> 6))
                && metric(&mut w, "status", status.0, status.1)
                && (w.clone().next().is_none()
                    || field(&mut w, "http").is_some_and(|s| s == "0" || number(s, 100, 599)))
        }
        part if part == b"cpnight_tx" && payload.starts_with("gen=") => {
            metrics(&mut w, &[
                ("gen", 0, u32::MAX), ("sess", 0, 1), ("arg", 0, 1),
                ("rc", i32::MIN, i32::MAX as u32), ("mode", 0, 2), ("pol", 0, 2),
            ])
        }
        part if part == b"cpinfo_appear" && payload.starts_with("gen=") => {
            if !metric(&mut w, "gen", 0, gen_max) {
                return false;
            }
            let mode = field(&mut w, "mode");
            matches!(mode, Some("0" | "1" | "2"))
                && metric(&mut w, "root_nm", -1, 1)
                && ["c_ui", "c_map", "k_ui", "k_map"].iter().all(|k| {
                    field(&mut w, k).and_then(|s| s.split_once('/'))
                        .is_some_and(|(m, s)| number(m, -1, 1) && number(s, -1, 2))
                })
                && ["stock_nm", "stock_ad"].iter().all(|k| {
                    field(&mut w, k).is_some_and(|s| matches!(s, "-10" | "-1" | "0" | "1" | "99") || number(s, 10, 89))
                })
                && metric(&mut w, "src", 0, 1)
                && (w.clone().next().is_none() || if mode == Some("2") {
                    metric(&mut w, "prof", 0, 6)
                        && (w.clone().next().is_none() || metric(&mut w, "cplug", 0, 2))
                } else {
                    field(&mut w, "prof") == Some("6")
                })
        }
        part if part == b"laneoffer" => {
            matches!((field(&mut w, "ev"), field(&mut w, "side")),
                (Some("write" | "relay"), Some("0"))
                    | (Some("register" | "receive" | "gate"), Some("1")))
                && metrics(&mut w, &[
                    ("gen", -1, i32::MAX as u32), ("on", 0, 1), ("via", 0, 2),
                ])
                && metric(&mut w, "age", -1, i64::MAX)
                && metric(&mut w, "rc", 0, 9)
        }
        part if part == b"climrange" => {
            metrics(&mut w, &[
                ("unit", -1, 2), ("all", -1, 1), ("type", -1, 2),
                ("new", -1, 1), ("ext", -1, 1), ("evhi", -1, 1),
                ("range", 0, 4),
            ])
        }
        part if part == b"tunnel" => {
            matches!((field(&mut w, "ev"), field(&mut w, "side")),
                (Some("register" | "receive"), Some("0" | "1" | "2"))
                    | (Some("relay" | "ready"), Some("1" | "2")))
                && metrics(&mut w, &[
                    ("gen", -1, i32::MAX as u32), ("seq", 0, 99_999_999), ("state", -1, 1),
                ]) && metric(&mut w, "age", -1, i64::MAX)
                && metric(&mut w, "rc", 0, 5)
        }
        part if part == b"stockrow" => {
            let index = field(&mut w, "i").filter(|s| number(s, 1, 16)).and_then(|s| s.parse::<i64>().ok());
            index.is_some_and(|i| metric(&mut w, "n", i, 16))
                && metrics(&mut w, &[
                    ("state", 0, 255), ("a", 0, 255), ("b", 0, 255),
                    ("c", 0, 255), ("why", 0, 5), ("dirs", 0, 15),
                ])
        }
        part if part == b"tunnelmotion" || part == b"nearturn" => {
            metric(&mut w, "role", 1, if name == b"nearturn" { 1 } else { 2 }) && metrics(&mut w, &[
                ("mode", 0, 9), ("kmh", -1, 510), ("raw", 1, 1_000_000),
                ("left", 0, 1_000_000), ("travel", 0, 1_000_000),
            ])
                && if name == b"tunnelmotion" && w.clone().next().is_some_and(|s| s.starts_with("used=")) {
                    metric(&mut w, "used", 0, 601000)
                } else {
                    metric(&mut w, "inside", 0, i64::from(name == b"tunnelmotion"))
                        && metric(&mut w, "unconfirmed", -1, 1000000)
                }
        }
        part if part == b"tunnelhud" => {
            let role = field(&mut w, "role");
            let aa = i64::from(role == Some("1"));
            matches!(role, Some("1" | "2")) && metric(&mut w, "ev", 1, 2 + aa) && metric(&mut w, "near", 0, aa)
                && metrics(&mut w, &[
                    ("d", 0, 1_000_000), ("raw", 0, 1_000_000), ("age", 0, 600_000),
                    ("heard", 0, 600_000), ("list", -1, 1), ("dist", -1, 1),
                    ("main", -1, 1),
                ])
        }
        // Only the observed signal classes. No app identifiers, URLs or command payloads.
        part if part == b"cpvolgate" => field(&mut w, "why")
            .is_some_and(|why| matches!(why, "0" | "5" | "6") || number(why, 10, 19)),
        b"aaci" => metric(&mut w, "stage", 1, 4),
        part if part == b"cpmapzoom" => metrics(&mut w, &[
            ("stage", 1, 2), ("dir", 0, 1), ("status", i32::MIN, i32::MAX as u32),
        ])
            && field(&mut w, "http").is_some_and(|s| s == "0" || number(s, 100, 599)),
        part if part == b"cpnavgain" => {
            let allowed = match field(&mut w, "ev") {
                Some("0" | "2") if field(&mut w, "level") == Some("-1") => 0,
                Some("1" | "3") if metric(&mut w, "level", 25, 100) => 3,
                _ => return false,
            };
            // r5 has no storage receipt. Require an exact, typed suffix on r6.
            w.clone().next().is_none() || metric(&mut w, "store", 0, allowed)
        },
        part if part == b"cpvolset" => {
            matches!(field(&mut w, "iid"), Some("2306" | "2317")) && metrics(&mut w, &[
                ("n", 1, 99_999), ("set", 0, 99_999), ("ms", 0, 99_999),
                ("pass", 0, 99_999), ("why", 0, 19), ("step", 0, 255),
                ("cur", -1, 255), ("shared", -1, 1), ("lane", -1, 1),
            ])
        }
        b"cpvol" => metric(&mut w, "ev", 0, 8) && field(&mut w, "stream") == Some("14"),
        part if part == b"cpvehicle" => {
            metrics(&mut w, &[
                ("ev", 1, 8), ("lane", 0, 1), ("kind", 0, 7),
                ("flags", 0, 255),
            ])
        }
        part if part == b"tunnelhold" => {
            metrics(&mut w, &[
                ("act", 0, 5), ("age", 0, 600_000), ("kmh", -1, 510),
                ("dist", 1, 10_000_000), ("travel", 0, 10_000_000),
            ])
        }
        part if part == b"maptheme" => {
            matches!((field(&mut w, "ev"), field(&mut w, "side")),
                (Some("register" | "receive"), Some("0"))
                    | (Some("initial"), Some("1" | "2"))
                    | (Some("clear" | "relay"), Some("3")))
                && metrics(&mut w, &[
                    ("gen", 0, i32::MAX as u32), ("seq", 0, i32::MAX as u32), ("mode", -1, 1),
                ])
                && metric(&mut w, "age", -1, i64::MAX)
                && metric(&mut w, "rc", 0, 9)
        }
        part if part == b"projlight" => {
            metrics(&mut w, &[
                ("side", 1, 2), ("dim", -1, 3), ("illum", -1, 1),
            ])
                && matches!(field(&mut w, "ui"), Some("0" | "16" | "32"))
                && metrics(&mut w, &[
                    ("theme", -1, 3), ("clock", -1, 1), ("new", -1, 1),
                    ("sensor", -1, 65_535),
                ])
                && field(&mut w, "raw").is_some_and(|raw| {
                    let out = field(&mut w, "out");
                    number(raw, -1, 1) && matches!(out, Some("0" | "1"))
                        && match field(&mut w, "why") {
                            Some("5") => out == Some("0"), // stock map reported day
                            Some("6") => out == Some("1"), // stock map reported night
                            Some(why) => number(why, if raw == "-1" { 3 } else { 0 }, 4),
                            None => false,
                        }
                })
        }
        part if part == b"climbridge" => match field(&mut w, "side") {
            Some("binder") => {
                matches!(field(&mut w, "stage"), Some("start" | "listeners" | "caps" | "hello" | "served" | "closed"))
                    && metric(&mut w, "rc", -1, 0)
                    && field(&mut w, "ms").is_some_and(|s| s == "0" || (!s.starts_with('0')
                        && s.bytes().all(|b| b.is_ascii_digit()) && s.parse::<i64>().is_ok()))
                    && metric(&mut w, "n", 0, i64::from(i32::MAX))
            }
            Some("dcore") if w.clone().next() == Some("stage=exit") => {
                w.next();
                metrics(&mut w, &[
                    ("why", 1, 7), ("code", -1, 255), ("sig", 0, 127),
                    ("killed", 0, 1), ("life", 0, u32::MAX), ("up", 0, u32::MAX),
                    ("n", 1, u32::MAX),
                ])
            }
            Some("dcore") if w.clone().next().is_some_and(|s| s.starts_with("stage=")) => {
                matches!(field(&mut w, "stage"), Some("off" | "retry" | "hello" | "waiting" | "spawn"))
                    && metric(&mut w, "rc", -1, 0) && metric(&mut w, "n", 0, gen_max)
            }
            Some("dcore") => {
                let event = field(&mut w, "ev");
                metric(&mut w, "role", 1, 2) && matches!((event, field(&mut w, "why")),
                    (Some("hello_ok"), Some("0")) | (Some("reject"), Some("no_start" | "no_list" | "uid"
                        | "dup_row" | "cmdline" | "ppid" | "not_zygote" | "start_changed")))
            }
            _ => false,
        },
        _ => return typed_versioned_fields(text, Some(version)),
    };
    valid && w.next().is_none()
}

pub(crate) fn strip_diagnostic_envelope<'a>(tag: &'a [u8], body: &'a [u8]) -> Option<(&'a [u8], &'a [u8])> {
    let mut b = super::shared::trim_start(body);
    b = b.strip_prefix(b"[AirPlay] ").unwrap_or(b);
    b = b.strip_prefix(b"### ").unwrap_or(b);
    // src=cp can also be a typed field in the record itself. Once the producer
    // name is present, validate the entire body including any trailing text.
    if b.starts_with(b"v=") && lossless_probe_version(tag).is_some() {
        return Some((tag, b));
    }
    if let Some(sep) = b.iter().position(|&c| c == b' ') {
        if lossless_probe_version(&b[..sep]).is_some() {
            return Some((&b[..sep], &b[sep + 1..]));
        }
    }
    let mut matched = false;
    for lead in [b"src=aa ".as_slice(), b"src=cp ", b"src=stocknavi "] {
        if let Some(rest) = b.strip_prefix(lead) {
            b = rest;
            matched = true;
            break;
        }
    }
    if !matched {
        for prefix in [b" src=aa ".as_slice(), b" src=cp ", b" src=stocknavi ", b"[AirPlay] "] {
            if let Some(pos) = super::shared::find(b, prefix) {
                b = b.get(pos + prefix.len()..)?;
                break;
            }
        }
    }
    while b.first() == Some(&b' ') {
        b = &b[1..];
    }
    b = b.strip_prefix(b"### ").unwrap_or(b);
    if b.starts_with(b"v=") {
        Some((tag, b))
    } else {
        let sep = b.iter().position(|&c| c == b' ')?;
        Some((&b[..sep], &b[sep + 1..]))
    }
}

fn media_v2_valid(fields: &[u8]) -> bool {
    const MEDIA: &[u8] = b"v:2:2 src:1:2 raw_src:-1:2 changed:0:1 active:0:1 state:-1:4 has_pos:0:1 dur_ok:0:1 key_ms:-1:99999 kind:0:4 why:0:18 input:0:1 auto:0:1 keys:0:999999 titles:0:999999";
    const MEDIA_DIR: &[u8] = b"v:2:2 src:1:2 raw_src:-1:2 changed:0:1 active:0:1 state:-1:4 has_pos:0:1 dur_ok:0:1 key_ms:-1:99999 kind:0:4 why:0:18 input:0:1 auto:0:1 keys:0:999999 titles:0:999999 dir:0:2 phone_titles:0:999999";
    let spec = if super::shared::has(fields, b" dir=") { MEDIA_DIR } else { MEDIA };
    super::shared::fixed_fields(spec, fields)
}

pub(crate) fn media_v2_bytes(body: &[u8]) -> bool {
    body.strip_prefix(b"media ").is_some_and(media_v2_valid)
}

pub(crate) fn validated_diagnostic(tag: &[u8], body: &[u8]) -> bool {
    if tag == b"DanpungMedia" && media_v3_bytes(body) {
        return true;
    }
    if structured_tag_line(tag, body).is_some() {
        return true;
    }
    let Some((name, fields)) = strip_diagnostic_envelope(tag, body) else {
        return false;
    };
    if name == b"media" && fields.starts_with(b"v=2 ") {
        return tag == b"DanpungMedia" && media_v2_bytes(body);
    }
    producer(name, fields) == Some(true)
}

/// Keep the checked payload as either a whole line or three borrowed
/// parts. The header is outside this validation and must still be scrubbed.
pub(super) fn verified_probe_body<'a>(tag: &'a [u8], body: &'a [u8]) -> Option<[&'a [u8]; 3]> {
    let trimmed = std::str::from_utf8(body).ok()?.trim_start_matches(' ').as_bytes();
    if trimmed.starts_with(b"media v=2 ") {
        return (tag == b"DanpungMedia" && media_v2_bytes(trimmed))
            .then_some([trimmed, b"", b""]);
    }
    if trimmed.starts_with(b"media v=3 ") && media_v3_bytes(trimmed) {
        return Some([trimmed, b"", b""]);
    }
    if let Some(row) = structured_tag_line(tag, body) {
        return Some([row, b"", b""]);
    }
    if let Some((name, fields)) = super::shared::diagnostic_parts(tag, body) {
        return Some([name, b" ", fields]);
    }
    let (name, fields) = strip_diagnostic_envelope(tag, body)?;
    if name == b"media" && fields.starts_with(b"v=2 ") {
        return None;
    }
    (producer(name, fields) == Some(true)).then_some([name, b" ", fields])
}

/// 현재 생산자 형식인 경우 모든 필드와 끝을 확인한다. 이전 형식은 기존 필터가 처리한다.
pub(crate) fn producer(name: &[u8], fields: &[u8]) -> Option<bool> {
    let text = std::str::from_utf8(fields).ok()?;
    if let Some(version) = lossless_probe_version(name) {
        return Some(lossless_fields(name, version, text));
    }
    if name == b"climprobe" && text.starts_with("v=1 abi=") {
        return Some(climate_probe(text));
    }
    if name == b"danpung-cpc-admit" {
        return Some(super::shared::fixed_fields(
            b"v:1:1 ord:0:2 hook:1:3 ps:0:3 cs:0:2 wl:0:2 ad:0:2 la:0:2 of:0:16 ap:0:16 st:0:10",
            fields,
        ));
    }
    match name {
        part if part == b"cpdisp" && text.starts_with("v=1 ") => {
            return Some(typed_versioned_fields(text, Some("1")));
        }
        part if part == b"aavcfg" && text.starts_with("v=1 ") => {
            return Some(typed_versioned_fields(text, Some("1")));
        }
        part if part == b"aadisp" && text.starts_with("v=2 ") => {
            return Some(typed_versioned_fields(text, Some("2")));
        }
        part if part == b"aasnap" && text.starts_with("v=1 ") => {
            return Some(typed_versioned_fields(text, Some("1")));
        }
        part if part == b"ccbind" && text.starts_with("v=1 ") => {
            return Some(typed_versioned_fields(text, Some("1")));
        }
        part if part == b"stockrestore" && text.starts_with("v=1 ") => {
            return Some(typed_versioned_fields(text, Some("1")));
        }
        b"media" if text.starts_with("v=2 ") => return Some(media_v2_valid(fields)),
        b"media" if text.starts_with("v=3 ") => {
            return Some(media_v3_valid(text));
        }
        part if part == b"aaside" => {
            if !super::shared::canon(fields) {
                return Some(false);
            }
            let mut words = text.split(' ');
            let Some("1" | "2") = field(&mut words, "v") else {
                return Some(false);
            };
            return Some(
                field(&mut words, "seq").is_some_and(|v| number(v, 1, 99999999))
                    && field(&mut words, "why").is_some_and(|v| number(v, 1, 4))
                    && matches!(field(&mut words, "clim"), Some("0" | "1"))
                    && field(&mut words, "dpi").is_some_and(|v| number(v, 0, 999))
                    && words.next().is_none(),
            );
        }
        part if part == b"aatouch" && text.starts_with("v=1 kind=") => {
            if !super::shared::canon(fields) {
                return Some(false);
            }
            let mut words = text.split(' ');
            let _ = field(&mut words, "v");
            return Some(touch(&mut words, false) && words.next().is_none());
        }
        _ => (),
    }
    // 이전 버전의 축약형 숫자 레코드는 기존 필터에서 판독한다.
    if !super::shared::canon(fields) {
        return Some(false);
    }
    let mut words = text.split(' ');
    let version = field(&mut words, "v")?;
    let seq = field(&mut words, "seq")?;
    words.clone().next()?;
    let valid = match (name, version) {
        (b"aadisp", "1") => geometry(&mut words),
        (b"aatouch", "1") => touch(&mut words, true),
        (b"aacompact", "1") => {
            ["vid", "reg", "surf"]
                .iter()
                .all(|k| field(&mut words, k).is_some_and(|v| pair(v, 'x', 0, 65535)))
                && field(&mut words, "dpi").is_some_and(|v| number(v, 0, 65535))
        }
        (b"aacompact", "2") => {
            ["vid", "margin", "reg", "surf", "den"]
                .iter()
                .all(|k| field(&mut words, k).is_some_and(|v| pair(v, 'x', 0, 9999)))
                && ["dpi", "real"]
                    .iter()
                    .all(|k| field(&mut words, k).is_some_and(|v| number(v, 0, 999)))
        }
        _ => return None,
    };
    Some(valid && number(seq, 1, 99999999) && words.next().is_none())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_limits_count_the_header_and_reject_mixed_separators() {
        for row in ["v=1 seq=1", "topic v=1 seq=1", "v=1\nseq=1", "topic\nv=1\nseq=1"] {
            assert_eq!(typed_kv_record(row).as_deref(), Some("v=1 seq=1"));
        }
        for row in ["topic v=1\nseq=1", "v=1\n\nseq=1", "v=1\r\nseq=1", "v=1\nseq=1\nseq=2"] {
            assert!(typed_kv_record(row).is_none());
        }
        let mut record = String::from("topic\nv=1");
        for n in 0..30 { record.push_str(&format!("\nk{n}=0")); }
        assert!(typed_kv_record(&record).is_some());
        record.push_str("\nk30=0");
        assert!(typed_kv_record(&record).is_none());
    }

    #[test]
    fn ordered_metrics_keep_signed_status_and_full_generation_ranges() {
        let good = "v=1 gen=4294967295 sess=1 arg=0 rc=-2147483648 mode=2 pol=2";
        assert!(lossless_fields(b"cpnight_tx", "1", good));
        for bad in [
            good.replace("4294967295", "4294967296"),
            good.replace("-2147483648", "-2147483649"),
            good.replace("sess=1 arg=0", "arg=0 sess=1"),
            good.replace("sess=1", "sess=01"),
            good.replace(" mode=2", ""),
            good.replace("pol=2", "pol=2 extra=0"),
        ] {
            assert!(!lossless_fields(b"cpnight_tx", "1", &bad));
        }
    }

    #[test]
    fn numeric_records_require_canonical_decimal_and_signed_bounds() {
        for v in ["0", "-1", "1", "99", "-99", "-2147483648", "2147483647"] {
            assert!(number(v, i32::MIN, i32::MAX), "{v}");
            assert!(number64(v, i64::MIN, i64::MAX), "{v}");
        }
        for v in ["", "-", "+", " 0", "0 ", "-0", "00", "01", "-01", "+9", "-+9", "12_3", "1.5",
                  "5x", "８", "9223372036854775808", "-9223372036854775809"] {
            assert!(!number(v, i32::MIN, i32::MAX), "{v}");
            assert!(!number64(v, i64::MIN, i64::MAX), "{v}");
        }
        for v in ["-2147483649", "2147483648", "-9223372036854775808", "9223372036854775807"] {
            assert!(!number(v, i32::MIN, i32::MAX), "{v}");
            assert!(number64(v, i64::MIN, i64::MAX), "{v}");
        }
        assert!(!number("-1", 0, 5));
        assert!(!number("0", 1, 5));
        assert!(!number("8", 0, 5));
    }

    #[test]
    fn sensitive_keys_are_rejected_at_all_offsets() {
        for marker in [
            "ssid", "psk", "pass", "mac", "bssid", "vin", "uuid", "phone", "title", "artist",
            "album", "song", "road", "dest", "pair", "serial", "token", "secret", "addr",
        ] {
            for s in [marker.to_string(), format!("pre_{marker}"), format!("{marker}0"), format!("a{marker}b")] {
                if !SAFE_COUNTER_KEYS.contains(&s.as_str()) {
                    assert!(forbidden_key(&s), "{s}");
                }
            }
        }
        for key in SAFE_COUNTER_KEYS {
            assert!(!forbidden_key(key));
        }
    }

    #[test]
    fn typed_keys_require_an_exact_duplicate_even_in_one_bucket() {
        // aa and yy both select bucket 32. A collision must not drop the
        // message or allow a duplicate of the second key to slip through.
        let valid = |line: &str| typed_versioned_fields(line, Some("1"));
        assert!(valid("v=1 aa=1 yy=2 aa1=3"));
        assert!(!valid("v=1 aa=1 yy=2 aa=3"));
        assert!(!valid("v=1 aa=1 yy=2 yy=3"));
        assert!(!valid("v=1 aa=1 yy=2 v=1"));
        assert!(valid("v=1 box=1x2@3,4/5;6x7,8"));
        assert!(!valid("v=1 box=1x2@3,4/5;6x7,8,9"));
        assert!(!valid("v=1 box=1x2@3,4/5;6x7,"));
        assert!(!valid("v=1 box=1x2@3,4/5;6x7,name"));
        let mut full = String::from("v=1");
        for index in 0..78 {
            full.push_str(&format!(" k{index}=0"));
        }
        assert!(valid(&full));
        assert!(!valid(&format!("{full} k0=1")));
        assert!(!valid(&format!("{full} k77=1")));
        assert!(!valid("v=1 aa=1 ssid=31"));
        assert!(!valid("v=1 aa=1 pAsSwOrD=0"));
    }

    #[test]
    fn mixed_seat_probe_uses_a_closed_set_of_nonidentifying_routes() {
        let line = "v=1 abi=0x1fffffffffff backend=mixed usm_opt=-1,-1,1,1 usm_st=-1,-1,-1,-1 bcm_opt=6,6,1,1 bcm_st=7,2,2,2 vr_opt=6,-9 caps=0x19ffffff seat_routes=bcm_vr,bcm_vr,usm,usm last_wr=-1,-1,0x0000,0,-1,0 fb=0";
        let routes = "bcm_vr,bcm_vr,usm,usm";
        let valid = |raw: &str| producer(b"climprobe", raw.as_bytes()) == Some(true);
        assert!(valid(line));
        for good in ["bcm_vr,usm,usm,usm", "usm,bcm_vr,usm,usm"] {
            assert!(valid(&line.replace(routes, good)));
        }
        for bad in ["", "usm", "CANARY,usm,usm,usm", "bcm_vr,bcm_vr,usm,usm,",
                    "usm,usm,usm,usm", "usm,usm,bcm_vr,bcm_vr"] {
            assert!(!valid(&line.replace(routes, bad)));
        }
        assert!(!valid(&line.replace("mixed", "bcm_vr")));
        assert!(!valid(&line.replace(" seat_routes=bcm_vr,bcm_vr,usm,usm", "")));
        assert!(!valid(&line.replace("6,-9 caps", "6,-9,0 caps")));
        assert!(!valid(&format!("{line} phone=CANARY")));
    }

    #[test]
    fn cpinfo_preserves_the_s2_latched_profile_and_legacy_rows() {
        let row = "v=2 gen=31 mode=2 root_nm=0 c_ui=0/1 c_map=0/2 k_ui=0/1 k_map=0/1 stock_nm=1 stock_ad=-1 src=1";
        let valid = |s: &str| lossless_fields(b"cpinfo_appear", "2", s);
        assert!(valid(row));
        for profile in 0..=6 {
            assert!(valid(&format!("{row} prof={profile}")));
            for plugin in 0..=2 {
                assert!(valid(&format!("{row} prof={profile} cplug={plugin}")));
            }
        }
        for bad in ["-1", "7", "x", "0 prof=1", "2 extra=0", "0 cplug=3", "0 cplug=-1", "1 cplug=0 bad=1"] {
            assert!(!valid(&format!("{row} prof={bad}")));
        }
        assert!(!valid(&format!("{} prof=0", row.replace("mode=2", "mode=1"))));
        for mode in ["0", "1"] {
            let base = row.replace("mode=2", &format!("mode={mode}"));
            assert!(valid(&format!("{base} prof=6")));
            assert!(!valid(&format!("{base} prof=6 cplug=0")));
            assert!(!valid(&format!("{base} prof=7")));
        }
    }

    #[test]
    fn appearance_completion_accepts_only_a_bounded_optional_http_status() {
        let valid = |s: &str| lossless_fields(b"cpappear", "2", s);
        let row = "v=2 gen=3 why=1 target=1 mode=0 setting=2 serial=2 status=0";
        assert!(valid(row));
        for n in [0, 100, 200, 204, 405, 501, 599] {
            assert!(valid(&format!("{row} http={n}")));
        }
        for bad in ["-1", "1", "0200", "600", "200 http=200", "200 x=0", "bad"] {
            assert!(!valid(&format!("{row} http={bad}")));
        }
    }

    #[test]
    fn stock_rows_keep_only_the_numeric_payload_across_log_modes() {
        let row = "stockrow v=1 i=4 n=5 state=32 a=1 b=0 c=0 why=3 dirs=1";
        for prefix in ["2026-12-22 09:32:53.733 t=1234 up=192567", "dp"] {
            let line = format!("{prefix} src=stocknavi {row}");
            let kept = |s: &str| verified_probe_body(b"DanpungLane", s.as_bytes()).map(|parts| parts.concat());
            assert_eq!(kept(&line).as_deref(), Some(row.as_bytes()));
            assert!(kept(&line.replace("i=4", "i=6")).is_none());
            assert!(kept(&format!("{line} extra=CANARY")).is_none());
        }
    }

    #[test]
    fn lane_offer_limits_the_event_and_rejects_unknown_fields() {
        let valid = |s: &str| {
            let line = format!("2026-12-17 09:32:53.733 t=1234 up=192567 src=aa {s}");
            verified_probe_body(b"DanpungLane", line.as_bytes()).map(|parts| parts.concat()).as_deref() == Some(s.as_bytes())
        };
        for (event, side) in [("write", 0), ("relay", 0), ("register", 1), ("receive", 1), ("gate", 1)] {
            let row = format!("laneoffer v=1 ev={event} side={side} gen=1 on=1 via=2 age=340 rc=0");
            assert!(valid(&row));
            assert!(!valid(&row.replace(&format!("side={side}"), &format!("side={}", 1-side))));
            assert!(!valid(&format!("{row} data=CANARY")));
            for (field, bad) in [("age=340","age=-2"), ("via=2","via=3"), ("rc=0","rc=10"),
                                  ("on=1","on=01"), ("gen=1","gen=2147483648")] {
                assert!(!valid(&row.replace(field, bad)));
            }
        }
    }

    #[test]
    fn tunnel_and_temperature_records_only_accept_bounded_numeric_fields() {
        for (tag, line, bad) in [
            ("DanpungTheme", "tunnel v=1 ev=relay side=1 gen=1 seq=2 state=1 age=0 rc=0", "state=2"),
            ("DanpungTheme", "tunnelmotion v=1 role=2 mode=3 kmh=0 raw=640 left=460 travel=180 used=8100", "mode=10"),
            ("DanpungTheme", "tunnelmotion v=1 role=1 mode=3 kmh=0 raw=640 left=460 travel=180 inside=1 unconfirmed=-1", "inside=2"),
            ("DanpungTheme", "nearturn v=1 role=1 mode=1 kmh=7 raw=24 left=20 travel=4 inside=0 unconfirmed=-1", "inside=1"),
            ("DanpungTheme", "nearturn v=1 role=1 mode=3 kmh=7 raw=24 left=20 travel=4 inside=0 unconfirmed=-1", "role=2"),
            ("DanpungTheme", "tunnelhud v=1 role=1 ev=2 near=0 d=0 raw=75 age=1000 heard=1000 list=1 dist=1 main=1", "d=1000001"),
            ("DanpungTheme", "tunnelhud v=1 role=2 ev=1 near=0 d=750 raw=850 age=600000 heard=0 list=0 dist=-1 main=1", "near=1"),
            ("DanpungTheme", "tunnelhud v=1 role=1 ev=1 near=1 d=17 raw=24 age=2000 heard=2000 list=0 dist=1 main=1", "role=2"),
            ("DanpungTheme", "tunnelhud v=1 role=1 ev=3 near=0 d=60 raw=60 age=1250 heard=0 list=0 dist=0 main=1", "ev=4"),
            ("DanpungTheme", "stockrow v=1 i=4 n=5 state=32 a=1 b=0 c=0 why=3 dirs=1", "i=6"),
            ("DanpungTheme", "tunnelhold v=1 act=2 age=35000 kmh=60 dist=650 travel=583", "act=6"),
            ("DanpungClimate", "climrange v=1 unit=1 all=1 type=1 new=1 ext=-1 evhi=-1 range=1", "range=5"),
        ] {
            let valid = |s: &str| structured_tag_line(tag.as_bytes(), s.as_bytes()).is_some();
            let key = bad.split_once('=').unwrap().0;
            let old = line.split(' ').find(|s| s.starts_with(key)).unwrap();
            assert!(valid(line));
            assert!(!valid(&line.replace(old, bad)));
            assert!(!valid(&format!("{line} road=1")));
            assert!(!valid(&line.replace("v=1", "v=2")));
        }
    }

    #[test]
    fn maptheme_requires_the_exact_event_side_and_numeric_fields() {
        let valid = |s: &str| structured_tag_line(b"DanpungTheme", s.as_bytes()).is_some();
        let row = "maptheme v=1 ev=initial side=1 gen=0 seq=2 mode=0 age=147 rc=0";
        assert!(valid(row));
        assert!(valid("maptheme v=1 ev=register side=0 gen=0 seq=0 mode=-1 age=-1 rc=0"));
        assert!(valid("maptheme v=1 ev=receive side=0 gen=1 seq=1 mode=1 age=0 rc=0"));
        assert!(valid("maptheme v=1 ev=clear side=3 gen=2 seq=0 mode=-1 age=-1 rc=0"));
        assert!(valid("maptheme v=1 ev=relay side=3 gen=2 seq=1 mode=1 age=51 rc=0"));
        assert!(valid("maptheme v=1 ev=initial side=2 gen=2147483647 seq=2147483647 mode=1 age=9223372036854775807 rc=9"));
        for bad in ["v=2", "ev=receive", "ev=clear", "ev=private", "side=0", "side=3", "gen=-1",
                    "seq=2147483648", "mode=2", "age=-2", "age=01", "age=9223372036854775808", "rc=10"] {
            let key = bad.split_once('=').unwrap().0;
            let original = row.split(' ').find(|f| f.split_once('=').is_some_and(|(k, _)| k == key)).unwrap();
            assert!(!valid(&row.replace(original, bad)), "{bad}");
        }
        assert!(!valid(&format!("{row} other=1")));
        assert!(!valid(&format!("{row}\nprivate")));
        assert!(!valid(&row.replace(" gen=0", "")));
    }

    #[test]
    fn projection_light_probes_only_accept_the_numeric_schema() {
        let row = "v=1 side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=321 raw=1 out=0 why=1";
        let valid = |s: &str| producer(b"projlight", s.as_bytes()) == Some(true);
        assert!(valid(row));
        assert!(valid(&row.replace("raw=1 out=0 why=1", "raw=-1 out=1 why=4")));
        assert!(valid(&row.replace("why=1", "why=5")));
        assert!(valid(&row.replace("raw=1 out=0 why=1", "raw=0 out=1 why=6")));
        assert!(valid(&row.replace("raw=1 out=0 why=1", "raw=-1 out=1 why=6")));
        assert!(!valid(&row.replace("why=1", "why=6")));
        assert!(!valid(&row.replace("out=0 why=1", "out=1 why=5")));
        assert!(!valid(&row.replace("raw=1", "raw=-1")));
        assert!(valid("v=1 side=2 dim=-1 illum=-1 ui=0 theme=-1 clock=-1 new=-1 sensor=-1 raw=0 out=0 why=0"));
        for bad in ["side=0", "sensor=65536", "theme=4", "ui=21", "why=9"] {
            let key = bad.split_once('=').unwrap().0;
            let original = row.split(' ').find(|p| p.split_once('=').unwrap().0 == key).unwrap();
            assert!(!valid(&row.replace(original, bad)));
        }
        assert!(!valid(&format!("{row} other=1")));
    }

    #[test]
    fn media_v3_requires_core_keys_and_aatouch_accepts_both_sum_schemas() {
        let full_v3 = "v=3 src=2 hook=1 changed=1 active=1 state=1 kind=2 rule=6 why=0 input=1 auto=1 tlen=14 pos_ms=179000 dur_ms=180000 rem_ms=1000 rst_ms=-1 key_ms=-1 touch_ms=-1 keys=0 titles=2 dir=0";
        assert_eq!(producer(b"media", full_v3.as_bytes()), Some(true));
        assert_eq!(media_ring_row(&format!("media {full_v3}\n")), Some(full_v3));
        // Missing mandatory `hook` must be rejected by producer/media_ring_row.
        let missing_hook = "v=3 src=2 changed=1 active=1 state=1 kind=2 why=0 input=1 auto=1 keys=1 titles=3 dir=1";
        assert_eq!(producer(b"media", missing_hook.as_bytes()), Some(false));
        assert!(media_ring_row(missing_hook).is_none());

        // Real DanpungAaSide idle/session-end touch summary (both without seq and with seq) AND periodic n= summary.
        assert_eq!(
            producer(b"aatouch", b"v=1 kind=sum count=37 min_x=150 max_x=1905 min_y=300 max_y=1050 rail_hits=1"),
            Some(true)
        );
        assert_eq!(
            producer(b"aatouch", b"v=1 seq=5 kind=sum count=37 min_x=150 max_x=1905 min_y=300 max_y=1050 rail_hits=1"),
            Some(true)
        );
        assert_eq!(
            producer(b"aatouch", b"v=1 seq=4 kind=sum n=30 raw_min=0,0 raw_max=1279,719 out_min=0,0 out_max=1919,1079 den=1280x720 clamp=2"),
            Some(true)
        );
        assert_eq!(
            producer(b"aaside", b"v=2 seq=1 why=4 clim=1 dpi=338"),
            Some(true)
        );
        // DanpungStockCluster stockrestore v=1 (timestamped DanpungLane.note + direct src=stocknavi envelope).
        assert_eq!(
            producer(b"stockrestore", b"v=1 seq=1 why=1 tbt=2 type=8 head=90 n=4 age=12"),
            Some(true)
        );
        assert_eq!(
            producer(b"stockrestore", b"v=1 seq=2 why=2 tbt=3 type=-1 head=0 n=0 age=-1"),
            Some(true)
        );
        assert_eq!(
            producer(b"stockrestore", b"v=1 seq=3 why=1 road=CANARY"),
            Some(false)
        );
        assert!(
            validated_diagnostic(
                b"DanpungLane",
                b"2026-12-10 09:00:00.100 t=1796860800100 up=12345 src=stocknavi stockrestore v=1 seq=1 why=1 tbt=2 type=8 head=90 n=4 age=12"
            )
        );
        assert!(
            validated_diagnostic(
                b"DanpungLane",
                b"src=stocknavi stockrestore v=1 seq=1 why=1 tbt=2 type=8 head=90 n=4 age=12"
            )
        );
    }
}
