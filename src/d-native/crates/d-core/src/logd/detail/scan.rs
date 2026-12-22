// SPDX-License-Identifier: GPL-3.0-or-later
//! Conservative byte scans for capture and export. A possible match goes
//! to the complete rule. Only the full rule may accept a diagnostic row.
use super::{
    at, d6_at, mac_at, possible_name_cut, sepc, serial_at, NAME_T, PRIV, PRIVATE_LABELS, S, SECRET,
    SECRET_P,
};
use crate::logd::records;

const fn export_prefix(prefix: [u8; 3]) -> u32 {
    let [a, b, c] = prefix;
    u32::from_le_bytes([
        a.to_ascii_lowercase(),
        b.to_ascii_lowercase(),
        c.to_ascii_lowercase(),
        0,
    ])
}
const fn export_prefix_slot(prefix: u32) -> usize {
    (prefix.wrapping_mul(0x9e3779b1) >> 24) as usize
}

const EXPORT_PRIVATE: u32 = 1 << 24;
const EXPORT_NAME: u32 = 1 << 25;
const EXPORT_KEY_MASK: u32 = 0x00ff_ffff;

const EXPORT_PRIVATE_LITERALS: &[&[S]] = &[
    records::LOSSLESS_V1,
    records::LOSSLESS_V2,
    &PRIVATE_LABELS,
    &PRIV,
    &SECRET,
    &[
        b"media v=2 ",
        b"btdump",
        b"avwidget",
        b"showdevicechangebroadcast",
        b"name",
        b"description",
        b"ssid",
        b"psk",
        b"pass",
        b"presharedkey",
        b"pre_shared_key",
        b"pre-shared",
        b"wep_key",
        b"sae_",
        b"wlx",
        b"serial",
        b"phone",
    ],
];

const fn add_export_prefix(table: &mut [u32; 256], lead: &[u8], skip: usize, flag: u32) {
    let prefix = export_prefix([lead[skip], lead[skip + 1], lead[skip + 2]]);
    let mut slot = export_prefix_slot(prefix);
    while table[slot] != 0 && table[slot] & EXPORT_KEY_MASK != prefix {
        slot = slot.wrapping_add(1) & 255;
    }
    table[slot] |= prefix | flag;
}

// Each legacy text rule needs at least one of these three-byte prefixes.
const EXPORT_PREFIXES: [u32; 256] = {
    let mut table = [0; 256];
    let mut g = 0;
    while g < EXPORT_PRIVATE_LITERALS.len() {
        let group = EXPORT_PRIVATE_LITERALS[g];
        let mut j = 0;
        while j < group.len() {
            add_export_prefix(&mut table, group[j], 0, EXPORT_PRIVATE);
            j += 1;
        }
        g += 1;
    }
    let mut j = 0;
    while j < SECRET_P.len() {
        add_export_prefix(&mut table, SECRET_P[j], 1, EXPORT_PRIVATE);
        j += 1;
    }
    // Two-byte " (" is checked directly. BTCMService also has name rules outside NAME_T.
    add_export_prefix(&mut table, b"removefactorydevice", 0, EXPORT_NAME);
    add_export_prefix(&mut table, b"; (", 0, EXPORT_NAME);
    let mut i = 0;
    while i < NAME_T.len() {
        let lead = NAME_T[i].3;
        if lead.len() >= 3 {
            add_export_prefix(&mut table, lead, 0, EXPORT_NAME);
        }
        i += 1;
    }
    table
};

fn export_prefix_flags(prefix: u32) -> u32 {
    let mut slot = export_prefix_slot(prefix);
    while let Some(candidate) = EXPORT_PREFIXES.get(slot).filter(|&&key| key != 0) {
        if candidate & EXPORT_KEY_MASK == prefix {
            return candidate & !EXPORT_KEY_MASK;
        }
        slot = slot.wrapping_add(1) & 255;
    }
    0
}

