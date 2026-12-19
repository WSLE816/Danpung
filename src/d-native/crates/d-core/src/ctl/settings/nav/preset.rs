// SPDX-License-Identifier: GPL-3.0-or-later
//! Schema 1 is deliberately a small, documented TOML profile. No evaluation,
//! path interpolation, external tables, recursive values, or unbounded reads.
use std::fmt::Write;

pub(super) const LIMIT: usize = 8192;
pub(super) const PRESETS: [&str; 2] = [
    include_str!("../../../../../../schema/guidance/preset-1.toml"),
    include_str!("../../../../../../schema/guidance/preset-2.toml"),
];
pub(super) type Result<T> = std::result::Result<T, &'static str>;

struct Field(&'static str, i32, i32, &'static [&'static str]);

// Fields 12..16 are read only to verify legacy r0 snapshots. They never
// reach a runtime policy, a new file or the manager's editing commands.
fn legacy(i: usize) -> bool {
    (12..16).contains(&i)
}

const NEUTRAL: [i32; 4] = [0, 30, 15000, 15500];
// r5 could store this optional table. Only the active, verified snapshot
// may seed the common settings on upgrade. It is never a published AA rule.
const TUNNEL: [i32; 2] = [120, 5];
const FIELDS: [Field; 19] = [
    Field("name_change.mode", 0, 1, &["off", "paired"]),
    Field("name_change.speed_margin_mps", 0, 20, &[]),
    Field("name_change.base_margin_m", 0, 200, &[]),
    Field("name_change.long_from_m", 500, 5000, &[]),
    Field("name_change.long_extra_m", 0, 300, &[]),
    Field("name_change.pair_ms", 100, 3000, &[]),
    Field("name_change.hold_ms", 100, 15000, &[]),
    Field("gap.mode", 0, 2, &["original", "bounded", "until_passed"]),
    Field("gap.max_s", 1, 600, &[]),
    Field("gap.increase", 0, 1, &["original", "confirm"]),
    Field("lanes.min_delta_m", -250, 0, &[]),
    Field("lanes.max_delta_m", 0, 250, &[]),
    Field("arrival.mode", 0, 1, &["original", "on_end"]),
    Field("arrival.within_m", 0, 50, &[]),
    Field("arrival.show_ms", 1000, 15000, &[]),
    Field("arrival.block_ms", 1000, 15500, &[]),
    Field("icons.fork", 0, 1, &["original", "next_66_71"]),
    Field("tunnel.max_s", 0, 600, &[]),
    Field("tunnel.exit_s", 0, 10, &[]),
];

#[derive(Clone, Debug, Eq, PartialEq)]
pub(super) struct Preset {
    pub name: String,
    values: [i32; 19],
}

fn decimal(value: &str) -> Option<i32> {
    let n = value.parse::<i32>().ok()?;
    (n.to_string() == value).then_some(n)
}

fn string(s: &str) -> Option<String> {
    let mut chars = s.strip_prefix('"')?.chars();
    let mut out = String::new();
    while let Some(ch) = chars.next() {
        match ch {
            '"' => {
                let tail = chars.as_str().trim_start_matches([' ', '\t']);
                return (tail.is_empty() || tail.starts_with('#')).then_some(out);
            }
            '\\' => match chars.next()? {
                e @ ('"' | '\\') => out.push(e),
                _ => return None,
            },
            _ => out.push(ch),
        }
    }
    None
}

fn bare(s: &str) -> &str {
    s.split('#').next().unwrap_or("").trim_matches([' ', '\t'])
}

pub(super) fn valid_name(value: &str) -> bool {
    let forbidden = |c: char| {
        c.is_control()
            || matches!(c as u32,
        0xad | 0x600..=0x605 | 0x61c | 0x6dd | 0x70f | 0x890..=0x891 | 0x8e2 | 0x180e
        | 0x200b..=0x200f | 0x2028..=0x202e | 0x2060..=0x206f | 0xfeff | 0xfff9..=0xfffb
        | 0x110bd | 0x110cd | 0x13430..=0x1343f | 0x1bca0..=0x1bca3 | 0x1d173..=0x1d17a
        | 0xe0001 | 0xe0020..=0xe007f)
    };
    !value.is_empty()
        && value.trim() == value
        && value.chars().count() <= 40
        && !value.chars().any(forbidden)
}

impl Preset {
    fn checked(name: String, values: [i32; 19]) -> Result<Self> {
        if !valid_name(&name) {
            return Err("name");
        }
        for (Field(key, min, max, _), value) in FIELDS.iter().zip(&values) {
            if !(*min..=*max).contains(value) {
                return Err(key);
            }
        }
        if values[6] < values[5] {
            return Err("name_change.hold_ms");
        }
        if values[7] == 1 && values[8] > 60 {
            return Err("gap.max_s");
        }
        if !(0..=500).contains(&(values[15] - values[14])) {
            return Err("arrival.block_ms");
        }
        Ok(Self { name, values })
    }

    pub(super) fn parse(raw: &str) -> Result<Self> {
        Self::decode(raw, false)
    }

    pub(super) fn decode(raw: &str, canonical: bool) -> Result<Self> {
        if raw.is_empty() || raw.len() > LIMIT || raw.starts_with('\u{feff}') {
            return Err("file");
        }
        let mut section = "";
        let mut tables: u8 = 0;
        let mut schema = false;
        let mut aa = false;
        let mut name = None;
        let mut values = [None; 19];
        let groups = ["name_change", "gap", "lanes", "arrival", "icons", "tunnel"];
        for line in raw.split_inclusive('\n') {
            let line = line
                .strip_suffix("\r\n")
                .or_else(|| line.strip_suffix('\n'))
                .unwrap_or(line);
            if line.bytes().any(|b| b == 127 || b < 32 && b != b'\t') {
                return Err("syntax");
            }
            let line = line.trim_matches([' ', '\t']);
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            if line.starts_with('[') {
                section = bare(line)
                    .strip_prefix('[')
                    .and_then(|s| s.strip_suffix(']'))
                    .ok_or("table")?;
                let index = groups.iter().position(|g| *g == section).ok_or("table")?;
                if tables & (1 << index) != 0 {
                    return Err("duplicate");
                }
                tables |= 1 << index;
                continue;
            }
            let (key, value) = line.split_once('=').ok_or("syntax")?;
            let key = key.trim_end_matches([' ', '\t']);
            let value = value.trim_start_matches([' ', '\t']);
            if section.is_empty() {
                match key {
                    "schema" if !schema && bare(value) == "1" => schema = true,
                    "target" if !aa && string(value).as_deref() == Some("aa") => aa = true,
                    "name" if name.is_none() => name = Some(string(value).ok_or("name")?),
                    "schema" => return Err("schema"),
                    "target" => return Err("target"),
                    "name" => return Err("name"),
                    _ => return Err("unknown"),
                }
                continue;
            }
            let index = FIELDS
                .iter()
                .position(|f| f.0.split_once('.') == Some((section, key)))
                .ok_or("unknown")?;
            let field = &FIELDS[index];
            if values[index].is_some() {
                return Err(field.0);
            }
            let n = if field.3.is_empty() {
                decimal(bare(value))
            } else {
                let choice = string(value).ok_or(field.0)?;
                field
                    .3
                    .iter()
                    .position(|word| *word == choice)
                    .map(|i| i as i32)
            };
            values[index] = Some(n.ok_or(field.0)?);
        }
        if !schema {
            return Err("schema");
        }
        if !aa {
            return Err("target");
        }
        if tables & (1 << 2) == 0 {
            values[10] = Some(-120);
            values[11] = Some(80);
        }
        let has_legacy = tables & (1 << 3) != 0;
        if !has_legacy {
            for (i, n) in NEUTRAL.iter().enumerate() {
                values[i + 12] = Some(*n);
            }
        }
        if tables & (1 << 5) == 0 {
            values[17..].copy_from_slice(&TUNNEL.map(Some));
        }
        let mut out = [0; 19];
        for ((dst, value), field) in out.iter_mut().zip(values).zip(&FIELDS) {
            *dst = value.ok_or(field.0)?;
        }
        let mut parsed = Self::checked(name.ok_or("name")?, out)?;
        if canonical && parsed.serialize(has_legacy, parsed.prior_tunnel().is_some())? != raw {
            return Err("damaged");
        }
        parsed.values[12..16].copy_from_slice(&NEUTRAL);
        if !canonical {
            parsed.values[17..].copy_from_slice(&TUNNEL);
        }
        Ok(parsed)
    }

    pub(super) fn from_fields(name: String, vector: &str) -> Result<Self> {
        let mut words = vector.split(',');
        let mut out = [0; 19];
        out[17..].copy_from_slice(&TUNNEL);
        for (i, (v, field)) in out[..17].iter_mut().zip(&FIELDS).enumerate() {
            *v = if legacy(i) {
                *NEUTRAL.get(i-12).ok_or(field.0)?
            } else {
                words.next().and_then(decimal).ok_or(field.0)?
            };
        }
        if words.next().is_some() {
            return Err("fields");
        }
        Self::checked(name, out)
    }

    pub(super) fn prior_tunnel(&self) -> Option<(i32, i32)> {
        (self.values[17..] != TUNNEL).then_some((self.values[17], self.values[18]))
    }

    pub(super) fn vector(&self) -> String {
        self.values[..17]
            .iter()
            .enumerate()
            .filter(|(i, _)| !legacy(*i))
            .map(|(_, n)| n.to_string())
            .collect::<Vec<_>>()
            .join(",")
    }

    pub(super) fn encode(&self) -> Result<String> {
        self.serialize(false, false)
    }

    fn serialize(&self, include_legacy: bool, include_tunnel: bool) -> Result<String> {
        let safe = self.name.replace('\\', "\\\\").replace('"', "\\\"");
        let mut out = format!("schema = 1\nname = \"{safe}\"\ntarget = \"aa\"\n");
        let mut previous = "";
        for (i, (field, value)) in FIELDS.iter().zip(self.values).enumerate() {
            if (legacy(i) && !include_legacy) || (i >= 17 && !include_tunnel) {
                continue;
            }
            if let Some((table, key)) = field.0.split_once('.') {
                if table != previous {
                    let _ = writeln!(out, "\n[{table}]");
                    previous = table;
                }
                if field.3.is_empty() {
                    let _ = writeln!(out, "{key} = {value}");
                } else {
                    let label = field.3.get(value as usize).ok_or(field.0)?;
                    let _ = writeln!(out, "{key} = \"{label}\"");
                }
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_old_snapshots_expose_tunnel_limits_for_one_time_migration() {
        let base = Preset::parse(PRESETS[1]).unwrap();
        let raw = base.encode().unwrap();
        assert!(!raw.contains("[tunnel]"));
        for (limit, exit) in [(0, 0), (180, 8), (600, 10)] {
            let custom = format!("{raw}\n[tunnel]\nmax_s = {limit}\nexit_s = {exit}\n");
            let parsed = Preset::decode(&custom, true).unwrap();
            let vector = parsed.vector();
            assert_eq!(parsed.prior_tunnel(), Some((limit, exit)));
            assert_eq!(vector, base.vector());
            assert_eq!(parsed.encode().unwrap(), raw);
            assert_eq!(Preset::parse(&custom).unwrap(), base);
            assert!(Preset::from_fields(base.name.clone(), &format!("{vector},{limit},{exit}")).is_err());
        }
        for invalid in ["", "max_s = 10", "exit_s = 5", "max_s = 601\nexit_s = 0",
                        "max_s = 0\nexit_s = 11", "max_s = 60\nexit_s = 5\n[tunnel]"] {
            assert!(Preset::parse(&format!("{raw}\n[tunnel]\n{invalid}")).is_err());
        }
        assert!(Preset::from_fields(base.name.clone(), &format!("{},60", base.vector())).is_err());
    }

    #[test]
    fn malformed_enum_cannot_be_published() {
        let mut value = Preset::parse(PRESETS[0]).unwrap();
        for n in [-1,i32::MAX] {
            value.values[16] = n;
            assert_eq!(value.encode(), Err("icons.fork"));
        }
    }
}
