// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::io::Write;
use std::os::unix::fs::symlink;
use std::process::{Child, Command};

const CHILD: &str = "DANPUNG_TEST_LOGD_CHILD";

#[test]
fn reattach_uses_month_day_bounds() {
    for day in ["01-01", "02-29", "03-31", "04-30", "10-31", "12-31"] {
        assert!(valid_day(day), "{day}");
    }
    for day in [
        "19-39", "00-01", "01-00", "02-30", "04-31", "11-31", "1-01", "01-1", "08-2a",
    ] {
        assert!(!valid_day(day), "{day}");
    }
}

struct Fixture(PathBuf);
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

// 실제 필터를 거친 세그먼트로 링별 에포크, 재시작, 종료 결과를 검증한다.
fn record(sequence: u32, now: Duration) -> Vec<u8> {
    let data = format!("\x04DanpungTheme\0cpuisync v=1 seq={sequence} cmd=19 ui=99 map=-1\0");
    let mut bytes = vec![0; 20];
    bytes[..2].copy_from_slice(&(data.len() as u16).to_le_bytes());
    bytes[4..8].copy_from_slice(&55i32.to_le_bytes());
    bytes[8..12].copy_from_slice(&77i32.to_le_bytes());
    bytes[12..16].copy_from_slice(&(now.as_secs() as i32).to_le_bytes());
    bytes[16..20].copy_from_slice(&now.subsec_nanos().to_le_bytes());
    bytes.extend(data.bytes());
    bytes
}

fn await_condition(mut predicate: impl FnMut() -> bool, child: &mut Child) {
    let end = Instant::now() + Duration::from_secs(5);
    while !predicate() {
        if let Some(status) = child.try_wait().unwrap() {
            assert!(predicate(), "supervisor exited early: {status}");
            return;
        }
        if Instant::now() >= end {
            let _ = child.kill();
            let _ = child.wait();
            panic!("supervisor fixture timed out");
        }
        thread::sleep(Duration::from_millis(5));
    }
}

impl Fixture {
    fn new(name: &str) -> Self {
        Self::with_uptime(name, None)
    }

    fn with_uptime(name: &str, fixed: Option<&str>) -> Self {
        let fixture = Fixture(
            std::env::temp_dir().join(format!("danpung-logd-{name}-{}", std::process::id())),
        );
        fs::create_dir(&fixture.0).unwrap();
        let root = &fixture.0;
        let bin = root.join("data/nemesis/apps/danpung/dp-manager");
        let control = root.join("data/nemesis/danpung-control");
        let props = root.join("props");
        let rings = root.join("dev/log");
        for dir in [&bin, &control, &props, &rings, &root.join("system/bin")] {
            fs::create_dir_all(dir).unwrap();
        }
        fs::create_dir_all(root.join("data/property")).unwrap();
        fs::create_dir_all(root.join("proc/sys/kernel/random")).unwrap();
        fs::write(
            root.join("proc/sys/kernel/random/boot_id"),
            "00000000-0000-0000-0000-000000000001",
        )
        .unwrap();
        fs::write(
            props.join("ro.build.product"),
            "NEEV.KOR.0000.V039.001.260902",
        )
        .unwrap();
        fs::create_dir_all(root.join("proc")).unwrap();
        let uptime = root.join("proc/uptime");
        if let Some(value) = fixed {
            fs::write(uptime, value).unwrap();
        } else {
            symlink("/proc/uptime", uptime).unwrap();
        }
        let logcat = root.join("system/bin/logcat");
        fs::write(&logcat, "#!/bin/sh\nexec cat \"$DANPUNG_DEV_LOG_DIR/$3\"\n").unwrap();
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(logcat, fs::Permissions::from_mode(0o755)).unwrap();
        fs::write(control.join("cg.mode"), "off").unwrap();
        fs::write(props.join("sys.boot_completed"), "1").unwrap();
        fixture
    }
    fn launch(&self) -> Child {
        self.launch_mode(false)
    }

