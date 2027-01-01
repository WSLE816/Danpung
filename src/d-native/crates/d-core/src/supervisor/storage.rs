// SPDX-License-Identifier: GPL-3.0-or-later
use super::{atomic, read, regular, remove_file, Runtime};
use crate::ctl::up_raw;
use std::{
    fs, io,
    os::unix::fs::DirBuilderExt,
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    process::{Command, Stdio},
};

pub(super) fn seal_faults(rt: &Runtime, segment: &str) -> io::Result<()> {
    let source = rt.root.join("faults");
    match fs::symlink_metadata(&source) {
        Ok(m) if m.is_dir() => (),
        Ok(_) => return Err(io::ErrorKind::InvalidData.into()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e),
    }
    if fs::read_dir(&source)?.next().transpose()?.is_none() {
        return Ok(());
    }
    let number = segment.strip_prefix('s').ok_or(io::ErrorKind::InvalidData)?;
    let spool = rt.root.join("spool");
    if !fs::symlink_metadata(&spool)?.is_dir() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let closed = spool.join(format!("c{number}-9999"));
    // The collect job holds the lifecycle lock and its spool pin.
    if !matches!(fs::symlink_metadata(&closed), Err(e) if e.kind() == io::ErrorKind::NotFound) {
        return Err(io::ErrorKind::AlreadyExists.into());
    }
    fs::rename(&source, closed)?;
    fs::DirBuilder::new().mode(0o700).create(source)
}

