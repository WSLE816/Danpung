// SPDX-License-Identifier: GPL-3.0-or-later
mod access;
mod link;
pub(crate) use link::wireless;
pub(crate) mod netlink_ap;
pub(crate) mod radio;
pub(crate) mod watch;

use crate::{
    hooks::{checked_dir, nemesis_status, read_file, regular},
    path, prop,
};
use std::{
    fs, io,
    os::unix::{fs::PermissionsExt, process::CommandExt},
    process::{Command, Stdio},
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};

const BASE: &str = "/data/nemesis/apps/danpung/dp-usbwifi";
const PROVIDER: &str = "kr.danpung.grt.ProviderMain";
static STOP: AtomicBool = AtomicBool::new(false);
extern "C" fn on_stop(_: i32) {
    STOP.store(true, Ordering::Relaxed);
}
unsafe extern "C" {
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    fn setrlimit(resource: i32, lim: *const [u64; 2]) -> i32;
}
fn mounted(text: &str) -> bool {
    let mut lines = text.lines();
    if lines.next() != Some("wrapper=1 safe=0") {
        return false;
    }
    let mut present = false;
    for line in lines {
        if line.starts_with("wrapper=") {
            return false;
        }
        present |= matches!(
            line,
            "/system/app/HKMC_DiPO.odex mounted" | "/system/app/HKMC_DiPO.odex farmed"
        );
    }
    present
}
fn execute(mode: &str) -> io::Result<i32> {
    let dir = path(BASE);
    let app = dir.parent().ok_or_else(crate::hooks::invalid)?;
    let jar = dir.join("provider.jar");
    let helper = app.join("bin/DCore");
    let vm = path("/system/bin/app_process");
    if !checked_dir(&dir)
        || !regular(&jar)
        || !vm
            .metadata()
            .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
    {
        return Ok(1);
    }
    if mode == "run" {
        if !read_file(&app.join("BUILD"), 4096)?.starts_with(b"danpung-") {
            return Ok(1);
        }
        // 서비스 관리자가 부팅 대기 중인 PID에도 즉시 종료 신호를 보낼 수 있다.
        // SAFETY: on_stop is a C signal callback that only stores an atomic flag.
        unsafe {
            signal(15, on_stop);
            signal(2, on_stop);
        }
        while prop::get("sys.boot_completed").unwrap_or_default() != "1" {
            for _ in 0..20 {
                if STOP.load(Ordering::Relaxed) {
                    return Ok(0);
                }
                std::thread::sleep(Duration::from_millis(100));
            }
        }
        if STOP.load(Ordering::Relaxed) || !nemesis_status().is_ok_and(|s| mounted(&s)) {
            return Ok(0);
        }
    }
    if mode != "stop" {
        if !checked_dir(&app.join("bin")) || !regular(&helper) {
            return Ok(1);
        }
        fs::set_permissions(&helper, fs::Permissions::from_mode(0o755))?;
    }
    let mut cmd = Command::new(vm);
    cmd.env("CLASSPATH", &jar)
        .env("DANPUNG_GRT_NATIVE_HELPER", &helper)
        .env(
            "PATH",
            "/data/nemesis/bin:/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin",
        )
        .env("LD_LIBRARY_PATH", "/vendor/lib:/system/lib")
        .env("LC_ALL", "C")
        .arg(&dir)
        .args(["--nice-name=dp-usbwifi-provider", PROVIDER])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    // stop은 root 피어 검증을 거친 뒤 관리자가 소유한 PID/시작시각 원장을 정리한다.
    if mode != "run" {
        cmd.arg(mode);
    }
    if mode == "stop" {
        let graceful = cmd.status().is_ok_and(|s| s.success());
        let manager = path("/system/xbin/nemesis");
        if regular(&manager)
            && Command::new(manager)
                .args(["service", "stop", "danpung/dp-usbwifi-provider"])
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status()
                .is_ok_and(|s| s.success())
        {
            return Ok(0);
        }
        return Ok(i32::from(!graceful));
    }
    if STOP.load(Ordering::Relaxed) {
        return Ok(0);
    }
    Err(cmd.exec())
}
pub(crate) fn run(args: &[String]) -> i32 {
    let mode = match args {
        [] => "run",
        [s] if matches!(s.as_str(), "run" | "stop" | "check" | "watch") => s,
        _ => return 64,
    };
    if crate::sys::process::uid() != 0 {
        return 77;
    }
    crate::sys::process::private_files();
    // SAFETY: two 64-bit rlim_t values match musl on ARM and glibc on x86-64.
    unsafe { setrlimit(4, &[0, 0]) };
    if mode == "watch" {
        return watch::run().unwrap_or(1);
    }
    let result = execute(mode).unwrap_or(1);
    if mode == "stop" {
        watch::cleanup();
    }
    result
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn requires_active_wrapper_and_mounted_dipo() {
        assert!(mounted(
            "wrapper=1 safe=0\n/system/app/HKMC_DiPO.odex farmed\n"
        ));
        assert!(!mounted(
            "wrapper=1 safe=1\n/system/app/HKMC_DiPO.odex mounted\n"
        ));
        assert!(!mounted(
            "wrapper=1 safe=0\n/system/app/HKMC_DiPO.odex absent\n"
        ));
        assert!(!mounted(
            "wrapper=1 safe=0\nwrapper=1 safe=1\n/system/app/HKMC_DiPO.odex farmed\n"
        ));
    }
    #[test]
    fn fixture_exec() {
        if let Ok(mode) = std::env::var("DANPUNG_FIXTURE_USBWIFI") {
            assert_eq!(execute(&mode).unwrap(), 0);
        }
    }
    #[test]
    fn vm_inherits_service_pid_and_stop_requests_manager_cleanup() {
        let root = std::env::temp_dir().join(format!("dp-usbwifi-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Temp(std::path::PathBuf);
        impl Drop for Temp {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }
        let _temp = Temp(root.clone());
        let file = |p: &str| root.join(p.trim_start_matches('/'));
        let service = file(BASE);
        let app_bin = service.parent().unwrap().join("bin");
        for dir in [
            &service,
            &app_bin,
            &file("system/bin"),
            &file("system/xbin"),
            &file("props"),
        ] {
            fs::create_dir_all(dir).unwrap();
        }
        let stub = |p: &str, script: &[u8]| {
            fs::write(file(p), script).unwrap();
            fs::set_permissions(file(p), fs::Permissions::from_mode(0o755)).unwrap();
        };
        fs::write(service.parent().unwrap().join("BUILD"), "danpung-test\n").unwrap();
        fs::write(service.join("provider.jar"), []).unwrap();
        let helper = app_bin.join("DCore");
        fs::write(&helper, []).unwrap();
        fs::write(file("props/sys.boot_completed"), "1").unwrap();
        stub("system/xbin/nemesis",b"#!/bin/sh\nif [ \"$1\" = livepatch ]; then echo 'wrapper=1 safe=0'; echo '/system/app/HKMC_DiPO.odex mounted'; else echo \"$*\" > \"$DANPUNG_ROOT/stopped\"; fi\n");
        stub("system/bin/app_process",b"#!/bin/sh\n{ echo \"$$\"; echo \"$CLASSPATH\"; echo \"$DANPUNG_GRT_NATIVE_HELPER\"; echo \"$*\"; } > \"$DANPUNG_ROOT/vm\"\n");
        let child = |mode: &str| {
            Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "usbwifi::tests::fixture_exec"])
                .env("DANPUNG_ROOT", &root)
                .env("DANPUNG_PROP_MOCK_DIR", file("props"))
                .env("DANPUNG_FIXTURE_USBWIFI", mode)
                .stdout(Stdio::null())
                .spawn()
                .unwrap()
        };
        let mut service_pid = child("run");
        let pid = service_pid.id();
        assert!(service_pid.wait().unwrap().success());
        let trace = fs::read_to_string(file("vm")).unwrap();
        let lines: Vec<_> = trace.lines().collect();
        assert_eq!(
            lines,
            [
                pid.to_string(),
                service.join("provider.jar").display().to_string(),
                helper.display().to_string(),
                format!(
                    "{} --nice-name=dp-usbwifi-provider {PROVIDER}",
                    service.display()
                )
            ]
        );
        assert_eq!(
            fs::metadata(helper).unwrap().permissions().mode() & 0o777,
            0o755
        );
        assert!(child("stop").wait().unwrap().success());
        assert_eq!(
            fs::read_to_string(file("stopped")).unwrap().trim(),
            "service stop danpung/dp-usbwifi-provider"
        );
    }
}