    fn launch_mode(&self, pipe: bool) -> Child {
        let mut cmd = if let Some(qemu) = std::env::var_os("DANPUNG_TEST_SUPERVISOR_QEMU") {
            let mut cmd = Command::new(qemu);
            cmd.arg(std::env::var_os("DANPUNG_DCORE_BIN").expect("ARM DCore"))
                .args(["logd", "supervise", "--svc", "logd.sh"]);
            if pipe {
                cmd.arg("--pipe-logcat");
            }
            cmd
        } else {
            let mut cmd = Command::new(std::env::current_exe().unwrap());
            cmd.args([
                "--exact",
                "supervisor::tests::service_registers_admits_each_ring_and_drains",
            ]);
            if pipe {
                cmd.env("DANPUNG_TEST_PIPE", "1");
            }
            cmd
        };
        if let Ok(wall) = fs::read_to_string(self.0.join("wall")) {
            cmd.env("DANPUNG_LOGD_DATE", wall);
        }
        cmd.env(CHILD, "1")
            .env("DANPUNG_ROOT", &self.0)
            .env("DANPUNG_PROP_MOCK_DIR", self.0.join("props"))
            .env("DANPUNG_DEV_LOG_DIR", self.0.join("dev/log"))
            .env("DANPUNG_TZ", "Asia/Seoul")
            .spawn()
            .unwrap()
    }
}

fn pipes(rings: &Path) -> Vec<File> {
    ["main", "system"]
        .iter()
        .map(|name| {
            let path = rings.join(name);
            assert!(Command::new("mkfifo")
                .arg(&path)
                .status()
                .unwrap()
                .success());
            OpenOptions::new()
                .read(true)
                .write(true)
                .open(path)
                .unwrap()
        })
        .collect()
}

fn now() -> Duration {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap()
}

#[test]
fn power_parked_owner_honors_termination_and_collect_lock() {
    for reason in ["paused", "saved", "safe", "replaced", "collect"] {
        let fixture = Fixture::new(&format!("parked-{reason}"));
        let root = &fixture.0;
        let _writers = pipes(&root.join("dev/log"));
        let logs = root.join("data/nemesis/danpung-log");
        let run = logs.join("run");
        let props = root.join("props");
        let power = props.join("sys.danpung.accstop");
        let boot = read(&root.join("proc/sys/kernel/random/boot_id"));
        fs::create_dir_all(&logs).unwrap();
        if reason == "saved" {
            fs::write(logs.join("session"), "manual").unwrap();
        } else {
            fs::write(props.join("persist.danpung.lane.log"), "1").unwrap();
        }
        fs::write(props.join("persist.danpung.log"), "1").unwrap();
        fs::write(&power, "1").unwrap();
        let mut child = fixture.launch();
        await_condition(|| read(&run.join("state")).trim_end() == "parked", &mut child);
        let owner = read(&run.join("logd.pid"));
        assert!(fixture.launch().wait().unwrap().success());
        assert_eq!(read(&run.join("logd.pid")), owner);
        assert!(!logs.join("seq").exists());
        assert_eq!(read(&props.join("persist.danpung.log")), "0");
        let lock = run.join("lock");
        match reason {
            "paused" => fs::write(run.join("paused"), &boot).unwrap(),
            "saved" => fs::remove_file(logs.join("session")).unwrap(),
            "safe" => fs::write(root.join("data/nemesis/danpung-control/D.off.safemode"), "").unwrap(),
            "replaced" => fs::write(run.join("logd.pid"), "replacement").unwrap(),
            "collect" => {
                fs::create_dir(&lock).unwrap();
                let owner = crate::ctl::identity(std::process::id()).unwrap();
                let (pid_start, _) = owner.rsplit_once(' ').unwrap();
                fs::write(lock.join("owner"), format!("{pid_start} {boot}\n")).unwrap();
                fs::write(lock.join("collecting"), "").unwrap();
            }
            _ => unreachable!(),
        }
        fs::write(&power, "0").unwrap();
        if reason == "collect" {
            thread::sleep(Duration::from_millis(1200));
            assert!(!logs.join("seq").exists());
            assert_eq!(read(&props.join("persist.danpung.log")), "0");
            fs::remove_file(lock.join("collecting")).unwrap();
            await_condition(|| run.join("ddetailf.pid").is_file(), &mut child);
            fs::write(run.join("stop.request"), "").unwrap();
        }
        await_condition(|| !run.join("logd.pid").is_file() || reason == "replaced", &mut child);
        assert!(child.wait().unwrap().success());
        if reason == "replaced" {
            assert_eq!(read(&run.join("logd.pid")), "replacement");
        }
        assert_eq!(logs.join("seq").exists(), reason == "collect");
    }
}

