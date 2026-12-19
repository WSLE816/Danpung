// SPDX-License-Identifier: GPL-3.0-or-later
//! 차량 로그의 숫자 진단·개인정보 마스킹·세그먼트 회전 및 구독 태그 명세.

mod basic;
mod cp_probe;
mod detail;
mod glob;
mod literals;
mod records;
mod recent;
mod route;
mod shadow;
mod shared;
mod spec;

pub use basic::BasicFilter;
pub(crate) use basic::{control_failure, listen_failure, milestone};
pub(crate) use route::Route;
pub(crate) use recent::{Replay, Rows};
pub(crate) use records::{climate_probe, media_ring_row, producer as record_producer, typed_kv_record};
pub(crate) use shared::{cp_link_event, stamp_shape as valid_stamp, mirrored_diagnostic, numeric_diagnostic};
pub use detail::DetailFilter;
pub(crate) use detail::{export_line, high_signal};
pub(crate) use detail::{
    cache_finished_detail, closed_detail_cache, revoke_detail_cache, set_detail_cache_parked,
    settle_detail_cache, DetailExport, DETAIL_CACHE_DIR,
};
#[cfg(test)]
pub(crate) use detail::export_line_oracle;

use std::sync::atomic::{AtomicI32, Ordering};

/// `logd.sh:13-17` `LL_BASIC_TAGS`: 태그와 최소 우선순위(V=2, D=3, I=4, W=5, E=6, F=7).
pub const BASIC_TAG_SPEC: &[(&str, u8)] = &[
    ("cpdim", 2),
    ("cpinfo_appear", 2),
    ("cpnight_tx", 2),
    ("cpappear", 2),
    ("cpuisync", 2),
    ("cptheme_neg", 2),
    ("climbridge", 2),
    ("danpung-cpc-admit", 2),
    ("DanpungClimate", 2),
    ("DanpungExistingAp", 2),
    ("climprobe", 2),
    ("aadisp", 2),
    ("aavcfg", 2),
    ("aatouch", 2),
    ("aacompact", 2),
    ("aasnap", 2),
    ("ccbind", 2),
    ("cpdisp", 2),
    ("stockrestore", 2),
    ("aaside", 2),
    ("aactl", 2),
    ("AndroidRuntime", 6),
    ("libc", 7),
    ("DEBUG", 4),
    ("dalvikvm", 5),
    ("ActivityManager", 4),
    ("DanpungLane", 2),
    ("DanpungTheme", 4),
    ("DanpungCpLanes", 2),
    ("DanpungPPSwitch", 2),
    ("DanpungPPOwner", 2),
    ("DanpungBt", 4),
    ("DanpungMedia", 4),
    ("DanpungPPDelete", 2),
    ("EV6AAC", 2),
    ("AAProjection", 2),
    ("CarPlayService", 2),
    ("MountService", 3),
    ("A2dpStateMachine", 3),
    ("MediaFocusControl", 4),
    ("BTCMStateMachine", 4),
    ("PhoneProjection", 3),
    ("DiPOManager", 6),
    ("DanpungPattern", 4),
    ("MicomAudioManager", 3),
    ("CarPlay_", 4),
    ("GalReceiver", 4), // Wireless TCP listen and accept are INFO. Other native lines remain filtered.
    ("iAP2", 3),
    ("BTCMService", 4),
    ("TccCarPlay", 4),
    ("hostapd", 4),
    ("dnsmasq", 4),
];

