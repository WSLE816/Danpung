// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;

fn identifier(s: &str) -> bool {
    !s.is_empty()
        && s.bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
}
fn build_id(line: &str) -> io::Result<String> {
    let mut iter = line.split_ascii_whitespace();
    let label = iter
        .next()
        .filter(|s| identifier(s))
        .ok_or_else(|| io::Error::other("build"))?;
    let mut waves = iter.filter_map(|s| s.strip_prefix("wave="));
    match (waves.next(), waves.next()) {
        (None, None) => Ok(label.to_string()),
        (Some(wave), None) if identifier(wave) => Ok(format!("{label}+{wave}")),
        _ => Err(io::Error::other("wave")),
    }
}
// package_format.validate_native_build와 같이 정식 Native의 명시적 표식만 허용한다.
fn native_release_build(line: &str) -> bool {
    let mut variant = false;
    let mut tier = false;
    for token in line.split_ascii_whitespace().skip(1) {
        let key = token.split_once('=').map_or(token, |(key, _)| key);
        match key {
            "variant" if !variant && token == "variant=native" => variant = true,
            "tier" if !tier && token == "tier=official-release" => tier = true,
            "variant" | "tier" | "native_test" | "native_release" | "universal_test"
            | "build_tier" | "test_build" | "all_fast_test" | "neev040_fast_test"
            | "neev_fast_test" | "neev_ax1_fast_test" => return false,
            _ => {}
        }
    }
    variant && tier
}

fn fast_test_build(line: &str) -> bool {
    let tokens = || line.split_ascii_whitespace().skip(1);
    if tokens().any(|token| token == "tier=official-release") {
        return false;
    }
    // Universal과 Native 시험본은 전용 표식을 각 한 번만 허용한다.
    let key = |token: &str, name: &str| token == name
        || token.strip_prefix(name).is_some_and(|rest| rest.starts_with('='));
    for (variant, marker, value, other) in [
        ("variant=universal", "universal_test", "universal_test=1", "native_test"),
        ("variant=native", "native_test", "native_test=1", "universal_test"),
    ] {
        if !tokens().any(|t| t == variant || key(t, marker)) {
            continue;
        }
        let once = |name: &str, expected: &str| tokens().filter(|t| key(t, name)).eq([expected]);
        return once("variant", variant)
            && once("tier", "tier=fast-test")
            && once(marker, value)
            && !tokens().any(|t| key(t, other) || key(t, "build_tier") || key(t, "test_build"));
    }
    let mut variants = tokens().filter_map(|token| token.strip_prefix("variant="));
    let variant = variants.next();
    if variants.next().is_some() {
        return false;
    }
    variant.is_some_and(|v| identifier(v) && v.ends_with("-fast"))
        || tokens().any(|token| {
            matches!(token, "tier=fast-test" | "build_tier=fast-test" | "test_build" | "test_build=true" | "test_build=1")
        })
}
fn installed_build() -> Option<String> {
    let dir = path(APP);
    if !super::checked_dir(&dir) { return None; }
    read_text(&dir.join("BUILD"), 4096).ok()
}

pub(crate) fn release_tier() -> &'static str {
    installed_build().as_deref().map_or("unknown", channel)
}

pub(crate) fn installed_native() -> bool {
    installed_build().is_some_and(|text| {
        channel(&text) != "unknown" && text.lines().next().is_some_and(|line| {
            line.split_ascii_whitespace().any(|token| token == "variant=native")
        })
    })
}

// Only validated numeric revision fields can cross the control/log boundary.
// Read tier and revisions from the same file once, even during an upgrade.
pub(crate) fn build_receipt() -> String {
    receipt(installed_build().as_deref().unwrap_or_default())
}

const BOOT_BUILD: &str = "d.build.boot";

fn version(v: &str) -> bool {
    v.len() <= 24
        && v.starts_with(|c: char| c.is_ascii_digit())
        && v.bytes().all(|b| b.is_ascii_digit() || b".-r".contains(&b))
}

fn started<'a>(record: &'a str, boot: &str) -> Option<&'a str> {
    let mut fields = record.split_ascii_whitespace();
    match (fields.next(), fields.next(), fields.next(), fields.next()) {
        (Some("v1"), Some(id), Some(build), None) if id == boot => Some(build),
        _ => None,
    }
}

// Apps keep running the code they loaded at boot. Only the first install of a
// boot still sees that version in d.build. "-" means none was installed.
fn remember_boot_build(control: &Dir) {
    let boot = crate::ctl::boot();
    let text = |name| read_text(&control.child(name), 4096).unwrap_or_default();
    if boot.is_empty() || started(&text(BOOT_BUILD), &boot).is_some() {
        return;
    }
    let old = text("d.build"); // danpung-<version>+<wave>
    let old = old.trim_end().strip_prefix("danpung-").and_then(|s| s.split('+').next());
    let old = old.filter(|v| version(v)).unwrap_or("-");
    // Diagnostic only. A failed write must never fail the installation.
    let _ = control.atomic(BOOT_BUILD, format!("v1 {boot} {old}\n").as_bytes(), 0o600);
}

