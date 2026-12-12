// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! Linux 호스트에서 Java가 게시한 iAP2 테마 파일의 수명과 TLV 경계를 확인한다.

use core::sync::atomic::{AtomicU64, Ordering};
use std::{
    format,
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    os::{
        fd::AsRawFd,
        unix::fs::{MetadataExt, OpenOptionsExt},
    },
    path::{Component, Path, PathBuf},
};

use crate::iap2_gate::{fields, ReplyMode, MAX_REPLY};
const NOFOLLOW: i32 = if cfg!(target_arch = "arm") {
    0o100000
} else {
    0o400000
};
const DIRECTORY: i32 = if cfg!(target_arch = "arm") {
    0o40000
} else {
    0o200000
};
const REQUEST: &str = "danpung-theme.req";
static TEMP_ID: AtomicU64 = AtomicU64::new(0);

#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum RequestOutcome {
    Sent = 1,
    Parameters = 2,
    Reply = 3,
    Packet = 4,
    Memory = 5,
    Link = 6,
}

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

fn child(dir: &File, name: impl AsRef<Path>) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd())).join(name)
}

fn directory(path: &Path) -> io::Result<File> {
    if path.as_os_str().is_empty() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let open = |p: &Path| {
        OpenOptions::new()
            .read(true)
            .custom_flags(NOFOLLOW | DIRECTORY)
            .open(p)
    };
    let mut dir = open(Path::new(if path.is_absolute() { "/" } else { "." }))?;
    for part in path.components() {
        match part {
            Component::RootDir | Component::CurDir => {}
            Component::Normal(name) => dir = open(&child(&dir, name))?,
            _ => return Err(io::ErrorKind::InvalidInput.into()),
        }
    }
    Ok(dir)
}

fn regular(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(NOFOLLOW | 0o4000)
        .open(path)?;
    if !file.metadata()?.is_file() {
        return Err(invalid());
    }
    Ok(file)
}

fn identity(file: &File) -> io::Result<(u64, u64)> {
    let meta = file.metadata()?;
    Ok((meta.dev(), meta.ino()))
}

/// 여분 한 바이트까지 읽어 크기 메타데이터와 읽기 사이에 늘어난 파일도 거부한다.
fn bounded<'a>(file: &File, buf: &'a mut [u8]) -> io::Result<&'a [u8]> {
    let mut reader = file;
    let mut used = 0usize;
    let cap = buf.len();
    while used < cap {
        let dest = buf.get_mut(used..).ok_or_else(invalid)?;
        match reader.read(dest) {
            Ok(0) => return buf.get(..used).ok_or_else(invalid),
            Ok(n) => used = used.saturating_add(n),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(e) => return Err(e),
        }
    }
    Err(invalid())
}

fn number(bytes: &[u8], limit: usize) -> Option<u32> {
    if bytes.is_empty() || bytes.len() > limit || !bytes.iter().all(u8::is_ascii_digit) {
        return None;
    }
    core::str::from_utf8(bytes).ok()?.parse().ok()
}

fn numbers<const N: usize>(row: &[u8], digits: usize) -> Option<[u32; N]> {
    let mut cols = row.strip_suffix(b"\n")?.split(|&b| b == b' ');
    let mut out = [0; N];
    for value in &mut out {
        *value = number(cols.next()?, digits)?;
    }
    cols.next().is_none().then_some(out)
}

struct PrivateReply([u8; MAX_REPLY + 1]);
impl Drop for PrivateReply {
    fn drop(&mut self) {
        for byte in &mut self.0 {
            // 검증이 끝나면 스택에 있던 연결 정보도 제거한다.
            unsafe { core::ptr::write_volatile(byte, 0) };
        }
    }
}

struct Markers {
    owner: u32,
    mode: ReplyMode,
    gate: [u32; 5],
    theme: Option<File>,
    files: [File; 3],
}

