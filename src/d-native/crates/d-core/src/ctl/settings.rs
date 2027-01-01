// SPDX-License-Identifier: GPL-3.0-or-later
use crate::{path, prop};
use d_common::contract_generated::{settings as schema, settings_txn as journal};
use std::borrow::Cow;
use std::io::Write;
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
use std::{
    fs, io,
    path::{Path, PathBuf},
};

mod layout;
mod backup;
mod lock;
mod modules;
mod nav;
pub(super) use nav::summary as guidance_summary;
mod state;
mod transaction;
pub(super) use state::{aa_pause_next, climate_source, climate_summary, demo_guard, ui};
pub(super) const RECONCILE: i32 = 76;
pub(super) const CP_VIEW: &str = "sys.danpung.cpview";

pub(super) fn valid_cp_view(raw: &str) -> bool {
    matches!(raw, "wide" | "split" | "compact" | "pending")
}

fn restricted_view(view: &str) -> bool {
    matches!(view, "split" | "compact")
}
const CONF: &str = "settings.conf";
const THEME: &str = "/data/data/com.daudio.app.dipo/files";
const SINK: &str = "/data/data/com.google.android.projection.sink/files";
const BUSY: &str = "다른 설정 작업이 진행 중입니다. 잠시 후 다시 시도하세요.";
const NO_DIR: &str = "설정 폴더에 쓸 수 없습니다. /data 상태를 확인하세요.";
const RECOVER: &str = "이전 설정 복구를 마치지 못했습니다. 잠시 후 다시 시도하세요.";
const WRITE: &str = "설정 파일을 쓸 수 없습니다.";
const DEV_ONLY_REFUSED: &str = "개발 모드에서만 쓸 수 있습니다.";
/// Dock, frame rate and playback restoration require development mode.
/// Appearance still follows the common day/night selector.
const DEV_ONLY: [&str; 3] = ["cp_dock", "cp_fps", "music_resume"];

