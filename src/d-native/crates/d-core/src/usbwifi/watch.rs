// SPDX-License-Identifier: GPL-3.0-or-later
//! AP ownership arrives on the root provider's private pipe. Public properties
//! carry a short-lived diagnostic summary only; they never authorize changes.
use super::{
    access::{Access, Policy, State},
    link::{addresses, wireless},
    radio, STOP,
};
use crate::{ctl::up_raw, path, prop};
use std::{
    fs::{self, File},
    io::{self, Read},
    os::{
        fd::{AsFd, AsRawFd},
        unix::fs::FileTypeExt,
    },
    path::Path,
    sync::atomic::Ordering,
};

const STATUS: &str = "sys.danpung.wlan";
const NOTIFIED: &str = "sys.danpung.wlanmsg";
const HELPER: &str = "/data/nemesis/apps/danpung/bin/DCore";
const FRESH_MS: u64 = 3000;
const NOTICE_MS: u64 = 45_000;
const GUIDE: &str = "https://github.com/JMK-labs/jmk-gen5w";
const ALERT: &str = "단풍 · Wi-Fi 미인식 / No Wi-Fi\nJMK Wi-Fi Driver · 진단 / Diagnostics → QR\ngithub.com/JMK-labs/jmk-gen5w";

#[derive(Debug, PartialEq, Eq)]
enum Pulse<'a> {
    Wait,
    Absent,
    Client,
    Idle,
    Invalid,
    Park,
    Ap(&'a str, bool, u32),
}

fn boot_ms() -> Option<u64> {
    let time = up_raw();
    let (sec, sub) = time.split_once('.')?;
    let ms = sub
        .as_bytes()
        .iter()
        .take(3)
        .chain([&b'0'; 3])
        .take(3)
        .try_fold(0u64, |n, b| {
            b.is_ascii_digit().then(|| n * 10 + u64::from(b - b'0'))
        })?;
    sec.parse::<u64>().ok()?.checked_mul(1000)?.checked_add(ms)
}

fn issued_at(frame: &[u8; 32]) -> u64 {
    let [_, _, _, _, _, _, _, _, a,b,c,d,e,f,g,h, ..] = *frame;
    u64::from_be_bytes([a,b,c,d,e,f,g,h])
}

fn decode(frame: &[u8; 32], now: u64) -> Option<Pulse<'_>> {
    let n = usize::from(frame[5]);
    if &frame[..4] != b"DPW1"
        || n > 12
        || frame[6..8] != [0, 0]
        || frame[16 + n..28].iter().any(|b| *b != 0)
    {
        return None;
    }
    let issued = issued_at(frame);
    // /proc/uptime is rounded down to centiseconds.
    if issued == 0 || issued > now.saturating_add(50) || now.saturating_sub(issued) >= FRESH_MS {
        return None;
    }
    let name = std::str::from_utf8(&frame[16..16 + n]).ok()?;
    let index = u32::from_be_bytes(frame[28..].try_into().ok()?);
    if index > 999_999_999 || (index == 0) != name.is_empty() {
        return None;
    }
    match (frame[4], name) {
        (0, "") => Some(Pulse::Wait),
        (1, "wlan0") => Some(Pulse::Ap(name, false, index)),
        (2, _) if wireless(name) => Some(Pulse::Ap(name, true, index)),
        (3, "") => Some(Pulse::Absent),
        (4, "") => Some(Pulse::Client),
        (5, "") => Some(Pulse::Idle),
        (6, "") => Some(Pulse::Invalid),
        (7, "") => Some(Pulse::Park),
        _ => None,
    }
}

#[derive(Debug, Default)]
struct Absence {
    since: Option<u64>,
    last: Option<u64>,
    notified: bool,
}
impl Absence {
    fn confirmed(&mut self, now: u64, missing: bool) -> bool {
        if !missing || self.last.is_none_or(|t| now < t || now - t >= FRESH_MS) {
            self.since = None;
        }
        self.last = Some(now);
        missing && now.saturating_sub(*self.since.get_or_insert(now)) >= NOTICE_MS
    }
}

// A missing or unreadable directory and netdev enumeration races are unknown,
// not evidence of missing hardware. Silence alerts even for a driver still starting.
fn no_wifi(net: &Path) -> bool {
    let Ok(entries) = fs::read_dir(net) else {
        return false;
    };
    let mut loopback = false;
    for entry in entries {
        let Ok(entry) = entry else { return false };
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            return false;
        };
        loopback |= name == "lo";
        if wireless(name)
            || name.starts_with("wlx")
            || name.starts_with("p2p")
            || !matches!(entry.path().join("phy80211").try_exists(), Ok(false))
            || !matches!(entry.path().join("wireless").try_exists(), Ok(false))
        {
            return false;
        }
    }
    loopback
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Status {
    mode: &'static str,
    aa: State,
    cp: State,
    family: u8,
    // A fixed class only: never publish a driver name containing a MAC.
    interface: &'static str,
}

