// SPDX-License-Identifier: GPL-3.0-or-later
use crate::{
    incident::{Cause, Recorder},
    sys::{logger, tz::Zone},
};
use std::fs::{self, DirBuilder, File, OpenOptions};
use std::io::{self, BufRead, Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::Arc;

extern "C" {
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
    fn _exit(code: i32) -> !;
}
extern "C" fn terminate(_: i32) {
    // SAFETY: async-signal-safe exit without Rust destructors.
    unsafe { _exit(0) }
}

type Component = &'static str;
fn native_app(app: &str) -> Option<Component> {
    Some(match app {
        "com.daudio.app.dipo" => "carplay",
        "com.tcc.iap2server" => "iap2",
        "com.google.android.projection.sink" => "aa",
        "com.android.bluetooth" => "bt",
        _ => return None,
    })
}

pub(crate) fn incident_app(app: &str) -> Option<Component> {
    match app {
        "com.daudio.app.phoneprojection" => Some("phoneprojection"),
        "com.mnsoft.navi" => Some("navigation"),
        "kr.danpung.manager" => Some("manager"),
        "com.android.btsettings" => Some("btsettings"),
        _ => native_app(app),
    }
}

fn jni_owner(message: &str) -> Option<Component> {
    const OWNERS: &[(&str, &str, bool)] = &[
        ("com.daudio.app.dipo.", "carplay", true),
        ("Lcom/daudio/app/dipo/", "carplay", false),
        ("com.google.android.projection.", "aa", true),
        ("Lcom/google/android/projection/", "aa", false),
        ("com.android.bluetooth.", "bt", true),
        ("Lcom/android/bluetooth/", "bt", false),
        ("com.tcc.iap2.", "iap2", true),
        ("Lcom/tcc/iap2/", "iap2", false),
        ("com.tcc.iap2server.Iap2Service.", "iap2", true),
        ("com/tcc/iap2server/Iap2Service.", "iap2", true),
        ("Lcom/tcc/iap2server/Iap2Service;", "iap2", false),
    ];
    for &(owner, component, method) in OWNERS {
        for (start, _) in message.match_indices(owner) {
            let b = message.as_bytes();
            if b.get(start.wrapping_sub(1))
                .is_some_and(|prev| prev.is_ascii_alphanumeric() || b"_./$".contains(prev))
            {
                continue;
            }
            if !method
                || b.get(start + owner.len())
                    .is_some_and(|c| c.is_ascii_alphabetic() || *c == b'_')
            {
                return Some(component);
            }
        }
    }
    None
}

struct Row<'a> {
    day: &'a str,
    clock: &'a str,
    pid: &'a str,
    tid: &'a str,
    level: u8,
    tag: &'a str,
    msg: &'a str,
}

fn split_field<'a>(line: &mut &'a str) -> Option<&'a str> {
    *line = line.trim_start_matches([' ', '\t']);
    let end = line.find([' ', '\t']).unwrap_or(line.len());
    let (word, rest) = line.split_at(end);
    *line = rest;
    if word.is_empty() {
        None
    } else {
        Some(word)
    }
}

fn threadtime(mut line: &str) -> Option<Row<'_>> {
    let day = split_field(&mut line)?;
    let clock = split_field(&mut line)?;
    fn shape(text: &str, pattern: &[u8]) -> bool {
        text.len() == pattern.len()
            && text.bytes().zip(pattern).all(|(b, &p)| {
                if p == b'0' {
                    b.is_ascii_digit()
                } else {
                    b == p
                }
            })
    }
    if !shape(day, b"00-00") || !shape(clock, b"00:00:00.000") {
        return None;
    }
    let pid = split_field(&mut line)?;
    let tid = split_field(&mut line)?;
    let priority = split_field(&mut line)?;
    let tag = split_field(&mut line)?.trim_end_matches(':');
    let msg = line.trim().strip_prefix(": ").unwrap_or(line.trim());
    let level = b"VDIWEFS"
        .iter()
        .position(|&b| priority.as_bytes() == [b])?
        + 2;
    Some(Row {
        level: level as u8,
        day,
        clock,
        pid,
        tid,
        tag,
        msg,
    })
}

pub(crate) fn text_route(row: &[u8]) -> Option<(crate::logd::Route, &[u8], &[u8])> {
    let r = threadtime(std::str::from_utf8(row).ok()?)?;
    let tag = r.tag.as_bytes();
    let msg = r.msg.as_bytes();
    Some((crate::logd::Route::lookup(tag, r.level).line(tag, msg), tag, msg))
}

