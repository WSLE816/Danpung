// SPDX-License-Identifier: GPL-3.0-or-later
mod actions;
pub(crate) mod ev;
pub(crate) mod lab;
pub(crate) use actions::clear_light_test;
pub(crate) mod collect;
mod jobs;
mod livepatch;
mod pattern;
mod platform;
mod settings;
mod state;
mod update;

use crate::path;
pub(crate) use actions::{across_update, erase_after_update, install_dev};
use d_common::contract_generated::d_modules::TOGGLEABLE;
pub(crate) use jobs::{identity, live, owned};
pub(crate) use platform::{boot, dev_on, tier, up_raw};
use platform::{model, number, uptime};
pub(crate) use settings::{
    aa_version, install_fast_test_settings, install_settings,
    restore_guidance, with_install_lock,
};
pub(crate) use state::segment_has_raw;
pub(crate) use update::remove_left as remove_update_copy;
pub(crate) fn install_vehicle(product: &str, native: bool) -> (String, &'static str) {
    let model = model();
    let tier = platform::tier_for(product, &model, native);
    (model, tier)
}
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
use std::{
    fs, io,
    path::{Path, PathBuf},
    process::Command,
};

const LOG: &str = "/data/nemesis/danpung-log";
const CONF: &str = "/data/nemesis/danpung-control";
const APP: &str = "/data/nemesis/apps/danpung";
// Linux ARM은 asm-generic과 다른 O_NOFOLLOW 값을 사용한다.
pub(crate) const NOFOLLOW: i32 = if cfg!(target_arch = "arm") {
    0x8000
} else {
    0x20000
};

