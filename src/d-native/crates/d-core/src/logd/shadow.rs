// SPDX-License-Identifier: GPL-3.0-or-later
//! `DCore logd tee --shadow <basic|detail> --seg <DIR> [--shadow-dir <SDIR>]`.
//!
//! 표준 입력을 표준 출력으로 바이트 그대로 먼저 넘기고(fail-open), 같은 바이트를 자식 `DCore logd <kind>`에
//! 비차단으로 먹인다. 자식이 느리거나 죽어도 원문 통과는 멈추지 않는다. 끝나면 그림자 산출물의 줄 수·바이트·
//! FNV-1a 64 요약만 `shadow.summary`에 남기고 산출물 자체는 지운다(개인정보 사본을 두 벌 남기지 않는다).

use super::shared::root;
use std::{
    fs,
    collections::BTreeSet,
    io::{self, Write},
    os::unix::io::AsRawFd,
    path::{Path, PathBuf},
    process::{Command, Stdio},
};

extern "C" {
    fn close(fd: i32) -> i32;
    fn read(fd: i32, buf: *mut u8, n: usize) -> isize;
    fn write(fd: i32, buf: *const u8, n: usize) -> isize;
    fn fcntl(fd: i32, cmd: i32, ...) -> i32;
}

const EINTR: i32 = 4;
const EAGAIN: i32 = 11;

fn errno() -> i32 {
    std::io::Error::last_os_error().raw_os_error().unwrap_or(0)
}

/// fd에 전부 쓴다(차단). 실패하면 false.
fn write_all(fd: i32, mut b: &[u8]) -> bool {
    while !b.is_empty() {
        let n = unsafe { write(fd, b.as_ptr(), b.len()) };
        if n < 0 {
            if errno() == EINTR {
                continue;
            }
            return false;
        }
        b = b.get(n as usize..).unwrap_or_default();
    }
    true
}

struct Fnv(u64);

impl Fnv {
    fn new() -> Self {
        Fnv(0xcbf2_9ce4_8422_2325)
    }
    fn eat(&mut self, b: &[u8]) {
        for &c in b {
            self.0 = (self.0 ^ u64::from(c)).wrapping_mul(0x0000_0100_0000_01b3);
        }
    }
}

/// 기본·상세 필터가 세그먼트에 남기는 로그의 각 줄을 같은 위치의 오라클 줄과 비교한다.
fn log_names(dir: &Path, kind: &str) -> io::Result<BTreeSet<String>> {
    let stems: &[&str] = if kind == "basic" {
        &["events.txt", "events-first.txt", "navlog.txt"]
    } else {
        &["detail.txt", "sessions.txt"]
    };
    let mut names = BTreeSet::new();
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let name = entry.file_name();
        let name = name.to_string_lossy();
        if stems.iter().any(|s| name == *s || name.strip_prefix(s)
            .and_then(|rest| rest.strip_prefix('.')).is_some_and(|n| n.parse::<u8>().is_ok())) {
            if !entry.file_type()?.is_file() {
                return Err(io::Error::other("shadow log type"));
            }
            names.insert(name.into_owned());
        }
    }
    Ok(names)
}

fn log_hashes(dir: &Path, name: &str) -> io::Result<Vec<u64>> {
    let data = match fs::read(dir.join(name)) {
        Ok(data) => data,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(error) => return Err(error),
    };
    Ok(data.split_inclusive(|&c| c == b'\n').map(|line| {
        let mut hash = Fnv::new();
        hash.eat(line);
        hash.0
    }).collect())
}

fn compare(seg: &Path, work: &Path, kind: &str) -> io::Result<u64> {
    let mut names = log_names(seg, kind)?;
    names.extend(log_names(work, kind)?);
    let mut mismatches = 0;
    for name in names {
        let oracle = log_hashes(seg, &name)?;
        let shadow = log_hashes(work, &name)?;
        mismatches += oracle.len().abs_diff(shadow.len()) as u64
            + oracle.iter().zip(&shadow).filter(|(a, b)| a != b).count() as u64;
    }
    Ok(mismatches)
}

fn prune_work(dir: &Path) {
    let own_pid = std::process::id();
    let Ok(entries) = fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(pid) = name.to_str().and_then(|n| n.strip_prefix("work-")) else { continue };
        if !entry.file_type().is_ok_and(|t| t.is_dir()) || pid.is_empty()
            || pid.starts_with('0') || !pid.bytes().all(|b| b.is_ascii_digit()) {
            continue;
        }
        // 현재 PID의 기존 디렉터리는 이전 부팅/이전 프로세스가 남긴 사본이다.
        if pid.parse::<u32>() == Ok(own_pid) || matches!(Path::new("/proc").join(pid).try_exists(), Ok(false)) {
            let _ = fs::remove_dir_all(entry.path());
        }
    }
}

