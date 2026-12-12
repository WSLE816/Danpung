// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use d_common::contract_generated::d_modules::TOGGLEABLE;
mod lanes;

fn off_flag(module: &str) -> PathBuf {
    control(&format!("{module}.off"))
}

fn crash_record(name: &str) -> PathBuf {
    control(&format!("dcrash.{name}"))
}

fn applet(module: &str) -> Option<&'static str> {
    match module {
        "DCorectl" => Some("ctl"),
        "DHealth" => Some("health"),
        "DLogd" => Some("logd"),
        "DClimate" => Some("climate"),
        "DCarPlay" => Some("carplay"),
        "DLanes" => Some("lanes"),
        "DAA" => Some("aa"),
        _ => None,
    }
}

fn fused(name: &str, boot: &str) -> bool {
    let record = super::super::contents(&crash_record(name));
    let Some((line, _)) = record.split_once('\n') else {
        return false;
    };
    let mut fields = line.split([' ', '\t']).filter(|s| !s.is_empty());
    let (Some(id), Some(count), None) = (fields.next(), fields.next(), fields.next()) else {
        return false;
    };
    id == boot
        && !count.starts_with('0')
        && count != "1"
        && count.bytes().all(|b| b.is_ascii_digit())
}

pub(super) fn print_status() -> bool {
    let boot = super::super::boot();
    let mut off = Vec::new();
    let mut blocked = Vec::new();
    for module in TOGGLEABLE {
        if exists(&off_flag(module)) || (module == "D" && exists(&control("D.off.safemode"))) {
            off.push(module);
        }
        if applet(module).is_some_and(|name| fused(name, &boot)) || lanes::fused(module, &boot) {
            blocked.push(module);
        }
    }
    let mut climate_ready = false;
    let states = ["DLanes", "DClimate", "DCarPlay", "DAA"].map(|module| {
        let disabled = if module == "DClimate" {
            ["D.off", "D.off.safemode", "DCore.off", "DClimate.off"]
                .iter()
                .any(|key| exists(&control(key)))
        } else {
            regular(&control("D.off"))
                || regular(&control("D.off.safemode"))
                || regular(&off_flag(module))
        };
        let ready = if module == "DClimate" {
            regular(&path(super::super::APP).join("bin/DCore"))
        } else {
            lanes::system_library(module).is_file()
        };
        let state = if disabled {
            "off"
        } else if !ready {
            "absent"
        } else if blocked.contains(&module) {
            "fused"
        } else {
            "ready"
        };
        if module == "DClimate" {
            climate_ready = state == "ready";
        }
        format!("{module}:{state}")
    });
    for (key, list) in [("d_off", off), ("d_fused", blocked)] {
        println!(
            "{key}={}",
            if list.is_empty() {
                "none".into()
            } else {
                list.join(",")
            }
        );
    }
    println!("d_state={}", states.join(","));
    climate_ready
}

fn service_snapshot(module: &str, applet: &str) -> (bool, bool) {
    let enabled = ["D.off", "D.off.safemode", "DCore.off"]
        .iter()
        .all(|name| !exists(&control(name)));
    (
        enabled && !exists(&off_flag(module)),
        exists(&crash_record(applet)),
    )
}

