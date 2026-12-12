//! DANPUNG_LP_MANIFEST_V2: a small role-bound 4 KiB slot plus one external table.
//!
//! The slot stamped into each executable carries only
//! `build=`, `version=`, `role=`, `table=` and `table_sha256=`. The rows live in
//! `files/lp/manifest-{dex,native}.txt`, so a DEX-only change never alters the
//! native porter bytes (and therefore its NEMESIS chain key), and vice versa.
//! The table is opened once through a single `O_NOFOLLOW` descriptor, hashed in
//! memory, and the very same buffer is parsed (no second open, no TOCTOU).
use std::io;
use std::path::Path;

pub const SLOT_SIZE: usize = 4096;
pub const PREFIX_SIZE: usize = 23;
/// Generous bound for legacy `asmso` rows; the vehicle tables are a few KiB.
pub const MAX_TABLE: usize = 64 * 1024;

#[allow(dead_code)]
pub struct Manifest {
    pub build: String,
    pub version: String,
    /// Data rows only (header removed), each terminated by `\n`.
    pub rows: String,
}

fn hex_ok(s: &str, len: usize) -> bool {
    s.len() == len && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn value_ok(s: &str) -> bool {
    !s.is_empty() && s.len() <= 96 && s.bytes().all(|b| b.is_ascii_graphic() && b != b'|' && b != b'=')
}

/// Slot alphabet, identical to tools/package_format.py `[^\n!-~]`: LF plus printable ASCII without
/// space. `str::lines()` alone would accept a CRLF stamp that the host validator rejects.
fn slot_byte_ok(b: u8) -> bool {
    b == b'\n' || b.is_ascii_graphic()
}

/// Table row count, identical to the host `rows=\d+` (`usize::from_str` alone also accepts `+`).
fn row_count(s: &str) -> Result<usize, String> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return Err("invalid manifest table row count".into());
    }
    s.parse().map_err(|_| "invalid manifest table row count".into())
}

fn field<'a>(line: Option<&'a str>, key: &str) -> Result<&'a str, String> {
    line.and_then(|l| l.strip_prefix(key))
        .and_then(|l| l.strip_prefix('='))
        .ok_or_else(|| format!("manifest field {key} missing or out of order"))
}

fn lower_hex(data: &[u8]) -> String {
    const DIGITS: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(data.len() * 2);
    for byte in data {
        out.push(DIGITS[(byte >> 4) as usize] as char);
        out.push(DIGITS[(byte & 15) as usize] as char);
    }
    out
}

/// Parse the stamped slot body (text after the sentinel up to the first NUL),
/// then read, authenticate and parse the role's external table.
pub fn load(
    slot_text: &str,
    role: &str,
    table: &str,
    row_kinds: &[&str],
    read: impl Fn(&Path, usize) -> io::Result<Vec<u8>>,
    sha256: impl Fn(&[u8]) -> [u8; 32],
) -> Result<Manifest, String> {
    if !slot_text.starts_with("build=") || !slot_text.ends_with('\n') {
        return Err("unstamped or incomplete package manifest".into());
    }
    if !slot_text.bytes().all(slot_byte_ok) {
        return Err("package manifest must be LF-separated printable ASCII".into());
    }
    // LF only, exactly like tools/package_format.py parse_lp_slot (the final LF was checked above).
    let mut lines = slot_text[..slot_text.len() - 1].split('\n');
    let build = field(lines.next(), "build")?;
    let version = field(lines.next(), "version")?;
    let slot_role = field(lines.next(), "role")?;
    let slot_table = field(lines.next(), "table")?;
    let digest = field(lines.next(), "table_sha256")?;
    if lines.next().is_some() || !value_ok(build) || !value_ok(version) || !hex_ok(digest, 64) {
        return Err("invalid package manifest header".into());
    }
    if slot_role != role || slot_table != table {
        return Err("package manifest role or table mismatch".into());
    }
    let raw = read(Path::new(table), MAX_TABLE).map_err(|e| format!("manifest table unreadable: {e}"))?;
    if lower_hex(&sha256(&raw)) != digest {
        return Err("manifest table digest mismatch".into());
    }
    let text = std::str::from_utf8(&raw).map_err(|_| "invalid manifest table encoding")?;
    if !text.ends_with('\n') || !text.bytes().all(|b| b == b'\n' || b.is_ascii_graphic() || b == b' ') {
        return Err("invalid manifest table encoding".into());
    }
    let mut lines = text[..text.len() - 1].split('\n').peekable();
    if field(lines.next(), "lp-table")? != "2"
        || field(lines.next(), "role")? != role
        || field(lines.next(), "build")? != build
        || field(lines.next(), "version")? != version
    {
        return Err("manifest table header mismatch".into());
    }
    let count = row_count(field(lines.next(), "rows")?)?;
    if role == "danpung" {
        if let Some(line) = lines.peek().copied() {
            if let Some(pack) = line.strip_prefix("porter-pack=") {
                if !hex_ok(pack, 64) {
                    return Err("invalid manifest table porter pack".into());
                }
                lines.next();
            }
        }
    }
    let mut rows = String::with_capacity(text.len());
    let mut seen = 0usize;
    for line in lines {
        let kind = line.split('|').next().unwrap_or("");
        if !line.contains('|') || !row_kinds.contains(&kind) {
            return Err("invalid manifest table row".into());
        }
        rows.push_str(line);
        rows.push('\n');
        seen += 1;
    }
    if seen != count {
        return Err("manifest table row count mismatch".into());
    }
    Ok(Manifest { build: build.to_owned(), version: version.to_owned(), rows })
}