pub(crate) fn run(args: &[String]) -> i32 {
    let mut kind = None;
    let mut seg = None;
    let mut sdir: Option<PathBuf> = None;
    let mut ok = true;
    let mut it = args.iter();
    while let Some(flag) = it.next() {
        match (flag.as_str(), it.next()) {
            ("--shadow", Some(k)) if k == "basic" || k == "detail" => kind = Some(k.clone()),
            ("--seg", Some(d)) => seg = Some(PathBuf::from(d)),
            ("--shadow-dir", Some(d)) => sdir = Some(PathBuf::from(d)),
            _ => ok = false,
        }
    }
    let (Some(kind), Some(seg), true) = (kind, seg, ok) else {
        // 문법이 틀려도 원문 파이프는 보존한다.
        pass_only();
        return 64;
    };
    unsafe {
        super::umask(0o077);
    }
    let base = seg.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let sdir = sdir.unwrap_or_else(|| root("/data/nemesis/danpung-log/shadow").join(format!("{kind}-{base}")));
    let isolated = (|| {
        fs::create_dir_all(&sdir).ok()?;
        let shadow = fs::canonicalize(&sdir).ok()?;
        let primary = fs::canonicalize(&seg).ok()?;
        if shadow.starts_with(&primary) || primary.starts_with(&shadow) {
            return None;
        }
        prune_work(&shadow);
        let work = shadow.join(format!("work-{}", std::process::id()));
        fs::create_dir(&work).ok()?;
        Some(work)
    })();
    let Some(work) = isolated else {
        pass_only();
        return 0;
    };
    let child = std::env::current_exe().ok().and_then(|exe| {
        Command::new(exe)
            .arg("logd").arg(&kind).arg(&work)
            .env("DANPUNG_LOGD_SHADOW", "1")
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn().ok()
    });
    let mut child = child;
    let mut sink = child.as_mut().and_then(|c| c.stdin.take());
    if let Some(s) = &sink {
        unsafe {
            let fd = s.as_raw_fd();
            let fl = fcntl(fd, 3);
            fcntl(fd, 4, fl | 0o4000);
        }
    }
    let (mut lines, mut bytes, mut h, mut overflow, mut last) = (0u64, 0u64, Fnv::new(), 0u8, b'\n');
    let mut buf = [0u8; 16384];
    loop {
        let n = unsafe { read(0, buf.as_mut_ptr(), buf.len()) };
        if n < 0 && errno() == EINTR {
            continue;
        }
        if n <= 0 {
            break;
        }
        let chunk = buf.get(..n as usize).unwrap_or_default();
        if !write_all(1, chunk) {
            break;
        }
        bytes += chunk.len() as u64;
        lines += chunk.iter().filter(|&&c| c == b'\n').count() as u64;
        last = chunk.last().copied().unwrap_or(last);
        h.eat(chunk);
        if let Some(s) = &sink {
            let fd = s.as_raw_fd();
            let mut rest = chunk;
            while !rest.is_empty() {
                let w = unsafe { write(fd, rest.as_ptr(), rest.len()) };
                if w < 0 && errno() == EINTR {
                    continue;
                }
                if w <= 0 {
                    // 그림자가 밀리거나 죽었다: 원문 통과를 위해 그림자만 포기한다.
                    overflow = if w < 0 && errno() == EAGAIN { 1 } else { 2 };
                    break;
                }
                rest = rest.get(w as usize..).unwrap_or_default();
            }
            if overflow != 0 {
                sink = None;
            }
        }
    }
    if last != b'\n' {
        lines += 1;
    }
    // stdout을 닫아 하류 셸이 EOF·done을 처리할 수 있게 한다.
    unsafe { close(1) };
    drop(sink);
    let rc = child.as_mut().and_then(|c| c.wait().ok()).and_then(|s| s.code()).unwrap_or(-1);
    let done = if kind == "basic" { "filter.done" } else { "detail.done" };
    let mut comparison = None;
    if rc == 0 && overflow == 0 {
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(15);
        let stats = if kind == "basic" { "filter.stats" } else { "detail.stats" };
        while seg.join(stats).is_file() && !seg.join(done).is_file() && std::time::Instant::now() < deadline {
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
        if seg.join(done).is_file() && work.join(done).is_file() {
            comparison = compare(&seg, &work, &kind).ok();
        }
    }
    let mismatches = comparison.map_or_else(|| "unknown".to_string(), |n| n.to_string());
    let out = format!("version=2\nkind={kind}\ninput_lines={lines}\ninput_bytes={bytes}\ninput_fnv64={:016x}\nshadow_rc={rc}\nshadow_overflow={overflow}\nline_hash_mismatches={mismatches}\n", h.0);
    let tmp = work.join("summary");
    if fs::File::create(&tmp).and_then(|mut f| f.write_all(out.as_bytes())).is_ok() {
        let _ = fs::rename(&tmp, sdir.join("shadow.summary"));
    }
    let _ = fs::remove_dir_all(work);
    0
}

fn pass_only() {
    let mut buf = [0u8; 16384];
    loop {
        let n = unsafe { read(0, buf.as_mut_ptr(), buf.len()) };
        if n < 0 && errno() == EINTR {
            continue;
        }
        if n <= 0 || !write_all(1, buf.get(..n as usize).unwrap_or_default()) {
            return;
        }
    }
}
