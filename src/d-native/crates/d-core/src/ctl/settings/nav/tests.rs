// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::os::unix::fs::symlink;
use std::process::Command;

#[test]
fn canonical_policy_and_bounded_toml() {
    for (i, raw) in PRESETS.iter().enumerate() {
        let p = Preset::parse(raw).unwrap();
        assert_eq!(p, Preset::parse(&p.encode().unwrap()).unwrap());
        assert_eq!(p, Preset::parse(&raw.replace('\n', "\r\n")).unwrap());
        assert_eq!(p, Preset::from_fields(p.name.clone(), &p.vector()).unwrap());
        let expected = [
            "1,8,40,1000,100,2500,12000,2,600,1,-120,80,1",
            "1,8,40,1000,100,1500,12000,1,30,1,-120,80,0",
        ];
        assert_eq!(p.vector(), expected[i]);
        let defaulted = p
            .encode().unwrap()
            .replace("[lanes]\nmin_delta_m = -120\nmax_delta_m = 80\n", "");
        assert_eq!(Preset::parse(&defaulted).unwrap(), p);
        let limit = format!("{raw}#{}", "x".repeat(LIMIT - raw.len() - 1));
        assert_eq!(Preset::parse(&limit).unwrap(), p);
        assert_eq!(Preset::parse(&(limit + "x")).unwrap_err(), "file");
    }
    let p = Preset::parse(PRESETS[1]).unwrap();
    let mut changed = p.clone();
    changed.name = "도심 #2 \"evening\" \\ test".into();
    assert_eq!(Preset::parse(&changed.encode().unwrap()).unwrap(), changed);
    for (old, new, key) in [
        ("schema = 1", "schema = 2", "schema"),
        ("target = \"aa\"", "target = \"cp\"", "target"),
        ("[gap]", "[gap]\n[gap]", "duplicate"),
        ("[gap]", "[gap]\ncommand = \"not allowed\"", "unknown"),
        ("[gap]", "[cmd]", "table"),
        (
            "pair_ms = 1500",
            "pair_ms = 1500\npair_ms = 1500",
            "name_change.pair_ms",
        ),
        ("max_s = 30", "max_s = 61", "gap.max_s"),
        ("max_s = 30", "max_s = true", "gap.max_s"),
        ("max_s = 30", "max_s = 030", "gap.max_s"),
        ("hold_ms = 12000", "hold_ms = 100", "name_change.hold_ms"),
        ("min_delta_m = -120", "", "lanes.min_delta_m"),
        ("[icons]", "[icons]\nroundabout = \"cw\"", "unknown"),
    ] {
        let raw = p.encode().unwrap().replace(old, new);
        assert_eq!(Preset::parse(&raw).unwrap_err(), key, "{old}");
    }
    for n in ["", " hi", "hi ", "x\u{202e}", "a\u{200b}", "a\nb"] {
        assert!(!valid_name(n));
    }
    assert!(Preset::parse(&format!("\u{feff}{}", p.encode().unwrap())).is_err());
}

#[test]
fn isolated_storage_and_usb() {
    let temp = std::env::temp_dir().join(format!("dp-nav-filter-test-{}", std::process::id()));
    fs::create_dir(&temp).unwrap();
    let status = Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "ctl::settings::nav::tests::storage_child",
            "--nocapture",
        ])
        .env("DANPUNG_ROOT", &temp)
        .env("DANPUNG_PROP_MOCK_DIR", temp.join("props"))
        .env("DANPUNG_FILTER_SANDBOX", "1")
        .status()
        .unwrap();
    assert!(status.success());
    assert!(temp.join("done").is_file());
    fs::remove_dir_all(temp).unwrap();
}