#[test]
fn power_stop_seals_once_and_resumes_with_fresh_epochs() {
    for manual in [true, false] {
        let fixture = Fixture::new(&format!("power-{manual}"));
        let root = &fixture.0;
        let mut writers = pipes(&root.join("dev/log"));
        let logs = root.join("data/nemesis/danpung-log");
        let run = logs.join("run");
        let control = root.join("data/nemesis/danpung-control");
        let props = root.join("props");
        let power = props.join("sys.danpung.accstop");
        let gate = props.join("persist.danpung.log");
        let old = logs.join("seg/s000001");
        let next = logs.join("seg/s000002");
        fs::create_dir_all(&logs).unwrap();
        if manual {
            fs::write(logs.join("session"), "manual").unwrap();
        } else {
            fs::write(props.join("persist.danpung.lane.log"), "1").unwrap();
        }
        fs::write(&power, "0").unwrap();
        let mut child = fixture.launch();
        await_condition(|| run.join("ddetailf.pid").is_file(), &mut child);
        let owner = read(&run.join("logd.pid"));
        writers[0].write_all(&record(801, now())).unwrap();
        await_condition(|| read(&old.join("detail.txt")).contains("seq=801 "), &mut child);
        fs::write(&power, "1").unwrap();
        let parked = || read(&run.join("state")).trim_end() == "parked";
        await_condition(parked, &mut child);
        assert_eq!(read(&gate).trim_end(), "0");
        assert!(!run.join("dfilter.pid").exists() && !run.join("ddetailf.pid").exists());
        assert!(!control.join("aaraw.on").exists());
        for key in IAP2 {
            assert_eq!(read(&props.join(key)), "f");
        }
        for f in ["filter.done", "detail.done"] { assert!(old.join(f).is_file()); }
        let changed = |p: &Path| fs::metadata(p).unwrap().modified().unwrap();
        let stopped = changed(&run.join("stop.wall"));
        let state = changed(&run.join("state"));
        let original = read(&old.join("detail.txt"));
        for value in ["1", ""] {
            fs::write(&power, value).unwrap();
            thread::sleep(Duration::from_millis(1100));
            assert!(parked() && !next.exists());
            assert_eq!(changed(&run.join("stop.wall")), stopped);
            assert_eq!(changed(&run.join("state")), state);
            // A sealed standby segment remains the authoritative USB input.
            // The optional export cache must not keep writing after park.
            let cache = logs.join(crate::logd::DETAIL_CACHE_DIR);
            assert!(!cache.exists() || fs::read_dir(cache).unwrap().next().is_none(),
                    "unexpected detail export during standby");
        }
        writers[0].write_all(&record(802, now())).unwrap();
        fs::write(&power, "0").unwrap();
        await_condition(|| run.join("ddetailf.pid").is_file(), &mut child);
        assert_eq!(read(&run.join("logd.pid")), owner);
        assert_eq!(read(&gate).trim_end(), "1");
        assert_eq!(control.join("aaraw.on").is_file(), manual);
        writers[0].write_all(&record(803, now())).unwrap();
        await_condition(|| read(&next.join("detail.txt")).contains("seq=803 "), &mut child);
        fs::write(&power, "1").unwrap();
        await_condition(parked, &mut child);
        assert_eq!(read(&old.join("detail.txt")), original);
        assert_eq!(original.matches("seq=801 ").count(), 1);
        for name in ["events.txt", "detail.txt"] {
            let rows = read(&next.join(name));
            assert!(!rows.contains("seq=801 ") && !rows.contains("seq=802 "));
            assert_eq!(rows.matches("seq=803 ").count(), 1);
        }
        fs::write(run.join("stop.request"), b"").unwrap();
        fs::write(&power, "0").unwrap();
        await_condition(|| !run.join("logd.pid").exists(), &mut child);
        assert!(child.wait().unwrap().success());
        assert!(!logs.join("seg/s000003").exists());
    }
}