fn export_private_at(line: &[u8]) -> bool {
    let matches = |key: &[u8]| {
        line.get(..key.len())
            .is_some_and(|span| span.eq_ignore_ascii_case(key))
    };
    EXPORT_PRIVATE_LITERALS
        .iter()
        .flat_map(|keys| keys.iter())
        .any(|key| matches(key))
        || SECRET_P.iter().any(|pattern| {
            let literal = pattern.strip_prefix(b"*").unwrap_or(pattern);
            matches(literal.split(|&b| b == b'[').next().unwrap_or(literal))
        })
}

const ASCII_DIGIT: u8 = 1;
const ASCII_HEX: u8 = 2;
const ASCII_WORD: u8 = 4;
const ASCII_B64: u8 = 8;
const ASCII_SPACE: u8 = 16;
const ASCII_CONTROL: u8 = 32;

const EXPORT_ASCII: [u8; 256] = {
    let mut table = [0; 256];
    let mut i = 0;
    while i < table.len() {
        let c = i as u8;
        table[i] = (if c.is_ascii_digit() { ASCII_DIGIT } else { 0 })
            | (if c.is_ascii_hexdigit() { ASCII_HEX } else { 0 })
            | (if c.is_ascii_alphanumeric() || c == b'_' {
                ASCII_WORD
            } else {
                0
            })
            | (if c.is_ascii_alphanumeric() || c == b'+' || c == b'/' {
                ASCII_B64
            } else {
                0
            })
            | (if matches!(c, b' ' | b'\t' | b'\n') {
                ASCII_SPACE
            } else {
                0
            })
            | (if c.is_ascii_control() && c != b'\t' {
                ASCII_CONTROL
            } else {
                0
            });
        i += 1;
    }
    table
};

pub(super) const MASK_NAME: u16 = 1 << 7;
pub(super) const MASK_SERIAL: u16 = 1 << 8;
pub(super) const ALL_MASK_PATTERNS: u16 = (MASK_SERIAL << 1) - 1;

pub(super) fn mask_candidates(word: &[u8], fast: bool) -> u16 {
    if !fast {
        return ALL_MASK_PATTERNS;
    }
    let mut candidates = 0;
    let (mut hex, mut digits) = (0usize, 0usize);
    for (i, &c) in word.iter().enumerate() {
        let flags = EXPORT_ASCII[usize::from(c)];
        if sepc(c) && hex >= 2 {
            candidates |= 1;
        }
        if c == b'*' {
            candidates |= (1 << 1) | (1 << 2) | MASK_NAME;
        }
        if matches!(c, b'x' | b'X') && word.get(i.wrapping_sub(1)) == Some(&b'0') {
            candidates |= 1 << 4;
        }
        if c == b':'
            && word
                .get(i.wrapping_sub(4)..i)
                .is_some_and(|p| p.eq_ignore_ascii_case(b"fe80"))
        {
            candidates |= 1 << 5;
        }
        if c.eq_ignore_ascii_case(&b's') && serial_at(word, i) {
            candidates |= MASK_SERIAL;
        }
        hex = if flags & ASCII_HEX != 0 { hex + 1 } else { 0 };
        digits = if flags & ASCII_DIGIT != 0 {
            digits + 1
        } else {
            0
        };
        if hex >= 16 {
            candidates |= 1 << 3;
        }
        if digits >= 9 {
            candidates |= 1 << 6;
        }
    }
    candidates
}

#[derive(Default)]
pub(super) struct ExportScan {
    pub(super) separator: Option<usize>,
    pub(super) schema: bool,
    pub(super) legacy: bool,
}

/// Small bounded lookahead at a digit-run boundary. The old phone/privacy
/// checks may recognize the tail of a dotted word, including a timestamp.
fn grouped_phone(raw: &[u8], i: usize, sep: u8) -> bool {
    let rest = raw.get(i + 1..).unwrap_or_default();
    let n = rest
        .iter()
        .take(5)
        .take_while(|c| c.is_ascii_digit())
        .count();
    (3..=4).contains(&n)
        && rest.get(n) == Some(&sep)
        && rest
            .get(n + 1..n + 5)
            .is_some_and(|group| group.iter().all(u8::is_ascii_digit))
}