/// `기존 로거:309-314` `LL_DETAIL_TAGS`.
pub const DETAIL_TAG_SPEC: &[(&str, u8)] = &[
    ("cpdim", 2),
    ("cpinfo_appear", 2),
    ("cpnight_tx", 2),
    ("cpappear", 2),
    ("cpuisync", 2),
    ("cptheme_neg", 2),
    ("climbridge", 2),
    ("danpung-cpc-admit", 2),
    ("DanpungLane", 2),
    ("DanpungCpLanes", 2),
    ("DanpungExistingAp", 2),
    ("DanpungPPSwitch", 2),
    ("climprobe", 2),
    ("aadisp", 2),
    ("aavcfg", 2),
    ("aatouch", 2),
    ("aacompact", 2),
    ("aasnap", 2),
    ("ccbind", 2),
    ("cpdisp", 2),
    ("stockrestore", 2),
    ("aaside", 2),
    ("aactl", 2),
    ("CarPlay_", 3),
    ("TccCarPlay", 2),
    ("CarPlayService", 2),
    ("DiPOManager", 2),
    ("iAP2", 2),
    ("Iap2Service", 2),
    ("Iap2EaNative", 2),
    ("EV6CPWL", 2),
    ("EV6CPWL.iap", 2),
    ("PhoneProjection", 2),
    ("AAProjection", 2),
    ("GalReceiver", 2),
    ("BTCMStateMachine", 2),
    ("BTCMService", 2),
    ("A2dpStateMachine", 2),
    ("HeadsetStateMachine", 2),
    ("HfDeviceBTCMSppApi", 2),
    ("DanpungBt", 2),
    ("DanpungClimate", 2),
    ("DanpungTheme", 2),
    ("LocalBluetoothManager", 2),
    ("BTUtils", 2),
    ("BluetoothEventManager", 2),
    ("WifiMonitor", 2),
    ("WifiStateMachine", 2),
    ("wpa_supplicant", 2),
    ("hostapd", 2),
    ("dnsmasq", 2),
    ("Tethering", 2),
    ("MicomAudioManager", 2),
    ("MediaFocusControl", 2),
    ("AudioService", 2),
    ("ActivityManager", 4),
    ("WifiService", 4),
    ("UsbHostManager", 4),
    ("UsbDeviceManager", 4),
    ("ClusterManager", 3),
    ("ClusterService", 3),
    ("DanpungPPOwner", 2),
    ("DanpungMedia", 4),
];

/// 한 줄 처리 결과. `Reattach`는 다른 날짜의 줄이 와서 새 세그먼트가 필요하다는 뜻(셸 `exit 76`).
#[derive(Debug, PartialEq, Eq)]
pub enum FeedStatus {
    Continue,
    Reattach(String),
}

/// 시작 인자(셸의 `SKIP_ARG`·`EPOCH_TOKEN`·`MARKERS`). 두 링 토큰을 따로 주면 `epoch2`가 채워진다.
#[derive(Default, Clone)]
#[allow(dead_code)]
pub struct Start {
    pub skip: Vec<u8>,
    pub epoch: Vec<u8>,
    pub markers: u8,
    pub epoch2: Vec<u8>,
}

static SIGNAL: AtomicI32 = AtomicI32::new(0);

extern "C" fn on_signal(sig: i32) {
    SIGNAL.store(sig, Ordering::SeqCst);
}

extern "C" fn on_hup(_: i32) {}

extern "C" {
    fn signal(sig: i32, handler: extern "C" fn(i32)) -> usize;
}

#[repr(C)]
struct PollFd {
    fd: i32,
    events: i16,
    revents: i16,
}

extern "C" {
    fn poll(fds: *mut PollFd, n: usize, ms: i32) -> i32;
    fn read(fd: i32, buf: *mut u8, n: usize) -> isize;
}

/// 표준 입력 줄 읽기: `IFS= read -r LINE || [ -n "$LINE" ]`. NUL 바이트는 mksh처럼 버린다.
pub(crate) struct Lines {
    buf: Vec<u8>,
    start: usize,
    eof: bool,
    graceful: bool,
    drain_deadline: Option<std::time::Instant>,
}

pub(crate) enum Next {
    Line(Vec<u8>),
    Signal(i32),
    Eof,
}

impl Lines {
    fn new(graceful: bool) -> Self {
        Lines {
            buf: Vec::with_capacity(65536),
            start: 0,
            eof: false,
            graceful,
            drain_deadline: None,
        }
    }