fn runfile(name: &str) -> PathBuf {
    path(LOG).join("run").join(name)
}
fn prop(key: &str) -> String {
    crate::prop::get(key).unwrap_or_default()
}
pub(crate) fn saved_rails() -> (String, String) {
    (settings::layout_read("cc.layout"), settings::layout_read("cpcc.layout"))
}
pub(crate) fn climate_scope() -> String {
    fn clean(s: String, max: usize) -> String {
        if s.len() <= max
            && !matches!(s.as_str(), "" | "." | "..")
            && s.bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
        {
            s
        } else {
            "none".into()
        }
    }
    format!(
        "{}|{}|{}",
        clean(prop("ro.build.product"), 64),
        clean(model(), 32),
        clean(prop("ro.build.version.incremental"), 64)
    )
}
fn unsaved() -> bool {
    collect::incidents::pending() != 0 || state::ordinary_unsaved(false)
}
fn refuse(reason: &str) -> i32 {
    replyln!("거부: {reason}");
    1
}
fn regular(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok_and(|v| v.is_file())
}
// 앱이 기록 중에 이름을 바꾸더라도 검사한 일반 파일에서 한도만큼만 읽는다.
pub(crate) fn read_app_record(p: &Path, max: usize) -> Option<String> {
    use std::{io::Read, os::unix::fs::MetadataExt};
    if !regular(p) {
        return None;
    }
    let f = fs::OpenOptions::new()
        .read(true)
        .custom_flags(NOFOLLOW | 0x800)
        .open(p)
        .ok()?;
    let opened = f.metadata().ok()?;
    let named = fs::symlink_metadata(p).ok()?;
    if !opened.is_file() || opened.ino() != named.ino() || opened.dev() != named.dev() {
        return None;
    }
    let mut data = String::new();
    f.take(max as u64 + 1).read_to_string(&mut data).ok()?;
    (data.len() <= max).then_some(data)
}
fn contents(p: &Path) -> String {
    if regular(p) {
        fs::read_to_string(p).unwrap_or_default()
    } else {
        String::new()
    }
}
fn first(p: &Path) -> String {
    contents(p).lines().next().unwrap_or("").to_owned()
}
fn entries(p: &Path) -> Vec<PathBuf> {
    let mut rows: Vec<_> = fs::read_dir(p)
        .into_iter()
        .flatten()
        .flatten()
        .map(|e| e.path())
        .collect();
    rows.sort_unstable();
    rows
}
fn private_dir(p: &Path, mode: u32) -> io::Result<()> {
    if !p.exists() {
        match fs::DirBuilder::new().mode(mode).create(p) {
            Err(e) if e.kind() != io::ErrorKind::AlreadyExists => return Err(e),
            _ => (),
        }
    }
    if !fs::symlink_metadata(p)?.is_dir() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    fs::set_permissions(p, fs::Permissions::from_mode(mode))
}
fn atomic(p: &Path, data: &[u8], mode: u32) -> io::Result<()> {
    use std::io::Write;
    let tmp = p.with_file_name(format!(
        "{}.tmp.{}",
        p.file_name().unwrap_or_default().to_string_lossy(),
        std::process::id()
    ));
    let mut f = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(mode)
        .open(&tmp)?;
    let publish = (|| {
        f.set_permissions(fs::Permissions::from_mode(mode))?;
        f.write_all(data)?;
        fs::rename(&tmp, p)
    })();
    if publish.is_err() {
        let _ = fs::remove_file(tmp);
    }
    publish
}
fn remove(p: &Path) -> io::Result<()> {
    match fs::remove_file(p) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        r => r,
    }
}
pub(crate) fn dirs() -> io::Result<()> {
    for name in ["/data", "/data/nemesis", "/data/nemesis/apps", APP] {
        let entry = path(name);
        if entry.is_symlink() && !crate::hooks::storage_alias(&entry) {
            return Err(io::ErrorKind::InvalidData.into());
        }
    }
    if path(APP).join("dp-manager").is_symlink() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let base = path(LOG);
    private_dir(&base, 0o700)?;
    for name in ["run", "seg", "spool", "faults", "before"] {
        private_dir(&base.join(name), 0o700)?;
    }
    Ok(())
}
pub(crate) fn app_guard_clean(args: &[String]) -> i32 {
    settings::app_guard_clean(args)
}
pub fn run(args: &[String]) -> i32 {
    let words: Vec<_> = args.iter().map(String::as_str).collect();
    match words.as_slice() {
        // Read-only even on failure. Never initialize log folders, recover settings
        // or enter the job dispatcher for a parked vehicle-app preview.
        ["demo-guard", rest @ ..] => {
            let allowed = rest.is_empty()
                && crate::sys::process::uid() == 0
                && !boot().is_empty()
                && tier() != "unsupported";
            if let Some(session) = allowed.then(settings::demo_guard).flatten() {
                replyln!("demo_guard=1\ndemo_session={session}");
                return 0;
            }
            replyln!("demo_guard=0");
            return 1;
        }
        ["job", rest @ ..]
            if matches!(
                *rest,
                ["collect" | "start" | "stop" | "livepatch-repair"] | ["pattern", _]
            ) => (),
        ["collect" | "sysinfo" | "pattern-stop" | "scenario-arm" | "scenario-end"
        | "scenario-cancel" | "livepatch-repair" | "dev-from-usb" | "dev-off" | "erase-unsaved"
        | "status" | "stop-for-uninstall" | "cp-theme-retry" | "reconcile"] => (),
        ["lab", rest @ ..] if lab::valid(rest) => (),
        ["pattern", case] if pattern::valid(case) => (),
        ["memory", "arm" | "status" | "clear"] => (),
        ["livepatch-safe" | "light-test", "on" | "off"] | ["diag", "health" | "integrity"] => (),
        ["scenario", n, step, result, age @ ..]
            if number(n, 1, 40)
                && number(step, 1, 12)
                && number(result, 0, 3)
                && (age.is_empty() || matches!(age, [seconds] if number(seconds, 0, 9999))) => (),
        ["d-set", m, "on" | "off"] if TOGGLEABLE.contains(m) => (),
        ["update", version, sum] if update::valid(version, sum) => (),
        ["mark", n, age @ ..] if age.len() <= 1 => {
            if !number(n, 1, 5) || age.first().is_some_and(|s| !number(s, 0, 9999)) {
                return refuse("알 수 없는 표시입니다.");
            }
        }
        ["pattern-note", check, reason, rest @ ..] if rest.len() == 4 => {
            if !(matches!(*check, "0" | "1")
                && number(reason, if *check == "0" { 1 } else { 0 }, 4)
                && rest.iter().all(|v| number(v, -3, 99999)))
            {
                return refuse("알 수 없는 표시입니다.");
            }
        }
        ["backup-list" | "backup-save" | "backup-undo-preview", _]
        | ["backup-preview" | "backup-undo" | "climate-layout", _, _]
        | ["backup-restore", _, _, _]
        | ["nav-list" | "nav-scan" | "nav-off" | "nav-edit"]
        | ["nav-set", _, _]
        | ["nav-export" | "nav-delete", _, _, _]
        | ["nav-save", _, _, _, _]
        | ["nav-import", _, _, _, _, _]
        | ["ui-state" | "job-status" | "job-read" | "livepatch-status" | "defaults" | "start"
        | "stop" | "d-reset"]
        | ["diag", "lanes" | "conn" | "wifi" | "climate"]
        | ["set" | "cc-preset-save" | "cpcc-preset-save", _, _]
        | ["cc-layout" | "cpcc-layout" | "cc-preset-clear" | "cpcc-preset-clear", _] => (),
        ["diag", _] => return refuse("알 수 없는 진단입니다."),
        _ => return refuse("알 수 없는 동작입니다."),
    }
    if let Some(rc) = settings::precheck(&words) {
        return rc;
    }
    if crate::sys::process::uid() != 0 {
        return refuse("NEMESIS root 권한이 필요합니다.");
    }
    let (explicit_job, words) = match words.as_slice() {
        ["job", rest @ ..] => (true, rest),
        other => (false, other),
    };
    let Some((&action, params)) = words.split_first() else {
        return refuse("알 수 없는 동작입니다.");
    };
    if action != "stop-for-uninstall" {
        // update는 같은 거절을 앱이 읽는 낱말(compat)로 답한다.
        if tier() == "unsupported" && action != "update" {
            return refuse("한국형(*.KOR.*) Gen5W 차량 전용입니다.");
        }
        if prop("sys.boot_completed") != "1" {
            return refuse("부팅이 끝나지 않았습니다. 잠시 후 다시 실행하세요.");
        }
    }
    if dirs().is_err() || boot().is_empty() {
        return refuse("기록 폴더 또는 부팅 정보를 확인하지 못했습니다.");
    }
    if matches!(
        action,
        "lab" | "pattern" | "scenario" | "scenario-arm" | "scenario-end" | "scenario-cancel" | "memory"
    ) && !dev_on()
    {
        return refuse("개발 모드에서만 쓸 수 있습니다.");
    }
    if action == "pattern" && !matches!(params, [case] if pattern::valid(case)) {
        return 1;
    }
    let needs_lock = action.starts_with("backup-") || explicit_job
        || matches!(
            action,
            "start"
                | "stop"
                | "defaults"
                | "reconcile"
                | "collect"
                | "pattern"
                | "livepatch-repair"
                | "livepatch-safe"
                | "erase-unsaved"
                | "dev-from-usb"
                | "dev-off"
                | "light-test"
                | "scenario-arm"
                | "stop-for-uninstall"
                | "status"
        )
        || matches!(words, ["set", "log", _]);
    let lock = if needs_lock {
        match jobs::Lock::take() {
            Ok(l) => Some(l),
            Err(e) if action != "stop-for-uninstall" => return refuse(e),
            Err(_) => None,
        }
    } else {
        None
    };
    if (matches!(
        action,
        "stop" | "defaults" | "livepatch-safe" | "erase-unsaved" | "dev-from-usb"
    ) || matches!(words, ["set", "log", _]))
        && jobs::job().is_running_pattern()
    {
        return refuse("패턴 시험 중입니다. 먼저 시험 중단을 누르세요.");
    }
    if explicit_job || matches!(action, "collect" | "pattern" | "livepatch-repair" | "stop") {
        let Some(lock) = lock else {
            return refuse("작업 잠금을 확인하지 못했습니다.");
        };
        return jobs::launch(lock, words);
    }
    let _lab_guard = if matches!(action, "dev-off" | "defaults" | "stop-for-uninstall" | "dev-from-usb") {
        match lab::reset() {
            Ok(guard) => Some(guard),
            Err(_) => return refuse("프로젝션 시험을 종료하지 못했습니다."),
        }
    } else {
        None
    };
    if matches!(action, "dev-off" | "defaults" | "stop-for-uninstall")
        && actions::clear_light_test().is_err()
    {
        return refuse("주야간 신호 시험을 종료하지 못했습니다.");
    }
    if matches!(action, "dev-off" | "defaults" | "stop-for-uninstall") && dev_on() {
        let _ = crate::hub::memory_action("clear");
    }
    match words {
        ["lab", rest @ ..] => lab::run(rest),
        ["light-test", value] => actions::light_test(*value == "on"),
        ["sysinfo"] => collect::sysinfo(),
        ["scenario" | "scenario-arm" | "scenario-end" | "scenario-cancel", ..] => {
            actions::scenario(words)
        }
        ["pattern-stop"] => pattern::stop(false),
        ["dev-off" | "dev-from-usb"] => actions::dev(action),
        ["livepatch-safe", value] => actions::safe(value),
        ["cp-theme-retry"] => settings::retry_theme(),
        ["erase-unsaved"] => actions::erase(),
        ["status"] => actions::status(),
        ["stop-for-uninstall"] => actions::uninstall(),
        ["reconcile"] => actions::reconcile(),
        ["job-status"] => {
            jobs::status();
            0
        }
        ["job-read"] => {
            jobs::mark_read();
            0
        }
        ["ui-state"] => {
            settings::recover_ui();
            state::ui();
            0
        }
        ["memory", action] => {
            let Some(report) = crate::hub::memory_action(action) else {
                return refuse("측정 상태를 확인할 수 없습니다.");
            };
            replyln!("memory={report}");
            0
        }
        ["livepatch-status"] => {
            livepatch::status();
            0
        }
        ["diag", query] => {
            match *query {
                "climate" => reply_raw!("{}", crate::climate::diagnostic()),
                "wifi" => reply_raw!("{}", crate::usbwifi::watch::diagnostic()),
                "health" => return collect::health(),
                "integrity" => livepatch::diag_integrity(),
                kind => state::diag(kind),
            }
            0
        }
        ["start"] => jobs::start(),
        ["update", version, sum] => update::run(version, sum),
        ["mark" | "pattern-note", ..] => state::mark(words),
        _ => {
            let rc = settings::run(args);
            if rc != settings::RECONCILE {
                return rc;
            }
            actions::reconcile()
        }
    }
}