#[test]
fn collect_fence_rotates_both_rings_without_restarting_the_reader() {
    let fixture = Fixture::new("collect-fence");
    let root = &fixture.0;
    let mut writers = pipes(&root.join("dev/log"));
    fs::write(root.join("props/persist.danpung.lane.log"), "1").unwrap();
    let logs = root.join("data/nemesis/danpung-log");
    let run = logs.join("run");
    let old = logs.join("seg/s000001");
    let new = logs.join("seg/s000002");
    let mut supervisor = fixture.launch();
    await_condition(|| run.join("ddetailf.pid").is_file(), &mut supervisor);
    for (ring, pipe) in writers.iter_mut().enumerate() {
        pipe.write_all(&record(21 + ring as u32, now())).unwrap();
    }
    let includes = |dir: &Path, first| {
        ["events.txt", "detail.txt"].into_iter().all(|name| {
            let rows = read(&dir.join(name));
            [first, first + 1].into_iter().all(|seq| rows.matches(&format!("seq={seq} ")).count() == 1)
        })
    };
    await_condition(|| includes(&old, 21), &mut supervisor);
    let fault = logs.join("faults/fault-context.txt");
    fs::write(&fault, b"previous generation\n").unwrap();

    let lock = run.join("lock");
    fs::create_dir(&lock).unwrap();
    fs::write(lock.join("collecting"), b"").unwrap();
    let owner = crate::ctl::identity(std::process::id()).unwrap();
    let (pid_start, _) = owner.rsplit_once(' ').unwrap();
    let boot = "00000000-0000-0000-0000-000000000001";
    fs::write(lock.join("owner"), format!("{pid_start} {boot}\n")).unwrap();
    let request = "always:1-2-3";
    fs::write(run.join("collect.request"), format!("{request} {pid_start} {boot}\n")).unwrap();
    let owner = read(&run.join("logd.pid"));
    assert!(Command::new("kill").arg("-USR1").arg(supervisor.id().to_string()).status().unwrap().success());
    await_condition(|| run.join("collect.ack").is_file(), &mut supervisor);
    let ack = read(&run.join("collect.ack"));
    let prefix = format!("{request} {} s000001 ", owner.trim());
    let sequences: Vec<_> = ack.strip_prefix(&prefix).unwrap().split_ascii_whitespace().collect();
    assert_eq!(sequences.len(), 2);
    assert!(sequences.into_iter().all(|sequence| sequence.parse::<u64>().unwrap() >= 3));
    assert_eq!(read(&run.join("logd.pid")), owner);
    assert!(old.join("filter.done").is_file() && old.join("detail.done").is_file());
    assert_eq!(read(&logs.join("spool/c000001-9999/fault-context.txt")), "previous generation\n");
    assert!(!fault.exists());

    for (ring, pipe) in writers.iter_mut().enumerate() {
        pipe.write_all(&record(31 + ring as u32, now())).unwrap();
    }
    await_condition(|| includes(&new, 31), &mut supervisor);
    for name in ["events.txt", "detail.txt"] {
        let previous = read(&old.join(name));
        let next = read(&new.join(name));
        assert!(!previous.contains("seq=31 ") && !previous.contains("seq=32 "));
        assert!(!next.contains("seq=21 ") && !next.contains("seq=22 "));
    }
    fs::remove_file(run.join("collect.request")).unwrap();
    fs::write(run.join("stop.request"), b"").unwrap();
    await_condition(|| !run.join("logd.pid").exists(), &mut supervisor);
    assert!(supervisor.wait().unwrap().success());
}