/// The installed version, and whether the car has been restarted since.
pub(crate) fn release_receipt() -> String {
    let text = |dir, name| read_text(&path(dir).join(name), 256).unwrap_or_default();
    release(
        installed_build().as_deref().unwrap_or_default(),
        &crate::ctl::boot(),
        &text(NATIVE, "generation"),
        &text(CONTROL, BOOT_BUILD),
    )
}

fn release(build: &str, boot: &str, generation: &str, record: &str) -> String {
    let mut out = String::new();
    let label = build.split_ascii_whitespace().next().unwrap_or_default();
    if let Some(v) = label.strip_prefix("danpung-").filter(|v| version(v)) {
        out = format!("build={v}\n");
    }
    let pending = pending(generation, boot);
    out.push_str(&format!("reboot_pending={pending}\n"));
    if let Some(v) = started(record, boot).filter(|v| pending == "1" && version(v)) {
        out.push_str(&format!("boot_build={v}\n"));
    }
    out
}

fn pending(generation: &str, boot: &str) -> &'static str {
    let mut fields = generation.split_ascii_whitespace();
    match (fields.next(), fields.nth(1), fields.next()) {
        (Some("v2"), Some(id), None) if !boot.is_empty() && id.len() == 36 => {
            if id == boot { "1" } else { "0" }
        }
        _ => "unknown",
    }
}

/// 설치한 뒤 아직 다시 시작하지 않았는지 `1`, `0`, `unknown`으로 답한다.
pub(crate) fn reboot_pending() -> &'static str {
    let generation = read_text(&path(NATIVE).join("generation"), 256).unwrap_or_default();
    pending(&generation, &crate::ctl::boot())
}

fn receipt(text: &str) -> String {
    let tier = channel(text);
    let mut out = format!("build_tier={tier}\n");
    if tier != "unknown" {
        if let Some(revisions) = text.lines().nth(1) {
            for pair in revisions.split_ascii_whitespace() {
                out.push_str(pair);
                out.push('\n');
            }
        }
    }
    out
}

// A packaged BUILD can also carry the three revision receipts on line two.
// Never interpret a hidden tier/variant there, or infer a tier from dev mode.
fn channel(text: &str) -> &'static str {
    let mut lines = text.lines();
    let Some(line) = lines.next() else { return "unknown" };
    if build_id(line).is_err() { return "unknown"; }
    if let Some(revisions) = lines.next() {
        let mut pairs = revisions.split_ascii_whitespace();
        for name in ["commit", "product_commit", "test_commit"] {
            let Some((key, hash)) = pairs.next().and_then(|p| p.split_once('=')) else { return "unknown" };
            if key != name || hash.len() != 40 || !hash.bytes().all(|b| b.is_ascii_hexdigit()) {
                return "unknown";
            }
        }
        if pairs.next().is_some() || lines.next().is_some() { return "unknown"; }
    }
    if native_release_build(line) { "official-release" }
    else if fast_test_build(line) && line.split_ascii_whitespace().filter(|v| v.starts_with("tier=")).eq(["tier=fast-test"]) {
        "fast-test"
    } else { "unknown" }
}

