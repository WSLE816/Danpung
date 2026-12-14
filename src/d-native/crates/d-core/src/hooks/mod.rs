// SPDX-License-Identifier: GPL-3.0-or-later
//! NEMESIS 설치 수명주기. pre는 아직 설치되지 않은 새 패키지의 작업 디렉터리에서 실행한다.
mod install;
mod porter;
mod pre;
mod uninstall;

use crate::{path, prop};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    os::{
        fd::AsRawFd,
        unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt},
    },
    path::{Component, Path, PathBuf},
    process::{Command, Stdio},
};

const APP: &str = "/data/nemesis/apps/danpung";
const CONTROL: &str = "/data/nemesis/danpung-control";
const NATIVE: &str = "/data/nemesis/danpung-native";
const NEMESIS: &str = "/system/xbin/nemesis";
const DIPO: &str = "/data/data/com.daudio.app.dipo/files";
const GPM: &str = "/data/data/com.google.android.projection.sink/files";
pub(crate) const APPS: &[&str] = &[
    "HKMC_GPM",
    "HKMC_DiPO",
    "HKMC_Navi_ExSL",
    "Iap2ServerApp",
    "PhoneProjection",
    "Bluetooth",
    "HKMC_BtSettings",
];
const ADB_ENABLE: &str = "persist.service.adb.tcp.enable";
const ADB_PORT: &str = "persist.adb.tcp.port";
const ADB_LEGACY: &str = "/data/nemesis/wireless.carplay.aa.adb";

pub(super) fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
pub(super) fn regular(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok_and(|m| m.is_file())
}
pub(super) fn exists(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok()
}

// 디렉터리를 한 성분씩 열고 FD를 고정한다. 이후 앱이 쓰는 디렉터리가 교체되어도
// 파일 삭제와 읽기는 최초 검사한 디렉터리 안의 항목에만 적용된다.
struct Dir(File);
pub(crate) fn checked_dir(path: &Path) -> bool {
    Dir::open(path).is_ok()
}
impl Dir {
    fn open(p: &Path) -> io::Result<Self> {
        if !p.is_absolute() {
            return Err(invalid());
        }
        let mut dir = Self(File::open("/")?);
        for part in p.components() {
            match part {
                Component::RootDir => continue,
                Component::Normal(name) => {
                    let directory = if cfg!(target_arch = "arm") {
                        0x4000
                    } else {
                        0x10000
                    };
                    dir = Self(
                        OpenOptions::new()
                            .read(true)
                            .custom_flags(crate::ctl::NOFOLLOW | directory)
                            .open(dir.base().join(name))?,
                    );
                }
                _ => return Err(invalid()),
            }
        }
        Ok(dir)
    }
    fn base(&self) -> PathBuf {
        PathBuf::from(format!("/proc/self/fd/{}", self.0.as_raw_fd()))
    }
    fn child(&self, name: &str) -> PathBuf {
        self.base().join(name)
    }
    fn ensure(p: &Path, mode: u32) -> io::Result<Self> {
        let parent = Self::open(p.parent().ok_or_else(invalid)?)?;
        let dest = parent.base().join(p.file_name().ok_or_else(invalid)?);
        match fs::DirBuilder::new().mode(mode).create(&dest) {
            Err(e) if e.kind() != io::ErrorKind::AlreadyExists => return Err(e),
            _ => (),
        }
        let dir = Self::open(p)?;
        dir.0.set_permissions(fs::Permissions::from_mode(mode))?;
        Ok(dir)
    }
    fn remove_matching(&self, select: impl Fn(&str) -> bool, links: bool) -> io::Result<()> {
        for entry in fs::read_dir(self.base())? {
            let entry = entry?;
            let kind = entry.file_type()?;
            if (kind.is_file() || (links && kind.is_symlink()))
                && entry.file_name().to_str().is_some_and(&select)
            {
                unlink(&entry.path())?;
            }
        }
        Ok(())
    }
    fn atomic(&self, name: &str, data: &[u8], mode: u32) -> io::Result<()> {
        let dest = self.child(name);
        if exists(&dest) && !regular(&dest) {
            return Err(invalid());
        }
        let tmp = self.child(&format!("{name}.tmp.{}", std::process::id()));
        let mut file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(mode)
            .open(&tmp)?;
        let result = (|| {
            file.set_permissions(fs::Permissions::from_mode(mode))?;
            file.write_all(data)?;
            file.sync_all()?;
            fs::rename(&tmp, dest)?;
            self.0.sync_all()
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
        }
        result
    }
}
fn unlink(p: &Path) -> io::Result<()> {
    match fs::remove_file(p) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        other => other,
    }
}
pub(super) fn read_file(p: &Path, limit: usize) -> io::Result<Vec<u8>> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(crate::ctl::NOFOLLOW | 0x800)
        .open(p)?;
    if !file.metadata()?.is_file() {
        return Err(invalid());
    }
    let mut buf = Vec::new();
    file.take(limit as u64 + 1).read_to_end(&mut buf)?;
    if buf.len() > limit {
        return Err(invalid());
    }
    Ok(buf)
}
fn read_text(p: &Path, limit: usize) -> io::Result<String> {
    String::from_utf8(read_file(p, limit)?).map_err(|_| invalid())
}
fn quiet(exe: &Path) -> Command {
    let mut cmd = Command::new(exe);
    cmd.stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    cmd
}
pub(super) fn nemesis_status() -> io::Result<String> {
    let exe = path(NEMESIS);
    if !regular(&exe) {
        return Err(invalid());
    }
    let out = quiet(&exe)
        .args(["livepatch", "status"])
        .stdout(Stdio::piped())
        .output()?;
    if !out.status.success() {
        return Err(invalid());
    }
    String::from_utf8(out.stdout).map_err(|_| invalid())
}
fn dalvik_clean(apps: bool, legacy_jar: bool, current_jar: bool) {
    for name in [
        "/data/dalvik-cache",
        "/data/dalvik-cache/arm",
        "/cache/dalvik-cache",
    ] {
        let Ok(dir) = Dir::open(&path(name)) else {
            continue;
        };
        let _ = dir.remove_matching(
            |entry| {
                (apps
                    && name != "/cache/dalvik-cache"
                    && APPS
                        .iter()
                        .any(|a| entry.starts_with(&format!("system@app@{a}"))))
                    || (legacy_jar
                        && entry
                            == "data@nemesis@apps@danpung@kr-grt-usbwifi@provider.jar@classes.dex")
                    || (current_jar
                        && matches!(
                            entry,
                            "data@nemesis@apps@danpung@dp-usbwifi@provider.jar@classes.dex"
                                | "data@nemesis@apps@danpung@dp-manager@DClimateBinder.jar@classes.dex"
                                | "data@nemesis@apps@danpung@dp-manager@DTbtBinder.jar@classes.dex"
                        ))
            },
            false,
        );
    }
}
fn stale_pids() {
    if let Ok(dir) = Dir::open(&path("/data/nemesis/pids")) {
        let _ = dir.remove_matching(
            |s| {
                ["danpung+grt-usbwifi-provider", "danpung+logd"]
                    .iter()
                    .any(|prefix| {
                        s.strip_prefix(prefix)
                            .is_some_and(|rest| rest.is_empty() || rest.starts_with('.'))
                    })
            },
            false,
        );
    }
}
fn sync() {
    unsafe extern "C" {
        fn sync();
    }
    unsafe { sync() }
}