#[test]
fn service_registers_admits_each_ring_and_drains() {
    if std::env::var_os(CHILD).is_some() {
        assert!(install_signals());
        let mut args = vec!["supervise".into(), "--svc".into(), "logd.sh".into()];
        if std::env::var_os("DANPUNG_TEST_PIPE").is_some() {
            args.push("--pipe-logcat".into());
        }
        std::process::exit(run(&args));
    }
    for (index, signal) in [None, Some("-TERM"), Some("-INT"), None].into_iter().enumerate() {
        let fixture = Fixture::new(&format!("service{index}"));
        let root = &fixture.0;
        let logs = root.join("data/nemesis/danpung-log");
        let control = root.join("data/nemesis/danpung-control");
        let seg = logs.join("seg/s000001");
        let props = root.join("props");
        if index == 0 {
            assert_eq!(fixture.launch().wait().unwrap().code(), Some(0));
            assert_eq!(read(&logs.join("run/state")).trim_end(), "idle");
            fs::write(props.join("ro.build.product"), "unsupported").unwrap();
            assert_eq!(fixture.launch().wait().unwrap().code(), Some(64));
            fs::write(
                props.join("ro.build.product"),
                "NEEV.KOR.0000.V039.001.260902",
            )
            .unwrap();
        }
        if index == 1 || index == 3 {
            fs::create_dir_all(&logs).unwrap();
            fs::write(logs.join("session"), "1").unwrap();
        } else {
            fs::write(props.join("persist.danpung.lane.log"), "1").unwrap();
        }
        fs::write(props.join("persist.danpung.detail.log"), "0").unwrap();
        fs::write(root.join("data/nemesis/apps/danpung/BUILD"), "fixture").unwrap();
        fs::write(control.join("aaraw.on"), "on").unwrap();
        if index == 1 {
            fs::write(control.join("dev.mode"), "v=1 build=fixture").unwrap();
        } else if index == 2 {
            fs::write(control.join("dev.mode"), "v=1 build=old").unwrap();
        }
        let mut writers = pipes(&root.join("dev/log"));
        for (r, writer) in writers.iter_mut().enumerate() {
            writer.write_all(&record(1 + r as u32, now())).unwrap();
        }
        let mut child = fixture.launch_mode(index == 2);
        await_condition(|| seg.join("hb").is_file(), &mut child);
        for (r, writer) in writers.iter_mut().enumerate() {
            writer.write_all(&record(3 + r as u32, now())).unwrap();
        }
        await_condition(
            || read(&seg.join("detail.txt")).contains("seq=4 "),
            &mut child,
        );
        assert!(read(&logs.join("run/logd.pid")).starts_with(&format!("{} ", child.id())));
        // 0/2 are ordinary background recordings; 1/3 are manual, dev/release.
        assert_eq!(regular(&control.join("aaraw.on")), index == 1 || index == 3);
        if index == 1 {
            fs::remove_file(control.join("dev.mode")).unwrap();
            assert!(regular(&control.join("aaraw.on")));
        }
        assert!(regular(&logs.join("run/ddetailf.pid")));
        for key in IAP2 {
            assert_eq!(read(&props.join(key)), "t");
        }
        await_condition(
            || read(&seg.join("conn.txt")).contains("connsnap v=1"),
            &mut child,
        );
        let start = Instant::now();
        if let Some(sig) = signal {
            assert!(Command::new("kill")
                .arg(sig)
                .arg(child.id().to_string())
                .status()
                .unwrap()
                .success());
        } else {
            fs::write(logs.join("run/stop.request"), "").unwrap();
        }
        await_condition(|| !logs.join("run/logd.pid").exists(), &mut child);
        assert_eq!(child.wait().unwrap().code(), Some(0));
        eprintln!("supervisor stop + drain {:?}", start.elapsed());
        assert!(start.elapsed() < DRAIN);
        for file in ["events.txt", "detail.txt"] {
            let rows = read(&seg.join(file));
            for n in 1..=4 {
                assert_eq!(
                    rows.matches(&format!("seq={n} ")).count(),
                    usize::from(n >= 3),
                    "{file} {rows}"
                );
            }
        }
        for name in [
            "seg.meta",
            "hb",
            "seg.kib",
            "pcm.stats",
            "procs.txt",
            "filter.stats",
            "filter.done",
            "detail.stats",
            "detail.done",
        ] {
            assert!(seg.join(name).is_file(), "{name}");
        }
        for name in ["stop.wall", "last.stamp"] {
            assert!(read(&logs.join("run").join(name))
                .starts_with("00000000-0000-0000-0000-000000000001 "));
        }
        assert_eq!(read(&logs.join("run/state")).trim(), "stopped");
        assert!(!control.join("aaraw.on").exists());
        for key in IAP2 {
            assert_eq!(read(&props.join(key)), "f");
        }
    }
}

#[test]
fn interrupted_detail_transition_recovers_at_idle() {
    let fixture = Fixture::new("interrupted");
    let data = fixture.0.join("data/nemesis");
    let run = data.join("danpung-log/run");
    fs::create_dir_all(&run).unwrap();
    fs::write(run.join("iap2.touched"), "1").unwrap();
    fs::write(data.join("danpung-control/aaraw.on"), "on").unwrap();
    for (key,value) in IAP2.into_iter().zip(["t", "", "F"]) {
        fs::write(fixture.0.join("props").join(key), value).unwrap();
    }
    assert!(fixture.launch().wait().unwrap().success());
    assert!(!data.join("danpung-control/aaraw.on").exists());
    assert!(!run.join("iap2.touched").exists());
    for key in IAP2 {
        assert_eq!(read(&fixture.0.join("props").join(key)), "f");
    }
}