pub(super) fn apply_files(args: &[&str], commit: bool) -> io::Result<()> {
    let dir = control("");
    fs::set_permissions(&dir, fs::Permissions::from_mode(0o755))?;
    let mut targets = Vec::new();
    let module = match args {
        ["d-set", module, "off"] => {
            let flag = off_flag(module);
            return if commit {
                atomic(&flag, b"", 0o644)
            } else {
                safe_target(&flag)
            };
        }
        ["d-set", module, "on"] => *module,
        ["d-reset"] => "D",
        _ => return Err(invalid()),
    };
    // 변경이 끝날 때까지 앱 소유 디렉터리와 기존 잠금 파일의 FD를 유지한다.
    let mut guards = Vec::new();
    for name in ["DLanes", "DCarPlay", "DAA"] {
        if module == name || module == "D" {
            guards.extend(lanes::add_targets(name, &mut targets)?);
        }
    }
    if module == "D" {
        for item in fs::read_dir(&dir)? {
            let item = item?;
            if item.file_name().as_encoded_bytes().starts_with(b"dcrash.") {
                targets.push(item.path());
            }
        }
        if args[0] == "d-reset" {
            for name in TOGGLEABLE.into_iter().filter(|&name| name != "D") {
                targets.push(off_flag(name));
            }
        }
        targets.push(control("D.off.safemode"));
    } else {
        targets.push(crash_record(module));
        if module == "DCore" {
            for name in ["ctl", "prop", "health", "logd", "climate"] {
                targets.push(crash_record(name));
            }
        } else if let Some(name) = applet(module) {
            targets.push(crash_record(name));
        }
    }
    targets.push(off_flag(module));
    for target in &targets {
        safe_target(target)?;
    }
    if commit {
        for target in targets {
            unlink(&target)?;
        }
    }
    drop(guards);
    Ok(())
}

fn app_guard_clean_in(data: &Path, args: &[String]) -> i32 {
    let Some((phase, rest)) = args.split_first() else {
        return 1;
    };
    if !matches!(phase.as_str(), "check" | "apply") || rest.is_empty() {
        return 1;
    }
    let mut mask = 0u8;
    for module in rest {
        match module.as_str() {
            "DLanes" => mask |= 1,
            "DCarPlay" => mask |= 2,
            "DAA" => mask |= 4,
            _ => return 1,
        }
    }
    let mut targets = Vec::new();
    let mut guards = Vec::new();
    for (bit, module) in [(1, "DLanes"), (2, "DCarPlay"), (4, "DAA")] {
        if mask & bit == 0 {
            continue;
        }
        match lanes::add_targets_in(data, module, &mut targets) {
            Ok(g) => guards.extend(g),
            Err(_) => return 1,
        }
    }
    for target in &targets {
        if safe_target(target).is_err() {
            return 1;
        }
    }
    if phase == "apply" {
        for target in targets {
            if unlink(&target).is_err() {
                return 1;
            }
        }
    }
    drop(guards);
    0
}

pub(super) fn app_guard_clean(args: &[String]) -> i32 {
    app_guard_clean_in(&lanes::data_root(), args)
}

// 호출자는 settings.lock을 보유한다.
pub(super) fn change(args: &[&str]) -> Result<Vec<&'static str>, &'static str> {
    if matches!(args, ["d-reset"] | ["d-set", "D", "on"])
        && super::super::livepatch::safemode_active()
    {
        return Err("안전 모드가 켜져 있어 전체 복구를 실행할 수 없습니다.");
    }
    let services = [
        ("DHealth", "health", "danpung/dp-native-health"),
        ("DClimate", "climate", "danpung/dp-climate"),
    ];
    let before = services.map(|(module, applet, _)| service_snapshot(module, applet));
    if apply_files(args, true).is_err() {
        return Err("D 모듈 설정을 변경할 수 없습니다.");
    }
    if prop::get("sys.danpung.doff_cleared").is_ok_and(|v| !v.is_empty()) {
        let _ = prop::set("sys.danpung.doff_cleared", "");
    }
    Ok(services
        .into_iter()
        .zip(before)
        .filter_map(|((module, applet, name), old)| {
            (service_snapshot(module, applet) != old).then_some(name)
        })
        .collect())
}