fn dirs(dir: &Path) -> Vec<PathBuf> {
    if dir.is_symlink() {
        return Vec::new();
    }
    let mut entries: Vec<_> = fs::read_dir(dir)
        .into_iter()
        .flatten()
        .flatten()
        .filter(|e| e.file_type().is_ok_and(|t| t.is_dir()))
        .map(|e| e.path())
        .collect();
    entries.sort_unstable();
    entries
}
fn segments(rt: &Runtime) -> Vec<PathBuf> {
    dirs(&rt.root.join("seg"))
        .into_iter()
        .filter(|dir| {
            dir.file_name()
                .and_then(|s| s.to_str())
                .and_then(|s| s.strip_prefix('s'))
                .is_some_and(|s| s.len() == 6 && s.bytes().all(|c| c.is_ascii_digit()))
        })
        .collect()
}
fn kib(dir: &Path) -> io::Result<(u64, u64)> {
    let (mut total, mut data) = (0, 0);
    for entry in fs::read_dir(dir)? {
        let e = entry?;
        if !e.file_type()?.is_file() {
            continue;
        }
        let n = e.metadata()?.len() / 1024 + 1;
        total += n;
        if ["events.txt", "navlog.txt", "detail.txt"]
            .iter()
            .any(|name| e.file_name().to_string_lossy().starts_with(name))
        {
            data += n;
        }
    }
    Ok((total, data))
}
pub(super) fn close_size(dir: &Path) -> io::Result<()> {
    let (n, data) = kib(dir)?;
    atomic(&dir.join("seg.kib"), format!("{n} {data}\n").as_bytes())
}
fn has_data(dir: &Path, stem: &str) -> bool {
    fs::read_dir(dir).into_iter().flatten().flatten().any(|e| {
        e.file_name().to_string_lossy().starts_with(stem)
            && e.file_type().is_ok_and(|t| t.is_file())
            && e.metadata().is_ok_and(|m| m.len() > 0)
    })
}
fn empty(dir: &Path) -> bool {
    !(dir.join("fault.context").exists()
        || read(&dir.join("seg.meta"))
            .lines()
            .any(|s| s == "ring_gap=1")
        || read(&dir.join("pcm.stats"))
            .split_ascii_whitespace()
            .any(|kv| {
                kv.split_once('=').is_some_and(|(k, v)| {
                    matches!(k, "active_samples" | "late_samples" | "run_delay_valid_us")
                        && v.parse::<u64>().unwrap_or(0) > 0
                })
            })
        || [
            "sessions.txt",
            "navlog.txt",
            "events.txt",
            "audio.txt",
            "cluster.txt",
            "detail.txt",
        ]
        .iter()
        .any(|s| has_data(dir, s))
        || crate::ctl::segment_has_raw(dir))
}
fn shadow_owned(pid: &str) -> bool {
    let proc = Path::new("/proc").join(pid);
    if !proc.is_dir() {
        return false;
    }
    match fs::read_to_string(proc.join("comm")) {
        Ok(s) if s.trim_end() != "DLogd" => return false,
        Err(_) => return true,
        _ => (),
    }
    let Ok(cmd) = fs::read(proc.join("cmdline")) else {
        return true;
    };
    let args: Vec<_> = cmd.split(|&b| b == 0).filter(|s| !s.is_empty()).collect();
    args.windows(2)
        .any(|w| w == [b"tee".as_slice(), b"--shadow"])
        && args.iter().take(3).any(|a| {
            a.rsplit(|&b| b == b'/')
                .next()
                .is_some_and(|n| matches!(n, b"DLogd" | b"logd"))
        })
}
fn prune_shadow(rt: &Runtime) -> io::Result<()> {
    let base = rt.root.join("shadow");
    let parents = dirs(&base);
    for dir in std::iter::once(&base).chain(parents.iter()) {
        for work in dirs(dir) {
            let Some(pid) = work
                .file_name()
                .and_then(|s| s.to_str())
                .and_then(|s| s.strip_prefix("work-"))
            else {
                continue;
            };
            if !pid.is_empty()
                && !pid.starts_with('0')
                && pid.bytes().all(|b| b.is_ascii_digit())
                && !shadow_owned(pid)
            {
                fs::remove_dir_all(work)?;
            }
        }
    }
    Ok(())
}
pub(super) fn prune(rt: &Runtime, active: &Path) -> io::Result<()> {
    let pin = fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .mode(0o600)
        .custom_flags(crate::ctl::NOFOLLOW | 0x800)
        .open(rt.run.join("collect.pin"))?;
    if !pin.metadata()?.is_file() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    if let Err(error) = pin.try_lock().map_err(io::Error::from) {
        return if error.kind() == io::ErrorKind::WouldBlock { Ok(()) } else { Err(error) };
    }
    if rt.collecting() {
        return Ok(());
    }
    prune_shadow(rt)?;
    let mut total = 1088;
    for spool in dirs(&rt.root.join("spool")) {
        if has_data(&spool, "fault-") {
            total += 1088;
        }
    }
    let mut rows = Vec::new();
    for dir in segments(rt) {
        if dir != active && empty(&dir) {
            fs::remove_dir_all(dir)?;
            continue;
        }
        let (size, data) = kib(&dir)?;
        total += size;
        if dir != active {
            rows.push((dir, size, data));
        }
    }
    let mut count = rows.len() + usize::from(!active.as_os_str().is_empty());
    if total <= 65536 && count <= 200 {
        return Ok(());
    }
    let mut lost = [0u64; 3];
    for (slot, v) in lost
        .iter_mut()
        .zip(read(&rt.root.join("lost")).split_whitespace())
    {
        *slot = v.parse().unwrap_or(0);
    }
    for pass in ["sparse", "detail", "oldest"] {
        for (dir, size, data) in &mut rows {
            if total <= 65536 && count <= 200 {
                break;
            }
            if *size == 0 {
                continue;
            }
            if pass == "sparse"
                && (*data > 8
                    || dir.join("fault.context").exists()
                    || has_data(dir, "sessions.txt"))
            {
                continue;
            }
            let name = dir.file_name().ok_or(io::ErrorKind::InvalidData)?.to_string_lossy();
            let before = *size;
            if pass == "detail" {
                if !has_data(dir, "detail.txt") {
                    continue;
                }
                for i in 0..8 {
                    remove_file(&dir.join(if i == 0 {
                        "detail.txt".into()
                    } else {
                        format!("detail.txt.{i}")
                    }))?;
                }
                close_size(dir)?;
                *size = kib(dir)?.0;
            } else {
                fs::remove_dir_all(&*dir)?;
                *size = 0;
                count -= 1;
                lost[0] += 1;
                if pass == "sparse" {
                    lost[2] += 1;
                }
            }
            let freed = before.saturating_sub(*size);
            lost[1] += freed;
            total = total.saturating_sub(freed);
            mark(
                rt,
                "evict",
                &format!("seg={name} kib={freed} pass={pass}"),
            )?;
            atomic(
                &rt.root.join("lost"),
                format!("{} {} {}\n", lost[0], lost[1], lost[2]).as_bytes(),
            )?;
        }
    }
    Ok(())
}
// Android toolbox and /proc publish non-negative, plain decimal fields.
// Accumulate fractional digits from the right, dropping only fractions
// smaller than one output unit. This avoids binary rounding at boundaries.
pub(super) fn scaled(text: &str, units: u32) -> Option<u64> {
    let text = text.strip_prefix('+').unwrap_or(text);
    let (whole, decimal) = text.split_once('.').unwrap_or((text, ""));
    if whole.is_empty() && decimal.is_empty() {
        return None;
    }
    let mut frac = 0u64;
    let units = u64::from(units);
    for d in decimal.bytes().rev() {
        if !d.is_ascii_digit() {
            return None;
        }
        frac = (frac + u64::from(d - b'0') * units) / 10;
    }
    let whole = if whole.is_empty() {
        0
    } else {
        if !whole.as_bytes().first()?.is_ascii_digit() {
            return None;
        }
        whole.parse::<u64>().ok()?
    };
    whole.checked_mul(units)?.checked_add(frac)
}

