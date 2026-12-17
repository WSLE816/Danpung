// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::os::unix::fs::symlink;

#[test]
fn legacy_and_moved_paths() {
    let root = std::env::temp_dir().join(format!("dp-storage-{}", std::process::id()));
    fs::create_dir(&root).unwrap();
    struct Temp(PathBuf);
    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    let _temp = Temp(root.clone());
    let result = Command::new(std::env::current_exe().unwrap())
        .args(["--exact", "hooks::storage_tests::fixture", "--nocapture"])
        .env("DANPUNG_ROOT", &root)
        .env("DANPUNG_STORAGE_TEST", "1")
        .status()
        .unwrap();
    assert!(result.success());
    assert!(root.join("done").is_file());
}

#[test]
fn fixture() {
    if std::env::var_os("DANPUNG_STORAGE_TEST").is_none() { return; }
    let nem = path("/data/nemesis");
    let apps = nem.join("apps");
    let dst = nem.join("storage/apps");
    let manager = path(APP).join("dp-manager");
    let storage = nem.join("storage");
    fs::create_dir_all(&manager).unwrap();
    fs::create_dir_all(path(APP).join("bin")).unwrap();
    fs::create_dir_all(path(APP).join("dp-usbwifi")).unwrap();
    fs::create_dir(&storage).unwrap();
    for p in [&nem, &apps, &storage] {
        fs::set_permissions(p, fs::Permissions::from_mode(0o755)).unwrap();
    }
    assert!(checked_dir(&manager));
    crate::ctl::dirs().unwrap();
    fs::rename(&apps, &dst).unwrap();
    let link = |to: &Path| symlink(to, &apps).unwrap();
    let remove = || fs::remove_file(&apps).unwrap();
    let rejected = || {
        assert!(!checked_dir(&manager));
        assert!(crate::ctl::dirs().is_err());
    };
    for bad in [Path::new("storage/apps"), &storage.join("./apps"), &nem.join("other")] {
        link(bad);
        rejected();
        remove();
    }
    link(&dst);
    crate::ctl::dirs().unwrap();
    assert!(checked_dir(&manager));
    assert!(checked_dir(&path(APP).join("bin")));
    assert!(checked_dir(&path(APP).join("dp-usbwifi")));
    let saved = Dir::open(&manager).unwrap();
    fs::write(manager.join("marker"), b"original").unwrap();
    remove();
    fs::create_dir_all(nem.join("other/danpung/dp-manager")).unwrap();
    link(&nem.join("other"));
    rejected();
    assert_eq!(read_file(&saved.child("marker"), 8).unwrap(), b"original");
    remove();
    link(&dst);
    for p in [&storage, &dst] {
        fs::set_permissions(p, fs::Permissions::from_mode(0o775)).unwrap();
        rejected();
        fs::set_permissions(p, fs::Permissions::from_mode(0o755)).unwrap();
    }
    for p in [&storage, &dst, &path(APP), &manager] {
        let moved = p.with_extension("saved");
        fs::rename(p, &moved).unwrap();
        symlink(&moved, p).unwrap();
        rejected();
        fs::remove_file(p).unwrap();
        fs::rename(moved, p).unwrap();
    }
    for name in ["logs", "livepatch/pkg", "livepatch/out", "queue", "pids"] {
        let target = storage.join(name);
        let alias = nem.join(name);
        fs::create_dir_all(&target).unwrap();
        fs::create_dir_all(alias.parent().unwrap()).unwrap();
        for p in [&target, target.parent().unwrap(), alias.parent().unwrap()] {
            fs::set_permissions(p, fs::Permissions::from_mode(0o755)).unwrap();
        }
        if name == "logs" {
            fs::set_permissions(&target, fs::Permissions::from_mode(0o777)).unwrap();
        }
        symlink(&target, &alias).unwrap();
        assert_eq!(storage_alias(&alias), !matches!(name, "queue" | "pids"));
        assert!(!checked_dir(&alias));
    }
    fs::write(path("/done"), b"ok").unwrap();
}