pub(crate) fn run(args: &[String]) -> i32 {
    unsafe extern "C" {
        fn geteuid() -> u32;
        fn umask(mode: u32) -> u32;
    }
    let (kind, update) = match args {
        [kind] => (kind, false),
        [kind, option] if matches!(kind.as_str(), "preun" | "postun") && option == "--update" => {
            (kind, true)
        }
        _ => return 64,
    };
    if unsafe { geteuid() } != 0 {
        return 77;
    }
    unsafe {
        umask(0o077);
    }
    let result = match kind.as_str() {
        "pre" => pre::run(),
        "post" => install::run(),
        "preun" => uninstall::preun(update),
        "postun" => uninstall::postun(update),
        _ => return 64,
    };
    let should_record = matches!(kind.as_str(), "pre" | "post") || update || result.is_err();
    if should_record {
        if let Ok(control) = Dir::open(&path(CONTROL)) {
            let (rc, err) = match &result {
                Ok(()) => (0, String::from("-")),
                Err(e) => {
                    let s = e.to_string();
                    let token = if !s.is_empty()
                        && s.len() <= 32
                        && s.bytes()
                            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
                    {
                        s
                    } else if let Some(os) = e.raw_os_error() {
                        format!("errno_{}", os.unsigned_abs())
                    } else {
                        String::from("io_error")
                    };
                    (1, token)
                }
            };
            let line = format!(
                "v=1 hook={kind} update={} rc={rc} err={err}\n",
                u8::from(update)
            );
            let _ = control.atomic("hooks.last", line.as_bytes(), 0o600);
        }
    }
    match result {
        Ok(()) => 0,
        Err(e) => {
            eprintln!("danpung.{kind}.error={e}");
            1
        }
    }
}