    /// 다음 원문 덩어리를 읽는다. 받은 바이트를 그대로 돌려준다(그림자 tee용).
    pub(crate) fn fill(&mut self) -> Result<usize, i32> {
        let mut chunk = [0u8; 16384];
        loop {
            let sig = SIGNAL.load(Ordering::SeqCst);
            if sig != 0 && !self.graceful {
                return Err(sig);
            }
            if sig != 0 {
                let now = std::time::Instant::now();
                if now >= *self.drain_deadline.get_or_insert_with(|| now + std::time::Duration::from_secs(15)) {
                    return Err(sig);
                }
            }
            let mut fd = PollFd {
                fd: 0,
                events: 1,
                revents: 0,
            };
            // SAFETY: one repr(C) pollfd is writable for this call.
            let r = unsafe { poll(&mut fd, 1, if sig != 0 { 0 } else { 100 }) };
            if r == 0 {
                if sig != 0 {
                    self.eof = true;
                    return Ok(0);
                }
                continue;
            }
            if r < 0 {
                if std::io::Error::last_os_error().kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                self.eof = true;
                return Ok(0);
            }
            let sig = SIGNAL.load(Ordering::SeqCst);
            if sig != 0 && !self.graceful {
                return Err(sig);
            }
            // SAFETY: chunk is writable for the requested byte count.
            let n = unsafe { read(0, chunk.as_mut_ptr(), chunk.len()) };
            if n < 0 {
                if std::io::Error::last_os_error().kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                self.eof = true;
                return Ok(0);
            }
            if n == 0 {
                self.eof = true;
                return Ok(0);
            }
            if self.start > 0 && self.start == self.buf.len() {
                self.buf.clear();
                self.start = 0;
            }
            let got = chunk.get(..n as usize).unwrap_or_default();
            self.buf.extend_from_slice(got);
            return Ok(got.len());
        }
    }

    /// 완성된 줄 하나(없으면 None).
    pub(crate) fn take(&mut self) -> Option<Vec<u8>> {
        let rest = self.buf.get(self.start..).unwrap_or_default();
        if let Some(i) = rest.iter().position(|&c| c == b'\n') {
            let mut line = rest.get(..i).unwrap_or_default().to_vec();
            self.start += i + 1;
            line.retain(|&c| c != 0);
            return Some(line);
        }
        if self.eof {
            let mut line = rest.to_vec();
            self.start = self.buf.len();
            line.retain(|&c| c != 0);
            if !line.is_empty() {
                return Some(line);
            }
        }
        None
    }

    pub(crate) fn next(&mut self) -> Next {
        loop {
            // 셸 trap은 다음 명령 경계에서 곧바로 돈다: 버퍼에 줄이 남아 있어도 신호가 먼저다.
            let sig = SIGNAL.load(Ordering::SeqCst);
            if sig != 0 && !self.graceful {
                return Next::Signal(sig);
            }
            if let Some(line) = self.take() {
                return Next::Line(line);
            }
            if self.eof {
                return Next::Eof;
            }
            if self.start > 0 {
                self.buf.drain(..self.start);
                self.start = 0;
            }
            if let Err(sig) = self.fill() {
                return Next::Signal(sig);
            }
        }
    }
}

pub(crate) fn install_signals() {
    // SAFETY: callbacks have the signal ABI and do at most one atomic store.
    unsafe {
        signal(1, on_hup);
        signal(2, on_signal);
        signal(15, on_signal);
    }
}

pub(crate) fn set_comm(name: &std::ffi::CStr) {
    crate::sys::process::set_comm(name);
}

/// 두 필터 공통 동작.
pub trait Filter: Sized {
    fn feed_line(&mut self, line: &[u8]) -> Result<FeedStatus, i32>;
    fn finish(self, signal: Option<i32>) -> i32;
}

