// SPDX-License-Identifier: GPL-3.0-or-later
//! Versioned, bounded settings snapshot. Only schema keys, known layouts and
//! validated navigation records cross the USB boundary. No user-supplied path.
//! All operations including compare-and-apply run under SettingsLock.
use super::*;
use crate::ctl::{collect::filter_usb::Medium, read_app_record};
use std::fmt::Write as _;

const LIMIT: usize = 256 * 1024;
const PENDING: &str = "settings.restore";
const UNDO: &str = "settings.undo";
const LANGUAGE: &str = "language";
const ACTIVE: &str = "nav.active";
type Snapshot = std::collections::BTreeMap<String, String>;

fn digest(data: &str) -> String {
    let mut s = String::with_capacity(64);
    for b in d_common::sha256(data.as_bytes()) {
        let _ = write!(s, "{b:02x}");
    }
    s
}
fn portable(k: &str) -> bool {
    // Logging, experimental preferences and the boot confirmation opt-in stay local.
    !DEV_ONLY.contains(&k) && !matches!(k, "log" | "boot_confirm")
}
fn layout_names() -> impl Iterator<Item = &'static str> {
    [
        "cc.layout",
        "cpcc.layout",
        "cc.preset.1",
        "cc.preset.2",
        "cc.preset.3",
        "cpcc.preset.1",
        "cpcc.preset.2",
        "cpcc.preset.3",
    ]
    .into_iter()
    .chain(layout::VARIANTS.iter().map(|&(_, name)| name))
}
fn routes() -> impl Iterator<Item = (u8, String)> {
    std::iter::once((0, ACTIVE.into())).chain((3..=26).map(|i| (i, format!("nav.{i:02}.toml"))))
}
fn language(s: &str) -> bool {
    matches!(s, "ko" | "en" | "auto")
}

fn validate(s: &Snapshot) -> io::Result<()> {
    let mut count = 1;
    if !s.get(LANGUAGE).is_some_and(|v| language(v)) {
        return Err(invalid());
    }
    for key in public().map(|i| i.key).filter(|k| portable(k)) {
        if !s.get(key).is_some_and(|v| valid(key, v)) {
            return Err(invalid());
        }
        count += 1;
    }
    for name in layout_names() {
        let value = s.get(name).ok_or_else(invalid)?;
        if !(value.is_empty() || value.len() <= 200 && layout_valid(name, value)) {
            return Err(invalid());
        }
        count += 1;
    }
    for (slot, name) in routes() {
        let value = s.get(&name).ok_or_else(invalid)?;
        if !(slot != 0 && value.is_empty() || nav::backup_record(slot, value)) {
            return Err(invalid());
        }
        count += 1;
    }
    if count != s.len() {
        return Err(invalid());
    }
    Ok(())
}

fn capture(lang: &str) -> io::Result<Snapshot> {
    let mut s = Snapshot::new();
    s.insert(LANGUAGE.into(), lang.into());
    for (key, value) in load()?.0 {
        if portable(key) {
            s.insert(key.into(), value);
        }
    }
    for name in layout_names() {
        let file = control(name);
        safe_target(&file)?;
        let val = if exists(&file) {
            let raw = read_app_record(&file, 204).ok_or_else(invalid)?;
            let v = raw
                .strip_suffix('\n')
                .unwrap_or(&raw)
                .trim_end_matches('\r');
            if name.starts_with("cc.") {
                normalize_aa_layout(v).ok_or_else(invalid)?.into_owned()
            } else {
                v.into()
            }
        } else {
            String::new()
        };
        s.insert(name.into(), val);
    }
    for (slot, name) in routes() {
        let file = control(&name);
        safe_target(&file)?;
        let val = if slot == 0 || exists(&file) {
            read_app_record(&file, 8192).ok_or_else(invalid)?
        } else {
            String::new()
        };
        s.insert(name, val);
    }
    validate(&s)?;
    Ok(s)
}