pub(crate) fn free_mib() -> i64 {
    let Ok(out) = Command::new(crate::path("/system/bin/df"))
        .arg("/data")
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
    else {
        return -1;
    };
    available_mib(&out.stdout)
}

// Share the same units and strict suffixes with the update and USB gates.
pub(crate) fn available_mib(raw: &[u8]) -> i64 {
    for row in String::from_utf8_lossy(raw).lines() {
        let mut fields = row.split_whitespace();
        let value = match fields.next() {
            Some("/data") => fields.nth(2),
            Some("/data:") => {
                let mut preceding = None;
                let mut found = None;
                for field in fields {
                    if field.starts_with("available") {
                        found = preceding;
                        break;
                    }
                    preceding = Some(field);
                }
                found
            }
            _ => continue,
        };
        let Some((suffix, digits)) = value.and_then(|v| v.as_bytes().split_last()) else {
            return -1;
        };
        let Ok(digits) = std::str::from_utf8(digits) else {
            return -1;
        };
        let result = match suffix.to_ascii_lowercase() {
            b'k' => scaled(digits, 1).map(|n| n / 1024),
            b'm' => scaled(digits, 1),
            b'g' => scaled(digits, 1024),
            b't' => scaled(digits, 1_048_576),
            _ => None,
        };
        return result.and_then(|n| i64::try_from(n).ok()).unwrap_or(-1);
    }
    -1
}

pub(super) fn mark(rt: &Runtime, kind: &str, rest: &str) -> io::Result<()> {
    let file = rt.root.join("marks.txt");
    let input = read(&file);
    let rows: Vec<_> = input.lines().collect();
    let start = if rows.len() >= 256 {
        rows.len() - 128
    } else {
        0
    };
    let mut out = String::new();
    for row in &rows[start..] {
        out.push_str(row);
        out.push('\n');
    }
    out += &format!(
        "kind={kind} up={} wall={} {rest}\n",
        up_raw(),
        rt.now().replace(' ', "_")
    );
    atomic(&file, out.as_bytes())
}
fn before(a: &str, b: &str) -> bool {
    match (a.get(..5), b.get(..5)) {
        (Some("12-30" | "12-31"), Some("01-01" | "01-02")) => true,
        (Some("01-01" | "01-02"), Some("12-30" | "12-31")) => false,
        _ => a < b,
    }
}
fn valid_stamp(row: &str) -> bool {
    crate::logd::valid_stamp(row.as_bytes())
}
pub(super) fn resume_latest(rt: &Runtime) -> io::Result<()> {
    let Some(dir) = segments(rt).pop() else {
        return Ok(());
    };
    record(rt, &dir)
}
pub(super) fn record(rt: &Runtime, dir: &Path) -> io::Result<()> {
    if !read(&dir.join("seg.meta"))
        .lines()
        .any(|s| s.strip_prefix("boot_id=") == Some(&rt.boot))
    {
        return Ok(());
    }
    let mut latest = String::new();
    let mut n = 0u32;
    for row in read(&dir.join("filter.stats")).lines() {
        if let Some(stamp) = row.strip_prefix("last_stamp=").filter(|s| valid_stamp(s)) {
            latest = stamp.into();
        }
        if let Some(count) = row.strip_prefix("last_stamp_lines=") {
            n = count.parse().unwrap_or(0);
        }
    }
    let clean = read(&dir.join("filter.done")).trim() == "ok";
    if !clean {
        let (mut stamp, mut count) = (String::new(), 0u32);
        let mut mirrored = [0u32; 2];
        for (index, name) in ["events.txt", "navlog.txt"].iter().enumerate() {
            for row in read(&dir.join(name)).lines() {
                let Some(s) = row.get(..18).filter(|s| valid_stamp(s)) else {
                    continue;
                };
                if before(&stamp, s) {
                    stamp = s.into();
                    count = 0;
                    mirrored = [0; 2];
                }
                if s == stamp {
                    if row
                        .split_once(": ")
                        .is_some_and(|(_, body)| crate::logd::mirrored_diagnostic(body.as_bytes()))
                    {
                        let slot = mirrored.get_mut(index).ok_or(io::ErrorKind::InvalidData)?;
                        *slot = slot.saturating_add(1);
                    } else {
                        count += 1;
                    }
                }
            }
        }
        count += *mirrored.iter().max().unwrap_or(&0);
        if before(&latest, &stamp) {
            latest = stamp;
            n = count;
        } else if latest == stamp {
            n = n.max(count);
        }
    }
    if !latest.is_empty() {
        atomic(
            &rt.run.join("last.stamp"),
            format!("{} {latest}|{n}\n", rt.boot).as_bytes(),
        )?;
    }
    let active = read(&rt.run.join("detail.active"));
    let prefix = format!(
        "{} {} ",
        rt.boot,
        dir.file_name().ok_or(io::ErrorKind::InvalidData)?.to_string_lossy()
    );
    if let Some(floor) = active.trim_end().strip_prefix(&prefix) {
        let mut stamp = floor.to_owned();
        for row in read(&dir.join("detail.stats")).lines() {
            if let Some((k, v)) = row.split_once('=') {
                if matches!(k, "last_stamp" | "processed_stamp")
                    && valid_stamp(v)
                    && before(stamp.trim_end_matches("|0"), v)
                {
                    stamp = v.into();
                }
            }
        }
        if !clean {
            for row in read(&dir.join("detail.txt"))
                .lines()
                .filter_map(|r| r.get(..18))
                .filter(|r| valid_stamp(r))
            {
                if before(stamp.trim_end_matches("|0"), row) {
                    stamp = row.into();
                }
            }
        }
        if valid_stamp(stamp.trim_end_matches("|0")) {
            atomic(
                &rt.run.join("last.detail.stamp"),
                format!("{} {stamp}\n", rt.boot).as_bytes(),
            )?;
        }
    }
    Ok(())
}