#[test]
fn sampler_refuses_link_at_output() {
    let fixture = Fixture::new("link");
    let sentinel = fixture.0.join("original");
    fs::write(&sentinel, "unchanged").unwrap();
    symlink(&sentinel, fixture.0.join("audio.txt")).unwrap();
    assert!(sample::append(&fixture.0, "audio.txt", "private", &mut 0, 1024).is_err());
    assert_eq!(read(&sentinel), "unchanged");
}

#[test]
fn same_boot_resume_skips_committed_rows_and_keeps_each_ring_gap() {
    // The wall clock for this case is frozen. Advancing only uptime by
    // >1.1 s while the host is busy simulates an RTC rollback instead.
    let fixture = Fixture::with_uptime("resume", Some("100.00 10.00\n"));
    let root = &fixture.0;
    let logs = root.join("data/nemesis/danpung-log");
    let run = logs.join("run");
    let seg = logs.join("seg/s000043");
    fs::create_dir_all(&run).unwrap();
    // Same-day continuation. Do not accidentally test a host clock jump
    // between sampling the floor and launching the child (covered below).
    let timestamp = Duration::from_secs(1_764_990_000); // 2025-12-06 12:00 KST
    let day = "12-06";
    let floor = format!("{day} 12:00:00.000|2");
    fs::write(root.join("wall"), format!("{day} 12:00:03")).unwrap();
    fs::write(
        run.join("last.stamp"),
        format!("00000000-0000-0000-0000-000000000001 {floor}\n"),
    )
    .unwrap();
    fs::write(
        run.join("stop.wall"),
        format!("00000000-0000-0000-0000-000000000001 {day} 23:59:59\n"),
    )
    .unwrap();
    fs::write(logs.join("seq"), "42\n").unwrap();
    fs::write(root.join("props/persist.danpung.lane.log"), "1").unwrap();
    let mut writers = pipes(&root.join("dev/log"));
    for (r, writer) in writers.iter_mut().enumerate() {
        writer.write_all(&record(1 + r as u32, timestamp)).unwrap();
        writer
            .write_all(&record(3 + r as u32, timestamp + Duration::from_secs(1)))
            .unwrap();
    }
    let mut child = fixture.launch();
    await_condition(|| seg.join("hb").is_file(), &mut child);
    writers[1].write_all(&record(5, timestamp + Duration::from_secs(3))).unwrap();
    await_condition(
        || read(&seg.join("events.txt")).contains("seq=5 "),
        &mut child,
    );
    fs::write(run.join("stop.request"), "").unwrap();
    assert_eq!(child.wait().unwrap().code(), Some(0));
    assert!(read(&seg.join("seg.meta")).contains(&format!("skip_before={floor}")));
    let rows = read(&seg.join("events.txt"));
    for n in 1..=5 {
        assert_eq!(
            rows.matches(&format!("seq={n} ")).count(),
            usize::from(n >= 3),
            "{rows}"
        );
    }
}