// Length prefixes allow TOML user records without escaping or handling an untrusted ZIP.
fn encode(s: &Snapshot) -> String {
    let mut raw = String::new();
    for (name, value) in s {
        let _ = writeln!(raw, "{name} {}", value.len());
        raw.push_str(value);
        raw.push('\n');
    }
    format!("DANPUNG-SETTINGS-1 {}\n{raw}", digest(&raw))
}
fn decode(data: &str) -> io::Result<Snapshot> {
    if data.len() > LIMIT {
        return Err(invalid());
    }
    let (header, mut raw) = data.split_once('\n').ok_or_else(invalid)?;
    if header.strip_prefix("DANPUNG-SETTINGS-1 ") != Some(digest(raw).as_str()) {
        return Err(invalid());
    }
    let mut out = Snapshot::new();
    while !raw.is_empty() {
        let (info, rest) = raw.split_once('\n').ok_or_else(invalid)?;
        let (key, len) = info.split_once(' ').ok_or_else(invalid)?;
        if key.len() > 32 || out.len() >= 96 {
            return Err(invalid());
        }
        let n = number(len, 8192).ok_or_else(invalid)? as usize;
        let value = rest.get(..n).ok_or_else(invalid)?;
        if out.insert(key.into(), value.into()).is_some() {
            return Err(invalid());
        }
        raw = rest
            .get(n..)
            .and_then(|r| r.strip_prefix('\n'))
            .ok_or_else(invalid)?;
    }
    // r0 stored these two switches together. Verify the original digest and
    // field framing before migration, then discard only this exact legacy pair.
    match (out.remove("cc_season").as_deref(), out.remove("cc_smart").as_deref()) {
        (None, None) | (Some("on" | "off"), Some("on" | "off")) => {}
        _ => return Err(invalid()),
    }
    // Verify the original snapshot before adding newly introduced keys.
    // Older cars requested both climate channels and did not claim map keys.
    for field in [schema::PROJECTION_CLIMATE, schema::KNOB_FOCUS] {
        out.entry(field.key.into()).or_insert_with(|| field.default.into());
    }
    validate(&out)?;
    Ok(out)
}
// Test the exact write preconditions before publishing the recovery record.
// A valid but read-only AA layout must never lock out other preference changes.
fn check_targets() -> io::Result<()> {
    transaction::check_gate_targets()?;
    for key in [CONF, UNDO, PENDING] {
        safe_target(&control(key))?;
    }
    for name in layout_names() {
        check_layout_target(name)?;
    }
    for (_, name) in routes() {
        safe_target(&control(&name))?;
    }
    Ok(())
}
fn apply(s: &Snapshot) -> io::Result<()> {
    validate(s)?;
    check_targets()?;
    let (conf, _) = load()?;
    // Release unneeded slots before allocating temporary files. In particular
    // a rollback can free newly imported drafts even when storage is tight.
    for (_, name) in routes() {
        if s[&name].is_empty() {
            unlink(&control(&name))?;
        }
    }
    for name in layout_names() {
        if s[name].is_empty() || (name == "cc.layout" && s[name] == "1") {
            layout_write(name, "absent")?;
        }
    }
    for name in layout_names() {
        let val = &s[name];
        if !val.is_empty()
            && !(name == "cc.layout" && val == "1")
            && read_app_record(&control(name), 204).as_deref() != Some(&format!("{val}\n"))
        {
            layout_write(name, val)?;
        }
    }
    for (_, name) in routes() {
        let val = &s[&name];
        if !val.is_empty() {
            let p = control(&name);
            if read_app_record(&p, 8192).as_ref() != Some(val) {
                atomic(&p, val.as_bytes(), 0o600)?;
            }
        }
    }
    nav::restore_runtime()?;
    apply_preferences(conf, s)
}

fn apply_preferences(mut conf: Config, s: &Snapshot) -> io::Result<()> {
    for item in public().filter(|item| portable(item.key)) {
        let val = &s[item.key];
        conf.insert(item.key, val.clone());
        let raw = stored(val);
        if prop::get(item.property)? != raw {
            prop::set(item.property, raw)?;
        }
        if prop::get(item.property)? != raw {
            return Err(invalid());
        }
    }
    transaction::restore_climate(&conf)?;
    atomic(&control(CONF), conf_bytes(&conf).as_bytes(), 0o644)
}