fn eligible(tag: &str, priority: u8) -> bool {
    priority
        >= match tag {
            "AndroidRuntime" => 6,
            "linker" | "dalvikvm" | "DanpungNative" => 5,
            "DanpungNativeEpoch" | "EV6AAC" => 4,
            _ => return false,
        }
}

#[derive(Clone, Copy, Default)]
enum Owner {
    #[default]
    Pending,
    Unknown,
    Known(Component),
    AppOnly(Component),
}
#[derive(Default)]
struct Crash {
    pid: String,
    tid: String,
    day: String,
    ms: u32,
    owner: Owner,
}
#[derive(Default)]
struct Crashes {
    slots: [Crash; 8],
    next: usize,
}

impl Crashes {
    fn track(&mut self, r: &Row) -> Option<Owner> {
        if ![r.pid, r.tid]
            .iter()
            .all(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()))
        {
            return None;
        }
        let part = |start, end| r.clock.get(start..end)?.parse::<u32>().ok();
        let ms = part(0, 2)? * 3_600_000 + part(3, 5)? * 60_000 + part(6, 8)? * 1000 + part(9, 12)?;
        let existing = self.slots.iter().position(|c| c.pid == r.pid);
        if r.msg.starts_with("FATAL EXCEPTION: ") {
            let i = existing.unwrap_or_else(|| {
                let slot = self.next;
                self.next = (slot + 1) % self.slots.len();
                slot
            });
            *self.slots.get_mut(i)? = Crash {
                pid: r.pid.into(),
                tid: r.tid.into(),
                day: r.day.into(),
                ms,
                owner: Owner::Pending,
            };
            return None;
        }
        let crash = self.slots.get_mut(existing?)?;
        if crash.day != r.day || ms < crash.ms || ms - crash.ms > 2000 {
            crash.pid.clear();
        } else if let Some(process) = r.msg.strip_prefix("Process: ") {
            let app = process
                .split_once(", PID: ")
                .and_then(|(app, pid)| (pid == r.pid).then_some(app))
                .map(|name| match native_app(name) {
                    Some(component) => Owner::Known(component),
                    // Additional app diagnostics must not introduce native fuses.
                    None => incident_app(name).map_or(Owner::Unknown, Owner::AppOnly),
                });
            crash.owner = if matches!(crash.owner, Owner::Pending) && crash.tid == r.tid {
                app.unwrap_or(Owner::Unknown)
            } else {
                Owner::Unknown
            };
        } else if r.msg.starts_with("FATAL EXCEPTION") {
            crash.owner = Owner::Unknown;
        } else if crash.tid == r.tid {
            if r.msg.split_once('.').is_some_and(|(_, tail)| {
                tail.contains("Exception:")
                    || tail.contains("Error:")
                    || tail.ends_with("Exception")
                    || tail.ends_with("Error")
            }) || r.msg.starts_with("Caused by: ")
                || r.msg.starts_with("Suppressed: ")
            {
                return Some(crash.owner);
            }
            if !r.msg.starts_with("at ") && !r.msg.starts_with("... ") {
                crash.pid.clear();
            }
        }
        None
    }
}

fn classify(r: &Row, owner: Option<Owner>) -> Option<(Component, &'static str)> {
    let has = |terms: &[&str]| terms.iter().any(|s| r.msg.contains(s));
    let reason = if has(&[
        "UnsatisfiedLinkError",
        "Native method not found",
        "No implementation found for native",
    ]) {
        "jni"
    } else if has(&[
        "cannot locate symbol",
        "undefined symbol",
        "missing symbols",
    ]) {
        "symbol"
    } else if has(&[
        "could not load library",
        "dlopen failed",
        "libopus.so not found",
        "FDK providers unavailable",
    ]) {
        "load"
    } else if has(&[
        "iap2 journal unavailable",
        "iap2 previous handoff unresolved",
    ]) {
        "journal"
    } else {
        return None;
    };
    let component = if r.tag == "DanpungNative" {
        "iap2"
    } else if r.tag == "EV6AAC" {
        "codec"
    } else if has(&["libCarPlay", "CarPlayAndroid", "libev6aac.so"]) {
        "carplay"
    } else if has(&["libiap2", "libIap2Acc"]) {
        "iap2"
    } else if r.msg.contains("libautoreceiver_infobank") {
        "aa"
    } else if r.msg.contains("libbluetooth_jni") {
        "bt"
    } else if let Some(owner) = (reason == "jni").then(|| jni_owner(r.msg)).flatten() {
        owner
    } else if let Some(owner) = owner {
        match owner {
            Owner::Known(component) => component,
            _ => return None,
        }
    } else {
        if !r.pid.bytes().all(|c| c.is_ascii_digit()) {
            return None;
        }
        process_owner(r.pid.parse().ok()?)?
    };
    Some((component, reason))
}

