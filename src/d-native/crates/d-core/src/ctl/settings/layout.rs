// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::io::Read;
use std::os::unix::fs::MetadataExt;

const AA_FILES: [&str; 4] = ["cc.layout", "cc.preset.1", "cc.preset.2", "cc.preset.3"];
// Never derive a filesystem path directly from a command or an imported backup.
pub(super) const VARIANTS: &[(&str, &str)] = &[
    ("cc_split", "cc.split"),
    ("cc_winter", "cc.winter"),
    ("cc_summer", "cc.summer"),
    ("cc_split_winter", "cc.split.winter"),
    ("cc_split_summer", "cc.split.summer"),
    ("cpcc_winter", "cpcc.winter"),
    ("cpcc_summer", "cpcc.summer"),
];

pub(super) fn variant(slot: &str, value: &str) -> i32 {
    // Older seasonal records are retained for backup compatibility only.
    let Some(&(_, name)) = VARIANTS.iter().find(|&&(key, _)| key == slot && key == "cc_split") else {
        return refuse("등록되지 않은 공조 배치입니다.");
    };
    if value != "absent" && !layout_valid(name, value) {
        return refuse("공조 배치를 확인하세요.");
    }
    if layout_write(name, value).is_err() {
        return refuse("공조 배치를 저장할 수 없습니다.");
    }
    replyln!("다음 연결에서 공조 배치를 적용합니다.");
    0
}
const AA_FILE_SIZE: usize = MAX_AA_LAYOUT + 2;
const RECEIPT_SIZE: usize = 1024;
const RECEIPT: &str = "cc.layout.rollback";
const ROW: &str = "aa_layout=";
pub(super) const ROLLBACK_HEADER: &str = "op=set\naa_layout_rollback=1\n";

fn directory(p: &Path, owned: bool) -> io::Result<()> {
    let dir = p.parent().ok_or_else(invalid)?;
    if dir.ancestors().any(Path::is_symlink) {
        return Err(invalid());
    }
    let m = fs::symlink_metadata(dir)?;
    if !m.is_dir() || (owned && (m.uid() != 0 || m.mode() & 0o022 != 0)) {
        return Err(invalid());
    }
    Ok(())
}

fn metadata_valid(m: &fs::Metadata, max: usize, owned: bool) -> bool {
    m.is_file() && m.len() <= max as u64 && (!owned || (m.uid() == 0 && m.mode() & 0o022 == 0))
}

fn read(p: &Path, max: usize, owned: bool) -> io::Result<String> {
    directory(p, owned)?;
    if !metadata_valid(&fs::symlink_metadata(p)?, max, owned) {
        return Err(invalid());
    }
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(super::super::NOFOLLOW | 0x800) // O_NONBLOCK also avoids opening a FIFO for reading.
        .open(p)?;
    let opened = file.metadata()?;
    let named = fs::symlink_metadata(p)?;
    if !metadata_valid(&opened, max, owned)
        || !metadata_valid(&named, max, owned)
        || (opened.dev(), opened.ino()) != (named.dev(), named.ino())
    {
        return Err(invalid());
    }
    let mut raw = String::new();
    file.take((max + 1) as u64).read_to_string(&mut raw)?;
    if raw.len() > max {
        return Err(invalid());
    }
    Ok(raw)
}

fn safe_write_target(p: &Path, max: usize) -> io::Result<()> {
    directory(p, true)?;
    match fs::symlink_metadata(p) {
        Ok(m) if metadata_valid(&m, max, true) && m.mode() & 0o200 != 0 => Ok(()),
        Ok(_) => Err(invalid()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}

pub(super) fn read_aa(name: &str, owned: bool) -> io::Result<String> {
    read(&control(name), AA_FILE_SIZE, owned)
}

pub(super) fn safe_aa_target(name: &str) -> io::Result<()> {
    safe_write_target(&control(name), AA_FILE_SIZE)
}

pub(super) fn aa_value<'a>(name: &str, raw: &'a str) -> Option<&'a str> {
    if name == "cc.layout" {
        Some(
            raw.strip_suffix('\n')
                .map_or(raw, |line| line.strip_suffix('\r').unwrap_or(line)),
        )
    } else {
        raw.strip_suffix('\n')
    }
}

pub(super) fn previous_current() -> String {
    read_aa("cc.layout", true)
        .ok()
        .and_then(|raw| {
            let value = aa_value("cc.layout", &raw)?;
            normalize_aa_layout(value)?;
            Some(value.to_owned())
        })
        .unwrap_or_else(|| "absent".into())
}

pub(super) fn restore_current(value: &str) -> io::Result<()> {
    if matches!(value, "absent" | "" | "1") {
        return layout_write("cc.layout", "1");
    }
    safe_aa_target("cc.layout")?;
    normalize_aa_layout(value).ok_or_else(invalid)?;
    atomic(
        &control("cc.layout"),
        format!("{value}\n").as_bytes(),
        0o644,
    )
}