pub(super) fn ring_gap(rt: &Runtime) -> io::Result<bool> {
    let file = rt.run.join("stop.wall");
    if !regular(&file) {
        return Ok(false);
    }
    let prev = read(&file);
    remove_file(&file)?;
    let Some((boot, wall)) = prev.trim_end().split_once(' ') else {
        return Ok(false);
    };
    let old = format!("{wall}.999");
    if boot != rt.boot || !valid_stamp(&old) || before(&rt.now(), &old[..14]) {
        return Ok(false);
    }
    // A file/FIFO replay has exactly one reader. On the unit the kernel gives
    // each opener an independent cursor.
    if std::env::var_os("DANPUNG_DEV_LOG_DIR").is_some() {
        return Ok(false);
    }
    for ring in ["main", "system"] {
        let mut child = super::sample::query(
            "/system/bin/logcat",
            &["-d", "-v", "threadtime", "-b", ring],
            &super::STOP,
            8192,
        );
        if child
            .lines()
            .take(4)
            .filter_map(|s| s.get(..18))
            .filter(|s| valid_stamp(s))
            .any(|s| before(&old, s))
        {
            return Ok(true);
        }
        child.clear();
    }
    Ok(false)
}

#[cfg(test)]
mod quantities {
    use super::*;
    #[test]
    fn exact_fractional_units_and_both_toolbox_formats() {
        for (value, want) in [
            ("100M", 100),
            ("1.5G", 1536),
            ("1.25g", 1280),
            ("0.125G", 128),
            ("1.999999G", 2047),
            ("2.0T", 2097152),
            ("0.0001t", 104),
            ("0.0T", 0),
            ("1023.99K", 0),
            ("1024.25k", 1),
            ("1.002M", 1),
            (".5g", 512),
            ("1xM", -1),
            ("-1G", -1),
            ("NaNG", -1),
            ("InfG", -1),
            ("1..2G", -1),
            ("0x1G", -1),
            ("18446744073709551616T", -1),
            ("123", -1),
            ("0.T", 0),
        ] {
            for sample in [
                format!("Filesystem\n/data 32G 30G {value} 4096"),
                format!("/data: 117M total, 1M used, {value} available (block size 4096)"),
            ] {
                assert_eq!(available_mib(sample.as_bytes()), want, "{sample}");
            }
        }
        assert_eq!(available_mib(b"/data: 32M total"), -1);
        assert_eq!(available_mib(b"/database 0M 0M 50G"), -1);
        assert_eq!(scaled("1.001", 1000), Some(1001));
        assert_eq!(scaled("12.00999999999999999", 1000), Some(12009));
        assert_eq!(scaled("4.39", 10), Some(43));
        for n in 0..10000 {
            assert_eq!(scaled(&format!("0.{n:04}"), 1024), Some(n * 1024 / 10000));
        }
    }
}