pub(super) fn restart_service(name: &str) {
    if let Some(exe) = super::super::livepatch::nemesis_exe() {
        let _ = std::process::Command::new(exe)
            .args(["service", "restart", name])
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Write};
    use std::os::unix::fs::symlink;
    use std::process::{Command, Stdio};
    use std::sync::atomic::{AtomicUsize, Ordering};

    struct TempDir(PathBuf);

    impl TempDir {
        fn new(prefix: &str) -> Self {
            static SEQ: AtomicUsize = AtomicUsize::new(0);
            let dir = std::env::temp_dir().join(format!(
                "danpung-modules-{prefix}-{}-{}",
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

    fn s(items: &[&str]) -> Vec<String> {
        items.iter().map(|v| (*v).to_owned()).collect()
    }

    #[test]
    fn app_guard_clean_rejects_bad_args_and_busy_without_partial_delete() {
        let base = TempDir::new("app-guard-clean");
        assert_eq!(app_guard_clean_in(&base.0, &[]), 1);
        assert_eq!(app_guard_clean_in(&base.0, &s(&["check"])), 1);
        assert_eq!(app_guard_clean_in(&base.0, &s(&["bogus", "DLanes"])), 1);
        assert_eq!(app_guard_clean_in(&base.0, &s(&["check", "DHealth"])), 1);
        assert_eq!(app_guard_clean_in(&base.0, &s(&["apply", "DLanes"])), 0);

        let dipo = base.0.join("com.daudio.app.dipo/files");
        let sink = base.0.join("com.google.android.projection.sink/files");
        fs::create_dir_all(&dipo).unwrap();
        fs::create_dir_all(&sink).unwrap();

        let lanes_file = sink.join("d_lanes.loading");
        let lanes_tmp = sink.join("d_lanes.loading.tmp");
        let cp_file = dipo.join("d_carplay.starts");
        let cp_new = dipo.join("d_carplay.starts.new");
        let cp_lock = dipo.join("d_carplay.lock");
        for p in [&lanes_file, &lanes_tmp, &cp_file, &cp_new] {
            fs::write(p, b"rec").unwrap();
        }
        fs::write(&cp_lock, b"keep").unwrap();
        fs::write(sink.join("d_lanes.lock"), b"keep").unwrap();

        let mut child = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "ctl::settings::modules::lanes::tests::lock_holder_helper",
                "--nocapture",
            ])
            .env("DANPUNG_TEST_LOCK_FILE", &cp_lock)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let mut reader = BufReader::new(child.stdout.take().unwrap());
        let mut ready = String::new();
        loop {
            ready.clear();
            let n = reader.read_line(&mut ready).unwrap();
            assert!(n > 0);
            if ready.trim() == "LOCKED" {
                break;
            }
        }

        // DCarPlay 잠금이 경합 중이면 선행 모듈인 DLanes 파일도 하나도 지우지 않고 1을 반환한다.
        assert_eq!(
            app_guard_clean_in(&base.0, &s(&["apply", "DLanes", "DCarPlay"])),
            1
        );
        for p in [&lanes_file, &lanes_tmp, &cp_file, &cp_new] {
            assert!(p.is_file(), "busy must preserve {}", p.display());
        }

        let mut stdin = child.stdin.take().unwrap();
        stdin.write_all(b"release\n").unwrap();
        drop(stdin);
        assert!(child.wait().unwrap().success());

        // 심볼릭 링크 타깃이 있으면 아무 파일도 지우지 않고 거부한다.
        let bad = sink.join("d_lanes.sess_guard.new");
        symlink(&cp_lock, &bad).unwrap();
        assert_eq!(
            app_guard_clean_in(&base.0, &s(&["apply", "DLanes", "DCarPlay"])),
            1
        );
        for p in [&lanes_file, &lanes_tmp, &cp_file, &cp_new] {
            assert!(p.is_file());
        }
        fs::remove_file(&bad).unwrap();

        // 잠금이 풀리고 정상 파일만 있으면 중복 모듈 인자도 안전하게 처리해 전체를 정리한다.
        assert_eq!(
            app_guard_clean_in(&base.0, &s(&["check", "DLanes", "DCarPlay", "DCarPlay"])),
            0
        );
        for p in [&lanes_file, &lanes_tmp, &cp_file, &cp_new] {
            assert!(p.is_file());
        }
        assert_eq!(
            app_guard_clean_in(&base.0, &s(&["apply", "DLanes", "DCarPlay", "DCarPlay"])),
            0
        );
        for p in [&lanes_file, &lanes_tmp, &cp_file, &cp_new] {
            assert!(!p.exists());
        }
        assert_eq!(fs::read(&cp_lock).unwrap(), b"keep");
    }
}
