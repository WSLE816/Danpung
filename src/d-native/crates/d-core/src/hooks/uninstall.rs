// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use d_common::contract_generated::settings;

fn update_cmdline(bytes: &[u8]) -> io::Result<bool> {
    if bytes.is_empty() {
        return Err(invalid());
    }
    Ok(bytes.split(|b| *b == 0).any(|arg| arg == b"--update"))
}
fn updating() -> io::Result<bool> {
    let bytes = proc_file(crate::sys::process::parent(), "cmdline")?;
    update_cmdline(&bytes)
}
fn proc_file(pid: i32, name: &str) -> io::Result<Vec<u8>> {
    let live = format!("/proc/{pid}/{name}");
    match fs::read(path(&live)) {
        Err(e)
            if e.kind() == io::ErrorKind::NotFound
                && std::env::var_os("DANPUNG_ROOT").is_some() =>
        {
            fs::read(live)
        }
        other => other,
    }
}
fn stop_legacy_pidfile(name: &str, kind: &str) {
    let run = path("/data/nemesis/danpung-log/run");
    let Ok(dir) = Dir::open(&run) else {
        return;
    };
    let Ok(rec) = read_text(&dir.child(name), 256) else {
        return;
    };
    let mut fields = rec.split_ascii_whitespace();
    let Some(pid) = fields
        .next()
        .and_then(|v| v.parse::<i32>().ok())
        .filter(|p| *p > 1)
    else {
        return;
    };
    let boot_token = fields.collect::<Vec<_>>();
    let start = || {
        String::from_utf8(proc_file(pid, "stat").ok()?)
            .ok()
            .and_then(|s| {
                s.rsplit_once(") ")?
                    .1
                    .split_ascii_whitespace()
                    .nth(19)
                    .map(str::to_owned)
            })
    };
    let Some(before) = start() else {
        return;
    };
    // r2는 일부 보조 PID 파일에 PID만 썼다. 토큰이 있으면 일치해야 한다.
    if boot_token
        .first()
        .is_some_and(|v| v.bytes().all(|b| b.is_ascii_digit()) && **v != before)
    {
        return;
    }
    if let Some(record_boot) = boot_token.get(1) {
        if fs::read_to_string(path("/proc/sys/kernel/random/boot_id"))
            .ok()
            .is_none_or(|s| s.trim_end() != *record_boot)
        {
            return;
        }
    }
    let Ok(cmd) = proc_file(pid, "cmdline") else {
        return;
    };
    let args = cmd
        .split(|b| *b == 0)
        .filter_map(|s| std::str::from_utf8(s).ok())
        .collect::<Vec<_>>();
    let moved_core = path("/data/nemesis/storage/apps/danpung/bin/DCore");
    let owned = args.iter().any(|s| {
        Path::new(s).starts_with(path(APP))
            && (s
                .rsplit('/')
                .next()
                .is_some_and(|n| n.strip_suffix(".sh") == Some(kind))
                || s.ends_with("/bin/DCore") && args.contains(&kind))
    }) || (args.contains(&kind)
        && args.first().is_some_and(|arg| Path::new(arg) == moved_core)
        && storage_alias(&path("/data/nemesis/apps"))
        && moved_core.parent().is_some_and(checked_dir)
        && regular(&moved_core))
        || (kind == "pattern" && args.contains(&"kr.danpung.pattern.Main"));
    if owned && start().as_ref() == Some(&before) {
        unsafe extern "C" {
            fn kill(pid: i32, sig: i32) -> i32;
        }
        // SAFETY: only signal a positive PID after confirming ownership and start time.
        unsafe {
            kill(pid, 15);
        }
    }
}
fn stop_services(keep_climate: bool) {
    let exe = path(APP).join("bin/DCore");
    let owned = exe.parent().is_some_and(checked_dir) && regular(&exe);
    if owned {
        let _ = quiet(&exe).args(["usbwifi", "stop"]).status();
    }
    let nem = path(NEMESIS);
    if regular(&nem) {
        for service in [
            "dp-usbwifi-provider",
            "dp-logd",
            "dp-native-health",
            "dp-climate",
            "grt-usbwifi-provider",
            "logd",
        ] {
            if keep_climate && service == "dp-climate" {
                continue;
            }
            let _ = quiet(&nem)
                .args(["service", "stop", &format!("danpung/{service}")])
                .status();
        }
    }
    crate::usbwifi::watch::cleanup();
    let _ = prop::set("sys.danpung.grt.ap", "");
    if owned {
        let _ = quiet(&exe).args(["ctl", "stop-for-uninstall"]).status();
    }
    for (file, kind) in [
        ("pattern.pid", "pattern"),
        ("logd.pid", "logd"),
        ("connsnap.pid", "logd"),
    ] {
        stop_legacy_pidfile(file, kind);
    }
}
fn remove_app_guards() -> io::Result<()> {
    let root = std::env::var_os("DANPUNG_DATA_ROOT")
        .map(PathBuf::from)
        .unwrap_or_else(|| path("/data/data"));
    if !root.is_absolute()
        || root == Path::new("/")
        || root.starts_with("/system")
        || root.components().any(|x| x == Component::ParentDir)
    {
        return Err(invalid());
    }
    for (pkg, prefixes) in [
        (
            "com.google.android.projection.sink",
            &["d_lanes", "d_aa"][..],
        ),
        ("com.daudio.app.dipo", &["d_lanes", "d_carplay"]),
        ("com.tcc.iap2server", &["d_lanes", "d_carplay"]),
        ("com.mnsoft.navi", &["d_lanes"]),
    ] {
        let Ok(dir) = Dir::open(&root.join(pkg).join("files")) else {
            continue;
        };
        for &prefix in prefixes {
            if pkg == "com.tcc.iap2server" && prefix == "d_carplay" {
                dir.remove_matching(|s| s.starts_with("d_carplay."), true)?;
            } else {
                dir.remove_matching(
                    |name| {
                        name.strip_prefix(prefix).is_some_and(|tail| {
                            matches!(
                                tail,
                                ".lock"
                                    | ".loading"
                                    | ".starts"
                                    | ".sess_guard"
                                    | ".loading.tmp"
                                    | ".starts.tmp"
                                    | ".sess_guard.tmp"
                                    | ".loading.new"
                                    | ".starts.new"
                                    | ".sess_guard.new"
                            )
                        })
                    },
                    false,
                )?;
            }
        }
    }
    Ok(())
}
fn restore_adb(p: &Path) -> io::Result<()> {
    let dir = Dir::open(p.parent().ok_or_else(invalid)?)?;
    let file = dir.base().join(p.file_name().ok_or_else(invalid)?);
    if !regular(&file) {
        return Ok(());
    }
    let saved = read_text(&file, 128)?;
    let port = saved.lines().any(|s| s == "port");
    let enabled = saved.lines().any(|s| s == "enable");
    if !enabled && !port {
        return Ok(());
    }
    if port {
        prop::clear_persist(ADB_PORT)?;
    }
    if enabled {
        prop::set(ADB_ENABLE, "1")?;
    }
    unlink(&file)
}
const SYSTEM_PROPS: &[&str] = &[
    "aa",
    "aaclimate",
    "ar.aa",
    "ar.cp",
    "cc.guard",
    "cc.pause",
    "cp",
    "cp.stopping",
    "cpappear",
    "cpappear.set",
    "cpc.guard",
    "cplayout",
    "cplayout.prev",
    "cplayout0",
    "cpreq",
    "cpreq0",
    "cpsess",
    "cpsess0",
    "cpstd.guard",
    "cptheme",
    "cptheme.guard",
    "cpretry",
    "d.carplay",
    "d.climate",
    "doff_cleared",
    "diag",
    "nav",
    "aaroute",
    "arrive",
    "notice",
    "grt.ap",
    "main",
    "navpcm",
    "ppswitch",
    "hub",
    "themegate",
];
fn clear_props() -> io::Result<()> {
    let mut failures = 0;
    for sys in SYSTEM_PROPS {
        failures += usize::from(prop::set(&format!("sys.danpung.{sys}"), "").is_err());
    }
    let disk = path("/data/property");
    // 저장 디렉터리가 링크이면 그 아래의 어떤 파일에도 접근하지 않는다.
    if !disk.ancestors().any(Path::is_symlink) {
        let dir = Dir::open(&disk)?;
        for name in settings::PUBLIC
            .iter()
            .chain(settings::INTERNAL.iter())
            .map(|s| s.property)
            .chain(settings::retired::ALL)
            .chain([settings::CLEANUP_ALIAS, "persist.danpung.cp.skip_usb_reset"])
        {
            let leaf = dir.child(name);
            if !exists(&leaf) || regular(&leaf) {
                failures += usize::from(prop::clear_persist(name).is_err());
            }
        }
        for item in fs::read_dir(dir.base())? {
            let item = item?;
            let raw = item.file_name();
            if !raw.as_encoded_bytes().starts_with(b"persist.leafia.")
                || !item.file_type()?.is_file()
            {
                continue;
            }
            let result = match raw.to_str().filter(|s| {
                s.len() <= 31
                    && s.bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
            }) {
                Some(name) => prop::clear_persist(name),
                None => unlink(&item.path()),
            };
            failures += usize::from(result.is_err());
        }
        for name in [
            "persist.iap2.debug.dbg",
            "persist.iap2.debug.data",
            "persist.iap2.dbg.control",
            "persist.iap2.data.control",
        ] {
            failures += usize::from(prop::set(name, "f").is_err());
        }
    }
    if failures == 0 {
        Ok(())
    } else {
        Err(io::Error::other(format!("properties_failed={failures}")))
    }
}
const DIPO_DATA: &[&str] = &[
    "danpung-cpc.ready",
    "danpung-cpc.ready.tmp",
    ".danpung-cpc.ready.tmp",
    "danpung-cpc.caps",
    "danpung-cpc.caps.tmp",
    ".danpung-cpc.caps.tmp",
    "danpung-cpc.guard",
    "danpung-cpc.guard.lock",
    "danpung-cpc.starts",
    "danpung-cpc.starts.tmp",
    "danpung-cpc.screen",
    "danpung-cpc.screen.tmp",
    ".danpung-cpc.screen.tmp",
    "danpung-cpc.seats",
    "danpung-cpc.seats.prev",
    "danpung-cpc.seats.tmp",
    "danpung-cpc.seats.prev.tmp",
    ".danpung-cpc.seats.tmp",
    ".danpung-cpc.seats.prev.tmp",
    "danpung-cpc.info",
    "danpung-cpc.info.prev",
    "danpung-cpc.info.tmp",
    "danpung-cpc.info.prev.tmp",
    ".danpung-cpc.info.tmp",
    ".danpung-cpc.info.prev.tmp",
    "danpung-cpc.setup",
    "danpung-cpc.setup.prev",
    "danpung-cpc.setup.tmp",
    "danpung-cpc.setup.prev.tmp",
    ".danpung-cpc.setup.tmp",
    ".danpung-cpc.setup.prev.tmp",
    "danpung-cpc.streams",
    "danpung-cpc.streams.prev",
    "danpung-cpc.streams.tmp",
    "danpung-cpc.streams.prev.tmp",
    ".danpung-cpc.streams.tmp",
    ".danpung-cpc.streams.prev.tmp",
    "danpung-cpc.diplay",
    "danpung-cpc.diplay.prev",
    "danpung-cpc.diplay.tmp",
    "danpung-cpc.diplay.prev.tmp",
    ".danpung-cpc.diplay.tmp",
    ".danpung-cpc.diplay.prev.tmp",
    "danpung-cpc.vs",
    "danpung-cpc.vs.prev",
    "danpung-cpc.vs.tmp",
    "danpung-cpc.vs.prev.tmp",
    ".danpung-cpc.vs.tmp",
    ".danpung-cpc.vs.prev.tmp",
    "danpung-cpc.layout",
    "danpung-cpc.layout.prev",
    "danpung-cpc.layout.tmp",
    "danpung-cpc.layout.prev.tmp",
    ".danpung-cpc.layout.tmp",
    ".danpung-cpc.layout.prev.tmp",
    "cplayout.prev",
    "cplayout.prev.tmp",
    ".cplayout.prev.tmp",
    "danpung-cpc.identity",
    "danpung-cpc.identity.tmp",
    ".danpung-cpc.identity.tmp",
    "danpung-theme.latch",
    "danpung-theme.latch.tmp",
    ".danpung-theme.latch.tmp",
    ".danpung-cpc.link.tmp",
    ".danpung-cpc.link.prev.tmp",
    "cpc-vs-0.key",
    "cpc-vs-0.key.tmp",
    "cpc-vs-1.key",
    "cpc-vs-1.key.tmp",
    "danpung-theme.ready",
    "danpung-theme.ready.tmp",
    ".danpung-theme.ready.tmp",
    "danpung-theme.appearance",
    "danpung-theme.appearance.tmp",
    ".danpung-theme.appearance.tmp",
    "danpung-theme.reply",
    "danpung-theme.reply.tmp",
    ".danpung-theme.reply.tmp",
    "danpung-theme.req",
    "danpung-theme.req.tmp",
    ".danpung-theme.req.tmp",
    "cpc-airplay",
    "cpc-airplay.tmp",
    ".cpc-airplay.tmp",
    "cpc-airplay.keep",
    "cpc-vs-3.key",
    "cpc-vs-3.key.tmp",
    "cpc-session.latch",
    "cpc-session.latch.tmp",
    ".cpc-session.latch.tmp",
    "cpc-session.infofirst",
    "cpc-session.infofirst.tmp",
    ".cpc-session.infofirst.tmp",
    "danpung-theme.gate",
    "danpung-theme.gate.tmp",
    ".danpung-theme.gate.tmp",
    "cpstd.guard",
    "danpung-aa-climate.guard",
    "danpung-cpc.admit",
    "danpung-cpc.admit.prev",
    "danpung-cpc.admit.tmp",
    "danpung-cpc.admit.prev.tmp",
    ".danpung-cpc.admit.tmp",
    ".danpung-cpc.admit.prev.tmp",
    "danpung-media.ring",
    "danpung-media.ring.prev",
    "danpung-media.ring.tmp",
    "danpung-media.ring.prev.tmp",
    ".danpung-media.ring.tmp",
    ".danpung-media.ring.prev.tmp",
    "danpung-screen.state",
];
const FLAGS: &[&str] = &[
    "cp_nav_audio",
    "aa_version",
    "aaraw.on",
    "cpclimate.on",
    "cptheme.on",
    "cpstd.guard",
    "cptheme.guard",
    "dev.mode",
    "dev.origin",
    "cg.mode",
    "cg.nice",
    "d.build",
    "d.build.boot",
    "d_climate.detected",
    "d_climate.detected.tmp",
    "d_climate.season",
    "d_climate.season.tmp",
    "d_climate.addr",
    "d_climate.addr.tmp",
    "d_climate.probe",
    "d_climate.probe.tmp",
    "d_climate.bridge",
    "d_climate.exit",
    "d_tbt.primary",
    "d_tbt.primary.tmp",
    "d_climate.txring",
    "d_climate.txring.tmp",
    "hooks.last",
    "hooks.last.tmp",
    "update.request",
    "update.erase",
    "D.off.safemode",
    "settings.txn",
    "settings.txn.old",
    "settings.txn.new",
    "log-generation",
    "log-fence",
];
fn matches_flag_or_tmp(name: &str) -> bool {
    if FLAGS.contains(&name)
        || name.starts_with("D.off.safemode")
        || name.starts_with("dcrash.")
        || name.starts_with('D')
            && (name.ends_with(".off")
                || name.contains(".off.tmp"))
    {
        return true;
    }
    for flag in FLAGS {
        if let Some(rest) = name.strip_prefix(flag) {
            if rest == ".tmp" || rest.starts_with(".tmp.") {
                return true;
            }
        }
    }
    false
}
fn remove_runtime() -> io::Result<()> {
    if let Ok(dir) = Dir::open(&path(DIPO)) {
        dir.remove_matching(
            |s| {
                matches!(
                    s,
                    "danpung-cpc.link"
                        | "danpung-cpc.link.history"
                        | ".danpung-cpc.link.history.tmp"
                        | "danpung-cpc.link.prev"
                        | "danpung-cpc.link.tmp"
                        | "danpung-cpc.link.prev.tmp"
                        | ".danpung-cpc.link.tmp"
                        | ".danpung-cpc.link.prev.tmp"
                        | "danpung-cpc.detected"
                        | "danpung-cpc.detected.tmp"
                        | ".danpung-cpc.detected.tmp"
                ) || (s.starts_with(".danpung-cpc.link.") && s.ends_with(".tmp"))
            },
            true,
        )?;
        dir.remove_matching(
            |s| {
                DIPO_DATA.contains(&s)
                    || s.starts_with("danpung-lane.log")
                    || s.starts_with("danpung-log-ack.")
                    || (s.starts_with("screen-") && s.ends_with(".new"))
            },
            false,
        )?;
    }
    if let Ok(dir) = Dir::open(&path(GPM)) {
        dir.remove_matching(
            |s| {
                matches!(
                    s,
                    "danpung-cc-guard"
                        | "danpung-cc-guard.new"
                        | "danpung-cc-guard.tmp"
                        | ".danpung-cc-guard.tmp"
                        | "danpung-aa.snap"
                        | "danpung-aa.snap.prev"
                        | "danpung-aa.snap.tmp"
                        | "danpung-aa.snap.prev.tmp"
                        | ".danpung-aa.snap.tmp"
                        | ".danpung-aa.snap.prev.tmp"
                        | "danpung-media.ring"
                        | "danpung-media.ring.prev"
                        | "danpung-media.ring.tmp"
                        | "danpung-media.ring.prev.tmp"
                        | ".danpung-media.ring.tmp"
                        | ".danpung-media.ring.prev.tmp"
                ) || s.starts_with("danpung-aa-raw")
                    || s.starts_with("danpung-lane.log")
                    || s.starts_with("danpung-log-ack.")
            },
            false,
        )?;
    }
    if let Ok(dir) = Dir::open(&path("/data/data/com.mnsoft.navi/files")) {
        dir.remove_matching(
            |s| s.starts_with("danpung-lane.log.g") || s.starts_with("danpung-log-ack."),
            false,
        )?;
    }
    if let Ok(dir) = Dir::open(&path(CONTROL)) {
        dir.remove_matching(matches_flag_or_tmp, true)?;
        // Preserve each user's TOML and store an explicit off even with no files.
        // A normal package update never reaches this ordinary removal path.
        unlink(&dir.child("nav.rollback"))?;
        dir.atomic("nav.active", b"off\n", 0o600)?;
        for name in [
            "cc.layout",
            "cpcc.layout",
            "settings.restore",
            "settings.undo",
            "cc.split",
            "cc.winter",
            "cc.summer",
            "cc.split.winter",
            "cc.split.summer",
            "cpcc.winter",
            "cpcc.summer",
            "cc.preset.1",
            "cc.preset.2",
            "cc.preset.3",
            "cpcc.preset.1",
            "cpcc.preset.2",
            "cpcc.preset.3",
        ] {
            let p = dir.child(name);
            if p.is_symlink() {
                unlink(&p)?;
            }
        }
    }
    Ok(())
}
fn remove_tree(p: &Path) -> io::Result<()> {
    match fs::symlink_metadata(p) {
        Ok(m) if m.is_dir() => fs::remove_dir_all(p),
        Ok(_) => unlink(p),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}
fn finalize() -> io::Result<()> {
    if let Ok(log) = Dir::open(&path("/data/nemesis/danpung-log")) {
        remove_tree(&log.child("shadow"))?;
        remove_tree(&log.child(crate::logd::DETAIL_CACHE_DIR))?;
    }
    if let Ok(run) = Dir::open(&path("/data/nemesis/danpung-log/run")) {
        let digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
        run.remove_matching(
            |name| {
                matches!(name, "last-collect-trace.txt" | "last-collect-commit.txt" | "collect.pin"
                    | "collect.request" | "collect.ack" | "drain.ack" | "update.zip")
                    || name.strip_prefix("last-collect-commit.txt.tmp.").is_some_and(digits)
                    || name.strip_prefix("last-collect-trace.txt.tmp.").is_some_and(digits)
                    || ["collect.request.tmp.", "collect.ack.tmp.", "drain.ack.tmp."].into_iter()
                        .any(|prefix| name.strip_prefix(prefix).is_some_and(digits))
                    || name.strip_prefix(".collect-")
                        .and_then(|s| s.split_once('-'))
                        .is_some_and(|(pid, seq)| digits(pid) && digits(seq))
            },
            true,
        )?;
    }
    if let Ok(nem) = Dir::open(&path("/data/nemesis")) {
        let _ = super::install::adapter_mailbox(&nem, false);
        unlink(&nem.child("danpung-storage.key"))?;
        if let Ok(native) = Dir::open(&path(NATIVE)) {
            native.remove_matching(
                |s| {
                    matches!(
                        s,
                        "install"
                            | "install.new"
                            | "runtime.new"
                            | "generation"
                            | "generation.new"
                    ) || s.starts_with("install.tmp")
                        || s.starts_with("generation.tmp")
                },
                true,
            )?;
            for c in ["aa", "bt", "carplay", "codec", "iap2"] {
                for r in ["jni", "load", "symbol", "journal"] {
                    unlink(&native.child(&format!("{c}.{r}")))?;
                }
            }
            let _ = fs::remove_dir(nem.child("danpung-native"));
        }
    }
    let _ = prop::set("sys.danpung.native.gen", "");
    if let Ok(iap) = Dir::open(&path("/data/data/com.tcc.iap2server/files")) {
        for r in ["fault", "pending", "interrupted", "tmp"] {
            unlink(&iap.child(&format!("danpung-iap-native.{r}")))?;
        }
    }
    if let Ok(temp) = Dir::open(&path("/data/local/tmp")) {
        for entry in fs::read_dir(temp.base())? {
            let entry = entry?;
            if entry
                .file_name()
                .to_str()
                .is_some_and(|name| name.starts_with("danpung-") || name.starts_with("lp-danpung."))
            {
                remove_tree(&entry.path())?;
            }
        }
    }
    dalvik_clean(false, true, true);
    stale_pids();
    Ok(())
}
pub(super) fn preun(explicit_update: bool) -> io::Result<()> {
    if explicit_update || updating()? {
        // NEMESIS는 이 훅보다 먼저 모든 서비스를 멈춘다. 앱은 다시 시작할 때까지 이전 버전이므로 이전 공조 서버를
        // 다시 띄운다. NEMESIS는 설치 끝에 이 프로세스를 보고 새로 시작하지 않는다. Android가 켜지기 전이거나
        // 작업 밖의 설치면 NEMESIS가 앱을 바로 새 버전으로 바꾸므로 제외한다.
        let climate = std::env::var_os("NEMESIS_JOB").is_some()
            && prop::get("sys.boot_completed").is_ok_and(|v| v == "1")
            && super::install::start_climate();
        crate::ctl::across_update(&mut || stop_services(climate));
        return Ok(());
    }
    stop_services(false);
    remove_app_guards()?;
    // 복원이 확인되지 않으면 다음 제거 시도에 사용할 원래 표식을 보존한다.
    for p in [path(CONTROL).join("adb.saved"), path(ADB_LEGACY)] {
        let _ = restore_adb(&p);
    }
    let properties = clear_props();
    remove_runtime()?;
    dalvik_clean(true, false, false);
    finalize()?;
    sync();
    properties
}
pub(super) fn postun(explicit_update: bool) -> io::Result<()> {
    if !explicit_update && !updating()? {
        finalize()?;
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
    #[test]
    fn queued_uninstall_preserves_only_exact_update() {
        assert!(update_cmdline(b"nemesis\0install\0--update\0").unwrap());
        assert!(!update_cmdline(b"nemesis\0uninstall\0pkg--update\0").unwrap());
        assert!(!update_cmdline(b"nemesis\0uninstall\0").unwrap());
        assert!(update_cmdline(b"").is_err());
    }
    #[test]
    fn fixture_preun() {
        if std::env::var_os("DANPUNG_FIXTURE_PREUN").is_some() {
            preun(false).unwrap();
        }
    }
    #[test]
    fn update_preserves_device_state_and_removal_cleans_all_owned_properties() {
        let root = std::env::temp_dir().join(format!("dp-hook-preun-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Temp(PathBuf);
        impl Drop for Temp {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _temp = Temp(root.clone());
        let file = |p: &str| root.join(p.trim_start_matches('/'));
        let parent = file(&format!("/proc/{}", std::process::id()));
        let disk = file("/data/property");
        let props = file("/props");
        let control = file(CONTROL);
        for d in [&parent, &disk, &props, &control, &file(DIPO), &file(GPM)] {
            fs::create_dir_all(d).unwrap();
        }
        let names: Vec<_> = settings::PUBLIC
            .iter()
            .chain(settings::INTERNAL.iter())
            .map(|s| s.property)
            .chain(settings::retired::ALL)
            .chain([settings::CLEANUP_ALIAS])
            .collect();
        assert_eq!(names.len(), 62);
        for &name in &names {
            fs::write(disk.join(name), "1").unwrap();
            if name.len() <= 31 {
                fs::write(props.join(name), "1").unwrap();
            }
        }
        for name in [
            "settings.conf",
            "cc.layout",
            "keepbt0.migrated",
            "DCore.off",
            "aaraw.on",
        ] {
            fs::write(control.join(name), "keep").unwrap();
        }
        let outside = root.join("untouched");
        fs::write(&outside, b"sentinel").unwrap();
        symlink(&outside, control.join("cpcc.preset.1")).unwrap();
        let record = file(DIPO).join("danpung-cpc.link");
        fs::write(&record, b"private").unwrap();
        let scratch = file("/data/nemesis/danpung-log/shadow");
        fs::create_dir_all(&scratch).unwrap();
        symlink(&outside, scratch.join("test")).unwrap();
        let log_run = file("/data/nemesis/danpung-log/run");
        fs::create_dir_all(&log_run).unwrap();
        let trace = log_run.join("last-collect-trace.txt");
        let trace_tmp = log_run.join("last-collect-trace.txt.tmp.99");
        fs::write(&trace, "trace").unwrap();
        symlink(&outside, &trace_tmp).unwrap();
        let cache = file("/data/nemesis/danpung-log").join(crate::logd::DETAIL_CACHE_DIR);
        let navi = file("/data/data/com.mnsoft.navi/files");
        fs::create_dir_all(&cache).unwrap();
        fs::create_dir_all(&navi).unwrap();
        let collect_files = [
            cache.join(".partial"),
            navi.join("danpung-lane.log.g1"),
            navi.join("danpung-log-ack.123.tmp"),
            control.join("log-generation"),
            log_run.join("collect.ack.tmp.42"),
            log_run.join("drain.ack"),
            log_run.join("last-collect-commit.txt"),
            log_run.join("update.zip"),
            control.join("settings.txn.tmp.kept"),
        ];
        for path in &collect_files {
            fs::write(path, "fixture").unwrap();
        }
        let bridge = control.join("d_climate.bridge");
        let bridge_tmp = control.join("d_climate.bridge.tmp");
        let exit = control.join("d_climate.exit");
        let spill = log_run.join(".collect-42-0");
        let other = log_run.join(".collect-not-a-spill");
        let dex_cache = file("/data/dalvik-cache");
        fs::create_dir_all(&dex_cache).unwrap();
        let dex = dex_cache.join("data@nemesis@apps@danpung@dp-manager@DClimateBinder.jar@classes.dex");
        let tbt = dex_cache.join("data@nemesis@apps@danpung@dp-manager@DTbtBinder.jar@classes.dex");
        let unrelated = dex_cache.join("data@nemesis@apps@other@dp-manager@DTbtBinder.jar@classes.dex");
        for path in [&bridge, &bridge_tmp, &exit, &spill, &other, &dex, &tbt, &unrelated] {
            fs::write(path, "fixture").unwrap();
        }
        let run = |cmd: &[u8]| {
            fs::write(parent.join("cmdline"), cmd).unwrap();
            let status = Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "hooks::uninstall::tests::fixture_preun",
                    "--nocapture",
                ])
                .env("DANPUNG_ROOT", &root)
                .env("DANPUNG_PROP_MOCK_DIR", &props)
                .env("DANPUNG_FIXTURE_PREUN", "1")
                .env_remove("LL_PROP_DIR")
                .env_remove("DANPUNG_DATA_ROOT")
                .status()
                .unwrap();
            assert!(status.success());
        };
        run(b"nemesis\0install\0--update\0");
        assert!(names.iter().all(|n| disk.join(n).exists()));
        assert!(record.exists() && scratch.exists() && control.join("DCore.off").exists());
        assert!(trace.is_file() && trace_tmp.is_symlink());
        assert!(collect_files.iter().all(|path| path.is_file()));
        assert!([&bridge, &bridge_tmp, &exit, &spill, &dex, &tbt].iter().all(|p| p.is_file()));
        run(b"nemesis\0uninstall\0danpung\0");
        assert!(names.iter().all(|n| !disk.join(n).exists()));
        assert!(!record.exists() && !scratch.exists() && !control.join("DCore.off").exists());
        assert!(!trace.exists() && !trace_tmp.is_symlink());
        assert!(collect_files.iter().all(|path| !path.exists()));
        assert!([&bridge, &bridge_tmp, &exit, &spill, &dex, &tbt].iter().all(|p| !p.exists()));
        assert!(unrelated.is_file());
        assert!(other.is_file());
        assert_eq!(fs::read_to_string(&outside).unwrap(), "sentinel");
        for name in ["cc.layout", "keepbt0.migrated", "settings.conf"] {
            assert!(control.join(name).exists());
        }
        assert!(!control.join("cpcc.preset.1").is_symlink());
        assert_eq!(
            fs::read_to_string(props.join("persist.iap2.data.control")).unwrap(),
            "f"
        );
    }
}
