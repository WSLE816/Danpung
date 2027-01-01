// SPDX-License-Identifier: GPL-3.0-or-later
#![cfg_attr(not(test), deny(
    clippy::unwrap_used, clippy::expect_used, clippy::panic, clippy::unreachable,
    clippy::todo, clippy::unimplemented, clippy::print_stdout, clippy::print_stderr,
    unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks,
))]

// ARMv7에서는 긴 바이트 문자열 패턴이 바이트별 비교로 풀린다.
// 로그 필터는 슬라이스의 동등 비교와 이 목록 조회로 같은 입력을 판정한다.
#[inline(never)]
fn is_one_of(value: &[u8], labels: &[&[u8]]) -> bool {
    labels.contains(&value)
}

#[macro_use]
mod output;

#[cfg(any(target_os = "linux", test))]
mod climate;
#[cfg(target_os = "linux")]
mod ctl;
#[cfg(target_os = "linux")]
mod health;
#[cfg(target_os = "linux")]
mod incident;
#[cfg(target_os = "linux")]
mod hub;
#[cfg(target_os = "linux")]
mod hooks;
#[cfg(target_os = "linux")]
mod logd;
#[cfg(target_os = "linux")]
mod prop;
#[cfg(target_os = "linux")]
mod service;
#[cfg(target_os = "linux")]
mod startup;
#[cfg(target_os = "linux")]
mod supervisor;
#[cfg(target_os = "linux")]
mod sys;
#[cfg(target_os = "linux")]
mod usbwifi;

#[cfg(target_os = "linux")]
use std::path::PathBuf;
use std::{env, path::Path, process::ExitCode};

#[cfg(target_os = "linux")]
pub(crate) fn path(absolute: &str) -> PathBuf {
    match env::var_os("DANPUNG_ROOT") {
        Some(root) => PathBuf::from(root).join(absolute.trim_start_matches('/')),
        None => absolute.into(),
    }
}

#[cfg(target_os = "linux")]
fn background_health() {
    use std::{fs, io::Write};
    let dir = path("/data/nemesis/danpung-control");
    let setting = |name: &str| {
        let file = dir.join(name);
        fs::symlink_metadata(&file).ok()?.is_file().then_some(())?;
        fs::read_to_string(file).ok()
    };
    if setting("cg.mode").as_deref().map(str::trim_end) == Some("off") {
        return;
    }
    for entry in [
        "/dev/cpuctl/bg_non_interactive/tasks",
        "/dev/cpuctl/apps/bg_non_interactive/tasks",
    ] {
        if fs::OpenOptions::new()
            .write(true)
            .open(path(entry))
            .and_then(|mut f| writeln!(f, "{}", std::process::id()))
            .is_ok()
        {
            break;
        }
    }
    let nice = setting("cg.nice")
        .and_then(|v| v.trim_end().parse::<u8>().ok())
        .filter(|n| *n <= 19)
        .unwrap_or(19);
    sys::process::priority(0, nice);
}

#[cfg(target_os = "linux")]
fn foreground_climate() {
    use std::io::Write;
    if let Ok(mut tasks) = std::fs::OpenOptions::new()
        .write(true)
        .open(path("/dev/cpuctl/apps/tasks"))
    {
        let _ = writeln!(tasks, "{}", std::process::id());
    }
    sys::process::priority(0, 0);
}

fn applet(name: &str) -> Option<(&'static str, &'static std::ffi::CStr)> {
    Some(match name {
        "DProp" | "prop" => ("prop", c"DProp"),
        "DCtl" | "ctl" => ("ctl", c"DCtl"),
        "hub" => ("hub", c"DHub"),
        "DHealth" | "health" => ("health", c"DHealth"),
        "DClimate" | "climate" => ("climate", c"DClimate"),
        "DLogd" | "logd" => ("logd", c"DLogd"),
        "DLogEpoch" | "log-epoch" => ("log-epoch", c"DLogEpoch"),
        "DLogBasic" => ("logd-basic", c"DLogBasic"),
        "DLogDetail" => ("logd-detail", c"DLogDetail"),
        "app-guard-clean" => ("app-guard-clean", c"DCore"),
        "hook" => ("hook", c"DHook"),
        "usbwifi" => ("usbwifi", c"DUsbWifi"),
        "DNetlinkAp" | "netlink-ap" => ("netlink-ap", c"DNetlinkAp"),
        "selftest" => ("selftest", c"DCore"),
        _ => return None,
    })
}

fn main() -> ExitCode {
    let mut args = env::args_os();
    let exe = args.next().unwrap_or_default();
    let command = Path::new(&exe)
        .file_name()
        .and_then(|s| s.to_str())
        .and_then(applet)
        .or_else(|| args.next().and_then(|s| s.to_str().and_then(applet)));
    let Some((command, _comm)) = command else {
        return ExitCode::from(64);
    };
    let raw_args: Vec<_> = args.collect();
    #[cfg(target_os = "linux")]
    if command == "netlink-ap" {
        sys::process::set_comm(_comm);
        return ExitCode::from(usbwifi::netlink_ap::run_os(&raw_args) as u8);
    }
    let Some(args) = raw_args
        .into_iter()
        .map(|a| a.into_string().ok())
        .collect::<Option<Vec<_>>>()
    else {
        return ExitCode::from(64);
    };
    #[cfg(target_os = "linux")]
    {
        let service_mode = args.as_slice() == ["supervise"];
        let comm = match (command, service_mode) {
            ("climate", true) => c"DClimSup",
            ("health", true) => c"DHealthSup",
            _ => _comm,
        };
        if (command == "health" && !service_mode && !health::install_signals())
            || (command == "climate" && !service_mode && !climate::install_signals())
            || (command == "logd"
                && args.first().is_some_and(|s| s == "supervise")
                && !supervisor::install_signals())
        {
            return ExitCode::FAILURE;
        }
        if !sys::process::set_comm(comm) {
            return ExitCode::FAILURE;
        }
    }
    let rc = match command {
        "selftest" if args.is_empty() => {
            replyln!("DCore selftest ok");
            0
        }
        #[cfg(target_os = "linux")]
        "hub" => hub::run(&args),
        #[cfg(target_os = "linux")]
        "hook" => hooks::run(&args),
        #[cfg(target_os = "linux")]
        "usbwifi" => usbwifi::run(&args),
        #[cfg(target_os = "linux")]
        "prop" => prop::run(&args),
        #[cfg(target_os = "linux")]
        "logd" => logd::run(&args),
        #[cfg(target_os = "linux")]
        "ctl" => ctl::run(&args),
        #[cfg(target_os = "linux")]
        "health" | "climate" if args == ["supervise"] => service::run(command),
        #[cfg(target_os = "linux")]
        "climate" => {
            foreground_climate();
            service::remember_package();
            climate::run(&args)
        }
        #[cfg(target_os = "linux")]
        "health" => {
            background_health();
            health::run(&args)
        }
        #[cfg(target_os = "linux")]
        "log-epoch" => sys::logger::epoch(&args),
        #[cfg(target_os = "linux")]
        "logd-basic" => logd::run_filter(false, &args),
        #[cfg(target_os = "linux")]
        "logd-detail" => logd::run_filter(true, &args),
        #[cfg(target_os = "linux")]
        "app-guard-clean" => ctl::app_guard_clean(&args),
        _ => 64,
    };
    ExitCode::from(output::finish(command, &args, rc))
}