fn interface_class(iface: &str) -> &'static str {
    match iface {
        "wlan0" => "wlan0",
        "tether" => "tether",
        _ => "other",
    }
}

impl Status {
    fn encode(self, now: u64) -> String {
        let mut text = format!(
            "1;{now};{};{};{};{}",
            self.mode,
            self.aa.code(),
            self.cp.code(),
            self.family
        );
        if !self.interface.is_empty() {
            text.push(';');
            text.push_str(self.interface);
        }
        text
    }

    fn parse(s: &str, now: u64) -> Option<Self> {
        let mut parts = s.split(';');
        if parts.next()? != "1" {
            return None;
        }
        let stamp: u64 = parts.next()?.parse().ok()?;
        if stamp > now || now - stamp >= 12_000 {
            return None;
        }
        let raw = parts.next()?;
        let mode = [
            "wait", "missing", "sta", "invalid", "idle", "stock", "usb", "unready",
        ]
        .into_iter()
        .find(|m| *m == raw)?;
        let aa = State::parse(parts.next()?)?;
        let cp = State::parse(parts.next()?)?;
        let family = match parts.next()? {
            "0" => 0,
            "4" => 4,
            "6" => 6,
            _ => return None,
        };
        let interface = match (mode, parts.next()) {
            (_, None) => "", // also accept the previous six-field status
            ("usb", Some(v @ ("wlan0" | "tether" | "other"))) => interface_class(v),
            _ => return None,
        };
        if parts.next().is_some() || matches!(mode, "stock" | "usb") != (family != 0) {
            return None;
        }
        Some(Self {
            mode,
            aa,
            cp,
            family,
            interface,
        })
    }

    pub(crate) fn current() -> Option<Self> {
        Self::parse(&prop::get(STATUS).ok()?, boot_ms()?)
    }

    pub(crate) fn log(self) -> String {
        let mut line = format!(
            "wifiproj v=1 ap={} aa={} cp={} cpip={}",
            self.mode,
            self.aa.code(),
            self.cp.code(),
            self.family
        );
        if !self.interface.is_empty() {
            line.push_str(" iface=");
            line.push_str(self.interface);
        }
        line
    }

    pub(crate) fn missing(self) -> bool {
        self.mode == "missing" && no_wifi(&path("/sys/class/net"))
    }

    fn display(self) -> String {
        match self.mode {
            "missing" => format!(
                "out=Wi-Fi 미인식 · 동글 연결과 WLAN 지원 패키지를 확인하세요.\n\
                 out=JMK Wi-Fi Driver (jmk-wifi)\nout={GUIDE}\n"
            ),
            "stock" | "usb" => {
                let ap = match (self.mode, self.interface) {
                    ("stock", _) => "순정 관리",
                    (_, "wlan0") => "외부 USB · wlan0",
                    (_, "tether") => "외부 USB · tether",
                    _ => "외부 USB",
                };
                let hint = if self.interface == "other" {
                    "out=CP 소리가 휴대폰에 남으면 어댑터의 wlan0·tether 지원을 확인하세요.\n"
                } else {
                    ""
                };
                format!(
                    "out={ap} AP · 수신 정책\nout=AA {} · CP {} (IPv{})\n{hint}",
                    self.aa.display(),
                    self.cp.display(),
                    self.family
                )
            }
            "sta" => "out=외부 Wi-Fi 접속 모드 · 프로젝션용 AP가 필요합니다.\n".into(),
            "idle" => "out=프로젝션용 AP 대기 중\n".into(),
            "unready" => "out=프로젝션용 AP 주소 확인 중\n".into(),
            "invalid" => "out=외부 AP의 설정과 보안 방식을 확인하세요.\n".into(),
            _ => "out=무선 상태 확인 중\n".into(),
        }
    }
}

pub(crate) fn diagnostic() -> String {
    let net = path("/sys/class/net");
    let current = Status::current();
    if let Some(state) = current {
        if state.missing() {
            let mut guide = radio::pending(&path("/sys/bus/usb/devices"));
            guide += &state.display();
            return guide;
        }
    }
    let mut text = radio::diagnostic(&net, current.is_some_and(|s| s.family != 0));
    if let Some(state) = current.filter(|s| s.mode != "missing") {
        text += &state.display();
    }
    text
}

#[derive(Default)]
struct Monitor {
    policy: Policy,
    index: Option<u32>,
    absent: Absence,
    published: Option<(Status, u64)>,
}

