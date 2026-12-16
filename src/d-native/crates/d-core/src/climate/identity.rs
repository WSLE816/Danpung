// SPDX-License-Identifier: GPL-3.0-or-later
use super::platform::Cred;
use d_climate_wire::CallerRole;
use std::{
    env, fs,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Reject {
    NoStart,
    NoList,
    Uid,
    DupRow,
    Cmdline,
    Ppid,
    NotZygote,
    StartChanged,
}

impl Reject {
    pub fn code(self) -> &'static str {
        match self {
            Self::NoStart => "no_start",
            Self::NoList => "no_list",
            Self::Uid => "uid",
            Self::DupRow => "dup_row",
            Self::Cmdline => "cmdline",
            Self::Ppid => "ppid",
            Self::NotZygote => "not_zygote",
            Self::StartChanged => "start_changed",
        }
    }
}

fn check_uid(list: &str, package: &str, uid: u32) -> Result<(), Reject> {
    let mut rows = list
        .lines()
        .map(str::split_ascii_whitespace)
        .filter(|row| row.clone().next() == Some(package));
    let mut row = rows.next().ok_or(Reject::NoList)?;
    if rows.next().is_some() {
        return Err(Reject::DupRow);
    }
    if row.nth(1).and_then(|s| s.parse::<u32>().ok()) != Some(uid) {
        return Err(Reject::Uid);
    }
    Ok(())
}

// KitKat ZygoteConnection.applyInvokeWithSystemProperty truncates the ASCII package key
// to 31 bytes and drops a trailing period after truncation.
fn wrapper_key(package: &str) -> String {
    let mut key = format!("wrap.{package}");
    key.truncate(31);
    if key.ends_with('.') {
        key.pop();
    }
    key
}

pub struct Identities {
    proc_root: PathBuf,
    packages: PathBuf,
    zygote_override: Option<String>,
}

impl Identities {
    pub fn new() -> Self {
        Self {
            proc_root: env::var_os("DANPUNG_PROC_ROOT")
                .map(PathBuf::from)
                .unwrap_or_else(|| "/proc".into()),
            packages: env::var_os("DANPUNG_PACKAGES_LIST")
                .map(PathBuf::from)
                .unwrap_or_else(|| crate::path("/data/system/packages.list")),
            zygote_override: env::var("DANPUNG_ZYGOTE_PID").ok(),
        }
    }
    fn cmdline_is(&self, dir: &Path, name: &[u8]) -> bool {
        fs::read(dir.join("cmdline"))
            .is_ok_and(|bytes| bytes.split(|b| *b == 0).next() == Some(name))
    }
    pub fn start(&self, pid: i32) -> Option<u64> {
        let stat = fs::read_to_string(self.proc_root.join(pid.to_string()).join("stat")).ok()?;
        let (actual_pid, rest) = stat.split_once(" (")?;
        if actual_pid.parse::<i32>().ok()? != pid {
            return None;
        }
        // comm 자체가 ')'와 공백을 포함할 수 있다. 뒤에서 닫는 괄호를 찾는다.
        rest.rsplit_once(") ")?
            .1
            .split_ascii_whitespace()
            .nth(19)?
            .parse()
            .ok()
    }
    fn parent(dir: &Path) -> Result<i32, Reject> {
        let status = fs::read_to_string(dir.join("status")).map_err(|_| Reject::Ppid)?;
        status
            .lines()
            .find_map(|l| l.strip_prefix("PPid:"))
            .and_then(|s| s.trim().parse().ok())
            .filter(|pid| *pid > 0)
            .ok_or(Reject::Ppid)
    }

    fn is_zygote(&self, pid: i32) -> bool {
        match &self.zygote_override {
            Some(s) => s.parse::<i32>().ok() == Some(pid),
            None => self.cmdline_is(&self.proc_root.join(pid.to_string()), b"zygote"),
        }
    }

    fn wrapped_orphan(&self, dir: &Path, package: &str) -> bool {
        // After the wrapper shell exits the kernel retains no grandparent. Check both
        // the configured wrapper and the executable image behind the adopted PID.
        if !crate::prop::get(&wrapper_key(package)).is_ok_and(|wrap| !wrap.is_empty()) {
            return false;
        }
        let (Ok(image), Ok(root)) = (
            fs::metadata(dir.join("exe")),
            fs::metadata(crate::path("/")),
        ) else {
            return false;
        };
        // With NEMESIS installed, /system/bin/app_process is a shell script which
        // execs the preserved stock image app_process.real (livepatch.c, WRAPPER_REAL).
        if !image.is_file() || image.uid() != root.uid() || image.mode() & 0o022 != 0 {
            return false;
        }
        ["/system/bin/app_process", "/system/bin/app_process.real"]
            .iter()
            .any(|path| {
                fs::metadata(crate::path(path))
                    .is_ok_and(|system| system.dev() == image.dev() && system.ino() == image.ino())
            })
    }

    pub fn verify(&self, cred: Cred, role: CallerRole) -> Result<u64, Reject> {
        let package = match role {
            CallerRole::Cp => "com.daudio.app.dipo",
            CallerRole::Aa => "com.google.android.projection.sink",
        };
        self.verify_app(cred, package)
    }
    pub(crate) fn verify_app(&self, cred: Cred, package: &str) -> Result<u64, Reject> {
        let start = self.start(cred.pid).ok_or(Reject::NoStart)?;
        let list = fs::read_to_string(&self.packages).map_err(|_| Reject::NoList)?;
        check_uid(&list, package, cred.uid)?;
        let dir = self.proc_root.join(cred.pid.to_string());
        if !self.cmdline_is(&dir, package.as_bytes()) {
            return Err(Reject::Cmdline);
        }
        let ppid = Self::parent(&dir)?;
        if ppid == 1 {
            if !self.wrapped_orphan(&dir, package) {
                return Err(Reject::NotZygote);
            }
        } else if !self.is_zygote(ppid) {
            let parent = self.proc_root.join(ppid.to_string());
            if !(self.cmdline_is(&parent, b"/system/bin/sh") || self.cmdline_is(&parent, b"sh"))
                || !self.is_zygote(Self::parent(&parent)?)
            {
                return Err(Reject::NotZygote);
            }
        }
        if self.start(cred.pid) != Some(start) {
            return Err(Reject::StartChanged);
        }
        Ok(start)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn package_uid_comes_from_one_exact_row() {
        assert_eq!(check_uid("pkg.extra 10", "pkg", 10), Err(Reject::NoList));
        assert_eq!(check_uid("pkg 20\npkg 10", "pkg", 10), Err(Reject::DupRow));
        assert_eq!(check_uid("pkg x", "pkg", 10), Err(Reject::Uid));
        assert_eq!(check_uid("pkg 20", "pkg", 10), Err(Reject::Uid));
        assert_eq!(
            check_uid("other 10\npkg 10 0 /data/data/pkg", "pkg", 10),
            Ok(())
        );
    }

    #[test]
    fn kitkat_wrapper_property_uses_the_zygote_key() {
        assert_eq!(
            wrapper_key("com.daudio.app.dipo"),
            "wrap.com.daudio.app.dipo"
        );
        assert_eq!(
            wrapper_key("com.google.android.projection.sink"),
            "wrap.com.google.android.project"
        );
        assert_eq!(
            wrapper_key("abcdefghijklmnopqrstuvwxy.zz"),
            "wrap.abcdefghijklmnopqrstuvwxy"
        );
    }
}