#[test]
fn midnight_new_year_and_rtc_rollback_preserve_the_triggering_live_row() {
    for (label, secs, initial_day, next_day, rollback) in [
        ("midnight", 1765033198, "12-06", "12-07", false),
        ("newyear", 1767193198, "12-31", "01-01", false),
        ("rtc", 1767193198, "12-31", "12-31", true),
    ] {
        let fixture = Fixture::new(label);
        let root = &fixture.0;
        let logs = root.join("data/nemesis/danpung-log");
        let run = logs.join("run");
        fs::create_dir_all(&run).unwrap();
        fs::write(root.join("wall"), format!("{next_day} 00:00:05")).unwrap();
        let floor = format!("{initial_day} 23:59:58.000");
        fs::write(
            run.join("last.stamp"),
            format!("00000000-0000-0000-0000-000000000001 {floor}|1\n"),
        )
        .unwrap();
        fs::write(
            run.join("stop.wall"),
            format!("00000000-0000-0000-0000-000000000001 {initial_day} 23:59:58\n"),
        )
        .unwrap();
        fs::write(root.join("props/persist.danpung.lane.log"), "1").unwrap();
        let mut writers = pipes(&root.join("dev/log"));
        let mut child = fixture.launch();
        await_condition(|| logs.join("seg/s000001/hb").is_file(), &mut child);
        let new_stamp = Duration::from_secs(if rollback { secs - 80000 } else { secs + 3 });
        writers[0].write_all(&record(7, new_stamp)).unwrap();
        writers[1].write_all(&record(8, new_stamp)).unwrap();
        let seg = logs.join(if rollback {
            "seg/s000001"
        } else {
            "seg/s000002"
        });
        await_condition(
            || read(&seg.join("events.txt")).contains("seq=8 "),
            &mut child,
        );
        fs::write(run.join("stop.request"), "").unwrap();
        assert_eq!(child.wait().unwrap().code(), Some(0));
        let rows = read(&seg.join("events.txt"));
        for n in [7, 8] {
            assert_eq!(
                rows.matches(&format!("seq={n} ")).count(),
                1,
                "{label} {rows}"
            );
        }
        assert!(seg.join("filter.done").is_file());
        if !rollback {
            assert!(read(&seg.join("seg.meta"))
                .contains(&format!("skip_before={next_day} 00:00:00.000|0")));
            assert!(logs.join("seg/s000001/filter.done").is_file());
        }
    }
}

#[test]
fn another_ring_marker_cannot_publish_live_files_from_system_backlog() {
    let fixture = Fixture::new("ring-admission");
    let t = now();
    let (day, _) = Zone::system().stamp(t.as_secs() as i32, t.subsec_nanos());
    let floor = format!("{day} 00:00:00.000|0");
    let stamp = format!("{day} 12:00:00.000");
    let row = |tag: &str, msg: &str| format!("{stamp} 12 13 I {tag}: {msg}");
    let boundary = Boundary::new("ring-test");
    let start = boundary.start(&floor);
    for resume in [false, true] {
        let dir = fixture.0.join(if resume { "resume" } else { "cold" });
        fs::create_dir(&dir).unwrap();
        let mut basic = BasicFilter::open(&dir, &start).unwrap();
        basic.set_dual_epoch(&start.epoch, &start.epoch2);
        let mut detail = DetailFilter::open(&dir, &start).unwrap();
        let skip = if resume { floor.as_bytes() } else { b"" };
        basic.resume_ring_input(skip, [false; 2]);
        detail.resume_ring_input(skip, [false; 2]);
        let marker = |token: &str| row("DanpungLogEpoch", token);
        // system 토큰을 main에 써도 system은 계속 과거 상태다.
        for token in [&boundary.system, &boundary.main] {
            basic
                .feed_ring_line(false, marker(token).as_bytes())
                .unwrap();
            detail
                .feed_ring_line(false, marker(token).as_bytes())
                .unwrap();
        }
        let focus = row(
            "AAProjection",
            "AudioFocusManager : ==> onAudioFocusChange media, focus = -1",
        );
        let display = row("DanpungTheme", "cpuisync v=1 seq=7 cmd=19 ui=99 map=-1");
        basic.feed_ring_line(true, focus.as_bytes()).unwrap();
        detail.feed_ring_line(true, display.as_bytes()).unwrap();
        assert_eq!(
            read(&dir.join("events.txt")).contains("domain=1 event=1 "),
            resume
        );
        assert_eq!(read(&dir.join("detail.txt")).contains("seq=7 "), resume);
        basic.tick_periodic();
        assert!(!dir.join("audiowant").exists());
        assert!(!dir.join("live.kv").exists());
        basic
            .feed_ring_line(true, marker(&boundary.system).as_bytes())
            .unwrap();
        detail
            .feed_ring_line(true, marker(&boundary.system).as_bytes())
            .unwrap();
        basic.feed_ring_line(true, focus.as_bytes()).unwrap();
        detail.feed_ring_line(true, display.as_bytes()).unwrap();
        assert!(dir.join("audiowant").is_file());
        assert_eq!(
            read(&dir.join("detail.txt")).matches("seq=7 ").count(),
            1 + usize::from(resume)
        );
        assert_eq!(basic.finish(None), 0);
        assert_eq!(detail.finish(None), 0);
    }
}