#[test]
fn storage_child() {
    if std::env::var_os("DANPUNG_FILTER_SANDBOX").is_none() {
        return;
    }
    let root = crate::path("/");
    for sub in [
        "data/nemesis/danpung-control",
        "props",
        "proc/self",
        "storage/usb0",
        "storage/usb1",
    ] {
        fs::create_dir_all(root.join(sub)).unwrap();
    }
    let mounts = root.join("proc/mounts");
    let info = root.join("proc/self/mountinfo");
    let one = "/dev/block/a /storage/usb0 vfat rw 0 0\n";
    fs::write(&mounts, one).unwrap();
    fs::write(&info, "123 2 8:1 / /storage/usb0 rw - vfat /dev/a rw\n").unwrap();
    restore_runtime().unwrap();
    assert!(!exists(&control(ACTIVE)));
    install(false).unwrap();
    let built = Record::load(2).unwrap();
    assert_eq!(prop::get(PROPERTY).unwrap(), built.value());
    assert_eq!(
        summary(),
        format!("nav_filter=on\nnav_slot=2\nnav_revision=1\nnav_preview={}", built.preset.vector())
    );
    execute(&["nav-off"]).unwrap();
    assert!(!summary().contains("nav_preview="));
    install(false).unwrap();
    assert!(active().unwrap().is_none());
    execute(&[
        "nav-save",
        "0",
        "0",
        &hex("My route".as_bytes()),
        &built.preset.vector(),
    ])
    .unwrap();
    prop::set(PROPERTY, &built.value()).unwrap();
    restore_runtime().unwrap();
    assert!(prop::get(PROPERTY).unwrap().is_empty());
    let original = Record::load(3).unwrap();
    assert_eq!(original.revision, 1);
    execute(&["nav-set", "3", &original.fingerprint]).unwrap();
    execute(&[
        "nav-save",
        "3",
        &original.fingerprint,
        &hex("My next route".as_bytes()),
        &Record::load(1).unwrap().preset.vector(),
    ])
    .unwrap();
    let edited = Record::load(3).unwrap();
    assert_eq!(edited.revision, 2);
    assert_ne!(original.preset.vector(), edited.preset.vector());
    assert_eq!(
        summary(),
        format!("nav_filter=on\nnav_slot=3\nnav_revision=1\nnav_preview={}", original.preset.vector())
    );
    prop::set(PROPERTY, "").unwrap();
    assert_eq!(summary(), "nav_filter=damaged\nnav_slot=0\nnav_revision=0");
    crate::ctl::restore_guidance().unwrap();
    assert_eq!(prop::get(PROPERTY).unwrap(), original.value());
    assert_ne!(prop::get(PROPERTY).unwrap(), edited.value());
    assert!(execute(&["nav-set", "3", &original.fingerprint]).is_err());
    install(false).unwrap();
    assert_eq!(active().unwrap().unwrap().fingerprint, original.fingerprint);
    assert!(execute(&["nav-delete", "3", &edited.fingerprint, "0"]).is_err());
    assert!(execute(&[
        "nav-save",
        "1",
        &original.fingerprint,
        "61",
        &built.preset.vector()
    ])
    .is_err());
    assert!(execute(&[
        "nav-save",
        "0",
        "0",
        &hex("My next route".as_bytes()),
        &built.preset.vector()
    ])
    .is_err());
    let device = Medium::open().unwrap().identity;
    for _ in 0..2 {
        execute(&["nav-export", "3", &edited.fingerprint, &device]).unwrap();
    }
    let folder = root.join("storage/usb0/DANPUNG/FILTERS");
    assert!(folder.join("route-03-01.toml").is_file());
    assert!(folder.join("route-03-02.toml").is_file());
    let file = Medium::open().unwrap().entries().unwrap().remove(0);
    let imported = hex("Imported route".as_bytes());
    let cmd = ["nav-import", "1", &file.digest, "0", "0", &imported];
    execute(&cmd).unwrap();
    assert_eq!(
        Record::load(4).unwrap().preset.vector(),
        edited.preset.vector()
    );
    fs::write(&info, "127 2 8:1 / /storage/usb0 rw - vfat /dev/a rw\n").unwrap();
    assert_eq!(execute(&cmd).unwrap_err(), "changed");
    assert_eq!(
        execute(&["nav-export", "3", &edited.fingerprint, &device]).unwrap_err(),
        "changed"
    );
    fs::write(&info, "123 2 8:1 / /storage/usb0 rw - vfat /dev/a rw\n").unwrap();
    fs::write(folder.join("route-03-01.toml"), PRESETS[1]).unwrap();
    assert_eq!(execute(&cmd).unwrap_err(), "changed");
    symlink(path(3), folder.join("link.toml")).unwrap();
    fs::write(folder.join("large.toml"), vec![b'a'; 8193]).unwrap();
    fs::write(folder.join("invalid.toml"), [0xff, 0xfe]).unwrap();
    assert_eq!(scan().unwrap().matches("invalid ").count(), 3);
    fs::write(
        &mounts,
        format!("{one}/dev/block/b /storage/usb1 vfat rw 0 0\n"),
    )
    .unwrap();
    assert_eq!(scan().unwrap_err(), "usb");
    fs::write(&mounts, "").unwrap();
    assert_eq!(scan().unwrap_err(), "usb");
    fs::write(&mounts, one).unwrap();
    fs::rename(&folder, folder.with_file_name("OTHER")).unwrap();
    symlink(folder.with_file_name("OTHER"), &folder).unwrap();
    assert_eq!(scan().unwrap_err(), "usb");
    // Crash after the file switch, before committing the new property.
    atomic(&control(ROLLBACK), original.encode().as_bytes(), 0o600).unwrap();
    atomic(&control(ACTIVE), edited.encode().as_bytes(), 0o600).unwrap();
    recover().unwrap();
    assert_eq!(active().unwrap().unwrap().fingerprint, original.fingerprint);
    execute(&[
        "nav-delete",
        "3",
        &edited.fingerprint,
        &original.fingerprint,
    ])
    .unwrap();
    assert!(!exists(&path(3)) && active().unwrap().is_none());
    fs::write(control(ACTIVE), b"corrupt").unwrap();
    install(false).unwrap();
    assert_eq!(prop::get(PROPERTY).unwrap(), "");
    assert!(active().is_err());
    install(true).unwrap();
    assert_eq!(prop::get(PROPERTY).unwrap(), built.value());
    assert!(Record::load(4).is_ok());
    fs::write(root.join("done"), b"pass").unwrap();
}