pub(super) fn pending() -> bool {
    exists(&control(PENDING))
}
fn local(name: &str) -> io::Result<Snapshot> {
    decode(&read_app_record(&control(name), LIMIT).ok_or_else(invalid)?)
}
pub(super) fn recover() -> io::Result<()> {
    if !pending() {
        return Ok(());
    }
    apply(&local(PENDING)?)?;
    unlink(&control(PENDING))?;
    fs::File::open(control(""))?.sync_all()
}
fn restore(current: &Snapshot, next: &Snapshot) -> io::Result<()> {
    check_targets()?;
    atomic(&control(PENDING), encode(current).as_bytes(), 0o600)?;
    // Rename commits the entire group and retains the old snapshot for one undo.
    let result = apply(next).and_then(|_| fs::rename(control(PENDING), control(UNDO)));
    if result.is_err() {
        recover()?;
    }
    result?;
    fs::File::open(control(""))?.sync_all()
}

fn preview(old: &Snapshot, new: &Snapshot, binding: &str) -> (String, String) {
    let proof = digest(&format!(
        "{}:{}:{}",
        binding,
        digest(&encode(old)),
        digest(&encode(new))
    ));
    let mut note = format!("preview {proof}\n");
    for (k, v) in new {
        let was = &old[k];
        if v == was {
            continue;
        }
        if configured(k).is_some() || k == LANGUAGE {
            let _ = writeln!(note, "change {k} {was} {v}");
        } else {
            let action = if v.is_empty() {
                "remove"
            } else if was.is_empty() {
                "add"
            } else {
                "replace"
            };
            let _ = writeln!(note, "file {k} {action}");
        }
    }
    (proof, note)
}
fn usb() -> Result<Medium, &'static str> {
    Medium::open().map_err(|_| "usb")
}
fn execute(a: &[&str]) -> Result<String, &'static str> {
    if !crate::startup::parked() {
        return Err("park");
    }
    let (&lang, cmd) = a.split_last().ok_or("format")?;
    if !language(lang) {
        return Err("format");
    }
    if cmd == ["backup-list"] {
        let slots = usb()?.backups().map_err(|_| "usb")?;
        let mut s = String::new();
        for n in slots.into_iter().rev() {
            let _ = writeln!(s, "slot {n}");
        }
        return Ok(s);
    }
    let current = capture(lang).map_err(|_| "local")?;
    if cmd == ["backup-save"] {
        let file = usb()?
            .save_backup(&encode(&current), LIMIT)
            .map_err(|_| "usb")?;
        return Ok(format!("saved {file}\n"));
    }
    let (next, binding, expected) = match cmd {
        ["backup-undo-preview"] | ["backup-undo", _] => (
            local(UNDO).map_err(|_| "undo")?,
            String::from("undo"),
            cmd.get(1),
        ),
        ["backup-preview", key] | ["backup-restore", key, _] => {
            let id = number(key, 99).filter(|x| *x > 0).ok_or("slot")? as u8;
            let drive = usb()?;
            let body = drive.backup(id, LIMIT).map_err(|_| "usb")?;
            (
                decode(&body).map_err(|_| "damaged")?,
                format!("{}-{id}", drive.identity),
                cmd.get(2),
            )
        }
        _ => return Err("format"),
    };
    let (proof, summary) = preview(&current, &next, &binding);
    let Some(token) = expected else {
        return Ok(summary);
    };
    if **token != proof {
        return Err("changed");
    }
    if !crate::startup::parked() {
        return Err("park");
    }
    if (0..2).contains(&super::super::state::free_mib()) {
        return Err("space");
    }
    restore(&current, &next).map_err(|_| "write")?;
    Ok(format!("restored {}\n", next[LANGUAGE]))
}

