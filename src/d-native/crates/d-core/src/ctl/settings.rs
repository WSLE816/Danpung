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
mod lock;
mod modules;
mod state;
mod transaction;
pub(super) use state::{aa_pause_next, climate_summary, ui};
pub(super) const RECONCILE: i32 = 76;
const CONF: &str = "settings.conf";
const THEME: &str = "/data/data/com.daudio.app.dipo/files";
const SINK: &str = "/data/data/com.google.android.projection.sink/files";
const BUSY: &str = "다른 설정 작업이 진행 중입니다. 잠시 후 다시 시도하세요.";
const NO_DIR: &str = "설정 폴더에 쓸 수 없습니다. /data 상태를 확인하세요.";
const RECOVER: &str = "이전 설정 복구를 마치지 못했습니다. 잠시 후 다시 시도하세요.";
const WRITE: &str = "설정 파일을 쓸 수 없습니다.";
const DEV_ONLY_REFUSED: &str = "개발 모드에서만 쓸 수 있습니다.";
/// `cp_climate`·`cp_theme`를 한 저널 트랜잭션으로 맞추는 가상 키(S0/S2).
const CP_PAIR: &str = "cp_climate_theme";
/// 개발 모드 밖에서는 직접 쓸 수 없고 load()가 기본값으로 접는 CarPlay 실험 키.
// cp_appearance는 기존 설정 키를 유지한 AA·CP 공통 주야간 신호다.
const DEV_ONLY: [&str; 3] = ["cp_theme", "cp_dock", "cp_fps"];
/// 개발 모드 밖에서 load()가 기본값으로 정규화하는 키(`cp_theme`은 `cp_climate`와 짝지음).
const DEV_DEFAULTED: [&str; 2] = ["cp_dock", "cp_fps"];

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
        "aa_dpi" => matches!(v, "240" | "216" | "200" | "180" | "160"),
        "aa_version" => matches!(v, "1.6" | "6.1"),
        "aa_buffer" => matches!(v, "normal" | "large"),
        "cp_appearance" => matches!(v, "auto" | "light" | "dark"),
        "cp_scale" => matches!(v, "85" | "92" | "100" | "108" | "115"),
        "cp_dock" => matches!(v, "auto" | "bottom" | "left"),
        "cp_fps" => matches!(v, "60" | "30"),
        "cp_nav_db" => matches!(v, "0" | "3" | "6" | "9" | "12"),
        "ar_speed" | "dist_round" | "aa_stock_lanes"
        | "log" | "switch_autoplay" | "aa_climate" | "cp_climate"
        | "cp_theme" | "cp_keepbt" | "cp_stability" | "media_auto_popup" | CP_PAIR => matches!(v, "on" | "off"),
        _ => false,
    }
}
fn stored(v: &str) -> &str {
    match v {
        "on" | "large" => "1",
        "off" | "normal" => "0",
        _ => v,
    }
}
// 생성된 d-common이 같은 웨이브에 갱신되기 전에도 은퇴 행은 적용하지 않는다.
fn retired_property(key: &str) -> Option<&'static str> {
    include_str!("../../../../schema/danpung_contract.toml")
        .split_once("[settings.retired]")?
        .1
        .lines()
        .take_while(|line| !line.starts_with('['))
        .filter_map(|line| line.split_once(" = "))
        .find_map(|(name, value)| (name == key).then(|| value.trim_matches('"')))
}
fn public() -> impl Iterator<Item = &'static schema::Setting> {
    schema::PUBLIC
        .iter()
        .filter(|s| retired_property(s.key).is_none())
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
    let mut climate_row = false;
    let mut theme_row = false;
    let mut pre_r6 = false;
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
        theme_row |= key == "cp_theme";
        if key == "cp_rear_defrost" {
            pre_r6 = true;
            continue;
        }
        let k = if key == "lane_log" { "log" } else { &key };
        let Some(s) = configured(k) else {
            continue;
        };
        let val = v.trim().to_ascii_lowercase();
        let val = match (k, val.as_str()) {
            (_, "default") => s.default,
            ("aa_version", "1.7" | "2.0" | "3.0" | "4.3" | "4.5" | "5.0" | "5.1" | "6.0") => "6.1",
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
                climate_row |= k == "cp_climate";
            }
        }
    }
    if let Some(v) = alias.filter(|_| !explicit_log) {
        conf.insert("log", v);
    }
    if pre_r6 && !climate_row {
        conf.insert("cp_climate", "on".into());
    }
    if !regular(&control("keepbt0.migrated")) {
        conf.insert("cp_keepbt", "off".into());
    }
    if conf["aa_version"] == "1.6" {
        conf.insert("aa_climate", "off".into());
    }
    let marked = regular(&control("cptheme1.migrated"));
    if !theme_row && (!marked || regular(&control("cpclimate.on"))) {
        conf.insert("cp_theme", conf["cp_climate"].clone());
    }
    let normalized = nondev(&mut conf, super::dev_on());
    Ok((conf, !theme_row || !marked || normalized))
}
/// 개발 모드 밖(`!dev_on()`) 정규화: 실험 키를 기본값으로 접고, 개발 전용 S1(`cp_climate=on`,
/// `cp_theme=off`)은 0.9.7-r3 이하 업그레이드 차량을 포함해 통합 S2로, 반대 조합은 S0으로 짝짓는다.
/// 바뀐 값이 있으면 참을 돌려 호출자가 설정 파일·속성·관문을 함께 다시 쓰게 한다.
fn nondev(c: &mut Config, dev: bool) -> bool {
    if dev {
        return false;
    }
    let mut changed = false;
    for key in DEV_DEFAULTED {
        if let Some(s) = configured(key) {
            if c.get(key).map(String::as_str) != Some(s.default) {
                c.insert(s.key, s.default.to_owned());
                changed = true;
            }
        }
    }
    let climate = c.get("cp_climate").cloned().unwrap_or_default();
    if c.get("cp_theme") != Some(&climate) {
        c.insert("cp_theme", climate);
        changed = true;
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
        return value
            .strip_prefix("v1:")
            .and_then(|s| number(s, 4194303))
            .is_some();
    }
    normalize_aa_layout(value).is_some_and(|v| v == value)
}

