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

// KitKat ZygoteConnection.applyInvokeWithSystemProperty clips the ASCII
// property name, including "wrap.", then removes one trailing period.
const WRAP_LIMIT: usize = 31;

fn wrapper_key<'a>(package: &str, buf: &'a mut [u8; WRAP_LIMIT]) -> Option<&'a str> {
    // Reject invalid names before clipping, even if the prefix alone is valid.
    if package.is_empty() || !package.is_ascii() || package.as_bytes().contains(&0) {
        return None;
    }
    let mut len = 0;
    for (out, byte) in buf
        .iter_mut()
        .zip(b"wrap.".iter().chain(package.as_bytes()))
    {
        *out = *byte;
        len += 1;
    }
    let key = std::str::from_utf8(buf.get(..len)?).ok()?;
    Some(key.strip_suffix('.').unwrap_or(key))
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
    pub(crate) fn smaps(&self, pid: i32) -> PathBuf {
        self.proc_root.join(pid.to_string()).join("smaps")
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
        if !wrapper_key(package, &mut [0; WRAP_LIMIT])
            .and_then(|name| crate::prop::get(name).ok())
            .is_some_and(|wrap| !wrap.is_empty())
        {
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
        let mut buf = [0; WRAP_LIMIT];
        for (package, expected) in [
            (
                "com.daudio.app.phoneprojection",
                "wrap.com.daudio.app.phoneprojec",
            ),
            (
                "com.google.android.projection.sink",
                "wrap.com.google.android.project",
            ),
            ("com.daudio.app.dipo", "wrap.com.daudio.app.dipo"),
            ("com.tcc.iap2server", "wrap.com.tcc.iap2server"),
            (
                "abcdefghijklmnopqrstuvwxy.zz",
                "wrap.abcdefghijklmnopqrstuvwxy",
            ),
        ] {
            assert_eq!(wrapper_key(package, &mut buf), Some(expected));
        }
    }

    #[test]
    fn wrapper_key_rejects_non_ascii_and_nul_on_both_sides_of_the_limit() {
        let mut buf = [0; WRAP_LIMIT];
        assert_eq!(wrapper_key("", &mut buf), None);
        for n in 0..=64 {
            let name = "a".repeat(n);
            for suffix in ["한글", "\0suffix", "é", "🚗"] {
                assert_eq!(wrapper_key(&format!("{name}{suffix}"), &mut buf), None);
            }
            if n > 0 {
                let expected = format!("wrap.{}", "a".repeat(n.min(26)));
                assert_eq!(wrapper_key(&name, &mut buf), Some(expected.as_str()));
            }
        }
    }
}