#[test]
fn r5_active_tunnel_has_to_be_canonical_and_intact() {
    let body = Preset::parse(PRESETS[1]).unwrap().encode().unwrap();
    let old = format!("{body}\n[tunnel]\nmax_s = 220\nexit_s = 2\n");
    let hash = hex(&d_common::sha256(format!("4:9\n{old}").as_bytes()));
    let file = format!("# Danpung 4 9 {hash}\n{old}");
    let record = Record::decode(&file).unwrap();
    assert_eq!(record.preset.prior_tunnel(), Some((220, 2)));
    assert_eq!(record.body, body);
    assert_eq!(Record::decode(&record.encode()).unwrap().preset.prior_tunnel(), None);
    assert!(Record::decode(&file.replace("220", "221")).is_err());
}

#[test]
fn old_arrival_is_verified_before_migration() {
    let current = Preset::parse(PRESETS[0]).unwrap();
    let old = current.encode().unwrap().replace(
        "[icons]",
        "[arrival]\nmode = \"on_end\"\nwithin_m = 30\nshow_ms = 15000\nblock_ms = 15500\n\n[icons]",
    );
    let hash = hex(&d_common::sha256(format!("3:2\n{old}").as_bytes()));
    let file = format!("# Danpung 3 2 {hash}\n{old}");
    let record = Record::decode(&file).unwrap();
    assert_eq!(record.preset, current);
    assert!(!record.encode().contains("[arrival]"));
    assert!(Record::decode(&file.replace("within_m = 30", "within_m = 31")).is_err());
    assert_eq!(record.fingerprint, Record::decode(&record.encode()).unwrap().fingerprint);
}
