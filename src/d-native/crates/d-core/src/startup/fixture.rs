// SPDX-License-Identifier: GPL-3.0-or-later
//! All binaries here are temporary test doubles inside a fresh DANPUNG_ROOT.
use super::*;
use std::{
    env, fs,
    os::unix::fs::{symlink, PermissionsExt},
    process::Command,
};

#[test]
fn isolated_startup_observer() {
    let dir = env::temp_dir().join(format!("dp-boot-notice-{}", std::process::id()));
    fs::create_dir(&dir).unwrap();
    let status = Command::new(env::current_exe().unwrap())
        .args([
            "--exact",
            "startup::notice::fixture::mock_head_unit",
            "--nocapture",
        ])
        .env("DANPUNG_ROOT", &dir)
        .env("DANPUNG_PROP_MOCK_DIR", dir.join("props"))
        .env("DANPUNG_TEST_NOTICES", "1")
        .status()
        .unwrap();
    assert!(status.success() && dir.join("done").is_file());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn mock_head_unit() {
    if env::var_os("DANPUNG_TEST_NOTICES").is_none() {
        return;
    }
    let root = crate::path("/");
    let db = root.join("data/nemesis");
    let apps = db.join("apps");
    let registry = db.join("packages.db");
    for sub in [
        "system/bin",
        "props",
        "data/nemesis/danpung-control",
        "data/nemesis/apps/danpung",
        "data/nemesis/livepatch",
        "data/nemesis/storage",
        "proc/sys/kernel/random",
    ] {
        fs::create_dir_all(root.join(sub)).unwrap();
    }
    let write = |rel: &str, data: &str| fs::write(root.join(rel), data).unwrap();
    let exe = |name: &str, data: &str| {
        let path = root.join("system/bin").join(name);
        fs::write(&path, data).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
    };
    exe(
        "service",
        r#"#!/bin/sh
cd "$DANPUNG_ROOT" || exit 1
printf '%s\n' "$*" >>calls
case "$*" in
list) printf '4 com.hkmc.factory: [com.hkmc.factory.IMicomFactoryService]\n5 com.hkmc.micom.system: [com.hkmc.micom.ISystemService]\n6 com.hkmc.micom.power: [com.hkmc.power.IMicomPowerService]\n' ;;
'call com.hkmc.micom.power 1') cat power ;;
'call com.hkmc.micom.system 36') cat gear ;;
'call com.hkmc.micom.system 33') [ ! -e change ] || mkdir data/nemesis/apps/comfort.gen5w
[ ! -e turnoff ] || printf 0 >props/persist.danpung.boot.confirm
cat speed ;;
'call com.hkmc.factory 82') echo request >>requests
[ ! -e confirm ] || printf true >props/sys.boot.confirm_screen
cat reply ;;
*) exit 1 ;;
esac
"#,
    );
    exe(
        "dumpsys",
        r#"#!/bin/sh
cd "$DANPUNG_ROOT" || exit 1
[ "$*" = 'window windows' ] || exit 1
if [ -e first_window ]; then
    cat first_window && mv first_window observed
else
    cat window
fi
"#,
    );
    let id = "00000000-0000-0000-0000-000000000001";
    write("proc/sys/kernel/random/boot_id", id);
    write("data/nemesis/livepatch/boot", &format!("{id} 0 1\n"));
    write(
        "data/nemesis/apps/danpung/BUILD",
        "danpung-test variant=native tier=fast-test native_test=1\n",
    );
    write(
        "data/nemesis/services.db",
        "danpung/dp-native-health|script|native-health.sh|0|boot\n",
    );
    let valid = "danpung|Test|0|service\n";
    fs::write(&registry, valid).unwrap();
    let window = "Window #3 Window{deadbeef u0 ConsentScreen}:\n  mOwnerUid=1000 package=com.android.systemui\n  mAttrs=WM.LayoutParams{ty ty=2033 fl=#a20}\n  mHasSurface=true mViewVisibility=0x0\nmCurrentFocus=Window{deadbeef u0 ConsentScreen}\n";
    write("window", window);
    let p = "Result: Parcel(00000000 00000001  '........')\n";
    let zero = "Result: Parcel(00000000 00000000  '........')\n";
    write("gear", p);
    write("speed", zero);
    write("reply", "Result: Parcel(00000000  '....')\n");
    let option = |v: &str| write("props/persist.danpung.boot.confirm", v);
    write("props/ro.build.product", "NEEV.KOR.0000.V040.001.261103");
    write("props/ro.mobis.targetdir", "neev_kr");
    write("props/sys.danpung.hub", "1;1;0;0;0;0;0");
    let now = || hub::clock_ms().unwrap();
    let requests = || {
        fs::read_to_string(root.join("requests"))
            .unwrap_or_default()
            .lines()
            .count()
    };
    let phase = |g: i32| {
        write("props/sys.danpung.accgen", &g.to_string());
        write("props/sys.danpung.accobs", &format!("1;0;{}", now()));
    };
    option("0");
    observe();
    assert_eq!(status(), "off");
    assert!(!root.join("calls").exists());
    option("1");
    // The head unit and DCore are running while PhoneProjection is still
    // queued for BOOT_COMPLETED. The stock notice times out after ten seconds.
    write("proc/uptime", "12.17 0.00\n");
    write("props/sys.boot_completed", "1");
    write("props/sys.boot.enabled_screen", "true");
    write("props/sys.boot.show_screen", "true");
    write("props/sys.boot.confirm_screen", "false");
    assert!(current(0, now()));
    for (key, value) in [
        ("sys.boot_completed", "0"),
        ("sys.boot.enabled_screen", "false"),
        ("sys.boot.show_screen", "false"),
        ("sys.boot.confirm_screen", "true"),
        ("sys.danpung.accstop", "1"),
        ("sys.danpung.accstop", "invalid"),
        ("sys.danpung.accgen", "1"),
        ("sys.danpung.accobs", "1;7;123"),
    ] {
        let file = root.join("props").join(key);
        let previous = fs::read_to_string(&file).unwrap_or_default();
        fs::write(&file, value).unwrap();
        assert!(!current(0, now()), "{key}");
        fs::write(file, previous).unwrap();
    }
    write("proc/uptime", "30.00 0.00\n");
    assert!(!current(0, now()));
    write("proc/uptime", "12.17 0.00\n");
    for denied in [
        p,
        "Result: Parcel(00000000 00000007)",
        "Result: Parcel(ffffffff)",
        "",
    ] {
        write("power", denied);
        assert_eq!(
            check(0, now(), now(), 1, &AtomicBool::new(false)),
            Err("power")
        );
        assert_eq!(requests(), 0);
    }
    write("power", zero);
    write("confirm", "");
    write("props/sys.boot.enabled_screen", "false");
    observe();
    thread::sleep(Duration::from_millis(100));
    assert_eq!(requests(), 0);
    write(
        "first_window",
        &window.replace("ConsentScreen", "DriverProfile"),
    );
    write("props/sys.boot.enabled_screen", "true");
    let deadline = Instant::now() + Duration::from_secs(3);
    while status() != "confirmed" && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(status(), "confirmed");
    assert!(root.join("observed").is_file());
    assert!(trace().unwrap().starts_with("direct=1 "));
    assert!(trace().unwrap().ends_with(" probes=2"));
    assert_eq!(requests(), 1);
    // A later authentic PP observation in the same boot cannot send twice.
    write("props/sys.danpung.accstop", "0");
    write("props/sys.danpung.accobs", &format!("1;0;{}", now()));
    assert_eq!(cycle(), Some(0));
    assert!(super::super::parked());
    worker(0, now());
    observe();
    assert_eq!(requests(), 1);
    fs::remove_file(root.join("confirm")).unwrap();
    write("props/sys.boot.confirm_screen", "");
    // Same kernel. New power cycle, legitimate NEMESIS 1.17.4 storage link.
    let target = db.join("storage/apps");
    fs::rename(&apps, &target).unwrap();
    symlink(&target, &apps).unwrap();
    phase(1);
    assert_eq!(trace(), None);
    worker(1, now());
    assert_eq!(status(), "sent");
    assert!(trace().unwrap().starts_with("direct=0 "));
    assert_eq!(requests(), 2);
    phase(2);
    fs::write(
        &registry,
        format!("{valid}local.hkmc.factory82|Old|0|service\n"),
    )
    .unwrap();
    worker(2, now());
    assert_eq!(status(), "factory82");
    fs::write(&registry, valid).unwrap();
    worker(2, now());
    assert_eq!(requests(), 2);
    phase(3);
    write("change", "");
    worker(3, now());
    assert_eq!(status(), "comfort");
    fs::remove_file(root.join("change")).unwrap();
    fs::remove_dir(target.join("comfort.gen5w")).unwrap();
    phase(4);
    write("gear", zero);
    assert!(!super::super::parked());
    worker(4, now());
    assert_eq!(status(), "stationary");
    write("gear", p);
    phase(5);
    write("speed", p);
    worker(5, now());
    assert_eq!(status(), "stationary");
    write("speed", zero);
    phase(6);
    write("data/nemesis/livepatch/safe", "");
    worker(6, now());
    assert_eq!(status(), "disabled");
    fs::remove_file(db.join("livepatch/safe")).unwrap();
    phase(7);
    write("turnoff", "");
    worker(7, now());
    assert_eq!(status(), "off");
    fs::remove_file(root.join("turnoff")).unwrap();
    next_start().unwrap();
    option("1");
    worker(7, now());
    assert_eq!(requests(), 2);
    phase(8);
    write("reply", "Result: Parcel(ffffffff)\n");
    worker(8, now());
    worker(8, now());
    assert_eq!(status(), "failed");
    assert_eq!(requests(), 3);
    phase(9);
    write(
        "window",
        &window.replace("ConsentScreen", "ConsentScreenLocaleDialog"),
    );
    assert_eq!(
        check(9, now(), now(), 1, &AtomicBool::new(false)),
        Err("window")
    );
    write("window", window);
    write("props/sys.danpung.hub", "1;1;1;0;0;1;3000");
    worker(9, now());
    assert_eq!(status(), "transition");
    write("props/sys.danpung.hub", "1;1;0;0;0;0;0");
    fs::create_dir(db.join("queue")).unwrap();
    for (g, state) in [(10, "queued"), (11, "running"), (12, "unrecognized")] {
        phase(g);
        write(
            "data/nemesis/queue/00000123.job",
            &format!("state={state}\nunclean=0\n"),
        );
        worker(g, now());
        assert_eq!(status(), "registry");
    }
    write(
        "data/nemesis/queue/00000123.job",
        "state=interrupted\nunclean=1\n",
    );
    assert!(guard::ready().is_err());
    write(
        "data/nemesis/queue/00000123.job",
        "state=failed\nunclean=0\n",
    );
    assert!(guard::ready().is_ok());
    phase(13);
    write("props/sys.boot.confirm_screen", "true");
    worker(13, now());
    assert_eq!(status(), "window");
    assert_eq!(requests(), 3);
    assert_eq!(trace(), None);
    phase(14);
    write("props/sys.boot.confirm_screen", "false");
    write("reply", "Result: Parcel(00000000  '....')\n");
    worker(14, now());
    worker(14, now());
    assert_eq!(status(), "sent");
    assert_eq!(requests(), 4);
    write("props/sys.danpung.notice_tx", "14;1;10;20;30");
    assert_eq!(
        trace().unwrap(),
        "direct=1 start_ms=10 tx_ms=20 result_ms=30"
    );
    write("props/sys.danpung.notice_tx", "14;1;4294967295;20;30;0;12");
    assert!(trace().unwrap().ends_with(" probe_ms=0 probes=12"));
    for bad in [
        "14;1;10;20;30\nforeign=1",
        "14;1;10;20;30;9;1",
        "14;1;10;20;30;21;1",
        "14;1;10;20;30;15",
        "14;1;10;20;30;15;0",
        "14;1;10;20;30;15;13",
        "14;1;10;20;30;15;1;5",
    ] {
        write("props/sys.danpung.notice_tx", bad);
        assert_eq!(trace(), None);
    }
    phase(15);
    fs::remove_file(&apps).unwrap();
    symlink("storage/apps", &apps).unwrap();
    worker(15, now());
    assert_eq!(status(), "storage");
    assert_eq!(requests(), 4);
    write("done", "ok");
}
