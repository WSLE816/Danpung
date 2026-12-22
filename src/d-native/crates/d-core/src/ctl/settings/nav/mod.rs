// SPDX-License-Identifier: GPL-3.0-or-later
//! AA display presets. All writers hold SettingsLock. User files are never
//! consulted on the hot path or automatically applied after an edit.
mod preset;
#[cfg(test)]
mod tests;
use super::{atomic, control, exists, invalid, safe_target, unlink};
use crate::ctl::{collect::filter_usb::Medium, read_app_record};
use crate::prop;
use preset::{valid_name, Preset, Result, LIMIT, PRESETS};
use std::fmt::Write;
use std::{fs, io, path::PathBuf};

const PROPERTY: &str = "sys.danpung.nav";
const ACTIVE: &str = "nav.active";
const ROLLBACK: &str = "nav.rollback";
const MAX_ID: u8 = 26; // two immutable profiles and 24 independent user files
const OFF: &str = "off\n";

fn path(id: u8) -> PathBuf {
    control(&format!("nav.{id:02}.toml"))
}

fn hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        let _ = write!(out, "{b:02x}");
    }
    out
}

fn name(encoded: &str) -> Result<String> {
    if encoded.len() > 320 || !encoded.len().is_multiple_of(2) || !encoded.is_ascii() {
        return Err("name");
    }
    let nibble = |c: u8| match c {
        b'0'..=b'9' => Ok(c - b'0'),
        b'a'..=b'f' => Ok(c - b'a' + 10),
        _ => Err("name"),
    };
    let bytes = encoded.as_bytes().as_chunks::<2>().0.iter()
        .map(|&[hi, lo]| Ok(nibble(hi)? << 4 | nibble(lo)?))
        .collect::<Result<Vec<_>>>()?;
    let value = String::from_utf8(bytes).map_err(|_| "name")?;
    if !valid_name(&value) {
        return Err("name");
    }
    Ok(value)
}

fn id(text: &str) -> Result<u8> {
    text.parse::<u8>()
        .ok()
        .filter(|n| *n <= MAX_ID && n.to_string() == text)
        .ok_or("slot")
}

struct Record {
    id: u8,
    revision: u64,
    fingerprint: String,
    // Fingerprint, persistence and export use the same checked bytes.
    body: String,
    preset: Preset,
}

impl Record {
    fn new(id: u8, revision: u64, preset: Preset) -> Result<Self> {
        let body = preset.encode()?;
        let bytes = format!("{id}:{revision}\n{body}");
        let fingerprint = hex(&d_common::sha256(bytes.as_bytes()));
        Ok(Self { id, revision, fingerprint, body, preset })
    }

    fn encode(&self) -> String {
        format!(
            "# Danpung {} {} {}\n{}",
            self.id,
            self.revision,
            self.fingerprint,
            self.body
        )
    }

    fn decode(raw: &str) -> Result<Self> {
        let (header, body) = raw.split_once('\n').ok_or("damaged")?;
        let mut fields = header
            .strip_prefix("# Danpung ")
            .ok_or("damaged")?
            .split(' ');
        let slot = id(fields.next().ok_or("damaged")?)?;
        let rev = fields
            .next()
            .and_then(|n| n.parse().ok())
            .ok_or("damaged")?;
        // Check original bytes before removing the r0 arrival and r5 tunnel tables. A
        // normalized fingerprint ties the saved file and its active copy together.
        let hash = hex(&d_common::sha256(format!("{slot}:{rev}\n{body}").as_bytes()));
        if slot == 0 || rev == 0 || header != format!("# Danpung {slot} {rev} {hash}") {
            return Err("damaged");
        }
        Self::new(slot, rev, Preset::decode(body, true)?)
    }

    fn load(slot: u8) -> Result<Self> {
        match slot {
            1 | 2 => Self::new(slot, 1, Preset::parse(PRESETS[slot as usize - 1])?),
            3..=MAX_ID => {
                let raw = read_app_record(&path(slot), LIMIT).ok_or("file")?;
                let rec = Self::decode(&raw)?;
                if rec.id == slot {
                    Ok(rec)
                } else {
                    Err("damaged")
                }
            }
            _ => Err("slot"),
        }
    }

    fn checked(slot: &str, digest: &str) -> Result<Self> {
        let rec = Self::load(id(slot)?)?;
        if rec.fingerprint != digest {
            return Err("changed");
        }
        Ok(rec)
    }

    fn value(&self) -> String {
        format!("1.{}.{}", &self.fingerprint[..16], self.preset.vector())
    }

    fn row(&self, label: &str) -> String {
        format!(
            "{} {} {} {} {} {}\n",
            label,
            self.id,
            self.revision,
            self.fingerprint,
            hex(self.preset.name.as_bytes()),
            self.preset.vector()
        )
    }
}