fn control(name: &str) -> PathBuf {
    let dir = path(super::CONF);
    if name.is_empty() { dir } else { dir.join(name) }
}
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
use super::{refuse, regular, remove as unlink};
fn exists(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok()
}
fn first(p: &Path) -> String {
    if !regular(p) {
        return String::new();
    }
    use std::io::BufRead;
    let mut line = String::new();
    fs::File::open(p)
        .and_then(|f| io::BufReader::new(f).read_line(&mut line))
        .ok();
    if line.ends_with('\n') {
        line.pop();
    }
    line
}
fn ensure_dir(p: &Path, mode: u32) -> io::Result<()> {
    if !exists(p) {
        match fs::DirBuilder::new().mode(mode).create(p) {
            Err(e) if e.kind() != io::ErrorKind::AlreadyExists => return Err(e),
            _ => (),
        }
    }
    if !fs::symlink_metadata(p)?.is_dir() {
        return Err(invalid());
    }
    fs::set_permissions(p, fs::Permissions::from_mode(mode))
}
fn safe_target(p: &Path) -> io::Result<()> {
    match fs::symlink_metadata(p) {
        Ok(meta) if meta.is_file() => Ok(()),
        Ok(_) => Err(invalid()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}
fn atomic(p: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
    safe_target(p)?;
    let dir = p.parent().ok_or_else(invalid)?;
    let name = p.file_name().ok_or_else(invalid)?.to_string_lossy();
    let tmp = dir.join(format!("{name}.tmp.{}", std::process::id()));
    let mut f = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(mode)
        .open(&tmp)?;
    let result = (|| {
        f.write_all(bytes)?;
        f.set_permissions(fs::Permissions::from_mode(mode))?;
        f.sync_all()?;
        fs::rename(&tmp, p)?;
        fs::File::open(dir)?.sync_all()
    })();
    if result.is_err() {
        let _ = unlink(&tmp);
    }
    result
}
fn number(value: &str, max: u32) -> Option<u32> {
    if value.is_empty()
        || (value.len() > 1 && value.starts_with('0'))
        || !value.bytes().all(|c| c.is_ascii_digit())
    {
        return None;
    }
    value.parse::<u32>().ok().filter(|n| *n <= max)
}
fn valid(k: &str, v: &str) -> bool {
    match k {
        "ar_dist_m" | "ar_low_m" | "ar_high_m" => {
            number(v, 1000).is_some_and(|n| n >= 50 && n % 10 == 0)
        }
        "ar_low_kmh" | "ar_high_kmh" => number(v, 200).is_some_and(|n| n % 5 == 0),
        "aa_seat_c" => number(v, 35).is_some(),
        "aa_split_dpi" => v == "auto" || valid("aa_dpi", v),
        "aa_dpi" => matches!(v, "240" | "216" | "200" | "180" | "160"),
        "aa_buffer" => matches!(v, "normal" | "large"),
        "cp_appearance" => matches!(v, "auto" | "light" | "dark"),
        "cp_scale" => matches!(v, "85" | "92" | "100" | "108" | "115"),
        "cp_dock" => matches!(v, "auto" | "bottom" | "left"),
        "cp_fps" => matches!(v, "60" | "30"),
        "cp_nav_db" => matches!(v, "0" | "3" | "6" | "9" | "12"),
        "aa_stock_lanes" => matches!(v, "off" | "on" | "estimate"),
        "aa_roundabout" => matches!(v, "auto" | "cw" | "ccw"),
        "ar_speed" | "dist_round" | "warn_guard" | "arrival_hold" | "boot_confirm" | "tunnel_guide"
        | "cp_demo" | "music_resume" | "nav_focus" | "aa_split_cc" | "projection_climate"
        | "log" | "switch_autoplay" | "media_auto_popup" | "knob_focus" => matches!(v, "on" | "off"),
        _ => false,
    }
}
fn stored(v: &str) -> &str {
    match v {
        "on" | "large" => "1",
        "off" | "normal" => "0",
        "estimate" => "2",
        _ => v,
    }
}
fn retired_property(key: &str) -> Option<&'static str> {
    schema::retired::BY_KEY.iter().find_map(|&(name, property)| (name == key).then_some(property))
}
fn public() -> impl Iterator<Item = &'static schema::Setting> {
    schema::PUBLIC.iter()
}
fn configured(k: &str) -> Option<&'static schema::Setting> {
    public().find(|s| s.key == k)
}
type Config = std::collections::BTreeMap<&'static str, String>;
fn defaults() -> Config {
    public().map(|s| (s.key, s.default.to_owned())).collect()
}
fn load() -> io::Result<(Config, bool)> {
    let p = control(CONF);
    if !regular(&p) || fs::metadata(&p)?.len() > 16384 {
        return Err(invalid());
    }
    let bytes = fs::read(&p)?;
    if bytes.len() + usize::from(!bytes.is_empty() && !bytes.ends_with(b"\n")) > 16384 {
        return Err(invalid());
    }
    let text = String::from_utf8_lossy(&bytes);
    let mut conf = defaults();
    let mut alias = None;
    let mut explicit_log = false;
    let mut legacy = false;
    for (n, raw) in text.split_terminator('\n').enumerate() {
        if n >= 300 {
            return Err(invalid());
        }
        if raw.len() > 200 {
            continue;
        }
        let line = if n == 0 {
            raw.trim_start_matches('\u{feff}')
        } else {
            raw
        };
        let line = line.split(" #").next().unwrap_or("").trim();
        let Some((key, v)) = line.split_once('=') else {
            continue;
        };
        let key = key.trim().to_ascii_lowercase();
        // Only the common climate preference can control these three requests.
        // Ignore stale per-channel switches, regardless of their file order.
        if schema::INTERNAL.iter().any(|flag| flag.key == key) || key == "cp_climate_theme" {
            legacy = true;
            continue;
        }
        let k = if key == "lane_log" { "log" } else { &key };
        let Some(s) = configured(k) else {
            continue;
        };
        let val = v.trim().to_ascii_lowercase();
        let val = match (k, val.as_str()) {
            (_, "default") => s.default,
            ("aa_buffer", "0") => "normal",
            ("aa_buffer", "1") => "large",
            (_, "1") if valid(k, "on") => "on",
            (_, "0") if valid(k, "off") => "off",
            (_, v) => v,
        };
        if valid(k, val) {
            if key == "lane_log" {
                alias = Some(val.to_owned());
            } else {
                conf.insert(s.key, val.to_owned());
                explicit_log |= k == "log";
            }
        }
    }
    if let Some(v) = alias.filter(|_| !explicit_log) {
        conf.insert("log", v);
    }
    let normalized = nondev(&mut conf, super::dev_on());
    Ok((conf, legacy || normalized))
}
/// Fold only the developer preferences. Fixed flags never enter this map.
fn nondev(c: &mut Config, dev: bool) -> bool {
    if dev {
        return false;
    }
    let mut changed = false;
    for key in DEV_ONLY {
        if let Some(s) = configured(key) {
            if c.get(key).map(String::as_str) != Some(s.default) {
                c.insert(s.key, s.default.to_owned());
                changed = true;
            }
        }
    }
    changed
}
fn conf_bytes(conf: &Config) -> String {
    public()
        .filter_map(|s| conf.get(s.key).map(|v| format!("{}={}\n", s.key, v)))
        .collect()
}
fn layout_valid(name: &str, value: &str) -> bool {
    if name.starts_with("cpcc.") {
        return d_climate_wire::cp_layout::Spec::parse(value.as_bytes()).is_some();
    }
    normalize_aa_layout(value).is_some_and(|v| v == value)
}