impl Markers {
    // 첫 묶음의 FD를 유지해야 파일 제거·재생성 때 inode가 재사용되지 않는다.
    fn same(&self, other: &Self) -> io::Result<bool> {
        if self.owner != other.owner || self.gate != other.gate {
            return Ok(false);
        }
        match (&self.theme, &other.theme) {
            (Some(a), Some(b)) if identity(a)? == identity(b)? => (),
            (None, None) => (),
            _ => return Ok(false),
        }
        for (a, b) in self.files.iter().zip(&other.files) {
            if identity(a)? != identity(b)? {
                return Ok(false);
            }
        }
        Ok(true)
    }
}

pub struct ThemeFiles {
    files_dir: PathBuf,
    control: File,
}

impl ThemeFiles {
    pub fn open(files_dir: &Path, control_dir: &Path) -> io::Result<Self> {
        Ok(Self {
            files_dir: files_dir.to_path_buf(),
            control: directory(control_dir)?,
        })
    }

    fn markers(&self, now: u32, proc_root: &Path) -> io::Result<(Markers, File)> {
        let climate = regular(&child(&self.control, "cpclimate.on"))?;
        let theme = match regular(&child(&self.control, "cptheme.on")) {
            Ok(file) => Some(file),
            Err(e) if e.kind() == io::ErrorKind::NotFound => None,
            Err(e) => return Err(e),
        };
        let dir = directory(&self.files_dir)?;
        let ready = regular(&child(&dir, "danpung-theme.ready"))?;
        let gate_file = regular(&child(&dir, "danpung-theme.gate"))?;
        let mut pid = [0; 16];
        let pid = bounded(&ready, &mut pid)?;
        let pid = pid.strip_suffix(b"\n").unwrap_or(pid);
        if pid.starts_with(b"0") {
            return Err(invalid());
        }
        let owner = number(pid, 7).ok_or_else(invalid)?;
        let mut cmdline = regular(&proc_root.join(format!("{owner}/cmdline")))?;
        let process = b"com.daudio.app.dipo\0";
        let mut name = [0; b"com.daudio.app.dipo\0".len()];
        cmdline.read_exact(&mut name)?;
        if &name != process {
            return Err(invalid());
        }
        let mut row = [0; 64];
        let gate = numbers::<5>(bounded(&gate_file, &mut row)?, 7).ok_or_else(invalid)?;
        let mode = ReplyMode::from_gate(theme.is_some(), gate, now).ok_or_else(invalid)?;
        Ok((Markers { owner, mode, gate, theme, files: [climate, ready, gate_file] }, dir))
    }

    /// 0x4300 요청과 준비된 0x4301의 경계를 확인하고 승인된 프레임 길이만 반환한다.
    pub fn validate(&self, request_params: &[u8], monotonic_secs: u32) -> io::Result<usize> {
        self.check(request_params, monotonic_secs, Path::new("/proc"), || {})
    }

    fn check(
        &self,
        params: &[u8],
        now: u32,
        proc_root: &Path,
        after_read: impl FnOnce(),
    ) -> io::Result<usize> {
        if params.len() > MAX_REPLY || !fields(params, |_, _| true) {
            return Err(invalid());
        }
        let (before, dir) = self.markers(now, proc_root)?;
        let path = child(&dir, "danpung-theme.reply");
        let file = regular(&path)?;
        let length = {
            let mut buffer = PrivateReply([0; MAX_REPLY + 1]);
            let bytes = bounded(&file, &mut buffer.0)?;
            if !before.mode.accepts(bytes) {
                return Err(invalid());
            }
            bytes.len()
        };
        after_read();
        let (after, after_dir) = self.markers(now, proc_root)?;
        if !before.same(&after)? || identity(&dir)? != identity(&after_dir)?
            || identity(&regular(&path)?)? != identity(&file)?
        {
            return Err(invalid());
        }
        Ok(length)
    }