pub(super) fn run(a: &[&str]) -> i32 {
    match execute(a) {
        Ok(text) => {
            reply_raw!("backup=1\n{text}end=ok\n");
            0
        }
        Err(reason) => {
            replyln!("backup_error={reason}");
            1
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample() -> Snapshot {
        let mut s = Snapshot::new();
        s.insert(LANGUAGE.into(), "ko".into());
        for (k, v) in defaults() {
            if portable(k) {
                s.insert(k.into(), v);
            }
        }
        for name in layout_names() {
            s.insert(name.into(), String::new());
        }
        for (i, k) in routes() {
            s.insert(
                k,
                if i == 0 {
                    "off\n".into()
                } else {
                    String::new()
                },
            );
        }
        s
    }
    #[test]
    fn migrate_verified_r0_smart_preferences_without_rewriting_fixed_buttons() {
        let mut old = sample();
        old.insert("cpcc.layout".into(), "v1:131071".into());
        let expected = old.clone();
        old.insert("cc_smart".into(), "on".into());
        assert!(decode(&encode(&old)).is_err());
        old.insert("cc_season".into(), "off".into());
        assert_eq!(decode(&encode(&old)).unwrap(), expected);
        old.insert("cc_season".into(), "1".into());
        assert!(decode(&encode(&old)).is_err());
        for n in [1 << 22, 1 << 23, 1 << 24, 7 << 22] {
            assert!(layout_valid("cpcc.layout", &format!("v2:{n}")));
        }
        for n in [0, 123, 1 << 25, (1 << 22) | (1 << 15), (1 << 23) | (1 << 21),
                  (1 << 24) | 2, (1 << 24) | (1 << 17)] {
            assert!(!layout_valid("cpcc.layout", &format!("v2:{n}")));
        }
    }

    #[test]
    fn missing_common_switch_in_an_older_snapshot_preserves_previous_behavior() {
        let current = sample();
        let mut old = current.clone();
        old.remove("projection_climate");
        assert_eq!(decode(&encode(&old)).unwrap(), current);
        old.remove("aa_split_cc");
        assert!(decode(&encode(&old)).is_err());
        let mut off = current.clone();
        off.insert("projection_climate".into(), "off".into());
        assert_eq!(decode(&encode(&off)).unwrap(), off);
        assert!(preview(&current, &off, "usb").1.contains("change projection_climate on off"));
        assert!(decode(&encode(&off).replace("\noff\n", "\non\n")).is_err());
    }

    #[test]
    fn old_and_new_backups_never_infer_focus_from_developer_mode() {
        let current = sample();
        let mut old = current.clone();
        old.remove("knob_focus");
        assert_eq!(decode(&encode(&old)).unwrap(), current);
        old.remove("projection_climate");
        assert_eq!(decode(&encode(&old)).unwrap(), current);
        for option in ["on", "off", "test", "1"] {
            let mut updated = current.clone();
            updated.insert("knob_focus".into(), option.into());
            let loaded = decode(&encode(&updated));
            if matches!(option, "on" | "off") {
                assert_eq!(loaded.unwrap(), updated);
            } else {
                assert!(loaded.is_err());
            }
        }
    }

    #[test]
    fn common_climate_store_and_recovery() {
        use std::process::Command;
        let key = "DANPUNG_CLIMATE_SETTINGS_FIXTURE";
        if std::env::var_os(key).is_none() {
            let temp = std::env::temp_dir().join(format!("dp-climate-settings-{}", std::process::id()));
            fs::create_dir(&temp).unwrap();
            let status = Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "ctl::settings::backup::tests::common_climate_store_and_recovery"])
                .env("DANPUNG_ROOT", &temp)
                .env("DANPUNG_PROP_MOCK_DIR", temp.join("props"))
                .env(key, "1")
                .status().unwrap();
            assert!(status.success() && temp.join("done").is_file());
            fs::remove_dir_all(temp).unwrap();
            return;
        }
        assert!(path("/").starts_with(std::env::temp_dir()));
        for dir in [control(""), path("/props"), path("/data/property"), path(THEME)] {
            fs::create_dir_all(dir).unwrap();
        }
        fs::write(control(CONF), "aa_split_cc=on\ncp_theme=off\naa_climate=off\n").unwrap();
        transaction::install(InstallMode::Reapply).unwrap();
        fs::write(control("cptheme.guard"), "guard\n").unwrap();
        prop::set("sys.danpung.cc.guard", "1").unwrap();
        // Real AA layout writes require a root-owned directory. Seed an
        // existing file to exercise preference changes as a host user.
        fs::write(control("cc.layout"), "2\n").unwrap();
        layout_write("cpcc.layout", "v1:131071").unwrap();
        let verify = |enabled: bool| {
            for flag in [schema::PROJECTION_CLIMATE, schema::AA_CLIMATE, schema::CP_CLIMATE, schema::CP_THEME] {
                assert_eq!(prop::get(flag.property).unwrap(), if enabled { "1" } else { "0" }, "{}", flag.key);
            }
            assert_eq!(load().unwrap().0["projection_climate"], if enabled { "on" } else { "off" });
            for gate in ["cpclimate.on", "cptheme.on"] {
                assert_eq!(control(gate).is_file(), enabled);
            }
            assert_eq!(aa_version(), "6.1");
            assert_eq!(prop::get(schema::AA_SPLIT_CC.property).unwrap(), "1");
            assert_eq!(layout_read("cc.layout"), "2");
            assert_eq!(layout_read("cpcc.layout"), "v1:131071");
            assert_eq!(fs::read_to_string(control("cptheme.guard")).unwrap(), "guard\n");
            assert_eq!(prop::get("sys.danpung.cc.guard").unwrap(), "1");
            assert!(!exists(&control(journal::JOURNAL)));
        };
        verify(true);
        let on = capture("ko").unwrap();
        transaction::set("projection_climate", "off").unwrap();
        transaction::set("aa_split_dpi", "180").unwrap();
        verify(false);
        let off = capture("ko").unwrap();
        prop::set(schema::CP_CLIMATE.property, "1").unwrap();
        prop::set(schema::PROJECTION_CLIMATE.property, "1").unwrap();
        fs::write(control("cpclimate.on"), "on\n").unwrap();
        transaction::restore_flags().unwrap();
        verify(false);
        transaction::install(InstallMode::FastTest).unwrap();
        verify(false);
        // Fail the second gate publication, after the properties and first
        // gate changed. No half-enabled request or unrelated reset can remain.
        let blocked = control(&format!("cpclimate.on.tmp.{}", std::process::id()));
        fs::write(&blocked, "busy").unwrap();
        assert!(transaction::set("projection_climate", "on").is_err());
        verify(false);
        fs::remove_file(blocked).unwrap();
        apply_preferences(load().unwrap().0, &on).unwrap();
        verify(true);
        apply_preferences(load().unwrap().0, &off).unwrap();
        verify(false);
        transaction::set("projection_climate", "on").unwrap();
        verify(true);
        fs::write(path("/done"), "ok").unwrap();
    }
    #[test]
    fn bounded_strict_snapshot() {
        let s = sample();
        let b = encode(&s);
        assert_eq!(decode(&b).unwrap(), s);
        for len in 0..b.len() {
            assert!(decode(&b[..len]).is_err());
        }
        for key in [
            "dev.mode",
            "../x",
            "log",
            "cp_theme",
            "boot_confirm",
            "music_resume",
        ] {
            let mut changed = s.clone();
            changed.insert(key.into(), "on".into());
            assert!(decode(&encode(&changed)).is_err());
        }
        for (k, v) in [
            ("nav.active", "invalid"),
            ("cc.layout", "v3:bad"),
            ("language", "fr"),
            ("aa_dpi", "999"),
            ("cpcc.layout", "v1:4194304"),
            ("cp_demo", "true"),
            ("projection_climate", "1"),
        ] {
            let mut invalid = s.clone();
            invalid.insert(k.into(), v.into());
            assert!(decode(&encode(&invalid)).is_err(), "{k}");
        }
    }
    #[test]
    fn consent_covers_medium_source_destination_and_language() {
        let a = sample();
        let mut b = a.clone();
        b.insert("nav_focus".into(), "on".into());
        let (key, note) = preview(&a, &b, "media1");
        assert!(note.contains("change nav_focus off on"));
        for (x, y, z) in [(&a, &b, "media2"), (&b, &a, "media1"), (&a, &a, "media1")] {
            assert_ne!(key, preview(x, y, z).0)
        }
    }
}