pub(super) struct Migration {
    name: &'static str,
    original: String,
    canonical: String,
}

impl Migration {
    fn from_file(name: &'static str, original: String) -> Option<Self> {
        let value = aa_value(name, &original)?;
        let canonical = normalize_aa_layout(value)?;
        if canonical == value {
            return None;
        }
        let canonical = format!("{canonical}\n");
        Some(Self {
            name,
            canonical,
            original,
        })
    }

    fn encode(&self, log: &mut String) -> io::Result<()> {
        let value = aa_value(self.name, &self.original).ok_or_else(invalid)?;
        let ending = match self.original.strip_prefix(value).ok_or_else(invalid)? {
            "\n" => "lf",
            "\r\n" => "crlf",
            "" => "none",
            _ => return Err(invalid()),
        };
        use std::fmt::Write as _;
        writeln!(log, "{ROW}{}|{ending}|{value}", self.name).map_err(|_| invalid())
    }

    fn replace(&self, before: &str, after: &str) -> io::Result<()> {
        // A retry, a user edit, a missing file, or an unsafe target can never be overwritten.
        match read_aa(self.name, true) {
            Ok(current) if current == before => {
                safe_aa_target(self.name)?;
                atomic(&control(self.name), after.as_bytes(), 0o644)
            }
            _ => Ok(()),
        }
    }
}

fn decode(log: &str) -> io::Result<Vec<Migration>> {
    let mut rows = Vec::<Migration>::new();
    for row in log.lines().filter_map(|line| line.strip_prefix(ROW)) {
        let (name, rest) = row.split_once('|').ok_or_else(invalid)?;
        let (ending, value) = rest.split_once('|').ok_or_else(invalid)?;
        let &name = AA_FILES
            .iter()
            .find(|&&file| file == name)
            .ok_or_else(invalid)?;
        if rows.iter().any(|migration| migration.name == name) {
            return Err(invalid());
        }
        let suffix = match (name, ending) {
            (_, "lf") => "\n",
            ("cc.layout", "crlf") => "\r\n",
            ("cc.layout", "none") => "",
            _ => return Err(invalid()),
        };
        rows.push(Migration::from_file(name, format!("{value}{suffix}")).ok_or_else(invalid)?);
    }
    Ok(rows)
}

fn decode_receipt(raw: &str) -> io::Result<Vec<Migration>> {
    let rows = raw.strip_prefix(ROLLBACK_HEADER).ok_or_else(invalid)?;
    if rows.is_empty() || !rows.ends_with('\n') || rows.lines().any(|row| !row.starts_with(ROW)) {
        return Err(invalid());
    }
    decode(rows)
}

pub(super) fn pending_migrations() -> Vec<Migration> {
    AA_FILES
        .into_iter()
        .filter_map(|name| {
            safe_aa_target(name).ok()?;
            Migration::from_file(name, read_aa(name, true).ok()?)
        })
        .collect()
}

pub(super) fn encode(log: &mut String, migrations: &[Migration]) -> io::Result<()> {
    migrations.iter().try_for_each(|migration| migration.encode(log))
}

pub(super) fn migrate(migrations: &[Migration]) -> io::Result<()> {
    if migrations.is_empty() {
        return Ok(());
    }
    // The transient settings journal remains the crash authority. Keep these original bytes
    // after a successful install too, for an intentional downgrade using the same recovery path.
    let path = control(RECEIPT);
    let mut receipt = match read(&path, RECEIPT_SIZE, true) {
        Ok(raw) => decode_receipt(&raw)?,
        Err(e) if e.kind() == io::ErrorKind::NotFound => Vec::new(),
        Err(e) => return Err(e),
    };
    receipt.retain(|old| !migrations.iter().any(|new| old.name == new.name));
    let mut log = ROLLBACK_HEADER.to_owned();
    encode(&mut log, &receipt)?;
    encode(&mut log, migrations)?;
    safe_write_target(&path, RECEIPT_SIZE)?;
    atomic(&path, log.as_bytes(), 0o600)?;
    for migration in migrations {
        // A read-only setting can still be used via its normalized in-memory value.
        let _ = migration.replace(&migration.original, &migration.canonical);
    }
    Ok(())
}

pub(super) fn rollback(log: &str) -> io::Result<()> {
    restore(&decode(log)?)
}

fn restore(migrations: &[Migration]) -> io::Result<()> {
    for migration in migrations {
        migration.replace(&migration.canonical, &migration.original)?;
    }
    Ok(())
}

pub(super) fn replay_receipt(ledger: &Path) -> io::Result<()> {
    restore(&decode_receipt(&read(ledger, RECEIPT_SIZE, true)?)?)
}