fn regular(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_file() => Ok(true),
        Ok(_) => Err(io::ErrorKind::InvalidData.into()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}

fn line(path: &Path) -> io::Result<String> {
    let mut buf = Vec::new();
    io::BufReader::new(File::open(path)?.take(512)).read_until(b'\n', &mut buf)?;
    let bytes = buf.strip_suffix(b"\n").ok_or(io::ErrorKind::InvalidData)?;
    String::from_utf8(bytes.to_vec()).map_err(|_| io::ErrorKind::InvalidData.into())
}

fn is_uuid(value: &str, upper: bool) -> bool {
    value.len() == 36
        && value
            .bytes()
            .all(|b| b == b'-' || b.is_ascii_hexdigit() && (upper || !b.is_ascii_uppercase()))
}

struct Monitor {
    dir: PathBuf,
    generation: String,
    boot: String,
    reader_marker: String,
    admitted: bool,
    crashes: Crashes,
}

impl Monitor {
    fn init() -> io::Result<Self> {
        let parent = crate::path("/data/nemesis");
        if !fs::symlink_metadata(&parent)?.is_dir() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        for rel in [
            "apps",
            "apps/danpung",
            "apps/danpung/bin",
            "apps/danpung/bin/DCore",
            "apps/danpung/dp-manager",
            "apps/danpung/dp-manager/native-health.sh",
            "apps/danpung/dp-manager/common.sh",
        ] {
            match fs::symlink_metadata(parent.join(rel)) {
                Ok(meta)
                    if meta.is_symlink() && !crate::hooks::storage_alias(&parent.join(rel)) =>
                {
                    return Err(io::ErrorKind::InvalidData.into());
                }
                Ok(_) => (),
                Err(e) if e.kind() == io::ErrorKind::NotFound => (),
                Err(e) => return Err(e),
            }
        }
        let dir = parent.join("danpung-native");
        match DirBuilder::new().mode(0o700).create(&dir) {
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (),
            result => result?,
        }
        if !fs::symlink_metadata(&dir)?.is_dir() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        fs::set_permissions(&dir, fs::Permissions::from_mode(0o700))?;
        let boot = line(&crate::path("/proc/sys/kernel/random/boot_id"))?;
        let file = dir.join("generation");
        if !is_uuid(&boot, true) || !regular(&file)? {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let rec = line(&file)?;
        let mut fields = rec.split_ascii_whitespace();
        let (Some("v2"), Some(generation), Some(installed), None) =
            (fields.next(), fields.next(), fields.next(), fields.next())
        else {
            return Err(io::ErrorKind::InvalidData.into());
        };
        if !is_uuid(generation, false) || !is_uuid(installed, false) {
            return Err(io::ErrorKind::InvalidData.into());
        }
        crate::prop::set("sys.danpung.native.gen", generation)?;
        let admitted = boot != installed;
        Ok(Self {
            dir,
            generation: generation.into(),
            boot,
            // A PID can be recycled while an old marker is still readable.
            reader_marker: format!(
                "{generation}:reader:{}{:010}",
                std::process::id(),
                d_common::hub::boot_ms().unwrap_or_default()
            ),
            admitted,
            crashes: Crashes::default(),
        })
    }

    fn record(&self, component: Component, reason: &str, r: &Row) -> io::Result<()> {
        let directory = File::open(&self.dir)?;
        directory.lock()?;
        let dest = self.dir.join(format!("{component}.{reason}"));
        let prefix = format!("v2 {} {} ", self.generation, self.boot);
        if regular(&dest)? && line(&dest).is_ok_and(|s| s.starts_with(&prefix)) {
            return Ok(());
        }
        let tmp = self.dir.join("runtime.new");
        if regular(&tmp)? {
            fs::remove_file(&tmp)?;
        }
        let mut output = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&tmp)?;
        let result = (|| {
            output.set_permissions(fs::Permissions::from_mode(0o600))?;
            writeln!(output, "{prefix}{} {}", r.day, r.clock)?;
            output.sync_all()?;
            fs::rename(&tmp, &dest)?;
            directory.sync_all()
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
        }
        result
    }

    fn observe(&mut self, r: &Row<'_>) -> Option<Cause> {
        if r.tag == "DanpungNativeEpoch" {
            self.admitted |= r.msg == self.generation || r.msg == self.reader_marker;
        } else if self.admitted {
            let owner = if r.tag == "AndroidRuntime" {
                self.crashes.track(r)
            } else {
                None
            };
            if let Some((component, reason)) = classify(r, owner) {
                let _ = self.record(component, reason, r);
                return Some(Cause::NativeLoad(component, reason));
            }
            if let Some(Owner::Known(app) | Owner::AppOnly(app)) = owner {
                return Some(Cause::JavaCrash(app));
            }
        }
        None
    }
}

fn process_owner(pid: i32) -> Option<Component> {
    if pid <= 0 {
        return None;
    }
    let mut cmd = Vec::new();
    File::open(crate::path("/proc").join(pid.to_string()).join("cmdline"))
        .ok()?
        .take(512)
        .read_to_end(&mut cmd)
        .ok()?;
    native_app(std::str::from_utf8(cmd.split(|&b| b == 0).next()?).ok()?)
}

fn fatal(e: logger::Entry<'_>) -> Option<Cause> {
    if e.tag == b"libc" && e.priority == 7 && e.message.starts_with(b"Fatal signal ") {
        // Keep only the signal class. Android's payload also includes
        // addresses, thread names and IDs, none of which are needed here.
        let signal = match e.message.split(|c| *c == b' ').nth(2) {
            Some(b"11") => "sigsegv",
            Some(b"6") => "sigabrt",
            Some(b"7") => "sigbus",
            Some(b"4") => "sigill",
            _ => "fatal_signal",
        };
        process_owner(e.pid).map(|owner| Cause::NativeCrash(owner, signal))
    } else {
        None
    }
}

fn watch(stdin: bool) -> io::Result<()> {
    let mut monitor = Monitor::init()?;
    let mut readers = if stdin {
        None
    } else {
        Some(logger::Readers::open()?)
    };
    let zone = Arc::new(Zone::system());
    let mut recent = crate::incident::monitor_allowed()
        .then(|| Recorder::new(&monitor.reader_marker, Arc::clone(&zone)));
    // Native fuses may accept the installation marker or a previous boot.
    // The incident window always needs its *own* fresh marker in each ring.
    if !monitor.admitted || recent.is_some() {
        let _ = logger::native_epoch(&monitor.reader_marker, !stdin);
    }
    if recent.is_some() && !stdin {
        let _ = logger::incident_epoch(&monitor.reader_marker);
    }
    if let Some(readers) = &mut readers {
        readers.run(|entry| {
            let mut fault = None;
            if let Ok(tag) = std::str::from_utf8(entry.tag) {
                if eligible(tag, entry.priority) {
                    let (day, clock) = zone.stamp(entry.sec, entry.nsec);
                    let (pid, tid) = (entry.pid.to_string(), entry.tid.to_string());
                    for msg in String::from_utf8_lossy(entry.message).lines() {
                        let observed = monitor.observe(&Row {
                            day: &day,
                            clock: &clock,
                            pid: &pid,
                            tid: &tid,
                            level: entry.priority,
                            tag,
                            msg: msg.trim(),
                        });
                        fault = observed.or(fault);
                    }
                }
            }
            if let Some(recorder) = recent.as_mut() {
                recorder.receive(
                    entry,
                    None,
                    monitor.admitted,
                    fault.or_else(|| fatal(entry)),
                );
            }
        })
    } else {
        for row in io::stdin().lock().split(b'\n') {
            let row = row?;
            let line = String::from_utf8_lossy(&row);
            let Some(r) = threadtime(&line) else { continue };
            let fault = if eligible(r.tag, r.level) {
                monitor.observe(&r)
            } else {
                None
            };
            if let Some(recorder) = recent.as_mut() {
                let (Ok(pid), Ok(tid)) = (r.pid.parse(), r.tid.parse()) else {
                    continue;
                };
                let entry = logger::Entry {
                    ring: logger::RingId::Main,
                    sec: 0,
                    nsec: 0,
                    pid,
                    tid,
                    priority: r.level,
                    tag: r.tag.as_bytes(),
                    message: r.msg.as_bytes(),
                };
                recorder.receive(
                    entry,
                    Some(line.as_bytes()),
                    monitor.admitted,
                    fault.or_else(|| fatal(entry)),
                );
            }
        }
        Ok(())
    }
}

pub fn install_signals() -> bool {
    // SAFETY: terminate only calls _exit and conforms to the signal ABI.
    [1, 2, 15]
        .iter()
        .all(|&sig| unsafe { signal(sig, terminate) } != usize::MAX)
}

#[inline(never)]
pub fn run(args: &[String]) -> i32 {
    let stdin = match args {
        [] => false,
        [arg] if arg == "--stdin-threadtime" => true,
        _ => return 64,
    };
    i32::from(watch(stdin).is_err())
}