/// A saved draft need not match the active snapshot. Validate each separately.
pub(super) fn backup_record(slot: u8, data: &str) -> bool {
    if slot==0 && data==OFF {return true}
    if data.len()>LIMIT {return false}
    let Ok(r)=Record::decode(data) else {return false};
    if slot!=0 {return (3..=MAX_ID).contains(&slot) && r.id==slot}
    r.id>=3 || Record::load(r.id).is_ok_and(|built_in| built_in.body==r.body && r.revision==1)
}

fn active() -> Result<Option<Record>> {
    let raw = read_app_record(&control(ACTIVE), LIMIT).ok_or("damaged")?;
    if raw == OFF {
        return Ok(None);
    }
    Record::decode(&raw).map(Some)
}

/// Verify the original hash and canonical r5 encoding before carrying over
/// an applied tunnel preference. Ignore saved drafts, OFF and corrupt files.
pub(super) fn prior_tunnel() -> Option<(i32, i32)> {
    active().ok().flatten()?.preset.prior_tunnel()
}

fn snapshot(rec: Option<&Record>) -> String {
    rec.map_or_else(|| OFF.into(), Record::encode)
}

fn publish(record: Option<&Record>) -> io::Result<()> {
    let value = record.map_or_else(String::new, Record::value);
    if value.len() > 91 {
        return Err(invalid());
    }
    if prop::get(PROPERTY)? != value {
        prop::set(PROPERTY, &value)?;
    }
    if prop::get(PROPERTY)? != value {
        return Err(invalid());
    }
    Ok(())
}

pub(super) fn pending() -> bool {
    exists(&control(ROLLBACK))
}

pub(super) fn recover() -> io::Result<()> {
    if !pending() {
        return Ok(());
    }
    let old = read_app_record(&control(ROLLBACK), LIMIT).ok_or_else(invalid)?;
    let prior = if old == OFF {
        None
    } else {
        Some(Record::decode(&old).map_err(|_| invalid())?)
    };
    atomic(&control(ACTIVE), old.as_bytes(), 0o600)?;
    publish(prior.as_ref())?;
    unlink(&control(ROLLBACK))?;
    fs::File::open(control(""))?.sync_all()
}

fn activate(next: Option<&Record>) -> io::Result<()> {
    recover()?;
    let prior = active().ok().flatten();
    atomic(
        &control(ROLLBACK),
        snapshot(prior.as_ref()).as_bytes(),
        0o600,
    )?;
    let change = atomic(&control(ACTIVE), snapshot(next).as_bytes(), 0o600)
        .and_then(|_| publish(next))
        .and_then(|_| unlink(&control(ROLLBACK)));
    if change.is_err() {
        recover()?;
    }
    change?;
    fs::File::open(control(""))?.sync_all()
}

/// Rehydrate volatile Android properties only. A cold boot must never select
/// a default, or promote an edit that the driver has not applied.
pub(super) fn restore_runtime() -> io::Result<()> {
    recover()?;
    publish(active().ok().flatten().as_ref())
}

pub(super) fn install(reset: bool) -> io::Result<()> {
    recover()?;
    if reset || !exists(&control(ACTIVE)) {
        return activate(Some(&Record::load(2).map_err(|_| invalid())?));
    }
    // Keep malformed data for diagnosis. Never silently replace a user's
    // damaged active snapshot with a different filter.
    publish(active().ok().flatten().as_ref())
}

fn list() -> Result<String> {
    let mut out = match active() {
        Ok(Some(record)) => record.row("active"),
        Ok(None) => "off\n".into(),
        Err(_) => "damaged\n".into(),
    };
    for i in 1..=MAX_ID {
        if i > 2 && !exists(&path(i)) {
            continue;
        }
        match Record::load(i) {
            Ok(record) => out.push_str(&record.row("row")),
            Err(_) => {
                let _ = writeln!(out, "bad {i}");
            }
        }
    }
    Ok(out)
}

fn save(dest: &str, digest: &str, p: Preset) -> Result<String> {
    let target = id(dest)?;
    let (slot, rev) = match target {
        0 if digest == "0" => ((3..=MAX_ID).find(|n| !exists(&path(*n))).ok_or("full")?, 1),
        3..=MAX_ID => (
            target,
            Record::checked(dest, digest)?
                .revision
                .checked_add(1)
                .ok_or("revision")?,
        ),
        _ => return Err("readonly"),
    };
    for i in 1..=MAX_ID {
        if i != slot && Record::load(i).is_ok_and(|existing| existing.preset.name == p.name) {
            return Err("duplicate_name");
        }
    }
    let rec = Record::new(slot, rev, p)?;
    let text = rec.encode();
    if Record::decode(&text)?.fingerprint != rec.fingerprint {
        return Err("damaged");
    }
    atomic(&path(slot), text.as_bytes(), 0o600).map_err(|_| "write")?;
    Ok(rec.row("saved"))
}