/// `basic`/`detail` 인자: 플래그형 또는 셸 위치 인자형.
fn parse_start(args: &[String]) -> Option<(std::path::PathBuf, Start)> {
    let mut start = Start::default();
    if args.first().is_some_and(|a| a.starts_with("--")) {
        let mut dir = None;
        let mut it = args.iter();
        let mut main_tok = None;
        let mut sys_tok = None;
        while let Some(flag) = it.next() {
            let value = it.next()?;
            match flag.as_str() {
                "--seg" => dir = Some(value.clone()),
                "--skip" => start.skip = if value == "-" { Vec::new() } else { value.as_bytes().to_vec() },
                "--epoch" => start.epoch = value.as_bytes().to_vec(),
                "--markers" => {
                    start.markers = match value.as_str() {
                        "1" => 1,
                        "2" => 2,
                        _ => return None,
                    }
                }
                "--epoch-main" => main_tok = Some(value.as_bytes().to_vec()),
                "--epoch-sys" => sys_tok = Some(value.as_bytes().to_vec()),
                _ => return None,
            }
        }
        match (main_tok, sys_tok) {
            (Some(m), Some(s)) if start.epoch.is_empty() => {
                start.epoch = m;
                start.epoch2 = s;
                start.markers = 2;
            }
            (None, None) => {}
            _ => return None,
        }
        if !start.epoch.is_empty() && start.markers == 0 {
            return None;
        }
        return Some((dir?.into(), start));
    }
    match args {
        [dir] => Some((dir.into(), start)),
        [dir, skip] => {
            start.skip = skip.as_bytes().to_vec();
            Some((dir.into(), start))
        }
        [dir, skip, tok, markers] if markers == "1" || markers == "2" => {
            start.skip = skip.as_bytes().to_vec();
            start.epoch = tok.as_bytes().to_vec();
            start.markers = if markers == "1" { 1 } else { 2 };
            Some((dir.into(), start))
        }
        _ => None,
    }
}

fn drive<F: Filter>(mut filter: F, graceful: bool) -> i32 {
    let mut lines = Lines::new(graceful);
    loop {
        match lines.next() {
            Next::Line(line) => match filter.feed_line(&line) {
                Ok(FeedStatus::Continue) => {}
                Ok(FeedStatus::Reattach(_)) => break,
                Err(rc) => return rc,
            },
            Next::Signal(sig) => return filter.finish(Some(sig)),
            Next::Eof => break,
        }
    }
    filter.finish(None)
}

pub(crate) fn run_filter(detail: bool, args: &[String]) -> i32 {
    let Some((dir, start)) = parse_start(args) else { return 64 };
    // 위치 인자는 셸 trap 계약(143/130), 서비스 플래그 형식은 남은 파이프를 소진하고 done을 기록한다.
    let graceful = args.first().is_some_and(|arg| arg.starts_with("--"));
    crate::sys::process::private_files();
    install_signals();
    if detail {
        set_comm(c"DLogDetail");
        match DetailFilter::open(&dir, &start) {
            Ok(f) => drive(f, graceful),
            Err(rc) => rc,
        }
    } else {
        set_comm(c"DLogBasic");
        match BasicFilter::open(&dir, &start) {
            Ok(f) => drive(f, graceful),
            Err(rc) => rc,
        }
    }
}

/// `DCore logd ...` 진입점.
pub(crate) fn run(args: &[String]) -> i32 {
    match args.split_first() {
        Some((cmd, _)) if cmd == "supervise" || cmd == "--probe" => crate::supervisor::run(args),
        Some((cmd, rest)) if cmd == "basic" => run_filter(false, rest),
        Some((cmd, rest)) if cmd == "detail" => run_filter(true, rest),
        Some((cmd, rest)) if cmd == "tee" => shadow::run(rest),
        Some((cmd, rest)) if cmd == "--spec" && rest.is_empty() => spec::print(),
        _ => 64,
    }
}