    /// 전송 성공은 링크가 실제 수락한 뒤에만 Sent로 전달한다. 검증 호출은 집계를 바꾸지 않는다.
    pub fn note(&self, outcome: RequestOutcome) -> io::Result<()> {
        let _climate = regular(&child(&self.control, "cpclimate.on"))?;
        let flag_path = child(&self.control, "cptheme.on");
        let flag = regular(&flag_path)?;
        flag.try_lock()?;
        let dir = directory(&self.files_dir)?;
        let dest = child(&dir, REQUEST);
        let (rx, tx) = match regular(&dest) {
            Ok(file) => {
                let mut buf = [0; 18];
                let prior = match bounded(&file, &mut buf) {
                    Ok(row) => numbers::<4>(row, 4),
                    Err(e) if e.kind() == io::ErrorKind::InvalidData => None,
                    Err(e) => return Err(e),
                };
                match prior {
                    Some([1, rx, tx, _]) => (rx, tx),
                    _ => (0, 0),
                }
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => (0, 0),
            Err(e) => return Err(e),
        };
        let rx = rx.saturating_add(1).min(9999);
        let tx = tx
            .saturating_add(u32::from(outcome == RequestOutcome::Sent))
            .min(9999);
        let row = format!("1 {rx} {tx} {}\n", outcome as u8);
        let id = TEMP_ID.fetch_add(1, Ordering::Relaxed);
        let tmp = child(
            &dir,
            format!(".{REQUEST}.{}.{id}.tmp", std::process::id()),
        );
        let mut out = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(NOFOLLOW)
            .open(&tmp)?;
        let result = (|| {
            out.write_all(row.as_bytes())?;
            if identity(&regular(&flag_path)?)? != identity(&flag)? {
                return Err(invalid());
            }
            fs::rename(&tmp, dest)
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
        }
        result
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        os::unix::fs::{symlink, PermissionsExt},
        vec::Vec,
    };

    struct Fixture(PathBuf, ThemeFiles);

    impl Fixture {
        fn new() -> io::Result<Self> {
            let base = loop {
                let id = TEMP_ID.fetch_add(1, Ordering::Relaxed);
                let base =
                    std::env::temp_dir().join(format!("dcp-iap2-{}-{id}", std::process::id()));
                match fs::create_dir(&base) {
                    Ok(()) => break base,
                    Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                    Err(e) => return Err(e),
                }
            };
            fs::create_dir(base.join("files"))?;
            fs::create_dir(base.join("control"))?;
            fs::create_dir_all(base.join("proc/2468"))?;
            fs::write(
                base.join("proc/2468/cmdline"),
                b"com.daudio.app.dipo\0ignored",
            )?;
            fs::write(base.join("files/danpung-theme.ready"), b"2468\n")?;
            fs::write(base.join("files/danpung-theme.gate"), b"1 1 0 350 7\n")?;
            fs::write(base.join("files/danpung-theme.reply"), frame())?;
            for flag in ["cpclimate.on", "cptheme.on"] {
                fs::write(base.join("control").join(flag), b"")?;
            }
            let files = ThemeFiles::open(&base.join("files"), &base.join("control"))?;
            Ok(Self(base, files))
        }

        fn verify(&self, params: &[u8], now: u32) -> io::Result<usize> {
            self.1.check(params, now, &self.0.join("proc"), || {})
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    // 검증에 쓰는 합성 TLV에는 네트워크 자격 증명이나 기기 식별자가 없다.
    fn frame() -> Vec<u8> {
        let mut bytes = Vec::from([0x40, 0x40, 0, 47, 0x43, 1]);
        for id in 1..=7 {
            if matches!(id, 1 | 7) {
                bytes.extend_from_slice(&[0, 8, 0, id, 0, 4, 0, 0]);
            } else if id == 6 {
                bytes.extend_from_slice(&[0, 9, 0, id, b'1', b'9', b'.', b'0', 0]);
            } else {
                bytes.extend_from_slice(&[0, 4, 0, id]);
            }
        }
        bytes
    }

    #[test]
    fn inclusive_gate_age_ready_owner_and_exact_two_level_lengths() -> io::Result<()> {
        let f = Fixture::new()?;
        assert_eq!(f.verify(&[0, 4, 0, 0], 350)?, 47);
        assert_eq!(f.verify(&[], 370)?, 47);
        assert!(f.verify(&[], 349).is_err());
        assert!(f.verify(&[], 371).is_err());
        assert!(f.verify(&[0, 3, 0, 7], 350).is_err());
        assert!(f.verify(&[0; 513], 350).is_err());
        for (index, byte) in [(0, 1), (3, 41), (5, 2), (7, 3), (11, 5), (17, 1), (39, 5)] {
            let mut data = frame();
            *data.get_mut(index).ok_or_else(invalid)? = byte;
            assert!(!ReplyMode::Ultra.accepts(&data));
        }
        let p = f.0.join("files/danpung-theme.reply");
        fs::write(&p, [0; 513])?;
        assert!(f.verify(&[], 350).is_err());
        fs::write(&p, frame())?;
        fs::write(
            f.0.join("proc/2468/cmdline"),
            b"com.daudio.app.dipo_suffix\0",
        )?;
        assert!(f.verify(&[], 350).is_err());
        Ok(())
    }

    #[test]
    fn assetless_s1_gate_is_never_admitted() -> io::Result<()> {
        let f = Fixture::new()?;
        let theme = f.0.join("control/cptheme.on");
        let gate = f.0.join("files/danpung-theme.gate");
        let reply = f.0.join("files/danpung-theme.reply");
        let mut standard = frame();
        standard.truncate(39);
        standard[3] = 39;
        // 0.9.7-r4: 무자산 S1(테마 표식 없음·버전 2 게이트·0x7e 프레임)은 어떤 시각에도 승인하지 않는다.
        fs::remove_file(&theme)?;
        assert!(f.verify(&[], 350).is_err());
        fs::write(&gate, b"2 1 0 350 7\n")?;
        assert!(f.verify(&[], 350).is_err());
        fs::write(&reply, &standard)?;
        for now in [350, 360, 370] {
            assert!(f.verify(&[], now).is_err());
        }
        // 테마 표식이 있어도 버전 2 게이트나 무자산 프레임은 S2로 빌려 쓰지 못한다.
        fs::write(&theme, b"")?;
        assert!(f.verify(&[], 350).is_err());
        fs::write(&gate, b"1 1 0 350 9\n")?;
        assert!(f.verify(&[], 350).is_err());
        Ok(())
    }

    #[test]
    fn refuses_atomic_replacement_of_each_marker_during_the_read() -> io::Result<()> {
        let f = Fixture::new()?;
        for name in [
            "danpung-theme.ready",
            "danpung-theme.gate",
            "danpung-theme.reply",
        ] {
            let original = f.0.join("files").join(name);
            let tmp = f.0.join("files/tmp");
            fs::copy(&original, &tmp)?;
            let result = f.1.check(&[], 355, &f.0.join("proc"), || {
                assert!(fs::rename(tmp, original).is_ok());
            });
            assert!(result.is_err());
        }
        let reply = f.0.join("files/danpung-theme.reply");
        let other = f.0.join("other");
        fs::rename(&reply, &other)?;
        symlink(&other, &reply)?;
        assert!(f.verify(&[], 350).is_err());
        Ok(())
    }

    #[test]
    fn counts_only_link_acceptance_and_preserves_symlink_target_and_flags() -> io::Result<()> {
        let f = Fixture::new()?;
        let req = f.0.join("files/danpung-theme.req");
        f.1.note(RequestOutcome::Reply)?;
        assert_eq!(fs::read(&req)?, b"1 1 0 3\n");
        f.1.note(RequestOutcome::Sent)?;
        assert_eq!(fs::read(&req)?, b"1 2 1 1\n");
        fs::write(&req, b"1 9999 9999 1\n")?;
        f.1.note(RequestOutcome::Sent)?;
        assert_eq!(fs::read(&req)?, b"1 9999 9999 1\n");
        assert_eq!(fs::metadata(&req)?.permissions().mode() & 0o777, 0o600);
        let unrelated = f.0.join("other");
        fs::write(&unrelated, b"keep")?;
        fs::remove_file(&req)?;
        symlink(&unrelated, &req)?;
        assert!(f.1.note(RequestOutcome::Sent).is_err());
        assert_eq!(fs::read(&unrelated)?, b"keep");
        fs::remove_file(&req)?;
        fs::remove_file(f.0.join("control/cptheme.on"))?;
        assert!(f.1.note(RequestOutcome::Reply).is_err());
        assert!(f.verify(&[], 350).is_err());
        assert!(!req.exists());
        Ok(())
    }
}