const MAX_AA_LAYOUT: usize = d_climate_wire::aa_layout::MAX_BYTES;

pub(super) fn normalize_aa_layout(value: &str) -> Option<Cow<'_, str>> {
    let spec = d_climate_wire::aa_layout::Spec::parse(value)?;
    if !spec.needs_migration() {
        return Some(Cow::Borrowed(value));
    }
    let mut text = String::with_capacity(value.len());
    spec.write_custom(&mut text).ok()?;
    Some(Cow::Owned(text))
}

pub(super) fn layout_read(name: &str) -> String {
    if name.starts_with("cc.") {
        return layout::read_aa(name, false)
            .ok()
            .and_then(|raw| normalize_aa_layout(layout::aa_value(name, &raw)?).map(Cow::into_owned))
            .unwrap_or_else(|| {
                if name == "cc.layout" {
                    "1".into()
                } else {
                    String::new()
                }
            });
    }
    let p = control(name);
    if regular(&p) && !control("").is_symlink() {
        if let Ok(data) = fs::read_to_string(&p) {
            if let Some(v) = data.strip_suffix('\n').filter(|v| layout_valid(name, v)) {
                return v.into();
            }
        }
    }
    if name == "cpcc.layout" {
        "v1:131071".into()
    } else {
        String::new()
    }
}
fn check_layout_target(name: &str) -> io::Result<()> {
    if name.starts_with("cc.") {
        layout::safe_aa_target(name)
    } else {
        safe_target(&control(name))
    }
}
fn layout_write(name: &str, v: &str) -> io::Result<()> {
    check_layout_target(name)?;
    let p = control(name);
    if v == "absent" || (name == "cc.layout" && v == "1") {
        return unlink(&p);
    }
    if !layout_valid(name, v) {
        return Err(invalid());
    }
    atomic(&p, format!("{v}\n").as_bytes(), 0o644)
}
/// Diagnostic only. Published process inputs are distinct from the live
/// negotiated mode. Do not copy arbitrary property values into the export.
pub(super) fn projection_inputs() -> String {
    use std::fmt::Write;
    let mut out = String::with_capacity(160);
    for flag in schema::INTERNAL {
        let raw = prop::get(flag.property).unwrap_or_default();
        let observed = match (flag.key, raw.as_str()) {
            ("aa_version", v @ ("1.6" | "6.1")) => v,
            ("aa_version", _) => "?",
            (_, "1") => "on",
            (_, "0") => "off",
            _ => "?",
        };
        let _ = writeln!(out, "projection.{}={observed}", flag.key);
    }
    let _ = writeln!(out, "projection.gates={},{},{}", aa_version(),
        regular(&control("cpclimate.on")) as u8, regular(&control("cptheme.on")) as u8);
    out
}