fn scan() -> Result<String> {
    let usb = Medium::open().map_err(|_| "usb")?;
    let mut out = format!("device {}\n", usb.identity);
    for (index, file) in usb.entries().map_err(|_| "usb")?.into_iter().enumerate() {
        match file.text.as_deref().ok_or("file").and_then(Preset::parse) {
            Ok(p) => {
                let _ = writeln!(
                    out,
                    "usb {} {} {} {}",
                    index + 1,
                    file.digest,
                    hex(p.name.as_bytes()),
                    p.vector()
                );
            }
            Err(key) => {
                let _ = writeln!(out, "invalid {} {} {key}", index + 1, file.label);
            }
        }
    }
    Ok(out)
}

fn execute(args: &[&str]) -> Result<String> {
    match args {
        ["nav-list"] => list(),
        ["nav-edit"] => Ok("parked\n".into()),
        ["nav-scan"] => scan(),
        ["nav-off"] => {
            activate(None).map_err(|_| "write")?;
            Ok("off\n".into())
        }
        ["nav-set", slot, digest] => {
            let record = Record::checked(slot, digest)?;
            activate(Some(&record)).map_err(|_| "write")?;
            Ok(record.row("active"))
        }
        ["nav-save", dest, old, encoded, values] => {
            save(dest, old, Preset::from_fields(name(encoded)?, values)?)
        }
        ["nav-import", index, digest, dest, old, encoded] => {
            let usb = Medium::open().map_err(|_| "usb")?;
            let files = usb.entries().map_err(|_| "usb")?;
            let slot = id(index)?.checked_sub(1).ok_or("slot")? as usize;
            let file = files
                .get(slot)
                .filter(|f| f.digest == *digest)
                .ok_or("changed")?;
            let mut p = Preset::parse(file.text.as_deref().ok_or("file")?)?;
            p.name = name(encoded)?;
            if Medium::open().map_err(|_| "usb")?.identity != usb.identity {
                return Err("changed");
            }
            save(dest, old, p)
        }
        ["nav-export", slot, digest, device] => {
            let rec = Record::checked(slot, digest)?;
            let usb = Medium::open().map_err(|_| "usb")?;
            if usb.identity != *device {
                return Err("changed");
            }
            let file = usb
                .export(rec.id, &rec.body)
                .map_err(|_| "export")?;
            Ok(format!("exported {file}\n"))
        }
        ["nav-delete", slot, digest, permission] => {
            let rec = Record::checked(slot, digest)?;
            if rec.id <= 2 {
                return Err("readonly");
            }
            let selected = active()?.filter(|a| a.id == rec.id);
            if *permission != selected.as_ref().map_or("0", |a| a.fingerprint.as_str()) {
                return Err("changed");
            }
            let path = path(rec.id);
            safe_target(&path).map_err(|_| "file")?;
            if selected.is_some() {
                activate(None).map_err(|_| "write")?;
            }
            if fs::remove_file(path).is_err() {
                if let Some(prior) = selected.as_ref() {
                    activate(Some(prior)).map_err(|_| "write")?;
                }
                return Err("write");
            }
            Ok("deleted\n".into())
        }
        _ => Err("command"),
    }
}

/// The preview uses the confirmed active snapshot, never an edited file in
/// the same slot. Only numeric rules leave the controller, no names or TOML.
pub(in crate::ctl) fn summary() -> String {
    match active() {
        Ok(Some(r)) if prop::get(PROPERTY).ok().as_deref() == Some(&r.value()) => format!(
            "nav_filter=on\nnav_slot={}\nnav_revision={}\nnav_preview={}",
            r.id, r.revision, r.preset.vector()
        ),
        Ok(None) if prop::get(PROPERTY).is_ok_and(|s| s.is_empty()) => {
            "nav_filter=off\nnav_slot=0\nnav_revision=0".into()
        }
        _ => "nav_filter=damaged\nnav_slot=0\nnav_revision=0".into(),
    }
}

pub(super) fn run(args: &[&str]) -> i32 {
    let result = if !matches!(args, ["nav-list" | "nav-off"]) && !crate::startup::parked() {
        Err("park")
    } else {
        execute(args)
    };
    match result {
        Ok(body) if body.len() <= 15500 => {
            reply_raw!("nav=1\n{body}end=ok\n");
            0
        }
        other => {
            replyln!("naverr={}", other.err().unwrap_or("full"));
            1
        }
    }
}