const MAX_AA_LAYOUT: usize = 200;

pub(super) fn normalize_aa_layout(value: &str) -> Option<Cow<'_, str>> {
    if matches!(value, "1" | "2" | "3" | "4" | "5" | "6" | "7") {
        return Some(Cow::Borrowed(value));
    }
    if value.len() > MAX_AA_LAYOUT {
        return None;
    }
    let mut fields = value.split(':');
    let (
        Some(version @ ("v2" | "v3")),
        Some(mode @ ("stepper" | "compact")),
        Some(left),
        Some(right),
        None,
    ) = (
        fields.next(),
        fields.next(),
        fields.next(),
        fields.next(),
        fields.next(),
    )
    else {
        return None;
    };
    const TOKENS: &[&str] = &[
        "TEMP_DRV",
        "TEMP_PASS",
        "FAN_SPEED",
        "FAN_DIR",
        "AC",
        "", // Stable token ID 5 is reserved for reading old AUTO layouts.
        "RECIRC",
        "DUAL",
        "FRONT_DEF",
        "REAR_DEF",
        "SMART_SEAT_DRV",
        "SMART_SEAT_PASS",
        "HEAT_DRV",
        "HEAT_PASS",
        "VENT_DRV",
        "VENT_PASS",
        "HEAT_RL",
        "HEAT_RR",
        "STEER_HEAT",
        "POWER", // Legacy ID 19. Like AUTO this is now a property, not a rail item.
    ];
    const LEGACY_AUTO_ID: usize = 5;
    const LEGACY_AUTO: u32 = 1 << LEGACY_AUTO_ID;
    const POWER: u32 = 1 << 19;
    let mut seen = 0u32;
    for side in [left, right].into_iter().filter(|s| *s != "-") {
        for key in side.split(',') {
            let i = if key == "AUTO" && version == "v2" {
                LEGACY_AUTO_ID
            } else {
                TOKENS.iter().position(|k| !k.is_empty() && *k == key)?
            };
            let bit = 1 << i;
            if seen & bit != 0 {
                return None;
            }
            seen |= bit;
        }
    }
    if (version == "v3" && seen & !POWER != 0)
        || (version == "v2" && seen == 0)
        || [(10, 12, 14), (11, 13, 15)]
            .into_iter()
            .any(|(smart, heat, vent)| {
                seen & (1 << smart) != 0 && seen & ((1 << heat) | (1 << vent)) != 0
            })
    {
        return None;
    }
    if seen & (LEGACY_AUTO | POWER) == 0 {
        return Some(Cow::Borrowed(value));
    }
    let visible = |side: &str| {
        let rail = side
            .split(',')
            .filter(|token| !matches!(*token, "AUTO" | "POWER"))
            .collect::<Vec<_>>();
        if rail.is_empty() {
            "-".into()
        } else {
            rail.join(",")
        }
    };
    let version = if seen & !(LEGACY_AUTO | POWER) == 0 {
        "v3"
    } else {
        "v2"
    };
    Some(Cow::Owned(format!(
        "{version}:{mode}:{}:{}",
        visible(left),
        visible(right)
    )))
}
fn layout_read(name: &str) -> String {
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
fn layout_write(name: &str, v: &str) -> io::Result<()> {
    let p = control(name);
    if name.starts_with("cc.") {
        layout::safe_aa_target(name)?;
    } else {
        safe_target(&p)?;
    }
    if v == "absent" || (name == "cc.layout" && v == "1") {
        return unlink(&p);
    }
    if !layout_valid(name, v) {
        return Err(invalid());
    }
    atomic(&p, format!("{v}\n").as_bytes(), 0o644)
}
pub(crate) fn aa_version() -> &'static str {
    if first(&control("aa_version")) == "6.1" {
        "6.1"
    } else {
        "1.6"
    }
}
fn aa_write(v: &str) -> io::Result<()> {
    let p = control("aa_version");
    if v == "1.6" {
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
    if regular(&control(journal::JOURNAL)) {
        if let Ok(_guard) = lock::SettingsLock::take(0) {
            let _ = transaction::recover();
        }
    }
}
pub(super) fn precheck(a: &[&str]) -> Option<i32> {
    match a {
        ["set", key, _] if retired_property(key).is_some() => None,
        ["set", k, v] if !valid(k, v) => Some(refuse("허용되지 않은 설정입니다.")),
        ["cc-layout", v] if !layout_valid("cc.layout", v) => Some(refuse("알 수 없는 배치입니다.")),
        ["cpcc-layout", v] if !v.starts_with("v1:") => Some(1),
        [cmd, slot, ..] if cmd.contains("-preset-") && !matches!(*slot, "1" | "2" | "3") => Some(1),
        [cmd, _, v] if matches!(*cmd, "cc-preset-save" | "cpcc-preset-save") => {
            let prefix_ok = if *cmd == "cpcc-preset-save" {
                v.starts_with("v1:")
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
                println!("은퇴한 설정을 정리했습니다: {key}");
                0
            }
            Err(_) => refuse(WRITE),
        },
        ["cp-stability", val] => transaction::set(schema::CP_STABILITY.key, val).unwrap_or_else(refuse),
        ["set", key, val] => transaction::set(key, val).unwrap_or_else(refuse),
        ["defaults"] => match transaction::reset() {
            Ok(log_changed) => {
                drop(_guard);
                println!("기본값으로 되돌렸습니다.");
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
        ["cc-layout", v] => {
            if layout_write("cc.layout", v).is_err() {
                return refuse("차량 제어 배치 파일을 쓸 수 없습니다.");
            }
            if v.len() == 1 {
                println!(
                    "차량 제어 배치 {v}번으로 맞췄습니다. 다음 Android Auto 연결부터 적용됩니다."
                );
            } else {
                println!("사용자 공조 배치를 저장했습니다. 다음 Android Auto 연결부터 적용됩니다.");
            }
            0
        }
        ["cpcc-layout", v] => {
            if layout_write("cpcc.layout", v).is_err() {
                return refuse("CarPlay 공조 구성을 저장하지 못했습니다.");
            }
            println!("CarPlay 공조 구성을 저장했습니다. 다음 CarPlay 연결부터 적용됩니다.");
            0
        }
        [cmd, slot, ..] if cmd.contains("-preset-") => {
            let kind = cmd.split('-').next().unwrap_or("");
            let v = a.get(2).copied().unwrap_or("absent");
            if layout_write(&format!("{kind}.preset.{slot}"), v).is_err() {
                return refuse("프리셋을 변경하지 못했습니다.");
            }
            println!("내 프리셋 {slot} 변경을 저장했습니다.");
            0
        }
        _ => refuse("알 수 없는 동작입니다."),
    }
}

pub(crate) fn with_install_lock<T>(f: impl FnOnce() -> io::Result<T>) -> io::Result<T> {
    let _guard = lock::SettingsLock::take(10).map_err(io::Error::other)?;
    f()
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum InstallMode {
    Reapply,
    NativeRelease,
    FastTest,
}

pub(crate) fn install_native_release_settings() -> io::Result<()> {
    with_install_lock(|| transaction::install(InstallMode::NativeRelease))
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
    if state::theme_state(prop::get(schema::CP_THEME.property).unwrap_or_default() == "1")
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
            println!("테마 보호를 해제했습니다. iPhone을 다시 연결해 주세요.");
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
    fn active_retired_and_alias_cover_46_distinct_properties() {
        let active: Vec<_> = public().collect();
        let retired_section = include_str!("../../../../schema/danpung_contract.toml")
            .split_once("[settings.retired]")
            .unwrap()
            .1;
        let retired = retired_section
            .lines()
            .take_while(|l| !l.starts_with('['))
            .filter_map(|l| l.split_once(" = ").map(|p| p.0))
            .collect::<Vec<_>>();
        assert_eq!(active.len(), 25);
        assert_eq!(retired.len(), 20);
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
        assert_eq!(all.len(), 46);
    }

    #[test]
    fn only_aa_lanes_remain_an_opt_in_in_both_modes() {
        assert!(configured("always_lanes").is_none());
        assert!(!valid("always_lanes", "on"));
        assert_eq!(retired_property("always_lanes"), Some("persist.danpung.lanes.always"));
        let key = "aa_stock_lanes";
        assert!(valid(key, "on") && valid(key, "off"));
        assert!(!valid(key, "1") && !valid(key, "auto"));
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
    fn r4_defaults_are_s0_and_pair_key_is_valid() {
        let d = defaults();
        assert_eq!(d["cp_climate"], "off");
        assert_eq!(d["cp_theme"], "off");
        assert_eq!(d["cp_stability"], "on");
        assert!(!d.contains_key("cp_vehicle"));
        for v in ["on", "off"] {
            assert!(valid(CP_PAIR, v));
            assert!(valid("cp_stability", v));
        }
        assert!(!valid(CP_PAIR, "1"));
        assert!(!valid("cp_stability", "1"));
        assert!(!valid("cp_vehicle", "on"));
        assert!(configured(CP_PAIR).is_none());
        for key in DEV_ONLY.into_iter().chain(DEV_DEFAULTED) {
            assert!(configured(key).is_some(), "{key}");
        }
    }

    #[test]
    fn nondev_normalization_pairs_s1_into_s2_and_folds_experimental_keys() {
        let base = || {
            let mut c = defaults();
            c.insert("cp_appearance", "dark".into());
            c.insert("cp_dock", "left".into());
            c.insert("cp_fps", "30".into());
            c.insert("cp_stability", "off".into());
            c
        };
        // 개발 모드에서는 아무것도 바꾸지 않는다.
        let mut dev = base();
        dev.insert("cp_climate", "on".into());
        assert!(!nondev(&mut dev, true));
        assert_eq!(
            (dev["cp_climate"].as_str(), dev["cp_theme"].as_str()),
            ("on", "off")
        );
        assert_eq!(dev["cp_dock"], "left");
        assert_eq!(dev["cp_stability"], "off");
        // r3 이하 비개발 S1(on/off)은 통합 S2로 승격한다.
        let mut upgrade = base();
        upgrade.insert("cp_climate", "on".into());
        assert!(nondev(&mut upgrade, false));
        assert_eq!(upgrade["cp_theme"], "on");
        assert_eq!(upgrade["cp_appearance"], "dark");
        assert_eq!(upgrade["cp_dock"], "auto");
        assert_eq!(upgrade["cp_fps"], "60");
        assert_eq!(upgrade["cp_stability"], "off");
        // off/on은 S0으로 접는다.
        let mut stray = defaults();
        stray.insert("cp_theme", "on".into());
        assert!(nondev(&mut stray, false));
        assert_eq!(stray["cp_theme"], "off");
        // 신규 설치 기본값(S0)과 이미 정규화된 S2는 그대로다.
        let mut fresh = defaults();
        assert!(!nondev(&mut fresh, false));
        assert_eq!(fresh, defaults());
        let mut s2 = defaults();
        s2.insert("cp_climate", "on".into());
        s2.insert("cp_theme", "on".into());
        assert!(!nondev(&mut s2, false));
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