pub(super) fn scan_export(raw: &[u8], edits: &mut Vec<(usize, usize)>) -> ExportScan {
    let mut scan = ExportScan::default();
    let (mut hex, mut digits, mut word, mut base64) = (0usize, 0usize, 0usize, 0usize);
    let (mut dots, mut digit_dashes, mut colons) = (0usize, 0usize, 0usize);
    let (mut token_start, mut token_edit) = (0, false);
    let (mut word_digits, mut possible_name) = (false, false);
    edits.clear();
    for (i, &c) in raw.iter().enumerate() {
        let flags = EXPORT_ASCII[usize::from(c)];
        let next = at(raw, i + 1);
        scan.schema |= c == b'v' && next == b'=';
        if c == b':' {
            if next == b' ' && scan.separator.is_none() {
                scan.separator = Some(i);
            }
            colons += 1;
            scan.legacy |= next == b':'
                || colons >= 7
                || raw
                    .get(i.wrapping_sub(4)..i)
                    .is_some_and(|p| p.eq_ignore_ascii_case(b"fe80"));
        }
        if c == b'.' {
            dots += 1;
            scan.legacy |= dots >= 3;
        }
        if c == b'-' && digits != 0 && next.is_ascii_digit() {
            digit_dashes += 1;
            scan.legacy |= digit_dashes >= 2;
        }
        scan.legacy |= flags & ASCII_CONTROL != 0
            || matches!(c, b'*' | b'+')
            || (c == b'(' && next.is_ascii_digit());
        if flags & ASCII_DIGIT == 0 {
            if (9..=11).contains(&digits) {
                edits.push((i - digits, i));
                token_edit = true;
            }
            if matches!(digits, 2 | 3) && matches!(c, b'.' | b' ') && grouped_phone(raw, i, c) {
                scan.legacy = true;
            }
            digits = 0;
        } else {
            digits += 1;
        }
        if flags & ASCII_SPACE != 0 {
            scan.legacy |= token_edit && i - token_start > 64;
            token_start = i + 1;
            token_edit = false;
        }
        if hex >= 2 && ((c == b' ' && d6_at(raw, i - 2)) || (sepc(c) && mac_at(raw, i - 2))) {
            scan.legacy = true;
        }
        if let Some([second, third]) = raw.get(i + 1..).and_then(|rest| rest.first_chunk::<2>()) {
            let prefix = export_prefix_flags(export_prefix([c, *second, *third]));
            if prefix & EXPORT_PRIVATE != 0 && export_private_at(&raw[i..]) {
                scan.legacy = true;
                scan.schema |= records::LOSSLESS_V1
                    .iter()
                    .chain(records::LOSSLESS_V2)
                    .any(|key| raw[i..].starts_with(key));
            }
            scan.legacy |= c.eq_ignore_ascii_case(&b'p')
                && second.eq_ignore_ascii_case(&b'i')
                && b" =:".contains(third);
            possible_name |= prefix & EXPORT_NAME != 0;
        }
        // Only the first separator matters. A typed candidate still passes
        // through the full validator. If it fails, the complete privacy pass
        // examines the entire line and never consumes the numeric edits.
        if scan.legacy && scan.schema && scan.separator.is_some() {
            return scan;
        }
        possible_name |= c == b' ' && next == b'(';
        hex = if flags & ASCII_HEX != 0 { hex + 1 } else { 0 };
        base64 = if flags & ASCII_B64 != 0 {
            base64 + 1
        } else {
            0
        };
        if flags & ASCII_WORD != 0 {
            word += 1;
            word_digits |= flags & ASCII_DIGIT != 0;
        } else {
            word = 0;
            word_digits = false;
        }
        scan.legacy |= hex >= 12 || base64 >= 40 || (word >= 17 && word_digits);
    }
    if (9..=11).contains(&digits) {
        edits.push((raw.len() - digits, raw.len()));
        token_edit = true;
    }
    scan.legacy |= token_edit && raw.len() - token_start > 64;
    scan.legacy |= possible_name && possible_name_cut(raw);
    scan
}