impl Monitor {
    fn step(&mut self, pulse: Pulse<'_>, now: u64) {
        let missing = pulse == Pulse::Absent && no_wifi(&path("/sys/class/net"));
        let confirmed = self.absent.confirmed(now, missing);
        let mut access = Access::default();
        let mut family = 0;
        let mut interface = "";
        let mode = match pulse {
            Pulse::Ap(iface, usb, index) => {
                if let Some(local) = addresses(iface, index) {
                    if self.index.is_some_and(|old| old != index) {
                        self.policy.close();
                    }
                    self.index = Some(index);
                    access = Access::new(iface, local);
                    family = if local.v6.is_some() { 6 } else { 4 };
                    if usb {
                        interface = interface_class(iface);
                        "usb"
                    } else {
                        "stock"
                    }
                } else {
                    "unready"
                }
            }
            Pulse::Absent if confirmed => "missing",
            Pulse::Client => "sta",
            Pulse::Idle => "idle",
            Pulse::Invalid => "invalid",
            _ => "wait",
        };
        if access.empty() {
            self.index = None;
        }
        let reload = !access.empty()
            && !matches!(
                prop::get("init.svc.iptrules").as_deref(),
                Ok("" | "stopped" | "disabled")
            );
        let (aa, cp) = self.policy.apply(&access, reload, now);
        let status = Status {
            mode,
            aa,
            cp,
            family,
            interface,
        };
        if self
            .published
            .is_none_or(|(s, t)| status != s || now.saturating_sub(t) >= 5000)
            && prop::write(STATUS, &status.encode(now)).is_ok()
        {
            self.published = Some((status, now));
        }
        if confirmed && !self.absent.notified && status.missing() {
            if prop::get(NOTIFIED).is_ok_and(|s| s.is_empty()) {
                let _ = prop::write(NOTIFIED, "1");
                crate::sys::toast(ALERT);
            }
            self.absent.notified = true;
        }
    }
}

fn lock() -> Option<File> {
    let file = path(super::BASE).join("provider.jar");
    if !super::regular(&file) {
        return None;
    }
    let handle = File::open(file).ok()?;
    handle.try_lock().ok()?;
    Some(handle)
}

pub(crate) fn cleanup() {
    if let Some(_owner) = lock() {
        Policy::default().close();
        let _ = prop::write(STATUS, "");
    }
}

fn read_frame(input: &mut File, frame: &mut [u8; 32], timeout_ms: u64) -> bool {
    use crate::climate::platform::PollFd;
    unsafe extern "C" {
        fn poll(fds: *mut PollFd, nfds: usize, timeout: i32) -> i32;
    }
    let mut fd = PollFd::new(input.as_raw_fd(), 1);
    let deadline = std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms);
    let mut offset = 0;
    while offset < frame.len() {
        let timeout = deadline
            .saturating_duration_since(std::time::Instant::now())
            .as_millis() as i32;
        if timeout <= 0 || STOP.load(Ordering::Acquire) {
            return false;
        }
        // SAFETY: fd addresses one valid pollfd and input owns the descriptor.
        let rc = unsafe { poll(&mut fd, 1, timeout.min(500)) };
        if rc == 0 {
            continue;
        }
        if rc < 0 || fd.revents != 1 {
            return false;
        }
        match input.read(&mut frame[offset..]) {
            Ok(0) | Err(_) => return false,
            Ok(n) => offset += n,
        }
    }
    true
}

pub(super) fn run() -> io::Result<i32> {
    if std::env::var_os("DANPUNG_GRT_NATIVE_HELPER").as_deref() != Some(HELPER.as_ref()) {
        return Ok(77);
    }
    let mut input = File::from(io::stdin().as_fd().try_clone_to_owned()?);
    if !input.metadata()?.file_type().is_fifo() {
        return Ok(77);
    }
    let Some(_owner) = lock() else { return Ok(1) };
    // SAFETY: on_stop is a C signal callback that only stores an atomic flag.
    unsafe {
        super::signal(15, super::on_stop);
        super::signal(2, super::on_stop);
    }
    let mut watcher = Monitor::default();
    let mut frame = [0u8; 32];
    let mut timeout = FRESH_MS;
    while !STOP.load(Ordering::Acquire) && read_frame(&mut input, &mut frame, timeout) {
        let Some(now) = boot_ms() else { break };
        let Some(pulse) = decode(&frame, now) else {
            break;
        };
        if pulse == Pulse::Park || prop::get("sys.danpung.accstop").is_ok_and(|s| s == "1") {
            break;
        }
        let issued = issued_at(&frame);
        watcher.step(pulse, now);
        let Some(after) = boot_ms() else { break };
        timeout = FRESH_MS.saturating_sub(after.saturating_sub(issued));
    }
    watcher.policy.close();
    let _ = prop::write(STATUS, "");
    Ok(0)
}

#[cfg(test)]
mod tests;
