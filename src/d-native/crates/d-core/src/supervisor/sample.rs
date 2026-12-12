// SPDX-License-Identifier: GPL-3.0-or-later
mod audio;

use super::{atomic, property, read, storage};
use crate::{ctl::up_raw, path};
use std::{
    fs::{self, OpenOptions},
    io::{self, Read, Write},
    os::{
        fd::AsRawFd,
        unix::{fs::OpenOptionsExt, process::CommandExt},
    },
    path::Path,
    process::{Command, Stdio},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    thread,
    time::{Duration, Instant},
};

pub(super) enum Role {
    Connection,
    Audio,
}
pub(super) struct Worker {
    stop: Arc<AtomicBool>,
    thread: Option<thread::JoinHandle<()>>,
}
impl Drop for Worker {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(worker) = self.thread.take() {
            worker.thread().unpark();
            let _ = worker.join();
        }
    }
}
pub(super) fn start(dir: &Path, role: Role) -> io::Result<Worker> {
    let stop = Arc::new(AtomicBool::new(false));
    let flag = stop.clone();
    let dir = dir.to_owned();
    let thread = thread::Builder::new()
        .name(
            match role {
                Role::Connection => "DLogdConn",
                Role::Audio => "DLogdAudio",
            }
            .into(),
        )
        .spawn(move || match role {
            Role::Connection => connection(&dir, &flag),
            Role::Audio => audio::run(&dir, &flag),
        })?;
    Ok(Worker {
        stop,
        thread: Some(thread),
    })
}