pub(crate) fn aa_version() -> &'static str {
    let version = super::read_app_record(&control("aa_version"), 4);
    if version.as_deref().is_some_and(|v| v.strip_suffix('\n').unwrap_or(v) == schema::AA_VERSION.default) {
        schema::AA_VERSION.default
    } else {
        "1.6"
    }
}
fn aa_write(v: &str) -> io::Result<()> {
    let p = control("aa_version");
    if v == "1.6" {
        safe_target(&p)?;
        return unlink(&p);
    }
    if v != "6.1" {
        return Err(invalid());
    }
    atomic(&p, b"6.1\n", 0o644)
}
pub(super) fn app_guard_clean(args: &[String]) -> i32 {
    modules::app_guard_clean(args)
}
pub(super) fn recover_ui() {
    if regular(&control(journal::JOURNAL)) || nav::pending() || backup::pending() {
        if let Ok(_guard) = lock::SettingsLock::take(0) {
            let _ = transaction::recover();
        }
    }
}
/// 끝나지 않은 변경이나 복구가 남아 있다. 이전 버전은 이 기록을 이어서 처리하지 못한다.
pub(super) fn unfinished() -> bool {
    exists(&control(journal::JOURNAL)) || nav::pending() || backup::pending()
}
/// 이전 버전은 모르는 설정을 지우므로 바꾸기 전의 설정을 한 벌 남긴다. 관리 앱을 지워도 남는다.
/// 이 이름은 1.0.0-r4부터 모든 버전의 제거 절차가 함께 지운다.
pub(super) fn keep_before_downgrade() -> io::Result<()> {
    let conf = control(CONF);
    if !exists(&conf) {
        return Ok(());
    }
    let text = super::read_app_record(&conf, 16384).ok_or_else(invalid)?;
    atomic(&control("settings.txn.tmp.kept"), text.as_bytes(), 0o600)
}
pub(super) fn precheck(a: &[&str]) -> Option<i32> {
    match a {
        ["set", key, _] if retired_property(key).is_some() => None,
        ["set", k, v] if !valid(k, v) => Some(refuse("허용되지 않은 설정입니다.")),
        ["cc-layout", v] if !layout_valid("cc.layout", v) => Some(refuse("알 수 없는 배치입니다.")),
        ["cpcc-layout", v] if !v.starts_with("v1:") && !v.starts_with("v2:") => Some(1),
        [cmd, slot, ..] if cmd.contains("-preset-") && !matches!(*slot, "1" | "2" | "3") => Some(1),
        [cmd, _, v] if matches!(*cmd, "cc-preset-save" | "cpcc-preset-save") => {
            let prefix_ok = if *cmd == "cpcc-preset-save" {
                v.starts_with("v1:") || v.starts_with("v2:")
            } else {
                v.starts_with("v2:")
                    || v.starts_with("v3:")
                    || matches!(*v, "1" | "2" | "3" | "4" | "5" | "6" | "7")
            };
            (!prefix_ok
                || v.len() > 200
                || !v
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_,:-".contains(&b)))
            .then_some(1)
        }
        _ => None,
    }
}
pub(super) fn run(args: &[String]) -> i32 {
    let a: Vec<&str> = args.iter().map(String::as_str).collect();
    match a.as_slice() {
        ["cpcc-layout", v] if !layout_valid("cpcc.layout", v) => {
            return refuse("잘못된 CarPlay 공조 구성입니다.");
        }
        [cmd, _, v] if cmd.ends_with("-preset-save") => {
            let layout = if cmd.starts_with("cpcc") {
                "cpcc.layout"
            } else {
                "cc.layout"
            };
            if !layout_valid(layout, v) {
                return refuse("프리셋 값이 올바르지 않습니다.");
            }
        }
        _ => (),
    }
    let _guard = match lock::SettingsLock::take(10) {
        Ok(g) => g,
        Err(e) => return refuse(e),
    };
    let op = a[0];
    if matches!(op, "d-set" | "d-reset") {
        return match modules::change(&a) {
            Ok(services) => {
                drop(_guard);
                for service in services {
                    modules::restart_service(service);
                }
                0
            }
            Err(reason) => refuse(reason),
        };
    }
    if transaction::recover().is_err() {
        return refuse(match op {
            "cpcc-layout" => "CarPlay 공조 구성을 저장하지 못했습니다.",
            _ if op.contains("-preset-") => "프리셋을 변경하지 못했습니다.",
            _ => RECOVER,
        });
    }
    match a.as_slice() {
        ["set", key, _] if retired_property(key).is_some() => match transaction::retire(key) {
            Ok(()) => {
                replyln!("은퇴한 설정을 정리했습니다: {key}");
                0
            }
            Err(_) => refuse(WRITE),
        },
        [cmd, ..] if cmd.starts_with("nav-") => nav::run(&a),
        ["set", key, val] => transaction::set(key, val).unwrap_or_else(refuse),
        ["defaults"] => match transaction::reset() {
            Ok(log_changed) => {
                drop(_guard);
                replyln!("기본값으로 되돌렸습니다.");
                if log_changed {
                    RECONCILE
                } else {
                    transaction::finish_idle()
                        .map(|_| 0)
                        .unwrap_or_else(|_| refuse("기록기를 종료하지 못했습니다."))
                }
            }
            Err(reason) => refuse(reason),
        },
        ["climate-layout", slot, value] => layout::variant(slot, value),
        [cmd, ..] if cmd.starts_with("backup-") => backup::run(&a),
        ["cc-layout", v] => {
            if layout_write("cc.layout", v).is_err() {
                return refuse("차량 제어 배치 파일을 쓸 수 없습니다.");
            }
            if v.len() == 1 {
                replyln!(
                    "차량 제어 배치 {v}번으로 맞췄습니다. 다음 Android Auto 연결부터 적용됩니다."
                );
            } else {
                replyln!("사용자 공조 배치를 저장했습니다. 다음 Android Auto 연결부터 적용됩니다.");
            }
            0
        }
        ["cpcc-layout", v] => {
            if layout_write("cpcc.layout", v).is_err() {
                return refuse("CarPlay 공조 구성을 저장하지 못했습니다.");
            }
            replyln!("CarPlay 공조 구성을 저장했습니다. 다음 CarPlay 연결부터 적용됩니다.");
            0
        }
        [cmd, slot, ..] if cmd.contains("-preset-") => {
            let kind = cmd.split('-').next().unwrap_or("");
            let v = a.get(2).copied().unwrap_or("absent");
            if layout_write(&format!("{kind}.preset.{slot}"), v).is_err() {
                return refuse("프리셋을 변경하지 못했습니다.");
            }
            replyln!("내 프리셋 {slot} 변경을 저장했습니다.");
            0
        }
        _ => refuse("알 수 없는 동작입니다."),
    }
}

pub(crate) fn restore_guidance() -> io::Result<()> {
    let _guard = lock::SettingsLock::take(2).map_err(io::Error::other)?;
    backup::recover()?;
    let flags = transaction::restore_flags();
    nav::restore_runtime()?;
    let diag = if super::dev_on() { "1" } else { "0" };
    if prop::get("sys.danpung.diag")? != diag {
        prop::set("sys.danpung.diag", diag)?;
    }
    flags
}

pub(crate) fn with_install_lock<T>(f: impl FnOnce() -> io::Result<T>) -> io::Result<T> {
    let _guard = lock::SettingsLock::take(10).map_err(io::Error::other)?;
    f()
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum InstallMode {
    Reapply,
    FastTest,
}

pub(crate) fn install_settings() -> io::Result<()> {
    with_install_lock(|| transaction::install(InstallMode::Reapply))
}

pub(crate) fn install_fast_test_settings(build: &str) -> io::Result<()> {
    with_install_lock(|| {
        transaction::recover()?;
        atomic(
            &control("dev.mode"),
            format!("v=1 build={build}\n").as_bytes(),
            0o600,
        )?;
        super::actions::dev_origin(build, "fast-test");
        transaction::install(InstallMode::FastTest)
    })
}

pub(super) fn retry_theme() -> i32 {
    let Ok(_guard) = lock::SettingsLock::take(10) else {
        return refuse(BUSY);
    };
    if restricted_view(&prop::get(CP_VIEW).unwrap_or_default())
        || state::theme_state(prop::get(schema::CP_THEME.property).unwrap_or_default() == "1")
            != "guarded"
        || prop::get("sys.danpung.cptheme.guard").unwrap_or_default() != "1"
    {
        return refuse("CarPlay 테마 보호 중에만 재시도할 수 있습니다.");
    }
    if prop::post_theme_retry(super::uptime()).is_err() {
        return refuse("재시도 요청을 전달하지 못했습니다.");
    }
    for _ in 0..6 {
        std::thread::sleep(std::time::Duration::from_secs(1));
        if prop::get(prop::THEME_RETRY).as_deref().ok() == Some("done")
            && prop::get("sys.danpung.cptheme.guard").as_deref().ok() == Some("0")
        {
            replyln!("테마 보호를 해제했습니다. iPhone을 다시 연결해 주세요.");
            return 0;
        }
    }
    refuse("보호 해제를 확인하지 못했습니다.")
}

pub(super) fn dev_options(options: &[(String, String)]) -> io::Result<()> {
    for commit in [false, true] {
        for (key, value) in options {
            match key.as_str() {
                "cg.nice" | "cg.mode" => {
                    let file = control(key);
                    if commit {
                        atomic(&file, format!("{value}\n").as_bytes(), 0o644)?;
                    } else {
                        safe_target(&file)?;
                    }
                }
                _ => {
                    if key == "D" && value == "on" && super::livepatch::safemode_active() {
                        return Err(io::ErrorKind::PermissionDenied.into());
                    }
                    modules::apply_files(&["d-set", key, value], commit)?;
                }
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(prefix: &str) -> Self {
            static SEQ: AtomicUsize = AtomicUsize::new(0);
            let dir = std::env::temp_dir().join(format!(
                "danpung-{prefix}-{}-{}",
                std::process::id(),
                SEQ.fetch_add(1, Ordering::Relaxed)
            ));
            fs::create_dir_all(&dir).unwrap();
            Self(dir)
        }
    }

    impl Drop for TempDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn active_retired_and_alias_cover_62_distinct_properties() {
        let active: Vec<_> = public().chain(schema::INTERNAL.iter()).collect();
        let retired_section = include_str!("../../../../schema/danpung_contract.toml")
            .split_once("[settings.retired]")
            .unwrap()
            .1;
        let retired = retired_section
            .lines()
            .take_while(|l| !l.starts_with('['))
            .filter_map(|l| l.split_once(" = ").map(|p| p.0))
            .collect::<Vec<_>>();
        assert_eq!(active.len(), 37);
        assert_eq!(retired.len(), 24);
        assert!(configured("detail_log").is_none());
        assert!(configured("cp_vehicle").is_none());
        assert_eq!(
            retired_property("cp_vehicle"),
            Some("persist.danpung.cp.vehicle")
        );
        assert_eq!(
            retired_property("detail_log"),
            Some("persist.danpung.detail.log")
        );
        let all = active
            .iter()
            .map(|s| s.property)
            .chain(retired.into_iter().map(|s| retired_property(s).unwrap()))
            .chain([schema::CLEANUP_ALIAS])
            .collect::<std::collections::BTreeSet<_>>();
        assert_eq!(all.len(), 62);
    }

    #[test]
    fn only_aa_lanes_remain_an_opt_in_in_both_modes() {
        assert!(configured("always_lanes").is_none());
        assert!(!valid("always_lanes", "on"));
        assert_eq!(retired_property("always_lanes"), Some("persist.danpung.lanes.always"));
        let key = "aa_stock_lanes";
        assert!(valid(key, "on") && valid(key, "off"));
        assert!(!valid(key, "1") && !valid(key, "auto"));
        assert!(valid(key, "estimate"));
        assert_eq!(stored("estimate"), "2");
        assert_eq!(stored("on"), "1");
        assert_eq!(defaults()["warn_guard"], "on");
        assert_eq!(defaults()["arrival_hold"], "off");
        assert_eq!(defaults()["tunnel_guide"], "off");
        for key in ["tunnel_max_s", "tunnel_exit_s"] {
            assert!(configured(key).is_none());
            assert!(retired_property(key).is_some());
            assert!(!defaults().contains_key(key));
        }
        assert_eq!(defaults()["boot_confirm"], "off");
        assert_eq!(defaults()["aa_roundabout"], "auto");
        for value in ["auto", "cw", "ccw"] {
            assert!(valid("aa_roundabout", value));
        }
        assert!(!valid("aa_roundabout", "left"));
        assert!(!DEV_ONLY.contains(&key));
        for dev in [false, true] {
            let mut c = defaults();
            assert_eq!(c[key], "off");
            c.insert(key, "on".into());
            nondev(&mut c, dev);
            assert_eq!(c[key], "on");
            let bytes = conf_bytes(&c);
            assert!(bytes.contains("aa_stock_lanes=on\n"));
            assert!(!bytes.contains("always_lanes="));
        }
    }

    #[test]
    fn focus_is_an_independent_ordinary_preference() {
        let k = "knob_focus";
        assert_eq!(defaults()[k], "off");
        assert_eq!(configured(k).unwrap().property, "persist.danpung.knob.focus");
        for bad in ["1", "yes", "test", "3", "on "] {
            assert!(!valid(k, bad));
        }
        for dev in [false, true] {
            for value in ["on", "off"] {
                assert!(valid(k, value));
                let mut c = defaults();
                c.insert(k, value.into());
                nondev(&mut c, dev);
                assert_eq!(c[k], value);
                assert_eq!(c["nav_focus"], "off");
                assert!(conf_bytes(&c).contains(&format!("knob_focus={value}\n")));
            }
        }
    }

    #[test]
    fn internal_flags_cannot_be_set_or_serialized() {
        let mut c = defaults();
        assert_eq!(c.len(),31);
        for key in schema::INTERNAL.iter().map(|flag|flag.key).chain(["cp_climate_theme", "cp_vehicle"]) {
            assert!(configured(key).is_none());
            assert!(!c.contains_key(key));
            for value in ["on", "off", "1", "0", "6.1", "1.6"] {
                assert!(!valid(key, value));
            }
            c.insert(key, "invalid".into());
        }
        assert_eq!(conf_bytes(&c),conf_bytes(&defaults()));
        for key in DEV_ONLY {
            assert!(configured(key).is_some(), "{key}");
        }
    }

    #[test]
    fn nondev_folds_experimental_settings() {
        let mut conf=defaults();
        conf.insert("cp_appearance", "dark".into());
        conf.insert("cp_dock", "left".into());
        conf.insert("music_resume", "on".into());
        conf.insert("cp_fps", "30".into());
        assert!(!nondev(&mut conf,true));
        assert_eq!(conf["cp_dock"], "left");
        assert_eq!(conf["cp_fps"], "30");
        assert!(nondev(&mut conf,false));
        assert_eq!(conf["cp_appearance"], "dark");
        assert_eq!(conf["cp_dock"], "auto");
        assert_eq!(conf["music_resume"], "off");
        assert_eq!(conf["cp_fps"], "60");
        assert!(!nondev(&mut conf,false));
    }

    #[test]
    fn ensure_dir_repairs_mode_and_rejects_symlink() {
        let base = TempDir::new("ensure-dir");
        let existing = base.0.join("control");
        fs::DirBuilder::new().mode(0o700).create(&existing).unwrap();
        fs::set_permissions(&existing, fs::Permissions::from_mode(0o700)).unwrap();
        ensure_dir(&existing, 0o755).unwrap();
        assert_eq!(
            fs::symlink_metadata(&existing)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o755
        );

        let fresh = base.0.join("fresh");
        ensure_dir(&fresh, 0o755).unwrap();
        assert_eq!(
            fs::symlink_metadata(&fresh).unwrap().permissions().mode() & 0o777,
            0o755
        );

        let link = base.0.join("link");
        symlink(&existing, &link).unwrap();
        assert_eq!(
            ensure_dir(&link, 0o755).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
    }

    #[test]
    fn safe_target_tolerates_enoent_and_rejects_non_regular() {
        unsafe extern "C" {
            fn mkfifo(path: *const std::ffi::c_char, mode: u32) -> i32;
        }
        let base = TempDir::new("safe-target");
        let missing = base.0.join("missing");
        safe_target(&missing).unwrap();
        unlink(&missing).unwrap();

        let regular_file = base.0.join("regular");
        fs::write(&regular_file, b"ok").unwrap();
        safe_target(&regular_file).unwrap();

        let link = base.0.join("link");
        symlink(&regular_file, &link).unwrap();
        assert_eq!(
            safe_target(&link).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );

        let dangling = base.0.join("dangling");
        symlink(&missing, &dangling).unwrap();
        assert_eq!(
            safe_target(&dangling).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );

        let subdir = base.0.join("subdir");
        fs::create_dir(&subdir).unwrap();
        assert_eq!(
            safe_target(&subdir).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );

        let fifo = base.0.join("fifo");
        let c_fifo = std::ffi::CString::new(fifo.as_os_str().as_encoded_bytes()).unwrap();
        assert_eq!(unsafe { mkfifo(c_fifo.as_ptr(), 0o600) }, 0);
        assert_eq!(
            safe_target(&fifo).unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
    }
}