fn remove_legacy_keys() -> io::Result<()> {
    let dir = match Dir::open(&path(DIPO)) {
        Ok(dir) => dir,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e),
    };
    for id in [0, 1, 3] {
        for suffix in [".key", ".key.tmp"] {
            unlink(&dir.child(&format!("cpc-vs-{id}{suffix}")))?;
        }
    }
    replyln!("d_legacy_keys_removed=1");
    Ok(())
}
fn restore_build_flags(control: &Dir, id: &str) -> io::Result<()> {
    let args = ["apply", "DLanes", "DCarPlay", "DAA"].map(str::to_owned);
    if crate::ctl::app_guard_clean(&args) != 0 {
        return Err(io::Error::other("d_flags"));
    }
    // 두 번 충돌한 공조 감독자는 서버 없이 기다리기만 하고 퓨즈를 다시 읽지 않는다. 업데이트하는 동안 띄워 둔 감독자가
    // 그런 상태면 퓨즈를 지울 때 함께 끝낸다. 설치 끝에 새 버전으로 시작한다.
    if crate::service::read_count(&control.child("dcrash.climate"), &crate::ctl::boot()).is_none() {
        let _ = quiet(&path(NEMESIS)).args(["service", "stop", "danpung/dp-climate"]).status();
    }
    let mut cleared = false;
    for entry in fs::read_dir(control.base())? {
        let entry = entry?;
        if entry
            .file_name()
            .to_str()
            .is_some_and(|s| s == "D.off" || s.starts_with("dcrash."))
        {
            unlink(&entry.path())?;
            cleared = true;
        }
    }
    if cleared {
        prop::set("sys.danpung.doff_cleared", "1")?;
    }
    control.atomic("d.build", format!("{id}\n").as_bytes(), 0o644)
}
fn update_build(control: &Dir, line: &str) -> io::Result<()> {
    let id = build_id(line)?;
    let marker = control.child("d.build");
    let current = || read_text(&marker, 4096).is_ok_and(|s| s.lines().next() == Some(id.as_str()));
    if current() {
        return Ok(());
    }
    crate::ctl::with_install_lock(|| {
        if current() {
            return Ok(());
        }
        if exists(&marker) && !regular(&marker) {
            return Err(invalid());
        }
        remember_boot_build(control);
        restore_build_flags(control, &id)
    })
}
fn recover_kept(control: &Dir, nem: &Dir) -> io::Result<()> {
    let kept = nem.child("danpung-settings.conf");
    if !regular(&kept) {
        return Ok(());
    }
    crate::ctl::with_install_lock(|| {
        if !exists(&control.child("settings.conf")) {
            let data = read_file(&kept, 16384)?;
            control.atomic("settings.conf", &data, 0o644)?;
            if read_file(&control.child("settings.conf"), 16384)? != data {
                return Err(invalid());
            }
        }
        if regular(&control.child("settings.conf")) {
            unlink(&kept)?;
        }
        Ok(())
    })
}
fn adb_mitigate(control: &Dir) -> io::Result<()> {
    let legacy = path(ADB_LEGACY);
    let saved = control.child("adb.saved");
    if !exists(&saved) && regular(&legacy) {
        fs::rename(&legacy, &saved)?;
    }
    if prop::get(ADB_ENABLE)?.as_str() != "1" {
        return Ok(());
    }
    let old = if exists(&saved) {
        read_text(&saved, 128)?
    } else {
        String::new()
    };
    let empty = prop::get(ADB_PORT)?.is_empty();
    let port_owned = empty || old.lines().any(|s| s == "port");
    let record = if port_owned {
        "port\nenable\n"
    } else {
        "enable\n"
    };
    control.atomic("adb.saved", record.as_bytes(), 0o600)?;
    // 기존 OEM TCP 디버그가 이미 켜진 경우에만 포트 구성을 보전하고 충돌하는 eth0 트리거를 해제한다.
    if empty {
        prop::set(ADB_PORT, "5555")?;
    }
    prop::set(ADB_ENABLE, "0")
}
fn install_epoch() -> io::Result<()> {
    let native = Dir::open(&path(NATIVE)).map_err(|_| io::Error::other("native_dir"))?;
    let uuid = |p: &str, key: &str| -> io::Result<String> {
        let bytes = fs::read_to_string(path(p)).map_err(|_| io::Error::other(key.to_string()))?;
        let id = bytes.trim_end();
        if id.len() != 36
            || !id.bytes().enumerate().all(|(i, b)| {
                if matches!(i, 8 | 13 | 18 | 23) {
                    b == b'-'
                } else {
                    b.is_ascii_digit() || (b'a'..=b'f').contains(&b)
                }
            })
        {
            return Err(io::Error::other("epoch_format"));
        }
        Ok(id.to_owned())
    };
    let gen = uuid("/proc/sys/kernel/random/uuid", "epoch_read")?;
    let boot = uuid("/proc/sys/kernel/random/boot_id", "boot_read")?;
    for name in ["generation", "generation.new"] {
        let p = native.child(name);
        if exists(&p) && !regular(&p) {
            return Err(io::Error::other("epoch_path"));
        }
    }
    native
        .atomic("generation", format!("v2 {gen} {boot}\n").as_bytes(), 0o600)
        .map_err(|_| io::Error::other("epoch_write"))?;
    prop::set("sys.danpung.native.gen", &gen).map_err(|_| io::Error::other("epoch_prop"))?;
    let _ = quiet(&path("/system/bin/log"))
        .args(["-p", "i", "-t", "DanpungNativeEpoch", &gen])
        .status();
    Ok(())
}
fn safe_state() -> Option<bool> {
    let status = nemesis_status().ok()?;
    let mut tokens = status
        .lines()
        .next()?
        .split_ascii_whitespace()
        .filter_map(|s| s.strip_prefix("safe="));
    match (tokens.next(), tokens.next()) {
        (Some("0"), None) => Some(false),
        (Some("1"), None) => Some(true),
        _ => None,
    }
}
fn apply_settings(line: Option<&str>) -> io::Result<()> {
    crate::ctl::clear_light_test()?;
    crate::ctl::dirs()?;
    let _lab_guard = crate::ctl::lab::reset()?;
    if let Some(line) = line.filter(|line| fast_test_build(line)) {
        let label = line.split_ascii_whitespace().next().ok_or_else(invalid)?;
        return crate::ctl::install_fast_test_settings(label).map_err(|_| io::Error::other("fast_settings"));
    }
    // 기존 출고 설치는 USB의 개발 모드 설정을 먼저 적용한다.
    if crate::ctl::install_dev().is_err() {
        diagnostic!("단풍 설치 후 개발자 설정 적용이 보류되었습니다.");
    }
    if crate::ctl::install_settings().is_err() {
        diagnostic!("단풍 설치 후 사용자 설정 적용이 보류되었습니다.");
    }
    Ok(())
}