#[cfg(test)]
mod tests {
    use super::*;

    // Shared with tests/porting/test_lp_manifest_symmetry.py, which runs these exact literals through
    // tools/package_format.py. Placeholders: @D = 64 lowercase hex, @U = 64 uppercase hex,
    // @L = 96-byte value; table vectors get the real table digest in a fixed b1/v1 danpung slot.
    const SLOT_VECTORS: &[(bool, &str)] = &[
        (true, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (true, "build=@L\nversion=0.9.7.2\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\r\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\r\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\r\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\r\n"),
        (false, "build=b1\rversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b 1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v\t1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b\x7f1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b\x011\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b\u{e9}\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D"),
        (false, "build=b1\nversion=v1\ntable=files/lp/manifest-dex.txt\nrole=danpung\ntable_sha256=@D\n"),
        (false, "build=b1\nversion\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=@Ly\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b|1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v=1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v1\nrole=native-porter\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-native.txt\ntable_sha256=@D\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@U\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@Da\n"),
        (false, "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\nextra=1\n"),
        (false, "version=v1\nbuild=b1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256=@D\n"),
    ];
    const TABLE_VECTORS: &[(bool, &str)] = &[
        (true, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=1\nodex|HKMC_GPM|a|b|/x|c\n"),
        (true, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=0\n"),
        (true, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=01\nso|a b|c\n"),
        (true, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=0\nporter-pack=@D\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=1\nodex|a|b\r\n"),
        (false, "lp-table=2\r\nrole=danpung\nbuild=b1\nversion=v1\nrows=0\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=+1\nodex|a|b\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=-0\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows= 1\nodex|a|b\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=2\nodex|a|b\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=1\ndex|a|b\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=1\nodex\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=1\nodex|a\tb\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=1\nodex|a|b\n\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=1\nodex|a|b"),
        (false, "lp-table=2\nrole=danpung\nbuild=b2\nversion=v1\nrows=0\n"),
        (false, "lp-table=2\nrole=native-porter\nbuild=b1\nversion=v1\nrows=0\n"),
        (false, "lp-table=3\nrole=danpung\nbuild=b1\nversion=v1\nrows=0\n"),
        (false, "lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows=0\nporter-pack=@U\n"),
    ];
    const ROLE: &str = "danpung";
    const TABLE: &str = "files/lp/manifest-dex.txt";
    const KINDS: &[&str] = &["odex", "so", "asmso"];

    fn expand(text: &str) -> String {
        text.replace("@D", &"0123456789abcdef".repeat(4))
            .replace("@U", &"0123456789ABCDEF".repeat(4))
            .replace("@L", &"x".repeat(96))
    }

    fn unreadable(_: &Path, _: usize) -> io::Result<Vec<u8>> {
        Err(io::Error::new(io::ErrorKind::NotFound, "absent"))
    }

    #[test]
    fn slot_vectors_match_host_validator() {
        for (accepted, raw) in SLOT_VECTORS {
            let slot = expand(raw);
            // An accepted slot reaches the table read, which this test makes fail on purpose.
            let error = load(&slot, ROLE, TABLE, KINDS, unreadable, crate::assembly_slots::sha256)
                .err()
                .unwrap_or_default();
            assert_eq!(error.starts_with("manifest table unreadable"), *accepted, "{slot:?}: {error}");
        }
    }

    #[test]
    fn table_vectors_match_host_validator() {
        for (accepted, raw) in TABLE_VECTORS {
            let table = expand(raw).into_bytes();
            let digest = lower_hex(&crate::assembly_slots::sha256(&table));
            let slot = format!("build=b1\nversion=v1\nrole={ROLE}\ntable={TABLE}\ntable_sha256={digest}\n");
            let read = |path: &Path, max: usize| {
                assert_eq!((path, max), (Path::new(TABLE), MAX_TABLE));
                Ok(table.clone())
            };
            let result = load(&slot, ROLE, TABLE, KINDS, read, crate::assembly_slots::sha256);
            assert_eq!(result.is_ok(), *accepted, "{raw:?}: {:?}", result.err());
        }
    }

    #[test]
    fn carriage_return_and_signed_row_count_are_rejected_with_reason() {
        let slot = expand(SLOT_VECTORS[2].1);
        let error = load(&slot, ROLE, TABLE, KINDS, unreadable, crate::assembly_slots::sha256).err();
        assert_eq!(error.as_deref(), Some("package manifest must be LF-separated printable ASCII"));
        assert_eq!(row_count("+1"), Err("invalid manifest table row count".into()));
        assert_eq!(row_count("007"), Ok(7));
        assert!(row_count("99999999999999999999999").is_err());
    }
}