// Drain a bounded Binder dump without inheriting a shell watchdog. The child
// dies with its parent on power loss or SIGKILL. Stop and rotation interrupt it.
pub(super) fn query(bin: &str, args: &[&str], stop: &AtomicBool, limit: usize) -> String {
    unsafe extern "C" {
        fn fcntl(fd: i32, cmd: i32, ...) -> i32;
        fn prctl(option: i32, ...) -> i32;
        fn getppid() -> i32;
    }
    if stop.load(Ordering::Acquire) {
        return String::new();
    }
    let pid = std::process::id() as i32;
    let mut cmd = Command::new(path(bin));
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    unsafe {
        cmd.pre_exec(move || {
            if prctl(1, 9, 0, 0, 0) < 0 || getppid() != pid {
                return Err(io::ErrorKind::Interrupted.into());
            }
            Ok(())
        });
    }
    let Ok(mut child) = cmd.spawn() else {
        return String::new();
    };
    let mut out = Vec::new();
    let mut pipe = child.stdout.take().unwrap();
    let fd = pipe.as_raw_fd();
    let flags = unsafe { fcntl(fd, 3) };
    if flags >= 0 && unsafe { fcntl(fd, 4, flags | 0o4000) } >= 0 {
        let deadline = Instant::now() + Duration::from_secs(4);
        let mut buffer = [0; 4096];
        while !stop.load(Ordering::Acquire) && Instant::now() < deadline && out.len() < limit {
            match pipe.read(&mut buffer) {
                Ok(0) => break,
                Ok(n) => out.extend_from_slice(&buffer[..n.min(limit - out.len())]),
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                    thread::park_timeout(Duration::from_millis(10))
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                _ => break,
            }
        }
    }
    drop(pipe);
    let _ = child.kill();
    let _ = child.wait();
    String::from_utf8_lossy(&out).into_owned()
}
pub(super) fn append(
    dir: &Path,
    file: &str,
    row: &str,
    count: &mut usize,
    cap: usize,
) -> io::Result<()> {
    let dest = dir.join(file);
    if *count >= cap {
        fs::rename(&dest, dir.join(format!("{file}.1")))?;
        *count = 0;
    }
    let mut out = OpenOptions::new()
        .write(true)
        .append(true)
        .create(true)
        .mode(0o600)
        .custom_flags(crate::ctl::NOFOLLOW)
        .open(dest)?;
    writeln!(out, "{row}")?;
    *count += 1;
    Ok(())
}
const PROCS: [(&str, &str); 8] = [
    ("sink", "com.google.android.projection.sink"),
    ("pp", "com.daudio.app.phoneprojection"),
    ("dipo", "com.daudio.app.dipo"),
    ("iap2", "com.tcc.iap2server"),
    ("navi", "com.mnsoft.navi"),
    ("manager", "com.nemesis.manager"),
    ("bt", "com.android.bluetooth"),
    ("btsettings", "com.android.btsettings"),
];
pub(super) struct Processes([Option<(u32, String)>; 8]);
impl Processes {
    pub fn summary(&self) -> String {
        self.0
            .iter()
            .zip(PROCS)
            .map(|(value, (label, _))| {
                format!(
                    "{label}={}",
                    value
                        .as_ref()
                        .map_or("-".into(), |(p, t)| format!("{p}:{t}"))
                )
            })
            .collect::<Vec<_>>()
            .join(" ")
    }
    fn resources(&self) -> (String, String) {
        let mut out = String::new();
        let mut health = String::new();
        for (value, (role, _)) in self.0[..4].iter().zip(PROCS) {
            let Some((pid, t)) = value else {
                continue;
            };
            let base = path("/proc").join(pid.to_string());
            let status = fs::read_to_string(base.join("status")).unwrap_or_default();
            let val = |key: &str| {
                status
                    .lines()
                    .find_map(|s| s.strip_prefix(key))
                    .and_then(|s| s.split_whitespace().next()?.parse::<u32>().ok())
            };
            let rss = val("VmRSS:");
            let threads = val("Threads:");
            let fds = fs::read_dir(base.join("fd")).ok().map(|d| d.count() as u32);
            if proc_token(&base).as_ref() != Some(t) {
                continue;
            }
            let f = |x: Option<u32>| x.map_or("-".into(), |v| v.to_string());
            out += &format!(" {role}={pid}/{t}/{}/{}/{}", f(fds), f(rss), f(threads));
            if role != "pp" {
                health += &format!(
                    " {}={pid}/{}/{}",
                    &role[..1],
                    f(fds),
                    f(rss.map(|k| k / 1024))
                );
            }
        }
        (out, health)
    }
}
fn proc_token(base: &Path) -> Option<String> {
    let stat = fs::read_to_string(base.join("stat")).ok()?;
    let mut fields = stat.rsplit_once(") ")?.1.split_whitespace();
    if matches!(fields.next()?, "Z" | "x" | "X") {
        return None;
    }
    Some(fields.nth(18)?.parse::<u64>().ok()?.to_string())
}
pub(super) fn processes() -> Processes {
    let mut values = Processes(Default::default());
    for e in fs::read_dir(path("/proc")).into_iter().flatten().flatten() {
        let Some(pid) = e.file_name().to_str().and_then(|s| s.parse::<u32>().ok()) else {
            continue;
        };
        let Ok(cmd) = fs::read(e.path().join("cmdline")) else {
            continue;
        };
        let app = cmd.split(|&b| b == 0).next().unwrap_or_default();
        if let Some(i) = PROCS.iter().position(|&(_, s)| s.as_bytes() == app) {
            if let Some(token) = proc_token(&e.path()) {
                values.0[i] = Some((pid, token));
            }
        }
    }
    values
}
fn iflabel(name: &str) -> &str {
    if name.starts_with("wlx") {
        return "wlx";
    }
    if ["lo", "-", "?"].contains(&name)
        || ["wlan", "eth", "p2p"].iter().any(|p| {
            name.strip_prefix(p).is_some_and(|s| {
                !s.is_empty()
                    && s.len() <= if *p == "wlan" { 2 } else { 1 }
                    && s.bytes().all(|c| c.is_ascii_digit())
            })
        })
    {
        name
    } else {
        "other"
    }
}
fn bounded_prop(key: &str) -> String {
    let v = property(key);
    if v.is_empty() {
        "-".into()
    } else if v.len() <= 16
        && v.bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
    {
        v
    } else {
        "?".into()
    }
}
fn lease(up: &str) -> String {
    let raw = property("sys.danpung.grt.ap");
    let parts: Vec<_> = raw.split(';').collect();
    let ["1", status, _, gen, until] = parts.as_slice() else {
        return "-".into();
    };
    if parts
        .iter()
        .any(|s| s.is_empty() || !s.bytes().all(|c| c.is_ascii_digit()))
        || gen.len() > 10
    {
        return "-".into();
    }
    let Ok(status) = status.parse::<u8>() else {
        return "-".into();
    };
    if status > 10 {
        return "-".into();
    }
    let valid = if status == 0 {
        match (until.parse::<u64>(), up.parse::<f64>()) {
            (Ok(until), Ok(up)) => {
                if until > (up * 1000.) as u64 {
                    "1"
                } else {
                    "0"
                }
            }
            _ => "-",
        }
    } else {
        "-"
    };
    format!("{status}/{gen}/{valid}")
}
struct Snapshot {
    values: String,
    basis: String,
    health: String,
    resources: String,
}
fn snapshot(dir: &Path, up: &str) -> Snapshot {
    let procs = processes();
    let proc = procs.summary();
    let (resources, rhealth) = procs.resources();
    let live = read(&dir.join("live.kv"));
    let state = |key: &str| {
        live.lines()
            .filter_map(|s| s.split_once('='))
            .find(|(k, _)| *k == key)
            .map_or("-", |(_, v)| if v.parse::<i32>().is_ok() { v } else { "?" })
    };
    let lease = lease(up);
    let mut ifaces = Vec::new();
    let mut usb = 0;
    for e in fs::read_dir(path("/sys/class/net"))
        .into_iter()
        .flatten()
        .flatten()
    {
        let n = e.file_name();
        let name = n.to_string_lossy();
        if name == "lo" {
            continue;
        }
        let oper = fs::read_to_string(e.path().join("operstate")).unwrap_or_default();
        let oper = match oper.trim_end() {
            s @ ("up" | "down" | "unknown" | "dormant" | "lowerlayerdown" | "notpresent"
            | "testing") => s,
            _ => "?",
        };
        ifaces.push(format!("{}:{oper}", iflabel(&name)));
        if fs::canonicalize(e.path().join("device")).is_ok_and(|p| {
            p.components().any(|c| {
                c.as_os_str()
                    .to_str()
                    .and_then(|s| s.strip_prefix("usb"))
                    .is_some_and(|v| v.parse::<u32>().is_ok())
            })
        }) {
            usb += 1;
        }
    }
    ifaces.sort();
    let w = if ifaces.iter().any(|v| v == "wlan0:up") {
        1
    } else if ifaces.iter().any(|v| v == "wlan0:down") {
        0
    } else if ifaces.iter().any(|v| v.starts_with("wlan0:")) {
        2
    } else {
        -1
    };
    let ifs = if ifaces.is_empty() {
        "-".into()
    } else {
        ifaces.join(",")
    };
    let route = fs::read_to_string(path("/proc/net/route")).unwrap_or_default();
    let mut default = "-";
    for r in route.lines().skip(1) {
        let mut fields = r.split_whitespace();
        let name = fields.next().unwrap_or("");
        if fields.next() == Some("00000000") {
            default = iflabel(name);
        }
    }
    let count = |p: &str, skip: usize| {
        fs::read_to_string(path(p))
            .unwrap_or_default()
            .lines()
            .count()
            .saturating_sub(skip)
    };
    let svcs = ["hostapd", "dnsmasq", "wpa_supplicant", "bluetoothd"]
        .map(|k| bounded_prop(&format!("init.svc.{k}")))
        .join("/");
    let values=format!("gpm={} gpmmode={} dipo={} dipowireless={} launcher={}/{} wifi={}/{}/{} svc={svcs} if={ifs} usbnet={usb} lease={lease} arp={} leases={} routes={} default={default} {proc}",
        state("state.gpm"),state("state.gpmmode"),state("state.dipo"),state("state.dipowireless"),bounded_prop("sys.launcher3.pp.gpm"),bounded_prop("sys.launcher3.pp.dipo"),bounded_prop("persist.wifi.state"),bounded_prop("persist.sys.iap2.wifi"),iflabel(&bounded_prop("wifi.interface")),count("/proc/net/arp",1),count("/data/misc/dhcp/dnsmasq.leases",0),route.lines().skip(1).count());
    Snapshot {
        values,
        basis: format!("{usb}/{lease}/{ifs}/{proc}"),
        health: format!("up={up} usb={usb} lease={lease}{rhealth} w={w}"),
        resources,
    }
}
fn bt_summary(dump: &str) -> String {
    let (mut enabled, mut state, mut connected) = (-1, -1, 0);
    for line in dump.lines().take(256).filter(|s| s.len() <= 256) {
        match line.trim().to_ascii_lowercase().as_str() {
            "enabled: true" | "menable=true" => enabled = 1,
            "enabled: false" | "menable=false" => enabled = 0,
            "state: off" | "state: state_off" | "state: 10" => state = 10,
            "state: turning_on" | "state: state_turning_on" | "state: 11" => state = 11,
            "state: on" | "state: state_on" | "state: 12" => state = 12,
            "state: turning_off" | "state: state_turning_off" | "state: 13" => state = 13,
            "connectionstate: connected" | "connectionstate: 2" | "connection state: connected" => {
                connected = 1
            }
            _ => (),
        }
    }
    format!(
        "enabled={enabled} state={state} connected_seen={connected} cut={}",
        u8::from(dump.lines().nth(256).is_some())
    )
}
fn services(dir: &Path, stop: &AtomicBool) {
    let mut names = Vec::new();
    let safe = |s: &str| {
        !s.is_empty()
            && s.len() <= 120
            && s.bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._-/".contains(&b))
    };
    for (bin, args) in [
        ("/system/bin/service", "list"),
        ("/system/bin/dumpsys", "-l"),
    ] {
        let dump = query(bin, &[args], stop, 64 * 1024);
        for line in dump.lines() {
            let s = line.trim();
            let name = if let Some((prefix, _)) = s.split_once(':') {
                prefix.split_whitespace().last().unwrap_or("")
            } else {
                s
            };
            if safe(name) && names.len() < 256 {
                names.push(name.to_owned());
            }
        }
    }
    let _ = atomic(&dir.join("services.txt"), names.join("\n").as_bytes());
}
fn connection(dir: &Path, stop: &AtomicBool) {
    let mut lines = 0;
    let mut ticks = 0u32;
    let mut prev = String::new();
    let mut basis = String::new();
    let mut health = String::new();
    let mut mark = String::new();
    let mut bt = String::new();
    while !stop.load(Ordering::Acquire) {
        let up = up_raw();
        let snap = snapshot(dir, &up);
        if prev != snap.values || ticks % 12 == 0 {
            let row = format!(
                "up={up} connsnap v=1 {} free_mib={}",
                snap.values,
                storage::free_mib()
            );
            let _ = append(dir, "conn.txt", &row, &mut lines, 2048);
            prev = snap.values;
        }
        let fault = read(&dir.join("fault.mark"));
        let fault = fault.trim_end();
        let reason = u8::from(crate::logd::valid_stamp(fault.as_bytes()) && fault != mark)
            + 2 * u8::from(!basis.is_empty() && basis != snap.basis);
        if reason > 0 {
            let _ = atomic(&dir.join("fault.context"), b"");
            if let Some(root) = dir.parent().and_then(Path::parent) {
                let fault_dir = root.join("faults");
                if !fault_dir.is_symlink() {
                    let seg = dir.file_name().unwrap_or_default().to_string_lossy();
                    let stamp = if crate::logd::valid_stamp(fault.as_bytes()) {
                        fault
                    } else {
                        "-"
                    };
                    let mut n = read(&fault_dir.join("fault-context.txt")).lines().count();
                    for (when, h) in [("pre", &health), ("post", &snap.health)] {
                        if !h.is_empty() {
                            let row = format!("{stamp} {seg} r={reason} {when} {h}");
                            if row.len() < 128 {
                                let _ = append(&fault_dir, "fault-context.txt", &row, &mut n, 512);
                            }
                        }
                    }
                }
            }
        }
        basis = snap.basis;
        mark = fault.into();
        if reason > 0 || ticks % 12 == 0 {
            let _ = append(
                dir,
                "conn.txt",
                &format!("up={up} resources v=1{}", snap.resources),
                &mut lines,
                2048,
            );
            health = snap.health;
        }
        if ticks % 6 == 0 {
            let next = bt_summary(&query(
                "/system/bin/dumpsys",
                &["bluetooth_manager"],
                stop,
                65536,
            ));
            if bt != next {
                let _ = append(
                    dir,
                    "conn.txt",
                    &format!("up={up} btdump v=2 {next}"),
                    &mut lines,
                    2048,
                );
                bt = next;
            }
        }
        if ticks == 0 {
            services(dir, stop);
        }
        if ticks % 3 == 2 {
            if let Ok(f) = fs::File::open(dir.join("conn.txt")) {
                let _ = f.sync_data();
            }
        }
        ticks = ticks.wrapping_add(1);
        if !stop.load(Ordering::Acquire) {
            thread::park_timeout(Duration::from_secs(5));
        }
    }
}

pub(crate) fn scenario_snap(dir: &Path, n: &str, step: &str, result: &str) -> io::Result<()> {
    let up = up_raw();
    let values = snapshot(dir, &up).values;
    let mut out = OpenOptions::new()
        .append(true)
        .create(true)
        .mode(0o600)
        .custom_flags(crate::ctl::NOFOLLOW)
        .open(dir.join("conn.txt"))?;
    writeln!(
        out,
        "up={up} scensnap v=1 n={n} step={step} result={result} {values} free_mib={}",
        storage::free_mib()
    )
}