// An external adapter checks that its consumer exists before publishing.
// Never chmod an existing directory or touch the adapter's offer, even on
// uninstall. Only a directory created here, and still empty, may go away.
pub(super) fn adapter_mailbox(nem: &Dir, install: bool) -> io::Result<()> {
    const MARK: &str = ".danpung-reader";
    let dir = nem.child("epp");
    if install {
        match fs::DirBuilder::new().mode(0o700).create(&dir) {
            Ok(()) => nem.walk_child("epp")?.atomic(MARK, b"1\n", 0o600),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => Ok(()),
            Err(e) => Err(e),
        }
    } else {
        let marker_dir = nem.walk_child("epp")?;
        let mark = marker_dir.child(MARK);
        if regular(&mark) && read_file(&mark, 2)? == b"1\n" {
            unlink(&mark)?;
            let _ = fs::remove_dir(dir);
        }
        Ok(())
    }
}

pub(super) fn run() -> io::Result<()> {
    let nem = Dir::open(&path("/data/nemesis"))?;
    let app = Dir::open(&path(APP))?;
    let _bin = Dir::open(&path(APP).join("bin"))?;
    let _manager = Dir::open(&path(APP).join("dp-manager"))?;
    let control =
        Dir::ensure(&path(CONTROL), 0o755).map_err(|_| io::Error::other("control_path"))?;
    remove_legacy_keys().map_err(|_| io::Error::other("legacy_keys"))?;
    let safe = control.child("D.off.safemode");
    if exists(&safe) && safe_state() == Some(false) {
        unlink(&safe)?;
        prop::set("sys.danpung.doff_cleared", "1").map_err(|_| io::Error::other("safemode"))?;
    }
    let build = app.child("BUILD");
    let build = if exists(&build) {
        Some(read_text(&build, 4096)?)
    } else {
        None
    };
    let line = build.as_deref().and_then(|text| text.lines().next());
    if let Some(line) = line {
        update_build(&control, line)?;
    } else if build.is_some() {
        return Err(io::Error::other("build"));
    }
    recover_kept(&control, &nem)?;
    apply_settings(line)?;
    let _ = adapter_mailbox(&nem, true);
    crate::ctl::ev::announce();
    let layout = control.child("cc.layout");
    if layout.is_symlink() {
        unlink(&layout)?;
    }
    if adb_mitigate(&control).is_err() {
        diagnostic!("단풍 설치 후 기존 ADB 경로 설정을 보전하지 못했습니다.");
    }
    if let Ok(bin) = Dir::open(&path(APP).join("bin")) {
        let dcore = bin.child("DCore");
        if regular(&dcore) {
            fs::set_permissions(dcore, fs::Permissions::from_mode(0o755))?;
        }
    }
    for name in [
        "danpung-stock",
        "danpung-lifecycle",
        "danpung-stage",
        "leafia-lifecycle",
        "leafia-kr-lifecycle",
        "leafia-control",
    ] {
        let old = nem.child(name);
        if fs::symlink_metadata(&old).is_ok_and(|m| m.is_dir()) {
            let _ = fs::remove_dir_all(old);
        }
    }
    dalvik_clean(false, true, false);
    stale_pids();
    install_epoch()?;
    sync();
    start_climate();
    Ok(())
}
/// 킬스위치와 안전 모드가 없을 때만 공조 서비스의 시작을 맡긴다. NEMESIS는 이미 실행 중인 서비스를 그대로 둔다.
pub(super) fn start_climate() -> bool {
    ["D.off", "D.off.safemode", "DCore.off", "DClimate.off"]
        .iter()
        .all(|f| !exists(&path(CONTROL).join(f)))
        && safe_state() == Some(false)
        && quiet(&path(NEMESIS))
            .args(["service", "start", "danpung/dp-climate"])
            .status()
            .is_ok_and(|s| s.success())
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_a_new_empty_adapter_directory_is_owned() {
        use std::os::unix::fs::symlink;
        let root = std::env::temp_dir().join(format!("dp-offer-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let parent = Dir::open(&root).unwrap();
        let dir = root.join("epp");
        let offer = dir.join("external-ap");
        let sentinel = b"synthetic opaque fixture";
        adapter_mailbox(&parent, true).unwrap();
        assert_eq!(fs::metadata(&dir).unwrap().mode() & 0o777, 0o700);
        adapter_mailbox(&parent, false).unwrap();
        assert!(!dir.exists());
        adapter_mailbox(&parent, true).unwrap();
        fs::write(&offer, sentinel).unwrap();
        adapter_mailbox(&parent, true).unwrap();
        adapter_mailbox(&parent, false).unwrap();
        assert_eq!(fs::read(&offer).unwrap(), sentinel);
        fs::remove_file(offer).unwrap();
        fs::set_permissions(&dir, fs::Permissions::from_mode(0o755)).unwrap();
        adapter_mailbox(&parent, true).unwrap();
        adapter_mailbox(&parent, false).unwrap();
        assert_eq!(fs::metadata(&dir).unwrap().mode() & 0o777, 0o755);
        fs::remove_dir(&dir).unwrap();
        symlink(&root, &dir).unwrap();
        adapter_mailbox(&parent, true).unwrap();
        assert!(adapter_mailbox(&parent, false).is_err());
        assert!(!root.join(".danpung-reader").exists());
        fs::remove_file(&dir).unwrap();
        fs::remove_dir(&root).unwrap();
    }

    #[test]
    fn build_and_wave_together_identify_reinstall() {
        assert_eq!(
            build_id("danpung-r4 wave=097r4 test=1").unwrap(),
            "danpung-r4+097r4"
        );
        assert!(build_id("a wave=r3 wave=r4").is_err());
        assert!(build_id("a wave=../x").is_err());
    }

    #[test]
    fn restart_state_uses_only_this_boot_and_numeric_versions() {
        let (now, old) = ("2".repeat(36), "1".repeat(36));
        let line = "danpung-1.0.4-r0 variant=native wave=1.0.4-r0\n";
        let gen = |boot: &str| format!("v2 {} {boot}\n", "3".repeat(36));
        let mark = |boot: &str, v: &str| format!("v1 {boot} {v}\n");
        let show = |generation: &str, record: &str| release(line, &now, generation, record);
        let pending = "build=1.0.4-r0\nreboot_pending=1\n";
        assert_eq!(show(&gen(&now), &mark(&now, "1.0.3-r4")), format!("{pending}boot_build=1.0.3-r4\n"));
        // A reinstall of the same version, a first install, or a record of another boot.
        for record in ["", &mark(&now, "-"), &mark(&old, "1.0.3-r4"), &mark(&now, "1.0.3-r4 x"),
                       &mark(&now, "1.0.3-r4/private"), &mark(&now, &"1".repeat(25)), "v1"] {
            assert_eq!(show(&gen(&now), record), pending, "{record}");
        }
        // The restarted car ignores what the previous boot was running.
        for record in [mark(&old, "1.0.3-r4"), mark(&now, "1.0.3-r4")] {
            assert_eq!(show(&gen(&old), &record), "build=1.0.4-r0\nreboot_pending=0\n");
        }
        for generation in ["", "v2", "v1 3 2", "v2 3 short", &format!("{} x", gen(&now).trim_end())] {
            assert_eq!(show(generation, &mark(&now, "1.0.3-r4")), "build=1.0.4-r0\nreboot_pending=unknown\n");
        }
        assert_eq!(release(line, "", &gen(&now), ""), "build=1.0.4-r0\nreboot_pending=unknown\n");
        for build in ["", "danpung-", "danpung-r4", "danpung-private", "1.0.4-r0"] {
            assert_eq!(release(build, &now, &gen(&old), ""), "reboot_pending=0\n", "{build}");
        }
    }

    #[test]
    fn fast_test_build_requires_an_install_metadata_token() {
        for tokens in [
            "variant=fast tier=fast-test", "variant=neev040-fast", "variant=neev-fast",
            "variant=neev-ax1-fast", "variant=fast build_tier=fast-test", "variant=fast test_build",
            "variant=fast test_build=true", "variant=fast test_build=1",
        ] {
            assert!(fast_test_build(&format!("danpung-0.9.7-r5 {tokens} wave=097r5")));
        }
        for tokens in [
            "variant=fast", "variant=fast tier=official-release", "variant=universal",
            "variant=neev-fast tier=official-release",
            "variant=fast tier=official-release tier=fast-test",
            "variant=fast test_build=true tier=official-release",
            "variant=universal tier=fast-test", "variant=fast test_build=false",
            "variant=fast target=neev-fast", "variant=fast tier=fast-test-other",
            "variant=neev-fast variant=fast", "variant=../neev-fast",
        ] {
            assert!(!fast_test_build(&format!("danpung-0.9.7-r5 {tokens}")));
        }
    }

    #[test]
    fn notice_accepts_real_revision_line_without_extra_markers() {
        let sha = "a".repeat(40);
        let revisions = format!("commit={sha} product_commit={sha} test_commit={sha}\n");
        for (tier, extra) in [("official-release", ""), ("fast-test", " native_test=1")] {
            let line = format!("danpung-test target=GEN5W variant=native tier={tier}{extra} wave=test\n");
            assert_eq!(channel(&line), tier);
            assert_eq!(channel(&format!("{line}{revisions}")), tier);
            let report = receipt(&format!("{line}{revisions}"));
            assert_eq!(report.lines().count(), 4);
            assert!(report.starts_with(&format!("build_tier={tier}\ncommit=")));
            assert_eq!(receipt(&format!("{line}{revisions} extra=oops")), "build_tier=unknown\n");
            assert!(!report.contains("target="));
            for bad in ["tier=official-release", "variant=native", "commit=1234", "test_build"] {
                assert_eq!(channel(&format!("{line}{revisions}{bad}")), "unknown");
                assert_eq!(channel(&format!("{line}{} {bad}", revisions.trim())), "unknown");
            }
        }
    }

    #[test]
    fn native_release_requires_one_variant_and_tier_without_trial_markers() {
        let line = "danpung-0.9.9-r5 target=NEEV variant=native tier=official-release wave=0.9.9-r5";
        assert!(native_release_build(line));
        assert!(!fast_test_build(line));
        for invalid in ["dp variant=native", "dp tier=official-release",
                        "dp variant=fast tier=official-release", "dp variant=native tier=fast-test"] {
            assert!(!native_release_build(invalid));
        }
        for extra in ["variant=native", "variant=fast", "tier=official-release", "tier=fast-test",
                      "build_tier=fast-test", "native_test=0", "native_release", "universal_test=1",
                      "test_build", "all_fast_test", "neev_fast_test=1", "neev040_fast_test",
                      "neev_ax1_fast_test"] {
            assert!(!native_release_build(&format!("{line} {extra}")), "{extra}");
        }
    }

    #[test]
    fn native_test_is_explicit_and_cannot_mix_with_universal() {
        let label = "danpung-0.9.9-r5 variant=native tier=fast-test";
        assert!(!fast_test_build(label));
        let test = format!("{label} native_test=1");
        assert!(fast_test_build(&test));
        for suffix in ["native_test=1", "universal_test=1", "variant=fast", "tier=other", "test_build"] {
            assert!(!fast_test_build(&format!("{test} {suffix}")));
        }
        assert!(!fast_test_build("dp variant=fast tier=fast-test native_test=1"));
        assert!(!fast_test_build("dp variant=universal tier=fast-test universal_test=1 native_test=1"));
    }

    #[test]
    fn universal_test_requires_unique_explicit_markers() {
        let line = "danpung-0.9.9-r4 variant=universal tier=fast-test universal_test=1 wave=099r4";
        assert!(fast_test_build(line));
        for extra in [
            "variant=universal", "variant=fast", "tier=fast-test", "tier=official-release",
            "tier=other", "universal_test=1", "universal_test=0", "universal_test",
            "test_build=true", "build_tier=fast-test",
        ] {
            assert!(!fast_test_build(&format!("{line} {extra}")), "{extra}");
        }
        for tokens in [
            "tier=fast-test universal_test=1", "variant=universal universal_test=1",
            "variant=universal tier=official-release universal_test=1",
            "variant=universal tier=fast-test universal_test=0",
            "variant=universal tier=fast-test universal_test=10",
            "variant=universal build_tier=fast-test universal_test=1",
            "variant=fast tier=fast-test universal_test=1",
        ] {
            assert!(!fast_test_build(&format!("danpung-0.9.9-r4 {tokens}")), "{tokens}");
        }
    }

    #[test]
    fn fixture_fast_test_install_settings() {
        let Ok(kind) = std::env::var("DANPUNG_FIXTURE_INSTALL_SETTINGS") else { return };
        let build = path(APP).join("BUILD");
        let control = path(CONTROL);
        let settings = control.join("settings.conf");
        let check_fixed = || {
            let conf=fs::read_to_string(&settings).unwrap();
            assert_eq!(conf.lines().count(),31);
            assert!(conf.lines().any(|line| line == "knob_focus=off"));
            assert_eq!(prop::get("persist.danpung.knob.focus").unwrap(), "0");
            assert!(conf.lines().any(|line| line == "projection_climate=on"));
            assert_eq!(prop::get("persist.danpung.proj.climate").unwrap(), "1");
            for flag in d_common::contract_generated::settings::INTERNAL {
                assert!(!conf.lines().any(|l|l.split_once('=').is_some_and(|(k,_)|k==flag.key)));
                let expected = match flag.key {
                    "aa_version" => "6.1",
                    "cp_keepbt" => "0",
                    _ => "1",
                };
                assert_eq!(prop::get(flag.property).unwrap(), expected, "{}",flag.key);
            }
            assert_eq!(fs::read_to_string(control.join("aa_version")).unwrap(), "6.1\n");
            for name in ["cpclimate.on", "cptheme.on"] {
                assert!(control.join(name).is_file());
            }
        };
        let apply = |line: &str| {
            fs::write(&build, format!("{line}\n")).unwrap();
            apply_settings(Some(line)).unwrap();
            check_fixed();
        };
        let value = |key| {
            let conf = fs::read_to_string(&settings).unwrap();
            conf.lines()
                .filter_map(|line| line.split_once('='))
                .find_map(|(k, v)| (k == key).then(|| v.to_owned()))
                .unwrap()
        };
        let check_retired = || {
            assert!(!fs::read_to_string(&settings).unwrap().contains("always_lanes="));
            assert!(prop::get("persist.danpung.lanes.always").unwrap().is_empty());
            assert!(!path("/data/property/persist.danpung.lanes.always").exists());
        };
        let check_boot = || {
            use std::os::unix::fs::MetadataExt;
            let protected = control.join("cptheme.guard");
            fs::write(&protected, b"guarded\n").unwrap();
            prop::set("sys.danpung.cpstd.guard", "1").unwrap();
            let before = fs::read(&settings).unwrap();
            for flag in d_common::contract_generated::settings::INTERNAL {
                prop::set(flag.property, if flag.default == "off" { "1" } else { "0" }).unwrap();
            }
            for f in ["cpclimate.on", "cptheme.on", "aa_version"] {
                fs::remove_file(control.join(f)).unwrap();
            }
            crate::ctl::restore_guidance().unwrap();
            check_fixed();
            assert_eq!(before, fs::read(&settings).unwrap());
            let inodes = || ["settings.conf", "cpclimate.on", "cptheme.on", "aa_version"]
                .map(|f| fs::metadata(control.join(f)).unwrap().ino());
            let stable = inodes();
            crate::ctl::restore_guidance().unwrap();
            assert_eq!(stable, inodes(), "clean boot must not recreate settings or gates");
            assert_eq!(fs::read(&protected).unwrap(), b"guarded\n");
            assert_eq!(prop::get("sys.danpung.cpstd.guard").unwrap(), "1");
        };
        let check_fast = |log| {
            assert!(crate::ctl::dev_on());
            check_retired();
            assert_eq!(value("aa_stock_lanes"), "off");
            for (key, expected) in [
                ("cp_dock", "left"),
                ("cp_appearance", "auto"), ("cp_fps", "60"), ("log", log),
            ] {
                assert_eq!(value(key), expected, "{key}");
            }
            assert_eq!(prop::get("persist.danpung.cp.dock").unwrap(), "left");
            assert_eq!(prop::get("persist.danpung.cp.climate").unwrap(), "1");
            assert_eq!(prop::get("persist.danpung.cp.theme").unwrap(), "1");
            assert!(control.join("cpclimate.on").is_file());
            assert!(control.join("cptheme.on").is_file());
        };
        if kind == "native-release" {
            let line = "danpung-0.9.9-r5 variant=native tier=official-release wave=0.9.9-r5";
            apply(line);
            check_boot();
            assert!(!crate::ctl::dev_on());
            assert_eq!(value("cp_dock"), "auto");
            assert_eq!(prop::get("persist.danpung.cp.dock").unwrap(), "auto");
            assert_eq!(value("arrival_hold"), "off");
            assert_eq!(prop::get("persist.danpung.arrival").unwrap(), "0");
            check_retired();
            assert_eq!(value("aa_stock_lanes"), "off");
            assert_eq!(value("log"), "off");
            // An update outside development mode must publish auto even if
            // a previous installation saved a manual dock or left stale properties.
            for prior in ["auto", "bottom", "left"] {
                fs::write(&settings, format!("cp_dock={prior}\ncp_scale=92\n")).unwrap();
                prop::set("persist.danpung.cp.dock", "bottom").unwrap();
                apply(line);
                assert_eq!(value("cp_dock"), "auto");
                assert_eq!(prop::get("persist.danpung.cp.dock").unwrap(), "auto");
                assert_eq!(value("cp_scale"), "92");
            }
            fs::write(&settings, b"cp_climate=off\ncp_theme=off\ncp_stability=off\ncp_rear_defrost=on\n").unwrap();
            apply(line);
            apply(line);
            assert_eq!(value("aa_stock_lanes"), "off");
            // Keep the AA choice from r0 but remove both copies of its retired idle setting.
            fs::write(&settings, b"aa_stock_lanes=on\nalways_lanes=on\naa_version=1.6\n").unwrap();
            prop::set("persist.danpung.lanes.always", "1").unwrap();
            apply(line);
            assert_eq!(value("aa_stock_lanes"), "on");
            assert_eq!(prop::get("persist.danpung.aa.lanes").unwrap(), "1");
            check_retired();
            return;
        }
        if matches!(kind.as_str(), "fast-test" | "universal-test" | "native-test") {
            let line = if kind == "native-test" {
                "danpung-0.9.9-r5 variant=native tier=fast-test native_test=1 wave=099r5"
            } else if kind == "universal-test" {
                "danpung-0.9.9-r4 variant=universal tier=fast-test universal_test=1 wave=099r4"
            } else {
                "danpung-0.9.7-r5 variant=fast tier=fast-test wave=097r5"
            };
            apply(line);
            check_fast("off");
            check_boot();
            assert_eq!(value("tunnel_guide"), "on");
            assert!(!fs::read_to_string(&settings).unwrap().contains("tunnel_max_s="));
            assert!(!fs::read_to_string(&settings).unwrap().contains("tunnel_exit_s="));
            assert_eq!(value("arrival_hold"), "on");
            assert_eq!(prop::get("persist.danpung.arrival").unwrap(), "1");
            assert_eq!(
                fs::read_to_string(control.join("dev.origin")).unwrap(),
                format!("v1 {} fast-test\n", line.split_ascii_whitespace().next().unwrap())
            );
            assert_eq!(prop::get("persist.danpung.cp.stab").unwrap(), "1");
            fs::write(&settings, b"cp_climate=on\ncp_theme=off\ncp_dock=bottom\ncp_appearance=dark\ncp_fps=30\naa_climate=off\nlog=on\ncp_stability=off\n").unwrap();
            crate::ctl::install_settings().unwrap();
            check_fixed();
            assert_eq!(value("cp_dock"), "bottom");
            assert_eq!(prop::get("persist.danpung.cp.dock").unwrap(), "bottom");
            assert_eq!(value("cp_appearance"), "dark");
            assert_eq!(value("cp_fps"), "30");
            assert!(crate::ctl::dev_on());
            apply(line);
            check_fast("on");
            assert_eq!(value("arrival_hold"), "off");
            if kind == "native-test" {
                fs::write(&settings, b"aa_stock_lanes=on\nalways_lanes=on\ncp_stability=off\n").unwrap();
                prop::set("persist.danpung.lanes.always", "1").unwrap();
                apply(line);
                check_retired();
                assert_eq!(value("arrival_hold"), "on");
                assert_eq!(prop::get("persist.danpung.arrival").unwrap(), "1");
                assert_eq!(value("aa_stock_lanes"), "on");
                assert_eq!(prop::get("persist.danpung.aa.lanes").unwrap(), "1");
                // Generate a canonical r5 active snapshot with an independently
                // computed header. Never auto-activate a saved draft.
                let nav = control.join("nav.active");
                let old = fs::read_to_string(&nav).unwrap();
                let (_, body) = old.split_once('\n').unwrap();
                for (limit, expected) in [(180, "on"), (0, "off")] {
                    let custom = format!("{body}\n[tunnel]\nmax_s = {limit}\nexit_s = 8\n");
                    let hash = d_common::sha256(format!("3:1\n{custom}").as_bytes());
                    let digest = hash.iter().map(|x| format!("{x:02x}")).collect::<String>();
                    let snapshot = format!("# Danpung 3 1 {digest}\n{custom}");
                    fs::write(&nav, &snapshot).unwrap();
                    fs::write(&settings, b"aa_stock_lanes=on\ncp_stability=off\n").unwrap();
                    apply(line);
                    assert_eq!(value("tunnel_guide"), expected);
                    assert!(!fs::read_to_string(&settings).unwrap().contains("tunnel_max_s="));
                    assert!(!fs::read_to_string(&settings).unwrap().contains("tunnel_exit_s="));
                    assert_eq!(fs::read_to_string(&nav).unwrap(), snapshot);
                    assert_eq!(prop::get("sys.danpung.nav").unwrap().split(',').count(), 13);
                    fs::write(&settings, b"tunnel_guide=off\ntunnel_exit_s=2\ntunnel_max_s=20\ncp_stability=off\n").unwrap();
                    apply(line);
                    assert_eq!(value("tunnel_guide"), "off");
                    assert!(!fs::read_to_string(&settings).unwrap().contains("tunnel_max_s="));
                    assert!(!fs::read_to_string(&settings).unwrap().contains("tunnel_exit_s="));
                }
            }
        } else {
            let line = format!("danpung-0.9.7-r5 variant={kind} tier=official-release wave=097r5");
            apply(&line);
            assert!(!crate::ctl::dev_on());
            assert_eq!(prop::get("persist.danpung.cp.stab").unwrap(), "1");
            fs::write(&settings, b"cp_climate=on\ncp_theme=on\naa_climate=on\nlog=on\ncp_stability=off\n").unwrap();
            apply(&line);
            assert!(!crate::ctl::dev_on());
            assert_eq!(value("log"), "on");
        }
        check_fixed();
    }

    #[test]
    fn fast_test_preset_is_reapplied_only_on_install() {
        let root = std::env::temp_dir().join(format!("dp-install-settings-{}", std::process::id()));
        struct Temp(PathBuf);
        impl Drop for Temp {
            fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
        }
        fs::create_dir(&root).unwrap();
        let _temp = Temp(root.clone());
        for kind in ["fast-test", "universal-test", "native-test", "native-release", "fast", "universal"] {
            let root = root.join(kind);
            for dir in [APP, CONTROL, "/data/data/com.daudio.app.dipo/files",
                "/data/data/com.google.android.projection.sink/files", "/data/property", "/props"] {
                fs::create_dir_all(root.join(dir.trim_start_matches('/'))).unwrap();
            }
            let status = Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "hooks::install::tests::fixture_fast_test_install_settings", "--nocapture"])
                .env("DANPUNG_FIXTURE_INSTALL_SETTINGS", kind)
                .env("DANPUNG_ROOT", &root)
                .env("DANPUNG_PROP_MOCK_DIR", root.join("props"))
                .status().unwrap();
            assert!(status.success(), "{kind}");
        }
    }
}
